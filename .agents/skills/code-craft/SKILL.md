---
name: code-craft
description: >-
  Propositional-logic simplification and readable branching for Kotlin/JVM backend guards,
  auth checks, predicates, validation rules, state transitions, early returns, and collection
  quantifiers (any/all/none). Formalizes conditions, applies provably equivalent laws (De Morgan,
  absorption, resolution), replaces flag/sentinel matrices with sealed types, and verifies truth
  tables. Not for pure SQL schema design or infra config with no branching logic.
---

# Code craft: logic and readable branching

A condition is a proposition. You already know the laws; the failure mode is not applying them —
especially after fixing edge cases, when stacked `&&`/`||`/`!= null` clauses turn business logic
into unreadable walls papered over with complexity suppressions.

This is a required second pass after the code works, not optional polish. Correctness outranks
brevity: a rewrite that is not provably equivalent is a behavior change.

Notation: `¬ ∧ ∨ → ↔ ⊕`(xor) `⊤ ⊥`; `≡` = same truth table, replaceable; `⊨` = one-way
entailment, not replaceable.

## When this applies

- Every decision point you add, change, or audit: `if/else`, early return, `when` branch, nullable
  fallback, authorization guard, or reconciliation check.
- Two or more logical operators, a negated compound, or a negated comparison.
- Nested `if` or `else if` chains, sequential guards, or branches differing in one atom.
- A boolean flag or nullable/sentinel pair (`0L`, `null`) selecting behavior.
- A requirement worded "if / only if / unless / iff / neither / either / not both".
- Any `any`/`all`/`none` predicate, or any method tempting `@Suppress("CognitiveComplexMethod")` or
  `@Suppress("CyclomaticComplexMethod")`.

## Scope modes

- **Change review:** inspect every decision point you add or change, including simple one-condition
  branches. Check the requirement, both outcomes, ordering/side effects, and test coverage. Report
  nearby unrelated findings without rewriting them.
- **Explicit audit:** inspect every decision point in the requested files or flow across routes,
  services, repositories, hubs, and workers. Prioritize authorization, destructive actions, data
  loss, and concurrency guards first; then input boundaries and error/recovery paths; then
  hard-to-read predicates. Do not normalize untouched working code purely for style.

Scale the proof to the decision: a simple guard needs a lightweight contract/outcome check, not a
truth table. With three or more atoms, a negated compound, or ambiguous wording, run the full
procedure.

## Procedure

1. **Formalize.** Name each atom as an independent, affirmative fact. Write the requirement as a
   formula. Translate wording with [references/logic-inference.md](references/logic-inference.md) §D.
   Where English is ambiguous (inclusive `or`, `unless`, `if` vs. `iff`), choose deliberately and
   state the assumption.
2. **Draft, then reduce.** A literal transcription of step 1 is a fine first draft: correct by
   construction, however verbose. Then reduce one law at a time using
   [references/logic-equivalences.md](references/logic-equivalences.md).
3. **Verify equivalence** before replacing. Up to 4 atoms: enumerate both functions over all `2ⁿ`
   rows in a proof table; do not compare them in your head. More than 4 atoms: split on one atom
   (`f ≡ (x∧f[x:=⊤]) ∨ (¬x∧f[x:=⊥])`) or extract a named domain predicate or sealed state type.
   Check "Where the laws stop" first. A form that is only entailed (`⊨`) changes behavior — say so.
4. **Reason about branches** with [references/logic-inference.md](references/logic-inference.md)
   §A–C: what a guard sequence establishes (forward), whether a check is already implied (backward:
   `premises ∧ ¬claim` unsatisfiable means redundant), and which branches are dead or always true.
5. **Select tests by risk.** Cover every distinct observable outcome and high-risk condition effect
   using EP, BVA, Decision Table, State Transition, and MC/DC where warranted — not a blind
   Cartesian product of every syntactic combination.

## Reducing: what "simplest" means

Measure, in priority order: fewer atom occurrences (no repeated/redundant check), fewer
connectives, fewer negations, shallower nesting. Each step must strictly lower the measure. A step
that lowers a count but hurts readability (golfed one-liner, clever `xor`) is **not** a reduction:
keep the readable form or extract named domain predicates. Ties go to the form that reads as the
business requirement is spoken.

Order of laws (cheap eliminations first):
1. **Eliminate:** identity, annihilator, complement, double negation, tautology/contradiction.
2. **Remove repeats:** idempotence, absorption, redundant negation, neighbor merge, consensus.
3. **Replace operators:** implication, biconditional/xor, boolean `if-then-else`, literal compares.
4. **Reposition negation:** De Morgan until negations sit on atoms, then absorb into total-order
   comparisons; or factor one `!` out when it replaces several.
5. **Factor:** distribute right-to-left (hoist common terms); expand to DNF/CNF only to build a
   decision table or when it strictly simplifies the result.
6. **Shape the flow:** flat guard clauses (exportation), named domain predicates, or a `sealed`
   state type with an exhaustive `when`.

## Result properties

- Positive phrasing; no double negation; no negatively named booleans (`!isNotActive`).
- No repeated subcondition (idempotence, absorption); no tautology or dead branch inside.
- Flat control flow: early return / guard clauses instead of deep nesting.
- Each non-trivial predicate named by what it means in the domain; mixed `&&`/`||` extracted or
  parenthesized.
- Finite state combinations modeled as a `sealed` type with exhaustive `when`, not loose booleans
  plus nullable/sentinel fields.

## Where the laws stop (check before applying)

1. **Order and effects.** `∧`/`∨` commute only over pure, total operands. In `&&`/`||` the left
   operand often guards the right (null, bounds, cost, I/O). Preserve that guard order.
2. **Partiality.** An operand that can throw or diverge breaks equivalences that assume every
   operand evaluates.
3. **Not two-valued.** `null` (`Boolean?`), `Float`/`Double` `NaN`, SQL `NULL`. `¬(a < b) ≡ (a ≥ b)`
   holds **only** for total orders (not `NaN`!).
4. **Dependent atoms.** The laws treat atoms as independent. Related atoms (`x > 5 ⊨ x > 3`) create
   impossible truth-table rows — drop impossible rows before simplifying.
5. **Same snapshot.** Equivalence assumes both sides read the same immutable state. Mutable fields,
   clocks, and I/O break it; snapshot values into `val`s first.
6. **Empty collections.** `all`/`none` are `true` and `any` is `false` on empty collections;
   quantifier laws assuming a non-empty domain fail ([references/logic-equivalences.md](references/logic-equivalences.md) §6).
7. **Exportation with `else`.** `if (a) { if (b) X }` ≡ `if (a && b) X` only when no `else` hangs
   off either `if`.

## References (open only what the task needs)

- [references/logic-equivalences.md](references/logic-equivalences.md) — Classical equivalence
  laws by shape (De Morgan, absorption, resolution, implication family, normal forms, quantifiers).
- [references/logic-inference.md](references/logic-inference.md) — Valid/invalid argument forms,
  semantic status, forward/backward branch inference, and translating English specs into formulas.
- [references/logic-kotlin.md](references/logic-kotlin.md) — Kotlin/JVM operator precedence,
  `Boolean?`, `NaN` traps, `when`/smart-cast ergonomics, and collection quantifier semantics.
