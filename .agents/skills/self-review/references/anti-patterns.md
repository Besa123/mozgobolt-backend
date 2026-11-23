# Backend Anti-Pattern Reference

A diagnostic glossary for self-review. Each entry is **symptom → remedy**. Confirm the failure mode
is genuinely present before rewriting working code.

## Agent & workflow anti-patterns

- **Shooting the messenger.** Adding `@Suppress(...)` on complexity/lint rules, weakening a test,
  or bypassing a hook instead of fixing the underlying structural smell. *Remedy:* treat warnings
  and complexity metrics as design signals.
- **Copying the neighbour / cargo cult.** Mirroring incidental complexity from an adjacent feature
  because "other features look like that." *Remedy:* reuse utilities, not boilerplate structure.
- **Defensive machinery for an unshown problem.** Adding speculative caches, coordinators, flags,
  or version layers without a concrete failure scenario. *Remedy:* name the failure and write a
  test that fails without the safeguard; otherwise omit it.
- **Programming by permutation.** Trial-and-error edits without a hypothesis. *Remedy:* state the
  root cause, verify it against the real code path, then apply one clean fix.
- **Reinventing the wheel.** Hand-rolling what stdlib, kotlinx, Ktor, Exposed, or an existing
  shared helper already does. *Remedy:* search the codebase and stdlib first.

## Architecture & OO smells

- **Lasagna code.** Forwarding layers that add zero translation, policy, or boundary value.
  *Remedy:* delete pass-through layers.
- **Speculative generality.** Single-implementation interfaces or unused parameters added "just in
  case" (outside real test/adapter ports). *Remedy:* abstract on the second real case (AHA).
- **Leaky abstraction.** A cheap-looking synchronous call hiding network I/O, DB locks, or partial
  failure. *Remedy:* make suspension, error results, and failure boundaries explicit in the type.
- **God object / Feature envy.** One service or hub packing unrelated responsibilities or reaching
  repeatedly into another object's fields (`a.b.c.d`). *Remedy:* move invariants and predicates onto
  the owning domain type; split by reason to change.
- **Anemic domain model with scattered guards.** Repeating the same null/range/state checks across
  routes, services, and repositories. *Remedy:* encode invariants in value classes and sealed types.
- **Implicit required call order (sequential coupling).** Correctness depends on callers
  remembering to call `prepare()` before `execute()`, or `start()` before `publish()`. *Remedy:*
  encode order structurally (e.g., `prepare()` returns a typed `Prepared*` token required by
  `complete()`, or fail fast with `check`).

## Readability & programming smells

- **Boolean blindness & sentinel values.** Combining nullable fields, booleans (`isEnded`,
  `hasPending`), or magic sentinels (`0L`, `-1`) to encode states, producing unreadable nested
  `&&`/`||` conditions. *Remedy:* model finite states with a `sealed interface` and exhaustive
  `when`; apply `code-craft` to simplify predicates.
- **Primitive obsession.** Passing raw `String`/`Int`/`Long`/`Double` for IDs, tokens, durations,
  or coordinates where swapping arguments compiles silently. *Remedy:* use `@JvmInline value class`
  or `kotlin.time.Duration`.
- **Deep nesting / arrow code.** Multi-level `if` pyramids hiding the happy path. *Remedy:* invert
  conditions into flat early-return guard clauses.
- **Error hiding.** Swallowing exceptions, catching `Exception` without rethrowing
  `CancellationException`, or returning empty lists/nulls on infrastructure failure. *Remedy:*
  surface expected failures via typed `AppResult` and let unexpected bugs/cancellations propagate.
- **Lava flow / dead scaffolding.** Commented-out code, obsolete migration branches, or unused
  compatibility shims left behind without a removal plan. *Remedy:* delete dead code cleanly.
- **Magic numbers / strings.** Unexplained literals embedded in business logic. *Remedy:* named
  constants with units in the name (e.g., `POLL_TIMEOUT_MILLIS` or `kotlin.time.Duration`).

## Concurrency, persistence & testing smells

- **Holding DB connections/locks across I/O or CPU work.** Running external HTTP calls or password
  hashing inside an open transaction. *Remedy:* prepare outside the transaction, then commit
  atomically (`distributed-correctness`).
- **Fire-and-forget unstructured coroutines.** Launching detached tasks that lose ordering, leak
  past scope shutdown, or swallow failures. *Remedy:* structured scopes, explicit lifecycle,
  bounded channels/queues.
- **Testing implementation, not contract.** Mocking internal steps or asserting private helpers
  instead of public observable postconditions, frame, and failure paths. *Remedy:* write
  contract-driven tests and real-DB/real-Redis integration tests for persistence/concurrency claims.
- **Weakened or happy-path-only tests.** Loosening assertions to go green or skipping edge,
  concurrent, unauthorized, and failure-recovery paths. *Remedy:* test boundaries, interleavings,
  and negative/unauthorized cases as part of "done".
