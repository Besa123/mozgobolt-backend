# Resilience Antipatterns and Failure Modes

Failure mechanics, propagation math, database/transport collapse modes, and structural defenses for Kotlin/JVM, Ktor, Exposed, PostgreSQL 18, Valkey/Redis, S3, SSE, and Docker/Linux backends.

## 1. Systemic Failure Model

- **Fault -> Error -> Failure:**
  - *Fault:* Incorrect internal state (latent defect, unchecked boundary, stale socket, leak).
  - *Error:* Incorrect observable output or side effect (corrupted payload, unintended mutation).
  - *Failure:* System stops serving valid transactions (powered on and listening, yet unresponsive).
- **Correlated cascades (never independent):** Layered failures are coupled, not coin flips. Prolonged downstream **stress** (slow dependency) produces distant **strain** (caller heap exhaustion, saturated worker pools, DB I/O contention).
- **Interactive complexity + tight coupling:** Hidden cross-service links invalidate operator mental models during incidents; tight coupling amplifies cracks across tiers. Design explicit fault-containment barriers — decide upfront which non-critical features shed first so core transactions survive.
- **Longevity definition:** Sustain transaction processing across at least one full release cycle, including multi-hour overnight idle windows. The two dominant longevity killers are **memory leaks** and **unbounded data growth**.
- **System-level transaction:** An end-to-end user action spanning multiple HTTP requests, DB transactions, and external calls. Distinguish transient **impulses** (short load spikes) from prolonged **stresses** (sustained slowdown or saturation).
- **Four redundancy prerequisites:** Redundancy delivers zero HA unless all four hold: (1) no single point of failure, (2) reliable fault detection, (3) reliable failover mechanism, and (4) proven failover via live testing/drills. Most real outages stem from **mundane causes** (config pushes, expired certs, bad deploys, disk-full, resource exhaustion) rather than exotic hardware loss.
- **False-timeout math, panic thresholds & constant work:**
  - Set finite timeouts above tail percentiles (`p(100 - false_timeout_%)`, e.g., above `p99.9` unless hedging) and audit every third-party client default.
  - **Fail-open health-check panic threshold:** If `> 50%` of endpoints fail health checks simultaneously, ignore health status and spread across all endpoints so surviving nodes are not overloaded into cascade; pair with **heartbeat watchdog restarts** for wedged event loops.
  - **Load-leveling queues & Constant Work:** Buffer async bursts in durable load-leveling queues to protect fixed-capacity backends; design control planes for **constant work** (fixed periodic full-state sync regardless of steady vs. failure state) so outages never multiply control-plane traffic.
- For algorithmic/entropy DoS, transport hangs, PostgreSQL lock/`work_mem`/WAL bombs, and silent operational failure modes, see [database-transport-and-dos-failure-modes.md](./database-transport-and-dos-failure-modes.md).

## 2. The 12 Core Stability Antipatterns

### 2.1 Integration Points (Primary Source of Cracks)
- **Topology scaling:** Fan-in/fan-out hub (**butterfly**) = `2N` edges; full inter-service mesh (**spiderweb**) = up to `N(N - 1)` (`O(N^2)`) directed edges. Edges always outnumber nodes.
- **Socket physics — slow failures kill harder than fast failures:**
  - *Fast failure:* Closed port returns TCP `RST` in `<10 ms` on the same L2/L3 segment; caller fails cleanly.
  - *Slow failure:* Full listen queue, dropped `SYN/ACK` or data `ACK`, silent `accept()` without reading/replying, or unread large request body filling the peer's TCP receive window and stalling caller `write()`. Default blocking `read()` waits indefinitely; Linux `net.ipv4.tcp_retries2 = 15` stalls writes for `~13–30 min` depending on initial RTO (RFC 1122 / RFC 6298).
