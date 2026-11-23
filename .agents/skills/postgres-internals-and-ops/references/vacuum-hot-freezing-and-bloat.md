# Page Pruning, HOT Updates, Vacuum, Freezing & Bloat Recovery

## 1. Opportunistic Page Pruning & HOT Updates

### In-Page Pruning (`heap_page_prune_opt`)
- **Trigger:** Runs opportunistically on **any heap page `SELECT` or `UPDATE`** when either (a) a previous `UPDATE` failed to fit on that page, OR (b) page fill exceeds `fillfactor` (default `100` for tables).
- **Mechanics:** Removes tuples older than the **database horizon** strictly inside that **single heap page** (zero index/VM/FSM updates -> very fast, but **read-only `SELECT`s can dirty heap pages**).
  - Non-HOT pruned pointers become `LP_DEAD` (`3`) because indexes may still point to their `ctid`.
  - When an index scan visits an `LP_DEAD` (or out-of-horizon) heap slot, it sets the index entry's `dead` flag so subsequent index scans skip the heap fetch completely.

### HOT (Heap-Only Tuple) Updates & `fillfactor`
- **Two mandatory conditions for HOT:**
  1. **Zero indexed columns modified** by the `UPDATE`.
  2. **Sufficient free space on the same heap page** for the new version (HOT chains never cross pages).
- **Why HOT is decisive (Heap-Table Write-Amp Physics):** Because PostgreSQL uses heap-organized tables where **every** index points directly to physical tuple `ctid` (no PK indirection layer like InnoDB), a single non-HOT update inserts a new entry into **every** index on the table (even unchanged PK/FK indexes), exploding random writes, WAL FPIs, and index bloat. Keep secondary index count minimal.
- **Chain & pruning mechanics:** Indexes hold **one** entry pointing to the chain head; `HEAP_HOT_UPDATED` (`t_infomask2 & 16384`) chains `t_ctid` to `HEAP_ONLY_TUPLE` (`t_infomask2 & 32768`) successors. On prune, head becomes `LP_REDIRECT` (`2`) pointing to the oldest surviving version, and pruned intermediate `HEAP_ONLY_TUPLE` slots become `LP_UNUSED` (`0`) immediately without waiting for `VACUUM`.
- **HOT chain splits:** If a pinned database horizon blocks pruning and the page fills, the new tuple moves to another page, breaking HOT and inserting a new entry into **every** index.
- **Repo tuning:** Keep frequently updated columns (status timestamps, heartbeat counters, `updated_at`) unindexed or partially indexed; **ensure ORM/Exposed `UPDATE`s modify ONLY changed columns** (full-row `UPDATE`s touching unchanged indexed columns silently defeat HOT and write into every index!); set `ALTER TABLE t SET (fillfactor = 70)`–`85` on hot-update tables (reserves `100 - fillfactor`% of every page exclusively for `UPDATE`s).

### B-Tree Index Page Pruning & Bottom-Up Index Deletion
- Triggered right before a full B-tree leaf page splits (B-tree splits **never** auto-merge back):
  1. **Simple deletion:** Drops entries already flagged `dead` by prior index scans.
  2. **Bottom-Up Index Deletion (PG 14+):** If no entries are flagged `dead`, proactively inspects duplicate-key versions of the same logical row (created by non-HOT updates) via targeted heap checks and deletes out-of-horizon entries before splitting — sharply suppressing index bloat.

---

## 2. Routine Vacuum & Autovacuum Engine

