# SQL Toolbox: Clause Order, Windows, CTEs, Joins & Modern DML

## 1. Clause Evaluation Order, RTT Physics & Identifier Hygiene

### Logical Clause Evaluation Order
`FROM / JOIN` -> `WHERE` -> `GROUP BY` -> `HAVING` -> **Window Functions (`OVER`)** -> `SELECT` -> `DISTINCT` -> `ORDER BY` -> `LIMIT / FETCH`

- **`HAVING` alias rule:** `HAVING` executes before `SELECT` projection — referencing a `SELECT` alias fails (`column "..." does not exist`). Repeat the aggregate expression or wrap in a CTE.
- **Window look-back / denominator rule:** Window functions see *only* rows surviving `WHERE` (and post-`GROUP BY` groups), and cannot be filtered in the same query's `WHERE`. For look-back windows (e.g., week-over-week `lag()`) or percentage-of-unfiltered-total, extend the range / compute the window inside a CTE first, then restrict rows in the outer `WHERE`.
- **SQL-as-code & RTT physics:** App↔DB network RTT (`1–2 ms`) dwarfs a PK lookup (`~0.1 ms`) or small multi-table aggregate (`< 1 ms`). Splitting one business query into `N` round trips imposes an `~N×` latency tax **and** breaks single-snapshot consistency in default `READ COMMITTED` (each statement gets a fresh snapshot, allowing concurrent mutations to tear parent/child totals). Keep entities database-ignorant (anti-Active Record) and push set operations into single SQL queries.
- **Quoted / delimited identifier poisoning:** PostgreSQL folds unquoted identifiers to lowercase, whereas double-quoted `"Invoices"` / `"Invoice ID"` become permanently case-sensitive across every hand-written query, ORM, and migration. Always use unquoted lowercase `snake_case` in schema DDL and reserve quoted identifiers strictly for reporting projection aliases (`SELECT reconc_amt AS "Reconciliation Amount"`).
- **Static SQL & migration verification:** Gate SQL, DDL migrations, and PL/pgSQL functions locally in CI with `SQLFluff` (formatting/syntax), `squawk` (unsafe DDL lock/rewrite detection), and `plpgsql_check` (`plpgsql_check_function_tb()` active mode; passive mode testing-only, never prod). Never paste proprietary schemas or queries into public third-party online checkers or consumer LLM chats, and always verify generated SQL plans with `EXPLAIN (ANALYZE, BUFFERS)`.

---

## 2. Modern Aggregations, Grouping, Sorting & Set Operations

- **`GROUP BY pk` functional dependency requires a `PRIMARY KEY`:** Grouping by a table's PK lets you select other columns from that table without listing them in `GROUP BY`. A bare `UNIQUE` index does **not** satisfy PG's inference — promote it in-place with zero rebuild via `ALTER TABLE t ADD PRIMARY KEY USING INDEX unique_idx;`.
- **Single-scan conditional aggregation:** Use `agg(x) FILTER (WHERE cond)` to compute multiple conditional metrics in one table scan instead of multiple passes or self-joins.
- **Multi-dimension subtotals (`GROUPING SETS`, `ROLLUP`, `CUBE`):**
  - Compute multiple subtotal granularities in one scan/round-trip (`ROLLUP(a, b)` = `(a, b), (a), ()`; `CUBE(a, b)` = all `2^n` subsets).
  - **NEVER detect subtotal rows via `col IS NULL`:** real `NULL` data rows collide with synthetic subtotal `NULL`s. Always use **`GROUPING(col)`** (`1` = synthetic subtotal `NULL`, `0` = real value) in `SELECT` (`CASE GROUPING(col) WHEN 1 THEN '<all>' ELSE col END`) and `ORDER BY GROUPING(col), ...`.
