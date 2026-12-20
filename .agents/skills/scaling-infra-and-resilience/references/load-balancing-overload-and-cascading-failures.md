# Load Balancing, Overload Control & Cascading Failures

Global-to-datacenter load balancing, deterministic subsetting, adaptive throttling, CoDel/LIFO queueing, GCRA, adaptive concurrency, retry budgets, bimodal latency, and metastable failure prevention for Kotlin/JVM, Ktor, Exposed, PostgreSQL 18, Valkey/Redis, Kafka, and Envoy/Nginx fleets.

## 1. Global & Frontend Load Balancing Hierarchy

- **Match LB policy to traffic semantics:**
  - *Interactive low-latency:* nearest healthy DC/region by RTT (with static-stable failover headroom).
  - *Throughput-sensitive:* underutilized links even at slightly higher RTT.
  - *Cache-warmth / non-interactive:* intentionally pin to warm caches to avoid cold-cache miss storms.
- **Layer 1 — DNS Load Balancing & Three Recursive-Resolver Constraints:**
  - Plain multiple `A`/`AAAA` records give equal/random selection with zero weight control; prefer **`SVCB`/`HTTPS` (RFC 9460)** for priority, port, and ALPN (`h3,h2`) endpoint hints.
  - *UDP payload ceiling:* Legacy `512 B` (RFC 1035) -> modern EDNS0 **`1232 B`** safe unfragmented cap (RFC 6891 + DNS Flag Day 2020) before TCP fallback (RFC 7766). DNS MUST resolve to **Virtual IPs (VIPs)**, never individual backend tasks.
  - *Resolver constraints:* (1) Authoritative servers see the recursive resolver IP, not user IP (partially eased by EDNS0 Client Subnet RFC 7871, limited by privacy/NAT); (2) one DNS answer may serve 1 user or millions (track resolver blast radius); (3) recursive caches cannot be purged and some ignore TTLs — short TTLs (`30–60 s`) bound lag imperfectly. Expect RFC 8767 serve-stale and `~30×` resolver retry amplification on authoritative outages.
  - Keep **>= 2 diverse DNS providers**; use **Anycast static IPs** (Global Accelerator / Cloudflare Anycast) ahead of regional LBs for sub-second failover bypassing DNS TTL lag.
- **Layer 2 — VIP / Network Load Balancers (NLBs) & Consistent Hashing:**
  - Stabilized **Anycast + ECMP** steers ingress packets to the nearest PoP while keeping TCP streams coherent across route flaps.
  - **Never** use stateless `id(packet) mod N` — losing 1 backend remaps nearly `100%` of active TCP flows (`mod (N-1)`).
  - Prefer **consistent hashing (Maglev / Ketama)** for flow affinity with zero per-connection state. **Hybrid pattern:** track connections normally for least-loaded precision, and fall back to consistent hashing under DoS or memory pressure. Modern Linux kernel offload uses **eBPF/XDP** (Katran, Cilium Maglev, Unimog).
  - **Packet forwarding matrix:**
    - *NAT:* Full conntrack table; blocks stateless fallback.
    - *L2 MAC-rewrite DSR:* Huge egress savings, zero NLB state — **fatal limit:** NLB and all backends must share one L2 broadcast domain.
    - *L3 encapsulation:* **IPv4+GRE (RFC 2784) = `24 B`**; **IPv6+GRE = `44 B`**; **Geneve (RFC 8926) = `36 B+`** (TLVs up to `260 B`) — crosses L3 racks/regions; requires jumbo internal DC MTU to prevent fragmentation drops.
  - **N+1 redundancy** across nodes (not idle active/passive `1+1`); measure demand as close to the client as possible, **including refused connections (hidden demand)**. Qualify the edge/LB itself against slow or misbehaving backends.

## 2. Datacenter Load Balancing, Health States & Deterministic Subsetting

- **Minimum pool & wasted CPU invariant:** Smallest resilient pool is **`>= 3` replicas** (`>= 2` bare HA floor; losing 1 of 3 leaves 67% capacity). Cluster throughput is bounded by the *hottest* task (`CPU[0]`):
  $$\text{Wasted CPU} = \sum_{i} (\text{CPU}[0] - \text{CPU}[i])$$
