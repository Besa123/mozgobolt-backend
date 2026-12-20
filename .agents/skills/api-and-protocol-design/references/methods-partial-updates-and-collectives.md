# Standard/Custom Methods, Partial Updates & Collective Operations

## 1. Standard Methods Behavioral Contract (RFC 9110 Reconciled)
Uniform behavior across every resource multiplies predictability:
| Standard Method | HTTP Binding | Request / Response | Mandatory Invariants |
|---|---|---|---|
| **Get** | `GET /col/{id}` | Returns resource (`200`) | Strictly safe & side-effect-free (underpins CSRF & caching). Never mutate state or trigger external calls. |
| **List** | `GET /col` | Returns `{ results, nextPageToken }` (`200`) | Always paginated from v1; filter results strictly by caller's authorization; omit exact `totalCount` (use `resultCountEstimate` if unavoidable) and avoid arbitrary global `sort` on distributed stores. |
| **Create** | `POST /col` | Body = resource DTO; returns created resource (`201 Created` + `Location`) | Strong read-your-writes consistency (immediately visible to `Get`/`List`/`Update`/`Delete`). If storage is eventually consistent, use a custom method (`:import`) or return an LRO (`202`). |
| **Update** | `PATCH /col/{id}` | Partial resource + optional `fieldMask`; returns updated resource (`200`) | Modifies ONLY requested fields; zero external side effects. Use custom methods for state transitions with side effects (e.g., `POST /emails/{id}:send`, NOT `PATCH { state: "sent" }`). |
| **Delete** | `DELETE /col/{id}` | Returns empty (`204`/`200`) or soft-deleted resource | Imperative distinction: first delete succeeds (`204`/`200`), repeat delete returns `404 Not Found` (still idempotent at the server-state level per RFC 9110 §9.2.2). |
| **Replace** *(semi-standard)* | `PUT /col/{id}` | Full resource replacement (`200`/`201`) | Overwrites entire resource (removing omitted fields). **Never replace `Create`+`Update` with `PUT` alone** (loses create-only vs. update-only intent unless paired with `If-None-Match: *` / `If-Match`, and forces client-chosen IDs). |

- **Status code precision (RFC 9110 & RFC 6585):**
  - Method unsupported for a resource **type** (e.g., `POST` on a singleton sub-resource) -> **`405 Method Not Allowed`** (+ `Allow` header), **NEVER `404`** (which falsely claims the resource does not exist). Never invent unassigned HTTP status codes (`299`, `432`, `455`).
  - Method forbidden for a specific **instance** -> `403 Forbidden` (fixable missing scope or delegated permission), or **`404 Not Found`** when concealing existence of unauthorized private resources from probing callers.
  - Missing entity referenced inside a **request body** (e.g., `POST /transfers` with nonexistent `sourceAccountId`) -> **`400`/`422 Unprocessable Content`**, NEVER `404` (which claims `/transfers` does not exist).
  - Domain-state conflicts (uniqueness violation, deleting referenced parent, already deleted, invalid transition) -> **`409 Conflict`** (RFC 9110 §15.5.10). Reserve **`412 Precondition Failed`** (RFC 9110 §15.5.13) STRICTLY for a supplied HTTP conditional header (`If-Match`, `If-None-Match`, `If-Unmodified-Since`) evaluating false, and return **`428 Precondition Required`** (RFC 6585 §3) when `If-Match` is **required** and omitted.
  - Unsupported request media type -> **`415 Unsupported Media Type`** (advertise accepted request formats via **`Accept-Post`** / **`Accept-Patch`** RFC 5789 — NEVER response `Accept`, which is a request-only header per RFC 9110 §12.5.1); unsupported response `Accept` / `Accept-Language` -> **`406 Not Acceptable`**; oversized body -> **`413 Content Too Large`**. Separate invalid-message/syntactic protocol errors (`400`/`415`) from semantic domain errors (`409`/`422`).
  - **Command consistency & async Sagas:** Commands MUST return authoritative strongly consistent state/feedback — **never read back from an eventually consistent projection**. Map multi-step async Sagas to `202 Accepted` LROs.
