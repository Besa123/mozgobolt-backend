---
name: testing-craft
description: >-
  Backend testing craft: Checking + exploratory risk discovery, RIPR analysis,
  IDM/BVA/Prime-Path/FSM/CACC/MUMCUT/SQL criteria, oracles, mutation analysis, property-based
  testing, test doubles, and flake/smell diagnostics on Kotlin/JVM, Ktor, Exposed, and PostgreSQL
  Testcontainers. Use when designing, auditing, or fixing unit, DB, HTTP, or concurrency tests;
  not API contracts/LSP (design-by-contract) or security probing (threat-modeling-and-assurance).
---

# Testing Craft: Agent Execution Spec

Platform-free testing discipline adapted for Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey, and S3
backends, combining automated **Checking** (repeatable regression tripwires) with risk-driven
**Exploration** (adaptive variation-driven discovery).

## Activate When
- **Designing or writing tests:** Any new behavior, bug fix (TDD red-green-refactor), refactored
  component, algorithm, state machine, parser/grammar, SQL/Exposed query, HTTP route, or boundary
  integration.
- **Exploring risks (`Tested = Checked + Explored`):** Probing new API flows, concurrency races,
  hidden variables, CRUD/state lifecycles, restarts, partial failures, or legacy subsystems.
- **Selecting test doubles or boundaries:** Deciding unit vs. real-PostgreSQL/Valkey/S3
  Testcontainers integration vs. security probes/load tests, stub/spy/mock/fake/real collaborator,
  or refactoring hard-to-test production code.
- **Auditing or fixing suites:** Diagnosing RIPR breaks, weak oracles, pseudo-tested methods, or
  flaky, slow, brittle, obscure tests and intermittent production bugs.

Sibling skills: `design-by-contract` (`(Q, R, Frame, I)` contracts, shared port LSP suites, loop
invariants), `code-craft` (propositional logic), `distributed-correctness` (concurrency, isolation,
clocks/fencing, retries), `exposed` / `postgres-sql-and-query-craft` (real-DB query & constraint
verification), `threat-modeling-and-assurance` (paired/negative security & canary tests).

## 3-Tier Risk-Based Execution Budget (Match Rigor to Blast Radius)
- **Tier 1 — Trivial / Mechanical (`<= 20` LOC, low blast radius, pure helper/DTO mapping):**
  Focused unit/behavior test (or existing suite green) + scoped `self-review`. Skip PBT, mutation
  checks, exploratory charters, and full Testcontainers soak/probe runs.
- **Tier 2 — Standard Feature / Bug Fix (business logic, service/repo query, HTTP route, validation,
  non-destructive schema addition):** Full behavior + edge/error tests (IDM/BVA), TDD 4-question
  RED gate on bug fixes, real-PostgreSQL Testcontainers check when touching SQL/Exposed/transactions,
  and full `self-review`.
- **Tier 3 — High-Risk Core / Boundary (auth/JWT/sessions, RBAC/ABAC/BOLA, live GPS/SSE/Valkey
  fan-out, idempotency, transactional outboxes, Flyway migrations/constraints, file uploads, core
  plugins):** Full Principal battery — real-PostgreSQL/Valkey/S3 Testcontainers + concurrent
  interleaving/race tests, `design-by-contract` + `distributed-correctness` invariants, exploratory
  fault heuristics, negative/unauthorized/cross-tenant probes, PBT/metamorphic oracles where
  applicable, and independent skeptical `reviewer` pass.

## Tie-Breaker Order (Apply Strictly in Order on Conflict)
1. **RIPR Defect Detection & Resistance to Refactoring (RR) > Speed or Convenience.** RR is binary
   (testing CAP theorem): NEVER trade RR for coverage, mock convenience, or brevity; slide ONLY
   between Protection against Regressions (PR) and Fast Feedback (FF).