- **Three explicit backend states (never conflate with naive active-request caps):**
  - *Healthy* | *Refusing connections* (boot/shutdown/fault) | *Lame duck* (finishing in-flight requests while actively signaling clients to stop sending new work).
  - A static client active-request cap (e.g., `100`) fails both ways: backends saturate below `100`, or slow healthy requests pin `100` on idle-CPU hosts and lock out the fleet.
  - Boot in lame duck to pre-warm connections, JIT, and caches before taking traffic. On `SIGTERM`, enter lame duck (`/readyz` -> `503` + HTTP/2 `GOAWAY` RFC 9113 §6.8 / HTTP/3 `GOAWAY` RFC 9114 §7.2.6), drain (`10–150 s` guideline matched to SLA), and exit.
- **Connection pool subsetting (full mesh `|clients| × |backends|` exhausts RAM/FDs/health checks):**
  - Cap each client to **`20–100` backends** (larger if `|clients| << |backends|` or bursty fan-outs).
  - **Why random subsetting fails:** `300 × 300` at `30%` gives `63%–121%` load spread; at `10%` gives `50%–150%` (`15–45` conns/backend). Uniformity requires `~75%` subsets.
  - **Deterministic subsetting (round-seeded shuffle):**
    ```kotlin
    fun selectSubset(backends: List<Backend>, clientId: Int, subsetSize: Int): List<Backend> {
        val subsetCount = backends.size / subsetSize
        val round = clientId / subsetCount
        val shuffled = backends.toMutableList().apply { shuffle(Random(round)) }
        val start = (clientId % subsetCount) * subsetSize
        return shuffled.subList(start, start + subsetSize)
    }
    ```
    *Guarantees:* Backend connection counts vary by at most `±1`, and distinct round seeds spread any dead backend's spillover **globally** across all survivors rather than piling onto one peer subset.
- **Backend selection policy comparison:**
  1. *Simple Round Robin:* Up to **`2×` CPU spread** (uneven client rates, `100×–10,000×` query cost variance, heterogeneous hardware, `~20%` noisy-neighbor L3/mem bandwidth hits, JIT warmup).
  2. *Least-Loaded Round Robin:* **Error sinkholing trap** — a broken backend returning fast errors keeps active count near `0` and attracts all traffic! *Fix:* count recent errors as active requests. Still ignores CPU vs. I/O wait and other clients' load.
  3. *Weighted Round Robin (WRR / gRPC ORCA gRFC A51 + A58):* Backends piggyback real-time QPS, error rate, and CPU/utilization on responses/health checks. Clients weight by successful QPS per unit utilization penalized by errors — compressing CPU spread sharply.
- **Utilization-aware LB + error-shedding feedback trap:** Pairing a utilization-aware LB with CPU-threshold error shedding makes an overloaded region look *low-CPU* (fast rejects use less CPU!) and pulls *more* traffic in. **Count every error-shed request as `> 100%` CPU** so overloaded regions repel load.

## 3. Overload Survival, Criticality Tiers & Client-Side Adaptive Throttling

- **Survival target:** Keep serving at provisioned capacity without crash or latency collapse under **`2×–10×` overload** — never shut down completely.
- **Normalized capacity (never raw QPS):** QPS drifts with code, payload, and mix. Measure capacity in **normalized CPU time/cores** and **RAM** (in JVM GC runtimes, heap pressure converts straight into CPU pressure).
- **Multi-tenant fairness & isolation:** Sum of customer quotas may exceed pool capacity (statistical multiplexing) while global aggregation enforces per-task effective limits. Isolate spiking/abusive tenants onto a **separate pool + administrative rate limits** before collateral damage hits the shared LB.
- **Client-side adaptive throttling (stops server-side rejection CPU meltdown):**
  - When rejecting `10×` excess traffic via `503`/auth/parsing costs nearly as much CPU as serving, backends melt *just rejecting*.
  - Each client tracks local `requests` and `accepts` over a **`2-minute` sliding window** and drops locally before hitting the wire:
    $$P(\text{reject}) = \max\left(0,\; \frac{\text{requests} - K \times \text{accepts}}{\text{requests} + 1}\right)$$
  - Default **`K = 2`** (`~1` backend reject per accept); strict **`K = 1.1`** when reject cost approaches serve cost (`<= 1` reject per `10` accepts). Zero external dependencies or RTT overhead; pair low-QPS sporadic clients with edge/proxy limits.
