# Load, Soak, Chaos & Fault-Injection Verification

Anchored to Kotlin/JVM, Ktor, Exposed, PostgreSQL 18, Valkey/Redis, Docker/Testcontainers, Linux. Verification suites that expose capacity cliffs, resource leaks, network/storage partitions, degraded-mode failures, and native/socket edge cases before production traffic does.

## 1. Defense-in-depth verification layers

Treat reliability verification as five distinct layers — passing one never substitutes for another:

1. **Regression testing** — replays prior defects, operational incidents, and malformed inputs (`Query-of-Death` payloads that previously crashed parsers/routers/workers) on every build.
2. **Validation & sanitization** — boundary, schema, encoding, and contract enforcement at every ingress/egress seam.
3. **Invariant verification** — automated checks of protocol, authz, schema, and state-machine invariants under nominal and adversarial input.
4. **Reconciliation** — continuous cross-store comparison (ledger vs balance, DB vs cache, primary vs replica, source vs sink) flagging silent drift.
5. **Chaos & recovery testing** — controlled fault injection proving graceful degradation, bounded blast radius, and tested recovery.

## 2. Capacity, longevity, cache & hostile load testing

- **Prove peak throughput when prod is quieter:** if live production traffic sits below the throughput SLO, run periodic load tests driving traffic up to and **beyond the breaking point** to measure saturation behavior and confirm latency stays within SLO at the top throughput goal.
- **Impulse & hysteresis tests:** drive sudden step/spike impulses above capacity and then drop traffic back to normal; verify the service recovers without metastable retry loops, stuck queues, or permanently pinned pools.
- **Automated autoscaling baselines:** run repeatable load-test baselines that actually trigger horizontal/vertical scaling rules and verify scale-out latency, cold-start readiness, and scale-in drain safety.
- **Multi-day longevity (soak) tests:** include realistic **daily idle windows** alongside sustained load to catch slow memory/FD/connection leaks, pool-eviction bugs, GC fragmentation, and idle-connection firewall/NAT timeouts that short flat runs miss.
- **Hostile load profiles (never happy-path-only scripts):** include cookie-less clients, `404`/miss storms, aggressive scrapers, slow/stuck readers and writers, `2×–5×` peak conversion surges, `100%` stability-only traffic (no cache/feature shortcuts), skewed `10:1` read/write or hot-key ratios, and power-law/Zipfian data distributions.
- **With-cache vs without-cache load tests:** execute load suites both with warm caches and with caches disabled/bypassed to prove uncached origin survival on cache loss, and measure cold-cache warmup storms (thundering-herd stampede resistance).
- **Representative traffic replays:** capture globally and temporally representative production request distributions (sanitized of PII and replay-safe for side effects) to catch cross-endpoint contention, diurnal skew, and regional latency interactions missed by synthetic uniform scripts.

## 3. Production fault-injection governance & 5 chaos prerequisites

Before running any load, stress, fault-injection, blackhole, or chaos exercise against production (or production-sharing infrastructure):

- **Budget & stop controls:** gate exercises on remaining SLO error budget, verified fast rollback confidence, and an explicit pre-agreed **stop threshold** (automated abort trigger when error rate/latency/saturation breaches bounds).
- **Five chaos prerequisites** (all required before injecting live faults):
  1. **Observability & clear steady-state hypothesis** — measurable SLIs that distinguish healthy from degraded in seconds.
  2. **Contained blast radius** — start in staging or a single canary cell/tenant/AZ, never fleet-wide first.
  3. **Automated kill switch / abort** — instant fault removal without manual SSH choreography.
  4. **Rollback & recovery confidence** — proven rollback path and on-call readiness during the window.
  5. **Prior baseline hardening** — known single points of failure and missing timeouts/breakers already fixed (do not inject chaos just to re-discover an undocumented missing timeout).
- **Degraded-mode verification:** explicitly blackhole noncritical dependencies in tests and run continuous **degraded-mode canaries** proving timeouts, circuit breakers, bulkheads, fallbacks, and partial responses keep core user journeys healthy when optional deps vanish.
- **Isolated Game Days & DR rehearsals:** schedule tabletop and isolated Game Day / disaster-recovery simulations (fault-injection drills, failover rehearsals, malformed-request regression tests) to verify both technical failover and runbook clarity before real incidents.

