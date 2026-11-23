# Exposed 1.6.2 Schema, Tables, Keys, Relationships & Dialect Traps

## 1. Table & Identity Design (`exposed-core`)

- **`IdTable` & `EntityID` live in `exposed-core`:** Never add `exposed-dao` just to use `IntIdTable`, `LongIdTable`, `UuidTable`, `UUIDTable`, or `CompositeIdTable`.
- **Table Registration Semantics:** `Table` column registration via `registerColumn(name, columnType)` is mutable and order-sensitive; duplicate column names throw at class init. Order fixed-width `NOT NULL` columns first (descending alignment width: `BIGINT`/`TIMESTAMPTZ`/`UUID`, then `INT`/`BOOLEAN`, then variable-length `TEXT`/`JSONB`) to minimize PostgreSQL tuple alignment padding.
- **UUID Split Since Exposed 1.0.0 (CRITICAL):**
  - `org.jetbrains.exposed.v1.core.Table.uuid(name)` and `org.jetbrains.exposed.v1.core.dao.id.UuidTable` bind **`kotlin.uuid.Uuid`**.
  - `org.jetbrains.exposed.v1.core.java.javaUUID(name)` and `org.jetbrains.exposed.v1.core.dao.id.java.UUIDTable` bind **`java.util.UUID`**.
  - **UUIDv7 (1.3.0+):** `UuidTable(name = "events", columnName = "id", uuidVersion = UuidVersion.V7)` uses `Uuid.generateV7()` as a **`clientDefault`** (`autoGenerate()` is client-side, NOT a SQL `DEFAULT`). Default `uuidVersion = null` produces random UUIDv4. For PostgreSQL 18 server-side `uuidv7()`, use `uuid("id").databaseGenerated()` paired with Flyway `DEFAULT uuidv7()`.
- **Primary Keys & Sequences:**
  - `IntIdTable` / `LongIdTable` use `autoIncrement(sequenceName)`. Prefer `LongIdTable` (`BIGINT`) or `UuidTable(uuidVersion = UuidVersion.V7)` over 32-bit `IntIdTable` on growing tables to avoid 2.1B integer overflow.
  - `CompositeIdTable`: MUST register every participating key column via `addIdColumn(...)` or schema init throws `"Table definition must include id columns..."`.
  - Intersection (M:N join) tables: declare a **composite primary key** `override val primaryKey = PrimaryKey(leftId, rightId)` rather than an unguarded surrogate `id` that allows duplicate pairs.
  - `EntityID<T>` equality/hash depends on BOTH `table` identity AND scalar value (`EntityID(1, TableA) != EntityID(1, TableB)`).

---

## 2. Defaults, Generation, Modifiers & Naming

| Column Modifier | Exact Exposed Behavior | Production Pitfall |
|---|---|---|
| `.default(value)` / `.defaultExpression(expr)` | Emits SQL `DEFAULT ...` in DDL AND lets inserts omit the column. | Changing defaults in Kotlin does NOT alter existing prod tables without a Flyway migration. |
| `.clientDefault { expr }` / `.autoGenerate()` | Executes Kotlin lambda before `INSERT` and sends a bound parameter; emits **NO SQL `DEFAULT`**. | Direct SQL inserts / other services / migrations won't get the default; don't mistake `autoGenerate()` for DB identity. |
| `.databaseGenerated()` | Marks column optional in `INSERT` and tells Exposed to read generated keys back; emits **NO SQL `DEFAULT`**. | Fails `NOT NULL` at runtime unless Flyway actually defined `GENERATED ALWAYS AS IDENTITY`, `DEFAULT`, or trigger. |
| `.nullable()` | Marks column nullable in DDL and Kotlin type `Column<T?>`. | Apply `NOT NULL` by default; nullable columns complicate 3VL, composite FKs, and keyset pagination. |
| `.comment("...")` (1.2.0+) | Emits column comment in DDL and participates in metadata diffs where dialect supports it. | Keep comments concise; never put secrets/credentials in schema comments. |
| `storageParameters` (1.3.0+) | Renders PostgreSQL/SQL Server `WITH (...)` table options (e.g., `fillfactor = 80`). | **NOT detected by `MigrationUtils` diff engine!** Manage in Flyway and never pass PostgreSQL storage parameters to MySQL/MariaDB (which use separate engine modifiers). |

- **Default Setters Are Last-Setting-Wins (NOT Additive!):** `.default(v)` installs both client and DB default; `.clientDefault { ... }` clears the DB default; `.defaultExpression(expr)` clears the client default. Declare actual ownership once rather than chaining multiple default setters.
- **Identifier Casing:** Keep SQL table/column names lowercase unquoted `snake_case` and `DatabaseConfig.preserveIdentifierCasing = false` (default). Avoid reserved SQL keywords as unquoted identifiers.

