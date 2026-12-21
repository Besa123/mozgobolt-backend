# JVM GC, Heap Ergonomics, Object Layout & Native Memory

Generational GC, G1/ZGC/Shenandoah selection, container `*RAMPercentage` sizing, humongous objects, safepoint/TTSP pauses, compressed OOPs, Compact Object Headers, NMT, Metaspace, direct buffers, death spirals, and `-Xlog:gc*` (OpenJDK 17/21/25 LTS).

## 1. GC Fundamentals, TLABs, Allocation Rate & 3-Signal Triage

- **Two Invariants:** Collect unreachable garbage; **never collect a live object**.
- **Generational & Card Table:** Young GC evacuates Eden + active Survivor into the alternate Survivor or Old Gen (compacting every minor GC). Classic card tables use 1 B per **512 B** Old Gen (`2 MB/GB`; `cards[oop >> 9] = 0`). G1 uses card tables + RSets + pre/post barriers; ZGC uses colored pointers + load barriers (no card table).
- **TLAB Allocation:** Lock-free `O(1)` bump pointer in Eden (private *only until published*). Overflow past `refill_waste` (`TLABWasteTargetPercent=1%`, increment `4`) allocates slow-path or retires TLAB; oversized arrays go straight to Tenured.
- **Premature Promotion:** Bursts filling Eden faster than short-lived lifetimes — or survivors exceeding Survivor space — promote transient objects to Old Gen (`1 GB/s` burst filling `200 MB` Eden in `0.2 s` with `100 MB` live > `50 MB` survivor promotes `100 MB`).
- **`>1 GB/s` Ceiling:** Sustained alloc `>1 GB/s` is an **app defect**, not a GC flag problem (`>4 GB/s` nears write-bus limits). Sample TLABs (`asprof -e alloc`/JFR) and cut churn first.
- **3-Signal GC Triage:** **(1) CPU `~100%`**, **(2) `>90% us`** (user-space heap; high `sy` is NOT GC!), **(3) active `-Xlog:gc*` collections**.

## 2. Collector Selection Matrix (OpenJDK 17 / 21 / 25 LTS)

*(Removed / invalid on modern LTS: **CMS** removed JDK 14 [JEP 363]; **`UseParallelOldGC`** removed JDK 16 [JEP 366]; **non-generational ZGC** & `-XX:+/-ZGenerational` removed/obsoleted JDK 24 [JEP 490].)*

| Collector | Flag (JDK 17/21/25) | Best Workload | Pause Profile | CPU / Headroom Tradeoff |
|---|---|---|---|---|
| **Serial GC** | `-XX:+UseSerialGC` | 1 vCPU or `<=100 MB` heap | Single-thread STW | Lowest overhead; beats G1/Parallel on 1-core batch |
| **Parallel GC** | `-XX:+UseParallelGC` | Multi-core CPU-bound batch, dense old gen (`>=65%` live), zero spare CPU | Multi-thread STW young + full | Peak throughput; **never** pair with low `MaxGCPauseMillis` (shrinks heap & thrashes!) |
| **G1 GC** *(default)* | `-XX:+UseG1GC` | Balanced server default (`>=2` CPUs); general microservices/brokers | Target `MaxGCPauseMillis=200` (soft goal; `<100 ms` sensitive to bursts) | Needs spare CPU for concurrent marking. Gained Parallel Full GC (JEP 307), Abortable Mixed (JEP 344), Region Pinning (JEP 423). |
| **Generational ZGC** | `-XX:+UseZGC` *(JDK 21–22: `+ZGenerational`)* | Latency-critical APIs, large heaps, strict `p99`/`p99.9` SLAs | Sub-ms pauses independent of heap size | Higher barrier + background CPU cost; needs headroom for concurrent reloc. Sole ZGC mode since JDK 24. |
| **Shenandoah** | `-XX:+UseShenandoahGC` *(JDK 25 gen: `-XX:ShenandoahGCMode=generational`)* | Low-pause heaps with region-based compaction | Low ms/sub-ms concurrent pauses | Production JDK 15 (JEP 379); Generational product JDK 25 (JEP 521). Higher barrier cost than G1. |
| **Epsilon GC** | `-XX:+UnlockExperimentalVMOptions -XX:+UseEpsilonGC` | JMH microbenchmarks & CI alloc-regression gates ONLY | Zero reclamation (OOMs on full) | **HARD BAN in production.** |

