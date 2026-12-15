# Aglet Project Results

**Updated:** 2026-12-15
**Environment:** Local Windows development machine with Docker-backed services
**Overall status:** CSV core has passing local baselines; the complete roadmap is not finished.
**OCR status:** **Pending**. OCR code and unit tests exist, but real Tesseract and distributed acceptance have not been run.

## Executive Summary

| Area | Status | What is verified |
|---|---|---|
| Distributed CSV core | Baseline passed | Contract, staged load, broker recovery, coordinator process failover, and a one-million-row exact-match evaluation |
| Current Java source | Passed | `mvn --batch-mode --no-transfer-progress verify`: 51 tests, 19 test classes, zero failures/errors/skips |
| Scheduler policies | Partial | FIFO, priority, and per-job fair-share selection compile and have unit coverage; runtime policy behavior has not been measured |
| OCR | **Pending** | PDF/image code and fake-engine unit tests exist; Tesseract is unavailable, so real OCR and distributed acceptance remain pending |
| Local LLM extraction | Partial | Ollama request/response behavior and validation are unit-tested against a local HTTP stub; no Ollama model is installed |
| HA and full failure matrix | Not complete | No multi-node database/broker/quorum evaluation; several required fault cases remain untested |

The runtime figures below are historical local baselines from before the latest
workload-registry, OCR, LLM, and scheduler changes. Java services previously
listening on ports 8080 and 8082 were not restarted to exercise the latest
source. Do not treat these results as measurements of the current service build
or production capacity.

## Current-Source Verification

The latest recorded build ran:

```powershell
mvn --batch-mode --no-transfer-progress verify
```

Result: **BUILD SUCCESS**, 51 tests across 19 test classes, with 0 failures,
0 errors, and 0 skipped. The code compiles for Java 21 using JDK 25. Maven
reported a non-fatal HTTP 401 while attempting to read Flyway repository
metadata; compilation and tests still completed successfully. Existing
deprecation and no-op SLF4J logging notices were also emitted.

The six PowerShell scripts/modules under `scripts` parsed without syntax
errors. The hosted GitHub Actions workflow is configured but its hosted run
has not been verified.

## CSV Performance Results

### Staged local load

The harness submitted concurrent jobs within each stage and checked their
completion, reconciliation totals, and result endpoints.

| Stage | Jobs | Rows per input file | Combined input bytes | Submit batch | Stage duration | Matched pairs/s | Job completion P95 | Tasks | Output artifacts |
|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|
| Baseline | 1 | 5,000 | 480,080 | 116.79 ms | 2.97 s | 1,684.77 | 2.93 s | 8 | 8 |
| Load | 4 | 15,000 | 1,320,080 | 225.76 ms | 7.68 s | 7,817.50 | 7.57 s | 32 | 32 |
| Peak | 8 | 50,000 | 4,400,080 | 484.48 ms | 21.77 s | 18,375.34 | 21.57 s | 64 | 64 |
| **Total** | **13** | **465,000 row pairs** | — | — | **32.70 s** | — | — | **104** | **104** |

P95 is based on the harness's 500 ms polling cadence, not server-side
instrumentation. Approximately 4.3 GB of free memory was observed after the
run; peak CPU and memory were not sampled.

### One-million-row evaluation

The evaluation generated two identical CSV inputs with 1,000,000 valid rows
each. A sequential exact-row oracle compared corresponding rows before job
submission. The distributed job matched the oracle's count.

| Metric | Result |
|---|---:|
| Expected matches from sequential oracle | 1,000,000 |
| Distributed `MATCHED` results | 1,000,000 |
| Other reconciliation outcomes | 0 |
| Tasks / output artifacts | 8 / 8 |
| Combined input size | 90,000,080 bytes |
| Input generation | 2.93 s |
| Sequential exact-row oracle | 0.90 s |
| Upload through result retrieval | 35.05 s |
| Job completion as observed by polling | 29.27 s |
| Distributed throughput | 28,531.05 matched pairs/s |

