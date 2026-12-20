# Kubernetes Patterns, Probes, `SIGTERM`/`preStop` Drain & Distributed Cron

Single-node pod patterns, serving/sharding/batch topologies, PostgreSQL-on-K8s ops, `EndpointSlice`/LB-drain race elimination, leader election, distributed singleton cron, and AI/platform SLIs.

## 1. Single-Node Pod Patterns & Reusability Contracts
- **Use `apps/v1` with immutable `spec.selector`** (legacy `extensions/v1beta1` & `apps/v1beta1` removed K8s 1.16). Coschedule tightly coupled containers in one Pod for resource/OOM priority isolation, independent rollouts, and language reuse.
- **Native Sidecar Containers (`spec.initContainers[].restartPolicy: Always`, GA K8s v1.33):** Deterministic startup ordering, reverse-order shutdown, independent probes, and clean `Job` completion (replaces fragile regular-container sidecars).
  - *Canonical roles:* TLS/mTLS proxy, dynamic config sync (**reload via file watch, `SIGHUP`, or checksum-annotated rolling restart — NEVER `SIGKILL`!**), introspection (`shareProcessNamespace: true`), git-sync. Offload generic cross-cutting runtime plumbing (mTLS, discovery, retries, telemetry) to meshes/sidecars (`ztunnel`/Envoy), keeping domain authz, idempotency, and business fallbacks in app code.
  - *Reusability contract:* Parameterize non-secret config via env vars (treat name, format, and default **units** as strict backward-compatible APIs) + OCI labels (`org.opencontainers.image.*`). Inject secrets strictly via CSI/`tmpfs` volumes, never `ENV`.
- **Ambassador Pattern:** Brokers outbound calls over `localhost` (sharding proxy, cloud-vs-local service broker, traffic splitting/mirroring). Prefer cluster-aware Valkey/Redis Cluster clients and **Gateway API `HTTPRoute` weights/mirroring** over maintenance-mode `twemproxy` or per-pod `ip_hash` Nginx.
- **Adapter Pattern:** Normalizes metrics (`redis_exporter` supporting Valkey `7–9`), logs, or deep semantic DB health checks without modifying upstream images. Prefer **node-level Fluent Bit / OTel Collector DaemonSets** (`~1–15 MB` C) over per-pod Ruby `fluentd` (`~40–100+ MB`) when logs hit `stdout`.

## 2. Serving, Sharding, Batch & Database-on-K8s Topologies
- **Microservice & platform guardrail:** If you have more microservices than engineers on the team, you are over-splitting. Avoid premature Kubernetes and service-mesh adoption for small microservice counts where managed PaaS/containers avoid control-plane tax.
- **Replicated HA services:** Minimum **`>= 2` replicas** for `>= 99.9%` (`1.4 min/day`), **`>= 3`** recommended resilient floor. Pair with:
  - **`policy/v1` `PodDisruptionBudget`** (`unhealthyPodEvictionPolicy: AlwaysAllow`, **GA K8s v1.31**) so node drains never evict all healthy pods.
  - **`topologySpreadConstraints`** (`minDomains`, **GA K8s v1.30**) across AZs/hosts.
  - **Separate cache tier > sidecar caches:** `10 × 1 GB` web-pod Varnish sidecars duplicate hot pages `10×`; deploy `2 × 5 GB` dedicated cache replicas instead. For replicated caches on cloud/K8s, replace multicast/TCP-IP broadcast with K8s API / headless-Service DNS or cloud discovery plugins + **owner-first startup hydration ordering**. Externalize sessions in Valkey/Redis or use cookie/header affinity — never `ip_hash` behind proxies/NAT.
