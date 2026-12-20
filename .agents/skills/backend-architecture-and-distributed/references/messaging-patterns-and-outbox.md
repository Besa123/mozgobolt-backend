# Messaging Patterns, Transactional Outbox, CDC & Reliability

## 1. Coupling Axes, Integration Styles & Channel Semantics
- **Four-axis decoupling:** Asynchronous messaging eliminates tight coupling on **Platform** (endianness/word width), **Location** (hardcoded IPs), **Time** (simultaneous availability), and **Data Format** (positional byte offsets). *Syntax ≠ semantics* — JSON/Protobuf alone does not align business meaning ("account").
- **4 integration styles:** (1) *File Transfer* (bulk initial load; requires locking/naming/cleanup), (2) *Shared Database* (breaks encapsulation, deadlock/schema ripple), (3) *Remote Procedure Invocation* (encapsulates, but temporally coupled), (4) *Messaging* (5 steps: `Create -> Send (local persist) -> Deliver (store-and-forward) -> Receive -> Process`). Never disguise remote calls as local calls.
- **Unidirectional channels:** Every channel carries one direction only — request-reply always requires separate request + reply channels (sharing causes self-consumption). Provision channels declaratively via **IaC** and **disable broker auto-creation** in production so typos cannot mint orphan topics/queues.
- **Point-to-Point vs. Publish-Subscribe:**
  - *P2P:* One consumer per message (`Competing Consumers` scale horizontally). **Breaks FIFO ordering** and forbids local stateful filters (dedupers) unless key-partitioned or backed by shared atomic state.
  - *Pub-Sub:* Clones per active subscriber. Wildcards (`*`, `**`) allowed **only on subscriptions**, never publishing. **Never attach `Competing Consumers` directly to a Pub-Sub topic** (each gets duplicates!) — use Kafka Consumer Groups, Jakarta Messaging 3.1 Shared Durable Subscriptions, or a single-consumer `Message Dispatcher` (Reactor worker pool).
- **Datatype Channel homogeneity:** One schema per channel, evolving via `Format Indicator` (`Version Number` header, schema-registry foreign-key ID header, or embedded schema). Avoid exploding 1 topic per entity attribute — group under a root schema and dispatch by header.
- **Asymmetric semantics by direction:** Pub-Sub for server→client fan-out (all sessions of one user update); P2P for client→server commands (one handler executes).

