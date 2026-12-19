# SRE Overload & Team Operations — Recognition, Recovery, and Workload Self-Determination

Imperative discipline for recognizing and recovering from operational overload, and for keeping an SRE team's workload self-determined on a Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis backend. Overload is a liveness failure for the team; it is a self-enforcing cycle that cannot be monitored by output alone.

## Operational load and overload

- **Operational load** has three categories: **pages** (immediate attention), **tickets** (urgent ones have tight deadlines), and **ongoing operational responsibilities**. Pages plus urgent tickets are the interrupts that preempt engineering.
- **Operational overload** = urgent issues continually preempt project work so the team cannot advance key priorities; it also raises the chance of engineering errors. It is a liveness failure for the team.
- **Perceived overload is real overload.** Objective overload = too many assigned tasks for their deadlines. Perceived overload = the subjective belief that work is excessive, usually after several org/work changes with little leadership communication; it produces the same effects. A few people's perception can propagate team-wide.
- **Interrupts need stress to become overload.** Frequent interrupts alone do not overload a team, but combined with fear of disappointing teammates, job insecurity, conflict, illness, or lack of sleep they can turn a small workload into perceived overload.
- **Healthy capacity precedes overload.** A healthy team handles tickets and still invests in engineering; shrinking staff, new programs, service changes, or higher workload push members into longer hours, then stress and mistakes degrade reliability and the ability to regulate work.

## Overload symptoms (watch all five)

1. **Morale decline** — rants/complaints and negative surveys; surface issues with regular no-judgment active-listening sessions.
2. **Long hours or working sick** — uncompensated overtime is a psychosocial stressor; leaders model contractual hours and staying home when sick.
3. **More frequent illness** — overworked members get run down.
4. **Unhealthy task queue** — review backlog size, ownership, and what can be delayed/dropped; missed deadlines or inability to review regularly means interrupts outpace capacity.
5. **Imbalanced metrics** — long time to close one issue, high toil share, many days to close on-call-originated issues.

**Measurement must be co-designed.** No metric fits every team; let the team choose measures together and understand individual workloads before imposing one (days-to-fix differs between a full-day worker and one spreading work across days).

## Recovery

- **Restore psychological safety first.** A dedicated manager using participatory management, team-building, and short/medium/long-term goals establishes the baseline safety needed before workload changes can be addressed together. Micro-management backfires; control reduces perceived overload.
- **Short-term (within a month):** recurring round tables; replace raw page-count with time-to-resolve auto-assigned tickets after shift end; remove alerts that do not represent user-facing problems; silence known-noise alerts only with a finite expiry + tracking ticket; restore a dedicated manager; add experienced SREs.
- **Mid-term (within three months):** limit operational work to on-call time where possible; return services to their developers; cross-train; borrow remote SREs; backfill roles; reconsider every alert as silences expire; clarify priorities and on-call relief.
- **Long-term:** align service SLOs with backend SLOs; make services more uniform (lower cognitive load, shared automation); bring old services to current production standards.
- **Address controllable psychosocial stressors first** (backlog size, alert silencing) rather than uncontrollable events; partner teams may take whole projects.
- **Prioritize within a finite cadence and protect interrupt-free work:** plan/prioritize together quarterly; schedule no-on-call calendar time for automation and root-cause work.
- **Prevent recurrence:** track workload metrics and verify they measure the right things; maintain lightweight triage; while overloaded, prioritize repetitive-toil-reduction projects even more than normal; everyone owns early-warning signs.

## Workload triage (make work visible, then shrink it)

- **Quantify before changing the workload.** Measure tickets/pages over time and take a one-time all-member inventory of current tasks plus psychological stress factors. If workload is unchanged, the problem may be perception.
- **List every responsibility** (project backlog, operational work, tickets), triage each, redefine priorities, minimize/hand off/eliminate low-value work, add low-effort automation and self-service, close obsolete/non-urgent tickets, fix non-actionable monitoring, and document paused work.
- **When doubtful, drop and revisit explicitly.** Mark uncertain tasks for a second triage phase; revisit once the plate is nearly empty — almost none prove important enough to resume.
- **Reload prevention:** triage interrupts every two weeks; the technical lead periodically inspects the queue; keep each member at ≤10 open tickets; above that, close stale tickets, offload, prompt the owner, run a one-day fix-it, or fix ticket sources.
- **Sunk-cost thinking and interrupt gravity hide priority.** Teams cling to in-progress work and treat root-cause/automation work as less urgent than interrupts; the real risk is silently dropping important work.

## Alert silencing discipline

- **Silence noisy alerts only with a finite expiry** (typically one day, at most ~a week) and a tracking ticket when a fix takes more than a few minutes; reconsider each alert as the silence expires. Indefinite silence masks real outages.

## Team-operations anchors (workload self-determination)

- **Operational work needs a hard ceiling and long-term exit confidence.** Cap operational work at half an engineer's time and be confident the team can complete the engineering projects that reduce the load over the long term.
- **SRE teams regulate their workload** (Principle #3): choose onboarding, reduce the SLO, transfer operations, or hand the service back — engagement must not be perpetual, or attrition quietly puts production at risk.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Treat objective workload counts as the only overload definition and dismiss subjective reports. | Perceived overload occurs with unchanged page counts after staffing loss, extra cognitive load, ticket noise, or a tighter ticket SLO; ignored stress becomes illness, burnout, eroded trust, and objective overload. | Measure trend + all-member snapshot + stress factors; treat perceived overload as real; restore psychological safety first. |
| A shrinking team keeps absorbing all work and classifies everything as urgent. | In-progress work feels wasteful to drop; backlog grows until important work is silently dropped or continues through long hours. | List/triage the total inventory; cut/hand off/automate; document paused work; second-triage uncertain drops. |
| Impose a three-day ticket SLO without reviewing after-hours follow-up and staffing. | On-callers must resolve shift tickets immediately, losing recovery after a shift; backlog reduction creates worse exhaustion and ticket noise. | Measure elapsed after-shift resolution time; revisit the SLO; cap queue/WIP; limit ops work to on-call time. |
| Silence persistent known-noise alerts indefinitely to regain quiet. | Prolonged silence masks real outages; the team never fixes the cause. | Finite expiry (day to ~week) + tracking ticket; revisit as the silence expires. |
| Enforce one workload measure (e.g. days-to-close) on every engineer. | Different valid work habits make the metric unequal; imposed measures feel unfair and misread overload. | Co-design measures from symptoms; inspect each person's workload/habits; review whether metrics still measure the right thing. |
| Respond to a stressed team with micro-management and skip psychological safety. | Perceived overload rises; collaboration stops; assigned work is not completed; a stress–overload vicious cycle forms. | Give control; participatory management; transparent prioritization; no-judgment listening; clear ownership once trust exists. |
| Two-thirds of a team leaves and the rest keeps absorbing all work. | Same operational/project work and siloed knowledge concentrate in fewer people; new hires help only after a costly ramp. | List/triage/shrink the total inventory; introduce low-effort automation; backfill and cross-train deliberately. |

## Exact thresholds and anchors

- **Operational-work cap:** 50% of an engineer's time.
- **Queue threshold (case-study):** ≤10 open tickets per member; interrupt triage every two weeks; technical lead periodic inspection.
- **Alert silence:** finite expiry (1 day typical, ≤ ~1 week max) + tracking ticket for non-quick fixes.
- **Recovery timeline:** short-term within 1 month; mid-term within 3 months; long-term ongoing.
- **Overload is self-enforcing:** monitor both perceived and objective overload continuously; respect for the team's balance is foundational, not optional.
