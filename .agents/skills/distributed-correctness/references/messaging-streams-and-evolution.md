# Messaging, Streams, Dual Writes, Backpressure, and Schema Evolution

Grounded in Kleppmann (DDIA Ch. 4, 11, 12) and van Steen & Tanenbaum (Ch. 4, 5, 8).

Use this reference whenever designing or auditing dual writes, transactional outboxes, CDC, Redis Pub/Sub, RabbitMQ/AMQP queues, Kafka/Redis Streams, SSE/WebSocket live feeds, backpressure buffers, event-time processing, periodic reconcilers, or API/DB/message schema changes.

## Table of Contents

1. [The Dual-Write anti-pattern](#1-the-dual-write-anti-pattern)
2. [Transactional Outbox and Log-Based CDC](#2-transactional-outbox-and-log-based-cdc)
3. [Transient Pub/Sub vs. Ack-and-Delete Queues vs. Partitioned Logs](#3-transient-pubsub-vs-ack-and-delete-queues-vs-partitioned-logs)
4. [Backpressure, buffering, and terminal-state preservation](#4-backpressure-buffering-and-terminal-state-preservation)
5. [Event time, processing time, and stream joins](#5-event-time-processing-time-and-stream-joins)
6. [Timeliness vs. Integrity and "Trust, but Verify"](#6-timeliness-vs-integrity-and-trust-but-verify)
7. [Schema and identifier evolution across rolling upgrades](#7-schema-and-identifier-evolution-across-rolling-upgrades)

---

## 1. The Dual-Write anti-pattern

Writing to two independent systems (e.g., PostgreSQL + message broker, PostgreSQL + search index, PostgreSQL + Redis cache) without an atomic ordering mechanism is **broken in two independent ways** (DDIA Ch. 11):

1. **Reordering race condition:**
   ```text
   Client 1 writes X = A to DB, then sends X = A to Index/Cache.
   Client 2 writes X = B to DB, then sends X = B to Index/Cache.
   Network/scheduling order:
     DB sees:    A -> B  (final state: B)
     Index sees: B -> A  (final state: A)  <-- permanent silent divergence!
   ```
2. **Partial-failure divergence:**
   The DB commit succeeds, then the process crashes (or the broker times out) before publishing—the downstream system permanently misses the event. Publishing *before* the DB commit is equally broken: the DB may roll back, leaving a phantom event published for a change that never existed!

**Rule:** Establish **one authoritative system of record** per state change and derive all other views/notifications from its ordered commit stream.

---

## 2. Transactional Outbox and Log-Based CDC

Two production-grade solutions to eliminate dual writes:

### A. Transactional Outbox
1. Inside the **single ACID database transaction** that mutates domain tables, insert an outbox row `(id, aggregate_key, event_type, payload, created_at, lease_until, lease_token, attempt_count)`.
2. A background relay/worker claims pending rows (`FOR UPDATE SKIP LOCKED` or partitioned cursor), stamps a **lease expiry + fencing `lease_token`**, publishes to the external transport, and marks delivered **checking `WHERE id = $1 AND lease_token = $2`**.
3. Consumers MUST be **idempotent** (deduplicating by event ID or applying monotonic state), because at-least-once delivery will replay if the worker crashes after publishing and before marking delivered.
4. Bound retries (`MAX_ATTEMPTS`), move permanently failed items to a dead-letter/failed state with retention purging, and add an optional low-latency wakeup hint (e.g., DB `NOTIFY`—treated strictly as an optimization, never replacing the durable polling sweep!).

### B. Log-Based Change Data Capture (CDC)
- Tails the database's committed WAL/binlog in exact commit order so every downstream view receives updates in the identical sequence.
- **Bootstrapping a new consumer:** Take a **consistent snapshot** tied to a known log offset/LSN, load it, then stream changes starting at that exact offset.
- **Log compaction & tombstones (DDIA Ch. 11; van Steen Ch. 4.4):** Retaining only the latest value per key lets new views rebuild from offset 0. **Deletes MUST be written as tombstones (death certificates)**—simply removing a key from a stream/gossip system lets older replicas or replayed updates **resurrect deleted data**. Tombstones must survive long enough for all replicas/consumers to observe them before garbage collection.

---

## 3. Transient Pub/Sub vs. Ack-and-Delete Queues vs. Partitioned Logs

Choose the messaging primitive that matches your delivery and ordering invariants (DDIA Ch. 11; van Steen Ch. 4.3):

| Primitive | Durability | Ordering under concurrency | Slow/disconnected consumer behavior | Appropriate use |
|---|---|---|---|---|
| **Transient Pub/Sub** *(Redis Pub/Sub, raw SSE/WS, DB `NOTIFY`)* | **None.** Fire-and-forget. | Best-effort; concurrent async publishers can reorder! | **Permanently misses messages** while disconnected or overflowing. | Volatile live hints, low-latency fan-out **paired with** snapshot + cursor/reconciliation. **Never** as the sole source of truth! |
| **Ack-and-delete queue** *(AMQP/RabbitMQ, SQS standard)* | Durable until acknowledged. | **Redelivery breaks ordering!** If worker 2 fails on `m3` while worker 1 finishes `m4`, `m3` redelivers after `m4`. | Retries / dead-letters per message; fine for independent tasks. | Independent job/task queues where per-item order doesn't matter and processing is idempotent. |
| **Partitioned append-only log** *(Kafka, Redis Streams, DB event table with cursor)* | Durable for retention window; consumers track offsets. | **Strict total order within a partition** (route same entity key to same partition). | Slow consumer falls behind at its own offset without blocking producers or other consumers—until retention expires (must detect gap & resync from snapshot!). | Event streams, CDC, ordered sync cursors, replayable pipelines, multi-consumer fan-out. |

### Live push streams (SSE / WebSockets) correctness contract
Because push connections drop and reconnect constantly:
1. Assign every durable event a monotonically increasing cursor/ID (`Last-Event-ID`).
2. On connect/reconnect, establish the **snapshot + delta** boundary atomically (subscribe **before** taking the snapshot, then deduplicate/filter events already included in the snapshot—never take a snapshot first and subscribe second, or events in between are lost!).
3. If the client's cursor fell behind retention or a volatile Pub/Sub hop dropped events, detect the gap and trigger a **full snapshot resync**.
4. Enforce **structured cancellation** on every helper coroutine (heartbeats, reconnect-warning timers, session-revocation guards) so ending the main stream loop immediately closes the connection and releases all resources.

---

## 4. Backpressure, buffering, and terminal-state preservation

When producers outpace consumers, there are only **three** possibilities (DDIA Ch. 11):

1. **Drop messages** — safe *only* when dropping cannot break a safety invariant.
2. **Buffer in a queue** — must be **bounded** in memory/disk (unbounded queues convert slow consumers into OOM crashes).
3. **Apply backpressure (flow control)** — slow/block the producer or disconnect the slow consumer.

### Critical trap: FIFO `DROP_OLDEST` vs. per-key conflation

Never put a **stateful stream containing terminal/delete/offline events** behind a fixed-size FIFO `DROP_OLDEST` buffer (whether per-subscriber OR in an upstream cross-instance relay!):

```text
FIFO buffer (capacity 2, DROP_OLDEST):
  enqueue(Vehicle 7: Offline)     -> [V7:Offline]
  enqueue(Vehicle 8: Pos)         -> [V7:Offline, V8:Pos]
  enqueue(Vehicle 9: Pos)         -> DROPS V7:Offline!!  -> [V8:Pos, V9:Pos]
Result: Subscriber never sees V7:Offline -> permanent ghost pin!
```

**Sound alternatives:**
- **Per-key conflation:** Maintain a map `entityKey -> latestEvent` (bounded by active entity count). A newer position for Vehicle 7 overwrites Vehicle 7's older position, while Vehicle 7's `Offline` event **replaces** Vehicle 7's position and can **never** be evicted by activity from Vehicle 8 or 9!
- **Explicit overflow disconnect:** If an individual subscriber overflows its bounded buffer, **close its stream** so it reconnects and receives a fresh authoritative snapshot.
- **Preserve the invariant across composed hops:** If an upstream relay (e.g., Redis Pub/Sub subscriber) uses `DROP_OLDEST`, it breaks downstream conflation guarantees during bursts—either conflate/size-guard upstream, serialize per-entity relay publishing, or document and bound the anti-entropy reconciliation window explicitly.

---

## 5. Event time, processing time, and stream joins

- **Event time vs. Processing time (DDIA Ch. 11):** Aggregating by processing time creates artificial spikes whenever a worker restarts and replays a backlog. Use event time for domain analytics/windows, and handle **stragglers/late events** explicitly (drop + count metric, or emit retractions/updates).
- **Stream-table enrichment is time-dependent:** Joining an event stream against a mutable lookup table depends on which version of the table was current at event time. Replaying historical events against *today's* table produces different outputs unless you store versioned records (slowly changing dimensions) or embed the snapshot attributes needed at event time.

---

## 6. Timeliness vs. Integrity and "Trust, but Verify"

DDIA Ch. 12 reframes correctness around two distinct properties:

- **Integrity:** No lost data, no duplicate charges, no corrupted invariants, no silent divergence. **Non-negotiable.**
- **Timeliness:** How fast every view/cache/user observes the committed state. **Often relaxable.**

Many operations (notifications, search indexing, live caches, analytics, even some inventory/apology workflows) do not need synchronous global consensus—they need **durable intent + idempotent ordered derivation + explicit convergence**.

### Continuous auditing and anti-entropy reconciliation ("Trust, but verify")
Do not assume databases, brokers, relays, caches, or application code never drop, corrupt, or drift:
- Design every cache and derived view to be **reconcilable/rebuildable** from the authoritative store.
- Run periodic **anti-entropy reconcilers** for volatile in-memory hubs/caches (carefully fencing newer local updates against older snapshots using monotonic epochs/versions, **not** skewed wall clocks!).
- Verify end-to-end counts, balances, cursors, and invariants continuously and alert on drift.

---

## 7. Schema and identifier evolution across rolling upgrades

In any real deployment, old and new versions of code run **simultaneously** and persisted data outlives code (DDIA Ch. 4; van Steen Ch. 5.1):

- **Rolling upgrades require BOTH directions:**
  - **Backward compatibility:** new code reads data/messages written by old code.
  - **Forward compatibility:** old code reads data/messages written by new code.
- **Concrete schema evolution rules:**
  1. Add only **optional fields with safe defaults** (never add a mandatory field in one deploy).
  2. **Never reuse** a removed field name, Protobuf/Thrift tag number, or enum discriminant.
  3. Remove a field only in a **two-phase rollout**: first deploy code that stops reading/requiring it (and tolerates its absence), then in a later release stop writing / drop it.
  4. **Preserve unknown fields** when older code reads, modifies, and rewrites a record created by newer code—otherwise rolling upgrades silently strip newly added attributes!
  5. Remember **in-flight message queues and long-lived replays**: old message schemas survive in brokers, outboxes, DLQs, and logs long after all producers have been upgraded.
  6. **Immutable identifiers (van Steen Ch. 5.1):** A true identifier refers to at most one entity, each entity has at most one identifier, and an identifier is **never reassigned** to a different entity after deletion (prevents stale handles/keys/caches from silently addressing the wrong resource).
