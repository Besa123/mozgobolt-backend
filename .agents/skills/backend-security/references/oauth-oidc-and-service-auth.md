# OAuth2, OpenID Connect, Service-to-Service & Edge Authentication

Concrete rules for delegated scopes, OAuth 2.0/2.1 & OIDC hardening, backend RS→AS TLS, RFC 7523/8705/8693 service authentication, Ingress/SPIFFE headers, and offline/constrained clients.

---

## 1. Scopes vs. Permissions & OAuth2 Hardening

- **Scopes (DAC) ≠ Permissions (MAC):** Scopes restrict *which operations a delegated client* may perform (checked at HTTP boundary); permissions enforce *organizational policy per resource* (checked against ACL/RBAC/ABAC).
- **Scope enforcement invariants:**
  - Always check HTTP method alongside route path in scope filters (path-only filters misfire across `GET`/`POST`/`DELETE`).
  - **No scope escalation at token minting:** A login/session-mint endpoint accepting an existing token MUST require a privileged scope (e.g., `full_access`) or enforce strict attenuation (`newScopes ⊆ callerScopes`). Token revocation (`DELETE /sessions`) requires no scope so any holder can self-revoke.
  - Reject insufficient scopes with `403 Forbidden` + `WWW-Authenticate: Bearer error="insufficient_scope", scope="<required>"` (RFC 6750). Never allow an OAuth token missing a `scope` claim to bypass scope checks.
- **Mandatory Grant Discipline (RFC 6749 + RFC 9700 / BCP 240, Jan 2025):**
  - **Use Authorization Code + PKCE (`S256`)** for **ALL** OAuth 2.0 clients (both public AND confidential!). Generate 32 `SecureRandom` bytes for `<code-verifier>` (unpadded Base64url); ban `plain` challenge method.
  - **Retire Implicit (`response_type=token`) and ROPC (`grant_type=password`).** Never declare or enable `flows: implicit:` in OpenAPI `components.securitySchemes` — specify `authorizationCode` (with PKCE) or `clientCredentials`.
  - **Exact pre-registered `redirect_uri` & Anti-Redirect Leaks:** Never allow wildcards, ban open redirectors on the client's own origin, and use `303 See Other` (never `307`, which replays `POST` credentials/codes) on redirects.
  - **Mix-Up Attack Defense (Multi-AS Clients):** Require **RFC 9207 `iss`** authorization response parameter (assert exact match to the initiated AS) OR dedicate a unique `redirect_uri` per AS.
  - **PAR (Pushed Authorization Requests, RFC 9126) & Sender-Constrained Tokens (DPoP RFC 9449 / mTLS RFC 8705):** Use PAR for high-security flows (eliminates browser-tamperable `scope`/`acr_values` params); use **DPoP** (`dpop+jwt` proof with `jwk`, `htm`, `htu`, `iat`, single-use `jti`, `ath` access-token hash, server `DPoP-Nonce`, bound to `cnf.jkt`) for browser SPAs and mobile clients unable to use mTLS.
  - **`state` anti-CSRF:** Bind high-entropy per-request `<state-token>` to client session and verify exact equality on callback (blocks Login/Authorization CSRF).
  - **Native mobile apps (RFC 8252):** Mandate OS system browser (Android Custom Tabs / iOS `ASWebAuthenticationSession` — never embedded WebViews) and **Claimed HTTPS URIs** (App Links / Universal Links) rather than hijackable custom URI schemes (`myapp://`).
  - **Auth code replay & Refresh token rotation:** Single-use short-TTL `<auth-code>` (revoking issued tokens on code replay). Rotate `<refresh-token>` on every use (single-use family rotation; never send refresh tokens to Resource Servers).
  - **Verified HTTPS Discovery (RFC 8414):** Fetch `/.well-known/oauth-authorization-server` / `/.well-known/openid-configuration` strictly over verified HTTPS from a pinned origin.

---

## 2. Resource Server Token Validation & OpenID Connect (OIDC)

