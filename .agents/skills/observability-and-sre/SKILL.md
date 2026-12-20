---
name: observability-and-sre
description: >-
  Design, implement, audit backend observability, SRE, and forensics on Kotlin/JVM, Ktor, Exposed,
  PostgreSQL, Valkey/Redis. Use for JSON logging + PII scrubbing, unified wide structured events (three
  pillars is legacy), OTel trace-first instrumentation, W3C trace context, sampling (head/tail/target/
  consistent), telemetry pipelines, analysis loop + ODD, coordinated omission, SLI/SLO/error-budget +
  burn alerts, on-call/ICS, postmortems, toil, datastore SRE (RPO/RTO). Not for ingest/
  fan-out, PostgreSQL internals/SQL, or infra/scaling.
---

# Observability, SRE Operations & Production Forensics: Agent Execution Spec

Principal discipline for making a Kotlin/JVM backend observable, operable, and forensically debuggable in production. Anchored to Ktor, Exposed, PostgreSQL 18, Valkey/Redis, S3, SSE, Docker/Linux.

## Activate When
- **Logging & PII scrubbing:** JSON schema, per-field disposition, cardinality budgets, CRLF/log-injection defense, redaction — user IDs only, never tokens/emails/PII.
- **Structured events & unified storage:** one wide high-cardinality structured event per unit of work, raw once, read-time aggregation; three-pillar silos are legacy for code you own.
- **Instrumentation & OpenTelemetry:** trace-first, auto + custom, context propagation (W3C traceparent/tracestate), span design, semantic conventions, schemas.
- **Sampling & pipelines:** head/tail, target-rate, consistent trace sampling with per-event weights; collect→normalize→secure→enrich→reduce→route.
- **Analysis & ODD:** core analysis loop (hypothesis→verify→dimension-diff), observability-driven development, agent context layers, ontologies/semantic contracts.
- **SLI/SLO/error-budget:** good-event ratios or threshold-aligned buckets (never pre-aggregated quantiles); event-based SLIs; burn-rate alerts; error-budget windows and release gating.
- **On-call & incident response:** pager-load anatomy, P1/P2/P3 + Sev 1-3, ICS (IC/CL/OL, 3Cs), mitigation-first, playbooks, shifts ≤12h.
- **Postmortems & toil:** blameless (what-not-who), owned P0/P1 actions, toil taxonomy + 50% cap, source-first reduction.
- **Overload recovery:** objective vs perceived overload, psychological-safety-first recovery, workload triage.
- **Reliability statistics:** MLE/MAP/posterior/HDI, queueing/durability math, SLO + error-budget + burndown reporting.
- **Debugging & forensics:** reproduce-before-fix, binary-search, one-variable, audit trail, prove-the-fix.
- **Datastore SRE & recovery:** RPO/RTO from SLRs; backup/WAL-freshness + replica-lag gauges; restore validation.

Sibling boundaries: geospatial-telemetry-and-fanout (ingest/fan-out/SSE), postgres-internals-and-ops / postgres-sql-and-query-craft (DB internals/SQL/EXPLAIN), scaling-infra-and-resilience (infra/scaling/chaos), threat-modeling-and-assurance (adversarial forensics), backend-verification-and-delivery (test/CI/canary), distributed-correctness (clocks/fencing/outbox).

## Tie-Breaker Order (Apply Strictly on Conflict)
1. **Reproduce-before-fix > speed.** Observe the actual low-level failure before fixing.
2. **User experience > internal state.** Alert on latency/errors/correctness, never logs/uptime.
3. **Burn rate > raw symptoms.** Page on budget burn rate, never raw thresholds or crash-looping jobs.
4. **Mitigation > full understanding.** Stop impact before root-cause analysis.
5. **Blameless system gap > personal blame.** Fix the safeguard, never "who".
6. **Eliminate toil at source > automate the symptom.**
7. **Unified structured events > three-pillar silos.** For code you own, store once wide/raw; derive views at read time.
8. **Weighted sampling > silent deletion.** Every kept event carries its inverse-probability weight; reconstruct counts/sums.
9. **PII/secret safety > diagnostic completeness.** Scrub even at the cost of a field.
10. **Proven recovery > backup existence.** A datastore is only as safe as its last proven restore against RPO/RTO.

