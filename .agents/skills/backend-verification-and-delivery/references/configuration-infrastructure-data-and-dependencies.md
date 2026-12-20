# Configuration, Infrastructure, Data & Dependency Management

Anchored to Kotlin/JVM, Gradle, Git, Docker/OCI, Terraform/OpenTofu/Kubernetes, Flyway, PostgreSQL. The "everything reproducible" foundation under a delivery pipeline.

## 1. Configuration management — everything in version control

- **Configuration management** = storing, retrieving, uniquely identifying, and modifying every artifact relevant to the project and their relationships. Five self-tests: (a) can I reproduce any environment exactly (OS + patches + network + stack + app + config)? (b) can I make an incremental change to any item and deploy it anywhere? (c) can I trace each change — what/who/when? (d) do I satisfy compliance? (e) does the strategy help or block efficient delivery?
- **Keep absolutely everything in VCS**: source, tests, DB create/upgrade/downgrade scripts, build/deployment/network/firewall/DNS scripts, libraries, toolchain, docs, release plans, risk logs. One **build identifier** references every piece for any build. A new team member checks out and runs **one command** to build+deploy to any environment.
- **Never commit build outputs** (binaries are recreatable derivatives; committing them forks revision identity). "Version control = freedom to delete" — any wrong decision is recoverable.
- **Configuration is code**: a config difference can change code paths. Adding config to VCS alone is an enormous step (VCS alerts you to inadvertent changes); the next step is having automation *apply* config rather than typing it into consoles.

## 2. Environment & infrastructure as code

- **Environments are reproducible baselines created by automation** — never hand-edited. Test/staging/production are applied from version control; production is locked down so app/config/OS stack/network/state change **only** through the automated process (only then can you audit/diagnose/repair predictably).
- **Infrastructure-as-code:** declarative, idempotent, **versioned, parameterized, pre/post-tested**, autonomic, and reproducible-from-scratch (Terraform/OpenTofu, Kubernetes/GitOps). Mirror production with a **production-like test sandbox** using the same management technique and config shape.
- **Pin build tools & toolchains:** version-control compilers, SDKs, Gradle wrapper, container builders, and test runners so any historical release can be rebuilt verbatim for defect reproduction or hotfixes.
- **Preventive config-as-code validation:** validate config schemas, policy invariants, and semantic constraints in CI before deploy (see [supply-chain-and-container-verification.md](./supply-chain-and-container-verification.md) for IaC/GitOps scanning, SBOM/VEX, and admission gates).
- **Known-good release provenance** = build (binaries) + config + environment baseline/VM-or-container template. An environment/baseline change triggers a new pipeline; production uses exactly the tested baseline.
- **Never hand-deploy or hand-edit production**; every change is scripted, tested, approved, and audited. At a glance you must see the currently-released version of every component.

## 3. Secrets & provenance

- **Never check secrets into VCS or hardcode them.** Secrets come from a secret manager (Vault/SOPS/cloud secrets) or CI OIDC workload identity; automated deployment identities, not "the user types a password".
- **Integrity/provenance = SHA-256 + Sigstore/cosign/in-toto + SBOM + SLSA.** MD5 is collision-broken — never for integrity or audit. Pin images by digest, actions by SHA, downloads by checksum.

## 4. Database migration (decoupled from app deployment)

- **Version the database with ordered, VCS-stored init + migrations**; app and schema versions are explicit; never edit an applied migration (roll forward).
- **Decouple migration from app deployment**: a **transitional app version tolerates both old and new schema**; deploy forward oldest→newest; run **3-phase expand-contract (`Prepare → Activate → Cleanup`)** (add column/index → dual-write/backfill → switch reads/constrain → remove old only after old code is gone); back up before migrating.
- **Automated upgrade-downgrade rollback tests:** exercise both forward upgrade (`old → new`) and rollback (`new → old`) against realistic transitional schema state in ephemeral CI before promoting; keep production rollback forward-safe.
- **Data motion** (reshaping existing data) is the part schema-diff tools cannot infer — use explicit migrations, never a state-based comparison tool for released data.
- Maps to the project's **Flyway + zero-downtime DDL** discipline (`CREATE INDEX CONCURRENTLY`, `NOT VALID`→`VALIDATE`, `SET LOCAL lock_timeout`).

