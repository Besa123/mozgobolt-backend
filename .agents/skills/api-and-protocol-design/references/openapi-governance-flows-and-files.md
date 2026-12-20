# Capability Flows, File Transfers, Webhooks, OpenAPI 3.1 & Governance

## 1. Consumer-Centric Capabilities, Flows & API Boundaries
### Designing Capabilities Before HTTP
1. **Natural-language discovery first:** Capture users, use cases, steps, inputs, success outcomes, and failures in plain domain language BEFORE introducing HTTP paths, verbs, or OpenAPI (prevents premature URL bikeshedding and lets domain SMEs validate completeness).
2. **Two-pass completeness check:** Walk nominal happy paths first (80/20 core users), tracing every **input source** ("where does the caller get this value?") and **outcome usage** ("who uses this result?") to expose missing lookup steps and secondary users; then walk alternative branches (`"What if...?"`), failure recovery paths, and admin/batch users.
3. **Deduplicate steps into versatile operations:** Map context-specific steps (`Remove unwanted item`, `Remove unavailable item`) onto one context-agnostic operation (`Remove item from cart`).
4. **Reject both perspective traps:**
   - *Provider inside-out leaks:* Never expose database table splits (`Read CUSD` + `Read CUSA`), **never delegate internal business invariants to untrusted clients** (e.g., requiring clients to call `deactivateOldAddress` then `addNewAddress` -> crash or malice leaves 0 or 2 active addresses), and never force consumers to orchestrate internal microservices.
   - *Overly specific consumer/UI coupling:* Never lock multi-screen UI wizards 1:1 into rigid sequential API calls (`saveEmail -> saveName -> saveAddress -> validate`) or embed one client's unrelated business logic.

### Concise, Error-Limiting & Flexible Operation Flows
- **Eliminate flow friction:** Remove redundant reads, eliminate client-side filtering/joining/business-rule math between calls, and expose cohesive use-case read helpers (e.g., returning valid source-destination pairs with server-computed allowed amount ranges) so consumers can design any UI step order without trial-and-error failures.
- **Flexible multi-step data-saving flows:**
  1. Require only minimal vital anchor/contact data on initiation (`POST`).
  2. Allow out-of-order partial saves (immediately rejecting invalid field values with `400`/`422`, while tolerating still-missing fields).
  3. **Decouple validation from completion:** Return `2XX` on every partial save with `status: COMPLETE | INCOMPLETE` plus structured missing-field `messages[]` (same shape as RFC 9457 `errors[]`) so users can review complete data before finalizing.
  4. Support both one-shot creation (`POST /applications`) and incremental draft flows (`POST /partial-applications` -> finalize returning `201 Created` or `303 See Other` + `Location: /applications/{id}`).

