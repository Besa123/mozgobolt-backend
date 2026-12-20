---
name: backend-architecture-and-distributed
description: >-
  Design, implement, and audit backend architecture, DDD, messaging, sagas, consensus, clocks/fencing,
  isolation, jobs, GDPR erasure, and evolution on Kotlin/JVM, Ktor, Exposed, PostgreSQL 14-18, Valkey,
  S3, and SSE. Use for bounded contexts, outbox, CDC, TCC, Raft/Paxos/EPaxos, quorums, SSI, SKIP
  LOCKED, backfills, crypto-shredding, Data Mesh, or Konsist. Not for PG VACUUM
  (postgres-internals-and-ops), SQL tuning (postgres-sql-and-query-craft), Kafka internals
  (event-streaming-and-kafka), or JWT/KMS (backend-security).
---

# Backend Architecture & Distributed Systems Correctness

Principal-level architecture, domain boundaries, messaging, sagas/TCC, consensus, clocks/fencing, isolation, jobs, GDPR erasure, and evolution on Kotlin/JVM, Ktor, Exposed, PostgreSQL 14–18, Valkey, S3, SSE, and Docker/Linux.

## Activate When
- **Boundaries & DDD:** Subdomains, Ubiquitous Language, EventStorming, Bounded Contexts, Context Maps, Conway's Law, modular monolith vs. services, granularity, DB splitting, aggregates, value objects, ES/CQRS.
- **Messaging, sagas & consensus:** EIP routing, transactional outbox, `pgoutput` CDC, Claim Check, DLQs, idempotency, 8-saga matrix, TCC, 2PC hazards, CAP/PACELC, Raft/Paxos/EPaxos/ZAB/PBFT, quorums, CRDTs, anti-entropy.
- **Concurrency, time & jobs:** Monotonic vs. wall clocks, Lamport/Vector/HLC, φ-accrual/SWIM, leases + fencing, MVCC/RC/RR/SSI, write skew, phantoms, `SKIP LOCKED`, `ON CONFLICT`/`MERGE`, HTTP/2 races, cron/backfills, multi-tenancy, polyglot stores, email/SSE.
- **Lifecycle, evolution & runtime:** GDPR Art. 17 erasure, AEAD crypto-shredding, legal holds, partition TTL, DR, OpenAPI 3.1/CloudEvents/AsyncAPI, expand-contract, CDCs, ArchUnit/Konsist, Data Mesh, trust-boundary security/PbD, static stability, OTel wide events.

Sibling boundaries: `postgres-internals-and-ops` (WAL/VACUUM/HA), `postgres-sql-and-query-craft` (SQL/EXPLAIN), `event-streaming-and-kafka` (Kafka internals/windowing), `geospatial-telemetry-and-fanout` (GPS/PostGIS/H3), `api-and-protocol-design` (HTTP/REST), `network-and-transport-protocols` (L2–L7), `backend-security` (crypto/JWT/OAuth2), `privacy-and-human-factors` (PbD), `threat-modeling-and-assurance` (DFDs/SDR), `scaling-infra-and-resilience` (CoDel/GCRA), `observability-and-sre` (SLOs/on-call), `backend-verification-and-delivery` (CI/rollouts), `testing-craft`, `design-by-contract`, `code-craft`, `safe-refactoring`.

## Tie-Breaker Order
1. **Unconditional Safety & Data Integrity > Latency/Availability.** Never corrupt state, lose acked writes, or violate erasure/invariants for speed.
2. **Simplicity & Cohesion > Premature Distribution.** Exhaust modular-monolith slices, single-DB ACID, and simple scaling before cross-service sagas/sharding.
3. **Explicit Contracts & Authoritative Enforcement > Assumptions.** Enforce invariants, fencing, idempotency, and authZ at owning storage/services—not clients or wall clocks.
4. **Measured Trade-Offs & Reversible Evolution > Dogma.** Use ADRs, MECE comparisons, fitness functions, expand-contract rollouts, and MTTR alongside MTBF.

## Pre-Work Algorithm
### Mode A: Design / Implement
1. **State invariants & model:** Separate **Safety** (unconditional) from **Liveness** (conditional) and **Integrity** from **Timeliness** under crash-recovery + partial synchrony.
2. **Open ONLY matching reference(s)** from the Routing Table; never load all files for a narrow task.
3. **Enforce & prove under failure:** Put uniqueness, fencing, idempotency, and isolation in the authoritative store; test interleavings, retries, timeouts, crashes, and stale tokens on real PostgreSQL Testcontainers (not H2/SQLite).

