# Containers, Linux Process Hardening, Edge Proxy & Supply Chain

Concrete rules for PCI DSS v4.0.1 CDE segmentation, OCI/Kubernetes/microVM isolation, Linux process/memory/capability/IPC hardening, NGINX/Ingress reverse-proxy security, encrypted DNS, and CI/CD supply-chain integrity.

---

## 1. OCI Containers, Kubernetes, MicroVMs & Network Segmentation

- **PCI DSS v4.0.1 Level 1 CDE Segmentation:**
  - Isolate cardholder/regulated workloads in a red-zone Cardholder Data Environment (CDE) separated from green-zone services; include the **ingress gateway inside audit scope** when it terminates TLS or routes CDE traffic.
  - Run quarterly ASV external scans, authenticated internal scans, and semi-annual/annual segmentation penetration tests proving zero unintended reachability.
- **OCI Layer & Runtime Secret Traps:**
  - **Secrets survive `RUN rm` in OCI image layers** and leak via `Dockerfile` `ENV` or `/proc/<pid>/environ` — never bake secrets into layers, `ARG`, or `ENV`.
  - Pass build-time credentials exclusively via BuildKit **`--mount=type=secret`** (never cached in layers); deliver runtime secrets via `tmpfs` / Secrets Store CSI / KMS / Vault / **OpenBao** or workload identity (short-lived dynamic per-instance DB credentials).
  - Encrypt Kubernetes `etcd` at rest using **`EncryptionConfig` with KMS v2** (`kms` provider — never `aescbc` or unencrypted).
- **Hardened Container & Pod Baseline:**
  - Enforce non-root numeric `USER` (`runAsNonRoot: true`), **`hostUsers: false`** (user namespace isolation), `allowPrivilegeEscalation: false`, **`--cap-drop=all`** (re-add only strictly required `CAP_*`), and `readOnlyRootFilesystem: true` with **`recursiveReadOnly: Enabled`** mounts.
  - **Kernel-sharing boundary vs. microVMs:** Standard containers share the host Linux kernel; isolate untrusted or hostile multi-tenant workloads inside **Firecracker, Kata Containers, or gVisor** microVMs. Explicitly allowlist Kata pod annotations and **patch gVisor, Firecracker, and `containerd` monthly**.
  - Pin base and workload images strictly by **`@sha256:` immutable digests** (never `:latest`); rebuild and repave containers on a **scheduled cadence** with automated SBOM/CVE gating.
- **Vendor Sandboxing & Parser Isolation:** Run memory-safe parsers and isolate untrusted third-party/vendor binaries in strict sandboxes (e.g., **`nsjail`** with seccomp, namespaces, cgroups, and read-only binds).
- **Admin Surfaces, Health Probes & Egress Isolation:**
  - Replace root-over-SSH with **ACL-gated RPC Admin Servers** (or bastion-only SSH with session recording) bound to **non-public admin ports**.
  - Keep public `/livez` and `/readyz` probes minimal (status only — zero versions, dependency hosts, pool counts, or internal metadata; prevents CWE-200 / OWASP API8).
  - Enforce default-deny ingress **and** egress **`NetworkPolicy`**, Cloud **IMDSv2**, **SPIFFE/SPIRE SVIDs** for workload identity, and **multihomed egress route isolation** so regulated/PII traffic cannot leak off-VPN. Keep Infrastructure-as-Code (IaC) declarative and versioned for compliance and forensic auditability.

---

## 2. Linux Process, Memory, Capabilities & IPC Hardening

- **Core-Dump & Memory Secret Protection:**
  - Disable core dumps in production (**`RLIMIT_CORE=0`**, systemd **`LimitCORE=0`**, `fs.suid_dumpable=0`, `PR_SET_DUMPABLE=0`) so secrets never spill to disk; if crash collection is required, treat `kernel.core_pattern` pipe handlers as root-privileged trust boundaries.
  - Call **`mlock()`** on pages holding ephemeral/long-term secrets (prevent swap exposure) and overwrite/zeroize buffers immediately after use.
