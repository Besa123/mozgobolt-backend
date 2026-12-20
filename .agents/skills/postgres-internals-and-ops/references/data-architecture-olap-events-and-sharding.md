# Data Architecture, OLAP/Columnar Event Stores, Polyglot Selection & Sharding

## 1. Service Data Boundaries, Polyglot Storage & Scaling Ladder

### Shared-Database vs. Logical Ownership & Multitenancy
- **Write-Authority Ownership Rule:** Assign exactly **one** logical service/bounded context write authority per table or schema. Shared-schema foreign keys, joins, and views trade local convenience for cross-team coupling, schema-change blast radius, and cross-service lock contention — acceptable only inside one data domain, never across independently deployed services.
- **Logical Service Instances vs. Physical Hosting:** Multiple stateless instances of **one** logical service share **one** logical primary database (+ read replicas for read scale). Choose hosting topology deliberately:
  - *Logically isolated databases on shared hosts* (separate DBs/roles): lower cost/ops overhead, **but** shared CPU, IOPS, WAL, `max_connections`, and major-version upgrade blast radius.
  - *Dedicated managed DB per service*: strongest noisy-neighbor, security, backup, and upgrade isolation at higher baseline cost.
- **Replacing Cross-Service SQL Joins & FKs:**
  - *Reads:* Replace cross-service joins with **bulk lookup APIs** (batched IDs to avoid `N+1`), **local read-through/event-fed caches**, or an asynchronous **Reporting Database** projection fed by domain events/CDC.
  - *Integrity:* Without cross-service DB FKs, store **immutable point-in-time copied attributes** (e.g., `unit_price_at_order`, `customer_name_snapshot`), handle asynchronous deletion via tombstones/soft-state events, and reconcile orphaned business references asynchronously.
- **Local ACID & Sagas Over 2PC:** Keep transactions ACID within one service's local database. Across services, replace distributed 2PC (`PREPARE TRANSACTION`) with **sagas** (forward steps + compensating actions) designed to keep each local sub-transaction short so row locks are never held across remote RPCs.
- **Flyway/Liquibase Non-Transactional DDL Caveat:** Ordered delta scripts default to wrapping each migration in a transaction. In PostgreSQL, `CREATE INDEX CONCURRENTLY`, `DROP INDEX CONCURRENTLY`, `ALTER TYPE ... ADD VALUE` (pre-usage), and `VACUUM` **cannot run inside a transaction block** (`SQLSTATE 25001`) — mark those scripts non-transactional (e.g., Flyway `.conf` `executeInTransaction=false`) and verify `pg_index.indisvalid = true` afterward.

### Polyglot Storage Selection Matrix
Never adopt NoSQL out of hype — non-relational engines **shift schema evolution, validation, and join logic into application code**.

| Engine Class | Best Fit | Trade-Offs & Hard Operational Rules |
|---|---|---|
| **Relational (PostgreSQL)** | OLTP ACID, complex joins/constraints, ledgers, mixed workloads | Cost-based planner exhibits **multi-modal tail-latency swings** when plans flip (unlike predictable `O(1)` KV lookups). Normalization cuts update anomalies & storage at join-CPU cost; denormalization trades storage/write-amp/drift risk for fewer joins. |
| **Key-Value (Valkey / DynamoDB)** | High-QPS `O(1)` lookup by exact opaque key, sessions, caches | Predictable latency; zero ad-hoc secondary queries or relational joins; app owns versioning & expiry. |
| **Document (MongoDB)** | Aggregate-shaped, self-contained, infrequently cross-joined docs | App owns schema versioning & migration-on-read; cross-document joins/invariants degrade fast. |
| **Wide-Column / Column-Family (Cassandra)** | Multi-region high-write append streams with fixed query keys | Query-first table duplication; **explicitly configure `NetworkTopologyStrategy` with `RF = 3`** (never default `SimpleStrategy`/`RF=1` in prod); monitor compaction & tombstone resurrection. |
| **Graph (Neo4j / recursive SQL)** | Deep variable-hop traversals (`> 4–6` hops) on dense relationships | Weak fit for wide bulk aggregations; prefer PostgreSQL `WITH RECURSIVE` + `CYCLE` or Closure Table for shallow/moderate trees. |
| **Distributed SQL (CockroachDB / Spanner)** | Global geo-distributed OLTP needing SQL + linearizable consensus | Higher cross-AZ/region commit RTT (Raft/Paxos); avoid needless cross-region transactions. |
| **Cloud-Native (Aurora / AlloyDB)** | Managed HA PostgreSQL with disaggregated log-structured storage | Fast failover & replica scale; check extension whitelist & vendor lock-in. |
| **Time-Series (TimescaleDB / PG)** | Metric/sensor time-series needing SQL + hypertable chunk retention | **TimescaleDB builds directly on PostgreSQL** (SQL, indexes, joins, compression, chunk-drop TTL). |

