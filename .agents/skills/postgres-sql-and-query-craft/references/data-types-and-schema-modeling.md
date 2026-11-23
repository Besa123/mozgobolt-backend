# Data Types, Modern PG Constraints & Schema Modeling

## 1. Encoding, Collations & Character Types

### Encoding & Built-in `C.UTF-8` Collation (PG 17+)
- **Always `ENCODING 'UTF8'`; NEVER `SQL_ASCII`:** `SQL_ASCII` disables byte validation, mixing incompatible encodings in one column and causing unrecoverable decode corruption. `client_encoding` transparently transcodes and fails loudly on unmappable code points.
- **OS `libc` Collation Drift vs. PG 17 Built-in `C.UTF-8` (`pg_c_utf8`):**
  - OS `libc` collations (`en_US.UTF-8`) differ between macOS/Linux and change across OS glibc upgrades, silently changing sort order and corrupting B-tree index invariants across OS upgrades or heterogeneous-OS logical replicas.
  - **PG 17+ `LOCALE_PROVIDER builtin BUILTIN_LOCALE 'C.UTF-8'` (or column `COLLATE "C.UTF-8"`):** Immutable (tied to PG release, immune to OS upgrades), strict Unicode code-point order, valid UTF-8, and near-`C` speed.
  - **Selection rule:** Use built-in `C.UTF-8` for internal keys, identifiers, CI fixtures, and cross-OS replicas; use **named ICU collations** for user-facing linguistic sorting (code-point order sorts accented characters after ASCII).

### `TEXT` over `CHAR(n)`, `VARCHAR(n)` & `BPCHAR`
- **Always default to `TEXT`:** Enforce business or compliance length caps via `CHECK (length(col) <= n)` (changeable online via `NOT VALID` + `VALIDATE CONSTRAINT`) or `CREATE DOMAIN`.
- **Ban `CHAR(n)` (`BPCHAR(n)`):**
  - **Not fixed-width on disk:** Multi-byte UTF-8 forces varlena storage, so trailing blanks waste disk space and burn CPU stripping spaces on `=` comparisons.
  - **Pattern-matching trap:** Trailing padding spaces are ignored by `=`, **but NOT ignored by `LIKE` or POSIX regex `~`** (`'postgres'::CHAR(10) LIKE '%ostgres'` returns `false`).
  - **Validation & truncation traps:** Accepts shorter strings (does NOT enforce exact length), silently truncates excess trailing spaces on `INSERT`, silently truncates ANY excess characters on explicit `::CHAR(n)` cast (SQL standard), and breaks index usage when drivers bind parameters as `TEXT` (type mismatch).
- **Ban `VARCHAR(n)`:** Identical on-disk storage and zero performance advantage over `TEXT`; silently truncates excess trailing spaces on `INSERT` and silently truncates arbitrary excess characters on explicit `::VARCHAR(n)` cast; resizing requires `ALTER TABLE` (`ACCESS EXCLUSIVE`, and shrinking forces a full table rewrite).
- **PG 16+ Unbounded `BPCHAR` Trap:** Documented since PG 16 as unlimited-length blank-trimmed char; unlike `TEXT`/`VARCHAR`, trailing spaces are semantically insignificant on `=` (`'bbb' = 'bbb   '` -> `true`). Avoid in new schemas and audit carefully during legacy migrations.

---

## 2. Numeric, Money, Identity, UUID, Temporal, Network & Semi-Structured Types

### Numbers, Exact Money & Heap Alignment
- **Fixed & Arbitrary Precision:** `smallint` (2 B), `integer` (4 B), `bigint` (8 B), `real` (4 B, ~6 digits), `double precision` (8 B, ~15 digits). `numeric` (`decimal` is an exact alias) uses varlena base-10,000 `int16` digits (short header `<= 126 B`, exact up to 131,072 + 16,383 digits).
- **Ban `MONEY` & Floating-Point for Currency:**
  - **NEVER** use `real`/`double precision` (base-2 floats cannot represent `0.1`/`0.2` exactly).
  - **NEVER** use PostgreSQL `MONEY`: it does **not** store the currency (renders via server/session `LC_MONETARY`), truncates/rounds fractional minor units on arithmetic (e.g., `99.99 * 0.25` loses fractional cents), and silently accepts malformed garbage strings (`',123,456,,7,8.1,0,9'::MONEY`).
  - **Sound Fix:** Store exact amounts in **`NUMERIC`** or scaled **`BIGINT` minor units** paired with an explicit adjacent ISO-4217 `currency_code TEXT NOT NULL` column.