- **Privilege Drop, Exec & FD-Leak Hygiene:**
  - Drop privileges strictly in order **`supplementary groups -> GID -> UID`** using **`setresgid()` / `setresuid()`** (and verify the return value + inability to re-escalate).
  - Open files, sockets, epoll, and signal FDs atomically with **`O_CLOEXEC` / `SOCK_CLOEXEC` / `EPOLL_CLOEXEC` / `SFD_CLOEXEC`**; use **`execveat(..., AT_EMPTY_PATH)`** where supported to avoid path-swap races; create temp/lock files atomically with **`O_EXCL` / `mkstemp()`**.
  - **Ban `system()`, `execlp()`, and `execvp()`** (`PATH` hijack + shell injection); pass explicit full executable paths and argument arrays.
  - Enforce unprivileged **`kill()` EUID exclusion** assumptions (never rely on PID files alone across shared UIDs — isolate per-service UIDs).
- **Capabilities, Landlock & Attack-Surface Reduction:**
  - Apply minimal `CAP_*` sets, **`PR_SET_NO_NEW_PRIVS`**, controlled ambient capabilities only where unavoidable, and **Landlock** filesystem/network sandboxing for defense-in-depth.
  - Disable `io_uring` on hardened hosts/containers where not required (**`kernel.io_uring_disabled=2`**) to shrink kernel exploitation surface.
- **`AF_UNIX` Socket Hardening:** Place Unix domain sockets inside private `0700` directories (never world-writable `/tmp`, preventing socket pre-creation DoS/squatting) and validate peer identity via kernel-supplied **`SCM_CREDENTIALS`** (never trust caller-claimed PIDs/UIDs inside message payloads).

---

## 3. Reverse Proxy, NGINX, Ingress & Encrypted DNS

- **Upstream TLS & Client-IP Spoofing Guards:**
  - **NGINX `proxy_ssl_verify` defaults to `off`:** Explicitly set **`proxy_ssl_verify on`**, configure `proxy_ssl_trusted_certificate`, verify hostname (`proxy_ssl_server_name on`), and enforce upstream mTLS/CRL where required. Use **distinct internal TLS certs per architectural layer** so compromising one hop does not expose all layers.
  - Trust **`X-Forwarded-*`**, **`Forwarded` (RFC 7239)**, `X-Real-IP`, and **PROXY protocol** headers **strictly from allowlisted LB/proxy CIDRs** (`set_real_ip_from`); strip untrusted inbound forwarding headers at the perimeter.
