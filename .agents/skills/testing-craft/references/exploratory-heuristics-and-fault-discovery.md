# Exploratory Risk Discovery, Realistic Edge-Case Heuristics & Fault Probing

Library-agnostic, timeless philosophy and heuristics for uncovering unanticipated real-world defects beyond preplanned automated checks. Use alongside formal MDTD (`criteria-and-input-design.md`) and automated oracles (`oracles-mutation-and-properties.md`).

---

## 1. Two Sides of Testing (`Tested = Checked + Explored`) & Risk Charters

Verification requires two complementary modes: **Checking** (automated tripwires verifying known expectations under repeatability) **+** **Exploring** (chartered, adaptive risk experiments driven by variation). Repeatability verifies known behavior; **variation** discovers unknown risks.

- **Adaptive Exploratory Micro-Loop (`Design -> Execute Immediately -> Observe -> Steer`):**
  1. Design one focused variation targeting an active risk hypothesis.
  2. Execute immediately (headless API, CLI, test harness, emulator, or UI).
  3. Observe BOTH primary outputs AND below-the-waterline side channels.
  4. Steer the next probe toward any quirk, delay, warning, or near-miss (bugs cluster).
  5. **Promote every reproducible defect or invariant breach into a permanent automated regression check.**
- **Bounded Risk Charters:** Scope every exploratory pass with a concise charter: **`Explore <Target> With <Variations / Resources / Interdependent Feature> To Discover <Risk / Quality Info>`**.
  - *Granularity check:* If a charter specifies exact inputs and expected outputs, it is a test case—automate it as a check. If it targets the entire system or an unbounded risk class, split into single-area, single-risk charters.
  - *5 High-Signal Charter Triggers:* (1) **Overconfident isolation claims** (*"validation is shared so edits can't break create rules"*), (2) **cross-feature dependencies** (editing while role/shift/account transitions), (3) **implicit cross-cutting expectations** (auth/role model, privacy redaction, a11y, latency, legacy data), (4) **fragile artifacts** (warning comments, bug-cluster modules, crash logs), (5) **off-charter leads** (park unrelated discoveries as new charters instead of drifting or dropping them).
  - Charter adaptively one mission at a time and distill raw notes into concrete artifacts (regression tests, defects, open questions, next charters).
- **Catastrophe-First Backwards Risk Derivation (Nightmare Headline Protocol):** Before finalizing test coverage for any high-impact or user-facing feature:
  1. Name the 2–4 worst plausible production disasters (e.g., silent private-location leak after shift end, duplicate charge, phantom/lost order, cross-tenant exposure, irrecoverable account lockout).
  2. Enumerate concrete technical **contributing causes** (malformed inputs, double-submit/rapid retries, Back/Refresh/process-kill mid-flight, stale caches, contract drift, race windows).
  3. Turn each plausible cause into a targeted exploration charter and/or automated negative/integration test.

---

## 2. Active Requirements Audit, Recon Pass & Symptom Routing

### 2.1 Pre-Code Active Requirements Audit (5 Checks Before Writing Code)
Before implementing or deriving tests from prose specs/PRDs/issues:
1. **Core Capabilities, Invariants & `-ilities`:** Identify must-not-fail workflows, inviolate `Always`/`Never` rules, and ranked quality attributes (correctness, privacy, reliability, latency, a11y).
2. **Concrete-Scenario Feasibility Walkthrough:** Trace at least one concrete end-to-end user scenario through the proposed technical design *before coding* to catch spec-vs-design impossibilities early.
3. **Boundary-Negation Audit:** For every stated rule or limit (*"must be X"*, *"max N"*), verify the spec defines **exact violation behavior**. Missing violation semantics = unresolved spec defect.
4. **`IPO+Q` Decomposition (`Inputs | Processing | Outputs | Questions`):** Bucket every requirement clause; sharply lopsided buckets (e.g., many Inputs with sparse Outputs or silent Processing) expose missing observability, unused inputs, or underspecified side effects.
5. **Prose-to-Model Cross-Check & Contract Scope Calibration:** Translate multi-step prose protocols into a state table or context map to catch split interpretations across boundaries. When edge probing hits unspecified behavior, calibrate intended contract scope (graceful rejection vs. caller precondition) before locking speculative assertions—**NEVER** invent new product requirements disguised as bug assertions.

### 2.2 Unfamiliar/Legacy System Recon Exit Gate & Symptom Routing
When testing an unfamiliar or legacy subsystem with incomplete specs, run a bounded **Recon Pass** optimizing for *behavior predictability* before deep bug hunting. Do not advance until you know:
1. Core purpose + minimal baseline `input/action -> output`.
2. All public **AND bypass/private** observability and control touchpoints (hidden configs, direct stores, sub-components).
3. Controllable & hidden variables (inputs, env/config sensitivity, sequences, timing, persisted data).
4. **Claims-vs-Implementation Discrepancies:** where docs/UI copy diverge from actual runtime behavior.
5. Direct error triggers + resilience under sustained, repetitive, or simultaneous abuse.