### Composite Keys & Tenant-Scoped Composite FKs (Verified 1.6.2 Syntax)
Two independent FKs do **not** guarantee the *combination* belongs together. Use a plain `Table` with composite `PrimaryKey` for DSL, or `CompositeIdTable` when DAO composite identity is needed (mark columns `.entityId()` or register pre-wrapped refs via `addIdColumn`):
```kotlin
object Offices : CompositeIdTable("offices") {
    val tenantId = integer("tenant_id").entityId()
    val code = varchar("code", 24).entityId()
    override val primaryKey = PrimaryKey(tenantId, code)
}
object Desks : LongIdTable("desks") {
    val tenantId = integer("tenant_id")
    val officeCode = varchar("office_code", 24)
    init {
        foreignKey(
            tenantId to Offices.tenantId,
            officeCode to Offices.code,
            onDelete = ReferenceOption.RESTRICT,
            name = "fk_desks_office",
        )
    }
}
// Lookup by CompositeID & DAO composite reference (table overload, not single column):
val key = CompositeID { it[Offices.tenantId] = tenantId; it[Offices.code] = officeCode }
val office = OfficeEntity.findById(key) // In DeskEntity: var office by OfficeEntity referencedOn Desks
```
- **Nullable Composite FK Trap:** PostgreSQL defaults to `MATCH SIMPLE` — if *any* component is `NULL`, the entire FK check is bypassed! Enforce `NOT NULL`, an all-null-or-all-non-null `CHECK`, or explicit `MATCH FULL` in Flyway.
- **Self-Referential Join Tables (`via`):** First column points to current entity, second to related: `var children by NodeEntity.via(NodeLinks.parentId, NodeLinks.childId)`. A self-FK checks existence, NOT acyclicity!

---

## 3. Foreign Keys & Relationships — Model All Three Layers Separately

Modeling a relationship in Exposed requires explicit decisions at **three distinct layers** — never assume one implies the others:

1. **Layer 1 — Kotlin Column Type (`reference` vs `references` vs plain scalar):**
   - `reference("company_id", Companies, onDelete = ReferenceOption.CASCADE)`: targets an `IdTable<T>` -> returns `Column<EntityID<T>>` (enables DAO `referencedOn` cache shortcut).
   - `optReference("company_id", Companies, onDelete = ReferenceOption.SET_NULL)`: nullable `Column<EntityID<T>?>`.
   - `references("company_id", Companies.id, onDelete = ReferenceOption.RESTRICT)`: targets an arbitrary `Column<T>` -> returns raw `Column<T>` (and in JDBC DAO 1.6.0+, `.references()` intentionally bypasses entity-reference caching).
   - **Plain `long("company_id")` or `uuid("company_id")` creates NO foreign key constraint!**
2. **Layer 2 — Physical Database Constraints & Indexes:**
   - **`onDelete` / `onUpdate` MUST be explicit:** Leaving them `null` delegates to `DatabaseDialect.defaultReferenceOption` (`RESTRICT` on PostgreSQL/MySQL/H2/SQLite; `NO_ACTION` on Oracle/SQL Server/Redshift).
   - **Unsupported Dialect Actions Fail at SQL Generation:** MySQL/MariaDB/Oracle do not support `SET_DEFAULT`; Oracle/SQL Server do not support `RESTRICT` the same way as PostgreSQL.
   - **PostgreSQL DOES NOT auto-index child FK columns!** Explicitly declare `.index()` (or composite index with leading FK column) on every referencing child FK column to prevent sequential scans on parent `DELETE`/`UPDATE` and join lookups.
   - **1:1 Cardinality:** Add an explicit `.uniqueIndex()` (or partial unique index in Flyway) on the FK column — a DAO `backReferencedOn` property does NOT enforce 1:1 uniqueness in the database!
   - **Composite FKs:** Declare `foreignKey(colA, colB, target = Parent.primaryKey, onDelete = ...)` explicitly; use PostgreSQL `MATCH FULL` in Flyway if any composite FK column is nullable.
3. **Layer 3 — Navigation / Query Access:**
   - **DSL (recommended default):** Explicit `innerJoin` / `leftJoin` with narrow `select(...)` projections.
   - **DAO (optional):** `referencedOn` / `optionalReferencedOn` / `backReferencedOn` / `referrersOn` / `via` — strictly paired with eager loading (`with`/`load`) and DTO mapping inside the transaction.

---

## 4. Indexes & `CHECK` Constraints

- **Explicit Index Names:** Always pass `customIndexName = "idx_<table>_<cols>"` on `index(...)` and `uniqueIndex(...)` so Flyway diffs, `EXPLAIN`, and `DROP INDEX CONCURRENTLY` stay deterministic.
- **Composite B-Tree Column Order:** Put **leading equality (`=`) columns first**, then **at most ONE range (`<`/`>`) or `ORDER BY` suffix**. Match `ASC`/`DESC` and `NULLS FIRST`/`LAST` to hot queries.
- **Partial & Functional Indexes:**
  - `uniqueIndex(customIndexName = "uq_active_assignment", vehicleId) { isActive eq true }` / `index(columns = arrayOf(...), filterCondition = { ... })` / `index(functions = listOf(email.lowerCase()))`.
  - **Portability & Diff Caveat:** Partial (`WHERE ...`) and functional indexes are dialect-specific (supported on PostgreSQL; limited/unsupported on MySQL/H2/SQLite), AND `MigrationUtils` cannot reliably diff arbitrary partial predicates or expressions — treat Flyway SQL as the source of truth for partial/expression/GIN/GiST/HNSW indexes.
