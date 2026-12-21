# Engineering Rituals, Triage, Ergonomics & SRE Culture

Human-factors ergonomics, review discipline, anti-bikeshedding triage, DREAD/Bug Bars, institutional memory, SRE engagement lifecycle, and paved-path adoption.

## 1. Flow, Cognitive Load & Creator Blindness

- **Design rituals for Flow:** Clear bounded goals, explicit exit criteria, immediate unambiguous feedback, native low-load notations, and progressive challenge calibration.
- **Creator Blindness:** Working-memory saturation and pride of authorship blind authors to their own flaws. **Never** trust solo self-review on complex security, concurrency, or schema boundaries — require fresh-eyes peer review.
- **Parallel diverse reviews:** Broad parallel reviews outperform long solo audits (`15 × 1d > 1 × 20d`); weight design boards toward operators who feel outage/fraud pain directly.
- **1-page pit-of-success ergonomics:** If using an internal library, config format, or deploy workflow safely requires memorizing `> 1` page of caveats, the **design** — not the engineer — is defective. Build Kind Learning Environments with fast, accurately attributed feedback; draft a concise Operations Guide *during design* to catch unrealistic operator assumptions; prefer prescriptive audience-specific standards over vague slogans.
- **Eliminate "Are You Sure?" dialog fatigue:** Never offload safety onto users with vague confirmation prompts or double negatives. Show exact target and blast radius, offer safe defaults/undo, and prune unnecessary insecure config knobs.

## 2. Team Ownership, Security Roles & Institutional Memory

- **Weakest-link coding vs. sum-of-efforts review:** Correctness in implementation is governed by the weakest link (favor small, strong authoring ownership); defect discovery in review/testing scales with summed independent effort (deploy broad independent review).
- **Unified dev ownership:** Enforce *"if you wrote it, you fix it"* (plus nightly/CI regression and code walk-throughs — the highest-yield security quality practice). Destroy the dev/ops wall: authors own instrumentation and validate intent in production.
- **Place security specialists at the real bottleneck:**
  - Messy policy → *Architect*
  - Legacy vulnerability backlog → *Tester*
  - Regression prevention → *Toolsmith* (extensible SAST/lint rules)
  - API/invariant drift → *Language Lawyer* (type-system encoding)
- **Blameless open outcry ("bug lunches"):** When someone finds a security or reliability bug, broadcast it blamelessly so correlated siblings get swept — never silently patch in isolation.
- **Human error is never root cause:** Always trace failures back to process, tool, default, or environment defects.
- **Fight memory loss:** Security/ops turnover (`~7 mo`) and fraud cycles (`~7 yr`) erase lessons quickly. Keep living failure case histories and safety/security cases **inside the repo** (not dead compliance binders).

## 3. Triage, Anti-Bikeshedding & Decision Hygiene

- **Non-additive T-shirt DREAD triage:** Rate `Damage`, `Reproducibility`, `Exploitability`, `Affected users`, and `Discoverability` as 5 independent `S / M / L / XL` dimensions — **never sum numeric scores**.
- **Bug Bars over theater:** Prefer deterministic Bug Bars over subjective scoring debates. Never demand a full PoC exploit before fixing a genuine flaw; bias toward fixing stepping-stone vulnerability chains promptly.
- **No perverse metrics:** Never incentivize raw threat/bug counts or *"fewer security patches"*. Delete any process step whose downstream consumer nobody can name.
- **Separate divergent vs. convergent phases:** Brainstorm broadly first, then triage authoritatively (different sessions or boards). Critique artifacts, never people.
- **Unblock debates fast:** Turn *"we're not vulnerable to that!"* arguments immediately into a *"Test vulnerability to X"* ticket. Assign **1–2 owners** to organize taxonomies/trees (large committees stall). Respect adjacent specialists as *"experts in other things"* and mentor rather than gatekeep.

## 4. Data-Driven SRE Lifecycle & Internal Tooling

- **Agentic / high-velocity SDLC:** At high change volume, linear SDLC collapses into `intent → build → observe → repeat`. Bake organizational wisdom into defaults, templates, standard libraries, and automated harness guardrails rather than relying on wiki pages.
- **Docs as reviewed engineering artifacts:** Give docs a single discoverable home, peer-review them, and make reliability status readable by non-engineers (product/leadership/support) with a non-visual format and feedback loop back to engineering.
- **Measure enablement & PDCA:** Define baseline + success metrics *before* changing a system; apply Plan-Do-Check-Act tied to SLOs across architecture, dev, migration, and infra enablement (not raw activity).
- **SRE engagement lifecycle:** Engage at design, define SLOs before GA, pass Production Readiness Review (PRR), share on-call/ops work with developers, set quarterly error-budget ground rules + hard ops-work caps + proportionate escalation ladder (`engineers → hackathon → feature freeze → all-hands`), and hand back or dissolve when value fades.
- **Distributed SRE parity:** Balance pages/tickets across sites, rotate single-site duties, maintain comparable seniority, and avoid 3-site splits that erode meeting cohesion and automation incentives.
- **Shared internal tools as products:** Dedicate production-experienced engineers, keep migration cost near zero, ship believable dates, and measure actual adoption/satisfaction rather than feature count. Match people to pioneer/settler/town-planner phases.
- **Match change-management model to context:** Kotter (urgency), ADKAR (distributed change), Lewin/7-S (macro org change), Bridges (individual transitions), and PDCA strictly for iterative technical/process improvement.
- **Vendor engineering honesty:** Conservative accurate claims, no-surprises upward comms, find the actual decision gatekeeper (never accept a proxy "no"), and partner with procurement.
