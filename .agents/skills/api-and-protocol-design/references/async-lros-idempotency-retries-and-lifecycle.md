# Async LROs, Jobs, Idempotency, Retries & Resource Lifecycle

## 1. Long-Running Operations (`202 Accepted` LROs)
Use LROs whenever an API call cannot reliably complete within normal interactive latency (~hundreds of ms) or spans multi-step background work.

### Resource Shape & Placement
- **Centralized top-level collection:** Store LROs at `/operations/{id}` (NOT nested under target resources like `/orders/{id}/operations/{opId}`) so callers can discover all in-flight work (`GET /operations?filter=done=false`) and support non-resource operations.
- **Canonical envelope (`202 Accepted` + `Location: /operations/{id}`):**
  - `id: string`, `done: boolean` (neutral completion flag — does not imply success), `expireTime: Instant`, `metadata?: MetadataT` (progress, counters, `paused?: boolean`), and `result?: ResultT | ProblemDetails` (RFC 9457).
- **Error Separation (Critical):**
  - When the background operation **fails**, `GET /operations/{id}` MUST still return **`200 OK`** with `done: true` and an embedded RFC 9457 `ProblemDetails` (`type`, `code`, `title`, `detail`, structured `details` — never force callers to regex-parse human `message` text).
  - Return HTTP `4xx`/`5xx` from `GET /operations/{id}` ONLY when fetching the `Operation` resource itself failed (e.g., `404` unknown operation, `503` storage unavailable).
- **Resolution Modes:**
  - *Polling:* `GET /operations/{id}` with bounded exponential backoff + jitter; enrich `metadata` with `progressPercentage`, `progressPercentagePerMinute`, `estimatedEnd`, and delta-seconds `Retry-After` to minimize wasted polls.
  - *Blocking Wait & Async Opt-in:* Separate custom endpoint **`GET /operations/{id}:wait`** (NEVER multiplex via `?wait=true` on `GET /operations/{id}`, which contaminates fast-read latency SLO histograms!). For operations that support optional async mode, use RFC 7240 **`Prefer: respond-async`** (`Preference-Applied: respond-async` + `202 Accepted`); for push completion notifications, pair with an OpenAPI `callbacks:` endpoint (see [openapi-governance-flows-and-files.md](./openapi-governance-flows-and-files.md)).
- **Planned Downstream Outages:** Distinguish **`503 Service Unavailable` + delta-seconds `Retry-After`** from **`202 Accepted`** deferred queueing (acceptable ONLY when all upfront business/schema validation still executes synchronously).
- **Lifecycle Controls & Uniform TTL:**
  - Optional `POST /operations/{id}:cancel` (blocks until aborted and cleans up intermediate artifacts — or lists uncleaned artifact URIs in `metadata`).
  - Optional `:pause` / `:resume` (requires `paused: boolean` in `MetadataT`; only expose where semantically reversible).
  - Uniform completion-based expiration (`expireTime`, e.g., 30 days after `done = true` across ALL operation types — never vary TTL silently by operation type).

## 2. Rerunnable Jobs & Execution Resources
Split complex or scheduled async work into two distinct resources when configuration complexity, RBAC, or output retention outgrows an on-demand LRO:
1. **`Job` resource** (`/jobs/{id}` — standard CRUD, fast/synchronous, optionally immutable): holds all configuration parameters. Never accept raw cryptographic key material in JSON job configs — reference KMS key URIs/ARNs.
2. **Parameterless `POST /jobs/{id}:run`:** Accepts ONLY the job `id` (zero runtime config overrides) and returns an LRO. Cleanly separates **configuration RBAC** (who can edit parameters) from **execution RBAC** (who can trigger runs) and enables server-side scheduling.
3. **Immutable child `Execution` resource** (`/jobs/{id}/executions/{execId}`): when a job produces analytical/ephemeral output rather than mutating another resource, resolve the LRO to a read-only `Execution` resource embedding a **snapshot of the `Job` configuration** at run time. Expose `Get`, `List`, and optional `Delete` ONLY (never `Create`/`Update`) — decouples output retention from ephemeral LRO TTL.