## 5. Dependency management

- **Reproducible builds**: a controlled artifact repository, **pinned immutable versions**, no SNAPSHOT/dynamic/`latest` versions, a single intentional version of every shared node, retained hashes.
- **Component graph is an acyclic DAG**; minimize pipeline count; affected downstream builds trigger on upstream commit-stage binaries.
- **Artifact repositories are disposable caches** backed by reproducible VCS/build inputs — status-indexed candidates plus retained tested/released provenance.
- **Avoid test-scope explosion:** coarse-grained shared libraries, unpinned `LATEST`/dynamic dependencies, and global deprecation caps force unrelated services into mass re-testing and lockstep upgrades. Split shared modules narrowly and enforce explicit per-consumer deprecation windows.
- Gradle: **version catalogs + dependency locking + `verification-metadata.xml`**; bundle runtime libraries in the artifact, never resolve on production.

## 6. Architecture, contract & fitness-function CI gates

- **Automated architectural fitness functions:** run objective structural checks (**Konsist** / ArchUnit) in CI distinct from domain tests (requiring zero domain knowledge) — package/layer direction, forbidden imports, transaction boundaries, and **monorepo coupling gates**. Treat testing as quantitative engineering rigor that turns qualitative trade-off hypotheses into measured metrics.
- **Cross-bounded-context CI triggers:** trigger downstream integration tests automatically on every **Shared Kernel** or **Partnership** contract modification.
- **Consumer-Driven Contract (CDC) & data-product gates:** execute consumer-driven contracts **inside provider CI builds** so breaking schema/API changes fail at the provider's PR; enforce **data-product completeness and policy-compliance fitness functions** (schema, freshness, PII classification, retention) automatically in CI.
- **Workflow-scoped regression selection (`@Saga` metadata):** tag distributed workflow participants (e.g. `@Saga` annotations) and use lightweight CLI/AST walkers to identify exact impacted regression suites per workflow change without running every unrelated E2E test.

## 7. Version-control strategy (trunk-based development)

- **Develop on mainline** with small changes; commit daily; merge active branches back daily; branch only for release/spike/rare short-lived change.
- **Prefer feature hiding (flags), incremental steps, and branch-by-abstraction** over long-lived diverging branches — never use long-lived branches as the default integration strategy.
- Extend API/DB changes **additively** with deprecation so old and new clients coexist; remove deprecated surfaces only after consumers migrate.

## 8. Risk, change & maturity management

- **Risk = impact × probability.** Automate compliance evidence; access-controlled change approval/back-out/acceptance tests. **Five-whys** root cause on every failure.
- **Measure cycle time / MTBF / MTTR**; improve via Deming (plan-do-study-act) and value-stream mapping, not by leap or badge. Maturity is a measured level of practice, not a certificate.
- **Iterations ≤2 weeks**; production-like deploy and showcase every iteration; automated tests every check-in; commit stage <5 min ideal, >10 min unacceptable.
- **"Done means released/showcased"** — no "80% done"; estimates are estimates, not remaining-work facts.

## 9. Kotlin/JVM anchors

- `src/main/kotlin` / `src/test/kotlin`; packages lowercase, types PascalCase; fat JAR/OCI image (no WAR/EAR); never commit `build/`/`target/`.
- Flyway migrations in `src/main/resources/db/migration/`; Exposed `Table` → `generateMigrations` → zero-downtime hardening; PostgreSQL 18 Testcontainers for schema claims.
- Terraform/OpenTofu + Kubernetes manifests + secrets-manager wiring as the deploy-as-code target; GitOps for convergence.
