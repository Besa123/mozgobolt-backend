# PostGIS 3.x Spatial SQL, Projections, Proximity, Processing & Query Tuning

## 1. Spatial Data Types, Typmods & Coordinate Systems
### `geometry` vs. `geography` Selection
| Dimension | `geometry` (Planar Cartesian) | `geography` (Geodetic WGS 84 Spheroid) |
|---|---|---|
| **Coordinate & Unit Model** | Flat Cartesian grid in SRS units (meters, feet, or degrees for `EPSG:4326`) | Curved ellipsoidal surface (default `EPSG:4326`, any geodetic CRS since PostGIS 2.2); distances/areas always in **meters / m²** |
| **Scale & Accuracy** | Fast and accurate ONLY inside a regional measure-preserving projection (UTM, LAEA, State Plane); flat `EPSG:4326` warps longitude by `cos(lat)` | Accurate across continents, poles, and antimeridian (`±180°`) without managing multiple SRIDs |
| **Performance** | Fastest for all overlays, buffers, and polygon checks | Point-to-point speed ≈ `geometry`; **complex polygons & long linestrings are ~10x slower** |
| **Function Surface** | Full 2D/3D/M, curves, TINs, polyhedral surfaces, full GEOS overlay/simplification/topology | Smaller 2D-focused function set; wrapper functions like `ST_Buffer` internally project to a temporary planar CRS and back (unreliable for polar/global shapes) |

- **NEVER Use Native PostgreSQL Geometric Types (`point`, `polygon`, `box`, `circle`, `path`):** No SRIDs, no geodesic math, no SQL/MM interoperability.
- **Always Declare Explicit Typmods:** Define columns as `geography(POINT, 4326)` or `geometry(MULTIPOLYGON, 32631)` — never bare `geometry`. Typmods enforce subtype + SRID + dimension integrity, auto-register metadata in `geometry_columns` / `geography_columns`, and stop GIS clients from scanning whole tables to infer types.
  - *Exception:* Typmods validate **before** `BEFORE INSERT/UPDATE` triggers run, and all partitions of a partitioned table must share identical typmods (relax parent typmod to `geometry(GEOMETRY, srid)` + per-partition `CHECK (GeometryType(geom) = 'POINT')` only when partitioning by subtype).
- **Views Over Derived or Heterogeneous Spatial Columns:**
  - Derived expressions (`ST_Transform`, `ST_Centroid`) lose typmod metadata in `geometry_columns` unless cast explicitly: `ST_Transform(geom, 32631)::geometry(POINT, 32631)`.
  - Homogeneous views over heterogeneous `geometry` columns MUST add **`WITH (security_barrier = true)`** so the planner cannot push outer spatial predicates ahead of `ST_GeometryType(geom) = 'ST_Point'` and crash the cast on non-point rows; pair with a matching partial expression GiST index `USING gist ((geom::geometry(POINT, srid))) WHERE ST_GeometryType(geom) = 'ST_Point'`.
- **Axis Order & Strongly Typed Coordinates:** PostGIS WKT/WKB/GeoJSON (RFC 7946) use **`(X = longitude, Y = latitude)`**, whereas Leaflet and many mobile APIs use `(lat, lon)`. Construct points cleanly with `ST_Point(lon, lat, 4326)::geography` (PostGIS 3.2+; or `ST_SetSRID(ST_MakePoint(lon, lat), 4326)::geography`) from a validated value object (`lat in -90..90`, `lon in -180..180`).
- **Coordinate vs. Geometry Dimension:** Coordinate dimension (`ST_CoordDim`: 2/3/4 for X/Y/Z/M) >= geometry dimension (`ST_Dimension`: 0 point, 1 line, 2 polygon, 3 solid polyhedral surface). Adding `Z` does NOT make a polygon volumetric (`ST_MakeSolid` + `ST_3D*` required; standard 2D `ST_Length`/`ST_Area`/`ST_Intersects` ignore Z). The `M` coordinate is a linear non-spatial measure (e.g., epoch seconds for `LINESTRINGM` trajectories), unchanged by `ST_Transform`, and cannot be `NULL` on individual vertices.

