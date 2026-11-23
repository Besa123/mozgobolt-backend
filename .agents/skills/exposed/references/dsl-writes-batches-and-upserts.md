# Exposed 1.6.2 DSL Writes, `RETURNING`, Batches, Upserts & `MERGE`

## 1. Execution Timing — Eager vs. Lazy Writes (CRITICAL)

| Operation | Execution Timing | Return Type | Critical Invariant |
|---|---|---|---|
| `insert`, `insertAndGetId`, `insertIgnore`, `insertIgnoreAndGetId`, `insertSelect` | **Eager** | `InsertStatement` / `EntityID<T>` / `Int` | Executes immediately inside the active transaction. |
| `update`, `deleteWhere`, `deleteIgnoreWhere` | **Eager** | `Int` (affected rows) | Executes immediately; check affected count for optimistic locking / conditional transitions! |
| `batchInsert`, `batchUpsert`, `batchReplace` | **Eager** | `List<ResultRow>` | Executes immediately; chunk large collections! |
| `upsert`, `replace`, `mergeFrom` | **Eager** | `InsertStatement` / `UpsertStatement` / `Int` | Executes immediately; dialect-specific SQL! |
| **`insertReturning`, `updateReturning`, `deleteReturning`, `upsertReturning`** | **LAZY (TRAP!)** | JDBC: `ReturningBlockingExecutable : Iterable<ResultRow>`<br>R2DBC: `ReturningSuspendExecutable : Flow<ResultRow>` | **Not iterating/collecting NEVER executes the SQL write!** Iterating/collecting **twice executes the write TWICE** (`iterator()`/`collect()` runs `execQuery(this)` each time!). Consume **EXACTLY ONCE inside the transaction** (`.single()`, `.singleOrNull()`, `.toList()`). |

---

## 2. Standard Writes & PostgreSQL HOT Protection

### Partial-Column `update` (Preserve PostgreSQL HOT!)
- Assign **ONLY mutated columns** inside `Table.update({ ... }) { it[col] = newVal }`.
- Rewriting unchanged indexed columns defeats PostgreSQL HOT (Heap-Only Tuple) updates, causing unnecessary writes to **every index** on the table and accelerating table/index bloat!
- **Atomic Conditional Writes (Optimistic Concurrency & State Machines):**
  ```kotlin
  val updated = Orders.update({
      (Orders.id eq orderId) and (Orders.version eq expectedVersion) and (Orders.status eq OrderStatus.PENDING)
  }) {
      it[status] = OrderStatus.PAID
      it[version] = expectedVersion + 1
      it[updatedAt] = now
  }
  if (updated == 0) return AppResult.Error(ConflictError)
  ```
  Never read-check-then-update without encoding the precondition (`version`, `status`, `companyId`, `balance >= amount`) in the `WHERE` predicate (or holding `ForNoKeyUpdate`).

### `deleteWhere` & `RETURNING`
- Always pass an explicit scoped `where` predicate (`Table.deleteWhere { (Table.id eq id) and (Table.companyId eq companyId) }`) — never delete by ID without ownership scope unless authorized at the boundary.
- Prefer `updateReturning(listOf(Table.id, Table.version)) { ... }.singleOrNull()` or `deleteReturning(listOf(Table.id)) { ... }.toList()` on PostgreSQL when you need the post-mutation state atomically without a second `SELECT` round trip (eliminating Read Committed snapshot drift).

---

## 3. `batchInsert` — Multi-Row `VALUES`, Defaults & the 65,535 Param Ceiling

Signature (JDBC & R2DBC):
```kotlin
Table.batchInsert(
    data = items,
    ignore = false,
    shouldReturnGeneratedValues = true,
    useMultiRowValues = false, // 1.5.0+: emits single multi-row INSERT INTO ... VALUES (...), (...)
) { item ->
    this[Table.colA] = item.a
    this[Table.colB] = item.b
}
```

### Exact 1.6.2 Mechanics & Traps
1. **PostgreSQL 65,535 Bind-Parameter Limit:**
   - PostgreSQL's Extended Query protocol encodes bind-parameter count as an unsigned 16-bit integer (**max 65,535 parameters per statement**).
   - With `useMultiRowValues = true` (available across all drivers since 1.5.0), inserting `N` rows with `C` columns binds `N * C` parameters in one statement -> exceeding 65,535 throws `PSQLException: Tried to send an out-of-range integer as a 2-byte value`!
   - **Rule:** ALWAYS chunk large batches cleanly: `items.chunked(minOf(1_000, 60_000 / columnsPerRow))`.
   - With driver batching (`useMultiRowValues = false`), enable `pgjdbc` `reWriteBatchedInserts=true` (which automatically caps multi-row rewrite chunks at `min(65535 / paramsPerRow, 32768)` rounded down to a power of two).
