# Code Deletion & Performance-Tuning Protocol

## 1. Safe Deletion Protocol (Code Is Liability)
- **DELETE OUTRIGHT:** Never comment out dead code or keep unused code "just in case"; version control holds history.
- **LAVA FLOW PREVENTION & EXCAVATION (ANTI-COMPOUNDING, ZERO SCARS & BREAKAGE-AS-DISCOVERY):**
  - **NEVER** "neatly work around" mysterious, abandoned, or poorly understood code — every workaround spawns a secondary dead-code stratum that compounds exponentially and makes future removal far harder.
  - **Zero Architectural Scars on Pivot:** Whenever an architectural approach or trial implementation is superseded, delete the abandoned code, unused interfaces, and obsolete bindings **in the same pivot** rather than leaving them linked into the build.
  - **Breakage-as-Discovery Rule:** IF deleting suspected dead code triggers an unexpected failure -> **NEVER** slap a symptom patch over the failure or blindly restore the deleted blob. Treat the failure as a **system-discovery signal**: trace the exact hidden dependency that relied on it, formalize the real contract/seam in the target architecture, and delete the remaining dead code cleanly.
  - **Interface-First Discovery Escape Hatch:** IF a subsystem is so saturated with incomprehensible dead/experimental code (`~30–50%+`) that bottom-up archaeology stalls -> stop mining the dead code, define the clean required interface contract directly from live caller/product requirements, validate against real flows, and sever/delete everything unreferenced by that contract. *(Throwaway non-production spikes stay isolated within the ~6-week expiry window and never merge into production paths.)*
- **TEST-ONLY CALLERS ARE DEAD CODE:** IF symbol search across all 5 KMP targets shows that the **only** callers of an internal/private production class, function, overload, or parameter are test cases -> treat it as dead speculative code and **delete BOTH the tests AND the unused production element** in the same cleanup step. *Escape Hatch:* retain ONLY for documented public library/SDK APIs, reflectively/KSP/DI/Compose-invoked entry points, or actively wired dark-launch feature-flagged paths with an active rollout ticket.
- **UNCERTAIN DYNAMIC CALLERS -> VIRTUAL GATE, SUCCESS-RATE TELEMETRY & EXTREMITIES-FIRST TRIAGE:** When reflection, dynamic routing, or opaque legacy callers make static reachability uncertain (skip in pre-release greenfield with full 5-target static visibility):
  1. Tighten all internal classes/members to `internal`/`private` and route 100% of external entry points through one narrow `Gate` class (quantifies exact contact-point coupling).
  2. Instrument the `Gate` for **BOTH call count AND success/failure outcome** (strictly redacting PII/tokens/IDs/GPS) over a window covering scheduled/low-frequency cadences — call counts alone hide always-failing dead paths.
  3. Triage **Extremities-First**: delete cold/always-failing non-critical entries from the `Gate` first (cascading inward via `TRY DELETE THEN COMPILE`), and harden or rebuild hottest paths behind the `Gate` for atomic cutover.
- **DELETE ONE COGNITIVE UNIT PER COMMIT:** Remove one dead branch, routine, toggle, or module at a time so rollback is trivial if an unexpected caller breaks.
- **3-LIFETIME CONFIGURATION GOVERNANCE (EVERY FLAG MULTIPLIES TEST SPACE BY `2×`):** Classify every flag/knob at creation:
  1. *Experimental* (rollout/beta/A/B): hard removal deadline inside the **~6-week intimacy window** after completion — never let it age into Permanent.
  2. *Transitional* (multi-month invisible legacy migration): keep **in code inside one centralized config object** paired with a Strangler Gate; once empty (`TRY DELETE THEN COMPILE`), delete toggle and old subsystem atomically.
  3. *Permanent*: retain **ONLY IF** it (a) materially expands addressable usage/product tiers OR (b) stays strictly confined to outermost presentation/styling (theme, reduced motion) — plus explicitly owned operational safety kill-switches with centralized single-seam dispatch.
- **INTIMACY-WINDOW DECAY (~6 WEEKS), DEBT-VS.-WASTE EXPIRY, FROZEN WORK & WORKING-FEATURE PRUNING:**
  - *3-Zone Intimacy Decay:* Fresh code decays into expensive *Unknown* legacy in **~6 weeks** (only continuously used utilities stay familiar) — delete temporary shims, spikes, and dormant code inside that ~6-week window.
  - *Debt vs. Waste Expiry Litmus:* A shortcut is **Technical Debt** ONLY with an explicit **expiry date/cleanup trigger**; an undated shortcut (or skipped tests/a11y/security) is **Technical Waste**.
  - *Frozen-Project Default-to-Delete & Spikes:* When completed work sits blocked from adoption -> default to **deletion within ~6 weeks** (revert code-only work onto a dated expiry branch; log scheduled teardown tickets for Room tables/endpoints/flags). Keep exploratory spikes isolated/non-prod with a ~6-week expiry and either delete or rewrite cleanly to full production standards (**NEVER** ship raw/unverified spike code to users).
  - *Working Features Must Pay for Drag:* Even bug-free working features carry ongoing 5-target maintenance drag — if drag exceeds real user value, simplify or propose deleting the working feature outright (never defend low-value code on sunk cost).
