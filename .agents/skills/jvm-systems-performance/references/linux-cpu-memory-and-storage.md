# Linux 6.x CPU, Memory, Containers & Storage Physics

Kernel execution, EEVDF, cache/NUMA hierarchy, memory reclaim, swap ban, cgroups v2, JVM-OS process/signal contracts, `blk-mq`/NVMe/`fsync`, and append-only storage physics.

## 1. Kernel Execution Model, Syscalls & Hardware Costs

- **Mode vs. Context Switch:** Syscalls cross ring 3/0 (mode switch); blocking syscalls also deschedule (context switch, flushing L1/TLB warmth). Modern CPUs reporting `RDCL_NO` bypass **KPTI** automatically — check `/sys/devices/system/cpu/vulnerabilities/meltdown`.
- **Syscall Reduction:** `vDSO` maps clock state into user space (`clock_gettime`/`gettimeofday`/`getcpu`); `mmap(2)`, `sendfile(2)`/`splice(2)`, and `io_uring` (5.1+, audit seccomp!) cut ring transitions.
- **Interrupts & Preemption:** Top-half ISRs run fast with IRQs masked (shared spinlocks must mask IRQs); bottom-half defers to `softirq`/tasklets/workqueues. Preemption: `PREEMPT_NONE` (throughput), `PREEMPT_VOLUNTARY` (server default), `PREEMPT` (low-latency). `NO_HZ_FULL` suppresses ticks (`CONFIG_HZ=250` typical) on isolated cores.
- **Crypto CPU Anchors:** AES-NI pipelines CTR/GCM ~4× faster than sequential CBC (~10 vs ~40 cy/block). On 64-bit CPUs, `SHA-512` can beat `SHA-256`; `BLAKE2b` leads throughput. Two-pass MRAE (`AES-SIV` RFC 5297, `AES-GCM-SIV` RFC 8452) is non-streamable — chunk large inputs to avoid OOM.

## 2. Linux 6.x EEVDF Scheduler, SMT, Load Avg & PSI

- **CFS -> EEVDF (Linux 6.6+):** Lag + virtual deadlines replace CFS. Removed `sched_latency_ns`, `sched_min_granularity_ns`, `sched_wakeup_granularity_ns`, `sched_child_runs_first` (never assume post-`fork` run order). Primary tunable: `kernel.sched_base_slice_ns` (~3 ms); inspect `/sys/kernel/debug/sched/`.
- **Classes:** `SCHED_NORMAL`/`BATCH` (EEVDF, `nice -20..+19`); `SCHED_IDLE`; `SCHED_FIFO`/`RR` (RT `0–99`, **mandatory `RLIMIT_RTTIME`** or runaway loop starves `sshd`); `SCHED_DEADLINE` (EDF `runtime/period/deadline`).
- **Priority Inversion & Adaptive Mutexes:** Use `futex` PI mutexes against low-prio holder starvation. Hybrid mutex path: `cmpxchg` fast -> optimistic spin while holder on-CPU -> `futex(2)` off-CPU sleep.
- **SMT / HT:** Sibling HW thread adds **~30%** (4c/8t ≈ `5×–6×`, not `8×`); helps low-IPC workloads most. Typical `usr/sys`: compute `~99/1`; I/O web `~70/30`.
- **Affinity & Power:** Skip hardcoded `taskset` in shared containers (neighbors collide on CPUs `0–3`); pin only on dedicated hosts aligned to NUMA + NIC IRQs. C-states: `C0` active, `C1` ~2 µs, `C1E` ~10 µs, `C3` stops snooping, `C10` ~890 µs (`cpupower idle-info`, `governor=performance`).
- **Load Avg vs. PSI:** `uptime` sums **`TASK_RUNNING` + `TASK_UNINTERRUPTIBLE` (`D`)** — exclude from pure CPU USE. Use `vmstat 1` (`r`, `b`, `wa`), `mpstat -P ALL 1`, `runqlen`, and **PSI `/proc/pressure/{cpu,memory,io}`** (`some`/`full`, `10s/60s/300s`).

