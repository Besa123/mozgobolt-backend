# Deployment Pipeline & Release — CI, Stages, Blue-Green, Rollback

Anchored to Kotlin/JVM, Gradle, Git, GitHub Actions/Jenkins, Docker/OCI, Flyway, PostgreSQL. The delivery half of proving-and-shipping a backend: the automated path from check-in to production.

## 1. The deployment pipeline (fundamentals)

- A **deployment pipeline** is the automated implementation of build → deploy → test → release. **Any change** to executable code, configuration, host environment, or data triggers a new pipeline instance; **every check-in is a release candidate.**
- Three aims: (a) make every stage visible to the whole delivery team; (b) fast feedback so problems surface early; (c) enable self-service deploy/release of any version to any environment at the push of a button.
- **A change is not releasable by default** — the pipeline's job is to *disprove* releasability and stop unfit candidates as early as possible. Never promote a failure; "fail fast, build on success" at every stage.
- **Stop the line on any stage failure** — the whole team owns it; developers fix or revert immediately. Never let a broken build go home; never comment out a failing test.

## 2. Build once, promote the identical artifact

- **Compile/assemble exactly once** in the commit stage; store the immutable binary + metadata + reports in an artifact repository; record the source revision and a **SHA-256** digest; verify the digest at every stage.
- **Hermetic, reproducible builds & small self-contained artifacts:** pin compiler, toolchain, dependencies, and base digests so identical source yields byte-identical output with zero network/ambient-host drift; keep deployable artifacts small and self-contained.
- **Never rebuild per environment** — per-environment binaries explode special-case complexity and break fast feedback. **Separate code from configuration**: environment differences (IPs, DB/service locations) are external config selected by hostname/env var, never script forks.
- **Never commit build outputs** — they are derivatives, recreatable from the exact revision (which is itself proof your configuration management is complete). "Binaries can't be reproduced from the repo" = broken config management.
- **Bundle all runtime libraries in the artifact** — dependency managers have no place resolving on production; the artifact must run on a fresh machine without a dev toolchain. (JVM: fat JAR or OCI image.)
- **Provenance:** SHA-256 + Sigstore/cosign/in-toto + SBOM + SLSA; never MD5 for integrity/collision resistance.
- **Continuous delivery vs. continuous deployment:** *continuous delivery* keeps every green change releasable to prod with an explicit release trigger; *continuous deployment* auto-releases every green change. Favor daily **trunk-based development** over long-lived diverging branch models (e.g. GitFlow) to keep batches small and feedback fast.
- **CI security & client-weight gates:** enforce secret scanning (`gitleaks`), SAST/SCA, DAST (e.g. ZAP), and client/SPA bundle-weight budgets directly in CI (never deferred solely to pre-release manual checks); see [security-probe-and-fuzz-suites.md](./security-probe-and-fuzz-suites.md) and [supply-chain-and-container-verification.md](./supply-chain-and-container-verification.md).

## 3. Stage structure and gates

| Stage | Contents | Gate |
|---|---|---|
| **Commit** | compile, fast unit tests, static analysis, assemble binary | hard fail; <10 min ideal <5 |
| **Acceptance** | functional (business-language specs) + nonfunctional proof | hard non-deployable on failure |
| **Capacity/NFR** | capacity, security, availability, SLA | risk-based: auto-gate or human judgement |
| **Manual** | exploratory, usability, showcase, UAT, value judgement | human |
| **Release** | deploy to staging/production | operations approval |

- **Commit stage** is fast and decisive: mostly unit tests (isolated from DB/filesystem/network) + static analysis (coverage/duplication/complexity/coupling/style) + binary assembly. Feed recurring later-stage failures back into it.
- **Acceptance** is the second milestone: exercise deployed, production-like behavior against customer criteria. A candidate failing acceptance is **never released**.
- **Later stages are self-service** where judgement matters; on-demand deployment replaces the arbitrary "nightly build".

## 4. Testing strategy — Marick's quadrants (not the pyramid)

Two axes: **business-facing vs technology-facing** and **supporting the team vs critiquing the product**.

- Business-facing/support → **automated functional acceptance** (given/when/then, business language).
- Business-facing/critique → **showcases, exploratory, usability** (manual; human judgement).
- Technology-facing/support → **unit/component/deployment** tests (automated).
- Technology-facing/critique → **nonfunctional acceptance** (capacity, security, availability).

Rules: express acceptance in business language, run through a **stable public API below the UI** (UI holds no business logic; only a few UI checks); every story gets ≥1 automated happy-path acceptance test. **Unit tests isolate from DB/FS/network**; component/integration tests use real dependencies or firewalled doubles that reproduce *pathological* failures (refuse connect, accept-then-drop, never-reply, slow, oversized, garbage, refuse creds, exceptions, state-invalid responses). Test doubles: dummy/fake/stub/spy/mock — **mock roles, not implementation choreography.**

## 5. Nonfunctional requirements (NFR)

