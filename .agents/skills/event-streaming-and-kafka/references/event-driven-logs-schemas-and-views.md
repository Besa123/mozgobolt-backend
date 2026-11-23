# Event-Driven Logs, CQRS, Event-Sourced Views & Schema Evolution

## 1. Partitioned Replayable Log Mechanics & Broker Baseline
- **Why Replayable Logs Beat Ephemeral Queues and Shared Databases:**
  - Ephemeral brokers (JMS/AMQP) maintain B-tree/hash indexes per message and degrade under large consumer backlogs while offering zero historical replay for new consumers. Shared integration databases couple schemas, locks, and load across teams.
  - A **partitioned, append-only replayable log** (e.g., Kafka) delivers `O(1)` sequential disk append/scan, Linux `sendfile` **zero-copy** (OS page cache -> NIC buffer, bypassing JVM heap/GC), backlog immunity, and durable replayable storage for bootstrapping derived views.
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

- **Two Roles of Events:**
  1. **Notification (Receiver-Driven Routing):** Flips routing ownership from publisher to subscriber so new downstream consumers plug into streams without modifying upstream producers.
  2. **Event-Carried State Transfer (ECST / Replication):** Replicates reference datasets locally into consuming services for runtime autonomy, low latency, cross-service joins, and offline mobile/edge operation — trading singleton immediacy for isolation.
- **Data Dichotomy & Coupling Laws:**
  - Services encapsulate data to stay decoupled; databases expose data for query utility. Without event replication, REST data services degrade into **God Services** (homegrown shared DBs) or **REST-to-ETL polling** that spawns silently diverging mutable copies (**Data Divergence**).
  - Resolve by treating shared facts as immutable **"data on the outside"** in a replayable log ("unbundling" the commit log from private query views) and materializing lean private copies (**"data on the inside"**).
  - **Functional couplings are optional; core data couplings are essential.** Confine synchronous commands and shared domain models inside a **Bounded Context**; collaborate via events across bounded contexts. Wrap asynchronous event pipelines in a **Functional Core, Imperative Shell** at HTTP/RPC edges.
- **Choreography vs. Orchestration:**
  - *Event Collaboration (Choreography):* Services own disjoint state transitions and emit domain events forming an auditable narrative — highly pluggable across independent teams.
  - *Process Manager (Orchestration):* Central controller directs steps — easier to read in one place, tighter coupling to controller.

## 3. Consistency, Single Writer Principle & OCC
- **Decomposing Eventual Consistency:**
  1. **Timeliness (Lag):** Independent consumers advance at different offsets -> breaks cross-service causality (e.g., confirmation email link hits a lagging read view). Bridge only where required by emitting a `ViewUpdated` trigger event or using a bounded versioned blocking read.
  2. **Collisions (Concurrent Mutation):** Concurrent writers mutating the same entity lose updates unless serialized or constrained to CRDT operations.
- **Single Writer Principle:** Assign exactly **one** owning service/team write authority per entity topic -> centralizes domain invariants, OCC checks, versioning, and breaking schema migrations without distributed locks; scale writers linearly via key partitioning.
  - *Command + Entity Topic Split:* Allow any service to publish requests to `EntityCommandTopic`, while ACLs restrict `EntityTopic` writes exclusively to the single owning service.
  - *Single Writer Per Transition:* When one topic carries a shared workflow, assign strictly disjoint state transitions to each writing service.
- **Entity Identity & Optimistic Concurrency Control (OCC):** Attach real-world entity identity (`orderId`, `vehicleId`) and a monotonic **`version`** to every logically mutable entity; writers compare expected `version` before committing updates (works identically across sync HTTP and async event streams).

## 4. Event Sourcing, Command Sourcing, CQRS & Lean Event-Sourced Views
- **Command Sourcing:** Journal raw inbound commands to the log *before* domain processing -> enables deterministic rewind-and-replay recovery from logic/timezone bugs on the primary production code path (avoiding error-prone manual DB repair scripts).
- **Event Sourcing:** Make the immutable state-change event stream the **single source of truth** -> guarantees the state stored internally and the events published externally never diverge and eliminates dual-write atomicity failures.
- **Whole Fact vs. Delta Rule:** **Record exactly what you receive, immutably.** Do not perform inline DB lookups on the write path to inflate a partial delta (e.g., single-line cancel) into a full aggregate (erodes CQRS write throughput and alters input fidelity), and do not artificially shred whole received aggregates into sub-events; recombine on read.
- **CQRS, Polyglot Views & Lean Data:**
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

