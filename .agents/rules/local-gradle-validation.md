---
trigger: model_decision
description: >-
  Single source of truth for running Gradle, PostgreSQL/Valkey/S3 Testcontainers, Flyway
  generateMigrations, Detekt, ktlint, Kover, Konsist ArchitectureRulesTest, security probes, and
  live load tests locally on mozgokofa. Load whenever compiling, testing, linting, or verifying code.
---

# Local Gradle Validation (mozgokofa)

Single source of truth for running Gradle locally on this Ktor/Exposed/PostgreSQL backend.

## Fast-Core Agent Gate vs. Full Verification Split

- **Fast-core iteration loop (while coding):**
  1. Run ONLY the smallest focused test class(es):
     `./gradlew test --tests "*TargetTest*"`
  2. Before independent review or slice handoff, run focused tests + static analysis in one daemon
     call:
     `./gradlew test --tests "*Changed*" --tests "*ArchitectureRulesTest*" detektMain detektTest`
- **Mandatory Real-DB / Docker Gate (whenever touching SQL, Exposed tables/repos, Flyway, Valkey,
  or S3):**
  - Fakes alone do NOT prove transactions, constraints, locks, or Flyway replay.
  - Run the matching Testcontainers integration tests (with Docker running) and **check skipped-test
    counts** — a skipped Docker test is `BLOCKED`, never `PASSED`.
- **Full / End-of-Segment Verification Gates (run at segment completion or when requested):**
  - `./gradlew check` (full `test` + `ktlintCheck` + `detektMain` + `detektTest`)
  - `./gradlew koverVerify` (enforces `>= 92%` line and `>= 62%` branch coverage; never lower floors)
  - `./gradlew generateMigrations --filename=V<N>__<short_desc>.sql` (requires Docker; generates
    Exposed baseline migration against `postgres:18-alpine`)
  - `./gradlew runSecurityProbes` (OWASP API Security Top 10 probe suite against local app)
  - `./gradlew runLiveLoadTest` (live-map convergence & load test; see `load-tests/README.md`)

## Where and How to Run

- **macOS Gradle wrapper lock:** `~/.gradle/wrapper/dists/` sits outside the sandbox on macOS, so
  pass `BypassSandbox: true` directly on `./gradlew` calls (and keep the command single-purpose,
  never chained with unrelated shell steps).
- **One Gradle invocation at a time.** Never run parallel Gradle commands and never delegate Gradle
  runs to subagents.
- **Zero polling:** Set a realistic `NotificationTimeoutSeconds` (`120` for focused tests/Detekt;
  `300` for full `check` / `koverVerify` / Testcontainers runs) and **end your turn** to wait for
  reactive wakeup.
- **JDK 21:** Project uses `jvmToolchain(21)` (`build.gradle.kts`). Note any mismatch in handoff.

## Saving Time and Tokens

- Never run `ktlintCheck`, `koverVerify`, or full `test` between small edits; save them for the
  end of a vertical slice or segment.
- Check Detekt thresholds (`config/detekt.yml`) BEFORE running `detektMain detektTest`:
  - Line length `<= 120`, `LongMethod <= 80`, `LargeClass <= 400`, `NestedBlockDepth <= 3`,
    `ComplexCondition <= 3`, `CognitiveComplexMethod <= 20`, `CyclomaticComplexMethod <= 14`,
    `LongParameterList <= 6` (`8` constructors), `ReturnCount <= 3`, `NamedArguments >= 3`,
    `InjectDispatcher`, no `println`/`kotlin.runCatching`, SPDX Apache-2.0 header.
  - Remember `detekt 1.23.8` uses the K1 parser (avoid Kotlin 2.1+ syntax that breaks K1 Detekt).
- **Formatting (`ktlint`):** If `ktlintCheck` fails, fix `> 120`-char lines first, run
  `./gradlew ktlintFormat` once, verify `git diff` is formatting-only, re-run `ktlintCheck`, and
  do NOT re-run full tests after pure formatting.
- **Daemon OOM/Metaspace:** If Detekt/ktlint fails with `OutOfMemoryError` or `Metaspace`, run
  `./gradlew --stop` and rerun once.
- **Dependency locking:** `build.gradle.kts` enables `lockAllConfigurations()`. Any dependency
  change requires reviewing updates and regenerating `gradle.lockfile` + verification metadata
  (`--write-locks --write-verification-metadata sha256`) with user confirmation.
