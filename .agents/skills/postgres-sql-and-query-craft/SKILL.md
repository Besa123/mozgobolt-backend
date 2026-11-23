---
name: postgres-sql-and-query-craft
description: >-
  Design, write, and optimize PostgreSQL schemas, data types, SQL queries, indexes, full-text
  search, pagination, views/matviews, partitioning, PL/pgSQL, and extensions on Kotlin/JVM, Ktor,
  and Exposed. Use for EXPLAIN (ANALYZE, BUFFERS), 3VL/windows/CTEs/LATERAL, keyset pagination,
  sargability, CREATE STATISTICS, tsvector/websearch_to_tsquery, C.UTF-8/uuidv7/jsonb,
  B-tree/GiST/GIN/BRIN/pg_trgm/hll/pgvector, or EXECUTE USING. Not for MVCC/VACUUM/locks/WAL/ops
  (postgres-internals-and-ops), HTTP/JWT/KMS (backend-security), or geo fan-out.
---

# PostgreSQL SQL Craft, Indexing, Query Tuning & Extensions

Principal-level PostgreSQL relational SQL, 3VL, indexing, `EXPLAIN (ANALYZE, BUFFERS)`, views/partitioning, PL/pgSQL, data types, and extensions for Kotlin/JVM, Ktor, and Exposed.

## Activate When
- **Relational theory, 3VL & SQL:** Irreducible keys, 3VL/`IS DISTINCT FROM`/`NOT EXISTS`, empty-set & non-short-circuit `AND`/`OR` traps, `WITH CASCADED CHECK OPTION`, windows (`ROWS`/`GROUPS`/`EXCLUDE`), CTEs/`CYCLE`, `LATERAL`, `DISTINCT ON`, multi-1:N splits, `TABLESAMPLE`, `COPY`/`MERGE`/`RETURNING OLD/NEW`, `N+1`, keyset.
- **Planner, indexes & partitioning:** MENTOR/`EXPLAIN (ANALYZE, BUFFERS)`, `Index Cond:`, equality-first B-trees, sargability/`INCLUDE`/partial, generic plans, `CREATE STATISTICS`, short/long queries, views/matviews/partitioning, index AMs.
- **Modeling, PL/pgSQL, types & extensions:** 1NF–6NF/4NF, trees/Closure/`ltree`, PK/FK checklist, STI/CTI vs EAV/Polymorphic, `bytea` vs S3, PL/pgSQL/`pg_input_is_valid`, `EXECUTE USING`/`= ANY($1)`/allowlists, `SECURITY DEFINER`, `C.UTF-8`/`uuidv7()`/`timestamptz`/`numeric`/`jsonb`/`NULLS NOT DISTINCT`/`VIRTUAL`, FTS, `pg_trgm`/`hll`/`pgvector`/`bloom`.

Sibling boundaries: `postgres-internals-and-ops` (MVCC/SSI, HOT/VACUUM, locks/zero-downtime DDL, WAL/buffers/`fsync`/PgBouncer, RLS/ledgers, ops checklist), `backend-security` (HTTP/JWT/OAuth2/KMS/SSRF), `privacy-and-human-factors` (PbD/accounts), `exposed` (ORM).

## Tie-Breaker Order
1. **Semantic Correctness (3VL, Types & Isolation) > Clever Rewrites.** Prove rewrites via bidirectional `EXCEPT`; enforce null-safe diffs, exact money/timestamps, and bound Extended Query params.
2. **Engine-Aligned Access Paths > Hints or Hardware.** Fix sargability, index order, `SELECT *`, `N+1`, `OFFSET`, temp-table chains, per-row UDFs, and missing `CREATE STATISTICS` before scaling compute.
3. **Single-Snapshot Set-Based SQL > App Loops.** Collapse per-row loops into 1–2 set-based queries (`JOIN`/`LATERAL`/`FILTER`) to eliminate `N×` RTT and `RC` snapshot tearing.
4. **Measured `EXPLAIN (ANALYZE, BUFFERS)` > Theory.** Verify `Index Cond:` vs `\d <idx>`, low `Heap Fetches`, zero `lossy`/spills, and `>= 6` prepared runs before merging.

## Pre-Work Algorithm
### Mode A: Design / Implement
1. **Classify workload:** **Short** (OLTP, `<= 10%`) vs. **Long** (OLAP — check `update_ts` delta first); verify target PG (`14`–`18`) and extension whitelist.
2. **Open ONLY matching reference(s)** from Routing Table.
3. **Apply & verify:** Build joins incrementally; enforce Gates & Hard NEVERs; run `EXPLAIN (ANALYZE, BUFFERS)` over `>= 6` prepared runs (DML in `BEGIN; ... ROLLBACK;`), check `Index Cond:` vs `\d <idx>`, and prove rewrites via bidirectional `EXCEPT`.

