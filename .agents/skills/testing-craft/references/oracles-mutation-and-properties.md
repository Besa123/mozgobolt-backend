# Test Oracles, Formal Mutation Analysis, Property-Based Testing & Regression

How to close the **Revealability** link of RIPR, construct non-tautological oracles when ground truth is expensive or unknown, verify test-suite fault-detection power via mutation theory, escalate to property-based testing, and maintain suite adequacy across change.

---

## 1. Effective Test Oracles & RIPR Revealability

Reachability + Infection + Propagation are worthless if the oracle fails to inspect the corrupted slice of final output state: $\text{Failure Revealed} \iff (\text{Incorrect Final State} \cap \text{Observed Final State}) \neq \emptyset$.

### 1.1 Four Empirical Oracle Strategy Laws
An oracle strategy spans **Precision** (*how much* state is checked) and **Frequency** (*when/how often* state is checked):
1. **NEVER Use the Null Oracle (No-Crash-Only Check):** Checking only for crashes or uncaught exceptions misses **44%–75%** of real failures (catches only 25%–56%).
2. **Purpose-Aligned Revealability (Split Automated Check vs. Exploratory Mode):** Assert the exact, **complete** output state directly affected by the test's requirement (e.g., whole collection, not just element 0; reached state, not an unrelated scalar).
   - *Unit / Automated Regression Checks:* Assert directly observable contract outputs (preserving `RR`); inspect DB/files/logs ONLY when the tested contract manifests exclusively there.
   - *Exploratory Probing & Smoke Runs:* Actively monitor below-the-waterline side channels concurrently (console, logs, network/SSE traffic, DB write logs for silent writes-on-read, OS CPU/memory/idle activity) and ask the deeper downstream-consequence question (`exploratory-heuristics-and-fault-discovery.md` §5).
3. **Low Precision Suffices:** Once the target affected output is asserted in full, asserting unrelated state adds negligible revealability while inflating brittleness and maintenance cost.
4. **Low Frequency Suffices:** Asserting once at test completion catches nearly all propagating failures (exception: internal invariant assertions below).

### 1.2 Four Oracle Construction Techniques (When Ground Truth Is Hard)

| Technique | Formal Check | RIPR Depth | Best Fit | Failure Modes & Guards |
|---|---|---|---|---|
| **1. Direct Verification (Spec Checker)** | Predicate $V(x, P(x)) \in \{T, F\}$ checking postconditions | Full RIPR | Problems with cheap independently checkable postconditions (e.g., `sort`: output is non-decreasing **AND** a permutation of input — never another sort!) | Incomplete checker misses missing postconditions (e.g., checking sortedness without permutation passes `[0,0,0]`). |
| **2. Redundant / Differential Computation** | Compare $P(t) = S(t)$ (deterministic) or **$P(t) \in S(t)$** (under-determined spec) | Full RIPR | Regression ($S$ = prior release) or algorithmic diversity (fast indexed algorithm vs. simple brute-force reference). | **Coincident-Failure Theorem:** Independent implementations do NOT fail independently; "hard" edge inputs trigger identical defects in both $P$ and $S$. |
| **3. Consistency Checks (External & Internal DbC)** | External sanity bounds ($p \in [0, 1]$) OR internal representation/abstraction invariants | External: RIPR. **Internal: RI ONLY!** (bypasses Propagation!) | Trapping corrupted internal state immediately upon infection before masking hides it. | Incomplete: wrong outputs can still satisfy coarse sanity bounds. |
| **4. Metamorphic Testing & Data Diversity** | Metamorphic Relation (MR): $R_{\text{in}}(x, y) \implies R_{\text{out}}(P(x), P(y))$ across multiple runs of $P$ | Full RIPR (multi-run) | **Oracle-less domains:** numerical/scientific, search/ranking, ML, routing/geo, complex stateful containers. | **Compensating-Fault Trap** in cross-function identities; continuity MRs legitimately jump across decision boundaries. |

