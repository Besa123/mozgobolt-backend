---
name: distributed-correctness
description: >-
  Design, implement, and audit concurrent and distributed backend systems for safety and liveness
  under partial failure, concurrency, replication lag, and retries. Use for DB isolation, lost
  updates, write skew, phantoms, locks, leases, fencing tokens, monotonic vs. wall clocks,
  idempotency, transactional outboxes, pub/sub, SSE backpressure, multi-instance state, and
  rolling schema evolution. Not for single-threaded pure logic with no shared state or network.
---

# Distributed & Concurrent Correctness

First-principles engineering guidance for building and auditing backend systems that remain correct under concurrent execution, process pauses, clock drift, network partitions, duplicate deliveries, and partial failures.

Assume the agent already knows basic programming syntax and standard textbook vocabulary. Do **not** lecture the user with textbook summaries or recite checklists mechanically. Instead, **derive invariants, expose concrete failure/interleaving traces, and produce designs or fixes whose safety holds unconditionally**.

## Start with the actual task

### Mode A: Designing or implementing a feature

1. **State the invariants before writing code.** Separate **Safety** (what must never happen, even under crashes, retries, or partitions) from **Liveness** (what must eventually happen once the system recovers) and **Integrity vs. Timeliness** (what must never be corrupted vs. what may converge asynchronously).
2. **Identify every trust, concurrency, and failure boundary.** Map shared mutable state, database transaction boundaries, network calls, clocks/timers, caches, queues/pub-sub relays, and multi-instance replicas.
3. **Select only the relevant references below.** Never load the whole `references/` directory for a narrow task.
4. **Enforce invariants at the authoritative layer.** Put uniqueness, state transitions, and fencing in the storage/resource server or single-owner authority—never rely on client-side checks, wall clocks, or application-only read-then-write sequences.
5. **Prove composition safety.** When wiring a new worker, cache, retry loop, or relay onto an existing component, verify that the composed system preserves every component's safety and liveness properties.
6. **Verify under failure, not just the happy path.** Specify tests for concurrent interleavings, duplicate/replayed requests, commit-before-reply timeouts, crash/restart recovery, and stale-fencing rejection.

### Mode B: Auditing or reviewing existing code

When asked to review a file, subsystem, or whole backend:

1. **Trace real state transitions and boundaries first.** Do not assume existing patterns in the codebase are correct—evaluate them strictly against first principles.
2. **Load only the references matching the boundaries you find** (e.g., `transactions-and-isolation.md` for DB writes, `clocks-pauses-and-fencing.md` for leases/timers, `messaging-streams-and-evolution.md` for pub/sub/outbox/SSE).
3. **Report only concrete, reproducible failure paths.** For every finding, give:
   - **Violated invariant** (Safety or Liveness)
   - **Exact failure/interleaving trace** (Step 1, Step 2, … across threads, transactions, nodes, or network faults)
   - **Root cause** (e.g., phantom under Snapshot Isolation, wall-clock skew, missing server-side fencing token, `DROP_OLDEST` evicting terminal state, dual-write race)
   - **Concrete fix** that enforces the invariant structurally, plus the verification test needed to prove it.
4. **Skip speculative noise.** If an existing mechanism already closes a failure mode (e.g., DB `UNIQUE` constraint, atomic Lua script using server `TIME`, server-verified lease token), acknowledge why it holds rather than flagging false positives.

## Choose a reference

| Task or code boundary | Read |
|---|---|
| State machines, shared mutable state, worker loops, proving safety/liveness, composing components | [formal-correctness.md](references/formal-correctness.md) |
| SQL transactions, isolation levels, MVCC, lost updates, write skew, phantoms, explicit locks, deadlocks | [transactions-and-isolation.md](references/transactions-and-isolation.md) |
| Clocks, timestamps, TTLs, leases, GC/process pauses, fencing tokens, Lamport/vector clocks, linearizability | [clocks-pauses-and-fencing.md](references/clocks-pauses-and-fencing.md) |
| Retries, timeouts, backoff/jitter, idempotency keys, RPC crash semantics, 2PC, consensus, failure detection | [retries-idempotency-and-failures.md](references/retries-idempotency-and-failures.md) |
| Replication lag, read-your-writes, monotonic reads, quorums, caching, partitioning, hotspots, tail latency | [replication-consistency-and-caching.md](references/replication-consistency-and-caching.md) |
| Dual writes, transactional outbox, CDC, pub/sub vs logs, SSE/streaming, backpressure, schema evolution, auditing | [messaging-streams-and-evolution.md](references/messaging-streams-and-evolution.md) |
| Auth tokens/capabilities, replay/reflection attacks, revocation on long-lived connections, DoS/admission control | [security-at-distributed-boundaries.md](references/security-at-distributed-boundaries.md) |
| Exact book/paper/doc citations behind every rule | [sources.md](references/sources.md) |

