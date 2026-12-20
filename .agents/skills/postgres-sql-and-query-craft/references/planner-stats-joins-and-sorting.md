# Query Planner, Statistics, Scans, Joins, Sorting & `EXPLAIN`

## 1. Execution Protocol, Plan Caching & Memory Safety

- **Pipeline & Optimizer Transformations:** `Parse` -> `Rewrite` (views, **RLS policies**, rules — avoid user rules, use triggers) -> `Plan` -> `Execute` (Volcano pull pipeline). Key planner rewrites:
  - **Equivalence-Class Inequality Blind Spot:** PostgreSQL propagates equality transitivity (`a.id = b.id AND b.id = 4 => a.id = 4`), **NEVER inequality bounds (`<`, `>`, `<=`, `>=`)**! On `a.id = b.id AND a.id < 100`, `b.id < 100` is NOT inferred -> explicitly repeat range bounds on both joined tables when index or partition pruning is required.
  - **LEFT JOIN Pruning & Outer-Join Reordering:** PostgreSQL eliminates `LEFT JOIN y ON x.id = y.id` entirely ONLY when `y.id` is proven `UNIQUE`/`PK` AND **zero columns of `y` are projected** (another reason to ban `SELECT *`). Chained outer joins (`A LEFT JOIN B LEFT JOIN C LEFT JOIN D`) cannot be reordered; `OFFSET 0` inside a view/subquery acts as an optimization fence blocking flattening.
- **Join Ordering & GEQO:** Dynamic programming flattens up to `join_collapse_limit` (`8`) and `from_collapse_limit` (`8`) (`FULL OUTER JOIN` never collapses). **NEVER** raise `join_collapse_limit` to high values (`>= 15–30`) — factorial (`n!`) plan search freezes even `EXPLAIN`! Exceeding `geqo_threshold` (`12`) switches to genetic GEQO (**non-deterministic, non-optimal plans**). Restructure `>12`-table joins via `WITH ... AS MATERIALIZED` boundaries, or use `SET LOCAL join_collapse_limit = 1` as a surgical last resort to enforce explicit SQL `JOIN` order when intermediate cardinality estimates collapse.
- **Two-Step Escape Hatch (Extreme Skew / FDWs):** Because histograms do not exist for intermediate join results or many **Foreign Data Wrappers (FDWs)**, when a selective step's row count is severely misestimated (e.g., `LIKE 'prefix%'` or remote FDW table), materialize the bounded ID set (or remote slice with constant bounds) in Step 1 and pass `= ANY($1)` to Step 2.
- **Prepared Statements & Generic-Plan Poisoning (`plancache.c`):**
  - Per-backend cache (no global query cache). Bound parameters attach post-parse (structural SQLi immunity) and preserve plan reuse as multi-table join search grows factorially (`n!`).
  - Under `plan_cache_mode = auto`, PostgreSQL builds **5 custom plans** using actual bound parameters, then on **execution #6** switches permanently to a **generic plan** (`$1`) if `generic_cost <= avg_custom_cost`.
  - **Skew / `LIKE` / Partition trap:** If the first 5 runs pass low-selectivity values (big tenant / wide range -> `Seq Scan`), execution #6 locks a generic `Seq Scan` forever; generic plans also **cannot derive B-tree prefix bounds from `LIKE $1`** or prove partial-index constants! Inspect `pg_prepared_statements (generic_plans, custom_plans)` or PG 16+ `EXPLAIN (GENERIC_PLAN)`, and apply `SET LOCAL plan_cache_mode = 'force_custom_plan'` on skewed/range/`LIKE`/partitioned queries.
- **Batch Fetching vs. SQL Cursors:** Extended-protocol batch fetching avoids per-row RTT without biasing the plan; SQL/PLpgSQL cursors minimize `startup + cursor_tuple_fraction (0.1) * (total - startup)`, which can pick terrible full-scan plans if all rows are consumed.
- **`work_mem` OOM Amplification & Dry-Run Probe:**
  - `work_mem` (default `4MB`) is allocated **per blocking node × per parallel worker × per active connection** — there is **NO per-query RAM cap**!
  - `Sort` / `Materialize` / `Bitmap` use `work_mem`; `Hash Join` / `HashAggregate` / `Memoize` use **`work_mem * hash_mem_multiplier`** (`1.0` default). Index builds and FK validations use `maintenance_work_mem`, not `work_mem`.
  - Keep global `work_mem` conservative (`4MB–16MB`); raise only via `SET LOCAL work_mem` for isolated batch/reporting transactions; enforce `temp_file_limit` and `log_temp_files = 0` (or threshold) to catch silent spills. To test whether a query would switch to an in-memory plan without risking execution OOM, run a **plan-only probe**: `SET work_mem = '1TB'; EXPLAIN <query>; RESET work_mem;` (**NEVER `EXPLAIN ANALYZE` with `1TB`**!).
