# Software-Centric Threat Modeling, DFDs, STRIDE & Security Design Reviews

Concrete execution rules for adversarial threat modeling, software-centric DFDs, STRIDE-per-Element/Interaction, Attack Trees, 6-stage Security Design Reviews, intersystem seams, and structural anti-patterns.

---

## 1. Software-Centric Threat Modeling, DFDs & STRIDE

- **Adversarial Mindset, 6-Layer Boundaries & 5-Pillar Alignment:**
  - Defend against an adaptive adversary exploiting worst-case logic and timing (not random accidental faults).
  - Align **(1) Policy, (2) Mechanism, (3) Assurance, (4) Incentives, and (5) Usability** (both end-user and developer) across all **6 socio-technical layers**: `component -> OS/network -> applications -> IT ops -> internal staff -> external users` (certifications typically audit layers 1–2 while real breaches hit layers 5–6). Treat security as a **lifecycle property across every delivery, cloud, and IaC path** — organize controls across the **preventative / detective / responsive** triad and **NIST CSF** functions (`Govern`, `Identify`, `Protect`, `Detect`, `Respond`, `Recover`), shipping reusable approved patterns and automated tests alongside mandatory monitoring.
  - **Explicit Adversary Taxonomy & Fault-Model Gate:** Maintain an explicit adversary taxonomy plus **insider threat matrix** (opportunistic, targeted, malicious insider, compromised operator/credential). **Never assume crash-fault consensus (Raft/Paxos — honest-but-faulty nodes) resists Byzantine/adversarial participants** able to forge messages or deviate from protocol; require BFT + cryptographic authentication across untrusted domains.
  - Reject vague policy prose: maintain a concise **Security Policy Model** (<=1-page formal core) -> **Protection Profile** (implementation-independent requirements) -> **Security Target** (product evaluation mapping).
- **The Four Questions (Iterate at Project Start, Feature Iteration & Pre-Ship):**
  1. *What are we building?* (Top-down whole-system DFD, trust boundaries, scope, explicit Non-Requirements — bottom-up feature-only models fail to reconcile.)
  2. *What can go wrong?* (STRIDE-per-Element/Interaction, Attack Trees, OWASP API Top 10, Privacy review, 2nd-order bypasses of your own mitigations.)
  3. *What are we going to do about it?* (Standard platform/OS/crypto controls first; 5 risk options: *Avoid*, *Address*, *Accept*, *Transfer*, *Ignore [untenable]*.)
  4. *Did we do a decent job?* (Pre-ship model-to-reality conformance, paired tests, accepted/transferred registers, escape feedback loop.)
- **Start Software-Centric (Assets & Attackers Are Secondary):**
  - Model software components and data flows first — engineers understand software structure directly.
  - Asset lists (*things attackers want*, *things you protect*, *stepping stones*) and *"think like an attacker"* prompts lack a deterministic path to technical threats; use T-shirt asset sizing (`XL/L/M/S`, valuing customer/partner data >= proprietary data) and attacker personas (Motivation × Skill, plus **Expert Witness** for court-admissible audit systems) for **prioritization**, not Step 1.
  - **Comparative Design:** Sketch 2+ candidate architectures early to compare threat models before locking in; record rejected insecure designs in ADRs so teams never reinvent them.
- **DFD, Swim-Lane & State-Machine Invariants (Entry Boundary Object in Git):**
  - **Goldilocks Granularity:** Model processes, stores, caches, flows, and channels (subdiagrams <= process count; combine security-equivalent elements sharing boundary + tech + data; single sequential numbering; labeled boxes — never color alone due to colorblindness).
  - Use **one-way arrows** for asymmetric inbound/outbound impacts; **Swim Lanes** for channel-vs-message security or human ceremonies; **State Diagrams** to verify validation on every state transition.
  - **Threats Follow Data Deep Past Boundaries:** Trust boundaries cross **data flows only** at detailed level (split a DB/host if a boundary crosses it). Audit **both** low->high (privilege separation) and high->low (metadata leak / resource exhaustion) boundaries.
  - **Mandatory DFD Validation Checks:**
    1. **No data sinks** (show who consumes every data store), **no miracles / black holes** (every process has >=1 input and >=1 output; data never moves store->store without a process).
    2. **`"Sometimes"` / `"Also"` Rule:** Whenever describing a flow requires saying *"sometimes"* or *"also"* (e.g., *"sometimes TLS, sometimes HTTP fallback"*), draw BOTH flows and test whether an attacker can force the fallback.
    3. Record agreed facts wherever the team argued; verify key user stories walk cleanly without editing the diagram.
