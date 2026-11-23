# Logic in Kotlin/JVM

The propositional laws in the other references are timeless; these notes cover how Kotlin evaluates
and types logical expressions on the JVM.

## Operators

- `&&`, `||` short-circuit and are the default. Infix `and`, `or`, `xor` on `Boolean` **always
  evaluate both operands**; use them only when both sides are pure and total.
- `xor` is `⊕`. For two non-null `Boolean`s, `a != b` is `⊕` and `a == b` is `↔`.
- There is no implication operator. Write `!a || b`, and extract a named predicate when the rule
  matters (`val isPermitted = ...`).
- Precedence, high to low: prefix `!`, infix functions (`and`, `or`, `xor`, any `infix fun`),
  elvis `?:`, `in`/`is`, comparison, equality, `&&`, `||`. Infix `and`/`or` bind tighter than
  comparison/equality (`x > 1 and y > 2` does not parse as intended). Prefer `&&`/`||`, and
  parenthesize any mix.

## Nullable, SQL NULL, and floating-point traps

- For `Boolean?`, `x == true` is **not** redundant: it is `false` for both `false` and `null`, and
  `x != true` is `true` for both `false` and `null`. `a ↔ ⊤ ≡ a` holds only for non-null `Boolean`.
- Floating point (`Float`/`Double`): with `NaN`, `!(a < b)` differs from `a >= b` (`NaN` makes
  every `<, <=, >, >=, ==` comparison `false`!). Never rewrite `!(a < b)` to `a >= b` on floating-
  point values (coordinates, distances, speeds, prices) without handling `isNaN()` / `isFinite()`.
- Monotonic `System.nanoTime()`: signed subtraction `(a - b) <= 0` handles `Long` wrap-around; raw
  `a <= b` does not behave as a total order across wrap-around.

## Control flow

- `if` and `when` are expressions: a boolean-valued `if` reduces via if-then-else laws
  (`return if (c) true else false` → `return c`).
- A subject-less `when` is a DNF/CNF case list; a `when` over a `sealed` subject lets the compiler
  verify proof by cases exhaustively. Prefer sealed states over combinations of boolean flags and
  nullable fields.
- Early `return`/`continue`/`require`/`check` add premises to subsequent code (conditional proof).
  Kotlin smart casts are modus ponens over type/null guards.
- `takeIf`/`takeUnless` express `ite(c, x, null)`.

## Collections

- `all`, `any`, `none` are `∀`, `∃`, `¬∃`. `!list.any { p }` ≡ `list.all { !p }` ≡
  `list.none { p }`; `!list.all { p }` ≡ `list.any { !p }`.
- Empty collection: `all` and `none` return `true`, `any` returns `false`. A `true` `all { }` does
  **not** prove an element exists; check `isNotEmpty()` explicitly when required.
- Prefer `isNotEmpty()` over `!isEmpty()`; `none()` and `isEmpty()` mean the same.
- On a `Sequence`, `any`/`all`/`none` short-circuit in iteration order; keep predicates pure.
- Distribution (`logic-equivalences.md` §6): `all { p && q }` ≡ `all { p } && all { q }` and
  `any { p || q }` ≡ `any { p } || any { q }`. Neither `all { p || q }` nor `any { p && q }` splits
  that way. Check the empty-collection case before hoisting a predicate in or out of a lambda.
- Never shadow an outer lambda parameter in a nested lambda; name them distinctly.
