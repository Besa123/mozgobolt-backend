# HTTP Semantics, Wire Protocols, Signatures & Contract Evolution

## 1. HTTP Semantics, Headers, Framing & Caching (RFC 9110–9114)
1. **Strict Content-Type & terminal header filter:**
   - Require exact `Content-Type: application/json` (`415 Unsupported Media Type` otherwise) on body-bearing `POST`/`PUT`/`PATCH` to block cross-origin `<form enctype="text/plain">` JSON-XSS.
   - Always emit `Content-Type: application/json; charset=utf-8` (NEVER reflect `Accept` charset -> blocks UTF-16BE JSON hijacking).
   - Attach security headers in an **always-run terminal filter** (covering `4xx`/`5xx` error paths!): `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `X-XSS-Protection: 0`, `Cache-Control: no-store, private` (on all authenticated/dynamic APIs), minimal API CSP (`default-src 'none'; frame-ancestors 'none'`), and strip `Server` banners.
2. **Transport, Redirects & Origin Isolation:**
   - **Reject plain HTTP on APIs** rather than redirecting (`301`/`308`): API clients send credentials on request #1 before seeing a redirect. Never emit long HSTS `max-age` on `localhost`.
   - Use **`303 See Other`** (never `307`) on post-auth redirects to prevent POST-body/credential replay.
   - Emit **`Vary: Origin`** (and `Vary: Origin, Access-Control-Request-Method, Access-Control-Request-Headers` + **`Access-Control-Max-Age`** on `204` CORS preflights to avoid an extra `OPTIONS` RTT per non-simple request) whenever reflecting an allowlisted `Access-Control-Allow-Origin` (`403` on disallowed origin; never `*` with credentials). Isolate tenant web/API origins onto dedicated domains (never shared cloud/CDN parent domains).
   - On cacheable resources, let the **server** define caching policies from the **shortest-lived field** in the payload — always pair freshness (`Cache-Control: max-age=...` or `no-cache` for mandatory revalidation) AND revalidation (`ETag` -> `If-None-Match` -> `304 Not Modified`), and list every selecting header in **`Vary`** (`Origin, Accept, Accept-Language, Prefer`).
   - Under capability-based REST URLs, HATEOAS hypermedia links (`OPTIONS`/`Allow`, RFC 8288 `Link`, HAL, Siren) are a security requirement (clients cannot guess unforgeable sub-resource URIs); otherwise offer hypermedia only via content negotiation when dynamic/AI clients benefit, and **never hide essential domain data** (e.g., `cancellable` flag, source ID) solely inside hypermedia metadata. Enforce `Referrer-Policy: no-referrer` / `rel="noopener noreferrer"` and append an explicit `#` fragment on external 3xx `Location` redirects so browsers do not forward `#<capability>` fragments to third parties.
   - **Never put tokens, secrets, PII, usernames, or hashed usernames in URLs/query strings** (`DELETE /sessions`, never `DELETE /sessions/{token}`; use `POST /resources/search` for sensitive filters — leaks via logs, browser history, and `Referer`).
3. **Optimistic Concurrency & Conditional Requests (RFC 9110 §8.8.3, §13 & RFC 6585):**
   - Emit `ETag` strictly **double-quoted** (`ETag: "v42"`); use `If-Match` with a **strictly monotonic versioned strong `ETag`** (rejecting weak `W/` tags; returning **`412 Precondition Failed`** on mismatch and **`428 Precondition Required`** when `If-Match` is mandatory and omitted) and `If-None-Match: *` for create-only `PUT`s. Never rely on `Last-Modified` / `If-Modified-Since` (1-second resolution) or pure content-hash `ETag` (`A -> B -> A` ABA replay).
4. **HTTP/1.1–2 Request Smuggling / Desync & Web Cache Poisoning/Deception:**
   - Run HTTP/2 end-to-end OR strictly reject `Transfer-Encoding`, duplicate/mismatched `Content-Length`, `CL+TE`, and CRLF/control chars in HTTP/2 header names/values before downgrading to HTTP/1.1.
   - Enable strict Netty/Ktor header validation (`validateHeaders = true`) and never silently ignore `Content-Length` on `POST`/`PUT` (`CL.0`/`H2.0`).
   - Reject unexpected path suffixes/delimiters (`/me/profile.css`, `;`, encoded `%2f`) with `404`/`400` (blocks Web Cache Deception); NEVER build redirects/links from untrusted `X-Forwarded-Host`, `X-Original-URL`, or `X-Rewrite-URL`.
