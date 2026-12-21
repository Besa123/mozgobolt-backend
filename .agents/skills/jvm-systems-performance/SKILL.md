---
name: jvm-systems-performance
description: >-
  Design, implement, and audit JVM, concurrency, caching, and Linux systems
  performance on Kotlin/JVM, Ktor, Exposed, PostgreSQL 18, Valkey/Redis, and
  Linux. Use for JMH, JIT, G1/ZGC/Shenandoah, heap/NMT, JMM/locks, thread
  pools, virtual threads (JEP 444/491), StructuredTaskScope, ScopedValue,
  coroutines/Flow, Valkey/Redis caching/locks/Streams/Cluster, RTT/pools,
  Netty/io_uring, or crypto/codec speed. Not for PG SQL/VACUUM, Kafka EOS,
  REST APIs, or JWT/KMS.
---

# JVM, Concurrency, Caching & Systems Performance

Principal spec for latency, throughput, tail stability, concurrency safety, caching, and Linux/JVM efficiency on Kotlin 2.x/JVM (JDK 17/21/25), Ktor, Netty, Exposed, PostgreSQL 18, Valkey 8/Redis 7–8, and Linux containers.

## Activate When
- **Measurement & Linux:** latency vs. throughput, Coordinated Omission, USE/RED, SMT/NUMA/false sharing, RAM/swap/cgroups v2/THP, disk/SSD, TCP/BDP, `perf`/eBPF/JFR/`async-profiler`/flame graphs.
- **JVM runtime:** JMH, Tiered C1/C2 JIT, Code Cache, deopt, inlining, CDS/Leyden AOT, G1/Gen ZGC/Shenandoah, `-Xmx`/Compressed Oops, heap leaks/MAT, NMT/`glibc`/direct buffers.
- **Concurrency & coroutines:** JMM, safe publication, `VarHandle`/`LongAdder`/`StampedLock`, AQS, `jcstress`, pools/Little's Law/queues, Virtual Threads (JEP 444/491), JEP 505/506, CPS, `Job`/`SupervisorJob`, `CancellationException`, `limitedParallelism`, `MDCContext`, `NonCancellable`, `Mutex`/`Channel`/`Flow`/`StateFlow`/`SharedFlow`, `runTest`.
- **Caching, Valkey & I/O/crypto:** event loop, `listpack`, pipelining, RDB/MP-AOF/CoW 2× RAM, `UNLINK`/`SCAN`, ACL/TLS, `maxmemory-policy`, `XFetch`/singleflight/Caffeine W-TinyLFU, Bloom/CMS/HLL, locks+fencing, Streams/Sharded Pub/Sub, Functions, Cluster `{hash_tag}`, `PSYNC2`; DB RTT, HikariCP/PgBouncer, `pgjdbc`/`LISTEN`, Netty/`io_uring`, `RE2`, crypto/LangSec/codecs/RGBA/logging.

Siblings: `postgres-sql-and-query-craft`/`postgres-internals-and-ops`, `event-streaming-and-kafka`, `api-and-protocol-design`, `backend-security`/`threat-modeling-and-assurance`, `network-and-transport-protocols`, `scaling-infra-and-resilience`, `observability-and-sre`, `distributed-correctness`, `testing-craft`.

## Tie-Breaker Order
1. **Correctness & constant-time security > speed.** Never drop sync, fencing tokens, cancellation rethrows, copy-in validation, or constant-time crypto for speed.
2. **Algorithmic & RTT fixes > micro-tuning.** Fix O(N²) loops, N+1 hops, lock contention, and unbounded queues before JIT/GC/codec flags.
3. **Measured steady-state evidence > intuition.** Profile off-safepoint (`async-profiler`/JFR/`perf`); benchmark warmed with cycle-time pacing and t-tests.
4. **Tail stability & bounded resources > mean ops/s.** Enforce bounded heaps/queues/pools, `si`/`so == 0`, 2× Valkey CoW RAM, and `p99` budgets.
5. **Simplicity > exotic lock-free/off-heap tricks.** Default to immutable holders, `synchronized` (JDK 24+), `limitedParallelism(1)`, and pooled clients.

## Pre-Work Algorithm

