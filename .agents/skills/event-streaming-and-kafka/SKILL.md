---
name: event-streaming-and-kafka
description: >-
  Design, implement, and audit event-time streaming pipelines, Apache Kafka producers/consumers,
  rebalancing, EOS transactions, Kafka Streams, Kafka Connect/CDC, MirrorMaker 2 DR, and broker
  security/ops on Kotlin/JVM, Ktor, and PostgreSQL. Use for watermarks, windowing, retractions,
  temporal joins, read_committed, cooperative rebalancing, compaction, Schema Registry, or SLO
  monitoring. Not for GPS/PostGIS/H3 or SSE fan-out (geospatial-telemetry-and-fanout), PG MVCC/DDL
  (postgres-internals-and-ops), or HTTP/JWT (backend-security).
---

# Event-Time Streaming, Kafka Clients, Pipelines & Operations

Principal-level event-time stream processing, partitioned replayable logs, Kafka producers/consumers/AdminClient, EOS v2 transactions, Kafka Connect/CDC, cross-cluster mirroring, and broker security/SLO ops for Kotlin/JVM, Ktor, and PostgreSQL ecosystems.

## Activate When
- **Event-time streaming & watermarks:** Out-of-order streams, event-time vs. processing-time windows, low/high/percentile watermarks, propagation, early/on-time/late triggers, allowed lateness/grace periods, accumulation/retractions, bounded sessions.
- **State, joins & Kafka Streams:** Stream-table duality, TVRs, `CombineFn` vs. keyed state/timers, `KTable` vs. `GlobalKTable`, co-partitioned critical sections, `FULL`/`LEFT`/`INNER`/`ANTI`/`SEMI` & temporal validity joins, standby replicas, changelog compaction.
- **Clients, rebalancing & AdminClient:** Two-stage producer delivery timeouts, singleton producer reuse, partitioning, cooperative/KIP-848 rebalancing, static membership, manual offset commits, `onPartitionsRevoked`/`onPartitionsLost`, `offsetsForTimes`, `AdminClient` DNS/offset resets.
- **Delivery semantics & EOS v2:** Effectively-once sources/shuffles/sinks, determinism boundaries, Kafka Transactions (`read_committed`, `(PID, seq)`, LSO blocking, KIP-447), outbox boundaries for external I/O.
- **Logs, schemas, Connect, DR & broker ops:** `RF=3`/`acks=all`/`min.insync.replicas=2`, KRaft, Tiered Storage, compaction, Schema Registry (`FULL` compat), Dual Schema Upgrade Windows, Connect/Debezium CDC/SMTs/DLQs, MirrorMaker 2 DR, `SASL_SSL`/reauth/Deny ACLs, SLO burn-rate monitoring.

Sibling boundaries: `geospatial-telemetry-and-fanout` (mobile GPS ingest, PostGIS/H3, SSE/WS fan-out), `postgres-internals-and-ops` (MVCC/VACUUM/DDL/HA), `postgres-sql-and-query-craft` (SQL/3VL/EXPLAIN), `backend-security` (HTTP/OAuth2/JWT/KMS), `distributed-correctness` (sagas/consensus/isolation).

## Tie-Breaker Order
1. **Event-Time & Delivery Correctness > Raw Latency.** Never sacrifice event-time semantics, effectively-once determinism boundaries, or durability (`acks=all`, `min.insync.replicas>=2`, `unclean.leader.election=false`) for naive shortcuts.
2. **Bounded State & Isolation > Unbounded Buffering.** Bound every window, session, dedup catalog, producer lifetime, and CQRS waiter queue; isolate slow/failing records via DLQs or pause/retry rather than skipping offsets.
3. **Security & Compliance Durability > Operational Convenience.** Enforce `SASL_SSL`/reauth/Deny ACLs, external `ConfigProvider` secrets, bounded segment rolls + crypto-shredding for GDPR erasure, and independent monitoring paths.
4. **Uniform Load & Engine-Aligned Storage > Synchronized Bursts.** Phase-shift unaligned windows/timers, jitter segment rolls, size keyed partitions upfront, and isolate backfill I/O via tiered storage.

## Pre-Work Algorithm
### Mode A: Design / Implement
1. **Classify the boundary:** Identify time domain (event vs. processing), durability/EOS boundary (Kafka-internal vs. external DB/HTTP side effect), consumer offset/rebalance strategy, and multi-cluster/security posture.
2. **Open ONLY matching reference(s)** from the Routing Table below.
3. **Apply & verify:** Satisfy all Binary Gates & Hard NEVERs; test out-of-order/late/rebalance/failure behavior with deterministic virtual-clock harnesses and **Testcontainers** integration tests (never wall-clock `sleep` or `TopologyTestDriver` alone).