### 1.3 Deep Mechanics of Metamorphic & Anti-Tautology Oracles
- **Single-Function Randomized Identities > Cross-Function Identities:** Cross-function identities like $\sin^2 x + \cos^2 x = 1$ fail silently when `cos(x)` delegates to `sin(π/2 - x)` (compensating fault). Rewrite into a **single-function randomized identity** (e.g., $\sin(a+b)$ expressed solely via $\sin$ with random $a$, $b = x - a$) across several random $a$.
- **Algebraic State-Transition MRs:**
  - Bag/Multiset: `add(e); remove(e)` $\implies$ exact original state.
  - Set: `add(e); remove(e)` $\implies$ original state (if $e \notin S_0$) OR $S_0 \setminus \{e\}$ (if $e \in S_0$).
  - Search/Filter: narrowing filter criteria cannot increase result set; permuting input order preserves aggregate totals/sets.
- **Weak Continuity MRs (Data Diversity):** Even weak MRs (holding almost everywhere, not everywhere) find severe defects: small perturbations of continuous inputs (coordinates, sensor readings, weights) must produce identical or nearby outputs everywhere outside known decision boundaries.
- **Independent Auditor / Anti-Tautology Invariant:**
  - **NEVER** mirror production formulas or import production formatters/constants into test assertions (`expected = a + b; assertEquals(expected, add(a, b))`).
  - Hardcode independently calculated expected tables (e.g., parameterized `(input, expected)` rows). When using a `Derived Value` for readability (`unitPrice * qty`), anchor it with a few hardcoded `Literal Value` boundary/rounding tests so correlated math defects cannot pass silently.
- **Structural Wire-Payload Comparison (Ban Raw JSON String Equality):** **NEVER** assert serialized JSON or structured wire outputs via raw string equality (`assertEquals(expectedJsonString, actualJson)` — key order, whitespace, default omission, and JS vs. JVM `1` vs. `1.0` formatting create false-positive failures). Parse into a structural tree and assert structural equality (`Json.parseToJsonElement(expected) == Json.parseToJsonElement(actual)`, `buildJsonObject { ... }`, or `Json.decodeFromString<Dto>(actual) == expectedDto`). *(Escape Hatch: assert exact raw strings/bytes ONLY when byte-for-byte canonical syntax is the tested contract — HMAC/signatures, SSE `event:`/`data:`/`\n\n` delimiters, canonical encoders.)*

### 1.4 Heuristic & Approximation Oracles (Underspecified & Nondeterministic Domains)
When exact ground-truth outputs are unspecified or infeasible to compute:
- **`Never` and `Always` Inviolate Rules:** Define universal invariants before exploring across (1) **Core Capabilities** (keep working even when peripheral features degrade), (2) **Quality `-ilities`** (always recover to a usable state after invalid/ill-timed input; never let one actor degrade others; never leak secrets/PII in cleartext or execute user input as code; always give clear action feedback), and (3) **Domain Catastrophe Invariants** (never broadcast live GPS off-shift; never double-charge/unbalance totals).
- **Three Alternative Oracle Sources:** *(1) Internal Self-Consistency* (divergences across sibling screens/APIs/error formats), *(2) Applicable Standards* (platform a11y/UI guidelines, HTTP RFCs, OWASP/privacy — confirm in-scope first), *(3) Comparable Systems* (established domain security/recovery conventions).
- **Three Approximation Oracles:**
  1. **Statistical Distribution Oracle (RNG / Jitter / Sampling):** Run $N$ trials and assert distributional invariants (all buckets reachable, no skew/collapse, no repeating deterministic cycle, bounded mean/variance) instead of predicting a single draw.
  2. **Inverse / Round-Trip & Directional Symmetry:** Feed output into the inverse (`f⁻¹(f(x)) ≈ x`: encode/decode, serialize/deserialize, compress/decompress) or compare symmetric directions (`route(A, B)` vs. `route(B, A)` within plausible asymmetry bounds).
  3. **Dial-Extreme Amplification:** On multi-parameter opaque algorithms, test **all-minimum**, **all-maximum**, and **contrasting min-vs-max** parameter sets so sign inversions, ignored parameters, or broken monotonic trends become unmistakable.

