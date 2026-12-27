# Network, Real-Time SSE & Valkey Ops Checklist (Category B — Segment 2)

This checklist covers infrastructure, reverse-proxy, TLS, OS kernel, Valkey, and monitoring controls that live outside the application repository (`mozgokofa`) and pair with the Segment 2 application hardening.

## 1. Edge Load Balancer & Reverse Proxy (Nginx / Envoy / HAProxy / Cloud LB)

- **HTTP/2 & HTTP/3 (QUIC) for Browser SSE:** Terminate TLS 1.3 with ALPN `h2` (and `h3` where supported) so browsers multiplex SSE streams over a single connection instead of exhausting the HTTP/1.1 6-connection-per-origin limit.
- **SSE Idle / Read Timeouts:** Configure route-specific read/idle timeouts **`>= 120–300 s`** (never the 60 s default) on:
  - `GET /api/v1/vehicle-tracking/live`
  - `GET /api/v1/vehicle-tracking/pings/live`
  - `GET /api/v1/sync/live`
- **Live-map writes:** The application cancels a live-map stream when writing a frame stalls for 5 seconds. This is separate from the proxy idle timeout. A locally withdrawn position cannot enter the server response buffer after withdrawal; bytes already handed off cannot be recalled.
- **Disable Buffering & Compression on `text/event-stream`:**
  - Honor `X-Accel-Buffering: no` (emitted by `SseConventions.kt`) and explicitly set `proxy_buffering off` on SSE locations.
  - Disable `gzip` / `brotli` on `text/event-stream` to prevent block-buffering stalls and BREACH compression side-channels.
- **Graceful Rolling Drain:** Fail `/readyz` / health checks before sending `SIGTERM`, emit HTTP/2 `GOAWAY`, and match LB drain timeout and container `stop_grace_period` / `terminationGracePeriodSeconds` (`>= 40 s`) to Ktor's `shutdownGracePeriod` (`10 s`) and `shutdownTimeout` (`35 s`).

## 2. TLS 1.3, Certificates & DNS

- **Compact ECDSA Chains:** Serve ECDSA P-256 leaf + intermediate only (`<= 14 KB` / IW10); omit the root certificate.
- **Session Tickets & 0-RTT:** Rotate STEKs every 1–24 h (`psk_dhe_ke`); unsafe HTTP methods carrying `Early-Data: 1` (TLS 1.3 0-RTT) are rejected by `EarlyDataGuardPlugin` with `425 TOO_EARLY`.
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
- **Cluster-Wide SSE Leases & Live-Map Privacy:** When `REDIS_URL` is configured, `RateLimitConfig.kt` also wires `RedisSseConnectionLeaseStore` so `SseConnectionLimiter` enforces per-user (`6`) and global (`10,000`) SSE stream caps (`429 TOO_MANY_SSE_CONNECTIONS`) cluster-wide across instances rather than per-JVM only. Buyer live-map streams (`VehicleLocationResponseDto`) emit rotating `LiveVehicleAliasCodec` aliases and coarsened coordinates/timestamps rather than raw `vehicleId`/exact GPS.

## 5. Telemetry Outbox & Fan-Out Monitoring Alerts

- **Outbox Dead-Letter (`failed_at IS NOT NULL`):** Alert immediately when `mozgobolt.vehicle_tracking.telemetry.history.outbox.points.failed` increments; maintain a runbook to inspect, replay, or purge permanently failed rows in `vehicle_location_history_outbox`.
- **Dual-Domain Lag Gauges:** Alert on sustained elevation of:
  - `mozgobolt.vehicle_tracking.history.outbox.processing.lag.seconds` (writer/DB stall)
  - `mozgobolt.vehicle_tracking.history.outbox.event.time.lag.seconds` (end-to-end telemetry freshness / mobile backlog)
- **Relay Drops & Partition Health:** Alert on sustained `mozgobolt.vehicle_tracking.relay.publish.dropped` increases and verify scheduled ISO-week partition pre-provisioning (`VehicleLocationRetentionPurger`) stays ahead of live writes.

## 6. Application Timeout, SSE Header & Client-Identity Pairing

