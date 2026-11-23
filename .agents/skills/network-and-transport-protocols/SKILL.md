---
name: network-and-transport-protocols
description: >-
  Design, tune, and audit L2–L7 network and transport wire protocols on Kotlin/JVM, Ktor, Linux,
  and reverse proxies. Use for IPv4/IPv6 addressing, Anycast, VLAN/overlay MTU, ARP/NDP, ICMPv4/v6
  PMTUD, firewalls/NAT/CGNAT/SNAT, UDP/fragmentation/DPLPMTUD, DNS/EDNS0/DNSSEC/DKIM, TCP state
  machine/TIME_WAIT/backlogs/RTO/RACK-TLP/Nagle/Persist/CUBIC/BBR/ECN/Keepalive, TLS 1.3/DTLS/IPsec,
  HTTP/2–3/QUIC, mobile RRC, and SSE/WS/WebRTC transport. Not for REST modeling (api-and-protocol-design)
  or JWT/KMS (backend-security).
---

# Network & Transport Wire Protocols

Principal-level TCP/IP stack internals, IPv4/IPv6/ICMP/NAT/UDP/DNS mechanics, TCP connection/loss/flow/congestion engineering, TLS 1.3/DTLS/IPsec wire hygiene, HTTP/2–3/QUIC framing, mobile radio physics, and real-time browser transport anchored to Kotlin/JVM, Ktor, Linux, Nginx/Envoy/HAProxy, and cloud VPCs.

## Activate When
- **IPv4/IPv6, link layer, ICMP, NAT & UDP:** CIDR/LPM, IPv4-mapped IPv6 (`::ffff:0:0/96`) canonicalization, Anycast stateful-TCP hazards, Ethernet/VLAN/PPPoE/VXLAN/VPN MTU shrinkage, ARP/NDP & ARP flux, ICMPv4 Type 3 Code 4 & ICMPv6 Type 2 PTB (PMTUD black holes), firewalls vs. NAT/NAPT/CGNAT/SNAT port exhaustion, NAT64/DS-Lite, UDP checksums/fragmentation/truncation (`MSG_TRUNC`)/DPLPMTUD (`<= 1,200 B`).
- **DNS, DNSSEC & network security wire:** DNS wire format, positive & RFC 2308 negative caching, EDNS0 `1,232 B` & mandatory TCP/53 fallback (RFC 7766), `HTTPS`/`SVCB` (RFC 9460), Happy Eyeballs v2 (RFC 8305), DoT/DoH/DoQ, Kaminsky/amplification defense, DNSSEC (`DNSKEY`/`DS`/`RRSIG`/ECDSA/`NSEC3` `iterations=0`), IPsec IKEv2/ESP AEAD/NAT-T UDP/4500, DTLS 1.3, and DKIM/SPF/DMARC/MTA-STS.
- **TCP state, retransmission, flow, congestion & keepalive:** 11-state FSM, cryptographic ISN (RFC 6528), Linux `TIME_WAIT` (hardcoded `60 s`) vs. `tcp_fin_timeout` (`FIN_WAIT_2`) vs. `CLOSE_WAIT` leaks, `SO_REUSEADDR`/`SO_REUSEPORT`, `somaxconn`/accept-queue silent drops & SYN cookies, RFC 5961 Challenge ACK, Jacobson/Karels RTO/Karn/TSopt/RACK-TLP (RFC 8985)/SACK/D-SACK/Incast, Nagle + Delayed ACK (`TCP_NODELAY`), Zero Window & infinite Persist Timer (`TCP_USER_TIMEOUT` RFC 5482), SWS, `URG` ban (RFC 6093), IW10/PRR/CUBIC (RFC 9438)/BBR+`fq`/ECN/L4S/bufferbloat, and TCP Keepalive vs. app heartbeats.
- **TLS 1.3, HTTP/2–3/QUIC, mobile radio & real-time wire:** Speed-of-light latency physics, TLS 1.3 early termination/ALPN/IW10 cert chains/dynamic records/STEK rotation/HSTS, HTTP/2 framing/`GOAWAY`/RFC 9218/`103 Early Hints` & HTTP/3 QUIC, Wi-Fi/5G RRC energy tails & CGNAT, CORS `Access-Control-Max-Age`, SSE/WebSocket (`Origin` CSWSH, RFC 7692/8441, proxy tunnel timeouts), and WebRTC DataChannel MTU/SFU rules.