- **STRIDE Elicitation Rules (Mnemonic, NOT a Taxonomy):**
  - Never bikeshed whether a threat is Spoofing vs. Tampering — log it and keep moving. Record **already-mitigated threats** too (every existing control is a testable invariant). **Repudiation** lives at the business layer (*what verifiable evidence resolves honest or malicious disputes?*).
  - **STRIDE-per-Element Matrix** (`~5 * total_elements` heuristic: `6/Process + 3/Flow + 3.5/Store + 2/ExtEntity`):
    | DFD Element (Victim) | S | T | R | I | D | E | Key Backend Focus |
    |---|---|---|---|---|---|---|---|
    | **External Entity** | X | | X | | | | Account/client impersonation, customer dispute evidence |
    | **Process** | X | X | X | X | X | X | AuthN, state/mem tampering, audit, leaks/side channels, DoS, AuthZ/injection |
    | **Data Store** | | X | ? | X | X | | `?` = Log/audit stores (Repudiation); ACLs, DB/backup leaks, disk/IOPS saturation |
    | **Data Flow** | (X) | X | | X | X | | MITM/replay, sniffing/metadata, floods/preplay (`(X)` peer spoofing) |
  - **STRIDE-per-Interaction Blind-Spot Catchers:**
    1. **Inbound Data Store -> Process:** Triggers **Second-Order T/D/E** — poisoned DB/cache data corrupts process state, crashes workers, or executes code; validate on consumption, not only HTTP ingress.
    2. **Outbound Process -> Process / External Code:** **DoS applies iff the call is synchronous** (blocking caller pools/coroutines).
  - **Exit Criteria & Mitigation Order:** Target >=1 threat per checked cell **+ explicit security-requirements cross-check** (STRIDE alone can miss internal-DBA protection of sensitive columns!) **+ 2nd pass modeling bypasses of your own mitigations**. Close all **1st-order threats breadth-first** before 3rd/4th-order hardening. Ask *"what can an attacker do next?"*; never rely on "safer than peers" against automated exploits.
- **Attack Trees, Libraries & Exit Boundary Objects:**
  - **Attack Trees:** Default to **OR-trees** rooted at an attacker goal (mark AND gates explicitly); **prune without deleting** (annotate infeasible `I` + test ID to retain review evidence); keep <=1 page on a grid; harvest broadly, then assign 1–2 owners to organize.
  - **Libraries:** Pair STRIDE with **OWASP API Top 10 (2023)** per trust-boundary crossing (or CAPEC categories).
  - **Exit Boundary Objects:** Every threat above the bar MUST become a tracked bug (`is_security_bug`, `stop_ship`, `found_by=threatmodel|tmtest`, `risk_strategy`, `sign_off_owner`), requirement/Non-Requirement, or test (and for privacy flows, a living Risks & Controls Doc verified against running code). **A standalone PDF/threat list is NOT a deliverable.** Never start TM by *"enumerating all assumptions"* upfront — track `"I assume..."` items as they emerge and test them.

---

## 2. Security Design Reviews (SDR), Intersystem Seams & Anti-Patterns

- **Strict Review Separation:** Separate SDR from functional design review (insecure designs pass functional reviews) and separate divergent brainstorming from authoritative triage. Run preliminary SDR early, full **prelaunch SDR** before implementation/launch, and **incremental delta SDRs** on every connectivity, auth, schema, or design change.
- **6-Stage SDR Algorithm:**
  1. **Study:** Functional read, then 2nd "security hat" pass flagging leads.
  2. **Inquire:** Close doc gaps; ask *"what do you worry about most?"* (`"nothing"` = red flag); reject vague `"store data securely"` prose; label dummy-data prototypes non-production.
  3. **Identify:** Trace **outside-in** across trust boundaries to `XL`/`L` assets (interfaces, storage, comms, peer deps, full lifecycle & end-of-life data/backup destruction).
  4. **Collaborate:** Present concrete attack scenarios + alternatives; critique artifacts, never people; unblock *"we're not vulnerable!"* debates immediately by filing a `"Test vulnerability to X"` ticket.
  5. **Write:** 1-sentence appraisal; **Must / Ought / Should**; **External Security Notes (ESNs)** & explicit **Non-Requirements** (verified infeasible, never casual cop-outs); **"Recommendations Declined"** + **accepted-risk invalidation triggers** (*"revisit if moved to 3rd-party host"*). Draft a **Security Operations Guide** during design to expose unrealistic operator assumptions.
  6. **Follow Up:** Verify model-to-code conformance pre-ship; escalate deadlocks by quantifying post-release fix cost.
