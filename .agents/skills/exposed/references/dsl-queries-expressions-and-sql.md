# Exposed 1.6.2 DSL Queries, Expressions, Pagination & Raw SQL

## 1. Exposed 1.6 Operator Imports & SQL Injection Hardening

- **Import Top-Level Operators Directly:** In Exposed 1.6.2, `ISqlExpressionBuilder`, `SqlExpressionBuilder`, and `UpsertSqlExpressionBuilder` (~140 methods) are deprecated at **`DeprecationLevel.ERROR`**.
  - **Correct:** `import org.jetbrains.exposed.v1.core.eq`, `neq`, `less`, `lessEq`, `greater`, `greaterEq`, `and`, `or`, `not`, `inList`, `notInList`, `like`, `ilike`, `isNull`, `isNotNull`, `plus`, `minus`, `times`, `div`, `concat`, `coalesce`, `lowerCase`, `LikePattern`.
  - **NEVER** import `org.jetbrains.exposed.v1.core.SqlExpressionBuilder.eq` or `@Suppress("DEPRECATION_ERROR")`.
  - `Op.build {}` and `Expression.build {}` are deprecated — compose `Op<Boolean>` expressions directly.
- **SQL Function Parameter Binding (`CVE-2026-108474`, Fixed `>= 1.5.1`):**
  - String arguments of `locate()`, `concat()`, `groupConcat()`, `match()`, and JSON `extract()`, `exists()`, `contains()` are bound as query parameters (only Oracle JSON path in `extract`/`exists` and SQL Server `groupConcat` separator emit quote-escaped literals).
  - Pass raw unescaped values — **NEVER** double single quotes on the client side!
- **Query Comments (`1.6.2`):** `Query.comment(content, position)` rejects block comment delimiters (`/*`, `*/`) to prevent SQL comment breakout injection; pass only trusted static tags/trace IDs.
- **Literal `LIKE` Escaping (`LikePattern.ofLiteral`):**
  - Always wrap user-supplied substrings with `LikePattern.ofLiteral(userInput)` (default `escapeChar = '\\'`) before concatenating `%` (`LikePattern("%") + LikePattern.ofLiteral(q) + LikePattern("%")`, ensuring identical `escapeChar` on both sides — mixing escape chars throws `IllegalArgumentException`).
  - `LikePattern.ofLiteral` consults `currentDialect.likePatternSpecialChars` — **NEVER** build a `LikePattern` under one dialect and cache/reuse it under another!
- **Dynamic Sort & Column Allowlists:** Map user-supplied sort keys strictly through a closed Kotlin `when` / `Map<String, Column<*>>` allowlist — NEVER pass arbitrary user strings into `stringLiteral`/`CustomFunction`/`exec`.

---

## 2. `Query` Mutability, Laziness & Detachment Invariants

- **`Query` Is Mutable & Fluent:** Calling `.where`, `.andWhere`, `.orWhere`, `.limit`, `.offset`, `.orderBy`, `.forUpdate`, `.notForUpdate`, `.withDistinct`, `.withDistinctOn`, `.comment`, or `.fetchSize` **mutates `this` in place**!
  - Always call `val base = Users.select(cols).where { ... }` and branch with **`base.copy()`** before running `.count()` vs `.limit(20).toList()`.
- **`Query` & `LazySizedCollection` Are Lazy:**
  - Constructing a `Query` executes ZERO SQL. Execution happens on `.toList()`, `.map { ... }`, `.single()`, `.singleOrNull()`, `.firstOrNull()`, `.count()`, or `.empty()`.
  - Mutating ordering or locking on an already-materialized `LazySizedCollection` throws `IllegalStateException` (`"Can't order already loaded data"` / `"Impossible to change forUpdate state for loaded data"`).
- **Mandatory Detachment Before Leaving Transaction:**
  - NEVER return `Query`, `SizedIterable`, `ResultRow`, or `Flow<ResultRow>` out of a transaction!
  - `Blob` and non-eager `text` columns can fail outside a transaction if read lazily (`text("body", eagerLoading = true)` or explicit `.map { row -> Dto(...) }` inside the transaction is mandatory).
