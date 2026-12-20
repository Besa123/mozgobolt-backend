---
name: scaling-infra-and-resilience
description: >-
  Design, implement, and audit runtime infra, scaling, load balancing, resilience, containers,
  reverse proxies, K8s probes/drain/cron, rollouts, DR, and FinOps on Kotlin/JVM, Ktor, Exposed,
  PostgreSQL, Valkey/Redis, S3, SSE, and Docker/Linux. Use for timeouts, breakers, bulkheads,
  CoDel, GCRA, adaptive concurrency, metastable failures, epoll/signals, cgroups/seccomp,
  Nginx/Envoy, preStop/SIGTERM, shuffle sharding, or chaos. Not for JWT/KMS (backend-security),
  PG MVCC/SQL (postgres-internals-and-ops), or OTel/SLOs (observability-and-sre).
---

# Runtime Infrastructure, Scaling, Resilience & Chaos: Agent Execution Spec

Principal discipline for keeping a multi-instance Kotlin/JVM backend alive, isolated, fast-failing, cost-bounded, and safely deployable under hostile traffic and partial failures. Anchored to Ktor, Exposed, PostgreSQL 18, Valkey/Redis, S3, SSE, and Docker/Kubernetes/Linux.

## Activate When
- **Failure modes:** integration hangs, cascades, metastable failures, blocked threads, dogpiles, unbounded queries, PG lock/`work_mem`/WAL bombs, ReDoS/HashDoS, or `Zero-Window`/`CLOSE_WAIT`.
- **Resilience, LB & overload:** timeouts, breakers, bulkheads, kill switches, fail-fast (`429`/`503`), deterministic subsetting, WRR/ORCA, adaptive throttling, CoDel/LIFO, GCRA, Gradient2, retry budgets, Governors.
- **Linux, containers & proxies:** signals/PID 1/`execve`/caps/`accept4`/`epoll`/`io_uring`, namespaces/cgroups v2/rootless/gVisor/Kata/Firecracker/seccomp/PSA/SLSA v1.2/eBPF, NGINX vs. Envoy, Gateway API, `X-Forwarded-*`, TLS 1.3, SSE/WS.
- **K8s, rollouts, DR & FinOps:** native sidecars, probes, `preStop`+`SIGTERM` drain, leases/fencing, cron, Expand/Contract, Trickle-then-Batch, static stability, shuffle sharding, backups, VPC/NAT/DNS, FinOps, chaos.

Siblings: `backend-security`/`threat-modeling-and-assurance` (crypto, AuthN/AuthZ, SDR), `postgres-internals-and-ops`/`postgres-sql-and-query-craft` (MVCC, WAL, SQL), `network-and-transport-protocols` (wire/TLS/QUIC), `api-and-protocol-design` (REST/OpenAPI), `observability-and-sre` (OTel, SLOs, postmortems), `backend-verification-and-delivery` (test/CI/SBOM), `distributed-correctness` (consensus/isolation), `event-streaming-and-kafka` (Streams/EOS).

## Tie-Breaker Order (Apply Strictly on Conflict)
1. **Security & integrity > backward compatibility.** Reject injection/smuggling/SSRF/auth bypasses immediately; never fail open on security checks.
2. **Containment & fast failure > slow best-effort.** Shed (`503`/`429`), trip breakers, or drop stale work before pinning callers into a metastable cascade.
3. **Restoration > root-cause investigation.** Stabilize via traffic drop, kill switch, or rollback while preserving logs/dumps/captures.
4. **Mixed-version transition & static stability > steady-state simplicity.** Stay valid while `v1`/`v2` coexist; survive AZ/control-plane loss without dynamic launches.
5. **Empirical production invariants > QA pass status.** Verify breaking points, recovery hysteresis, cache-off survival, skewed ratios, longevity, and chaos.

## Pre-Work Algorithm
### Mode A: Designing / Implementing
1. Map dependencies, queues, shared resources, blast radius, fan-in, and reliability ceilings (`∏ SLO`).
2. Add barriers: connect/read/write/pool/cancel timeouts, lock-free breaker (`4xx` excluded), 3-tier bulkhead, single-layer Full-Jitter retries (`<= 3`, `<= 10%`), kill switch.
3. Bound accumulators & queues (SQL `LIMIT`, queue `<= 50%` pool + CoDel/LIFO, Caffeine + jittered TTL/`XFetch`, GCRA, purges, cardinality/log caps).
4. Separate `/livez`, `/readyz` (real worker path, boots `false`), `/startupProbe` from authenticated internal diag; wire `preStop.sleep` + `SIGTERM` drain.
5. Validate static stability (`Z - 1`, shuffle sharding), non-root OCI digest supply chain, Expand/Contract or Trickle-then-Batch, VPC endpoints, 3-layer backups.

