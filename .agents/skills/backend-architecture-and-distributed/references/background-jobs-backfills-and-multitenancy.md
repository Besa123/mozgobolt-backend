# Background Jobs, Backfills, Multi-Tenancy, Polyglot Storage & Pipelines

## 1. Configurable Async Job Architecture & Worker/Cron Engines
- **Decouple config, trigger, and run (`Job` / `:run` / `Execution`):**
  - `Job` = reusable configuration resource (schedule/parameters/config RBAC).
  - Parameterless `:run` LRO (`202 Accepted`) = triggers execution without re-authorizing config mutation.
  - Immutable child `Execution` resource = embeds a frozen config snapshot at launch time, decoupling config RBAC from execution RBAC and long-term analytical output retention from short LRO TTL.
- **PostgreSQL `FOR UPDATE SKIP LOCKED` worker engine:**
  - Claim batch atomically (`ORDER BY run_at, id FOR UPDATE SKIP LOCKED LIMIT $n`), increment monotonic **`fence_epoch`**, set `lease_until = now() + interval '...'` using **DB `now()`** (never app wall clock!).
  - Heartbeat renewal checks `WHERE id = $1 AND worker_id = $2 AND fence_epoch = $3` (expired/reaped zombie workers get `0` rows and MUST abort local commit!).
  - Completion / failure write enforces `AND fence_epoch = $3`.
  - **Stuck-job reaper:** Periodic sweep reclaims `IN_FLIGHT` rows where `lease_until <= now()` back to `PENDING` (incrementing `attempts`, moving to `DEAD`/DLQ when `attempts >= max_attempts`).
  - **Deterministic per-host jitter & Trickle-then-Batch non-overlap:** Phase-shift cron/reaper triggers (`base_interval + random(0, jitter)`) so fleet restarts never synchronize DB storms, and enforce a **non-overlap invariant** (fenced mutex/skip-if-running) so a slow periodic trickle/batch run never overlaps the next cadence.
- **Distributed cron 2-point journal:** Persist a **2-point durable journal** (intent/start + completion) in quorum storage with **idempotent run names** `(job_id, scheduled_epoch)` and fencing so scheduler failover neither skips nor double-fires a slot.
- **Queue stability (`L / P < I`), work stealing & Reduce:** Queues stay bounded only when `L / P < I` (`arrival_rate < service_rate`, `L = lambda * W`); otherwise backlogs explode. Monitor **oldest-message age** (not just count!), enforce **visibility timeout + idempotent delete/ack strictly *after* processing**, apply **work stealing** across idle worker queues/partitions to absorb skew, use **exponential poison-item backoff** + retry cap + DLQ, and tag messages by producer/tenant so poison offenders route to an **isolated slow/low-priority quarantine channel**. Prefer **optimistic/incremental Reduce** (idempotent partial merges) over **Join barriers** (wait-for-all stalls on a single straggler).
- **Hot-row counter sharding & statutory gapless numbering:**
  - *High-throughput counters (likes, views, quotas):* Read Committed locks serialize into thundering-herd queues on a single row! Write **append-only delta rows** (`INSERT`, never synchronous counter triggers or microsecond-timestamp `UNIQUE` keys) and drain pre-aggregated sums via `SKIP LOCKED` batches into rollup rows (`ON CONFLICT DO UPDATE`).
  - *Statutory gapless numbering (legal invoices):* Sequences leave rollback gaps; app counters race across replicas. Use a dedicated single-row DB counter table (`UPDATE invoice_seq SET last_no = last_no + 1 WHERE tenant_id = $1 RETURNING last_no;`) executed **at the very end of the committing transaction** to minimize lock duration.