- **Heap Alignment Padding:** PG lays columns out in declaration order aligned to 2 B (`smallint`), 4 B (`int`/`real`), 8 B (`bigint`/`double`/`timestamptz`). `(smallint, bigint)` wastes 6 zero-padding bytes per row (`16 B`), whereas `(smallint, smallint, integer, bigint)` wastes `0 B` (`16 B`). Order fixed-width columns widest-first (or in aligned groups) on large tables.

### `IDENTITY` over `SERIAL`, Gapless Counters & `UUIDv7`
- **Always `bigint GENERATED ALWAYS AS IDENTITY` (NEVER `SERIAL` / `BIGSERIAL`):**
  - `serial` creates a 32-bit `integer` column that crashes in production at `2,147,483,647` (`integer out of range`).
  - **`SERIAL` privilege failure:** `GRANT ALL ON TABLE t TO app_role` does **NOT** grant `USAGE` on `t_id_seq` -> `ERROR: permission denied for sequence`. Identity columns inherit table `INSERT` privileges automatically.
  - **`SERIAL` `CREATE TABLE ... LIKE` sequence-sharing bug:** `CREATE TABLE new_t (LIKE old_t INCLUDING ALL)` copies `nextval('old_t_id_seq')`, causing both tables to share one sequence and blocking `DROP TABLE old_t`. Identity columns (`INCLUDING ALL`/`INCLUDING IDENTITY`) give `new_t` its own independent sequence.
  - Identity columns reject accidental manual ID overrides (`GENERATED ALWAYS`, overridable only with explicit `OVERRIDING SYSTEM VALUE`) and restart cleanly without knowing internal sequence names (`ALTER TABLE t ALTER COLUMN id RESTART WITH <n>`).
- **Gapless Statutory Numbering (Multi-Instance Rule):** PostgreSQL sequences (`IDENTITY` and `SERIAL`) are **non-transactional** — rollbacks, crashes, and `CACHE` always create gaps. Never generate gapless numbers in app memory across N backend instances; when legally mandated (e.g., statutory invoice numbers), serialize through a dedicated single-row counter table (`UPDATE invoice_counters SET last_no = last_no + 1 WHERE tenant_id = $1 RETURNING last_no`) executed at the **very end** of the committing transaction to minimize row-lock hold time.
- **Native `uuid` vs. `bigint` & PG 18 `uuidv7()`:** Native `uuid` takes **16 B** vs **37 B** as `text` (`pg_column_size`) and **8 B** as `bigint`. Random UUIDv4 imposes steep B-tree/WAL overhead over `bigint` (~3–4× slower bulk `INSERT`, ~2× slower index build, ~40% larger PK index) and multiple UUID columns in one wide row push adjacent columns into TOAST earlier. Default to `bigint GENERATED ALWAYS AS IDENTITY` for single-DB sequential PKs; when multi-node conflict-free generation is needed, use native `uuid` with **PG 18 built-in `uuidv7()`** (RFC 9562 48-bit ms timestamp + Method 3 sub-ms fraction -> time-ordered clustered B-tree inserts, sharply reducing page splits and WAL FPIs). **Privacy caveat:** `uuidv7()` embeds creation time (~ms precision) — never expose raw `uuidv7()` publicly when creation timestamp/volume is sensitive or as a secret capability token (use opaque CSPRNG IDs / `uuidv4()` externally).

### Temporal Types & Functions
- **Always `timestamptz` (NEVER plain `timestamp` for instants):**
  - Unqualified `TIMESTAMP` defaults to `WITHOUT TIME ZONE` (naive calendar+watch snapshot with no instant/DST context). Subtracting across time zones or across DST fall-back transitions produces silently wrong intervals (e.g., `09:00:00` instead of `10:00:00`). Even "store UTC in `timestamp`" fails because Postgres does not know it is UTC and `AT TIME ZONE` behaves invertedly.
  - Both `timestamp` and `timestamptz` occupy identical **8 B `int64`** storage (zero size penalty). Project display zones using `'UTC'` or full **IANA timezone names** (`AT TIME ZONE 'Europe/London'`, `'America/Los_Angeles'`) — **NEVER** ambiguous abbreviations (`'PDT'`, `'CST'`) or **POSIX `'UTC+N'`/`'GMT+N'` specs** (PostgreSQL interprets POSIX `'UTC+1'` as **West of Greenwich = `UTC-01:00`**, inverted from ISO-8601!).
  - **Multi-writer PK guard:** Never use raw `timestamptz` alone as a `PRIMARY KEY` or `UNIQUE` key under concurrent writers (microsecond collisions cause `23505`); use `(entity_id, recorded_at)`, `(recorded_at, id)`, or `uuidv7()`.
