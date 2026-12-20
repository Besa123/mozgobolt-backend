# Supply-Chain, Container & Admission Verification

Anchored to Kotlin/JVM, Gradle, Docker/OCI, GitHub Actions, Kubernetes/GitOps, SPDX 3.0, CycloneDX 1.7, SLSA v1.2, Sigstore/cosign, in-toto. Automated gates that verify every shipped artifact, image, manifest, and runtime policy before and after admission.

## 1. Build-time SBOMs, multi-platform scanning & signed VEX

- **Dual-layer SBOMs at build time:** generate BOTH **language-level SBOMs** (Gradle dependencies, runtime JARs, transitive coordinates) and **container-image SBOMs** (OS packages, libc/glibc/musl, TLS libs, binaries) in **SPDX 3.0** or **CycloneDX 1.7** format, attached as OCI referrers alongside the image digest.
- **Multi-`--platform` distro-advisory CVE scanning:** scan **every published architecture manifest** (e.g. `linux/amd64` and `linux/arm64`) using **distro-specific security advisories** (not generic NVD CPE string matching alone, which misreports backported fixes and misses distro advisories).
- **Signed VEX (Vulnerability Exploitability eXchange):** suppress non-exploitable CVEs (e.g. unused package path, unreached feature) only via **machine-readable, signed VEX statements** with explicit justification and expiration — never silently ignore findings in CI flags.
- **Continuous 24-hour registry rescans:** new CVEs emerge after images ship; re-scan every deployed and promoted registry digest on a **≤24-hour cadence** (plus on advisory feed updates) and trigger incident/patch workflows when active digests regress.
- **Immutable image & CI log-hygiene gates:** enforce immutable tag/digest policies in registries (no overwriting promoted tags); strip/redact secrets and sensitive tokens from CI build logs automatically and verify log redaction with synthetic canary tokens.

## 2. IaC, GitOps & policy-as-code scanning

- Run automated **static analysis and policy-as-code checks** on every Infrastructure-as-Code and GitOps change (Terraform/OpenTofu, Helm, Kustomize, Kubernetes manifests, CI workflows) before merge and deploy.
- Fail builds on privileged containers, `hostNetwork`/`hostPID`, writable root filesystems, missing resource requests/limits, wildcard RBAC/IAM permissions, unpinned `:latest` images, or plain-text secret literals.
- Validate preventive configuration-as-code schemas (cue/JSON Schema/CEL/OPA) in CI before applying to any cluster.

## 3. Admission control & cryptographic provenance gates

Enforce fail-closed admission verification (e.g. Kyverno, Gatekeeper, or native Kubernetes **ValidatingAdmissionPolicy / CEL**) before any workload schedules:

- **Signature & provenance verification:** require valid **Sigstore/cosign** signatures, **in-toto** attestations, and **SLSA v1.2** build-level provenance bound to trusted CI builder identities (OIDC workload identity, exact repo/workflow ref).
- **Digest pinning:** reject mutable image tags; require immutable `@sha256:...` digests matching the verified attestation subject.
- **Runtime hardening invariants:** verify non-root UID/GID, dropped Linux capabilities (`drop: [ALL]`), `allowPrivilegeEscalation: false`, and read-only root filesystem directly at admission time.

## 4. Active runtime enforcement verification (NetworkPolicy & seccomp)

Policy YAML existing in Git does **not** prove the runtime enforces it:

- **Active CNI `NetworkPolicy` enforcement test:** deploy an ephemeral probe pod pair inside CI/staging (allowed peer + disallowed peer) and assert the allowed flow succeeds **and** the disallowed flow is actually dropped by the CNI (many clusters silently run permissive CNIs that ignore `NetworkPolicy` resources).
- **Seccomp profile regression tests:** exercise real application startup, TLS/crypto paths, DNS, file I/O, and thread/GC creation under the exact production seccomp profile on **every JVM, glibc/musl, and Linux kernel upgrade** — runtime updates frequently introduce new syscalls (e.g. `clone3`, `rseq`, `io_uring`) that fail silently or crash under stale allowlists.
- **Dual privilege verification:** verify runtime behavior both **of** least privilege (blocked actions actually return `EACCES`/`403`) and **with** least privilege (legitimate hot paths still succeed under restricted IAM/RBAC/DB roles/seccomp).

## 5. Kotlin/JVM & CI anchors

- Pin Gradle wrapper, dependency lockfiles, `verification-metadata.xml`, base-image `@sha256:...` digests, and GitHub Actions commit SHAs.
- Emit CycloneDX/SPDX SBOM + SLSA v1.2 provenance + cosign keyless signature + Trivy/Grype distro-advisory scan in the release workflow; re-run CVE scan on a scheduled daily workflow against promoted digests.
- Never allow CI exceptions that bypass digest pinning, signature verification, or secret-leak log stripping.
