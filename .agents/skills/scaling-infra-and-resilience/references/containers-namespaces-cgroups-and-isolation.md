# Containers, Namespaces, cgroups v2 & Workload Isolation

Shared-kernel boundaries, Linux namespaces, cgroups v2, rootless execution, sandboxes/micro-VMs, MAC/seccomp, immutable OCI supply chains, microsegmentation, and eBPF runtime enforcement for Kotlin/JVM, Ktor, PostgreSQL, Valkey, and Kubernetes workloads.

## 1. Shared-Kernel Boundary & Immutable Thin OS Hosts
- **Containers are ordinary host processes sharing one Linux kernel** (`>20M` LoC vs. `~50k` LoC hypervisor). A kernel vulnerability or host-root compromise exposes every container and secret on the node.
- Run production containers on minimal, immutable **Thin OS hosts** (Flatcar, Talos, Bottlerocket) hardened to CIS Linux/Docker/Kubernetes Benchmarks, with zero human SSH access and routine node replacement instead of in-place patching.
- **Control-plane isolation != runtime isolation:** Kubernetes namespaces + RBAC isolate the API server only, **never** worker-node processes. Containers inside the **same Pod** share `net` (same IP/`localhost`), `ipc`, and optionally `pid` (`shareProcessNamespace: true`).

## 2. The 8 Linux Namespaces & cgroups v2
- **Namespaces** (inspect via `lsns`):
  - `uts`: hostname/domain.
  - `pid`: isolated PID tree starting at PID 1. Always pass `--fork --mount-proc` with `unshare --pid` (else child fails `Cannot fork` and `ps` leaks host `/proc`).
  - `mnt`: mount table — prefer **`pivot_root`** over `chroot` (detaches old root instead of leaving it reachable).
  - `net`: interfaces, routes, netfilter, `veth` pair connecting to host bridge/CNI.
  - `user`: remaps UID/GID via `/proc/<pid>/uid_map` & `gid_map`. **Capability scoping dates to Linux 3.8** — UID 0 inside `CLONE_NEWUSER` holds caps solely inside that namespace, NOT host root. *Caveat:* unprivileged userns creation widens kernel attack surface (netfilter, overlayfs) via namespace-local `CAP_SYS_ADMIN`.
  - `ipc`: System V IPC & POSIX queues.
  - `cgroup`: hides ancestor cgroup paths (`/proc/self/cgroup` shows `0::/`).
  - `time`: **NEVER enable on distributed workloads** — offsetting `CLOCK_MONOTONIC`/`CLOCK_BOOTTIME` corrupts trace/log correlation and enables timestamp obfuscation.
- **cgroups v2 unified hierarchy (`/sys/fs/cgroup`):**
  - Kubernetes **v1.35+ defaults `failCgroupV1: true`** (manual `cgroupDriver` deprecated in favor of auto-detection).
  - Always set **`memory.max`** (plus `memory.high` throttling headroom; default is unlimited `max`), **`cpu.max`**, and **`pids.max`** (`--pids-limit`, Kubelet `podPidsLimit`, and K8s 1.38 Alpha `spec.resources.limits.pids` `128–16384` enforced as `min(node, pod)`). Kill runaway groups atomically via `echo 1 > cgroup.kill`.
  - Monitor `memory.stat` (`slab_reclaimable`/`slab_unreclaimable`) for temp-file `dentry`/`inode` buildup causing unexpected OOM `SIGKILL`s.

## 3. Root, Capabilities, `setuid` & Rootless Execution
- **Container root = host root** unless remapped via `user` namespaces (`hostUsers: false`, **GA K8s v1.36**, requires **Linux `>= 6.3`** for `tmpfs` idmap mounts + `runc >= 1.2` / `crun >= 1.9`; `KubeletInUserNamespace` Beta in K8s v1.37) or non-root `USER` / `runAsUser`. Under rootful Docker, `docker` group membership or `/var/run/docker.sock` mount = full host root.
- **Dedicated non-root UID per service:** Never share `nobody` or a generic app UID across services (same-UID processes can inspect memory and `/tmp`). Use numeric `UID:GID` avoiding host UID 0 collisions (`userns-remap`), private `0700` socket/pipe dirs, bounded `tmpfs` `/tmp`, canonical paths, and post-connect auth to prevent IPC/port squatting.
- **Capabilities (`--cap-drop=all`):** Docker keeps ~14 defaults; `--privileged` grants all (incl. `CAP_SYS_ADMIN`, `CAP_NET_ADMIN`, `CAP_BPF` — Linux 5.8 split `CAP_BPF` & `CAP_PERFMON` out of `CAP_SYS_ADMIN`). Drop **all**, add back only eBPF `capable`-profiled minimums.
  - Prefer safe sysctl **`net.ipv4.ip_unprivileged_port_start = 0`** (K8s safe sysctl since v1.22; kernel default `1024`) over `CAP_NET_BIND_SERVICE` to bind `< 1024` as non-root.
  - Prefer **`net.ipv4.ping_group_range`** over `CAP_NET_RAW` (or omit `ping` from prod images).
