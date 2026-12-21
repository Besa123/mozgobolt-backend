# Performance Methodology, Queueing Math & Tail-Latency Statistics

Empirical performance engineering, diagnostic frameworks, scalability laws, queueing theory, tail-latency statistics, and controlled benchmarking discipline for Kotlin/JVM, Ktor, PostgreSQL, and Linux services.

## 1. Intake, Experimental Loop & Anti-Methods

- **Problem Statement First (6 questions before touching any profiler):**
  1. What exact symptom or metric regressed?
  2. Did this workload ever perform well?
  3. What changed recently (code, flags, JDK, kernel, schema, hardware, traffic shape)?
  4. Can the complaint be expressed as latency or runtime?
  5. Scope: all instances/tenants/endpoints or isolated subset?
  6. Exact software/JDK/kernel/container versions and configs?
- **Scientific Loop & Controlled Experiments:** `Question -> Hypothesis -> Prediction -> Test -> Analysis`. Hold machine, build, dataset, and environment constant; change **one variable at a time**; **revert immediately** any change that fails to produce its predicted effect. Consecutively diff good vs. bad runs on the same host before trusting historical comparisons. Verify actual runtime/toolchain defaults (encoding, flags, allocator, compression, TLS) before rewriting hot loops.
- **ROI & Stopping Criteria:** Stop investigating when (a) the bulk of the regression (~66%+) is quantitatively explained (explaining 12% of a 3× regression is insufficient), (b) engineering cost exceeds ROI unless acting as an early-warning canary, or (c) higher-ROI work exists elsewhere.
- **Tuning Leverage Hierarchy:** Optimize closest to where work originates. Algorithm/query/architecture changes routinely yield `20×+` wins; OS/kernel/storage tuning typically yields `~20%` because upper-stack CPU and syscall taxes remain paid. Use OS observability early because it isolates app bottlenecks faster than app-only tooling.
- **Performance Mantras (strictly highest to lowest ROI):** (1) Don't do it (eliminate work); (2) Do it, but don't repeat it (cache); (3) Do it less (cut polling/refresh); (4) Do it later (write-back/batch); (5) Do it off-peak; (6) Do it concurrently (parallelism); (7) Do it more cheaply (faster HW).
- **Anti-Methods (reject on sight):**
  - *Streetlight:* running only familiar tools (`top`) instead of metrics matching the fault.
  - *Random knob-twisting:* toggling sysctls/JVM flags blindly without measurement — leaves cargo-cult regressions at peak load.
  - *Blame-without-data:* blaming DB/ORM/network before presenting tool output separating layers.
  - *Tuning by folklore:* copying JVM/GC/sysctl flags from unrelated workloads or obsolete JDK/kernel versions.

## 2. Diagnostic Methodologies Decision Matrix

| Method | Best For | Execution Order / Core Rule | Scope Boundary |
|---|---|---|---|
| **USE Method** | Host, kernel, HW, cgroup quotas | For every resource check **Errors -> Saturation -> Utilization**. Errors are objective/fast; any non-zero queue/wait is actionable; `>60%` time-based util on uninterruptible devices or `100%` capacity is a bottleneck. | Include **every cgroup v2/hypervisor quota** and SW resource (pools, mutexes, FDs, `pids.max`). **Exclude caches** (high util helps). |
| **RED Method** | Services, APIs, RPCs | Check **Rate, Errors, Duration** percentiles. Steady rate + rising duration -> architecture/service regression; rising rate + rising duration -> load issue. | Complements USE (service health vs. machine health). |
| **Thread State Analysis (TSA)** | Latency-bound app/DB threads | Decompose elapsed time across 9 states: User (on-CPU), Kernel (on-CPU), Runnable, Swapping, Disk I/O, Net I/O, Sleeping, Lock, Idle. Cut every state **except** Idle. | Filter idle waits (`epoll_wait`, `cond_wait`) via `offcputime -M 900000` or zoom flame graphs to the handler. |
| **Drill-Down Analysis** | Multi-node fleet regressions | (1) Monitoring (macro alerts/SLOs) -> (2) Identification (host resource/cgroup isolation) -> (3) Analysis (tracing/profiling down to code/kernel). | Prevents diving into micro-profiles on the wrong tier. |
| **Latency Binary Search** | Single slow request path | Recursively halve total time (on-CPU vs. off-CPU -> FS I/O vs. lock -> queue vs. service -> init vs. transfer) and inspect the larger half. | Requires truthful directional oracle (what "good" vs. "bad" looks like). |
| **Workload Characterization** | Eliminating wasted work | Ask *Who* (PID, UID, IP, tenant), *Why* (stack/route), *What* (IOPS, size, R/W, variance), *How over time* (diurnal bursts). | Surfaces stuck loops, peak-hour jobs, retries, noisy tenants. |
| **Static Performance Tuning** | At-rest misconfiguration | Audit degraded HW (link speed, RAID rebuild), full FS, mismatched record/I/O size, debug flags, cross-DC auth, allocator/GC/huge-page/cloud caps. | Catches 10× cliffs before load testing begins. |

