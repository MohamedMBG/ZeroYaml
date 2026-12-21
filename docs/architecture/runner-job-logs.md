# Runner job logs

The Runner captures Job container stdout and stderr, masks recognized
credentials, and streams the output as structured records: stream, Runner
observation time, sequence, Job, and Runner process. The Control Plane stores
each record durably in PostgreSQL, associated with its Job and therefore with
the Job's pipeline run, and exposes it to operators; receiving output never
changes Job lifecycle state. Checkout output is excluded because Git
diagnostics can expose repository credentials. No host environment variables
are added to Job containers.

## Capture and delivery

The sandbox creates a non-TTY Job container, starts it, runs `docker wait`
alongside an Engine follow-logs request through `docker system dial-stdio`, and
removes the container after both finish. The CLI supplies the configured daemon
transport, including Windows named pipes, without adding a Docker SDK.
An exit observed before the execution deadline remains the command outcome
even if log following is interrupted by that deadline.
Following reads retained output even when the command exited before the CLI
attached. The Runner reads the HTTP response and decodes non-TTY Engine frames
into stdout and stderr. Docker CLI stderr is discarded separately, so a CLI
diagnostic cannot be attributed to the Job. Container bytes are masked and
forwarded line by line as frames arrive (see [Secret redaction](#secret-redaction)),
including stderr written before a cancelled follower exits. A follower error marks output incomplete without
copying pipe contents into execution diagnostics.
A follower process failure after a whole Engine frame also marks capture
incomplete. On ordinary end of output, the Runner closes the request pipe and
checks the CLI's exit status instead of killing it and hiding that status. The
CLI has at most five seconds to exit, within the follower's existing drain
bound. Malformed output, cancellation, and the capture limit still stop it
immediately; reaching the capture limit alone means truncated output, not a
capture failure. CLI diagnostics never enter the returned capture error.

`runner/internal/joblogs.Capture` serializes pipe observations and emits chunks
of at most 4096 raw bytes. Each stream coalesces writes into its own pending
chunk, which is sent when it is full, when any write arrives after it has
waited one minute, or when capture closes. A stream switch does not send a
partial chunk: interleaved line output, such as `set -x` traces or Maven
warnings on stderr between stdout lines, would otherwise spend one chunk per
line and exhaust the 256-chunk budget after a few KiB. Close flushes pending
chunks oldest first byte first, before the final marker, using its detached
context. No timer or background goroutine flushes idle output, so bytes
followed by silence wait for the next write or the end of output. The
one-minute age lets slow output reach storage while the Job runs, while 256
chunks still cover more than two hours of one-line-per-minute output on both
streams.
Partial lines, binary output, and split UTF-8 sequences
are preserved. Sequence starts at 1 and increases across both streams in send
order. `observed_at` is the Runner's UTC observation time of a chunk's first
byte, taken when the Runner first read the line that contains it, even if the
line was held back for masking. Timestamps may precede Control Plane Job creation because the two hosts
have independent clocks, and may move backwards if the Runner clock changes.
Bytes within each stream retain their order. Across streams, order is kept at
chunk granularity only: a full chunk of one stream can be sent before the
other stream's older, still-filling chunk, and lines of the two streams inside
overlapping chunks are not interleaved. Concurrent OS pipes could not
reconstruct exact cross-stream write order either. Consumers concatenate each
stream's bytes before decoding text.

Each chunk travels synchronously over the additive
`JobLogService.AppendJobLog` unary RPC with protocol, Job, Runner, and instance
identity on a dedicated mTLS listener. One Reporter owns a reusable,
concurrency-safe connection for all Jobs and closes it after execution drain.
Each call has a deadline from
`ZEROYAML_RUNNER_STATUS_REPORT_TIMEOUT` and respects the execution deadline.
Slow calls apply bounded backpressure without a background queue. No retries
are configured. A failed chunk is not retried. Later chunks are still sent after
a failure, and every acknowledged chunk resets the failure count. After two
consecutive data delivery failures for the same Job, data delivery pauses for
30 seconds: output observed meanwhile, including the other stream's pending
chunk, is dropped without a data RPC and the log is marked `truncated`. A
stream that lost output during the pause sends its pending chunk before its
next bytes start a new one, so no record joins output from before and after
the gap. The first chunk after the pause is a probe. Its success resumes delivery; its
failure pauses delivery again. A stalled ingress therefore costs at most one
deadline-bounded call per 30 seconds instead of consuming the execution
deadline one chunk at a time, while a transient refusal, such as
`RESOURCE_EXHAUSTED` from the ingress call limit or a short network interruption,
loses only the output of one pause. A send cancelled by the Runner itself (the
drain bound, a Job timeout, or a cancellation) is lost but not counted as a
failure, because it says nothing about the ingress; otherwise it could start a
pause that drops the pending chunks Close is meant to send. Such a send is
logged at debug level only, not as a delivery failure. A call that exceeds
its own deadline still counts and still warns. Sequence numbers are assigned only to sent
chunks, so drops leave no sequence gaps. Once the Job container start was
attempted, the final marker is always attempted.
Once the command has exited, the follower gets a fixed drain bound of 35
seconds. Delivery sends one chunk at a time; the bound fits a full 1 MiB backlog
at about 136 ms per acknowledgment. Following stops as soon as the 1 MiB or
256-chunk budget discards output, so the bound only matters while delivery is
slow. Slow but successful delivery would otherwise hold the container, the
concurrency slot, and the terminal status report until the execution deadline.
When the bound expires, the sandbox cancels in-flight and later data delivery,
stops the follower, and marks the output `incomplete`; pending bytes and the
final marker are still sent by Close. When `docker wait` fails without an
observed exit, the container may still be running, so the follower is stopped
the same way at once instead of waiting for the drain bound; the wait error is
the reported execution failure.
The final marker sets both `incomplete` and `truncated` when a data delivery was
not acknowledged; that chunk may have been retained if only its response was
lost. Sequence gaps describe missing observations without poisoning later calls.
Log delivery failures never replace the command's exit code or fail an otherwise successful Job.
Existing registration/status RPCs and field numbers are unchanged. The new
stream names are `JOB_LOG_STREAM_STDOUT` and `JOB_LOG_STREAM_STDERR` (numeric
values 1 and 2); generated Go and Java consumers use those names. No released
consumer uses the previous names from this unmerged PR.

After cleanup, the sandbox attempts one empty `end_of_output` marker, with
no stream, before the dispatcher reports terminal execution status:

| Marker | Meaning |
| --- | --- |
| `truncated` | Output exceeded 1 MiB or 256 chunks, a line was too long to mask, or a data delivery was not acknowledged. |
| `incomplete` | Capture/delivery failed, or execution was cancelled, timed out, or could not execute after the Job container start was attempted. |
| No final marker | The Job container was never started, or output completeness is unknown because the Runner or transport stopped. |

Non-zero command exit alone does not make output incomplete. An empty command
output still has a final marker. When execution ends before the Job container
start is attempted (workspace creation, checkout, or Job container creation
failed, or the execution was stopped first), no command output can exist, so no
record is sent: the reader answers `404` and nothing is stored. The
terminal status report carries the failure. A failed start still gets a final
marker, because the command may have run. Final delivery uses a detached context, so
cancellation can still be reported, and every call keeps its own timeout. The
whole close (at most the two pending chunks and the final marker) has one
overall bound of five seconds, including after a Job timeout; without it, a slow
ingress could delay the terminal status report by three call timeouts. The
pending chunks may use only the first half of the remaining close bound, so one
slow chunk send cannot leave the final marker without time to be delivered; a
chunk cut off by that share is lost, and the marker reports the output as
incomplete and truncated. The marker stays last because the Control Plane
refuses records after a final marker. Output delivery after command exit
therefore takes at most 35 + 5 = 40 seconds, excluding container cleanup.
When dispatch is cancelled, the close is instead bounded by one second or a
fifth of `ZEROYAML_RUNNER_SHUTDOWN_TIMEOUT`, whichever is shorter, to reserve
shutdown time for terminal status reporting after cleanup.
If shutdown starts during an existing close, pending sends are cancelled
immediately and the remaining close is capped by that shorter bound. The final
marker keeps the remaining window; a cancelled pending chunk marks it
incomplete and truncated. If the normal close deadline is earlier, it still
wins. The shutdown watcher and its timer are released when close finishes.
The process shutdown budget still bounds the overall drain. Capture state
locks are never held over network I/O. Closing cancels an active data call,
waits for its completion under the caller's context, then attempts the final
marker; marking an output-source error does not wait for delivery.

## Secret redaction

Recognized credentials are replaced by `***` before output leaves the Runner,
and again before the Control Plane stores it. The rules recognize credentials
that ZeroYAML itself handles or that commonly reach build output:

| Rule | Example input | Stored as |
| --- | --- | --- |
| URL user information of at least three characters | `https://ci:token@host/repo.git` | `https://***@host/repo.git` |
| HTTP authorization value of any scheme, to the end of the line | `Authorization: Negotiate YIIZ...` | `Authorization: ***` |
| Bearer token of at least 16 characters | `bearer eyJhbGciOi...` | `bearer ***` |
| GitHub token (`ghp_`, `gho_`, `ghu_`, `ghs_`, `ghr_`, `github_pat_`) | `GITHUB_TOKEN=ghp_...` | `GITHUB_TOKEN=***` |
| PEM private key block, including one still open at the end | `-----BEGIN RSA PRIVATE KEY-----` ... | `***` |

Public keys, certificates, `git@host:repo` addresses, and e-mail addresses are
not masked. Every rule replaces at least as many bytes as it writes, so the
Control Plane never grows a chunk beyond 4096 bytes. Bytes outside a match, including
invalid UTF-8, are unchanged.

An authorization value is masked to the end of its line, whatever the scheme,
because some schemes, such as Digest, carry several quoted parameters. Anything
printed after the header on the same line, such as the rest of a `curl`
command, is masked with it.

`runner/internal/joblogs.SecretFilter` masks each stream before chunking. It
holds back the current partial line and masks whole lines, so a credential
written in several pieces is still recognized. A line is never split before it
is masked. A line longer than 64 KiB is replaced by
`[output line omitted: too long to mask safely]`, and the log is marked
`truncated`, because a cut could separate a credential from the context that
identifies it. A private key block spans lines: once a line opens one, every
following line is masked until a line closes it, or until the end of output,
including when the opening marker is inside an omitted line.

A partial line is released at its terminator (`\n` or `\r`) or when the stream
ends cleanly, so output without a line ending, such as a prompt, can reach the
Control Plane late. It keeps the time its first byte was observed. A line still
open when the follower fails, is stopped by a cancellation or the drain bound,
or when a capture budget runs out is dropped and the log is marked `truncated`,
because the Runner stopped reading it and the cut may lie inside a credential.

The Runner also masks known credential values of any length, wherever they
appear: the password embedded in an `http` or `https` repository location, or
the user name when it is the only credential, in decoded form, in canonical
percent-encoded form, and as spelled in the location, because parsing
normalizes escapes such as `%2f`. A very short value also masks unrelated
output that contains it; use a longer credential if that makes logs
unreadable.

`JobLogRedaction` applies the same rules to each received chunk before it is
stored. It checks chunks one by one, so it cannot recognize a credential split
across two of them, such as a private key. The Control Plane therefore stores
only records whose sender sets `credentials_masked`, which declares that the
output was masked before it was split. Both rule sets must stay identical;
their tests share the same vectors.

### Upgrading Runners

`credentials_masked` (field 12 of `AppendJobLogRequest`) is an additive
`runner.v1` change. Runners that predate it do not mask, so an upgraded Control
Plane answers each of their log records with `FAILED_PRECONDITION`, logs a
warning with the Runner and Job identity, and stores nothing. Their Jobs still
run and report status, but have no logs until the Runner is upgraded. Upgrade
Runners first to avoid that gap: an older Control Plane ignores the field.

Redaction recognizes patterns, not every secret: a password printed on its
own, outside a URL or authorization header, is stored as printed unless the
Runner knows it. Docker's own log files on the Runner host still hold the
unmasked output while the Job container exists; they are deleted with the
container.

## Resource and retention bounds

Capture sends at most 256 data chunks plus one final marker, keeping only one
pending chunk and one partial line of at most 64 KiB per stream, an eight-byte frame header, and a fixed 4096-byte
frame buffer in Runner memory, alongside fixed CLI pipe buffers. A chunk counts
against the budget when it starts, so both streams' pending chunks always fit.
Two separate 1 MiB budgets are shared by stdout and stderr: one for the raw
output read from the container, before masking, and one for the masked output
that is delivered. The first bounds the masking work even when masking shrinks
the output, and the second holds when masking a short known credential grows it.
Output read during a delivery pause counts against the raw budget. Short writes and stream
switches share chunks; only age-based flushes of slow output spend partial
chunks. Once the budget discards output, the capture writer returns
`joblogs.ErrOutputLimit` and the follower stops reading, so output beyond the
budget costs no further Engine stream reads or delivery handshakes. The
container writes to its log driver rather than to the follower, so stopping
never blocks the command. When delivery is
enabled, the Runner overrides the daemon default with the `local` Job log driver
to provide readable, bounded Engine logs, with `max-size=10m`
and `max-file=2`, compression disabled; its files are deleted with the
container, and use at most 20 MB of daemon disk per Job. The second file keeps
the rotated file readable for a follower held back by delivery backpressure; a
single file is replaced in place on rotation. A command that emits more than
that buffer before following starts may lose its earliest bytes. Capture marks
only its own budget overflow and delivery loss as `truncated`; such a
daemon-side loss is not detected or flagged.

Rotation while following is therefore a best-effort boundary: a follower delayed by
delivery backpressure may still fall behind the retained files. The Engine stream has
no source byte offsets, so capture cannot detect a daemon-side gap or mark it
`incomplete`/`truncated` unless a separate capture limit or error occurs. Those
flags describe observed capture and delivery, not guaranteed lossless Docker
retention. Because following stops once the 1 MiB budget is spent, a loss can
only affect output the follower had not read by then. `TestDockerLogRotationWithBlockedFollower` pauses the reader before
releasing a container to emit 32 MiB through the production `local` options,
waits for exit, then resumes the reader. On Docker Engine 29.8.2, all
33,554,442 generated bytes were observed with no follower error, both with a
single file (2026-10-29) and with the current two files (2026-11-01): the
proposed mid-stream loss was not reproduced. This result does not guarantee
behavior across daemon versions or other backpressure schedules. The fixture
now fails on any byte-count mismatch, so a future loss in this tested schedule
cannot silently pass as a successful measurement.

The Control Plane checks field bounds (including a 256-character maximum per
Runner identity field), protobuf timestamp validity, the masking declaration
(see [Secret redaction](#secret-redaction)), the
existing Job's assigned Runner process, and strictly increasing sequences. The
Control Plane records that assignment when it dispatches the Job, before
`RunJob` is sent, so output is accepted from the first chunk. A Job that was
never dispatched has no assignment, and its logs are refused. The first record
of a Job is attributed with a read-only `JobStore.find`: the assignment never
changes once set. It then opens the Job's log for that Runner process; later
records are checked against the opened log without reading the Job. A first
record for a terminal Job is refused, because the Runner sends its final marker
before the terminal status report. Log ingress never locks or updates the
PostgreSQL Job row. Unknown Jobs return `NOT_FOUND`; malformed records return
`INVALID_ARGUMENT`; unmasked output, wrong assignment, sequence conflicts, and
post-final records return `FAILED_PRECONDITION`. Unexpected storage failures return
`INTERNAL`, without exposing storage details to the caller; the server logs the
exception and parsed Job identity at error level without logging chunk content.

`JobLogStore` is the application-facing storage boundary, and
`JdbcJobLogStore` stores output in the V9 tables `job_log` and
`job_log_record` (see [Job persistence](./job-persistence.md#v9-job-output)).
`job_log` holds one row per Job: the Runner process that opened the log, the
last sequence, and the stored record and byte counts. Each append runs in one
transaction that locks that row, checks the record with `JobLogProgress`,
inserts the record, and advances the counters, so a record is stored whole or
not at all, and concurrent records of one Job are checked in order. A call is
acknowledged only after that transaction commits. Each Job is bounded to
1 MiB of stored content and 257 records; there is no eviction and no
cross-Job capacity limit, and no record is ever rewritten. Receipt time is
recorded from the Control Plane clock; timestamps are stored with microsecond
precision.

Disconnects and restarts cannot corrupt stored output:

- A Runner that disconnects mid-stream leaves every acknowledged record in
  place. Without a final marker, completeness stays unknown.
- A restarted Runner process has a new instance and starts again at sequence 1.
  Its records are refused for a log opened by the earlier process, so they
  cannot replace or interleave with its output.
- A replayed or decreasing sequence is refused, so a record is never stored
  twice or overwritten.
- A Control Plane restart loses nothing: the next record continues from the
  stored sequence.
- A failure inside an append rolls the whole append back.

Data chunks may skip missing sequence numbers after a delivery failure; a final
marker following any gap is stored as incomplete, even if the sender reports
complete delivery, because only part of the output was stored. The server
preserves the sender's sequence, timestamp, and truncation flag.

## Reading stored output

`GET /api/v1/jobs/{jobId}/logs` returns the stored output of one Job through
`JobLogStore.find`, together with the pipeline run the Job belongs to. It is disabled until `zeroyaml.job-logs.read.token`
(`ZEROYAML_JOB_LOGS_READ_TOKEN`) is set to a token of at least 32 characters;
while it is unset or empty, every request answers `404`, like an absent
endpoint. A token that is only whitespace, or that has surrounding whitespace,
fails startup instead, because it usually means a secret rendered empty. Logs can
contain secrets printed by user commands, so reading always requires
`Authorization: Bearer <token>`. The scheme name is case-insensitive
(RFC 7235); the token is not. The token check runs before the Job identity is
parsed and compares SHA-256 digests in constant time. One shared token is the
smallest viable control while the Control Plane has no user authentication;
anyone holding it can read every stored log, so store and rotate it like the
webhook secret. Rotating it means restarting with a new value.

Enabling the reader also requires native HTTPS on the Control Plane's HTTP
server and explicit `server.forward-headers-strategy=NONE`. Startup fails if
`server.ssl` is absent or disabled, or the forwarded-header strategy is unset,
`NATIVE`, or `FRAMEWORK`. An unset strategy is refused because cloud environments
can otherwise enable header trust implicitly. Provision a trusted HTTP server
certificate and private key outside source control; these are separate from the
gRPC log-ingress credentials. For example, place these settings in external Spring
Boot configuration, alongside a separately supplied read token:

```properties
server.port=8443
server.ssl.enabled=true
server.ssl.certificate=file:/run/zeroyaml/tls/http.crt
server.ssl.certificate-private-key=file:/run/zeroyaml/tls/http.key
server.forward-headers-strategy=NONE
```

Spring Boot also supports keystores and SSL bundles; see its
[HTTPS configuration guide](https://docs.spring.io/spring-boot/4.0/how-to/webserver.html#howto.webserver.configure-ssl).
TLS-terminating proxies must re-encrypt their connection to the Control Plane.
Forwarded headers never authorize plaintext access. Even if a deployment adds a
plaintext connector, enabled reads on it return an empty `403` before checking
the bearer token, parsing the Job identity, or reading storage. The reader
does not redirect or challenge plaintext requests. Clients must use HTTPS from
the first request: rejecting a request cannot recover credentials already sent
in plaintext. No loopback exception exists. An unset read token still disables
the reader with `404` and leaves local HTTP development available.

| Status | Meaning |
| --- | --- |
| `200` | Stored data chunks in sequence order and the Job's run, `Cache-Control: no-store`. |
| `400` | The Job identity is not a UUID. |
| `401` | Missing, malformed, or wrong bearer token (`WWW-Authenticate: Bearer`). |
| `403` | Enabled reader accessed over plaintext, regardless of credentials or forwarded headers. |
| `404` | Reader disabled, or output unknown or not yet received. |

```json
{
  "jobId": "1b4e28ba-2fa1-11d2-883f-0016d3cca427",
  "runId": 42,
  "endOfOutput": true,
  "truncated": false,
  "incomplete": false,
  "records": [
    { "sequence": 1, "stream": "STDOUT", "observedAt": "2026-10-31T10:00:00Z", "content": "aGVsbG8K" }
  ]
}
```

`runId` is the pipeline run the Job belongs to, as used by
`/api/v1/pipeline-runs/{id}`, or `null` for a Job outside a run. `content` is
base64 of the stored bytes, after redaction, so binary output and split UTF-8 survive;
concatenate each stream's decoded bytes before decoding text. `endOfOutput` is
false while the Job runs or when its final marker was lost; `truncated` and
`incomplete` are then `null` because completeness is unknown. A response holds at
most 1 MiB of output. Reads are logged with the Job identity and record count,
never with content. Rejected reads are counted and logged as one warning at
most once per minute, so unauthenticated callers cannot grow the operational
log without bound; the warning carries the number of rejections since the
previous one and never the presented credential.

Output can still contain secrets that no redaction rule recognizes (see
[Secret redaction](#secret-redaction)). Payloads are carried only in the log contract and never
copied into execution status diagnostics or service operational logs. Remote
delivery-error descriptions are also excluded from operational logs.

## Authentication and configuration

Log delivery is disabled by default on both services. The log service is never
registered on the existing plaintext registration/status listener. The separate
listener requires mutual TLS using gRPC transport credentials
([gRPC authentication guide](https://grpc.io/docs/guides/auth/)); there is no
insecure mode. A partial configuration or unreadable/invalid certificate fails
startup rather than silently downgrading delivery. A Runner with delivery disabled
keeps the daemon default log driver, starts no log follower, and still reports
execution status.

Provision certificates outside the repository through the deployment's PKI:

- The server certificate must match the host in the Runner's log address and be
  trusted by the configured server CA.
- Each Runner client certificate must be trusted by the Control Plane client CA,
  permit client authentication, and carry exactly one Runner URI SAN of the form
  `urn:zeroyaml:runner:<runner_id>`, for example `urn:zeroyaml:runner:local-runner`.
  The URI suffix must exactly match the configured Runner ID. Certificates without
  that identity are rejected, regardless of their subject/common name.
- The authenticated Runner ID must match the request's Runner ID. The Job must
  also be assigned to that exact `(runner_id, instance_id)` pair. A certificate
  authorizes its Runner ID across process restarts; instance attribution remains
  checked against the authoritative assignment. Protect its private key accordingly.
- Keep private keys out of Job containers, source control, and operational logs.
  Rotate certificates by provisioning replacement files and restarting the service.
  Changes to registration/status authentication remain outside this log-ingress fix.

The assignment that log attribution checks is recorded at dispatch (#30). A
status report cannot create or replace it: `ReportJobStatus` refuses a report
for a queued Job that was never dispatched, so a holder of another Runner's
certificate can no longer claim a `QUEUED` Job by reporting `RUNNING` for it.
`ReportJobStatus` itself is still plaintext and unauthenticated. A sender that
knows a dispatched Job's `runner_id` and `instance_id` can still report status
for that Job. Authenticating the status RPC belongs to Phase 6 transport
security.

| Service | Setting | Purpose |
| --- | --- | --- |
| Control Plane | `zeroyaml.job-logs.port` / `ZEROYAML_JOBLOGS_PORT` | Dedicated log port, for example 50053; no default. |
| Control Plane | `zeroyaml.job-logs.certificate` / `ZEROYAML_JOBLOGS_CERTIFICATE` | PEM server certificate chain path. |
| Control Plane | `zeroyaml.job-logs.private-key` / `ZEROYAML_JOBLOGS_PRIVATEKEY` | PEM server private key path. |
| Control Plane | `zeroyaml.job-logs.client-ca` / `ZEROYAML_JOBLOGS_CLIENTCA` | PEM CA bundle for Runner client certificates. |
| Runner | `ZEROYAML_JOB_LOGS_ADDRESS` | Dedicated log host:port matching the server certificate; no default. |
| Runner | `ZEROYAML_JOB_LOGS_CERTIFICATE` | PEM Runner client certificate chain path. |
| Runner | `ZEROYAML_JOB_LOGS_PRIVATE_KEY` | PEM Runner private key path. |
| Runner | `ZEROYAML_JOB_LOGS_CA` | PEM CA bundle for server verification. |
| Control Plane | `zeroyaml.job-logs.read.token` / `ZEROYAML_JOB_LOGS_READ_TOKEN` | Bearer token for the read endpoint, at least 32 characters; unset or empty disables reading, whitespace fails startup. |

The server limits incoming log messages to 8192 bytes (including metadata fields
in the protobuf record) and TLS handshakes to five seconds. Calls run on a fixed
pool of 8 worker threads instead of grpc-java's unbounded cached executor: each
call is one short PostgreSQL transaction, so more threads would mostly wait for
database connections. At most 64 calls run at once, covering 64 Jobs producing
output at the same time, because each Runner sends one call at a time per Job.
Further calls are answered
`RESOURCE_EXHAUSTED` immediately, before the certificate identity check, and the Runner treats
them like any other lost chunk. One connection may open at most 8 concurrent
streams; a Runner's further calls wait on its side under HTTP/2 flow control.
The call limit itself runs on the pool, so a refused call still takes a queue
slot for its start task. grpc-java serializes each call's events into at most
one queued task, plus one cancellation task when the call fails. The work queue
of 512 tasks therefore holds two tasks for each of the 64 admitted calls plus
the start tasks of 48 connections at their stream cap. A task beyond that is
rejected: grpc-java discards it and resets the stream instead of delivering
`UNAVAILABLE`, so the call never sees its close or cancel events. The call
limit therefore also releases each permit when the transport closes the
stream, through a stream tracer that does not depend on the pool, and a
rejected task cannot leak a permit. A caller-runs policy is deliberately not
used, because the caller is the Netty event loop. The Runner-facing
registration/status server applies the same pool, call limit, and stream
tracer through `BoundedGrpcExecutor` and `ConcurrentCallLimit`, with its own
bounds (see [`job-status-contract.md`](./job-status-contract.md)). Invalid or missing
client credentials fail the handshake. A verified certificate without the Runner
URI SAN returns `UNAUTHENTICATED`; a different authenticated Runner ID returns
`PERMISSION_DENIED`, without retaining content. Payload validation and assignment
checks still apply after authentication.

## Verification

The normal Runner suite covers both streams, raw bytes, deterministic sequence
context, concurrent writes, empty output, large output, interleaved line output
within the chunk budget, the chunk-count limit, failed execution, cancellation,
capture errors, failure-count reset, the delivery cooldown and its recovery
probe, separate chunks on each side of a cooldown gap, locally cancelled sends
that do not start a cooldown or log a delivery warning, deadline stops
without a capture warning, gRPC
deadlines, age-based flushing of slow output, the drain bound
after command exit, a failed `docker wait` that stops the follower without
waiting for that bound, the follower stopping once the capture budget is spent,
no final marker before the Job container starts, an allocation-free write into
a pending chunk, the close bound on completed, timed-out, and cancelled
executions, the final-marker reserve when a pending chunk send stalls, log endpoint validation at configuration load, and payload exclusion
from operational logs. Runner redaction tests cover every rule and the
ordinary output it must leave alone, credentials written in pieces, partial
lines held until their terminator or the end of the stream, private key blocks
across lines and left open, known repository credentials, over-long lines,
invalid UTF-8, the capture limit, and a held line retained after delivery
stopped; a sandbox test masks a repository credential end to end. Control
Plane transport tests cover byte
fidelity, assignment validation, sequence rules, timestamp and payload bounds,
the 1 MiB limit, output of many Jobs stored without eviction, redaction before
storage, a restarted Runner process and a replayed sequence that cannot replace
stored output, shared protocol and timestamp validation, the
concurrent call limit and permit release, including after executor rejection,
the authenticated read endpoint with case-insensitive scheme matching,
whitespace-token refusal, and rate-limited rejection warnings. Reader regressions
cover startup refusal without native TLS or with forwarded-header trust, real
HTTPS access with a trusted temporary certificate, and plaintext refusal on an
additional connector despite forged forwarding headers, and the run of the Job
in the response. Tests also cover
immutable records, stored output of failed Jobs, and refused records for
terminal Jobs. PostgreSQL tests of `JdbcJobLogStore` cover structured records
with their Job and run, a Job outside a run, a Control Plane restart, a Runner
disconnect and restart, rollback of a failed append, concurrent first records,
the full per-Job budget, and credentials absent from the stored bytes; shared
`JobLogProgress` and `JobLogRedaction` unit tests cover the sequence and
masking rules. Regression tests also cover independent
host clocks, sequence gaps after loss, cancellation of blocked delivery,
connection reuse, TLS trust, forged certificate/request identities, read-only
PostgreSQL attribution and log opening during a locked lifecycle update, and storage failures. Test
certificates and keys are generated in temporary storage; none are checked in.

The isolated real-Docker test needs the Docker CLI, a running daemon, and
`alpine:3.22`. It exercises the Job container directly without checkout:

```powershell
Push-Location runner
$env:ZEROYAML_RUNNER_DOCKER_TESTS = '1'
go test -count=1 -run '^TestDockerExecutionLogCapture$' ./internal/sandbox/
go test -count=1 -v -run '^TestDockerLogRotationWithBlockedFollower$' ./internal/sandbox/
Remove-Item Env:ZEROYAML_RUNNER_DOCKER_TESTS
Pop-Location
```
