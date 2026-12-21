# Kotlin Coroutines Server Runtime

CPS, structured concurrency, `Job`/`SupervisorJob`, cancellation, dispatchers, `MDCContext`, `NonCancellable`, `Mutex`/`Semaphore`, `Channel`/`Flow`/`StateFlow`/`SharedFlow`, `select`, `runTest`, and VT interop (Kotlin 2.x K2, `kotlinx.coroutines` 1.8–1.11, JDK 21–25).

## 1. CPS State Machine & Suspension Cost

- **Compilation model:** Every `suspend fun f(a: A): R` compiles to `fun f(a: A, cont: Continuation<*>): Any?`, returning either `R` synchronously (zero suspend overhead) or the `COROUTINE_SUSPENDED` sentinel (unwinding frames and freeing the thread).
- **Heap frame & state machine:** `N` suspension points yield `N + 1` integer `label` states (`label` incremented before each suspend). Locals live across suspension points become fields on the generated `ContinuationImpl`. `BaseContinuationImpl.resumeWith` loops iteratively when `completion is BaseContinuationImpl` (prevents `StackOverflowError`, shortens traces, fires `DebugProbesKt` hooks). K2 preserves this ABI with stricter internal visibility.
- **Cost & blocking rules:** One continuation object per suspended call is cheaper than callbacks/RxJava. **Non-blocking I/O does not remove logical workflow blocking or timeout needs** — still enforce `withTimeout` / `withTimeoutOrNull` deadlines.
- **Callback bridging:** Always use `suspendCancellableCoroutine` + `cont.invokeOnCancellation { call.cancel() }` (never bare `suspendCoroutine` in prod). Streams use `callbackFlow { ... awaitClose { unregister() } }` — omitting `awaitClose` throws `IllegalStateException` at runtime.
- **`sequence { ... }` trap:** `@RestrictsSuspension` forbids async suspension, and `Sequence.iterator()` is non-suspending — blocking I/O or `Thread.sleep` inside `sequence` pins the carrier thread. Use cold `Flow` for I/O streams.
- **Debug & CPU:** `DebugProbes` (unshaded ByteBuddy `1.10+`; `AgentPremain` moved to `kotlinx.coroutines.debug.internal.AgentPremain`) is **JVM/test-only**. `enableCreationStackTraces` defaults `false` (JUnit `CoroutinesTimeout.seconds(...)` still defaults `true`). Prod uses `CoroutineName`, named `limitedParallelism(n, name)`, `MDCContext`, JFR, `async-profiler`.

## 2. Structured Concurrency, `Job` Hierarchy & Scope Functions

- **Four pillars:** (1) children inherit `CoroutineContext` (except `Job`); (2) parent suspends (`Completing`) until all children finish; (3) cancelling parent cancels all children; (4) uncaught non-`CancellationException` cancels parent + siblings and propagates upward (unless isolated by `SupervisorJob` / `supervisorScope`).
- **`Job` states:** `New` (`LAZY`) → `Active` (`isActive=true`) → `Completing` (waiting children) → `Completed`; or `Cancelling` (`isCancelled=true`, cleanup running) → `Cancelled`.
- **Unique non-inheritance rule:** `Job` is the **only** `CoroutineContext.Element` not inherited as-is — every builder creates a fresh `Job` whose **parent** is `(parentContext + childContext)[Job]`.
- **Builders vs. scope functions:**

| Construct | Kind | Context Source | Exception Flow |
|---|---|---|---|
| `launch` / `async` / `produce` | `CoroutineScope` ext | Receiver `scope` | Async via `Job` to parent (`async` stores in `Deferred`) |
| `coroutineScope` / `supervisorScope` / `withContext` / `withTimeout` | Top-level `suspend` | Caller continuation | Rethrown synchronously to caller |
| `runBlocking` | Root blocking bridge | Current thread event loop | Rethrown synchronously; **reserve for `main`/tests/Java edge** |

- **`SupervisorJob` vs. `supervisorScope`:**
  - `supervisorScope { ... }`: preserves downward cancellation from caller while isolating sibling failures. Note `deferred.await()` on a failed `async` child **still rethrows synchronously** (wrap in `try/catch`).
  - `CoroutineScope(SupervisorJob() + dispatcher + handler)`: injects a component-owned scope for independent side effects (e.g., analytics/outbox) using **composition over inheritance** (prevents callers cancelling the component). `SupervisorJob(parent)` propagates downward cancellation, **but manual `CompletableJob`s never auto-complete** — call `scope.cancel()` on shutdown (`cancelChildren()` stops active tasks while keeping scope alive).
  - **`CoroutineExceptionHandler`:** Fires on uncaught exceptions from **any `launch` with no propagation path** — root `launch`, `GlobalScope.launch`, and direct child `launch`es of `SupervisorJob`/`supervisorScope`. Never stops propagation, ignored on non-supervised child coroutines, and **never invoked for `async`** (even root `async`).
