# Database, PostgreSQL & SQL Boundary Security

Concrete database-boundary security rules for PostgreSQL 14–18, Exposed/JDBC, and PgBouncer: Extended Query SQLi elimination, dynamic SQL & `SECURITY DEFINER`, 3-valued logic (3VL) & collation traps, FTS/XML hardening, RLS/views/roles, `pg_hba.conf`/PgBouncer auth, DB crypto vs. app AEAD, forensic auditing, and HA control-plane security.

---

## 1. Wire-Protocol SQLi, Parameter Binding & Dynamic Identifiers

- **Extended Query Protocol Separation (OWASP ASVS 5.0):**
  - Enforce PostgreSQL **Extended Query** (`Parse -> Bind -> Execute` / `PQexecParams` / JDBC/Exposed bound parameters) so SQL grammar and bound argument bytes never share a parser message.
  - **Treat data read back from your own database as untrusted** (e.g., `"O'Hara"` read from a profile table and reused in a later query) — always bind second-order values as parameters to eliminate **second-order SQL injection**.
  - **Single-literal & array binding rules:** Never wrap placeholders (`$1`, `?`) in quotes; bind variable-length lists with `= ANY($1::bigint[])` (never string-joined `IN (...)`); escape `LIKE` wildcards (`\`, `%`, `_`) separately from SQL string quoting using `ESCAPE '\'` (e.g., Exposed `LikePattern.ofLiteral()`).
  - **NEVER fall back to string-escaping to work around skewed generic prepared plans:** Use PostgreSQL `plan_cache_mode = force_custom_plan` instead of reverting to concatenated SQL.
  - **In `psql` scripts:** Always escape SQL literals with `:'var'` and identifiers with `:"ident"` (never bare `:var`).
- **Static Allowlists for Dynamic Identifiers & Keywords:**
  - Isolate dynamic table/column identifiers and SQL keywords (`ORDER BY` column + `ASC`/`DESC`) behind an **explicit static allowlist map** (enum/constant map -> hardcoded SQL fragment).
  - **NEVER validate identifiers with `^\w+$` regex alone** — it still allows callers to probe arbitrary sensitive columns or trigger unindexed-sort DoS on non-indexed columns.
- **Zero `SELECT *` & Zero SQL/Credential Leaks:**
  - **Ban `SELECT *` in application queries:** Explicit column projection prevents accidental PII/secret disclosure whenever sensitive columns are added in future schema migrations.
  - **Never print SQL queries** in HTML comments, API error payloads, or client responses, and **never record database credentials in documentation, runbooks, or wikis**.
- **App-Side Password & Reset-Token Storage (NIST SP 800-63B-4):**
  - Hash user passwords strictly in **application code** with **Argon2id** into a `TEXT` PHC-string column — **never** SQL-side hashing or raw `SHA-256`.
  - Mint CSPRNG password-reset tokens stored strictly as `SHA-256` hashes — **never** email temporary plaintext passwords or mint `MD5(timestamp || rand)` tokens.

---

## 2. 3-Valued Logic (3VL), Collations, Constraints & View Security

- **3-Valued Logic (3VL) Authorization & Constraint Bypasses:**
  - **`NOT IN` & `<>` silent bypasses:** `x NOT IN (SELECT col FROM deny_list)` returns **zero rows** if *any* row in the subquery is `NULL`; `WHERE role <> 'blocked'` silently drops rows where `role IS NULL`. Use **`NOT EXISTS`** (or `IS DISTINCT FROM`) and declare authorization/policy columns **`NOT NULL`**.
  - **`CHECK` vs. `WHERE` asymmetry:** SQL `CHECK` constraints **accept `UNKNOWN` (`NULL`)** while `WHERE` drops `UNKNOWN`; partially-`NULL` composite row values evaluate **both** `r IS NULL` and `r IS NOT NULL` to `FALSE` (so `NOT (r IS NULL)` != `r IS NOT NULL`). Keep all security, ownership, and invariant columns `NOT NULL` and verify composite predicates explicitly.
  - **PG 18 `NOT ENFORCED` Constraint Audit:** Audit `pg_constraint.conenforced` across migrations and catalogs so security or integrity constraints are never left silently unenforced (`NOT ENFORCED`).
- **Deterministic Collations & `CHAR(n)` Trap:**
  - Nondeterministic ICU collations (`deterministic = false`) and fixed-width `CHAR(n)` (`PAD SPACE` semantics) cause distinct byte strings to compare equal, causing `DISTINCT`, `GROUP BY`, and `UNIQUE` indexes to pick arbitrary representatives.
  - Pin deterministic collations (**`C.UTF-8`**) on keys, identifiers, usernames, and auth/lookup columns, and canonicalize Unicode (NFC) and case explicitly on write.
- **Security Views (`security_barrier` + `security_invoker` + `CASCADED CHECK OPTION`):**
  - Regular views execute as the **view owner** (silently bypassing caller RLS!) and allow unprivileged callers to push a `COST 0.00000001` PL/pgSQL predicate ahead of the view's `WHERE` clause to exfiltrate hidden rows via `RAISE` or division-by-zero errors.
  - Declare all filtering/security views with **BOTH** `WITH (security_barrier = true, security_invoker = true)` (PostgreSQL 15+).
  - On **writable** filtered/security views, additionally mandate **`WITH CASCADED CHECK OPTION`** (**NEVER `LOCAL`**) so `INSERT`/`UPDATE` writes cannot violate base or outer view predicates or vanish out of scope.
- **Schema-Refactoring Access-Control Preservation & Read-Only Tables:**
  - Before dropping any view that enforced row/column security access control (SAC), migrate its enforcement to explicit least-privilege roles, RLS (`ENABLE` + `FORCE`), or replacement `security_barrier`+`security_invoker` views so direct table access cannot bypass prior restrictions.
  - Enforce read-only tables strictly via DB role privileges (`GRANT SELECT` only) — **NEVER** via SQL `COMMENT` ("trust developers").

---

## 3. PostgreSQL Functions, Dynamic `EXECUTE`, Untrusted PLs, FTS & XML

- **`SECURITY DEFINER` Function Hardening (Atomic Creation):**
  - PostgreSQL defaults to `SECURITY INVOKER` and grants `EXECUTE` on every newly created function/procedure to **`PUBLIC`** by default.
  - Prefer `SECURITY INVOKER` with explicit minimal grants. Whenever **`SECURITY DEFINER`** is strictly required, wrap **all three steps in one atomic `BEGIN ... COMMIT` transaction** so no race window exposes `PUBLIC` execution:
    1. `CREATE FUNCTION ... SECURITY DEFINER SET search_path = pg_catalog, <explicit_trusted_schema>, pg_temp` (**always pin `pg_temp` last** — omitting `pg_temp` lets PG search `pg_temp` implicitly first, enabling object-shadowing privilege escalation; omit `<explicit_trusted_schema>` if non-owners can create objects in it).
    2. `REVOKE ALL ON FUNCTION ... FROM PUBLIC;`
    3. `GRANT EXECUTE ON FUNCTION ... TO <minimal_role>;`
- **Dynamic SQL Inside Functions (`EXECUTE`):**
  - Never concatenate untrusted values into dynamic SQL — including values extracted from JSON payloads via `json_each_text(...)`.
  - Always bind values with parameterized **`EXECUTE ... USING $1, $2`**, or use `format('%I = %L', ...)` strictly over **allowlisted identifiers**, and escape `LIKE` wildcards (`\`, `%`, `_`) separately from SQL literal quoting.
- **Untrusted Procedural Languages & Extensions (Superuser-Equivalent OS Boundary):**
  - Treat untrusted procedural languages (**`plpython3u`**, **`plperlu`**, **`pltclu`**) as full **OS-level code execution under the `postgres` OS user** bypassing every PostgreSQL access control — keep superuser-only and disable on managed/application DBs.
  - Inside any PL/Python or PL/Perl SPI query (`plpy.execute` / `spi_exec_query`), always use prepared statements (**`plpy.prepare`** + bind array) — never string-interpolate parameters.
  - Treat third-party **PGXN C extensions** and predefined server-IO roles (**`pg_read_server_files`**, **`pg_write_server_files`**, **`pg_execute_server_program`**) as **superuser-equivalent OS and supply-chain trust boundaries**.
- **PostgreSQL Full-Text Search (FTS) & `xml` Column Hardening:**
  1. **NEVER pass raw untrusted user search input to `to_tsquery()`:** Malformed syntax raises SQLSTATE `42601` -> uncaught `500` DoS; always use **`websearch_to_tsquery()`** or **`plainto_tsquery()`**.
  2. **NEVER render `ts_headline()` directly into HTML without escaping/sanitizing untrusted source text:** `ts_headline()` injects `<b>...</b>` tags *without* HTML-escaping the underlying document content -> **stored/reflected XSS**. Pass custom non-HTML delimiters + strict output HTML encoding, or sanitize HTML explicitly.
  3. **Avoid storing untrusted XML in PostgreSQL `xml` columns:** PostgreSQL performs no DTD/XSD validation, client/server character-encoding transcoding can silently invalidate XML prolog encoding declarations, and downstream app DOM/SAX parsers inherit XXE/memory hazards -> prefer **`JSONB`**.

---

## 4. Roles, RLS, `pg_hba.conf`, PgBouncer, DB Crypto & Control-Plane Ops

- **Superuser Ban, Ownership, `public` Schema & RLS Governance:**
  - **NEVER run application traffic as PostgreSQL superuser** (superusers bypass all RLS policies), and **NEVER let a superuser own application databases or views** (superuser-owned views bypass caller RLS, and accidental `SECURITY DEFINER` helpers escalate directly to superuser). Assign **one dedicated least-privilege DB user per application**, **drop unused stored functions/procedures and stale privileges**, and isolate **shared multi-service schemas** with RLS + per-service roles (avoid coarse table-wide read exposure across services sharing a database).
  - Explicitly run **`REVOKE CREATE ON SCHEMA public FROM PUBLIC;`** on every database upgraded from PostgreSQL `<= 14` (default revocation landed in PG 15).
  - Always pair **`ENABLE ROW LEVEL SECURITY`** with **`FORCE ROW LEVEL SECURITY`** so table owners cannot silently bypass policies.
  - **Column `REVOKE` no-op trap:** `REVOKE SELECT (col) ON t FROM r` **silently no-ops** when `r` holds a table-level `GRANT SELECT ON t` -> revoke table-level `SELECT` first, then explicitly `GRANT SELECT (safe_cols)`.
  - **Attribution & GDPR Role Separation:** Use `NOINHERIT` personal login roles + `NOLOGIN` task roles + explicit `SET ROLE` so `session_user` preserves personal audit attribution. Separate operational **`ops_dba`** (`pg_monitor`, `pg_signal_backend`, PG 17 `pg_maintain`) from data-accessing **`app_dba`** (`pg_read_all_data`, `pg_write_all_data`).
- **Network Binding, `pg_hba.conf`, CLI Hygiene & PgBouncer `CVE-2025-2291`:**
  - **Network:** Never set `listen_addresses = '*'` — bind explicit private interface IPs behind a host firewall.
  - **`pg_hba.conf` ordering & auth bans:** Rules are **first-match-wins** — place strict `hostssl` CIDR/role rules at top (never top-of-file non-TLS `0.0.0.0/0` catch-alls; use `all` instead of IPv4-only `0.0.0.0/0` for lockdowns). **Ban `trust` everywhere — even on private subnets and `localhost`.**
  - **CRITICAL `trust + clientcert=1` escalation trap:** **NEVER** pair `trust` with `clientcert=1` (`verify-ca`) — it validates only the CA signature and ignores CN-to-role match, letting **any** CA-signed cert log in as superuser! Use `cert` (with `map=`) or `scram-sha-256 clientcert=verify-full`.
  - **TLS, credentials & PG 18 auth:** Keep `sslcompression = 0` (CRIME/BREACH + WALSender CPU), require client `sslmode=verify-full` + `sslrootcert`, enforce `chmod 0600 ~/.pgpass` (never `PGPASSWORD` env vars or plaintext `ALTER USER ... PASSWORD`), and **never pass `psql -W`/`--password`** (prompts even against passwordless `trust` servers and silently accepts wrong passwords, masking missing auth). Migrate off deprecated PG 18 **`md5`** auth to **`scram-sha-256`** or PG 18 native **`oauth`**.
  - **PgBouncer `CVE-2025-2291` (`< 1.24.1`):** Older default/custom `auth_query` SQL ignored `rolvaliduntil` (`VALID UNTIL`), allowing expired DB passwords to authenticate -> require **PgBouncer `>= 1.24.1`** and include explicit `(rolvaliduntil IS NULL OR rolvaliduntil > now())` in any custom `auth_query`.
- **App-Side AEAD Over DB-Side `pgcrypto` & RFC 9562 `UUIDv7` Privacy:**
  - **Reject DB-side `pgcrypto` key-in-SQL / on-disk key / unpinned `SECURITY DEFINER` recipes** — they leak plaintext and keys into SQL logs, `pg_stat_activity`, and WAL, and invite `search_path` hijacks. Use **app-side AEAD (`AES-256-GCM` + `(table, column, row_id, kid)` AAD)** backed by KMS/HSM, plus **KMS-keyed `HMAC-SHA256` blind indexes** for exact-match lookups.
  - **RFC 9562 `UUIDv7` privacy:** Raw `uuidv7()` embeds ~ms-precision creation timestamps — **never** expose raw UUIDv7s externally when creation timing or volume is sensitive, and **never** use UUIDv7 as a secret capability token.
- **Forensic DB Auditing, HA Control-Plane Hardening & Anti-IP-Leak Static Analysis:**
  - **Forensic auditing:** `log_statement` misses nested SQL inside functions and `DO` blocks -> deploy **`pgaudit`** (session + per-column object auditing) shipped off-host to an immutable SIEM. Audit SQL successes, failures, **syntax errors / injection indicators**, PII/critical-object access, DB user/privilege/stored-code/binary changes, and OS file/config changes — **correlate DDL/privilege changes to reviewed migrations** and alert on unexplained drift. Record **affected-data IDs** on destructive data changes and require a **pre-deployment DB security/compliance review** gate. For tamper-evident row/schema forensics across DDL changes, pair append-only privilege-separated audit tables with **`hstore(NEW) - hstore(OLD)`** diffs or **`pgMemento`** (recording `txid`, `application_name`, and DDL versioning).
  - **SELinux & HA control-plane APIs:** **NEVER disable Linux SELinux** to work around HA tooling startup errors, and **NEVER expose plaintext/unauthenticated `etcd` (`2379`/`2380`) or Patroni REST (`8008`)** control-plane APIs — enforce TLS/mTLS + authentication on all DCS and HA orchestration endpoints.
  - **No public online linters / consumer LLM pastes:** **NEVER paste proprietary schemas, SQL queries, or internal source code** into public third-party online linters or consumer LLM chats (uploads IP under external retention/training ToS); run local/self-hosted static analysis (**`SQLFluff`**, **`squawk`**, **`plpgsql_check`**).

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack / Failure Trace | Sound Fix |
|---|---|---|
| `SECURITY DEFINER` without atomic `REVOKE PUBLIC` + pinned `search_path` | New function is `EXECUTE`-able by `PUBLIC`; attacker creates shadowing operator/table in `pg_temp` (searched first when omitted) -> escalates to definer/superuser. | Atomic txn: `CREATE FUNCTION ... SECURITY DEFINER SET search_path = pg_catalog, <schema>, pg_temp`, `REVOKE ALL FROM PUBLIC`, `GRANT EXECUTE` to minimal role. |
| Concatenate DB-read value, JSON value (`json_each_text`), `^\w+$` `ORDER BY`, or fallback escaping into SQL | Second-order SQLi via stored `"O'Hara"`; JSON payload injects into `EXECUTE`; `^\w+$` leaks secret columns or causes unindexed sort DoS. | Extended Query bound params (`= ANY($1::bigint[])`), `EXECUTE ... USING`, static allowlist map for identifiers/sort, `plan_cache_mode = force_custom_plan`, `ESCAPE '\'` for `LIKE`. |
| `WHERE user_id NOT IN (SELECT id FROM banned)` or `role <> 'blocked'` on nullable columns | Single `NULL` in `banned` makes `NOT IN` return 0 rows; `NULL` role silently bypasses `<>` / `CHECK` accepts `UNKNOWN`. | Use `NOT EXISTS` / `IS DISTINCT FROM`, declare authz/constraint columns `NOT NULL`, audit PG 18 `pg_constraint.conenforced`. |
| Filtering view without `security_barrier` + `security_invoker` + `CASCADED CHECK OPTION` | View runs as owner bypassing RLS; attacker pushes `COST 0.00000001` PL/pgSQL `RAISE` predicate to exfiltrate hidden rows; writable `LOCAL` view lets writes bypass base predicate. | Declare views `WITH (security_barrier = true, security_invoker = true)` + `WITH CASCADED CHECK OPTION`; migrate SAC before `DROP VIEW`. |
| Raw user input in `to_tsquery()`, unescaped `ts_headline()` in HTML, or untrusted XML in `xml` column | Syntax error `42601` causes 500 DoS; `ts_headline` injects `<b>` without escaping `<script>` -> XSS; transcoding breaks XML prolog & downstream parsers hit XXE. | Use `websearch_to_tsquery`/`plainto_tsquery`, non-HTML `ts_headline` delimiters + output encoding/sanitization, prefer `JSONB` over `xml`. |
| `pg_hba.conf` `trust clientcert=1`, `listen_addresses='*'`, `psql -W`, or PgBouncer `< 1.24.1` | Any CA-signed cert logs in as superuser (`verify-ca` ignores CN); `psql -W` hides broken `trust`; CVE-2025-2291 lets expired DB passwords authenticate. | `hostssl` first-match + `cert map=` or `scram-sha-256 clientcert=verify-full`; bind private IPs; ban `trust`/`-W`/`md5`; PgBouncer `>= 1.24.1` checking `rolvaliduntil`. |
| DB-side `pgcrypto` key-in-SQL, nondeterministic ICU collation on keys, or exposed raw `uuidv7()` | SQL logs/`pg_stat_activity`/WAL leak keys & plaintext; distinct tokens collide under `UNIQUE`; raw `uuidv7()` leaks creation timestamps/volume. | App-side AEAD (`AES-256-GCM` + row/col AAD) + KMS HMAC blind indexes; `C.UTF-8` deterministic keys; never expose raw `uuidv7()` when timing is sensitive or as capability. |
| Disable SELinux for HA, leave `etcd`/`Patroni` open, or paste SQL into public online linters | Compromised HA node gains root/DCS takeover via `2379`/`8008`; proprietary schema/SQL IP leaked to 3rd-party servers. | Keep SELinux enforcing; require TLS/mTLS + auth on `etcd`/`Patroni`; run local `SQLFluff`/`squawk`/`plpgsql_check`; ship `pgaudit` + `hstore` diff/`pgMemento` off-host. |
| Enable `postgis.gdal_enabled_drivers='ENABLE_ALL'`, pass DB passwords on CLI flags, or expose dynamic `geometry_columns` / `plpython3u` file I/O | GDAL VSI/network drivers create DB-side SSRF & LFI; `pgsql2shp -P`/`PGPASSWORD`/conn strings leak in `/proc/<pid>/cmdline`; `plpython3u` path concat overwrites OS files as `postgres`; unrestricted `plv8` `eval()` or arbitrary `geometry_columns` selectors leak tables/PII. | Restrict `postgis.gdal_enabled_drivers` to minimal explicit allowlist (`'PNG GTiff'`) & `postgis.enable_outdb_rasters=false`; use `0600 ~/.pgpass`/mTLS/IAM; ban untrusted PL file I/O & `eval()`; gate `pg_tileserv`/`pg_featureserv`/GeoJSON behind authenticated routes with static `(table, column)` allowlists, read-only role, `(z, x, y)` bounds & sanitized errors. |
