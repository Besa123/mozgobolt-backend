# JVM Benchmarking (JMH), HotSpot JIT & Startup Optimization

JMH microbenchmarking craft, safepoint profiling bias, HotSpot bytecode execution, C1/C2 tiered compilation, code cache, inlining, escape analysis, deoptimization, `invokedynamic`, Compact Strings, `StringConcatFactory`, and CDS / Project Leyden AOT caches (OpenJDK 17 / 21 / 25 LTS baseline).

## 1. Benchmark Spectrum & Microbenchmarking Qualification Gate

- **Three Tiers:**
  - *Microbenchmarks:* tiny isolated paths — vulnerable to dead-code elimination (DCE), constant folding, loop-invariant code motion (LICM), monomorphic devirtualization, and single-threaded young-gen illusions.
  - *Mesobenchmarks:* module/endpoint with serialization & sockets, mocked DB/auth — models contention better, yet omitted auth/DB paths can flip rankings.
  - *Macrobenchmarks:* prod-parity hardware, JDK, OS, DB, bursty realistic data, and multi-JVM co-tenancy — **mandatory** for final sizing.
- **Microbenchmark Gate (use JMH only when ALL hold):** total path `<1 ms` (typically `<100 µs`), allocation rate `<1 MB/s` (ideally `~0`), user CPU `~100%` with `sys <10%`, and `<=2–3` dominant methods in a profiler — paired with GC profiler + codegen inspection. Never extrapolate microbenchmarks linearly to whole systems.

## 2. JMH Craft (`org.openjdk.jmh:jmh-core:1.37`)

- **Isolation, Warmup & Forks:** Run **multiple forked JVMs (`-f 5`)** to avoid profile pollution across benchmarks, warmup iterations (`-wi 5` @ 10 s) to reach C2 steady state, and measurement iterations (`-i 5` @ 10 s) to bound confidence intervals. Omit legacy `-server` (no-op on 64-bit HotSpot).
- **Defeating DCE, Constant Folding & LICM:**
  - Always `return` the computed result or call **`Blackhole.consume(x)`**. On JDK 17+ / JMH 1.34+, enable **compiler blackholes** (`-Djmh.blackhole.mode=COMPILER`) to eliminate object-blackhole call overhead.
  - Supply dynamic inputs from `@State(Scope.Benchmark | Group | Thread)` fields populated in **`@Setup(Level.Trial | Level.Iteration)`** — **avoid `Level.Invocation`** for sub-microsecond benchmarks (harness timing dominates).
- **Parity, Contention & Allocation Hygiene:**
  - Maintain identical cache-hit semantics across candidates: e.g., when comparing weak-keyed `String.intern()` against `ConcurrentHashMap`, hold strong references in an array so GC does not evict `StringTable` entries mid-run.
  - Add realistic thread-local work between lock/CAS calls; synchronize start/end with barriers; use per-thread lock-free PRNGs (`ThreadLocalRandom` or LCG) so shared `Random` never bottlenecks.
  - Attach **`GCProfiler`** and **`StackProfiler`**; run `-XX:+UnlockExperimentalVMOptions -XX:+UseEpsilonGC` only in JMH/CI allocation-regression gates (**never in production**).
- **Safepoint Bias in Profilers:** Traditional `GetCallTrace()` sampling profilers capture stacks only at global safepoints (forcing `N` safepoints per sample), logging **zero samples** inside tight unrolled counted loops and misattributing CPU to nearby safepointing callers. Cross-check with **`async-profiler` (`asprof`, `AsyncGetCallTrace`)**, JDK 25 **JFR Cooperative Sampling (JEP 518)** / **CPU-Time Profiling (JEP 509)**, or Linux `perf` + `-XX:+PreserveFramePointer` (up to `~3%` CPU cost).
- **Bytecode Instrumentation Warning:** Adding probes inflates method bytecode size past inlining thresholds (`MaxInlineSize`/`MaxFreqInlineSize`), skewing small-method costs — restrict instrumentation to exact call counting after sampling finds the hot subsystem.