### Design / Implement
1. Budget end-to-end latency (DNS/proxy/app/cache/DB); separate latency from throughput; split `queue_time` vs. `processing_time`.
2. Cut RTTs and waste first: set-based SQL, JDBC batching, pipelining, local aggregation, singleton `ObjectMapper`/`HttpClient`, `RE2`.
3. Bound runtime: cgroup v2 headroom, `-Xmx <= 31g` or `>= 38g`, `ArrayBlockingQueue`/`Semaphore`, named `Dispatchers.IO.limitedParallelism`, HikariCP+PgBouncer, Valkey `<= 50–65%` RAM.
4. Pick clean primitives: structured concurrency (`coroutineScope`/`supervisorScope`/`StructuredTaskScope`), safe publication, `finally` unlock/close, fencing tokens on TTL leases.
5. Harden caches (jitter, `XFetch`/singleflight, stale-while-error, Caffeine W-TinyLFU + Valkey) and verify with JMH, `jcstress`, cycle-time load tests, and cache-off drills.

### Audit / Review
1. Hunt concurrency bugs: unsynced shared state, `this` escape, `runCatching` swallowing `CancellationException`, `withContext(SupervisorJob())`, `GlobalScope`, `launch(NonCancellable)`, blocking on `Default`/event loops, JDK 21 `synchronized` VT pinning, `MDC.put` drift.
2. Hunt leaks/bounds: `newFixedThreadPool`/`newCachedThreadPool`, `Channel.UNLIMITED`, unbounded maps/`SharedFlow`/`SoftReference`, `Cleaner` capturing `this`, unclosed `Inflater`/`Deflater`, per-call `ObjectMapper`, loop `s += x`, `autoCommit=true` bulk writes, double statement cache, `LISTEN` in HikariCP.
3. Hunt Valkey hazards: `KEYS *`, big `DEL`, hot `WATCH`, bare `DEL` unlock, `TTL` truthiness, `BLPOP` in `MULTI`, unbounded Lua, undeclared Cluster keys, `listpack` cliffs, `appendfsync always`, `< 2×` CoW RAM, missing `maxmemory-policy`/ACLs/TLS, global Pub/Sub OOM.
4. Hunt perf/security traps: missing `Blackhole`/warmup, Coordinated Omission, safepoint-only CPU profiles, `-Xmx 32–37g`, `si`/`so > 0`, missing `MALLOC_ARENA_MAX`, OLTP `jit = on`, backtracking regex ReDoS, mutable zero-copy validation, unchunked MRAE, `Thread.sleep` masks.

## Binary Gates (Must Pass)

- [ ] **Measurement:** `>= 5` warmed forks, Student's t-test, cycle-time pacing, `Blackhole`, `p90`/`p95`/`p99` + throughput, `async-profiler`/JFR cross-check.
- [ ] **JVM & memory:** Cgroup v2 JDK (`17`/`21`/`25`), `*RAMPercentage`, `>= 0.5–1 GB` non-heap headroom, `si`/`so == 0`, `-Xmx <= 31g` or `>= 38g`, `-Xlog:gc*` + `HeapDumpOnOutOfMemoryError`, `MALLOC_ARENA_MAX=2|4`, no `CodeCache is full`/steady `Pause Full`.
- [ ] **Locks & pools:** Consistent `@GuardedBy`/final/volatile/atomic/lock guard; single lock or immutable holder for joint invariants; `lock()` -> immediate `try/finally unlock()`; `while (!pred()) wait/await`; open calls + lock order; interrupt propagate/restore; executor `shutdown` + `awaitTermination`.
- [ ] **VTs & coroutines:** Unpooled VTs + `Semaphore` (JDK 24+ JEP 491 or `ReentrantLock` on 21–23); `ScopedValue` over `ThreadLocal` leaks; named `IO.limitedParallelism`; `runSuspendCatching`; `NonCancellable`+`withTimeout` only in `finally`; `MDCContext` refresh; `onUndeliveredElement`; `for` fan-out; server `WhileSubscribed(>0)` + eviction; `runTest`+`backgroundScope`.
- [ ] **Valkey/Redis:** Singleton pool + pipelining; RSS `<= 50–65%` RAM (2× CoW); explicit `maxmemory` + policy; `appendfsync everysec` + MP-AOF + RDB preamble; `SCAN` + `UNLINK`/`lazyfree`; ACLs (`-@dangerous`) + TLS 1.3; `SET NX PX` + Lua CAS + `finally` + fencing; Cluster `{hash_tag}` + `KEYS[]` + bounded Lua; `PSYNC2` + throttled diskless sync.
- [ ] **DB/I/O/crypto/codecs:** Set-based SQL + batched writes; single-layer statement cache; tight HikariCP + PgBouncer `transaction` mode; `LISTEN` off pool; `jit = off` OLTP + conservative `work_mem` + `pg_prewarm`; `TCP_NODELAY` + DNS TTL `30 s` + singleton `HttpClient`/`ObjectMapper`; `RE2` + copy-in; constant-time crypto + chunked MRAE; endianness/Pascal strings + RGBA resize; async bounded logging.

## Hard NEVER Guards

