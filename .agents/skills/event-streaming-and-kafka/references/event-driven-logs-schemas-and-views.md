# Event-Driven Logs, CQRS, Event-Sourced Views & Schema Evolution

## 1. Partitioned Replayable Log Mechanics & Broker Delivery Models
- **Broker Delivery & Durability Trade-Offs:**
  - **Point-to-Point Persistent Queues (Competing Consumers):** Broker deletes messages after consumer ACK within a bounded **visibility timeout** (un-ACKed messages reappear for retry). Good for single-team task dispatch with bounded retries + DLQs, but offers zero post-ACK replay for new consumers.
  - **Durable Pub/Sub Subscriptions:** Broker maintains per-subscriber queues/cursors for independent fan-out, but suffers B-tree/index bloat under multi-day consumer backlogs and lacks global cross-subscriber replay.
  - **Retained Partitioned Logs (Apache Kafka):** Append-only segmented logs track **consumer-group offsets** rather than deleting on read, delivering `O(1)` sequential disk append/scan, Linux `sendfile` **zero-copy** (OS page cache -> NIC, bypassing JVM heap/GC), backlog immunity, time/compaction retention, and deterministic historical replay (pair with idempotency, bounded retries, DLQs, and isolated replay pipelines).
  - **Anti-ESB Rule:** *Centralize an immutable stream of facts; decentralize behavior, transformations, and private query views.* Never use a broker for pure point-to-point request-response that needs neither broadcast nor replay (use HTTP/gRPC instead).
