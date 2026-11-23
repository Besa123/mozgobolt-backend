# Mobile Telemetry Ingestion, Anti-Spoofing, Geo-Privacy & Geospatial Storage

## 1. Mobile Telemetry Ingestion Over Flaky Networks
- **Transport Physics & Adaptive Client Batching:** Over lossy cellular networks (tunnels, handovers, radio sleep cycles), TCP retransmitting stale GPS coordinates wastes battery and mobile bandwidth via head-of-line (HoL) blocking when newer coordinates already supersede lost packets, and radio sleep triggers repeated TCP+TLS handshake churn.
  - Prefer **HTTP/3 (QUIC, RFC 9000/9114)** where supported (0-RTT/connection migration across Wi-Fi <-> cellular IP changes, independent streams) or explicit client-side superseding queues over HTTP/2 keep-alive that coalesce/batch telemetry instead of retrying obsolete live pings.
  - **Client-Side GPS Batching & Speed-Adaptive Cadence:** Record GPS locally at ~1 Hz but batch and POST every **15–30s** over keep-alive (slowing cadence automatically when stationary or stuck in traffic), preserving exact per-sample coordinates and timestamps -> cuts ingest QPS by ~15x and saves mobile radio/battery without losing trajectory fidelity.
  - **Mobile ARM Crypto:** On constrained ARM devices lacking hardware AES-NI, prefer **`ChaCha20-Poly1305` (RFC 8439)** for fast, constant-time software AEAD.
- **Clock Drift & Tamperable Device Clocks:** Field/mobile clocks drift (NTP skew) and users can manually rewind/fast-forward OS time.
  - **NEVER** rely solely on device timestamps for freshness, ordering, or authorization!
  - Pair client `eventTime` with **per-device monotonic sequence counters** (`seq`), **publisher-generated `eventId`** (dedup), and **append-only server receipt timestamps (`receivedAt`)** (immune to clock rewind). Use server-issued challenges or strictly monotonic server-versioned `ETag`s for state sync freshness.
- **Offline / Store-and-Forward Burst Controls:**
  1. **Bound max offline operating duration** (reject or flag stale bursts beyond policy window).
  2. **Disallow high-risk mutations offline** (e.g., shift handover, settlement, privilege changes).
  3. **Protect store-and-forward batches across untrusted gateways/brokers** with misuse-resistant AEAD (**`AES-GCM-SIV` RFC 8452** or `AES-SIV` RFC 5297 with fresh random IV in final AAD, or 192-bit nonce `XChaCha20-Poly1305`).
  4. If using locally attenuated capability tokens (expiry + geofence caveats) or pre-fetched PoP tokens for offline actions, explicitly bound and document the **revocation blind-spot window**.

## 2. Adversarial Telemetry Custody & Anti-Spoofing
Client and vehicle telemetry units live permanently in **adversarial custody**: real-world fleet fraud is predominantly procedural (~70%: mid-shift driver/device swapping "ghosting", clock rewind, collusion) and ~20% physical/sensor tampering. Even hardware-signed or cryptographically authenticated clients fall to **physical/OS-layer analog-hole spoofing** (Android/iOS mock-location apps, rooted hooks, civilian SDR GPS spoofing).

### Mandatory Server-Side Verification Controls
1. **Kinematic Plausibility Bounds:** Reject or quarantine telemetry violating vehicle physics (max realistic velocity, acceleration/deceleration, instantaneous teleportation jumps, impossible altitude/heading discontinuities).
2. **Out-of-Band Multi-Source Corroboration:** Cross-check GPS traces against road networks (map-matching), geofence entry/exit events, shift/order handovers, and coarse cell/IP region (**treat IP geolocation strictly as a soft risk signal** — high FP/FN due to carrier CGNAT/VPNs, never as hard auth/location proof).
3. **Append-Only Server Receipt Timestamps:** Persist immutable server `received_at` alongside client `event_time` so clock-rewind attacks leave an unforgeable forensic gap (`event_time` vs. `received_at`).
4. **Raw Trace Waveform Retention:** Retain granular telemetry traces during active audit/dispute windows rather than collapsing streams into coarse binary flags (`ok`/`violation`) — forensic reconstruction and false-positive appeals require the underlying trace.
5. **Statistical Baseline Outage Tracking:** Track per-device/driver telemetry outage rates against fleet baselines (~1%/year typical hardware failure) to detect deliberate offline-grace-period abuse (killing GPS/app or power-cycling trackers to hide unauthorized stops).
6. **Incentive & Multisensor Fusion Discipline:**
   - **NEVER** aggregate unrelated high-incentive penalties onto a single client-reported telemetry signal (concentrating incentives makes spoofing profitable).
   - Model **multisensor fusion ROC** deliberately: combining detectors with `OR` inflates false-alarm rates; combining with `AND` lets an attacker blind a single cheap sensor to evade detection.

