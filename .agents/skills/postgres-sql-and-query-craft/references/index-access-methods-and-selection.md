# PostgreSQL Index Access Methods, Operator Classes & Selection

## 1. Access Method Decision Matrix

| AM | Best Workload | Operators | Scan Modes | Multi-Col / `UNIQUE` / `INCLUDE` / `EXCLUDE` | Key Operational Trap |
|---|---|---|---|---|---|
| **`B-tree`** *(default)* | Scalar equality, ranges, `ORDER BY`, `UNIQUE`/PK, prefix `LIKE` (`text_pattern_ops`), `IN`/`= ANY`, `IS NULL` | `< <= = >= >` | Index, IOS, Bitmap, Backward, **Parallel** | Multi=**Y**, Unique=**Y**, Include=**Y** *(disables dedup!)*, Exclude=Y *(prefer UNIQUE)* | Leading-prefix rule (no Skip Scan in PG 14–17; PG 18 adds Skip Scan); never auto-merges split pages; `allequalimage=f` disables dedup |
| **`Hash`** | Very wide, high-cardinality, uniform equality-only keys (e.g., long URLs exceeding ~2.7 KB B-tree key limit) | `=` ONLY | Index, Bitmap, Backward (**NO IOS**) | Multi=N, Unique=N, Include=N, Exclude=**Y** | WAL-logged since PG 10; skew piles into unbreakable overflow chains; **no `IS NULL` / `IN (...)`**; **never shrinks on `VACUUM`** (`REINDEX CONCURRENTLY` needed) |
| **`GiST`** | 2D/spatial/PostGIS, ranges/multiranges, **kNN `<->`**, **`EXCLUDE USING gist`**, heavy-write FTS, trigrams (`pg_trgm`) | `&&`, `<@`, `@>`, `<->`, `@@`, `-|-` | Index, Bitmap, **IOS** *(if `fetch`)* (**NO Backward**) | Multi=**Y** *(leading col priority)*, Unique=N, Include=**Y**, Exclude=**Y** | MBR overlap degrades monotonically under updates (needs periodic `REINDEX CONCURRENTLY`); **`NULL` scatters randomly -> `IS NULL` scans whole tree!** |
| **`SP-GiST`** | Non-overlapping space partitioning: PostGIS **"spaghetti"** overlapping geometries, point quadtrees/k-d trees (`<->` kNN), CIDR `inet_ops`, raw byte-prefix tries (`text_ops` `^@`) | `<<`, `>>`, `<@`, `<->`, `^@`, `~>=~` | Index, Bitmap, **IOS** *(if reconstructible)* (**NO Backward**) | Multi=**N**, Unique=N, Include=**Y** (PG 14+), Exclude=**Y** | Separate Page-2 NULL tree; **`text_ops` is bytewise only** — locale-collated `<`/`>=` renders index useless! |
| **`GIN`** | Composite/multi-valued elements: JSONB (`jsonb_path_ops`), arrays (`@>`, `&&`), FTS (`tsvector`), `LIKE '%mid%'` (`gin_trgm_ops`) | `@>`, `<@`, `&&`, `?`, `@?`, `@@`, `LIKE`/`ILIKE` | **Bitmap ONLY** (no Index/IOS/Backward) | Multi=**Y** *(col order irrelevant)*, Unique=N, Include=N, Exclude=N | **`fastupdate=on` (`4MB` pending list) causes p99 write stalls & slow reads!** Poor `LIMIT N` startup; negated-only queries full-scan index; array `=` rechecks all supersets |
| **`BRIN`** | Multi-TB append-only time-series/telemetry/audit logs (`>1,000×` smaller than B-tree; `pages_per_range=128` = 1 MB) | `< <= = >= >` (`minmax[-multi]`), `=` (`bloom`), `&&` (`inclusion`) | **Bitmap ONLY** (always lossy recheck) | Multi=**Y** *(shared revmap)*, Unique=N, Include=N, Exclude=N | Classic `minmax` collapses after 0.1% `DELETE` (**use `minmax-multi`**); `autosummarize=off` full-scans hot tail; summaries never shrink; core `inclusion` lacks correlation stats |

---

## 2. B-Tree Craft & Subtle Failure Modes

