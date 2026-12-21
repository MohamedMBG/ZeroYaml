package io.zeroyaml.controlplane.execution;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import io.zeroyaml.controlplane.domain.job.JobId;

/**
 * Process-local Job log storage for focused transport and reader tests. It
 * applies the same {@link JobLogProgress} rules as {@link JdbcJobLogStore},
 * which has its own PostgreSQL tests; it knows no runs.
 */
class InMemoryJobLogStore implements JobLogStore {
	private final Map<JobId, StoredLog> logs = new HashMap<>();

	@Override
	public synchronized void append(JobLogRecord record) {
		boolean opened = logs.putIfAbsent(record.jobId(), new StoredLog(JobLogProgress.opened(record.reportedBy()))) == null;
		try {
			appendIfPresent(record);
		} catch (RuntimeException exception) {
			// Like the PostgreSQL transaction, a refused first record opens nothing.
			if (opened) {
				logs.remove(record.jobId());
			}
			throw exception;
		}
	}

	@Override
	public synchronized boolean appendIfPresent(JobLogRecord record) {
		var log = logs.get(record.jobId());
		if (log == null) {
			return false;
		}
		var admission = log.progress.admit(record);
		log.records.add(admission.record());
		log.progress = admission.next();
		return true;
	}

	@Override
	public synchronized Optional<JobLog> find(JobId jobId) {
		var log = logs.get(jobId);
		return log == null ? Optional.empty() : Optional.of(new JobLog(jobId, null, log.records));
	}

	/** Returns the stored records, or an empty list when the Job has no log. */
	synchronized List<JobLogRecord> records(JobId jobId) {
		return find(jobId).map(JobLog::records).orElse(List.of());
	}

	private static final class StoredLog {
		private final List<JobLogRecord> records = new ArrayList<>();
		private JobLogProgress progress;

		private StoredLog(JobLogProgress progress) {
			this.progress = progress;
		}
	}
}