## 2. Multi-Tenant Isolation, Fair Scheduling & Blast-Radius Cells
- **5-tier PostgreSQL multi-tenancy spectrum:**
  1. Separate K8s / CloudNativePG clusters (strongest blast-radius, compliance/BYOK, noisy-neighbor isolation; highest cost/ops).
  2. Multiple PG clusters/ports on shared infra (moderate ops, independent tuning/upgrades).
  3. Separate databases per tenant — **atomically `REVOKE CONNECT ON DATABASE ... FROM PUBLIC`**!
  4. Multiple schemas inside one DB (hits **catalog bloat** past tens of thousands of objects!).
  5. Shared schema + **`ENABLE ROW LEVEL SECURITY` + `FORCE ROW LEVEL SECURITY`** (highest density, cheapest migrations; strict tenant-GUC discipline via `set_config('app.tenant_id', $1, true)` inside transactions for PgBouncer transaction-pooling safety!).
- **Skewed-tenant query-plan collapse:** On shared multi-tenant tables where one whale tenant owns 40% of rows and small tenants own 0.01%, generic cached prepared plans cause catastrophic seq-scan/nested-loop flips. Use `plan_cache_mode = force_custom_plan` (where measured) + multivariate **`CREATE STATISTICS (dependencies, mcv)`**.
- **Noisy-neighbor & blast-radius containment:**
  - *Physical bulkheads:* `1/P` blast radius per pool/queue/thread group.
  - *Virtual shuffle sharding:* Assign each tenant `r` of `n` workers (`C(n, r) = n! / (r! * (n-r)!)`, e.g., `n=6, r=2 => 15` distinct combinations vs. `3` disjoint shards) to drastically lower tenant co-tenancy collision probability.
  - *Cellular architecture:* Independent full-stack cells capped at a fixed, load-tested tenant/QPS ceiling behind a thin cell router.
  - *Fair scheduling:* Separate per-tenant concurrency caps / weighted fair queues so one heavy batch tenant cannot starve interactive tenants.

## 3. Throttled Keyset Backfills, Live Migrations & Bulk Object Moves
- **Chunked keyset-checkpoint backfills (never unbounded `UPDATE`/`DELETE`):**
  - Walk tables in small transactions (e.g., `500–2,000` rows) using **keyset pagination** (`WHERE id > $last_id ORDER BY id LIMIT $batch`), persisting `$last_id` durably in a checkpoint row so crashes resume cleanly without full re-scans.
  - Throttle batches using **replica lag / WAL generation / autovacuum headroom / p99 latency** feedback (sleep/backoff when lag crosses threshold), with `SET LOCAL lock_timeout` and `statement_timeout`.
  - Keep backfill jobs **idempotent** (`WHERE new_col IS NULL` or `ON CONFLICT DO NOTHING`) and separate read-write vs. cleanup DB credentials.
- **Zero-downtime live store migration (no app dual writes!):**
  - Dual-writing `X` and `Y` from app code causes partial-crash divergence AND **reordered-concurrency corruption** (`X` sees `v1 -> v2`, `Y` sees `v2 -> v1`).
  - Funnel all mutations through **one ordered log / Transactional Outbox / CDC stream** (`pgoutput`) so `X` and `Y` apply writes in identical sequence; verify with **non-mutating shadow reads / parallel runs** (stub side effects; compare outputs against authoritative store!).
- **Bulk `import`/`export` vs. transactional backup/restore:** Keep single-entity-type `import`/`export` (decoupling `DataSource`/`DataDestination` transport from `InputConfig`/`OutputConfig` format) strictly separate from consistent multi-entity backup/restore. Require per-record `importRequestId` deduplication on non-transactional imports.
- **Blob/S3 offloading & object-store architecture:**
  - Avoid bulky or high-churn binary blobs in PostgreSQL `bytea`/TOAST (compress/chunk/reconstruct CPU + WAL bloat); store in **S3** unless strict transactional atomicity is mandatory.
  - **Safe upload-then-commit:** Immutable content-addressed/random object keys → upload to S3 → commit metadata row in PG (DB-authz checked presigned URLs) → periodic **orphan GC sweep** for uncommitted uploads older than grace window; **copy-on-write** metadata moves (never copy raw bytes on rename/move!).
  - **Flat object-store metadata listing:** Hash-shard `(bucket, object)` metadata horizontally; maintain a **dedicated denormalized bucket-sharded listing table** so `LIST` pagination avoids scatter-gather across hundreds of shards, using **`TIMEUUID` versioning + delete markers**. Coordinate backup/versioning lifecycles between PG and S3.

