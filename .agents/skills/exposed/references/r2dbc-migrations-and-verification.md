# Exposed 1.6.2 R2DBC Runtime, Schema Migrations & Verification

## 1. R2DBC Runtime (`exposed-r2dbc`) & `r2dbc-postgresql`

### Connection & Configuration (`R2dbcDatabase.connect`)
- Always pass matching `connectionFactoryOptions` (containing `DRIVER` / `PROTOCOL`) or `explicitDialect = PostgreSQLDialect()` when wrapping a programmatic `ConnectionFactory` (e.g., `PostgresqlConnectionFactory` inside `r2dbc-pool` `ConnectionPool`): `R2dbcDatabase` infers dialect & type mappers from `connectionFactoryOptions` and throws `IllegalStateException` (or selects wrong mappers) when absent!
- In Exposed 1.0+, the URL overload of `R2dbcDatabase.connect(url, databaseConfig = ...)` takes `R2dbcDatabaseConfig.Builder` directly (not a lambda receiver).
- Set **`defaultR2dbcIsolationLevel = IsolationLevel.READ_COMMITTED`** (NOT JDBC integer `defaultIsolationLevel`!) and **`defaultMaxAttempts = 1`** (avoiding 3× retry on non-transient `R2dbcException` constraint violations).
- Always import **`org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction`** — Exposed explicitly rejects cross-driver JDBC/R2DBC transaction context lookups.
- `R2dbcTransactionInterface.connection()` is a **`suspend` function** (not a property).
- `1.5.0+` releases acquired R2DBC connections if `beginTransaction()` fails (`EXPOSED-1047`); custom `R2dbcTransactionManager` implementations MUST maintain identical release symmetry. `1.6.2` binds schema/table/catalog in R2DBC metadata queries and enforces exact-DB checks in `metadata {}`.

### `r2dbc-postgresql` + `r2dbc-pool` Production Overrides
| Driver Property | Upstream Default | Production Rule |
|---|---|---|
| `preparedStatementCacheQueries` | **`-1` (UNBOUNDED!)** | **CRITICAL MEMORY LEAK / PGBOUNCER TRAP:** Dynamic SQL shapes leak unbounded server-side prepared statements in PG backend memory! Always set an explicit cap (e.g., `128`–`256`), or `0` on PgBouncer `< 1.21`. |
| `preferAttachedBuffers` | `false` | Keep **`false`** unless every `Json`/blob `ByteBuf` is strictly consumed/released (enabling leaks Netty direct memory). |
| `tcpKeepAlive` | `false` | Set **`true`**. |
| `connectTimeout` / `statementTimeout` / `lockWaitTimeout` | Unset | Configure explicit bounded `Duration`s on `PostgresqlConnectionConfiguration.builder()`. |
| `sslMode` | Default | Use `SSLMode.VERIFY_FULL` (or `VERIFY_CA`) in production. |
| `r2dbc-pool` (`ConnectionPoolConfiguration`) | — | Configure `maxSize`, `initialSize`, `maxAcquireTime`, `maxIdleTime`, `maxLifeTime`, and `validationQuery`. |