- **SSE `Cache-Control` and buffering:** Every `GET .../live` SSE route uses the shared `sseWithConventions` helper so
  it owns exactly one `Cache-Control: no-store, private, no-cache, no-transform` value (the default API denial
  composed with SSE no-cache/no-transform), set before the response is sent. Non-SSE responses keep exactly
  `no-store, private`. Do not add another `Cache-Control` at the proxy, keep `X-Accel-Buffering: no` single-valued,
  and keep the proxy read/idle timeouts and buffering settings from section 1.
- **Ktor Netty response write timeout:** `ktor.deployment.responseWriteTimeoutSeconds` is explicitly `10` and can be
  overridden with `NETTY_RESPONSE_WRITE_TIMEOUT_SECONDS`. `requestReadTimeoutSeconds` is deliberately not set globally
  because it would terminate idle SSE streams. Ktor 3.6.1 applies `WriteTimeoutHandler` to HTTP/1.1 pipelines, not
  HTTP/2-ALPN, so edge/LB timeouts remain required for HTTP/2. Coordinate any change with the SSE-safe proxy idle
  settings in section 1.
- **Valkey / Redis (Lettuce) timeouts:** `RedisMessageRelay` uses a 5 s connect timeout and a 5 s command timeout,
  waits up to 10 s for a Pub/Sub subscription acknowledgement (`awaitSubscription`), and enables TCP keepalive with
  30 s idle, 10 s interval, and 3 probes. `TCP_USER_TIMEOUT` is 30 s only when the native epoll/io_uring transport is
  available; the NIO fallback leaves it disabled. Keep host/NAT idle timers above these keepalive and command bounds.
  Valkey Pub/Sub remains volatile; reconnect plus the state reconciler remain the recovery path.
- **ClamAV timeout:** `app.clamAv.timeoutMs` binds from `CLAMAV_TIMEOUT_MS`, defaults to `5000`, and must be in
  `1..2147483647` (`Int.MAX_VALUE`; invalid values fail startup validation before the socket-timeout cast). The value
  bounds the ClamAV socket connect/read timeout and the overall Resilience4j scan deadline/cancellation; timeouts still
  fail closed to `Unavailable`. Ensure proxy/NAT idle timeouts do not close a scan earlier than this configured bound.
- **Client identity, proxying and CGNAT (RFC 7239 `Forwarded` & `X-Forwarded-*`):** `ForwardedHeadersConfig.kt` supports both standardized **RFC 7239 `Forwarded`** (`for=`, `proto=`, `host=`) and legacy `X-Forwarded-For` / `X-Forwarded-Proto`. When `Forwarded` is present, the parser walks its `for=` entries right-to-left against `app.security.trustedProxies` and **fails closed** (does not fall back to `X-Forwarded-For` if `Forwarded` is malformed or untrusted, preventing header-disagreement spoofing). Trusted forwarded addresses are canonicalized before matching and before storing the forwarded client origin: IPv4-mapped IPv6 (`::ffff:a.b.c.d`, including expanded forms) becomes native canonical IPv4. Mapped trusted CIDRs such as `::ffff:10.0.0.0/104` canonicalize to IPv4 `/8` (raw prefixes `96..128` subtract 96; mapped prefixes below `/96` are ignored; exact mapped entries become `/32`). Non-mapped IPv6 and hostname matching/extraction keep their existing behavior, and the right-to-left trusted-chain walk ignores left-side spoofing. Configure your edge proxy to strip untrusted client `Forwarded` / `X-Forwarded-*` headers and emit a single canonical `Forwarded: for=...;proto=https` (or `X-Forwarded-For`/`X-Forwarded-Proto`) hop; DPoP `htu` validation (`DpopRequestSupport.kt`) relies on the resolved `proto` and `Host` matching the public origin.
- **Rate-limit identity under CGNAT:** Keys are type-prefixed (`ip:` / `user:`). The global limit (150/min) and
  `AUTH_LIMIT` (5/min) remain per canonical source IP. `API_LIMIT` (60/min) and `UPLOAD_LIMIT` (10/min) key by
  authenticated user ID when a JWT principal exists and fall back to the canonical source IP only when unauthenticated.
  Source-IP keys canonicalize all IP literals, so compressed and expanded spellings of one native IPv6 address share a
  bucket, as do IPv4-mapped IPv6 and its dotted IPv4 form.
  Authenticated users behind the same CGNAT address therefore do not consume each other's API/upload budget, while
  global and unauthenticated limits are still shared per public IP. Do not treat source IP as authenticated identity;
  only a trusted, right-to-left sanitized XFF chain is honored.
