# TCP Connection Management, Retransmission, Flow, Congestion & Keepalive

## 1. Header, Options, Handshake & 11-State FSM (RFC 9293, 6528, 7323)
- **Byte Stream, Framing & 4-Tuple Demux:** TCP exposes a full-duplex **unstructured byte stream** (ZERO message boundaries, unlike datagrams) demultiplexed by `(src_ip, src_port, dst_ip, dst_port)`. Applications MUST frame explicitly using either fixed-width **network-byte-order (`htons`/`htonl`) length prefixes** (with a strict max-frame cap) or delimiters with **oversized-line discard** (prevent unbounded buffer OOM). Header = `20 B` min / `60 B` max (`40 B` option budget).
- **MSS & Key Options:**
  - `MSS` advertises max TCP payload bytes excluding TCP/IP headers (`1,460 B` IPv4 / `1,440 B` IPv6 on 1,500 B Ethernet; `536 B` IPv4 default if omitted). **TCP Timestamps (`TSopt`, 10 B + 2 B NOP = 12 B)** cut effective payload to `1,448 B` / `1,428 B` while enabling **RTTM** and **PAWS** (Protection Against Wrapped Sequence Numbers, RFC 7323) — essential on Gbps+ links where 32-bit sequence space wraps in seconds!
  - `WSCALE` (shift `0–14`, max ~1 GB window) and `SACK-Permitted` are negotiated **ONLY in SYN/SYN-ACK**.
- **ISN & Blind Spoofing Defense:** Generate ISNs via cryptographic keyed hash of 4-tuple + monotonic clock (**RFC 6528**) + randomize ephemeral ports (**RFC 6056**). Enforce **RFC 5961** exact-sequence/Challenge-ACK validation on `RST`/`SYN`/data segments to block blind off-path connection resets on large high-BDP windows.
- **State Machine & Close Semantics (4-Way Teardown & Operational Forensics):**
  - Graceful full close uses a **4-way `FIN`/`ACK` teardown** (half-close allows draining one direction via `shutdown(SHUT_WR)`).
  - **`TIME_WAIT` (`2*MSL`, hardcoded `60 s` on Linux!):** Entered ONLY by the side performing **active close** (sending the first `FIN`). Exists to (1) re-ACK a retransmitted final `FIN` if the final `ACK` is lost, and (2) let wandering old segments die before the exact 4-tuple is reincarnated. **CRITICAL Linux fact:** `net.ipv4.tcp_fin_timeout` does **NOT** change `TIME_WAIT` — it controls **`FIN_WAIT_2` orphan timeout**! **NEVER enable `net.ipv4.tcp_tw_recycle`** (removed in Linux 4.12; dropped SYNs from distinct clients sharing a NAT IP due to non-monotonic timestamps). Use persistent pools; use `tcp_tw_reuse = 2` only for loopback/outbound with timestamps enabled. Ignore `RST` in `TIME_WAIT` (**RFC 1337**, prevents TIME-WAIT Assassination).
  - **`CLOSE_WAIT` accumulation:** Means the remote peer sent `FIN` and **your local application leaked the socket without calling `close()`** — not a network bug!
  - **`FIN_WAIT_2`:** Active closer received ACK for its `FIN` and awaits peer's `FIN` (bounded on full close by `net.ipv4.tcp_fin_timeout`, default 60 s). Use `shutdown(SHUT_WR)` only for intentional half-close.
  - **Abortive Close (`SO_LINGER {1, 0}`):** Immediately discards unsent kernel send-buffer bytes and emits `RST` -> **never use on orderly HTTP/RPC closes** (truncates in-flight responses!).
- **Server Listeners, `SO_REUSEADDR` & Dual Listen Queues:**
  - Always set **`SO_REUSEADDR`** on server listeners so restarts bind immediately even while old connections sit in `TIME_WAIT` (and use `SO_REUSEPORT` deliberately when sharding accept queues across worker threads).
  - **Two separate kernel queues:** (1) **SYN queue** (`net.ipv4.tcp_max_syn_backlog` — half-open `SYN_RCVD`), and (2) **Accept queue** (`min(listen(backlog), net.core.somaxconn)` — completed `ESTABLISHED` awaiting `accept()`; Linux 5.4+ raised default `somaxconn` from `128` to `4,096`).
  - **Silent overflow cliff & `RST`-before-`accept()` race:** On Linux, `net.ipv4.tcp_abort_on_overflow = 0` (default) causes accept-queue overflow to **silently drop final ACKs/SYNs** instead of sending `RST` — clients think `connect()` succeeded or stall through exponential SYN retries (`1s + 2s + 4s + 8s...`, default `tcp_syn_retries = 6` -> `127 s`). Size `somaxconn` + app `listen()` backlog >= peak burst, enable **SYN cookies** (`net.ipv4.tcp_syncookies = 1`, RFC 4987 — modern Linux encodes `WSCALE`/`SACK`/`ECN` in timestamps), and monitor `ListenOverflows`/`ListenDrops`. If a peer sends `RST` while sitting in the accept queue, `accept()` may return **`ECONNABORTED`** (or block on Linux) — always treat transient accept aborts as recoverable and keep the accept loop running.

