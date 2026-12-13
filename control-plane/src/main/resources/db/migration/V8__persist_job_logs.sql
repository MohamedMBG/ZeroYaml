-- Durable Job output. A log belongs to exactly one Job, and therefore to the
-- run that Job belongs to; the run is read through job.pipeline_run_id instead
-- of being copied here. job_log is the per-Job append position: its row lock
-- serializes appends for one Job without touching the job row, and its
-- counters enforce the per-Job budgets that every record must respect.
--
-- job_id deliberately has no foreign key to job. Checking one takes a
-- FOR KEY SHARE lock on the job row, which waits for every lifecycle update
-- holding that row FOR UPDATE, so log ingress would queue behind status
-- reconciliation. Ingress attributes each new log to an existing, assigned Job
-- before opening it, and Jobs are never deleted.
CREATE TABLE job_log (
    job_id UUID PRIMARY KEY,
    -- The Runner process that opened the log. Later records must match it.
    runner_id TEXT NOT NULL,
    runner_instance_id TEXT NOT NULL,
    last_sequence BIGINT NOT NULL,
    record_count INTEGER NOT NULL,
    output_bytes INTEGER NOT NULL,
    end_of_output BOOLEAN NOT NULL,
    opened_at TIMESTAMPTZ NOT NULL,
    last_received_at TIMESTAMPTZ NOT NULL,
    CONSTRAINT job_log_runner_check CHECK (
        char_length(runner_id) BETWEEN 1 AND 256 AND char_length(runner_instance_id) BETWEEN 1 AND 256
    ),
    CONSTRAINT job_log_progress_check CHECK (
        last_sequence BETWEEN 0 AND 257
        AND record_count BETWEEN 0 AND 257
        AND record_count <= last_sequence
        AND output_bytes BETWEEN 0 AND 1048576
    ),
    CONSTRAINT job_log_time_order_check CHECK (last_received_at >= opened_at)
);

-- One acknowledged observation. Content is stored after secret redaction and
-- is never updated: a record is either committed whole or not at all.
CREATE TABLE job_log_record (
    job_id UUID NOT NULL REFERENCES job_log(job_id),
    sequence BIGINT NOT NULL,
    stream VARCHAR(8) NOT NULL,
    observed_at TIMESTAMPTZ NOT NULL,
    received_at TIMESTAMPTZ NOT NULL,
    content BYTEA NOT NULL,
    end_of_output BOOLEAN NOT NULL,
    truncated BOOLEAN NOT NULL,
    incomplete BOOLEAN NOT NULL,
    PRIMARY KEY (job_id, sequence),
    CONSTRAINT job_log_record_sequence_check CHECK (sequence BETWEEN 1 AND 257),
    CONSTRAINT job_log_record_stream_check CHECK (stream IN ('NONE', 'STDOUT', 'STDERR')),
    CONSTRAINT job_log_record_shape_check CHECK (
        (end_of_output AND stream = 'NONE' AND octet_length(content) = 0)
        OR (NOT end_of_output AND stream <> 'NONE' AND octet_length(content) BETWEEN 1 AND 4096
            AND sequence <= 256 AND NOT truncated AND NOT incomplete)
    )
);
