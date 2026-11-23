# Formal Correctness: Safety, Liveness, Interference, and Composition

Grounded in Horváth Zoltán's ELTE relational parallel programming model (Chandy–Misra UNITY) and Kleppmann (DDIA Ch. 8 System Models).

Use this reference when designing or auditing state machines, shared mutable state, concurrent workers, background sweepers/reapers, streaming pipelines, or multi-component compositions.

## Table of Contents

1. [The state-transition model](#1-the-state-transition-model)
2. [Safety vs. Liveness vs. Termination](#2-safety-vs-liveness-vs-termination)
3. [Fairness and progress](#3-fairness-and-progress)
4. [Locality and interference boundaries](#4-locality-and-interference-boundaries)
5. [Composition hazards: Union and Superposition](#5-composition-hazards-union-and-superposition)
6. [Channel histories for asynchronous communication](#6-channel-histories-for-asynchronous-communication)
7. [Five-step proof and audit protocol](#7-five-step-proof-and-audit-protocol)

---

## 1. The state-transition model

Model any concurrent subsystem as:

- **State space (`S`):** all durable and in-memory variables (DB rows, locks, caches, in-flight queues, subscriber maps, worker leases).
- **Initial predicate (`INIT`):** states valid at startup or after crash-recovery.
- **Atomic actions (`A`):** indivisible state transitions (a DB transaction, a `synchronized` block, a single-threaded actor turn, an atomic Redis Lua script, a compare-and-set).
- **Interleaving execution:** concurrent actors execute atomic actions in an arbitrary interleaved order. Any code spanning **two** atomic actions (e.g., two queries, a lock release and re-acquire, a check and an I/O call) admits arbitrary interference from other actors in between.

**Critical rule:** Correctness is a property of **every reachable interleaving**, not just the expected scheduling order.

---

## 2. Safety vs. Liveness vs. Termination

Every specification splits into two orthogonal classes of obligations (UNITY / DDIA Ch. 8):

| Class | Meaning | UNITY form | How to prove / enforce | Failure signature |
|---|---|---|---|---|
| **Invariant** *(Safety)* | Holds initially and after every atomic transition. | `inv P` (`INIT ⇒ P` and `∀a ∈ A: {P} a {P}`) | Check `INIT` and **every** write path (including recovery, sweeper, retry, and error paths). | Permanent corruption: double-spend, duplicate active assignment, ghost state, negative inventory. |
| **Stability** *(Safety)* | Once `P` becomes true, it stays true forever. | `P stable` (`P ⇒ wp(a, P)` for all `a`) | Prove terminal states (`COMMITTED`, `CANCELLED`, `ENDED`, revoked session) have no outgoing transitions that revert them. | State resurrection: deleted item reappearing, ended session accepting new writes. |
| **Unless** *(Safety)* | While `P` holds, it keeps holding unless `Q` becomes true. | `P unless Q` (`∀a: {P ∧ ¬Q} a {P ∨ Q}`) | Prove valid state-machine transitions: e.g., `IN_PROGRESS` stays `IN_PROGRESS` unless it transitions to `COMPLETED` or `FAILED`. | Illegal state jump or dropped work item. |
| **Ensures / Leads-to** *(Liveness)* | From `P`, the system **eventually** reaches `Q`. | `P ↦ Q` (transitive progress under fairness) | Identify the concrete enabling action, verify it cannot be permanently blocked/starved, and identify the recovery assumption. | Stuck job, leaked lock, zombie connection, client never seeing offline/close. |
| **Termination / Fixed point** *(Liveness)* | Execution eventually reaches a state where no further transition changes state. | `P ↦ FP` via variant `t : S → ℕ` strictly decreasing | Prove a **well-founded variant** (bounded attempts, bounded queue, finite TTL, strictly decreasing remaining work). | Infinite retry loop, livelock, unbounded queue growth, non-terminating shutdown. |

### The asymmetric fault rule (DDIA Ch. 8)

- **Safety must hold unconditionally** under all permitted faults (packet loss, reordering, duplicate delivery, arbitrary process pauses, clock skew, node crashes).
- **Liveness holds conditionally** (assuming partitions eventually heal, crashed nodes eventually recover or are replaced, and schedulers are fair).

When forced to choose during a fault, **halt progress (refuse/block/fail closed) rather than violate safety**.

---

## 3. Fairness and progress

In UNITY, liveness (`P ↦ Q`) relies on **unconditional fairness**: every enabled action is eventually scheduled. In real runtimes, fairness is **not automatic**—it is routinely broken by:

- **Dispatcher / thread-pool starvation:** CPU-bound work (hashing, compression, image processing) or blocking JDBC/disk calls running on the same bounded dispatcher as I/O or event loops starve other enabled coroutines.
- **Unbounded queue / head-of-line blocking:** one slow consumer or poison message blocks a partition/worker so subsequent work never makes progress.
- **Uncancelled sibling coroutines:** a leaked timer or background task keeps a structured scope alive forever even after the primary loop has terminated (violating termination/fixed-point!).
- **Livelock under symmetric contention:** competing proposers/workers repeatedly preempting each other without randomized backoff/jitter or leader stability.
- **Missing recovery sweep:** an item stuck in `IN_PROGRESS` after a worker crash has no lease-expiry transition back to `PENDING`, so `IN_PROGRESS ↦ DONE` fails permanently.

**Audit question for every liveness claim:** *"Which concrete action advances state from `P` to `Q`, what could prevent it from ever running, and what strictly decreasing variant guarantees termination?"*

---

## 4. Locality and interference boundaries

**Locality Theorem (Horváth Ch. 8):** A predicate referencing only a process's private local state and its append-only outgoing channel history is `stable` with respect to all other processes.

Conversely, **any predicate touching shared mutable state is NOT stable** across suspension points, lock releases, or transaction boundaries unless explicitly protected!

### Common interference bugs

1. **Check-then-act across a lock or transaction boundary:**
   - Process A checks a predicate (`isActive`, `hasBalance`, `leaseNotExpired`), releases the lock or yields at an `await`/network call, and then acts.
   - Between the check and the action, Process B executes a transition that falsifies the predicate.
2. **Stale read fed into a later write:**
   - Process A reads `version = 5` (or snapshot `S`), computes an update outside the lock/TX, and writes unconditionally (`SET state = ...` instead of `WHERE version = 5` or inside one atomic TX).
3. **Hidden shared state:**
   - A seemingly local check reads shared wall-clock time (`Instant.now()`), shared DB sequences, or an unsynchronized cache mutated by a background reconciler.

**Design rule:** Shrink the interference surface—keep state private to one owner/partition, perform read-decide-write inside a single atomic boundary, or carry a version/fencing token that turns undetected interference into an explicit conflict rejection.

---

## 5. Composition hazards: Union and Superposition

Horváth Ch. 6 proves two crucial results about combining concurrent components `S1` and `S2`:

- **Union (`S1 [] S2`):** running two independent components over shared state (e.g., a live request handler + a background reaper/reconciler, or two independent workers).
  - **Safety hazard:** `inv P` holds in `S1 [] S2` **only if BOTH `S1` and `S2` preserve `P`**. A new background worker or migration script that skips a lock, forgets an outbox write, or uses a different clock source silently breaks `S1`'s invariant.
  - **Liveness hazard:** even when `S1` satisfies `P ↦ Q` and `S2` preserves `P`, `S2` can continuously undo `S1`'s intermediate progress (livelock/starvation) or exhaust shared resources (DB pool, CPU, memory).
- **Superposition:** layering a new concern (relay, retry wrapper, cache, metrics, circuit breaker, timeout timer) around an existing component without changing its core semantics.
  - **Safety hazard:** the wrapper can violate an invariant the inner component relied on.
    - *Example:* Inner hub conflates events per key so terminal `Offline`/`Delete` events are never lost. Adding a cross-instance Pub/Sub relay with a `DROP_OLDEST` buffer in front of the hub breaks the end-to-end "no lost terminal event" invariant during bursts!
  - **Liveness hazard:** adding an uncancelled sibling coroutine (e.g., reconnect timer beside a stream loop) breaks termination when the inner loop closes early. Stacking retries across layers turns bounded backoff into exponential load amplification.

**Audit rule:** Whenever you add a decorator, background worker, reconciler, cache, or retry layer, explicitly re-verify **every invariant and liveness obligation of the existing components** under the composed transition set.

---

## 6. Channel histories for asynchronous communication

In Horváth Ch. 8, reasoning about queues/channels using only the *current buffer contents* fails for global correctness. Reason instead over two **ghost/specification variables**:

- `sent[c]`: append-only sequence of every message ever sent into channel `c`.
- `recv[c]`: append-only sequence of every message ever delivered from channel `c`.

Specify every asynchronous boundary explicitly against these four properties:

| Property | History predicate | What breaks it in real systems |
|---|---|---|
| **No fabrication** | `recv[c] ⊆ sent[c]` (as multisets) | Corrupted frames, unauthenticated injections, stale messages from a previous epoch. |
| **No loss** | Every `m ∈ sent[c]` eventually appears in `recv[c]` | Transient Pub/Sub disconnect, `DROP_OLDEST` overflow, process crash before flush, log retention expiry before slow consumer catches up. |
| **No duplication** | Each sent item appears at most once in `recv[c]` | At-least-once broker redelivery, network retries after lost ACK (in practice, enforce **idempotent processing** rather than assuming no duplicates). |
| **Order preservation** | `recv[c]` is a prefix of `sent[c]` | Multiple concurrent consumers on an AMQP/ack-and-delete queue with redelivery; fire-and-forget parallel publisher coroutines; cross-partition delivery. |

If a real transport (like Redis Pub/Sub or UDP) **cannot** uphold "no loss" or "order preservation", state that explicitly as an open-environment assumption and compose it with an authoritative recovery mechanism (snapshot + cursor, fencing token, or anti-entropy reconciliation).

---

## 7. Five-step proof and audit protocol

Apply this protocol before finalizing any concurrent/stateful design or reviewing existing code:

1. **List the invariants (`inv` / `stable`):** Write 2–5 crisp sentences of what must never become false (e.g., "at most one active shift per vehicle," "terminal state cannot revert to active," "no ghost entry survives disconnect").
2. **Enumerate every writer and transition:** Include normal requests, retries, timeouts, background reapers/sweepers, startup/reconnect reconcilers, and crash recovery.
3. **Check preservation & interference per transition:** For each writer, verify it preserves every invariant even if another writer interleaves right before, during, or after—and check whether any transition spans multiple atomic boundaries.
4. **Check liveness & variant:** For every pending/in-flight/locked state, verify what moves it to a terminal state, under what fairness/recovery assumption, and what strictly decreasing bound prevents infinite loops or unbounded memory.
5. **Check composition:** Trace how upstream/downstream wrappers (relays, retry policies, caches, load balancers, structured scopes) interact with the inner invariants and termination guarantees.
