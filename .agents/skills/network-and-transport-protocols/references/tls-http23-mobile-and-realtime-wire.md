# TLS 1.3, HTTP/2–3/QUIC, Mobile Radio & Real-Time Wire Physics

## 1. Latency Physics & Bandwidth-Delay Product (BDP)
- **Total Latency Equation:** `Latency = Propagation + Transmission + Processing + Queuing`.
  - Fiber refractive index `~1.5` caps propagation speed at **`~200,000 km/s`** (`~5 us/km`; e.g., NYC–London ~56 ms great-circle RTT floor). Bandwidth scales economically; **latency hits speed-of-light physics** — reduce RTTs, terminate closer to users, and eliminate/cache requests.
  - Last-mile ISP hops typically add 18–44 ms before backbone transit. Router **bufferbloat** breaks loss-based congestion feedback -> mitigate with **CoDel / FQ-CoDel (RFC 8290)** AQM and **BBR + `fq`**.
  - **Human perception constants:** `0–100 ms` instant; `100–300 ms` perceptible delay; `300–1,000 ms` machine working; `> 1,000 ms` mental context switch; `> 10,000 ms` task abandonment. Above ~5 Mbps, doubling bandwidth yields ~5% faster API/web loads, while cutting RTT by 20 ms yields linear gains.
- **BDP & Connection Reuse:**
  - `BDP = Bandwidth * RTT`: `10 Mbps * 100 ms = 122.1 KB` — **identically `122.1 KB` on a `1 Gbps, 1 ms` LAN!** Both `rwnd` and `cwnd` must exceed BDP (enable RFC 7323 window scaling, `initcwnd = 10` RFC 6928, and `tcp_slow_start_after_idle = 0`).
  - TCP 3-way handshake costs 1 full RTT before application data flows -> **persistent keep-alive connection pools** are mandatory on clients AND reverse-proxy->origin hops (saves `(N - 1) * RTT`).
  - **TFO superseded by QUIC:** TCP Fast Open (RFC 7413) suffers middlebox SYN-with-data blackholing; use **HTTP/3 over QUIC (RFC 9000)** for 1-RTT/0-RTT setup (never allow non-idempotent mutations over 0-RTT).

## 2. TLS 1.3 Wire Performance, ALPN & Edge Termination (RFC 8446, 7301)
1. **TLS 1.3 Handshake & Resumption:** Full handshake completes in **1-RTT** (mandates AEAD + ephemeral ECDHE PFS; removes TLS 1.2 renegotiation/RFC 5746 prefix-splice surface, RSA key transport, CBC padding oracles, RC4, TLS 1.0/1.1, SHA-1, and TLS compression). **0-RTT PSK** lacks replay protection -> reject non-idempotent mutations (`425 Too Early`).
2. **Early Termination + Warm Origin Pools:** Terminate TCP + TLS geographically close to users (CDN/edge PoP) and relay over **persistent warm connection pools** to origin — yields major RTT savings even for **uncached dynamic API fetches**.
3. **ALPN (RFC 7301) & SNI:** Negotiate `h2` inside the TLS handshake with **zero extra RTT** (replaces deprecated NPN and fragile plaintext HTTP `Upgrade`). Ensure edge LBs support TLS+ALPN or run L4 TCP passthrough to ALPN-capable ingress nodes.
4. **Certificate Chain IW10 Budget:** Send **leaf + intermediate(s) ONLY** — never omit intermediates (forces blocking client AIA HTTP fetches adding hundreds of ms) and never include the root CA (wasted bytes). Prefer compact **ECDSA P-256** leaf certs so the initial handshake flight fits inside TCP `initcwnd = 10` (~14 KB) without an extra RTT.
5. **Dynamic TLS Record Sizing:** Max record = 16 KB, and decryption/MAC verification blocks until *all* spanning TCP segments arrive -> start at **~1,369–1,400 B (1 MSS)** during TCP slow-start for fast TTFB, then ramp dynamically to 16 KB for bulk throughput.
6. **Forward-Secret Resumption, Revocation & Memory:**
   - Rotate stateless Session Ticket Encryption Keys (**STEKs**) every 1–24 hours in memory across edge nodes and use TLS 1.3 `psk_dhe_ke` single-use tickets (static STEKs destroy PFS retroactively across all recorded sessions).
   - Disable TLS compression unconditionally (CRIME + wasted double compression).
   - Prefer **short-lived automated ACME certificates** + Certificate Transparency (RFC 9162) + CAA over brittle real-time client OCSP; use OCSP stapling only if the CA operates OCSP while keeping total flight inside IW10.
   - Emit `Strict-Transport-Security: max-age=31536000; includeSubDomains` (eliminates HTTP->HTTPS redirect RTTs); **never deploy deprecated HPKP (RFC 7469)** (self-bricking/ransom-pinning hazard).
   - Software TLS on modern CPUs costs `< 1%` CPU (no hardware SSL offloaders needed), but tune per-connection TLS buffers (`~5 KB` vs. `~50 KB` default) at high concurrency.

