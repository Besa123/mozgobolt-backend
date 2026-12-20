# Locking Architecture & Concurrency Primitives

## 1. Relation-Level Locks & Fast-Path Boundaries

### Heavyweight Pool & Fast-Path Locking
- Global heavyweight lock table is sized by `max_locks_per_transaction` (`64`) × `max_connections` (`100`) (shared pool, not a hard per-txn cap).
- **Fast-Path Optimization:** Each backend holds up to **16 weak relation locks** (`< ShareUpdateExclusiveLock`) locally in `PGPROC` (`pg_locks.fastpath = true`), avoiding `LWLock:LockManager` contention. Queries touching **`> 16` partitions** spill out of Fast-Path into the global lock hash table — keep runtime partition pruning `<= 16` partitions!

### Exact Relation-Level Lock Compatibility Matrix (`X` = conflict)

| Lock Mode | AS | RS | RE | SUE | S | SRE | E | AE | Acquired By |
|---|---|---|---|---|---|---|---|---|---|
| **ACCESS SHARE (AS)** | . | . | . | . | . | . | . | **X** | `SELECT` |
| **ROW SHARE (RS)** | . | . | . | . | . | . | **X** | **X** | `SELECT ... FOR UPDATE / NO KEY UPDATE / SHARE / KEY SHARE` |
| **ROW EXCLUSIVE (RE)** | . | . | . | . | **X** | **X** | **X** | **X** | `INSERT`, `UPDATE`, `DELETE` (on table **and all indexes**) |
| **SHARE UPDATE EXCLUSIVE (SUE)** | . | . | . | **X** | **X** | **X** | **X** | **X** | `VACUUM` (non-FULL), `ANALYZE`, `CREATE INDEX CONCURRENTLY`, `VALIDATE CONSTRAINT`, some `ALTER TABLE` |
| **SHARE (S)** | . | . | **X** | **X** | . | **X** | **X** | **X** | `CREATE INDEX` (non-concurrent — blocks all DML!) |
| **SHARE ROW EXCLUSIVE (SRE)** | . | . | **X** | **X** | **X** | **X** | **X** | **X** | `CREATE TRIGGER`, some `ALTER TABLE` (e.g., `ADD FOREIGN KEY`) |
| **EXCLUSIVE (E)** | . | **X** | **X** | **X** | **X** | **X** | **X** | **X** | `REFRESH MATERIALIZED VIEW CONCURRENTLY` |
| **ACCESS EXCLUSIVE (AE)** | **X** | **X** | **X** | **X** | **X** | **X** | **X** | **X** | `DROP`, `TRUNCATE`, `VACUUM FULL`, `LOCK TABLE`, `REFRESH MAT. VIEW`, most `ALTER TABLE` |

---

## 2. Row-Level Locks, MultiXacts, Queue Collapse & Deadlocks

### Zero-RAM Tuple-Header Design & Exact Compatibility Matrix
Row locks live in heap tuple headers (`xmax` + `t_infomask`/`t_infomask2`) — **zero RAM limit, zero lock escalation** (only *waiting* sessions allocate heavyweight `tuple` + `transactionid` locks).

| Mode | KEY SHARE | SHARE | NO KEY UPDATE | UPDATE | Acquired By |
|---|---|---|---|---|---|
| **FOR KEY SHARE** | . | . | . | **X** | FK referential integrity checks; `SELECT ... FOR KEY SHARE` |
| **FOR SHARE** | . | . | **X** | **X** | `SELECT ... FOR SHARE` |
| **FOR NO KEY UPDATE** | . | **X** | **X** | **X** | `UPDATE` not changing unique/PK columns; `SELECT ... FOR NO KEY UPDATE` |
| **FOR UPDATE** | **X** | **X** | **X** | **X** | `DELETE`, `UPDATE` modifying unique/PK columns, `SELECT ... FOR UPDATE` |

- **FK Compatibility Win:** Regular `UPDATE`s not modifying key columns automatically take `FOR NO KEY UPDATE`, which is **compatible with FK `FOR KEY SHARE`** — never gratuitously issue `SELECT ... FOR UPDATE` on parent rows when only non-key columns will change (use `FOR NO KEY UPDATE`).
- **MultiXactId (`pg_multixact`):** Allocated whenever `>= 2` transactions concurrently hold compatible row locks on the same tuple (`HEAP_XMAX_IS_MULTI`). Separate 32-bit ID space that can **wrap around** -> requires `xmax` freezing (`vacuum_multixact_freeze_*`, `vacuum_multixact_failsafe_age`). Inspect live locks with `pgrowlocks('table')`.

