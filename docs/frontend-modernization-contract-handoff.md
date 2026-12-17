# Frontend Modernization Contract Handoff — Segments 1–4

**Status:** Final — Segments 1–4 closeout recorded; every change below is implemented.  
**Audience:** Web, mobile, and push-notification clients.  
**Supersedes:** [Frontend Security Contract Changes — Agent-to-Agent Handoff](frontend-security-contract-changes-handoff.md). That file is historical; §3.8 resolves its stale statements.

**Machine-readable contract:** OpenAPI 3.1.0 is available at `/openapi.json` and rendered by self-hosted Swagger UI 5.36.0 at `/swagger-ui` in non-production (dev-only) environments. Both are disabled in production. Use the OpenAPI schemas for request/response models and this guide for the cross-cutting migration behavior that schemas do not fully express: headers, errors, retries, caching, status transitions, and SSE lifecycle.

`Ref` IDs (`ID-1`, `AUTH-1`, `API-1`, …) are used throughout this guide for cross-references. Impact labels are **Breaking**, **Additive**, **Low-breaking**, or **Non-breaking**.

## 1. Must-do migration checklist

### 1.1 Breaking and high-priority changes

- [ ] **Replace the error parser (`API-2`).** Switch on RFC 9457 `ProblemDetails.code` and HTTP status instead of the removed `error`, `message`, and `details` fields. This applies to every HTTP error, cached idempotent error replay, and SSE `event: error` payload. Content type becomes `application/problem+json`.
- [ ] **Send `Idempotency-Key` where required (`API-1`).** The four required POSTs are `/api/v1/companies`, `/api/v1/companies/{id}/vehicles`, `/api/v1/saved-locations`, and `/api/v1/vehicles/{id}/ping`. Reuse the same key and identical body for network retries; use a new key for another operation or payload. Handle `409 REQUEST_IN_PROGRESS` by waiting for `Retry-After: 1`, then retrying with the same key.
- [ ] **Use `If-Match` on all three PATCH routes (`API-3`).** Supply a single strong ETag from the resource's latest response. Missing `If-Match` → `428 PRECONDITION_REQUIRED`; malformed or stale → `412 PRECONDITION_FAILED`. Handle `304 Not Modified` where conditional GETs support it.
- [ ] **Consume paginated envelopes (`API-4`).** Unwrap `{data, nextPageToken}` on the five list GETs and `{events, nextCursor, hasMore}` on `GET /api/v1/sync`. Send `nextPageToken` back as `pageToken`; send `nextCursor` back as `since` while `hasMore` is true.
- [ ] **Accept new success shapes (`API-5`).** Eight action POSTs now return `204 No Content` with no body and no `Content-Type`; four creation POSTs return `Location` with `201 Created`. Do not parse the empty responses as JSON.
- [ ] **Update auth screens and routes (`AUTH-1`, `AUTH-2`, `AUTH-3`, `AUTH-4`).** Email verification is a POST that reads the token from the URL fragment and returns `204`. Locked login returns `401 INVALID_CREDENTIALS`. Password-reset validation returns only `{"valid":true}`. Locked accounts can request and complete a reset.
- [ ] **Widen IDs (`ID-1`).** Treat every numeric entity ID in JSON, paths, the JWT `userId` claim, and SSE payloads as a 64-bit integer. `GET /api/v1/auth/me` `id` also changed from a JSON string to a number.
- [ ] **Update PATCH bodies (`API-6`).** Remove `clearPictureUrl` and send `"pictureUrl": null` to clear a vehicle picture. Omitted PATCH fields preserve values; explicit `null` is invalid for non-nullable fields such as `licensePlate` and contact visibility booleans.
- [ ] **Stop sending undocumented JSON (`HTTP-1`).** Unknown JSON properties are rejected with `400` instead of ignored. Send the correct `Content-Type` and `Accept` values and handle `405` (`Allow`), `415` (`Accept-Post`/`Accept-Patch`), `406`, and `425 Too Early` (`Early-Data`).
- [ ] **Remove cookie credentials from browser clients (`HTTP-6`).** `Access-Control-Allow-Credentials` is gone. Authenticate with a Bearer access token; do not use `credentials: 'include'` or rely on cookies.
- [ ] **Handle the buyer verification gate (`AUTH-6`).** Unverified buyers receive `403 EMAIL_NOT_VERIFIED` on live map, vehicle details, vehicle picture, and vehicle ping.
- [ ] **Update vehicle images (`VEH-1`, `VEH-3`, `VEH-4`).** Validate `pictureUrl` against the stricter public-HTTPS rules, expect `400 INVALID_IMAGE` above the 16 MP default cap, and use the authenticated `/api/v1/vehicles/{id}/picture` path with ETag/304 support.
- [ ] **Replace raw-token unregistration (`DEV-1`).** Use `POST /api/v1/device-installations/unregister` with `{"installationId":"..."}` or the numeric-ID `DELETE /api/v1/device-installations/{id}`.
- [ ] **Update push handling (`DEV-2`).** Stop reading `savedLocationLabel` from the FCM `PROXIMITY_ALERT` payload; resolve the label locally from `savedLocationId`.
- [ ] **Update SSE clients (`RT-1`, `RT-3`, `RT-5`, `CACHE-1`).** Honor server `retry:` and `event: reconnect`, keep at most six streams per user across all three live routes, and expect one combined SSE `Cache-Control` value. Close old streams before reconnecting, and do not reconnect a revoked session with the same access token.

### 1.2 Additive or low-breaking follow-ups

- [ ] Decode optional telemetry fields `clientEventId` and `sequence`; reuse `clientEventId` on retries (`RT-2`).
- [ ] Send `If-None-Match` on `GET /api/v1/auth/me`, `GET /api/v1/companies/{id}`, and `GET /api/v1/vehicles/{id}/picture`; note that `GET /api/v1/vehicles/{id}` emits an ETag but does not return 304 (`API-3`, `CACHE-1`).
- [ ] Use the new `GET /api/v1/companies/{id}` detail endpoint (`API-3`).
- [ ] Read `RateLimit`, `RateLimit-Policy` (RFC 9651) and delta-seconds `Retry-After`; treat them as advisory backoff inputs (`HTTP-3`).
- [ ] Optionally send a validated `X-Device-Id` on `GET /api/v1/sync/live` (`HTTP-5`).
- [ ] Treat `event: reconnect` as a proactive refresh/reconnect signal and honor the server-provided SSE retry delay (`RT-1`).
- [ ] Parse `ProblemDetails.errors[].pointer` for inline field errors, including array paths such as `/points/0/latitude` (`API-2`).
- [ ] Treat `event: error` data on an already-open SSE stream as ProblemDetails JSON (`API-2`, `RT-4`).

## 2. Contract at a glance

### 2.1 Headers clients send and handle