## 2. RTT Estimation, RTO, SACK, RACK-TLP & Spurious Timeouts (RFC 6298, 2018, 2883, 8985)
- **Jacobson/Karels RTO Estimator (RFC 6298):**
  - On first RTT sample `M`: `srtt = M`, `rttvar = M / 2`.
  - On subsequent samples: `Err = M - srtt`; `srtt += (1/8) * Err`; `rttvar += (1/4) * (|Err| - rttvar)`.
  - `RTO = max(srtt + max(G, 4 * rttvar), RTO_min)` (`RTO_min = 1 s` RFC / **`200 ms`** Linux `TCP_RTO_MIN`; initial RTO = **`1 s`**; `RTO_max = 60–120 s`). Linux maintains `mdev_max` over the last RTT so sudden downward RTT drops do not inflate `RTO`.
- **Karn's Algorithm & Retransmission Ambiguity:** Without `TSopt`, never sample RTT from a retransmitted segment (cannot tell whether ACK is for original or retry), and keep the exponentially backed-off RTO (`2x` per retry) until an un-retransmitted segment is ACKed. With `TSopt` (RFC 7323), `TSecr` disambiguates transmissions.
- **Blackhole Hang (`tcp_retries2 = 15`) & `TCP_USER_TIMEOUT` (RFC 5482):**
  - Default Linux retries unacknowledged data on an established connection `15` times with exponential backoff -> **13 to 30 minutes** before returning `ETIMEDOUT`! Always configure **`TCP_USER_TIMEOUT`** (e.g., `10–30 s` matching app SLA) plus explicit application read/write deadlines.
- **Loss Recovery Evolution (NewReno -> SACK -> RACK-TLP):**
  - **SACK (RFC 2018):** Up to `4` SACK blocks (`3` when paired with 12-byte `TSopt`, since `8n + 2 <= 40 - 12`). SACK blocks are **advisory** (receiver may renege -> sender may free retransmit buffers ONLY when cumulative `ACK` advances!).
  - **RACK-TLP (RFC 8985 — Modern Linux/QUIC Default):** Replaces rigid `dupthresh = 3` dup-ACK counting with **time-based loss detection** (tolerates ECMP/wireless packet reordering without spurious fast retransmits!) plus **Tail Loss Probe (TLP)** (probes the final packet of a short burst after `~2 * RTT`, converting 200+ ms RTO stalls on short RPC/API tails into 1-RTT fast recovery!).
  - **Spurious RTO Detection & Undo:** Cellular handoffs or transient delay spikes trigger false RTOs -> detect via **D-SACK (RFC 2883)**, **F-RTO (RFC 5682)**, or **Eifel (RFC 3522/4015)** and restore pre-RTO `cwnd`/`ssthresh` (unless ECN-CE was marked).
- **Datacenter TCP Incast:** Many-to-one synchronized fan-in overflows shallow ToR switch buffers -> synchronized tail drops force `200 ms` `TCP_RTO_MIN` stalls collapsing goodput 10x–100x. Mitigate via staggered fan-in, `ip route ... rto_min` tuning (datacenter-only, NEVER public WAN!), and ECN / **DCTCP (RFC 8257)**.