### Mode B: Audit / Review
1. **Audit repo:** Exposed queries/DAOs, raw SQL, Flyway indexes/types/views/matviews/partitions, PL/pgSQL, pagination, and extensions against Gates.
2. **Report & fix:** Return `(Violated Invariant, Failure Trace, Sound Fix + EXPLAIN/Verification Query)` and apply repo-safe fixes directly (handoff server/extension/PG 18 reindex items via `postgres-internals-and-ops` **(B)** checklist).

## Binary Gates (Must Pass)
- [ ] **Relational Closure & 3VL:** Irreducible keys + default `NOT NULL` (`CHECK` + `NOT NULL`; `MATCH FULL` on nullable composite FKs); dot-qualified aliases (`a.col`) & explicit `AS`/col lists on `SELECT`/`INSERT`/set-ops (PG lacks `CORRESPONDING`); `UNION` vs provably-disjoint `UNION ALL`; `IS [NOT] DISTINCT FROM` on nullable diffs/`bool_and`; `LEFT JOIN` right filters in `ON` + `count(right.*)`; `CASE`/`NULLIF` guards for non-short-circuit `AND`/`OR` & division; verify empty-set `GROUP BY ()`/`SUM`/scalar-subquery/`FORALL` vacuity (`COALESCE(..., 0)`, `EXISTS` > `COUNT(*) > 0`); `WITH CASCADED CHECK OPTION` on writable filtered views.
- [ ] **SQL Craft, Windows, CTEs & Sampling:** Naked `WHERE` cols (half-open dates, RHS math, `COALESCE` OR-rewrite, matched types); bound dynamic SQL (`= ANY($1::bigint[])`, static allowlist map, `LikePattern.ofLiteral()`); 1–2 set-based queries/endpoint; split/pre-agg multi-1:N joins; `NOT NULL` keyset > `OFFSET` (expand mixed `DESC`/`ASC`); guard `WITH TIES`; `TABLESAMPLE`/indexed PK > `ORDER BY random()`; unquoted `snake_case`; `ROWS` running totals; `GROUPING(col)` subtotals; non-shadowing CTEs & `RETURNING`-chained modifying CTEs; `WHERE NOT is_cycle` + depth cap; deterministic `ORDER BY` on `DISTINCT ON`/`ROW_NUMBER`; `LATERAL` post-`LIMIT`; local `SQLFluff`/`squawk`/`plpgsql_check`.
- [ ] **Modeling, Partitioning & Views:** Normalized `>= 4NF/BCNF` (intersection/dependent tables, lookup + `is_active`, STI/CTI `(id, subtype)` FK/reverse-FK, `bytea` `< 1 MB` vs S3 outbox-GC/pre-signed); composite PK on intersection tables; 11-item FK checklist + child FK indexes; fit-for-purpose trees (Adjacency+`CYCLE`/Closure/`ltree`); incremental `update_ts` deltas, pre-`GROUP BY` filters, child pre-agg, 1-scan EAV pivots; matviews (snapshots) > plain `VIEW`; contiguous `[lower, upper)` sub-partitioning (partition key in PK, no `DEFAULT` on `DETACH CONCURRENTLY`); explicit `CREATE INDEX` names.
- [ ] **PL/pgSQL & Dynamic SQL:** Business logic on stateless app servers; `pg_input_is_valid` > per-row `EXCEPTION`; `INSTEAD OF` triggers > `RULE`s; `postgres_fdw` `fetch_size`/`batch_size`; `STABLE PARALLEL SAFE` read UDFs; `EXECUTE ... USING`; atomic `SECURITY DEFINER` (`search_path` + `pg_temp` last, `REVOKE PUBLIC`); log rendered SQL (never in client errors).
- [ ] **Planner & Indexes:** MENTOR (`EXPLAIN (ANALYZE, BUFFERS, SETTINGS, WAL)` vs `\d <idx>`, `REINDEX INDEX CONCURRENTLY`, no `N!` shotgun indexes); `NOT EXISTS` > `NOT IN`/subquery `ALL`/`ANY`; repeat `<`/`>` bounds on joined tables; `join_collapse_limit = 8`; `CREATE STATISTICS` + post-expr-index `ANALYZE`; `jit = off` on OLTP & `seq_page_cost = 1.0`; `>= 6` prepared runs (`force_custom_plan`); `pg_stat_xact_user_tables` pre-`COMMIT`; bounded `work_mem`/`temp_file_limit`; equality-first B-trees, partial indexes omitting constant cols, expr B-tree `((data->>'k'))` > blanket `GIN`, optimal AM (`B-tree`/`Hash`/`GiST`/`SP-GiST`/`GIN` `jsonb_path_ops`+guarded `fastupdate`/`BRIN` `minmax-multi`/`bloom`), `text_pattern_ops`/`reverse()`, pure `IMMUTABLE` expr indexes.
- [ ] **Types, FTS & Extensions:** `UTF8` + deterministic PG 17 `C.UTF-8`/ICU on keys/constraints; `TEXT` (+ `CHECK`/`DOMAIN`); `bigint GENERATED ALWAYS AS IDENTITY` or `uuidv7()` + natural `UNIQUE`; PG 15 `NULLS NOT DISTINCT`; PG 12 `STORED` vs PG 18 `VIRTUAL`; `timestamptz` (IANA zones) & `numeric`/`bigint` money + currency; `set_masklen(ip::cidr, 24)`; `jsonb` (`->>`); strict prod `COPY`; PG 18 `RETURNING OLD/NEW`; FTS 2-arg `regconfig` + `coalesce` + `' '`, `websearch_to_tsquery`, `{D,C,B,A}` `ts_rank`, post-`LIMIT` XSS-safe unweighted `ts_headline`; `pg_trgm` `gist_trgm_ops` kNN + PG 18 `REINDEX CONCURRENTLY`; `hll` analytics-only (`hll_union_agg`, `hll_hash_text`); `pgvector` HNSW (`ef_search >= LIMIT`, matched opclass, pinned model, verified recall, RRF `k = 60`).

