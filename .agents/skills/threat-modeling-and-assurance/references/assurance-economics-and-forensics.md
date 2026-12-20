# Security Economics, Risk Triage, Verification, Assurance & Forensics

Concrete rules for incentive alignment, Bug Bar/DREAD triage, patch readiness, paired/negative/canary/SAST testing, monitoring pillars, adversarial ML, assurance limits, and forensic readiness.

---

## 1. Security Economics, Risk Triage & Supply-Chain Readiness

- **Incentive & Liability Alignment Check:**
  - Always ask *"who pays for the control vs. who bears the cost of failure?"*
  - Guard against principal–agent divergence, information asymmetry (lemons market), **moral hazard / liability dumping** (dumping fraud or signature liability onto end users breeds staff carelessness and increases total fraud), concentration risk, unowned-standard neglect, threat inflation / security theater, and non-zero optimal risk (excessive friction drives users away).
  - Treat spreadsheet ALE estimates as rough heuristics, never scientific truth (insurance fails on correlated global risks).
- **Deterministic Bug Bar (Default) vs. Non-Additive DREAD:**
  - Apply standard controls immediately without formal risk meetings (e.g., binding `127.0.0.1`).
  - Default to a **deterministic Bug Bar** (shared severity table with concrete impact criteria + examples tightening toward launch).
  - **NEVER sum numerical DREAD scores** (subjectivity hides `XL` Damage + `XL` Affected Users behind `M` Reproducibility). When DREAD helps triage a complex bug, score its 5 dimensions strictly as **independent, non-additive T-shirt sizes (`S/M/L/XL`)**.
- **Vulnerability Chains, Entropy & No PoC Gate:**
  - Minor bugs near critical assets chain with future features into full exploits; race conditions fall to attacker automation. **Default to "just fix it"** and **never demand a working PoC** before fixing a real vulnerability. Challenge *"no one would do that"* with *"if there's a real-world precedent, will you fix it?"*
- **Accepted vs. Transferred Risk Governance:**
  - You may **Accept** ONLY organizational risk (**NEVER** end-user/customer risk) with named executive sign-off and explicit **invalidation triggers** in a totalable Accepted Risks Register.
  - **Transfer** requires explicit disclosure (ESN / ToS / user-tested NEAT warning) tracked in a Transferred Risks Register (not closed until user testing/docs complete).
  - **Partial mitigation levers:** make harm *less likely*, *less severe*, *undoable*, or *tamper-evident*.
  - **Wait-and-See Disqualifiers:** Ban "wait and see" for physical safety, shipped client/hardware products, or unmonitored systems lacking a pre-built response lever. Avoid arms races structurally; if trapped, preserve **Last-Mover Advantage** + pre-staged roll-forward mitigations.
- **Fuzzing Is Not a Mitigation (LangSec):** Fuzzing plateaus while attacker effort stays constant. Real parser mitigations: non-Turing-complete unambiguous single-encoding formats, memory-safe languages, explicit FSM parsers, and idempotent canonicalization loops (`canonicalize(x) == x`).
- **Code Hygiene, 4-Part Patch Readiness & Dev/Prod Gate:**
  - Mandatory braces/parentheses; zero-noise compiler/linter warnings (`-Wmisleading-indentation`, unreachable code); concise **"why-not-to-remove"** comments paired with tests; unmistakable escape-hatch names (`unsafeRawSql`).
  - **Centralized Dependency Inventory & <=4h (24x365) CVE Triage SLA:** Maintain **(1) Monitoring** (VDP/`security.txt` RFC 9116, **ISO/IEC 29147** CVD, SCA, vendor/OSS advisories), **(2) Repair** (bus-factor >1, full CI test + TM update even in emergencies, **separate urgent security patches from budget/change freezes**), **(3) Distribution** (fast automated canary/rollout beating patch-differs — never freeze patching for static accreditation), and **(4) Reassurance** (pre-drafted tiered comms; repeat breaches drive severe customer churn `~2% [1st] -> ~30% [2nd] -> ~100% [3rd]`). **Publish security posture (CVE counts / open-vulnerability transparency) as a first-class reliability metric** — never hide security incidents from the reliability narrative. Guard against **security-scanner allowlist bloat** (require owners, expiry dates, and periodic review on every suppression).
  - Verify SBOM/checksums/signatures (integrity != bug-freedom); never use *"fewer security patches"* as a KPI.
  - **Staffing & Ownership:** Use fewer stronger engineers for weakest-link implementation and broader parallel reviewers for sum-of-efforts verification; enforce **"if you wrote it, you fix it"** ownership + open-outcry bug reviews promoting every discovered flaw into a **custom SAST rule (Detekt/Semgrep/CodeQL)** sweeping correlated siblings codebase-wide.
  - **Dev/Prod Separation & Traceability:** Enforce strict network/account separation bridged ONLY by a **one-way artifact release gate** (threat-model dev/CI itself: source & signing keys). Every prod deploy must trace to an authenticated person, passing automated tests, human signoff, and a tested rollback.

