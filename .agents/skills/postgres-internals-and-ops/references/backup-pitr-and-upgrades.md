# Backups, Point-in-Time Recovery (PITR) & Zero-Downtime Upgrades

## 1. Crash Recovery, Backup Myths & Backup Strategy Matrix

- **Core Axiom:** Plan the **recovery** (RPO, RTO, granularity, cross-version need) first, then pick the backup topology. A **recovery artifact must match its restore contract** (physical vs. logical, full vs. **differential** vs. incremental, consistent snapshot). Combine automated off-host **immutable/separate-account** physical backups (WORM/Object Lock so a compromised primary account cannot wipe backups) with logical dumps when selective or cross-version extraction is needed. Alert explicitly on **missed, delayed, or failed backup runs and failed restore drills**. **"A backup that is not automated and restore-tested is no backup at all."**
- **Replication Is Movement/Synchronization, NOT Backup:** Physical replicas & delayed standbys propagate `DROP TABLE`, bad `UPDATE`s, and corruption; backup is isolated point-in-time recovery storage. Provision DB, WAL, and outbox/queue disks for **worst-case full backlog**, never steady-state empty queues.
- **Why RAID, Filesystem Snapshots & Replicas Are NOT Backups:**
  - **RAID1/5/6/10** mirrors filesystem and database corruption byte-for-byte onto every redundant disk.
  - **Filesystem / VM / block snapshots** cannot safely back up a running PostgreSQL cluster unless cleanly shut down OR wrapped in `pg_backup_start()`/`pg_backup_stop()` on one persistent session — and are **unsafe across multiple tablespaces** unless guaranteed atomic across every volume simultaneously. Never restore a snapshot on top of a running `PGDATA`!
  - **Physical replicas & delayed standbys** replicate `DROP TABLE`, bad `UPDATE`s, and primary WAL corruption; delayed replicas fail the instant discovery exceeds the configured delay window.
  - **Never store backups on the same filesystem or hardware as `PGDATA`** (e.g., `/mnt/pgdata/backups`) and never rely on fragile homegrown shell backup scripts (which silently break across container/OS/K8s changes) — use PostgreSQL-aware backup managers (**pgBackRest**, **Barman**, or WAL-G) with offsite redundant storage and alerting.
- **Crash Recovery & WAL Recycling:** Crash recovery replays WAL forward from the latest checkpoint; recovery RTO scales with WAL volume since the last checkpoint (`checkpoint_timeout`, `max_wal_size`, `checkpoint_completion_target = 0.9`). Size `min_wal_size` so WAL segments are recycled (renamed) rather than unlinked/recreated under heavy writes. Every WAL record has a CRC and `prev` back-pointer; **NEVER** run `pg_resetwal` as a startup shortcut (discards unapplied WAL and causes silent data corruption).