- **3-layer server boundary:**
  1. *Adapters:* `suspendCancellableCoroutine` / `callbackFlow` / `withContext(ioBulkhead)`.
  2. *Domain:* `suspend` functions (single result) or **non-`suspend`** functions returning cold `Flow<T>` (never accept `CoroutineScope` param; never `GlobalScope`). Parallelize with `coroutineScope { items.map { async { ... } }.awaitAll() }` (fail-fast cancellation, unlike `.map { it.await() }`). Use `withContext(ctx)` instead of `async(ctx) { ... }.await()`.
  3. *API / Entry:* Ktor `suspend` handlers (request-scoped) or injected supervised scopes with explicit shutdown.
- **Exhaustive event dispatch:** Replace reflective/dynamic runtime event dispatch (`((dynamic)state).apply(...)`) with zero-overhead compile-time exhaustive **`sealed interface` + `when`** expressions.

## 3. Cancellation, `runCatching` Trap & `NonCancellable`

- **Cooperative cancellation:** `cancel()` sets `Cancelling` and throws `CancellationException` at the **next suspension point**. Always `cancelAndJoin()` before assuming cleanup finished. Insert `ensureActive()` (cheap check), `isActive`, or `yield()` (fairness + re-dispatch) inside tight CPU loops.
- **`CancellationException` rethrow rule:** `CancellationException` (and `TimeoutCancellationException`) cancels only the throwing coroutine and descendants — never propagates upward. Broad `catch (e: Exception)`, `catch (e: Throwable)`, retry loops, and **`kotlin.runCatching`** swallow it, spawning zombie coroutines. **Always** write `if (e is CancellationException) throw e` or use `runSuspendCatching`. Note: awaiting a cancelled external `Deferred` throws `CancellationException` into `launch` — check `isActive`/`ensureActive()` inside catch when awaiting external `Deferred`s.
- **`NonCancellable` discipline:** In `finally`, `Job` is `Cancelling` (`isActive == false`), so suspending calls throw `CancellationException`; child `launch`es still attach, get cancelled immediately (`ATOMIC`/`UNDISPATCHED` still run), and delay parent finalization. Wrap essential cleanup strictly as:
  `withContext(NonCancellable) { withTimeout(cleanupBudgetMs) { ... } }`
  **Never** pass `NonCancellable` to `launch(NonCancellable)` or `async(NonCancellable)` (severs parent–child link and leaks; `1.11` adds `WARNING` lints for direct `Job`/`NonCancellable` args, though `Job() + ctx` and `withContext(SupervisorJob())` still bypass lint). Avoid `withContext(NonCancellable + Dispatchers.Default)` (hits prompt-cancellation on return) — nest `withContext(NonCancellable) { withContext(Dispatchers.Default) { ... } }` and wrap any child `launch` in an inner `coroutineScope`.
- **Retry recipes:** `suspend inline fun`, rethrow `CancellationException`, cap backoff with `minOf(maxMs, base * factor)` (not `maxOf`), add Full Jitter, exclude HTTP `4xx`, chain prior errors via `addSuppressed`.

## 4. Dispatchers, Bulkheads, `MDCContext` & Virtual Threads Interop