## 5. Schema Evolution, Poison Pills & GDPR Physical Erasure
- **Evolvable Schema Contracts:**
  - Use **Avro, Protobuf, or JSON Schema** backed by a **Schema Registry** — **NEVER** Java Serialization or non-evolvable binary formats across independently deployed services.
  - Serializers cache schema IDs locally and prepend a compact wire header (e.g., 5-byte `0x00 + 4-byte schemaId`); compatibility is enforced at schema registration time (plus optional broker-side ID validation), not by proxying every message payload through the registry.
  - Enforce **`FULL` compatibility** (both backward and forward, required for rolling upgrades + log replay): permit only adding optional fields with defaults or deleting optional fields that already have defaults; never mutate types, rename without aliases, or add required fields without defaults. In Avro nullable unions (`["null", "string"]`), always use JSON **`"default": null`** (never the string `"null"`, which breaks Avro's first-branch default rule). Review schema changes via **Git pull requests** (versioned as code), avoiding unstructured emails or central ESB gatekeeper teams.
- **Dual Schema Upgrade Window (Breaking Changes):** Run `topic-v1` and `topic-v2` concurrently until all consumers migrate, then archive/retire `v1`:
  1. *Atomic dual-publish* (`v1` + `v2` in one broker transaction) -> zero historical backfill.
  2. *Publish `v2` + stream down-converter (`v2 -> v1`)* -> zero historical backfill.
  3. *Publish `v1` + stream up-converter (`v1 -> v2` from offset 0)* -> **backfills full history** (ideal for Event Sourcing); flip writer to `v2` once all consumers migrate.
  4. *Internal DB migration + full republish to `v2` + dual-write* -> **backfills full history**.
- **Poison-Pill / Unreadable Message Isolation (DLQ):** Route semantically invalid payloads or CRC-corrupted records to a dedicated **Dead Letter Queue (DLQ)** topic with failure metadata so one unreadable message cannot block an entire partition indefinitely, then alert and reprocess asynchronously.
- **GDPR / Physical Data Erasure on Long-Lived Logs:**
  - Logical delete markers preserve history for Event Sourcing, NOT legal physical erasure.
  - **Compacted Topic Tombstones (`key -> null`):** Must handle THREE production traps:
    1. Compaction **never compacts the active head segment** until it rolls -> set bounded `segment.ms` (with `segment.jitter.ms`) / `max.compaction.lag.ms` on low-volume PII topics, and use `AdminClient.deleteRecords(beforeOffset)` for immediate visibility cutoffs past the low-water mark so erasure finishes within legal SLA.
    2. Tombstones remain for **`delete.retention.ms`** (default 24h) so lagging consumers/KTables observe the delete before tombstone removal; propagate deletes to all downstream views/sinks.
    3. If the ordering key != subject key (e.g., ordered by `ProductId`, must erase by `CustomerId`), either maintain a `CustomerId -> EntityKey` index OR use a **composite key `[OrderingKey][SubjectId]` + custom producer partitioner hashing ONLY `OrderingKey`** so ordering stays intact while tombstones erase per subject.
  - **Crypto-Shredding:** For immutable time-retained audit topics, cold archives, and backups where physical rewriting is infeasible, encrypt per-subject PII fields with a per-subject DEK in KMS/key store and destroy the subject's DEK on erasure.

## 6. Failure Traces
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Poll a relational DB via `SELECT WHERE updated_at > ?` instead of **WAL/binlog CDC** | Two updates hit one row within one poll window (or a row is hard-deleted) -> intermediate transitions and deletes vanish silently; polling scans thrash OLTP indexes. | Use **WAL/binlog CDC** or a **transactional outbox** table capturing every committed transition and delete in order. |
| Write a **`null` tombstone** to a low-traffic compacted topic and mark GDPR erasure done | Active head segment never rolls -> plaintext PII remains on broker disk for weeks; time-retained audit logs and snapshots still retain raw PII. | Bound `segment.ms`/`max.compaction.lag.ms`, propagate tombstones to all views (composite `[OrderingKey][SubjectId]` + custom partitioner when needed), and use **crypto-shredding** for immutable logs/backups. |
| Collapse async CQRS with a **blocking HTTP `GET`** using thread sleep / unbounded waiters | Consumer lag spikes to 30s -> thousands of requests block threads waiting -> Ktor/Netty pool exhausts and cascades into a full API outage. | Use **non-blocking async suspension** on explicit `(entityId, minVersion/minOffset)` with a strict timeout (`504`/`202`) and capped max pending waiters. |
| Expose a shared REST data service directly to 20 teams (**God Service / REST-to-ETL**) | API bloats until deployments freeze, or consumers cron-scrape into private mutable DBs -> silent **Data Divergence** across teams and cascading 3 a.m. outages. | Publish immutable domain facts to a replayable log with Schema Registry governance; let each consumer materialize private, lean, rebuildable event-sourced views. |
| Halt a Kafka consumer loop on any **deserialization or semantic validation error** | One malformed/CRC-corrupt record at offset `K` causes infinite crash-retry loop -> freezes processing for every healthy entity sharing that partition. | Route unreadable/poison-pill records to a dedicated **DLQ topic** with error metadata + alert so healthy traffic continues uninterrupted. |
| Share internal **Java Serialization** classes or mutating JSON payloads without a registry | Upstream renames a field or changes a type -> downstream services fail to deserialize in production and historical event replay breaks permanently. | Use **Avro/Protobuf/JSON Schema** with Schema Registry (`FULL` compatibility), Git PR reviews, and **Dual Schema Upgrade Windows** for breaking changes. |
