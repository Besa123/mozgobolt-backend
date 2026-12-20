# Messaging, Event-Driven Integration & RAG Security

Concrete rules for broker channel isolation, event PII scoping, integration-pattern security boundaries, correlation/claim-check IDs, local retry queues, legacy protocol modernization, and RAG/vector AI privacy boundaries.

---

## 1. Event PII Scoping, Channel ACLs & Queue Confidentiality

- **Prefer Event Notification Over ECST for Sensitive PII:** When PII must stay off shared message brokers (Kafka/RabbitMQ/SNS), emit minimal **Event Notifications** (opaque ID + event type) instead of Event-Carried State Transfer (ECST), forcing each subscriber to fetch state over an authenticated callback that re-enforces authorization.
- **Atomic Publication vs. Split Public/PII Events:** Never accidentally leak private PII into public broadcast events inside one fat payload; either split public metadata from restricted PII topics/events (with strict outbox atomicity and separate ACLs) or withhold PII via Event Notification. Recognize the **expanded MITM surface** across inter-process broker hops — enforce TLS 1.3 / mTLS on every broker/consumer link.
- **Per-Consumer Point-to-Point Queues & `Content Filter`:** When consumers hold distinct PII clearance scopes, replace a single broadcast pub/sub topic with **per-consumer point-to-point queues** carrying **stripped field projections** (`Content Filter` least-privilege redaction).
- **Pub-Sub ACLs & Auditing:** Enforce channel-level ACLs and subscriber auditing on every publish-subscribe topic/channel to block passive eavesdropping and unauthorized shadow consumers.
- **Ban Honor-System `Message Filter` & `Selective Consumer` Isolation:**
  - **NEVER** rely on consumer-side/honor-system `Message Filter`s for confidentiality — enforce confidential routing centrally via a **`Content-Based Router`** or controlled **`Recipient List`** (stripping peer recipient lists so tenants never discover sibling recipients).
  - **NEVER** use JMS/broker **`Selective Consumer` selectors** as multi-tenant authorization boundaries — isolate tenants onto separate authorized **Datatype Channels** (dedicated topic/queue or namespace ACLs).
  - Authenticate and ACL **`Durable Subscriber` `clientID`s** so rogue clients cannot hijack or drain another subscriber's retained backlog.
- **Strict Out-of-Band `Control Bus`:** Apply **stricter** authentication, authorization, rate limits, and schema validation to control-bus / admin-command channels than to data-plane channels.

---

## 2. Crypto Stage Isolation, Correlation IDs, Claim Check & Retry Queues

- **Isolate Key-Bearing Stages (`Pipes and Filters`):** Confine message decryption and certificate authentication to dedicated pipeline stages so private keys remain on hardened, minimal-TCB hosts rather than spread across all worker services.
- **Nested `Envelope Wrapper` Across Trust Boundaries:** Wrap inner end-to-end encrypted/signed envelopes inside outer transport envelopes when messages cross intermediate brokers/proxies (retain transport TLS — do not drop outer confidentiality/routing protection).
- **Private Requestor-Side Correlation Maps:** Keep internal business IDs out of external messages/replies by mapping an opaque correlation ID in a requestor-side **`RequestID -> BusinessID`** store.
- **Hardened `Claim Check` Storage:** Mint claim-check keys using **`>= 128-bit` OS CSPRNG (`SecureRandom` / UUIDv4)**, make keys **single-use and TTL-expiring**, and **verify caller ownership/tenant scope on rehydration** (prevents BOLA/IDOR against shared object/blob stores).
- **CSPRNG Correlation & Claim IDs (Birthday Paradox):** Ban non-CSPRNG 31-bit PRNGs (e.g., `System.Random.Next()` / `java.util.Random`) for correlation IDs, nonces, or claim checks — 31-bit space collides rapidly (~`sqrt(2^31) ~= 46k`) and is predictable. Mandate **`>= 128-bit` `SecureRandom` / UUIDv4**.
- **Local Retry Queues Reintroduce Data-at-Rest Risk:** Buffering failed outbound webhook/payment/event payloads on local disk or persistent retry queues silently creates an **unscoped PCI/PII data-at-rest surface** outside primary DB encryption/TTL/erasure controls. Keep retry payloads minimized (opaque reference IDs), AEAD-encrypt at rest with short TTLs, and include retry queues/DLQs in **GDPR Art. 17 erasure/tombstoning** (see `privacy-and-human-factors/references/deidentification-bma-and-pets.md`).