- **CORS & Opt-In Cookie Transport:** `CorsConfig.kt` sets `allowCredentials = true` strictly for explicit `CORS_ALLOWED_HOSTS` entries (never `anyHost()`) and allows `X-Auth-Transport`. Web/Wasm-JS clients opting into `X-Auth-Transport: cookie` receive `__Host-refresh_token` (`Secure; HttpOnly; SameSite=Strict; Path=/`), and cookie-authenticated `POST /api/v1/auth/refresh` fails closed (`403 CSRF_REJECTED`) unless `Origin`/`Sec-Fetch-Site` validates against the allowlist.

## 7. Segment 5 — Outbox, Sync & Background Worker Operations

- **At-least-once, never exactly-once:** `user_email_outbox`, `sync_hint_outbox`, `vehicle_location_history_outbox`, and `media_deletion_outbox` deliver asynchronously after the business transaction commits.
  A crash after the external effect but before the acknowledgement can repeat email/history/S3-delete work;
  sync `changed` hints are advisory and clients reconcile with the authoritative `GET /api/v1/sync`
  cursor. Do not add a second client-side retry loop on top of an outbox worker (see ADR 0005
  amendment); outbox workers own full-jitter retries, and sync-hint push uses the single-attempt
  `sendPushOnce` path.
- **Terminal-failure alerting (quarantine):** Alert on any row with `failed_at IS NOT NULL` in
  `user_email_outbox`, `sync_hint_outbox`, `vehicle_location_history_outbox`, or `media_deletion_outbox`, and on the
  `mozgobolt.vehicle_tracking.telemetry.history.outbox.points.failed` counter. Email rows are
  quarantined after 12 transient attempts (or immediately on permanent provider failure); sync
  hints after 8 attempts; media deletion rows after 10 attempts (`MEDIA_DELETION_OUTBOX_MAX_ATTEMPTS`);
  history rows keep their permanent-row quarantine and automatic retry for
  missing partitions. Inspect, fix the cause, and only then replay/purge by the documented
  retention runbook — terminal rows are excluded from claiming and lag.
- **Due backlog and lease expiry:** Watch the bounded `(next_attempt_at, id)` partial indexes for
  sustained pending age; the history worker already exposes processing-time and event-time lag
  gauges. Lease deadlines use PostgreSQL `clock_timestamp()`, so keep DB hosts NTP-synchronized and
  do not compare `lease_until` with application-host clocks. `lease_until <= now` makes a stuck
  claim reclaimable; a `last_failure_type` that keeps growing with the same `attempt_count`
  usually means a provider/config problem rather than a missing worker.
- **Multi-instance safety:** All four outbox workers (`user_email_outbox`, `sync_hint_outbox`, `vehicle_location_history_outbox`, and `media_deletion_outbox`) claim with `FOR UPDATE SKIP LOCKED` inside
  one transaction; any number of Ktor instances may run them. The stale-session reaper now also
  selects with `SKIP LOCKED`, drains at most 20 × 100 assignments per tick and relies on the
  conditional `ended_at IS NULL` update as its CAS. Retention purgers (`UserSecurityDataRetentionPurger`, `IdempotencyRetentionPurger`, `VehicleLocationRetentionPurger` + `user_location_erasure_queue`, `SyncEventRetentionPurger`, `ProximityNotificationRetentionPurger`, and `SecurityAuditLogRetentionPurger`) remain idempotent set-based
  deletes/partition maintenance and run on every instance by design — overlapping cron work is expected and safe; do
  not add leader-election infrastructure without measured contention.
- **LISTEN/NOTIFY is only a wake-up:** `SyncHintOutboxWorker` also polls every 5 s and SSE
  subscribers re-read the durable cursor. `PostgresNotifyListener` needs the direct PostgreSQL
  connection (`effectiveDirectUrl`, `LISTEN` on a session); a transaction-pooling PgBouncer URL
  would drop the subscription — keep it off the pooler and let reconnects rebuild it. Never point
  `GET /api/v1/sync` at a lagging read replica: cursor progress assumes primary commit order and
  the per-user advisory lock held through commit.