- **HTTP boundary hazards:** Peers return unexpected status codes (`418`, `451`), HTML error pages or proxy-injected pages on JSON endpoints, or mismatched `Content-Type` / binary payloads. Parse external responses strictly against status, `Content-Type`, and schema before domain mapping (RFC 9413; avoid blind auto-binding).
- **Client/vendor libraries:** Third-party SDKs often hide unbounded pools, blocking sockets, or unsafe serialization. Keep library callbacks **non-blocking and lock-free** — hand payloads to bounded queues/workers so you never invert locks or stall internal I/O threads.
- **Resource cleanup across failover:** Virtual IP (VIP) failover moves the IP across hosts, **never TCP connection state**. Pooled sockets become silently dead. Always isolate inner and outer cleanup (Kotlin `.use {}` / `try-with-resources`) so an exception closing a `Statement`, stream, or body never skips returning/closing the `Connection` or HTTP response.
- **Layer-peeling diagnostics:** Inspect at least two abstraction layers below the app: JVM thread dumps (`jcmd <pid> Thread.print`, or JDK 21+ `jcmd <pid> Thread.dump_to_file -format=json` to capture virtual threads; `SIGQUIT` writes only to `stdout` — never redirect `stdout` to `/dev/null`), plus offline `tcpdump` captures. JDK 13+ (JEP 353) uses `NioSocketImpl` / `sun.nio.ch.Net.poll`.

### 2.2 Chain Reactions
- Occurs inside a **homogeneous horizontally scaled cluster** when nodes share a load-dependent defect (memory leak, deadlock, race condition).
- **Survivor load amplification math:** Losing `1` node out of `N` shifts its load onto `N - 1` survivors (`+1 / (N - 1)` relative jump): `8 -> 7` nodes jumps `+14.3%` per survivor; `2 -> 1` instantly doubles (`50% -> 100%`).
- **Runaway signature:** Shrinking inter-crash intervals (`6 min -> 3 min -> seconds`) until the tier vanishes.
- **Defenses:** Fix the underlying defect; isolate pools via **Bulkheads**; autoscale replacements faster than propagation; protect callers with **Circuit Breakers**.

### 2.3 Cascading Failures (Primary Crack Accelerator)
- A crack in a lower layer jumps upward into callers, amplifying maximally at **high fan-in** services via (1) unbounded pool/thread waits tying up caller workers, and (2) aggressive or speculative retries treating outages as transient blips and saturating CPU with retry loops and error logging.
- **Defenses:** Explicit finite timeouts on every call/checkout, strict error classification before retrying, Circuit Breakers, and adaptive concurrency shedding. See [load-balancing-overload-and-cascading-failures.md](./load-balancing-overload-and-cascading-failures.md) for metastable loops and recovery hysteresis.

### 2.4 Users, Sessions, and Hostile Traffic
- **Capacity boundary:** Maximum sustainable throughput at acceptable SLO latency under a realistic request mix. Autoscaling buggy apps converts crashes into runaway cloud bills unless capped by budget governors.
- **Session dead-time bloat:** In-memory sessions occupy heap throughout inactivity TTL ("dead time") after a user leaves. **Active session counts strictly overestimate concurrent users.** Low heap can even starve logging allocations and blind telemetry — pair internal metrics with external synthetic probes and business-event counters.
  - Externalize lean sessions (Valkey/Redis, opaque IDs only — never paginated results or carts). Never rely on `SoftReference`/`WeakReference` as memory guards (`WeakReference` clears eagerly; `SoftReference` delays via `-XX:SoftRefLRUPolicyMSPerMB`, causing GC cliffs). Use bounded caches (Caffeine W-TinyLFU `maximumWeight`/`maximumSize` + TTL).
- **Inbound vs. outbound socket scaling:** Inbound listeners distinguish clients by 4-tuple `(src_ip, src_port, dst_ip, dst_port)` and scale well past 64k sockets (bounded by RAM and `nofile`/`fs.file-max`/`fs.nr_open`). Outbound clients/proxies hitting one `(dst_ip, dst_port)` from one `src_ip` exhaust `net.ipv4.ip_local_port_range` (default `32768–60999`, ~28k ports) — scale via HTTP/2–3 multiplexing (RFC 9113/9114), connection pools, or multiple source IPs.
- **Expensive-to-serve mix:** Test `2×–5×` expected converter ratios plus a `100%` expensive-flow **stability-only** run (do not size prod hardware to the `100%` test).
- **Unwanted traffic:** Serve anonymous landing pages and retired-URL `404`s statically off CDN/edge without touching sessionful tiers or DB; defer session creation past headers/cookies; ignore advisory-only `robots.txt` (RFC 9309) and enforce expiring edge/WAF blocks + per-key GCRA rate limits.

