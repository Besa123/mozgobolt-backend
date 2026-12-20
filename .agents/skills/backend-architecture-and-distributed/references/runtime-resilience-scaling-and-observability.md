# Runtime Resilience, Control/Data Plane, Caching, Scaling & Observability

## 1. Control Plane vs. Data Plane, Static Stability & Availability Math
- **Two-plane split:** *Data plane* sits on the hot request path (favor **AP**, ultra-low latency, high scale); *Control plane* handles config/topology/coordination off the hot path (favor **CP**, lower scale). Every control plane must close its feedback loop: **Monitor → Compare desired state → Corrective action** (verify config application / canary gates).
- **Static stability (survive control-plane outages & mass restarts!):** Data planes MUST continue serving — and **cold-start** — from cached/durable **constant-work** full snapshots (e.g., periodic full config dump to S3 independent of delta size!) when the control plane is unreachable. Prevents synchronized fleet restarts from crushing a tiny control plane.
- **Availability math & nines:**
  - *Serial hard deps:* `A_total = prod(A_i)` (`0.9999 × 0.99 = 0.9899`).
  - *Parallel independent:* `A_total = 1 - prod(1 - A_i)` (two `99%` → `0.9999`).
  - *Downtime budgets:* `99%` = `14.4 min/d`; `99.9%` = `1.44 min/d` (`43.2 min/30d`, `2 h 11 m/quarter`); `99.99%` = `8.64 s/d`; `99.999%` = `864 ms/d`. AWS Compute SLA: `99.5%` single EC2 vs. `99.99%` Multi-AZ regional (still credit-only — isolate across host/rack/SAN/AZ/provider!).
- **4 redundancy prerequisites:** (1) added LB/coordination doesn't lose more availability than gained, (2) reliably distinguish healthy vs. unhealthy, (3) survive degraded mode (`N + k` headroom), (4) safely return to full redundancy.
- **Scalability vs. Elasticity & 4 axes:** *Scalability* = gradual concurrency growth; *Elasticity* = instantaneous burst absorption (needs low **Mean Time to Startup [MTTS]** & small units). Exhaust simplest axes first: **Vertical → Horizontal duplication → Partitioning → Functional decomposition** (validated by automated load tests!). Remember **team comms grow `O(n^2)`** and **goodput collapses past capacity** into timeouts/retries!

## 2. Four Cross-Boundary Read Patterns & Caching Rules
| Read Pattern | Mechanism | Pros | Trade-Offs / Hard Limits |
|---|---|---|---|
| **Interservice Call** | Sync HTTP/gRPC to owner | Simplest, unbounded data, fresh | Stacks network + authZ + DB latency; couples availability (`prod(A_i)`) & scaling. |
| **Column Schema Replication** | Async event copies read-only cols locally | Fast local SQL join, outage isolation | Eventual lag; **write-governance hazard** (consumer must never mutate copied cols!). |
| **Replicated Cache** | In-process cache grid pushed from owner | Nanosecond reads, outage-resilient post-hydration | **Eventual (NOT linearizable)**; RAM `size × sum(instances)` (keep tens of MB in pods); owner-first cold start; **K8s DNS/control-plane discovery + mTLS** (never multicast!). |
| **Data Domain (Shared Schema)** | Direct SQL joins inside shared BC | Strong consistency, FKs, speed | Schema-change blast radius; coarse security (needs RLS/roles). |

- **Golden Rule of Caching:** *Ideal number of caches = zero.* Caching is a measured optimization — **never a capacity crutch**! Origins + load shedding MUST survive total cache loss. Minimize cache layers (two uncoordinated `60 s` caches produce **`118 s` staleness** — propagate remaining absolute expiry or use notification invalidation **+ heartbeats** to catch silent broker drops!).
- **Thundering herd & outage resilience:** Tame cold-start/miss storms with **singleflight** request coalescing + stale-while-error TTLs (disabling eviction on origin outage chooses Availability over Consistency).
- **Immutable static assets:** Content-hashed URLs + `Cache-Control: public, max-age=31536000, immutable` (`RFC 8246`; `RFC 9111 §5.2.2.1` has no 1-year spec cap — invalid `Expires` strings like `"Never"` MUST be treated as *already expired* per `RFC 9111 §5.3`!). Set safe fail-closed `Cache-Control` defaults (`no-store` / bounded `max-age`) before route-specific overrides.

