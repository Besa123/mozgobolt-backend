# Java Memory Model, Locks, Lock-Free Structures & Liveness

JMM happens-before (JSR-133, `VarHandle`), CPU barriers, GC-pause lease expiry, publication, immutability, DCL, `@Contended`, `ConcurrentHashMap`, `StampedLock`, `LongAdder`, AQS, ABA, liveness, pools, and `jcstress`.

## 1. Shared-State Contracts & Composing Thread-Safe Objects

- **3 Fixes for Shared Mutable State:** (1) confine, (2) make immutable, (3) synchronize **every read and write** on the **same** lock. Stateless classes are always thread-safe.
- **Compound Ops & Joint Invariants:** Read-modify-write (`++count`) and check-then-act must be atomic. Independent `AtomicReference`/`AtomicInteger` fields do **NOT** enforce joint invariants (`lower <= upper`) — use **one lock** or swap an `@Immutable` holder.
- **Encapsulation & Contracts:** Lock a **`private final Object lock = new Object()`** (never `this`). Prefer direct edit or exclusive composition over fragile client-side locking. Annotate `@Immutable`/`@ThreadSafe`/`@NotThreadSafe`/`@GuardedBy` for **ErrorProne**/**SpotBugs**.
- **Trust-Boundary Copy-In:** Never validate mutable buffers in place for zero-copy speed (TOCTOU) — copy untrusted bytes into callee-owned immutable memory, validate once, execute on the copy.

## 2. Java Memory Model (JSR-133), `VarHandle` Modes & CPU Barriers

- **Intentionally Weak Memory Model:** Compilers, JIT, store buffers, and CPUs reorder memory ops preserving only within-thread *as-if-serial* semantics.
  - **x86-64 / TSO:** permits **store-after-load** reordering only (near-zero `volatile` read barrier cost).
  - **ARM64 (Graviton/Apple Silicon) / POWER:** permits **all** load/store reorderings (`volatile` read emits **`LDAR` acquire barrier**). **Missing barriers often pass x86 tests and silently corrupt on ARM64!**
- **Happens-Before Partial Order (`≺`):** Data-race-free programs exhibit sequential consistency. Unsynchronized reads have zero visibility guarantees (**syncing writes only fails**). The 7 active rules *(finalizer rule deprecated for removal, JEP 421)*:
  1. *Program order* within a thread.
  2. *Monitor / explicit `Lock`:* `unlock` `≺` subsequent `lock` on the same lock.
  3. *`volatile` / atomics / `VarHandle` release->acquire:* write `≺` subsequent read of same variable.
  4. *Thread start:* `start()` `≺` any action in started thread.
  5. *Thread termination:* any action in `T` `≺` `T.join()` return / `isAlive() == false`.
  6. *Interruption:* `B.interrupt()` `≺` `B` observing interrupt.
  7. *Transitivity:* `A ≺ B ∧ B ≺ C ⇒ A ≺ C`.
- **`volatile` — Visibility Only, NEVER Atomicity (all 3 criteria required):** (1) writes don't depend on current value OR single writer only, (2) no joint invariants with other state, (3) no locking needed for other reasons. Non-`volatile` 64-bit `long`/`double` still risks tearing on 32-bit specs (64-bit HotSpot aligns atomically, yet visibility/reordering still break without sync).
- **`VarHandle` Access Modes (JEP 193, JDK 9+ — replaces `Atomic*FieldUpdater` & `Unsafe` [JEP 471/498]):**

| Mode | Guarantee | Ordering / Cost Note |
|---|---|---|
| `plain` | Single-thread semantics only | Zero barrier; may tear/hoist across loops |
| `opaque` | Atomicity + coherence order on same var, no tearing/hoist | No cross-variable happens-before ordering |
| `acquire` / `release` | One-way HB: prior writes visible after matching `acquire` | Avoids full `StoreLoad` fence; ideal for handoff/flags |
| `volatile` | Full sequential-consistency total order | `StoreLoad` fence on writes (x86); `LDAR`/`STLR` (ARM64) |

- **GC Pauses as Distributed Omission Faults:** Memory barriers enforce ordering across cores on **one** node, never across nodes. A stop-the-world JVM GC pause freezes heartbeats identically to a node crash — inflating φ-accrual suspicion and causing distributed lock / leader-lease TTL expiry. Always guard leased side effects with **monotonic fencing tokens** verified by the storage/authority tier.

## 3. Safe Publication, Immutability, DCL & Context Propagation

- **4 Safe Publication Idioms:** (1) static initializer (JLS §12.4.2 class-init lock), (2) store to `volatile` / `AtomicReference` / `VarHandle` release->acquire, (3) `final` field of a properly constructed object (**initialization safety freeze** — transitively reachable objects populated inside ctor stay visible even under a race!), (4) lock-guarded or concurrent collection (`ConcurrentHashMap`, `BlockingQueue`, `Future`, `Exchanger`).
  - *By mutability:* **immutable** (publish any way) | **effectively immutable** (safe publication required, unlocked reads OK) | **mutable** (safe publication **AND** sync every access).
- **Constructor Escape (`ThisEscape`):** Registering an inner/anonymous listener, starting a thread, or calling an overridable method inside a constructor exposes partially built state and **voids JMM `final`-field freeze**. Fix: `private` constructor + `public static` factory registering listeners after return.
- **Lazy Init & Double-Checked Locking (DCL):** Prefer **static holder class** (`ResourceHolder.resource`) or Kotlin `by lazy(LazyThreadSafetyMode.SYNCHRONIZED)`. If using DCL, field **must** be `volatile` **and** cached in a local variable (`Resource r = field; if (r == null) { ... } return r;`) to skip a redundant second `volatile` read (`LDAR` on ARM64).
- **`ThreadLocal` vs. `ScopedValue` (JDK 25 GA, JEP 506):** `ThreadLocal` leaks in thread pools and balloons memory/copy cost on millions of virtual threads (`InheritableThreadLocal`). Prefer finalized **`ScopedValue.where(KEY, val).call(...)`** (`orElse(null)` disallowed) for immutable downward context; keep `ThreadLocal` strictly for rare mutable caches with `try { ... } finally { tl.remove(); }`.

## 4. False Sharing & `@Contended`

- Adjacent hot fields written by different cores share a **64 B** cache line -> MESI invalidation ping-pong (`4` threads run **~19× slower** than `1` thread on adjacent `volatile long`s).
- **Fixes (preferred order):** (1) accumulate in stack-local vars and publish once post-loop; (2) use `LongAdder` / striped cells; (3) pad explicitly with **`15` `long`s (`120 B`)** around producer/consumer indices (Agrona/JCTools style; defeats adjacent-line prefetchers; **array padding fails** because HotSpot groups references); (4) internal **`@jdk.internal.vm.annotation.Contended`** (requires `--add-exports java.base/jdk.internal.vm.annotation=ALL-UNNAMED` + `-XX:-RestrictContended` outside JDK modules).

## 5. Concurrent Collections, Queues & Striped Accumulators

- **`ConcurrentHashMap` (Java 8+; replaced 16-`Segment` striping):** Lock-free reads, **CAS** empty-bin insert, **per-bin `synchronized` head-node lock**, **red-black trees at `TREEIFY_THRESHOLD = 8`** (hash-DoS defense), striped `CounterCell[]` for approx `size()`. Weakly consistent iterators (no `ConcurrentModificationException`). Pre-size to cut resizes.
  - **`computeIfAbsent` Bin-Lock Hazard:** Holds bin lock across lambda — **never run blocking I/O, slow compute, or recursive updates inside it!** Use `putIfAbsent(k, ft)` + `FutureTask` (run only if `null`; `remove(k, ft)` on `CancellationException`).
- **Other Collections:** `ConcurrentSkipListMap` (lock-free sorted, weaker locality); `CopyOnWriteArrayList` (read-dominant listeners); `Collections.synchronized*`/`Vector` race on compound ops AND **hidden iterators** (`toString`, `equals`, `hashCode`, `containsAll`, copy ctors).
- **Striped Accumulators:** `LongAdder`/`LongAccumulator`/`DoubleAdder` stripe across `@Contended` `Cell[]`, beating spinning `AtomicLong` & `ReentrantLock` under extreme contention (eventually consistent `sum()`).
- **Ring Buffers & Caches:** SPSC (`OneToOne`), MPSC (`ManyToOne`), MPMC (`ManyToMany`) concurrent array queues padded `120 B` — check **`isEmpty()`**, never `size()==0`. Follow **Single Writer Principle** (one Aeron `Subscription` per thread). Prefer **W-TinyLFU** (Caffeine) or **CLOCK-sweep**/2Q over lock-heavy plain LRU; use time-bucketed Bloom filters, CMS/HLL, and epoch reclamation where appropriate.