- **Narrow DTO Projections (Ban Blind `selectAll()`):**
  - Use `Table.select(Table.id, Table.name, Table.status)` instead of `Table.selectAll()` (`SELECT *`) on wide or TOAST-bearing tables: shrinks Hash Join memory, skips TOAST reads, and unlocks PostgreSQL `Index Only Scan`.
  - When checking existence, use `query.limit(1).any()` or `.empty().not()` (emits `EXISTS` / bounded fetch) — NEVER `.count() > 0` on large tables!

---

## 3. Dynamic Filters, Joins, Aggregates, Windows, Set Ops & Keyset Pagination

### Dynamic `WHERE` Clauses (Ban `col = $1 OR $1 IS NULL`)
- Build optional filters dynamically with `query.andWhere { ... }` ONLY when the filter parameter is present:
  ```kotlin
  val query = Vehicles.select(Vehicles.id, Vehicles.name, Vehicles.status)
      .where { Vehicles.companyId eq companyId }
  status?.let { query.andWhere { Vehicles.status eq it } }
  updatedSince?.let { query.andWhere { Vehicles.updatedAt greaterEq it } }
  ```
- NEVER write `(Table.col eq param) or (param.isNull())`: PostgreSQL prepared generic plans (run #6+) fall back to `Seq Scan`!
- Unify case-insensitive lookups on ONE helper (`col.lowerCase() eq input.lowercase()`) matching a single `LOWER(col)` expression index.
- Use `notExists(subQuery)` instead of `notInSubQuery` when the subquery column can be `NULL` (SQL 3VL `NOT IN (..., NULL)` evaluates to `UNKNOWN` -> 0 rows!).

### Joins, Aliases & Subqueries
- Prefer explicit `innerJoin` / `leftJoin` with explicit `onColumn`/`additionalConstraint` rather than relying on implicit FK inference when multiple FKs exist between two tables.
- **Self-joins & repeated tables:** Create distinct aliases via `val parent = Categories.alias("parent")` and read columns via `row[parent[Categories.name]]`.
- **Derived tables (subqueries in `FROM`/`JOIN`):** Wrap a `Query` via `val sub = subQuery.alias("s")` and reference columns via `sub[Table.col]`.
- **Multi-1:N Join Explosion:** NEVER join two independent 1:N child tables in one query and mask the Cartesian product with `countDistinct()` — pre-aggregate each child in a derived table or run two clean queries in one snapshot transaction.
- **`LEFT JOIN` Filter Trap:** Put right-table predicates inside the `LEFT JOIN ... ON` `additionalConstraint` (NOT in `WHERE`), otherwise non-matching `NULL` right rows are silently filtered out, turning `LEFT JOIN` into `INNER JOIN`!

### Keyset (Seek) Pagination & Deterministic `ORDER BY`
- **NEVER rely on heap order:** Always specify an explicit `orderBy(...)` ending in a **unique tie-breaker** (e.g., primary key `id`) so pages never shuffle ties under parallel scans.
- **Ban `OFFSET` on deep or live feeds** (linear scan cliff + page drift on concurrent inserts). Use keyset pagination:
  - Same-direction descending `(created_at DESC, id DESC)`:
    ```kotlin
    query.andWhere {
        (Events.createdAt less cursorTs) or
            ((Events.createdAt eq cursorTs) and (Events.id less cursorId))
    }
    // For PostgreSQL composite row-value index seek, add leading bound or use tuple Op:
    query.andWhere { Events.createdAt lessEq cursorTs }
    ```
  - Always include the **redundant leading access bound** (`Events.createdAt lessEq cursorTs` for `DESC`, `greaterEq` for `ASC`) when writing expanded `OR` keyset predicates — PostgreSQL does NOT factor the leading bound out of `(a < $1) OR (a = $1 AND b > $2)`!
  - Fetch `limit(pageSize + 1)` to compute `hasNext` without a second `COUNT(*)` query.

### Aggregates, `HAVING`, `DISTINCT ON`, Windows, `case()`, Custom SQL Functions & Set Ops
- **Aggregates & Derived Tables (`alias` Triplet Rule):** Keep the aggregate (`val cnt = Orders.id.count()`), its `SELECT` alias (`val cntAlias = cnt.alias("order_count")`), and derived-table projection (`val total = derived[cntAlias]`) in separate variables. Use the raw aggregate `cnt` inside `.having { cnt greaterEq 3L }` (not the alias). `count()` is `Long`; `sum()` retains the column's Kotlin type (`Int` sums can overflow!) and returns nullable; wrap `sum()` in `coalesce(..., zero)` in `HAVING`.
- **PostgreSQL `DISTINCT ON` & `NULLS` Ordering:**
  ```kotlin
  val latest = Orders.select(Orders.customerId, Orders.id, Orders.createdAt)
      .withDistinctOn(
          Orders.customerId to SortOrder.ASC,
          Orders.createdAt to SortOrder.DESC_NULLS_LAST,
          Orders.id to SortOrder.DESC,
      ).map { it[Orders.customerId] to it[Orders.id] }
  ```
  `withDistinctOn` automatically appends matching leading `ORDER BY` clauses and rejects combining with `withDistinct(true)`. Explicit null placement: `SortOrder.ASC_NULLS_FIRST`, `ASC_NULLS_LAST`, `DESC_NULLS_FIRST`, `DESC_NULLS_LAST`.
- **Window Functions & Explicit Frames (Exact 1.6.2 Spelling):**
  ```kotlin
  val rank = rowNumber().over().partitionBy(Orders.customerId)
      .orderBy(Orders.amount to SortOrder.DESC, Orders.id to SortOrder.ASC).alias("rn")
  val running = Orders.amount.sum().over().partitionBy(Orders.customerId).orderBy(Orders.id)
      .rows(WindowFrameBound.unboundedPreceding(), WindowFrameBound.currentRow())
  // Exact 1.6 spelling: ntile(intLiteral(4)).over() (NOT nTile(4)); lag/lead offsets take intLiteral(1)!
  ```
  Filter window ranks ONLY in an outer derived-table query (`val ranked = inner.alias("r"); ranked.select(...).where { ranked[rank] lessEq 3L }`). Stacking `.rows(...)`/`.range(...)` replaces the previous frame; running totals require `.rows(...)` when peers exist.
- **`case()` Expressions:** `case().When(Orders.amount greater 1000, "VIP").Else("STD").alias("tier")` (searched) and `case(Orders.status).When("OPEN", stringParam("Pending")).Else("Closed")` (value-matched). `case()` guarantees PostgreSQL short-circuit evaluation where `AND`/`OR` do NOT (pair with `nullIf` for division guards).
- **Custom SQL Functions & Tuple `IN`:** Prefer built-ins (`substring`, `charLength`, `locate`, `concat`, `trim`, `lowerCase`, `coalesce`, `castTo`, `countDistinct`, `groupConcat`). For dialect functions, use `CustomStringFunction("REPLACE", col, stringParam("_"), stringParam(" "))` or `CustomFunction<T>("FN", colType, exprs...)` (static trusted function name, user data via `stringParam`!), or subclass `Function<T>` overriding `toQueryBuilder` with `queryBuilder.append(...)`. For paired membership use `(colA to colB) inList pairs` (prevents cross-product matches from two separate `inList`s).
- **Set Operations & `INSERT ... SELECT`:** `open.union(overdue)` / `unionAll` (prefer `unionAll` on provably-disjoint sets), `intersect`, `except`. Set ops forbid `FOR UPDATE` on operands. For server-side copy without Kotlin intermediate lists: `ExportQueue.insert(sourceQuery, columns = listOf(ExportQueue.customerId))` (always pass `columns` explicitly!).
- **Inspecting SQL Without Executing (`buildStatement`):** `val stmt = buildStatement { Table.insert { ... } }; val sql = stmt.prepareSQL(this)` (`JdbcTransaction` receiver; then `exec(stmt.toExecutable())`). `buildStatement` is NOT a dry-run sandbox for arbitrary helper calls inside the lambda!

---

## 4. Tableless `SELECT` (`1.6.0+`) & Raw `exec()` (`StatementType`)

### Tableless `SELECT` (`1.6.0+`)
- `select(intLiteral(1), CurrentTimestamp).single()` and `selectValue(1)` / `selectValue(CurrentTimestamp)` execute without a `FROM` table (emitting `FROM dual` automatically only on dialects that require it, such as Oracle).
- Ideal for `/readyz` probes (`selectValue(1)`), DB clock reads (`selectValue(CurrentTimestampWithTimeZone)`), and PostgreSQL sequence/advisory-lock calls.

### Raw SQL `exec()` Rules
- Always parameterize values with `?` placeholders and explicit `args: Iterable<Pair<IColumnType<*>, Any?>>` — **NEVER** interpolate user input into SQL strings!
- **Explicit `StatementType` Trap (CRITICAL):** `Transaction.exec(sql, args, explicitStatementType)` infers `StatementType` solely from the **first word** of the SQL string. ONLY `SELECT`, `EXEC`, `SHOW`, and `PRAGMA` expect a `ResultSet`!
  - Queries starting with **`WITH`** (CTEs) or **`EXPLAIN`** default to `StatementType.OTHER` and return **NO rows** (or fail!) unless you pass **`explicitStatementType = StatementType.SELECT`** (for CTEs) or **`StatementType.EXEC`** (for `EXPLAIN`)!
- On **R2DBC**, NEVER pass a live `Table` column's `.columnType` instance into `R2dbcTransaction.exec(...)` — `R2dbcTransaction.exec` mutates `columnType.nullable = true` in place! Pass a fresh `ColumnType` instance (`TextColumnType()`, `LongColumnType()`, etc.).

---

## 5. Failure Traces

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Importing `SqlExpressionBuilder.eq` or suppressing `DEPRECATION_ERROR` | Compile error in Exposed 1.6.x (`DeprecationLevel.ERROR`); removed in future releases. | Import top-level `org.jetbrains.exposed.v1.core.eq`, `and`, `or`, etc. directly. |
| Calling `val total = q.count(); val page = q.limit(20).toList()` on the same `Query` | `Query` mutates in place; `count()` / `limit()` / `orderBy()` cross-contaminate state on shared references. | Branch with `q.copy().count()` and `q.copy().limit(20).toList()`. |
| Running `exec("WITH active AS (...) SELECT id FROM active") { ... }` without `explicitStatementType` | First word `WITH` classifies as `StatementType.OTHER` -> driver executes without expecting ResultSet -> transform gets nothing or throws! | Pass `explicitStatementType = StatementType.SELECT` (and `StatementType.EXEC` for `EXPLAIN`). |
| Writing `where { (Users.status eq status) or (status == null) }` with bound params | Generic plan (run #6+) cannot prove branch elimination -> `Seq Scan` across whole table! | Emit active predicates dynamically via `status?.let { query.andWhere { Users.status eq it } }`. |
| Using `notInSubQuery` where the subquery column is nullable | Any single `NULL` in subquery makes SQL `NOT IN` evaluate to `UNKNOWN` -> silently returns 0 rows! | Use `notExists(subQuery)` (Anti-Join; safe under SQL 3VL). |
| Using `LikePattern.ofLiteral(q)` cached in a static companion across H2 tests & PostgreSQL prod | `likePatternSpecialChars` differs by dialect; cached pattern mis-escapes wildcards under the other dialect. | Build `LikePattern.ofLiteral(q)` inside the query/transaction under the active dialect. |
| Pre-escaping single quotes (`q.replace("'", "''")`) before `locate()`/`concat()`/`extract()` on 1.5.1+ | `CVE-2026-108474` fix now binds those arguments as parameters -> doubled quotes are searched/stored literally! | Pass raw unescaped strings and pin Exposed `>= 1.6.2`. |
| Expanded keyset `(a < $1) OR (a = $1 AND b > $2)` without leading `a <= $1` | PostgreSQL optimizer does NOT factor `a <= $1` out of `OR` -> scans entire index/table instead of B-tree seek. | Explicitly add `andWhere { Table.a lessEq cursorA }` alongside the `OR` tie-breaker. |