## 2. Spatial Reference Systems, Projections & PROJ 6+
- **NEVER Measure in Web Mercator (`EPSG:3857`) or Planar `EPSG:4326`:**
  - Web Mercator (`EPSG:3857`) preserves local angles for web map tiles ONLY — distances inflate by `sec(lat)` and areas by `sec²(lat)` (e.g., +93% distance error on trans-continental routes; 7.6x area error at 69°N!). Reserve `EPSG:3857` strictly for final display/tile output (`ST_AsMVTGeom`).
  - Planar `EPSG:4326` treats degrees as flat square units (plate carrée) — wrong everywhere off the equator.
- **`ST_SetSRID` vs. `ST_Transform`:** `ST_SetSRID(geom, srid)` ONLY stamps metadata without altering numbers (use to fix mis-tagged imports); `ST_Transform(geom, target_srid)` mathematically reprojects coordinates. Repeated `ST_Transform` round-trips accumulate floating-point drift — store one canonical SRID and transform once.
- **Clamped WGS 84 UTM Zone Selection:** For high-speed regional planar processing in meters, map a WGS 84 centroid to UTM (`32601–32660` North, `32701–32760` South):
  ```sql
  -- Clamp zone to [1, 60] so lon = 180.0 does not overflow into non-existent zone 61
  (CASE WHEN ST_Y(pt4326) >= 0 THEN 32600 ELSE 32700 END)
  + LEAST(GREATEST(floor((ST_X(pt4326) + 180.0) / 6.0)::int + 1, 1), 60)
  ```
- **PROJ 6+ Resolution & Vertical Datum Trap:** PostGIS 3+ with PROJ 6+ resolves `spatial_ref_sys` in order: (1) `auth_name + auth_srid` via SQLite `proj.db`, (2) `srtext`, (3) `proj4text` fallback. **Compound CRS / Vertical Datum hazard:** if both source and target CRS carry a vertical datum, `ST_Transform` WILL transform `Z` coordinates (potentially converting feet <-> meters!).
- **`ST_Transform` Immutability & `pg_restore` Gotcha:** `ST_Transform` is declared `IMMUTABLE` despite reading `spatial_ref_sys`. Functional indexes `USING gist (ST_Transform(geom, srid))` and `GENERATED ALWAYS AS (ST_Transform(...)) STORED` columns require matching query expressions, break during `pg_restore` if `search_path = ''` fails to resolve `spatial_ref_sys`, and silently go stale if `spatial_ref_sys` rows change until `REINDEX INDEX CONCURRENTLY` / recompute.
- **Cast-Safe vs. Transform-Required `geography` Workarounds:**
  - *Cast-safe (`geog::geometry` -> op -> `::geography`):* `ST_Collect`, `ST_Dump`, `ST_DumpPoints`, `ST_DumpRings`, `ST_MakePoint`, `ST_MakeEnvelope(..., 4326)`.
  - *Transform-required:* `ST_Simplify*`, `ST_Union` (large areas), `ST_Buffer` — cast to `geometry`, transform to a local planar CRS (UTM/LAEA), process, then transform back to `4326::geography` (avoid relying on private `_ST_BestSRID` in long-lived code).