## 6. Locks, `StampedLock`, Condition Queues & AQS

- **`synchronized` vs. `ReentrantLock`:**
  - On **JDK 21–23 virtual threads**, blocking inside `synchronized` **pins OS carrier threads** -> use `ReentrantLock` on blocking virtual-thread paths. On **JDK 24+ (JEP 491)**, monitor pinning is eliminated (native/JNI frames still pin), restoring `synchronized` default parity.
  - Use `ReentrantLock` when needing `tryLock` (timed/polled), `lockInterruptibly()`, fairness, multiple `Condition`s, or hand-over-hand locking. **Always** put `lock.unlock()` as the **first line of `finally`** immediately after acquiring (zero statements between `lock()` and `try`).
- **Fairness vs. Throughput:** Nonfair default permits **barging**; fair locks can lose **~2 orders of magnitude** throughput under contention (note polled **`tryLock()` always barges** even on fair locks!). Reserve fairness for long hold/inter-arrival times.
- **Contention Levers (`L = λ · W_hold`):** (1) **Narrow lock scope** — hoist regex, string building, compute, and I/O out (`2 ms` global lock caps at `<=500 ops/s` on any core count!); (2) lock splitting / striping; (3) **no global hot `size` field** (use per-stripe counters / `LongAdder`); (4) offload blocking logging I/O to a bounded background queue.
- **`ReentrantReadWriteLock` vs. `StampedLock` (Java 8+):** RWLock encodes 16b write + 16b read in AQS `state`; **writer->reader downgrade is legal, reader->writer upgrade self-deadlocks!** `StampedLock` adds **non-reentrant** optimistic reads (`tryOptimisticRead()` + `validate(stamp)`), avoiding reader cache-line writes — always benchmark against exclusive locks.
- **Condition Queues (3-way invariant: lock + queue + predicate):** Always guard with **`while (!predicate())`**, never `if` (spurious wakeups + stolen signals). Use `notify()`/`signal()` **only** when (1) *uniform waiters* (one predicate) **and** (2) *one-in, one-out*; otherwise use `notifyAll()` or split `Condition`s (`notFull`/`notEmpty`). Never call `Condition.wait()`/`notify()` (wrong queue!) — call `await()`/`signal()`. Add a **`generation` counter** on recloseable gates to stop missed `open->close` races.
- **`AbstractQueuedSynchronizer` (AQS / AQLS):** CLH FIFO wait queue + `volatile int state` (`getState`/`setState`/`compareAndSetState`); exclusive (`tryAcquire`/`tryRelease`/`isHeldExclusively`) & shared (`tryAcquireShared`/`tryReleaseShared`) modes; single contention point. **Compose a private inner `Sync`** rather than exposing AQS methods on public API. *(Note: `SynchronousQueue` moved to dual-stack/dual-queue and `FutureTask` to Treiber `WaitNode`.)*

