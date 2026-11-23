# Long Queries, Views, Materialized Views, Partitioning & Parallelism

## 1. Short vs. Long Query Classification & Optimization Workflow

Classify every query strictly by **large-table selectivity** (fraction of rows from large tables required to compute the output) — **NEVER** by SQL text length or final output row count (a 1-row `AVG()` scanning a full table is a **Long** query; a 10-join query touching 20 rows via selective indexes is a **Short** query).

### End-to-End Query Optimization Algorithm
1. **Clarify business intent & SMART target first:** Confirm whether callers need full history or a recent window (questioning unused/unbounded reports often eliminates the heaviest DB load outright). Define Specific, Measurable, Achievable (e.g., logarithmic growth vs. volume), Result-based (zero lock waits), Time-bound targets, and monitor latency **trends** ahead of working-set eviction or skew cliffs.
2. **Short Query (`< ~10%` of large tables; every intermediate result MUST also stay small):**
   - Inspect actual distinct counts & value skew (`pg_stats`) to find the **most restrictive predicate** (skew flips which predicate is most selective across parameter values).
   - Verify index support (B-tree / composite / partial / `INCLUDE`). **Foreign-key selectivity nuance:** PostgreSQL NEVER auto-indexes FK child columns — index child FKs used in selective joins or on tables whose parent rows are updated/deleted, but **skip indexing ultra-low-cardinality static lookup FKs** (e.g., 12-row reference tables).
   - **Cross-table predicates -> Inject redundant single-table bound:** When the selective condition compares columns across two tables (`a.updated_at > b.scheduled_at + INTERVAL '30 minutes'`), no single-table index can filter pre-join -> forces full Seq Scans + Hash Joins. Gather the domain time/scope window and inject a redundant indexed single-table predicate (`a.updated_at >= $start AND a.updated_at < $end`) to slash the driving set pre-join.
   - **Rewrite `COALESCE(col1, col2)` filters:** `WHERE COALESCE(actual_ts, sched_ts) >= $s AND COALESCE(actual_ts, sched_ts) < $e` defeats indexes on both columns -> rewrite as `(actual_ts >= $s AND actual_ts < $e) OR (actual_ts IS NULL AND sched_ts >= $s AND sched_ts < $e)` to unlock `BitmapOr`.
   - **Unordered vs. Ordered `LIMIT`:** On wide ranges with unordered `LIMIT N`, a `Seq Scan` legitimately beats an `Index Scan` by finding the first `N` rows sooner; adding `ORDER BY` requires a matching index to stay pipelined.
   - **Build complex queries incrementally:** Start from the single most restrictive anchor query, add **one join at a time**, and check `EXPLAIN (ANALYZE, BUFFERS)` at each step (intermediate cardinality errors compound with join depth).
   - **Unused & duplicate index audit:** Always name indexes explicitly (`CREATE INDEX idx_t_col ...`) — running unnamed `CREATE INDEX ON t (col)` repeatedly silently creates duplicate indexes (`t_col_idx1`) that double write/vacuum overhead with zero read gain. Check `pg_stat_user_indexes` (`idx_scan`, PG 16 `last_seq_scan`/`last_idx_scan`) across **primary AND all physical standbys** over a full business cycle — **never drop `PRIMARY KEY` or `UNIQUE` (`indisunique`) indexes** (`INSERT` uniqueness checks never increment `idx_scan`!).
3. **Long Query (high selectivity on >= 1 large table):**
   - **Incremental Refresh Check FIRST:** Before tuning a full-history report, ETL, or materialized view, check if it can pull only changed rows since the last watermark (`WHERE updated_at >= $last_run`), converting a Long Query into a Short Query.
   - Otherwise, apply **Non-Incremental Long-Query Craft** below (expect `Seq Scan` + `Hash`/`Merge Join`; do not blindly add indexes that worsen I/O).

---

## 2. Long-Query Set Craft (Joins, Grouping, Pivots & Set Ops)

- **Semi-Joins & Anti-Joins Earliest:**
  - A **semi-join** (`EXISTS` / `IN`) never increases cardinality — execute the most restrictive semi-joins first.
  - For **anti-joins**, always use `NOT EXISTS` or `LEFT OUTER JOIN ... WHERE right_tbl.pk IS NULL` (PostgreSQL reliably rewrites both to `Anti Join`). Never use `NOT IN (SELECT nullable_col ...)` (returns 0 rows on any `NULL` and blocks `Anti Join`).
