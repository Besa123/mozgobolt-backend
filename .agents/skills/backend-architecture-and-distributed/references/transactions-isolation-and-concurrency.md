# Transactions, Isolation Levels, Locking & Concurrency Races

## 1. Local Concurrency, Memory Barriers & Control Mechanisms
- **Concurrency divergence & memory fences:** Even single-node unsynchronized interleavings (`x += 2; x *= 2` on `x=1` → `2, 3, 4, 6`) diverge. *Concurrent* = overlapping in time; *parallel* = simultaneous across cores. Modern CPUs require explicit memory barriers/fences (JVM `volatile`/happens-before, atomics) to enforce sequential consistency across cores.
- **CAS ABA anomaly:** Value-only `CAS(x, expected=A, new=C)` misses `A -> B -> A` (e.g., freed pointer reuse, oscillating content-hash `ETag`). Attach a **monotonic version/epoch tag** `(value, version)`.
- **ACID durability requires replication:** Single-node WAL protects against process/power crash, not disk destruction.
- **Serializability ≠ Linearizability:** *Serializability* orders **multi-object transactions** equivalently to *some* serial order (possibly stale wrt wall clock). *Linearizability* orders **single-object operations** respecting real-time wall-clock invocation/completion. **Strict serializability** combines both.
- **2PL ≠ 2PC:** *Two-Phase Locking (2PL)* is local serializability concurrency control (growing/shrinking lock phases); *Two-Phase Commit (2PC)* is distributed atomic commitment across shards.
- **Latches vs. Locks:** *Latches* are brief physical mutexes protecting in-memory index/page structures; *Locks* are logical transaction-duration guards held on rows/relations/predicates.

| Concurrency Control | Mechanism | Strength / Best Fit | Failure / Trade-Off |
|---|---|---|---|
| **Strict 2PL (Pessimistic)** | Shared read / exclusive write locks held to commit (no cascading aborts). | High-contention hot rows. | Deadlocks (`40P01`) — resolve via **Wait-Die** (older waits, younger aborts), **Wound-Wait** (older wounds younger, younger waits), or Waits-For Graph cycle detection. |
| **OCC (Optimistic)** | Read → local write buffer → atomic Validation (backward vs. forward) → Write. | Low-contention / read-heavy; single-row CAS (`WHERE version = $expected`). | Thrashing abort collapse under high contention. |
| **Timestamp Ordering + Thomas Write Rule** | Assign txn `ts`; abort if `ts < max_read_ts` or violation. **Thomas Write Rule:** ignore obsolete write `ts < max_write_ts` when `ts >= max_read_ts`. | Lock-free timestamp-ordered engines. | Starvation / abort storms on hot conflicting keys. |
| **MVCC (+ 2PL or OCC)** | Versioned snapshots (`TS_j >= TC_i`); readers never block writers, writers never block readers. | Mixed OLTP read/write workloads. | Bloat/vacuum horizon pressure; Snapshot Isolation allows **write skew**! |

## 2. PostgreSQL 14–18 Isolation Mapping & Exact Anomalies
Never silently inherit DB default isolation — declare and justify per workload:

| SQL Standard Level | PostgreSQL 14–18 Behavior | Prevented | Still Possible / Critical Caveat |
|---|---|---|---|
| `READ UNCOMMITTED` | **Aliases `READ COMMITTED`** | Dirty reads/writes | Same as RC below. |
| `READ COMMITTED` *(default)* | Fresh snapshot **per statement** | Dirty reads/writes | Lost updates (RMW), non-repeatable reads, phantoms, write skew, **AND single-statement anomalies:** default `VOLATILE` UDF nested queries take per-row snapshots; concurrent `UPDATE` **EvalPlanQual (EPQ)** re-reads single updated rows (can skew outer `HAVING`/subquery!). |
| `REPEATABLE READ` | True **Snapshot Isolation (SI)** — snapshot fixed at first statement | Dirty/fuzzy reads, lost updates (`40001`), classic phantoms | **NO `40001` on read-only txns**, **BUT allows two anomalies:** **(1) Write Skew** (disjoint rows violate cross-row invariant) and **(2) Read-Only Transaction Anomaly**! |
| `SERIALIZABLE` | **SSI** (`SIReadLock` predicate tracking + rw-antidependency cycles) | **All** anomalies (incl. write skew, phantoms, read-only anomaly) | **3 hard rules:** (1) **100%** of interacting txns MUST run `SERIALIZABLE` (mixing RC/RR silently downgrades SSI to RR with zero warning!); (2) **Unsupported on Hot Standbys** in PG 14–18; (3) Coarse predicate-lock escalation (`max_pred_locks_per_page=2`, `_relation=-2`) causes false-positive **`SQLSTATE 40001`** aborts — mandatory bounded idempotent full-txn retry loop! |