## 3. Container Ergonomics, Heap Sizing & Exact Formulas

- **Container Support:** `-XX:+UseContainerSupport` is default `true` (JDK 10+); **cgroups v2** supported natively in JDK 15+ (backported to `11.0.16+` / `8u372+`). Fractional CPU limits **round up** to the next integer for ergonomics — verify `Runtime.getRuntime().availableProcessors()`.
- **Always use `*RAMPercentage` (replaces deprecated `*RAMFraction`):** `-XX:MaxRAMPercentage`, `-XX:InitialRAMPercentage`, `-XX:MinRAMPercentage`. Leave **non-heap + OS headroom** (typically `>=0.5–1 GB`, or more for heavy Netty/direct buffers/stacks/native libs) so `Heap + Native < memory.max`.
- **Steady-State Sizing Rule:** Set **`-Xms == -Xmx`** (eliminates resize pauses/churn) so post-Full-GC steady-state live occupancy sits near **`~30%`** (denser `65%+` favors Parallel GC over G1).
  - *Log/broker JVM exception:* run modest fixed heap (`~5–6 GB`, G1 `-XX:MaxGCPauseMillis=20 -XX:InitiatingHeapOccupancyPercent=35 -XX:G1HeapRegionSize=16M -XX:+ExplicitGCInvokesConcurrent`), reserving bulk RAM for OS page cache.
  - *Replicated local cache math:* size `cache_size × pod_count` plus GC headroom and cold-start hydration cost before bypassing Valkey/Redis.
- **GC Thread Parallelism & Multi-JVM Co-Tenancy:**
  - Default `ParallelGCThreads = N` (`N <= 8`) or `8 + floor((N - 8) * 5 / 8)` (`N > 8`). On multi-JVM hosts, **cap per-JVM `ParallelGCThreads`** (e.g., 4 JVMs on 16 CPUs -> `4` each, not `13 × 4 = 52` contending threads).
  - G1 `ConcGCThreads = (ParallelGCThreads + 2) / 4` (integer div). **Never lower `ConcGCThreads` blindly** to save CPU — starved concurrent mark falls into STW Full GC!
- **Throughput, Pause & Tenuring Defaults:**
  - `ThroughputGoal = 1 - 1 / (1 + GCTimeRatio)` (`99` default -> `1%` GC; `19` -> `5%` GC). **`MaxGCPauseMillis` overrides `GCTimeRatio`**.
  - Generation ratios: `YoungGen = Heap / (1 + NewRatio)` (`NewRatio=2` -> 33%); `TargetSurvivorRatio=50%`; **`MaxTenuringThreshold=15`** default for Parallel/G1 (range `0–15`; dynamically adapted).

## 4. G1 Internals, Humongous Objects & Failure Modes

- **Concurrent Cycle Phases:** (1) `Concurrent Start` (STW, piggybacked on Young GC) -> (2) `concurrent-root-region-scan` (**non-interruptible** — Eden filling before completion stalls Young GC!) -> (3) `concurrent-mark` (interruptible; adaptive IHOP enabled by default via `-XX:+G1UseAdaptiveIHOP` since JDK 9) -> (4) `Pause Remark` (STW: SATB + refs + string/symbol cleanup) + `Pause Cleanup` (STW) + `Concurrent Cleanup` (reclaims empty/humongous regions) -> (5) up to `-XX:G1MixedGCCountTarget=8` Mixed GCs (collecting `>=85%`-garbage regions within pause target).
- **Region Sizing & Humongous Objects:** Target `~2,048` regions at max heap (`1 MB`..**`512 MB`** since JDK 18 `JDK-8275056`; previously capped at `32 MB`). Objects **`> 50%` of region size** (e.g., `>512 KB` in a `1 MB` region) allocate **directly in contiguous Old Gen humongous regions**, wasting tail bytes, fragmenting Old Gen, and triggering `Pause Full (G1 Humongous Allocation)`.
  - **Small `-Xms` + huge `-Xmx` trap (`-Xms2G -Xmx32G`):** G1 picks `1 MB` regions from small `-Xms`, creating `~32,000` regions at `32 GB` (massive RSet overhead + humongous storm). Set `-Xms == -Xmx` or explicit `-XX:G1HeapRegionSize` `> 2×` largest common array.