- **Ban `TIMETZ`, `CURRENT_TIME`, `LOCALTIMESTAMP` & `LOCALTIME`:**
  - `TIMETZ` (`time with time zone`) occupies **12 bytes** (8 B time + 4 B offset), has **no subtraction operator** (`timetz - timetz` errors with `operator does not exist`), and is meaningless across DST without a date.
  - `CURRENT_TIME` returns `timetz`; `LOCALTIMESTAMP` / `LOCALTIME` return naive `timestamp` / `time`. Always use `CURRENT_TIMESTAMP` / `now()` (constant txn-start `timestamptz`), `clock_timestamp()` (live wall-clock `timestamptz`), and `CURRENT_DATE` (`date`).
- **Calendar & Window Math:** Anchored `date + interval '1 month'` follows real calendar months (28/29/30/31 days); unanchored `interval '1 month'` = 30 days. Always filter ranges with half-open bounds (`>= start AND < end`), never `BETWEEN`. Note ISO week boundary: Jan 1 can belong to the prior `isoyear` (`extract('isoyear' from d)`).

### Network, Ranges, `bytea`, `jsonb`, `XML`, Arrays & `ENUM`
- **Subnet grouping trap:** `set_masklen(inet, 24)` keeps host bits (`x.x.x.126/24`). Cast to `cidr` first (`set_masklen(ip::cidr, 24)`) to zero host bits (`x.x.x.0/24`).
- **Ranges, PG 14 Multi-Ranges & PG 18 Temporal Constraints:** Canonical discrete form is `[lower, upper)`. Operators: `&&` (overlap), `@>` (contains), `-|-` (adjacent). Enforce non-overlapping validity/lease periods via `EXCLUDE USING gist (key WITH =, validity WITH &&)` (requires `CREATE EXTENSION btree_gist;` for scalar `=`; backing GiST index also accelerates `@>` point-in-time lookups) — or on **PG 18+**, use native temporal **`PRIMARY KEY (id, valid_during WITHOUT OVERLAPS)`**, **`UNIQUE (id, valid_during WITHOUT OVERLAPS)`**, and **`FOREIGN KEY (id, PERIOD valid_during) REFERENCES ...`**! PG 14 `multirange` (`datemultirange`, `tstzmultirange`) + `range_agg(r)` coalesces overlapping/adjacent ranges while preserving gaps. Note **PG 18 `NOT ENFORCED`** (`pg_constraint.conenforced = false`) on `CHECK`/FK constraints: audit `conenforced = true` so safety constraints are never silently disabled.
- **`bytea` non-streaming caveat:** Max `~1 GB`, ACID/PITR-safe, **but has no wire streaming/chunk API** — `SELECT` materializes the full blob in PG RAM, network, and app heap. Use object storage (S3) for large media payloads.
- **Always `jsonb` (NEVER `json` or `XML` for queryable data):**
  - `json` stores raw text preserving duplicate keys and lacks `@>` / GIN indexing.
  - **Ban `XML` for structured/queryable data:** No equality/ordering operators (cannot `=` or B-tree index without casting to `text`), XPath 1.0 is unindexable natively, no DTD/XSD validation in PG, client/server encoding transcoding can invalidate the XML prolog `encoding="..."` attribute, heavy verbosity (`pg_column_size()` ~5× larger than JSON), and parser memory/escaping/namespace hazards. Store XML only as opaque immutable archival text if legally mandated verbatim.
  - **Hybrid `jsonb` rule:** Model core/queried fields as typed relational columns (1–2 orders of magnitude faster analytics) and put sparse/experimental attributes in `extra jsonb`, promoting keys to columns once routinely queried.
  - **Modern `jsonb` traps & features:** `||`/`-`/`#-`/`jsonb_set`/`jsonb_insert`/`jsonb_strip_nulls` are immutable (persist via `UPDATE ... SET`). **PG 14 subscript trap:** `col['key'][0]` returns **quoted `jsonb`**, NOT `text` — use `->>`/`#>>` for text equality! Use PG 12 JSONPath (`@?`, `@@`, `jsonb_path_query`), PG 16 `IS JSON [SCALAR|OBJECT|ARRAY]` `CHECK` guards + constructors (`JSON_OBJECT`, `JSON_ARRAYAGG`), PG 17 `JSON_TABLE()`, and `jsonb_to_record[set]()`.
  - **Targeted JSONB indexing:** For 1–2 known scalar keys, create an exact-match B-tree expression index `((data ->> 'key'))` (often 20–30× smaller and 2× faster than whole-doc GIN); use `GIN (col jsonb_path_ops)` (`@>`, `@?`, `@@`) or `GIN (col)` (`jsonb_ops` when `?`/`?|`/`?&` needed) only for arbitrary multi-key containment queries.