- **`SERIALIZABLE READ ONLY DEFERRABLE`:** The *only* case where a pure `SELECT` blocks briefly on concurrent row updates — guarantees a safe serializable snapshot with **zero `40001` aborts** (ideal for consistent reports/backups).
- **Defeating Write Skew & Phantoms without full SSI overhead:**
  1. **Declarative index/table constraints:** `UNIQUE` constraints and **`EXCLUDE USING gist`** (atomic non-overlapping booking/shift/range checks inside index locking — zero SSI retry overhead!).
  2. **Materialized guard / parent lock row:** Lock a shared existing parent row (`SELECT ... FROM ward WHERE id = $1 FOR UPDATE`) and *bump a version/counter* on it so disjoint child inserts/updates serialize.
  3. **SSI (`SERIALIZABLE`) + retry loop** on `SQLSTATE 40001` (cap attempts, exponential backoff + jitter).
- **`SELECT ... FOR UPDATE` traps:**
  - Cannot lock **non-existent rows** (zero rows locked → phantoms sail right through!).
  - **PG no-mutation trap:** Running `SELECT ... FOR UPDATE` without actually *mutating* the row under the lock only blocks until commit — waiting updaters then proceed on the unchanged row unless they re-check predicates or update a version column!
- **Snapshot & wraparound edge cases:**
  - `COPY ... WITH FREEZE` **breaks `REPEATABLE READ`** isolation for concurrent pre-existing snapshots.
  - `pg_export_snapshot()` + `SET TRANSACTION SNAPSHOT` coordinates consistent multi-worker parallel reads/exports.
  - 32-bit **XID** and **MultiXact** modular wraparound (`2^31`) requires autovacuum freezing to preserve tuple visibility (never disable autovacuum; monitor age).

## 3. PostgreSQL 14–18 Race-Free Primitives, Deadlocks & Constraints
- **Deterministic lock ordering (defeat deadlocks `40P01`):** Whenever updating/locking multiple rows, sort target PKs consistently across every code path. Even two single-statement batch `UPDATE`s scanning in opposite orders deadlock → pre-lock explicitly:
  ```sql
  SELECT id FROM accounts WHERE id = ANY($1) ORDER BY id ASC FOR NO KEY UPDATE;
  ```
  Retry `40P01` (deadlock) and `55P03` (`lock_timeout`) cleanly with bounded jitter. Never hold DB locks or transactions across network calls or user think-time.
- **Atomic upsert: `INSERT ... ON CONFLICT` vs. `MERGE`:**
  - Use **`INSERT ... ON CONFLICT`** for concurrent OLTP upserts (speculative insertion holds index arbitration safely).
  - **Do NOT use unguarded `MERGE` for concurrent inserts on missing keys:** `MERGE` is non-speculative in PostgreSQL 15–18 — two concurrent `MERGE`s race into `23505` unique violation!
- **Parallel worker queues:** `SELECT id FROM jobs WHERE ... ORDER BY id FOR UPDATE SKIP LOCKED LIMIT $n` (never raw `OFFSET` or unguarded `SELECT -> UPDATE`).
- **Ephemeral `LISTEN`/`NOTIFY` cache hydration:** Non-durable (no offline replay; `8,000 B` cap). Safe rebuild sequence: `LISTEN` **first** → take snapshot with monotonic ID watermark (prevents boundary double-counting) → apply unique-event-ID stream.
- **Immediate formal constraints:** Relational constraints require **immediate** checking — contradictory in-TX rows let subsequent queries return arbitrary wrong results before `COMMIT`. Reserve `DEFERRABLE` strictly for cyclic FKs or unique-shift row updates, and never read dependent state before `SET CONSTRAINTS ... IMMEDIATE`. Favor set-level atomic SQL over row-by-row cursors/triggers.

## 4. HTTP/2 Single-Packet Races, Idempotency & Conditional `ETag`
- **HTTP/2 Single-Packet Attack (`< 1 ms` arrival window):** Multiplexing packs `20–30` final request frames inside **one TCP packet** (HTTP/1.1 last-byte sync achieves similar timing), erasing network jitter and reliably smashing:
  - Application-memory `if (!used) use()` checks,
  - Non-atomic `SELECT -> check -> UPDATE` SQL for coupons, balances, quotas, shift/vehicle assignments, MFA/authz multi-step transitions,
  - **Partial-construction windows** (inserting a row without its owner/role/authz state in the same TX).
- **Sound defense:** Single-statement atomic conditional write (`UPDATE accounts SET balance_minor = balance_minor - $1 WHERE id = $2 AND balance_minor >= $1 RETURNING balance_minor;`), `UNIQUE`/`EXCLUDE` constraint, `SERIALIZABLE` (SSI), or atomic Valkey/Redis Lua script. Commit full initial ownership/authz state atomically in one TX.
- **RIFL Linearizable RPC & Atomic `Idempotency-Key` (`RFC 9110`):**
  - Tag non-idempotent mutations (`POST`, retried RPCs) with `(client_id/principal_id, method, route, <idempotency-key>)` (bounded TTL; renewable client lease in RIFL to fence expired clients!).
  - **Persist key, request body SHA-256 fingerprint, and serialized response inside the EXACT SAME local ACID DB transaction as the domain mutation!**
  - Replay rules:
    1. Same key + same fingerprint + committed → return **exact original cached response** (e.g., `201 Created`) **even if another client later mutated or deleted the resource** (Principle of Least Astonishment — never refresh with newer state!).
    2. Same key + different fingerprint → **`422 Unprocessable Content`** (`RFC 9457` Problem Details).
    3. Same key + still in flight → **`409 Conflict`**.
