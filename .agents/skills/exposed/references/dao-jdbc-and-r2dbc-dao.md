# Exposed 1.6.2 DAO: JDBC `exposed-dao` & Experimental `exposed-dao-r2dbc`

## 1. When to Use DSL vs. DAO

- **Default to DSL (`exposed-core` + `exposed-jdbc`/`exposed-r2dbc`):** Use DSL for narrow DTO projections, conditional/optimistic updates, bulk batches, upserts/`MERGE`, `FOR NO KEY UPDATE SKIP LOCKED`, high-throughput queries, and multi-instance services.
- **Use DAO only when:** Working with small, bounded aggregate graphs where unit-of-work dirty tracking genuinely simplifies mutations — and ALWAYS detach into immutable domain DTOs inside the transaction!
- **NEVER add `exposed-dao` merely for `IntIdTable`/`LongIdTable`/`UuidTable`/`EntityID`** — those live in `exposed-core`.
- **NEVER put `exposed-dao` and `exposed-dao-r2dbc` in the same source set** — identical simple class names (`Entity`, `EntityClass`, `EntityCache`, `Referrers`, `InnerTableLink`).

---

## 2. JDBC DAO (`exposed-dao`) — Cache, Flush & Lifecycle Internals

### Unit-of-Work & Deferred Flush Mechanics
- `Entity<ID>` tracks `_readValues`, `writeValues`, `referenceCache`, and `db`. Property setters write to `writeValues` and schedule deferred updates; `EntityClass.new {}` schedules deferred inserts in `EntityCache.inserts`.
- **Independent Update Scheduling (`1.5.0+`):** Updates are scheduled independently of bounded `EntityCache` eviction (`maxEntitiesToStoreInCachePerEntity`), preventing silent lost updates when an entity is evicted mid-transaction.
- **Implicit Insert Flush on `id.value`:** Accessing a DB-generated column (including `entity.id.value`, or assigning `child.parent = newParent` which reads `newParent.id.value`) **immediately triggers `flush()` (`INSERT`)**. If the transaction later rolls back, Kotlin references still hold the uncommitted generated ID!
- **`EntityCache.flush()` Execution Order:**
  1. Updates on tables referenced by inserted tables
  2. Inserts ordered by schema FK graph (partitioned by `writeValues` column-set equality & unresolved same-table refs — NOT an arbitrary cyclic-graph solver!)
  3. Remaining updates
  4. Referrer cache invalidation
  - Re-entrant `flush()` silently returns early (`flushingEntities` guard).
- **`refresh(flush = ...)` Trap:**
  - `refresh(flush = true)` flushes pending inserts/updates first, then reloads.
  - `refresh(flush = false)` **silently discards all pending `writeValues`** and reloads from DB (throws `EntityNotFoundException` on an unflushed new entity!).
- **Delete-Before-Flush Hazards (`1.6.0`–`1.6.1`):**
  - Deleting an unflushed new standalone entity removes its pending insert (`1.6.0+`).
  - Deleting an unflushed parent entity that is still referenced by another unflushed child entity remains a fragile flush/FK hazard — avoid create-link-delete churn within one unflushed batch; keep mutation order explicit or use DSL.
- **Memory Bound (`maxEntitiesToStoreInCachePerEntity`):** Defaults to `Int.MAX_VALUE` (**unbounded!**). On large JDBC DAO iterations, cap `EntityCache.maxEntitiesToStore` (or use DSL streaming + `fetchSize`) to prevent OOM!

### Relationships, `.reference()` vs `.references()` & Eager Loading
| Delegate | Direction & Meaning | Critical Caveat |
|---|---|---|
| `referencedOn` / `optionalReferencedOn` | Child -> Parent FK (`EntityID`) | Accessing lazily inside a loop causes `N+1` queries! |
| `backReferencedOn` / `optionalBackReferencedOn` | Parent -> Single Child (reverse 1:1) | **Does NOT enforce 1:1 in DB!** MUST add `.uniqueIndex()` on the child FK column! |
| `referrersOn` / `optionalReferrersOn` | Parent -> Children (1:N `SizedIterable`) | Lazy; materialize inside txn; eager-load with `with(...)`! |
| `via` | M:N join table | Composite PK required on join table to prevent duplicate links. |

- **`.reference()` vs `.references()` Caching (`1.6.0+`):** Reference caching only caches for exact `.reference()` columns; columns declared with `.references()` intentionally bypass the reference entity cache so stale cached entities are not reused.
- **Eager Loading (`with(...)`, `load(...)`, `warmUp*`):**
  - `Users.all().with(User::company, User::roles)` or `user.load(User::company)` batches `IN (...)` queries into `entityCache.referrers` to eliminate `N+1`.
  - Broad recursive `with(...)` graphs still issue multiple queries and materialize full entity graphs in RAM — prefer a narrow DSL `JOIN` + DTO projection for read endpoints!
- **DAO Cache vs. Direct DSL Writes Trap (CRITICAL):**
  - Direct DSL `Table.update` / `Table.deleteWhere` **NEVER invalidates `EntityCache` or `entityCache.referrers`**!
  - Mixing DAO reads and DSL writes on the same table inside one transaction serves stale entity properties and stale referrer collections. Pick DSL OR DAO for a given table within a unit of work (or call `flushCache()` + explicit `entity.refresh(flush = false)`).
- **`keepLoadedReferencesOutOfTransaction = false` (Keep Disabled!):**
  - Enabling `true` only preserves explicitly cached references; any uncached lazy property still crashes outside the transaction, and entities remain mutable & unsynchronized. **ALWAYS map to immutable domain DTOs inside the transaction!**
