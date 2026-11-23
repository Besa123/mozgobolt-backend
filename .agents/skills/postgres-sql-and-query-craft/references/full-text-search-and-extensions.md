# Full-Text Search (FTS) & Production PostgreSQL Extensions

## 1. PostgreSQL Full-Text Search (FTS) Craft

### 4-Stage Pipeline, Debugging & Determinism
1. **Tokenization:** Built-in parser (`pg_catalog.default` in `pg_ts_parser`) classifies text into typed tokens (`asciiword`, `uint`, `email`, `url`, `host`, `file`, `version`, `hword`, space symbols).
2. **Normalization:** Text-search dictionaries stem tokens to root **lexemes** (lowercased) and map stop words to empty `{}` while **preserving positional offsets** so phrase proximity (`<->`, `<N>`) remains accurate.
3. **Storage & Indexing:** Persist or expression-index `tsvector` lexemes with GIN, GiST, or RUM.
4. **Querying & Ranking:** Match `tsvector @@ tsquery`, rank with `ts_rank`/`ts_rank_cd`, and highlight final paginated rows with `ts_headline`.

- **Inspection Commands:**
  - `SELECT token, description, lexemes, dictionary FROM ts_debug('pg_catalog.english', '...');` — inspect exact parser tokens, dictionary routing, stemming, and stop-word `{}` removal.
  - `SELECT word, ndoc, nentry FROM ts_stat('SELECT ts FROM docs') ORDER BY ndoc DESC LIMIT 20;` — compute corpus-wide lexeme document/entry frequencies for dictionary/stop-word tuning.
  - `\dF` (list configs), `\dF+ english` (show token-to-dictionary map), `SHOW default_text_search_config;`.
- **Mandatory Explicit 2-Arg `regconfig` & `coalesce` Invariants:**
  - 1-arg `to_tsvector(text)` depends on session `default_text_search_config` (`STABLE`) and **fails** in generated columns or expression indexes. Always pass an explicit `regconfig` (`'pg_catalog.english'`, `'russian'`, etc.) in **both** DDL and every query (`to_tsvector`, `websearch_to_tsquery`, `plainto_tsquery`, `ts_headline`) so configs never drift and expression indexes always match.
  - Always wrap nullable text columns with **`coalesce(col, '')`** AND insert an explicit **`' '`** separator between concatenated fields (`coalesce(title, '') || ' ' || coalesce(body, '')`): `NULL || 'x'` evaluates to `NULL` (erasing the row from search), and omitting `' '` fuses boundary words into a nonexistent lexeme (`'crashsave'`).

### Constructing `tsquery` Safely (User Input vs. Programmatic Algebra)
| Function | Input Source | Behavior & Guardrail |
|---|---|---|
| **`websearch_to_tsquery(cfg, $1)`** *(PG 11+)* | **Default for untrusted user search bars** | Parses Google-like `"quoted phrases"`, `OR`, `-negation`; **never throws syntax errors** on arbitrary user text. |
| `plainto_tsquery(cfg, $1)` | Simple all-terms user search | Normalizes words, strips stop words, joins with `&` (AND); safe on raw text. |
| `phraseto_tsquery(cfg, $1)` | Exact-phrase user search | Joins lexemes with `<->` and inserts `<N>` across stripped stop words; safe on raw text. |
| `to_tsquery(cfg, expr)` | **Programmatic / internal queries ONLY** | Supports `&`, `|`, `!`, `<->`, `<N>`, `(...)`, `'phrase'`, weight filters `'term:A'`. **NEVER pass raw user input** — unbalanced syntax throws SQLSTATE `42601` (500 DoS). |

