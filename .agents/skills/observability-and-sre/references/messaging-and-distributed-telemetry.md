# Messaging & Distributed-State Telemetry — Failure Detectors, Consensus, Queues, Pub/Sub

Observability, failure-detection, and operational-visibility rules for distributed datastores, consensus clusters, async messaging topologies, sagas/process managers, and pub/sub invalidation channels on Kotlin/JVM, Ktor, PostgreSQL, and Valkey/Redis.

## Failure detectors and distributed datastore/consensus telemetry

- **Tune failure detectors explicitly for efficiency vs accuracy.** Under asynchronous networks, no failure detector is simultaneously fast and zero-false-positive. Separate JVM GC pauses and transient slowness from true node crashes by correlating heartbeat delays with GC pause duration, CPU steal, and peer reachability before fencing or evicting a node.
- **Distinguish CAP availability from SLA latency-bounded yield.** CAP availability only guarantees every non-failed node responds in *unbounded* time; production SLAs require latency-bounded yield. Measure and alert on requests meeting the latency bound, not eventual responses.
- **Monitor distributed storage convergence and orphan state:**
  - *Anti-entropy & replication lag:* track Merkle-tree repair duration, hinted-handoff queue depth, and convergence lag across replicas.
  - *Version-vector metadata growth:* alert on Bitmap Version Vector (BVV) or tombstone retention growth caused by long-offline peers.
  - *Orphaned 2PC state:* alert on `PREPARE TRANSACTION` age in PostgreSQL (`pg_prepared_xacts`) so stalled coordinators do not hold locks and block vacuum indefinitely.
- **Monitor consensus cluster health end-to-end.** Track quorum availability, leader-election and lease-expiry churn rate, proposal/commit latency histograms, and follower snapshot-install lag, propagating W3C Trace Context (`traceparent`/`tracestate`) across consensus and replication RPCs.
- **Instrument mid-flight batch jobs.** Emit periodic progress checkpoints (items processed, error count, current key/partition, ETA) instead of running silent black-box batches that surface only at timeout.

## Enterprise messaging, DLQ, and saga observability

- **Inspect live flows non-invasively with `Wire Tap` + `Message Store`.** Tap critical broker topics into an immutable message store carrying W3C `traceparent`/`tracestate` and OTel DAG span links, with GDPR/PII scrubbing applied before storage.
- **Attach `Message History` and track `Smart Proxy` SLAs.** Record visited hops/timestamps on envelopes for async provenance, and emit `5s` windowed `Smart Proxy` summary metrics (count, error rate, latency quantiles) across request-reply messaging edges.
- **Monitor `Invalid Message Channel` and per-consumer DLQs with bound runbooks.** Track queue depth, message age, and growth rate per consumer Dead Letter Channel (DLQ) — unchecked DLQ accumulation crashes brokers when disk/memory exhausts. Every consumer DLQ must have an owning team, operational runbook, and escalation path.
- **Preserve quarantine provenance.** Copy the original `MessageID` into `CorrelationID` before routing a failing message to quarantine/DLQ so replayed or repaired messages stay traceable to the originating request.
- **Separate `Process Manager` visibility from `Pipes and Filters`.** Stateful `Process Manager` / Saga coordinators require instance-level state and step-age visibility; stateless `Pipes and Filters` pipelines require per-stage throughput, lag, and error rates.
- **Operate messaging edges via a `Control Bus`.** Expose control-plane telemetry and safe operator actions: inspect/purge wedged aggregates, toggle `Detour` dynamic schema validation during incidents, and run `Channel Purger` poison-pill triage without restarting brokers.
- **Detect silent failures with `Test Message` probes and rejection-rate statistics.** Inject synthetic `Test Message` probes with edge-triggered alerts (alert on transition into failure), and alert on statistical rejection-rate anomalies (e.g., `> 5` consecutive declines against a `< 10%` baseline) that raw volume thresholds miss.

## Pub/sub invalidation heartbeat monitoring

- **Monitor pub/sub cache-invalidation channels with continuous heartbeats.** Publish a lightweight periodic heartbeat event on every pub/sub invalidation channel and alert if subscribers miss consecutive heartbeats. Silent pub/sub disconnects or ACL drops leave every app node serving stale cache entries while health endpoints remain green.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Treat a missed heartbeat during a 2 s GC pause as a dead node. | Aggressive timeout triggers false eviction, rebalance storms, and cascading load. | Correlate heartbeat gaps with GC/runtime telemetry; tune accrual/timeout thresholds deliberately. |
| Ignore `PREPARE TRANSACTION` or hinted-handoff/BVV growth. | An orphaned prepared xact blocks PostgreSQL vacuum until XID wraparound danger; offline peer bloats BVV metadata. | Alert on `pg_prepared_xacts` age, hint backlog, Merkle repair lag, and BVV retention growth. |
| Let per-consumer DLQs grow unmonitored without runbooks. | Poison pills pile up silently until broker storage/memory fills and crashes healthy topics. | Alert on per-consumer DLQ depth/age; bind each DLQ to an owner, runbook, and `Channel Purger` triage. |
| Drop original `MessageID` when moving a message to quarantine. | Replayed or fixed messages cannot be traced back to the original customer call or span. | Preserve original `MessageID` in `CorrelationID` + carry W3C `traceparent` in envelope headers. |
| Assume Valkey/Redis pub/sub stays connected without channel checks. | Silent network/ACL drop stops invalidations; nodes serve stale state indefinitely with HTTP 200. | Emit periodic pub/sub heartbeats and page/alert on missed subscriber heartbeats. |

## Exact anchors

- **Consensus & storage health:** leader-election/lease-expiry churn, quorum health, anti-entropy/Merkle lag, hint backlog, BVV growth, `pg_prepared_xacts` age.
- **Messaging metrics & thresholds:** `5s` windowed `Smart Proxy` summaries; statistical rejection anomaly `> 5` consecutive declines on `< 10%` baseline; edge-triggered `Test Message` probes; per-consumer DLQ depth/age + runbook.
- **Envelope quarantine invariant:** `quarantined.CorrelationID = original.MessageID` + W3C `traceparent` + scrubbed PII.
