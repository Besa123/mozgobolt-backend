# Schema Integrity, Ledgers, Security, Privacy & Data Lifecycle

## 1. Surrogate Keys, Types, Collations & Horizon Limits

- **Immutable Surrogate Primary Keys + Natural Uniqueness:** Always key user/account/entity tables on internal immutable `UUID` (prefer time-ordered **RFC 9562 `UUIDv7`** for B-tree locality and append-only correlation) or 64-bit `BIGINT`. **NEVER** use human names, recyclable emails, phone numbers, or national IDs/SSNs (typo-prone, reissuable post-fraud) as PKs. **Surrogate PKs do NOT normalize a table or prevent duplicate real-world entities** — pair surrogate PKs with `UNIQUE` constraints on natural/business keys where duplicates signify corruption; conversely, immutable universal codes (e.g., ISO/IATA codes) avoid extra joins when used directly, and unreferenced leaf tables with clean natural composite PKs do not need redundant surrogate IDs.
- **No EAV or Monolithic `JSONB` for Structured Entities:** Store queried, typed domain attributes in relational columns with `CHECK`/`FK` constraints — never EAV text tables or all-in-one `JSONB` blobs (which break type checks, B-tree range/date/`LIKE` indexing, and multi-hierarchy updates). Reserve `JSONB` for genuinely opaque external whole-document payloads and promote searched fields to typed columns.
- **Unicode Names & UTF-8 Byte Limits:** Store person names as a single opaque Unicode `TEXT` (`full_name`) + optional greeting (no forced first/last split or ASCII constraints). Never confuse character count with UTF-8 byte length on column/buffer/index limits.
- **Pinned Collations & Locales:** Pin explicit deterministic collations (or `C`/`C.UTF-8` where bitwise ordering is intended) rather than inheriting mutable host OS locales; remember nondeterministic ICU collations disable B-tree deduplication (`allequalimage = f`). Prefer open durable data formats over proprietary blobs to survive long-term retention.
- **32-Bit Counter & Y2K38 Horizon Audits:**
  - Use `BIGINT` (`BIGSERIAL` / `GENERATED ALWAYS AS IDENTITY` as `BIGINT`) for all sequences/IDs — alert well before any legacy 32-bit `INT_MAX` (`2,147,483,647`) sequence wraparound.
  - Audit all timestamp columns and Unix-epoch integers against **Y2K38 (`2038-01-19`)** 32-bit signed overflow; store instants in PostgreSQL `TIMESTAMPTZ` (64-bit microsecond UTC).
- **Exact Money Arithmetic:** **NEVER** store or compute money with `float4`/`float8` (`real`/`double precision`). Use exact `NUMERIC(p, s)` or integer minor units (`BIGINT` cents/fillér — also preserves B-tree deduplication!) paired with an explicit ISO 4217 `currency_code` column (`Conceptual Whole`).

---

## 2. Ledgers, Idempotency, Concurrency & State Invariants

- **DB-Enforced Double-Entry & Dual-Register Invariants:**
  - Enforce zero-sum accounting (`SUM(debits + credits) == 0` per balanced journal transaction) and dual-register consistency (`ascending_counter + descending_counter == total_limit`) via database constraints, triggers/validated transaction procedures, and automated reconciliation checks — **never UI-only or app-only skins**.
  - Periodically reconcile internal ledger balances against independent external truth (externally balanced books can still mask fictitious entities).
- **Defeating Read-Modify-Write TOCTTOU:**
  - Guard balance/quota/state transitions with transactional `SELECT ... FOR UPDATE` (or `FOR NO KEY UPDATE`), conditional optimistic locking (`UPDATE ... SET version = version + 1 WHERE id = $1 AND version = $2`), or `EXCLUDE USING gist` for non-overlapping reservations.
- **Fresh Per-Attempt Idempotency Keys:**
  - Persist client/operation idempotency keys under `UNIQUE (tenant_id, idempotency_key)` strictly decoupled from human invoice/paperwork reference numbers (reusing human refs across retries causes silent duplicate-payment drops!).
