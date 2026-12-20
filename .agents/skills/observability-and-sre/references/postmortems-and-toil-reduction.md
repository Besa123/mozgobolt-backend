# Postmortems & Toil Reduction — Blameless Culture, Action Items, and Toil Elimination

Imperative discipline for running blameless postmortems and eliminating operational toil on a Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis backend. A postmortem without a tracked action item is indistinguishable from no postmortem; toil grows with scale unless it is engineered out at the source.

## Blameless postmortem culture

- **Blameless targets system gaps, not people.** Review *what* went wrong, never *who*. Individuals act in good faith from the best information available; investigate sources of misleading information instead of assigning blame.
- **Blameful or animated postmortems damage reliability.** Naming individuals or teams makes people risk-averse and motivated to hide facts. Use verifiable data, multiple perspectives, and respectful language.
- **Leaders model blamelessness** in every discussion — even about missed training — and respond constructively when senior people lapse. Include all incident participants in authoring; writing in isolation misses contributing factors.
- **"Human error" and "train people not to run unsafe commands" are weak fixes.** Changing automated systems and processes is more reliable than changing human behavior; prefer code, guardrails, and process changes.
- **One accountable owner, multiple collaborators.** A single point of contact owns the postmortem, follow-up, and completion; shared ownership without a lead dilutes accountability.
- **Wide sharing is the default** (company-wide, possibly customers). Prompt publication preserves accuracy (the exemplar circulated under a week after closure; the anti-pattern waited four months). Run blameless postmortems on **high-risk near misses and unexpected behavioral diffs** too, not only customer-visible outages.
- **Depth and conciseness are compatible:** abstract raw chat/log transcripts and link the sources; explain graphs; link conclusions back to the data.

## Postmortem content (the factual record)

A postmortem must let any reader learn what happened, how it was mitigated, and how users were impacted:

- **Quantify impact.** For multi-service outages present consistent numbers — duration, QPS, percent of global traffic, latency, revenue ranges with error bars. If you cannot measure it, you cannot know it is fixed. Use placeholders only in widely shared copies to protect sensitive capacity data.
- **Context belongs in the document** (Background and Glossary sections for domain terms); the audience extends beyond the immediate team.
- **Root cause and trigger need lower-level detail** — trace the trigger and underlying conditions (missing validation, re-executed workflow, missing constraint, no rate limit, no cross-check).
- **Timeline and recovery record** are part of the incident's factual memory.
- **Action items must be concrete, owned, prioritized, tracked, measurable.** Each has an owner, tracking bug, priority, and verifiable end state; include preventative and mitigative work; group by theme for large incidents; use unambiguous language ("improve" is not an action item).
- **Every user-affecting outage postmortem must have at least one P0/P1 tracking bug.** "To our users, a postmortem without subsequent action is indistinguishable from no postmortem."

- **Publish transparently and promptly.** Share the full report → triage → fix → test → release timeline, the root cause, the review gap that let it through, variant-hunt results (siblings checked), and the permanent regression guards added.
- **Classify every incident escape on two axes.** (1) design-review stage — elicitation, modeling, or triage; (2) systemic root-cause class — bespoke vs. patch lag (≤1 yr / >1 yr / EOL) vs. insecure default vs. feature abuse. Both together name the process gap to close, not just the trigger.

## Action items, follow-up, and trend analysis

- **File action items as bugs in the centralized tracker** so closure is monitored. Balance incentives between writing postmortems and closing their action items (scoreboards, burndowns, FixIt weeks).
- **Store postmortems searchably** and parse metadata for analytics: postmortems/month per org, incident mean duration, time-to-detect, time-to-resolve, blast radius.
- **Standardize the template** so repositories can parse it; tooling prepopulates roles, timeline, chat logs, affected services, severity, and detection mechanism — but cannot automate root-cause thinking.
- **Repeating incidents** signal: action-item closure too slow, feature velocity outranking reliability, wrong action items captured, an overdue refactor, or Band-Aids hiding a deeper problem.
- **Postmortem trigger/cause taxonomy (seven-year Google sample, thousands of postmortems):** top outage *triggers* — binary push 37%, configuration push 31%, user behavior change 9%, processing pipeline 6%, service-provider change 5%, performance decay 5%, capacity management 5%, hardware 2%. Top contributing *root-cause categories* — software 41.35%, development process failure 20.23%, complex system behaviors 16.90%, deployment planning 6.74%, network failure 2.75%. Change is the dominant trigger; software + process are the dominant causes.

