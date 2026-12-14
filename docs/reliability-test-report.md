# Reliability and Load Test Report

**Generated:** 2026-12-14
**Target:** Local Aglet development deployment (`http://127.0.0.1:8080`)
**Overall:** PASS for the bounded local scenarios below; this is not a production-capacity or multi-node HA sign-off.

## Summary

| Check | Result | Evidence |
|---|---|---|
| Application readiness | PASS | API `/health` and coordinator `:8082/health` returned HTTP 200 |
| Java unit tests | PASS | `mvn -q test`; exit code 0; 18 tests across 8 suites, no failures/errors/skips |
| API contract and persistence | PASS | Exit code 0; invalid request 400, invalid token 401, job read-back and successful reconciliation |
| RabbitMQ outage and outbox recovery | PASS | Exit code 0; job persisted while broker was stopped, then succeeded after broker recovery |
| Staged load | PASS | Exit code 0; 13 jobs, 465,000 matched row pairs, 104 tasks and 104 output artifacts |
| Coordinator process failover | PASS | Prior local experiment: worker completed an 8-task job after primary coordinator stopped and standby became leader |
| Browser E2E | N/A | API/messaging service; no browser UI |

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