## 3. Geospatial Privacy, Re-Identification & Anti-Stalking
- **Mobility Uniqueness & Fragment Aggregation:**
  - Just **4 spatiotemporal location points** uniquely identify **95%** of individuals (and demographic quasi-identifiers like `DOB + gender + 5-digit ZIP` uniquely identify **87%** of US adults).
  - Stripping user IDs or usernames from GPS trajectories **does NOT anonymize them**. Combining benign fragments (`vehicle/plate ID + coordinates + timestamp`) creates high-sensitivity real-time person tracking -> treat live-tracking aggregators and fan-out hubs as **high-sensitivity security targets**.
  - Location sensitivity is **time-varying**: a trace that seems harmless today can become life-safety-critical tomorrow (e.g., stalking or domestic-abuse survivor). Raw traces also leak routines, speed/fitness, work schedules, and when a home is empty.
- **Geo-Telemetry Privacy Architecture (Design from Day 1):**
  1. **Coarsen (`Summarize`):** Store and broadcast only the spatial resolution needed for the task (e.g., 100 m grid or appropriate H3 cell resolution for discovery/dispatch rather than raw 6-decimal GPS).
  2. **Temporal Jitter / Mixing (`Perturb` + `Mix`):** When exact arrival timestamps are unneeded (e.g., crowdsourced road/area telemetry), round/jitter timestamps to prevent speed inference or home-departure profiling.
  3. **Area Counters (`Group`):** Aggregate server-side analytics into spatial-bucket counters instead of per-device trajectory logs.
  4. **Edge Isolation (`Distribute`) & Bystander Exclusion:** Run raw high-rate sensor filtering on-device where feasible; exclude bystander audio/media capture.
  5. **Immediate Purge (`Destroy`):** Purge raw high-precision location traces immediately post-task / post-dispute window; enforce instant visibility revocation.
- **Anti-Stalking & Nearby-API Hardening:** Before exposing any "nearby vehicles/users" API, model stalking/scraping reuse (grid-sweeping trilateration): enforce minimum distance/cell coarsening, strict rate/query-area budgets, authorization scopes, and unwanted-tracker notification signals where physical objects/devices are tracked.

## 4. Spatial Indexing (H3 v4, S2, Geohash), Caching & Routing Tiles
### Choosing Spatial Primitives (PostGIS vs. H3 v4 vs. S2 vs. Geohash)
| Primitive | Geometry & Hierarchy | Pitfall | Use When |
|---|---|---|---|
| **Native PG `point` + GiST `<->`** | 2D flat Cartesian Euclidean | Silent `(lat, lon)` vs. `(lon, lat)` swaps; completely wrong distances away from equator | **NEVER** for Earth GPS coordinates! |
| **PG `earthdistance` (`cube` + `<@>`)** | Spherical Earth + point centroids | Ignores WGS84 ellipsoid; point-centroid radii double-count overlapping zones; no real polygon geofences | Legacy coarse approximations only |
| **PostGIS `geography(Point, 4326)`** | WGS84 ellipsoidal geodesic (meters) | Higher CPU per row on raw 10k-vertex polygons -> pre-shard via `ST_Subdivide(geom, 256)` | **Default** for exact WGS84 proximity (`ST_DWithin`, `ST_Distance`), polygon geofencing (`ST_Covers`), MVT, and `pgRouting` — see [postgis-spatial-sql-and-tuning.md](./postgis-spatial-sql-and-tuning.md) |
| **Uber H3 v4 (`latLngToCell` / `gridDisk`)** | Hexagonal (+ **12 pentagons**/res), **non-strict** aperture-7 | `gridDisk(cell, k)` counts **cell hops** (not meters!); `gridRingUnsafe` throws on pentagons; children protrude slightly past parent boundary | **Live-map Pub/Sub cell sharding, nearby candidate bucketing, heatmaps/dispatch** — ALWAYS apply a final exact geodesic post-filter! |
| **Google S2 (`S2CellId`, levels 0–30)** | Spherical quadtree on 64-bit Hilbert curve, **strict** 4-way | Unequal neighbor distances (`1x` vs `sqrt(2)x`); steeper debugging curve | **Arbitrary polygon geofencing (`S2RegionCoverer` min/max level + max cells) & 1D B-tree range scans** |
| **Geohash (Base32 Z-order)** | Rectangular, strict 32-way prefix tree | Severe pole distortion; equator/prime-meridian discontinuity (`u000` vs `ezzz` share 0 prefix); PG `LIKE 'p%'` needs `text_pattern_ops`/`COLLATE "C"` | Simple DB/Redis POI bucketing querying **self + 8 neighbors** + exact distance filter (drop trailing char to expand sparse areas) |

