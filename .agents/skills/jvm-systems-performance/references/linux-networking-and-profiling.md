# Linux Networking, Event Loops, Reverse Proxy & Profiling

TCP/transport tuning, BDP, RACK-TLP, CUBIC/BBR, Incast, JVM DNS TTL, zero-copy TLS tradeoffs, `epoll`/`io_uring`, NGINX edge tuning, eBPF/`perf`/Ftrace, flame graphs, and continuous JFR + `async-profiler` profiling.

## 1. Network Latency Taxonomy, Link Utilization & Multi-Queue NICs

- **Decompose Network Latency Before Tuning Sysctls:** Separate (1) DNS (timeouts add tens of seconds), (2) ICMP RTT (may be de-prioritized by routers), (3) TCP handshake (`SYN -> SYN-ACK`; drops add `>=1 s`), (4) TTFB (`accept()` + scheduling + app think time), (5) inter-stack/IRQ delay (`SO_TIMESTAMP`/`SO_TIMESTAMPNS`/`SO_TIMESTAMPING`).
- **Direction-Aware Utilization:** Full-duplex TX and RX are independent. `Util = dir_bytes_with_headers / min(negotiated_link_bw, cloud_bw_cap)`. Never compute utilization from `pps` alone (frames span `54–9,054+ B`, headers `>=54 B`). On standard Ethernet, sustained utilization `>40%` signals congestion risk (`1 Gbps = 125 MB/s`).
- **MTU, Jumbo Frames & Bus Limits:** Stay at MTU `1,500 B` (MSS `1,448 B` w/ timestamps) unless **every** hop passes MTU `9,000` **and** ICMP type 3 code 4 ("fragmentation needed" — firewalls dropping it silently black-hole transfers while pings pass). GSO/TSO (`64 KiB` super-packets) narrows the jumbo advantage. Audit PCIe lane/gen caps (dual 10 GbE saturates PCIe Gen 2 x4 at 16 Gbps).
- **Softirq Scaling:** Single-core RX IRQ pegs `%soft` on CPU 0 and drops frames in ring buffers while other cores idle. Enable **RSS** (NIC multi-queue), **RPS/RFS/aRFS** (SW hash + last-CPU cache affinity), **XPS** (TX steering), `irqbalance`, **NAPI** polling, and tune `netdev_max_backlog` (`5000–10000` on 10G). Use `SO_BUSY_POLL` only for ultra-low-latency CPU-budgeted hosts.

## 2. TCP Tuning, BDP, Loss Recovery, Congestion Control & Incast

- **`TCP_NODELAY` (mandatory for RPC/HTTP/SSE):** Disables Nagle's algorithm, preventing `40–200 ms` Nagle + Delayed ACK deadlocks on small write-write-read flows (Linux `TCP_DELACK_MIN=40 ms`, `MAX=200 ms`; RFC 1122 cap `500 ms`). Batch explicit frames with `writev()` or `TCP_CORK` (always uncork; auto-flushes at `200 ms`).
- **Bandwidth-Delay Product (BDP) & Auto-Tuning:** `BDP = Bandwidth × RTT`. Even a `1 Gbps × 1 ms` LAN yields **`122.1 KiB`** (`> 64 KiB` unscaled TCP window) — verify RFC 7323 window scaling and leave OS buffer auto-tuning (`net.ipv4.tcp_rmem`, `tcp_wmem`, `tcp_moderate_rcvbuf=1`) active. **Never hardcode small `SO_SNDBUF`/`SO_RCVBUF`**, which disables Linux auto-tuning and caps throughput.
- **Dual Backlogs & Port Exhaustion:**
  - Incomplete **SYN backlog** (`net.ipv4.tcp_max_syn_backlog=4096–8192`; SYN cookies under flood) vs. established **listen backlog** (`min(listen(), net.core.somaxconn)` — raise `somaxconn` to `1024–4096`). Track `tcpsynbl.bt`, `nstat` `TCPSynRetrans`, `TcpExtListenOverflows`, `TcpExtListenDrops`.
  - Ephemeral ports: `>65,535` short connections/60 s to one `(dst_ip, dst_port)` exhaust 16-bit source ports/`TIME_WAIT` 4-tuples. Pool/keep-alive first; widen `ip_local_port_range="10240 65535"`; set `tcp_tw_reuse=1` (outbound only). **Drop `net.ipv4.tcp_tw_recycle` (removed Linux 4.12; broke NAT).**