---

## 2. Formal Mutation Analysis & Agent Mental Mutation Protocol

Structural coverage checks *execution*; mutation analysis measures **fault-detection & oracle strength**.
- **Foundations:** *Competent Programmer Hypothesis* (real faults lie syntactically close to correct code) + *Coupling Effect* (suites killing simple first-order mutants catch the vast majority of complex multi-fault defects).

### 2.1 Mutant Taxonomy & Equivalence Decidability
- **Stillborn:** Fails compilation/syntax -> discard.
- **Trivial:** Killed by almost any test -> low signal.
- **Equivalent:** $\forall t,\; P(t) = m(t)$ -> infeasible `tr`; exclude from $\text{Mutation Score} = \frac{\text{Dead}}{\text{Total} - \text{Equivalent}}$.
  - **Decidability Split:** Equivalent mutant detection is **UNDECIDABLE** for general programs (triage manually or via algebraic contradiction proofs), **DECIDABLE** for **finite-state specifications** (model checker emits counterexample trace = killing test, or proves equivalence) and **input grammars** (recognizer parser filters accidentally valid strings).
- **Dead / Live:** Killed by $\ge 1$ test vs. surviving (either missing test/weak oracle OR equivalent mutant). Prune "ineffective" tests that strongly kill 0 mutants (even if they weakly kill mutants).

### 2.2 Strong vs. Weak Mutation & The Subsumption Paradox
- **Strong Mutation (SMC):** $\text{output}(P, t) \neq \text{output}(m, t)$ $\implies$ enforces **$R \land I \land P$**.
- **Weak Mutation (WMC):** $\text{state}(P, t, \text{after } l) \neq \text{state}(m, t, \text{after } l)$ $\implies$ enforces **$R \land I$** only.
  - *Separation Counterexample:* `if (X < 0) X = -X;` mutated to `X = 0;` followed by `return isEven(X);`. Test `X = -6` **weakly kills** (`6 != 0`) but does **NOT strongly kill** (both `6` and `0` are even). Strong kill requires `(X < 0) ∧ odd(X)`.
- **CRITICAL SUBSUMPTION PARADOX:**
  - **Strong Mutation does NOT strictly subsume `NC`, `EC`, `CC`, or `GACC`**! Because Strong Mutation requires propagation, propagation-masked mutants become infeasible/equivalent and are dropped, allowing a 100%-SMC suite to skip branches/clauses.
  - **Weak Mutation** strictly yields **`NC`** (`BSR`/`Bomb()`), **`EC`** (`ROR` `trueOp`/`falseOp`), **`CC`** (`ROR`/`COR`/`LOR`), and **`GACC`** ($\Delta p(a \to T), \Delta p(a \to F)$ evaluated at predicate exit).
  - **Strong Mutation** (`SDL`: statement deletion) strictly yields **All-Defs (`ADC`)** (Weak Mutation does not).
  - **Neither Strong nor Weak Mutation subsumes `CACC`, `RACC`, or `CoC`:** Standard mutation kills mutants with *single* tests, whereas CACC/RACC constrain *pairs* of tests. When CACC/RACC is required, construct paired tests explicitly!

### 2.3 Selective Operators, Scaling Law & Operator Catalog
Full operator sets (including `SVR`, scalar variable replacement) scale as $O(\text{Refs} \times \text{Vars})$. **Selective Mutation** scales linearly at **$O(\text{Refs})$** while retaining near-100% fault detection of full mutation. Avoid degenerate "true/false-only" mutation (merely slow branch coverage).

1. **9 Effective Program Operators (Unit Level):**
   - `ABS` (wrap expr in `abs(e)`, `negAbs(e)`, `failOnZero(e)` — forces $<0, =0, >0$)
   - `AOR` (`+`, `-`, `*`, `/`, `%`, `leftOp`, `rightOp`)
   - `ROR` (`<`, `<=`, `>`, `>=`, `==`, `!=`, `trueOp`, `falseOp`)
   - `COR` (`&&`, `||`, `&`, `|`, `^`, `trueOp`, `falseOp`, `leftOp`, `rightOp`)
   - `SOR` (shifts), `LOR` (bitwise), `ASR` (compound assignments), `UOI` (insert unary `+`, `-`, `!`, `~`), `UOD` (delete unary), plus `SDL` (delete statement — catches pseudo-tested statements & yields All-Defs).