- **`setuid`/`setgid` neutralization:** Root-owned `4755` binaries (or `bash -p`) silently re-escalate non-root `USER` to `euid=0`. **Strip `setuid`/`setgid` bits at build time** AND set `--security-opt no-new-privileges` / `allowPrivilegeEscalation: false`.
- **Rootless builds & runtimes:** Prefer Podman (rootless by default), rootless `buildkitd`, or daemonless **`jib` / `ko`** on isolated ephemeral CI runners outside prod clusters. Never mount `/var/run/docker.sock` in production or shared CI.

## 4. Hard Multitenancy, Sandboxes & Micro-VMs
- Standard containers are **unsuitable for untrusted multitenancy**. Isolate untrusted tenants with dedicated VMs/bare metal, **gVisor** (`runsc`: user-space kernel Sentry + Gofer proxy, hides workload processes from host `ps`), **Kata Containers 4.0 / Firecracker micro-VMs** (Cloud Hypervisor, Edera; `~100 ms` boot, separate guest kernel per pod), or sandboxed **Wasm / WASI 0.2** runtimes — trading slight CPU/RAM overhead and reduced host-wide eBPF visibility for isolation.
- **Sandboxes & runtimes are software — patch monthly:**
  - **containerd 2.x LTS (2.0–2.2+):** patch past checkpoint/sandbox CVEs (`CVE-2026-95837`, `CVE-2026-95838`, `CVE-2026-53488`). Docker Engine **28** hardens default bridge firewall rules; Docker **29** defaults new Linux installs to the `containerd` image store.
  - **gVisor (`release-20261130.0+`):** patch past `systrap`/`DirectFS` escape chains.
  - **Kata 4.0:** rolling monthly releases (no old-branch backports) — **allowlist RuntimeClass pod annotations at admission control** to block arbitrary hypervisor/bind-mount overrides (`CVE-2026-50540`, `CVE-2026-86072`).
  - **Firecracker (`>= 1.14.4/1.15.1` & `>= 1.16.2/1.17.0+`):** patch past `virtio-pci` and snapshot remap flaws (`CVE-2026-5747`, `CVE-2026-122192`); never load untrusted snapshots.

## 5. Layered Syscall Filtering, MAC, PSA & Read-Only Mounts
- **Seccomp (`seccomp-bpf`):** Default profile blocks 40+ of ~350–450+ syscalls (`clock_adjtime`, `clock_settime`, module loads, unnamespaced keyring `request_key`/`keyctl`). Enforce `seccompProfile.type: RuntimeDefault` (`SeccompDefault` GA K8s v1.27). Regression-test custom seccomp allowlists on **every** kernel, glibc/musl, and JVM upgrade.
- **MAC (AppArmor & SELinux):** Prefer **label/syscall-mediated MAC (SELinux / `seccomp-bpf`)** over mutable path-based rules (AppArmor paths fail on renames, symlinks, `/tmp`, and non-file objects). Native K8s **`securityContext.appArmorProfile`** is **GA in v1.31**; **`SELinuxMount`** is **GA in v1.37** (applies contexts via mount options without slow recursive file relabeling). Remember static MAC/seccomp cannot stop vulnerabilities inside *allowed* syscalls or miss in-profile fileless abuse.
- **Pod Security Admission (PSA):** `PodSecurityPolicy` was removed in K8s 1.25. Label namespaces with `pod-security.kubernetes.io/enforce: restricted` (+ `audit`/`warn`), layered with **CEL `ValidatingAdmissionPolicy`**, Kyverno, or OPA Gatekeeper for signatures, digests, and annotation allowlists.
- **Read-only rootfs & `recursiveReadOnly`:** Set `readOnlyRootFilesystem: true` (`--read-only`) + bounded `tmpfs` scratch mounts. On read-only mounts containing nested submounts, set **`volumeMounts[].recursiveReadOnly: Enabled`** (**GA K8s v1.33**) + `mountPropagation: None`. Ban writable `/var/log`, `/`, `/etc`, `/bin`, `/usr/bin`, or sensitive `hostPath` mounts (root container symlink in `/var/log` -> `/etc/shadow` leaks host files via `kubectl logs`!).
- **Workload identity:** Assign a dedicated K8s **`ServiceAccount` per microservice** (never `default`) for SPIFFE/OIDC mTLS identity.