- **4-Step Intersystem Seam Review (Cross-Team / Cross-Service Boundaries) & Parallel Reviews:**
  1. Document each service's **Inbound Data Contract** (validated purposes, unsupported cases, assumed receiver checks).
  2. Document each service's **Outbound Data Contract** (integrity/format/privacy guarantees, expected caller checks).
  3. Build a **deliberately imperfect joint cross-system DFD** (provokes teams to surface conflicting assumptions).
  4. Walk live focusing on **error-handling & recovery edge cases** + **pre-agreed cross-team bug-fix ownership**.
  - Parallelize requirements/TM reviews across diverse stakeholders (**15 diverse minds × 1 day > 1 consultant × 20 days**) weighted toward those bearing operational/fraud pain, and embed Hazard Elimination / minimal TCB + **Hazard×Mechanism dual-coverage matrices** + bottom-up **FMEA** into living repo docs/tests.
- **Auditing Acquired / 3rd-Party Code (Outside-In BEFORE Adoption):** Inventory accounts/processes/startup hooks, listening ports/IPC, admin/recovery/vendor-backdoor panels, filesystem/OS diffs, and dependency CVEs -> report upstream, pick an alternative, or isolate operationally.
- **5 Structural Anti-Patterns to Block Immediately:**
  1. **Confused Deputy:** High-priv code loses caller context (`Deputy -> Utility`) or lets untrusted inputs corrupt privileged side effects.
  2. **Backflow of Trust:** Lower-trust component controls higher-trust component (prod admin from unmanaged laptop).
  3. **Third-Party Hooks & Backdoor/Override Modules:** Open vendor admin tunnels or super-admin override bypasses multiply STRIDE surface, expand insider exposure, and become prime APT targets.
  4. **Unpatchable Components:** EOL OS/deps, binary-only abandoned libs, or lost rebuild capability on exposed surfaces.
  5. **Creator Blindness & Perfection-Blocking Cleartext:** Never allow solo self-review on trust-boundary changes; **NEVER** block pragmatic TLS/AEAD v1 waiting for a heavy v2 HSM design only to ship cleartext v1 and freeze it via backward compatibility.
- **Assign Ownership & Last-Mile Ergonomics:** Explicitly assign `A -> B` validation ownership; eliminate dialog-fatigue offloading; ensure controls fit real workflows.

---

## 3. Failure Trace Reference

| Temptation / Bug | Exact Attack / Failure Trace | Sound Fix |
|---|---|---|
| Combine SDR with functional review, mix brainstorm+triage, or deliver a standalone PDF report | Insecure design passes functional review; premature dismissal kills ideation; nobody reads the PDF -> zero bugs fixed. | Separate SDR & triage; require Entry/Exit Boundary Objects (Git DFD -> tracked `threatmodel`/`tmtest` bugs, ESNs, Non-Requirements). |
| Cross-team gateway/backend seam modeled in isolation | Gateway checks JWT & forwards `X-Tenant-Id`; backend assumes gateway verified tenant ownership -> forged header/internal path yields cross-tenant IDOR. | Run 4-step Intersystem Seam review (inbound/outbound contracts, joint DFD, error-recovery edge cases, fix ownership) + Complete Mediation. |
| Omit `"sometimes"` fallback flow from DFD or ignore Data Store -> Process arrows | Attacker forces unmodeled HTTP fallback; or poisoned cache/DB row triggers second-order tampering/DoS on worker read. | Expand every `"sometimes"`/`"also"` branch into explicit DFD flows; validate second-order datastore reads on consumption. |
| Block pragmatic TLS/AEAD v1 waiting for heavy v2 HSM package | Product launches cleartext v1; backward compatibility freezes cleartext in production for years. | Ship sound incremental TLS/AEAD v1 with versioned key/suite upgrade paths. |
