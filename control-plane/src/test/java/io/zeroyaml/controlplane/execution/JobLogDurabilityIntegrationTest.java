package io.zeroyaml.controlplane.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import java.io.IOException;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import com.google.protobuf.ByteString;
import com.google.protobuf.Timestamp;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.jdbc.test.autoconfigure.AutoConfigureTestDatabase;
import org.springframework.boot.jdbc.test.autoconfigure.JdbcTest;
import org.springframework.boot.testcontainers.context.ImportTestcontainers;
import org.springframework.boot.web.server.Ssl;
import org.springframework.boot.web.server.autoconfigure.ServerProperties;
import org.springframework.boot.web.server.autoconfigure.ServerProperties.ForwardHeadersStrategy;
import org.springframework.context.annotation.Import;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.transaction.annotation.Propagation;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;

import io.grpc.Context;
import io.grpc.Contexts;
import io.grpc.ManagedChannel;
import io.grpc.Metadata;
import io.grpc.Server;
import io.grpc.ServerCall;
import io.grpc.ServerCallHandler;
import io.grpc.ServerInterceptor;
import io.grpc.ServerInterceptors;
import io.grpc.Status;
import io.grpc.StatusRuntimeException;
import io.grpc.inprocess.InProcessChannelBuilder;
import io.grpc.inprocess.InProcessServerBuilder;
import io.zeroyaml.contracts.runner.v1.AppendJobLogRequest;
import io.zeroyaml.contracts.runner.v1.JobLogServiceGrpc;
import io.zeroyaml.contracts.runner.v1.JobLogStream;
import io.zeroyaml.controlplane.PostgresTestContainer;
import io.zeroyaml.controlplane.domain.job.ExecutionDefinition;
import io.zeroyaml.controlplane.domain.job.Job;
import io.zeroyaml.controlplane.domain.job.JobId;
import io.zeroyaml.controlplane.domain.job.RepositoryReference;
import io.zeroyaml.controlplane.domain.job.RunnerAssignment;
import io.zeroyaml.controlplane.domain.pipeline.Pipeline;
import io.zeroyaml.controlplane.domain.pipeline.PipelineId;
import io.zeroyaml.controlplane.domain.pipeline.PipelineStep;
import tools.jackson.databind.json.JsonMapper;

/**
 * Follows Job output from gRPC ingress through PostgreSQL to the log reader.
 * Each {@link ControlPlane} builds its own stores, ingress, and reader, so a
 * second one shares only the database with the first, like a restarted process.
 * Transport authentication is exercised separately over real mTLS.
 */
@JdbcTest
@AutoConfigureTestDatabase(replace = AutoConfigureTestDatabase.Replace.NONE)
@ImportTestcontainers(PostgresTestContainer.class)
@Import(JdbcJobStoreTest.JsonConfiguration.class)
@Transactional(propagation = Propagation.NOT_SUPPORTED)
class JobLogDurabilityIntegrationTest {

	private static final String READ_TOKEN = "zeroyaml-test-job-log-read-token-0001";
	private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");
	private static final RepositoryReference SOURCE = new RepositoryReference(
			URI.create("https://example.test/acme/project.git"), "abc123");
	private static final RunnerAssignment RUNNER = new RunnerAssignment("runner-1", "instance-1");

	@Autowired private JdbcClient jdbc;
	@Autowired private TransactionTemplate transactions;
	@Autowired private JsonMapper json;

	@BeforeEach
	void clearRecords() {
		jdbc.sql("DELETE FROM job_log_record").update();
		jdbc.sql("DELETE FROM job_log").update();
		jdbc.sql("DELETE FROM job").update();
		jdbc.sql("DELETE FROM pipeline_run").update();
	}

	@Test
	void acknowledgedOutputIsReadableAfterAControlPlaneRestart() throws IOException {
		var job = startedPipelineJob();
		try (var controlPlane = new ControlPlane()) {
			controlPlane.append(output(job, 1, "before restart\n"));
		}
		try (var restarted = new ControlPlane()) {
			assertEquals(List.of("before restart\n"), texts(restarted.read(job)));
			// The same Runner process continues its log where it was acknowledged.
			restarted.append(output(job, 2, "after restart\n"));
			restarted.append(finalMarker(job, 3));
		}
		try (var restartedAgain = new ControlPlane()) {
			var log = restartedAgain.read(job);
			assertEquals(List.of("before restart\n", "after restart\n"), texts(log));
			assertEquals(true, log.endOfOutput());
			assertEquals(false, log.incomplete());
		}
	}

	@Test
	void readerReturnsTheRunOfAPipelineJobAndNoneForAStandaloneJob() throws IOException {
		var pipelineJob = startedPipelineJob();
		var standaloneJob = startedStandaloneJob();
		var runId = jdbc.sql("SELECT pipeline_run_id FROM job WHERE id = :id").param("id", pipelineJob.value())
				.query(Long.class).single();
		assertNotNull(runId);
		try (var controlPlane = new ControlPlane()) {
			controlPlane.append(output(pipelineJob, 1, "pipeline\n"));
			controlPlane.append(output(standaloneJob, 1, "standalone\n"));
			assertEquals(runId, controlPlane.read(pipelineJob).runId());
			assertNull(controlPlane.read(standaloneJob).runId());
		}
	}