- **Sharded services:** Require deterministic, uniform shard keys matching all response-determining attributes (too specific = `0%` hits; too coarse = cross-locale leaks). Use **consistent hashing** (`ketama` / `hash ... consistent;`, remapping `< K / N` on resize — never `hash(k) % N`). Replicate hot shards; rate capacity **below** cached peak and load-test **cache-disabled** (cold-cache warmup post-deploy!).
- **FaaS vs. serverless:** Reserve FaaS for sporadic, short, stateless decorators/async event handlers (guard event DAGs against cyclic `A -> B -> C -> A` recursion, and set **execution duration caps + reserved concurrency ceilings** to protect non-elastic DB/Valkey pools from serverless bursts). Run sustained high-RPS, stateful, or long-running jobs on containers (**Knative** CNCF Graduated / **Cloud Run**; **never** archived `Kubeless` / `python27`).
- **Durable work queues & event-driven batch:**
  - **Never** store queue payloads in `ConfigMap` (`1 MiB` hard limit) or high-churn `Job` annotations (bloats `etcd`!). Back queues with **PostgreSQL `SKIP LOCKED`**, **Kafka 4.x KRaft-only** (`--bootstrap-server`, `acks=all`, `min.insync.replicas=2`, `enable.idempotence=true`, `RF=3|5`, never ZooKeeper), SQS, or Valkey Streams.
  - Scale queue workers via **KEDA** (`keda.sh/v1alpha1` `ScaledObject`/`ScaledJob`) targeting `L / P <= 0.9 × I` burst margin, with **independent per-consumer queue-depth autoscaling** isolating real-time consumers from batch/analytics workers. Wrap multi-step CLI jobs (`ffmpeg`) behind `WORK_ITEM_FILE` (Multiworker Pattern).
  - Compose DAGs with **Copier** (fan-out / speculative dual-exec), **Filter**, **Splitter**, **Sharder**, and **Merger** patterns. Enforce idempotent workers (visibility timeout creates duplicates), attempt counter + backoff + **DLQ** for poison items, **dual priority queues** (fresh vs. retry), and work stealing from the **back** of the longest queue.
- **PostgreSQL on Kubernetes & Linux HA:**
  - **CloudNativePG (`postgresql.cnpg.io/v1` `Cluster` CRD):** Auto-created `-rw` (primary), `-ro` (standbys), `-r` (any) ClusterIP Services, **L4 TCP exposure** (never HTTP `Ingress`), AZ topology spread, and volume-snapshot standby cloning.
  - **Patroni + odd-numbered Raft/etcd (3/5 nodes):** `use_pg_rewind: true` (`wal_log_hints = on` or `--data-checksums`), systemd `OOMScoreAdjust=-1000`, `KillSignal=SIGINT`, **`KillMode=process`** (prevents `SIGKILL` hitting Postgres children on stop!), member tags (`nofailover`, `noloadbalance`, `clonefrom`, `nosync`), `patronictl edit-config`, client routing via multi-host `target_session_attrs=read-write` DSNs, HAProxy REST checks, or `vip-manager`.
- **Packaging & IaC hygiene:** Use **Helm `v4.0.0`** (v3 EOL Feb 2027) with digest-pinned official/mirrored images and **OpenTofu/Terraform** or **Pulumi**; weigh **CRD / Operator / Helm lock-in** before adopting vendor operators. **Ban** Bitnami free-tier `:latest` catalog (post-Sep 2025) and sample/tutorial container images.

## 3. Probes, QoS, Resources & Autoscaling
- **Three distinct probes:**
  - **`startupProbe`** (**GA K8s v1.20**): protects slow JVM/cache/model warmup from premature liveness kills.
  - **`readinessProbe`**: traffic gate only (`200`/`503` minimal body; real worker path; boots `false`; flips `false` on shutdown). Failure removes pod from `EndpointSlice`/LB **without restarting it**.
  - **`livenessProbe`**: process deadlock check only — **NEVER** call external DBs/caches/APIs (causes cascading fleet restart storms during transient dependency blips!).
- **Resources, QoS & cgroups v2:** Declare explicit CPU/RAM `requests` + memory **`limits`** (`Guaranteed` / `Burstable` / `BestEffort` QoS). Avoid overly tight CPU limits on latency-sensitive JVMs (CFS throttling spikes p99); leverage cgroups v2 (`memory.min`/`memory.high`/`memory.max`). Remember **memory oversubscription + OOM-kill** is an explicit availability-vs-latency trade-off tied to failover SLOs.
- **Autoscaling stack:** **HPA `autoscaling/v2`** (prefer latency / queue-depth metrics via Prometheus/KEDA over CPU alone!), **VPA `autoscaling.k8s.io/v1`**, and **In-Place Pod Vertical Scaling** (**GA K8s v1.35**, `/resize` subresource + `resizePolicy`). Bound total DB connections across autoscaling spikes: `sum_i (pool_quota_i × max_instances_i) <= DB/PgBouncer max_connections`. Coordinate autoscaling with planned maintenance and rolling drains (pause/floor scale-in so autoscalers do not fight drains or mask capacity loss).