2. **5 Integration / Interface Operators (Boundary Mismatches):**
   - `IPVR` (replace call arg with another compatible in-scope var), `IUOI` (unary op on call arg), `IPEX` (swap two same-typed args — catches `max(a,b)` vs `max(b,a)` / swapped lat-lon!), `IMCD` (delete method call, substitute type default), `IREM` (`UOI`/`AOR` on return expressions).
3. **High-Signal OO / Hierarchy Operators:**
   - `IOR` (rename parent overridden method — catches fragile-base-class dynamic dispatch bugs), `IOP` (shift `super.m()` call position), `IOD` (delete override), `IPC` (delete explicit `super(...)`), `OMD`/`OAC` (delete/reorder overloads — catches silent implicit coercion), `IHI`/`IHD`/`JTI`/`JTD` (field hiding & `this.` shadowing), `JSI`/`JSD` (`static` vs. per-instance state isolation), `JID` (delete field initializer).

### 2.4 Agent Mental Mutation Gate, Devil's Advocate & Stopping Heuristic
- **Pseudo-Tested Method:** A method covered by tests whose entire body can be replaced with `return null` / no-op without failing any test (common when relying solely on coarse integration/E2E tests).
- **Mandatory Gate (High-Risk / Algorithmic / Test-After Code):**
  1. For test-after suites, deliberately inject a temporary fault (or run targeted mutation testing on critical modules) and verify at least one test turns **RED** before trusting the suite.
  2. Mentally apply selective operators (`ROR` `< ↔ <=`, `COR` `&& ↔ ||`, `SDL` delete guard/side-effect/call, `IPEX` swap same-type args, `ABS` zero/negative, `JSI` shared-state leak). If any non-equivalent mutant survives all tests, strengthen assertions or add the missing test.
- **Devil's Advocate Semantic Sabotage & Reverse Triangulation:** Broader than 1-line syntactic mutations — ask *"How outrageously, semantically WRONG can I implement this SUT (hardcoded return, ignoring a parameter, wrong collection operator `firstOrNull` vs `sumOf`, skipping a tenant filter) and STILL keep every test green?"* Each surviving cheat points directly to a missing test perspective (often a **positive** case using the cheated value). **Reverse Triangulation:** Shift perspective substantially across rows (empty vs. non-empty, below vs. at vs. above boundary) to cover 360° minimally; stop triangulating once the Refactor step naturally replaces a quirky cheat with a simpler general operation.
- **When Do You Have Enough Tests? (Benign-Intent vs. Paranoid Risk Matrix):**
  - **Benign-Intent Default (normal app logic):** Guard against *human cognitive mistakes* (off-by-ones, missed null/empty states, operator slips) — do NOT bloat suites against implausible deliberate sabotage.
  - **Paranoid Override:** On **security, auth/session, privacy/GPS-redaction, or untrusted-input boundaries**, drop benign-intent assumptions and lock down every edge adversarially.
  - **Production-Defect Tautology:** Any bug reaching production proves it can happen again — ALWAYS lock it with a failing-first regression test.
  - **Exploratory Stopping Criteria:** NEVER stop exploring solely because time ran out — require $\ge 1$ of the 4 information-theoretic stopping gates (zero open risk questions, information saturation, zero decision impact, or higher opportunity value elsewhere; see `exploratory-heuristics-and-fault-discovery.md` §6) and report uncharacterized areas explicitly as open risks.

---

## 3. Property-Based Testing (PBT) vs. Fuzzing

