# Query Indexing, Sargability, Keyset Pagination & DML/ORM Craft

## 1. B-Tree Lookup Anatomy & Three Predicate Classes

### Why "Slow Indexes" Happen (Debunking the Unbalanced-Tree Myth)
A B-tree index combines a **balanced search tree** (logarithmic depth `log_fanout(N)` — typically 3–5 levels even for tens of millions of rows) with a **doubly linked list of leaf pages**. Every lookup performs up to three steps:
1. **Tree traversal:** Strictly bounded by tree depth (always fast; PostgreSQL B-trees stay balanced automatically).
2. **Leaf node chain walk:** **Unbounded** — grows linearly with the scanned key range.
3. **Heap table fetches (`ctid` lookup):** **Unbounded random I/O** — grows with every matched index entry scattered across heap pages.

A slow index lookup is almost never a "broken/unbalanced" tree; it is caused by Step 2 (scanning a wide leaf range) and/or Step 3 (fetching scattered heap rows). Only a full-key `UNIQUE` equality lookup guarantees Step 1 + at most 1 heap fetch.

### Three Predicate Types & PostgreSQL's `EXPLAIN` Blind Spot
1. **Access Predicate:** Sets the start/stop bounds of leaf traversal (narrows scanned leaf pages).
2. **Index Filter Predicate:** Evaluated on index leaf entries *during* traversal **without** narrowing start/stop bounds — silent scalability bomb (small dev tables mask a 20× slowdown at 100× data volume and 30× collapse under concurrent load).
3. **Table (Heap) Filter Predicate:** Evaluated only *after* fetching the full heap tuple.

- **CRITICAL PostgreSQL Plan Rule:** PostgreSQL collapses **both** access predicates and skipped-column index filter predicates together under `Index Cond:`, and prints table/heap filters under `Filter:` (even inside an `Index Scan` node, because PostgreSQL folds heap fetch into `Index Scan`).
- **Mandatory Audit Step:** Never assume `Index Cond:` means optimal access! Cross-check every predicate in `Index Cond:` against the index's exact leading column order (`\d index_name`) AND verify `EXPLAIN (ANALYZE, BUFFERS)` (`shared hit/read` + `actual rows`).

### Composite B-Tree Column Ordering Law
Order multi-column B-tree keys strictly in this sequence:
1. **Leading equality (`=`) columns** — place the most broadly reused prefix columns first so one composite index serves multiple queries (`(a, b, c)` serves `(a)`, `(a, b)`, `(a, b, c)`).
2. **At most ONE range (`<`, `<=`, `>`, `>=`, `BETWEEN`, prefix `LIKE`) OR `ORDER BY`/`GROUP BY` suffix** — a 1D leaf chain has no "2D corner", so a B-tree can use at most **one** inequality/range column as an access predicate.
3. **Trailing intentional filter columns or `INCLUDE (payload_cols)`** — only when measured heap fetches justify extra index width.

- **Falsifying the "Most Selective Column First" Myth:** For `WHERE tenant_id = $1 AND created_at >= $2 AND created_at < $3`, ALWAYS index `(tenant_id, created_at)` even if `created_at` alone is equally or more selective — equality locks the first key so BOTH columns act as access predicates, whereas `(created_at, tenant_id)` turns `tenant_id` into an index filter predicate! "Most selective first" applies **only** when comparing two independent range predicates (`a < $1 AND b < $2`) where at most one can be an access predicate (or use GiST/BRIN/`BitmapAnd`).
- **One Composite > Two Single-Column Indexes:** One `(a, b)` index beats `(a)` + `(b)` merged via `BitmapAnd` (single tree traversal, lower write amplification, zero bitmap memory/CPU overhead).
- **Visualize Index Order:** Sanity-check whether target rows sit contiguously in leaf order with:
  ```sql
  SELECT <idx_col1>, <idx_col2> FROM tbl ORDER BY <idx_col1>, <idx_col2> FETCH FIRST 100 ROWS ONLY;
  ```

---

## 2. Sargability, Functions, `LIKE`, Partial Indexes & Dynamic SQL

