---
name: api-and-protocol-design
description: >-
  Design, implement, and audit consumer-centric HTTP/REST APIs, HTTP semantics, webhooks, files,
  OpenAPI 3.1/Spectral governance, and contract evolution on Kotlin/JVM, Ktor, Exposed, and
  PostgreSQL. Use for resource modeling, CRUD/PATCH/field masks, keyset pagination, filter ASTs,
  LROs, Idempotency-Key, retries, ETag/If-Match, RFC 9457, RFC 9421, CloudEvents, and versioning.
  Not for TCP/IP/UDP/DNS/TLS/QUIC/SSE/WS transport (network-and-transport-protocols), JWT/KMS
  (backend-security), or PG ops (postgres-internals-and-ops).
---

# API Design, HTTP Semantics & Contract Evolution

Principal-level consumer-centric REST API design, HTTP/1.1–3 contract semantics, async/idempotency/webhook/file protocols, OpenAPI 3.1/Spectral governance, and backward/forward-compatible contract evolution anchored to Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis, and S3.

## Activate When
- **Resource modeling, naming, IDs & types:** Hierarchy vs. references/in-lining, 7 canonical model derivations, singletons, associations, polymorphism, ready-to-use supporting/processed data, opaque/non-sensitive IDs, root JSON objects, 3-state `null`, RFC 7493 decimal/`> 2^53 - 1` strings, UTF-8 NFC, ISO 8601.
- **Standard/custom methods, PATCH & collective ops:** Uniform CRUD, `405`/`406`/`409`/`412`/`413`/`415`/`428`, RFC 9457 exhaustive validation, `Prefer` (RFC 7240), `Accept-Language` rules, `POST /res:verb`, field masks / RFC 7396 / RFC 6902 `PATCH` & BOPLA DTO isolation, `:copy`/`:move`, atomic vs. `207` bulk, `:purge` (`force: false`), `validateOnly`.
- **Pagination, filtering, FTS & geo wire:** Opaque AEAD keyset cursors (`maxPageSize`, `nextPageToken`, `200 []`), `POST /resources/search` for sensitive/long filters, hermetic allowlisted filter ASTs, `websearch_to_tsquery` + post-`LIMIT` snippets, aggregate DTOs, MVT/GeoJSON `[lon, lat]`.
- **LROs, jobs, idempotency, retries & lifecycle:** `202` `/operations/{id}` (`:wait`, polling hints, RFC 9457 error, `Prefer: respond-async`), planned-outage `503`/`202`, `Job` + `:run` + `Execution`, PostgreSQL-atomic `Idempotency-Key` + business-duplicate guard, Full Jitter & delta-seconds `Retry-After`, soft delete (`expireTime <= now`), revisions.
- **HTTP semantics, signatures & evolution:** RFC 9110–9114 headers, quoted strong `ETag` (`If-Match` `412`/`428`), `Cache-Control` + `Vary`, `RateLimit` (RFC 9651), HTTP/2 desync & cache poisoning, 0-RTT `425`, RFC 9421 + RFC 9530 + Standard Webhooks, asymmetric breaking-change matrix, `/vN` versioning, RFC 9745 `Deprecation: @<epoch>` & RFC 8594 `Sunset`.
- **Capability flows, files, webhooks & OpenAPI 3.1 governance:** Natural-language capability discovery, flexible data-saving flows, Bounded-Context API splitting/BFFs, presigned S3 upload/download offloading, CloudEvents 1.0 webhooks/callbacks + SSRF guard, OpenAPI 3.1/JSON Schema 2020-12 shared libraries, OAuth 2.1 scopes, Spectral CI linting & semantic diff.

Sibling boundaries: `network-and-transport-protocols` (TCP/IP, IPv4/IPv6, MTU/ICMP/PMTUD, NAT/SNAT, UDP, DNS/DNSSEC, TCP state/RTO/Nagle/Persist/CUBIC/BBR/Keepalive, TLS 1.3/DTLS/IPsec wire, HTTP/2–3/QUIC framing, mobile RRC, SSE/WS/WebRTC transport), `backend-security` (OAuth 2.1/OIDC/JWT/Argon2id/KMS/HSM/DB RLS), `privacy-and-human-factors` (PbD governance/de-ID/account ceremonies), `postgres-internals-and-ops` / `postgres-sql-and-query-craft` (storage/MVCC/DDL/SQL tuning), `event-streaming-and-kafka` (Kafka brokers/EOS/watermarks), `geospatial-telemetry-and-fanout` (PostGIS/H3/GPS anti-spoofing/Valkey fan-out).

## Tie-Breaker Order
1. **Wire Safety, Atomicity & Security > Convenience.** Reject ambiguous framing, unauthenticated/unsigned replays, SQL-interpolated filters, non-atomic idempotency races, and silent destructive defaults before optimizing ergonomics.
2. **Contract Predictability & Non-Breaking Evolution > Short-Term Shortcuts.** Paginate unbounded lists from v1, enforce uniform standard-method semantics, separate `PATCH` from `PUT`, and publish explicit compatibility/deprecation policies.
3. **Explicit State & Error Semantics > Implicit Inference.** Distinguish present/`null`/omitted, `405`/`403`/`404`, `409`/`412`, transport failure vs. embedded LRO failure, and delta-seconds `Retry-After` vs. clock-dependent dates.
4. **RTT & Payload Discipline > Chatty Over-Fetching.** Use aggregate read contracts, minimal default field projections, keyset cursors, MVT/S3 offloading, and HTTP/2–3 multiplexing to bound tail latency and bandwidth.