- **Lehman-Yao Mechanics:** Bidirectional sibling links at all levels + high key at `itemoffset = 1` (except rightmost page) enable lock-free concurrent splits. Inner nodes omit leftmost downlink key and perform **suffix truncation** (dropping trailing key & `INCLUDE` columns from separators to maximize fanout).
- **Leading-Column & Ordering Rules:**
  - Multi-column `(a, b, c)` serves leading prefixes (`a`, `(a, b)`, `(a, b, c)`). Put **equality columns first, at most one range/sort column last** (disproving the "most selective first" myth for eq+range). Filtering only on `b` degrades to full-index leaf scan or `Seq Scan` on PG 14–17 (PG 18 **B-tree Skip Scan** accelerates omitted/non-equality leading columns primarily when the leading column has **low distinct cardinality [NDV]**; high-NDV leading columns still require dedicated indexes) — and **`EXPLAIN` hides index filter predicates inside `Index Cond:`!**
  - Hard B-tree limits: max **32 columns**; max leaf entry ~**2,704 bytes** (`BTMaxItemSize` ≈ `BLCKSZ/3` — runtime error only on `INSERT`/`UPDATE`!). Never index unbounded `TEXT`/`JSONB` in B-tree key or `INCLUDE` columns.
  - `(a ASC, b ASC)` serves `ORDER BY a ASC, b ASC` (`Index Scan`) and `ORDER BY a DESC, b DESC` (`Index Scan Backward`), **NOT** mixed `ORDER BY a ASC, b DESC` (forces `Incremental Sort` or full `Sort`).
  - Default `NULL` ordering: `ASC` = `NULLS LAST`, `DESC` = `NULLS FIRST`. Query `ORDER BY` with mismatched `NULLS` clause breaks index sort-avoidance unless the index explicitly declares matching `ASC`/`DESC` + `NULLS FIRST`/`LAST`.
- **Deduplication (`deduplicate_items = on`, lazy on full leaf page before split):**
  - Collapses duplicate keys & non-HOT MVCC versions into compact sorted TID posting lists.
  - **Silently DISABLED (`bt_metap(idx).allequalimage = f`)** for: `float4`/`float8`, **`numeric`**, **`jsonb`**, **nondeterministic ICU collations**, composites/ranges/arrays, and **indexes with `INCLUDE` covering columns**! Verify via `SELECT allequalimage FROM bt_metap('idx_name');`; prefer scaled `BIGINT` minor units over `numeric` for high-duplicate keys.
- **Prefix, Suffix & Infix `LIKE` Under UTF-8 Locales:** Default `text_ops` CANNOT index `LIKE 'prefix%'` under non-`C` collations (`en_US.UTF-8`). Explicitly create `CREATE INDEX ON tbl (col text_pattern_ops);` (or `varchar_pattern_ops` / `COLLATE "C"`), and guard prepared `LIKE $1` against generic-plan degradation (`force_custom_plan`). For suffix-only `LIKE '%TERM'`, index `(reverse(col) text_pattern_ops)`; for infix `LIKE '%TERM%'`, use `pg_trgm` (`gin_trgm_ops`/`gist_trgm_ops`).
- **Partial Indexes, Custom Operator Classes & `IMMUTABLE` Purity:**
  - `IS NULL` is indexed by B-tree (`search_nulls = t`); add `WHERE col IS NOT NULL` on sparse nullable columns to shrink index size and cut write amplification.
  - Functions in expression or partial indexes **MUST be strictly `IMMUTABLE`** (no timezone, locale, GUC, or table dependency — e.g., use `AT TIME ZONE 'UTC'` and 2-arg `to_tsvector('pg_catalog.english', body)`). Faking `IMMUTABLE` causes `Index Scan` and `Seq Scan` to silently return **different results**!
  - **Custom B-Tree Operator Classes (`CREATE OPERATOR CLASS`):** When a domain type needs non-lexicographical sort order, define 5 strategy operators (`1:<`, `2:<=`, `3:=`, `4:>=`, `5:>`) plus support function 1 (`-1/0/+1` comparator) written in PL/pgSQL or C — **never `LANGUAGE sql`** (SQL inlining bypasses operator-class resolution).
- **`EXCLUDE` != `UNIQUE`:** Even with `=`, `EXCLUDE` constraints cannot back `FOREIGN KEY` targets or `INSERT ... ON CONFLICT` arbiters.

---

## 3. GiST & SP-GiST Precision Rules