- **Never share the AS token DB with Resource Servers** (one RS SQLi compromises every API).
- **Token Introspection (RFC 7662):**
  - Validate untrusted bearer token syntax/length (e.g., printable ASCII bounded length) and URL-encode `token` before calling AS (prevents parameter injection).
  - **RFC 6749 §2.3.1 Basic quirk:** URL-encode (`UTF-8`) `client_id` and `<client-secret>` *before* Base64 encoding for `client_secret_basic`.
  - Only `active` is mandatory in RFC 7662 — fail closed if required `sub`/`scope` claims are missing. Remember caching introspection trades latency for revocation delay.
  - **RFC 7009 Revocation constraint:** Only the **client** issued the token may call RFC 7009 revocation; Resource Servers cannot revoke client tokens via RFC 7009.
- **Hardened RS → AS HTTPS Client:**
  - Pin `TLSv1.3` / `TLSv1.2`, AEAD + Forward Secrecy cipher suites only, `setUseCipherSuitesOrder(true)`, and **`setEndpointIdentificationAlgorithm("HTTPS")`** (omitting hostname verification on custom `SSLParameters` enables silent MitM).
  - Pin a custom `PKCS12`/`PKIX` `TrustManager` to your internal **issuing CA certificate** — NEVER pin a leaf server cert (breaks on ~90-day rotation and stays trusted if compromised).