5. **Auth, Rate-Limit & Error Header Semantics (RFC 9457, RFC 9651, RFC 6648):**
   - `401 Unauthorized` + `WWW-Authenticate: Bearer` (`error="invalid_token"`); `403 Forbidden` + `error="insufficient_scope", scope="..."`; `429 Too Many Requests` + delta-seconds `Retry-After: <seconds>` + IETF **`RateLimit`** / **`RateLimit-Policy`** Structured Fields (`"default";r=90;t=20`, `"default";q=100;w=60` — avoid new `X-` prefixes per RFC 6648); `201 Created` + `Location`.
   - **RFC 9457 Problem Details** (`application/problem+json`) with secret-free opaque correlation ID (`type`, `title`, `status`, `detail`, `instance`, `errors[]` using RFC 6901 `/a/0/b` JSON Pointers). Return **uniform non-informative failure responses** on auth/crypto/payment boundaries.

## 2. TLS 1.3 Physics, Outbound Egress & Protocol Explicitness
- **TLS 1.3 (RFC 8446):** Cuts full handshakes from 2-RTT (TLS 1.2) to **1-RTT**, caps records at 16 KB, removes compression (CRIME), CBC (POODLE/BEAST), and weak DH groups (Logjam), and supports record zero-padding against traffic analysis.
  - **0-RTT Early Data Replay Guard (RFC 8446 §8):** 0-RTT early data is **NOT replay-protected** — NEVER allow non-idempotent API mutations (`POST`/`PUT`/`PATCH`/`DELETE`) over TLS 1.3 0-RTT (`425 Too Early`) without application-layer anti-replay defenses.
- **Backend HTTP Client TLS & Outbound SSRF/DNS-Rebinding Hardening:**
  - Permit TLS 1.3 / TLS 1.2 AEAD+FS only; explicitly call `SSLParameters.setEndpointIdentificationAlgorithm("HTTPS")` (custom `SSLParameters` silently disables hostname verification!), retain `TLS_EMPTY_RENEGOTIATION_INFO_SCSV` if customizing suites, pin issuing CA in trust store (never leaf cert), prefer 128-bit AEAD tags, and extract mTLS peer identities ONLY from post-handshake connection state.
  - For outbound HTTP/webhook egress: allow `http`/`https` only, validate ALL `InetAddress.getAllByName()` addresses (blocking loopback, link-local/IMDS, RFC 1918, IPv6 ULA `fc00::/7`, CGNAT `100.64.0.0/10`), disable auto-redirects (revalidate every hop with hop cap + resolve relative `Location`), prevent URL parser differentials, pin validated IP at socket connect, and validate strict `Host` allowlists on internal APIs.
- **Protocol Explicitness, Pre-Auth & Decompression Bounds:**
  - Never rely on implicit context or hop-by-hop TLS alone across relays: bind sender, audience (`aud`), role/direction, protocol version, domain separator, freshness, negotiated capabilities, and full business parameters inside one authenticated envelope.
  - Apply the **7 High-Trust API Rules**: AuthN/AuthZ/Revocation strictly server-side (never trust first-party clients); copy-in / pass-by-value before validation (zero TOCTOU); validate for exact downstream purpose (allowlist reject + Filter-then-Transform, aligning with RFC 9413 rejection of permissive input tolerance); secret-free correlation errors; constant-time crypto; audit domain abuse.
  - **Stateless pre-auth & bounds:** Never allocate heavy server state/CPU for unauthenticated callers (SYN-cookie principle), keep unauthenticated amplification `<= 1:1`, cap **decompressed** bytes incrementally during streaming decompression (zip-bomb guard), ban caller-tunable crypto/algorithm parameters, and avoid overloading one token with orthogonal authorizations.

## 3. HTTP Message Signatures & Webhooks (RFC 9421 + RFC 9530)
- **Asymmetric vs. Symmetric choice:**
  - Require **asymmetric digital signatures** (`Ed25519` / `ECDSA-P256` / `RSA-PSS` — client-generated keypair, private key never leaves client) whenever **third-party nonrepudiation** is required (financial/legal audit trails).
  - Use **HMAC-SHA256** (RFC 9421 `hmac-sha256` or **Standard Webhooks**: `webhook-id`, `webhook-timestamp`, `webhook-signature` `v1,<b64>` over `${id}.${timestamp}.${rawBody}`) with per-endpoint rotated secrets when origin + integrity suffice without third-party nonrepudiation.