### Mode B: Auditing / Reviewing
1. Hunt untimed I/O, `withTimeout` over JDBC, dynamic PG pools, locks across I/O, multi-layer retries, fallback storms, `404`-on-outage GC traps.
2. Check loops: client throttling, error-as-`>100%`-CPU LB feedback, FIFO stale queues, cold capacity caches, global `proxy_buffering off`, `limit_req_status 503`, JWT phase order.
3. Check runtime: PID 1 `SIGTERM`, `STOPSIGNAL SIGQUIT`, `RLIMIT_CORE=0`, `RLIMIT_AS=infinity`, soft `LimitNOFILE=1024`, `proxy_ssl_verify`, `0.0.0.0/0` real-IP, `ENV` secrets, `ingress-nginx` EOL, `RUN rm` leaks.
4. Check rollout/DR/FinOps: premature `NOT NULL`/FKs, missing `CONCURRENTLY` FK indexes, `:00` crons, `ConfigMap` queues, wall-clock leases, NAT-routed S3, missing byte anomaly alerts, chaos prereqs.

## Binary Gates (Must Pass)
- [ ] **Bounded I/O & cleanup:** Finite timeouts; `.use {}`; fixed HikariCP + `keepaliveTime` + `socketTimeout` + PG `statement_timeout`/`lock_timeout`; non-blocking pre-auth limits.
- [ ] **Breakers, bulkheads & retries:** Lock-free breakers (`4xx` excluded); 3-tier bulkheads + admin pool; Full Jitter, `<= 3` attempts, `<= 10%` budget; canary-tested degraded modes.
- [ ] **Overload & queues:** `>= 3` replicas, consistent-hash VIPs, deterministic subsetting, WRR/ORCA, throttling (`K=2`/`1.1`), 4 criticality tiers, CoDel/LIFO, Gradient2, GCRA.
- [ ] **Probes, drain & cron:** Separate `/livez`/`/readyz`/`/startupProbe`; `preStop.sleep` + `SIGTERM` (`NGINX`: `SIGQUIT`); PDB + spread; 2-point journal cron + hash jitter; fencing tokens.
- [ ] **Linux & containers:** Non-root dedicated UID, `hostUsers: false`, `--cap-drop=all`, `no-new-privileges`, `readOnlyRootFilesystem` + `recursiveReadOnly`, cgroups v2, `seccomp`, PSA `restricted`, SLSA v1.2/SBOM/VEX/CEL, default-deny `NetworkPolicy`, eBPF, `LimitCORE=0`, monotonic clocks, `getrandom(2)`.
- [ ] **Reverse proxy:** Gateway API (no `ingress-nginx` EOL); `proxy_ssl_verify on`; exact `set_real_ip_from`; strip `X-Forwarded-*`/XFCC; `429` limits; `add_header_inherit merge`; exact CORS; unbuffered SSE/WS; cache key + lock.
- [ ] **Rollout & DR:** 5/6-phase Expand/Contract (`CONCURRENTLY`, `NOT VALID`), Trickle-then-Batch, SHA assets, mixed-version CRUD tests; static stability (`Z - 1`), shuffle sharding, `MASVN`/KRL `<= 50%`, 3-layer WORM backups + restore drills.
- [ ] **VPC, FinOps & chaos:** VPC Gateway/PrivateLink endpoints, `>= 2` DNS + independent status page, log/cardinality/spend caps + anomaly alerts; fault-injection harness, hysteresis & cache-off tests, 5 chaos prereqs + abort word.