## 3. Transport, Load Balancing, Gateways, Meshes & Isolation
- **TCP/HTTP/DNS foundations:**
  - **Connection reuse mandatory:** Active-closing TCP endpoint enters `TIME-WAIT = 2 × MSL` (`RFC 9293`; **`60 s`** Linux `TCP_TIMEWAIT_LEN`, `120 s` Windows) → unpooled churn exhausts ephemeral ports (`EADDRNOTAVAIL`). Never use removed `tcp_tw_recycle`.
  - **BDP & HTTP HOL:** `Throughput_max = WinSize / RTT` (`IW = 10 MSS`, `CUBIC`/`BBR`, `RACK-TLP`). HTTP/1.1 (`RFC 9110`/`9112`) serializes; HTTP/2 (`RFC 9113`) muxes over 1 TCP (TCP HOL loss); HTTP/3 (`RFC 9114`/QUIC `RFC 9000–9002`/QPACK `RFC 9204`) isolates per-stream loss (keep HTTP/2 fallback).
  - **Anycast vs. stateful TCP:** Don't terminate stateful TCP directly on plain BGP Anycast without consistent-hash L4 proxies / shared conn state (route flaps trigger `RST`).
  - **DNS static stability:** Never use raw DNS round-robin across ephemeral IPs (JVM `networkaddress.cache.ttl` pins dead IPs!). Point DNS at health-checking LBs or K8s Services/Consul; serve stale DNS entries during nameserver outages. DoT (`853`)/DoH (`443`)/DoQ (`853` UDP) ≠ DNSSEC (`RFC 9364`).
  - **End-to-end fate sharing:** Keep critical transaction state at endpoints, not stateful middleboxes/ALGs.
- **Load balancing & health checks:**
  - **Power of Two Random Choices** beats cached global min-load metrics (which cause herd oscillation!). Never require sticky LB sessions.
  - **Fail-open health checks:** Decouple `/health` readiness from optional dependencies; combine active probes + passive outlier detection + **panic threshold (e.g., Envoy 50% healthy floor)** so a buggy probe cannot empty the whole fleet!
- **Dumb pipes, smart endpoints:** Keep north-south **API Gateways** thin (TLS, AuthN, rate limits — never domain aggregation/vendor DSLs; use BFFs/GraphQL resolvers!). Use **Service Meshes** (Envoy sidecars or ambient sidecarless `ztunnel`/waypoints, eBPF/Cilium) only when scale warrants — meshes generally don't parse broker payloads.
- **Execution isolation:** One instance per container/VM with cgroup limits (never shared app containers with shared session state!). Untrusted multi-tenant code needs **Firecracker / Kata / gVisor** microVMs (not bare kernel-sharing Linux containers). Cap FaaS concurrency (`Lambda 15 m`, Cloud Run funcs `60 m HTTP / 30 m task / 9 m event`) with pooling proxies (PgBouncer/RDS Proxy) in front of non-elastic DB/Valkey tiers. Use OpenTofu/Terraform/Pulumi IaC; mutate desired state instead of killing ASG pods manually.

## 4. Downstream Resiliency Triad, Load Shedding & Metastable Loops
- **Explicit finite timeouts EVERYWHERE (zero infinite defaults!):** Size to `p(100 - false_timeout_%)` (e.g., `p99.9`). Audit defaults:
  - *JVM/Ktor:* Ktor `HttpTimeout` (`request`, `connect`, `socket`), `java.net.http.HttpClient` (no default request timeout on `.send()`!), **HikariCP** (`30 s` default — lower for web APIs!), **pgjdbc** (`connectTimeout`/`socketTimeout = 0` infinite!).
  - *Other:* `fetch` (use `AbortSignal.timeout(ms)`), `XHR` (`0`), Python `requests` (`None`), Go `DefaultClient` (`0`), `.NET` (`100 s`).
  - **Bound BOTH pool-worker acquisition AND socket I/O timeouts**, isolate **per-downstream bulkhead pools**, and propagate remaining **deadline budgets** (`downstream_timeout <= parent_budget - elapsed_ms`; stop retrying when `elapsed + backoff + call_timeout > budget`!).