| Header | Direction / where | Contract and required client action |
|---|---|---|
| `Authorization` | Request — protected routes | Send the access token as a Bearer token. Cookie credentials are not supported. Missing, invalid, or expired token → `401` ProblemDetails `UNAUTHORIZED` with a Bearer challenge. |
| `Content-Type` | Request | `application/json` for JSON bodies; `application/merge-patch+json` is also accepted on `PATCH`; `multipart/form-data` for the vehicle-picture upload. The wrong media type → `415 UNSUPPORTED_MEDIA_TYPE` with `Accept-Post` or `Accept-Patch`. Unknown JSON properties → `400`. |
| `Accept` | Request | Use `application/json` for JSON endpoints and `text/event-stream` for live streams. Unsupported → `406 NOT_ACCEPTABLE`. |
| `Idempotency-Key` | Request — retry-sensitive POSTs | Single header value, 1–64 characters from `[A-Za-z0-9_-]`. Required on `POST /api/v1/companies`, `POST /api/v1/companies/{id}/vehicles`, `POST /api/v1/saved-locations`, and `POST /api/v1/vehicles/{id}/ping`; optional on the other idempotent POSTs listed in `API-1`. Reuse the same key with an identical body on retry; use a new key for another operation or payload. Absent required header → `400 MISSING_IDEMPOTENCY_KEY`; malformed or duplicated → `400 INVALID_IDEMPOTENCY_KEY`; in-flight → `409 REQUEST_IN_PROGRESS` with `Retry-After: 1`; same key with a different payload → `422 IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD`. |
| `If-Match` | Request — three PATCH routes | Required on `PATCH /api/v1/companies/{id}`, `PATCH /api/v1/companies/{companyId}/vehicles/{id}`, and `PATCH /api/v1/users/me/contact-info`. Supply exactly one strong quoted ETag (`"v<N>"`). Missing → `428 PRECONDITION_REQUIRED`; malformed or stale → `412 PRECONDITION_FAILED`. |
| `If-None-Match` | Request — conditional GETs | Supported on `GET /api/v1/auth/me`, `GET /api/v1/companies/{id}`, and `GET /api/v1/vehicles/{id}/picture`; a matching ETag → `304 Not Modified`. `GET /api/v1/vehicles/{id}` emits an ETag but always returns `200` with the body. |
| `X-Device-Id` | Request — `GET /api/v1/sync/live` | Optional. After trimming, the value must be at most 300 characters and contain no ISO control characters; invalid → `400 INVALID_DEVICE_ID`. The header is allowed by CORS. |
| `Early-Data` | Request / TLS intermediary | A value of `1` on an unsafe method (`POST`, `PUT`, `PATCH`, `DELETE`) is rejected with `425 TOO_EARLY`. Safe methods (`GET`, `HEAD`, `OPTIONS`) are allowed. Do not send state-changing requests over TLS 0-RTT; retry after the handshake completes if rejected. |
| `ETag` | Response | Strong quoted version tag such as `"v7"`. Returned by the endpoints listed in `API-3` (GETs, relevant PATCH/POST successes, and the picture GET). Store it and echo it back unchanged in `If-Match` or `If-None-Match`. Exposed via CORS. |
| `Location` | Response | Present on the four `201 Created` responses listed in `API-5`, pointing to the created resource. Preserved on idempotent replays. Exposed via CORS. |
| `RateLimit`, `RateLimit-Policy` | Response | RFC 9651 structured-field strings describing the remaining quota and policy. Values are informational and policy names may change; use them for adaptive backoff, not for authorization decisions. Exposed via CORS. |
| `Retry-After` | Response | Delta-seconds. Sent on rate-limited `429` responses and applicable `503` responses; `409 REQUEST_IN_PROGRESS` sends `1`. When present, wait at least this long before retrying. Exposed via CORS. |
| `Cache-Control` | Response | Default for ordinary non-SSE responses is `no-store, private`. SSE and picture responses use endpoint-specific values in §2.2. |
| `Content-Disposition` | Response — vehicle picture GET | `attachment; filename=vehicle-<id>.jpg` on a successful picture response. Native clients can read it directly; cross-origin browser JavaScript cannot read it through CORS, so trigger a download/navigation rather than reading the filename in script. |
| `X-Idempotency-Replayed` | Response — replay diagnostic | `true` when a completed idempotent response is replayed. Informational only; not required for correctness and not exposed via CORS. |

**CORS details:** Allowed request headers are `Authorization`, `Content-Type`, `Accept`, `If-Match`, `If-None-Match`, `Idempotency-Key`, `X-Device-Id`, and `X-Request-Id`. Browser-visible response headers are `X-Request-Id`, `ETag`, `Location`, `RateLimit`, `RateLimit-Policy`, and `Retry-After`. `Access-Control-Allow-Credentials` is absent.

### 2.2 Cache-Control and conditional requests

| Response | `Cache-Control` | ETag / conditional behavior |
|---|---|---|
| Ordinary JSON API responses | `no-store, private` (default) | No ETag unless listed below. |
| `GET /api/v1/auth/me`, `GET /api/v1/companies/{id}` | `no-store, private` (default) | Strong ETag; matching `If-None-Match` → `304 Not Modified` with the ETag. |
| `GET /api/v1/vehicles/{id}` | `no-store, private` (default) | Strong ETag is emitted, but `If-None-Match` is not honored for 304; the response is always `200` with the body. |
| `GET /api/v1/vehicles/{id}/picture` | `private, no-cache` | Strong ETag; matching `If-None-Match` → `304 Not Modified` with the ETag and `Cache-Control`. |
| All three `GET .../live` SSE routes | `no-store, private, no-cache, no-transform` — one combined value | No ETag/304. Also sends `X-Accel-Buffering: no`. |

The older blanket statement "`Cache-Control: no-store, private` on API responses" is superseded by these endpoint-specific rules: that value remains the default for ordinary responses, but SSE, vehicle pictures, and conditional resources differ. Do not add a global HTTP interceptor that overwrites these headers or drops ETags. Treat ETag values as opaque and return them unchanged.

### 2.3 Error body — RFC 9457 ProblemDetails

All HTTP error responses and cached idempotent error replays use `Content-Type: application/problem+json; charset=UTF-8`. SSE `event: error` data is the same ProblemDetails JSON object carried inside the event stream.

| Field | Type | Meaning |
|---|---|---|
| `type` | string | Stable problem-type URN in the form `urn:mozgobolt:problem:<code-in-kebab-case>`. |
| `title` | string | Human-readable HTTP status title. Do not branch UI logic on it. |
| `status` | number | HTTP status code, duplicated in the body. |
| `detail` | string, optional | Human-readable context. Wording is not a contract. |
| `instance` | string, optional | Request path for the problem. |
| `code` | string | Stable machine-readable problem code. **Primary field to switch on**, together with the HTTP status. |
| `errors` | array, optional | Field-level validation failures. Each entry has `pointer` (RFC 6901 JSON Pointer), `code`, and `detail`. |

Rules:

- `400 VALIDATION_FAILED` includes `errors[]`; map `pointer` to the corresponding form control. Pointers can address nested arrays, for example `/points/0/latitude` or `/pictureUrl`.
- `500 INTERNAL_SERVER_ERROR` is deliberately opaque: no internal details and no `errors`. Show a generic failure state.
- A 429 code can be the generic `RATE_LIMITED` or a domain-specific code (for example `TOO_MANY_SSE_CONNECTIONS` or `COOLDOWN_ACTIVE`). Branch on `code` when behavior differs.
- An SSE `error` event can arrive after the HTTP response has already opened as `200`, so handle error payloads in the stream parser as well as for non-2xx responses.

Illustrative shape only:

```json
{
  "type": "urn:mozgobolt:problem:validation-failed",
  "title": "Bad Request",
  "status": 400,
  "detail": "Request validation failed",
  "instance": "/api/v1/companies",
  "code": "VALIDATION_FAILED",
  "errors": [
    { "pointer": "/name", "code": "REQUIRED", "detail": "..." }
  ]
}
```