**Route Deep-Probe Techniques by Observed System Trait:**
- *Timing / interruption-sensitive* -> State Tables + Sub-State Zoom & Interrupts (`criteria-and-input-design.md` §3.3).
- *Order-sensitive / interactive* -> Sequence variation + `Reverse` (§3) + `Back/Forward/Deep-Link` (§4).
- *Heavily data-dependent* -> `CRUD × Heuristic` + `Beginning/Middle/End` + `Some/None/All` (§3–§4) + `Follow the Data` (§4–§5).
- *Heavily integrated / distributed* -> Ecosystem Boundary Map + Trust-Boundary Violations + What-If Fault Injection (§5).

---

## 3. Hidden-Variable & Realistic Edge-Case Heuristics Catalog

### 3.1 Three-Tier Hidden-Variable Discovery & Asymmetry Rule
Hunt variables across ALL three visibility tiers—never stop at explicit API/form parameters:
1. **Obvious Variables + Fractal Asymmetry:** Always prefer **asymmetric inputs** (`011` over `101`, non-palindromic strings, `width != height`, distinct lat/lng/amounts) so bit-order, byte-order, or axis-swap bugs cannot mask themselves.
2. **Subtle / "Not-Meant-to-Be-Edited" Variables:** Tamper with reachable boundary inputs outside UI fields—URL query/path params, deep links, cookies, local storage/prefs, HTTP headers, and config files.
3. **Indirect Variables:** Concurrent active sessions/users, search result cardinality, **execution/boot/retry iteration counts** (`1st` vs. `Nth` / `256th` wraparound), target-platform numeric/capability shifts, and background conditions.

### 3.2 Realistic Edge-Case Heuristics (Anti-Habituation Generators)
Apply all applicable axes in Step 7 of specification testing and during critical-flow exploration:
1. **`Zero / One / Many` (Non-List Counts) & Count-vs-Volume Orthogonality:** Apply `0, 1, Many` beyond collection args to connections, active shifts, search hits, stream bytes, descendants, files, and retries. Test **`0` standalone** (empty-world first run + pluralization `"0 items"` / `"1 item"` / `"2 items"` + zero-denominator safety) and scale degradation as `Many` grows. Test **many tiny items** (index/metadata/RAM overhead) separately from **one massive item** (streaming/buffer limits).
2. **`Some / None / All` (Finite Sets, Permissions, Filters, Flags):** Test `None` (empty), `Some` (proper subset), and `All` (complete set). **Mandatory Security/Logic Guard:** explicitly assert that **`None` NEVER collapses into `All`** (e.g., zero permissions treated as admin, or empty allowlist/filter treated as match-all), plus zero divide-by-zero and zero `All` truncation.
3. **`Beginning / Middle / End` & Sorting/Collation Traps:** Insert, edit, paste, delete, or inject special chars at the **start, interior, and end** of lists, strings, lines, and sequences (especially deleting the **last** item; assert zero silent end-truncation). Test z-order stacking, **numeric-vs-lexicographic sorting** (`9` vs `10`, `v1.9` vs `v1.10`, IPs), and **locale collation/casing** (Turkish `i`/`İ`/`ı`).
4. **`Centralize vs. Decentralize` (Topology Extremes):**
   - *Centralize:* collapse everything into **one** bucket, **one** deep hierarchy, or **one** account (exposes hot-key contention, recursion limits, pagination breaks, $O(n^2)$ scans).
   - *Decentralize:* scatter across **many** tiny buckets/accounts or split across hosts/subnets/firewalls (exposes N+1 queries, cross-bucket aggregation bugs, latency/partition assumptions).
