# Frontend Security Contract Changes — Agent-to-Agent Handoff

> **Superseded by [Frontend Modernization Contract Handoff — Segments 1–4](frontend-modernization-contract-handoff.md).** This security-only handoff is retained for history. The canonical guide also covers all Segment 1–4 contract changes and resolves the contradictions in this file: email verification success is `204 No Content`, all errors use RFC 9457 `application/problem+json`, and the blanket cache guidance is replaced by endpoint-specific ETag/SSE/picture rules.

**Date:** 2026-12-14  
**Source of truth:** `mozgokofa` backend (`docs/backend-skills/evals/pillar1-hydrogen-eval.md` + `pillar1-hydrogen-review-round1.md`)

---

## 1. Breaking & Behavioral Contract Changes

1. **Email Verification (`POST /api/v1/auth/verify-email` replaces `GET`)**
   - **Old:** `GET /api/v1/auth/verify-email?token=...` (and email link pointed to `/api/v1/auth/verify-email?token=...`).
   - **New:** `POST /api/v1/auth/verify-email` with JSON body `{"token":"..."}` (`Content-Type: application/json`).
   - **Email Link:** Verification emails now link to `${baseUrl}/verify-email#token=<token>` (URL fragment, matching password reset `/reset#token=<token>`).
   - **Responses:** `200 OK` (no body), `400 INVALID_TOKEN`, `410 EXPIRED_TOKEN`, `409 ALREADY_VERIFIED`. `GET /api/v1/auth/verify-email` is removed (`404`/`405`).

2. **Login Uniform Error (`POST /api/v1/auth/login`)**
   - **Old:** Locked accounts returned `429 {"error":"ACCOUNT_LOCKED"}`.
   - **New:** Locked accounts return uniform `401 {"error":"INVALID_CREDENTIALS"}` (anti-enumeration). Server-side progressive lockout remains enforced; `429 RATE_LIMITED` still applies for IP rate limiting.

3. **Password Reset Validation (`POST /api/v1/auth/password-reset/validate`)**
   - **Old:** `200 {"valid":true,"email":"..."}`.
   - **New:** `200 {"valid":true}` (`email` field removed).

4. **Password Reset on Locked Accounts (`POST /api/v1/auth/password-reset/request` & `/confirm`)**
   - **New:** Locked accounts can now request and complete password resets; successful reset clears any active login lockout (`429 ACCOUNT_LOCKED` is no longer returned by `/password-reset/confirm`).

5. **Buyer Verified-Email Gate (`GET /api/v1/vehicle-tracking/live`, `GET /api/v1/vehicles/{id}`, `GET /api/v1/vehicles/{id}/picture`, `POST /api/v1/vehicles/{id}/ping`)**
   - **New:** Buyers with `emailVerified == false` receive `403 {"error":"EMAIL_NOT_VERIFIED"}` before SSE upgrade, vehicle/picture lookups, or ping body validation/idempotency.
   - Vendors continue to access `GET /api/v1/vehicles/{id}` and `GET /api/v1/vehicles/{id}/picture` regardless of email verification status.
   - `POST /auth/login`, `GET /auth/me`, and `POST /auth/resend-verification` still work for unverified accounts so the UI can prompt verification and resend the email.

6. **SSE Connection Caps Across All 3 Live Streams**
   - **Endpoints:** `GET /api/v1/vehicle-tracking/live`, `GET /api/v1/vehicle-tracking/pings/live`, `GET /api/v1/sync/live`.
   - **New:** Exceeding the concurrent per-user SSE limit (`6` shared across all 3 endpoints) returns `429 {"error":"TOO_MANY_SSE_CONNECTIONS"}`.
   - **Immediate Revocation:** Streams now close immediately (not after 30s) on `/auth/logout`, `/auth/logout-all`, `/auth/delete-account`, password reset completion, and refresh-token reuse detection.

7. **Live Map Query Quantization & Coordinate Precision (`GET /api/v1/vehicle-tracking/live`)**
   - Query `(lat, lon)` snaps to a `0.01°` grid (~1.1 km) and `radiusKm` snaps up to tiers `5`, `10`, `15`, `25` km.
   - Broadcast `VehicleLocationResponseDto` coordinates are rounded to 4 decimal places (~11m street-level accuracy).

