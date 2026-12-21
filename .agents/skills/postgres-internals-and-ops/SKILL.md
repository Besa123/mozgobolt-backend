---
name: postgres-internals-and-ops
description: >-
  Design, implement, and audit PostgreSQL storage internals, MVCC/SSI isolation, HOT/VACUUM/bloat,
  locks, zero-downtime DDL, WAL/buffers/fsync/AIO, PgBouncer, backup/PITR/replication/upgrades, and
  DB security on Kotlin/JVM, Ktor, Exposed, and HikariCP. Use for horizons, fillfactor, DDL pileup,
  SKIP LOCKED, MERGE/ON CONFLICT, LISTEN/NOTIFY, RLS/pgaudit, Blink-Tree/LSM, sync rep, slots, or
  pg_upgrade. Not for SQL queries, indexing, EXPLAIN, PL/pgSQL, or extensions
  (postgres-sql-and-query-craft), HTTP/JWT/KMS (backend-security), or privacy.
---

# PostgreSQL Internals, Concurrency & Zero-Downtime Ops

Principal-level PostgreSQL storage internals, MVCC/SSI, vacuum/bloat, zero-downtime DDL/refactoring, WAL/I/O durability, HA, and DB-admin boundaries for Kotlin/JVM, Ktor, Exposed, Flyway, HikariCP, and PgBouncer.

## Activate When
- **MVCC, bloat & storage:** `RC`/`RR`/`SSI`, horizons, subtxns, TOAST, HOT/`fillfactor`, autovacuum, wraparound, slotted pages, `Blink-Tree`, LSM/RUM, SSD FTL/log stacking.
- **Locks, DDL & refactoring:** Relation/row locks, DDL pileup, rewrite DDL (`attnum` 1,600, `NOT NULL`, `DEFAULT` partition), 5-phase expand-contract, sync/audit triggers, soft deletes, hot counters, `SKIP LOCKED`, `MERGE`/`ON CONFLICT`, `LISTEN`/`NOTIFY`, deadlocks, advisory locks.
- **Durability, HA, ops & DB security:** WAL/`fsync`/`data_sync_retry`/PG 18 AIO, rings, `synchronous_commit`, PgBouncer, `pg_stat_io`/logs, backups/PITR, streaming/logical/sync rep, slots, `pg_upgrade`/logical cutovers, standby-first `RESTART ALL`, ledgers, `security_barrier`/`security_invoker`, `FORCE RLS`/`pgaudit`, **(A)/(B) checklist**.

Sibling boundaries: `postgres-sql-and-query-craft` (SQL/3VL/windows/CTEs, indexing/`EXPLAIN`, views/partitioning, PL/pgSQL, types/extensions), `backend-security` (HTTP/JWT/OAuth2/KMS/SSRF), `privacy-and-human-factors` (PbD/accounts), `threat-modeling-and-assurance` (DFDs/SDR), `distributed-correctness` (sagas/outbox/consensus), `exposed` (ORM).

## Tie-Breaker Order
1. **Crash Durability & Integrity > Throughput.** Keep `fsync`, `full_page_writes`, `data_sync_retry=off` (Linux); enforce invariants declaratively (`CHECK`/`UNIQUE`/`FK`/`EXCLUDE`/ledgers).
2. **Zero-Downtime Availability > Migration Convenience.** Wrap blocking DDL in `SET LOCAL lock_timeout` + retry; use `CONCURRENTLY`, expand-contract, and `SKIP LOCKED` batches.
3. **Engine-Aligned Writes & Short Horizons > Reactive Tuning.** Fix pinned horizons, non-HOT churn, hot-row contention, unaligned WAL, and row-by-row TTL deletes first.
4. **Explicit Repo vs. DB-Admin Boundary > Assumptions.** Apply **(A)** repo controls directly; emit `docs/runbooks/postgres-ops-and-admin-checklist.md` for **(B)** server/role/storage/IaC controls.

## Pre-Work Algorithm
### Mode A: Design / Implement
1. **Split boundary:** **(A) Repo** (Flyway DDL, `ALTER TABLE SET`, constraints, Exposed txn/lock/retry, HikariCP) vs. **(B) DB-Admin/IaC** (`postgresql.conf`, roles, PgBouncer, storage/`pg_wal`/logs, `pg_stat_statements`, TLS, PITR).
2. **Open ONLY matching reference(s)** from Routing Table.
3. **Apply & verify:** Enforce Gates & Hard NEVERs; prove on real PostgreSQL integration tests (not fakes); emit `docs/runbooks/postgres-ops-and-admin-checklist.md` for **(B)**.

