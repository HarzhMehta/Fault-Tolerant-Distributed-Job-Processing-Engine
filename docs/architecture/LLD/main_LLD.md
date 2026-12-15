# Aglet Main LLD

**Status:** Draft. This is a conceptual LLD for the distributed core, not a
claim that the current Stage 1 code implements it. Concrete HTTP schemas,
message serialization, Java packages, database tables, and timing constants
will be finalized in the implementation phase.

See [main_HLD.md](../HLD/main_HLD.md) for system boundaries and
[overall-hld.md](../overall-hld.md) for the component diagram.

## 1. LLD boundary

This design describes how the distributed core should preserve its invariants
across service and process boundaries. It does not replace the completed
single-process Stage 1 prototype or prescribe its classes.

CSV reconciliation, document OCR, and local-model JSON extraction are built-in
workload modules. The engine operates on generic jobs, task types, dependency
edges, attempts, leases, and artifact references; it does not interpret
workload-specific results.

The initial CSV workload reconciles a bank-statement artifact against a
ledger artifact. Both inputs use the same `transaction_id` or `utr_number`
header, plus `customer_id`, `amount`, and `currency`. Planning partitions by
the shared key; duplicate keys are reported as ambiguous and not paired.
Matched amounts are compared as ledger minus bank statement. Invalid rows are
reported while processing continues, and currency conversion is out of scope.

The OCR workload accepts one PDF or raster-image artifact per job. Text-based
PDFs use PDFBox extraction; scanned PDF pages are rendered and sent to
Tesseract, while raster images go directly to Tesseract. The optional
`language` parameter defaults to `eng`; each worker must have Tesseract and the
requested language data installed.

The LLM workload consumes a UTF-8 text artifact up to 100 KB plus an extraction
instruction, calls the configured local Ollama chat endpoint with JSON mode,
and stores a validated JSON object. The initial implementation handles one
artifact per job; batching, model-aware worker selection, and model caching
remain extensions.

## 2. Logical modules

These are responsibility boundaries. They may become Maven modules or
packages later; the final build layout is not decided.

| Logical module | Main responsibilities |
|---|---|
| Client API | Stream artifact uploads, validate the request envelope, create jobs, query status/results, accept cancellation requests. |
| Planner | Select a built-in planner by workload type, validate workload input, produce and validate a DAG, persist it idempotently by job ID. |
| Coordinator | Elect/confirm active leadership, find ready work, create attempts, monitor leases, process results, release dependents, recover expired work. |
| Worker runtime | Consume assignments, obtain persisted claims, renew leases, invoke a registered task handler, write attempt artifacts, publish results. |
| Workload modules | Implement a planner and task handlers for one workload without owning generic scheduling or persistence rules. |
| Messaging/outbox | Publish committed PostgreSQL outbox rows to RabbitMQ; define consumer acknowledgment and duplicate-delivery behavior. |
| Persistence | Own transactional reads/writes for jobs, tasks, attempts, leases, fencing generations, artifact references, and outbox records. |
| Artifact access | Stream files to/from MongoDB GridFS and expose opaque artifact references to other modules. |

The API and workers stream bytes to GridFS; the coordinator does not proxy
large artifacts. Workers claim tasks and renew leases through an internal
HTTP control API hosted by the active coordinator. Workers must not get
database credentials through messages. Authentication and authorization for
the control API remain open.

## 3. Core concepts

| Concept | Responsibility | Important identity/state |
|---|---|---|
| Job | One client-requested workflow. | `jobId`, workload type, generic lifecycle state, input/output artifact references. |
| Task | One schedulable DAG node. | `taskId`, `jobId`, task type, dependency IDs, priority, generic state. |
| Task attempt | One execution ownership period for a task. | `attemptId`, `taskId`, worker identity, attempt number, lease expiry, fencing token, attempt outcome. |
| Workload plan | The task definitions and dependency edges created for one job. | Bound to `jobId`; only one logical plan is committed for that job. |
| Artifact reference | Opaque pointer to a GridFS file. | GridFS ID plus any metadata needed by the application; never a credential or file payload. |
| Outbox event | Durable intent to publish a message. | Unique event identity, event type, entity identity, payload, publication status. |

These concepts are logical. Exact class fields and persistence columns remain
TBD.

## 4. State machines

### 4.1 Job

Proposed lifecycle:

```text
PLANNING -> QUEUED -> RUNNING -> SUCCEEDED
    |          |         |----> FAILED
    |          |         `----> CANCELLED
    |          `--------------> CANCELLED
    `-> PLANNING_FAILED
