# MozgoBolt Backend Guide — Agent-to-Agent Engineering Manual for Frontend Codebases

> **Audience:** Coding agents designing, implementing, or maintaining a MozgoBolt frontend (Web, Android, iOS, or KMP) covering both **Regular Users (`BUYER`)** and **Vendors (`VENDOR`: `MEMBER` + `ADMIN`)**.
> **Authority:** Extracted directly from the `mozgokofa` Kotlin/Ktor backend (`src/main/kotlin/`). Treat every route, header, JSON field, omission rule, validation bound, error code, and state invariant below as strict ground truth.

---

## Part 1 — System Architecture, Role Matrix & App Boot Flow

### 1.1 Mental Model & Hard Invariants

1. **Base API Prefix:** Every feature route is mounted under `/api/v1`. Infrastructure probes (`/health`, `/startup`, `/ready`, `/.well-known/security.txt`) and dev docs (`/openapi.json`, `/swagger-ui`) live at root.
2. **OpenAPI / Swagger (Non-Prod Only):** `GET /openapi.json` and `GET /swagger-ui` are served only when `isProductionHardened == false`. In production they are disabled.
3. **Single Role per Account (No Dual-Mode / Role-Switch Endpoint):** Every `User` has exactly one immutable `role`: `"BUYER"` or `"VENDOR"`. Do **not** build a role-switcher against the current backend.
   - Registration creates **only** the user account.
   - A `VENDOR` creates a `Company` (becoming `ADMIN`) or joins one via an 8-character invite code (becoming `MEMBER`) afterward, and links/unlinks themselves to a `Vehicle` for a shift.
   - Note: `VENDOR` accounts are also permitted by `anyAuthenticatedRole` to use Saved Locations and Company Favorites, though those are primarily `BUYER` UX features.
4. **Source of Truth vs. Volatile Delivery:**
   - **PostgreSQL** is the sole source of truth for durable state.
   - **SSE (`GET .../live`), PubNub, and FCM push** are volatile delivery/wake-up hints — never durable logs.
   - Low-frequency CRUD changes sync across devices via cursor pull (`GET /api/v1/sync?since=<cursor>`).
   - High-frequency GPS telemetry is **exempt** from `/sync` and flows through the live-map hub (`GET /api/v1/vehicle-tracking/live`).
5. **Email Verification Gate:** Unverified users (`emailVerified == false`) **can log in** and call `/auth/me`, `/auth/logout`, `/auth/logout-all`, `/auth/resend-verification`, and `/auth/delete-account`. Every other authenticated route (including `PATCH /users/me/contact-info`) rejects them with `403 EMAIL_NOT_VERIFIED`.
6. **Zero-Copy Push Policy:** The backend never sends push notification `title` or `body`. Every FCM message is a data-only `Map<String, String>` keyed by `type`; the frontend owns all localized copy.

### 1.2 Role & Capability Matrix

| Capability / Endpoint Group | Unauth | Unverified (`BUYER`/`VENDOR`) | Verified `BUYER` | Verified `VENDOR` (No Company) | Verified `VENDOR` (`MEMBER`) | Verified `VENDOR` (`ADMIN`) |
| --- | :---: | :---: | :---: | :---: | :---: | :---: |
| Register / Login / Refresh / Verify Email / Password Reset | Yes | Yes | Yes | Yes | Yes | Yes |
| `GET /auth/me`, `POST /auth/logout`, `/logout-all`, `/resend-verification`, `/delete-account` | — | Yes | Yes | Yes | Yes | Yes |
| `PATCH /users/me/contact-info` | — | `403` | Yes | Yes | Yes | Yes |
| Device Installations (`/device-installations*`) | — | `403` | Yes | Yes | Yes | Yes |
| Multi-Device Sync (`/sync`, `/sync/live`, `/sync/pubnub-access`) | — | `403` | Yes | Yes | Yes | Yes |
| Saved Locations (`/saved-locations*`) & Favorites (`/favorites`, `/companies/{id}/favorite`) | — | `403` | Yes | Yes | Yes | Yes |
| View Company Vehicle (`GET /vehicles/{id}`, `GET /vehicles/{id}/picture`) | — | `403` | `404` | `404` | **Yes** (own company only; `MEMBER` hides peer contacts) | **Yes** (own company) |
| View Live Sharing Vehicle (`GET /live-vehicles/{vehicleAlias}`, `/picture`) | — | `403` | **Yes** (if sharing) | **Yes** (if sharing) | **Yes** (if sharing) | **Yes** (if sharing) |
| **Buyer Live Map** (`GET /vehicle-tracking/live`) | — | `403` | **Yes** | `403` | `403` | `403` |
| **Send Vehicle Ping** (`POST /vehicles/{id}/ping`) | — | `403` | **Yes** | `403` | `403` | `403` |
| Create / Join / List Companies (`POST /companies`, `/join`, `GET /companies`) | — | `403` | `403` | **Yes** | **Yes** | **Yes** |
| View Company, Members, Vehicles (`GET /companies/{id}*`), Leave Company (`DELETE .../members/me`) | — | `403` | `403` | `403`/`404` | **Yes** (member fields; peer drivers suppressed) | **Yes** (incl. `inviteCode` & `hasActiveShiftInCompany`) |
| Manage Company, Export (`403 NOT_COMPANY_ADMIN`), Invite Code, Members, Vehicles, Pictures, Force-End Shift | — | `403` | `403` | `403` | `403` | **Yes** |
| Shift Link / Unlink / Status (`GET /vehicles/assignments/me`, `POST /vehicles/{id}/link`, `/unlink`) | — | `403` | `403` | `404`/`409` | **Yes** | **Yes** |
| **Submit GPS Telemetry** (`POST /vehicle-tracking/telemetry`) | — | `403` | `403` | `409` | **Yes** (active shift owner) | **Yes** (active shift owner) |
| **Vendor Live Pings** (`GET /vehicle-tracking/pings/live`) | — | `403` | `403` | **Yes** | **Yes** | **Yes** |

### 1.3 App Boot & Navigation State Machine

```text
App Launch
  │
  ├─ No access/refresh token (or web cookie refresh fails 401)
  │    └─> Auth Stack (Login / Register [choose BUYER or VENDOR] / Password Reset)
  │
  └─ Has valid session -> GET /api/v1/auth/me (store ETag!)
       ├─ emailVerified == false
       │    └─> Email Verification Gate Screen
       │         - Actions allowed: Resend verification (60s cooldown), Enter/deep-link token, Logout, Delete Account
       │         - On verify success: re-fetch GET /auth/me -> proceed below
       │
       └─ emailVerified == true
            ├─ Register FCM token (POST /device-installations) if mobile
            ├─ Start Sync Engine (GET /sync?since=<cursor> + GET /sync/live)
            │
            ├─ role == "BUYER"
            │    └─> Buyer Main Shell
            │         - Tab 1: Live Map (GET /vehicle-tracking/live)
            │         - Tab 2: Saved Locations & Favorites (GET /saved-locations, GET /favorites)
            │         - Tab 3: Profile, Contact Info & Account Settings
            │
            └─ role == "VENDOR"
                 ├─ Fetch GET /companies AND GET /vehicles/assignments/me in parallel
                 ├─ companies.isEmpty()
                 │    └─> Vendor Onboarding Fork ("Create a Company" vs "Join with Invite Code")
                 └─ companies.isNotEmpty()
                      └─> Vendor Main Shell
                           - Start Vendor Ping SSE (GET /vehicle-tracking/pings/live)
                           - If activeAssignment != null && canSubmitTelemetry == true: resume GPS telemetry
                           - If activeAssignment != null && canSubmitTelemetry == false: show "Shift active on another device" banner
                           - Tabs: Active Shift & Live Pings | Fleet Vehicles | Company & Team (ADMIN controls gated by membershipRole == "ADMIN") | Profile & Contact Info
```

---

## Part 2 — Non-Negotiable Wire, Serialization & Protocol Rules

### 2.1 Strict JSON Deserialization & Default-Omission Traps

Configured in `ContentNegotiationConfig.kt` with `kotlinx.serialization.json.Json { prettyPrint = isLocalOrTest; ignoreUnknownKeys = false }`:

- **`ignoreUnknownKeys = false` (Requests):** Sending **any** unknown JSON property on **any** request body fails immediately with `400 INVALID_BODY`. Never serialize extra UI/local fields.
- **`encodeDefaults = false` (Responses — CRITICAL):** Kotlin response DTO fields with default values (`= null` or `= false`) are **OMITTED** from the JSON when equal to their default. Fields *without* defaults serialize as explicit `null`. Always default omitted fields on the client:

| Response DTO | Field(s) | Omitted When | Client Default |
| --- | --- | --- | --- |
| `PaginatedResponseDto<T>` | `nextPageToken` | `hasMore == false` | `null` |
| `CompanyResponseDto` | `inviteCode` | Caller is `MEMBER` (not `ADMIN`) | `null` |
| `CompanyResponseDto` | `legalName`, `registeredSeat`, `taxNumber`, `registrationNumber`, `commercialRegisterNumber`, `mozgoboltNoticeAttestedAt` | `null` | `null` |
| `CompanyMembershipResponseDto` | `hasActiveShiftInCompany` | Caller is `MEMBER` (not `ADMIN`) | `null` |
| `VehicleResponseDto` / `BuyerLiveVehicleResponseDto` | `currentDriverPhoneNumber`, `currentDriverWhatsAppLink`, `currentDriverViberLink`, `currentDriverMessengerLink` | No active driver, contact hidden/unset, or not authorized to view | `null` |
| `ActiveVehicleAssignmentResponseDto` | `sharesLocationWithCustomers`, `trackingPaused`, `trackingPausedAt` | `false` / `false` / `null` | `false` / `false` / `null` |
| `VehicleAssignmentResponseDto` | `sharesLocationWithCustomers`, `trackingPaused`, `trackingPausedAt`, `actorCapacity`, `driverContactSharingEnabled` | `false` / `false` / `null` / `"EMPLOYEE"` / `false` | `false` / `false` / `null` / `"EMPLOYEE"` / `false` |
| `ActiveSessionResponseDto` | `userAgentSummary` | `null` | `null` |
| `VehicleLocationBatchResponseDto` | `area` | `event: updates` (present on `event: snapshot`) | `null` |
| `VehicleLocationResponseDto` | `expiresAt` | Null (always populated on live stream) | `null` |
| `ProblemDetails` | `detail`, `instance`, `errors` | Null/blank/empty | `null` / `[]` |

> **Contrast:** In `CompanyVehicleResponseDto` (`GET /companies/{id}/vehicles`), `currentDriverName` and all `currentDriver*` fields have **no** default and serialize as explicit `null`.

- **Naming & Timestamps:** All JSON keys are `camelCase`. All timestamps (`occurredAt`, `recordedAt`, `expiresAt`, `sentAt`) are ISO-8601 UTC strings (`Instant.toString()`, e.g., `"2026-01-01T12:00:00Z"`).
- **Content Types:** Requests accept `application/json` (and `application/merge-patch+json` on `PATCH` routes; `multipart/form-data` on vehicle picture upload). Wrong media type returns `415 UNSUPPORTED_MEDIA_TYPE` with `Accept-Post` or `Accept-Patch`.

### 2.2 Standard Headers, CORS, Limits & 0-RTT Guard