### Mode B: Audit / Review
1. **Trace real boundaries:** DB TXs, cross-service/broker calls, caches, clocks/leases, retries, queues, PII archives, and schema edges.
2. **Report concrete defects only:** `(Violated Invariant, Exact Failure/Attack Trace, Root Cause, Sound Fix + Verification Test)` — skip controls already closing the path.

## Binary Gates (Must Pass)
- [ ] **Strategic Boundaries:** `Core`/`Generic`/`Supporting` classified; `1 BC : 1 Team`; Deep Services; no shared mutable cross-BC tables; Context Maps & ADRs in Git; `C_a/C_e/A/I/D` audited pre-split; `∑(pool × max_instances) < max_connections`.
- [ ] **Tactical & Events:** Pattern matches complexity (`TS`/`AR`/`DM`/`ES`); immutable VOs (no surrogate ID, minor-unit/`BigDecimal` money); 1 aggregate mutated/TX; 1-based ES versioning + `sealed interface` `when`; internal ES private; commands return command state only.
- [ ] **Outbox & Messaging:** Atomic state + `outbox`, relayed via `pgoutput` (bounded slot) or `SKIP LOCKED`; `processed_events` dedup on orthogonal `message_id`; unidirectional IaC channels (auto-create off), DLQ/IMC + `Channel Purger`; `>= 128-bit` CSPRNG correlation/claim keys; relative TTLs; SSRF-safe signed callbacks.
- [ ] **Sagas & TCC:** No cross-service 2PC/XA (PG `max_prepared_transactions=0`); FSM (`compensatable`/`pivot`/`retriable`) + durable checkpoints + idempotent `T_i`/`C_i` + empty-comp/Cancel-before-Try tombstones; TCC debit-first Try; semantic locks.
- [ ] **Consensus, Clocks & Fencing:** Majority quorum (`2f+1` voting nodes, `ReadIndex`, Pre-Vote, Fig. 8); `R+W>N` paired w/ blocking repair or consensus; monotonic clocks for durations; TTL leases + server-checked fencing tokens/CAS; post-MAC replay updates.
- [ ] **Isolation & Races:** Explicit isolation (`SERIALIZABLE` on 100% of interacting txns + `40001` retry, never Hot Standby); `UNIQUE`/`EXCLUDE`/guard rows; sorted PK locks; atomic `Idempotency-Key` (`201`/`409`/`422`) & monotonic `ETag`/`If-Match` (`412`); `ON CONFLICT` upserts; HTTP/2 `<1 ms` races closed atomically.
- [ ] **Jobs & Lifecycle:** `Job`/`Execution` split; `SKIP LOCKED` + lease fencing + jitter; keyset-checkpoint backfills; non-destructive parallel runs; GDPR Art. 17 via AEAD crypto-shredding (DEKs outside backups/WAL), downstream tombstones, `Art. 17(3)(b)/(e)` holds, nullable `removed_at`, partition-drop TTL, canary erasure tests; isolated immutable backups + restore drills.
- [ ] **Contracts & Runtime:** OpenAPI 3.1/AsyncAPI 3.0/CloudEvents 1.0.2 + W3C `traceparent`; Pact CDCs + `oasdiff`/`buf breaking`; 3/5-phase expand-contract; ArchUnit/Konsist + SBOM/CVE CI; DPQ watermark/offset/heartbeat gates; downstream authZ; static stability + 50% panic floor + 1-layer jittered retries + finite timeouts; wide events + SLO burn-rate alerts; SSE conflation/disconnect.

