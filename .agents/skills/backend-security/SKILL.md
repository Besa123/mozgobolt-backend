---
name: backend-security
description: >-
  Design, implement, and audit backend API & DB security on Kotlin/JVM, Ktor, Exposed, PostgreSQL,
  Valkey/Redis, SSE, and containers. Use for HTTP/2 smuggling, races, cache poisoning/deception,
  SSRF/IMDSv2, 5-stage validation, SQL/PostgreSQL/FTS/XML/LDAP/Unicode/path/upload hardening,
  RLS/pg_hba/PgBouncer, Argon2id/sessions/CSRF/CORS/JWT/OAuth 2.1/OIDC/mTLS/DPoP,
  RBAC/ABAC/capabilities/macaroons, ledgers, KMS/HSM/AEAD/TLS 1.3, GPS telemetry, or secrets.
  Not for privacy (privacy-and-human-factors) or DFDs/SDR (threat-modeling-and-assurance).
---

# Backend API Security: Agent Execution Spec

Principal-level coding and audit discipline for backend APIs (Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis, SSE, Docker/K8s). Assumes hostile clients, compromised sibling subdomains, untrusted proxies/brokers, lateral movement, and flaky mobile/edge links.

## Activate When
- Touching HTTP request pipelines, CORS, headers, caching, uploads, SSRF/egress, or outbound URL fetches.
- Parsing/validating untrusted inputs, Unicode, paths, XML/LDAP/SQL, archives, regexes, or deserialization.
- Designing or auditing PostgreSQL schemas, Extended Query SQL, RLS/views, `SECURITY DEFINER`, `pg_hba.conf`, PgBouncer, or DB crypto.
- Modeling domain primitives, secrets, state machines, ledgers, idempotency, error handling, logs, alerts, or feature toggles.
- Implementing AuthN, Argon2id, cookies/CSRF, JWT/JWE, OAuth 2.1/OIDC, mTLS/DPoP, AuthZ (RBAC/ABAC/capabilities/macaroons), or GPS telemetry.
- Working with KMS/HSM/AEAD/HKDF/PQC, TLS 1.3, containers/Linux/NGINX/ingress, CI/CD supply chain, messaging, or RAG/vector ACLs.

Sibling boundaries: `privacy-and-human-factors` (PbD, de-ID, accounts, ceremonies), `threat-modeling-and-assurance` (DFDs, SDR, Bug Bars, economics, forensics), `distributed-correctness` (MVCC/clocks/fencing/outbox), `exposed` (ORM recipes).

## Tie-Breaker Order (Apply Strictly on Conflict)
1. **Structural & Fail-Closed Security > Convenience.** Reject unknown/missing auth, scopes, `cnf`, caveats, or headers by default; enforce invariants in types and storage layers.
2. **Defense-in-Depth Across Trust Boundaries > Single Perimeter.** Never rely solely on WAF, gateway, mesh, `SameSite`, `HttpOnly`, client checks, or TDE.
3. **Least Privilege & Narrow Blast Radius > Broad Authority.** Separate schema-owner vs. runtime DB roles, per-service OS UIDs, human vs. service accounts, ID vs. access tokens, and keys per purpose.
4. **Revocability & Auditability > Pure Statelessness.** Prefer hybrid/revocable tokens, dual-phase hash-chained audit logs, and delegation (`act`) over unrevocable tokens or opaque impersonation.

## Pre-Work Algorithm
### Mode A: Designing or Implementing
1. **Map trust boundaries & assets** (client→proxy, proxy→API, API→DB, API→egress, service→service, second-order DB/cache reads) and open **ONLY** matching reference(s) below.
2. **Verify canonical middleware order:** `TLS → Rate-Limit → CORS Preflight → AuthN (subject only) → Audit Start → AuthZ (401/403) → Copy-In Validation → Handler → Audit End + Terminal Security Headers (always-run)`.
3. **Enforce invariants structurally:** 5-stage validation + fixed-point canonicalization, Unicode NFC + `Locale.ROOT`, canonical `Path.toRealPath()`/FD checks, checked/exact math, immutable domain primitives & read-once secrets, `Result` ADTs, parameterized SQL, least-privilege DB roles, constant-time `MessageDigest.isEqual`, and AEAD with context AAD.
4. **Add negative & 4-tier tests:** Normal/Boundary/Invalid/Extreme domain-primitive tests, `401`/`403`/`415`, method allowlist (`TRACE` blocked), toggle ON/OFF/combinations, SSRF/redirect rejection, and header/error-leak checks.

### Mode B: Auditing or Reviewing Existing Code
1. **Trace untrusted inputs across every boundary & second-order store** (body, query, path, headers, `Host`, `Origin`, redirects, JOSE headers, proxy `ssl-client-*`/XFCC, DB/Valkey reads).
2. **Open only matching reference(s)** and report exploitable findings: `Violated Invariant`, `Exact Attack Trace`, `Structural Fix` + regression test.

