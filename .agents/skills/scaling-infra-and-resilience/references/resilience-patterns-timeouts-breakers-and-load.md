# Resilience Patterns: Timeouts, Breakers, Bulkheads, Load & Governors

Executable resilience patterns, Kotlin/JVM/Ktor/HikariCP/`pgjdbc`/PostgreSQL 18 knobs, reliability ceilings, async decoupling, and out-of-process fault-injection harnesses.

## 1. Scale Math, Dependency Ceilings & Selective Application
- Rare defects become certainties at scale: `10,000,000 req/day × 3 yr = 10,950,000,000` failure opportunities.
- **Pattern count is never a quality metric.** Map every pattern to a concrete boundary threat (hang, retry storm, fan-in skew, unbounded queue, runaway automation).
- **Hard-dependency reliability ceiling:** Plan against *declared dependency SLOs*, not best observed history. A `99.98%` service with a hard synchronous dependency on a `99.95%` component achieves at most `0.9998 × 0.9995 ≈ 99.93%` (`∏ A_i`, e.g., 5 hops at `99.9%` drops to `0.999^5 ≈ 99.5%`, plus consumer network/ISP error rates on the critical path). Demote hard dependencies via caching, async decoupling, or tested degraded modes; maintain backfill/recompute/reprocess/replay tooling for recovery.
- **Delay equation for containment:** Engineer preventive/detective barriers so $\text{Delay}_{\text{post-detect}} > T_{\text{detect}} + T_{\text{alarm}} + T_{\text{respond}}$. Never assume serial human checks multiply independence ($p^k$ correlated-failure fallacy).
- **Explicit failure posture:** Choose **fail-safe** (safety/availability priority), **fail-operational** (keep core serving degraded), or **fail-secure / fail-closed** (auth, ACLs, credential/revocation validity, checksum faults, brownouts) per threat model — **never fail open** on security-critical paths or fall back to weaker auth/unbounded credit without strict blast-radius caps.
- **Assume partial compromise:** Design operational resilience assuming `~0.01%` of accounts may be compromised at any time (per-account velocity caps, cooling delays, rapid freeze/recovery).

## 2. Timeouts & Latency Budgeting (Outbound Calls, Pools & Locks)
- **Rule:** Every remote socket, HTTP call, RPC, pool checkout, lock wait, and query cancel **must** specify a finite timeout. Never call no-timeout convenience overloads (note: browser/JS `fetch`/`XHR` have **zero default timeout** — always wire `AbortController` deadlines).
- **Encapsulate once:** Route each dependency through a single Gateway/Query adapter so timeouts, metrics, error classification, and breakers live in one place.
- **Kotlin / Ktor / HikariCP / `pgjdbc` / PostgreSQL 18 anchors:**
  - *HikariCP (fixed pool: `maximumPoolSize == minimumIdle`):*
    - `connectionTimeout` (ms): fail fast waiting for a slot (`1000–3000 ms` below endpoint budget, never leave default `30000 ms` on user-facing hops).
    - `validationTimeout` (ms): strictly `< connectionTimeout`.
    - `keepaliveTime` (ms): strictly `< maxLifetime` (`30000–120000 ms`) to probe idle sockets before NAT/firewall silent drops.
    - `maxLifetime` (ms): rotate below DB/LB/firewall idle cutoffs with jitter (default `1800000 ms`).
    - Size per instance so `sum_i (pool_i × maxReplicas_i) <= PgBouncer/PG budget` (`<= 4×` DB cores active backends behind PgBouncer) across all autoscaling services. Never auto-expand PostgreSQL pools under saturation.
  - *`pgjdbc` (`dataSourceProperties`):* `connectTimeout` (s), **`socketTimeout` (s; default `0` = infinite — MUST set slightly above server `statement_timeout`)**, `cancelSignalTimeout` (s, default `10`, bounds out-of-band query cancel socket), `tcpKeepAlive = true`.
  - *PostgreSQL server-side bounds:* `statement_timeout`, `lock_timeout`, `idle_in_transaction_session_timeout` (plus `transaction_timeout` on PG 17+).
  - *HTTP outbound fetches:* Set strict connect + read + write timeouts (e.g., `<= 3 s` on user-facing edges) and cap redirect hops (`< 10`). Avoid synchronous external HTTP calls on hot `GET` read paths.
  - *Coroutine cancellation caveat:* Kotlin `withTimeout` cancels cooperatively — it does **not** preempt blocking JDBC/socket I/O on `Dispatchers.IO`. Pair coroutine deadlines with driver `socketTimeout` + PostgreSQL `statement_timeout` (or non-blocking `r2dbc-postgresql` / Ktor CIO/Netty).
  - *Cross-hop deadline propagation & dead-instance reply loss:* Subtract elapsed + transit/post-processing margin before starting downstream calls; abort immediately if remaining budget `<` minimum useful work. Synchronous request-response creates temporal coupling and dead-instance reply loss when a peer crashes mid-flight — require finite timeouts plus idempotent retry or async correlation.
  - *Crypto vs. network latency budget:* DC roundtrip is `>= 0.5 ms` while Java SunEC P-521 verify costs `~5 ms` CPU. Batch single-buffer `hmac.doFinal()` calls to slash KMS/HSM roundtrips, reuse persistent mTLS sessions, and pass `-Djava.security.egd=file:/dev/urandom` (or rely on default non-blocking `SecureRandom()`) to prevent container entropy stalls.