2. **`shouldReturnGeneratedValues` Cost & Driver Compatibility:**
   - Defaults to `true` (fetches generated keys back for every row). Set **`shouldReturnGeneratedValues = false`** on high-volume telemetry/outbox/log batch inserts when generated IDs are not needed!
   - On R2DBC with `useMultiRowValues = true`, verify the target driver supports returning multiple generated keys before keeping `shouldReturnGeneratedValues = true`.
3. **1.5.0–1.6.0 Fixes Verified in 1.6.2:**
   - **Defaults Binding (`1.6.0`):** `BatchInsertStatement` binds column defaults for rows omitting a defaultable column (nullable, `clientDefault`, or `databaseGenerated`), whereas omitting a **non-defaultable** column inconsistently across rows throws `BatchDataInconsistentException`.
   - **Returned Rows (`1.5.0`):** `batchInsert(ignore = true)` returns **ONLY the rows actually inserted** (not skipped conflict rows).
4. **Empty Collection Guard:** `batchInsert(emptyList())` is a safe no-op returning `emptyList()`, but still avoid opening an unnecessary DB transaction if the input list is empty.

---

## 4. `upsert`, `batchUpsert`, `replace` & `mergeFrom`

### `upsert` / `batchUpsert` / `upsertReturning` (PostgreSQL `ON CONFLICT`)
- Always specify the exact conflict target `keys` matching an existing PostgreSQL `UNIQUE` constraint/index (`Table.upsert(keys = arrayOf(Table.tenantId, Table.externalId), onUpdateExclude = listOf(Table.id, Table.createdAt), where = { ... }) { ... }`).
- **Partial Unique Index Target Caveat:** If the PostgreSQL conflict target is a **partial unique index** (`WHERE deleted_at IS NULL`), Exposed's standard `upsert(keys = ...)` may not emit the conflict index predicate (`ON CONFLICT (cols) WHERE ...`) — verify generated SQL in a real PostgreSQL test or use parameterized `exec` / custom statement when targeting partial unique indexes!
- **Generated-ID Trap on `upsert`:** Both JDBC and R2DBC document that auto-generated IDs on `UpsertStatement` may be missing/inaccurate when the conflict resolves to an **`UPDATE`** rather than an `INSERT`. On PostgreSQL, use **`upsertReturning(returning = listOf(Table.id, ...)) { ... }.single()`** (consumed once!) to get the authoritative surviving row ID atomically.
- **PostgreSQL `ON CONFLICT DO UPDATE` Multi-Row Constraint:** A single `batchUpsert` (`INSERT ... VALUES ... ON CONFLICT DO UPDATE`) CANNOT update the **same target key twice within one statement** — PostgreSQL throws **`21000: ON CONFLICT DO UPDATE command cannot affect row a second time`**! Deduplicate the input batch by conflict key in Kotlin before calling `batchUpsert`!
- **`onUpdate` & Empty-Lambda Trap (Verified 1.6.2):**
  ```kotlin
  Products.upsert(
      Products.sku,
      onUpdate = { u -> u[Products.quantity] = Products.quantity + insertValue(Products.quantity) },
  ) {
      it[sku] = incomingSku
      it[quantity] = incomingQuantity
  }
  ```
  `insertValue(...)` reads the incoming row (`EXCLUDED.*`); `Products.quantity` reads the existing row. **CRITICAL:** An empty `onUpdate = {}` does **NOT** mean `DO NOTHING` — Exposed 1.6 falls back to default update expressions! Use `insertIgnore` for a true conflict no-op. Note: `batchUpsert` does **NOT** expose `useMultiRowValues`.

### Joined `UPDATE` / `DELETE` & `mergeFrom` (Verified 1.6.2)
```kotlin
(Orders innerJoin Customers).update(where = { Customers.suspended eq true }) { it[Orders.status] = "HOLD" }
(Orders innerJoin Customers).delete(targetTable = Orders) { Customers.archivedAt.isNotNull() }

Target.mergeFrom(source = Staging, on = { Target.externalId eq Staging.externalId }) {
    whenMatchedUpdate { it[Target.amount] = Staging.amount }
    whenNotMatchedInsert { it[Target.externalId] = Staging.externalId; it[Target.amount] = Staging.amount }
}
```

