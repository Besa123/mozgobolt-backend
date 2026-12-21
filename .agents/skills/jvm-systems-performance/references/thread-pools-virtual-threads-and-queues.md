# Thread Pools, Virtual Threads, Structured Concurrency & Queues

Executor sizing, queueing physics, cooperative cancellation, Virtual Threads (JDK 21–24), `StructuredTaskScope` (JDK 25), `ScopedValue` (JDK 25), bulkhead isolation, and latency histogram separation for Kotlin/JVM servers.

## 1. Concurrency Sizing Physics & Little's Law

- **Container CPU truth:** On JDK 10+ (`-XX:+UseContainerSupport`, default `true`) and cgroups v2 (JDK 15+ / 11.0.16+ / 8u372+), `Runtime.getRuntime().availableProcessors()` respects CPU quotas and **rounds fractional limits up** to the next integer. Align container CPU/memory `requests`/`limits` with JVM `-Xmx` and watch CFS CPU throttling.
- **SMT (Hyper-Threading) scaling:** Physical cores execute 1 instruction stream/cycle and swap hardware threads only on stalls (20–40% cycles). Each hyper-thread adds ~30% capacity (`4 cores / 8 HT ≈ 5–6×` single-core, not `8×`).
- **Sizing formulas:**
  - *CPU-bound work:* $N_{\text{threads}} = N_{\text{cpu}} + 1$ (on 4 cores, 16 threads runs slower than 4 from switching and cache churn).
  - *Mixed compute + blocking wait* ($0 \le U_{\text{cpu}} \le 1$ target utilization, $W/C$ wait-to-compute ratio):
    $$N_{\text{threads}} = N_{\text{cpu}} \cdot U_{\text{cpu}} \cdot \left(1 + \frac{W}{C}\right)$$
  - *Little's Law:* $L = \lambda W$ (in-flight work = arrival rate × residence time). Under `p99` stalls, $W$ jumps `10×` → pool occupancy $L$ explodes `10×` and exhausts fixed platform pools immediately.
- **External bottleneck invariant:** Effective concurrency is capped by the **scarcest downstream resource** (e.g., 10 JDBC connections cap useful parallelism at 10). Adding threads against an already-saturated DB multiplies queue contention and tail latency (e.g., `4 → 32` threads drove latency `24 ms → 187 ms`, +885%). Queue-driven autoscaling pools amplify overload because queues cannot sense downstream saturation.
- **Amdahl's Law ceiling:** $\text{Speedup} \le \frac{1}{F + (1 - F)/N}$ (serial fraction $F = 0.20$ caps 8 CPUs at `3.33×`). Parallelism scales at most linearly and never rescues O(N²) algorithms.
- **Thread cost & stack sizing:** Platform threads default to **`1 MB` `-Xss`** on 64-bit Linux HotSpot (committed eagerly as native RAM) plus OS preemption cost (save/restore + scheduler queue + cold CPU caches; blocking triggers 2 context switches + wake). Lower to `-Xss256k` (no `=`) where call depth allows. Check `ulimit -u` / cgroup `pids.max` / `vm.max_map_count` on `unable to create new native thread` (raising `-Xmx` makes it *worse*).

## 2. `ThreadPoolExecutor`, `ForkJoinPool` & Queue Mechanics

