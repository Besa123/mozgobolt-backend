# Contracts, Evolution, Architecture Fitness Functions, Data Mesh & Trade-Offs

## 1. Contract Strictness Spectrum, Stamp Coupling & Hyrum's Law
- **Strict → Loose spectrum:** `RMI / binary stubs` → `gRPC / Protobuf` (field-numbered) → `JSON Schema Draft 2020-12` / `OpenAPI 3.1.x` (never `draft-04`!) → `REST additive resources` → `GraphQL` (queries, mutations, *and* subscriptions) → `loose name-value JSON + extension slot`.
  - **Deployment-cadence rule:** Strict contracts between tightly co-evolving internal services; loose contracts (+ extension slot) across slow/external boundaries (mobile apps gated by app-store review!).
- **Stamp coupling discipline (need-to-know payloads):** Never ship bloated "just-in-case" objects — unrelated field changes break unrelated consumers and waste bandwidth:
  `Bandwidth = req/s × payload_bytes` (`2,000 req/s × 500 KB = 1.0 GB/s SI / 8 Gbps raw / ~953.7 MiB/s` vs. `2,000 × 200 B/payload = 400 KB/s SI / ~390.6 KiB/s`). Exception: intentionally carrying workflow state in choreographed sagas.
- **Hyrum's Law:** With enough users, *every* observable implementation detail (field ordering, error phrasing, timing, undocumented outliers) becomes depended upon regardless of written contract — treat undocumented behavior as a de facto compatibility surface.
- **Tolerant Reader (non-security payloads):** Extract only required fields; ignore unknown additions so producers evolve safely. *(Never silently ignore unknown fields on security/policy/authz payloads where strict allowlisting applies!)*
- **Structured schemas over untyped "bag" RPCs:** Protobuf/Avro/OpenAPI 3.1 enforce upfront design, docs, and forward/backward compatibility. Map internal DB types (`EXPIRATION_DT DATE`) to abstracted contract fields (`exp_dt` ISO-8601 UTC) — never leak raw column schemas!
- **Async & binary contracts:** **AsyncAPI 3.0** + **CloudEvents v1.0.2** (JSON/Protobuf/Avro bindings) + W3C **`traceparent`/`tracestate`**. Binary file/protocol formats: version prefix, metadata file, or immutable header + **4-byte magic number**.
- **Lifecycle signaling:** Track active callers via `User-Agent` / API client keys + social migration contract; emit **`Deprecation` (`RFC 9745`)** and **`Sunset` (`RFC 8594`)** headers.

## 2. CI Contract Compatibility, Shared Artifacts & Versioning
- **Two compatibility checks (both mandatory in CI):**
  1. *Structural diffs:* **`oasdiff`** / `Azure/openapi-diff` (OpenAPI 3.1), **`buf breaking`** (Protobuf — replaces defunct `Protolock`), `json-schema-diff-validator`, Schema Registry (`FULL` compat — Apache Apicurio / Karapace OSS, note Confluent CCL).
  2. *Semantic breakages:* **Consumer-Driven Contracts (CDCs)** (`Pact v4 + Pact Broker/PactFlow` for HTTP & async messages; Spring Cloud Contract on Spring JVM) — consumers push executable tests into provider CI.
- **Versioning ("Ninth Fallacy of Distributed Computing"):**
  - **NEVER** pin `LATEST` for shared libraries — lock exact/bounded versions + checksums/lockfiles.
  - **Custom per-library deprecation windows** tuned to rate of change (e.g., 2–3 versions for stable `Security.jar` vs. ~10 for weekly-changing `Calculators.jar`); critical defects/breaking CVEs override deprecation windows.
  - **Shared library vs. shared service vs. sidecar:** Never share domain-object JARs across microservices (causes lockstep upgrades & queue deserialization crashes!) — copy boilerplate via service templates. Coarse libraries cause unnecessary retests; split functionally (`Security`, `Validation`). Shared services fit polyglot/volatile logic *but* turn compile-time risk into runtime risk, latency, coupled scaling, and SPOF. Put operational cross-cutting utilities (logging, mTLS, circuit breakers — **NEVER** domain classes like `Customer`!) in sidecars / ambient meshes only when broad adoption (heuristic **`>= 50%` of teams**) justifies per-pod RAM/CPU/CVE overhead.
