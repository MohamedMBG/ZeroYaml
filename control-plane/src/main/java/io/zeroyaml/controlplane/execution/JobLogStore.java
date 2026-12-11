package io.zeroyaml.controlplane.execution;

import java.util.List;
import java.util.Objects;
import java.util.Optional;

import io.zeroyaml.controlplane.domain.job.JobId;

/**
 * Application boundary for durable command output, separate from Job state.
 * Each append is atomic: a record is stored whole with its updated append
 * position, or nothing changes. Records are never rewritten after they are
 * acknowledged, so a sender that disconnects, restarts, or replays an earlier
 * sequence cannot corrupt output that is already stored.
 */
interface JobLogStore {
	/**
	 * Opens the log for the record's Runner process if no log exists yet, then
	 * appends the record. Callers must have verified the record's attribution to
	 * the Job before calling this. A final marker after any sequence gap is
	 * stored as incomplete.
	 *
	 * @throws JobLogSequenceException if the log is closed, belongs to another
	 *         Runner process, or the sequence does not increase
	 * @throws IllegalArgumentException if the record exceeds the per-Job output budget
	 */
	void append(JobLogRecord record);

	/**
	 * Appends only to a log that is already open, enforcing its Runner identity
	 * and sequence. Returns false without mutation if no log exists, so the
	 * caller must verify authoritative attribution before opening one.
	 *
	 * @throws JobLogSequenceException under the same conditions as {@link #append}
	 * @throws IllegalArgumentException under the same conditions as {@link #append}
	 */
	boolean appendIfPresent(JobLogRecord record);

	/** Returns the stored output of one Job in sequence order, or empty if none was received. */
	Optional<JobLog> find(JobId jobId);

	/**
	 * Stored output of one Job.
	 *
	 * @param jobId the Job that produced the output
	 * @param pipelineRunId the run the Job belongs to, or {@code null} for a Job outside a pipeline run
	 * @param records at least one record, in sequence order; immutable
	 */
	record JobLog(JobId jobId, Long pipelineRunId, List<JobLogRecord> records) {
		public JobLog {
			Objects.requireNonNull(jobId, "jobId must be set");
			records = List.copyOf(records);
			if (records.isEmpty()) {
				throw new IllegalArgumentException("a stored log has at least one record");
			}
		}
	}
}