### Mode B: Audit / Review
1. **Audit repo:** Flyway DDL, txn isolation/retries, Exposed `UPDATE` cols, hot counters, `LISTEN`/advisory locks under PgBouncer, RLS/audit/ledgers, HikariCP timeouts against Gates.
2. **Apply (A) & report (B):** Fix/flag **(A)** with `(Violated Invariant, Failure Trace, Sound Fix + Verification Query)` and emit `docs/runbooks/postgres-ops-and-admin-checklist.md` for **(B)**.

## Binary Gates (Must Pass)
- [ ] **Isolation & Horizons:** Zero `RC` check-then-act/lost-update races; `RR`/`SSI` retry `40001`; `SERIALIZABLE` on 100% of interacting txns; read UDFs `STABLE PARALLEL SAFE`; zero network/think-time in txns; `idle_in_transaction_session_timeout` set; `<= 64` live subtxns.
- [ ] **HOT, Vacuum, Bloat & TTL:** Hot cols unindexed; changed-col `UPDATE`s only; minimal secondary indexes; `fillfactor < 100` & tuned `autovacuum_vacuum[_insert]_scale_factor`; `cost_limit` scaled with workers & cost-pool opt-outs audited; `vacuum_truncate=off` on replica-read hot tables; chunked keyset `SKIP LOCKED` backfills; time-partition `DETACH CONCURRENTLY`/`DROP` (no `DEFAULT`); `pg_catalog` temp bloat & PG 17 `TidStore`/`transaction_timeout` checked; explicit index names + primary & standby `idx_scan` + `NOT indisunique` before `DROP INDEX CONCURRENTLY`; batch writes (`pg_current_xact_id_if_assigned()`) & monitor XID/MultiXact age.
- [ ] **Locks, Concurrency & Zero-Downtime Refactoring:** Blocking DDL uses `SET LOCAL lock_timeout` + retry; 5-phase expand-contract (Expand DDL -> backfill -> deploy v2 -> drain v1 -> Contract DDL) even on rolling single-app deploys; sync triggers use `IS DISTINCT FROM`, `WHEN (pg_trigger_depth() = 0)`, `AFTER` deltas; `COUNT(*)`/`EXISTS`/`NOT EXISTS` for NULL/orphan checks; `CREATE INDEX CONCURRENTLY`; `REFRESH MATERIALIZED VIEW CONCURRENTLY`; 2-phase `NOT VALID`->`VALIDATE` (+ 3-step/PG 18 `NOT NULL`, `USING INDEX`, pre-`ATTACH` `CHECK`); `deleted_at` + partial unique indexes; `set_config('app.actor_id', $1, true)` for pooled audits; batch updates pre-locked `ORDER BY pk ASC` (`FOR NO KEY UPDATE`); append-only hot counters + `SKIP LOCKED` `ON CONFLICT`; `ON CONFLICT` for concurrent upserts; ephemeral `LISTEN`/`NOTIFY` (`LISTEN`->snapshot+watermark->unique IDs, dedicated conn); 64-bit `pg_advisory_xact_lock*`; `40P01`/`55P03` retried.
- [ ] **Storage, Disk & Engine:** Monotonic PKs (`bigint IDENTITY`/`uuidv7()`) for rightmost `fastpath`; large blobs in S3; 8 KB FS alignment, Linux `THP=never` + static `huge_pages=try`/`on`, separate `PGDATA`/`pg_wal`/logs (`wal_recycle=off` on CoW FS, log caps) **(B)**; soak/staging `EXPLAIN` & load benchmarks; OS/`glibc` patched.
- [ ] **Durability, Pooling, HA & Upgrades:** Non-default config with explicit GUC units; `fsync`/`full_page_writes`/`data_checksums`/`wal_log_hints=on`, `data_sync_retry=off` (Linux), `wal_compression=lz4/zstd`; PgBouncer `N*pool_size < max_connections` (~`<= 4×` cores), `so_reuseport`/`peer_id`/`max_prepared_statements`; standby-first `RESTART ALL`, `allow_alter_system=off` (PG 17+); `max_slot_wal_keep_size` (+ PG 18 `idle_replication_slot_timeout`), `>= 2` standbys (`>= 3`-node sync rep, `remote_apply` for standby RYW), Patroni (odd-quorum mTLS etcd/`KillMode=process`)/CNPG, off-host backups + `pg_verifybackup`/`pg_waldump`/`amcheck` + `pg_dumpall -g` + staging `archive_command=false` PITR drills; intervening release notes audited + online logical LSN drain & sequence copy.
- [ ] **Security, Parity & Admin Boundary:** Dev/CI/prod PG parity, versioned DDL + negative constraint tests, credential-free schema/PII/unit docs; `pg_test_timing` before `track_io_timing`, `pgBadger` log alerts & long-term stats trending; private `listen_addresses`, `hostssl` + `verify-full` + `scram-sha-256`/`cert`, non-superuser DB owner, `REVOKE CREATE ON SCHEMA public FROM PUBLIC`, `NOINHERIT` + `SET ROLE` + predefined roles, `security_barrier`+`security_invoker` views, `ENABLE`+`FORCE` RLS (`RETURNING` parity), atomic `SECURITY DEFINER` (`pg_temp` last), `ALTER DEFAULT PRIVILEGES FOR ROLE`, `pgaudit`, FK-free `audit_log`, AEAD AAD & KMS blind indexes; `docs/runbooks/postgres-ops-and-admin-checklist.md` emitted for **(B)**.