- **Four standardized criticality tiers (orthogonal to latency/QoS):**
  1. `CRITICAL_PLUS` — severe user impact on failure.
  2. `CRITICAL` — default production traffic (provision capacity for `CRITICAL_PLUS + CRITICAL`).
  3. `SHEDDABLE_PLUS` — default batch (tolerates partial loss / min–hr delay).
  4. `SHEDDABLE` — frequent partial / occasional full unavailability expected (e.g., latency-sensitive autocomplete).
  - Tag at ingress edge, **propagate transitively** across all downstream hops, and partition quotas/shedding/throttling per tier.
- **Local shedding signals & batch fuse tier:** Shed lowest tiers first using CPU rate, RAM/GC pressure, and **executor load average** (exponentially decayed active running + runnable threads vs. allocated cores). **Set load-shedding thresholds ABOVE the autoscale trigger** (shed only after autoscaling has had a chance — never let nearest-location routing + autoscaling hollow out regional failover floors). Isolate massive batch fleets behind a **batch proxy fuse tier** (`workers -> batch proxy -> backend`) to stop connection-negotiation storms.

## 4. Active Queue Management (CoDel / FQ-CoDel), Adaptive Concurrency & GCRA

- **Queue sizing & ordering:** Size bounded app queues small (`<= 50%` of worker pool, or queueless failover for steady traffic). Under saturation, FIFO serves stale abandoned head items for hours — use **LIFO (newest-first)** or **CoDel (RFC 8289)**:
  - Track **sojourn time** (actual wait time in queue, independent of service speed).
  - Distinguish transient burst (`< target`) from persistent bad queue (`>= target` across sliding `interval`). Drop/shed expired items using inverse-sqrt schedule (`interval / sqrt(count)`).
  - **FQ-CoDel (RFC 8290):** Hash flows into sub-queues with DRR + per-queue CoDel + sparse-flow prioritization so bulk tenants never inflate interactive sojourn times.
- **Adaptive concurrency limiter (TCP Vegas / Envoy Gradient2):**
  - Derived from Little's Law ($L = \lambda \times W$): periodically measure ideal `minRTT` by temporarily clamping concurrency to `min_concurrency` (e.g., `3`), **jittered `15%`** across instances so the fleet never drops throughput simultaneously.
  - Gradient: $\text{gradient} = \min\big(\text{max\_grad},\; (\text{minRTT} + B) / \text{sampleRTT}\big)$ where buffer $B$ (default `25%` of `minRTT`) absorbs benign noise.
  - Update: $\text{limit}_{\text{new}} = \text{clamp}\big(\text{gradient} \times \text{limit}_{\text{current}} + \text{headroom},\; \text{min},\; \text{max}\big)$.
  - Smoothly contracts concurrency as queuing inflates `sampleRTT` (`p50`/`p90`/`p99`) relative to `minRTT`, outperforming brittle static per-instance QPS caps.
- **GCRA rate limiting (`O(1)` memory — single `TAT` timestamp per key) & IETF headers:**
  - Given emission interval $T = \text{window} / \text{rate}$ and burst offset $\tau = \text{burst} \times T$: on arrival at monotonic $t_a$, compute $\text{tat}' = \max(\text{TAT}, t_a)$. Allow iff $\text{tat}' - t_a \le \tau$; atomically persist $\text{TAT}_{\text{new}} = \text{tat}' + T$ (Valkey Lua / atomic CAS). Else emit `429 Too Many Requests` + `Retry-After` = $\lceil (\text{tat}' - \tau - t_a) \rceil$ delta-seconds.
  - Eliminates fixed-window `2×` boundary bursts. Return standardized **`RateLimit-Policy`** (`q`, `w`) and **`RateLimit`** (`r`, `t`) structured headers (IETF `draft-ietf-httpapi-ratelimit-headers`) so clients pace smoothly.