## 3. Validity, Precision, Overloads & Spatial Relationships (DE-9IM)
- **Geometry Validity Before Any GEOS Operation:** Self-intersecting rings ("bowties"), overlapping multipolygon members, or holes escaping exterior rings trigger GEOS `TopologyException` or paradoxical predicate results (`ST_Intersects` and `ST_Disjoint` both false!). Check with `ST_IsValid` / `ST_IsValidReason` / `ST_IsValidDetail` and repair on ingest with **`ST_MakeValid(geom, 'method=structure')`** (PostGIS 3.2+ / GEOS 3.10+).
- **Lossless Binary & Explicit Overload Typing:**
  - WKT (`ST_AsText`) truncates to ~15 significant digits; use EWKB (`ST_AsEWKB` / `ST_GeomFromEWKB`) for lossless binary transfer.
  - **NEVER** pass untyped text literals (`ST_Perimeter('POLYGON(...)')`) to PostGIS functions — throws `"is not unique"` or silently breaks on upgrades when new `geography` overloads appear. Always cast explicitly (`::geometry` / `::geography`).
  - **Empty Geometry != `NULL`:** Non-intersecting `ST_Intersection` returns typed empty geometries (`GEOMETRYCOLLECTION EMPTY`, `POINT EMPTY`), NOT SQL `NULL` — test with `NOT ST_IsEmpty(g)`.
- **Geofencing Boundary Semantics (`ST_Covers` vs. `ST_Contains`):**
  - Under OGC DE-9IM, a geometry **never contains its own boundary**: `ST_Contains(zone, pt)` and `ST_Within(pt, zone)` return **`FALSE`** when `pt` sits exactly on the polygon border!
  - Use **`ST_Covers(zone, pt)`** / **`ST_CoveredBy(pt, zone)`** for inclusive geofencing (boundary points return `TRUE`, faster evaluation); use `ST_ContainsProperly` only when strictly excluding boundary touches.
- **Indexable Predicates & DE-9IM (`ST_Relate`):**
  - **NEVER use `ST_Disjoint(a, b)` on indexed tables** — it CANNOT use a spatial index! Rewrite as an indexed anti-join: `FROM a LEFT JOIN b ON ST_Intersects(a.geom, b.geom) WHERE b.id IS NULL` (or `NOT EXISTS`).
  - **`ST_Relate(a, b, pattern)` NEVER uses a spatial index automatically** — always prepend an explicit bbox pre-filter: `WHERE a.geom && b.geom AND ST_Relate(a.geom, b.geom, pattern)`.
- **Four Faces of Spatial Equality (PostGIS 2.4+):**
  - `=`: exact **binary equality** (B-tree, drives `GROUP BY`/`DISTINCT`/`UNION`).
  - `~=`: 2D **bounding-box equality** (GiST/SP-GiST).
  - `ST_Equals`: **topological spatial equality** (ignores vertex ordering, direction, and single-vs-multi wrapping).
  - `ST_OrderingEquals`: strict vertex-by-vertex representation & direction equality.

## 4. Proximity, kNN (`<->`), Trajectories, Snapping & Clustering
- **Radius Queries (`ST_DWithin` vs. `ST_Distance`):**
  - **NEVER** write `WHERE ST_Distance(a, b) < r` — disables spatial index (full seq scan!).
  - ALWAYS write **`WHERE ST_DWithin(a, b, r)`** (triggers `&&` / expanded-bbox index scan via PG 12+ Planner Support Functions while staying parallel-safe; also works as jitter-tolerant `ST_Intersects` and tolerates mild invalidity).
  - **Annulus (ring) query (`r_min < d <= r_max`):** `WHERE ST_DWithin(g, ref, r_max) AND NOT ST_DWithin(g, ref, r_min)` (index-accelerated on `r_max`).
- **kNN Distance Operator (`<->`) Rules:**
  - `<->` uses GiST / SP-GiST **ONLY in `ORDER BY`** paired with **`LIMIT k`** AND **one side constant** (or correlated outer row via **`CROSS/LEFT JOIN LATERAL (SELECT ... ORDER BY inner.g <-> outer.g LIMIT k)`**). Putting `<->` in `WHERE` NEVER uses an index!
  - **NEVER mix `geometry` and `geography` across `<->` or `ST_DWithin`** — implicit autocasting disables the spatial index on the cast column!
  - **`geography` `<->` Spherical Precision Nuance:** On `geography`, `<->` computes **spherical** distance (`use_spheroid = false`), NOT WGS 84 ellipsoidal distance (~0.3–0.5% delta). When exact ellipsoidal ranking is required, oversample candidates (`LIMIT k * 2`) via `<->` and re-rank by `ST_Distance(a, b, true)`.
