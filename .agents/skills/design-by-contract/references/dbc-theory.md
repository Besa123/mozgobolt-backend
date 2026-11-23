# Design by Contract & Formal Specification Theory

Concise reference synthesizing **Bertrand Meyer's Design by Contract** (Eiffel / *Object-Oriented
Software Construction*) and **ELTE Programozáselmélet** (Fóthi Ákos / Dijkstra / Hoare).

## 1. The client-supplier matrix (Meyer)

Every operation is a contract with symmetric obligations and benefits:

| Clause | Obligation on | Benefit to |
|---|---|---|
| **Precondition (`Q`)** | Client (must establish before calling) | Supplier (may assume; need not re-handle impossible cases) |
| **Postcondition (`R`)** | Supplier (must establish before returning normally) | Client (may rely on result and state guarantee) |
| **Invariant (`I`)** | Supplier (establish in constructor, preserve on every public exit) | Both (shared consistency guarantee between calls) |

**Who is at fault when a clause breaks?**
- Precondition violated → bug in the **client**.
- Postcondition or invariant violated (when `Q ∧ I` held on entry) → bug in the **supplier**.

**Core Meyer design rules:**
- **No Hidden Clauses:** if a client satisfies `Q` (and `I`), the supplier must deliver `R`; never
  require undocumented private conditions the client cannot observe or check.