## 3. CPU Cache Hierarchy, False Sharing, TLB & NUMA

- **Memory Wall & IPC:** L1 (~1 ns), L2 (~3 ns), L3/LLC (~10 ns), DRAM (~60–100 ns + page-table walk). Pipeline branch mispredicts flush ~20 cycles.
  - **IPC (`1 / CPI`):** `<0.2` -> memory/LLC/DRAM/TLB stall-bound (faster clock barely helps); `>1.0` -> instruction-bound (cut work). Note busy spin loops inflate IPC *and* burn CPU.
- **MESI Coherency & False Sharing (64 B cache line):** Lines transition across **M**odified / **E**xclusive / **S**hared / **I**nvalid. Typical LLC coherency latency: unshared ~40 cycles; shared on peer core ~65 cycles; modified on peer core ~75 cycles. Independent hot writes/locks on the same 64 B line trigger cross-core invalidation storms (USL `β > 0`).
  - **Fix:** pad hot locks/producer-consumer indices to 64 B (or 120 B / 15 `long`s to defeat adjacent-line prefetchers); size lock hash tables `>= CPU count` (power of 2) indexed by **middle** address bits (low bits collide on aligned structs).
  - Sequential stride hits the HW prefetcher (`i++` and `i += 16` on `int[]` consume near-identical bus time because entire 64 B lines transfer); random pointer chasing destroys IPC.
- **TLB & NUMA:** TLB reach = `TLB_entries × page_size` (4 KB pages limit reach on multi-GB heaps). Local DRAM = 1 hop; remote node DRAM crosses point-to-point interconnect (UPI / Infinity Fabric / CoreLink) at 2+ hops. Inspect `numastat -nm` and `lstopo`; bind latency-critical dedicated JVMs/DBs with `numactl --membind=0 --physcpubind=...` and check `kernel.numa_balancing`.

## 4. Memory, Reclamation, Allocators, Swap Ban & Huge Pages

- **Page Accounting:** Minor fault = zero-fill/shared lib (no I/O); major fault = disk/swap I/O. `RSS` overcounts shared libs & omits swap; **`PSS`** (`/proc/<pid>/smaps`) divides shared pages; `VSZ` includes unbacked reservations. Watch **`free -mw` `available`** / `sar -r kbavail`.
- **Reclaim Ladder:** (1) buddy/per-CPU free list -> (2) `kswapd` (`low=2×`, `high=3×` `min_free_kbytes`) -> (3) **direct reclaim** (`pgscand/s > 0`, `drsnoop`) -> (4) slab shrinkers (**keep `vm.vfs_cache_pressure=100`, never `0`!**) -> (5) **OOM killer**. Healthy `sar -B`: `pgscand/s==0`, `%vmeff > 30%` (near `100%`). Linux 6.5+ adds `cachestat(2)`.
- **Swap Ban (JVM/stateless prod):** "Swapping" = 4 KB anon paging (`si`/`so`). Full GC touching swapped heap explodes pauses -> run with **`memory.swap.max=0`** (fail fast + failover).
- **Allocators:** `glibc` keeps `<M_TRIM_THRESHOLD` (`128 KB`) after `free(3)` and spawns `8 × cores` arenas (64 KB fragments in `smaps` -> native OOM on `>8`-core JVMs). Set **`MALLOC_ARENA_MAX=2|4`** (or test `jemalloc`/`TCMalloc`).
- **Huge Pages & mTHP (6.8+):** Preallocated 2 MB pages (`vm.nr_hugepages = (heap/2MB)*1.10`, `limits.conf` `memlock` in **KB**) + `-XX:+UseLargePages` never swap or stall. **THP/mTHP** (`always|madvise|never`): avoid `always` (synchronous compaction stalls `>100 ms–1 s`); DB/Valkey usually **`never`** (Valkey also needs `2×` RAM for `fork()` CoW); modern ZGC works well with **`madvise`** + `-XX:+UseTransparentHugePages`.