This was one local run using one worker process and eight CSV partitions.
Throughput is `1,000,000 matched pairs / 35.05 seconds`; a pair means one
corresponding row from each input, not two million independent matches. The
oracle validates this all-matching dataset, not every reconciliation rule.
This benchmark has not been rerun against the latest source.

## Reliability and Contract Results

### API contract and persistence

- Empty artifact references were rejected with HTTP 400.
- An invalid coordinator bearer token was rejected with HTTP 401.
- An uploaded-artifact job was persisted and readable.
- A mixed reconciliation fixture produced 1 `MATCHED`, 1 `AMOUNT_MISMATCH`,
  and 2 `MISSING_SIDE` outcomes, with output artifacts.

### RabbitMQ outage and outbox recovery

- The job remained readable from PostgreSQL while RabbitMQ was stopped.
- RabbitMQ recovered and became healthy after **14.88 seconds**.
- The job completed **2.19 seconds after recovery** and produced one task.
- The test harness restores the broker in a `finally` block.

### Coordinator process failover

In a single-node etcd setup, the primary coordinator was stopped while the
worker was idle. The standby became leader; after worker restart with both
coordinator endpoints configured, it completed a queued 5,000-row job as
eight tasks. This does not test etcd quorum failure or multi-node HA.

## Workload and Feature Status

| Feature | Status | Pending evidence/work |
|---|---|---|
| CSV reconciliation | Implemented; baseline passed | Rerun runtime tests against current source; test broader large mixed-outcome datasets |
| Workload catalog and planner/worker registries | Implemented; unit-tested | Exercise current runtime after restart |
| FIFO, priority, fair-share scheduling | Implemented; compile/unit-tested | Validate ordering and fairness using a freshly started runtime and competing jobs |
| Least-loaded and capability-aware worker selection | Not implemented | Add worker-load/capability selection and tests |
| OCR | **Pending** | Install/locate Tesseract and language data; verify real OCR, distributed job execution, timeouts, and output quality |
| Local Ollama extraction | Partial | Install/start Ollama and model; test real inference, model quality, and distributed execution |
| 1/2/4/8-worker scaling | Not evaluated | Measure throughput, latency, and resource use at each worker count |
| Worker crash, stale/duplicate results, delayed heartbeat | Not fully evaluated | Add explicit fault-injection tests and verify no lost or silently stuck tasks |
| PostgreSQL/MongoDB/storage failure, overload, slow/poison work, network loss | Not fully evaluated | Build and run the remaining failure matrix |
| Metrics, traces, dashboards, soak testing | Not implemented/evaluated | Add observability and repeatable long-duration measurements |
| Multi-node HA | Not implemented/evaluated | Current Compose services are single-node instances |

## Environment and Limitations

- Windows host, Docker, Maven 3.10.2, JDK 25 targeting Java 21.
- PostgreSQL, MongoDB, RabbitMQ, and etcd were single local instances.
- Hardware model, CPU utilization, peak memory, and repeated-run variance were
  not recorded.
- The performance numbers are baselines, not capacity limits, SLAs, or
  production claims.
- Jobs and GridFS artifacts remain persisted because cleanup APIs are not
  implemented.
- OCR and LLM code has unit coverage only; actual provider execution is
  unavailable on this host.

## Reproduction Commands

```powershell
mvn --batch-mode --no-transfer-progress verify
.\scripts\tests\contract-test.ps1 -ApiBaseUrl 'http://127.0.0.1:8080' -CoordinatorBaseUrl 'http://127.0.0.1:8082'
.\scripts\tests\broker-outage-test.ps1 -ApiBaseUrl 'http://127.0.0.1:8080' -BrokerContainerName 'rabbitmq_broker' -RecoveryTimeoutSeconds 180
.\scripts\stress-test.ps1
.\scripts\tests\million-row-evaluation.ps1 -ApiBaseUrl 'http://127.0.0.1:8080' -RowsPerInput 1000000 -TimeoutSeconds 900
```

See [the reliability report](reliability-test-report.md) for scenario details
and known limitations, and the [README](../readme.md) for project scope.
