# Tactical DDD, Aggregates, Event Sourcing, CQRS & Event Contracts

## 1. Tactical Pattern Selection & Reverse Verification
Pick the **simplest** pattern justified by real business-rule complexity, then cross-check against strategic subdomain classification. If the required pattern contradicts the assumed subdomain type, you either uncovered a hidden Core capability or introduced accidental complexity into Supporting logic.

| Logic / Data Profile | Subdomain Fit | Tactical Pattern | App Architecture | Testing Shape | Primary Test Focus |
|---|---|---|---|---|---|
| Monetary ledger, legal audit, deep behavioral analytics | Core | **Event-Sourced Domain Model** | **CQRS** + Ports & Adapters | **Testing Pyramid** | Pure event-fold & command invariant unit tests + real-PG Event Store tests |
| Complex entangled invariants & state machines | Core | **Domain Model** | **Ports & Adapters (DIP)** | **Testing Pyramid** | Pure aggregate/VO unit tests + targeted real-PG integration tests |
| Simple rules + complex relational/ORM graphs | Supporting | **Active Record** | **Layered** (+ Service layer) | **Testing Diamond** | Integration-heavy tests across service + real-PG data layer |
| Simple procedural / ETL / flat records | Supporting / Generic | **Transaction Script** | Minimal 3-layer Layered | **Reversed Pyramid** | E2E workflow tests verifying atomic DB effects |

- **Layers vs. Tiers:** *Layers* share one deployment lifecycle inside a process; *Tiers* are physically separated infra nodes (browser, proxy, app, DB).
- **Ports & Adapters (Hexagonal) + Thin I/O Gateway:** Inner domain/application core defines inbound/outbound port interfaces; outer infrastructure adapters (Ktor HTTP, Exposed/PostgreSQL, Valkey, S3, broker) depend inward via DIP. Keep out-of-process I/O behind owned gateway interfaces and domain logic as a **Functional Core, Imperative Shell** (pure deterministic transitions, zero DB/ORM/framework imports).
- **Architectural slicing:** Mix tactical patterns vertically *within* one BC — never force ES+CQRS onto a Supporting CRUD module inside a Core BC.
- **DB testing parity:** Always run DB integration tests (Pyramid base and Diamond middle) against pinned-major real **PostgreSQL Testcontainers** — never H2 or SQLite substitutes.

## 2. Value Objects, Entities, Aggregates & Domain Services
- **Degrees of freedom:** Predictability drops as independent mutable state variables grow. Value Objects and Aggregates collapse degrees of freedom by constraining derived/dependent state inside strict invariants.
- **Value Object (VO) rules:** Immutable, **zero surrogate ID**, structural value equality/hashing, self-validating `init` invariants, encapsulates unit math. Never use `Double`/`Float` for money (`BigDecimal` or integer minor-unit `Long` + `Currency`). Never persist, shard, or transmit process-randomized `hashCode()`/`GetHashCode()` (DoS-randomized per process in modern runtimes) — use canonical/cryptographic keys externally.
- **Entities live only inside Aggregates:** Explicit immutable ID (`OrderId`), mutable lifecycle controlled solely by the **Aggregate Root**.
- **Aggregate Root & Single-Transaction Rule:**
  - External callers may read state, never mutate fields or child collections directly.
  - **Mutate strictly ONE aggregate instance per DB transaction.** Needing multi-aggregate atomic commits proves the boundary is drawn wrong (never abuse Sagas to split strongly consistent invariants across aggregates).
  - Size aggregates **as small as possible** — include only data that *must* be strongly consistent together; reference external aggregates strictly by typed ID (`UserId`, `ProductId`).
- **Stateless Domain Services:** Perform calculations spanning multiple aggregates or reference policies — never a backdoor to mutate two aggregates in one transaction.
- **Implicit Distributed Transaction Law:** Even a single-table, `void`-returning `UPDATE users SET visits = visits + 1 WHERE user_id = $1` over HTTP/RPC spans two state holders (DB + caller progress). Timeout after commit causes retry → double-increment. Enforce target state, CAS optimistic version check, or atomic `<idempotency-key>` persistence (`RFC 9110`).
- **Optimistic concurrency SQL (PG 14–18):** Always bind parameters (never unbound column names):
  ```sql
  UPDATE accounts
  SET balance_minor = $3, agg_version = agg_version + 1
  WHERE id = $1 AND agg_version = $2
  RETURNING agg_version; -- 0 rows => conflict -> HTTP 409/412 (ETag/If-Match)
  ```
