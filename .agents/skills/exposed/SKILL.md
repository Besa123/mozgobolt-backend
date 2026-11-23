---
name: exposed
description: >-
  Design, implement, and audit production Kotlin persistence with JetBrains Exposed 1.6.2 (JDBC,
  R2DBC, DSL, DAO, R2DBC DAO, HikariCP, pgjdbc, r2dbc-postgresql, Flyway, Spring, Ktor). Use for
  Table/IdTable/UuidTable, foreign keys, top-level DSL queries/writes/upserts/batches/RETURNING,
  suspendTransaction/savepoints/retries/ForUpdateOption, Entity/EntityCache, jsonb/vector/crypt,
  MigrationUtils, or 0.x-to-1.6 upgrades. Not for pure PG internals/WAL/VACUUM (postgres-internals-and-ops)
  or raw SQL/planner tuning (postgres-sql-and-query-craft).
---

# JetBrains Exposed 1.6.2 Engineering (JDBC, R2DBC, DSL, DAO & Migrations)

Principal-level JetBrains Exposed `1.6.2` persistence craft for Kotlin/JVM, Ktor, HikariCP, `pgjdbc`, `r2dbc-postgresql`, PostgreSQL, and Flyway.

## Activate When
- **Runtime, pooling & transactions:** `Database.connect`, `DatabaseConfig` (`defaultMaxAttempts`, `defaultQueryTimeout`, `useNestedTransactions`), HikariCP/`pgjdbc` (`autosave=never`, `socketTimeout`, `reWriteBatchedInserts`, PgBouncer), JDBC `suspendTransaction` dispatchers/deadlocks/cancellation, `TransactionOutcome` rollback, PG `25P02`, `SET LOCAL`, `ForUpdateOption`, `StatementInterceptor`, Spring Boot 3/4.
- **Schema, types & relationships:** `Table`/`IdTable`/`UuidTable(UuidVersion.V7)` vs `java.UUIDTable`, `CompositeIdTable`, `reference` vs `references`, `ReferenceOption`, `default`/`clientDefault`/`databaseGenerated`, `storageParameters`, `exposed-java-time`/`exposed-kotlin-datetime`, `exposed-json`, `array`/`vector`, `enumerationByName`, `transform`/`nonNullTransform`, `exposed-money`, `exposed-crypt` security & `.hashed()`.
- **DSL, DAO, R2DBC & migrations:** Top-level `org.jetbrains.exposed.v1.core.*` operators (`CVE-2026-108474`), `LikePattern.ofLiteral`, `Query.copy()`, lazy `Returning*Executable`, `batchInsert` (`useMultiRowValues`/65,535 cap), `upsert`/`mergeFrom`, tableless `selectValue()`, `exec()` `StatementType`, JDBC `exposed-dao` & `@ExperimentalR2dbcDaoApi` `exposed-dao-r2dbc`, `exposed-r2dbc` `Flow`/driver traps, `MigrationUtils`/Gradle/Maven plugins & Testcontainers verification.

Sibling boundaries: `postgres-internals-and-ops` (MVCC/SSI, HOT/VACUUM, locks/zero-downtime DDL, PgBouncer, ops), `postgres-sql-and-query-craft` (SQL 3VL, indexes, `EXPLAIN`, partitioning, PL/pgSQL), `backend-security` (HTTP/JWT/KMS/SSRF), `distributed-correctness` (outbox/fencing/multi-instance).

## Tie-Breaker Order
1. **ACID Correctness & Explicit Boundaries > Convenience.** Own one logical mutation + outbox/sync row in one transaction; validate before writes or roll back explicitly (`TransactionOutcome.Rollback`); enforce concurrent invariants in PostgreSQL constraints/locks.
2. **Transport & Concurrency Safety > Syntactic Sugar.** Keep JDBC off event loops and single-threaded dispatchers; keep one transaction strictly sequential; isolate JDBC vs. R2DBC modules; materialize and detach DTOs before exiting the transaction.
3. **Explicit Set-Based DSL > Hidden ORM Magic.** Default to typed DSL with narrow DTO projections, dynamic `andWhere`, partial-column `update` (HOT), and bounded batches; use DAO only for bounded aggregates with eager loading and zero leaked entities.
4. **Real PostgreSQL Evidence > H2 or Fakes.** Verify SQL, constraints, locks, query counts (`StatementInterceptor`), and Flyway migrations on Testcontainers PostgreSQL.

## Pre-Work Algorithm
### Mode A: Design / Implement
1. **Inspect local setup:** Confirm Exposed version (`1.6.2` aligned via BOM/catalog), transport (JDBC vs. R2DBC — never mix), time/UUID conventions, `TransactionalRunner` boundary, and Flyway migration ownership.
2. **Open ONLY matching reference(s)** from Routing Table (always open `transactions-coroutines-and-locking.md` for any new DB operation; `schema-tables-and-relationships.md` for FKs/tables; `dao-jdbc-and-r2dbc-dao.md` for DAO).
3. **Define invariants & implement:** Specify cardinality, nullability, auth scope, ordering tie-breaker, conflict/lock semantics, and batch bounds; implement with top-level `v1.core.*` operators and narrow detached DTOs.
4. **Verify:** Assert SQL query counts + real PostgreSQL Testcontainers behavior (constraints, rollback, concurrency, `0` silent skips).

