# Test Design Principles — Four Pillars, Schools, Doubles & Styles

Anchored to Kotlin/JVM, JUnit 5/Jupiter, Kotest, MockK, Exposed, PostgreSQL. Every rule here is a *timeless* testing invariant; the 2020 C#/xUnit/Moq/SQL-Server examples that motivated them are stripped.

## 1. The goal & economics of testing

- **Goal = sustainable growth**, not better design. Design improvement is a side effect. A **regression** = a feature stops working after a code change; tests are the safety net against most regressions. Software entropy grows with every change unless refactored.
- **Test code is a liability, not an asset.** Its upkeep cost is: (a) refactoring the test when production is refactored, (b) running it every change, (c) handling false alarms, (d) reading it to learn behavior. **Keep only positive-net-value tests.** "More tests" never equals better quality.
- **Coverage is a negative indicator only.** ~10% = undertesting; **<60% = certain trouble**; 100% proves nothing. It cannot see assertions, implicit state outcomes, or external-library branches. **Never set a mandatory coverage target** (70/90/100 all create perverse incentives — assertion-free tests, `try/catch` wrapping). Measure on JVM with JaCoCo/Kover; Kotlin synthetic classes, generated bridge methods, default parameters, inline functions, and coroutine machinery change line/branch accounting — treat the number as a diagnostic, never a gate.
- **Testability is a one-way signal.** Hard-to-test code ⇒ likely tight coupling (investigate the design); easy-to-test code proves nothing about quality.
- **Run tests on every change**, ideally the smallest one; tests only pay off when constantly used. Focus unit effort on the domain model; keep it isolated from infra/glue.

## 2. The four pillars (value rubric)

**value = protection × resistance × feedback × maintainability; any zero ⇒ worthless.** Score each candidate test; admit only above the team's high threshold.

| Pillar | Definition | What raises it | What kills it |
|---|---|---|---|
| Protection against regressions | Likelihood of catching a real bug | Amount of code executed, its complexity, its domain significance; assertions must validate output; include libraries/external systems in scope | Trivial code, assertion-free tests |
| Resistance to refactoring | Test survives behavior-preserving refactors | Verifying the **end result**, not internal steps | Coupling to implementation details |
| Fast feedback | Execution speed | Few/no out-of-process deps | DB/file/network calls per test |
| Maintainability | Cost to understand + run | Smaller tests; fewer out-of-process deps | Huge arrange, deep mock chains |

- **Accuracy model:** functionality-broken + test-fails = **true positive**; functionality-correct + test-passes = **true negative**; broken + passes = **false negative / type II** (missed regression); correct + fails = **false positive / type I** (false alarm). Signal (bugs found) vs noise (false alarms).
- **Dynamics:** false negatives dominate early; false positives catch up as a project ages and refactoring becomes necessary. Medium/large projects must balance both.
- **The non-negotiable:** resistance to refactoring is nearly binary — you either have it or you don't; conceding "a little" loses it all. Max out maintainability + resistance first; trade only protection↔speed (E2E trades speed for breadth; unit trades breadth for speed). Do not lean on a CAP "pick-two" analogy as a DB taxonomy.
- **Black-box by default** (from requirements/client goals). Use white-box coverage analysis only to *find* untested branches, then write black-box tests for them. Exception: high-algorithmic-complexity utility code.

## 3. Unit vs integration vs E2E

- **Unit test** = verifies **one unit of behavior**, **quickly**, **isolated from other tests**. Missing any one ⇒ **integration test**. A unit of behavior is a cohesive, domain-meaningful story (ideally explainable to a business person) — it may span many classes, one class, or one method.
- **Classical school** (default): isolate *tests* from each other (parallel/any-order safe); double only **shared** dependencies. **London school**: isolate *classes*; double all collaborators except immutable values. London's main failure is **over-specification** (coupling to implementation call sequences); its "one class at a time" and "precise bug location" benefits are misplaced — mocks hide bad design, not fix it.
- **Dependency taxonomy:** **shared** = shared between tests, lets them affect each other (static mutable field, DB); **private** = not shared; **out-of-process** = outside the process, proxy to data not in memory (usually, not always, shared); **volatile** = needs env setup or is nondeterministic (DB, RNG, clock). A read-only API is out-of-process but not shared; a per-run Testcontainers DB is out-of-process but not shared. Classify by *whether tests can affect each other's outcome*, not merely "out-of-process".
- **Integration test** covers the controllers quadrant (glue to out-of-process deps). **E2E** = deployed app, no mocks, all/almost all out-of-process deps, run from the end-user view — a late, expensive minority subset of integration tests.
- **Test Pyramid is a default, not a law.** CRUD-heavy / API-with-one-DB backends legitimately run "rectangular" (many real-DB integration tests, fewer unit, minimal E2E). The invariant that never relaxes is per-layer refactoring resistance.

