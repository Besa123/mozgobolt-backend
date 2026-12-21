# Operations, Disk/Log Hygiene, Monitoring & Admin/IaC Output Boundary

## 1. Disk Space Exhaustion, Off-`PGDATA` Logging & Backend Signal Hygiene

- **Disk-Full Physics & Anti-Patterns (`No space left on device`):**
  - Data-disk ENOSPC halts app writes; **`pg_wal` disk ENOSPC triggers immediate PostgreSQL PANIC and shutdown**. Alert well before 100% (filesystems degrade as they approach full).
  - **5 primary space eaters:** (1) table/index bloat, (2) orphaned `base/pgsql_tmp` files after improper crashes, (3) mis-sized `max_wal_size`/`wal_keep_size`, (4) inactive/lagging replication slots retaining WAL indefinitely, (5) failing `archive_command` blocking WAL recycling.
  - **Anti-patterns when disk fills:**
    - **NEVER delete files inside `pg_wal` (old `pg_xlog`) or `pg_xact` (old `pg_clog`)** — instant unrecoverable cluster destruction requiring full backup rebuild!
    - **Do NOT expect `DELETE` to free OS disk space:** `DELETE` needs free WAL disk space to run AND MVCC leaves heap file sizes unchanged (`VACUUM` marks space internally reusable only; `VACUUM FULL` requires `ACCESS EXCLUSIVE` + ~2× extra disk!).
    - **Beware live cloud volume-resize pauses:** Many cloud providers/filesystems pause disk I/O during volume expansion (causing surprise downtime) — isolate `PGDATA`, `pg_wal`, and temporary/overflow tablespaces on dedicated volumes upfront.
- **Never Log Inside `PGDATA` (Log-Flood DoS Defense):**
  - Default logging writes inside `PGDATA`. A buggy tight app retry loop (`while True: try ... except Error: rollback()` hitting a typoed table name `42P01`) or malicious probe floods logs every millisecond, filling the `PGDATA` filesystem and crashing PostgreSQL!
  - **Mandatory fix:** Mount PostgreSQL logs on a **separate filesystem/volume** from `PGDATA` and `pg_wal`, enforce **`log_rotation_size`**, **`log_rotation_age`**, and **`log_truncate_on_rotation`**, and classify retryable vs. permanent SQLSTATEs with exponential backoff in app code.
- **Backend Signals & Safe Operational Hygiene:**
  - **NEVER run `kill -9` (`SIGKILL`) on a PostgreSQL backend:** Forces postmaster to terminate ALL connections and enter cluster-wide crash recovery! Always use `pg_cancel_backend(pid)` (graceful query cancel) or `pg_terminate_backend(pid)` filtered to `backend_type = 'client backend'`. Reload GUCs/HBA safely via **`SIGHUP`** (`SELECT pg_reload_conf();`) without dropping locks or active connections.
  - **Linux OS Process & Socket Limits for PostgreSQL (Admin/IaC):**
    - **`RLIMIT_MEMLOCK` + `CAP_IPC_LOCK`:** Required for unprivileged `postgres` to lock static hugepages (`huge_pages = on/try`).
    - **`RLIMIT_NOFILE` / `fs.file-max` / systemd soft-`1024` trap:** Undersized soft fd limits crash backends (`too many open files`) across `max_connections` × open segment files; raise both soft/hard `LimitNOFILE` explicitly.
    - **`RLIMIT_CORE = 0`:** Disable core dumps on secret-bearing DB hosts so RAM secrets/PII never spill to disk.
    - **Dead-client cleanup:** Pair `EPOLLRDHUP` (half-close detection) with kernel/TCP **`TCP_USER_TIMEOUT`** + keepalives so abruptly vanished clients release locks/backends in seconds instead of hours.
  - **NEVER call `pg_stat_reset()` in production** (wipes dead-tuple counters and blinds autovacuum!). Set `SET LOCAL lock_timeout` before calling `pg_relation_size()` (takes `AccessShareLock` and can queue behind DDL).
  - Invoke batch/CI `psql` with `-X --set ON_ERROR_STOP=on` (`:'var'`, `:"ident"`).

