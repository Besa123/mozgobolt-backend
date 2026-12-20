# Pagination, Filtering, Search, Transfer & Geospatial Wire Contracts

## 1. Keyset Pagination Contract (Mandatory From v1)
Retrofitting pagination onto an unpaginated `GET /collection` endpoint is a **silent breaking change**: existing clients read only page 1 and silently compute wrong averages/backups with zero HTTP errors. Paginate every unbounded `List` endpoint from day one.

### Three-Field Wire Contract
- **Request:** `maxPageSize?: int` (maximum — NEVER exact!; `min = 1`, sensible domain-driven `default` and `max`), `pageToken?: string` (opaque continuation cursor). Never use the HTTP `Range` header for JSON list pagination (proxies strip non-binary `Range`).
- **Response (Object Envelope):** `{ data: T[], nextPageToken?: string, metadata?: { pagination, sort, filters } }` (use one consistent generic collection key like `data` or `results` API-wide; `nextPageToken` omitted/`null`/empty ONLY when no further results exist). **Empty search/list results MUST return `200 OK` with `{ data: [] }` — NEVER `404 Not Found`!** Classify status codes per user journey in SLIs/monitoring (never treat all `4xx` uniformly — zero search hits is a valid `200 OK` success).
- **Optional query parameters rule:** All filter, sort, and pagination query parameters MUST be optional (a required query parameter signals a missing path parameter). Provide a helpful default `sort` (e.g., `date:desc`).

### Non-Negotiable Pagination Invariants
1. **Sole termination signal:** Clients MUST keep paging while `nextPageToken` is non-empty — **even if `results.length < maxPageSize` OR `results` is empty (`[]`)** (e.g., server hit its per-request scan-time budget of 180 ms on a sparse filter without reaching the end of the dataset).
2. **`maxPageSize` bounds:** Reject `< 1` with `400`; cap/clamp excessively large values cleanly to a bounded server maximum; keep defaults aligned to typical screen/use-case sizes (not 10,000) so callers never trigger accidental mega-downloads.
3. **Opaque AEAD-encrypted cursors (ban raw `OFFSET`/`LIMIT` & bare Base64):**
   - **Never** expose `?offset=&limit=` or bare Base64 `{"offset":30}` on public APIs: `OFFSET` degrades linearly ($O(\text{offset}+\text{limit})$ -> deep `?page=100000` CPU/I/O DoS), drifts under concurrent inserts/deletes (duplicate or skipped rows), and leaks storage internals.
   - Back cursors with deterministic **keyset / seek pagination** (`ORDER BY sort_key, pk` with `ROW(sort_key, pk) > ($1, $2)` for `NOT NULL` keys, or expanded predicate for mixed ASC/DESC), keeping every page $O(\log N + \text{page\_size})$ and drift-free.
   - Encrypt cursor payloads with **AEAD (`AES-256-GCM` / `ChaCha20-Poly1305`)** and bind **AAD to `(endpoint, principalId, filterHash, sortSpec)`** so callers cannot inspect/forge cursors or replay a cursor across filters or users.
   - Set a documented finite cursor TTL (e.g., 60 min); expired tokens return `400`/`410` instructing the client to restart iteration.
4. **Consistency & Counts:**
   - Explicitly document whether multi-page reads guarantee a point-in-time snapshot or may represent a live "smear" as rows change.
   - **Omit exact `totalResults`** on large/growing collections (exact `COUNT(*)` becomes prohibitively slow or unscalable). If UI requires an approximate figure, name it `resultCountEstimate`.
   - **Guard `FETCH FIRST n ROWS WITH TIES`:** Never apply `WITH TIES` on untrusted or low-cardinality sort keys without a unique PK tie-breaker or hard row cap (boundary ties can return the entire table).
5. **Chunked single-resource reads:** For exceptionally large single structured resources, support `GET /col/{id}:read` (`maxBytes`, `pageToken`) returning `{ chunk, fieldMask, nextPageToken }` and aborting (`409`/`412`) if the resource mutates mid-read.