## Hard NEVER Guards
- **NEVER** buy/outsource/`Separate Ways` a Core subdomain, custom-build Generic auth/crypto, share mutable cross-BC tables, or co-own 1 BC across teams.
- **NEVER** split one coherent use case/aggregate across services/teams/stored procs, embed domain logic in gateways/ESBs/sidecars, or share domain JARs/`LATEST` deps.
- **NEVER** dual-write DB + broker/cache/search, advance CQRS checkpoints via pre-commit sequences/`@@DBTS`, return projection reads from commands, or expose internal ES streams.
- **NEVER** run cross-service 2PC/XA, 3PC over WAN, `Horror Story(aac)` sagas, TCC credit-first Try, or leave orphaned PG `PREPARE TRANSACTION` rows.
- **NEVER** use wall clocks/naive LWW for ordering or leases, non-quorum elections (Bully/Ring), leader reads without `ReadIndex`, or sloppy quorums/`ANY` as linearizable.
- **NEVER** assume TCP gives app exactly-once, retry `4xx`/multiple hops/un-jittered loops, or leave outbound/pool-wait timeouts infinite.
- **NEVER** trust `REPEATABLE READ` (SI) against write skew, mix `SERIALIZABLE` with `RC`/`RR`, run `SERIALIZABLE` on Hot Standby, lock `FOR UPDATE` without mutating, or use unguarded `MERGE`.
- **NEVER** use `DROP_OLDEST` on terminal/delete events, `Competing Consumers` on pub-sub, selectors as AuthZ, bidirectional req/reply queues, same-TX req/reply, `ObjectMessage`/`BinaryFormatter` (CWE-502), 31-bit PRNG keys, or unvalidated callbacks.
- **NEVER** store raw erasable PII in immutable logs/backups/DLQs/TSDB labels without crypto-shredding + TTL, use `0` deletion sentinels, purge real prod PII in tests, reversibly encrypt passwords (always Argon2id), or fail auth limiters open.
- **NEVER** skip health-check panic floors, rely on caches for origin capacity, skip upgrade-downgrade tests, commit `<opaque-token>`/`<user-password>` literals, or blame "human error."

## Routing Table (Open Only What Applies)
| Task / Boundary | Reference |
|---|---|
| Subdomains, UL, EventStorming, BCs, Context Maps, Conway, decomposition, `C_a/C_e/A/I/D`, DB split, UI/repos | [strategic-ddd-and-bounded-contexts.md](./references/strategic-ddd-and-bounded-contexts.md) |
| Tactical tree, VOs, Aggregates, ES 1-based versioning, `sealed` dispatch, CQRS checkpoints, EDA, ORIM, `pgvector` | [tactical-ddd-aggregates-and-events.md](./references/tactical-ddd-aggregates-and-events.md) |
| EIP channels/routers, Claim Check, DLQ/IMC, CSPRNG correlation, Outbox, `pgoutput` CDC, Inbox, Control Bus | [messaging-patterns-and-outbox.md](./references/messaging-patterns-and-outbox.md) |
| 8-saga matrix, orch vs. chor, FSM, pivot/retriable, semantic locks, TCC, empty-comp/Cancel-before-Try, 2PC/3PC | [sagas-tcc-and-durable-workflows.md](./references/sagas-tcc-and-durable-workflows.md) |
| FLP, Raft/Paxos/EPaxos/Flexible/Fast/ZAB/PBFT, CRAQ, CAP/PACELC, CRDTs, quorums, anti-entropy, NewSQL, PG HA | [consensus-replication-and-quorums.md](./references/consensus-replication-and-quorums.md) |
| Monotonic vs. wall clocks, Lamport/Vector/HLC, φ-accrual, SWIM/FUSE, leases + fencing, epochs, replay windows | [clocks-leases-fencing-and-failure-detection.md](./references/clocks-leases-fencing-and-failure-detection.md) |
| 2PL/OCC/TO/Thomas Write, ABA, MVCC/RC/RR/SSI, write skew/phantoms, `EXCLUDE`, lock order, `ON CONFLICT`, RIFL | [transactions-isolation-and-concurrency.md](./references/transactions-isolation-and-concurrency.md) |
| `Job`/`Execution`, `SKIP LOCKED`, hot counters, multitenancy, shuffle sharding, backfills, polyglot, email/SSE | [background-jobs-backfills-and-multitenancy.md](./references/background-jobs-backfills-and-multitenancy.md) |
| GDPR Art. 17, legal holds, crypto-shredding, tombstones, partition TTL, DR/backups, DPF, PCI, account naming | [data-lifecycle-erasure-and-compliance.md](./references/data-lifecycle-erasure-and-compliance.md) |
| Contracts, OpenAPI 3.1/CloudEvents, stamp coupling, Hyrum's Law, CDCs, expand-contract, Konsist, Data Mesh, ADR | [contracts-evolution-and-architecture-fitness.md](./references/contracts-evolution-and-architecture-fitness.md) |
| Token boundaries, Zero Trust/Confused Deputy, Reference Monitor, economics, BMA/SoD, PbD 7-step, seam reviews | [security-privacy-and-seam-boundaries.md](./references/security-privacy-and-seam-boundaries.md) |
| Control/data plane, static stability, caching, L4/L7/mesh/TLS/DNS, timeouts/retries/GCRA, OTel/SLOs, CI/CD | [runtime-resilience-scaling-and-observability.md](./references/runtime-resilience-scaling-and-observability.md) |