## Hard NEVER Guards
- **NEVER** run DML `EXPLAIN ANALYZE` outside `BEGIN; ... ROLLBACK;`, leave read UDFs `VOLATILE PARALLEL UNSAFE`, or push app logic into DB stored procedures.
- **NEVER** assume `AND`/`OR` short-circuiting (`CASE`/`NULLIF`), assume `CHECK` rejects `NULL` or fails on empty tables, equate `NOT (row IS NULL)` with `row IS NOT NULL` on partial NULLs, assume `GROUP BY ()` returns 0 rows or `SUM(1)` equals `COUNT(*)` on empty sets, omit `COALESCE` in `HAVING sum(...) < N`, or use subquery `ALL`/`ANY`, `WITH LOCAL CHECK OPTION`, or nondeterministic collations on keys.
- **NEVER** store multivalued refs as CSV/`col1..N`, use EAV/Polymorphic/table-cloning, bundle 4NF-violating M:N tables, omit irreducible PKs/FKs, put unguarded `id` PKs on intersection tables, allocate IDs via `MAX(id)+1`/gap-fill/PK-renumber/per-group sequences, or use fluid `ENUM`s / reserved words unquoted.
- **NEVER** order B-tree `(range_col, eq_col)`, wrap indexed cols in casts/`COALESCE`/math, write `(col = $1 OR $1 IS NULL)`, use `OFFSET` on deep/live pages, expose unguarded `WITH TIES`, run `ORDER BY random()` on growing tables, run `N+1` loops, or put `LATERAL` before outer `LIMIT`.
- **NEVER** write `NATURAL JOIN`, comma joins, positional `ORDER BY <n>`, `NOT IN (nullable)`, magic `NULL` sentinels, `LEFT JOIN ... WHERE right.col = ...`, `<>` on nullable diffs, running totals without `ROWS`, `col IS NULL` for `GROUPING SETS`, unguarded cyclic `WITH RECURSIVE`, mask multi-1:N joins with `COUNT(DISTINCT)`, or use `SELECT *`/column-less `INSERT` in app code.
- **NEVER** chain `CREATE TEMP TABLE`, join aggregated views, raise `join_collapse_limit >= 15`, leave `enable_seqscan = off`/`jit = on` on OLTP, hide `TABLESAMPLE` in exact views, run per-row PL/pgSQL/`EXCEPTION` UDFs on bulk scans, `COMMIT` in cursor loops, return huge `RETURNS SETOF`, reorder same-type PL/pgSQL params, quote placeholders, guard dynamic identifiers with `^\w+$` alone, concat untrusted/DB strings into `EXECUTE` or escape-interpolate for plan skew, or omit `SET search_path` + `REVOKE PUBLIC` on `SECURITY DEFINER`.
- **NEVER** use `SQL_ASCII`, `CHAR(n)`/`VARCHAR(n)`/`BPCHAR`, `FLOAT`/`MONEY`, `SERIAL`/`BIGSERIAL`, `TIMETZ`/`CURRENT_TIME`/naive `TIMESTAMP` for instants, POSIX `'UTC+N'`, `BETWEEN` for timestamps, `CREATE RULE` for audits/blocking, quoted uppercase schema names, unnamed `CREATE INDEX`, `json`/`XML`, `INHERITS`, multi-key `PARTITION BY RANGE (x, y)` expecting sub-partitioning, `DEFAULT` alone to ban `NULL`, blanket `GIN (jsonb)` for 1–2 keys, unbounded matviews, fake `IMMUTABLE`, or `gin_fuzzy_search_limit` on exact queries.
- **NEVER** pass raw input to `to_tsquery()`, omit `' '` in `to_tsvector`, render unescaped `ts_headline()` into HTML (XSS) or run pre-`LIMIT`, rely on reverted PG 17/18 `SPLIT`/`MERGE PARTITIONS`, skip PG 18 `pg_trgm`/FTS `REINDEX CONCURRENTLY`, build IVFFlat on empty tables, set `hnsw.ef_search < LIMIT`, use `hll` for billing / sum daily HLLs, leave GIN `fastupdate` unguarded on p99 OLTP, or use BRIN `minmax` on mutable tables.