## 3. Flow Control, Nagle + Delayed ACK, Zero Window Persist & SWS (RFC 813, 896, 6093)
- **Sliding Window:** `usable_window = SND.UNA + SND.WND - SND.NXT`. Receivers MUST NOT shrink the right window edge (`RCV.NXT + RCV.WND`).
- **Nagle + Delayed ACK Latency Deadlock (CRITICAL API/RPC Trap):**
  - **Delayed ACKs** (RFC 1122/5681) wait for every 2nd full-size segment or timer expiry (**`40 ms`** Linux, **`200 ms`** Windows, `500 ms` RFC max) to piggyback ACKs.
  - **Nagle's Algorithm (RFC 896)** forbids sending a second sub-MSS segment while unacknowledged data is in flight.
  - **Deadlock:** Write-write-read patterns (e.g., separate HTTP headers + body `write()` calls where both are `< MSS`, or small RPC framing) stall for **`40–200 ms` on every request** waiting for the peer's Delayed ACK timer!
  - **Fix:** Set **`TCP_NODELAY = 1`** on interactive/HTTP/RPC sockets AND coalesce logical frames in user space (buffered writes / `writev()`). For bulk static file/header+body transfers, pair **`TCP_CORK`** (mutually exclusive with `TCP_NODELAY` while corked; uncork on final chunk) with zero-copy **`sendfile()`**.
- **Zero Window & Infinite Persist Timer DoS:**
  - When a slow/stalled receiver advertises `rwnd = 0`, the sender starts an exponential **Persist Timer** sending 1-byte **Window Probes** (breaks deadlock if the subsequent pure-ACK Window Update is lost).
  - **CRITICAL DoS hazard:** Standard TCP **NEVER gives up sending Window Probes** — a malicious or hung zero-window client pins server sockets and kernel send buffers **forever**! Enforce **`TCP_USER_TIMEOUT` (RFC 5482)** + application write deadlines + slow-reader eviction!
- **Silly Window Syndrome (SWS, RFC 813/1122):**
  - Receiver avoids SWS by withholding tiny window increases until `min(RCV.MSS, rcv_buf / 2)` is free (overridden ONLY to avoid shrinking the right edge). Sender avoids SWS by transmitting only when: full `SMSS` available, `>= max_rwnd / 2` available, or all queued data fits with no unacked data / `TCP_NODELAY`.
- **Buffer Auto-Tuning & Urgent Pointer Ban:**
  - Leave OS buffer auto-tuning (`net.ipv4.tcp_rmem`, `net.ipv4.tcp_wmem`) active — manually calling `setsockopt(SO_SNDBUF`/`SO_RCVBUF)` disables kernel auto-tuning and cripples high-BDP transfers!
  - **NEVER use TCP `URG` / `MSG_OOB` / `POLLPRI` (RFC 6093):** Not true out-of-band (inline), single pointer overwrites prior urgent marks, and RFC 793 vs. 1122 off-by-one ambiguity broke interoperability -> open a separate control stream/connection instead.

## 4. Congestion Control, Bufferbloat, ECN & Keepalive (RFC 5681, 6928, 6937, 8290, 9438)
- **Classic Mechanics & Math:**
  - Conservation of packets + ACK self-clocking; `in_flight <= min(awnd, cwnd)` (window-limited ceiling: **`throughput <= min(rwnd, cwnd) / RTT`**).
  - **Slow Start:** Start at `IW = 10 * SMSS` (**RFC 6928**), grow `cwnd` by `min(bytes_acked, SMSS)` per good ACK (using **Appropriate Byte Counting, RFC 3465**, defeating **ACK division** attacks where a malicious receiver splits ACKs to accelerate sender!). On loss: `ssthresh = max(flight / 2, 2 * SMSS)`.
  - **Congestion Avoidance (AIMD):** `cwnd += SMSS * SMSS / cwnd` per good ACK (~`+1 SMSS/RTT`). Simplified Reno steady-state throughput: `T ≈ 1.2 * SMSS / (RTT * sqrt(p))` — proves classic loss-based TCP suffers **severe RTT unfairness** (short-RTT flows starve long-RTT flows) and requires unrealistically tiny loss (`< 10^-8`) on 10 Gbps WANs.
