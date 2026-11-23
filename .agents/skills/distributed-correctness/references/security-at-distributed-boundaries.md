# Security and Trust Boundaries in Distributed Systems

Grounded in van Steen & Tanenbaum (Ch. 9) and Kleppmann (DDIA Ch. 8 Byzantine boundaries).

Use this reference whenever designing or auditing authentication, authorization, session/token lifecycles, long-lived streams (SSE/WebSockets), webhooks/signed requests, rate limiting, or denial-of-service protections across distributed nodes.

## Table of Contents

1. [Threat taxonomy and the Byzantine client boundary](#1-threat-taxonomy-and-the-byzantine-client-boundary)
2. [Secure channels, context binding, and replay/reflection attacks](#2-secure-channels-context-binding-and-replayreflection-attacks)
3. [ACLs vs. Capabilities and the token-revocation problem](#3-acls-vs-capabilities-and-the-token-revocation-problem)
4. [Denial of service as a distributed resource-exhaustion problem](#4-denial-of-service-as-a-distributed-resource-exhaustion-problem)

---

## 1. Threat taxonomy and the Byzantine client boundary

Even when internal datacenter nodes operate under a crash-recovery model, **external clients, untrusted networks, and compromised tokens are effectively Byzantine** (DDIA Ch. 8; van Steen Ch. 9.1): they can lie, replay old messages, tamper with fields, send arbitrary timestamps/IDs, open thousands of idle streams, or race concurrent requests deliberately.

Evaluate every distributed boundary against four threats:

| Threat | Meaning | Concrete backend failure |
|---|---|---|
| **Interception** | Unauthorized disclosure of data or credentials. | Logging raw tokens/passwords/emails; leaking another user's cached record via reused key; unencrypted transport; error messages leaking SQL/stack traces. |
| **Interruption** | Making a service unavailable. | Unbounded queues, missing timeouts, slowloris/idle connections, expensive unauthenticated work (e.g., password hashing or image decoding without rate limits/isolation). |
| **Modification** | Unauthorized alteration of messages or state. | Unsigned/unverified webhooks or tokens; mutable client-supplied role/owner/price fields; tampered pagination cursors or redirect URLs. |
| **Fabrication** | Forging requests, identities, or events. | Replay of captured requests/tokens; reflection attacks; Pub/Sub channel spoofing; missing resource-ownership checks (IDOR/BOLA). |

**Policy before mechanism:** Define *who may perform which operation on which resource under what state* first; then pick cryptographic and architectural mechanisms that enforce it. Security is a technical property, not an assumption of trust.

---

## 2. Secure channels, context binding, and replay/reflection attacks

Van Steen Ch. 9.2 highlights classic protocol bugs that still recur in modern HTTP APIs, webhooks, and inter-service RPCs:

1. **Authentication and integrity must be paired:** Knowing who sent a message is useless if an attacker can modify it in transit; verifying a checksum/MAC without authenticating the sender proves nothing about authority. Use vetted TLS + AEAD / HMAC / digital signatures—never invent custom cryptographic protocols.
2. **Prevent replay attacks:** A valid signed request, webhook, or token captured once can be re-sent indefinitely unless bound to **freshness**:
   - Short expiry (`exp`) + bounded clock-skew tolerance;
   - Unique nonce / `jti` (or idempotency/deduplication store) for one-time operations (password resets, email verifications, refresh tokens, webhooks);
   - Refresh-token rotation with **reuse detection that revokes the entire token family** (detecting theft when a rotated token is replayed).
3. **Prevent reflection and cross-context confusion:** Van Steen Ch. 9.2 shows how reusing the same key/challenge across roles or directions lets an attacker reflect a challenge back to the victim to obtain a valid signature. Always bind signed/MACed payloads to explicit **domain separation and context**:
   - Purpose/domain prefix (e.g., `"webhook-v1:"`, `"idempotency-fingerprint-v1:"`);
   - Audience (`aud`), issuer (`iss`), service/tenant identity, HTTP method + path/operation, and protocol version;
   - Never reuse one HMAC/signing secret across different token types or purposes without strict domain separation.
4. **Never store or log raw secrets:** Hash bearer/refresh/verification tokens before persisting (so a DB read leak cannot replay live sessions); keep passwords, tokens, and PII out of structured logs and error-tracking sinks.

---

## 3. ACLs vs. Capabilities and the token-revocation problem

Van Steen Ch. 9.3–9.5 contrasts two access-control models—and this trade-off directly governs stateless JWTs vs. server-side sessions:

| Model | Examples | Strengths | Structural weakness |
|---|---|---|---|
| **Access Control List (ACL)** | Server-side session table, DB membership/ownership rows, RBAC policy lookup. | **Immediate revocation** and live permission updates; authoritative at every check. | Requires querying the authoritative store (or a tightly bounded/invalidated cache) on each access. |
| **Capability** | Stateless signed JWT, signed URL, bearer API token, delegated proxy ticket. | Self-contained, fast verification, easy delegation without central lookup. | **Revocation is structurally hard!** Once handed out, a valid capability remains usable until `exp`—even after logout, password reset, account deletion, or role removal! |

### Non-negotiable capability-revocation rules

1. **Authentication ≠ Authorization:** Parsing a valid JWT only proves identity and claims *as of issuance time*. Always enforce **both** route-level role/scope checks **and** authoritative resource/tenant ownership checks against current state.
2. **Keep access-token lifetimes short** to bound the exposure window of unrevoked capabilities.
3. **Enforce active revocation checks on long-lived streams (SSE / WebSockets):**
   - A JWT checked only during the initial HTTP upgrade/connect allows a **revoked or deleted user to stay connected and keep receiving live events for the entire remaining token lifetime** (or even longer if a sibling reconnect timer wasn't cancelled!).
   - Periodically re-validate the backing session against the authoritative store (or listen for session-revocation events), and **immediately terminate the stream and cancel all sibling coroutines** when revocation is detected.
4. **Constrain delegated tokens:** Any delegated token/ticket must narrow scope, audience, operation, and lifetime—never forward an over-privileged user token to an untrusted downstream service.

---

## 4. Denial of service as a distributed resource-exhaustion problem

Network firewalls alone cannot stop application-layer DoS or accidental client storms (van Steen Ch. 9.3). Treat admission control as part of correctness:

- **Bound every resource:** Request body size limits, request timeouts, connection-pool caps, bounded in-memory queues/buffers, bounded concurrent streams per user/IP, and bounded batch/page sizes.
- **Rate-limit at the right identity and consistency level:**
  - Unauthenticated endpoints (login, registration, password reset, uploads): rate-limit by trusted source IP (with careful `Forwarded`/`X-Forwarded-For` trust boundaries so callers cannot spoof their IP!).
  - Authenticated APIs: rate-limit per authenticated user ID (with IP fallback).
  - Multi-instance deployments: use a shared atomic rate-limit store (e.g., Redis Lua script using Redis `TIME`) with an explicit fail-closed or fail-open policy—never assume per-instance in-memory counters enforce a global limit across \(N\) replicas.
- **Isolate expensive CPU work:** Password hashing (Argon2/bcrypt), virus scanning, and image/media processing must be concurrency-capped on dedicated/limited dispatchers so a login or upload burst cannot starve health checks, request handlers, or real-time fan-out.
- **Fail fast and shed load before queueing collapse:** Reject excess work early (`429 Too Many Requests` / `503 Service Unavailable` with `Retry-After`) rather than letting queues grow until every request times out.