## 2. Filtering Contract (Query Params, String DSL & Strict AST Security)
1. **Guessable filters & explicit range semantics:** Mirror response property names (dotted notation `amount.value`); use explicit inclusive/exclusive operators (`gte`/`gt`/`lte`/`lt`) rather than ambiguous `min`/`max` or `from`/`to`; avoid filtering on unreturned hidden properties.
2. **Sensitive or long filters (`POST /resources/search`):** Whenever search criteria contain sensitive PII (names, SSNs, card numbers) OR filter sets push URLs near **`2,000` characters**, move the filter payload into the request body of **`POST /resources/search`** so sensitive inputs never leak into proxy/gateway/browser access logs and URLs never truncate.
3. **String DSL over nested JSON AST:** For complex boolean queries, expose `filter: string` / `q` (CEL / AIP-160 style: `status = "active" AND createdAt >= "2026-01-01T00:00:00Z"`) so server filtering capabilities evolve without client schema churn.
4. **Hermetic single-resource evaluation:** `evaluate(filter, resource): boolean` MUST depend solely on fields already on the target resource — **never** allow filters to trigger cross-resource joins, subqueries, or external network lookups (unbounded latency & DoS).
5. **Hard SQL Injection & ReDoS Defense:**
   - **NEVER** pass or interpolate user `filter` strings directly into SQL `WHERE`.
   - Parse into a bounded AST (cap max expression length, nesting depth, clause count, and `IN`-list cardinality), map field names and operators strictly through a **static per-endpoint allowlist**, and emit parameterized bind values (`$1..$N`).
   - **NEVER execute raw caller-supplied regexes** against JVM `java.util.regex` or PostgreSQL `~` without a linear-time engine (RE2), strict length/complexity caps, and index backing (blocks catastrophic backtracking ReDoS and full-table scan DoS).
6. **Fail-fast strictness:** Reject unknown field names (`ttile = "x"`) and type mismatches (`count = "abc"`) with `400 Bad Request` + clear position diagnostic — **NEVER** silently evaluate them to `false` (hides client bugs and becomes catastrophic when the same parser backs `:purge`).
7. **Array filtering & custom functions:** Ban positional index filters (`tags[0] = "urgent"`); provide membership predicates (`"urgent" IN tags`). Expose complex matching only via explicitly allowlisted functions (`endsWith(name, "...")`, `hasPrefix(...)`).

## 3. Full-Text Search API Contracts
- **Safe user-query parsing:** Parse raw user search strings on PostgreSQL using **`websearch_to_tsquery`** (supports `"quoted phrases"`, `OR`, `-negation` cleanly without throwing 500 syntax errors on punctuation/operators like raw `to_tsquery`).
- **Post-`LIMIT` snippet generation:** Compute `ts_headline` ONLY on the final paginated slice (after `LIMIT`), never over all matched rows.
- **No raw HTML in JSON:** Never emit unescaped `<b>...</b>` tags directly into JSON search/turn-instruction responses (DOM XSS footgun if clients render with `innerHTML`). Emit structured highlight offset spans or safe non-HTML markers, or strictly escape before wrapping.

## 4. End-to-End Latency Physics, Blobs & Transfer Contracts
- **RTT-bound chatty APIs:** User abandonment spikes past 1.5–3s. Sequential chatty client-to-API round-trips scale with `hops × messages` (RTT-bound, NOT bandwidth-bound — faster pipes or bigger servers cannot fix 20 sequential calls).
- **Contract-driven aggregate transfer models:** Design explicit aggregate read DTOs (with selective sub-object expansion / field projection) so UI/mobile screens load in **1–2 round trips** while backend/DB schemas evolve independently behind the transfer contract. Avoid **stamp coupling** (passing bloated full-entity payloads when callers need 2 fields): `2,000 req/s × 500 KB = 1 GB/s` vs. `2,000 req/s × 200 B = 400 KB/s` (2,500× bandwidth gap).
- **Media / large blob offloading:** PostgreSQL `bytea` (~1 GB max) has no chunked wire streaming (`SELECT` materializes the whole blob in DB RAM, network buffer, and JVM heap). Serve large media via **object storage (S3) + short-lived DB-authorized pre-signed URLs** (with immutable object keys and upload-then-commit + outbox GC).
- **Canonical cache-friendly URLs:** Replace arbitrary cache-busting query ranges (`?from=1700000001&to=1700000061`) on hot public read feeds with canonical CDN-cacheable routes (`/data/recent`, quantized bucket windows).