## 4. Out-of-process fault-injection harnesses

Test distributed/storage failure modes with real out-of-process proxies, kernel controls, and simulation harnesses — never in-process mock exceptions alone:

| Failure Mode | Harness / Mechanism | What to Assert |
|---|---|---|
| TCP resets, multi-port blackholes, slow trickle, asymmetric drops, latency spikes | Out-of-process multi-port proxy (`Toxiproxy`), Linux `tc netem` | Bounded deadlines, zero leaked connections/goroutines/threads, clean retry budgets, no cascading pool exhaustion |
| Partitions, split votes, leader-lease drift, 2PC coordinator crashes, partial quorum writes | Distributed fault harnesses (`Jepsen`-style history checkers), deterministic simulation | Linearizability / monotonicity / session guarantees, no split-brain dual commits, stale leader fenced |
| Clock skew & monotonic/wall-clock jumps | Virtualized/injected clocks, step-skewed NTP containers | Lease expiry, JWT `exp`/`nbf`, retry backoff, and cursor ordering remain safe |
| Filesystem crashes, `fsync()` errors, partial writes, bit rot | `dm-flakey`, fault-injecting FUSE/storage layers (`CharybdeFS`, `CrashMonkey`) | Crash consistency, checksum/CRC detection, clean startup recovery, no silent corruption |
| Broker/downstream random errors | Fault-injecting filter/proxy (randomly failing filter between pipeline stages) | DLQ routing, idempotent retry, backpressure, no poison-pill starvation |

## 5. Continuous synthetic probes & `4xx` anomaly detection

- Run continuous lightweight **synthetic probes** against critical read/health/canary paths with **`0%` expected failure** to detect outages, DNS/TLS expirations, and routing blackholes independent of organic traffic volume.
- Alert on **`4xx` anomaly spikes** (not just `5xx`): a sudden jump in `400`/`401`/`403`/`404`/`429` often indicates a broken client contract, bad deploy, WAF rule regression, auth-key mismatch, or aggressive bot/scraper campaign.

## 6. OS, native-process & socket-edge verification

When testing JNI/native bindings, custom servers, reverse-proxy/socket layers, or low-level Linux networking:

- **Process isolation for leaky/crashing native tests:** run risky or stateful native/C-interop tests in a forked child process (`fork()` + `wait()`) so memory/FD leaks, global signal handlers, or `SIGSEGV`/`abort()` cannot corrupt the parent test runner.
- **Stream & pipe edge tests:** explicitly exercise **partial reads/writes** (short-read/short-write loops), **`EINTR` interrupted-syscall restarts**, **`EPIPE`/`SIGPIPE`** handling on abrupt peer close, and **half-close `SHUT_WR` drain** (server finishes sending response after client closes write half).
- **Restart & dual-stack failover tests:** verify **`SO_REUSEADDR`** permits immediate server restart while old sockets sit in `TIME_WAIT`; test dual-stack **`getaddrinfo()`** resolution and IPv4/IPv6 failover when one family is unreachable or blackholed.
- **Event-loop & `io_uring` resilience:** under edge-triggered **`EPOLLET`**, assert handlers drain to `EAGAIN` (handling partial reads without stalling) while enforcing a **bounded work quantum** so one chatty socket cannot starve peers; verify clean runtime fallback to `epoll`/blocking I/O when **`io_uring_disabled=2`** (or blocked by seccomp).

## 7. Kotlin/JVM anchors

- Load/soak tooling: Gatling or k6 against an isolated production-like target (pinned PG 18, Valkey, matching JVM heap/GC flags and CPU limits).
- Testcontainers + `Toxiproxy` module for repeatable multi-port latency/reset/bandwidth/blackhole JUnit 5 integration tests; use `withNetworkAliases` so proxy faults hit real TCP paths.
- Keep heavy soak, chaos, and fault-injection suites tagged (`@Tag("soak")`, `@Tag("chaos")`) outside the `<10 min` commit stage, running on scheduled/pre-release gates.