| Factory / Construct | Queue | Core / Max / KeepAlive | Production Verdict |
|---|---|---|---|
| `newFixedThreadPool(n)` | **Unbounded** `LinkedBlockingQueue` | `n / n / 0` | **Ban** for untrusted traffic (OOM; `max` ignored) |
| `newCachedThreadPool()` | `SynchronousQueue` (cap 0) | `0 / MAX_VALUE / 60s` | **Ban** for servers (thread explosion / native OOM) |
| `newSingleThreadExecutor()` | **Unbounded** `LinkedBlockingQueue` | `1 / 1 / 0` (immutable wrapper) | OK for sequential native proxy if bounded externally |
| `newScheduledThreadPool(n)` | `DelayedWorkQueue` (relative delays) | `n / MAX_VALUE / 0` | Use instead of `Timer` (survives task exceptions) |
| Custom `ThreadPoolExecutor` | **Bounded** `ArrayBlockingQueue` | `core == max` + `prestartAllCoreThreads()` | **Preferred** platform pool; deterministic RAM & fail-fast |
| `newVirtualThreadPerTaskExecutor()` | Unpooled (per-task VT) | N/A (heap-grown stack) | **Preferred** for high-fanout blocking I/O (JDK 21+/24+) |

- **Core/Max/Queue ordering trap:** `ThreadPoolExecutor` fills `corePoolSize` first, **then queues until `workQueue` is full**, and *only then* grows toward `maximumPoolSize`. Setting `corePoolSize = 0` with a non-`SynchronousQueue` stalls execution until the queue fills — use `allowCoreThreadTimeOut(true)` instead. Shrink idle threads (10–30 min keepalive) only for extreme peak-to-mean variance (thousands of idle threads cut throughput up to 50%).
- **`BlockingQueue` variants:** `ArrayBlockingQueue` (bounded FIFO), `LinkedBlockingQueue(cap)` (explicit bound required!), `SynchronousQueue` (0-capacity direct rendezvous, dual-stack/dual-queue), `PriorityBlockingQueue` (unbounded, ordered), `DelayQueue`, `LinkedBlockingDeque` (work stealing).
- **Saturation (`RejectedExecutionHandler`) policies:**
  - `AbortPolicy` (default): throws `RejectedExecutionException` → translate to fast-fail HTTP **`429`/`503`**.
  - `CallerRunsPolicy`: executes on submitting thread, throttling accept loops and propagating backpressure to the TCP listen backlog. (Dangerous if caller is an event loop!)
  - `DiscardPolicy` / `DiscardOldestPolicy`: silent drop — **never** combine `DiscardOldestPolicy` with `PriorityBlockingQueue` (drops highest-priority task!).
  - *Blocking submitter:* no built-in policy exists; emulate with `Semaphore(poolSize + queueCap)` fronting an executor (release in `finally`, also on `RejectedExecutionException`).
- **`ForkJoinPool` & parallel streams:** Work-stealing excels on recursive divide-and-conquer and **unbalanced** tasks (`5.6 s` vs. `9.7 s` on `ThreadPoolExecutor`). On **balanced** partitionable tasks without merge overhead, `ThreadPoolExecutor` wins. Tune leaf cutoff (`~100–1,000`). `parallelStream()` uses `ForkJoinPool.commonPool()` **plus the caller thread** (`parallelism + 1`). Never run blocking I/O on `commonPool()`.
- **Lifecycle, hooks & exceptions:**
  - `execute()` uncaught exceptions reach `ThreadFactory`'s `UncaughtExceptionHandler`; `submit()` traps them in `Future.get()` (`ExecutionException`) — **never** hits UEH.
  - Pool hooks: `beforeExecute` (throwing `RuntimeException` skips task + `afterExecute`), `afterExecute` (skipped on `Error`), `terminated`.
  - Shutdown: `shutdown()` (drains queued) vs. `shutdownNow()` (interrupts running, returns unstarted) + timed `awaitTermination()`. For custom producer-consumer daemons, reserve admission atomically under a lock before `put()` outside the lock (avoids shutdown race hanging producers). FIFO poison pills require known `N_producers`/`N_consumers` and unbounded queues. In-flight interruption logs (`TrackingExecutor` `finally`) have a false-positive race on completion → require idempotent tasks.
  - Use a **single ordered JVM shutdown hook** (multiple hooks run concurrently and race). Daemon threads exit abruptly without `finally` — never use for I/O or durable state.