8. **Vehicle Details & Picture Scoping (`GET /api/v1/vehicles/{id}` & `/picture`)**
   - Non-company members now receive `404 VEHICLE_NOT_FOUND` for private/offline vehicles (accessible only while `sharesLocationWithCustomers == true`).
   - `GET /api/v1/vehicles/{id}/picture` now includes `Content-Disposition: attachment; filename="vehicle-<id>.jpg"`.

9. **Vehicle `pictureUrl` Validation (`POST /companies/{id}/vehicles`, `PATCH /companies/{companyId}/vehicles/{id}`)**
   - Optional `pictureUrl` must be a printable US-ASCII `https://` URL (`<= 512` chars) with no userinfo, fragment, backslash, or non-443/malformed port, and a valid public multi-label DNS host (valid RFC 3492 Punycode if `xn--*`, no IP literals, single-label hosts, or reserved/internal suffixes such as `.localhost`, `.local`, `.internal`, `.localdomain`, `.home.arpa`, `.lan`, `.corp`, `.intranet`, `.arpa`, `.onion`, `.invalid`, `.alt`, `.home`, `.private`, `metadata.goog`). Returns `400 VALIDATION_FAILED` otherwise.

10. **CORS, Caching Headers & Swagger**
    - `Access-Control-Allow-Credentials` removed (use `Authorization: Bearer <token>`, never cookie credentials).
    - `Cache-Control: no-store, private` on API responses; Swagger/OpenAPI disabled in `production`.

11. **Device Installation Unregistration (`POST /api/v1/device-installations/unregister` & `DELETE /api/v1/device-installations/{id}`)**
    - **Removed:** `DELETE /api/v1/device-installations/{installationId}` (raw FCM/APNs push tokens must not appear in URL paths or access logs).
    - **New:** `POST /api/v1/device-installations/unregister` with JSON body `{"installationId":"..."}` (`204 No Content`, `400 VALIDATION_FAILED`, `404 NOT_FOUND`), and `DELETE /api/v1/device-installations/{id}` using the numeric `id` returned by `POST /api/v1/device-installations` (`204 No Content`, `400 INVALID_DEVICE_INSTALLATION_ID`, `404 NOT_FOUND`).

12. **Proximity Alert Push Payload PII Minimization (FCM `PROXIMITY_ALERT`)**
    - **Removed:** `savedLocationLabel` from the FCM `PROXIMITY_ALERT` data payload (free-text user labels such as `"Home"` are no longer sent through third-party FCM/APNs push relays).
    - **New payload fields:** `type=PROXIMITY_ALERT`, `companyId`, `vehicleId`, and `savedLocationId` (strings). Clients should resolve the saved-location label locally from `savedLocationId` (e.g., via `GET /api/v1/saved-locations`).

---

## 2. Frontend Action Required Checklist

- [ ] Add a `/verify-email` frontend route that parses `#token=...` from `window.location.hash` and submits `POST /api/v1/auth/verify-email` with `{"token": ...}`.
- [ ] Remove `ACCOUNT_LOCKED` special-case UI handling on `POST /auth/login` and `/password-reset/confirm`; handle `401 INVALID_CREDENTIALS` and `429 RATE_LIMITED`.
- [ ] Remove any UI expectation of `email` in `POST /api/v1/auth/password-reset/validate` response.
- [ ] Handle `403 EMAIL_NOT_VERIFIED` on `GET /api/v1/vehicle-tracking/live`, `GET /api/v1/vehicles/{id}`, `GET /api/v1/vehicles/{id}/picture`, and `POST /api/v1/vehicles/{id}/ping` by routing/prompting the buyer to verify their email (using `GET /auth/me` + `POST /auth/resend-verification`).
- [ ] Handle `429 TOO_MANY_SSE_CONNECTIONS` on all 3 SSE streams without tight retry loops (ensure previous `EventSource` / fetch stream is closed before reconnecting).
- [ ] Ensure `fetch` / SSE requests do **not** pass `credentials: 'include'` (use `Authorization: Bearer`).
- [ ] Enforce public `https://` DNS URL validation client-side if users can input `pictureUrl` (no IP literals, internal hostnames, fragments, userinfo, or custom ports).
- [ ] Switch push-token unregistration from `DELETE /api/v1/device-installations/{installationId}` to `POST /api/v1/device-installations/unregister` (`{"installationId":"..."}`) or `DELETE /api/v1/device-installations/{id}`.
- [ ] Update `PROXIMITY_ALERT` push notification handling to stop reading `savedLocationLabel` from the FCM payload and resolve the label locally from `savedLocationId` via `GET /api/v1/saved-locations`.