## 5. Containers, cgroups v2, JVM Process/Signal & Resource Limits

- **Unified cgroup v2 (`/sys/fs/cgroup/...`, K8s v1.25 GA; v1 removed K8s v1.35):**

| Control | cgroup v2 File | Operational Rule / Trap |
|---|---|---|
| CPU quota | `cpu.max`, `cpu.stat` | Check `nr_throttled` + `throttled_usec`! Align K8s `requests`/`limits` to avoid burst-then-throttle cliffs; remove tight `cpu.max` only with measured capacity plan. |
| CPU shares | `cpu.weight` | `CPU = all_CPUs × my_weight / sum(busy_weights)`. A `10/100` container runs at `100%` on idle staging and drops to **`10%`** in prod with **zero `nr_throttled`**. Test under explicit `cpu.max`! |
| Memory hard/soft | `memory.max`, `memory.high` | `memory.high` throttles via reclaim; `memory.max` triggers cgroup OOM `SIGKILL`. **Includes kernel `dentry` slab** — high negative-`ENOENT` path lookups inflate slab inside cgroup v2 and OOM-kill containers even with flat app RSS! |
| Swap / PIDs / IO | `memory.swap.max`, `pids.max`, `io.max`, `io.weight` | Set `memory.swap.max=0`. Watch `pids.max` (counts **threads + zombies**!). Core K8s still lacks declarative Pod block I/O limits (use CSI QoS / runtime `io.max`). |
| Stall telemetry | `{cpu,memory,io}.pressure` | Always check PSI inside cgroup v2 alongside host `mpstat`/`vmstat`. |

- **Container vs. VM & Visibility:** Inside containers `uptime`/`free`/`mpstat`/`vmstat`/`iostat` show **host** `/proc`/`/sys` without LXCFS — read cgroup v2, `systemd-cgtop`, or `nsenter`. Containers share kernel/dcache/OverlayFS (fast boot, noisy-neighbor L1/TLB contention); KVM VMs add isolation + `%steal` + double caching; microVMs (Firecracker/Kata) combine fast boot with a dedicated kernel.
- **JVM / Linux Process & Signal Contracts:**
  - **`RLIMIT_AS=infinity`:** Caps virtual space, breaking JVM reservations — cap physical RAM via cgroup v2 `memory.max`/`high` (`RLIMIT_RSS` is a no-op).
  - **`RLIMIT_NOFILE`:** systemd v240+ defaults `1024:524288` — raise soft+hard (`65536:524288`); watch `EMFILE` vs `ENFILE` (`file-max`).
  - **`posix_spawn`/`jspawnhelper` (JDK 13+):** Default `POSIX_SPAWN` avoids `fork()` overcommit on large heaps; always `waitFor()`/`destroyForcibly()` (zombies consume `pids.max`).
  - **HotSpot `SIGSEGV` & `libjsig.so`:** HotSpot hooks `SIGSEGV` (`ucontext_t` PC rewrite for implicit null checks/safepoints), `SIGUSR2`, `SIGQUIT` — preload **`libjsig.so`** if JNI libs install handlers.
  - **Safety Guards:** Ban JNI `select()` (`FD_SETSIZE=1024` stack smash); install `SIGTERM` handler or init reaper on container PID 1; never `tar` `/proc` (size `0`); never run `wss.pl` on `>100 GB` or swapping prod PIDs.

## 6. File Systems, `blk-mq`, NVMe, `fsync` & Small-File Container Physics

