# MozgoBolt Backend (`mozgokofa`) — STRIDE Threat Model & Security Design Review (SDR)

**Status:** Active (Slices A1–A7 Hardening Closeout)  
**Date:** 2026-12-24  
**Scope:** Whole-system software-centric threat model and Security Design Review for the `mozgokofa` Kotlin/Ktor/Exposed/PostgreSQL 18 backend, covering REST API, SSE live feeds, authentication/sessions (native JSON + opt-in browser cookie transport), media uploads/deletion outbox, geospatial telemetry, push/email outboxes, tenant RLS, and operational endpoints.

---

## 1. Appraisal & Security Policy Core

**1-Sentence Appraisal:** `mozgokofa` enforces strong server-side AuthN/AuthZ, asymmetric Ed25519 JWT signing with `kid` rotation, family-revoking refresh rotation, opt-in hardened browser `__Host-refresh_token` cookies with fail-closed CSRF protection, PostgreSQL 18 `FORCE ROW LEVEL SECURITY`, fail-closed media scanning + deferred `media_deletion_outbox` cleanup, and privacy-minimized push/location flows; remaining pre-production operational responsibilities are documented under External Security Notes (TLS ingress, distinct DB migration/runtime roles, ClamAV/Valkey availability, and external-store erasure workflows).

**Core Security Policy Invariants (Testable):**
1. **Complete Mediation:** Every protected route fails closed via `protectedApi { }` + structural role guard (`vendorOnly` / `buyerOnly` / `anyAuthenticatedRole`) **before** body parsing, multipart upload buffering, or SSE limiter acquisition (`ArchitectureRulesTest`, `RoleGuardTest`). All operational routes additionally enforce `requireVerifiedEmail` (`403 EMAIL_NOT_VERIFIED`).
2. **Revocation Completeness:** Logout, logout-all, password reset, account deletion, and refresh-token reuse immediately invalidate the refresh family and terminate active SSE streams via `AccessTokenSessionValidator` + `runSseCollectionWithReconnectWarning` (`SseConventionsTest`). Multi-instance SSE concurrency limits are enforced cluster-wide via Valkey leases (`RedisSseConnectionLeaseStore`).
3. **Tenant Isolation & No Secret/PII Leakage:** `company_memberships` and `vehicles` enforce PostgreSQL 18 `FORCE ROW LEVEL SECURITY` (`TenantRlsContext.kt`, `TenantRlsRealDatabaseTest`). Raw tokens/passwords are never stored in plaintext or logged; FCM `PROXIMITY_ALERT` payloads omit `savedLocationLabel`; buyer live-map responses emit rotating `LiveVehicleAliasCodec` aliases and coarsened coordinates/timestamps; push tokens never appear in URL paths (`POST /device-installations/unregister`, numeric `DELETE /device-installations/{id}`).
4. **Fail-Closed Production Boundaries:** `AppEnvironment.from(...)` fails closed to `UNKNOWN` (production hardening) on missing or unrecognized environment names (`AppConfigValidationTest`). `AppConfig.validateForEnvironment("production")` rejects weak/reused secrets, `DB_MIGRATION_USER == DB_USER`, non-`sslmode=verify-full` DB URLs, non-`rediss://` Redis URLs, disabled ClamAV, disabled HIBP checks, missing `METRICS_AUTH_TOKEN`, or non-first-party email sender domains.

---

## 2. Software-Centric Data Flow Diagram (DFD) & Trust Boundaries