## 4. Polyglot Storage Engine Selection Framework
Never choose a datastore from popularity rankings or buzzwords. First define schema/record sizes, clients, access patterns, R/W rates, growth, scaling, ops maturity, and upgrade track record: *"A database that slowly saves data beats one that quickly loses it."*
- **Engine taxonomy:**
  - *OLTP vs. OLAP vs. HTAP*; *Row-oriented* (full-record locality) vs. *Column-oriented* (SIMD vectorized scans, per-column compression, virtual IDs) vs. *Wide-column* (Bigtable/HBase/Cassandra: multidimensional sorted map stored **row-wise** per column family — **NOT columnar!**).
  - *Heap vs. Index-Organized Tables (IOT) vs. Hash files*.
  - **RUM Conjecture:** Optimizing any two of **Read**, **Update**, **Memory/Space** degrades the third!
  - Structures: *B-Tree* (in-place pages, FPI/secondary-index write amp), *CoW B-Tree* (LMDB), *Lazy B-Tree* (WiredTiger), *LSM-Tree* (Leveled / Size-Tiered / TWCS — multi-level compaction write amp), *Bitcask* (RAM-bounded keys, point-only), *WiscKey* (key/value separation via vLog).
- **8-paradigm guardrails:**
  - **NoSQL is never "schema-less":** Implicit schema pushes version handling into app code; requires upfront access-pattern modeling (`partition_key`, `sort_key`) — zero ad-hoc cross-partition joins!
  - **Shard key hygiene:** High-cardinality, immutable, uniformly hashed surrogate keys (never mutable surnames or skewed prefixes). For hot-write DynamoDB GSIs, apply **write-sharding `#p{0..n-1}` + scatter-gather Top-K** (periodic score percentile buckets instead of exact global rank at massive scale).
  - **Cassandra/Scylla:** Explicit `NetworkTopologyStrategy` + `RF = 3` (no hardcoded global default; never `SimpleStrategy`).
  - **Time-series:** Timestamp + key-value tags (**never pack multiple attributes into one tag**); InfluxDB 3 uses native **SQL** + InfluxQL (`Flux` dropped).
  - **Distributed SQL / Cloud Native:** Active options: CockroachDB, YugabyteDB, TiDB, Spanner, SingleStore, VoltDB (avoid discontinued/shut-down legacy distributed SQL engines and defunct managed services). Redshift provisioned RA3 defaults Single-AZ (`99.9%`; Multi-AZ opt-in `99.99%`); Cosmos DB offers 5 levels (`Strong` disallows multi-region writes; single logical partition tx `<= 100 ops / 2 MB`); DynamoDB `TransactWriteItems <= 100 items` (3-AZ Paxos 2/3, LSI sync / GSI async, MRSC Global Tables).

## 5. Email Deliverability & Real-Time SSE / Push Fan-Out Pipelines
- **Transactional outbound email pipeline:**
  - Dedicated IPs isolating **transactional** vs. **marketing** streams; **2–6 week IP warmup** schedule.
  - Separate queues for **soft bounces** (exponential retry), **hard bounces** (immediate suppression list), and **spam complaints** (immediate suppression + alert).
  - **Auth stack:** **DKIM** (`rsa-sha256` / `ed25519`, key selector rotation, oversigned headers) + **SPF** + **DMARC (`RFC 7489`)** + **ARC** + **MTA-STS (`RFC 8461`)** — **never** Historic ADSP (`RFC 5617`).
  - **Group-email attachments:** Content-existence deduplication in S3 (ref-counted / immutable hashed keys) to avoid N× attachment duplication.