- **Logical vs. Physical I/O Divergence (5 causes):** (1) *Unrelated* (neighbors, RAID rebuild, backups), (2) *Indirect* (`readahead(2)`, dirty `flush` kthreads), (3) *Implicit* (`mmap(2)` faults/dirty write-backs without `read`/`write`), (4) *Deflated* (page cache hits, write cancellation, compression, `tmpfs`), (5) *Inflated* (metadata, record-size RMW, journaling double-writes, RAID parity — e.g., 1 B write to uncached 128 KB COW record -> `128 KB R + >128 KB W + metadata`).
- **Durability & Caching Modes:**
  - `O_SYNC`/`O_DSYNC` forces sync per write; prefer buffered writes + batched **`fsync(2)`** checkpointing (amortizes metadata + enables write cancellation).
  - `O_DIRECT` bypasses page cache/prefetch (requires sector/record alignment or `EINVAL`) — **does NOT imply `O_SYNC` durability**.
  - Mount with **`noatime`** (or default `relatime`) to skip read-induced metadata writes.
  - **VFS Unified Buffer Cache + Dcache:** `buffer_head` lives inside page cache (no double buffering). Dcache uses lockless RCU-walk + negative caching (`ENOENT`). Match I/O size to access pattern (`128 KB` seq ok; `128 KB` read for `8 KB` random DB lookup wastes `120 KB` + pollutes cache).
  - Watch full-FS cliffs (COW allocators switch time->space near full; ext4/XFS fragment; keep headroom). Cold page cache / DB buffer restarts cause `100×+` random-read cliffs (`5,000 × 5 ms = 25 s`) — prewarm (`pg_prewarm`/`autoprewarm`).
- **Kernel vs. Disk Time Taxonomy (`sysstat 12.3.1+` removed `svctm`!):**
  - OS queue wait: enqueue -> issue (`QUE(ms)` in `biosnoop -Q`, `I2D`/`M2D` in `btt`).
  - Device service time: issue -> IRQ completion (`LAT(ms)`, `D2C` in `btt`).
  - Total block request time: enqueue -> completion (`r_await`/`w_await`/`d_await`/`f_await` in `iostat`, `Q2C` in `btt`).
  - Block layer `SECTOR_SIZE` is **always 512 B** even on 4Kn NVMe (`4 KB` = `nr_sector 8`); prefer `args->bytes`.
- **Storage Media, RAID & `blk-mq` (classic `noop`/`deadline`/`cfq` removed Linux 5.0):**
  - Latency anchors: NVMe `10–20 µs`, disk DRAM `<100 µs`, flash `100–1,000 µs`, HDD seq `~1 ms` / random `~8 ms`, queued HDD `10–100+ ms`, degraded RAID-5/virtual `>1,000 ms`.
  - NAND writes by page (8 KB) and erases by block (256–512 KB) -> small random writes cause FTL write amp; use TRIM/`UNMAP`. Typical optimal: `4 KB` reads, `1 MB` writes. RAID-10/mirrors for random IOPS; RAID-5/6 suffer parity RMW on small random writes and cliff if controller BBU fails (silently flips write-back -> write-through).
  - Queue depths: SATA `32`, SAS `256`, NVMe `64k`/queue per CPU. **`blk-mq` schedulers:** `none` (NVMe passthrough), `mq-deadline` (anti-starvation), `kyber` (latency targets `read_lat_nsec`/`write_lat_nsec`), `bfq` (fairness/cgroup budgets). Use `iotop-c` or BPF `biotop`/`biosnoop` (never buggy `iotop 0.6`). Probe live latency safely with `ioping(1)`.
- **Small-File & Append-Only Container Storage Physics:**
  - Millions of tiny files waste `4 KB` FS blocks, fragment metadata, and exhaust fixed inode tables (`df -i`). Pack small immutable blobs into **multi-GB append-only container files** with **per-core RW active files** (eliminates write-lock serialization), compact offline, and track offsets in a local embedded index (SQLite/KV).
  - Keep large blobs (`>=1 MB`) out of LSM/row-cache DBs (use object storage like S3); separate immutable bodies from hot mutable metadata. Prefer append-only logs (`O(1)` seq write + `mmap`/local RocksDB state) over random-update B-trees on high-ingest paths. Offload blocking disk I/O off event loops (regular files return `EPERM` in `epoll_ctl`).

## 7. Failure Traces

