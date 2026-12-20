# Strategic DDD, Bounded Contexts, Decomposition & Team Topology

## 1. Subdomain Classification & Strategic Investment
Classify capabilities **before** picking architecture or staffing. Coarse departments ("Customer Service", "Operations") conceal differentiating logic inside commodity workflows — drill down until reaching a **set of interrelated, coherent use cases sharing actors, business entities, and closely related data**.

| Subdomain | Competitive Edge | Logic Complexity | Volatility | Strategy | Differentiation Test / Anchor |
|---|---|---|---|---|---|
| **Core** | **Yes** | **High** | **High** | **Build in-house** (top engineers, Domain Model / ES) | Could it be sold standalone? Proprietary routing, pricing, anonymization algorithms. |
| **Generic** | No | **High** | Low | **Buy / adopt vetted OSS & standards** | Solved "known unknowns": OAuth 2.1 (`RFC 9700`), OIDC, TLS 1.3 (`RFC 8446`), billing, clearing. |
| **Supporting** | No | **Low** | Low | **Simple in-house (RAD/CRUD) or outsource** | Obvious CRUD/ETL/validation. If custom CRUD is cheaper than external integration → Supporting; else Generic. |

- **Non-technical Core separation:** Competitive edge may live outside software (human fraud analysts, physical design). Do not over-engineer Core-grade software for a Supporting review UI.
- **Subdomain drift:** Subdomains migrate across all three types as markets and SaaS evolve. Rising implementation pain and change frequency signal `Supporting -> Core`.
- **Stopping rule:** Keep distillation laser-focused on Core; stop early for Supporting/Generic once sub-parts share the same non-Core classification.

## 2. Ubiquitous Language (UL) & Knowledge Discovery
- **Direct discovery over mediated handoffs:** `Expert -> Analyst -> Spec -> Design -> Code` acts like Telephone, stripping rationale and tacit edge cases. Engineers must converse directly with domain experts.
- **UL precision invariant (strict 1:1):** Every term maps to one concept within its Bounded Context. Split **polysemous** terms (one word, two lifecycles, e.g., regulatory rule vs. insurance contract) and disambiguate **synonyms** (`user`/`visitor`/`account`). Strip technical jargon (tables, iframes, design patterns) from domain specs and identifiers. Use English domain nouns in code in non-English orgs for identifier consistency.
- **Glossary + behavioral specs:** Team-maintained glossaries (never architect-gated) capture *nouns*; invariants and edge cases require executable behavioral specs (use cases or Gherkin `Given/When/Then`).
- **EventStorming workshop limits:** `2–4 h`, `<= 10` in-person / `<= 5` remote, standing room. Sequence: Events → Timelines → Pain Points → Pivotal Events → Commands/Actors → Policies → Read Models → External Systems → Aggregates → Bounded Contexts. Skip for trivial linear CRUD.

## 3. Bounded Contexts (BCs), Ownership & Deep Services
- **BCs are designed; subdomains are discovered.** One BC may contain multiple subdomains (BC = physical deployable boundary; subdomains = logical packages/namespaces/slices), or one subdomain may expose task-specific BC models.
- **Safe-zone bounds:** *UL consistency* sets the **widest** valid monolith boundary (wider → Big Ball of Mud); *Subdomain-aligned Deep Service* (narrow, integration-oriented public API encapsulating rich logic and its private DB) sets the **narrowest** valid physical boundary (narrower → Distributed Big Ball of Mud). *"All microservices are Bounded Contexts, but not all Bounded Contexts are microservices."*
- **Wider-first heuristic:** Start with wider BCs when domain knowledge is immature or volatile — refactoring logical module seams is orders of magnitude cheaper than refactoring cross-team physical services.
- **Mandatory ownership cardinality:** `1 Team -> 1..N BCs` allowed; `1 BC -> N Teams` **disallowed** (outside narrowly scoped, CI-guarded Shared Kernels). Enforce collective ownership *within* the owning team and strong ownership *across* teams.
- **Conway's Law & Team Topologies:** Align stream-aligned full-stack teams (**5–9 devs**; communication channels `n(n-1)/2`: 5→10, 9→36, 15→105; Dunbar unit ~150) with domain slices and explicit Team APIs. Platform/enabling teams provide optional **paved roads** measured by adoption OKRs — never bureaucratic approval gates or external CABs.
- **Town Planner architect:** Govern interfaces between zones (`< 10` memorable principles backed by stack practices and fitness functions), embed regularly with delivery teams to preserve habitability, and capture exceptions explicitly.