---

## 2. Proactive Log Analysis, Telemetry, Long-Term Trending & OS Upgrades

- **Active Real-Time Log Monitoring (Not Post-Mortem Only):** Continuously parse logs (via `pgBadger` or centralized SIEM alerts on `ERROR`/`FATAL`/`PANIC`) across 5 failure classes:
  1. *Configuration:* `exceeds max_wal_senders`, `remaining connection slots are reserved for roles with the SUPERUSER attribute`, `log_temp_files` entries revealing undersized `work_mem`.
  2. *Performance:* `log_min_duration_statement` / sampled slow logs, `checkpoints are occurring too frequently` (-> raise `max_wal_size` + investigate write spike), anti-wraparound vacuum logs.
  3. *Locks:* `deadlock detected` `DETAIL`/`CONTEXT: while updating tuple (block, offset)` revealing exact `ctid` and competing statements.
  4. *Corruption:* `could not read block ... read only 0 of 8192 bytes` / `invalid page` (-> hardware diagnostics + `pg_checksums` + failover/PITR).
  5. *Security:* repeated `password authentication failed` brute-force waves, anomalous sensitive-table access.
- **Core Telemetry & Long-Term Stats Trending:**
  - Set granular `application_name` per service/worker in JDBC URLs (and assign **per-service / per-instance DB roles** where feasible for noisy-query & blast-radius attribution); bump `track_activity_query_size` (`4–16 kB`, truncates `pg_stat_activity.query` — not `pg_stat_statements`).
  - **Static SQL Source-Location Tagging:** Tag emitted queries with bounded SQL comments (`/* svc=orders,op=list,src=OrderRepo.kt:42 */`) to map `pg_stat_statements`/slow logs straight to code — **never** embed dynamic request/user IDs (explodes `pg_stat_statements` cardinality!).
  - **Durability & Correctness SLOs:** Include **data durability and correctness SLIs** in storage-service SLOs — not solely latency, throughput, and availability (e.g., backup freshness/restore-drill pass rate, replication lag RPO budget, reconciliation drift = 0, checksum/corruption incidents).
  - Calibrate OS clock overhead with **`pg_test_timing`** before enabling `track_io_timing = on` (`<= 120 ns` safe, `>= 1,000 ns` virtualization hurts; `> 30%` `blk_read_time + blk_write_time` of `total_exec_time` = heavily I/O-bound).
  - Monitor via predefined **`pg_monitor`** role: disk & temp files, `pg_stat_user_tables`/`indexes`, `pg_stat_wal` & `pg_ls_waldir()`, `pg_stat_activity`, `pg_stat_replication` left-joined to `pg_replication_slots`, `pg_stat_database` XID age, backups, `pg_stat_statements`, **PG 16+ `pg_stat_io`** grouped by **`(backend_type, object, context)`**, `pg_stat_progress_*`, **PG 17+ `pg_stat_checkpointer`**, and join `pg_buffercache` via **`pg_relation_filenode(c.oid) = b.relfilenode`** (handles mapped catalogs with `relfilenode = 0`).
  - **Retain long-term cumulative stats over months** (Prometheus/PMM/PGWatch or lightweight no-restart `pg_statviz` downsampled snapshots) for capacity planning and regression trend detection — live-only dashboards miss slow growth cliffs.