- **Arrays & `ENUM`:** Arrays are 1-based (`arr[1]`), GIN-indexed (`@>`), good when read/written as a unit; several element-looping array functions are **quadratic** — normalize into a junction table if element queries dominate. Prefer small reference tables + FK over `ENUM` (reserve `ENUM` for truly static value sets or reducing join count near `join_collapse_limit`).

---

## 3. Modern Schema Constraints, Generated Columns & Denormalization

- **Normalization as concurrency control:** Normalize to **BCNF/4NF** first — eliminates update/insertion/deletion anomalies AND isolates mutable entities into separate rows/tables so concurrent `UPDATE`s do not collide on shared rows. Always pair compact surrogate PKs (`bigint GENERATED ALWAYS AS IDENTITY`) with `NOT NULL` + `UNIQUE(natural_key)` to enforce 1NF.
- **Non-MVCC constraint enforcement:** `PK`, `UNIQUE`, and `EXCLUDE USING` inspect index structures in a non-MVCC manner that sees uncommitted concurrent transactions — impossible to emulate safely in application code.
- **PG 15 `UNIQUE NULLS NOT DISTINCT` & Composite `ON CONFLICT` Trap:** Standard `UNIQUE` follows 3VL (`NULL <> NULL`) and permits unlimited `NULL`s, so `INSERT ... ON CONFLICT (k1, k2, nullable_k3) DO UPDATE` deterministically **inserts a new duplicate row on every upsert** whenever `nullable_k3 IS NULL`! Use `UNIQUE NULLS NOT DISTINCT` (or `CREATE UNIQUE INDEX ... NULLS NOT DISTINCT`) when `NULL`s must collide — or preferably avoid nullable columns in composite unique keys via a non-null domain value or normalized table.
- **Cross-DBMS Migration Data-Type & Encoding Pitfalls:** Never assume identical type names or encodings match across engines (use `pgloader`/`ora2pg` or explicit conversion pipelines and test with realistic data):
  - **Encoding & Embedded NUL (`0x00`) Cleanup:** Older MySQL/MariaDB default to `latin1` or 3-byte `utf8` (not `utf8mb4`), Oracle `UTF8` is Unicode 3.0 (not `AL32UTF8`), and SQL Server `NVARCHAR` is UTF-16. PostgreSQL `UTF8` strictly rejects invalid byte sequences (`0xe9`) AND embedded ASCII NUL (`0x00`) -> export in source encoding, transcode (`iconv`), strip/sanitize `\000`, and import into `ENCODING 'UTF8'`.
  - **Pseudo-Booleans -> Native `BOOLEAN`:** MySQL/MariaDB `TINYINT(1)` (`0`/`1`), SQL Server `BIT`, and Oracle `CHAR(1)` (`'Y'/'N'`) / `NUMBER(1)` fail strict PostgreSQL `BOOLEAN` (`expression is of type integer`). Convert to real `BOOLEAN` (`DROP DEFAULT` -> `SET DATA TYPE boolean USING CASE ...` -> `SET DEFAULT false`).
  - **Non-Portable `DATETIME` / `DATE` / `NUMBER`:** MySQL/SQL Server `DATETIME` is naive (no TZ; non-strict MySQL accepts invalid dates), Oracle `DATE` includes 1-second-precision time, and Oracle `NUMBER` mixes int/float — verify exact semantics and precision before mapping.
- **Generated Columns — PG 12 `STORED` vs. PG 18 `VIRTUAL` (default in PG 18):**
  | Property | `GENERATED ALWAYS AS (...) STORED` (PG 12+) | `GENERATED ALWAYS AS (...) VIRTUAL` (PG 18+) |
  |---|---|---|
  | Disk storage & write CPU | 1 column width/row; computed on every `INSERT`/`UPDATE` | `0` disk; `0` write overhead |
  | Live `ALTER TABLE ADD COLUMN` | **Full table rewrite under `ACCESS EXCLUSIVE`** | Metadata-only (zero rewrite) |
  | Read cost | Plain column read | Recomputed per row on every `SELECT` |
  | Direct indexing | **Yes** (`CREATE INDEX ON t (gen_col)`) | **NO** — create a functional index on the exact underlying expression instead |
  - Both require strictly `IMMUTABLE` expressions and cannot reference other generated columns.