### The 4 Vacuum Phases
1. **Heap Scan:** Skips pages marked `all_visible` in `_vm`; collects removable dead TIDs (`6 bytes` each) into an in-memory buffer (`maintenance_work_mem` default `64MB`; autovacuum uses `autovacuum_work_mem`, default `-1` = inherit; PG <= 16 hard-capped at 1 GB / ~178M TIDs). *(PG 17 replaces the fixed upfront flat TID array with an adaptive radix-tree **`TidStore`**, eliminating wasted upfront allocation and the legacy 1 GB cap — note `pg_stat_progress_vacuum` updates `max_dead_tuples`/`num_dead_tuples` to `max_dead_tuple_bytes`/`dead_tuple_bytes`/`num_dead_item_ids`.)*
2. **Index Vacuuming:** Fires when heap scan finishes **OR** when the TID buffer fills -> **full scan of every index** on the table.
   - Manual `VACUUM (PARALLEL N)` spawns 1 worker per index `> min_parallel_index_scan_size` (`512kB`); **autovacuum is never parallel per table**.
   - If the TID buffer fills mid-table, Phases 1–3 loop -> **`pg_stat_progress_vacuum.index_vacuum_count > 1` signals undersized `autovacuum_work_mem` / `maintenance_work_mem`!**
   - If 0 dead tuples exist (insert-only), skips full index vacuum and runs lightweight cleanup.
3. **Heap Vacuuming:** Re-visits affected heap pages, deletes dead tuples, transitions line pointers to `LP_UNUSED`, updates `_fsm` (making space visible to `INSERT`s) and `_vm` (`all_visible`, `PD_ALL_VISIBLE`).
4. **Heap Truncation & Standby Conflict Hazard:** Trims completely empty contiguous **tail** pages when empty tail `>= 1/16` of table **OR** `>= 1,000` pages. Takes a conditional **`ACCESS EXCLUSIVE`** lock (5s timeout) — **that lock WAL-replicates to physical standbys and cancels in-flight standby queries (`40001`)!** Disable on latency-critical or replica-read hot tables via `ALTER TABLE t SET (vacuum_truncate = off, toast.vacuum_truncate = off)`.

### Autovacuum Architecture & Exact Trigger Formulas
- **Hard prerequisites:** Both `autovacuum = on` AND `track_counts = on`. Disabling `track_counts` silently stops routine autovacuum/autoanalyze!
- **Workers:** Launcher wakes every `autovacuum_naptime` (`1min`), spawns up to `autovacuum_max_workers` (`3`; separate from `max_worker_processes`). Processes regular tables, matviews, and TOAST tables (`TOAST` is vacuumed, never analyzed). Unanalyzed tables store `reltuples = -1` (clamped via `greatest(reltuples, 0)`).
- **Exact triggers:**
  - **Dead-tuple vacuum:** `n_dead_tup > autovacuum_vacuum_threshold (50) + autovacuum_vacuum_scale_factor (0.2) * greatest(reltuples, 0)`
  - **Insert-only vacuum:** `n_ins_since_vacuum > autovacuum_vacuum_insert_threshold (1000) + autovacuum_vacuum_insert_scale_factor (0.2) * greatest(reltuples, 0)` *(populates `_vm` `all_visible` for Index-Only Scans & pre-freezes append-only tables!)*
  - **Auto-analyze:** `n_mod_since_analyze > autovacuum_analyze_threshold (50) + autovacuum_analyze_scale_factor (0.1) * greatest(reltuples, 0)`
- **Large-table repo override:** Default `0.2` (20%) is dangerously lazy on large tables (100M rows = 20M dead tuples before vacuum runs!). Override per table (and `toast.*` if TOAST-heavy) in migrations:
  ```sql
  ALTER TABLE high_churn_table SET (
    autovacuum_vacuum_scale_factor = 0.01,
    autovacuum_vacuum_threshold = 1000,
    autovacuum_analyze_scale_factor = 0.005,
    autovacuum_vacuum_insert_scale_factor = 0.05
  );
  ```

