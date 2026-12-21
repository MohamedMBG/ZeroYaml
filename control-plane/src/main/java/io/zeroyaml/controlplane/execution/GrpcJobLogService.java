package io.zeroyaml.controlplane.execution;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import io.grpc.Status;
import io.grpc.stub.StreamObserver;
import io.zeroyaml.contracts.runner.v1.AppendJobLogRequest;
import io.zeroyaml.contracts.runner.v1.AppendJobLogResponse;
import io.zeroyaml.contracts.runner.v1.JobLogServiceGrpc;
import io.zeroyaml.controlplane.domain.job.JobId;

/**
 * Bounded log ingress registered only on the authenticated TLS listener. A
 * call is acknowledged only after its record is committed, so an
 * acknowledged record survives a Runner disconnect or Control Plane restart.
 *
 * <p>Records are refused unless the Runner declares that it masked credentials
 * before splitting the output. {@link JobLogRedaction} checks records one by
 * one, so a private key or token that an older Runner split across records
 * would otherwise be stored in clear text. Such a Runner delivers no logs
 * until it is upgraded; its Jobs are unaffected.</p>
 */
class GrpcJobLogService extends JobLogServiceGrpc.JobLogServiceImplBase {
	private static final Logger log = LoggerFactory.getLogger(GrpcJobLogService.class);
	private final JobLogRecorder recorder;

	GrpcJobLogService(JobLogRecorder recorder) { this.recorder = recorder; }

	@Override
	public void appendJobLog(AppendJobLogRequest request, StreamObserver<AppendJobLogResponse> observer) {
		JobId jobId = null;
		try {
			var principal = JobLogAuthentication.RUNNER_ID.get();
			if (principal == null) {
				observer.onError(Status.UNAUTHENTICATED.withDescription("Runner certificate required").asRuntimeException());
				return;
			}
			var record = toRecord(request);
			jobId = record.jobId();
			if (!principal.equals(record.reportedBy().runnerId())) {
				observer.onError(Status.PERMISSION_DENIED.withDescription("Runner certificate identity mismatch").asRuntimeException());
				return;
			}
			if (!request.getCredentialsMasked()) {
				log.warn("Refused Job log record from a Runner that does not mask credentials; upgrade it: runnerId={} jobId={}",
						principal, jobId);
				observer.onError(Status.FAILED_PRECONDITION.withDescription("Runner does not mask credentials in Job output")
						.asRuntimeException());
				return;
			}
			if (!recorder.append(record)) {
				observer.onError(Status.NOT_FOUND.withDescription("Job is unknown").asRuntimeException());
				return;
			}
			observer.onNext(AppendJobLogResponse.getDefaultInstance());
			observer.onCompleted();
		} catch (IllegalArgumentException exception) {
			observer.onError(Status.INVALID_ARGUMENT.withDescription("Invalid job log record").asRuntimeException());
		} catch (JobLogAttributionException | JobLogSequenceException exception) {
			observer.onError(Status.FAILED_PRECONDITION.withDescription("Job log attribution or sequence conflict").asRuntimeException());
		} catch (RuntimeException exception) {
			log.error("Job log storage failed for jobId={}", jobId, exception);
			observer.onError(Status.INTERNAL.withDescription("Job log storage failed").withCause(exception).asRuntimeException());
		}
	}

	private static JobLogRecord toRecord(AppendJobLogRequest request) {
		RunnerRequestValidation.requireSupportedProtocolVersion(request.getProtocolVersion());
		var observedAt = RunnerRequestValidation.toRequiredInstant(request.hasObservedAt(), request.getObservedAt(), "observed_at");
		if (request.getContent().size() > JobLogRecord.MAX_CHUNK_BYTES) {
			throw new IllegalArgumentException("chunk is too large");
		}
		var stream = switch (request.getStream()) {
			case JOB_LOG_STREAM_UNSPECIFIED -> JobLogRecord.Stream.NONE;
			case JOB_LOG_STREAM_STDOUT -> JobLogRecord.Stream.STDOUT;
			case JOB_LOG_STREAM_STDERR -> JobLogRecord.Stream.STDERR;
			case UNRECOGNIZED -> throw new IllegalArgumentException("unknown output stream");
		};
		return new JobLogRecord(RunnerRequestValidation.toJobId(request.getJobId()),
				RunnerRequestValidation.toRunnerAssignment(request.getRunnerId(), request.getInstanceId()), request.getSequence(),
				observedAt, stream,
				request.getContent().toByteArray(), request.getEndOfOutput(), request.getTruncated(), request.getIncomplete());
	}
}
