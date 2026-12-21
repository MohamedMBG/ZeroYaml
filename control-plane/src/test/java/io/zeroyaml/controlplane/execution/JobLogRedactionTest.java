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
				Map.entry("Authorization: Bearer abcdefghijklmnop", "Authorization: ***"),
				Map.entry("authorization=Basic dXNlcjpwYXNz", "authorization=***"),
				Map.entry("curl -H 'Authorization: token " + GITHUB_TOKEN + "' https://api.example.com",
						"curl -H 'Authorization: ***"),
				Map.entry("> authorization: Negotiate YIIZoQYJ\r\n> accept: */*\r\n",
						"> authorization: ***\r\n> accept: */*\r\n"),
				Map.entry("Proxy-Authorization: Digest username=\"ci\", realm=\"a b\", response=\"6629fae4\"",
						"Proxy-Authorization: ***"),
				Map.entry("Authorization: AWS4-HMAC-SHA256 Credential=AKIA/20261214, Signature=fe5f80",
						"Authorization: ***"),
				Map.entry("HTTP_AUTHORIZATION=ApiKey k1 k2", "HTTP_AUTHORIZATION=***"),
				Map.entry("{\"Authorization\": \"Custom abc\", \"a\": 1}", "{\"Authorization\": ***"),
				Map.entry("{\\\"authorization\\\":\\\"Custom abc\\\"}", "{\\\"authorization\\\":***"),
				Map.entry("'Authorization' => 'Custom abc'", "'Authorization' => ***"),
				Map.entry("Authorization: raw-secret-without-scheme", "Authorization: ***"),
				Map.entry("using bearer abcdefghijklmnopqrstuvwxyz== now", "using bearer *** now"),
				Map.entry("GITHUB_TOKEN=" + GITHUB_TOKEN + "\n", "GITHUB_TOKEN=***\n"),
				Map.entry("token " + FINE_GRAINED_TOKEN + " ok", "token *** ok"),
				Map.entry("key:\n" + begin("RSA ") + "\nMIIEow\nIBAAK\n" + end("RSA ") + "\ndone\n",
						"key:\n***\ndone\n"),
				Map.entry("{\"k\":\"" + begin("") + "\\nMIIE\\n" + end("") + "\\n\"}", "{\"k\":\"***\\n\"}"),
				Map.entry("start\n" + begin("OPENSSH ") + "\nb3BlbnNzaC1rZXk", "start\n***"));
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
				GITHUB_TOKEN, begin(""), end(""), "\n", " ", "x" };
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

	/**
	 * Builds PEM private key markers at run time, like the TLS tests' {@code pem}
	 * helpers, so the source holds no key block that secret scanning would flag.
	 */
	private static String begin(String type) {
		return "-----BEGIN " + type + "PRIVATE KEY-----";
	}

	private static String end(String type) {
		return "-----END " + type + "PRIVATE KEY-----";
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