## 3. Durable Atomic Idempotency & Request Deduplication
Network failures cannot distinguish "request lost before arrival" from "response lost after commit." In distributed link models, **UDP is a fair-loss link** (drops/duplicates/reorders) and **TCP is a stubborn/reliable link strictly within one connection session** — TCP guarantees vanish across reconnects/timeouts, so **perfect-link semantics require application-level idempotency keys and deduplication**. Asymmetric link failures (`A -> B` delivers, `B -> A` drops) and network partitions also break **leaky abstractions** where remote RPCs masquerade as local method calls or iterators (always surface explicit RTT, timeout, and partial-failure semantics). Every retry-sensitive non-idempotent mutation (`POST` creates, charges, dispatches, `:write`) MUST support explicit client-generated idempotency keys.

### Mandatory Invariants (IETF `Idempotency-Key` Draft + PostgreSQL ACID)
1. **Explicit client-generated random key:** Accept `Idempotency-Key` header (CSPRNG UUIDv4 / Crockford Base32, 128-bit; reject malformed keys with `400`).
   - **Never derive keys implicitly by hashing the request body:** prevents legitimate intentional duplicate requests and degrades into a stealth rate limiter when records expire.
   - When header is omitted on optional endpoints, execute normally without caching; on critical financial/mutation endpoints, **require** `Idempotency-Key` (`400` if missing).
2. **Strict principal & route scoping:** Key storage on **`(principalId, httpMethod, routeTemplate, idempotencyKey)`** — NEVER a global `idempotencyKey` alone (prevents cross-tenant response leaks and `409` existence oracles!).
3. **Atomic claim inside PostgreSQL (ban check-then-act RAM caches):**
   - Atomically insert/claim an `IN_PROGRESS` record (`INSERT ... ON CONFLICT DO NOTHING`) inside the **same PostgreSQL transaction** as the business mutation (or claim first with durable lock + finalize in the mutation commit).
   - **Concurrent in-flight duplicate:** While the first request is still executing, return **`409 Conflict`** (or `429 Too Many Requests` + `Retry-After` if contracted for payment retries) so two workers never execute concurrently.
4. **Canonical request-fingerprint check:** Store a SHA-256 fingerprint of `(method, path, canonical/raw body bytes)` with the key. If the same key arrives with a **different fingerprint**, reject with **`422 Unprocessable Content`** (or `409 Conflict` if legacy-contracted) — never silently return a mismatched response!
5. **Immutable response replay:** Replay the **exact original cached status + body** on retry — **NEVER** refresh the cached response with newer resource state (callers retrying a timed-out write expect the exact outcome of that request).
6. **Fresh per-attempt keys & TTL:** Decouple per-attempt idempotency keys from business paperwork references (e.g., invoice/order number). Use an explicit sliding or fixed retention window (e.g., 24 h for payments/orders; >= 5 min sliding for short-lived APIs).
7. **Business-level duplicate-submit guard (complementary to `Idempotency-Key`):** When a UI retry generates a brand-new `Idempotency-Key` after an ambiguous error, optionally detect identical high-risk tuples (e.g., same `(source, destination, amount)` within 60 s) and return `409 Conflict` requiring explicit user confirmation override (`Confirm-Duplicate: true`). Never confuse this with technical `Idempotency-Key` replay (which MUST replay the exact original `201`/`200` response on completed match, NOT `409`).
8. **Payment & external-PSP contract boundaries:** Serialize monetary `amount` as a decimal string in JSON; strictly separate untrusted browser redirect URLs (`returnUrl`) from signed server-to-server PSP webhooks + server-side status lookup.
9. **Session-scoped RPC alternative (RIFL pattern):** For internal stateful RPCs, pair `(client_id, monotonic_seq)` with a **renewable client lease** (bounds completion-record GC lifetime) and an **atomic durable completion object** committed alongside the mutation — yields linearizable exactly-once RPC semantics aligned with RFC 9110 / RFC 9457 conflict responses.