Sibling boundaries: `api-and-protocol-design` (REST resource modeling, CRUD/PATCH, pagination, filter ASTs, LROs, `Idempotency-Key`, RFC 9457/9421, OpenAPI versioning), `backend-security` (OAuth 2.1/OIDC/JWT/Argon2id/KMS/HSM/DB RLS), `geospatial-telemetry-and-fanout` (PostGIS/H3/GPS anti-spoofing/Valkey Pub/Sub fan-out).

## Tie-Breaker Order
1. **Path Liveness, Wire Safety & Security > Micro-Optimizations.** Preserve ICMP PTB/PMTUD, canonicalize dual-stack addresses, enforce `TCP_USER_TIMEOUT`/app deadlines, validate WebSocket `Origin` server-side, and mandate AEAD on TLS/DTLS/IPsec before tuning throughput.
2. **End-to-End Correctness & Failure Containment > Middlebox Tricks.** Keep integrity, heartbeats, timeouts, and retries at endpoints; never trust NAT as a firewall, never depend on ALGs or non-fragmented paths blindly, and cap slow-reader/queue blast radii.
3. **Tail-Latency & RTT Discipline > Peak Throughput Benchmarks.** Eliminate avoidable handshakes, Nagle+Delayed ACK deadlocks, bufferbloat, HoL blocking, and mobile RRC wakeups over chasing synthetic steady-state bandwidth.
4. **Modern Standards & Kernel Behavior > Legacy Defaults.** Apply RFC 9293/9438/8985/8899/9000–9114/8446/8624/9276/7489 and Linux 5+/6+ behavior rather than outdated defaults (2 h keepalive, 64 KB unscaled windows, `tcp_tw_recycle`, HTTP/2 Server Push, HPKP, ADSP).

## Pre-Work Algorithm
### Mode A: Design / Tune / Implement
1. **Classify the wire boundary:** Identify L3/L4 path (dual-stack, overlay/VPN MTU, NAT/CGNAT, Anycast), DNS/TLS/HTTP version, socket/timeout profile (short RPC vs. long-lived SSE/WS vs. UDP/WebRTC), and client radio/network regime.
2. **Open ONLY matching reference(s)** from the Routing Table below.
3. **Apply & verify:** Enforce every Binary Gate & Hard NEVER; verify live socket/kernel settings (`ss`, `sysctl`), TLS chains/ALPN (`openssl s_client`), PMTUD/ICMP PTB, DNS TCP/53 & EDNS0, and slow-reader/timeout behavior with targeted tests.

### Mode B: Audit / Forensics
1. **Inspect critical seams:** Firewall ICMP/TCP-53 filtering, overlay MTU clamping, dual-stack `::ffff:` ACLs, NAT/SNAT port & timeout limits, `ss` states (`CLOSE_WAIT`, `SYN_RECV`, `TIME_WAIT`, `Send-Q` zero-window probes), `ListenOverflows`/`ListenDrops`, `TCP_NODELAY`/`TCP_USER_TIMEOUT`, TLS chains/STEKs/0-RTT, proxy SSE/WS timeouts, and DNSSEC/IPsec/DKIM crypto configs.
2. **Report & fix:** For each finding, state `(Violated Invariant, Concrete Failure / Attack Trace, Sound Fix + Verification Command/Test)` and close all failing Binary Gates.