- **JIT Compilation OLTP Trap & Cost-Calibration Guardrails:**
  - LLVM JIT thresholds (`jit_above_cost = 100000`, `jit_inline_above_cost = 500000`, `jit_optimize_above_cost = 500000`) evaluate at **plan time**! On short/partitioned OLTP queries with inflated cost estimates, JIT compilation adds tens to hundreds of ms of CPU/RAM overhead per query -> **set `jit = off` globally for OLTP** and enable `SET LOCAL jit = on` selectively for heavy OLAP scans.
  - Keep `seq_page_cost = 1.0` when lowering `random_page_cost = 1.1` for SSDs (shrinking `seq_page_cost` to `0.05` distorts the I/O-vs-CPU cost ratio); keep `effective_cache_size` accurately sized (~50–75% RAM); tune `recursive_worktable_factor` (default `10`) if recursive CTE estimates diverge; **NEVER leave `enable_seqscan = off` in production** (use strictly for one-off `EXPLAIN` diagnostics!).

---

## 2. Statistics, Selectivity Blind Spots & Extended Stats

- **Basic Stats (`pg_class` / `pg_stats`):**
  - `ANALYZE` samples `300 * default_statistics_target (100) = 30,000` rows/pages regardless of table size.
  - Unanalyzed tables have `reltuples = -1` (planner guesses **10 pages**). Dynamic file-size scaling tracks inserts between `ANALYZE` runs, **but misses `DELETE`s and bloat**.
  - **`relallvisible` is updated by `VACUUM`, NOT `ANALYZE`** -> always run `VACUUM ANALYZE` after bulk loads/deletes!
  - Column stats: `null_frac`, `n_distinct` (`>0` absolute count; `[-1.0, 0)` negative fraction of total rows, e.g., `-0.333` = 3 rows/value, `-1` = unique), MCVs (up to target; values **`> 1 KB` excluded**!), equi-depth histogram (excludes MCVs/NULLs), `avg_width`, `correlation` (`[-1, +1]`).
  - **PII Surface:** `pg_statistic` and `pg_statistic_ext_data` store real MCV/histogram values; restrict unprivileged roles strictly to privilege-checked `pg_stats*` views.
- **Three Fatal Planner Blind Spots & Fixes:**
  1. **Expression Blind Spot (`0.5%` Cliff):** `func(col) = const` ignores column stats and hardcodes **`0.5%` (`0.005`)** selectivity! Fix with an expression index OR **`CREATE STATISTICS name ON (expr) FROM tbl; ANALYZE tbl;`** (PG 14+; query expression must match **verbatim**).
  2. **Column-Independence Assumption:** `sel(x AND y) = sel(x) * sel(y)` catastrophically underestimates correlated filters (`tenant_id` + `region`) and overestimates `GROUP BY col1, col2`! Fix via:
     ```sql
     CREATE STATISTICS s_corr (dependencies, ndistinct, mcv) ON col1, col2 FROM tbl;
     ANALYZE tbl;
     ```
  3. **Missing Foreign Keys on Composite Joins:** Declaring `FOREIGN KEY` constraints unlocks `get_foreign_key_join_selectivity` (`1 / parent.reltuples`), preventing severe composite-join cardinality underestimates.

---

## 3. Table & Index Scan Mechanics + Parallelism

### Access Method Comparison

| Method | Cost & Correlation Physics | Memory / Prefetch | Key Failure Mode |
|---|---|---|---|
| **Seq Scan** | `relpages * seq_page_cost (1.0) + reltuples * (cpu_tuple_cost + ops * cpu_operator_cost)`. Bloat inflates `relpages` linearly! | 256 KB buffer ring (`> shared_buffers/4`); synchronized scans | Table bloat; missing selective index |
| **Index Scan** | Heap I/O interpolates via **`correlation^2`** between sequential (`\|corr\|=1`) and Mackert-Lohman random I/O (`effective_cache_size`, `random_page_cost = 4.0` HDD -> **`~1.1` SSD**). | O(1) RAM; no prefetch; preserves B-tree sort order | Low correlation + high `random_page_cost`; **never assume `correlation = 1` guarantees order without `ORDER BY`** |
| **Index-Only Scan** | Heap I/O × `(1 - relallvisible / relpages)`. Covering columns via key + `INCLUDE (...)`. | O(1) RAM; preserves B-tree order | Stale `_vm` (`Heap Fetches > 0`) collapses IOS into random Regular Index Scan |
| **Bitmap Scan** | `Bitmap Index Scan` -> ascending-page `Bitmap Heap Scan`; combines multiple indexes (`BitmapAnd`/`BitmapOr`). | `work_mem` cap; **ONLY** executor node using `posix_fadvise` (`effective_io_concurrency`). Destroys sort order; high startup. | Exceeding `work_mem` calls `tbm_lossify` -> **lossy** page rechecks (`Rows Removed by Index Recheck`); **never spills to disk** (unbounded RAM if all-lossy overflows!) |