### R2DBC Flow, Mutability & Concurrency Traps
- **`Query` / `SizedIterable : Flow<ResultRow>`:** Cold flows! `.map {}` / `.filter {}` do NOT execute SQL or detach rows. Always invoke a terminal collector (`.toList()`, `.single()`, `.singleOrNull()`, `.firstOrNull()`, `.count()`) **inside `suspendTransaction`** and map to immutable DTOs before returning.
- **`R2dbcTransaction.exec` Mutates `IColumnType` (CRITICAL):** `exec(sql, args)` runs `columnType.apply { nullable = true } to value` in place! NEVER pass a live `Table` column's `.columnType` into `R2dbcTransaction.exec` — pass a fresh `ColumnType` instance (`TextColumnType()`, `LongColumnType()`, etc.)!
- **`clearExecutedStatements()` Does NOT Cancel Streams:** Ensure every `Flow` collector completes or cancels inside the transaction scope before exiting; never return an uncollected `Flow` or `ReturningSuspendExecutable`.
- **Sequential Connection Rule:** Consume `fetchBatchedResults()` (`Flow<Flow<ResultRow>>`) strictly sequentially — NEVER use `flatMapMerge` or parallel `async` queries on one `R2dbcTransaction`!
- **No Blocking I/O Inside R2DBC:** `r2dbc-postgresql` shares Netty I/O event loops (`loopResources`); NEVER run blocking JDBC, sync HTTP, or CPU password hashing inside an R2DBC `suspendTransaction`.
- **R2DBC Type Mappers:** `R2dbcPreparedStatementApi.executeUpdate()` returns `Unit` (use `getResultRow()?.rowsUpdated()?.singleOrNull()` if affected count is required). Pin `r2dbc-postgresql >= 1.1.3.RELEASE` for PostgreSQL nullable datetime array & `Array<LocalTime>` compatibility (`1.6.0+`). SQLite and `POSTGRESQLNG` have no Exposed R2DBC support.

---

## 2. Schema Migrations (`MigrationUtils`, Flyway & Plugins)

### Production Ownership Rule
- **Flyway (or Liquibase) is the sole authoritative owner of production DDL.**
- **NEVER use `SchemaUtils.createMissingTablesAndColumns`** (deprecated/removal-oriented) or auto-execute `MigrationUtils` output against production!
- Modules (since 1.0.0): `exposed-migration-core` + `exposed-migration-jdbc` (`org.jetbrains.exposed.v1.migration.jdbc.MigrationUtils`) or `exposed-migration-r2dbc` (`org.jetbrains.exposed.v1.migration.r2dbc.MigrationUtils`, suspending).

### `MigrationUtils` & Gradle/Maven Plugin (`generateMigrations`) — Draft-Only Workflow
- Gradle (`org.jetbrains.exposed.plugin`) & Maven (`exposed-maven-plugin`) plugins support `tablesPackage` / `tablesPackages = listOf(...)` (`1.6.0+`), `fileDirectory`, `filePrefix`, `fileVersionFormat` (`VersionFormat.MAJOR_ONLY` for `V1..Vx`), `fileSeparator`, `testContainersImageName` (starts ephemeral Testcontainers DB, applies existing Flyway scripts from `fileDirectory`, diffs against discovered `Table` `objectInstance`s, deduplicates statements, prevents timestamp collisions), and `--filename` (combines all diff statements into one validated file; blocks path traversal).
- **Mandatory Guardrails for `generateMigrations`:**
  1. **Package Scope & Class-Init Rule:** The scanner walks file-backed `.class` files in `tablesPackages` and runs `Class.forName(..., initialize = true)` on every class found — restrict `tablesPackages` strictly to dedicated `*.data.database` table/entity packages (never broad feature/Ktor/DI roots), enforce 100% table coverage with an architecture test (e.g., Konsist), and define tables only as top-level `object` singletons (`class` tables and JAR-packaged tables are silently skipped!).
  2. **Never Edit Committed `V1..V(N-1)` Scripts:** Once deployed, mutating prior migrations breaks Flyway checksums — always roll forward with `V<N>`.
  3. **Pin `testContainersImageName` to Production PG Major Version:** Match prod (e.g., `postgres:18-alpine`) so metadata diffs and Flyway replay match production dialect behavior.
  4. **Precedence Rule — Exposed First Word, PostgreSQL Skills Final Word (Hardening & Efficiency Delta Only):** Always model supported structure in Kotlin `Table` objects and let `generateMigrations` emit the baseline SQL first (never hand-write basic `CREATE TABLE`/`ADD COLUMN` DDL from scratch or drift column names/types away from Kotlin `Table`s). Then apply PostgreSQL zero-downtime & query-craft review strictly for what Exposed cannot express or make safe/fast:
     - **Rename Trap:** Exposed diffs a Kotlin column rename as `DROP COLUMN old` + `ADD COLUMN new` (data loss!) -> rewrite as 5-phase expand-and-contract.
     - **False `DROP INDEX` / `DROP CONSTRAINT` Trap:** Hand-authored Flyway PostgreSQL-native indexes (GIN/GiST/expression/partial) not modeled in Kotlin `Table` can trigger `DROP INDEX` lines in future diffs -> inspect and strip unintended `DROP` lines!
     - **Zero-Downtime & PG-Native Upgrades:** Wrap blocking `ALTER TABLE` in `SET LOCAL lock_timeout`, rewrite `CREATE INDEX` to `CREATE INDEX CONCURRENTLY`, rewrite live-table `CHECK`/FK additions to 2-phase `NOT VALID` + `VALIDATE CONSTRAINT`, and add PG-native efficiency/integrity constructs Exposed lacks (`INCLUDE` covering indexes, partial/expression/GIN/GiST/BRIN/HNSW indexes, `NULLS NOT DISTINCT`, `MATCH FULL`, `fillfactor`/autovacuum `ALTER TABLE SET`, `CREATE STATISTICS`, triggers, partitioning, extensions).