## Toil taxonomy and the 50% cap

- **Toil** is repetitive, predictable, constant-stream maintenance work tied to a service: rollouts, upgrades, restarts, alert triage. It is a spectrum, not a binary label.
- **Six toil characteristics** (diagnostic lenses, not a checklist every task must satisfy): manual; repetitive; automatable; nontactical/reactive; lacking enduring value; growing at least as fast as its source.
- **Cap operational work at `<=50%` (and pure toil at `<=25%`) of an SRE's time** — an upper bound protecting engineering time so at least `50%` remains project work.
- **Toil harms people as well as throughput:** it deflates morale, promotes burnout and turnover, and displaces critical thinking. Reducing avoidable toil supports team, service, and individual health.
- **Fix root causes, not symptoms.** A script that truncates logs and restarts syslog would have hidden a kernel/driver log-volume bug; the durable fix patches the driver and adds log-volume coverage to the release test suite.

## Measure and reduce toil

- **Intuition is not a measure.** Choose an objective human-effort unit (minutes/hours including context-switch cost, or applied patch / completed ticket / manual production change / hardware operation), track before/during/after, and streamline collection so measurement does not itself become toil.
- **Evaluate reduction as an investment:** compare time saved with build/maintenance cost, plus indirect benefits (more project time, morale/retention, fewer human-error outages, less context switching).
- **Eliminate at the source first; otherwise manage with an explicit strategy.** Rank by fix cost vs time saved, track toil in bugs, and treat reduction as its own project under toil overload.
- **Reject or batch toil before automating it.** Intentionally delaying accumulates tasks for batch/parallel handling and exposes patterns to eliminate.
- **Use SLOs, human-backed interfaces, and self-service to remove request-handling toil.** Start with a structured API while engineers handle some operations ("engineer behind the curtain"), then move to self-service forms/scripts/APIs with graceful ticket fallback; moving 80–90% of requests to self-service is still a large reduction.
- **Increase uniformity toward interchangeable "cattle."** Consistent configuration and a common interface (drain/restore/shutdown) enable flexible automation; let teams choose tools only if they own the toil of unsupported/legacy choices.
- **Dependency count composes availability multiplicatively.** A four-nines service with nine critical four-nines dependencies is a three-nines service (`0.9999^10 ≈ 99.9%`), before its own failure modes.

## Safe automation of toil (destructive/admin power)

