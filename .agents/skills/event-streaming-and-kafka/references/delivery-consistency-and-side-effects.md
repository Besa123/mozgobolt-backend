# Delivery Semantics, Effectively-Once Processing & Side Effects

## 1. Accuracy vs. Completeness & Why Lambda Architecture Fails
- **Accuracy != Completeness:**
  - *Effectively-once (accuracy)* guarantees every in-scope record affects pipeline outputs exactly once — never silently dropped or double-counted due to retries, worker crashes, or network partitions.
  - *Completeness* is a temporal policy (dropping records past `allowedLateness` or a batch cutoff). Explicitly dropping late data is a completeness choice, NOT an accuracy bug.
- **No Engine Guarantees Exactly-Once Execution of User Code:** Any at-least-once or effectively-once engine may re-execute or speculatively run a user transform multiple times for the same record; it guarantees only that **at most one invocation's output wins and commits** downstream. External side effects are NEVER automatically exactly-once.
- **Retire Dual-Codebase Lambda Architecture:** Pairing a weakly consistent streaming job with a nightly batch correction job fails on 5 axes:
  1. *Inaccuracy spikes:* Best-effort pipelines lose/duplicate 10%+ during real outages (not the 0.1% observed in calm tests).
  2. *Semantic divergence:* Keeping batch and streaming codebases semantically identical degrades rapidly over time.
  3. *Dual operational cost:* Maintaining two distributed systems + merge/serving layers doubles complexity.
  4. *Eroded trust:* Users see live numbers jump unpredictably at midnight and stop trusting the live view.
  5. *High latency for truth:* Impossible to deliver low-latency *correct* results.
  - **Sound Alternative (Kappa Architecture + Isolated Replay & Reconciliation):** Run a single strongly consistent event-time pipeline backed by a **durable, replayable partitioned log** (e.g., Kafka / PostgreSQL transactional outbox / Valkey Streams with bounded replay).
    - **Isolated Historical Recalculation:** When fixing bugs or backfilling historical aggregates from raw durable storage, run replay on a **dedicated recalculation cluster** using the same Kappa code so backfill I/O & CPU never starve the live real-time stream.
    - **Periodic Batch Reconciliation for Billing/Financial Closure:** Because streaming watermarks intentionally trade ultra-late straggler completeness for bounded latency, pair financial/billing pipelines with periodic (hourly/daily) batch reconciliation over immutable raw event-time logs to detect and adjust late-arriving drift.

## 2. End-to-End Effectively-Once Triad (Sources, Shuffle, Sinks)

### Pillar A — Sources (Deterministic vs. Nondeterministic)
- **Deterministic replayable sources** (immutable files with byte offsets; partitioned logs like Kafka with stable `(topic, partition, offset)`): the engine rewinds to the last checkpointed offset and derives identical deterministic record IDs on retry automatically.
- **Nondeterministic sources** (unordered pull brokers like Cloud Pub/Sub or HTTP ingest gateways where redeliveries hit different workers in arbitrary orders):
  1. Source MUST supply a stable record ID per message for downstream deduplication.
  2. **Critical Producer-Retry Trap:** Broker-assigned message IDs are unique *per publish call*. If a mobile app or upstream producer retries after an ambiguous HTTP/RPC timeout, the broker assigns **two different message IDs** to the duplicate publishes!
  3. **Fix:** Require **publisher-supplied deterministic/idempotent record IDs** (`event_id` / `Idempotency-Key` generated once before first send and reused identically across all retries, or derived from deterministic business keys such as `(entity_id, transition_step)`) in payload/attributes, hashed to route duplicates to the same dedup shard/key.

### Pillar B — Shuffle / Inter-Stage Delivery
- **Upstream Backup:** Senders persist outgoing messages and retry RPCs across sender restarts until receiving explicit positive ACK -> guarantees **at-least-once** delivery.
- **Ambiguous Failure Law:** In distributed RPC/HTTP calls, **only explicit success is trustworthy**. Timeouts (`DeadlineExceeded`), dropped connections, and `502`/`504` responses are ambiguous (the receiver may have already committed).
- **Receiver Deduplication Catalog:** Receivers persist seen record IDs per key in consistent storage and drop duplicates.
- **Eliminating Nondeterminism Before Shuffle:** User code is routinely nondeterministic without authors noticing — external DB/cache enrichment lookups, `Instant.now()`, `UUID.randomUUID()`, random numbers, OR **late-arriving records changing a window's input set between crash and restart!**
  - **Fix:** Checkpoint each transform's output + stable ID to durable storage *before* forwarding downstream so retries replay the exact checkpointed bytes without re-executing nondeterministic code.
