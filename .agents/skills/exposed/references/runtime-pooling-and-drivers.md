# Exposed 1.6.2 Runtime, Pooling, Drivers & Lifecycle

## 1. Module Alignment & Dependency Isolation

- **Pin one version across every `org.jetbrains.exposed:*` artifact** via `exposed-bom` or `exposed-version-catalog` (`1.6.2`; minimum `>= 1.5.1` to remediate `CVE-2026-108474`). Kotlin stdlib `>= 2.1.20` is required for Exposed 1.x datetime/UUID APIs.
- **Keep `org.jetbrains.exposed.v1.*` strictly separated by transport:**
  - JDBC stack: `exposed-core`, `exposed-jdbc`, optional `exposed-dao`, `exposed-migration-core` + `exposed-migration-jdbc`.
  - R2DBC stack: `exposed-core`, `exposed-r2dbc`, optional `@ExperimentalR2dbcDaoApi` `exposed-dao-r2dbc`, `exposed-migration-core` + `exposed-migration-r2dbc`.
  - NEVER mix `exposed-jdbc` + `exposed-r2dbc` or `exposed-dao` + `exposed-dao-r2dbc` in the same source set: they share simple class names (`Query`, `Entity`, `EntityClass`, `EntityCache`, `TransactionManager`, `suspendTransaction`), causing ambiguous imports and wrong-driver runtime context rejections.
  - NEVER leave transitive `0.x` (`org.jetbrains.exposed.sql.*`) artifacts on the classpath alongside `1.x`.

---

## 2. `Database.connect` & `DatabaseConfig` (1.6.2 Defaults vs. Production Overrides)

`Database.connect(datasource, databaseConfig = ...)` registers a `JdbcTransactionManager` and returns a lazy `Database` descriptor. **It opens ZERO physical connections and is NOT a readiness check.**

| `DatabaseConfig` Property | 1.6.2 Default | Production Override & Rationale |
|---|---|---|
| `defaultMaxAttempts` | **`3` (TRAP!)** | Set **`1`**. Exposed retries **ANY `SQLException`** (including `23505` unique, `23503` FK, `23514` check, and syntax errors), re-running non-idempotent side effects and tripling error latency while logging retries only at `DEBUG`. Retry explicitly ONLY for transient `40001`/`40P01`. |
| `defaultMinRetryDelay` / `defaultMaxRetryDelay` | `0L` / `0L` | When overriding `maxAttempts > 1` on a specific idempotent retryable txn, set bounded jittered delays (e.g., `50L`..`250L`) to avoid lock-convoy thundering herds. |
| `defaultQueryTimeout` | **`0` (infinite!)** | Set bounded seconds aligned with PostgreSQL `statement_timeout` (e.g., `10`–`30` s for OLTP) so hung queries cancel cleanly. |
| `useNestedTransactions` | `false` | Keep **`false`**. Setting `true` creates a PostgreSQL `SAVEPOINT` on every nested `transaction {}`; `> 64` savepoints overflow `SubtransSLRU` and collapse cluster throughput. |
| `defaultReadOnly` | `false` | Keep `false` globally; pass `readOnly = true` per read-only snapshot transaction or replica `Database`. |
| `defaultIsolationLevel` | `-1` (driver default) | Match HikariCP (`Connection.TRANSACTION_READ_COMMITTED`); override to `TRANSACTION_REPEATABLE_READ` / `SERIALIZABLE` explicitly where needed. |
| `warnLongQueriesDuration` | `null` | Set a threshold in ms (e.g., `200L`–`500L` in prod/staging) to emit WARN diagnostics on slow SQL. |
| `logTooMuchResultSetsThreshold` | `0` | Set e.g. `10` in dev/test to catch leaked unclosed `ResultSet`s with stack traces. |
| `sqlLogger` | `Slf4jSqlDebugLogger` | Keep DEBUG-only in prod; NEVER log credentials, tokens, or PII via custom SQL loggers. Binary params render as hex literals in 1.6.2. |
| `preserveIdentifierCasing` | `false` | Keep **`false`** on PostgreSQL with `snake_case` names. Setting `true` double-quotes every table/column identifier. |
| `dispatcher` | `Dispatchers.IO` | Used ONLY when a coroutine context lacks a dispatcher; always wrap JDBC `suspendTransaction` in an explicit `withContext(dbDispatcher)`. |
| `maxEntitiesToStoreInCachePerEntity` | `Int.MAX_VALUE` | Unbounded by default! Cap explicitly on any large JDBC DAO transaction (or use DSL for batch reads/writes). |
| `keepLoadedReferencesOutOfTransaction` | `false` | Keep **`false`**; always map rows/entities to immutable domain DTOs inside the transaction. |