- **Linux 60-Second Triage Sequence:** `uptime` -> `dmesg -T | tail` -> `vmstat -SM 1` -> `mpstat -P ALL 1` -> `pidstat 1` -> `iostat -sxz 1` -> `free -mw` -> `sar -n DEV 1` -> `sar -n TCP,ETCP 1` -> `top` (respecting container `/proc` blindness; check cgroup v2 files on containers).
- **Cluster USE proxy:** Utilization = avg CPU%; Saturation = `p99 - mean` latency; Errors = request error rate.

## 3. Core Observables, Latency Arithmetic & Caching Math

- **Seven Performance Observables:**
  1. *Throughput* (RPS/TPS/OPS) — invalid without HW, OS, JDK, topology, and identical workload.
  2. *Latency* — end-to-end duration per request; meaningless without concurrent throughput/load context (`500 OPS @ 0.5 s` beats `400 OPS @ 0.3 s`).
  3. *Capacity* — max concurrent in-flight work sustainable inside SLA bounds.
  4. *Utilization* — **time-based** `U = B / T` (`100%` busy != `100%` capacity on parallel/NVMe/multicore devices) vs. **capacity-based** (DRAM, NIC BW; saturation begins strictly at `100%`).
  5. *Efficiency* — `Throughput / Utilized Resources` (or inverse cost per request).
  6. *Scalability* — throughput gain as resources grow; linear scaling rarely holds on stateful systems.
  7. *Degradation* — flat latency until saturation, spiking nonlinearly past the **performance elbow/knee**.
- **Synchronous Speedup Formula (only synchronous critical-path time counts; async background work hurts only via contention):**
  `Speedup = L_before / (L_before - L_eliminated + L_replacement)`
  Example: `10 ms` request with `9 ms` synchronous disk read replaced by `10 µs` DRAM hit -> `10 / 1.01 ≈ 9.9×` max speedup.
- **Order-of-Magnitude Latency Anchors (baseline intuition):**

| Operation | Latency | Operation | Latency |
|---|---|---|---|
| L1 / L2 / L3 cache hit | ~0.9 / 3 / 10 ns | Cross-region RTT (US coast / trans-Atlantic / Pacific) | ~40 / 81 / 183 ms |
| DRAM access | ~60–100 ns | Lightweight microVM / container boot | ~100 ms / <1 s |
| NVMe / flash SSD read | 10–100 µs (up to 1 ms) | Full VM / physical host reboot | ~40 s / ~5 min |
| Rotational HDD seq / rand | ~1 ms / ~8 ms | Linux `TCP_RTO_MIN` / RFC 6298 RTO | 200 ms / 1–3 s |
| Localhost / 10 GbE / 1 GbE RTT | 0.05 / 0.2 / 0.6 ms | SCSI command timeout | 30 s |

