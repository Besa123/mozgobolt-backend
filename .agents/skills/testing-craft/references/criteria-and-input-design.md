# Criteria-Based & Specification-Based Test Design

Platform-free mathematical and algorithmic foundations for deriving bug-revealing test inputs across specifications, input domains, control/data-flow graphs, boolean logic, state machines, grammars, and SQL.

---

## 1. The RIPR Fault-Failure Model & MDTD Pipeline

### 1.1 Fault, Error, Failure & Program State
- **Fault:** Static defect in an artifact.
- **Error:** Incorrect internal program state during execution. **Program State = `(values of all live variables, Program Counter PC)`**. Even if every variable holds a valid value, a wrong `PC` (or skipped state) is already an error state.
  - Compound statements (e.g., `for (init; cond; incr)`) decompose into 3 distinct atomic states (`init`, `cond`, `incr`).
- **Failure:** Externally observable behavior violating specification/intent.
- **RIPR Necessary Chain** (all 4 required to expose a fault):
  1. **Reachability (R):** Execution reaches the fault location.
  2. **Infection (I):** Executing the fault produces an error state (`vars` and/or `PC` diverge from correct trace). *Faults of omission (missing code):* reaching the omission site immediately diverges `PC` -> Infection occurs at the omission point.
  3. **Propagation (P):** Infected state survives to produce an incorrect final/external state (fails if overwritten/masked: *coincidental correctness*).
  4. **Revealability (Rev):** Test oracle inspects the corrupted slice of final state: $(\text{Incorrect Final State} \cap \text{Observed Final State}) \neq \emptyset$.

### 1.2 Four-Component Test Case $\leftrightarrow$ RIPR Mapping
Coverage is a property of a **test set** $T$, never a single test case. Every test case maps 1-to-1 onto RIPR:
- **Prefix Values** (bring SUT to starting state) $\rightarrow$ **Reachability (R)**
- **Test Case Values** (core stimulus satisfying Test Requirement `tr`) $\rightarrow$ **Infection (I)**
- **Postfix Values** = *Verification Values* (expose state) + *Exit Values* (reset/clean up) $\rightarrow$ **Propagation (P)**
- **Expected Results** (Oracle assertions) $\rightarrow$ **Revealability (Rev)**

### 1.3 Four Mathematical Structures Ordered by RIPR Depth (MDTD)
Stop classifying criteria as "black-box vs. white-box"; instead identify **which artifact** (spec, API, FSM, CFG, grammar, schema) feeds **which mathematical structure**:

| Structure | Mathematical Domain | RIPR Enforced |
|---|---|---|
| 1. Input Domains | Sets & complete/disjoint partitions | Input-space coverage (none of R/I/P explicitly) |
| 2. Graphs | Directed graphs $G=(N, N_0, N_f, E)$ | **R**eachability |
| 3. Logic Expressions | Boolean predicates & clauses | **R**eachability + **I**nfection |
| 4. Syntax / Grammars | BNF grammars & mutation | **R**eachability + **I**nfection + **P**ropagation |
| *(Orthogonal)* Oracle | Assertions / postcondition checks | **Rev**ealability |

**Two-Tier MDTD Pipeline:** `Artifact -> Abstract Model -> Test Requirements (TR) -> Refined Test Spec -> Concrete Values -> Automated Script -> Execution/Oracle -> Feedback to Design`. Combine **Criteria-Based** + **Human-Based** design (happy, confused, creative, malicious user paths) at EVERY test level.