## 3. Bytecode, Classloading & HotSpot Execution Model

- **Classloader Hierarchy (JDK 9+ `jrt:/` JMODs):** `Bootstrap` <- `Platform` (replaced Extension) <- `Application`. Runtime class identity is **`(ClassLoader, FQN)`** — duplicate loaders produce distinct `Class` objects and bloat Metaspace.
- **Invocation Opcodes:**
  - `invokevirtual` (virtual dispatch — **including `final` methods** to preserve binary compatibility if `final` is removed later; HotSpot fast-paths internally).
  - `invokespecial` (`private`, `<init>`, `super`), `invokeinterface`, `invokestatic`.
  - `invokedynamic` (bootstrapped dynamic call sites: lambdas, `StringConcatFactory` **JEP 280**, `ConstantDynamic` **JEP 309**).
- **AOT vs. JIT Profile-Guided Optimization:** `javac` emits dumb bytecode (no `-O` optimizations; `-g` does not slow JIT code) so HotSpot profiles live traffic into **Method Data Objects (MDOs)** (invocations, branch counts, receiver types) to drive speculative devirtualization, inlining, and CPU-tuned intrinsics (`@HotSpotIntrinsicCandidate`, `.ad` assembly).

## 4. HotSpot Tiered Compilation, Queues, OSR & Code Cache

| Level | Compiler | Profiling Overhead | Role / Typical Pathway |
|---|---|---|---|
| `0` | Template interpreter | Collects initial counters | Cold start; uncompiled fallback |
| `1` | Simple C1 | None | Trivial methods (`0-3-1`) where C2 adds no gain |
| `2` | Limited C1 | Invocation + back-edge only | Fallback when C2 queue backs up (`0-2-3-4`) |
| `3` | Full C1 | Full MDO profiling | Standard feed into C2 (`0-3-4`) |
| `4` | C2 | None (uses MDO profile) | Peak optimizing JIT (`nmethod` replaces tier 3 -> `not entrant` -> `zombie`) |

- **Priority Queues & Counter Decay:** Queues order by hotness (not FIFO) using **method invocation + loop back-edge counters**. Counters **decay at safepoints**, keeping only *recently* hot paths compiled ("lukewarm" paths stay at C1). Frequent level `2` compiles signal C2 queue saturation (add `CICompilerCount` only if spare CPU exists, or cut codebase bloat). Default `CICompilerCount` scales logarithmically (4 CPUs: 1 C1 + 2 C2; 16 CPUs: 2 C1 + 6 C2; 64 CPUs: 4 C1 + 8 C2).
- **On-Stack Replacement (OSR):** Long loops inside cold methods trigger back-edge compilation (`%` in `-XX:+PrintCompilation` / `-Xlog:jit+compilation`), transferring interpreter frame/lock state into compiled code mid-loop.
- **Segmented Code Cache (JEP 197, JDK 9+):** Default `-XX:ReservedCodeCacheSize=240M` (`InitialCodeCacheSize=2496K`) split into 3 segments: **NonMethod** (`~5 MB` interpreter/stubs), **Profiled** (`~117–122 MB`, C1 levels 2–3), **NonProfiled** (`~117–122 MB`, C1 level 1 & C2 level 4).
  - **Exhaustion Cliff:** Any full segment permanently halts JIT compilation for new methods -> silent collapse to interpreter throughput! Verify headroom by checking whether doubling `ReservedCodeCacheSize` adds compiled hot methods.

## 5. C2 Optimizations, Cliffs & Deoptimization

- **Inlining (gateway unlocking EA, DCE, unrolling, lock elision):**
  - `-XX:MaxInlineSize=35` (normal bytecode bytes), `-XX:FreqInlineSize=325` / `-XX:MaxFreqInlineSize=325` (hot methods), **`-XX:MaxInlineLevel=15`** (JDK 14+; raised from `9` in JDK 8), `InlineSmallCode=1000` (non-tiered) / `2000` (tiered). Inspect on product builds via `-XX:+UnlockDiagnosticVMOptions -XX:+PrintInlining`.
  - **Method Size Cliffs:** Hot methods `>325 B` refuse inlining (an extracted 69 B ASCII fast-path beats a 439 B locale-aware helper by `2.4×`). Methods **`>8,000` bytecode bytes (`HugeMethodLimit`) are NEVER JIT-compiled** in prod (`~2×` slower — acute risk in generated ORM/query/DSL methods; audit JARs with JITWatch `jarScan.sh`).