## 5. Single-Layer Retry Discipline, Full Jitter & Deadlines

- **Single-layer retry invariant:** Retry **only** at the layer immediately above the failing backend. `N` layers each retrying `3×` (`4` attempts) turn 1 click into **`4^N`** hits (`4^3 = 64`, `4^4 = 256`).
- **Dual retry budgets:**
  1. Per-request cap: **`<= 3` attempts** (`retry_count: 0, 1, 2` propagated in metadata).
  2. Per-client/process retry budget: **`<= 10%` retry-to-total ratio** (cuts worst-case amplification `3× -> 1.1×`; e.g., gRPC A6 `maxTokens` + `tokenRatio = 0.1` halting retries below `maxTokens / 2`; or `60/min` hard cap).
  - Inspect backend incoming `retry_count` histograms: elevated retries signal cluster-wide overload -> return distinct **non-retriable `"overloaded; don't retry"`** status (local single-pod overload may retry; global overload must **not**).
- **Full Jitter exponential backoff:**
  - **Formula:** `delay = random(0, min(cap, base * 2^attempt))`.
  - Fixed additive jitter (e.g., `+0..1 s` on a `32 s` cap) still creates synchronized herds (`up to 20×` prior global RPS peak on quick-error bursts!).
- **Strict HTTP retry eligibility (RFC 9110 §10.2.3):**
  - *Safe to retry:* `408`, `421`, `425` (RFC 8470 0-RTT -> 1-RTT), `429` (+ `Retry-After`), `503` (+ `Retry-After`).
  - *Retry ONLY if idempotent or carrying `Idempotency-Key`:* `500`, `502`, `504` (ambiguous — server may have committed!).
  - *NEVER retry:* `400`, `401`, `403`, `404`, `405`, `412`, `422`, `501`.
  - Emit `Retry-After` as **delta-seconds** (immune to client/server clock skew); bound honored `Retry-After` by a hard cap and remaining caller deadline.
- **Kafka client/broker overload:** Broker quotas (`producer_byte_rate`/`consumer_byte_rate`/`request_percentage`) throttle silently by delaying responses + muting TCP channels (no error code) and apply **per broker** (unbalanced leaders shrink effective quota `N×Q -> 1×Q`). One slow disk or dead RAID BBU stalls cluster producers ("One Bad Egg"). Bound producer retries by wall-clock **`delivery.timeout.ms > measured leader failover time`** (leaving `retries = MAX_INT`) — never shrink `request.timeout.ms` under overload (reconnect churn worsens congestion).
- **Ambiguous RPC outcomes:** Only explicit success is trustworthy — timeouts (`DeadlineExceeded`), dropped ACKs, and resets may have committed remotely; require persistent idempotent retries + receiver deduplication.

## 6. Bimodal Latency, Fan-Out Stragglers & Metastable Failures