## The unified mental model

Real production systems operate under **partial synchrony + crash-recovery** (DDIA Ch. 8; van Steen Ch. 1, 8): networks delay, drop, duplicate, and reorder packets; processes pause arbitrarily (GC, OS preemption, VM migration); physical clocks drift and jump; and components fail independently while peers keep running.

| Dimension | Principle | Why it matters |
|---|---|---|
| **Safety vs. Liveness** *(Horváth/UNITY; DDIA Ch. 8)* | Safety ("nothing bad ever happens") must hold **unconditionally** across all interleavings, pauses, and partitions. Liveness ("something good eventually happens") holds **conditionally** on recovery, fairness, and bounded retries. | You can always recover from a temporary stall; a violated invariant (double charge, ghost state, corrupted ledger) is permanent. |
| **Locality & Composition** *(Horváth Ch. 6, 8)* | A property over private state holds only while no concurrent actor can mutate it. Composing two individually correct components (**union** / **superposition**) can break invariants or liveness. | A conflated subscriber queue guarantees terminal events are never dropped—until an upstream `DROP_OLDEST` relay buffer silently drops them first. |
| **End-to-End Argument** *(DDIA Ch. 12)* | Lower-layer guarantees (TCP reliability, DB transactions, broker acks) are strictly local and cannot prevent duplicates or corruption across the whole request path. | A client timeout after DB commit causes a retry that starts a brand-new transaction; only an end-to-end idempotency key enforced at the durable store prevents duplication. |
| **Integrity vs. Timeliness** *(DDIA Ch. 12)* | **Integrity** (no lost, duplicated, or corrupted state) is non-negotiable. **Timeliness** (how quickly all views reflect a write) can often be relaxed with explicit staleness/convergence bounds. | Separating them avoids unnecessary synchronous coordination (2PC/global locks) while keeping data strictly uncorrupted. |
| **Truth Requires Authority** *(DDIA Ch. 8–9; van Steen Ch. 6–8)* | A node cannot know from silence whether a peer crashed or is slow, nor whether its own lease is still held after a pause. | Only a quorum, consensus log, or server-checked fencing token establishes truth—never local timeouts or client-side lease checks. |

## Non-negotiable engineering checks

- **Separate elapsed time from wall-clock time.** Use monotonic clocks (`System.nanoTime()` / `CLOCK_MONOTONIC`) for timeouts, durations, and local sweep intervals. Never order distributed writes or enforce mutual exclusion with wall-clock timestamps (`Instant.now()` / `System.currentTimeMillis()`).
- **Enforce fencing on the resource server.** Any lock, lease, or leader-based write must carry a monotonically increasing fencing token/epoch checked atomically by the storage/resource server. Client-side "is my lease still valid?" checks break across GC/OS pauses.
- **Treat timeouts as suspicion, never proof of non-execution.** A timed-out mutation may have already committed before the reply was lost. Every retryable mutating API needs a client-generated idempotency key checked and stored **in the same transaction** as the business mutation.
- **Never perform dual writes across independent stores.** Writing to a database and separately publishing to a message broker, cache, or search index causes reordering races and partial-failure divergence. Commit state + outbox record (or rely on log-based CDC) in one authoritative transaction, then deliver asynchronously and idempotently.
- **Defend against Write Skew and Phantoms explicitly.** Read Committed allows read skew and lost updates; Snapshot Isolation (`REPEATABLE READ`) prevents read skew but **allows write skew and read-write phantoms**, and `SELECT ... FOR UPDATE` cannot lock rows that do not yet exist. Use `UNIQUE`/`EXCLUDE` constraints, parent/materialized lock rows, or `SERIALIZABLE` (SSI) with full-transaction retry on `SQLSTATE 40001`.
- **Acquire multi-row locks in a deterministic total order.** Whenever a transaction locks or updates multiple rows/entities, sort target IDs consistently across every code path to prevent deadlocks. Keep transactions short and never hold DB connections or locks across network calls.
- **Retry at one layer, with bounded attempts, capped exponential backoff, and jitter.** Retrying at multiple layers multiplies load by \(r^d\) during outages. Add deterministic per-host jitter to periodic jobs/reapers to avoid synchronized traffic spikes. Never blindly retry permanent errors (validation/constraint violations).
- **Treat transient Pub/Sub and push streams as volatile hints.** Disconnected or slow subscribers miss messages. Pair live streams with durable state: send an authoritative snapshot + cursor/offset on connect/reconnect, and run periodic anti-entropy reconciliation when misses are possible.
- **Never put terminal/state-clearing events behind FIFO `DROP_OLDEST`.** Under backpressure, dropping the oldest message can discard an offline/delete/close signal and leave permanent ghost state. Use per-key conflation, bounded queues with explicit slow-consumer disconnect, or durable cursors.
- **Preserve forward and backward compatibility during rolling upgrades.** Old and new code coexist across DB rows, APIs, and queued messages. Add only optional/defaulted fields, never reuse removed tags or deleted identifiers, and never overwrite unknown fields on read-modify-write.
- **Honor client-centric consistency contracts.** If users write and immediately read (or hit different replicas/derived views), enforce Read-Your-Writes and Monotonic Reads explicitly via leader routing, session tokens, or log-offset/cursor watermarks.
- **Bind authentication, integrity, and revocation at every boundary.** Capability tokens (e.g., JWTs) cannot be passively revoked once issued; enforce short expiry, audience/context binding, replay protection, and active server-side session/revocation checks on long-lived connections.
- **Keep utilization below the queueing cliff.** Response time explodes non-linearly as utilization approaches 1, and parallel fan-out amplifies tail latency (\(\max\) of \(k\) calls). Bound concurrency, queues, pools, and fan-out; apply admission control and load shedding.
- **Trust, but verify.** Infrastructure drops, duplicates, and drifts silently. Design derived views to be rebuildable from authoritative state and back critical invariants with periodic auditing or reconciliation.