## 7. Lock-Free Algorithms, ABA & Progress Guarantees

- **CAS (`CMPXCHG` / `LL-SC`):** Optimistic `(V, expected, next)` swap. **Progress guarantees:** *nonblocking* (thread stall cannot block peers; deadlock/PI-immune) vs. *lock-free* (some thread progresses at every step; can still starve under heavy spin) vs. *wait-free* (every thread finishes in bounded steps).
- **Algorithms & Rules:**
  - *Treiber stack:* single `AtomicReference<Node<E>> top` CAS loop.
  - *Michael-Scott queue (`ConcurrentLinkedQueue`):* sentinel dummy node; threads observing intermediate state `tail.next != null` **help advance `tail`** before enqueueing.
  - **Do not hand-roll CAS retry loops** around `Atomic*` when built-in ops (`getAndIncrement`, `accumulateAndGet`, `VarHandle`) exist — hand-rolled loops miss intrinsics and degrade linearly under high contention.
- **ABA Problem (`A -> B -> A`):** Manual node recycling lets a stale `CAS(top, NodeX, NodeY)` succeed after `NodeX` is popped, modified, and re-pushed — corrupting links. **Fix:** rely on GC for fresh nodes, or pair with monotonic version stamp via **`AtomicStampedReference`** (boxes immutable `Pair<V>` via single-word CAS, no `CMPXCHG16B`).

## 8. Liveness, Pools, Cancellation & `jcstress` Testing

- **Deadlocks (JVM-unrecoverable):** Fixed global order; dynamic order via unique key or `identityHashCode` + `tieLock`; **open calls** (never call alien methods under lock); timed `tryLock` + randomized backoff + `nanoTime()` deadline (breaks **livelock**; poison messages -> backoff + DLQ). Never rely on `Thread` priorities or `yield()`/`sleep(0)`.
- **Pools, Virtual Threads & Structured Concurrency:**
  - CPU-bound **`N_cpu + 1`**; mixed I/O **`N_cpu * U * (1 + W/C)`** (container-aware `availableProcessors()`). Shrink DB pool below workers when DB saturates.
  - Bound queues (`ArrayBlockingQueue` or `Semaphore`) + `429`/`503`. **Ban** `newFixedThreadPool`, `newCachedThreadPool`, `DiscardOldestPolicy` + `PriorityBlockingQueue`, and dependent subtasks on same bounded pool (**starvation deadlock**).
  - **Virtual Threads (JDK 21 JEP 444):** **Never pool**; gate scarce resources via `Semaphore`. Use **`StructuredTaskScope.open(Joiner)` (JDK 25 JEP 505, 5th Preview)** for lexical cancellation; `ScheduledThreadPoolExecutor` over `Timer`.