| Capability | Logical (`pg_dump -F c` / `-F d` + `pg_dumpall -g`) | Physical (`pg_basebackup` / Barman / pgBackRest + WAL) |
|---|---|---|
| **Scope & consistency** | Single DB at dump **start** snapshot; `pg_dumpall` is sequential (inconsistent across DBs) | Whole cluster atomically consistent across all DBs |
| **Live DDL during backup** | Blocked (`AccessShareLock` on dumped tables; bound via `--lock-wait-timeout`) | **Allowed** |
| **PITR & RPO -> 0** | **No** (NEVER mix `pg_dump` with WAL files!) | **Yes** (base backup + continuous/streaming WAL) |
| **Selective table/DB restore** | Yes (`pg_restore` — see dropped-table caveat below) | No directly (restore physical to temp cluster -> `pg_dump`) |
| **Cross-major / cross-arch** | **Yes** (always run **target** version's `pg_dump`) | **No** (same major version + CPU arch; then `pg_upgrade`) |
| **Parallel / Incremental** | `-F d -j N` dump; `-j N` restore on `-F c`/`-F d` | Barman/pgBackRest (`rsync`/block-diff); **PG 17+ native** `pg_basebackup --incremental` + `summarize_wal = on` + `pg_combinebackup` |

- **Non-Exclusive Physical Backup Invariants (PG 15+ removed exclusive API):**
  - Prefer `pg_basebackup` (`-X stream`, `-c fast`, `--max-rate=<rate>` to avoid saturating primary I/O, `--compress=server-zstd|lz4` on PG 15+, `--manifest-checksums=SHA256`, `-t blackhole` for throughput dry runs, monitor via `pg_stat_progress_basebackup`) or Barman/pgBackRest (`--get-wal` recovers active partial WAL segments for near-zero RPO). Offload physical backups onto a physical standby to spare primary I/O.
  - **WAL Archiving & Cleanup Safety:** Never use bare `archive_command = 'cp %p /archive/%f'` (no `fsync`, silently overwrites colliding segments) — use pgBackRest, WAL-G, or PG 15+ `archive_library`. Never set `archive_cleanup_command = 'pg_archivecleanup ... %r'` against a shared WAL archive used by multiple standbys or older base backups (deletes WAL still needed for PITR/slower standbys).
  - When using low-level `pg_backup_start()` / `pg_backup_stop()` on one persistent session: copy `$PGDATA` excluding `pg_wal/*` and `pg_replslot/*`, write `labelfile` byte-for-byte to `backup_label` and `spcmapfile` to `tablespace_map`, and capture all bracketing WAL (and back up out-of-`PGDATA` configs such as Debian `/etc/postgresql/`). **NEVER edit or delete `backup_label`** (causes silent corruption from wrong start LSN).
- **Globals Omission & Dropped-Table Recovery Traps:**
  - `pg_dump` backs up one database and **omits cluster-wide roles & tablespaces** -> always pair logical dumps with `pg_dumpall -g` (`--globals-only`).
  - `pg_restore -t tbl` restores table data **without indexes, constraints, triggers, or grants**. Recover complete table definitions using TOC filtering (`pg_restore -l`/`-L`) or `--section=pre-data` -> data -> `--section=post-data` via a scratch database, verifying all constraints/indexes/grants afterward.
- **Logical Restore Memory & Post-Restore Rules:** Under `pg_restore -j N`, each worker can allocate `maintenance_work_mem` for index builds -> verify **`shared_buffers + (jobs * maintenance_work_mem)`** fits RAM without swapping; raise `max_wal_size`/`wal_buffers`; **always run `vacuumdb --all --analyze-in-stages` immediately after restore** (and re-enable autovacuum if paused).
- **Mandatory Automated Backup Restore Drills:** Enable `data_checksums = on` (default on in **PG 18** `initdb`), and automate periodic isolated restore drills: (1) copy base backup to test host, (2) validate manifest checksums with **`pg_verifybackup`**, (3) stage WAL and verify parseability with **`pg_waldump`**, (4) start PostgreSQL to consistent recovery state, (5) verify page/index integrity via **`amcheck`** (`bt_index_check`/`verify_heapam`), offline **`pg_checksums -D <restored_dir>`** (`recovery_target = 'immediate'` + `recovery_target_action = 'shutdown'`), or `pageinspect`.
- **Cryptographic Backup Security, Compromise Recovery & Crypto-Shredding:**
  - **Signed Backups:** `pg_verifybackup` SHA-256 manifests catch accidental bit rot only — sign backup manifests/archives cryptographically (separate signing key/HSM) and **verify signatures before every restore** so an attacker modifying both archive and manifest is rejected.
  - **Tainted Backups & Partial-Restore Splicing:** Record compromise **inflection timestamps**; skip tainted backups taken during the intrusion window and splice clean pre-compromise base snapshots with verified post-remediation deltas where full PITR rollback is unacceptable. Track any **isolated compromised DB** retained for forensics as **bounded remediation debt** with a hard expiry — never leave it running indefinitely.
  - **Crypto-Shredding & Erasure Law:** Wrap sensitive rows/blobs with per-tenant/per-subject Data Encryption Keys (**DEKs**) stored in KMS; destroying the DEK on statutory erasure ensures immutable historical backups can **never resurrect deleted rows** on restore. Track key ID (`kid`) per row so **key rotation** rolls out via chunked `SKIP LOCKED` background re-encryption.
  - **Encryption Migration Trade-Off:** Transparent disk encryption (TDE) leaves SQL migrations unaffected (but does **not** stop SQLi or logical dumps); app-level column encryption protects backups/DBAs at the cost of complicating SQL-level transform backfills, unique/range indexes, and key-rotation rewrites.

---

## 2. Point-in-Time Recovery (PITR) Discipline

- **UTC Everywhere:** Configure NTP and UTC across all servers and logs so `recovery_target_time` never suffers DST ambiguity.
- **Recovery Targets (`$PGDATA/recovery.signal` + `postgresql.conf`):**
  - `recovery_target_time` (exact UTC timestamp), `recovery_target_xid`, `recovery_target_lsn` (locatable via `pg_waldump`), `recovery_target_name` (created ahead of risky changes via `pg_create_restore_point('label')`), or `recovery_target = 'immediate'`.
  - Keep **`recovery_target_action = 'pause'`** (default) so the recovered cluster opens read-only for operator verification before calling `pg_promote()` (rather than immediately promoting and incrementing the 32-bit timeline).
- **Staging Archive-Clobber Guard:** Before starting ANY restored backup on a staging/DR host, **force `archive_command = false`** (and audit `postgresql.conf`, `conf.d/`, and `postgresql.auto.conf`) so the restored instance can NEVER push diverged WAL into the production archive bucket!
- **No Backward Target Edits Mid-Replay:** Recovery targets are not hot-reloaded; if replay already passed a newly edited `recovery_target_xid` or `recovery_target_name`, PostgreSQL will blow past it to the end of WAL (re-applying the accidental `DROP`!). Always restore fresh from the base backup when moving a target backward.
- **PITR vs. Snapshot CoW Contention:** Running storage-level CoW snapshots during peak WAL/checkpoint spikes triggers severe copy-on-write IOPS contention and latency cliffs; schedule heavy base backups/snapshots off-peak or offload physical backups to a standby.

---

## 3. Zero-Downtime Upgrades, Release Notes & Regression Testing

- **Regular Minor & Major Upgrade Cadence:** Minor releases (~quarterly; bug, corruption & security fixes only, zero storage format change) are **safer to apply than to skip**; major versions receive 5-year community support. Still read **every minor release note** — minor patches occasionally require manual post-upgrade actions (e.g., `REINDEX CONCURRENTLY` for index/extension fixes).
- **Read ALL Intervening Major Release Notes on Skip-Upgrades:** PostgreSQL allows direct multi-major jumps (e.g., PG 13 -> 16), **but** subtle semantic changes introduced in middle versions will not be repeated in the target version's release notes (e.g., PG 15 changed fractional `interval` inputs for units `> months` from **truncating** to **rounding**, turning `'1.333 years'::interval` from `1 year 3 mons` into `1 year 4 mons`!). Always audit every intervening major and minor release note for behavior changes, removed GUCs, extension compatibility, and OS `libc` collation shifts.
- **Mandatory Realistic Staging Plan & Load Regression Testing:** Major versions alter planner heuristics and defaults (e.g., PG 12 CTE auto-inlining flipping Hash Joins into slower Nested Loops, or default `jit = on` adding LLVM compile latency to OLTP queries crossing `jit_above_cost`). Rehearse the upgrade on a real production backup in staging, diff **`EXPLAIN (ANALYZE, BUFFERS)`** across all critical queries, and run realistic load tests before production cutover.
- **Minor Upgrades (`16.x -> 16.y`):** Test on one standby -> roll remaining standbys -> upgrade primary (`CHECKPOINT;` + `-m fast`) -> restore hot working set via `pg_prewarm`.
- **In-Place Major Upgrades (`pg_upgrade`):**
  1. Audit all intervening release notes (extensions, collation/OS `libc` changes, PG 18 `pg_trgm`/FTS `REINDEX CONCURRENTLY`).
  2. Rehearse on a real production backup; run `pg_upgrade --check`.
  3. Take & verify a production backup; use `--clone` (CoW reflinks on XFS/Btrfs/APFS) or `--link` (fast, zero extra disk, **irreversible — no `pg_downgrade`**) with `--jobs N`; upgrade physical standbys via `rsync --hard-links --size-only` per official runbook.
  4. **PG 17/18 deltas:** PG 17 `pg_upgrade` preserves logical replication slots/subscriptions; **PG 18 `pg_upgrade` transfers regular optimizer statistics by default, EXCEPT extended statistics (`CREATE STATISTICS`) are NOT preserved** (always run `ANALYZE` on tables with extended statistics and `vacuumdb --all --analyze-only --missing-stats-only`; on PG <= 17 run **`vacuumdb --all --analyze-in-stages`** immediately before opening traffic!). **PG 18 checksum match:** `initdb` enables `data_checksums` by default -> upgrading a non-checksum cluster requires `--no-data-checksums` (or enabling checksums offline first via `pg_checksums --enable`).
- **Online Logical Major Upgrade Cutover (Complete Safe Sequence):**
  1. Provision target major version (new hardware/OS/collation/encoding opportunity) behind PgBouncer; apply schema (`pg_dump --schema-only -f schema.sql`).
  2. Start logical replication (`CREATE PUBLICATION`/`SUBSCRIPTION`, or PG 17 `pg_createsubscriber`) and wait for steady-state zero-lag sync.
  3. **Freeze writes:** Run `PAUSE` on PgBouncer (blocks new queries cleanly without errors).
  4. **Drain in-flight WAL:** Wait until subscriber replay LSN catches up to publisher `pg_current_wal_lsn()`!
  5. **Synchronize ALL sequences:** Copy `last_value` and `is_called` (plus safety offset) for every `IDENTITY`/`SERIAL` sequence to the new server (logical replication skips sequences!).
  6. Drop subscription, verify stats (`ANALYZE`), repoint PgBouncer `[databases]` + `RELOAD`, and `RESUME`.
  - **Live Cross-Engine / Cross-Host Zero-Downtime Parity Gate:** Before any cutover, run continuous **shadow reads / dual-write parity checks** (row counts, aggregate checksums, sampled row hashes) until drift stays zero across a full business window, keeping rollback read-ready until post-cutover stability holds.

---

## 4. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Relying on RAID1, VM snapshots, delayed replicas, or backups stored inside `PGDATA` | RAID mirrors corruption; multi-tablespace snapshots tear WAL/data; replicas replicate `DROP TABLE`; disk failure destroys `PGDATA` + local backups together. | Automate off-host separate-account immutable physical backups + continuous WAL PITR + backup-failure alerts + signed restore drills. |
| Mixing `pg_dump` with WAL archives for PITR, or running `pg_restore -t tbl` for recovery | `pg_dump` is logical and incompatible with WAL replay; `pg_restore -t` omits indexes, constraints, triggers & grants -> prod seq-scan outage. | Use physical base backups + WAL for PITR; restore dropped tables via TOC `-l`/`-L` or `--section=pre-data`/data/`post-data` through a scratch DB. |
| Starting a restored backup on staging without disabling `archive_command` | Restored cluster inherits prod `archive_command` -> pushes diverged WAL into production's archive bucket, corrupting PITR. | Force `archive_command = false` and audit `postgresql.conf`/`conf.d`/`postgresql.auto.conf` before startup. |
| Editing PITR `recovery_target_xid`/`name` backward mid-replay without fresh restore | Replay already passed new target -> target never matches -> replays all the way to end of WAL (re-applying the `DROP TABLE`!). | Always restore fresh from base backup when moving a recovery target backward; keep `recovery_target_action = 'pause'`. |
| Deleting `backup_label` or running `pg_resetwal` to "fix" startup errors | Server skips backup-start LSN or discards unapplied WAL -> silent torn-page/catalog corruption across cluster. | Never delete `backup_label`; never run `pg_resetwal` as a recovery shortcut; use `pg_verifybackup` + valid WAL archive. |
| Online logical upgrade cutover skipping LSN drain & sequence copy | In-flight WAL lost on switch AND every sequence starts at `1` -> instant `23505 unique_violation` outage on all writes. | Pause PgBouncer -> wait for LSN catch-up -> copy all sequence states -> drop sub -> `ANALYZE` -> resume. |
| Skip-upgrading PG 13 -> 16 without reading PG 14–15 release notes or staging plan tests | Middle-version behavioral changes (e.g., PG 15 fractional `interval` rounding) corrupt billing logic; planner changes (CTE inlining, `jit=on`) regress query latency. | Read EVERY intervening major & minor release note; rehearse on real backup with `EXPLAIN (ANALYZE, BUFFERS)` diffs and load tests. |