### Concurrency Pathologies & Patterns
1. **Read Committed Hot-Row Queue Collapse & Append-Only Counter Fix:** Waiters serialize via a heavyweight `tuple` lock on `(rel, page, lp)` before sleeping on `transactionid(xmax)`. Under `READ COMMITTED`, when holder T1 **commits**, T2 updates the new version and drops the old `tuple` lock; T3..TN wake up, see the stale version, bypass `tuple` locking on retry, and **all sleep directly on `transactionid(T2)`** -> FIFO collapses into a thundering-herd race and starvation! Under `RR`/`SSI`, concurrent writers abort with `40001`.
   - **Sound Fix (Append-Only + Async Rollup):** Replace hot-row `UPDATE`s with lock-free append-only `INSERT` event rows (and never add `UNIQUE(..., timestamptz)` — microsecond resolution collides with `23505` under parallel workers!). Roll up asynchronously via `REFRESH MATERIALIZED VIEW CONCURRENTLY` or a `DELETE ... FOR UPDATE SKIP LOCKED LIMIT N` -> **pre-aggregate by conflict key (`GROUP BY`)** -> `INSERT ... ON CONFLICT DO UPDATE` drain worker.
   - **Ban Synchronous Counter Triggers & TOCTOU Upserts:** Never attach `AFTER INSERT FOR EACH ROW` triggers updating a shared daily/entity counter row (re-introduces hot-row lock serialization!). Never write `UPDATE ...; IF NOT FOUND THEN INSERT ...` (races into `23505`) — use atomic `INSERT ... ON CONFLICT DO UPDATE`.
2. **`MERGE` Concurrency vs. `INSERT ... ON CONFLICT`:** Unlike `INSERT ... ON CONFLICT` (which uses speculative insertion), PG 15–17 `MERGE` does **not** atomically protect concurrent `WHEN NOT MATCHED` inserts. Two concurrent `MERGE` transactions targeting the same nonexistent key under `READ COMMITTED` race into `23505 unique_violation`. Use `INSERT ... ON CONFLICT` for concurrent OLTP upserts; reserve `MERGE` for serialized/single-writer batch syncs or handle `23505` retries.
3. **`SHARE ROW EXCLUSIVE` & `TRUNCATE` Lock Warnings:** `LOCK TABLE t IN SHARE ROW EXCLUSIVE MODE` is NOT purely cooperative — it conflicts with `ROW EXCLUSIVE` (blocking **all** concurrent `INSERT`/`UPDATE`/`DELETE`) and `SUE` (`VACUUM`, `CREATE INDEX CONCURRENTLY`). `TRUNCATE` is transactional DDL taking `ACCESS EXCLUSIVE` (blocks all reads/writes and skips `ON DELETE` row triggers).
4. **`FOR SHARE` Writer Starvation:** Incoming `FOR SHARE` requesters are compatible with an existing `FOR SHARE` holder, skip the `tuple` lock queue, jump ahead of waiting `UPDATE`s into a growing `MultiXactId`, and starve writers indefinitely while burning 32-bit MultiXacts. **Ban `SELECT ... FOR SHARE` in high-concurrency OLTP.**
5. **`NOWAIT` & `SKIP LOCKED`:**
   - `UPDATE`/`DELETE` lack native `NOWAIT` -> guard fail-fast mutations with `SELECT ... FOR NO KEY UPDATE NOWAIT` (`55P03`).
   - Build lock-free parallel job/outbox consumers with `SELECT id FROM jobs WHERE state = 'PENDING' ORDER BY id FOR UPDATE SKIP LOCKED LIMIT N` (durable PG queue — **never** abuse Kubernetes `ConfigMap`/`etcd` annotations as work queues).