## Binary Gates (Must Pass)
- [ ] **Addressing, MTU, ICMP, NAT & UDP:** IPv4-mapped IPv6 (`::ffff:0:0/96`) is canonicalized before ACL/SSRF/rate-limit checks; bogons, IPv4 source routing, and IPv6 RH0 (RFC 5095) are blocked; overlay/VPN/PPPoE MTU shrinkage is budgeted and ICMPv4 Type 3 Code 4 & ICMPv6 Type 2 PTB (+ RFC 4890 NDP) are permitted end-to-end; stateful TCP is not exposed on unprotected Anycast; NAT is never relied on as a firewall; UDP payloads stay `<= 1,200 B` with DPLPMTUD (RFC 8899), mandatory IPv6 checksums, `MSG_TRUNC` checks, and app congestion control (RFC 8085).
- [ ] **DNS, DNSSEC & Wire Security:** EDNS0 UDP buffer is capped at `<= 1,232 B` and **TCP/53 fallback** (RFC 7766) is open; positive & RFC 2308 negative TTLs are respected (including JVM DNS cache); `HTTPS`/`SVCB` (RFC 9460) replaces apex CNAME hacks and Happy Eyeballs v2 (RFC 8305) governs dual-stack clients; open recursion/`ANY`/unauthenticated `AXFR` are disabled; DNSSEC uses ECDSA/Ed25519 (RFC 8624) + `NSEC3` `iterations = 0` (RFC 9276); IPsec uses IKEv2 + ESP AEAD + NAT-T UDP/4500 (never AH across NAT or unauthenticated ESP); outbound email enforces DKIM (`rsa-sha256`/`ed25519`, oversigned headers) + SPF + DMARC + MTA-STS.
- [ ] **TCP Lifecycle, Loss, Flow & Congestion:** `TCP_NODELAY` (or frame coalescing) eliminates 40–200 ms Nagle + Delayed ACK stalls; `TCP_USER_TIMEOUT` (RFC 5482) + app deadlines cap `tcp_retries2` (13–30 min blackholes) and infinite Zero-Window Persist Timer hangs; `SO_REUSEADDR`, sized `somaxconn`/accept backlog (`>= 4096`), SYN cookies, and persistent pools prevent `TIME_WAIT`/SNAT exhaustion & silent accept drops (`tcp_tw_recycle` never used); kernel buffer auto-tuning (`tcp_rmem`/`tcp_wmem`), RFC 7323 window scaling/TSopt, IW10, `tcp_slow_start_after_idle = 0`, RACK-TLP (RFC 8985), PRR, and CUBIC (RFC 9438) or BBR+`fq` are active; `CLOSE_WAIT` leaks are monitored; `URG` (RFC 6093) and `SO_LINGER {1, 0}` are avoided.
- [ ] **TLS 1.3, HTTP/2–3, Mobile & Real-Time Wire:** Edge TLS 1.3 terminates close to users with warm origin pools, ALPN `h2`/HTTP/3 QUIC, compact leaf+intermediate cert chains (`<= IW10`, no root), dynamic TLS records, rotating STEKs (`psk_dhe_ke`), HSTS (no HPKP), and 0-RTT blocked on mutations (`425`); single-origin consolidation replaces domain sharding/Server Push (`103 Early Hints`); mobile avoids periodic tiny beacons, sub-minute keepalives, and IP-only auth/rate limits behind CGNAT; browser SSE runs on HTTP/2–3 (`X-Accel-Buffering: no`); WebSockets enforce `wss://`, explicit server `Origin` allowlist (`403`), safe RFC 7692 caps, and tuned Nginx/HAProxy tunnel timeouts; unreliable WebRTC DataChannel payloads stay `<= 1,150 B`.

