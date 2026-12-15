# Aglet Main HLD

**Status:** Draft. This document records the current distributed-system design
choices from the architecture discussion. It is not an implementation report.

See [overall-hld.md](../overall-hld.md) for the architecture map. The Stage 1
single-process engine remains a learning prototype and is not the distributed
runtime.

## 1. Goals and scope

Aglet is a Java job-processing platform. A client submits a workload request;
Aglet turns it into a task DAG, executes eligible tasks in separate worker
processes, recovers from failures, and exposes durable job status and results.

The built-in workloads are CSV transaction processing, document OCR, and
local-model JSON extraction. The engine's job, task, messaging, scheduling,
persistence, retry, and recovery mechanisms are generic. Workload-specific
planners and handlers are built into Aglet; users do not upload executable
code.

The current deployment/evaluation target is local Docker. The architecture
includes HA behavior to learn and test, but numeric capacity and failover-time
targets are not yet defined.

## 2. Design principles

1. PostgreSQL is the source of truth for job/task lifecycle and recovery.
2. RabbitMQ is transport, not authoritative state.
3. PostgreSQL changes that require message publication use a transactional
   outbox; consumers must tolerate duplicate delivery.
4. Work is at-least-once, not exactly-once. Task side effects must be
   idempotent or fenced.
5. Large artifacts stay out of task messages. Messages carry opaque artifact
   references.
6. One active coordinator makes scheduling decisions. etcd is its only
   leadership authority; no-quorum behavior fails closed.
7. The generic engine tracks execution outcomes. Workload-specific business
   outcomes belong in workload results.

## 3. Logical architecture

The components and their main data flow are shown in
[overall-hld.md](../overall-hld.md). In summary:

- The **REST API** streams artifacts to GridFS, creates jobs, returns job IDs,
  and serves status/result references.
- The **planner service** consumes planning requests and uses built-in
  workload planners to produce validated task DAGs.
- The **active coordinator** releases ready tasks, monitors leases, recovers
  expired attempts, accepts valid results, and updates job state. A standby
  takes over after an etcd election.
- **Worker processes** claim tasks, renew leases, execute built-in handlers,
  access GridFS directly, and publish results.
- **PostgreSQL** stores jobs, tasks, attempts, leases, result references, and
  outbox records.
- **RabbitMQ** carries planning requests, task assignments, and results.
- **MongoDB GridFS** stores large inputs and immutable per-attempt outputs.
- **etcd** elects the active coordinator and provides a monotonically
  increasing leadership epoch/fencing authority.

Workers claim tasks and renew leases through an internal HTTP control API
hosted by the active coordinator. The PostgreSQL failover manager remains an
open decision. Workers must not receive database credentials in messages.

## 4. Submission and planning

### 4.1 Client contract

The design direction is:

- `POST /artifacts`: stream a file through the API to GridFS and return an
  artifact reference.
- `POST /jobs`: submit a workload type, parameters, and artifact references;
  return `202 Accepted` with a job ID and a planning status.
- For `csv-transactions`, `artifactRefs` maps `bankStatement` and `ledger`
  roles to previously uploaded artifact IDs.
- For `document-ocr`, `artifactRefs` maps `document` to one previously
  uploaded PDF or raster-image artifact; optional `parameters.language`
  selects Tesseract language data and defaults to `eng`.
- For `llm-extraction`, `artifactRefs` maps `text` to one previously uploaded
  UTF-8 text artifact and `parameters.instruction` describes the desired
  extraction. The worker sends this content to its configured Ollama endpoint.
- `GET /jobs/{jobId}`: read generic job/task execution status.
- A result query returns result metadata and artifact references, not large
  file contents.
- Every job-creation `POST` creates a distinct job. There is no client
  idempotency key in the current design; clients must avoid accidental
  duplicate submissions.

These are proposed resource shapes, not finalized endpoint schemas.

### 4.2 Validation and planning

The API validates the request envelope and whether the workload type is
available. Workload-specific validation is performed asynchronously by the
planner. Invalid workload input therefore becomes a visible planning failure
on the job rather than blocking the API on a synchronous planner call.