- **`X-Request-ID`:** Send a canonical UUID (`^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$`) or omit it; the server always echoes `X-Request-ID` on responses.
- **`X-Device-Id`:** Optional on `GET /api/v1/sync/live` (1–300 chars, no ISO control chars; invalid -> `400 INVALID_DEVICE_ID`). Suppresses echo of this device's own sync hints unless coalesced with another device's hint.
- **`X-Auth-Transport: cookie`:** Opts browser clients into `HttpOnly` `__Host-refresh_token` cookie mode (see Section 3.1).
- **TLS 1.3 0-RTT Guard:** Non-`GET/HEAD/OPTIONS` requests with `Early-Data: 1` are rejected with `425 TOO_EARLY`. Retry normally over 1-RTT.
- **CORS:** `allowCredentials = true`, `maxAge = 3600s`. Local/test allows `localhost:3000`, `localhost:5173`, `127.0.0.1:3000`, `127.0.0.1:5173`.
  - Allowed methods: `GET`, `POST`, `PUT`, `DELETE`, `PATCH`.
  - Allowed request headers: `Authorization`, `DPoP`, `Content-Type`, `Accept`, `If-Match`, `If-None-Match`, `Idempotency-Key`, `X-Device-Id`, `X-Auth-Transport`, `X-Request-ID`, `Last-Event-ID`, `Cache-Control`.
  - Exposed response headers: `X-Request-ID`, `ETag`, `Location`, `RateLimit`, `RateLimit-Policy`, `Retry-After`, `X-Idempotency-Replayed`, `Content-Disposition`, `Allow`, `Accept-Post`, `Accept-Patch`, `WWW-Authenticate`, `Deprecation`, `Sunset`, `Link`.
- **Body Limits (`413 PAYLOAD_TOO_LARGE`):** `TINY = 1 KB`, `SMALL = 16 KB`, `MEDIUM = 256 KB` (telemetry), `LARGE = 5 MB` (picture upload), `GLOBAL = 10 MB`.
- **Request Timeouts (`504 REQUEST_TIMEOUT`):** `FAST = 10s`, `STANDARD = 30s`, `SLOW = 60s`, `UPLOAD = 120s`, global safety net `180s`. All SSE `GET .../live` routes are exempt.

### 2.3 Error Handling Contract (RFC 9457 `ProblemDetails`)

All errors return `Content-Type: application/problem+json; charset=UTF-8`:

```json
{
  "type": "urn:mozgobolt:problem:<code-lowercase-kebab>",
  "title": "Bad Request",
  "status": 400,
  "detail": "Request validation failed",
  "instance": "/api/v1/saved-locations",
  "code": "VALIDATION_FAILED",
  "errors": [
    {
      "pointer": "/radiusKm",
      "code": "OUT_OF_RANGE",
      "detail": "radiusKm must be between 0.1 and 50.0"
    }
  ]
}
```

- **Always branch on `code` (`UPPER_SNAKE_CASE`), never on `detail` or `title` prose.**
- `errors[]` appears on `VALIDATION_FAILED`, `INVALID_PAGINATION_PARAM`, `INVALID_PAGE_TOKEN`, and `EXPIRED_PAGE_TOKEN`. Each `pointer` is an RFC 6901 JSON Pointer (`/fieldName`, `/points/0/latitude`, or `""`).
- Field validation `errors[].code` values: `REQUIRED`, `INVALID_FORMAT`, `OUT_OF_RANGE`, `TOO_LONG`, `INVALID_VALUE`.

| Status | `code` | Client Action |
| --- | --- | --- |
| `400` | `VALIDATION_FAILED`, `INVALID_BODY`, `MALFORMED_REQUEST`, `INVALID_*_ID`, `INVALID_PAGINATION_PARAM`, `INVALID_PAGE_TOKEN`, `MISSING_IDEMPOTENCY_KEY`, `INVALID_IDEMPOTENCY_KEY`, `INVALID_DEVICE_ID`, `MISSING_FILE`, `MULTIPLE_FILES`, `INVALID_IF_MATCH`, `PHOTO_CONSENT_ATTESTATION_REQUIRED` | Do **not** retry. Show field errors via `errors[].pointer` or fix client request. On `EXPIRED_PAGE_TOKEN`, restart pagination from page 1. |
| `401` | `UNAUTHORIZED` | Access token missing, expired, or revoked (`WWW-Authenticate: Bearer ...`). Await single-flight refresh; if refresh fails, force logout. |
| `401` | `INVALID_CREDENTIALS`, `TOKEN_REUSE_DETECTED`, `INVALID_DPOP_PROOF`, `MFA_REQUIRED`, `INVALID_MFA_CODE` | On `/refresh` (`TOKEN_REUSE_DETECTED`), clear all tokens and force re-login. On `INVALID_DPOP_PROOF`, regenerate a fresh DPoP proof (`htm`, `htu`, `iat`, `jti`, `ath` when bound). On `MFA_REQUIRED`, prompt for a 6-digit TOTP or recovery code and re-submit `/auth/login`. Note: login & delete-account lockouts map to `401 INVALID_CREDENTIALS`. |
| `403` | `EMAIL_NOT_VERIFIED` | Route to email verification screen (do not log out). |
| `403` | `FORBIDDEN`, `NOT_A_MEMBER`, `NOT_ADMIN`, `NOT_COMPANY_ADMIN`, `CSRF_REJECTED`, `PROCESSING_RESTRICTED` | Do not retry. Refresh membership/role state or show permission/restriction error (on `PROCESSING_RESTRICTED`, stop telemetry until Art. 18 restriction is lifted). |
| `409` | `REQUEST_IN_PROGRESS` | Same `Idempotency-Key` is still executing. Wait `Retry-After` (1s) + jitter and retry with the **same** key & payload. |
| `409` | `REFRESH_ALREADY_ROTATED` | Concurrent `/auth/refresh` hit the active rotation grace window (family not revoked, `__Host-refresh_token` cookie preserved). Wait `Retry-After` (`1s`) and retry **once** (reading the replacement cookie in web cookie mode); if it fails again, force re-login. |
| `412` | `PRECONDITION_FAILED` | Stale/malformed `If-Match`. Re-fetch resource (`GET`), merge edits, retry with new `ETag`. |
| `422` | `IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD` | Client reused an `Idempotency-Key` with a different body. Mint a new key only if intentionally sending a new mutation. |
| `425` | `TOO_EARLY` | Retry over normal 1-RTT connection. |
| `428` | `PRECONDITION_REQUIRED` | Missing `If-Match`. Fetch current `ETag` first. |
| `429` | `RATE_LIMITED`, `COOLDOWN_ACTIVE`, `ACCOUNT_LOCKED` | Wait `Retry-After` seconds (default `60` if absent). `ACCOUNT_LOCKED` is returned as `429` on MFA routes and `POST /auth/password-reset/confirm` (with `Retry-After: 60`) — never `403`. |
| `429` | `TOO_MANY_SSE_CONNECTIONS` | Close redundant tabs/streams (`6`/user, `24`/IP) before reconnecting with backoff. |
| `503` | `RATE_LIMIT_STORE_UNAVAILABLE`, `SSE_LEASE_STORE_UNAVAILABLE`, `DPOP_REPLAY_STORE_UNAVAILABLE`, `PASSWORD_CHECK_UNAVAILABLE`, `VIRUS_SCANNER_UNAVAILABLE`, `MEDIA_STORAGE_UNAVAILABLE`, `SERVER_DRAINING`, `STARTING`, `NOT_READY` | Transient outage. Exponential backoff + jitter, honoring `Retry-After` (typically `5s`). |
| `504` | `REQUEST_TIMEOUT` | Safe to retry **only** for `GET`/`DELETE` or mutations sent with an `Idempotency-Key`. |

### 2.4 Rate Limiting

All tiers use a 60-second window and emit `RateLimit`, `RateLimit-Policy`, `X-RateLimit-Limit`, `X-RateLimit-Remaining`, `X-RateLimit-Reset` headers (`Retry-After` on `429`):

| Tier | Quota / 60s | Key Basis | Applies To |
| --- | --- | --- | --- |
| `global` | `150` req | Source IP | Every HTTP request |
| `auth-limit` | `5` req | Source IP | Public auth routes, `/auth/resend-verification`, `/auth/delete-account`, `POST /companies/join` |
| `api-limit` | `60` req | `user:<id>` (fallback IP) | All standard `protectedApi` routes |
| `upload-limit` | `10` req | `user:<id>` (fallback IP) | `POST /companies/{companyId}/vehicles/{id}/picture` |
| `telemetry-points-limit` | `1,200` pts | `user:<id>` (fallback IP) | `POST /vehicle-tracking/telemetry` (weighted by `points.size`) |
| `upload-bytes-limit` | `20,480` KiB | `user:<id>` (fallback IP) | `POST /companies/{companyId}/vehicles/{id}/picture` (weighted by payload KiB) |

> If Redis/Valkey is down, rate-limited endpoints fail closed with `503 RATE_LIMIT_STORE_UNAVAILABLE` + `Retry-After: 5`.

### 2.5 Idempotency (`Idempotency-Key`)

- **Format:** Single header only, `1..64` chars, regex `^[a-zA-Z0-9\-_]+$` (UUIDv4 recommended).
- **Retention:** `24 hours` for completed responses; `300s` in-flight lock. Replay includes `X-Idempotency-Replayed: true`.
- **Required (`400 MISSING_IDEMPOTENCY_KEY` if omitted):** `POST /companies`, `POST /companies/{id}/vehicles`, `POST /saved-locations`, `POST /vehicles/{id}/ping`.
- **Optional (safe retry support):** `POST /auth/register`, `POST /auth/resend-verification`, `POST /auth/password-reset/request`, `POST /auth/password-reset/confirm`, `POST /companies/join`, `POST /companies/{id}/invite-code/regenerate`, `POST /vehicle-tracking/telemetry`.
- **Errors NOT Cached (safe to retry with same key):** `503 PASSWORD_CHECK_UNAVAILABLE`, `429 COOLDOWN_ACTIVE`, `409 NOT_LINKED_TO_VEHICLE`, `409 SHIFT_OWNED_BY_ANOTHER_SESSION`.

### 2.6 Optimistic Concurrency (`ETag` / `If-Match`) & 3-State `PATCH`

- **ETag Format:** Strong quoted `"v<n>"` (`n >= 1`).
- **Conditional `GET` (`If-None-Match`):** Supported on `GET /auth/me`, `GET /companies/{id}`, `GET /vehicles/{id}/picture`, `GET /live-vehicles/{vehicleAlias}/picture` -> `304 Not Modified` with `ETag`.
- **Conditional Mutation (`If-Match`):**
  - **Required** on `PATCH /users/me/contact-info`, `PATCH /companies/{id}`, `PATCH /companies/{companyId}/vehicles/{id}` (`428` if missing, `412` if malformed/stale).
  - **Optional** on `POST /companies/{companyId}/vehicles/{id}/picture` (`400 INVALID_IF_MATCH` if malformed, `412 PRECONDITION_FAILED` if stale).
- **3-State `PATCH` (`PatchField`):** Omitted key = keep current value; explicit `null` = clear nullable field (rejected with `400 VALIDATION_FAILED` / `INVALID_VALUE` on non-nullable fields); value = update.

### 2.7 Keyset Pagination

Used by `GET /saved-locations`, `GET /companies`, `GET /companies/{id}/members`, `GET /favorites`, `GET /companies/{id}/vehicles`:
- Query params: `maxPageSize` (optional int `>= 1`, default `50`, values `> 100` **silently clamped to `100`**), `pageToken` (opaque AES-GCM cursor bound to endpoint + user + scope + sort, **60-minute TTL**).
- Response: `{ "data": [ ... ], "nextPageToken"?: "<string>" }` (`nextPageToken` omitted on last page).
- Errors: `400 INVALID_PAGINATION_PARAM`, `400 INVALID_PAGE_TOKEN`, `400 EXPIRED_PAGE_TOKEN` (restart from page 1).

### 2.8 Universal SSE Protocol (`GET .../live`)