- **Spatio-Temporal Trajectory Proximity (`|=|`):** Store time-ordered GPS tracks as `LINESTRINGM` (`M` = strictly increasing epoch seconds, verified by `ST_IsValidTrajectory`), index with `gist_geometry_ops_nd`, and query Closest Point of Approach in space-time via `|=|` / `ST_ClosestPointOfApproach`.
- **Map-Matching Snapping & Line Splitting:**
  - **`ST_ClosestPoint(target_geom, source_pt)`** returns the closest point **on the FIRST argument** (`target_geom`)! Always pass `(road.geom, gps_pt.geom)` — swapping returns the input point unchanged!
  - For splitting linestrings at point junctions without floating-point ULP misses from `ST_Snap`/`ST_Split`, compute fraction `f := ST_LineLocatePoint(line, pt)`, split via `ST_LineSubstring(line, 0, f)` + `ST_LineSubstring(line, f, 1)`, and lock the shared vertex with `ST_SetPoint`.
- **In-DB Spatial Clustering Window Functions:**
  - `ST_ClusterKMeans(geom, k [, max_radius]) OVER (...)`: fixed cluster count for balanced territory dispatch (supports 3D + weights in 3.1+, `max_radius` in 3.2+).
  - `ST_ClusterDBSCAN(geom, eps, minpoints) OVER (...)`: density-based clustering / outlier detection (`NULL` = noise). **`eps` is in SRS units** — NEVER pass meters to `EPSG:4326` degrees!

## 5. Processing, Subdivision, Simplification, Vector Tiles & Security
- **Polygon Subdivision (`ST_Subdivide` + `ST_Segmentize`):** Huge complex geofences (1k–50k+ vertices) bloat bounding boxes (high false-positive index hits) and trigger repeated TOAST decompression (~2 KB threshold) + point-in-polygon CPU burn. Pre-shard static polygons via **`ST_Subdivide(geom, 256)`** (min `max_vertices = 5`) into indexed child rows for 10x–100x faster lookups; run **`ST_Segmentize(geog, max_seg_m)`** first on long geodesic edges so chords track great circles.
- **Short-Circuit Grid Clipping & Fixed-Precision Overlays:**
  - Guard polygon-grid clips with `CASE WHEN ST_Covers(poly, cell) THEN cell ELSE ST_Intersection(poly, cell) END`.
  - Pass explicit `gridSize` to `ST_Union`, `ST_Difference`, `ST_Subdivide`, and **`ST_ReducePrecision(geom, gridSize)`** (PostGIS 3.1+ / GEOS 3.9+) to eliminate floating-point slivers and `TopologyException`s while guaranteeing valid output (prefer over `ST_SnapToGrid`, which can invalidate polygons).
  - For deterministic planar gridding without precomputing full-dataset bounds, use `ST_SquareGrid(size, geom)` / `ST_HexagonGrid(size, geom)` (planar SRS; distinct from Uber H3 global icosahedral grid).
- **Simplification Without Gaps or Collapse:**
  - Prefer **`ST_SimplifyPreserveTopology`** or `ST_SimplifyVW` over `ST_Simplify` (can collapse polygons to `NULL`), and ALWAYS project `EPSG:4326` to a measure-preserving planar CRS before simplifying.
  - For adjacent shared-border polygons (delivery zones, districts), independent `ST_Simplify` creates gaps and overlaps -> use PostGIS 3.4+ **`ST_CoverageSimplify`** (plus PostGIS 3.6 `ST_CoverageClean` for dirty coverages) or `postgis_topology` (`ST_Simplify(topogeom, tol)` + `ValidateTopology`) when full topological edit integrity is needed. Note PostGIS 3.4–3.5 also add native `ST_ClosestPoint(geography, geography)` & `ST_DFullyWithin(geography, geography)`.