- **Exhaustive validation, localization & `Prefer` (RFC 7240):**
  - Run all schema + business-rule checks in one pass and return an **exhaustive RFC 9457 `errors[]` list** with RFC 6901 slash-prefixed JSON Pointers (`"/amount/currency"`, `"/data/1/card"` — never `[1]` brackets) and allowed values so callers fix every issue in one round trip.
  - Support `Accept-Language` (with `q`-weights) ONLY for human-display labels/messages — **NEVER translate JSON property names or machine codes**.
  - Support optional RFC 7240 **`Prefer: return=minimal`** / **`return=representation`** (echoed via `Preference-Applied` + **`Vary: Prefer`**) when callers want to suppress full resource echoes on high-volume creates/updates.
  - **Legacy `X-HTTP-Method-Override` guard:** If unavoidable for legacy clients, allow ONLY `POST` -> `PATCH`/`PUT`/`DELETE` (never `GET` -> mutation) and enforce WAF/gateway/app AuthZ & rate-limits on the **effective** overridden method.
- **Single-capability clarity:** Never hide major domain actions (`close account`, `reschedule event` carrying `reason`) inside a generic `PUT`/`PATCH` update, and minimize required inputs by omitting server-deducible discriminators (never default client-observed facts like offline measurement timestamps).

## 2. Custom Methods
- **Syntax:** `POST /<resource-or-collection>:<verb>` (or nominalized business-concept resource `POST /checkouts` / result resource `POST /orders` when polling/listing/LROs are needed; colon `:` unambiguously separates path segments from action verb). Use `GET` only if strictly safe & idempotent; never `PATCH`.
- **When justified:**
  - State transitions with external side effects (`:send`, `:cancel`, `:archive`, `:publish`).
  - Collection-wide operations (`POST /users/{id}/emails:export`, or cross-parent `POST /users/-/emails:archive` using `-` wildcard parent).
  - Stateless compute (`/projects/{id}/text:translate`) — anchor to a billing/permission parent (or model resource) rather than bare root so future statefulness/quotas/model selection do not force a breaking redesign.
- **Anti-pattern:** Using custom methods as duct tape to hide a bad resource model or to encode standard-method parameters (`CreateOrderForVip`).

## 3. Partial Updates, Partial Retrievals & BOPLA Defense
### Partial Retrieval (`GET` Field Masks / Minimal Default Projection)
- **Least Information default:** Return a minimal default field set on read APIs and allow explicit field-subsetting (`?fieldMask=a&fieldMask=b`) rather than dumping full entity records (minimizes PII propagation, bandwidth, and constrained-client RAM spikes).
- If partial retrieval is supported on one resource, support it uniformly across all resources. Document any excluded heavy/opt-in fields explicitly; support `*` to request all fields.
- **Transport:** Repeated query parameters (`?fieldMask=title&fieldMask=owner.name`) keep `GET` body-free and keep `PATCH` bodies equal to the resource representation.

### Partial Update (`PATCH`) & Patch Format Matrix
Why `PATCH` is mandatory on evolving schemas: `PUT` causes **silent field clobbering** when an older client (unaware of a newly added field `description`) does `GET -> modify title -> PUT` and wipes `description`, AND causes lost updates between concurrent writers touching disjoint fields.

| Mechanism | Syntax & Semantics | Dynamic Map Key Deletion | Best Fit & Watch-Outs |
|---|---|---|---|
| **Explicit Field Mask + Resource Body** | `PATCH /res/1?fieldMask=a&fieldMask=b.c` + JSON body; dot `.` path, `*` read wildcard (`admins.*.name`), backticks for special keys (``settings.`a.b` ``, escape `` `` ``). | Explicit `fieldMask=settings.k` with key **omitted** from JSON body deletes key `k` (distinguishes delete from explicit `null`). | Strongest balance for resource-oriented APIs; also supports implicit mask inferred from present JSON keys (including `null`). |
| **JSON Merge Patch (RFC 7396)** | `Content-Type: application/merge-patch+json`; recursive object merge, atomic array replace. | Setting `"k": null` **deletes** key `k`. | Simple, widely understood — **cannot set an explicit `null` value** on a field (`null` always means remove). |
| **JSON Patch (RFC 6902)** | `Content-Type: application/json-patch+json`; sequential ops `add`/`remove`/`replace`/`move`/`copy`/`test`. | Explicit `{"op":"remove","path":"/settings/k"}`. | Use when atomic server-side `test` assertions or multi-op transforms are required; avoid fragile unguarded array-index ops. |