### 1.4 Subsumption, Minimal vs. Minimum, & Infeasibility Rules
- **Minimal vs. Minimum Test Set:** Prune to a **minimal** set (removing any single test loses a `tr`; easy greedily). NEVER solve for a theoretically **minimum** set (generally undecidable).
- **Infeasibility:** Deciding whether a `tr` is semantically infeasible is **undecidable** -> 100% coverage is unattainable in general. Document infeasible `tr`s explicitly.
- **Infeasibility-Breaks-Subsumption Repair:** If $C_1 \succeq C_2$ and a `tr` $\in TR(C_1)$ is infeasible, dropping it can break satisfaction of $C_2$. **MUST** replace the infeasible `tr` with its maximal feasible weaker `tr'` from $C_2$.
- **Subsumption Fault Non-Monotonicity Trap:** $C_1 \succeq C_2$ means every $T_1$ satisfying $C_1$ also satisfies $C_2$, **NOT** that $T_2 \subseteq T_1$ and **NOT** that $T_1$ catches every fault caught by a specific $T_2$ (different concrete inputs trigger different infection/propagation). NEVER discard a fault-revealing test from $T_2$ merely because $T_1$ satisfies $C_1$.

---

## 2. Specification-Based Testing & Input Domain Modeling (IDM)

### 2.1 Seven-Step Specification-Based Method (Execute BEFORE Structural Coverage)
Code coverage cannot detect **missing-code bugs** (e.g., omitted final carry or leading-zero stripping pass 100% branch coverage). Always run Steps 1–7 first:
1. **Analyze Requirements, Explicit Args, Implicit Object State, Outputs, and Exceptions** (for prose specs/PRDs, run the 5-check Active Requirements Audit—Core/`-ilities`, Concrete-Scenario Feasibility, Boundary-Negation, `IPO+Q` asymmetry, Prose-to-Model + Contract Scope Calibration—in `exploratory-heuristics-and-fault-discovery.md` §2.1).
2. **Explore Normal Behavior** (skip if you authored the unit and hold an exact mental model; on unfamiliar/legacy subsystems, complete the Recon Pass exit checklist in `exploratory-heuristics-and-fault-discovery.md` §2.2).
3. **Partition 4 Axes:** (A) Individual inputs, (B) Cross-input relationships (order, length comparison, aliasing `x === y`, logical equality `x == y`), (C) Output classes (`null`, empty, singleton, multi), (D) Implicit domain rules (e.g., arithmetic carry propagation).
4. **Analyze Boundaries** (On/Off/In/Out points across every adjacent partition transition).
5. **Combine & Prune** (isolate exceptional/short-circuit partitions `[x]` once each; drop impossible combos; collapse symmetric pairs while mirroring positional asymmetries like `len(a) > len(b)` AND `len(a) < len(b)`; if explosion persists, **split the method into two units** to cut $M \times N \to M + N$).
6. **Automate** (minimal simple seeds with single-delta edits + realistic non-interfering don't-care values).
7. **Augment with Creativity & Counter Developer-Habituation Blindness:** Authors who exercise their own flows daily unconsciously repeat only safe input/navigation sequences that avoid latent bugs ("happy-path habituation") while unhabituated users break those flows within seconds. **NEVER** treat author manual walkthroughs as evidence of input or UI-sequence robustness — break habituation explicitly using the hidden-variable, `Some/None/All`, `Beginning/Middle/End`, `Centralize/Decentralize`, `CRUD × Heuristic`, `Reverse`, `Goldilocks`, `Noun × Verb`, All-the-Ways mechanism, and Navigation/Deep-Link probes in `exploratory-heuristics-and-fault-discovery.md` §3–§4, plus grammar-invalid mutations and stateful action-sequence PBT (`oracles-mutation-and-properties.md` §3.2 #5).

**Mandatory Collection-Input, Ratio & Representative-Value Checks:**
- **Collection Inputs:** Cover `null` (if nullable), empty (`0`), insufficient cardinality (`1` if $\ge 2$ required), minimal valid boundary (`2`), multi-element **unsorted**, **strictly ascending**, **strictly descending**, **partial duplicates** (tie-breaking), and **all-identical values**.
- **5:1 Dirty-to-Clean Ratio & Unmeasured Coverage Illusion:** Mature Q1 suites contain substantially more invalid/boundary/error/cancellation ("dirty") tests than happy-path ("clean") tests — audit for dirty-test starvation whenever happy paths outnumber failure/edge tests. Mental coverage estimates average `50–60%` when developers believe `95%` -> verify gaps with Kover before claiming structural adequacy.
- **Compound Accumulation Boundaries, Min/Max Normal Configs & Hand-Checkable Values:** Complement single-variable BVA with **Compound Boundaries** pairing all-large valid inputs (overflow/OOM/rate×count ceiling) AND all-zero/all-minimal valid inputs (zero-sum/zero-denominator). Include **Minimum Normal** (1 active vendor, minimal fields), **Maximum Normal** (largest realistic scale), and **Legacy/Old-Data Compatibility** configs. Pick clean, round, **mentally hand-checkable** nominal values (`100`, `20_000`, `10.seconds`, `2.0`) inside equivalence classes so expected oracles are trivial to audit (keep non-round values strictly for precision/geodesic/repro cases).

### 2.2 Formal Boundary Value Analysis (On / Off / In / Out)
For boundary predicate $P$ separating two partitions (discrete $\Delta = 1$; for IEEE-754 use ULP-adjacent `nextDown`/`nextUp`, `-0.0`, `NaN`, `±Infinity` per `design-by-contract`):
- **On point:** Exact boundary literal (`true` for closed `>=`, `<=`, `==`; `false` for open `>`, `<`, `!=`).
- **Off point:** Closest representable point flipping $P$'s truth value relative to the On point.
- **In / Out points:** Interior values (`true` / `false`); strictly redundant once On + Off are tested.

| Predicate $P$ | On Point (Eval) | Off Point(s) (Eval) | Min Tests |
|---|---|---|---|
| $x \ge K$ | $K$ (`T`) | $K - 1$ (`F`) | **2** |
| $x > K$ | $K$ (`F`) | $K + 1$ (`T`) | **2** |
| $x \le K$ | $K$ (`T`) | $K + 1$ (`F`) | **2** |
| $x < K$ | $K$ (`F`) | $K - 1$ (`T`) | **2** |
| $x == K$ | $K$ (`T`) | **$K - 1$ (`F`) AND $K + 1$ (`F`)** | **3** |

Apply identically to **non-numeric boundaries**: empty string (`0`) vs. length `1`; adjacent tags yielding `""` vs. non-empty; digit carry staying in-width vs. adding a new MSB digit.

### 2.3 Input Domain Modeling (IDM): Completeness, Disjointness & Traps
For every characteristic $q$ with block partition $B_q = \{b_1, \dots, b_k\}$ over domain $D$:
1. **Completeness:** $\bigcup_{b \in B_q} b = D$ (includes invalid inputs, `"Other"` catch-alls, real intervals).
2. **Pairwise Disjointness:** $\forall i \neq j,\; b_i \cap b_j = \emptyset$.

- **Interface-Based vs. Functionality-Based IDM:** Interface-based inspects each parameter syntactically in isolation (mechanical, misses cross-parameter semantics). **Functionality-based** derives characteristics from preconditions, postconditions, and inter-variable relations (harder, embeds oracles, starts before code exists). Prefer Functionality-Based + Interface boundary checks (`null`, empty, `0`, `±1`).
- **Granularity Rule:** Prefer **many boolean `{T, F}` characteristics** over few multi-block characteristics.
- **Classic Broken-Partition Traps & Fixes:**
  - *Order = `{asc, desc, arbitrary}`* $\to$ fails disjointness on empty/singleton lists! Split into `sortedAsc {T, F}` and `sortedDesc {T, F}`.
  - *`{>1, =1, =0, <0}` on floats* $\to$ omits `(0, 1)` (incomplete for continuous types).
  - *`{Scalene, Isosceles, Equilateral, Invalid}`* $\to$ Equilateral $\subset$ Isosceles (overlap). Fix: `Isosceles-not-equilateral` OR 4 booleans + constraint `Equilateral => Isosceles`.
  - *`Location = {first, last, middle}`* $\to$ fails disjointness (singleton/duplicates) & completeness (absent). Split into `occurrences {0, 1, >1}`, `atFirst {T, F}`, `atLast {T, F}`.
- **Implicit State & "Unspecified Behavior" Rule:** Always model receiver/backing state as explicit characteristics (e.g., `Iterator` underlying collection mutated externally). **NEVER** skip precondition violations labeled "unspecified behavior" — they are primary security/corruption vectors; propagate state-consistency characteristics across ALL methods sharing that state, and re-check block feasibility per concrete implementation (e.g., `TreeSet` rejects `null` even when `List` accepts it).

### 2.4 Combination Criteria Matrix, Lattice & Constraint Repair
For $Q$ characteristics with $B_i$ blocks each:

| Criterion | Definition | Cost Formula | Use When / Blind Spot |
|---|---|---|---|
| **ACoC** | All block combinations | $\prod_{i=1}^Q B_i$ | Only when $Q \le 2\text{–}3$ (exponential). |
| **ECC** | Each block used $\ge 1$ time | $\ge \max B_i$ | Too weak: zero cross-characteristic interaction. |
| **PWC** | Every pair of blocks across all characteristic pairs | $\ge (\max B_i)(\max_{j \neq i} B_j)$ | Multi-parameter interactions; near-ACoC fault detection via Covering Arrays / IPO. |
| **TWC** | All $t$-tuples across $t$-subsets | $\ge (\max B_i)^t$ | Use **Variable-Strength TWC** ($t=3$ on tightly coupled subset, $t=2$ elsewhere). |
| **BCC** | 1 valid base block/char; vary 1 non-base block at a time | $1 + \sum (B_i - 1)$ | **Default when valid base mode exists.** Guarantees **$\le 1$ invalid input/test** (anti-masking). Document base-choice rationale. |
| **MBCC** | $M$ base tests covering $m_i$ base blocks; vary 1 non-base each | $\le M + \sum M(B_i - m_i)$ *(deduplicate!)* | Multiple normal operating modes exist. |

- **Subsumption Lattice:** `ACoC >= TWC >= PWC >= ECC` and `ACoC >= MBCC >= BCC >= ECC`. **`{PWC, TWC}` and `{BCC, MBCC}` are INCOMPARABLE** (neither subsumes the other).
- **Constraint Resolution Rule:**
  - Under **ACoC / PWC / TWC:** Drop infeasible tuples.
  - Under **BCC / MBCC:** **NEVER drop the non-base variation!** Modify conflicting base-choice block(s) in that requirement to restore feasibility so the non-base block is still tested.
  - *IDM Redesign Smell:* Excessive constraints indicate entangled characteristics — redesign the IDM instead of patching exclusion rules.

---

## 3. Graph, Loop, Data-Flow & State-Machine Coverage

### 3.1 Structural Graph Criteria & Prime Path Algorithm
Directed test graph $G = (N, N_0, N_f, E)$ ($N, N_0, N_f \neq \emptyset$).
- **NC (Node / Statement):** Every reachable node (length 0). Misses empty `else` bypasses.
- **EC (Edge / Branch):** Every reachable path of length **up to 1** inclusive ("up to" ensures EC subsumes NC on isolated nodes).
- **EPC (Edge-Pair / Transition-Pair / Switch Cover):** Every reachable path of length **up to 2** inclusive.
- **PPC (Prime Path Coverage):** Every **prime path** (a *simple path* — no repeated nodes except possibly first = last — that is not a proper subpath of any other simple path). Always finite even with cycles.
- **CPC (Complete Path Coverage):** All paths. **Infeasible/useless on any graph with a cycle** (escape hatch: tiny use-case activity graphs with strictly bounded loops).
- **Self-Loop Subsumption Exception:** `PPC` subsumes `EC` and `ADUPC` (modulo def-clear sidetrips), **and subsumes `EPC` ONLY IF $G$ has ZERO self-loops** (self-loop pairs `[m,n,n]`, `[n,n,o]`, `[n,n,n]` are not simple paths -> add EPC explicitly when self-loops exist).

**Prime Path Enumeration & Touring Rules:**
1. Enumerate simple paths bottom-up from length 0, marking terminals (`out-degree == 0`) with `!` and closed simple cycles (`v == n_1`) with `*`; remove any marked path that is a proper subpath of another.
2. Synthesize test paths greedily starting from longest uncovered prime paths, extending backward to $N_0$ and forward to $N_f$, then prune subsumed test paths.
3. **Best-Effort Touring:** Tour every directly tourable prime path **directly** (contiguous subpath). Allow **sidetrips** (cycle leaving and returning to the same node) ONLY when direct touring is semantically infeasible. **NEVER allow detours** (skipping required edges).
4. **Infeasible Prime Path Repair:** Replace an infeasible prime path with its maximal feasible simple subpaths rather than discarding them.
5. **Loop-Rotation & Loop Boundary Adequacy:** A single loop iteration misses rotated cycle prime paths (`[3,4,2,3]`, `[4,2,3,4]`). For every loop, test: **(a) 0 iterations** (if feasible, direct tour without sidetrip), **(b) 1 iteration**, AND **(c) $\ge 2$ consecutive iterations** (plus On/Off boundaries on custom loop guards).

**CFG Modeling Traps:** Separate `while`/`for` initialization from the decision node (back-edge NEVER re-executes init); draw fall-through edges for `switch` cases lacking `break`; model implicit runtime exception edges into `catch`.

### 3.2 Structured Basis Floor, 5-State Data-Flow Anomaly Audit & Integration Coupling
- **Structured Basis Lower-Bound Floor & Single-Unit Isolation:** Compute `B = 1 + count(if, while, for, &&, ||, ?:, ?., each when-branch [+ 1 if implicit else])` as a fast minimum test-case floor (if tests `< B`, find uncovered outcomes; if `B > 7`, decompose). Unit-test each newly built unit in isolation before wiring it into multi-unit integration tests. Never stop at `B` alone — escalate to cross-branch `AUC` (`(T, F)` / `(F, T)` across sequential decisions) and boundary data.
- **5-State Static Data-Flow Anomaly Audit (`E/D/U/K/X`):** Before testing mutable locals, `lateinit`, or lifecycle-bound KMP resources (`Job`, `CoroutineScope`, `Channel`, `Closeable`, Room DB, Ktor client, `SessionData`), audit transitions across **Entered (`E`)**, **Defined (`D`)**, **Used (`U`)**, **Killed (`K`)**, **Exited (`X`)** for all **8 anomalous pairs**: `D->D` (overwritten unread), `D->X` (computed then discarded), `D->K` (opened then closed unused), `E->K` (closed uninitialized), `E->U` (read uninitialized), **`K->K`** (double-close/cancel), **`K->U`** (use-after-close/cancel/sign-out), and `U->D` (verify prior def dominates every path).
- **du-path w.r.t. $v$:** Simple **def-clear** path from $n_i$ ($v \in \text{def}(n_i)$) to $n_j$ ($v \in \text{use}(n_j)$). Ignore local uses preceded by an intra-block def.
- **Criteria:** `ADC` (All-Defs: each def reaches $\ge 1$ use) $\preceq$ `AUC` (All-Uses: each def reaches *every* reachable use) $\preceq$ `ADUPC` (All-du-Paths: *every* simple def-clear path per def-use pair). Any sidetrip touring a du-path MUST also be **def-clear w.r.t. $v$**.
- **Prefix Pruning Trap:** NEVER drop prefix du-path $d_1 \sqsubseteq d_2$ before verifying $d_2$ is semantically feasible!
- **Integration Coupling Data Flow (Inter-Procedural):** Pair every **Last-Def** (def-clear to call/return) with every **First-Use** (def-clear AND use-clear from entry/call-return; note `y = G(x)` assignment is transfer, not first-use). Model implicit default field initializations; require shared instance context for OO direct du-pairs; NEVER compute 3-hop transitive pairs across $A \to B \to C$.

### 3.3 Sequencing Constraints, Whole-Stack State Tables, Sub-State Zoom & Interrupts
- **ADTs with Disconnected Call Graphs:** Methods of cohesive classes rarely call each other -> call-graph coverage fails. Use **Sequencing Constraints** (generate dynamic negative `TR`s attempting to *violate* every "must"/"should" order; any feasible violation is a defect; remember sequencing captures order, NOT counts/depth) or **FSMs**.
- **Whole-Stack Transitory-State Discovery & Scoping:**
  - Model observable states across the full stack when hunting windows of vulnerability (locks during writes, session expiry racing access, update racing create). Detect hidden/fleeting states via two detectors: *(1) 3-Question Behavioral Litmus* (a distinct state exists whenever new actions appear, prior actions vanish, or the same action yields a different outcome), and *(2) `"While..."` & Delay Detector* (any *"While `<X>`..."* behavior or perceptible delay signals a fleeting interstitial state to probe with interrupts/duplicates/timeouts).
  - Enumerate **all 4 event trigger classes**: (1) user actions, (2) external events (FS, SSE/push, network loss, OS lifecycle), (3) system events (background completion/failure), and (4) passage of time (inactivity timeout, token expiry, midnight/DST).
  - Scope cleanly with the **single-target naming test** (split if you cannot name the target simply) and one fixed perspective.
- **FSM Derivation & Complete `State × Event` Table (Representation Shift):** NEVER combine method CFGs or map methods to states. Derive states from specs or **4-step state-variable reduction**: (1) drop constants, (2) flatten/hierarchize nested objects, (3) partition large domains into boundary groups, (4) exploit mode-variable dependencies. **NEVER stop at a circles-and-arrows diagram** (diagrams show only *intended* paths): translate every non-trivial FSM into a complete **`State × Event` matrix** classifying every cell as valid target, genuinely impossible (`N/A`), or **`???` (possible but unspecified)**—clarify and explicitly test every `???` cell. (Whenever one representation stops yielding edge cases, shift orthogonal models: diagram <-> table, prose <-> context map.)
- **`Abstract <-> Zoom` Resolution, Interruption Probing & 3-Part Recovery Oracle:**
  - Run an **`Abstract` pass** (collapsing transport detail to verify macro flows and global invariants) AND a **`Zoom` pass** decomposing critical transitions (`Save`, `Submit`, `Reconnect`, `SignOut`) into fleeting intermediate sub-states (`transmitting -> validating -> persisting -> responding`).
  - Interrupt BOTH steady and fleeting sub-states (`Cancel`, `Back`, double-submit, logout, expiry, OS sleep/background, process kill, network/power loss) and assert the **3-Part Recovery Oracle**: *(1)* settles into an explicit valid state (no hybrid), *(2)* **re-entrant / restartable** (explicitly check for permanent lockout / stale lock / wedged `InProgress`), *(3)* zero unrecoverable corruption, raw exception leaks, or `Always`/`Never` invariant breaks.
- **"All the Ways" Transition Parity & 6 State-History Variables:**
  - For every key transition (`OFF <-> ON`, `Clean -> Mutated`, `Active -> Ended`), test BOTH orderly and **abrupt/alternate paths** (manual vs. auto-start vs. crash-restart; orderly stop vs. kill/timeout; single-item vs. bulk/batch import) asserting identical invariants, audit trails, cleanup, and notifications.
  - Include **6 state-history/temporal variables** alongside current inputs: (1) previous state (broken Markov assumptions), (2) entry mechanism (clean boot vs. crash restart), (3) state re-entry count (`1st`/`2nd`/`Nth`), (4) cumulative event count, (5) state-loop traversal count, and (6) state dwell time (lease/token/cache staleness).
- **FSM Logic & Execution Traps:**
  - Conjoin guards with triggers via `AND`; model state-change triggers with before/after variables (`v ∧ v'`). (Propositional `AND` cannot test near-simultaneous timing skew — add explicit timing/race tests.)
  - When initial state is persisted/uncontrollable, prepend a **homing/synchronizing prefix** driving all possible states to one known pre-state.
  - **False-Predicate Collision:** When a test makes target transition $T_1$ false, check whether it coincidentally satisfies an alternate outgoing transition $T_2$ from the same pre-state (expected = $T_2$'s post-state, not pre-state). For self-loops, observe actions/side effects instead of state alone.

---

## 4. Logic Coverage (Semantic ACC/ICC & Syntactic DNF/MUMCUT)

### 4.1 Semantic Criteria & Determination Calculus
Given predicate $p$ with atomic clauses $c \in C_p$ (if $|C_p| = 1$, all criteria collapse to `PC`):
- **PC (Predicate / Branch):** $p \in \{T, F\}$.
- **CC (Clause / Basic Condition):** Every $c \in \{T, F\}$. **NEVER use CC alone** — fails to subsume PC or Line (for `a || b`, `{(T,F), (F,T)}` achieves 100% CC while `p` is always `T`). **Short-circuit trap:** `{(T,T), (F,F)}` skips trailing clauses under `&&`/`||`.
- **Determination Formula (Boolean Derivative):** Clause $c$ determines $p$ iff minor clauses satisfy:
  $$p_c = p_{c=\text{true}} \oplus p_{c=\text{false}}$$
  - **$p_c \equiv \bot$ (always false):** **$c$ is REDUNDANT/DEAD LOGIC** (e.g., `(a && b) || (a && !b)`) -> simplify predicate; do not chase infeasible ACC.
  - **$p_c \equiv \top$ (always true, e.g., `a ↔ b`, `a ⊕ b`):** ICC is infeasible for $c$.

| Criterion | Industry Name | Minor Clauses ($c_j$) | Outcome ($p$) Flip? | Subsumes PC? |
|---|---|---|---|---|
| **GACC** | Ambiguous MC/DC | May differ | Not required | **NO** (fails on `↔`, `⊕`) |
| **CACC** | **Masking MC/DC** *(Default)* | May differ | **MUST flip** ($p=T$ & $p=F$) | **YES** |
| **RACC** | Unique-Cause MC/DC | **MUST match identically** | Automatic | **YES** |
| **GICC / RICC** | Inactive Clause Coverage | $\neg p_c$ holds; 4 reqs $(c \in \{T,F\} \times p \in \{T,F\})$ | Both $T$ and $F$ (when feasible) | **YES** (when feasible) |

- **Selection Rules:**
  - Default to **CACC** ($n+1$ to $<2n$ tests for $n$ clauses): subsumes PC, handles coupled clauses where RACC is infeasible (e.g., mutually exclusive modes), empirically matches RACC. If RACC is mandated and coupled clauses block it, downgrade only those clauses to CACC (Best-Effort).
  - Add **ICC (GICC/RICC)** whenever a requirement mandates that a clause/sensor **must be ignored** in a given mode (ACC and ICC are incomparable).
  - Pure conjunction $c_1 \land \dots \land c_n$ collapses `GACC = CACC = RACC` into exactly $n+1$ tests (1 all-true + $n$ single-false). Watch coupled range clauses (`m >= 1 && m <= 12` cannot both be false).
- **Two Structural Anti-Patterns:**
  1. **Predicate-Transformation Fallacy:** NEVER unroll `if (a && b)` into nested `if (a) { if (b) ... }` to simulate ACC via Branch coverage — it is **mathematically non-equivalent to CACC** (PC accepts `{(T,T), (T,F), (F,F)}`, omitting `(F,T)` so `a` never determines `p`) and harms code quality.
  2. **Side Effects + Repeated Clauses:** NEVER hack tests around `A && (B || A)` where `B` mutates `A` — refactor side effects out of predicates. Always solve **reachability path conditions** BEFORE fixing don't-care variables.

### 4.2 Syntactic Logic Coverage: Minimal DNF & MUMCUT (High-Severity Logic)
RACC theoretically guarantees only **2 of 9** DNF fault classes (`TNF`, `ENF`) and empirically catches only **~1/3** of DNF defects. For safety-critical or high-severity compound predicates ($\ge 2$ clauses):
1. Express $f$ in **Minimal DNF** (every implicant is prime; zero redundant implicants; every implicant has a UTP).
   - **UTP (Unique True Point)** for implicant $i$: makes implicant $i$ true and *all other implicants* false.
   - **NFP (Near False Point)** for literal $c$ in implicant $i$: $f = F$, and flipping *only* $c$ makes implicant $i$ (and $f$) true.
2. Apply **MUMCUT = `MUTP ∪ CUTPNFP ∪ MNFP`** (catches **all 9/9** fault classes: `ENF`, `TNF`, `TOF`, `LNF`, `LRF`, `LOF`, `LIF`, `ORF+`, `ORF*`, even under sub-criterion infeasibility):
   - **MUTP:** For each implicant $i$, pick UTPs so every clause *not in $i$* takes both `T` and `F` (catches `LIF` + 6 downstream).
   - **CUTPNFP:** For each literal $c$ in implicant $i$, pick a `(UTP_i, NFP_{i,c})` pair differing *only* in $c$ (catches `LOF` + 4 downstream; subsumes RACC).
   - **MNFP:** For each literal $c$ in implicant $i$, pick NFPs so every clause *not in $i$* takes both `T` and `F` (compensates when MUTP/CUTPNFP are infeasible).

---

## 5. Syntax/Grammar Criteria & SQL White-Box Criteria

### 5.1 Grammar-Based & Invalid-Input Mutation Testing
When inputs follow a structured grammar/protocol/schema $G = (N, T, P, S)$ (formalize it first if prose-only):
- **Valid Inputs:** `TSC` (every terminal) $\preceq$ `PDC` (every production, incl. optional fields present/absent) $\preceq$ `DC` (all derivable strings — infinite under `*`/`+`/recursion; never claim exhaustive string coverage).
- **Invalid / Security Inputs (Mutants ARE Tests — no ground-string killing):**
  - Apply 4 grammar operators (**Nonterminal Replacement** [type-compatible], **Terminal Replacement**, **Deletion**, **Duplication/Stutter**) plus **Schema Facet Mutation** (`minInclusive`, `minOccurs`, lengths, enums — verifies runtime validator wiring).
  - Cover **MPC** (Mutation Production Coverage: every applicable `(operator, production)` pair; subsumes `MOC`).
  - **Dynamic Single-Derivation Rule:** Mutate a production **once during a derivation** (not static whole-grammar corruption) so invalid strings stay close to valid inputs and penetrate deeper parser logic.
  - **Decidable Validity Filter:** Pass generated invalid strings through a **recognizer (parser)** for $G$ to discard accidentally valid strings.
  - **Two-Grammar Attack Set:** When an app accepts a safe subset $G_{\text{safe}} \subset G_{\text{full}}$ (e.g., restricted HTML/SQL/URLs), explicitly generate attack tests from $L(G_{\text{full}}) \setminus L(G_{\text{safe}})$.

### 5.2 Tuya Formal SQL White-Box Criteria (Integration Tests Against Real DB)
Treat SQL queries as declarative 3-valued logic over sets:
1. **SQL MC/DC:** Apply CACC/MC-DC across all compound predicates in **`JOIN`**, **`WHERE`**, and **`HAVING`**.
2. **Three-Valued Logic (`NULL`):** Test `TRUE`, `FALSE`, **and `NULL`** in every participating column/predicate.
3. **Six Category-Partition Data States:**
   - *Rows retrieved:* state returning **0 rows**.
   - *Rows merged:* **duplicate/identical rows** selectable (catches missing `DISTINCT` or broken join multiplicity).
   - *`GROUP BY`:* per grouping column, $\ge 2$ output groups where grouping key matches within a group while non-grouped columns differ.
   - *Subqueries:* per subquery, **0 rows** and **$\ge 1$ rows**, containing $\ge 1$ `NULL` and $\ge 2$ distinct values in the selected column.
   - *Aggregates (excl. `COUNT`):* aggregate **2 equal values + 1 different value** (catches accidental deduplication).
   - *Expressions:* partition + On/Off boundary-test `LIKE`, dates, string ops, casts, and numeric bounds (`WHERE v >= 50` $\to$ `49`, `50`).
4. **Output `NULL`/Empty Checks:** Verify mappers survive `NULL`/empty returned columns.
5. **DB Constraint Checks:** Verify `NOT NULL`, `UNIQUE`, `FOREIGN KEY`, `CHECK`, and length constraints reject invalid writes.