## 4. Context Maps & Cross-BC Integration Patterns
Maintain Context Maps as version-controlled architecture-as-code (`CML` / `C4` / Structurizr / ADRs) in Git PRs. Map organizational power balance honestly:

| Group | Pattern | Direction | Mechanism | Guardrail / Trigger |
|---|---|---|---|---|
| Cooperation | **Partnership** | Symmetric | Ad hoc 2-way sync | High-trust teams only; cross-BC CI on every change. |
| Cooperation | **Shared Kernel** | Symmetric | Minimal shared contract/DTO module | Only when `cost(duplication) > cost(coordination)`; **every change runs all consumer integration tests**. |
| Customer–Supplier | **Conformist** | Upstream wins | Downstream adopts upstream model verbatim | Commodity/standard upstream only; never conform to messy legacy for Core. |
| Customer–Supplier | **Anticorruption Layer (ACL)** | Upstream wins | Downstream translates upstream into local UL | Mandatory for Core protecting itself from messy/volatile/external upstreams (stateless proxy or stateful aggregator/stream processor, or standalone ACL service). |
| Customer–Supplier | **Open-Host Service (OHS)** | Consumers win | Upstream decouples internal model behind **Published Language** | Multi-consumer suppliers; OpenAPI 3.1 / AsyncAPI 3.0 + CloudEvents 1.0 with **concurrent versions** for gradual migration. |
| Separate Ways | **Separate Ways** | None | Duplicate locally (e.g., logging helper) | High friction or trivial Generic tool; **strictly forbidden for Core subdomains**. |

- **Semantic drift guard:** Never redefine an existing API term in place; start specific (`CashPayment`, `GiroPayment`) rather than premature generic nouns, and keep **one BC per microservice** exposing domain operations (never anemic CRUD setters like `setCustomerActivated`).
- **Context Map smells:** Every consumer wrapping one upstream in ACLs = toxic upstream contract; Separate Ways clustering around one team = org dysfunction.

## 5. Modular Monolith, Coupling Hierarchy & Service Sizing
- **Monolith as default; dial incrementally.** Modular monoliths (or microkernels) achieve maintainability, testability, and deployability without partial failures, network latency, distributed tracing cost, or eventual consistency. Turn the microservice dial only for delivery contention, targeted extreme scaling, compliance isolation (PCI CDE/PII), or polyglot performance hotspots — a hybrid (`10%` extracted, `90%` monolith) is often optimal.
- **Information hiding & vertical slices:** Slice by vertical business capability, never horizontal technical tiers (UI/Logic/Data RPC forces multi-team lockstep "onion architecture"). Size by cognitive load and minimal interface — never LOC.
- **Constantine's coupling hierarchy (best → worst):** `Domain Coupling` (A invokes B's capability) > `Pass-Through Coupling` (A carries B's payload solely for C — eliminate via hiding/opaque blob/direct call) > `Common Coupling` (shared mutable DB/FS — safe only for static read-only ref data) > `Content / Pathological Coupling` (reaching into another service's private tables, bypassing FSM rules).
- **Static vs. Dynamic coupling & Architecture Quantum:** An *architecture quantum* is an independently deployable artifact with high functional cohesion, high static coupling (OS, runtime, transitive libs, shared DB, monolithic UI), and sync dynamic coupling. Any shared OLTP DB, central ESB, or coupled UI collapses multiple services into `quantum = 1`.
- **Two-part reuse rule:** *"Reuse is derived via abstraction, but operationalized by slow rate of change."* Copy trivial static markers or starter boilerplate via service templates; never share volatile domain entities.

## 6. Decomposition Metrics, 6-Step Split & Granularity Forces
- **Structural metrics (measure before splitting):**
  - `C_a` (afferent incoming), `C_e` (efferent outgoing), `C_T = C_a + C_e` (alert heuristic `> 15` unique external component deps across *all* files in the component).
  - Abstractness `A = sum(m_a) / (sum(m_c) + sum(m_a))`; Instability `I = C_e / (C_e + C_a)`; Distance from Main Sequence **`D = |A + I - 1|`** in `[0, 1]` (Zone of Pain: `A≈0, I≈0`; Zone of Uselessness: `A≈1, I≈1`).
  - Maintainability Level `ML_1 = 100 * sum(c_i)` (`ML_4 = min(ML_3, ML_alt)`), healthy `70–90%`, risk `< 50%`.
  - Component size = **statement count** (not LOC/files) + public entrypoints. Outlier alert: `> 30%` (~10 components), `> 10%` (~50 components), or `> 3` sample std devs `s = sqrt(sum((x_i - x_bar)^2) / (N - 1))`.
