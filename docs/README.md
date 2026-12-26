# Documentation Map

Keep root and `docs/` lean. Put new docs only in the bucket that matches their purpose:

| Location | Purpose |
| --- | --- |
| [../README.md](../README.md) | Stack overview, local quick start, Swagger, load tests, security probes |
| [../CLAUDE.md](../CLAUDE.md) | Canonical contributor & agent engineering rules |
| [../AGENTS.md](../AGENTS.md) | Non-negotiable secrets/DLP hygiene rules |
| [../ARCHITECTURE.md](../ARCHITECTURE.md) | Package layout, request lifecycle, cross-cutting rationale |
| [../CONTRIBUTING.md](../CONTRIBUTING.md) | Local setup and pre-PR checklist |
| [../SECURITY.md](../SECURITY.md) | Vulnerability reporting policy |
| [adr/](adr/README.md) | Accepted Architecture Decision Records (ADRs) |
| [runbooks/](runbooks/) | Active operational runbooks & infrastructure checklists |
| [threat-model-and-sdr.md](threat-model-and-sdr.md) | Threat model & Security Design Review (SDR) |
| [data-retention-and-erasure-matrix.md](data-retention-and-erasure-matrix.md) | Retention TTLs, GDPR erasure paths, and table ownership |
| [legal/README.md](legal/README.md) | Starter EU & Hungarian legal page templates (Impresszum, Privacy, Workplace GPS, ÁSZF) & internal DPO registers |
| [backend-engineering-playbook.md](backend-engineering-playbook.md) | P0/P1 hardening backlog & adoption log |
| [frontend-agent-backend-guide.md](frontend-agent-backend-guide.md) | Agent-to-agent backend API, protocol, SSE, push & invariant guide for frontend codebases |

## Runbooks (`docs/runbooks/`)

- [backup-and-pitr-restore-runbook.md](runbooks/backup-and-pitr-restore-runbook.md) — pgBackRest/WAL-G backup, PITR restore, and re-erasure replay check
- [incident-response-runbook.md](runbooks/incident-response-runbook.md) — SEV-1..3 triage, roles, and postmortem template
- [network-and-realtime-ops-checklist.md](runbooks/network-and-realtime-ops-checklist.md) — SSE, reverse-proxy, and Valkey ops checklist
- [postgres-ops-and-admin-checklist.md](runbooks/postgres-ops-and-admin-checklist.md) — DB-admin / cloud / IaC controls (roles, RLS, PgBouncer, WAL, locks)
- [release-runbook.md](runbooks/release-runbook.md) — Pre-release PITR marker, `--migrate-only`, rollout, smoke, rollback
- [secrets-rotation-runbook.md](runbooks/secrets-rotation-runbook.md) — Zero-secret rotation runbook for every `AppConfig` key family

> Note: `docs/backend-skills/` is gitignored and holds local multi-session synthesis notes only. Compiled runtime skills live under `.agents/skills/`.