## 4. Test doubles, CQS, and observable behavior

- **Test double** = umbrella term. Exactly two roles: **mock** (mock, spy) emulates+examines an **outcoming** interaction (a call that changes dependency state — send email, publish message); **stub** (stub, dummy, fake) emulates an **incoming** interaction (obtain input data). A spy is a handwritten mock; a dummy is a hardcoded value satisfying a signature; a fake replaces a not-yet-existing dependency.
- **CQS:** every method is a **command** (side effect, no return) or a **query** (side-effect-free, returns value), never both. Command double = mock; query double = stub.
- **NEVER assert interactions with a stub** — a stub call is input, not outcome. Assert the end result. A double serving both roles is still called a "mock"; the rule is only "don't verify a *stub method's* interaction".
- **Observable behavior** = an **operation** (calculation/side effect) or **state** that helps a client achieve one of its goals; everything else is implementation detail. The **public API should coincide with observable behavior**; a public member beyond it is a leak.
- **Intra-system vs inter-system:** calls between your classes are implementation detail (mock/assert = fragility). Calls to other applications are observable contract (backward-compatibility: external consumers may deploy on another schedule). **Mock only inter-system side effects visible externally.**
- **App-private out-of-process dependencies are NOT observable behavior.** The application + its database are one system; never mock your own DB (internal schema changes must not turn tests red). Mock only when the side effect is externally visible.
- **Mocks verify behavior only at the application boundary** where the interaction is externally observable — never for intra-system choreography. Individual class interactions are neuron-level detail.

## 5. Three test styles

| Style | Verifies | Resistance | Maintainability | Use |
|---|---|---|---|---|
| Output-based (functional) | Returned value; no global/internal side effect | Best | Lowest | Default when a pure function is possible |
| State-based | State after operation (SUT/collaborator/out-of-process) | Medium | Medium | When behavior mutates public observable state |
| Communication-based | Collaborator calls via mocks | Most fragile | Highest | Only for external-visible inter-system side effects |

All three are roughly equal on protection and speed (assuming no out-of-process deps). Prefer **output-based > state-based > communication-based**. Output-based requires a **pure function**: no hidden inputs (time, DB, mutable fields) or hidden outputs (mutations, exceptions); every input/output is in the signature.

## 6. AAA, fixtures, naming, parameterization

- **AAA:** arrange (SUT + deps to desired state) → act (one call, capture output) → assert (return value, final state, or calls). Name the single entry-point SUT `sut`. Delimit sections by comments or blank lines; drop comments only when the test fits AAA without inner blank lines.
- **One act, no `if`.** Multiple arrange/act/assert sections = multiple behavior units → split. An `if` in a test = verifying too much → split (no integration-test exception). A **2+ line act** is a SUT API smell: the client must remember two calls that must happen together → an invariant violation waiting to happen; encapsulate into one operation.
- **Assertion count:** "one assertion per test" is false. Assert every outcome of the one behavior; an oversized assert section signals a missing abstraction (value equality), not a reason to split.
- **Fixtures:** reuse via **private factory methods** with explicit parameters (`createStoreWithInventory(Shampoo, 10)`), never shared mutable fields or constructor setup. Constructor/`@BeforeEach` init only for fixtures used by *all* tests (e.g. a DB connection), preferably in a base class. A change to one test's setup must never break another.
- **Naming:** plain-English fact, underscores between words, no SUT method name (utility-code exception), concrete scenario, `is` not `should be`. `Delivery_with_a_past_date_is_invalid`, not `IsDeliveryValid_InvalidDate_ReturnsFalse`.
- **Parameterization:** one data row = one fact. Keep positive+negative in one parameterized method only when the input makes each case self-evident; otherwise extract a descriptive positive test and parameterize only negatives. Use `@MethodSource`/Kotest data generators when inputs aren't compile-time constants.

## 7. Kotlin/JVM anchors (translation of the .NET-origin rules)

