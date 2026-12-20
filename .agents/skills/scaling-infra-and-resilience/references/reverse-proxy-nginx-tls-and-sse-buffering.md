# Reverse Proxy: NGINX, Envoy Gateway, TLS 1.3 & SSE/WS Buffering

Production reverse-proxy architecture, NGINX OSS vs. Plus vs. Envoy Gateway parity, Gateway API migration, `X-Forwarded-*`/HTTP/2 smuggling hygiene, TLS 1.3/ACME/H2/H3/gRPC, rate limiting, caching, and unbuffered SSE/WebSocket proxying.

## 1. Process Model, Config Hygiene & Graceful Reload/Shutdown
- **Master/worker architecture:** One `master` process (unprivileged on ports `>= 1024` in containers) + `worker` processes running as unprivileged `nginx`. **NGINX strips all OS environment variables except `TZ`** unless explicitly declared with `env`.
- **Layout & precedence:** Use flat `/etc/nginx/conf.d/*.conf` included from `/etc/nginx/nginx.conf` (upstream standard, cleaner in containers/GitOps than Debian-only `sites-enabled`/`sites-available`). `location` matches by prefix/exact/regex specificity, not top-to-bottom. `root` appends the full URI; `alias` replaces the matched `location` prefix.
- **Signals & container drain invariant:**
  - Always gate reloads and CI with **`nginx -t`** (and audit resolved config via `nginx -T`).
  - `nginx -s reload` (`SIGHUP`): zero-drop reload. `nginx -s reopen` (`SIGUSR1`): logrotate reopen. `nginx -s quit` (`SIGQUIT`): **graceful worker drain**. `nginx -s stop` (**`SIGTERM`/`SIGINT` default!**): immediate abort severing active requests!
  - **Dockerfile invariant:** Set **`STOPSIGNAL SIGQUIT`** and **`CMD ["nginx", "-g", "daemon off;"]`** so Kubernetes/Docker rolling updates drain cleanly.
- **2026 baselines:** NGINX OSS Stable `1.30.x` / Mainline `1.31.x` (`njs 1.0.3`, `debian:trixie-slim`); Plus `R37` LTS.
- **Kubernetes Ingress EOL override:** **`kubernetes/ingress-nginx` reached EOL and was archived in March 2026** (permanently unpatched). Standardize on **Kubernetes Gateway API `v1.4–v1.6`** (`HTTPRoute`, `TLSRoute`, `TCPRoute`, `UDPRoute`, `BackendTLSPolicy`, `ReferenceGrant`) using **Envoy Gateway**, **NGINX Gateway Fabric**, or north-south gateways (`Emissary-ingress`, vs. east-west Envoy sidecar / Istio Ambient `ztunnel` + L7 waypoints; prefer registry discovery `Consul`/`etcd`/K8s `EndpointSlice` over slow TTL-bound DNS->LB indirection).
- **Cloud LB sandwich:** Prefer **L4 NLB -> proxy ASG -> internal L4 NLB -> app ASG** over stacking L7 ALB in front of NGINX (avoids duplicate header/`PROXY` mutations and avoids `keepalived` VRRP, which fails in EC2/cloud VPCs lacking floating VIPs).