- **Structured vs. Big Ball of Mud:** Structured → **6-step Component-Based Decomposition** (all 5 steps across the whole codebase *before* Step 6): (1) Identify & size components (`architecture stories` vs. tech debt); (2) Gather common domain vs. infra components (watch `C_a`); (3) Flatten components to **leaf-node namespaces only** (eliminate orphaned root classes); (4) Analyze `C_a/C_e/C_T` migration effort (refactor vs. rewrite vs. infeasible); (5) Group into `<app>.<domain>.<subdomain>.<component>`; (6) Extract coarse **Service-Based Architecture** domain services first (keeping shared DB briefly to verify boundaries). Unstructured Big Ball of Mud → **Tactical Forking** (clone per team, delete unused code under compiler/test checks). Never do ad-hoc **Elephant Migration**.
- **6 Granularity Disintegrators (split smaller)** vs. **4 Integrators (merge larger):**
  - *Split:* (1) weak SRP/cohesion (verify "leftover" stays cohesive & nameable), (2) code volatility, (3) order-of-magnitude scalability skew (e.g., 220k/min vs. 1/min), (4) fault isolation (OOM-prone), (5) security/PCI/PII zone isolation, (6) proven frequent extensibility.
  - *Merge:* (1) strict business ACID transactions, (2) heavy sync workflow chatter (`A_total = prod(A_i)`), (3) high-churn shared domain code (`> 40–45%` statements → keep merged), (4) heavy cross-table data relationships. Workflow/atomic ratio heuristic: `~30%` workflow / `70%` atomic favors split; `70%/30%` favors merge.
- **When ACID blocks security splitting:** Keep one ACID service; apply design-level tokenization/AEAD for PII/card data, **Argon2id** (`RFC 9106`) for passwords (never reversible encryption), and layered gateway + service authZ.

## 7. Data Ownership, 5-Step DB Decomposition & Repository/UI Topology
- **Write-authority rule:** The service that *writes* a table owns it. Single ownership first; **Common ownership** (all write, e.g., `Audit`) → dedicated owner service via durable async queue or sync API; **Joint ownership** (a few same-domain writers) → deliberate choice of: (a) **Table Split** (per-writer columns + sync/async PACELC trade-off), (b) **Data Domain** (shared BC schema, coarser security), (c) **Delegate** (**Primary Domain Priority** preferred over high-frequency caller priority), or (d) **Service Consolidation**.
- **6 Data Disintegrators:** change control ("forgotten services"), connection exhaustion (`Peak = sum(quota_i * max_instances_i)`), DB scalability, SPOF, quantum collapse, polyglot storage fit. **2 Data Integrators:** cross-table relationships (FKs/views/triggers/procs) & single-DB ACID transactions.
- **5-step PostgreSQL 14–18 DB split:** (1) Group coupled tables into logical data domains; (2) Move tables (`ALTER TABLE public.wishlist SET SCHEMA wishlist_domain;` — holds `ACCESS EXCLUSIVE`; use temporary read-only `VIEW`s as discovery bridges since PG lacks `CREATE SYNONYM`, sever cross-domain FKs/triggers/procs); (3) Enforce least-privilege schema-scoped roles (`REVOKE ALL ON SCHEMA other FROM svc_role;`), **drop all temp bridges**, switch cross-domain reads to APIs; (4) Move schemas to separate DB servers via logical replication (`CREATE PUBLICATION`/`SUBSCRIPTION`, PG 17 `pg_createsubscriber`, sequence sync + LSN drain) or backup/restore; (5) Cut over connection strings & decommission old shared connections. Short-term shared pool relief: **PgBouncer** transaction pooling + dynamic externalized quotas.
- **Data-split coping:** Replace cross-service joins with bulk lookup APIs or local event-fed caches; replace cross-DB FKs with nullable `TIMESTAMPTZ` soft deletes or point-in-time copied attributes; expose BI via a contract-governed Reporting DB / Data Mesh projection.
- **Brownfield Strangler Fig:** Thin routing proxy + feature toggles + read-only Parallel Run; freeze legacy (hotfixes only); temporarily allow shared DB only until legacy host retires; keep UI decomposition in scope (**Page-based** → **Widget micro-frontends** + Custom Events + Core Web Vitals CI budgets → **"one experience, one BFF"** / GraphQL resolvers — no domain aggregation in third-party gateways).
- **Repo topology ≠ branching cadence:** Multirepo aligns 1:1 with independent deployability (frequent cross-repo commits = bad seam!). Monorepo gives atomic commits, **never** atomic deploys (past ~10–20 devs add Bazel/Buck2, Git sparse-checkout/Scalar, `CODEOWNERS`). Orthogonal axis: **Trunk-Based Development** (`< 1 day`, `< 3` active branches, daily trunk merge) vs. long-lived branches.