### 3.1 Escalation Rule, Reversal Escape Hatch & Fuzzing Boundary
- **Example-Based First, PBT Second:** Default to example-based specification + structural tests first (superior living documentation, lower cognitive friction). Escalate to PBT when correctness depends on **element ordering**, **algebraic/collection invariants**, **wide numeric/coordinate spaces**, or **multi-step stateful sequences**.
- **Reversal Escape Hatch ("Properties Easier Than Examples"):** For complex combinatorial, spatial, or scheduling logic (multi-vendor geofence proximity, viewport clustering, shift-schedule merging) where constructing exhaustive concrete examples is harder than stating domain invariants, **start directly with a progressive chain of increasingly specific properties** (e.g., `count == distinctKeys` -> `strictlySorted` -> `capacityInvariant` -> `overlapInvariant`).
- **Noise-Parameter Elimination & Incremental Migration:** When a rule depends on 1 field (e.g., `|lat| > 90` or `quantity <= 0`), **generate arbitrary values for all irrelevant parameters** (`id`, `timestamp`, `name`) — eliminates fixture-invention fatigue AND proves zero hidden coupling to magic constants. Migrate existing tabular/parameterized tests incrementally by swapping the varying scalar first (using boundary-preserving generators), then lifting irrelevant constants one by one.
- **PBT vs. Fuzzing:**
  - **PBT:** Generates *valid structured inputs* from constrained domain generators to assert **explicit universal properties** $\forall x: P(x) \implies Q(\text{Action}(x))$ (every trial expected to PASS; failures emit minimal counterexample + random `seed`).
  - **Fuzzing:** Generates *malformed/mutated/adversarial inputs* to trigger **crashes, hangs, security violations, or DbC contract violations** (using runtime contracts as implicit oracles).

### 3.2 Six High-Leverage PBT Design Patterns
1. **Partitioned Exact-Bound Properties:** Split into one property per partition (`fail: [1, 5)`, `pass: [5, 10]`, `invalid: oneOf(<1, >10)`) with exact inclusive/exclusive generator bounds so `MIXIN` edge-case injection automatically hits On/Off boundaries.
2. **Pigeonhole Range Shaping + Relational Invariants:** Shape generator cardinality vs. value range to guarantee structural richness (e.g., list of size `100` from `[1, 20]` guarantees dense duplicates vs. ~11% if unconstrained), then assert complete output invariants (e.g., `uniqueSort`: subset equivalence + zero duplicates + strict order).
3. **Disjoint-Domain Constructive Oracles:** Eliminate random collision ambiguity by separating generator ranges (e.g., background array elements $\in [-1000, 1000]$, inserted needle $\in [1001, 2000]$ at random `idx` $\in [0, 99]$, `start` $\in [0, 99]$ -> exact closed-form oracle `expected = if (idx >= start) idx else -1` with balanced 50/50 split).
4. **Constructive Symmetry Generators:** Generate valid structured cases directly from random seeds (e.g., palindromes via `w + reverse(w)` [even] and `w + c + reverse(w)` [odd]; valid triangles via `a, b` then `c ∈ (|a-b|, a+b)`).
5. **Stateful Action-Sequence (Model-Based) PBT:** Model each public operation as an `Action<SUT>` that snapshots pre-state, invokes SUT, asserts exact post-state against a simple reference model, and **cleanly no-ops when an action's precondition is unmet** in an arbitrary random sequence. Expose read-only/unmodifiable observability queries if needed; skip stateful PBT when simple example-based tests already exhaust the state space cleanly.
6. **Dependent / Conditioned SUT Generators:** Generate the random input collection FIRST, then **generate the SUT configuration conditioned on that input** (e.g., generate shift windows matching the generated pings/reservations) — prevents degenerate empty/unmatched trials without over-filtering.