| Temptation / Bug | Failure Trace | Sound Fix |
|---|---|---|
| **Swap enabled on JVM / stateless pod** | Heap pressure pages anon memory out -> next Full GC/concurrent mark swaps pages back synchronously -> multi-second/minute pauses, cluster cascades. | Disable swap (`memory.swap.max=0`), reserve non-heap headroom, fail fast + failover. |
| **Container `cpu.weight` burst illusion** | `10/100` weight bursts `100%` in empty staging -> drops to `10%` in packed prod with `0` `nr_throttled` -> mysterious `10×` latency spike. | Test under explicit `cpu.max`; inspect `nonvoluntary_ctxt_switches`, host `%idle`, `cpuset`, neighbor activity. |
| **Negative `dentry` slab leak in cgroup v2** | Random missing-path probes create millions of negative dentries accounted to cgroup v2 -> `memory.max` OOM `SIGKILL` despite flat JVM heap. | Monitor `memory.stat` (`slab`/`kernel`), keep `vm.vfs_cache_pressure=100`, bound/reject unauthenticated path misses. |
| **Setting `RLIMIT_AS` on JVM containers** | Virtual reservations (heap + code cache + metaspace + direct buffers) exceed `RLIMIT_AS` -> `mmap` `ENOMEM` crash at low RSS. | Set `RLIMIT_AS=infinity`; cap physical RAM via cgroup v2 `memory.max`/`memory.high`. |
| **Per-write `O_SYNC` or unaligned `1 B` COW write** | `O_SYNC` stalls every write on disk flush; `1 B` write to uncached `128 KB` ZFS record triggers `128 KB R + >128 KB W + COW`. | Buffer writes + batch `fsync(2)`; align record/stripe sizes; monitor RAID BBU health. |
| **THP `always` under fragmented RAM** | Heap growth triggers synchronous 2 MB kernel compaction -> `>100 ms–1 s` pause spikes (and THPs can swap). | Preallocate `vm.nr_hugepages` (`memlock` in KB) or benchmark `madvise` (ZGC) vs. `never` (DB/Valkey). |
| **Reading container `free`/`iostat`/`uptime`** | Sees host RAM/CPU/disk instead of container limits -> misses imminent OOM or blames wrong tenant. | Read cgroup v2 files, host `systemd-cgtop`, `nsenter`, or LXCFS-virtualized views. |
| **Missing `libjsig.so` or `fork()` on big heap** | Native JNI signal handler overwrites HotSpot `SIGSEGV` -> JVM crashes on implicit null check; legacy `fork()` fails overcommit on large heaps. | Preload `libjsig.so`; stay on OpenJDK 13+ `POSIX_SPAWN` (`jspawnhelper`); avoid `select()` (`FD_SETSIZE=1024`). |

## 8. Binary Pass/Fail Gates

- [ ] Swap disabled (`memory.swap.max=0`, `vmstat` `si == 0, so == 0`) on latency-sensitive/JVM production nodes; `vm.vfs_cache_pressure > 0`.
- [ ] All cgroup v2 quotas (`cpu.max`, `cpu.stat`, `memory.max`/`high` incl. slab, `pids.max`, `io.max`, `*.pressure`) inspected alongside physical HW.
- [ ] `RLIMIT_AS=infinity`, `RLIMIT_NOFILE` soft+hard raised explicitly (`>=65536` on high-concurrency servers), `RLIMIT_RTTIME` set on any RT thread, `libjsig.so` preloaded if native libs hook signals.
- [ ] `MALLOC_ARENA_MAX=2` or `4` evaluated on `>8`-core native-allocating JVMs; `HugePages` / `mTHP` benchmarked per workload (`always` avoided).
- [ ] `blk-mq` scheduler (`none`/`mq-deadline`/`kyber`), `noatime`, batched `fsync`, and `iostat` `r_await`/`w_await` (no `svctm`) verified.
- [ ] Tiny high-count blobs packed into append-only containers or object storage; blocking disk I/O kept off reactor event loops.
- [ ] No container-internal `free`/`mpstat`/`iostat`/`uptime` trusted as isolated metrics without cgroup v2 / LXCFS confirmation; `tar` never run on `/proc`.
