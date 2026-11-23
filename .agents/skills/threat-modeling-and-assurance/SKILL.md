---
name: threat-modeling-and-assurance
description: >-
  Run software-centric threat modeling, Security Design Reviews (SDR), intersystem seam reviews,
  Bug Bar/DREAD triage, security verification, and incident forensics on Kotlin/JVM backends. Use
  for DFDs, STRIDE, Attack Trees, acquired-code audits, risk registers, security economics,
  patch/CVE readiness, paired/negative/canary/SAST testing, adversarial ML, or postmortems. Not
  for coding HTTP/JWT/crypto controls (use backend-security) or privacy (use privacy-and-human-factors).
---

# Threat Modeling, Security Design Reviews & Assurance

Principal-level execution spec for threat modeling, Security Design Reviews, risk governance, security economics, verification, operational monitoring, and forensic readiness.

## Activate When
- **Threat modeling & architecture reviews:** New features, APIs, integrations, schema/auth changes, DFDs, STRIDE-per-Element/Interaction, Attack Trees, or comparing candidate architectures.
- **Reviews & seams:** 6-stage SDR, cross-service/cross-team Intersystem Seam reviews, acquired/3rd-party code adoption audits, or blocking structural anti-patterns.
- **Triage, economics & patch readiness:** Bug Bars vs. non-additive DREAD, Accepted/Transferred risk registers, incentive/liability alignment, CVE triage/patch readiness, or vendor certification audits.
- **Verification, monitoring & forensics:** Paired security tests, exhaustive deny-matrices, canary leak scanners, correlated-bug SAST rules, adversarial ML guards, log corroboration, forensics, or postmortems.

Sibling boundaries: `backend-security` (HTTP/parsing, AuthN/AuthZ, structural coding, applied crypto/KMS/ops), `privacy-and-human-factors` (PbD, FAIR privacy, de-ID, accounts, ceremonies).

## Tie-Breaker Order (Apply Strictly on Conflict)
1. **Tracked Engineering Artifacts > Prose Reports.** Every threat above the bar becomes a tracked bug, requirement, External Security Note (ESN), or automated test — never a standalone PDF/report.
2. **Minimal TCB & Structural Class Elimination > Trying to Out-Test Complexity.** Empirical testing decays as $k/t$; eliminate bug classes structurally and shrink the Trusted Computing Base before adding test volume.
3. **Pragmatic Incremental v1 Security > Cleartext Waiting for Perfection.** Ship sound TLS/AEAD v1 with versioned upgrade paths rather than blocking on a heavy v2 design and launching cleartext.
4. **Breadth-First 1st-Order Closure > Deep 4th-Order Hardening.** Close every 1st-order threat across all trust boundaries (low->high, high->low, and datastore->process) before chasing exotic chains.

## Pre-Work Algorithm
### Mode A: Threat Modeling / Security Design Review
1. **Model software top-down first (Git DFD):** Draw processes, stores, caches, and one-way flows across all 6 socio-technical boundaries; eliminate sinks, miracles, and black holes; expand every `"sometimes"`/`"also"` fallback path.
2. **Open ONLY the matching reference(s) below** — never load both files if only one phase applies.
3. **Elicit threats systematically:** Run STRIDE-per-Element + STRIDE-per-Interaction (especially datastore->process second-order T/D/E and synchronous outbound DoS) + OWASP API Top 10 (2023) + 2nd-pass mitigation-bypass analysis.
4. **Separate brainstorm from triage & functional review:** Classify via deterministic Bug Bar (or non-additive T-shirt DREAD); file tracked bugs (`is_security_bug`, `found_by=threatmodel`), ESNs, and explicit Non-Requirements.
5. **Verify pre-ship conformance & paired tests:** Confirm running code matches the DFD and every addressed threat has >=2 automated tests (repro + bypass/encoding variant).

### Mode B: Auditing Seam / Verification / Incident Postmortem
1. **Inspect intersystem seams & incentives:** Verify inbound/outbound contracts, joint cross-service DFD, error-recovery edge cases, and who pays for controls vs. who bears failure cost.
2. **Audit verification rigor:** Check for regression-before-fix, exhaustive deny-matrices, canary leak scans, correlated-bug SAST rules, and business-impact reconciliation telemetry.
3. **Close escapes systemically:** Classify both TM failure mode (elicitation / modeling fidelity / triage) and systemic root cause to drive permanent CI gates and checklist updates.