- **Durable, Ordered Production Broker Baseline:**
  - **Replication Durability:** Configure topic `replication.factor >= 3`, broker/topic `min.insync.replicas = 2`, **`unclean.leader.election.enable = false`**, and producer **`acks = all` (`-1`)**. Losing 1 broker preserves writes and reads; losing 2 brokers halts new writes rather than risking data loss while 1 ISR preserves already-committed records. Avoid per-message synchronous `fsync` (collapses concurrent throughput; if sync flush is mandatory, amortize with large producer batches).
  - **In-Order Retries:** Enable **`enable.idempotence = true`** (broker enforces per-partition `(PID, seq)` ordering up to **`max.in.flight.requests.per.connection <= 5`**). Never set `max.in.flight > 1` with retries enabled when idempotence is disabled, or retried batches silently reorder per-key updates.
  - **Ordering & HA Invariant:** Supply an immutable entity key so all events for one entity land in one partition. Global total order requires a single-partition topic (capped at 1 broker's throughput). Within a consumer group, **at most one consumer owns any partition at any instant** -> rolling restarts, scale-out, and crash failover preserve per-key ordering automatically.
  - **Capacity, Metadata & Multi-Tenant Isolation:**
    - Replication divides raw cluster NIC ingest by `RF` (`RF = 3` on `3 x 10 GbE` yields `~1 GB/s` effective ingest).
    - Run **KRaft** metadata quorum (ZooKeeper removed in Kafka 4.0) with mTLS/SASL between clients, brokers, and controllers.
    - Enforce identity-linked **producer/consumer/group bandwidth quotas** on shared clusters to prevent noisy-neighbor DoS, and enforce **topic ACLs** strictly segregating private internal state/repartition topics from public shared business topics.
- **Compacted Topics & Latest-Versioned Pattern:**
  - Time-retained topics (default `log.retention.hours = 168` / 7 days) preserve complete audit/event-sourcing history; **compacted topics** (`cleanup.policy = compact`, or **`compact,delete`** to cap unbounded keyspace growth) asynchronously retain only the latest value per key + delete tombstones (`null` value), bounding keyspace size and accelerating table hydration. Never produce null keys to compacted topics (fails compaction and can kill broker cleaner threads). Compaction is asynchronous — readers may transiently observe superseded records.
  - **Latest-Versioned Pattern:** Maintain an append-only history topic paired with a compacted latest-state topic via a stream job when consumers need both full audit history and fast startup hydration.
  - **Topic Naming Hygiene:** Never mix `.` and `_` in topic names (JMX normalizes `.` -> `_`, causing metric collisions), and never prefix user topics with `__` (reserved for internal broker topics).

## 2. Commands, Events, Queries & Collaboration Topology
| Interaction | Semantics | Response? | Preferred Scope |
|---|---|---|---|
| **Command** | Imperative request for a future state change | Optional | Synchronous / orchestrated workflows **inside** a bounded context |
| **Event** | Immutable past fact + notification | Never (fire-and-forget) | **Across** bounded contexts, teams, departments, or regions |
| **Query** | Side-effect-free lookup | Always | Lightweight cross-boundary or heavyweight intra-boundary reads |

- **Three Public Event Contracts (Keep Internal ES Events Private):**
  - **NEVER expose internal Event-Sourced (ES) domain events directly** as public integration contracts — doing so leaks internal aggregate boundaries and creates tight implementation/schema coupling across bounded contexts. Explicitly select one public pattern:
  1. **Event Notification (Thin / ID-Only):** Minimal signal ("X happened, id=123") decoupling routing from publisher; beware **callback storms** (`N` subscribers immediately issuing `N * M` synchronous HTTP/DB reads back to the producer on broadcast — front with caches/read replicas or switch to ECST).
  2. **Event-Carried State Transfer (ECST / Self-Contained):** Replicates full relevant entity state locally into consuming services for runtime autonomy, zero-callback read latency, cross-service joins, and offline edge operation — trading singleton immediacy for local storage and eventual consistency.
  3. **Public Domain Event:** Curated, stable business fact explicitly translated at the bounded-context boundary via an Anti-Corruption Layer / outbound translator.
- **Shared Pub/Sub Topic vs. Per-Consumer Queues/Topics:**
  - Use a shared pub/sub topic for uniform read-only broadcast; split into **per-consumer queues or filtered/projected topics** when consumers require independent schema contracts, **PII isolation** (never broadcast regulated PII to subscribers that do not need it), or independent queue-depth autoscaling.
- **Data Dichotomy & Coupling Laws:**
  - Services encapsulate data to stay decoupled; databases expose data for query utility. Without event replication, REST data services degrade into **God Services** (homegrown shared DBs) or **REST-to-ETL polling** that spawns silently diverging mutable copies (**Data Divergence**).
  - Resolve by treating shared facts as immutable **"data on the outside"** in a replayable log ("unbundling" the commit log from private query views) and materializing lean private copies (**"data on the inside"**).
  - **Functional couplings are optional; core data couplings are essential.** Confine synchronous commands and shared domain models inside a **Bounded Context**; collaborate via events across bounded contexts. Wrap asynchronous event pipelines in a **Functional Core, Imperative Shell** at HTTP/RPC edges.
- **Choreographed Pipes & Filters vs. Orchestrated Sagas:**
  - *Choreographed Pipes & Filters (`async + eventual + choreography`):* Use for simple, linear, high-throughput pipelines with disjoint team ownership and minimal error branching; always propagate W3C `traceparent` + `correlation_id` in event headers and materialize a **projected saga-state view** from the stream for operational visibility without centralizing control.
  - *Orchestrated Parallel Saga (`async + eventual + orchestration`):* Switch to an explicit orchestrator / Process Manager whenever workflows require multi-branch routing, parallel coordination, or deterministic compensating rollbacks.

## 3. Consistency, Single Writer Principle & OCC
- **Decomposing Eventual Consistency:**
  1. **Timeliness (Lag):** Independent consumers advance at different offsets -> breaks cross-service causality (e.g., confirmation email link hits a lagging read view). Bridge only where required by emitting a `ViewUpdated` trigger event or using a bounded versioned blocking read.
  2. **Collisions (Concurrent Mutation):** Concurrent writers mutating the same entity lose updates unless serialized or constrained to CRDT operations.
- **Single Writer Principle:** Assign exactly **one** owning service/team write authority per entity topic -> centralizes domain invariants, OCC checks, versioning, and breaking schema migrations without distributed locks; scale writers linearly via key partitioning.
  - *Command + Entity Topic Split:* Allow any service to publish requests to `EntityCommandTopic`, while ACLs restrict `EntityTopic` writes exclusively to the single owning service.
  - *Single Writer Per Transition:* When one topic carries a shared workflow, assign strictly disjoint state transitions to each writing service.
- **Entity Identity, OCC & Consumer Deduplication/Reordering:**
  - Attach real-world entity identity (`orderId`, `vehicleId`) and a monotonic **`version`** (or sequence number) to every logically mutable entity; writers compare expected `version` before committing updates across sync HTTP and async streams.
  - Under at-least-once outbox/broker delivery, consumers enforce idempotent deduplication (`processed_events` table keyed by `event_id` in the same DB transaction) AND guard `incoming.version > last_applied_version` (discarding stale arrivals or buffering bounded gaps via a **Resequencer** before state mutation).
  - Keep **stateless Message Proxies** (routing, filtering, header enrichment) strictly separate from **stateful stream aggregators/batchers**.

## 4. Event Sourcing, Command Sourcing, CQRS & Lean Event-Sourced Views
- **Command Sourcing:** Journal raw inbound commands to the log *before* domain processing -> enables deterministic rewind-and-replay recovery from logic/timezone bugs on the primary production code path (avoiding error-prone manual DB repair scripts).
- **Event Sourcing:** Make the immutable state-change event stream the **single source of truth** -> guarantees the state stored internally and the events published externally never diverge and eliminates dual-write atomicity failures.
- **Whole Fact vs. Delta Rule:** **Record exactly what you receive, immutably.** Do not perform inline DB lookups on the write path to inflate a partial delta (e.g., single-line cancel) into a full aggregate (erodes CQRS write throughput and alters input fidelity), and do not artificially shred whole received aggregates into sub-events; recombine on read.
- **CQRS, Catch-Up Baseline & Lean Event-Sourced Views:**
  - **Synchronous / Single-Stream Catch-Up Projections First:** Prefer synchronous same-transaction projections or deterministic sequential **catch-up projections** (replaying a single ordered log from checkpoint 0) as your baseline before adopting async multi-producer bus-driven projections, which introduce duplicate and out-of-order hazards.
  - Separate the append-only write log from asynchronously updated, read-optimized **event-sourced views** (in-process disk-backed state stores, RAM `MemoryImage` caches, or external polyglot DBs via Connect: KV, PostgreSQL, search engines).
  - **Lean Data Rule:** *"If messaging remembers, derived views don't have to."* Project **only the minimal fields** required by each view (shrinks RAM/disk footprint and lowers schema coupling) and treat views as disposable, deterministically rebuildable projections from offset 0.
- **Write-Through DB + Log-Based CDC (and Legacy Strangler Seam):**
  - When a service needs synchronous read-your-own-writes (RYW) on a relational DB or must unlock a legacy monolith incrementally, capture committed mutations via **WAL/binlog Change Data Capture (CDC)** (or a transactional outbox table) — **NEVER** SQL polling (`SELECT WHERE updated_at > ?`), which silently drops intermediate row transitions and hard `DELETE`s occurring within one poll interval.
  - Sanitize malformed legacy CDC schemas through Connect Single Message Transforms (SMTs) or a private post-processing stream before publishing to public topics.
- **View Rebuild Physics & Operational Readiness:**
  - Worst-case full rebuild time bounds storage choice: favor write-optimized stores (Redis/in-memory, RocksDB/LSM, Cassandra) when views must rebuild rapidly (`~1M rows/min` single-node Postgres vs. wire-speed RocksDB bulk loads).
  - For stateful stream processors, mitigate cold starts with **(1) Standby Replicas**, **(2) Local Disk Checkpoints**, and **(3) Compacted Input Topics**.
  - For large external views, regenerate **in parallel ahead of release** and cut over once caught up. Routinely rebuild UAT/staging views from replicated event logs (never copy ancient mutated DB files across environments) so rebuild automation stays verified.
- **Bounded Blocking Read for CQRS Read-Your-Own-Writes (RYW):**
  - When a client writes asynchronously and immediately issues HTTP `GET`, collapse async lag safely by: (1) returning the write's `minVersion` / `minOffset` token; (2) suspending the `GET` via **non-blocking async I/O** (e.g., Ktor `CompletableDeferred`, NEVER blocking Netty/JVM event-loop threads); (3) enforcing a **strict timeout** (`504`/`202` fallback); and (4) capping max concurrent pending waiters so consumer lag cannot OOM the API tier.

## 5. Schemas, Envelopes, DLQs & GDPR Erasure
For CloudEvents v1.0.2 / AsyncAPI 3.0 contracts, `1,048,588` B payload ceilings & Claim-Check, Schema Registry (`FULL` compat) multi-year evolution, Dual Schema Upgrade Windows, `Invalid Message Channel` vs. `DLQ`, and compacted-topic GDPR tombstones + crypto-shredding, open [schemas-contracts-dlqs-and-erasure.md](./schemas-contracts-dlqs-and-erasure.md).

## 6. Failure Traces
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Poll a relational DB via `SELECT WHERE updated_at > ?` instead of **WAL/binlog CDC** | Two updates hit one row within one poll window (or a row is hard-deleted) -> intermediate transitions and deletes vanish silently; polling scans thrash OLTP indexes. | Use **WAL/binlog CDC** or a **transactional outbox** table capturing every committed transition and delete in order. |
| Broadcast **ID-only Event Notifications** to 30 subscribers or leak **internal ES events** | Publish spikes trigger `30 x N` synchronous HTTP callback storms back to the origin DB; internal aggregate refactors break downstream consumers across teams. | Translate internal ES events into curated public contracts (**ECST** or thin notification behind read caches/replicas) and isolate PII onto per-consumer topics. |
| Collapse async CQRS with a **blocking HTTP `GET`** using thread sleep / unbounded waiters | Consumer lag spikes to 30s -> thousands of requests block threads waiting -> Ktor/Netty pool exhausts and cascades into a full API outage. | Use **non-blocking async suspension** on explicit `(entityId, minVersion/minOffset)` with a strict timeout (`504`/`202`) and capped max pending waiters. |
| Expose a shared REST data service directly to 20 teams (**God Service / REST-to-ETL**) | API bloats until deployments freeze, or consumers cron-scrape into private mutable DBs -> silent **Data Divergence** across teams and cascading 3 a.m. outages. | Publish immutable domain facts to a replayable log with Schema Registry governance; let each consumer materialize private, lean, rebuildable event-sourced views. |
| Apply async outbox/bus events without **`processed_events` + `version` guard** | Redelivery or parallel consumer race applies `v4` then stale `v3` -> silent regression overwrites newer entity state. | Deduplicate by `event_id` in `processed_events` inside the DB transaction and reject/resequence stale `version <= last_applied_version` updates. |