### 2.5 Blocked Threads (Proximate Cause of Most Hangs)
- **Hung != crashed:** JVM services stay alive at `~0%` CPU with every worker blocked while idle-pool health endpoints report `200 OK`. Track one decisive signal: **can the service complete real end-to-end transactions?**
- **Coroutines & virtual threads still block:** Decoupling concurrency from OS threads does **not** eliminate exhaustion of bounded DB pools, semaphores, rate limiters, or heap. JDK 24 (JEP 491) removes `synchronized` carrier-thread pinning on virtual threads, yet holding any lock or semaphore across slow remote I/O still blocks callers logically.
- Prefer immutable snapshots and lock-free reads over `synchronized` methods (intrinsic monitors serialize unrelated parallel reads). Never hand-roll pools or concurrent queues; avoid `synchronized` inside subtypes implementing a non-blocking interface (LSP concurrency hazard); invalidate cluster caches via pub-sub rather than `O(N^2)` point-to-point calls.

### 2.6 Self-Denial Attacks
- **Human-triggered:** Mass emails/notifications carrying exact launch timestamps, CDN-bypassing deep links, or session IDs in URLs; partner bulk catalog scraping. Defend with static CDN landing pages, waved sends, pre-autoscaling (cloud boot lags minutes), and zero URL session IDs.
- **Machine-triggered:** Single centralized lock managers or hot rows serializing the fleet; linear frontend traffic causing exponential backend fan-out. Approximate shared-nothing, shard hot state, use optimistic CAS (`version`), or decouple via queues.

### 2.7 Scaling Effects
- Many-to-one dependencies and `O(N^2)` peer-to-peer meshes degrade superlinearly jumping from `1–2` QA nodes to dozens/hundreds in prod. Replace meshes with pub-sub, queues, or partitioned sharding sized to expected max fleet count.

### 2.8 Unbalanced Capacities
- High-concurrency front ends (thousands of coroutines/pods) hitting low-concurrency back ends or rate-limited APIs. `1:1` QA ratios mask the cliff until prod mix shifts `2×–10×`. Test the provider's **most expensive endpoint** at `2×` max caller concurrency (or `10×` historical peak) and confirm clean shedding + automatic recovery.

### 2.9 Dogpile (Synchronized Transient Bursts)
- Triggered by simultaneous cold-cache cluster restarts, `:00`/midnight cron jobs, synchronized config polls, lock-release stoplight clumping, fixed-interval retries, or un-jittered load-test think times. Mitigate with staggered restarts, phase-shifted unaligned windows (`hash(key) % size`), deterministic config-hash cron offsets, and Full Jitter exponential backoff.

### 2.10 Force Multiplier (Runaway Control Loops)
- Automation (*sense -> compare -> actuate*) acts at machine speed with zero situational judgment. Stale desired state, conflicting controllers, partitioned observers reporting "0 healthy nodes", or fast polling (`1 s`) vs. slow VM boot (`5 min` -> `300` duplicate nodes) cause instant fleet outages. Gate every actuator behind Governors ([resilience-patterns-timeouts-breakers-and-load.md](./resilience-patterns-timeouts-breakers-and-load.md)).

### 2.11 Slow Responses
- **A slow response is strictly worse than an immediate refusal/error.** It pins resources on caller and provider simultaneously and triggers human reload amplification. Hunt zero worker slack, GC CPU `100%`, chatty WAN hops, full TCP receive windows, and slow DB queries holding pool slots.

