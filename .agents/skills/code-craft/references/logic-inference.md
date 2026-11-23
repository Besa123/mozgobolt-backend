# Logic: reasoning about conditions and specs

`logic-equivalences.md` rewrites an expression. This file reasons from premises: what a branch
guarantees, what a check adds, whether a claim holds, what a requirement means. Rewrite laws apply
to a sub-expression; inference rules apply to whole premises and give only `⊨` (a weaker claim),
never a replacement. Replacing a sub-expression is licensed by substitution of equivalents: if
`A ≡ B`, swapping `A` for `B` anywhere inside a larger condition preserves the whole.

## A. Valid argument forms (premises ⊢ conclusion)

| Form | Pattern | Use in code |
|---|---|---|
| Modus ponens | `a→b`, `a` ⊢ `b` | Inside a branch where `a` holds, `b` may be assumed; do not re-check it. Type narrowing is the compiler doing this. |
| Modus tollens | `a→b`, `¬b` ⊢ `¬a` | The guarantee failed, so the trigger did not hold. Backward reasoning when debugging or placing an assertion. |
| Hypothetical syllogism | `a→b`, `b→c` ⊢ `a→c` | Rule chains and state reachability. A rule already implied by a chain is redundant. |
| Disjunctive syllogism | `a∨b`, `¬a` ⊢ `b` | The `else` side of an exhaustive split. A sealed type's remaining case. |
| Proof by cases | `a→c`, `b→c`, `a∨b` ⊢ `c` | Every branch establishes `c`, and the branches cover everything, so `c` holds after the `when`. Needs exhaustiveness. |
| Constructive dilemma | `a→c`, `b→d`, `a∨b` ⊢ `c∨d` | Cases with different outcomes: the result is one of them. |
| Destructive dilemma | `a→c`, `b→d`, `¬c∨¬d` ⊢ `¬a∨¬b` | Two outcomes cannot both occur, so their triggers cannot both hold. |
| Simplification / conjunction | `a∧b` ⊢ `a`; `a`, `b` ⊢ `a∧b` | Facts from separate guards combine; a conjunct is available alone. |
| Addition | `a` ⊢ `a∨b` | If `a` holds, `a∨b` holds without evaluating `b`. |
| Resolution | `a∨b`, `¬a∨c` ⊢ `b∨c` | Eliminates `a`. Generalizes modus ponens, disjunctive syllogism, and neighbor merge. |
| Modus ponendo tollens | `¬(a∧b)`, `a` ⊢ `¬b` | Mutual exclusion: "not both" plus one holding rules the other out. |
| Absorption (inference) | `a→b` ⊢ `a→(a∧b)` | In the branch where `a` holds, `a` is available alongside `b`. |
| Monotonicity, cut | `Γ ⊨ g` ⊢ `Γ,h ⊨ g`; `Γ ⊨ g₁`, `Γ ⊨ g₂`, `{g₁,g₂} ⊨ c` ⊢ `Γ ⊨ c` | Extract a proven intermediate fact as a named `val` or predicate and reuse it as a lemma. |
| Conditional proof (deduction theorem) | `Γ, a ⊨ b` iff `Γ ⊨ a→b` | A sequence of guard clauses with early exits establishes premises for the remaining body (exportation as control flow). |
| Reductio / refutation | `Γ ⊨ g` iff `Γ ∪ {¬g}` is unsatisfiable | Assume the negation and search for a contradiction; a surviving row is the failing counterexample test case. |
| Biconditional rules | `a↔b`, `a` ⊢ `b`; `a↔b`, `¬a` ⊢ `¬b`; `a→b`, `b→a` ⊢ `a↔b` | Unlike `→`, `↔` lets you conclude from the negation too. |
| Ex falso | `a`, `¬a` ⊢ any `c` | Contradictory premises indicate a dead branch — delete it rather than reasoning inside it. |

One-way (`⊨`, never rewrite with these): strengthening an antecedent `a→b ⊨ (a∧c)→b`; weakening a
consequent `a→b ⊨ a→(b∨c)`; `¬a ⊨ a→b`; `b ⊨ a→b`.

## B. Invalid forms (formal fallacies; each is a recurring bug)

- **Affirming the consequent:** `a→b`, `b` ⊬ `a`. "We saw the effect, so the cause happened."
- **Denying the antecedent:** `a→b`, `¬a` ⊬ `¬b`. "The trigger is absent, so the outcome is absent."
- **Converse / inverse confusion:** `a→b` is not `b→a` and not `¬a→¬b`.
- **Affirming a disjunct:** `a∨b`, `a` ⊬ `¬b` (`or` is inclusive).
- **Quantifier shifts:** `∀x∃y ⊬ ∃y∀x`; `∀xP∨∀xQ ⊢ ∀x(P∨Q)` but not back; `∃x(P∧Q) ⊢ ∃xP∧∃xQ`
  but not back.
- **Vacuous truth taken as evidence:** an implication with a false antecedent, or `all` on an empty
  collection, is true and says nothing about any element existing.

## C. What the semantic status of a condition means

- **Tautology** (true in every row): check is redundant; delete it and its dead `else`.
- **Contradiction** (true in no row): branch is dead; delete it.
- **Contingent** (true in some rows, false in others): real decision; test both sides.
- **Equivalent** `A ≡ B`: same truth table (`A ⊨ B` and `B ⊨ A`). Only equivalence permits a rewrite.
- **Entailment** `A ⊨ B`: every row where `A` holds has `B` holding. Checking `B` after `A` is
  redundant. When branches overlap this way, place the more specific branch first.
- **Dependent atoms:** delete impossible rows (e.g., `x > 5` with `¬(x > 3)`) before simplifying.
- **Forward inference:** compute the narrowest consequence of a guard sequence to see what it
  actually guarantees.
- **Backward inference:** add `¬claim` to the premises; if no row survives, `claim` is already
  implied.

## D. Translating a requirement into a formula

1. Split into statements that can be true or false; name each affirmatively.
2. Map connective words below. 3. Resolve ambiguity explicitly. 4. Verify against requirement
examples (each example is one truth-table row).

| Wording | Formula | Trap |
|---|---|---|
| a and b; a but b; a although b | `a∧b` | "but"/"although" add contrast, not logic |
| a or b; at least one | `a∨b` | inclusive by default; "either…or / not both" → `a⊕b` |
| not a; no; without | `¬a` | |
| if a then b; b if a; when a, b; b whenever a; a is sufficient for b; b is necessary for a | `a→b` | in requirements, "if" often means `↔`; confirm what happens when `¬a` |
| a only if b; a is necessary for b; b is sufficient for a | `a→b` | direction: "only if" points at the necessary condition ("only admins can delete" is `delete→admin`) |
| a if and only if b; exactly when; necessary and sufficient | `a↔b` | |
| a unless b | `¬b→a` (≡ `a∨b`) | natural language often intends `a⊕b`; state the choice |
| neither a nor b | `¬a∧¬b` (≡ `¬(a∨b)`) | |
| not both a and b | `¬(a∧b)` (≡ `¬a∨¬b`) | differs from "both not": `¬a∧¬b` |
| at most one of a, b, c | no pair holds: `¬(a∧b)∧¬(a∧c)∧¬(b∧c)` | |
| exactly one of n | count equals 1 | not n-ary `⊕` for n ≥ 3 |
| all / every | `∀` | empty set: true |
| some / there is | `∃` | empty set: false |
| no / none | `¬∃` ≡ `∀¬` | |
| not every / not all | `∃¬` | differs from "every not" (`∀¬`) |
