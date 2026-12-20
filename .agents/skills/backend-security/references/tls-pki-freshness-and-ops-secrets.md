# HKDF, E2E Freshness, TLS 1.3/PKI, Containers, Secrets & Audit Ops

Concrete rules for HKDF key diversification, ratcheting vs. PCS, E2E replay/freshness (OSCORE/NTS/monotonic `ETag`), TLS 1.3/PKI hardening, container/cloud/storage isolation, KMS/Three R's secrets, and hash-chained centralized audit logging.

---

## 1. HKDF, Key Diversification, Ratcheting & PCS

- **HKDF (RFC 5869) & Key Diversification Invariants:**
  - Derive independent purpose-specific keys from one high-entropy master key + distinct context `info` (`"token-signing-key"`, `"token-encryption-key"`, or date/version in `kid`; hierarchical `KDF(KDF(master, service), client)`).
  - **NEVER diversify keys linearly via XOR (`K_T = T XOR K_M` — compromising 1 device leaks `<master-key>`), NEVER derive keys from public serial numbers or mutable org hierarchies, and diversify EVERY key layer.**
  - Never pack unrelated authorizations/protocols onto one key/cert (reserve distinct key slots for future features) and prohibit cross-algorithm key reuse (prevents weak-algorithm downgrade attacks).
  - `HKDF-Expand` max length = `255 * 32 = 8160` bytes (`1 <= len <= 8160`); batch inputs into a single `hmac.doFinal()` buffer to minimize HSM/KMS roundtrips.
  - **Asymmetric seed caveat:** Never seed RSA or NIST EC keys directly from raw HKDF bytes; only seed-safe schemes (**Ed25519 / X25519**) accept uniform 32-byte seeds. Note COSE `HKDF-AES-MAC` runs Expand-only (requires already-uniform input).
- **Symmetric Ratcheting (Forward Secrecy) vs. Post-Compromise Security (PCS):**
  - One-way ratcheting (`HKDF-Expand(oldKey, context)` deriving separate chain key + message key, or AES-CTR with a reserved all-`0xFF` IV **never** used for messages) protects *past* traffic; count-based ratcheting doubles as clone/intrusion detection via desync.
  - **JVM memory zeroization pitfall:** Moving GC can copy `byte[]` before `Arrays.fill(0)` — allocate sensitive ephemeral/ratchet keys off-heap via **`ByteBuffer.allocateDirect()`** and zeroize immediately after use (lingering session/DH keys in RAM nullify theoretical forward secrecy).
  - **No PCS from pure symmetric ratcheting:** Stolen current chain key yields all future keys forever. True PCS requires non-extractable hardware keys (**TPM / Secure Element / TEE**) or ephemeral DH rekeying (which still heals only against passive eavesdroppers, not active MitM holding the long-term auth key).

---

## 2. E2E Multi-Hop Protection, Freshness & Replay Defense

- **Defense-in-depth across intermediaries:** Transport TLS terminates at gateways, reverse proxies, and message brokers (MQTT/Kafka). Layer E2E AEAD (COSE/OSCORE, NaCl, SIV-AES) *on top of* transport TLS — never drop transport TLS because routing/traffic metadata remains outside E2E envelopes.
- **Fundamental Equation:** **`Entity Authentication = Message Authentication + Freshness`.** A valid MAC/signature alone proves authorship, NOT recency.
- **Protocol Explicitness & Directional Key Separation (Anti-Reflection / Anti-Chosen-Protocol):**
  - Message meaning must depend **only on explicit authenticated content, never implicit context**.
  - Bind sender, receiver/`aud`, role/direction, protocol version, domain/purpose separator (defeating chosen-protocol cross-app key reuse), freshness, and full transcript (cut-and-paste defense) inside one AEAD/MAC/signature envelope; derive distinct `client->server` and `server->client` keys.