- **Safe brownfield refactoring order:** `Transaction Script/Active Record -> privatize setters + Value Objects -> state-based Aggregates -> (only if justified) Event Sourcing`. Never jump directly from Active Record to Event Sourcing before transaction boundaries stabilize.

## 3. Event Sourcing (ES) & Command Sourcing Mechanics
Persist an immutable append-only sequence of past-tense **Domain Events** instead of overwriting current state; rehydrate by folding events sequentially before evaluating commands.
- **Uniform 1-based stream versioning (eliminate off-by-one bugs):** Empty stream = `0`; first event = `1`; `N` events = `version N`; snapshot replay = `snapshot@V + SELECT ... WHERE version > V`. Never mix 0-based and 1-based numbering.
- **Minimal PostgreSQL Event Store schema:**
  ```sql
  CREATE TABLE events (
      stream_id   text        NOT NULL,
      version     bigint      NOT NULL CHECK (version >= 1),
      event_type  text        NOT NULL,
      payload     jsonb       NOT NULL,
      metadata    jsonb       NOT NULL, -- event-id, correlation-id, traceparent, schema-version
      created_at  timestamptz NOT NULL DEFAULT now(),
      PRIMARY KEY (stream_id, version)
  );
  ```
  - **Sharding key:** Partition/shard strictly by `stream_id` (`aggregateId`) so one aggregate's history co-locates on one shard.
  - **Optimistic append:** Insert `expectedVersion + 1..k`; PK violation (`23505`) = concurrent write conflict (reload, inspect whether conflicting event actually invalidates command, retry or reject).
- **Compile-time exhaustive dispatch (never `dynamic`):** In Kotlin, model events as `sealed interface` hierarchies and fold via exhaustive `when (event)` expressions — missing handlers become compile errors, not runtime crashes. Watch non-mutating collection APIs (capture returned lists from `events + newEvent` rather than discarding return values).
- **Snapshot heuristic:** Typical streams hold `< 100` events; rehydration cost commonly bites past `~10,000+` events (workload-dependent). Add async versioned Snapshot caches (`snapshots(stream_id, version, state jsonb)`) *only after benchmarking* stream lengths and `p99` command latency. For financial/audit systems, archive daily immutable snapshots in object storage.
- **Command Sourcing & "record exactly what you receive":** Journal inbound commands before validation/execution if full deterministic replay of inputs is required; record raw whole facts (or explicit deltas) without enriching on the write path so replay stays deterministic.
- **GDPR Art. 17 erasure compatibility:** Immutable event streams must **never** hold raw erasable PII without hardened **Forgettable Payload** AEAD crypto-shredding (see `data-lifecycle-erasure-and-compliance.md`).
- **Consensus minimization:** Under replicated deterministic state machines, only the immutable **event log** requires consensus ordering — commands may be non-deterministic and state/snapshots are deterministically derivable.

## 4. CQRS & Commit-Order Projection Safety
Separate one strongly consistent **Command Execution Model** (optimistic concurrency) from `0..N` read-only, polyglot, wipeable/rebuildable **Read Models (Projections)**.
- **Command return rule:** Commands *can and should* return status, diagnostics (`RFC 9457` Problem Details), new `version`/`ETag`, or resulting ID/state to avoid extra round trips — **strictly sourced from the strongly consistent command model**, never from eventually consistent projections.
- **Projection reliability ladder:** Start with **synchronous catch-up projections** (commit-ordered polling/subscription against the OLTP store, resettable to checkpoint `0` and rebuildable). Move to async broker-driven projections only when scaling demands it (accepting duplicate/out-of-order/rebuild complexity).
- **Commit-order checkpoint skipping bug (CRITICAL):** Pre-commit sequences (`BIGSERIAL`/`IDENTITY`), wall-clock `Instant.now()`, and SQL Server `@@DBTS`/`rowversion` allocate *before commit*. Querying `WHERE seq > $lastSeen` permanently skips a slower transaction whose smaller ID commits after a faster transaction with a larger ID!
  - **PostgreSQL 14–18 sound fixes:**
    1. **Logical replication (`pgoutput`):** Delivers changes strictly in **WAL LSN commit order** (bound disk growth with `max_slot_wal_keep_size` + PG 18 `idle_replication_slot_timeout`).
    2. **Snapshot-horizon-gated polling:** Use `xid8` + `pg_snapshot_xmin(pg_current_snapshot())` so polls never advance past any in-flight transaction.
    3. **Status-based work queue:** `FOR UPDATE SKIP LOCKED` when strict global cross-aggregate commit order is unnecessary (keep per-aggregate `version` checks).
    4. *(SQL Server equivalent: bound strictly below `MIN_ACTIVE_ROWVERSION()`, never `@@DBTS`.)*