## Routing Table (Open Only What Applies)
| Task or Boundary | Reference |
|---|---|
| 1NF–6NF/4NF, CSV/`col1..N`, PK/FK 11-item checklist, trees/Closure, STI/CTI vs EAV/Polymorphic, lookup vs `ENUM`, `bytea` vs S3 | [relational-modeling-and-schema-antipatterns.md](./references/relational-modeling-and-schema-antipatterns.md) |
| Closure, irreducible keys, 3VL/NULL/sentinels, `FORALL`->`NOT EXISTS`, non-short-circuit `AND`/`OR`, empty-set traps, `WITH CASCADED CHECK OPTION`, collations, `DEFERRABLE` | [relational-theory-3vl-and-predicates.md](./references/relational-theory-3vl-and-predicates.md) |
| Clause order, `GROUPING SETS`, windows (`ROWS`/`RANGE`/`GROUPS`/`EXCLUDE`), CTEs/`SEARCH`/`CYCLE`, multi-1:N, `TABLESAMPLE`, `LATERAL`, `COPY`/`MERGE`/`RETURNING OLD/NEW` | [sql-toolbox-windows-ctes-and-dml.md](./references/sql-toolbox-windows-ctes-and-dml.md) |
| B-tree anatomy, `Index Cond:`, equality-first, sargability/`LIKE`/partial/`INCLUDE`, sort/Top-N, keyset, `N+1` | [query-indexing-pagination-and-dml-craft.md](./references/query-indexing-pagination-and-dml-craft.md) |
| Short/Long queries, cross-table bounds, `COALESCE`, `join_collapse_limit`, pre-agg, EAV pivots, views/matviews/partitioning | [long-queries-views-matviews-and-partitioning.md](./references/long-queries-views-matviews-and-partitioning.md) |
| PL/pgSQL, `pg_input_is_valid`, dynamic SQL/allowlists/second-order SQLi, `SECURITY DEFINER`, `CREATE PROCEDURE`, MENTOR, app vs SP | [plpgsql-dynamic-sql-and-app-modeling.md](./references/plpgsql-dynamic-sql-and-app-modeling.md) |
| Generic plans, `work_mem`, GEQO, `ANALYZE`/`CREATE STATISTICS`, scan/join/sort & `EXPLAIN (ANALYZE, BUFFERS)` | [planner-stats-joins-and-sorting.md](./references/planner-stats-joins-and-sorting.md) |
| Index AMs (`B-tree`/`Hash`/`GiST`/`SP-GiST`/`GIN`/`BRIN`), opclasses, dedup, kNN/`EXCLUDE`, `fastupdate`, `minmax-multi` | [index-access-methods-and-selection.md](./references/index-access-methods-and-selection.md) |
| Data types (`C.UTF-8`, `TEXT`, `MONEY`/`FLOAT` ban, `IDENTITY`, `uuidv7()`, `timestamptz`, `jsonb`, ranges), `NULLS NOT DISTINCT`, `STORED`/`VIRTUAL` | [data-types-and-schema-modeling.md](./references/data-types-and-schema-modeling.md) |
| FTS (`tsvector`/`websearch_to_tsquery`/`ts_rank`/`ts_headline` XSS, GIN/GiST/RUM/BM25) & extensions (`bloom`/`hstore`/`pg_trgm`/`intarray`/`ip4r`/`hll`/`pgvector`) | [full-text-search-and-extensions.md](./references/full-text-search-and-extensions.md) |