### Mode B: Audit / Review
1. **Inspect critical paths:** Producer singleton/timeouts/acks, consumer threading/commits/`onPartitionsLost`, transaction scope & `read_committed`/LSO, window grace & retractions, compaction/segment rolls, Connect/MirrorMaker failover, auth/ACLs/monitoring.
2. **Report & fix:** For every defect, state `(Violated Invariant, Concrete Failure/Attack Trace, Sound Fix + Verification Test)` and close all failing Binary Gates.

## Binary Gates (Must Pass)
- [ ] **Time Domains, Watermarks & Bounded Windows:** Business aggregations window by **UTC event time** using **low watermarks** (with idle-source timeouts), explicit early/on-time/late refinement, explicit event-time `allowedLateness`/grace (`ofSizeAndGrace`/`ofSizeWithNoGrace`), and capped `BoundedSessions`.
- [ ] **Retractions, Skew Mitigation & Temporal Joins:** Multi-stage groupings, merging sessions, and outer/anti/temporal-validity joins emit/propagate **retractions** (`undo`/`redo`); out-of-order enrichment joins against `[start, end)` validity intervals; asymmetric `JoinWindows` (`before`/`after`) match causal direction; whale-key hotspots use **Global-Local / salted two-stage aggregation** and local-heap Top-N; star-schema pre-aggregation excludes unbounded high-cardinality keys (`user_id`, `ip`).
- [ ] **Producer Durability & Singleton Discipline:** Reuse long-lived singleton `KafkaProducer` instances; configure `acks = all`, `enable.idempotence = true` (`max.in.flight <= 5`), `retries = MAX_INT`, `delivery.timeout.ms >= linger.ms + request.timeout.ms` (> leader failover time), `RF >= 3`, `min.insync.replicas >= 2`, `unclean.leader.election.enable = false`, `auto.create.topics.enable = false`, and `broker.rack`.
- [ ] **Consumer Offset & Rebalance Safety:** One consumer per thread (`wakeup()` for shutdown); `enable.auto.commit = false`; commit `lastProcessedOffset + 1` strictly *after* processing (`commitAsync` with monotonic sequence retry guard + `commitSync` on revoke/close); use `CooperativeStickyAssignor` (or KIP-848 `consumer` protocol); implement `onPartitionsRevoked` (commit + prune revoked) AND `onPartitionsLost` (cleanup without committing); handle retriable failures via `pause()` + poll or retry/DLQ topics.
- [ ] **Effectively-Once, Replay Isolation & Broker EOS Boundaries:** Nondeterministic sources carry publisher-generated dedup IDs; external sinks sit behind a **checkpointed determinism boundary** (never external I/O in `.peek()`); transactional consumers set **`isolation.level = read_committed`**, keep transactions short (avoid LSO stalls), and use `sendOffsetsToTransaction(offsets, consumer.groupMetadata())`; historical Kappa replays run on a **dedicated recalculation cluster**, and billing pipelines pair watermarks with periodic batch reconciliation over raw logs.
- [ ] **Logs, Schemas, Connect & GDPR Erasure:** Entities enforce Single Writer + immutable partition keys + monotonic `version` OCC; CDC uses WAL/binlog (Debezium) or outbox (never SQL polling); schemas use Avro/Protobuf/JSON Schema with Schema Registry (`FULL` compat, Avro JSON `"default": null`) + Dual Schema Upgrade Windows + DLQs; low-volume/compacted PII topics bound `segment.ms` (+ `segment.jitter.ms`), `max.compaction.lag.ms`, `deleteRecords`, and crypto-shredding; bounded async RYW reads cap waiters & timeout cleanly.
- [ ] **Multi-Cluster Mirroring & DR:** Stretch clusters stay within `>= 3` AZs (`< 50 ms`); MirrorMaker 2 runs at target DC (remote-consume, local-produce) with `<dc>.<topic>` loop prevention; post-unplanned-failover runbooks **wipe old primary** before reversing mirroring and drill quarterly.
- [ ] **Broker Security & SLO Observability:** Listeners enforce `SSL`/`SASL_SSL` (hostname verification ON), `connections.max.reauth.ms > 0`, `allow.everyone.if.no.acl.found = false`, Deny ACLs for compromise cut-off, external `ConfigProvider` secrets, per-client quotas, and disabled remote JMX. Monitoring runs on an **independent path** tracking dual-domain watermark lag, SLO burn rates (event-ratio/bucket SLIs), `OfflinePartitionsCount`, `ActiveControllerCount`, `LogCleaner` liveness, `*-throttle-time-avg`, Burrow lag-velocity, Xinfra canaries, and SMART/RAID BBU.

