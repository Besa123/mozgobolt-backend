---
name: backend-verification-and-delivery
description: >-
  Design, implement, and audit test suites, integration/database testing, and release delivery on Kotlin/JVM,
  Ktor, Exposed, PostgreSQL, Valkey/Redis, S3, and Docker/Testcontainers. Use for the four-pillar test-value
  rubric, mock/stub and observable-behavior boundaries, real-PG integration testing, schema/upgrade/rollback and
  concurrency/soak/load tests, digest-pinned builds, SBOM/container scanning, and canary/blue-green/feature-flag
  rollouts. Not for testing-craft, api-and-protocol-design, or threat-modeling-and-assurance.
---

# Backend Verification & Release Delivery: Agent Execution Spec

Principal-level discipline for proving a Kotlin/JVM backend correct *and* shipping it safely: real-dependency test design, integration/database testing, and release/CI/supply-chain delivery. Anchored to Ktor, Exposed, PostgreSQL 18, Valkey/Redis, S3, Docker/Testcontainers.

## Activate When
- **Test design & value:** choosing what/how to test, four-pillar rubric, coverage as a gate, classical vs London/mocking, mock/stub taxonomy, observable-behavior boundaries, test styles, AAA/fixtures/naming/parameterization, or refactoring toward testable code.
- **Integration & database testing:** real managed vs unmanaged dependencies, longest-happy-path selection, real PostgreSQL/Testcontainers suites, transaction/UoW discipline, migration/upgrade/rollback tests, or test-data lifecycle.
- **Test anti-patterns & determinism:** test-only visibility/state/production switches, concrete-class partial mocks, clock/time injection, functional core / Humble Object seams, domain events, or deterministic concurrency/soak tests.
- **Security probes, formal verification & supply chain:** offensive API probe suites (BOLA/BFLA/BOPLA/JWT/injection/SSRF mapped to OWASP API Top 10:2023), fuzz/crypto-vector testing, spec-first model checking (safety/liveness, atomicity, fencing), load/soak/chaos/fault-injection testing, and SBOM/VEX/SLSA/admission/NetworkPolicy/seccomp verification.
- **Release delivery & supply chain:** the deployment pipeline (build-once-promote, CI, commit/acceptance/NFR stages), configuration/infrastructure-as-code, data/migration decoupling, dependency pinning, blue-green/canary rollout + rollback, reproducible digest-pinned builds, SBOM/OSV/container scanning, and secret-scanning/CodeQL CI gates.

Sibling boundaries: `testing-craft` (pure test-design craft: RIPR/IDM/BVA/oracles/mutation/property tests), `api-and-protocol-design` (HTTP contracts, OpenAPI), `distributed-correctness` (MVCC/clocks/fencing/outbox semantics), `exposed` (ORM recipes), `postgres-internals-and-ops` (schema/migration/DDL craft), `safe-refactoring` (green-to-green structural refactors).

## Tie-Breaker Order (Apply Strictly on Conflict)
1. **Real-dependency correctness > test speed or convenience.** A real PostgreSQL/Valkey/S3 test beats a mock that hides a boundary; never substitute SQLite/H2 for PostgreSQL.
2. **Refactoring resistance > regression breadth.** A test that survives refactors is worth more than one that executes more lines but couples to implementation; resistance is non-negotiable.
3. **Observable behavior > implementation detail.** Verify end results and externally visible side effects, never internal call choreography; public API must equal observable behavior.
4. **Commit-before-effect > eager dispatch.** External side effects dispatch only after the DB commit via the outbox; never send before commit.

## Pre-Work Algorithm
### Mode A: Designing or Implementing Tests
1. **Classify each test target** by the four quadrants (domain/algorithms vs trivial vs controllers vs overcomplicated) and pick unit vs integration per the boundary rules; open only the matching reference(s).
2. **Apply the four-pillar rubric** (value = protection × resistance × feedback × maintainability); admit only above-threshold tests; never set a coverage target.
3. **Fix the seams first** if code is overcomplicated: extract a functional core / Humble Object, inject `Clock`/values, keep out-of-process deps out of the domain.
4. **Write real-DB integration tests** for controllers: real managed deps, mocked unmanaged deps at the last app-owned boundary, separate UoW per arrange/act/assert, cleanup at test start.

### Mode B: Auditing or Reviewing Existing Tests
1. **Trace each test to a business requirement**; flag tests that can't be traced (implementation-coupled), assertion-free tests, and tests that mock the app-private DB or intra-system calls.
2. **Open only the reference(s) covering the touched boundary** and report concrete findings (`Violated Invariant`, `Exact Failure Trace`, `Structural Fix` + regression test).

## Binary Gates (Must Pass)
- [ ] **Four-pillar admission:** every test scores non-zero on protection, resistance, feedback, maintainability; no tautology/trivial/assertion-free tests; no coverage-number target.
- [ ] **Observable-behavior boundary:** every test traceable to a business goal; no assertion of stub interactions or intra-system calls; mock only unmanaged deps at the last app-owned boundary with exact-count + no-unexpected-call checks.
- [ ] **Real-dependency integration:** real PostgreSQL 18 (Testcontainers), migration-based schema + reference data in VCS, one DB per developer, ≥3 transactions per test (arrange/act/assert), cleanup at start in FK order, no in-memory DB substitute.
- [ ] **Determinism & isolation:** inject `Clock`/`Instant` (no ambient static clock); tests parallel/order-independent; no test-only production switches/visibility/state; no concrete-class partial mocks.
- [ ] **Commit-before-effect:** domain events persisted in the same transaction and dispatched only after commit (outbox); no external send before commit.
- [ ] **Build-once promotion:** one immutable, hash-verified (SHA-256) artifact promoted through every stage; no per-environment rebuild; config externalized and versioned; runtime libraries bundled, never resolved on production.
- [ ] **Pipeline green discipline:** every check-in triggers the pipeline; commit stage <10 min; any stage failure stops promotion; acceptance (business-language specs on a production-like env) is a hard non-deployable gate.
- [ ] **Deploy/release separation & safe rollback:** blue-green/canary with smoke test before traffic; rollback = switch to a complete known-good version (never incremental); rehearsed DB restore + migration back-out.

