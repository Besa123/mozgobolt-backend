# Authentication, Sessions, Cookies, CSRF & Token Architecture

Concrete rules for password storage, browser session cookies, CSRF protection, Bearer/DB tokens, JWT/JWE hardening, type-safe security APIs, and token revocation.

---

## 1. Password Authentication & Memory-Hard KDFs

- **Password Policy (NIST SP 800-63B-4, July 2025) & Memory-Hard KDF (RFC 9106):**
  - Require **>=8 chars with MFA** and **>=15 chars when password-only (single-factor)**; permit **>=64 chars** without silent truncation, accept spaces & Unicode (normalize via **NFKC** before hashing), and allow pasting. **SHALL NOT** enforce composition rules, periodic expiration, hints, or KBA; **SHALL** screen against breached/common/context-specific blocklists.
  - Hash with **Argon2id** (RFC 9106, 16-byte CSPRNG salt, 32-byte tag: minimum `m = 19 MiB, t = 2, p = 1` or `m = 46 MiB, t = 1, p = 1`; recommended `m = 64 MiB, t = 3, p = 1` ~100–300ms; isolate KDF dispatcher concurrency so login bursts cannot starve request/SSE event loops) or **Scrypt** (`N >= 32768, r = 8, p = 1`). Hash strictly in **application code** into a `TEXT` PHC-string column (**never** SQL-side hashing, raw `SHA-256`, or **reversible encryption**), and mint CSPRNG password-reset tokens stored as `SHA-256` hashes (never emailed temporary plaintext passwords or `MD5(ts||rand)` tokens). Always start with secure defaults and relax only if measured NFRs force a different auth mechanism.
- **Anti-enumeration, Password-Spraying & Retry-Counter Invariants:** Never short-circuit password verification when a username is absent (`if (user != null && verify(...))` leaks ~100ms timing delta distinguishing valid vs. nonexistent accounts) — perform dummy KDF work. **Decrement retry counters *before* verification** atomically (prevents abort/power-cut reset oracles). Defend against all 4 attacker tiers including **distributed password spraying** across mass accounts (global spray anomaly tracking + breached-password blocklists + adaptive friction, not bare permanent per-account lockout DoS). **Never set `autocomplete="off"`** (blocks origin-bound password managers), **never log raw unrecognized login usernames** (captures mistyped `<user-password>`s), and **never derive session tokens from password hashes** (WordPress `H(H(<pw>))` lets read-only DB leaks forge admin sessions).
- **Atomic Principal Binding, Back-End Containment & No Auth Downgrade:** Bind principal ID, credential verification, and session minting atomically in one server-side context (blocks Microsoft Passport TOCTTOU user-swap). Architect back-end containment assuming **~0.01%** of accounts are compromised at any moment (nominated payee allowlists, cooling-off delays + step-up, velocity caps, rapid freeze/recovery). Return **uniform non-informative decline/auth errors** (blocks card-testing/hot-card oracles). Authenticate negotiated auth methods inside final signed payloads (blocks EMV CVM downgrade & two-card wedge); never fall back to weaker auth under outage/DoS (20V chip-zap) without strict blast-radius caps; require a **Trusted UI (WYSIWYS dynamic linking)** before attributing high-value signature liability; treat PSTN/SMS/Caller-ID as hostile transport (SS7/IMSI-catcher/SIM-swap/call-forwarding -> use FIDO2/WebAuthn Passkeys).
- **HTTP Basic limits (RFC 7617):** Valid only over HTTPS for CLI/machine clients with high-entropy secrets. Parse with `split(":", 2)` (passwords may contain `:`). Avoid for browser/user APIs: sends password on every request, caps throughput at ~10 req/s/core under 100ms KDF, triggers uncustomizable browser auth dialogs whenever `401` sends `WWW-Authenticate: Basic`, and has no logout.
- **Ban HTTP Digest:** Relies on MD5 and incompatible server-side weak hashes; obsolete under HTTPS.
- **Identity claim binding:** Eliminate redundant `owner`/`author` fields from request DTOs and derive identity exclusively from authenticated `subject` (or assert strict equality `claimed == subject`).

---

## 2. Browser Session Cookies & Anti-CSRF