- **Uber H3 v4 Precision Rules:**
  - Use v4 API names (`latLngToCell`, `cellToLatLng`, `cellToBoundary`, `gridDisk`, `gridDiskDistances`, `polygonToCells`, `cellToParent`, `greatCircleDistance`). Resolution sizing anchors: **res 6** (~36.1 km², 3.23 km edge), **res 7** (~5.16 km², 1.22 km edge), **res 8** (~0.74 km², 461 m edge — sweet spot for 1–5 km live discovery), **res 9** (~0.105 km², 174 m edge — urban discovery / ~200–500 m privacy coarsening), **res 10** (~0.015 km², 66 m edge).
  - **Pentagon & Protrusion Guards:** Handle 5-neighbor pentagons cleanly (`gridDisk(pentagon, 1)` returns **6** cells, not 7; avoid `gridRingUnsafe` without pentagon fallback). Because H3 aperture-7 children protrude outside parent edges, never assume `cellToParent(c, p) == P` proves geometric containment — add a 1-ring halo or run exact PostGIS `ST_Covers`. Size `k` conservatively against minimum cell inradius and ALWAYS filter exact geodesic distance before returning results.
- **Static POI Discovery vs. Dynamic Moving-Entity Architecture:**
  - *Static POIs (read-heavy, infrequent updates):* Store normalized **`(cell_id, entity_id)` composite-key rows** (NEVER a mutable JSON array column per cell -> forces O(N) scans & row locks on update). **NEVER use raw `(lat, lon)` as a cache key** (GPS jitter + micro-movement destroy hit rate) — quantize cache keys to spatial cells at discrete supported radii + separate `entity_id -> detail` cache, fetching neighbor cells in parallel. Don't prematurely shard a ~2–5 GB spatial index that fits in DB RAM (scale reads via read replicas first). For in-memory Quadtrees (~100 items/leaf), roll deployments incrementally (avoid simultaneous blue/green DB stampede) and stagger nightly cache invalidation.
  - *Dynamic Moving Entities (high-frequency GPS):* Split hot live positions into a **TTL-backed Valkey/Redis cache** (inactivity TTL refreshed per ping -> auto-purges offline entities) decoupled from a write-optimized partitioned location-history store + Kafka/stream pipeline for downstream traffic/ETA/analytics consumers.
- **Map Tiles, Routing Tiles & Adaptive ETA Pre-Filtering:**
  - Serve precomputed **vector tiles (MVT/WebGL)** behind CDN POPs (zoom pyramid total = `4/3 * S_max_zoom`; far smaller bandwidth and smoother zooming than raster PNGs). Serve tile URL templates/manifests from a lightweight server service rather than hardcoding tile-hash URL generation into mobile binaries (avoids multi-year upgrade lock-in).
  - Partition large road graphs into **3-tier hierarchical routing tiles** (local streets -> arterials -> highways) stored as serialized binary adjacency lists in object storage + local cache for on-demand A* traversal. To locate active navigating routes impacted by a traffic/geofence event without `O(routes * tiles)` scans, store each active route's **hierarchical super-tile chain** `[r_1, super(r_1), ..., super^k(r_1)]` up to the smallest tile enclosing both origin and destination for an O(1) containment pre-filter (and track alternate routes so users reroute back when congestion clears).
- **Longitude/Latitude Axis Discipline:** PostGIS WKT/WKB/GeoJSON (`ST_Point(lon, lat, 4326)`) is strictly **`(X = longitude, Y = latitude)`**, whereas many mobile/JSON APIs and Leaflet use `(lat, lon)`. Encapsulate coordinates in a strongly typed value object validating `lat in -90.0..90.0` and `lon in -180.0..180.0` to eliminate silent axis swaps permanently.
- **IP-to-Nearest-POI Routing:** Compose `ip4r` GiST (`>>=`) + `LATERAL` GiST kNN (`<->`) for ~1–6 ms single-query lookup (keeping IP geo strictly advisory).

### Append-Only Telemetry `BRIN` Rules (PG 14+)
- Use **`BRIN minmax-multi`** (`timestamptz_minmax_multi_ops(values_per_range = 16..32)`) instead of classic `minmax` — classic `minmax` collapses to ~0 pruning efficiency after just 0.1% out-of-order writes or random retention deletes!
- Enable **`autosummarize = on`** (or aggressive insert-triggered autovacuum) so "last N minutes" queries do not full-scan unsummarized tail page ranges.
- Use BRIN `bloom` ONLY when `device_id`/`fleet_id` is physically clustered per block range; spatial BRIN `inclusion` requires **PostGIS 3.2.0+** (for GiST live-GPS decay, SP-GiST overlapping routes, Hilbert clustering, and PostGIS SQL tuning, open [postgis-spatial-sql-and-tuning.md](./postgis-spatial-sql-and-tuning.md)).