- **Loss Recovery & Congestion Control (RFC baselines):**
  - **RACK-TLP (RFC 8985):** Time-based reordering-resilient recovery replacing fixed `dupthresh=3` and dropped **`tcp_fack` (removed Linux 4.15)**; pair with **PRR (RFC 6937)** and **`IW10` (RFC 6928)**, `tcp_sack=1`, `tcp_slow_start_after_idle=0`.
  - **CUBIC (RFC 9438, `β_cubic = 0.7`, `C = 0.4`):** Loss-based default on general WAN/LAN.
  - **BBR + `fq`:** Pacing-based CC resisting bufferbloat and random loss. Mainline Linux ships **BBRv1** (BBRv3 is out-of-tree / `draft-ietf-ccwg-bbr`). **Requires `net.core.default_qdisc = fq`** (systemd v217+ defaults `fq_codel`, not `fq`!).
  - **Bufferbloat & Queues:** `fq_codel`/`fq`, **TSQ**, **BQL** (`limit_min`/`limit_max`), and **EDT** (Linux 4.20+) prevent over-buffered switch/NIC queues.
  - **TCP Incast (fan-in bursts):** Simultaneous replies overflow shallow switch buffers -> tail drops -> **`TCP_RTO_MIN = 200 ms`** stalls (`HZ/5` vs. RFC 6298 `1 s`). Mitigate via staggered responses, bounded fan-out, per-route `ip route ... rto_min` (with measured justification), or **DCTCP (RFC 8257)** with ECN (`tcp_ecn=2` passive default, `tcp_ecn_fallback=1`).
- **QUIC / HTTP/3 & TLS Framing:** QUIC (RFC 9000/9001/9002), HTTP/3 (RFC 9114), QPACK (RFC 9204), TLS 1.3 (RFC 8446). Modern software TLS costs `<1%` CPU, **but** default OpenSSL per-connection buffers (`~50 KB` vs. `~5 KB` tuned) inflate high-concurrency RAM. Dynamic TLS record sizing (`~1,400 B` during slow-start -> `16 KB` bulk) prevents stalling TTFB across 8+ segments.
- **JVM DNS TTL & HTTP Client Pools:**
  - Pin **`networkaddress.cache.ttl=30`** (or align with authoritative RRset TTL; check `networkaddress.cache.negative.ttl` vs. RFC 2308) and configure HTTP pool **`maxLifeTime`** so JVMs do not route forever to dead failover IPs.
  - Reuse singleton thread-safe HTTP clients (JDK 21 `HttpClient` is `AutoCloseable`). `HttpURLConnection` `http.maxConnections=5` caches idle sockets only (bursts create transient sockets, **no throttling**); JDK 11+ `jdk.httpclient.connectionPoolSize=0` (unbounded, per-client) applies to HTTP/1.1 keep-alive, whereas **HTTP/2 (RFC 9113)** multiplexes concurrent streams over 1 TCP connection per origin. JDK 13+ uses `NioSocketImpl`.

## 3. Zero-Copy, Event Loops (`epoll` / `io_uring`) & NGINX Edge Tuning

- **`sendfile(2)` Zero-Copy vs. TLS Tradeoff:** Append-only logs and static files stream from OS page cache directly to NIC via `sendfile(2)`, bypassing JVM heap/GC completely. **Caveat:** user-space TLS (without kTLS) and broker message-format down-conversion (`v2->v1`) **disable zero-copy**, adding `~20–30%` CPU overhead.
- **`MSG_ZEROCOPY` (Linux 4.14+):** Async DMA after `send()` returns — **never overwrite or free user buffer until socket error queue reports completion**.
- **Localhost Bypass:** Co-located pooler<->DB hops over **Unix domain sockets (`AF_UNIX`)** deliver `~60%` higher tiny-query TPS than TCP loopback (`127.0.0.1`). BPF `sockops`/`sk_msg` (e.g., Cilium) shortcuts TCP/IP on loopback after handshake; eBPF `kube-proxy` replaces `O(N)` `iptables` traversal on large K8s Service counts.
- **`epoll(2)` vs. `io_uring` (Netty / Ktor):**
  - `poll`/`select` are `O(N)` (`select` crashes stack at `FD_SETSIZE=1024`); `epoll` is `O(ready)`. Set `O_NONBLOCK` on **every** FD including listeners under LT. Under `EPOLLET`, drain to `EAGAIN` with bounded byte/iteration quanta so noisy peers cannot starve siblings; always **`EPOLL_CTL_DEL` before `close(fd)`** (OFD-bound phantom events); use `EPOLLRDHUP` + `eventfd(0, EFD_NONBLOCK | EFD_CLOEXEC)` wakeup.
  - Stock Ktor `3.6.3` `ktor-server-netty` (Netty `4.2.22`) checks `KQueue` → `Epoll` → `Nio` (**no stock `io_uring` dependency/wiring** — requires custom `configureBootstrap`); Ktor CIO uses Java NIO (`EPollSelectorImpl`, LT + `eventfd`). When enabling Netty 4.2 `io_uring` directly, probe `/proc/sys/kernel/io_uring_disabled` (`0` enabled / `1` `CAP_SYS_ADMIN` / `2` disabled — hardened Linux 6.6+ containers often set `2` -> `EPERM`) and seccomp allowlists, falling back to `epoll`.