- **`join_collapse_limit` Guardrail:**
  - Default `8` caps explicit `JOIN` flattening for dynamic programming (`from_collapse_limit = 8` for subqueries; `geqo_threshold = 12` switches to non-deterministic GEQO).
  - **NEVER** raise `join_collapse_limit` to high values (`>= 15–30`): factorial ($n!$) plan search freezes even `EXPLAIN`!
  - Only as a surgical last resort when intermediate-result statistics fail, set `SET LOCAL join_collapse_limit = 1;` to execute joins in exact SQL `FROM`/`JOIN` order (or partition >12-table queries with `WITH ... AS MATERIALIZED`).
- **Filter First, Group Last:**
  - PostgreSQL pushes simple constant filters on `GROUP BY` keys into subqueries/views, **but CANNOT push subquery (`WHERE id IN (SELECT ...)`) or `JOIN` filters past `GROUP BY`** -> aggregates the entire table first! Always move filters into the inner `WHERE` before `GROUP BY`.
- **Group First, Join Last (Pre-Aggregation):**
  - When joining a huge child fact table to parent/dimension tables solely to aggregate by parent attributes (e.g., `events -> legs -> flights -> airports GROUP BY city, month`), **pre-group the child table by its FK (`flight_id`) inside a subquery FIRST**, collapsing millions of rows to thousands before joining dimensions.
- **Single-Pass Multi-Attribute Pivot (Avoid Multiple Scans):**
  - **NEVER** self-join an EAV or wide fact table $k$ times to extract $k$ attributes (scans the large table $k$ times).
  - Scan **ONCE**, pivot with SQL-standard `MAX(val) FILTER (WHERE attr = 'k')`, **`GROUP BY` the entity's unique PK** (never non-unique names — causes wrong merges and skew!), and **pre-collapse inside a subquery BEFORE joining other tables**:
    ```sql
    SELECT p.id, p.full_name, info.doc_num, info.doc_country
      FROM passengers p
      JOIN (
        SELECT passenger_id,
               MAX(val) FILTER (WHERE field_name = 'doc_num')     AS doc_num,
               MAX(val) FILTER (WHERE field_name = 'doc_country') AS doc_country
          FROM custom_fields
         WHERE passenger_id < $1
         GROUP BY passenger_id
      ) info ON info.passenger_id = p.id
     WHERE p.id < $1;
    ```
- **Set Operations (`EXCEPT`, `INTERSECT`, `UNION ALL`):**
  - Test `EXCEPT` / `INTERSECT` as readable alternatives to anti-/semi-joins on large scans (can unlock faster hash/merge set plans).
  - Rewrite tangled disjoint `OR` predicates into `UNION ALL` branches when optimizer rewrites stall or readability suffers (`UNION ALL` skips redundant deduplication sort).

---

## 3. Temp Tables, CTEs, Views, Materialized Views, Partitioning & Parallelism

### Temporary Tables vs. CTEs
- **Ban Chained `CREATE TEMP TABLE` Pipelines:** Breaking a query into `CREATE TEMP TABLE t1 AS ...; CREATE TEMP TABLE t2 AS ...` destroys source indexes, provides zero `ANALYZE` statistics, writes disk I/O + competes for temp tablespace (`temp_file_limit` cancellations), and **permanently blocks join reordering and predicate pushdown**.
- **PostgreSQL 12+ CTE Semantics:**
  - Non-recursive `SELECT` CTEs referenced **once** are **inlined** by default (no optimization fence); CTEs referenced `>= 2` times, recursive CTEs, and data-modifying (`INSERT`/`UPDATE`/`DELETE`) CTEs materialize.
  - Override explicitly: `WITH x AS MATERIALIZED (...)` to fence off join-count explosion (`> join_collapse_limit`) or prevent re-evaluating an expensive calculation; `WITH x AS NOT MATERIALIZED (...)` to force predicate pushdown into a multi-referenced CTE.

### Views & Materialized Views
- **Views Provide Zero Performance Benefit:** PostgreSQL expands views during query rewrite. Use views strictly for **access/security layers** or **canonical reporting contracts** — NEVER treat complex views "like tables":
  1. **Aggregated-view join barrier:** Joining a view containing `GROUP BY` prevents join-filter pushdown (computes full aggregation first).
  2. **Hidden transformation trap:** Filtering on a computed view column (`COALESCE(a, b)::date AS dep_date`) hides a non-sargable expression and silently forces a `Seq Scan`.
  3. **Unpruned `INNER JOIN` tax:** Selecting 1 column from a multi-table `INNER JOIN` view still executes every inner join (PG cannot prune `INNER JOIN`s).
  4. **DDL Dependency Cascade:** Views/matviews bind hard catalog dependencies (`ALTER TABLE ADD COLUMN` is safe, but `DROP COLUMN` or type changes on referenced columns fail unless `CASCADE` drops the entire dependent DAG, causing matview rebuild downtime).