### Session Fixation & Cookie Hardening
1. **Rotate on login & privilege change:** Always inspect existing session (`request.session(false)`), call `invalidate()` if present, and **only then** mint a fresh session. Restrict container tracking strictly to cookies (`<tracking-mode>COOKIE</tracking-mode>` — never URL `;JSESSIONID=`).
2. **Mandatory auth cookie attributes:**
   - `Secure` (HTTPS only) + `HttpOnly` (hidden from `document.cookie`) + `Path=/` (note: `Path` is NOT a security boundary; bypassed via same-origin hidden `<iframe>`).
   - **Omit `Domain`** (host-only cookie; setting `Domain=example.com` exposes cookies to hijacked/dangling subdomains).
   - **Prefix with `__Host-`** (enforces `Secure`, host-only, `Path=/` in browsers, blocking subdomain cookie-tossing overwrites).
   - **Omit `Expires` and `Max-Age`** for auth session cookies (session-scoped so closing browser ends session on shared machines), AND enforce **server-side absolute expiry + idle timeout** (modern browsers restore closed tabs/session cookies on restart).
   - **`SameSite=Strict` (or `Lax`) & RFC 6265bis Guards:** Defense-in-depth ONLY. RFC 6265bis enforces **Schemeful Same-Site** (`http://` != `https://`) and `Partitioned` (CHIPS) for legitimate cross-site embeds, and rejects control chars / legacy `$Version` parsing differentials — yet a compromised sibling subdomain still defeats `SameSite` and can trigger **cookie-jar overflow eviction** (~180+ junk cookies evicting `__Host-` / CSRF cookies). Isolate untrusted subdomains onto separate eTLD+1 origins and bind CSRF cryptographically to the `HttpOnly` `__Host-` session ID.

### Cryptographically Bound CSRF Protection
- **SOP root cause:** SOP blocks *reading* cross-origin responses, NOT *sending* simple cross-origin requests (`GET`/`POST`/`HEAD`). **Invariant: `GET` must NEVER mutate state or cause side effects.**
- **Hash-based double-submit cookie (beats classic double-submit):**
  1. Compute anti-CSRF token = `Base64url(SHA-256(<httpOnly-session-id>))` (fast SHA-256 is safe because session ID has >=160 bits of entropy; preimage resistance prevents leaking the `HttpOnly` session ID).
  2. Return the hash in the login JSON response (never expose the raw session ID to JS); client sends it back in `X-CSRF-Token`.
  3. On verification, **ignore any client-readable CSRF cookie**; recompute `SHA-256(httpOnlySessionId)` server-side and compare against decoded `X-CSRF-Token` using constant-time **`MessageDigest.isEqual`**. Missing/invalid token -> treat as unauthenticated (`401`).
- **Logout discipline:** Enforce CSRF check on `DELETE /sessions`, pass tokens strictly in headers (never `DELETE /sessions/<opaque-token>` in URLs), and always invalidate server-side state (never rely solely on client cookie deletion).

---

## 3. Bearer Tokens, Web Storage & Hardened DB Token Storage

