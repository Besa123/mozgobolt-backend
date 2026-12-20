# DNS, DNSSEC, IPsec, DTLS & Email-Auth Wire Mechanics

## 1. DNS Namespace, Wire Format & Record Rules (RFC 1035, 2181, 3597, 9460)
- **Naming & Wire Constraints:** Max label `63` octets, max FQDN `255` octets; labels compare case-insensitively while resolvers/servers echo query case verbatim (basis for **DNS-0x20** anti-spoofing). Fixed 12-byte header: 16-bit TXID, flags (`QR`, `OpCode`, `AA`, `TC`, `RD`, `RA`, `AD`, `CD`), 4-bit `RCODE` (`NOERROR=0`, `FORMERR=1`, `SERVFAIL=2`, `NXDOMAIN=3`, `REFUSED=5`), and four section counts (`QD`/`AN`/`NS`/`AR`).
- **Critical RR Invariants:**
  - **RRSet uniform TTL (RFC 2181):** Every RR sharing `(owner, class, type)` forms one RRSet and MUST share the same TTL; cached TTLs decay monotonically from the authoritative value.
  - **`CNAME` exclusivity:** A `CNAME` owner cannot coexist with any other RR type (except DNSSEC `RRSIG`/`NSEC*`), which forbids `CNAME` at a zone apex (`SOA` + `NS` live there) and as an `NS`/`MX` target. Avoid deep `CNAME` chains (`<= 3–5` hops max). For zone-apex CDN/service aliasing and early ALPN/`h3`/ECH advertisement, use **RFC 9460 `HTTPS`/`SVCB`** records (or provider ALIAS flattening).
  - **Unknown RR transparency (RFC 3597):** Proxies/resolvers must pass unknown RR types as opaque bytes without applying domain-name compression inside their `RDATA`.
  - **Reverse DNS (`PTR`):** `in-addr.arpa` (reversed IPv4 octets) and `ip6.arpa` (reversed expanded hex nibbles) are administratively independent of forward `A`/`AAAA` zones — configure forward-confirmed reverse DNS (`FCrDNS`) explicitly for outbound mail servers.

## 2. EDNS0 Sizing, Mandatory TCP/53 Fallback, Caching & Dual-Stack Resolution
- **EDNS0 & TCP/53 Law (RFC 6891, 7766, DNS Flag Day 2020):**
  - Legacy UDP DNS caps messages at **`512 B`**. EDNS0 adds an `OPT` pseudo-RR in the Additional section (max 1 per message) to negotiate larger UDP sizes, extended RCODEs, and the `DO` (DNSSEC OK) bit.
  - **Cap EDNS0 UDP payload size at `1,232 bytes`** (DNS Flag Day 2020 recommendation): fits inside IPv6's `1,280 B` minimum MTU without IP fragmentation (`1,280 - 40 IPv6 - 8 UDP = 1,232 B`)! Larger EDNS0 sizes (`4,096 B`) trigger IP fragmentation, which NATs/firewalls drop.
  - When a response exceeds the UDP limit, the server sets `TC=1` (Truncated) and the resolver retries over **TCP/53** (**RFC 7766**, mandatory!). Blocking TCP/53 at firewalls or broken DNS proxies breaks DNSSEC, large `TXT` (SPF/DKIM), and multi-IP `A`/`AAAA` responses.