6. **Deadlocks (`deadlock_timeout = 1s`, `SQLSTATE 40P01`):**
   - **Global Lock-Manager Freeze:** Running `CheckDeadLock` after `deadlock_timeout` **halts all heavyweight lock processing cluster-wide** while scanning the wait-for graph! Keep `deadlock_timeout >= 1s` (never lower aggressively).
   - **Single-Statement Batch `UPDATE` Deadlock Trap:** `UPDATE` locks rows **one-by-one in physical scan order**, NOT atomically! Two concurrent `UPDATE`s touching overlapping rows via opposite plans (`Seq Scan` vs. `Index Scan DESC`) **will deadlock**.
   - **Fix:** Pre-lock multi-row mutation sets in deterministic canonical order via `SELECT id FROM tbl WHERE ... ORDER BY id ASC FOR NO KEY UPDATE`, AND implement bounded idempotent retry loops on `40P01` and `40001`.
7. **Statutory Gapless Numbering & Transaction Chaining:**
   - When law mandates gapless invoice numbering across N app instances, **never** use `LOCK TABLE ... IN ACCESS EXCLUSIVE MODE` + `max(id)+1` — use a 1-row watermark CTE (`WITH x AS (UPDATE t_watermark SET id = id + 1 RETURNING *) INSERT INTO ...`) at the **end** of the committing transaction.
   - Use `COMMIT AND CHAIN` / `ROLLBACK AND CHAIN` to preserve `READ ONLY`/isolation across chained batches without extra round-trips.
8. **`LISTEN` / `NOTIFY` Concurrency Contracts & Hard Limits:**
   - **Commit-transactional & fire-and-forget:** Delivered only on `COMMIT` (8,000 B text payload cap — offload larger payloads to object storage via **Claim Check** URI), with **zero offline persistence or replay** — **NEVER** use `LISTEN`/`NOTIFY` as a durable job queue or replication bus (persist to a transactional outbox table and use `pg_notify` strictly as a wake-up nudge).
   - **Intra-transaction deduplication trap:** Multiple notifications with identical `(channel, payload)` inside one transaction may be collapsed into **1** delivery -> include a unique event ID or aggregate per statement via transition tables (`REFERENCING NEW TABLE`).
   - **Rebuildable cache boot order:** Always (1) `LISTEN` first -> (2) query snapshot from source of truth -> (3) drain notifications, **ignoring events with `id <= snapshot_max_id`** so commits landing between Steps 1 and 2 are not double-counted!
   - **Pooling & global queue limits:** `LISTEN` is session state -> **incompatible with PgBouncer transaction pooling** (use a dedicated `session`-mode or direct connection; in `pgjdbc`, `PGConnection.getNotifications(timeout)` is polling-only and blocks statements on that connection). High-volume `NOTIFY` contends on commit-time `AsyncQueueLock` and the shared `pg_notify` SLRU queue (a stalled listener in an open transaction can stall queue truncation and fail producers).

---

## 3. Miscellaneous Locks, Timeouts & Memory Locks (Spinlocks / LWLocks)

- **Relation Extension Locks (`locktype = 'extend'`):** Serializes appending new pages (released immediately, cannot deadlock). Heap extends up to 512 pages at once proportional to waiters, **but B-tree indexes extend 1 page at a time**. Waiting `> deadlock_timeout` on `extend` during massive parallel inserts **still triggers repeated global `CheckDeadLock` freezes** -> partition high-ingest tables and batch multi-row `INSERT`/`COPY`.
- **GIN Page Lock (`locktype = 'page'`):** Exclusively locks GIN metapage during `fastupdate` pending-list flush (released immediately).
- **Advisory Locks (`locktype = 'advisory'`):**
  - Default `pg_advisory_lock(...)` is **session-scoped** -> **LEAKS PERMANENTLY under PgBouncer transaction pooling** (unlock runs on a different backend!).
  - **Mandatory rule:** Always use **`pg_advisory_xact_lock*`** (auto-released on `COMMIT`/`ROLLBACK`) with 64-bit `hashtextextended(key, seed)` or explicit two-int `(namespace_int4, key_int4)` (never 32-bit `hashtext` alone due to birthday collisions).