## Hard NEVER Guards
- **NEVER** run default `postgresql.conf` in prod, omit GUC units, log inside `PGDATA`, delete `pg_wal`/`pg_xact`, store backups in `PGDATA`/same disk, mix `pg_dump`+WAL for PITR, or treat RAID/snapshots/replicas as backups.
- **NEVER** disable `fsync`/`full_page_writes`/`autovacuum`/`track_counts`, confuse `fsync=off` with `SET LOCAL synchronous_commit=off`, set `data_sync_retry=on` on Linux/ext4/XFS, `kill -9` PG backends, set `zero_damaged_pages=on` on a primary, delete `backup_label`, shortcut with `pg_resetwal`, or run `pg_ctl -m immediate` routinely.
- **NEVER** run blocking DDL without `SET LOCAL lock_timeout` + retry, deploy new app before Expand DDL, skip expand-contract on rolling deploys, nest `BEGIN`/`COMMIT`, write sync triggers with `NOT (NEW.a = OLD.a)` or no `pg_trigger_depth()`, check NULLs with `COUNT(col)` or backfill booleans with `!= TRUE`, add volatile `DEFAULT`/`GENERATED STORED` cols live, assume `ATTACH PARTITION CONCURRENTLY`, add `DEFAULT` partitions on `DETACH CONCURRENTLY` tables, use delete-and-reinsert soft-delete triggers, drop SAC views before migrating access controls, enforce read-only via `COMMENT`, or omit `FOR ROLE` on `ALTER DEFAULT PRIVILEGES`.
- **NEVER** mix `SERIALIZABLE` with `RC`/`RR` on interacting txns, run `SERIALIZABLE` on replicas, use `FOR SHARE` on hot OLTP, or use session locks/temp tables/GUCs/`LISTEN` over PgBouncer txn pooling.
- **NEVER** use unguarded `MERGE` for concurrent OLTP upserts, sync-trigger hot counters, microsecond `timestamptz` `UNIQUE`, `LISTEN`/`NOTIFY` as a durable queue, `COMMIT` in cursor `FOR` loops, or update unchanged indexed cols.
- **NEVER** raise `autovacuum_max_workers` without scaling `cost_limit`, run unbounded mass `UPDATE`/`DELETE`s, run direct `pg_catalog` DML (`UPDATE pg_index`/`pg_constraint`), call `pg_stat_reset()` in prod, drop `idx_scan=0` indexes without checking standbys & `indisunique`, or skip `VACUUM ANALYZE` post-`VACUUM FULL`.
- **NEVER** deploy 2-node sync rep for HA, DIY multi-master logical rep, split RMW across async standby + primary, use homegrown failover scripts, assume `synchronous_commit=on` gives standby RYW, raise `max_connections` et al. on primary before standbys, leave slots unbounded, use removed `standby_mode`/`wal_keep_segments`/`old_snapshot_threshold`, use bare `archive_command='cp'` or `archive_cleanup_command` on shared archives, pair `hot_standby_feedback=on` with long analytics/`recovery_min_apply_delay`, boot restores with prod `archive_command`, disable SELinux or run plaintext etcd/Patroni REST, or cut over logical upgrades without LSN drain & sequence copy.
- **NEVER** run app traffic as owner/superuser, let superuser own app DBs/views, use `psql -W`/`--password`, set `listen_addresses='*'`, use `trust` (or `trust clientcert=1`) in `pg_hba.conf`, use untrusted PLs for app code, rely on subtractive/column `REVOKE` over table `GRANT`, use DB-side `pgcrypto` key-in-SQL / unpinned `SECURITY DEFINER`, add FKs to `audit_log`, keep deleted users behind soft-delete flags, bare-hash low-entropy PII, or expose `pg_statistic*`.

