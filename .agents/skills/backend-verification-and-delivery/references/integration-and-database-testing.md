# Integration & Database Testing — Real Dependencies, Boundaries, Testcontainers

Anchored to Kotlin/JVM, Ktor, Exposed, PostgreSQL 18, Flyway, Testcontainers. Covers the "controllers quadrant" that glues the domain to out-of-process dependencies.

## 1. Integration-test scope and the longest happy path

- Integration tests cover the **controllers** quadrant (orchestration + out-of-process wiring); unit tests cover the domain/algorithms. Trivial code (untested) and overcomplicated code (refactor into algorithms + controllers) are excluded from both.
- **Cover every business-scenario edge case with unit tests; use integration tests for one happy path + only the edge cases unit tests cannot reach.** Aim for 1–2 overarching integration tests per scenario.
- **Choose the longest happy path** — the one traversing every out-of-process dependency. If none does, add tests until each external system is hit.
- **Do NOT integration-test a fail-fast edge case.** If incorrect handling crashes immediately (e.g. a missing `CanExecute` guard trips a precondition), it's obvious on first execution and corrupts nothing; the *precondition itself* still deserves a unit test. **Fail Fast** = stop at the first unexpected error; preconditions are fail-fast checks of an invalid assumption and always signal a bug.
- A test missing any unit criterion is integration; a test verifying 2+ units of behavior is integration too.

## 2. Managed vs unmanaged out-of-process dependencies

- **Managed** = fully under your control, reachable only through your app (the database). **Use the real instance.** Its interactions are implementation detail; only the final state matters (column renames/migrations must not break tests).
- **Unmanaged** = effects observable by external systems (SMTP, message bus). **Replace with mocks** and pin the communication contract (backward compatibility).
- **Hybrid** = a DB shared with other apps. Treat externally accessed tables/rows as **unmanaged** (mock/pin how you write them); treat the app-private remainder as **managed** (verify final state). Prefer an API or message bus over a shared DB; a shared DB is a poor integration mechanism.
- **Never mock a managed dependency.** If the real DB truly cannot run (legacy env only), omit DB integration tests and invest in domain unit tests — never ship a mock-DB test that only checks which repository methods were called. With Testcontainers this situation does not arise.

## 3. Mocking at the boundary (maximizing mock value)