## Temptation / Bug -> Exact Failure / Attack Trace -> Sound Fix
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Custom Generic auth/billing or outsourced Core algo | Generic consumes senior team fixing solved edge cases while Core ossifies into unmaintainable debt; competitors out-iterate. | Buy/OSS for Generic (`OAuth 2.1`, `TLS 1.3`), RAD for Supporting, top talent for Core. |
| Enterprise canonical `Lead` or `MarketingLead`/`SalesLead` prefixes | Single ERD locks disparate teams on cross-domain invariants; prefixes invite cross-wiring and diverge from spoken UL. | Split into explicit `Marketing` & `Sales` BCs, each owning an unprefixed `Lead`. |
| Two teams co-owning one BC or DBA-split Aggregate procs | Two implicit models drift silently across app + stored procs; refactors break unspoken assumptions and corrupt invariants. | Enforce `1 BC : 1 Team` and encapsulate all aggregate rules in one codebase. |
| Shared mutable DB / forgotten service breaking DDL | Team D renames `EXPIRATION_DT` on `Wishlist`; forgotten Service C queries table directly → instant prod SQL outage. | Data sovereignty: private DB per service, schema-scoped roles, versioned API contract. |
| Unbounded autoscaled pools on shared DB | `A:8×2 + B:29×3 + C:20×3 + D:25×2 + E:18×4 = 285` conns vs. `100` DB limit → connection starvation & freeze-up. | Model `sum(quota_i * max_instances_i)`, use PgBouncer txn pooling + continuous quota fitness check, then split DBs. |
| `Order -> Warehouse` content coupling | `Warehouse` runs `UPDATE orders SET status='PICKING' WHERE status='PLACED'`, skipping `PAID` and bypassing FSM. | DB-per-service; mutate strictly via owning service endpoint rejecting illegal transitions. |
| Pass-through coupling `Order -> Warehouse -> Shipping` | `Shipping` adds mandatory `CustomsDeclaration` → unrelated `Warehouse` & `Order` must change/deploy in lockstep. | Hide downstream contract inside `Warehouse`, pass opaque blob, or invoke `Shipping` directly. |
| Splitting ACID registration (`Profile`+`Password`) or 5-hop sync read | `Profile` commits, `Password` fails → partial account leak; `A->B->C->D->E` multiplies tail latency and `prod(A_i)` failures. | Consolidate coupled ACID ops/sync loops inside one service; secure via Argon2id/AEAD/authZ layers. |
| Elephant Migration or orphaned root-namespace classes | Ad-hoc extraction creates lockstep multi-service deploys ("distributed monolith") worse than monolith. | Run full 6-step Component-Based Decomposition (leaf namespaces only) or Tactical Forking. |
| Confusing Monorepo atomic commit with atomic deploy | Team ships lockstep `2.1.0` metaversion across services, destroying independent deployability. | Gate every service on independent release pipeline + contract tests; keep branch lifetime `< 1 day`. |

## Concrete Kotlin / Ktor / Standards Anchors
- **Package layout for multi-subdomain monolith/BC:** `com.app.<boundedcontext>.<subdomain>.{domain,application,infrastructure}` — enforce acyclicity and zero cross-BC internal imports via **Konsist** / **ArchUnit** (see `contracts-evolution-and-architecture-fitness.md`).
- **OpenAPI 3.1 / AsyncAPI 3.0 / CloudEvents 1.0.2** for OHS Published Language; **CML / C4 / ADR** (`Context`, `Decision`, `Consequences`) committed beside code; **PostgreSQL 14–18** `ALTER TABLE ... SET SCHEMA`, `REVOKE ALL ON SCHEMA`, `CREATE PUBLICATION`/`SUBSCRIPTION`, `pg_createsubscriber` (PG 17+); **TLS 1.3 (`RFC 8446`)**, **OAuth 2.1 (`RFC 9700`)**, **Argon2id (`RFC 9106`)**; **Core Web Vitals** (`LCP <= 2.5 s`, `INP <= 200 ms`, `CLS <= 0.1`).
