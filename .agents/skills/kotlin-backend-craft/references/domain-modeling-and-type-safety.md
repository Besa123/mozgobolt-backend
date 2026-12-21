# Domain Modeling, Type Safety & Architectural Boundaries

Deep Kotlin/JVM domain modeling, compile-time security invariants, immutable value objects, FSMs, role naming, arithmetic safety, and Hexagonal/DDD boundary craft.

## 1. Deep Modeling & Value Objects

- **Eliminate primitive obsession:** Wrap IDs, emails, currencies, quantities, `Timestamp` vs. `Duration`, and physical units in `@JvmInline value class` or immutable `data class` types with validated selectors and explicit conversions.
  - Prevents nonsensical operations (`weight + qty`, `partId == supplierId`) and enforces equality substitutability (`a == b => f(a) == f(b)`).
- **Conceptual Wholes:** Model inseparable pairs together — e.g., `Money(amountMinor: Long, currency: Currency)` or `Money(amount: BigDecimal, currency: Currency)`, never loose parallel fields or `Double`/`MONEY`.
- **Probe bounds & standards:** Check lower/upper domain bounds explicitly; **never** redefine external standards (ISO-4217 currency, ISBN, IANA timezones, E.164 phone numbers) by hand.
- **Creation consistency:** Require all mandatory invariants in the constructor (or `private` constructor + self-destructing builder / factory returning `AppResult`).
  - **Ban** public no-arg constructors and unrestricted JavaBeans `get`/`set` prefixes on domain entities — expose domain verbs (`markPaid()`, `assignTo(...)`).
  - Privatize setters when evolving legacy Active Record objects into rich domain models so illegal external mutation fails at compile time.
- **Deep immutability:** Copy incoming collections (`toList()` / `toMap()`) and ensure elements are immutable. Guard against dropped return values on non-mutating collection APIs.
- **Read-Once secret objects:** Wrap transient secrets in single-read/clearing containers that wipe or prevent accidental re-logging/serialization via `toString()`.
- **Equality & hashing:** **Never** persist runtime-randomized `hashCode()` values across processes or restarts.

## 2. Compile-Time Security & Atomic Whole-API Commands

- **Make insecure wiring uncompilable:** Encode security requirements in marker interfaces (e.g., `ConfidentialTokenStore`, `AuthenticatedTokenStore`, `SecureTokenStore`) paired with `private` constructors and overloaded factory methods so passing an unencrypted or unauthenticated store fails at compile time.
- **Atomic whole-API domain operations:** Expose whole intent commands (`transfer(from, to, amount)`) rather than exploitable split primitives (`withdraw` + `deposit`).
- **Derive identity from auth context:** Eliminate redundant `ownerId` / `authorId` fields from command DTOs — derive ownership exclusively from the authenticated principal/subject.
- **Typed permissions:** Model permissions with non-empty `EnumSet` / typed sealed sets — **never** fragile regexes (e.g., `r?w?d?` silently accepts `""`).
- **Immutable issued tokens:** When security-sensitive attributes change (role, email, password), issue a fresh token and invalidate the old one rather than mutating claims in place.

## 3. State Machines, CQS, ADTs & Distributed Contracts

- **Explicit State Objects / FSMs:** Replace tangled boolean flag matrices and implicit compensation chains with:
  - Explicit State Objects / `sealed interface` when `>= 2` lifecycle states exist.
  - Entity Snapshots for point-in-time historical reads.
  - Entity Relay for `>= 10` unidirectional lifecycle stages.
  - Explicit Saga transition tables (`Initiating → Transition → Action`).