## 2. L7/L4 Proxying, Upstream Keepalive, DNS & Load Balancing
- **`http` (L7) vs. `stream` (L4):** Include `/etc/nginx/stream.conf.d/*.conf` at top level (never inside `http`). For multi-packet UDP (QUIC, DTLS, VPN, VoIP), use `listen <port> udp reuseport;` (Linux `>= 3.9`) and bound replies with `proxy_responses` (default unlimited until `proxy_timeout`).
- **LB algorithms:** `round_robin` (default, weighted), `least_conn` (HTTP & `stream`), **`least_time header|last_byte [inflight]` (OSS `1.31.0+`)**, `hash $var [consistent];` (ketama; keep trailing semicolon!), `random [two [method]]`, `ip_hash` (HTTP only — **skewed behind NAT/CGNAT**).
- **Session persistence & drain:** **`sticky cookie`**, **`route`**, and **`drain`** are **OSS `1.29.6+`**. `sticky learn ... sync` and REST `PATCH /api/9/http/upstreams/<name>/servers/<id>` remain Plus-only.
- **Health checks & slow start:** Passive HC (`max_fails=1 fail_timeout=10s`) is built-in OSS. Active `health_check` (`GET` only) and `slow_start` (incompatible with `hash`/`ip_hash`/`random`) remain Plus-only (see Envoy parity below).
- **Upstream keepalive (`1.29.7+` shift):**
  - `keepalive <N>` caches up to `N` **idle** connections **per worker** (`local` scopes per location/server on `1.29.7+`). Bound `N` so upstream workers are not starved.
  - **NGINX `1.29.7+` / `1.30.x`:** Default `proxy_http_version` is **`1.1`** with keepalive enabled automatically (and `proxy_http_version 2;` added).
  - **NGINX `< 1.29.7`:** MUST explicitly declare `proxy_http_version 1.1; proxy_set_header Connection "";` to override HTTP/1.0 `Connection: close` (otherwise churns TCP/TLS -> `TIME_WAIT` & `ip_local_port_range` exhaustion!).
  - Client side: `keepalive_timeout 75s;`, `keepalive_requests 1000;` (default since `1.19.7`). Each proxied connection consumes **2 FDs** — align `worker_rlimit_nofile`, `worker_connections`, `fs.file-max`, `net.core.somaxconn`, and `ip_local_port_range`.
- **Dynamic upstream DNS:** **OSS `1.27.3+`** natively supports `zone <name> <size>; resolver <dns-ip> valid=30s; server <fqdn> resolve;` inside `upstream` (pre-`1.27.3` resolved once at startup/reload). DNS SRV (`service=`) remains commercial — verify build before use.

## 3. NGINX OSS vs. Plus vs. Envoy Gateway Feature Matrix

| Capability | NGINX OSS (`1.30/1.31`) | NGINX Plus (`R37`) | Envoy Proxy / Gateway (Apache 2.0) |
|---|---|---|---|
| `least_time` LB / `sticky cookie` / `drain` | Yes (`1.31.0+` / `1.29.6+`) | Yes | Yes (peak EWMA, ring/maglev, drain mgr) |
| Dynamic upstream DNS | `resolve` (`1.27.3+`, no SRV) | `resolve` + SRV | Native strict/logical DNS & EDS/xDS |
| Active HC + `slow_start` + outlier | Passive only (`max_fails`) | Yes (`health_check` / `slow_start`) | Native active HC + outlier + `slow_start_config` |
| Cluster rate-limit / `keyval` sync | Local only (use Valkey GCRA) | `zone_sync` / `keyval_zone sync` | Global RLS gRPC + xDS dynamic state |
| Cache purge (`proxy_cache_purge`) | No (use hashed URLs / CDN) | Yes (`purger=on`) | External CDN / surrogate-key purge |
| JWT / OIDC / SAML / phase reorder | `auth_request` / `njs` | `auth_jwt` / `internal_redirect` / OIDC | Native `jwt_authn`, `ext_authz`, OAuth2 |
| WAF | **ModSecurity EOL Mar 2024** -> Coraza + CRS / cloud WAF | F5 App Protect WAF | Coraza Wasm/ext_proc or cloud WAF |
| H2/H3 Extended CONNECT WS | HTTP/1.1 Upgrade | HTTP/1.1 Upgrade | Native RFC 8441/9220 (`enable_connect_protocol`) |
| Metrics / Tracing | `stub_status` + exporter `1.5.x` (`--nginx.scrape-uri`) | `/api` + `--nginx.plus` | Native `/stats/prometheus` (no sidecar) + OTel |

