# Security, Privacy-by-Design, Socio-Technical & Seam Architecture

## 1. Trust-Boundary Tokens, Zero Trust & Confused Deputy Defense
- **MAC vs. DAC & AuthN vs. AuthZ separation:**
  - Separate **MAC** (org RBAC/ABAC permissions) from **DAC** (OAuth 2.1 scopes / capabilities).
  - Separate **Authentication/Identity** (OIDC ID tokens, attribute/group resolution) from **Authorization** (OAuth 2.1 access tokens, capability tokens).
  - Strictly distinguish **human users**, **OAuth 2.1 service clients**, and **directory service accounts**.
- **Trust-Boundary Token Rule:**
  - **Across trust boundaries / public edges:** Use **opaque access tokens + introspection** (or sender-constrained **DPoP `RFC 9449`** / **mTLS `RFC 8705`**) for immediate revocation and zero claim exposure.
  - **Inside trust boundaries:** Use **short-lived signed JWTs** (`<jwt-header>.<jwt-payload>.<jwt-signature>`, 5–15 min TTL, `RFC 8725` BCP: reject `alg: none`/alg confusion, validate `iss`/`aud`/`exp`/`nbf`, rotate via **JWKS `jwks_uri` + `kid`** backed by KMS/Vault — never distribute signing private keys!).
  - **Context propagation:** **Phantom Token** (edge translates opaque → intra-boundary JWT), **`RFC 8693` Token Exchange** with delegation **`act`** claim (cross-boundary), or **locally attenuated Macaroons** / capabilities (structurally eliminate ambient authority & Confused Deputy!).
