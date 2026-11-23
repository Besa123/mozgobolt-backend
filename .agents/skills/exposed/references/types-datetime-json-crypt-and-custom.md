# Exposed 1.6.2 Types: Date/Time, JSON/JSONB, Arrays, Vectors, Transforms, Money & Crypt

## 1. Date & Time Modules (`exposed-java-time` vs `exposed-kotlin-datetime`)

| Module | Column Builder | Kotlin Type | PostgreSQL SQL Type | Production Rule |
|---|---|---|---|---|
| `exposed-java-time` | `timestampWithTimeZone(name)` | `java.time.OffsetDateTime` | `TIMESTAMPTZ` | **Use for real instants** (`created_at`, `expires_at`, telemetry timestamps). PostgreSQL normalizes to UTC and discards original offset; store IANA zone (`TEXT`, e.g. `"Europe/Budapest"`) separately if user wall-clock offset matters. |
| `exposed-java-time` | `timestamp(name)` | `java.time.Instant` | `TIMESTAMP` *(naive without TZ!)* | **TRAP on PostgreSQL:** maps to `TIMESTAMP WITHOUT TIME ZONE`! If your domain uses `java.time.Instant` with PostgreSQL `TIMESTAMPTZ`, define a clean custom `TIMESTAMPTZ` `ColumnType<Instant>` (binding `OffsetDateTime.ofInstant(it, ZoneOffset.UTC)`) or map at the repository boundary via `timestampWithTimeZone`. |
| `exposed-java-time` | `datetime(name)` | `java.time.LocalDateTime` | `TIMESTAMP` *(naive)* | Use ONLY for true wall-clock civil datetimes (e.g. "store opens at 08:00 local time"), NEVER for UTC instants. |
| `exposed-java-time` | `date(name)` / `time(name)` / `duration(name)` | `LocalDate` / `LocalTime` / `Duration` | `DATE` / `TIME` / `BIGINT` (ns) | Never use PostgreSQL `TIMETZ`. |
| `exposed-kotlin-datetime` | `timestamp(name)` | **`kotlin.time.Instant`** | `TIMESTAMP` | Uses stdlib `kotlin.time.Instant` (legacy `xTimestamp` for old `kotlinx.datetime.Instant` is `@Deprecated`). Same PostgreSQL naive-vs-`TIMESTAMPTZ` caution applies. |
| `exposed-kotlin-datetime` | `timestampWithTimeZone(name)` | `java.time.OffsetDateTime` | `TIMESTAMPTZ` | Preferred when storing instants in PostgreSQL `TIMESTAMPTZ`. |
| `exposed-jodatime` | Legacy only | Joda-Time types | Legacy | Avoid in new Kotlin/JVM services; use `exposed-java-time` or `exposed-kotlin-datetime`. |

- **Server-Side Timestamps:** Use `CurrentTimestamp` (`Function<Instant>`), `CurrentTimestampWithTimeZone` (`Function<OffsetDateTime>`), `CurrentDateTime` (`Function<LocalDateTime>`) for DB-clock defaults/expressions. Pre-Unix-epoch read bugs in `InstantColumnType` and `LocalDateTimeColumnType` are fixed in `1.6.2`.
- **Half-Open Range Queries:** Always filter timestamps on naked columns with `(Table.ts greaterEq start) and (Table.ts less end)` — never `BETWEEN` or date-truncation functions that defeat B-tree indexes.

---

## 2. JSON / JSONB (`exposed-json`), Arrays & Vectors (`exposed-core`)

### JSON & JSONB
- Prefer **`jsonb<T>(name, AppJson)`** over `json<T>` on PostgreSQL (binary decomposed storage, GIN indexing, `@>` containment, `?` key existence, zero whitespace re-parsing).
- Pass a single shared, explicitly configured `kotlinx.serialization.json.Json` instance (`ignoreUnknownKeys = true` for evolution); use `(serialize, deserialize)` overloads for non-kotlinx serializers. Beware: complex `extract<T>` may use default `Json`, not the column's custom `Json` instance — verify custom polymorphic/naming extraction in tests!
- **PostgreSQL JSONB Extraction & Path Grammar Traps (Verified 1.6.2):**
  ```kotlin
  // PostgreSQL scalar extract emits TEXT SQL — MUST castTo() for numeric/boolean comparisons!
  val maxStops = Policies.payload.extract<Int>("maxStops").castTo(IntegerColumnType())
  val large = maxStops greaterEq 12
  val hasLang = Policies.payload.exists(".language")                 // JSONPath suffix (Exposed prepends '$')
  val matches = Policies.payload.contains("""{"language":"hu"}""")   // Raw JSON text; scalar string needs "\"hu\""
  ```
  - **Different grammars on PostgreSQL:** `extract("address", "city")` takes **separate key segments** (array index `"0"`), whereas `exists(".address.city")` takes a **JSONPath suffix** (MySQL/MariaDB `exists` also takes `optional = "one"` / `"all"`). Do NOT prepend `$` manually.
  - `exists(".enabled")` checks **key presence**, NOT boolean truthiness!
