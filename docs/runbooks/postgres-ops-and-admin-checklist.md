# PostgreSQL 18 Operations, Cloud & IaC Checklist (`mozgokofa`)

This document captures the **(B) DB-Admin / Cloud / IaC operational controls** identified during
**Segment 1 (PostgreSQL 18 Schema, Storage Internals & Exposed 1.6.2 Core)** that live outside
application source code and Flyway migrations.

---

## 1. Roles, Least Privilege & Connection Paths

- **Separate migration and runtime roles:**
  - `DATABASE_MIGRATION_USER` / `DATABASE_MIGRATION_PASSWORD` + `DATABASE_DIRECT_URL` (bypassing
    PgBouncer) own schema DDL, Flyway `V1..Vx` migrations, and `vehicle_locations` partition
    creation/detachment if runtime role is restricted.
  - Application runtime role (`DATABASE_USER`) holds only `USAGE` on schema + `SELECT`, `INSERT`,
    `UPDATE`, `DELETE` on application tables (plus `EXECUTE` on `ensure_vehicle_locations_partition*`
    and `list_expired_vehicle_locations_partitions`, and ownership/privileges required for
    `DETACH PARTITION CONCURRENTLY` / `DROP TABLE` on `vehicle_locations_p_*`, or run partition
    maintenance via a dedicated maintenance credential).
  - Revoke `CREATE` on `public` schema from `PUBLIC` (default in PostgreSQL 15+, verify on upgrades).
- **Network & TLS (`pg_hba.conf` / cloud firewall):**
  - Enforce `hostssl` with `scram-sha-256` (never `md5` or `trust`) and `sslmode=verify-full` in
    staging/production JDBC URLs.
  - Restrict PostgreSQL port `5432` to application VPC/subnet CIDR only; never expose publicly.

## 2. PgBouncer / Connection Pooling (When Deployed)

- **Transaction pooling mode (`pool_mode = transaction`):**
  - Application already enforces `prepareThreshold` compatibility, `autosave=never`, and `SET LOCAL`
    session timeouts inside transactions.
  - **Direct bypass required (`DATABASE_DIRECT_URL`)** for:
    - Flyway migrations (`runFlywayMigration`),
    - `LISTEN/NOTIFY` (`PostgresNotifyListener`),
    - Session-level advisory locks or `DETACH PARTITION CONCURRENTLY` (`autoCommit = true` outside
      transaction blocks).
- **Pool sizing:**
  - Bound total connections across all Ktor replicas: `replicas * hikari_max_pool_size <= max_connections - superuser_reserved_connections - admin_headroom`.
  - Set `idle_in_transaction_session_timeout` (e.g., `60s`), `statement_timeout`, `lock_timeout`, and
    PostgreSQL 17/18 `transaction_timeout` at the role/database level as defense-in-depth behind
    `DatabaseFactory.kt`.

## 3. PostgreSQL 18 Engine, WAL, Checkpoints & Autovacuum

- **PostgreSQL 18 AIO & I/O:**
  - Prefer `io_method = 'io_uring'` (Linux kernel `>= 5.10`) or `'worker'` on managed cloud instances
    where `io_uring` is restricted; verify `effective_io_concurrency` matches SSD/NVMe IOPS.
- **Checkpoints & WAL:**
  - Size `max_wal_size` and `checkpoint_timeout` (e.g., `15min`) with `checkpoint_completion_target = 0.9`
    to avoid checkpoint I/O spikes during high-frequency GPS telemetry ingestion.
  - Enable `wal_compression = lz4` (or `zstd`) to cut WAL volume on `vehicle_locations` inserts and
    `vehicle_assignments` updates.
- **Autovacuum & Freeze Safety:**
  - Hot-updated tables (`users`, `user_email_outbox`, `vehicle_assignments`,
    `vehicle_location_history_outbox`, `proximity_notifications`, `sync_hint_outbox`) already set
    table-level `fillfactor = 80`, `autovacuum_vacuum_scale_factor = 0.05`,
    `autovacuum_analyze_scale_factor = 0.02`, and `vacuum_truncate = off` in `V1__init_schema.sql`.
  - Monitor global `autovacuum_max_workers`, `autovacuum_vacuum_cost_limit`, and transaction ID
    wraparound age (`age(datfrozenxid)` alerting at `> 500M` and critical at `> 1B`).

## 4. Partitioning & Retention (`vehicle_locations`)

- Weekly `RANGE (received_at)` partitions (`vehicle_locations_p_YYYYMMDD`) with
  `BRIN (received_at timestamptz_minmax_multi_ops)` (`pages_per_range = 32`, `autosummarize = on`).
- Application startup and daily `VehicleLocationRetentionPurger` invoke:
  - `ensure_vehicle_locations_partitions(now(), 10, 4)` (10 weeks back, 4 weeks ahead),
  - `dropExpiredPartitions(now - 35 days)` using `DETACH PARTITION ... CONCURRENTLY` (or `FINALIZE`
    if a prior detach was interrupted) followed by `DROP TABLE IF EXISTS`.