### Lazy Metadata & Multi-Database Safety (1.6.2)
- `Database` capability properties (`dialect`, `version`, `supportsSelectForUpdate`, `identifierManager`) are `lazy` and memoize their FIRST access. A transient DB outage during first access can fail dialect resolution until restart; verify connectivity cleanly during startup before serving traffic.
- `Database.metadata { ... }` strictly checks that the active transaction belongs to that exact `Database` instance; otherwise it checks out and closes a temporary connection. Table/schema names in JDBC metadata queries are bound or dialect-quoted.
- `TransactionManager.defaultDatabase` can be `null` (`primaryDatabase` returns default-or-last). Always pass explicit `db = database` to `transaction(db)` and `suspendTransaction(db)` in multi-DB or test environments.
- `TransactionManager.closeAndUnregister(db)` removes the coroutine context key (`ConcurrentHashMap`) without closing active connections — unregister ONLY after draining in-flight transactions, or live coroutines fail with `IllegalStateException` in `getContextKey()`.

---

## 3. HikariCP + `pgjdbc` Production Contract

Configure both HikariCP and PostgreSQL JDBC (`pgjdbc`) explicitly — defaults are unsafe for multi-instance production backends:

### HikariCP Settings
- `isAutoCommit = false`: matches Exposed's transaction lifecycle and eliminates extra `SET autocommit` round trips on pool checkout.
- `transactionIsolation = "TRANSACTION_READ_COMMITTED"`: explicit baseline.
- `maximumPoolSize`: size per Ktor/JVM instance so `N_instances * maximumPoolSize + admin_headroom < postgres_max_connections` (or PgBouncer pool capacity). Start small (measured under load) — oversized pools worsen PostgreSQL lock contention and context switching.
- `minimumIdle`: `minOf(2, maximumPoolSize)` for dynamic pools or equal to `maximumPoolSize` for fixed-size pools (`idleTimeout` applies ONLY when `minimumIdle < maximumPoolSize`).
- Timeouts: `connectionTimeout = 5_000..10_000` ms, `validationTimeout < connectionTimeout` (e.g. `3_000..5_000` ms), `maxLifetime <= 30 min` (strictly shorter than DB/NAT/proxy idle timeouts), `keepaliveTime = 5 min` (`< maxLifetime`), `leakDetectionThreshold = 30_000` ms (strictly greater than the longest legitimate transaction).

### `pgjdbc` Driver Properties
| Property | Default | Production Rule |
|---|---|---|
| `autosave` | `"never"` | **MUST stay `"never"`.** `"always"` emits a `SAVEPOINT` before every statement -> `SubtransSLRU` collapse. |
| `socketTimeout` | **`0` (infinite)** | **Set `> statement_timeout`** (e.g., `statement_timeout + 5s`) so half-open TCP drops fail fast instead of pinning HikariCP slots forever. |
| `tcpKeepAlive` | `false` | Set **`true`** to detect dead NAT/firewall/peer links. |
| `connectTimeout` / `cancelSignalTimeout` | `10` s / `10` s | Keep bounded (`5`–`10` s). |
| `reWriteBatchedInserts` | `false` | Set **`true`** for high-throughput driver-batched inserts (auto-caps chunks at `min(65535 / paramsPerRow, 32768)`). |
| `prepareThreshold` | `5` | Keep `5` on direct PG or PgBouncer `>= 1.21` (with `max_prepared_statements >= 200`); set **`0`** on PgBouncer `< 1.21` transaction pooling. |
| `defaultRowFetchSize` | `0` (all in RAM) | Keep `0` globally and set per-query `query.fetchSize(500..2000)` on streaming reads (requires `isAutoCommit = false` in `pgjdbc` for server-side portal streaming). |
| `options` | `null` | Optionally pass `-c statement_timeout=15000 -c lock_timeout=3000 -c idle_in_transaction_session_timeout=30000` (if compatible with PgBouncer startup params; otherwise set via DB role `ALTER ROLE ... SET` or `SET LOCAL`). |