## 5. Safepoints, TTSP, JNI Pinning & GC Death Spirals

- **Safepoint Protocol & TTSP:** HotSpot sets a global poll flag and waits for threads (fast threads stall on stragglers; **TTSP is often excluded from GC pause logs!**). Poll sites: interpreter boundaries, JIT exits, loop back-edges; monitor/JNI threads are already safe. **JEP 312 Thread-Local Handshakes** avoid global STW for single-thread callbacks; **Loop Strip Mining** (`LoopStripMiningIter=1000`) bounds TTSP in counted loops. Non-GC triggers: deopt, heap dump, class redef (biased-lock revocation gone JDK 18). Track **`-Xlog:safepoint`**. Keep JNI `Get*ArrayCritical` tiny (triggers `GC Locker Initiated GC`; G1 **JEP 423** pins regions on JDK 22+).
- **Death Spiral / Overhead Limit:** Back-to-back GC steals CPU -> retries allocate more -> collapse. `OutOfMemoryError: GC overhead limit exceeded` fires only when **all 4 hold**: full GC `>98%` (`GCTimeLimit`), freed `<2%` (`GCHeapFreeLimit`), **5 consecutive** full GCs, `-XX:+UseGCOverheadLimit=true`.
- **OOM Flags:** Set `-XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=<path>` + **`-XX:+ExitOnOutOfMemoryError`** (fail fast for pod replacement). Dumps trigger STW + write **`300–400%` of heap** — run `jcmd <pid> GC.class_histogram` (`-all` skips Full GC) + TLAB sampling first; dump canary pods only.
- **Explicit GC / RMI & Leases:** `sun.rmi.dgc.*Interval` defaults `3,600,000 ms` (hourly Full GC). Check direct-buffer headroom before adding `-XX:+DisableExplicitGC` (`ByteBuffer.allocateDirect` relies on GC-triggered `Cleaner`). STW pauses look **identical to node crashes** over async heartbeats (φ-accrual spikes, expired leader leases -> **fencing tokens** required).

## 6. Object Layout, Compressed OOPs & Compact Object Headers

- Objects align to **8-byte** boundaries (`byte`=1, `short/char`=2, `int/float`=4, `long/double`=8). Inspect exact layout with OpenJDK **`jol`**.
- **Compressed Oops (`-XX:+UseCompressedOops`, default `< ~32 GB`):** Shifts 35-bit addresses by 3 bits into 32-bit slots -> **12 B header** (`8 B` mark + `4 B` klass) and **4 B refs** (vs. `16 B` header + `8 B` refs uncompressed). Because `~20%` of typical heaps are references, **`-Xmx31g` with compressed oops beats `-Xmx33g` without them** (stay **`<=31g`**, verified `UseCompressedOops=true`, or jump to **`>=38g`**).
- **Decoupled Class Pointers (JDK 15 `JDK-8241825`):** `UseCompressedClassPointers` stays enabled independently even on `>32 GB` heaps.
- **Compact Object Headers (JEP 450 exp JDK 24; JEP 519 product JDK 25):** `-XX:+UseCompactObjectHeaders` shrinks 64-bit headers from `12–16 B` down to **`8 B`**, cutting small-object-heavy heaps by `~10–22%`.
- **Bitmap RAM Math:** Decoded RGBA images consume `width × height × 4 bytes` in RAM — resize/transcode (`AVIF`/`WebP`) before holding decoded frames.

## 7. Object Pooling, References, Leaks & `Cleaner`

