# On-Call & Incident Response — Pager Load, ICS, and Mitigation-First Command

Imperative discipline for staffing a sustainable on-call rotation and running incident response on a Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis backend. Reduce pager load at its source; when an incident happens, mitigate first and coordinate with explicit roles.

## On-call definitions and the pager budget

- **On-call** = being available during a set period to respond to production incidents with appropriate urgency. One **incident** is one *problem*, no matter how many alerts fired for it; one shift = **12 hours**.
- **Pager load** = the number of paging incidents an on-call engineer receives over a typical shift. Target a **maximum of two incidents per 12-hour shift**; crossing it is a signal to reduce load, not to heroically absorb it.
- **Never achieve reliability at the expense of an on-call engineer's health.** Compensate out-of-hours work (time-off-in-lieu or cash); cap shifts so project time still exists; keep the on-call/project ratio near 1/3 operational to 2/3 project.
- **Response time matches user impact, not a fixed default.** Minutes are the exception: a revenue-impacting customer-facing outage needs ~5-minute response; a stuck batch order system ~30 minutes; a failing pre-launch backup is a ticket during work hours. Prefer automated repair or a ticket over a page when no immediate human action is warranted.

## Pager-load anatomy (three factor families)

Every pager-load problem reduces to three inputs; diagnose all three before acting.

- **Production bugs:** number of existing bugs in production; rate of introducing new bugs; speed of identifying a newly introduced bug; speed of mitigating/removing it. "Bug" is broad: logic errors, wrong binary config, wrong capacity planning, misconfigured load balancers, new vulnerabilities, and missing self-healing/load-shedding/health-checking.
- **Alerting:** thresholds that trigger a page; introduction of new paging alerts; alignment of a service's SLO with the SLOs of its dependencies.
- **Human processes:** rigor of bug fixes/follow-up; quality of data collected about pages; attention paid to pager-load trends; human-actuated production changes.

## Reduce pager load at the source

- **Assume preexisting bugs and hunt them:** keep systems only as complex as needed, update libraries for fixes, run destructive testing/fuzzing, run load testing in addition to unit/integration tests.
- **Catch new bugs preproduction, but expect misses:** for every production bug ask "how could we have detected this preproduction?" and complete the follow-up; stage with production-like synthetic traffic; canary in production; test non-daily load/mix (seasonal peaks, regional request mixes, unexpected usage).
- **Prefer "detect, roll back, fix, roll forward" over "roll forward again".** Predictable, frequent, small releases make any one rollback cheap. A "quick fix" still needs test/build/rollout, which can exceed a 99.99% (~15 min/quarter) budget.
- **Shrink identification delay** (unresolved causes recur): link pages to monitoring, correlate black-box and white-box signals, keep playbooks current, use a searchable change timeline, small frequent releases + canarying.
- **Shrink mitigation delay:** roll back recent rollouts when safe, drain requests away from the buggy element (seconds) instead of waiting for rollback (minutes), use feature flags so feature X can be disabled without affecting Y.
- **Point fixes waste a golden opportunity:** file a systemic project bug and quantify it — a 3-working-week (120 h) fix vs a 4-h average page cost breaks even at 30 pages.
- **Root-cause every page, including team-process causes.** "Transient" or "the system fixed itself" invites recurrence. If the cause is unknown, add monitoring/logging for the next occurrence; there is always something to improve. The on-call is never alone — ask a colleague.

## Alert and event classification

- **Classify every monitoring event P1/P2/P3 — never use email as a paging channel.** P1 pages the on-call, is immediately actionable and SLO-impacting, and leads to triage; P2 is dealt with next business day (ticket + event stream); P3 is informational (dashboards, passive reports, capacity planning). Page on DoS events only when human mitigation is required beyond automated scrubbing/rate limiting. Every P1/P2 event carries an incident ticket with triage/remediation state, SLO impact, occurrence count, and postmortem links.
- **Triage paged incidents into Severity (1–3) vs Priority.** **Severity** measures user/business impact; **Priority** determines repair order and urgency. Sev 1 has a finite predefined escalation criterion and opens the incident-management process (incident manager paged, scribe and communications lead elected, channels opened) plus an automatic postmortem shared widely; Sev 2/3 stay with the on-call with an abbreviated postmortem.
- **Treat new alerts like new code.** Whole-team review; each alert gets a playbook entry; test in production first (email the author, not the page) for ~a week covering rollouts, provider maintenance, and weekly peaks; use the test trigger rate to forecast pager-budget consumption and explicitly approve or reject. Never "fix" being paged by relaxing thresholds under SLO-based alerting.