```mermaid
flowchart LR
    subgraph TB0["Trust Boundary 0: Untrusted Internet Clients"]
        E1["E1: Buyer Mobile/Web Client"]
        E2["E2: Vendor Mobile Client"]
        E3["E3: Prometheus Scraper / Ops"]
    end

    subgraph TB1["Trust Boundary 1: Reverse Proxy / Ingress"]
        P1["P1: TLS Terminating Proxy"]
    end

    subgraph TB2["Trust Boundary 2: Ktor Application Process (mozgokofa)"]
        P2["P2: HTTP/SSE Edge Pipeline<br/>(ForwardedHeaders, EarlyData 425, RateLimit, CORS, JWT Ed25519)"]
        P3["P3: Domain Services & AuthZ<br/>(User/Cookie Auth + CSRF, Company, Vehicle, Telemetry, Sync)"]
        P4["P4: Media Pipeline<br/>(0600 Temp File -> ClamAV -> 16MP Re-encode)"]
        P5["P5: Background Workers & Purgers<br/>(Email/Sync/Location/Media Outboxes, Retention & Audit Purgers)"]
    end

    subgraph TB3["Trust Boundary 3: Private Data & Cache Tier"]
        D1[("D1: PostgreSQL 18<br/>(Authoritative State, FORCE RLS, Outboxes, Partitions)")]
        D2[("D2: Valkey / Redis<br/>(Pub/Sub Relay, Rate-Limit, Cluster SSE Leases)")]
        D3[("D3: Object Storage S3/R2<br/>(Sanitized Vehicle Images)")]
        P6["P6: ClamAV Daemon (TCP 3310)"]
    end

    subgraph TB4["Trust Boundary 4: External Third-Party SaaS"]
        E4["E4: Resend Email API"]
        E5["E5: Firebase FCM Push"]
        E6["E6: HIBP k-Anonymity API"]
        E7["E7: PubNub (Optional Sync Hint)"]
    end

    E1 -->|"F1: HTTPS REST + SSE (Bearer Ed25519 JWT)"| P1
    E2 -->|"F2: HTTPS REST + GPS Telemetry + Multipart Upload"| P1
    E3 -->|"F3: HTTPS GET /metrics (Bearer METRICS_AUTH_TOKEN)"| P1
    P1 -->|"F4: X-Forwarded-For (Trusted CIDR only)"| P2
    P2 -->|"F5: Validated DTOs + Principal"| P3
    P2 -->|"F6: Streamed Upload (<= 5 MiB)"| P4
    P4 -->|"F7: INSTREAM Malware Scan"| P6
    P4 -->|"F8: Re-encoded JPEG Bytes"| D3
    P3 <-->|"F9: Bound SQL (sslmode=verify-full)"| D1
    P3 <-->|"F10: rediss:// Pub/Sub + RateLimit HMAC"| D2
    P3 -->|"F11: SHA-1 5-char Prefix Lookup"| E6
    P5 <-->|"F12: Claim/Purge Transactions"| D1
    P5 -->|"F12b: Deferred Orphan Delete (media_deletion_outbox)"| D3
    P5 -->|"F13: HTTPS First-Party Auth Links (HTML+Text)"| E4
    P5 -->|"F14: HTTPS Minimized Push Data (No Labels)"| E5
    P3 -->|"F15: Optional Opaque Sync Hint"| E7
```

**Explicit `"Sometimes"` / Fallback Branches Audited:**
- **Valkey unavailable (`F10`):** `NoOpMessageRelay` / local rate-limit fallback in single-instance dev; `/ready` reports `503 RATE_LIMIT_STORE_UNAVAILABLE` or `MESSAGE_RELAY_UNAVAILABLE` when configured Redis fails.
- **ClamAV unavailable (`F7`):** Fails closed (`503`) in production (`CLAMAV_ENABLED=true` enforced at boot); never bypasses scan to store untrusted bytes.
- **HIBP unavailable (`F11`):** Resilience4j circuit breaker / bounded timeout; fails closed (`503 PASSWORD_CHECK_UNAVAILABLE`) during external k-anonymity outages so potentially breached passwords are never accepted silently while allowing clean retry.

---

## 3. STRIDE-per-Element & Interaction Analysis + OWASP API Top 10 Mapping