- **Mandatory RFC 9421 + RFC 9530 Verification Checklist:**
  1. Sign/verify over **raw HTTP wire bytes** — never re-serialized JSON (property order and Unicode normalization alter bytes). Hash request bodies into **`Content-Digest: sha-256=:<base64>:`** (RFC 9530, replacing deprecated `Digest` RFC 3230).
  2. Emit **`Signature-Input`** + **`Signature`** using **RFC 9651 Structured Field Values** (`:base64:` Byte Sequences, `@<epoch>` Dates — never hand-roll `.split('=')`, which breaks Base64 `=` padding and quoted strings!).
  3. **Server-enforced minimum covered components:** NEVER trust the caller's declared component list alone! Reject any request that does not cover `@method`, `@authority`, `@path`, `@query`, `content-digest` (for body-bearing methods), and `created`.
  4. **Anti-replay & pinning:** Enforce bounded `created` timestamp freshness window (e.g., ±5 min) + nonce/signature-ID dedup window, pin verification algorithm strictly to the registered server-side key record (ignore untrusted caller `alg`), and use **constant-time comparison** for digests/MACs.

## 4. Real-Time Delivery & Event Wire Protocols
### Server-to-Client Delivery Matrix
| Protocol | Direction & Limits | Mandatory Wire Rules |
|---|---|---|
| **Mobile Push (FCM/APNs)** | Async wake-up, ~4 KB payload cap, no web | Best-effort nudge only; carry opaque notification ID, never sensitive PII. |
| **Long Polling** | Simulated push | High server/header overhead; prefer SSE unless constrained by legacy proxies. |
| **SSE (WHATWG)** | Unidirectional server -> client | **Mandate HTTP/2 (RFC 9113) or HTTP/3 (RFC 9114)** for browser SSE (HTTP/1.1 caps 6 connections/origin -> tabs starve REST calls!); emit `Content-Type: text/event-stream; charset=utf-8`, `Cache-Control: no-cache, no-transform`, `X-Accel-Buffering: no`, and support `Last-Event-ID`. |
| **WebSockets (RFC 6455 / 8441 / 9220)** | Bidirectional full-duplex | Always use `wss://`; prefer **RFC 8441/9220** over HTTP/2–3; **explicitly validate `Origin` server-side** (browsers ignore CORS on WS -> CSWSH); disable unsafe RFC 7692 `permessage-deflate`; use close code **`1001`** (server draining -> jittered reconnect) vs. **`1008`** (auth/policy revoked -> stop retrying). For proxy tunnel timeouts, HoL backpressure, TCP/TLS/HTTP/2–3/QUIC/mobile radio physics, and WebRTC, open sibling skill `network-and-transport-protocols`. |

### Commands vs. Events vs. Queries & Binary Schema Evolution
- **Message taxonomy:** `Command` (imperative request for future state change, optional reply, confined within one bounded context), `Event` (immutable past fact, zero reply expectation, cross-boundary), `Query` (side-effect-free lookup, always replies).
- **Schema evolution (Avro / Protobuf / JSON Schema — never Java Serialization):**
  - Validate via Schema Registry (`BACKWARD`/`FULL` compatibility: for `FULL`, add/remove ONLY optional fields with defaults; cache 5-byte wire schema ID header) and review schemas via Git PRs.
  - **Avro nullable union trap:** For `["null", "string"]`, default MUST be JSON `null`, NEVER string `"null"` (violates Avro first-branch default rule).
  - Carry tracing/lineage/encryption metadata in record **headers** so routers never parse opaque payloads.
  - Across breaking event changes, run **Dual Schema Upgrade Windows** (`topic-v1` + `topic-v2` with streaming up/down-converters).
- **Mixed-version rolling binary wire upgrades:** Support per-API version negotiation (`ApiVersionsRequest`), feature flags, and **always upgrade servers/brokers before clients** (new servers speak old wire versions; old servers reject new ones; avoid costly server-side message down-conversion). For ultra-low-latency feeds, convert verbose gateway protocols (e.g., FIX) to compact binary (e.g., SBE) at the edge.