## 4. `X-Forwarded-*`, Framing, HTTP/2 Smuggling & Proxy Trust Boundaries
- **Trusted real-IP extraction (`ngx_http_realip_module`):**
  - Set `set_real_ip_from <exact-trusted-lb-cidr>;` (**NEVER `0.0.0.0/0`** unless SG/firewall strictly limits ingress to LB IPs!), `real_ip_header X-Forwarded-For;` (or `proxy_protocol;`), and `real_ip_recursive on;`. Support standardized **RFC 7239 `Forwarded`** at API gateways.
  - Behind L4 TCP LB `PROXY` protocol, log `$realip_remote_addr` and `$proxy_protocol_server_addr`. Post-`realip`, chain proxies via `"$http_x_forwarded_for, $realip_remote_addr"`.
  - Pre-terminated TLS redirect (`$http_x_forwarded_proto = 'http'`) is safe **only** if the edge LB strips/overwrites client-supplied `X-Forwarded-Proto`.
- **Edge header stripping & mesh mTLS hygiene:**
  - Strip untrusted client-supplied **`X-Forwarded-Host`, `X-Original-URL`, `X-Rewrite-URL`, `ssl-client-*`, and `X-Forwarded-Client-Cert` (XFCC)** at the edge; test stripping explicitly AND block direct pod bypass via `NetworkPolicy`.
  - Note Istio XFCC multi-hop comma-append semantics and NGINX Ingress `upstream-vhost` Host rewrite requirements for mesh mTLS. Verify service mesh covers non-HTTP TCP/DB traffic.
- **HTTP/2 downgrade & E2E framing hygiene:** Prefer end-to-end HTTP/2 to upstreams; whenever downgrading to HTTP/1.1, strictly sanitize **`H2.CL` / `H2.TE` / CRLF** smuggling vectors. When proxies/brokers cannot be trusted, layer **E2E AEAD** over hop-by-hop TLS and assert exact outer-vs-inner HTTP method/header equality (`403` on mismatch) so WAF/ingress controls cannot be bypassed.
- **CDN, IMDSv2 & isolated upload origins:** Ensure CDNs honor `Cache-Control: no-store, private` and `Vary`. Enforce **AWS IMDSv2** (`HttpTokens=required`, `HttpPutResponseHopLimit=1`) on all proxy/app nodes to contain SSRF. Serve user-uploaded files strictly from an **isolated sandbox domain** with `Content-Disposition: attachment` and `X-Content-Type-Options: nosniff`.
- **Admin/internal endpoint lockdown:** Restrict `/stub_status`, `/api`, and `proxy_cache_purge` to `internal` or `allow <admin-cidr>; deny all;` + authentication.

## 5. Buffering, SSE, WebSocket & Reload Drain Recipes
- **Default buffering protects upstream workers:** Keep **`proxy_buffering on;`** globally (`proxy_buffer_size 4k|8k;`, `proxy_buffers 8 4k|8k;`, plural **`proxy_busy_buffers_size 8k|16k;`** — default 2 buffers). Slow clients otherwise pin Ktor threads/coroutines for entire transfers. **Critical coupling:** `proxy_buffering off;` disables **`proxy_next_upstream`** failover once response bytes begin streaming.
- **Access log buffering:** At high RPS on VMs, use `access_log <path> <fmt> buffer=32k flush=1m gzip=1;` (avoid blocking workers on disk). In containers, emit JSON straight to `/dev/stdout`.
- **Dedicated SSE (`text/event-stream`) location:**
  ```nginx
  location /events/ {
      proxy_pass http://app_backend;
      proxy_http_version 1.1;
      proxy_set_header Connection "";
      proxy_buffering off;
      proxy_cache off;
      gzip off;
      proxy_read_timeout 120s;   # strictly > 2x server heartbeat interval
      proxy_send_timeout 120s;
      # Upstream app also sets: X-Accel-Buffering: no
  }
  ```
