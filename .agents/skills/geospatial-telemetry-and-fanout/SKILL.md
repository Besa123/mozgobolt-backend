---
name: geospatial-telemetry-and-fanout
description: >-
  Design, implement, and audit adversarial mobile GPS/sensor telemetry ingest, geo-privacy,
  PostGIS 3.x spatial SQL/projections/indexing/MVT/routing, H3 bucketing, partition TTL, and
  multi-instance SSE/WS fan-out on Kotlin/JVM, Ktor, PostgreSQL, PostGIS, H3, and Valkey/Redis.
  Use for clock skew, anti-spoofing, geography(Point, 4326), ST_DWithin/ST_Covers, kNN <->,
  ST_Subdivide, GiST/SP-GiST/BRIN, conflation, or SSE revocation. Not for Kafka/EOS
  (event-streaming-and-kafka), PG DDL (postgres-internals-and-ops), or JWT (backend-security).
---

# Geospatial Telemetry Ingestion, PostGIS Spatial SQL & Live Fan-Out

Principal-level adversarial GPS/sensor telemetry ingestion, geo-privacy, PostGIS 3.x spatial SQL/projections/processing/indexing/MVT, H3 bucketing, telemetry partition TTL, and multi-instance SSE/WebSocket live fan-out for Kotlin/JVM, Ktor, Exposed, PostgreSQL/PostGIS, H3, and Valkey/Redis.

## Activate When
- **Adversarial GPS & mobile telemetry ingest:** Flaky mobile radio links (QUIC, `ChaCha20-Poly1305`), offline burst store-and-forward AEAD, client clock skew, monotonic sequence counters, kinematic plausibility & anti-spoofing, raw trace retention, outage-rate anomaly tracking.
- **Geo-privacy & anti-stalking:** Location coarsening (H3/grid), temporal jitter/mixing, quasi-identifier trajectory re-identification defense, bystander exclusion, immediate post-task purge, nearby-API anti-trilateration/anti-stalking controls.
- **PostGIS 3.x spatial SQL, projections, processing & indexing:** `geography(Point, 4326)` vs. regional UTM/LAEA planar `geometry`, typmods & `security_barrier` views, `ST_Transform` / PROJ 6+ vertical datums, `ST_MakeValid`/`ST_ReducePrecision`/`ST_Subdivide`/`ST_Segmentize`/`ST_CoverageSimplify`, `ST_Covers` vs. `ST_Contains`, `ST_DWithin`, `<->` kNN + `LATERAL`, `|=|` trajectories, `ST_ClosestPoint`, `ST_ClusterKMeans`/`ST_ClusterDBSCAN`, GiST decay/SP-GiST/Hilbert `MATERIALIZED VIEW`, MVT (`ST_TileEnvelope`/`ST_AsMVT`), `pgRouting`, GDAL SSRF hardening.
- **H3 v4, S2, spatial caching, routing tiles & partition TTL:** H3 v4 (`latLngToCell`/`gridDisk`/pentagons/non-strict containment) + geodesic post-filter, S2 `S2RegionCoverer`, Geohash self+8 neighbors, static POI vs. moving-entity caching, vector-tile manifests, hierarchical routing/super-tile ETA pruning, `BRIN minmax-multi` (`autosummarize=on`), TWCS / `DETACH PARTITION CONCURRENTLY`.
- **Multi-instance SSE/WS fan-out & protocol lifecycle:** Valkey/Redis 7.0+ Sharded Pub/Sub (`SPUBLISH`, stateful broker ops) & Streams (`MAXLEN ~`, `XAUTOCLAIM`), authoritative cursor pull, per-entity conflation preserving `Offline`, slow-consumer eviction, server-side sub-second revocation, sibling-timer cancellation, stateful LB draining, WHATWG SSE (`X-Accel-Buffering: no`, HTTP/2), RFC 6455/7692/8441 (`Origin`, `1001`/`1008`, `permessage-deflate`), lean reconnect boot & jittered backoff.

Sibling boundaries: `event-streaming-and-kafka` (event-time watermarks/windowing/joins, Kafka clients/EOS/Connect/MirrorMaker), `postgres-internals-and-ops` (MVCC/VACUUM/DDL/HA), `postgres-sql-and-query-craft` (general SQL/3VL/EXPLAIN), `backend-security` (HTTP/OAuth2/JWT/KMS/SSRF), `privacy-and-human-factors` (account lifecycle/PbD governance).