### Storing `tsvector`, Weights, `ts_rank` & `ts_headline`
- **Storage Options & Zero-Downtime Rule:**
  - *On-the-fly `to_tsvector()`*: Slow, unindexable — avoid except tiny tables.
  - *Expression GIN index*: `CREATE INDEX CONCURRENTLY idx ON t USING gin (to_tsvector('pg_catalog.english', coalesce(title, '') || ' ' || coalesce(body, '')));` — zero extra column storage and **zero table rewrite** on live tables (queries must repeat the exact `to_tsvector` expression).
  - *Stored `tsvector` column*: `GENERATED ALWAYS AS (setweight(to_tsvector('pg_catalog.english', coalesce(title, '')), 'A') || setweight(to_tsvector('pg_catalog.english', coalesce(body, '')), 'B')) STORED` — fast reads & supports GiST without re-tokenizing on heap recheck. **Zero-downtime caveat:** `ALTER TABLE ... ADD COLUMN ... STORED` rewrites the entire table under `ACCESS EXCLUSIVE`; on live large tables, use an expression GIN index or nullable column + built-in C trigger `tsvector_update_trigger(ts_col, 'pg_catalog.english', title, body)` + batched backfill instead.
- **Weights & `ts_rank` Precision Rules:**
  - `setweight(vec, 'A'|'B'|'C'|'D') || setweight(vec2, 'B')` shifts lexeme positions cleanly and preserves distinct per-occurrence weight labels (e.g., `'ghost':1A,2B,15B`). Restrict matching to a label with `to_tsquery('pg_catalog.english', 'ghosts:A')`.
  - **`ts_rank` weight array order trap:** Signature `ts_rank([weights float4[],] vec, query [, normalization int])` expects weights in **reverse order `{D, C, B, A}`** (defaults `{0.1, 0.2, 0.4, 1.0}` — NOT `{A, B, C, D}`!).
  - **`ts_rank` / `ts_rank_cd` Official Normalization Bitmask (combinable via bitwise OR):**
    - `0` (default): ignore document length.
    - `1`: divide by `1 + log(document length)`.
    - `2`: divide by `document length`.
    - `4`: divide by mean harmonic distance between extents (`ts_rank_cd` cover-density only).
    - `8`: divide by number of unique words in document.
    - `16`: divide by `1 + log(unique words)`.
    - `32`: divide by `rank + 1` (maps score into `[0, 1)`).
  - Use `ts_rank_cd` when proximity/density of matched terms matters more than raw frequency.
- **`ts_headline` Security & Performance Guards:**
  - `ts_headline(cfg, raw_doc, tsquery [, 'MaxFragments=3, MinWords=5, MaxWords=10, StartSel=..., StopSel=..., FragmentDelimiter=...'])` re-parses raw text per row (defaults: 1 fragment, `MinWords=15`, `MaxWords=35`, `<b>`/`</b>`, `...`).
  - **1. XSS Guard (NON-NEGOTIABLE):** `ts_headline()` wraps matches in `<b>...</b>` **without HTML-escaping the source document** — rendering raw `ts_headline()` output in HTML exposes stored/reflected XSS! Strip/sanitize HTML before indexing OR pass neutral custom `StartSel`/`StopSel` tokens and HTML-escape/render safely in the frontend.
  - **2. Post-`LIMIT` Placement:** Always filter, rank, and `LIMIT N` in an inner CTE/subquery first, then call `ts_headline()` ONLY on the final `N` rows.
  - **3. Weight Mismatch Guard:** `ts_headline()` parses unweighted raw text — passing a weight-scoped query (`'pirates:B'`) breaks highlighting. Filter with `'pirates:B'` in `WHERE`, but pass the unweighted query `'pirates'` to `ts_headline()`.

