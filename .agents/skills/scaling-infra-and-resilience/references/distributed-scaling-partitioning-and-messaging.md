# Distributed Scaling, Partitioning, Membership & Async Messaging Resilience

Horizontal/elastic scaling models, partitioning & consensus sharding, cluster membership, adaptive failure detection, service boundaries, and asynchronous messaging resilience for Kotlin/JVM, Ktor, Exposed, PostgreSQL 18, Valkey/Redis, Kafka, and Kubernetes fleets.

## 1. Scaling Axes, Goodput Math & Availability Ceilings

- **Series vs. parallel availability math:**
  - *Serial dependency chain:* `A_total = ∏ A_i` — a 5-hop synchronous chain (`A -> B -> C -> D -> E`) of `99.9%` services achieves only `0.999^5 ≈ 99.5%`.
  - *Parallel redundant replicas:* `A_total = 1 - ∏ (1 - A_i)` — two independent `99.9%` paths yield `99.9999%` only when failure domains are isolated.
- **Goodput saturation curve:** Beyond the utilization knee, queuing and retries push latency exponentially upward while *effective goodput collapses* below peak capacity. Measure and capacity-plan against the goodput knee, never raw accepted RPS.
- **Geo-proximity, RTT & Bandwidth-Delay Product (BDP):** Interactive cross-region hops multiply TCP/TLS round-trip delays. Size socket/HTTP2 flow-control windows to `BDP = bandwidth × RTT` and colocate chatty read/write hops within one region/AZ.
- **Scale-up vs. scale-out:** Scale *up* first until hardware/fault-domain ceilings hit (avoids network hops, serialization, and consensus overhead); scale *out* along three orthogonal axes:
  1. **X-axis (cloning):** Stateless horizontal replicas behind an LB.
  2. **Y-axis (functional split):** Decompose distinct subdomains/capabilities.
  3. **Z-axis (data partitioning):** Shard state by tenant, key range, or `aggregateId`.
- **Scalability vs. Elasticity (MTTS):** *Scalability* handles gradual concurrency growth; *Elasticity* absorbs sudden bursts via low **Mean Time to Startup (MTTS)** and fine-grained deployment units (AppCDS / CRaC / native binaries + fast readiness).
- **Scale per active workload unit:** Allocate elastic/serverless compute proportional to *active* workload units (open sessions, active tickets/streams) rather than total registered tenants so marginal idle-tenant onboarding cost stays near zero.
- **Data-plane vs. control-plane split & static stability via blob snapshots:** Control planes mutate routing/config asynchronously and publish immutable desired-state **snapshots to object storage/CDN**; data planes serve traffic from local cached snapshots so control-plane outages never stall request handling.
- **Multi-AZ vs. multi-region isolation:** Multi-AZ provides low-RTT synchronous HA against facility/rack faults; multi-region provides geo-latency, sovereignty, and regional blast-radius isolation using asynchronous replication and explicit split-brain conflict policies.

## 2. Partitioning, Sharded Consensus, Storage Splits & Cache Tiers

