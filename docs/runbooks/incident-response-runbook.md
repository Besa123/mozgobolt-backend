# Incident Response & Blameless Postmortem Runbook (`P1-17`)

## 1. Severity Levels

| Severity | Criteria | Initial Ack | Update Cadence |
|---|---|---|---|
| **SEV-1 (Critical)** | Complete outage, auth failure, confirmed data/secret leak, or RPO breach | `15 min` | Every `30 min` |
| **SEV-2 (High)** | Degraded core journey (login, telemetry, live SSE), elevated 5xx, error-budget burn alert | `30 min` | Every `60 min` |
| **SEV-3 (Medium)** | Non-critical feature degraded, stale restore drill, isolated worker backlog | Next business day | Daily |

## 2. Three Roles (Assign Explicitly at Triage)
- **Incident Lead:** Coordinates mitigation, delegates work, declares severity changes and resolution. Do *not* solo-debug while leading.
- **Responder(s):** Investigates root cause, executes mitigations/rollbacks, collects logs/traces/metrics.
- **Comms Owner:** Posts status updates on the defined cadence (internal + customer-facing when impacted) and owns the timeline log.

## 3. Mitigation First
1. **Stabilize before forensics:** Roll back the last digest-pinned deploy, shed load, pause offending workers, or fail over.
2. **Preserve evidence:** Snapshot relevant `security_audit_log` rows, Prometheus graphs, JFR/GC logs, and trace IDs without copying raw secrets or PII into tickets/chat.
3. **Security incident:** Immediately trigger `docs/runbooks/secrets-rotation-runbook.md` if any credential may be exposed.

## 4. Blameless Postmortem Template (Due Within 5 Business Days for SEV-1 / SEV-2)

- **Incident ID / Date (UTC) / Severity:** `TODO`
- **Owner / Participants:** `TODO`
- **Impact (users, duration, SLO budget burned):** `TODO`
- **Timeline (UTC):** `TODO`
- **Contributing Factors** *(human error is never the root cause — inspect defaults, tools, alerts, and processes)*: `TODO`
- **What Worked / What Didn't:** `TODO`
- **Corrective Actions** *(owned, dated, concrete — including regression test or guardrail)*:

| Action | Owner | Due Date | Ticket / PR |
|---|---|---|---|
| `TODO` | `<owner>` | `YYYY-MM-DD` | `TODO` |