Applies to `/sync/live`, `/vehicle-tracking/live`, and `/vehicle-tracking/pings/live`:
1. **Auth:** Requires `Authorization: Bearer <jwt>`. Do **not** use browser native `EventSource` (it cannot send `Authorization`, `X-Device-Id`, or `Last-Event-ID`). Use streaming `fetch()` (`ReadableStream` or `@microsoft/fetch-event-source`).
2. **Heartbeats:** `: heartbeat` comment every `30s`. Treat `> 50s` of total silence as a dead socket and reconnect.
3. **Initial Retry Hint:** `retry: <3000..6000>` ms (jittered).
4. **Pre-Expiry & Drain Event (`event: reconnect`):** Event name is **`reconnect`** (empty `data`), emitted `60s` minus `0..15s` jitter before JWT expiry, on server drain, or on live-map overflow. Refresh the JWT if needed and cleanly reopen the stream.
5. **Immediate Revocation:** Server rechecks session every `30s` AND subscribes to a revocation bus; logout, `logout-all`, password reset, or refresh-token reuse closes the stream immediately.
6. **Concurrency Limit:** Max **`6`** concurrent SSE streams per user (uniform across `BUYER` and `VENDOR`), `24` per IP -> `429 TOO_MANY_SSE_CONNECTIONS`. Share streams across browser tabs (e.g., `BroadcastChannel` / `SharedWorker`). If the cluster-wide SSE lease store is unavailable, connection upgrade fails closed with `503 SSE_LEASE_STORE_UNAVAILABLE` + `Retry-After: 5` (retry with exponential backoff + jitter).

---

## Part 3 — Shared Account, Auth & Device Flows (`BUYER` & `VENDOR`)

### 3.1 Dual Refresh-Token Transport, Optional DPoP Sender-Constrained Tokens (RFC 9449) & Single-Flight Mutex

- **Access Token:** Ed25519 JWT, **`15-minute`** TTL (`Authorization: Bearer <accessToken>`, or `Authorization: DPoP <accessToken>` + `DPoP: <proof-jwt>` when bound).
- **Optional DPoP (RFC 9449, Dual-Mode Rollout):**
  - Clients can generate a non-extractable `ES256` (P-256) or `EdDSA` (Ed25519) keypair (e.g., WebCrypto IndexedDB `CryptoKeyPair` or mobile Keystore/Keychain) and send a `DPoP` proof header (`typ: "dpop+jwt"`, `alg: "ES256" | "EdDSA"`, `jwk`, `jti`, `htm`, `htu`, `iat`) on `POST /api/v1/auth/login` and `POST /api/v1/auth/refresh`. `WWW-Authenticate` advertises `DPoP realm="MozgoBolt", error="invalid_dpop_proof", algs="ES256 EdDSA"`.
  - When a valid `DPoP` proof is presented at login, the returned access token contains `cnf.jkt` and the refresh-token family is bound to that JWK thumbprint. Protected API calls using a DPoP-bound token MUST use `Authorization: DPoP <accessToken>` plus a fresh per-request `DPoP` proof containing `ath` (base64url SHA-256 of the access token).
  - Unbound `Bearer` tokens continue to work while `DPOP_REQUIRED=false`. Invalid/replayed DPoP proofs return `401 INVALID_DPOP_PROOF`; Valkey replay-store outage fails closed with `503 DPOP_REPLAY_STORE_UNAVAILABLE`.
- **Active Sessions & TOTP MFA:**
  - `GET /api/v1/auth/sessions` returns `{ sessions: ActiveSessionResponse[] }` (`familyId`, `createdAt`, `lastUsedAt`, `expiresAt`, `userAgentSummary?`, `isDpopBound`, `isCurrent`), and `DELETE /api/v1/auth/sessions/{familyId}` (canonical UUID) revokes a single session family (`204`, `400 INVALID_SESSION_ID`, `404 SESSION_NOT_FOUND`; clears `__Host-refresh_token` only when revoking the current session and the cookie belongs to that family, or when no cookie is present with `X-Auth-Transport: cookie`).
  - `POST /api/v1/auth/mfa/totp/setup` (`{ currentPassword }` -> `{ secret, otpauthUri }`), `POST /api/v1/auth/mfa/totp/confirm` (`{ totpCode }` -> `{ recoveryCodes }` returned once), and `POST /api/v1/auth/mfa/totp/disable` (`{ currentPassword, totpCode? | recoveryCode? }` -> `204`) manage RFC 6238 TOTP MFA (`auth-limit`). When MFA is enabled, `POST /api/v1/auth/login` accepts optional `totpCode` or `recoveryCode` (never both; if omitted -> `401 MFA_REQUIRED`; if wrong -> `401 INVALID_MFA_CODE`; lockout -> `429 ACCOUNT_LOCKED` on MFA routes).
- **Deprecation & Sunset Headers (RFC 9745 / 8594 / 8288):** Deprecated endpoints emit `Deprecation: @<epoch>`, optional `Sunset: <IMF-fixdate GMT>`, and optional `Link: <url>; rel="sunset"|"deprecation"`.
- **Refresh Token:** Single-use rotating token, **`7-day`** absolute session ceiling (`familyExpiresAt` — sliding rotation never extends past 7 days).
- **Mobile / Native Body Mode (default):** Omit `X-Auth-Transport`. `/auth/login` and `/auth/refresh` return `{ accessToken, refreshToken }`. Send `{ refreshToken }` on `/auth/refresh`.
- **Web Cookie Mode (`X-Auth-Transport: cookie`):**
  - Send `X-Auth-Transport: cookie` + `credentials: "include"` on `/auth/login`, `/auth/refresh`, `/auth/logout`, `/auth/logout-all`, and `/auth/delete-account`.
  - Server sets `Set-Cookie: __Host-refresh_token=<token>; Max-Age=604800; Path=/; Secure; HttpOnly; SameSite=Strict` and returns `"refreshToken": null`.
  - Send an **empty body** on cookie `/auth/refresh`. On `/auth/logout`, `204` clears `__Host-refresh_token` (`Max-Age=0`) **only** when the cookie's token belongs to the revoked session's `familyId` (or when no cookie is present and `X-Auth-Transport: cookie` is sent), so delayed stale-session background revocations cannot wipe a newer session's cookie. On `/auth/logout-all` and `/auth/delete-account`, `204` clears `__Host-refresh_token` only when the cookie belongs to the caller's user (or when no cookie is present with `X-Auth-Transport: cookie`).
  - **CSRF Check:** Cookie `/auth/refresh` validates `Sec-Fetch-Site: same-origin` (if present) and `Origin` against `app.cors.allowedHosts` -> `403 CSRF_REJECTED` on failure (cookie not cleared). `409 REFRESH_ALREADY_ROTATED` also preserves the cookie; any `401` on cookie `/auth/refresh` clears the cookie (`Max-Age=0`).
- **Mandatory Single-Flight Refresh Mutex:** Every refresh token is **single-use**. A concurrent duplicate `/auth/refresh` within the active rotation grace window returns `409 REFRESH_ALREADY_ROTATED` with `Retry-After: 1` (without revoking the family or clearing the cookie): clients should wait `Retry-After` (`1s`) and retry **once** (reading the updated `__Host-refresh_token` cookie in cookie mode; native clients should rely on a single-flight mutex so only the winning caller receives the replacement token). Two `/auth/refresh` calls outside the grace window trigger **token reuse detection** — revoking the entire session family, ending any active vendor shift, killing all SSE streams, and returning `401 TOKEN_REUSE_DETECTED`. Share one in-flight refresh promise across all HTTP interceptors and SSE reconnectors.

### 3.2 Registration, Login, Verification & Password Reset

1. **Register (`POST /api/v1/auth/register`):**
   - Pass `role: "BUYER"` or `"VENDOR"` and **`isAtLeast16: true`** (required; omitting or passing `false` fails with `400 VALIDATION_FAILED`, pointer `/isAtLeast16`, code `REQUIRED`). Contact fields (`phoneNumber`, `whatsappNumber`, `viberNumber`, `messengerUsername`) are optional; all visibility flags start `false`.
   - Always returns `202 Accepted` (empty body) even if email already exists (non-enumeration). Show "Check your email to verify your account" UI.
   - `503 PASSWORD_CHECK_UNAVAILABLE` (HIBP unreachable) is not cached in idempotency — retryable with same `Idempotency-Key`.
2. **Login (`POST /api/v1/auth/login`):**
   - Wrong password AND progressive lockout (5 fails -> 1m, 6 -> 2m, 7 -> 4m, 8 -> 8m, 9 -> 16m, 10+ -> 30m cap) both return `401 INVALID_CREDENTIALS`.
   - Unverified users receive valid JWTs; immediately call `GET /api/v1/auth/me` and check `emailVerified`.
3. **Email Verification (`POST /api/v1/auth/verify-email` & `POST /api/v1/auth/resend-verification`):**
   - Verification token TTL: `24 hours`. Deep-link token -> `POST /auth/verify-email` -> `204 No Content` (`409 ALREADY_VERIFIED`, `410 EXPIRED_TOKEN`).
   - Resend requires JWT (unverified OK), `auth-limit` (5/60s/IP), and enforces a `60s` cooldown (`429 COOLDOWN_ACTIVE`, `Retry-After: 60`).
4. **3-Step Password Reset:**
   - Step 1: `POST /auth/password-reset/request` `{ email }` -> always `200 { message }` (non-enumeration; `15-minute` token TTL, `60s` cooldown).
   - Step 2 (optional pre-check on reset screen): `POST /auth/password-reset/validate` `{ token }` -> `200 { valid: true }` (`400 INVALID_TOKEN`, `410 EXPIRED_TOKEN`).
   - Step 3: `POST /auth/password-reset/confirm` `{ token, newPassword }` -> `200 { message }` (`400 WEAK_PASSWORD`, `SAME_AS_OLD`, `410 EXPIRED_TOKEN`, `429 ACCOUNT_LOCKED` with `Retry-After: 60`). **Side effects:** auto-verifies email if unverified, revokes **all** sessions, **deletes all device installations**, ends active vendor shift, kills SSE.

### 3.3 Profile & Contact Info (`GET /auth/me` & `PATCH /users/me/contact-info`)

> **Path Gotcha:** Contact info update is `PATCH /api/v1/users/me/contact-info`, **not** `/api/v1/auth/...`.

- `GET /api/v1/auth/me` returns `CurrentUserResponseDto` + `ETag: "v<n>"` (supports `If-None-Match` -> `304`).
- `PATCH /api/v1/users/me/contact-info` requires verified email + **`If-Match: "v<n>"`** and uses 3-state `PatchField`:
  - Send **only** changed fields.
  - Send `null` to clear `phoneNumber`, `whatsappNumber`, `viberNumber`, or `messengerUsername`.
  - **Never** send `null` for `*Visible` booleans (`400 VALIDATION_FAILED` / `INVALID_VALUE`).
  - **Why this matters for Vendors:** When a vendor is on an active shift, their `phoneNumber`, `whatsappNumber`, `viberNumber`, and `messengerUsername` are exposed to buyers (on `GET /live-vehicles/{vehicleAlias}`, when `sharesLocationWithCustomers && !trackingPaused && driverContactSharingEnabled`) and company `ADMIN`s / self (on `GET /companies/{id}/vehicles` & `GET /vehicles/{id}`; suppressed to `null` for peer `MEMBER`s) **only when the corresponding `*Visible` flag is `true`**. The backend formats them into ready-to-open deep links (`https://wa.me/<digits>`, `viber://chat?number=<digits>`, `https://m.me/<username>`).

### 3.4 Device Installations, Logout & Account Deletion