- **Database health & recovery guards:**
  - `pg_isready` exit codes: `0` accepting, `1` rejecting/starting/recovery, `2` no response, `3` client error — does **not** distinguish primary vs. standby; pair with `SELECT pg_is_in_recovery()`.
  - Catch and retry `SQLSTATE 40001` on Hot Standby recovery conflicts.
  - Maintain a time-delayed standby (`recovery_min_apply_delay`, **never** with `hot_standby_feedback = on`) as a human-error recovery buffer.
- **Mobile & wireless client resilience:** Treat measured bandwidth/latency as transient (`< 1 s` validity — never cache). Plan for continuous Wi-Fi/cellular/HetNet handoffs with bounded backoff and offline queueing. Serve SSE/WebSocket + REST over **HTTP/2–3** to avoid HTTP/1.1's 6-socket per-origin self-DoS; enforce message chunking + `bufferedAmount`/send-queue backpressure against single-stream WS/DataChannel HoL blocking.
- **Outbound vs. inbound:** Timeouts guard *outbound* calls (weak stopgap for giant result sets); Fail Fast / Shed Load guards *inbound* traffic.

## 3. Circuit Breaker & Avoiding Untested Fallbacks
- **State machine:**
  1. `Closed`: Track fault density over a sliding window or leaky bucket (e.g., `5` faults in `30 s` trips; `5` faults in `5 h` does not).
  2. `Open`: Reject immediately without calling the peer; after cooldown timeout, transition to `Half-Open`.
  3. `Half-Open`: Admit limited trial call(s); success resets to `Closed`, failure re-opens for another cooldown.
- **Separate failure classes:** Tighter thresholds for hangs/timeouts than fast `RST`/connection-refused; **exclude `4xx` client validation/auth errors** so bad caller input never trips the breaker for healthy users.
- **Scope & lock-free concurrency:** Keep breakers **in-process and lock-free** (e.g., Resilience4j `CircuitBreaker`). **Never** store breaker state in a remote shared store (injects a remote failure mode into the safety switch), and **never** serialize healthy outbound calls behind a coarse `synchronized` mutex. Complement with sidecar/Envoy local passive outlier detection.
- **Explicit fallback contracts & avoiding fallback amplification:**
  - Rare, untested fallbacks rot silently and often trigger cascades by slamming an unscaled backup path with 100% of primary load (e.g., cache-miss DB stampede). Prefer **failing fast / shedding** over complex unexercised fallbacks, or **continuously exercise degraded modes** on a live canary slice.
  - Co-design fallbacks with domain stakeholders using explicit `Result`/`AppResult` types (never silently return `emptyList()` to hide failure). Choose selectable degraded modes upfront (read-only mode, feature disable, deferred writes, allow/deny lists) rather than binary up-vs-total-outage.
  - Decide **yield** (queries completed / total) vs. **harvest** (fraction of complete data returned per response) explicitly under partial failure as continuous SLAs rather than binary up/down; define split-brain write conflict/recovery policy and disclose async-replica read staleness.
- **Observability & control:** Emit metrics and structured logs on every state transition; expose authenticated manual open/reset/bypass controls on the internal admin plane.

## 4. Bulkheads, Isolation & Kill Switches
- **3-tier bulkheads (location, infrastructure, code) — audit for hidden shared dependencies:**
  - *Location / cloud:* Separate AZs, regions, cells, or shuffle-sharded cohorts (never assume co-located VMs on one host are independent).
  - *Infrastructure / service:* Dedicated deployments or pools per criticality/tenant (e.g., critical writes isolated from reporting/search; separate public read replicas from private write critical paths). Audit for hidden shared dependencies piercing bulkheads (shared DB locks, queues, WAL, SAN, co-located hypervisor).
  - *Code / process:* Linux `cpuset` / cgroup v2 limits; isolate untrusted/expensive parsers (XML, PDF, media) in memory/CPU-capped bulkheads so concurrent jobs cannot multiply into host OOM; separate coroutine dispatchers/thread pools per dependency; **reserve an isolated admin/diagnostic pool** so operators can inspect dumps or drain while business pools saturate.