2. **Observable Behavior > Internal Implementation.** Test via the front door
   (`Public API == Observable Behavior`). Assert state/output on domain & managed boundaries
   (PostgreSQL, Valkey); verify interactions ONLY at unmanaged external edges (email, FCM, PubNub,
   ClamAV, HIBP).
3. **Production Testability Refactoring > Test Workarounds.** Refactor Q4 Overcomplicated code into
   Functional Core / Humble Object / DI seams — NEVER add `Test Hook` (`if (isTest)`),
   `Equality Pollution`, `For Tests Only` getters, or concrete partial mocks.
4. **Fresh Minimal Delegated Fixtures > Shared or Implicit Fixtures.** Default to `Transient Fresh
   Fixture` + `Creation Method` exposing ONLY outcome-relevant params; allow `Implicit Setup` only in
   per-fixture harness init, and `Shared Fixture` only as `Immutable Shared Fixture`.
5. **Specification-First > Structural Coverage > Mutation/PBT Escalation.** Derive inputs from
   requirements/IDM/boundaries first (catches missing-code bugs), close gaps with Branch/CACC/Prime
   Paths second, escalate to Mutation/PBT/Metamorphic Oracles on high-risk units. Kover coverage
   (>= 92% line / >= 62% branch) is a negative gap indicator, never a quality proof by itself.

## Execution Protocol (Before Finalizing Any Test Change)
1. **Classify SUT Quadrant & Level:** Q1 (Domain/Algorithms -> exhaustive fast unit), Q2 (Trivial ->
   skip), Q3 (Routes/Repositories/Adapters -> targeted Ktor `testApplication` / real-PostgreSQL
   Testcontainers integration), Q4 (Overcomplicated -> Humble Object split into Q1 + Q3 first).
2. **Choose Style & Double Boundary:** `Output-Based > State-Based > Communication-Based`. Keep real
   in-process collaborators/values; double ONLY owned ports for unmanaged external edges; prove DB
   transactions, constraints, locks, and Flyway migrations against real PostgreSQL Testcontainers
   (never trust fakes alone for DB guarantees).
3. **Model Inputs via MDTD:** Build complete, disjoint IDM (explicit params + implicit state),
   On/Off boundaries (`>=/>/<=/<` = 2 pts; `==` = 3 pts), and `BCC`/`MBCC` or `PWC` combinations.
4. **Close Structural & Logic Gaps:** Cover loops (`0, 1, >=2` iterations), compound predicates
   (`CACC` default; `MUMCUT` high-severity; `ICC` mode-overrides), FSM transitions, and SQL `NULL` /
   3VL edge cases.
5. **Verify RIPR Revealability & Mental Mutation Gate:** Assert full affected output (zero null
   oracles, zero prod-formula duplication); confirm 1-line mutations fail at least one test.
6. **Audit Smells, Determinism & Exploratory Risks:** Enforce linear AAA (zero `if`/loops in Test
   Methods), Fresh Fixtures, runtime-generated opaque test values (zero hardcoded credential/token
   literals per `AGENTS.md`), exact diagnostics, and chartered risk probing on high-risk flows.

## Binary Testing Gates (Must Pass)
- [ ] **Zero Implementation Coupling (RR = 1):** Zero mocks of in-process domain collaborators or
  managed DBs; zero `verify` calls on query Stubs; zero tests of private methods/state.
- [ ] **Linear Single-Condition Tests:** 1 Arrange -> 1 Act (1 line for business logic) -> 1 Assert;
  zero `if`/`switch`/loops inside Test Methods; one cohesive behavior per test.
- [ ] **Complete RIPR & Independent Oracles:** Full affected output asserted (zero null/no-crash-only
  oracles; zero cross-thread `Neverfail`); expected outputs independently derived (zero prod-formula
  duplication).
- [ ] **Specification + Structural Adequacy:** Valid/invalid partitions and On/Off boundaries
  covered; loops hit `0, 1, >=2`; compound guards hit `CACC`/`MUMCUT`; TDD/bug-fix tests pass the
  **4-Question RED Gate** (ran -> failed -> assertion failure -> *last* assertion).