- **Strict Server-Side Write Validation vs. Client Forward Compatibility (OWASP API3 / RFC 9413):**
  - Define **explicit per-endpoint immutable request/response DTOs** (never bind raw JSON directly onto persistence entities -> defeats BOPLA / Mass Assignment).
  - **Clients reading responses** (and control-plane/management payloads) MUST ignore unknown fields (Tolerant Reader forward compatibility).
  - **Servers processing write DTOs** SHOULD reject unknown fields, wrong polymorphic-subtype fields, and invalid `fieldMask` paths with `400`/`422` (preventing silent no-ops on client typos and blocking mass-assignment probes). Explicitly document `OUTPUT_ONLY` fields (either rejected or ignored for round-trip GET->PATCH ergonomics) and reject attempts to mutate `IMMUTABLE` fields.
- **Hard Array Rule:** **NEVER** allow addressing or mutating individual repeated-field items by positional index (`items[0]`) — list positions shift under concurrent writes. Replace list fields atomically, or promote items to a keyed map / sub-collection.

## 4. Collective Operations (Copy/Move, Batch, Purge, Anonymous Writes, Import/Export)
### Copy & Move (`POST /{id}:copy`, `POST /{id}:move`)
- `:copy` MUST enforce the exact same identifier policy as `Create` (never allow user-chosen IDs on `:copy` if `Create` forbids them; return `409 Conflict` on destination collision).
- `:move` on top-level resources is valid ONLY if user-chosen IDs are supported; needing `:move` frequently signals a wrong parent-child hierarchy that should have been a mutable reference.
- Copy/move includes all child resources; update internal references on move (external web links are best-effort); use **copy-on-write** for external blobs (never copy raw bytes on rename/move).
- **Inherited policy conflict:** If destination parent constraints (e.g., `messageLengthLimit`, quota) are violated by the target or any child, **abort the entire operation (`409`/`422`)** with itemized violations — never silently truncate or commit an uneditable invalid resource. For large subtrees, run asynchronously via an LRO rather than holding one massive DB transaction lock.

### Atomic Batch Operations (`:batchGet`, `:batchCreate`, `:batchUpdate`, `:batchDelete`)
- Target the collection (`GET /col:batchGet`, `POST /col:batchCreate`, `POST /col:batchUpdate`, `POST /col:batchDelete` — never `:batchList`, always `POST` for batch mutations).
- **Three non-negotiable invariants:**
  1. **Explicit error policy (`All-or-Nothing` vs. `Mixed 207`):** Default to **all-or-nothing atomicity** (mandatory for interdependent writes like financial transfers). When domain/storage constraints require partial success, return **`207 Multi-Status`** with an ordered JSON envelope `{ data: [{ status: <int>, headers: {...}, body: {...} }] }` using RFC 6901 error paths (`/data/1/field`), returning the single status directly if all items share one outcome. Partition access to bulk operations via a dedicated scope or `/bulk` path.
  2. **Strict input-order preservation:** Return results in the exact order of input requests so clients can correlate server-assigned IDs on `:batchCreate`.
  3. **Documented hard batch-size cap:** Reject oversized batches (`400`) — **never paginate a batch response**.
- **Hoisted fields & cross-parent `-` wildcard:** If batch request hoists `parent` or `fieldMask` AND an individual sub-request specifies a conflicting value, **reject with `400`** (never guess override precedence). Only expose cross-parent `-` wildcards if future storage sharding/partition keys can sustain cross-shard scatter-gather (revoking `-` later is breaking).

