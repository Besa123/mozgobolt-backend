# Registration and First-Run Flow

Designer handoff for the mobile app experience from welcome through the first role-specific landing page. This is based on the product direction in [design-brief.md](design-brief.md) and the current backend API. The scope stops at first-run onboarding; it does not specify every post-landing feature.

**Backend contract checked:** 2026-12-14 against this repository's registered routes and DTOs. Frontend implementation status is not assessed here.

## Product context

MozgoBolt helps buyers find mobile vendors nearby. Vendors drive a company's vehicle during a shift, and buyers see active vehicles on a live map.

- A buyer's home screen is the nearby live map.
- A vendor's home screen is a company and shift dashboard.
- Company admin is a membership role within a company, not a separate signup type.
- Each account has one role, `BUYER` or `VENDOR`, selected at registration. The backend has no add-role or role-switch endpoint; supporting both modes for one account requires a backend contract change.

## Design goals

- Keep one authentication flow, but treat the signup role as the account's current and only role, not a temporary intent or mode.
- Ask for permissions when their purpose is clear. Ask buyers for location when opening the map and vendors when starting a shift.
- Keep buyer signup minimal. Do not ask buyers for vendor contact or company details.
- Make vendor contact methods optional and independently controllable. Do not require public contact information to create an account.
- The buyer live feed supports nearby search only; do not design a nationwide `scope=all` mode against the current API.
- Do not include billing, subscription selection, or company-picture setup in registration. These are not supported in the current product.

## Suggested first-run flow against the current API

### 1. Welcome and intent

Show two clear starting actions:

- **Find nearby vendors**
- **Drive or manage a vendor vehicle**

Include a separate **Log in** action. The selected path determines the role sent at signup (`BUYER` or `VENDOR`); it is not just a temporary intent. Do not promise or show role switching as backend-supported.

### 2. Shared account creation

Use the same account form for either role:

- Name
- Email
- Password
- Role (`BUYER` or `VENDOR`), selected from the chosen entry action

Do not require company details or contact channels here. Contact fields are optional at registration; vendors can add phone, WhatsApp, Viber, or Messenger later, with each visibility preference explicitly controlled.

### 3. Email verification and login

After signup, show a **Check your email** screen with a clear instruction to open the verification link and return to the app. Registration and email verification return no auth tokens. Login is allowed before email verification, so verification is not a backend-enforced barrier to onboarding.

The screen should include a path back to login. Browser verification requests with a token redirect to `/` after success or token-validation failure and do not provide a result screen or retain the token in the URL; a missing token returns `400 MISSING_TOKEN`. Resending requires the user to sign in first, invalidates the previous verification token, and does not confirm email delivery.

### 4. Buyer setup and landing page

On the first map entry, explain that location is used to find nearby vendors, then request location permission. If permission is declined, provide a useful recovery path such as retrying permission or choosing a map center. The API trusts the submitted map center; it does not verify OS permission or bind coordinates to the buyer's actual location.

Land on the live map using `scope=nearby`, which requires `lat` and `lon`; `radiusKm` defaults to 5 and is capped at 25. `scope=all` is rejected; there is no nationwide feed. Keep any first-use tips lightweight: how to open a vehicle, contact its driver when details are available, ping it, and favorite its company.

### 5. Vendor setup and landing page

After login, offer three choices to a `VENDOR` account:

- **Join a company** with an invite code
- **Create a company** with a company name
- **Do this later**

Joining should feel short: enter or paste the invite code, then show a confirmation. Creating should ask only for the company name, then confirm that the company is ready and offer the invite code to share. The creator becomes an admin; a person who joins becomes a member.

Allow vendors who defer company setup to reach the vendor home in an empty state with clear **Create company** and **Join company** actions. The vendor landing page should orient around company membership, available vehicles, and shift status. If the user is an admin and there are no vehicles, offer **Add your first vehicle**. Ask for location permission when the user starts driving, not at account creation.

Any company member may start a shift, but only an admin can add vehicles. A vendor has at most one active assignment globally. Starting a shift requires an explicit customer-sharing choice and `expectedCurrentAssignmentId` (including explicit `null` when no assignment is active); switching vehicles ends the previous assignment only if that expected ID still matches, and the active assignment is bound to the login session that created it. Vendor contact setup can be offered from the vendor home or when starting the first shift. Present each contact channel independently, default it to hidden, and allow the user to skip.

## Early endpoint map

All endpoints below are under `/api/v1`.

