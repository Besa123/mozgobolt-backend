# Network, Real-Time SSE & Valkey Ops Checklist (Category B — Segment 2)

This checklist covers infrastructure, reverse-proxy, TLS, OS kernel, Valkey, and monitoring controls that live outside the application repository (`mozgokofa`) and pair with the Segment 2 application hardening.

## 1. Edge Load Balancer & Reverse Proxy (Nginx / Envoy / HAProxy / Cloud LB)

- **HTTP/2 & HTTP/3 (QUIC) for Browser SSE:** Terminate TLS 1.3 with ALPN `h2` (and `h3` where supported) so browsers multiplex SSE streams over a single connection instead of exhausting the HTTP/1.1 6-connection-per-origin limit.
- **SSE Idle / Read Timeouts:** Configure route-specific read/idle timeouts **`>= 120–300 s`** (never the 60 s default) on:
  - `GET /api/v1/vehicle-tracking/live`
  - `GET /api/v1/vehicle-tracking/pings/live`
  - `GET /api/v1/sync/live`
- **Disable Buffering & Compression on `text/event-stream`:**
  - Honor `X-Accel-Buffering: no` (emitted by `SseConventions.kt`) and explicitly set `proxy_buffering off` on SSE locations.
  - Disable `gzip` / `brotli` on `text/event-stream` to prevent block-buffering stalls and BREACH compression side-channels.
- **Graceful Rolling Drain:** Fail `/readyz` / health checks before sending `SIGTERM`, emit HTTP/2 `GOAWAY`, and match LB drain timeout to Ktor's `shutdownGracePeriod` (`15 s`) and `shutdownTimeout` (`25 s`).

## 2. TLS 1.3, Certificates & DNS

- **Compact ECDSA Chains:** Serve ECDSA P-256 leaf + intermediate only (`<= 14 KB` / IW10); omit the root certificate.
- **Session Tickets & 0-RTT:** Rotate STEKs every 1–24 h (`psk_dhe_ke`); reject TLS 1.3 0-RTT early data (`425 Too Early`) on non-idempotent routes.
- **DNS:** Cap EDNS0 UDP payload at `1,232 B`, keep **TCP/53** open, use ECDSA/Ed25519 DNSSEC with `NSEC3` `iterations = 0`, and keep `SOA.MINIMUM` low (`60–300 s`). Application JVMs set `-Dnetworkaddress.cache.ttl=30` and `-Dnetworkaddress.cache.negative.ttl=10` in `Dockerfile`.

## 3. Linux Kernel, Firewall & Overlay MTU

- **Path MTU Discovery:** Permit **ICMPv4 Type 3 Code 4** (Fragmentation Needed) and **ICMPv6 Type 2** (Packet Too Big) + RFC 4890 NDP end-to-end; clamp TCP MSS on VPC/overlay tunnels (`VXLAN`/`WireGuard`).
- **TCP Sysctls on Edge & App Hosts:**
  - `net.core.somaxconn >= 4096`
  - `net.ipv4.tcp_syncookies = 1`
  - `net.ipv4.tcp_slow_start_after_idle = 0`
  - `net.ipv4.tcp_congestion_control = bbr` with `net.core.default_qdisc = fq`
  - Keep RACK-TLP enabled (`net.ipv4.tcp_recovery = 1`).

## 4. Valkey / Redis Pub/Sub Operations

- **Ephemeral Sizing:** Treat Valkey Pub/Sub nodes as **CPU/NIC-bound**, not RAM-bound. Disable RDB/AOF on pure ephemeral relay nodes (or size `>= 2x` RAM for fork CoW) and avoid aggressive daily autoscaling.
- **Volatility & Reconciliation:** Valkey Pub/Sub is a volatile delivery layer; `VehicleLocationStateReconciler` (30 s with deterministic per-host jitter) heals missed events from PostgreSQL after any Valkey reconnect.
- **Cluster Scale Path:** If scaling from standalone Valkey to a multi-node Valkey 7+ Cluster, migrate `RedisMessageRelay` from classic `PUBLISH`/`SUBSCRIBE` to Sharded Pub/Sub (`SPUBLISH`/`SSUBSCRIBE`) partitioned by H3 cell or vehicle shard to avoid `O(N_nodes)` cluster-bus amplification.

## 5. Telemetry Outbox & Fan-Out Monitoring Alerts

- **Outbox Dead-Letter (`failed_at IS NOT NULL`):** Alert immediately when `mozgobolt.vehicle_tracking.telemetry.history.outbox.points.failed` increments; maintain a runbook to inspect, replay, or purge permanently failed rows in `vehicle_location_history_outbox`.
- **Dual-Domain Lag Gauges:** Alert on sustained elevation of:
  - `mozgobolt.vehicle_tracking.history.outbox.processing.lag.seconds` (writer/DB stall)
  - `mozgobolt.vehicle_tracking.history.outbox.event.time.lag.seconds` (end-to-end telemetry freshness / mobile backlog)
- **Relay Drops & Partition Health:** Alert on sustained `mozgobolt.vehicle_tracking.relay.publish.dropped` increases and verify scheduled ISO-week partition pre-provisioning (`VehicleLocationRetentionPurger`) stays ahead of live writes.
