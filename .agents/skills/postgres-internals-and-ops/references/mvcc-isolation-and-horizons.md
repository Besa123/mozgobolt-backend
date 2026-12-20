# MVCC, Isolation Levels, Storage Layout & Horizons

## 1. Physical Data Organization, Forks & Alignment

### Cluster, Files, Segments & Forks
- **Relation files:** `<tablespace>/<db_oid>/<relfilenode>[_<fork>][.<segno>]`; split at **1 GB** segments; uniform **8 KB (8,192 B)** pages cluster-wide (compile-time only).
- **Four forks:**
  1. `main`: heap or index tuples.
  2. `_init`: 0-byte empty template for `UNLOGGED` tables/indexes. Crash recovery deletes all forks and copies `_init` over `main` (instant silent truncation). Restrict `UNLOGGED` to strictly rebuildable scratch data.
  3. `_fsm` (Free Space Map): lazy tree (min **3 pages = 24 KB**). Exists on tables and indexes (for B-trees, tracks only completely emptied reusable pages).
  4. `_vm` (Visibility Map): **tables only** (min 1 page = 8 KB), 2 bits/page: `all-visible` (VACUUM skips page; enables Index-Only Scan) and `all-frozen` ("freeze map").
- **Directory scaling & binary portability:** All relations in one DB + tablespace share one OS directory (avoid tens of thousands of tiny tables/partitions in one DB). Disk layout equals verbatim RAM layout (endianness + word alignment) — never copy binary `PGDATA` across CPU architectures.

### Page & Tuple Layout + Column Alignment
- **8 KB page regions:** `24 B` header (`pd_lsn`, checksum, `lower`, `upper`, `special`, `flags`) + upward-growing **4 B item pointers** `(lp_off, lp_len, lp_flags: 0=LP_UNUSED, 1=LP_NORMAL, 2=LP_REDIRECT, 3=LP_DEAD)` + contiguous free space + downward-growing tuples + `special` (`0 B` on heap). Indirect 6-byte TID (`ctid = (blkno, lp)`) allows intra-page compaction without updating indexes.
- **Tuple header:** Minimum **23 B** (typically **24 B** aligned) (`xmin`, `xmax`, `t_field3`=`cmin`/`cmax`, `ctid`, `t_infomask`, `t_infomask2`, optional null bitmap).
- **Alignment padding rule:** Interleaving 1-byte (`boolean`) and 4/8-byte (`integer`/`bigint`/`timestamptz`) columns wastes alignment padding (e.g., `(bool, int, bool, int)` = 40 B vs. `(int, int, bool, bool)` = 34 B -> 17.6% tuple bloat). **Always order fixed-width `NOT NULL` columns first, descending by alignment width (8B -> 4B -> 2B -> 1B), followed by nullable and varlena (`text`/`jsonb`/`bytea`) columns** (also enables fixed-offset caching in tuple deformation).

### TOAST Rules (Oversized Attributes)
- Rows cannot span 8 KB pages. Any table with varlena columns automatically creates `pg_toast.pg_toast_<oid>` + PK B-tree (`chunk_id`, `chunk_seq`), yielding **>= 8 files** per toasted table.
- **Threshold & chunking:** Default target **`~2,000 B`** (`1/4` page minus header -> >= 4 rows/page; tunable via `ALTER TABLE ... SET (toast_tuple_target = ...)`). Chunks are `1,996 B`.
- **4 storage strategies (`ALTER TABLE t ALTER COLUMN c SET STORAGE ...`):**
  - `PLAIN`: fixed-width inline only.
  - `EXTENDED` (default for `text`/`jsonb`): compress first, then move out-of-line.
  - `EXTERNAL`: move out-of-line **uncompressed** — **mandatory for pre-compressed blobs** (JPEG, PNG, PDF, GZIP, encrypted ciphertext) to eliminate wasted compression CPU.
  - `MAIN` (default for `numeric`): compress inline; move out-of-line only as last resort.
