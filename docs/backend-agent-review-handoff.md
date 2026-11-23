# Backend Agent Handoff: Vendor API Contract Review

**Reviewed:** 2026-11-06  
**Primary brief:** `field-notes/vendor/vendor-registration-onboarding-agent-brief.md`

This is a contract/documentation review against the frontend repository. The backend implementation is not present
here, so the items below are questions to verify against backend source, not confirmed vulnerabilities.

## P1: Resolve the shift location-sharing contract

The brief's shift-link contract in section 5.6 says `POST /api/v1/vehicles/{id}/link` has no request body and shows an
assignment response without a sharing flag. The frontend currently sends
`{"shareLocationWithCustomers": true|false}` and expects `sharesLocationWithCustomers` from both the link result and
`GET /api/v1/vehicles/assignments/me`.

Please confirm whether the backend accepts and persists this consent flag, returns it from both operations, and only
publishes locations to the live feed when sharing is enabled. If the backend does not support that behavior, align the
frontend and product contract before shipping; do not imply that a user's sharing choice was honored when it was not.

Relevant frontend files:

- `core/core-api/src/commonMain/kotlin/com/mozgobolt/api/company/remote/CompanyVehicleApi.kt`
- `core/core-api/src/commonMain/kotlin/com/mozgobolt/api/company/remote/CompanyVehicleDtos.kt`
- `core/core-api/src/commonMain/kotlin/com/mozgobolt/api/company/repository/DefaultCompanyVehicleRepository.kt`
- `core/core-api/src/commonTest/kotlin/com/mozgobolt/api/company/remote/CompanyVehicleApiTest.kt`

## P1: Confirm authorization for the live-location feed

Section 5.10 says either authenticated role can subscribe, `scope=all` returns a nationwide feed, and `scope=nearby`
uses client-supplied coordinates with a radius up to 25 km. Since precise vendor location is sensitive, please confirm
that nationwide and arbitrary-coordinate queries are intentionally available to every signed-in account. If not,
restrict the scope or enforce the intended privacy policy server-side; a safe client default alone is not an access
control.

This is a privacy-policy question, not a confirmed vulnerability; the backend source was not available for verification.

## P2: Clarify invite-code retrieval

The brief says `GET /api/v1/companies` returns membership roles but no invite codes; create and regenerate responses
return a code. There is no documented read-current-code endpoint. Please confirm the intended UX:

- If admins must be able to retrieve the current code after returning to the app, add an admin-only read contract.
- Otherwise, state clearly that the code is shown only after create/regenerate and that regeneration invalidates the
  previous code.

`docs/vendor/kmp_master_agent_prompt_v4.md` currently implies that the company list returns an invite code for admins
and `null` for members. That conflicts with the fuller brief, which says the list omits the code for everyone.

## P2: Confirm vehicle-picture visibility and production scanning

Section 5.9 says `GET /api/v1/vehicles/{id}/picture` is available to any authenticated user. Please confirm this is the
intended visibility policy for vehicle images; otherwise, scope access to the same public/listing or company-membership
rules as the associated vehicle.

The brief also says ClamAV is disabled in the example configuration while image re-encoding/sanitization remains
enabled. Please confirm whether production enables scanning or explicitly accepts the sanitizer-only policy, including
the expected behavior when scanning is unavailable.

## P2: Clarify location-data retention wording

Section 5.10 calls the telemetry history store a “durable-history buffer” but also says it is in-memory, bounded, and
may drop points when full. Please clarify whether this is only transient live-session history, how long points remain,
and what clears them. The client should not imply durable retention or per-point persistence based on `202 Accepted`.

## Documentation corrections

1. The primary brief links to `registration-and-first-run-flow.md`, but that file is not present in this repository.
   Add it or replace the link with the correct location.
2. The brief's frontend-status notes are stale:
   - Section 5.3 says the frontend does not call `GET /api/v1/companies`; `CompanyApi.loadMemberships()` and
     `DefaultCompanyMembershipRepository` now do.
   - Section 7 says the current-account DTO lacks `emailVerified` and `contactInfo`; the current DTO and mapping include
     those fields.
   - Section 7 says the frontend must wire `GET /api/v1/vehicles/assignments/me`; `CompanyVehicleApi` and
     `DefaultCompanyVehicleRepository` now call it.
   Update these as completed frontend integrations or remove them from the current backend-gap list.
3. Keep `field-notes/vendor/vendor-registration-onboarding-agent-brief.md` as the full vendor contract. The shorter
   `docs/vendor/vendor-registration-onboarding-agent-brief.md` is scoped to registration/onboarding and does not cover
   the later vehicle-picture, tracking, ping, push, and sync sections; do not pass it off as the complete vendor API
   reference.

## Endpoint coverage and frontend boundary

The full brief already documents company/fleet, shift, telemetry, live-location, buyer-ping, device-registration, and
sync endpoints. It explicitly records that location history and ping history are unavailable. The frontend currently
has clients for company listing, current assignment, and telemetry; I did not find client calls for the live-location,
ping-live, or sync endpoints. Those appear to be frontend integration work, not missing backend routes, if those flows
are in scope.

The brief already documents several useful protections: role/membership checks, rate limits, idempotent retry rules,
server-derived vehicle assignment for telemetry, coarsened buyer-ping coordinates, and privacy-limited member summaries.
