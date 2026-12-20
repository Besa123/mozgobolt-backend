# Kafka Clients, Rebalancing, Offset Discipline & AdminClient

## 1. Producer Delivery-Time Model, Batching & Thread Discipline
- **Two-Stage Async Delivery Model:**
  1. **Enqueue (`send()` call):** Blocks caller thread up to **`max.block.ms`** only when metadata is missing or `buffer.memory` is full (throws `TimeoutException` directly from `send()`, NOT via `Future`/callback).
  2. **Batch-to-Completion:** Covers `linger.ms` batch wait + network `request.timeout.ms` + retries/backoff, hard-bounded by **`delivery.timeout.ms`** (MUST satisfy `delivery.timeout.ms >= linger.ms + request.timeout.ms`, else startup throws `ConfigException`).
- **Retry Sizing Rule:** Leave `retries = Integer.MAX_VALUE` and set **`delivery.timeout.ms`** comfortably above measured broker leader-failover recovery time (e.g., `120000 ms` for a `30 s` failover). Never wrap `producer.send()` in an outer application retry loop (duplicates and reorders records; idempotent producer only deduplicates internal retries).
- **Singleton Reuse (Broker OOM Guard):** `KafkaProducer` is thread-safe and MUST be reused as a **long-lived process singleton**. Creating ephemeral idempotent/transactional producers per HTTP request or FaaS invocation leaks broker RAM for `transactional.id.expiration.ms` (7 days default: 3 new producers/sec = 1.8M state entries / 9M batch metadata = ~5 GB broker RAM -> GC pause storm / OOM).
- **`acks = all` Has Zero End-to-End Latency Penalty:** Consumers can never read uncommitted records below the High Watermark (all ISRs replicated). Lowering `acks` to `0` or `1` reduces *producer ACK latency* only while risking silent data loss on leader crash and leader replication overrun (URPs) — end-to-end produce-to-consume latency is identical to `acks = all`.
- **Non-Blocking Callback Rule:** `Callback.onCompletion()` executes sequentially per partition on the producer's **Sender I/O thread**. NEVER perform DB/HTTP/blocking work inside a callback — offload blocking work to an executor so sends to all partitions do not stall.
- **Batching, Compression & Sizing:**
  - Set `linger.ms = 5..10` and `compression.type = lz4 | zstd | snappy` (disable Kafka compression on E2E-encrypted payloads). Increasing `batch.size` never delays half-full batches (only allocates buffer ceilings).
  - Keep producer `max.request.size <= broker message.max.bytes` (`1,048,588` B default, measured on *compressed* batch bytes) and align with broker `replica.fetch.max.bytes`; offload multi-megabyte blobs via S3 Claim-Check events.
- **Partitioning & Headers:**
  - Kafka 3.3+ built-in adaptive sticky partitioner (`partitioner.class = null`) fills full batches per partition for null keys and steers away from slow/backpressured brokers.
  - Never change partition count on a **keyed** topic without a migration plan (`hash(key) % N` breaks key affinity between old and new records; size keyed topics for future peak throughput upfront).
  - Use `UniformStickyPartitioner` when keys are needed downstream (e.g., DB primary keys) but strict per-key ordering is not required and key distribution is heavily skewed.
  - Custom `Partitioner` implementations MUST mask the hash sign bit via **`Utils.toPositive(Utils.murmur2(keyBytes))`** (`& 0x7fffffff`) — NEVER `Math.abs(murmur2(...))` (`Math.abs(Integer.MIN_VALUE)` stays negative and crashes with `IllegalArgumentException`).
  - Carry tracing, lineage, routing, and encryption parameters in **Record Headers** so routers/interceptors never deserialize or decrypt payloads.
- **Deserialization Safety:** Never trust raw wire length prefixes in custom `Deserializer` implementations — validate `0 <= len <= buffer.remaining()` before allocating arrays to prevent 4-byte OOM DoS attacks.