- **Escape Analysis (`-XX:+DoEscapeAnalysis`, post-inlining):**
  - Classifies allocations as `NoEscape` (**scalar replacement** into registers/stack + **`synchronized` lock elision**), `ArgEscape`, or `GlobalEscape`. Never elides `java.util.concurrent` locks.
  - **Two Hard Limits:** (1) Arrays `>64` elements (`-XX:EliminateAllocationArraySizeLimit=64`) are **not** scalar-replaced (e.g., len 64 `49.8M` vs. len 65 `21.1M` ops/s). (2) **No partial / flow-sensitive EA** — escaping on *one* branch forces heap allocation on *every* branch; sink `new` inside the non-escaping branch.
- **Lock Optimizations (`synchronized` only):** Lock elision (`NoEscape`), lock coarsening (merges adjacent locks on same monitor), nested lock elimination. **Biased locking was disabled JDK 15 (JEP 374) and removed JDK 18** — drop `-XX:+/-UseBiasedLocking`.
- **Loop Unrolling, BCE & TTSP:** Counted loops with **`int`/`short`/`char`** counters and constant strides compile into **Pre-loop** (checked) -> **Main-loop** (unrolled, bounds-check eliminated) -> **Post-loop** (checked). **`long` counters or variable strides** disable unrolling and insert per-iteration safepoint polls (`~39%` loss). On JDK 10+, **Loop Strip Mining** (`-XX:+UseCountedLoopSafepoints`, `-XX:LoopStripMiningIter=1000`) bounds Time-To-Safepoint inside tight loops automatically.
- **Devirtualization & Dynamic Dispatch:** Monomorphic (1 klass -> inline + guard) and Bimorphic (2 klasses) vs. Megamorphic (`>=3` klasses -> virtual dispatch; bimorphic `~38%` faster). Peel 1 dominant type with `instanceof` if hot; single-implementation interfaces preserve testability without losing monomorphic speed. In Kotlin/DDD code, prefer compile-time exhaustive **`sealed interface` + `when`** over runtime dynamic reflection dispatch.
- **Deoptimization:** When a speculative guard fails (e.g., 2nd receiver class appears at a monomorphic site), HotSpot traps to the interpreter, marks the `nmethod` **`made not entrant`**, then **`made zombie`** once active frames drain, and recompiles with a guarded/virtual dispatch. Watch `-Xlog:jit+compilation` for deopt thrashing loops.
- **CPU Vectorization & SIMD:** C2 SuperWord/AVX intrinsics auto-detect CPU capabilities dynamically on modern HotSpot (Ice Lake+ enables AVX-512 without legacy Skylake downclocking); benchmark before overriding `UseAVX` or `AVX3Threshold`.

## 6. `invokedynamic`, Strings & Java SE Hot-Path Physics