- [ ] **Real-DB Proof for Persistence/Concurrency:** Every schema, constraint, lock, transaction, or
  SQL query change is proven against real PostgreSQL Testcontainers (check skipped-test counts).
- [ ] **Deterministic Isolation & Zero Secrets:** Order- & parallel-safe; zero ambient `Clock`/RNG/
  locale/static state; zero `Thread.sleep()`; zero hardcoded credential-, key-, or token-shaped
  literals (use `UUID.randomUUID().toString()` or `SecureRandom` at runtime).
- [ ] **Zero Test Logic in Prod & Zero Weakened Assertions:** Zero `if (isTest)`, `Equality
  Pollution`, disabled/commented tests, or exact exception-message-prose assertions.

## Hard NEVER Guards
- **NEVER** assert invocation/verify calls on a Stub (query double) or mock third-party types
  directly, in-process domain classes, value objects, or a managed DB.
- **NEVER** put `if`/`else`/`switch`/loops inside a Test Method (use Guard Assertions, unit-tested
  Custom Assertions, Test Stubs, or parameterization).
- **NEVER** use a null oracle (misses 44%–75% of failures), assert exact exception message prose
  (assert typed `AppResult.Error` / status / RFC 9457 `type`; PII checks use
  `assertFalse(msg.contains(sensitive))`), or duplicate production formulas in assertions.
- **NEVER** refactor existing test code and production code in the same step/commit.
- **NEVER** rely on in-memory fakes alone to prove SQL, Flyway migrations, unique/check constraints,
  locks, or transaction rollback behavior.
- **NEVER** hardcode dummy passwords, tokens, keys, or auth headers in tests (`AGENTS.md`).
- **NEVER** switch slow tests reflexively to a mutable `Shared Fixture`, reuse one DB transaction
  across Arrange/Act/Assert, or run `Active Mock` assertions on a worker thread (`Neverfail Test`).

## Routing Table (Open Only What Applies)
| Testing Problem / Task | Open Reference |
|---|---|
| RIPR, MDTD, IDM (`ACoC`/`ECC`/`BCC`/`MBCC`/`PWC`/`TWC`), On/Off BVA, Prime Paths, Data-Flow, FSM (`State × Event`), Logic (`GACC`/`CACC`/`RACC`/`ICC`/`MUMCUT`), Grammar & SQL criteria | [references/criteria-and-input-design.md](./references/criteria-and-input-design.md) |
| Exploratory risk discovery (`Tested = Checked + Explored`), Nightmare Headlines, hidden variables, edge heuristics (`CRUD × Heuristic`, `Goldilocks`), ecosystem faults & stopping gates | [references/exploratory-heuristics-and-fault-discovery.md](./references/exploratory-heuristics-and-fault-discovery.md) |
| Oracle laws (Direct, Differential, Consistency, Metamorphic, Approximation), Strong vs. Weak Mutation & Operators, Property-Based Testing vs. Fuzzing, RTS & CITO | [references/oracles-mutation-and-properties.md](./references/oracles-mutation-and-properties.md) |
| Four Pillars & CAP, 4-Quadrant Matrix & Humble Object, Trilemma (`CanExecute`/Domain Events), 3 Styles, Classical vs. London, Managed vs. Unmanaged, 5 Doubles (`kotlin.test.fail`), DB/Integration/E2E boundaries | [references/architecture-doubles-and-testability.md](./references/architecture-doubles-and-testability.md) |
| AAA anatomy, Domain-Fact Naming, Parameterization, Hostile-Canary Fixtures, Fixture/Value/Assertion/Teardown patterns, Erratic/Fragile/Intermittent Diagnostic Trees & Smell Refactoring Catalog | [references/test-smells-and-refactoring.md](./references/test-smells-and-refactoring.md) |