- **Positive & Negative Caching (RFC 2308), Iterative Resolution & Static Stability:**
  - Recursive resolvers perform **iterative resolution** (`root -> TLD -> authoritative`) and cache results within TTL; preserve **static stability** by keeping pre-resolved/cached fallback records and health-checked origins usable when the DNS control plane degrades (never require synchronous uncached DNS reloads on every request).
  - **Negative caching (`NXDOMAIN` / `NODATA`) is mandatory (RFC 2308)** and bounded by `min(SOA.TTL, SOA.MINIMUM)`. Misconfigured huge `SOA.MINIMUM` traps newly launched hostnames behind stale `NXDOMAIN` caches for hours!
  - Before planned DNS cutovers, lower the record TTL at least `old_TTL` in advance.
  - **JVM & Stub Resolver Pitfalls:** Audit JVM DNS cache TTLs (`networkaddress.cache.ttl` and `networkaddress.cache.negative.ttl`) and Kubernetes `ndots:5` search-list amplification (unqualified names generate `2 * len(search)` extra `A`+`AAAA` lookups before reaching the root; use trailing dot or lowered `ndots` where appropriate).
  - **DNS Round-Robin Limits:** Permuting `A`/`AAAA` RR order balances *cache-miss queries*, NOT active server CPU/connection load, and is skewed by sticky recursive/client caches -> use L4/L7 health-checked load balancers for real load distribution.
- **Dual-Stack Happy Eyeballs v2 (RFC 8305) & Encrypted DNS:**
  - Dual-stack clients MUST NOT stall serially for 30–127 s on broken IPv6 paths -> implement **Happy Eyeballs v2 (RFC 8305)** (asynchronous `AAAA`+`A` resolution, brief ~50 ms IPv6 head start, staggered ~250 ms fallback connect race).
  - Protect stub-to-recursive confidentiality/integrity with **DoT (RFC 7858, TCP/853)**, **DoH (RFC 8484, HTTPS/443)**, or **DoQ (RFC 9250, QUIC/853)**.
  - **Local discovery isolation:** **mDNS (`.local`, UDP/5353, RFC 6762)** and **LLMNR (UDP/5355)** are strictly link-local and unauthenticated — never permit link-local responders to answer global domain queries.

## 3. DNS Attacks & DNSSEC Wire Rules (RFC 4033–4035, 5155, 5452, 8482, 8624, 9276)
- **Classic DNS Attacks & Defenses:**
  - **Amplification DoS (20x–70x):** Forged-source UDP queries (especially `ANY` or large DNSSEC/TXT) aimed at open resolvers hammer victims -> disable open recursion, apply Response Rate Limiting (RRL), and deprecate/minimal-respond `ANY` (**RFC 8482**).
  - **Kaminsky Cache Poisoning:** Attacker floods forged replies carrying rogue `NS` + glue in the Additional section while triggering queries for random subdomains -> defend with **RFC 5452** (CSPRNG 16-bit TXID + randomized ephemeral source ports + exact question/bailiwick validation), DNS-0x20 mixed-case nonce, and **DNSSEC**.
  - **Zone Transfer Hygiene:** Restrict `AXFR` (RFC 5936, TCP) and `IXFR` (RFC 1995) strictly to authorized secondary NS IPs authenticated via **TSIG (HMAC)**; verify `DNS NOTIFY` (RFC 1996) triggers serial checks rather than blind reloads.
- **DNSSEC Architecture & Modern Overrides:**
  - Provides **origin authentication, integrity, and authenticated denial of existence** — NOT confidentiality (pair with DoT/DoH) and NOT DoS immunity.
  - **Chain of Trust:** Parent zone publishes `DS` (SHA-256 digest of child `DNSKEY` KSK); child zone signs its `DNSKEY` RRSet with KSK (Zone Key bit 7 + SEP bit 15) and signs zone data RRSets with ZSK via `RRSIG` (`Signature Inception` -> `Signature Expiration` UTC epoch — **monitor host clock skew & automated pre-expiry re-signing!**).
  - **Algorithm Modernization (RFC 8624):** Deprecate SHA-1/DSA/RSASHA1 (`3`/`5`/`6`/`7`). Use **ECDSA P-256 (`13`)** or **Ed25519 (`15`)** — drastically smaller keys/signatures reduce DNS UDP packet size, fragmentation, and amplification!
  - **Authenticated Denial of Existence (`NSEC` vs. `NSEC3`, RFC 9276):** Plain `NSEC` exposes every name in the zone via trivial chain walking; `NSEC3` hashes owner names, **HOWEVER RFC 9276 mandates `iterations = 0` and empty salt** (`0`-length) — high `NSEC3` iteration counts provide minimal offline privacy while creating a severe **resolver CPU DoS** vector!
  - **Resolver Validation Semantics:** Distinguish `Secure`, `Insecure` (provably unsigned delegation), and `Bogus` (signature invalid -> return `SERVFAIL`, NEVER silently fall back to unsigned!). Note `AD` (Authentic Data) is trustworthy ONLY over a secured channel (local loopback/DoT/DoH/TSIG) or via local stub validation (`CD=1`).
  - **DNSSEC + DNS64 Conflict:** Synthetic `AAAA` records generated by DNS64 have no valid parent signature -> perform validation on a trusted **validating DNS64 (`vDNS64`)** over a secured link or perform DNS64 synthesis on the host after validating the `A` record.