---

## 2. Security Verification, Monitoring & Adversarial ML

- **Paired, Negative & Exhaustive-Deny Testing (`tmtest`):**
  - Write **>=2 automated tests per addressed threat**: (1) baseline exploit repro, (2) mitigation-bypass / encoding-variant test (`%61%6C%65%72%74%0A`).
  - Write negative rejection tests for **every** security `if`/branch (catches duplicated-statement / early-return auth skips), off-by-one boundaries (`min-1`, `min`, `max`, `max+1`), exception paths via DI, and **exhaustive negative deny-matrix tests** on ops/authZ deltas (test the *entire* denied set, not a single sample).
  - **Parser-Oracle & Glass-Box Pen Testing:** Feed generated outputs across all ASCII punctuation into a real parser asserting round-trip equality. Prefer **glass-box pen testing** (sharing code + threat models) with upfront scope alignment.
- **Regression-Before-Fix, Variant Hunting & Canary Leak Scanning:**
  1. Write the failing repro test **before** implementing any security fix, generalize beyond the single PoC, and **variant-hunt the entire codebase** for sibling flaws before shipping.
  2. **Integration Canary Leak Scanner:** Inject distinctive synthetic canary secrets/PII in integration tests and scan **all** non-confidential outputs (logs, errors, temp files, caches, responses) — fail CI on any match.
- **Availability Headroom, Horizon Alerts & 4 Monitoring Pillars:**
  - Extrapolate nonlinear runtime (`T(N)` vs. `T(N+1)`) to `max_valid_length`; run integration tests at **80% prod memory** (>=20% headroom); alert on **time-to-exhaustion**, `INT_MAX` wraparound, **Y2K38**, and **partner TLS cert expirations**.
  - **Four Monitoring Pillars:** Combine *Change*, *Signature*, *Anomaly* (accounting for recurring spikes like quarter-end jobs), and **Business-Impact Reconciliation** (ledger vs. shipped inventory catching negative-quantity exploits). Map telemetry against **MITRE ATT&CK** non-sequential attack transitions — close empty blind-spot columns and cut dead tools.
- **Adversarial & Autonomous ML Guardrails:** Treat ML/AI models both as **second-order attack surfaces** (causative poisoning -> FN = **Integrity** failure; exploratory alert flood -> FP = **Availability** failure blinding SOC; extraction = **Privacy** failure) AND as **autonomous threat actors** whose optimization can violate privacy or distort outcomes -> always layer deterministic hard invariants (rate limits, AuthZ, policy guardrails, DB constraints) underneath and audit inputs/outputs for bias/distortion (`NIST ID.RA-P2`).

---

## 3. Empirical Assurance Limits, Certification Skepticism & Forensics

- **Empirical Testing Limits & Minimal TCB:**
  - Failure probability under random testing decays slowly as $k/t$ ($\text{MTBF} \approx t/k$ — reaching $10^6$h MTBF requires ~$10^6$h of testing); migrating complex software to a new runtime environment triggers a spike of latent bugs; rare code paths contribute equally to failure rate; parallel testers beat serial testers.
  - In large complex codebases ($10^6$ bugs), a defender testing 10,000× longer overlaps only **~1%** of attacker-found bugs.
  - **Only two structural escapes:** (1) **eliminate bug classes structurally** (memory-safe languages, parameterized queries, type-safe APIs) and (2) **keep the TCB radically small**.
- **Formal Proofs & Open-Source Limits:**
  - Formal proofs miss broken external assumptions, model idealizations, and cross-component seams (*"provably secure"* never guarantees real-world security alone).
  - Open source helps attackers and defenders roughly equally for independent bugs; openness wins via **correlated-bug class fixes** and credible 90-day coordinated vulnerability disclosure (CVD).
  - Treat bug-seeding estimates as optimistic lower bounds only; automated regression CI is mandatory (without it, ~15% of fixes introduce/revive bugs and ~20% return on rewrite).
