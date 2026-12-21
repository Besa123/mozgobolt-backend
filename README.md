# MozgoBolt

A Kotlin backend built on [Ktor](https://ktor.io), following feature-based Clean Architecture, powering real-time
GPS tracking for mobile vendors (buyers see where a vendor's vehicle currently is). See
[ARCHITECTURE.md](ARCHITECTURE.md) for how the code is organized and why, [CONTRIBUTING.md](CONTRIBUTING.md)
for local setup and the checks a PR needs to pass.

## Stack

- **Kotlin** 2.5.0 / **JVM** 21, **Ktor** 3.6.3 (Netty engine), **kotlinx-coroutines** 1.11.0
- **PostgreSQL 18** via **Exposed** 1.6.2 + **HikariCP** 7.1.0 + **Flyway** 13.15.0 (migrations run automatically on startup)
- **Valkey / Redis** via **Lettuce** 7.9.0.RELEASE (multi-instance Pub/Sub relay + rate limiting)
- **JWT** auth (access + refresh tokens, refresh-token family rotation with theft detection in
  `feature/user/service/UserServiceI.kt`)
- Structured JSON request logs (Logback + Logstash encoder) include request IDs and authenticated user IDs. Production
  writes to stdout and rolling files under `LOG_DIR` (default `./logs`); request logs omit IPs, user agents, device IDs,
  request bodies, emails, and tokens.
- **Resilience4j** 2.4.0 retry + circuit-breaker + time-limiter around external calls (see `core/resilience/`)
- **detekt** + **ktlint** (zero-tolerance, gated in CI) + **Kover** line and branch coverage reporting and gates

## Features

| Area          | Description                                                                                                        |
|---------------|--------------------------------------------------------------------------------------------------------------------|
| Auth          | Register (buyer/vendor role), login, current-account profile, refresh (rotating), logout, logout-all, email verification/resend, password reset |
| Vendors       | Companies (create/join/list memberships), vehicles, vehicle link/delink (`vehicle_assignments`)                   |
| Tracking      | Batched GPS telemetry ingestion, live SSE feed for buyers, in-memory fast path + durable slow-path history          |
| Rate limiting | Global 150 req/min per trusted source IP + tiered named limits (`AUTH_LIMIT`, `API_LIMIT`, `UPLOAD_LIMIT`)             |
| Security      | CORS, CSP/HSTS/security headers, password peppering (password4j), account lockout policy                           |
| Reliability   | Idempotency keys, request timeouts, body-size limits, graceful shutdown, retry + circuit-breaker on external calls |
| Observability | `/health` liveness, `/ready` database readiness, structured logs, request IDs, opt-in Prometheus metrics               |

Telemetry history uses a bounded in-memory buffer (up to 50,000 pending points). Failed batches retry in FIFO order
with per-point idempotency; when the buffer is full, only the history copy is dropped and live updates continue.
For multi-instance deployments, Valkey/Redis relays each accepted telemetry batch as one best-effort Pub/Sub message.
Relay delivery is volatile and is not a durable history mechanism.

`METRICS_ENABLED` defaults to `false`. When enabled, `/metrics` exposes Prometheus-compatible HTTP histograms, JVM and
Hikari pool metrics, live-map subscriber counts, and telemetry-history writer health. Configure `METRICS_AUTH_TOKEN`
(mandatory in production when `METRICS_ENABLED=true`, optional in local development) to enforce
`Authorization: Bearer <token>` authentication on `/metrics` — in production, requests fail closed with `401` if it is
unset, and deployments should also restrict scraping to a trusted monitoring network or authenticated ingress.
For local development, start the loopback-only Prometheus dashboard with
`METRICS_ENABLED=true docker compose --profile observability up --build`, then open `http://127.0.0.1:9090`. Prometheus
scrapes the app over Compose's private network; the app and dashboard ports are published only on loopback. This is a
local-development boundary, not a production authentication mechanism.

## Getting started

```bash
cp .env.example .env       # set local DB credentials, JWT secret, and password pepper
docker compose up --build  # starts the app, PostgreSQL, and Valkey
```

The server listens on `http://localhost:8080`; `/ready` reports whether PostgreSQL is reachable. The Compose stack
keeps local database, image, log, and optional Prometheus data in named volumes; `docker compose down -v` removes that
disposable local state. Leaving `RESEND_API_KEY` blank falls back to a logging-only email service for local development.

To run the application directly on the host instead, start PostgreSQL (and optionally Valkey) with Compose, then run
`./gradlew run`. Flyway migrations run automatically in either mode.

## Live-location load testing

See [load-tests/README.md](load-tests/README.md) for the opt-in disposable local workload, a Kotlin coroutine/Flow runner
(`./gradlew runLiveLoadTest`): up to 200 moving vehicles and 500 buyers, with city-skew, Hungary-wide, Budapest hotspot,
and single-H3-cell profiles. It exercises synchronized telemetry, concurrent SSE viewers, map-session churn, proximity
alerts, and login bursts. It is restricted to loopback targets and reports measurements without inventing latency SLOs
or claiming production capacity.

## Security probe suite

See [security-probes/README.md](security-probes/README.md) for the disposable black-box probe suite
(`./gradlew runSecurityProbes`): checks against the OWASP API Security Top 10 and CLAUDE.md's stated invariants, run
against the real app with throwaway accounts. CI runs it weekly and on manual dispatch. It found and led to fixes for
two real bugs — see that README's "What it found" section.

## Exposed migration preview

`V1__init_schema.sql` captures the initial schema (`db/schema/v1_custom.sql` documents the PostgreSQL-only user-delete triggers for the last-company-admin guard and vehicle-location cleanup that Exposed cannot generate). Never modify or regenerate committed migrations once deployed.

For forward migrations (`V2..Vx`), update the Exposed `Table` definitions (ensuring any new table package is registered in `exposed.migrations.tablesPackages` in `build.gradle.kts`, enforced by `ArchitectureRulesTest`), then run the official Exposed Gradle plugin with Docker running:

```bash
./gradlew generateMigrations
# Or combine all diff statements into one explicit versioned Flyway file:
./gradlew generateMigrations --filename=V2__describe_change.sql
```

The plugin starts an ephemeral `postgres:18-alpine` Testcontainer, applies the committed Flyway migrations in `src/main/resources/db/migration`, diffs the schema against your Exposed tables, writes the draft `V<N>__*.sql` file, and destroys the container. Always review and harden the generated SQL before committing (e.g., `SET LOCAL lock_timeout`, `CREATE INDEX CONCURRENTLY`, `NOT VALID` + `VALIDATE CONSTRAINT`, expand-and-contract for drops/renames/type changes, and PostgreSQL-specific partial/expression indexes or triggers).

## API

All business routes are versioned under `/api/v1`
(see [Request lifecycle in ARCHITECTURE.md](ARCHITECTURE.md#request-lifecycle)); breaking changes get an `/api/v2` added
alongside rather than replacing v1.

**Interactive documentation:** start the server and visit `http://localhost:8080/swagger-ui` (spec:
`src/main/resources/openapi/documentation.json`) — the source of truth for exact endpoints and payloads. See
[Features](#features) above for the areas covered.

## Documentation

See [docs/README.md](docs/README.md) for the full map:
- [docs/runbooks/](docs/runbooks/) — backup/PITR, incident response, release, secrets rotation, Postgres & realtime checklists
- [docs/adr/](docs/adr/README.md) — accepted Architecture Decision Records
- [SECURITY.md](SECURITY.md) — vulnerability reporting policy
- [CONTRIBUTING.md](CONTRIBUTING.md) — full local-setup and pre-PR checklist
