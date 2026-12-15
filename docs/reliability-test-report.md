# Reliability and Load Test Report

**Generated:** 2026-12-15
**Target:** Local Aglet development deployment (`http://127.0.0.1:8080`)
**Evaluation verdict:** Core CSV path passed the recorded local scenarios; the full project is **not complete** and this is not a production-capacity or multi-node HA sign-off.

## Summary

| Check | Result | Evidence |
|---|---|---|
| Application readiness | PASS | API `/health` and coordinator `:8082/health` returned HTTP 200 |
| Full Java build and unit tests | PASS | Latest `mvn --batch-mode --no-transfer-progress verify`; exit code 0; 51 tests across 19 test classes, no failures/errors/skips |
| PowerShell harness syntax | PASS | 6 scripts/modules parsed without errors |
| API contract and persistence | PASS | Exit code 0; invalid request 400, invalid token 401, job read-back and successful reconciliation |
| RabbitMQ outage and outbox recovery | PASS | Exit code 0; job persisted while broker was stopped, then succeeded after broker recovery |
| Staged load | PASS | Exit code 0; 13 jobs, 465,000 matched row pairs, 104 tasks and 104 output artifacts |
| Million-row acceptance | PASS | Exit code 0; 1,000,000 distributed matches agreed with a sequential exact-row oracle |
| Coordinator process failover | PASS | Prior local experiment: worker completed an 8-task job after primary coordinator stopped and standby became leader |
| Browser E2E | N/A | API/messaging service; no browser UI |

## Current Development Status

The latest committed implementation includes:

- Generic workload catalog and planner/worker handler registries.
- Document OCR for embedded-text PDFs, scanned PDFs, and supported raster images.
- Local Ollama JSON-extraction workload.
- Configurable FIFO, priority, and per-job fair-share task dispatch; priority
  remains the default.

The current-source Maven verification passed with 51 tests across 19 test
classes. The FIFO/priority/fair-share code is compile- and unit-tested, but
policy ordering has not yet been measured against a freshly started runtime.
Least-loaded and capability-aware worker selection, batching, queue limits,
and admission control remain unimplemented.

The Java services previously listening on ports 8080 and 8082 predate these
changes. They have not been restarted, so all runtime metrics below are
historical baselines and do not verify the latest source.

## Staged Load Results

The harness uploads two generated CSV files per stage, submits all jobs concurrently within that stage, polls completion, and verifies each job's reconciliation totals and result endpoint.

| Stage | Jobs | Rows per input | Stage wall time | Matched pairs/sec | Job completion P95 | Tasks | Output artifacts |
|---|---:|---:|---:|---:|---:|---:|---:|
| Baseline | 1 | 5,000 | 2.97 s | 1,684.77 | 2.93 s | 8 | 8 |
| Load | 4 | 15,000 | 7.68 s | 7,817.50 | 7.57 s | 32 | 32 |
| Peak | 8 | 50,000 | 21.77 s | 18,375.34 | 21.57 s | 64 | 64 |

**Total:** 13 successful jobs; 465,000 row pairs; 104 tasks; 104 output artifacts. The full harness completed in 32.70 seconds. Stage wall time includes artifact upload, job submission, status polling, and result retrieval. Completion P95 is based on the harness's 500 ms polling cadence, not server-side tracing.

Machine free memory was approximately 4.3 GB after the run. Resource usage was not sampled continuously during the load stages, so this report does not claim peak CPU or memory consumption.

Raw stage metrics: [`target/stress-results-20261214-223916.json`](../target/stress-results-20261214-223916.json)

### One-million-row acceptance

Command:

```powershell
.\scripts\tests\million-row-evaluation.ps1 -ApiBaseUrl 'http://127.0.0.1:8080' -RowsPerInput 1000000 -TimeoutSeconds 900
```

The generated bank and ledger inputs contained 1,000,000 identical, valid rows each. A separate sequential reader compared every corresponding input row and produced the expected match count before submission. The distributed job returned the same **1,000,000 `MATCHED`** outcomes, with no other reconciliation outcomes, across 8 tasks and 8 output artifacts.

| Metric | Result |
|---|---:|
| Combined input size | 90,000,080 bytes |
| Input generation | 2.93 s |
| Sequential exact-row oracle | 0.90 s |
| Upload, planning, execution, polling, and result retrieval | 35.05 s |
| Job completion as observed by polling | 29.27 s |
| Distributed throughput | 28,531.05 matched pairs/s |

This is one local run with one worker process and eight CSV partitions. The oracle validates this deterministic all-matching dataset; it is not a general independent implementation of every CSV reconciliation rule. Raw metrics: [`target/million-row-results-20261215-090140.json`](../target/million-row-results-20261215-090140.json). The reusable harness is [`scripts/tests/million-row-evaluation.ps1`](../scripts/tests/million-row-evaluation.ps1).

The million-row runtime benchmark predates the generic workload registry and
OCR changes. The latest source passes Maven verification, but the CSV runtime
benchmark has not yet been rerun against the updated service processes.

### OCR workload checks

The OCR planner and task handler are registered in the API/planner/worker
paths. Unit tests cover embedded-text PDF extraction, scanned-PDF page
rendering through a fake OCR engine, raster-image dispatch, invalid input,
language validation, and size bounds. Tesseract is not installed on this host,
so no real-engine recognition or distributed OCR job has been measured.

### Local LLM workload checks

The LLM planner and worker handler are registered in the workload catalog.
Unit tests exercise request construction, JSON-mode selection, HTTP failure
handling, and output validation against a local HTTP stub. Ollama is not
installed on this host, so no model inference, model-quality evaluation, or
distributed LLM job has been measured.