### NEVER Use `replace` as an Update or Upsert!
- `Table.replace { ... }` / `batchReplace` emits `REPLACE INTO` (MySQL/SQLite) or `DELETE` + `INSERT` semantics — it **deletes the existing row first**, firing `ON DELETE CASCADE` (wiping child tables!), failing `ON DELETE RESTRICT` FKs, and resetting omitted columns/defaults/sequences!
- **Always use `upsert` / `upsertReturning` / `mergeFrom` instead of `replace`.**

### `mergeFrom` (SQL `MERGE`, PostgreSQL 15+)
- `TargetTable.mergeFrom(SourceTable, on = { ... }) { whenMatchedUpdate(...) ; whenNotMatchedInsert(...) ; whenMatchedDelete(...) }`.
- **PostgreSQL Concurrency Hazard:** Unlike `INSERT ... ON CONFLICT`, PostgreSQL `MERGE` is **NOT immune to concurrent `INSERT` unique-violation races** (`23505`) on `WHEN NOT MATCHED THEN INSERT` under `READ COMMITTED`! Prefer `upsert` (`ON CONFLICT`) for concurrent single-key idempotent writes; if using `MERGE` under concurrency, wrap the transaction in an explicit `23505`/`40001` retry boundary.

---

## 5. Idempotent Mutations & Transactional Outbox Pattern

- **Atomic Outbox + Domain Write:** Write the domain state mutation AND its corresponding `outbox` / `sync_events` row inside the **exact same `TransactionalRunner.transactional { }` block**:
  1. Domain `insert`/`update`/`upsert`
  2. `SyncEventsTable.insert { ... }` / `OutboxTable.insert { ... }`
  3. Commit atomically -> background worker claims rows using `ForUpdateOption.PostgreSQL.ForNoKeyUpdate(MODE.SKIP_LOCKED)` + `limit(batchSize)` and delivers idempotently to external systems (email, push, Redis/Valkey, webhooks).
- **Idempotency Keys:** Store `Idempotency-Key` records in PostgreSQL with a `UNIQUE (scope, key)` constraint using `insertIgnore` / `ON CONFLICT DO NOTHING` inside the transaction rather than read-then-insert checks.

---

## 6. Failure Traces

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Writing `Orders.insertReturning { ... }` without iterating, OR checking `if (res.any()) res.map { ... }` | Lazy `ReturningBlockingExecutable`/`ReturningSuspendExecutable`: 0 iterations executes NO SQL; 2 iterations executes `execQuery(this)` TWICE (duplicate row or `23505`)! | Materialize **once** inside the transaction: `val inserted = Orders.insertReturning { ... }.single()`. |
| `batchInsert(20_000_items, useMultiRowValues = true)` with 6 columns/row | `120,000` bind parameters exceed PostgreSQL Extended Query limit (`65,535`) -> runtime `PSQLException`. | Chunk input batches (`chunked(minOf(1_000, 60_000 / colsPerRow))`) and set `shouldReturnGeneratedValues = false` when IDs aren't needed. |
| Calling `batchUpsert` with duplicate conflict keys in the same input list on PostgreSQL | PostgreSQL rejects updating the same conflict row twice in one `INSERT ... ON CONFLICT DO UPDATE` with `SQLSTATE 21000`. | Deduplicate input items by conflict key (keeping latest/merged value) in Kotlin before calling `batchUpsert`. |
| Using `Table.replace { ... }` to update a parent entity | Executes `DELETE` + `INSERT` -> triggers `ON DELETE CASCADE` destroying child rows (or throws FK violation) and resets defaults! | Use `upsert` / `upsertReturning` (with `onUpdateExclude` for immutable columns like `createdAt`). |
| Updating every column of a table on every `Table.update` call | Touches unchanged indexed columns -> defeats PostgreSQL HOT updates -> writes new entries into EVERY index on every update! | Assign ONLY actually-changed columns inside `Table.update { ... }`. |
| Using `Table.mergeFrom` under concurrent inserts without retry | PostgreSQL `MERGE` `WHEN NOT MATCHED THEN INSERT` races under `READ COMMITTED` and throws `23505 unique_violation`. | Use `upsert` (`ON CONFLICT`) for concurrent upserts, or retry `23505`/`40001` around an idempotent transaction. |
| Relying on `upsert()[Table.id]` when the conflict branch performs an `UPDATE` | Auto-generated ID may not reflect the existing updated row reliably across drivers. | Use `upsertReturning(listOf(Table.id)) { ... }.single()` on PostgreSQL. |