- **Ordered-set aggregates (`WITHIN GROUP`):** For skewed distributions, prefer `percentile_cont(0.5) WITHIN GROUP (ORDER BY x)` (interpolated median), `percentile_disc(0.5)` (discrete), and `mode() WITHIN GROUP (ORDER BY x)` over `avg()`. Despite resembling `OVER (...)`, `WITHIN GROUP` is a **true aggregate** (collapses rows to 1 per group).
- **`ANY_VALUE()` (PG 16+, SQL:2023):** Returns an arbitrary, non-deterministic group representative; use instead of misleading `min()`/`max()` when ordering is not intended and never when deterministic selection is required.
- **`FETCH FIRST n ROWS WITH TIES` (PG 13+):** Standard SQL syntax only (`LIMIT` has no `WITH TIES`), requires `ORDER BY`. Includes every row tied with the `n`-th row (relational quota queries). **API DoS guard:** Output cardinality is **unbounded** if all rows tie on the sort key — never expose unguarded `WITH TIES` on untrusted/low-cardinality API sort keys without a secondary tie-breaker or hard row cap.
- **`Incremental Sort` (PG 13+):** When `ORDER BY k1, k2` receives input already presorted by `k1` (e.g., via an index on `k1`), PG sorts each `k1` group independently (`Presorted Key`, `Full-sort Groups`). Memory is bounded by the *largest single `k1` group* and rows stream early (major win with `LIMIT`; avoids redundant wide composite indexes when `k1` groups are modest; compare plans with `SET enable_incremental_sort = off`).
- **`DISTINCT ON (k)`:** PostgreSQL extension keeping the first row per `k` equivalence group. `k` **must** be the leftmost prefix of `ORDER BY` with a deterministic tie-breaker (`ORDER BY k, ts DESC, id DESC`); omitting `ORDER BY` makes kept rows arbitrary across plans/VACUUM. Wrap in an outer query if final display order differs from `k`.
- **Set operations & differential regression testing:**
  - Always use **`UNION ALL`** instead of `UNION` **only** when branches are provably disjoint (avoids pointless Sort/HashAggregate deduplication); use `UNION` whenever overlap is possible.
  - Verify query rewrites provably with bidirectional set difference: `(query_old EXCEPT query_new) UNION ALL (query_new EXCEPT query_old)` (use `EXCEPT ALL` when bag multiplicity matters) must return 0 rows.

---

## 3. CTEs, Recursive Graphs & Window Functions

### CTE Materialization (PG 12+), Data-Modifying CTEs & Recursive `SEARCH` / `CYCLE` (PG 14+)
- **PG 12+ CTE defaults & name-shadowing guard:** Non-recursive, side-effect-free CTE referenced **once** is **inlined** (enabling outer `WHERE` predicate pushdown); referenced **`>= 2` times** is **materialized once**. Override explicitly:
  - `WITH x AS MATERIALIZED (...)`: force single evaluation for volatile/side-effecting functions or expensive multi-join reuse.
  - `WITH x AS NOT MATERIALIZED (...)` *(exact keyword is `NOT`, never `NON`)*: force inlining so selective outer predicates push down into the CTE.
  - **CTE shadowing trap:** Never name a CTE identically to an existing table, view, or SQL function — inside the query, the CTE silently shadows the real relation and can cause wrong results.
- **Data-Modifying CTEs (`INSERT`/`UPDATE`/`DELETE`/`MERGE` in `WITH`):**
  - **Always-execute invariant:** Unlike `SELECT` CTEs (skipped if unreferenced), data-modifying CTEs **always execute to completion** even if the primary query never references them.
  - **Single-snapshot visibility invariant:** All `WITH` sub-statements and the primary query execute against the **exact same snapshot** in an unspecified order unless coupled via `RETURNING`. A sibling CTE scanning the base table will **never** see writes from a modifying CTE — to chain sequentially, query the modifying CTE's `RETURNING` output directly (`FROM updated_rows`).