- **Two-Phase Server-Side Single-Use Redemption:**
  - Enforce single-use vouchers, invitations, and tokens via explicit two-phase state transitions (`ISSUED/GREYLISTED -> CONSUMED/BLACKLISTED`) atomically at authoritative server redemption time (`UPDATE ... WHERE token_hash = $1 AND state = 'ISSUED' RETURNING ...`), never brittle client issue/print time.
- **Persistence vs. Domain Separation:**
  - Separate persistence records/DAOs from domain entities; keep entity constructors private/validated and re-validate cross-field invariants on DB load whenever the database is shared or not strictly single-app-owned. Use lock-free immutable Entity Snapshots under high read concurrency.

---

## 3. Lifecycle, Soft-Delete Trap, Ephemeral Tables & Query Bounds

- **Soft-Delete Trap (Live Purge + Cold Backup + Grace Window):**
  - **NEVER** keep deleted accounts/records in live OLTP tables behind an `is_deleted` / `to_be_deleted` flag — forcing *every* query, join, report, and batch job to filter it guarantees a single missed predicate will leak data or email a deleted user!
  - Instead: snapshot to isolated cold/offline recovery storage and **purge immediately from live tables**.
  - Pair irrevocable cross-table/backup/DR destruction (including payment/replica stores so partial-delete bugs cannot resurrect records) with a short **authenticated grace window** to stop rogue or accidental catastrophic wipes.
- **High-Churn Ephemeral Tables:**
  - Always index expiry timestamps on ephemeral tables (`CREATE INDEX idx_tokens_expiry ON tokens (expiry_at);`) paired with scheduled batched purge jobs (`LIMIT N FOR UPDATE SKIP LOCKED`) to prevent unbounded storage-exhaustion DoS.
  - Always bound list/audit queries with explicit `LIMIT` and time-window predicates, and execute via prepared statements (SQLi elimination + query-plan reuse).
- **Single-Query Uniform Lookup (Anti-Timing Oracle):**
  - Collapse sequential existence-then-match queries (`SELECT id FROM users WHERE phone = $1` -> if found `SELECT ... FROM accounts WHERE user_id = $2`) into a **single query** so database latency deltas cannot serve as a membership/account-enumeration timing oracle.

---

## 4. Relational ACLs, Audit Tables, RLS Precedence & BMA Record Splitting

- **ACL Tables vs. `audit_log` Foreign-Key Rule:**
  - **ACL / permission tables:** Enforce composite primary keys (`PRIMARY KEY (space_id, user_id)`) and strict `FOREIGN KEY` constraints; pair entity creation with its initial owner ACL grant inside **one atomic DB transaction**.
  - **`audit_log` tables:** **Deliberately OMIT foreign keys** so malformed/unknown-user attack attempts and post-deletion events still persist reliably without FK-rejection drops!
  - Separate audit-log storage/I/O from OLTP I/O (separate tablespace/volume or dedicated store) so heavy audit/analytics queries cannot cause OLTP I/O contention DoS; emit DB DDL and bulk-export audit logs for target-acquisition visibility.
- **Day-1 RLS Precedence, `RETURNING *` Parity, View Barriers & BMA Maximal-ACL Record Splitting:**
  - Design PostgreSQL Row-Level Security (`CREATE POLICY` permissive OR'd vs. restrictive AND'd; zero policies = default-deny) cleanly on **Day 1**. **Table owners bypass RLS unless `ALTER TABLE t FORCE ROW LEVEL SECURITY;` is explicitly set!** (`SUPERUSER` and `BYPASSRLS` always bypass.) **`INSERT/UPDATE ... RETURNING *` evaluates BOTH the write `WITH CHECK` policy AND the `SELECT` `USING` policy** — if `SELECT` `USING` excludes the written row, `RETURNING *` fails with an RLS violation!
  - **Filtering View Hardening:** Regular views run as the **view owner** (silently bypassing caller RLS!) and allow malicious callers to push `COST 0.00000001` PL/pgSQL predicates ahead of view filters to exfiltrate hidden rows via `RAISE`/division-by-zero errors! Always declare security views **`WITH (security_barrier = true, security_invoker = true)`** (PG 15+; only superuser `LEAKPROOF` functions push past a security barrier).
  - **Table-vs-Column `REVOKE` No-Op Trap & Schema `CREATE` Rule:** `GRANT SELECT ON t TO r; REVOKE SELECT (pii) ON t FROM r;` silently no-ops because table-level and column-level ACLs are independent -> `REVOKE SELECT ON t FROM r;` then explicitly `GRANT SELECT (safe_cols)` (note column-level grants break `SELECT *`) and verify with `has_column_privilege()` and `aclexplode()`. `ALTER TABLE RENAME` requires schema `CREATE` even for the table owner; `TRUNCATE` is separate from `DELETE` because it acquires `ACCESS EXCLUSIVE`; PG 15 supports partial-column `ON DELETE SET NULL (col2, col3)` on composite FKs.
  - **BMA Record Splitting:** Split sensitive domains into separate ACL/RLS-bearing tables where each table holds the maximal fact set sharing one access policy — never bundle operational/admin scheduling metadata with highly sensitive PII/clinical/financial records in one table.
  - Treat contact, address, payout, and device-binding metadata as security-critical **audited** data items (not casual profile fluff).
  - **Private-Search Index Exclusion:** Physically exclude private/restricted attributes from public search indexes (`tsvector`, `pg_trgm`, autocomplete tables) — never rely solely on post-search filtering.