- **SSI Predicate Locks (`SIReadLock`):** Non-blocking rw-antidependency trackers retained past commit; supported on B-tree, Hash, GiST, GIN (unsupported AMs or `Seq Scan` lock the entire relation). Pool = `max_pred_locks_per_transaction (64) * max_connections`. Escalates `tuple -> page` (`> max_pred_locks_per_page = 2`) and `page -> relation` (`> max_pred_locks_per_relation = -2` = `32` pages) -> false-positive `40001` aborts. Mark readers `READ ONLY [DEFERRABLE]` and ensure indexed access paths.
- **Immediate vs. `DEFERRABLE` Constraints:** Keep constraints immediate (`NOT DEFERRABLE`) by default — deferring a constraint leaves the database in a contradictory intermediate state visible to subsequent statements inside the *same* transaction (risking wrong answers before `COMMIT`) and queues pending trigger events in backend RAM (OOM risk on bulk loads). Reserve `DEFERRABLE INITIALLY DEFERRED` strictly for cyclic FK inserts or PG's row-by-row `UNIQUE` shift updates (`UPDATE t SET pos = pos + 1`), and run `SET CONSTRAINTS ... IMMEDIATE` before dependent reads. Note PG distinction: `NO ACTION` (default) is deferrable; `RESTRICT` is ALWAYS immediate.
- **Timeouts & Blocker Termination:**
  - Distinguish `lock_timeout` (lock wait, `55P03`), `statement_timeout` (statement runtime, `57014`), and **PG 17 `transaction_timeout`** (total open transaction duration; **`old_snapshot_threshold` was removed in PG 17**!).
  - When terminating blockers (`pg_blocking_pids(pid)` + `pg_locks.waitstart`), try `pg_cancel_backend(pid)` (`SIGINT`) before `pg_terminate_backend(pid, timeout_ms)` (`SIGTERM`), **never `kill -9`**, and **ALWAYS exclude `pid <> pg_backend_pid() AND backend_type = 'client backend'`**!
- **Inventory / Booking Concurrency & Financial Precision Matrix:**
  - Model date-bounded inventory as one row per `(entity_id, subtype_id, date)` queried over **half-open `[start_date, end_date)`** (`date >= $start AND date < $end`, never `BETWEEN` which double-counts the checkout date!). Enforce request deduplication via a DB **`UNIQUE` / PK `idempotency_key`**.
  - Choose concurrency control by contention profile: **`SELECT ... ORDER BY pk ASC FOR NO KEY UPDATE`** (pessimistic; best under heavy contention on hot inventory), **`version` CAS OCC** (`UPDATE ... SET ..., agg_version = agg_version + 1 WHERE id = $1 AND agg_version = $2 RETURNING agg_version`, `0` rows -> conflict; best under low contention), paired with defensive DB **`CHECK` constraints** (e.g., `CHECK (total_reserved <= floor(total_inventory * 1.1))` for bounded overbooking).
- **Storage-Layer Fencing Tokens (Closing Leader/Lease TOCTOU):** Checking an `etcd`/lease lock only on the worker side leaves a GC-pause/partition TOCTOU gap where a stale leader overwrites the new leader's row. Pass a monotonic fencing token into every conditional write:
  - *Multi-write lease epoch:* `UPDATE ... SET val = $2, current_fencing_token = $1 WHERE id = $3 AND current_fencing_token <= $1` (accepts repeated writes from current owner, rejects strictly older epochs).
  - *Single-shot transition:* use strict `< $1` to reject duplicate/replayed epoch writes as well.
- **Transactional Outbox, Commit-Ordered Checkpointing, Inbox & Integration Tables:**
  - **Avoid `Shared Database` multi-app coupling:** Multiple apps mutating one DB invite cross-app lock/deadlock contention, direct writes bypassing domain rules, and fragile triggers. For owned PG 14–18 databases, commit domain state + **`outbox`** row in one local ACID transaction, then relay via **`pgoutput` WAL/CDC** (`max_slot_wal_keep_size` + PG 18 `idle_replication_slot_timeout`) or `FOR UPDATE SKIP LOCKED` polling. Purge relayed rows via **retention-batched / partition-drop cleanup** (avoid immediate high-churn per-row `DELETE`s).
  - **Commit-ordered checkpointing hazard:** Polling `WHERE id > $last` on write-time `BIGSERIAL`, `TIMESTAMPTZ`, or SQL Server `rowversion` **silently skips out-of-order commits** (smaller ID written earlier, committed later!). On PG 14–18 use **`pgoutput`**, **`tx_id xid8` (`DEFAULT pg_current_xact_id()`) bounded by `tx_id >= $prev_xmin AND tx_id < pg_snapshot_xmin(pg_current_snapshot())`**, or status-based **`FOR UPDATE SKIP LOCKED`** (on SQL Server: `MIN_ACTIVE_ROWVERSION()`).
  - **Durable integration tables:** Persist **`Inbox`** deduplication rows (`INSERT INTO inbox (message_id) VALUES ($1) ON CONFLICT DO NOTHING` keyed on dedicated `message_id`, **never** business refs like `order_number`), **`Process Manager`** instance state, and **`Message Store`** archives with automated TTL batch/partition purging.
  - Never represent money with IEEE-754 `float`/`double` — store exact fixed-scale **`NUMERIC`** or integer minor units (with decimal string wire encoding) and enforce the append-only double-entry ledger invariant (`sum == 0`, see [schema-security-ledgers-and-integrity.md](./schema-security-ledgers-and-integrity.md)).