### 2.4 SSE headers, events, and lifecycle

All three live routes share these rules:

- All three `/live` routes are explicitly `GET`-only. Non-`GET` methods return `405 Method Not Allowed` with an `Allow` header; the `GET` stream behavior and lifecycle below are unchanged.
- Response headers: `Content-Type: text/event-stream`, `Cache-Control: no-store, private, no-cache, no-transform`, and `X-Accel-Buffering: no`. HTTP/1.x responses also use a keep-alive connection.
- The server sends an SSE `retry:` field of 3000–6000 ms (jittered) on stream open or initial snapshot. Honor the server value instead of hardcoding a reconnect delay.
- Heartbeat comments are sent every 30 seconds. A reconnecting client must still treat the stream as stateful only after a fresh snapshot.
- `event: reconnect` is sent 60–75 seconds before the access token expires, and can also ask the live map to resync. Refresh the access token if needed, close the old stream, and reconnect; the live map starts again with a fresh `snapshot`.
- At most **six concurrent SSE streams per user** are allowed, shared across all three routes. Exceeding the limit → `429 TOO_MANY_SSE_CONNECTIONS` ProblemDetails before the stream opens. Close old streams before reconnecting and apply backoff.
- Streams close at access-token expiry and promptly when the session is revoked (logout, logout-all, account deletion, password-reset completion, or refresh-token reuse). Do not reconnect with a revoked access token.
- `event: error` carries a ProblemDetails JSON object in `data`. The live-map route uses this for an invalid query with `code: INVALID_REQUEST`; other failures may also surface here.

| Stream (all under `/api/v1`) | Allowed caller | Events and payloads | Stream notes |
|---|---|---|---|
| `GET /vehicle-tracking/live` | Verified `BUYER` | `snapshot`: `VehicleLocationBatchResponseDto`; `updates`: same shape; `error`: ProblemDetails; `reconnect`: no data | Query: `scope=nearby` (default), `lat` and `lon` required, `radiusKm` default `5`, range `> 0` and `<= 25`. `VehicleLocationBatchResponseDto` has `positions[]` (`vehicleId` Long, rounded `latitude`/`longitude`, `recordedAt`) and `offlineVehicleIds[]` (Long). The initial `snapshot` contains the `retry:` hint. An offline vehicle is removed via `offlineVehicleIds`; intermediate positions may be skipped, but the latest state (including offline) arrives. |
| `GET /vehicle-tracking/pings/live` | `VENDOR` | Initial retry-only event; `ping`: `VehiclePingNotificationResponseDto`; `reconnect`: no data | Ping notifications for the authenticated vendor. There is no buyer email gate on this vendor stream. |
| `GET /sync/live` | Authenticated caller with a known role | Initial retry-only event; `changed`: `data` and `id` are the event id string; `reconnect`: no data | Optional validated `X-Device-Id` (see `HTTP-5`). Treat this stream as an advisory hint only: pull `GET /api/v1/sync` with the cursor to read authoritative changes. |

### 2.5 Affected endpoint index

This index lists endpoints whose client contract changed in Segments 1–4 or in the reconciled legacy handoff; the OpenAPI document remains the full endpoint list.

| Area / endpoint(s) | Migration contract to apply |
|---|---|
| All authenticated REST endpoints | `ID-1` (64-bit IDs), `AUTH-5` (fail-closed roles), `API-2` (ProblemDetails); timestamps use `ID-2`. |
| All HTTP routes | `HTTP-1` (status/content-type semantics, strict JSON), `HTTP-2` (`425` for `Early-Data` on unsafe methods), `HTTP-3` (rate-limit headers), `HTTP-6` (CORS), `API-2`. |
| `POST /api/v1/auth/register` | `API-1` (optional key), `API-5` (`201` + `Location: /api/v1/auth/me`). |
| `POST /api/v1/auth/login` | `AUTH-2` (uniform `401 INVALID_CREDENTIALS`), `API-2`. |
| `POST /api/v1/auth/refresh` | `API-2`; token reuse triggers session revocation and SSE closure (`RT-3`). |
| `POST /api/v1/auth/verify-email` | `AUTH-1` (POST + JSON token, fragment link, `204`), `API-5`, `API-2`. |
| `POST /api/v1/auth/password-reset/request` | `AUTH-4` (locked accounts may request), `API-1` (optional key). |
| `POST /api/v1/auth/password-reset/validate` | `AUTH-3` (`{"valid":true}` only), `API-2`. |
| `POST /api/v1/auth/password-reset/confirm` | `AUTH-4` (locked accounts may confirm; success clears lockout), `API-1` (optional key), `API-2`. |
| `GET /api/v1/auth/me` | `API-3` (ETag / `304`), `API-6` (`id` is a number), `AUTH-5`. |
| `PATCH /api/v1/users/me/contact-info` | `API-3` (required `If-Match`), `API-6` (three-state PATCH fields). |
| `POST /api/v1/auth/logout`, `POST /api/v1/auth/logout-all` | `API-5` (`204`), `RT-3` (SSE revocation). |
| `POST /api/v1/auth/resend-verification` | `API-5` (`204`), `API-1` (optional key). |
| `POST /api/v1/auth/delete-account` | `RT-3` (successful deletion revokes SSE sessions); existing empty-body success. |
| `GET /api/v1/companies`, `GET /api/v1/companies/{id}/members` | `API-4` (paginated `{data, nextPageToken}`). |
| `GET /api/v1/companies/{id}` | `API-3` (new endpoint; ETag / `304`). |
| `POST /api/v1/companies` | `API-1` (required key), `API-3` (ETag), `API-5` (`201` + `Location`). |
| `PATCH /api/v1/companies/{id}` | `API-3` (required `If-Match`); body remains `{"name":"..."}` (`API-6` note). |
| `POST /api/v1/companies/{id}/invite-code/regenerate` | `API-1` (optional key), `API-3` (ETag on success). |
| `POST /api/v1/companies/join` | `API-1` (optional key). |
| `POST /api/v1/companies/{id}/members/{userId}/promote`, `/demote` | `API-5` (`204`). |
| `GET /api/v1/companies/{id}/vehicles` | `API-4` (paginated). |
| `POST /api/v1/companies/{id}/vehicles` | `API-1` (required key), `API-3` (ETag), `API-5` (`201` + `Location`), `VEH-1` (`pictureUrl` validation). |
| `PATCH /api/v1/companies/{companyId}/vehicles/{id}` | `API-3` (required `If-Match`), `API-6` (three-state PATCH fields; `pictureUrl: null` clears), `VEH-1`. |
| `POST /api/v1/companies/{companyId}/vehicles/{id}/picture` | `VEH-3` (16 MP cap, 5 MiB multipart limit), `HTTP-4` (per-user upload budget), `API-3` (ETag on response), `VEH-4` (returned `pictureUrl` prefix). |
| `GET /api/v1/vehicles/{id}` | `AUTH-6` (buyer gate), `VEH-2` (visibility `404`), `API-3` (ETag emitted, no `304`). |
| `GET /api/v1/vehicles/{id}/picture` | `AUTH-6`, `VEH-2` (visibility, attachment filename), `VEH-4` (path, ETag / `304`), `CACHE-1`. |
| `POST /api/v1/vehicles/{id}/ping` | `AUTH-6` (verified buyer), `API-1` (required key). |
| `POST /api/v1/vehicles/{id}/unlink`, `POST /api/v1/vehicles/{id}/assignments/end-active` | `API-5` (`204`). |
| `GET /api/v1/saved-locations`, `GET /api/v1/favorites` | `API-4` (paginated). |
| `POST /api/v1/saved-locations` | `API-1` (required key), `API-5` (`201` + `Location`). |
| `POST /api/v1/vehicle-tracking/telemetry` | `RT-2` (optional fields and offline ordering), `API-1` (optional key), `AUTH-5` (vendor role). |
| `GET /api/v1/vehicle-tracking/live` | `AUTH-6`, `RT-1`, `RT-3`, `RT-4` (quantized query and rounded coordinates), `RT-5` (combined SSE cache header). |
| `GET /api/v1/vehicle-tracking/pings/live` | `RT-1`, `RT-3`, `RT-5`. |
| `GET /api/v1/sync/live` | `HTTP-5` (`X-Device-Id`), `RT-1`, `RT-3`, `RT-5`; use `GET /api/v1/sync` for the durable pull (`API-4`). |
| `GET /api/v1/sync` | `API-4` (`{events, nextCursor, hasMore}`, strict `since`/`limit`). |
| `POST /api/v1/device-installations` | `ID-1`; response contains the numeric `id` used by the numeric DELETE. |
| `POST /api/v1/device-installations/unregister`, `DELETE /api/v1/device-installations/{id}` | `DEV-1` (new unregister body route; numeric-ID DELETE). |
| FCM `PROXIMITY_ALERT` data payload | `DEV-2` (label removed; resolve `savedLocationId` locally). |
| `GET /metrics` | `OPS-1` (operator-only; Bearer auth required, `401` + `WWW-Authenticate`). |
| `GET /.well-known/security.txt` | `OPS-1` (new public static endpoint). |

