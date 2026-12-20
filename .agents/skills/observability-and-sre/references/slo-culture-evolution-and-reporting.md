# SLO Culture, Evolution & Reporting — Adoption, Data Properties, Definition Docs

Imperative discipline for adopting SLOs as an operating change, keeping definitions honest as the service evolves, and reporting reliability on a Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis backend. SLOs are a process, not a project.

## Adoption: buy-in, first policy, rollout

- **Treat adoption as an organizational operating change, not an instrumentation install.** Adding metrics/alerts/config is easy; changing how the org prioritizes is not. People first, then processes, then technology.
- **Get buy-in in order:** engineering + operations → product → leadership → legal → QA (QA is informed, not asked for approval). Secure agreement in principle first; defer concrete policy details until product and leadership are involved.
- **Start with exactly one error-budget policy in year one:** a "no new features" feature-freeze policy. A freeze is not a stop on all work — it stops shipping new features while reliability-improving changes and operations-driven work continue.
- **Pre-decide how a freeze can be broken:** a thaw tax (e.g. 50%: 2 days unfrozen in a 12-day freeze adds 3 days) is preferred over unbounded "silver bullet" exceptions.
- **Enforce the first invocation strictly.** The first budget exhaustion is the adoption test; an improvised "exception this one time" makes serious adoption unlikely.
- **Start with one portion of one product / one failure domain**, a few SLIs → a few SLOs → one policy. Review targets monthly/quarterly at first, then 6-monthly/yearly.
- **Six ordered stages:** get buy-in → prioritize the work → implement → use → iterate → advocate. Prioritization is where buy-in relapses; make SLO work visible in tickets/sprint/OKRs with an accountable owner.

## Data-property SLIs (when the service's success metric is data)

- **Data reliability is its own discipline.** Availability/latency failures are temporary; durability/consistency/integrity failures can be irreversible. Budget per application or dataset, and make each trade-off explicit.
- **Freshness** = the gap between available data and the latest source input — not elapsed age. Record per-component interaction timestamps to locate the bottleneck.
- **For streaming pipelines, monitor two watermarks, not throughput.** Throughput misses a single poisoned key stalling downstream; event-time lag alone cannot separate healthy buffering/replay from a stuck pipeline. Track both event-time watermark lag (data delay) and processing-time/system lag (oldest unfinished operation): both rising ⇒ stuck system; event-time rising with processing-time flat ⇒ healthy backlog. Expose the per-buffer oldest in-flight key/timestamp.
- **Completeness** = coverage (all expected items/fields present). Audit ingestion counts and verify required fields; sample deliberately only when a statistically sufficient subset is acceptable, never when financial/regulatory duties demand every record.
- **Consistency** = copies agree. Compare ≥2 representations against an authority; bound the eventual-consistency delay users can tolerate, or pay for strong consistency (quorums/consensus/2PC).
- **Accuracy** = conformity to real-world facts (≠ schema conformance); verify against an authoritative reference or physical true-up.
- **Validity** = conformance to schemas/business rules. Fix at the source and require upstream producers to own a validity SLO — never clean data in the middle of a pipeline.
- **Correctness = validity + accuracy**; neither implies the other.
- **Integrity** = trustworthiness under improper modification (lineage, retention, auditability). Combine periodic scans with on-access and transaction/attestation checks.
- **Durability** = likelihood a known-healthy copy exists when accessed. Monitor P90-something replica-degraded residence time and its velocity; include metadata (keys, indices, preference graphs) in recovery planning.
- **Bounded-Context (BC) Data Product SLAs & DPQ alerting:** monitor every BC-owned data product for **freshness**, **availability**, and **schema stability** at the producer boundary, and alert continuously on Data Product Quantum (DPQ) downtime, watermark gaps, and policy-compliance drift.

## Evolution: revisit triggers and change discipline