- **Keep OS & System Libraries (`glibc`/`libm`) Upgraded:** Sticking on a 4–5+ year old OS release to "preserve stability" leaves PostgreSQL exposed to silent library bugs and security flaws (e.g., a 4-year-old `glibc` `libm` trig slow-path bug spent 62.8% CPU in `__mul` under `perf` and caused **50× slowdowns** on specific PostGIS `ST_DistanceSphere` coordinates!). Remember OS `glibc` major upgrades can also shift `libc` collation ordering — pair with PG 17 built-in `C.UTF-8` / ICU collations and post-upgrade `REINDEX CONCURRENTLY` where required.
- **Dev/CI/Prod Parity, First-Class DB Testing & Schema Documentation:**
  - **Exact Environment Parity:** Pin local dev, CI (Testcontainers), staging, and production to the **same PostgreSQL major + minor version**, SQL defaults/GUCs, and least-privilege role schemas (never reusing credentials across environments) so syntax/planner/privilege surprises never appear at deploy time.
  - **Version Control & Negative Constraint Tests:** Commit DDL, migrations, triggers, procedures, seed data, and DBA scripts in the **same Git repo** as app code; run isolated per-branch container DBs with **negative constraint tests** asserting that invalid `INSERT`/`UPDATE`/`DELETE` statements are actively rejected by `NOT NULL`, `UNIQUE`, `FK`, and `CHECK` constraints.
  - **Living Schema Documentation (Zero Credentials):** Document ER diagrams (split by domain subgroup), table row-scale/purpose, column semantics + **units of measurement** + nullability rationale + **PII/SPI classification**, views, implicit relationships, triggers/procedures, and secret-manager paths/env-var keys — **NEVER** write database passwords into documentation or repos!
- **Storage & Infrastructure Trust Boundaries:** Model the **DBMS process** and its **raw OS data/WAL/backup files** as separate trust boundaries (OS/backup file theft bypasses DBMS ACLs/RLS; TDE disk encryption does **not** stop SQL injection!). Co-locate DB storage or encrypt sensitive columns at the app/DB layer because remote NAS/SAN places storage controllers and network inside your TCB.
- **Least-Privilege DB Accounts (Zero-Privilege Additive Model):** **NEVER** run runtime API pools as schema owner or superuser, and **NEVER** rely on subtractive `REVOKE` from a superuser/owner role. Create distinct zero-privilege roles (`app_runtime NOINHERIT LOGIN`, `app_migrator`, `ops_dba`, `backup_user`) with minimal per-table DML `GRANT`s (omitting `UPDATE` on immutable/audit tables), and block direct reads on `pg_statistic` / `pg_statistic_ext_data` (contain PII MCVs/histograms).

---

## 3. Mandatory Output Boundary: Repo Controls (A) vs. Admin/IaC Checklist (B)

When auditing or hardening a backend repository, **strictly split deliverables**:
1. **Apply directly in repo — (A) Code / Flyway / HikariCP Controls:**
   - Flyway SQL migrations (`SET LOCAL lock_timeout`, explicit index names + `CREATE INDEX CONCURRENTLY`, `NOT VALID` + `VALIDATE CONSTRAINT`, `CREATE STATISTICS`, `EXCLUDE USING gist`, `ALTER TABLE ... SET (fillfactor=..., autovacuum_*=..., vacuum_truncate=...)`, `SET STORAGE external`, `text_pattern_ops`, `jsonb_path_ops`, `BRIN minmax-multi` + `autosummarize`, partial `GiST`).
   - Exposed/DAO SQL queries (ban `SELECT *`, explicit `ORDER BY`, `NOT EXISTS`, canonical `ORDER BY pk ASC FOR NO KEY UPDATE`, `FOR UPDATE SKIP LOCKED`, `pg_advisory_xact_lock*`, `STABLE PARALLEL SAFE` UDFs, `40001`/`40P01` retries, bounded retry backoff on retryable SQLSTATEs only).
   - HikariCP/JDBC pool configuration (`statement_timeout`, `lock_timeout`, `idle_in_transaction_session_timeout`, tight pool sizing aligned with PgBouncer, granular `application_name`, TLS `sslmode=verify-full`).
2. **Emit / update `docs/runbooks/postgres-ops-and-admin-checklist.md` — (B) DB-Admin / Cloud-Console / IaC Controls:**
   Use this exact concise checklist structure (only checking items verified in IaC/Terraform/Docker configs; never paste real credentials/secrets — use `<placeholder>` or `TODO`):

