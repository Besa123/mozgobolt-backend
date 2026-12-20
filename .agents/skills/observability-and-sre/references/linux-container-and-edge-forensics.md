# Linux, Container & Edge-Proxy Forensics — eBPF, /proc, JVM Dumps, NGINX/Envoy

Production forensics and edge-proxy instrumentation for Kotlin/JVM, Ktor, and containerized Linux workloads. Captures kernel, process, and reverse-proxy truth when application telemetry is absent, stalled, or ephemeral.

## Kernel and container eBPF observability

- **Use kernel-wide eBPF observability to close blind spots without app restarts.** Deploy Cilium Hubble for L3/L4/L7 network flow visibility, Tetragon for process-ancestry tracking and synchronous eBPF LSM enforcement (e.g., `Sigkill` on policy breach), and Falco, Tracee, or Inspektor Gadget for runtime syscall and container inspection.
- **Ship ephemeral container forensic state off-host before teardown.** Stream container start/stop image digests and UIDs, secret-access events, `exec` drift (binaries not present in the base image), mount changes, and failed syscalls to remote immutable storage continuously. Deleting a compromised or crash-looping pod destroys local container layer evidence.
- **Quarantine before destroying.** When compromise or live corruption is suspected, isolate the container via network policy quarantine, node taint/cordon, or checkpointing before terminating the workload so volatile memory and open file descriptors remain inspectable.
- **NEVER enable Linux `time` namespaces (`CLONE_NEWTIME`) across distributed containers.** Per-container monotonic or boottime offsets desynchronize trace timestamps, log ordering, and distributed lease/heartbeat age across pods on the same or sibling hosts.

## Linux process, stdio, signal, and socket forensics

- **Inspect `/proc/<pid>` before restarting a wedged process.** Read `/proc/<pid>/status`, `/proc/<pid>/limits`, `/proc/<pid>/fd`, `/proc/<pid>/stat`, and `/proc/<pid>/coredump_filter` to verify FD exhaustion, cgroup/ulimit ceilings, and thread states. Distinguish `S` (interruptible sleep) from `D` (uninterruptible disk/NFS I/O sleep — unkillable even by `SIGKILL`, and counted toward Linux load average).
- **Capture crashes via `systemd-coredump` / `coredumpctl`.** Route core dumps off ephemeral container filesystems into a managed crash pipeline with symbol/build-ID metadata (`coredumpctl info`) so post-crash memory state survives restart.
- **Capture JVM thread state without killing the process.** On JDK 21+, run `jcmd <pid> Thread.dump_to_file -format=json <path>` to capture platform and virtual threads cleanly. Beware `SIGQUIT` thread dumps writing to `stdout`: if `stdout` is piped to a blocked or slow log forwarder, `SIGQUIT` can stall the JVM.
- **Eliminate `stdio` buffering log duplication across `fork()`.** Flush `stdio` buffers before `fork()` (or write structured records via unbuffered/atomic syscalls) so buffered parent lines are not duplicated when child processes flush inherited buffers.
- **Preserve `WIFSIGNALED` / `WTERMSIG` exit visibility in process supervisors.** Surface whether a worker exited normally or died from a signal (`SIGKILL`/`SIGSEGV`), and never emit application exit codes `> 128` — shells encode signal termination as `128 + signum`, masking crashes as normal errors.
- **Export `getrusage()` resource-wait telemetry.** Track `ru_majflt` (major page faults requiring disk I/O — memory thrashing) and `ru_nvcsw` / `ru_nivcsw` (voluntary I/O waits vs involuntary CPU preemption) to separate CPU starvation from memory/disk stalls.
- **Harden local log-daemon and socket-inspection paths.** Send `SIGHUP` to reopen file descriptors on legacy disk-rotating log daemons; disable synchronous `fsync()` per message in `syslog`/`rsyslog` to prevent log-flood I/O DoS. Use `ss` (`NETLINK_SOCK_DIAG`) instead of scanning `/proc/net/tcp` under high socket counts, and pass `NI_NUMERICHOST | NI_NUMERICSERV` to `getnameinfo()` so blocking reverse PTR DNS lookups never stall logging or diagnostic paths.

## Edge-proxy telemetry (NGINX and Envoy in front of Ktor)

- **Propagate `$request_id` (`X-Request-ID`) end-to-end.** Generate or validate at the edge proxy, forward `X-Request-ID` to Ktor, echo it in the response header, and log it in both proxy and Ktor wide events.
- **Enable W3C Trace Context at the proxy with a dynamic debug OR-gate.** Use `ngx_otel_module` to propagate `traceparent`/`tracestate` and support a conditional 100% tracing OR-gate (e.g., `map` on an authorized debug header OR baseline head-sampling) so operators can capture complete traces for specific failing requests without raising global sampling.
- **Emit JSON edge logs that isolate proxy vs upstream time.** Use `log_format ... escape=json` with `$request_time` (total client duration), `$upstream_status`, `$upstream_response_time` (isolates Ktor/backend latency from slow mobile clients), `$realip_remote_addr`, and `$limit_req_status` (rate-limit outcomes). Suppress noisy health-check spam via conditional `access_log ... if=`.
- **Prefer rich native proxy stats over coarse status stubs.** `nginx-prometheus-exporter` (`1.5.x`) exposes connection/request counters, whereas Envoy `/stats/prometheus` provides per-cluster, per-route, retry, and outlier-detection histograms natively.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Delete a misbehaving or compromised container immediately. | Volatile memory, `exec` drift, open FDs, and failed syscalls vanish with the ephemeral overlay FS. | Stream eBPF telemetry off-host continuously; quarantine via checkpoint/network isolation/taint first. |
| Enable Linux `time` namespaces across distributed pods. | Per-container clock offsets reorder cross-service spans and corrupt lease/lag calculations. | Keep `CLONE_NEWTIME` disabled; synchronize host clocks with NTP/PTP. |
| Restart a hung service without checking `/proc/<pid>/stat` or thread dumps. | `D`-state I/O stalls or virtual-thread carrier pinning vanish on restart and recur hours later. | Check `/proc/<pid>/{status,limits,fd,stat}` and `jcmd Thread.dump_to_file -format=json` first. |
| Leave `fsync()` enabled per `syslog` line or PTR DNS enabled on log paths. | Log burst triggers synchronous disk flushes or DNS timeouts, stalling the request/logging path. | Disable per-line `syslog` `fsync()`; pass `NI_NUMERICHOST | NI_NUMERICSERV`; use `ss` (`sock_diag`). |
| Log only `$request_time` at NGINX without `$upstream_response_time`. | Slow mobile uploads look identical to slow Ktor handlers; SREs chase the wrong tier. | Emit JSON access logs with both `$request_time` and `$upstream_response_time` plus `$limit_req_status`. |

## Exact anchors

- **eBPF stack roles:** Cilium Hubble (network flows), Tetragon (process ancestry + LSM `Sigkill`), Falco/Tracee/Inspektor Gadget (syscall/container runtime forensics).
- **JVM 21+ live dump:** `jcmd <pid> Thread.dump_to_file -format=json <path>`.
- **Exit-code boundary:** reserve `0–125` for app codes; `128 + signum` signals fatal signal death (`WIFSIGNALED`).
- **NGINX JSON fields:** `$request_id`, `$request_time`, `$upstream_status`, `$upstream_response_time`, `$realip_remote_addr`, `$limit_req_status`, conditional `access_log ... if=`, `ngx_otel_module`.