- **Caching Math & Tuning Order:**
  - `Hit Ratio = hits / (hits + misses)` — nonlinear near 100%: `98% -> 99%` halves misses (nearly `2×` gain), dwarfing `10% -> 11%`.
  - Compare strategies by **miss rate (misses/s)**: `Runtime = (hit_rate * hit_lat) + (miss_rate * miss_lat)`. `90%` hit @ `200 misses/s` loses to `80%` hit @ `20 misses/s`.
  - `Warmup Time ≈ Cache Size / (Backing random IOPS * IO size)` (128 GB DRAM @ 16 MB/s cold fill takes `>2 hr`).
  - **6-step tuning order:** (1) cache highest in stack (richer metadata), (2) verify cache works, (3) measure hit ratio **and** miss rate, (4) verify dynamic sizing, (5) tune cache to workload, (6) tune workload to cache (evict noisy scans, prevent double-caching).

## 4. Scalability Laws, Queueing Theory & Latency Budgets

- **Amdahl's Law (contention ceiling):** For serial fraction `α` (or `S/T`) and `N` processors:
  `C(N) = N / (1 + α(N - 1))` (max speedup as `N -> ∞` is `1/α`).
  With `5%` serial (`α = 0.05`), 32 cores yield `~12×` and infinite cores cap at `20×`. With `20%` serial on 8 cores: `3.33×`.
- **Universal Scalability Law (USL — adds coherency retrograding `β`):**
  `C(N) = N / (1 + α(N - 1) + β·N(N - 1))`
  When `β > 0` (cross-core cache-line invalidation, lock ping-pong, consensus traffic), throughput peaks and **declines** as `N` increases. Parallelism **cannot** rescue `O(N²)` algorithms.
- **Little's Law:** `L = λ · W` (avg items in system = arrival rate × avg residence time). Applies to thread pools, DB pools, accept queues, and lock hold contention (`L_contended = λ · W_hold`).
- **Kendall `M/D/1` Queueing Knee (single uninterruptible server, e.g., HDD / mutex / single core):**
  `r = s(2 - ρ) / (2(1 - ρ))`
  At `ρ = 0.60`, `r = 1.75s` (wait `0.75s`); exact doubling (`r = 2s`) hits at `ρ = 2/3 ≈ 66.7%`; at `ρ = 0.80`, `r = 3s` (tripled). Tail percentiles (`p99`) explode steeper past `60%` — treat `~50%–60%` as capacity-planning target.
- **Capacity Planning & `k+2` Factor Analysis:**
  - `CPU% per req = (CPUs * U_CPU) / RPS`; `Max RPS = (100% * CPUs) / CPU% per req`. Always model peak-to-average burstiness (`100k/day ≈ 1 RPS avg`, peaks govern sizing).
  - Replace `2^k` factorial matrices (`8 factors = 256 runs`) with `k + 2` runs: run max-all, drop 1 factor at a time (`k+1` runs), multiply retention `∏(1 - d_i)` to pick optimal price/perf, retest chosen combo.
- **Dependency Latency Budgets & RTT Physics:**
  - End-to-end latency SLO is a **shared budget** (DNS + LB + TLS + app + DB + cache + network). Derive stricter sub-budgets per dependency — **never grant every dependency 100% of remaining parent time**.
  - Sequential tail latencies **do not compose linearly** (`p99` fan-out across `K` independent dependencies with failure prob `p` hits at least one slow call with prob `1 - (1 - p)^K`: e.g., `K = 10` @ `p99` means `~9.6%` of requests hit a `p99` tail!).
  - Split **`queue_time`** vs. **`processing_time`** histograms to separate upstream saturation from service slowness.
  - Network RTT (`1–2 ms` app↔DB vs. `~0.1 ms` PK lookup) dominates bandwidth in sequential chatty loops (`N+1` queries): adding CPUs/RAM/NIC bandwidth leaves app and DB idle waiting on RTT. Replace `N+1` with single set-based queries/joins before adding caches.

## 5. Distributions, HDR Histograms & Coordinated Omission