## Binary Gates (Must Pass)
- [ ] **HTTP Pipeline, Cache & SSRF:** HTTP/2 end-to-end (or strict CRLF/CL/TE rejection); atomic DB/Lua writes vs. `<1ms` races; `Cache-Control: no-store, private` + stripped forwarding headers; explicit BOPLA DTOs, pagination/spend caps, sandboxed re-encoded uploads; stateless rate-limiting before auth/KDF; CORS allowlist + `Vary: Origin`; always-run security headers & opaque `4xx`/`5xx`. Egress URLs enforce `http`/`https`, `getAllByName()` blocklist (incl. `fc00::/7`, `100.64/10`), `followRedirects(false)`, socket IP pin, Egress NetworkPolicy, and IMDSv2.
- [ ] **Validation, Parsing & Injection:** Atomic copy-in; `Origin → Size → Lexical → Syntax → Semantics` + fixed-point canonicalization + Filter-then-Transform; NFC + `Locale.ROOT`; `toRealPath()`/`fstat` FD checks + BiDi filename ban; checked integer & `BigDecimal` math; parameterized SQL/LDAP, least-privilege `GRANT`s, hardened XML (Billion Laughs CI test), streaming decompression caps, ReDoS guards, no polymorphic deserialization.
- [ ] **Database & PostgreSQL:** Extended Query params (`= ANY($1::type[])`, `ESCAPE '\'`, `force_custom_plan`), static identifier/`ORDER BY` allowlists, zero `SELECT *`, 3VL-safe SQL (`NOT EXISTS`/`IS DISTINCT FROM`), `C.UTF-8` keys; `SECURITY DEFINER` (`REVOKE PUBLIC` + pinned `search_path`, `pg_temp` last), `EXECUTE ... USING`, `websearch_to_tsquery` + escaped `ts_headline`; non-superuser owner/app + `FORCE` RLS + `security_barrier`/`security_invoker`/`CASCADED` views; `hostssl` `pg_hba.conf`, `sslmode=verify-full`, PgBouncer `>=1.24.1`, app AEAD+KMS, `pgaudit`+SIEM, SELinux + TLS/mTLS `etcd`/Patroni.
- [ ] **Structural, Ledger & Failure Safety:** Immutable Domain Primitives, opaque CSPRNG IDs, `Money`, `final` Read-Once secrets (`Externalizable` throwing, masked `toString()`); no public no-arg ctors, reusable Builders, or mutable exposed elements; State Objects for `>=2`-state entities; double-entry ledgers/optimistic locks, `ISSUED→CONSUMED` redemption, fresh idempotency keys, live purge (no soft-delete flags in live tables); `Result` ADTs; physically separate TLS append-only `audit`/`behavior`/`error` streams; `<15%` FP alerts & fault-masking canaries; no test-only prod switches; shift-left CI (no external CAB gate).
- [ ] **AuthN, Sessions, OAuth 2.1 & Edge:** NIST SP 800-63B-4 + RFC 9106 Argon2id (isolated dispatcher); decrement-before-verify retries + spray detection; session rotation on login/privilege change; `__Host-` cookies (`Secure`, `HttpOnly`, `Path=/`, Schemeful `SameSite`) + `SHA-256(sessionId)` CSRF (`MessageDigest.isEqual`); `>=160b` CSPRNG DB tokens (`SHA-256` + API `HMAC-SHA256`); key-driven JWT verify (`kid`, explicit `typ`, `aud`/`iss`/`exp`/`nbf`); `A128CBC-HS256` EtM for `dir` JWE (`zip` off); hybrid revocation. RFC 9700 Auth Code + PKCE (`S256`) for ALL clients, PAR/DPoP, RFC 8705 mTLS PoP (`.toPublicJWKSet()`, fail-closed `cnf`), Phantom Token / `act`, server-corroborated GPS telemetry.
- [ ] **AuthZ & Capabilities:** Complete Mediation (3D triples) + caller-context propagation; tenant-scoped RBAC + SoD (`approver != creator`) + Auth–Environment–Intent triad; label MAC/SELinux, Chinese Wall/BMA, default-deny ABAC; monotonic delegation (`granted ⊆ caller`); subject-bound capabilities & fail-closed Macaroons.
- [ ] **Crypto, TLS 1.3, Containers & Supply Chain:** Single-purpose KMS/HSM keys + AES-KWP; OS CSPRNG + `<` rejection sampling; 128b AEAD tags + context AAD + verify-before-release; `Ed25519`/`X25519` (or RFC 6979 ECDSA / `>=2048b` RSA-OAEP/PSS) + hybrid PQC KEX; TLS 1.3 (`0-RTT` off on mutations, HTTPS ID check); HKDF diversification + Three R's; non-root read-only distroless containers, microVMs for untrusted multi-tenant code, `etcd` KMS v2, `cosign`/`in-toto`/SBOM/SLSA + digest/commit-SHA pinning, locked-down CI-only prod, and RAG vector ACLs.