### Keep Indexed Columns Naked (The Black-Box Rule)
Wrapping an indexed column in **any** function, cast, or arithmetic turns it into `BLACKBOX(col)` and prevents B-tree access predicates on `index(col)`:
- **Dates & Timestamps:** NEVER write `DATE_TRUNC('day', ts) = $1`, `TO_CHAR(ts, 'YYYY-MM-DD') = $1`, `EXTRACT(YEAR FROM ts) = 2026`, or `ts LIKE ...`. Always write **explicit half-open ranges** on the naked column:
  ```sql
  WHERE created_at >= $day_start
    AND created_at <  $next_day_start
  ```
  Prefer `>=` and `<` over `BETWEEN` on `timestamptz` to avoid microsecond end-of-period truncation bugs (`23:59:59.999999`).
- **Time-Relative Expressions (`age(dob) = 42`):** NEVER mark non-deterministic time/GUC/table-dependent functions `IMMUTABLE` to force an expression index (PostgreSQL trusts `IMMUTABLE` blindly and serves stale keys forever). Invert the algebra onto the stored column (`dob > CURRENT_DATE - INTERVAL '43 years' AND dob <= CURRENT_DATE - INTERVAL '42 years'`).
- **Arithmetic:** Move constants to the parameter side (`amount > $1 + 1000`). If combining multiple columns (`3 * a + 5 = b`), isolate columns on one side (`3 * a - b = -5`) and create an expression index on `(3 * a - b)`.
- **Type Safety (No Numeric Strings):** Store numbers in numeric/integer types and timestamps in `timestamptz`. Comparing `text_col = 42` casts the column (defeating indexes and risking cast errors on dirty rows); pass strongly typed bind parameters matching the column type.
- **Never Split Date + Time Columns:** Use a single `timestamptz`. On legacy split `(date_col, time_col)` tables, use PostgreSQL native **Row Value Comparison** `(date_col, time_col) > ($1, $2)` (or add a redundant leading bound `date_col >= $1::date`).
- **Expression Index Unification:** Prefer indexing raw column data. When an expression index is unavoidable (e.g., case-insensitive search), **standardize on ONE canonical function (`LOWER(col)`) across the entire codebase and ORM** (never mix `UPPER` and `LOWER` creating duplicate indexes!), and run **`ANALYZE`** immediately after `CREATE INDEX` so expression stats exist. *(Note: nondeterministic ICU case-insensitive collations disable `LIKE` and B-tree deduplication.)*

### Parameterized Queries, `LIKE` Patterns & Dynamic SQL
- **Always Use Bind Parameters (SQLi Immunity + Plan Reuse):** Multi-table join optimization scales factorially (`n!`), making prepared plan reuse vital. Recognize the **3 cases** where bound values materially change the optimal plan: (1) heavily skewed columns (`status = 'PENDING'` vs `'DONE'`), (2) partition pruning keys, (3) `LIKE` wildcard position. Never fix these by string-interpolating SQL! Use partial indexes, `SET LOCAL plan_cache_mode = 'force_custom_plan'`, or distinct query shapes.
- **`LIKE` Prefix, Suffix & Infix Rules:**
  - Only characters **before the first wildcard** (`%` or `_`) act as access predicates; trailing chars are index filter predicates. `'%' || $1 || '%'` is NOT recognized by optimizers as leading-wildcard-tagged.
  - **Prefix `LIKE 'WIN%'`:** Requires `text_pattern_ops` / `varchar_pattern_ops` (or `C` collation) on UTF-8 databases, AND breaks once a prepared statement switches to a **generic plan** on run #6 (`plan_cache_mode = force_custom_plan` or explicit range bounds `>= 'WIN' AND < 'WIO'`).
  - **Suffix-only `LIKE '%TERM'`:** Index `(reverse(col) text_pattern_ops)` and query `WHERE reverse(col) LIKE reverse('%TERM')`.
  - **Infix `LIKE '%TERM%'` / `ILIKE`:** Use `pg_trgm` (`USING gin (col gin_trgm_ops)` / `gist_trgm_ops`), or `tsvector @@ tsquery` GIN for linguistic full-text search.