### FTS Indexing Matrix: GIN vs. GiST vs. RUM vs. `pg_trgm` vs. BM25
- **GIN (Default for FTS):** Inverted index (`lexeme -> TID posting list`). Typically 2–3× faster lookups than GiST and often smaller than B-tree on text columns. **Limitation:** Stores lexemes only (NOT positions or weights) -> phrase (`<->`/`<N>`) and weight-filtered (`:A`) queries require heap `Recheck Cond`. Guard OLTP p99 latency against default `fastupdate = on` (`4MB` pending list).
- **GiST (Lossy RD-Tree Signature Tree):** Bitwise-ORs per-lexeme bit signatures per document and inner node. Default `siglen = 124` bytes (configurable `1..2024` B, 4-byte aligned; wider `siglen` cuts false-positive hash collisions/heap rechecks for modest size cost). Faster build/updates and smaller footprint than GIN, but slower lookups due to collision heap rechecks — **always index a stored `tsvector` column** (never an expression `to_tsvector(...)`, which recomputes tokenization on every false positive!).
- **RUM Extension:** GIN-like inverted index that stores **lexeme positions and weights inline** — eliminates heap fetches for phrase queries and enables index-ordered relevance ranking (`<=>`).
- **`pg_trgm` vs. FTS & BM25 (`pg_search`):** FTS handles linguistic stemming, stop words, and phrases; pair with `pg_trgm` for typo tolerance, fuzzy similarity, and substring autocomplete. When corpus-wide IDF / BM25 scoring beyond per-document `ts_rank` is required (and PaaS allows extensions), evaluate `pg_search`.

---

## 2. Production PostgreSQL Extensions Playbook

### Operational Readiness & Discovery
- Deploy `postgresql-contrib` across dev/CI/prod from day one so diagnostic modules (`pg_stat_statements`, `pageinspect`, `pgstattuple`, `pg_buffercache`, `pg_freespacemap`, `pg_prewarm`) and data-model modules (`btree_gist`, `pg_trgm`, `hstore`, `intarray`, `bloom`, `ltree`, `cube`, `earthdistance`) are one `CREATE EXTENSION` away.
- **Cloud/PaaS Gate:** Managed Postgres providers whitelist extensions. Verify target PaaS availability *before* designing core features around external extensions (`ip4r`, `hll`, `pgvector`, `citus`, `pg_partman`, `pgMemento`, `RUM`, `pg_search`).
- Introspect installed objects with `\dx+ <ext>` and indexable operators via `pg_opclass ⋈ pg_am ⋈ pg_amop`.

### Extension Selection & Exact Failure Rules

1. **`bloom` (Multi-Column Arbitrary Equality):**
   - Fixed-width bit signature per row (`USING bloom (c1, c2, ..., cN) WITH (length = 80)`). Supports **equality (`=`) ONLY** across arbitrary column subsets (column order irrelevant). Zero false negatives; false positives rechecked in heap (wider `length` -> fewer heap visits, larger index). **Trade-off:** PostgreSQL must **scan the entire bloom index** on every query -> only wins on wide tables where unpredictable ad-hoc equality combinations make B-tree permutations infeasible.

2. **`hstore` vs. `jsonb` vs. `pgMemento` (Schema-Resilient Row Auditing):**
   - Flat `text -> text` dictionary; **`hstore(NEW) - hstore(OLD)`** provides native **value-aware** row diffs (`jsonb` lacks a value-comparing `jsonb - jsonb` diff operator — `jsonb - text` strips by key name only!).
   - Reconstruct typed rows across schema evolution with `populate_record(NULL::schema.tbl, audit.before)`. For transaction-level audit/revert (`revert_transaction()` in FK order, `txid`/`application_name`, DDL versioning), evaluate `pgMemento`; for simple inline audits on PG 18+, prefer trigger-free `RETURNING OLD / NEW` CTEs.