## Tie-Breaker Order
1. **Adversarial & Privacy Safety > Client Convenience.** Never trust device clocks/GPS coordinates blindly, expose raw trajectories/tokens in streams, or enable unsafe GDAL/in-DB-HTTP surfaces; enforce kinematic checks, coarsening, and sub-second SSE revocation.
2. **Terminal-State & Slow-Consumer Safety > Naive Buffering.** Conflate live updates per entity so slow clients skip stale intermediate positions while ALWAYS delivering terminal `Offline` states; evict stalled consumers so one client never stalls publishers or OOMs nodes.
3. **Geodesic Accuracy, Indexability & Engine-Aligned Storage > Cheap Approximations.** Use WGS84 `geography` or local UTM/LAEA planar CRS (never `EPSG:3857` or raw degrees) with indexable `ST_DWithin`/`ST_Covers`/`<->` `LATERAL`/`ST_Subdivide`, and drop expired telemetry via range partitions rather than row-by-row deletes.
4. **Damped Reconnects & Uniform Load > Synchronized Storms.** Enforce randomized exponential backoff + jitter on mobile/SSE reconnects and cap concurrent streams per principal/IP.

## Pre-Work Algorithm
### Mode A: Design / Implement
1. **Classify the boundary:** Identify custody trust (adversarial mobile client vs. trusted backend), spatial CRS/precision/privacy contract, PostGIS query/index/processing pattern, telemetry storage/TTL tier, and multi-instance live delivery topology.
2. **Open ONLY matching reference(s)** from the Routing Table below.
3. **Apply & verify:** Enforce all Binary Gates & Hard NEVERs; verify spatial queries/indexes (`EXPLAIN (ANALYZE, BUFFERS)`) on real PostgreSQL/PostGIS tests and verify SSE revocation, conflation, and timer cleanup with regression/load tests.

### Mode B: Audit / Review
1. **Inspect critical paths:** GPS timestamp/sequence/kinematic validation, coordinate coarsening & retention, PostGIS CRS/typmods/predicates/kNN/validity/MVT/GDAL config, H3 geodesic post-filters, telemetry partition TTL, Valkey/Redis fan-out queues, per-entity conflation, SSE revocation & coroutine timer cancellation.
2. **Report & fix:** For every defect, state `(Violated Invariant, Concrete Failure/Attack Trace, Sound Fix + Verification Test)` and close all failing Binary Gates.

## Binary Gates (Must Pass)
- [ ] **Adversarial Telemetry & Custody:** Mobile GPS ingest batches/adaptively samples on-client (preserving per-point timestamps), records **append-only server receipt timestamps**, validates monotonic sequence counters + kinematic plausibility + out-of-band corroboration, retains raw trace waveforms, tracks baseline outage rates, and bounds offline duration with misuse-resistant AEAD for store-and-forward batches.
- [ ] **Geo-Privacy & Anti-Stalking:** Stored/broadcast coordinates are coarsened (grid/H3) with temporal jitter where exact timestamps are unneeded; raw traces purge post-task; nearby APIs prevent trilateration/stalking reuse.
- [ ] **PostGIS CRS, Typmods & Validity:** Spatial columns declare explicit typmods (`geography(POINT, 4326)` / `geometry(SUBTYPE, srid)`); derived views cast to typmod (with `security_barrier = true` over heterogeneous tables); distance/area/buffer/simplification run in `geography` or local UTM/LAEA (never `EPSG:3857` or raw `4326` degrees); polygons validate/repair via `ST_MakeValid(..., 'method=structure')`, complex polygons pre-shard via `ST_Subdivide`, and shared borders simplify via `ST_CoverageSimplify` / topology.
- [ ] **Indexable Spatial Queries, H3 v4/S2 & Spatial Caching:** Radius queries use `ST_DWithin` (never `ST_Distance < r`), geofences use `ST_Covers`/`ST_CoveredBy`, negative checks use `LEFT JOIN ... ST_Intersects ... IS NULL`, `ST_Relate` pairs with `&&`, `<->` kNN runs in `ORDER BY ... LIMIT k` (`LATERAL`, accounting for `geography` sphere precision), live-updated GiST uses `WHERE geom IS NOT NULL` + `fillfactor < 90` + `REINDEX CONCURRENTLY`, pure spatial helpers declare `PARALLEL SAFE`, H3 v4 handles pentagons/non-strict containment + geodesic post-filter, static POIs use normalized `(cell_id, id)` rows + cell-quantized cache keys (never raw `(lat, lon)`), and map tiles use server-driven manifests + CDN vector tiles.
- [ ] **PostGIS Ops, MVT & Telemetry TTL:** Append-only telemetry uses `BRIN minmax-multi` (`autosummarize=on`) and daily/weekly `RANGE` partitions expired via `DETACH PARTITION CONCURRENTLY` + `DROP TABLE`; read-mostly spatial locality uses Hilbert `MATERIALIZED VIEW` + `REFRESH ... CONCURRENTLY` (never `CLUSTER`); GDAL uses a minimal driver allowlist (never `ENABLE_ALL`) with `enable_outdb_rasters = false`; MVT/GeoJSON endpoints enforce auth + static table/column allowlists + `(z, x, y)` bounds.
- [ ] **Multi-Instance Fan-Out, Valkey Specs & SSE/WS Lifecycle:** High-fan-out SSE/WS routes bridge via **Valkey/Redis 7.0+ Sharded Pub/Sub (`SPUBLISH`)** (treated as stateful, CPU/NIC-sized) or bounded Streams (`MAXLEN ~`, `XAUTOCLAIM`, DLQ) with authoritative cursor pull, **per-entity conflation preserving `Offline`**, slow-consumer eviction, **server-side sub-second revocation** (never client unsubscribe callbacks), immediate sibling-timer cancellation, stateful LB draining (`1001` vs. `1008`), WHATWG SSE (`X-Accel-Buffering: no`, HTTP/2–3), RFC 6455 `Origin`/frame-cap/no-`permessage-deflate`-on-secrets, bidirectional heartbeats, incremental metering, lean boot snapshots, and full-jitter reconnect backoff.