The API writes the job and its planning outbox event in one PostgreSQL
transaction. The outbox relay publishes the request to RabbitMQ. The planner
uses the job ID as its idempotency key: it validates the workload input,
constructs the DAG, validates dependency references and cycles, and writes the
plan plus task-dispatch outbox rows in one PostgreSQL transaction.

If RabbitMQ redelivers the planning request, the planner observes the
committed plan and does not create another DAG. An upload with no submitted
job may leave an orphaned GridFS file; cleanup policy remains TBD.

### 4.3 Initial CSV reconciliation workload

The initial built-in workload reconciles two CSV artifacts supplied as
`bankStatement` and `ledger` references. Both files require `customer_id`,
`amount`, and `currency`, plus the same shared key header: either
`transaction_id` or `utr_number`. Required values must be non-empty; `amount`
must be a non-negative decimal. Invalid rows are reported while valid rows
continue.

Planning partitions both inputs deterministically by the shared key so rows
with the same key reach the same task. A repeated key on either side is
reported as duplicate/ambiguous rather than paired. Results retain row-level
states for matched, amount-mismatched, missing-side, duplicate, and invalid
records. The amount difference is `ledger amount - bank-statement amount`.
The initial workload assumes compatible currencies and does not perform FX
conversion.

### 4.4 Document OCR workload

The OCR workload accepts one PDF or raster image per job. PDFBox extracts
embedded text when available and renders scanned PDF pages for Tesseract OCR
otherwise. PNG, JPEG, GIF, BMP, and TIFF inputs are sent directly to Tesseract.
The worker bounds input size, PDF page count, extracted text size, and each
Tesseract process duration. Tesseract and the requested language data must be
installed on every worker host; text-based PDFs do not require Tesseract.

### 4.5 Local LLM extraction workload

The LLM workload accepts one UTF-8 text artifact up to 100 KB and a bounded
extraction instruction, then creates one task. The worker calls the configured Ollama
`/api/chat` endpoint with streaming disabled and JSON output requested. It
accepts only a JSON-object response and stores it as an output artifact. The
default endpoint is local (`127.0.0.1:11434`) with the `gemma3:1b` model;
Ollama and the selected model must be available to each worker. Inference
quality is model-dependent and is not certified by the job engine.

## 5. Task scheduling and worker execution

The planner defines task types and dependency edges. PostgreSQL stores the
plan. A task is eligible only when all required predecessors have succeeded.
When a result makes dependents eligible, the coordinator commits the task
transition, dependent-task readiness, and corresponding outbox events
atomically.

An assignment message contains identifiers, small task parameters, and
artifact references. It does not carry large content or credentials. A
worker obtains a durable claim through the coordinator's internal HTTP
control API before acknowledging its RabbitMQ assignment. Claiming records
the attempt and lease in PostgreSQL. If renewals stop, the coordinator expires
the attempt and schedules a retry when policy allows. Fencing tokens ensure
that a former worker cannot commit a result after a newer attempt has taken
ownership.

## 6. Result processing

Workers publish results to a durable RabbitMQ result queue and use publisher
confirms. A result identifies its job, task, attempt, and fencing token. It
reports generic execution success/failure plus any output artifact
references; workload business outcomes remain workload-specific.

The coordinator:

1. Checks that the attempt and fencing token are still current.
2. Commits task state, result references, job progress, newly eligible tasks,
   and outbox events in PostgreSQL.
3. Acknowledges the RabbitMQ result only after the transaction commits.

If the coordinator crashes before commit, RabbitMQ redelivers the result. If
it crashes after commit but before acknowledging, the duplicate result is
recognized and acknowledged without applying the transition twice. A stale
result is rejected and cannot overwrite current state.

Each attempt writes immutable output artifacts. A crash after artifact upload
but before result publication can leave an orphan; only the currently fenced
attempt's artifact becomes the task result. An orphan-cleanup policy is TBD.

## 7. State and recovery model

### Job lifecycle (proposed)

```text
PLANNING -> QUEUED -> RUNNING -> SUCCEEDED
    |          |         |----> FAILED
    |          |         `----> CANCELLED
    |          `--------------> CANCELLED
    `-> PLANNING_FAILED
