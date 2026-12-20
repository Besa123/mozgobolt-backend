# Schema Evolution, Wire Envelopes, DLQs & GDPR Erasure

## 1. Wire Envelopes, Payload Ceilings & Messaging Standards
- **Standardized Event Envelopes & Async Contracts:**
  - Adopt **CloudEvents v1.0.2** (`id`, `source`, `type`, `specversion`, `time`, `datacontenttype`, `dataschema`, `subject`) for consistent cross-service routing, tracing, and schema discovery without deserializing payloads.
  - Document and lint asynchronous channels, topics, schemas, and security schemes with **AsyncAPI 3.0** contracts reviewed alongside OpenAPI specs.
- **Payload Size Ceilings & Claim-Check Pattern:**
  - Kafka brokers enforce a default **`message.max.bytes = 1,048,588` B (~1 MiB)** (RabbitMQ enforces a **`16 MiB` default max frame/message in 4.0+**, hard **`512 MiB` ceiling**, and requires **Raft quorum queues** instead of deprecated classic mirrored queues for durable replication).
  - **Never treat an event broker as a blob store:** Keep events compact; for multi-megabyte documents, media, or telemetry waveforms, persist the payload in object storage (S3) and emit a **Claim-Check** event carrying the content-addressed URI, SHA-256 digest, and size.
  - For Kafka payloads legitimately exceeding 1 MiB, raise `max.request.size`, `message.max.bytes`, and `replica.fetch.max.bytes` together, or compress (`lz4`/`zstd`) on non-encrypted topics.

## 2. Evolvable Schema Contracts & Multi-Year Evolution
- **Schema Registry & Format Indicator:**
  - Use **Avro, Protobuf, or JSON Schema** backed by a **Schema Registry** (e.g., Apache-2.0 **Apicurio Registry**, **Karapace**, or Confluent Schema Registry — verify CCL/BSL licensing constraints before adoption). **NEVER** use Java Serialization or unversioned ad-hoc formats across independently deployed services.
  - Serializers cache schema IDs locally and prepend a compact **Format Indicator** wire header (e.g., 5-byte `0x00 + 4-byte schemaId`); compatibility is validated at registration time (plus optional broker-side ID validation), not by proxying every record through the registry.