- **Ops alert to configure:** alert if the latest `vehicle_locations_p_*` partition upper bound is
  `< 14 days` ahead of `now()`, or if any partition remains `inhdetachpending = true` for `> 24h`.

## 5. Backups, PITR & Observability

- **Backups & PITR:**
  - Continuous WAL archiving (`archive_mode = on` / managed PITR) with retention `>= 14–30 days`.
  - Schedule automated monthly restore-and-query drills against an isolated instance; verify RTO/RPO
    once product targets are defined.
  - **Product-owned targets:** the RPO (seconds) and restore-drill cadence (seconds) are scalars in
    `monitoring/rules/backup_recovery.yml` (`database:rpo_seconds`,
    `database:restore_drill_interval_seconds`). Derive them from business requirements; never copy a
    numeric default from another project.
- **Data-safety gauges (application-emitted):**
  - `mozgobolt_database_wal_archive_lag_seconds` — age of the last successful WAL archive, sampled by
    `DatabaseRecoveryHealthCollector` from `pg_stat_archiver.last_archived_time` every 60s (`-1` when
    `archive_mode = off`). Page when it approaches the RPO.
  - `mozgobolt_database_wal_last_failure_age_seconds` — age of the last WAL-archiver failure; page when
    a failure is recent.
  - The collector runs against the primary; the runtime role needs `SELECT` on `pg_stat_archiver`
    (public by default).
- **Backup/restore-drill metric contract (infra-exported, `(B)` ops control):**
  - The backup tool (pgBackRest / WAL-G) must export `mozgobolt_backup_last_success_age_seconds`, and
    the restore-drill job must export `mozgobolt_restore_drill_last_success_age_seconds` (e.g. via a
    Prometheus textfile/Node exporter sidecar). The alerts in `monitoring/rules/backup_recovery.yml`
    page on RPO breach and ticket on a stale restore drill — never on "a backup job ran" alone.
- **Extensions & Telemetry:**
  - Enable `pg_stat_statements` and `auto_explain` (in staging / sampled in prod with
    `auto_explain.log_min_duration = '500ms'`, `log_analyze = off` in prod unless investigating).
  - Track: connection pool saturation, `pg_stat_activity` long-running/idle-in-transaction sessions,
    `pg_stat_user_tables` dead tuples / HOT ratio (`n_tup_hot_upd / n_tup_upd`), `pg_stat_database`
    deadlocks & temp-file spills, and replication lag (when read replicas are added).

## 6. Append-Only Security Audit & RLS Pilot (`P0-5` / `P0-7`)

- **Audit trail (`security_audit_log`):**
  - Grant runtime role `SELECT, INSERT` only on `security_audit_log` (and `USAGE, SELECT` on its
    identity sequence); **revoke `UPDATE, DELETE, TRUNCATE`** in addition to the database trigger
    raising SQLSTATE `42501`.
- **RLS pilot (`vehicles`):**
  - Create the runtime role with `NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS` (password:
    `# TODO: supply via secrets manager locally`).
  - Before enabling `ENABLE` + `FORCE ROW LEVEL SECURITY` on `vehicles` in production, ensure every
    buyer discovery query uses an explicit read policy or dedicated read view, and company-scoped
    writes call `setTenantCompanyIdInCurrentTransaction(companyId)` inside `tx.transactional { }`.
  - Fail-closed policy template:
    ```sql
    ALTER TABLE vehicles ENABLE ROW LEVEL SECURITY;
    ALTER TABLE vehicles FORCE ROW LEVEL SECURITY;
    CREATE POLICY vehicles_company_isolation ON vehicles
        USING (company_id = NULLIF(current_setting('app.current_company_id', true), '')::BIGINT)
        WITH CHECK (company_id = NULLIF(current_setting('app.current_company_id', true), '')::BIGINT);
    ```

## 6. Schema Migration Discipline (Pre-Launch Greenfield vs. Post-Launch `V1` Lock)

- **Pre-launch greenfield phase (current):** Nothing is live in production yet, so schema hardening
  changes (such as Segment 3 S3.5 security `CHECK` constraints and partial indexes) may be
  folded directly into clean-slate `V1__init_schema.sql` + `v1_custom.sql` (drop and recreate any
  local `docker-compose` `postgres-data` volume if Flyway checksum validation trips locally).
- **Once the first production database is deployed, `V1__init_schema.sql` is immutable** (never
  edit or regenerate `V1`). Every subsequent schema change (`V2..Vx`) MUST follow `CLAUDE.md`'s
  4-step workflow:
  1. Model baseline in Exposed `object ... : Table` singletons,
  2. Run `./gradlew generateMigrations --filename=V<N>__<desc>.sql`,
  3. Harden with `SET LOCAL lock_timeout`, `CREATE INDEX CONCURRENTLY`, 2-phase `NOT VALID` +
     `VALIDATE CONSTRAINT`, and strip false `DROP INDEX`/`DROP CONSTRAINT` on PostgreSQL-native
     objects from `v1_custom.sql`,
  4. Verify end-to-end replay against PostgreSQL 18 Testcontainers (`0` skipped).