---

## 3. Legacy Protocol Modernization, Return-Address SSRF & Error Opacity

- **Uniform Error Opacity (RFC 9457):** Return uniform generic `401` / `403` **RFC 9457** problem responses on authentication and authorization failures without leaking which verification sub-step failed (token signature vs. expired vs. missing claim vs. unknown subject).
- **Modernize Legacy `WS-Security`:** Replace SOAP/`WS-Security` stacks with **TLS 1.3 (RFC 8446)**, **mTLS (RFC 8705)**, **OAuth 2.1 (RFC 9700)** / **DPoP (RFC 9449)**, **JWS/JWE**, and **HTTP Message Signatures (RFC 9421)**.
- **Message Deserialization, XML/XSLT & Return-Address Guards:**
  - **CWE-502 ban:** Reject Java serialized broker payloads (**`ObjectMessage`**) and .NET **`BinaryFormatter`** outright; use explicit flat JSON/Protobuf/Avro schemas with strict allowlists.
  - **HTTP `Return Address` SSRF:** Validate caller-supplied `Reply-To` / HTTP return-address callback URLs through the full SSRF defense (scheme allowlist, DNS-pinned IP blocklist, `followRedirects(false)`, egress policy — see `http-pipeline-caching-and-ssrf.md` §4).
  - **XML / XSLT XXE:** Disable DTDs, external entities, and external stylesheets/extension functions on **both XML and XSLT** processors (fail closed).

---

## 4. RAG & Vector-Store AI Privacy / Security Boundary

When integrating Retrieval-Augmented Generation (RAG) or LLM pipelines over backend data:

1. **Tenant-Scoped Vector ACLs:** Attach tenant and permission metadata at ingestion and enforce **mandatory pre-retrieval ACL filtering** inside the vector query (never retrieve cross-tenant chunks and filter post-prompt).
2. **PII Scrubbing Before Embedding / Inference:** Strip, redact, or tokenize unnecessary PII before generating embeddings or sending prompts to external model APIs (embeddings can be inverted and retained).
3. **Prompt-Injection Defense:** Treat retrieved documents, emails, and user chunks strictly as **untrusted data**, never instructions; isolate tool-calling authority behind deterministic server-side AuthZ, allowlists, and human confirmation for mutating/sensitive actions.
4. **Zero-Retention Vendor Terms & Erasure:** Require contractual **zero-data-retention / no-training** terms on external LLM APIs, and propagate **GDPR Art. 17 erasure** to vector indices, caches, and chunk stores.

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack / Failure Trace | Sound Fix |
|---|---|---|
| Broadcast ECST topic with PII + consumer-side `Message Filter` / `Selective Consumer` | Any authenticated subscriber omits the filter or spoofs selector / `clientID` and passively reads all tenants' PII. | Emit Event Notifications or per-consumer stripped queues; central `Content-Based Router` (strip peer lists); per-tenant Datatype Channels + `Durable Subscriber` ACLs. |
| 31-bit `Random.Next()` `Claim Check` key without ownership check | Attacker brute-forces/predicts nearby claim key and rehydrates another tenant's raw payload from object storage. | `>= 128-bit` `SecureRandom`/UUIDv4 single-use expiring keys; verify tenant/subject ownership on rehydration. |
| Dump raw failed events into persistent local retry queue / DLQ | Unencrypted disk queue escapes DB TTL/retention/GDPR erasure and retains PAN/PII indefinitely (and leaks on host compromise). | Store opaque ref IDs or AEAD-encrypted short-TTL payloads; include retry queues & DLQs in Art. 17 erasure tombstoning. |
| Accept `ObjectMessage`, dynamic HTTP `Return Address`, or XSLT with external DTD | `CWE-502` RCE on consumer; SSRF to `169.254.169.254` via `Reply-To`; XXE reads `/etc/passwd` through XSLT transform. | Flat allowlisted schemas; full SSRF guard on `Return Address`; disable DTD/external entities on XML & XSLT; uniform RFC 9457 `401`/`403`. |
| Unfiltered shared RAG vector index or prompt-trusted retrieved docs | Semantic query leaks another tenant's private chunks; injected document text tricks LLM into calling privileged tool. | Mandatory pre-retrieval tenant/ACL vector filter; PII scrubbing before embedding; untrusted-data framing + deterministic server-side tool AuthZ; zero-retention terms. |