## Binary Gates (Must Pass)
- [ ] **Git DFD & STRIDE Closure:** Software-centric top-down DFD in VCS with zero sinks/miracles/unmodeled `"sometimes"` fallbacks across low->high and high->low boundaries; STRIDE-per-Element/Interaction + OWASP API Top 10 + 2nd-pass bypasses closed breadth-first into tracked bugs, ESNs, and Non-Requirements; re-verified pre-ship.
- [ ] **SDR, Seams & Anti-Pattern Gate:** SDR separated from functional review and brainstorm separated from triage; 4-step Intersystem Seam review on cross-service boundaries; acquired/3rd-party code surface audited before adoption; zero Confused Deputy, Backflow of Trust, open Third-Party Hooks/backdoors, or Unpatchable Components; parallel diverse reviews + Hazard×Mechanism/FMEA coverage.
- [ ] **Triage, Risk Registers & Patch Readiness:** Deterministic Bug Bar (or non-additive T-shirt DREAD); zero PoC demand before fixing real flaws; business-only Accepted Risk register (with invalidation triggers) and completed Transferred Risk register; incentive/liability check (zero moral-hazard user liability dumping); centralized dependency inventory + 4-part patch readiness (<=4h CVE triage, never frozen by accreditation) + relying-party hostile review over vendor-paid badges.
- [ ] **Verification, Telemetry & Forensics Gate:** >=2 paired tests/threat (`tmtest`: repro + bypass), negative test per security branch, exhaustive deny-matrix on ops/authZ deltas, parser-oracle fuzzing, regression-before-fix + variant hunt + correlated-bug SAST rule promotion (Detekt/Semgrep/CodeQL), integration canary leak scanner, 80%-memory headroom & `INT_MAX`/Y2K38/partner-cert expiry alerts; 4 monitoring pillars (Change + Signature + Anomaly + Business-Impact Reconciliation) + deterministic bounds under ML; corroborated evidence (no punitive action on raw logs), tamper-evident hostile-audit-ready forensics, and dev->prod one-way release gate.

## Hard NEVER Guards
- **NEVER** deliver a standalone threat-model PDF/list without tracked bugs/tests, start TM by "enumerating all assumptions" or "listing all assets," mix brainstorming with triage, rely on unsupported *"think like an attacker"* prompts, bikeshed STRIDE labels, or combine SDR with functional review.
- **NEVER** sum numerical DREAD scores, close parser bugs with `"mitigated by fuzzing/pentest"`, demand a working PoC before fixing a real vuln, accept risk on behalf of end users, dump fraud/signature liability onto users without a Trusted UI, or ship cleartext v1 waiting for perfect v2.
- **NEVER** trust vendor-paid certification badges (`EAL4+`, `FIPS 140` hardware-only, `SOC 2`) or formal proofs alone as end-to-end security, freeze patching for accreditation, try to out-test a bloated TCB, or allow solo self-review on trust-boundary changes.
- **NEVER** act punitively on uncorroborated raw third-party logs, assume computer logs are infallible without hostile-audit readiness, rely on serial human checklists as independent multipliers ($p^k$), incentivize raw threat-count or `"fewer security patches"` KPIs, silently patch without correlated-bug SAST sweeps, or bypass dev->prod one-way release separation.

## Routing Table (Open Only What Applies)
| Task or Assurance Boundary | Open Reference |
|---|---|
| Software-centric DFDs, 6-layer socio-technical boundaries, 5-pillar Policy/Mechanism/Assurance/Incentives/Usability, Four Questions, STRIDE-per-Element/Interaction, Attack Trees, Entry/Exit Boundary Objects, 6-stage SDR, 4-step Intersystem Seams, acquired-code surface audit & 5 anti-patterns | [references/threat-modeling-and-sdr.md](./references/threat-modeling-and-sdr.md) |
| Security economics/incentives, deterministic Bug Bars vs. non-additive DREAD, Accepted/Transferred registers, LangSec vs. fuzzing, 4-part patch readiness (<=4h CVE SLA), dev/prod gate, paired/negative/exhaustive-deny/canary/SAST testing, 4 monitoring pillars, Adversarial ML, empirical testing & cert limits, forensics & postmortems | [references/assurance-economics-and-forensics.md](./references/assurance-economics-and-forensics.md) |