- **Idempotent or fail-safe on repeat invocation.** A "run once" workflow step only prevents re-execution within one instance, not across manual instances.
- **An empty list means "act on no machines," never "no filter" or "all."** APIs must reject operations that omit a value for an expected-present constraint.
- **Independent blast-radius controls:** cross-check against other data sources, rate-limit destructive workflows, disallow spanning namespace/class boundaries, enforce a maximum node count, require safety-check approval, and provide an emergency stop ("big red button").
- **Monitoring target safety checks must refuse changes that cannot be rolled back;** alert on abnormal machine loss; validate both add and remove directions against the same base (a 25% delta check missed a 23% removal but caught the 29% re-add).
- **Automate the intent, not a literal transcription of the human workflow.** Document, decompose, simplify, and build a composable library; validate input defensively even from upstream; default to a human operator on an unsafe condition.
- **Build and test recovery capacity** (reinstall speed, automation concurrency limits, superuser clawbacks) and run recovery drills — the satellite incident's postmortem-driven sanity checks demonstrably shrank the blast radius of a repeat three years later.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Name individuals/teams and use animated, judgmental language. | Risk-averse staff hide facts; psychological safety and factual value erode. | Focus on system gaps, "what" not "who"; verifiable data; blameless review with all participants. |
| "Train humans not to run unsafe commands" as prevention. | Docs lacked the gotcha; the team believed retries were safe; the same failure class recurred. | Fix automation: idempotency, sanity checks, max node counts, approval, cross-source checks, rate limits, emergency stop. |
| Vague equal-priority action items ("improve", "make better"). | Nobody can order/measure the work; items are forgotten; outages recur. | Specific measurable end state + owner + priority + tracking bug; preventative and mitigative work. |
| Leave action items without a tracking bug or owner. | Postmortem actions slip; unresolved gaps cause repeat outages. | File every action in the central tracker; ≥1 P0/P1 bug per user-affecting outage. |
| Publish four months late and share only within the team. | Details forgotten; incident recurs before the write-up; org cannot learn. | Publish within days; default company-wide; machine-readable metadata for analytics. |
| Omit impact numbers ("exact impact unknown"). | Nobody can size the outage or confirm a fix; severity is hidden. | Quantitative estimates with error bars; real numbers internally, placeholders only in sensitive copies. |
| Treat an empty result set as "no constraint" in a destructive API. | After the first decommission the lookup returned empty, the constraint was dropped, and thousands of machines were wiped. | Empty = matches-none; reject missing expected-present constraints; explicit wildcard semantics. |
| Assume a 25% monitoring-target delta check catches any large removal. | Removing 23% did not trigger it; re-adding 29% of the remainder did, delaying re-enable 30 min. | Refuse non-rollbackable monitoring changes; alert on threshold machine loss; validate both directions. |
| Mask toil with a script that truncates logs and restarts the service. | The faulty driver keeps logging; the task recurs; the missing release test never gets fixed. | Fix the root cause and add the missing coverage to the release test suite. |
| Measure toil by intuition/anecdote. | Estimates differ; priorities unsupported; multi-quarter projects drift. | Objective human-effort units; track before/during/after; streamline collection. |
| Build a big-bang automation for every edge case, or keep doing every request by ticket. | Overengineering before the domain is mapped; quiet distributed toil. | Structured API + human-backed handling → self-service majority → ticket fallback. |
| Give automation admin power without validation, safeguards, or fallback. | Unsafe action from bad upstream input; capacity reduced; naive reads spike load. | Validate defensively; timeouts + metric/outage checks; default to human on unsafe conditions. |
| Literally transcribe a human runbook into one monolithic automation. | Brittle, hard to change, duplicates inefficiency, erases operator understanding. | Document, decompose, simplify; composable library; policy intent separated from a generic engine. |
| Depend on expert technicians to notice unsafe automation states. | A technician ran concurrent drains on every line card, causing congestion and packet loss. | Constrain unsafe concurrent actions in software; test with new technicians; fix the UI. |

## Exact thresholds and anchors

- **Operational-work cap:** 50% of an SRE's time (toil + non-toil ops); ≥50% project work.
- **Postmortem action floor:** ≥1 P0/P1 tracked bug per user-affecting outage.
- **Outage thresholds (error-budget policy):** single incident > 20% of four-week budget ⇒ postmortem with ≥1 P0 root-cause action; single outage class > 20% of quarterly budget ⇒ P0 item in next quarter's public plan; disagreements escalate to the CTO.
- **Availability composition:** `0.9999^10 ≈ 99.9%` (nine critical four-nines dependencies).
- **Self-service target:** move 80–90% of requests off manual handling.
- **Postmortem trigger/root-cause shares:** binary push 37%, configuration push 31%; software 41.35%, development process 20.23%.
- **Destructive-automation guard:** empty = act on nothing; "run once" is not cross-instance dedup; monitoring delta changes must be rollbackable.
