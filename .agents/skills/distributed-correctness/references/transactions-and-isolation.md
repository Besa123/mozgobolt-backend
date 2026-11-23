# Database Transactions, Isolation Anomalies, and Locking

Grounded in Kleppmann (DDIA Ch. 7) and PostgreSQL Official Documentation Ch. 13 (13.2 Transaction Isolation, 13.3 Explicit Locking, 13.4 Application-Level Consistency).

Use this reference whenever designing or auditing SQL transactions, multi-row mutations, uniqueness/capacity checks, optimistic/pessimistic locking, deadlocks, or retryable DB errors.

## Table of Contents

1. [ACID demystified](#1-acid-demystified)
2. [Isolation anomaly matrix](#2-isolation-anomaly-matrix)
3. [Read Committed traps](#3-read-committed-traps)
4. [Snapshot Isolation (MVCC) and vendor naming traps](#4-snapshot-isolation-mvcc-and-vendor-naming-traps)
5. [Preventing Lost Updates](#5-preventing-lost-updates)
6. [Write Skew and Phantoms](#6-write-skew-and-phantoms)
7. [Serializability: Actual Serial Execution, 2PL, and SSI](#7-serializability-actual-serial-execution-2pl-and-ssi)
8. [PostgreSQL-specific rules and deadlock hygiene](#8-postgresql-specific-rules-and-deadlock-hygiene)

---

## 1. ACID demystified

- **Atomicity = abortability, NOT concurrency.** It guarantees that if a transaction fails midway (crash, constraint error, rollback), all its partial writes are discarded so the caller can safely reason about all-or-nothing DB state. It does **not** isolate concurrent transactions.
- **Consistency = application invariants.** The database only enforces declared constraints (`UNIQUE`, `FOREIGN KEY`, `CHECK`, `EXCLUDE`). Arbitrary multi-row business invariants ("sum of debits = sum of credits," "at least one operator on call," "non-negative balance across ledger rows") are the **application's responsibility** to preserve using proper isolation and constraints.
- **Isolation = illusion of serial execution (only at `SERIALIZABLE`).** Every weaker isolation level leaks specific concurrency anomalies.
- **Durability has limits.** WAL + `fsync` protects against single-process crash, not lost asynchronous replication commits on failover, corrupted disks, or un-replicated hardware loss.
- **External side effects never roll back.** Sending an email, charging a card, pushing to a broker, or mutating an in-memory cache inside a transaction will **not** be undone if the transaction later aborts or rolls back. Always move external effects to a transactional outbox or explicit post-commit best-effort step.
- **Sequences do not roll back.** In PostgreSQL, `nextval()` / `SERIAL` / `IDENTITY` increments are immediately visible globally and are never rolled back on abort—never assume contiguous IDs without gaps.

---

## 2. Isolation anomaly matrix

| Isolation level / mechanism | Dirty read | Dirty write | Read skew (nonrepeatable read) | Lost update | Write skew | Read-write phantom |
|---|---|---|---|---|---|---|
| **Read Committed** *(PG default)* | Prevented | Prevented | **Allowed** | **Allowed** | **Allowed** | **Allowed** |
| **Snapshot Isolation / PG `REPEATABLE READ`** | Prevented | Prevented | Prevented | **Detected & aborted (PG)** | **Allowed** | **Allowed** |
| **MySQL InnoDB `REPEATABLE READ`** | Prevented | Prevented | Prevented | **Allowed!** *(not auto-detected)* | **Allowed** | **Allowed** |
| **Atomic single-row `UPDATE` / `SELECT FOR UPDATE`** | Depends on TX level | Prevented | No general guarantee | Prevented *(for locked existing rows)* | **Allowed** *(disjoint rows)* | **Allowed** *(0 rows to lock!)* |
| **2PL with predicate / index-range locks** | Prevented | Prevented | Prevented | Prevented | Prevented | Prevented |
| **SSI / PG `SERIALIZABLE`** | Prevented | Prevented | Prevented | Prevented | Prevented | Prevented *(via `40001` abort + retry)* |

---

## 3. Read Committed traps

Under **Read Committed**, each individual SQL statement sees its own fresh snapshot of committed data. Two subtle bugs occur constantly:

1. **Read skew across statements:** Two `SELECT`s in the same transaction see different committed states (e.g., Account A read *before* a transfer commits, Account B read *after*, so the sum appears off by $100). Never run multi-statement consistency checks, backups, or multi-table snapshots at Read Committed—use `REPEATABLE READ READ ONLY`.
2. **Inconsistent re-evaluation on concurrent updates (PG 13.2.1):** When `UPDATE`, `DELETE`, or `SELECT FOR UPDATE` encounters a row locked by a concurrent writer, it waits for that writer to commit, then **re-evaluates its `WHERE` clause on the updated version of that row** (while other rows in the same query still use the original statement snapshot). Complex multi-row search conditions under Read Committed can silently skip moving rows.

---

## 4. Snapshot Isolation (MVCC) and vendor naming traps

Under **Snapshot Isolation**, a transaction reads from a single consistent MVCC snapshot frozen at the start of its **first query or DML statement** (not at `BEGIN`!). Readers never block writers, and writers never block readers.

**Never trust SQL level names across databases:**
- PostgreSQL `REPEATABLE READ` = Snapshot Isolation (prevents read-only phantoms and detects lost updates, but allows write skew).
- Oracle `SERIALIZABLE` = Snapshot Isolation (NOT true serializability!).
- MySQL/InnoDB `REPEATABLE READ` = Snapshot Isolation without automatic lost-update detection.

---

## 5. Preventing Lost Updates

A **lost update** occurs when two transactions read the same value, compute a new value in application code, and both write back—the second silently overwrites the first.

Choose the simplest mechanism that actually holds:

| Mechanism | Pattern | When it works | Pitfalls |
|---|---|---|---|
| **Atomic SQL update** | `UPDATE counters SET n = n + 1 WHERE id = $1` | Single-row commutative / arithmetic / conditional mutations. | Accidentally broken when an ORM reads the entity, mutates in memory, and writes back all columns. |
| **Explicit row lock** | `SELECT ... FROM t WHERE id = $1 FOR UPDATE;` then `UPDATE` | Read-decide-write on **existing** rows when logic lives in app code. | Every writer to that row must use a compatible lock; deadlocks if multiple rows are locked in inconsistent order. |
| **Compare-and-set (optimistic version)** | `UPDATE doc SET body = $1, ver = ver + 1 WHERE id = $2 AND ver = $3` (check `rowsAffected == 1`) | Low-contention updates, especially across HTTP read-then-edit flows. | **Old-snapshot trap:** Verify the DB evaluates `WHERE` against the latest committed version (PG Read Committed re-checks on commit; PG `REPEATABLE READ` aborts with `40001`). Always handle `0 rows updated` explicitly! |
| **Automatic detection** | PostgreSQL `REPEATABLE READ` (`SQLSTATE 40001`) | Multi-statement read-modify-write on existing rows. | Requires a **full-transaction retry loop**; does NOT exist in MySQL InnoDB `REPEATABLE READ`; does NOT prevent write skew! |

---

## 6. Write Skew and Phantoms

### Anatomy of Write Skew

Two concurrent transactions read the **same premise** (a set of rows), both decide their action is safe, and then each writes to a **different (disjoint) row**:

```text
Invariant: count(on_call doctors for shift S) >= 1
T1: SELECT count(*) FROM doctors WHERE shift = S AND on_call = true  --> 2
T2: SELECT count(*) FROM doctors WHERE shift = S AND on_call = true  --> 2
T1: UPDATE doctors SET on_call = false WHERE id = 'alice'            --> commits
T2: UPDATE doctors SET on_call = false WHERE id = 'bob'              --> commits
Result: 0 doctors on call!
```

Because T1 and T2 wrote **disjoint rows**, neither dirty-write locks nor Snapshot Isolation's lost-update detection fires!

### Phantoms: why `SELECT ... FOR UPDATE` fails on absence checks

A **phantom** happens when a write in one transaction changes the result of a search query in another (e.g., inserting a new booking, claim, or assignment).

```sql
-- BROKEN under Read Committed AND Repeatable Read:
SELECT * FROM bookings
WHERE room_id = 123 AND end_time > :start AND start_time < :end
FOR UPDATE;
-- If 0 rows match, ZERO locks are acquired!
-- Two concurrent transactions both see 0 rows and both INSERT overlapping bookings.
```

### Four correct ways to prevent Write Skew and Phantoms

Rank from strongest/simplest to most general:

1. **Declarative database constraints (preferred whenever expressible):**
   - Uniqueness / "at most one active X": `UNIQUE` index or **partial unique index** (e.g., `CREATE UNIQUE INDEX ... ON assignments(vehicle_id) WHERE ended_at IS NULL`).
   - Non-overlapping time ranges: PostgreSQL **exclusion constraint** (`EXCLUDE USING gist (room_id WITH =, tstzrange(start_at, end_at) WITH &&)`).
2. **Lock an existing parent / aggregate row (`SELECT ... FOR UPDATE`):**
   - If all conflicting inserts share a concrete parent row (e.g., `rooms.id = 123` or `companies.id = 42`), lock the parent row `FOR UPDATE` in every conflicting code path before reading children. (In PG `REPEATABLE READ`, lock **before** the first snapshot-freezing query, or use Read Committed + `FOR UPDATE`.)
3. **Materialized conflicts (last resort when constraints/parent lock aren't possible):**
   - Pre-create concrete lock rows (e.g., `(room_id, slot_time)`) and lock them `FOR UPDATE`. Avoid if possible—leaks concurrency scaffolding into the domain schema.
4. **True `SERIALIZABLE` isolation (PostgreSQL SSI):**
   - Handles arbitrary multi-row predicates and phantoms automatically, **provided** every participating transaction uses `SERIALIZABLE` and retries the whole transaction on `SQLSTATE 40001`.

---

## 7. Serializability: Actual Serial Execution, 2PL, and SSI

| Approach | Mechanism | Strengths | Operational trade-offs |
|---|---|---|---|
| **Actual serial execution** *(stored procs, Redis Lua)* | Single thread runs one short TX to completion at a time. | Zero lock overhead; no deadlocks; simple deterministic invariants. | Throughput capped by one CPU core (or per-partition); active data must fit in memory; zero network/user I/O inside TX; deterministic replay required for replicas. |
| **Two-Phase Locking (2PL)** | Readers take shared (`S`) locks, writers take exclusive (`X`) locks, held until commit; index-range locks prevent phantoms. | Pessimistic—aborts are rarer except deadlocks. | Readers block writers and writers block readers; severe tail latency and queue buildup; frequent deadlocks under contention. |
| **Serializable Snapshot Isolation (SSI)** *(PostgreSQL `SERIALIZABLE`)* | MVCC snapshots + non-blocking `SIREAD` predicate locks tracking dangerous rw-antidependency cycles; aborts one TX at commit (`40001`). | Readers never block writers; prevents write skew & phantoms without explicit locking. | Requires full-TX retry loop on `40001`; high contention causes high abort rates; sequential scans escalate to table-level `SIREAD` locks (spurious aborts); **does not extend to PG hot standby / logical replicas**! |

---

## 8. PostgreSQL-specific rules and deadlock hygiene

Critical traps documented in PostgreSQL Ch. 13.2–13.4:

1. **`SELECT FOR UPDATE` without an actual `UPDATE` does NOT prevent concurrent modification after commit (PG 13.4.2):**
   `SELECT FOR UPDATE` only blocks concurrent writers *while the transaction is open*. Once your transaction commits without updating the locked row, a waiting `UPDATE`/`DELETE` immediately proceeds on the unchanged row! If you need to invalidate concurrent writers, mutate the row (e.g., bump a version/state column) or use `SERIALIZABLE`.
2. **In `REPEATABLE READ`, acquire explicit locks before reading (PG 13.4.2):**
   A `REPEATABLE READ` transaction freezes its snapshot on the **first** query/DML statement. Locking a table/row *after* an earlier `SELECT` leaves you reading a snapshot older than the transactions that just released the lock.
3. **Never trust data read in a `SERIALIZABLE` transaction until `COMMIT` succeeds (PG 13.2.3):**
   Even a `READ ONLY` `SERIALIZABLE` transaction can suffer a serialization anomaly unless declared `SERIALIZABLE READ ONLY DEFERRABLE` (which waits once at startup for a safe snapshot).
4. **Use weaker row locks when appropriate (PG 13.3.2):**
   `FOR NO KEY UPDATE` (instead of `FOR UPDATE`) avoids blocking concurrent foreign-key checks (`FOR KEY SHARE`) on child inserts!
5. **Prevent deadlocks by deterministic lock ordering (PG 13.3.4):**
   Whenever a transaction locks or updates multiple rows (e.g., transferring between two accounts, updating two companies, recording sync changes for multiple users), **always sort target IDs in a single global order** (e.g., ascending primary key) before executing any `SELECT FOR UPDATE` / `UPDATE` / `DELETE`. Acquire the strictest needed lock mode first (don't upgrade `FOR SHARE` → `FOR UPDATE`).
6. **Handle `SQLSTATE 40001` (serialization failure) and `SQLSTATE 40P01` (deadlock detected) by retrying the ENTIRE transaction** from a clean state—never catch-and-continue inside an aborted PostgreSQL transaction (all further commands fail with `25P02` until rollback). Ensure no non-transactional side effects ran before commit!
7. **Keep transactions short and pure:**
   Never perform HTTP/RPC calls, file uploads, password hashing, or user waits inside an open DB transaction; open locks and long snapshots block writers, starve connection pools, and stall `VACUUM` (bloat). Configure `idle_in_transaction_session_timeout`.
8. **Use `FOR UPDATE SKIP LOCKED` for work queues / transactional outboxes:**
   Prevents worker contention when claiming batches concurrently while guaranteeing each row is claimed by at most one transaction at a time. Pair with a durable **lease expiration + lease fencing token** so crashed workers do not strand claimed items.