- **Modern Congestion & Recovery Stack:**
  - **PRR (RFC 6937):** Smoothly paces recovery transmissions instead of Reno's half-RTT stall + burst.
  - **Idle Behavior:** Disable legacy Slow-Start Restart on persistent API pools (`net.ipv4.tcp_slow_start_after_idle = 0`) or apply **New CWV (RFC 7661)** for bursty app-limited streams.
  - **CUBIC (RFC 9438, Linux default):** Time-based cubic growth `W(t) = C * (t - K)^3 + W_max` (`C = 0.4`, **`beta_cubic = 0.7`** -> `30%` reduction `cwnd = 0.7 * W_max`, `K = cbrt(0.3 * W_max / 0.4)`). Time-based `t` improves RTT fairness and high-BDP recovery.
  - **BBR (`bbr` + `fq` pacing qdisc):** Models bottleneck bandwidth and minimum RTT instead of filling router buffers until drop -> eliminates **bufferbloat** queuing delays (multi-second residential uplink stalls) and shines on wireless/high-BDP edge links.
  - **AQM, ECN & L4S:** Deploy **CoDel / FQ-CoDel (RFC 8290)** over hard-to-tune RED. **ECN (RFC 3168)** marks IP `CE` -> receiver echoes `ECE` until sender reduces `cwnd` and sets `CWR` (at most once per RTT); **L4S (RFC 9330–9332)** uses `ECT(1)` for sub-ms scalable congestion feedback (ECN Nonce RFC 3540 is deprecated per RFC 8311).
- **TCP Keepalive vs. Application Heartbeats (RFC 1122):**
  - Off by default; OS defaults (`7,200 s` idle + `9 x 75 s` = **`2 h 11 m`** Linux; `7,200 s + 10 x 1 s` Windows) detect dead peers hours too late and fail to keep 5–30 min NAT bindings alive.
  - Probes use `SEQ = SND.UNA - 1` (zero/1 garbage byte), are **unauthenticated** (can be spoofed to keep server state pinned, and leak idle timers for OS fingerprinting), and aggressive probes kill healthy connections across brief route flaps or drain mobile batteries.
  - **Rule:** Prefer **authenticated application-layer heartbeats + `TCP_USER_TIMEOUT` + explicit request/idle timeouts**; use tuned TCP keepalive only when NAT pinhole preservation on long-lived idle pools (e.g., DB/broker links) is explicitly needed — never sub-minute on mobile clients.

## 5. Failure Traces
| Temptation / Bug | Concrete Failure / Attack Trace | Sound Fix |
|---|---|---|
| Tuning `net.ipv4.tcp_fin_timeout` to reduce `TIME_WAIT`, or enabling `tcp_tw_recycle` | `tcp_fin_timeout` only alters `FIN_WAIT_2` (`TIME_WAIT` is hardcoded `60 s` on Linux); `tcp_tw_recycle` (removed in Linux 4.12) drops SYNs from distinct users sharing a NAT IP. | Reuse persistent connection pools, widen `ip_local_port_range`, set `SO_REUSEADDR` on servers, and never enable `tcp_tw_recycle`. |
| Leaving Nagle enabled on HTTP/RPC sockets doing separate header + body `write()`s | Sender holds sub-MSS 2nd write awaiting ACK; receiver delays ACK `40–200 ms` awaiting 2nd full segment -> every request hits a **40–200 ms latency cliff**. | Set `TCP_NODELAY = 1` and coalesce logical frames via buffered writes or `writev()`. |
| Omitting `TCP_USER_TIMEOUT` and write deadlines on streaming/API servers | Blackholed peer hangs established writes `13–30 min` (`tcp_retries2 = 15`); malicious/stalled `rwnd = 0` peer triggers infinite Persist Timer probes pinning sockets/RAM forever. | Set **`TCP_USER_TIMEOUT` (RFC 5482)** + app read/write/idle deadlines + slow-reader eviction. |
| Leaving undersized `listen()` backlog / `somaxconn` on bursty ingress | Accept queue overflows -> Linux (`tcp_abort_on_overflow = 0`) silently drops ACKs/SYNs -> clients stall `1s + 2s + 4s...` or hang post-connect. | Set `net.core.somaxconn >= 4096`, match app `listen()` backlog & `tcp_max_syn_backlog`, enable SYN cookies, and alert on `ListenOverflows`/`ListenDrops`. |
| Ignoring growing `CLOSE_WAIT` count in `ss -tan` | Local code fails to close sockets after peer `FIN` -> FDs exhaust and server stops accepting new connections (`EMFILE`). | Audit socket/stream lifecycle (`use {}` / `finally` close) on every error/cancel path and alert on `CLOSE_WAIT` growth. |
| Manually hardcoding small `SO_SNDBUF`/`SO_RCVBUF` or setting `SO_LINGER {1, 0}` | Fixed buffers disable kernel BDP auto-tuning (collapsing WAN throughput); `SO_LINGER {1, 0}` discards queued response bytes and sends `RST` to clients. | Keep kernel `tcp_rmem`/`tcp_wmem` auto-tuning active and close orderly via `FIN` (`shutdown(SHUT_WR)` + drain). |
