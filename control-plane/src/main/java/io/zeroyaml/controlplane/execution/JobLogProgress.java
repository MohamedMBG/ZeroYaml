package io.zeroyaml.controlplane.execution;

import java.util.Objects;

import io.zeroyaml.controlplane.domain.job.RunnerAssignment;

/**
 * Append position of one Job log, independent of where the log is stored.
 * Every store applies {@link #admit} under its own per-Job serialization, so
 * the sequence, ownership, and budget rules are decided in one place.
 *
 * @param openedBy the Runner process whose first record opened the log
 * @param lastSequence the highest stored sequence, or zero before the first record
 * @param recordCount stored records; lower than {@code lastSequence} after a delivery gap
 * @param outputBytes stored content bytes
 * @param ended whether the final marker is stored
 */
record JobLogProgress(RunnerAssignment openedBy, long lastSequence, int recordCount, int outputBytes, boolean ended) {

	JobLogProgress {
		Objects.requireNonNull(openedBy, "openedBy must be set");
	}

	static JobLogProgress opened(RunnerAssignment openedBy) {
		return new JobLogProgress(openedBy, 0, 0, 0, false);
	}

	/**
	 * Validates the next record and returns the record to store with the
	 * resulting position. Nothing changes when this throws.
	 *
	 * @throws JobLogSequenceException if the log is closed, belongs to another
	 *         Runner process, or the sequence does not increase
	 * @throws IllegalArgumentException if the record exceeds the per-Job output budget
	 */
	Admission admit(JobLogRecord record) {
		if (ended || !openedBy.equals(record.reportedBy())) {
			throw new JobLogSequenceException("log is closed or belongs to another Runner process");
		}
		if (record.sequence() <= lastSequence) {
			// Refusing instead of overwriting keeps every acknowledged record intact,
			// including when a disconnected sender replays an earlier sequence.
			throw new JobLogSequenceException("log sequence must increase");
		}
		// A sender cannot always tell that a chunk was lost, for example when only
		// the acknowledgment was lost. Normalize the final marker instead of
		// trusting a completeness claim that the stored records contradict.
		boolean missingRecords = record.sequence() > lastSequence + 1 || lastSequence > recordCount;
		var stored = record.endOfOutput() && missingRecords && !record.incomplete() ? record.markedIncomplete() : record;
		if (outputBytes + stored.contentSize() > JobLogRecord.MAX_OUTPUT_BYTES) {
			throw new IllegalArgumentException("log exceeds the per-Job output budget");
		}
		return new Admission(stored, new JobLogProgress(openedBy, stored.sequence(), recordCount + 1,
				outputBytes + stored.contentSize(), stored.endOfOutput()));
	}

	/** A record accepted for storage and the position after storing it. */
	record Admission(JobLogRecord record, JobLogProgress next) {
	}
}