- **Role Governance, `pg_hba.conf`, Predefined Roles & `pgaudit`:**
  - **Auth, Network, CLI & TLS (`pg_hba.conf` + `listen_addresses`):** Bind `listen_addresses` strictly to explicit private interface IPs + host firewall (**NEVER `listen_addresses = '*'`**). `pg_hba.conf` is first-match-wins: put strict `hostssl` CIDR/role rules at top (never top-of-file non-TLS `0.0.0.0/0`; use `all` rather than IPv4-only `0.0.0.0/0` for lockdowns), **NEVER use `trust` in production** (not even on `localhost` or private subnets — any compromised host/process gets unauthenticated access), keep `sslcompression = 0` (CRIME/BREACH), require client `sslmode=verify-full` + `sslrootcert`, use `scram-sha-256` (PG 18 deprecates `md5` and adds `oauth`; PG 17 adds `sslnegotiation=direct`), and **NEVER pair `trust` with `clientcert=1` (`verify-ca`)** — it verifies only the CA signature and ignores CN-to-role match, letting any CA-signed cert login as superuser! Use `cert` (with `map=`) or `scram-sha-256 clientcert=verify-full`. **NEVER pass `psql -W`/`--password`** (forces client prompt even against passwordless `trust` servers and silently accepts wrong passwords, masking missing auth — let the server prompt iff auth is enforced). Change passwords via `psql \password` (client-side SCRAM hashing; never plaintext `ALTER USER ... PASSWORD` or `PGPASSWORD`).
  - **Role Attributes, Ownership, `public` Schema & PG 15–17 Predefined Roles:** **NEVER let a superuser own operational databases, schemas, or views**, and never put app tables in the default `postgres` DB (superuser-owned views bypass caller RLS, and accidental `SECURITY DEFINER` helpers escalate to superuser). Explicitly run **`REVOKE CREATE ON SCHEMA public FROM PUBLIC;`** on any database upgraded from PG <= 14 (default revocation landed in PG 15), and remove untrusted writable schemas from `search_path`. Role attributes (`SUPERUSER`, `CREATEDB`, `CREATEROLE`, `REPLICATION`, `BYPASSRLS`) are **never inherited** (require explicit `SET ROLE`). Use `NOINHERIT` personal login roles + `NOLOGIN` group/task roles + `SET ROLE` so `session_user` preserves audit attribution. In PG 15+, delegate specific GUCs via `GRANT SET ON PARAMETER <guc> TO <role>`; in PG 16+, `CREATEROLE` requires `ADMIN OPTION` on target roles (`GRANT ... WITH {ADMIN|INHERIT|SET}`). Use predefined roles: `ops_dba` (`pg_monitor`, `pg_signal_backend`, PG 17 `pg_maintain`), `app_dba` (`pg_read_all_data`, `pg_write_all_data`), `backup_user` (`pg_read_all_data` / `REPLICATION` + `pg_checkpoint`), PG 16 `pg_use_reserved_connections`. Treat `pg_read_server_files`, `pg_write_server_files`, `pg_execute_server_program`, untrusted PL languages (`plpython3u`/`plperlu`/`pltclu`), `adminpack` (removed PG 17), and unvetted PGXN C extensions as **superuser-equivalent OS trust boundaries**!
  - **Role Lifecycle & Default Privileges:** Disabling login (`ALTER USER u NOLOGIN;`) does NOT kill live sessions (terminate explicitly). To drop a role cleanly without dropping its data, run **`REASSIGN OWNED BY old TO new;` THEN `DROP OWNED BY old;`** in **every database** before `DROP ROLE`. Always specify **`FOR ROLE <creator>`** on `ALTER DEFAULT PRIVILEGES FOR ROLE app_migrator IN SCHEMA ...` (otherwise applies only to the issuing role!).
  - **Multitenancy Isolation Spectrum:** Choose deliberately across: (1) separate K8s/CNPG clusters (strongest CPU/RAM/I/O/upgrade blast-radius isolation), (2) multiple PG clusters/ports, (3) separate DBs (`BEGIN; REVOKE CONNECT ON DATABASE d FROM PUBLIC; GRANT CONNECT ON DATABASE d TO owner; COMMIT;`), (4) multiple schemas (catalog bloat past tens of thousands of objects), (5) shared schema + `ENABLE`/`FORCE` RLS (zero resource isolation).
  - **SQL Auditing (`pgaudit`):** `log_statement` misses SQL inside functions/`DO` blocks and logs rolled-back DDL/DML -> deploy **`pgaudit`** (session + silent per-column PII object auditing via `pgaudit.role`) and forward logs off-host to immutable SIEM.