- **Dynamic kill switches:** Runtime feature/pool toggles (dropping a non-critical pool `max` to `0` or disabling expensive ranking/enrichment) halt cascades in seconds without waiting for fleet redeploys.
- **Single-node recovery stampede guard:** Re-enabling one healthy pod out of `N` hung pods behind an LB must not attract `100%` of fleet traffic. Apply fleet-wide rollout or pair with shedding/adaptive concurrency.

## 5. Steady State & Destructive-Action Guardrails
Every resource accumulator **must** pair with a recycler operating at `>=` accumulation rate for `>= 1` release cycle with zero manual SSH ("cattle, not pets").

| Accumulator | Failure Mode | Required Recycler / Bound |
|---|---|---|
| DB tables / queues / audit rows | Scan I/O growth, latency creep, bloated `FOR UPDATE` | **App-driven purging from day one** (respects domain/FK invariants). Batch with `LIMIT` + keyset / `SKIP LOCKED` or time-partition drop. |
| Disk logs & temp files | `ext2/3/4` reserves `5%` for root (non-root fails at `95%`); reentrant logger catches disk-full `IOException` and logs recursively -> `100%` CPU + OOM | Size-based rotation + `stdout` JSON shipping off ephemeral containers. **Never** log recursively from a logging failure handler. |
| In-memory caches | Unbounded key space -> GC thrash -> OOM | Bound explicitly (Caffeine W-TinyLFU `maximumSize`/`maximumWeight` + TTL). **Never** use un-jittered periodic full flushes; use **jittered TTL**, probabilistic early expiration (`XFetch`), or singleflight coalescing. Test cache-bypass fallback under load. |
| Sessions & blobs | Heap bloat / disk exhaustion | Lean external Valkey/Redis sessions with TTL; stream uploads to S3 with lifecycle expiration rules. |

- **Time-to-exhaustion alerting:** Alert on linear extrapolation (`free_storage_MB / avg_write_MB_per_hour < 10 h`) rather than static `99%` disk thresholds.
- **Deletion grace-period guard:** Protect irreversible deletion jobs/endpoints against rogue automation or operator typos with a bounded grace/verification window before hard purge (without degrading into perpetual soft-delete retention).
- **Anti-flooding & threshold perturbation:** Cap per-client submission rates and deduplicate per spatial bucket/client ID; add slight randomized perturbation to crowd-sourced dispatch thresholds to resist coordinated DoS manipulation and under-reporting bias.

## 6. Fail Fast, Pre-Auth Limiting & Top-Level Containment
- **Order of rejection (*mise en place*):**
  1. Upstream firewall/CDN/WAF absorbs volumetric L3/L4 UDP amplification (distinct from L7 HTTP DoS and authenticated quotas).
  2. LB rejects immediately (`503`) when zero backends are healthy instead of queuing.
  3. **Rate-limit BEFORE expensive auth/KDF** (Scrypt `~100 ms / 32 MiB` caps HTTP Basic at `~10 req/s/core`): use non-blocking fail-fast permits (`tryAcquire()` — **never** block HTTP worker threads!) and shed with `429 Too Many Requests` + `Retry-After`.
  4. Validate request syntax, auth, params, and limits **before** checking out a DB connection or hydrating entities.
  5. Check Circuit Breaker state and pool availability before multi-step work.
- **Error separation (RFC 9457 `application/problem+json`):** Distinct `4xx` for client errors (`400`/`422`), auth (`401`), authz (`403` or `404` existence hiding), rate limit (`429`), vs. `5xx` unavailability (`503` + `Retry-After`).
- **Transaction-scoped top-level containment:** Handle expected conversion/arithmetic faults close to the source with tested contingencies, backed by a top-level unit-of-work handler that rolls back state-changing requests atomically and returns a generic `500` (preventing half-committed state or stack leaks).

## 7. Let It Crash (Scoped Recovery)
Restart cleanly instead of attempting brittle in-place corruption cleanup **only when all 4 prerequisites hold**:
1. **Limited blast radius:** Isolated actor, coroutine worker, or small stateless pod whose crash leaves peer state intact.
2. **Fast replacement:** `us–ms` actors or fast-starting containers (never multi-minute-booting monoliths).
3. **Hierarchical supervision:** Track **restart density** with exponential backoff + crash-loop security alerts (Kubernetes `CrashLoopBackOff` / systemd `StartLimitBurst`). Never wrap processes in bare infinite `while` loops.
4. **Automatic reintegration:** Caller breakers or LB readiness probes restore traffic post-warmup.