3. **`pg_trgm` (Fuzzy/Typo Search & Indexed `LIKE`/`ILIKE`/Regex):**
   - Language-independent 3-char windows (complements, does not replace, FTS `tsvector` stemming/stop words; noisy on very short strings). Default threshold `pg_trgm.similarity_threshold = 0.3`.
   - Operators: `%` (similarity >= threshold), `<->` (distance `1 - similarity`), `%>` (phrase-left word similarity), `<%` (word-left commutator), `<<->`/`<->>` (word distance).
   - **GiST vs. GIN:** Use **`USING gist(col gist_trgm_ops)`** for single-pass kNN autocomplete (`WHERE title %> $1 ORDER BY title <-> $1 LIMIT 5`); `gin_trgm_ops` accelerates `%`/`LIKE`/`~*` filtering but cannot drive kNN `ORDER BY <->`.
   - **MANDATORY PG 18 UPGRADE RULE:** PG 18 aligned `pg_trgm` (and FTS) with cluster default collation providers and fixed case-folding inconsistencies. Existing pre-PG 18 `gist_trgm_ops`/`gin_trgm_ops` (and FTS) indexes suffer **silent recall loss with zero errors** after upgrading to PG 18 -> query `pg_indexes` and run **`REINDEX INDEX CONCURRENTLY`** immediately post-upgrade!

4. **`intarray` (Boolean Integer-Tag Filtering):**
   - Denormalize tag IDs into `integer[]` + `USING gin(tags gin__int_ops)` and query arbitrary boolean logic with `query_int` (`'1&(2|3)&!4'::query_int`) via `@@` — eliminates multi-way tag self-joins/anti-joins.

5. **Spatial & IP Range Lookup (`point`, `earthdistance`, `ip4r`, PostGIS):**
   - Built-in `point` + GiST `<->` computes **2D Cartesian Euclidean** distance (no CRS validation — enforce `(lon, lat)` strictly to avoid silent hemisphere swaps!).
   - `earthdistance` (install `cube` first!) `<@>` gives spherical statute miles (`* 1609.34` meters), **but** assumes a sphere and point-centroid radii double-count overlapping zones -> use **PostGIS** (`geography(Point, 4326)`, `ST_DWithin`, real polygons) whenever WGS84 accuracy or geofencing matters.
   - **`ip4r` + GiST (`>>=`):** Handles arbitrary non-CIDR `start-end` ranges and locates 1 row among 1.3M blocks in ~4 buffer hits (`0.14 ms`); supports `EXCLUDE USING gist (iprange WITH &&)` for non-overlapping IP plans. Compose with `LATERAL` GiST kNN for single-query IP-to-nearest-POI routing (`1–6 ms`).

6. **HyperLogLog (`postgresql-hll` — Approximate Distinct Counts):**
   - `~1,280 B` sketch estimates tens of billions of uniques within a few percent error. **Domain boundary:** analytics/telemetry only — **NEVER for billing/accounting**.
   - **Composability:** Persist daily `hll` sketches and roll up weekly/monthly uniques via `# hll_union_agg(visitors)` (and `GROUPING SETS`) without double-counting repeat visitors — **NEVER sum daily unique counts** (`SUM(# visitors)` severely overcounts).
   - **Hashing rule:** Hash IPs with `hll_hash_text(ip::text)` (supports IPv4 + IPv6; never 32-bit `hll_hash_integer`).
   - **Write concurrency:** Never `UPDATE` the daily `hll` row per event -> append to a raw `INSERT` buffer and drain via `DELETE ... FOR UPDATE SKIP LOCKED LIMIT batch` -> **mandatory `GROUP BY` pre-aggregation CTE (`hll_add_agg`)** (prevents `ON CONFLICT DO UPDATE` affecting the same row twice!) -> `INSERT ... ON CONFLICT DO UPDATE SET visitors = hll_union(...)`.