- **PL/pgSQL Function Privilege Hardening:** PostgreSQL defaults to `SECURITY INVOKER` and grants `EXECUTE` on new functions/procedures to `PUBLIC` by default! Prefer `SECURITY INVOKER` + explicit `GRANT`s; when **`SECURITY DEFINER`** is strictly required, pin `SET search_path = pg_catalog, <trusted_schema>, pg_temp` (putting `pg_temp` explicitly **last** prevents PG from implicitly searching `pg_temp` first; use `pg_catalog, pg_temp` if `<trusted_schema>` is writable by non-owners) AND wrap `CREATE FUNCTION`, `REVOKE ALL ON FUNCTION ... FROM PUBLIC;`, and `GRANT EXECUTE` inside **one atomic `BEGIN ... COMMIT` transaction** so no race window exposes `PUBLIC` execution. In dynamic SQL (`EXECUTE`), always bind values via `EXECUTE ... USING $1, $2` (or `format('%I = %L')` strictly over allowlisted identifiers) — never concatenate untrusted/JSON strings. **NEVER** implement column encryption via DB-side `pgcrypto` key-in-SQL / on-disk keys / unpinned `SECURITY DEFINER` (leaks plaintext to SQL logs/`pg_stat_activity`/WAL -> use app-side AEAD + KMS below).
- **Avoid Rigid Taxonomies:** Do not ossify rapidly evolving social/privacy contexts into rigid enum/schema hierarchies that force unsafe over-sharing workarounds.

---

## 5. Column Encryption, Privacy Linkability, Provenance & Disclosure Bounds

- **Column AEAD with Context AAD & Blind Indexes:**
  - When encrypting sensitive columns at the app/DB boundary, bind **`(table_name, column_name, row_id, key_id)`** into AEAD **Associated Data (AAD)** so an attacker with DB write access cannot transplant ciphertext from another row/column!
  - **Low-Entropy PII Rule:** **NEVER** bare-hash (or unkeyed salted-hash) finite-domain/low-entropy PII (SSNs, phone numbers, emails — trivially GPU-reversed). Use **KMS-keyed `HMAC-SHA256` blind indexes** for exact equality lookups, or probabilistic per-row AEAD with unique nonces.