- **Query & update mechanics:**
  - Unreferenced toasted columns are **never read** -> **ban `SELECT *`** on tables with wide `text`/`jsonb`/`bytea` columns.
  - Prefix slicing reads only the leading chunks even when compressed.
  - **Immutable TOAST pointers:** `UPDATE`s that do *not* modify a toasted column reuse the existing TOAST pointer verbatim (zero TOAST write amplification).
  - Indexes support TOAST **compression only** (never out-of-line), capping indexable key size.
  - Offload high-churn or bulky non-transactional binary files to object storage (S3) rather than paying TOAST chunking/reconstruction cost.

---

## 2. MVCC Tuple Lifecycle, Hint Bits, Virtual XIDs & Subtransactions

- **Lazy Hint Bits & Read-Path Dirtying:**
  - `COMMIT` writes 2 bits (`committed`/`aborted`) into `CLOG` (`PGDATA/pg_xact`, SLRU-cached) and does **NOT** revisit modified heap pages.
  - The first subsequent reader inspects `ProcArray` / `CLOG` and caches outcome in tuple `t_infomask`: `256` (`XMIN_COMMITTED`), `512` (`XMIN_INVALID`), `1024` (`XMAX_COMMITTED`), `2048` (`XMAX_INVALID`).
  - **Operational effect:** Even pure read-only `SELECT`s dirty buffer pages (and emit WAL FPIs when `data_checksums` or `wal_log_hints` are enabled). Run `VACUUM` immediately after bulk loads so readers don't pay a hint-bit dirtying storm.
- **Zero Physical Undo:** `ROLLBACK` merely sets the `aborted` bit in `CLOG`; inserted tuples and `xmax` marks stay physically on disk until pruned/vacuumed. Any unhandled SQL error aborts the entire transaction block (`current transaction is aborted, commands ignored until end of transaction block`).
- **Indexes Lack MVCC:** Index tuples hold **no `xmin`/`xmax`** and point to *all* heap versions (`htid`). Visibility always requires a heap fetch unless the heap page's `_vm` `all-visible` bit enables `Index Only Scan`.
- **Virtual vs. Real XIDs:** Read-only transactions receive lock-free RAM-only `vxid = (pid, local_seq)` conserving 32-bit XIDs; a real XID is allocated lazily on the first write (`pg_current_xact_id_if_assigned()` inspects safely; `pg_current_xact_id()` forces allocation!).
- **Subtransactions (`SAVEPOINT`, PL/pgSQL `EXCEPTION`, `ON_ERROR_ROLLBACK`):** Every subtransaction allocates a real XID and writes `PGDATA/pg_subtrans` SLRU metadata even when never rolled back. Avoid savepoints/exception blocks inside hot loops; handle expected uniqueness races declaratively via `INSERT ... ON CONFLICT`.

---

## 3. PostgreSQL Isolation Levels & Exact Anomalies

PostgreSQL `READ UNCOMMITTED` executes identically to `READ COMMITTED` (dirty reads are impossible).

| Isolation Level | Snapshot Scope | Prevented Anomalies | Remaining Anomalies / Hazards | Retry Required? |
|---|---|---|---|---|
| **`READ COMMITTED`** *(default)* | New snapshot per statement | Dirty read | Non-repeatable read, Phantom read, Cross-statement read skew, Cross-statement lost update, **`VOLATILE` UDF nested-query skew**, **Concurrent `UPDATE` EPQ single-row re-read skew** | No `40001` (still retry `40P01`) |
| **`REPEATABLE READ`** *(Snapshot Isolation)* | Single snapshot at **first statement** (not `BEGIN`) | Dirty read, Non-repeatable read, Phantom read, Lost update, RC EPQ skew | **Write Skew** (overlapping reads + disjoint writes), **Read-Only Transaction Anomaly** (2 writers + 1 reader) | **Writers: YES** (`40001` on concurrent update even to different columns). **Read-only: NEVER.** |
| **`SERIALIZABLE`** *(SSI over SI)* | Single snapshot + `SIReadLock` rw-antidependency tracking | **ALL** (when 100% of interacting txns are `SERIALIZABLE`) | **Silent downgrade to RR** if mixed with RC/RR; false-positive `40001` from predicate-lock escalation; **unsupported on read replicas** | **YES** (`40001`, except `READ ONLY DEFERRABLE`) |