- **DB credential separation for CQRS:** Use distinct least-privilege DB roles for live request handling vs. background projection/cleanup workers.

## 5. Event-Driven Architecture (EDA) vs. Event Sourcing & 3 Event Types
**EDA** = asynchronous *inter-service* communication. **ES** = *intra-service* aggregate persistence. Events are immutable past-tense facts (cannot be rejected, only compensated by **Commands**, which *can* be rejected).

| Event Type | Payload Contents | When to Use | Risk / Guardrail |
|---|---|---|---|
| **Event Notification** | Minimal IDs + callback `link` | **Security forbids PII on shared bus** (forces subscriber re-authZ on fetch) OR freshness demands reading latest committed state (optionally locked). | Callback storm (`N` subscribers hitting origin `GET /id`) — cache or throttle carefully. |
| **ECST (Event-Carried State Transfer)** | Full snapshot or delta + monotonic `version` | Eventual consistency acceptable; subscribers need autonomous local read caches surviving upstream outages or multi-source joins. | Larger payloads; PII exposure if unfiltered; must tolerate out-of-order versions (`WHERE version < $new`). |
| **Domain Event** | Rich internal occurrence | **Keep internal ES events PRIVATE.** Publish explicit versioned *public* events only inside OHS Published Language. | Sharing internal ES events couples consumers functionally, structurally, and temporally. |

- **Canonical CloudEvents 1.0.2 + W3C envelope:** `specversion`, `id` (`event-id`), `source`, `type` (past tense, e.g., `order-confirmed`), `time`, `subject` (`aggregate-id`), `correlation-id`, `traceparent`/`tracestate`, `schema-version`, `data` (`payload`).
- **Temporal coupling ban:** Never use `sleep 5m` waiting for another consumer to finish projecting; emit an explicit completion event so downstream consumers trigger causally.
- **Saga vs. Process Manager:** *Saga* reacts implicitly via linear event→command rules + compensation; *Process Manager* is an explicit durable stateful entity with its own ID orchestrating branching workflows (emitting `CommandIssuedEvent`s via Outbox).

## 6. Object-Relational Impedance Mismatch, Relational Hygiene & `pgvector`
- **Avoid the "First Great Blunder" (OO class ≠ relvar):** Types define the vocabulary of values; relations assert sets of true propositions/facts. Strict 1:1 entity-DAO layering forces app-side nested-loop joins, scatters duplicated rules across services, and blocks set-based SQL. Split **database logic** (set-based joins, indexable filters, aggregates) from **business logic** (workflow decisions, policy, formatting) behind an explicit transfer contract.
- **Normalize to >= 4NF/BCNF before measured denormalization:** `> 20%` of 3NF schemas violate 4NF by bundling independent M:N relations. Reject **EAV** (Inner-Platform Effect) and **Polymorphic Associations** — use STI, CTI (+ `(id, subtype)` composite FK exclusivity), reverse per-parent join tables, or a **normalized relational core + `extra jsonb`** column for volatile attributes (promoting hot fields to typed columns for 10–100× faster analytics).
- **Point-in-time facts:** Store historical association facts (e.g., purchase price after discounts) directly on the association row — never join back to mutable catalog prices.
- **Multi-hierarchy mismatch:** Document/JSON stores break when entities belong to overlapping hierarchies (e.g., flights vs. bookings), forcing duplication and brittle cascade rebuilds.
- **Transactional embeddings (`pgvector`):** Keep vector embeddings inside PostgreSQL alongside relational metadata for full MVCC/ACID/replication (zero dual-write drift vs. standalone vector DBs). Default to **HNSW** (`ef_search >= LIMIT`), pin **one embedding model per column**, match operator to opclass (`<=>`/`vector_cosine_ops` or normalized `<#>`/`vector_ip_ops`), measure recall vs. exact scans, and fuse semantic + lexical (`pg_trgm` or FTS `ts_rank`) with **Reciprocal Rank Fusion (`k = 60`)**.