## 5. Geospatial Wire Formats, Coordinate Order & Mobile Tile Contracts
| Use Case | Recommended Wire Format | Mandatory Contract Rules |
|---|---|---|
| Large / zoomable map vector layers | **Mapbox Vector Tiles (MVT / Protobuf `/{z}/{x}/{y}.pbf`)** behind reverse proxy / CDN | Keep tiles slim (geometry + feature IDs + display props); fetch heavy feature attributes via targeted JSON detail endpoints. |
| Small interactive feature sets | **GeoJSON (RFC 7946)** (`application/geo+json`) | Strictly WGS84 (`EPSG:4326`) with coordinate order **`[longitude, latitude]`** (`[x, y]`). Never omit axis order documentation — Leaflet/mobile SDKs frequently use `(lat, lon)` while GeoJSON/PostGIS use `(lon, lat)`! |
| Raster/vector tile addressing | **Deterministic `XYZ` / `WMTS`** | Validate tile bounds strictly (`0 <= z <= maxZoom`, `0 <= x, y < 2^z`). Prefer discrete tile grids over uncacheable floating-point `BBOX` WMS requests. |
| Mobile map/routing tile URLs | **Server-driven tile URL templates / manifests** | Never hardcode tile-hash URL generation into mobile binaries (slow app upgrade cycles lock schemes in for years). Serve versioned tile URL templates/manifests from a lightweight config endpoint. |

- **Spatial lookup precision honesty:** If nearby endpoints use H3 `gridDisk` or geohash prefixes, apply a final geodesic distance filter (`ST_DWithin` / Haversine) before returning results — never promise an exact meter radius from hex-hop buckets alone.

## 6. Failure Traces
| Temptation / Bug | Concrete Failure / Attack Trace | Sound Fix |
|---|---|---|
| Shipping `GET /orders?offset=50000&limit=50` | Deep offset scans 50,050 rows per call (CPU/I/O DoS); concurrent inserts shift rows so client sees duplicates and skips orders silently. | Use keyset seek pagination inside an AEAD-encrypted opaque `pageToken` with context AAD. |
| Halting pagination client loop when `results.length < maxPageSize` | Server stops at 180 ms time budget returning 4 items + non-empty `nextPageToken`; client stops early and silently loses remaining 90% of data. | Document and test that ONLY an empty/`null` `nextPageToken` signals end-of-list. |
| Translating user `filter` directly into SQL `WHERE` or skipping AST bounds | SQL injection via crafted filter; deeply nested `OR` / regex / unindexed fields trigger full-table scan or ReDoS outage. | Parse into depth/clause-capped AST against static field/operator allowlist and bind all literals as SQL parameters. |
| Mixing `(lat, lon)` and `[lon, lat]` across JSON/GeoJSON/mobile SDKs | Vehicle pings and geofences plot in the ocean (swapped coordinates pass naive `[-90, 90]` checks for mid-latitudes like `(47, 19)`!). | Enforce RFC 7946 `[lon, lat]` in GeoJSON and explicit named `{ "latitude": ..., "longitude": ... }` fields in non-GeoJSON JSON DTOs. |
| Returning raw `ts_headline` `<b>` HTML or `html_instructions` in JSON | Web/hybrid client renders field into DOM via `innerHTML` -> stored/reflected DOM XSS. | Return structured highlight ranges or plain text + explicit safe markup tokens. |
| Hardcoding CDN tile-hash paths in Android/iOS apps | Changing tile sharding or storage buckets breaks years-old mobile app versions in the wild. | Fetch tile URL templates/manifests dynamically from a server-controlled endpoint. |