- **Ban Static "Smart Logic" Optional Filters:**
  ```sql
  -- ANTI-PATTERN: forces Seq Scan under prepared/generic plans!
  WHERE (tenant_id = $1 OR $1 IS NULL)
    AND (vehicle_id = $2 OR $2 IS NULL)
  ```
  **Sound Fix:** Generate dynamic SQL emitting **only active predicates** (e.g., Exposed `query.andWhere { ... }`), while still binding every supplied value via bind parameters.

### Partial Indexes (2D Index Shrinkage)
- Use `CREATE INDEX idx_outbox_pending ON outbox (tenant_id, created_at) WHERE status = 'PENDING';` for skewed queues/active-set queries.
- Shrinks the index in **two dimensions**: vertically (only active rows — index size stays constant as history grows!) and horizontally (**omit constant predicate columns like `status` from the index key**).
- **PostgreSQL Matching Trap:** The query `WHERE` clause MUST include the literal constant `status = 'PENDING'` (not `status = $1`!) so the planner can prove partial-index implication.

---

## 3. Covering Scans (`INCLUDE`), Intentional Index Filters & Heap Physics

- **Intentional Index Filter Predicates:** When a query pairs a selective leading access predicate (`tenant_id = $1`) with an unindexable filter (`LOWER(name) LIKE '%ina%'`), extending the **existing** index with `name` (or `INCLUDE (name)`) filters non-matches inside the index before touching the heap, slashing scattered heap fetches.
  - **Rules:** Extend an existing index (never add a standalone index solely for filter predicates); store the **raw original column** (`name`, not `LOWER(name)`) when it cannot serve as an access predicate so it can also satisfy `SELECT name` for `Index Only Scan`.
- **`Index Only Scan` (Covering Index) Discipline:**
  - Payoff scales with **`matched_rows × heap_scatter (poor correlation)`** — massive on wide counts/aggregates over scattered rows; negligible on 1-row PK lookups or naturally clustered append-only time scans.
  - **Do not over-cover speculatively:** Index `WHERE`/`ORDER BY` first; add `INCLUDE (payload_cols)` (PG 11+, leaf-only, keeps branch fan-out high and stays outside `UNIQUE` checks, though note `INCLUDE` disables B-tree deduplication) only where measured `Heap Fetches` warrant write/RAM cost.
  - **Fragility Guard:** Adding one non-indexed column to `SELECT` or `WHERE` silently breaks `Index Only Scan` — adding a *more restrictive* `WHERE` predicate can paradoxically make the query **slower**! Document covering-index contracts in SQL/migration comments and re-verify `EXPLAIN (ANALYZE, BUFFERS)`.
  - **PostgreSQL B-Tree Entry Limits:** Max **32 columns**; max leaf tuple ~**2,704 bytes** (`BTMaxItemSize` ≈ `BLCKSZ/3`) — exceeding this fails only at `INSERT`/`UPDATE` runtime! Never put unbounded `TEXT`/`JSONB` blobs into B-tree key or `INCLUDE` columns.
- **PostgreSQL Heap Tables vs. Clustered Indexes (IOTs):** PostgreSQL stores all tables as **heap tables** (every secondary index stores a stationary 6-byte `ctid` direct pointer -> 1 hop to heap, avoiding the double B-tree lookup & key-bloat penalty of clustered-index engines). Never run blocking `CLUSTER` online; use `Index Only Scan` / `INCLUDE` or `pg_repack`.

---

## 4. Pipelined Sorting, Grouping, Top-N & Keyset Pagination