## 8. Handshaking, Async Decoupling, CQRS Waiters & Webhooks
- **HTTP handshaking:** Signal overload via `503 Service Unavailable` + `Retry-After` (RFC 9110 §15.6.4, §10.2.3) and readiness probes so LBs pull saturated pods out early. Back up with edge limits and caller breakers (saturated pods may fail to answer probes).
- **Planned maintenance choice:** Explicitly choose `503 Service Unavailable` + `Retry-After` vs. `202 Accepted` deferred queueing (only when all upfront validation still executes synchronously).
- **Break synchronous RPC SLA webs:** Synchronous chains multiply availability failure probability across teams — decouple bounded contexts via async event brokers / durable queues (`202 Accepted`), paired with `Idempotency-Key` or optimistic concurrency guards on every mutating endpoint, compensating workflows, and **Dead Letter Queues (DLQs)** so one semantically invalid or CRC-corrupt poison pill never stalls a partition forever.
- **Dual priority queues:** Split fresh incoming items and retry backlogs into separate queues so post-outage retry floods never starve fresh latency-sensitive traffic.
- **Bounded CQRS read-your-own-writes waiters:** When collapsing async CQRS behind a blocking HTTP `GET`, mandate **non-blocking coroutine suspension**, explicit `(entityId, minVersion/minOffset)` waiter target, strict timeout, and a bounded waiter queue so consumer lag cannot exhaust HTTP workers or heap.
- **Webhook overload resilience:** Receivers verify auth/schema and enqueue asynchronously within `< 200 ms` (returning `2xx`, zero inline business work). Senders cap retries (e.g., `5` over `24 h`), honor `Retry-After`, and expose pull/redelivery endpoints (`GET /notifications`, on-demand redelivery) so slow/down receivers never exhaust sender queues.

## 9. Shed Load vs. Create Back Pressure (Little's Law)
- **Little's Law:** $L = \lambda \times W$ (in-flight = arrival rate × residence time). Unbounded queues drive memory and latency to infinity. **Every queue, channel, buffer, and executor queue must be finite.**
- **Four explicit full-queue policies:** (1) Drop newest (telemetry/best-effort), (2) Drop oldest (latest-value GPS/price conflation), (3) Reject loudly (`503`/`429`), (4) Block producer (**back pressure**, TCP `rwnd` / bounded Kotlin `Channel` `SUSPEND`).
- **Boundary placement:**
  - *Public/untrusted edges -> Shed Load first:* Cap concurrency with a semaphore or **adaptive concurrency limiter** (Gradient2/Vegas — see [load-balancing-overload-and-cascading-failures.md](./load-balancing-overload-and-cascading-failures.md)). Emit `503` + `Retry-After` fast; never block edge threads on slow outbound queues.
  - *Internal finite consumers -> Back Pressure first, Shed Load second:* Bounded async/reactive flows with separate inbound/outbound pools so broken consumers trigger timeout/`503` or `202` — alert whenever back pressure engages.

## 10. Governor (Braking Automation)
Place a **stateful, time-aware, asymmetric Governor** between control logic and destructive/costly actuators (autoscalers, teardowns, IP blockers, remediation scripts):

| Safeguard | Concrete Rule |
|---|---|
| **Asymmetric U-shaped curve** | Fast response inside safe band; progressive resistance approaching unsafe bounds (scale-down, bulk delete, IP block, spend cap). |
| **Minimum capacity floor** | Hard lower bound (`N_min`) preventing scale-to-zero; maintain minimum-per-location failover floor. |
| **Human confirmation gate** | Pause and page when desired-vs-current delta exceeds threshold (heuristic: removing `> 50%` capacity). |
| **Observer sanity threshold** | If discovery/observer reports `> 80%` of fleet down (heuristic), suspect partition — halt automated teardown and alert. |
| **Hysteresis & cooldown** | Scale up rapidly on LB-observed healthy capacity (discount unhealthy/zombie nodes); scale down slowly after cooldown stabilization. |
| **Momentum / deceleration** | Count pending in-flight boots against `5 min` VM boot lag so a `1 s` loop stops ordering redundant instances. |
| **Runaway, FinOps & quarantine cap** | Hard max instance/spend ceiling per window; kill switch on autoscaler; never let auto-recovery override a manual quarantine failover; alert on every clamp. |

## 11. Devious Out-of-Process Test Harnesses
In-process mocks never reproduce TCP/HTTP stalls or silent drops. Pair unit tests with an out-of-process fault-injection server (`Toxiproxy`, Envoy `envoy.filters.http.fault`, dedicated multi-port proxy) injecting:
- Accept TCP, never send bytes (silent hang).
- Accept, drip `1 byte / 30 s` (slow-loris defeating naive connect timeout).
- Accept, stream garbage / mismatched `Content-Type` / malformed chunking.
- Accept, send `RST` / close mid-payload.
- Packet loss, latency jitter, reordering, oversized bodies exceeding heap/limit, and **unsolicited timeouts on idempotent mutations**.
- Log every received request on the harness side to diagnose silent caller hangs/crashes. Pair with `pg_crash` for PostgreSQL pool failover tests and continuous cache-bypass tests.