### Strict Isolation Rules
1. **Default `VOLATILE` UDF Trap:** User-defined functions default to `VOLATILE`; any nested SQL inside a `VOLATILE` function acquires a fresh snapshot per row under `READ COMMITTED`, causing read skew inside a single `SELECT`. **Always mark pure read-only SQL/PLpgSQL UDFs `STABLE` (and `PARALLEL SAFE`).**
2. **RC Concurrent `UPDATE` (EPQ) Trap:** Under `READ COMMITTED`, an `UPDATE` selects candidate rows under its statement snapshot, then locks/updates row-by-row. If blocked by a concurrent writer that commits, it re-reads **only** the blocked row without re-evaluating outer `WHERE`/`HAVING` subqueries. Enforce cross-row invariants with `CHECK` constraints, single atomic statements (`SET bal = bal - $x WHERE bal >= $x`), explicit row locks, or `REPEATABLE READ`/`SERIALIZABLE`.
3. **Read-Only Reporting:** Use `BEGIN ISOLATION LEVEL REPEATABLE READ READ ONLY` for consistent multi-query reports (zero `40001` failures). When strict serializability against concurrent `SERIALIZABLE` writers is required, use `BEGIN ISOLATION LEVEL SERIALIZABLE READ ONLY DEFERRABLE` — **the only case in PostgreSQL where a `SELECT` can block on row updates** (waits until a safe snapshot exists, then guarantees zero aborts).
4. **SSI All-or-Nothing Rule:** Never set `SERIALIZABLE` on only one "critical" endpoint while leaving other writers on `READ COMMITTED` — non-Serializable transactions do not acquire or check `SIReadLock`s, silently degrading isolation to `REPEATABLE READ` with zero warning! Set `default_transaction_isolation = 'serializable'` database-wide if adopting SSI, and never route `SERIALIZABLE` transactions to read replicas.
5. **Prove Each Engine's Actual Isolation & Durability Empirically:** Do **not** assume SQL-standard level names behave identically across engines (e.g., MySQL InnoDB `REPEATABLE READ` adds gap/next-key locks, whereas PostgreSQL `REPEATABLE READ` uses Snapshot Isolation allowing write skew; `READ COMMITTED` permits non-repeatable reads). Prove actual anomaly prevention and WAL-flush crash durability via concurrent real-engine integration tests.
6. **Prevent ORM-Hidden Long Transactions:** Frameworks using open-session-in-view, lazy-loaded associations, or implicit dirty-checking flushes silently hold open database transactions across JSON serialization, template rendering, or remote HTTP calls — keep transactional boundaries explicit, tight, and free of network I/O.

---

## 4. Snapshots, Own-Change Visibility & Database-Wide Horizon

- **Snapshot Structure (`pg_current_snapshot()` -> `xmin:xmax:xip_list`):** Committed `xid` is visible iff `xid < xmin` OR (`xmin <= xid < xmax` AND `xid NOT IN xip_list`). PostgreSQL tracks XIDs, not commit timestamps (`track_commit_timestamp` is unused for visibility) -> no native flashback queries.
- **Own-Transaction Visibility:** Tracks 0-based statement sequence (`cmin`/`cmax`) in 4-byte `t_field3`, switching to backend-local **combo command IDs** when one transaction both inserts and deletes the same row (prevents open cursors from seeing later inserts).
- **Single Database-Wide Horizon (`ComputeXidHorizons`):**
  - Vacuum can only reclaim dead tuples older than the oldest active `xmin` across **the entire database**.
  - **One stalled transaction on an unrelated table blocks pruning and vacuum on EVERY table in that database!**
  - **Horizon holders:** (1) any open `REPEATABLE READ`/`SERIALIZABLE` txn (real OR virtual); (2) any `READ COMMITTED` real txn (already wrote), **even while `idle in transaction`**; (3) an `RC` virtual txn while actively executing a statement; (4) **orphaned `PREPARE TRANSACTION` (2PC) entries** (`pg_prepared_xacts`).
  - **2PC / `PREPARE TRANSACTION` Danger (Keep `max_prepared_transactions = 0`):** PostgreSQL exposes native 2PC primitives **with zero built-in coordinator**. If an external XA/2PC coordinator crashes, prepared transactions survive server restarts, **hold locks forever, and pin the global `VACUUM` `xmin` horizon indefinitely** until manually cleared via `ROLLBACK PREPARED '<gid>'` (`pg_prepared_xacts`). Keep **`max_prepared_transactions = 0`** unless an external coordinator is strictly required; when enabled, every Hot Standby must set `max_prepared_transactions >= primary` and alert on `pg_prepared_xacts` age!
  - Inspect blockers via `pg_stat_activity.backend_xmin` (note: an idle virtual `RC` session may display a stale `backend_xmin` without holding back the horizon).
