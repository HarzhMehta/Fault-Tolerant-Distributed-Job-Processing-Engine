# Aglet Overall HLD

**Status:** Draft based on the architecture Q&A. This is the long-term
architecture map; exact API schemas, database tables, worker-control protocol,
capacity targets, and failover timings remain open.

The completed Stage 1 single-process engine is a learning prototype, not the
runtime shown here. The first distributed workload is CSV processing, while
the job/task engine remains workload-neutral.

```mermaid
flowchart LR
    Client[Client]
    API[REST API]
    Planner[Planner service<br/>built-in workload planners]
    CoordinatorA[Active coordinator]
    CoordinatorB[Standby coordinator]
    Workers[Worker processes<br/>built-in task handlers]
    Outbox[PostgreSQL outbox relays]
    PG[(PostgreSQL<br/>primary + synchronous standby)]
    Rabbit[(RabbitMQ<br/>3-node quorum queues)]
    GridFS[(MongoDB GridFS<br/>single node)]
    Etcd[(etcd<br/>3 voting members)]

    Client -->|Stream artifact upload| API
    API -->|Write/read artifact| GridFS
    Client -->|Submit workload + artifact IDs / query status| API
    API -->|Job + planning outbox transaction| PG
    PG --> Outbox
    Outbox -->|Planning requests| Rabbit
    Rabbit --> Planner
    Planner -->|Persist validated DAG + task outbox| PG
    PG <--> CoordinatorA
    CoordinatorA -->|Task outbox events| Outbox
    Rabbit -->|Task assignments| Workers
    Workers -->|Claim / renew lease<br/>transport TBD| CoordinatorA
    Workers -->|Read input / write attempt artifacts| GridFS
    Workers -->|Publish results| Rabbit
    Rabbit -->|Consume result after failover| CoordinatorA
    CoordinatorA -->|Commit result before ack| PG
    Etcd -->|Elect one leader / issue epoch| CoordinatorA
    Etcd -->|No leadership while standby| CoordinatorB
    API -->|Read job/task status and result refs| PG
```

## System boundaries

| Component | Owns | Does not own |
|---|---|---|
| REST API | Artifact upload, basic request validation, job creation, status/result queries, cancellation request | DAG planning, task execution, authoritative scheduling decisions |
| Planner service | Workload-specific validation and conversion of a job into a DAG | Worker dispatch and task execution |
| Coordinator pair | Active scheduling, task recovery, lease decisions, result validation, job completion | Workload business logic or artifact-byte proxying |
| Worker processes | Claiming assigned tasks, heartbeats, workload-handler execution, artifact reads/writes, result publication | Authoritative job/task state |
| PostgreSQL | Authoritative jobs, tasks, attempts, leases, fencing epochs, artifact references, and outbox rows | Message transport or large-file storage |
| RabbitMQ | Durable asynchronous planning, task, and result transport | Authoritative job/task state |
| MongoDB GridFS | Large input and per-attempt output bytes | Job/task state or scheduling |
| etcd | The single authority for coordinator election | Job/task data or worker coordination |

## Main flow

1. A client streams a large input to the REST API. The API streams it to
   GridFS and returns an artifact identifier.
2. The client submits a workload type, request parameters, and artifact
   references. Each `POST` creates a distinct job; client retries are not
   deduplicated.
3. The API validates the request envelope and workload availability, then
   commits the job and a planning outbox row in one PostgreSQL transaction.
   It returns the job ID while detailed workload validation and planning
   continue asynchronously.
4. An outbox relay publishes a planning request. The separate planner service
   validates the workload input, builds and validates a DAG, then persists
   the plan and task outbox rows atomically. Planning is idempotent by job ID.
5. The active coordinator finds eligible tasks, records dispatch intent in
   PostgreSQL, and publishes task assignments through the outbox. Messages
   contain IDs, small task parameters, and artifact references, never large
   file bytes or credentials.
6. A worker persists its claim and lease before acknowledging the assignment.
   It executes the workload handler, renews its lease with heartbeats, and
   writes large outputs as immutable per-attempt GridFS artifacts.
7. The worker publishes a result message. The coordinator verifies the
   attempt and fencing token, commits the task/result transition and any newly
   ready tasks to PostgreSQL, and only then acknowledges the RabbitMQ result.
8. The API reads job status and result references from PostgreSQL. A workload
   may expose business outcomes in its result without changing the engine's
   generic execution status.

## Reliability choices

| Concern | Current design direction |
|---|---|
| Coordinator redundancy | Active–standby. etcd is the single election authority; no-quorum behavior is fail-closed. Automatic failover has a bounded pause, not zero downtime. |
| PostgreSQL | Automatic primary failover with a synchronous standby for critical writes. Writes may pause if a synchronous standby is unavailable. The failover manager and exact RTO remain TBD. |
| RabbitMQ | Three-node cluster with quorum queues; tolerate one broker-node failure. If a queue loses quorum, workers stop claiming work and tasks may be re-executed after lease expiry. |
| GridFS | One MongoDB node initially. Artifact-dependent tasks pause/retry during an outage; tasks not requiring artifacts may continue. |
| Delivery/execution | At-least-once. Outbox publishing, RabbitMQ delivery, and task execution can repeat; idempotency and fencing protect accepted state/effects. |
| Leases | Workers renew leases with heartbeats. Expired leases allow recovery and a new attempt. The heartbeat transport and timing are TBD. |
| Result artifacts | Immutable and attempt-scoped. Only the result with the current valid fencing token is attached to a task; unreferenced artifacts are cleaned later. |

## Deployment and unresolved decisions

The target for current development and evaluation is local Docker-based
execution. A lightweight local profile and a heavier HA/failure-test profile
may be provided; their exact Compose topology is TBD. No cloud deployment is
assumed.

The following are intentionally not fixed by this draft:

- Quantitative throughput, maximum DAG size, task-duration distribution, and
  numeric RTO.
- Worker claim/heartbeat transport (gRPC, an API, or a RabbitMQ control
  message).
- Exact HTTP and message schemas, database tables, migrations, and
  PostgreSQL failover tooling.
- Authentication/authorization, artifact retention, orphan cleanup schedule,
  and cancellation semantics for already-running work.
- Retryable error classification, retry/backoff values, scheduling fairness,
  and overload limits.

The selected component topology is a design target, not a claim that the
current code already implements distributed execution or HA.
