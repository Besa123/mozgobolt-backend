# Zero-Downtime DDL & Evolutionary Database Refactoring

## 1. Defeating the FIFO DDL Lock-Queue Pileup

- **FIFO Queue Mechanics:** A lock requester queues if incompatible with **either a current holder OR any already-queued waiter**.
- **Pileup Outage Trace:** One slow `SELECT` (`ACCESS SHARE`) or idle `UPDATE` (`ROW EXCLUSIVE`) holds a table -> `ALTER TABLE` queues for `ACCESS EXCLUSIVE` -> **every incoming app `SELECT` conflicts with the queued `ACCESS EXCLUSIVE` and piles up behind it** -> HikariCP / PgBouncer exhausts in seconds -> full production outage.
- **Mandatory Migration Protocol:**
  1. **Bound every blocking DDL** with `SET LOCAL lock_timeout = '1s'` (or `'2s'`) inside a bounded exponential-backoff retry loop (`SQLSTATE 55P03`).
  2. **Never run non-concurrent `CREATE INDEX` (`SHARE`) on live tables** — always use `CREATE INDEX CONCURRENTLY` (`ShareUpdateExclusiveLock`, outside a transaction block; verify `pg_index.indisvalid = true` afterward).
  3. **Two-phase online constraints (separate transactions):**
     - `CHECK` / `FOREIGN KEY`: `ADD CONSTRAINT ... NOT VALID` (brief metadata lock under `lock_timeout`) -> `VALIDATE CONSTRAINT` (`ShareUpdateExclusiveLock`, online scan). **NEVER** bypass validation via direct `pg_catalog` DML (`UPDATE pg_constraint SET convalidated = true`, `UPDATE pg_index SET indisvalid = false`, etc.).
     - `SET NOT NULL`: On PG 12–17, add `CHECK (col IS NOT NULL) NOT VALID` -> `VALIDATE CONSTRAINT` -> `ALTER COLUMN col SET NOT NULL` (instant metadata proof, zero scan!) -> drop helper `CHECK`; on **PG 18+**, use native `NOT NULL ... NOT VALID` + `VALIDATE CONSTRAINT`.
     - `UNIQUE` / `PRIMARY KEY`: `CREATE UNIQUE INDEX CONCURRENTLY idx ON t(col);` -> `ALTER TABLE t ADD CONSTRAINT ... UNIQUE/PRIMARY KEY USING INDEX idx;`.
  4. **Metadata-Only vs. Full-Rewrite DDL Matrix:**
     - *Metadata-only:* `ADD COLUMN ... DEFAULT <non-volatile>` (PG 11+ `attmissingval`), widening `varchar(N)->varchar(M)/text` or `numeric(p,s)->numeric(p2,s)`, `timestamp <-> timestamptz` under `TimeZone='UTC'` (PG 14+), `ALTER COLUMN ... SET COMPRESSION lz4` (new tuples only), `ALTER TABLE ... SET SCHEMA` (atomically moves indexes/triggers/owned sequences), `DROP COLUMN` (**warning:** leaves dead bytes until rewrite/`pg_repack`, **silently drops composite indexes referencing the column**, and permanently consumes 1 of PostgreSQL's **1,600 physical `attnum` slots** even across `VACUUM FULL`!).
     - *Full table rewrite under `ACCESS EXCLUSIVE` (NEVER run directly on live large tables — use expand-and-contract + committed keyset batches):* `ADD COLUMN ... DEFAULT <volatile>` (`random()`, `gen_random_uuid()`, `clock_timestamp()`), `ADD COLUMN ... GENERATED ALWAYS AS (...) STORED` (**PG 18** defaults to zero-rewrite `VIRTUAL`), narrowing types / changing scale / `int -> bigint`, `VACUUM FULL`, and `ALTER TABLE ... SET TABLESPACE` (**note:** indexes stay on the old tablespace — move indexes online via `REINDEX (TABLESPACE new_ts, CONCURRENTLY) idx;` and never run `ALTER DATABASE ... SET TABLESPACE` live!).
  5. **Script, Enum & Partition Guardrails:**
     - **No nested `BEGIN`/`COMMIT`:** Inner `BEGIN` emits only a warning; inner `COMMIT` commits the **outer** transaction (subsequent statements run autocommit and outer `ROLLBACK` no-ops!). Use `SAVEPOINT`/`ROLLBACK TO SAVEPOINT`, and run CLI scripts with `psql -X -v ON_ERROR_STOP=on`.
     - **`ENUM` limits:** `ALTER TYPE ... ADD VALUE` cannot be referenced in the same transaction unless the enum type was created in that same transaction, and PostgreSQL has **no `DROP VALUE`**.
     - **Online Partition Attach & Ban `DEFAULT` Partitions:** There is **NO `ATTACH PARTITION ... CONCURRENTLY`** in PostgreSQL (only `DETACH PARTITION ... CONCURRENTLY` exists!). To attach a populated partition online without scanning the child under `ACCESS EXCLUSIVE`, pre-add `CHECK (<bounds>) NOT VALID` on the child -> `VALIDATE CONSTRAINT` (`SUE`) -> `ATTACH PARTITION` (parent takes `SUE`, child skips scan). Ban `DEFAULT` partitions on HA time-series tables: adding/attaching scans `DEFAULT` under `ACCESS EXCLUSIVE` AND forbids `DETACH PARTITION ... CONCURRENTLY`.

---

## 2. Evolutionary Expand-and-Contract Discipline (Rolling N-Instance & Multi-App)

- **Single-App Rolling Deploys STILL Require Expand-and-Contract:** Even when only one service owns the database, a zero-downtime rolling deploy runs `v1` and `v2` instances concurrently against the same PostgreSQL primary. Never bundle destructive `RENAME`/`DROP`/type-narrowing DDL with an app deploy!
- **Mandatory 5-Phase Release Order (NEVER Deploy New App Before Expand DDL!):**
  1. **Expand DDL (Release N — BEFORE deploying new app code):** Add new nullable columns/tables/indexes (`CONCURRENTLY`), optional dual-sync triggers (when multiple services/external writers exist), and mark deprecated objects with explicit target drop date (`COMMENT ON`).
  2. **Idempotent Chunked Backfill:** Copy/cleanse historical rows in bounded keyset batches (`WHERE id > $cursor ORDER BY id LIMIT 1000`, `COMMIT` per batch + throttled `VACUUM` on huge tables) — **NEVER** lock a multi-million-row table with one monolithic `UPDATE`!
  3. **Deploy New App Code (Release N):** `v2` writes both old and new (or relies on sync trigger during multi-app transition) and reads new (falling back or after backfill completes).
  4. **Drain & Verify Transition Window:** Confirm 100% of `v1` pods (and any external services/reports/ETL) have switched off deprecated objects; run preprod/staging contract-removal test first.
  5. **Contract DDL (Release N+1):** Drop sync triggers, old columns/tables/views (keeping an optional `CREATE TABLE archive AS SELECT ...` snapshot first if business retention requires it). **A refactoring is NOT complete until deprecated schema and transition scaffolding are removed!**
- **Small Atomic Steps & Versioned Migrations:**
  - Never combine `Move Column` + `Rename Column` + `Apply Standard Type` in one migration — decompose large structural changes (e.g., `Split Table` = `CREATE TABLE` + `Move Column` × N + `CREATE INDEX CONCURRENTLY`) into small, reviewable, uniquely versioned Flyway migrations (`flyway_schema_history` checksums + PostgreSQL advisory-lock concurrency protection; use timestamps when multiple teams evolve one schema, and coordinate semantic code standards across teams).
  - Never rely on destructive down-migration "back-out" scripts in production — keep releases forward-compatible and roll forward cleanly. Never run mutating regression suites against live production (test full upgrade + contract removal on ephemeral Testcontainers / staging clones; run only read-only smoke checks in prod).

---

## 3. Synchronization Strategy Matrix & Trigger Safety Rules

| Transition Sync Strategy | Best When | Critical PostgreSQL Hazards |
|---|---|---|
| **Triggers** *(preferred default for multi-app physical splits/moves/renames)* | External apps/jobs cannot all dual-write simultaneously. | 3VL `NULL` diff bugs, infinite bidirectional recursion, AB-BA deadlocks, write amp, duplicate storage. |
| **Updatable Views** (`CREATE OR REPLACE VIEW`) | Lightweight compatibility facade over a single renamed/narrowed table. | `SELECT *` expands at view creation (misses later `ADD COLUMN`, breaks `DROP COLUMN`); fails `INSERT ... ON CONFLICT`; ORM reflection quirks; joins non-updatable without `INSTEAD OF` triggers. |
| **Batch Sync Job** | Offline reporting/warehouse mirrors tolerating lag. | **Never for bidirectional OLTP transitions** — loses concurrent updates and breaks RI between runs. |

### Mandatory PostgreSQL Transition-Trigger Invariants
1. **Always compare with `IS DISTINCT FROM` (NEVER `NOT (NEW.a = OLD.a)`):** Under SQL 3VL, `NOT (NULL = 'x')` evaluates to `UNKNOWN` (falsy), silently failing to sync `NULL -> val` and `val -> NULL` changes!
2. **Prevent Bidirectional Cross-Table Trigger Cycles:** Guard every cross-table sync trigger (`TableA <-> TableB`) with **`WHEN (pg_trigger_depth() = 0)`** on `CREATE TRIGGER` (or `IF pg_trigger_depth() > 1 THEN RETURN NEW; END IF;`), AND lock rows across tables in a single deterministic order to avoid AB-BA deadlocks.
3. **Cross-Table Running Totals (`AFTER`, Not `BEFORE`, + Parent Reassignment):**
   - Same-table derived columns do NOT need triggers -> use **`GENERATED ALWAYS AS (...) STORED`** (PG 12+, expand-contract on live tables) or **`VIRTUAL`** (PG 18+, zero-rewrite).
   - If forced to maintain a cross-table calculated column via trigger, fire **`AFTER INSERT OR UPDATE OR DELETE`** (never `BEFORE`, so aborted constraints/`BEFORE` triggers don't corrupt deltas), explicitly handle parent-FK reassignment (`IF OLD.parent_id IS DISTINCT FROM NEW.parent_id`, subtract `OLD.val` from `OLD.parent_id` and add `NEW.val` to `NEW.parent_id`), and beware hot-row serialization (prefer append-only + async rollup!).
4. **History / Audit Triggers Under Pooling:** Use `OLD.col IS DISTINCT FROM NEW.col` and per-table history tables (one giant generic audit table does not scale). Because HikariCP + PgBouncer share one DB service role (`current_user`), pass actor ID transaction-locally via `SELECT set_config('app.actor_id', $1, true)` (`is_local = true` auto-resets on `COMMIT`/`ROLLBACK`) and read `current_setting('app.actor_id', true)`.

---

## 4. PostgreSQL Playbooks for Common Schema & Data Refactorings

| Refactoring | Zero-Downtime PostgreSQL Execution & Traps |
|---|---|
| **Rename / Replace / Split / Merge Column** | **6-step expand-contract:** `ADD COLUMN` -> dual-write or `BEFORE INSERT OR UPDATE` sync trigger (`IS DISTINCT FROM`) -> chunked keyset backfill -> switch reads -> stop writing old -> `DROP TRIGGER` + `DROP COLUMN`. Beware lossy type casts (`TEXT -> NUMERIC`); never store phone numbers or postal codes as `INT` (overflows 32-bit `INT`, strips `+` E.164 & leading zeros -> use canonical `TEXT` + `CHECK`). |
| **Drop Column / Table / View** | Audit `pg_depend`, views, triggers, FKs, and late-bound PL/pgSQL bodies (`plpgsql_check` — **not** in `pg_depend`!). Remove `SELECT *` & positional JDBC reads first. Archive data (`CREATE TABLE ... AS SELECT ...`) if retention required. Remember `DROP COLUMN` silently drops composite indexes and burns 1 of 1,600 `attnum` slots. **Before `DROP VIEW`:** verify no row/column security access control (SAC) depended on it — migrate SAC to roles/RLS/`security_barrier`+`security_invoker` views first! |
| **Rename View** | Create new view -> redefine old view as `CREATE OR REPLACE VIEW old_v AS SELECT <explicit cols> FROM new_v;` (eliminates duplicate SQL streams and preserves OID/grants vs. `DROP`+`CREATE`) -> drop old view after transition. |
| **Introduce / Replace Surrogate Key** | Add nullable `bigint GENERATED ALWAYS AS IDENTITY` or PG 18 `uuidv7()` (never hand-rolled `HIGH-LOW` SPs) -> backfill parent + child FK columns -> sync trigger on transition -> `CREATE UNIQUE INDEX CONCURRENTLY` -> 3-step/PG 18 `NOT NULL` -> swap PK via `DROP CONSTRAINT old_pk, ADD CONSTRAINT new_pk PRIMARY KEY USING INDEX new_idx` + migrate child FKs (`NOT VALID`->`VALIDATE`, **plus manual child FK indexes!**). Keep natural key as `UNIQUE` AK for lookups. |
| **Make Column `NOT NULL` / Add `CHECK` or `FK`** | Check NULLs via **`COUNT(*)` or `EXISTS (SELECT 1 ... WHERE col IS NULL)`** (**NEVER `COUNT(col)`**, which always returns `0`!). Check FK orphans via **`NOT EXISTS`** (**NEVER `NOT IN (nullable)`**!). Cleanse/backfill in chunks -> `ADD CONSTRAINT ... NOT VALID` -> `VALIDATE CONSTRAINT` (`SUE`). For `NOT NULL` on PG 12–17, add `CHECK (col IS NOT NULL) NOT VALID` -> `VALIDATE` -> `SET NOT NULL` -> drop helper `CHECK` (PG 18: native `NOT NULL NOT VALID`). Note PostgreSQL has **no `ALTER TABLE ... DISABLE CONSTRAINT`**; use `DROP CONSTRAINT` cleanly. Beware `INITIALLY DEFERRED` FKs queuing millions of pending triggers in RAM on bulk loads. |
| **Type Code -> Boolean Property Flags** | Only when flags are **non-mutually-exclusive** (adding new flags later causes schema churn). In PG 11+, `ADD COLUMN is_x BOOLEAN NOT NULL DEFAULT false` is instant metadata-only! When backfilling nullable booleans, filter `WHERE flag IS DISTINCT FROM TRUE` (**NEVER `WHERE flag != TRUE`**, which skips every `NULL` under 3VL!). |
| **Replace 1:N With Associative Table** | `CREATE TABLE a_b (a_id BIGINT NOT NULL, b_id BIGINT NOT NULL, PRIMARY KEY (a_id, b_id))` + reverse index `(b_id, a_id)` + FKs -> backfill `INSERT ... SELECT` -> dual-write / guarded `pg_trigger_depth()` sync triggers during transition -> migrate joins -> `DROP` old FK column + triggers. |
| **Soft Delete vs. Hard Delete** | **NEVER** use multi-trigger delete-and-reinsert hacks (fires `ON DELETE CASCADE`, breaks FKs, doubles dead tuples). Prefer explicit `UPDATE ... SET deleted_at = now()` with `deleted_at TIMESTAMPTZ NULL` (avoids sentinel dates like `'5000-01-01'`), **partial unique indexes (`WHERE deleted_at IS NULL`)** so deleted rows don't block re-creation, and partial hot indexes. Beware live FKs referencing soft-deleted parents, and remember **soft delete is NOT GDPR erasure** — prefer hard delete + history trigger table where live tables shouldn't retain ghosts. |
| **Read-Only Tables & Lookup Data Updates** | Enforce read-only strictly via least-privilege DB roles (`GRANT SELECT` only — **NEVER** `COMMENT ON`!). Prefer `MATERIALIZED VIEW` + `REFRESH MATERIALIZED VIEW CONCURRENTLY` (refresh duration MUST be `<` refresh interval; expose `last_updated_at`). Filter lookup tables by **immutable code/PK** (never mutable display names like `'Private'` -> `'Private Banking'`), and audit `NOT IN (...)` exclusion queries whenever inserting new lookup rows! |

### Database Smells Triggering Refactoring & Verification Checklist
- **7 Database Smells:** Multipurpose column, multipurpose table, redundant data, tables with too many columns (repeating groups), tables with too many rows (unpartitioned/bloated), "smart" packed columns (positional substrings), and **fear of change** (unknown blast radius — encapsulate DB access behind a single repository boundary and eliminate duplicated SQL).
- **Pre-Deploy Verification:** Run automated database regression tests on isolated ephemeral PostgreSQL sandboxes verifying constraints (negative tests), defaults, RI/cascading deletes, views, triggers/PL/pgSQL branches (`plpgsql_check`), and data-migration/cleansing assertions.

---

## 5. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Running `ALTER TABLE` / `DROP` / `CREATE INDEX` without `lock_timeout` | Queues behind one slow `SELECT` -> FIFO fairness blocks every incoming `SELECT` behind the queued DDL -> connection pool fills -> full outage. | Wrap DDL in `SET LOCAL lock_timeout = '1s'` + retry; use `CREATE INDEX CONCURRENTLY` and `NOT VALID` + `VALIDATE CONSTRAINT`. |
| Deploying new app code before Expand DDL, or skipping expand-contract on a single-app N-instance rolling deploy | Rolling deploy runs `v1` + `v2` pods simultaneously: `v2` queries missing column -> instant 500s; destructive `DROP`/`RENAME` breaks still-draining `v1` pods. | Always execute **Expand DDL -> Chunked Backfill -> Deploy v2 -> Drain all v1 -> Contract DDL** across two releases. |
| Writing sync trigger with `NOT (NEW.a = OLD.a)` or unguarded bidirectional `A <-> B` triggers | `NOT (NULL = 'x')` is `UNKNOWN` (falsy) -> `NULL <-> val` transitions never sync; bidirectional triggers recurse infinitely or AB-BA deadlock. | Use `NEW.a IS DISTINCT FROM OLD.a`; guard cross-table triggers with `WHEN (pg_trigger_depth() = 0)` + canonical lock order. |
| Checking NULLs with `SELECT count(col) WHERE col IS NULL` or backfilling booleans with `WHERE flag != TRUE` | `COUNT(col)` ignores NULLs -> returns `0`; `NULL != TRUE` is `UNKNOWN` -> leaves NULL rows un-updated, crashing `SET NOT NULL`. | Use `COUNT(*)` / `EXISTS (... WHERE col IS NULL)` and `WHERE flag IS DISTINCT FROM TRUE` (or PG 11+ `DEFAULT false NOT NULL`). |
| Nested `BEGIN`/`COMMIT` in migration scripts, volatile `DEFAULT` / `GENERATED STORED` live, or `DEFAULT` partitions | Inner `COMMIT` commits outer txn; volatile default/`STORED` rewrites 100% of table under `ACCESS EXCLUSIVE`; `DEFAULT` partition scans under `AE` and blocks `DETACH CONCURRENTLY`. | Use `SAVEPOINT` + `psql -X -v ON_ERROR_STOP=on`; nullable col + keyset batches + `NOT VALID`/`VALIDATE` (or PG 18 `VIRTUAL`); pre-create partitions with no `DEFAULT`. |
| Soft delete via delete-and-reinsert triggers, or keeping `UNIQUE (email)` unpartitioned | Re-insert fires `ON DELETE CASCADE`/breaks FKs; plain `UNIQUE` blocks re-registration of soft-deleted accounts; fails GDPR erasure. | Explicit `UPDATE ... SET deleted_at = now()` + partial `UNIQUE ... WHERE deleted_at IS NULL` (or hard delete + history trigger + real GDPR purge). |