- **Removed/obsolete APIs:** Never use `Thread.stop()`, `stop(Throwable)`, `suspend()`, `resume()`, `runFinalizersOnExit()`, `Timer`, `finalize()` (JEP 421 deprecated for removal), or `Executors.privilegedThreadFactory()` (`SecurityManager`/`AccessControlContext` permanently disabled in JDK 24, JEP 486).

## 3. Cooperative Cancellation & Interruption Protocol

- **`Thread.interrupt()`** sets the cooperative interrupt flag; blocking JDK methods throw `InterruptedException` and **clear the flag**.
- **`interrupted()` vs. `isInterrupted()`:** Static `Thread.interrupted()` reads **and clears**; `isInterrupted()` reads without clearing.
- **Ownership rule:** Only the thread's owner (pool worker loop) may swallow an interrupt. Guest/library tasks must either **propagate `InterruptedException`** or **restore** `Thread.currentThread().interrupt()`. Uncancellable retry loops store `var interrupted = false` locally and restore **once in `finally`** (restoring inside the loop triggers infinite immediate throws).
- **Non-interruptible blocking escapes:**
  - `java.io` socket `InputStream`/`OutputStream`: override `newTaskFor` or close the underlying `Socket` to force `SocketException`.
  - `java.nio.channels.InterruptibleChannel`: `interrupt()` throws `ClosedByInterruptException` and closes; `close()` throws `AsynchronousCloseException`.
  - `Selector.select()`: call `close()` or `wakeup()`.
  - Intrinsic `synchronized` wait: non-interruptible — use `Lock.lockInterruptibly()` or timed `tryLock`.
- **Timeouts & deadlines:** Measure remaining budgets with monotonic `System.nanoTime()` (`java.util.concurrent` treats negative timeouts as `0`). Always call `future.cancel(true)` in `catch`/`finally` after `TimeoutException` or `InterruptedException` when discarding results. Never schedule an interrupt timer on a borrowed caller thread (fires later during unrelated work).

## 4. Virtual Threads (JEP 444 + JEP 491), `StructuredTaskScope` (JEP 505) & `ScopedValue` (JEP 506)

| Mechanism | JDK Status | Rule & Operational Guard |
|---|---|---|
| **Virtual Threads** (`Executors.newVirtualThreadPerTaskExecutor()`) | JDK 21 GA (**JEP 444**) | Heap-grown continuation stack chunks; cheap block/unmount on `ForkJoinPool` carriers. **NEVER pool virtual threads.** Cap scarce downstream resources (JDBC, HTTP, CPU/Argon2id) via `Semaphore` / HikariCP / rate limiters. |
| **Monitor unpinning** | JDK 24 GA (**JEP 491**) | Removes `synchronized` carrier-thread pinning when blocking inside monitors (JDK 21–23 **pinned** carriers → use `ReentrantLock` around blocking calls on JDK 21–23). **Native/JNI frames still pin** carriers — audit via `-Djdk.tracePinnedThreads=full` (JDK 21–23) or JFR `jdk.VirtualThreadPinned`. |
| **`StructuredTaskScope`** (`open(Joiner)`) | JDK 25 5th Preview (**JEP 505**) | Lexical `try`-with-resources scoping for subtask lifetimes, fan-out error cancellation, and hierarchical thread dumps (`jcmd <pid> Thread.dump_to_file -format=json`). Prefer over manual `ExecutorService` + `Future` fan-out. |
| **`ScopedValue<T>`** | JDK 25 GA (**JEP 506**) | Immutable, dynamically bounded (`ScopedValue.where(KEY, v).call(...)`), safely inherited by virtual-thread subtasks (`orElse(null)` disallowed in JDK 25). Zero per-thread copy overhead and automatic scope cleanup. |
| **`ThreadLocal<T>`** | Legacy mutable per-thread | Reserve strictly for rare mutable per-thread caches (`ByteBuffer` slices, `MessageDigest`). Always clear in `try/finally { tl.remove(); }` — pooled threads leak across requests; millions of VTs + `InheritableThreadLocal` blow heap. |