| Dispatcher | Backing Pool / Default Size | Use Case & Trap |
|---|---|---|
| `Dispatchers.Default` | Shared platform, `max(2, cores)` | CPU-bound work. **Never** run blocking I/O here (starves `#cores`). |
| `Dispatchers.IO` | Elastic shared with `Default`, `max(64, cores)` (`kotlinx.coroutines.io.parallelism`) | Default blocking I/O (lazy-init since `1.9`). Total active threads can reach `max(2, cores) + max(64, cores)` **plus** independent `limitedParallelism` views. One slow subsystem can exhaust shared 64 threads! |
| `Dispatchers.IO.limitedParallelism(N, name)` | **Independent** elastic bulkhead view (stable `1.9`, optional `name`) | **Preferred** bulkhead for JDBC, JWT verify, Argon2id, slow SDKs. Bypasses `IO`'s 64-permit budget for **every** `N < MAX_POOL_SIZE` (up to `max(2, cores) + 64 + N` threads). `NamedDispatcher` lacks `equals`/`hashCode` — reuse one singleton instance to avoid slow-path `withContext` dispatches. |
| `Dispatchers.Unconfined` | Caller thread → resuming thread | Cheapest dispatch; **unsafe** on event loops/blocking code. |
| `ExecutorService.asCoroutineDispatcher()` | Custom / Virtual-thread pool | Implements `AutoCloseable` (`1.9+`) — **must call `.close()`** on shutdown. Prefer `limitedParallelism` for platform pools; `newSingleThreadContext` / `newFixedThreadPoolContext` are `@DelicateCoroutinesApi`. |
| `Executors.newVirtualThreadPerTaskExecutor().asCoroutineDispatcher()` | Unpooled Virtual Threads (JDK 21 JEP 444) | `Dispatchers.IO` is **NOT** virtual threads in `kotlinx.coroutines` 1.8–1.11! Opt in explicitly for massive legacy blocking I/O; close executor; guard JDK 21 `synchronized` pinning (**JDK 24 JEP 491** unpins); still bound HikariCP/OS FDs/`Semaphore`s. |

- **`CoroutineContext` algebra:** `defaultContext + parentContext + childContext` (right wins). Use **`currentCoroutineContext()`** inside nested scopes. **`1.11`:** `CoroutineDispatcher.Key` / `ExecutorCoroutineDispatcher.Key` warn (`ERROR` in `1.12`) → use `ctx[ContinuationInterceptor] as? CoroutineDispatcher`.
- **SLF4J `MDCContext`:** Snapshots MDC at creation (no defensive copy for explicit map!) and restores per hop. `MDCContext(null)` calls **`MDC.clear()`** on entry; not `CopyableThreadContextElement`; no outward propagation. Direct `MDC.put` inside `suspend` is wiped on resume — wrap in `withContext(MDCContext())`. `>= 2` `ThreadContextElement`s leave the fast path.

## 5. Shared Mutable State

1. **Atomics:** `java.util.concurrent.atomic.*` (`getAndUpdate` CAS; `set(get() + 1)` is NOT atomic!). Kotlin 2.1.20+ adds multiplatform `kotlin.concurrent.atomics` (`@ExperimentalAtomicApi`, `.asJavaAtomic()` / `.asKotlinAtomic()`).
2. **Fine-grained single-thread confinement (`limitedParallelism(1)`):** Preferred general choice — wraps only mutation in `withContext(single)` while keeping I/O parallel; yields the thread across suspension points.
3. **`Mutex.withLock`:** Suspending, **non-reentrant** (nested `withLock` self-deadlocks forever!), FIFO-fair, and **stays held across suspension points** (`5 × delay(1s)` serializes to `~5 s`). Keep critical sections tiny and non-suspending; never call bare `lock()`/`unlock()` (`unlock(null)` bypasses owner check; `Mutex.onLock` is deprecated; `Mutex` cannot be cast to `Semaphore` in `1.9+`).
4. **`Semaphore(permits).withPermit`:** Concurrency/rate bulkhead, **not** mutual exclusion when `permits > 1`.
5. **JMM-safe `suspendLazy`:** Mark cache/initializer `@Volatile` (or `AtomicReference` sentinel) before double-checked `mutex.withLock` (plain reads outside mutex race under JMM).
6. **Avoid `synchronized` in coroutines:** Blocks OS threads (`suspend` forbidden inside) and pins JDK 21–23 virtual-thread carriers (unpinned in JDK 24 JEP 491).

## 6. `Channel`, `select`, `Flow`, `SharedFlow` & `StateFlow`

- **`Channel<E>` (single-delivery hot primitive):**
  - `RENDEZVOUS` (`0`, default: `trySend`/`tryReceive` fail unless peer already waits), `BUFFERED` (default `64`, `kotlinx.coroutines.channels.defaultBuffer`), `UNLIMITED` (**OOM risk** — ban on untrusted producers), `CONFLATED` (cap `1`, `DROP_OLDEST`).
  - `BufferOverflow`: `SUSPEND` (default), `DROP_OLDEST`, `DROP_LATEST` (non-`SUSPEND` collapses `RENDEZVOUS`/`BUFFERED` to capacity **`1`**; `UNLIMITED` ignores `onBufferOverflow`).
  - Prefer `produce { ... }` for auto-close on failure/cancel. Always pass **`onUndeliveredElement = { it.close() }`** for closeable items — note **`trySend()` skips `onUndeliveredElement`**, so callers must close rejected items themselves.
  - **Fan-out rule:** Iterate shared channels with **`for (msg in channel)`**, **never** `consumeEach` or `ReceiveChannel.consumeTo` (`1.11`, cancels channel on exit/error, starving siblings). `hasNext()` is idempotent (`1.9+`).