7. **Vector & Hybrid Search (`pgvector`):**
   - `vector(n)` (`float4`, fixed dimension) stays transactional (MVCC/ACID/replicated) with relational metadata. **Pin exactly one embedding model per column** (mixing models returns meaningless rankings).
   - **Mandatory Operator <-> Opclass Match** (mismatch silently falls back to `Seq Scan`):
     | Operator | Distance Metric | Required Index Opclass | Notes |
     |---|---|---|---|
     | `<->` | L2 / Euclidean | `vector_l2_ops` | General purpose |
     | `<=>` | Cosine distance | `vector_cosine_ops` | Standard for text embeddings |
     | `<#>` | Negative inner product | `vector_ip_ops` | Fastest when vectors are pre-normalized to unit length |
   - **HNSW (Default) vs. IVFFlat:**
     - **HNSW:** `WITH (m = 16, ef_construction = 64..128)`, query `SET hnsw.ef_search = 100` (**MUST be `>= LIMIT`**). Builds safely on empty tables, incremental inserts, higher recall, 2–4× larger index. Rebuild via `REINDEX INDEX CONCURRENTLY` after heavy full-table delete/re-insert turnover.
     - **IVFFlat:** `WITH (lists = <sqrt(rows)>)`, tune `ivfflat.probes` (`10+`). Smaller/faster build, **MUST populate table BEFORE creating index** (empty-table build creates degenerate centroids) and rebuild when data distribution shifts.
   - **Parallel build, recall & hybrid search:** Raise `max_parallel_maintenance_workers` during index creation. Verify recall empirically against exact scans (`SET enable_indexscan = off;`). Combine semantic top-K + lexical top-K (`pg_trgm` for typos or FTS `ts_rank` for stemming) via `FULL JOIN` **Reciprocal Rank Fusion (RRF, `k = 60`)**: `coalesce(1.0 / (v.rank + 60), 0) + coalesce(1.0 / (l.rank + 60), 0)`.

---

## 3. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Raw user input in `to_tsquery($1)` or unescaped `ts_headline()` pre-`LIMIT` | Unbalanced user punctuation throws SQLSTATE `42601` (500 DoS); `ts_headline` injects `<b>` without HTML-escaping doc content (**XSS**) and re-parses thousands of dropped rows. | Use `websearch_to_tsquery('pg_catalog.english', $1)`; run `ts_headline` post-`LIMIT` with unweighted `tsquery`; strip/sanitize HTML or use safe custom delimiters + output escaping. |
| `to_tsvector(title || ' ' || body)` with nullable `body`, or 1-arg `to_tsvector(col)` | `NULL` propagates through `||` -> `to_tsvector(NULL)` = `NULL` (unsearchable row!); 1-arg `to_tsvector` is `STABLE` (fails DDL or mismatches session config). | Wrap every nullable col in `coalesce(col, '')` and pass explicit 2-arg `'pg_catalog.english'` everywhere. |
| Passing `{1.0, 0.4, 0.2, 0.1}` to `ts_rank` or `ALTER TABLE ADD ... tsvector STORED` live | `ts_rank` reads `{D, C, B, A}` (inverts title/body weights!); `ADD COLUMN ... STORED` rewrites entire table under `ACCESS EXCLUSIVE`. | Pass `{D, C, B, A}`; on live tables use expression `CREATE INDEX CONCURRENTLY` or nullable col + trigger + batched backfill. |
| Upgrading to PG 18 without reindexing `pg_trgm`/FTS indexes | Pre-PG 18 trigram/FTS entries mismatch new collation/case-folding -> **silent recall drop**, zero errors. | Find `gist_trgm_ops`/`gin_trgm_ops`/FTS indexes via `pg_indexes` and run `REINDEX INDEX CONCURRENTLY`. |
| Ungrouped HLL drain -> `ON CONFLICT DO UPDATE`, or summing daily HLL | Duplicate batch key crashes `ON CONFLICT`; summing double-counts repeat visitors; `hll_hash_integer` breaks IPv6. | Pre-aggregate with `GROUP BY` + `hll_add_agg`; roll up with `# hll_union_agg`; hash via `hll_hash_text`. |
| `pgvector` IVFFlat on empty table, op/opclass mismatch, or `ef_search < LIMIT` | Degenerate centroids, silent `Seq Scan` fallback, or truncated recall. | Default HNSW (`ef_search >= LIMIT`), populate before IVFFlat, match op to opclass, verify recall vs exact scan. |