### Scaling Ladder (Vertical -> Read Replicas -> Partitioning -> Sharding)
1. **Vertical scale + query/HOT/pooling hygiene** until single-node **write/WAL/lock contention** (or RAM/IOPS ceiling) binds.
2. **Read replicas** offload independent lag-tolerant read traffic (`~2–5 GB` hot working sets fit trivially in RAM — never shard prematurely!).
3. **Declarative partitioning** bounds single-table vacuum/index/TTL cost inside one PostgreSQL cluster.
4. **Sharding (DB-level proxy/Citus or app-level routing):** Last resort. Always shard on an **immutable, high-cardinality hashed key** (e.g., `tenant_id` or `stream_id` / `aggregate_id` when transactions stay aggregate-local). **Avoid skewed keys** (celebrity/default tenant hot shards), **mutable keys** (cross-shard moves), and **low-cardinality keys** — live re-sharding across petabytes is high-risk and operationally painful.

---

## 2. Event Store Schema & OLTP vs. OLAP Star/Snowflake Modeling

### Relational Event Store Schema
- Append-only event stream table keyed by **`PRIMARY KEY (stream_id, version)`** with uniform **1-based monotonic `version >= 1`** (`CHECK (version >= 1)`):
  - Rejects concurrent conflicting appends atomically at the DB (`23505 unique_violation` = optimistic concurrency conflict!).
  - Keeps `stream_id` (`aggregate_id`) as the natural **sharding key** and clustering prefix so replaying one aggregate reads a contiguous B-tree range.
  - Persist immutable event payloads + `event_type`, `schema_version`, `occurred_at TIMESTAMPTZ`, and optional `global_seq` (note: do **not** use write-time `BIGSERIAL` for out-of-order-safe CDC checkpoints — use `pgoutput` or `xid8` snapshots).

### Strict OLTP vs. OLAP Separation (Star / Snowflake Schemas)
- **Never run analytical DWH ETL by directly scraping internal private OLTP tables:** Tightly couples warehouse pipelines to internal schema refactors and risks lock/I/O contention on primary OLTP. Publish stable **CDC streams / domain events / versioned export views** into an isolated analytical store.
- **Star & Snowflake Modeling:** Separate numeric additive **Fact** tables (e.g., orders, trips, periodic measurements) from descriptive **Dimension** tables (time, entity, geography, product) in a Star schema (denormalized dims for fast OLAP joins) or Snowflake schema (normalized dims when hierarchy reuse/storage dominates).
- **Snapshot Granularity Trade-Off:** For periodic fact snapshots (e.g., `30-minute` measurement snapshot buckets rather than raw second-by-second rows in the warehouse), size bucket width explicitly to balance analytical resolution, storage volume, and ETL/query compute — never confuse periodic OLAP snapshots with irreversible SLO source-event loss below.

---

## 3. High-Cardinality Observability & Columnar Event Stores

### Raw Immutable Events vs. Irreversible Pre-Aggregated Buckets (SLOs / Analytics)
- **Retain raw request-level/event-level records** for SLO/SLI evaluation and forensic slicing, rather than storing only pre-aggregated time-series buckets.
- **Pre-aggregation is irreversible:** Changing an SLI qualification rule (e.g., adjusting latency threshold or excluding a synthetic health check) **cannot** be backfilled from pre-rolled minute counters. Worse, bucket-level threshold evaluation destroys accuracy — e.g., **a single 94%-good minute charged as 100% bad burns ~25% of a 99.99% (four-nines) monthly error budget** (~4.3 min/month)! Always recompute/backfill SLI decisions from raw events, never from pre-aggregated metrics.