### Criteria-Based Deletion (`POST /col:purge` & Bulk `DELETE`)
- High-blast-radius operation — avoid unless strictly required; **NEVER** allow unguarded filterless `DELETE /col?...` to wipe a collection on an omitted/typo query parameter.
- **Safe-by-default inversion:** `force?: boolean` MUST default to **`false`** (dry-run preview returning `purgeCount` + `purgeSample` of >= 100 matching IDs; never underestimate `purgeCount`). Because an empty `filter` matches all resources (consistent with `List`), defaulting `force = false` stops a mistyped/undefined variable from wiping a collection. Document non-snapshot consistency between preview and forced execution on volatile datasets.

### Anonymous Writes (`POST /{parent}/entries:write`, `:batchWrite`)
- For unaddressable telemetry/analytics entries read only via aggregates: use `entry` (not `resource`), return empty body (`void`) with **`202 Accepted`** (eventual consistency), and **never create an LRO per write** (defeats storage/compute savings). Deduplicate via `Idempotency-Key` if retries can skew aggregates.
- **Governed client-telemetry side-channel:** Treat RUM and mobile telemetry beacons as regulated ingress — they MUST NOT leak client identity/PII and are subject to the exact same consent, minimization, and scrubbing rules as server-side telemetry.

### Direct-to-Storage Import & Export (`POST /col:import`, `:export` -> LRO)
- **Orthogonal config decoupling:** Separate transport (`DataSource` / `DataDestination`, polymorphic per storage system; read glob vs. write prefix) from format/transform (`InputConfig` / `OutputConfig`: format, compression, max file size).
- **Import/Export != Backup/Restore:** Operates on a single resource type (no child graphs), ignores source IDs when server-generated IDs are enforced, and admits a time "smear" on export unless backed by storage snapshots.
- **Failure semantics:** Export retries are safe — **leave partial failed export files untouched** (least-privilege write-only creds; owner decides utility). Non-transactional import retries risk duplicates -> require per-record **`importRequestId`** deduplication. Support `filter` on export (sibling of `outputConfig`); **ban `filter` on import** (transform upstream).

### Request Validation / Dry-Run (`validateOnly?: boolean`)
- Default `false`; when `true`, runs full AuthZ, uniqueness, referential, and syntax validation (including cost-sensitive read queries) and returns a plausible preview or exact error.
- **Hard invariant:** Strictly safe, idempotent, zero DB mutations, zero external side effects (skip downstream dependencies lacking dry-run support rather than violating safety).

## 5. Failure Traces
| Temptation / Bug | Concrete Failure / Attack Trace | Sound Fix |
|---|---|---|
| Returning `404` when `DELETE` or `PATCH` is unsupported on a resource type | Clients treat `404` as "resource deleted/missing", triggering spurious re-creation or error-handling loops. | Register explicit route guard returning `405 Method Not Allowed` with `Allow` header. |
| Using `PATCH { state: "sent" }` to send emails or trigger payments | Standard `PATCH` gains hidden SMTP/PSP latency & partial-failure states; callers updating `subject` vs. `state` hit wildly different SLAs and retry hazards. | Keep `PATCH` pure DB state; model side-effecting transitions as explicit `POST /emails/{id}:send` custom methods. |
| Using `PUT` Replace without `PATCH` on an evolving resource | Older mobile app (`v1`) fetches resource, edits 1 field, sends `PUT` -> silently erases new `v2` fields added by newer clients. | Support `PATCH` with field masks / RFC 7396 / RFC 6902 and guard concurrent writes with `If-Match` `ETag`. |
| Supporting `PATCH` with `items[0].name` array index addressing | Concurrent insert shifts index 0 to index 1 -> `PATCH` silently overwrites the wrong element. | Ban array-index addressing; replace lists atomically or model as a keyed map / sub-collection. |
| Implementing `:purge` with `validateOnly?: false` default | Caller typo (`fliter` -> `filter: undefined`) omits filter -> matches 100% of records and immediately wipes the collection. | Invert default to `force?: boolean` (default `false` = dry-run returning `purgeCount` + `purgeSample`). |
| Exposing `:batchCreate` without preserving input order | Server assigns random IDs and returns resources in DB scan order; client cannot map returned IDs back to submitted items without fragile deep-field comparison. | Preserve exact input request order in all batch responses and enforce atomic all-or-nothing execution. |