- **High-Throughput Dedup Optimization & Garbage Collection:**
  1. **Operator Fusion** (consumer-producer & sibling fusion): run adjacent stages in-process to eliminate intermediate shuffles, serialization, and dedup checkpoints.
  2. **Combiner Lifting:** Pre-aggregate associative+commutative operations locally before shuffling.
  3. **Time-Bucketed Bloom Filters:** Attach a strictly monotonic sender system timestamp (persisted across worker restarts) to each message and maintain one Bloom filter per time bucket (e.g., **10-minute buckets**).
     - `bloom.contains(id) == false` -> guaranteed non-duplicate (skip stable-storage lookup completely!).
     - `bloom.contains(id) == true` -> verify against persistent dedup catalog (handles false positives).
     - Bucketing prevents filter saturation, enables bucket-level GC, and bounds startup rebuild scans.
  4. **Processing-Time Watermark GC & "Network Remnants":** Advance the GC watermark strictly behind the oldest unacknowledged in-flight system timestamp (`processing-time watermark`). Garbage-collect catalog entries older than the GC watermark — any ancient packet arriving later with `system_ts < gcWatermark` (**network remnant**) is guaranteed to have already been ACKed and processed, so drop it immediately!

### Pillar C — Sinks (Determinism Boundary + Idempotent Write)
Idempotency on an external API is **NOT sufficient** by itself if the input payload or dedup key changes across retries!

- **Mandatory Two-Stage Sink & Validated Mutation Pattern:**
  1. **Stage 1 (Prepare — may be nondeterministic):** Compute payload, assign random/derived dedup IDs, or assemble window batch. **Checkpoint partial batch/pipeline state** regularly so worker preemption or restarts resume from saved progress rather than recomputing from scratch.
  2. **Determinism Boundary & Verification Gate (Checkpoint / Validate):** Commit Stage 1's proposed output stably (`Reshuffle` / `GroupByKey` / `@RequiresStableInput` in stream engines; staging table / **PostgreSQL transactional outbox row** with committed payload + `idempotency_key` in Ktor/JVM services) so only ONE winning output version crosses the boundary; for high-stakes dataset/table mutations, **stage proposed writes -> independently verify schema, row-count, and invariant checks -> promote/apply only validated writes**.
  3. **Stage 2 (External Side Effect — strictly idempotent):** Replay-safe write using the frozen payload + frozen deterministic/business key.
- **Concrete Sink Recipes:**
  - *Atomic File / Object Sink:* `WriteTempFile` (nondeterministic; retries may write extra orphan temp files) -> `GroupByKey` / DB commit (selects single winning manifest) -> `Finalize` (idempotent atomic `rename(tmp, final)` or immutable content-addressed key promotion, tolerating already-renamed source).
  - *Deduping Warehouse / External API Sink:* Generate `UUID` once -> persist across determinism boundary -> call external API with that frozen `insertId` / `Idempotency-Key` (remembering global cloud warehouses with best-effort streaming dedup still require periodic dedup or `MERGE` reconciliation if strict zero-duplication is required).
  - *Ktor + PostgreSQL Service Anchor:* NEVER generate `UUID.randomUUID()` inside a retry loop calling an external webhook/push/payment API; write the outbox row `(idempotency_key, payload)` in the same `tx.transactional { }` as the domain mutation, then let the outbox worker send the frozen row with that exact `idempotency_key`.