5. **`Goldilocks` Silent-Failure Oracles & Size / Powers-of-2 / Depth:** Across `too small / too big / just right` values, populated realistic-scale DBs, multi-dimensional sizes (`W×H` aspect vs. bytes), upper RAM/disk ceilings, **powers-of-2 boundaries** (`2^n ± 1`: `127/128`, `255/256`, `32767/32768`, `65535/65536`, `2^31 - 1`, `2^53`), and increasing **hierarchical depth** (`0..5+`, deep limits for exponential parse blowups/stack overflows), explicitly assert absence of **3 silent failures**: (a) silent truncation without notice, (b) silent failure to save, (c) raw exceptions/stack traces/mysterious error codes.
6. **`Reverse`:** Run operations in reverse order, step-by-step **full Undo** across varied edits, and fast-forward a multi-step wizard to the end then step **backward** changing earlier fields (exposes stale derived state, broken step invalidation, non-invertible undo).
7. **Storage Paths, Geography/Time Zones & Multi-Format Media:** Vary non-default paths/volumes and verify **create/delete path parity**; test extreme distances, cross-hemisphere coords, international addresses/formats, and **cross-TZ / DST multi-actor sequences** (check for inverted timestamps `updatedAt < createdAt`); test **multiple valid surface formats** for the same value (phone punctuation/country codes, IPv4/IPv6) AND **mislabeled/corrupted media** (e.g., `.pdf` bytes sent to an image upload).
8. **Cadence, Rate Limits & Inactivity Duration:** Vary rapid input bursts (beating async locks or hitting `429` rate limits and verifying downstream recovery), **session/inactivity timeout while unsaved edits are open** (verify zero silent data loss), and long-duration soak runs (memory/handle leaks).

---

## 4. Sequence, Mechanism, Entity-CRUD & Navigation Probes

- **`Noun × Verb` Random Probing (Keep Nonsensical Pairs):** List domain **Nouns** (entities/artifacts) and **Verbs** (actions), sample random `(Noun, Verb)` chains, and **NEVER** discard "nonsensical" pairs or "illogical" orderings (mutating after close/send, archiving empty artifacts)—force a concrete interpretation to expose unguarded states outside the author's mental model.
- **All-the-Ways Mechanism Matrix:** Vary ALL equivalent UI/API mechanisms instead of repeating one habitual path:
  - *Data entry:* typing vs. copy-paste vs. autofill/autocomplete vs. drag-and-drop vs. pickers (explicitly paste/autofill invalid formats to catch keystroke-only validator bypasses; test whitespace-only `" "` in required fields).
  - *Controls & lifecycle:* buttons vs. keyboard shortcuts vs. Enter/blur auto-save vs. OS window close; Undo/Redo chains; abrupt background/kill mid-action.
  - *Behavioral personas:* run contrasting passes as an **impatient/offline user** (rapid repeat taps during slow loads), **fast power-user** (keyboard entry outpacing async transitions, URL tampering), and **constrained environment** (denied permissions, oldest/newest target).
- **Entity-CRUD Probing & Follow-the-Data Lifecycle Consistency:**
  - Discover **nonobvious entities** (auth sessions, active shifts, tokens, sync jobs, form-backed records, M:N join entities with relationship-owned attributes).
  - Run **4 Mandatory CRUD Probes:** (1) **Indirect CRUD** (SSE/inbound events, auto-generated records, expiry/eviction, sync merges), (2) **Optional-Field Clear-on-Update Trap** (create with ALL optional fields populated -> Update clearing them -> re-read across all views to prove old values do not stick), (3) **All-the-Ways CRUD Parity** (`New` vs. clone/import/bulk/Undo -> identical validation, workflow state, audit trail), (4) **CRUD × `0 / 1 / Many` Dependents** (orphan child creation; deleting parents with `0`, `1`, `Many` dependents + viewing surviving dependents; re-parenting on Update; deleting a parent's **last** child `1 -> 0` and in M:N a child's **last** parent `1 -> 0`).
  - **Follow the Data Across All Secondary Views:** Track created, updated, and deleted entities across search, maps, lists, reports, queues, caches, Recent Items, bookmarks, notifications, and logs—and **attempt actions on mutated/deleted entities from those secondary views** to catch ghost records and stale-cache crashes.
- **Navigation History & Mid-Flow Deep-Link / Bookmark Probes:** For multi-screen, web, or deep-linkable flows:
  1. **`Back / Forward / History`:** Mutate state while traversing OS/browser Back, Forward, and History—assert zero duplicate submissions/transactions, zero POST-resubmit hazards, zero `404`/missing-route crashes, and zero partially hydrated views.
  2. **`Mid-Flow Deep-Link / Bookmark`:** Enter mid-sequence or auth-gated routes directly via URL/deep link (bypassing prior steps or with expired/missing session)—assert prerequisite enforcement or safe redirect, zero partial-state crashes, and zero duplicate commits.

---

## 5. Ecosystem Boundaries, "What If?" Fault Matrix, Side Channels & Headless Probing

- **Inattentional Blindness, Deeper-Consequence Verification & Below-the-Waterline Side Channels:**
  - Actively switch observational focus across passes and treat every minor surprise as a lead.
  - **Ban Surface-Completion Checks:** NEVER stop at `"Success"`, HTTP `200`, or wizard completion—after auth/role changes test BOTH permitted AND forbidden actions; after install/migration/persist/import restart or open a fresh read context and use the data downstream; compare before/after UI screenshots rapidly side-by-side.
  - During exploratory/smoke runs, stream and filter **side channels** concurrently: client/JS console, app/server logs, network/SSE traffic (duplicate requests, cleartext leaks), DB query/write logs (catching silent writes during reads or N+1 spikes), and OS CPU/memory/handle/idle-activity monitors. **NEVER** ship unsafe debug backdoors or PII-leaking verbose logs in release builds.