- **Expand-and-Contract (3-phase IPC / 5-phase DB) & Reversible Rollback:**
  - Every concurrently live version must tolerate shared DB rows, caches, queues, and RPCs (**two-version-live schema compatibility**).
  - **3-phase IPC/format:** *(1) Prepare* (consumers accept old+new; emulate `V1 -> V2 -> V3` inside one service) → *(2) Activate* (producers emit new) → *(3) Cleanup* (drop old after rollback window closes), gated by automated **upgrade-downgrade tests**.
  - **5-phase PostgreSQL DDL:** *Expand DDL → Backfill → Deploy v2 → Drain v1 → Contract DDL*. Remember Flyway/Liquibase `V1__...` scripts are ordered, **NOT** automatically idempotent (`CREATE INDEX CONCURRENTLY` cannot run inside a transaction block!).
  - **Rollback = switch to a complete known-good version**, never incremental patches under outage stress.
- **Blast-radius traceability & component builds:** Tag saga entrypoints with `@Saga(workflows = [...])` for CI regression scoping. Keep component dependency graph an **acyclic DAG** triggering affected downstream builds on upstream commit-stage binaries.

## 3. Automated Architecture Fitness Functions
*"Does this check require domain knowledge?"* **Yes** → unit/functional/acceptance test. **No** → **Architecture Fitness Function** (runs automatically in CI/CD or continuous runtime monitoring). Decompose composite goals (like *agility*) into objective proxies (deployability, testability, cycle time).
- **JVM / Kotlin (replace abandoned `JDepend`):**
  - **ArchUnit v1.5+** (bytecode/JUnit): `layeredArchitecture()`, `noClasses().that().resideInAPackage(...)`, `slices().matching(...).should().beFreeOfCycles()`.
  - **Konsist** (Kotlin AST/declarations): enforce package isolation, zero cross-BC internal imports, no orphaned root-namespace files, max component statement `%`/std dev, Ubiquitous Language naming bans, `SERIALIZABLE` wrapper usage, `@Saga` traceability, zero wildcard imports.
- **Continuous CI security & ops fitness slots:** SBOM + OSV/Trivy CVE scanning on *every* build & image (known patched CVEs such as `CVE-2017-5638` bypass manual/subdirectory-blind scans!), pre-commit + CI **`gitleaks` / `trufflehog`** (superseding `git-secrets`), CI bundle/page-weight budgets, and runtime DB connection-wait / coupling telemetry.
- **Encapsulate DB access & official data source:** Route all SQL through one persistence layer (zero duplicated SQL). Replace drifting shadow tables across apps with **Use Official Data Source** (API/CDC replication); surface `last_updated_at` on denormalized read mirrors. Weigh moving logic to/from DB across data locality + cross-language reuse vs. stateless horizontal scaling + testability + portability.

## 4. Data Mesh, Analytical Data Boundaries & Stream-Table Relativity
- **OLTP vs. OLAP separation:** Because PostgreSQL uses one database-wide MVCC horizon, long OLAP queries on the primary block `VACUUM` on *every* OLTP table! Offload OLAP to streaming read replicas (without `hot_standby_feedback` starving primary vacuum) or dedicated analytical stores modeled with append-only **Fact Tables** (e.g., 30-min measurement snapshots) and normalized **Dimension Tables** (Star = 1-level, faster reads; Snowflake = multi-level, less storage).
- **Why centralized Warehouses & Lakes fail:** Direct DWH ETL couples tightly to internal OLTP tables (breaking on refactoring, freezing change). Raw schema-less Data Lakes become uncurated **Data Swamps** and concentrate **PII re-identification risk** when unstructured dumps are joined.
- **Data Mesh (4 pillars) & Data Product Quantum (DPQ):**
  1. **Domain-aligned ownership:** BC teams own OLTP + OLAP (aggregate/consumer-aligned products may legitimately span multiple BCs!).
  2. **Data as a Product:** Versioned, discoverable, SLA-backed, schema-governed polyglot output ports (**DPQs**: *Source-aligned*, *Aggregate*, *Fit-for-purpose*).
  3. **Self-serve Data Infrastructure Platform:** Declarative provisioning, catalog/search, lineage, health/policy monitoring.
  4. **Computational Federated Governance:** Policy-as-code enforced at read/write time via embedded sidecar, Envoy/proxy, catalog, or PG RLS — **propagating GDPR Art. 17 erasure/crypto-shredding into DPQs**.