| ID | Element / Flow | STRIDE | OWASP API | Concrete Threat Scenario | Implemented Control & Verification | Status |
|---|---|---|---|---|---|---|
| **T1** | `P2` / `F1,F2` | **S, E** | API2:2023 | JWT algorithm confusion (`none`/`HS256` with public key), missing `typ` header, or TLS 0-RTT replay | Asymmetric Ed25519 (`EdDSA`) with strict `kid`, `typ=application/at+jwt`, `iss`, `aud`, `exp`, `nbf`; unsafe `Early-Data: 1` rejected with `425 TOO_EARLY` (`JwtTokenManagerTest`, `WycheproofCryptoVectorsTest`, `EarlyDataRejectionTest`) | Addressed (A1–A7) |
| **T2** | `P3` / `D1` | **S, T** | API2:2023 | Refresh-token replay, `<1ms` concurrent double-refresh race, XSS token theft in web browsers, or cross-site cookie CSRF | Single-use hashed refresh tokens with family-wide revocation on reuse + DB uniqueness/row locks; opt-in `X-Auth-Transport: cookie` issues `__Host-refresh_token` (`HttpOnly; Secure; SameSite=Strict; Path=/`) guarded by fail-closed `Origin`/`Sec-Fetch-Site` check (`403 CSRF_REJECTED`) (`UserAuthenticationConcurrencyRealDatabaseTest`, `WebCookieAuthRoutesTest`) | Addressed (A1–A7) |
| **T3** | `P2` / `P3` | **E** | API1, API5 | BOLA / BFLA / tenant leak: buyer invoking vendor routes, cross-company vehicle edits, unverified user accessing operational APIs | Structural route guards (`vendorOnly`/`buyerOnly`/`anyAuthenticatedRole`), `requireVerifiedEmail` (`403 EMAIL_NOT_VERIFIED`), company membership checks, PostgreSQL 18 `FORCE ROW LEVEL SECURITY` (`company_memberships`, `vehicles`) with `DB_MIGRATION_USER != DB_USER`, `404` on non-sharing vehicles (`RoleGuardTest`, `TenantRlsRealDatabaseTest`, `AuthorizationProbes`) | Addressed (A1–A7) |
| **T4** | `P2` / `F4` | **S, D** | API4:2023 | `X-Forwarded-For` IP spoofing to bypass `AUTH_LIMIT` / global rate limits or SSE connection exhaust across instances | Right-to-left `TrustedProxyMatcher` CIDR verification; ignores `XFF` from untrusted peers; cluster-wide SSE limits via `RedisSseConnectionLeaseStore` (`ForwardedHeadersConfigTest`, `RateLimitProbes`) | Addressed (A1–A7) |
| **T5** | `P4` / `F6,F7,F8` | **T, D, I** | API4, API8 | Decompression bomb (pixel flood), heap OOM via multipart buffering, polyglot/malware upload, or orphaned S3 objects | `0600` temp-file streaming (`<= 5 MiB`), ClamAV `INSTREAM` fail-closed, `16 MP` pixel cap, full Java pixel re-encoding to JPEG, `Content-Disposition: attachment`, and `media_deletion_outbox` + `MediaDeletionOutboxWorker` (`RouteBuildersTest`, `JavaImageSanitizerTest`, `ClamAvVirusScannerTest`) | Addressed (A1–A7) |
| **T6** | `P3` / `F2` | **T, I** | API7:2023 | SSRF / internal network probing or third-party tracking via `pictureUrl` | `PictureUrl.parseExternal` restricts `pictureUrl` to strict printable US-ASCII `https://` URLs on the first-party host allowlist (`APP_BASE_URL` HTTPS host + `MEDIA_ALLOWED_PICTURE_HOSTS`, no IP literals/userinfo/fragment/query/non-443 ports) (`VehiclePictureUrlValidationTest`, `SsrfAndPictureUrlProbes`) | Addressed (A1–A7) |
| **T7** | `P3` / `F14` | **I** | API3:2023 | Sensitive PII (`savedLocationLabel`), raw push tokens, or long-term vehicle tracking correlation in buyer live feeds | `savedLocationLabel` stripped from `PROXIMITY_ALERT`; push unregistration via `POST /device-installations/unregister` and numeric `DELETE /{id}`; buyer live-map feeds emit rotating `LiveVehicleAliasCodec` aliases and coarsened coordinates/timestamps (`ProximityAlertServiceITest`, `VehicleLocationResponseDto`) | Addressed (A1–A7) |
| **T8** | `P2` / `F3` | **I, D** | API8, API9 | Unauthenticated `/metrics` scrape leaking internal routes/pool telemetry or amplifying CPU | Mandatory distinct `METRICS_AUTH_TOKEN` in production + constant-time SHA-256 Bearer comparison + fail-closed `401` (`MetricsConfigTest`, `AppConfigValidationTest`) | Addressed (S3.8) |
| **T9** | `P2` / `P3` | **T, D** | API8:2023 | BiDi/zero-width spoofing, NUL-byte DB 500s, Turkish locale case-folding bypass, oversized email ReDoS, parser edge cases | 5-stage size-before-regex email check + `Locale.ROOT`; `validateDisplayName` rejects `\p{Cc}` and `\p{Cf}` on raw and NFC forms; `ParserFuzzTest` + `InputValidationProbes` (`StandardEmailValidatorTest`, `DisplayNameValidationTest`) | Addressed (A1–A7) |
| **T10** | `P5` / `F13` | **S, I** | API2:2023 | Phishing/scamicry via opaque click links or leaked verification/reset tokens in logs/URLs | First-party `APP_BASE_URL` domain enforcement, `#token=` fragment links, visible full URLs in HTML+plain-text emails, anti-phishing wording, encrypted outbox tokens (`ResendEmailServiceTest`, `UserEmailTokenCipherTest`) | Addressed (S3.2, S3.9a) |
| **T11** | `D1 -> P5` | **T, D** | API4, API10 | **Second-Order Inbound Data Store:** Poisoned/corrupt outbox rows, missing partitions, or unbounded audit/sync/notification tables | Bounded retry + dead-letter quarantine (`failed_at`), non-dead-letter `23514` partition recovery, and bounded purgers for one-time tokens (`7d`), `sync_events` (`30d`), `proximity_notifications` (`30d`), `vehicle_locations` (`30d`/`35d`), and `security_audit_log` monthly partitions (`365d`) (`BotPatternProbes`) | Addressed (A1–A7) |
| **T12** | `P3` / `D1` | **T, E** | API4, API6 | Cross-principal / cross-route `Idempotency-Key` collision or post-revocation replay | Scoped PK `(principal_scope, http_method, route_template, idempotency_key)`, payload fingerprint mismatch (`422`), pre-replay admin checks on tenant routes, and principal idempotency purge on demotion/removal/company deletion | Addressed |