## 6. Image Integrity, Supply Chain (SLSA v1.2) & GitOps
- **Append-only layer leak trap:** OCI images store layer tarballs + `config.json`/history. Deleting a file via a later `RUN rm` leaves it **fully extractable** via `docker save` -> `jq '.history'` / `tar -xf blobs/sha256/*`. Pass build secrets strictly via **BuildKit ephemeral mounts** (`docker build --secret id=<id>,src=<file>` + `RUN --mount=type=secret,id=<id>`).
- **Minimal multistage builds & runtime immutability:** Compile/verify in builder stage -> copy onto `scratch`, `distroless`, `Alpine` (`~5–50 MB`), or minimal hardened JRE (`Jib` / `GraalVM` native — check musl/glibc compatibility; zero shell, `curl`, compilers, or debuggers in prod; avoid bloated images like Windows Server Core `~5–7 GB` vs. Nano Server `~295–501 MB`). Ban runtime `apt`/`apk`/`curl` installs and enforce binary **drift prevention**. Ban unverified community/marketplace base images.
- **Digest pinning & multi-arch scanning:** Tags (`:latest`, semver) are mutable — pin **`@sha256:<digest>`** everywhere (manifests, SBOMs, scans, admission). Scan **all target `--platform` architectures** (`amd64`, `arm64`) in CI and every `24 h` using **distro-advisory feeds** (incl. Alpine `secdb.alpinelinux.org` / `aports` `secfixes`, not NVD-only which misreports backports and misses renamed subpackages) + signed **VEX** (`affected`, `not_affected`, `fixed`, `under_investigation`).
- **SBOM, Signing & Admission (`OWASP Top 10:2025 A03` / `SLSA v1.2`):**
  - Generate **both** language-level build SBOMs (Gradle/Maven/Go plugins — defeats dependency confusion & hallucinated packages) and container SBOMs (**SPDX 3.0** / **CycloneDX 1.7**).
  - Sign images/SBOMs/attestations with **Sigstore `cosign` v3** (`--bundle` `.sigstore.json`, keyless OIDC + Fulcio/Rekor) or **Notation v1.3**; wrap provenance in **`in-toto` Statement v1** (**SLSA v1.2 Source + Build L1–L3**); attach via **OCI 1.1 Referrers API** inline with the image digest (never an external async hash-keyed DB).
  - **Privilege-separate CI/CD:** Trusted orchestrator holds the signing key and fetches declared inputs hermetically; untrusted user build scripts run in an isolated unprivileged sandbox without key access.
  - Enforce at a non-bypassable cluster choke point (**`ValidatingAdmissionPolicy` CEL** / Kyverno / Gatekeeper / Binary Authorization) with one unambiguous policy per deployment.
- **GitOps & acquired-code governance:** Deploy via ArgoCD/Flux with human cluster access read-only — shift trust boundary to Git (signed commits/tags, peer review, no force-push, FIDO2 MFA, short-lived OIDC CI tokens, separated app vs. IaC repos). Maintain a centralized dependency inventory with **`<= 4 h` CVE triage SLA**; before adopting any 3rd-party container/appliance, build an outside-in surface model (processes, listening ports, admin/recovery hooks, filesystem diffs, CVEs).