- **DPQ cooperative quantum rule:** Tight contract to host operational service, loose contract to analytics consumers, **strictly async & eventually consistent** (`Parallel(aeo)` / `Anthology(aec)`) — **never** put OLTP + OLAP in one sync ACID TX!
- **All-or-nothing snapshot completeness (fix naive `> 1 min` arrival gap):** Gate daily analytical/ML DPQ snapshots on **event-time watermarks, Kafka end-offset continuity, producer heartbeats, and row-count/distribution anomaly checks** so partial outage days never corrupt trends.
- **Retiring Lambda for Kappa + Data Dichotomy:**
  - *General Theory of Stream & Table Relativity:* `stream -> stream` (nongrouping), `stream -> table` (grouping), `table -> stream` (ungrouping/trigger), no direct `table -> table`. Real tables/streams are usually partial-fidelity TVRs.
  - *Retire Lambda* (two codebases = semantic divergence & bloat) in favor of **Kappa** (single event-time pipeline over durable replayable log, ELT preserving immutable raw facts rather than lossy ETL; Kafka Connect/Debezium stateless SMTs only for external stores; serve directly from pipeline state table *only* if pipeline is **sole writer**).
  - *Data Dichotomy:* Keep shared immutable facts as **"data on the outside"** in a replayable log and project lean private views as **"data on the inside"** (Anti-ESB: centralize immutable facts, decentralize behavior/views). Coupling formula: `f(surface_area, user_count, stability) × change_frequency`.