- **Cancellation & Shutdown:** Use `Thread.interrupt()` (never `volatile boolean` around blocking calls; `stop`/`suspend`/`resume` dropped). `interrupted()` clears flag; propagate or restore (in `finally` on retries). Cancel timed-out `Future`s (`cancel(true)`). Unblock `java.io` via `Socket.close()` or use `InterruptibleChannel`/`lockInterruptibly()`. Graceful shutdown: atomic reservation + `shutdown()`/`awaitTermination()`, single ordered hook, no daemon I/O.
- **Testing & `jcstress`:** `CyclicBarrier(N+1)` gates, commutative checksums, per-thread `xorShift`, null-slot leak checks (`buf[head]=null`), timed `join()`+`interrupt()` (never assert `Thread.getState()`). Run **`jcstress`** litmus tests for weak-memory (ARM64/POWER) reordering! Inspect VT graphs via `jcmd <pid> Thread.dump_to_file -format=json`.

## 9. Failure Traces

| Temptation / Bug | Failure Trace | Sound Fix |
|---|---|---|
| **`volatile` on `count++` or non-`volatile` DCL** | Lost increments under contention; DCL publishes half-built object (passes on x86 TSO, crashes on ARM64). | Use `AtomicLong`/`LongAdder` or lock; use static holder or `volatile` DCL + local read cache. |
| **Two `AtomicInteger`s for `lower <= upper`** | Thread A checks `5<=10`, Thread B checks `4>=0`, both write -> illegal `(5, 4)` invariant break. | Guard both with one lock OR swap `@Immutable IntPair` in single `AtomicReference`. |
| **Blocking / recursive `CHM.computeIfAbsent`** | Holds per-bin `synchronized` lock across HTTP/DB call or recursive update -> deadlock or stall of unrelated keys hashing to same bin. | Use `putIfAbsent` + `FutureTask` memoizer (`remove(k, ft)` on cancel) for slow/blocking/recursive work. |
| **Upgrading `ReentrantReadWriteLock` read->write** | Thread holds `readLock`, calls `writeLock.lock()` -> waits on self forever (instant deadlock). | Release `readLock`, acquire `writeLock`, re-validate state (only write->read downgrade is valid). |
| **Single `notify()` on multi-predicate queue** | Consumer wakes peer consumer instead of producer -> hijacked signal -> producer hangs permanently. | Use `notifyAll()` or separate `Condition`s (`notFull`/`notEmpty`); always loop `while (!predicate())`. |
| **Blocking inside `synchronized` on JDK 21–23 VT** | Pins carrier threads -> exhausts `ForkJoinPool` carriers -> unrelated virtual threads stall. | Upgrade to JDK 24+ (JEP 491) or replace blocking `synchronized` with `ReentrantLock`. |
| **Dependent subtasks in bounded pool or lock + alien call** | Parent holds sole thread blocking on child `Future.get()` (**starvation deadlock**); holding lock into callback inverts lock order. | Isolate pools / use virtual threads + `StructuredTaskScope`; use **open calls** outside locks. |
| **Node recycling in lock-free stack (ABA)** | `CAS(top, X, Y)` succeeds after `X->pop->recycle->push`, dropping `Z` and resurrecting freed `Y`. | Rely on GC fresh nodes or monotonic version stamp (`AtomicStampedReference`). |

## 10. Binary Pass/Fail Gates

- [ ] Every shared mutable field obeys one documented guard (`@GuardedBy`, `volatile` passing all 3 criteria, `Atomic*`/`LongAdder`/`VarHandle`, or concurrent collection) across **all** readers and writers.
- [ ] Zero `ThisEscape` in constructors; lazy init uses static holder / `volatile` DCL with local cache; immutable value holders mark all fields `final`.
- [ ] Zero blocking/recursive `CHM.computeIfAbsent`, zero RWLock read->write upgrades, zero `if`-guarded `wait`/`await`, zero missing `finally { lock.unlock(); }`.
- [ ] Hot counters use `LongAdder`/local accumulators; cross-thread queue indices padded (`120 B` or `@Contended`); trust-boundary inputs copied before validation.
- [ ] Production pools bounded (`ArrayBlockingQueue`/`Semaphore`, no `newFixedThreadPool`/`newCachedThreadPool`/`Timer`); virtual threads never pooled; JDK 21–23 VT paths avoid blocking inside `synchronized`.
- [ ] `InterruptedException` propagated or restored (in `finally` on retries); multi-lock paths enforce global/dynamic order + open calls; low-level JMM code passes **`jcstress`** (ARM64-safe).
