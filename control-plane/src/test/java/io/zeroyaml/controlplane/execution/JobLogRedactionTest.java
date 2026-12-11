package io.zeroyaml.controlplane.execution;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.util.Map;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

import io.zeroyaml.controlplane.domain.job.JobId;
import io.zeroyaml.controlplane.domain.job.RunnerAssignment;

/**
 * Credential masking before storage. The vectors match
 * {@code runner/internal/joblogs/redact_test.go}, which tests the Runner's
 * copy of the same rules.
 */
class JobLogRedactionTest {
	private static final String GITHUB_TOKEN = "ghp_" + "A1b2C3d4E5".repeat(3) + "f6G7h8";
	private static final String FINE_GRAINED_TOKEN = "github_pat_" + "11ABCDEFG0".repeat(3) + "_xyz";

	@Test
	void masksEachRecognizedCredential() {
		var vectors = Map.ofEntries(
				Map.entry("clone https://user:pass1234@github.com/o/r.git\n", "clone https://***@github.com/o/r.git\n"),
				Map.entry("https://x-access-token:" + GITHUB_TOKEN + "@github.com", "https://***@github.com"),
				Map.entry("git+ssh://deploy:secret@host/repo", "git+ssh://***@host/repo"),
				Map.entry("Authorization: Bearer abcdefghijklmnop", "Authorization: Bearer ***"),
				Map.entry("authorization=Basic dXNlcjpwYXNz", "authorization=Basic ***"),
				Map.entry("curl -H 'Authorization: token " + GITHUB_TOKEN + "'", "curl -H 'Authorization: token ***'"),
				Map.entry("using bearer abcdefghijklmnopqrstuvwxyz== now", "using bearer *** now"),
				Map.entry("GITHUB_TOKEN=" + GITHUB_TOKEN + "\n", "GITHUB_TOKEN=***\n"),
				Map.entry("token " + FINE_GRAINED_TOKEN + " ok", "token *** ok"),
				Map.entry("key:\n-----BEGIN RSA PRIVATE KEY-----\nMIIEow\nIBAAK\n-----END RSA PRIVATE KEY-----\ndone\n",
						"key:\n***\ndone\n"),
				Map.entry("{\"k\":\"-----BEGIN PRIVATE KEY-----\\nMIIE\\n-----END PRIVATE KEY-----\\n\"}", "{\"k\":\"***\\n\"}"),
				Map.entry("start\n-----BEGIN OPENSSH PRIVATE KEY-----\nb3BlbnNzaC1rZXk", "start\n***"));
		vectors.forEach((input, expected) -> assertEquals(expected, JobLogRedaction.mask(input), input));
	}

	@ParameterizedTest
	@CsvSource(delimiter = '|', value = {
			"git@github.com:org/repo.git",
			"mail dev@example.com about https://example.com/path?q=a@b",
			"https://example.com/@user",
			"https://ab@host",
			"Bearer short",
			"ghp_tooShort",
			"-----BEGIN PUBLIC KEY-----",
			"-----BEGIN CERTIFICATE-----",
			"plain build output: 42 tests passed" })
	void leavesOrdinaryOutputUnchanged(String output) {
		assertEquals(output, JobLogRedaction.mask(output));
	}

	@Test
	void keepsOtherBytesIncludingInvalidUtf8() {
		var record = record(concat(new byte[] { (byte) 0xff, ' ' }, GITHUB_TOKEN.getBytes(StandardCharsets.US_ASCII),
				new byte[] { ' ', (byte) 0xfe, '\n' }));
		assertArrayEquals(concat(new byte[] { (byte) 0xff, ' ' }, "***".getBytes(StandardCharsets.US_ASCII),
				new byte[] { ' ', (byte) 0xfe, '\n' }), JobLogRedaction.redact(record).content());
	}

	@Test
	void returnsUnchangedRecordsAndFinalMarkersAsIs() {
		var plain = record("nothing secret".getBytes(StandardCharsets.UTF_8));
		assertSame(plain, JobLogRedaction.redact(plain));
		var marker = new JobLogRecord(JobId.newId(), new RunnerAssignment("r", "i"), 2, Instant.EPOCH,
				JobLogRecord.Stream.NONE, new byte[0], true, false, false);
		assertSame(marker, JobLogRedaction.redact(marker));
	}

	@Test
	void neverGrowsAChunkAndIsIdempotent() {
		var fragments = new String[] { "https://", "a:b", "abc", "@", "Authorization: ", "Bearer ", "token ",
				GITHUB_TOKEN, "-----BEGIN PRIVATE KEY-----", "-----END PRIVATE KEY-----", "\n", " ", "x" };
		var random = new java.util.Random(176);
		for (int attempt = 0; attempt < 5000; attempt++) {
			var text = new StringBuilder();
			for (int index = random.nextInt(12); index >= 0; index--) {
				text.append(fragments[random.nextInt(fragments.length)]);
			}
			var masked = JobLogRedaction.mask(text.toString());
			assertTrue(masked.length() <= text.length(), text::toString);
			assertEquals(masked, JobLogRedaction.mask(masked), text::toString);
		}
	}

	@Test
	void aFullChunkStaysWithinTheContractAfterMasking() {
		var content = ("https://user:" + "p".repeat(4000) + "@h").getBytes(StandardCharsets.US_ASCII);
		var redacted = JobLogRedaction.redact(record(java.util.Arrays.copyOf(content, JobLogRecord.MAX_CHUNK_BYTES)));
		assertTrue(redacted.contentSize() <= JobLogRecord.MAX_CHUNK_BYTES);
	}

	private static JobLogRecord record(byte[] content) {
		return new JobLogRecord(JobId.newId(), new RunnerAssignment("r", "i"), 1, Instant.EPOCH,
				JobLogRecord.Stream.STDOUT, content, false, false, false);
	}

	private static byte[] concat(byte[]... parts) {
		var output = new java.io.ByteArrayOutputStream();
		for (var part : parts) {
			output.writeBytes(part);
		}
		return output.toByteArray();
	}
}
