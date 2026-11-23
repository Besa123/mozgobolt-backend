# Logic: equivalence laws (replace one expression with another)

Each row is a safe rewrite when both sides are pure, total, two-valued, and read the same state
(the stops in `SKILL.md`). Match by shape, apply, then verify with a decision table. Letters are
atoms or any sub-expression. Laws are classical and language-independent. Replacing a
sub-expression by an equivalent one anywhere inside a larger condition preserves the whole
(substitution of equivalents).

## 1. Connectives

- `a→b ≡ ¬a∨b ≡ ¬(a∧¬b)`. Converse `b→a ≡ a∨¬b`. Non-implication `a↛b ≡ ¬(a→b) ≡ a∧¬b`.
- `a↔b ≡ (a→b)∧(b→a) ≡ (a∧b)∨(¬a∧¬b) ≡ (¬a∨b)∧(a∨¬b)`.
- `a⊕b ≡ (a∧¬b)∨(¬a∧b) ≡ (a∨b)∧(¬a∨¬b) ≡ ¬(a↔b)`.
- NAND `a↑b ≡ ¬(a∧b) ≡ ¬a∨¬b`. NOR `a↓b ≡ ¬(a∨b) ≡ ¬a∧¬b`.
- Two inputs give 16 functions: 2 constants, 4 that ignore one input (`a b ¬a ¬b`), and 10 that
  use both: `∧ ∨ ⊕ ↔ ↑ ↓ → ← ↛ ↚`. Name the one you mean; do not hand-roll it from others.
- `{¬,∧}`, `{¬,∨}`, `{¬,→}`, `{↑}`, `{↓}` are each complete. Normalize to `¬ ∧ ∨`; never golf a
  condition down to one operator.
- Precedence `¬ > ∧ > ∨ > → > ↔`; `→` is right-associative: `a→b→c ≡ a→(b→c)`.
- `⊕` over n operands is odd parity. `(a↔b)↔c ≡ a⊕b⊕c`, so a chain of `↔` is not "all equal".

## 2. Algebra of ∧ and ∨

| Law | Equivalence | Shape to look for → action |
|---|---|---|
| Identity | `a∧⊤ ≡ a`, `a∨⊥ ≡ a` | a constant or known-true/false term → drop it |
| Annihilator | `a∧⊥ ≡ ⊥`, `a∨⊤ ≡ ⊤` | a constant or known-true/false term → whole expression collapses |
| Idempotence | `a∧a ≡ a`, `a∨a ≡ a` | same check twice, even far apart → keep one |
| Complement | `a∧¬a ≡ ⊥`, `a∨¬a ≡ ⊤` | a term and its negation → dead branch / always true |
| Double negation | `¬¬a ≡ a` | two negations stacked, including through a function or flag name |
| Commutativity, associativity | `a∧b ≡ b∧a`, `(a∧b)∧c ≡ a∧(b∧c)` (same for `∨`) | reorder or regroup freely only over pure, total operands |
| Distributivity | `a∧(b∨c) ≡ (a∧b)∨(a∧c)`, `a∨(b∧c) ≡ (a∨b)∧(a∨c)` | a common factor in every case → factor it out; expand to DNF to build a decision table |
| Absorption | `a∨(a∧b) ≡ a`, `a∧(a∨b) ≡ a` | a clause that contains another clause → delete the longer one |
| Neighbor merge (resolution) | `(a∧b)∨(¬a∧b) ≡ b`, `(a∨b)∧(¬a∨b) ≡ b` | two cases identical except one atom appearing both ways → that atom is irrelevant |
| Redundant negation | `a∨(¬a∧b) ≡ a∨b`, `a∧(¬a∨b) ≡ a∧b` | a term repeated negated inside its own other clause → drop the negation |
| Consensus | `(a∧b)∨(¬a∧c)∨(b∧c) ≡ (a∧b)∨(¬a∧c)` (dual holds) | a clause covered by the other two → delete it |
| De Morgan | `¬(a∧b) ≡ ¬a∨¬b`, `¬(a∨b) ≡ ¬a∧¬b`; n-ary: `¬(a₁∧…∧aₙ) ≡ ¬a₁∨…∨¬aₙ` | negated compound → push `¬` to atoms; or run of negated atoms → pull one `¬` out |
| Duality | swap `∧↔∨` and `⊤↔⊥`, negate the result | any identity above yields its dual for free |
| If-then-else | `ite(c,a,b) ≡ (c∧a)∨(¬c∧b) ≡ (¬c∨a)∧(c∨b)` | boolean-valued `if`: `ite(c,⊤,b) ≡ c∨b`, `ite(c,a,⊥) ≡ c∧a`, `ite(c,⊥,⊤) ≡ ¬c`, `ite(c,⊤,⊥) ≡ c`, `ite(c,a,a) ≡ a`, `ite(c,a,⊤) ≡ c→a` |

After pushing negation inward, absorb it into the atom: `¬(x=y)` becomes `x≠y`, `¬(x<y)` becomes
`x≥y` **only for total orders**.

## 3. Implication family