- **Single-layer retries + full jitter + retry budget:** Retry **only** transient idempotent failures (`503`/`504`, **never `4xx`/`404`/`501`**!) at **ONE layer** of a call chain (`3^3 = 27×` storm!). Formula:
  `delay = random(0, min(cap, initial_backoff * 2^attempt))`, retry budget **`<= 10–20%`** of traffic.
- **Circuit breakers + honest HTTP codes:** `Closed -> Open -> Half-Open -> Closed` (never return `200 OK` with error JSON or `4xx` for DB outages — breaks breakers!).
- **Upstream load shedding & rate limiting:** Shed excess load (`503`, drop oldest/lowest-priority first) before thread/RAM/FD exhaustion. Enforce global quotas (`429` + `Retry-After` + `RFC 9457` + IETF `RateLimit`) via `O(1)` sliding buckets or **atomic Valkey/Redis GCRA Lua script** (never `GET -> +1 -> SET`!). **Auth/abuse fail-safe:** General API quotas may fail open/static-stably if quota store drops; **login/OTP/reset endpoints MUST fall back to local in-memory rate limits!**
- **Breaking metastable failover oscillation:** Running 2 replicas above 50% single-node load + aggressive retries causes ping-pong crashes even after the root fault clears! Provision `N + k` headroom, shed load, cap/jitter retries, and temporarily drain/throttle ingress to break the self-sustaining loop.
- **Async I/O ≠ non-blocking workflow:** Kotlin coroutines / `async/await` avoid pinning OS threads during I/O, but still block *logical* workflow progress and still require timeouts and persisted correlation state across restarts.