- **Anti-Pooling Rule:** Tenured live-set size linearly drives Full GC pause time (`3.1 GB` live -> `540–730 ms` vs. `210 KB` -> `70 ms`). Never pool lightweight/medium objects (TLAB allocation + young death beats cross-thread pool locking + old-to-young write barriers). Pool **only** expensive scarce resources: DB connections, OS sockets, threads, direct NIO slices, `MessageDigest`/`Signature`, ZIP native codecs.
- **`SoftReference` Trap vs. Caffeine W-TinyLFU:** `SoftReference` stays alive while `(now - last_access_ms) <= SoftRefLRUPolicyMSPerMB * FreeHeapAfterGCInMB` (`1000` default -> `2 GB` free = `2,048 s`!). Churn fills heap -> 4 thrashing Full GCs -> JVM wipes *all* soft refs at once! **Use bounded explicit caches (Caffeine W-TinyLFU)** instead of `SoftReference` caches.
- **`WeakReference` / `WeakHashMap`:** Weak-only referents collect on **every GC** of their wrapper's gen; `WeakHashMap` drains its `ReferenceQueue` only on map access (infrequent reads leak values). Every reference wrapper adds bytes + **`>=2` GC cycles** to reclaim.
- **Finalization Banned (`finalize()` deprecated for removal — JEP 421, JDK 18):** Retains referent + entire reachable subgraph for `>=2` GC cycles on 1 thread, risks resurrection, no FD-driven timing. Test with `--finalization=disabled`. Use **`try-with-resources`** (`AutoCloseable`) + `java.lang.ref.Cleaner` registering a **static** inner `Runnable` holding only raw native handles (**never a lambda/inner class capturing `this` -> permanent leak!**).
- **Leak Fingerprints:** Healthy histograms top out on JDK types (`String`, `byte[]`, `char[]`, collections). Domain classes in top `~30` entries spanning **all generational age counts** indicate leaks. Compare **shallow** vs. **deep** vs. **retained** size in MAT; trace **dominators** / incoming refs; diff two histograms minutes apart. Under SATB collectors, one leaking root amplifies floating garbage + mark times.

## 8. Native Memory, NMT, Metaspace, Direct Buffers & Huge Pages

- **Footprint = Heap + Native (`50–60%` heap typical):** Thread stacks (`-Xss`, default `1m` 64-bit; `-Xss256k`, no `=`) commit upfront. `RSS < NMT committed` = swapping! Check `PSS` (`/proc/<pid>/smaps`).
- **NMT:** `-XX:NativeMemoryTracking=summary|detail` + `jcmd <pid> VM.native_memory baseline` -> `summary.diff` (`-XX:-AutoShutdownNMT` removed). Categories: `Java Heap`, `Class`, `Thread`, `Code`, `GC`, `Compiler`, `Internal`, **`Other` (direct `ByteBuffer`s on JDK 11+!)**, `Symbol`, `Arena Chunk`. Blind spot: JNI/zlib libs.
- **Hotspots:** Close `Inflater`/`Deflater` in `try-with-resources` (promoted wrappers leak native zlib invisibly to NMT). `MaxDirectMemorySize=0` defaults to **`-Xmx`**; watch `BufferPool.{direct,mapped}` MBeans, reuse `ByteBuffer.slice()`, migrate off `sun.misc.Unsafe` (JEP 471/498) to `VarHandle` + **FFM API (JEP 454)**. Cap `-XX:MaxMetaspaceSize` (surfaces classloader/proxy leaks cleanly). Set `MALLOC_ARENA_MAX=2|4` on `>8`-core JVMs. `unable to create new native thread` = `pids.max`/`ulimit -u`/stack RAM — **raising `-Xmx` worsens it!**

## 9. Unified GC Logging (`-Xlog:gc*`, JEP 158 / JEP 271)

- **Always-on production baseline (zero JMX-only blind spots!):**
  `-Xlog:gc*,gc+age=trace:file=gc.log:time,uptime,level,tags:filecount=5,filesize=20M`
- Targeted diagnostic tags: `gc+ref=debug` (soft/weak/phantom), `gc+tlab=debug`, `gc+ergo*=debug`, `gc+stringdedup*=debug`, `safepoint` (TTSP), `class+load`.
- **Removed in JDK 10 (fail startup):** `-Xloggc`, `PrintGCDetails`, `PrintGCTimeStamps`, `PrintGCDateStamps`, `UseGCLogFileRotation`, `NumberOfGCLogFiles`, `GCLogFileSize`, `PrintTenuringDistribution`, `PrintTLAB`, `PrintReferenceGC`, `PrintAdaptiveSizePolicy`.
- **Never write homebrew regex GC log parsers** (format has no formal spec and shifts per release) — use maintained analyzers (GCViewer or maintained OSS tools).

