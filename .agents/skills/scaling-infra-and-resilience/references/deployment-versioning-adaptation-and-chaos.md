# Deployment, Versioning, Adaptation & Chaos Engineering

Zero-downtime rollout mechanics, mixed-version schema/data migrations, API evolution, IaC & change control, evolutionary adaptation, and production chaos / failover drills for Kotlin/JVM, Ktor, Exposed, PostgreSQL 18, Valkey/Redis, S3, and Docker/Kubernetes.

## 1. Zero-Downtime Deployment, Six-Property Changes & Rolling Transitions
- **Design for the *"during"* state:** Scheduled maintenance windows are still downtime. Every change must remain valid while **old (`v1`) and new (`v2`) instances execute concurrently** against shared state. (`~70%` of outages stem from live changes.)
- **Six-property production change discipline:** Every change must be (1) **incremental** (minimal, unbundled), (2) **documented** (how, why, scope, owners), (3) **tested** (unit + integration + peer review), (4) **isolated** (feature-flagged, zero behavior change when off), (5) **qualified** (standard CI/CD pipeline), and (6) **staged** (gradual canary + before/after instrumentation).
- **Decouple actuation from rate policy & unify emergency paths:** Build deployment engines for max safe speed and place throttling/approvals in a separate auditable rate-limiting policy service issuing short-lived tokens. **Emergency rollback/hotfix MUST reuse the normal pipeline with policy limits raised** — untested emergency-only paths fail under crisis!
- **Branch, cherry-pick, & delete dead code:** Cut release branches from green mainline; cherry-pick fixes *from* mainline (**never merge release branches back**); re-run full suites on the release branch. On break-glass pushes, **boost test priority and file noisy bugs** — never disable tests. **Delete dead code and permanently disabled feature flags immediately** (stale dormant paths trigger catastrophic financial outages when reactivated by flag drift!).
- **Rolling batch timing (4 microscopic phases per instance):**
  1. *Prep:* Pull digest-pinned image, mount external config/secrets, pre-checks.
  2. *Drain:* `preStop` sleep (`EndpointSlice` lag) -> `/readyz = 503` -> `SIGTERM` -> bounded drain (prevents stuck sockets hanging rollouts forever).
  3. *Update:* Replace immutable OCI image whole-grain (never patch files in place).
  4. *Startup:* Connect pools, warm JIT/caches (`startupProbe`), keep `/readyz = false` until warm.
  - Ensure rolling windows strictly exceed worst-case `preStop + drain + startup` and respect `PodDisruptionBudget`.
- **Exponential canary & launch ramps:** Canary rare config/keyword combos regardless of perceived risk. Progress `0.1% -> 1% -> 10% -> 100%` (`24 h` steps for high-risk changes, $K = 86400 / \ln(10) \approx 37{,}523\text{ s}$) or post-outage `1% -> 10% -> 30% -> 50% -> 100%` (`30+ min` nominal SLO exit). Provision **`N + 2` headroom** and up to **`15×` launch-spike** margin for major launches; prune launch checklists 1–2×/yr.
- **4-way probe matrix & flakiness math:** Run continuous `(old/new probe) × (old/new app)` compatibility matrices. Bound acceptable test flakiness via $r \ge (1 - p)^{1/(2N)}$ (e.g., `21,000` tests at `p = 0.01` requires `99.999976%` pass rate).
- **IaC & fleet readiness:** Versioned, parameterized, idempotent IaC (OpenTofu/Terraform + GitOps ArgoCD/Flux) — favor **baking immutable images over frying hosts**, separate vertical/horizontal stacks, keep a health-aware service catalog, share scripts/config/docs in VCS, and pair/mirror before putting non-specialists on primary DB on-call.
- **Guard non-transactional repairs & structural refactors:** Place explicit unhealthy-replica barriers (cleared only by black-box validation) ahead of live non-transactional repairs. **Never mix large structural refactors and functional/security logic in one commit** (raise meaningful coverage before refactoring).

## 2. Mixed-Version Database & Document Migrations

### 2.1 Five/Six-Phase Expand-and-Contract (PostgreSQL 14–18 + Flyway)
Even for a **single-application** service on `N` rolling pods, `v1` and `v2` coexist concurrently against one primary DB — Expand/Contract across two deploys is mandatory. Check allowed downtime budgets honestly (over-ambitious zero-downtime tricks can increase risk!). Maintain one-command automated sandbox provisioning from VCS.

Order strictly: **Expand DDL -> Backfill -> Deploy `v2` (or Dual-write then Backfill) -> Drain all `v1` -> Contract DDL**:
1. **Expand (SQL-first Flyway linted by `squawk`, checksums + PG advisory locks, proved on real PG 18 Testcontainers):** Add new tables, nullable columns, views, or additive indexes without breaking `v1`.
   - PostgreSQL does **not** auto-index FK referencing columns. Always add indexes with **`CREATE INDEX CONCURRENTLY`** outside a transaction block, then verify `pg_index.indisvalid = true`.
   - Add FKs and `CHECK` constraints as **`NOT VALID`**, then **`VALIDATE CONSTRAINT`**. On PG 18+, use **`NOT NULL NOT VALID`** directly (earlier: `CHECK (col IS NOT NULL) NOT VALID` -> `VALIDATE` -> `SET NOT NULL`).