- **Post-Verification Replay Updates & Cluster Hazards:**
  - **Post-verification replay invariant:** Mutate replay caches and sequence high-water marks **STRICTLY AFTER** cryptographic MAC/signature verification succeeds — pre-validation updates let unauthenticated forged packets advance the window and DoS authentic peer messages.
  - **Ban broken replay shortcuts:** **NEVER check `N != N_last`** (allows alternating `A-B-A-B` replay) and **NEVER silently auto-resync security counters on tamper errors** (conflating security with reliability).
  - **Monotonic sequence numbers > timestamps:** Prefer protocol-scoped sequence numbers over wall-clock timestamps (harden any clock-dependent auth against clock-skew attacks with **NTS RFC 8915** / clock voting or Lamport logical clocks).
  - **Crash-persistence invariant (OSCORE RFC 8613):** Rebooting and resetting sequence number to `0` under the same `<master-key>` causes catastrophic nonce reuse -> durably persist counter across crashes OR renegotiate fresh random `<master-salt>` per boot. Guard 5-byte OSCORE counters strictly with `0 <= seq < (1L << 40)`. Synchronize replay windows (RFC 4303 sliding bitmap for UDP) across stateless backend nodes in a shared atomic store (**never** rely on sticky sessions).
  - **Challenge-response:** Strongest freshness (zero clock dependency); required against **delay/suppression attacks** on time-critical physical/control commands (where first delivery of a held unused nonce still passes replay checks).
- **REST Replay & ABA Defense (`ETag` + `If-Match`):**
  - HTTP `PUT`/`DELETE` idempotency does **NOT** stop interleaved replay/resurrection (`PUT v1` replayed after `DELETE` resurrects deleted state).
  - `Last-Modified` fails at sub-second granularity; content-hashed `ETag`s allow **ABA replay** (`A -> B -> A` reuses `hash(A)`).
  - **Sound fix:** Enforce RFC 9110 **`If-Match`** with a **strictly monotonic version counter `ETag`** (`412 Precondition Failed` on mismatch), and **`If-None-Match: *`** on create-only `PUT`s.

---

## 3. TLS 1.3 / DTLS & PKI Hardening

- **TLS 1.3 (RFC 8446) & DTLS Hardening:**
  - Prefer **TLS 1.3** (1-RTT handshake, AEAD-only `AES-256/128-GCM`/`ChaCha20-Poly1305`/`AES-128-CCM`, HKDF, ephemeral `(EC)DHE` X25519/P-256, `KeyUpdate`, signed downgrade sentinel in `ServerHello.random[24..31]`, CA chain validation, 16KB records with zero-padding, compression removed). Hardened TLS 1.2 fallback ONLY where required (`ECDHE` X25519/P-256 or safe `DHE` >=2048/3072-bit + AEAD). **Verify the negotiated TLS version and cipher list** at runtime/CI — never trust a boolean `ssl=true` flag.
  - Ban SSL 2.0/3.0, TLS 1.0/1.1, static RSA/ECDH, anonymous DH, CBC, RC4, SHA-1, MD5, compression, and password-derived PSKs (PSKs >=128-bit CSPRNG + `ECDHE-PSK`).
  - **TLS 1.3 `0-RTT` Early Data Replay Guard (RFC 8446 §8) & STEK Rotation:** 0-RTT early data is **NOT replay-protected** — NEVER allow non-idempotent API mutations over 0-RTT (disable 0-RTT on APIs or reject with `425`). Rotate stateless TLS Session Ticket Encryption Keys (**STEKs**) frequently in memory (hours) and require TLS 1.3 `psk_dhe_ke` single-use tickets so a compromised STEK cannot retroactively break Perfect Forward Secrecy. Zeroize ephemeral DH/session keys after use.
  - **DTLS 1.3 (RFC 9147), WebRTC & HPKP Ban:** Enforce **DTLS 1.3** (stateless retry cookies + anti-replay sliding window `>= 64`). For WebRTC, authenticate peer self-signed DTLS certs via SDP `a=fingerprint:sha-256` bound over authenticated TLS signaling, mitigate local LAN IP leaks with **mDNS `.local` ICE candidates (RFC 8828)**, and issue short-lived ephemeral HMAC TURN credentials (never static client-embedded TURN passwords). Never deploy deprecated **HPKP (RFC 7469)** (self-bricking/ransom-pinning) — pair HSTS with CAA + Certificate Transparency (RFC 9162).
  - **TLS failure boundaries:** TLS does NOT stop compromised CAs (use CAA, CT, short-lived certs, internal CA pinning), app-layer vulns inside TLS (SQLi/XSS/BOLA), compromised endpoints/rogue root CAs, or parser over-reads. Audit public endpoints with automated TLS scanners.
  - **Java `SSLParameters` traps:** Always call **`setEndpointIdentificationAlgorithm("HTTPS")`** on custom `SSLParameters`, retain `TLS_EMPTY_RENEGOTIATION_INFO_SCSV` when overriding suites, and audit handshakes with `-Djavax.net.debug=all`.
  - **Post-handshake identity extraction:** In TLS/DTLS handlers (e.g., Bouncy Castle), read authenticated peer identity ONLY from finalized connection state (`getSecurityParametersConnection()`), NEVER from unauthenticated `getSecurityParametersHandshake()`. Validate non-UTF-8 PSK identity bytes safely.