- **PRUNE TECHNICAL DRAG:** Distinguish deliberate, time-boxed *technical debt* from zero-value *technical drag* (stale shims, unused flags, tiny usages of huge dependencies)—delete drag whenever touched.

---

## 2. Design-Time Natural Efficiency & Performance-Tuning Protocol (Refactor -> Measure -> Tune)

### 2.1 Design-Time "Naturally Efficient" Discipline (Prevent Death by a Thousand Cuts)
You cannot fix pervasive slowness spread evenly across hundreds of small design choices with one late profiler pass. Apply **cost awareness at design time** without premature micro-tuning:
- **4 Fundamental Cost Cliffs (Know Orders of Magnitude):** (1) **Network RTT** (`10–100 ms`), (2) **Local storage / SQLite I/O** (`10 µs–10 ms`), (3) **Heap allocation & GC pressure** (per-frame / per-SSE-tick churn), (4) **CPU cache misses / pointer chasing** (scattered small objects vs. contiguous arrays/lists).
- **3-Tier Design-Time Complexity-Speed Gate:**
  - *Tier 1 (Equal simplicity):* ALWAYS choose the naturally faster design (e.g., avoid redundant copies/round-trips, pick `O(1)` lookup over linear scan, allocate contiguously).
  - *Tier 2 (Small hidden complexity):* Invest when the cost-benefit clearly wins and complexity stays encapsulated inside one deep module.
  - *Tier 3 (High complexity or interface uglification):* **DEFER until profiled**, EXCEPT on proven architectural critical paths (live GPS/SSE ingestion, map frame rendering).
- **Revert-Unless-Simpler Retention Rule:** After any performance edit, IF measured speedup is negligible -> **REVERT it unless the change also made the code demonstrably simpler.**

### 2.2 Post-Implementation Performance-Tuning Protocol
Micro-optimizations trade clarity for speed ("anti-refactorings"). Execute steps in **strict order**—NEVER skip ahead:

1. **Verify correctness & clean structure first:** Correctness, accessibility, and security strictly outrank speed (an unverified fast bug has zero value). Clean, idiomatic Kotlin unlocks **40%+** compiler/R8/ART/LLVM/Wasm optimizations (beating typical 15–30% hand-tuning, which often defeats optimizers).
2. **Run the Pre-Tuning Performance-Bug Audit Gate BEFORE touching algorithms or syntax:** Check for ordinary bugs masquerading as slowness:
   - Left-on hot-path debug logging or eager string formatting (per-SSE-tick / per-Compose-frame).
   - **Missing Room/SQLite indexes** on queried/joined/filtered columns (baseline hygiene, not tuning).
   - Coroutine, listener, memory, or connection leaks; synchronous polling of disconnected devices until timeout.
   - **Hidden system/platform calls inside frequently instantiated constructors or default arguments** (`Clock.System.now()`, `Uuid.random()`, `TimeZone.currentSystemDefault()`, JNI/ObjC/JS crossings on per-ping/per-frame objects).