- **`check(name = "chk_...") { amount greaterEq BigDecimal.ZERO }`:** Renders as a SQL `CHECK` constraint (never evaluated as a Kotlin predicate). Remember SQL 3VL: `CHECK (amount >= 0)` **allows `NULL`** unless the column is also `NOT NULL`!

---

## 5. Multi-Dialect Trap Matrix (Exposed 1.6.2)

| Feature | PostgreSQL (Primary) | H2 (`v2`) | MySQL / MariaDB | Oracle / SQL Server / SQLite |
|---|---|---|---|---|
| **Default FK action** | `RESTRICT` | Delegated by mode | `RESTRICT` (no `SET_DEFAULT`) | Oracle/MSSQL: `NO_ACTION` (no `RESTRICT`); SQLite: off unless `PRAGMA foreign_keys = ON` |
| **JSON / JSONB** | Native `JSON` & `JSONB` (literal extract path) | Fallback text/JSON | `JSON` only (no true `JSONB`; `one`/`all` path predicates) | SQLite auto-wraps `jsonb` in `JSON()` on SELECT; Oracle/MSSQL dialect-specific |
| **Arrays / Vectors** | Native `ARRAY` & `pgvector` (`CREATE EXTENSION vector`) | Partial array; no pgvector | No native PG array; MySQL 9 / MariaDB 11.7 vectors | SQLite fallback text; Oracle/MSSQL dialect-specific |
| **`RETURNING` / `ON CONFLICT`** | Full `RETURNING` & `ON CONFLICT (...) DO UPDATE` | Limited `RETURNING` / `MERGE` | `ON DUPLICATE KEY UPDATE` (no PG `RETURNING` on MySQL; MariaDB partial) | SQLite supports `RETURNING`/`ON CONFLICT`; Oracle/MSSQL use `MERGE`/`OUTPUT` |
| **`datetime` / `TIMESTAMPTZ`** | `timestampWithTimeZone` -> `TIMESTAMPTZ` (UTC normalized) | H2 2.4.240+ maps `datetime()` to `TIMESTAMP(9)` | Normalizes UTC; `TIMESTAMP` Y2038 limit on old schemas | SQLite weak text/numeric typing; Oracle `TIMESTAMP WITH TIME ZONE` |
| **Partial / Expr Indexes** | Full native support | Limited; H2 auto-creates FK indexes | Functional indexes limited; no PG `WHERE` partial index | MSSQL filtered indexes differ; SQLite supports simple partial indexes |

- **Never rely on H2 `MODE=PostgreSQL` to verify PostgreSQL DDL, constraints, partial indexes, or `ON CONFLICT` semantics** — always run real PostgreSQL Testcontainers tests.

---

## 6. Failure Traces

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Importing `Table.uuid()` or `UuidTable` expecting `java.util.UUID` in 1.6.x | Compile error: Exposed 1.0+ moved `uuid()`/`UuidTable` to `kotlin.uuid.Uuid`. | Use `kotlin.uuid.Uuid` (`UuidTable(uuidVersion = UuidVersion.V7)`) or import `org.jetbrains.exposed.v1.core.java.javaUUID` / `java.UUIDTable`. |
| Defining `val companyId = long("company_id")` assuming it creates a FK | Column has zero referential integrity -> orphaned rows on delete and no cascade protection. | Use `reference("company_id", Companies, onDelete = ReferenceOption.CASCADE)` (or `.references(...)`) + child `.index()`. |
| Omitting child FK indexes in PostgreSQL tables | Parent `DELETE` or key `UPDATE` triggers full `Seq Scan` on every child table -> lock timeouts and latency cliffs. | Declare explicit `.index(customIndexName = "idx_child_parent_id")` on every child FK column (and create `CONCURRENTLY` in Flyway). |
| Using `.databaseGenerated()` without a Flyway `DEFAULT`/`IDENTITY`/trigger | Exposed omits the column on `INSERT`; PostgreSQL rejects with `23502 not_null_violation`. | Pair `.databaseGenerated()` with an actual DB `GENERATED ALWAYS AS IDENTITY`, `DEFAULT`, or trigger in Flyway. |
| Adding `storageParameters` or partial `filterCondition` only in Kotlin `Table` | `MigrationUtils` does not diff `storageParameters` or arbitrary partial predicates; prod schema silently lacks them. | Author partial/expression/GIN/GiST indexes and `WITH (fillfactor = ...)` explicitly in versioned Flyway migrations. |
| Leaving `onDelete = null` on a multi-dialect schema | PostgreSQL resolves `RESTRICT`, Oracle/MSSQL resolve `NO_ACTION`; `SET_DEFAULT` fails at DDL generation on MySQL/MariaDB/Oracle. | Always specify explicit `ReferenceOption` compatible with your target DB. |
| Putting an unguarded surrogate `id` PK on an M:N join table | Duplicate `(user_id, company_id)` pairs slip in under concurrent writes. | Use `override val primaryKey = PrimaryKey(userId, companyId)` (or an explicit `uniqueIndex`). |