## 4. `SIGTERM` + `preStop` + `EndpointSlice` LB-Drain Race (Exact Timeline)
Kubernetes removes a terminating pod from **`EndpointSlice`** / `kube-proxy` / CNI / ingress **asynchronously in parallel** with container `SIGTERM`. Without a `preStop` wait, the app closes its socket before LBs stop routing new connections — producing deterministic **`502`/`504`** errors on every deploy!

```text
T = 0s          Pod marked Terminating; async EndpointSlice/LB removal starts
                AND lifecycle.preStop.sleep.seconds (GA K8s v1.34) begins
                (no shell binary needed — safe for distroless / scratch!)
T = 5..15s      sleep completes (> p99 LB/CNI propagation delay) -> SIGTERM sent
                (container PID 1 handles SIGTERM or runs under tini / --init;
                 NGINX containers set STOPSIGNAL SIGQUIT!)
T = 5..25s      App flips /readyz -> 503, emits HTTP/2-3 GOAWAY, stops accepting
                new work, drains in-flight HTTP/SSE/WS requests, closes HikariCP /
                Valkey pools, flushes logs/OTel, exits 0.
T = graceLimit  SIGKILL (hard kill if still alive!)
```

- **Hard sizing invariant:** `terminationGracePeriodSeconds >= preStopSleep + appDrainTimeout + safetyBuffer` (**NEVER** leave `10 s` for draining HTTP/SSE pods; align PgBouncer `1.23+` "super safe" `SIGTERM` stop windows explicitly!).
- **Rolling manifest baseline:**
```yaml
spec:
  terminationGracePeriodSeconds: 60
  containers:
    - name: api
      startupProbe:
        httpGet: { path: /livez, port: 8080 }
        failureThreshold: 30
        periodSeconds: 2
      readinessProbe:
        httpGet: { path: /readyz, port: 8080 }
        periodSeconds: 5
        failureThreshold: 2
      livenessProbe:
        httpGet: { path: /livez, port: 8080 }
        periodSeconds: 10
        failureThreshold: 3
      lifecycle:
        preStop:
          sleep:
            seconds: 10  # distroless-safe, GA K8s v1.34
```
- **Platform SLIs:** Compute platforms, hardware, and networks are services needing their own SLIs (pod provisioning speed, termination time, disk/network latency, control-plane API latency). Remember batch/queue lag looks flat until near saturation, then rockets catastrophically — profile fan-out, startup/eviction capacity, and utilization math (low traffic magnifies 1 error in % terms; scaling out adds LB routing hops).

## 5. Leader Election, Consensus Sizing & Fencing Tokens
- **Singleton-first check:** A K8s singleton restarting in `10 s` once/day achieves `~99.988%` availability; node-loss rescheduling in `5 min` achieves `~99.65%` (up to image pull time). Use active-standby leader election only when `4+` nines or sub-second stall avoidance is required — prefer competing consumers / `SKIP LOCKED` / partitioned ownership otherwise.
- **Never DIY Paxos/Raft/gossip election:** Consume proven consensus (`etcd v3.6–v3.7` — v2 API & `ETCDCTL_API` removed, snapshots via `etcdutl`; `ZooKeeper 3.9`; `Consul` Raft; **K8s `coordination.k8s.io/v1` `Lease`** GA / Coordinated Leader Election `LeaseCandidate` Beta `v1.33`).
- **Quorum sizing math:** Size **`5` replicas** for critical consensus (tolerates 1 maintenance + 1 fault; adding a 6th worsens quorum ratio `4/6 = 67%` vs. `3/5 = 60%`). Flush durable logs **before** replying `Promise`/`Accepted`. Balance shard leaders across DCs; use `3×3` hierarchical quorums over asymmetric WANs. Consensus replicates bugs/deletes instantly — **it is NOT a backup**.
- **Renewable leases + monotonic watchdog + storage-layer fencing:**
  1. Combine atomic CAS + TTL/lease + watches (never `sleep()` polling) + monotonic `resourceVersion`/`mod_revision`.
  2. Renew at **`ttl / 2`**; track lease elapsed time strictly with **monotonic clocks** (`System.nanoTime()`), never wall-clock `now()`.
  3. On `handleLockLost()`, **exit immediately** so orchestrator restarts a clean standby.
  4. **Close the ABA / GC-pause TOCTOU gap:** Worker pre-checks against `etcd` still race — attach `(payload, fencingToken)` and assert `WHERE current_fencing_token <= $1` (or strictly `< $1`) **inside the mutating storage write itself**.