- **NGINX Reverse-Proxy Checklist:**
  - **Upstream keepalive:** HTTP/1.1 + `keepalive N` per worker (`keepalive_requests 1000` client-side; `local` binding as appropriate) to eliminate TCP/TLS handshake churn and ephemeral-port exhaustion.
  - **`proxy_buffering on` (default HTTP routes):** absorbs slow mobile/WAN reads so Ktor coroutines and workers release immediately. Use **dedicated `proxy_buffering off` routes** strictly for SSE/WS streaming (`X-Accel-Buffering: no` — auto-emitted by Ktor `Route.sse`, omitted by direct `SSEServerContent`).
  - **Stampede defense:** `proxy_cache_lock on` + `proxy_cache_use_stale updating` collapses concurrent origin misses into one fill.
  - **OS limits aligned:** `worker_rlimit_nofile` <= `fs.file-max`, `somaxconn`, `ip_local_port_range`, `listen backlog`.

## 4. Observability Cost Ladder, eBPF, `perf` & Ftrace

- **Instrumentation Cost Hierarchy (cheapest first; verify across `>=2` independent tools):**
  1. **Fixed counters** (`/proc`, `/sys`, `AF_NETLINK` via `ss`/`ip`/`nstat`): near-zero cost (except `/proc/<PID>/smaps` page walks and `top`/`htop` scanning thousands of PIDs).
  2. **Timed sampling** (`perf`, `bpftrace` `profile`): sample at **non-harmonic odd rates (`49 Hz` or `99 Hz`)** — **never `100 Hz`** (lockstep phase aliasing with periodic timers skews stacks).
  3. **Static kernel tracepoints / raw tracepoints** (`BPF_RAW_TRACEPOINT`, Linux 4.17+, ~20% faster): disabled = 5-byte `nop`; safe `<10k events/s`, measurable `>100k events/s`.
  4. **Dynamic kernel probes** (`kprobe`/`kretprobe`, `fentry`/`fexit` + BTF, `fprobe`/`kprobe_multi` Linux 5.18+): unstable kernel ABI; measure rate for 1 s first (`<100k/s`). Note `__vfs_read` removed Linux 5.10 (use `vfs_read`/`ksys_read`).
  5. **User probes / USDT** (`uprobe`/`uretprobe`, Linux 6.11+ x86_64 `uretprobe(2)` syscall): kernel trap per hit — **never attach unfiltered to `malloc` / `pthread_mutex` in prod** (`>=2×` slowdown).
  6. **`strace(1)` / `ptrace(2)`:** stops target twice per syscall (`73×–100×+` slowdown!) — **banned on busy prod**. Use `perf trace` or `syscount`/`bpftrace`.
- **eBPF / libbpf CO-RE / `bpftrace` Rules:**
  - Use BTF + CO-RE daemons (`libbpf-tools`) for prod; prototype in `bpftrace`. Grant **`CAP_BPF` + `CAP_PERFMON`** (Linux 5.8+) instead of full root. Note glibc 2.34 merged `libpthread` into **`libc.so.6`**.
  - Key modern helpers: `bpf_d_path()` (Linux 5.10), `bpf_get_branch_snapshot()` LBR (Linux 5.16), eBPF `.eh_frame`/DWARF unwinders (Parca, OTel eBPF profiler).
  - **`bpftrace` correctness guards:** use `@x = count()` (per-CPU lock-free), **never `@x++`** (racy global map); guard `kretprobe` latency with `/@start[tid]/` + `delete(@start[tid])`; **cast signed returns `/(int32)retval > 0/`** (`retval` is `uint64`, so `-EAGAIN` passes `>0`!); avoid live `print(@m)` during load (use `END` auto-print); stay inside `BPFTRACE_MAX_PROBES`.
  - **High-ROI toolkit:** `biolatency -FmQ`, `biosnoop -Q`, `offcputime -m 1 -M 900000`, `runqlen` (cheaper than `runqlat`), `cachestat -T 1`, `drsnoop`, `syscount -P`, `tcplife`, `tcpretrans -l`, `tcpsynbl.bt`, `nicstat -z 1`, `ss -tiepm`, `nstat -s`.
