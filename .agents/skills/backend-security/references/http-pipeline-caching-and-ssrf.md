# HTTP Pipeline, Desync, Caching, API Hardening & SSRF

Concrete rules for request middleware ordering, HTTP/1.1 & HTTP/2 request smuggling, `<1ms` single-packet races, OWASP API Top 10 (2023), CWE-434 file uploads, JSON-API XSS/CORS/caching headers, SSRF/DNS rebinding/IMDSv2, and E2E request-object integrity.

---

## 1. Canonical Request Security Pipeline

Enforce controls in this exact order (in Ktor: plugin installation order in `Modules.kt` + route builders):

```text
HTTPS/TLS -> Rate-Limiting -> CORS Preflight -> Authentication (populate subject ONLY)
  -> Audit Start -> Access Control (401/403) -> Copy-In Validation -> Handler
  -> Audit End + Terminal Security Headers (always-run / StatusPages)
```

- **Rate-limiting & Stateless Pre-Auth run FIRST:** Must be strictly cheaper than normal processing, stateless/O(1) before allocating memory/DB/KDF work (SYN-cookie principle, edge throttling), non-blocking (`tryAcquire()` -> `429 Too Many Requests` + `Retry-After`), and execute before password hashing (~100ms / 32 MiB) or DB audit writes. Enforce **<=1:1 unauthenticated outbound-to-inbound amplification**, **per-tenant quota isolation**, bot/scraper throttling, and both cluster-wide (edge proxy) and per-instance (`cluster_target / N`, strictly below verified saturation) caps; mandate **jittered exponential backoff** on all client retries to prevent thundering-herd self-DDoS. Separate **L4 SYN-flood absorption / DDoS economics** from L7 inspection, and **never fail auth/abuse rate limiters wide open during quota-store outages** (degrade to bounded local in-memory limiting). Harden against **Query-of-Death** poison requests and configure **consistent-hash DoS fallbacks** when hot keys overload one shard.
- **CORS preflight runs BEFORE authentication:** Browsers never attach credentials to preflight `OPTIONS` requests; authenticating first breaks every preflight with `401`. Identify preflight by `method == OPTIONS` AND presence of `Access-Control-Request-Method`. Return `204 No Content` (allowed) or `403 Forbidden` (denied).
- **Authentication NEVER halts:** Auth middleware sets `subject` on valid credentials and leaves it absent on invalid/missing credentials. Only Rate-Limiting and Access Control reject requests so failed/unauthenticated probes always reach Audit Logging and public routes stay clean.
- **Terminal headers run on EVERY response (including 4xx/5xx):** Normal post-handlers are bypassed on exceptions; ensure response headers run on `StatusPages` / error responses unconditionally.

---

## 2. HTTP/2 Desync, Single-Packet Races, OWASP API Top 10 & Uploads

- **HTTP/1.1 & HTTP/2 Request Smuggling / Desync:**
  - Run **HTTP/2 end-to-end** (proxy -> backend) wherever supported, OR strictly reject `Transfer-Encoding`, duplicate/mismatched `Content-Length`, `CL+TE`, and `\r`/`\n`/control chars in HTTP/2 header names/values before downgrading to HTTP/1.1 (`H2.CL`/`H2.TE`/H2 CRLF/`H2.0`/`CL.0`).
  - Enable strict Netty/Ktor header validation (`validateHeaders = true`).
- **Single-Packet Race Conditions (<1ms HTTP/2 Multiplexing):**
  - Attackers pack 20+ HTTP/2 request frames into a single TCP packet, arriving within `<1ms` and defeating naive app-memory checks or non-atomic `SELECT -> check -> UPDATE`.
  - Enforce single-use coupons, balances, rate limits, shift assignments, and multi-step state transitions atomically in PostgreSQL (`UPDATE ... WHERE balance >= $1`, `UNIQUE`, `SELECT ... FOR UPDATE`, `SERIALIZABLE`) or Valkey Lua scripts.
- **OWASP API Top 10 (2023) & Top 10:2025 (A01–A10) Structural Guards:**
  - **Object concealment (`404` over `403`):** Return `404 Not Found` rather than `403 Forbidden` on unauthorized reads/writes of private resource IDs whenever object existence itself is sensitive (blocks BOLA ID enumeration); centralize AuthN at the gateway/Policy Proxy but enforce **resource-level AuthZ (BOLA/BFLA) inside services**.
  - **BOPLA / Mass Assignment (`API3`):** Bind JSON exclusively to explicit per-endpoint immutable request/response DTOs — never directly onto persistence entities/ORM models; allowlist writable fields per role.
  - **Resource & Spend Caps (`API4`), Business Flows (`API6`), Zombie APIs (`API9`) & Unsafe 3rd-Party APIs (`API10`):** Cap pagination limits, batch array sizes, nesting depth, and per-tenant external-API spend (SMS/email/LLM/geo); guard sensitive flows against automated hoarding/scalping; maintain an authoritative OpenAPI inventory in CI and physically decommission deprecated `/v1` zombie routes; apply full 5-stage validation, timeouts, and SSRF redirect blocks to **all third-party API responses and webhooks**.