### Pipelined `ORDER BY` & `GROUP BY`
- Explicit `Sort` blocks execution until 100% of input is buffered; a matching B-tree streams row 1 immediately.
- **Equality-Prefix + Trailing Sort Law:** Index `(a, b)` enables pipelined `ORDER BY b` and pipelined `GroupAggregate` (`GROUP BY b`) for `WHERE a = $1` — **NOT** for `WHERE a >= $1` (multiple `a` values interleave `b` values -> forces explicit `Sort` or `HashAggregate`).
- **Direction & `NULLS` Matching:** PostgreSQL scans `(a ASC, b ASC)` backwards for `ORDER BY a DESC, b DESC` for free. **Mixed directions** (`ORDER BY a ASC, b DESC`) require matching index modifiers `(a ASC, b DESC)` (or exact inverse `(a DESC, b ASC)`), with zero impact on `WHERE` usability. Explicitly align `NULLS FIRST`/`NULLS LAST` on nullable sort columns (PG defaults: `ASC NULLS LAST`, `DESC NULLS FIRST`).
- **Sort Diagnosis Trick:** If `EXPLAIN` shows an unexpected `Sort`, temporarily rewrite `ORDER BY` to the exact full index key list and re-`EXPLAIN`: if `Sort` vanishes, your `ORDER BY` mismatched the index order; if `Sort` remains, the planner chose `Seq Scan + Sort` on total-result cost (often because `LIMIT` is missing).

### Top-N Queries & Keyset (Seek) Pagination
- **Always Push `FETCH FIRST N ROWS ONLY` / `LIMIT N` into SQL:** Never run an unbounded sorted query and close the cursor after N rows client-side — the planner optimizes for full-result cost (`Seq Scan + Sort`) instead of startup cost (pipelined `Index Scan + Limit`). Pipelined Top-N latency stays **flat** $O(\log N_{\text{table}} + k)$ as the table grows.
- **Ban `OFFSET M LIMIT N` for Deep or Live Feeds:** `OFFSET` scans and discards all `M` prior rows on every page ($O(M + N)$ latency cliff) AND suffers **page drift** (duplicate or skipped items under concurrent inserts/deletes). `ROW_NUMBER()` window pagination has the same linear depth cost from row 1.
- **Keyset / Seek Pagination (Gold Standard):**
  1. **Mandatory Deterministic Sort Order:** Always append a unique tie-breaker (e.g., PK `id`) to BOTH `ORDER BY` and the index — non-unique sorts shuffle ties nondeterministically (especially under parallel scans).
  2. **Same Sort Direction — Native PostgreSQL Row Value Access Predicate:**
     ```sql
     CREATE INDEX idx_events_ts_id ON events (created_at DESC, id DESC);
     SELECT id, created_at, payload
       FROM events
      WHERE (created_at, id) < ($1, $2)
      ORDER BY created_at DESC, id DESC
      FETCH FIRST 20 ROWS ONLY;
     ```
  3. **Mixed Sort Direction — Explicitly Factor Out Leading Access Predicate:** PostgreSQL optimizers do **NOT** factor `a <= $1` out of `(a < $1) OR (a = $1 AND b > $2)`! Write the redundant leading access bound explicitly:
     ```sql
     CREATE INDEX idx_events_a_desc_b_asc ON events (a DESC, b ASC);
     SELECT id, a, b
       FROM events
      WHERE a <= $1
        AND (a < $1 OR (a = $1 AND b > $2))
      ORDER BY a DESC, b ASC
      FETCH FIRST 20 ROWS ONLY;
     ```

---

## 5. DML Write Amplification & ORM / Exposed Hygiene

- **`INSERT` Cost & Index Discipline:** Heap append is cheap; B-tree insert pays traversal + leaf insert + cascading splits. **The first index causes the steepest latency cliff** (~100× vs zero-index heap), and every additional index multiplies write cost. Drop redundant prefix indexes (e.g., `(a)` when `(a, b)` exists, unless `(a)` enforces `UNIQUE` or is a much narrower hot index).
- **`DELETE` & `TRUNCATE`:** `DELETE` has a `WHERE` execution plan — index its filter unless purging a large fraction of the table. In PostgreSQL MVCC, `DELETE` marks `xmax` in the heap only and defers index entry removal to `VACUUM` (so `VACUUM` I/O scales with index count). `TRUNCATE` is **transactional** in PostgreSQL, takes `ACCESS EXCLUSIVE`, and skips `ON DELETE` row triggers.
- **`UPDATE` Only Changed Columns (Protect PostgreSQL HOT!):** Full-row ORM `UPDATE`s that rewrite unchanged indexed columns defeat HOT and insert a new tuple into **every** index on the table. In Exposed, update strictly the mutated columns (`Table.update({ ... }) { it[col] = newVal }`).
- **Join & ORM Hygiene (Kotlin / Exposed):**
  - **Ban `N+1` Queries:** Network RTT dominates payload bandwidth — one SQL `JOIN` (or batched `= ANY($1)` / `inList`) beats `N+1` lazy selects every time. Control joins explicitly per query (no global eager fetching).
  - **Index by Join Algorithm:** Nested Loops -> index the **inner (driven) table's join columns**; Hash Join -> indexing join columns does **NOT** help — index **independent single-table `WHERE` predicates** AND shrink the build-side hash table via narrow DTO column projections (no `SELECT *`!).
  - **Audit Generated SQL in Dev/Tests:** Enable SQL logging in test/dev runs to catch silent `N+1`, unwanted SQL `DISTINCT` / `ORDER BY`, `UPPER`/`LOWER` mismatches, and full-column `UPDATE`s.