- **`perf` & Ftrace (`tracefs` at `/sys/kernel/tracing`, perms `0700`):**
  - Always `perf stat` (count cheaply) before `perf record -F 49|99 -a -g` (`cycles:ppp -> :pp -> :p -> cycles -> cpu-clock` PEBS/IBS). Check buffer drops via `perf report -D | tail -20`.
  - Stack unwinders: FP (requires `-fno-omit-frame-pointer` + JVM **`-XX:+PreserveFramePointer`**), `--call-graph dwarf` (heavy), `--call-graph lbr` (HW branch stack).
  - **Ftrace rules:** populate `set_ftrace_filter` (`<1,000 calls/s` — empty filter triggers `__fentry__` storm!); check `hist` triggers `Dropped: 0` (raise `:size=` or `.log2`); use `synthetic_events` (Linux 4.17+) for in-kernel cross-event deltas; **never leave `hwlat` enabled in prod** (spins with IRQs disabled). Use `trace-cmd` + KernelShark 2.0 for multi-stream capture.

## 5. Flame Graphs, Continuous JVM Profiling & Blind Spots

- **Reading Flame Graphs & FlameScope:**
  - Y-axis = stack depth (root bottom, on-CPU leaf top); X-axis = **alphabetical population (NOT time** unless `--flamechart`); width = sample count **including children** (call count unknown).
  - Scan top-down (wide leaf plateaus = self-time hot spots), bottom-up (avoidable ancestry like `execve`/regex compile), and `--reverse` / `--inverted` icicle (merges scattered cross-cutting costs like locks/logging).
  - **FlameScope** pairs subsecond-offset heat maps with selected-window flame graphs (`100 ms` stall = `0.3%` of a `30 s` graph, but **`10%`** of one `1 s` slice).