## 3. Consistency Engine Architectures (Trade-Offs)
| Architecture | Mechanism | Strengths | Hidden Assumptions & Failure Modes |
|---|---|---|---|
| **Per-Key Checkpointing + Dedup Shuffle** (Dataflow / MillWheel) | Checkpoint per-key state + outputs in consistent KV store; upstream backup + Bloom-filtered dedup RPCs | Dynamic autoscaling & liquid sharding; low per-key latency even on deep graphs | Complex transport/dedup layer; relies on fast consistent KV store |
| **Microbatch Lineage Replay** (Spark Streaming) | Repeated batch jobs over RDDs; recomputes failed partitions from deterministic lineage | Simple batch-shuffle reuse; high throughput | Global batch barrier latency per stage; requires replayable sources + deterministic ops (or explicit checkpoints) |
| **Chandy-Lamport Distributed Snapshots** (Apache Flink) | Periodic numbered snapshot barriers flow in-band over ordered TCP channels; operators snapshot local state asynchronously; sinks commit externally on `notifySnapshotComplete` | High throughput + low internal-stage latency (sink wait applies only to non-idempotent sinks); **savepoints** enable time-travel pipeline upgrades | Assumes replayable sources, static task assignment per epoch, and **`MTTF >> T_snapshot`** (if cluster failure rate approaches snapshot time, repeated rollbacks livelock progress). Under backpressure, enable **Unaligned Checkpoints** so barriers aren't stalled behind full buffers |
| **Transactional Outbox + Idempotent Consumer** (Ktor + Postgres + Valkey/Kafka) | Domain write + outbox event in one ACID DB txn; relay publishes at-least-once; consumers dedup via `UNIQUE (event_id)` | Zero distributed 2PC; clean multi-instance Ktor scaling; survives broker outages | At-least-once relay -> consumers MUST be idempotent; requires outbox partition/TTL pruning |

- **Replayable Transport Requirement:** Replay-based exactly-once engines (Flink, Spark, Kafka Streams) **collapse silently** into at-most/at-least-once if wired to a non-replayable ephemeral queue (raw TCP, fire-and-forget Pub/Sub, PostgreSQL `LISTEN`/`NOTIFY`). Always verify source rewind/replay capability before claiming end-to-end effectively-once.
- **Runner Portability Warning:** Identical logical pipeline APIs (e.g., Apache Beam) do NOT yield identical runtime semantics across runners — explicitly verify runner support for `@RequiresStableInput`, retractions, dynamic rebalancing, and checkpointing before deploying.

## 4. Broker Transactions & Exactly-Once Boundaries (Kafka EOS v2)
Brokered messaging has **two distinct duplication surfaces**:
1. **Producer -> Broker retry** after ambiguous ACK -> solved by **Idempotent Producer** (`enable.idempotence = true`): broker tracks `(ProducerId, SequenceNumber)` per partition and discards retried duplicates while preserving strict in-order delivery up to **`max.in.flight.requests.per.connection <= 5`** (never set `> 1` with retries when idempotence is off).
2. **Consume -> Process -> Produce crash** between emitting outputs and committing consumer offsets -> solved by **Kafka Transactions** (`beginTransaction` -> produce outputs + state-store changelog writes -> `sendOffsetsToTransaction(offsets, consumer.groupMetadata())` [KIP-447 / EOS v2] -> `commitTransaction`).

### How Broker Transactions Work & Mandatory Configuration
- **Marker-Based 2PC:** A sharded **Transaction Coordinator** (backed by `__transaction_state`) writes `COMMIT` (`1`) or `ABORT` (`0`) control markers across all touched partitions atomically (and bumps producer epochs on `initTransactions()` via stable `transactional.id` to fence zombies). Catch `ProducerFencedException | InvalidProducerEpochException` -> shut down cleanly; catch retriable `KafkaException` -> `abortTransaction()` and rewind consumer to last committed offset.
- **Mandatory Consumer Isolation & LSO Blocking:** Downstream consumers MUST explicitly configure **`isolation.level = read_committed`** — the default `read_uncommitted` exposes uncommitted and aborted messages! Brokers withhold all records past the **Last Stable Offset (LSO)** (offset of the earliest still-open transaction) until commit/abort/`transaction.timeout.ms` (producer default **60s**, capped by broker `transaction.max.timeout.ms` **15 min**). Keeping transactions open for long durations stalls *all* `read_committed` consumers on that partition!
- **Singleton Reuse Guard:** Never instantiate ephemeral idempotent/transactional producers per request — brokers retain producer state + last 5 batches in RAM for `transactional.id.expiration.ms` (7 days default -> broker OOM/GC storm).
- **Atomic Local State + Outbound Events:** Because stream-processor state stores (e.g., RocksDB) back up mutations to changelog topics, broker transactions commit local state changes, emitted output events, and input offsets **atomically without distributed XA 2PC**.
- **Amortized Overhead:** Commit per batch rather than per message (e.g., ~100 ms commit intervals for 1 KB records add only ~3% overhead vs. at-least-once delivery).