- **TLS Protocol, `0-RTT`, ACME & EOL Ingress:**
  - Configure explicit **`ssl_protocols TLSv1.2 TLSv1.3;`** (TLS 1.3 RFC 8446 preferred, `KeyUpdate`, verified CA chain). When `ssl_early_data on` is enabled, guard idempotency with **RFC 8470 (`Early-Data: 1` -> `425 Too Early`)** on mutating routes.
  - **OCSP sunset (Let's Encrypt Aug 2025):** Do not depend on OCSP stapling for Let's Encrypt chains — automate **short-lived certificates via native ACME** with automated renewal and expiry alerting.
  - **EOL `ingress-nginx` risk (March 2026):** Migrate off unmaintained `ingress-nginx` (and eliminate annotation/snippet injection paths) to maintained Gateway API / Envoy / Coraza-backed ingress stacks.
- **Headers, Auth Subrequests, `secure_link`, WAF & Cache Locking:**
  - Implement Fetch CORS with an exact **`Origin` `map`** (never regex prefix/suffix or wildcard with credentials) + **`Vary: Origin`**; emit HSTS, CSP, and `X-Content-Type-Options: nosniff` on **all** blocks (use **`add_header_inherit merge;`** on NGINX **`1.29.3+`** so inner `add_header` directives do not silently wipe inherited security headers).
  - Strip request bodies on `auth_request` subrequests (`proxy_pass_request_body off; Content-Length ""`); beware **`auth_jwt` + `internal_redirect` phase-order DoS** (verify auth runs before expensive work); sign `secure_link` URLs with **HMAC-SHA256** (never MD5).
  - Replace EOL ModSecurity v2/v3 with **Coraza + OWASP CRS**. Isolate cache keys by tenant/origin/encoding/auth-variance and lock down **`proxy_cache_purge`** and **`/stub_status`** to internal admin ACLs only.
- **Encrypted DNS vs. DNSSEC:** Use **DoT (RFC 7858)**, **DoH (RFC 8484)**, or **DoQ (RFC 9250)** for **stub-to-resolver confidentiality** — complementary to, and distinct from, **DNSSEC (RFC 9364)** cryptographic integrity.

---

## 4. CI/CD Supply Chain & Observability Pipeline Security

- **Clean CI-Only Builds & Key Separation:**
  - Produce release artifacts solely in clean, ephemeral CI environments with **mirrored, signature-verified dependencies and CI plugins** (zero developer-laptop prod builds).
  - Enforce **orchestrator-vs-builder signing-key privilege separation**: CI builders produce artifacts; an isolated signing orchestrator holds release keys and verifies build provenance before signing.
- **Signing, SBOM, Secret Scanning & CVE Fitness Gates:**
  - Sign and verify artifacts with **`cosign` v3 `--bundle`** (Sigstore) and **`in-toto` v1** attestations, SHA-256 checksums, and **SLSA** provenance (**never MD5** for integrity, audit, or provenance); generate **SPDX 3.0 / CycloneDX 1.7** SBOMs plus **VEX** reachability statements.
  - Pin CI actions by immutable **commit SHA** (never mutable tags) and container images by **`@sha256:` digest**; lock down production so app, config, OS stack, network topology, and state change **only** through the audited automated pipeline (never hand-edits).
  - Wire an **automated CI/CD security fitness-function gate** (SBOM + **OSV / Trivy**) scanning **nested subdirectories and transitive lockfiles** (avoiding blind-spot misses like `CVE-2017-5638`) alongside **`gitleaks` / `trufflehog`** secret masking/scanning before secrets ever enter VCS history.
  - **Ban EOL / unpatched supply-chain components** (e.g., EOL `ingress-nginx`, abandoned serverless frameworks, floating Bitnami `:latest` images).
- **Observability Pipelines as Supply-Chain Surface:** Treat log shippers, collectors, and SIEM/telemetry SaaS agents as high-value supply-chain and exfiltration attack surfaces — pin versions/digests, minimize PII before egress, authenticate ingestion, and enforce egress allowlists.

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack / Failure Trace | Sound Fix |
|---|---|---|
| `RUN rm secret.key` or `ENV API_TOKEN=...` in `Dockerfile` | Secret persists in prior OCI layer or leaks via `kubectl describe` / `/proc/<pid>/environ` / child processes. | BuildKit `--mount=type=secret`; runtime `tmpfs`/CSI/KMS/OpenBao/workload identity; `etcd` `EncryptionConfig` KMS v2. |
| Share host kernel for untrusted multi-tenant code, or skip `LimitCORE=0` | Kernel CVE escapes container to host; crash dumps spill RAM secrets to disk; `system()`/`/tmp` socket lets local peer hijack execution. | Firecracker/Kata/gVisor microVMs + monthly patching; `RLIMIT_CORE=0`, `mlock()`, `O_CLOEXEC`, `groups->GID->UID`, Landlock, `0700` `AF_UNIX` + `SCM_CREDENTIALS`. |
| Leave NGINX `proxy_ssl_verify off`, omit `add_header_inherit merge`, or run EOL `ingress-nginx` | Upstream MitM intercepts plaintext proxy hop; inner `add_header` drops HSTS/CSP/`nosniff`; EOL ingress snippet injection compromises cluster. | `proxy_ssl_verify on` + mTLS; `set_real_ip_from` CIDR allowlists; `add_header_inherit merge` (`1.29.3+`); migrate off EOL ingress/ModSecurity to maintained stack + Coraza. |
| Directory-blind CVE scan, floating `:latest`, or builder holding release signing key | Nested lockfile misses critical CVE (`CVE-2017-5638`); compromised CI plugin signs trojanized image directly. | Clean CI-only builds + mirrored verified deps; orchestrator-vs-builder signing separation; `cosign` v3 `--bundle`, `in-toto` v1, SPDX 3.0/CycloneDX 1.7/VEX, OSV/Trivy + `gitleaks`/`trufflehog` gates. |
| Expose `/stub_status`, `proxy_cache_purge`, or verbose `/readyz` publicly | External caller flushes CDN cache (origin DoS) or enumerates DB hosts/versions (CWE-200 / API8). | Restrict admin/purge/status to ACL-gated non-public ports/RPC admin servers; return minimal status-only `/livez`/`/readyz`. |