- **Spinlocks & LWLocks:**
  - Spinlocks: busy-wait atomic TAS, **uninstrumented** (invisible in `pg_stat_activity`).
  - LWLocks: shared/exclusive, **no fair FIFO queue**, instrumented (`wait_event_type = 'LWLock'`). Key hotspots: `BufferMapping` (128 tranches), `BufferContent`, `WALWrite` (1 lock — slow WAL disk `IO:WALWrite` directly cascades into `LWLock:WALWrite` queues across all writers!), `WALInsert` (8 locks), `LockManager` (Fast-Path overflow `> 16` partitions).
  - **Observability rule:** `pg_stat_activity.wait_event IS NULL` means **unaccounted (CPU OR uninstrumented spinlock/syscall)** — never assume 100% pure CPU! Enable `log_lock_waits = on`, inspect blockers with `pg_blocking_pids(pid)`, and sample bottlenecks with ASH (`pg_wait_sampling`, 10ms period).

---

## 4. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Two single-statement batch `UPDATE`s without canonical pre-locking | Session A scans `1->2->3`; Session B scans `3->2` -> row-by-row locking deadlocks -> global lock freeze at 1s -> `40P01` victim abort. | Pre-lock via `SELECT ... ORDER BY pk ASC FOR NO KEY UPDATE`; retry `40P01` idempotently. |
| Hot single-row counter under `READ COMMITTED` | Commit of T1 collapses `tuple` lock FIFO queue -> all waiting backends pile onto `transactionid(T2)` -> thundering herd & starvation. | Shard/stripe counters (append-only delta rows + periodic `SKIP LOCKED` rollup). |
| Using `SELECT ... FOR SHARE` on busy OLTP rows | New `FOR SHARE` callers bypass `tuple` queue ahead of waiting `UPDATE` -> writer starvation + 32-bit `MultiXactId` burn. | Remove `FOR SHARE`; rely on MVCC / `REPEATABLE READ` / optimistic versioning. |
| Concurrent OLTP upserts via `MERGE` (PG 15–17) | `MERGE` lacks speculative insertion -> two concurrent `WHEN NOT MATCHED` transactions race into `23505 unique_violation`. | Use `INSERT ... ON CONFLICT DO UPDATE`; reserve `MERGE` for serialized batches or retry `23505`. |
| Session `pg_advisory_lock(hashtext(k))` behind PgBouncer | Lock survives `COMMIT`; `pg_advisory_unlock` runs on a different pooled backend (returns `false`) -> orphaned permanent lock + 32-bit hash collision risk. | Use `pg_advisory_xact_lock*` with `hashtextextended(k, seed)` or `(ns_int4, key_int4)`. |
| Unpruned queries hitting `> 16` partitions concurrently | Exceeds 16-slot per-backend Fast-Path array -> spills into global lock table -> severe `LWLock:LockManager` contention across cores. | Enforce partition-key predicates so runtime pruning touches `<= 16` partitions (or coalesce partition granularity). |
| Using `LISTEN`/`NOTIFY` as a durable job queue or over PgBouncer txn pooling | Dropped on disconnect/restart, identical intra-txn payloads collapsed, session state lost across pooled backends, stalled listener blocks `pg_notify` SLRU. | Persist to transactional outbox table; use `pg_notify` strictly as an ephemeral wake-up nudge on a dedicated session connection (`LISTEN` -> snapshot+watermark -> drain). |