```markdown
# PostgreSQL Ops, Server & Admin Checklist (Out-of-Repo Controls)

## 1. Roles, Least Privilege, Auditing & Network/Storage Boundary
- [ ] Separate non-superuser DB owner/`app_migrator` (no prod tables in `postgres` DB), `app_runtime` (fresh zero-privilege role + minimal additive DML `GRANT`s; no `UPDATE` on immutable/audit tables), `ops_dba` (`pg_monitor`, `pg_signal_backend`, PG 17 `pg_maintain`), and `backup_user` (`pg_read_all_data` / `REPLICATION` + `pg_checkpoint`); `NOINHERIT` personal logins + `NOLOGIN` group roles (`SET ROLE`); `REVOKE CREATE ON SCHEMA public FROM PUBLIC` (mandatory on PG <= 14 upgrades); never grant `pg_*_server_files`/`pg_execute_server_program` casually.
- [ ] Bind `listen_addresses` strictly to explicit private interface IP(s) + firewall (never `'*'`); enforce TLS 1.2+/1.3 (`ssl = on`, `sslcompression = 0`, `pg_hba.conf` strict first-match `hostssl`, `scram-sha-256` or `cert`/`clientcert=verify-full` — **zero `trust`**, never `trust clientcert=1`, PG 18 `md5` deprecated/`oauth`, PG 17 `sslnegotiation=direct`), client `sslmode=verify-full`; never pass `psql -W`/`--password`.
- [ ] Enable `pgaudit` (session + per-column PII object auditing) forwarded off-host to immutable SIEM; verify unprivileged roles cannot read `pg_statistic`/`pg_statistic_ext_data`; isolate OS file permissions (`0700`) and audit-log tablespace/I/O from OLTP.

## 2. Connection Pooling, Config Governance & Timeouts (PgBouncer + `postgresql.conf`)
- [ ] Never ship default `postgresql.conf` to prod; include explicit units (`MB`/`GB`/`ms`) on every GUC; PgBouncer (`6432`) `pool_mode = transaction`, `auth_type = scram-sha-256` + `SECURITY DEFINER` `auth_query` blocking superusers, `max_prepared_statements > 0` (1.21+), multi-core `so_reuseport = 1` + unique `peer_id` + `[peers]`, `N_instances * sum(pool_size + reserve) <= max_connections - superuser_reserved_connections`; bypass for `pg_dump`.
- [ ] Server-side defense-in-depth timeouts: `idle_in_transaction_session_timeout`, `idle_session_timeout`, `lock_timeout`, `statement_timeout`, and **PG 17 `transaction_timeout`**; `allow_alter_system = off` (PG 17+); standby-first `RESTART ALL` runbook for `max_connections`/`max_worker_processes`/`max_wal_senders`/`max_prepared_transactions`/`max_locks_per_transaction`.
- [ ] `deadlock_timeout >= 1s`; `max_locks_per_transaction` & `max_pred_locks_per_*` sized for partition/SSI workloads; `jit = off` globally for latency-sensitive OLTP.

## 3. Durability, WAL, Checkpoints, Disk & OS Hygiene
- [ ] `fsync = on`, `data_sync_retry = off` (mandatory on Linux/ext4/XFS), `full_page_writes = on`, `data_checksums = on` (default in PG 18), `wal_compression = lz4` (or `zstd`), `default_toast_compression = lz4`, `wal_level = replica` (or `logical`), `wal_log_hints = on` (for `pg_rewind`).
- [ ] `checkpoint_completion_target = 0.9`, `checkpoint_timeout = 15-30min`, `max_wal_size` sized to `WAL_interval * 1.9`, `min_wal_size` tuned for WAL recycling, `max_slot_wal_keep_size` (+ PG 18 `idle_replication_slot_timeout`) set.
- [ ] Separate filesystems/volumes for `PGDATA`, low-latency `pg_wal` (validated via `pg_test_fsync`, BBU/barrier-safe), and PostgreSQL logs (with `log_rotation_size`, `log_rotation_age`, `log_truncate_on_rotation` — never log to `PGDATA`); align partitions & FS blocks to 8 KB pages (`noatime`, `wal_recycle = off` on CoW FS); Linux `THP = never` + static `huge_pages = try`/`on` (`RLIMIT_MEMLOCK` + `CAP_IPC_LOCK`), high `LimitNOFILE`/`fs.file-max` (avoid systemd soft-`1024`), `RLIMIT_CORE = 0`, `TCP_USER_TIMEOUT` + keepalives; keep OS & `glibc`/`libm` patched; `seq_page_cost = 1.0`, SSD `random_page_cost = 1.1`, `effective_io_concurrency` tuned, PG 18 `io_method` (`worker`/`io_uring`) evaluated.

## 4. Memory, Autovacuum & Wraparound Protection
- [ ] `shared_buffers` (~25% RAM), `effective_cache_size` (~50-75% RAM), conservative global `work_mem` + `hash_mem_multiplier`, `temp_tablespaces` + `temp_file_limit` set, `pg_prewarm` (`autoprewarm`) enabled, Linux `vm.overcommit_memory = 2` / `oom_score_adj` configured.
- [ ] `autovacuum = on`, `track_counts = on`, `autovacuum_vacuum_cost_delay = 2ms`, `autovacuum_vacuum_cost_limit` scaled proportionally with `autovacuum_max_workers`, explicit `autovacuum_work_mem` (`index_vacuum_count <= 1`; PG 17 `TidStore`), audit `pg_class.reloptions` for cost-pool opt-outs & `pg_catalog` bloat.
- [ ] Alerts configured on `age(datfrozenxid)`, `mxid_age(datminmxid)` (well below `200M`), `PGDATA`/`pg_wal`/log disk %, `checkpoints_req`, `buffers_backend`, and inactive `pg_replication_slots`.

## 5. Observability, Replication, Backups, PITR & Upgrades
- [ ] `postgresql-contrib` pre-installed (`pg_stat_statements` [>10 ms avg / `total_exec_time DESC`], `pageinspect`, `pgstattuple_approx`, `pg_buffercache`, `pg_freespacemap`, `btree_gist`, `pg_trgm`, `amcheck`); managed PaaS extension whitelist verified before adopting external extensions (vet PGXN C extensions as superuser-equivalent).
- [ ] `pg_test_timing`-validated `track_io_timing = on`, `log_lock_waits = on`, `log_checkpoints = on`, `log_temp_files = 0`, `log_autovacuum_min_duration`, `log_startup_progress_interval`, sampled slow logs (`log_min_duration_sample` + `log_statement_sample_rate` + `log_min_duration_statement`, `jsonlog`), proactive log alerts (`pgBadger`/SIEM), long-term cumulative metric snapshots (Prometheus/PMM/PGWatch/`pg_statviz`); monitor `pg_stat_io` `(backend_type, object, context)`, `pg_stat_progress_*`, PG 17 `pg_stat_checkpointer`, and `pg_stat_database_conflicts`; never call `pg_stat_reset()`.
- [ ] **HA & Replication:** `>= 2` standbys (`>= 3` nodes for sync rep `ANY 1`/`FIRST 1`, `remote_apply` if standby RYW needed), consensus HA orchestrator (Patroni + odd-quorum mTLS etcd & `KillMode=process`, or CloudNativePG — no homegrown failover scripts), `pg_rewind` drilled, `hot_standby_feedback` isolated from long analytics (use logical replica; PG 17 `sync_replication_slots` for failover-safe logical slots); primary + all-standby `idx_scan` audit before `DROP INDEX CONCURRENTLY`.
- [ ] **Upgrades:** Regular minor upgrades rolled standbys-first; read ALL intervening major & minor release notes; rehearse `pg_upgrade --check`/`--clone`/`--jobs` on real backup with `EXPLAIN (ANALYZE, BUFFERS)` & load regression tests + `vacuumdb --all --analyze-in-stages` (PG 18 preserves base stats + check `--no-data-checksums` & `pg_trgm`/FTS `REINDEX CONCURRENTLY`!); online logical cutover drains LSN + copies sequences + `ANALYZE`.
- [ ] **Backups & PITR Drills:** Automated off-host encrypted physical backups (Barman/pgBackRest or PG 17 `--incremental`/`pg_combinebackup`) + continuous WAL archiving (never inside `PGDATA`) + automated isolated restore drills (`pg_verifybackup` + `pg_waldump` + startup + `amcheck`/`pg_checksums`, `archive_command = false` on staging, UTC `recovery_target_time`, `recovery_target_action = 'pause'`).
```