### Cost-Based Throttling & The Shared-Budget Trap
- **Cost weights:** `vacuum_cost_page_hit = 1`, `vacuum_cost_page_miss = 2`, `vacuum_cost_page_dirty = 20`. Worst-case miss+dirty = 22 -> at default limit `200`, only **9 pages per cycle**!
- Manual `VACUUM`: `vacuum_cost_delay = 0` (unthrottled).
- Autovacuum: `autovacuum_vacuum_cost_delay = 2ms`, `autovacuum_vacuum_cost_limit = -1` (inherits `200`).
- **CRITICAL SHARED-BUDGET & PER-TABLE OPT-OUT TRAPS:**
  - `autovacuum_vacuum_cost_limit` is **divided across ALL active autovacuum workers**. Raising `autovacuum_max_workers` (e.g., `3 -> 8`) WITHOUT proportionally raising `autovacuum_vacuum_cost_limit` (e.g., `200 -> 1600+`) slows every individual worker without raising aggregate cluster vacuum throughput!
  - **Per-Table Pool Opt-Out Trap:** Any table with an explicit per-table `ALTER TABLE t SET (autovacuum_vacuum_cost_delay | autovacuum_vacuum_cost_limit)` is **excluded from the shared multi-worker balancing pool** — uncontrolled overrides on many tables let concurrent workers bypass the global I/O cap and saturate storage. Reserve per-table cost overrides for proven outliers and audit `pg_class.reloptions`.