## On-call flexibility, scheduling, and staffing

- **Shift limit: 12 hours** for any rotation handling one or more pages per day. 24 hours without reprieve is unsustainable; split a week between two engineers (day/night) or rotate 3-on/4-off.
- **Automate scheduling with preference-based fairness** (not uniform distribution): factor vacations, weekday/weekend balance, personal preferences, and recent per-engineer load; never mutate an already-published roster.
- **Plan swaps and commute coverage.** A strict 5-minute pager-response SLO plus a 30-minute commute needs a secondary; document how swaps work and allow peer-reviewed roster changes.
- **Minimum staffing:** 5 engineers/site for a multisite 24/7 rotation, 8/site for single-site, plus one extra per site as slack → 6/site (multisite) or 9/site (single-site). Part-time members get proportionally less on-call; their non-working days/hours are never scheduled.

## Incident command (ICS-derived)

- **Four principles:** maintain a clear line of command; designate clearly defined roles; keep a working record of debugging and mitigation; declare incidents early and often.
- **The three Cs:** Coordinate response effort; Communicate between responders, within the org, and outside; maintain Control.
- **Four roles in scaled ICS:** Incident Commander (IC — leads, delegates, assumes undelegated roles by default; the declarer is usually IC), Communications Lead (CL — public face, periodic updates, manages inquiries), Operations Lead (OL — applies operational tools to mitigate/resolve), and Planning Lead (PL — tracks open tasks, longer-term workarounds, and shift readiness). CL, OL, and PL report to the IC; when the incident shrinks, roles fold back into IC.
- **Manage fatigue, handoffs, and grapple windows deliberately.** Enforce structured **shift handoffs** and **`2–4 h` sync cadences** on extended incidents; timebox initial unblocked triage/mitigation in **`~15 min` grapple windows** before escalating or pivoting. Use written checklists and shared working logs to counter **cortisol bias** (acute stress impairs working memory and narrows attention).
- **Declare early.** A late declaration lets miscommunication and heroic-weekend work dominate; declare when impact is suspected, centralize in a war room/channel, and roll out during business hours or with paid on-call coverage.
- **Mitigation outranks full understanding.** Order: (1) assess impact, (2) mitigate, (3) root-cause analyze, (4) fix the cause and write the postmortem. Customers only want errors to stop; only the *location* of the cause is needed to mitigate.
- **Generic mitigations are prepared, blunt, fast actions** (roll back a correlated recent release; reconfigure load balancers away from a failing region). Build general-purpose mitigation tools *before* incidents; mine postmortems for missing mitigations.
- **Working record:** when 3+ people work an incident, start a shared document of working theories, eliminated causes, and useful logs/graphs; move detailed debugging there and keep the channel for decisions.
- **Escalate help in parallel** and pursue multiple mitigations at once; assign owners, use prepared escalation lists, and have the CL keep stakeholders informed.

## Prepare beforehand and drill