- **Vendor-Pays Certification Skepticism & Hostile Review:**
  - Never trust vendor-funded badges (`EAL4+`, `FIPS 140` hardware-only, `SOC 2`, `ISO 27001`) without auditing the exact Protection Profile / Target of Evaluation (TOE) scope, verifying post-evaluation vulnerability disclosure, and ensuring updates do not void assurance.
  - Prefer **relying-party-incentivized hostile review** (rotating external red teams, bug bounties, competitive auditors) + periodic drills to defeat the ~7-year complacency cycle.
- **Intelligence vs. Legal Evidence, Structured Logs & Hostile-Audit Forensics:**
  - **Durable structured event logs vs. TSDB metrics:** Statistical time-series metrics cannot satisfy audit, compliance, or forensics — **structured event logging is strictly higher compliance** (durable, queryable, heavier VPC/on-prem retention burden) and serves as the authoritative record; never rely on metrics alone.
  - Never take punitive action on uncorroborated raw third-party payment, IP, or telemetry logs (treat raw signals as corroborative intelligence, not standalone proof).
  - Reject any presumption that internal computer logs are infallible — design tamper-evident, business-course audit logs capable of surviving hostile third-party expert inspection, maintain live-RAM forensic playbooks and **remote forensic agents** for volatile malware / FDE+TPM hosts, and operate **out-of-band IR OpSec + break-glass access** (do not coordinate compromises over an untrusted primary plane; treat **human operators as SPOFs**).
  - **Cross-tenant PII breach containment:** Execute **immediate full shutdown / isolation** of affected exposure paths on confirmed active cross-tenant PII breach rather than leaving bleeding endpoints live for gradual debugging.
- **Closed-Loop Blameless Postmortems:** Operate a **blameless Just Culture** for postmortems and **scrub all PII** from postmortem docs/tickets. Never incentivize raw threat-count KPIs (Goodhart gaming). After every escape, classify both (a) *TM failure mode* (**elicitation** vs. **modeling fidelity** vs. **triage/loss**) and (b) *systemic root cause* (bespoke known vs. attacker-found, COTS/FOSS patch lag `<=1yr`/`>1yr`/EOL, insecure default config, intrinsic feature abuse, or deception) to drive permanent systemic fixes.

---

## 4. Failure Trace Reference

| Temptation / Bug | Exact Attack / Failure Trace | Sound Fix |
|---|---|---|
| Close parser bug with `"mitigated by fuzzing"` or punt "unreachable" P3 bug | Fuzzer plateaus while attacker exploits nested encoding; P3 bug chains with later editable field into full exploit. | LangSec unambiguous format + FSM + idempotent canonicalization; fix fragility near critical assets without demanding PoC. |
| Sum numerical DREAD scores | `XL` Damage averaged down by `M` Reproducibility -> critical vulnerability mis-triaged as medium. | Default to deterministic Bug Bar (or independent non-additive T-shirt DREAD). |
| Happy-path tests only, single negative check, or no canary leak scan | Duplicated branch skips TLS/auth verify; `POST /admin/` bypasses single `GET /admin` test; refactor logs raw `<user-password>`. | Paired `tmtest` (>=2/threat), exhaustive negative deny matrix, mandatory braces, zero-noise warnings, CI canary leak scanner. |
| Deploy ML detector or Wait-and-See without impact reconciliation | Attacker poisons baseline (FN) or floods SOC alerts (FP), or exploits negative quantities undetected for months. | Layer deterministic hard controls under ML; enforce Change+Signature+Anomaly+Business-Impact Reconciliation + kill switches. |
| Trust vendor-paid `EAL4+`/FIPS-hardware/`SOC 2` badge or try to out-test a bloated TCB | Narrow TOE/hardware cert ignores exposed APIs; accreditation freezes patching; 10,000× testing hits only ~1% of attacker bugs. | Audit exact PP/TOE scope + run relying-party hostile reviews; minimize TCB + eliminate bug classes structurally; promote correlated-bug SAST rules. |
| Act punitively on raw 3rd-party logs or assume internal logs are infallible | Stolen-card/IP records trigger wrongful actions; buggy internal logs collapse under hostile expert inspection. | Require independent corroboration; build tamper-evident logs able to survive hostile inspection + live-RAM forensic playbooks. |
