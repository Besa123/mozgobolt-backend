---
name: safe-refactoring
description: >-
  Refactoring timing gates, Two-Hats structural-vs.-behavioral separation, tidyings, green-to-green
  steps, dead-code removal, and measured hot-spot tuning on Kotlin/JVM backends. Use before
  restructuring code, migrating internal APIs, or deleting dead paths; not DB schema expand-contract
  (postgres-internals-and-ops) or HTTP contract evolution (api-and-protocol-design).
---

# Safe Refactoring: Agent Execution Spec

## Activate When
- **Before editing messy code:** Decide timing (`First` / `After` / `Later` / `Never`) before touching structure.
- **Restructuring or migrating:** Pick the right move (or its inverse) and execute in small, green-to-green steps.
- **Deleting or tuning:** Retire dead code/toggles safely or optimize verified performance bottlenecks.

Sibling skills: `postgres-internals-and-ops` (zero-downtime DB schema expand-and-contract), `api-and-protocol-design` (HTTP wire contract evolution & deprecation), `self-review` (anti-patterns & SOLID/DRY/YAGNI diagnostics), `design-by-contract` (port/LSP contracts), `code-craft` (branch/predicate simplification).

## Tie-Breaker Order (Apply Strictly in Order on Conflict)
1. **Deep, cohesive modules > tiny shallow helpers.** Inline fragmented splits ("One Pile") freely before re-extracting along cleaner seams.
2. **Flat, linear control flow > clever abstraction.** Escalate from blank lines and local naming to helper extraction only when a real boundary earns its keep.
3. **Explicit, type-enforced states > runtime boolean flags and defensive checks.** Use compiler/type errors as an exhaustive refactoring checklist.

## Execution Protocol
1. **Run Timing Gate & Chesterton's Fence first (`when-and-how-much.md` §1).** IF target code is untouched, stable, throwaway, or black-box -> **STOP; DO NOT REFACTOR**. Before deleting or rewriting unfamiliar code, guards, or architecture rules, verify *why* they exist (`git log`, ADRs in `docs/adr/`, callers, tests) so valid invariants are never silently stripped.
2. **Enforce Two Hats & Separate Test vs. Production Refactoring (strict separation).** Never mix
   behavior-preserving structure changes and behavior changes in the same step/commit. **NEVER**
   refactor existing test code and production code in the same step/commit (tests have no safety net
   — prod stays frozen when refactoring tests, tests stay frozen when refactoring prod; use the
   `git stash` dance if test helper cleanup surfaces mid-feature). IF exploratory work entangles
   both -> run the 3-option Untangling Triage (`tidyings-and-small-steps.md` §1) immediately.
3. **Verify green baseline -> small reversible step -> re-verify (`<= 1h` pre-change rhythm;
   `<= 4h` integration cap).** Compile and run checks after EVERY step; never stay `> 5` minutes
   from a green, mergeable state; stop pre-change tidying at `<= 1h` (Design-Vortex breaker). IF a
   step fails unexpectedly -> **REVERT IMMEDIATELY** to last green state and take smaller steps. IF
   a feature/refactor cannot land green within **half a day (`<= 4h`)** -> dark-launch behind a
   typed feature flag or switch to side-by-side Strangler migration.
4. **Follow observed co-change (`coupled(A, B, Δ)`), NEVER speculation.** Park unrelated cleanups; do not chain endless tidyings.
5. **Stop when target change is unblocked — and finish deprecations cleanly.** Do not churn adjacent features outside task scope. For multi-PR migrations/deprecations, own caller migration (**Churn Rule**), block new legacy uses via visibility/`@Deprecated`/Konsist (`ArchitectureRulesTest`), land independently green ~200-LOC shards, and delete temporary shims completely.

## Binary Refactoring Gates (Must Pass)
- [ ] **Working Baseline:** Refactoring applied ONLY to working code (fixing bugs is NOT refactoring).
- [ ] **Economic Justification:** Tidy-first passes Time-Value (DCF) savings (`cost(tidy) + cost(change_after) < cost(change_before)`), series amortization, the 4-Factor Option-Value Gate, or strictly bounded comprehension (`when-and-how-much.md` §1).
- [ ] **Reversibility & Propagation Match:** Cheap local moves executed fast; coarse moves collapse flag dispatch to 1 seam first; high-propagation shared shapes deliberated or quarantined upfront.
- [ ] **No Broken Build:** Multi-caller migrations use shims, Strangler Fig, Branch by Abstraction, or Expand-Migrate-Contract so every step compiles.
- [ ] **No Blind Duplication Merge:** Unification passes the 4-question Co-Change Gate (`paired-refactorings-and-migrations.md` §3).
- [ ] **Clean Deletion:** Unused code, dead flags, and single-impl leftover interfaces deleted outright (never commented out).
- [ ] **Measured Tuning Only:** Every performance optimization preceded by clean structure + profiling/benchmarks (`EXPLAIN (ANALYZE, BUFFERS)` or load test); unverified speedups reverted.

## Routing Table (Open Only What Applies)
| Refactoring Task | Open Reference |
|---|---|
| Decide First/After/Later/Never, evaluate co-change coupling, size batches, check when NOT to refactor | [references/when-and-how-much.md](./references/when-and-how-much.md) |
| Apply Two Hats, pick lightest tidying move, run One Pile / anti-refactoring reset, slide safely, use compiler errors | [references/tidyings-and-small-steps.md](./references/tidyings-and-small-steps.md) |
| Choose between paired inverse refactorings, run side-by-side API migrations, evaluate duplication unification | [references/paired-refactorings-and-migrations.md](./references/paired-refactorings-and-migrations.md) |
| Delete dead code/flags safely under dynamic dispatch, run Refactor -> Measure -> Tune, flatten critical paths | [references/deletion-and-performance-discipline.md](./references/deletion-and-performance-discipline.md) |