- **`ImmutableCachedEntityClass` Multi-Instance Hazard:**
  - `ImmutableCachedEntityClass` keeps a JVM-local global cache. Calling `EntityCache.invalidateGlobalCaches()` only clears the local JVM — **NEVER use `ImmutableCachedEntityClass` for mutable shared data in multi-instance (`N` Ktor nodes) deployments!**
- **`EntityHook.subscribe` Trap:**
  - Fires synchronously during flush/commit inside the DB transaction! **NEVER invoke HTTP, Redis, Kafka, or email inside `EntityHook`** (holds JDBC connection & fires even if commit later fails). Write a transactional outbox row instead.

---

## 3. Experimental R2DBC DAO (`exposed-dao-r2dbc`, `1.6.0+`)

Opt-in required: `@OptIn(ExperimentalR2dbcDaoApi::class)` (or module compiler opt-in `org.jetbrains.exposed.v1.dao.r2dbc.ExperimentalR2dbcDaoApi`). Package: `org.jetbrains.exposed.v1.dao.r2dbc.*`.

### Exact Behavioral Differences vs. JDBC DAO (DO NOT ASSUME PARITY!)

| Surface | JDBC DAO (`exposed-dao`) | R2DBC DAO (`exposed-dao-r2dbc`, `@ExperimentalR2dbcDaoApi`) |
|---|---|---|
| **Transaction import** | `org.jetbrains.exposed.v1.jdbc.transactions.transaction` / `suspendTransaction` | **`org.jetbrains.exposed.v1.r2dbc.transactions.suspendTransaction`** |
| **Entity creation** | `new {}` schedules insert; reading DB-generated `id.value` auto-flushes | **`new {}` schedules insert ONLY — reading unassigned DB-generated `id.value` THROWS!** Use **`newSuspend {}`** for immediate insert + generated ID, or batch `new {}` followed by `suspend fun flushCache()`! |
| **`referencedOn` / `optionalReferencedOn`** | `var broker by Broker referencedOn ...` (`client.broker`, `client.broker = x`) | **`val` accessor ONLY:** `val broker by Broker referencedOn ...`; read via suspending **`client.broker()`**, write via **`client.broker.set(x)`** (`var` fails compilation!). |
| **Collections (`all`, `find`, `referrersOn`, `via`)** | `SizedIterable<T> : Iterable<T>` | **`SizedIterable<T> : Flow<T>`** — `kotlinx.coroutines.flow.map` returns a **cold `Flow`**, NOT a `List`! Always collect (`.toList()`, `.single()`, `.firstOrNull()`) inside `suspendTransaction`! |
| **Cross-transaction reuse** | Auto-rebinds (still unsafe — map to DTOs) | **`detach()` REMOVED (`1.6.0`)!** Must call **`EntityClass.attach(entity, force = false)`** before modifying an entity from another transaction (throws `EntityNotFoundException` if deleted; `IllegalStateException` if current txn caches a dirty copy unless `force = true`). Better: map to DTOs + DSL updates! |
| **Unavailable features** | Full set | **NOT available:** `ImmutableEntityClass`, `ImmutableCachedEntityClass`, `view()`/`View`, `findWithCacheCondition()`, `testCache(predicate)` (only `testCache(entityId)`), `Entity.writeValues`, `EntityCache.maxEntitiesToStore` eviction (**unbounded cache!**), `invalidateGlobalCaches()`, `warmUpReferences(forUpdate = ...)`. |

---

## 4. Failure Traces

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Returning `UserEntity.all().toList()` from a transaction to a service/route | Entities escape transaction scope; reading any lazy relation or unloaded `text` throws `IllegalStateException: No transaction in context`. | Map every required field/relation to an immutable domain DTO inside the transaction. |
| Calling DSL `Users.update({ Users.id eq id }) { ... }` then reading `UserEntity.findById(id)` in same txn | `EntityCache` and `referrers` are NOT invalidated by DSL writes -> returns stale pre-update state silently! | Do not mix DSL writes and DAO reads on the same table in one txn; prefer DSL consistently. |
| Defining `val profile by Profile backReferencedOn Profiles.userId` without a DB `UNIQUE` index | Concurrent inserts create 2 profiles for 1 user -> breaks 1:1 invariant silently or crashes at read time. | Add `.uniqueIndex()` on `Profiles.userId` in Table & Flyway migration. |
| Calling `Client.new { name = "A" }.id.value` in `exposed-dao-r2dbc` | `new {}` is non-suspending and defers insert -> accessing unassigned DB-generated `id.value` throws! | Use `Client.newSuspend { name = "A" }` (or batch `new {}` then `flushCache()`). |
| Writing `val names = client.orders.map { it.name }` in R2DBC DAO with `flow.map` imported | Returns a **cold `Flow<String>`**, NOT a `List<String>`; transaction closes before caller collects -> crash! | Collect inside `suspendTransaction`: `client.orders.toList().map { it.name }`. |
| Using `ImmutableCachedEntityClass` across `N` Ktor instances for mutable lookup data | Node 1 updates DB and calls `invalidateGlobalCaches()`; Nodes 2..N serve stale cached entities forever! | Use DSL queries or a distributed cache with explicit TTL/invalidation, never JVM-local `ImmutableCachedEntityClass` for mutable shared data. |
| Triggering webhook/email delivery inside `EntityHook.subscribe` | Runs during flush inside DB transaction -> holds JDBC connection across network I/O and fires even if `commit()` rolls back! | Insert a transactional outbox row in the same transaction; deliver asynchronously after commit. |
| Looping over 100k rows with `exposed-dao-r2dbc` (or JDBC DAO with default `Int.MAX_VALUE` cache) | R2DBC `EntityCache` has NO eviction; JDBC default cache is unbounded -> heap OOM! | Use DSL queries with keyset pagination or bounded `fetchSize` for bulk processing. |