- **NEVER** drop sync, fencing, or constant-time crypto, or use `Thread.sleep` timing masks.
- **NEVER** let `this` escape constructors, use `volatile` for `x++`, hold locks across I/O/alien calls/`computeIfAbsent`, or upgrade read->write locks.
- **NEVER** pool VTs or short-lived objects, use `newFixedThreadPool`/`newCachedThreadPool` for untrusted load, nest dependent tasks in one pool, or add threads into a saturated DB.
- **NEVER** use `GlobalScope`, `withContext(SupervisorJob())`, `launch(NonCancellable)`, bare `runCatching` in `suspend`, `consumeEach` fan-out, `StateFlow` for discrete events, `Eagerly`/`Lazily` for dynamic server flows, or `kotlin-jvm-blocking-bridge` on K2.
- **NEVER** run `KEYS *`, big `DEL`, hot `WATCH`, bare `DEL` unlock, `TTL` truthiness, `BLPOP` in `MULTI`, unbounded mutating Lua, circular `REPLICAOF`, `appendfsync always` on SSDs, or store PII in public hashes.
- **NEVER** size `-Xmx 32–37g`, pass removed JDK flags (`UseConcMarkSweepGC`, `UseParallelOldGC`, `PrintGCDetails`, `AutoShutdownNMT`, `jaotc`), override `finalize()`, capture `this` in `Cleaner`, or loop `s += x`.
- **NEVER** buffer huge files whole for two-pass MRAE (`AES-SIV`/`AES-GCM-SIV`), validate mutable zero-copy buffers, run backtracking regexes on untrusted input, double-cache `PreparedStatement`s, leave `autoCommit=true` on bulk inserts, or write credential-shaped literals.

## Routing Table (Open Only What Applies)

| Task or Boundary | Open Reference |
|---|---|
| Latency vs. throughput, Coordinated Omission, histograms, percentiles, USE/RED, stats | [references/performance-methodology-and-statistics.md](./references/performance-methodology-and-statistics.md) |
| CPU microarch, SMT, false sharing, NUMA, RAM/swap/cgroups v2/THP, page cache, SSD/IOPS | [references/linux-cpu-memory-and-storage.md](./references/linux-cpu-memory-and-storage.md) |
| Linux TCP/socket/NIC tuning, `perf`, eBPF/bpftrace, flame graphs, continuous profiling | [references/linux-networking-and-profiling.md](./references/linux-networking-and-profiling.md) |
| JMH rigor, blackholes, Tiered C1/C2 JIT, Code Cache, deopt, inlining, CDS/Leyden AOT | [references/jvm-benchmarking-and-jit.md](./references/jvm-benchmarking-and-jit.md) |
| G1, Gen ZGC/Shenandoah, Parallel/Serial, `-Xmx`/Compressed Oops, heap/MAT, `Cleaner`, NMT | [references/jvm-gc-heap-and-native-memory.md](./references/jvm-gc-heap-and-native-memory.md) |
| JMM happens-before, safe publication, `volatile`/DCL, `VarHandle`, `LongAdder`, `StampedLock`, AQS, `jcstress` | [references/java-memory-model-and-locks.md](./references/java-memory-model-and-locks.md) |
| Executor sizing, Little's Law, queues, cancel, VTs (JEP 444/491), JEP 505/506, `queue_time` | [references/thread-pools-virtual-threads-and-queues.md](./references/thread-pools-virtual-threads-and-queues.md) |
| Kotlin CPS, structured concurrency, `SupervisorJob`, `CancellationException`, `MDCContext`, `Flow`/test | [references/kotlin-coroutines-server-runtime.md](./references/kotlin-coroutines-server-runtime.md) |
| Valkey/Redis event loop, `listpack`, pipelining, RDB/MP-AOF/CoW, `UNLINK`/`SCAN`, ACL/TLS, `XFetch`/Caffeine/Bloom/HLL | [references/redis-valkey-internals-and-caching.md](./references/redis-valkey-internals-and-caching.md) |
| Valkey/Redis `SET NX PX`+Lua CAS, fencing, semaphores, Streams/Sharded Pub/Sub, Functions, Cluster, `PSYNC2` | [references/redis-valkey-locking-messaging-and-scaling.md](./references/redis-valkey-locking-messaging-and-scaling.md) |
| App↔DB RTT, HikariCP/PgBouncer, `pgjdbc`/`LISTEN`, `jit=off`/`pg_prewarm`, Netty/`io_uring`, `RE2`, crypto, codecs, RGBA, logging | [references/jvm-db-io-crypto-and-serialization.md](./references/jvm-db-io-crypto-and-serialization.md) |