## 3. HTTP/1.1 (RFC 9110/9112) vs. HTTP/2 (RFC 9113) vs. HTTP/3 / QUIC (RFC 9000–9002, 9114)
- **HTTP/1.1 Limits & Obsolete Hacks:**
  - Pipelining is dead on the open web (FIFO response HoL blocking, buffer DoS, retry duplication, broken proxies).
  - Browsers cap HTTP/1.1 at **6 TCP sockets per `(scheme, host, port)` origin** -> mixing long-lived SSE/WS/long-poll with REST on HTTP/1.1 starves REST calls (**client self-DoS**).
  - Uncompressed HTTP/1.1 headers add 500–800 B + cookies per request; bloated cookies overflow IW10 and inject extra RTTs.
  - **Undo HTTP/1.1 hacks on HTTP/2–3:** Stop **domain sharding** (multiplies DNS+TCP+TLS handshakes and breaks HPACK/prioritization), avoid giant monolithic bundles (destroys cache granularity), and avoid Base64 data URIs (+33% byte expansion, non-cacheable).
- **HTTP/2 (RFC 9113) Wire Rules:**
  - **Binary framing:** 9-byte frame header (24-bit length; default `SETTINGS_MAX_FRAME_SIZE = 16,384 B` prevents frame-level HoL blocking). **Client-initiated stream IDs are ODD (`1, 3, 5, ...`); server-initiated are EVEN (`2, 4, 6, ...`)**; `0` = connection control. Lowercase headers + `:method`, `:scheme`, `:authority`, `:path` pseudo-headers.
  - **Header compression (HPACK, RFC 7541):** Static + dynamic tables + Huffman coding; mark `Authorization`/`Cookie` secrets `never-indexed` against compression side channels.
  - **Flow control & graceful drain:** Hop-by-hop `WINDOW_UPDATE` applies to `DATA` frames per-stream and per-connection. Emit **`GOAWAY(last_stream_id)`** during zero-downtime drains so clients safely retry unprocessed streams without races.
  - **Prioritization & Preload:** Use **RFC 9218** (`Priority: u=0..7, i`) + **`103 Early Hints` (RFC 8297)** (`Link: <...>; rel=preload`) — **do NOT use HTTP/2 Server Push** (deprecated/removed due to cache races) or deprecated `Upgrade: h2c` on public traffic.
- **HTTP/3 over QUIC (RFC 9000–9002, 9114):**
  - Single-TCP HTTP/2 still suffers **TCP-level HoL blocking** on lossy mobile links (> 1–2% packet loss stalls all multiplexed streams). HTTP/3 runs over UDP+QUIC (Initial packets padded `>= 1,200 B` + DPLPMTUD, pre-address-validation anti-amplification cap `<= 3x` bytes received) with **independent per-stream loss recovery**, **QPACK (RFC 9204)** header compression, **1-RTT integrated TLS 1.3**, and **Connection ID migration** across Wi-Fi <-> cellular IP transitions.
