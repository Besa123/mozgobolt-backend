# Backend Design Principles and Lightest Kotlin Idioms

Use this reference when introducing a new class/interface/abstraction or simplifying dense backend
code. Principles guide judgment; never apply a pattern before its concrete problem exists.

## 1. SOLID & Clean Architecture in Kotlin Backends

- **Single Responsibility (SRP):** one class or function has one reason to change. Separate HTTP
  parsing/serialization (routing), business rules & state transitions (domain/service), and SQL /
  Redis / external API mechanics (data/adapters). When a service grows into a god class mixing
  validation, state transitions, and persistence orchestration, extract cohesive domain helpers or
  value types rather than suppressing complexity checks.
- **Open/Closed (OCP):** add new transports, storage backends, or notification channels by
  implementing a small port interface (`MessageRelay`, `ImageStorage`, `OutboxTransport`) rather
  than adding `if (mode == ...)` branches across stable callers.
- **Liskov Substitution (LSP):** every implementation of a port — real infrastructure adapter,
  no-op default, and test fake — must satisfy the exact same contract (`design-by-contract`).
- **Interface Segregation (ISP):** prefer small, role-focused interfaces (e.g., separate read/query
  or lifecycle hooks from high-frequency publish operations) so callers and fakes only depend on
  what they use.
- **Dependency Inversion (DIP):** domain/service code depends on small domain interfaces injected
  via constructors; wiring happens only in the composition root / DI module. Never fetch
  collaborators from global singletons or service locators.
- **Law of Demeter:** talk to immediate collaborators, not through chains (`a.b.c.d`). Put domain
  invariants and state checks on the object that owns the data instead of unpacking its fields in
  every caller.

## 2. Simplicity Rules (KISS, YAGNI, DRY, AHA)

1. **Name the concrete problem in one sentence.** If you cannot, you do not need a new class,
   interface, or layer (YAGNI). "Other features have one" is not a problem.
2. **Abstract on the second real case (AHA — Avoid Hasty Abstractions).** Duplication is cheaper
   than the wrong abstraction; never merge two flows that merely look similar today if they evolve
   for different reasons.
3. **DRY applies to knowledge, not accidental syntax.** One source of truth for a business rule,
   constraint, or wire constant — not a shared helper coupling unrelated features.
4. **KISS:** prefer flat, obvious Kotlin over clever generics, reflection, or deep indirection.

## 3. Lightest Kotlin Form of Classic Design Patterns

Most GoF patterns shrink to a Kotlin language feature. Reach for a full class hierarchy only when
the light form genuinely cannot express the contract.

| Problem | Classic pattern | Lightest Kotlin form |
|---|---|---|
| Pick concrete implementation per environment | Factory / Abstract Factory | Top-level factory function or DI binding returning the port interface |
| Many optional / combinable parameters | Builder | Default and named arguments; a builder only for multi-step validated construction |
| Copy with minor changes | Prototype | Immutable `data class` with `.copy(...)` |
| Single stateless helper | Singleton | `object` for pure/stateless logic; constructor-injected instance for anything stateful or with dependencies |
| Wrap incompatible third-party SDK | Adapter | Small adapter class behind a focused domain port interface |
| Add cross-cutting behavior (relay, resilience, metrics) | Decorator / Proxy | Interface delegation (`class Foo(private val delegate: Port) : Port by delegate`) |
| Simplify a complex subsystem | Facade | Small focused service interface hiding internal collaborators |
| Pass request through ordered steps | Chain of Responsibility | List of functions or pipeline interceptors |
| Encapsulate a pure action or policy | Strategy / Command | Function parameter `(T) -> R`, `fun interface`, or `sealed` type when inspectable/serializable |
| Behavior depends on lifecycle state | State | `sealed interface` with exhaustive `when` (eliminates boolean flags + nullable combos!) |
| Closed set of operations over variants | Visitor | `sealed interface` with exhaustive `when` |
| Fixed skeleton with varying steps | Template Method | Higher-order function taking the varying lambda(s) (e.g., `transactional { }`, `executePrepared(prepare = ..., commit = ...)`) |
| Explicit absence or empty case | Null Object | Explicit case in a `sealed` type or explicit no-op adapter that honors LSP |
| One-to-many async notification | Observer | Kotlin `Flow` / conflated channel with explicit backpressure & cancellation |