- NFRs (capacity, availability, security) are **business-critical, first-class, early, and quantified** — not a late "nonfunctional" afterthought. Start basic NFR tests near project start.
- **Capacity/performance: measure, never guess or extrapolate linearly.** Scenario-based composable capacity tests with predefined thresholds, production-like isolated env, generator no-op calibration, JVM warm-up, trend graphs. (Gatling/k6; linear extrapolation is a trap.)
- Replace fixed async `sleep` in tests with **deadline-bounded polling/events** (a small pause ≥2 orders of magnitude below the deadline); capture traces/logs/video before failing UI tests.

## 6. Deploy ≠ release — blue-green, canary, rollback & SLO gating

- **A successful release = available with zero severe defects or SLO violations.** Pre-release validation (QA/testing, staging, canarying) is a reliability control with real cost — align test depth and rollout speed to user-facing **SLIs** (so QA/interface tests and SLO monitors share one vocabulary, never two disconnected checklists).
- **Wire SLI metrics into CI/CD & rollout controllers:** expose per-release SLI regressions in CI/CD to trigger **automatic rollback**; use metric-gated progressive delivery controllers (e.g. Argo Rollouts, Flagger, Spinnaker), **feature flags / dark launches / A/B toggles**, and side-effect-safe parallel runs.
- **Avoid release freezes:** freezes queue unshipped changes into a giant batch that causes a worse second incident on thaw. Prefer **fast rollback + staggered small rollouts** over binary go/stop gates; recover from a freeze via monitoring, rollback, slower risk-tiered canaries, presubmit checks, dry-run validation, and traffic replay.
- **Deployment** (install a version) is separate from **release** (route user traffic to it). **Blue-green**: bring the new version fully up beside the old, warm it, smoke-test it, then switch traffic; rollback is a near-instant traffic switch back.
- **Canary rigor & failure modes:**
  - Compare the canary subset against a **concurrent control** cohort — never before/after time-sliced comparisons (which confound traffic/time shifts).
  - Emit **per-version/population metric breakdowns** with metric windows **`≤` canary duration** (a 5% canary serving 20% errors appears as only 1% in a whole-service aggregate).
  - **Synthetic load and traffic teeing are NOT a canary** — both have state/side-effect limits. Noninteractive/batch canaries must span at least one complete work unit with **same-pool affinity** per stage.
  - Use **risk-tiered exponential ramps** (e.g. `1% → 5% → 25% → 50% → 100%`) and **multi-region bake-time gates** before promoting across regions. Limit production to **two live versions**; every concurrently-live version must tolerate shared DB/cache/services (schema compatibility).
- **4-way probe matrix & flakiness budget:** verify health across the 4-way matrix (`{expected pass, expected fail} × {old version, new version}`) or equivalent positive/negative control probes before shifting traffic. For a suite of `N` tests run across two gates (e.g. commit + release), achieving suite flake-free probability `1 - p` requires per-test pass reliability **`r = (1 - p)^(1/(2N))`** — even tiny per-test flakiness breaks large suites.
- **Strangler Fig incremental migration:** place a routing Façade in front of legacy and new implementations, verify parity incrementally per route/tenant, and retire the legacy host only after zero live traffic and verified rollback window.
- **Rapid emergency release path (`<24h`):** maintain the exact same automated pipeline in an expedited lane (no skipped security/smoke tests, no manual SSH hotfixes) so critical security/availability fixes reach production safely in `<24h`.
- **Rollback = switch to a complete known-good version** (keep the old deployment or redeploy the exact previous passing version from the artifact repo). **Never** incremental/partial deploy or rollback — it starts from no known-good baseline and is brittle.
- **Rehearse back-out before every release**: back up the production DB + filesystem, practise restore/migrate-back, preserve the old version + evidence, and never lose post-upgrade transactions to a blind backup restore.

## 7. Pipeline implementation & measurement

- **Build the walking skeleton in iteration zero**: one commit stage (build + basic metrics + units), one acceptance stage, one push-button deploy to a production-like demo env. Then automate build → deployment → commit-stage depth → acceptance → release, incrementally.
- **One script per stage, versioned in the repo** as first-class code, co-owned by developers and operations; run independent test targets and aggregate all failures before returning a non-zero exit (never `ignoreFailures` to look green).
- **Intelligently coalesce queued revisions** (build the latest candidate, not every queued version); if the latest breaks, bisect out-of-order.
- **Measure global flow, not local activity**: the primary metric is **cycle time** (how long to deploy a one-line change, repeatably) — not LOC/defects-fixed (which gamify). Secondary: lead time per stage, build failure rate/duration, commits/day. Theory of Constraints: find the bottleneck, exploit it, subordinate others, elevate, repeat.
- **Same deployment process everywhere** — production is the least-exercised env, so reuse the exact process (which has already run hundreds of times) and narrow failures to "application config vs infrastructure vs environment config."

## 8. Kotlin/JVM anchors

- Git trunk-based dev (`main`), PRs + required checks + merge queue + branch protection; no `git://` transport.
- Gradle Kotlin DSL + wrapper + version catalogs + dependency locking + `verification-metadata.xml`; `src/main/kotlin`/`src/test/kotlin`; fat JAR/OCI image; never commit `build/` or `target/`.
- GitHub Actions (hosted runners, required status checks) or self-hosted Jenkins; OIDC workload identity for cloud, secret managers for secrets.
- Docker/OCI images, digest-pinned distroless; Testcontainers for real PostgreSQL/Valkey in CI.