- **1.5.1–1.6.2 Security & Behavior Guarantees:**
  - `extract(...)`, `exists(...)`, `contains(...)` bind string arguments as parameters (`CVE-2026-108474` fix; Oracle JSON path uses quote-escaped literal). Pass raw values — NEVER pre-escape single quotes!
  - PostgreSQL `jsonb` `extract` renders path arguments as PostgreSQL literals (`1.6.1+`), and JSONB column identity is preserved out of SELECT-list rewrites; `Clob`-returned JSON deserializes cleanly (`1.5.0+`).
  - SQLite auto-wraps `jsonb` in `JSON(...)` on `SELECT` unless `castToJsonFormat = false` (use `.castToJson()` explicitly if disabled).
- **Indexing Rule:** Do NOT add a blanket `GIN (payload)` index when only 1–2 keys are queried — prefer targeted PostgreSQL expression B-tree indexes `((payload->>'status'))` in Flyway.

### Arrays & Vectors
- **Arrays (`exposed-core`):**
  ```kotlin
  val tags = array<String>("tags", VarCharColumnType(24)).default(emptyList())
  val readings = array<Double?>("readings", DoubleColumnType())      // Explicit ColumnType required for nullable elements!
  val serviceDays = array<LocalDate>("days", JavaLocalDateColumnType()).nullable()
  // SQL array indexing is 1-based; membership via anyFrom:
  val firstTag = Routes.tags[1]
  val servesMarket = stringParam("market") eq anyFrom(Routes.tags)
  ```
  - `array<String>("tags")` infers `TEXT[]` (not bounded varchar); `maximumCardinality` is NOT enforced by PostgreSQL; date element types require explicit column types; R2DBC rejects multidimensional arrays and requires `r2dbc-postgresql >= 1.1.3.RELEASE` for nullable datetime / `LocalTime` arrays.
  - PostgreSQL arrays CANNOT declare per-element FKs — use an M:N join table for relational references.
- **Vectors (`exposed-core`, 1.3.0+):**
  - `vector("emb", dimensions = 1536)` (`FloatArray` -> `FLOAT32`), `vector<IntArray>("q", 128)` (`INT8`), `vector<FloatArray>("hi", 2049, VectorFormat.FLOAT64)`. Note: Exposed 1.6 rejects `dimensions = 1`, and `FLOAT64` does NOT widen Kotlin `FloatArray` to `DoubleArray`.
  - **Exact 1.6 Distance Functions:** `.cosineDistance(q)`, `.euclideanDistance(q)`, and **`.dotDistance(q)`** (NOT `dotProduct`! On PostgreSQL pgvector, `<#>` returns **negative** inner product — do NOT sort it as positive similarity!).
  - **PostgreSQL Prerequisite:** Flyway MUST run `CREATE EXTENSION IF NOT EXISTS vector;` before any table or query touches a `vector` column; pair with HNSW indexes (`ef_search >= LIMIT`) and pinned embedding model version.

---

## 3. Enums, Transforms (`transform` / `nullTransform` / `nonNullTransform`) & Custom `ColumnType`

### Enums
- **NEVER use `enumeration<MyEnum>(name)` (integer ordinal)** for evolving domain enums — reordering or inserting an enum entry silently corrupts every existing row!
- **Preferred:** `enumerationByName<MyEnum>("role", 32)` paired with a PostgreSQL `CHECK (role IN (...))` constraint (or a normalized lookup table if values are fluid/admin-managed).
- **PostgreSQL Native Enum (`customEnumeration` — JDBC `PGobject`):**
  ```kotlin
  val state = customEnumeration(
      name = "state",
      sql = "dispatch_state",
      fromDb = { v -> DispatchState.valueOf(if (v is PGobject) requireNotNull(v.value) else v as String) },
      toDb = { v: DispatchState -> PGobject().apply { type = "dispatch_state"; value = v.name } },
  )
  ```
  Beware: PostgreSQL `ENUM` cannot `DROP VALUE` online without table rewrite, `MigrationUtils` often flags false diffs, and R2DBC uses its PostgreSQL enum codec instead of `PGobject`.