### Parallel Query Rules
- **Worker formula:** `min(max_parallel_workers_per_gather (2), 1 + floor(log_3(size / min_parallel_table_scan_size (8MB))))` (3× size = +1 worker; override per-table via `ALTER TABLE t SET (parallel_workers = N)`, still capped by `max_parallel_workers_per_gather` / `max_parallel_workers` / `max_worker_processes`). `Gather` nodes are never nested.
- **Cost asymmetry:** `Parallel Seq Scan` assigns contiguous page chunks (preserving OS readahead), charges **100% of I/O**, and splits **only CPU** across workers (`parallel_divisor`, e.g., `2.4` for 2 workers + leader). `parallel_tuple_cost = 0.1` prevents parallelizing full unaggregated table dumps (IPC beats single core); `Gather Merge` adds a **`1.05x`** stall penalty.
- **Parallel Index Scans (PG 14 baseline):** B-tree only for `Parallel Index [Only] Scan`; `Bitmap Index Scan` is always sequential feeding `Parallel Bitmap Heap Scan`.
- **Silent Parallelism Killers:**
  - *Non-parallelizable:* DML/row-locks (except `CTAS`/`CREATE|REFRESH MATVIEW` subquery), cursors, **default `PARALLEL UNSAFE` UDFs** (audit & mark pure read UDFs `PARALLEL SAFE`!), nested queries. (`SERIALIZABLE` **IS** parallelizable.)
  - *Parallel-restricted (leader-only):* `MATERIALIZED` CTEs, correlated `SubPlan`s, `InitPlan` parent, temp tables, `PARALLEL RESTRICTED` UDFs. Verify with **PG 16+ `SET debug_parallel_query = on; EXPLAIN ...`** (named `force_parallel_mode` on PG <= 15; diagnostic/testing only — never in prod).

---

## 4. Joins & Sorting Execution Mechanics

### Join Methods Decision Matrix

| Dimension | Nested Loop (+ `Memoize`) | Hash Join | Merge Join |
|---|---|---|---|
| **Sweet spot** | Small outer + indexed inner; `LIMIT`; repeated outer keys w/ `Memoize` | Large unsorted equi-joins | Pre-sorted inputs / chained joins / `ORDER BY` avoidance |
| **Conditions** | **Any** (equi, `<, !=, &&`, spatial) | Equi-join only (hashable opclass) | Equi-join only (B-tree opclass; Full/Right forbid extra `ON` filters) |
| **Join types** | Inner, Left, Semi, Anti (**NO Right/Full**) | All (**PG 14 Parallel: NO Right/Full**; added in PG 16) | All (**Parallel: NO Right/Full**) |
| **Order & Memory** | Preserves outer order; `Memoize` = LRU hash (`work_mem * mult`, **no spill**); `Materialize` spills > `work_mem` | Destroys order; `work_mem * mult`; 2-pass spills `2(N-1)` temp files (`base/pgsql_tmp`); **identical-key inner skew = unbounded RAM OOM!** | Preserves order (Inner/Left/Semi/Anti; **breaks** on Right/Full NULLs); O(1) RAM (+ `Materialize` mark/restore) |

- **Critical Join & Sort Rules:**
  1. **Ban `NOT IN (SELECT nullable_col ...)`:** Three-valued NULL logic returns 0 rows on any NULL AND prevents Anti-Join planning! Always write **`NOT EXISTS`** (or `LEFT JOIN ... WHERE inner.pk IS NULL`).
  2. **Ban `SELECT *` on Joins/Sorts & Index by Join Algorithm:** `Hash` and `Sort` copy all projected target columns into RAM/temp tapes — wide unused columns push 1-pass hashes/sorts into disk spills (narrow DTO projections can cut build-side hash RAM by >95%). **Nested Loops** need indexes on the **inner (driven) join columns**; **Hash Joins** do **NOT** benefit from join-column indexes — index **independent single-table `WHERE` predicates** (symmetric across join order) instead.
  3. **Filter Sentinel/NULL Join Keys:** Extreme duplicate skew on the inner build side of a `Hash Join` defeats batch doubling (identical hashes stay in one batch) and grows RAM past `work_mem` until Linux OOM kills the backend (triggering cluster-wide restart!).
  4. **4 Sort Algorithms (`work_mem` only, no `hash_mem_multiplier`):**
     - **Quicksort** (in-memory).
     - **Top-N Heapsort** (`ORDER BY ... LIMIT k` — O(N log k), tiny RAM; still scans full input if unindexed, unlike pipelined Index Scan + `Limit`).
     - **External Merge Sort** (temp tapes, 32-page read batches, merge order `6..500`).
     - **Incremental Sort** (input presorted on leading prefix `K1..Km` -> sorts per group on `Km+1..Kn`, low startup, supports `WindowAgg`).
  5. **`GroupAggregate` vs. `HashAggregate`:** `GroupAggregate` over a matching B-tree index is **pipelined** (streams groups with zero full-input sort buffer, requiring equality on leading prefix columns). `HashAggregate` buffers distinct group aggregates in RAM (`work_mem * hash_mem_multiplier`), spilling recursively to disk (`Batches: N Disk Usage: YkB`) when exceeded.
  6. **`Merge Join` vs. Composite Index & Snapshot Pagination (`1000×` Skew Cap):** Use a composite index to drive pipelined `Nested Loop` / `Index Only Scan` on selective lookups (`<= 10%`); favor `Merge Join` when joining two *large* inputs already sharing index sort order (avoids hash-table RAM/spill). Enforce **bounded snapshot/keyset pagination** (plus ORM traversal bounds) on list endpoints so one skewed tenant/entity cannot trigger `1000×` query latency spikes.

