# Vendor Experience — Frontend Implementation Brief

> **Audience:** the frontend feature implementer building the complete vendor experience.
> **Purpose:** document the backend contract for vendor account setup, company membership and administration,
> fleet management, vehicle pictures, driving sessions, GPS tracking, incoming buyer pings, device/push setup, and
> multi-device sync. Treat API facts and limitations as constraints. Clearly label any proposed UI behavior that
> depends on a backend change; do not design unsupported endpoints as if they exist.

This is a vendor-first end-to-end brief, not an onboarding-only spec. It covers the vendor API, shared account APIs,
and buyer-facing endpoints that affect vendor pings or shared favorites/saved-location state. It does not specify the
complete buyer UI. This brief describes backend behavior and UI requirements; it is not a report of what is already
implemented in any frontend checkout.

**Backend contract checked:** 2026-12-14 against this checkout's registered routes, DTOs, JSON serialization, and
relevant service code. This is a static source check, not verification against a running or deployed API.

**Behavior and product constraints:** the API persists per-shift customer-sharing consent. Nearby discovery is open to
authenticated buyers within the request radius cap, and any authenticated user can fetch a non-archived vehicle
picture. Production startup requires virus scanning to be enabled.

**Coverage:** the endpoint inventory below covers all 51 app-facing routes registered under `/api/v1`, plus the two
unauthenticated operational routes `/health` and `/ready` outside that prefix. Route registration and DTOs in this
repository are authoritative; recheck them when the backend changes. The frontend's implementation status must be
verified in its own repository.

## 1. How to read this brief

- **[SHARED]** means the flow applies to any account, regardless of whether its one current role is `BUYER` or
  `VENDOR`.
- **[VENDOR]** means the route requires the `VENDOR` account role. Some vendor routes also require membership in a
  particular company or the company-level `ADMIN` role.
- **[BACKEND GAP]** means the backend API cannot support the desired UI state reliably. Do not mask that limitation
  with a fabricated API call or by presenting an unknown state as confirmed.
- Full endpoint contracts include the `/api/v1` prefix; the high-level flow table uses shorter paths for
  readability.

### Registered endpoint inventory

All app API paths below are under `/api/v1`; operational paths are explicitly marked. The `/api/v1` routes require a
bearer token except for public account routes. Detailed contracts below describe additional role, membership, and admin
guards.

- **Public account (7):** `POST /auth/register`; `POST /auth/login`; `POST /auth/refresh`;
  `POST /auth/verify-email`; `POST /auth/password-reset/request`; `POST /auth/password-reset/validate`;
  `POST /auth/password-reset/confirm`.
- **Shared authenticated account (6):** `GET /auth/me`; `PATCH /users/me/contact-info`;
  `POST /auth/resend-verification`; `POST /auth/logout`; `POST /auth/logout-all`;
  `POST /auth/delete-account`.
- **Vendor company and membership (12):** `GET /companies`; `POST /companies`; `POST /companies/join`;
  `GET /companies/{id}/invite-code`; `PATCH /companies/{id}`;
  `POST /companies/{id}/invite-code/regenerate`; `DELETE /companies/{id}`;
  `GET /companies/{id}/members`; `POST /companies/{id}/members/{userId}/promote`;
  `POST /companies/{id}/members/{userId}/demote`; `DELETE /companies/{id}/members/{userId}`;
  `DELETE /companies/{id}/members/me`.
- **Shared company favorites (3):** `GET /favorites`; `POST /companies/{id}/favorite`;
  `DELETE /companies/{id}/favorite`.
- **Shared saved locations (3):** `GET /saved-locations`; `POST /saved-locations`;
  `DELETE /saved-locations/{id}`.
- **Fleet and vehicle (7):** `POST /companies/{id}/vehicles`; `GET /companies/{id}/vehicles`;
  `PATCH /companies/{companyId}/vehicles/{id}`;
  `POST /companies/{companyId}/vehicles/{id}/archive`;
  `POST /companies/{companyId}/vehicles/{id}/picture`; `GET /vehicles/{id}`;
  `GET /vehicles/{id}/picture`.
- **Vendor assignments (4):** `GET /vehicles/assignments/me`; `POST /vehicles/{id}/link`;
  `POST /vehicles/{id}/unlink`; `POST /vehicles/{id}/assignments/end-active`.
- **Tracking (2):** `POST /vehicle-tracking/telemetry` (vendor);
  `GET /vehicle-tracking/live` (buyer, SSE).
- **Pings (2):** `POST /vehicles/{id}/ping` (buyer); `GET /vehicle-tracking/pings/live` (vendor, SSE).
- **Shared device installations (2):** `POST /device-installations`;
  `DELETE /device-installations/{installationId}`.
- **Shared sync (3):** `GET /sync`; `GET /sync/live` (SSE); `GET /sync/pubnub-access`.
- **Operational, outside `/api/v1` (2):** `GET /health`; `GET /ready`.

The API's `/api/v1/{...}` fallback returns `404 NOT_FOUND`; it is not an additional business endpoint. No saved-location
update, company-detail-by-ID, ping-history, or notification-inbox endpoint is registered.

Operational routes are unauthenticated and outside `/api/v1`: `GET /health` checks database connectivity and returns
`200 {"status":"healthy"}` or `503 {"error":"DATABASE_UNAVAILABLE"}`; `GET /ready` returns
`200 {"status":"ready"}` and does not perform that database check.

Developer documentation routes are also outside `/api/v1`: unauthenticated `GET /openapi.json` serves the checked-in
OpenAPI document, and `GET /swagger-ui` serves Swagger UI. They are not vendor or regular-user product endpoints.
The OpenAPI document is hand-maintained; its sync and live-tracking descriptions were checked against the registered
routes and DTOs on 2026-11-30. When these sources differ, use the registered routes, DTOs, and tests as the contract.

### Critical model distinctions

1. A user account has one current role: `BUYER` or `VENDOR`. It is not a set of roles. The access token carries the
   role and vendor routes reject a buyer token.
2. A company membership role (`ADMIN` or `MEMBER`) is separate from the user's account role. Creating a company makes
   its creator an admin. Joining a company makes the user a member.
3. Registration creates a user account and queues email verification. It does not create a company, membership,
   vehicle, or active shift.
4. Product direction may include a person using the app as both buyer and vendor; the backend does not support that.
   Do not promise role switching unless the backend contract changes.
5. Database mappings and private storage columns are backend-internal; for example, `pictureStorageKey` is never
   exposed in a vehicle DTO. Use route DTOs and tests, not table or migration names, as the frontend API. The
   hand-maintained OpenAPI document is a reference and may lag behind the registered routes.
6. A vendor can belong to multiple companies but has at most one active vehicle assignment globally. A company member
   (not only an admin) can start a shift in a vehicle belonging to that company.
7. `pictureUrl` is the public vehicle field. The versioned object-storage key is private backend state and is never
   part of a response DTO.
8. A Firebase Installation ID used for push registration is not the same contract as the optional `X-Device-Id`
   header used by sync-live handling.

## 2. Target flow: shared account through daily vendor use

| Step | Scope | User action | Backend result | UI requirement |
|---|---|---|---|---|
| 1. Intent | Shared entry | Choose “Drive or manage a vendor vehicle” or “Find nearby vendors”; a returning user can choose Log in | No request. Signup's `role` field is the selected account role. | For vendor signup, submit `role: "VENDOR"`. Explain or otherwise avoid implying that the role can later be switched. |
| 2. Create account | Shared | Enter name, email, password | User is created as unverified. A verification email is queued. No user object or auth tokens are returned. | Show a check-email state; do not transition to an authenticated vendor dashboard on `201`. |
| 3. Verify email | Shared | Open link in the verification email (`/verify-email#token=...`) | `POST /auth/verify-email` (`{"token":"..."}`) marks the address verified and returns `200 OK` with no auth tokens. | Frontend reads `#token` from the hash and posts to `POST /auth/verify-email`, then routes to sign-in or dashboard. |
| 4. Sign in | Shared | Enter email and password | Returns access and refresh tokens only. Follow with `GET /auth/me` for account identity, email-verification state, and contact settings. Login accepts unverified users. | Start the authenticated session, then load the account. For vendors, separately load `GET /companies` and `GET /vehicles/assignments/me` to restore memberships and active shift. If the product requires verified email before access, that must be enforced by the backend. |
| 5. Optional contact profile | Shared | Add phone, WhatsApp, Viber, and/or Messenger details; set visibility per channel | `PATCH /users/me/contact-info` replaces the full contact/visibility state. | Keep optional. Ask explicitly whether each value may be shown. Send every field and visibility flag on every update. |
| 6. Vendor company | Vendor | Create a company, join by invite code, or do this later | Create and join return a company object. Creator is `ADMIN`; joiner is `MEMBER`. `GET /companies` returns all of this vendor's memberships and each membership role. | Company setup is not registration. Support a no-company empty state based on a successful empty `GET /companies` response. |
| 7. First vehicle | Vendor; admin only | Add a vehicle to a company | `POST /companies/{id}/vehicles` returns a vehicle. Only company admins can create one. | Offer to admins only; do not require a picture. |
| 8. Start driving | Vendor; company member | Explicitly consent to sharing, request location permission, then link self to a vehicle | `POST /vehicles/{id}/link` records per-shift customer-sharing consent. Linking a different vehicle ends the vendor's previous active assignment. | Request location permission when tracking begins. The backend does not verify OS permission. History is eligible for purge after 30 days from shift end; daily cleanup may keep it for roughly 31 days. |
| 9. Track an active shift | Vendor; company member | Send location batches while the shift is active | `POST /vehicle-tracking/telemetry` derives the vehicle from the caller's active assignment. Points surviving timestamp and plausibility filters are staged durably before `202`; live-map and proximity delivery remain separate best-effort paths. Unconsented assignments are not published to buyers or used for buyer proximity alerts. | Keep location permission and OS background-location behavior in the frontend. `202` has no per-point outcome and does not mean every submitted point passed filtering or appeared on the live map. |
| 10. Receive buyer interest | Vendor | Keep the ping SSE stream open and consume push messages | `GET /vehicle-tracking/pings/live` is transient; FCM data messages are the offline fallback when enabled. Device installation is registered through a separate shared endpoint. | Handle both paths and deduplicate/refresh UI as needed; there is no ping-history endpoint, so missed pings cannot be recovered from the backend. |
| 11. Reconcile another device | Vendor | Pull changes after a sync hint or app resume | `GET /sync?since=...` returns user-scoped change events; `/sync/live` and optional PubNub messages only signal that data may have changed. | Treat the company/vehicle/assignment reads as authoritative; sync events are not entity snapshots. |

### Vendor landing states

Design at least these states, while distinguishing a true backend result from data the client simply does not have:

- No company membership; actions: **Create company**, **Join company**, **Do this later**.
- Company created; creator is an admin; show the newly returned invite code and offer copy/share.
- Company joined; user is a member; do not show admin-only fleet management actions.
- Company known but no vehicles returned.
- One or more active company vehicles; no current shift only after `GET /api/v1/vehicles/assignments/me` succeeds with `activeAssignment: null`.
- Vehicle linked for the current shift.
- Before `GET /companies` succeeds, membership state is unknown; before a company is selected and its vehicle list
  succeeds, fleet state is unknown. Do not infer empty states from missing local IDs or failed requests.