---

## 4. Intersystem Seam Contracts

| Seam | Outbound Guarantee (Producer) | Inbound Requirement (Consumer) | Error / Recovery Behavior |
|---|---|---|---|
| **Proxy (`P1`) -> Ktor (`P2`)** | Terminates TLS 1.3; appends peer IP to `X-Forwarded-For`; strips client-spoofed internal headers | `TRUSTED_PROXIES` must list exact ingress CIDR(s); right-to-left extraction | Untrusted peers' `XFF` is ignored; rate limits fall back to socket peer IP |
| **Ktor (`P2/P3`) -> PostgreSQL (`D1`)** | Bound Exposed queries; `sslmode=verify-full` in prod; distinct `DB_MIGRATION_USER != DB_USER`; explicit transaction-local `app.rls_scope` | Least-privilege runtime DB role (no DDL, no `BYPASSRLS`, minimal DML); `pg_hba.conf` `scram-sha-256` | Timeouts (`statement`/`lock`/`idle_in_transaction`/`transaction`) abort runaway queries; `/ready` returns `503` |
| **Ktor (`P4`) -> ClamAV (`P6`) & S3 (`D3`)** | Streams `<= 5 MiB` via `0600` temp file; deletes temp file in `finally`; enqueues superseded/archived keys in `media_deletion_outbox` | ClamAV scans raw bytes before ImageIO decode; S3 stores only re-encoded JPEG under opaque key | ClamAV unreachable -> fail-closed `503`; invalid/oversized pixels -> `400 INVALID_IMAGE`; orphan S3 deletes retried by `MediaDeletionOutboxWorker` |
| **Ktor (`P5`) -> Resend (`E4`) & FCM (`E5`)** | SHA-256 idempotency key (never raw token); zero `savedLocationLabel` in FCM | First-party verified SPF/DKIM/DMARC domain on Resend; permanent invalid FCM tokens pruned | Transient `429/5xx` retried via outbox backoff; permanent `4xx` quarantined |

---

## 5. External Security Notes (ESNs), Non-Requirements & Accepted Risks

### External Security Notes (Caller / Operator Responsibilities)
1. **TLS & Ingress (`P1`):** Operators MUST terminate TLS 1.3 at ingress, set `TRUSTED_PROXIES`, and block direct internet access to Ktor (`8080`), PostgreSQL (`5432`), Valkey (`6379`), and ClamAV (`3310`).
2. **Secrets & Key Rotation:** Operators MUST supply distinct `>= 32`-byte secrets via a secrets manager (never `.env` in VCS) and rotate `JWT_PRIVATE_KEY`/`JWT_KEY_ID` (via `JWT_VERIFICATION_PUBLIC_KEYS`) and `EMAIL_OUTBOX_KEY` (via `EMAIL_OUTBOX_PREVIOUS_KEYS`) on schedule.
3. **`security.txt` Maintenance:** Update `Contact`, `Canonical`, and annual `Expires` in `src/main/resources/well-known/security.txt` before production launch.
4. **Database Least Privilege:** Follow `docs/runbooks/postgres-ops-and-admin-checklist.md` to split `DB_MIGRATION_USER` (DDL owner) from `DB_USER` (DML-only runtime role).

### Explicit Non-Requirements
- **Client-Side DRM / Anti-Tamper:** Mobile/web clients are untrusted; all authorization, geofence evaluation, rate limiting, and anti-spoofing plausibility checks execute server-side.
- **Dual-Mode Single Account (`BUYER` + `VENDOR`):** Not yet implemented; each account has one immutable `role` enforced by `RoleGuard`.

### Accepted Risks & Invalidation Triggers
| Risk | Rationale | Invalidation Trigger (Revisit Immediately If...) |
|---|---|---|
| **Sequential 64-bit `Long` entity IDs** (Q3) | Low enumeration impact because all private endpoints enforce tenant/owner AuthZ and non-sharing vehicles return `404`. | Public unauthenticated endpoints expose sequential entity IDs or business-volume leakage becomes sensitive. |
| **Allowing email re-registration after account deletion** (Q5) | Product choice for pre-launch UX; all prior sessions, tokens, and owned data are deleted atomically. | Third-party integrations bind long-lived external identity/reputation to email addresses rather than internal user IDs. |
| **HIBP k-anonymity fail-closed on external outage** | Prevents accepting known-compromised passwords during upstream HIBP outages by returning retryable `503 PASSWORD_CHECK_UNAVAILABLE`. | Upstream HIBP outages cause unacceptable registration/reset downtime -> add local offline breach bloom filter fallback. |