- **Break single-leader bottlenecks:** Replace a single global leader with **sharded per-partition consensus leaders (Multi-Paxos / Multi-Raft)** so unrelated partitions commit in parallel.
- **Consistent hashing & hot-key splitting:** Consistent hashing moves only `~K / N` keys on node addition/removal (vs. `~100%` under `hash(k) % N`). When key cardinality skews (hot tenant/celebrity key), split/salt hot keys (`key#0..k`) across shards.
- **Range-skew hot-splitting invariant:** When splitting or migrating a hot range partition, **complete data copy/relocation to the new shard BEFORE flipping routing metadata** — updating the partition map early routes live requests to unhydrated shards.
- **Event Store horizontal sharding:** Shard event-sourced stores **strictly by `aggregateId`** so per-aggregate causal ordering and optimistic-version appends remain single-shard atomic without distributed transactions.
- **Three-layer distributed storage split:** Separate (1) stateless HTTP/auth front-end tier, (2) partition/routing layer owning key-range assignment and transaction ordering, and (3) append-only stream/replication storage layer so compute, routing, and disk I/O scale independently.
- **Power of Two Random Choices:** When global load visibility is unavailable or stale, sample **two** random healthy backends and route to the lesser-loaded node — reduces max queue imbalance from `O(log N / log log N)` to `O(log log N)` with zero cross-LB coordination.
- **CDN edge PoPs vs. regional cache shields:** Increasing edge PoP count reduces RTT but fragments per-PoP cache hit ratio; insert an intermediate **regional shield cache tier** between edge PoPs and origin so long-tail cache misses coalesce before hitting origin.
- **Bulkheads (`1/P`) & rate-limit state tradeoffs:** Cap per-tenant/per-partition concurrency at `1/P` of shared pools to contain noisy neighbors (pair with shuffle sharding `C(N, k)` and cells). For distributed rate limiting, prefer **atomic Valkey GCRA Lua (`O(1)` single `TAT` timestamp per key)** over distributed sliding-window logs (which multiply key/memory overhead) or approximate sliding counters.

## 3. Scalable Cluster Membership & Adaptive Failure Detection

- **Avoid `O(N)` full-mesh heartbeats:** Large clusters running all-to-all heartbeats saturate network/CPU under churn. Use:
  - **Gossip + SWIM:** Constant per-node probe rate with **outsourced indirect pings** (`k` peers probe a suspect before marking it dead, preventing asymmetric network blips from triggering false evictions).
  - **HyParView:** Maintains a small **active view** (TCP links for fast broadcast) paired with a larger periodically shuffled **passive view** for rapid healing under high node churn.
  - **Plumtree (Epidemic Broadcast Trees):** Combines an **eager push spanning tree** (low latency) with **lazy gossip `IHAVE` repairs** (resilience to tree breaks without full-mesh flooding).
- **Gossip heartbeat tables & deadline pings:** Piggyback monotonic heartbeat counters or lease deadlines on existing cluster RPCs/gossip frames; pair with explicit deadline pings on critical links.
- **Adaptive `φ`-accrual failure detectors:** Instead of brittle fixed timeout cutoffs, continuously sample heartbeat inter-arrival distributions (normal or **exponential** models for heavy-tailed network jitter) and compute suspicion level `φ = -log10(1 - F(t_now - t_last))`. Trigger early local throttling/rerouting at moderate `φ` and permanent eviction only at high `φ`.
- **FUSE quiescence propagation:** Before hard-evicting or fencing a suspect node, propagate a **quiescence/drain barrier** across active clients/coordinators so in-flight operations settle or abort cleanly without split-brain overlap.
- **Catch-up storm throttling & coordinator anti-hotspotting:** Cap replay/compaction/backfill bandwidth on recovering replicas so catch-up streams do not starve live foreground queries; keep coordinators capacity-aware so skewed/slow shards receive proportionally fewer speculative/secondary requests.

## 4. Service Boundaries, Event Resilience & Cache Ownership

- **Deep Services over shallow microservices:** Align service boundaries to **subdomain boundaries** with narrow, high-leverage APIs that hide internal complexity. Shallow micro-services with passthrough wrappers create RPC fan-out chains, chatty latency, and ad-hoc internal-only integration endpoints.
- **Local generic libraries vs. centralized utility services:** Keep generic cross-cutting utilities (logging formatters, validation helpers, metrics SDKs) as versioned **compile-time libraries** per service (`Separate Ways`). Wrapping trivial utilities into centralized runtime network services introduces network hops, coupled scaling, and shared SPOFs.
- **Physical bounded-context autonomy:** Give each bounded context its own independent build, release cadence, runtime stack, and private storage — never share database tables across services.
- **Idempotency & optimistic concurrency invariant:** Because network timeouts cause implicit caller/infrastructure retries on ambiguous outcomes, **every mutating RPC/HTTP endpoint must enforce an `Idempotency-Key` or optimistic concurrency guard (`version` / `ETag` / CAS)**.
- **Paranoid distributed event resilience:**
  - Pair **Transactional Outbox** with **Saga / Process Manager compensations** for multi-step workflows.
  - Replace arbitrary `sleep` delays (e.g., `sleep 5m` polling waits) with **causal Event Notifications** or scheduled deadline events.
  - **ECST & owner-outage read caches:** Replicate minimal **Event-Carried State Transfer (ECST)** projections or read-only column-subset caches inside consumer services, trading bounded staleness for 100% availability during upstream owner outages.