## 5. Trade-Off Method, Build-vs-Buy, Rewrites, NALSD & Deletion Test
- **Least-worst trade-offs & ADRs:** Document every structural choice in a 1–2 page ADR (`Context`, `Decision`, `Consequences`, modeled scenarios, avoided insecure alternatives). *"Why before how."*
- **3-step trade-off loop + 6 anti-bias rules:** (1) Untangle dimensions via Static Coupling Diagrams + dynamic forces; (2) Compare feasible permutations (higher coupling degrades both scalability and availability); (3) Lock most constraining dimension first & re-evaluate. Start qualitative → convert to quantitative spikes/fitness metrics. Enforce **MECE** option lists (no false dichotomies like monorepo vs. TBD; don't compare an ESB to a bare queue); escape out-of-context traps; model concrete domain scenarios; present business-outcome choices to execs; reject silver-bullet evangelism.
- **Build-vs-Buy (Business Value × Ubiquity):** Classify into *Build*, *Buy*, *Should-Not-Exist*, *Decide*. Default to **buying** commodity platforms (e.g., high-cardinality observability stores) and building the thin integration layer.
- **Whole-lifecycle rewrite evaluation:** Judge a rewrite against improving the current system with identical effort across moving-target evolution, parallel-support cost, and full migration — never solely against today's broken code.
- **NALSD (Non-Abstract Large System Design):** Quantify concrete resources (`CPU`, `RAM`, `storage`, `IOPS`, `network`, `RTT`, failure domains) iteratively (`possible -> better -> feasible -> resilient -> simple`). Treat **cost per value-driving action** (fixed + usage + staff time) as a first-class service-level requirement!
- **Explicit simplicity & Deletion Test:** Staff and reward simplicity explicitly. *"Code is not the system"* — keep required behaviors, unacceptable failures, invariants, and intentional edge cases explicit, testable, and durable outside the code so code remains a replaceable materialized view behind interfaces.
- **AI / LLM feature architecture:** Wrap models in a deterministic harness; instrument auth/DB/tool boundaries (not just model calls); measure task completion, tokens/steps, and cost alongside latency (fast-but-wrong fails!).
- **Single-repo SLO parity:** Link SLO docs, configs, metrics, and queries in one repo so docs cannot drift; include data **correctness/freshness/durability SLIs** (not just HTTP latency/errors) and ground SLAs in error-budget evidence.

## Temptation / Bug -> Exact Failure / Attack Trace -> Sound Fix
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| IDE auto-import `persistence -> web` with manual review only | Cycle forms silently → components cannot extract/test independently → ossifies into Big Ball of Mud. | Fail CI immediately via **ArchUnit / Konsist** acyclicity + layer rules. |
| Shipping `500 KB` `Profile` object when `Wishlist` reads `name` | `2,000 req/s × 500 KB = 1.0 GB/s (8 Gbps)`; unrelated `state` rename breaks `Wishlist` contract. | Need-to-know DTO/projection (`200 B = 400 KB/s`) + Pact CDC tests. |
| Sharing `domain-models` JAR on queue or `LATEST` dep | Producer renames field → queued v2 messages crash v1 consumers; urgent hotfix pulls broken `LATEST` build. | Wire schemas + `oasdiff`/`buf breaking` + Schema Registry + pinned versions + lockfiles. |
| Single pub/sub topic w/ fat payload for real-time + batch | One consumer needs field → global coordination; every consumer sees restricted PII; can't autoscale independently. | Dedicated per-consumer P2P queues w/ stripped projections when contracts/PII/scaling diverge. |
| Big-bang format change without expand-contract | Prod regression triggers rollback → old code cannot decode new in-flight queue/DB payloads → forced hotfix under fire. | 3-phase IPC (`Prepare -> Activate -> Cleanup`) / 5-phase DB DDL + upgrade-downgrade tests. |
| Centralized Data Lake dump + naive `> 1 min` gap snapshot check | Cross-table joins re-identify PII; partial outage day looks like demand drop, poisoning ML staffing models. | Data Mesh DPQs + policy-as-code + Art. 17 propagation + event-time watermark/offset/heartbeat gates. |
| Maintaining dual-codebase Lambda Architecture | Batch & streaming logic drift silently → conflicting numbers erode trust & double maintenance burden. | Single Kappa event-time pipeline over durable replayable log (ELT). |
| Manual CVE scans missing subdirectory library (`CVE-2017-5638`) | Already-patched known RCE stays exposed for months → full-scale data breach. | Automated CI/CD SBOM + OSV/Trivy fitness gate across *every* artifact and image. |
| Putting `Customer` entity inside sidecar or using `draft-04` | Domain churn forces fleet-wide sidecar redeploys & huge pod RAM/CVE blast radius; incompatible OpenAPI 3.1 tooling. | Operational-only sidecars (`>=50%` utility bar); JSON Schema **Draft 2020-12** / OpenAPI 3.1. |

## Concrete Tooling & Standards Anchors
- **Contracts:** OpenAPI `3.1.x` (JSON Schema Draft 2020-12), AsyncAPI `3.0`, CloudEvents `v1.0.2`, `oasdiff`, `buf breaking`, Pact v4, `Deprecation` (`RFC 9745`), `Sunset` (`RFC 8594`).
- **Fitness:** ArchUnit `v1.5+`, Konsist, `gitleaks`/`trufflehog`, Trivy/OSV/SBOM, `@Saga` annotation + CI walker.
- **Data:** PG 14–18 `CREATE INDEX CONCURRENTLY` (non-TX), logical replication `pgoutput`, Kappa/Flink SQL (Apache-2.0; note `ksqlDB` is BSL).
