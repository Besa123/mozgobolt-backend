# Datastore Evaluation & SRE Field Guide

Imperative criteria for choosing, vetting, and operating a datastore against reliability targets on a Kotlin/JVM, Ktor, Exposed, PostgreSQL 18, Valkey/Redis backend. A datastore is data storage plus the software and structures that store, modify, and access it at nontrivial volume and concurrency; every attractive feature carries a caveat, and no ORM/serverless abstraction removes the team's duty to understand the store's semantics before it reaches the critical path.

## Evaluate conceptual and internal attributes separately

- **Conceptual attributes shape application logic** (data model, transaction structure, ACID/BASE). **Internal attributes shape long-term operations** (storage engine, distributed consistency/availability, latency) and are often hidden behind black boxes or marketing claims — prove them, do not trust labels.
- **Four data-model families** and their consequences: relational (unique keys + constraints + normalization; broad coordination cost on change), key–value (opaque keyed blobs; no schema enforcement, no cross-object mappings), document (key–value with structural metadata; denormalized views bloat and drift), graph/navigational (relationships as first-class data; graph-shaped queries fast, tabular queries slow).
- **Transaction guarantees are a named contract, not a universal fact.** Atomicity = all-or-nothing. ACID consistency = application-defined validity (constraints/triggers), not CAP consistency. Isolation = a serial-equivalent final state; weaker levels trade correctness for concurrency. Durability = a committed write survives power loss/crash only if every lower layer honors the flush.
- **Never trust an isolation-level name across engines.** READ COMMITTED still allows nonrepeatable reads; repeatable-read snapshot isolation still permits write skew; SERIALIZABLE needs range locks or serial-snapshot-isolation; implementations and defaults differ (and a DBMS may run stronger than requested). Map each workload to the anomalies it can tolerate and test the actual engine.
- **Verify durability at every layer.** A `COMMIT` is durable only if the hardware/filesystem/OS/engine all honor flush; disk-sector writes are not guaranteed atomic through every abstraction. Relax durability deliberately and per-workload, never implicitly.

## Distributed semantics (evaluation questions, not marketing)

- **CAP is a trade-off model, not a CP/AP label.** A networked shared-data system can have at most two of consistency, availability, and partition tolerance; each is a continuum and implementations are partial. CAP consistency is linearizability (operations in real-time order appear as they occur), not ACID validity.
- **Outside a partition, deliver consistency and availability together; during a partition, choose explicitly.** Preserving consistency requires making one side unavailable; accepting writes on both sides risks split brain. Define the conflict/recovery policy before the partition, not after.
- **State the yield-vs-harvest trade-off.** Yield = can you get an answer; harvest = completeness of the dataset. Under node loss, decide whether to serve a reduced dataset (drop harvest to keep yield) or add replicas across more availability zones to keep harvest near 100%.
- **Quorums are an overlap condition, not "whatever responds".** With N nodes, R read and W write responses, `R + W > N` is required for at least one read node to overlap the latest write. A sloppy quorum (accepting writes on non-designated nodes) is eventually consistent, not a strict quorum.
- **Replication mode is a deliberate RPO/latency trade-off.** Asynchronous favors latency and can lose committed writes at failover; synchronous favors durability and adds write latency; semi-synchronous guarantees a bounded promotion candidate but not consistent reads from every replica. Never describe asynchronous replication as zero-data-loss.
- **Conflict resolution:** Last-write-wins is unsafe for read-modify-write state under partition (one acknowledged update disappears, and wall clocks can disagree). Prefer disjoint ownership/key routing, mergeable CRDTs, or versioned custom resolution; verify convergence with fault-injection tests, not documentation.

## Gate every datastore before it reaches production

- **Prove the actual behavior before adoption** — isolation, durability, replication, and partition semantics — with adversarial/benchmark tests; do not rely on feature labels, vendor docs, or defaults.
- **Govern flexible schemas.** JSON/document fields make new attributes too easy to introduce; document and validate them, or enforce outside the store. A schema that does not self-govern is an integrity risk.
- **Inspect the access layer.** ORMs can hide long transactions, multiply queries, and bind optimization table-wide; DAO/DAL trade verbosity for control. Share schema/access understanding across teams.
- **Account for every data-ecosystem component in the blast radius** — proxies, event/message systems, caches, and read models each carry availability, integrity, and consistency obligations. A proxy is a new failure point unless it is itself tolerant; a cache is not free and its failure cannot be assumed absorbable by persistence; an event bus is not lossless or exactly-once without explicit audit copies and idempotent/deduplicating consumers.
- **Publish explicit support tiers.** Tier 1 = tested in production, highest SLOs, fast (≈15 min) escalation; Tier 2 = tested in production on non-critical services, reduced SLOs, slower (≈30 min) escalation; Tier 3 = not production-tested, best-effort, no SLO guarantee, fully supported by the owning team. Never let Tier 3 storage inherit Tier 1 expectations.

## Measure datastore reliability as a shared program