- **Materialized Views Decision Matrix:**
  - Justify on 4 axes: (1) base-table write rate, (2) staleness tolerance, (3) reads per refresh, (4) number of consuming queries.
  - **No Native Incremental Refresh:** Every `REFRESH` recomputes the entire defining query. For **unbounded-growth** datasets, replace the matview with an **incremental summary table** maintained via `update_ts` delta upserts.
  - **Online Refresh Lock Rule & Zero-Lock Physical Locality:** Plain `REFRESH MATERIALIZED VIEW` acquires `ACCESS EXCLUSIVE` (blocks all readers!). Always use **`REFRESH MATERIALIZED VIEW CONCURRENTLY`** (parallelized in PG 14+) for live views — requires at least one **non-partial `UNIQUE` index with no expressions**. For read-mostly reference sets needing physical locality (e.g., spatial Hilbert `ORDER BY geom` or tenant clustering), **ban live `CLUSTER`** (`ACCESS EXCLUSIVE` lock + order decays on DML) and build `CREATE MATERIALIZED VIEW ... ORDER BY <key>` + unique index + `REFRESH MATERIALIZED VIEW CONCURRENTLY`.
  - **Subtype-Filtered Views (`security_barrier`):** Views filtering heterogeneous rows before casting (`WHERE kind = 'POINT'` -> `::geometry(POINT, 4326)`) MUST declare **`WITH (security_barrier = true)`** so planner predicate pushdown cannot evaluate unsafe casts on unfiltered rows before the view predicate!
  - **Optimize the Defining Query & Stagger Schedules:** Never excuse slow matview queries because they run offline; stagger cron schedules to avoid Monday-morning thundering-herd I/O storms.

### Partitioning, Table Inheritance Ban & Parallelism Realities
- **Ban Table Inheritance (`CREATE TABLE ... INHERITS`):**
  - Fundamentally **incompatible with declarative partitioning** (`ERROR: cannot attach inheritance parent as partition`), and PK, `UNIQUE`, and `FOREIGN KEY` constraints do **not** enforce uniqueness or referential integrity across parent + child tables.
  - Always model subtype relationships via normalized tables + `FOREIGN KEY`s, and use declarative partitioning for horizontal scaling. When migrating off legacy inheritance, copy data + add FKs + validate online via `ALTER TABLE ... VALIDATE CONSTRAINT` (`ShareUpdateExclusiveLock`) — **NEVER** run direct `UPDATE pg_constraint SET convalidated = true`!
- **Declarative Partitioning (`PARTITION BY RANGE / LIST / HASH`) & Capacity Physics:**
  - **Hard Physical Limits & Dimensioning:** Max single-table size is **32 TB** at default 8 KB `block_size` (`2^32` ≈ 4.29B blocks), stored as **1 GB relation segment files** (32,000 files at 32 TB -> per-segment scan/FD overhead). Dimension up front via `rows/year = devices × events/device/day × 365 × projected_growth × retention_years` so active partitions stay comfortably in RAM/cache and autovacuum parallelizes per partition.
  - **Real Wins:** (1) Instant `DETACH PARTITION ... CONCURRENTLY` + `DROP TABLE` retention (milliseconds vs. multi-minute bulk `DELETE` + massive dead-tuple vacuum storms), (2) **partition pruning** slashing full-scan I/O by an order of magnitude on long queries filtering on the partition key, (3) keeping hot-partition indexes resident in RAM, (4) tiered tablespaces / per-partition indexing and foreign-table partitions.
  - **Multi-Key `PARTITION BY RANGE (x, y)` Trap vs. Sub-Partitioning:**
    - `PARTITION BY RANGE (ts, branch_id)` is **NOT multi-level partitioning** — it defines **lexicographical tuple bounds**! `FROM ('2024-01-01', 1) TO ('2024-02-01', 10)` includes `ts = '2024-01-01'` with `branch_id >= 1`, **every intermediate `ts` with ANY non-null `branch_id`**, and `ts = '2024-02-01'` with `branch_id < 10` -> adding a sibling partition for `branch_id` `11..20` in the same month fails with `ERROR: partition ... would overlap partition ...`!
    - For independent orthogonal buckets (e.g., month × branch/tenant), use **multi-level sub-partitioning** (`CREATE TABLE p_2024_01 PARTITION OF parent FOR VALUES FROM (...) TO (...) PARTITION BY RANGE/LIST/HASH (branch_id)`), keeping total leaf partition count bounded. **Exclusive upper-bound off-by-one guard:** PostgreSQL `RANGE` bounds are `[lower, upper)` — contiguous integer partitions must be `FROM (1) TO (11)` and `FROM (11) TO (21)` (writing `FROM (1) TO (10)` + `FROM (11) TO (20)` orphans `10`, failing inserts with `no partition of relation found for row`).
  - **Choose the partition key** from predicates used by the most frequent/critical queries (usually immutable creation time for telemetry/events — mutating a partition key forces cross-partition delete+insert). Keep active partitions `< shared_buffers` and partition count moderate (benchmark past ~100 partitions; pair BRIN + range partitioning; evaluate `enable_partitionwise_join` / `enable_partitionwise_aggregate` when partition bounds align 1:1).
  - **Ban `DEFAULT` Partitions on High-Availability Time-Series Tables:** Every new `CREATE/ATTACH PARTITION` scans the entire `DEFAULT` partition under `ACCESS EXCLUSIVE`, AND existence of a `DEFAULT` partition **forbids `DETACH PARTITION ... CONCURRENTLY`**! Pre-create future partitions via `pg_partman`/cron + alerting.
  - **Sampling (`TABLESAMPLE`):** `TABLESAMPLE BERNOULLI(pct)` performs a uniform full-scan row sample (EPS); `TABLESAMPLE SYSTEM(pct)` / `tsm_system_rows` / `tsm_system_time` reads random 8 KB pages (fast, **strongly biased by physical heap clustering** — NEVER hide `TABLESAMPLE` behind a view used for exact `SUM`/`COUNT` queries!).
  - **Short OLTP Caution:** Partitioning rarely accelerates point OLTP lookups — trimming 1 B-tree level barely offsets partition-routing and planning overhead (which degrades with hundreds/thousands of partitions) unless nearly all traffic hits one hot partition.