- **SSO Gateway + decentralized downstream AuthZ (stop Confused Deputy!):** Centralize SSO/OAuth 2.1 (`RFC 9700`, PKCE mandatory, no implicit/ROPC) at the edge gateway; keep IdP roles coarse-grained to org structure (never refund caps!). **ALWAYS enforce resource-level ownership/AuthZ (BOLA/BFLA) inside downstream owning services** — never trust perimeter, BFF, or mTLS identity alone! For oversized permission sets (>10k rights), carry coarse tokens + secondary DB lookup.
- **Zero Trust & classification zones:** Assume internal networks are hostile (`RFC 7258`). Encrypt **all** external and east-west traffic with **TLS 1.3 (`RFC 8446`)** (ephemeral `(EC)DHE`, AEAD-only, `KeyUpdate`, **forbid 0-RTT on non-idempotent ops** — guard `RFC 8470` `425 Too Early`) and **mTLS (`RFC 8705`)**. Avoid shared symmetric keys across distributed peers (any holder can spoof/implicate others!). Pin each service to its highest-sensitivity zone (`Public / Private / Secret`); permit calls only higher→lower trust.
- **Single Reference Monitor & backdoor ban:** Centralize authorization policy evaluation into one comprehensible reference monitor/engine (prevents divergent checks; balance centralized PAP governance with local autonomy so bureaucracy doesn't erode least privilege). **Never** bolt on "override/intercept/backdoor" bypasses — comparative modeling shows they multiply STRIDE surface (`+14` threats), attract nation-state attackers, and widen insider abuse.
- **Privilege separation, TCB isolation & opinionated typed contracts:**
  - Isolate high-risk untrusted-content fetchers/parsers and sensitive microservice/DB pairs into minimal-privilege **Trusted Computing Base (TCB)** boundaries.
  - Enforce **opinionated frameworks** and **strongly typed domain contracts** (parameterized SQL, non-null validated value types, typed IDs/money) so insecure or invalid states are unrepresentable by default.
  - Separate DB credentials for live traffic vs. background/CQRS/CDC read-only roles (per-instance dynamic creds via Vault/OpenBao or cloud IAM/OIDC workload identity / SPIFFE, `< 1 h` operator creds, WebAuthn/FIDO2 MFA on root/human admin, disable root API keys).
  - Encrypt K8s Secrets with `EncryptionConfiguration` + KMS v2 (raw etcd stores plain base64!). Never custom crypto; passwords hashed solely with **Argon2id (`RFC 9106`)** per **NIST SP 800-63B-4** (`>= 15 chars` single-factor / `>= 8` w/ MFA, max `>= 64`, NO periodic rotation/composition rules, MANDATORY breached-password blocklist).
  - **Defense in depth triad + NIST CSF 2.0:** Layer *Preventative* + *Detective* + *Responsive* across *Govern, Identify, Protect, Detect, Respond, Recover* — CI scanners (SAST/DAST/SCA) cannot catch systemic architectural flaws. Routine **immutable from-scratch rebuilds** evict persistent implants.
  - **Aggregate sensitivity:** Treat **aggregator services** as high-sensitivity CIA-T targets; never expose repositories except for Aggregate Roots.

## 2. Socio-Technical Boundaries, Security Economics & High-Assurance Workflows
- **6-layer socio-technical alignment:** Align *Policy + Mechanism + Assurance + Incentives + Usability* across all 6 layers (hardware → OS → middleware → app → org → society/law).
- **Security economics checklist:** Audit every architecture for:
  - *Principal–agent divergence* (party choosing controls ≠ party bearing breach loss),
  - *Liability dumping & moral hazard*,
  - *Concentration effects* (tight technical coupling empowers the more concentrated platform),
  - *Tragedy of the Commons* on shared standards/security hygiene.
- **BMA domain splitting (defeat centralization double-bind):** Central warehouses scale breach risk as **`risk ∝ Value × Insiders (V × N)`** and invite lawful-access creep. Split sensitive domains into separate ACL-bearing aggregates, and never aggregate unrelated enforcement targets onto one device/signal.
- **Clark-Wilson & high-assurance workflow invariants:**
  - Validate Untrusted Data Items (`UDI`) through explicit Transformation Procedures (`TP`) before committing as Constrained Data Items (`CDI`).
  - Enforce **Separation of Duties (SoD)** — serial, parallel, or dynamic (`approver != creator`) — natively in stateful workflow models.
  - Require the **Authorization–Environment–Intent triad** for irreversible high-value commands.
  - Keep **server-side authority** supreme over fundamentally broken client-side enforcement (e.g., anti-cheat/DRM/billing).
- **Non-composability warning:** Individually secure subsystems do **NOT** compose securely across feedback loops, SSO downgrades, cross-team seam drift, or overlapping span-limited cascades! Minimize the **Trusted Computing Base (TCB)** via hazard elimination first. Across asymmetric trust levels, use buffered randomized-ACK diodes (covert-channel aware) and remember **replication raises integrity/availability while degrading confidentiality**!
- **Proactive security & BFT note:** Refresh threshold key shares periodically against slow mobile adversaries. Without unforgeable digital signatures, BFT requires `n >= 3f + 1` (signatures remove equivocation). Fail-stop prevents Byzantine output at DoS cost. Model all 4 redundancy layers (*hardware → process-group → checkpoint+journal → fallback*) recognizing slow logical corruption breaks pure mirroring!
- **Reliability–security coupling & ergonomics:** Lowering operational error rates shrinks workaround fraud surfaces; non-adversarial trust-aligned UX reduces user bypasses.

## 3. Privacy by Design (PbD) Architecture & 7-Step Workflow
Never collect everything and trim legally toxic fields afterward — exhaust **technical architecture** before policy/consent notices!
- **7-step Privacy by Design process:**
  1. State candid **true Purpose/Goals** (`G*`).
  2. Enumerate **Other Values, Quality Attributes & Service-Integrity proof needs** (`Q*`).
  3. Run **Iachello–Abowd Proportionality** (*Legitimacy, Appropriateness, Adequacy*) across **all 4 at-risk roles** (*First-party consumer, First-party provider, Other party, Bystander*) + vulnerable sub-populations.
  4. Derive **Minimal Information Needs starting from ZERO** — map every attribute to `G*`/`Q*`, explicitly auditing **inferred** and **third-party SDK** data!
  5. Apply architectural tactics strictly in order:
     - **`ARCHITECT`** (`Minimize` + `Separate`) →
     - **`SECURE`** (`Hide` + `Abstract`) →
     - **`SUPERVISE`** (`Enforce` + `Demonstrate`) →
     - **`BALANCE`** (`Inform` + `Control`).
  6. Run **Adequacy Review** (individual **negative externalities**, not just regulatory fines!).
  7. **Implement & Monitor** via a developer-maintained, privacy-expert-audited living **Risks & Controls Document** (4–6 bespoke org privacy values mapped to **NIST Privacy Framework** institutional controls, replacing retrospective checkbox PIAs).
- **Spiekermann–Cranor 2D Privacy Plane & `Org_Tomorrow`:** Push designs toward lower *Identifiability* and lower *Centralization* (edge/local processing or technical `Hide`/`Control` point controls). Model **`Org_Tomorrow`** (future management, acquirer, pivot) as a **distinct threat actor** — enforce irreversible technical controls *today* (`Exclude`, `Destroy` TTLs, `Summarize`, E2E encryption), never "internally imposed" promises!
- **Core privacy invariants:**
  - **Privacy Ratchet:** Privacy loss across app + network + logs is one-way; push designs toward stronger nymity.
  - **PII as Toxic Waste:** Minimization > encryption > policy; eliminate unnecessary government-ID scan stores.
  - **Contextual Integrity PR diff trigger:** Review any PR introducing a new human actor, flow, or attribute against expected contextual norms.
  - **Pairwise unidirectional identifiers:** Prevent cross-context correlation across unrelated tenants/relying parties.
  - **STRIDE Non-Repudiation vs. LINDDUN Privacy:** Consciously resolve the conflict per flow — do not blindly log attributable proofs where deniability/anonymity is required, nor break legal audit where non-repudiation is mandatory!
- **AI / ML models as autonomous threat actors:** Model ML/AI components as autonomous threat actors (not passive code) needing deterministic policy guardrails, data-access bounds, and bias/distortion audits (`NIST ID.RA-P2`).
- **Accessibility compliance:** Web/UI slices target **WCAG 2.2 Level AA** (UK Equality Act 2010 / EU EAA, June 2025).

## 4. Explicit Assumptions, Boundary Objects & 4-Step Seam Reviews
- **Emergent full-lifecycle ownership vs. "Culture of No":** Security and reliability are **emergent full-lifecycle properties** (inception through decommissioning), not bolted-on gates. Replace siloed gatekeeper security/CAB teams ("Culture of No") with **shared lifecycle ownership**, **embedded security champions** inside delivery teams, and **automated self-service guardrails** (policy-as-code, CI scanners, paved-road templates) so the secure path is the fastest path.
- **Explicit Assumptions, Scope Docs & Early Design-Doc Checklist:** Maintain shared enterprise baseline assumptions + per-design exceptions (endianness, compatibility, security bar). Run an **early design-doc security/reliability review checklist** before coding, label dummy-data prototypes explicitly so they never ship to prod, define exact scope (backups, shared DBs, peer interfaces), and run **incremental delta reviews** on every non-trivial change.
- **Essential threat model & optimization shifts:** Compute inherent risk of the idealized design *before* comparing options — and re-evaluate whenever optimizations (e.g., caching sensitive data at CDN/edge!) shift the threat model.
- **Whole-system DFDs & Entry/Exit Boundary Objects:** Start top-down from DFDs with trust boundaries; remember in security semantics, **`trusted` = capable of betraying you** (minimize trusted components!). Compare `2+` candidate architectures early and record avoided insecure designs in ADRs. Bridge teams via lightweight Git-native **DFD/C4 diagrams → trackable tickets + explicit requirements/non-requirements** (not shelfware PDFs). Standardize baseline checklists while preserving peer-reviewed **artistry** for high-variance designs.
- **4-step Intersystem Seam Review (bugs cluster between services!):**
  1. Verify inbound/outbound validation contracts on both sides.
  2. Draw a deliberately imperfect joint DFD to provoke hidden assumption corrections.
  3. Deep-dive error-handling, retry, timeout, and recovery edge cases across the seam.
  4. Pre-agree cross-team fix ownership *before* ship.
- **Last-Mile usability ergonomics:** Security controls must fit real developer/user workflows so teams don't disable or bypass them under friction.

## 5. Human-in-the-Loop Transitions & Activation Delays
Model humans *inside* distributed systems for high-impact state transitions (account recovery, payout destination change, MFA reset, admin role elevation): insert **intentional activation delays + multi-channel abort alerts** so legitimate owners can halt hijacked transitions before irreversibility.

## Temptation / Bug -> Exact Failure / Attack Trace -> Sound Fix
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Edge/BFF authN only; `Order` trusts mTLS caller implicitly | User B requests `/orders/12345` (User A's); BFF calls `Order` using service identity → `Order` dumps A's PII (**Confused Deputy**). | Propagate `RFC 8693` scoped JWT (`sub`/`aud`/`act`); enforce `order.ownerId == jwt.sub` inside `Order`. |
| Long-lived JWTs across public edges w/o revocation check | Compromised `<opaque-token>` stays valid for hours/days after logout or termination; central kill switch fails. | Opaque token + introspection at public edge, short-lived JWT (`5–15 min`) internally, DPoP/mTLS, global revocation SLA. |
| Bolting "emergency override/backdoor" onto auth engine | Bypasses audit & SoD, adds `+14` STRIDE threats, draws high-tier attackers, widens insider risk. | Single reference monitor; break-glass via time-boxed, dual-approved (`approver != creator`), audited workflow. |
| Collecting full PII & planning "we'll anonymize later" | Secondary logs/SDKs/backups leak raw PII; future acquirer (`Org_Tomorrow`) repurposes store beyond consent. | 7-step PbD starting from zero; `ARCHITECT` (`Minimize`+`Separate`) + irreversible TTL/`Exclude`/E2E. |
| Caching private authenticated responses at shared edge | Optimization silently breaks threat model — User B receives User A's cached profile (`Cache-Control` leak). | Re-run threat model on every cache optimization; `Cache-Control: private, no-store` on sensitive responses. |
| Shared symmetric HMAC key across 10 internal microservices | Single compromised pod can forge requests impersonating *any* peer and defeat non-repudiation. | Asymmetric **mTLS (`RFC 8705`)** / per-service workload identity + short-lived JWTs via JWKS. |
| Using TLS 1.3 0-RTT on `POST /transfers` | Captured 0-RTT ClientHello replayed by network attacker → duplicate money transfer pre-handshake. | Disable 0-RTT on non-idempotent routes; reject with **`RFC 8470` `425 Too Early`** + `Idempotency-Key`. |
| Same-person create + approve on payouts / instant MFA swap | Compromised single account creates & approves fraudulent payout and rotates email instantaneously. | Clark-Wilson dynamic SoD (`approver != creator`) + Activation Delay + multi-channel abort alert. |

## Concrete Standards Anchors
- **Auth / Transport:** `OAuth 2.1 / RFC 9700`, `RFC 8693` (Token Exchange + `act`), `RFC 8725` (JWT BCP), `RFC 9449` (DPoP), `RFC 8705` (mTLS), `RFC 8446` (TLS 1.3), `RFC 8470` (`425`), `RFC 9106` (Argon2id), `NIST SP 800-63B-4`.
- **Privacy / Modeling:** `NIST Privacy Framework` (`ID.RA-P2`), `STRIDE`, `LINDDUN`, `WCAG 2.2 AA`, `gitleaks`/`trufflehog`.