- **Reverse-Proxy L4/L7 Directives & Regional Pools:**
  - Isolate **L4 `stream`** (raw TCP/TLS passthrough, no HTTP inspection) from **L7 `http`** (routing, rate-limiting, header normalization, caching). Size **regional proxy pools** independently to contain global thundering-herd spillover.
  - Enable HTTP/2 via **`http2 on;`** (Nginx `1.25.1+`, replacing deprecated `listen ... http2;`), HTTP/3 QUIC via **`listen 443 quic reuseport;`** + **`Alt-Svc: h3=":443"; ma=86400`** + firewall **UDP/443**, and route gRPC over HTTP/2 TLS using **`grpc_pass` / `grpcs://`**.
- **Caching, Compression & Proxy Pools:**
  - **Pair freshness AND revalidation** on cacheable resources (`Cache-Control: max-age=...` + `ETag`) — omitting either causes ~18–20% redundant mobile HTTP transfers.
  - Compress text/JSON with **`br` (RFC 7932) / `zstd` (RFC 8878) / `gzip`**; resize and serve images as **AVIF/WebP** server-side (decoded RGBA bitmaps consume `width * height * 4` bytes RAM).
  - Upgrade HTTP/1.x -> HTTP/2 at the edge and maintain persistent upstream connection pools; never downgrade multiplexed traffic into per-request ephemeral upstream TCP sockets.

## 4. Wireless & Mobile Cellular Radio Physics
- **Shared Medium & Variable Performance (Wi-Fi & Cellular):**
  - Shannon capacity `C = BW * log2(1 + S/N)` degrades under near-far crowding, cell-breathing, and 2.4/5 GHz contention (2.4 GHz has only 3 non-overlapping channels: 1, 6, 11). Wi-Fi link-layer ARQ hides collisions from TCP loss counters, surfacing as **high arrival-time jitter**.
  - Treat mobile throughput/latency measurements as **transient (`< 1 s` validity)** — never cache bandwidth estimates across requests.
- **Cellular RRC State Machines & Energy Tails (4G LTE / 5G NR):**
  - Mobile radios draw `< 15 mW` idle vs. **`1,000–3,500 mW`** active (second only to screen). Promoting from `RRC_IDLE`/`RRC_INACTIVE` adds control-plane latency (10–100 ms on LTE/5G; 500–2,500 ms on legacy 3G) atop 30–100 ms core network transit.
  - Demotion is **inactivity-timer driven**: every isolated tiny request forces a multi-second high-power **energy tail** (a 60 s analytics beacon can be **0.2% of bytes and 46% of total app battery** — ~3% battery/hr per polling app!).
  - **Burst-then-idle discipline:** Coalesce telemetry/beacons onto active bursts, batch predictable fetches, add **jitter to periodic client syncs** (prevents top-of-hour mobile thundering herds), control sync cadences via **remote mobile config flags**, offload bulk syncs/uploads to unmetered Wi-Fi, decouple UI feedback from network RTTs, and support offline local queues + bounded backoff across handoffs.
- **PGW/UPF Decoupling & Carrier-Grade NAT (CGNAT):**
  - External TCP/UDP connections terminate at the carrier **PGW/UPF**, NOT the cell tower: radio sleep **does NOT drop open TCP/SSE/WS connections** (inbound packets trigger MME/AMF tracking-area paging -> extra first-packet jitter).
  - Carrier NAT idle timeouts are typically **5–30 minutes** — **never add sub-minute mobile keepalives** to "keep the radio awake"; fix short timeouts in your own LB/proxy first!
  - **CGNAT IP sharing & IP mobility:** Hundreds/thousands of handsets share one public IP (`100.64.0.0/10` behind carrier NAT), while one handset's IP changes across NAT pools and Wi-Fi <-> cellular handoffs -> **NEVER key authenticated API rate limits or session validation solely on client IP!**