- **L2–L4 Perimeter, IPsec, DNSSEC & Outbound Email Wire Hardening:**
  - **L2–L4 & TCP Perimeter:** Never treat NAT as a firewall; canonicalize IPv4-mapped IPv6 (`::ffff:0:0/96`) before ACL/rate-limit checks (`IPV6_V6ONLY = 1`); block IPv4 source routing & IPv6 RH0 (RFC 5095), enforce bogon ingress/egress filtering, and guard L2 segments against ARP spoofing, rogue DHCP, and rogue IPv6 RAs (DAI/DHCP snooping/RA Guard). Require cryptographic TCP ISNs (RFC 6528), randomized ephemeral ports (RFC 6056), RFC 5961 Challenge ACK blind-RST defense, and RFC 5927 ICMP 4-tuple/seq validation.
  - **IPsec / IKEv2:** NEVER configure ESP encryption without integrity/AEAD (bit-flipping/IHL oracle); enforce AEAD (`AES-GCM`/`ChaCha20-Poly1305`) + `X25519`/`ECP-256` (RFC 8221/8247/9395) and NAT-T UDP/4500 (never AH across NAT).
  - **DNS & DNSSEC:** Block open recursion/amplification (`ANY` deprecated RFC 8482), restrict `AXFR`/`IXFR` to secondary NS + TSIG, randomize DNS TXID + source port (RFC 5452) against Kaminsky poisoning, and never trust link-local `mDNS`/`LLMNR` for global names. For DNSSEC, prefer ECDSA P-256 (`13`)/Ed25519 (`15`) (RFC 8624) and set **`NSEC3` `iterations = 0` + empty salt (RFC 9276)** (high iterations enable resolver CPU DoS).
  - **Outbound Email Auth:** Enforce **DKIM** (`rsa-sha256` >= 2048-bit or `ed25519-sha256`, ban `rsa-sha1` RFC 8301, oversign `From`/`Subject`/`To`/`Date`) + **SPF** (RFC 7208) + **DMARC** (RFC 7489) + **ARC** (RFC 8617) + **MTA-STS** (RFC 8461) — never Historic ADSP (RFC 5617).
- **PKI Hierarchy & Cert Horizons:** Offline long-lived Root CA -> online rotatable Intermediate CA (with per-cluster X.509 name constraints) -> automated short-lived leaf certs (`cert-manager`/Vault/mesh — essential because most service meshes omit revocation). Verify service mesh covers **non-HTTP TCP/DB** connections, not just HTTP. Automate cert renewal and alert on **both internal and partner/third-party TLS certificate expirations** (expired certs = total outage). Encrypt **transport, backups, logs, and metadata** with per-security-group/classification-zone keys stored in KMS/secrets manager.

---

## 4. Container, Cloud, Secrets Lifecycle & Centralized Audit Ops