---

## 4. Interceptors, Spring Integration & Ktor Lifecycle

### `StatementInterceptor` & `GlobalStatementInterceptor`
- Register per-transaction via `transaction.registerInterceptor(interceptor)` (backed by an unsynchronized `ArrayList` — never register concurrently) or globally via `ServiceLoader` (`META-INF/services/org.jetbrains.exposed.v1.core.statements.GlobalStatementInterceptor`).
- Hooks: `beforeExecution`, `afterExecution`, `beforeCommit`, `afterCommit`, `beforeRollback`, `afterRollback`, `keepUserDataInTransactionStoreOnCommit`.
- Use for SQL query-count assertions in tests, OpenTelemetry spans, or audit context (`SET LOCAL app.actor_id`). NEVER perform network I/O inside interceptors (runs inside transaction/commit critical section).

### Spring Boot 3 vs. Spring Boot 4 (`SpringTransactionManager`)
- **Strict Starter Pairing:** Spring Boot 3 -> `exposed-spring-boot-starter` + `spring-transaction`; Spring Boot 4 / Spring Framework 7 -> `exposed-spring-boot4-starter` + `spring7-transaction`. NEVER mix starters across major versions.
- Add explicit `exposed-jdbc` alongside the starter for Exposed 1.x moved DSL functions.
- `SpringTransactionManager` extends `AbstractPlatformTransactionManager` (not `DataSourceTransactionManager`) — never wire a second uncoordinated JDBC transaction manager against the same `DataSource`.
- `1.6.2` fixes `REQUIRES_NEW` `doSuspend` removing the wrong transaction from the stack; custom managers must restore exact suspended transaction identity symmetrically.
- GraalVM Native Image: built-in column types ship AOT reflection hints, but custom `ColumnType` / `ColumnTransformer` classes still require explicit reflection hints.

### Ktor Startup, Readiness & Graceful Shutdown
1. **Startup order:** Create `HikariDataSource` -> run Flyway migrations (bounded startup lock/timeout) -> `Database.connect(dataSource, databaseConfig)` -> register `TransactionalRunner`.
2. **`/readyz` probe:** Execute a real lightweight DB round trip (`withContext(dbDispatcher) { suspendTransaction(db) { selectValue(1) } }`) with a short timeout — NEVER report ready solely because `Database.connect` returned.
3. **Graceful shutdown order:** Fail `/readyz` -> drain HTTP/SSE requests & background workers -> wait for active transactions to finish -> `TransactionManager.closeAndUnregister(db)` -> `hikariDataSource.close()`.

---

## 5. Failure Traces

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Treating `Database.connect(dataSource)` success as DB readiness | `Database.connect` opens zero sockets; `/readyz` returns `200` while credentials/firewall are broken; first user request fails and poisons lazy dialect init. | Run bounded `selectValue(1)` during startup and `/readyz`. |
| Leaving `pgjdbc` `socketTimeout = 0` and `defaultQueryTimeout = 0` | Silent NAT/AZ drop stalls TCP `read()` indefinitely -> HikariCP pool fills with stuck threads -> all endpoints return `503`. | Set PG `statement_timeout`, Exposed `defaultQueryTimeout`, and `pgjdbc` `socketTimeout > statement_timeout` + `tcpKeepAlive=true`. |
| Setting `pgjdbc` `autosave = always` to "ignore errors" | Driver issues an implicit `SAVEPOINT` before every single SQL statement -> `> 64` savepoints per txn overflow PostgreSQL `SubtransSLRU` -> cluster-wide slowdown. | Keep `autosave = never`; use `ON CONFLICT` or handle errors after rollback. |
| Calling `TransactionManager.closeAndUnregister(db)` while requests are still draining | Removes coroutine context key from `ConcurrentHashMap`; active coroutines calling `createTransactionContext()` crash with `IllegalStateException`. | Drain HTTP/worker traffic completely before calling `closeAndUnregister(db)` and `hikariDataSource.close()`. |
| Using `prepareThreshold = 5` behind PgBouncer `< 1.21` transaction pooling | Named prepared statements bind to one backend connection; next txn lands on another backend -> `ERROR: prepared statement "S_1" does not exist`. | Upgrade to PgBouncer `>= 1.21` with `max_prepared_statements >= 200`, or set `prepareThreshold = 0`. |