- **Parallelism Ceiling (Amdahl's Law):**
  - Parallel workers speed up massive `Seq Scan`s and `Hash Join`s on long queries, yield negligible or **negative** returns on short queries (imprecise estimates can swap an `Index Scan` for a slower `Parallel Seq Scan`), and scale **at most linearly** — parallelism can **NEVER** rescue quadratic Nested Loops or bad plans.

---

## 4. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Cross-table rare-event filter (`a.ts > b.ts + '30m'`) with no single-table bound | No single-table index can filter pre-join -> Seq Scans + Hash Joins across entire history (`2m 44s`). | Inject a business-backed indexed single-table window bound (`a.ts >= $s AND a.ts < $e`) -> `<200ms`. |
| `WHERE COALESCE(a_ts, b_ts) >= $s` | `COALESCE` hides both columns -> ignores indexes on `a_ts` and `b_ts` -> `Seq Scan`. | Rewrite as `(a_ts >= $s AND a_ts < $e) OR (a_ts IS NULL AND b_ts >= $s AND b_ts < $e)` -> `BitmapOr`. |
| `WHERE id IN (SELECT ...)` outside a `GROUP BY` subquery/view | Planner cannot push subquery/join filters past `GROUP BY` -> aggregates entire table first (`10m` vs `1m`). | Push filter into inner `WHERE` before `GROUP BY`, or query base tables directly. |
| Joining huge child table to dimensions before `GROUP BY`, or $k$ EAV self-joins | Joins millions of unaggregated rows (`7m`), or scans large EAV table $k$ times (`5m+`). | Pre-aggregate child table by FK in subquery first (`2.5m`); pivot EAV in 1 scan via `MAX() FILTER (WHERE ...)` grouped by unique PK. |
| Chained `CREATE TEMP TABLE` steps or raising `join_collapse_limit = 30` | Temp tables strip indexes/stats, fill temp space, block pushdown (`15m` vs `1m`); high `join_collapse_limit` triggers $n!$ planning freeze. | Write declarative SQL / PG 12+ CTEs (`AS MATERIALIZED` only when measured); keep `join_collapse_limit` near `8` (or `SET LOCAL ... = 1`). |
| Unbounded-growth matview or plain `REFRESH MATERIALIZED VIEW` online | Refresh time grows forever; plain refresh takes `ACCESS EXCLUSIVE` blocking all reads. | Use `REFRESH MATERIALIZED VIEW CONCURRENTLY` (unique non-partial index) for bounded windows; use incremental `update_ts` delta tables for growing sets. |
| Using `INHERITS` or multi-key `PARTITION BY RANGE (ts, tenant_id)` for 2D buckets | `INHERITS` blocks `ATTACH PARTITION` and skips cross-table PK/FK/UNIQUE; multi-key `RANGE` uses lexicographical tuple bounds -> sibling partitions fail with `would overlap partition`. | Use normalized tables + FKs (never `INHERITS`); use multi-level sub-partitioning (`RANGE (ts)` -> `RANGE/LIST/HASH (tenant_id)`) for orthogonal dimensions. |