- **Verify interactions with an unmanaged dependency at the very edge of your system** — mock the *last* application-owned type before the external system, not an intermediate domain-message wrapper. Inject the concrete wrapper and assert the actual wire text/effect. This exercises the most production code and pins the real backward-compatibility surface.
- **Prefer hand-written spies over framework mocks at the edge:** a spy (test-code double) encapsulates assertion helpers and compares *test-owned* expected literals against actual output. **Tests are auditors, not collaborators** — never build expected values with production formatters; duplicate the literal/constant in the test or the assertion becomes a tautology.
- **Exact-count + no-unexpected-call discipline:** assert both the existence of expected calls *and* the absence of unexpected/duplicate calls (`verify(exactly = n)` + confirm-no-other-calls, or a spy's `shouldSendNumberOfMessages(n)` + expected message). Zero expected calls ⇒ assert zero total.
- **Only mock types you own.** Wrap a third-party SDK in your own adapter (an anti-corruption layer) and mock that, never the vendor's types. Adapters hide SDK complexity, express domain language, and confine upgrade ripple. This does NOT apply to in-process dependencies — don't abstract "just in case" (an ORM for a private managed DB needs no mock wrapper).
- **Mock only in integration tests.** Business logic and orchestration are separate: domain is complex/unit-tested; controllers orchestrate/integration-test; only controllers talk to unmanaged deps. There is no "one mock per test" limit — the count equals the number of unmanaged deps in the operation.

## 4. Interfaces, layering, and domain boundaries

- A one-implementation class+interface pair is **not** an abstraction. Abstractions are discovered post-factum (≥2 real implementations). "Add an interface for future flexibility" is OCP/YAGNI fallacy.
- **Use an interface for an out-of-process dependency only when it must be mocked** (i.e. unmanaged deps). Inject managed deps concretely. An interface over a one-impl **domain** class is a red flag (its only purpose is mocking in-process collaborators — forbidden).
- **Explicit domain boundary:** one well-known package/module for domain logic; makes unit-vs-integration ownership unambiguous.
- **Reduce layers:** excess indirection obscures the controller/domain boundary and invites layer-by-layer mock tests. Most backends need **three**: domain, application services/controllers, infrastructure (repos/ORM/gateways).
- **Eliminate circular dependencies** by returning plain values instead of callbacks (`GenerateReport(orderId): Report`, caller consumes it) — an interface only removes the compile-time cycle, not the runtime/cognitive one.

## 5. Database testing prerequisites

- **Schema is code:** keep it in source control. Never use a "model database" as source of truth (no history, two competing sources). Reference data (lookups the app needs to operate, e.g. a `UserType` table) is part of the schema, stored as `INSERT` scripts; distinguish mutability (app-modifiable = regular data, else reference data) and forbid app mutation of reference rows.
- **State-based vs migration-based delivery:** migration-based (explicit version-to-version Flyway migrations) is required once released because it handles **data motion** (reshaping existing data) which schema-diff tools cannot infer. State-based is tolerated only pre-first-release. **Never modify a committed migration** — roll forward, excepting a data-loss-causing bad migration.
- **One DB per developer** (local, fastest); a shared DB lets tests interfere and blocks others on breaking changes.
- **Pin the PostgreSQL major version to production** (PG 18) in Testcontainers — never "version may differ".

## 6. Transaction/UoW discipline in tests

- **Atomic business operations:** "what to update" (repositories) is separate from "whether to keep" (the transaction). A mutation spanning multiple updates must commit or roll back all-or-nothing; otherwise a partial save leaves inconsistent state (e.g. `Company.NumberOfEmployees` ≠ actual employee count).
- **Never reuse a transaction/unit-of-work across test sections.** Use **at least three** — one each for arrange, act, assert — so assertions read fresh committed DB state, not an ORM identity cache or a pre-act snapshot. In Exposed/JDBC: separate `transaction { ... }` blocks/connections per section.
- **Ordering vs external effects (the outbox override):** persist domain events in the same transaction as the mutation, and dispatch external side effects **only after commit** via a transactional outbox. Never send a bus message/SMTP before commit — a rollback after send leaks an irreversible external effect.

## 7. Test-data lifecycle & cleanup

- **Run integration tests sequentially** by default (parallel requires unique data + hard cleanup); separate unit/integration collections and disable parallelism only for integration.
- **Cleanup at the start of each test** (in arrange, via a base-class hook) — fast, production-like, cannot be skipped by a crash/debugger kill (unlike end-of-test deletes). Delete regular data in FK-safe order; **preserve reference data** (migrations own schema + reference data only).
- Four cleanup options ranked: restore-backup (slow) < delete-at-end (skippable) < wrap-in-rollback (behavior mismatch) < **cleanup-at-start (best)**.
- **Never substitute an in-memory DB (SQLite/H2) for PostgreSQL** — vendor mismatch yields false positives/negatives and poor protection. Always the same DBMS (real PostgreSQL via Testcontainers).

## 8. Reads, repositories, and logging

- **Test writes thoroughly** (corruption is high-value to catch); **test only complex/important reads** (routine reads have a higher threshold). Reads need no domain model/unit tests; if tested, use a real-DB integration test.
- **Do not test repositories directly** — they sit in the controllers quadrant (low complexity + out-of-process ⇒ high cost, low incremental value over app-level integration tests). Extract mapping complexity into pure algorithms (`UserFactory`/`CompanyFactory`) and unit-test those; keep repos to simple SQL.
- **Logging:** test only **support logging** (visible to support staff/admins/customers), never **diagnostic logging** (developer-only). Express support logging via a **domain-language logger port** (`DomainLogger.userTypeHasChanged(userId, old, new)`), test it as observable behavior, and raise domain events from the domain (dispatch in the controller) rather than injecting a logger into the domain. **Inject loggers explicitly** (constructor/method arg), never an ambient/static resolver. **Never log emails/tokens/PII** — user IDs only.
- Structured logging decouples capture from rendering (message template + parameters); on JVM use SLF4J parameterized logging + Logback JSON + OTel, not the .NET template-hash mechanics.

## 9. Test-double fidelity, service contracts & safe in-prod checks

- **Test-double ladder:** prefer `real dependency → canonical in-memory fake (shared with owner) → contract-tested stub/mock → bare stub/mock`. Never rely on an ad-hoc fake whose semantics diverge from the real service; build **peer fake exchanges** (record/replay or bidirectional contract tests proving fake and real peer emit identical responses/errors).
- **Emulator constraint fidelity:** an emulator/QA fixture that mimics API signaling without enforcing real production constraints (uniqueness, FKs, locking, authZ, pagination limits, size caps) masks real defects. Assert that every passing test configuration actually exercised the constrained path it claims to cover.
- **Hermetic vs synthetic-data integration tests:** prefer hermetic local/containerized suites with synthetic data generators; **ban production PII database snapshots** in dev/CI. When prod-like scale or skew is required, use scrubbed/anonymized synthetic full-dataset fixtures.
- **Stubbed service tests & CDCs over cross-team E2E pile-ups:** keep a healthy `~10:1` unit/contract-to-E2E heuristic rather than an inverted "snow cone". Replace brittle shared-staging cross-team E2E suites (which cause version-lockstep release pile-ups) with local stubbed service tests (WireMock/mountebank/Testcontainers) plus **Consumer-Driven Contracts (Pact / Spring Cloud Contract)** verified in provider CI. Split request and response conformance checks so additive evolution stays testable.
- **Flaky test zero-tolerance & recovery focus:** treat flaky tests as production-grade defects (never normalize reruns-until-green). Balance **MTBF** (preventing failure) with **MTTR** (fast rollback/diagnosis) rather than relying solely on slow E2E gates.
- **Safe in-production verification:** use **isolated synthetic canary accounts** (tagged test tenants/GDPR canary accounts) with hard safeguards so synthetic checks never charge real cards, pollute analytics, or trigger external user notifications.

## 10. Database CI suites, migration parity & tiered restore drills

- **Full database CI suite matrix:** run (1) metadata/schema checks, (2) functional/constraint tests, (3) scrubbed full-dataset scale/skew tests, (4) downstream-consumer compatibility tests, and (5) operational readiness tests (locks, timeouts, permissions).
- **Migration apply→rollback→reapply quick test:** in ephemeral CI (before release), prove every reversible migration executes `apply → rollback → reapply` cleanly with identical resulting schema/metadata; keep **production** rollbacks forward-safe (expand-contract + known-good app version) and never mutate an applied migration.
- **Mixed-version CRUD & dual-run migration parity:** test CRUD paths while old and new app versions run concurrently against the transitional schema; for storage/engine/service migrations, run **dual-run parity** comparisons (old vs new reads/writes) until zero unexplained diffs hold over a representative window.
- **Tiered restore validation & continuous drills:** never mark a backup "good" on exit code 0 alone. Automate continuous restore drills (including **production-scale partial restores**) with tiered verification:
  1. Metadata/manifest/schema checksums.
  2. Clean DB startup and WAL/recovery completion.
  3. Replication connection establishment (where applicable).
  4. Data checksums, row counts, latest-ID continuity, and sample application reads.
- **Shared integrity/recoverability ownership:** treat data integrity and recoverability as cross-team responsibilities; fund automated validation pipelines and recovery APIs early, tracking stopgap integrity anomalies and manual-recovery toil to justify investment.

## 11. Messaging, async pipelines & telemetry contract verification

- **Pipes-and-filters `Test Message` isolation:** inject targeted synthetic `Test Message` payloads per pipeline stage (using a `Messaging Gateway` + in-memory `Service Stub`/`MockQueue` for deterministic brokerless unit tests).
- **Purge / ephemeral reply queues:** use channel purgers or unique ephemeral reply queues per test run so stale messages never produce phantom replies across tests.
- **Bottom-up ordering & topic taps:** verify message transforms reverse-dependency (bottom-up from sinks/adapters); attach non-intrusive pub-sub topic tap listeners to inspect fan-out payloads without changing consumer offsets.
- **Active synthetic safety & stage fault injection:** ensure production synthetic `Test Message` headers/flags short-circuit billing, ledger, and irreversible external DB side effects; exercise DLQ/retry/backpressure with a fault-injecting filter (`RandomlyFailingFilter`).
- **Micrometer-to-Prometheus metric export proof:** test metric registration against **`PrometheusMeterRegistry.scrape()`** (never `SimpleMeterRegistry` alone — it hides naming/suffix bugs such as `.total` → `_total_total` double-suffixing in Prometheus exposition output).
- **Alert-rule validation:** validate Prometheus configs and alert rules in CI with **`promtool check config`** and **`promtool test rules`**, using scrape-cadence-realistic `interval` values (e.g. `1m`, never `1h`, because Prometheus's 5m lookback delta falsely resets `for:` timers under coarse synthetic intervals).

## 12. Kotlin/JVM anchors

- `DbContext`/`SaveChanges` (EF Core dirty-tracking) ≠ Exposed: Exposed executes inside an explicit `transaction { ... }`; no silent deferred writes, but a transaction owner is still required for atomicity. JDBC/Exposed `commit()`/`rollback()` map transactional `Commit`/`Dispose` semantics.
- Testcontainer the real PostgreSQL 18 image; reuse containers/images; measure the parallel/serial trade-off in the target CI rather than assuming "always serial".
- Object Mother (factory methods with default args) vs Test Data Builder (fluent `.withEmail(...).build()`) — Kotlin default/named args make Object Mother ergonomic; either is fine, pick per style.
- Assertion helpers: top-level extension functions or matcher libraries; never add production-only methods just for tests.
