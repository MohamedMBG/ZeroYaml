package io.zeroyaml.controlplane.execution;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.time.Instant;

import org.junit.jupiter.api.Test;

import io.zeroyaml.controlplane.domain.job.JobId;
import io.zeroyaml.controlplane.domain.job.RunnerAssignment;

/** Sequence, ownership, and budget rules shared by every Job log store. */
class JobLogProgressTest {
	private static final JobId JOB = JobId.newId();
	private static final RunnerAssignment RUNNER = new RunnerAssignment("runner-1", "instance-1");
	private static final Instant NOW = Instant.parse("2026-12-01T10:00:00Z");

	@Test
	void advancesThroughContiguousRecordsAndClosesAtTheFinalMarker() {
		var progress = JobLogProgress.opened(RUNNER);
		var first = progress.admit(chunk(1, 3));
		assertEquals(1L, first.record().sequence());
		assertEquals(new JobLogProgress(RUNNER, 1, 1, 3, false), first.next());
		var last = first.next().admit(end(2, false));
		assertFalse(last.record().incomplete());
		assertEquals(new JobLogProgress(RUNNER, 2, 2, 3, true), last.next());
		assertThrows(JobLogSequenceException.class, () -> last.next().admit(chunk(3, 1)));
	}

	@Test
	void refusesReplayedOrDecreasingSequencesAndOtherRunnerProcesses() {
		var progress = JobLogProgress.opened(RUNNER).admit(chunk(2, 1)).next();
		assertThrows(JobLogSequenceException.class, () -> progress.admit(chunk(2, 1)));
		assertThrows(JobLogSequenceException.class, () -> progress.admit(chunk(1, 1)));
		var restarted = new JobLogRecord(JOB, new RunnerAssignment("runner-1", "instance-2"), 3, NOW,
				JobLogRecord.Stream.STDOUT, new byte[] { 'x' }, false, false, false);
		assertThrows(JobLogSequenceException.class, () -> progress.admit(restarted));
	}

	@Test
	void marksAFinalMarkerIncompleteAfterAnyGap() {
		// A gap before the first stored record.
		assertTrue(JobLogProgress.opened(RUNNER).admit(chunk(2, 1)).next().admit(end(3, false)).record().incomplete());
		// A gap directly before the marker.
		assertTrue(JobLogProgress.opened(RUNNER).admit(chunk(1, 1)).next().admit(end(3, false)).record().incomplete());
		// An explicit flag is kept, and a contiguous log stays complete.
		assertTrue(JobLogProgress.opened(RUNNER).admit(end(1, true)).record().incomplete());
		assertFalse(JobLogProgress.opened(RUNNER).admit(end(1, false)).record().incomplete());
	}

	@Test
	void refusesOutputBeyondThePerJobBudget() {
		var nearlyFull = new JobLogProgress(RUNNER, 10, 10, JobLogRecord.MAX_OUTPUT_BYTES - 1, false);
		assertEquals(JobLogRecord.MAX_OUTPUT_BYTES, nearlyFull.admit(chunk(11, 1)).next().outputBytes());
		assertThrows(IllegalArgumentException.class, () -> nearlyFull.admit(chunk(11, 2)));
	}

	private static JobLogRecord chunk(long sequence, int size) {
		return new JobLogRecord(JOB, RUNNER, sequence, NOW, JobLogRecord.Stream.STDOUT, new byte[size], false, false, false);
	}

	private static JobLogRecord end(long sequence, boolean incomplete) {
		return new JobLogRecord(JOB, RUNNER, sequence, NOW, JobLogRecord.Stream.NONE, new byte[0], true, false, incomplete);
	}
}