## 4. Safe HTTP Retry Contracts (RFC 9110 §10.2.3)
### Retry Eligibility Matrix
| HTTP Status Class | Retry Policy | Rationale |
|---|---|---|
| **`408`, `421`, `425`, `429`, `503`** | **Generally safe to retry** (with backoff / `Retry-After`) | Request was rejected before business execution or explicitly deferred. |
| **`500`, `502`, `504`**, connection reset / read timeout | **Conditional — ONLY if method is idempotent (`GET`/`HEAD`/`PUT`/`DELETE`) OR request carries a durable `Idempotency-Key`** | Outcome is ambiguous; server may have already committed before failing or timing out. |
| **`400`, `401`, `403`, `404`, `405`, `409`, `412`, `415`, `422`, `501`** | **NEVER automatically retry** (until caller fixes request / refreshes auth / resolves precondition) | Permanent client/semantic error; retrying wastes capacity and risks lock/log floods. |

- **Honest status codes drive breakers & alerts:** Return truthful `2xx`/`4xx`/`5xx` statuses — **never mask a backend outage or dependency failure as `200 { "error": ... }` or `404 Not Found`** (emit `500`/`503` RFC 9457; masking breaks upstream circuit breakers, triggers false deletes, and blinds `5xx` SLO alerts).
- **Overload shedding, retry budgets & lame-duck draining:** When shedding load globally, reject excess traffic fast (avoid retrying into an already-overloaded dependency without explicit `Retry-After` / no-retry guidance) and cap client retry ratios with a **retry budget** (e.g., `<= 10%` of requests). Signal planned shutdowns via **lame-duck draining** (HTTP/2 `GOAWAY`, WS `1001`, health-check `503` / `Connection: close`) before closing listeners.
- **Deadline propagation & early cancellation:** Propagate remaining caller timeout budget across HTTP/RPC hops (e.g., `grpc-timeout` or remaining-ms header) and cancel downstream work immediately when the client disconnects or the deadline expires.

### Backoff, Jitter & `Retry-After`
- **Full Jitter exponential backoff:** `sleepMs = random(0, min(maxDelayMs, baseDelayMs * 2^attempt))` with strict `maxRetries` AND **caller deadline budget** (never sleep past remaining caller timeout).
  - *Why not small additive jitter (`delay + random(0..1000ms)`)?* At a 32s cap, 1s jitter is only 3% spread — 1,000 clients still collide in synchronized stampeding herds!
- **`Retry-After` (RFC 9110 §10.2.3):**
  - Servers MUST emit **`Retry-After` as delta-seconds** (e.g., `Retry-After: 30`), NOT HTTP-date timestamps (immune to client/server clock skew — a 1-hour skew causes immediate retry storms!).
  - Clients honor `Retry-After` ONLY up to a **hard local cap** (and remaining deadline budget) so a misconfigured or hostile upstream returning `Retry-After: 99999999` cannot hang worker pools.
- **Transparent backoff UX:** Never silently hide progressive login/auth delays without clear status (`429` + `Retry-After`), or users misdiagnose delays as lost credentials and trigger weaker recovery flows.

## 5. Soft Deletion & Resource Revisions
### Soft Deletion ("API Recycle Bin")
- **Orthogonal output-only flags:** Add output-only `deleted: boolean` (orthogonal to lifecycle `state` so `:undelete` knows the prior state) + `expireTime: Instant?` computed at deletion time from the current retention policy (policy changes do not retroactively alter existing timers; cleared to `null` on `:undelete`).
- **Purge predicate:** Permanently purge ONLY when **`now >= expireTime`** (`expireTime <= now` — verify inequality direction in tests!).
- **Method contract:**
  - `GET /col/{id}` returns soft-deleted resource (not `404`).
  - `GET /col` excludes soft-deleted resources by default; add orthogonal `includeDeleted?: boolean` (enlarges candidate set *before* `filter` runs; view only deleted via `includeDeleted=true&filter=deleted=true`).
  - `DELETE /col/{id}` marks deleted and returns the resource (`409 Conflict` if already soft-deleted); inherits into `:batchDelete`.
  - `POST /col/{id}:undelete` restores (`409 Conflict` if not deleted); `POST /col/{id}:expunge` permanently deletes ANY resource (active or soft-deleted — separate endpoint enables fine-grained RBAC; add `:batchExpunge` if needed).
  - Preserve existing referential-integrity restrictions on soft delete. Adding soft deletion to an existing hard-delete API is **backward incompatible** under privacy/regulatory erasure expectations (requires major version bump or explicit opt-in).