	@Test
	void credentialsTheRunnerMissedAreMaskedBeforeTheyAreStored() throws IOException {
		var job = startedPipelineJob();
		var token = "ghp_" + "Z".repeat(36);
		try (var controlPlane = new ControlPlane()) {
			controlPlane.append(output(job, 1, "clone https://ci:" + token + "@example.test/acme.git\n"
					+ "Authorization: Digest username=\"ci\", response=\"6629fae4\"\n"));
			var expected = "clone https://***@example.test/acme.git\nAuthorization: ***\n";
			assertEquals(List.of(expected), texts(controlPlane.read(job)));
			assertEquals(expected, new String(jdbc.sql("SELECT content FROM job_log_record WHERE job_id = :id")
					.param("id", job.value()).query(byte[].class).single(), StandardCharsets.UTF_8));
		}
	}

	@Test
	void outputOfAnOlderRunnerNeverReachesStorage() throws IOException {
		var job = startedPipelineJob();
		try (var controlPlane = new ControlPlane()) {
			// The second record alone does not show that it continues a private key.
			for (var record : List.of(output(job, 1, "-----BEGIN " + "PRIVATE KEY-----\nMIIE"),
					output(job, 2, "owIBAAKCAQEA\n"))) {
				var older = record.toBuilder().clearCredentialsMasked().build();
				var refusal = assertThrows(StatusRuntimeException.class, () -> controlPlane.append(older));
				assertEquals(Status.Code.FAILED_PRECONDITION, refusal.getStatus().getCode());
			}
			assertEquals(HttpStatus.NOT_FOUND, controlPlane.request(job).getStatusCode());
			assertEquals(0, jdbc.sql("SELECT count(*) FROM job_log_record").query(Integer.class).single());
		}
	}

	private JobId startedPipelineJob() {
		var jobs = new JdbcJobStore(jdbc, transactions, json);
		var pipeline = new Pipeline(new PipelineId(UUID.randomUUID()), SOURCE, List.of(
				new PipelineStep("build", new ExecutionDefinition(List.of("mvn", "package"), "."))));
		return start(jobs, new PipelineJobCreationService(jobs, event -> { }, Clock.fixed(NOW, ZoneOffset.UTC))
				.createJobs(pipeline).jobs().getFirst().jobId());
	}

	private JobId startedStandaloneJob() {
		var jobs = new JdbcJobStore(jdbc, transactions, json);
		var job = Job.create(SOURCE, new ExecutionDefinition(List.of("make"), "."), NOW);
		jobs.recordIfAbsent(job);
		return start(jobs, job.id());
	}

	private static JobId start(JobStore jobs, JobId id) {
		jobs.update(id, job -> {
			job.queue(NOW);
			job.start(RUNNER, NOW);
			return job.status();
		});
		return id;
	}

	private static AppendJobLogRequest output(JobId job, long sequence, String content) {
		return record(job, sequence).setStream(JobLogStream.JOB_LOG_STREAM_STDOUT)
				.setContent(ByteString.copyFromUtf8(content)).build();
	}

	private static AppendJobLogRequest finalMarker(JobId job, long sequence) {
		return record(job, sequence).setEndOfOutput(true).build();
	}

	private static AppendJobLogRequest.Builder record(JobId job, long sequence) {
		return AppendJobLogRequest.newBuilder().setProtocolVersion("runner.v1").setCredentialsMasked(true)
				.setJobId(job.value().toString()).setRunnerId(RUNNER.runnerId()).setInstanceId(RUNNER.instanceId())
				.setSequence(sequence).setObservedAt(Timestamp.newBuilder().setSeconds(NOW.getEpochSecond()));
	}

	private static List<String> texts(JobLogReadController.JobLogView log) {
		return log.records().stream().map(chunk -> new String(chunk.content(), StandardCharsets.UTF_8)).toList();
	}

	/** Log ingress and reader of one Control Plane process, without shared in-memory state. */
	private final class ControlPlane implements AutoCloseable {
		private final JobLogReadController reader;
		private final Server server;
		private final ManagedChannel channel;

		ControlPlane() throws IOException {
			var logs = new JdbcJobLogStore(jdbc, transactions);
			var recorder = new JobLogRecorder(new JdbcJobStore(jdbc, transactions, json), logs);
			var https = new ServerProperties();
			https.setSsl(new Ssl());
			https.setForwardHeadersStrategy(ForwardHeadersStrategy.NONE);
			reader = new JobLogReadController(logs, new JobLogReadProperties(READ_TOKEN), https);
			var name = InProcessServerBuilder.generateName();
			server = InProcessServerBuilder.forName(name).directExecutor()
					.addService(ServerInterceptors.intercept(new GrpcJobLogService(recorder), new AuthenticatedRunner()))
					.build().start();
			channel = InProcessChannelBuilder.forName(name).directExecutor().build();
		}

		/** Returns only once the record is acknowledged. */
		void append(AppendJobLogRequest record) {
			JobLogServiceGrpc.newBlockingStub(channel).appendJobLog(record);
		}

		JobLogReadController.JobLogView read(JobId job) {
			var response = request(job);
			assertEquals(HttpStatus.OK, response.getStatusCode());
			return response.getBody();
		}

		ResponseEntity<JobLogReadController.JobLogView> request(JobId job) {
			var request = new MockHttpServletRequest();
			request.setSecure(true);
			return reader.read(job.value().toString(), "Bearer " + READ_TOKEN, request);
		}

		@Override
		public void close() {
			channel.shutdownNow();
			server.shutdownNow();
		}
	}

	private static final class AuthenticatedRunner implements ServerInterceptor {
		@Override
		public <ReqT, RespT> ServerCall.Listener<ReqT> interceptCall(ServerCall<ReqT, RespT> call, Metadata headers,
				ServerCallHandler<ReqT, RespT> next) {
			return Contexts.interceptCall(Context.current().withValue(JobLogAuthentication.RUNNER_ID, RUNNER.runnerId()),
					call, headers, next);
		}
	}
}