- **`select` (1.7.0 rewrite):** Lock-free 3-phase (`REGISTRATION`/`WAITING`/`COMPLETION`, non-linearizable) sharing the `Waiter`/`Segment` cancellation hook with `Mutex`/`Semaphore`, **biased to the first clause** (`selectUnbiased` is **stable**; only `onTimeout` is `@ExperimentalCoroutinesApi`). In races (`raceOf`), wrap `async` racers in `coroutineScope` and call **`coroutineContext.job.cancelChildren()`** in the winning `onAwait` branch.
- **Cold `Flow<T>`:** Runs per terminal `collect` on collector's coroutine (no extra coroutines unless `channelFlow`, `buffer`, `flowOn`, `merge`, `flatMapMerge`).
  - Keep mutable state strictly **inside** `flow { ... }` (hoisted state races across concurrent collectors).
  - **`flowOn(ctx)`** and **`catch { ... }`** act **strictly upstream**. Move fallible collect logic into `.onEach { ... }.catch { ... }.collect()`. `onCompletion` runs on success, error, *and* cancellation.
  - `merge` (concurrent), `zip` (stops on first completion), `combine` (latest after both emit; stops when both complete), `flatMapConcat` (seq), `flatMapMerge(concurrency = 16)` (`kotlinx.coroutines.flow.defaultConcurrency`), `flatMapLatest` (cancels prior inner).
- **Hot `SharedFlow` vs. `StateFlow`:**
  - `SharedFlow` (`replay`, `extraBufferCapacity`, `onBufferOverflow`, `subscriptionCount`): broadcast events; registers subscriber before first suspend (`1.8+`); simultaneous subscriber+emitter cancel fixed in `1.11`. With **zero subscribers**, `extraBufferCapacity`/`DROP_LATEST` are disabled (acts like `DROP_OLDEST` of size `replay`). `SharedFlow.asFlow()` (`1.11`, `@ExperimentalCoroutinesApi`) prevents downcasting.
  - `StateFlow` (`replay = 1`, `value`, `update`/`compareAndSet`): **inherently conflated** (`equals` skips equal writes) — never use for discrete events. `StateFlow.onSubscription` (`1.11`) preserves `StateFlow<T>`. New `1.9–1.11` operators: `chunked` (`@ExperimentalCoroutinesApi`), `any`/`all`/`none`, `associate*`/`groupBy*` (no `Flow.toMap`!). `flowOn` `ThreadContextElement` (`1.11`) and `stateIn` empty/cancelled hang (`1.10.2`) fixed.
  - **Server `shareIn`/`stateIn`:** `Eagerly`/`Lazily` leak dynamic upstreams; `WhileSubscribed(0)` thrashes on reconnects. Use **`WhileSubscribed(stopTimeoutMillis = 5_000, replayExpirationMillis = ...)`** with bounded key eviction (ref-count/TTL/LRU) and explicit overflow policies.
- **Cross-language interop:** `kotlinx-coroutines-reactive`/`reactor`/`rx3`, `scope.future` (`CompletableFuture`), `BuildersKt.runBlocking(EmptyCoroutineContext.INSTANCE, ...)`, or manual `@JvmName` blocking wrappers. **Do not** use `kotlin-jvm-blocking-bridge` on Kotlin 2.x (K2).

## 7. Deterministic Virtual-Time Testing (`kotlinx-coroutines-test`)

- Stable: `runTest(timeout = 60.seconds)` (default changed `10s -> 60s` in `1.8.0`, JVM override `-Dkotlinx.coroutines.test.default_timeout`), `TestScope`, **`backgroundScope`** (mandatory for infinite collectors / hot `SharedFlow`/`StateFlow`/`shareIn` so `runTest` terminates), `StandardTestDispatcher`, `TestCoroutineScheduler`. Legacy `dispatchTimeoutMs` overloads are `DeprecationLevel.ERROR` in `1.11.0`.
- `@ExperimentalCoroutinesApi`: `UnconfinedTestDispatcher`, `currentTime`, `runCurrent()`, `advanceTimeBy(ms)` [does **not** run tasks *at* exact target timestamp without `runCurrent()`], `advanceUntilIdle()`.
- Inject `CoroutineDispatcher` / `CoroutineContext` into services (hardcoded `Dispatchers.IO` bypasses virtual time). Override `Dispatchers.Main` via `setMain`/`resetMain` if needed. Assert `currentTime to value` pairs instead of plain `.toList()`; test `shareIn(WhileSubscribed)` ref-counting via `onStart`/`onCompletion`.