- **Denormalization 3-Gate Rule:** Normalize -> rewrite slow queries -> benchmark p50/p95/p99 on realistic production distributions (`TABLESAMPLE BERNOULLI(pct)` for uniform row sampling vs. `SYSTEM(pct)` for fast block-clustered sampling) -> denormalize ONLY with: (1) documented **Single Source of Truth**, (2) automated tested **invalidation/rebuild**, and (3) **write-concurrency audit**. Always layer `MATERIALIZED VIEW` over a plain `VIEW` (measure drift via `EXCEPT`, fall back instantly, refresh via `REFRESH MATERIALIZED VIEW CONCURRENTLY`).
- **Partitioning Constraint Guardrails (PG 10–18):**
  - Primary key / unique constraints on a partitioned table **must include all partition key columns**.
  - PG 14 `ATTACH PARTITION` skips full table scan when a matching `CHECK` constraint already exists on the candidate table; PG 16 supports `ANY(array)` partition pruning.
  - **CRITICAL PG 17/18 CAVEAT:** Native `ALTER TABLE ... SPLIT PARTITION` and `MERGE PARTITIONS` were **reverted prior to PG 17 GA** (and remain absent in PG 17/18 GA). Split or merge partitions manually via create -> copy -> detach/attach.

---

## 4. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| `TIMESTAMP` (without TZ), `TIMETZ`, or `CURRENT_TIME` | Naive `timestamp` corrupts DST/cross-zone intervals (`09:00` vs `10:00`); `timetz` is 12 B and fails on `-` subtraction (`operator does not exist`). | Store `timestamptz` (8 B), use `CURRENT_TIMESTAMP`/`now()`, project via `AT TIME ZONE '<IANA-name>'`. |
| `CHAR(n)` / `VARCHAR(n)` / `BPCHAR` instead of `TEXT` | `CHAR(n)` pads blanks (breaks `LIKE`/`~`, wastes disk/CPU, breaks `TEXT`-param indexes); `VARCHAR(n)` silently truncates casts & trailing spaces and locks on resize; `BPCHAR` ignores trailing spaces on `=`. | Use `TEXT` + `CHECK (length(col) <= n)` (or `CREATE DOMAIN`); alter constraints online via `NOT VALID` -> `VALIDATE`. |
| `MONEY` or `real`/`double precision` for currency | `MONEY` lacks stored currency (`LC_MONETARY`-dependent), rounds away fractional cents (`99.99 * 0.25 -> 25.00`), accepts garbage input; floats fail binary decimals. | Use `NUMERIC` or scaled `BIGINT` minor units + adjacent ISO-4217 `currency_code TEXT NOT NULL`. |
| `SERIAL`/`BIGSERIAL`, `text` UUIDs (37 B), or UUIDv4 PK | `serial` overflows 32-bit int, misses sequence `USAGE` on `GRANT ALL ON TABLE`, shares sequence across `LIKE INCLUDING ALL`; UUIDv4 fragments B-tree & FPIs. | `bigint GENERATED ALWAYS AS IDENTITY`, or native `uuid` (16 B) + PG 18 `uuidv7()`. |
| `XML` column for queryable docs, or `col['k'][0]` `jsonb` text check | `XML` has no `=`/indexes, no DTD/XSD validation, and desyncs encoding prologs; `jsonb` subscript returns quoted `jsonb`, breaking text `=`. | Use `JSONB` with `->>`/`#>>` for text extraction; use targeted expression B-tree `((data->>'k'))` for known scalar keys. |
| `UNIQUE(ext_ref)` expecting `<= 1` `NULL`, or indexing PG 18 `VIRTUAL` col | 3VL allows unlimited `NULL`s; direct index on `VIRTUAL` column is unsupported; `ADD COLUMN ... STORED` rewrites live table. | PG 15 `UNIQUE NULLS NOT DISTINCT`; use `STORED` (on new/backfilled tables) or a functional index on the exact expression. |
| `set_masklen(inet, 24)` or `SQL_ASCII` or OS `libc` collation | `inet` keeps host bits (breaks `/24` grouping); `SQL_ASCII` corrupts bytes; `libc` drifts across OS upgrades. | Cast `set_masklen(ip::cidr, 24)`; use `UTF8` + PG 17 built-in `C.UTF-8` for keys/CI/replicas (ICU for UI sorts). |
| Calling `SPLIT`/`MERGE PARTITIONS` on PG 17/18 or raw `timestamptz` PK | `SPLIT`/`MERGE` reverted before PG 17 GA (syntax error); raw `timestamptz` PK collides (`23505`) under concurrent multi-instance writes. | Manual partition create -> copy -> detach/attach; use `(entity_id, recorded_at)` or `uuidv7()` PK. |