- **Keep definitions easy to understand and discoverable as they change.** Revisits keep definitions aligned, not frozen.
- **Treat the first target as a guess.** Measure before committing; monitor a guessed target closely and change it frequently.
- **A hard dependency is a reliability ceiling.** Adding replicas does not change its per-request failure probability unless the service is genuinely distributed. Plan against declared dependency SLOs, not best observed history (a 99.98% service on a 99.95% dependency implies 99.93%).
- **Listen to users as a continuous loop**, not a one-time step. A budget/user-happiness mismatch (always out of budget but users happy, or always in budget but unhappy) means the SLO is misdefined.
- **Failures must move the SLO data.** A user-visible outage that burns no budget means measurement/calculation is wrong — inspect SLIs → SLOs → error-budget windows in that order.
- **Revisit triggers:** a regular schedule (mandatory, even a two-minute "no change"); any budget-burning incident (ask "does the target still make sense?", allow "no change"); dependency/platform SLO changes; dependency add/retire; tooling/scrape/retention changes; market/competitor/SLA/tier changes; business-critical periods (Black Friday) and long emergencies.
- **Consistently outperforming a target resets user expectations.** Either accept the higher de facto SLO or deliberately spend the surplus.
- **Aspirational SLOs** target a state the service cannot yet meet; iterate upward only after sustaining each level.

## Definition document (the governed record)

Keep one standardized, discoverable definition per SLO with these fields:

- **Identity:** service name; dashboard link; primary author(s); owning team; collaborators.
- **Dates:** original proposal date; last-updated (increment at every revisit, even "no change"); approval/implementation date; next revisit date; prior versions retained.
- **Approvers:** multiple stakeholders — never one person/team. Include ≥1–2 senior engineers outside the responsible team, representatives of a reasonable number of dependent teams, and responsible-team members (operators + code contributors). Record sign-off status/date. Approvers are distinct from the owner (who can mandate a focus change).
- **Service overview:** one user-view paragraph any department can understand (plus links).
- **SLI/SLO table:** for each SLI, name the part/component and category, give a human-readable description AND the exact query, and list the SLO(s) it informs (one SLI may drive multiple SLOs, e.g. "95% < 200 ms" and "98% < 400 ms").
- **Rationale + revision history:** why these SLIs/SLOs were chosen; revision table (revision #, date, summary).
- **Revisit schedule** (monthly at first, tapering to quarterly/yearly) and **error-budget policy** (threshold → concrete action; never narrative-only).
- **Consolidated external links:** all deeper docs, dashboards, and source in one place.

**Keep status live, not manually maintained.** Link/embed a dashboard for current SLO and error-budget status; co-locate the definition with the actual SLO configs, metrics definitions, and monitoring queries so documentation cannot drift from what is measured.

## Reporting: SLO status + error-budget status + burndown

- **Report user unreliability, not incident/severity/MTTX counts.** Incident counts start from an undefined unit; severity buckets flap and ignore time-of-day/business context; MTTX averages hide how users actually suffered (20×20 min = 400 min vs one 3-h outage = 180 min).
- **Report three things together:**
  1. **SLO status** — a Boolean/string "meeting / not meeting" current indicator (useful to dependent teams; "meeting" ≠ "nothing is wrong").
  2. **Error-budget status** — remaining budget against a defined window (rolling or fixed, fixed for reporting), reported as a point-in-time value AND a time series. Prefer time-based for humans ("17 minutes remaining").
  3. **Reliability burndown** — the flexible-window percentage of recent good vs bad events, reviewed in daily/weekly syncs (not an always-on screen).
- **Dashboard protocol & service operability scores:** maintain **audience-tailored dashboards-as-code (DSL)** (executive SLO status vs on-call triage vs deep subsystem view) with binary/string current status, SLI-violations graph, burndown graph, remaining-budget line + numeric value, links to definitions, and nonvisual access. Track **System Operability Scores** in the service catalog (SLO coverage, runbooks, dashboards, correlation/trace IDs, ownership) as a mandatory day-one production readiness gate.
- **Host the public status page independently** of the infrastructure whose failure it must report.
- **Weight error fractions by duration:** a period at error fraction p for duration d contributes `p × d` of unreliability (50% × 6 min = 3 min; 100% × 30 min = 30 min; sum arbitrary mixes).
- **Never measure security by CVE count.** The easiest way to cut the count is to stop finding; disclose attacks/vulnerabilities and pair transparency with fast patching.

## Delivery & flow metrics (DORA and global flow)

- **Measure global flow, not local activity.** Track cycle time (deploying a one-line change, repeatably) plus MTBF/MTTR; keep info radiators visible; preserve commit traceability through the pipeline.
- **DORA four key metrics classify delivery performance:** deployment frequency, lead time for changes, time to restore (MTTR), and change-failure rate. There is no speed–stability trade-off: the practices that ship faster also fail less.
- **Utilization is a NEGATIVE predictor of delivery performance** — do not optimize for high individual utilization.
- **Triangulate every metric.** Each measure is a proxy; combine threshold + rate-of-change, multi-metric telemetry, surveys, and SME judgment rather than trusting one number.
- **Five-whys is a root-cause starter, not the verdict.** Repeat "why" until the systemic cause (process/design) is named, not the person.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Treat SLO adoption as a one-off project. | SLIs go stale, monitoring misconfigured, targets drift; the process decays after initial success. | Scheduled revisits; rotate reviewers; re-approve definitions on a cadence. |
| "Make an exception this one time" at the first freeze. | The first exhaustion tests whether the org is serious; one waiver makes adoption unlikely. | Enforce strictly unless it risks the company; use a thaw tax, not an improvised waiver. |
| Launch SLOs org-wide at once. | Too many stakeholders; "we're not Google" objections; hard to maintain. | One product portion / failure domain; a few SLIs → few SLOs → one policy. |
| Treat availability/latency as the whole reliability story. | Service is "up" and fast, but data is stale/contradictory/corrupted. | Add data-property objectives; budget per dataset. |
| Equate freshness with data age. | A minute-old copy called fresh despite a newer source event. | Define freshness as gap to the latest source input; record per-component timestamps. |
| Acknowledge a write before copies agree. | Two systems report different balances after an acknowledged write. | Define consistency against ≥2 representations; bound the delay or pay for strong consistency. |
| Count rows and call the dataset complete. | Required fields missing while row count passes. | Audit ingestion + required fields; verify shape. |
| Use schema validity as a proxy for truth. | An age in range but wrong by years passes validation. | Measure validity and accuracy separately; verify against an authoritative reference. |
| Clean data in the middle of a pipeline. | Upstream stays broken; pipeline accumulates cleanup maintenance. | Fix at the source; upstream producers own a validity SLO. |
| Add replicas to beat a hard dependency. | A 99% dependency still caps each request at 99% regardless of replica count. | Redesign/distribute, or accept the lower composed target. |
| Run above target for months without revisiting. | Users learn to expect the higher level; every change needs more care. | Accept the stricter SLO or deliberately spend the surplus. |
| Report reliability by incident/severity/MTTX counts. | Incident definition ambiguous; severity flaps; MTTX hides total unreliability. | Report through a meaningful SLI + SLO + error budget + burndown. |
| Set a goal to reduce CVE count. | Easiest way is to stop finding; security worsens while the metric improves. | Disclose + patch quickly; pair transparency with fast patching. |
| Keep status in a manually maintained document. | Readers see stale status; docs drift from what tooling measures. | Link/embed live status; co-locate docs with configs/queries. |
| Approve a definition with one person/team. | One perspective insufficient; teams blind to dependents; approver mistaken for owner. | Multiple stakeholders incl. outside senior engineers + dependent reps; record sign-off. |
| Host the status page on the reported infrastructure. | When it goes down you cannot report the outage. | Use a vendor/independent status channel. |
| Leave a definition as a target number only. | Ownership/approval/revision/policy/SLI-query all unclear; unauditable. | Complete the standardized template (identity, dates, approvers, overview, SLI description+query, SLO1/SLO2, rationale, revision, revisit, policy). |

## Exact anchors

- **Freeze debt (worked):** 99.9%/30 d ⇒ 43.2 min budget; a 60-min outage = 1.39× ⇒ 12 days no new features.
- **Thaw tax:** 50% ⇒ 2 days unfrozen in a 12-day freeze adds 1.5 × 2 = 3 days.
- **Dependency composition ceiling:** 99.98% on a 99.95% dependency ⇒ 99.93%.
- **Burn rule:** error fraction p × duration d = unreliability-time (50% × 6 min = 3 min; 100% × 30 min = 30 min).
- **MTTX counterexample:** 20 × 20 min = 400 min (6 h 40 m) vs one 3-h outage (180 min) — MTTR "worse", total unreliability halved.
- **Worked reporting sentences:** "99.76% reliable this quarter"; "exceeded the error budget by 1 h 6 m this month".
