# IPv4/IPv6 Addressing, Link/MTU, ICMP/PMTUD, NAT/Firewalls & UDP

## 1. End-to-End Principles, Addressing & Dual-Stack Hygiene
- **End-to-End Argument & Fate Sharing:** Application correctness, integrity, retries, and session state belong at endpoints; intermediate devices should only forward, encapsulate, filter, or translate. Demultiplexing runs L2 destination -> IP destination/protocol -> L4 port & 4-tuple. IANA 16-bit port ranges: well-known (`0–1023`), registered (`1024–49151`), dynamic/ephemeral (`49152–65535`; Linux default `net.ipv4.ip_local_port_range` is `32768–60999`).
- **IPv4/IPv6 Scopes & Canonicalization (RFC 6890, 6598, 7217, 8981):**
  - Forwarding uses **longest-prefix match (LPM)** (host > network > default); ECMP hashes 5-tuples to preserve per-flow ordering, while asymmetric paths break stateful firewalls/NATs.
  - Distinguish special-purpose blocks explicitly per **RFC 6890**: RFC 1918 private (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`), **RFC 6598 CGNAT (`100.64.0.0/10`)**, link-local (`169.254.0.0/16`, `fe80::/10` — mandatory for IPv6 NDP), loopback (`127.0.0.0/8`, `::1`), multicast (IPv6 has **no broadcast**), documentation, and **IPv4-mapped IPv6 (`::ffff:0:0/96`)**.
  - **Dual-stack ACL trap:** On Linux (`IPV6_V6ONLY = 0` default), a wildcard IPv6 listener accepts IPv4 peers as `::ffff:a.b.c.d`. Always canonicalize IPv4-mapped IPv6 addresses to native IPv4 before IP ACL, SSRF, or rate-limit evaluation — or bind separate IPv4/IPv6 sockets with `IPV6_V6ONLY = 1`.
  - Avoid MAC-derived EUI-64 IPv6 IIDs (hardware tracking); use **RFC 7217** opaque stable IIDs for servers and **RFC 8981** temporary addresses for clients.
- **Anycast, BGP Overlay Routing, L4 Load Balancing & Gray Packet Loss:**
  - **BGP vs. CDN IXP overlays:** Public BGP optimizes **AS-path hop count** (policy/peering), not real latency or loss — latency-sensitive global traffic benefits from CDN/edge PoPs connected via IXP/private backbone overlays.
  - **L4 VIP modes:** Standard L4 **NAT** VIPs rewrite both inbound and outbound packets through the LB; **Direct Server Return (DSR)** rewrites only L2 MAC/encapsulation so large egress responses return straight to clients bypassing the LB. Pair ECMP with consistent-hashing L4 nodes (e.g., Maglev) for stateful TCP.
  - **Stateful TCP over Anycast:** Stateless UDP (DNS) tolerates route flaps; **stateful TCP over plain Anycast breaks (`RST`/hangs)** when BGP shifts mid-flow unless terminated by state-aware consistent-hash L4 proxies or replicated connection state.
  - **Slow gray packet-loss failures:** Partial packet loss (e.g., 1–5% on one degraded switch link or ECMP bucket) collapses TCP throughput and tail latency without tripping binary L4 health checks — monitor per-AZ/per-flow retransmission rates and p99 latency, not just ping reachability.
- **IPv4 & IPv6 Headers (RFC 8200, 6864, 5095, 3168, 9331):**
  - IPv4 header = `20–60 B` (per-hop checksum recalculated on TTL decrement; options punt packets to router slow path; filter IPv4 loose/strict source routing). 16-bit IPv4 Identification wraps rapidly at Gbps speeds (**RFC 4963/6864**) -> never allow high-rate IPv4 fragmentation.
  - IPv6 base header = fixed `40 B` (**no IP header checksum** -> L4 checksums mandatory!). Extension headers chain via `Next Header`; `Hop-by-Hop` must come first; **Routing Header Type 0 (RH0) is banned (RFC 5095)**.
  - DS field = 6-bit DSCP + 2-bit ECN (`00` Non-ECT, `10` ECT(0), `01` ECT(1) [repurposed for **L4S RFC 9330–9332**], `11` CE).

## 2. Link Layer, Encapsulation MTU, ARP & Autoconfiguration
- **Encapsulation MTU Budget:** Standard Ethernet payload MTU = **`1,500 B`** (jumbo frames require end-to-end support across every switch/NIC/router). Account for every encapsulation layer that shrinks usable path MTU:
  - 802.1Q VLAN tag: `-4 B` (`1,496 B` if switch doesn't support baby-giant `1,522 B` frames)
  - PPPoE + PPP: `-8 B` (`1,492 B`)
  - IP-in-IP / GRE: `-20..24 B`
  - VXLAN / Geneve cloud VPC overlays: `-50..58 B` (Geneve outer IPv4+UDP+header = `36 B+` variable options, `+14 B` inner Ethernet = `50 B+`; VXLAN = `50 B`)
  - IPsec ESP / WireGuard VPN tunnels: `-60..80 B`
  - Clamp TCP MSS at tunnel/edge gateways (`MTU - 40` IPv4 / `MTU - 60` IPv6) and verify PMTUD end-to-end.
- **Bridging, ARP & Neighbor Discovery:**
  - Switches flood unknown unicast and require RSTP/MSTP + BPDU guard + storm control to prevent L2 loops.
  - ARP (`0x0806`) operates strictly within the local L2 broadcast domain; unresolved neighbor queues hold only a tiny burst (`unres_qlen`) and silently drop excess packets (including multi-fragment IP bursts!). Gratuitous ARP updates peer caches on VIP failover and DAD; on multi-homed Linux hosts, tune `arp_ignore`/`arp_announce` to eliminate **ARP flux**.
  - Unauthenticated L2 control protocols enable ARP spoofing, DHCP exhaustion/rogue servers (UDP 68/67; lease timers `T1 = 50%` unicast renew, `T2 = 87.5%` broadcast rebind; relay `giaddr`), and rogue IPv6 Router Advertisements (`M`/`O`/`A` flags, preferred vs. valid lifetimes, DAD) -> enforce Dynamic ARP Inspection, DHCP Snooping, and RA Guard on untrusted L2 segments.

## 3. ICMPv4 & ICMPv6 Rules & Path MTU Discovery (RFC 4443, 4890, 5461, 5927, 6633)
- **Anti-Storm Generation Rules:** NEVER send an ICMP error in response to:
  1. Another ICMP error message (or ICMPv6 Redirect),
  2. Any IP fragment other than the first (offset `0`),
  3. A broadcast or multicast destination (ICMPv6 exceptions ONLY: **Packet Too Big** and **Parameter Problem Code 2**),
  4. A non-single-host source address (unspecified, loopback, broadcast, multicast, or known anycast).
- **Rate Limiting & Quoted Payload:** Apply token-bucket rate limiting (`net.ipv4.icmp_ratelimit`, `net.ipv4.icmp_ratemask`, RFC 4443). Error messages quote the offending IP header + initial payload (including L4 ports) up to `576 B` (IPv4) or `1,280 B` (IPv6); RFC 4884 multipart extensions require `>= 128 B` primary payload.
- **Mandatory PTB Firewall Allowlist (RFC 4890):**
  - **ICMPv4 Type 3 Code 4** (Fragmentation Needed + next-hop MTU) and **ICMPv6 Type 2 Code 0 (Packet Too Big)** drive Path MTU Discovery (cached ~10–15 min per destination). Blindly dropping all ICMP/ICMPv6 at perimeter firewalls or LBs creates **PMTUD black holes** (TCP 3-way handshake succeeds, small pings succeed, full-MSS API responses hang silently!).
  - For IPv6, follow **RFC 4890**: never drop essential ICMPv6 errors (`Type 1` Dest Unreachable, `Type 2` PTB, `Type 3` Time Exceeded, `Type 4` Param Problem) or local NDP (`Types 133–136`).
- **Soft vs. Hard Errors & Spoofing Hardening:**
  - Per **RFC 1122 / 5461**, established TCP connections MUST treat transient Network/Host Unreachable errors as **soft errors** (do not tear down active sockets immediately).
  - Validate the embedded offending 4-tuple and TCP sequence number (**RFC 5927**) before accepting ICMP errors or PTB MTU reductions (and enforce a sane floor like `>= 576 B` IPv4 / `>= 1,280 B` IPv6 against spoofed 68-byte MTU downgrade DoS).
  - Ignore **ICMP Redirects** on hosts (`accept_redirects = 0`) and ignore deprecated **ICMP Source Quench (RFC 6633)**.

## 4. Firewalls, NAT / NAPT / CGNAT & IPv4/IPv6 Transition (RFC 4787, 5382, 6887, 7857)
- **Firewall Posture vs. NAT Myth:** Default-deny stateful firewalls (`nftables` / cloud Security Groups) != NAT (**NAT is NOT a security boundary/firewall**). Basic NAT translates IPs only; **NAPT/PAT** translates IPs + L4 ports (or ICMP query IDs) and must rewrite L4 pseudo-header checksums.
- **BEHAVE NAT Mapping & Timeout Contracts:**
  - Classify NAT behavior separately along **mapping** and **filtering** axes: Endpoint-Independent vs. Address-Dependent vs. Address-and-Port-Dependent (Symmetric NAT allocates per destination tuple and defeats basic STUN hole punching -> requires **ICE RFC 8445** with **TURN RFC 8656** relay fallback; use **PCP RFC 6887** over deprecated NAT-PMP/UPnP IGD).
  - **Idle timers:** TCP NAT established `>= 2 h 4 m`, transitory (SYN/FIN) `>= 4 m` (**RFC 5382 REQ-5**); simultaneous-open unknown inbound SYN silently dropped `>= 6 s` before error (**REQ-2**). UDP NAT mapping `>= 2 m` (`5 m` recommended), refreshed on outbound packets (**RFC 4787**).
  - **Non-first IP fragments break NAPT** because they omit TCP/UDP port numbers. Avoid protocol-rewriting **ALGs** (FTP/SIP/DNS) that mutate TCP payload lengths and desynchronize sequence numbers.
- **SNAT Ephemeral Port Exhaustion:** A single public IPv4 holds at most ~65k ports per `(dst IP, dst port, proto)` (and cloud NAT Gateways impose tighter per-IP caps, e.g. ~55k) -> high-fanout outbound workloads exhaust SNAT ports well before saturating NIC bandwidth. Mitigate via HTTP/2 multiplexing, persistent keep-alive pools, multiple SNAT IPs, egress sharding, or IPv6/VPC endpoints.
- **IPv4/IPv6 Coexistence:** **DS-Lite (RFC 6333)** tunnels IPv4-in-IPv6 (`B4` -> `AFTR` SPNAT); **6rd** tunnels IPv6-in-IPv4; **NAT64 / DNS64 (RFC 6052/6145/6146/6147)** translates via Well-Known Prefix `64:ff9b::/96` or a Network-Specific Prefix (NAT-PT RFC 2766 is deprecated).

## 5. UDP Wire Mechanics, IP Fragmentation & Server Design (RFC 768, 8085, 8899)
- **Header & Checksum:** 8-byte header (`src port`, `dst port`, `length`, `checksum`). Checksum covers virtual 12-byte IPv4 / 40-byte IPv6 pseudo-header + UDP header + payload + virtual odd-length `0` pad byte. Calculated `0x0000` is transmitted as `0xFFFF`; wire `0x0000` means "no checksum" (enabled by default in IPv4; **mandatory in IPv6** except narrow tunnel exceptions in **RFC 6935/6936**). Corrupted checksums are silently dropped.
- **IP Fragmentation Failure Mechanics:**
  - IPv4 allows in-path router fragmentation in 8-byte offset units (`1,480 B` on 1,500 B Ethernet -> `1,472 B` max UDP payload); IPv6 permits **source-only** fragmentation (`1,280 B` minimum MTU).
  - **Amplified loss & corruption:** Losing 1 fragment loses the entire datagram; reassembly timer (`30–60 s`) starts on the **first** arriving fragment and does NOT reset as later fragments arrive (ICMP Time Exceeded Code 1 sent only if offset-0 fragment arrived); 16-bit IPv4 ID wraps at Gbps rates causing silent cross-packet reassembly corruption (**RFC 4963**); overlapping fragments enable firewall/IDS evasion.
  - **Rule:** Never rely on IP fragmentation — cap unprobed Internet UDP payloads at **`<= 1,200 bytes`** (fits IPv6 1,280 B min MTU + headers; QUIC RFC 9000 baseline; use **`<= 512 bytes`** for legacy pre-EDNS0 DNS / minimum-IPv4-`576 B` paths) and use **DPLPMTUD (RFC 8899)** to probe larger path MTUs safely without ICMP.
- **UDP Server Socket Gotchas:**
  - **Silent truncation:** If `recv()` buffer < datagram size, Linux silently discards excess bytes unless `MSG_TRUNC` is passed/checked.
  - **Asynchronous ICMP errors:** Unconnected UDP sockets do NOT receive ICMP Port Unreachable (`ECONNREFUSED`); only `connect()`ed UDP sockets receive them.
  - **Multihoming & binding specificity:** Demux tries most-specific first: `(local_IP:port, foreign_IP:port)` -> `(local_IP:port, *:*)` -> `(*:port, *:*)`. Wildcard servers needing reply-source consistency on multihomed hosts must read/set destination IP via ancillary socket metadata (`IP_PKTINFO`/`IPV6_PKTINFO`).
  - **No backpressure:** UDP receive queues (`SO_RCVBUF`) overflow silently without notifying sender or receiver. Any custom UDP protocol MUST implement congestion control, loss backoff, pacing, and replay/amplification defense (**RFC 8085** — never reply with larger packets than unauthenticated UDP requests!).
- **Multicast Reality:** Disable directed-broadcast forwarding (**RFC 2644**, Smurf DoS). IPv4 multicast maps 28 group bits onto 23 Ethernet MAC bits (**32:1 MAC aliasing**); use IGMPv3/MLDv2 + IGMP snooping on LANs. Do not design public Internet or standard cloud VPC features around native L3 multicast.

## 6. Failure Traces
| Temptation / Bug | Concrete Failure / Attack Trace | Sound Fix |
|---|---|---|
| Blocking all ICMP/ICMPv6 on firewall or LB | Large responses hit 1,492 B PPPoE or 1,450 B VXLAN hop -> router emits ICMPv4 Type 3 Code 4 / ICMPv6 Type 2 PTB -> firewall drops PTB -> TCP handshake works, large payloads hang silently (**PMTUD black hole**). | Explicitly allow ICMPv4 Type 3 Code 4 & ICMPv6 Type 2 PTB (+ RFC 4890 NDP), clamp TCP MSS on tunnel edges, and enable PLPMTUD/DPLPMTUD (RFC 8899). |
| Evaluating IPv4 ACLs/SSRF denylists without normalizing `::ffff:0:0/96` | Dual-stack Linux listener (`IPV6_V6ONLY = 0`) delivers IPv4 peer as `::ffff:169.254.169.254` or `::ffff:10.0.0.5` -> naive IPv4 prefix matcher misses it (**ACL/SSRF bypass**). | Canonicalize IPv4-mapped IPv6 to native IPv4 before policy evaluation, or bind separate sockets with `IPV6_V6ONLY = 1`. |
| Sending `> 1,200 B` UDP datagrams over the Internet | IP layer fragments datagram; non-first fragments lack UDP ports (dropped by NAPT/firewalls) or 1 lost fragment drops the whole datagram; at Gbps rates 16-bit IPv4 ID wraps and corrupts reassembly. | Cap unprobed UDP payloads at `<= 1,200 B` with DF set and use **DPLPMTUD (RFC 8899)** + app-level congestion control (RFC 8085). |
| Exposing stateful TCP APIs on raw BGP Anycast without L4 state sharing | BGP route flap shifts an active client flow to a different PoP lacking its TCP TCB -> new PoP replies with `RST`, breaking in-flight requests/streams. | Reserve raw Anycast for stateless UDP/DNS or front stateful TCP with consistent-hashing edge proxies (Maglev) and graceful connection drains. |
| High-fanout outbound HTTP/1.1 calls through a single cloud NAT Gateway IP | Ephemeral SNAT port pool (~55k–65k per destination tuple) exhausts under bursty short-lived sockets -> `EADDRNOTAVAIL` / dropped SYNs despite low bandwidth utilization. | Reuse persistent HTTP/2+ connection pools, widen NAT Gateway public IP pools / shard egress, or route internal traffic over private VPC endpoints / IPv6. |
| Treating NAT as a firewall or relying on ALGs for embedded-IP protocols | NAT allows outbound-triggered/port-forwarded exposure and breaks on hairpinning/asymmetry; ALGs rewrite payload lengths and desynchronize TCP sequence numbers. | Enforce explicit default-deny stateful firewall policy independent of NAT; never embed raw IPs inside app protocols requiring ALGs. |