## Attractive shortcuts that fail under failure or load

| Temptation | Why it breaks | Sound design |
|---|---|---|
| Check `if (!exists(x)) insert(x)` in a transaction | Write skew / phantom: under Read Committed or Snapshot Isolation, two transactions both see absent and race. `SELECT FOR UPDATE` locks zero rows. | Enforce with a `UNIQUE` / `EXCLUDE` constraint, `SERIALIZABLE` (SSI) + retry, or a locked parent/materialized-conflict row. |
| Check `if (clock.now() < leaseExpiresAt) write()` | Process can GC-pause right after the `if` and write after another worker acquires the lease. | Attach a monotonic fencing token to the lease; reject stale tokens atomically at the storage/resource server. |
| Resolve conflicts with wall-clock Last-Write-Wins | NTP skew/jumps make causally newer writes carry smaller timestamps, silently discarding data. | Order via single authority/log sequence, compare-and-set version, or version vectors with explicit conflict handling. |
| Save to DB, then `broker.publish()` / `cache.set()` | Crash between steps loses the event; concurrent requests reorder DB vs. broker/cache permanently. | Transactional outbox (same DB TX) or WAL-based CDC; cache invalidation via versioned keys or ordered CDC. |
| Retry on every service hop (3× at gateway, service, client) | \(3^3 = 27\times\) traffic amplification turns a brief blip into a prolonged cascading outage. | Retry at a single point in the stack with capped exponential backoff, jitter, and retry-budget throttling. |
| Use `DROP_OLDEST` ring buffer for live state updates | Under burst load, a delete/offline/terminal event is evicted before delivery, leaving ghost state. | Conflate pending events per entity key (latest state wins) or disconnect slow consumers so they resync from snapshot. |
| Use `Instant.now()` across app nodes for lock/TTL expiry | Cross-node clock skew causes node B to steal node A's active lock or prematurely expire records. | Use one authoritative clock (DB `NOW()`, Redis `TIME`), monotonic elapsed time locally, or fencing tokens. |
| Rely on distributed 2PC/XA across microservice + broker | Coordinator crash leaves participants in doubt holding locks indefinitely; external effects still aren't atomic. | Single-store ACID transaction + transactional outbox + idempotent consumers (or compensating sagas). |
| Assume `SELECT FOR UPDATE` prevents concurrent updates after commit | In PostgreSQL, `SELECT FOR UPDATE` without an actual `UPDATE` only blocks until commit; waiting updaters then proceed on the unchanged row. | Perform an actual state mutation/version bump under the lock, or use `SERIALIZABLE` isolation. |
| Assume `w + r > n` leaderless quorum guarantees linearizability | Concurrent writes, sloppy quorums, partial failed writes (no rollback), and node restores still return stale reads. | Use consensus/single-leader linearizable reads when recency is required; treat quorums as probabilistic/versioned. |

## Deliverable standard

- **For design/implementation:** Explicitly state the protected invariants (Safety & Liveness), failure boundary, concurrency/isolation mechanism, retry/idempotency contract, and verification tests (including real-DB/concurrency tests, not just unit mocks).
- **For code review/audit:** Lead with concrete failure traces ranked by severity (silent data corruption / violated safety invariants first, then liveness/starvation/cascade risks, then operational/evolution hazards). Never give generic textbook advice disconnected from concrete state transitions.