## Hard NEVER Guards
- **NEVER** use processing-time windows/TTLs or high watermarks for event-time business logic, absence alerts, or window GC, or run unbounded sessions on untrusted inputs.
- **NEVER** instantiate ephemeral idempotent/transactional `KafkaProducer`s per request (7-day broker RAM leak -> OOM), block inside `Callback.onCompletion()`, share one `KafkaConsumer` across threads, or block HTTP event loops with `AdminClient.get()`.
- **NEVER** commit offsets before processing completes, skip failed record `#N` and commit `#(N+1)`, commit offsets in `onPartitionsLost()`, pass Unix seconds to `offsetsForTimes()`, trust wire length prefixes in custom deserializers, or use `Math.abs(murmur2)` in partitioners.
- **NEVER** consume transactional topics with `read_uncommitted`, await downstream replies inside an open Kafka transaction (LSO deadlock), invoke external I/O inside `.peek()` or without a determinism boundary, or treat Kafka transactions as cross-DB/cross-cluster/email atomicity.
- **NEVER** produce null keys to compacted topics (kills LogCleaner threads), use `subscribe(Pattern)` blindly on 30k+ partition clusters, mix `.` and `_` or lead with `__` in topic names, run historical Kappa replays on live aggregation clusters, pre-aggregate unbounded high-cardinality dimensions (`user_id`, `ip`), decrypt/deserialize payloads inside brokers for tag filtering, or run `FileStream*`/`kafka-console-*` pipes in production.
- **NEVER** reverse mirroring onto an unwiped old primary after unplanned DR failover, or stretch one cluster across `> 50 ms` WAN / 2 DCs without a witness quorum.
- **NEVER** enable `allow.everyone.if.no.acl.found = true` in prod, leave `connections.max.reauth.ms = 0`, pass credentials to `Runtime.exec()` / CLI flags, enable broker compression on E2E-encrypted payloads, or expose remote JMX.
- **NEVER** route Kafka's own alerts exclusively through the monitored Kafka cluster, page on raw `UnderReplicatedPartitions > 0`, or use pre-aggregated quantiles as SLIs.

## Routing Table (Open Only What Applies)
| Task or Engineering Boundary | Open Reference |
|---|---|
| Event vs. processing time, low/high/percentile watermarks, propagation, dual-domain lag, triggers, allowed lateness/grace, accumulation/retractions, sessions & custom windows | [event-time-watermarks-and-windowing.md](./references/event-time-watermarks-and-windowing.md) |
| Stream-table duality, TVRs, `CombineFn` vs. keyed state/timers, `KTable`/`GlobalKTable`, co-partitioning & rekey-to-join, `Waiting for N events`, temporal & asymmetric `JoinWindows`, standby replicas & topology optimization | [streams-tables-state-and-joins.md](./references/streams-tables-state-and-joins.md) |
| Effectively-once sources/shuffles/sinks, Bloom filters, processing-time watermark GC, determinism boundaries, Chandy-Lamport snapshots, Kafka EOS v2 (`read_committed`, `(PID, seq)`, LSO blocking, 2PC markers, non-Kafka limits) | [delivery-consistency-and-side-effects.md](./references/delivery-consistency-and-side-effects.md) |
| Partitioned replayable logs, broker delivery models, Commands/Events/Queries, ECST vs. notifications, Single Writer & OCC, Event/Command Sourcing, CQRS, lean rebuildable views, WAL CDC & bounded RYW reads | [event-driven-logs-schemas-and-views.md](./references/event-driven-logs-schemas-and-views.md) |
| CloudEvents v1.0.2, AsyncAPI 3.0, `1 MiB` payload limits & Claim-Check, Schema Registry/`FULL` multi-year compat, Dual-Topic upgrades, `Invalid Message Channel` vs. `DLQ`, GDPR tombstones & crypto-shredding | [schemas-contracts-dlqs-and-erasure.md](./references/schemas-contracts-dlqs-and-erasure.md) |
| Producer delivery-time model, singleton reuse, custom partitioners/deserializers, consumer threading, eager/cooperative/KIP-848 rebalancing, static membership, offset commits, `onPartitionsLost`, `offsetsForTimes`, `AdminClient` DNS & resets | [kafka-clients-rebalancing-and-admin.md](./references/kafka-clients-rebalancing-and-admin.md) |
| Broker internals/purgatory, KRaft, HW & Leader Epoch, Tiered Storage, Log Compaction internals, Kafka Connect/SMTs/KIP-618 EOS, MirrorMaker 2 & DR failover, `SASL_SSL`/reauth/Deny ACLs/E2E crypto, SLO monitoring & 3-layer validation | [kafka-internals-connect-mirroring-and-ops.md](./references/kafka-internals-connect-mirroring-and-ops.md) |