- **Push Registration (`POST /api/v1/device-installations`):** Call after login (once `emailVerified == true`) and on FCM token refresh. Upserts idempotently for the same user; cap is **`10`** installations/user (11th evicts oldest FIFO).
- **Shared-Device Account Switch:** Before logging out / switching accounts on a mobile device, call `POST /api/v1/device-installations/unregister` `{ installationId }`, otherwise the next user on that device gets `409 INSTALLATION_OWNED_BY_ANOTHER_USER`.
- **`POST /auth/logout` vs `POST /auth/logout-all`:**
  - `/logout` revokes only the current session family (and ends an active vendor shift owned by that session).
  - `/logout-all` revokes **all** sessions, **deletes all device installations**, and ends any active vendor shift. Always re-register push token after logging back in.
- **`POST /auth/delete-account`:** Requires `{ currentPassword }` (`auth-limit` 5/60s/IP). Clears `__Host-refresh_token` (`Max-Age=0`) on `204` when `X-Auth-Transport: cookie` or the cookie is used. Fails with **`409 LAST_COMPANY_ADMIN`** if the user is the sole `ADMIN` of any company (must promote another member or delete the company first) or **`409 LEGAL_HOLD_ACTIVE`** if a statutory legal hold blocks deletion.

### 3.5 Legal Documents, GDPR Consents, Privacy Rights & Content Moderation

- **Public Legal Docs (No Auth Required, `api-limit`):**
  - `GET /api/v1/legal/impresszum`: Operator/impresszum metadata (Ekertv. § 4).
  - `GET /api/v1/legal/terms?language=hu|en`: Machine-readable terms + active document versions + moderation/complaint SLAs.
  - `GET /api/v1/legal/documents/current?language=hu|en`: Current effective legal document versions (`id` used for consent & tracking-notice records).
- **GDPR Consents (JWT, Unverified OK):**
  - `GET /api/v1/consents`: Lists current consent state per `ConsentPurpose` (`PROXIMITY_ALERTS`, `OPTIONAL_ANALYTICS`, `DRIVER_PUBLIC_CONTACT`, `LIVE_MAP_SHARING`).
  - `POST /api/v1/consents` (Opt `Idempotency-Key`, `201`): Records granted consent `{ purpose, legalDocumentVersionId, uiSurface, method, expiresAt? }`.
  - `DELETE /api/v1/consents/{purposeCode}` (`200`, optional `X-Ui-Surface` header): Withdraws consent for that purpose.
- **GDPR Processing Restriction (Art. 18 — JWT, Unverified OK):**
  - `CurrentUserResponse.processingRestrictionState` is always serialized (`"NONE"`, `"RESTRICTED_ACCURACY"`, `"RESTRICTED_UNLAWFUL_ALT"`, `"RESTRICTED_LEGAL_CLAIM"`, `"RESTRICTED_OBJECTION_PENDING"`).
  - `POST /api/v1/privacy/restriction` (Opt `Idempotency-Key`, `200`): `{ state, reason? }` restricts processing (blocks proximity alerts & rejects telemetry with `403 PROCESSING_RESTRICTED` while keeping privacy export & auth accessible).
  - `DELETE /api/v1/privacy/restriction` (`200`): Lifts restriction back to `NONE`.
- **GDPR Privacy Export (`GET /api/v1/privacy/export?scope=access|portability`):** Accessible to any authenticated user (including unverified or restricted accounts). `scope=access` (default) includes `deviceInstallations` (omitting `installationIdHash`) and `vehiclePings`, alongside profile, memberships, saved locations, favorites, assignments, consents, policy acknowledgements, and `metadata`. `scope=portability` returns `null` (omitted in JSON) for `deviceInstallations`, `vehiclePings`, `companyMemberships`, `policyAcknowledgements`, and `metadata`.
- **Content Moderation Intake (`POST /api/v1/moderation/reports`):** Rate-limited at `auth-limit` (`5`/min/IP); supports optional `Idempotency-Key`. Accepts **optional** `Authorization: Bearer <jwt>`: when a valid token is sent, `submittedByUserId` is attributed (unless `isCsamReport == true`, which strips reporter PII and `submittedByUserId`); anonymous calls or invalid/expired/revoked Bearer tokens degrade to anonymous submission rather than returning `401`.

---

## Part 4 — Regular User (`BUYER`) End-to-End Frontend Blueprint

### 4.1 Live Map Discovery (`GET /api/v1/vehicle-tracking/live`)

- **Auth:** `BUYER` + verified email + SSE limit (`6`/user). (`VENDOR` receives `403 FORBIDDEN`.)
- **Query Params (no duplicates; invalid -> `400 INVALID_REQUEST`):**
  - `scope`: optional, default `"nearby"` (must be `"nearby"`).
  - `lat`: required `Double` in `[-90.0, 90.0]`.
  - `lon`: required `Double` in `[-180.0, 180.0]`.
  - `radiusKm`: optional `Double` in `(0.0, 15.0]`, default `5.0`, **quantized upward** to `5.0`, `10.0`, or `15.0`.
- **Viewport Management:**
  - Debounce map pan/zoom (`500–1000ms`). Only close and reopen the SSE stream when the user's search center moves materially (e.g., `> 1 km` or outside current search area) or crosses a radius tier (`5` / `10` / `15 km`).
  - Use `snapshot.area` (`{ latitude, longitude, radiusKm }`) to render the authoritative search circle: `latitude` and `longitude` are snapped server-side to the **H3 resolution-7 cell center** containing the requested coordinates, and `radiusKm` is quantized upward to `5`, `10`, or `15`.
- **SSE Frame Handling:**
  1. **`event: snapshot`** (first frame): **Replace** the entire local marker dictionary (`Map<string, VehiclePin>`) with `positions` keyed by `vehicleAlias`.
  2. **`event: updates`** (incremental):
     - First delete every alias in `offlineVehicleAliases`.
     - Then upsert every item in `positions` by `vehicleAlias`.
  3. **`event: reconnect`**: Triggered by JWT expiry warning, server drain, or `> 512` pending conflated vehicles. Refresh JWT if needed and reopen the stream to get a fresh `snapshot`.
- **Critical Buyer Map Invariants:**
  - **Privacy Quantization:** Coordinates are rounded to `0.001°` (~111m at equator); `recordedAt` and `expiresAt` are floored to `30s` buckets. Do not expect sub-100m street-lane precision on the public map.
  - **Rotating Ephemeral `vehicleAlias`:** 16-hex-char HMAC rotating every **`15 minutes`** or on new shift. Real `vehicleId` is **never** sent on `/vehicle-tracking/live`. When an alias rotates mid-stream, `updates` contains the old alias in `offlineVehicleAliases` and the new alias in `positions`. Key markers strictly by `vehicleAlias`.
  - **5-Minute Freshness Sweep:** Positions expire at `expiresAt` (`min(recordedAt, receivedAt) + 5m`). Run a local timer every `15–30s` to evict any pin where `Date.now() > Date.parse(pin.expiresAt)`.
  - **Exact Radius:** Server uses H3 res-7 candidate buckets followed by exact spherical distance `<= quantizedRadiusKm`, so pins outside `area.radiusKm` are already excluded.

### 4.2 Saved Locations (`GET` / `POST` / `DELETE /api/v1/saved-locations`)

- **Purpose:** Areas a buyer watches (e.g., "Home", "Work") to receive `PROXIMITY_ALERT` pushes when a favorited company's vehicle enters the circle.
- **Constraints:** Max **`20`** saved locations/user (`409 LIMIT_REACHED`); `label` `1..100` chars (trimmed, no `<>"'&;` or control chars); `latitude` `-90..90`; `longitude` `-180..180`; `radiusKm` `0.1..50.0` (stored as `DECIMAL(5, 2)`).
- **Idempotency:** `POST /saved-locations` **requires** `Idempotency-Key` (`201 Created` + `Location` header).
- **Pagination:** `GET /saved-locations?maxPageSize=50&pageToken=...` (sorted `id:asc`).

### 4.3 Company Favorites (`GET /favorites`, `POST`/`DELETE /companies/{id}/favorite`)

- **Purpose:** Company-level favorites (no vehicle-level favorites). **Both** a Company Favorite **and** at least one Saved Location are required for `PROXIMITY_ALERT` push notifications to fire.
- **Constraints:** Max **`100`** favorites/user (`409 LIMIT_REACHED`). Both `POST` and `DELETE` are idempotent (`204 No Content`); re-favoriting an already-favorited company succeeds even at the 100-item cap.
- **Unfavorite Side Effect:** `DELETE /companies/{id}/favorite` immediately clears server-side proximity notification state for `(userId, companyId)`.

### 4.4 Viewing a Live Vehicle, Loading Pictures & Contacting the Driver

- **Fetch Live Vehicle (`GET /api/v1/live-vehicles/{vehicleAlias}`):**
  - Numeric `GET /api/v1/vehicles/{id}` and `GET /api/v1/vehicles/{id}/picture` are restricted to **same-company members** (`404 VEHICLE_NOT_FOUND` for buyers/non-members). Buyers always use the rotating 16-hex-char `{vehicleAlias}` from `/vehicle-tracking/live`.
  - Available **only while** the vehicle has an active shift with `sharesLocationWithCustomers == true` (otherwise returns `404 VEHICLE_NOT_FOUND`).
  - Returns `BuyerLiveVehicleResponseDto` (`vehicleAlias`, `companyId`, `companyName`, `label`, `hasPicture`, `pictureUrl`, optional `currentDriver*`). Intentionally **omits** `licensePlate`, `availability`, and `currentDriverName`.
  - Contact fields (`currentDriverPhoneNumber`, `currentDriverWhatsAppLink`, `currentDriverViberLink`, `currentDriverMessengerLink`) are **omitted** from JSON when hidden/unset or when `trackingPaused == true` or `driverContactSharingEnabled == false`. Render contact action buttons only for present fields (`tel:<phoneNumber>`, or open the pre-built `https://wa.me/...`, `viber://chat?...`, `https://m.me/...` URLs directly).
- **Load Live Vehicle Picture (`GET /api/v1/live-vehicles/{vehicleAlias}/picture`):**
  - If `vehicle.pictureUrl` is `"/api/v1/live-vehicles/{vehicleAlias}/picture"`, **never** put it in `<img src>` directly — it requires `Authorization: Bearer <jwt>` and returns `401` without it.
  - Fetch with `Authorization: Bearer <jwt>` (and cached `If-None-Match` -> `304`), read the `image/jpeg` blob, bind via `URL.createObjectURL(blob)`, and revoke the Object URL on component unmount.

### 4.5 Pinging a Vehicle (`POST /api/v1/vehicles/{id}/ping`)

- **Auth:** `BUYER` + verified email. (`VENDOR` gets `403 FORBIDDEN`.)
- **Headers:** **`Idempotency-Key` REQUIRED** (`400 MISSING_IDEMPOTENCY_KEY` if omitted).
- **Body:** `{ "latitude": Double, "longitude": Double }`.
- **Privacy:** Backend immediately snaps buyer coordinates to the center of their H3 resolution `9` cell (~200m edge) before range-checking and dispatching to the vendor; coordinates are never stored and `buyerUserId` is never revealed.
- **Responses & UX Mapping:**
  - `202 Accepted` (empty body): Show "Ping sent!" confirmation and start a local 5-minute cooldown indicator for this vehicle.
  - `404 VEHICLE_NOT_FOUND`: Returned when the vehicle is missing/archived, not actively sharing, has no fresh (<5m) live location, OR buyer is `> 15.0 km` away. Show: *"This vehicle is no longer nearby or available to ping."*
  - `429 COOLDOWN_ACTIVE`: Buyer already pinged this vehicle within **`5 minutes`**, OR the vehicle received `>= 10` pings from all buyers in the last `5 minutes`. (Not cached in idempotency store.) Show: *"Please wait a few minutes before pinging this vehicle again."*

