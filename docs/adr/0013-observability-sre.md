# ADR 0013: Observability & SRE — correlation IDs, auth SLO, data-safety gauges, version label

**Status:** Accepted

## Context

Before launch, the backend needed end-to-end trace/correlation-ID lineage through its asynchronous
outbox workers, a user-facing auth-journey SLI with burn-rate alerting, data-safety (backup/WAL)
freshness gauges, and a way to attribute every metric to the running build. This closes Pillar 6
(Observability, SRE Operations & Production Forensics) of the skills roadmap and the corresponding
`docs/backend-engineering-playbook.md` items P0-2, P0-3 and P1-8.

## Decision

1. **Correlation-ID propagation through outboxes.** The existing Ktor `CallId` (`X-Request-Id`) is the
   correlation ID. A `CorrelationId` value type reads it from `KtorCallIdContextElement` via
   non-throwing `parseOrNull` (so malformed IDs never abort business writes or poison-loop batches);
   the three outbox repositories persist it in a nullable `correlation_id` column (CHECK-constrained
   against blanks and control characters), and the email/sync-hint workers restore it into SLF4J MDC
   (`requestId`) on delivery while the batched location-history worker restores it on single-row
   permanent failure logs. The ID is a bounded request identifier, never a metric label.
2. **Auth-journey SLI.** A `MicrometerAuthJourneyMetrics` counter
   (`mozgobolt.auth.journey.requests`, exported as `mozgobolt_auth_journey_requests_total{result=success|error}`)
   and a threshold-aligned latency histogram (`mozgobolt_auth_journey_duration_seconds`) record
   every matched `/api/v1/auth` request (plus all 5xx responses, including pre-routing `RateLimit`
   503s) at the application boundary. Unmatched non-5xx 404s are excluded. Prometheus recording +
   alert rules implement multi-window multi-burn-rate alerting without `for:` holds (target-down
   page, 2%/1h @ 14.4x page, 5%/6h @ 6x page, 10%/3d @ 1x ticket). The SLO target is product-owned
   and configured in one place (`auth_journey:slo_error_budget`); this repository does not invent it.
3. **Data-safety gauges.** A `DatabaseRecoveryHealthCollector` samples `pg_stat_archiver` on the
   injected database dispatcher (read-only, bounded query timeout, clean rollback, shutdown hook)
   and exposes `mozgobolt_database_wal_archive_lag_seconds` and
   `mozgobolt_database_wal_last_failure_age_seconds` (`-1` = archiving off/unknown). Backup-freshness
   and restore-drill are infra-exported metrics with a documented contract; RPO, max base-backup age,
   and restore-drill cadence are separate product-owned scalars in the alert rules.
4. **Version label.** `PrometheusMetrics` applies a `version` common tag resolved from a Gradle-filtered
   `build-info.properties` resource, so every exported metric is attributable to a build.

## Consequences

- `user_email_outbox`, `sync_hint_outbox` and `vehicle_location_history_outbox` gain a nullable
  `correlation_id` column (folded into pre-launch `V1__init_schema.sql`; see
  `docs/runbooks/postgres-ops-and-admin-checklist.md` §6 for the `V1` lock policy).
- Worker logs and request logs now share one `requestId` correlation key for outbox-attributable work.
- The auth-journey SLI metric, burn-rate alerts, and data-safety alerts live under `monitoring/`
  and are mounted into the local Compose Prometheus service.
- No SLO, RPO, or RTO numeric target is chosen by this repository; product requirements must supply
  them (placeholder scalars are marked `TODO(product)` in the rules).