- **Involve the datastore specialist at design, not at late review.** A datastore decision is nearly irreversible by production; a late checklist cannot undo it. Vet datastores before adoption via an approved self-service catalog or published evaluations/trade-offs.
- **Report effectiveness with concrete metrics, not activity:** datastore adoption vs approved templates, pairing/embedding hours, migrations owned vs reviewed, migration success/failure and impact, config-managed/orchestrated component counts, provisioning success/failure, non-specialist on-call shifts and incidents and their MTTR, and escalations.
- **Make reliability changes measurable.** Define a success metric and a baseline before each change; analyze afterward skeptically (plan-do-check-act) tied to SLOs. If observability, SLO discipline, or analysis process is missing, build those foundations first.
- **Treat data integrity and recoverability as shared engineering responsibility.** Fund validation pipelines and recovery APIs with the owning teams; track manual-recovery effort and stopgap integrity data to make the investment case.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Adopt a datastore from CP/AP labels, feature lists, or docs. | Actual isolation/durability/replication differ from claims and defaults; the mismatch appears only under contention or failure. | Benchmark/test the real guarantees; compare defaults against application needs. |
| Assume READ COMMITTED is repeatable, or snapshot isolation excludes write skew. | A transaction re-reads a changed value; two writers read then write the same columns, leaving a row with data from both. | Map each workload to the anomalies it tolerates; use SERIALIZABLE/SSI or explicit locking/range protection where needed. |
| Treat a successful COMMIT as durable without verifying flush. | Lower layers buffer or tear writes; crash/power loss loses or partially writes committed state. | Verify hardware/OS/filesystem/engine flush behavior; run crash/failover/durability tests. |
| Let both sides of a partition accept conflicting writes. | Both clusters believe they are last standing, producing divergent datasets (split brain). | Choose consistency-vs-availability and a conflict/recovery policy; use a coordinator when ordering is required. |
| Read from asynchronous replicas without lag awareness. | Stale reads; failover promotes a follower missing committed leader transactions. | Route reads by freshness or to the primary; health-checked/lag-aware proxy routing; state the RPO. |
| Apply last-write-wins to a read-modify-write counter under partition. | Both leaders commit on stale state; the later timestamp discards one acknowledged update. | Disjoint ownership/key routing, a mergeable CRDT, or versioned resolution; LWW only for immutable writes. |
| Treat a quorum as "whatever nodes respond". | With `R + W ≤ N` a read can miss the latest write; a sloppy quorum returns success while home nodes are down. | Enforce `R + W > N`; make clients fail rather than return data when quorum is lost; test the store's actual behavior. |
| Trust an ORM's generated access layer without inspecting it. | Long transactions hold snapshots, unnecessary queries multiply load, table-wide optimization affects unrelated workload. | Inspect generated queries and transaction scope; use DAO/DAL where appropriate; measure the workload. |
| Add JSON/document fields without governance. | Fields vary inconsistently, denormalized views bloat and diverge, accidental attributes reach production. | Document/govern attributes; validate outside the store; prefer relational/graph when relations or tabular queries dominate. |
| Deploy Tier 3 storage without clarifying support. | Users expect Tier 1 response and SLOs while the store has best-effort escalation and no guarantees. | Publish tier definitions/SLAs; route core production needs to Tier 1/approved catalog storage. |
| Choose a datastore in a silo and call the specialist only for late review. | An architectural decision cannot be changed before production; a scaling inflection exposes unsupported needs. | Involve the specialist at design; use an approved tiered catalog or published evaluations/trade-offs. |
| Adopt event sourcing/CQRS/Lambda/Kappa for fashion. | Two codebases drift; event-schema changes invalidate history; external replay inputs are missing; over-segregated read models add complexity. | Justify against simpler options; version/upcast events; snapshot/compact with retention; return a command result version. |

## Exact anchors

- **Quorum:** `R + W > N` (N nodes, R read, W write); N=3 with R=W=2 tolerates one loss; after two failures `1 + 1 = 2` is not `> 3`, so the cluster must not claim a consistent read.
- **Isolation defaults to verify per engine:** READ COMMITTED avoids dirty reads/writes, allows nonrepeatable reads; REPEATABLE READ adds nonrepeatable-read protection (snapshot forms still allow write skew); SERIALIZABLE excludes the named anomalies via 2PL (with range locks) or SSI.
- **Durability:** true durability = flush to stable media on every commit; periodic log flush trades durability for latency and must be explicit.
- **CAP consistency = linearizability** (real-time order, visible as they occur), distinct from ACID rule-validity.
- **Support tiers:** Tier 1 ≈ 15 min escalation + highest SLOs; Tier 2 ≈ 30 min + reduced SLOs; Tier 3 = best-effort, no SLO guarantee, team-owned.
- **Effectiveness metrics:** approved-template adoption, pairing/embedding hours, migration ownership/success, config-managed/orchestrated counts, provisioning success, non-specialist on-call/incidents/MTTR, escalations.