- **CQS & Tell-Don't-Ask:** One client goal = one operation. Enforce encapsulation through the class API; pair `canExecute()` validation with an internal `execute()` precondition so bypass is impossible. Test only domain-significant preconditions.
- **Typed failures & uniqueness checks:** Model expected domain failures as `AppResult` ADTs (not exceptions). Use explicit duplicate-throwing uniqueness checks instead of `findFirst()` or Kotlin `singleOrNull()` (which silently hides `> 1` duplicates as `null`).
- **Remote vs. local boundaries:** Express idempotency keys, fencing-lease validity, monotonic-clock time sources, and consistency guarantees explicitly in Kotlin port/value-object contracts — keep remote RPC/DB ports distinct from local collection/iterator abstractions.

## 4. Ubiquitous Language, Framing & Hexagonal Boundaries

- **Name concrete human roles, never generic "User":** Collapse distinct risk/privilege profiles by naming 3–5 clear roles (e.g., `Buyer`, `Vendor`, `Dispatcher`, `Reporter`, `Bystander`).
- **Avoid preconception framing traps:** Separate the core functional goal (*"notify a waiting party their order is ready"*) from assumed implementations (*"collect phone numbers for SMS"*) — challenging the assumption unlocks simpler, zero-PII designs (e.g., short-code polling page).
- **1:1 Ubiquitous Language:** Mirror domain vocabulary directly in code identifiers — ban technical jargon, synonyms, polysemy, and redundant BC-internal class prefixes. Represent multiple subdomains inside one bounded context via packages/modules, and keep Context Maps version-controlled alongside ADRs.
- **Hexagonal Ports-and-Adapters (DIP):** Keep core domain logic independent of HTTP, DB, and broker adapters. Favor **composition over inheritance**, **Parnas information hiding**, deep modules with small interfaces, and **strict minimal DTOs** (avoid stamp coupling).
- **Separate `Messaging Mapper` from domain entities** and **ban dual-semantics field overloading** (never reuse a business key as dedup key, transport `MessageId` as sequence/claim-check, or sentinel order IDs as test flags). Encapsulate ACT state + callbacks in cohesive per-request process objects; use explicit ordered `when`/`default` dispatch instead of competing wildcard selectors.
- **Konsist / ArchUnit enforcement:** Encode bounded-context and layer import rules in automated tests so boundary drift fails CI.

## 5. Arithmetic & Syntax Footgun Elimination

- **Explicit braces & parentheses:** Never rely on operator precedence memory or braceless single-line `if`s across security/financial logic.
- **Checked / wider integer math:** Use `Math.addExact` / `multiplyExact`, `Long`, or `BigInteger` — guard **intermediate** products against silent wraparound before dividing or casting.
- **No floating-point accounting:** Never use `Float`/`Double` for money or exact sums (`1e30 - 1e7 - 1e30 == 0` underflow).

## 6. Temptation → Failure Trace → Sound Fix

| Temptation / Bug | Failure Trace | Sound Fix |
|---|---|---|
| Raw `Long` IDs & `Double` money | Caller swaps `(companyId, userId)` silently; `0.1 + 0.2 != 0.3` corrupts ledgers. | `@JvmInline value class` IDs + `Money(minorUnits: Long, currency: Currency)`. |
| `singleOrNull()` on unique lookup | Corrupted table has 2 rows → silently returns `null` (treated as "not found"). | Explicit check throwing/returning duplicate-data error when `size > 1`. |
| `ownerId` inside request command DTO | Attacker sends another user's `ownerId` → horizontal privilege escalation (BOLA). | Derive `ownerId` solely from authenticated principal; omit from DTO. |
| Boolean flags + nullable fields for saga | Illegal combinations (`isCancelled=true, completedAt!=null`) slip past review. | `sealed interface` state machine with explicit transition table. |
| `withdraw()` + `deposit()` public API | Partial failure or race doubles/loses funds between calls. | Single atomic `transfer()` domain command. |
| `r?w?d?` regex for permissions | Empty string `""` matches regex and grants ambiguous state. | Non-empty typed `EnumSet<Permission>`. |
| Generic "User" in specs/types | Collapses distinct `Buyer`/`Vendor`/`Admin` privileges into one over-broad role. | Concrete 3–5 role names across specs, DTOs, and policies. |
