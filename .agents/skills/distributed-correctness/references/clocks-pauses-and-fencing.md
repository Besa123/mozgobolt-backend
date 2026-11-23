# Clocks, Process Pauses, Fencing Tokens, and Ordering

Grounded in Kleppmann (DDIA Ch. 8–9) and van Steen & Tanenbaum (Ch. 6 & Ch. 8).

Use this reference whenever code compares timestamps, enforces TTLs/leases/expirations, runs periodic sweepers or reconcilers, coordinates leader election/locks, ingests device-generated timestamps, or relies on event ordering across instances.

## Table of Contents

1. [Time-of-day clocks vs. Monotonic clocks](#1-time-of-day-clocks-vs-monotonic-clocks)
2. [Process pauses and why client-side lease checks fail](#2-process-pauses-and-why-client-side-lease-checks-fail)
3. [Fencing tokens: server-enforced mutual exclusion](#3-fencing-tokens-server-enforced-mutual-exclusion)
4. [Logical clocks: Lamport timestamps vs. Vector clocks](#4-logical-clocks-lamport-timestamps-vs-vector-clocks)
5. [Linearizability vs. Serializability vs. Total Order Broadcast](#5-linearizability-vs-serializability-vs-total-order-broadcast)
6. [Handling untrusted client/device clocks](#6-handling-untrusted-clientdevice-clocks)

---

## 1. Time-of-day clocks vs. Monotonic clocks

Every OS exposes two fundamentally different clocks. Confusing them causes silent corruption and stalled timers.

| Clock type | Examples | Properties | Safe uses | Unsafe uses |
|---|---|---|---|---|
| **Time-of-day (wall clock)** | `Instant.now()`, `System.currentTimeMillis()`, `CLOCK_REALTIME` | Synchronized via NTP; **can jump forward or backward** when NTP steps; quartz drifts by \(\pm\rho\) (~tens of ppm); nodes disagree by milliseconds to seconds. | Human-readable timestamps, logging, audit display, coarse retention windows when synced to a single authoritative DB/Redis server. | Measuring elapsed time, timeout deadlines, sweep/debounce intervals, ordering concurrent writes across nodes, LWW conflict resolution, lease safety. |
| **Monotonic clock** | `System.nanoTime()`, `CLOCK_MONOTONIC`, Kotlin `TimeSource.Monotonic` | Guaranteed **never to move backward**; measures local elapsed intervals reliably (NTP may slightly slew its rate, never step it). | Timeouts, retry delays, local cache TTLs, local debounce/sweep intervals, latency histograms. | Comparing timestamps across two different machines (its epoch/origin is arbitrary per host/reboot). |

### Concrete clock bugs to spot in code reviews

1. **Elapsed-time checks using `System.currentTimeMillis()`:**
   ```text
   if (System.currentTimeMillis() - lastSweepMillis < INTERVAL) return
   ```
   If NTP steps the clock backward by 5 minutes, `now - lastSweep` becomes negative and sweeping stalls for 5 minutes! Use `System.nanoTime()` / `TimeSource.Monotonic`.
2. **Comparing wall clocks across nodes (or app node vs. DB/Redis):**
   App node A writes `expires_at = Instant.now() + 5m` using its skewed clock; app node B checks `expires_at < Instant.now()` using its own clock—or reconciler compares `clock.instant()` with another component's hardcoded `System.currentTimeMillis()`.
   **Fix:** Use **one authoritative clock** for shared persisted expiries (e.g., PostgreSQL `NOW()` or Redis `TIME` inside an atomic Lua script) or make the `Clock` single-sourced and never rely on tight wall-clock comparisons for safety.
3. **Last-Write-Wins (LWW) using wall-clock timestamps:**
   Node 2 receives a causally later request whose local clock lags Node 1 by 50 ms. LWW silently discards the newer write! Use sequence numbers, version columns, or logical clocks—never wall clocks—when write loss is unacceptable.
4. **False precision:**
   A nanosecond `Instant` does **not** mean nanosecond accuracy. Real clock readings are confidence intervals \([t - \epsilon, t + \epsilon]\) (Google TrueTime makes this explicit and uses commit-wait to wait out \(2\epsilon\)). If two timestamps from different nodes are closer than the maximum possible skew, their order is **unknown**.

---

## 2. Process pauses and why client-side lease checks fail

In any non-real-time environment, a thread can freeze for seconds or minutes **between any two instructions** due to:

- JVM stop-the-world GC pauses;
- VM live migration or container CPU throttling / cgroup pauses;
- OS thread preemption under load;
- Synchronous disk I/O or page faults / swapping;
- Operator `SIGSTOP` or debugger pauses.

### The broken lease pattern (DDIA Ch. 8)

```text
1. Worker A acquires lease (expires at T = 10:05:00).
2. Worker A checks: if (monotonicNow() < leaseDeadline) {   // TRUE at 10:04:55!
3. ---> Worker A hits a 15-second GC pause! <---
4. At 10:05:00, lease expires. Worker B acquires the lease and updates storage.
5. At 10:05:10, Worker A resumes INSIDE the `if` block and writes stale data,
   corrupting Worker B's work!
```

**Monotonic clocks do NOT fix this!** The pause happens *after* the clock check and *before* the remote write arrives at the storage server.

---

## 3. Fencing tokens: server-enforced mutual exclusion

A **fencing token** is a monotonically increasing number (or unique unguessable lease epoch/version) issued every time a lock, lease, or leadership term is granted, and **validated atomically by the resource/storage server on every mutation**.

```text
1. Coordinator grants lease to Worker A with fencing token = 33.
2. Worker A pauses.
3. Lease expires; Coordinator grants lease to Worker B with fencing token = 34.
4. Worker B writes to storage with token = 34 -> storage records max_token = 34, commits.
5. Worker A wakes up and sends write with token = 33 -> storage sees 33 < 34, REJECTS!
```

### Practical fencing patterns in backends

- **SQL outbox / job workers:** When claiming a row, atomically increment `lease_version` (or set a new `lease_token` UUID + `lease_until = NOW() + interval`). Every completion/retry/failure update includes `WHERE id = $1 AND lease_token = $2` and checks `rowsAffected == 1`. If `0`, the worker lost its lease and must abort without further side effects!
- **Monotonic epoch / assignment IDs:** In stateful caches or live hubs, attach the monotonically increasing DB sequence / assignment ID to every update and terminal (`Offline`/`Ended`) signal; reject any late-arriving update whose epoch `< currentEpoch` or whose epoch is already marked ended.
- **Database unique constraints / optimistic concurrency:** Even without a separate lock service, a DB `UPDATE ... WHERE version = $expected` or `UNIQUE` constraint acts as server-side fencing inside the storage engine.
- **External APIs that don't support fencing tokens:** Include the token as an idempotency key or route writes through a fenced proxy/outbox; if the external service cannot validate tokens, understand that **duplicate/stale side effects after a pause cannot be prevented by leases alone**.

---

## 4. Logical clocks: Lamport timestamps vs. Vector clocks

When you need **causality and ordering** without trusting physical clocks (van Steen Ch. 6.2; DDIA Ch. 5, 9):

### Happens-before (`a → b`)
`a → b` iff: (1) `a` precedes `b` in the same process, (2) `a` is sending a message and `b` is receiving it, or (3) transitive closure. If neither `a → b` nor `b → a`, `a` and `b` are **concurrent** (`a ∥ b`).

### Lamport timestamps
- Each node keeps integer counter `C`, incremented before each event; messages carry `ts(m) = C`; receiver sets `C = max(C, ts(m)) + 1`.
- Pairing `(counter, nodeId)` defines a **deterministic total order** consistent with causality: `a → b ⇒ L(a) < L(b)`.
- **Two strict limitations:**
  1. **Converse is false:** `L(a) < L(b)` does **NOT** imply `a → b` (cannot tell causal from concurrent).
  2. **Cannot enforce online uniqueness!** Knowing `(counter, nodeId)` orders operations only *retrospectively* after all nodes' operations are collected. You cannot immediately accept "register username X" using Lamport timestamps because another node may simultaneously register X with a smaller timestamp you haven't seen yet. Online uniqueness requires **consensus / Total Order Broadcast / single authority**.

### Vector clocks / Version vectors
- Each replica maintains a vector `VC[1..N]` of event counts seen per replica; send increments own slot; receive takes elementwise `max`.
- **Exact causality:** `a → b ⇔ VC(a) < VC(b)` (every element `≤`, at least one `<`).
- Incomparable vectors immediately detect **concurrent writes (conflicts)** so the application can preserve siblings or apply CRDTs/domain merge instead of silently overwriting data.
- **Practical caveat:** Unbounded client/replica sets make raw vector sizes grow without bound; use replica-indexed version vectors (e.g., dotted version vectors) or a single authoritative log sequence when strong ordering is feasible.

---

## 5. Linearizability vs. Serializability vs. Total Order Broadcast

These terms are frequently conflated—keep their exact definitions sharp (DDIA Ch. 9):

| Guarantee | Scope | Exact meaning | What it gives you |
|---|---|---|---|
| **Linearizability** *(atomic consistency)* | Single object + **real-time** recency | Every operation appears instantaneous between invocation and response. Once any client reads the new value, **no** subsequent read anywhere can return an older value. | Locks, leader election, compare-and-set, cross-channel visibility ("write blob → send queue msg → worker reads blob"). |
| **Serializability** | Multi-object **transactions** | Concurrent transactions produce the same DB state as *some* serial order (not necessarily real-time order!). | Multi-row invariants (balances, write-skew/phantom freedom). |
| **Strict Serializability** *(external consistency)* | Multi-object transactions + real-time recency | Both Serializability **and** Linearizability. | Strongest guarantee; highest coordination/latency cost (e.g., 2PL on single leader, Spanner with TrueTime commit-wait). |
| **Total Order Broadcast** | Append-only message stream | (1) Reliable delivery (if one delivers, all deliver) + (2) Totally ordered delivery (all nodes deliver in the exact same fixed order). | Equivalent to consensus! State-machine replication, replicated WALs, fencing tokens (`zxid`), building linearizable CAS by appending + waiting for delivery. |

**Key takeaway:** Total Order Broadcast guarantees *agreement on order*, not immediate read recency—a lagging replica may still serve stale reads unless the reader appends a linearizable read marker / reads from a quorum-verified leader.

---

## 6. Handling untrusted client/device clocks

Mobile devices, browsers, and IoT sensors frequently have clocks off by seconds, hours, or years (manual setting, broken NTP, sleep/resume, offline buffering).

- **Never use client-supplied timestamps for server-side staleness expiry, security expiry, or cross-client ordering.**
- **Separate three timestamps (DDIA Ch. 11):**
  1. `event_time_device`: when the event occurred according to the device clock.
  2. `send_time_device`: when the batch/request was sent according to the device clock.
  3. `receive_time_server`: when the server received the request according to the server clock.
  - Estimate device clock offset as `offset ≈ receive_time_server − send_time_device` (assuming negligible transit delay relative to clock skew), and adjust `event_time_adjusted = event_time_device + offset`.
- **Within one device/session**, monotonic per-device sequence numbers or strictly non-decreasing recorded timestamps within the same logical session/assignment can reject reordered packets from that same producer—but never trust them to beat an authoritative server-side state transition (like session end/revocation) without an epoch/fencing check!
