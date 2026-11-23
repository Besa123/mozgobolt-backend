# Exposed 1.6.2 Transactions, Coroutines, Retries & Row Locking

## 1. Transaction Boundary Architecture

- **Own the full unit of work at the service layer:** Every related write + outbox/sync record belongs to **one** `TransactionalRunner.transactional { }` boundary. Repositories remain composable and do NOT commit independently.
- **Explicit `db` parameter:** Always pass `db = database` (`transaction(db = database)` / `suspendTransaction(db = database)`) rather than relying on global `TransactionManager.defaultDatabase` (which may be `null` in Exposed 1.x).
- **Transaction ID property:** Use `transaction.transactionId` (renamed from `id` in 1.0.0 to avoid column shadowing).
- **Connection hold time:** NEVER perform external HTTP, S3, Redis, email, or CPU-heavy password hashing inside an open transaction — holding a JDBC connection and row locks across network latency starves the HikariCP pool and amplifies deadlocks. Use a transactional outbox table or explicit after-commit best-effort dispatch.

---

## 2. JDBC Coroutines (`suspendTransaction`) — Deadlocks & Cancellation

### Exact Execution Semantics
- `org.jetbrains.exposed.v1.jdbc.transactions.suspendTransaction(db, transactionIsolation, readOnly)` executes **blocking JDBC I/O on the caller's `CoroutineDispatcher`**. (`newSuspendedTransaction` is deprecated — replace with `withContext(dbDispatcher) { suspendTransaction(db = ...) { ... } }`.)
- **Single-Threaded Dispatcher Deadlock:**
  1. Transaction A acquires a row lock (`forUpdate()`) and suspends on a 1-thread dispatcher (e.g., plain `runBlocking {}` or a single-threaded event loop).
  2. Transaction B runs on the same dispatcher and executes a blocking JDBC call waiting for A's row lock.
  3. Transaction A can never resume to commit and release the lock -> **permanent deadlock**.
  - **Fix:** Always dispatch JDBC `suspendTransaction` onto `Dispatchers.IO` or a dedicated bounded DB dispatcher with parallelism `>= maximumPoolSize`. Never run JDBC on Ktor Netty/CIO event-loop threads.

### Concurrency & Cancellation Invariants
- **NEVER share one `JdbcTransaction` across parallel coroutines:** `JdbcTransaction` holds an unsynchronized `executedStatements: ArrayList`, `currentStatement`, `interceptors`, and a single JDBC `Connection`. Launching `async { queryA() }` + `async { queryB() }` inside one `suspendTransaction` causes corrupted `ResultSet`s, closed-statement races, and thread-safety crashes. Keep all DB operations inside one transaction strictly sequential.
- **Cancellation Cleanup vs. In-Flight JDBC Calls:** Exposed wraps `closeStatementsAndConnection(transaction)` in `withContext(NonCancellable)`, preventing connection leaks on coroutine cancellation. **However**, coroutine cancellation CANNOT interrupt an already-blocked JDBC driver socket read — you MUST also enforce `DatabaseConfig.defaultQueryTimeout`, PostgreSQL `statement_timeout`, and `pgjdbc` `socketTimeout`!
- **Rethrow `CancellationException`:** Any `catch` block inside a transaction MUST rethrow `CancellationException` and `Error` immediately so structured cancellation rolls back cleanly.

---

## 3. Commit, Rollback, `AppResult.Error` & PostgreSQL `25P02`

### Normal Return Always Commits
- Returning `null`, `false`, or `AppResult.Error(...)` from `transaction {}` / `suspendTransaction {}` **COMMITS all prior writes**.
- **Rule 1 (Validate First):** Run all read/authorization/invariant checks BEFORE the first write statement whenever possible.
- **Rule 2 (Explicit Outcome Boundary):** When a post-write domain failure MUST roll back while returning a typed value (without throwing for expected failures), use an explicit outer-boundary outcome wrapper:
  ```kotlin
  sealed interface TransactionOutcome<out T> {
      val value: T
      data class Commit<T>(override val value: T) : TransactionOutcome<T>
      data class Rollback<T>(override val value: T) : TransactionOutcome<T>
  }

  suspend fun <T> transactionalWithOutcome(block: suspend () -> TransactionOutcome<T>): T =
      withContext(databaseDispatcher) {
          suspendTransaction(db = database) {
              when (val outcome = block()) {
                  is TransactionOutcome.Commit -> outcome.value
                  is TransactionOutcome.Rollback -> { rollback(); outcome.value }
              }
          }
      }
  ```
  Use `TransactionOutcome.Rollback` ONLY at the owning outer transaction boundary — never to emulate a nested savepoint.