## Pre-Work Algorithm
### Mode A: Design / Implement
1. **Classify the API boundary:** Identify resource ownership/relationships, mutability/idempotency needs, sync vs. async (`202` LRO / `Job`), pagination/filter/wire format, and compatibility/deprecation tier.
2. **Open ONLY matching reference(s)** from the Routing Table below.
3. **Apply & verify:** Enforce every Binary Gate & Hard NEVER; validate request/response DTOs, status codes, `ETag`/idempotency concurrency, pagination/filter edge cases, and OpenAPI schema diffs with automated tests.

### Mode B: Audit / Review
1. **Inspect critical paths:** Route verbs/status codes (`405`/`409`/`412`/`415`/`422`), DTO mass-assignment isolation, pagination tokens/bounds, filter AST allowlists, `PATCH`/`PUT` clobbering, `Idempotency-Key` DB atomicity & principal scoping, retry eligibility/jitter, LRO error/SLO isolation, HTTP headers/caching/TLS/RFC 9421 signatures, and deprecated zombie routes.
2. **Report & fix:** For each finding, state `(Violated Invariant, Concrete Failure/Attack Trace, Sound Fix + Verification Test)` and close all failing Binary Gates.

## Binary Gates (Must Pass)
- [ ] **Resources, Naming & Types:** All JSON bodies use top-level objects (never bare root arrays/primitives); paths have no trailing slashes (`< 2,000` chars); IDs are opaque/non-sensitive (sensitive lookups use `POST /resources/search`) and never reused; exact decimals and `> 2^53 - 1` ints serialize as JSON strings (RFC 7493); ISO 8601 UTC dates/durations; UTF-8 NFC rejecting over-length/NUL (`400`, never truncate); bounded lists/maps; no polymorphic `DELETE /*/*` or root singletons.
- [ ] **Methods, PATCH & Collectives:** Standard CRUD has zero external side effects and strong read-your-writes; exact statuses (`405`+`Allow`, `406`, `409` domain conflict, `412` failed supplied precondition, `428` missing mandatory `If-Match`, `413`, `415`+`Accept-Post`/`Accept-Patch`, `400`/`422` for missing body refs); single-pass exhaustive RFC 9457 `errors[]` (RFC 6901 `/a/0/b`); immutable per-endpoint DTOs (BOPLA); `PATCH` avoids array-index addressing; bulk specifies all-or-nothing vs. ordered `207 Multi-Status`; `:purge` defaults `force = false`; `validateOnly` has zero side effects.
- [ ] **Pagination, Filtering & Wire Formats:** Unbounded `List` paginated from v1 (`min = 1`, AEAD keyset `pageToken` with context AAD, `nextPageToken` sole stop signal, `200 OK { data: [] }` on empty, all query params optional, zero `OFFSET`/HTTP `Range`); sensitive/long filters use `POST /resources/search`; filters use bounded allowlisted AST + bound SQL params (zero raw user regexes); FTS uses `websearch_to_tsquery` + non-HTML highlights; GeoJSON `[lon, lat]`, valid `(z, x, y)` tiles.
- [ ] **LROs, Idempotency, Retries & Lifecycle:** Slow work returns `202` + `/operations/{id}` (separate `:wait`, `200` + embedded RFC 9457 on failure, polling hints, uniform `expireTime`, `Prefer: respond-async`); `Job` + `:run` + immutable `Execution`; non-idempotent writes use PostgreSQL-atomic `(principal, method, route, Idempotency-Key)` (exact replay on completed match, `409` in-flight, `422` payload mismatch); retries use Full Jitter + eligibility allowlist + capped delta-seconds `Retry-After`; soft-delete purges only when `now >= expireTime`.
- [ ] **HTTP Pipeline, Signatures & Evolution:** Terminal filter sets `application/json; charset=utf-8`, `nosniff`, `DENY`, `Cache-Control: no-store, private` on dynamic APIs (`Cache-Control` + quoted strong `ETag` + `Vary: Origin, Accept, Accept-Language, Prefer` on cacheable/negotiated APIs); plain HTTP rejected; 0-RTT blocked on mutations (`425`); RFC 9421 + RFC 9530 / Standard Webhooks verified over raw bytes with mandatory components, freshness & pinned alg; `RateLimit` RFC 9651 headers; asymmetric breaking-change matrix enforced via CI semantic OpenAPI diff, path `/vN` versioning, RFC 9745 `Deprecation: @<epoch>` + RFC 8594 `Sunset`, zero zombie routes.
- [ ] **Flows, Files, Webhooks & OpenAPI 3.1 Governance:** Zero client-enforced internal invariants; flexible multi-step data-saving (`COMPLETE`/`INCOMPLETE`); large files offloaded off gateways via `303` presigned downloads & `POST .../upload-requests` `{method, url, headers}` (magic-byte + malware scan); optional CloudEvents 1.0 (`<= 64 KB`) webhooks with `< 200 ms` `2XX` ack, pull fallback & SSRF-hardened callback egress; OpenAPI 3.1 (anchored `pattern: "^...$"`, OAuth 2.1 scopes — zero `implicit`, `500` schema lock, stripped `x-implementation-notes`) + versioned Spectral CI linting.