## Pre-Work Algorithm
### Mode A: Designing / Implementing Observability
1. Fix the observability contract first: wide-event schema, trace ID (W3C), metric names/labels, sampling weights — before wiring code.
2. Fix the SLI before the SLO: good-event ratio + threshold-aligned buckets from the user journey; write the sentence and query together.
3. Instrument at boundaries (request, DB/Valkey/S3, external HTTP): trace ID + elapsed; capture expected vs actual on failure; propagate context inter- and intra-process.
4. Declare every field's disposition (scrub tokens/emails/PII); JSON logs defeat CRLF injection; bound label cardinality.
5. Choose sampling deliberately: carry weights, propagate one trace decision, buffer complete traces for tail sampling.
6. Build reproduce-before-fix in: make the failure fail on demand; record trigger sequence + initial state.

### Mode B: Auditing an Incident or a Fix
1. Reconstruct the audit trail (sequence, symptom, magnitude, timestamps, clocks) before forming a theory.
2. Binary-search the broken half; change one variable at a time; revert what did not do the expected thing.
3. Prove the fix (apply→pass, remove→fail, restore→pass); fix root cause + siblings; file a runbook entry.

## Binary Gates (Must Pass)
- [ ] **Correlation & hygiene:** trace ID + timestamp on every line; structured; zero tokens/emails/PII; injection defeated.
- [ ] **Unified events:** one wide structured event per unit of work, raw + high-cardinality, read-time aggregation; not pre-bucketed.
- [ ] **Sampling:** every kept event carries its weight; variable-rate aggregates are weighted; one propagated trace decision.
- [ ] **SLI/SLO discipline:** event-based good-event ratio or threshold-aligned histogram; SLO = target % with an error-budget window; dependencies composed.
- [ ] **Burn-rate alerting:** multi-window multi-burn-rate; all-out-failure + short-window budget alerts present; never page raw thresholds.
- [ ] **On-call/incident:** every alert has a playbook entry; P1/P2/P3 classified; ICS roles declared at start; mitigation before root-cause; shifts ≤12h.
- [ ] **Postmortem:** blameless ("what", not "who"); ≥1 P0/P1 owned+tracked bug per user-affecting outage; action items measurable.
- [ ] **Toil/overload:** objective toil measure tracked; 50% op-work cap respected; overload recovery starts with psychological safety.
- [ ] **Reproduce-before-fix:** failure reproduced on demand; trigger sequence written and replayed.
- [ ] **Proven causation:** toggled; no "it stopped failing"; root cause + siblings covered.
- [ ] **Complete audit trail:** observations/hypotheses/tests/results recorded; logs labeled and time-aligned.
- [ ] **Recovery proof:** declared RPO/RTO; backup/WAL + replica-lag gauges; restore validated continuously; rollback exercised per deploy.

## Hard NEVER Guards
- **NEVER** act on a hypothesis before observing the actual failure.
- **NEVER** ship observability-free production.
- **NEVER** log tokens, emails, PII, credentials, or raw untrusted strings — user IDs only.
- **NEVER** pre-aggregate/bucket/downsample high-cardinality telemetry at write time; keep raw events and aggregate at read time.
- **NEVER** keep metrics/logs/traces in separate silos for in-house code; the three-pillar split destroys relationships.
- **NEVER** define an SLI from pre-aggregated quantiles, a single internal link, or utilization alone.
- **NEVER** page on raw threshold symptoms, CPU/memory, or crash-looping jobs; never alert exactly at burn 1.0 or at exhaustion.
- **NEVER** use an arithmetic mean for skewed latency, discard the tail, or report a point estimate as certainty for small samples.
- **NEVER** average variable-rate sampled values or compute percentiles without weights; never report sampled-row count as population.
- **NEVER** let each service sample a trace independently, or buffer full traces inside instrumented app code for tail sampling.
- **NEVER** set a service SLO above an unmitigated hard dependency, or treat an SLO as an SLA/contract.
- **NEVER** report mean latency from a load test that waits for each response (coordinated omission); measure from true arrival time.
- **NEVER** blame an individual in a postmortem or treat "human error"/"train people better" as the root cause.
- **NEVER** explain a page as "transient"/"fixed itself"; root-cause every page.
- **NEVER** run 24h on-call, page for non-actionable/non-SLO symptoms, or relax thresholds to silence pages.
- **NEVER** change more than one variable at a time, or leave in a change that did not do what was expected.
- **NEVER** declare a fix from "it stopped failing"; prove it by remove/re-add.
- **NEVER** treat replication/RAID/a backup job as recovery without a proven restore against RPO/RTO.
- **NEVER** adopt a datastore from CP/AP labels or vendor docs without testing isolation/durability/partition behavior.

