# Kotlin Reliability, Refactoring & Harness Craft

Safe resource/error idioms, non-throwing observability metadata, refactoring separation, config DSL design, automated verification gates, and paved-path harness standards.

## 1. Runtime Reliability & Resource Hygiene

- **Exception-safe independent cleanup:** Close every stream, socket, reader, writer, or handle with `.use {}` (or independent `try/finally` blocks so one close failure never skips the next).
- **Non-throwing observability metadata:** **Never** let tracing, correlation, or metrics metadata abort a business write or poison-loop an outbox worker. Use non-throwing `parseOrNull` at enqueue and worker boundaries, backed by DB `CHECK` constraints blocking blank/control characters.
- **LSP concurrency & blocking contracts:** Implementations and test fakes must honor the port's documented blocking, suspension, cancellation, and thread-safety guarantees (no hidden blocking inside a non-blocking adapter).
- **"Zero, one, and lots" rule:** Design every API, query, cache, and UI contract explicitly for `0` items, `1` item, and huge (`N`) cardinality.
- **Never DIY pools or queues:** Reuse battle-tested runtime pools (`HikariCP`, `Lettuce`, `kotlinx.coroutines` bounded views) rather than hand-rolling lock/wait/eviction queues.
- **Explicit env-var units & OCI metadata:** Name/document units directly in env vars (e.g., `TIMEOUT_MS`, `LIMIT_BYTES`) with safe defaults, and annotate container images with standard OCI metadata labels.
- **Delete dead & flagged code:** Remove expired feature flags, dead branches, and empty-set wildcard sentinels (`emptyList()` must never silently mean "match all").

## 2. Safe Refactoring, DRY & Comments

- **Two-Hats strict separation:** Keep structural refactors and behavioral changes in **separate commits** — never mix them.
- **Coverage before refactor:** Ensure or raise meaningful behavioral test coverage *before* refactoring risky legacy paths.
- **Legacy migration patterns:**
  - *Direct:* Safe in-place change when callers are local and tested.
  - *Discovery:* Introduce `tryCreateX()` logging bad production data first before tightening validation.
  - *New API:* Add the safe API, `@Deprecated` delegate the old one, migrate callers, then remove.
- **Rule of Three over premature DRY:** Apply DRY strictly to *shared knowledge*, never coincidental text. Tolerate small duplication across BFFs/services until the third real consumer proves a stable abstraction.
- **Specific "why-not-to-remove" security comments:** State the exact invariant and failure/attack impact concisely — **never** vague `// security!` — and always pair with a regression test.
- **Intent comments:** Distinguish deliberate design trade-offs from accidental implementation quirks; maintain one consistent house style.
- **Consumer-driven contracts & doubles:** Treat consumer-driven contracts as executable behavioral specs; prefer simple stateful fakes/stubs over brittle over-specified mocks.

## 3. Configuration & Reusable Library Craft

- **Config as language design:** Prefer established hermetic DSLs (e.g., Jsonnet/CUE) over raw YAML/JSON stuffed with ad hoc templating or general-purpose scripting languages.
- **User-centric configuration:** Minimize mandatory inputs with safe (static or dynamic) defaults, keep keys aligned with operator goals, and expose low-level override escape hatches for rare cases.
- **Version shared templates/libraries:** Unit-test shared utilities (domain checks + assertions) and version them so consumers migrate independently instead of forcing risky flag-day refactors.
- **Reusable sidecar/adapter interfaces:** Keep sidecar/adapter boundaries swappable with explicit filter preconditions.

## 4. Automated Harness & Verification Gates

- **Run full `:detekt` (not just `detektMain detektTest`):** Type-resolution and rules like `OptionalUnit` are missed when running partial Detekt tasks alone.
- **Automated presubmits with auto-fix hints:** Every CI failure message should state the concrete remediation command or safe pattern, not a cryptic code.
- **Golden-path framework modules:** Encode organizational wisdom (auth guards, ProblemDetails, body limits, correlation IDs, OTel propagation, bounded rate limits) directly into reusable defaults/templates — at high change volume, neither humans nor AI agents reliably memorize prose docs.
- **Extend OTel, never wrap it:** Adopt standard semantic conventions and framework-level context propagation rather than inventing proprietary telemetry wrappers.
- **Audit deprecated APIs:** Vendors frequently deprecate insecure APIs instead of removing them — treat deprecation warnings as security/reliability triage signals.
- **Codebase habitability:** Optimize for a new engineer (or agent) landing safely in minutes without tribal knowledge.
- **Orthogonal taxonomy hygiene:** Keep independent axes separate (e.g., repo topology [monorepo/polyrepo] ≠ branching cadence [trunk-based/GitFlow]).

## 5. Temptation → Failure Trace → Sound Fix

| Temptation / Bug | Failure Trace | Sound Fix |
|---|---|---|
| `parseUuid(row.traceId)` throws in worker | Single malformed trace ID poison-loops the entire outbox batch forever. | Non-throwing `parseOrNull` at enqueue/worker + DB `CHECK` constraint. |
| Running only `detektMain detektTest` | Rules like `OptionalUnit` or type-resolved checks slip through CI. | Include full `:detekt` task in verification gates. |
| Mixing refactor + behavior change | Regression hides inside a large rename/move diff; revert drops both. | Separate structural commit from behavioral commit. |
| Empty filter list meaning "match all" | Buggy empty input silently exposes every tenant's rows. | Fail closed or use explicit typed `Scope.All` vs. `Scope.Ids(nonEmpty)`. |
| `// security - do not remove` | Next engineer sees dead-looking code and deletes it during cleanup. | Specific failure-impact comment + paired regression test. |
| Premature DRY across two BFFs | Shared abstraction grows flags and couples independent deploy cadences. | Tolerate duplication until the Rule of Three proves shared knowledge. |