### Mode B: Audit / Review
1. **Scan persistence layer:** Check `DatabaseConfig`/HikariCP/`pgjdbc`/`r2dbc-postgresql`, transaction boundaries, `Returning*Executable` consumption, `Query` reuse, `SqlExpressionBuilder` imports, DAO cache/DSL mixing, `exposed-crypt` usage, and migration ownership against Binary Gates & Hard NEVERs.
2. **Report & fix:** Return `(Violated Invariant, Exact Failure Trace, Sound Fix + Test)` and verify fixes against real PostgreSQL tests.

## Binary Gates (Must Pass)
- [ ] **Version & Isolation:** All `exposed-*` artifacts aligned at `1.6.2` (`>= 1.5.1` for `CVE-2026-108474`); JDBC vs. R2DBC modules and Spring Boot 3 vs. 4 starters strictly isolated.
- [ ] **Operators & SQLi Hygiene:** Top-level `org.jetbrains.exposed.v1.core.*` operators only; raw unescaped strings passed to `locate`/`concat`/`groupConcat`/`match`/JSON functions; `LikePattern.ofLiteral` built under active dialect; dynamic sorts/identifiers mapped via closed allowlist.
- [ ] **Runtime & Pool:** `DatabaseConfig` sets `defaultMaxAttempts = 1`, bounded `defaultQueryTimeout`, `useNestedTransactions = false`, `keepLoadedReferencesOutOfTransaction = false`; HikariCP `isAutoCommit = false` + timeouts + pool sizing; `pgjdbc` `autosave = never` + `socketTimeout > statement_timeout` + `tcpKeepAlive = true`; `/readyz` runs real `selectValue(1)`.
- [ ] **Transactions & Coroutines:** Explicit `db` arg; JDBC `suspendTransaction` dispatched onto multi-thread `Dispatchers.IO`/DB pool; strictly sequential ops per transaction; post-write domain errors roll back explicitly (`TransactionOutcome.Rollback`); retries restricted to transient `40001`/`40P01` on idempotent txns.
- [ ] **Schema & Relationships:** Explicit `kotlin.uuid.Uuid` (`UuidTable(uuidVersion = UuidVersion.V7)`) vs. `java.UUIDTable`; explicit `ReferenceOption` + child FK `.index()` + 1:1 `.uniqueIndex()` + M:N composite PK; `databaseGenerated()` paired with actual Flyway default/identity.
- [ ] **Types & Security:** Instants in `TIMESTAMPTZ` (not naive `datetime`); `enumerationByName` + `CHECK`; exact money (`DECIMAL`/minor-unit `Long` + currency + paired-null `CHECK`); `pgvector` extension prerequisite; KMS AEAD for secrets & off-connection Argon2id for passwords.
- [ ] **DSL Queries & Pagination:** Narrow DTO projections (no wide `selectAll()`); `Query.copy()` before branching; dynamic `andWhere`; `notExists` > nullable `notInSubQuery`; deterministic `orderBy` + keyset pagination with leading access bound; `explicitStatementType` on `WITH`/`EXPLAIN` `exec()`.
- [ ] **DSL Writes & Locking:** `Returning*Executable` materialized **exactly once inside txn**; `batchInsert` chunked `< 65,535` params (`shouldReturnGeneratedValues = false` when unneeded); `batchUpsert` deduplicated by conflict key; partial-column `update` (HOT); `ForUpdateOption.PostgreSQL.ForNoKeyUpdate` (+ `ofTables`, ordered PK lock acquisition); `SET LOCAL` for per-txn GUCs.
- [ ] **DAO & R2DBC:** Immutable DTOs returned from every transaction; no mixed DSL writes + DAO reads on same table in one txn; R2DBC DAO uses `newSuspend()`, `val` accessors (`ref()`/`ref.set()`), and `.toList()`; `R2dbcDatabase.connect` sets `connectionFactoryOptions`/`explicitDialect` & `defaultR2dbcIsolationLevel`; `r2dbc-postgresql` bounds `preparedStatementCacheQueries`; fresh `ColumnType` in `R2dbcTransaction.exec`.
- [ ] **Migrations & Verification:** Flyway owns prod DDL (`MigrationUtils`/plugins draft-only); real PostgreSQL Testcontainers + `StatementInterceptor` query-count verification (`0` silent skips).

