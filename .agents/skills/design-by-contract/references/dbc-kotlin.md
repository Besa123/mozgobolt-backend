# Design by Contract in Kotlin/JVM Backends

Theory in `dbc-theory.md` is timeless; Kotlin/JVM mechanics below describe how to express contracts
idiomatically and safely on the JVM.

## 1. Choosing the right mechanism

| Boundary / Contract Kind | Preferred Kotlin/JVM Mechanism | Why |
|---|---|---|
| Untrusted input (HTTP DTOs, headers, query params, webhooks, broker payloads, legacy DB rows) | Explicit validation returning a typed domain error (`AppResult.Error` / sealed failure) | Expected failure is part of the API contract; never crash with 500 on bad external input. |
| Domain value invariant (positive limit, valid latitude, non-blank slug, bounded page size) | `@JvmInline value class` + `init { require(...) }` paired with a boundary factory returning a typed error | Makes invalid values unrepresentable once past the boundary and eliminates repeated checks inside services. |
| Finite lifecycle / mutually exclusive states | `sealed interface` / `sealed class` phases with exhaustive `when` | Compiler enforces state preconditions instead of loose nullable fields + boolean flags or `0L` sentinels. |
| Internal caller precondition bug | `require(...)` / `requireNotNull(...)` (`IllegalArgumentException`) | Fails fast at the violation site with clear caller-fault semantics. |
| Internal state / invariant / postcondition bug | `check(...)` / `checkNotNull(...)` (`IllegalStateException`) | Signals a supplier/internal invariant breach distinct from bad caller arguments. |
| Unreachable branch after proven invariants | `error("...")` (`IllegalStateException`) | Prefer a sealed type first so the compiler proves unreachability statically. |

## 2. Critical JVM & Kotlin backend traps

### Trap A: `kotlin.assert` is disabled by default in JVM production
On the JVM, `kotlin.assert(...)` compiles to a bytecode assertion check that is **skipped unless the
JVM is launched with `-ea`**. Never rely on `assert(...)` for production preconditions or invariants:
use types first, `require`/`check` for runtime internal contracts, and test assertions in tests.

### Trap B: `require`/`check` inside exception-capturing wrappers (`runSuspendCatching` / `runSyncCatching`)
Result-catching helpers typically rethrow `CancellationException` and `Error`, and capture every
other `Throwable` — **including `IllegalArgumentException` and `IllegalStateException`**.

Consequence:
- Calling `require(...)`, `check(...)`, or an invariant-enforcing value-class constructor *inside*
  `runSuspendCatching { ... }` silently converts a programmer bug (or unvalidated external payload)
  into a generic infrastructure/domain error result.
- **Rule:** validate untrusted inputs explicitly into specific typed errors *before* constructing
  invariant-enforcing domain types, and place internal `require`/`check` preconditions *before*
  entering `runSuspendCatching`/`runSyncCatching` so real programming bugs fail fast during
  development and testing.

### Trap C: Sensitive data in contract failure messages
`require`/`check` messages and `toString()` outputs flow into structured logs, HTTP error handlers,
and crash/error trackers (e.g., Sentry). Never interpolate tokens, passwords, secrets, raw emails,
or exact private coordinates into exception messages or `toString()`. State *which* rule failed
(`"Radius must be positive"`), not the sensitive value, and redact `toString()` on sensitive value
types.

### Trap D: `kotlin.contracts` is NOT runtime Design by Contract
`kotlin.contracts.contract { returns() implies (...); callsInPlace(...) }` is a **compile-time hint**
to the Kotlin compiler for smart casts and definite initialization:
- The compiler **does not verify** that the function body satisfies the `contract { ... }` block,
  and emits **no runtime check**.
- An inaccurate `contract { ... }` causes unsound smart casts and runtime `ClassCastException` /
  `NullPointerException`.
- Use it only on tiny, rock-solid utilities where smart-cast ergonomics genuinely matter, backed by
  tests proving the stated implication.

## 3. Idiomatic backend patterns

### Value object with boundary parser + redacted `toString`
```kotlin
@JvmInline
value class Latitude(val degrees: Double) {
    init {
        require(degrees.isFinite() && degrees in -90.0..90.0) {
            "Latitude must be finite and within [-90.0, 90.0]."
        }
    }

    override fun toString(): String = "Latitude(<redacted>)"
}
```
Notice `degrees.isFinite()`: `Double.NaN in -90.0..90.0` is false, and checking `isFinite()` also
rejects infinities cleanly. At an HTTP or message boundary, parse through a boundary helper returning
a typed error instead of letting `IllegalArgumentException` escape.

### Sealed phase over nullable + sentinel + boolean flag
Instead of:
```kotlin
// Fragile: allows impossible combinations (ended = true, endedAt = null, seq = 0L meaning "legacy")
data class ShiftFence(val shiftId: Int, val isEnded: Boolean, val endedAt: Instant?)
```
Prefer:
```kotlin
sealed interface ShiftFence {
    val shiftId: Int
    data class Active(override val shiftId: Int) : ShiftFence
    data class Ended(override val shiftId: Int, val endedAtNanos: Long) : ShiftFence
}
```
Every `when (fence)` is now exhaustively verified by the compiler, and invalid combinations become
unrepresentable.

### Restoring representation invariants in `finally` (Meyer's "firefighter")
When a stateful buffer or in-memory structure claims work across a suspending boundary (e.g.,
draining a batch to write to a database), use `try / finally` with an explicit completion flag so
exceptions **and** `CancellationException` always restore the representation invariant (putting the
uncommitted batch back or clearing the in-flight slot) before propagating failure.

### Shared Port Contract Test Suites (LSP across real adapters and fakes)
When a domain port (repository, idempotency store, message relay, object storage) has both a real
infrastructure implementation and an in-memory fake or no-op:
- Create an `abstract class <Port>ContractTest` with `abstract fun createSubject(): <Port>`.
- Put precondition, postcondition (`old → new`), frame, error, concurrency, and cancellation tests
  in the base class.
- Subclass it for **both** the real adapter (running against Dockerized PostgreSQL/Redis) and the
  in-memory fake so behavioral drift between test doubles and production fails immediately.