### 2.12 Unbounded Result Sets
- Design for **"zero, one, or lots."** ORM 1-to-many lazy/eager traversals punish power-law outlier tenants (`1,000,000×` median fan-out); stalled purges bloat queue/audit tables; breaking out of app loops early still wastes DB scan, I/O, and locks. Enforce hard bounds in SQL/protocol (`LIMIT n` / Exposed `.limit(n)` / `FETCH FIRST n ROWS ONLY`, keyset pagination preferred over deep `OFFSET`), require bounded `limit` on every collection API, and actively purge from day one.

## 3. Concrete Failure Trace Matrix

| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Manual `finally { stmt.close(); conn.close() }` on untimed pool | VIP failover moves IP w/o TCP state -> `stmt.close()` throws -> skips `conn.close()` -> pool drains `N/N` -> idle status stays `200 OK` -> callers hang forever. | Kotlin `.use {}`; HikariCP `connectionTimeout` + `keepaliveTime` + `socketTimeout`; worker-aware `/readyz`. |
| LIFO pool + silent firewall idle drop | Overnight traffic reuses conn #1; idle conns expire NAT/firewall TTL -> morning surge hits dead sockets -> `tcp_retries2=15` stalls `13–30 min`. | HikariCP `keepaliveTime < maxLifetime`, TCP keepalives, `TCP_USER_TIMEOUT` (RFC 5482), explicit `socketTimeout`. |
| `synchronized` cache or SDK callback holding monitor across I/O | Downstream stalls -> thread holds monitor -> callers pile up on `get()` or vendor I/O thread -> entire service freezes. | Lock-free snapshots; non-blocking callback handing to bounded queue; timeout + breaker + bulkhead. |
| Homogeneous cluster w/ load-triggered leak | Node 1 OOMs -> survivors absorb `+1/(N-1)` load -> crash cadence accelerates (`6m -> 3m -> s`) -> total tier loss. | Fix leak; bulkheads; autoscale faster than leak curve; caller breaker. |
| Unbounded `SELECT ... FOR UPDATE` on polling table | Purge stalls -> millions of rows -> booting nodes lock & load all rows -> OOM -> next booting node grabs lock and crashes. | SQL `LIMIT` / `SKIP LOCKED` batching; steady-state purging from day one. |
| Infinite HTTP timeout + direct domain mapping | Peer stops reading body -> send buffer fills -> `write()` hangs; or HTML error page crashes deserialization. | Separate connect/read/write timeouts; check status + `Content-Type` + schema first. |
| Session creation on cookieless/`404`/bot hits | Proxy/crawler spawns mass sessions + DB `last_login` lock contention -> heap/CPU/net saturate. | Serve anonymous & `404` statically off CDN; defer sessions; lean Valkey sessions; edge GCRA. |
| Partitioned observer + fast poll vs. slow VM boot | Partitioned node gossips `0` healthy; or `1 s` loop spawns VM/s over `5 min` boot -> fleet deleted or `300×` billed. | Observer sanity cutoff, hysteresis, capacity floors, momentum accounting, budget cap. |

## 4. Verification & Load-Testing Checklist
- **Longevity test:** Multi-day moderate load **with daily multi-hour idle windows** exposing leaks, growth, midnight rollovers, and firewall/pool idle eviction.
- **Skew & mix tests:** Mirror prod instance ratios (`10:1+`, never `1:1`); inject `2×–5×` converter rates + `100%` expensive-flow stability-only pass + power-law data skews.
- **Hostile noise:** Cookieless floods, retired-URL `404` storms, scraper patterns, dropped sockets mid-request, slow-readers (`rwnd=0`), `T(N)`/`T(N+1)` algorithmic growth checks, and jittered think times.
- **Failure-path tests:** Unreachable host, `10-min` connect hang, mid-stream drop, silent accept, slow `2-min` query, `10k` impulse, disk-full during error logging, and `pg_crash` failover simulation.
- **Postmortem evidence:** Restore service first; preserve primary logs, thread dumps, packet captures, `ss`/cgroup stats, and live-vs-baseline config diffs.
