# MozgoBolt Backend (`mozgokofa`) — STRIDE Threat Model & Security Design Review (SDR)

**Status:** Active (Segment 3 Closeout)  
**Date:** 2026-12-17  
**Scope:** Whole-system software-centric threat model and Security Design Review for the `mozgokofa` Kotlin/Ktor/Exposed/PostgreSQL 18 backend, covering REST API, SSE live feeds, authentication/sessions, media uploads, geospatial telemetry, push/email outboxes, and operational endpoints.

---

## 1. Appraisal & Security Policy Core

**1-Sentence Appraisal:** `mozgokofa` enforces strong server-side AuthN/AuthZ, asymmetric Ed25519 JWT signing with `kid` rotation, family-revoking refresh rotation, fail-closed media scanning, and privacy-minimized push/location flows; remaining pre-production operational risks are concentrated in deployment infrastructure (TLS/DB least-privilege roles, ClamAV/Valkey availability, and Segment 4 idempotency-key scoping).

**Core Security Policy Invariants (Testable):**
1. **Complete Mediation:** Every protected route fails closed via `protectedApi { }` + structural role guard (`vendorOnly` / `buyerOnly` / `anyAuthenticatedRole`) **before** body parsing, multipart upload buffering, or SSE limiter acquisition (`ArchitectureRulesTest`, `RoleGuardTest`).
2. **Revocation Completeness:** Logout, logout-all, password reset, account deletion, and refresh-token reuse immediately invalidate the refresh family and terminate active SSE streams via `AccessTokenSessionValidator` + `runSseCollectionWithReconnectWarning` (`SseConventionsTest`).
3. **No Secret or PII Leakage:** Raw tokens/passwords are never stored in plaintext or logged; FCM `PROXIMITY_ALERT` payloads omit `savedLocationLabel`; push tokens never appear in URL paths (`POST /device-installations/unregister`, numeric `DELETE /device-installations/{id}`).
4. **Fail-Closed Production Boundaries:** `AppConfig.validateForEnvironment("production")` rejects weak/reused secrets, non-`sslmode=verify-full` DB URLs, non-`rediss://` Redis URLs, disabled ClamAV, disabled HIBP checks, missing `METRICS_AUTH_TOKEN`, or non-first-party email sender domains.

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
        P2["P2: HTTP/SSE Edge Pipeline<br/>(ForwardedHeaders, RateLimit, BodyLimit, JWT Ed25519)"]
        P3["P3: Domain Services & AuthZ<br/>(User, Company, Vehicle, Telemetry, Sync)"]
        P4["P4: Media Pipeline<br/>(0600 Temp File -> ClamAV -> 16MP Re-encode)"]
        P5["P5: Background Workers & Purgers<br/>(Email/Sync/Location Outboxes, Retention)"]
    end

    subgraph TB3["Trust Boundary 3: Private Data & Cache Tier"]
        D1[("D1: PostgreSQL 18<br/>(Authoritative State, Outboxes, Partitions)")]
        D2[("D2: Valkey / Redis<br/>(Volatile Pub/Sub Relay & Shared Rate-Limit)")]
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
    P5 -->|"F13: HTTPS First-Party Auth Links (HTML+Text)"| E4
    P5 -->|"F14: HTTPS Minimized Push Data (No Labels)"| E5
    P3 -->|"F15: Optional Opaque Sync Hint"| E7