2. **Deploy `v2` (dual-write / read-fallback):** Prefer app-level dual-writes (flagged + reconciliation), transactional outbox/CDC, or logical replication for table splits. Avoid bidirectional PG `INSERT`/`UPDATE`/`DELETE` triggers on hot tables (write amp, lock-order deadlocks).
3. **Backfill:** Populate historical rows in throttled keyset batches (bounded chunk + lag guard) once `v2` dual-writes are live so cutover rows are never missed.
4. **Verify, read-switch & monitoring grace:** Reconcile old vs. new, switch reads to new shape, preserve `v1` rollback viability through a post-100% grace window.
5. **Contract (separate later release):** Remove dual-writes/shims, drop old columns/tables, tighten constraints only after zero `v1` pods remain.
- **Single-leader write ceiling:** Scale writes deliberately beyond single-node capacity via functional partitioning, dataset sharding (Citus / logical-rep regional primaries), or careful storage migration (dual-run parity checks).

### 2.2 Schemaless / `jsonb` Document Stores ("Trickle, then Batch")
1. Deploy **dual-reader/writer code first** (reads `v1` + `v2`, lazily rewrites touched docs to `v2` — *trickle*). Never bulk-migrate before dual-readers are 100% live.
2. **Never overlap two trickle migrations** on the same document type.
3. After zero `v1` pods remain, run a throttled background **batch** migration over cold docs.
4. After grace window, remove `v1` reader/shim code in a follow-up deploy.

### 2.3 Three-Version Schema Decoupling, Static Assets & Externalized Sessions
- **Decouple 3 schemas:** **External API**, **internal in-memory domain**, and **on-disk/DB storage** — explicit translators keep client upgrades, refactors, and DB rollbacks independent.
- Serve static assets under **content-hash / commit-SHA prefixes** (`/<git-sha>/styles/app.css`), never query strings (`?v=...`). Return `Cache-Control: public, max-age=31536000, immutable` (RFC 9111). Serve from separate CDN/object-storage bucket (or pre-deploy assets before app rollout) so `v1`/`v2` HTML never `404`s.
- Keep session state externalized (Valkey/Redis) as lean opaque IDs — treat in-memory state purely as disposable local cache.

## 3. Consumer-Autonomous API Evolution, Versioning & Verification
- **Zero coordinated releases:** Providers absorb compatibility cost locally. Non-breaking changes strictly: require a **subset** of prior required params; enforce a **subset** of prior constraints; accept a **superset** of optional params; return a **superset** of response fields (clients ignore unknown fields).
- **Strict ingress replaces leniency (RFC 9413):** Indiscriminate parsing ossifies bugs, parser differentials, and smuggling. Validate canonically on ingress. Live code = de facto spec — catch drift pre-launch with generative/property tests; post-launch, **security/parser-safety fixes override backward compatibility immediately** (with telemetry + partner notice).
- **Breaking change protocol:** Embed format version inside async payloads. Prefer uniform **URL version prefixes (`/v2/...`)** (cache/proxy/LB/log friendly — never mix half-bumped surfaces). Translate legacy DTOs in controller adapters into current domain models. Signal retirement via **`Deprecation` (RFC 9745)** and **`Sunset` (RFC 8594)** headers + migration link.
- **Verification & NFR gates:**
  - OpenAPI 3.1 + CI spec-diff + inbound/outbound generative tests + **consumer-driven contract tests** + **mixed-version CRUD tests** (`v2` create -> `v1` read/update).
  - Split supplier conformance tests into isolated **Request-Side** and **Response-Side** suites. **Never** ship magic "force error on param X" test hooks into prod.
  - Exchange versioned peer fakes; keep tests **hermetic and deterministic** (zero shared mutable global state or ambient static clock — each test owns its clock/fakes for parallel order-independence).
  - Make **NFR/capacity tests first-class and early** (measure breaking points; never extrapolate linearly!). Test against an explicit **external-dependency failure catalogue**: refuse-connect, accept-then-drop, never-reply, slow-drip, oversized body, garbage payload, refuse-creds, unexpected exceptions, and invalid state. Run open-loop load generators (**`k6` / `wrk2` / `Vegeta` / `Fortio`** — never `ab`, which suffers Coordinated Omission!).

