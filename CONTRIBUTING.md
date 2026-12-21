# Contributing (Agent & CI Commands)

Rules: [CLAUDE.md](CLAUDE.md) · Secrets/DLP: [AGENTS.md](AGENTS.md) · Docs map: [docs/README.md](docs/README.md).
Local Gradle/Docker rules: `.agents/rules/local-gradle-validation.md`.

## Prerequisites
- JDK 21, Docker/Podman (Testcontainers real-PG/Valkey/S3 tests).
- Local `.env` copied from `.env.example` (never read/edit `.env` from agents; inspect `AppConfig.kt`).

## Core Commands
| Check | Command | Notes |
| --- | --- | --- |
| Format check / fix | `./gradlew ktlintCheck` / `./gradlew ktlintFormat` | Zero-tolerance |
| Static analysis | `./gradlew detektMain detektTest` | Zero-tolerance (`config/detekt.yml`) |
| Tests + coverage | `./gradlew test koverVerify koverXmlReport` | Min 92% line / 62% branch; Docker required |
| Architecture rules | `./gradlew test --tests "*ArchitectureRulesTest"` | Konsist boundaries + `tablesPackages` |
| Forward migration | `./gradlew generateMigrations --filename=V<N>__<desc>.sql` | Review/harden DDL per `CLAUDE.md` |
| Run app | `./gradlew run` or `docker compose up --build` | Flyway runs on startup |
| Security probes | `./gradlew runSecurityProbes` | Loopback disposable suite |
| Load test | `./gradlew runLiveLoadTest` | Opt-in loopback suite |
| Dependency check | `./gradlew dependencyUpdates` | Informational (`build/dependencyUpdates/report.txt`) |

## PR Rules
- API changes MUST update `src/main/resources/openapi/documentation.json`.
- Non-obvious, hard-to-reverse decisions get an ADR in `docs/adr/` (see `docs/adr/README.md`).
- Never report skipped Docker/Podman tests as `PASSED`.
