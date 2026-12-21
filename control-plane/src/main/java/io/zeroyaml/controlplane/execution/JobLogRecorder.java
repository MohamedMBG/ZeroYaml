package io.zeroyaml.controlplane.execution;

import java.util.Objects;

import org.springframework.stereotype.Component;

/**
 * Masks recognized credentials and attributes a new log through a read-only
 * Job lookup. Assignment is immutable once execution starts, so later records
 * are checked against the Runner process stored with the open log.
 */
@Component
class JobLogRecorder {
	private final JobStore jobs;
	private final JobLogStore logs;

	JobLogRecorder(JobStore jobs, JobLogStore logs) {
		this.jobs = Objects.requireNonNull(jobs);
		this.logs = Objects.requireNonNull(logs);
	}

	boolean append(JobLogRecord received) {
		// Mask before the first storage call, so no path writes unmasked content.
		var record = JobLogRedaction.redact(received);
		if (logs.appendIfPresent(record)) {
			return true;
		}
		return jobs.find(record.jobId()).map(job -> {
			if (job.runnerAssignment().isEmpty() || !job.runnerAssignment().get().equals(record.reportedBy())) {
				throw new JobLogAttributionException();
			}
			// The Runner sends its final marker before the terminal status report,
			// so a legitimate first record never reaches a terminal Job. Refusing it
			// keeps a finished Job from gaining a log after the fact. The check and
			// the append are separate transactions, so a Job that finishes between
			// them can still open its log. The marker order above keeps that rare.
			if (job.status().isTerminal()) {
				throw new JobLogSequenceException("log is closed because the Job has finished");
			}
			// Runner and Control Plane clocks are independent. Sequence orders
			// observations without comparing timestamps from different hosts.
			logs.append(record);
			return true;
		}).orElse(false);
	}
}