### GiST (R-Trees, kNN, Exclusion Constraints, FTS)
- **Page 0 = root** (no metapage); default `fillfactor = 90`; PG 14+ sorted point builds (`sortsupport`) produce tighter, lower-overlap R-trees.
- **kNN Nearest-Neighbor (`ORDER BY col <-> $pt LIMIT k`):** Uses priority-queue traversal (`distance` support proc: exact distance on leaves, **guaranteed lower-bound** distance on inner MBRs). Never write expanding-radius application loops when `<->` kNN applies.
- **Exclusion Constraints (`EXCLUDE USING gist`):** Enforces non-overlapping intervals/schedules/geofences atomically inside index locking without `SERIALIZABLE` retries:
  ```sql
  CREATE EXTENSION IF NOT EXISTS btree_gist;
  ALTER TABLE bookings ADD CONSTRAINT no_overlap
    EXCLUDE USING gist (resource_id WITH =, during WITH &&);
  ```
  - **Strict `btree_gist` rule:** Use `btree_gist` to combine scalar equality with spatial/range columns inside one GiST index/constraint, or for scalar nearest-neighbor **kNN** (`ORDER BY price <-> 70 LIMIT 6` -> `Index Only Scan`) — never replace standalone scalar B-tree equality/range indexes with `btree_gist`.
- **Two Mandatory GiST Guards:**
  1. **Partial `WHERE col IS NOT NULL`:** `NULL`s add zero `penalty` and insert into random subtrees -> `IS NULL` must scan **every page of the entire GiST tree**. Always exclude `NULL`s with a partial GiST index.
  2. **Overlap Degradation on Churn:** Updates/inserts only **expand** MBRs; boxes only shrink on split/rebuild. High-churn spatial/GPS tables (e.g., live vehicle locations) degrade progressively -> schedule periodic `REINDEX INDEX CONCURRENTLY` and set `fillfactor < 90`.
- **GiST FTS Rule:** Never create an expression GiST index on `to_tsvector(...)` (lossy signatures cause thousands of false-positive heap rechecks, recomputing `to_tsvector` from raw text on every candidate!). Instead use a stored generated column (`tsv tsvector GENERATED ALWAYS AS (to_tsvector('pg_catalog.english', body)) STORED`) and tune `tsvector_ops(siglen = 248)` (default `124` B, max `~2024` B; doubling `siglen` cuts rechecks ~3.8× for ~9% size).

### SP-GiST (Non-Overlapping Partitioning)
- Packs multiple nodes per 8 KB page; Page 0 = metapage, Page 1 = main root, Page 2 = **separate NULL root**. Single-column only; PG 14+ supports `INCLUDE`.
- **Use SP-GiST over GiST for:** Heavily overlapping ("spaghetti") PostGIS geometries where GiST MBR overlap collapses, CIDR/IP `inet_ops` radix lookups, and collation-agnostic byte-prefix lookups (`text_ops` with `^@` / `LIKE 'prefix%'`). Never use `text_ops` for locale-collated `<`/`>=` ranges.

---

## 4. GIN & BRIN Precision Rules

### GIN (JSONB, Arrays, FTS, Trigrams)
- **Blanket `GIN (jsonb)` vs. Targeted Expression B-Tree:** Never slap a blanket `USING gin (payload)` across multi-million-row JSONB documents when queries only filter on 1–2 known scalar keys! A targeted expression B-tree `ON tbl ((payload->>'external_id'))` is typically **20–30× smaller** (e.g., `61 MB` vs `1,680 MB` on 2.4M docs), **~2× faster** on point lookups, and imposes far lower write amplification. Reserve GIN for multi-key arbitrary containment (`@>`, `@?`, `@@`), arrays, FTS, and trigrams.
- **JSONB Opclass Rule:** When GIN is justified on JSONB, prefer **`USING gin (payload jsonb_path_ops)`** (hashes full root-to-leaf paths; far smaller, eliminates cross-key false positives) over default `jsonb_ops` whenever queries only need `@>`, `@?`, `@@`. Use `jsonb_ops` ONLY when key-existence operators (`?`, `?|`, `?&`) are required.
- **FTS Lexeme-Only Limit (GIN vs. RUM):** Standard GIN on `tsvector` indexes unique lexemes only (**not** lexeme positions or `A`–`D` weight labels) -> phrase (`<->`/`<N>`) and weight-filtered (`:A`) queries require heap `Recheck Cond`. Evaluate the `RUM` extension when phrase-heavy or index-ordered relevance queries dominate.
- **`fastupdate = on` p99 Tail-Latency Bomb:**
  - Default `fastupdate = on` buffers writes in an unordered pending list up to `gin_pending_list_limit` (`4MB`). Reads must linearly scan the entire pending list, and the unlucky foreground writer crossing `4MB` stalls synchronously in `ginInsertCleanup()`!
  - **Fix:** Set `WITH (fastupdate = off)` on latency-sensitive OLTP tables where predictable p99 write/read latency beats batch write throughput; OR keep `fastupdate = on` with a tighter per-index `gin_pending_list_limit` (e.g., `64kB–512kB`) + aggressive autovacuum / `gin_clean_pending_list()`.