> **Important Buyer Flow Note (`vehicleAlias` vs `vehicleId`):** Because `GET /vehicle-tracking/live` exposes only rotating `vehicleAlias` (not `vehicleId`), buyers use `GET /live-vehicles/{vehicleAlias}` (and `/picture`) from the live map, and obtain a numeric `vehicleId` for `POST /vehicles/{id}/ping` from `PROXIMITY_ALERT` push payloads (`vehicleId`, `companyId`, `savedLocationId`) or any vehicle-discovery surface that carries `vehicleId`. Do not pass `vehicleAlias` as `{id}` — `{id}` must be a positive decimal `Long` (`400 INVALID_VEHICLE_ID`).

### 4.6 Buyer Push Notifications & Multi-Device Sync

- **FCM Data Payloads (Client Owns Copy):**
  - `PROXIMITY_ALERT`: `{ "type": "PROXIMITY_ALERT", "companyId": "<Long>", "vehicleId": "<Long>", "savedLocationId": "<Long>" }`. Server enforces a **30-minute cooldown** and requires the vehicle to exit and re-enter the saved-location circle. Tapping the notification can center the live map near the saved location and offer a Ping button (`POST /vehicles/{vehicleId}/ping`).
  - `SYNC_CHANGED`: `{ "type": "SYNC_CHANGED", "eventId": "<Long>" }`. If `Long(eventId) > lastSyncCursor`, pull `GET /api/v1/sync?since=<lastSyncCursor>`.
- **Buyer Sync Entities:** `USER_PROFILE` (re-fetch `GET /auth/me`), `USER_SAVED_LOCATION` (re-fetch `GET /saved-locations`), `COMPANY_FAVORITE` (re-fetch `GET /favorites`).

---

## Part 5 — Vendor (`VENDOR`: `MEMBER` & `ADMIN`) End-to-End Frontend Blueprint

### 5.1 Vendor Onboarding Fork (No Company Yet)

After registration (`role: "VENDOR"`) and email verification, `GET /api/v1/companies` returns `{ "data": [] }`. Present a two-option onboarding screen:
1. **Create a Company (`POST /api/v1/companies`):**
   - **Requires `Idempotency-Key`**. Body: `{ "name": "<1..100 chars>" }`.
   - Returns `201 Created` + `ETag: "v1"` + `Location` + `{ id, name, inviteCode }`. Caller is automatically `ADMIN`.
   - Cap: `20` companies per user (`409 COMPANY_LIMIT_REACHED`).
2. **Join an Existing Company (`POST /api/v1/companies/join`):**
   - **Rate-limited at `auth-limit` (`5` req / `60s` per IP)** — debounce submit and disable double-clicks!
   - Optional `Idempotency-Key`. Body: `{ "inviteCode": "<1..8 chars [A-Za-z0-9_-]>" }`.
   - Returns `200 OK` `{ id, name }` (`inviteCode` omitted; caller joins as `MEMBER`).
   - Errors: `400 INVALID_INVITE_CODE`, `409 ALREADY_MEMBER`, `409 COMPANY_LIMIT_REACHED`, `429 RATE_LIMITED`.
   - **`409 ALREADY_MEMBER` Contract Note:** Returns standard `ProblemDetails` (`{ code: "ALREADY_MEMBER", ... }`) with **no** `companyId` field. Refresh `GET /companies` quietly and route to the Company list/switcher without guessing a company by name.

### 5.2 Company & Team Management (`ADMIN` vs `MEMBER` UI Gating)

- **Active Company Switcher:** `GET /api/v1/companies` returns `{ id, name, membershipRole: "ADMIN" | "MEMBER" }`. Use `membershipRole` to show/hide admin-only UI controls.
- **Company Details (`GET /api/v1/companies/{id}`):**
  - Store `ETag: "v<n>"` for updates.
  - `inviteCode` is returned **only** for `ADMIN` callers (omitted for `MEMBER`). Optional legal/regulatory metadata fields (`legalName`, `registeredSeat`, `taxNumber`, `registrationNumber`, `commercialRegisterNumber`, `mozgoboltNoticeAttestedAt`) are omitted when `null`. Admins can also fetch `GET /companies/{id}/invite-code` or rotate it via `POST /companies/{id}/invite-code/regenerate` (immediately invalidates old code, bumps `ETag`).
- **Update Company (`PATCH /api/v1/companies/{id}` — `ADMIN` only):**
  - **Requires `If-Match: "v<n>"`**. Uses 3-state `PatchField`: `name` (non-null), `legalName` (`<= 200`), `registeredSeat` (`<= 300`), `taxNumber` (`<= 32`), `registrationNumber` (`<= 64`), `commercialRegisterNumber` (`<= 64`, nullable to clear), and `isMozgoboltNoticeAttested` (non-null boolean; `true` stamps `mozgoboltNoticeAttestedAt`, `false` clears it). Handle `412 PRECONDITION_FAILED` by re-fetching `GET /companies/{id}`.
- **Company Data Export (`GET /api/v1/companies/{id}/export` — `ADMIN` only):** Returns a JSON export of company data (including legal metadata, members, vehicles, assignments) for EU Data Act / admin portability; non-admin callers receive **`403 NOT_COMPANY_ADMIN`**.
- **Delete Company (`DELETE /api/v1/companies/{id}` — `ADMIN` only):**
  - Show a high-friction confirmation dialog: deleting a company **atomically cascades** all memberships, vehicles, active shifts (removing them from live maps), favorites, pings, locations, and enqueues vehicle pictures for deletion. Fails with **`409 LEGAL_HOLD_ACTIVE`** if a statutory legal hold blocks deletion.
