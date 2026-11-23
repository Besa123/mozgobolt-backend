# Backend Agent Handoff: Vendor Contract Gaps

**Reviewed:** 2026-11-23  
**Audience:** Backend implementation agent  
**Scope:** Vendor onboarding, company/fleet/team management, shift lifecycle, contact privacy, and
the backend dependencies of multi-device recovery. Buyer Pings and ping delivery are excluded.

## Source boundary

This handoff was produced from the frontend checkout. Backend route/service source and deployed
API access were not available here. Treat the backend repo's routes, DTOs, services, configuration,
and tests as authoritative; verify each contract-level item below before changing code. The current
contract reference is
`field-notes/vendor/vendor-registration-onboarding-agent-brief.md`; the vehicle-availability
contract note is historical and points back to that brief. Frontend paths below are relative to
`Besa123/ShelfLife-Frontend`. This is a static review; no backend tests or live API calls were run.
The dated backend verification update below supersedes the original `Required` actions where it
records a completed backend fix; it does not assert frontend implementation.

## Prioritized backend work

The P1/P2 items below preserve the frontend review as written. Use the backend verification update
near the end of this file for current backend status.

### P1 — Make active-assignment replacement conditional

**Observed contract:** `POST /api/v1/vehicles/{id}/link` accepts sharing consent and, when the
vendor is linked to a different vehicle, ends that assignment and starts the new one. The request
does not identify which active assignment the client expects to replace
(brief §5.6 and §7, “Current-assignment refresh policy”).

**Required:** Before replacing an assignment, require an expected current assignment ID/version
(including an explicit “none” case) and compare it atomically with server state. On mismatch, return
a conflict without ending or creating an assignment. Preserve same-vehicle retry behavior and the
existing “vehicle already assigned” conflict. A retry where the caller is already linked to the
requested vehicle should still return the existing assignment without changing its stored consent,
as the current contract specifies.

**Tests:** No current assignment; matching expected assignment; stale expected assignment after a
second device changed it; same-target retry after a successful switch; target vehicle
claimed/archived concurrently. Update request/response DTOs, OpenAPI, and frontend contract tests
together.

**Product alignment:** The shift BRD says the vendor must end the current shift before starting
another, while the current frontend asks for confirmation and then performs a one-step switch
(`field-notes/vendor/vendor_app_shell_shift_flow_business_requirements.md:64-66`,
`features/feature-company/src/commonMain/kotlin/com/mozgobolt/company/presentation/dashboard/VendorDashboardShiftReducer.kt:77-97`,
`features/feature-company/src/commonMain/composeResources/values-en/strings.xml:112`). Confirm
which behavior is the contract before changing switch semantics. The conditional request is needed
either way to prevent a stale confirmation from ending a different shift.

### P1 — Make contact visibility updates fail safe

**Observed contract:** The contact endpoint is a full replacement, but the brief says omitted
visibility booleans default to `true` (§4.5). The current frontend sends all eight contact/value
and visibility fields explicitly
(`core/core-api/src/commonMain/kotlin/com/mozgobolt/api/auth/remote/ContactInfoApi.kt:22-32`);
this protects the current client, not future or partial clients.

**Required:** Make all visibility flags required, or default omitted flags to `false`. Do not let an
omitted field opt a phone number, messaging account, or other contact channel into public sharing.

**Tests:** Omitted flags cannot make a channel visible; explicitly visible channels remain visible;
explicitly hidden channels remain hidden; clearing a value does not expose it.

### P1 — Verify the admin force-end endpoint and its side effects

**Observed contract:** The shift BRD gives admins the ability to force-end another vendor's shift.
The backend brief documents admin-only
`POST /api/v1/vehicles/{id}/assignments/end-active` (§5.6). The frontend checkout has no client
method for this endpoint; archiving is disabled while a shift is active, and the UI tells the admin
to end the shift first.