- **Code / Config / Data Separation & Container Hardening:**
  - Strictly separate signed immutable container images (multistage build verifying SHA-256 checksums -> `distroless`, **zero community/marketplace base images**) from mutable config and persistent volumes so code can be wiped/redeployed cleanly post-incident. Default to TLS-first; require **dual opt-in** (server + client) and ugly opt-out flags for any insecure fallback.
  - Run as explicit **dedicated per-service** non-root numeric `UID:GID` (never shared `nobody` — same-UID processes can inspect sibling memory & `/tmp`; `USER 10001:10001`, `userns-remap`), K8s `runAsNonRoot: true`, `allowPrivilegeEscalation: false`, `readOnlyRootFilesystem: true`, `capabilities.drop: ["all"]`, bounded `tmpfs` `/tmp`, plus AppArmor/SELinux/seccomp.
  - Enforcing CNI (Calico/Cilium/cloud) with default-deny `podSelector: {}` declaring **both** `Ingress` and `Egress` (audit additive union across namespace policies); isolate out-of-band management planes (IPMI/BMC) and **export cloud IAM/control-plane audit logs off-account**; remember remote NAS/SAN puts storage controllers/networks inside your TCB (bypassing DB OS ACLs). **Never disable Linux SELinux** to work around HA tooling startup errors, and **never expose plaintext/unauthenticated `etcd` (`2379`/`2380`) or Patroni REST (`8008`)** control-plane APIs (require TLS/mTLS + auth).
  - **Storage media, swap & IP hygiene:** Flash/SSD wear-leveling defeats naive overwrite sanitization (encrypt at rest from creation or physically destroy); lock/zeroize secret RAM pages against swap/core dumps. Never paste proprietary schemas, SQL queries, or internal source code into public online linters or consumer LLM chats (run local/self-hosted `SQLFluff`, `squawk`, `plpgsql_check`).
- **Secrets Lifecycle, KMS Partitioning & The Three R's (Rotate, Repave, Repair):**
  - Never bake keys/keystores into container images, commit Base64 K8s `Secret` YAML or multi-env secrets on disk, or pass secrets via `--from-literal` or long-lived cleartext env vars (`kubectl describe`, `/proc/$PID/environ`, child processes, no live rotation).
  - Use `readOnly: true` mounted secret volumes or ephemeral **RAM-only** secrets fetched from KMS/Vault (Vault dynamic ephemeral DB accounts), encrypt K8s `etcd` with **`kms`** provider (ban `aescbc`), use **KMS envelope encryption** (local random AES DEK wrapped by KMS KEK), and eliminate static Secret Zero on disk via **single-use control-plane bootstrap JWTs**.
  - **Rotate** per-app secrets/certs every minutes/hours; **Repave** containers & host VMs from fresh known-good base images every few hours; **Repair** OS/deps/app via image rebuild + repave (never in-place patching).
  - **First-Class Isolated Admin Process, Broker Auth Revocation & JMX Ban:** Replace ad-hoc SSH/direct SQL scripts with a versioned, narrow Admin API in a **separate process/container** (or separately controlled session-logging SSH gateway). Enforce **hard KMS/HSM key-partition separation across prod/staging/test** (never reuse live keys in test HSMs) and run rare root-key ceremonies on **dedicated audited hardware** (never contractor laptops). Pre-plan granular **binary-tree/per-device revocation** before launch; encrypt backups with keys in a separate vault.
  - **Long-Lived Broker / SASL / mTLS Connections & Remote JMX:** Long-lived SASL/mTLS broker connections (e.g., Kafka) do **NOT** re-verify revoked credentials automatically (`connections.max.reauth.ms` defaults to `0`, and TLS 1.3 forbids renegotiation) -> enforce bounded **`connections.max.reauth.ms > 0`** on SASL listeners, apply instant **Deny ACLs** (which override Allow) to sever compromised principals/mTLS certs, keep `allow.everyone.if.no.acl.found = false` in prod, keep humans out of `super.users` (`;`-delimited due to X.509 DN commas; requires broker restart to revoke), throttle TLS/auth DoS (`max.connections.per.ip`, `connection.failed.authentication.delay.ms`), and **disable remote JMX** in production (arbitrary code execution risk — use an in-process metrics exporter).