### API Granularity, Naming, Layering & Style Selection
- **Bounded-Context API splitting:** Decide single vs. multiple APIs AFTER optimizing flows by identifying independent operation-flow subgraphs linked solely by interoperable IDs. Align API boundaries with team ownership (Conway's Law). Name APIs strictly after domain/capability (`Shipment API`, `/shipment`), NEVER generic (`API`), internal app codenames, or temporary project names.
- **API Layering & Boundary Patterns:**
  - **Open-Host Service & Published Language:** Expose stable consumer-facing contracts (OpenAPI 3.1 sync / AsyncAPI 3.0 + CloudEvents 1.0 async) decoupled from internal domain models; place an **Anti-Corruption Layer (ACL)** in front of unstable external/upstream APIs and an **Interchange Context** for canonical cross-boundary wire shapes.
  - **Coarse business facades:** Keep **Business APIs** at meaningful business intent (`PlaceOrder` — neither chatty per-field RPCs nor over-coarse god endpoints), wrap fine-grained FaaS functions behind coarser external facades, and hide legacy **System APIs**.
  - **BFF vs. Central Gateway vs. GraphQL:** Prefer **"one experience, one BFF"** (independent team ownership/deploy) over a monolithic **Central Aggregating Gateway** (contention/coupling hotspot); for **GraphQL** perimeter read aggregation, enforce query-depth/cost/rate/write limits and account for weak HTTP caching.
  - **Data-product output ports (Data Mesh):** Analytical/polyglot data-product output ports require the same SLA contracts, schema governance, and versioning discipline as operational APIs.
- **Escape "Law of the Instrument" — API Style Matrix & Protocol Standardization:**
  Standardize organization-wide on **1–2 primary integration protocols** with uniform pagination, error, and versioning conventions (avoid unbounded protocol sprawl).
  | Communication Need | Recommended Style | Key Constraint |
  |---|---|---|
  | Public, partner, or browser CRUD & resource APIs | **REST over HTTP/2–3** | Universal tooling, caching, gateway support. |
  | Unidirectional server-to-client real-time stream | **SSE (HTTP/2–3)** | Text/JSON stream; `X-Accel-Buffering: no`. |
  | Bidirectional low-latency interactive messaging | **WebSockets (`wss://` / RFC 8441)** | Stateful; explicit server `Origin` validation. |
  | Internal async cross-service domain facts | **Event-Driven Architecture (Broker)** | Decouples availability across bounded contexts. |
  | Consumer-specific BFF with variable query shapes | **GraphQL** | Requires query-depth/cost/authZ guards; weak HTTP caching. |
  | High-throughput internal service-to-service RPC | **gRPC (HTTP/2 + Protobuf)** | Compact binary + streaming; not native browser-friendly. |
  - **Strict-to-loose contract spectrum:** `RMI` (tightest, avoid cross-team) -> `gRPC/Protobuf` -> `JSON Schema` -> `REST` additive evolution -> `GraphQL` (queries/mutations/subscriptions) -> loose name-value + extension slot (useful only for slow app-store mobile clients requiring dynamic attributes).

## 2. File Transfer & Large Binary API Contracts
1. **Upload topology:** Choose either **resource-attached** (`PUT /applications/{id}/documents/{docType}`) or a **generic File API** (`POST /files` returning `fileId` attached to domain resources — enables reuse across multiple tasks and isolates binary concerns, with orphan-file GC).
2. **Security baseline:** Malware-scan every upload, validate binary magic bytes against declared `Content-Type` (never trust client filename/header alone), cap size (`413 Content Too Large`), and never echo uploaded file bytes back in `201` responses.
3. **Avoid Base64 JSON bloat:** Base64 expands binary payloads by **+33% raw** (~5–10% even compressed) and forces full re-upload on validation errors. Use Base64 in JSON only for tiny inseparable assets; for metadata + binary in one call, prefer `multipart/form-data` with OpenAPI 3.1 `encoding.<part>.contentType` (never legacy OpenAPI 3.0 `format: binary`).
4. **Partial transfer & prechecks (RFC 9110 §14):**
   - Partial downloads: `Range: bytes=0-499` -> `206 Partial Content` with **`Content-Range: bytes 0-499/1000`** (mandatory `bytes ` unit prefix; 0-indexed inclusive `end = len - 1`; `416 Range Not Satisfiable` on invalid range).
   - Upload prechecks: support `Expect: 100-continue` (`100 Continue` or early `401`/`403`/`413`/`415` before transmitting hundreds of MB).
   - **Never abuse `PUT` + `Content-Range` for resumable uploads** (RFC 9110 §14.4 discourages partial `PUT`); use **IETF Resumable Uploads (`draft-ietf-httpbis-resumable-upload`)**, tus, or object-storage multipart uploads.
5. **Gateway offloading (Presigned URL Pattern):** Full-body-buffering API gateways OOM on large binaries.
   - *Downloads:* Return **`303 See Other`** + `Location: <short-lived-presigned-S3-URL>` (never stream 100 MB PDFs through app/gateway heap).
   - *Uploads:* Expose `POST .../upload-requests` returning **`200 OK` `{ "method": "PUT", "url": "<presigned-url>", "headers": { "Content-Type": "..." } }`** so clients execute exact signed headers/method without hardcoding storage-provider specifics.

## 3. Webhooks & Callbacks (CloudEvents 1.0 + Standard Webhooks)
- **Distinction:** **Webhooks** (OpenAPI top-level `webhooks:`) deliver provider-sourced events independent of a specific request; **Callbacks** (OpenAPI operation-level `callbacks:`) implement **async Request-Reply** for a consumer-initiated operation by pairing a **`Return Address`** callback URL with a **`Correlation Identifier`**. Always use `POST`; consumers own the destination path. Describe async channels with **AsyncAPI 3.0** + **CloudEvents 1.0** (prefer document-style typed message contracts over legacy RPC-encoded SOAP coupling).
- **Make webhooks optional:** Mobile/firewalled consumers cannot expose public HTTPS endpoints — always provide an efficient pull alternative (`GET /transactions`, `GET /notifications`) alongside webhooks.
- **Standard Event Envelope (CloudEvents 1.0):** Use `Content-Type: application/cloudevents+json` (`specversion: "1.0"`, reverse-DNS `type`, globally unique `(source, id)` pair, total event **`<= 64 KB`**).
  - **Thin vs. Thick events:** Use **thin events** (`data: { "href": "/accounts/123" }`) for **volatile, large, or sensitive** data (caller fetches fresh authorized state); reserve **thick events** strictly for small, immutable, non-sensitive facts.
- **Delivery, Reliability & SSRF Hardening:**
  - *Receiver contract:* Authenticate signature, validate structure, enqueue asynchronously, and return any **`2XX` within `< 200 ms`** — NEVER execute heavy business logic inline before acking.
  - *Sender contract:* Bound automated retries (e.g., 5 attempts over 24 h with exponential backoff + jitter), honor receiver `Retry-After` (capped), and provide `GET /notifications` + on-demand redelivery for missed events.
  - *Security & SSRF:* Authenticate deliveries with **RFC 9421** or **Standard Webhooks** (`webhook-id`, `webhook-timestamp`, `webhook-signature` HMAC-SHA256 over `${id}.${timestamp}.${rawBody}`, ±5 min window, constant-time verify) + optional mTLS. **NEVER** dispatch outbound callbacks to dynamic caller-supplied URLs (`{$request.query.callback}`) without strict SSRF defense (HTTPS only, static allowlist or DNS-pinned IP validation blocking loopback/RFC 1918/link-local/IMDS, no auto-redirects to private IPs, bounded timeout & response size).

## 4. OpenAPI 3.1, JSON Schema 2020-12 & Governance Automation
### Specification-First & OpenAPI 3.1 Authoring
- **Specification-first default:** Treat the OpenAPI 3.1 YAML document as the independent contract source of truth (prevents silent implementation drift, drives gateway allowlists, and enables **generated multi-language client SDKs**). Code-first is acceptable only when paired with CI semantic OpenAPI diffing.
- **OpenAPI 3.1 / JSON Schema 2020-12 precision rules (migrate off legacy `draft-04`):**
  - Decouple internal SQL column names/types (`EXPIRATION_DT DATE`) from external JSON contract schemas (`expirationDate` string) — never mirror DB schemas 1:1.
  - Use `type: ["string", "null"]` (replaces 3.0 `nullable: true`), `examples: [...]` (replaces deprecated `example`), `contentMediaType`/`contentEncoding` (replaces 3.0 `format: binary`), `$ref` sibling `description`/`summary`, top-level `webhooks:`, and standalone valid `components`-only shared library files (bundle via Redocly CLI for tools that choke on split `$ref` files).
  - **Valid JSON Schema keywords only:** Use `type: number` (NEVER non-existent `type: float`), `minimum`/`exclusiveMinimum`/`maximum`/`exclusiveMaximum` (NEVER `minValue`/`maxValue`), `minLength`/`maxLength`, `minItems`/`maxItems`, `const`, `default`.
  - **Always anchor `pattern` regexes (`"^acc-[0-9]+$"`):** JSON Schema `pattern` is **unanchored by default** — an unanchored pattern lets `"../evil?acc-1"` pass validation!
  - **DRY without unreadable sprawl:** Define path parameters at path level (`required: true`); reuse `components.{schemas, parameters, requestBodies, headers, responses, examples}`; use **deep `$ref`** (`#/components/schemas/Product/properties/id`) over micro-schema bloat; unify read/write models via `readOnly: true` (avoid `writeOnly` structural divergence); group multi-param contracts via object query parameter (`Pagination`); balance `allOf` composition against code-generator limits and define unique `operationId`s when generating code.
- **Security & Documentation Hygiene in OpenAPI:**
  - Document **exact per-role/per-context AuthZ filtering and ownership rules** in operation/response/property descriptions (`401` token error vs. `403` fixable scope/permission vs. `404` concealed unauthorized resource — never rely on opaque UUIDs as authorization!).
  - Partition OAuth 2.1 scopes along `{actor}:{resource|use_case}:{read|write|sensitive_action}` (never lump high-risk ops into coarse `write` scopes); declare `authorizationCode` (with PKCE) or `clientCredentials` in `components.securitySchemes` — **NEVER `implicit` flow** (removed in OAuth 2.1 / RFC 9700).
  - Lock `500` error schemas with JSON Schema `const` + anchored `pattern` to prevent accidental DB/stack leaks.
  - **Strip `x-implementation-notes` and internal `##### Implementation notes` sections** via automated CI transform (`yq`/`jq`) before publishing OpenAPI specs to partner or public portals.

### Decision-Making, Recipe Guidelines & Spectral CI Linting
- **ADRs + Recipe Guidelines (Enabler, not "API Police"):** Back cross-API rules with MADR ADRs (context, considered options, pros/cons, sourced rationale); organize RFC 2119 (`MUST`/`SHOULD`/`MAY`) rules into **actionable per-task recipes** starting with the 5 CRUD operations and expanding only as real needs arise (never enforce zero-value rules like "UUIDs for all IDs").
- **Spectral Linting & CI Gates:**
  - Link every rule to its guideline (`documentationUrl`), verify JSONPath (RFC 9535) `given` targets with temporary `function: undefined`, define reusable `aliases` (`CollectionResources`, `UnitResources`, `SearchOperations`), map RFC 2119 levels to explicit `severity` (`error`/`warn`/`info`/`hint`), and write problem-solving `message` templates with `{{placeholders}}`.
  - Collapse repetitive structural checks into single `$ref` rules using **`resolved: false`** + `schema` `const: { $ref: "<library>#/components/..." }`.
  - Version rulesets in VCS (`extends` with `[spectral:oas, off]` + opt-in `oas3-schema`, `path-keys-no-trailing-slash`, `oas3-valid-media-example`, `oas3-valid-schema-example`, `operation-operationId-unique`), isolate intentional exceptions via `.spectral.yaml` `overrides` (JSON Pointer `~1` escaping), and pair with **semantic OpenAPI diffing** in CI to block unintended breaking changes.
  - **Testing & Prototyping:** Prefer an early thin implementation prototype over heavily scripted mocks during design; attach portable conformance tests to internal standard APIs; pair CI **`oasdiff`** structural checks with **Consumer-Driven Contracts (CDCs)** to catch behavioral/semantic breakages; coordinate API gateway schema pre-validation so fail-fast gateway checks do not suppress backend exhaustive RFC 9457 error responses.

## 5. Failure Traces
| Temptation / Bug | Concrete Failure / Attack Trace | Sound Fix |
|---|---|---|
| Delegating multi-step business invariants (`deactivateAddress` -> `addAddress`) to clients | Mobile crash or malicious caller skips step 1 -> corrupts DB with 0 or 2 active addresses. | Expose single atomic server-side domain operation (`PUT /customers/{id}/address`). |
| Sending 150 MB PDF uploads through a buffering API gateway or Base64 JSON | Gateway buffers entire body in heap -> OOM; Base64 adds +33% bloat and re-uploads on validation error. | Offload downloads via `303 See Other` presigned S3 URLs and uploads via `POST .../upload-requests` `{method, url, headers}`. |
| Processing webhook business logic synchronously before returning `2XX` | Slow DB/downstream work exceeds sender timeout -> sender retries -> duplicate processing & sender queue exhaustion. | Verify signature/schema, enqueue durably, return `2XX` in `< 200 ms`; pair with pull/redelivery fallback. |
| Calling dynamic `{$request.query.callback}` URLs without egress checks | Attacker supplies cloud IMDS (`169.254.169.254`) or internal RFC 1918 URL -> SSRF credential exfiltration. | Enforce HTTPS, static domain allowlist or DNS-pinned private-IP block, no unsafe redirects, and bounded timeouts. |
| Writing unanchored JSON Schema `pattern: "acc-[0-9]+"` or `flows: implicit:` in OpenAPI | Substring `"../../etc/passwd?acc-1"` passes validation; `implicit` grant leaks tokens in browser URL fragments. | Anchor regexes (`"^acc-[0-9]+$"`); use OAuth 2.1 `authorizationCode`+PKCE or `clientCredentials`. |
| Publishing raw internal OpenAPI with `x-implementation-notes` & DB table names | Partner/public portal leaks internal DB schema/table names (`TRA02`, `ZSPD`) and architecture details. | Run automated CI sanitizer (`yq`/`jq`) stripping `x-implementation-notes` and internal notes before external publication. |
