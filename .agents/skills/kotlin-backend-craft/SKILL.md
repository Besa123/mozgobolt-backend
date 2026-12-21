---
name: kotlin-backend-craft
description: >-
  Backend engineering craft for Kotlin/JVM, Ktor, Exposed, and PostgreSQL:
  deep domain modeling, compile-time type safety, value objects, FSMs,
  Exposed/SQL authoring discipline, schema refactoring hygiene, CQS,
  resilient Kotlin idioms, golden-path harnesses, Konsist boundaries, and
  blameless review/triage rituals. Not for branching logic simplification
  (use code-craft), diff checklists (use self-review), Exposed API mechanics
  (use exposed), or formal contracts (use design-by-contract).
---

# Kotlin Backend Craft

Principal engineering craft for maintainable, type-safe, evolutionary Kotlin/JVM, Ktor, Exposed, and PostgreSQL backends — uniting domain modeling, SQL/ORM discipline, safe runtime idioms, paved-path harnesses, and team/review ergonomics.

## Activate When
- Designing or refactoring domain entities, value objects, command DTOs, permission sets, or multi-state workflows/sagas.
- Authoring Exposed repositories, native SQL queries, `psql` scripts, or evolutionary schema/routine refactors.
- Hardening Kotlin code against arithmetic, mutability, collection, observability-metadata, or resource-cleanup footguns.
- Structuring module boundaries (Hexagonal/DDD, Konsist), configuration DSLs, golden-path libraries, or team review/triage/SRE rituals.
- **Sibling boundaries:** use `code-craft` for boolean/branch simplification, `design-by-contract` for pre/postconditions & LSP suites, `self-review` for final PR diff checks, `exposed` for Exposed 1.6.2 APIs, and `safe-refactoring` for green-to-green structural mechanics.

## Tie-Breaker Order
1. **Correctness & Compile-Time Safety** — make illegal states, cross-domain swaps, and insecure wiring uncompilable.
2. **Operational & Security Safety** — atomic operations, bounded resources, non-throwing telemetry metadata, fail-closed defaults.
3. **Evolvability & Clarity** — explicit Ubiquitous Language, small focused interfaces, Rule of Three before DRY coupling.
4. **Conciseness** — minimal API surface, zero speculative abstractions, zero cargo-cult steps.

## Pre-Work Algorithm
- **Design / Implement Mode:**
  1. Frame the functional goal *before* picking a technical solution (avoid preconception traps that invent unnecessary PII).
  2. Name concrete human roles (3–5 groups, never generic "User") and align identifiers 1:1 with Ubiquitous Language.
  3. Encode invariants in types (`@JvmInline value class`, `data class`, `sealed interface`, marker interfaces, non-empty typed sets, checked integer math).
  4. Keep domain entities database-ignorant; build dynamic exact Exposed/SQL queries with explicit projections and `ORDER BY`.
  5. Separate structural refactors from behavioral changes in distinct commits; add regression tests paired with any "why-not-to-remove" security comment.
- **Audit / Review Mode:**
  1. Check for primitive obsession, public no-arg setters, redundant DTO identity claims, dual-semantics fields, and hidden getter I/O.
  2. Check SQL/Exposed for `SELECT *`, `NOT IN (nullable)`, static `col = :p OR :p IS NULL`, missing `ORDER BY`, and same-typed parameter reorders.
  3. Check runtime hygiene: `.use {}`, non-throwing observability parsing, duplicate-throwing uniqueness checks (not `singleOrNull()`), and `:detekt` (full task).
  4. Require fresh-eyes peer review on complex boundaries (mitigate Creator Blindness) and verify every ritual/guard has a real consumer.

## Binary Gates (Must Pass)
- [ ] Domain invariants enforced by immutable value objects / `private` ctors / `sealed` FSMs — zero primitive IDs, raw `Double` money, or unrestricted JavaBeans setters.
- [ ] Whole-API commands are atomic and derive `subject`/`owner` solely from authenticated context — never from request DTO fields.
- [ ] Exposed/SQL queries list explicit columns, explicit `ORDER BY`, dynamic exact predicates, and `NOT EXISTS` over nullable `NOT IN`.
- [ ] Observability metadata uses non-throwing `parseOrNull` (never aborts business writes or poison-loops outboxes) and resources close via `.use {}`.
- [ ] Full `:detekt` runs in verification gates alongside Konsist boundary checks; structural and behavioral changes live in separate commits.
- [ ] No commercial-style slogans, vague `// security!` comments, or additive numeric DREAD scores; security comments state exact failure impact and pair with a regression test.

## Hard NEVER Guards
- **NEVER** use `Float`/`Double` for exact money/accounting, unguarded intermediate integer arithmetic, or `singleOrNull()` when duplicates must fail.
- **NEVER** fire hidden DB queries inside ORM/domain property getters, use `SELECT *`, or reorder same-typed SQL routine parameters in place.
- **NEVER** persist runtime-randomized `hashCode()`, drop non-mutating collection return values, or overload one field with two semantics.
- **NEVER** let observability/tracing metadata abort a business write or poison-loop an outbox worker.
- **NEVER** trust solo self-review on complex security/concurrency boundaries, or sum DREAD dimensions into a single numeric score.

## Routing Table (Open Only What Applies)
| Task / Boundary | Reference |
|---|---|
| Value objects, compile-time security wiring, FSMs, role naming, DDD/Hexagonal boundaries, arithmetic footguns | [references/domain-modeling-and-type-safety.md](./references/domain-modeling-and-type-safety.md) |
| Exposed/SQL authoring, projections, `SET LOCAL`, `psql` hygiene, legacy DB remediation, 7 schema smells | [references/sql-exposed-and-schema-craft.md](./references/sql-exposed-and-schema-craft.md) |
| Resource cleanup, non-throwing telemetry, refactoring patterns, DRY/Rule of Three, config DSLs, `:detekt`/Konsist | [references/kotlin-reliability-and-refactoring.md](./references/kotlin-reliability-and-refactoring.md) |
| Flow, Creator Blindness, 1-page ergonomics, blameless open outcry, DREAD/Bug Bar triage, SRE/golden-path culture | [references/engineering-rituals-and-harness.md](./references/engineering-rituals-and-harness.md) |
