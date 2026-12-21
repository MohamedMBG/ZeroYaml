package io.zeroyaml.controlplane.execution;

import java.sql.ResultSet;
import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.OffsetDateTime;
import java.time.ZoneOffset;
import java.time.temporal.ChronoUnit;
import java.util.Objects;
import java.util.Optional;

import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.stereotype.Repository;
import org.springframework.transaction.support.TransactionTemplate;

import io.zeroyaml.controlplane.domain.job.JobId;
import io.zeroyaml.controlplane.domain.job.RunnerAssignment;

/**
 * PostgreSQL storage of Job output. Every append runs in one transaction that
 * holds the Job's {@code job_log} row lock through commit, so concurrent
 * records for one Job are checked against the same append position and a
 * failed append stores nothing. The {@code job} row is never locked or
 * updated, and {@code job_log} has no foreign key to it, so log ingress
 * neither waits for nor delays Job lifecycle updates. Output survives Control
 * Plane restarts; there is no eviction.
 */
@Repository
class JdbcJobLogStore implements JobLogStore {

	private static final String RECORD_COLUMNS = """
			SELECT r.sequence, r.stream, r.observed_at, r.content, r.end_of_output, r.truncated, r.incomplete,
			       l.runner_id, l.runner_instance_id, j.pipeline_run_id
			FROM job_log_record r
			JOIN job_log l ON l.job_id = r.job_id
			LEFT JOIN job j ON j.id = r.job_id
			WHERE r.job_id = :jobId
			ORDER BY r.sequence
			""";

	private final JdbcClient jdbc;
	private final TransactionTemplate transactions;
	private final Clock clock;

	@Autowired
	JdbcJobLogStore(JdbcClient jdbc, TransactionTemplate transactions) {
		this(jdbc, transactions, Clock.systemUTC());
	}

	/**
	 * Accepts an explicit clock so tests can control receipt times. The
	 * registration package already exposes a {@link Clock} bean, so a second one
	 * is not registered here; that would make injection by type ambiguous.
	 */
	JdbcJobLogStore(JdbcClient jdbc, TransactionTemplate transactions, Clock clock) {
		this.jdbc = Objects.requireNonNull(jdbc, "jdbc must not be null");
		this.transactions = Objects.requireNonNull(transactions, "transactions must not be null");
		this.clock = Objects.requireNonNull(clock, "clock must not be null");
	}

	@Override
	public void append(JobLogRecord record) {
		transactions.executeWithoutResult(transaction -> {
			// Concurrent first records may both get here; the conflict leaves one
			// opening row, and the locked append below checks both against it.
			var openedAt = utc(clock.instant());
			jdbc.sql("""
					INSERT INTO job_log (job_id, runner_id, runner_instance_id, last_sequence, record_count,
					                     output_bytes, end_of_output, opened_at, last_received_at)
					VALUES (:jobId, :runnerId, :instanceId, 0, 0, 0, FALSE, :openedAt, :openedAt)
					ON CONFLICT (job_id) DO NOTHING
					""")
					.param("jobId", record.jobId().value())
					.param("runnerId", record.reportedBy().runnerId())
					.param("instanceId", record.reportedBy().instanceId())
					.param("openedAt", openedAt)
					.update();
			if (!appendLocked(record)) {
				throw new IllegalStateException("Job log row disappeared inside its opening transaction");
			}
		});
	}

	@Override
	public boolean appendIfPresent(JobLogRecord record) {
		return Boolean.TRUE.equals(transactions.execute(transaction -> appendLocked(record)));
	}

	/** Requires a transaction. Returns false when no log is open for the Job. */
	private boolean appendLocked(JobLogRecord record) {
		var progress = jdbc.sql("""
				SELECT runner_id, runner_instance_id, last_sequence, record_count, output_bytes, end_of_output
				FROM job_log WHERE job_id = :jobId FOR UPDATE
				""")
				.param("jobId", record.jobId().value())
				.query((row, index) -> new JobLogProgress(
						new RunnerAssignment(row.getString("runner_id"), row.getString("runner_instance_id")),
						row.getLong("last_sequence"), row.getInt("record_count"), row.getInt("output_bytes"),
						row.getBoolean("end_of_output")))
				.optional();
		if (progress.isEmpty()) {
			return false;
		}
		var admission = progress.get().admit(record);
		var stored = admission.record();
		var next = admission.next();
		// Receipt time comes from this host: Runner timestamps may be skewed.
		var receivedAt = utc(clock.instant());
		jdbc.sql("""
				INSERT INTO job_log_record (job_id, sequence, stream, observed_at, received_at, content,
				                            end_of_output, truncated, incomplete)
				VALUES (:jobId, :sequence, :stream, :observedAt, :receivedAt, :content,
				        :endOfOutput, :truncated, :incomplete)
				""")
				.param("jobId", stored.jobId().value())
				.param("sequence", stored.sequence())
				.param("stream", stored.stream().name())
				.param("observedAt", utc(stored.observedAt()))
				.param("receivedAt", receivedAt)
				.param("content", stored.content())
				.param("endOfOutput", stored.endOfOutput())
				.param("truncated", stored.truncated())
				.param("incomplete", stored.incomplete())
				.update();
		jdbc.sql("""
				UPDATE job_log
				SET last_sequence = :lastSequence, record_count = :recordCount, output_bytes = :outputBytes,
				    end_of_output = :endOfOutput, last_received_at = GREATEST(last_received_at, :receivedAt)
				WHERE job_id = :jobId
				""")
				.param("jobId", stored.jobId().value())
				.param("lastSequence", next.lastSequence())
				.param("recordCount", next.recordCount())
				.param("outputBytes", next.outputBytes())
				.param("endOfOutput", next.ended())
				.param("receivedAt", receivedAt)
				.update();
		return true;
	}

	@Override
	public Optional<JobLog> find(JobId jobId) {
		Objects.requireNonNull(jobId, "jobId must not be null");
		// One statement reads a consistent snapshot of the records and their run.
		var rows = jdbc.sql(RECORD_COLUMNS).param("jobId", jobId.value())
				.query((row, index) -> new StoredRecord(toRecord(jobId, row), (Long) row.getObject("pipeline_run_id")))
				.list();
		if (rows.isEmpty()) {
			return Optional.empty();
		}
		return Optional.of(new JobLog(jobId, rows.getFirst().pipelineRunId(),
				rows.stream().map(StoredRecord::record).toList()));
	}

	private static JobLogRecord toRecord(JobId jobId, ResultSet row) throws SQLException {
		return new JobLogRecord(jobId,
				new RunnerAssignment(row.getString("runner_id"), row.getString("runner_instance_id")),
				row.getLong("sequence"), row.getObject("observed_at", OffsetDateTime.class).toInstant(),
				JobLogRecord.Stream.valueOf(row.getString("stream")), row.getBytes("content"),
				row.getBoolean("end_of_output"), row.getBoolean("truncated"), row.getBoolean("incomplete"));
	}

	/** PostgreSQL keeps microseconds; truncating here avoids the driver rounding up. */
	private static OffsetDateTime utc(Instant instant) {
		return instant.truncatedTo(ChronoUnit.MICROS).atOffset(ZoneOffset.UTC);
	}

	private record StoredRecord(JobLogRecord record, Long pipelineRunId) {
	}
}