## 3. Change register by theme

### 3.1 Identity and time (Segment 1)

| Ref | Change | Impact | Affected endpoints / events | Required client action / migration note | Status |
|---|---|---|---|---|---|
| `ID-1` | All numeric persisted entity IDs widened from 32-bit to 64-bit (`Long` / `int64`): `id`, `userId`, `companyId`, `vehicleId`, `assignmentId`, `savedLocationId`, `deviceInstallationId`, `entityId`, and similar fields across JSON DTOs, path parameters, the JWT `userId` claim, and SSE payloads. | Additive / Low-breaking (clients typing IDs as 32-bit must widen; `/auth/me.id` was additionally a String→number change). | All authenticated REST endpoints; JWT `userId`; `/sync`; `/vehicle-tracking/live`; `/vehicle-tracking/pings/live`; `/sync/live`. | Use 64-bit integer fields for numeric IDs. JavaScript `Number` is safe up to `2^53 − 1`; use `BigInt` or string handling internally if you need larger values without changing the JSON-number contract. Keep the sync `changed` event's SSE `id` and `data` values as the supplied strings. Update DTOs, route-param builders, and mocks. | Implemented |
| `ID-2` | Timestamp storage was migrated to timezone-aware values; the wire format is unchanged: ISO-8601 UTC `Instant` strings. | Non-breaking. | Every endpoint or event returning timestamps (`recordedAt`, `sentAt`, `occurredAt`, etc.). | Parse values as UTC instants. Continue sending ISO-8601 UTC strings for timestamp inputs such as telemetry `recordedAt`. Do not assume a local offset. | Implemented |

### 3.2 Accounts, authentication, and access