## Hard NEVER Guards
- **NEVER** trust client-supplied device timestamps or signed GPS pings as tamper-proof, treat stripped-ID GPS trajectories as anonymous (4 spatiotemporal points identify ~95% of individuals), or aggregate unrelated high-incentive penalties on one client signal.
- **NEVER** use native PG `point` `<->` or spherical `earthdistance` for WGS84 geofencing, measure distances/areas/buffers or run planar `ST_Simplify*` in Web Mercator (`EPSG:3857`) or raw `EPSG:4326` degrees, promise an exact radius from H3 `gridDisk` cells alone, call `gridRingUnsafe` without pentagon fallback, use raw `(lat, lon)` as a cache key, or store spatial cell members in mutable JSON arrays.
- **NEVER** use `WHERE ST_Distance(a, b) < r`, `WHERE a <-> b < r`, `WHERE ST_Disjoint(a, b)`, bare `ST_Relate` without `&&`, `ST_Contains` for inclusive boundary geofences (`ST_Covers` instead), swapped `ST_ClosestPoint(pt, road)` args, untyped WKT literals in overloaded functions, or `CLUSTER` on live tables.
- **NEVER** set `postgis.gdal_enabled_drivers = 'ENABLE_ALL'`, perform external HTTP geocoding inside DB functions/triggers, expose unauthenticated `pg_tileserv`/`pg_featureserv` or dynamic `geometry_columns` table selectors, or expire high-volume telemetry via row-by-row `DELETE`s.
- **NEVER** use PostgreSQL `LISTEN`/`NOTIFY` or classic Redis Cluster `PUBLISH` for high-fan-out SSE/WS, daily-autoscale stateful Pub/Sub clusters, use unbounded Valkey `XADD` without `MAXLEN ~` or omit `XAUTOCLAIM`, replace per-entity conflation with drop-oldest FIFO buffers (drops `Offline` -> ghost pins), rely on client callbacks to unsubscribe revoked users, launch uncancelled sibling timer coroutines alongside an SSE loop, serve browser SSE over HTTP/1.1 or without `X-Accel-Buffering: no`, put tokens/PII in SSE/WS URLs, or ship unauthenticated/cleartext streaming "temporarily".

## Routing Table (Open Only What Applies)
| Task or Engineering Boundary | Open Reference |
|---|---|
| Mobile GPS ingest & adaptive batching (QUIC, `ChaCha20-Poly1305`, offline AEAD), clock skew, kinematic anti-spoofing, geo-privacy & anti-stalking, H3 v4/S2/Geohash spatial caching, routing tiles & super-tile ETA pruning, `BRIN minmax-multi` & TWCS/partition TTL | [telemetry-ingestion-and-geospatial.md](./references/telemetry-ingestion-and-geospatial.md) |
| PostGIS 3.x `geometry` vs. `geography`, typmods/views, SRS/PROJ 6+/UTM/Web Mercator ban, DE-9IM/`ST_Covers`/`ST_Disjoint`, `ST_DWithin`/`<->` kNN/`LATERAL`/`|=|`, `ST_MakeValid`/`ST_Subdivide`/`ST_CoverageSimplify`/`ST_Cluster*`, GiST/SP-GiST/Hilbert MV, MVT/GeoJSON/`pgRouting`, GDAL SSRF security | [postgis-spatial-sql-and-tuning.md](./references/postgis-spatial-sql-and-tuning.md) |
| Multi-instance SSE/WS fan-out (Valkey/Redis Sharded Pub/Sub `SPUBLISH` & Streams `XAUTOCLAIM` vs. PG `LISTEN`/`NOTIFY`), spatial-cell & lazy presence fan-out, per-entity conflation, server-side revocation & sibling-timer cleanup, LB draining, WHATWG SSE (`X-Accel-Buffering: no`, HTTP/2) & RFC 6455/7692/8441, reconnect jitter & Domain DoS | [realtime-fanout-and-sse-lifecycle.md](./references/realtime-fanout-and-sse-lifecycle.md) |