- `[Fact]`→`@Test`; `[Theory]+[InlineData]`→`@ParameterizedTest`+`@CsvSource`/`@MethodSource` or Kotest data tests; `Assert.Equal`→`assertEquals`/`shouldBe`; `Should().BeEquivalentTo`→`data class` structural equality.
- Moq→MockK: `every { dep.query() } returns x` (stub), `verify(exactly=1) { dep.command() }` (mock), `coEvery`/`coVerify` for suspend, `just Runs` for Unit. MockK mocks final Kotlin classes; still prefer owned adapters/fakes over mocking vendor SDK types.
- `decimal`/`0.05m`→`BigDecimal`/integer minor units (never binary floating point for money); `DateTime.Now`→`java.time.Clock`/`Instant` (inject, never ambient).
- Use `data class`/sealed types/immutability to make output-based patterns easier than the C# originals; this does not change the invariants.

## 8. Fix verification, instrument fidelity & boundary oracles

- **Replay the exact failing trigger — never accept happy-path passes:** a bug fix is proven only by replaying the exact failing condition/trigger and observing the failure absent. Passing an unrelated happy path or an arbitrary retry count proves nothing.
- **Causal fix-verification triad + disturbance toggling:** in a regression suite, toggle **only** the intended fix:
  1. Unpatched reproduction fails.
  2. Fix applied passes.
  3. Fix removed fails again.
  4. Fix re-applied passes.
  When an extraneous stimulus or timing disturbance may mask a symptom, test with the disturbance **both absent and present**. If the root cause is a shared design flaw, add sibling regression coverage across affected paths.
- **Validate the test/observation instrument itself:** before trusting a green result (or empty log), verify the probe, meter, gauge, or logger is live (not a dead meter, inactive probe, stuck gauge, or conditional print hidden behind a branch). Test-harness logging and probes must emit **both** outcome branches (pass and fail) so silence is distinguishable from a broken instrument.
- **Reproducible defect-report contract:** every bug/repro report must record environment, exact build/version, ordered reproduction sequence, observed symptom, duration/magnitude, intermittency rate, timestamp, and annotated logs. Version-control build tools/toolchains alongside source so any historical build can be reproduced identically.
- **Boundary-sensitive raw oracles (not aggregates only):** averages, sums, hashes, or rolled-up metrics can mask off-by-one shifts and uninitialized tails (e.g. a 1-slot buffer shift invisible until the boundary). Assert **raw stored/generated values** at boundaries and tail slots, not only aggregate outcomes.
- **Test-scope vs. test-size:** keep *scope* (sociable unit, narrow integration, E2E) distinct from *size* (small/in-process, medium/single-host container, large/multi-host). Prefer sociable unit tests over over-mocked solitary unit tests for cohesive domain modules.

## 9. Domain-driven test shapes, BDD & nondeterministic AI evals

- **Match test shape to domain architecture** (always using pinned-major real PostgreSQL Testcontainers rather than H2/SQLite for DB-backed layers):

| Domain Modeling Pattern | Default Test Shape | Why |
|---|---|---|
| Rich Domain Model / Event-Sourced | **Pyramid** (unit-heavy) | Complex invariants live in pure in-memory aggregates/deciders |
| Active Record | **Diamond** (integration-heavy) | Persistence and business logic are intertwined; mocks lie |
| Transaction Script | **Inverted Pyramid** (E2E/API-heavy) | Shallow procedural scripts have little isolated logic to unit-test |

- **Executable BDD for core subdomains:** for high-value Core subdomains, maintain executable Gherkin/Given-When-Then behavioral specifications co-reviewed by domain experts so requirements and automated acceptance share one unambiguous vocabulary.
- **Evaluations for nondeterministic AI/LLM endpoints:** traditional exact-match unit assertions break on stochastic outputs; use an **eval harness** combining:
  - **Question evals** — factual golden datasets scored deterministically (string/schema match).
  - **Task evals** — open-ended/fuzzy workflows scored via rubric LLM-judge **plus periodic manual human sample review** (tri-state `pass`/`fail`/`maybe`).
  - **Statistical at-scale quality evals** — measure pass rates and regression confidence intervals across representative sample sizes, not single prompts.
  - **Production replay & curation** — replay sanitized production sessions against new model/prompt versions before promotion; continuously promote real production failure traces into the eval set and prune unrepresentative cases.