- **Nested aggregates (`max(sum(x))`):** Illegal in a single level -> stage across a multi-CTE pipeline.
- **Recursive CTEs (`WITH RECURSIVE`):**
  - Work-table invariant: each round feeds the recursive term **only the delta rows from the immediately preceding round**, terminating on an empty round. For finite graph transitive closure, `UNION` deduplicates and terminates automatically, whereas `UNION ALL` loops infinitely on cycles unless guarded.
  - **`SEARCH {DEPTH | BREADTH} FIRST BY col SET ord` (PG 14+):** Synthesizes traversal order column `ord`; outer query must still `ORDER BY ord`.
  - **`CYCLE col SET is_cycle USING path` (PG 14+):** Stops infinite loops on cyclic/undirected graphs without manual `NOT id = ANY(path)` tracking. **Critical edge case:** Cycle-flagged rows (`is_cycle = true`) **are still emitted once** by the CTE (just not expanded further) — outer query **MUST** filter `WHERE NOT is_cycle`. On dense/user-editable graphs, **always** add a depth cap (`WHERE depth < MAX_DEPTH`) + `statement_timeout` to prevent combinatorial path explosion.

### Window Frame Modes (`ROWS` / `RANGE` / `GROUPS` + `EXCLUDE`, PG 11+)
- **The Implicit `RANGE` Running-Total Trap:** When `ORDER BY` is present without an explicit frame clause, the SQL/PG default is **`RANGE BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW`** — NOT `ROWS`! On duplicate sort keys `(1, 1, 2, 3, 3)`, `RANGE` includes all tied peers at `CURRENT ROW`, producing `(2, 2, 4, 10, 10)` instead of `(1, 2, 4, 7, 10)`.
  - **Fix:** Always specify `ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW` (plus a deterministic tie-breaker) for running totals, and `ROWS BETWEEN k PRECEDING AND CURRENT ROW` for fixed-width moving averages.
- **Frame modes:**
  - `ROWS`: physical row offsets regardless of duplicates/gaps.
  - `RANGE`: logical value distance on the `ORDER BY` expression (peers share one boundary).
  - `GROUPS` (PG 11+): counts distinct peer groups (`1 PRECEDING` = all rows sharing the immediately preceding distinct value).
  - `EXCLUDE {CURRENT ROW | GROUP | TIES | NO OTHERS}` (PG 11+): carves current row / peer group / other ties out of the frame ("everyone but me") without self-joins.
- **Named `WINDOW` clause:** Deduplicate repeated specs via `WINDOW w AS (PARTITION BY ... ORDER BY ... NULLS LAST)` referenced by `OVER w`. Every built-in and `CREATE AGGREGATE` works with `OVER (...)`; inspect frames during debugging via `array_agg(x) OVER (...)`.
- **Three Canonical Analytical Window Patterns:**
  1. **Gaps & Islands / Resetting Counters:** Detect drops/ends with `lead(val) OVER w < val OR lead(val) OVER w IS NULL`, then aggregate islands in an outer query.
  2. **Sessionization (3-CTE Flag -> Label -> Aggregate):** (1) `Flag` boundary events (`CASE WHEN gap > threshold THEN 1 ELSE 0 END` via `lag()`), (2) `Label` with running `sum(flag) OVER (PARTITION BY entity ORDER BY ts ROWS UNBOUNDED PRECEDING)`, (3) `GROUP BY entity, session_id`.
  3. **Cohort Retention:** Anchor debut (`min(period)`), count active per `(debut, period)`, pin baseline with `first_value(cnt) OVER (PARTITION BY debut ORDER BY period)` to compute retention %.

---

## 4. Joins, `LATERAL`, Sampling & Modern DML (`COPY`, `MERGE`, `RETURNING OLD/NEW`)

