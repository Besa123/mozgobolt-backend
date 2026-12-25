# Release Runbook (`P1-15`)

Single-page checklist for promoting a digest-pinned `mozgobolt` release (`release.yml`, ADR 0012).

## 1. Pre-Release Gate (Release Owner: `<TODO>`)
- [ ] CI green on target commit (`ktlintCheck`, `detektMain`, `detektTest`, `test`, `koverVerify`, `AppConfigValidationTest`, `supply-chain.yml`).
- [ ] Capture **pre-release PITR backup marker / timestamp** (see `docs/runbooks/backup-and-pitr-restore-runbook.md`).
- [ ] Review Flyway migrations: confirm **expand-and-contract** safety (previous `N-1` app release remains compatible during rolling window), `SET LOCAL lock_timeout`, and zero destructive drops/renames.
- [ ] Confirm image is built once and **pinned by `RepoDigests` SHA-256** (never floating `latest`).

## 2. Deployment Order
1. **Preflight migration:** Run the one-shot Flyway job (`--migrate-only`) against `DB_DIRECT_URL` using `DB_MIGRATION_USER`. Abort rollout immediately if migration fails.
2. **Rolling deploy:** Roll Ktor replicas to the pinned digest (drain honors `STOPSIGNAL SIGTERM` + `/ready` `503 SERVER_DRAINING` + `shutdownGracePeriod = 10s` / `shutdownTimeout = 35s` + `stop_grace_period` / `terminationGracePeriodSeconds >= 40s`).
3. **Verify readiness:** Confirm every replica passes `GET /startup` and `GET /ready` (`200`).

## 3. Post-Deploy Smoke Checks
- [ ] `GET /health` returns `200`; `GET /ready` returns `200`; `GET /metrics` returns `404` when disabled (or `200` with auth token when enabled).
- [ ] Auth journey smoke: register/login/refresh/logout succeed and write rows to `security_audit_log`.
- [ ] Check Sentry + Prometheus error rate, `p95`/`p99` latency, HikariCP pending connections, and Valkey memory/errors for 15 minutes.

## 4. Rollback Procedure
- [ ] Re-deploy the **previous known-good image digest** (recorded as a `release.yml` artifact).
- [ ] Do **NOT** run destructive down-migrations automatically — because migrations are forward-compatible (`N-1` safe), the previous image runs cleanly on the new schema.
- [ ] If data corruption occurred, follow `docs/runbooks/backup-and-pitr-restore-runbook.md` (isolated PITR + `P0-6` re-erasure check).
- [ ] Open a follow-up ticket and record the rollback in the incident log (`docs/runbooks/incident-response-runbook.md`).
