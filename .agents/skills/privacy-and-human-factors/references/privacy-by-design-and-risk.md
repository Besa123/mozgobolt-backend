# Privacy by Design, Risk Modeling & Consent Architecture

Concrete rules for zero-based Privacy by Design (PbD), FAIR privacy risk modeling, ordered Hoepman controls, contextual integrity, autonomous AI/ML privacy actors, and anti-dark-pattern consent design.

---

## 1. Why Self-Help Fails & The Privacy Threat Lens

- **Five Forces Defeating User Self-Help (Never Offload Privacy to Notices):**
  1. *Asymmetric Information* (opaque backends and legalese vs. plain reading levels).
  2. *Asymmetric Time* (~76 days/yr to read notices — bandwidth collapse).
  3. *Asymmetric Power* (take-it-or-leave-it terms).
  4. *Endowment Effect* (users undervalue privacy under privacy-hostile defaults).
  5. *Hyperbolic Discounting* (underweighting future harm vs. immediate convenience).
  - Embed privacy into architecture so it is inseparable from functionality (e.g., constrained enums blocking inadvertent free-text PII, E2E public-key routing, mandatory audit-proxy paths).
- **Privacy Lens vs. Security Lens:** Security models anonymous external threat communities attacking the org; privacy models **singular legitimate actors** individually (your org, hosting provider, billing/SMS vendor, support/repair staff, governments) where the **individual** is the primary victim (negligent stewardship = `Insecurity`).
- **Moral Harms Are Independent of Tangible Consequences:**
  - *Information Processing:* `Aggregation`, `Insecurity (C/I/A)`, `Identification`, `Secondary Use`, `Exclusion`.
  - *Information Dissemination:* `Breach of Confidentiality`, `Disclosure`, `Exposure`, `Increased Accessibility`, `Appropriation`, `Distortion`.
  - *Collection (non-information — data ancillary):* `Surveillance`, `Interrogation` (harm occurs in *asking*).
  - *Invasion (non-information):* `Intrusion` (spam, sending crowds to homes without PII), `Decisional Interference` (incl. coercion/blackmail).
  - *Tangible Consequences:* Subjective (`Psychological` anxiety/loss of trust *by* person, `Behavioral` self-censorship — can trigger even without an actual violation) and Objective (`Lost Opportunity`, `Economic Loss`, `Loss of Liberty/Life`, `Social Detriment` loss of trust *in* person — occurs even if fully automated). **Absence of tangible harm (e.g., undiscovered covert tracking) is NEVER exculpatory.**
- **Complementary Privacy Frameworks:**
  - Audit **Identifier Creation** as a root privacy event; apply **RFC 6973** privacy guidance.
  - **Contextual Integrity PR Diff Gate:** Any PR or DFD change adding a human actor, outbound data flow, personal/inferred attribute, or changed transmission principle is a prima facie violation requiring explicit review.
  - **LINDDUN + Unidirectional Pairwise IDs:** Resolve **STRIDE Non-Repudiation vs. LINDDUN privacy** explicitly per flow; emit distinct pairwise identifiers per relying party to block cross-context correlation.

---

## 2. Role-Based Actors, Interaction Diagrams & FAIR Privacy Risk

- **4 Universal At-Risk Roles (Model BEFORE DFDs):** Name 3–5 concrete human roles (never generic `"users"`, e.g., `Buyer`, `Vendor`, `SupportAgent`) across:
  1. *First-party consumer*
  2. *First-party provider*
  3. *Other party* (material to service, neither consumer nor provider — e.g., employees clocking in, gift recipients)
  4. *Bystander* (immaterial — e.g., people in background photos/audio, vehicle passengers, relatives)
  - Explicitly test **high-risk sub-populations** (children/elderly, IPV victims/witnesses/refugees, marginalized groups, employees under power asymmetry, public figures).
