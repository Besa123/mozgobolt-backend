# SQL, Exposed & Schema Refactoring Craft

Authoring discipline for Exposed/ORM repositories, declarative SQL, `psql` scripting, legacy database remediation, the 7 schema smells, and safe routine refactoring.

## 1. Query & Projection Discipline

- **Ban `SELECT *`:** Always project explicit narrow columns in SQL and Exposed (`select(col1, col2)`). Prevents unnecessary TOAST chunk reads, shrinks `Hash`/`Sort` tuple widths (avoiding temp-disk spills), unlocks `Index Only Scan`, and cuts serialization waste.
- **Explicit `ORDER BY`:** Never rely on heap order, correlation, or prior subquery order — always declare deterministic `ORDER BY`.
- **Dynamic exact predicates:** Build `WHERE` clauses (`andWhere`) and `JOIN`s dynamically from present filters with bind parameters. **Never** write static `(col = :p OR :p IS NULL)` catch-alls or fetch full tables to filter in Kotlin.
- **Set-based factoring over OOP loops:** Avoid chaining temp tables, scalar UDFs in `SELECT` lists, or 1:1 entity loops — they destroy relational equivalences and optimizer pushdown.
- **Ban hidden getter I/O:** Domain/ORM property getters (e.g., `customer.isActive`) must **never** trigger lazy database queries inside conditional checks.
- **Anti-Join & locking idioms:**
  - Rewrite `NOT IN (nullable subquery)` to `NOT EXISTS` (Anti-Join).
  - Pre-lock multi-row batch updates via `SELECT ... ORDER BY pk ASC FOR NO KEY UPDATE`.
  - Mark pure SQL/PL/pgSQL read UDFs `STABLE PARALLEL SAFE` (never leave at default `VOLATILE PARALLEL UNSAFE`).
  - Wrap hot-row/serializable writes in an idempotent retry helper for SQL states `40001` and `40P01`.
  - Use `SET LOCAL` for per-transaction GUC overrides (`lock_timeout`, `plan_cache_mode`, `work_mem`, `synchronous_commit`).
- **Standard SQL for DML, PG-native for DDL:** Treat SQL as first-class versioned code (standalone `.sql` or explicit repository queries, comments explaining *why*). Never use `NATURAL JOIN`, comma joins, or positional `ORDER BY 1`.
- **Poka-yoke & Law of Parsimony:** Enforce declarative constraints + explicit column lists in every `SELECT`/`INSERT` so schema changes fail early instead of shifting ordinals. Split multi-1:N "spaghetti" queries instead of masking Cartesian explosions behind `COUNT(DISTINCT)`.
- **Errors & SQL inspection:** Never swallow DB API errors or SQLSTATEs. Log/inspect actual rendered SQL in dev/tests (never in client/HTML output).

## 2. Physical Table & Operational Scripting Craft

- **Column alignment:** Order fixed-width `NOT NULL` columns first, descending by alignment width, to minimize tuple padding waste. Match multi-column B-tree `ASC`/`DESC` and `NULLS FIRST`/`LAST` to hot `ORDER BY` clauses. Never assume FKs auto-create referencing indexes.
- **Anti-Active Record:** Keep domain entities database-ignorant so transient workflow models stay decoupled from global DB consistency and lazy N+1s cannot sneak in. Design schemas around intrinsic relational shape rather than letting immediate TDD unit tests force black-box schema drift.
- **`psql` & IaC hygiene:**
  - Run version-controlled, single-transaction scripts with `psql -X --no-psqlrc -v ON_ERROR_STOP=on` (never ad hoc GUI clicks).
  - Escape dynamic identifiers via `:"ident"` in `psql` and `format('%I', ...)` in SQL.
  - Enforce naming conventions with `ddl_command_end` event triggers (`pg_event_trigger_ddl_commands()`).
  - Manage GUCs declaratively via IaC/GitOps; audit `pg_settings`/`pg_file_settings`; set `allow_alter_system = off` on PG 17+.
  - **Never** name cluster nodes `primary`/`standby` or geographic roles that swap on switchover — use neutral immutable IDs.
- **Living database docs:** Maintain subgroup ER diagrams, table scale/purpose, column units of measurement, nullability rationale, and PII/SPI classification — **zero credentials**.

## 3. The 7 Database Smells & Safe Refactoring

Watch for:
1. Multipurpose column (overloaded meaning)
2. Multipurpose table (polymorphic dumping ground)
3. Redundant data (unsynchronized copies)
4. Tables with too many columns
5. Tables with too many rows (missing archival/partitioning)
6. "Smart" packed columns (comma-separated / bit-packed strings)
7. **Fear of change** (missing tests/versioned migrations paralyzing cleanup)

- If a column or table requires paragraphs of prose to explain, rename or split it.
- Apply schema refactorings in **small isolated steps** — never bundle Move + Rename + Type-Change in one step.
- Refactor DB routines cleanly (guard clauses, decompose conditionals, extract helpers, split reused temps, drop control flags, replace magic literals with lookup tables, remove post-transition wrappers).
- **NEVER reorder same-typed routine parameters in place** — causes silent argument-swap corruption on callers.

## 4. Legacy Database Remediation Roadmap

When inheriting an undocumented or struggling database:
1. Assess schema, data, config, logs, and `pg_stat_statements` before changing anything.
2. Fix active fires and low-risk quick wins first.
3. Avoid XY problems (confirm the real bottleneck before rewriting schemas).
4. Break improvements into small, measurable, reversible projects.
5. Document and automate HA, backups, monitoring, and naming standards.

## 5. Temptation → Failure Trace → Sound Fix

| Temptation / Bug | Failure Trace | Sound Fix |
|---|---|---|
| `SELECT *` in Exposed / SQL | Reads TOAST chunks, bloats `Hash`/`Sort` into temp disk spills, breaks `Index Only Scan`. | Explicit narrow column list mapped to DTO. |
| `NOT IN (SELECT id ...)` | Single `NULL` in subquery makes entire predicate `UNKNOWN` → returns zero rows. | Rewrite as `NOT EXISTS (...)`. |
| Static `(col = :p OR :p IS NULL)` | Generic plan stops using selective indexes → full table scans under load. | Build dynamic `andWhere` predicates with bind params. |
| Reordering `(a text, b text)` params | Existing callers pass `(oldA, oldB)` → silently swaps columns with zero errors. | Add new overload/versioned name, migrate callers, deprecate old. |
| Naming DB nodes `primary`/`standby` | Switchover flips roles → alerts/runbooks point operators at the wrong host. | Immutable neutral node names + role tags/DNS. |
| Multi-1:N join + `COUNT(DISTINCT)` | Cartesian product explodes memory/CPU before deduping. | Split into separate scoped aggregate queries / CTEs. |
