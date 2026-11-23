# Validation, Parsing, Unicode, Path Safety & Injection Defense

Concrete rules for trust-boundary parsing, 5-stage validation, fixed-point canonicalization, Unicode/BiDi/path safety, checked arithmetic, XML/SQL/LDAP/OS injection, decompression/ReDoS bounds, and `CWE-502` deserialization.

---

## 1. Trust-Boundary Parsing & The 7 High-Trust API Rules

- **All input vectors are untrusted — including second-order stores & first-party clients:** JSON bodies, path params, query strings, HTTP headers, cookies, redirect `Location`, JOSE headers, first-party mobile/browser payloads, AND data read back from shared DBs/Valkey caches (second-order tampering/EoP/DoS).
- **Unified Grammar-Confusion & Server-Side Authority:** SQLi, command injection, format strings, XSS, and integer overflows share one root cause — data in grammar A executed as control in grammar B. **Never trust client-side enforcement, DRM, obfuscation, hidden fields, or JS validation** (on owner-controlled devices, debugger/extraction bypass always succeeds -> enforce authority, pricing, entitlements, and resource/anti-click-fraud accounting server-side). For vouchers, tickets, and documents, enforce **canonical single-representation signing** binding visual and machine fields together + online verification.
- **7 High-Trust API Rules Across Every Trust Boundary:**
  1. Enforce AuthN, AuthZ, and **Revocation** inside the server boundary.
  2. **Atomic copy-in / pass-by-value before validating:** Copy untrusted buffers into private immutable memory/DTOs *inside* the handler/reference monitor before inspecting (defeats multicore shared-memory page-fault TOCTOU).
  3. **Purpose-scoped validation:** Reject unqualified `"validated"` claims — use strict allowlist rejection + **Filter-then-Transform** (aligned with RFC 9413 rejection of permissive Postel parsing).
  4. Return secret-free opaque correlation-ID errors (`errorType + instanceId + logRef + real support contact`).
  5. Document **External Security Notes (ESNs)** stating performed vs. caller-required checks, and **redesign APIs callers repeatedly misuse**.
  6. Use constant-time cryptography (`MessageDigest.isEqual`).
  7. Enforce domain and rogue-insider abuse checks.

---

## 2. 5-Stage Validation, Canonicalization & Bad-Data Rules

- **Mandatory 5-Stage Validation Order (cheapest -> costliest; shields parsers & DBs from DoS/injection):**
  1. **Origin** — Legitimate sender? (IP/network allowlist defense-in-depth, signed `<access-key>` / `<opaque-token>` — validate the `<access-key>` format itself!)
  2. **Size** — Enforce BOTH at HTTP/container border (`Content-Length`/body limit) AND per-field (`inclusiveBetween`) **strictly before** any regex or parser (stops 1 GB field DoS & ReDoS).
  3. **Lexical content** — Expected chars/encoding/tokens *without* structural parsing (e.g., streaming SAX `DefaultHandler2.startEntity` rejecting `<!ENTITY` tokens and verifying required element *existence only*, never order/structure).
  4. **Syntax** — Well-formed JSON/XML, positional format, checksums (ISBN-10, Luhn).
  5. **Semantics** — Stateful/DB checks inside the domain model (resource exists, stock/balance/state valid).
- **Never Repair Bad Data Before Validation; Loop Canonicalization to Fixed Point:**
  - Stripping/mutating dirty input (e.g., removing `<` and `>`) turns crafted payloads like `%3<Cscript%3>E` into executable `%3Cscript%3E` and creates a false sense of security.
  - Allow only explicit canonicalization iterated to a **fixed point (`canonicalize(x) == x`)** (trim, single contracted decode pass, Unicode NFC) *prior* to strict allowlist validation, or return explicit suggestions for user confirmation — never strip security metacharacters or silently truncate ambiguous values.
  - For machine-to-machine batch APIs, reject the entire batch atomically on invalid records unless explicit per-item status is contracted.
- **Never Echo Input Verbatim:** Never embed raw rejected input in validation exception messages, HTTP errors, or logs — polyglot payloads execute across HTML/SQL/JS contexts and trigger Second-Order XSS in browser-based log viewers.

---

## 3. Unicode, Canonical Paths, Arithmetic, Framing & OS Boundaries