- **Continuous JVM Profiling (JFR + `async-profiler` 4.x):**
  - **Pre-Profiling Gate:** Run CPU execution profiling **only** when (1) CPU `~100% us` **and** (2) GC logs confirm STW pauses are quiet; otherwise you blame cold code while GC/I/O causes the SLA miss.
  - **JFR (free OpenJDK 11+, no commercial flags):** circular ring buffer (`default` `<1%`, `20 ms`; `profile` `~2%`, `10 ms`); templates live at `$JAVA_HOME/lib/jfr`. Proactive fixed-window or reactive incident `JFR.dump`. **Event Streaming (JEP 349, JDK 14+)** exposes live `jdk.jfr.consumer`. **JDK 25:** **Cooperative Sampling (JEP 518)**, **Method Timing & Tracing (JEP 520)**, experimental Linux **CPU-Time Profiling (JEP 509)**.
  - **`async-profiler` 4.x (`asprof`):** interrupts via `SIGPROF` (`AsyncGetCallTrace`, internal HotSpot entry — **zero safepoint bias**!). Defaults `--cstack vm` (VMStructs; no frame pointer needed), exports HTML or `.jfr` (`jfrconv`), runs on Linux x64/arm64 + macOS: `-e cpu`, `-e wall` (off-CPU/blocking), `-e alloc` (TLAB-driven, prod-safe), `-e nativemem` (native leaks).
  - **Continuous + Span Correlation:** Keep continuous low-overhead profiling (`1–10 ms` sampling; `1 ms` is often overkill) symbolized with exact matching binary/source + debug symbols, and **link profiles to OTel trace spans** (tracing = bird's-eye topology, profiling = CPU/alloc microscope).
  - **Missing Symbols/Stacks on `perf`:** JIT code needs `/tmp/perf-<PID>.map` (`perf-map-agent`/`jmaps` immediately post-record to curb symbol churn) + `-XX:+PreserveFramePointer` (up to `~3%` CPU cost).
- **Tool Blind Spots & Pre-Hook Blindness:**
  - **Autoinstrumentation pre-hook blindness:** OTel/HTTP spans start *after* framework routing/middleware hooks — e.g., per-request `regexp.Compile` burning `17%` CPU inside a router is **100% invisible to distributed tracing** and immediately visible in continuous CPU profiles.
  - Debuggers miss timing/concurrency races; profilers miss logic bugs; metrics hide what lacks a label/bucket; low-rate samplers miss short stalls. Never treat absence of evidence from one blind tool as proof.

## 6. Failure Traces

| Temptation / Bug | Failure Trace | Sound Fix |
|---|---|---|
| **Omitting `TCP_NODELAY` or hardcoding small `SO_RCVBUF`** | Nagle waits for Delayed ACK (`40–200 ms`) on every RPC; hardcoded `32 KiB` buffer disables auto-tuning below `122 KiB` LAN BDP -> throughput collapses. | Enable `TCP_NODELAY`, coalesce via `writev`/`TCP_CORK`, leave `tcp_rmem`/`tcp_wmem` auto-tuning active. |
| **Enabling BBR while keeping systemd `fq_codel`** | BBR pacing relies on `fq` qdisc; under `fq_codel` or missing pacing, bursts stall and lose BBR bandwidth gain. | Set `net.core.default_qdisc = fq` when enabling `tcp_congestion_control = bbr`. |
| **Default JVM DNS cache / stale `tcp_tw_recycle`** | JVM caches DNS forever after failover routing traffic to dead IPs; `tcp_tw_recycle` drops NAT clients (removed 4.12). | Set `networkaddress.cache.ttl=30` + HTTP pool `maxLifeTime`; use pooling + `tcp_tw_reuse=1` (outbound). |
| **Enabling TLS expecting Kafka `sendfile` zero-copy** | User-space TLS decrypts/encrypts in JVM heap/native buffer (plus `v2->v1` down-conversion) -> zero-copy gone, `20–30%` CPU spike. | Budget CPU for TLS or evaluate kTLS; align producer/consumer record format versions. |
| **Running `io_uring` blindly in hardened K8s** | `/proc/sys/kernel/io_uring_disabled=2` or seccomp blocks `io_uring_enter` -> Netty startup failure / `EPERM`. | Probe `io_uring_disabled` + seccomp at boot and fall back cleanly to `EpollEventLoop`. |
| **`proxy_buffering off` globally on NGINX** | Slow mobile clients hold Ktor backend coroutines/sockets open for tens of seconds -> pool exhaustion under burst. | Keep `proxy_buffering on` globally; disable only on dedicated SSE/WS streaming routes. |
| **`100 Hz` profiling, `strace` on prod, or empty `set_ftrace_filter`** | `100 Hz` aliases timers; `strace` slows syscalls `73×+`; empty filter instruments every kernel fn (`__fentry__` storm). | Sample at `49/99 Hz`, use `syscount`/`perf trace`, always populate `set_ftrace_filter` (`<1k/s`). |
| **`bpftrace` unsigned `retval` / `@x++` / missing `/@start[tid]/`** | `-EAGAIN` wraps to `uint64` max passing `>0`; `@x++` loses counts; mid-flight `kretprobe` records `nsecs - 0` into `hist()`. | Cast `/(int32)retval > 0/`, use `@x = count()`, guard `/@start[tid]/` + `delete(@start[tid])`. |
| **CPU profiling while GC-bound or trusting spans alone** | GC steals cores skewing CPU profile onto cold code; router pre-hook regex compile burns `17%` CPU invisible to OTel spans. | Gate CPU profiling on `~100% us` + quiet GC logs; pair OTel traces with continuous `asprof`/JFR. |

## 7. Binary Pass/Fail Gates

- [ ] Network USE (errors, retransmits, listen overflows, link speed/PCIe caps) and phase isolation (DNS/handshake/TTFB/retrans) completed before sysctl tuning.
- [ ] `TCP_NODELAY=1`, OS `tcp_rmem`/`tcp_wmem` auto-tuning, `somaxconn >= 1024`, `fq` for BBR, and zero removed sysctls (`tcp_tw_recycle`, `tcp_fack`) verified.
- [ ] JVM `networkaddress.cache.ttl` aligned with DNS RRset/failover + HTTP client singleton & `maxLifeTime` configured; MTU `1,500` unless full path + ICMP `3/4` verified.
- [ ] Netty `io_uring` probes `/proc/sys/kernel/io_uring_disabled` with `epoll` fallback; NGINX keeps `proxy_buffering on` except dedicated SSE/WS routes, `keepalive N` + `proxy_cache_lock`.
- [ ] Profiling samples at `49 Hz` or `99 Hz`, never runs `strace`/`hwlat`/unfiltered `uprobes` on hot prod, confirms `perf report -D` / Ftrace `Dropped: 0`, and obeys `bpftrace` `(int32)retval` + `@x = count()` guards.
- [ ] Continuous JFR / `asprof` runs symbolized and correlated with OTel spans; CPU profiling gated on `~100% us` + quiet GC logs.