---

## 5. `EXPLAIN (ANALYZE, BUFFERS)` Safety & Triage Signatures

- **DML Safety & Full Diagnostic Flags:** `EXPLAIN ANALYZE` **executes** the statement — ALWAYS wrap `INSERT`/`UPDATE`/`DELETE` plan analysis in `BEGIN; EXPLAIN (ANALYZE, BUFFERS, SETTINGS, WAL) ...; ROLLBACK;` (`SETTINGS` exposes non-default planner GUCs; `WAL` exposes write amplification). Explain parameterized queries via `PREPARE`/`EXPLAIN (ANALYZE, BUFFERS) EXECUTE`/`DEALLOCATE` (testing `>= 6` runs) or PG 16+ `EXPLAIN (GENERIC_PLAN)`.
- **Predicate Blind Spot:** PostgreSQL reports **both** access predicates and skipped-column index filter predicates together in `Index Cond:`, and prints heap-level filters under `Filter:` (even inside `Index Scan`). Always compare `Index Cond:` against `\d <index>` column order + `BUFFERS`!

| `EXPLAIN (ANALYZE, BUFFERS)` Signal | Root Cause | Concrete Action |
|---|---|---|
| `Index Cond:` includes non-leading / post-range column | Hidden **index filter predicate** scanning wide leaf range | Reorder composite B-tree (equality first, then 1 range); verify `Buffers: shared hit/read` drop |
| `Index Only Scan` + `Heap Fetches: >0` | Stale Visibility Map (`relallvisible << relpages`) | Run `VACUUM`; lower `autovacuum_vacuum[_insert]_scale_factor` |
| `Bitmap Heap Scan` + `Heap Blocks: lossy=Y` + `Rows Removed by Index Recheck` | TID bitmap overflowed `work_mem` (`tbm_lossify`) | Raise `SET LOCAL work_mem`, add composite index, or improve selectivity |
| `Nested Loop` inner `loops=N` | Inner `actual rows`/`time` are **per-loop averages**! | Multiply by `loops`; check missing FK / extended stats causing row underestimate |
| `Memoize` high `Evictions` or `Overflows` | Underestimated distinct outer keys (`estimate_num_groups`) | Fix stats (`ANALYZE`/`CREATE STATISTICS`); emergency `enable_memoize = off` |
| `Hash` `Batches: 32 (originally 8)` + `temp written` | Runtime cardinality underestimate -> dynamic batch doubling spill | Fix inner stats / FKs; remove `SELECT *`; tune `work_mem`/`hash_mem_multiplier` |
| `Sort Method: external merge Disk: XkB` | Sort exceeded `work_mem` | Add matching index (or leading prefix for `Incremental Sort`), trim columns, or tune `SET LOCAL work_mem` |
| `Parallel` missing (`Workers Planned` absent) | `PARALLEL UNSAFE` UDF (default!), `MATERIALIZED` CTE, temp table, DML, or table `< 8MB` | Mark pure UDFs `PARALLEL SAFE`; inline CTE; verify via `SET debug_parallel_query = on` (PG 16+; `force_parallel_mode` PG <= 15) |
| `Buffers: shared read=N` | Missed `shared_buffers` (**cannot distinguish OS RAM vs. physical disk!**) | Enable `track_io_timing = on` (calibrate via `pg_test_timing` first) + check `I/O Timings` |
| Need exact per-transaction scan/DML footprint | Global `pg_stat_user_tables` mixes all sessions | Query **`pg_stat_xact_user_tables`** immediately before `COMMIT` (ideal in CI assertions & txn triage) |