- **Audit & Centralized Logging Invariants:**
  - **Never log to local disk files** and **separate log storage/I/O from OLTP DBs** (prevents analytics I/O contention DoS). Stream structured JSON (`category="security"`, UTC+NTP timestamps, logging **auth method** on session creation, distinguishing untrusted vs. trusted fields) normalized *inside* each service over **TLS** to an **append-only** centralized logging service/SIEM in a separate privilege domain, cryptographically signed/hash-chained with **logging heartbeats** (detecting silent deletion/truncation), `(serviceName, exact SemVer, instanceId)`, and hierarchical trace IDs.
  - **Wrap-around & dedup traps:** Explicitly choose **fail-open vs. fail-closed** on log-capacity exhaustion; beware naive log deduplication collapsing distinct security events; authenticate centralized log emitters.
  - **Dual-phase & physically separated:** Log `before` start + `afterAfter`/`finally` end linked by `audit_id` into a **zero-FK** `audit_log`; route `audit`, `behavior`, and `error` to **physically separate stores/streams**; enforce **Separation of Duties** (auditors != sysadmins), audit runtime feature-toggle flips, and **never filter service/system accounts out of audit logs**. For PostgreSQL forensic auditing, deploy `pgaudit` (session + per-column object auditing shipped off-host to immutable SIEM, since `log_statement` misses nested function/`DO` SQL) paired with append-only `hstore(NEW) - hstore(OLD)` diff tables or `pgMemento` (txid/`application_name`/DDL versioning).

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack Trace | Sound Fix |
|---|---|---|
| Non-idempotent API over TLS 1.3 `0-RTT`, custom `SSLParameters` missing HTTPS ID, or unzeroed RAM keys | Attacker replays 0-RTT `POST` mutation; missing hostname check enables silent MitM; lingering session keys in RAM break forward secrecy. | Restrict/disable 0-RTT on mutating routes; `setEndpointIdentificationAlgorithm("HTTPS")`; zeroize ephemeral keys via direct buffers. |
| Reset OSCORE counter to `0` on reboot, single-node replay window, or content-hash `ETag` replay | Reboot reuses AEAD nonces; LB routes replay to Node B; `A->B->A` content oscillation reuses `hash(A)` for ABA replay. | Persist counter or renegotiate random salt per boot; shared atomic replay store; monotonic version `ETag` + `If-Match` (`412`). |
| Linear `T XOR K_M` diversification, cross-protocol/algo key reuse, or `N != N_last` replay | 1 device leak exposes `<master-key>`; weak-algo downgrade breaks strong algo; chosen-protocol relays sig across apps; `A-B-A-B` replays infinitely. | HKDF per-device diversification at every layer; explicit sender/`aud`/direction/version/purpose/transcript binding; monotonic sequence numbers; separate keys per algorithm & app. |
| Encrypt K8s `etcd` with `aescbc`, mount secrets as env vars, bake into Docker image, or reuse live HSM keys in test | Padding oracle + local key on etcd; `kubectl describe` leaks env vars; image pull extracts prod keys; test HSM leaks live customer secrets. | `kms` provider for etcd, `readOnly` secret mounts / Vault / KMS envelope encryption + single-use bootstrap tokens; zero secrets in images/Git; hard prod/staging/test KMS partition separation. |

## 6. Supply-Chain Provenance & Locked-Down Production

- **Integrity/provenance = SHA-256 + Sigstore/cosign/in-toto + SBOM + SLSA.** Never use MD5 for integrity, audit, or provenance (collision-broken). Pin container images by **digest** (never a floating `latest` tag), pin CI actions by commit SHA, and verify download checksums.
- **Production is locked down:** app, config, OS stack, network topology, and state change **only** through the automated, version-controlled, audited deployment pipeline — never hand-edits. Secrets come only from a secret manager / workload identity, never VCS, images, or env-var dumps.