- **Virtual-thread caveats:** Virtual threads are always daemon threads and ignore `setPriority`. Avoid CPU-bound floods on VTs (use bounded platform pool / `Dispatchers.Default`). Still bound OS file descriptors (`LimitNOFILE`) and downstream connection pools — removing thread caps shifts saturation directly to DB/NIC/FD limits.

## 5. Bulkhead Isolation & Subsystem Boundaries

- **Starvation deadlock rule:** Never submit dependent subtasks to the same bounded/single-threaded pool and block on their `Future.get()`. Separate outer coordinator and inner leaf pools (or use unpooled VTs / `StructuredTaskScope` / coroutines).
- **Bulkheading tiers:** Isolate unrelated workloads (interactive reads vs. batch jobs vs. slow external APIs vs. admin/health endpoints) in separate bounded pools/semaphores so one slow peer cannot stall unrelated routes.
- **Native/single-thread isolation:** Wrap non-thread-safe native libraries behind a dedicated `newSingleThreadExecutor` + proxy.
- **Broker client threading:** One shared broker `Connection` per JVM + per-thread/coroutine non-thread-safe `Session` (vs. thread-safe `KafkaProducer`). Prefer **Event-Driven Consumers** (no idle polling threads) or a **Message Dispatcher** with bounded workers; use non-blocking async **Scatter-Gather** instead of sync blocking fan-out.
- **Single-threaded loops vs. locks:** On ultra-low-latency hot paths, a single-threaded CPU-pinned event loop eliminates context switches, mutexes, and cache invalidation (queueing/offloading blocking disk/DB I/O away from the loop).

## 6. Splitting `queue_time` vs. `processing_time`

- Instrument every executor, semaphore, connection pool, and coroutine dispatcher with **two separate histograms** — never one blended total latency metric:
  - **`queue_time`:** `start_exec_ns - submit_ns` (measures saturation, pool starvation, burst queuing, downstream backpressure).
  - **`processing_time`:** `finish_ns - start_exec_ns` (measures code, I/O, lock-hold, GC, and dependency service time).
- **Diagnostic matrix:** High `queue_time` + flat `processing_time` → pool/DB cap too small, burst traffic, or carrier pinning (check JFR). Flat `queue_time` + rising `processing_time` → downstream slowdown, lock contention, GC, or cold cache. Both rising → Little's Law runaway / metastable overload → shed load (`429`/`503`), do **not** add threads to a saturated DB.
- **Tail-latency non-composability:** Sequential calls multiply tail risk (`1 - (1 - 0.01)^k`: 10 sequential calls hit ~9.6% chance of `>= 1` `p99` stall). Fan out independent calls concurrently with explicit remaining-budget deadlines; record histograms with HdrHistogram / cycle-time pacing to avoid Coordinated Omission.