## 2. Consumer Threading, Poll Loop, Rebalancing & Static Membership
- **One Consumer Per Thread:** `KafkaConsumer` is NOT thread-safe. Never share one instance across threads. The **only** cross-thread-safe method is **`consumer.wakeup()`**, which aborts `poll()` with `WakeupException` so the consumer thread executes `finally { consumer.commitSync(...); consumer.close(); }` cleanly (sending `LeaveGroup` immediately instead of waiting for `session.timeout.ms`).
- **Liveness vs. Processing-Progress Split:**
  - Background heartbeat thread tracks **liveness**: `heartbeat.interval.ms <= session.timeout.ms / 3` (Kafka 3.0+ default `session.timeout.ms = 45000 ms`).
  - Main thread `poll(Duration)` cadence tracks **processing progress**: bounded by **`max.poll.interval.ms`** (5 min default). Exceeding `max.poll.interval.ms` triggers an explicit `LeaveGroup` + rebalance even while heartbeats continue. Bound per-poll batch work with **`max.poll.records`** and never block unpredictably in the poll loop.
  - `poll(Duration)` strictly respects the timeout without blocking indefinitely for metadata (do not use `poll(Duration.ZERO)` as a metadata-fetch hack — place partition setup in `onPartitionsAssigned()`).
- **Rebalance Protocols:**
  - **Prefer Incremental/Server-Side Rebalancing:** Configure `partition.assignment.strategy = CooperativeStickyAssignor` (or Kafka 4.0 KIP-848 server-side `group.protocol = consumer`) to reassign only moving partitions without stop-the-world group pauses. Avoid eager `RangeAssignor` on multi-topic uneven-partition workloads (skews extra partitions onto the first consumer).
  - **Static Group Membership (`group.instance.id`):** Preserves partition assignments across brief rolling restarts without triggering rebalances or cold RocksDB state reloads (duplicate `group.instance.id` rejects the newcomer). Tune `session.timeout.ms` long enough to cover routine restarts yet short enough to fail over dead hosts; verify consumers can absorb restart lag.
- **Subscription & Fetch Tuning:**
  - **Avoid `subscribe(Pattern)` on Large Clusters (30,000+ partitions):** Regex matching runs client-side by polling metadata for *every topic/partition in the cluster* (and requires cluster-wide `Describe` ACLs); metadata bandwidth can exceed payload traffic. Prefer explicit topic lists.
  - Bound consumer fetch RAM with **`fetch.max.bytes`** (50 MB default) rather than `max.partition.fetch.bytes` (unpredictable assigned-partition counts make per-partition RAM volatile). Note brokers still return an oversized first batch if it exceeds `fetch.max.bytes` so consumers never deadlock.
  - Tune `fetch.min.bytes` + `fetch.max.wait.ms` to cut broker RPC CPU on low-traffic topics. Never lower `request.timeout.ms` (30s default) under broker overload (disconnect/reconnect churn amplifies load).
  - **Rack-Aware Follower Fetching:** Set consumer `client.rack = <az>` with broker `replica.selector.class = RackAwareReplicaSelector` to read from local-AZ ISRs and cut cross-AZ egress (adds slight High-Watermark propagation latency).
  - **Empty-Group Offset Expiry:** Committed offsets survive indefinitely while a group has active members, but expire after broker **`offsets.retention.minutes`** (7 days default) once the group becomes empty — restarting after expiry applies `auto.offset.reset` (`earliest` / `latest` / `none`).

## 3. Offset Commit Discipline, Rebalance Listeners & Retries
- **Next-Offset Invariant:** Always commit **`lastProcessedOffset + 1`** (the next offset to read) strictly **after** processing completes.
- **Disable Auto-Commit (`enable.auto.commit = false`):** Auto-commit blindly commits the *last polled* offset on the next `poll()`/`close()`, silently losing messages whenever processing fails mid-batch or hands records to async worker threads.
- **Hybrid Async + Sync Commit Pattern:**
  - Steady state: `commitAsync(offsets, callback)` for throughput. If retrying failed async commits in the callback, guard with a **monotonic commit sequence number** so an older retried commit never overwrites a newer committed offset!
  - Rebalance & shutdown: **`commitSync(offsets)`** (retries retriable broker errors automatically until succeeding or hitting a non-retriable failure).
