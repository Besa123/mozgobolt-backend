---
name: privacy-and-human-factors
description: >-
  Design and audit privacy engineering, PII de-identification, account lifecycles, biometrics, and
  human-in-the-loop security ceremonies on Kotlin/JVM backends. Use for Privacy by Design, FAIR
  privacy risk, consent/dark patterns, GPS/location PII, statistical disclosure, BMA record
  splitting, non-1:1 accounts, atomic termination, account recovery, Passkeys/ceremonies,
  anti-scamicry emails, or admin/config UX. Not for HTTP/JWT/crypto rules (use backend-security).
---

# Privacy Engineering, Accounts & Human-Factors Ceremonies

Principal-level privacy engineering, identity-lifecycle, and human-factors execution spec for backend services (especially GPS/location tracking, multi-role accounts, and consent-bearing APIs).

## Activate When
- **Privacy design & PII flows:** Adding/exposing personal or inferred data (GPS traces, logs, analytics, partner APIs), privacy risk assessment, retention/deletion, or AI/ML personalization.
- **De-identification & record isolation:** Analytics queries, search/autocomplete indexing, multi-tenant or sensitive-record ACL splitting, hashing/tokenizing PII, or PET selection.
- **Account lifecycles & recovery:** User/company/shared account schemas, PK/name modeling, auth/recovery attribute changes, account deletion/termination, biometrics, or password/reset flows.
- **Human ceremonies & UX:** Security emails/SMS, consent banners, destructive admin/ops prompts, warning dialogs, or RBAC/blocking configuration controls.

Sibling boundaries: `backend-security` (HTTP/parsing, JWT/OAuth2/mTLS, RBAC/ABAC/capabilities, applied crypto/KMS), `threat-modeling-and-assurance` (DFDs, STRIDE, SDR, Bug Bars, forensics).

## Tie-Breaker Order (Apply Strictly on Conflict)
1. **Structural Minimization & Irreversibility > Policy Promises.** Exclude, strip, or TTL-destroy toxic PII by architecture before relying on ACLs, notices, or vendor promises that future management can reverse.
2. **Individual Harm Prevention > Organizational Convenience.** Model singular legitimate actors (your org, hosting provider, support staff, governments) and all 4 at-risk roles; absence of tangible harm never excuses moral privacy harm.
3. **Zero-Friction Safe Defaults > User Self-Help.** Never offload privacy or security onto notices, KBA, manual key checks, or reflexive warnings; condition safe behaviors and enforce Accept=Reject parity.
4. **Symmetric Assurance Across Every Channel > Primary-Path Polish.** Recovery, attribute edits, offboarding, fallback auth, and extrinsic blocks (REST + SSE + jobs) must match or exceed primary-path security.

## Pre-Work Algorithm
### Mode A: Designing or Implementing
1. **Start from zero fields & 4 at-risk roles:** State candid purpose; verify Legitimacy, Appropriateness, and Adequacy across First-party consumers, First-party providers, Other parties, and Bystanders (plus high-risk subgroups).
2. **Open ONLY the matching reference(s) below** — never load all 3 files for a narrow change.
3. **Draw Interaction + Relationship diagrams before locking DFDs:** Include hosting/infra access logs, future-management threat (`Org_Tomorrow`), and autonomous AI/ML actors; audit all 23 info categories including inferred GPS attributes.
4. **Apply controls strictly in order:** `ARCHITECT` (Minimize/Separate) -> `SECURE` (Hide/Abstract) -> `SUPERVISE` (Enforce/Demonstrate) -> `BALANCE` (Inform/Control).
5. **Verify running code & dual UX scenarios:** Confirm TTLs, nonces, and log redaction actually hold in code; test human ceremonies under both benign and malicious habituated scenarios.

### Mode B: Auditing or Reviewing Existing Code
1. **Diff every PR for Contextual Integrity shifts:** Flag any new human actor, outbound data flow, personal/inferred attribute, search index feed, or changed transmission principle.
2. **Load only the reference(s) matching the boundaries touched** (PbD/consent, de-ID/BMA, or accounts/ceremonies).
3. **Report concrete privacy/ceremony failures:** State violated invariant, exact re-identification/takeover/dark-pattern trace, and structural fix.