| Law | Equivalence | Shape → action |
|---|---|---|
| Material implication | `a→b ≡ ¬a∨b` | "if a then b must hold" is `¬a∨b`; write the rule, not the nesting |
| Negated implication | `¬(a→b) ≡ a∧¬b` | violation of a rule is "antecedent holds, consequent does not" |
| Contraposition | `a→b ≡ ¬b→¬a` | state a rule from the side that gives the positive or cheaper check |
| Exportation / importation | `(a∧b)→c ≡ a→(b→c) ≡ b→(a→c)` | nested conditions without `else` ↔ one combined condition ↔ sequential guards |
| Disjunctive antecedent | `(a∨b)→c ≡ (a→c)∧(b→c)` | one outcome for several triggers → each trigger alone must suffice |
| Conjunctive antecedent | `(a∧b)→c ≡ (a→c)∨(b→c)` | |
| Conjunctive consequent | `a→(b∧c) ≡ (a→b)∧(a→c)` | one trigger, several obligations → split into separate checks |
| Disjunctive consequent | `a→(b∨c) ≡ (a→b)∨(a→c)` | |
| Left distribution | `a→(b→c) ≡ (a→b)→(a→c)` | |

`→` is neither commutative nor associative. `a→b`, its converse `b→a`, and its inverse `¬a→¬b`
are three different conditions; only `a→b` and `¬b→¬a` are equivalent.

Always true (delete such a check): `a∨¬a`, `a→a`, `a→(b→a)`, `(a∧b)→a`, `a→(a∨b)`,
`a→(b→(a∧b))`, `(a→b)∨(b→a)`, Peirce `((a→b)→a)→a`. Always false: `a∧¬a`, `¬(a→a)`.

## 4. Biconditional and xor

- `↔`: commutative, associative, not idempotent (`a↔a ≡ ⊤`), `a↔⊤ ≡ a`, `a↔⊥ ≡ ¬a`,
  `¬(a↔b) ≡ ¬a↔b ≡ a↔¬b ≡ a⊕b`. `∨` distributes over it: `a∨(b↔c) ≡ (a∨b)↔(a∨c)`.
- `⊕`: commutative, associative, `a⊕a ≡ ⊥`, `a⊕⊥ ≡ a`, `a⊕⊤ ≡ ¬a`, self-inverse
  `(a⊕b)⊕b ≡ a`. `∧` distributes over it: `c∧(a⊕b) ≡ (c∧a)⊕(c∧b)`. `a∨b ≡ a⊕b⊕(a∧b)`.
- Comparing a boolean to a literal is a connective in disguise: `a↔⊤ ≡ a`, `a↔⊥ ≡ ¬a`.
- "Exactly one of n" is a count equal to 1, not `⊕` (which is odd parity) once n ≥ 3.

## 5. Normal forms and decision tables

- **NNF:** negations only on atoms (eliminate `→ ↔ ⊕`, then De Morgan, then double negation).
- **DNF** (or of ands) reads as "any of these cases"; **CNF** (and of ors) reads as "all of these
  rules". Choose the form that matches how the requirement is spoken.
- From a decision table: write one full conjunction per true row (canonical DNF), or one full
  disjunction per false row (canonical CNF). Use whichever set is smaller, then merge rows
  differing in one atom (neighbor merge). Beyond ~4 atoms, split on an atom or extract a named
  predicate / sealed state.
- **ANF** (xor of ands; `∧` is multiplication, `⊕` addition mod 2): every function has one unique
  ANF (`¬a ≡ ⊤⊕a`, `a∨b ≡ a⊕b⊕(a∧b)`, `a→b ≡ ⊤⊕a⊕(a∧b)`, `a↔b ≡ ⊤⊕a⊕b`).
- **Horn rules:** clauses with at most one positive literal (`a∧b→c` or `¬(a∧b)`). Non-Horn rules
  (`a→b∨c`) need case analysis — usually a sealed type.

## 6. Quantifiers (collections are finite domains)

Over a finite domain `∀` is a conjunction and `∃` a disjunction of the element cases, so §2 applies.

- `¬∀x P ≡ ∃x ¬P`; `¬∃x P ≡ ∀x ¬P`; `∀x P ≡ ¬∃x ¬P`. "none" is `¬∃ ≡ ∀¬`.
- `∀` distributes over `∧`: `∀x(P∧Q) ≡ ∀xP ∧ ∀xQ`. `∃` distributes over `∨`:
  `∃x(P∨Q) ≡ ∃xP ∨ ∃xQ`. Only one direction survives otherwise: `∀xP ∨ ∀xQ ⊨ ∀x(P∨Q)` and
  `∃x(P∧Q) ⊨ ∃xP ∧ ∃xQ`.
- Order matters: `∃y∀x P ⊨ ∀x∃y P`, never the reverse.
- Pulling a quantifier across a connective, `∀xA ∧ B ≡ ∀x(A∧B)`, requires `x` not free in `B`
  **and a non-empty domain**. On an empty collection `∀xA ∧ B` is `B` but `∀x(A∧B)` is `⊤`;
  `∃xA ∨ B` is `B` but `∃x(A∨B)` is `⊥`.
- Empty domain: `∀` (`all`, `none`) is `⊤`, `∃` (`any`) is `⊥`. `∀xP ⊨ ∃xP` only when non-empty, so
  a true `all` proves nothing about the collection having an element.
- Bound variables are placeholders: rename them apart so nested predicates never shadow each other.