### Exact Diff Engine Blind Spots (Empty Diff != Schema Equivalence!)
| Detected by `MigrationUtils` | NOT Reliably Detected (Blind Spots!) |
|---|---|
| Missing tables & columns; unmapped columns (`DROP COLUMN`!) | **Triggers**, PL/pgSQL functions/procedures, **views & materialized views** |
| Metadata-visible column type mismatches; PK & FK diffs | **PostgreSQL partial-index `WHERE` predicates** & arbitrary expression indexes |
| Standard indexes; sequences; supported `CHECK` & column comments | **`storageParameters` (`WITH (...)`)**, generated-column expressions, RLS policies, grants/roles, **PostgreSQL extensions** (`pgvector`, `pg_trgm`, `postgis`) |

- **Destructive Drop Hazard:** Passing a partial subset of `Table` objects causes `MigrationUtils` to generate `DROP COLUMN` / `DROP INDEX` / `DROP SEQUENCE` for real DB objects not in the list! (Also beware `sqlite-jdbc >= 3.50.2.0` enabling `ALTER TABLE DROP COLUMN` in metadata; `1.6.1` fixed H2 FK-index noise.)
- **Zero-Downtime Refinement Rule:** Always inspect every generated SQL line and rewrite blocking DDL into expand-and-contract Flyway migrations (`CREATE INDEX CONCURRENTLY`, `ADD CONSTRAINT ... NOT VALID` + `VALIDATE CONSTRAINT`, `SET lock_timeout`, `SET statement_timeout`, dual-write/backfill before dropping legacy columns).

---

## 3. Verification, SQL Inspection & 0.x -> 1.6.2 Upgrade Checklist

### Evidence Hierarchy (Never Confuse H2 or Fakes with PostgreSQL!)
1. **Compilation:** Proves API/import alignment ONLY (`org.jetbrains.exposed.v1.*`, no `SqlExpressionBuilder` errors).
2. **Unit-test fakes:** Verify domain logic; **blind** to Exposed transaction boundaries, lazy `Returning*Executable`, SQL syntax, and constraints.
3. **H2 (`MODE=PostgreSQL`):** **Lies about PostgreSQL!** Misses `25P02` aborted-txn state, `FOR NO KEY UPDATE SKIP LOCKED`, `ON CONFLICT` partial unique indexes, `JSONB` operators, `TIMESTAMPTZ`, `SubtransSLRU`, and SSI anomalies (H2 2.4.240+ also changed `datetime()` -> `TIMESTAMP(9)`).
4. **Real PostgreSQL Testcontainers (Mandatory for Persistence Invariants):** Verify Flyway migrations + constraints (`23505`/`23503`/`23514`), rollback on `TransactionOutcome.Rollback` / exception, `25P02` recovery, concurrent row-locking / race conditions, `EXPLAIN (ANALYZE, BUFFERS)` over `>= 6` prepared runs, and skipped-test count (`0` silent skips!).