### PostgreSQL Aborted Transaction State (`SQLSTATE 25P02`)
- Once ANY SQL statement raises an error in PostgreSQL without a prior `SAVEPOINT`, PostgreSQL aborts the entire transaction and rejects every subsequent statement with **`25P02 (current transaction is aborted, commands ignored until end of transaction block)`**.
- **NEVER `catch (ExposedSQLException)` and continue issuing queries in the same PostgreSQL transaction!**
- **Sound patterns:**
  1. **Preferred:** Prevent the error atomically in SQL (`insertIgnore`, `upsert` / `ON CONFLICT DO NOTHING / DO UPDATE`, conditional `UPDATE ... WHERE`, `MERGE`).
  2. **Rollback + Re-execute:** Catch the specific SQLSTATE (`23505`, `23503`, `23514`) **outside** the rolled-back transaction boundary and map to a typed domain error or follow-up read.
  3. **Bounded Explicit Savepoint:** For a single isolated fallback inside an active transaction, wrap that single step in an explicit `connection.setSavepoint(...)` / `rollback(sp)` / `releaseSavepoint(sp)` helper (rolling back AND releasing on failure, rethrowing `CancellationException`/`Error`). Never put savepoints inside loops.

---

## 4. Nested Transactions, Savepoints & Retry Traps

### Nested Transactions (`useNestedTransactions`)
- **`useNestedTransactions = false` (default & recommended):** A nested `transaction {}` / `suspendTransaction {}` reuses the outer transaction. Calling `rollback()` inside the nested block rolls back the **entire outer transaction**.
- **`useNestedTransactions = true`:** Each nested block shares the outer JDBC connection and creates a SQL `SAVEPOINT` (`commit()` is a no-op; `close()` releases the savepoint; `rollback()` rolls back to the savepoint and creates a replacement savepoint).
  - **PostgreSQL `SubtransSLRU` Cliff:** Exceeding **64** active/nested savepoints per transaction overflows PostgreSQL's per-backend subtransaction cache (`SubtransSLRU`), causing severe cluster-wide lock/I/O contention. NEVER enable `useNestedTransactions = true` globally or wrap per-item loops in savepoints.
- **Top-Level Isolation:** Use `inTopLevelTransaction(db, transactionIsolation, readOnly)` when you genuinely require a separate independent connection/transaction (beware pool self-deadlock if outer + inner check out 2 connections simultaneously when `active_txns >= maximumPoolSize`!).

### The `defaultMaxAttempts = 3` Retry Trap
- Exposed's built-in retry loop (`Transactions.kt`) retries on **ANY `SQLException`** (and in R2DBC, any `R2dbcException`), with `defaultMaxAttempts = 3`:
  - Retries non-transient constraint errors (`23505`, `23503`, `23514`) and syntax errors 3 times.
  - Repeats any Kotlin code / metrics / side effects inside the block on every attempt.
  - Uses blocking `Thread.sleep()` in sync `transaction {}` (swallowing `InterruptedException`) and cancellable `delay()` in `suspendTransaction {}`.
  - Logs retry delays and rollback failures only at `DEBUG` level (changed from `WARN` in 1.0.0).
- **Production Rule:** Set **`defaultMaxAttempts = 1`** in `DatabaseConfig`. For hot-row updates or `REPEATABLE READ`/`SERIALIZABLE` transactions, wrap the **entire idempotent transaction** in a narrow retry helper that retries ONLY PostgreSQL transient SQLSTATEs:
  - `40001` (`serialization_failure`)
  - `40P01` (`deadlock_detected`)
  - Optionally `55P03` (`lock_not_available`) on `NOWAIT` paths with bounded exponential backoff + jitter + max deadline budget.

---

## 5. Isolation Levels, Per-Transaction `SET LOCAL` & `ForUpdateOption`

### Isolation & Read-Only Snapshots
- Default: `Connection.TRANSACTION_READ_COMMITTED`.
- Multi-query consistent reads (reports, sync snapshots): open a dedicated outer `suspendTransaction(db = database, transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ, readOnly = true)`. An existing outer transaction **cannot** be upgraded mid-flight.
- `SERIALIZABLE` (PostgreSQL SSI): requires explicit `40001` retry handling AND read-only `DEFERRABLE` option where long snapshots would otherwise cause serialization failures.

### Per-Transaction PostgreSQL Guards (`SET LOCAL`)
- Apply narrow per-transaction overrides via `exec("SET LOCAL lock_timeout = '3s'")`, `SET LOCAL statement_timeout = '10s'`, `SET LOCAL plan_cache_mode = 'force_custom_plan'`, or `SET LOCAL synchronous_commit = 'off'` (only for explicitly non-critical telemetry/logs).
- `SET LOCAL` automatically reverts at `COMMIT`/`ROLLBACK` — safe with HikariCP and PgBouncer transaction pooling! **NEVER use session-level `SET` on pooled connections** (leaks to subsequent callers!).

