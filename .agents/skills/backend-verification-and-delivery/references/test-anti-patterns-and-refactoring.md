# Test Anti-Patterns, Refactoring Seams & Deterministic Time

Anchored to Kotlin/JVM, Ktor, Exposed, PostgreSQL. The structural patterns (functional core, Humble Object, code quadrants) plus the anti-patterns that make tests brittle.

## 1. Functional architecture and the Humble Object pattern

- **Pure (mathematical) function:** no hidden inputs (time, DB, mutable fields) or hidden outputs (mutations, exceptions); every input/output is in the signature; same input → same output. **Referential transparency** test: can the call be replaced by its return value?
- **Functional architecture = separate decisions from actions.** The **functional core** (immutable, no collaborators, only values) makes decisions; the **mutable shell** gathers inputs, calls the core, and applies returned decisions as side effects. Decisions must carry enough information for the shell to act without further deciding (shell stays dumb). Test the core exhaustively with output-based tests; test the shell with a few integration tests.
- **Functional is a subset of hexagonal.** Hexagonal: domain may mutate its own in-memory state but never touch out-of-process deps (app services do). Functional: all side effects pushed out of the core to the edges. Both enforce one-way dependencies.
- **Humble Object:** extract testable logic from framework/IO-coupled code into a pure class; the remaining wrapper glues the hard dependency to the extracted logic and has little/no logic needing tests. Implements SRP (business logic vs orchestration). Code is **deep** (complex/important) **or** **wide** (many collaborators), never both.
- **Strategic, not dogmatic:** functional architecture costs extra code and production calls; apply by complexity/importance; a mix of output/state/small-communication tests is normal.

## 2. The four code quadrants (what to test)

| | Few collaborators | Many collaborators |
|---|---|---|
| **High complexity / domain significance** | **Domain + algorithms** — test heavily (output/state) | **Overcomplicated** — split into algorithms + controllers; target zero here |
| **Low complexity / domain significance** | **Trivial** — do not test | **Controllers** — brief overarching integration tests |

- **Complexity** = explicit+implicit decision points; cyclomatic complexity = `1 + branching points` (`if (a && b)` = 3). **Domain significance** = how directly code serves client goals. **Collaborators** = mutable or out-of-process deps (explicit or implicit); immutable values don't count. 100% coverage is never the goal.
- A domain class with 1–3 in-process collaborators is fine; **out-of-process collaborators in the domain are forbidden** — delegate them to application services.

## 3. Refactoring toward valuable tests (CRM worked example distilled)

- **Active Record** (domain object persists itself / talks to DB + bus) = overcomplicated; split into an application service (orchestration + persistence) + domain classes.
- **Make implicit dependencies explicit first** (interfaces for DB/bus) — necessary but insufficient; interfaces alone don't remove out-of-process collaborators from the domain.
- **Extract application service** (controller) that loads raw data, reconstructs domain objects via **factories**, calls domain, persists, dispatches. Move reconstruction out of the controller into `UserFactory`/`CompanyFactory` (hidden-branch complexity: array indexing, casts can throw).
- **Introduce domain abstractions** (e.g. `Company` owning `changeNumberOfEmployees(delta)` + `isEmailCorporate(email)`) so `User` tells `Company`, never pulls raw data and does company logic itself. Tell-don't-ask.
- **Preconditions:** test only **domain-significant** preconditions (non-negative employee count), not technical guards (`data.size >= 3`).

## 4. CanExecute/Execute and domain events

- **Conditional logic in controllers** (three-way trade-off): domain testability vs controller simplicity vs performance — you can keep at most two. Push external reads/writes to edges (costs perf), inject out-of-process deps into domain (forbidden), or **split decision-making into granular steps the controller acts on** (recommended). A controller `if (error)` that merely acts on a domain-produced decision is not a new decision branch.
- **CanExecute/Execute:** pair every risky `Do()` with a `CanDo()` validation, and start `Do()` with `require(canDo() == null)` so bypass is impossible. Controller calls `CanDo()` first (cheap guard), then loads deps and executes. Unit-test the domain precondition; the controller branch needn't be unit-tested. Use a sealed `Result`/error type, not a string.
- **Domain events** = past-tense, immutable values emitted **only on an actual change** (`EmailChanged(userId, newEmail)`). The controller loops recorded events and dispatches; never emit for a no-op (same email). DB save may stay unconditional (DB is internal); bus messages are external contract. **Persist events in the same transaction; dispatch after commit via the outbox.**

## 5. Anti-patterns

- **Never widen visibility for tests** (`private`→`public`/`internal`/`open`/`@VisibleForTesting`). Test observable behavior only. An under-covered private method is either **dead code → delete** or a **missing abstraction → extract a class**.
- **Rare exception:** a private member that is nonetheless observable behavior via a non-public **ORM/factory contract** (an ORM-restored private constructor with an invariant). Publicize it *retaining every precondition*, or construct via reflection in tests as the ORM does. Not triggered by mere complexity/importance.
- **Never expose private state for tests** — tests get no special privileges. Assert the observable consequence (e.g. discount 0 → 5% after `promote()`), not the field.
- **Never leak domain knowledge / re-implement the algorithm in arrange** (`expected = value1 + value2`). Hard-code expected values precomputed *independently* of the SUT (domain expert or legacy/golden output). Duplicated algorithms score near-zero on refactoring resistance.
- **No code pollution:** no test-only Boolean/environment switches in production (`Logger(isTestEnvironment)`). Use an interface + real production impl + test-only fake. Test fakes live in test source sets only.
- **Never partially mock a concrete class** (`CallBase`/`spyk`/`CALLS_REAL_METHODS`) to preserve part of its behavior — that's an SRP violation. Split pure domain logic from the out-of-process gateway (Humble Object) and mock the owned interface.

## 6. Deterministic time

- Time-dependent logic produces false positives when act-time ≠ assert-time. **Stabilize time per test.**
- **Reject ambient context** (a static mutable clock with `Init(...)`/`setClock(...)`, or direct `Instant.now()`/`LocalDate.now()` in tested logic): pollutes production, and the static field is shared state between tests → integration-test territory.
- **Prefer an explicit plain value** (`Instant`) over a service. **Compromise when DI can't inject values:** inject the `Clock` at the operation boundary, read once (`val now = clock.instant()`), pass the `Instant` down through domain methods.
- Map: `DateTime.Now`→`java.time.Clock`/`Instant`; test clock = `Clock.fixed(...)`; `IDateTimeServer`→`fun interface`/`Clock`.

## 7. Kotlin/JVM anchors

- `spyk(StatisticsCalculator())` is the Kotlin partial mock to *avoid* — port the SRP split instead (pure `calculate(records)` + `DeliveryGateway` interface).
- Kotlin `internal` is module-visible; tests in the same module can still reach it — it is NOT "hidden from all clients". Prefer `private`/`private set`/sealed domain APIs.
- `data class` structural equality replaces C# `struct`/custom equality for value objects; `init { require(...) }` validates once for immutable values.
- ORM/factory private-constructor contracts: check JPA/Hibernate no-arg ctor vs Exposed entity mapping before copying the reflection-vs-public fix.