| Ref | Change | Impact | Affected endpoints / events | Required client action / migration note | Status |
|---|---|---|---|---|---|
| `AUTH-1` | Email verification moved off `GET` query: `POST /api/v1/auth/verify-email` with a JSON body containing `token`. Verification emails link to `${baseUrl}/verify-email#token=…` (URL fragment). Success is now `204 No Content` (the older handoff's `200 OK` is stale). `GET /api/v1/auth/verify-email` is removed. | Breaking. | `POST /api/v1/auth/verify-email`; verification email link route. | Add a `/verify-email` route that reads the token from `window.location.hash` and POSTs it as JSON. Accept `204` with an empty body. Handle `400 INVALID_TOKEN`, `410 EXPIRED_TOKEN`, and `409 ALREADY_VERIFIED` as ProblemDetails. Do not send tokens in API query strings. | Implemented (S4.5; supersedes legacy item 1 and its old 200 status) |
| `AUTH-2` | Login anti-enumeration: locked accounts now return `401 INVALID_CREDENTIALS` instead of `429 ACCOUNT_LOCKED`. Server-side progressive lockout remains enforced. IP rate limiting still returns `429 RATE_LIMITED`. | Behavioral / breaking for error-code handling. | `POST /api/v1/auth/login`. | Remove login `ACCOUNT_LOCKED` special handling. Handle `401 INVALID_CREDENTIALS` and `429 RATE_LIMITED` as ProblemDetails (honor `Retry-After` when present). | Implemented (legacy item 2; no separate §5 ledger row) |
| `AUTH-3` | Password-reset token validation no longer returns the email address: success is `200 {"valid":true}` only. | Breaking response-shape change. | `POST /api/v1/auth/password-reset/validate`. | Stop reading `email` from this response; keep the user-entered address for context. Handle `400 INVALID_TOKEN` and `410 EXPIRED_TOKEN` as ProblemDetails. | Implemented (legacy item 3; no separate §5 ledger row) |
| `AUTH-4` | Locked accounts can request and complete a password reset. A successful reset clears the active login lockout, and `/password-reset/confirm` no longer emits `429 ACCOUNT_LOCKED`. | Behavioral / low-breaking. | `POST /api/v1/auth/password-reset/request`; `POST /api/v1/auth/password-reset/confirm`. | Allow the reset flow for locked accounts. On success, clear lockout-specific UI state. Remove `ACCOUNT_LOCKED` handling from reset screens; other errors follow the ProblemDetails status/code mapping. | Implemented (legacy item 4; no separate §5 ledger row) |
| `AUTH-5` | Structural role checks now fail closed before body validation, upload buffering, or SSE-limiter acquisition. Wrong or missing role claim → `403 FORBIDDEN`; absent, invalid, or expired token → `401 UNAUTHORIZED`. | Non-breaking (fail-closed tightening). | All authenticated endpoints. | Keep screens role-correct and handle `401`/`403` before rendering validation errors. A caller with an unknown role is forbidden; do not infer authorization from UI state. | Implemented (S3.3) |
| `AUTH-6` | Unverified `BUYER` callers receive `403 EMAIL_NOT_VERIFIED` on public vehicle reads, pictures, pings, and the live map. `VENDOR` callers are unaffected on vehicle reads. Login, `/auth/me`, and resend-verification remain available to unverified accounts. | Additive / Low-breaking (unverified buyers must verify first). | `GET /api/v1/vehicle-tracking/live`; `GET /api/v1/vehicles/{id}`; `GET /api/v1/vehicles/{id}/picture`; `POST /api/v1/vehicles/{id}/ping`. | Handle `403 EMAIL_NOT_VERIFIED` by routing/prompting the buyer to verify. Use `GET /api/v1/auth/me` and `POST /api/v1/auth/resend-verification` in that flow. Do not retry the gated call until verified. | Implemented (S3.4) |

### 3.3 Resource APIs: idempotency, errors, ETags, pagination, status codes, and PATCH

| Ref | Change | Impact | Affected endpoints / events | Required client action / migration note | Status |
|---|---|---|---|---|---|
| `API-1` | Scoped idempotency: keys are scoped by principal, HTTP method, route template, and key; completed responses are retained for 24 hours. `Idempotency-Key` is required on four create/ping POSTs and optional on the other idempotent POSTs. Rejected blank/duplicate keys → `400 INVALID_IDEMPOTENCY_KEY`; missing required → `400 MISSING_IDEMPOTENCY_KEY`; in-progress → `409 REQUEST_IN_PROGRESS` with `Retry-After: 1`; same key with different payload → `422 IDEMPOTENCY_KEY_REUSED_WITH_DIFFERENT_PAYLOAD`. Replays preserve status and headers; empty replay bodies omit JSON `Content-Type`. | Breaking on the four required POSTs. | Required: `POST /api/v1/companies`; `POST /api/v1/companies/{id}/vehicles`; `POST /api/v1/saved-locations`; `POST /api/v1/vehicles/{id}/ping`. Optional: `POST /api/v1/auth/register`; `POST /api/v1/auth/password-reset/request`; `POST /api/v1/auth/password-reset/confirm`; `POST /api/v1/auth/resend-verification`; `POST /api/v1/companies/join`; `POST /api/v1/companies/{id}/invite-code/regenerate`; `POST /api/v1/vehicle-tracking/telemetry`. | Generate a fresh key per logical request. On a network retry reuse both the key and byte-identical body; do not reuse a key for a different payload or operation. Header value: one value, 1–64 characters from `[A-Za-z0-9_-]`. On `409` wait `Retry-After` and retry the same key. On `422` stop and surface a client error rather than replaying blindly. Treat cached replays as successes (or the cached error) with the original status. `X-Idempotency-Replayed: true` is diagnostic only. | Implemented (S4.1) |
| `API-2` | Replaced the `{error, message, details}` error envelope with RFC 9457 `ProblemDetails` (`application/problem+json; charset=UTF-8`) on all HTTP error responses, cached idempotent error replays, and SSE `error` event data. Validation failures carry RFC 6901 `errors[].pointer`; `500 INTERNAL_SERVER_ERROR` has a locked shape with no internal details or `errors`. | Breaking. | Every HTTP error response; SSE `event: error`. | Replace error parsing and every `error`/`message`/`details` access. Branch on HTTP status plus `code`; use `type` for a stable identifier and `errors[].pointer` for field mapping. Do not parse `detail` or `title`. Treat 500 as opaque. See §2.3. | Implemented (S4.2) |
| `API-3` | Strong quoted `ETag: "v<N>"` with optimistic concurrency and conditional GETs. `If-Match` is mandatory on the three PATCH routes (`428` missing, `412` malformed/stale). `If-None-Match` → `304` on `/auth/me` and `/companies/{id}`; `/vehicles/{id}` emits an ETag but returns `200`. Added `GET /api/v1/companies/{id}`. ETags are also returned on successful mutations listed below. CORS allows `If-Match`/`If-None-Match` and exposes `ETag`. | Breaking on the three PATCHes; additive for GET/ETag usage. | PATCH (require `If-Match`): `/api/v1/companies/{id}`, `/api/v1/companies/{companyId}/vehicles/{id}`, `/api/v1/users/me/contact-info`. GET ETag: `/api/v1/auth/me`, `/api/v1/companies/{id}`, `/api/v1/vehicles/{id}`, `/api/v1/vehicles/{id}/picture`. ETag on success: `POST /api/v1/companies`, `POST /api/v1/companies/{id}/invite-code/regenerate`, `POST /api/v1/companies/{id}/vehicles`, `POST /api/v1/companies/{companyId}/vehicles/{id}/picture`, and the three successful PATCHes. | Store the latest ETag per resource from GET or mutation responses; send exactly that tag in `If-Match` for PATCH. Never synthesize or reformat it. On `428`, refetch the resource for its current ETag and retry; on `412`, refetch and reapply the user's edit. Send `If-None-Match` on supported conditional GETs and accept an empty `304` body. Remember `/vehicles/{id}` does not return 304. | Implemented (S4.3) |
| `API-4` | Five unbounded list GETs now return `{data, nextPageToken?}` instead of bare arrays. Optional `maxPageSize` defaults to `50`, caps at `100`; `pageToken` is opaque, caller/endpoint/context-bound, and expires after 60 minutes. Errors: `400 INVALID_PAGINATION_PARAM`, `INVALID_PAGE_TOKEN`, `EXPIRED_PAGE_TOKEN`. `GET /api/v1/sync` returns `{events, nextCursor, hasMore}` and rejects invalid/negative/duplicate `since` (`400 INVALID_SYNC_CURSOR`) or invalid/negative/duplicate `limit` (`400 INVALID_SYNC_LIMIT`) instead of silently defaulting. | Breaking. | `GET /api/v1/companies`; `GET /api/v1/companies/{id}/members`; `GET /api/v1/favorites`; `GET /api/v1/saved-locations`; `GET /api/v1/companies/{id}/vehicles`; `GET /api/v1/sync`. | Unwrap `data` and render only that array. If `nextPageToken` is present, request again with `pageToken=nextPageToken`; stop when it is absent or null. Restart from the first page on `EXPIRED_PAGE_TOKEN`. `maxPageSize` must be a positive integer; values above 100 are capped. For sync: use `nextCursor` as the next `since`, continue while `hasMore` is true, send a non-negative integer `since` and a positive `limit` (server caps above 500). Omit `since` to start at 0. Treat sync SSE only as a hint; `/sync` is authoritative. | Implemented (S4.4) |
| `API-5` | Eight empty-body action POSTs now return `204 No Content` (empty body, no `Content-Type`). All four `201 Created` POSTs include `Location`, preserved across idempotent replays; CORS exposes `Location`. | Breaking for clients expecting `200` on those eight actions. | 204: `POST /api/v1/auth/verify-email`, `/auth/logout`, `/auth/logout-all`, `/auth/resend-verification`, `/companies/{id}/members/{userId}/promote`, `/companies/{id}/members/{userId}/demote`, `/vehicles/{id}/unlink`, `/vehicles/{id}/assignments/end-active`. 201 + Location: `POST /api/v1/auth/register` → `/api/v1/auth/me`; `POST /api/v1/companies` → `/api/v1/companies/{id}`; `POST /api/v1/companies/{id}/vehicles` → `/api/v1/vehicles/{id}`; `POST /api/v1/saved-locations` → `/api/v1/saved-locations/{id}`. | Check the actual status; accept 204 as success and do not call the JSON parser or expect a response `Content-Type`. Read `Location` for created resources when useful. Keep treating the full 2xx range as success where the action has no response body. | Implemented (S4.5) |
| `API-6` | `CurrentUserResponseDto.id` changed from `String` to `Long` (JSON number). The two partial-update PATCH bodies use three-state PatchField: omitted preserves, explicit `null` clears a nullable field or fails validation on a non-nullable field, and a value updates. `clearPictureUrl` was removed from the vehicle PATCH; send `"pictureUrl": null` instead. | Breaking. | `GET /api/v1/auth/me`; `PATCH /api/v1/users/me/contact-info`; `PATCH /api/v1/companies/{companyId}/vehicles/{id}`. | Parse `/auth/me.id` as a 64-bit number. Build PATCH JSON with only the intended keys: omission and `null` are different. `null` is invalid for `licensePlate` and the `*Visible` contact booleans (`400 VALIDATION_FAILED`); `null` clears nullable contact fields and vehicle `pictureUrl`. Remove `clearPictureUrl`. `PATCH /api/v1/companies/{id}` is still a company-rename body with `{"name":"..."}`. | Implemented (S4.6) |

### 3.4 HTTP semantics, transport, limits, and CORS

| Ref | Change | Impact | Affected endpoints / events | Required client action / migration note | Status |
|---|---|---|---|---|---|
| `HTTP-1` | HTTP method/content negotiation hardening: `405 Method Not Allowed` + `Allow` replaces catch-all `404` for known paths; `415 Unsupported Media Type` includes `Accept-Post` (`application/json`, or `multipart/form-data` for picture upload) or `Accept-Patch` (`application/json, application/merge-patch+json`); unsupported `Accept` → `406 Not Acceptable`; unknown paths remain `404 NOT_FOUND`. Unknown JSON properties are now rejected with `400` (strict deserialization); `application/merge-patch+json` is accepted on PATCH. | Breaking / Additive (unknown properties are no longer ignored; new statuses). | All HTTP routes. | Send only documented fields and the correct `Content-Type`. Handle `405`, `415`, and `406` as ProblemDetails; use `Allow` and the `Accept-*` response headers to correct the request. Remove tolerance for extra JSON fields in your own request DTOs. | Implemented (S4.7) |
| `HTTP-2` | TLS 1.3 0-RTT guard: unsafe methods (`POST`, `PUT`, `PATCH`, `DELETE`) carrying `Early-Data: 1` are rejected with `425 TOO_EARLY`; `GET`/`HEAD`/`OPTIONS` are allowed. | Additive / breaking for clients using early data for unsafe requests. | All HTTP routes. | Do not send state-changing requests over TLS 0-RTT. If the network/TLS layer adds `Early-Data: 1` and the server replies `425`, retry after the handshake completes. | Implemented (S4.7) |
| `HTTP-3` | RFC 9651 `RateLimit` and `RateLimit-Policy` headers describe remaining quota and policy on limiter responses; `Retry-After` carries delta-seconds on rate-limited `429`/`503` responses. `429` bodies are ProblemDetails; the code may be generic `RATE_LIMITED` or a domain-specific 429 code. Both rate-limit headers and `Retry-After` are exposed via CORS. Limits in force: global 150/min per canonical source IP; public auth 5/min per source IP; authenticated API 60/min per user (source-IP fallback); uploads 10/min per authenticated user across IPs (source-IP fallback when unauthenticated). | Additive headers; low-breaking throttle behavior. | All rate-limited endpoints: global limiter on all routes, auth limiter on public auth routes, API limiter on authenticated routes, upload limiter on upload routes. | Use `Retry-After` when present as the minimum wait before retrying, and use rate-limit headers as advisory backoff inputs only. Handle both generic and domain-specific 429 codes. If a 429/503 has no `Retry-After`, use bounded exponential backoff. Do not retry in a tight loop. | Implemented (S4.7) |
| `HTTP-4` | `UPLOAD_LIMIT` now keys authenticated uploads by user ID across source IPs, falling back to the canonical source IP only when no principal exists. Global and auth limits remain per canonical source IP. | Non-breaking / Low-breaking (one shared per-user upload budget across IPs; users sharing an IP no longer share an authenticated upload budget). | Upload routes, currently `POST /api/v1/companies/{companyId}/vehicles/{id}/picture`. | Treat the 10-per-minute upload budget as per-user across devices and networks. On `429`, back off using `Retry-After`; switching IP does not reset an authenticated user's budget. | Implemented (S4.8) |
| `HTTP-5` | Strict `X-Device-Id` validation on `GET /api/v1/sync/live`: after trimming, an optional value must be at most 300 characters and contain no ISO control characters. Invalid → `400 INVALID_DEVICE_ID`. The header is allowed by CORS. | Low-breaking validation / Additive. | `GET /api/v1/sync/live`. | If supplied, send a stable opaque device identifier with no control characters and at most 300 characters; handle `400 INVALID_DEVICE_ID`. The header is optional. The server may omit sync hints attributed to the same device, but hints are advisory, so always pull `/sync`. | Implemented (S4.7) |
| `HTTP-6` | CORS no longer allows credentials; Bearer auth only. Allowed request headers: `Authorization`, `Content-Type`, `Accept`, `If-Match`, `If-None-Match`, `Idempotency-Key`, `X-Device-Id`, `X-Request-Id`. Exposed response headers: `X-Request-Id`, `ETag`, `Location`, `RateLimit`, `RateLimit-Policy`, `Retry-After`. Swagger UI and `/openapi.json` are disabled in production. | Breaking for cookie-credentialed CORS clients; additive for new allowed/exposed headers. | All browser CORS preflights; `/openapi.json`; `/swagger-ui`. | Use Bearer auth; never use `credentials: 'include'` or cookie sessions. Ensure custom headers trigger a preflight and are allowed. Read only exposed headers from browser JavaScript. Do not call Swagger/OpenAPI in production UIs; consume the OpenAPI 3.1.0 document at build time or use non-production environments. | Implemented (legacy item 10; reconciled with S4) |
| `CACHE-1` | Cache rules are endpoint-specific: ordinary non-SSE responses keep `Cache-Control: no-store, private`; `/auth/me` and `/companies/{id}` support ETag + `If-None-Match` → `304`; `/vehicles/{id}` emits an ETag but no `304`; `/vehicles/{id}/picture` uses `Cache-Control: private, no-cache` + ETag/304; all three SSE routes emit one combined `Cache-Control: no-store, private, no-cache, no-transform` with `X-Accel-Buffering: no`. | Breaking where clients hard-code the old blanket header or assume no-cache for pictures. | Cache-sensitive responses listed in §2.2. | Apply the endpoint-specific rules in §2.2; do not overwrite `Cache-Control` or drop `ETag` with a global interceptor; honor `304`; keep authentication headers on picture requests. | Implemented (S4.8; supersedes older SSE cache value and legacy blanket cache guidance) |

### 3.5 Vehicles, images, and uploads

| Ref | Change | Impact | Affected endpoints / events | Required client action / migration note | Status |
|---|---|---|---|---|---|
| `VEH-1` | Optional `pictureUrl` must be a printable US-ASCII public `https://` URL of at most 512 characters, with no userinfo, fragment, or backslash, only the default HTTPS port (443), and a valid public multi-label DNS host (valid RFC 3492 Punycode for `xn--` labels). IP literals, single-label hosts, and reserved/internal suffixes (for example `localhost`, `.local`, `.internal`, `.home.arpa`, `metadata.goog`) are rejected. Invalid input → `400 VALIDATION_FAILED` with pointer `/pictureUrl`. | Additive / Low-breaking (previously accepted URLs are rejected). | `POST /api/v1/companies/{id}/vehicles`; `PATCH /api/v1/companies/{companyId}/vehicles/{id}`. | Validate on the client before submit with the same restrictions. Accept only public `https://` hosts; do not allow internal hosts, IP literals, fragments, userinfo, or custom ports. On PATCH, clear with `null` (see `API-6`). | Implemented (S3.4) |
| `VEH-2` | Non-company members receive `404 VEHICLE_NOT_FOUND` for private, offline, archived, or otherwise non-public vehicles; company members retain access. A vehicle is publicly visible only while its location/assignment shares with customers. `GET /api/v1/vehicles/{id}/picture` success is served as an attachment with `Content-Disposition: attachment; filename=vehicle-<id>.jpg`. | Breaking scoping/visibility behavior. | `GET /api/v1/vehicles/{id}`; `GET /api/v1/vehicles/{id}/picture`. | Treat `404 VEHICLE_NOT_FOUND` as "not visible", not as a transient error; remove the pin/stop polling. Handle the attachment response and filename. Combine with the buyer email gate (`AUTH-6`) and the picture ETag rules (`VEH-4`). | Implemented (legacy item 8; no separate §5 ledger row) |
| `VEH-3` | Default image pixel cap tightened from 40,000,000 to 16,000,000 pixels. Valid 16–40 MP JPEG/PNG uploads under 5 MiB now return `400 INVALID_IMAGE`. The upload remains a 5 MiB multipart POST. | Low-breaking (previously accepted images are rejected). | `POST /api/v1/companies/{companyId}/vehicles/{id}/picture`. | Resize or reject images above 16 MP on the client and keep the multipart body under 5 MiB. Surface `400 INVALID_IMAGE` as an image validation error; respect the per-user upload budget (`HTTP-4`). | Implemented (S3.6a) |
| `VEH-4` | Uploaded vehicle pictures are served at `/api/v1/vehicles/{id}/picture`; the server returns that relative path in `pictureUrl`. The GET requires authentication, enforces visibility/buyer-email gates, supports `If-None-Match` → `304`, returns a strong ETag and `Cache-Control: private, no-cache`. A successful picture upload returns the updated vehicle JSON with a strong ETag. | Additive / Low-breaking (path and conditional headers). | `GET /api/v1/vehicles/{id}/picture`; `POST /api/v1/companies/{companyId}/vehicles/{id}/picture`; vehicle `pictureUrl` values. | Use the returned `pictureUrl` or the `/api/v1/vehicles/{id}/picture` path, fetching it with authentication. Cache using its ETag and handle `304`. Do not treat the image as a public unauthenticated asset; do not expect `304` from `GET /vehicles/{id}`. | Implemented (S4.3, S4.7) |

### 3.6 Devices, push, and operator endpoints

| Ref | Change | Impact | Affected endpoints / events | Required client action / migration note | Status |
|---|---|---|---|---|---|
| `DEV-1` | Removed `DELETE /api/v1/device-installations/{installationId}` when the path carried a raw push installation id. New: `POST /api/v1/device-installations/unregister` with `{"installationId":"..."}` → `204 No Content`, `400 VALIDATION_FAILED`, `404 NOT_FOUND`; and numeric `DELETE /api/v1/device-installations/{id}` using the numeric `id` returned by `POST /api/v1/device-installations` → `204`, invalid/non-positive id → `400 INVALID_DEVICE_INSTALLATION_ID`, unknown → `404 NOT_FOUND`. | Breaking. | `POST /api/v1/device-installations/unregister`; `DELETE /api/v1/device-installations/{id}`; `POST /api/v1/device-installations`. | Stop placing installation ids in a DELETE URL. Prefer the unregister POST route; alternatively persist the numeric `id` from registration and use it with DELETE. A non-numeric raw installation id on the numeric DELETE path fails validation with `400 INVALID_DEVICE_INSTALLATION_ID`. Handle `204` and ProblemDetails errors. | Implemented (S3.6b) |
| `DEV-2` | Removed the free-text `savedLocationLabel` from FCM `PROXIMITY_ALERT` data payloads. Payload fields are now `type=PROXIMITY_ALERT`, `companyId`, `vehicleId`, and `savedLocationId` (strings). Separately, retention of expired one-time auth tokens is shortened from 30 days to 7 days; this is server-side cleanup with no client wire change. | Breaking for push handlers that read the label. | FCM `PROXIMITY_ALERT` data payload. | Stop reading `savedLocationLabel`. Resolve the label locally from `savedLocationId` using `GET /api/v1/saved-locations` (unwrap the paginated `data` envelope; see `API-4`) and deep-link with the ids. | Implemented (S3.7) |
| `OPS-1` | `GET /metrics` now requires Bearer auth in production (and whenever configured); failures return `401 UNAUTHORIZED` ProblemDetails and `WWW-Authenticate: Bearer realm="metrics"`. Added static RFC 9116 `GET /.well-known/security.txt` (`text/plain`). | Additive / Ops-breaking. | `GET /metrics`; `GET /.well-known/security.txt`. | Frontend/mobile clients need no change: do not call `/metrics` from app clients or reuse end-user tokens. Monitoring scrapers must send the operator-configured metrics Bearer credential. | Implemented (S3.8) |

### 3.7 Real-time streams and telemetry

| Ref | Change | Impact | Affected endpoints / events | Required client action / migration note | Status |
|---|---|---|---|---|---|
| `RT-1` | All three live SSE routes send single-valued `X-Accel-Buffering: no` and a jittered SSE `retry:` of 3000–6000 ms on stream open/initial snapshot. A reconnect-warning event `event: reconnect` is sent 60–75 seconds before JWT expiry and when the live map needs a resync. | Non-breaking / Additive. | `GET /api/v1/vehicle-tracking/live`; `GET /api/v1/vehicle-tracking/pings/live`; `GET /api/v1/sync/live`. | Honor the server-provided retry delay instead of hardcoding one. On `event: reconnect`, refresh the access token if needed, close the previous stream, and reconnect; expect a fresh live-map snapshot. Do not treat `reconnect` as an error. | Implemented |
| `RT-2` | Telemetry points accept optional `clientEventId` (UUID string) and `sequence` (non-negative `Long`). Retried points with the same `clientEventId` are deduplicated; `sequence` breaks ties within the same `recordedAt`. Out-of-order/offline batches are validated chronologically and persisted to history without moving live map pins backwards. Invalid UUID/negative sequence → `400 VALIDATION_FAILED` with a field pointer. | Non-breaking / Additive. | `POST /api/v1/vehicle-tracking/telemetry`; `TelemetryPointDto` in `points[]`. | Populate `clientEventId` for retry dedupe and a non-negative `sequence` for deterministic ordering. Reuse the same `clientEventId` when retrying the same point. Keep `recordedAt` as an ISO-8601 UTC instant. | Implemented |
| `RT-3` | Per-user SSE cap is **6 concurrent streams shared across all three** `/live` routes; exceeding it returns `429 TOO_MANY_SSE_CONNECTIONS` (ProblemDetails). Session revocation now closes affected streams promptly on logout, logout-all, account deletion, password-reset completion, and refresh-token reuse detection; streams also end at token expiry. | Breaking for clients opening many streams; additive protection. | All three `GET .../live` routes; logout, logout-all, delete-account, password reset completion, refresh-token reuse. | Keep at most six streams per user total. Close previous `EventSource`/fetch streams before reconnecting; on `429` apply backoff and no tight retry loop. After a revocation/expiry close, do not reconnect with the same access token; re-authenticate or refresh as appropriate and reconnect with a new stream. | Implemented (legacy item 6; no separate §5 ledger row) |
| `RT-4` | Live-map query quantization and coordinate precision: query `lat`/`lon` snap to a `0.01°` grid (~1.1 km); `radiusKm` snaps up to tiers `5`, `10`, `15`, `25` km (default `5`, max `25`). Broadcast coordinates are rounded to 4 decimal places (~11 m). | Behavioral / Low-breaking. | `GET /api/v1/vehicle-tracking/live`. | Treat the subscribed area as the snapped center and snapped radius tier, not the exact submitted request. Expect rounded coordinates in `positions[]`. The `snapshot`/`updates` payloads still use `VehicleLocationBatchResponseDto` and Long vehicle/offline IDs. | Implemented (legacy item 7; no separate §5 ledger row) |
| `RT-5` | SSE `Cache-Control` is now exactly one combined value, `no-store, private, no-cache, no-transform`, on all three `/live` routes. This supersedes the earlier appended `no-cache, no-transform` value from Segment 2. | Non-breaking / Low-breaking (clients or proxies comparing an exact header). | All three `GET .../live` routes. | Expect one combined header value; do not append another `Cache-Control` in a client/proxy. Continue to require `X-Accel-Buffering: no`-style unbuffered streaming. Do not cache streams. | Implemented (S4.8) |

### 3.8 Reconciliation with the older security handoff

The older [security contract handoff](frontend-security-contract-changes-handoff.md) is superseded. It has no separate Section 5 ledger row for legacy items 1–4, 6–8, or 10; those behaviors are still part of the canonical client contract and are recorded above. Its statements that conflict with later slices resolve as follows.

| Legacy item | Status | Resolution / where to follow |
|---|---|---|
| 1. Email verification | Updated by S4.5 and the error model | POST + fragment link remain, but success is **204**, not 200; error bodies are ProblemDetails. Follow `AUTH-1`, `API-2`, `API-5`. |
| 2. Uniform login error | Current; error shape updated | `401 INVALID_CREDENTIALS` for locked accounts remains; `429 RATE_LIMITED` still applies to rate limiting. Follow `AUTH-2` and `API-2`. |
| 3. Password-reset validation | Current | Success is exactly `{"valid":true}`; errors are ProblemDetails. Follow `AUTH-3`. |
| 4. Password reset on locked accounts | Current | Locked accounts can request/complete reset; success clears lockout. Follow `AUTH-4`. |
| 5. Buyer verified-email gate | Current (ledger S3.4) | `403 EMAIL_NOT_VERIFIED` is a ProblemDetails response. Follow `AUTH-6`. |
| 6. SSE connection caps and revocation | Current; no separate ledger row | Six shared streams per user, `429 TOO_MANY_SSE_CONNECTIONS` ProblemDetails, prompt revocation closure. Follow `RT-3`. |
| 7. Live-map quantization and precision | Current; no separate ledger row | Query snapping and 4-decimal broadcast coordinates. Follow `RT-4`. |
| 8. Vehicle details/picture scoping | Current; no separate ledger row | Non-members get `404 VEHICLE_NOT_FOUND` for non-public vehicles; picture response is an attachment. Follow `VEH-2` and `VEH-4`. |
| 9. `pictureUrl` validation | Current (ledger S3.4) | Stricter public-HTTPS validation; errors now ProblemDetails `400 VALIDATION_FAILED` with pointer. Follow `VEH-1`. |
| 10. CORS, caching headers, Swagger | Partially superseded by S4 | Removing `Access-Control-Allow-Credentials` and disabling Swagger/OpenAPI in production remain. The blanket "`Cache-Control: no-store, private` on API responses" is only the default; SSE, pictures, and conditional GETs now have endpoint-specific rules. See `HTTP-6`, `CACHE-1`, `API-3`, `VEH-4`, `RT-5`, and §2.2. |
| 11. Device installation unregistration | Current (ledger S3.6b) | New unregister body route and numeric-ID DELETE; errors are ProblemDetails. Follow `DEV-1`. |
| 12. Proximity push PII minimization | Current (ledger S3.7) | `savedLocationLabel` removed; resolve locally from `savedLocationId` using paginated saved-locations. Follow `DEV-2`. |

The older handoff also did not cover the other Segment 1–4 ledger changes: Long IDs and UTC timestamp wire rules, SSE retry/reconnect headers, optional telemetry fields, fail-closed role guards, the image pixel cap, metrics/security.txt, idempotency, ProblemDetails, ETags, pagination/sync, 204/Location, CurrentUser/PatchField, HTTP semantics, or S4.8. All are in §2–§3 above.

## Appendix A — Ledger coverage map (Segments 1–4)

All 20 rows in `docs/modernization-plan.md` Section 5 (Segments 1–4, including S4.9) are covered by the refs below.

| # | Ledger change | Guide refs |
|---|---|---|
| 1 | 64-bit IDs across DTOs, path params, JWT `userId`, SSE | `ID-1` |
| 2 | Timezone-aware timestamp storage; ISO-8601 UTC wire format unchanged | `ID-2` |
| 3 | SSE cache/`X-Accel-Buffering`/jittered retry/reconnect warning | `RT-1`, `RT-5`, `CACHE-1` |
| 4 | Telemetry optional `clientEventId`/`sequence`; offline ordering | `RT-2` |
| 5 | Fail-closed structural role wrappers | `AUTH-5` |
| 6 | Verified-buyer email gate on vehicle reads, picture, ping, live map | `AUTH-6` |
| 7 | `pictureUrl` public-HTTPS validation | `VEH-1` |
| 8 | Image pixel cap (40 MP → 16 MP) | `VEH-3` |
| 9 | Device-installation unregister route replacement | `DEV-1` |
| 10 | FCM `savedLocationLabel` removal; one-time token retention | `DEV-2` |
| 11 | Metrics Bearer auth; `/.well-known/security.txt` | `OPS-1` |
| 12 | Scoped idempotency; required keys; replay/409/422 behavior | `API-1` |
| 13 | RFC 9457 ProblemDetails everywhere | `API-2` |
| 14 | ETag / `If-Match` / `If-None-Match`; new company detail GET | `API-3`, `CACHE-1`, `VEH-4` |
| 15 | Opaque pagination; sync cursor/limit validation | `API-4` |
| 16 | 204 for empty action POSTs; `Location` on 201s | `API-5` |
| 17 | CurrentUser `id` Long; three-state PATCH fields; `clearPictureUrl` removal | `API-6` |
| 18 | HTTP semantics (`405`/`415`/`406`/`425`), strict JSON, RateLimit, `X-Device-Id`, picture prefix/cache | `HTTP-1`, `HTTP-2`, `HTTP-3`, `HTTP-5`, `HTTP-6`, `VEH-4`, `CACHE-1` |
| 19 | S4.8 combined SSE `Cache-Control`; per-user `UPLOAD_LIMIT` | `RT-5`, `HTTP-4`, `CACHE-1` |
| 20 | S4.9 OpenAPI 3.1.0; self-hosted dev-only Swagger UI 5.36.0; OpenAPI governance tests; `/live` SSE routes explicitly GET-only (`405` + `Allow` for non-GET) | Top contract note, §2.4, `HTTP-1`, `HTTP-6` |

**S4.9 coverage note:** The machine-readable contract is OpenAPI 3.1.0. Swagger UI 5.36.0 is self-hosted and available only outside production (dev-only); `/openapi.json` is likewise disabled in production. OpenAPI governance tests cover the specification (version, references, operation IDs, path parameters, route parity, and ProblemDetails error responses). All three `/live` SSE routes are explicitly GET-only: non-GET methods receive `405 Method Not Allowed` with `Allow`, while GET streaming behavior and lifecycle are unchanged. See the top contract note, §2.4, `HTTP-1`, and `HTTP-6`.

Legacy security-handoff items 1–12: see §3.8 for current status, reconciliation, and refs.