- Also bound `autovacuum_work_mem` explicitly (don't leave `-1` if `maintenance_work_mem` is raised to gigabytes across many workers, to prevent OOM). Use `default_toast_compression = lz4` (PG 14+) and `SET STORAGE external` for pre-compressed/encrypted blobs.
- **Heavy Temp-Table `pg_catalog` Bloat & Horizon Control:** Rapid `CREATE`/`DROP TEMP TABLE` in OLTP sessions bloats `pg_class`, `pg_attribute`, `pg_type`, and `pg_depend` (which **cannot** take per-table autovacuum reloptions!) to multi-GB, slowing query planning cluster-wide. Replace with CTEs/`UNNEST` or persistent session-keyed tables (or reuse temp tables via `ON COMMIT DELETE ROWS`), isolate `temp_tablespaces` + `temp_file_limit`, and monitor/vacuum `pg_catalog`. Do **NOT** rely on `old_snapshot_threshold` (removed in **PG 17**) — enforce `idle_in_transaction_session_timeout` and **PG 17 `transaction_timeout`**.

---

## 3. 32-Bit XID & MultiXact Freezing (Anti-Wraparound)

- **Wraparound physics & XID burn-rate control:** On-disk `xmin`/`xmax` are 32-bit (~4.3B total; ~2.15B past / ~2.15B future). Sustained single-row auto-commit OLTP writes can burn 2B XIDs in days and outrun autovacuum into uninterruptible anti-wraparound freezes or write shutdown. **Mitigations:** batch commits (1,000 rows/commit cuts XID burn `1,000×`), drop unused ingestion or pre-aggregate/downsample high-volume streams, and inspect XIDs via **`pg_current_xact_id_if_assigned()`** (never call deprecated `txid_current()` or `pg_current_xact_id()` in read-only probes — it allocates and burns an XID!). Modular signed arithmetic causes unfrozen `xmin` crossing `2^31` to wrap into the future so all its rows vanish.
- **Freezing encoding:** Sets `HEAP_XMIN_FROZEN` (`256 + 512 = 768` in `t_infomask`, preserving original `xmin` for forensics) and marks `_vm` `all_frozen = t` so future aggressive vacuums skip frozen pages even if interrupted.
- **4 Freezing Thresholds (plus MultiXact counterparts `vacuum_multixact_freeze_*` / `autovacuum_multixact_freeze_max_age` / `vacuum_multixact_failsafe_age`):**
  1. `vacuum_freeze_min_age` (`50M`): min `age(xmin)` to freeze on visited page (too low wastes I/O freezing hot tuples; too high narrows gap to aggressive mode).
  2. `vacuum_freeze_table_age` (`150M`): `age(pg_class.relfrozenxid)` triggering **aggressive vacuum** (scans all non-`all_frozen` pages; cadence = `table_age - min_age = 100M`).
  3. `autovacuum_freeze_max_age` (`200M`, max `2B`, restart): forces anti-wraparound aggressive autovacuum **even if `autovacuum = off`** and even on `template0`; governs `CLOG` (`pg_xact`) truncation. Failing to keep up forces hard server write shutdown!
  4. `vacuum_failsafe_age` (`1.6B`): emergency wraparound switch — disables ALL cost throttling AND skips index vacuuming to advance `relfrozenxid` immediately.
- **Manual Freezing & `COPY ... WITH FREEZE` Caveats:**
  - `VACUUM (FREEZE, INDEX_CLEANUP FALSE)`: wraparound emergency only (never routine — bloats indexes).
  - `COPY ... WITH FREEZE`: requires `CREATE TABLE` or `TRUNCATE` in the **same transaction**; immediately populates `_vm` `all_visible`/`all_frozen` + `PD_ALL_VISIBLE` on main heap (**NOT on TOAST tables**!). **Isolation hazard:** Breaks `REPEATABLE READ` snapshot isolation for concurrent pre-existing snapshots that have not yet touched the table — restrict strictly to isolated/offline loads!

---

## 4. Bloat Diagnosis, Online Rebuilding & Safe Backfills

- **Why routine `VACUUM` leaves bloat:** Cannot compact middle-of-file empty slots, only contiguous empty tail pages.
- **Measurement:** `pgstattuple('tbl')` (exact full scan), `pgstattuple_approx('tbl')` (skips `all_visible` pages), `pgstatindex('idx')` (`avg_leaf_density`, `leaf_fragmentation`), `pg_visibility_map(rel, blkno)`.
- **Rebuild Options Compared:**

| Tool / Command | Lock Impact | Extra Disk | Preserves VM (`all_visible`)? | When to Use |
|---|---|---|---|---|
| `VACUUM FULL` / `CLUSTER` | **`ACCESS EXCLUSIVE` entire run** (full outage) | **~2×** | **NO! Leaves `_vm` & `PD_ALL_VISIBLE` EMPTY** | Offline maintenance windows only; **MUST run `VACUUM ANALYZE` immediately after**! |
| `pg_repack` | Brief `ACCESS EXCLUSIVE` at start & swap only | **~2×** | Run `VACUUM ANALYZE` after | Live OLTP tables with `>= 2×` disk headroom |
| `pgcompacttable` | Routine `VACUUM` brief tail locks only | **~0** | Yes (uses `VACUUM`) | Live tables under tight disk headroom (slower total work) |
| `REINDEX INDEX CONCURRENTLY` | `ShareUpdateExclusiveLock` (allows DML) | ~2× index | N/A | Bloated B-tree/Hash/GiST indexes online |
| `TRUNCATE` | `ACCESS EXCLUSIVE` (instant) | 0 | N/A | Replacing full-table unbounded `DELETE` |
| Time-partition `DETACH CONCURRENTLY` + `DROP TABLE` | Brief metadata lock (`DETACH CONCURRENTLY`) | 0 | N/A | High-volume TTL/time-series retention (zero vacuum/tombstone/SSD write amp) |

- **Safe Batched Mass-Update Pattern & Unused-Index Retirement:**
  - **Batched backfills:** Never execute `UPDATE huge_table SET col = ...;` in one transaction (doubles table size instantly), and **NEVER** `COMMIT` inside a PL/pgSQL cursor `FOR` loop (`WITH HOLD` tuplestore materialization). Always batch with explicit keyset pagination (`WHERE id > last_id ORDER BY id LIMIT 1000 FOR UPDATE SKIP LOCKED`) interleaved with commits (letting autovacuum reclaim dead tuples in place):
    ```sql
    WITH batch AS (
      SELECT id FROM target_table
      WHERE NOT migrated
      ORDER BY id
      LIMIT 1000
      FOR UPDATE SKIP LOCKED
    )
    UPDATE target_table t
    SET migrated = true
    FROM batch
    WHERE t.id = batch.id;
    ```
  - **Safe Unused-Index Retirement & Duplicate-Index Guard (Ban Direct `pg_index` DML):** Always specify explicit index names (`CREATE INDEX idx_t_col ...`) — repeating unnamed `CREATE INDEX ON t (col)` silently creates duplicate indexes (`t_col_idx1`) that double write/vacuum cost. Before dropping an `idx_scan = 0` index, verify across a **full business cycle on primary AND ALL physical standbys** (standbys maintain independent `pg_stat_user_indexes`!) AND exclude `pg_index.indisunique = true` and `pg_constraint.conindid` (`INSERT` uniqueness checks never increment `idx_scan`!). **NEVER** run `UPDATE pg_index SET indisvalid = false` to "trial drop" an index (unsupported catalog DML breaks `pg_dump` and skips cross-backend relcache invalidation) — validate plan impact on staging (or `hypopg`), then run `DROP INDEX CONCURRENTLY`.

---

## 5. Failure Traces & Monitoring Checklist

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Indexing a hot-updated column (`last_seen_at`, `status`) with `fillfactor = 100` | Every `UPDATE` fails HOT -> inserts into **every** index -> `LP_DEAD` piles up -> irreversible B-tree splits & index bloat. | Exclude hot-mutated columns from indexes (or partial-index rare states); set `fillfactor = 70..85`. |
| Raising `autovacuum_max_workers` without raising `autovacuum_vacuum_cost_limit` | Shared `200` budget splits thinner across workers -> each large-table vacuum runs slower -> bloat & XID age worsen. | Scale `autovacuum_vacuum_cost_limit` proportionally with workers (or set per-table cost overrides). |
| Default 20% `autovacuum_vacuum_scale_factor` on a 50M-row table | Waits for 10M dead tuples -> overflows `autovacuum_work_mem` -> `index_vacuum_count > 1` -> repeated full scans of every index. | Lower per-table `autovacuum_vacuum_scale_factor` (`0.01–0.05`) and size `autovacuum_work_mem` explicitly. |
| Running `VACUUM FULL` online and stopping there | Blocks all reads/writes (`ACCESS EXCLUSIVE`), risks ENOSPC (2× disk), AND leaves `_vm` empty -> `Index Only Scan`s degrade to full random heap fetches. | Use `pg_repack`/`pgcompacttable` online; always follow `VACUUM FULL`/`CLUSTER` with `VACUUM ANALYZE`. |
| Single-transaction mass `UPDATE` migration | Snapshot blocks pruning/vacuum mid-txn -> table doubles instantly (100% bloat) -> routine `VACUUM` never shrinks middle-of-file bloat. | Batch in 500–2,000-row committed chunks using `ORDER BY id LIMIT N FOR UPDATE SKIP LOCKED`. |
| Disabling `track_counts` or `autovacuum` to "save CPU" | Routine vacuum/analyze halts -> stale stats + runaway bloat -> `datfrozenxid` hits `200M` -> simultaneous forced anti-wraparound storms -> wraparound shutdown risk. | Never disable `autovacuum` or `track_counts`; tune throttling & per-table thresholds instead. |
| Direct `UPDATE pg_index SET indisvalid = false` OR dropping `idx_scan = 0` from primary only | Catalog DML breaks `pg_dump`/relcache; primary-only check misses standby analytics indexes and `UNIQUE` indexes (`INSERT` never increments `idx_scan`). | Audit `idx_scan = 0` across primary + all standbys + `NOT indisunique` + `pg_constraint` over a full cycle -> `DROP INDEX CONCURRENTLY`. |
| Heavy `CREATE`/`DROP TEMP TABLE` in OLTP sessions | Bloats `pg_class`/`pg_attribute`/`pg_depend` (no per-table autovacuum reloptions allowed) to multi-GB -> slows planning cluster-wide. | Use CTEs/`UNNEST` or `ON COMMIT DELETE ROWS`, isolate `temp_tablespaces` + `temp_file_limit`, and vacuum/monitor `pg_catalog`. |

**Key Monitoring Queries (Admin/Ops):**
- `pg_stat_progress_vacuum` (`index_vacuum_count > 1` = memory too low; `phase`) & `pg_stat_progress_cluster`.
- `log_autovacuum_min_duration = 0` (or low ms): watch `dead but not removable` + `oldest xmin`, `skipped due to pins`, `WAL FPI`, `index scans`.
- `SELECT datname, age(datfrozenxid), mxid_age(datminmxid) FROM pg_database ORDER BY 2 DESC;` (alert well below `200M`!).