- **Hardened File Uploads (`CWE-434`):** Verify magic bytes (never trust filename extension or client MIME), decode and re-encode images from pixels (stripping polyglots & EXIF GPS), store outside webroot under CSPRNG keys, and serve from an isolated sandbox domain with `Content-Disposition: attachment` + `X-Content-Type-Options: nosniff`.

---

## 3. JSON-API XSS, Security Headers, Web Cache & CORS

Pure-JSON APIs are **not** immune to XSS: in SPA architectures, any script executing in the API's origin inherits Same-Origin Policy (SOP) access to that origin's session/data.

### Mandatory Headers on Every API Response (Normal AND 4xx/5xx Errors)
| Header | Required Value | Threat Defeated |
|---|---|---|
| Request `Content-Type` | Require `application/json` on `POST`/`PUT`/`PATCH` (`415` on mismatch) | Blocks cross-origin HTML `<form enctype="text/plain">` JSON-smuggling reflected XSS. |
| Response `Content-Type` | `application/json;charset=utf-8` (hardcoded; never copy `Accept`) | Prevents HTML rendering of error bodies & UTF-16BE JSON hijacking. |
| `X-Content-Type-Options` | `nosniff` | Prevents browser MIME-sniffing JSON into HTML/JS. |
| `X-Frame-Options` | `DENY` | Prevents framing / drag-and-drop clickjacking in legacy browsers. |
| `Content-Security-Policy` | `default-src 'none'; frame-ancestors 'none'; sandbox` | Minimal API CSP blocking scripts, loads, and framing. |
| `X-XSS-Protection` | `0` | Disables buggy legacy browser XSS auditors (OWASP guidance). |
| `Cache-Control` | `no-store, private` (default globally; opt-in per safe public route) | Prevents sensitive responses persisting in shared proxies/CDNs (Web Cache Deception) or browser caches. |
| `Server` | `""` (strip version banner) | Prevents framework/runtime version fingerprinting. |
| `Strict-Transport-Security` | `max-age=31536000` (prod HTTPS if browser-visited; NEVER long `max-age` on `localhost`) | Forces HTTPS in browsers; avoids locking out local plain-HTTP dev. |