## 5. API Versioning, Breaking-Change Matrix & Governance
1. **Asymmetric Output vs. Input Breaking-Change Matrix (Success + Error Bodies, Headers, Paths, Flows):**
   - *Output (responses):* Adding new fields, optional -> required, and tightening `maxLength` are compatible; renaming, moving, removing required fields, required -> optional, changing type/format/unit/meaning, **adding enum values** (if interpreted), and **increasing `maxLength`** (breaks consumer DB `VARCHAR(N)` columns!) are **BREAKING**.
   - *Input (requests):* Adding optional fields (even containing required sub-fields), required -> optional, expanding numeric/length bounds, and **adding enum values** are compatible; adding required fields, optional -> required, renaming/moving, tightening numeric/length bounds (e.g., adding `maxItems`!), removing enum values, **retrofitting pagination** without defaulting to legacy full results, and adding mandatory `If-Match` are **BREAKING**.
   - *Paths, Methods, Statuses, Flows, Security & Invisible Contract (Hyrum's Law):* Changing paths/methods (`404`/`405`), changing status codes (`200 -> 201` breaks strict `=== 200`; `400 -> 422`), inserting mandatory flow steps (silent break!), replacing security schemes, shrinking scopes, altering undocumented gateway `429` shapes, or regressing latency past client timeouts are **BREAKING**; expanding scopes carelessly causes **security breaches**. Guard every PR with automated **OpenAPI semantic diff** in CI!
2. **Versioning Discipline:**
   - **Version the interface contract, NEVER implementation builds** (`info.version: "1.2"`, optional `.PATCH` for doc-only edits — never `app-build.2025...`).
   - Prefer **path-level major versioning (`/v2`)** via OpenAPI `servers.url` (avoid query-param versioning; **NEVER version individual resources or operations** inside one API like `/v1/a` + `/v2/b`).
   - Strategies: *Perpetual Stability* (stay on `v1` as long as possible; accumulate breaks for `v2`), *Agile Instability* (sliding `Preview`/`Current`/`Deprecated`), or *SemVer* / *ISO-date* (`YYYY-MM-DD` for regular cadences). Support concurrent major versions via single-instance request/response adapters rather than duplicating infrastructure.
3. **Deprecation, External Security Notes & Zombie API Elimination (OWASP API9):**
   - Emit **RFC 9745 (`Deprecation: @<unix-epoch>` RFC 9651 Date item — NOT boolean `true` or HTTP-date!)** + **RFC 8594 (`Sunset: <HTTP-date>`)** + **RFC 8288 `Link: <...>; rel="deprecation"` / `rel="sunset"`** with published removal timelines.
   - Publish **External Security Notes (ESNs)** directly in **OpenAPI 3.1** specs (validation ownership, caller obligations like webhook signature checks, unsupported use cases). Redesign any API callers repeatedly misuse rather than piling on doc warnings.
   - Maintain an **authoritative OpenAPI inventory + Spectral CI gate** and physically decommission deprecated `/v1` zombie routes (never leave unmonitored legacy routes running). Apply identical zero-trust validation to all third-party API responses, redirects, and webhooks (OWASP API10).

## 6. Failure Traces
| Temptation / Bug | Concrete Failure / Attack Trace | Sound Fix |
|---|---|---|
| Skipping `Content-Type: application/json` check or reflecting `Accept` charset | Cross-origin `<form enctype="text/plain">` submits JSON-shaped CSRF payload; UTF-16BE reflection enables JSON hijacking. | Reject non-`application/json` with `415`; hardcode `Content-Type: application/json; charset=utf-8` in terminal filter. |
| Allowing HTTP/2 -> HTTP/1.1 downgrade without rejecting `TE`/CRLF/dup `CL` | Request smuggling desynchronizes proxy and backend, hijacking another user's request/session. | Run HTTP/2 end-to-end or reject `TE`, duplicate `CL`, and CRLF/control chars strictly (`validateHeaders = true`). |
| Trusting caller's `headers` list or skipping `created` check in HTTP Signatures | Attacker sends `headers="date"` (omitting method, path, host, body digest) to replay one signature across arbitrary `DELETE` endpoints forever. | Implement RFC 9421 + RFC 9530 with server-enforced mandatory components (`@method`, `@authority`, `@path`, `@query`, `content-digest`, `created`), freshness + nonce guard, and server-pinned key algorithm. |
| Allowing non-idempotent `POST` over TLS 1.3 0-RTT early data | Network attacker replays 0-RTT packet -> server executes transfer/order twice before TLS handshake completes. | Reject non-idempotent methods on 0-RTT (`425 Too Early`) or require application-layer idempotency/anti-replay. |
| Serving browser SSE over HTTP/1.1 or without `X-Accel-Buffering: no` | Opening 6 browser tabs exhausts HTTP/1.1 per-origin pool and freezes all REST API calls; Nginx buffers SSE chunks indefinitely until timeout. | Serve browser SSE over HTTP/2 or HTTP/3 with `X-Accel-Buffering: no` and `Cache-Control: no-cache, no-transform`. |
| Using `Last-Modified` or content-hash `ETag` for optimistic locking | Sub-second concurrent writes collide on same second (`Last-Modified`); `A -> B -> A` state transition produces identical content hash (`ETag`), permitting stale overwrite. | Use strictly monotonic versioned `ETag` with `If-Match` (`412 Precondition Failed`). |