## Temptation / Bug -> Exact Failure / Attack Trace -> Sound Fix
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Single-table `UPDATE visits = visits + 1` over HTTP | DB commits `5->6`, response drops → client retries → DB commits `6->7` (+2 for 1 visit). | Target state, CAS `WHERE visits = $2` (`affectedRows == 1`), or atomic `<idempotency-key>`. |
| Unwrapped `agent.ActiveTickets++`, `ticket.Save()`, `alerts.Send()` | Crash after `ticket.Save()` before alert → retry creates duplicate ticket and skewed counter. | Single local ACID TX for DB rows + `outbox` row for alert + idempotency key. |
| Surrogate PK `color_id` on `Color(r,g,b)` Value Object | Concurrent inserts mint IDs `1` and `2`; equality checks `1 != 2` → duplicate reds bypass uniqueness. | Immutable Kotlin `data class Color(val r: Int, val g: Int, val b: Int)` with natural composite constraint. |
| Separate `Ticket` & `Message` aggregates synced async for SLA rule | Agent reads last message at 49% SLA; async ack lags → escalation job sees `unread > 0` at 50% and reassigns active ticket. | Co-locate `Message` inside `Ticket` aggregate under one optimistic `agg_version` TX. |
| Sync CQRS projection polling `WHERE id > $lastId` (`BIGSERIAL`) | Tx A gets `10` (stalls), Tx B gets `11` (commits) → poll advances cursor to `11` → Tx A commits and is **permanently skipped**. | `pgoutput` logical replication (commit-order LSN), `xid8` + `pg_snapshot_xmin()`, or `SKIP LOCKED`. |
| Returning CQRS projection state from `POST /orders` | Command commits; client receives `201` reading lagging replica/projection → sees missing or stale order, retries blindly. | Return state/`version`/`ETag` strictly from the strongly consistent command model. |
| Publishing internal ES events directly to 3 downstream BCs | Producer renames internal field → all 3 projections crash; 3 teams duplicate flattening logic; `Reporting` uses `sleep 5m`. | Keep ES events private; publish OHS ECST + causal completion Event Notification. |
| 0-based `version=0` mixed with "version 5 = 5 events" | Off-by-one: `version=5` actually folds 6 events; snapshot `> 5` skips event 5 or double-applies it. | Enforce 1-based everywhere: empty=`0`, first=`1`, `N` events=`N`, replay `WHERE version > snap.version`. |
| Runtime `((dynamic)state).Apply((dynamic)e)` & ignored `.Append()` | Missing handler throws in prod; ignored immutable append return value silently drops emitted domain events. | Kotlin `sealed interface` + exhaustive `when`; capture immutable `events = events + event`. |
| Direct `db.insert(order)` + `broker.publish(event)` | DB rolls back after `publish()` → phantom event; OR crash after commit before `publish()` → permanent lost event. | Commit state + `outbox` row atomically in the same PostgreSQL transaction. |

## Concrete Kotlin / Ktor / Exposed Anchors
```kotlin
@JvmInline value class MoneyMinor private constructor(val minorUnits: Long) {
    operator fun plus(other: MoneyMinor) = MoneyMinor(Math.addExact(minorUnits, other.minorUnits))
    companion object {
        fun of(minorUnits: Long): MoneyMinor {
            require(minorUnits >= 0L) { "Negative amount not allowed" }
            return MoneyMinor(minorUnits)
        }
    }
}
sealed interface OrderEvent {
    val version: Long
    data class Placed(override val version: Long, val total: MoneyMinor) : OrderEvent
    data class Confirmed(override val version: Long) : OrderEvent
}
fun OrderState.apply(event: OrderEvent): OrderState = when (event) {
    is OrderEvent.Placed -> copy(version = event.version, total = event.total, status = OrderStatus.PLACED)
    is OrderEvent.Confirmed -> copy(version = event.version, status = OrderStatus.CONFIRMED)
}
```
- **HTTP mapping:** `RFC 9457` `application/problem+json` on invariant violations; `409 Conflict` / `412 Precondition Failed` (`ETag`/`If-Match`) on optimistic version mismatch; `202 Accepted` LRO for async workflows.