- **Averages & Standard Deviation Lie on JVM Latency:** Response times are skewed, heavy-tailed, and multimodal with high dynamic range (`max / min`). A bimodal cache (`<1 ms` hit + `7 ms` miss) yields an empty-valley mean (`3.3 ms`) where almost no request lands.
  - Use **geometric mean** for multiplicative layer speedups; **harmonic mean** for rates over equal data volumes (`100 MB @ 50 MB/s + 700 MB @ 10 MB/s = 11.1 MB/s`, not `30 MB/s`).
  - `CoV = σ / μ`; `z = (x - μ) / σ` (valid only when roughly unimodal).
- **Burst Masking:** 1-min and 5-min rollups hide 100% saturation bursts lasting seconds (`80%` 1-min util can hide 48 s of 100% stall). Drop to `1 s` CLI intervals (`vmstat 1`, `iostat 1`) or subsecond heat maps / FlameScope.
- **Logarithmic Percentiles & Subpopulation Segmentation:**
  - Record `p50`, `p90`, `p95`, `p99`, `p99.9`, `p99.99` (up to `p99.9999` on ultra-low-latency paths) via **`org.hdrhistogram:HdrHistogram:2.2.2`** (`new Histogram(highestTrackable, significantDigits)` — bounded memory, `O(1)` record, avoids `O(N)` harness memory leaks). Report mean alongside percentiles.
  - Segment aggregate histograms into homogeneous subpopulations before analyzing — never mix fast `4xx`, timeout `5xx`, and `2xx` read vs. write endpoints in one percentile.
- **Coordinated Omission (CO):**
  - Closed-loop **think-time** generators (`sleep(30_000)` *after* response) couple offered rate to latency (`1 / (30 s + rt)`): when the server pauses for 20 s, zero requests arrive during the stall, erasing the worst tail!
  - Fix via **open-loop** arrival schedules or **cycle-time pacing** (`sleep(targetInterval - rt)` while `rt < targetInterval`), and backfill paused windows with `HdrHistogram.recordValueWithExpectedInterval(value, expectedInterval)`. Pair with pause/hiccup monitors (`jHiccup` or kernel scheduler jitter probes) to separate JVM/OS stalls from service logic.