## Hard NEVER Guards
- **NEVER** import `SqlExpressionBuilder.*`, suppress `DeprecationLevel.ERROR`, or mix `0.x`/`1.x`, JDBC/R2DBC, `exposed-dao`/`exposed-dao-r2dbc`, or Spring Boot 3/4 starters.
- **NEVER** leave `defaultMaxAttempts = 3` blindly on constraint-sensitive or non-idempotent writes, leave `defaultQueryTimeout = 0` or `pgjdbc socketTimeout = 0`, or set `pgjdbc autosave = always`.
- **NEVER** enable `useNestedTransactions = true` inside loops (`> 64` savepoints -> `SubtransSLRU`) or use session `SET` instead of `SET LOCAL` on pooled connections.
- **NEVER** run JDBC `suspendTransaction` on Ktor event loops or single-threaded dispatchers, run parallel coroutines (`async`/`flatMapMerge`) on one transaction, or run blocking I/O inside R2DBC.
- **NEVER** hold a DB transaction open across external HTTP/S3/Redis/email calls or CPU password hashing.
- **NEVER** assume returning `null`/`false`/`AppResult.Error` rolls back a transaction, catch a PostgreSQL error and continue querying in the same transaction (`25P02`), or treat `Database.connect` success as `/readyz`.
- **NEVER** return `Entity`, `Query`, `ResultRow`, `SizedIterable`, or uncollected `Flow` out of a transaction, iterate a `Returning*Executable` 0 or >1 times, or mutate a shared `Query` without `.copy()`.
- **NEVER** pass a live `Table` column `.columnType` into `R2dbcTransaction.exec`, or leave `r2dbc-postgresql` `preparedStatementCacheQueries = -1` in production.
- **NEVER** use `replace` as an update/upsert, send >65,535 bind params in multi-row `batchInsert`, or pass duplicate conflict keys to PostgreSQL `batchUpsert`.
- **NEVER** use `BLOW_FISH`/`TRIPLE_DES`/`AES_256_PBE_CBC` in `exposed-crypt`, use ordinal `enumeration()` on evolving enums, rely on `backReferencedOn` alone for 1:1, use `ImmutableCachedEntityClass` for mutable multi-instance state, or run network I/O from `EntityHook`.
- **NEVER** use `SchemaUtils.createMissingTablesAndColumns` or auto-execute `MigrationUtils` output on production, trust an empty `MigrationUtils` diff as complete equivalence, or claim PostgreSQL correctness from H2 or fakes alone.

## Routing Table (Open Only What Applies)
| Task or Boundary | Reference |
|---|---|
| `Database.connect`, `DatabaseConfig`, HikariCP, `pgjdbc`, PgBouncer, `StatementInterceptor`, Spring Boot 3/4, Ktor lifecycle | [runtime-pooling-and-drivers.md](./references/runtime-pooling-and-drivers.md) |
| Transactions, JDBC `suspendTransaction` deadlocks/cancellation, `TransactionOutcome`, `25P02`, savepoints, retries, `SET LOCAL`, `ForUpdateOption` | [transactions-coroutines-and-locking.md](./references/transactions-coroutines-and-locking.md) |
| `Table`, `IdTable`, `UuidTable(V7)` vs `java.UUIDTable`, `CompositeIdTable`, `reference`/`references`, `ReferenceOption`, indexes, `CHECK`, dialect traps | [schema-tables-and-relationships.md](./references/schema-tables-and-relationships.md) |
| Date/time (`TIMESTAMPTZ`), `exposed-json`, `array`/`vector`, enums, `transform`/`nonNullTransform`, custom `ColumnType`, `exposed-money`, `exposed-crypt`/`.hashed()` | [types-datetime-json-crypt-and-custom.md](./references/types-datetime-json-crypt-and-custom.md) |
| Top-level operators (`CVE-2026-108474`), `LikePattern`, `Query.copy()`, narrow DTOs, dynamic `andWhere`, joins, keyset, windows, `selectValue()`, raw `exec()` | [dsl-queries-expressions-and-sql.md](./references/dsl-queries-expressions-and-sql.md) |
| Eager vs. lazy `Returning*Executable`, HOT partial `update`, `batchInsert` (65,535 cap), `upsert`/`batchUpsert`, `replace` ban, `mergeFrom`, outbox | [dsl-writes-batches-and-upserts.md](./references/dsl-writes-batches-and-upserts.md) |
| JDBC `exposed-dao` (`EntityCache`, flush, `EXPOSED-851`, eager loading, `EntityHook`) & `@ExperimentalR2dbcDaoApi` `exposed-dao-r2dbc` (`newSuspend`, `Flow`, `attach`) | [dao-jdbc-and-r2dbc-dao.md](./references/dao-jdbc-and-r2dbc-dao.md) |
| `exposed-r2dbc` (`R2dbcDatabase`, `r2dbc-postgresql`, `exec` trap), Flyway vs. `MigrationUtils`/plugins blind spots, Testcontainers verification & 0.x->1.6 upgrade | [r2dbc-migrations-and-verification.md](./references/r2dbc-migrations-and-verification.md) |
