---
name: design-by-contract
description: >-
  Design by Contract and formal specification for Kotlin/JVM domain types, value objects, ports,
  services, repositories, state machines, loops/retries/pagination, and test fakes. Covers
  preconditions, old-to-new postconditions, frame conditions, invariants, defensive vs. offensive
  boundaries, LSP behavioral subtyping across adapters/fakes, termination variants, and shared port
  contract tests. Not for pure docs or multi-instance isolation (distributed-correctness).
---

# Design by Contract

A contract makes obligations explicit between a **client** (caller) and a **supplier** (type,
function, service, repository, or state holder): what the caller must satisfy (**precondition `Q`**),
what the supplier guarantees (**postcondition `R`**), what must remain untouched (**frame**), and
what holds before and after every public operation (**invariant `I`**).

Contracts eliminate defensive clutter inside trusted internals while making external boundaries and
tests rigorous. Because a contract states observable promises independent of implementation, it also
serves as the **test oracle**.

## When and how much to apply

Scale rigor to risk — do not write formal derivations for trivial getters:

- **Lightweight (every non-trivial function/type):** answer three questions before coding:
  1. *What does it expect?* (`Q` — and is the caller external/untrusted or internal/trusted?)
  2. *What does it guarantee?* (`R` + what must **not** change)
  3. *What does it maintain?* (`I` — on both success and failure/cancellation paths)
- **Full pass:** domain value types, ports/interfaces with multiple implementations (real DB/Redis/
  storage adapters, no-ops, and test fakes), stateful hubs/buffers/reconcilers, auth/session
  lifecycles, custom loops/retries/pagination/batch-splitting algorithms, and any bug fix involving
  invalid state or off-by-one behavior.
- **Avoid contract ceremony (YAGNI):** enforce invariants with the lightest type or check that earns
  its keep. Do not add speculative wrappers or redundant runtime `check`s right after a trivial
  helper whose guarantee is already obvious.

Pair this skill with **`code-craft`** for propositional logic inside branches/guards, and with
**`distributed-correctness`** for DB isolation, multi-instance concurrency, clocks, fencing, and
distributed failure boundaries.

## Procedure

### 1. Specify the contract before writing code

State the contract in terms of observable state and inputs, not internal implementation details:

- **Precondition `Q`:** what must hold on entry, including whether empty collections/intervals are
  valid (`m* = m - 1` vs. `m* = m` in Fóthi). Follow Meyer's **No Hidden Clauses** and **Client
  Visibility** rules: every requirement must be expressible in terms the caller can observe, and
  satisfying `Q` entitles the caller to `R` with no hidden prerequisites.
  - **Demanding vs. tolerant choice:** if many callers need the *same* fallback, widen the contract
    (tolerant) and handle it once in the supplier; if callers need *different* recovery because the
    supplier lacks context, keep the precondition demanding.
  - **Concurrent TOCTOU rule:** never rely on a client-checked "check-then-act" precondition across
    coroutines, threads, or instances (state can change between check and call); make check-and-act
    atomic or return a typed domain outcome.
- **Postcondition `R`:** what holds on normal exit, relating initial values (`old` / parameter space
  `B`) to final values (`new` / result) via public queries rather than private fields. For expected
  failures, specify the exact typed domain error and resulting state.
- **Frame condition:** what observable state, columns, fields, or sibling records must **not**
  change (crucial for partial updates, `PATCH` mutations, and reconcilers).
- **Invariant `I`:** what is always true of an instance or state machine in every **observable
  state** (after construction, before/after every public call, and before invoking any external
  callback/listener that could re-enter the object).
- **Well-formedness check:** every input admitted by `Q` must have at least one valid output allowed
  by `R` (satisfiability), overlapping clauses must not demand contradictory postconditions, and
  every guard, query, or assertion expression must be pure (side-effect-free) and well-defined.

### 2. Draw the defensive vs. offensive boundary

Choosing the wrong side either turns bad external input into unhandled 500s or silently buries real
programmer bugs inside generic error paths.

- **Untrusted / external boundary** (HTTP requests/headers/params, webhooks, message-broker
  payloads, external API responses, persisted rows from older schemas): be **defensive**. Validate
  explicitly at the boundary and return a typed error value (e.g., `AppResult.Error` / sealed
  error). Never let untrusted input escape as an uncaught exception.
- **Trusted internal boundary / domain supplier** (after parsing into domain types, internal
  helpers, value-object constructors, state transitions): enforce contracts **via the type system
  first**, then with fail-fast runtime checks (`require` / `check`) where types cannot express the
  rule.
  - **Non-redundancy (Meyer):** either put a check in the precondition (caller obligation; supplier
    does not also write a defensive `if/else` fallback for it), or make it an expected case in the
    supplier's normal contract — never duplicate both.
  - Prefer **unrepresentable invalid states** (`sealed interface` phases instead of nullable fields
    plus boolean flags or `0L` sentinels, `@JvmInline value class` with validated `init`, non-empty
    wrappers) over repeating runtime checks across callers.
  - Keep internal `require`/`check` calls **outside** exception-capturing wrappers
    (`runSuspendCatching`/`runSyncCatching`): those wrappers catch non-`Error`,
    non-`CancellationException` throwables and would silently hide a programming bug as a generic
    failure result.
  - Never include secrets, tokens, passwords, raw emails, or sensitive identifiers in `require`/
    `check` messages or `toString()` output (they flow into logs and error trackers).

Open [references/dbc-kotlin.md](references/dbc-kotlin.md) for Kotlin/JVM specifics (`require`/`check`
vs. `kotlin.assert`, exception-wrapper interplay, `kotlin.contracts` caveats, and value/sealed type
patterns).