### Why Unified High-Cardinality Stores Are Columnar (Not Relational or TSDB)
- **TSDB explosion:** Pre-computing series per unique tag combination multiplies cardinality exponentially when high-cardinality fields (`user_id`, `request_id`, `trace_id`) enter labels.
- **Pre-indexed NoSQL trap:** Inverted indexes across every high-cardinality dimension grow as large as (or larger than) the raw data itself and bottleneck ingest write amp.
- **Columnar high-cardinality event store architecture:**
  - Time-partitioned **append-only segments** with **one column file per field** + timestamp index and sparse null representation.
  - **Scan-based read-time filtering** reading only referenced columns (zero per-value inverted index tax).
  - Read-time aggregation and dynamic slicing across arbitrary cardinality.

### Ordered Durable Ingestion Boundary
- **Decoupled pipeline:** Stateless receivers -> **durable replayable log** (hours-to-days retention, e.g., Kafka) -> deterministic stateful indexers persisting **checkpoint offsets + periodic snapshot seeding**.
- **Independent ingest & query paths:** Keep query executors decoupled from index writers so backfills or heavy queries cannot stall ingest; expose open/in-flight segments to queries via **on-demand partial flush**.
- **Consistent trace-ID partitioning:** Hash/partition ingested spans by `trace_id` so all spans of one trace colocate on the same shard for fast local cross-span joins without distributed shuffles.

### Columnar Schema Design (MergeTree / ClickHouse Family)
1. **Ordering key (`ORDER BY`):** Match the **dominant query filter prefix** (time + tenant/service + trace/entity). Ordering determines physical granule layout and compression ratio.
2. **Coarse low-cardinality partitions:** Partition by coarse time unit (e.g., day/month) — **never** high-cardinality keys (tenant/user IDs explode active parts and metadata!).
3. **Sparse granule pruning:** Primary index holds one entry per granule (e.g., 8,192 rows) — tiny enough to stay permanently in RAM.
4. **Selective skip indexes:** Add data-skipping indexes (minmax, bloom/set, token) **only** when a predicate skips the vast majority of granules (otherwise skip-index reads waste I/O).
5. **Materialized columns, projections & incremental materialized views:** Promote hot computed expressions to materialized columns; use alternate projections or incremental matviews for secondary dominant ordering patterns (write-time cost vs. read speedup).
6. **Hot typed columns + long-tail `Map`:** Promote frequently filtered keys to typed native columns (fast columnar compression & vectorized scans); keep arbitrary long-tail attributes inside a `Map` (or JSON/variant) column.
7. **Full-part TTL aging (`ttl_only_drop_parts`):** Cluster data by time so expired retention windows drop whole immutable parts in metadata (`O(1)`) instead of rewriting parts row-by-row.

---

## 4. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Computing 99.99% SLOs from pre-aggregated minute buckets | One 94%-good minute counts as 100% bad -> burns ~25% of monthly budget; rule tweaks cannot backfill past data. | Retain raw request-level events for SLI/SLO evaluation and backfills; treat rollups as disposable accelerators only. |
| Pushing `user_id`/`trace_id` labels into a TSDB or pre-indexing every field in NoSQL | TSDB series count explodes (OOM); NoSQL inverted index rivals/exceeds raw data size and stalls ingest. | Use a columnar append-only event store (one file/col, sparse granule pruning, hot typed cols + `Map`, `ttl_only_drop_parts`). |
| Cross-service SQL joins, DB FKs, or scraping private OLTP tables for DWH ETL | Service schema changes break sibling teams and warehouse jobs; shared locks couple availability; OLAP scans starve OLTP I/O. | Enforce single-service write authority; use bulk APIs/copied attrs/Reporting DB projections; feed Star/Snowflake OLAP via CDC/events. |
| Adopting NoSQL/sharding prematurely or sharding on mutable/skewed keys | App inherits fragile schema versioning & missing joins; hot tenant/key saturates one shard; live re-sharding risks downtime/data loss. | Exhaust vertical scale -> read replicas -> partitioning first; shard only on immutable high-cardinality hashed keys (`stream_id`/`tenant_id`). |
| Putting `CREATE INDEX CONCURRENTLY` inside a default Flyway transactional script | Fails with `SQLSTATE 25001` (or half-built invalid index if aborted outside TX) -> blocked deploy or degraded writes. | Mark concurrent-index/vacuum migrations non-transactional (`executeInTransaction=false`) and assert `indisvalid = true`. |