- **Dedicated WebSocket (RFC 6455) location — NEVER hardcode `Connection: upgrade` globally:**
  ```nginx
  map $http_upgrade $connection_upgrade { default upgrade; '' close; }

  location /ws/ {
      proxy_pass http://app_backend;
      proxy_http_version 1.1;
      proxy_set_header Upgrade $http_upgrade;
      proxy_set_header Connection $connection_upgrade;
      proxy_buffering off;
      proxy_read_timeout 120s;   # HAProxy equivalent: distinct `timeout tunnel`
      proxy_send_timeout 120s;
  }
  ```
  *(For HTTP/2 & HTTP/3 WebSockets, prefer RFC 8441 / RFC 9220 Extended CONNECT via Envoy `enable_connect_protocol`.)*

## 6. Rate, Connection & Bandwidth Limiting + Caching
- **Status code & dry-run rollout:** Both `limit_conn_status` and `limit_req_status` **default to `503`** (masquerades as outage + triggers retries/pages!). **Override both to `429`** (RFC 6585). Stage limits with **`limit_req_dry_run on;` / `limit_conn_dry_run on;`** and inspect `$limit_req_status` (`PASSED`, `DELAYED`, `REJECTED`, `DELAYED_DRY_RUN`, `REJECTED_DRY_RUN`).
- **Keying & burst shaping:** Key on authenticated API key / `$jwt_claim_sub` / session ID where available (IP-only `$binary_remote_addr` punishes corporate/carrier NAT). Example: `limit_req zone=api burst=12 delay=9;` admits 9 burst immediately, paces 3, rejects past 12. Pair `limit_rate_after 10m; limit_rate 1m;` (per connection!) with `limit_conn` to bound aggregate egress.
- **JWT phase-order trap:** `limit_req` runs in **`PREACCESS` BEFORE `auth_jwt` (`ACCESS`)**! Putting both in one `location` lets forged JWTs allocate rate-limit bucket RAM. Reorder via `internal_redirect @rate_limited` (Plus) or Envoy filter order — **AND always keep an outer IP limit ahead of JWT verification** to cap signature-verification CPU.
- **API gateway errors & auth subrequests:** Use `proxy_intercept_errors on;` with JSON `error_page` (RFC 9457 `application/problem+json`), `limit_except` method allowlists, and `internal` targets. In `auth_request`, set **`proxy_pass_request_body off; proxy_set_header Content-Length ""; proxy_set_header X-Original-URI $request_uri;`** so multi-GB uploads are never copied to the auth service.
- **Cache isolation, stampede lock & stale serving:**
  - `proxy_cache_path /var/nginx/cache keys_zone=main:60m levels=1:2 inactive=3h max_size=20g min_free=500m;` (`levels=1:2` avoids flat-dir inode contention; `min_free` guards disk).
  - Default `proxy_cache_key` (`"$scheme$proxy_host$request_uri"`) **omits user identity** -> **never** cache personalized/authenticated routes without bypassing (`Cache-Control: private|no-store`, `proxy_cache_bypass`) or keying on verified user/tenant identity.
  - Defeat stampedes with **`proxy_cache_lock on;`** (`age 5s`, `timeout 5s`) + **`proxy_cache_use_stale error timeout invalid_header updating http_500 http_502 http_503 http_504 http_404 http_429;`** (*never* serve stale auth-denied `403` across changed authz state!).
  - **`slice 1m;`** (byte-range caching) aborts on `ETag` changes — use **solely on immutable media/artifacts**. Content-hashed static assets: `Cache-Control: public, max-age=31536000, immutable`.