### 3. Protect invariants (abstract vs. representation)

Following Meyer and Fóthi's type model, distinguish two layers:

- **Specification invariant (`I_s`):** the domain truth callers rely on (e.g., a bounded radius is
  strictly positive; an active shift always references one owner).
- **Representation invariant (`I`):** internal consistency of private fields or backing indexes
  (e.g., an entity map and its secondary index stay in exact sync; a bounded buffer's `pendingCount`
  matches its queued plus in-flight items).

Rules for maintaining invariants:

- Establish `I` in every constructor/factory and preserve it on every public exit — **including
  failure and cancellation paths** — and **before invoking any external callback/listener**. Use
  immutable snapshots/copies or atomic state transitions so a mid-way failure never leaves
  half-mutated state.
- **Failure / cleanup discipline (Meyer's cook vs. firefighter):** normal code assumes `I ∧ Q` and
  guarantees `I ∧ R`; recovery/cleanup (`finally`, rollback, error handlers) assumes nothing about
  intermediate state and its duty is to **restore `I`** before either retrying (with a bounded
  variant) or propagating failure (**organized panic**). Never swallow an exception and return as if
  `R` succeeded.
- **Command-Query Separation (CQS)** where practical: keep queries pure (no observable mutation) and
  commands explicit so queries can be called freely in invariants, logs, and tests without distorting
  state.

### 4. Enforce behavioral subtyping (LSP) across adapters and fakes

Whenever a backend port/interface has multiple implementations — real infrastructure adapters
(PostgreSQL, Redis, S3, email/push clients), no-op/disabled implementations, and in-memory test
fakes — every implementation must honor the port contract:

- **Preconditions may only be weakened** (`Q_interface → Q_impl`): an implementation must accept
  every input the interface promises to accept. Never add an adapter-only restriction callers cannot
  anticipate.
- **Postconditions and invariants may only be strengthened** (`R_impl → R_interface`,
  `I_impl → I_interface`): every implementation must deliver the same ordering, deduplication,
  idempotency, error categories, and cancellation behavior promised by the port.
- **Fakes and no-ops are subtypes too:** a test fake that skips uniqueness checks, ignores fencing,
  or accepts invalid arguments creates false-green tests. Enforce the same contract in fakes.

### 5. Prove single-process loop termination and algorithmic bounds

For any non-trivial loop, binary-split recovery, retry loop, cursor pagination, or sweeper:

- **Loop invariant `P`:** construct `P` by weakening `R` (replace the full bound with the progress
  index, or drop the exit conjunct). Verify initialization (`Q → P`), preservation
  (`P ∧ guard → wp(body, P)`), guard well-definedness (`P` prevents out-of-bounds/null in `guard`),
  and exit (`P ∧ ¬guard → R`). Update coupled variables atomically so mid-step states never break
  coupling.
- **Termination variant `t`:** name a well-founded integer measure `t` that stays positive while
  continuing (`P ∧ guard → t > 0`) and strictly decreases each step (`t_new < t_old`) — e.g.,
  remaining attempts, remaining batch size (strictly halved on binary split), or remaining pages.
- **Complexity & parsing bounds:** check asymptotic bounds on hot or unbounded paths (avoid
  accidental quadratic scans, unbounded maps, or catastrophic regex backtracking / ReDoS), and never
  parse nested/recursive formats (JSON, HTML, SQL) with regexes.
- For multi-coroutine interference, DB isolation, clocks/fencing, or cross-instance liveness, follow
  **`distributed-correctness`**.

Open [references/dbc-theory.md](references/dbc-theory.md) for Hoare/Fóthi weakest-precondition
rules, loop derivation conditions, and exception-discipline details.

## Contract-driven unit and port tests

Write tests from the **documented contract**, not by mirroring the implementation line by line:

1. **Precondition tests:**
   - *Defensive boundary:* test valid and invalid partitions/boundaries (EP & BVA) and assert the
     exact domain error with zero partial side effects.
   - *Internal type/value object:* test rejected invalid construction (`IllegalArgumentException`)
     and accepted boundary values; assert redacted `toString()` where sensitive data applies.
2. **Postcondition & frame tests:**
   - Assert the `old → new` relationship explicitly.
   - Assert the **frame**: unrelated fields, sibling rows, or untouched state remain identical.
3. **Invariant preservation tests:**
   - Assert `I` after valid transitions, rejected/invalid calls, expected failures, rollbacks, and
     coroutine cancellations (including `finally` restoration).
4. **Shared Port Contract Test Suites:**
   - When a domain port has multiple implementations (e.g., real DB/Redis adapter + in-memory fake),
     extract an abstract `<Port>ContractTest` exercising `Q`, `R`, frame, error cases, and
     cancellation against **every** implementation so LSP drift fails immediately.
5. **Loop and boundary tests:**
   - Test empty input, single-element input, 0/1/max iterations, and exact termination at the retry
     or batch-size cap.

## References (open only what the task needs)

- [references/dbc-theory.md](references/dbc-theory.md) — Formal foundations from Bertrand Meyer
  (Eiffel DbC) and ELTE Fóthi/Dijkstra/Hoare (`wp`/`lf`, parameter space `B`, loop derivation rules,
  type specification `I_s` vs. representation invariant `I`, subtyping variance, exception
  discipline).
- [references/dbc-kotlin.md](references/dbc-kotlin.md) — Kotlin/JVM backend mapping:
  `require`/`check` vs. typed error results, why `kotlin.assert` is avoided on JVM, exception-wrapper
  interplay, `kotlin.contracts` caveats, value/sealed type patterns, and shared port contract tests.