## 7. Temptation → Failure Trace → Sound Fix

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| `Executors.newFixedThreadPool(16)` for HTTP tasks | Unbounded `LinkedBlockingQueue` absorbs burst → requests pile up past client timeouts, heap balloons to OOM, GC stalls compound delay. | Custom `ThreadPoolExecutor(16, 16, 0, s, ArrayBlockingQueue(cap), AbortPolicy)` → reject overflow as `429`/`503`. |
| Raising worker pool `32 → 256` against slow DB | DB saturates at 16 active queries → extra workers queue on `ProcArray`/locks → latency jumps `24 → 187 ms` and CPU wastes on context switches. | Keep DB pool tight; cap ingress concurrency below DB knee via `Semaphore`/pool bound; fix SQL/RTT first. |
| Submitting child `Future`s to caller's bounded pool | `N` parent tasks fill pool and block on `child.get()` → children sit in queue behind blocked parents → permanent **starvation deadlock**. | Separate leaf pool, `StructuredTaskScope`, unpooled virtual threads, or coroutine `async`/`awaitAll`. |
| Pooling virtual threads in `ThreadPoolExecutor(100)` | Defeats JEP 444 lightweight thread-per-task model, introduces head-of-line queuing, and breaks task isolation (stale `ThreadLocal`s). | Unpooled `newVirtualThreadPerTaskExecutor()` + `Semaphore(maxConcurrency)` on scarce downstream resources. |
| Blocking inside `synchronized` on JDK 21 virtual threads | Monitor pins carrier OS thread → enough blocked VTs exhaust `ForkJoinPool` carriers → unrelated VTs starve. | Upgrade to **JDK 24+ (JEP 491)** or replace `synchronized` around blocking calls with `ReentrantLock` on JDK 21–23. |
| `InheritableThreadLocal` / unremoved `ThreadLocal` | Pool thread carries tenant A's context into tenant B's request (**data leak**) or retains large graphs permanently (**heap leak**); VT children copy maps. | Use **`ScopedValue`** (JDK 25+) for immutable downward context; keep `ThreadLocal` only with `try/finally { tl.remove(); }`. |
| Swallowing `InterruptedException` or restoring inside retry loop | Swallowing drops shutdown/cancel signal. Calling `interrupt()` inside `while` causes next blocking call to throw forever (**busy loop**). | Propagate `InterruptedException`, or store boolean and call `Thread.currentThread().interrupt()` **once in `finally`**. |
| `DiscardOldestPolicy` on `PriorityBlockingQueue` | Queue fills → executor pops head of priority heap → silently discards the **highest-priority** task. | Use `AbortPolicy` + explicit load shedding, or custom priority-aware rejection handler. |
| Single `request_duration` timer hiding queue buildup | Blended histogram looks "CPU-bound" when 90% of latency is executor/pool queueing → engineers optimize wrong code. | Emit separate `queue_time` and `processing_time` histograms per pool/semaphore/DB pool. |
| Raising `-Xmx` on `unable to create new native thread` | Failure comes from `pids.max`/`ulimit -u`/native stack RAM; larger `-Xmx` shrinks native headroom and kills JVM sooner. | Check `pids.max`, `ulimit -u`, thread count, `-Xss256k`; migrate high-fanout blocking I/O to virtual threads. |
| Default `resilience4j-kotlin` (`2.4`) decorators | `Retry` retries `CancellationException`/inner `withTimeout` with **fixed 500 ms wait (no jitter)**; `Bulkhead` (`maxWaitDuration>0`) blocks `Dispatchers.IO` and **leaks permits on cancel**; raw `withTimeout` won't trip `CircuitBreaker`; `RateLimiter` leaks permits on cancel (`limitRefreshPeriod=500ns`!). | Wrap `TimeLimiter` **inside** `CircuitBreaker` (converts to plain `TimeoutException`); ignore `CancellationException` in `Retry` + add capped jittered backoff; keep `Bulkhead` `maxWaitDuration=0` or use `Semaphore.withPermit`. |

## 8. Review Checklist
- [ ] Every platform executor uses bounded `ArrayBlockingQueue` (or `Semaphore`), `core == max`, `prestartAllCoreThreads()`, named `ThreadFactory`, UEH, explicit `429`/`503` rejection, and `shutdown()` + `awaitTermination()`.
- [ ] Dependent tasks never share one bounded pool; virtual threads are never pooled and scarce downstream pools are `Semaphore`-gated.
- [ ] JDK 21–23 VT paths avoid blocking inside `synchronized` (or run JDK 24+ JEP 491); `ScopedValue` used for immutable context (or `ThreadLocal.remove()` in `finally`).
- [ ] `InterruptedException` is propagated or restored once in `finally`; discarded timed `Future`s call `cancel(true)`; deadlines use `System.nanoTime()`.
- [ ] `queue_time` and `processing_time` histograms are exported separately for every pool, queue, and DB connection pool.