- **Orchestrator SPOF & backpressure:** A centralized per-workflow orchestrator / Process Manager becomes a throughput ceiling and SPOF — partition orchestrator state across active-active shards (e.g., by `workflowId` / `aggregateId`) with durable outbox/leases and strict inbound backpressure.

## 5. Asynchronous Messaging & Broker Topologies (EIP Resilience)

- **IaC-only broker topology & hierarchical brokers:** Disable implicit topic/queue auto-creation in production brokers — provision all queues, topics, partitions, and ACLs declaratively via IaC. Avoid monolithic single **"Über-Broker"** hubs by sharding/federating into **partitioned or hierarchical brokers** aligned to traffic domains.
- **Stateless horizontal scaling vs. stateful bottlenecks:** Scale stateless message processing horizontally with **Competing Consumers** over partitioned queues/topics; isolate or shard stateful **Process Managers** so shared-DB state writes do not serialize the pipeline.
- **Consumer concurrency & backpressure models:**
  - **`Polling Consumer`:** Pull-based natural backpressure (consumer fetches only when worker slots are free).
  - **`Event-Driven Consumer`:** Push-based; requires explicit bounded in-flight semaphore / prefetch window (`max.poll.records`, consumer pause/resume) to prevent OOM.
  - **`Competing Consumers` vs. `Message Dispatcher`:** Pair competing consumer processes across nodes with an internal **Reactor/Dispatcher thread pool** that demultiplexes ordered partitions without blocking I/O loops.
- **Bottleneck shifting & predictive `Recipient List` exclusion:** When downstream dependencies slow down (e.g., primary external bureau degrades -> fallback shifts load to secondary), circuit breakers/health signals must dynamically prune degraded targets from dynamic **`Recipient List`** routers *before* queueing starves healthy paths.
- **Parallel `Scatter-Gather` vs. sequential sync fan-out:** Replace sequential synchronous `A -> B -> C -> D` RPC loops (which sum latencies and pin caller threads) with **asynchronous parallel `Scatter-Gather`** bounded by a shared deadline budget and partial-harvest rules.
- **Buffer bounds, missing-message detection & slow-consumer survival:**
  - **`Guaranteed Delivery` disk bounds:** Persistent sender buffers survive outages until disk fills — enforce strict **message TTL, max buffer bytes, and retry caps** so multi-hour receiver outages shed/archive rather than crashing the sender disk.
  - **`Resequencer` OOM defense:** Unbounded out-of-order resequencing buffers OOM when packet `N` drops. Enforce **TCP-style sliding-window bounds + active ACK/NACK** and evict/DLQ stalled sequence gaps past timeout.
  - **Missing Message Detector (`Time Out with Override`):** For non-transactional legacy emitters, pair an **`Aggregator`** with a dual-path completion timeout override that emits partial aggregates + missing-item alerts instead of wedging forever.
  - **`Context-Based Router` failover & stranded-queue replay:** On primary processor failover, drain/replay unacked messages stranded on dead-route queues before closing migration.
  - **Slow-consumer conflation:** Combine a stateful **`Aggregator`** (conflating redundant updates by key — e.g., latest quote/position) with a **`Polling Consumer`** so slow downstream consumers never overflow queues/DLQs into OOM crashes.
