# Formal Spec & State-Machine Verification (TLA+/Model Checking)

Anchored to Kotlin/JVM, PostgreSQL. Spec-first verification of *critical state machines* — the concurrency/rotation/idempotency/leasing primitives where unit/integration tests miss interleavings. Apply before coding those primitives.

## 1. Spec-first (planning-driven development)

- **Write a formal spec and model-check it to find design bugs before code.** State the spec as `Init` (start state), `Next` (allowed transitions), and the properties to check (`Invariant` for safety, temporal formulas for liveness). A code implementation *refines* the spec and must preserve its observable invariants.
- **Model reality, not the happy path**: model all inputs, process interleavings, and failure branches. A single constant assignment or one state count is not a proof.
- **Keep a `TypeInvariant`** checking every type/bounds/duplicate/resource invariant; a set is not a multiset — duplicate-sensitive state needs sequences/identities with cardinality agreement.

## 2. Safety vs liveness (assert separately)

- **Safety** = "something bad never happens" — check it at every reachable state. A safety pass does **NOT** establish termination or progress.
- **Liveness** = "something good eventually happens" — needs explicit **fairness** assumptions and separate checking. Never use symmetry sets with temporal properties.
- **Temporal quantifier scope is semantic**: `\A t: <>(pc[t] = "CS")` is per-thread progress; `<>(\A t: pc[t] = "CS")` is a different (global) claim.

## 3. Atomicity — the invariant that matters

- **Check-and-act must be one atomic action** backed by a real conditional write/constraint (`ON CONFLICT`, `CHECK`, `FOR UPDATE`, single `UPDATE ... WHERE`). Splitting labels cannot hide a check-then-act race; modeling it as two steps *is* the bug.
- **Atomic read-modify-write = one indivisible label/transaction.** Ghost/history data is observation-only and can never enable or block behavior.
- **A result is consumed only when its attempt/count matches the current assignment** (per-attempt accounting, never a scalar across reassignment); **outstanding reservations/leases must not be reset while work may still consume them.**
- **Timeouts prove nothing** — only a current fencing epoch may commit.

## 4. `CHOOSE` and quantifiers

- `CHOOSE` requires a non-empty, uniquely-correct witness; vacuous universal quantifiers prove nothing; ties must return all optima (don't pick an arbitrary winner).

## 5. Applying to Kotlin/JVM critical state machines

The primitives most worth specifying + model-checking in a backend:

- **Refresh-token family rotation** — reuse of a rotated token revokes the whole family atomically.
- **Idempotency** — exactly one committed effect per key, even under concurrent retries.
- **Outbox / after-commit dispatch** — the outbox row commits in the same transaction as its mutation.
- **Sync cursor** — acks only a gap-free, durable prefix (no lost update).
- **Lease/fencing** — only a current epoch may commit; a stale holder is fenced, never double-commits.
- **Per-entity conflation (SSE)** — a slow subscriber skips intermediate positions but always receives latest state incl. `Offline`.
- **Dual-write / schema-migration cutovers** — verify safety (no lost/divergent writes across old+new stores or schemas) and liveness (backfill + drain converge) across crash/retry interleavings before shipping.

Model each as a spec with its safety invariant + liveness/fairness, then translate the invariant into a real DB constraint/conditional write + a concurrency test.

## 6. Kotlin/JVM anchors

- TLA+/PlusCal + TLC model checker (Toolbox) is the tool; the *invariant* it finds is what you encode as a PostgreSQL constraint (`UNIQUE`, `CHECK`, `FOR UPDATE`, `ON CONFLICT`) and a deterministic concurrency test (Testcontainers, two workers, exact success counts + final state).
- `design-by-contract` + `testing-craft` (property-based) complement the spec: turn each spec invariant into a property test.