**Required:** In the backend repo, verify that the route exists and enforces vendor role plus admin
membership in the vehicle's company. Confirm that it ends only the current assignment for that
vehicle, removes the vehicle from live tracking, and emits the assignment sync change. If any of
these are missing, implement them. Coordinate a separate frontend task for the control and
confirmation; do not treat member removal or vehicle archive as equivalent to a standalone stop.

**Tests:** Authorized admin; non-admin/member forbidden; no active assignment; wrong-company admin;
live-map removal and sync event after a successful stop.

### P1 — Verify sync events for remote vendor changes

**Observed contract:** The brief documents `GET /api/v1/sync` and `/sync/live` as cursor pages and
change hints, not entity snapshots (§5.13). Vendor-relevant events include company, membership,
vehicle, and assignment changes.

**Required:** Verify that remote shift end, member removal/leave, vehicle archive, and company
deletion emit the expected user-scoped events. Ensure `/sync/live` only signals that a page should
be pulled and that deletion events are available to every affected member. Preserve cursor
semantics and do not send private location history in sync events.

**Coordination:** The frontend checkout has no sync client or cursor consumer. Backend event
coverage alone will not make an already-open vendor screen update; coordinate the frontend consumer
as a separate task.

**Minimal frontend consumer contract:** Treat `/sync/live` `changed` events as wake-up hints, page
`/sync?since=cursor`, coalesce the entity types in each page, then refetch authoritative endpoints
once per affected surface. Do not copy event hints into a second entity cache:

- `COMPANY` or `COMPANY_MEMBERSHIP`: refresh `GET /companies` and
  `GET /vehicles/assignments/me`; refresh the selected company's members if the Team view is open.
  If the changed company is the selected admin company, reload its invite code when that surface is
  visible.
- `VEHICLE` or `VEHICLE_ASSIGNMENT`: refresh the active assignment and the selected company's
  `GET /companies/{id}/vehicles`; if the Team view is open, reload members because
  `hasActiveShiftInCompany` can change with assignments.
- Persist `nextCursor` only after the relevant refreshes succeed. On reconnect or app resume, pull
  from the last applied cursor before declaring the view current.

The events are not entity snapshots. The selected-company refresh may be a harmless extra request
when the changed vehicle belongs to another membership; defer other companies' fleet refresh until
the user selects them. Avoid adding company IDs, entity snapshots, or a generic sync state layer
unless backend tests show the existing event shape cannot support these refreshes.

### P2 — Reconcile OpenAPI with registered routes and DTOs

The original frontend review observed that the hand-maintained OpenAPI document omitted
`POST /api/v1/auth/delete-account` and omits `sharesLocationWithCustomers` from the active-assignment
schema (brief lines 86-90). The backend verification update below records the current OpenAPI
status.

## Backend verification update — 2026-11-24

The backend source and focused tests were checked against the findings above. This records backend status only; the
frontend still needs to implement the sync consumer and corresponding UI behavior.

| Finding | Backend status | Evidence |
|---|---|---|
| Conditional active-assignment replacement | **implemented** | `LinkVehicleRequestDto.kt`, `VehicleAssignmentLinker.kt`; `VehicleAssignmentRoutesTest.kt`, `VehicleAssignmentServiceRealDatabaseTest.kt`, `VehicleAssignmentArchiveRaceRealDatabaseTest.kt` |
| Fail-safe contact visibility defaults | **implemented** | `UpdateContactInfoRequestDto.kt`; `ContactInfoRouteTest.kt`, `UserServiceContactInfoTest.kt` |
| Admin force-end route and sync effects | **already implemented** | `VehicleAssignmentRoutes.kt`, `VehicleAssignmentServiceI.kt`; `VehicleAssignmentRoutesTest.kt`, `VehicleAssignmentServiceRealDatabaseTest.kt` |
| User-scoped sync events for remote vendor changes | **implemented** | `SyncServiceI.kt`, company/vehicle/assignment services; `SyncFanOutStressRealDatabaseTest.kt`, `CompanyAssignmentSyncRealDatabaseTest.kt`, `UserProfileSyncRealDatabaseTest.kt`, `PostgresNotifyListenerTest.kt` |
| OpenAPI route/DTO reconciliation | **implemented** | `src/main/resources/openapi/documentation.json`, JSON syntax validation, `RoutingWiringTest.kt` |