### Row Locking (`ForUpdateOption.PostgreSQL`)
Import `org.jetbrains.exposed.v1.core.vendors.ForUpdateOption`:

| Lock Mode | PostgreSQL SQL | When to Use |
|---|---|---|
| `ForUpdateOption.PostgreSQL.ForNoKeyUpdate()` | `FOR NO KEY UPDATE` | **Default for row updates that do NOT modify PK/unique key columns.** Avoids blocking concurrent child-table FK `INSERT`/`UPDATE` (`FOR KEY SHARE`) checks! |
| `ForUpdateOption.PostgreSQL.ForUpdate()` | `FOR UPDATE` | Only when deleting the row or updating PK/unique key columns. |
| `ForUpdateOption.PostgreSQL.ForShare()` | `FOR SHARE` | Prevent concurrent updates/deletes while allowing other readers to lock shared. |
| `ForUpdateOption.PostgreSQL.ForKeyShare()` | `FOR KEY SHARE` | Weakest lock; blocks only delete/key-update. |
| `MODE.SKIP_LOCKED` | `... SKIP LOCKED` | Job/outbox queues & worker claims: `ForNoKeyUpdate(MODE.SKIP_LOCKED)` with `orderBy` + `limit(batchSize)`. |
| `MODE.NO_WAIT` | `... NOWAIT` | Fail fast (`SQLSTATE 55P03`) instead of waiting on a contended row. |
| `ofTables = arrayOf(TargetTable)` | `... OF target_table` | Mandatory on joined queries so PostgreSQL locks ONLY the target table (and does not fail on nullable outer-joined tables). |

- **Deadlock Prevention Law:** When locking multiple rows in one transaction, ALWAYS lock them in a **deterministic global order** (`orderBy(Table.id to SortOrder.ASC)` + `forUpdate(ForUpdateOption.PostgreSQL.ForNoKeyUpdate())`) before issuing updates.
- **Silent Drop Trap:** `Query.forUpdate(...)` silently drops the locking clause if `!db.supportsSelectForUpdate`! Verify generated SQL and real PostgreSQL tests.

---

## 6. Failure Traces

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Leaving `defaultMaxAttempts = 3` globally | Unique violation (`23505`) executes transaction body 3× -> 3× latency, duplicate metrics/side effects, silent DEBUG-only retry logs. | Set `defaultMaxAttempts = 1` in `DatabaseConfig`; retry explicitly ONLY on `40001`/`40P01` around idempotent transactions. |
| Running JDBC `suspendTransaction` on Ktor event loop or single-threaded `runBlocking {}` | Txn A holds row lock & suspends; Txn B blocks the lone dispatcher thread waiting on A's lock -> permanent deadlock (or Netty SSE starvation). | Always wrap JDBC `suspendTransaction` in `withContext(dbDispatcher)` (`Dispatchers.IO` or bounded pool `>= maximumPoolSize`). |
| Calling `async { repo1.load() }` + `async { repo2.load() }` inside one `suspendTransaction` | Concurrent coroutines race on one unsynchronized `JdbcTransaction` & `Connection` -> closed `ResultSet` / corrupted statement tracking. | Execute all operations on one transaction strictly sequentially. |
| Returning `AppResult.Error(...)` after an `UPDATE` inside `transaction {}` | Normal return triggers `commit()`, persisting half-baked state despite returning an error to the caller. | Validate before writing, or use `TransactionOutcome.Rollback` calling `rollback()` at the outer transaction boundary. |
| Catching `23505` inside a PostgreSQL txn and running a fallback `SELECT` | PostgreSQL aborts the txn on error -> fallback `SELECT` crashes with `25P02: current transaction is aborted`. | Use `insertIgnore`/`upsert`/`ON CONFLICT`, or handle the error after full rollback. |
| Opening `inTopLevelTransaction` inside an active `transaction` when pool is small | All `maximumPoolSize` outer transactions wait to check out a 2nd connection -> instant pool starvation deadlock (`connectionTimeout`). | Avoid nested independent connections; keep one connection per request or use a separate dedicated pool if truly required. |
| Using `SET statement_timeout = ...` (without `LOCAL`) inside a transaction | Setting sticks to the pooled JDBC connection and silently alters timeouts for unrelated future requests. | Always use `SET LOCAL ...` for per-transaction PostgreSQL GUC overrides. |
| Using `ForUpdate()` on a parent row when only non-key columns change | Blocks concurrent child-table FK `INSERT`/`UPDATE` checks (`FOR KEY SHARE`) -> unnecessary contention/deadlocks. | Use `ForUpdateOption.PostgreSQL.ForNoKeyUpdate()` and `ofTables` on joined queries. |