## 7. TLS 1.3, ACME, HTTP/2, HTTP/3, gRPC, Headers & OTel Correlation
- **Client-side TLS & ciphers:** Concatenate **leaf above intermediate chain** in `ssl_certificate` (supports dual RSA + ECDSA certs). Explicitly declare `ssl_protocols TLSv1.2 TLSv1.3;` (RFC 8996 deprecates 1.0/1.1; disabled by default in NGINX `1.27.3+`). Use **Mozilla Server Side TLS v5.7 Intermediate** AEAD-only ciphers (`ECDHE` + `AES-GCM`/`ChaCha20-Poly1305`, `ssl_prefer_server_ciphers off;`, `ssl_ecdh_curve X25519:prime256v1:secp384r1;`) — never `HIGH:!aNULL:!MD5;`. Share session cache single-host via `ssl_session_cache shared:SSL:10m; ssl_session_timeout 10m;`.
- **ACME & OCSP shutdown:** Native **`ngx_http_acme_module`** (`1.29+` / Plus `R35+`) automates ACMEv2 issuance/renewal inline. **Let's Encrypt shut down OCSP responders on Aug 6, 2025** — disable `ssl_stapling` on Let's Encrypt certs (rely on short lifetimes + CRLs).
- **Upstream TLS verification invariant:** `proxy_pass https://...` and `grpcs://...` **do NOT verify upstream certs by default!** Always set **`proxy_ssl_verify on;`** (or `grpc_ssl_verify on;`), `proxy_ssl_verify_depth 2;`, `proxy_ssl_trusted_certificate <ca-bundle>;`, `proxy_ssl_protocols TLSv1.3;` (or `1.2 1.3`), plus mTLS/CRL as needed.
- **HTTP/2, HTTP/3 (QUIC) & gRPC:**
  - Use standalone **`http2 on;`** (`1.25.1+`, RFC 9113 — `listen ... http2` deprecated; `ssl on;` removed!).
  - HTTP/3 (RFC 9114): `listen 443 quic reuseport;` + `listen 443 ssl;`, open **UDP/443**, `ssl_protocols TLSv1.3;`, `add_header Alt-Svc 'h3=":$server_port"; ma=86400' always;`. **OpenSSL `3.5.1+`** enables native QUIC + 0-RTT (`ssl_early_data on;` — guard non-idempotent routes with **RFC 8470 `425 Too Early`**!).
  - gRPC: `grpc_pass grpc://...` / `grpcs://...` path-routed alongside HTTP on one H2 listener.
- **Security headers & inheritance trap:** Historically any child `location` `add_header` **erased all parent `add_header`s**! Enable **`add_header_inherit merge;`** (NGINX `1.29.3+`; older builds repeat `include` per `location`) and append **`always`** to: `Strict-Transport-Security "max-age=31536000; includeSubDomains"`, `X-Content-Type-Options: nosniff`, `Referrer-Policy: strict-origin-when-cross-origin`, `Content-Security-Policy`, `Permissions-Policy`, `X-Frame-Options: DENY`.
- **Fetch CORS:** **Reject `'*.example.com'`** (invalid per Fetch spec). Echo exact `map`-allowlisted `Origin`, add `Vary: Origin`, and append `always`.
- **Auth & signed links:** `auth_basic` requires HTTPS + SHA-512 (`openssl passwd -6`) or bcrypt (`htpasswd -B`) — never bare DES `openssl passwd` (8-char truncation) or MD5 `secure_link` (use HMAC-SHA256 / S3 presigned URLs).
- **Observability & correlation:** Propagate `$request_id` (`X-Request-ID`) and W3C `traceparent`/`tracestate` via **`ngx_otel_module.so`** (`otel_trace_context propagate;`), combining `split_clients "$otel_trace_id"` ratio sampling with a debug-header OR-gate for dynamic 100% session tracing. Log JSON (`log_format ... escape=json`) with `$request_time`, `$upstream_status`, `$upstream_response_time`, `$realip_remote_addr`, `$request_id`, `$limit_req_status`; use conditional logging (`if=$cond`) and `debug_connection <CIDR>;`.