```

**Explicit `"Sometimes"` / Fallback Branches Audited:**
- **Valkey unavailable (`F10`):** `NoOpMessageRelay` / local rate-limit fallback in single-instance dev; `/ready` reports `503 RATE_LIMIT_STORE_UNAVAILABLE` or `MESSAGE_RELAY_UNAVAILABLE` when configured Redis fails.
- **ClamAV unavailable (`F7`):** Fails closed (`503`) in production (`CLAMAV_ENABLED=true` enforced at boot); never bypasses scan to store untrusted bytes.
- **HIBP unavailable (`F11`):** Resilience4j circuit breaker / bounded timeout; failure mode documented as fail-open for availability on external k-anonymity lookup while Argon2id + password policy remain enforced.

---

## 3. STRIDE-per-Element & Interaction Analysis + OWASP API Top 10 Mapping

| ID | Element / Flow | STRIDE | OWASP API | Concrete Threat Scenario | Implemented Control & Verification | Status |
|---|---|---|---|---|---|---|
| **T1** | `P2` / `F1,F2` | **S, E** | API2:2023 | JWT algorithm confusion (`none`/`HS256` with public key) or missing `typ` header | Asymmetric Ed25519 (`EdDSA`) with strict `kid`, `typ=application/at+jwt`, `iss`, `aud`, `exp`, `nbf` (`JwtTokenManagerTest`, `SecurityHardeningRegressionTest`) | Addressed (S3.2) |
| **T2** | `P3` / `D1` | **S, T** | API2:2023 | Refresh-token replay or `<1ms` concurrent double-refresh race | Single-use hashed refresh tokens with family-wide revocation on reuse + DB uniqueness/row locks (`UserServiceRefreshTokenTest`, `UserAuthenticationConcurrencyRealDatabaseTest`) | Addressed (S3.2) |
| **T3** | `P2` / `P3` | **E** | API1, API5 | BOLA / BFLA: buyer invoking vendor routes, cross-company vehicle edits, unverified buyer reading private vehicles/pings | Structural route guards (`vendorOnly`/`buyerOnly`/`anyAuthenticatedRole`), company membership checks, `403 EMAIL_NOT_VERIFIED` for unverified buyers, `404` on non-sharing vehicles (`RoleGuardTest`, `VehicleRoutesTest`, `AuthorizationProbes`) | Addressed (S3.3, S3.4) |
| **T4** | `P2` / `F4` | **S, D** | API4:2023 | `X-Forwarded-For` IP spoofing to bypass `AUTH_LIMIT` / global rate limits | Right-to-left `TrustedProxyMatcher` CIDR verification; ignores `XFF` from untrusted peers (`ForwardedHeadersConfigTest`, `RateLimitProbes`) | Addressed |
| **T5** | `P4` / `F6,F7,F8` | **T, D, I** | API4, API8 | Decompression bomb (pixel flood), heap OOM via multipart buffering, polyglot/malware upload | `0600` temp-file streaming (`<= 5 MiB`), ClamAV `INSTREAM` fail-closed, `16 MP` pixel cap, full Java pixel re-encoding to JPEG, `Content-Disposition: attachment` (`RouteBuildersTest`, `JavaImageSanitizerTest`, `ClamAvVirusScannerTest`) | Addressed (S3.6a) |
| **T6** | `P3` / `F2` | **T, I** | API7:2023 | SSRF / internal network probing via `pictureUrl` | Strict printable US-ASCII `https://` public DNS validation (default/443 port, no userinfo/fragment/IP literals/internal suffixes, valid RFC 3492 Punycode) (`VehiclePictureUrlValidationTest`) | Addressed (S3.4) |
| **T7** | `P3` / `F14` | **I** | API3:2023 | Sensitive user PII (`savedLocationLabel` like "Home") or raw push tokens leaked to FCM / HTTP access logs | `savedLocationLabel` stripped from `PROXIMITY_ALERT` payloads; push unregistration moved to `POST /device-installations/unregister` (body) and numeric `DELETE /{id}` (`ProximityAlertServiceITest`, `DeviceInstallationRoutesTest`) | Addressed (S3.6b, S3.7) |
| **T8** | `P2` / `F3` | **I, D** | API8, API9 | Unauthenticated `/metrics` scrape leaking internal routes/pool telemetry or amplifying CPU | Mandatory distinct `METRICS_AUTH_TOKEN` in production + constant-time SHA-256 Bearer comparison + fail-closed `401` (`MetricsConfigTest`, `AppConfigValidationTest`) | Addressed (S3.8) |
| **T9** | `P2` / `P3` | **T, D** | API8:2023 | BiDi/zero-width spoofing, NUL-byte DB 500s, Turkish locale case-folding bypass, oversized email ReDoS | 5-stage size-before-regex email check + `Locale.ROOT`; `validateDisplayName` rejects `\p{Cc}` and `\p{Cf}` on raw and NFC forms (`StandardEmailValidatorTest`, `DisplayNameValidationTest`, `InputValidationProbes`) | Addressed (S3.9a, S3.9b) |
| **T10** | `P5` / `F13` | **S, I** | API2:2023 | Phishing/scamicry via opaque click links or leaked verification/reset tokens in logs/URLs | First-party `APP_BASE_URL` domain enforcement, `#token=` fragment links, visible full URLs in HTML+plain-text emails, anti-phishing wording, encrypted outbox tokens (`ResendEmailServiceTest`, `UserEmailTokenCipherTest`) | Addressed (S3.2, S3.9a) |
| **T11** | `D1 -> P5` | **T, D** | API4, API10 | **Second-Order Inbound Data Store:** Poisoned/corrupt outbox rows or missing partition crashing workers | Bounded retry + dead-letter quarantine (`failed_at`), non-dead-letter `23514` partition recovery, `7d` one-time token retention purge (`VehicleLocationHistoryOutboxWorkerTest`, `UserSecurityDataRetentionPurgerTest`) | Addressed (S1, S2, S3.7) |
| **T12** | `P3` / `D1` | **T, E** | API4, API6 | Cross-principal / cross-route `Idempotency-Key` collision (global PK on `idempotency_keys`) | **Tracked for Segment 4:** Scope `idempotency_keys` by `(principal_scope, http_method, route_template, idempotency_key)` + payload fingerprint mismatch (`422`) | **Open — Segment 4** |

---

## 4. Intersystem Seam Contracts

| Seam | Outbound Guarantee (Producer) | Inbound Requirement (Consumer) | Error / Recovery Behavior |
|---|---|---|---|
| **Proxy (`P1`) -> Ktor (`P2`)** | Terminates TLS 1.3; appends peer IP to `X-Forwarded-For`; strips client-spoofed internal headers | `TRUSTED_PROXIES` must list exact ingress CIDR(s); right-to-left extraction | Untrusted peers' `XFF` is ignored; rate limits fall back to socket peer IP |
| **Ktor (`P2/P3`) -> PostgreSQL (`D1`)** | Bound Exposed queries; `sslmode=verify-full` in prod; distinct migration vs. runtime credentials | Least-privilege runtime DB role (no DDL, minimal DML); `pg_hba.conf` `scram-sha-256` | Timeouts (`statement`/`lock`/`idle_in_transaction`/`transaction`) abort runaway queries; `/ready` returns `503` |
| **Ktor (`P4`) -> ClamAV (`P6`) & S3 (`D3`)** | Streams `<= 5 MiB` via `0600` temp file; deletes temp file in `finally` | ClamAV scans raw bytes before ImageIO decode; S3 stores only re-encoded JPEG under opaque key | ClamAV unreachable -> fail-closed `503`; invalid/oversized pixels -> `400 INVALID_IMAGE` |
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
| **HIBP k-anonymity fail-open on external outage** | Prevents third-party HIBP downtime from blocking all registrations/password resets; Argon2id + password rules still apply. | Credential-stuffing incidents occur during HIBP outages -> add local offline breach bloom filter. |
| **Global `idempotency_keys` PK (`T12`)** | Deferred to Segment 4 (dedicated API/Idempotency overhaul) while system is pre-launch. | **Hard blocker before production launch** — must close in Segment 4. |