### Column Transformations & The NULL Predicate Trap
```kotlin
@JvmInline value class DistanceKm(val value: Int)
val radius = integer("radius").default(0).transform(wrap = ::DistanceKm, unwrap = DistanceKm::value)
val legacy = text("legacy").nullTransform(wrap = { it.ifEmpty { null } }, unwrap = { it.orEmpty() }) // non-null SQL -> nullable Kotlin
val note = text("note").nullable().nonNullTransform(wrap = { it ?: "" }, unwrap = { it.ifEmpty { null } }) // 1.6.0: nullable SQL -> non-null Kotlin
```
- **NULL Predicate Trap (CRITICAL):** Do NOT assume transformed predicates rewrite `=` into `IS NULL`! `legacy eq null` becomes SQL `IS NULL` (NOT `= ''`!); `note eq ""` unwraps to `NULL` and still builds `= NULL` (always `UNKNOWN`!). Use `note.isNull()` for actual SQL `NULL` checks!
- `ColumnTransformer` runs in Kotlin on read/write, NOT in SQL operators — equality requires deterministic bijective `unwrap`, ranges require order-preserving `unwrap`, and randomized/encrypted transforms CANNOT be queried with `eq` or `like`.

### Custom `ColumnType<T>` & R2DBC `TypeMapper` Priorities
- Extend `ColumnType<T>` for PostgreSQL-native types (`TIMESTAMPTZ` for `Instant`, `INET`/`CIDR`, `CITEXT`, `TSVECTOR`, PostGIS) and bind via `PGobject` in JDBC.
- For **R2DBC**, register a `TypeMapper` in `META-INF/services/org.jetbrains.exposed.v1.r2dbc.mappers.TypeMapper`: bind at **`index - 1`**, return `true` only when handled, and set **`priority = 1.0`** (1.6 built-in descending priorities: wrapper `0.5` > primitive `0.3` > PostgreSQL-specific `0.2`, so a custom `TextColumnType` subclass MUST beat `0.5`/`0.3`!). NEVER reuse a live `Table` column's `.columnType` in `R2dbcTransaction.exec(...)` (mutates `nullable = true` in place!).

---

## 4. Money (`exposed-money`) & Cryptography / Hashing (`exposed-crypt`)

### Money (`exposed-money`)
- `compositeMoney(amountPrecision = 19, amountScale = 4, amountColumnName = "amount", currencyColumnName = "currency")` binds `DECIMAL(p, s)` + ISO-4217 currency code (`CurrencyColumnType`).
- Alternatively, model exact money directly in `exposed-core` with `decimal("amount", 19, 4)` or minor-unit `long("amount_minor")` + `varchar("currency", 3)` + `CHECK (currency ~ '^[A-Z]{3}$')`. NEVER use `float`/`double` or PostgreSQL `MONEY`.
- For `compositeMoneyNullable(...)`, add a DB `CHECK ((amount IS NULL) = (currency IS NULL))` so partial money rows (amount without currency or vice versa) are impossible.

### `exposed-crypt` Security Audit (CRITICAL)
- **Built-in Encryption Algorithms — Strict Ban List:**
  - **`Algorithms.BLOW_FISH(key)` — BANNED:** Uses provider-default ECB mode, **NO IV, NO authentication (MAC)** -> leaks identical plaintext blocks!
  - **`Algorithms.TRIPLE_DES(key)` — BANNED:** Obsolete 64-bit block cipher (Sweet32), **CBC without MAC** (malleable)!
  - **`Algorithms.AES_256_PBE_CBC(password, salt)` — BANNED:** Unauthenticated CBC (malleable / padding-oracle surface)!
  - **`Algorithms.AES_256_PBE_GCM(password, salt)`:** Only built-in AEAD option (random IV + GCM tag), **but** derives a static key from a single password+salt with NO AAD (row/column binding), NO KMS envelope encryption, and NO key-version rotation!
  - **Production Rule:** For sensitive PII/secrets at rest, prefer **app-layer KMS envelope AEAD** (`AES-256-GCM` with `key_version` + AAD binding `table:column:row_id`) stored in `bytea`/`text` over `exposed-crypt`!