## 7. Microsegmentation, Zero-Trust Transport, Secrets & eBPF Runtime
- **Default-deny `NetworkPolicy` (both `Ingress` AND `Egress`):** Audit **additive union semantics** across policies and **actively test that the CNI actually enforces `NetworkPolicy`** (never assume — silent no-op is common!). Layer L7 policies (`CiliumNetworkPolicy`, Istio `AuthorizationPolicy`) over L3/L4. Trigger mandatory mini-threat-model + negative deny-matrix testing on every firewall/`NetworkPolicy`/Ingress/IAM diff.
- **eBPF CNIs & `nftables`:** `kube-proxy` `iptables` scales `O(rules)` — adopt **Cilium / Calico eBPF** (`O(1)` routing + policy) or `kube-proxy` **`nftables` mode** (default path in K8s 1.37).
- **Zero-trust encryption & mesh coverage:**
  - Node-to-node encryption: **WireGuard** (`wg0`, UDP `51820`; *upstream WireGuard is **not** FIPS 140-3 validated* — use **IPSec** or FIPS-validated WireGuard modules where mandated).
  - Workload mTLS: **SPIFFE/SPIRE** (X.509/JWT-SVIDs) + **sidecarless meshes** (Cilium eBPF, **Istio Ambient GA**: node L4 `ztunnel` + optional Envoy L7 waypoints) avoiding sidecar-per-pod CPU/RAM bloat and shared-`netns` bypass; keep shared utilities as compile-time libraries rather than runtime shared services to avoid coupled scaling. Verify mesh covers **non-HTTP TCP/DB traffic** too!
  - In sidecar pods, **drop `CAP_NET_ADMIN`** from app containers so compromised apps cannot rewrite `iptables` to bypass the sidecar. Never enable TLS `skip verify` or share one cert across services.
  - **K8s cert revocation gap:** `kube-apiserver` has **no native CRL/OCSP** for client/kubelet X.509 certs. Mitigate with short-lived certs + auto-rotation (`rotateCertificates: true`), **OIDC** for human access, and CA rotation as last resort.
- **Secrets delivery (zero `ENV` / plaintext `etcd`):** Base64 != encryption! Enable API-server `EncryptionConfig` with **KMS provider** (never `aescbc`) + regular 6-step key rotation, or bypass `etcd` via **Secrets Store CSI Driver** mounting into `tmpfs` with `inotify` reload (or External Secrets Operator with KMS-encrypted `etcd`). Lock `Secret` RBAC write-only for humans.
- **eBPF runtime security & forensics:** User-space killers lose the race against fast secret exfiltration, `LD_PRELOAD` misses static binaries, and `ptrace` stalls under `ptrace_scope=1`. Deploy **eBPF LSM enforcement** (**Cilium Tetragon** `TracingPolicy` on `security_file_permission`/`security_mmap_file` with synchronous kernel **`Sigkill`**, plus Falco/Tracee/Hubble/Kiali). On compromise: quarantine first (taint node + isolating `NetworkPolicy`, `docker pause`+`commit`, or Kubelet `POST /checkpoint/{ns}/{pod}/{container}` Beta w/ patched containerd + restricted IR RBAC) and ship exec/mount/network/failed-access events to SIEM before teardown.

## 8. Hardened Pod Spec Reference Skeleton
```yaml
spec:
  serviceAccountName: <dedicated-sa>
  hostUsers: false                       # K8s 1.36 GA (kernel >= 6.3 + runc >= 1.2)
  automountServiceAccountToken: false    # enable only if calling K8s API
  securityContext:
    runAsNonRoot: true
    runAsUser: 10001
    runAsGroup: 10001
    fsGroup: 10001
    seccompProfile: { type: RuntimeDefault }
    sysctls:
      - { name: net.ipv4.ip_unprivileged_port_start, value: "0" }
  containers:
    - name: app
      image: <registry>/<app>@sha256:<digest>
      securityContext:
        allowPrivilegeEscalation: false
        readOnlyRootFilesystem: true
        capabilities: { drop: ["ALL"] }
        appArmorProfile: { type: RuntimeDefault }  # GA K8s 1.31
      resources:
        requests: { cpu: "500m", memory: "512Mi" }
        limits:   { memory: "512Mi" }
      volumeMounts:
        - { name: tmp, mountPath: /tmp }
        - { name: secrets, mountPath: /run/secrets, readOnly: true, recursiveReadOnly: Enabled }
  volumes:
    - { name: tmp, emptyDir: { medium: Memory, sizeLimit: 64Mi } }
    - { name: secrets, csi: { driver: secrets-store.csi.k8s.io, readOnly: true } }
```