- **Scoping & Non-Obvious Threat Actors:**
  - Apply the **"But For" test** (include harms that wouldn't happen *but for* your service). Separate **Capacity** (system affordances — controllable via architecture) from **Capability** (skills/resources) and **Motivation** (incl. careless/curious/spiteful insiders). Separate **Proxies** (property, family, data) from deterministic **Agents**.
  - **Autonomous AI/ML Models = Independent Threat Actors:** Enforce deterministic policy guardrails underneath and run `NIST ID.RA-P2` distortion/bias audits.
  - **`Org_Tomorrow` (Future Management / Acquisition):** Model future leadership as a temporal threat actor requiring irreversible technical controls (`Exclude`/`Destroy` TTLs/E2E) today rather than reversible policy promises.
- **Interaction & Relationship Diagrams + 23 Info Categories:**
  - Draw **Interaction Diagrams** (solid = direct individual, dotted = proxy, dashed = both; bidirectional arrows exposing **hosting/infra access-log leaks** back to app devs) and **Relationship Diagrams** (controlling, negotiated bilateral, regulatory choke points) *before* locking DFDs, because DFDs miss *potentiality* (free-text fields silently capturing trauma/health PII).
  - Start with **all 23 personal info categories** (*External* [7], *Internal* [3], *Tracking* [3], *Social* [6], *Financial* [4], *Historical* [1]) — explicitly auditing **inferred** attributes (GPS traces reveal home/work, identity, routines, health/shifts) — and eliminate each via controls.
- **FAIR Privacy Risk Analysis & Cascading Risk:**
  - Reject (1) org-compliance myopia ignoring individual negative externalities, (2) equating missing controls (e.g., "unencrypted") with risk, and (3) uncalibrated Low/Med/High labels.
  - `Privacy Risk = Frequency [Attempt Frequency (Opportunity[actor×victim topology] × Motivation) × Vulnerability (Capability vs. Difficulty)] × Magnitude [ABC Severity + Tangible Consequence Risk]`.
  - Day-to-day: run the **6 Threshold Questions** (Opportunity? Motivation? Capability? Difficulty? ABC Severity? Tangible risk?); for executive trade-offs: run Monte Carlo ranges (Beta-PERT/Poisson) against Risk Tolerance.
  - **ABC Severity:** Moral severity decreases with **(A) Awareness**, **(B) Benefit** (legitimate benefit to affected individuals — **employment pay is NOT a privacy benefit**; never tie unrelated data), and **(C) Unconditional Consent**. Validate severity with real affected populations, not insulated teams.
  - **Cascading Risk Explosion:** Exposing raw identifiers in public/partner APIs explodes downstream `Opportunity` (`10M users × 7B public = 70Q`), multiplying risk by orders of magnitude (`100k -> 63M`) even at `0.0001%` motivation (e.g., nearby-user scraping apps).

---

## 3. 7-Step Zero-Based PbD Workflow & Ordered Controls

1. **Candid Purpose & Goals:** State the true purpose (avoid optimizing preconceived PII-heavy designs).
2. **Values, Quality Attributes & Service Integrity:** Separate core functional needs from quality attributes and service-integrity proof (e.g., timestamp vs. full identity signature).
3. **Proportionality:** Verify **Legitimacy** (useful to every at-risk group, incl. bystanders), **Appropriateness** (proper technology), and **Adequacy** (built properly); document value trade-offs.
4. **Minimal Info Needs (Start from ZERO):** Never "collect everything and trim toxic fields" (Compliance by Design). Add only fields mapped to a Goal (`G*`) or Quality Attribute (`Q*`), auditing incidental/SDK/inferred data.
5. **Apply Controls Strictly in Order — `ARCHITECT -> SECURE -> SUPERVISE -> BALANCE`** (prefer system-wide > **externally imposed** upstream minimization > internally imposed vendor promises):
   - **`ARCHITECT` (Lower Opportunity):** *Minimize* (`Exclude`, `Select`, `Strip` unused sub-fields post-input, `Destroy` immediately on inadvertent capture / TTL on task completion / user deletion — pair short authenticated deletion grace guard against rogue wipes with complete cross-table/payment/backup erasure) + *Separate* (`Distribute` to edge/client device, `Isolate` multi-tenant/purpose state).
   - **`SECURE` (Raise Difficulty):** *Hide* (`Restrict` AuthN/AuthZ, `Mix` randomize ordering & non-sequential IDs to defeat timing/volume inference, `Obfuscate` probabilistic AEAD / KMS `HMAC-SHA256`, `Dissociate` sever relational FKs post-task — **ALWAYS pair `Dissociate` with `Mix`** plus semantic label dissociation) + *Abstract* (`Summarize` coarsen to 100m/H3 cell or age bucket, `Group` counts, `Perturb` random upload delay/noise hiding speed or empty-home presence).
   - **`SUPERVISE` (Lower Motivation):** *Enforce* (`Create` technical policies via `purpose_id`/`retention_expires_at` & **false-negative-favoring entity resolution** to prevent Distortion, `Uphold` 4–6 concrete org privacy values mapped to NIST Privacy Framework, `Maintain`) + *Demonstrate* (`Record` access logs + design decisions, **`Audit`** periodic anomaly scans + out-of-band reviews — `Record` without `Audit` fails catastrophically, `Report`). Note: monitoring staff makes employees an at-risk group too.
   - **`BALANCE` (Lower Severity):** *Inform* (`Supply`, `Notify` incl. breach/scraping/anti-stalking alerts, `Explain` plain-language **privacy risks & consequences** across Timing × Channel × Modality × Control) + *Control* (`Consent`, `Choose` granular options like OS location modes, `Update` to fix Distortion, `Retract`).
6. **Review & Finalize:** Maintain an iterative developer-owned, privacy-expert-audited **Risks & Controls Document** (replacing retrospective checkbox PIAs) verified across all Solove harms.
7. **Implement & Monitor:** Verify running code matches design blueprints (zero drift: weak PRNG, zero IV, bypassed TTLs) and re-audit when assumptions shift.

---

## 4. Anti-Dark-Pattern & Unconditional Consent Rules

- **Zero Dark Patterns:** Ban *Privacy Zuckering* (labyrinthine settings), *Bad Defaults*, *Forced Registrations* (when unauthenticated privacy-link sharing or QR/short-code polling suffices), *Hidden Stipulations*, *Immortal Accounts* (obstructed/paid deletion), *Address Book Leeching*, *Shadow Profiles* (hidden non-user dossiers), *Information Milking*, System 1 button asymmetry, double-negative nudging, and decoy persuasion ordering.
- **Notice Acknowledgement != Consent & Zero Tying:** `"I accept the Privacy Policy"` is invalid as consent — store receipt acknowledgement (`PrivacyNoticeAcknowledgement`) separately from purpose-specific `PurposeConsent`.
- **Unconditional Consent Parity:** Never condition core service access on unrelated marketing/ad-tech sharing, never pre-check boxes, never prompt consent for strictly necessary cookies (inform & explain browser control), and enforce **visual/interaction parity** (`Accept` == `Reject` prominence on the same screen).

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack / Failure Trace | Sound Fix |
|---|---|---|
| Dissociate relational tables without `Mix`, or open partner API with raw IDs | Adversary aligns row order or sequential IDs to re-link records; partner API exposing nearby IDs enables stalking & explodes cascading risk (`100k -> 63M`). | Start from zero fields (PbD); strip IDs upstream; **always pair `Dissociate` with `Mix`** & CSPRNG IDs; apply `ARCHITECT -> SECURE -> SUPERVISE -> BALANCE`. |
| Log PII reads without auditing (`Record` only), or ignore hosting logs & `Org_Tomorrow` | Insiders peek at one record 400+ times undetected; hosting dashboard exposes IPs despite app exclusion; post-acquisition management monetizes archived data. | Close `Record + Audit + Report` with anomaly alerts; model bidirectional infra logs & `Org_Tomorrow` (irreversible `Exclude`/`Destroy` TTLs/E2E today). |
| Force `"Accept Privacy Policy"` for consent, tie marketing, or deploy unguarded ML recommender | Tying & dark patterns invalidate consent (Decisional Interference); ML recommender suggests ex-spouse's routes; fuzzy entity matcher triggers wrongful targeting (Distortion). | Separate notice acknowledgement from unconditional `PurposeConsent`; Accept=Reject parity; model AI/ML as threat actors (`NIST ID.RA-P2`); use false-negative-favoring entity resolution + `Update`. |