- **GPS Track Assembly & Collection Explosion:**
  - Assemble tracks via `ST_MakeLine(geom ORDER BY event_time)` with `HAVING COUNT(*) > 1` -> length via `ST_Length(geom::geography)`.
  - Explode multi-geometries/collections with **`LATERAL ST_Dump(geom)`** / **`LATERAL ST_DumpPoints(geom)`** — never O(N²) `ST_GeometryN` loops or repeated `(ST_DumpPoints(geom)).col` in `SELECT`. Use `ST_NPoints` (all subtypes), not `ST_NumPoints` (returns `NULL` on MultiLineString/Polygon/Collection).
- **Spatial Indexing, Hilbert Locality & Parallelism:**
  - **GiST Live-GPS Decay:** Continuous `UPDATE`s on live vehicle coordinates expand GiST internal bounding boxes monotonically (only shrink on split/rebuild). Mitigate with partial index **`WHERE geom IS NOT NULL`**, **`fillfactor = 70..80`**, and scheduled **`REINDEX INDEX CONCURRENTLY`** (PG 14+ uses Hilbert `sortsupport` fast compact builds).
  - **SP-GiST (`USING spgist`):** Outperforms GiST on heavily overlapping bounding boxes (routes, delivery zones, MobilityDB trajectories); isolates `NULL`s cleanly.
  - **B-tree on Points Only:** Supports `UNIQUE` / `ON CONFLICT` upserts and Hilbert sorting on `POINT` columns only (fails on large polygons > ~2,704 B tuple limit; never accelerates `&&`). Use `btree_gist` only for combined spatial+scalar indexes (`EXCLUDE USING gist`).
  - **Zero-Lock Hilbert Locality (Ban `CLUSTER` on Live Tables):** PostGIS 3.0+ `ORDER BY geom` sorts along a **Hilbert space-filling curve**. Never run `CLUSTER` on live tables (`ACCESS EXCLUSIVE` lock + order decays on DML). For read-mostly spatial reference layers, build `CREATE MATERIALIZED VIEW ... AS SELECT ... ORDER BY geom` + `UNIQUE INDEX` + `GiST` index and refresh with **`REFRESH MATERIALIZED VIEW CONCURRENTLY`** (parallelized in PG 14+).
  - **Hot/Cold Row Split & `PARALLEL SAFE` Wrappers:** Separate frequently updated status columns from fat TOASTed geometries (> ~2 KB) to prevent MVCC rewrite amplification. Mark pure custom SQL/PL/pgSQL spatial helper functions **`IMMUTABLE STRICT PARALLEL SAFE`** (default is `PARALLEL UNSAFE`, which disables parallel query workers across the entire query!).
- **Vector Tiles (MVT), Network Routing & PostGIS Security:**
  - **MVT Pipeline:** `ST_TileEnvelope(z, x, y)` -> `ST_Intersects(geom, ST_Transform(env, table_srid))` -> `ST_AsMVTGeom(ST_Transform(geom, 3857), env)` -> `ST_AsMVT(mvtgeom.*)` behind an authenticating reverse proxy + HTTP cache (`Nginx`/`Varnish`), validating `0 <= z <= maxZoom` and `0 <= x, y < 2^z`. Never expose unauthenticated `pg_tileserv`/`pg_featureserv` or arbitrary `geometry_columns` table/column selectors to clients!
  - **Road-Network Routing & Rasters:** Use `pgRouting` (`pgr_Dijkstra` with `directed => true` + `reverse_cost` + meter edge costs via `ST_Length(geom::geography)`) when road travel distance matters over crow-flies (avoid `pgr_TSPEuclidean` on raw lon/lat degrees). For rasters, tile to ~50×50–256×256 px, index `USING gist (ST_ConvexHull(rast))`, ALWAYS `ST_Clip(rast, ST_Envelope(geom))` before `ST_Intersection`/`ST_Union` (~10x faster), and prefer `ST_Reclass` over `ST_MapAlgebra`.
  - **Hard Security Guards:** Keep `postgis.gdal_enabled_drivers` restricted to an explicit minimal allowlist (NEVER `'ENABLE_ALL'` -> GDAL VSI/network drivers create DB-side SSRF & local-file-read!), keep `postgis.enable_outdb_rasters = false` unless strictly justified, ban untrusted PLs & external HTTP geocoding inside DB functions/triggers (holds DB connections/txns across network I/O -> move to async app workers/outbox), and pin matching `PROJ`/`GDAL`/`GEOS`/`PostGIS` library versions in containers.