- **Sizing & Binary Traps (1.6.2):**
  - `encryptedVarchar` and `encryptedBinary` both store **Base64-encoded ciphertext**; you MUST size columns with `encryptor.maxColLength(maxPlaintextBytes)` (1.6.2 fixed UTF-8 byte corruption in `encryptedBinary` and Blowfish/3DES `maxColLength` under-sizing; pre-1.6.2 columns still need manual widening).
  - Encrypted columns use random IVs and CANNOT be queried by plaintext `WHERE col = ...` (for exact lookup on encrypted identifiers, pair with a separate keyed `HMAC-SHA256` blind index column).
- **One-Way Hashing (`exposed-crypt`, 1.5.0+ `.hashed()`):**
  - `val password = text("password").hashed(Argon2Hasher(...))` changes column type to `Column<Hashed>`; compute via `Users.password.hash(plain)` and verify with `stored.matches(plain)`.
  - **Adopting Existing Hashes:** Use `Hashed(hasher, existingEncoded)` (public string accessor is `hashed.encodedValue`, NOT `.value`/`.toString()`). Calling `.hash(existingEncoded)` double-hashes!
  - Default `.hashed()` uses `BCryptHasher` (strength 10, 72-byte truncation); prefer `Argon2Hasher` (`org.bouncycastle:bcprov-jdk18on`) or app-layer `password4j` Argon2id (`>= 19 MiB`, `t >= 2`, `p = 1`).
  - **Pool Starvation Trap:** Calling `.hash(plain)` or `.matches(plain)` **inside an open DB transaction** holds a HikariCP connection for 50–300 ms of CPU work -> login bursts exhaust the pool! ALWAYS compute/verify password hashes on a bounded CPU dispatcher **outside** any DB transaction.

---

## 5. Failure Traces

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Using `exposed-java-time` `timestamp("created_at")` on PostgreSQL assuming UTC `TIMESTAMPTZ` | Creates naive `TIMESTAMP WITHOUT TIME ZONE`; server/container TZ change shifts every stored timestamp silently. | Use `timestampWithTimeZone` (`TIMESTAMPTZ`) or a custom `TIMESTAMPTZ` `ColumnType<Instant>`, with JVM pinned to UTC. |
| Using `enumeration<Status>("status")` (ordinal) and later inserting a new enum constant in the middle | Existing rows decode to the wrong enum values with zero compile or runtime error -> silent data corruption! | Use `enumerationByName<Status>("status", 32)` + SQL `CHECK` constraint. |
| Using `Algorithms.BLOW_FISH`, `TRIPLE_DES`, or `AES_256_PBE_CBC` for sensitive columns | Identical blocks leak in ECB; unauthenticated CBC permits silent bit-flip tampering; no key rotation. | Ban legacy `exposed-crypt` ciphers; use app-layer KMS envelope AEAD (`AES-256-GCM` + AAD + key version). |
| Computing `Argon2Hasher` / `BCryptHasher` inside `suspendTransaction { ... }` | Password hashing takes 50–300 ms CPU per request while holding a HikariCP JDBC slot -> 20 concurrent logins exhaust the DB pool! | Compute/verify hashes on a bounded CPU dispatcher **before** opening the DB transaction. |
| Using `compositeMoneyNullable(...)` without a paired `CHECK` constraint | Bug writes `amount = 100.00, currency = NULL` -> downstream billing crashes or charges wrong currency. | Add `CHECK ((amount IS NULL) = (currency IS NULL))` in table & Flyway migration. |
| Querying a `vector` column on PostgreSQL without `CREATE EXTENSION vector` | Runtime `PSQLException: type "vector" does not exist` or missing `<=>` operator. | Run `CREATE EXTENSION IF NOT EXISTS vector;` in an earlier Flyway migration. |
| Passing raw Kotlin `Instant` or `jsonb` through a `ColumnTransformer` and querying `WHERE encryptedCol eq plain` | Random IV / non-bijective transform never matches ciphertext in SQL -> always returns 0 rows. | Query only bijective/deterministic DB columns or a separate keyed `HMAC-SHA256` blind index. |