## Hard NEVER Guards
- **NEVER** use coverage as a goal/gate, ship assertion-free tests, or re-implement the production algorithm in a test's arrange.
- **NEVER** mock the app-private database or verify intra-system/domain-internal calls; **NEVER** substitute SQLite/H2 for PostgreSQL or let the PG major version drift from production.
- **NEVER** dispatch an external side effect (bus/SMTP) before the DB commit; **NEVER** assert interactions with a stub.
- **NEVER** widen visibility (`public`/`internal`/`open`/`@VisibleForTesting`) or expose private state just for tests; **NEVER** add test-only production switches/branches; **NEVER** partially mock a concrete class to keep part of its behavior.
- **NEVER** use an ambient/static mutable clock; **NEVER** let a test depend on the wall clock moving between act and assert.
- **NEVER** log emails/tokens/credentials/PII in tests or support logging — user IDs only.
- **NEVER** rebuild per environment, commit build outputs, or let production resolve dependencies at runtime; **NEVER** use MD5 for integrity/provenance.
- **NEVER** hand-edit test/staging/production (all env changes via automation from VCS); **NEVER** check secrets into VCS or hardcode them.
- **NEVER** use incremental/partial deploy or rollback — only complete known-good versions; **NEVER** edit an applied migration or use long-lived diverging branches as the default integration strategy.

## Routing Table (Open Only What Applies)
| Task or Boundary | Open Reference |
|---|---|
| Four-pillar rubric, coverage economics, classical vs London, mock/stub/CQS, observable behavior, three test styles, AAA/fixtures/naming/parameterization | [references/test-design-principles.md](./references/test-design-principles.md) |
| Integration scope + longest happy path, managed vs unmanaged deps, mocking at the boundary, interfaces/layers/cycles, DB schema/migration/Testcontainers, UoW per section, cleanup, reads/repos/logging | [references/integration-and-database-testing.md](./references/integration-and-database-testing.md) |
| Functional core / Humble Object, four code quadrants, refactoring seams, CanExecute/Execute, domain events, private-method/private-state/domain-leak/code-pollution/partial-mock anti-patterns, deterministic time | [references/test-anti-patterns-and-refactoring.md](./references/test-anti-patterns-and-refactoring.md) |
| Deployment pipeline (build-once-promote, CI, commit/acceptance/NFR stages), Marick quadrants, blue-green/canary, rollback, walking skeleton, cycle-time measurement | [references/deployment-pipeline-and-release.md](./references/deployment-pipeline-and-release.md) |
| Configuration management / everything-in-VCS, infrastructure-as-code, secrets/provenance (SHA-256/SBOM), DB migration expand-contract, dependency pinning/DAG, trunk-based dev, risk/change management | [references/configuration-infrastructure-data-and-dependencies.md](./references/configuration-infrastructure-data-and-dependencies.md) |
| DORA four key metrics (deploy frequency/lead time/MTTR/change-failure rate), no speed-stability tradeoff, CD capabilities, loose coupling, shift-left security vs CAB, Westrum culture, lean management, evidence discipline | [references/delivery-performance-and-metrics.md](./references/delivery-performance-and-metrics.md) |
| Offensive API security-probe playbook (BOLA/BFLA/BOPLA/JWT/injection/SSRF, baseline+oracles, wide-then-deep fuzzing, finding→regression-probe), GraphQL, rate-limit attribution | [references/security-probe-and-fuzz-suites.md](./references/security-probe-and-fuzz-suites.md) |
| Spec-first model checking (TLA+): Init/Next/Invariant/Temporal, safety vs liveness, atomic check-and-act, fencing/leases, refresh-rotation/idempotency/outbox/sync-cursor/SSE-conflation/dual-write migrations as specs | [references/formal-spec-and-state-machine-verification.md](./references/formal-spec-and-state-machine-verification.md) |
| Load/soak/chaos/fault-injection: peak-SLO/impulse/hysteresis, longevity + idle windows, hostile/uncached loads, traffic replay, Toxiproxy/Jepsen/tc netem/dm-flakey, 5 chaos prerequisites, degraded-mode canaries, Game Days, synthetic probes/`4xx`, native `fork()`/`EPOLLET`/`io_uring` edge tests | [references/load-soak-chaos-and-fault-injection.md](./references/load-soak-chaos-and-fault-injection.md) |
| Supply-chain, container & admission verification: SPDX 3.0/CycloneDX 1.7 SBOMs, multi-platform distro-advisory CVE + signed VEX, 24h rescans, immutable image/log-strip gates, IaC/GitOps scanning, SLSA v1.2/in-toto/Sigstore/CEL admission, active CNI `NetworkPolicy` & seccomp regression tests | [references/supply-chain-and-container-verification.md](./references/supply-chain-and-container-verification.md) |