### Resource Revisions (Immutable History Snapshots)
- **Fields on same resource interface:** `revisionId: string` (random >= 60-bit Crockford Base32 + check digit — never sequential integers that reveal deletion gaps or timestamps that collide) + `revisionCreateTime: Instant` (populated on initial `Create`; pick one API-wide policy: implicit-on-update OR explicit `POST /col/{id}:createRevision`).
- **Operations:**
  - Retrieve historical revision via `GET /col/{id}@{revisionId}` (echo exact requested `id` so `Get(id).id == id` invariant holds; always populate `revisionId`).
  - Browse via `GET /col/{id}:listRevisions` (paginated).
  - Roll back via `POST /col/{id}:restoreRevision` (`{ revisionId }`) — atomically creates a **new** top revision copying the historical snapshot (never rewrites timestamps or destroys audit trail).
  - Remove sensitive historical data via `DELETE /col/{id}@{revId}:deleteRevision` (separate endpoint prevents accidental whole-resource deletion; **reject deleting the current revision with `409 Conflict`**; revisions are always hard-deleted, never soft-deleted). Avoid hierarchical child-tree revisions unless legally mandatory.

## 6. Failure Traces
| Temptation / Bug | Concrete Failure / Attack Trace | Sound Fix |
|---|---|---|
| Multiplexing blocking LRO wait via `GET /operations/{id}?wait=true` | Fast-GET p99 latency SLO explodes from 20 ms to 30,000 ms, blinding operators to real DB/service slowdowns. | Expose separate `GET /operations/{id}:wait` endpoint with its own timeout and SLO bucket. |
| Returning HTTP `500` from `GET /operations/{id}` when the *job* failed | Caller cannot tell whether the job permanently failed or `GetOperation` itself hit a transient gateway fault -> infinite retry loop on a dead operation. | Return `200 OK` with `done: true` and embedded RFC 9457 `ProblemDetails` in `result`/`error`. |
| Check-then-act Redis `GET` -> DB write -> Redis `SET` for `Idempotency-Key` | Concurrent retry misses `GET` -> double charge/creation; Redis eviction/restart after DB commit loses key; unscoped key leaks User A's response to User B. | Atomically claim `(principalId, method, route, key)` in PostgreSQL inside the mutation txn, verify payload hash (`422`), reject in-flight (`409`), replay exact cached response. |
| Retrying `504 Gateway Timeout` on `POST /charges` without `Idempotency-Key` | Upstream committed charge before proxy timed out -> client retry bills customer twice. | Retry `500`/`502`/`504` ONLY on idempotent methods or when carrying a durable `Idempotency-Key`. |
| Writing `expireTime >= now` in soft-delete purge job | Future `expireTime` (`now + 30d`) evaluates `true` immediately -> wipes every newly soft-deleted resource on the very next sweep! | Assert `expireTime <= now` (`now >= expireTime`) with automated unit + DB integration tests. |
| Using fixed `+0..1s` jitter on 32s exponential backoff or HTTP-date `Retry-After` | 1,000 clients retry within a 1s band every 32s (persistent herd collapse); 1h client clock skew ignores HTTP-date `Retry-After` and hammers server instantly. | Use Full Jitter `random(0, min(cap, base * 2^attempt))` and emit delta-seconds `Retry-After` (capped client-side). |
