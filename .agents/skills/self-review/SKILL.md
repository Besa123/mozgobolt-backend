---
name: self-review
description: >-
  Skeptical senior diff self-review before handing off any backend code change or refactor. Checks
  SOLID, Law of Demeter, DRY/KISS/YAGNI/AHA, idiomatic Kotlin, flat control flow, refusing lazy
  Detekt complexity suppressions, contract/logic/concurrency hygiene, and test rigor. Use at the
  end of every non-trivial backend implementation or audit before reporting done. Not for pure doc
  typos or read-only exploration.
---

# Self-review

Read your final staged and unstaged diff, plus every new file you created, as if a skeptical senior
teammate opened the PR. Use `git status` to distinguish your changes from pre-existing unrelated
work; do not alter unrelated work. Assume your first draft has at least one readability or design
flaw and find it.

## Review checklist

- **Readability first:** do names explain *what* and *why*? Is control flow flat (early returns /
  guard clauses) instead of nested? Are compound boolean expressions simplified and extracted into
  named domain predicates (`code-craft`)? Are finite state combinations modeled as `sealed` types
  with exhaustive `when` instead of boolean flags plus nullable/`0L` sentinels?
- **No lazy suppressions:** treat `@Suppress("CognitiveComplexMethod")`,
  `@Suppress("CyclomaticComplexMethod")`, `@Suppress("TooManyFunctions")`, `@Suppress("ReturnCount")`,
  or `@Suppress("LongParameterList")` as design signals — refactor by extracting a focused domain
  type, sealed state transition, or cohesive helper rather than silencing the linter. Keep a
  suppression only when the remaining structure is demonstrably clearer than splitting it, with a
  concrete justification comment.
- **SOLID & Clean Design:** check single reason to change (SRP), extending via small abstractions
  rather than modifying stable orchestrators (OCP), behavioral subtyping across adapters and fakes
  (LSP), small focused interfaces (ISP), constructor injection of ports (DIP), and Law of Demeter
  (no `a.b.c.d` reach-through chains). Prefer the lightest Kotlin idiom (function type, `sealed`,
  extension, `by` delegation) over heavy class hierarchies — open
  [references/design-principles.md](references/design-principles.md) when making structural trade-offs.
- **Simplicity & Reuse (KISS / YAGNI / DRY / AHA):** did you hand-roll something stdlib, kotlinx,
  or an existing helper already provides? Did you introduce a speculative interface, wrapper, flag,
  or unused parameter for a single case (YAGNI)? Conversely, did you merge two concepts that merely
  look alike (AHA)? Abstract on the second real case, not the first.
- **Functional & idiomatic Kotlin:** can mutable accumulators or `var`s become clean expressions
  without sacrificing readability? Is pure domain logic separated from I/O and transactions? If a
  clever chain is harder to read than a plain loop, keep the plain loop.
- **Contracts & Logic:** verify preconditions, `old → new` postconditions, frame (untouched state),
  and invariant preservation across failure and cancellation paths (`design-by-contract`). Verify
  compound branches for equivalence, dead code, and `null`/`NaN`/empty-collection traps
  (`code-craft`).
- **Distributed, Persistence & Async Hygiene:** if the diff touches transactions, locks, clocks,
  retries, idempotency, outboxes, caches, pub/sub, or streaming, verify against
  `distributed-correctness` (and `exposed` for persistence). Confirm: structured concurrency,
  cooperative cancellation preserved, no blocking I/O on event-loop/CPU dispatchers, no DB locks
  held across network I/O or password hashing, no secrets/PII in logs or exception messages.
- **Tests:** assert observable behavior through the public API, cover edge/boundary/error and
  concurrency paths, and verify every regression test fails without the fix. Never weaken, skip, or
  special-case a test just to go green.

Fix everything in your diff that is clearly worth fixing. Do not widen scope into unrelated files:
mention pre-existing nearby issues in your handoff instead. If a smell is hard to name, check
[references/anti-patterns.md](references/anti-patterns.md).

## References (open only when needed)

- [references/design-principles.md](references/design-principles.md) — Backend SOLID, Law of
  Demeter, DRY/KISS/YAGNI/AHA, and the lightest Kotlin idioms for classic design patterns.
- [references/anti-patterns.md](references/anti-patterns.md) — Diagnostic glossary of agent,
  architecture, OO, readability, concurrency, and testing anti-patterns (symptom → remedy).
