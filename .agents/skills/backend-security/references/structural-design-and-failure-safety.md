# Structural Security, Domain Primitives, State Integrity & Safe Failures

Concrete rules for making security bugs unrepresentable by design: domain primitives, read-once secrets, creation & state integrity, cross-context boundaries, safe failure/logging separation, and pipeline verification.

---

## 1. Domain Primitives, Conceptual Wholes & Read-Once Secrets

- **Domain Primitives (static taint safety):** Replace raw primitives (`String`, `Int`, `InetAddress`) for every constrained domain concept with `final`/immutable types enforcing lower **and** upper bounds + lexical/syntax invariants in their constructor. Once constructed, downstream code trusts invariants without scattered defensive `!= null`/regex rechecks or fake `Optional`/`T?` wrappers on mandatory fields.
- **Conceptual Wholes ("Whole Value"):** Never split tightly coupled concepts into **partial domain primitives** (e.g., `Amount` without `Currency` -> multi-currency sums corrupt totals; currency transitions like Slovenia's 2007 tolar->EUR switch overpay historical orders). Model `Money(Amount, Currency)` using `BigDecimal` or `Long` minor units (**NEVER `float`/`double`**) and assert currency equality inside `Money.add()`.
- **Bounded-Context Discipline:**
  - Define invariants for *your* bounded context, not blind global specs — **but NEVER silently redefine a well-known external standard** (e.g., overloading ISO `ISBN` with internal ID prefixes; introduce a wrapper like `BookId`).
  - **Public API Separation & Least Information:** Never expose internal domain primitives/entities directly across public REST/RPC boundaries (Shared Kernel lock-in). Accept protocol DTOs and parse into domain primitives immediately at the boundary. Design read APIs with explicit field projection (`items=[...]`) and **minimal default field sets** so callers do not pull unnecessary PII.
  - **Opaque Non-Predictable IDs:** Use CSPRNG IDs (>=120–160 bits) rather than sequential counters (`1, 2, 3...`, which leak customer growth velocity via `ID_t2 - ID_t1`) or PII-derived identifiers. Remember RFC 9562 **`UUIDv7`** (`uuidv7()`) embeds ~ms creation timestamps — never expose raw UUIDv7s externally when creation timing/volume is sensitive, and never use UUIDv7 as a secret capability token.
  - **DRY Knowledge, Not Text:** Never merge coincidentally identical regexes (`OrderNumber` vs. `ZipCode` matching `[0-9]{5}`) into a shared `Util` library (creates distributed-monolith coupling). Conversely, eliminate *DRY false negatives* where one business rule is re-encoded differently across files.
- **Read-Once Objects for Transient Secrets (`<password>`, `<ssn>`, `<credit-card>`, `<opaque-token>`):**
  - `final` class with `private transient final AtomicReference<String>` (`getAndSet(null)` single-read) OR defensively cloned `char[]` zeroed via `Arrays.fill(..., '0')` on first read.
  - Mask `toString()` (`"*****"`); implement `Externalizable` throwing `UnsupportedOperationException` in `writeExternal`/`readExternal`.
  - **Payoff:** Turns accidental logging, exception leaks, or container session-to-disk serialization (e.g., Tomcat shutdown) into fast-failing CI/staging exceptions before production.

---

## 2. State Integrity & Complexity Control

- **Creation Consistency (ban half-built entities):**
  - **NEVER** expose a public no-arg constructor + setter-based initialization (adding a new mandatory compliance field produces zero compiler errors -> ownerless/invalid records).
  - Pass all mandatory fields to the constructor, OR use a `private` entity constructor + `Builder` whose `build()` runs `checkInvariants()` and **self-destructs** (`product = null`; guard all builder methods with `validState(product != null)`). Keep builders short-lived (one request); model multi-request creation as explicit entity states.
  - **ORM / Exposed Rehydration:** Prefer separate persistence records mapped explicitly into validated domain constructors. If directly mapping JPA entities, keep no-arg ctor `private` with field-level annotations and run `@PostLoad` `checkInvariants()` whenever the DB is not strictly single-app-owned.
- **Deep Reference & Collection Integrity:**
  - Remove unrestricted JavaBeans setters (`setPaid(boolean)` -> unidirectional `markPaid()`).
  - Never return mutable internal references (`java.util.Date`, `StringBuffer`, mutable `List`). Use `java.time.*` and immutable elements.
  - **Element Immutability Invariant:** An unmodifiable list containing mutable items still fails (attacker mutates an item's price in-place inside an unmodifiable cart list). Expose defensive copies/unmodifiable views **only of immutable elements** (in Kotlin: `.toList()` defensive copy of immutable `val`-only types).
- **Taming State Complexity:**
  - *Partially Immutable Entities:* Mark invariant identity fields `final`/`val` referencing immutable domain primitives (blocks post-payment owner hijacking).
  - *Entity State Objects (>=2 states with distinct rules):* Replace scattered `"just an if"` service guards with a domain-named state object/sealed state machine invoked at the top of every entity method.
  - *Entity Snapshots:* Separate lock-free immutable read snapshots from write services (eliminates intrinsic `synchronized` contention and DB page-level read locking, and enforces read/write privilege separation).
  - *Entity Relay (>=10 strictly unidirectional states):* Split into distinct phase entities with clean one-way handovers (`PreliminaryOrder -> DefinitiveOrder -> RejectedOrder`). Challenge bidirectional "tangled yarn" graphs with domain experts.
- **Strict Uniqueness Lookup:** Never use `.findFirst()` (or Kotlin `singleOrNull()`, which silently returns `null` on >1 items too!) where domain uniqueness is required — fail loudly on duplicate records.
- **Storage-Enforced Ledgers, Redemption-Time Idempotency & Audited Metadata CDIs:**
  - Enforce zero-sum double-entry (`sum(debits + credits) == 0`) and dual-register (`Ascending + Descending == Total Setting`) invariants in the ACID database schema via validated TPs (never UI-only skins), reconciled against **independent external reality** (balanced books still hide fictitious entities).
  - Mint fresh per-attempt idempotency keys (`UNIQUE(tenant_id, idempotency_key)`) decoupled from human paperwork refs (UK £20m SWIFT duplicate-drop bug); enforce single-use vouchers/tokens via two-phase `ISSUED/GREYLISTED -> CONSUMED/BLACKLISTED` at **authoritative server redemption** (not brittle client print/display time); guard read-modify-write races with optimistic locking (`WHERE id=? AND version=?`, defeating canteen-card superposition).
  - Treat identity, contact, payout, and device-binding metadata as **security-critical audited CDIs** (unedited balance + un-audited address edit -> card/PIN hijack); track cumulative **chain/lineage aging** on suspense/pending items (not single-entry age); fail closed on brown-out/crash/checksum faults (Soweto meter recall). Remember **reliability–security coupling**: lowering background operational error rates shrinks workaround fraud surfaces.
- **Avoid the Soft-Delete Trap:** Keeping closed/deleted accounts in live tables behind an `is_deleted` flag forces every query and batch job to check the flag (one missed check emails or exposes a deleted user). Snapshot to an isolated cold/offline recovery backup and **purge immediately from live tables**; delete retained data whenever disclosure liability exceeds retention value.

---

## 3. Cross-Context Semantic Boundaries & Safe Failure / Logging Design

- **Prevent Cross-Service Semantic Drift ("Free Insurance Policy"):**
  - Reusing one event/term (`Payment`) across contexts with different meanings (unfunded Bank Giro request vs. cleared cash) causes silent, legally binding integrity breaches even when every service works "as spec'd."
  - **Rule:** Start specific (`CashPayment`, `GiroPayment`), run adjacent-domain deliberate discovery, and emit explicit reconciled terms (`PolicyPayment` only on cleared confirmation). **NEVER redefine an existing cross-service term in place** — introduce a new term and deprecate the old.
  - **Aggregator PII Sensitivity:** Benign fragments become high-sensitivity PII when joined across contexts (e.g., vehicle/plate ID + geolocation + timestamp = real-time tracking). Treat aggregator/fan-out services as high-sensitivity CIA-T targets; query authoritative sources directly.
- **Separating Business Failures from Technical Exceptions & Uniform Timing:**
  - **NEVER** mix expected business failures and technical exceptions under one exception type or parse exception message strings to branch.
  - Model expected business failures as explicit typed **`Result` ADTs (`AppResult<T, E>` / `sealed interface`)** so failures stay inside the context that knows data sensitivity; reserve thrown exceptions strictly for bugs, violated invariants, and technical faults. Back per-source handling with a transaction-scoped top-level handler that rolls back state-changing requests atomically on unhandled errors (Ariane 5 lesson).
  - **Zero Business Data in Technical Exceptions:** Technical exceptions flow to global error handlers/logs; even seemingly benign business data becomes sensitive across contexts. Include only technical metadata (e.g., DB ID).
  - **Collapse Sequential Timing-Oracle Lookups:** Multi-step sequential DB checks (`lookup phone -> if found lookup account`) leak record membership via latency delta; collapse into a single uniform-time query (plus uniform dummy work for absent accounts).
- **Logging Hygiene, Physical Stream Separation & Filtered Views:**
  - **NEVER** log unchecked `String`s, raw passwords/tokens (in *any* tier), raw rejected input verbatim, or domain objects via `toString()` (**especially Kotlin `data class` auto-generated `toString()`**, which silently dumps newly added PII fields!). Log explicit safe field accessors only.
  - **Physically Separate `audit` / `behavior` / `error` Streams:** Log levels (`INFO`/`ERROR`) express urgency, NOT confidentiality. Route categories through a domain-oriented logger API to **physically separate log streams/stores** (never filter views over one mixed log — view bugs cause GDPR leaks). Only `audit` may hold sensitive data; **strip raw parser exception messages from `error` logs** (parsers embed rejected PII/SSNs in exception text).
  - **Privacy-Preserving Filtered Log Views (when sensitive operational logs must be inspected):** Declare every field's disposition in an explicit schema (`0`/non-sensitive, `private`, `minute` rounding, `country` geo-bucketing) and default staff to per-session digest-derived pseudonyms + safe shape hints (`US1(v4)`, `USER1(3)`). **Anti-Oracle Rule:** **NEVER allow exact-value searches on filtered fields** (`[IP = 1.1.1.1]` unmasks pseudonyms); allow queries only on displayed pseudonyms (`[IP = US1]`). Gate break-glass unfiltered access behind ticketed scope + time window + separate approver + independent meta-audit log (`Logger Root Recorder`) + `Cache-Control: no-store` + daily rotating AES key.

---

## 4. Pipeline Verification, Feature Toggles & Level-3 Learning

- **4-Tier Domain Primitive Tests (CI Gate):** Every domain primitive runs automated **Normal**, **Boundary** (exact min/max & state edges), **Invalid** (`null`, `"null"`, control chars, Unicode, OWASP/Wfuzz SQLi+XSS payloads for second-order harm), and **Extreme** (10K–40M char lazy `Supplier` payloads catching OOM/ReDoS), plus **dependency-failure tests on valid input**.
- **Feature Toggle Discipline:** Untested prod-OFF toggles hiding unfinished APIs leak publicly on config merge errors. Test **every toggle ON & OFF** (asserting disabled side effects never execute) AND **all active toggle combinations** (never risk-analyze subsets — minimize and delete stale toggles). Require authorization + who/what/when audit logs on runtime toggle changes.
- **Config Hot Spots, Implicit Defaults & Domain DoS:** Assert resulting security behavior (not config getters) for headers, TLS, parsers (CI Billion Laughs payload test), auth, and an **exact allowlist of enabled HTTP methods** (catching default `TRACE`/XST). Simulate **Domain DoS** (abusive exploitation of valid business rules like mass booking/cancellation).
- **Availability, Alert ROC (<15% FP), Base-Rate Paradox & Fault-Masking Canaries:**
  - Engineer containment so `Delay_post_detect > T_detect + T_alarm + T_respond`; shed load gracefully under partial capacity loss (losing 2/3 lets 100% traffic self-DoS the remaining 1/3); test recovery via **unannounced failover drills** covering both physical loss and slow logical corruption.
  - **Base-Rate Paradox & Operator Fatigue Cliff:** At 10 attacks/$10^6$ sessions and 0.1% FP, false alarms swamp true alarms **100:1**; false-alarm rates **>15%** degrade operators and invite alert-fatigue DoS. Prioritize high-precision state-invariant alerts and honeytoken/canary traps; inject frequent synthetic alerts (multiple/shift cuts misses 60–75% -> ~20%); treat comms-cut/heartbeat loss as P1; **never wire noisy spoofable detectors to automatic blocking (IPS self-DoS)**.
  - **Anti-Fault-Masking:** Redundancy (TMR) and secrecy controls can silently mask systemic defects (identical-PIN mailer bug) -> add privacy-preserving invariant health assertions/canaries.
- **Antifragile Response (Level-3 Systemic Learning):** Separate emergency *Incident Handling* (contain + preserve forensics) from *Problem Resolution* (product + process). Never stop at Level-1 ("patch only reported pen-test bug") — execute Level-2 (find all sibling bugs codebase-wide) and **Level-3** (themed retrospective, permanent CI gate, and living review checklist update).

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack / Failure Trace | Sound Fix |
|---|---|---|
| Raw `int quantity` without lower/upper bounds | `quantity = -1` -> billing no-ops, AR mails cash credit, inventory +1, shipping drops exception (or DIY cart discount) -> undetected revenue bleed. | Immutable `Quantity` enforcing `0 < q <= max` + order total cap; forbid raw `int` in domain APIs. |
| `Amount` without embedded `Currency` (partial domain primitive) | Summing multi-currency POs produces silent garbage; currency switch (tolar->EUR) pays historical 100k-tolar PO as 100k EUR. | Model conceptual whole `Money(Amount, Currency)` with `BigDecimal`/`Long` minor units; assert matching currency on ops. |
| Public no-arg ctor + setters, or reusable `Builder` | New mandatory field gives zero compiler warnings -> ownerless account created; second `build()` mutates released entity bypassing invariants. | Require mandatory fields in ctor or `private` ctor + self-destructing `Builder` (`product = null`) + `@PostLoad`/mapper `checkInvariants()`. |
| Unmodifiable `List` containing mutable elements | Attacker adds 100 kg item at $9/kg, then mutates item object's price to $0.01/kg in-place despite unmodifiable list. | Make elements immutable domain primitives/VOs AND expose defensive copy/unmodifiable view. |
| Logging `"Received $entity"` (Kotlin `data class` `toString()`) or session-cached entity | Newly added PII/secret field silently dumps into logs or Tomcat session-shutdown disk serialization. | Wrap secrets in Read-Once Objects (`Externalizable` throwing, masked `toString()`); log explicit safe accessors only. |
| Untested prod-OFF feature toggle hiding unfinished endpoint | Config merge error amidst toggle sprawl flips toggle ON -> unauthenticated public exposure. | Automated ON/OFF + full active-combination CI tests; prune toggles aggressively; authorize + audit runtime flips. |
| Single mixed log with filtered views, or business data in technical exceptions | View-filter bug exposes `audit` PII to `behavior` viewers (GDPR breach); DB timeout dumps PII or parser exception text into error logs. | Physically separate `audit`/`behavior`/`error` streams; `Result` ADTs for business failures; zero business data or raw parser text in error logs. |
| Soft-delete `is_deleted` flag in live tables, or exact-value search on filtered logs | Batch mailer forgets `WHERE NOT is_deleted` and emails deleted user; unauthorized log viewer queries `[IP = 1.1.1.1]` and unmasks `USA888`. | Snapshot deleted accounts to isolated cold backup and purge live tables immediately; allow filtered log queries on displayed pseudonyms only. |
| Unaudited metadata edits, suspense single-entry age, client-print single-use, or reused paperwork ref | Clerk changes address -> steals reissued card; 3-day suspense kited for 2 yrs; paper jam breaks print-time stamp; £20m SWIFT split dropped as duplicate. | Audit contact/payout metadata as CDIs; track cumulative lineage age; use `ISSUED->CONSUMED` server redemption + fresh per-attempt idempotency keys + DB double-entry/optimistic locks. |
| Noisy anomaly auto-ban (>15% FP), deferred comms-cut, or unmonitored redundant/secret paths | 100:1 base-rate noise blinds SOC or lets spoofed traffic self-DoS victims; identical-PIN bug hidden for months by mailer secrecy. | High-signal state/canary alerts (<15% FP); comms-cut = P1; privacy-preserving fault-masking canaries; unannounced failover drills; never auto-ban on spoofable signals. |

## 6. Delivery Governance & Test-Hygiene Security

- **No test-only switches or bypass branches in production.** An environment-gated `Logger(isTest)`, `if (testing) return`, or auth/rate-limit shortcut in a production path is both a production risk (a latent backdoor reachable under a config merge error) and a test smell (code pollution). Keep test fakes in the test source set; production classes have no environment-conditioned behavior. Automate ON/OFF tests for every toggle, not just the happy path.
- **Shift-left security, not a change-advisory-board gate.** Involve infosec from design through demos; automate security tests in the pipeline; ship preapproved libraries/toolchains so teams don't hand-roll crypto/parsing. External CAB approval is a **negative/zero predictor of both tempo and stability** — replace manual approval gates with **non-author peer review + a fully automated, auditable deployment pipeline** for code, infrastructure, and database changes.