- **Non-Redundancy:** either enforce a rule as a precondition (`require`, caller's obligation) OR
  handle it as an expected case in the routine body (returning a typed domain error), never both.
- **Demanding vs. Tolerant:** keep a precondition demanding when callers need different recovery
  and the supplier lacks context; widen it (tolerant) when many callers repeat the same fallback.
  Guaranteeing `Q` does not mean testing `if (Q)` before every call — if a prior postcondition or
  type already implies `Q`, do not re-check it.
- **Concurrent TOCTOU caveat:** in concurrent code, a client-checked precondition
  (`if (!q.isFull()) q.put(x)`) can be invalidated between check and call; use atomic check-and-act
  or typed outcomes.
- **Observable states & re-entrancy:** `I` must hold after construction, on every public entry/exit,
  and before calling out to any external callback/listener that could re-enter the object.
- **Pure assertion queries:** functions evaluated inside assertions/invariants must be strictly
  side-effect-free.

## 2. State space, parameter space, and Hoare/Fóthi specification

In Fóthi's relational model (and Hoare triples `{Q} S {R}`):

- **State space `A`:** the typed variables/fields of the component or algorithm.
- **Parameter space `B`:** logical constants (ghost/`old` values, e.g., `n₀`, `state₀`) that freeze
  initial values so the postcondition `R` can relate initial and final states.
  - Without `B` (`old`), a postcondition like "the list is sorted" is satisfied by clearing the
    list. With `B`, `R` says "`new` is sorted AND `new` is a permutation of `old`".
- **Frame condition & extensions (Fóthi Ch. 4):** every component of `A` not mentioned as changing
  in `R` satisfies `v_new = v_old`. Explicitly naming the frame catches accidental mutations and
  data leaks.
- **Good specification (Fóthi Ch. 3.2):** a specification `(B, Q_b, R_b)` is well-formed when:
  1. **Satisfiable:** `∀b ∈ B : ⌈Q_b⌉ ≠ ∅ ⇒ ⌈R_b⌉ ≠ ∅` (no admitted input has an impossible output).
  2. **Consistent:** overlapping preconditions `⌈Q_{b₁}⌉ ∩ ⌈Q_{b₂}⌉ ≠ ∅` never demand conflicting
     postconditions.
- **Refinement / strengthening (`Szigorítás`, Fóthi Ch. 2.6 & 13.1):** specification `F₁` is stricter
  than `F₂` iff `D_{F₂} ⊆ D_{F₁}` (accepts at least every input of `F₂` — weaker precondition) AND
  `∀a ∈ D_{F₂} : F₁(a) ⊆ F₂(a)` (narrower allowed outputs — stronger postcondition). Any solution to
  `F₁` solves `F₂`, and reducing nondeterminism (`S₂ ⊆ S₁`) always preserves correctness.
- **Weakest precondition `wp(S, R)` (Fóthi: `lf(S, R)`):** the weakest condition on the initial state
  guaranteeing that `S` **terminates without failure** (total correctness) and finishes in a state
  satisfying `R`.
  - Program `S` solves specification `(Q, R)` iff `∀b ∈ B : Q_b ⇒ wp(S, R_b)`.
  - **Partial assignment (Fóthi Ch. 8.2):** `wp(x := F(x), R) = (x ∈ D_F) ∧ R[x ← F(x)]`. A partial
    expression (division, index lookup, `first()`, parsing) adds an explicit domain-membership
    obligation `x ∈ D_F` to the weakest precondition.
  - Key algebraic properties:
    - `wp(S, false) = false` (law of the excluded miracle)
    - Monotonicity: if `R₁ ⇒ R₂`, then `wp(S, R₁) ⇒ wp(S, R₂)`
    - Conjunction: `wp(S, R₁ ∧ R₂) = wp(S, R₁) ∧ wp(S, R₂)`
    - Disjunction: `wp(S, R₁) ∨ wp(S, R₂) ⇒ wp(S, R₁ ∨ R₂)` (equality when `S` is deterministic)
  - Total correctness requires both partial correctness (never produces a wrong result if it halts)
    and termination (always halts).

## 3. Derivation rules (sequence, branch, loop)

Use these to check non-trivial imperative logic, pagination, retries, or batch-splitting algorithms:

- **Sequence `S₁ ; S₂`:** find an intermediate assertion `Q'` such that `Q ⇒ wp(S₁, Q')` and
  `Q' ⇒ wp(S₂, R)`.
- **Branch `when (π₁ -> S₁, ..., πₙ -> Sₙ)`:**
  1. **Guard well-definedness:** `Q ⇒ ∧ᵢ (πᵢ ∨ ¬πᵢ)` (every guard evaluates safely under `Q`).
  2. **Exhaustiveness:** `Q ⇒ (π₁ ∨ ... ∨ πₙ)` (at least one branch applies under `Q`).
  3. **Branch correctness:** `∀i : Q ∧ πᵢ ⇒ wp(Sᵢ, R)`.
- **Loop `while (π) { S₀ }`:** choose **loop invariant `P`** and integer **variant `t : A → ℤ`**:
  1. **Initialization:** `Q ⇒ P` (`P` holds before the first iteration).
  2. **Exit / Postcondition:** `P ∧ ¬π ⇒ R` (`P` plus loop exit gives the desired result).
  3. **Guard well-definedness:** `P ⇒ π ∨ ¬π` (`π` evaluates safely; no out-of-bounds/null).
  4. **Lower bound:** `P ∧ π ⇒ t > 0` (`t` stays positive while the loop can continue).
  5. **Preservation:** `P ∧ π ⇒ wp(S₀, P)` (body restores `P`).
  6. **Strict decrease:** `P ∧ π ∧ t = t₀ ⇒ wp(S₀, t < t₀)` (every iteration strictly lowers `t`).
  - **Constructing `P` (Fóthi Ch. 12):** weaken `R` by replacing the final bound `n` with progress
    variable `k ∈ [m*..n]` (`m* = m - 1` when empty input is valid, `m* = m` when non-empty is
    required), or drop one conjunct of `R` to serve as exit condition `¬π`.
  - If you cannot write `P` and `t` for a custom loop or retry mechanism, the termination or
    boundary behavior is not yet understood — simplify it or use a stdlib combinator.
- **Parsing & complexity boundaries (Chomsky):** regular expressions recognize only Type-3 (regular)
  languages — never use regex to parse Type-2 nested/recursive syntax (JSON, HTML, balanced
  delimiters), and avoid super-polynomial/ReDoS backtracking on untrusted inputs.
- For concurrent interleavings, shared invariants, safety/liveness, and composition hazards, see the
  `distributed-correctness` skill (`references/formal-correctness.md`).

## 4. Abstract type specification vs. concrete representation (Fóthi Ch. 10)

Fóthi separates *what a type promises* from *how it is stored*:

- **Type specification `T_s = (H, I_s, F)`:** abstract value domain `H`, specification invariant
  `I_s`, and specified operations `F`.
- **Concrete type `T = (ρ, I, S)`:** representation mapping `ρ` from concrete fields to abstract
  values, **representation invariant `I`** over concrete fields, and operation implementations `S`.
- **Conformance:**
  1. Valid concrete representations (`I` holds) map onto valid abstract values (`I_s` holds).
  2. Every operation `Sᵢ` preserves `I` and matches its specification `Fᵢ` through `ρ`.

**Practical consequence:** keep representation details private behind the type boundary. Changing
internal storage (e.g., list → map, local disk → S3, in-memory → Redis) never breaks callers as long
as `ρ` and `I` conform to `T_s`.

## 5. Inheritance, subtyping, and variance (LSP / Meyer)

For any subtype `Sub` of `Base` (subclass, interface implementation, infrastructure adapter, or test
fake), a client programmed against `Base` establishes `Q_base` and relies on `R_base ∧ I_base`:

- **Precondition (contravariant — weaken only):** `Q_base ⇒ Q_sub`. `Sub` may accept *more* inputs
  than `Base`, never *fewer*.
- **Postcondition (covariant — strengthen only):** `R_sub ⇒ R_base`. `Sub` may promise *more* than
  `Base`, never *less*.
- **Invariant (covariant — strengthen only):** `I_sub ⇒ I_base`. `Sub` inherits all of `Base`'s
  invariants and may add stricter ones. Whenever `Sub` adds a stricter invariant (e.g., a cached
  derived field), every inherited mutating operation that affects its inputs must also preserve
  `I_sub` — prefer immutable values and composition (`by` delegation) over subclassing mutable state.

**Common backend violation:** an in-memory fake accepts duplicate keys or skips lock/fencing rules
that the PostgreSQL/Redis adapter enforces, or a no-op adapter silently returns success where callers
rely on a durable postcondition.

## 6. Exception discipline and Command-Query Separation (Meyer)

- **Organized failure / invariant restoration:** an operation must either succeed (establishing
  `R ∧ I`) or fail cleanly while **restoring `I`** (never leaving corrupted partial state). Do not
  catch an exception merely to swallow it and return as if `R` succeeded ("false success").
- **Retry with bounded variant:** retrying after a failure is only sound when the retry restores a
  valid state before re-attempting and decreases a finite retry budget (or respects cancellation).
- **Command-Query Separation (CQS):**
  - *Query:* returns a value, causes no observable state change.
  - *Command:* changes state, returns `Unit` (or an explicit outcome value without hiding mutation
    inside a getter).
  - Keeping queries side-effect-free makes invariants and postconditions safe to assert without
    altering behavior.