- **Lambdas & `invokedynamic`:** Lambdas match anonymous-class speed **without generating `.class` files**, accelerating startup and trimming Metaspace. Prefer non-capturing lambdas where allocation matters.
- **Compact Strings (JEP 254, `-XX:+CompactStrings`, default `true`):** Stores `byte[]` + `coder` (`LATIN1=0`, `UTF16=1`), halving Latin-1 payload and shrinking typical JVM heap `~25%`. Legacy `char[]` sizing math is obsolete.
- **String Concatenation (JEP 280, `StringConcatFactory.makeConcatWithConstants`):** Single-line `+` compiles via `invokedynamic` and beats manual `StringBuilder` (requires JDK 11+ `javac` bytecode). **Inside loops**, NEVER do `s = s + x` (`O(n²)`: `2,463 µs` vs. `38 µs` for explicit `StringBuilder` over 1,000 items).
- **String Deduplication & `StringTable`:** G1 `-XX:+UseStringDeduplication` shares backing arrays after `-XX:StringDeduplicationAgeThreshold=3` (`~10%` RAM savings at modest CPU/pause cost). Since JDK 11 (`JDK-8195097`), `StringTable` is a **dynamically resizable, concurrent hash table outside safepoints** — intern only when duplicate long-lived strings dominate heap.
- **High-Leverage Java SE Choices:**
  - *Exceptions:* `try/catch` is free; **stack-trace capture** dominates (`100` frames >> `3` frames). Never use exceptions for normal control flow. Hot implicit JVM NPEs preallocate without stack traces after warmup.
  - *Logging:* Guard expensive calls (`if (log.isLoggable(...))` / lazy lambdas). Allocating loggers consume huge latency budgets; prefer **async garbage-free Log4j `2.26.x`** (note web-container `ThreadLocal` auto-disable) or Logback `1.6.x`. SLF4J unboxed API caps at **2 args** (`>2` allocates `Object[]`).
  - *Buffered I/O:* Unbuffered stream read/write = **1 syscall per byte**. Interpose `BufferedOutputStream` between `ObjectOutputStream` and `GZIPOutputStream` (`~4×` faster); never double-buffer bare `ByteArrayOutputStream`.
  - *Serialization & Encoding:* Share **one singleton `ObjectMapper`** (and parser factory; parsers are stateful per-request). Pull parsing (`JsonParser`) beats `ObjectMapper` POJOs by `2–10×` on partial reads. Prefer binary **Protobuf / SBE** (explicit endianness, length-prefixed strings, `lz4`/`zstd` benchmarked on ratio + speed + RAM) over JSON/XML on hot internal hops. Mark derived fields `transient`; never break `ObjectOutputStream` handle identity with ad-hoc `writeObject`.
  - *Regex & Collections:* Guard against catastrophic backtracking regexes (use linear-time **`RE2`** for untrusted inputs); avoid per-request `Pattern.compile()`. Pre-size `ArrayList(n)` (1.5× growth from 10) and `HashMap(ceil(n / 0.75))`; avoid `LinkedList` random indexing (`~312,000×` slower than `ArrayList`) and `Vector`/`Stack`.
  - *Reflection vs. `MethodHandles`:* `MethodHandles.lookup()` avoids varargs `Object[]` boxing and preserves caller access checks (immutable lookup context). Use `ThreadLocalRandom` (never shared `Random`).
  - *JNI:* Avoid for pure compute; minimize boundary crossings; keep `Get*ArrayCritical` pinning windows tiny (blocks GC safepoints).

## 7. Startup, Dynamic CDS, Project Leyden AOT Cache & Native Image

- **Mean Time to Startup (MTTS):** Slow JVM startup + cold JIT warmup blunts elasticity during sudden traffic bursts (especially in autoscaled K8s pods).
- **Modern Startup Ladder (replacing removed `jaotc` & bundled experimental Graal JIT — JEP 410, JDK 17):**
  1. **AppCDS / Dynamic CDS (JEP 310 / JEP 350, JDK 13+):** Shares pre-parsed class metadata (`~20–30%` startup cut). **Silent-fallback trap:** `-Xshare:auto` quietly disables CDS if JARs change or runtime classpath is not a superset of dump classpath — verify with **`-Xshare:on`** or `-Xlog:class+load=info`.
  2. **Project Leyden AOT Caches (JEP 483 JDK 24; JEP 514 & JEP 515 JDK 25):** `-XX:AOTCache=<file>` stores pre-loaded & pre-linked classes (JEP 483), streamlined CLI ergonomics (JEP 514), and **recorded method-execution profiles (JEP 515)** to slash both startup time and JIT warmup cliffs on HotSpot.
  3. **GraalVM Native Image (external):** Millisecond startup (`~4 ms` vs. `~217 ms`) and tiny initial RSS, trading **lower peak throughput** (no C2 speculative live PGO unless using commercial PGO) plus restricted reflection/proxies/dynamic classloading/JVMTI.