- **Mandatory Three-Method `ConsumerRebalanceListener` (Cooperative Mode):**
  1. `onPartitionsAssigned(partitions)`: Runs on every cooperative rebalance (even with an empty collection); hydrate local state / seek offsets and finish strictly within `max.poll.interval.ms`.
  2. `onPartitionsRevoked(partitions)`: Commit `commitSync()` **only for the revoked partitions**, and **remove them from the tracked offset map** so stale offsets are never re-committed later.
  3. **`onPartitionsLost(partitions)`:** Fires when partitions were already reassigned to another owner (e.g., `max.poll.interval.ms` exceeded). Clean up local state **WITHOUT committing offsets** or clobbering the new owner's state!
- **Retrying Failed Records, Quarantine Lanes & Backlog Monitoring:** Kafka tracks partition offsets, NOT per-message ACKs — never skip failed record `#30` and commit `#31`! (Contrast point-to-point queues, which rely on per-message **visibility timeouts** and delete-after-processing ACKs.)
  - *Pattern A (In-Order Pause):* Commit offset `#30`, buffer failed batch, call `consumer.pause(partitions)` while retrying, and **keep calling `poll()`** so heartbeats and `max.poll.interval.ms` stay alive; call `consumer.resume(partitions)` on recovery.
  - *Pattern B (Non-Blocking Retry / DLQ / Slow Quarantine):* Route unparseable payloads immediately to an **Invalid Message Channel**, transient failures up to bounded `maxRetries` to retry/DLQ topics, and noisy/chronically slow producers to **producer-tagged slow quarantine topics** so one bad tenant cannot starve healthy traffic.
  - *Resequencer for Parallel Worker Pools:* When a single partition consumer fans out to parallel worker threads before an ordered downstream sink, insert a bounded **`Resequencer`** buffer keyed by sequence/offset with a strict gap timeout to restore per-key FIFO order.
  - *Message-Age Backlog Monitoring:* Monitor **oldest unprocessed message age** per partition alongside raw offset lag — a stalled low-traffic partition has tiny count lag yet unbounded business-impact age.
- **Timestamp Seeking (`offsetsForTimes`):** Always pass **Unix epoch milliseconds** (`Instant.toEpochMilli()`, NEVER seconds!) and null-check `OffsetAndTimestamp` (Kafka returns `null` when no record exists at/after the timestamp).

## 4. Programmatic `AdminClient` & Operational Hygiene
- **Eventually Consistent Async Control Plane:** Mutating calls (`create`/`delete`/`alter`) execute on the active controller and complete their `KafkaFuture` once controller state updates; broker `MetadataCache` propagation is asynchronous, so an immediate `describeTopics()`/`listTopics()` on another broker may briefly miss the change.
- **Non-Blocking Event-Loop Rule:** Never call blocking `.get()` on `AdminClient` futures inside HTTP/Ktor/Netty request threads — chain `.whenComplete(...)` with explicit per-call `Options.timeoutMs(...)`. Always unwrap `ExecutionException.getCause()` to classify Kafka errors (`UnknownTopicOrPartitionException`, `TopicExistsException`, `UnknownMemberIdException`).
- **DNS Behind Kubernetes / Load Balancers:**
  - Set `client.dns.lookup = use_all_dns_ips` when a broker hostname maps to multiple LB IPs so one dead IP does not break connectivity.
  - Set `client.dns.lookup = resolve_canonical_bootstrap_servers_only` when bootstrapping through a single DNS alias under SASL/Kerberos hostname verification.