## 5. Browser Real-Time & Cross-Origin Transports
- **`fetch()` / XHR & CORS Preflights:**
  - **Neither `fetch()` nor XHR enforces a default timeout** -> always attach `AbortSignal.timeout()` / `xhr.timeout` (and Ktor `HttpTimeout` server-side).
  - Non-simple CORS requests (`PUT`/`PATCH`/`DELETE`, `Authorization`, `Idempotency-Key`, `Content-Type: application/json`) pay an extra `OPTIONS` preflight RTT -> emit **`Access-Control-Max-Age`** (`600`–`7200` s) + `Vary: Origin, Access-Control-Request-Method, Access-Control-Request-Headers` with a strict static `Origin` allowlist (never `*` with credentials).
  - For chunked/resumable large uploads, never invent ad-hoc `POST` + `Content-Range` (exclusive/inclusive off-by-one bugs) -> use S3 Multipart Upload or **tus** / IETF Resumable Uploads.
  - **Polling vs. Long-Polling Math:** Polling at interval `T` incurs `T/2` average delay and constant idle ingress `N_clients * header_bytes / T` (10k clients × 850 B / 1 s = 60+ Mbps idle!). Long-polling cuts idle checks, but high event rates generate more full HTTP requests than batched polling -> coalesce low-priority events server-side.
- **Server-Sent Events (SSE — WHATWG):**
  - Unidirectional UTF-8 `text/event-stream` over HTTP with incremental parsing, `id:` / `Last-Event-ID` resume, and `retry: <ms>`.
  - **Mandate HTTP/2 or HTTP/3** for browser SSE (avoids HTTP/1.1 6-socket exhaustion); emit `X-Accel-Buffering: no`, `Cache-Control: no-cache, no-transform`, and flush per event.
  - Avoid compressing secret-bearing SSE streams (BREACH side-channel + proxy block-buffering stalls). Push lightweight notifications over SSE and fetch cacheable binary assets via HTTP `GET`. Use `fetch()` `ReadableStream` when custom `Authorization: Bearer` headers are required (`EventSource` cannot set custom headers).
- **WebSocket (RFC 6455, 7692, 8441, 9220):**
  - Bidirectional UTF-8 + binary framing (`2–10 B` server->client; `6–14 B` client->server including mandatory 4-byte client masking key against transparent-proxy cache poisoning).
  - **Mandatory security rules:** Always use **`wss://`**; **explicitly validate `Origin` server-side on upgrade and return `403` on mismatch** (**browsers IGNORE `Access-Control-Allow-Origin` on WebSocket upgrades** -> omitting server `Origin` checks enables Cross-Site WebSocket Hijacking!).
  - **Extensions & HoL blocking:** Prefer **RFC 8441** (WS over HTTP/2) / **RFC 9220** (HTTP/3); disable `permessage-deflate` (**RFC 7692**) or enforce `no_context_takeover` + tight window & decompressed-size caps (prevents ~100–300 KB/socket RAM blowup, zip bombs, CRIME/BREACH). Split large messages, monitor `bufferedAmount`/send queues, and offload cacheable blobs to HTTP `GET`.
  - **Proxy timeout trap:** Tune every proxy hop explicitly — Nginx `proxy_read_timeout`/`proxy_send_timeout` default to **60 s**; HAProxy `timeout client`/`server` cover only the Upgrade handshake while post-upgrade idle life requires **`timeout tunnel`**.
- **WebRTC (UDP + ICE + DTLS + SRTP / SCTP DataChannel — RFC 8825–8866):**
  - Use **Trickle ICE (RFC 8838)** over low-latency authenticated TLS signaling (`wss://`); authenticate peer self-signed DTLS certs via SDP **`a=fingerprint:sha-256`**; use **mDNS `.local` ICE candidates (RFC 8828)** to prevent local LAN IP leaks and issue **short-lived ephemeral HMAC TURN credentials** (never embed static TURN credentials in client JS; capacity-plan ~8% TURN fallback bandwidth).
  - **Unreliable message MTU law:** Over unreliable UDP/DataChannel (`maxRetransmits: 0`, mutually exclusive with `maxPacketLifeTime`), a message split across `K` packets under loss `p` delivers with probability `(1 - p)^K` (120 KB = 107 packets @ 1% loss -> **66% total message drop**!) -> keep unreliable messages **`<= 1,150 bytes`** (single packet inside 1,280 B IPv6 MTU minus ~130 B IP/UDP/DTLS/SCTP overhead) or enable bounded retransmits.
  - **Multiparty scaling:** Full mesh uses `N*(N-1)/2` connections (`N-1` uplinks/peer), saturating asymmetric links past ~4 peers -> deploy an **SFU** (simulcast/SVC) or **MCU**.

