# Security Probe & Fuzz Suites — Offensive API Verification

Anchored to Kotlin/JVM, Ktor, Exposed, PostgreSQL. How to build a *repeatable, automated* offensive security-probe suite (the repo's `com.mozgobolt.securityprobe` harness / `./gradlew runSecurityProbes`) — the "verify the security controls actually hold" half, distinct from the defensive controls in `backend-security`.

## 1. Scope, baseline, and oracles

- **Written authority first**: signed scope/authorization, owner, time window, exclusions, and current cloud rules; never test outside them. Use only owned/provider test accounts, never real user PII.
- **Baseline before anomaly**: capture status + headers + body shape + length + timing of the healthy response first; a `200` HTTP status can still carry `success:false` or an error oracle.
- **Every probe has a positive and negative oracle**: it must fail when it should (prove the check is live) and pass when the control holds. "Scanner leads are hypotheses, not findings" — confirm each by demonstrating impact.

## 2. The probe matrix (OWASP API Top 10:2023 mapped)

- **API1 BOLA (broken object-level authz):** identity matrix guest/low-priv/admin × A-B/A-B-A with two disposable accounts; predictable IDs alone ≠ BOLA — prove unauthorized *data access* (A-B-A owner re-read); never DELETE-sweep. The owner-or-public predicate must live **inside the data query**, never a post-fetch filter; cross-owner reads should be 404-shaped.
- **API2 Broken authentication:** pin JWT alg; reject `none`/key-confusion/weak-secret/empty-`access_token`; enforce `exp`/`nbf`/`aud`/`iss`; per-account lockout + per-source spray detection; capped single-use OTP; empty/null token never authenticates.
- **API3 BOPLA (mass assignment):** allowlist request + response DTO fields; reject extra privilege keys (role/price/balance/MFA), nested/array/duplicate-key IDs, negative-price/credit minting; bind only explicit request fields, project explicit response fields.
- **API5 BFLA (broken function-level authz):** the role guard is the first line after `protectedApi {}`; test role × method × path matrix exhaustively.
- **API8 injection:** parameterized SQL; reject NoSQL operator objects (typed string only); no shell (argv arrays, never string concat — `|`, `whoami`, `;%00`, `-- -` must never reach a shell); context-encode XSS; `LikePattern.ofLiteral()` for user search terms.
- **API4/rate limits:** key on canonical route template + authenticated principal (or trusted-proxy-resolved IP), never raw `X-Forwarded-*`/`Host`/`User-Agent`/path/query; all path/encoding variants share one bucket; exactly the documented quota then `429` (+ `Retry-After`); a lax-limit attack inside quota still proves weakness. Rate-limit tests stay separate from opt-in DoS/load tests.
- **API9 improper inventory:** docs are hypotheses — sweep undocumented methods/versions/`/internal/`/fields; inventory + retire old/dev versions; audit changelogs.
- **API7 SSRF / API10 unsafe consumption:** never arbitrary user-URL fetch (ImportPaste-style SSRF); decode exactly once at one boundary; reject NUL/control chars in free text.

## 3. Fuzzing, crypto vectors & adversarial verification

- **Wide-then-deep** with a capped request budget; encode/decode exactly once at one boundary; probe case-switch, single/double URL-encoding, and terminator variants.
- **Inbound AND outbound generative/fuzz testing:** fuzz both inputs entering your service (parsers, HTTP framing, DTOs, uploads) **and** responses received from upstream/third-party APIs (truncated JSON, unexpected enums, oversized headers, malformed UTF-8) to ensure client parsers fail closed.
- **Deterministic continuous fuzzing + sanitizers:** run seed-pinned, corpus-persisting fuzzers continuously in CI/nightly jobs (so crashes replay deterministically); compile native/C-interop/JNI components with **`ASan`/`TSan`/`UBSan`** under fuzzing and regression runs.
- **Standard crypto test vectors:** verify cryptographic primitives, TLS/JOSE/AEAD/HMAC/EC/HKDF implementations against **`C2SP/Wycheproof`** edge-case vectors (invalid curve points, malleable signatures, bad tags, weak keys, padding/non-canonical encodings) rather than happy-path round-trips alone.
- **Parameterized boundary/overflow/ACL matrix & mutation mindset:** run parameterized tests across integer overflow/underflow, empty/max lengths, negative values, and full ACL allow/deny matrices; apply a mutation-testing mindset (verify every security branch fails if inverted or removed — never ship green tests that survive deleting the guard).
- **Dual least-privilege & Red-Purple verification:** test both **of** least privilege (disallowed syscalls, IAM actions, DB grants, and routes fail closed) and **with** least privilege (legitimate traffic succeeds under the restricted profile). Pair offensive **Red** probes with defensive **Blue** telemetry in **Purple** verification to prove attacks are both *blocked* and *alerted*.
- **GraphQL (if present):** `200` is not success (body/length error oracle); no GraphiQL/introspection in production; authorization checked per-field. (Note: aliasing/batching DoS must be supplemented externally — the canonical text omits it.)

## 4. Evidence, regression, and repeatability

- **Ephemeral runtime credentials only**; redact `Authorization` from all evidence. Reproducible trace + redacted screenshot + impact/severity/remediation.
- **Every finding becomes a deterministic regression probe** (`ProbeOutcome`/`ProbeFinding`) mapped to OWASP API Top 10:2023 and wired into the security-probe suite so `runSecurityProbes` exits non-zero on regression.
- **Repeatable lab**: pinned images/versions, pinned payload corpus, ephemeral runtime identities, real-PostgreSQL verification, isolated targets (never home/work networks).

## 5. Kotlin/JVM anchors

- Wire probes into `src/test/kotlin/com/mozgobolt/securityprobe/` (the existing `ProbeApi`/`ProbeAccountFactory`/`SecurityProbeRunner`/`ProbeCategory` harness); run via `./gradlew runSecurityProbes`.
- Intercepting proxy (Burp/ZAP/Postman) is a lab aid; the *assertions* live in Kotlin probe tests with runtime-generated ephemeral credentials.