- **Monotonic `ETag` / `If-Match` vs. `PUT`/`DELETE` Replay & ABA:**
  - HTTP `PUT`/`DELETE` idempotency alone does **NOT** stop interleaved replay/resurrection (`PUT v1` replayed *after* `DELETE` resurrects the row!).
  - Content-hashed `ETag`s suffer **ABA replay** when state oscillates `A -> B -> A`!
  - **Fix:** Strictly **monotonic versioned `ETag`** (`"v42"`) checked via `If-Match: <etag-value>` (mismatch → **`412 Precondition Failed`**) and `If-None-Match: *` for create-only `PUT`s.

## Temptation / Bug -> Exact Failure / Attack Trace -> Sound Fix
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| `if (!exists(x)) insert(x)` under RC or SI (+ `FOR UPDATE`) | Two txns both see absent (`FOR UPDATE` locks 0 rows) → double booking / duplicate coupon / phantom insert. | `UNIQUE` / `EXCLUDE USING gist`, locked parent guard row, or `SERIALIZABLE` (SSI) + `40001` retry. |
| On-call doctor invariant under PG `REPEATABLE READ` (SI) | `Alice=on, Bob=on`. `T1` & `T2` both read `count=2`; `T1` sets `Alice=off`, `T2` sets `Bob=off` → disjoint writes commit → **0 doctors on call** (Write Skew!). | `SERIALIZABLE` on **100%** of touching txns + `40001` retry, OR lock shared `ward` guard row & bump counter. |
| Mixing `SERIALIZABLE` writer with `READ COMMITTED` helper | PG silently skips `SIReadLock` interaction with RC txn → write skew slips through with **zero error/warning**! | Enforce `SERIALIZABLE` across **all** interacting txns via transaction helper/Konsist rule. |
| Non-atomic `SELECT balance` → check → `UPDATE` under HTTP/2 | Attacker packs 20 requests in 1 TCP packet (`< 1 ms`) → all 20 read `$100`, all 20 withdraw `$100` → `$2,000` drained! | Atomic `UPDATE ... SET balance = balance - $1 WHERE id = $2 AND balance >= $1` (or Valkey Lua). |
| Concurrent `MERGE` upserting missing keys in PG 15–18 | Two txns both evaluate `NOT MATCHED` and issue `INSERT` → one fails with `23505` unique violation. | Use speculative `INSERT ... ON CONFLICT (...) DO UPDATE ...` (atomic under concurrency). |
| Two batch `UPDATE`s locking rows in opposite orders | `T1` locks `1` then waits on `2`; `T2` locks `2` then waits on `1` → `40P01` deadlock storm. | Pre-lock `SELECT id ... WHERE id = ANY($1) ORDER BY id ASC FOR NO KEY UPDATE`. |
| Separate-TX `Idempotency-Key` or missing body hash | Crash between key insert and resource insert permanently loses write; reusing key w/ modified body silently replays stale `201`. | Atomic same-TX insert of key + body hash + response; `422` on hash mismatch, `409` if in flight. |
| Content-hash `ETag` or unguarded `PUT` replay after `DELETE` | State flips `A -> B -> A` matching old hash (ABA overwrite); stale `PUT v1` resurrects deleted resource. | Monotonic versioned `ETag` + `If-Match` (`412`); `If-None-Match: *` for create-only `PUT`. |
| Non-atomic `COPY ... WITH FREEZE` or partial-construction `INSERT` | `COPY WITH FREEZE` exposes new rows to older `REPEATABLE READ` snapshots; inserting user before role row opens `<1 ms` authz gap. | Avoid `WITH FREEZE` during live RR reads; commit entity + ownership + authz state in 1 TX. |

## Concrete Exposed / Kotlin / PostgreSQL Anchors
- **Full-transaction retry helper:** Catch `SQLSTATE 40001` (serialization failure) and `40P01` (deadlock) **around the entire transaction block** (never retry a single statement inside a failed txn); cap attempts (e.g., 3–5), full jitter, **only** if transaction has zero side effects outside PostgreSQL (external calls go to `outbox`).
- **RFC 9110 / 9457 status mapping:** `409 Conflict` (in-flight idempotency key / optimistic conflict), `412 Precondition Failed` (`If-Match` mismatch), `422 Unprocessable Content` (idempotency fingerprint mismatch).
- **Non-transactional bulk imports:** Where multi-row atomicity is infeasible, require per-record `importRequestId` deduplication and explicitly document snapshot vs. "smear" consistency on multi-page exports.