## Routing Table (Open Only What Applies)
| Task or Boundary | Open Reference |
|---|---|
| Wide events, unified storage, cardinality/dimensionality, wide-event field checklist | [references/structured-events-and-unified-observability.md](./references/structured-events-and-unified-observability.md) |
| OpenTelemetry trace-first, auto vs custom, span design, context propagation, schemas | [references/instrumentation-and-opentelemetry.md](./references/instrumentation-and-opentelemetry.md) |
| Sampling (weights, target-rate, consistent), telemetry pipelines | [references/sampling-and-telemetry-pipelines.md](./references/sampling-and-telemetry-pipelines.md) |
| Core analysis loop, ODD, agent context layers, ontologies/semantic contracts | [references/observability-analysis-and-development.md](./references/observability-analysis-and-development.md) |
| W3C Trace Context, OTel spec, Prometheus conventions, USE method, coordinated omission | [references/observability-standards-and-trace-context.md](./references/observability-standards-and-trace-context.md) |
| Reproduce-before-fix; binary-search; one-variable; system map | [references/incident-debugging-method.md](./references/incident-debugging-method.md) |
| Audit trail; check-the-plug; fresh-eyes; prove-the-fix; remote forensics | [references/incident-verification-and-audit.md](./references/incident-verification-and-audit.md) |
| Merged failure-trace table for incident pattern-matching | [references/debugging-failure-traces.md](./references/debugging-failure-traces.md) |
| SLI/SLO/error-budget definitions, event-based SLIs, percentiles, dependency composition | [references/slo-sli-and-error-budget-design.md](./references/slo-sli-and-error-budget-design.md) |
| Multi-window multi-burn-rate alerting, relative/predictive burn, helpful-alert gate | [references/slo-burn-rate-alerting-and-monitoring.md](./references/slo-burn-rate-alerting-and-monitoring.md) |
| Alert rule CI/PromQL/Alertmanager, `4xx` gray-area, dead-man/out-of-DC synthetics, chaos plane | [references/alert-engineering-and-synthetics.md](./references/alert-engineering-and-synthetics.md) |
| Distributed failure detectors, consensus/anti-entropy lag, DLQs, messaging patterns, pub/sub heartbeats | [references/messaging-and-distributed-telemetry.md](./references/messaging-and-distributed-telemetry.md) |
| Linux/eBPF/container forensics, JVM `Thread.dump_to_file`, NGINX/Envoy edge telemetry | [references/linux-container-and-edge-forensics.md](./references/linux-container-and-edge-forensics.md) |
| MLE/MAP/posterior/HDI, availability composition, queueing, durability math | [references/slo-statistics-and-reliability-math.md](./references/slo-statistics-and-reliability-math.md) |
| SLO adoption/rollout, data-property SLIs, evolution/revisit, reporting | [references/slo-culture-evolution-and-reporting.md](./references/slo-culture-evolution-and-reporting.md) |
| On-call pager-load anatomy, shifts/staffing, P1/P2/P3, ICS, mitigation-first, drills | [references/on-call-and-incident-response.md](./references/on-call-and-incident-response.md) |
| Blameless postmortems, action items, toil taxonomy + reduction, safe destructive automation | [references/postmortems-and-toil-reduction.md](./references/postmortems-and-toil-reduction.md) |
| Overload recognition/recovery, workload triage, team-health strategies | [references/sre-overload-and-team-ops.md](./references/sre-overload-and-team-ops.md) |
| Datastore RPO/RTO, backup/WAL + replica-lag gauges, restore-drill telemetry | [references/database-reliability-and-backup-recovery.md](./references/database-reliability-and-backup-recovery.md) |
| Datastore evaluation/vetting: isolation/durability/partition, support tiers | [references/datastore-evaluation-and-sre.md](./references/datastore-evaluation-and-sre.md) |