- **Prepare:** choose and practice a communication channel, prepare a contacts list and 2–3 public-statement templates, and establish written incident criteria from past outages and high-risk areas.
- **Drill as teamwork:** company-wide disaster recovery testing (controlled emergencies, no real customer impact), Wheel of Misfortune role-play, and treating minor problems as major for practice. Train everyone who could be swept in — SREs, developers, support, even marketing — and follow each drill with an after-action report (what went well, what didn't, what to improve).
- **Validate recovery with each service's on-call before closing** an incident, and assign postmortem ownership before declaring it complete.

- **Drill with explicit SLAs and treat comms loss as a live incident.** Run IR drills with declared response SLAs (≤4 h 24×365 or ≤8 business hours). A loss-of-heartbeat / comms-cut is a P1 active incident, never a silent deferral. Keep security/tamper alerts separate from reliability auto-resync so one does not silently suppress the other.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| "Heroically" absorb 5 pager incidents/shift on a budget of 2. | One-third of shifts over budget for a year; no time to root-cause; follow-up rare; engineers leave. | Take overload data to management and run a full pager-load reduction project across all three factor families. |
| Carry on-prem low-level alerting into the cloud unchanged. | Dropped packets causing a JDBC exception used to mean a failing host; in the cloud (live migration, network latency) it is transient noise. | Re-derive alerting from first principles: explicit SLOs and user-facing API responsiveness, not infra symptoms like row-lock waits. |
| Page on every monitoring event, or page for what automation/tickets could handle. | Interrupt noise and wasted pager budget. | Classify P1/P2/P3; let a computer fix what it can; use realistic response times. |
| Add a paging alert without review, playbook, or test mode. | False positives and unactionable pages create fatigue and consume the pager budget. | Whole-team review, playbook entry, production test mode ~a week, explicit pager-budget approval. |
| Explain a page away as "transient" or "fixed itself". | The bug recurs and pages the next on-call. | Root-cause every page; if unknown, add monitoring/logging for next time; colleague review. |
| Only point-fix the immediate bug. | A whole class of similar bugs recurs. | File a systemic bug and quantify break-even (120 h fix vs 4 h/page = 30 pages). |
| Track pager patterns manually/anecdotally. | Cannot tell which bug/component is worst or what manual actions recur. | File a placeholder bug per page and link the alert; report by bug/component/correlated signal. |
| Wait until engineers burn out to notice pager-load drift. | The "boiling frog" reaches operational overload by a thousand cuts. | Review a 21-day trailing pager-load average; ticket alerts to leads at an agreed warning threshold. |
| One engineer on call 24 h for a week. | Exhaustion and mistakes. | 12-hour shifts; split the week; or 3-on/4-off rotations. |
| Promise a 5-minute response with a 30-minute commute. | Nobody can respond during the commute. | Provide commute coverage/secondary and a documented swap policy. |
| Treat an odd production bug through normal bug tracking without declaring an incident. | Google Home v1.88 fetched speaker-recognition files 50x expected, quota exhausted, rollout reached 100% on a weekend; users lost half their requests. | Declare early; pause the rollout until root cause is determined; roll out in business hours or with paid coverage. |
| Let first responders self-organize without formal structure. | 2.5 hours in, a dozen participants, no root cause and no mitigation, uncoordinated investigations. | IC installs formal structure immediately; delegates CL/OL; starts a shared working document. |
| Wait to fully understand root cause before mitigating. | GKE CreateCluster failed 6 h 40 m while the location was known at ~10 a.m. | Apply a generic mitigation once the location is known; build mitigation tools before incidents. |
| Reboot a host carrying a failed disk tray and healthy customer VMs as soon as power returns. | Unaffected VMs are lost. | Migrate unaffected VMs away first; assign a dedicated ops lead to coordinate. |
| Trust the scribe and chat alone to reconstruct decisions. | Missed details and slow coordination under stress. | Record every incident call; decide the channel beforehand; decisions on the call, outcomes recorded in the channel. |

## Exact thresholds and anchors

- **Pager budget:** ≤ 2 incidents per 12-hour shift. Shift limit 12 h.
- **Response-time table:** revenue-impacting network outage → 5 min (laptop-in-hand, no travel, secondary coordinated); stuck customer-order batch → 30 min (short errand/commute OK); pre-launch DB backup failing → ticket in work hours.
- **Availability error budget:** 99.99% ≈ 15 min/quarter; 99.999% ≈ 80 s/quarter (self-healing likely needed).
- **New-alert test window:** ~1 week (covers rollouts, provider maintenance, weekly peaks).
- **Pager-load trailing average:** 21 days.
- **Minimum staffing:** 5/site multisite, 8/site single-site; +1 slack → 6/site and 9/site.
- **Point-fix break-even:** 3 working weeks (120 h) ÷ 4 h/page = 30 pages.
- **Incident command order:** assess → mitigate → root-cause → fix + postmortem.