---

## 6. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Indexing `(range_col, eq_col)` on "most selective first" myth | `eq_col` becomes an index filter predicate hidden inside PG's `Index Cond:`; scans entire range across all tenants; explodes 20× with data & 30× under load. | Order composite B-tree **equality first, then at most one range**: `(eq_col, range_col)`. Cross-check `Index Cond:` against `\d idx` + `BUFFERS`. |
| `WHERE DATE_TRUNC('day', ts) = $1` or `WHERE (a = $1 OR $1 IS NULL)` | Function wraps column into `BLACKBOX(ts)`; optional `OR $1 IS NULL` breaks generic plans -> `Seq Scan` even with indexes present. | Use half-open naked ranges (`ts >= $start AND ts < $end`); emit dynamic SQL (`andWhere`) with bind params for active filters only. |
| Parameterized `LIKE $1` on UTF-8 table or `WHERE status = $1` expecting partial index | Generic plan on run #6 drops prefix bounds on `LIKE $1` (and prefix `LIKE 'prefix%'` ignores standard non-`C` UTF-8 B-trees); bound `$1` cannot prove implication for `WHERE status = 'PENDING'`. | Index prefix-searched text with **`text_pattern_ops`** or **`COLLATE "C"`** + `force_custom_plan` (or `pg_trgm` for infix / `reverse(col)` for suffix); write literal `status = 'PENDING'` for partial index. |
| Store spatial/bucket entity IDs in a mutable JSON array column, or prematurely shard a 2–5 GB index | JSON array forces O(N) duplicate scan + row locks on every add/remove; sharding adds app complexity when the whole working set fits in DB RAM. | Store normalized **`(cell_id, entity_id)` composite-key rows** (zero app locking); scale read-heavy ~2–5 GB working sets via **read replicas** before sharding. |
| `OFFSET 10000 LIMIT 20` or non-unique `ORDER BY created_at DESC` pagination | `OFFSET` scans/discards 10k rows per request and drifts on concurrent writes; tied timestamps shuffle under parallel scans. | Keyset pagination with unique tie-breaker PK: `WHERE (created_at, id) < ($1, $2) ORDER BY created_at DESC, id DESC FETCH FIRST 20 ROWS ONLY`. |
| Mixed-direction keyset `WHERE (a < $1) OR (a = $1 AND b > $2)` | Optimizer does NOT factor out `a <= $1` -> full index/table filter scan instead of B-tree seek. | Explicitly factor the leading access bound: `WHERE a <= $1 AND (a < $1 OR (a = $1 AND b > $2))`. |
| Adding an unindexed column to `SELECT`/`WHERE` on a covered query | Silently drops `Index Only Scan` -> random heap fetches; a *more selective* `WHERE` becomes slower. | Document covering-index contracts in SQL comments; verify `EXPLAIN (ANALYZE, BUFFERS)`; prefer `INCLUDE` on measured hot paths only. |
| ORM full-row `UPDATE`, `SELECT *` on Hash Join, or `N+1` lazy loop | Full-row `UPDATE` touches unchanged indexed cols (breaks HOT -> writes ALL indexes); `SELECT *` spills Hash table to disk; `N+1` multiplies network RTT. | Update only changed columns; project narrow DTO slices; use explicit SQL joins or `= ANY($1)`; audit generated SQL in dev/tests. |
