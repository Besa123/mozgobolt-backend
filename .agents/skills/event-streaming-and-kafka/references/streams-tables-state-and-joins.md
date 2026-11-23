# Streams, Tables, Persistent State & Streaming Joins

## 1. General Theory of Stream & Table Relativity
- **Orthogonal Dimensions:**
  - *Cardinality:* Bounded (finite) vs. Unbounded (theoretically infinite).
  - *Constitution:* **Table** = data at rest (holistic point-in-time snapshot; integral of a stream). **Stream** = data in motion (discretized evolution / changelog over time; derivative of a table).
- **Four Operation Classes (Unified Batch & Streaming Model):**
  1. **`stream -> stream` (Nongrouping / element-wise):** Filter, parse, explode, mutate, and **partition-by-key** (shuffle redirects records to a key's worker without bringing them to rest).
  2. **`stream -> table` (Grouping):** Aggregations, joins, changelog application, append-only sink writes (keyless tables implicitly group by unique row offset). Window assignment adds the window to the composite grouping key.
  3. **`table -> stream` (Ungrouping / triggering):** Triggers extract rows from state tables back into motion as streams (batch is simply the special case of a single "input-complete" trigger).
  4. **`table -> table` (Nonexistent):** You cannot mutate a table at rest without first putting changes into motion as a stream and grouping them back into a table.

### Time-Varying Relations (TVRs) & Partial-Fidelity Duality
- A **Time-Varying Relation (TVR)** is a sequence of classic point-in-time relations over contiguous disjoint time intervals (adding time as the z-axis). Applying any classic relational operator to a TVR applies it independently to each snapshot -> **preserves relational algebra closure** without inventing a separate core algebra.
- **Duality Caveat (Partial Fidelity):** Full-fidelity temporal tables (e.g., SQL:2011 `AS OF SYSTEM TIME`) and full-history changelog streams (`INSERT`/redo + `DELETE`/undo) encode identical information. **In real production systems, both are almost always lossy/partial-fidelity** (tables store only latest state; streams retain only a bounded window). Never conflate snapshot tables with changelog streams as "the same thing."
- **Serving Directly from Pipeline State Tables:** Eliminates redundant sink compute, duplicate storage, and sink consistency bugs when grouped state is the final query product — **ONLY IF the streaming pipeline is the sole mutator** of that table. Any external write breaks consistency guarantees.

## 2. Persistent State: Implicit vs. Generalized Keyed State
Unbounded pipelines run indefinitely across inevitable crashes, deploys, and mistakes and cannot replay infinite history. Persistent state provides (1) **correctness** over ephemeral inputs and (2) **efficiency** via compact checkpoints and garbage collection.

### Implicit State Spectrum
- **Raw Grouping (`GroupByKey`):** Buffers all raw elements per `(key, window)`. Costs `O(N)` storage, re-computes from scratch on repeated trigger firings, and pays `O(N)` on session merges. Avoid for large windows or repeated triggers.
- **Incremental Combining (`CombineFn<InputT, AccumT, OutputT>`):** Compresses `N` inputs into a compact accumulator (e.g., `(sum, count)` for mean, bucket counts for histogram).
  - **Required Algebraic Invariants:** Must be both **commutative** (`COMBINE(a,b) == COMBINE(b,a)`) and **associative** (`COMBINE(COMBINE(a,b),c) == COMBINE(a,COMBINE(b,c))`).
  - **Three Wins:** (1) `O(1)` incremental updates as unordered records arrive; (2) **combiner lifting / local pre-aggregation** before network shuffle, solving **hot-key bottlenecks** (high-volume, low-cardinality keys); (3) `O(1)` merges for merging windows (sessions).

### Generalized Explicit Keyed State & Timers
When workflows do not fit associative/commutative combining (e.g., conversion attribution, trip state machines, multi-event fraud correlation), use explicit per-key state + timers across three flexibility axes:
1. **Typed Data Structures per Key:** Split independent concerns across `ValueState`, `MapState`, `SetState`, `BagState` instead of serializing one monolithic blob per key.
2. **Asymmetric Read/Write Granularity:**
   - **Hot ingest path (`@ProcessElement`):** Perform fine-grained **blind writes** (`mapState.put(k, v)` with zero prior read) and read only tiny scalar state (`ValueState<Instant>`) on rare trigger events.
   - **Timer / emission path (`@OnTimer`):** Dispatch **batched asynchronous coarse-grained reads** (`readLater()` futures) in parallel rather than sequential element-by-element lookups.
3. **Flexible Scheduling (Timers):** Bind event-time or processing-time callbacks to a *specific record's timestamp* (e.g., fire when watermark reaches a specific goal/order timestamp) rather than waiting for a coarse fixed window.
   - If the runtime only supports static timer declarations per key, track the minimum pending timestamp in `ValueState<Instant>`, schedule one timer for `minTs`, and reschedule for the next earliest pending timestamp on each firing.

### Critical State Invariants
- **Hierarchical Key Atomicity:** For merging windows (sessions) or shrinking windows (temporal validity), a single incoming record can atomically delete multiple old windows and insert new ones. Therefore, the **unit of atomicity and parallelization MUST be `key`**, never `(key, window)`.
- **Direct Persistent Handle Mutation:** Never remove or update entries only on an in-memory map/collection materialized from `MapState`/`SetState` — always mutate the persistent state handle (`state.remove(...)`, `state.write(...)`, `state.clear()`), or the next timer firing reloads stale entries and double-emits!
- **Explicit TTL/GC on Global Keyed State:** Global-window keyed state never expires automatically via `allowedLateness`; schedule explicit cleanup timers or TTL compaction (e.g., 90-day retention) so state cannot grow without bound.
- **Logical vs. Transport Deduplication:** Transport-level effectively-once prevents *redelivery* duplicates of the same message, NOT business-level duplicates (e.g., two distinct physical clicks or duplicate sensor pings with different message IDs). Implement logical deduplication explicitly in keyed state (`putIfAbsent` within a bounded domain window), weighing processing-time first-wins (no read needed) vs. event-time first-wins (requires read-before-write).

## 3. Streaming SQL Semantics & Retractions
- **Stream vs. Table Selection Defaults:** All-table inputs -> `TABLE` snapshot; any stream input -> `STREAM` changelog. Intermediate queries (`WITH` / CTEs) remain full-fidelity TVRs until materialized at a sink.
- **Incremental Materialized Views:** Differ from batch SQL solely by replacing `SCAN` (bounded snapshot trigger) with **`SCAN-AND-STREAM`** (initial snapshot + continuous `INSERT`/`DELETE` [undo/redo] changelog stream).
- **Retractions Must Be Default Under the Covers:**
  - Expose changelog metadata cleanly: modification time (`MTime`), emit timing (`early`/`on-time`/`late`), emit version index, and retraction flag (`undo`/`redo`).
  - Writing merging sessions or multi-stage aggregations to an external KV store **without retractions** forces racy, non-idempotent read-modify-write overlap scans (destroying end-to-end effectively-once).
  - **Globally Coherent Multi-Row KV Reads:** Even with retractions, writing new rows and tombstoning old rows spans multiple KV mutations — readers needing a globally consistent snapshot across merges must either read at timestamp `<= outputWatermark` (versioned KV) or query the pipeline's state table directly.
- **Data-Driven Triggers:** Redundant with SQL `HAVING` over per-record triggered streams — avoid inventing ad-hoc data-driven trigger syntax when standard `HAVING` preserves closure.

## 4. Streaming Joins: Unwindowed, Windowed & Temporal Validity
### All Joins Are Streaming Joins
- **Myth:** Streaming joins always require windowing. **Reality:** Joins are `stream -> table` grouping operations; unwindowed joins work cleanly with per-record/periodic triggers whenever state is bounded by keyspace cardinality or explicit TTL.
- **Unified Taxonomy (Derived from `FULL OUTER JOIN`):**

| Join Type | Logical Projection of `FULL OUTER` | Retraction Profile in Changelog Stream | Key Subtlety |
|---|---|---|---|
| `FULL OUTER` | All matched + unmatched rows | Retracts unmatched `(L, null)`/`(null, R)` when partner arrives | Conceptual foundation of all joins |
| `LEFT OUTER` | Drop `(null, R)` rows | Retracts `(L, null)` -> emits `(L, R)` on match | Outer timeouts need window + watermark |
| `RIGHT OUTER` | Drop `(L, null)` rows | Retracts `(null, R)` -> emits `(L, R)` on match | Symmetric to `LEFT OUTER` |
| `INNER` | Intersection (`L` and `R` present) | Zero initial-match retractions; **STILL retracts if a joined row is updated/deleted!** | Still requires state GC for unmatched keys |
| `ANTI` | Obverse of `INNER` (unmatched only) | **Heaviest on retractions** (false starts retracted on later match) | Never emit unwindowed `ANTI` to non-retractable external alerts |
| `SEMI` | `INNER` projecting one side (`L`), deduplicated | Retracts only if ALL matching `R` rows disappear | For **N:M** cardinality (`M > 1`), emits each kept `L` row **once** (unlike `INNER`, which multiplies `M` times) |
| `CROSS` | `FULL OUTER` with vacuously true predicate | Multiplicative $O(N \times M)$ explosion | Guard strictly against unbounded streaming inputs |

- **Two Reasons to Window a Join:** (1) Partition time for business rules and state bounding (`Left.Window = Right.Window`); (2) Establish a finite reference boundary so **watermarks can time out outer/anti joins** and emit authoritative unmatched rows.

### Temporal Validity Windows & Temporal Validity Joins
- **Problem:** Slowly changing / effective-dated dimension streams — currency FX rates `(curr, rate, effective_ts)`, pricing tiers, or **vehicle-to-driver shift assignments** `(vehicle_id, driver_id, shift_start_ts)` — do not apply only at a single instant; each record slices time into a half-open validity interval `[effective_ts, next_effective_ts)`.
- **Shrinking / Splitting Mechanics:** Arriving updates (especially out of order!) shrink and split existing intervals (`[12:00, +inf)` -> `[12:00, 12:06)` + `[12:06, +inf)` -> `[12:00, 12:03)` + `[12:03, 12:06)` + `[12:06, +inf)`), mutating multiple rows atomically per single incoming event.
- **Joining Event Streams Against Temporal Validity Tables:**
  - *Option A (Low latency, retractable):* Emit joined results per-record with **`undo`/`redo` retractions** whenever a late effective-time update splits an interval and changes prior joined outputs (project away the window column if downstream only cares when the joined value itself changes).
  - *Option B (Single authoritative emit, non-retractable sinks):* Gate emission on **watermarks passing the validity boundary** (or Flink SQL `FOR SYSTEM_TIME AS OF` event-time temporal table joins on versioned tables) so each order/telemetry event joins once against complete history.
- **Batch / PostgreSQL Implementation Anchor:**
  - Derive half-open validity intervals in a single $O(N \log N)$ pass via `LEAD(effective_ts) OVER (PARTITION BY entity_id ORDER BY effective_ts)` (never an $O(N^2\text{–}N^3)$ 3-way self-join).
  - In PostgreSQL (`mozgokofa` telemetry -> active shift attribution), persist shift assignments with `tstzrange(started_at, ended_at, '[)')` + `EXCLUDE USING gist (vehicle_id WITH =, shift_range WITH &&)` and join offline/late GPS batches by `event_time <@ shift_range` instead of looking up only the "currently active shift"!

## 5. Partitioned Tables, Co-Partitioning & Stateful Service Topologies
### `KTable` (Partitioned) vs. `GlobalKTable` (Broadcast)
| Table Type | Distribution | Join Capability | Cost & Trade-Off |
|---|---|---|---|
| **Partitioned `KTable`** | Sharded across instances by primary key | Primary-key joins ONLY (foreign-key joins require **rekey / co-partitioning**) | Scales horizontally to large datasets; fast local RocksDB lookups per partition |
| **Broadcast `GlobalKTable`** | Full copy replicated onto **every** instance | Arbitrary non-PK / foreign-key **star joins** without repartitioning | `N x` local disk/RAM and startup hydration overhead; suited only to bounded reference datasets |

### Partitioned Single-Thread Critical Sections & `Rekey to Join`
- **Eliminating Distributed DB Locks:** For high-throughput atomic read-check-reserve-emit critical sections (e.g., inventory reservation, quota debit), **rekey (`selectKey`)** input events onto the invariant contested entity key (`productId`) so both events and the local state store are **co-partitioned** onto one thread, wrapped in a broker transaction — linear horizontal scale with zero cross-network lock coordination.
- **Staged Execution & Immutable Partition Key Invariant:** Multi-stage pipelines chain rekeys (`OrderId -> ProductId -> OrderId` before materializing a destructive `Orders` view). **Hard Invariant:** Keys used to partition stateful critical sections or destructive views MUST remain **immutable** across an entity's lifecycle (changing a product requires creating a new order; mutating a partition key splits ordering across threads!).
- **`Join-Filter-Process`, Recovery & Topology Verification:** Standard streaming service shape joins required streams/tables declaratively -> filters/aggregates -> runs pure business logic -> emits output events (use a streaming SQL sidecar when running non-JVM languages). On asymmetric stream-stream joins (`left.join(right, JoinWindows...)`), verify window bounds carefully: `before(D)` allows `right.ts >= left.ts - D` and `after(D)` allows `right.ts <= left.ts + D` (swapping `before`/`after` silently inverts causal order!). To expose partitioned local state stores over HTTP `GET`, route requests to the owning partition instance via Interactive Queries, and minimize failover rebuild time with **`num.standby.replicas >= 1`** + **local disk checkpoints** + **aggressive changelog compaction (`segment.bytes = 100 MB`, low `min.compaction.lag.ms`)**. Enable `StreamsConfig.TOPOLOGY_OPTIMIZATION_CONFIG = "all"` via `builder.build(props)` to reuse source topics as changelogs (verifying identical output semantics); pair `TopologyTestDriver` unit tests (which do NOT simulate record caching) with **Testcontainers** integration tests.
- **Waiting for N Events (Barrier Pattern):**
  - Across distinct topics -> standard N-way windowed join.
  - On one shared topic (e.g., 3 independent validators posting to `order-validations`) -> **NEVER** check raw `count() == N` (one validator retry or `FAIL` breaks raw counts!). Store results in a keyed map by `(entityId, validatorType)` inside a bounded event-time window, deduplicating per validator, emitting `PASS` only when the full required set passes (or failing fast on any `FAIL`), and emitting timeout failures when the window watermark closes.
- **Hotspot / Celebrity-Key Skew, Top-K & Filter Cardinality:**
  - When whale keys (major advertisers, mega-venues, popular accounts) saturate one partition/worker, split aggregation into **Global-Local (two-stage) Aggregation** or **Split Distinct Aggregation** (append bounded random salt `key#0..S-1` for Stage 1 partial combine -> rekey to `key` for Stage 2 final merge).
  - For windowed **Top-N** leaderboards across partitions, maintain a bounded local Top-N heap per partition/task and shuffle only `P * N` candidates into a final Reduce merge (never shuffle the full keyspace).
  - **Star-Schema Pre-Aggregation Cardinality Guard:** Pre-aggregating low-cardinality filter dimensions (`country`, `region`, `channel`) is fast and bounded; **NEVER** pre-aggregate unbounded high-cardinality dimensions (`user_id`, `ip`) into star-schema buckets ($O(\text{entities} \times \text{users})$ state explosion!).

## 6. Failure Traces
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Rekey a stateful critical section on a **mutable business attribute** (e.g., editable `productId` or `vehicleId`) | Events for one entity hash to different partitions -> concurrent threads process them out of order -> lost updates and corrupted reservations. | Partition critical sections strictly on **immutable entity identity keys**; model reassignments as cancel+create or separate immutable records. |
| Implement **"Waiting for N validator events"** on one topic with raw `count() == 3` | One validator crashes and retries -> emits 2 `PASS` + 1 `FAIL` from another validator -> raw count hits 3 and approves an invalid order! | Deduplicate in keyed state by `(entityId, validatorType)` inside a bounded event-time window, verify `all PASS` (or fail-fast on `FAIL`), and emit timeout on watermark close. |
| Join late mobile telemetry against **"current active shift"** table | Driver A works `08:00–12:00`, Driver B takes vehicle at `12:00`; Driver A's phone reconnects at `12:05` and uploads `11:50–11:59` GPS burst -> lookup sees Driver B active and misattributes Driver A's telemetry/earnings to Driver B. | Model shifts as **temporal validity intervals** `[started_at, ended_at)` (`tstzrange` + `EXCLUDE USING gist`) and join by `event_time <@ shift_range` (or event-time temporal join). |
| Mutate only a **local copy** of `MapState`/`SetState` in a timer callback | Callback loads `MapState` into local `HashMap`, deletes key from local map only -> persistent state retains key -> next firing reloads it and double-attributes/double-charges. | Always mutate the persistent state handle (`state.remove`/`write`/`clear`) directly and verify multi-firing behavior with deterministic unit tests. |
| Use **raw `GroupByKey`** for high-volume low-cardinality keys (e.g., per-region or per-tenant totals) | Every raw event shuffles to one worker for the hot key -> OOM, massive network saturation, and recomputation on every trigger firing. | Implement an associative+commutative **`CombineFn`** to unlock local pre-aggregation (**combiner lifting**) and `O(1)` state/merges. |
| Parallelize/lock merging windows at **`(key, window)`** granularity | Two overlapping proto-sessions for the same user merge concurrently on different shards/locks -> split-brain duplicate sessions or lost updates. | Make **`key`** the strict unit of atomicity and partitioning for merging/shrinking windows. |
| Expose pipeline **internal state table** to external app writers | External service updates a row directly -> stream processor's internal accumulators/retractions drift permanently from stored state, corrupting downstream aggregates. | Enforce a **sole-writer invariant** on state tables (external readers are read-only; mutations flow exclusively through the input stream). |
| Emit an unwindowed **`ANTI JOIN`** directly to a webhook/email alert sink | Left record arrives 200ms before matching Right record -> `ANTI JOIN` immediately fires a false alert, then retracts 200ms later (irreversible external spam!). | Window the join and gate alert emission on the **event-time watermark** passing the window/deadline. |