- **Multi-Year Evolution & `FULL` Compatibility:**
  - Retained logs, Event Sourcing streams, and cold backups persist events for **years** — deserializers must read historical and current versions simultaneously across rolling upgrades and full log replays.
  - Enforce **`FULL` compatibility** (both backward and forward): permit only adding optional fields with defaults or deleting optional fields that already had defaults; **never** mutate field types, redefine the semantics of an existing field in place, rename without aliases, or add required fields without defaults.
  - In Avro nullable unions (`["null", "string"]`), always use JSON **`"default": null`** (never the string `"null"`, which breaks Avro's first-branch default rule). In versioned JSON Schema, embed explicit schema `$id`/version metadata and enforce tolerant readers (ignore unknown fields).
  - Govern schema changes via **Git pull requests** and CI compatibility checks (schemas-as-code), never unstructured emails or central ESB gatekeeper teams.
- **Dual Schema Upgrade Window (Breaking Changes):** When a breaking semantic/structural split is unavoidable, run `topic-v1` and `topic-v2` concurrently until all consumers migrate, then archive/retire `v1`:
  1. *Atomic dual-publish* (`v1` + `v2` in one broker transaction) -> zero historical backfill.
  2. *Publish `v2` + stream down-converter (`v2 -> v1`)* -> zero historical backfill.
  3. *Publish `v1` + stream up-converter (`v1 -> v2` from offset 0)* -> **backfills full history** (ideal for Event Sourcing); flip writer to `v2` once all consumers migrate.
  4. *Internal DB migration + full republish to `v2` + dual-write* -> **backfills full history**.

## 3. Poison Pills: Invalid Message Channel vs. Dead Letter Queue (DLQ)
- **Do Not Conflate Corrupt Input With Transient Failures:**
  - **Invalid Message Channel:** Route syntactically corrupt, CRC-failed, schema-invalid, or structurally unparseable payloads **immediately** (zero retries) with failure metadata so a poison pill never burns retry budgets or stalls a partition.
  - **Dead Letter Queue (DLQ):** Route semantically valid messages that exhaust bounded transient retries (`maxRetries`) due to downstream faults or unrecoverable business rule conflicts, tagged with error reason, stack summary, original topic/partition/offset, and `correlation_id` for alerting and controlled replay.
- **Quarantine Slow / Noisy Producers:** Tag records with producer/tenant identity and route abusive or chronically failing producer streams to a lower-priority slow-lane/quarantine channel so healthy tenants never suffer head-of-line partition starvation.

## 4. GDPR / Physical Data Erasure on Long-Lived Logs
- Logical delete markers preserve history for Event Sourcing, NOT legal physical erasure.
- **Compacted Topic Tombstones (`key -> null`):** Must handle THREE production traps:
  1. Compaction **never compacts the active head segment** until it rolls -> set bounded `segment.ms` (with `segment.jitter.ms`) / `max.compaction.lag.ms` on low-volume PII topics, and use `AdminClient.deleteRecords(beforeOffset)` for immediate visibility cutoffs past the low-water mark so erasure finishes within legal SLA.
  2. Tombstones remain for **`delete.retention.ms`** (default 24h) so lagging consumers/KTables observe the delete before tombstone removal; propagate deletes to all downstream views/sinks.
  3. If the ordering key != subject key (e.g., ordered by `ProductId`, must erase by `CustomerId`), either maintain a `CustomerId -> EntityKey` index OR use a **composite key `[OrderingKey][SubjectId]` + custom producer partitioner hashing ONLY `OrderingKey`** so ordering stays intact while tombstones erase per subject.
- **Crypto-Shredding:** For immutable time-retained audit topics, cold archives, and backups where physical rewriting is infeasible, encrypt per-subject PII fields with a per-subject DEK in KMS/key store and destroy the subject's DEK on erasure.

## 5. Failure Traces
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Write a **`null` tombstone** to a low-traffic compacted topic and mark GDPR erasure done | Active head segment never rolls -> plaintext PII remains on broker disk for weeks; time-retained audit logs and snapshots still retain raw PII. | Bound `segment.ms`/`max.compaction.lag.ms`, propagate tombstones to all views (composite `[OrderingKey][SubjectId]` + custom partitioner when needed), and use **crypto-shredding** for immutable logs/backups. |
| Halt a Kafka consumer loop on any **deserialization or semantic validation error** | One malformed/CRC-corrupt record at offset `K` causes infinite crash-retry loop -> freezes processing for every healthy entity sharing that partition. | Route unparseable records immediately to an **Invalid Message Channel** and post-retry failures to a **DLQ** with metadata + alert so healthy traffic continues uninterrupted. |
| Share **Java Serialization** classes, mutate JSON field meanings in place, or omit defaults | Upstream renames a field or reuses a field ID -> downstream consumers crash on rolling deploy and multi-year historical log replay breaks permanently. | Use **Avro/Protobuf/JSON Schema** with Schema Registry (`FULL` compatibility, `"default": null` unions), **CloudEvents/AsyncAPI** contracts, and **Dual Schema Upgrade Windows** for breaking changes. |
| Push multi-megabyte blobs or unbounded events over default **Kafka (`1 MiB`) / RabbitMQ** queues | Exceeds `message.max.bytes` (`1,048,588` B), saturates broker page cache & replication bandwidth, and triggers `RecordTooLargeException` or broker OOMs. | Store large payloads in object storage and emit compact **Claim-Check** events (URI + digest), or align producer/broker/replica size ceilings deliberately. |