- **Forward Compatibility Note:** **Project Valhalla** (JEP 401 Value Classes & Objects + JEP 539 Strict Field Initialization) targets **JDK 28 preview** — do not rely on value-object flattening or removed prototypes (`vdefault`/`withfield`) on JDK 17 / 21 / 25 LTS.

## 8. Failure Traces

| Temptation / Bug | Failure Trace | Sound Fix |
|---|---|---|
| **Ad-hoc `System.nanoTime()` loop dropping result** | C2 DCE eliminates loop body (`0 ms`), LICM hoists fixed input, GC fires mid-window -> garbage numbers. | Use **JMH 1.37** (`-f 5 -wi 5 -i 5`), `return` or `Blackhole` (`COMPILER` mode), `@Setup(Level.Iteration)`, `GCProfiler`. |
| **Monolithic methods or generated query `>8,000 B`** | Exceeds `MaxFreqInlineSize=325` (no inlining/EA) or `HugeMethodLimit=8,000` (never JIT-compiled, `~2×` slower). | Keep hot methods `<325 B`, generated methods `<8,000 B`; audit with `jarScan.sh` and `-XX:+PrintInlining`. |
| **Scratch array len `65` or pre-branch allocation** | `65 > EliminateAllocationArraySizeLimit=64` disables scalar replacement; escaping branch kills EA on *all* branches. | Keep non-escaping scratch arrays `<=64` elements; sink `new Obj()` inside the non-escaping branch. |
| **`long` loop counter or variable stride** | C2 disables unrolling & BCE and adds per-iteration safepoint poll (`~39%` throughput drop). | Use `int` (`short`/`char`) counters with compile-time constant strides on hot array loops. |
| **Exhausting segmented Code Cache (`240 MB`)** | One segment (`Profiled`/`NonProfiled`) fills -> JIT permanently halts for new methods -> interpreter slowdown. | Monitor Code Cache usage; verify doubling `-XX:ReservedCodeCacheSize` adds no new compiled hot methods. |
| **Per-request `ObjectMapper` or `s += x` in loop** | `ObjectMapper` generates dynamic classes per request (Metaspace OOM); loop `+` allocates `O(n²)` garbage. | Share one singleton `ObjectMapper` (pull parser for slices); use explicit `StringBuilder` inside loops. |
| **Unverified `-Xshare:auto` CDS archive** | CI rebuilds one JAR -> CDS silently disables at boot -> pod cold-start regresses undetected. | Gate startup tests with `-Xshare:on` or `-Xlog:class+load=info`; adopt Leyden `-XX:AOTCache` on JDK 24/25+. |
| **Running removed JDK 17/21/25 flags** | `-XX:+UseBiasedLocking`, `jaotc`, `--illegal-access`, or `-server` fail startup or mislead tuning. | Remove obsolete flags; use JEP 403 narrow `--add-opens` only where legacy reflection requires it. |

## 9. Binary Pass/Fail Gates

- [ ] Microbenchmarks satisfy qualification gate (`<1 ms`, `<1 MB/s` alloc, `~100% us`, `<=3` methods) and run under JMH (`-f 5 -wi 5 -i 5`, `Blackhole`, `GCProfiler`, cache-hit parity).
- [ ] Hot-path methods stay `<325 B` (inlinable) and strictly `<8,000 B` (JIT-compilable); `-Xlog:jit+compilation` shows steady `0-3-4` without level-2 queue storms or deopt thrashing.
- [ ] Code Cache has headroom (no `CodeCache is full` warning; doubling `ReservedCodeCacheSize` compiles no extra hot methods).
- [ ] No loop `s += x`, per-request `ObjectMapper`/`Pattern.compile`, `LinkedList.get(i)`, `Vector`/`Stack`, `>2`-arg hot SLF4J calls, or unbuffered byte-at-a-time stream I/O.
- [ ] CDS / Leyden AOT cache verified active (zero silent `-Xshare:auto` fallback); no removed flags (`jaotc`, `UseBiasedLocking`, `--illegal-access`, `Epsilon` in prod).