## 6. Distributed Periodic Scheduling (Singleton Cron)
- **Fail-closed default over double launch:** Recovering from a missed run (alert owner) is far safer than undoing a double launch (payroll, billing, mass email). Distributed cron **must skip** rather than risk double launch.
- **DC fate-sharing & minimal deps:** Run a **`3`-replica Paxos/Raft group** across distinct PDUs/racks *inside the same DC/AZ* so cron fate-shares with its scheduler — never depend on high-latency large-block distributed filesystems for tiny launch records.
- **Synchronous two-point journaling + deterministic naming:**
  1. Exactly one leader triggers launches; **fence immediately** (halt external RPCs) the instant leadership/lease is lost.
  2. Key every launch by **`(job_identity, scheduled_start_time)`** (never job name alone!).
  3. Persist quorum write #1 (*launch intent + next run time*) **before** RPC; persist quorum write #2 (*launch completion*) **after** RPC.
  4. Fail over in **`< 1 minute`** (smaller than 1-min crontab unit) using pre-booted spares. Disambiguate open launches on takeover using **deterministic job names encoding `scheduled_start_time`** (idempotent launcher or unambiguous lookup).
- **Hybrid persistence:** Write quorum logs to **local disk** on all 3 replicas; write compacted snapshots to **local disk AND S3/object storage**. New replicas bootstrap snapshot + tail logs over the network (zero disk pinning).
- **Eliminate midnight thundering herds & Moiré overlap spikes:**
  - POSIX/K8s `CronJob`/PG 18 `pg_cron` lack native jitter! Replace `:00` / `0 0 * * *` spikes with deterministic config-hash offsets: **`systemd` `FixedRandomDelay=true` + `RandomizedDelaySec=` + `Persistent=true`**, **Temporal Schedules** (`jitter` + `OverlapPolicy`), or PG 18 **`pg_try_advisory_lock` + `PRIMARY KEY (job_id, scheduled_at)`**.
  - Prefer continuous durable workflows (Temporal/DBOS/Restate) over periodic batch jobs; enforce **`interval > runtime + p99_sched_delay`** and immutable versioned task/config IDs, active lease check at commit, unique per-attempt output filenames, and `server_token` validation on every coordinator RPC (blocks accidental LB across independent Task Masters).

## 7. AI Inference & Serving Patterns on Kubernetes
- Interactive latency threshold is **`~250 ms`** (users abandon after seconds). Use **Small Language Models (SLMs)** when cost, latency, edge execution, or privacy outweigh frontier scores.
- Package portably (**ONNX** / Hugging Face / vLLM / SGLang / Triton); **cache large model weights locally** (shared PV/in-memory KV) to avoid multi-minute downloads on pod restarts. Hide models behind a parameterized Service/REST API so dev/test/CI route to cheap SLMs.
- **RAG privacy boundary:** RAG keeps tenant data out of base weights, **not** out of prompt logs, cross-tenant vector queries, or LLM APIs — enforce tenant-scoped vector ACLs, PII scrubbing, prompt-injection defenses, and zero-retention provider terms.
- Replace exact `equals()` tests with **statistical quality evaluations** across broad prompt suites (LLM-as-judge in CI + user feedback gating progressive canary rollouts).