The stale-assignment guard does not change the existing one-step link-and-switch behavior. Whether the UI must require
an explicit end before linking another vehicle remains a product decision. Contact updates remain full replacements:
omitted visibility flags default to private, while omitted contact values clear those values. Sync hints remain
at-least-once wake-ups; the cursor endpoint is authoritative. Buyer Pings remain out of scope.

## Product decisions — do not implement without confirmation

- **Vehicle-picture access:** The brief describes picture reads for any authenticated user on any
  non-archived vehicle, independent of company membership and shift-sharing consent (§5.9, §7).
  This is described as the selected open-marketplace policy. Keep it only if product/privacy
  owners confirm; otherwise scope picture reads to membership or an active public shift.
- **Archive and media retention:** The documented API has no unarchive or hard-delete route and
  retains archived vehicle picture objects (§5.9, §7). Decide whether archive is intentionally
  irreversible and when archived pictures should be erased. The frontend offers no restore path.
- **Telemetry history:** The original 2026-11-23 review described an in-memory history queue; that
  description is superseded by backend verification on 2026-11-30. Points surviving timestamp and
  plausibility filters are now staged in a durable PostgreSQL outbox before `202 Accepted`, then
  moved to the history table by a worker. The response still has no per-point outcome, live-map
  delivery remains volatile, and there is no vendor history-read endpoint (§5.10). The current UI
  does not promise route history. If route replay or proof of route is required, define read/export
  semantics and retention before adding UI.
- **Email verification:** Registration/resend confirm an outbox request, not inbox delivery; browser
  verification redirects to `/` without a designed result screen (§4.1-4.2, §7). Keep the current
  soft-verification policy; the BRD permits unverified sign-in. Add delivery observability or an
  app-facing result contract only if product requires those guarantees.
- **Company discovery and account profile:** Company joining is invite-code-only; account role is
  one of `BUYER` or `VENDOR`; name/email editing and role switching have no API. These match the
  current BRD/mocks. Do not add endpoints unless product changes those requirements.
- **Vehicle labels:** The backend cannot update a vehicle label, and the current UI treats it as
  immutable. This matches the BRD. Add label editing only with a revised contract and validation.

## Existing frontend contracts to preserve

- Fleet DTOs carry explicit `availability` and `currentDriverName`; the mapper validates the pair
  rather than inferring availability from contacts or consent
  (`core/core-api/src/commonMain/kotlin/com/mozgobolt/api/company/remote/CompanyVehicleDtos.kt:34-50`,
  `core/core-api/src/commonMain/kotlin/com/mozgobolt/api/company/repository/CompanyVehicleMapping.kt:23-50`).
- Admin member responses carry `hasActiveShiftInCompany`; the frontend rejects a missing admin
  value and warns only when it is `true`
  (`core/core-api/src/commonMain/kotlin/com/mozgobolt/api/company/remote/CompanyDtos.kt:40-46`,
  `features/feature-company/src/commonMain/kotlin/com/mozgobolt/company/presentation/members/CompanyMembersSystemReducer.kt:154-156`).
- Company create/join/invite regeneration and vehicle creation send `Idempotency-Key`; the
  onboarding state retains keys across ambiguous retries.
- Contact updates send all visibility flags explicitly. The current registration completion copy
  says an email was attempted, allows sign-in while unverified, and does not claim delivery.

## Excluded

Buyer Pings, ping replay/history, and notification-inbox behavior are outside this handoff. No
backend implementation status is asserted until the backend repo's route and service tests are
checked.