## 6. Failure Traces
| Temptation / Bug | Concrete Failure / Attack Trace | Sound Fix |
|---|---|---|
| Relying on `Access-Control-Allow-Origin` for WebSocket auth without checking `Origin` server-side | Browsers ignore CORS headers on WS upgrades and send ambient cookies -> malicious page hijacks session (**CSWSH**). | Validate `Origin` against an exact server-side allowlist in the WS upgrade handler (`403` on mismatch) or use non-ambient ticket auth. |
| Sending 15–60 s mobile analytics beacons or sub-minute keepalives over cellular | Every tiny packet triggers RRC promotion + multi-second high-power tail -> 0.2% bytes burns **46% of app battery**. | Batch/coalesce telemetry onto active bursts; fix short LB/proxy idle timeouts (60 s Nginx / missing HAProxy `timeout tunnel`) instead of pinging frequently. |
| Rate-limiting authenticated mobile APIs or pinning sessions strictly by client IP | Carrier CGNAT maps hundreds of users onto one IP (mass false `429`s) while handoffs change one user's IP (constant logouts). | Key authenticated rate limits and sessions by principal/session ID; use IP only for unauthenticated fallback. |
| Serving browser SSE/WS over HTTP/1.1 alongside REST on the same origin | 6-socket per-origin HTTP/1.1 cap fills across tabs/streams -> all subsequent REST API calls hang indefinitely (**self-DoS**). | Serve browser SSE over HTTP/2 or HTTP/3 and WebSockets over RFC 8441 / RFC 9220. |
| Shipping missing intermediate TLS certs, root-included chains, static 16 KB records, or unrotated STEKs | Missing intermediate causes blocking client AIA HTTP fetch; chain > IW10 adds an RTT; 16 KB record stalls TTFB across 8+ TCP segments; static STEK breaks PFS retroactively. | Serve compact ECDSA P-256 leaf + intermediate only (`<= IW10`), dynamic TLS record sizing (~1,400 B -> 16 KB), rotating STEKs + TLS 1.3 `psk_dhe_ke`. |
| Keeping HTTP/1.1 domain sharding, monolithic bundles, or HTTP/2 Server Push on HTTP/2–3 | Sharding multiplies DNS/TCP/TLS RTTs & breaks HPACK; Server Push races with browser cache and wastes bytes (removed in Chrome). | Consolidate onto 1 connection/origin, serve granular cacheable assets (`Cache-Control` + `ETag`), and use `103 Early Hints` + `preload`. |
| Fragmenting large messages over unreliable UDP/DataChannel (`maxRetransmits: 0`) | 120 KB splits into ~107 packets; at 1% loss, `(1-0.01)^107 ≈ 34%` delivery (66% dropped) or IP fragments blackhole at firewalls. | Cap unreliable UDP/DataChannel payloads at `<= 1,150–1,200 B` (single packet inside 1,280 B IPv6 MTU) or configure bounded retransmits. |
| Leaving `fetch()`/`XHR` with default infinite timeout or omitting `Access-Control-Max-Age` | Hung requests leak sockets/workers forever; every cross-origin `PATCH`/`PUT`/authenticated request pays an extra `OPTIONS` preflight RTT. | Set explicit `AbortSignal.timeout()` / `HttpTimeout`; cache CORS preflights with `Access-Control-Max-Age` + `Vary: Origin`. |