- **Unicode Security (UTR #36):**
  - Always specify an explicit locale (**`Locale.ROOT`**) — never inherit system default locale.
  - Normalize combining sequences (`Normalizer.normalize(s, Normalizer.Form.NFC)` — e.g., `Ç` U+00C7 vs. `C`+U+0327) **before** allowlist validation and comparisons.
  - Guard against **case-folding bypasses** (Turkish dotless `ı` U+0131 bypasses lowercase `<script>` checks, then uppercases to `<SCRIPT>`) and **homomorphs/confusables** (Cyrillic `Р` U+0420 vs. Latin `P`).
  - Never confuse character count / UTF-16 `.length` with UTF-8 byte length when sizing buffers or DB columns; leave explicit headroom below capacity.
- **Canonical Path Traversal, Tricky Filenames & Squatting:**
  - Prefer opaque CSPRNG IDs + DB lookup over user-supplied filenames.
  - Never guard paths with `startsWith("/")`, `startsWith("..")` (bypassed by `./../../etc/passwd`), or raw `String.startsWith` (`/app/data` matches `/app/data-secret`).
  - Resolve canonical paths (`val p = baseDir.resolve(untrusted).toRealPath()`) and assert **path-component containment** (`require(p.startsWith(baseDir.toRealPath()))`). For sensitive files, **open first then verify owner/perms on the file descriptor (`fstat`)** using `O_NOFOLLOW` and canonical full paths (never relative `exec(./file)` or `LD_LIBRARY_PATH`).
  - Reject **tricky filenames** (hidden double extensions and **BiDi LTR/RTL control chars** `U+202A`–`U+202E`, `U+2066`–`U+2069` that visually disguise executables as documents).
  - Prevent **port/socket/named-pipe/`/tmp` squatting** via persistent private `0700` dirs + strict ACLs + post-connect auth (including internal listener↔worker IPC).
- **Arithmetic, Framing & OS Atomicity (JVM `Int`/`Long`/`Double` & Netty `ByteBuf`):**
  - **Integer overflow:** Validate cross-field interactions (`qty * price`, `hours * rate`), guard **intermediate** products against silent wraparound (`Math.addExact`/`multiplyExact`, wider `Long`/`BigInteger`), and bounds-check before narrowing casts.
  - **Floating-point catastrophic cancellation:** Never use `Float`/`Double` for accounting or exact equality (`1e30 - 1e7 - 1e30 == 0` ships unpaid orders free); use `BigDecimal` or integer minor units with strict range checks.
  - **Bounds & declared-vs-actual length:** Check both lower and upper bounds (`0 <= i < N`), zero newly allocated buffers crossing trust boundaries, and **never trust attacker-declared length fields** — always verify declared length against actual received payload bytes before allocating or copying.
  - **TOCTOU & Command Injection:** Never check-then-open shared files (`mktemp` -> open); use atomic `Files.createTempFile` with owner-only `PosixFilePermissions`. Prefer direct OS/library APIs (`Files.list`) over shelling out; if spawning processes, pass explicit arg arrays (`ProcessBuilder`), never shell string interpolation.

---

## 4. SQL/LDAP/XML Injection, DoS Bounds & `CWE-502` Deserialization

- **Parameterized queries & DB Least Privilege (POLA):**
  - Use prepared statements / bound parameters (`?`) for all SQL (Exposed bound queries) and JNDI `{0}` + `Object[]` filters for LDAP. Never rely on character escaping or allowlists alone (legitimate names contain `'`).
  - The schema-creation DB user owns DDL (`DROP TABLE`). Never rely on `REVOKE`; create a zero-privilege runtime user (`CREATE USER`) and explicitly `GRANT` only minimal DML per table (omit `UPDATE` on immutable tables like tokens). Split request-path DB accounts from bulk-cleanup/migration accounts; layer PostgreSQL **Row-Level Security (RLS)** because TDE offers **zero** defense against SQLi. For PostgreSQL Extended Query, `SECURITY DEFINER`, dynamic `EXECUTE`, 3VL/collation, FTS/`xml`, `pg_hba.conf`, and PgBouncer hardening, open [database-and-sql-security.md](./database-and-sql-security.md).
- **XML Billion Laughs 3-Layer Defense:**
  1. Hardened `DocumentBuilderFactory` (`setExpandEntityReferences(false)`, `FEATURE_SECURE_PROCESSING=true`, `disallow-doctype-decl=true`, external general/parameter entities & external DTD disabled; fail-closed on `ParserConfigurationException`) + CI recursive-entity rejection test.
  2. Pre-parse streaming SAX lexical scan aborting on `startEntity`.
  3. Per-parser memory/CPU quotas inside isolated **bulkheads** if entities are legitimately permitted.
- **Memory, Decompression, ReDoS & Crash-Loop Bounds:**
  - Never allocate buffers sized from untrusted length prefixes (`new byte[untrustedLen]` enables 2 GiB heap OOM DoS in memory-safe JVM) — always assert `0 <= len <= buffer.remaining()` (plus an explicit max-message cap) in custom binary deserializers before allocating!
  - Enforce **incremental streaming decompressed-byte caps** during decompression (fail fast before buffering — `Content-Encoding`/zip bombs achieve 21,000x amplification) and cap **unauthenticated CPU amplification at <=10x** client work.
  - Eliminate catastrophic NFA regex backtracking (**ReDoS**): enforce size bounds first, ensure every repeated regex group has at most one match path per input, and verify with Tier-4 Extreme lazy payloads.
  - **Blind crash auto-restart guard:** Never configure unbounded instant process restarts on parser/worker crashes without backoff and alerting — rapid infinite restarts turn a benign DoS crash into an unlimited ASLR/randomization brute-force EoP oracle.
- **Deserialization (`CWE-502`), Client Trust, Raw HTML in JSON & Anti-Shell-Out:**
  - Ban Java `Serializable` and unrestricted polymorphic JSON deserialization (e.g., Jackson polymorphic typing) on untrusted input; strictly allowlist permitted target classes and use flat, unambiguous schemas.
  - **No Raw HTML in JSON APIs & Server-Authoritative State:** Return structured display/turn fields instead of raw HTML strings inside JSON payloads (prevents client `innerHTML` DOM XSS — and HTML-escape untrusted GeoJSON/entity properties in map popups). Never accept client-computed scores, balances, or totals (MITM proxy tampering -> compute authoritatively server-side).
  - **No Credential Shell-Out:** NEVER invoke CLI tools (`Runtime.exec("htpasswd ...")` / `gpg --passphrase`) with usernames or secrets (OS command injection + `/proc/<pid>/cmdline` credential leak) — verify credentials in-process and load secrets via KMS/Vault `ConfigProvider` + `PASSWORD`-typed configs.
  - Reject or strip `\r`/`\n`/control characters from any user input touching HTTP headers; emit structured JSON logs rather than concatenated text lines.

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack Trace | Sound Fix |
|---|---|---|
| Strip `<`/`>` before validation + echo rejected input in error/log | `%3<Cscript%3>E...` becomes `%3Cscript%3E...`, fails regex, gets echoed into logs -> Second-Order XSS in admin browser log UI. | Never repair data before validation; iterate canonicalization to fixed point; never echo raw untrusted input verbatim. |
| Default XML parser or parser-config-only DTD defense | <1 KB Billion Laughs recursive entity expands to GBs -> OOM/CPU DoS; concurrent capped parsers multiply into host collapse. | Hardened parser flags + CI Billion Laughs test + pre-parse SAX lexical `startEntity` block + bulkhead pools. |
| Unicode dotless-`ı` case-folding or naive `startsWith("..")` path guard | `<scrıpt>` skips lowercase filter then uppercases to `<SCRIPT>`; `./../../etc/passwd` escapes base dir. | Normalize Unicode (NFC) + `Locale.ROOT` before allowlist validation; resolve `toRealPath()` + verify `Path.startsWith(canonicalBaseDir)` / `fstat` FD. |
| Unchecked `Int`/`Long` intermediate product, `Double` accounting, or trusted payload length | `overage * rate * 150` wraps `uint32`; `[+1e30, -1e7, -1e30]` sums to `0` (free goods); 16B payload claiming `16000` leaks heap secrets. | Use `Math.multiplyExact`/`BigInteger`, `BigDecimal`/minor-unit `Money`, `0 <= i < N`, and validate declared length against actual received bytes. |
| Enforce rules client-side (DRM/JS), buffer compressed uploads first, or auto-restart crashes blindly | Debugger strips client check; KB zip bomb expands to GB OOM; infinite instant restarts brute-force ASLR into EoP. | Enforce authority server-side; stream-cap decompressed bytes; cap unauth CPU <=10x; enforce crash-restart backoff + alerting. |