```

- `PLANNING` means the request was durably accepted and is being validated and
  converted to a DAG.
- `QUEUED` means a valid plan is persisted and at least some work remains.
- `RUNNING` means task execution has begun.
- `PLANNING_FAILED` is distinct from execution `FAILED`; no tasks need have
  run.
- A job succeeds only when all required tasks complete successfully.
- Cancellation is best-effort for running work; exact terminal-state rules
  remain TBD.

### 4.2 Task and attempt

Proposed task lifecycle:

```text
PENDING -> RUNNING -> SUCCEEDED
              |  `-> RETRY_WAIT -> PENDING
              `----> FAILED
PENDING/RUNNING -> CANCELLED
```

- A task is eligible only when all dependencies have succeeded.
- The claim transaction creates or activates a task attempt and stores its
  lease and fencing token.
- A successful result is accepted only for the current attempt and token.
- A retryable failure or expired lease ends the current attempt and moves the
  task to `RETRY_WAIT` or `PENDING`.
- Exhausting the retry policy moves the task to `FAILED`.
- Workload business outcomes are output data, not replacements for generic
  task execution states.

Exact retry states, attempt numbering, backoff, and cancellation behavior
remain TBD.

## 5. Conceptual message envelopes

These fields describe the required information, not a finalized wire schema.

### Planning request

- Message/event identity
- `jobId`
- Workload type
- Input artifact references and small parameters
- Correlation/trace identity

The planner keys idempotency to `jobId`. It commits the plan and its resulting
outbox events atomically. A redelivery after commit is a no-op for plan
creation.

### Task assignment

- Message/event identity
- `jobId` and `taskId`
- Task type and small parameters
- Input artifact references
- Trace/correlation identity

This message is a dispatch offer, not an execution claim. A worker obtains
the attempt identity, attempt number, and fencing token from the coordinator's
internal HTTP claim endpoint before acknowledging the RabbitMQ message.

Do not include large file contents, database credentials, or broker
credentials.

### Worker result

- Message/event identity
- `jobId`, `taskId`, and `attemptId`
- Fencing token
- Generic execution outcome
- Output artifact references
- Retry/error classification and diagnostic metadata
- Trace/correlation identity

Results are at-least-once. The coordinator must deduplicate them and validate
the attempt/token before changing authoritative state.

## 6. Transaction and acknowledgment boundaries

### 6.1 Accepting a job

One PostgreSQL transaction:

1. Inserts the new job in `PLANNING`.
2. Inserts the planning-request outbox event.
3. Commits both or neither.

The API returns the job ID after commit. Repeating the client `POST` creates a
new job; client-level idempotency is deliberately not part of the current
design.

### 6.2 Persisting a plan

One PostgreSQL transaction:

1. Locks or otherwise serializes planning for the job.
2. Checks whether a plan is already committed.
3. Persists validated tasks and dependency edges.
4. Persists task-dispatch outbox events for initially eligible tasks.
5. Moves the job to `QUEUED`.

A duplicate planning request must not create another logical DAG.

### 6.3 Claiming and acknowledging an assignment

The worker requests a claim through the coordinator's internal HTTP control
API. The claim is accepted only if the task is still eligible and the
coordinator holds valid leadership. PostgreSQL records the attempt, worker
identity, lease, and fencing token before the worker acknowledges the
RabbitMQ assignment and starts execution.

If the claim is not durably recorded, the worker must not begin execution or
acknowledge the assignment.

### 6.4 Processing a result

One PostgreSQL transaction:

1. Verifies the job/task/attempt identity and current fencing token.
2. Applies the result once.
3. Updates task/job state and any newly eligible dependents.
4. Inserts outbox events for newly ready tasks.
5. Commits.

The result consumer acknowledges RabbitMQ only after commit. If the
coordinator crashes after commit but before ack, the redelivery is recognized
as already applied and then acknowledged. A stale result cannot overwrite a
newer attempt.

## 7. Outbox and delivery behavior

The outbox closes the database/message dual-write gap:

```text
PostgreSQL transaction commits state + outbox row
    -> relay publishes to RabbitMQ with publisher confirm
    -> relay marks row published