## Hard NEVER Guards
- **NEVER** ship an unpaginated unbounded `List`, expose raw `OFFSET`/`LIMIT` or HTTP `Range` pagination, stop paging on a short page while `nextPageToken` is non-empty, return `404` for an empty search, or return bare JSON arrays/primitives at body root.
- **NEVER** delegate internal business invariants to clients, trigger external side effects inside standard CRUD, return `404` for unsupported methods (`405`), misuse `412` for domain conflicts (`409`), mutate arrays by index (`items[0]`), or invent unassigned HTTP status codes.
- **NEVER** serialize money or `> 2^53 - 1` ints as JSON numbers, silently truncate input, interpolate user filters or execute raw user regexes in SQL/JVM, allow filterless bulk `DELETE` / `:purge` with `force = true` default, translate property names/codes via `Accept-Language`, or emit raw HTML in JSON.
- **NEVER** use non-atomic RAM caches or unscoped global keys for `Idempotency-Key`, return `409` instead of replaying a completed `Idempotency-Key`, retry ambiguous `500`/`502`/`504` on non-idempotent writes without `Idempotency-Key`, or use tiny fixed jitter / HTTP-date `Retry-After`.
- **NEVER** place tokens, PII, or sensitive lookup IDs/filters in URLs, trust caller-supplied RFC 9421 `headers`/`alg`, call dynamic webhook/callback URLs without SSRF defense, process webhooks synchronously before `2XX`, allow mutations over 0-RTT, or version sub-API resources/operations.
- **NEVER** use unanchored JSON Schema `pattern`, OAuth `implicit` flow, OpenAPI 3.0 `format: binary`/`type: float`, leak internal `x-implementation-notes` or DB errors externally, or leave deprecated zombie routes active.

## Routing Table (Open Only What Applies)
| Task or Engineering Boundary | Open Reference |
|---|---|
| Resource layout/hierarchy, 7 model derivations, singletons, associations, polymorphism, ready-to-use data, naming/units, opaque vs. sensitive IDs, root JSON objects, 3-state `null`, RFC 7493, UTF-8 NFC, extensibility | [resource-modeling-naming-and-types.md](./references/resource-modeling-naming-and-types.md) |
| Standard CRUD, `405`/`406`/`409`/`412`/`415`/`428`, exhaustive RFC 9457 validation, `Prefer`, `Accept-Language`, custom `:verb`, field masks / RFC 7396 / RFC 6902 `PATCH` & BOPLA, `:copy`/`:move`, atomic vs. `207` bulk, `:purge`, `:import`/`:export`, `validateOnly` | [methods-partial-updates-and-collectives.md](./references/methods-partial-updates-and-collectives.md) |
| Keyset AEAD `pageToken` pagination (`200 []`), `POST /resources/search`, hermetic allowlisted filter ASTs, `websearch_to_tsquery` FTS, aggregate DTOs, S3 offloading, MVT/GeoJSON `[lon, lat]` & tile manifests | [pagination-filtering-search-and-geo-wire.md](./references/pagination-filtering-search-and-geo-wire.md) |
| `202` LROs (`/operations/{id}`, `:wait`, polling hints, RFC 9457 error, `Prefer: respond-async`), planned-outage `503`/`202`, `Job` + `:run` + `Execution`, PostgreSQL-atomic `Idempotency-Key` + business-duplicate guard, Full Jitter retries & delta-seconds `Retry-After`, soft delete & revisions | [async-lros-idempotency-retries-and-lifecycle.md](./references/async-lros-idempotency-retries-and-lifecycle.md) |
| HTTP/1.1–3 headers, quoted strong `ETag` (`412`/`428`), `Cache-Control` + `Vary`, `RateLimit` RFC 9651, desync & cache poisoning, 0-RTT `425` & SSRF, RFC 9421 + RFC 9530 + Standard Webhooks, Avro/Protobuf evolution, breaking-change matrix, `/vN` versioning, RFC 9745/8594 deprecation | [http-semantics-wire-protocols-and-evolution.md](./references/http-semantics-wire-protocols-and-evolution.md) |
| Capability discovery & flexible data-saving flows, Bounded-Context API splitting/BFFs, API styles, file uploads/downloads & presigned gateway offloading, CloudEvents 1.0 webhooks/callbacks, OpenAPI 3.1/JSON Schema 2020-12 libraries, OAuth 2.1 scopes, ADRs & Spectral CI linting | [openapi-governance-flows-and-files.md](./references/openapi-governance-flows-and-files.md) |