- **Safe Mutation Practices:**
  - Use `incrementalAlterConfigs` (`SET`/`DELETE`/`APPEND`/`SUBTRACT`) instead of replacing full config maps.
  - Use `listConsumerGroups().valid()` + `.errors()` when partial coordinator/authz failures shouldn't abort inspection (`all()` throws on the first error).
  - **Offset Reset & Reprocessing Safety:** Stop all consumers in the group first (active groups reject `alterConsumerGroupOffsets` with `UnknownMemberIdException`), export current offsets as a backup, and **wipe/reconcile stateful stream stores** before resetting offsets (or prefer spinning up v2 under a **new `application.id`/consumer group** reading from offset 0 into a new output topic and cutting over).
  - **Immediate Compliance Cutoff (`deleteRecords`):** On low-volume topics whose active segment stays open past `retention.ms`, combine `listOffsets(OffsetSpec.forTimestamp(ms))` + `deleteRecords(beforeOffset)` to advance the partition **low-water mark** immediately (hiding expired records from consumers prior to async disk cleanup).
  - Always call `admin.close(Duration)` with a finite timeout so shutdown never hangs indefinitely.

## 5. Failure Traces
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Create a new idempotent/transactional `KafkaProducer` per HTTP request or FaaS call | Broker retains `(PID, epoch)` + last 5 batch states for 7 days (`transactional.id.expiration.ms`) -> 3 producers/sec leaks ~5 GB broker RAM -> GC pause storm / OOM. | Reuse one long-lived thread-safe `KafkaProducer` per process (or sharply reduce `transactional.id.expiration.ms` if ephemeral clients are unavoidable). |
| Keep `enable.auto.commit = true` while handing polled records to async worker threads | Next `poll()` 5s later auto-commits polled offsets before worker threads finish or after workers crash -> **silent permanent message loss**. | Set `enable.auto.commit = false`, track `lastProcessedOffset + 1` per completed record, and commit manually via `commitAsync` + `commitSync` on revoke/close. |
| Commit offsets inside `onPartitionsLost()` or commit *all* partitions on cooperative revoke | Another consumer already owns the lost partitions and advanced offsets -> stale commit rewinds group offset, causing mass duplicate processing or clobbered state. | Clean up local state in `onPartitionsLost()` **without committing**; in `onPartitionsRevoked()` commit and prune only the revoked partitions. |
| Pass `.toEpochSecond()` to `offsetsForTimes()` or skip `null` check on returned entries | Seconds instead of milliseconds match 1970 timestamps -> rewinds entire retention window; empty tail partitions return `null` -> `NullPointerException` crash loop. | Always pass **epoch milliseconds** (`toEpochMilli()`) and null-check every `OffsetAndTimestamp`. |
| Allocate `new byte[buffer.getInt()]` directly in a custom `Deserializer` | Malformed/hostile 4-byte length `0x7fffffff` allocates a 2 GB array -> consumer OOM DoS. | Use Schema Registry formats; in custom binary decoders validate `0 <= len <= buffer.remaining()` before allocation. |
| Use `Math.abs(Utils.murmur2(keyBytes)) % N` in a custom `Partitioner` | `Math.abs(Integer.MIN_VALUE)` returns negative `-2147483648` -> negative partition index throws `IllegalArgumentException` and drops/stalls sends. | Always use `Utils.toPositive(Utils.murmur2(keyBytes)) % N` (masks sign bit `& 0x7fffffff`). |
| Subscribe via `subscribe(Pattern)` on a 30,000+ partition multi-tenant cluster | Client-side regex fetches full cluster topic/partition metadata repeatedly -> metadata traffic saturates broker NICs/CPU and demands cluster-wide `Describe` ACLs. | Subscribe to explicit topic lists; bound cluster partition counts and isolate tenants. |
| Retry failed `commitAsync()` unconditionally in callback without sequence guard | Failed commit for offset `2000` retries and lands *after* offset `3000` already committed -> rewinds committed offset on rebalance, duplicating 1,000 messages. | Gate async commit retries on a monotonic sequence number (`callbackSeq == latestCommitSeq`). |
