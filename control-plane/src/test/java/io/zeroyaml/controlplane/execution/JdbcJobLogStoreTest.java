package io.zeroyaml.controlplane.execution;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.zeroyaml.controlplane.PostgresTestContainer;
import io.zeroyaml.controlplane.domain.job.ExecutionDefinition;
import io.zeroyaml.controlplane.domain.job.Job;
import io.zeroyaml.controlplane.domain.job.JobId;
import io.zeroyaml.controlplane.domain.job.RepositoryReference;
import io.zeroyaml.controlplane.domain.job.RunnerAssignment;
import io.zeroyaml.controlplane.domain.pipeline.Pipeline;
import io.zeroyaml.controlplane.domain.pipeline.PipelineId;
import io.zeroyaml.controlplane.domain.pipeline.PipelineStep;

/** Exercises durable, atomic, run-associated Job output against the real migration. */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportTestcontainers(PostgresTestContainer.class)
@Import({JdbcJobStore.class, JdbcJobLogStore.class, JdbcJobStoreTest.JsonConfiguration.class})
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class JdbcJobLogStoreTest {

	private static final Instant NOW = Instant.parse("2026-12-01T10:00:00.123456Z");
	private static final RepositoryReference SOURCE = new RepositoryReference(
			URI.create("https://example.test/acme/project.git"), "abc123");
	private static final RunnerAssignment RUNNER = new RunnerAssignment("runner-1", "instance-1");

	@Autowired private JdbcJobStore jobs;
	@Autowired private JdbcJobLogStore logs;
	@Autowired private JdbcClient jdbc;
	@Autowired private TransactionTemplate transactions;

	@BeforeEach
	void clearRecords() {
		jdbc.sql("DELETE FROM job_log_record").update();
		jdbc.sql("DELETE FROM job_log").update();
		jdbc.sql("DELETE FROM job").update();
		jdbc.sql("DELETE FROM pipeline_run").update();
	}

	@Test
	void storesStructuredRecordsAndAssociatesThemWithTheJobAndItsRun() {
		var job = startedPipelineJob();
		var runId = jdbc.sql("SELECT pipeline_run_id FROM job WHERE id = :id").param("id", job.value())
				.query(Long.class).single();
		byte[] raw = { 'a', (byte) 0xff, '\n' };
		var recorder = new JobLogRecorder(jobs, logs);
		assertTrue(recorder.append(chunk(job, 1, JobLogRecord.Stream.STDOUT, raw)));
		assertTrue(recorder.append(chunk(job, 2, JobLogRecord.Stream.STDERR, "warning\n".getBytes(StandardCharsets.UTF_8))));
		assertTrue(recorder.append(end(job, 3)));

		var stored = logs.find(job).orElseThrow();
		assertEquals(job, stored.jobId());
		assertEquals(runId, stored.pipelineRunId());
		var records = stored.records();
		assertEquals(List.of(1L, 2L, 3L), records.stream().map(JobLogRecord::sequence).toList());
		assertEquals(JobLogRecord.Stream.STDOUT, records.get(0).stream());
		assertEquals(JobLogRecord.Stream.STDERR, records.get(1).stream());
		assertArrayEquals(raw, records.get(0).content());
		assertEquals(NOW, records.get(0).observedAt());
		assertEquals(RUNNER, records.get(0).reportedBy());
		assertTrue(records.get(2).endOfOutput());
		assertFalse(records.get(2).incomplete());
	}

	@Test
	void jobOutsideARunHasNoRunAndUnknownJobsHaveNoLog() {
		var job = Job.create(SOURCE, new ExecutionDefinition(List.of("make"), "."), NOW);
		jobs.recordIfAbsent(job);
		logs.append(chunk(job.id(), 1, JobLogRecord.Stream.STDOUT, new byte[] { 'x' }));
		assertNull(logs.find(job.id()).orElseThrow().pipelineRunId());
		assertTrue(logs.find(JobId.newId()).isEmpty());
		assertFalse(logs.appendIfPresent(chunk(JobId.newId(), 1, JobLogRecord.Stream.STDOUT, new byte[] { 'x' })));
	}

	@Test
	void outputSurvivesAControlPlaneRestartAndLaterRecordsContinueTheSequence() {
		var job = startedPipelineJob();
		logs.append(chunk(job, 1, JobLogRecord.Stream.STDOUT, "before restart".getBytes(StandardCharsets.UTF_8)));

		// A new store instance has no process-local state, like a restarted Control Plane.
		var restarted = new JdbcJobLogStore(jdbc, transactions);
		assertTrue(restarted.appendIfPresent(chunk(job, 2, JobLogRecord.Stream.STDOUT,
				"after restart".getBytes(StandardCharsets.UTF_8))));
		assertThrows(JobLogSequenceException.class, () -> restarted.appendIfPresent(
				chunk(job, 1, JobLogRecord.Stream.STDOUT, "replayed".getBytes(StandardCharsets.UTF_8))));
		assertEquals(List.of("before restart", "after restart"), texts(restarted.find(job).orElseThrow().records()));
	}

	@Test
	void disconnectedRunnerLeavesStoredOutputIntactAndOpenForItsOwnProcessOnly() {
		var job = startedPipelineJob();
		logs.append(chunk(job, 1, JobLogRecord.Stream.STDOUT, "partial".getBytes(StandardCharsets.UTF_8)));
		// The Runner disconnects before its final marker; a restarted process has a new instance.
		var restartedRunner = new RunnerAssignment(RUNNER.runnerId(), "instance-2");
		assertThrows(JobLogSequenceException.class, () -> logs.appendIfPresent(new JobLogRecord(job, restartedRunner, 1,
				NOW, JobLogRecord.Stream.STDOUT, new byte[] { 'y' }, false, false, false)));
		var records = logs.find(job).orElseThrow().records();
		assertEquals(List.of("partial"), texts(records));
		assertFalse(records.getLast().endOfOutput());
		// After a gap, the original process can still close its log; the marker is normalized.
		assertTrue(logs.appendIfPresent(end(job, 3)));
		var marker = logs.find(job).orElseThrow().records().getLast();
		assertTrue(marker.endOfOutput());
		assertTrue(marker.incomplete());
		assertThrows(JobLogSequenceException.class, () -> logs.appendIfPresent(end(job, 4)));
	}

	@Test
	void failureInsideAnAppendStoresNothing() {
		var job = startedPipelineJob();
		var clock = mock(Clock.class);
		// The opening row is written with the first reading; the second fails
		// before the record is inserted, like a Control Plane failing mid-append.
		when(clock.instant()).thenReturn(NOW).thenThrow(new IllegalStateException("simulated failure"));
		var failing = new JdbcJobLogStore(jdbc, transactions, clock);
		assertThrows(IllegalStateException.class,
				() -> failing.append(chunk(job, 1, JobLogRecord.Stream.STDOUT, new byte[] { 'x' })));
		assertEquals(0, jdbc.sql("SELECT count(*) FROM job_log").query(Integer.class).single());
		assertTrue(logs.find(job).isEmpty());

		logs.append(chunk(job, 1, JobLogRecord.Stream.STDOUT, new byte[] { 'x' }));
		// The failing clock keeps failing, now on the receipt time of a later record.
		assertThrows(IllegalStateException.class,
				() -> failing.appendIfPresent(chunk(job, 2, JobLogRecord.Stream.STDOUT, new byte[] { 'y' })));
		assertEquals(1L, jdbc.sql("SELECT last_sequence FROM job_log WHERE job_id = :id").param("id", job.value())
				.query(Long.class).single());
		assertEquals(1, logs.find(job).orElseThrow().records().size());
	}

	@Test
	void concurrentFirstRecordsOpenOneLogAndKeepItConsistent() throws Exception {
		var job = startedPipelineJob();
		var barrier = new CyclicBarrier(2);
		var results = new ArrayList<Future<Boolean>>();
		try (var executor = Executors.newFixedThreadPool(2)) {
			for (long sequence = 1; sequence <= 2; sequence++) {
				var record = chunk(job, sequence, JobLogRecord.Stream.STDOUT, new byte[] { 'x' });
				Callable<Boolean> append = () -> {
					barrier.await(5, TimeUnit.SECONDS);
					try {
						logs.append(record);
						return true;
					} catch (JobLogSequenceException refused) {
						// Sequence 1 is refused only if sequence 2 committed first.
						return false;
					}
				};
				results.add(executor.submit(append));
			}
			int committed = 0;
			for (var result : results) {
				committed += result.get(10, TimeUnit.SECONDS) ? 1 : 0;
			}
			assertTrue(committed >= 1);
			assertEquals(1, jdbc.sql("SELECT count(*) FROM job_log").query(Integer.class).single());
			assertEquals(committed, logs.find(job).orElseThrow().records().size());
			assertEquals(committed, jdbc.sql("SELECT record_count FROM job_log WHERE job_id = :id")
					.param("id", job.value()).query(Integer.class).single());
		}
	}

	@Test
	void storesTheFullPerJobBudgetAndItsFinalMarker() {
		var job = startedPipelineJob();
		var full = new byte[JobLogRecord.MAX_CHUNK_BYTES];
		for (int sequence = 1; sequence <= JobLogRecord.MAX_CHUNKS; sequence++) {
			logs.append(chunk(job, sequence, JobLogRecord.Stream.STDOUT, full));
		}
		logs.append(new JobLogRecord(job, RUNNER, JobLogRecord.MAX_CHUNKS + 1, NOW, JobLogRecord.Stream.NONE,
				new byte[0], true, true, false));
		assertEquals(JobLogRecord.MAX_OUTPUT_BYTES, jdbc.sql("SELECT output_bytes FROM job_log WHERE job_id = :id")
				.param("id", job.value()).query(Integer.class).single());
		var records = logs.find(job).orElseThrow().records();
		assertEquals(JobLogRecord.MAX_CHUNKS + 1, records.size());
		assertTrue(records.getLast().truncated());
	}

	@Test
	void recognizedCredentialsAreNeverWrittenInClearText() {
		var job = startedPipelineJob();
		var token = "ghp_" + "Z".repeat(36);
		var output = "remote: https://ci:" + token + "@example.test/acme.git\nAuthorization: Bearer " + token + "\n";
		new JobLogRecorder(jobs, logs).append(chunk(job, 1, JobLogRecord.Stream.STDOUT, output.getBytes(StandardCharsets.UTF_8)));
		var rawColumn = jdbc.sql("SELECT content FROM job_log_record WHERE job_id = :id").param("id", job.value())
				.query(byte[].class).single();
		var stored = new String(rawColumn, StandardCharsets.UTF_8);
		assertFalse(stored.contains(token));
		assertEquals("remote: https://***@example.test/acme.git\nAuthorization: Bearer ***\n", stored);
	}

	private JobId startedPipelineJob() {
		var pipeline = new Pipeline(new PipelineId(java.util.UUID.randomUUID()), SOURCE, List.of(
				new PipelineStep("build", new ExecutionDefinition(List.of("mvn", "package"), "."))));
		var id = new PipelineJobCreationService(jobs, event -> { }, Clock.fixed(NOW, ZoneOffset.UTC))
				.createJobs(pipeline).jobs().getFirst().jobId();
		jobs.update(id, job -> {
			job.queue(NOW);
			job.start(RUNNER, NOW);
			return job.status();
		});
		return id;
	}

	private static JobLogRecord chunk(JobId job, long sequence, JobLogRecord.Stream stream, byte[] content) {
		return new JobLogRecord(job, RUNNER, sequence, NOW, stream, content, false, false, false);
	}

	private static JobLogRecord end(JobId job, long sequence) {
		return new JobLogRecord(job, RUNNER, sequence, NOW, JobLogRecord.Stream.NONE, new byte[0], true, false, false);
	}

	private static List<String> texts(List<JobLogRecord> records) {
		return records.stream().filter(record -> !record.endOfOutput())
				.map(record -> new String(record.content(), StandardCharsets.UTF_8)).toList();
	}
}