## Hard NEVER Guards
- **NEVER** trust client checks, raw GPS telemetry, or shared DB/cache reads without validation; repair before validating; echo raw input verbatim; concat untrusted input into SQL/LDAP/OS/headers/logs; allow BiDi filenames; or run as DB superuser/schema-owner.
- **NEVER** use `float`/`double` for money, leave integer products unchecked, keep deleted users behind live `is_deleted` flags, expose public no-arg ctors / reusable Builders / mutable elements, log `toString()` or raw secrets, intermix `audit`/`behavior`/`error` streams, halt before audit, add FKs to `audit_log`, or skip service accounts in audit logs.
- **NEVER** mutate state on `GET`, put tokens/usernames in URLs, allow open redirects, decrement retries post-verify, compare secrets without `MessageDigest.isEqual`, use `Thread.sleep` timing defenses, combine `ACAC: true` with `*`, trust JWT `alg`/`jwk`/`jku`/`x5u`/`x5c`, enable JWE `zip`, accept ID tokens as access tokens, use Implicit/ROPC, or serve private JWKs.
- **NEVER** use non-crypto PRNGs, `/dev/random`, `<=` rejection sampling, DES/3DES/RC4/MD5/SHA-1, AES-ECB, unauthenticated CTR/CBC, MAC-then-Encrypt, `<128b` GCM tags, reused nonces, pre-verify replay updates, `N != N_last` checks, random-`k` ECDSA, textbook RSA/shared `n`, XOR key combining, cross-purpose key reuse, or signing-key escrow.
- **NEVER** trust internal network origin, share OS UIDs (`nobody`), reuse prod KMS keys in test, bake secrets into images/Git/env vars, encrypt `etcd` with `aescbc`, disable SELinux, expose plaintext `etcd`/`Patroni`, use `SELECT *`, paste proprietary SQL into public linters/LLMs, or expose raw `uuidv7()` as a secret capability.

## Routing Table (Open Only What Applies)
| Task or Security Boundary | Open Reference |
|---|---|
| Pipeline order, HTTP/2 smuggling, races, cache poisoning/deception, BOPLA, uploads, headers, CORS, SSRF/IMDSv2 | [references/http-pipeline-caching-and-ssrf.md](./references/http-pipeline-caching-and-ssrf.md) |
| 5-stage validation, canonicalization, copy-in, Unicode/BiDi, paths/FD, checked math, XML/LDAP/SQLi, decompression, ReDoS, `CWE-502` | [references/validation-parsing-and-injection.md](./references/validation-parsing-and-injection.md) |
| PostgreSQL Extended Query SQLi, `SELECT *`, 3VL, collations, `SECURITY DEFINER`, FTS/XML, RLS/views, `pg_hba`/PgBouncer, `pgaudit`, SELinux/`etcd`/Patroni | [references/database-and-sql-security.md](./references/database-and-sql-security.md) |
| Domain primitives, Read-Once secrets, state/ledger integrity, idempotency, soft-delete purge, `Result` ADTs, log separation, alerts, toggles, shift-left CI | [references/structural-design-and-failure-safety.md](./references/structural-design-and-failure-safety.md) |
| NIST SP 800-63B-4, Argon2id/Scrypt, spray/retries, `__Host-` cookies, CSRF, DB tokens (hash+HMAC), JWT/JWE, hybrid revocation | [references/auth-sessions-and-tokens.md](./references/auth-sessions-and-tokens.md) |
| OAuth 2.1/RFC 9700, PKCE/PAR/DPoP, OIDC ID-vs-Access, mTLS PoP/RFC 8705, Phantom Token, `act`, Device Grant, offline edge, GPS telemetry | [references/oauth-oidc-and-service-auth.md](./references/oauth-oidc-and-service-auth.md) |
| Complete Mediation, RBAC/SoD, Clark-Wilson, MLS/SELinux, Chinese Wall/BMA, ABAC/OPA, capabilities, HATEOAS `#`, Macaroons | [references/authorization-and-capabilities.md](./references/authorization-and-capabilities.md) |
| Crypto models, CSPRNG, KMS/HSM/PKCS#11, AES-KWP, threshold/escrow, AEAD/MRAE, RSA-OAEP/PSS, ECDH/Ed25519, hybrid PQC | [references/applied-crypto-and-hsm-apis.md](./references/applied-crypto-and-hsm-apis.md) |
| HKDF diversification, ratcheting/PCS, E2E freshness/replay/OSCORE/NTS, `ETag` `If-Match`, TLS 1.3/PKI, Three R's secrets, Admin API, audit ops | [references/tls-pki-freshness-and-ops-secrets.md](./references/tls-pki-freshness-and-ops-secrets.md) |
| PCI CDE, OCI/K8s/KMS v2/OpenBao/microVMs, Linux `mlock`/`O_CLOEXEC`/Landlock/`AF_UNIX`, NGINX/ingress/Coraza/DoQ, `cosign`/SBOM/SLSA | [references/container-linux-and-edge-proxy.md](./references/container-linux-and-edge-proxy.md) |
| Event PII scoping, channel ACLs, Claim Check, retry-queue PII, legacy `WS-Security`/`Return Address` SSRF, RFC 9457, RAG vector ACLs | [references/messaging-and-integration-security.md](./references/messaging-and-integration-security.md) |