- The backend can switch an active assignment by linking a different vehicle, which ends the previous assignment when the new link succeeds. If the UI supports switching, make that transition explicit and refresh the assignment after the result; otherwise require ending the current shift first.
- Membership removal, leaving a company, or deleting a company ends the affected active assignment. Refresh
  `GET /api/v1/companies` to reconcile the membership list; see [company management](#54-vendor-manage-company-membership-and-deletion).

The backend permits multiple company memberships. Use `GET /api/v1/companies` to discover them and choose a company
context; each row includes the caller's company-level role. The active shift is a separate user-scoped read from
`GET /api/v1/vehicles/assignments/me`.

### Vendor screen-to-API map

| Frontend surface | Initial/read data | Mutations or stream |
|---|---|---|
| Signed-in bootstrap | `GET /auth/me`, `GET /companies`, `GET /vehicles/assignments/me` | Refresh tokens through `/auth/refresh` as needed. |
| Company picker/home | `GET /companies`; selected company `GET /companies/{id}/vehicles` | Create/join company; select a context locally. |
| Company settings | `GET /companies/{id}/members`, `GET /companies/{id}/invite-code` | Admin-only rename, invite-code read/regeneration, member promote/demote/remove, company delete; self-leave is available to any member. |
| Fleet/vehicle detail | `GET /companies/{id}/vehicles`, `GET /vehicles/{id}` | Create/update/archive; upload or fetch a vehicle picture. |
| Current shift | `GET /vehicles/assignments/me` | Link, unlink, or admin-end a vehicle's active assignment. |
| Vendor tracking / local preview | Local device location and current assignment | `POST /vehicle-tracking/telemetry`; the backend `/vehicle-tracking/live` feed is buyer-only and returns `403` for vendors. |
| Incoming pings | No history/read endpoint | Subscribe to `/vehicle-tracking/pings/live` and consume FCM data messages; use the shared device-installation endpoint for push. |
| Shared user data | `GET /favorites`, `GET /saved-locations` | Favorite/unfavorite a company; create or delete a saved location. These endpoints are available to any authenticated account role. |
| Multi-device refresh | `GET /sync?since={cursor}` | Listen on `/sync/live` or use `/sync/pubnub-access` for PubNub hints, then pull changes from the last saved cursor. |

## 3. API conventions used by these flows

### Authentication, roles, and limits

- Public auth routes are under `/api/v1/auth`. They use `AUTH_LIMIT`: 5 requests per 60 seconds per trusted source IP.
- Protected routes require the access token accepted by the API's protected-route wrapper. They use `API_LIMIT`: 60
  requests per 60 seconds per authenticated user (falling back to source IP without a principal). Vendor endpoints
  additionally require the account role `VENDOR`.
- Vehicle-picture upload uses the stricter `UPLOAD_LIMIT`: 10 requests per 60 seconds per trusted source IP. The
  global 150 requests per 60 seconds limit is also keyed by trusted source IP.
- A `401` means authentication/credentials are missing or invalid; `403 FORBIDDEN` from a vendor route means the
  authenticated account does not have the `VENDOR` role. Membership/admin failures on company operations also use
  `403`.
- Treat `429 RATE_LIMITED` as a retry/backoff state. Rate limiting applies to the whole endpoint group, not just a
  single screen. `ACCOUNT_LOCKED` and `COOLDOWN_ACTIVE` are distinct domain states, not generic rate limiting.

### Request limits, timeouts, and streams

- Body limits: `TINY` 1 KiB, `SMALL` 16 KiB, `MEDIUM` 256 KiB, `LARGE` 5 MiB, plus a 10 MiB global request-body
  cap. The streaming limit applies even when `Content-Length` is absent. Vehicle JSON create/update uses `TINY`;
  telemetry uses `MEDIUM`; picture upload uses `LARGE` and also checks streamed file/form-part bytes.
- Timeouts: `FAST` 10s, `STANDARD` 30s, `SLOW` 60s, `UPLOAD` 120s; there is also a 180s global safety net. SSE
  routes are long-lived and end/reconnect around access-token expiry rather than behaving like normal CRUD calls.
- Send one picture as the multipart `file` field. The upload helper accepts at most one file part and returns
  `400 MULTIPLE_FILES` for multiple files; it does not validate the form-field name. Missing file returns
  `400 MISSING_FILE`; an oversized request returns `413`.
- SSE heartbeats are every 30s. Tracking/ping streams send a `reconnect` event about 60s before the access token
  expires; reconnect with a valid token rather than assuming a stream lasts indefinitely.

### Response JSON: omitted default-valued fields

The backend does not enable `encodeDefaults`, so a response property whose value equals its DTO default is omitted
from JSON. A missing field is not necessarily an explicit `null` or `false` on the wire:

| Response DTO / field | Omitted when | Client default |
|---|---|---|
| `CompanyResponseDto.inviteCode` | `null`, including company join responses | `null` |
| Link/current assignment `sharesLocationWithCustomers` | `false` | `false` |
| `VehicleResponseDto.currentDriverPhoneNumber` and the three `currentDriver...Link` fields | `null` | `null` |
| `CompanyMembershipResponseDto.hasActiveShiftInCompany` | `null`, for non-admin callers | `null` (status not provided, not confirmed `false`) |

Kotlin client DTOs must declare these defaults, for example `val inviteCode: String? = null` and
`val sharesLocationWithCustomers: Boolean = false`. A nullable property without a default still requires the field
to be present during deserialization.

This is not a rule that every nullable or boolean response property is optional. Fields without DTO defaults are
still serialized, including `activeAssignment` (explicit `null` when no shift exists), `canSubmitTelemetry` (including
`false`), and the contact-profile visibility flags. Do not turn a missing required field or a failed request into a
confirmed empty/private state.

### Error body

Most structured errors follow this shape:

```json
{
  "error": "MACHINE_READABLE_CODE",
  "message": "",
  "details": []
}
```

DTO validation failures return `400` with `error: "VALIDATION_FAILED"` and human-readable field reasons in
`details`. Service failures generally put their enum name in `error`. Authentication failures return `401` with a
generic `ErrorResponse` code (`UNAUTHORIZED`, `INVALID_CREDENTIALS`, or `TOKEN_REUSE_DETECTED`). Branch on `error`;
do not parse `message`.

### Idempotent mutation retries

The following routes support an **optional** `Idempotency-Key` header: account registration, verification resend,
password-reset request and confirmation, company creation and join, invite-code regeneration, vehicle creation,
saved-location creation, buyer vehicle ping, and vehicle telemetry batches. Send a unique key for each logical action
and reuse that same key only when retrying the same payload after a timeout or uncertain network result.

- Allowed characters: ASCII letters, digits, `-`, `_`; maximum 64 characters.
- A completed retry replays the original status and body and adds `X-Idempotency-Replayed: true`.
- Reusing a key with a different payload returns `422 IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD`.
- A concurrent request with the same key can return `409 REQUEST_IN_PROGRESS`.
- Invalid keys return `400 INVALID_IDEMPOTENCY_KEY`.
- The header is optional. For company join, omitting it means an uncertain retry can return `409 ALREADY_MEMBER`;
  reconcile by refreshing the company list.
- `POST /companies/join` replays the original success when the client reuses the same key and payload.
- `POST /saved-locations` replays the created location response for the same key and payload rather than creating a
  second saved-location record.
- `POST /vehicles/{id}/ping` also supports idempotency; its request fingerprint includes the buyer, vehicle, and
  payload. Vehicle `PATCH`, picture upload, link/unlink, archive, and device registration do not use the idempotency
  handler.
- `POST /vehicle-tracking/telemetry` replays the accepted response and skips the in-memory publication when the
  same key and batch are retried. The key is optional; requests without one retain the existing best-effort,
  at-least-once telemetry behavior.
- Completed idempotency responses are retained for 24 hours. An expired key may execute again; do not treat an
  idempotency key as a permanent client-side resource ID.

Do not put passwords, tokens, or other credentials into the idempotency key. A key is not a security or authentication
mechanism.

## 4. Shared account and profile endpoints

### 4.1 [SHARED] Register

**`POST /api/v1/auth/register`**

Authentication: none. JSON request body:

```json
{
  "name": "Alex Example",
  "email": "alex@example.com",
  "password": "<password>",
  "role": "VENDOR",
  "phoneNumber": null,
  "whatsappNumber": null,
  "viberNumber": null,
  "messengerUsername": null
}
```

Only `name`, `email`, `password`, and `role` are required by the request model. The four contact fields are optional;
the recommended initial signup form asks only for the required fields. Use `role: "VENDOR"` for vendor intent and
`role: "BUYER"` for buyer intent. The accepted values are uppercase and case-sensitive.

| Field | Validation and normalization |
|---|---|
| `name` | Required, nonblank, maximum 100 characters. Leading/trailing whitespace is rejected. `<`, `>`, `"`, `'`, `&`, `;`, and C0/C1 control characters (including NUL) are rejected. |
| `email` | Required. Trimmed and lowercased by the service; must match the backend email format, be at most 254 characters, and not use a configured disposable-email domain. |
| `password` | Required. 15–128 characters; no composition rule. A local common-password blocklist and the HIBP Pwned Passwords check reject weak or breached values. |
| `role` | Required; exactly `BUYER` or `VENDOR`. No combined role value is accepted. |
| `phoneNumber` | Optional. If supplied, must be a valid Hungarian phone number; valid values are normalized to E.164. |
| `whatsappNumber` | Optional. If supplied, must be a valid international phone number; normalized to E.164. |
| `viberNumber` | Optional. Same international validation and E.164 normalization as WhatsApp. |
| `messengerUsername` | Optional; 5–50 characters, letters/digits/single periods only; no leading, trailing, or doubled period. The backend checks format only, not whether an account exists. |

**Success:** `201 Created` with an empty body. It does not return the user's ID, profile, email-verification state, access token, or refresh token. The app must proceed to an email/check-email screen, not an authenticated screen.

The backend persists the user, verification token, and email-outbox entry. A successful `201` confirms account
creation, not inbox delivery; the API does not expose a delivery result.

**Errors to design for:**

- `400 VALIDATION_FAILED`: DTO-level problems such as missing/invalid role, display name, phone, Messenger format, or a
  password outside the 15–128-character policy/common-password check.
- `400 INVALID_EMAIL`: service-level email-format/domain rejection.
- `400 WEAK_PASSWORD`: the password was found in the breached-password corpus.
- `503 PASSWORD_CHECK_UNAVAILABLE`: the breached-password service is unavailable; retry with the same idempotency key.
- `400 INVALID_PHONE_NUMBER` or `400 INVALID_MESSENGER_USERNAME`: service-level defensive validation result.

The breached-password lookup is server-side. It hashes the candidate locally and sends only the first five SHA-1
characters to HIBP's range API; the backend compares returned suffixes locally and requests padded responses. Never
send a password or full hash directly to a third party or log password-derived values.
- `409 ALREADY_EXISTS`: normalized email already belongs to an account.
- Idempotency errors, if a key is supplied, as defined above.

An existing-email state should lead to sign-in/password recovery; do not suggest creating a second profile with the same
address.

### 4.2 [SHARED] Verify email

**`GET /api/v1/auth/verify-email?token=<token-from-email>`**

Authentication: none. The verification link is generated as
`<configured-base-url>/api/v1/auth/verify-email?token=<token>`.

- A browser navigation verifies the token and redirects to `/` without retaining the token in the final URL. A JSON
  client receives `200 OK`, empty body on success. No token/session is issued.
- `400 MISSING_TOKEN`: query parameter is absent.
- `400 INVALID_TOKEN`: unknown, used, or otherwise invalid token.
- `410 EXPIRED_TOKEN`: token expired. The expiration duration is configuration-driven; do not hardcode a number in UI copy.
- `409 ALREADY_VERIFIED`: the email was already verified.

There is no unauthenticated verification-status read route. After login, `GET /api/v1/auth/me` returns
`emailVerified`; use that read to refresh the current verification state. The verification endpoint does not provide
a designed verification-result screen; after a browser redirect, direct the user to sign in.

### 4.3 [SHARED] Sign in

**`POST /api/v1/auth/login`**

Authentication: none. JSON request:

```json
{
  "email": "alex@example.com",
  "password": "<password>"
}
```

Request validation checks that both values are nonblank. The service normalizes the email and checks the credentials.

**Success:** `200 OK`:

```json
{
  "accessToken": "<access-token>",
  "refreshToken": "<refresh-token>"
}
```

This response contains tokens only. It does not contain `name`, `email`, or `role` as response fields. After login,
the authenticated client can call `GET /api/v1/auth/me` for those fields, `emailVerified`, and nested contact data; see
[Read current account](#46-shared-read-current-account). Neither response contains company memberships, membership
roles, or current shift.

- Invalid credentials: `401 Unauthorized`, `{"error":"INVALID_CREDENTIALS", ...}`.
- Locked account: returns uniform `401 Unauthorized`, `{"error":"INVALID_CREDENTIALS", ...}` (same as wrong password, to prevent account enumeration). Authentication throttling (`429 RATE_LIMITED`) is
  `429 RATE_LIMITED`.

**Email verification is not checked during login.** An unverified account can receive tokens and call authenticated
routes. Do not say that the API blocks an unverified user.

Store tokens using the app's secure storage. Do not show or log raw tokens.

### 4.4 [SHARED] Resend verification

**`POST /api/v1/auth/resend-verification`**

Authentication: required. Request body: none.

This route is protected. Since registration and email verification return no tokens, the user must first sign in to
obtain an access token; the backend permits unverified accounts to sign in.

- `200 OK`, empty body: a new verification token and email-outbox entry were created. The response does not confirm
  inbox delivery.
- `409 ALREADY_VERIFIED`: the user's email is already verified.
- `401 INVALID_TOKEN`: no matching user exists for the authenticated identity.

Resending invalidates the user's previous verification tokens. This endpoint has a side effect; it is **not** a
verification-status check and should not be polled or called just to discover whether email is verified.

### 4.5 [SHARED] Update contact profile / sharing preferences

**`PATCH /api/v1/users/me/contact-info`**

Authentication: required. This route is available to any signed-in role; it is not vendor-only.

This is the only current profile-edit endpoint. It changes contact channels and their visibility; it does not edit the
user's name, email, password, or account role.

The request is a **full replacement**, despite the HTTP `PATCH` method. Send all contact values and every visibility
boolean on each call:

```json
{
  "phoneNumber": null,
  "phoneNumberVisible": false,
  "whatsappNumber": null,
  "whatsappVisible": false,
  "viberNumber": null,
  "viberVisible": false,
  "messengerUsername": null,
  "messengerVisible": false
}
```

| Value field | Visibility field | Semantics |
|---|---|---|
| `phoneNumber` | `phoneNumberVisible` | Phone is Hungarian-only. `null` removes it; `false` retains it privately. |
| `whatsappNumber` | `whatsappVisible` | WhatsApp number can be international. `null` removes it; `false` retains it privately. |
| `viberNumber` | `viberVisible` | Viber number can be international. `null` removes it; `false` retains it privately. |
| `messengerUsername` | `messengerVisible` | Messenger username is format-validated. `null` removes it; `false` retains it privately. |

The request DTO defaults an omitted visibility boolean to `false`, so omission cannot opt a channel into sharing.
This remains a full replacement: omitted contact values default to `null` and are removed. Clients should still send
every value and flag explicitly. New database rows default these visibility flags to `false`. Registration has no
visibility fields, so a contact value optionally submitted at registration is not automatically made public.

**Success:** `200 OK` with the same eight fields in a `ContactInfoResponseDto`; valid phone values are normalized.
Vehicle responses expose a driver's contact only when the contact value is visible.

**Errors:** normally `400 VALIDATION_FAILED` with field reasons; the service's defensive errors are
`INVALID_PHONE_NUMBER`, `INVALID_WHATSAPP_NUMBER`, `INVALID_VIBER_NUMBER`, and `INVALID_MESSENGER_USERNAME`. Protected
authentication failures return `401`.

### 4.6 [SHARED] Read current account

**`GET /api/v1/auth/me`**

Authentication: required. No request body. This route works for any signed-in role; it is not vendor-only.

**Success:** `200 OK`:

```json
{
  "id": "7",
  "email": "vendor@example.com",
  "name": "Vendor",
  "role": "VENDOR",
  "emailVerified": false,
  "contactInfo": {
    "phoneNumber": null,
    "phoneNumberVisible": false,
    "whatsappNumber": null,
    "whatsappVisible": false,
    "viberNumber": null,
    "viberVisible": false,
    "messengerUsername": null,
    "messengerVisible": false
  }
}
```

The backend derives the user ID from the authenticated access token, then looks up that account. The ID is serialized
as a **string** even though the backend's internal user ID is an integer.
`role` is exactly `BUYER` or `VENDOR`. `emailVerified` is the current verification state; `false` does not prevent
login or use of protected endpoints.

- `401 Unauthorized`: missing or invalid access token.
- `404 USER_NOT_FOUND`: token identifies no current user record.

The nested `contactInfo` contains the user's complete saved values and visibility flags, including values hidden from
buyers; it is the authenticated user's own profile data. The existing
`PATCH /api/v1/users/me/contact-info` remains the separate write endpoint with its current full-replacement request
and flat contact-info response. This GET does not change that update contract.

This response does not include company memberships, company membership role, or active vehicle assignment.

### 4.7 [SHARED] Session renewal and password recovery

These are not vendor endpoints. They are common account flows that may be needed during registration/onboarding.

| User action | Endpoint and body | Backend result |
|---|---|---|
| Refresh session | `POST /api/v1/auth/refresh`, `{"refreshToken":"..."}` | `200` with new `accessToken` and `refreshToken`; invalid credentials return `401`; detected refresh-token reuse returns `401 TOKEN_REUSE_DETECTED` and revokes the whole token family. Require sign-in again after rejection. |
| Sign out this session | `POST /api/v1/auth/logout`; authenticated, no body | `200`, empty body. Revokes the family identified by the signed access token and ends an active shift only if that assignment belongs to the same family. Logging out a different login session does not end the starter session's shift. |
| Sign out all sessions | `POST /api/v1/auth/logout-all`; authenticated, no body | `200`, empty body. Revokes all token families and ends the caller's active shift. |
| Request password reset | `POST /api/v1/auth/password-reset/request`, `{"email":"..."}` | `200` with a generic message that does not confirm whether the account exists. |
| Validate reset link | `POST /api/v1/auth/password-reset/validate`, `{"token":"..."}` | Valid token returns `{"valid":true}`; invalid tokens return `400`, expired tokens return `410`. |
| Set new password | `POST /api/v1/auth/password-reset/confirm`, `{"token":"...","newPassword":"..."}` | `200` with a success message. Errors include `400 VALIDATION_FAILED`, `INVALID_TOKEN`, `USER_NOT_FOUND`, `WEAK_PASSWORD`, or `SAME_AS_OLD`; `410 EXPIRED_TOKEN`; and `503 PASSWORD_CHECK_UNAVAILABLE` (not cached for idempotent retry). Succeeds even on locked accounts and clears any active lockout. On success, all token families are revoked, so the user must sign in again. Password policy is 15–128 characters with no composition rule, a local common-password blocklist, and a breached-password check. |
| Delete account | `POST /api/v1/auth/delete-account`, `{"currentPassword":"..."}` | Re-authenticates with the current password, then returns `204` and deletes the account and account-owned data. All sessions become invalid; an active vehicle assignment is removed and the vehicle is cleared from the live map. Returns `401 INVALID_CREDENTIALS` for a wrong password, `404 USER_NOT_FOUND`, or `409 LAST_COMPANY_ADMIN` if the user must first promote another company admin. Shared companies/fleets remain when another admin exists. |

Refresh-token rotation preserves a fixed absolute family expiration (the configured refresh-token lifetime; 7 days by
default) instead of extending it forever. Protected requests validate that the access token's family still has an
active, unexpired refresh token; logout and password reset therefore revoke access on the next request. Long-lived SSE
streams recheck the session every 30 seconds and close after revocation.

Do not interpret a successful single-session logout as proof that the account has no active shift. Another session
may still own one. Explicit unlink can end the assignment from any authenticated session for that vendor;
`logout-all` revokes every session and ends the account's active shift.

Location history is eligible for purge 30 days after a shift ends; the daily cleanup job means records can remain for
roughly 31 days under normal operation. Sync events are user-scoped and deleted with the user; do not introduce an
event expiry until the client has a cursor-expiry/full-resync contract.

Password-reset email links use `/reset#token=...`. Read the token from the URL fragment and scrub it from the visible
URL before initializing the rest of the app; do not move it into the query string or logs.

## 5. Vendor company, fleet, and shift APIs

### 5.1 [VENDOR] Create a company

**`POST /api/v1/companies`**

Authentication: required; user role must be `VENDOR`. JSON request:

```json
{
  "name": "Example Mobile Bakery"
}
```

Company name follows the display-name rules: nonblank, at most 100 characters, no leading/trailing whitespace, no
`<`, `>`, `"`, `'`, `&`, or `;`, and no C0/C1 control characters (including NUL).

**Success:** `201 Created`:

```json
{
  "id": 123,
  "name": "Example Mobile Bakery",
  "inviteCode": "<8-character-code>"
}
```

The server generates an 8-character, case-sensitive Base64URL invite code. The creator is added as company `ADMIN`.
The response does not return a membership-role field; the client may infer `ADMIN` from the successful create action.
Show the invite code and offer copy/share. It is the company's join credential.

**Errors:** `400 VALIDATION_FAILED`; `401` unauthenticated; `403 FORBIDDEN` for a non-vendor account. Company
creation supports an optional `Idempotency-Key`.

Registration never creates this company automatically.

### 5.2 [VENDOR] Join a company

**`POST /api/v1/companies/join`**

Authentication: required; user role must be `VENDOR`. JSON request:

```json
{
  "inviteCode": "<case-sensitive invite code>"
}
```

The request rejects a blank code. Lookup is an exact match; case is significant. The client may remove surrounding
clipboard whitespace for usability but must not lowercase or otherwise rewrite the code.

**Success:** `200 OK` with a company response:

```json
{
  "id": 123,
  "name": "Example Mobile Bakery"
}
```

The joining user is added as `MEMBER`. The response has no membership-role field and redacts the invite code by
omitting `inviteCode`: its backend DTO value is the default `null`. Company creation and admin invite-code
regeneration still return the code. The frontend join response model must accept an absent field and default it to
`null`, not merely declare it nullable; see [response JSON conventions](#response-json-omitted-default-valued-fields).

**Errors:** `400 INVALID_INVITE_CODE`, `400 VALIDATION_FAILED` for a blank code, or `400 INVALID_IDEMPOTENCY_KEY`;
`409 ALREADY_MEMBER` or `409 REQUEST_IN_PROGRESS`; `422 IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD`; `401`
unauthenticated; `403 FORBIDDEN` for a non-vendor account.

For uncertain network retries, send an `Idempotency-Key` and reuse that key with the identical payload; a completed
retry replays the response and sets `X-Idempotency-Replayed: true`. Without the key (or if a new key is generated for
the retry), the endpoint may return `409 ALREADY_MEMBER`; refresh `GET /api/v1/companies` and reconcile before showing
failure.

`409 ALREADY_MEMBER` is returned as the generic `ErrorResponse` and contains no `companyId`. `GET /api/v1/companies`
returns company IDs and membership roles but not invite codes; `GET /companies/{id}/invite-code` is admin-only and
requires the company ID already be known. There is no current endpoint that resolves an invite code to an existing
membership. The one exception is an idempotency replay of the original successful join with the same key and payload
while its response is retained (24 hours): that replays the original `200` company response, including its ID. Do not
guess the target from company name or assume the vendor has only one membership. If automatic selection after an
ordinary `ALREADY_MEMBER` response is required, the API needs a new, explicit company-ID contract.

### 5.3 [VENDOR] List my companies and their vehicles

**List companies:** `GET /api/v1/companies`

Authentication: required; user role must be `VENDOR`. No request body.

**Success:** `200 OK`, an array ordered by membership join time, oldest first:

```json
[
  {
    "id": 123,
    "name": "Example Mobile Bakery",
    "membershipRole": "ADMIN"
  },
  {
    "id": 456,
    "name": "Fresh Market",
    "membershipRole": "MEMBER"
  }
]
```

Returns an empty array when the vendor has no company memberships. `membershipRole` is the caller's role in that
company, not the account's `BUYER`/`VENDOR` role. Invite codes are intentionally not included in the company list.
The create/regenerate responses show a new code. To retrieve the current code later without rotating it, an admin can
call **`GET /api/v1/companies/{id}/invite-code`**, which returns `200 OK` with `{"inviteCode":"<8-character-code>"}`.
The endpoint is admin-only and returns `Cache-Control: no-store`; a regular member cannot read the join credential.

**Errors:** `401` unauthenticated; `403 FORBIDDEN` for a non-vendor account.

**List vehicles for a known company:** `GET /api/v1/companies/{id}/vehicles`

Authentication: required; user role must be `VENDOR`; user must be a member of the specified company.

Returns an array of company-scoped vehicle response objects. Archived vehicles are omitted; a successfully loaded
company with no unarchived vehicles returns `[]`. Each item includes the vehicle's ID, company ID, label, license
plate, picture URL, explicit availability, the active driver's display name, and visibility-filtered contact/link
fields:

```json
{
  "id": 8,
  "companyId": 3,
  "label": "Bakery Van",
  "licensePlate": "ABC-123",
  "pictureUrl": "/vehicles/8/picture",
  "availability": "IN_USE",
  "currentDriverName": "Alex Vendor",
  "currentDriverPhoneNumber": null,
  "currentDriverWhatsAppLink": null,
  "currentDriverViberLink": null,
  "currentDriverMessengerLink": null
}
```

`availability` is `AVAILABLE` when the vehicle has no active assignment and `IN_USE` otherwise, including private
shifts. `currentDriverName` is null only when `availability` is `AVAILABLE`; it is returned for active drivers even
when all contact channels are private. Public phone and deep-link fields remain null unless the driver made each
channel visible. These status/name fields are only on this company-member-scoped fleet route, not on
`GET /api/v1/vehicles/{id}`. This is a snapshot, not a reservation: the link endpoint still rejects a vehicle claimed
since the read with `409 VEHICLE_ALREADY_ASSIGNED`.

**Errors:** `400 INVALID_COMPANY_ID`; `401` unauthenticated; `403 NOT_A_MEMBER` when the caller is not a member.

Use the `id` from `GET /api/v1/companies` to load a selected company's vehicles. The vehicle-list endpoint does not
return the current vendor's active assignment.

### 5.4 [VENDOR] Manage company membership and deletion

These are company-settings and ongoing-membership actions, not prerequisites for first-run onboarding. All require a
`VENDOR` account; company-level access is listed separately:

| Action | Endpoint | Company access | Success and important behavior |
|---|---|---|---|
| List members | `GET /api/v1/companies/{id}/members` | Any company member | `200` array of `{ "userId": 123, "name": "Alex Vendor", "role": "MEMBER" }`. Admin callers additionally receive a non-null `hasActiveShiftInCompany` boolean for every member; ordinary member responses omit that field. It includes display names but not email addresses or profile pictures. |
| Read current invite code | `GET /api/v1/companies/{id}/invite-code` | `ADMIN` | `200` with `{"inviteCode":"<8-character-code>"}`. Does not rotate the code; response is `no-store`. |
| Rename company | `PATCH /api/v1/companies/{id}`, `{"name":"New name"}` | `ADMIN` | `200` company response (`id`, `name`, `inviteCode`). Uses the company display-name validation. |
| Regenerate invite code | `POST /api/v1/companies/{id}/invite-code/regenerate` | `ADMIN` | `200` company response. The previous code stops working immediately. Optional `Idempotency-Key` replays the generated response on retry. |
| Promote member | `POST /api/v1/companies/{id}/members/{userId}/promote` | `ADMIN` | `200`, empty body; the target becomes `ADMIN`. |
| Demote admin | `POST /api/v1/companies/{id}/members/{userId}/demote` | `ADMIN` | `200`, empty body; rejected with `409 LAST_ADMIN` if this would leave no admins. |
| Remove member | `DELETE /api/v1/companies/{id}/members/{userId}` | `ADMIN` | `204`, empty body. Ends the target's active assignment if it is for a vehicle in this company. Cannot remove the last admin. |
| Leave company | `DELETE /api/v1/companies/{id}/members/me` | Any member, self only | `204`, empty body. Same active-assignment and last-admin behavior as member removal. |
| Delete company | `DELETE /api/v1/companies/{id}` | `ADMIN` | `204`, empty body. Ends active assignments, then hard-deletes the company. Its memberships and company-owned fleet/dependent records are removed by database cascades; company and membership delete sync events are recorded for every current member. |

Company and membership errors include `400 INVALID_COMPANY_ID`, `403 NOT_A_MEMBER` or `NOT_ADMIN`,
`404 TARGET_NOT_A_MEMBER` or `COMPANY_NOT_FOUND`, and `409 LAST_ADMIN`. `DELETE /companies/{id}` is destructive and has
no undo endpoint. Do not present it as leaving the company or as a reversible archive action.

### 5.5 [VENDOR + ADMIN] Add the first vehicle

**`POST /api/v1/companies/{id}/vehicles`**

Authentication: required; user role must be `VENDOR`; caller must be an `ADMIN` of that company. JSON request:

```json
{
  "label": "Bakery Van 1",
  "licensePlate": "ABC-123",
  "pictureUrl": null
}
```

| Field | Current rule |
|---|---|
| `label` | Required; follows the same display-name validation as `name`, including its 100-character limit and rejection of C0/C1 control characters. |
| `licensePlate` | Required, nonblank, maximum 20 characters. The API does not enforce a country-specific plate format; service trims the stored value. |
| `pictureUrl` | Optional nullable string. The create DTO does not validate it as a URL. Do not require a picture. |

**Success:** `201 Created` with a vehicle response. Core fields: `id`, `companyId`, `label`, `licensePlate`,
`pictureUrl`. Current-driver contact/link fields are also part of the DTO and will usually be null for a newly created
vehicle.

**Errors:** `400 VALIDATION_FAILED`; `400 INVALID_COMPANY_ID`; `401` unauthenticated; `403 NOT_A_MEMBER` or
`NOT_ADMIN`; `409 LICENSE_PLATE_TAKEN`.

Vehicle creation supports an optional `Idempotency-Key`. A company member cannot add a vehicle; only an admin can.

An optional vehicle-picture upload exists after vehicle creation at
`POST /api/v1/companies/{companyId}/vehicles/{id}/picture`. It is a separate multipart upload, has a stricter
10-per-minute limit, and is not required for vendor onboarding. Do not conflate this with a company picture or user
avatar; there is no company-picture or user-avatar onboarding route in this flow.

### 5.6 [VENDOR + COMPANY MEMBER] Start and end a shift

**Start/link:** `POST /api/v1/vehicles/{id}/link`

**End/unlink:** `POST /api/v1/vehicles/{id}/unlink`

Authentication: required; account role must be `VENDOR`. A link requires explicit consent and the caller's expected
current assignment ID in its JSON body:

```json
{"shareLocationWithCustomers": true, "expectedCurrentAssignmentId": 123}
```

Send `expectedCurrentAssignmentId: null` when no assignment is active; the field must be present. Otherwise use the ID
from `GET /api/v1/vehicles/assignments/me`. Send `shareLocationWithCustomers: false` only if a shift should not be
visible to buyers; such a shift can still submit private telemetry. Unlink has no request body.

To link, the user must be a member of the vehicle's company. The vehicle must exist and be unarchived. A company
`MEMBER` may start a shift in a company vehicle; admin is not required. The vehicle cannot be actively assigned to a
different vendor. The backend binds each new assignment to the server-issued login-token family that started it. A
second login session for the same account cannot reuse or replace the active assignment or submit its GPS. The current
assignment response includes `canSubmitTelemetry`; clients should disable GPS controls when it is false. A legacy
active assignment created before this binding was added is claimed atomically by the first valid telemetry session
after deployment, since the original session cannot be reconstructed from old rows.

**Link success:** `200 OK`:

```json
{
  "id": 456,
  "vehicleId": 123,
  "vendorUserId": 789,
  "sharesLocationWithCustomers": true
}
```

The consent flag is stored with that assignment and is not changed by a repeated link to the same active vehicle,
regardless of the retry's consent value or expected ID.
Both the link response and the non-null assignment in `GET /vehicles/assignments/me` serialize
`sharesLocationWithCustomers` when it is `true`; when it is `false`, the field is omitted. Client response DTOs must
default the field to `false`. This does not make the request's `shareLocationWithCustomers` field optional.

When replacing a different active assignment, the supplied ID must match the server's current assignment. If it does
not, or if another operation ends it before the replacement, the API returns `409 STALE_ASSIGNMENT` without ending or
creating an assignment. Link errors include `400 INVALID_BODY` for a missing/malformed body, `400 VALIDATION_FAILED`
for a non-positive expected ID, `400 INVALID_VEHICLE_ID`,
`403 FORBIDDEN` when not a company member, `404 VEHICLE_NOT_FOUND`, and
`409 VEHICLE_ALREADY_ASSIGNED`, `VEHICLE_ARCHIVED`, `STALE_ASSIGNMENT`, or `SHIFT_OWNED_BY_ANOTHER_SESSION`. Linking
the same vendor to the same already-active vehicle is an unchanged success only in the session that started it. If
that session is currently linked to another vehicle and the expected ID matches, this operation ends that prior
assignment and starts the new one.

**Unlink success:** `200 OK`, empty body. Any authenticated session for the same vendor may explicitly end the active
assignment to the specified vehicle, but that does not transfer it: a new link creates a new assignment owned by the
new session. `409 NOT_LINKED` means the vendor is not actively linked to that vehicle; the vendor may have no active
assignment or may be linked to a different vehicle. The route returns no current-assignment snapshot.

Unlink is vehicle-scoped, not a guarantee that the vendor has no active assignment when the response reaches the
client. After the unlink transaction commits, another device can start a new shift before the first device receives
the `200`. A separate login session cannot replace the still-active shift (`SHIFT_OWNED_BY_ANOTHER_SESSION`), but it
can link a new vehicle once that unlink has committed. The UI may transition to Shift Ready optimistically without
waiting, but should refresh `GET /api/v1/vehicles/assignments/me` in the background and restore any active assignment
it finds. Treat the refresh
as authoritative at the time it is read, not as a fence against later changes; subsequent links must still send
`expectedCurrentAssignmentId` and handle `409 STALE_ASSIGNMENT`. Other errors use the applicable vehicle/assignment
error code.

**Admin end:** `POST /api/v1/vehicles/{id}/assignments/end-active` lets an admin of that vehicle's company end the
current session for operational reasons. It has no body and returns `200 OK`, empty body. Errors include
`400 INVALID_VEHICLE_ID`, `403 NOT_ADMIN`, `404 VEHICLE_NOT_FOUND`, and `409 NO_ACTIVE_ASSIGNMENT`.

The link/unlink routes are not wrapped in the optional idempotency handler. The service makes a repeated link by the
same session to the same vendor/vehicle succeed, but a repeated unlink after the first success can return `NOT_LINKED`.
Switching to a new vehicle ends the old assignment and records both assignment changes for sync; the old vehicle is
removed from the live location hub after the transaction succeeds.

**Location:** the backend does not verify OS permission or prove that coordinates came from physical GPS hardware.
Telemetry is accepted only from the login session bound at shift start; another separately logged-in device cannot
submit a location for that assignment. The link body records only the vendor's explicit customer-sharing choice; it
is not proof of device permission. Request device permission when tracking begins, and handle denial according to
product policy. A client can link with sharing disabled, but its location is not published to buyers or used for buyer
proximity alerts.

### 5.7 [VENDOR] Restore the current shift

**`GET /api/v1/vehicles/assignments/me`**

Authentication: required; the caller must have the `VENDOR` account role. No request body. The backend scopes the
lookup to the authenticated user; the client cannot request another vendor's assignment.

**Success:** `200 OK` in both cases. If linked:

```json
{
  "activeAssignment": {
    "id": 17,
    "vehicleId": 8,
    "companyId": 3,
    "vehicleLabel": "Bakery Van",
    "licensePlate": "ABC-123",
    "sharesLocationWithCustomers": true,
    "canSubmitTelemetry": true
  }
}
```

If not linked:

```json
{
  "activeAssignment": null
}
```

Call this during vendor bootstrap after login/app restart, independently of `GET /api/v1/auth/me` and
`GET /api/v1/companies`. A successful `null` is the authoritative no-active-shift state; a failed request is an
unknown/unavailable state, not the same thing. `401` means missing/invalid authentication; `403 FORBIDDEN` means the
account is not a vendor.

For a private shift, `sharesLocationWithCustomers` is omitted and must default to `false` in the client DTO.
`canSubmitTelemetry` is always present, including when it is `false`; do not infer it from the sharing flag.

### 5.8 [SHARED] Read vehicle details and current-driver fields

**`GET /api/v1/vehicles/{id}`**

Authentication: required. It is intentionally **not** company-membership-scoped: any authenticated user with a
non-archived vehicle ID may fetch its details; the route does not check whether that vehicle is visible on the live
map. Driver contact fields still follow each channel's visibility setting. If the product requires stronger access
control, that needs a backend change. Archived vehicles are treated as not found.

The response is `200 OK` with `VehicleResponseDto`:

```json
{
  "id": 8,
  "companyId": 3,
  "label": "Bakery Van",
  "licensePlate": "ABC-123",
  "pictureUrl": "/vehicles/8/picture"
}
```

`pictureUrl` may be null, an external URL supplied when the vehicle was created/updated, or the backend's stable
`/vehicles/{id}/picture` value after upload. The storage object key is private and is not returned. Current-driver
contact fields are derived from the active assignment and the driver's per-channel visibility settings; absent/null
values mean there is no active driver or the driver has not made that channel available. Default-null contact fields
are omitted from this response, as in the example. The three `...Link` fields, when present, are already-built deep
links, not raw usernames or phone numbers.

**Backend-managed picture path resolution:** the returned `/vehicles/{id}/picture` value lacks the API version
prefix, while the actual registered route is **`GET /api/v1/vehicles/{id}/picture`**. This is a current backend
path mismatch, not an additional unversioned endpoint. For an uploaded picture, build the versioned request from the
known vehicle ID on the trusted backend origin and use the authenticated API/image client. Do not append the returned
leading-slash path directly to the host or assume an HTTP client's `/api/v1` base path will survive URL resolution.
External image URLs are a separate case: apply the client's allowed-scheme policy and never forward backend
authentication to an external image host.

This unscoped single-vehicle response does not include `availability` or `currentDriverName`. The company-scoped
`GET /api/v1/companies/{id}/vehicles` requires membership and returns the additional status and display-name fields
described above. Neither endpoint is paginated.

### 5.9 [VENDOR + ADMIN] Edit, archive, and manage vehicle pictures

**`PATCH /api/v1/companies/{companyId}/vehicles/{id}`**

The caller must be a vendor and an admin of the company. `licensePlate` is required on every PATCH request. `label`
cannot be changed through this endpoint; do not show an editable label field as if the backend supports it.

```json
{
  "licensePlate": "ABC-124",
  "pictureUrl": "https://images.example.test/van.jpg",
  "clearPictureUrl": false
}
```

Picture update rules:

- Omitting `pictureUrl`, or sending `pictureUrl: null`, leaves the current picture URL and stored object unchanged.
- A non-null `pictureUrl` replaces the URL. This endpoint does not fetch or validate the URL; if allowing external
  URLs in the UI, validate the scheme client-side and render it as an image URL, not executable markup.
- `clearPictureUrl: true` clears the current URL and removes a backend-managed picture object best-effort. It cannot
  be combined with a non-null `pictureUrl`.
- An uploaded picture still returns the stable `/vehicles/{id}/picture` value; fetch it through the versioned,
  authenticated route described in [section 5.8](#58-shared-read-vehicle-details-and-current-driver-fields).
  Uploads create a private versioned storage object and atomically switch the vehicle's private object-key pointer;
  that key never appears in API responses.

`PATCH` returns `200 OK` with `VehicleResponseDto`. Errors include `400 VALIDATION_FAILED`,
`400 INVALID_COMPANY_ID`, `400 INVALID_VEHICLE_ID`, `403 NOT_A_MEMBER`, `403 NOT_ADMIN`, `404 VEHICLE_NOT_FOUND`,
and `409 LICENSE_PLATE_TAKEN`. The route has no idempotency wrapper; refetch vehicle state after an uncertain network
result instead of assuming a replay response.

**`POST /api/v1/companies/{companyId}/vehicles/{id}/archive`**

Admin-only, no request body. Returns `204 No Content`; an already archived vehicle is a successful no-op. Archiving
ends its active assignment and removes it from normal vehicle/list reads. There is no unarchive or hard-delete
endpoint. Do not equate archive with permanently erasing vehicle history.

**Picture upload:** `POST /api/v1/companies/{companyId}/vehicles/{id}/picture`

This is a separate admin-only multipart upload. Send one file part under the `file` field; the backend rejects
multiple file parts but does not validate the part name. The route uses a 5 MiB request
limit, a 10/minute rate limit, and a 120-second request timeout. JPEG and PNG are accepted;
the backend re-encodes the decoded image as JPEG, caps the longest edge at 2048 pixels and the pixel budget at
16,000,000, and discards source metadata. **Production startup requires `CLAMAV_ENABLED=true`.** Outside production,
scanning can be disabled; the no-op scanner reports `Clean`, while sanitization and re-encoding still run. Infected,
corrupt, or invalid images return `400 INVALID_IMAGE`; scanner
unavailability or timeout fails closed with retryable `503 VIRUS_SCANNER_UNAVAILABLE`.

Success is `200 OK` with the updated `VehicleResponseDto`. `GET /api/v1/vehicles/{id}/picture` returns the bytes as
`image/jpeg` to any authenticated user, without checking company membership, account role, or location-sharing
consent. This is the selected open-marketplace access policy, not a private-company picture contract. It returns
not-found for an archived vehicle, an unlinked/external URL, or a missing stored object. The stable URL does not
expose a storage key. The upload route is not idempotency-keyed; a retry can create another private version and sync
event, although only one picture pointer remains active.

### 5.10 [VENDOR] Send GPS telemetry

**`POST /api/v1/vehicle-tracking/telemetry`**

Vendor-only; requires a current active vehicle assignment. Request:

```json
{
  "points": [
    {
      "latitude": 47.4979,
      "longitude": 19.0402,
      "recordedAt": "<ISO-8601 instant>"
    }
  ]
}
```

The batch must contain 1–100 points. Coordinates must be within latitude `[-90, 90]` and longitude `[-180, 180]`;
`recordedAt` must parse as an ISO-8601 instant. The client does **not** send `vehicleId`, `vendorUserId`, or
`assignmentId`: the backend derives all of them from the authenticated vendor's current assignment. The body limit is
256 KiB and the request timeout is 30 seconds.

**Success:** `202 Accepted`, empty body. **The response has no per-point accepted/dropped counts.** The service drops
points recorded before the shift start or rejected by movement plausibility. The plausibility rule rejects implied
speeds over 200 km/h. It uses increasing event times when valid, otherwise server receipt times; the 0.5 km jitter
limit applies only when the resulting elapsed time is non-positive. Future event times are normalized for movement
checks without changing the submitted `recordedAt`. A point with no previous known vehicle location has no movement
comparison.

Points that survive those filters receive an assignment sequence and are staged in the PostgreSQL
`vehicle_location_history_outbox` in the same transaction before the response. A background worker claims due rows
with `SKIP LOCKED`, writes them to `vehicle_locations`, and removes processed staging rows in the same transaction.
If a process stops mid-batch, its transaction rolls back and the staged points remain available to another worker.
Transient database failures are retried; permanent row/constraint failures remain marked in the outbox and are not
reported to the client. A `202` does not reveal how many points survived filtering or reached the history table.

Live-map publication and proximity evaluation are separate post-commit, best-effort paths; the in-memory live hub is
volatile and rebuilt from persisted state after restart. A client can miss live events while disconnected, and there
is no vendor-facing location-history read endpoint. History becomes eligible for purge 30 days after the assignment
ends; the daily cleanup job means records can remain for roughly 31 days under normal operation. Do not present every
submitted point as visible or durably stored solely from a `202`.

**Errors:** `400 VALIDATION_FAILED` for malformed/empty/oversized point lists or invalid coordinates/timestamps;
`401` for missing/invalid authentication; `403 FORBIDDEN` for a non-vendor role; `409 NOT_LINKED_TO_VEHICLE` if the
vendor has no active assignment; `409 SHIFT_OWNED_BY_ANOTHER_SESSION` if the active assignment belongs to another
login session for the same account.

**Buyer-only live vehicle feed (not a vendor API): `GET /api/v1/vehicle-tracking/live`**

Buyer-only; vendors and other roles are forbidden. The only supported query is `scope=nearby`, which requires valid `lat` and
`lon`; `radiusKm` defaults to 5 and must be greater than 0 and no more than 25. `scope=all` is an explicit
request that is rejected; there is no nationwide feed. Only shifts whose vendor consented to customer sharing are
returned. The center and radius are client-supplied viewport values; the backend does not bind them to the buyer's
device location, company membership, or a configured service area. The selected policy is open marketplace discovery:
buyers may choose any valid nearby viewport, while the backend enforces the radius cap and vendor-sharing consent.
H3 cells select candidates; the server applies a final geographic-distance check against `radiusKm`.

On connection, the server sends a `snapshot` event and then `updates` events. Both carry the same batch shape:

```json
{
  "positions": [
    {"vehicleId": 8, "latitude": 47.4979, "longitude": 19.0402, "recordedAt": "<ISO-8601 instant>"}
  ],
  "offlineVehicleIds": []
}
```

Initialize the visible map from `snapshot.positions`. For each `updates` event, apply the new `positions` and remove
every vehicle listed in `offlineVehicleIds`; there are no separate `location` or `offline` event types. A vehicle is
removed when it leaves the requested radius, its position becomes stale after five minutes without accepted telemetry,
or its shift/assignment ends.

| SSE event | Data | Client behavior |
|---|---|---|
| `snapshot` | Batch with current `positions` and an empty `offlineVehicleIds` list | Replace/initialize the visible map. |
| `updates` | Batch with `positions` and/or `offlineVehicleIds` | Upsert positions and remove listed vehicle IDs. |
| `reconnect` | Empty | Reopen with a refreshed access token and apply the new snapshot. |
| `error` | `ErrorResponse` with `INVALID_REQUEST` | Show/recover from invalid viewport query; the stream ends. |

Events are conflated per vehicle for slow subscribers: intermediate locations may be skipped, but the latest
location or `offline` state is preserved. A reconnect starts with a fresh live snapshot; this stream is not history.

The stream heartbeats every 30 seconds and warns roughly 60 seconds before access-token expiry. This is a live-map
feed, not a private “my vehicle only” stream; there is no vehicle-specific SSE subscription path. A background reaper
checks every 15 minutes and ends an active assignment after 12 hours without accepted telemetry, which starts the
30-day location-history purge clock.

### 5.11 [VENDOR] Receive buyer pings

Vendors do not create pings; the buyer calls `POST /api/v1/vehicles/{id}/ping`. The vendor's live notification
stream is **`GET /api/v1/vehicle-tracking/pings/live`**, vendor-only, authenticated, with no request body or
catch-up snapshot.

**Buyer send endpoint:** `POST /api/v1/vehicles/{id}/ping` requires an authenticated `BUYER` account. The request
contains the buyer client's coordinates:

```json
{
  "latitude": 47.4979,
  "longitude": 19.0402
}
```

Coordinates must be within latitude `[-90, 90]` and longitude `[-180, 180]`. They are client-supplied; the backend
does not verify that they match the device's actual location. The exact point is immediately coarsened to an H3 cell
center for notification delivery and is never persisted. Success is `202 Accepted`, meaning the ping was recorded;
the current wire body is the JSON empty string (`""`), not a zero-byte body or an object. SSE and push delivery are
best-effort. The target vehicle must exist, be unarchived, and have an
active assignment. The cooldown is five minutes per buyer/vehicle; another request during it returns
`429 COOLDOWN_ACTIVE`.

Other errors include `400 INVALID_VEHICLE_ID` or `VALIDATION_FAILED`, `401` unauthenticated, `403 FORBIDDEN` for a
non-buyer account, `404 VEHICLE_NOT_FOUND`, and `409 VEHICLE_NOT_ACTIVE`. This route supports an optional
`Idempotency-Key`; include the buyer, vehicle, and request body in the key's logical request scope and reuse it only
for an identical retry.

| Delivery | Payload | Important behavior |
|---|---|---|
| SSE `ping` event | `vehicleId`, ISO `sentAt`, approximate `latitude`/`longitude` | Delivered only while the vendor is subscribed to the in-memory stream. It contains no buyer ID or name. |
| FCM data message | String fields `type=PING`, `vehicleId`, `sentAt`, `latitude`, `longitude` | Data-only; the client builds display text and notification UI. No title/body copy is sent by the backend. |
| FCM sync wake-up | String fields `type=SYNC_CHANGED`, `eventId` | Silent, normal-priority, and collapsible; the client pulls `/sync`. It contains no entity details. |

The driver sees an area a few hundred meters wide, not the buyer's exact point. Pings are not available through a
vendor history or acknowledgement endpoint; do not promise a catch-up list after reconnect. The ping write is
committed before best-effort SSE/push delivery, so `202 Accepted` means the ping was recorded, not that a device
displayed it.

### 5.12 [SHARED] Register a device for push

**`POST /api/v1/device-installations`** is available to any authenticated role and has no vendor-role guard:

```json
{
  "installationId": "<Firebase Installation ID>",
  "platform": "ANDROID"
}
```

`platform` must be exactly `ANDROID` or `IOS`; `installationId` must be nonblank and at most 4096 characters. Success
is `200 OK` with only `{ "id": 1, "platform": "ANDROID" }`; the response does not return the installation ID.
Registration upserts by Firebase Installation ID and associates that installation with the currently authenticated
user. If the same installation signs into a different account and re-registers, its owner moves to the new account.

**`DELETE /api/v1/device-installations/{installationId}`** unregisters only that ID for the current authenticated
user and returns `204 No Content`; an ID not owned by that user returns `404 NOT_FOUND`. There is no list-devices
endpoint. Keep the Firebase Installation ID locally so the same device can be unregistered on logout.

The backend sends Firebase Installation ID (FID)-targeted data messages, not the deprecated FCM registration-token
format. Push is deployment-configured; even a successful backend write does not guarantee delivery. Keep the vendor
SSE stream as the foreground delivery path and treat push as best-effort background delivery.

### 5.13 [SHARED] Synchronize user changes across devices

**`GET /api/v1/sync?since={cursor}&limit={limit}`** is user-scoped and requires authentication. `since` defaults to
`0`; `limit` defaults to 200 and is clamped to 1–500. Response:

```json
{
  "events": [
    {
      "id": 51,
      "entityType": "VEHICLE_ASSIGNMENT",
      "entityId": 17,
      "operation": "UPSERT",
      "occurredAt": "<ISO-8601 instant>"
    }
  ],
  "nextCursor": 51
}
```

Events are cursor hints, not entity snapshots. Apply/reconcile affected local state by refetching authoritative
company, fleet, assignment, favorite, or saved-location data as appropriate, then persist `nextCursor` only after the
page is applied. An empty page leaves the cursor unchanged.

Vendor-relevant entity types are `COMPANY`, `COMPANY_MEMBERSHIP`, `VEHICLE`, and `VEHICLE_ASSIGNMENT`. Other
user-facing changes include `COMPANY_FAVORITE` (keyed by company ID), `USER_SAVED_LOCATION` (keyed by saved-location
ID), and `USER_PROFILE` (keyed by the caller's user ID, private to that account's devices). Contact edits and email
verification changes emit `USER_PROFILE`; no contact value is included. Operations are `UPSERT` and `DELETE`. GPS
telemetry, device installation changes, and buyer pings are not sync entities.

Recipient scope is intentionally narrow. Company-name and shared-vehicle changes go to the current members of that
company. Assignment changes go to those members plus the affected vendor when they are no longer a member. Membership
join, role, removal, and leave changes go to the relevant current members and the affected user. Invite-code changes
go only to company admins. Company deletion also tombstones the company and membership for every current member,
assignment history for its owners, and favorites for their owners. No sync event contains a location or contact value.

**`GET /api/v1/sync/live`** sends `changed` events whose SSE `id` and `data` are the same event ID, plus `reconnect`
before token expiry. Treat every transport message only as a signal to call `/sync` from the last cursor; do not
treat it as the full change record. Send `X-Device-Id` with a stable client-generated ID if using own-device hint
filtering. Vendor mutation services do not pass an origin device ID to `SyncService`, so those changes cannot be
suppressed by device ID. Treat hint IDs as cursor watermarks, deduplicate identical IDs across transports, and
coalesce concurrent or pending client pulls by the saved cursor.

**`GET /api/v1/sync/pubnub-access`** is available to any authenticated account. When PubNub is enabled, it returns
short-lived credentials scoped to the caller's private sync channel:

```json
{
  "subscribeKey": "<public-subscribe-key>",
  "userId": "<current-session-family-id>",
  "channel": "sync-<opaque-channel>",
  "token": "<short-lived-read-only-token>",
  "ttlMinutes": 15
}
```

The actual TTL is at most 15 minutes and is capped by the remaining access-session validity. The returned `userId` is
the PubNub identity bound to the current token family, not the account's numeric user ID. Never log or persist the
token; the PubNub secret key is backend-only. A missing/disabled PubNub configuration or token-issuance failure
returns `503` (`DISABLED` or `TOKEN_UNAVAILABLE`); an expired/revoked access session returns `401`. Enable PubNub
Access Manager v3 for the keyset.

When enabled, PubNub publishes `type=SYNC_CHANGED` to a user-scoped channel. FCM sends silent wake-ups to registered
device installations. For each `recordChanges` batch, external transports receive one hint per recipient and target,
carrying that recipient's highest durable event ID in the batch. The cursor log retains every entity change. Delivery
jobs are inserted atomically with the sync rows and claimed by workers across Ktor instances.
Delivery is at-least-once: a process crash after provider acceptance can still cause a duplicate. SSE remains the
local foreground stream on every Ktor instance. A client should use one foreground realtime stream (SSE or PubNub),
not both solely for the same hints; FCM is the best-effort background wake-up. After any hint, reconnect, or app
resume, pull `/sync` using the saved cursor. Hints contain no entity details and never replace the durable sync log.

### 5.14 [SHARED] Manage company favorites

These endpoints require authentication but do not require a particular account role. Both buyers and vendors can
favorite companies; the API does not provide vehicle-level favorites.

- **List:** `GET /api/v1/favorites` returns `200 OK` with the caller's favorites as an array such as
  `[{"companyId":123}]`; no favorites is an empty array. It does not include company names or vehicle data.
- **Favorite:** `POST /api/v1/companies/{id}/favorite` returns `204 No Content`. Favoriting an already-favorited
  company is a successful no-op.
- **Unfavorite:** `DELETE /api/v1/companies/{id}/favorite` returns `204 No Content`, including when the company was
  not already favorited. Removing a favorite also clears that user's proximity-notification state for the company.

An invalid company ID returns `400 INVALID_COMPANY_ID`; a missing company returns `404 COMPANY_NOT_FOUND`; missing
authentication returns `401`. These mutations do not use the idempotency-key handler, but repeated requests are
safe. Actual changes emit `COMPANY_FAVORITE` sync events keyed by company ID.

### 5.15 [SHARED] Manage saved locations

These user-owned endpoints require authentication but do not require a particular account role.
`POST /api/v1/saved-locations` creates one location:

```json
{
  "label": "Home",
  "latitude": 47.4979,
  "longitude": 19.0402,
  "radiusKm": 5.0
}
```

The label follows the same display-name rules as the registration name in [section 4.1](#41-shared-register),
including its 100-character limit and rejection of control characters. Latitude and longitude must be within
`[-90, 90]` and `[-180, 180]`; `radiusKm` must be between 0.1 and 50 km inclusive.
Invalid request fields return `400 VALIDATION_FAILED`; missing authentication returns `401`. `201 Created` returns the
saved-location object, including its generated `id`, for example:

```json
{
  "id": 17,
  "label": "Home",
  "latitude": 47.4979,
  "longitude": 19.0402,
  "radiusKm": 5.0
}
```

Creation supports an optional `Idempotency-Key`.

`GET /api/v1/saved-locations` returns `200 OK` with only the caller's saved locations in the same response shape;
no saved locations is an empty array.
`DELETE /api/v1/saved-locations/{id}` returns `204 No Content`; an invalid ID returns
`400 INVALID_SAVED_LOCATION_ID`, and a nonexistent or another user's ID returns `404 NOT_FOUND`. There is no
saved-location update endpoint. Create/delete operations emit `USER_SAVED_LOCATION` sync events keyed by location ID.

On telemetry from a customer-sharing-consented assignment, these favorites and saved radii drive best-effort
proximity pushes when a vehicle enters a watched radius. The FCM data message includes string fields
`type=PROXIMITY_ALERT`, `companyId`, `vehicleId`, and `savedLocationId`. There is no alert
history or acknowledgement endpoint. Only buyer accounts are proximity-alert recipients; vendor accounts may use
the shared favorite and saved-location endpoints, but their saved locations do not produce proximity alerts.

## 6. UI states, errors, and recovery

### Shared account states

- Registration form loading, validation errors, duplicate-email error, network timeout, and safe retry.
- “Check your email” after account creation. Explain that registration did not sign the user in.
- Verification result states for API clients. Browser navigation redirects do not communicate whether verification
  succeeded; do not infer success or failure unless the flow adds a client-visible result.
- Sign-in loading, invalid credentials / locked account (`401 INVALID_CREDENTIALS`), and rate limiting (`429 RATE_LIMITED`)
  authentication throttling (`429 RATE_LIMITED`).
- Resend path that reflects the current authentication constraint: user must sign in first; resend may send a new email
  and invalidates the previous link.
- Contact preferences: empty optional state; independent value/visibility for each channel; invalid values; save
  success; confirmation that hidden values are not shared.
- Favorites and saved locations: load empty states distinctly from failures; favorites return company IDs only;
  saved locations can be created or deleted but not edited.
- Vendor bootstrap loads profile/verification/contact state from `GET /api/v1/auth/me`, memberships from
  `GET /api/v1/companies`, and current shift from `GET /api/v1/vehicles/assignments/me`.
- Password reset/recovery from the sign-in entry point.

### Vendor states

- No company membership, join/create/defer actions.
- Invite code input, paste behavior, invalid code, already a member, loading, and unknown result after network timeout.
- Newly created company confirmation with invite code copy/share action.
- Member versus admin state; only admins can create a vehicle/manage the fleet.
- Empty company list or vehicle list versus failed/unavailable list (do not conflate).
- Vehicle form errors and duplicate plate.
- Shift start success, vehicle already assigned, vehicle unavailable/archived, permission denied, and end-shift
  confirmation.
- Multiple-company selection and the one global active shift. Linking a different vehicle ends the previous
  assignment; make that switch explicit and refresh assignment state after the result.
- Vehicle details/edit/archive: no label-edit action, photo upload/clear/failure states, and no active-vehicle
  history screen unless supplied by another source.
- Location permission states, no active shift, telemetry queue/sending, `202 Accepted`, and a local GPS preview.
  Vendor stream reconnection applies to pings/sync, not the buyer-only live-map feed.
- Buyer pings received over SSE or push; a reconnect cannot restore missed pings from backend history.
- Push permission/availability and vendor-ping handling, including Firebase installation registration and
  unregistration.
- Multi-device refresh: process sync hints, pull pages by cursor, and reconcile from company/fleet/assignment reads.
- Shared favorite/saved-location changes are included in sync hints; refetch their authoritative list endpoints because
  sync events do not contain entity snapshots.
- Bootstrap loads memberships with `GET /api/v1/companies` and the active shift with
  `GET /api/v1/vehicles/assignments/me`; `activeAssignment: null` means no active shift only after a successful read.

Use `details` from `VALIDATION_FAILED` for inline field feedback where possible. Use machine-readable `error` codes for
service state. Never show raw exception text or assume every `4xx` contains the same JSON shape.

## 7. Backend gaps and recommended follow-ups

### Backend disposition for `docs/vendor-gap-assessment.md` (2026-11-24)

These statuses describe backend source and test coverage; they do not imply that the frontend consumer is implemented.

- **P1 stale assignment replacement — implemented.** Link requires `expectedCurrentAssignmentId` (including explicit
  `null`), returns `409 STALE_ASSIGNMENT` on stale state, and preserves the previous assignment if claiming the new
  vehicle loses a race. The existing one-step switch remains available to the session that started the shift; whether
  the UI should require an explicit end first remains a product decision. Code: `LinkVehicleRequestDto.kt`,
  `VehicleAssignmentLinker.kt`, `VehicleAssignmentRoutes.kt`. Tests: `VehicleAssignmentRoutesTest.kt`,
  `VehicleAssignmentServiceRealDatabaseTest.kt`, `VehicleAssignmentArchiveRaceRealDatabaseTest.kt`.
- **P1 contact visibility defaults — implemented.** Omitted visibility flags default to `false`; this endpoint remains
  a full replacement, so clients should send every contact value and flag. Code: `UpdateContactInfoRequestDto.kt`.
  Tests: `ContactInfoRouteTest.kt`, `UserServiceContactInfoTest.kt`.
- **P1 admin force-end — already implemented and verified.** The route requires a vendor account and company admin
  membership, ends the active assignment, removes its live location after commit, and records the assignment sync
  change. Code: `VehicleAssignmentRoutes.kt`, `VehicleAssignmentServiceI.kt`. Tests:
  `VehicleAssignmentRoutesTest.kt`, `VehicleAssignmentServiceRealDatabaseTest.kt`.
- **P1 remote vendor sync events — implemented.** Company, membership, vehicle, assignment, and private profile
  changes emit user-scoped cursor events; external hints remain wake-ups, not entity snapshots. Code:
  `CompanyServiceI.kt`, `VehicleServiceI.kt`, `VehicleAssignmentServiceI.kt`, `SyncServiceI.kt`, `UserServiceI.kt`.
  Tests: `SyncFanOutStressRealDatabaseTest.kt`, `CompanyAssignmentSyncRealDatabaseTest.kt`,
  `UserProfileSyncRealDatabaseTest.kt`, `PostgresNotifyListenerTest.kt`.
- **P2 OpenAPI reconciliation — implemented.** The checked-in `openapi/documentation.json` now includes the registered
  delete-account route and current contact/assignment DTO fields. The JSON was syntax-validated; route wiring is
  covered by `RoutingWiringTest.kt`.
- **Product decisions — blocked/product decision.** The account still has one `BUYER` or `VENDOR` role; there is no
  add-role/switch-role API. The shift end-first versus one-step-switch preference and the other items below remain
  unchanged. Pings were excluded from this backend handoff.

These remaining items are backend limitations, not implemented API contracts. Mark screens that depend on them and
avoid fabricating successful states.

### Gaps that block account/profile editing

1. **No display-name, email, or role edit API.** Contact channels and visibility are editable through
   `PATCH /api/v1/users/me/contact-info` (§4.5), but display name, email, and account role are not. Email change should
   define a new verification flow; role switching requires a product/API contract first.

### Gaps that block email onboarding

1. **Verification is not a login gate.** Login does not check `isEmailVerified`; an unverified user receives tokens.
   Decide whether verification is mandatory or only a reminder. A hard gate requires backend enforcement on login
   and/or protected routes plus a clear client-visible error/status.
2. **Resend requires an authenticated user.** There is no unauthenticated resend route for someone who cannot sign in.
   The supported flow is to sign in while unverified, then call resend. If the product wants resend from the
   check-email screen, add an unauthenticated, anti-enumeration-safe contract.
3. **Email delivery is not confirmed by the API response.** Registration can return `201` and resend can return `200`
   even when the email provider failed. The UI needs retry/recovery copy; backend needs an observable delivery or
   retry strategy if the design promises delivery.
4. **No app-facing verification result screen.** Browser navigation redirects to the app root with a token-free
   URL; JSON callers still receive the API result. Add a designed success/error screen if users need explicit
   confirmation before signing in.

### Constraints for vendor home and shift restoration

1. **Current-assignment refresh policy.** Read `GET /api/v1/vehicles/assignments/me` on login/resume and after
   ambiguous link/unlink outcomes. A successful `activeAssignment: null`
   means no active shift; a failed request must remain an unavailable state.
2. **OS location permission is not backend-verified.** The link API records buyer-sharing consent but does not check
   platform permission; a client can start an unshared shift by sending `shareLocationWithCustomers: false`.
3. **Switch policy remains a product choice; stale replacements are guarded.** The client must read the current
   assignment and pass its ID (or explicit `null`) when linking a different vehicle. A stale ID returns
   `409 STALE_ASSIGNMENT`; refresh before retrying. This concurrency guard does not change the product decision about
   allowing a one-step switch versus requiring an explicit unlink first.

### Company management and multi-device edge cases

1. **Member list intentionally omits private contact details.** `GET /api/v1/companies/{id}/members` returns `userId`,
   `name`, and role, but not email or profile pictures. Admins also receive `hasActiveShiftInCompany`, true only for
   an active assignment to a vehicle in the requested company; ordinary members do not receive that field. Removing
   or leaving a company still ends the member's active assignment server-side.
2. **Sync events remain hints, not a replacement for refresh.** Company deletion records company and membership
   delete events for each current member. `GET /api/v1/companies` remains authoritative when refreshing membership
   state; do not treat an event stream as a full entity snapshot.

### Shared favorites, saved locations, and alerts

1. **Favorite lists contain IDs only.** `GET /api/v1/favorites` returns company IDs without names, and there is no
   company-detail-by-ID endpoint. Do not promise that this route alone can populate favorite-company names.
2. **Saved locations cannot be edited through the API.** The supported operations are create, list, and delete.
3. **Proximity pushes have no inbox API.** A push attempt is best-effort; clients cannot fetch or acknowledge missed
   proximity alerts from the backend.

### Vendor fleet, media, tracking, and notification gaps

1. **Company discovery is invite-code-only.** There is no public company search, join request/approval flow, or
   company detail-by-ID endpoint. The supported discovery path is a code received from an admin.
2. **Vehicle management is intentionally limited.** Vehicles can be created, updated by plate/picture URL, and
   archived. There is no label-update field, hard-delete endpoint, unarchive endpoint, or vendor shift-history
   endpoint.
3. **Archived vehicle pictures are retained.** Archiving ends the active assignment and hides the vehicle from
   normal reads, but it does not delete the private picture object or clear `pictureStorageKey`. If product policy
   requires erasing pictures on archive, that needs an explicit backend change.
4. **Picture URL resolution needs separate backend and external handling.** Uploaded pictures return the legacy
   `/vehicles/{id}/picture` value, but must be fetched through authenticated `/api/v1/vehicles/{id}/picture`; there
   is no unversioned picture endpoint. External picture URLs are not validated or fetched by the backend: apply the
   client's allowed-scheme/display policy without forwarding backend authentication to the external host. The backend
   picture GET route only serves the backend-managed uploaded image.
5. **Picture upload is not request-idempotent.** Repeating the upload can write a new storage version and emit another
   vehicle sync upsert; the backend still exposes only one current picture pointer. Avoid retrying uncertain uploads
   automatically without first reconciling the vehicle response.
6. **Telemetry has no vendor live/history-read API.** The vendor can submit batches and preview local GPS data, but
   cannot subscribe to the buyer-only live-map feed or fetch persisted location history through these routes. The
   telemetry response has no per-point accepted/dropped report.
7. **Buyer pings have no history/acknowledgement route.** SSE is transient and push delivery is best-effort. The
   client should not promise a complete notification inbox until a durable notification API exists.
8. **Push delivery is deployment-configured.** FCM delivery depends on deployment credentials and is not guaranteed
   by the API response.
9. **Own-device sync-hint suppression is limited.** `/sync/live` reads `X-Device-Id`, but vendor mutations do not pass
   an origin device ID to `SyncService`. Treat `changed` hints as possibly including the current device and deduplicate
   by cursor/event ID.

### Privacy and deployment constraints

1. **Live-map privacy scope.** Open buyer discovery is intentional. The backend permits any authenticated `BUYER` to
   request `scope=nearby` around a client-supplied valid center, subject to the 25 km per-query cap and vendor-sharing
   consent; it does not bind the center to device location or company membership.
2. **Vehicle-picture visibility.** Any authenticated account may fetch a non-archived vehicle's backend-managed
   picture, without a company-membership or location-sharing check. This is the selected public-marketplace policy.
3. **Production virus scanning.** Production startup requires `CLAMAV_ENABLED=true`. Deploy a reachable ClamAV daemon;
   scanner outage/timeout fails closed with `503 VIRUS_SCANNER_UNAVAILABLE`, while infected or invalid images return
   `400 INVALID_IMAGE`. Sanitization/re-encoding remains an additional control.

### Product decision: one role or multiple modes

The backend accepts one `role` at signup, stores one enum (`BUYER` or `VENDOR`), and puts that role in the
access token. There is no add-role or switch-role route. If a single person must use both product modes, the backend
needs a multi-role/account-mode design and revised authorization claims/guards. Until that is implemented, vendor
signup cannot later become buyer mode through the API and vice versa.

## 8. Acceptance criteria for the UI handoff

- The brief is implemented as a vendor-first flow, with shared account/auth/profile pieces clearly distinguished from
  vendor-only company and shift actions.
- Signup sends exactly one supported role; vendor intent sends `VENDOR`.
- Initial registration does not require company, vehicle, contact, profile image, or location permission.
- A registration `201` is never treated as login; verification is not assumed to be enforced by login.
- Verification/resend screens account for the API returning no auth tokens on registration/verification and requiring
  login before resend.
- Verification state is refreshed through authenticated `GET /api/v1/auth/me`; there is no unauthenticated status
  read. Single-session logout does not clear a shift owned by another login session.
- The UI does not call resend as a status check and does not claim delivery is confirmed by a `200`.
- Contact preferences remain optional and explicit; the full eight-field replacement payload is sent with visibility
  booleans explicitly set.
- Vendor can create, join, or defer company setup; create means admin, join means member.
- `GET /api/v1/companies` restores all company memberships and membership roles; an empty response is distinct from a
  failed request.
- Vendor bootstrap also calls `GET /api/v1/vehicles/assignments/me`; `activeAssignment: null` means no active shift only
  after a successful response.
- Only a company admin is offered vehicle creation; a member may use a company vehicle if allowed by membership.
- A company member, not only an admin, may start their own shift in a company vehicle; only admins may force-end a
  vehicle's active assignment or archive the vehicle.
- Vehicle detail/list responses include only visibility-approved driver contact fields and prebuilt links; the client
  does not infer a driver's phone or username from membership data.
- Response DTOs accept omitted default-valued fields: join `inviteCode` and single-vehicle driver contacts default to
  `null`, and assignment `sharesLocationWithCustomers` defaults to `false`. Required fields such as `activeAssignment`
  and `canSubmitTelemetry` are not inferred from missing data or request failures.
- Backend-managed pictures are fetched through authenticated `/api/v1/vehicles/{id}/picture`, not by appending the
  returned legacy path to the host. External image requests never receive backend authentication. A plate-only update
  preserves the picture; only `clearPictureUrl: true` clears it. The private storage key is never part of a response.
- Picture upload sends exactly one multipart `file` part and handles the 5 MiB limit, scanner/sanitizer failures,
  and storage failures. It does not show success based on a client-side file write.
- A vehicle switch reconciles the previous and new active assignment; refresh
  `/vehicles/assignments/me` after a successful link/unlink or any uncertain result.
- Telemetry requests contain only `latitude`, `longitude`, and ISO `recordedAt`; vehicle/assignment identity is
  server-derived from the active shift. Points surviving filters are staged durably before `202`, but there is no
  per-point outcome and live publication is best-effort; do not claim every submitted point was stored or displayed.
- A vendor tracking preview uses local GPS data; the vendor client never subscribes to the buyer-only
  `/vehicle-tracking/live` feed.
- Vendor ping UI supports foreground SSE and optional FCM data messages; it does not assume the backend can replay
  pings missed while disconnected.
- Company admins can read the current invite code with `GET /api/v1/companies/{id}/invite-code`; members and other
  vendors cannot. The response is not cacheable and reading it does not rotate it.
- Device registration uses the Firebase Installation ID and exact platform enum; `X-Device-Id` is a separate optional
  header used by sync-live handling.
- Sync SSE `changed` is treated as a hint to page `/sync`; the client persists the cursor only after applying the
  page and refreshes authoritative company/fleet/assignment/favorite/saved-location endpoints as needed.
- Joining by invite code preserves case; create-company shows the returned invite code.
- A joined member's response omits `inviteCode`, which the client defaults to `null`; invite-code management remains
  admin-only.
- Company-join retries reuse the same `Idempotency-Key` and payload; without the key, a duplicate can return
  `409 ALREADY_MEMBER`, which must be reconciled against the company list.
- Company settings distinguish admins from members. Member-list rows contain user IDs, names, and roles, not email
  addresses or profile pictures.
- The last admin cannot be demoted, removed, or leave while the company remains; removal/leave ends that user's active
  assignment in the company. Company deletion ends all company assignments and is presented as destructive.
- Current invite-code retrieval is admin-only; create/regenerate actions show the code, while the company list and
  member responses do not.
- Device location is requested at first shift start, not registration; denied-permission behavior follows an explicit
  product decision.
- Empty state is shown only when supported by a successful read in the current known company context. Missing
  bootstrap data is not presented as “no company” or “no shift.”
- Any screen depending on a backend gap above is either marked as blocked/deferred or paired with a backend requirement.

## 9. Backend source of truth

Treat the backend code and tests as authoritative over this brief. Check the route registration, request/response DTOs,
validation, service behavior, configuration, and matching tests when an API detail is unclear:

- `src/main/kotlin/Routing.kt`
- `src/main/kotlin/core/modules/Modules.kt`
- `src/main/kotlin/core/modules/plugin/SwaggerConfig.kt`
- `src/main/resources/openapi/documentation.json`
- `src/main/kotlin/core/routing/ApiVersion.kt`
- `src/main/kotlin/core/modules/plugin/RateLimitConfig.kt`
- `src/main/kotlin/core/modules/plugin/BodyLimit.kt`
- `src/main/kotlin/core/modules/plugin/RequestTimeoutConfig.kt`
- `src/main/kotlin/core/modules/plugin/SseConventions.kt`
- `src/main/kotlin/core/modules/plugin/DefaultHeadersConfig.kt`
- `src/main/kotlin/core/modules/plugin/RouteBuilders.kt`
- `src/main/kotlin/core/modules/plugin/ContentNegotiationConfig.kt`
- `src/main/kotlin/core/modules/AppConfig.kt`
- `src/main/resources/application.conf`
- `src/main/kotlin/core/di/DependencyInjection.kt`
- `src/main/kotlin/core/data/security/ClamAvVirusScanner.kt`
- `src/main/kotlin/core/data/security/NoOpVirusScanner.kt`
- `src/main/kotlin/feature/vehicleTracking/service/InMemoryVehicleLocationHub.kt`
- `src/main/kotlin/feature/vehicleTracking/service/H3CellIndexer.kt`
- `src/main/kotlin/feature/vehicleTracking/service/VehicleLocationHistoryOutboxWorker.kt`
- `src/main/kotlin/feature/vehicleTracking/service/VehicleLocationRetentionPurger.kt`
- `src/main/kotlin/feature/vehicleTracking/data/repository/VehicleLocationRepositoryI.kt`
- `src/main/kotlin/feature/vehicleTracking/data/repository/VehicleLocationHistoryOutboxRepositoryI.kt`
- `src/main/kotlin/feature/vehicleTracking/data/database/VehicleLocationHistoryOutboxTable.kt`
- `src/main/kotlin/feature/vehicleTracking/domain/VehicleLocationHistoryOutboxRepository.kt`
- `src/main/kotlin/feature/vehicleAssignment/service/VehicleAssignmentStaleSessionReaper.kt`
- `src/main/kotlin/core/utility/functions/RouteUtilityFunctions.kt`
- `src/main/kotlin/core/data/idempotency/IdempotencyHandler.kt`
- `src/main/kotlin/core/data/idempotency/IdempotencyStore.kt`
- `src/main/kotlin/core/domain/push/PushEventType.kt`
- `src/main/kotlin/core/domain/push/PushNotificationSender.kt`
- `src/main/kotlin/core/data/push/FcmPushNotificationSender.kt`
- `src/main/kotlin/core/data/validator/StandardEmailValidator.kt`
- `src/main/kotlin/core/data/validator/StandardPasswordValidator.kt`
- `src/main/kotlin/core/domain/validation/DisplayNameValidation.kt`
- `src/main/kotlin/core/domain/validation/PhoneNumberValidation.kt`
- `src/main/kotlin/core/domain/validation/MessengerUsernameValidation.kt`
- `src/main/kotlin/core/data/email/ResendEmailService.kt`
- `src/main/kotlin/feature/health/routing/HealthRoutes.kt`
- `src/main/kotlin/feature/user/routing/AuthRoutes.kt`
- `src/main/kotlin/feature/user/domain/model/CurrentUserProfile.kt`
- `src/main/kotlin/feature/user/routing/dto/response/CurrentUserResponseDto.kt`
- `src/main/kotlin/feature/user/routing/dto/request/UserCreationRequestDto.kt`
- `src/main/kotlin/feature/user/routing/dto/request/UpdateContactInfoRequestDto.kt`
- `src/main/kotlin/feature/user/domain/model/UserRole.kt`
- `src/main/kotlin/feature/user/service/UserServiceI.kt`
- `src/main/kotlin/feature/user/service/UserSessionServiceI.kt`
- `src/main/kotlin/feature/user/data/database/UsersTable.kt`
- `src/main/kotlin/feature/company/routing/CompanyRoutes.kt`
- `src/main/kotlin/feature/company/routing/dto/response/CompanyResponseDto.kt`
- `src/main/kotlin/feature/company/routing/dto/response/CompanyMembershipResponseDto.kt`
- `src/main/kotlin/feature/company/domain/CompanyMembershipRepository.kt`
- `src/main/kotlin/feature/company/domain/model/CompanyMemberSummary.kt`
- `src/main/kotlin/feature/company/data/repository/CompanyMembershipRepositoryI.kt`
- `src/main/kotlin/feature/company/service/CompanyServiceI.kt`
- `src/main/kotlin/feature/company/data/database/CompaniesTable.kt`
- `src/main/kotlin/feature/company/data/database/CompanyMembershipsTable.kt`
- `src/main/kotlin/feature/companyFavorite/routing/CompanyFavoriteRoutes.kt`
- `src/main/kotlin/feature/companyFavorite/routing/dto/response/CompanyFavoriteResponseDto.kt`
- `src/main/kotlin/feature/companyFavorite/service/CompanyFavoriteServiceI.kt`
- `src/main/resources/db/migration/V1__init_schema.sql`
- `src/main/kotlin/feature/savedLocation/routing/SavedLocationRoutes.kt`
- `src/main/kotlin/feature/savedLocation/routing/dto/request/CreateSavedLocationRequestDto.kt`
- `src/main/kotlin/feature/savedLocation/routing/dto/response/SavedLocationResponseDto.kt`
- `src/main/kotlin/feature/savedLocation/domain/model/SavedLocationConstraints.kt`
- `src/main/kotlin/feature/savedLocation/service/SavedLocationServiceI.kt`
- `src/main/kotlin/feature/vehicle/routing/VehicleRoutes.kt`
- `src/main/kotlin/feature/vehicle/routing/dto/request/CreateVehicleRequestDto.kt`
- `src/main/kotlin/feature/vehicle/routing/dto/request/UpdateVehicleRequestDto.kt`
- `src/main/kotlin/feature/vehicle/routing/dto/response/VehicleResponseDto.kt`
- `src/main/kotlin/feature/vehicle/service/VehicleServiceI.kt`
- `src/main/kotlin/feature/vehicle/data/database/VehiclesTable.kt`
- `src/main/kotlin/feature/vehicle/data/repository/VehicleRepositoryI.kt`
- `src/main/kotlin/core/domain/media/ImageStorage.kt`
- `src/main/kotlin/core/data/media/JavaImageSanitizer.kt`
- `src/main/kotlin/core/data/media/LocalDiskImageStorage.kt`
- `src/main/kotlin/core/data/media/S3ImageStorage.kt`
- `src/main/kotlin/feature/vehicleAssignment/routing/VehicleAssignmentRoutes.kt`
- `src/main/kotlin/feature/vehicleAssignment/domain/VehicleAssignmentService.kt`
- `src/main/kotlin/feature/vehicleAssignment/domain/VehicleAssignmentRepository.kt`
- `src/main/kotlin/feature/vehicleAssignment/domain/model/ActiveVehicleAssignment.kt`
- `src/main/kotlin/feature/vehicleAssignment/data/repository/VehicleAssignmentRepositoryI.kt`
- `src/main/kotlin/feature/vehicleAssignment/service/VehicleAssignmentServiceI.kt`
- `src/main/kotlin/feature/vehicleAssignment/routing/dto/response/VehicleAssignmentResponseDto.kt`
- `src/main/kotlin/feature/vehicleTracking/routing/VehicleTrackingRoutes.kt`
- `src/main/kotlin/feature/vehicleTracking/routing/LiveRequestParser.kt`
- `src/main/kotlin/feature/vehicleTracking/routing/dto/request/TelemetryBatchRequestDto.kt`
- `src/main/kotlin/feature/vehicleTracking/routing/dto/response/VehicleLocationResponseDto.kt`
- `src/main/kotlin/feature/vehicleTracking/service/VehicleTrackingServiceI.kt`
- `src/main/kotlin/feature/vehicleTracking/domain/GpsPlausibility.kt`
- `src/main/kotlin/feature/vehiclePing/routing/VehiclePingRoutes.kt`
- `src/main/kotlin/feature/vehiclePing/routing/dto/request/PingVehicleRequestDto.kt`
- `src/main/kotlin/feature/vehiclePing/service/VehiclePingServiceI.kt`
- `src/main/kotlin/feature/vehiclePing/domain/model/VehiclePingNotification.kt`
- `src/main/kotlin/feature/proximityNotification/service/ProximityAlertServiceI.kt`
- `src/main/kotlin/feature/deviceInstallation/routing/DeviceInstallationRoutes.kt`
- `src/main/kotlin/feature/deviceInstallation/routing/dto/request/RegisterDeviceInstallationRequestDto.kt`
- `src/main/kotlin/feature/deviceInstallation/domain/model/DevicePlatform.kt`
- `src/main/kotlin/feature/deviceInstallation/data/repository/DeviceInstallationRepositoryI.kt`
- `src/main/kotlin/feature/deviceInstallation/service/DeviceInstallationServiceI.kt`
- `src/main/kotlin/feature/sync/routing/SyncRoutes.kt`
- `src/main/kotlin/feature/sync/routing/dto/response/PubNubSyncAccessResponseDto.kt`
- `src/main/kotlin/feature/sync/data/PubNubSyncServiceI.kt`
- `src/main/kotlin/feature/sync/service/SyncServiceI.kt`
- `src/main/kotlin/feature/sync/service/SyncHintOutboxWorker.kt`
- `src/main/kotlin/feature/sync/data/database/SyncHintOutboxTable.kt`
- `src/main/kotlin/feature/sync/service/PostgresNotifyListener.kt`
- `src/main/kotlin/feature/sync/domain/model/SyncEntityType.kt`
- `src/main/kotlin/feature/sync/domain/model/SyncOperation.kt`
- `src/main/kotlin/feature/sync/domain/model/SyncHint.kt`
- `src/main/kotlin/feature/sync/domain/model/SyncPage.kt`
- `src/test/kotlin/feature/company/routing/CompanyRoutesTest.kt`
- `src/test/kotlin/feature/company/service/CompanyServiceRealDatabaseTest.kt`
- `src/test/kotlin/feature/companyFavorite/routing/CompanyFavoriteRoutesTest.kt`
- `src/test/kotlin/feature/savedLocation/routing/SavedLocationRoutesTest.kt`
- `src/test/kotlin/feature/savedLocation/routing/dto/request/CreateSavedLocationRequestDtoTest.kt`
- `src/test/kotlin/feature/health/routing/HealthRoutesTest.kt`
- `src/test/kotlin/feature/vehicleAssignment/routing/VehicleAssignmentRoutesTest.kt`
- `src/test/kotlin/feature/vehicleAssignment/service/VehicleAssignmentServiceRealDatabaseTest.kt`
- `src/test/kotlin/feature/user/routing/CurrentUserRouteTest.kt`
- `src/test/kotlin/feature/vehicle/service/VehiclePictureRealDatabaseTest.kt`
- `src/test/kotlin/feature/vehicle/service/VehicleServicePictureTest.kt`
- `src/test/kotlin/feature/vehicleTracking/service/VehicleTrackingServiceRealDatabaseTest.kt`
- `src/test/kotlin/feature/vehicleTracking/routing/VehicleTrackingRoutesTest.kt`
- `src/test/kotlin/feature/vehiclePing/routing/VehiclePingRoutesTest.kt`
- `src/test/kotlin/feature/deviceInstallation/routing/DeviceInstallationRoutesTest.kt`

This brief describes backend contracts and target UI behavior only. Inspect the active frontend repository independently
to determine what is already implemented.