- **Bimodal latency math:** `10` servers × `100` threads = `1,000` threads serving `1,000 QPS` (`100 ms` avg). If just `5%` (`50 QPS`) hang on a `100 s` deadline, they hold **`5,000` thread-seconds**, collapsing goodput to `1,000 / (5,000 + 95) = 19.6%` (`80.4%` errors!) while mean latency hides it. *Defenses:* tight proportional deadlines, stage-by-stage remaining-deadline checks, **propagated cancellations**, percentile alerting (`p95`/`p99`/`p99.9`), and **`25%` per-client/keyspace thread caps**.
- **Always go downward in the stack:** Ban intra-layer peer proxying on request paths (causes distributed thread-pool deadlock and burns overhead when capacity is scarcest). Return a hint/redirect so the caller retries the authoritative peer.
- **Scatter/gather straggler amplification:** A root waiting for the slowest of `N` leaves amplifies `1%` (`p99`) slow/failing leaf rate to **`1 - 0.99^N`**: `4.90%` at `N = 5`, **`63.4%` at `N = 100`** (`~99%` requires `N ≈ 459`). Replicate every leaf shard behind a LB, stop fanning out where fixed overhead dominates, and hedge/copy speculatively only with strict retry budgets.
- **Batch/window burst smoothing & queue stability:**
  - Prefer **unaligned phase-shifted fixed windows** (`hash(key) % size`) and per-key delay triggers over globally aligned `:00`/microbatch windows.
  - Weigh **dynamic work rebalancing (liquid sharding / lease-validated autoscaling workers)** against static epoch task allocation (simpler ordered-TCP recovery, vulnerable to stragglers and cluster-size failure scaling).
  - API schemas may publish default RPC deadlines; both server (terminate overlong work) and client (cancel unneeded work) enforce them.
  - Queue stability requires **`L / P < I`** (latency `L`, parallelism `P`, interarrival `I`); target `L / P <= 0.9 × I` for burst margin. `L / P = I` diverges under variance. Idle workers steal from the **back** of the longest queue.
  - Use **Join** (wait for all shards) only when mandatory; prefer optimistic parallel **Reduce** trees.
  - **Chandy-Lamport snapshot progress bound:** Global checkpointing requires cluster **`MTTF >> T_snapshot`**; when failure rate approaches snapshot duration, rollback loops livelock.
- **Cache classification:** *Latency cache* (origin survives cold at peak) vs. *capacity cache* (hard dependency — dies cold!). Load-test **cache-disabled**; protect capacity caches via overprovisioning, lame-duck prewarm, gradual ramps, warm peers, or externalized Valkey/Redis + staggered/jittered TTLs + `XFetch`/singleflight.
- **Metastable failure lifecycle & recovery hysteresis:**
  1. *Vulnerable state:* High utilization or reliance on opportunistic/uncommitted slack CPU.
  2. *Trigger:* Transient spike, GC STW pause, config push, cold cache, or slow disk.
  3. *Amplification (persists after trigger vanishes!):* Retry storms, cache eviction -> DB reload, obsolete FIFO work, connection-pool churn, JVM GC death spiral, LWLock collapse.
  4. *Metastable equilibrium:* Fleet stuck at ~0 goodput. **Recovery hysteresis:** if a `10,000 QPS` fleet melts at `11,000 QPS` into a `10%` healthy crash-loop, dropping load to `9,000 QPS` **fails** — load must drop below surviving capacity (`~1%` traffic cut) until drained/warm!
- **5-step immediate cascade mitigation playbook:**
  1. Add capacity (only if not crash-looping).
  2. Separate process liveness vs. readiness probes & pause aggressive orchestrator kills.
  3. Canary-restart wedged/GC-spiraling pods (**confirm cold cache is not the trigger first**).
  4. Cut traffic drastically (`~1%`, shedding prefetch/`SHEDDABLE` first) until stable/warm, then ramp progressively (`1% -> 10% -> 30% -> 50% -> 100%`, `30+ min` nominal SLO exit gate).
  5. Force degraded mode via kill switches, pause batch/background work, and block Queries of Death.
- **Bug-induced cascading failover hazard:** Automatic failover on a *deterministic code bug* crashes primary -> fails to backup -> immediately crashes every backup in sequence. Start with manual failover until signals mature, validate with chaos drills, and pair with priority degraded modes.
- **8-tier prevention priority:** (1) Load-test past breaking point + impulse + recovery hysteresis (plus cache-off & blackholed noncritical deps); (2) Capacity plan `N + 2` against *measured committed* breaking points (never slack CPU); (3) Bounded `<= 50%` queues + CoDel/LIFO; (4) Load shedding + canary-exercised degraded modes; (5) Single-layer jittered retry + budgets; (6) Tight propagated deadlines/cancellations + `25%` fairness caps; (7) Protected capacity caches + lame-duck warmup; (8) Always go downward in the stack.