| User action | Endpoint | Current behavior and design implication |
|---|---|---|
| Create account | `POST /auth/register` | Requires name, email, password, and a `BUYER` or `VENDOR` role. Returns `201` with an empty body and no tokens. A verification email is queued, but delivery is not confirmed. Optional contact fields are accepted. |
| Verify email | `POST /auth/verify-email` | Accepts JSON `{"token":"..."}` (extracted client-side from `/verify-email#token=...`). On a valid token, marks the email verified and returns `200 OK` with no auth tokens. Unverified buyers can still sign in, call `GET /auth/me`, and `POST /auth/resend-verification`, but receive `403 EMAIL_NOT_VERIFIED` on `GET /vehicle-tracking/live`. |
| Log in | `POST /auth/login` | Returns access and refresh tokens. Unverified users can log in. |
| Read current account | `GET /auth/me` | Authenticated. Returns the current user's string ID, email, name, role, `emailVerified`, and a nested `contactInfo` object with all contact values and visibility flags; it does not return company memberships or current shift. |
| Resend verification | `POST /auth/resend-verification` | Requires authentication. The user must log in before the app can call it; resending invalidates prior verification tokens and does not confirm delivery. |
| Create a company | `POST /companies` | Vendor-only. Creator is added as company admin; response includes the company and invite code. |
| Join a company | `POST /companies/join` | Vendor-only. Invite-code join adds the user as a company member; the response omits `inviteCode`, which the client must default to `null`. Reuse `Idempotency-Key` on uncertain retries. |
| List my companies | `GET /companies` | Vendor-only. Returns the signed-in vendor's company IDs, names, and per-company `membershipRole`; invite codes are not included. |
| List company members | `GET /companies/{id}/members` | Vendor-only, company-member access. Returns member IDs, display names, and roles; admins also receive each member's `hasActiveShiftInCompany` boolean. Ordinary members do not receive that field; no email addresses are returned. |
| List company vehicles | `GET /companies/{id}/vehicles` | Vendor-only, company-member access. Returns unarchived vehicles with explicit `AVAILABLE`/`IN_USE` status and the current driver's display name; private shifts count as `IN_USE`. The status is a snapshot, and starting a shift remains subject to the link endpoint's conflict response. |
| Restore current shift | `GET /vehicles/assignments/me` | Vendor-only. Returns `{ "activeAssignment": null }` when not linked, otherwise the assignment ID, vehicle/company IDs, vehicle label, license plate, sharing consent, and `canSubmitTelemetry`. |
| Update contact sharing | `PATCH /users/me/contact-info` | Full-replace request: send the desired state of every contact field and visibility flag. |
| Show nearby vehicles | `GET /vehicle-tracking/live?scope=nearby&lat=...&lon=...&radiusKm=5` | Buyer-only SSE feed. `lat` and `lon` are required; radius defaults to 5 km and is capped at 25 km. `scope=all` is rejected. |
| Add a vehicle | `POST /companies/{id}/vehicles` | Vendor-only and requires company admin permission. Relevant to the new-company empty state. |
| Start or switch a shift | `POST /vehicles/{id}/link` | Vendor-only; requires `shareLocationWithCustomers` and `expectedCurrentAssignmentId` (explicit `null` when unlinked). A stale assignment returns `409 STALE_ASSIGNMENT`; linking a different vehicle ends the current shift only when the expected ID still matches. |
| End a shift | `POST /vehicles/{id}/unlink` or `POST /vehicles/{id}/assignments/end-active` | A vendor can unlink their active shift; a company admin can force-end the vehicle's active assignment. Request location permission when tracking starts, not during signup. |

## Landing-page states to cover

### Buyer

- Location permission not yet requested
- Permission denied, with a recovery path
- Nearby vehicles loading or none currently available
- Nearby vehicles available
- Map center selection within the nearby-only API contract

### Vendor

- No company yet
- Company joined or created, but no vehicles available
- Vehicle available and no active shift
- Active shift
- More than one company, with a clear company context or selector

The company and vehicle empty states matter: registration does not create a company or vehicle automatically, and a vendor may choose to set up a company later.

## Backend constraints and decisions

### One role today, overlapping roles in the product brief

The current API requires one `BUYER` or `VENDOR` role at registration. The user table stores one role, the access token carries one role claim, and role-guarded endpoints reject the other role. There is no role-switch or add-role endpoint.

If the product requires the same person to be both buyer and vendor, that needs a backend account/authorization change. Do not model it as a frontend-only mode switch or imply that the current account can change roles.

Company admin/member is separate from this account-role limitation: it is a role within an individual company.

### Email verification is not enforced at login

The backend has email verification, but login does not currently reject an unverified account. If verification should be a hard gate before the landing page, enforce it in the backend as well as in the UI. Otherwise, design an in-app reminder rather than presenting verification as a security-enforced block.

### Returning-user bootstrap

Login returns tokens only. The authenticated `GET /auth/me` endpoint returns the basic current-account profile,
email-verification state, and nested contact values/visibility flags. Vendor-only `GET /companies` returns the
signed-in vendor's memberships and per-company roles; `GET /vehicles/assignments/me` independently returns the
current active shift or an explicit null state. Call all three during vendor bootstrap; treat a failed read as unknown,
not as an empty list or no active shift. `/sync` returns change-event metadata, not an authoritative assignment
snapshot.

## Open design decisions

1. Should email verification block access to the map and vendor setup, or be a reminder until the backend enforces it?
2. Can vendor setup be skipped until later? The suggested flow says yes.
3. If users must be both buyer and vendor, what backend account/authorization contract should replace the current single role?
4. What should a buyer see if location is denied: retry permission, manually choose a map center, or both?