## 4. IPsec / IKEv2 & DTLS 1.3 Wire Rules (RFC 7296, 8221, 8247, 9147, 9395)
- **IPsec Modes, AH vs. ESP & NAT-T:**
  - **AH** MACs outer IP header addresses -> **fundamentally breaks across NAT** (no NAT-T support for AH). Always use **ESP** (tunnel mode for gateways/VPNs, transport mode for host-to-host) with **AEAD** (`AES-GCM` or `ChaCha20-Poly1305`) and **IKEv2** (`X25519`/`ECP-256`, RFC 7296/8221/8247/9395) — or **WireGuard** for simpler, modern stateless-cookie L3 tunnels.
  - **NEVER run ESP encryption without integrity/AEAD:** Unauthenticated CBC ESP enables chosen-ciphertext bit-flipping/IHL oracle attacks that leak plaintext via ICMP error responses!
  - **IKEv2 NAT Traversal (`NAT-T`, UDP/4500):** `IKE_SA_INIT` exchanges `NAT_DETECTION_SOURCE_IP`/`DESTINATION_IP` hashes on UDP/500; when NAT is detected, both IKE and ESP transition to **UDP/4500** (IKE prefixed with a 4-byte `0x00000000` non-ESP marker; UDP-encapsulated ESP is forbidden on UDP/500). Account for **`60–80 B`** tunnel overhead in path MTU and keep NAT pinholes open with MOBIKE / DPD keepalives.
- **DTLS 1.3 (RFC 9147, superseding DTLS 1.0/1.2):**
  - Adapts TLS to unreliable/reordered UDP by adding explicit `(16-bit epoch, sequence number)` per record, a mandatory **anti-replay sliding window (`>= 64` packets)**, bad-MAC silent discard (avoids easy forged-packet connection teardowns), handshake flight fragmentation + retransmission (`1 s` -> `60 s` backoff), and **stateless retry cookies** (`HelloRetryRequest`) to prevent UDP source-spoofing amplification DoS.
  - Enforce **DPLPMTUD (RFC 8899)** on DTLS records so application datagrams never fragment at IP.

## 5. Outbound Email Wire Auth: DKIM, SPF, DMARC, ARC & MTA-STS (RFC 6376, 7208, 7489, 8301, 8461, 8617)
- **DKIM (RFC 6376, 8301, 8463):**
  - Signs message body hash (`bh=`) and listed headers (`h=`) in `DKIM-Signature` (`v=1; a=...; c=relaxed/relaxed; d=<domain>; s=<selector>`), verified against TXT record `<selector>._domainkey.<domain>`.
  - **Crypto & Canonicalization:** Use **`rsa-sha256` (`>= 2048`-bit)** or **`ed25519-sha256` (RFC 8463)**; **ban `rsa-sha1` (RFC 8301)**. Use `c=relaxed/relaxed` so benign MTA whitespace/line-wrap edits do not invalidate signatures, and **oversign** critical single-instance headers (`From:From:Subject:Subject:To:To:Date:Date:Reply-To:Reply-To`) so an attacker/relay cannot prepend a second forged `From:` header! Rotate selectors periodically (`s=2026q4`).