### SQL Auditing & Query-Count Regression Guards
- Register a test `StatementInterceptor` to assert **exact SQL query counts** per repository/service call — catches silent `N+1`, accidental double iteration of `insertReturning`/`updateReturning`, and unexpected DAO flushes!
- Inspect actual rendered SQL via `Slf4jSqlDebugLogger` / `CompositeSqlLogger` in tests to verify:
  - Narrow `SELECT` column lists (no accidental `SELECT *`)
  - Partial-column `UPDATE` statements (preserving PostgreSQL HOT)
  - Bound parameters (`?`) rather than interpolated literals
  - Absence of unwanted `DISTINCT`, `OFFSET`, or `ORDER BY`
- Keep `logTooMuchResultSetsThreshold` enabled in test configs to detect unclosed `ResultSet`s.

### Exposed 0.x -> 1.6.2 Upgrade Checklist
1. Align all `exposed-*` modules to `1.6.2` via `exposed-bom` / `exposed-version-catalog` (zero leftover `0.x` transitive deps); verify Kotlin `>= 2.1.20`.
2. Migrate packages `org.jetbrains.exposed.sql.*` -> `org.jetbrains.exposed.v1.core.*` & `org.jetbrains.exposed.v1.jdbc.*` (or `.r2dbc.*`), and `exposed-migration` -> `exposed-migration-core` + `exposed-migration-jdbc`/`r2dbc`.
3. Replace all `ERROR`-deprecated `SqlExpressionBuilder.*` / `Op.build` / `Expression.build` with top-level `org.jetbrains.exposed.v1.core.*` operators.
4. Audit UUID columns: `Table.uuid()`/`UuidTable` now bind `kotlin.uuid.Uuid`; switch legacy `java.util.UUID` usages to `org.jetbrains.exposed.v1.core.java.javaUUID()` / `java.UUIDTable`.
5. Update `Transaction.id` -> `Transaction.transactionId`, `newSuspendedTransaction` -> `withContext(dbDispatcher) { suspendTransaction(db = ...) { ... } }`, and `TransactionManager.defaultDatabase` nullability (`primaryDatabase`).
6. Remove any client-side single-quote pre-escaping before `locate()`/`concat()`/`groupConcat()`/`match()`/JSON functions (`CVE-2026-108474` now binds them as parameters).

---

## 4. Failure Traces

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Leaving `r2dbc-postgresql` `preparedStatementCacheQueries = -1` (default) in prod | Unbounded dynamic queries leak server-side prepared statements in PG backend RAM (`CacheMemoryContext`) or break PgBouncer transaction pooling. | Cap `preparedStatementCacheQueries` explicitly (e.g., `128`–`256`, or `0` on PgBouncer `< 1.21`). |
| Passing `Users.email.columnType` into `R2dbcTransaction.exec(sql, args)` | `R2dbcTransaction.exec` mutates `columnType.nullable = true` in place, corrupting `Users.email` column metadata! | Construct a fresh `ColumnType` (`TextColumnType()`, `LongColumnType()`, etc.) for every raw `exec` argument. |
| Calling `R2dbcDatabase.connect(connectionPool)` without `connectionFactoryOptions` or `explicitDialect` | Wrapped pool hides driver/protocol metadata -> dialect resolution fails with `IllegalStateException` or selects wrong type mappers. | Always supply matching `connectionFactoryOptions` or `explicitDialect = PostgreSQLDialect()`. |
| Running `MigrationUtils.statementsRequiredForDatabaseMigration(TableA)` and executing automatically on prod | Unpassed tables/columns trigger destructive `DROP COLUMN`/`DROP INDEX`; blocking `ALTER TABLE` locks take down live traffic; triggers/views/partial indexes are missed! | Treat `MigrationUtils` / Gradle plugin as draft-only; author expand-and-contract Flyway migrations and test on Testcontainers PostgreSQL. |
| Claiming PostgreSQL concurrency/JSONB/locking correctness from H2 tests alone | H2 skips PG `25P02`, `FOR NO KEY UPDATE SKIP LOCKED`, partial unique `ON CONFLICT`, and MVCC races -> production outage despite green H2 suite. | Run real PostgreSQL Testcontainers integration tests and assert query counts via `StatementInterceptor`. |