### Hard Limits of Broker Transactions (Non-Negotiable)
1. **Strictly Broker-Internal (`Kafka-in -> Kafka-out` ONLY):** External HTTP calls, external DB writes, emails, push notifications, or `.peek()` side effects are **NOT** protected by broker transactions and WILL duplicate on task crash/rebalance. Always cross a determinism boundary (output topic or DB outbox row) into an idempotent external sink (or store consumer offsets inside the external DB transaction), and enforce **consumer-side message-ID / business-key idempotency even when broker EOS is enabled** as defense-in-depth!
2. **No Request-Reply Inside Open Transactions (Deadlock):** Producing a record inside an open transaction and awaiting a reply from a downstream `read_committed` service **deadlocks** until `transaction.timeout.ms` aborts the transaction.
3. **No Retroactive Multi-Service Rollback or Cross-Cluster Atomicity:** Downstream failures cannot roll back committed upstream events (use **Sagas**), and cross-cluster mirroring (MirrorMaker 2) drops transactional atomicity across topics.
4. **No Synchronized Cross-Topic Read Timing:** `read_committed` exposes NO transaction boundaries; independent consumers may lag or subscribe to a subset of topics.

## 5. Failure Traces
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Enable Kafka Transactions on producers/streams, leave consumers on default **`isolation.level`** | Default `read_uncommitted` reads uncommitted & aborted transaction records -> downstream services process rolled-back payments/orders and emit duplicates. | Set **`isolation.level = read_committed`** on every consumer reading transactional topics and assign stable `transactional.id` fencing. |
| Invoke external side effect (email/HTTP/DB) inside **`KStream.peek()`** assuming EOS covers it | Task sends email, crashes before committing offsets -> surviving instance replays record -> duplicate emails/charges because broker transactions cover broker topics/changelogs only. | Emit to an output topic (determinism boundary) and execute external I/O in an idempotent sink/outbox worker with a frozen `idempotency_key`. |
| Set **`max.in.flight.requests.per.connection > 1`** with retries and **`enable.idempotence = false`** | Batch 1 fails transiently, Batch 2 succeeds, Batch 1 retries and commits *after* Batch 2 -> silent per-key reordering corrupts latest-state tables. | Enable **`enable.idempotence = true`** (safe up to `max.in.flight <= 5` in strict order) with `acks = all` and `min.insync.replicas = 2`. |
| Generate `UUID.randomUUID()` inside a sink retry / `DoFn` for external dedup | Worker writes record with `uuid1`, crashes before committing checkpoint -> retry generates `uuid2` and writes again -> external "idempotent" store now holds 2 duplicates. | Place a **determinism boundary** (`Reshuffle` / `@RequiresStableInput` / committed DB outbox row) between UUID generation and the external write. |
| Assume idempotent external write protects a **windowed aggregation** on crash | Window fires `{e0, e1, e2}`, calls external sink, crashes before commit -> on restart, `e3` arrives before commit so window re-fires `{e0, e1, e2, e3}` -> external sink sees two different logical sets! | Commit window output across a **determinism boundary** before invoking the external sink, or write to an overwrite-by-`(key, window)` store. |
| Deduplicate mobile/producer retries using **broker-assigned message IDs** | Client times out (`DeadlineExceeded`) on publish that actually succeeded -> client retries -> broker assigns `msg-A` and `msg-B` -> broker-ID dedup lets both through, double-billing/double-counting. | Require **publisher-supplied stable record IDs** (`event_id` / `Idempotency-Key`) preserved across all retries, plus receiver dedup catalog. |
| Use a single **unbucketed Bloom filter** for dedup catalog acceleration | Over hours/days the filter saturates -> false-positive rate approaches 100% -> every record hits stable storage (latency cliff) and worker restart must scan unbounded history. | Use **time-bucketed Bloom filters** (e.g., 10-min buckets via strictly monotonic sender system timestamps) rotated and GC'd by the processing-time watermark. |
| Wire a replay-based exactly-once engine to an **ephemeral non-replayable source** | Worker crashes between snapshot and source ACK -> engine rewinds to last snapshot, but source cannot replay already-popped messages -> silent permanent data loss. | Use a **durable, replayable partitioned log** (Kafka / DB outbox / durable stream) or explicit source-side checkpointed upstream backup + publisher dedup IDs. |
| Overlook **Flink checkpoint duration** as cluster & state scale up | Huge cluster increases failure frequency while state bloat slows snapshots until `T_snapshot >= MTTF` -> pipeline rolls back endlessly and makes zero forward progress. | Keep `T_snapshot << MTTF` via incremental RocksDB checkpoints, unaligned checkpoints under backpressure, and bounded state TTLs. |