- **Statistical Rigor (Student's t-test):** Never compare single raw averages. State null hypothesis (`μ_base == μ_new`), run `>= 5` warmed independent trials/forks, compute **p-value** vs. `α` (`0.10` / `0.05` / `0.01`). Separate *statistical significance* (tiny `p` on a 1% irrelevant delta) from *practical importance* (10% regression at `p = 0.2` requires more samples, not dismissal).

## 6. Controlled Benchmarking & Verification Checklist

- **7 Performance Test Types:** (1) *Latency* (fixed concurrency), (2) *Throughput* (max RPS before elbow), (3) *Load* (binary target capacity), (4) *Stress* (ramp past peak to breaking point), (5) *Endurance/Soak* (multi-day run exposing leaks, fragmentation, cache rot), (6) *Capacity Planning*, (7) *Degradation/Partial Failure* (node/disk/net loss under live load).
- **Random vs. Systematic Error:** Uncorrelated noise degrades *precision*; correlated skew (e.g., cross-region 120 ms RTT masking sub-120 ms service deltas, or linear resource-exhaustion slope) degrades *accuracy*.
- **Active Benchmarking Rules:** Monitor target, load generator, network, and storage **live during the run** (`iostat`, `vmstat`, `cachestat`, `ss`, error counts, flame graphs). Confirm `WSS >> RAM` or `O_DIRECT` when testing storage; use realistic bursty (Markov/replay) mixes rather than steady synthetic ratios that miss write-back flush stalls; run minutes (never `<1 s`, which is skewed by cold caches/IRQs/JIT). Always report **throughput at SLA latency**, never saturation-knee peak IOPS (`+1%` IOPS past knee can jump latency `10×`).
- **6-Question Verification Checklist (mandatory before publishing any result):**
  1. *Why not double?* (Identify the actual physical/software limiter.)
  2. *Did it break physical limits?* (`50k × 8 KiB = 400 MB/s` cannot traverse a `1 GbE ~119 MB/s` link.)
  3. *Did it error?* (Dropped firewall packets masquerade as `1 s` latencies.)
  4. *Does it reproduce?* (Consistent across runs and instances.)
  5. *Does it matter?* (Matches prod workload shape, co-tenancy, and dataset.)
  6. *Did it even happen?* (Verify syscalls/I/O hit the intended layer — e.g., check `fsync(2)` with low-overhead tracing and live `iostat`, never trust benchmark flags blindly.)

## 7. Failure Traces

| Temptation / Bug | Failure Trace | Sound Fix |
|---|---|---|
| **Averaging bimodal latencies or 5-min rollups** | `<1 ms` hits + `7 ms` misses average to `3.3 ms`; 1-min `80%` disk util hides 100% bursts -> SLA breaches invisible until users complain. | Report `p50/p90/p99/p99.9` via `HdrHistogram`, segment subpopulations, drop to `1 s` CLI and heat maps/FlameScope. |
| **Closed-loop think-time load generator** | Server stalls `10 s` -> clients wait for reply before sending next req -> 100s of missed requests vanish from percentiles (**Coordinated Omission**). | Use open-loop / cycle-time pacing and `recordValueWithExpectedInterval`; measure server hiccups separately. |
| **Single-threaded / underpowered load generator** | Generator saturates 1 core at `700 RPS` -> target stays `25%` idle -> old & new builds both tie at `700 RPS`, hiding a `50%` CPU/req regression. | Run Active Benchmarking + USE/TSA on **all tiers** including load generators; track `CPU% / RPS`. |
| **Optimizing upstream tier feeding saturated DB** | Business tier speeds from `100 -> 200 RPS` into a `100 RPS` DB -> queue explodes, latency jumps `24 -> 187 ms`, end-to-end stays `<=100 RPS`. | Find the constraining downstream resource first; apply Little's Law & throttle callers before scaling upstream. |
| **Giving every dependency 100% of parent SLO** | 5 sequential deps each target `200 ms` under a `200 ms` parent SLO -> combined tail breaches `100%` of the time. | Budget strict sub-shares of end-to-end latency across DNS/LB/app/DB/cache; measure `queue_time` vs. `processing_time`. |
| **Unverified benchmark flags / trace replay** | Cached writes show `0` disk I/O (`bonnie++`/buffered `dd` measuring RAM); replay on `16×` RAM hides misses; firewall drops report as `1 s` latency. | Verify syscalls + live `iostat`/`cachestat`/`ss`/error counters; enforce `WSS >> RAM` or `O_DIRECT` + 6-question checklist. |
| **Single-tenant PoC extrapolated to shared prod** | Empty host (`78%` idle, full LLC, `1k cs/s`) beats bin-packed prod (`85` load, `30%` LLC hit, `2M cs/s`, `2.6×` worse IPC) by `3–4×`. | Benchmark under prod-parity co-tenancy, explicit `cpu.max` quotas, IPC/LLC/cs checks, and `>=5` warmed forks. |

## 8. Binary Pass/Fail Gates

- [ ] All 6 Problem Statement answers recorded before profiling or tuning.
- [ ] Quantitative NFRs defined in writing (percentile latency at fixed throughput, error cap, soak duration) before test execution.
- [ ] Latency reported with `p50/p90/p99/p99.9` (never mean alone), split by subpopulation, with Coordinated Omission mitigation enabled.
- [ ] USE (Errors -> Saturation -> Utilization) checked across HW **and** cgroup v2 quotas alongside RED service metrics.
- [ ] Synchronous critical-path time quantified (`Speedup` formula) before investing in optimization.
- [ ] Controlled A/B change toggles exactly **one** variable, runs `>=5` warmed trials/forks with Student's t-test, and passes all 6 Active Benchmarking questions.
- [ ] Throughput reported strictly **at SLA latency**, never past the saturation knee; load generator confirmed unsaturated.