## 2. Transactional Outbox, WAL CDC & Broker Boundaries
Replace cross-store XA/2PC (and trigger-push DB adapters on owned DBs) with **Transactional Outbox + Inbox**:
- **Single-TX atomicity:** Commit domain mutation + `outbox` row inside the **same local PostgreSQL ACID transaction**. On PG 18, `RETURNING OLD/NEW` CTEs capture pre/post state cleanly without triggers; `pg_notify` may serve *strictly* as a low-latency wake-up nudge (never as the durable queue — `NOTIFY` is fire-and-forget and capped at **`8,000 B`**).
- **Two relay options:**
  1. **WAL logical CDC (preferred):** Debezium / `pgoutput` delivers strictly in commit order with zero poll pressure. **Mandatory bounds:** `max_slot_wal_keep_size` + PG 18 `idle_replication_slot_timeout` (otherwise dead slots fill `pg_wal`!). Use a read-only least-privilege DB role for CDC. On PG 17+, enable `sync_replication_slots` + `failover = true` so logical slots survive physical primary failover.
  2. **`SKIP LOCKED` polling (simpler when global cross-entity order isn't needed):**
     ```sql
     WITH claimed AS (
       SELECT id FROM outbox
       WHERE status = 'PENDING' AND next_attempt_at <= now()
       ORDER BY next_attempt_at, id
       FOR UPDATE SKIP LOCKED LIMIT $1
     )
     UPDATE outbox o SET status = 'IN_FLIGHT', lease_until = now() + interval '30 seconds',
       fence_epoch = o.fence_epoch + 1
     FROM claimed c WHERE o.id = c.id
     RETURNING o.*;
     ```
     Avoid immediate high-churn row `DELETE`s — mark published and purge via retention-batched partition drops.
- **Consumer Inbox deduplication (orthogonal to business keys!):**
  ```sql
  INSERT INTO processed_events (consumer_name, message_id, processed_at)
  VALUES ($1, $2, now())
  ON CONFLICT (consumer_name, message_id) DO NOTHING; -- same TX as domain side effects
  ```
  Never overload a mutable/reusable business key (`orderNumber`) as dedup key (blocks future order amendments). Combine dedup with monotonic version preconditions (`WHERE version < $new`) for state-setting commands (`SetBalance($110)` arriving late after `$150`!).
- **Single-TX forwarding:** Any router, `Splitter`, or `Recipient List` moving critical messages must commit consume + *all* outbound sends atomically, persist a sent-recipient checkpoint log, or rely on restart-resend + `Idempotent Receiver`. **No literal transport `"exactly-once"` exists across crashes** (FLP/Two Generals) — always compose at-least-once + idempotent receiver = effectively-once *processing*.

## 3. Message Construction, Correlation, TTL & Size Limits
- **Message intents:** *Command* (P2P imperative), *Document* (state transfer; durable), *Event* (time-sensitive state change; short TTL). Push Observer = 1 msg (combined Event+Doc); Pull Observer = 3 msgs (`Event -> GetState -> Doc`, saves bandwidth).
- **`Return Address`:** Header-driven (`reply-to`, reply topic, or HTTP callback URL). **Security override:** external HTTP callback URLs MUST pass an SSRF allowlist (block RFC 1918/loopback/link-local/IMDS, pin resolved IP against DNS rebinding) and be signed with **`RFC 9421`**.
- **`Correlation Identifier` (6-tuple):** Requestor mints unique hop-invariant correlation ID carried verbatim by replier and preserved across intermediaries/taps/`Scatter-Gather` branches (never hop-local broker `MessageId`, FIFO reply order, or coarse `CustomerID`). **Entropy:** never use 31-bit non-CSPRNG ints (`System.Random`/`java.util.Random` — Birthday Paradox 50% collision at `k ≈ 54,500`, formula `k ≈ 1.1774 * 2^(b/2)`); use `SecureRandom` (`>= 128-bit` Base64URL) or UUIDv4 (`122 bits`, `k ≈ 2.7e18`). Reserve UUIDv7 strictly for non-secret DB PKs.
- **ACT memory bounds:** Every in-memory Asynchronous Completion Token callback map must enforce TTL eviction invoking timeout callbacks (else lost replies leak heap to OOM). Refactor stateful ACT callbacks into per-request process objects.
- **`Message Sequence` triplet:** `Sequence ID` + 1-based `Position ID` + (`Total Size` OR `isLast`). Must be present even on 1-chunk sequences; **incompatible with `Competing Consumers`** (pin key/single consumer, wrap in TX, or offload to `Claim Check`). Incomplete sequences time out to `Invalid Message Channel`.
- **`Message Expiration`:** Compute **`expirationTime = sentTime + timeToLive`** using **relative TTL** (immune to sender/receiver clock skew, TZ, DST). Every `Request-Reply` requestor MUST set bounded receive timeout so expired replies don't hang forever. Ephemeral reply queues (`TemporaryQueue`/exclusive auto-delete) die with their connection — never use with `Guaranteed Delivery` or crash-survivable flows.
- **Payload size ceilings & `Claim Check`:** PG `NOTIFY` **`8,000 B`**; SQS **`256 KB`**; Kafka default **`1,048,588 B`** (~1 MiB + 12 B batch header; producer `1,048,576 B`); RabbitMQ **`16 MiB`** default in 4.0+ (`128 MiB` in 3.8–3.13; hard cap `512 MiB`, recommend `< 1 MiB`). Offload larger/sensitive payloads to **S3 `Claim Check`** with a `>= 128-bit` CSPRNG opaque `<claim-key>` (never `MessageId` or SSN), SHA-256 digest, ownership/tenant check, single-use delete or short TTL, and KMS per-subject DEK if PII.
- **Session threading & ID timing:** One broker `Connection` per JVM; **one non-thread-safe `Session`/AMQP `Channel`/`KafkaConsumer` per thread/coroutine** (`KafkaProducer` *is* thread-safe). Read broker-assigned `MessageID` strictly *after* `send()`.

## 4. Routing, Transformation & Stateful Conflation
| Pattern | Cardinality | State | Key Invariant / Trap |
|---|---|---|---|
| `Content-Based Router` (CBR) | `1 -> 1` | Stateless | Unmodified forward; centralized predictive routing; use for exclusivity & confidentiality. |
| `Message Filter` | `1 -> 0..1` | Stateless* | Pub-Sub reactive filtering = **honor system** (never for confidentiality/multi-tenant AuthZ!). |
| `Selective Consumer` | endpoint | Stateless | Header predicate; leaves non-matches queued. **Never** abuse selectors as ACLs or add wildcard `default` alongside specialists. |
| `Dynamic Router` | `1 -> 1..N` | Rule DB | Persist rules across restarts; explicit conflict rule (reject / first-match / fan-out). |
| `Recipient List` | `1 -> 0..N` | Stateless* | Strip peer recipient list header; deduplicate `(predicate, dest)` set + support `unsubscribe`/lease TTL. |
| `Splitter` | `1 -> N` | Stateless | Copy parent context + unique batch `Correlation ID` (never `CustomerID` alone) + seq/total. |
| `Aggregator` | `N -> 1` | **Stateful** | Define triad: Correlation + Completeness (*Wait-for-All*, *Timeout*, *First-Best*, *Override*, *External Event*) + Algorithm (*best/reduce/collect*). Keep bounded TTL **`closedAggregates` tombstone cache**! |
| `Resequencer` | `N -> N` | **Stateful** | Consecutive seq numbers (never random ID); bounded sliding-window backpressure + missing-msg timeout/DLQ (prevents OOM). |

- **Composed routers:** *Composed Message Processor* (`Splitter -> CBR -> Aggregator`), *Scatter-Gather* (`O(max L_i)` parallel vs. `O(sum L_i)` sequential sync RPC; pre-register static reply subscriptions *before* sending so fast replies aren't dropped!), *Routing Slip* (linear itinerary, `M/2` avg hops vs. central super-router `2 * active_steps`; no dynamic branching, state lost if message lost), *Process Manager* (durable DB-backed template vs. instances; skip for trivial linear flows). Avoid monolithic **"Über-Broker"** hubs — use hierarchical/partitioned brokers and **gateway-level channel collapsing** (`per-item x per-user` → `per-user`).
- **4-layer Transformation & CDM:** Transport → Syntax → Data Types → Data Structures. `Normalizer` + `Canonical Data Model` cuts translators from `N(N-1)` to `2N` (break-even `N=3`; `N=6 -> 12` vs. `30`) at double-translation cost — scope CDM strictly to shared messaging entities. Use `Envelope Wrapper` (promote routing/correlation keys to headers), `Content Enricher`, and `Content Filter` (least privilege).
- **Stateful conflation over lossy time-filtering:** Never throttle partial-delta update streams with a time-window `Message Filter` (drops distinct updated fields!). Merge deltas per entity key in a stateful `Aggregator` and drain via a consumer-paced `Polling Consumer`.
- **Gateway & Mapper isolation:** Wrap broker SDKs behind narrow domain `Messaging Gateway` (translate vendor exceptions; provide in-memory `MockQueue` stub for deterministic unit tests); keep `Messaging Mapper` independent of domain classes.

## 5. Quarantine, Control Bus, Observability & Security
- **`Invalid Message Channel` (IMC) vs. `Dead Letter Channel` (DLC/DLQ):**
  - *DLQ* = broker-managed delivery failure (expired TTL, unconsumed selector, exceeded `maxRetries`, missing destination).
  - *IMC* = endpoint-managed parse/schema/missing-header failure. **Valid-format business errors** (e.g., row not found) are *application errors*, NOT IMC messages!
  - **Preserve lineage:** Copy original `MessageID` → `CorrelationID` *before* sending to IMC. Enforce TTL, disk bounds, alerts, and an operational `Channel Purger`/replay tool (prevents broker crash from overflowing DLQ).
- **Out-of-band `Control Bus`:** Isolate config, heartbeats, alerts, and synthetic `Test Message`s from congested data queues; apply stricter AuthZ/schema validation and tolerant-reader parsing. Batch `Smart Proxy` telemetry into periodic windowed summaries (e.g., `5 s` atomic swap-and-clear); note `Smart Proxy` must mint its *own* outbound `CorrelationID` map (two clients both sending `1` otherwise cross-leak replies!).
- **Loop breaking & tracing:** Never rely on unbounded `Message History` headers (breaches `8–64 KB` header caps). Propagate fixed-size **W3C Trace Context (`traceparent`/`tracestate`)** + bounded `origin` ID and `maxHops` TTL so bidirectional pub-sub syncs ignore self-originated echoes.
- **Active synthetic probes (`Test Message`):** Separate via CBR/`Return Address`; edge-triggered alerts (`IsOK(new) ^ IsOK(curr)`); never send high-volume `AboveNormal`-priority probes or mutate prod billing/inventory. Add statistical anomaly alerts (e.g., `> 5` consecutive declines on `< 10%` baseline catches semantically broken `creditScore=0` replies).
- **Security & GDPR hard bans:** Ban native runtime serialization (**JMS `ObjectMessage`/`java.io.Serializable`, `.NET BinaryFormatter` — CWE-502**); use data-only schemas (JSON/Protobuf/Avro + strict allowlists). Scrub PII before `Wire Tap`/`Message Store`/DLQ/IMC, enforce short TTLs, and crypto-shred encrypted `Claim Check` blobs. Keep crypto verification failures **opaque** externally (uniform `401`/`403` `RFC 9457` — no sub-step error oracle). Harden XML/XSLT (`FEATURE_SECURE_PROCESSING`).
- **Guaranteed Delivery bounds:** Reserve disk-persisted store-and-forward for durability-critical `Command`/`Document` traffic (never high-rate transient `Event`s); cap retry TTL so multi-hour receiver outages cannot fill disk to 100%.

## Temptation / Bug -> Exact Failure / Attack Trace -> Sound Fix
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Raw struct byte dump / `ObjectMessage` / `BinaryFormatter` | Little-endian `1000` decoded big-endian = `$3.89B`; crafted gadget chain achieves **RCE (CWE-502)** pre-validation. | Data-only typed schemas (JSON/Protobuf/Avro + `Format Indicator`) with strict allowlist. |
| Single queue for request & reply, or same-TX `Send`+`Receive` | Requestor consumes its own request (`Q_RPC`); uncommitted `Send` is invisible to replier → guaranteed deadlock. | Separate unidirectional req/reply queues + commit send `tx1` before receiving in `tx2`. |
| JMS `onMessage` `RuntimeException` or `Peek()`+`Receive()` | Pure JMS transacted session doesn't auto-rollback `RuntimeException` → msg lost; concurrent pop steals wrong msg (`M2`). | Explicit `try/catch` rollback + DLQ (or Kafka manual offsets / PG `DELETE ... FOR UPDATE SKIP LOCKED RETURNING *`). |
| Poison pill re-enqueued to head, or `Competing Consumers` on `Message Sequence` | Crash loop starves entire queue; 3-part sequence scatters across 3 workers → all time out and drop. | Route bad payloads to IMC/DLQ (`maxRetries`); pin sequences to 1 consumer/partition or `Claim Check`. |
| Absolute wall-clock expiration or `TemporaryQueue` w/ `Guaranteed Delivery` | 5 min clock skew drops every msg instantly; connection restart deletes temp reply queue and all buffered replies. | Relative TTL (`sentTime + TTL`) + durable named reply queue + persisted correlation + requestor timeout. |
| Self-starting `Aggregator` deletes ID at completion; unbounded `Resequencer` | Late Bank 4 reply opens phantom duplicate aggregate; missing seq `42` pins `43..10000` in RAM → OOM. | Bounded TTL `closedAggregates` tombstones; sliding-window backpressure + missing-msg timeout/DLQ. |
| Pub-Sub + `Message Filter` / `Selective Consumer` for tenant PII | Compromised subscriber drops filter or sets selector `TRUE` → reads every tenant's confidential data. | Broker-enforced per-channel ACLs, central CBR, or controlled `Recipient List` stripping peer headers. |
| Predictable 31-bit `Random` correlation/claim key or `orderNumber` dedup | 50% collision at `k ≈ 54,500`; LCG state recovered → hijack `Claim Check`; `UNIQUE(orderNumber)` blocks amendments. | `>= 128-bit` `SecureRandom`/UUIDv4 opaque keys; dedup on dedicated `message_id` separate from business key. |
| `Smart Proxy` reuses client `CorrelationId` or unkeyed `Wire Tap` join | Clients `C1` and `C2` both send `1` → `C2`'s reply leaks to `C1`; broker mints new `MessageID` on tap breaking join. | Proxy allocates unique outbound key mapping `(origAddr, origCorrId)`; correlate hops via app `CorrelationID` + `traceparent`. |
| Bidirectional pub-sub DB sync without `origin` / `Message History` | `A` emits `AddressChanged(from=A)` → consumes own event → DB trigger re-emits → infinite feedback storm. | Stamp `origin` ID + bounded `maxHops`; discard self-originated echoes. |
| Unbounded `Guaranteed Delivery` / unmonitored DLQ / test queue residue | Outage fills producer disk 100%; expired burst overflows DLQ crashing broker; stale reply answers new test run. | Relative TTLs + disk/DLQ caps + alerts + `Channel Purger` in CI test setup/teardown. |
| Time-window `Message Filter` on bond partial updates | Accepts `M1(bidPrice)`, drops `M2(askSize)` & `M3(yield)` arriving `< 1 ms` later → silent divergence. | Stateful per-key `Aggregator` conflation + consumer-paced `Polling Consumer`. |

## Concrete Modern Stack Mapping
- **Kafka:** `KafkaProducer` thread-safe; `KafkaConsumer` single-threaded, `enable.auto.commit=false`, Consumer Groups, default `1 MiB` (`message.max.bytes=1048588`). **RabbitMQ:** 1 `Channel`/thread, manual `basicAck`/`basicNack`, DLX, Raft Quorum Queues, 4.0 default `16 MiB`. **PostgreSQL 14–18:** `outbox` + `pgoutput` (`max_slot_wal_keep_size` + PG 18 `idle_replication_slot_timeout`) or `FOR UPDATE SKIP LOCKED` + `inbox_dedup` (`ON CONFLICT DO NOTHING`) + TTL purge. **Integration testing:** Ephemeral isolated queues or `Channel Purger` + real Testcontainers (never prod shared persistent queues).