- **Web Cache Poisoning & Deception Defense:** Strip or strictly validate untrusted forwarding headers (`X-Forwarded-Host`, `X-Original-URL`, `X-Rewrite-URL`) at the edge proxy — never build links, redirects, or routes from them. Enforce **strict exact route matching** rejecting unknown static path suffixes/delimiters (`/api/me/profile.css`, `;`, `%2f`) with `404`/`400` so CDNs cannot cache authenticated JSON as static assets. Ensure every response-varying header is keyed or listed in `Vary`.
- **Error hygiene & HTTP method allowlist:** Always serialize errors via the JSON serializer (zero raw invalid input, exception class names, SQLSTATEs, IPs, or stack traces; enforce exact safe `500` RFC 9457 shapes via JSON Schema `const` + anchored `pattern: "^...$"`). Explicitly allowlist-test enabled HTTP methods per endpoint in CI so framework defaults never expose `TRACE` (Cross-Site Tracing / XST) or unintended verbs (`405`/`501`). If legacy **`X-HTTP-Method-Override`** is unavoidable, allow ONLY `POST` -> `PATCH`/`PUT`/`DELETE` (never `GET` -> mutation) and evaluate WAF/gateway/app AuthZ and rate limits on the **effective** overridden method. Strip internal `x-implementation-notes` and internal schema hints from partner/public OpenAPI docs in CI.
- **HTTPS-only, zero URL PII/IDs, no open redirects & dedicated origins:** Reject plain HTTP outright on APIs (clients send credentials on request #1). **Never embed sensitive data, PII, SSNs/PANs, usernames, or even *hashed* usernames in URLs or query strings** (leaks via proxy/gateway/browser logs & `Referer` — use opaque internal IDs in paths and move sensitive lookup/search criteria to **`POST /resources/search`** request bodies). Never redirect to arbitrary user-supplied URLs; set `rel="noopener noreferrer"` on untrusted external links. **Host tenant apps, distinct services, and untrusted user uploads on dedicated isolated origins** (never co-host multi-trust apps on one domain or shared CDN parent domain where one XSS or proxy origin-laundering collapses SOP).

### CORS Strictness Rules
1. Validate `Origin` against an **exact allowlist (`Set<String>`)** and echo only the matched origin. Never blindly reflect `Origin`.
2. Always emit **`Vary: Origin`** whenever returning a specific `Access-Control-Allow-Origin` (prevents CDN/proxy cache poisoning across origins).
3. When `Access-Control-Allow-Credentials: true` is set (required on **both** preflight and actual responses for cookies/client-certs), `*` is **strictly forbidden** in `Allow-Origin`, `Allow-Headers`, and `Allow-Methods`.
4. Keep client `fetch(..., { credentials: 'include' })` strictly synchronized with server `Access-Control-Allow-Credentials`; remove both once using `Authorization: Bearer`.

---

## 4. SSRF, DNS Rebinding, IMDSv2 & E2E Request-Object Integrity

Whenever the backend fetches a user-influenced URL (link previews, webhooks, remote images, `jku`/`jwks_uri`):

1. **Zero Trust & Privilege Separation first:** Every internal service must require authentication regardless of network origin; isolate untrusted-URL fetchers into separate minimal-privilege services/containers with strict Egress `NetworkPolicy`.
2. **Scheme & Allowlist:** Allow **only** `http` and `https` (reject `file://`, `gopher://`, `ftp://`). Strongly prefer an exact URL or domain **allowlist**.
3. **Full IP Blocklist (fallback when open internet is required):** Resolve with `InetAddress.getAllByName(host)` and reject if **any** returned IP matches:
   - Loopback (`127.0.0.0/8`, `::1` — blocks hitting sibling containers/sidecars in the same pod)
   - Link-local (`169.254.0.0/16` incl. cloud IMDS `169.254.169.254`, `fe80::/10`)
   - Private RFC 1918 (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`) & deprecated site-local (`fec0::/10`)
   - **IPv6 Unique Local Addresses (`fc00::/7`):** Java's `InetAddress` does NOT check ULA — explicitly check `(bytes[0] & 0xFE) == 0xFC` (not just `fd00::/16`)
   - **CGNAT (`100.64.0.0/10`)**, multicast, unspecified (`0.0.0.0/8`, `::`), and **IPv4-mapped IPv6 (`::ffff:0:0/96`)** — canonicalize `::ffff:a.b.c.d` to IPv4 before EVERY IP ACL, SSRF, or rate-limit evaluation on dual-stack sockets (or bind separate v4/v6 sockets with `IPV6_V6ONLY = 1`).
   - Apply identical SSRF, scheme, DNS-pin, redirect, and timeout defenses to dynamic webhook and **OpenAPI `callbacks`** URLs (`{$request.query.callback}`) — never dispatch outbound requests to caller-supplied callback URLs unchecked.
4. **Disable Automatic Redirects:** Set `followRedirects(false)`, loop manually on `3xx` up to a hard hop cap (e.g., `< 10`), safely resolve relative `Location` headers, and re-validate scheme + allowlist/all IPs on **every hop** (defeats open-redirect bypasses).
5. **Defeat DNS Rebinding (TOCTOU) & URL Parser Differentials:**
   - Parse the URL once with the same parser used by the HTTP client (prevents `http://public.com@127.0.0.1` or octal/decimal IP differentials).
   - Validate and pin the resolved IP **at socket-connect time** (separate lookup before client connect is racy against `TTL=0` DNS rebinding).
   - Enforce a **strict `Host` header allowlist** (`400` on mismatch) and **TLS everywhere** on every internal API (rebind request sends `Host: evil.example` and fails both `Host` check and TLS cert hostname match).
   - Apply strict outbound timeouts (e.g., 3s), Egress `NetworkPolicy` / DNS rebinding filtering, and **Cloud IMDSv2** (`HttpTokens=required`, `HttpPutResponseHopLimit=1`) on all cloud compute nodes.
6. **E2E Request Objects vs. WAF/Ingress Bypass:** If decrypting E2E request envelopes containing `{method, headers, body}`, **assert exact equality** with the outer HTTP method and security headers (`403` on mismatch). **NEVER** overwrite outer HTTP method/headers with inner decrypted values (lets an outer `GET` bypass WAF/CORS/CSRF to execute an inner `DELETE`).
7. **HTTP Message Signatures (RFC 9421 + RFC 9530), WebSockets/SSE Compression, Payment Trust Boundaries & DDoS URL Hardening:**
   - **RFC 9421 + RFC 9530 Signature Verification:** Never trust a caller-supplied signed-headers list (`headers="date"` omits method/path/host/body digest and allows cross-endpoint replay) or caller-supplied `alg`. Require **RFC 9421** (`Signature-Input`/`Signature` RFC 9651 Structured Field Values — avoid naive `.split('=')` breaking Base64 `=` padding) + **RFC 9530** (`Content-Digest: sha-256=:<b64>:`) with server-mandated minimum covered components (`@method`, `@authority`, `@path`, `@query`, `content-digest` on body-bearing methods, `created`), bounded timestamp freshness + nonce anti-replay, constant-time digest/MAC verification over raw wire bytes, and server-pinned asymmetric algorithms (`Ed25519`/`ECDSA-P256`/`RSA-PSS`, avoiding RSASSA-PKCS1-v1_5).
   - **WebSocket CSWSH `Origin` & WS/SSE Compression Defense:** Browsers skip CORS preflight on WebSocket upgrades and attach cookies automatically -> validate exact static **`Origin`** allowlist (`403` on mismatch) on every cookie-authenticated WS upgrade. Disable **`permessage-deflate` (RFC 7692)** on mixed-trust/secret WS frames (CRIME/BREACH length oracle + decompression-bomb DoS + per-socket zlib window RAM blowup) with `maxFrameSize`/`maxMessageSize` caps, and guard against **BREACH** side-channel leaks before enabling gzip/compression on SSE streams mixing attacker-controlled input and secrets.
   - **PCI-DSS Hosted Payment Pages & Webhook vs. Redirect Trust Boundary:** Keep card PAN/CVV strictly inside PSP-hosted iframe/SDK tokenization so raw cardholder data never touches backend memory/logs. **NEVER trust client browser redirect URL query params** (e.g., `?payResult=success`) as authoritative payment confirmation — verify signed async server-to-server PSP webhooks + server-side PSP status lookups.
   - **DDoS Canonical URL Hardening & Public/Private Isolation:** Isolate public read/market endpoints onto separate read-only replicas/caches away from private write critical paths, and replace unbounded cache-busting query strings (`?from=123&to=456`) with canonical CDN-cacheable paths (`/data/recent`).
   - **URL-Dualism SSRF & Signed Redirect Tokens:** Whenever opaque URLs or redirect/proxy parameters are round-tripped through clients, protect them with **AEAD or HMAC** (**never** unauthenticated encrypt-only, which allows malleable URL-dualism SSRF/redirect tampering) and enforce RFC 9413 strict ingress rejection over permissive Postel leniency.

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack Trace | Sound Fix |
|---|---|---|
| JSON route accepts `text/plain` + `after`-only filter misses error path | Malicious page auto-submits `<form method="post" enctype="text/plain">` shaping valid JSON with `<script>`; `400` echoes input as `text/html` -> reflected XSS in API origin. | Require `Content-Type: application/json` (`415`); never echo raw input; set `application/json;charset=utf-8` + security headers in terminal always-run filter. |
| Reflect client `Accept` header into response `Content-Type` | Client sends `Accept: text/html` -> API serves JSON payload as `text/html` -> browser executes embedded markup. | Hardcode exact response `Content-Type: application/json;charset=utf-8` matching serializer output. |
| H2->H1 proxy downgrade without CRLF/CL checks, non-atomic check-then-update, or lenient path suffixes | H2 CRLF splits smuggled request onto keep-alive socket; 25 H2 frames in 1 TCP packet (<1ms) redeem single-use coupon 25×; `/api/me/a.css` caches private JSON on CDN (Web Cache Deception). | HTTP/2 end-to-end or strict proxy framing/CRLF rejection; Postgres conditional `UPDATE`/`UNIQUE` or Valkey Lua atomicity; `no-store, private` + strict route matching + strip forwarding headers. |
| Bind JSON onto ORM entity (BOPLA) or serve untrusted uploads from main origin | Mass Assignment sets `"role":"ADMIN"`; polyglot SVG upload yields XSS on main API origin. | Explicit per-endpoint immutable DTOs + field allowlists; verify magic bytes, re-encode pixels, serve from isolated sandbox origin (`attachment` + `nosniff`). |
| Validate URL once with `getByName()` and let HTTP client follow redirects | Attacker URL either 302-redirects to `http://169.254.169.254/...` or returns `TTL=0` public IP on check #1 and `192.168.0.1` on connect #2 (DNS rebinding). | `followRedirects(false)` + per-hop check + hop cap; check all `getAllByName()` IPs at socket connect; enforce `Host` allowlist + TLS + Egress `NetworkPolicy` + IMDSv2. |
| Copy outer HTTP method from decrypted E2E request object | Outer `GET` passes WAF/CORS/CSRF checks; inner decrypted payload swaps method to `DELETE` and mutates state. | Compare outer method/headers == inner decrypted values; reject mismatches with `403`. |
| Skip WS `Origin` check, enable `permessage-deflate` on secrets, trust PSP redirect params, or expose `?from=&to=` uncached | Cross-site page hijacks cookie-authed WS (CSWSH); CRIME/zip-bomb DoS; attacker forges `?payResult=OK` for free goods; cache-busting query flood hits origin DB. | Exact `Origin` allowlist; disable `permessage-deflate` on secrets + frame caps; confirm payments strictly via signed PSP webhooks; isolate public read copies & canonicalize CDN URLs. |