## Failure and Contract Scenarios

### API contract and persistence

Command:

```powershell
.\scripts\tests\contract-test.ps1 -ApiBaseUrl 'http://127.0.0.1:8080' -CoordinatorBaseUrl 'http://127.0.0.1:8082'
```

Verified:

- Empty artifact references are rejected with HTTP 400.
- An invalid coordinator bearer token is rejected with HTTP 401.
- Uploaded artifacts can be used to submit a job; the persisted job can be read back.
- The completed result had 1 `MATCHED`, 1 `AMOUNT_MISMATCH`, and 2 `MISSING_SIDE` rows, with output artifacts.

### RabbitMQ outage and recovery

Command:

```powershell
.\scripts\tests\broker-outage-test.ps1 -ApiBaseUrl 'http://127.0.0.1:8080' -BrokerContainerName 'rabbitmq_broker' -RecoveryTimeoutSeconds 180
```

The job was readable from PostgreSQL while RabbitMQ was stopped. RabbitMQ became healthy after **14.88 seconds** (outage plus restart); the job completed **2.19 seconds** after recovery and produced one task. The harness restarts the broker in `finally` if the test exits early.

### Coordinator process failover

In the preceding local experiment, the primary coordinator on port 8081 was stopped while the worker was idle. The standby on port 8082 became leader in the single-node etcd instance; after the worker restarted with both endpoints configured, it completed the queued 5,000-row job as 8 tasks. This exercises process failover and worker endpoint discovery, not etcd quorum failure.

## Environment and Test Evidence

- Windows host; Docker daemon available; Node.js 24.20.0; Maven 3.10.2; JDK 25 compiling for Java 21.
- Docker-backed PostgreSQL, MongoDB, RabbitMQ, and etcd were running as single local instances.
- PowerShell parser validation passed for all 5 scripts/modules under `scripts`.
- Maven Surefire reports: `target/surefire-reports/`.
- Runnable API, outage, and load harnesses: [`scripts/tests/`](../scripts/tests/) and [`scripts/stress-test.ps1`](../scripts/stress-test.ps1).
- The application and coordinator were already running for these checks; fresh-start duration was not measured.

An initial contract-harness attempt exposed a helper bug: PowerShell treated an omitted JSON body as an empty string, and the helper attached it to GET requests. The helper now treats null/empty bodies as absent; the rerun passed. No production code change was needed for that test-harness issue.

## Scope and Remaining Gaps

- This validates one local deployment with single-node etcd, PostgreSQL, RabbitMQ, and MongoDB. It does **not** prove quorum tolerance, distributed database failover, broker-cluster behavior, or production availability.
- The load run covers at most 8 concurrent job submissions and 50,000 rows per input file. It is a bounded local baseline, not a capacity limit or production sizing result.
- Accepted jobs and GridFS artifacts remain persisted because the application has no cleanup API; temporary CSV inputs are removed.
- Peak resource usage, long-duration soak behavior, network partitions, host/container loss, and multi-node failure combinations were not measured.
- PostgreSQL failover management, retention/cleanup, and production observability remain outside this test run.

## Project Completion Assessment

| README success criterion / planned phase | Status | Evidence or remaining work |
|---|---|---|
| Distributed CSV job submission and execution | Implemented | API, planner, coordinator, workers, PostgreSQL, RabbitMQ, GridFS; local contract and load checks passed |
| At least 1,000,000 CSV rows and distributed/sequential result agreement | Partial pass | One million generated exact-match rows agreed with the independent sequential row oracle; broader large mixed-outcome datasets still need evaluation |
| One, two, four, and eight workers | Not evaluated | The recorded million-row run used one worker process; scaling results are still needed |
| Coordinator and worker recovery, fencing, duplicate delivery | Partial / unverified | Coordinator process failover and RabbitMQ outage were exercised; worker termination, stale-result rejection, duplicate delivery, and restart-with-in-flight-work still need explicit tests |
| Full minimum failure matrix | Not complete | PostgreSQL/MongoDB failure, delayed heartbeat, slow/poison task, queue overload, and network delay/loss have not been evaluated |
| Scheduling strategies and admission control (Phase 7) | Partial | FIFO, priority, and per-job fair-share dispatch are implemented; least-loaded/capability-aware worker selection, batching, queue limits, admission control, and runtime policy evaluation remain |
| Workload registry and OCR/document support | Partial | API/planner/worker registrations are checked for consistency at startup; a PDF/image OCR path is implemented and unit-tested; actual Tesseract execution and distributed OCR remain unverified |
| Local LLM inference workload | Partial | Ollama JSON extraction is implemented and tested against a local HTTP stub; a real model run, distributed execution, model-aware worker capability, and batching remain unverified |
| Metrics, traces, and dashboards | Not implemented | Structured application logs exist; metrics/tracing/dashboard evidence is absent |
| Multi-node HA deployment | Not implemented | Local Compose uses single-node PostgreSQL, RabbitMQ, etcd, and MongoDB |
| Continuous integration | Configured, hosted run pending | `.github/workflows/ci.yml` runs Maven verification and parses PowerShell harnesses; equivalent checks passed locally |
| Final project deliverables | Partial | HLD/LLD, source, CSV flow, and benchmark evidence exist; ADRs, repeatable worker-scaling benchmarks, dashboards, and demonstration materials remain |

Accordingly, the verified result remains a **working distributed CSV core with a passing pre-refactor 1M-row local evaluation**, plus unit-tested OCR, local-LLM, and scheduler-policy code. The million-row and failure metrics are not yet rerun against the latest source. This is not completion of every roadmap item in `readme.md`, runtime OCR/LLM sign-off, or HA guarantees in the HLD.