## Routing Table (Open Only What Applies)
| Task or Engineering Boundary | Open Reference |
|---|---|
| MVCC, alignment, TOAST, RC/RR/SSI retries, snapshots, subtxns, horizon | [mvcc-isolation-and-horizons.md](./references/mvcc-isolation-and-horizons.md) |
| Pruning, HOT/`fillfactor`, write amp, Vacuum/Autovacuum, freezing/XIDs, bloat, temp bloat, unused indexes, TTL drops | [vacuum-hot-freezing-and-bloat.md](./references/vacuum-hot-freezing-and-bloat.md) |
| Relation/row locks, Fast-Path 16-part cap, MultiXacts, `FOR SHARE`, hot counters, `MERGE`/`ON CONFLICT`, `LISTEN`/`NOTIFY`, `SKIP LOCKED`, deadlocks, advisory/SSI/LWLocks | [locks-and-concurrency-primitives.md](./references/locks-and-concurrency-primitives.md) |
| DDL pileup, zero-rewrite vs rewrite DDL, 2-phase constraints, 5-phase expand-contract, sync triggers (`IS DISTINCT FROM`/`pg_trigger_depth`), structural/data/RI refactoring, soft-delete/audit triggers | [zero-downtime-ddl-and-schema-refactoring.md](./references/zero-downtime-ddl-and-schema-refactoring.md) |
| Slotted pages, `Blink-Tree`/overflow/`fastpath`, Heap vs IOT, Row/Column/Wide-Column, LSM/RUM, Locks vs Latches, ARIES vs PG recovery, SSD FTL/log stacking, soak benchmarks | [storage-engines-disk-and-io-internals.md](./references/storage-engines-disk-and-io-internals.md) |
| Backups, RAID/snapshot myths, PITR, `pg_verifybackup`/`pg_waldump`/`amcheck`, minor/major `pg_upgrade`, release notes, staging tests, online logical cutovers | [backup-pitr-and-upgrades.md](./references/backup-pitr-and-upgrades.md) |
| Streaming & logical rep, slots, Hot Standby, sync rep, standby-first `RESTART ALL`, Patroni/CNPG fencing, `pg_rewind`, DIY multi-master & split-node RMW bans | [replication-ha-and-failover.md](./references/replication-ha-and-failover.md) |
| Buffers/CLOCK-sweep/rings, memory/OOM & GUC units, WAL/FPIs/`fsync`/`data_sync_retry`/PG 18 AIO/tiered `synchronous_commit`, `allow_alter_system`, PgBouncer `so_reuseport`/`max_prepared_statements` | [buffer-wal-and-pooling.md](./references/buffer-wal-and-pooling.md) |
| Disk-full/`pg_wal` bans, off-`PGDATA` logs, `pgBadger`/log alerts, `pg_stat_io`/long-term stats trending (`pg_statviz`), OS/`glibc` upgrades, **(A)/(B) admin checklist** | [ops-monitoring-and-admin-checklist.md](./references/ops-monitoring-and-admin-checklist.md) |
| Surrogate+natural PKs, collations/Y2K38, purge, ledgers, idempotency, ACL vs `audit_log`, `listen_addresses`/`pg_hba.conf`/`psql -W`, non-superuser ownership, `security_barrier`/`security_invoker`, `FORCE RLS`, `pgaudit`, BMA, AEAD/blind indexes | [schema-security-ledgers-and-integrity.md](./references/schema-security-ledgers-and-integrity.md) |
| Service DB boundaries, polyglot/Cassandra/TimescaleDB, sharding, Event Store, OLAP Star/Snowflake, columnar event stores (MergeTree), raw SLO events | [data-architecture-olap-events-and-sharding.md](./references/data-architecture-olap-events-and-sharding.md) |