## Hard NEVER Guards
- **NEVER** ship infinite timeouts, `withTimeout`-only JDBC, dynamic PG pools, locks across I/O, or `kill -9` on one PG backend.
- **NEVER** retry at multiple layers, omit Full Jitter, share breaker state remotely, count `4xx` in breakers, peer-proxy intra-layer, or cut metastable recovery traffic only to `90%`.
- **NEVER** use `mod N` VIP LB, random `10%–30%` subsetting, `ip_hash` behind NAT, `tcp_tw_recycle`, `SO_LINGER(1, 0)`, `select()` (`>= 1024`), `RLIMIT_AS` on JVM, or `vm.swappiness=0`.
- **NEVER** run root/`--privileged`, mount `docker.sock`, bake secrets in layers/`ENV`, enable `time` namespaces, install runtime pkgs, or run unpatched `containerd`/gVisor/Kata/Firecracker.
- **NEVER** skip `proxy_ssl_verify`, trust `set_real_ip_from 0.0.0.0/0`, cache auth'd routes globally, disable `proxy_buffering` globally, return `503` for rate limits, or deploy EOL `ingress-nginx`/ModSecurity/Kubeless/Bitnami `:latest`.
- **NEVER** put DB checks in `/livez`, reload via `SIGKILL`, queue in `ConfigMap`, map outage to `404`, use wall-clock leases, or leave `10 s` HTTP grace.
- **NEVER** fail open on auth/revocation, put stateful conntrack firewalls on inbound prod paths, treat replication as backup, expose reset-schema routes, mirror prod PII to CI, or kill the last chaos node.

## Routing Table (Open Only What Applies)
| Task or Boundary | Open Reference |
|---|---|
| 12 stability antipatterns, cascade/chain-reaction math, blocked threads, dogpiles, unbounded results, matrix | [references/resilience-antipatterns-and-failure-modes.md](./references/resilience-antipatterns-and-failure-modes.md) |
| ReDoS/HashDoS/entropy/ASLR, `Zero-Window`/`CLOSE_WAIT`, PG lock/`work_mem`/WAL bombs, `404`-GC & silent modes | [references/database-transport-and-dos-failure-modes.md](./references/database-transport-and-dos-failure-modes.md) |
| Timeouts, breakers, 3-tier bulkheads, steady state, pre-auth fail-fast, async/CQRS/webhooks, Governors, harnesses | [references/resilience-patterns-timeouts-breakers-and-load.md](./references/resilience-patterns-timeouts-breakers-and-load.md) |
| Global/DC LB, Maglev, subsetting, WRR/ORCA, throttling, CoDel/LIFO, GCRA, Gradient2, retry budgets, metastable | [references/load-balancing-overload-and-cascading-failures.md](./references/load-balancing-overload-and-cascading-failures.md) |
| Scaling axes, Multi-Raft, hot-splitting, SWIM/Plumtree/HyParView/`φ`-accrual, Deep Services, ECST, EIP messaging | [references/distributed-scaling-partitioning-and-messaging.md](./references/distributed-scaling-partitioning-and-messaging.md) |
| 12-Factor/Three R's, config/secrets/PKI, `getrandom`/AES-NI/NTS, PG/PgBouncer/FTL, TCP/NAT/MTU/DNS, Kafka/S3 | [references/runtime-processes-networking-and-control-plane.md](./references/runtime-processes-networking-and-control-plane.md) |
| Linux signals/PID 1, `fork`/`posix_spawn`/`pidfd`, `rlimit`/caps/priv-drop, `accept4`/`EMFILE`/`AF_UNIX`, `epoll`/`io_uring` | [references/linux-signals-sockets-epoll-and-resources.md](./references/linux-signals-sockets-epoll-and-resources.md) |
| Namespaces, cgroups v2, rootless, gVisor/Kata/Firecracker, seccomp/MAC/PSA, SLSA v1.2/SBOM/OCI, `NetworkPolicy`, eBPF | [references/containers-namespaces-cgroups-and-isolation.md](./references/containers-namespaces-cgroups-and-isolation.md) |
| NGINX OSS/Plus vs. Envoy Gateway, Gateway API, `X-Forwarded-*`/H2 smuggling, TLS 1.3/H3/gRPC, `429`/cache, SSE/WS | [references/reverse-proxy-nginx-tls-and-sse-buffering.md](./references/reverse-proxy-nginx-tls-and-sse-buffering.md) |
| Pod patterns (native sidecars), PDB/spread, CNPG/Patroni, `preStop`+`SIGTERM` drain, leases/fencing, cron, AI serving | [references/kubernetes-patterns-probes-drain-and-cron.md](./references/kubernetes-patterns-probes-drain-and-cron.md) |
| 6-property rollouts, Expand/Contract, Trickle-then-Batch, SHA assets, RFC 9413/8594/9745, clustering, chaos/drills | [references/deployment-versioning-adaptation-and-chaos.md](./references/deployment-versioning-adaptation-and-chaos.md) |
| Zero Trust, static stability, shuffle sharding, 3-tier HA, `MASVN`/KRL, DoS, 3-layer backups/IR, VPC/NAT/DNS, FinOps | [references/zero-trust-dr-vpc-and-finops-guards.md](./references/zero-trust-dr-vpc-and-finops-guards.md) |