- **Join Hygiene, Multi-1:N Cartesian Products & Explicit Columns:**
  - **NEVER** write legacy comma joins (`FROM a, b WHERE ...`), `NATURAL JOIN` (silently joins on *every* identically named column like `name` or `updated_at`), or positional `ORDER BY 2` in checked-in SQL. Always use explicit `JOIN ... ON` / `USING (cols)` and named `ORDER BY` columns.
  - **Multi-1:N Cartesian Explosion & `COUNT(DISTINCT)` Anti-Fix:** Joining two unrelated 1:N child tables to one parent (`bugs LEFT JOIN tags ... LEFT JOIN bugs_products ...`) creates a hidden Cartesian product (`4 tags × 2 products = 8` rows), multiplying `COUNT()`/`SUM()`. Masking it with `COUNT(DISTINCT ...)` still burns CPU/RAM generating the explosion and fails completely on `SUM()`. **Fix (Law of Parsimony):** Pre-aggregate each child branch in separate CTEs/subqueries or split into 2 simpler queries. Reserve `CROSS JOIN` strictly for intentional Cartesian grids (e.g., date × entity matrices).
  - **Explicit Column Lists on `SELECT` AND `INSERT`:** Never use `SELECT *` (except inside `EXISTS (SELECT * ...)` where columns are ignored) or column-less `INSERT INTO tbl VALUES (...)` in production app code (`ALTER TABLE ADD/DROP/REORDER` breaks `INSERT` with `SQLSTATE 21S01` or shifts positional reads; duplicate joined column names silently overwrite map/JSON keys; `SELECT *` bloats bandwidth and breaks Index-Only Scans).
  - **Semi-join (`EXISTS`):** Replaces `JOIN + DISTINCT` for existence checks; short-circuits on the first match with zero fan-out.
- **Scalable Random Sampling (Ban `ORDER BY random()` on Growing Tables):**
  - `ORDER BY random() LIMIT k` forces a full table scan + `O(N log N)` sort (passes tiny dev fixtures, collapses in production; tolerable only on guaranteed-tiny tables).
  - **Sound Alternatives:** PostgreSQL `TABLESAMPLE SYSTEM (pct)` (fast block-level; slightly clustered) / `TABLESAMPLE BERNOULLI (pct)` (uniform, full scan) / `tsm_system_rows` (`TABLESAMPLE SYSTEM_ROWS(k)`), indexed random PK lookup (`WHERE id >= rand_in_range ORDER BY id LIMIT 1` — `O(log N)`, note post-gap frequency bias; or `= rand` with bounded retry), or TTL-cached random picks. When looping single-row picks to gather `k` distinct rows, **guard against duplicates AND infinite loops** when table rows `< k`.
- **`LATERAL` Top-N Per Group & Ordering Invariant:**
  - Canonical form: `LEFT JOIN LATERAL (SELECT ... WHERE inner.fk = outer.pk ORDER BY metric DESC, inner.pk LIMIT N) topn ON TRUE`. Enables bounded index lookup per outer row (beats window `row_number()` scanning every child row when outer set is small/selective).
  - **Placement trap:** Always isolate an outer `ORDER BY ... LIMIT k` in a CTE **before** joining a `LATERAL` lookup (`WITH top_k AS (... LIMIT k) SELECT ... FROM top_k LEFT JOIN LATERAL (...) ON TRUE`). Placing `LATERAL` before outer `LIMIT` executes the inner lookup for *every* table row (`N` loops instead of `k` loops!).