- **4-Level DB Linkability Spectrum & `Dissociate + Mix`:**
  - Stripping `user_id` FKs does **NOT** make tables unlinkable if they share cleartext attributes (`email`, `address`, `ship_to_address`, `dob`).
  - Achieving *Pseudonymized & Not Linkable* requires: (1) opaque random surrogate IDs; (2) zero shared cleartext attributes across tables (use probabilistic AEAD with unique per-row nonces so identical addresses produce distinct ciphertexts, or KMS-keyed `HMAC-SHA256` join tables); (3) coarsened long-term traits (age bracket vs. exact DOB); (4) scheduled profile TTL purges.
  - **Pair `Dissociate` with `Mix`:** Splitting tables without randomizing insertion/row order or replacing sequential IDs lets attackers re-link rows by physical order (`ctid`) or timestamp/volume correlation. Also strip relationship-revealing descriptive labels.
- **Second-Order Read Validation & Provenance Tombstones:**
  - Validate data read back from shared databases/caches (not only HTTP ingress) to block second-order injection/corruption.
  - Store per-field provenance **`(source_id, observed_at, user_corrected_override)`** + sticky override tombstones so recurring third-party batch ingests cannot silently overwrite verified user corrections.
  - Configure probabilistic entity-resolution/record-matching pipelines to **favor false negatives over false positives** on ambiguous matches to prevent cross-user record corruption.
- **Statistical Disclosure Bounds on Analytical SQL Views:**
  - Stripping direct IDs or enforcing only a minimum group-size floor (`HAVING COUNT(*) >= 3`) is broken (vulnerable to complement/tracker queries).
  - Enforce **both** lower and upper query-set bounds $t \le |Q| \le N - t$ ($t \ge 3$), account for general trackers whenever $n < N/4$ and $2^m - 1$ complementary cell-suppression blowup, and apply formal Differential Privacy or pre-aggregated/perturbed releases for external analytics.

---

## 6. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Live `is_deleted` soft-delete flag on `users` | One new reporting query or marketing job omits `WHERE NOT is_deleted` -> leaks PII or emails deleted users. | Snapshot to cold/offline archive and purge immediately from live tables (+ authenticated grace window before irrevocable wipe). |
| Encrypting column with AEAD without row/column AAD | Attacker copies ciphertext from VIP row into own row -> app decrypts VIP secret under attacker's session. | Bind `(table, column, row_id, kid)` in AEAD AAD; verify tag before plaintext release. |
| Bare `SHA-256(email)` or `SHA-256(salt \|\| phone)` lookup index | Finite phone/email space is GPU-exhausted in seconds -> full table deanonymized. | Use KMS-keyed `HMAC-SHA256` blind indexes; never unkeyed hashes over finite domains. |
| Adding `FOREIGN KEY (user_id)` to `audit_log` | Unauthenticated/spoofed `user_id` probe fails FK constraint -> attack attempt is dropped from audit trail. | Omit FKs on `audit_log`; isolate audit I/O from OLTP I/O. |
| Reusing invoice/order number as idempotency key | Legitimate retry or second installment shares paperwork ref -> silently dropped or double-charged. | Require fresh per-attempt `UNIQUE (tenant_id, idempotency_key)` decoupled from business refs. |
| Sequential `SELECT user -> SELECT account` lookup on login/reset | Missing user returns in 1ms, existing user takes 4ms -> membership enumeration timing oracle. | Collapse into a single uniform query + constant-time downstream work. |
| `hostssl ... trust clientcert=1` in `pg_hba.conf`, or filtering view without `security_barrier`/`security_invoker` | `clientcert=1` (`verify-ca`) skips CN match -> any CA-signed cert connects as `postgres`; cheap PL/pgSQL `WHERE` predicate exfiltrates hidden view rows & owner-run view bypasses RLS. | Use `cert` / `scram-sha-256 clientcert=verify-full`; declare views `WITH (security_barrier = true, security_invoker = true)` + `FORCE ROW LEVEL SECURITY`. |
| `GRANT SELECT ON t TO r; REVOKE SELECT (pii) ON t FROM r;` or `ALTER DEFAULT PRIVILEGES` without `FOR ROLE` | Column `REVOKE` silently no-ops against table grant exposing `pii`; future tables created by `app_migrator` get zero `GRANT`s. | `REVOKE SELECT ON t` then explicit `GRANT SELECT (safe_cols)`; always specify `FOR ROLE <creator>` on `ALTER DEFAULT PRIVILEGES`. |