### 3.3 Four PBT Failure Modes & Reproducibility Rule
1. **Over-Filtered / Impossible Generators (`checks << tries` or hang):** Replace generate-and-filter loops with **constructive generators** (e.g., generate $k$ and emit $30k$, not filter multiples of 2, 3, 5, 15). NEVER inflate retry caps.
2. **Boundary Blindness:** Post-generation arithmetic transforms defeat automatic edge-case `MIXIN`. Express exact bounds directly on generator intervals.
3. **Skewed Partition Starvation (`isTriangle` trap):** Uniform `(a, b, c)` almost never generates valid triangles. Audit generator hit rates with **distribution statistics** and split skewed domains into separate properties with dedicated constructive generators.
4. **Invariant-Violating Independent Generators & Fake-Fallback Trap:** Independent per-table/per-field random generators synthesize impossible dangling foreign keys (`entitiesById` vs. `refs`) or broken cross-field invariants (`start > end`). **STOP and triage the domain contract BEFORE touching production code:** *(a)* if the contract forbids dangling refs -> **fix the generator** to sample child keys from generated parent keys (**NEVER** weaken pure domain code with unreachable magic fallback strings like `"Not available"` to appease a broken generator); *(b)* if eventual consistency permits unresolved refs (e.g., SSE ping before directory sync) -> model unresolved state **algebraically** (`Resolved(profile) | Unresolved(id)`) with UI copy in `Res.string.*`. *(Note: output schema/type-conformance-only PBT is an incomplete consistency oracle — e.g., returning `emptyList()` passes a `List<Result>` schema -> ALWAYS pair with semantic postconditions or metamorphic relations.)*
- **Counterexample Lock-In & Weighted Realistic Payload Sizing:** Whenever a PBT finds a failure, **pin/log the seed** AND **promote the counterexample into a permanent deterministic example-based regression test** before fixing the defect. For variable-length lists/strings/payloads, **weight size distributions toward small/typical realistic sizes** (while still sampling `0`, `1`, and max-tail sizes) to maximize boundary throughput inside the `<= 10s` fast loop.
- **Equal-or-Higher Test-Data Defect Density:** Test fixtures and expected-value math suffer error density equal to or higher than production code — audit test data with production rigor, and verify fixture/expected math before assuming a deeper production bug when a test contradicts clean code. Never rely on manual human re-execution for repeatable regression checks (~50% manual error rate).

---

## 4. Regression Testing, Evolution & Integration Order (CITO)

### 4.1 The Green-Suite Adequacy Trap Across All 4 Change Types
Run automated regression suites after every **Corrective** (bug fix), **Perfective** (quality improvement), **Adaptive** (platform/env change), and **Preventive** (behavior-preserving refactoring) modification:
- **Green-Suite Adequacy Trap:** 100% passing regression tests after preventive/perfective refactoring does **NOT** prove continued adequacy — restructuring invalidates structural coverage derived from the old code. Re-audit coverage adequacy on the new code!
- **Field-Defect Policy:** Every escaped production bug gets a traceable automated regression test (TDD red-first) before patching.
- **Asymmetric Pruning:** NEVER delete tests ad hoc to shrink a bloated suite; govern deletions strictly via coverage criteria so no unique `tr` is lost.

### 4.2 Regression Test Selection (RTS) & Class Integration Test Order (CITO)
- **Rothermel-Harrold RTS 4 Properties:**
  1. **Inclusiveness:** % of modification-revealing tests selected (**Safe RTS** $\iff 100\%$).
  2. **Precision:** % of non-modification-revealing tests omitted.
  3. **Efficiency:** Selection computation cost MUST be strictly less than the runtime of omitted tests.
  4. **Generality:** Broad applicability across change types.
- **Incremental ("Snowballing") Integration & CITO (Minimizing Integration Stubbing Debt):** Plan integration order before construction so the system is runnable and self-supporting at every step — **NEVER** use Phased ("Big Bang") integration where many untested classes are wired together simultaneously. Integrate one verified unit/component at a time onto a known-green skeleton after passing the **Pre-Integration Interface-Spec Gate** (types, `AppResult` vs exceptions, nullability, threading/cancellation contracts verified on both sides; see `architecture-and-evolution/references/coupling-balance-and-boundaries.md` §4 for the 6-strategy hybrid matrix). Inside cohesive multi-class components, build the dependency graph and integrate leaves-first in **CITO topological sort order** (zero stubs on DAGs; break cycles minimizing stub cost).