```

If the relay crashes after broker confirmation but before marking the row,
the event may be published again. Stable event/entity identities and
idempotent consumers are therefore required. RabbitMQ queues are transport;
rebuilding dispatch from PostgreSQL must remain possible.

Queue messages are durable. Consumers use manual acknowledgments. The exact
queue names, routing keys, retry queues, and dead-letter policy are deferred.

## 8. Lease, heartbeat, and fencing rules

- A worker holds a renewable lease for a claimed task attempt.
- Workers claim and renew leases through the coordinator's internal HTTP
  control API; they do not update PostgreSQL directly under broad credentials.
- A missed heartbeat does not prove a worker is dead; it means the lease
  eventually expires and duplicate execution is possible.
- A new attempt receives a fencing token that is newer than the old attempt's
  token.
- The coordinator validates the token before accepting results or allowing a
  state transition.
- A coordinator that cannot renew/confirm etcd leadership stops new
  scheduling before its leadership validity expires.
- Lease duration, heartbeat interval, retry delay, and failover timeout must
  be tuned together and are currently TBD.

The fencing token's exact derivation and database enforcement mechanism
remain implementation decisions. etcd is the sole election authority;
PostgreSQL is the state store and enforcement point, not a second leader
election system.

## 9. Artifact lifecycle

1. Client uploads an input before submitting the job.
2. The API streams the file to GridFS and returns an opaque ID.
3. Job/task records and messages retain references, not file contents.
4. Workers fetch inputs and write immutable output artifacts scoped to an
   attempt.
5. A committed, currently fenced result makes an output reference visible as
   the task result.
6. Uploads never referenced by a job and attempt outputs never referenced by
   an accepted result are eligible for cleanup.

The initial MongoDB topology is a single node. While GridFS is unavailable,
artifact-dependent tasks pause/retry; artifact-independent tasks may proceed.
Retention periods, authorization, and cleanup scheduling are TBD.

## 10. Failure matrix

| Failure point | Recovery behavior |
|---|---|
| API stops before job transaction commits | No accepted job exists; client may submit again. |
| API stops after commit but before returning | The job exists. A client retry creates a second job by current design. |
| Planner stops before plan transaction commits | RabbitMQ redelivery lets planning run again. |
| Planner stops after plan commit before message ack | Redelivery detects the committed plan and does not duplicate tasks. |
| Coordinator stops while workers run | Standby takes leadership through etcd; results remain buffered in RabbitMQ. |
| Worker stops after claim | Lease expires and the task may be retried. |
| Worker uploads output then stops before result publication | Output is orphaned; lease recovery can cause a new attempt. |
| Coordinator stops before result transaction commits | RabbitMQ redelivers the result. |
| Coordinator stops after result commit before result ack | Redelivery is deduplicated, then acknowledged. |
| RabbitMQ loses queue quorum | Workers stop claiming; messages/outbox are retried after recovery; lost in-flight results may cause task re-execution. |
| etcd loses quorum | No coordinator schedules new work until quorum returns. |
| MongoDB/GridFS is unavailable | Artifact-dependent work waits/retries; non-artifact work may continue. |
| PostgreSQL has no writable primary | State transitions pause; workers can buffer results if RabbitMQ is available. |

Every retryable task must tolerate duplicate execution. External side effects
must use their own idempotency/fencing mechanism; Aglet's task fencing alone
cannot make an unrelated external system transactional.

## 11. Proposed verification scenarios

- Submit a job and verify it survives an API or planner restart.
- Redeliver one planning request and verify only one DAG is stored.
- Redeliver one result and verify task/dependent state changes only once.
- Crash a worker after claim and verify lease expiry produces a new attempt.
- Deliver a stale result after a newer attempt and verify it is rejected.
- Stop the active coordinator and verify etcd elects the standby.
- Remove RabbitMQ quorum and verify no new task is claimed and dispatch intent
  remains recoverable.
- Stop MongoDB and verify only artifact-dependent tasks pause.
- Compare a CSV workload's distributed result with the trusted sequential
  result.

These scenarios define intended evidence; concrete tests and local HA
topologies belong to the implementation phase.

## 12. Open LLD decisions

- Java package/Maven module layout and service entry points.
- REST request/response types and error mapping.
- Exact lease/fencing representation and worker-control authentication.
- PostgreSQL tables, indexes, locking strategy, and migration tool.
- RabbitMQ queue topology, retry routing, and dead-letter handling.
- Task retry/backoff policy, scheduling fairness, and backpressure limits.
- Job cancellation semantics and final-result aggregation boundary.
- PostgreSQL failover manager, local Compose profiles, and numeric RTO.
- Authentication, authorization, secret distribution, artifact retention, and
  orphan cleanup.