- **Asymmetric JWT Access Tokens & JWE:**
  - Across RS trust boundaries, **never share symmetric HMAC keys** (any compromised RS could forge tokens for all RSs). Verify asymmetrically via HTTPS `jwks_uri` (`kid` rotation).
  - **Algorithm preference:** `EdDSA` (RFC 8037, Ed25519/Ed448) > deterministic `ECDSA` (`ES256`/`ES384`, RFC 6979 — random ECDSA nonce bias/reuse leaks private key; note P-521 curve is `secp521r1`, slow on SunEC) > `PS256/384/512` (avoid legacy `RS256` PKCS#1 v1.5).
  - For encrypted asymmetric JWTs: **Sign-then-Encrypt** (JWS nested inside JWE) using **distinct keys**; use `ECDH-ES` or `RSA-OAEP-256`; **ban `RSA1_5`**.
  - Handle AS `scope` schema variance explicitly (space-delimited string vs. JSON array vs. `scp`); fail closed when absent.
- **OpenID Connect (OIDC) — Strict ID Token vs. Access Token Boundary:**
  - **NEVER accept an OIDC ID token as an API access token.** ID tokens represent unscoped authentication (`aud` = client), not API authorization — accepting them lets any third-party RP replay a victim's ID token to your APIs.
  - **Verify claims inside the signed ID token:** Browser redirect params (`acr_values`, `max_age`, `prompt`) can be stripped by users — always verify `iss`, `aud`, `exp`, `auth_time`, `acr`, `amr`, `azp` (mandatory on multi-audience), `nonce`, and `c_hash`/`at_hash` (if hybrid).
  - **Supplemental auth assurance (`X-ID-Token`):** Only accept an ID token *alongside* a valid access token; authorize via the access token and verify ID token signature + `iss`, `aud` (includes API), `azp == access_token.client_id`, and `id_token.sub == access_token.sub`.

---

## 3. Service-to-Service Auth, mTLS PoP & End-to-End User Context

- **Principal separation:** Strictly distinguish human users, OAuth2 `client_credentials` clients (never issue refresh tokens for `client_credentials`), and directory service accounts (prevent username/client-ID namespace collisions; disable password auth on cert/JWT-only service accounts).
- **RFC 7523 JWT Bearer Auth & Grants:**
  - Replaces static client secrets (which ASs often cannot hash and which fail rotation). Sign short-lived assertions (`exp` ~30s, unique `jti` for replay cache, exact `aud` = AS token endpoint, `sub`, `iss`, `kid`).
  - **JWKS Leak Guard:** When serving `/jwks` from a keystore, **ALWAYS call `.toPublicJWKSet()`** (omitting it leaks private keys publicly over HTTPS; add an automated test asserting zero private parameters `d`, `p`, `q`, `k` in `/jwks`).
- **Mutual TLS (mTLS) & Certificate-Bound Access Tokens (RFC 8705 + RFC 7800):**
  - TLS 1.3 `CertificateVerify` signs the fresh handshake transcript, preventing replay across sessions.
  - **Proxy-terminated mTLS (NGINX / Istio):** Configure ingress to strip external `ssl-client-*` / `X-Forwarded-Client-Cert` (XFCC) headers (verify with automated tests!), block direct pod access via `NetworkPolicy`, assert `"SUCCESS".equals(ssl-client-verify)`, parse X.509 **SAN** (DNS type `2`, URI/SPIFFE type `6`) rather than relying only on DN, and assign a **dedicated Kubernetes `ServiceAccount`** per microservice (never shared `default` -> colliding `spiffe://<domain>/ns/<ns>/sa/default`). Consolidate orthogonal operational AuthN/mTLS in sidecars/service mesh (TLS 1.3 RFC 8446) rather than duplicating in every domain service, while still enforcing resource-level AuthZ inside services and avoiding remote per-hop introspection when local verified tokens/mTLS satisfy latency SLOs.
  - **Cert-Bound PoP (`cnf.x5t#S256`):** Bind access token to `Base64url(SHA-256(cert.getEncoded()))` (DER bytes, NOT PEM; note Java Servlet `javax.servlet.request.X509Certificate` attribute is an `X509Certificate[]` array!). Iterate **all** keys in `cnf` and **fail closed** on any unknown confirmation method; compare thumbprints via `MessageDigest.isEqual`. Works even for public mobile clients using hardware-backed ephemeral self-signed certs (`optional_no_ca` on gateway).
- **Eliminating Confused Deputy Across Microservices (Trust-Boundary Token Rule):**
  > Use **opaque access tokens + introspection** across trust boundaries (timely revocation); use **short-lived signed JWTs** within a trust boundary (low latency).
  - **Never** call downstream services using only the frontend's privileged service credentials, and **never** trust raw unsigned `X-User` headers.
  - **Phantom Token Pattern (intra-trust-boundary):** Gateway introspects external opaque token -> mints short-lived asymmetrically signed internal JWT (downscoped `scope` + narrow `aud`).
  - **OAuth2 Token Exchange (RFC 8693, cross-trust-boundary):** Always use **delegation** (preserving `sub` + adding `act` claim), NEVER impersonation (destroys audit trails). Base authorization on `sub` (+ optionally outermost `act` only); treat nested inner `act` entries strictly as an **audit trail**. Never filter service/system accounts out of audit logs.

---

## 4. Constrained, Mobile & Offline Edge Client Auth

- **Device Authorization Grant (RFC 8628):** For headless/input-constrained devices. Enforce exact polling state machine: keep polling on `authorization_pending`, **add +5 seconds to `interval` on `slow_down`** (ignoring causes grant revocation), abort on `access_denied`, restart on `expired_token`.
- **ACE-OAuth & PoP (RFC 8747):** Bind edge/mobile tokens to cryptographic PoP keys (CWT/JWT) by default to block stolen-token replay.
- **Offline Access Control & Edge Stop-Loss Bounds:** Offline/edge devices live in the attacker's physical custody — **never embed a shared global master secret across client/edge fleets** (break-once-run-everywhere compromise); provision **per-device HKDF-diversified revocable keys** with pre-planned granular revocation, enforce server-side velocity/stop-loss limits and max offline operating duration, disallow high-risk mutations offline, treat client attestation (**Apple App Attest / Android Play Integrity**) strictly as a defense-in-depth signal (never sole authority), and **NEVER push user password hashes to edge devices**. Use:
  1. **Single-use hashed OTPs:** Cloud pushes `SHA-256(<one-time-code>)` while online; device verifies locally and deletes immediately after single use.
  2. **Pre-fetched PoP tokens / Macaroons:** Short-lived AS-signed PoP tokens or locally attenuated Macaroons (expiry + geofence caveats) verified locally without cloud connectivity.
- **Adversarial Vehicle/IoT Telemetry Custody & Heartbeat Supervision:**
  - **Virtual Gearbox / Analog-Hole Theorem & GPS Spoofing:** ~70% of real vehicle-telemetry fraud is procedural (mid-shift driver/device swapping "ghosting", clock rewind, collusion) and ~20% is sensor tampering; even Triple-DES-signed sensors fall to physical/OS mock-location or SDR civilian GPS spoofing. Enforce **server-side kinematic plausibility** (speed/acceleration/teleportation bounds), **out-of-band multi-source corroboration** (road network, geofences, shift/order handovers, cell/IP region), **append-only server receipt timestamps** (immune to device clock rewind), **raw trace waveform retention** (never collapse traces into coarse binary flags), and **outage-rate anomaly tracking** against fleet baseline (~1%/yr) to catch intentional offline grace-period DoS (24V card-zap / killing app/GPS). Never aggregate unrelated high-incentive penalties onto one fragile device signal; account for multisensor fusion ROC (`OR` inflates FPs; `AND` allows single-sensor blinding).
  - **Bidirectional Liveness & Incremental Metering:** Supervise live device/SSE channels with cryptographically authenticated bidirectional challenge-response (defeating slow-replay "time slack" & serial-as-key) and treat comms-cut as an explicit state/P1 signal. Meter long-lived billable/quota connections incrementally (periodic checkpoints or **hash-chain tick proofs** $t_i = h(t_{i-1})$) rather than teardown-only records.

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack Trace | Sound Fix |
|---|---|---|
| Accept OIDC ID token as API access token | Any third-party OIDC RP replays victim's unscoped ID token against OP's APIs without user API consent. | Reject ID tokens on API auth; require audience-scoped access token (`X-ID-Token` supplemental only, matching `sub` + `azp`). |
| Share symmetric JWT HMAC key across Resource Servers | Compromise of low-value RS B leaks shared key -> attacker mints admin tokens accepted by high-value RS A. | Asymmetric signing (`EdDSA`/deterministic `ECDSA`) on AS + HTTPS `jwks_uri` public-key verification on RSs. |
| Call `JWKSet.load(keyStore, ...)` without `.toPublicJWKSet()` | `/jwks` exposes private signing keys publicly -> complete service impersonation. | Always call `.toPublicJWKSet()` + unit test forbidding private JWK fields (`d`, `p`, `q`, `k`). |
| Trust `ssl-client-*` headers without ingress stripping or share K8s `default` SA | External client injects `ssl-client-verify: SUCCESS`; or compromised pod shares SPIFFE `sa/default` identity. | Strip headers at ingress (tested), block direct pod bypass via `NetworkPolicy`, assign dedicated `ServiceAccount` per service. |
| Ignore unknown `cnf` methods on PoP token | AS issues token with new PoP binding; RS ignores unrecognized `cnf` key -> stolen bearer token works without key proof. | Iterate every key in `cnf`; fail closed on any unrecognized method; constant-time `x5t#S256` verify. |
| Call backend microservice with only frontend's admin service token | Confused deputy: low-priv user tricks frontend into executing privileged backend mutation (e.g., 2018 K8s CVE). | Propagate user authority via Phantom Token (internal), RFC 8693 delegation `act` (cross-boundary), or attenuated Macaroons. |
| Trust signed client GPS/telemetry, share global edge key, or meter long streams only at teardown | Mock-location/SDR spoof / Virtual Gearbox bypasses sensor crypto; driver kills app for grace period; 1 hacked device clones fleet; single 24h session bypasses teardown-only CDR. | Per-device diversified revocable keys + stop-loss limits; server-side kinematic/multi-source corroboration, append-only server timestamps, raw traces, outage baselines & incremental metering. |
