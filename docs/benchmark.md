# TrackwayPay local k6 benchmark

Each iteration authorizes an INR 1,000 sandbox payment and captures it through the authenticated HTTP API. k6 runs a constant arrival rate. Both calls have distinct idempotency keys for each payment.

| Run | Target captures/s | Observed captures/s | HTTP requests/s | HTTP p95 | HTTP p99 | Two-call flow p99 | HTTP errors | Dropped iterations |
|---|---:|---:|---:|---:|---:|---:|---:|---:|
| Warm-up, 12 s | 5 | 4.90 | 9.80 | 3,318.7 ms | 4,257.1 ms | 4,688.8 ms | 0% | 2 |
| Baseline, 30 s | 25 | 25.01 | 50.02 | 17.28 ms | 27.78 ms | 49.50 ms | 0% | 0 |
| Higher load, 30 s | 100 | 100.00 | 200.00 | 9.95 ms | 15.26 ms | 34.00 ms | 0% | 0 |

Environment: one Windows host with 8 logical processors visible to the runner. k6 v2.4.0, Java 21, PostgreSQL 17.12, Keycloak 26.8.2, and a Redis-compatible local test server ran on loopback. The test used one demo merchant, an isolated database schema and a raised test-only write limit. The warm-up preceded both measured runs. The higher-rate run also benefited from an already warm JVM and database, so these samples do not establish a latency-vs-load curve or maximum capacity.

The 100 captures/s run captured 3,000 simulated payments. These numbers measure authorization and capture, including PostgreSQL ledger and outbox writes. The Kafka settlement and outbound webhook workers were disabled for this run. Use the [README](../README.md#load-test) to reproduce the workload.