3. **Exhaust 7-Level Lever Order & User-Throughput Priority:** Optimize end-to-end **user throughput** (fewer network round-trips, recompositions, waits) ahead of CPU microseconds, walking strictly top-down: *(1) Requirements -> (2) Architecture & upfront hot-path resource budgets (MozgoBolt live GPS/SSE/map) -> (3) Algorithms & `O(1)`/`O(log n)` data structures -> (4) I/O & platform crossings (avoid nanosecond tweaks ahead of ms DB/network I/O) -> (5) Idiomatic Kotlin for compiler/R8 optimization -> (6) Hardware (backend only) -> (7) Localized code tuning (last resort)*.
4. **Profile Precisely, Respect Multi-Stage Concurrent Pipelines, KMP Cross-Runtime Reality & Iterate Through Failure (`50–67%` Base Rate):**
   - **Multi-Stage Concurrent Pipeline Gate (Theory of Constraints & Shared Pooling):** Before single-threaded tuning in any async pipeline (SSE receive -> decode -> filter -> Room persist -> `StateFlow`/Compose), measure per-stage latency and buffer/backpressure occupancy to find the **single active bottleneck** (full input, starved output). Optimize **ONLY** the bottleneck and re-measure — **NEVER** tune upstream (inflates buffers/memory) or downstream (0% throughput gain while starved). Run stages on a shared injected `CoroutineDispatcher` pool (capacity flows automatically to the bottleneck; isolate dedicated `limitedParallelism(1)` lanes ONLY for strict ordering, state confinement, or protecting the live-location critical path).
   - Measure **CPU time** distinctly from **wall-clock/frame time** via proper benchmarks (`kotlinx-benchmark`, Macrobenchmark, platform profilers — never ad-hoc unit-test timers). Verify hot frames are active work, NOT an idle/suspend event-loop wait (**Idle-Loop Trap**).
   - **Profiler-Threshold & 100M-Iteration Gate:** Reject any tuning not worth profiling, or only visible after `10M–100M` synthetic iterations when prod runs `10–1,000×`. Beware the **Legibility Trap** (distorting architecture for easily benchmarked micro-proxies).
   - **5-Target KMP Cross-Runtime Rule & Bytecode/R8 Inspection:** Benchmark on the primary constrained target (low-end Android ART / Wasm) AND confirm zero severe regression on sibling targets (isolate target-divergent kernels behind `expect`/`actual`). On counterintuitive benchmarks, inspect generated **bytecode (`javap`), DEX, R8, or JS/Wasm output** rather than guessing.
   - **Checkpoint-and-Iterate:** Because **>50%–67%** of tuning attempts fail or regress, checkpoint before every single attempt, measure **one change at a time**, revert failed tunings immediately, and do NOT stop at a 20% win if the budget is unmet (a 2nd/3rd approach often yields 10×).
5. **4-Step Ideal Critical Path Redesign (When Algorithmic/I/O Fixes Are Exhausted on a Profiled Hot Path):**
   1. **Blank-Slate Ideal:** Sketch the minimum code required for the **single most common case** as one flat function ignoring existing class boundaries and rare cases.
   2. **Reconcile Clean Deep Structure:** Reshape real modules toward that ideal — eliminate redundant shallow pass-through layers and per-call object allocations while preserving deep encapsulation.
   3. **Collapse `N` Guards into 1 Fast-Path Sentinel:** Replace `N` repeated special-case checks (closed, empty, uninitialized, dirty) with **one pre-maintained sentinel value** checked once on the hot path; push all rare cases to an off-path slow handler.
   4. **Balance Competing Hot Paths Explicitly:** If a module has 2+ hot paths with conflicting layouts, pick the primary hot path intentionally and document the trade-off (see `kotlin-idioms/references/collections-and-efficiency.md` §7 for verified KMP hot-path patterns).

---

## 3. Quarantining Verified Hot-Spot Compromises ("Locked Area" Discipline)
IF profiling proves a structural compromise (loop fusion, 1D array flattening, lookup table, internal cache) is mandatory:
1. **Try Interface-Preserving Swaps & Local Temporary Structure Conversions First:** Prefer swapping a faster structure behind the *same* interface, or converting locally (`List` -> `DoubleArray`/indexed `Map`) strictly inside the single hot op/outside the loop and converting back so global domain types stay clean.
2. **Minimize the "Locked Area" & Quarantine in a High-Rigor Warning Package:** Extract **strictly** the minimal tuned kernel behind a narrow interface so **ZERO** surrounding business logic is dragged into the cognitively locked zone. When a module accumulates `>= 2` locked kernels, isolate them in an `internal` warning subpackage (`*.fastpath` / `*.tuned`) enforcing a **higher** verification bar (never a legacy junk drawer).
3. **Upfront Naming, Reprofiling Tax & Differential-Oracle Mandate (No "Polish Later"):** Before merging any locked kernel, finalize crisp names, document **(1) straightforward equivalent**, **(2) measured before/after benchmark delta**, AND **(3) target runtime + Kotlin/compiler version**, AND add a **differential unit/property test** proving 100% output equivalence against the straightforward reference across boundary inputs.
4. **Caching hierarchy:** Prefer external caching over pure functions -> TTL caching -> mutable internal cached field strictly as a last resort (must funnel all mutations through one atomic owner).
5. **ESCAPE HATCH (Hard Real-Time / Strict Resource Budgets):** Allocate per-subsystem resource budgets *up front in architecture* rather than randomly micro-tuning cold paths during coding.
```text
// Bad (shallow layers repeat state/bounds checks on every hot call)
function readByte(buf):
    if buf.isClosed: return Error
    return readInternal(buf)       // re-checks closed and bounds again

// Good (profiled hot path: single fast-path check; rare cases off-path)
function readByte(buf):
    if buf.pos < buf.fastLimit:    // fastLimit = 0 when closed or empty
        return buf.data[buf.pos++]
    return readSlowPath(buf)
```