- **DML Joins, `COPY` (PG 17–18), `MERGE` (PG 15–17) & `RETURNING OLD/NEW` (PG 18):**
  - Join spellings: `INSERT ... SELECT ... JOIN`, `UPDATE target SET ... FROM src WHERE ...` (ensure `src` matches at most 1 row per target row — multiple matches pick a nondeterministic row silently!), `DELETE FROM target USING src WHERE ...`. Always use `RETURNING` to avoid post-write read round trips.
  - **Bulk `COPY` error handling (PG 17–18):** Keep the strict abort-on-error default in production for deterministic alerting/auditability. Use `COPY ... WITH (FORMAT csv, HEADER, ON_ERROR ignore, LOG_VERBOSITY verbose, REJECT_LIMIT N)` (PG 17 `ON_ERROR`/`LOG_VERBOSITY`; PG 18 `REJECT_LIMIT`) *only* in exploratory/dirty ingestion pipelines where skipped rows are parsed from logs and corrupt files still abort at `N`.
  - **`MERGE` (PG 15–17) vs. `INSERT ... ON CONFLICT`:** PG 17 adds `WHEN NOT MATCHED BY SOURCE THEN DELETE/UPDATE` + `RETURNING merge_action()` (`'INSERT'`/`'UPDATE'`/`'DELETE'`) for full 3-way sync. **Critical concurrency rule:** Unlike `INSERT ... ON CONFLICT`, `MERGE` does **not** perform atomic speculative insertion — under `READ COMMITTED`, two concurrent `MERGE` transactions targeting the same nonexistent key both enter `WHEN NOT MATCHED` and race into `23505 unique_violation`. Use `INSERT ... ON CONFLICT` for concurrent OLTP upserts; reserve `MERGE` for serialized/single-writer batch syncs or add `23505` retry handling.
  - **`RETURNING OLD / NEW` (PG 18):** Captures pre- and post-mutation row images in one atomic statement without triggers (`UPDATE`: `OLD.*` before, `NEW.*` after; `INSERT`: `OLD.*` is `NULL`; `DELETE`: `NEW.*` is `NULL`). Ideal for trigger-free writable-CTE audit trails (`WITH ch AS (UPDATE ... RETURNING OLD.bal, NEW.bal) INSERT INTO audit SELECT ... FROM ch`).
  - **Copy-and-Swap Bulk Pruning Caveat:** Replacing massive `DELETE` (>50–80% of rows) with `CREATE TABLE new (LIKE old INCLUDING ALL)` -> `INSERT` kept rows -> `DROP old` -> `RENAME` avoids dead-tuple/WAL bloat, **but** requires `ACCESS EXCLUSIVE` locks (maintenance window only — never under live 24/7 traffic) and `LIKE ... INCLUDING ALL` does **NOT** copy inbound/outbound FKs, dependent views, or sequence ownership. Prefer declarative partitioning (`DETACH`/`DROP PARTITION`) for rolling retention.

---

## 5. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| `sum(x) OVER (ORDER BY x)` without `ROWS` | Implicit `RANGE` frame includes all tied peers at `CURRENT ROW`, corrupting per-row running totals. | Specify `ROWS BETWEEN UNBOUNDED PRECEDING AND CURRENT ROW` + tie-breaker. |
| `GROUPING SETS` subtotal check via `col IS NULL` | Real `NULL` data rows misclassified as synthetic subtotals. | Use `GROUPING(col) = 1` in `SELECT` and `ORDER BY`. |
| `WITH RECURSIVE ... CYCLE` without `WHERE NOT is_cycle` / depth cap | Cycle-flagged rows still appear in output; dense graphs explode combinatorially. | Filter `WHERE NOT is_cycle` + enforce `depth < MAX_DEPTH` + `statement_timeout`. |
| `LATERAL` subquery before outer `ORDER BY ... LIMIT k` | Inner subquery executes `N` times across full outer table before `LIMIT k` discards rows. | Isolate outer `ORDER BY ... LIMIT k` in a CTE first, then `LEFT JOIN LATERAL`. |
| Concurrent `MERGE` on missing key under `READ COMMITTED` | Both sessions miss target and take `WHEN NOT MATCHED` -> `23505 unique_violation`. | Use atomic `INSERT ... ON CONFLICT DO UPDATE` for concurrent OLTP upserts. |
| `UPDATE target SET ... FROM src` with >1 matching `src` row | PostgreSQL silently updates target from an arbitrary matching `src` row with zero error. | Pre-aggregate or deduplicate `src` to a guaranteed 1:1 key before `UPDATE ... FROM`. |
| Unguarded `FETCH FIRST n ROWS WITH TIES` on public API | Low-cardinality/tied sort key returns unbounded rows (memory/response amplification). | Add unique tie-breaker or hard cap; reserve `WITH TIES` for bounded/trusted rankings. |
| Reading base table in CTE 2 expecting CTE 1's `UPDATE` writes | All `WITH` sub-statements share one snapshot -> CTE 2 reads stale pre-update rows. | Return changed columns via `RETURNING` in CTE 1 and query `FROM cte1` in CTE 2. |