- **GIN Pathologies:** Bitmap-only (`LIMIT N` must build full bitmap before returning row 1); negated-only queries (`!term`) force a full GIN scan; exact array equality `=` returns all supersets for heap `Recheck Cond` (use B-tree/Hash for selective exact array `=`). **NEVER set `gin_fuzzy_search_limit > 0` on exact-semantics endpoints** (non-deterministically drops rows; ignored by planner).

### BRIN (Append-Only Multi-TB Telemetry & Logs)
- **Always prefer `minmax-multi` over classic `minmax`:** Even `0.1%` random `DELETE` + `VACUUM` + new `INSERT` reusing old FSM pages widens classic `minmax` ranges to the full table span, collapsing efficiency to `~0`! Use PG 14+ **`minmax-multi`** (`timestamptz_minmax_multi_ops(values_per_range = 16..32)`), which isolates scattered outliers in separate slots and sustains `~0.997` efficiency.
- **Unsummarized Tail-Scan Trap:** Default `autosummarize = off` leaves newly appended pages unsummarized -> **unconditionally scanned on every query** ("last 15 minutes" full-scans gigabytes of hot tail!). Enable `WITH (pages_per_range = 32..128, autosummarize = on)` for steady streams, OR tune `autovacuum_vacuum_insert_scale_factor` / call `brin_summarize_new_values(regclass)`.
- **BRIN `bloom` & `inclusion`:** `*_bloom_ops(n_distinct_per_range = ..., false_positive_rate = 0.01)` supports `=` ONLY on zero-correlation columns that are **locally clustered** per block range (useless if every device/key appears in every range). Core PG `inclusion` lacks correlation stats (planner ignores it); spatial BRIN `inclusion` requires **PostGIS 3.2.0+**.

---

## 5. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| `CREATE INDEX ON t(name)` + `WHERE name LIKE 'ELENA%'` in UTF-8 DB | Default `text_ops` is incompatible with bitwise prefix bounds -> silent `Seq Scan`. | `CREATE INDEX ON t(name text_pattern_ops);` (or `COLLATE "C"`). |
| Default GIN `fastupdate = on` (`4MB`) on OLTP table | Pending list slows every read linearly; unlucky writer crossing `4MB` stalls hundreds of ms in `ginInsertCleanup()`. | Set `WITH (fastupdate = off)` or shrink `gin_pending_list_limit` + aggressive autovacuum. |
| Default GIN `jsonb_ops` when only `@>` / `@?` / `@@` (or 1 scalar key) is queried | Blanket `GIN (data)` bloats `20–30×` (`1.68 GB` vs `61 MB`) & slows writes; `jsonb_ops` adds cross-key false positives -> heavy heap `Recheck Cond`. | Use expression B-tree `((data->>'key'))` for 1–2 known scalar keys; otherwise `USING gin (col jsonb_path_ops)`. |
| Classic BRIN `minmax` + `autosummarize = off` on telemetry with retention deletes | `0.1%` deletes widen old range bounds permanently (0 efficiency); unsummarized tail pages full-scanned on recent queries. | Use `timestamptz_minmax_multi_ops(values_per_range=16)` + `autosummarize = on` (or drop whole time partitions). |
| Unfiltered GiST index on nullable live-GPS column without rebuild schedule | `NULL`s scatter across all subtrees (`IS NULL` full-scans tree); coordinate updates monotonically expand MBR overlap -> kNN slows down over time. | `USING gist(geom) WHERE geom IS NOT NULL` + `fillfactor = 80` + periodic `REINDEX INDEX CONCURRENTLY`. |
| B-tree `(a, b)` queried with `ORDER BY a ASC, b DESC` or `WHERE b = $1` | Cannot reverse only one column -> `Incremental Sort`/`Sort`; trailing-only filter does full leaf scan hidden in `EXPLAIN`. | Declare matching `(a ASC, b DESC)` or add dedicated index on `(b)`. |
| Hash index on skewed/nullable status column + bulk deletes | Duplicate hashes chain overflow pages forever; `IS NULL`/`IN` ignored; `VACUUM` never shrinks primary buckets. | Use `B-tree` (deduplicates duplicates, indexes NULLs, supports `IN` & IOS). |