- **SSE / WebSocket / Push stream safety:**
  - Live pub/sub streams are **volatile hints** — disconnected/slow subscribers miss events. Protocol: **connect/reconnect → send authoritative snapshot + monotonic cursor/offset → stream deltas** (+ periodic reconciliation when misses are possible).
  - **Terminal-event protection:** **NEVER place delete/offline/close/terminal events behind FIFO `DROP_OLDEST` ring buffers!** Under burst backpressure, evicting a terminal event leaves permanent ghost state. Use **per-key conflation** (latest state per entity wins) or bounded queues that **disconnect slow consumers** so they cleanly resync from snapshot.
  - Enforce active server-side session/revocation checks on long-lived SSE/WS connections (bound global revocation convergence SLA across pods/streams).

## Temptation / Bug -> Exact Failure / Attack Trace -> Sound Fix
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Worker table w/o `fence_epoch` or app `Instant.now()` lease | Worker A stalls in GC > lease TTL; reaper assigns job to B; A wakes & marks job `COMPLETED`, clobbering B's partial work/output. | Increment `fence_epoch` on claim (`DB now()`); check `AND fence_epoch = $3` on heartbeat & completion. |
| Single global hot-row `UPDATE counters SET n = n + 1` | Under 5k RPS, RC row-lock queue collapses into thread/connection pile-up and timeouts. | Append-only delta `INSERT`s + `SKIP LOCKED` rollup batch drains (`ON CONFLICT DO UPDATE`). |
| PG sequence for legal gapless invoice numbers | Tx rolls back after `nextval()` → permanent numbering gap violates statutory tax/audit law. | Single-row counter table `UPDATE ... SET last_no = last_no + 1` at **very end** of committing TX. |
| Shared schema multi-tenant w/ generic prepared plan & whale tenant | Planner caches generic nested-loop plan for 10-row tenant → whale tenant (5M rows) triggers 30 s DB stall. | `plan_cache_mode = force_custom_plan` + `CREATE STATISTICS (dependencies, mcv)` + `FORCE RLS`. |
| Unbounded `UPDATE users SET ...` backfill or dual-write migration | Unbounded update bloats table/WAL & stalls autovacuum/replication; dual write reorders `v1->v2` vs `v2->v1` across X & Y. | Keyset-checkpoint throttled batches (`lag`-gated); funnel live migration through 1 ordered CDC/outbox stream. |
| Shared queue across tenants w/ unmonitored poison message | One malformed tenant message crashes workers in a loop → healthy tenants' backlog grows unboundedly. | Retry cap + DLQ + oldest-age alert + producer-tagged slow quarantine queue + shuffle sharding. |
| `DROP_OLDEST` buffer on live SSE/push entity feed | Burst overflows buffer, evicting `session_closed`/`entity_deleted` → clients display permanent ghost state. | Per-key conflation (latest wins) or disconnect slow consumer to resync from snapshot + cursor. |
| Sharding by surname initial (`A-M` / `N-Z`) | >80% skew hits one shard; surname changes break routing key → painful live re-sharding. | Immutable, high-cardinality, uniformly hashed surrogate shard key (validate distribution pre-launch). |
| Marketing & transactional emails sharing one IP | Marketing campaign hits spam complaints → IP blacklisted → password resets & OTP emails stop delivering! | Separate dedicated IPs + 2–6 wk warmup + bounce/complaint queues + DKIM/SPF/DMARC/ARC/MTA-STS. |

## Concrete Anchors
- **PostgreSQL 14–18:** `FOR UPDATE SKIP LOCKED`, `ENABLE`/`FORCE ROW LEVEL SECURITY`, `set_config('app.tenant_id', $1, true)`, `REVOKE CONNECT FROM PUBLIC`, `CREATE STATISTICS`, `plan_cache_mode`, `pg_current_wal_lsn()` lag throttling.
- **Auth email RFCs:** `RFC 7489` (DMARC), `RFC 8461` (MTA-STS), `RFC 6376`/`8463` (DKIM). **Blast radius:** `C(n, r)` shuffle sharding; `L = lambda * W`.