```

Exact state names and cancellation transitions will be finalized in the LLD.
`SUCCEEDED`, `FAILED`, and `CANCELLED` are terminal execution outcomes.

### Task lifecycle (proposed)

```text
PENDING -> RUNNING -> SUCCEEDED
              |  `-> RETRY_WAIT -> PENDING
              `----> FAILED
PENDING/RUNNING -> CANCELLED
```

An expired lease ends the old attempt and follows the configured retry policy.
The next attempt receives a new attempt identity and fencing generation.
Detailed retry classification, backoff, dead-letter rules, and retry limits
remain TBD.

### Leadership and fencing

The coordinator pair uses an etcd-backed election. A coordinator without a
valid leadership lease stops making new scheduling decisions; the standby
cannot take over without quorum. PostgreSQL stores application state and
validates fencing generations but is not a second, independent election
authority.

The target etcd deployment has three voting members and tolerates one member
failure. If etcd loses quorum, scheduling pauses; already-running workers may
finish and buffer results in RabbitMQ. Exact lease timings and the PostgreSQL
HA manager are not chosen.

## 8. Availability and failure behavior

| Failure | Expected behavior |
|---|---|
| Active coordinator process | Standby is elected automatically; scheduling pauses for bounded failover. |
| etcd loses quorum | Coordinators fail closed; no new scheduling until quorum returns. |
| PostgreSQL primary node | Promote a synchronous standby automatically; preserve acknowledged critical commits. Writes may pause if no synchronous standby is available. |
| One RabbitMQ node | Three-node quorum queues continue operating. |
| RabbitMQ loses queue quorum | Workers stop claiming new work. Unpublished work remains in the PostgreSQL outbox; tasks may be re-executed after leases expire. |
| One MongoDB node (the current single-node topology) | GridFS is unavailable. Artifact-dependent tasks pause/retry; tasks not requiring artifacts may continue. |
| Worker process | Lease expires; task is retried according to policy. |
| Duplicate planning/result message | Idempotent processing prevents duplicate DAGs or state transitions. |
| Stale worker result | Fencing validation rejects it; it cannot replace the current attempt's result. |

At-least-once execution means external side effects in workload handlers must
be idempotent or independently protected from duplicate attempts.

## 9. Storage and messaging

### PostgreSQL

PostgreSQL is authoritative for job, task, attempt, lease, fencing, result
reference, and outbox state. The target HA direction is an automatically
managed primary and synchronous standby. The exact failover manager, schemas,
indexes, retention, and migration approach remain to be designed.

### RabbitMQ

RabbitMQ carries planning requests, task assignments, and worker results.
The target is a three-node cluster with quorum queues and durable messages.
Publisher confirms and consumer acknowledgments are required. RabbitMQ's
quorum mechanism is separate from etcd's coordinator election.

### MongoDB GridFS

The API streams client uploads to GridFS. Workers access GridFS directly with
service credentials. Messages contain artifact IDs/references only. The
initial topology is a single MongoDB node; artifact-dependent work waits
during an outage. Retention and orphan cleanup are open decisions.

## 10. Local deployment and observability

The project is developed and evaluated locally with Docker. The everyday
profile should remain practical to start; an optional profile may run the
multi-node components for HA/failure experiments. Exact Compose profiles are
not yet designed. No cloud or Kubernetes deployment is assumed.

OpenTelemetry, Prometheus, and Grafana remain later observability tools from
the project plan. They should instrument API acceptance, planning delay,
ready-queue age, task attempts, lease expiry, result processing, artifact
traffic, and failover events.

## 11. Decisions still required before implementation

- Numeric throughput, maximum job/DAG size, task duration, and coordinator
  failover RTO.
- Internal HTTP claim/heartbeat request schemas, authentication, and
  timeout/lease values.
- PostgreSQL HA/failover manager and operational behavior during promotion.
- Exact REST/message contracts, persistence schema, database migrations, and
  outbox relay deployment.
- Retry classification/backoff, queue dead-letter policy, fairness,
  backpressure, and cancellation behavior.
- Authentication/authorization, secret distribution, artifact retention, and
  orphan cleanup.

These open items do not change the decisions already recorded; they are
implementation-level contracts to resolve before the corresponding phase.