## 10. Failure Traces

| Temptation / Bug | Failure Trace | Sound Fix |
|---|---|---|
| **Sizing `-Xmx33g` instead of `31g`** | Crossing `~32 GB` disables compressed oops -> refs double `4 -> 8 B` (~20% heap lost) -> `33 GB` holds fewer objects & GCs more than `31 GB`. | Stay `<=31g` (verified `UseCompressedOops=true`) or jump to `>=38g`. |
| **G1 `-Xms2G -Xmx32G` or `>512 KB` arrays** | Small `1 MB` region size -> `32k` regions at max heap + arrays `>512 KB` hit contiguous Old Gen -> `Pause Full (G1 Humongous Allocation)`. | Set `-Xms == -Xmx` or explicit `G1HeapRegionSize` targeting `~2k` regions and `>2×` max array (up to `512M`). |
| **`MaxGCPauseMillis=50` on Parallel GC** | Pause target overrides `GCTimeRatio` -> shrinks heap aggressively -> GC steals `15%+` CPU -> throughput collapses. | Use G1 / Gen ZGC / Shenandoah for low pauses; size Parallel GC via `-Xms/-Xmx` + `GCTimeRatio=19`. |
| **Raising `-Xmx` for native-thread OOM** | Cause is `pids.max`/`ulimit -u`/stack RAM -> larger heap steals native headroom and accelerates OOM. | Lower `-Xss256k`, check `pids.max`/`ulimit -u`, move blocking fan-out to Virtual Threads (JDK 21+). |
| **Omitting `Inflater.end()` or `Cleaner` capturing `this`** | `Inflater` promotes delaying native zlib free (invisible to NMT); non-static `Cleaner` lambda prevents phantom reachability -> permanent leak. | Use `try-with-resources`; make `Cleaner` action a **static** inner `Runnable` holding raw handles only. |
| **`SoftReference` cache on multi-GB heap** | `1000 ms/MB` keeps refs alive for 30+ min -> 4 thrashing Full GCs -> sudden cliff wipeout of entire cache. | Replace with bounded explicit cache (Caffeine W-TinyLFU); reserve `SoftReference` only with low `SoftRefLRUPolicyMSPerMB`. |
| **STW GC pause inside distributed lease holder** | Pause exceeds lease TTL -> peers elect new leader -> paused JVM resumes and writes stale state (**split-brain**). | Bound GC pauses (Gen ZGC/G1), monitor `safepoint` TTSP, and enforce **fencing tokens** server-side. |
| **Full heap dump on live overloaded prod pod** | Triggers STW pause + writes `300–400%` heap to disk -> fills storage & stalls traffic. | Run `GC.class_histogram` + `asprof -e alloc` first; dump isolated canary pod only. |

## 11. Binary Pass/Fail Gates

- [ ] JDK is cgroup-v2-aware (`17/21/25`), uses `*RAMPercentage` with `-Xms == -Xmx` and `>=0.5–1 GB` non-heap/OS headroom; swap off (`si==0, so==0`).
- [ ] Heap is `<=31g` (compressed oops ON) OR `>=38g`; post-Full-GC steady-state occupancy `~30%` (or broker page-cache split verified); multi-JVM hosts cap `ParallelGCThreads`.
- [ ] Always-on rotated `-Xlog:gc*` + `-Xlog:safepoint` + `-XX:+HeapDumpOnOutOfMemoryError` + `-XX:+ExitOnOutOfMemoryError` configured; zero removed JDK 8/10/14/16/24 flags.
- [ ] Zero steady-state `Pause Full`, `To-space exhausted`, `Concurrent Mark Abort`, or `>1 GB/s` sustained allocation rate; zero `Epsilon` in prod.
- [ ] `MaxMetaspaceSize` bounded; `Inflater`/`Deflater`/NIO resources closed via `try-with-resources`; `Cleaner` actions strictly `static`; `SoftReference` caches replaced with bounded W-TinyLFU.
- [ ] NMT (`Other` for direct buffers) + `BufferPool` MBeans + `MALLOC_ARENA_MAX=2|4` audited; distributed lease holders protected with fencing tokens.