- **Ecosystem Boundary Inventory & Expanded Trust Boundaries:** Before integration/system fault probing, build a minimal **Ecosystem Boundary Map** of risk-bearing touchpoints: (1) all human + programmatic entry interfaces (UI, admin consoles, APIs, webhooks, queues, deep links), (2) external dependencies, and (3) internal deployables and **ALL persistence surfaces** (DBs, **config/pref files, caches, temp files, media, logs**). **NEVER** assume local DBs, configs, caches, or IPC sit safely inside the trust boundary—externally tamper with each surface to verify format/integrity/schema resilience.
- **Empirical "What If?" Fault-Injection & Resource-Starvation Matrix:** Empirically exercise (via fault harnesses or boundary `Saboteur` doubles—never thought-experiments alone):
  - *Network edges:* complete disconnect, mid-flight drop, firewall/subnet partition, high latency/throttled bandwidth causing timeout before reply, hanging/unresponsive peer.
  - *File / local-storage nodes:* missing/deleted, `0`-byte empty, corrupted/wrong format, oversized, high-latency path, read-only, zero permissions, locked by another process, disk full / quota exhausted.
  - *Resource starvation & concurrency (`Starve` / `Too Few` / `Too Many`):* starve CPU, memory, bandwidth, or disk; violate minimum required counts (`Too Few`); exceed active session/listener/connection ceilings (`Too Many`).
  - *Fault-Survival Oracle:* Assert graceful degradation/recovery with zero unrecoverable data corruption, zero silent session termination, and zero raw stack-trace or opaque error-code leaks.
- **Cross-Ecosystem Follow-the-Data & Alternate-Ingestion Bypass:** Trace hostile/crafted data (delimiters, XSS/SQLi probes, invalid domain records) through every downstream sink (`Create/Import -> Store -> Search -> Primary/Admin UI -> Reports -> Export -> External Gateways -> Logs`) for integrity, escaping, and PII redaction. Explicitly feed domain-rule-violating records through **alternate ingestion paths** (batch import, migrations, sync APIs, webhooks, background jobs) where UI-only validation is routinely bypassed.
- **Headless API, Wire-Protocol, Runtime-Quirk & Scale-Cliff Probing:**
  - **Pre-UI Headless Exploration:** Probe executable logic headless (direct API, test harness, seeded DB) the moment a slice compiles—never defer until full UI exists.
  - **Static-Type Focus & Output-Extreme Targeting:** Skip compiler-rejected arity/type variations on statically typed APIs; focus on runtime-unconstrained interior dimensions (lengths, Unicode/CJK/non-printing chars, whitespace, nullability, cross-param relations) AND craft inputs driving outputs to **every domain extreme** (e.g., `0.0` and `1.0`).
  - **Progressive Scale-Cliff Probe:** Scale valid inputs `tiny -> medium -> realistic large` while monitoring latency/CPU to catch $O(n^2)$ or regex backtracking cliffs.
  - **Wire-Protocol Edge Probes:** Establish one verified baseline query first; split orthogonal risk dimensions (encoding vs. business semantics); explicitly test **empty root containers** (`{}`), **present-but-empty child objects**, **unknown fields**, **case sensitivity**, and **multi-layer transport-vs-payload encoding** (`&`, `%`, `+`, `/`, UTF-8 across URL/query vs. body).
  - **Language/Library/Runtime Quirk Probes:** Empirically characterize unfamiliar stdlib/3P/multi-target edge quirks (numeric vs. lexicographic sort `[7, 3, 11]`, `Infinity`/`NaN`, JS/Native/JVM coercions) before relying on them.

---

## 6. Exploratory Stopping Criteria (Anti-Time-Exhaustion Rule)

**NEVER** treat *"ran out of time"* as proof of adequate verification—hitting a deadline while probes still find surprises means scope was underestimated; report remaining uncharacterized areas explicitly as open risks. Stop exploring a target area ONLY when **$\ge 1$ of 4 information-theoretic gates** holds:
1. **Zero Open Risk Questions:** Every targeted hypothesis and risk question is answered with no known unknowns left.
2. **Information Saturation:** Additional varied probes yield zero new surprises; capabilities, limits, and failure modes are predictable.
3. **Zero Decision Impact:** Further findings in this area will not change any engineering, mitigation, or release decision.
4. **Higher Opportunity Value Elsewhere:** Another uncharacterized area or risk class carries strictly higher expected defect impact per unit effort.