## 4. Evolutionary Adaptation, Loose Clustering & URL Dualism
- **Match cadence to convexity & OODA/PDCA loop:** Ship small reversible releases fast where returns are convex; measure cycle time from initial signal through deploy and verification. Never push faster than feedback arrives (*porpoising*).
- **Team boundaries & vertical autonomy:** Small cross-functional teams owning vertical slices (API through DB) with narrow formal interfaces — avoid horizontal ticket queues, `100%` utilization targets (destroys flow throughput), and excessive single-vendor lock-in. Isolate experiments in small services with **no shared DB**; decommission losers cleanly.
- **Loose clustering (Principle of Ignorance):** Pods start in **any order** with zero static peer knowledge; address peers solely via logical VIP/DNS; prefer competing consumers / `SKIP LOCKED` / advisory locks over singleton leaders.
- **Explicit context, opaque IDs & modular operators:** Never coerce opaque external string IDs into integers; avoid implicit global singletons. Apply *Splitting*, *Substituting* (check LSP concurrency parity), *Augmenting*, *Excluding*, *Inversion* (lift cross-cutting flags into middleware), and *Porting* (with contract tests).
- **Event evolution:** Use Schema Registry + Avro/Protobuf (`BACKWARD`/`FORWARD`/`FULL`) or versioned JSON Schema + `kotlinx.serialization` (`ignoreUnknownKeys = true`) — never untyped ad-hoc JSON lacking CI compatibility checks.
- **URL dualism & SSRF/cache safety:** Protect issued URLs with **AEAD** (`AES-256-GCM` / `ChaCha20-Poly1305`), **HMAC-SHA256**, or opaque DB capability tokens (never encryption-only!). Before dereferencing caller-supplied URLs: allowlist schemes/hosts, block RFC 1918/loopback/link-local/IMDS `169.254.169.254`, re-validate resolved IP post-DNS. Set explicit RFC 9111 `Cache-Control` (`private`/`no-store`) + `Vary` matching auth/encoding discriminators.

## 5. Chaos Engineering, Writer Failover & Human Disaster Drills
- **Empirical whole-system property:** Safety and latency are not composable (`2 × 20 ms` avg / `30 ms` p99.9 hops routinely blow a `50 ms` budget). Exercise small-blast-radius faults continuously to defeat safety-boundary drift and the regulation paradox. Start **opt-in**, graduate to **opt-out** with an audited exemption registry.
- **5 mandatory prerequisites before production fault injection:**
  1. Tolerable single-request failure cost.
  2. Strict blast-radius limits (canary/cohort/request-scoped victim selection).
  3. End-to-end distributed tracing showing both failures **and** where fallbacks/redundancy saved requests.
  4. Segmented steady-state observability **independent of the production network**.
  5. Tested manual rollback/cleanup/abort procedure (when stopping injection does not auto-heal state).
- **Targeting math:** `x` services create up to `x(x - 1)` directed edges = **`2^{x(x - 1)}`** possible edge-fault subsets — random selection misses critical combos. Use **trace-graph / lineage-guided targeting** and analyze near-miss faults that did *not* become failures.
- **Mandatory failure proofs:**
  - Automate **writer failover** and prove it under clean shutdown, process kill, server kill, and network partition (even a `< 30 s` failover window can drop writes -> double-write critical mutations to a durable recovery broker where RPO=0 matters).
  - Run **`pg_crash`** against app connection pools and multi-host `target_session_attrs=read-write` reconnect loops.
  - Test **cache-bypass fallback** and **degraded-mode canaries** continuously so fallback paths never rot.
  - **Tooling:** **Chaos Mesh**, **LitmusChaos**, **AWS FIS**, **Gremlin**, **Envoy `fault` filter** (restrict header-triggered `x-envoy-fault-*` strictly to non-prod or auth'd test traffic!), **Toxiproxy**, and `tc netem`.
- **Safety floor:** Never kill the last cluster instance, fail primary + all fallbacks simultaneously, or stack overlapping experiments on one tenant.
- **Human & unannounced failover drills:**
  - Run **unannounced failover drills** (e.g., pulling primary power/region once/year) testing both physical loss **and** slow logical corruption.
  - Simulate staff unavailability (`50%` unreachable -> escalate to `20%` mid-incident) to expose silos. Define an **unambiguous real-emergency abort code word** before every drill.
  - Spend surplus error budget on rollback/self-healing infra and controlled-failure drills (pre-agree the exhaustion response!).

## 6. Continuous App-Edge Security Hygiene at Rollout
Align delivery gates with **OWASP Top 10:2025** (`A01`–`A10`, incl. `A03` Supply Chain & `A10` Exceptional Conditions) and **OWASP API Top 10:2023**:
- Parameterize all SQL (including values read back from DB); disable DTDs/XXE; auto-escape HTML/DOM (incl. admin/log viewers).
- High-entropy CSPRNG cookie-only sessions (`Secure; HttpOnly; SameSite=Lax|Strict` + CSRF/`Origin` check); rotate session ID on login; zero URL query sessions.
- Re-authorize every object access; avoid sequential public IDs; return `404` over `403` to hide existence.
- Store client upload filenames strictly as opaque metadata; persist blobs under server-generated random keys (CWE-22).
- Enforce mTLS / workload identity on internal RPCs — never trust firewall perimeter or source IP.
