# Test Suite Architecture, Test Doubles & Design for Testability

Maximizing long-term test value via the Four Pillars, the 4-Quadrant Code Taxonomy, Humble Object / Functional Core architecture, exact double-legitimacy boundaries, and Database/Integration/E2E discipline.

---

## 1. The Four Pillars, Accuracy Formula & The Testing CAP Theorem

Both production code and test code are **liabilities**; retain only tests where $\text{Value} \gg \text{Upkeep Cost}$ (refactoring drag + execution time + false-alarm triage + reading cost).

### 1.1 Multiplicative Value & Accuracy Equations
$$\text{Value} = P_{\text{regressions}} \times P_{\text{refactoring}} \times P_{\text{fast}} \times P_{\text{maintainability}}, \quad P_i \in [0, 1]$$
$$\text{Test Accuracy} = \frac{\text{Signal (True Positives — bugs caught)}}{\text{Noise (False Positives — false alarms)}}$$
- **Zero-Annihilation Property:** Scoring near `0` on **any** single pillar collapses total test value to `0` (Degenerate Extremes: slow/costly E2E-for-everything, trivial/tautology tests, brittle implementation-coupled tests).
- **Temporal False-Positive Trap:** False positives hurt little on day 1 (fresh code rarely refactors), then grow until they equal false negatives in late-stage projects — causing alert fatigue ("crying wolf") and refactoring paralysis.
- **Testing CAP Theorem (Impossibility Result):** `Protection against Regressions (PR)`, `Resistance to Refactoring (RR)`, and `Fast Feedback (FF)` are mutually exclusive — any test maximizes **at most 2 of 3**.
  - **Binary Non-Negotiability of RR:** Like Partition Tolerance in CAP, **RR is binary** (either coupled to internals or decoupled; no safe middle ground). **ALWAYS maximize RR + Maintainability (M)**; slide strategically ONLY along **PR $\longleftrightarrow$ FF** across the Test Pyramid.
  - **Pyramid Shape Exceptions:** (1) Pure CRUD apps with negligible domain complexity flatten into a **rectangle or integration-heavy Trophy** (unit-testing trivial CRUD produces Extreme #2 zero-value tests). (2) Single-DB headless APIs blur integration and E2E cheaply.

### 1.2 Coverage Metrics as Asymmetric Negative Indicators
- **Good Negative Indicator:** Low coverage (e.g., `<60%` in domain core) reliably signals under-testing.
- **Bad Positive Indicator:** 100% coverage proves ZERO quality due to: (1) **Execution $\neq$ Verification** (assertion-free tests or unasserted side effects), (2) **Blindness to external-library internal branches** (`int.parse(s)` hits 100% branch coverage on `"5"` while missing `null`, `""`, overflow, non-numeric), (3) **Missing-code blindness**, and (4) **Line-coverage compaction gaming** (inlining branches inflates line coverage; Branch coverage is invariant to formatting).
- **Hybrid Discipline:** Write tests **Black-Box** (traceable to business requirements; exception: complex technical utilities); analyze gaps **White-Box** (coverage tools); write missing tests back in **Black-Box** style.

---

## 2. Four-Quadrant Code Taxonomy & Humble Object Architecture

Classify every class/method along two orthogonal axes:
- **Vertical Axis — Complexity OR Domain Significance (Logical OR):**
  - Cyclomatic Complexity $CC = 1 + \text{simple branching predicates}$ **PLUS hidden library branches** (array indexing, dynamic casts, parsing).
  - High domain significance with $CC = 1$ (e.g., straight-line billing formula) AND high complexity with low domain significance (e.g., raw-data parser) BOTH score High.
- **Horizontal Axis — Collaborator Count & Type:**
  - **Collaborator** = any **mutable** OR **out-of-process** dependency (static/ambient references count identically to injected ones!).
  - **Value / Immutable Object** = **0 collaborators** (including immutable constructor configuration fields).
  - *Out-of-Process Ban:* Any out-of-process collaborator — even behind an interface — immediately shoves domain code into **Q4 Overcomplicated**.

| Quadrant | Complexity / Domain Sig. | Collaborators | Mandatory Action |
|---|---|---|---|
| **Q1: Domain & Algorithms** | High | Few (0 to ~3 strictly in-process) | **Exhaustive unit tests** (max ROI). |
| **Q2: Trivial Code** | Low | Few (0) | **NEVER unit test** (1-line getters/ctors and compiler-generated Kotlin `data class` `equals`/`hashCode`/`copy` without custom overrides or `init` invariants = pure drag). |
| **Q3: Controllers / Glue** | Low | Many (incl. out-of-process) | **Targeted integration tests** (orchestration only). |
| **Q4: Overcomplicated** | High | Many (or ANY out-of-process) | **ELIMINATE via Humble Object refactoring** into Q1 + Q3. NEVER "fix" Q4 by merely injecting out-of-process interfaces into domain classes! |

- **Call-Graph Layer Test ROI (Blast Radius × Longevity):** Under bounded testing effort, prioritize exhaustive unit tests for **non-trivial Q1 calculations/primitives sitting lower in the call graph** (high transitive caller fan-in + low change frequency -> tests stay durable across requirements churn while hardening every upward workflow), and keep tests on rapidly changing top-layer rules lean and contract-focused. *(Does NOT override Q2: still never unit-test trivial 1-line getters or compiler-generated `data class` members.)*
- **Depth vs. Width Invariant:** Code may be **deep** (complex/domain-critical) OR **wide** (coordinating collaborators), **never both**.
- **Humble Object Unification:** Extract all decision logic into a synchronously callable, context-free Testable Component (Q1); leave a logic-free Humble shell (Q3) gluing hard-to-test boundaries:
  - *Hexagonal:* Domain (in-memory mutations OK) $\leftarrow$ Application Services (one-way inward dependency).
  - *Functional Architecture:* Functional Core (0 collaborators, 0 mutations) $\leftarrow$ Zero-branch Mutable Shell.
  - *UI / Async / Tx / Container:* `Humble Dialog` (any stateful or conditional UI), `Humble Executable` (threads/queues/processes -> synchronous `processOneRequest`), `Humble Transaction Controller` (nontransactional business methods), `Humble Container Adapter`. In KMP, ALWAYS prefer **`True Humble Object`** (separate platform-free Q1 class/function in `commonMain`) over `Poor Man's Humble Object` (widening/subclassing platform/UI classes). For `Humble Transaction Controller`, write Stage-2 shell tests proving BOTH **commit on success** (survives fresh read transaction) AND **rollback on failure** (`Saboteur` fault mid-op leaves zero partial writes). For `Humble Executable`, keep 1–2 Stage-2 smoke tests verifying lifecycle startup + delegation via a `Test Spy` asserted on the test thread plus a wiring test verifying the real production delegate is installed.
- **Architectural Trilemma (Conditional Mid-Operation I/O):** Cannot simultaneously maximize (1) Domain Testability, (2) Controller Simplicity, and (3) Performance when an external read/write depends on an intermediate domain decision.
  - *Option 1 (Eager Upfront I/O):* Keep Testability + Simplicity; pay I/O cost (only when negligible).
  - *Option 2 (Inject DB/I/O into Domain):* **FORBIDDEN** (destroys Testability -> Q4).
  - *Option 3 (Split Decisions in Controller — Default):* Mitigate controller branching with two patterns:
    1. **`CanExecute` / `Execute` Pattern:** Domain exposes `canDo(): Error?` AND enforces `Precondition.Requires(canDo() == null)` as line 1 of `do()`. Controller calls `canDo()` to skip needless I/O; omitting it fails fast immediately -> unit-test the domain precondition; skip integration-testing the controller guard.
    2. **Domain Events:** Domain records immutable **past-tense** value objects (`EmailChangedEvent`) only on meaningful state transitions; controller/`EventDispatcher` translates events to unmanaged external calls post-persistence. *(Managed DB updates do NOT need domain events; unmanaged bus/log calls DO.)*
- **Onion-Layer Observable Behavior Rule:** $\text{Public API} \equiv \text{Observable Behavior}$ (directly serves current client goal OR produces externally visible out-of-process side effect). At layer $N$, calls to in-process layer $N-1$ are **implementation details** — never mock or assert them. Keep backend architecture to **$\le 3$ layers** (Domain, Application/Controllers, Infrastructure) and break **circular callback dependencies** by returning plain value objects (introducing an interface breaks compile cycles only, leaving runtime cycles intact).

---

## 3. Three Unit Testing Styles & Functional Core Economics

Strict preference ordering: **`Output-Based` $\succ$ `State-Based` $\succ$ `Communication-Based`**.

| Style | Mechanism | RR Due Diligence | Maintainability (Hardest to Mitigate) |
|---|---|---|---|
| **1. Output-Based (Functional)** | Input $\to$ pure return value (zero hidden I/O) | **Lowest risk (Best)** | **Lowest cost (Best)** — short, zero mocks/I/O |
| **2. State-Based** | Act $\to$ assert post-state of SUT/collaborator/DB | Medium (larger state surface) | Medium (mitigate via Value Objects ONLY if genuinely value-semantic, or reused Custom Assertions) |
| **3. Communication-Based** | Act $\to$ assert outgoing calls on Mocks/Spies | **Highest risk** (brittle if mis-scoped) | **Highest cost** (mock boilerplate & mock chains) |

- **Hidden Inputs/Outputs (Disqualify Output-Based Testing):** Side effects (mutating internal fields/DB/files), thrown control-flow exceptions, and ambient/external state reads (`Clock`, DB, mutable fields). Immutable constructor config fields are **Values**, NOT hidden inputs.
- **Shell-Thinness Invariant:** Keep core input/decision DTOs close to raw platform I/O primitives so all parsing, sorting, and branching lives inside the Functional Core; make decision outputs Value Objects (`FileAction[]`, `(Decision, Error)`).
- **Pragmatic Adoption Bound:** Do not force 100% functional purity when unconditional upfront reads break latency budgets or module complexity is trivial — relax to Hexagonal (in-memory domain mutations + State-Based tests).

---

## 4. Isolation, Dependency Taxonomy & Complete Test Double Rules

### 4.1 Classical vs. London & Four-Way Dependency Matrix
Isolate **tests from each other** (parallel, arbitrary order), NEVER every class from its in-memory collaborators (London school causes overspecification and masks bloated object graphs).

| Dependency Example | Shared (across tests)? | Out-of-Process? | Volatile (env/nondet)? | Unit Test Action |
|---|---|---|---|---|
| Shared mutable DB | Yes | Yes | Yes | Push to Integration (real DB) or in-memory Fake |
| Filesystem | Yes | Yes | No | Functional Core or Fake/Integration |
| Static mutable field / reused Singleton | Yes | No | No | Eliminate sharing; inject fresh private instance |
| Read-only external API / Read-only DB | No | Yes | Yes | Double for speed (or real if fast & stable) |
| Clock / RNG | No | No | Yes | Inject explicit value / deterministic Stub |
| In-memory mutable domain object (`Store`) | No | No | No | **Use real instance** |
| Immutable Value Object / stdlib utility | No | No | No | **Use real instance (NEVER double)** |

### 4.2 Exact Mock Legitimacy Criterion & Managed vs. Unmanaged Dependencies
$$\text{Mocking is legitimate} \iff (\text{Interaction crosses application boundary}) \;\land\; (\text{Side effects are visible to external world})$$

| Out-of-Process Category | External Visibility | Integration Test Rule | 1:1 Interface Allowed? |
|---|---|---|---|
| **Managed** (app-owned DB) | **Implementation detail** (app + DB = 1 system; deploy/refactor in lockstep) | **Use REAL instance**, assert final state via fresh production query. *(If real test DB is impossible: **NEVER mock it** — write ZERO DB integration tests and rely on Q1 unit tests!)* | **NO** (inject concrete class; YAGNI) |
| **Unmanaged** (SMTP, message bus, 3rd-party API, user-visible files) | **Observable contract** (backward compatibility required) | **Mock / Spy at very last owned edge** (`IBus`, not `IMessageBus`). Verify exact wire payload, exact call count (`times(N)`), AND zero unexpected calls. | **YES** (sole valid non-abstraction reason for 1:1 interface) |
| **Hybrid DB** (private + external-shared tables) | Split by table | Real DB state assertions on private tables; mock gateway for externally read tables (or stabilize external reads behind DB **views**). | Only for unmanaged table gateway |

- **Never Mock Types You Do Not Own (Anti-Corruption Layer):** Wrap third-party unmanaged SDKs in a thin owned domain adapter; mock only the owned adapter in unit/integration tests, and write a dedicated integration test for the adapter against the real library.
- **Support vs. Diagnostic Logging:**
  - *Support Logging* (ops/business requirement) = **unmanaged observable behavior** -> wrap in `DomainLogger` (+ emit Domain Events from domain layer); mocking `IDomainLogger` (rather than raw `ILogger`) is a valid contract-fidelity escape hatch because ops care about event/data presence, not exact phrasing.
  - *Diagnostic Logging* (dev debugging) = **implementation detail** -> **NEVER test**, keep out of domain model, inject explicitly (zero Ambient Context), keep permanent logs to unhandled exceptions.

### 4.3 Five-Type Test Double Taxonomy & CQS Rules

| Double | Role (Indirect I/O) | CQS Alignment | Mandatory Rules & Traps |
|---|---|---|---|
| **Dummy** | Unused required param/field (neither CP nor OP) | N/A | Instantiate inline; **all methods MUST call `kotlin.test.fail("Unexpected call: ...")`** (`AssertionError : Error`, so `runSyncCatching`/`runSuspendCatching` and Flow `.catch` rethrow it instead of swallowing an `Exception` into `AppResult.Failure`). Strictly **NOT a Null Object** (Null Object *is* called and safely no-ops). |
| **Test Stub** | **Control Point** — injects Indirect Inputs (`Responder` valid values; `Saboteur` faults/exceptions; `Entity Chain Snipping` strictly at **existing out-of-process/port seams** — NEVER extract 1:1 interfaces on in-process domain entities to snip graphs; narrow Value Object params or use `Creation Methods` instead) | **Queries ONLY** | **NEVER assert invocations on a Stub!** Note: a `Saboteur` throwing an exception handled gracefully by SUT still uses a *Simple Success Test*, not an *Expected Exception Test*. |
| **Test Spy** | **Observation Point** — records Indirect Outputs for post-exercise assertions (+ optional stub returns) | **Commands** (at unmanaged edge) | **Prefer over Mock when:** (1) args unpredictable upfront, (2) cleaner AAA readability/assertion reuse, (3) custom equality needed, (4) **SUT runs in another thread/container swallowing exceptions** (prevents `Active Mock` *Neverfail Test*!), (5) whole-sequence inspection needed. **Call-Time Snapshotting:** defensively snapshot immutable copies of mutable arguments (`ByteArray`, mutable collections/builders) and ephemeral call-time state inside the Spy method at invocation time. **Sensitivity Upgrade:** when a Spy gains a second method accepting the same payload type, upgrade `MutableList<Payload>` to `MutableList<Observation(event, payload)>` so tests prove *which* operation fired. |
| **Mock Object** | **Observation Point** — verifies Indirect Outputs against pre-loaded expectations (+ optional stub returns) | **Commands** (at unmanaged edge) | Prefer **Lenient** over **Strict** (unless call order is contractual). MUST run final `verify()` + exact count + no-other-calls. NEVER `verify(mock).cmd(any())` when payload has construction logic — extract pure converter OR capture & assert payload boundaries. |
| **Fake Object** | Lightweight working stateful implementation (e.g., in-memory `Fake Database` ~50x faster) | N/A | Minimizes *Overspecified Software* across multi-call stateful flows. **Fidelity Decay (`1 - f^N`):** chaining `N` imperfect doubles compounds error exponentially -> place **owner-maintained**, contract-tested Fakes strictly at the **root seam** (storage, Ktor `MockEngine`, platform edge; NEVER fake pure UseCases/Reducers), seed state via public write APIs (preserving write invariants), surface production **graceful-degradation timeouts loudly in tests**, and verify fidelity with a shared LSP contract suite (`design-by-contract/references/contract-testing-and-oracles.md` §3) + real-DOC integration tests. |

- **Dual-Role Double:** Valid iff stubbed method is a Query and verified method is a *different* Command; name it as a Mock.
- **Zero-Framework Inline Lambda, `Map::getValue`, Fail-Fast Base Doubles & Concrete-DOC Subclass Ban (KMP `commonTest`):** When a stateless workflow step or UseCase takes single-operation functional capabilities (`typealias` / `fun interface`, `(K) -> V`, `(Int) -> T`, `(T) -> Boolean`), supply **1-line inline lambda doubles** (`checkExists = { true }`) OR standard Kotlin collections directly via bound method references (`headers::get`, `allowedIds::contains`, `lookup::getValue` — for 2-arg `(K1, K2) -> V`, use `Map<Pair<K1, K2>, V>` + test-private `Map<Pair<K1, K2>, V>.getValue(k1, k2)`) rather than throwaway Fake classes or non-portable mocking frameworks.
  - **Fail-Fast Missing-Key Guard (`AssertionError`, NOT `Exception`):** Attach `.withDefault { emptyList() }` ONLY when absence legitimately means empty; for unexpected keys the SUT should never query, **NEVER** return magic sentinels (`.withDefault { -1 }`) OR rely on `NoSuchElementException`/`error(...)`/`UnsupportedOperationException` (`Exception` subclasses silently swallowed by `runSyncCatching`/`runSuspendCatching` and Flow `.catch` into `AppResult.Failure`!) — attach `.withDefault { key -> kotlin.test.fail("Unexpected key: $key") }` throwing `AssertionError : Error`.
  - **Fail-Fast Base Double (`open class Unimplemented<Port>`) for Multi-Method Ports:** For multi-method port interfaces (`>= 2` methods) in framework-free `commonTest` where a single-test Stub/Saboteur/Spy only needs 1–2 methods (and a full stateful `Fake` is unnecessary), define one shared `open class Unimplemented<Port> : <Port>` whose every method calls `kotlin.test.fail("Unexpected call: <Port>.<method>")` (`AssertionError : Error`; NEVER `TODO()` or dummy `Success(Unit)`/`emptyList()`/`null`), and override ONLY exercised method(s) inline via `object : Unimplemented<Port>() { ... }` (zero `Mystery Guest`; single update point when the interface adds a method). **NEVER** create a double by subclassing a real concrete DOC (`Test Double Subclass` — un-overridden methods silently execute real I/O/state mutations; *Escape Hatch:* temporary legacy seam paired with follow-up port extraction).
  - **Action-to-Calculation Test Scope Inversion:** Mutable class-level `mutableMapOf()` fields populated by `givenX(...)` setup methods are just stateful DIY mocks. Eliminate mutable stub fields with a stateless per-test runner (`private fun resultFor(depA: Map<...>, input: Input): Output`) that constructs a fresh SUT capturing **immutable `Map`s** and runs the query in one expression (pure Output-Based test).
  - **Query-Only Scope & JVM-Proxy Ban:** Keep `Map::getValue` strictly for **Query** collaborators (use local `val sent = mutableListOf<Cmd>()` Spy lambda for unmanaged Commands, and LSP-tested Fakes for multi-op stateful collaborators). **NEVER** use JVM-only `Proxy.newProxyInstance` + `object : Api by fake()` with `TODO()` in KMP `commonTest` (breaks iOS/JS/Wasm and throws `NotImplementedError : Error`).
- **Fault-Tolerant Batch Loop Pattern:** Program `Saboteur` on middle item of `[itemBefore, throwingItem, itemAfter]` and assert BOTH error collection AND execution of `itemAfter`.
- **Mandatory Substitutable Initialization Test:** First time a DOC is doubled, write a Constructor Test proving default production wiring installs the real DOC.
- **Layer Test Reduction & Round-Trip vs. Layer-Crossing Split:** Decompose $M$ business rules $\times$ $P$ UI states ($O(M \times P)$) into $M$ Service Layer tests + $P$ Presentation Layer (`Humble Dialog`) tests = $O(M + P)$ + 1–2 top-to-bottom wiring checks. Inside Layer Tests, use **Round-Trip** execution against real in-process lower layers (or a contract-faithful stateful `Fake` at the persistence/network edge) for nominal `Simple Success Tests`, and reserve **Layer-Crossing** `Saboteur` Stubs at layer `N-1` specifically for injecting defensive cross-boundary faults (SSE drop, `401`, Room I/O error) — NEVER add strict call-count `verify` on lower-layer query Stubs. Use *Subcutaneous Tests* (below UI) as a legacy steppingstone.

---

## 5. Design for Testability, Time, Databases & Integration/E2E Boundaries

### 5.1 "Listening to Tests" — Test Friction $\to$ Production Design Defect
| Test Friction | Root Production Defect | Mandatory Refactoring |
|---|---|---|
| Huge or endlessly growing test file | Low cohesion (SRP) / missing varying-rule abstraction (OCP) | Split class; extract Strategy interface per rule |
| Many dependencies/mocks to instantiate SUT | Excessive coupling / Q4 Overcomplicated | Decompose workflow; Humble Object split |
| Failure in `ATest` traces to collaborator `B` | Leaky boundary contract | Tighten boundary; isolate fault localization |
| Urge to test `private` method or expose private field | Missing cohesive abstraction OR dead code | Delete dead code OR extract into new public collaborator class; assert downstream public behavior |
| Need `spy()` on real entity / `ArgumentCaptor` on `void` | Insufficient observability | Add domain state query (`isReady()`) OR extract pure converter / return generated artifacts |
| `virtual` + `CallBase` partial mock on concrete class | SRP violation mixing I/O and computation | Split into `IGateway` + pure `Calculator` glued by controller |
| Static calls / Singletons requiring global reset | Uncontrollable global/ambient dependency | Inject via Constructor DI; manage singletons in composition root |
| Cohesive `Test Utility Method` has zero test-specific dependencies | Missing Pit-of-Success production helper / SDK convenience | **Promote directly into production code** (shared client helper, domain builder, or caller facade) |
| Test serializes pure data into fake I/O streams/buffers (`StringReader`, `StringWriter`, `ByteArray`) and parses the buffer back to assert | SUT tangles I/O streams with a pure data calculation | Peel I/O out to the caller edge (`Introduce Parameter` on read + pure return / lazy `Sequence`); assert `expected == transform(input)` directly |

- **Dependency Substitution Ladder:** `Constructor DI` (default; mandatory whenever construction touches DOC or DOC is active) / `Parameter DI` (stateless per-call capabilities) $\succ$ **`Composition-Root DI Override`** (for deep boundary Fake swaps in fast boundary/integration suites — override ONLY the out-of-scope edge binding in a fresh test Koin graph, keeping production 100% free of service locators) $\succ$ `Legacy-Only Seams`: `Setter DI` (ONLY when legacy constructors cannot change, default construction is side-effect-free/lazy, and nothing runs between ctor and setter), `Dependency Lookup` (ONLY when retrofitting pre-existing global Service-Locator/Registry code — MUST use an in-memory configuration interface, never config files on disk, unconditionally restore prior binding in `try/finally`/`@AfterTest`, and mark tests non-parallel), or `Legacy NewCleanClass Seam` / `Object Seams`. Isolate config-file/env dependency selection inside a thin outer Humble Object. **NEVER** introduce `Dependency Lookup` (`ServiceLocator`/`KoinComponent`/`get()`) or `Substituted Singleton` in greenfield code; **NEVER** use `Test Hook`.
- **Working With Time:**
  - **NEVER** use static mutable Ambient Context (`Clock.init()`).
  - **Optimal Hybrid:** Inject time service at controller/composition edge $\to$ sample once $\to$ pass plain immutable timestamp value into pure domain logic.
  - **Callee-Shielding Escape Hatch:** Inject `Clock` into callee constructor when callers should not know or depend on time.

### 5.2 Integration, Database, Fast-Loop & Concurrency Discipline
- **Outside-In Combinatorial Pivot & Light-Touch Early Boundary Assertions:** Start a vertical slice with **one** outer boundary test asserting coarse, stable contract guarantees (hiding transient DTO/route plumbing behind a `SUT Encapsulation Method`), then **pivot inward to isolated unit tests** for all branching and edge cases — covering all branches at the outer UI/HTTP boundary causes a combinatorial explosion.
- **10-Second Fast-Suite Budget & Composition-Root Fake Swap:**
  - **Stage 1 (`<= 10s` Fast Loop) & Relative SUT Boundary Guard:** Pure `commonTest` / `jvmTest` unit tests + Composition-Root Fake-swapped boundary tests (load real DI/routing/serialization modules, overriding ONLY out-of-scope persistence/network/unmanaged edges with in-memory Fakes). **Relative SUT Boundary:** verify shared Koin test-override modules NEVER replace the SUT itself or any in-scope production collaborator (zero fake-testing-fake tautology). Exceeding 10s breaks developer flow.
  - **Stage 2 (On-Demand + CI):** Real DB integration tests, Android connected/a11y tests, screenshot suites, and bounded-timeout concurrency race tests.
  - **CLI Manual Smoke-Test Mandate:** Fakes do NOT replace smoke-testing the real wired system (actual Koin graph, real Room/Ktor config, target runtime launch) using repeatable CLI tools (`./gradlew`, `curl`, `adb`) over GUI-only tools.
- **Scope Allocation & Cross-Module Interoperability Threads (Success + Error/Recovery):** Cover all reachable edge cases in unit tests. Use integration tests strictly for **(a) the longest happy path** (touching all out-of-process dependencies, or minimal set covering all) **+ (b) cross-module interoperability threads across BOTH nominal AND error/recovery/cancellation states** (whenever a workflow spans `>= 2` modules or stateful boundaries — e.g., Auth/`SessionData` <-> Ktor SSE <-> Shift Repo <-> Reducer <-> Map UI — architectural design MUST define those control threads as explicit verification criteria, and integration tests MUST exercise cross-boundary error/recovery handoffs like mid-stream `401` -> session clear -> redirect, SSE disconnect -> backoff -> resync, or shift end -> GPS stop -> pin eviction; NEVER assume matching interfaces + green isolated unit tests guarantee interoperability; *Escape Hatch: pure single-module Q1 calculations stay unit-tested*) **+ (c) edge cases unreachable by unit tests** (set-wide DB uniqueness, external I/O failure orchestration) **+ (d) `CC == 1` Humble-Object round-trip checks** (value objects do not prevent swapping two same-type columns at the raw untyped SQL/JSON reader edge -> verify write-update-read round-trip equality across real persistence/wire boundaries).
- **Database Testing Non-Negotiables:**
  1. **Schema & Reference Data in VCS** as immutable forward migrations (binary discriminator: *can app mutate it at runtime?* NO = Reference Data; NEVER edit committed migrations except to prevent data loss).
  2. **Dedicated Local Sandbox per Dev/Runner** running the **SAME DBMS vendor as production** (ban SQLite/HSQL substitutes that diverge on dialect/constraints/locking). A `Database Sandbox` isolates **concurrent runners ONLY** (`Test Run Wars`), NOT intra-run `Interacting`/`Unrepeatable` tests (still requires ephemeral DB-per-test or `Clean-at-Start`).
  3. **$\ge 3$ Separate Transactions/UoWs per Test** (Arrange, Act, Assert) — prevents ORM first-level cache mirages hiding broken writes/mappings; Assert via independent production read path.
  4. **Ephemeral Fresh DB-Per-Test or Clean-at-Start (Never Rollback for Transaction Tests):** Prefer creating an ephemeral fresh DB/schema per Stage-2 test OR `Clean-at-Start` (`Lazy Teardown` via manual FK-ordered SQL deleting 100% regular data, 0% reference data — ONLY on a dedicated per-runner sandbox, NEVER on a shared partitioned DB; leaves failing rows inspectable for post-failure forensics). **Raw-SQL Cleanup Guards:** whenever `Clean-at-Start` bypasses the ORM/DAO, explicitly clear/invalidate any shared ORM 2nd-level cache or Room `InvalidationTracker` before Arrange; if constraints/triggers are disabled during cleanup (or bypassed by `TRUNCATE`), re-enable them before Act and keep dedicated tests exercising active constraints/triggers. Outer rollback transactions **cannot test real transaction isolation/serializability** (mask commit constraints/flush bugs; use rollback ONLY for narrow read-only DAL query tests behind a `Humble Transaction Controller` — NEVER execute implicit-commit DDL inside a rollback test, and NEVER mix committing tests into a rollback-assuming suite).
  5. **Reads vs. Writes:** Skip heavy domain/ORM wrappers for reads; integration-test only complex/critical reads. Do **NOT** write standalone tests for thin Q3 Repositories or `EventDispatcher` (cover via controller integration tests; extract complex row mappers into unit-tested Q1 factories).
  6. **Back Door Manipulation (Invariant-Drift Trap & Narrow Scope):** Prefer front-door domain factories and public SUT APIs for setup/verification so tests honor real invariants and preserve `RR`. Direct DB/DAO inserts and `InMemory*` Fake backing-store preloading **bypass creation/validation rules** and silently drift into impossible states as invariants evolve — restrict **Back Door Setup** strictly to (a) corrupted/legacy-migration/external-writer states the front door rejects, (b) Read isolation on a shared store, or (c) prohibitively slow late multi-step workflows, encapsulating schema writes behind `Creation Methods` (reusing production Room entities/DAOs where possible) with outcome-relevant fields passed visibly inline. Restrict **Back Door Verification** strictly to (a) shared-store CRUD blind spots (defeating symmetric `A <-> B` column-swap bugs on Write tests) or (b) when the sole front-door read mutates state or is prohibitively expensive (NEVER assert private storage layout in normal tests; verify unmanaged outgoing side effects at the owned edge via `Test Spy`/`Mock`).
- **Stage-2 Bounded-Timeout Nondeterministic Race-Hammer Pattern (FP vs. FN Asymmetry):**
  - *Asymmetry:* **False Positives** (flaky failures on good code) destroy suite trust and are intolerable; **False Negatives** (rarely passing despite a latent race) add **zero noise** — whenever the test fails, you have 100% proof of a real TOCTOU concurrency bug.
  - *Pattern (Stage 2 ONLY, never in the 10s fast loop):* (1) Seed liminal boundary state (`N - 1` capacity or simultaneous shift/token transition), (2) fire `>= 2` concurrent operations (`async` + `awaitAll`) against the same key, (3) assert exact exclusivity (`single` succeeds AND `single` rejects), (4) repeat with a fresh isolated key per iteration up to a bounded timeout (e.g., `30s`, calibrated above pre-fix time-to-fail). Fix read-check-write races via **serializable DB transaction**, **Unit of Work**, or **single-writer queue/actor**.
- **E2E / UI Testing Patterns:** Encapsulate locators in **Page/Screen Objects** exposing domain verbs and returning UI-agnostic DTOs (assertions stay in tests); use stable test-dedicated attributes (never brittle XPath/layout); synchronize via explicit bounded **`isReady()` waits** (NEVER `sleep()`); seed prerequisite state via fast test-only APIs (**strictly gated out of production builds**); traverse intermediate pages ONLY when that journey itself is under test.