- **Full Modern Stack (ADSP RFC 5617 is Historic — Do NOT Use):**
  - **SPF (RFC 7208):** Authorize sending IPs via TXT (keep `<= 10` DNS lookup limit to avoid `permerror`).
  - **DMARC (RFC 7489):** Publish `_dmarc.<domain>` TXT enforcing identifier alignment (`From:` domain matches DKIM `d=` and/or SPF envelope domain) with phased rollout `p=none` (monitor `rua=` reports) -> `p=quarantine` -> `p=reject`.
  - **ARC (RFC 8617):** Preserves upstream authentication chain across forwarding/mailing-list relays.
  - **MTA-STS (RFC 8461) + TLS-RPT (RFC 8460):** Prevents SMTP `STARTTLS` downgrade MitM by pinning TLS enforcement via HTTPS policy (`https://mta-sts.<domain>/.well-known/mta-sts.txt`) and DNS `_mta-sts.<domain>`.

## 6. Failure Traces
| Temptation / Bug | Concrete Failure / Attack Trace | Sound Fix |
|---|---|---|
| Blocking TCP/53 at firewall or setting EDNS0 UDP buffer to `4,096 B` | Large DNSSEC/TXT/RRSet replies either fragment over IP (dropped by NAT/firewalls) or return `TC=1` and hang when TCP/53 retry is blocked. | Cap EDNS0 UDP size at **`1,232 B`** (DNS Flag Day 2020) and permit **both UDP/53 and TCP/53** (RFC 7766). |
| Using high `NSEC3` iteration counts (`150+`) or legacy RSA-SHA1 in DNSSEC | Attacker floods random nonexistent subdomain queries -> recursive resolvers burn CPU hashing `150+` SHA-1 rounds per miss (**resolver CPU DoS**), and large RSA signatures amplify UDP DoS. | Sign zones with **ECDSA P-256 (`13`) / Ed25519 (`15`)** (RFC 8624) and set `NSEC3` **`iterations = 0`**, empty salt (RFC 9276). |
| Deploying IPsec ESP with encryption-only (`NULL` integrity) or AH across NAT | Unauthenticated ESP allows ciphertext bit-flipping/IHL ICMP oracle attacks; AH fails MAC verification the moment any NAT rewrites outer IP addresses. | Mandate **IPsec ESP with AEAD** (`AES-GCM`/`ChaCha20-Poly1305`) + **IKEv2 NAT-T UDP/4500** (or WireGuard) and budget `60–80 B` MTU overhead. |
| Configuring DKIM without header oversigning, with `rsa-sha1`, or publishing Historic ADSP | Attacker prepends a spoofed second `From:` header (signature still validates over original `From:`), breaks weak SHA-1, or receivers ignore deprecated `_adsp` records. | Sign with `rsa-sha256` (`>= 2048`-bit) or `ed25519-sha256`, oversign `From`/`Subject`/`To`/`Date`, and enforce **SPF + DMARC (`p=reject`) + MTA-STS**. |
| Ignoring negative caching (`SOA.MINIMUM`) or JVM infinite DNS caching during cutovers | A premature lookup caches `NXDOMAIN` for hours, or JVM clients pin dead pre-failover IPs indefinitely despite short authoritative TTLs. | Keep `SOA.MINIMUM` short (e.g., `60–300 s`), lower TTLs `>= old_TTL` before cutover, and set bounded JVM `networkaddress.cache.ttl` (e.g., `30–60 s`). |
| Serial dual-stack `AAAA` -> `A` client connect without Happy Eyeballs | Broken/blackholed IPv6 path forces client to wait full TCP SYN retransmission timeout (`30–127 s`) before trying working IPv4. | Use **Happy Eyeballs v2 (RFC 8305)** (`AAAA`+`A` in parallel, brief IPv6 head start, ~250 ms fallback connect). |