## 8. Temptation → Failure Trace → Sound Fix

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| `launch(Job())` / `withContext(SupervisorJob())` | `Job` is parent-only: `launch(Job())` severs caller cancellation (`1.11` warns); `withContext(SupervisorJob())` creates a regular inner `Job` **and** severs caller cancellation (siblings still cancel/rethrow). | Omit `Job()` on child builders; use `supervisorScope { ... }`; reserve `SupervisorJob()` for `CoroutineScope(...)`. |
| `try { launch { fail() } } catch (e: Throwable)` | `launch` returns immediately; async failure bypasses `try/catch` and crashes parent scope. | Catch inside `launch`, wrap in `coroutineScope`, or set `CoroutineExceptionHandler` on root `SupervisorJob` scope. |
| `val j = Job(); launch(j) { }; j.join()` | Factory `Job()` stays `Active` after children finish → `join()` hangs forever. | Call `j.complete()` before `join()`, or use `coroutineScope { ... }`. |
| `runCatching { suspendOp() }` / broad `catch` | Swallows `CancellationException` → zombie coroutines, hung retries, resource leaks on cancel/shutdown. | Rethrow `CancellationException` or use `runSuspendCatching`. |
| `launch(NonCancellable)` or unbounded `finally` cleanup | `launch(NonCancellable)` leaks permanently; unbounded remote rollback inside `withContext(NonCancellable)` hangs shutdown storms. | `withContext(NonCancellable) { withTimeout(...) { ... } }` strictly in `finally`. |
| `MDC.put("k", "v")` inside `suspend` with `MDCContext` | Mutates thread-local only; next resume restores old snapshot and silently wipes `"k"`. | Re-capture via `withContext(MDCContext())` or use explicit params / custom `CoroutineContext.Element`. |
| Reentrant `mutex.withLock` or `suspend` I/O inside lock | Nested `withLock` self-deadlocks permanently; `delay`/I/O serializes every caller. | Fine-grained `withContext(limitedParallelism(1))` or non-suspending tiny `withLock`. |
| `consumeEach` on fan-out `Channel` | First exiting worker cancels channel → sibling workers die and drop buffered items. | Iterate with `for (msg in channel)`; attach `onUndeliveredElement` for closeables. |
| `catch { }` placed before `collect { throw() }` | `catch` intercepts upstream only → exception in `collect` escapes unhandled. | Put fallible work in `.onEach { ... }.catch { ... }.collect()`. |
| `StateFlow` for discrete events / `WhileSubscribed(0)` | `StateFlow` silently drops intermediate values; `WhileSubscribed(0)` thrashes server upstreams on reconnect. | `SharedFlow`/`Channel` for discrete events; `WhileSubscribed(5_000)` + bounded key eviction. |
| `suspend fun stream(): Flow<T>` | Setup I/O runs eagerly at call time instead of lazily per `collect()`, caching stale state. | Non-`suspend` returning cold `Flow<T>`; move setup inside `flow { ... }`. |
| `select` race without `cancelChildren()` | Fast winner returns in `1 s`, `coroutineScope` awaits `100 s` loser → caller stalls `100 s`. | Call `coroutineContext.job.cancelChildren()` in winning `onAwait` branch. |

## 9. Review Checklist
- [ ] Zero `GlobalScope`, `withContext(SupervisorJob())`, `launch(NonCancellable)`, `CoroutineScope` params on `suspend` fns, or `kotlin-jvm-blocking-bridge` on K2.
- [ ] Blocking calls wrapped in injected named `Dispatchers.IO.limitedParallelism(N, name)` (or closed VT executor with JEP 491/Semaphore caps); CPU loops call `ensureActive()`/`yield()`.
- [ ] All broad catches/retries rethrow `CancellationException` (`runSuspendCatching`); `MDC.put` refreshed via `withContext(MDCContext())`.
- [ ] `Channel`s bound buffers, attach `onUndeliveredElement` for closeables, and fan out via `for`; `callbackFlow` ends with `awaitClose`.
- [ ] Server `shareIn`/`stateIn` uses non-zero `stopTimeoutMillis`, bounded key eviction, and explicit overflow policy; `runTest` uses `backgroundScope` + injected dispatchers.
