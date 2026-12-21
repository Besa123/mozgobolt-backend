# PostgreSQL Backup & PITR Restore-Drill Runbook (`P0-2`)

> **Golden rule:** An untested backup is not a backup. Every restore drill runs against an
> **isolated, disposable** instance with production `archive_command` disabled so a drill can never
> overwrite live WAL archives.

---

## 1. Automated Backup & WAL Archiving Contract (`(B)` Infra)

Configure **pgBackRest** or **WAL-G** (encrypted at rest using KMS-managed keys, off-host object
storage bucket separate from `PGDATA`):

- **Base backups:** automated full + incremental schedule (`TODO`: set cadence to meet product RPO/RTO).
- **Continuous WAL archiving:** `archive_mode = on`, `archive_timeout` bounded to meet RPO,
  encrypted upload, and object-lock / immutable retention `>= 14–30 days`.
- **Integrity verification:** run `pg_verifybackup` / `pgbackrest check` on schedule and `pg_dumpall -g`
  for global roles/tablespaces.
- **No secrets in scripts:** supply repository credentials via workload identity / secrets manager
  (`TODO: configure locally`).

---

## 2. Monitoring & Alerting Contract

Matches `monitoring/rules/backup_recovery.yml` and `docs/runbooks/postgres-ops-and-admin-checklist.md` §5:

| Metric | Emitter | Alert Condition |
|---|---|---|
| `mozgobolt_database_wal_archive_lag_seconds` | App (`DatabaseRecoveryHealthCollector`, every 60s) | Page approaching `database:rpo_seconds` |
| `mozgobolt_database_wal_last_failure_age_seconds` | App (`DatabaseRecoveryHealthCollector`) | Page on recent WAL archiver failure |
| `mozgobolt_backup_last_success_age_seconds` | Backup tool / textfile exporter (`(B)`) | Page on RPO breach |
| `mozgobolt_restore_drill_last_success_age_seconds` | Restore-drill job / textfile exporter (`(B)`) | Ticket on stale drill (`database:restore_drill_interval_seconds`) |

---

## 3. Isolated PITR Restore-Drill Procedure

1. **Provision isolated target:** Spin up a clean PostgreSQL 18 instance with **no network route**
   to production clients or production primaries.
2. **Disable production archiving immediately (CRITICAL):**
   Ensure the restored `postgresql.conf` / `postgresql.auto.conf` sets:
   ```text
   archive_mode = off
   archive_command = '/bin/false'
   ```
   before starting PostgreSQL so the drill never ships WAL into the live archive.
3. **Restore base backup + replay WAL** to a chosen target timestamp (`recovery_target_time`) via
   pgBackRest / WAL-G.
4. **Verify database health & integrity:**
   - Confirm PostgreSQL exited recovery (`SELECT pg_is_in_recovery();` → `false`).
   - Run `amcheck` / row-count sanity checks across critical tables (`users`, `companies`,
     `vehicles`, `vehicle_assignments`, `security_audit_log`, `sync_events`).
   - Verify `security_audit_log` append-only trigger rejects `UPDATE`/`DELETE` (SQLSTATE `42501`).
   - Confirm latest `vehicle_locations_p_*` partition exists and has expected bounds.
5. **Re-erasure replay check (`P0-6`):**
   Query `security_audit_log` for `ACCOUNT_DELETED` events occurring *after* the chosen restore
   target timestamp; document the re-erasure step required before ever promoting a PITR restore
   to production.
6. **Application smoke check:**
   Start one Ktor container pointed at the restored DB (with external email/push/Redis disabled or
   pointed at staging fakes), verify `GET /startup` and `GET /ready` return `200`, and run basic
   read/auth smoke checks.
7. **Teardown & record:** Destroy the disposable instance and volumes, update
   `mozgobolt_restore_drill_last_success_age_seconds`, and log the drill below.

---

## 4. Restore-Drill Log Template

| Date (UTC) | Backup ID / Target Timestamp | Achieved RTO | Achieved RPO | Re-Erasure Check | Operator | Result |
|---|---|---|---|---|---|---|
| `YYYY-MM-DD` | `TODO` | `TODO` | `TODO` | `TODO` | `<owner>` | `PENDING` |