## Binary Gates (Must Pass)
- [ ] **Zero-Based PbD & Control Order:** Every collected/inferred attribute maps to an explicit Goal or Quality Attribute; controls exhaust `ARCHITECT -> SECURE -> SUPERVISE -> BALANCE` before relying on consent; living Risks & Controls Doc maintained and verified against running code.
- [ ] **Record Isolation & Statistical Bounds:** Sensitive PII split into dedicated BMA ACL aggregates (admin != sensitive PII) with bulk-read/break-glass/volume/honey-trap alerts; private fields physically excluded from public search/autocomplete; statistical queries enforce `t <= |Q| <= N - t` (`t >= 3`) or $(\epsilon, \delta)$-DP; quasi-identifiers coarsened (`Summarize`/`Perturb`) and `Dissociate` always paired with `Mix`.
- [ ] **PII Crypto & Logging:** Zero bare or DB-salted hashes on finite-domain PII (use KMS-keyed `HMAC-SHA256` or probabilistic AEAD); PII read access logs paired with periodic anomaly `Audit` + `Report`; STRIDE Non-Repudiation vs. LINDDUN privacy conflict resolved explicitly.
- [ ] **Unconditional Consent & Anti-Dark-Patterns:** Separate notice acknowledgement from purpose-specific unconditional `PurposeConsent`; Accept=Reject visual/interaction parity; zero tying, pre-checked boxes, Shadow Profiles, or Immortal Accounts; purpose-bound TTL deletion & post-*Schrems* transfer guards.
- [ ] **Account & Recovery Symmetry:** Immutable internal UUID PKs + single opaque Unicode `full_name`; zero national-ID PKs/auth; per-field provenance + sticky user override tombstones; auth/recovery edits require auth >= target privilege + old/new alerts + ~30-day elevated risk; atomic termination revokes all tokens/SSE/jobs/recovery + full cross-table `Destroy` + non-recycled handle; 128b+ single-use hashed recovery tokens + cooldown + zero KBA; local-only FIDO2/WebAuthn biometrics (no 1:N auth, no similarity scores).
- [ ] **Ceremonies, Anti-Scamicry & Config UX:** End-to-end ceremony swim lanes; never `autocomplete="off"`; first-party domains on all security emails (zero 3rd-party click trackers, zero artificial urgency, in-app Path to Safety); NEAT+SPRUCE warnings + typed-slug forcing functions on destructive ops; dry-run effective-permissions previews + central extrinsic REST/SSE enforcement.

## Hard NEVER Guards
- **NEVER** offload privacy to user self-help/legalese notices, start from "collect all and trim toxic," equate missing controls with risk, or excuse moral privacy harm because tangible harm is absent.
- **NEVER** bare-hash OR DB-salted-hash finite-domain PII (`SHA-256(id || row_salt)`), dissociate tables without `Mix`, call utility datasets "anonymized," rely on query-size floors alone, or feed private attributes into public search/autocomplete indices.
- **NEVER** assume stripping names anonymizes quasi-identifiers (`DOB+gender+ZIP` = 63%–87%; 4 GPS points = 95%), use national IDs or human names as PKs/authenticators, or store gov ID scans without legal compulsion + exec sign-off.
- **NEVER** ask users to "consent to a privacy notice," tie unrelated data to core service, ship asymmetric Accept/Reject banners or dark patterns, log PII reads without periodic `Audit`, or deploy AI/ML actors without deterministic policy bounds + `NIST ID.RA-P2` distortion audits.
- **NEVER** transmit raw biometric templates over the network, expose biometric match scores, use 1:1 biometrics for 1:N auth, use KBA, store reversible passwords, or allow weaker auth to add an auth/recovery channel.
- **NEVER** terminate accounts via password change alone or partial delete, recycle account handles, set `autocomplete="off"`, use synced devices/VoIP/SMS as independent strong MFA, commit scamicry (3rd-party email click trackers or artificial urgency), or rely on voluntary unconditioned ceremony steps.

## Routing Table (Open Only What Applies)
| Task or Privacy / Human-Factors Boundary | Open Reference |
|---|---|
| 7-step Strategic PbD, FAIR Privacy Risk, ABC Severity, cascading risk, 4 at-risk roles, 23 info categories, Hoepman `ARCHITECT->SECURE->SUPERVISE->BALANCE`, Solove/RFC 6973/Contextual Integrity/LINDDUN, AI/ML & `Org_Tomorrow`, dark patterns & unconditional consent | [references/privacy-by-design-and-risk.md](./references/privacy-by-design-and-risk.md) |
| BMA 9-principle record splitting & alerts, 2D Privacy Plane & Nymity Ratchet, private search exclusion, quasi-identifiers (GPS/ZIP), statistical disclosure (`t<=|Q|<=N-t`, `n<N/4` trackers, `k`/`l`/`t`/`δ`, DP), finite-domain PII crypto (KMS HMAC/probabilistic AEAD), PETs & retention | [references/deidentification-bma-and-pets.md](./references/deidentification-bma-and-pets.md) |
| Non-1:1 accounts, UUID PKs/Unicode names, provenance overrides, symmetric attribute edits, atomic termination (REST/SSE/jobs), progressive backoff & factor independence, biometrics 1:1 vs. 1:N (`1,609` bound), recovery & 6 personas, security ceremonies, Passkeys/CSC, anti-scamicry, NEAT+SPRUCE & 5W1H config UX | [references/accounts-biometrics-and-ceremonies.md](./references/accounts-biometrics-and-ceremonies.md) |