## 5. Observability Day-One Baseline, SLOs & Testing/Delivery Strategy
- **Mandatory day-one baseline:** Emit **structured JSON** directly from the app (never heavy regex parsing inside host log forwarders!) with **one high-cardinality wide event per work unit** (OTel root span + correlated logs, propagating **W3C `traceparent`/`tracestate`** — three-pillar silos destroy correlations at write time!). Emit **async non-blocking** (drop debug/info first under backpressure), **scrub PII**, use **tail/error-biased sampling** (100% errors, e.g., 1% healthy), and archive raw logs to S3 (never treat OpenSearch/ES as sole authoritative DB!).
- **TSDB cardinality ban:** Never put `user_id`, `email`, or `request_id` into Prometheus labels — unbounded IDs belong on wide events/traces.
- **User/business + Rasmussen boundaries:** Link user intention/outcome events (`start_checkout`/`end_checkout`) and frontend TTFT/cost-per-interaction with backend spans; surface Rasmussen's 3 boundaries (*acceptable performance, economic failure, unacceptable workload*). Include **data correctness/freshness/durability SLIs**.
- **SLIs, Little's Law & multi-window burn-rate alerting:**
  - `SLI = good_events / total_events` (`0..1`); track **`p99`/`p99.9`**, not averages — **`L = lambda * W`** means `1%` stalled at `20 s` on `10k RPS` (`200 ms` mean) **doubles threads `2,000 -> 4,000`**!
  - `Burn Rate = (% budget consumed) / (% SLO window elapsed)`. `< 2x` → work-hours ticket; **`>= 14.4x` over 1h/5m** → page on-call with runbook (**EEMUA** criteria: Relevant, Unique, Timely, Prioritized, Understandable, Diagnostic, Focusing; independent alert path!). **Mitigate first** (rollback/scale), run **blameless postmortems** (never blame "human error"!), freeze features when budget exhausts. Keep human experts in the loop (don't outsource judgment to "AI anomaly detection").
- **True CI, Testing Strategy & Progressive Delivery:**
  - Daily trunk integration + stop-the-line on red + **build once** immutable digest-pinned OCI artifact + externalized config + dynamic non-secret feature flags separated from secret managers.
  - Replace shared multi-team E2E gates (Great Pile-Up / Metaversion!) with per-service tests + stubs + Testcontainers + Pact CDCs (`~10:1` pyramid heuristic; test-double ladder: *real → fake → contract+mock → stub/mock last*). **Zero flake tolerance** (quarantine immediately).
  - Separate **deployment** from **release** (feature flags, blue-green, metric-gated canaries via Argo Rollouts/Flagger, side-effect-safe shadow runs). Run **isolated Game Days / Chaos** (Toxiproxy, LitmusChaos, AWS FIS) with zero prod-data/cred leakage, and validate scaling rules with automated load tests.

## Temptation / Bug -> Exact Failure / Attack Trace -> Sound Fix
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Opening fresh TCP conn per outbound HTTP call | Active-close sockets fill `TIME-WAIT` (`60 s` Linux) → ephemeral ports exhaust (`EADDRNOTAVAIL`). | Persistent pooled HTTP/1.1–2 connections + bounded keep-alive. |
| Mass fleet restart hitting control-plane API directly | All pods fetch config simultaneously → control plane collapses → new pods cannot start. | Constant-work full config snapshots on S3 + static-stable local cache. |
| Cached LB global min-load score / health check w/ no panic floor | Idle server gets 100% traffic (oscillation); buggy `/health` typo drains 100% of healthy pods! | Power of Two Random Choices + decouple soft deps + **50% panic threshold** + outlier detection. |
| `requests` / `pgjdbc` / HikariCP default timeout + 3-hop retries | Gray packet loss hangs pools at `0%` CPU; `3^3 = 27×` retries amplify blip into total meltdown. | Finite connect/pool-wait/socket timeouts + deadline propagation + **1-layer** full-jitter retry + budget. |
| Non-atomic `GET bucket -> +1 -> SET` or fail-open auth limiter | Concurrent requests bypass quota; Valkey outage removes brute-force protection on `/login`. | Atomic Valkey GCRA Lua script; **local in-memory fallback** for auth/abuse endpoints. |
| External cache carrying 95% origin capacity | Valkey blip dumps `20×` QPS onto DB → CPU/pool saturates → site-wide outage. | Keep origin survivable + load shedding (`503`) + small local stale-while-error singleflight cache. |
| Shared E2E env + flaky tests + `200 OK` error JSON | Pile-up forces lockstep Metaversion; flakes hide real regressions; `200 OK` keeps circuit breaker closed! | Per-service tests + CDCs; quarantine flakes; honest `2xx`/`4xx`/`5xx` + `RFC 9457`. |
| Unbounded `user_id` Prometheus label + regex log forwarder | Cardinality explodes TSDB RAM/disk; forwarder regex CPU starves co-located service. | Low-cardinality TSDB labels; in-app async JSON wide events + OTel W3C traces + tail sampling. |
| Alerting on avg latency or raw `1h` SLO breach | `1%` slow `20s` tail doubles threads silently; raw `1h` breach of `30d` SLO is only `0.14%` budget (3 a.m. fatigue). | `p99`/`p99.9` + multi-window burn-rate (`14.4x` 1h/5m) linked to runbook + EEMUA hygiene. |

## Concrete Kotlin / Ktor / JVM Anchors
- **Ktor Client:** Configure `HttpTimeout` (`connectTimeoutMillis`, `socketTimeoutMillis`, `requestTimeoutMillis`), bounded CIO/OkHttp pool, per-downstream client instance (bulkhead).
- **HikariCP / pgjdbc:** Explicit `connectionTimeout` (`1–3 s` web APIs, not `30 s`), `pgjdbc` `connectTimeout` + `socketTimeout` > 0 (`socketTimeout` matched to statement timeout + buffer).
- **Observability:** OpenTelemetry Java Agent/SDK + W3C `traceparent`/`tracestate` + structured JSON logs (no PII, async ring buffer dropping DEBUG/INFO first).