- **Token entropy & CSPRNG:** Generate >=128 bits minimum — **160 bits (20 bytes) recommended** — from OS CSPRNG (default `SecureRandom()`, Linux `getrandom(2)` / `/dev/urandom`; avoid blocking `/dev/random` and Linux JVM `SecureRandom.getInstanceStrong()` DoS; pass `-Djava.security.egd=file:/dev/urandom` where legacy JVMs block). Encode with unpadded Base64url; for custom alphabets use `SecureRandom.nextInt(bound)` or strict `<` rejection sampling (never `%` modulo bias or `<=` off-by-one). Never use DB sequences, `java.util.Random`, Mersenne Twister/`mt_rand`, timestamps, or hashes of low-entropy inputs; never rely on statistical test suites to validate a PRNG.
- **Bearer scheme (RFC 6750):** Accept `Authorization: Bearer <opaque-token>`. On expired token emit `401` with `WWW-Authenticate: Bearer error="invalid_token", error_description="Expired"`.
- **Web Storage vs. Cookies trade-off:** `localStorage`/`sessionStorage` + `Authorization: Bearer` completely eliminates CSRF (browser never auto-attaches), and is strictly origin-scoped (unless sibling subdomains both set `document.domain`), **but has no `HttpOnly` equivalent** (trivial covert XSS exfiltration via `new Image().src`). However, `HttpOnly` cookies ALSO fall to in-browser XSS request proxying (BeEF) — **preventing XSS (CSP + Trusted Types + encoding) is mandatory regardless of token storage.**
- **Three-Layer DB Token Hardening (defends against DB read, DB write, and timing oracles):**
  1. **Hash before storing:** Return raw `<opaque-token>` to client; store `Base64url(SHA-256(<opaque-token>))` in DB (blocks replay from read-only DB dump/SQLi).
  2. **API-side HMAC wrapper before DB lookup:** Compute `tag = HMAC-SHA256(<api-secret-key>, <opaque-token>)` using a 256-bit key stored **outside the DB** (external PKCS #12 keystore / KMS). Send `<opaque-token>.<hmac-tag>` to client; store only the hash in DB. Verify tag via `MessageDigest.isEqual` **before querying DB** (blocks DB-write token forgery AND non-constant-time DB index timing oracles).
  3. **Lifecycle & consistency:** Treat token rows as immutable (DB grant `SELECT, INSERT, DELETE` only; rotate token on privilege/attribute change). Use a store with **strongly consistent deletes** (revoked tokens must never resurrect after failover). Index `tokens(expiry)` and run periodic cleanup (`DELETE FROM tokens WHERE expiry < current_timestamp`) to prevent storage-exhaustion DoS.

---

## 4. Self-Contained Tokens (JWT / JWE), Type Safety & Hybrid Revocation

### JWT Verification Invariants (RFC 7515–7519)
- **Key-driven cryptographic agility:** **NEVER** trust the unauthenticated JOSE `alg` header to choose the verification algorithm (defeats `alg: "none"` and RS256→HS256 key-confusion attacks). Bind the allowed algorithm to server-side key metadata keyed solely by `kid` against a server-side keyset.
- **Reject dangerous JOSE headers:** Strictly forbid `jwk` (attacker-supplied key), `jku` (attacker key URL -> forgery + SSRF), `x5u`, and `x5c`. Reject unrecognized `crit` headers.
- **Explicit JWT `typ` Header Enforcement (RFC 8725 §3.11):** Mandate and verify exact expected JOSE `typ` (`application/at+jwt` per RFC 9068 for OAuth access tokens, `dpop+jwt` per RFC 9449, `secevent+jwt` for logout/SET tokens, distinct from OIDC ID tokens) to block cross-context JWT substitution attacks.
- **Mandatory claim validation (ONLY after signature/AEAD verification succeeds):**
  - `aud`: Must contain this API's exact identifier (prevents cross-API replay and reflection).
  - `exp`: Must be present (non-null; watch 64-bit `Long`, not 32-bit `Int` Year-2038 overflow) and in the future.
  - `iss`: Must match trusted issuer; verify `nbf` if present.
- **Never paste production JWTs or keys into `jwt.io` or external web tools.**

### Authenticated Encryption (JWE / NaCl) & Nonce Safety
- **Always use AEAD (Encrypt-then-MAC):** Ban AES-ECB, unauthenticated AES-CTR/CBC (bit-flipping tampering & padding oracles), and MAC-then-Encrypt. Always enforce full **128-bit** AEAD tags (truncating AES-GCM tags amplifies forgery to `2^m / 2^n`).
- **Single-purpose key rule:** Never reuse an HMAC signing key for encryption (distinct keys per algorithm/purpose).
- **Direct-key JWE (`alg: "dir"`) across distributed servers:** **Avoid `AES-GCM` with a single long-lived direct key** — random 96-bit nonces risk birthday collision across nodes, and a single GCM nonce reuse leaks the GHASH key allowing universal forgery. Prefer **`A128CBC-HS256`** (CBC+HMAC EtM — note: requires a **256-bit** key split into 128-bit AES + 128-bit HMAC), key-wrapping / per-message keys with GCM, or NaCl `SecretBox` (192-bit nonce).
- **Disable JWE `zip` compression:** Compressing attacker-influenced claims before encryption leaks secrets via ciphertext length (**CRIME / BREACH**).
- **Suppress decryption oracles:** Catch all parse/padding/MAC exceptions and return a uniform generic `401` / `Optional.empty()` with zero error detail to callers.

### Type-Safe Security Wiring & Hybrid Revocation
- **Compile-time enforcement over kit-of-parts decorators:** Split `TokenStore` into marker interfaces `ConfidentialTokenStore`, `AuthenticatedTokenStore`, and `SecureTokenStore : ConfidentialTokenStore, AuthenticatedTokenStore` with private constructors and overloaded factory methods (`HmacTokenStore.wrap(ConfidentialTokenStore, Key): SecureTokenStore`). Require `SecureTokenStore` in auth controllers so passing plain JSON or unencrypted signed JWTs fails at compile time.
- **Hybrid Token Revocation (best of stateless + stateful):**
  - Pure stateless JWTs cannot be revoked immediately; blocklists blow up during mass-breach revocations (e.g., 90M tokens).
  - **Pattern:** Store a minimal active `jti` row in a DB **allowlist** (`DatabaseTokenStore` with empty attributes), embed `jti` inside an authenticated/encrypted JWE. Verify/decrypt JWE **before** checking DB allowlist.
  - Supports instant single logout, instant mass-revocation, mutable server-side idle timeouts (`last_activity`), DB-compromise resistance (AEAD verified first), and tiered latency (low-risk reads may skip DB check while sensitive writes enforce allowlist). Pair with `revoke_before(user_id, timestamp)` for bulk invalidation on password change. **Fail closed** on auth/revocation lookup failures, and add **Key Revocation List (KRL) anti-self-lockout guards** (dry-run bounds + protected recovery keys) so a malformed revocation push cannot brick the entire fleet.

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack Trace | Sound Fix |
|---|---|---|
| Call `session(true)` without invalidating prior session | Attacker plants known session ID (subdomain XSS / `;JSESSIONID=`); victim logs in; server reuses ID -> account takeover. | Invalidate `session(false)` before `session(true)`; cookie-only tracking. |
| Classic double-submit CSRF (`cookie == header`) or `SameSite` alone | Compromised sibling subdomain overwrites CSRF cookie + sends same-site request with session cookie -> CSRF succeeds. | Bind `X-CSRF-Token = Base64url(SHA-256(httpOnlySessionId))`; compare via `MessageDigest.isEqual`; use `__Host-`. |
| Compare CSRF hash or HMAC tag with `String.equals` / `Arrays.equals` | Remote timing attack (~100ns measurable) leaks secret byte-by-byte in $O(64 \cdot L)$. | Always use `MessageDigest.isEqual(computed, provided)`. |
| Hash DB tokens without API-side HMAC | Attacker with DB write inserts `SHA-256(known-token)` for admin, or probes DB index timing. | Wrap with API-side `HMAC-SHA256` (key outside DB) verified in constant time before DB query. |
| Trust JWT `alg`, `jwk`, or `jku` headers | `alg: none` skips verify; RS256→HS256 forges with public key; `jku` triggers SSRF + forgery. | Key-driven algorithm pinned via server-side `kid` metadata; ban `jwk`/`jku`/`x5u`/`x5c`. |
| Enable JWE `zip` or return distinct decryption/padding errors | CRIME/BREACH length oracle or CBC padding oracle recovers plaintext claims byte-by-byte. | Disable `zip`; return uniform generic `401` on all token parse/decrypt/MAC failures. |
| Derive cookie from `H(H(<pw>))`, re-read client user ID post-check, or decrement retries *after* check | Read-only DB leak forges sessions (WordPress); TOCTTOU swaps identity after password check (MS Passport); aborting on fail resets retry counter; raw unknown-username logs leak mistyped `<pw>`. | Mint independent CSPRNG session tokens; bind auth+session atomically; decrement retry counter *before* verify; redact unrecognized usernames; enforce global spray detection & back-end containment. |
| Rely on SMS/Caller-ID, specific decline codes, or unauthenticated auth-method downgrade | SIM-swap/SS7/call-forwarding hijacks OTP; specific decline messages turn checkout into card-testing oracle; 20V chip-zap or CVM rewrite downgrades to no-auth. | Use origin-bound FIDO2/WebAuthn + WYSIWYS dynamic linking; return uniform opaque failure responses; authenticate capability negotiation and cap/ban insecure fallbacks. |