## 5. High-Volume Telemetry TTL & Storage Layout
- **Zero-Rewrite TTL Expiration (TWCS Pattern):**
  - Row-by-row `DELETE FROM telemetry WHERE received_at < now() - interval '30 days'` triggers massive vacuum churn, dead-tuple bloat, index fragmentation, and SSD FTL garbage-collection latency cliffs.
  - In LSM engines, use **Time-Window Compaction Strategy (TWCS)** to drop whole expired SSTables with zero rewrite amplification.
  - In **PostgreSQL**, mirror TWCS using **daily or weekly declarative `RANGE (received_at)` partitions** (with **NO `DEFAULT` partition**, which blocks online detach!) and expire old windows via **`ALTER TABLE ... DETACH PARTITION ... CONCURRENTLY`** followed by **`DROP TABLE`**.
- **Dedicated Append-Log Volumes:** Interleaving heavy append-only write streams (WAL + telemetry heap/index writes) on one block device destroys physical sequentiality and compounds SSD FTL write amplification. Isolate heavy append logs (`pg_wal`, broker logs) onto dedicated volumes aligned to storage/DB page boundaries (8 KB).

## 6. Failure Traces
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Promise "within 5 km" using **H3 `gridDisk(cell, k)`** alone, or call `gridRingUnsafe` / `cellToParent` blindly | `gridDisk` counts hex hops (not meters); 12 pentagons per res crash `gridRingUnsafe` & return 6 cells; protruding children violate strict parent containment. | Size `k` conservatively + filter exact geodesic distance (`ST_DWithin`/Haversine); use `gridDiskDistances` over `gridRingUnsafe`, and verify strict geofences with `ST_Covers` or S2. |
| Use **raw `(lat, lon)` as a spatial cache key** or store cell POIs as a **JSON array column** | GPS jitter & micro-movement give ~0% cache hit rate; JSON array forces O(N) duplicate scans & row locks on every POI update. | Quantize cache keys by spatial cell (`H3`/`geohash` at discrete radii) and store normalized `(cell_id, entity_id)` composite-key rows. |
| Send **1 Hz unbatched GPS pings** over cellular HTTP or hardcode **tile-hash URLs** in mobile apps | 15x ingest QPS & battery drain from constant radio wake-ups; hardcoded mobile tile URLs lock in CDN/index schemes for years. | Batch 1 Hz GPS locally every 15–30s (speed-adaptive) preserving per-point timestamps, and serve tile URL manifests from a lightweight backend service. |
| Use native PG **`point` + GiST `<->`** for nearby vehicle search | Untyped `(x, y)` silently swaps `(lat, lon)`; Euclidean degree math warps longitude distance by `cos(lat)` (wrong by >30% at 47°N!). | Use typed `GeoPoint(lat, lon)` + PostGIS `geography(Point, 4326)` with `ST_MakePoint(lon, lat)` and `ST_DWithin`/`ST_Distance`. |
| Continuously `UPDATE` live vehicle `geom` in a default **GiST index** without rebuilds | Internal R-tree bounding boxes expand monotonically with every move; `NULL` offline rows scatter across subtrees -> nearby search degrades from 2 ms to 200+ ms over weeks. | Use `WHERE geom IS NOT NULL`, `fillfactor = 75`, and scheduled `REINDEX INDEX CONCURRENTLY` (or serve live-only positions from in-memory/Valkey geo-conflated index). |
| Trust **device-signed GPS pings** for driver payout / compliance | Driver installs OS mock-location app or swaps phone mid-shift -> cryptographically valid signature wraps forged coordinates ("analog hole"). | Enforce server-side kinematic bounds, multi-source corroboration, append-only `received_at`, raw trace retention, and outage-rate anomaly tracking. |
| Strip `user_id` from raw GPS logs and publish as **"anonymous analytics"** | 4 spatiotemporal points re-identify 95% of drivers/customers via home/work routines -> severe privacy breach & stalking vector. | Coarsen to area grids/H3 cells, apply temporal jitter, aggregate into area counters, and purge raw traces immediately post-task. |
| Expire telemetry with classic **`BRIN minmax` + daily `DELETE`** | 0.1% out-of-order offline bursts + deletes stretch `minmax` ranges across the whole table (0% pruning) and trigger vacuum/SSD FTL storms. | Partition by day/week (`RANGE`), index with `BRIN minmax-multi` (`autosummarize=on`), and drop expired partitions via `DETACH PARTITION CONCURRENTLY` + `DROP TABLE`. |