## 6. Failure Traces
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Measure distance/area or buffers in **`EPSG:3857` (Web Mercator)** | `sec(lat)` / `sec²(lat)` distortion inflates high-latitude areas by 7.6x and long distances by ~93% -> broken geofences & SLAs. | Use `geography(Point/Polygon, 4326)` or local UTM/LAEA planar CRS; restrict `EPSG:3857` to final tile display (`ST_AsMVTGeom`). |
| Filter nearby rows with **`WHERE ST_Distance(a, b) < 5000`** or **`WHERE a <-> b < 5000`** | Neither predicate uses GiST/SP-GiST -> full sequential scan across millions of rows -> multi-second latency spikes. | Use `WHERE ST_DWithin(a, b, 5000)` for radius filters; use `ORDER BY a <-> b LIMIT k` (with constant or `LATERAL`) for top-k kNN. |
| Geofence check with **`ST_Contains(zone, pt)`** or negative check with **`ST_Disjoint(a, b)`** | `ST_Contains` returns `FALSE` on boundary points (missed border events); `ST_Disjoint` cannot use any spatial index ($O(N \times M)$ scan). | Use `ST_Covers(zone, pt)` / `ST_CoveredBy(pt, zone)` for geofences, and `LEFT JOIN ... ON ST_Intersects(...) WHERE right.id IS NULL` for disjoint checks. |
| Query 20k-vertex zone polygons directly or swap **`ST_ClosestPoint(pt, road)`** | Unsharded polygons ruin bbox pruning & burn TOAST/CPU; swapped `ST_ClosestPoint(pt, road)` returns `pt` unchanged instead of snapping to `road`. | Pre-shard static polygons via `ST_Subdivide(geom, 256)` (+ `ST_Segmentize`); always pass target geometry first: `ST_ClosestPoint(road, pt)`. |
| Set **`postgis.gdal_enabled_drivers = 'ENABLE_ALL'`** or run HTTP geocoding inside a DB function | GDAL network/VSI drivers expose DB-side SSRF/LFI; in-DB HTTP holds Postgres backends/pools across unbounded remote latency -> pool exhaustion. | Restrict GDAL drivers to a minimal explicit allowlist (`'PNG GTiff'`), keep `enable_outdb_rasters = false`, and run external geocoding in async app workers. |
| Simplify bordering zones independently with **`ST_Simplify`** on `EPSG:4326` | Simplifying degrees distorts axes and breaks shared borders -> sliver gaps & overlaps cause vehicles to match 0 or 2 zones. | Project to local planar CRS and simplify the entire coverage with `ST_CoverageSimplify` (PostGIS 3.4+) or `postgis_topology`. |
| Run **`CLUSTER table USING gist_idx`** on a live table for spatial locality | Takes `ACCESS EXCLUSIVE` lock blocking all reads & writes for full rewrite, and physical order decays on subsequent DML. | Build `MATERIALIZED VIEW ... ORDER BY geom` (Hilbert curve) + unique + GiST indexes and refresh via `REFRESH MATERIALIZED VIEW CONCURRENTLY`. |