- **Exported Snapshots:** `pg_export_snapshot()` + `SET TRANSACTION SNAPSHOT '<id>'` (before first statement, `REPEATABLE READ`/`SERIALIZABLE` only) coordinates consistent parallel worker reads (e.g., parallel `pg_dump` or multi-worker ETL).
- **Catalog Snapshots:** DDL/catalog reads always take fresh catalog snapshots guarded by relation locks so stale `REPEATABLE READ` transactions cannot bypass newly added constraints.

---

## 5. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Check-then-act or read-modify-write (`SET bal = 900`) under `READ COMMITTED` | T1 reads `$800`; T2 writes `$900` and commits; T1 writes `$900` (literal) -> `$100` lost update or negative overdraft. | Use `CHECK (bal >= 0)`, atomic relative SQL (`SET bal = bal + 100 WHERE bal >= ...`), optimistic `WHERE version = $v`, or `SELECT ... FOR UPDATE`. |
| Calling default `VOLATILE` UDF inside a `READ COMMITTED` `SELECT` | Nested SQL in UDF takes a fresh snapshot per row; concurrent transfer moves money between rows mid-scan -> single `SELECT` double-counts or loses money. | Mark pure read functions `STABLE` (or inline as JOIN/CTE) or run under `REPEATABLE READ`. |
| `REPEATABLE READ` for multi-row invariant (`sum(accounts) >= 0`) | T1 & T2 both read `$900`; T1 debits row A `$600`, T2 debits row B `$600` -> disjoint rows -> SI detects zero conflict -> both commit (`-$300` **Write Skew**). | Enforce `SERIALIZABLE` across **100%** of txns (+ `40001` retry) OR lock a shared parent/mutex row `SELECT ... FOR UPDATE`. |
| Enabling `SERIALIZABLE` on only one endpoint | Concurrent `READ COMMITTED` writer skips `SIReadLock` -> SSI silently downgrades to `REPEATABLE READ` with zero warning -> write skew occurs. | Set `default_transaction_isolation = 'serializable'` DB-wide and verify zero weaker overrides. |
| Holding an open transaction across HTTP/RPC I/O or `idle in transaction` | Session pins DB-wide `backend_xmin` -> in-page pruning stops, HOT chains split, `VACUUM` skips dead tuples across **every** table -> DB-wide bloat. | Keep OLTP txns strictly free of network/think-time I/O; enforce `idle_in_transaction_session_timeout` in JDBC/server; offload OLAP to replicas. |
| `SELECT *` on wide `text`/`jsonb` tables or `EXTENDED` storage on JPEGs | `SELECT *` fetches/decompresses TOAST chunks discarded by app; `EXTENDED` wastes CPU trying to LZ-compress incompressible blobs. | Project strictly needed columns; `ALTER TABLE t ALTER COLUMN blob SET STORAGE external`; move large non-transactional blobs to S3. |
| Wrapping hot loops in `SAVEPOINT` / PLpgSQL `EXCEPTION` blocks | Every iteration allocates a subtransaction XID + `pg_subtrans`/`CLOG` writes even with zero errors -> severe XID burn and SLRU overhead. | Use `INSERT ... ON CONFLICT DO UPDATE/NOTHING` instead of try/catch loops. |
| Enabling `max_prepared_transactions > 0` without automated orphan recovery | External 2PC coordinator crashes -> orphaned entry survives restart, holds locks & pins `xmin` indefinitely -> cluster-wide bloat/wraparound halt. | Keep `max_prepared_transactions = 0` (prefer sagas/outbox); if required, monitor/alert `pg_prepared_xacts` age and keep standbys `>= primary`. |