## Hard NEVER Guards
- **NEVER** blindly block ICMPv4 Type 3 Code 4 or ICMPv6 Type 2 PTB at firewalls/LBs, fragment UDP/unreliable DataChannel payloads (`> 1,150–1,200 B`), or ignore `MSG_TRUNC` on UDP receives.
- **NEVER** confuse `net.ipv4.tcp_fin_timeout` (`FIN_WAIT_2`) with Linux `TIME_WAIT` (hardcoded `60 s`), enable removed/NAT-breaking `tcp_tw_recycle`, or leave established sockets without `TCP_USER_TIMEOUT` + app deadlines against 13–30 min `tcp_retries2` and infinite zero-window Persist Timer hangs.
- **NEVER** treat NAT as a firewall, skip canonicalizing `::ffff:0:0/96` IPv4-mapped IPv6 addresses in ACLs, use TCP `URG`/`MSG_OOB` (RFC 6093), hardcode tiny `SO_SNDBUF`/`SO_RCVBUF` disabling auto-tuning, or use `SO_LINGER {1, 0}` for orderly closes.
- **NEVER** block TCP/53 for DNS, allow open recursion / unauthenticated `AXFR`, configure IPsec ESP without integrity/AEAD, set high DNSSEC `NSEC3` iterations, or deploy `rsa-sha1` / Historic ADSP for email authentication.
- **NEVER** rely on CORS headers instead of explicit server `Origin` checks on WebSockets, serve browser SSE over HTTP/1.1, leave default 60 s proxy timeouts in front of SSE/WS, send non-idempotent writes over 0-RTT, pin cellular radios with periodic tiny beacons/sub-minute keepalives, or deploy HTTP/2 Server Push / HPKP / unrotated STEKs.

## Routing Table (Open Only What Applies)
| Task or Engineering Boundary | Open Reference |
|---|---|
| IPv4/IPv6 addressing, `::ffff:` canonicalization, Anycast, VLAN/overlay/VPN MTU, ARP/NDP, DHCP/SLAAC, ICMPv4/v6 & PMTUD black holes, firewalls vs. NAT/NAPT/CGNAT/SNAT/NAT64, UDP checksums/fragmentation/DPLPMTUD/socket bindings | [ip-addressing-link-icmp-nat-and-udp.md](./references/ip-addressing-link-icmp-nat-and-udp.md) |
| DNS wire format, positive & RFC 2308 negative caching, EDNS0 `1,232 B` & TCP/53 fallback, `HTTPS`/`SVCB`, Happy Eyeballs v2, DoT/DoH/DoQ, Kaminsky/amplification defense, DNSSEC (`DNSKEY`/`DS`/`RRSIG`/`NSEC3`), IPsec IKEv2/ESP/NAT-T, DTLS 1.3, DKIM/SPF/DMARC/MTA-STS | [dns-and-network-security-wire.md](./references/dns-and-network-security-wire.md) |
| TCP 11-state FSM, cryptographic ISN, `TIME_WAIT` (60 s) vs. `FIN_WAIT_2`/`CLOSE_WAIT`, `RST`/TWA/RFC 5961, `somaxconn`/SYN cookies, RTO/Karn/TSopt/RACK-TLP/SACK/Incast, Nagle+Delayed ACK, Zero Window/Persist Timer/`TCP_USER_TIMEOUT`/SWS/`URG`, IW10/PRR/CUBIC RFC 9438/BBR/ECN/L4S/bufferbloat, TCP Keepalive | [tcp-connection-retransmission-flow-and-congestion.md](./references/tcp-connection-retransmission-flow-and-congestion.md) |
| Latency physics, TLS 1.3 early termination/ALPN/IW10 cert chains/dynamic records/STEKs/HSTS, HTTP/2 framing/`GOAWAY`/RFC 9218/`103 Early Hints` & HTTP/3 QUIC, Wi-Fi/5G RRC energy tails & CGNAT, CORS preflight, SSE/WS/WebRTC wire rules | [tls-http23-mobile-and-realtime-wire.md](./references/tls-http23-mobile-and-realtime-wire.md) |