- **Team Members (`GET /api/v1/companies/{id}/members`):**
  - Returns `{ userId, name, role: "ADMIN" | "MEMBER", hasActiveShiftInCompany?: Boolean }`.
  - **`hasActiveShiftInCompany` is present ONLY for `ADMIN` callers** (omitted for `MEMBER`).
  - Admin actions:
    - Promote: `POST /companies/{id}/members/{userId}/promote` -> `204` (idempotent).
    - Demote: `POST /companies/{id}/members/{userId}/demote` -> `204` (`409 LAST_ADMIN` if target is the sole admin).
    - Remove: `DELETE /companies/{id}/members/{userId}` -> `204` (`409 LAST_ADMIN`; ends target's active shift in this company).
  - Self leave: `DELETE /companies/{id}/members/me` -> `204` (`409 LAST_ADMIN` if sole admin; `404 TARGET_NOT_A_MEMBER` if not a member; ends caller's active shift in this company).
- **Vendor Account Deletion (`POST /auth/delete-account`):**
  - If backend returns `409 LAST_COMPANY_ADMIN`, inspect the user's companies (`membershipRole == "ADMIN"`) and guide them to promote another member or delete the company before retrying.

### 5.3 Fleet & Vehicle Management

- **List Company Vehicles (`GET /api/v1/companies/{id}/vehicles` — any `MEMBER` or `ADMIN`):**
  - Returns paginated non-archived vehicles (`CompanyVehicleResponseDto`):
    - `availability`: `"AVAILABLE"` or `"IN_USE"`.
    - `currentDriverName` and `currentDriverPhoneNumber` / `*Link` (explicit `null` when `AVAILABLE` or contact hidden). **Member privacy rule:** when the caller is `MEMBER` (not `ADMIN`), `currentDriverName` and all `currentDriver*` contact fields are suppressed to `null` for peer-driven `IN_USE` vehicles (a `MEMBER` sees driver details only for their own active shift; `ADMIN` sees all drivers).
- **Create Vehicle (`POST /api/v1/companies/{id}/vehicles` — `ADMIN` only):**
  - **Requires `Idempotency-Key`**. Body: `{ label, licensePlate, pictureUrl? }`.
  - **External `pictureUrl` Trap:** `ALLOWED_PICTURE_HOSTS` defaults to empty, so external HTTPS URLs are rejected unless configured. Standard workflow: create vehicle with `pictureUrl: null` (or omitted), then upload the image via `POST /companies/{companyId}/vehicles/{id}/picture`.
  - **`409 LICENSE_PLATE_TAKEN` Trap:** `(company_id, license_plate)` uniqueness includes **archived** vehicles! Tell the admin if a plate was previously used by an archived vehicle.
- **Update Vehicle (`PATCH /api/v1/companies/{companyId}/vehicles/{id}` — `ADMIN` only):**
  - **Requires `If-Match: "v<n>"`** (fetch via `GET /vehicles/{id}` if you only listed via `GET /companies/{id}/vehicles`).
  - 3-state `PatchField`: only `licensePlate` (non-null string) and `pictureUrl` (string or `null` to clear) are patchable. **`label` is NOT patchable.**
  - To clear an uploaded picture, send `{ "pictureUrl": null }`.
- **Upload / Replace Picture (`POST /api/v1/companies/{companyId}/vehicles/{id}/picture` — `ADMIN` only):**
  - **Required Header:** `X-Photo-Consent-Attested: true` (under Ptk. § 2:48; omitting or sending any other value fails with `400 PHOTO_CONSENT_ATTESTATION_REQUIRED`).
  - Rate limits: `10` req/60s AND `20,480` KiB/60s per user. Max multipart size: **`5 MB`**. Timeout: `120s`.
  - Content-Type: `multipart/form-data` with **exactly 1 file part** (any field name; 0 -> `400 MISSING_FILE`, >1 -> `400 MULTIPLE_FILES`).
  - Allowed input: **JPEG or PNG only** (convert WebP/HEIC client-side to JPEG/PNG before upload!), max edge `16,384 px`, max `16,000,000` pixels. Server virus-scans, resizes to max edge `2048 px`, flattens alpha to white RGB, re-encodes as JPEG (0.85), and returns `VehicleResponseDto` with `pictureUrl: "/api/v1/vehicles/{id}/picture"` + new `ETag`.
  - Optional `If-Match: "v<n>"` header (**Gotcha:** malformed `If-Match` returns `400 INVALID_IF_MATCH`, stale returns `412 PRECONDITION_FAILED`).
  - Transient errors: `503 VIRUS_SCANNER_UNAVAILABLE` / `503 MEDIA_STORAGE_UNAVAILABLE` (`Retry-After: 5`).
- **Archive Vehicle (`POST /api/v1/companies/{companyId}/vehicles/{id}/archive` — `ADMIN` only):**
  - Idempotent soft-delete (`204`). Force-ends any active shift on that vehicle and removes it from buyer live maps. License plate remains reserved in DB.

### 5.4 Shift Lifecycle & Multi-Session Ownership

- **Global Uniqueness:** A vendor can have at most **1** active shift across all companies; a vehicle can have at most **1** active driver.
- **Boot / Resume Check (`GET /api/v1/vehicles/assignments/me`):**
  - Returns `{ "activeAssignment": ActiveVehicleAssignmentResponseDto | null }`.
  - Remember: `sharesLocationWithCustomers` is **omitted** when `false` (`encodeDefaults = false`). Default to `false`!
  - Check `canSubmitTelemetry`:
    - `true` -> this login session owns the shift; start/resume GPS telemetry.
    - `false` -> another login session (e.g., another phone) owns the shift. Display *"Shift active on another device"* with an **"End Shift"** button (`POST /vehicles/{id}/unlink`, which works from any session of the vendor).
- **Workplace GPS Notice (Mt. § 11/A — Required Before Shift Link for Employees):**
  - `GET /api/v1/companies/{companyId}/tracking-notice?language=hu|en` returns `{ companyId, documentVersion, acknowledged, acknowledgedAt }`.
  - `POST /api/v1/companies/{companyId}/tracking-notice/acknowledge` (Opt `Idempotency-Key`, `200`) accepts `{ legalDocumentVersionId, actorCapacity }` (`"EMPLOYEE"` | `"CONTRACTOR_SOLE_PROPRIETOR"`).
  - If `POST /vehicles/{id}/link` returns **`428 TRACKING_NOTICE_REQUIRED`**, fetch the tracking notice, show it to the vendor for acknowledgement, then retry `/link`.
- **Start Shift (`POST /api/v1/vehicles/{id}/link`):**
  - Body: `{ "shareLocationWithCustomers": true|false, "expectedCurrentAssignmentId": null, "driverContactSharingEnabled": false, "actorCapacity": "EMPLOYEE" | "CONTRACTOR_SOLE_PROPRIETOR" }` (last two optional with defaults shown).
  - Returns `200 OK` `{ id, vehicleId, vendorUserId, sharesLocationWithCustomers?, trackingPaused?, trackingPausedAt?, actorCapacity?, driverContactSharingEnabled? }`.
- **Pause / Resume Shift Tracking & Delete Shift History:**
  - `POST /api/v1/vehicles/assignments/me/pause` (`200`, `409 ALREADY_PAUSED` / `NO_ACTIVE_ASSIGNMENT`): Pauses GPS tracking without ending the shift (removes live pin and drops telemetry recorded during pause intervals).
  - `POST /api/v1/vehicles/assignments/me/resume` (`200`, `409 NOT_PAUSED` / `NO_ACTIVE_ASSIGNMENT`): Resumes GPS tracking.
  - `DELETE /api/v1/vehicles/assignments/{id}/location-history` (`204`, `404 ASSIGNMENT_NOT_FOUND`, `409 LEGAL_HOLD_ACTIVE`): Deletes stored GPS history for the vendor's own assignment.
- **Switch Vehicle Atomically (`POST /api/v1/vehicles/{newVehicleId}/link`):**
  - Pass `expectedCurrentAssignmentId: currentAssignment.id`. Backend atomically ends the old shift (marking old vehicle offline) and starts the new one.
  - On `409 STALE_ASSIGNMENT`: re-fetch `GET /vehicles/assignments/me` and update UI.
  - On `409 VEHICLE_ALREADY_ASSIGNED`: another driver has that vehicle (an `ADMIN` can force-end it via `POST /vehicles/{id}/assignments/end-active`).
  - On `409 SHIFT_OWNED_BY_ANOTHER_SESSION`: another session of this vendor owns their current shift.
- **Toggling `shareLocationWithCustomers` (CRITICAL GOTCHA):**
  - Calling `POST /vehicles/{id}/link` when already linked to `{id}` in the same session is an idempotent no-op that returns `200` **without changing `sharesLocationWithCustomers`**.
  - To toggle public location sharing on/off, call `POST /vehicles/{id}/unlink` followed by `POST /vehicles/{id}/link` with the new boolean.
- **End Shift (`POST /api/v1/vehicles/{id}/unlink`):**
  - Returns `204` (`409 NOT_LINKED` if not linked to `{id}`). Immediately stops live visibility and clears live map pin.
- **Admin Force-End (`POST /api/v1/vehicles/{id}/assignments/end-active` — `ADMIN` only):**
  - Returns `204` (`409 NO_ACTIVE_ASSIGNMENT`, `403 NOT_ADMIN`, `404 VEHICLE_NOT_FOUND`).
- **Auto-Reap & Auth Termination:** Shifts with no telemetry for **12 hours** are reaped automatically. `POST /auth/logout`, `/logout-all`, password reset, or refresh-token reuse also end the shift.

### 5.5 Live GPS Telemetry Pipeline (`POST /api/v1/vehicle-tracking/telemetry`)

- **Precondition:** Only run when `activeAssignment != null && activeAssignment.canSubmitTelemetry == true`.
- **Limits:** `api-limit` (`60` req/60s) + weighted `telemetry-points-limit` (`1,200` points/60s), `256 KB` body, `30s` timeout. Optional `Idempotency-Key` (recommended for retry safety).
- **Batching Strategy:**
  - Collect GPS fixes locally; tag each point with a persistent UUID `clientEventId` and a shift-scoped strictly increasing `sequence` (`Long >= 0`).
  - Flush batches of `1..100` points (e.g., every `5–10s` while moving, or immediately on shift start).
  - Never send `vehicleId` or `assignmentId` — the server derives them from the active shift.
- **Error Handling:**
  - `202 Accepted`: Batch accepted (clear flushed points from local buffer).
  - `403 PROCESSING_RESTRICTED`: Account has an active GDPR Art. 18 processing restriction. Stop background GPS submission until the restriction is lifted (`DELETE /api/v1/privacy/restriction`).
  - `409 NOT_LINKED_TO_VEHICLE` or `409 SHIFT_OWNED_BY_ANOTHER_SESSION`: **Immediately stop background GPS collection**, clear shift buffer, and re-fetch `GET /vehicles/assignments/me`. (Neither 409 is cached in idempotency.)
  - `429 RATE_LIMITED`: Back off per `Retry-After` and coalesce/downsample buffered points to stay under `1,200` pts/60s.
- **6 Silent-Drop Rules (Points Return `202` But Are Filtered Server-Side):**
  1. Duplicate `clientEventId`.
  2. `recordedAt < assignment.startedAt` (do not flush pre-shift cached GPS fixes!).
  3. Clock skew outside `[serverNow - 15m, serverNow + 2m]` (skew `<= +2m` is clamped to `serverNow`).
  4. Non-monotonic `sequence` (`<=` previous accepted `sequence`).
  5. Implausible jump: speed `> 200 km/h`, or jump `> 0.5 km` with `<= 0` elapsed time.
  6. Points `5m..15m` old persist to history only and do **not** publish to the live buyer map (only forward points within `5m` publish live).

### 5.6 Incoming Buyer Pings (`GET /api/v1/vehicle-tracking/pings/live` + FCM `PING`)

- **SSE Stream (`GET /api/v1/vehicle-tracking/pings/live` — `VENDOR` + verified email):**
  - Open while the vendor app is foregrounded (especially during an active shift).
  - Frames: `retry: 3000..6000`, `event: ping` -> `{ "vehicleId": Long, "sentAt": ISO-8601, "latitude": Double, "longitude": Double }`, `event: reconnect`.
  - **Ephemeral Delivery (`replay = 0`):** Disconnected vendors miss SSE frames!
- **FCM Push Fallback (`type == "PING"`):**
  - Payload: `{ "type": "PING", "vehicleId": "<Long>", "sentAt": "<ISO-8601>", "latitude": "<Double>", "longitude": "<Double>" }`.
  - Deduplicate SSE + FCM pings by `(vehicleId, sentAt, latitude, longitude)`.
  - Plot an anonymous, coarsened (~200m H3 res-9) customer-interest marker on the vendor's map; never expect a buyer name/ID.

### 5.7 Vendor Multi-Device Sync

Listen to `GET /api/v1/sync/live` (with `X-Device-Id` and `Last-Event-ID`), `GET /api/v1/sync/pubnub-access` (optional), and FCM `SYNC_CHANGED`. On any wake-up where `eventId > lastSyncCursor`, loop `GET /api/v1/sync?since=<lastSyncCursor>&limit=500` until `hasMore == false`:

| `entityType` | On `UPSERT` / `DELETE` |
| --- | --- |
| `USER_PROFILE` | Re-fetch `GET /auth/me` |
| `COMPANY` | Re-fetch `GET /companies` (or `GET /companies/{entityId}`) |
| `COMPANY_MEMBERSHIP` | Re-fetch `GET /companies` and `GET /companies/{companyId}/members` |
| `VEHICLE` | Re-fetch `GET /companies/{companyId}/vehicles` (or `GET /vehicles/{entityId}`) |
| `VEHICLE_ASSIGNMENT` | Re-fetch `GET /vehicles/assignments/me` and `GET /companies/{companyId}/vehicles` |
| `COMPANY_FAVORITE` | Re-fetch `GET /favorites` |
| `USER_SAVED_LOCATION` | Re-fetch `GET /saved-locations` |

> Sync events are retained for **30 days**. If a client was offline `> 30` days (or has no cursor yet), perform a full REST bootstrap of all collections and store the latest `nextCursor`. Ignore unknown future `entityType` or `operation` values.

---

## Part 6 — TypeScript DTO Contracts & Master Endpoint Index

### 6.1 Canonical TypeScript Interfaces (Exact Wire Shapes)

```ts
// --- Core Envelopes ---
export interface ProblemFieldError {
  pointer: string; // RFC 6901 JSON Pointer or ""
  code: "REQUIRED" | "INVALID_FORMAT" | "OUT_OF_RANGE" | "TOO_LONG" | "INVALID_VALUE" | string;
  detail: string;
}

export interface ProblemDetails {
  type: string; // "urn:mozgobolt:problem:<kebab-code>"
  title: string;
  status: number;
  detail?: string;
  instance?: string;
  code: string; // Stable UPPER_SNAKE_CASE machine code
  errors?: ProblemFieldError[];
}

export interface PaginatedResponse<T> {
  data: T[];
  nextPageToken?: string | null; // Omitted when hasMore == false
}

// --- Auth & User ---
export type UserRole = "BUYER" | "VENDOR";
export type DevicePlatform = "ANDROID" | "IOS";
export type CompanyRole = "ADMIN" | "MEMBER";
export type VehicleAvailability = "AVAILABLE" | "IN_USE";

export interface RegisterRequest {
  password: string; // 15..128 NFKC
  email: string; // <=254
  name: string; // 1..100 trimmed, no <>"'&;\p{Cc}\p{Cf}
  role: UserRole;
  isAtLeast16: boolean; // Required: must be true (400 VALIDATION_FAILED if omitted/false)
  phoneNumber?: string | null; // HU E.164
  whatsappNumber?: string | null; // Intl E.164
  viberNumber?: string | null; // Intl E.164
  messengerUsername?: string | null; // 5..50
}

export type ProcessingRestrictionState =
  | "NONE" | "RESTRICTED_ACCURACY" | "RESTRICTED_UNLAWFUL_ALT"
  | "RESTRICTED_LEGAL_CLAIM" | "RESTRICTED_OBJECTION_PENDING";
export type DriverActorCapacity = "EMPLOYEE" | "CONTRACTOR_SOLE_PROPRIETOR";
export type ConsentPurpose =
  | "PROXIMITY_ALERTS" | "OPTIONAL_ANALYTICS" | "DRIVER_PUBLIC_CONTACT" | "LIVE_MAP_SHARING";

export interface LoginRequest {
  email: string;
  password: string;
  totpCode?: string | null; // 6 digits; mutually exclusive with recoveryCode
  recoveryCode?: string | null; // 1..32 chars; mutually exclusive with totpCode
}
export interface RefreshRequest { refreshToken: string; } // Omit body in cookie mode
export interface SignInResponse { accessToken: string; refreshToken: string | null; }
export interface ActiveSessionResponse {
  familyId: string; // Canonical UUID
  createdAt: string; // ISO-8601 UTC
  lastUsedAt: string; // ISO-8601 UTC
  expiresAt: string; // ISO-8601 UTC
  userAgentSummary?: string | null; // Omitted when null
  isDpopBound: boolean;
  isCurrent: boolean;
}
export interface ActiveSessionsResponse { sessions: ActiveSessionResponse[]; }
export interface MfaSetupRequest { currentPassword: string; }
export interface TotpSetupResponse { secret: string; otpauthUri: string; }
export interface MfaConfirmRequest { totpCode: string; } // 6 digits
export interface TotpConfirmResponse { recoveryCodes: string[]; } // Returned once
export interface MfaDisableRequest {
  currentPassword: string;
  totpCode?: string | null; // Provide exactly one of totpCode or recoveryCode
  recoveryCode?: string | null;
}
export interface VerifyEmailRequest { token: string; }
export interface PasswordResetRequest { email: string; }
export interface PasswordResetValidateRequest { token: string; }
export interface PasswordResetValidateResponse { valid: boolean; }
export interface PasswordResetConfirmRequest { token: string; newPassword: string; }
export interface MessageResponse { message: string; }
export interface DeleteAccountRequest { currentPassword: string; }

export interface ContactInfoResponse {
  phoneNumber: string | null;
  phoneNumberVisible: boolean;
  whatsappNumber: string | null;
  whatsappVisible: boolean;
  viberNumber: string | null;
  viberVisible: boolean;
  messengerUsername: string | null;
  messengerVisible: boolean;
}

// 3-state PATCH: omit key to keep, pass null to clear nullable strings (booleans cannot be null)
export interface UpdateContactInfoPatch {
  phoneNumber?: string | null;
  phoneNumberVisible?: boolean;
  whatsappNumber?: string | null;
  whatsappVisible?: boolean;
  viberNumber?: string | null;
  viberVisible?: boolean;
  messengerUsername?: string | null;
  messengerVisible?: boolean;
}

export interface CurrentUserResponse {
  id: number;
  email: string;
  name: string;
  role: UserRole;
  emailVerified: boolean;
  contactInfo: ContactInfoResponse;
  processingRestrictionState: ProcessingRestrictionState; // Always serialized
}

// --- Device Installations ---
export interface RegisterDeviceInstallationRequest { installationId: string; platform: DevicePlatform; }
export interface UnregisterDeviceInstallationRequest { installationId: string; }
export interface DeviceInstallationResponse { id: number; platform: DevicePlatform; }

// --- Saved Locations & Favorites ---
export interface CreateSavedLocationRequest {
  label: string; // 1..100
  latitude: number; // -90..90
  longitude: number; // -180..180
  radiusKm: number; // 0.1..50.0
}
export interface SavedLocationResponse {
  id: number;
  label: string;
  latitude: number;
  longitude: number;
  radiusKm: number;
}
export interface CompanyFavoriteResponse { companyId: number; }

// --- Companies & Memberships ---
export interface CreateCompanyRequest { name: string; }
// 3-state PATCH: omit key to keep, pass null to clear nullable legal metadata strings (name & isMozgoboltNoticeAttested cannot be null)
export interface UpdateCompanyPatch {
  name?: string; // 1..100
  legalName?: string | null; // <=200
  registeredSeat?: string | null; // <=300
  taxNumber?: string | null; // <=32
  registrationNumber?: string | null; // <=64
  commercialRegisterNumber?: string | null; // <=64
  isMozgoboltNoticeAttested?: boolean; // true stamps mozgoboltNoticeAttestedAt; false clears it
}
export interface JoinCompanyRequest { inviteCode: string; } // 1..8 [A-Za-z0-9_-]
export interface InviteCodeResponse { inviteCode: string; }
export interface MyCompanyResponse { id: number; name: string; membershipRole: CompanyRole; }
export interface CompanyResponse {
  id: number;
  name: string;
  inviteCode?: string | null; // Omitted for MEMBER; present for ADMIN
  legalName?: string | null; // Omitted when null
  registeredSeat?: string | null; // Omitted when null
  taxNumber?: string | null; // Omitted when null
  registrationNumber?: string | null; // Omitted when null
  commercialRegisterNumber?: string | null; // Omitted when null
  mozgoboltNoticeAttestedAt?: string | null; // ISO-8601 UTC; omitted when null
}
export interface CompanyMembershipResponse {
  userId: number;
  name: string;
  role: CompanyRole;
  hasActiveShiftInCompany?: boolean | null; // Omitted for MEMBER; present for ADMIN
}

// --- Vehicles & Assignments ---
export interface CreateVehicleRequest {
  label: string; // 1..100
  licensePlate: string; // 1..20
  pictureUrl?: string | null;
}
// 3-state PATCH: label is NOT patchable; licensePlate cannot be null
export interface UpdateVehiclePatch {
  licensePlate?: string;
  pictureUrl?: string | null;
}
export interface VehicleResponse {
  id: number;
  companyId: number;
  label: string;
  licensePlate: string;
  pictureUrl: string | null;
  currentDriverPhoneNumber?: string | null; // Omitted when null
  currentDriverWhatsAppLink?: string | null; // Omitted when null
  currentDriverViberLink?: string | null; // Omitted when null
  currentDriverMessengerLink?: string | null; // Omitted when null
}
export interface BuyerLiveVehicleResponse {
  vehicleAlias: string; // 16-hex-char rotating alias
  companyId: number;
  companyName: string;
  label: string;
  hasPicture: boolean;
  pictureUrl: string | null; // "/api/v1/live-vehicles/{vehicleAlias}/picture" or external URL
  currentDriverPhoneNumber?: string | null; // Omitted when null / contact sharing off
  currentDriverWhatsAppLink?: string | null; // Omitted when null / contact sharing off
  currentDriverViberLink?: string | null; // Omitted when null / contact sharing off
  currentDriverMessengerLink?: string | null; // Omitted when null / contact sharing off
}
export interface CompanyVehicleResponse {
  id: number;
  companyId: number;
  label: string;
  licensePlate: string;
  pictureUrl: string | null;
  availability: VehicleAvailability;
  // Suppressed to null for peer-driven IN_USE vehicles when caller is MEMBER (non-ADMIN)
  currentDriverName: string | null;
  currentDriverPhoneNumber: string | null;
  currentDriverWhatsAppLink: string | null;
  currentDriverViberLink: string | null;
  currentDriverMessengerLink: string | null;
}
export interface LinkVehicleRequest {
  shareLocationWithCustomers: boolean;
  expectedCurrentAssignmentId: number | null; // >0 if non-null
  driverContactSharingEnabled?: boolean; // Default false
  actorCapacity?: DriverActorCapacity; // Default "EMPLOYEE"
}
export interface VehicleAssignmentResponse {
  id: number;
  vehicleId: number;
  vendorUserId: number;
  sharesLocationWithCustomers?: boolean; // Omitted when false!
  trackingPaused?: boolean; // Omitted when false!
  trackingPausedAt?: string | null; // Omitted when null
  actorCapacity?: DriverActorCapacity; // Omitted when "EMPLOYEE"!
  driverContactSharingEnabled?: boolean; // Omitted when false!
}
export interface ActiveVehicleAssignmentResponse {
  id: number;
  vehicleId: number;
  companyId: number;
  vehicleLabel: string;
  licensePlate: string;
  sharesLocationWithCustomers?: boolean; // Omitted when false!
  canSubmitTelemetry: boolean;
  trackingPaused?: boolean; // Omitted when false!
  trackingPausedAt?: string | null; // Omitted when null
}
export interface CurrentVendorAssignmentResponse {
  activeAssignment: ActiveVehicleAssignmentResponse | null;
}

// --- Sync ---
export type SyncEntityType =
  | "COMPANY" | "COMPANY_MEMBERSHIP" | "VEHICLE" | "VEHICLE_ASSIGNMENT"
  | "COMPANY_FAVORITE" | "USER_SAVED_LOCATION" | "USER_PROFILE" | string;
export type SyncOperation = "UPSERT" | "DELETE" | string;

export interface SyncEventResponse {
  id: number;
  entityType: SyncEntityType;
  entityId: number;
  operation: SyncOperation;
  occurredAt: string; // ISO-8601 UTC
}
export interface SyncPageResponse {
  events: SyncEventResponse[];
  nextCursor: number;
  hasMore: boolean;
}
export interface PubNubSyncAccessResponse {
  subscribeKey: string;
  userId: string;
  channel: string;
  token: string;
  ttlMinutes: number;
}

// --- Telemetry, Live Map & Pings ---
export interface TelemetryPointRequest {
  latitude: number; // -90..90
  longitude: number; // -180..180
  recordedAt: string; // ISO-8601 UTC
  clientEventId?: string | null; // UUID
  sequence?: number | null; // >= 0
}
export interface TelemetryBatchRequest { points: TelemetryPointRequest[]; } // 1..100 items

export interface VehicleLocationResponse {
  vehicleAlias: string; // 16-hex-char HMAC, rotates every 15m
  latitude: number; // Rounded to 0.001°
  longitude: number; // Rounded to 0.001°
  recordedAt: string; // Floored to 30s, ISO-8601 UTC
  expiresAt?: string | null; // Floored to 30s, ISO-8601 UTC
}
export interface LiveDiscoveryAreaResponse {
  latitude: number; // Snapped to H3 res-7 cell center
  longitude: number; // Snapped to H3 res-7 cell center
  radiusKm: number; // Quantized tier: 5 | 10 | 15
}
export interface VehicleLocationBatchResponse {
  positions: VehicleLocationResponse[];
  offlineVehicleAliases: string[];
  area?: LiveDiscoveryAreaResponse | null; // Present on "snapshot", omitted on "updates"
}
export interface PingVehicleRequest { latitude: number; longitude: number; }
export interface VehiclePingNotificationResponse {
  vehicleId: number;
  sentAt: string; // ISO-8601 UTC
  latitude: number; // Coarsened H3 res-9 center
  longitude: number; // Coarsened H3 res-9 center
}

// --- Compliance, Consents & Tracking Notice ---
export interface RecordConsentRequest {
  purpose: ConsentPurpose;
  legalDocumentVersionId: number; // > 0
  uiSurface: string;
  method: string;
  expiresAt?: string | null; // ISO-8601 UTC
}
export interface CurrentConsentStateResponse {
  purpose: ConsentPurpose;
  granted: boolean;
  legalDocumentVersionId: number;
  updatedAt: string; // ISO-8601 UTC
  expiresAt: string | null;
}
export interface AcknowledgeTrackingNoticeRequest {
  legalDocumentVersionId: number; // > 0
  actorCapacity: DriverActorCapacity;
}
export interface TrackingNoticeStatusResponse {
  companyId: number;
  documentVersion: Record<string, unknown> | null;
  acknowledged: boolean;
  acknowledgedAt: string | null;
}
export interface RequestRestrictionRequest {
  state: Exclude<ProcessingRestrictionState, "NONE">;
  reason?: string | null;
}
export interface ProcessingRestrictionResponse {
  state: ProcessingRestrictionState;
  reason: string | null;
  restrictedAt: string | null;
}

// --- Compliance Export ---
export interface ExportedDeviceInstallationResponse {
  id: number;
  installationId: string; // Raw FID; installationIdHash is never exported
  platform: DevicePlatform;
  createdAt: string; // ISO-8601 UTC
  updatedAt: string; // ISO-8601 UTC
  registrationVersion: number;
}
export interface ExportedVehiclePingResponse {
  vehicleId: number;
  sentAt: string; // ISO-8601 UTC
}
export interface PersonalDataExportResponse {
  scope: "ACCESS" | "PORTABILITY";
  exportedAt: string;
  profile: Record<string, unknown>;
  companyMemberships: Array<Record<string, unknown>> | null; // null on PORTABILITY
  savedLocations: Array<Record<string, unknown>>;
  companyFavorites: Array<Record<string, unknown>>;
  vehicleAssignments: Array<Record<string, unknown>>;
  consents: Array<Record<string, unknown>>;
  policyAcknowledgements: Array<Record<string, unknown>> | null; // null on PORTABILITY
  deviceInstallations?: ExportedDeviceInstallationResponse[] | null; // ACCESS only; omitted/null on PORTABILITY
  vehiclePings?: ExportedVehiclePingResponse[] | null; // ACCESS only; omitted/null on PORTABILITY
  metadata: Record<string, unknown> | null; // null on PORTABILITY
}
```

### 6.2 Master Endpoint Index

> Root probes (no `/api/v1`): `GET /health`, `GET /startup`, `GET /ready`, `GET /.well-known/security.txt`, and (non-prod only) `GET /openapi.json`, `GET /swagger-ui`.
> All routes below are prefixed with `/api/v1`.

| Method & Path | Role / Gate | Rate Limit | Special Headers | Status |
| --- | --- | --- | --- | --- |
| `POST /auth/register` | Public | `auth-limit` | Opt `Idempotency-Key` | `202` |
| `POST /auth/login` | Public | `auth-limit` | Opt `X-Auth-Transport: cookie` | `200` |
| `POST /auth/refresh` | Public | `auth-limit` | Cookie mode: `__Host-refresh_token` + same-origin | `200` |
| `POST /auth/verify-email` | Public | `auth-limit` | — | `204` |
| `POST /auth/resend-verification` | JWT (unverified OK) | `auth-limit` | Opt `Idempotency-Key` | `204` |
| `POST /auth/password-reset/request` | Public | `auth-limit` | Opt `Idempotency-Key` | `200` |
| `POST /auth/password-reset/validate` | Public | `auth-limit` | — | `200` |
| `POST /auth/password-reset/confirm` | Public | `auth-limit` | Opt `Idempotency-Key` | `200` |
| `GET /auth/me` | JWT (unverified OK) | `api-limit` | Opt `If-None-Match` -> `ETag` | `200`/`304` |
| `PATCH /users/me/contact-info` | JWT + verified | `api-limit` | **Req `If-Match`** -> `ETag` | `200` |
| `POST /auth/logout` | JWT (unverified OK) | `api-limit` | Opt cookie / `X-Auth-Transport: cookie` | `204` |
| `POST /auth/logout-all` | JWT (unverified OK) | `api-limit` | Opt cookie / `X-Auth-Transport: cookie` | `204` |
| `GET /auth/sessions` | JWT (unverified OK) | `api-limit` | — | `200` |
| `DELETE /auth/sessions/{familyId}` | JWT (unverified OK) | `api-limit` | Canonical UUID; clears cookie if current | `204` |
| `POST /auth/mfa/totp/setup` | JWT (unverified OK) | `auth-limit` | — | `200` |
| `POST /auth/mfa/totp/confirm` | JWT (unverified OK) | `auth-limit` | — | `200` |
| `POST /auth/mfa/totp/disable` | JWT (unverified OK) | `auth-limit` | — | `204` |
| `POST /auth/delete-account` | JWT (unverified OK) | `auth-limit` | Opt cookie / `X-Auth-Transport: cookie` | `204` |
| `POST /device-installations` | JWT + verified | `api-limit` | — | `200` |
| `POST /device-installations/unregister` | JWT + verified | `api-limit` | — | `204` |
| `DELETE /device-installations/{id}` | JWT + verified | `api-limit` | — | `204` |
| `POST /saved-locations` | JWT + verified | `api-limit` | **Req `Idempotency-Key`** -> `Location` | `201` |
| `GET /saved-locations` | JWT + verified | `api-limit` | `?maxPageSize&pageToken` | `200` |
| `DELETE /saved-locations/{id}` | JWT + verified | `api-limit` | — | `204` |
| `POST /companies/{id}/favorite` | JWT + verified | `api-limit` | — | `204` |
| `DELETE /companies/{id}/favorite` | JWT + verified | `api-limit` | — | `204` |
| `GET /favorites` | JWT + verified | `api-limit` | `?maxPageSize&pageToken` | `200` |
| `GET /companies` | `VENDOR` + verified | `api-limit` | `?maxPageSize&pageToken` | `200` |
| `GET /companies/{id}` | `VENDOR` + verified | `api-limit` | Opt `If-None-Match` -> `ETag` | `200`/`304` |
| `GET /companies/{id}/export` | `VENDOR` (`ADMIN`) | `api-limit` | — | `200` |
| `GET /companies/{id}/invite-code` | `VENDOR` (`ADMIN`) | `api-limit` | — | `200` |
| `POST /companies` | `VENDOR` + verified | `api-limit` | **Req `Idempotency-Key`** -> `ETag`, `Location` | `201` |
| `POST /companies/join` | `VENDOR` + verified | `auth-limit` | Opt `Idempotency-Key` | `200` |
| `PATCH /companies/{id}` | `VENDOR` (`ADMIN`) | `api-limit` | **Req `If-Match`** -> `ETag` | `200` |
| `POST /companies/{id}/invite-code/regenerate` | `VENDOR` (`ADMIN`) | `api-limit` | Opt `Idempotency-Key` -> `ETag` | `200` |
| `DELETE /companies/{id}` | `VENDOR` (`ADMIN`) | `api-limit` | — | `204` |
| `GET /companies/{id}/members` | `VENDOR` + verified | `api-limit` | `?maxPageSize&pageToken` | `200` |
| `POST /companies/{id}/members/{userId}/promote` | `VENDOR` (`ADMIN`) | `api-limit` | — | `204` |
| `POST /companies/{id}/members/{userId}/demote` | `VENDOR` (`ADMIN`) | `api-limit` | — | `204` |
| `DELETE /companies/{id}/members/{userId}` | `VENDOR` (`ADMIN`) | `api-limit` | — | `204` |
| `DELETE /companies/{id}/members/me` | `VENDOR` + verified | `api-limit` | — | `204` |
| `POST /companies/{id}/vehicles` | `VENDOR` (`ADMIN`) | `api-limit` | **Req `Idempotency-Key`** -> `ETag`, `Location` | `201` |
| `PATCH /companies/{companyId}/vehicles/{id}` | `VENDOR` (`ADMIN`) | `api-limit` | **Req `If-Match`** -> `ETag` | `200` |
| `POST /companies/{companyId}/vehicles/{id}/archive` | `VENDOR` (`ADMIN`) | `api-limit` | — | `204` |
| `GET /companies/{id}/vehicles` | `VENDOR` + verified | `api-limit` | `?maxPageSize&pageToken` | `200` |
| `GET /vehicles/{id}` | `VENDOR` (same company) + verified | `api-limit` | -> `ETag` | `200` |
| `POST /companies/{companyId}/vehicles/{id}/picture` | `VENDOR` (`ADMIN`) | `upload-limit` + `upload-bytes-limit` | `multipart/form-data`, **Req `X-Photo-Consent-Attested: true`**, Opt `If-Match` -> `ETag` | `200` |
| `GET /vehicles/{id}/picture` | `VENDOR` (same company) + verified | `api-limit` | Opt `If-None-Match` -> `ETag` | `200`/`304` |
| `GET /live-vehicles/{vehicleAlias}` | JWT + verified | `api-limit` | Rotating 16-hex alias | `200` |
| `GET /live-vehicles/{vehicleAlias}/picture` | JWT + verified | `api-limit` | Opt `If-None-Match` -> `ETag` | `200`/`304` |
| `GET /vehicles/assignments/me` | `VENDOR` + verified | `api-limit` | — | `200` |
| `POST /vehicles/assignments/me/pause` | `VENDOR` + verified | `api-limit` | — | `200` |
| `POST /vehicles/assignments/me/resume` | `VENDOR` + verified | `api-limit` | — | `200` |
| `POST /vehicles/{id}/link` | `VENDOR` + verified | `api-limit` | `428 TRACKING_NOTICE_REQUIRED` if unack'd | `200` |
| `POST /vehicles/{id}/unlink` | `VENDOR` + verified | `api-limit` | — | `204` |
| `POST /vehicles/{id}/assignments/end-active` | `VENDOR` (`ADMIN`) | `api-limit` | — | `204` |
| `DELETE /vehicles/assignments/{id}/location-history` | `VENDOR` + verified | `api-limit` | — | `204` |
| `GET /sync` | JWT + verified | `api-limit` | `?since&limit` (`<=500`) | `200` |
| `GET /sync/live` (SSE) | JWT + verified | `api-limit` + SSE cap | Opt `X-Device-Id`, `Last-Event-ID` | SSE |
| `GET /sync/pubnub-access` | JWT + verified | `api-limit` | — | `200` |
| `POST /vehicle-tracking/telemetry` | `VENDOR` + verified | `api-limit` + `telemetry-points-limit` | Opt `Idempotency-Key` | `202` |
| `GET /vehicle-tracking/live` (SSE) | `BUYER` + verified | `api-limit` + SSE cap | `?scope=nearby&lat&lon&radiusKm` | SSE |
| `POST /vehicles/{id}/ping` | `BUYER` + verified | `api-limit` | **Req `Idempotency-Key`** | `202` |
| `GET /vehicle-tracking/pings/live` (SSE) | `VENDOR` + verified | `api-limit` + SSE cap | — | SSE |
| `GET /legal/impresszum` | Public | `api-limit` | — | `200` |
| `GET /legal/terms` | Public | `api-limit` | Opt `?language=hu\|en` | `200` |
| `GET /legal/documents/current` | Public | `api-limit` | Opt `?language=hu\|en` | `200` |
| `GET /consents` | JWT (unverified OK) | `api-limit` | — | `200` |
| `POST /consents` | JWT (unverified OK) | `api-limit` | Opt `Idempotency-Key` | `201` |
| `DELETE /consents/{purposeCode}` | JWT (unverified OK) | `api-limit` | Opt `X-Ui-Surface` | `200` |
| `GET /companies/{companyId}/tracking-notice` | JWT + verified | `api-limit` | Opt `?language=hu\|en` | `200` |
| `POST /companies/{companyId}/tracking-notice/acknowledge` | JWT + verified | `api-limit` | Opt `Idempotency-Key` | `200` |
| `GET /privacy/export` | JWT (unverified OK) | `api-limit` | `?scope=access\|portability` | `200` |
| `POST /privacy/restriction` | JWT (unverified OK) | `api-limit` | Opt `Idempotency-Key` | `200` |
| `DELETE /privacy/restriction` | JWT (unverified OK) | `api-limit` | — | `200` |
| `POST /moderation/reports` | Public / Opt Bearer | `auth-limit` | Opt `Idempotency-Key` | `201` |

---

## Part 7 — Shared Validation Rules Quick Reference

- **Email:** Trimmed lowercase, `<= 254` chars, standard email regex, no `\p{Cc}`/`\p{Cf}`, non-disposable domain.
- **Password (Registration & Reset):** Unicode NFKC normalized, **`15..128` chars**, not in common 15+ char blocklist, must **not** contain `"mozgobolt"`, full email, email local-part (`>= 4` chars), or any `>= 4`-char token of `name`; checked against HIBP k-anonymity breach list.
- **Display Name / Company Name / Vehicle Label / Saved Location Label:** `1..100` chars, **no leading or trailing whitespace** (`trim() == value`), forbidden chars `[<>"'&;\p{Cc}\p{Cf}]` (including NUL).
- **Phone (`phoneNumber`):** Optional; if non-null, valid **Hungarian (`HU`)** number via `libphonenumber` (normalized to E.164).
- **WhatsApp / Viber (`whatsappNumber`, `viberNumber`):** Optional; if non-null, valid **international** number via `libphonenumber` (`HU` default hint if `+` omitted; normalized to E.164).
- **Messenger (`messengerUsername`):** Optional; if non-null, `5..50` chars, `^[a-zA-Z0-9](?:[a-zA-Z0-9]|\.(?!\.))*[a-zA-Z0-9]$`.
- **Company Invite Code:** `1..8` chars, `^[A-Za-z0-9_-]+$`.
- **License Plate:** Non-blank, `<= 20` chars.
- **Geo Coordinates:** `latitude` in `[-90.0, 90.0]`, `longitude` in `[-180.0, 180.0]`, saved-location `radiusKm` in `[0.1, 50.0]`, live-map `radiusKm` in `(0.0, 15.0]`.
- **Path IDs (`{id}`, `{companyId}`, `{userId}`):** Strictly positive decimal `Long > 0` (else `400 INVALID_*_ID`).
