# Aglet

A project I wanted to build for learning & fun.

## Index

- [Project Definition](#project-definition)
  - [1. Project Overview](#1-project-overview)
  - [2. Example Use Case](#2-example-use-case)
  - [3. Core Terminology](#3-core-terminology)
  - [4. Expected Behaviour](#4-expected-behaviour)
  - [5. Learning Goals](#5-learning-goals)
  - [6. Learning and Implementation Principle](#6-learning-and-implementation-principle)
  - [7. Chosen Language and Technology](#7-chosen-language-and-technology)
  - [8. Project Stages and Learning Resources](#8-project-stages-and-learning-resources)
  - [9. Success Criteria](#9-success-criteria)
  - [10. Non-Goals](#10-non-goals)
  - [11. Final Deliverables](#11-final-deliverables)
- [Future Scope I Wanna Try](#future-scope-i-wanna-try)

## Project Definition

### 1. Project Overview

A fault-tolerant distributed job-processing engine written primarily in Java.

A user submits a large piece of work called a *job*. Aglet divides the job into smaller **tasks**, distributes those tasks across multiple worker processes, tracks their execution, retries failures and combines the results.

Built-in workloads process large CSV transaction files, extract text from PDF
and raster-image artifacts with PDFBox/Tesseract, and extract structured JSON
from text artifacts through a local Ollama model. Large-batch and
model-aware inference remain planned extensions.

This project has two goals:

1. Build a strong distributed-systems project with reproducible, measurable results.
2. Learn system design and distributed systems by designing, integrating, testing, and understanding established tools in a working project.

This document defines the project and its intended behaviour. It does not define its HLD, LLD, APIs, database schema or class structure. Those will be designed separately during the learning journey.

---

### 2. Example Use Case

A user submits:

> Validate and analyse a CSV file containing 1,000,000 transaction rows.

Aglet should:

1. Accept and validate the job.
2. Divide the CSV into smaller partitions.
3. Create one task for each partition.
4. Assign tasks to available worker processes.
5. Track pending, running, completed and failed tasks.
6. Detect failed or disconnected workers.
7. Reassign unfinished tasks.
8. Store intermediate results.
9. Combine all task results.
10. Produce a final report and execution metrics.

A later AI workload could be:

> Extract invoice number, vendor, date and amount from 100,000 documents.

The document-processing code would be different from the CSV-processing code, but task scheduling, persistence, retries and failure recovery would remain unchanged.

---

### 3. Core Terminology

#### Job

A job is the complete operation requested by a user.

Examples:

- Analyse a CSV containing one million transactions.
- Validate ten million imported records.
- Extract structured fields from documents.
- Run an AI model over a document collection.

#### Task

A task is one independently executable part of a job.

Examples:

- Process CSV rows 1 to 10,000.
- Validate partition 42.
- Extract fields from documents 500 to 599.

#### Worker

A worker is a separate process that receives tasks, executes workload-specific code and reports results and heartbeats.

Workers may crash, disconnect, become slow or accidentally execute a task more than once.

#### Workload Handler

A workload handler contains the actual business logic.

Initial handlers:

- CSV parsing
- Transaction validation
- Transaction aggregation

Later handlers:

- OCR
- Document extraction
- LLM inference
- Image processing

The Aglet engine manages execution. It does not need to understand what an invoice, transaction or AI model means.

---

### 4. Expected Behaviour

Aglet must:

- Accept a job and return a unique job identifier.
- Divide jobs into smaller tasks.
- Execute tasks across one or more workers.
- Persist job and task state.
- Display pending, running, completed, failed and cancelled states.
- Detect workers that stop sending heartbeats.
- Reassign tasks whose execution lease expires.
- Retry temporary failures with exponential backoff and jitter.
- Move permanently failing tasks into a dead-letter state.
- Prevent stale workers from committing outdated results.
- Support idempotent task processing.
- Apply backpressure when the system is overloaded.
- Allow users to cancel jobs.
- Recover unfinished jobs after coordinator restart.
- Produce deterministic results matching a trusted single-process implementation.
- Expose metrics, traces and structured logs.

Aglet will provide *at-least-once task execution*.

It will not claim exactly-once execution. A task may execute more than once, but idempotency and fenced result commits must prevent incorrect final effects.

---

### 5. Learning Goals

| Subject | Concepts to learn | Application in Aglet |
|---|---|---|
| OOP | Encapsulation, interfaces, composition, SOLID and design patterns | Jobs, tasks, handlers, schedulers, retry policies and storage adapters |
| DSA | DAGs, heaps, hashing, trees, queues and graph traversal | Dependencies, priority scheduling, indexes and task ordering |
| Operating systems | Processes, threads, synchronization, files, memory and scheduling | Workers, thread pools, concurrent queues, locks and resource limits |
| Computer networks | TCP, sockets, framing, RPC, timeouts and backpressure | Coordinator-worker communication |
| DBMS | Pages, B+ trees, buffer pools, WAL, transactions, isolation and indexes | Durable task state and crash recovery |
| System design | Capacity, bottlenecks, caching, queues and failure domains | Designing the complete system |
| Distributed systems | Leases, fencing, idempotency, consistency, replication and consensus | Reliable task execution across machines |
| HLD | Components, boundaries, communication and scaling | Overall architecture |
| LLD | Classes, interfaces, state machines and patterns | Internal code structure |
| Observability | Metrics, logs, traces, SLOs and alerting | Understanding system behaviour |
| Evaluation | Workloads, baselines, latency percentiles and failure tests | Producing honest, reproducible results |

---

### 6. Learning and Implementation Principle

> Define the need → study the relevant concept → design the solution → use and test the appropriate tool → reflect on its guarantees and trade-offs.

For the core project, I’ll use established tools such as PostgreSQL and
RabbitMQ while focusing on designing, integrating, testing, and understanding
the system built around them. My separate from-scratch learning experiments
are listed under [Future Scope I Wanna Try](#future-scope-i-wanna-try).

The existing Stage 1 single-process engine is a completed learning prototype
for practicing Java, state machines, DAGs, queues, and threads. It is not the
production runtime for the distributed core. Any future from-scratch
experiments will be kept separate from the core implementation and will not be
presented as replacements for established tools.

---

### 7. Chosen Language and Technology

#### Primary Language

*Java 21*

Java is selected because it provides:

- Strong OOP support
- Static typing
- Threads and concurrency primitives
- Networking APIs
- Database and messaging libraries
- JVM profiling and observability
- Strong backend employment relevance

C++ may later be used for an optional high-performance worker, but it is not required for the main engine.

#### Core Project Tooling

- Java 21
- Maven
- JUnit 5
- Testcontainers
- GitHub Actions

#### Core Project Infrastructure

- REST for the client-facing API
- PostgreSQL for authoritative job and task state
- RabbitMQ for asynchronous planning, task assignment, and result messages
- MongoDB GridFS for large inputs and results
- etcd as the coordinator-election authority
- Docker Compose for local development and multi-service runs

The worker claim and heartbeat transport, PostgreSQL failover manager, and
exact local Docker profiles remain design details to settle. The HLD records
the current architecture choices and calls out unresolved decisions rather
than treating every listed technology as a finalized implementation detail.

#### Later Observability and Evaluation Tools

- OpenTelemetry for instrumentation
- Prometheus for metrics
- Grafana for dashboards

Kubernetes and a complex frontend are outside the initial scope.

#### State and Messaging Roles

RabbitMQ transports planning requests, task assignments, and worker results;
it is not the source of truth. PostgreSQL remains authoritative for:

- Job state
- Task state
- Attempts
- Leases
- Result references
- Workflow completion

PostgreSQL transactions and an outbox relay publish durable work to RabbitMQ.
Messages may be delivered more than once, so consumers and task results must
be idempotent. Large file contents are stored in GridFS and messages carry
artifact references rather than file bytes or credentials.

---

### 8. Project Stages and Learning Resources

The resources below are learning references; study relevant concepts as each
phase reaches them. The phases sequence work toward the complete Aglet project
described in this document; they do not reduce its intended scope. The core
project will use established tools directly rather than first rebuilding
their internals.

#### Completed: Stage 1 Learning Prototype

The first single-process prototype practices Java domain modeling, task state
transitions, DAG validation, priority ordering, and thread-pool execution. It
is a learning artifact, not the distributed core runtime.

Study:

- Classes, interfaces, records, composition, and inheritance
- Heap-based priority queues, hash maps, graph traversal, and topological sorting
- Thread safety

Resources:

- [Official Java OOP tutorials](https://dev.java/learn/language/oop/)
- [MIT 6.006 Algorithms](https://ocw.mit.edu/courses/6-006-introduction-to-algorithms-spring-2020/resources/lecture-videos/) — hashing, binary trees, heaps, BFS, DFS, and topological sorting
- [Refactoring Guru Design Patterns](https://refactoring.guru/design-patterns) — Strategy, State, and Factory Method

#### Core Phase 1: Project Requirements

- Define the project's functional and non-functional requirements, workloads,
  operational assumptions, and measurable success criteria.
- Sequence the complete set of planned capabilities into implementation phases.
- Identify dependencies and risks without removing planned project behavior
  from scope.

Deliverable:

> Agreed project requirements, implementation sequence, and measurable
> acceptance criteria.

Study:

- Requirement clarification and capacity estimation
- Failure modes, service boundaries, and measurable acceptance criteria
- Stateless and stateful components, queues, caching, and load balancing
- State machines, SOLID, and the Strategy and State patterns

#### Core Phase 2: HLD and LLD

- Design the coordinator, workers, persistence, messaging, and object-storage
  boundaries.
- Define job and task lifecycles, data flow, APIs/messages, persistence needs,
  and failure behavior.
- Decide how PostgreSQL state changes stay consistent with RabbitMQ messages.
- Maintain an overall architecture and detail the HLD/LLD for the next
  implementation phase.
- Record important choices and alternatives before implementation.

Deliverable:

> Reviewed architecture and implementation-level design, with unresolved
> decisions made explicit.

Resources:

- *Designing Data-Intensive Applications* — selected chapters on data models,
  replication, partitioning, and distributed-system failures
- [AWS Builders Library](https://aws.amazon.com/builders-library/) — timeouts,
  retries, and backoff with jitter
- [Refactoring Guru](https://refactoring.guru/design-patterns) — patterns
  relevant to the design

#### Core Phase 3: Development Foundation

- Set up the Java 21 build, automated tests, and local development workflow.
- Run PostgreSQL and RabbitMQ locally, using Docker Compose where appropriate.
- Add database migrations and configuration for local development.
- Add MongoDB/GridFS and other infrastructure according to the agreed
  architecture.

Deliverable:

> A reproducible local environment with the application connected to its initial
> infrastructure.

Resources:

- [gRPC Java Quick Start](https://grpc.io/docs/languages/java/quickstart/)
- [RabbitMQ Java Tutorials](https://www.rabbitmq.com/tutorials/tutorial-one-java)
- [PostgreSQL Documentation](https://www.postgresql.org/docs/current/)

#### Core Phase 4: Durable Job Submission

- Accept a CSV job request.
- Store job and task state in PostgreSQL.
- Plan CSV partitions into task definitions.
- Store large input files in GridFS and keep artifact references in job/task
  state.

Deliverable:

> A submitted job and its planned tasks survive an application restart.

Study:

- Database transactions, isolation, indexes, and schema migrations
- CSV partitioning and deterministic aggregation

#### Core Phase 5: Distributed Task Execution

- Publish task assignments through RabbitMQ.
- Run workers as separate processes that execute the CSV workload.
- Persist task outcomes and aggregate successful results.
- Expose job status and its final result.

Deliverable:

> A complete CSV job can be processed by the coordinator and one or more
> independent workers.

Study:

- Processes and threads, producer-consumer patterns, graceful shutdown, and
  synchronization
- RPC, message delivery, acknowledgments, timeouts, and backpressure

#### Core Phase 6: Reliability

- Define retry limits and message acknowledgment behavior.
- Handle duplicate delivery safely and make task results idempotent.
- Recover unfinished work after worker or coordinator restarts.
- Add worker registration, heartbeats, lease expiration, and worker capability
  matching.
- Implement cancellation, backpressure, dead-letter handling, and the other
  reliability capabilities defined by the project requirements.

Deliverable:

> Demonstrated behavior for the selected worker and coordinator failure cases.

Study:

- Partial failure, failure detectors, at-least-once delivery, idempotency,
  leases, fencing, and consistency

Resources:

- [Martin Kleppmann’s Distributed Systems lectures](https://www.youtube.com/watch?v=UEAMfLPZZhE) — RPC, failures, time, replication, and consensus
- [MIT 6.5840 Distributed Systems](https://pdos.csail.mit.edu/6.5840/) — MapReduce and Raft material
- [AWS Builders Library](https://aws.amazon.com/builders-library/) — retries,
  overload, and dependency isolation

#### Running the current distributed services locally

The local Compose environment now includes PostgreSQL, MongoDB, RabbitMQ, and
a **single-node development etcd**. This is for exercising coordinator
leadership locally; it is not the three-member HA topology described by the
HLD.

1. Copy `.env.example` to `.env`, replace every placeholder password/token
   with local values, and keep `.env` untracked.
2. Start the infrastructure with `docker compose up -d`.
3. Apply the database migrations:

   ```powershell
   .\scripts\run-service.ps1 migrate
   ```

4. Start each Java process in its own PowerShell terminal:

   ```powershell
   .\scripts\run-service.ps1 run com.aglet.coordinator.CoordinatorServer
   .\scripts\run-service.ps1 run com.aglet.planner.PlannerServer
   .\scripts\run-service.ps1 run com.aglet.api.ApiServer
   .\scripts\run-service.ps1 run com.aglet.worker.WorkerServer
   ```

The runner imports process settings from `.env` and uses Maven to compile and
launch the selected entry point. The worker handles CSV, OCR, and local LLM
tasks. PDF text extraction uses PDFBox; scanned PDFs and raster images use
Tesseract. Install Tesseract and the requested language data on every worker
host. Set `AGLET_TESSERACT_COMMAND` if the executable is not on `PATH`;
`AGLET_OCR_TIMEOUT_SECONDS` bounds each OCR process. Submit an OCR job with
workload type `document-ocr`, artifact role `document`, and optional
`parameters.language` (a three-letter Tesseract code such as `eng`):

```json
{
  "workloadType": "document-ocr",
  "parameters": { "language": "eng" },
  "artifactRefs": { "document": "<uploaded-artifact-id>" }
}
```

For local LLM extraction, install Ollama on each worker host, start its server,
and pull the configured model (default `gemma3:1b`). `AGLET_OLLAMA_URL`,
`AGLET_OLLAMA_MODEL`, and `AGLET_OLLAMA_TIMEOUT_SECONDS` configure the local
Ollama endpoint, model, and request timeout. The `llm-extraction` workload
accepts one UTF-8 text artifact up to 100 KB and an `instruction` parameter,
then stores a validated JSON-object result in GridFS. An OCR output artifact can be supplied
as this workload's `text` input:

```json
{
  "workloadType": "llm-extraction",
  "parameters": { "instruction": "Extract the invoice number and total" },
  "artifactRefs": { "text": "<uploaded-artifact-id>" }
}
```

The API exposes job/task status at
`GET /jobs/{jobId}` and successful task result metadata and GridFS references
at `GET /jobs/{jobId}/result`; submit `POST /jobs/{jobId}/cancel` to request
best-effort cancellation. Run `mvn test` for the local unit-test suite.
To exercise process-level coordinator failover on the single-node development
etcd, start a second coordinator in another terminal with
`$env:COORDINATOR_PORT = '8082'` before running the coordinator command. Set
`COORDINATOR_ENDPOINTS` in `.env` to both coordinator URLs so workers can find
the elected leader. Explicit process environment values take precedence over
`.env` values.

Run `.\scripts\tests\million-row-evaluation.ps1` for the one-million-row
sequential-oracle evaluation, or `.\scripts\stress-test.ps1` for the staged
local load run. See the [reliability evaluation report](docs/reliability-test-report.md)
for measured results, failure checks, and unverified project requirements.

Set `AGLET_SCHEDULER_POLICY` to `FIFO`, `PRIORITY` (the default), or
`FAIR_SHARE`. Fair-share interleaves eligible tasks by job within each dispatch
batch; it does not yet select workers by load or capabilities.

#### Core Phase 7: Scheduling, Workloads, and Extensions

- Implement and evaluate FIFO, priority, least-loaded, capability-aware, and
  fair-share scheduling, plus batching, queue limits, and admission control.
- Extend the workload system with LLM-inference handlers, model-aware worker
  capabilities, model caching, request batching, and large-result storage.
- Preserve the shared execution, persistence, and recovery behavior across
  workloads.

Deliverable:

> Planned workload types and scheduling capabilities run on the Aglet engine.

Study:

- Scheduling algorithms, fairness, starvation, queueing, overload, and retry
  storms

Resource:

- [AWS Builders Library](https://aws.amazon.com/builders-library/) — retries,
  overload, and dependency isolation

#### Core Phase 8: Verification and Evaluation

- Test the end-to-end system with a reproducible CSV dataset.
- Compare distributed results with a trusted sequential result.
- Exercise failure cases and record known limitations.
- Add metrics, logs, traces, and benchmarks as the system's needs justify them.
- Track queue depth, task duration, worker utilization, retries, failures,
  recovery time, and database latency.

Deliverable:

> A reproducible demonstration and evidence that the project meets its
> criteria.

Resources:

- [Google SRE: Monitoring Distributed Systems](https://sre.google/resources/book-update/monitoring-distributed-systems/)
- [OpenTelemetry Observability Primer](https://opentelemetry.io/docs/concepts/observability-primer/)
- [Official JMH samples](https://github.com/openjdk/jmh/tree/master/jmh-samples)

---

### 9. Success Criteria

These goals apply to the complete project and will be delivered incrementally.
Each implementation phase will define measurable acceptance criteria that
contribute to them.

#### Functional Correctness

Aglet must:

- Process a generated CSV containing at least 1,000,000 rows.
- Produce the same result as a trusted sequential implementation.
- Execute using one, two, four and eight workers.
- Recover jobs after coordinator restart.
- Recover tasks after worker termination.
- Reject stale results from expired workers.
- Handle duplicate task delivery safely.
- Cancel running jobs.
- Make permanently failing tasks visible.

#### Failure Testing

Test at minimum:

- Worker crash during execution
- Worker disconnection
- Delayed heartbeat
- Duplicate message
- Coordinator restart
- PostgreSQL restart
- RabbitMQ restart
- Slow worker
- Poison task
- Storage failure
- Queue overload
- Network delay and packet loss

Run repeated fault-injection tests. No task may disappear or remain silently stuck.

#### Performance Evaluation

Measure:

- Tasks completed per second
- Total job duration
- p50, p95 and p99 scheduling latency
- Scaling from one to eight workers
- Queue depth
- Worker utilization
- Database operations per task
- Failure-detection time
- Recovery time
- Duplicate-execution count
- Throughput before and after batching
- Behaviour under worker failures

Every benchmark must record:

- Hardware
- Dataset
- Task size
- Worker count
- Configuration
- Test duration
- Number of repetitions

The project succeeds by producing correct and reproducible measurements. Resume numbers will be written only after these benchmarks exist.

#### Engineering Quality

The repository should contain:

- Unit tests
- Integration tests
- Failure tests
- Reproducible Docker deployment
- Architecture decision records
- Benchmark scripts
- Raw benchmark results
- Known limitations
- Technical demonstration
- Clean Git history showing progressive implementation

#### Learning Success

For the core project, I should be able to explain:

- Why at-least-once execution was selected
- Why exactly-once execution is difficult
- How idempotency handles duplicates
- Why heartbeats cannot prove a worker is dead
- How leases and fencing tokens work
- Why PostgreSQL owns state instead of RabbitMQ
- How transactions protect task transitions
- How database transactions and indexes support the system
- Where backpressure is applied
- What limits horizontal scaling
- Which guarantees Aglet does and does not provide

---

### 10. Non-Goals

The initial project will not:

- Replace PostgreSQL or RabbitMQ
- Rebuild Kafka, Temporal or Ray completely
- Claim exactly-once execution
- Use production consensus in the first release
- Support multiple geographic regions
- Train large AI models
- Begin with Kubernetes
- Build a complex frontend
- Optimize for a meaningless “one million tasks” claim without defining the workload

---

### 11. Final Deliverables

- Java source repository
- CSV transaction workload
- Distributed coordinator and workers
- PostgreSQL and RabbitMQ integration
- Automated failure tests
- Observability dashboards as the project reaches that phase
- Benchmark harness and results
- Architecture decision records
- HLD and LLD documents created during development
- Technical report and demonstration
- Planned document-processing and LLM-inference workloads
- Resume bullets supported by measured results

## Future Scope I Wanna Try

Due to time constraints, I’m keeping these internal, from-scratch
implementations out of the core project for now. They were originally driven
by my personal curiosity, and I intend to try them later as separate learning
exercises. The core project will use established tools; these experiments are
for learning how similar ideas work internally.

### Operating Systems and Concurrency Experiments

- Build a local worker-process prototype with bounded queues, synchronization,
  graceful shutdown, cancellation, and a file-backed task journal.
- Explore processes, threads, context switching, locks, condition variables,
  producer-consumer patterns, deadlocks, filesystems, I/O, and crash recovery.

Resources:

- [Operating Systems: Three Easy Pieces](https://pages.cs.wisc.edu/~remzi/OSTEP/) — Process, Concurrency, and Persistence introductions
- [Dev.java](https://dev.java/learn/) — Java concurrency

### Database Internals Experiments

- Build a slotted data page, buffer pool, hash index, B+ tree, append-only log,
  write-ahead log, checkpoint/recovery flow, and transaction experiment.
- Study disk pages, buffer management, ACID, isolation levels, locks, MVCC, and
  query indexes.

Resources:

- [CMU 15-445 Database Systems](https://15445.courses.cs.cmu.edu/) — storage,
  buffer pools, indexes, transactions, concurrency, and recovery
- [PostgreSQL Transaction Isolation](https://www.postgresql.org/docs/current/transaction-iso.html)
- [PostgreSQL WAL](https://www.postgresql.org/docs/current/wal-intro.html)

### Networking and Messaging Internals Experiments

- Build a simple TCP coordinator-worker protocol with message framing, request
  IDs, timeouts, heartbeats, and connection recovery.
- Simulate latency and packet loss; experiment with a simple message broker.
- Study TCP/UDP, sockets, reliability, flow/congestion control, DNS, RPC, and
  backpressure.

Resources:

- [Beej’s Guide to Networking Concepts](https://beej.us/guide/bgnet0/)
- [Stanford CS144](https://web.stanford.edu/class/cs144/) — reliability, TCP,
  and congestion control
- [Beej’s Guide to Network Programming](https://beej.us/guide/bgnet/)

### Consensus Experiment

- Build a Raft simulator to explore consensus after studying distributed
  failures, replication, and consistency.

Resource:

- [Raft paper](https://raft.github.io/raft.pdf)