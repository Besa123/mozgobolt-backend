# SLI / SLO / Error-Budget Design — Definition Discipline & Target Selection

Imperative design discipline for defining SLIs, choosing SLO targets, and operating error budgets on a Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis backend. These are the public SRE standards; apply them before instrumenting any signal.

## Define the SLI from the user's journey

- **Users arbitrate reliability.** What users perceive determines whether the service is reliable — never internal logs, error counts, or uptime. A symptom you cannot see from the user's vantage point is a proxy, not the target.
- **Measure a good-event ratio, not a raw counter.** An SLI is a measurement over a metric that classifies each event as binary **good** or **bad** and separates good from total to form a percentage. Latency, errors, correctness, and freshness are all expressible as `good / total`.
- **Use threshold-aligned histogram buckets or raw events; never pre-aggregated quantiles.** To support a "P95 ≤ 400 ms" SLO you must retain the distribution (exponential/HDR/DDsketch buckets, or raw events), because a pre-computed quantile cannot be re-targeted to a different percentile and hides the tail above the cutoff.
- **Prefer user-journey SLIs over component SLIs.** Start measurement at the edge (or client-side) and trace the real request through every hop (LB → app → service → DB → rendered response). A single internal-link error rate misses requests that never reach the link and can miss "wrong user"/"wrong data" outcomes. Pair business-driven cross-functional requirements (CFRs) — latency percentiles *at target concurrency*, caller-centric availability, and durability — rather than unloaded latency benchmarks.
- **Cover all six request/response questions** through few measurements: up; available; responsive within acceptable time; acceptable good-vs-error ratio; correct format; correct requested/current data. Correct payload ⇒ correct format ⇒ good responses ⇒ received ⇒ up/available (five from one); latency via a secondary metric (six from two).
- **Make every SLI one sentence any stakeholder understands**, even when its computation is complex. Write the sentence and the exact query together.
- **Match the SLI type to the component.** Request-driven: availability = proportion of successful responses, latency = proportion faster than threshold, quality = proportion served undegraded. Pipeline: freshness = proportion updated more recently than a threshold (ideally access-weighted), correctness = correct-output proportion, coverage = processed-above-target (batch) or processed-in-window (streaming). Storage: durability = readable-written-record proportion, with special care for the small recent/critical subset a user actually wants.
- **Separate SLI specification from implementation.** The specification is the user-relevant outcome independent of measurement; the implementation adds the measurement method with its own quality, coverage, and cost. One specification can have several implementations (server logs, load balancer, black-box probes, client instrumentation) — weight the trade-off explicitly.

## Choose few, meaningful SLOs

- **An SLO is a target percentage for the proportion of good events** — the level between perfection and abandonment where users stay satisfied. It is an objective, not a contract; loosen it when unreachable, tighten it when needs evolve.
- **Keep the SLO set small and user-focused.** Too many SLOs create a multiple-comparison problem (false-looking anomalies, rabbit holes) and make status hard to communicate. Collect component metrics (cache hits/misses, error codes) for diagnosis, but do not give each its own SLO.
- **Validate both happiness directions:** exceeding the target must correspond to happy users, and missing it to unhappy users. A budget/user-happiness mismatch means the SLO is misdefined.
- **Do not over-target.** Aiming far above user need ratchets expectations up and removes budget for experimentation. Non-round targets (99.97%, 98.62%) are legitimate; start from a tolerable amount of bad time if that is clearer.
- **Error-budget adoption needs four preconditions.** All stakeholders approve the SLO as fit; the responsible team agrees it is achievable under normal circumstances; the org commits to budget-based decisions via a written policy; a refinement process exists. Without all four, the SLO is just another KPI/report, not a decision tool.
- **Round measured targets down into manageable SLOs** (availability to ~2 significant figures; latency to the nearest useful step, e.g. 50 ms), then verify the target is defensible rather than blindly inheriting measured performance. Never treat current performance as a permanent ceiling.

## Select percentile thresholds and basic statistics

- **Do not discard the tail.** If you target P95, also set P98/P99 objectives (each met a high fraction of the time) so a tail regression is visible instead of silently averaged away.
- **Inspect the distribution shape first.** Compute min / max / mean / median / mode / range. Mean above median signals a right-skewed sample with few high values. Never report an arithmetic mean for skewed latency; report histograms, medians, and high percentiles.
- **A historical percentile is a direct target candidate.** The historical P99 of successful transaction times corresponds to a 99% target if future performance is similar.
- **Respect metric resolution, quantity, and quality.** One bad observation at coarse resolution can consume a daily budget; sparse events make percentages swing; qualify noisy data before it counts as bad (e.g. require a sustained violation, or a fraction of samples bad over a window).

## What to do without history

- **Measure before committing when you can** (a full calendar month is the usual reference), but an SLO is not mandatory at launch.
- **With no history:** take an educated guess, use trusted dependency/consumer SLOs as constraints, or postpone the SLO. Record the basis and a revisit date, monitor closely, and change it frequently until it stabilizes.

## Model dependencies and composition

- **Classify every dependency hard or soft.** A hard dependency must be reliable for the service to be reliable and caps the achievable target; a soft dependency is needed for optimal operation but not for baseline reliability.
- **Measure a hard dependency from your own service's viewpoint** (errors, timeouts, fast-enough), not only its published SLO.
- **Never set a service SLO above an unmitigated hard dependency.** Demote it via cache/fallback/graceful degradation, or accept the lower composed target.
- **Compose availability by multiplication.** `R_total = ∏ R_component`; 40 components at 99.9% yield `0.999^40 ≈ 0.9608` (≈ 96%), not 99.9%. This product is a simple model; real composition (retries, redundancy, correlated failures) changes it.

## Operate the error budget

- **The stack is SLI → SLO → error budget.** An error budget = how the SLI has performed against the SLO over a window — the permitted unreliability. It is a decision tool, not a report: remaining budget licenses shipping/experiments/chaos; exhaustion triggers reliability work.
- **Two equivalent forms.** Events-based (count bad events in a window) for monitoring/burn math; time-based (bad minutes) for low-resolution data and human decisions. Show both where feasible.
- **Choose the window deliberately.** Rolling windows expire old bad observations continuously; calendar windows reset at a boundary (easer reporting/SLA credits, but a late-month outage outlives the reset and post-reset releases can burst). Default 28–30 days; highly visible products 90 days/year.
- **Exclude expected downtime only by removing its events** from numerator and denominator (or not collecting them), never by relabeling.
- **Never treat exhaustion as an automatic release freeze.** A freeze queues changes into a risky post-reset burst. Predefine partial-burn and burn-rate actions with owners, qualifying causes, and escalation before exhaustion.
- **Write policy with normative flexibility** (must / should / may / required) and use budget data as the starting argument when directives collide.
- **Use the SLO decision matrix to pick the response** (SLO status × toil × customer satisfaction): Met/Low/High → relax release processes; Met/Low/Low or Met/High/Low → tighten; Met/High/High → reduce alert sensitivity or loosen SLO and fix the product; Missed/Low/High or Missed/High/High → loosen SLO; Missed/Low/Low → increase alerting sensitivity; Missed/High/Low → offload toil + fix product/automate mitigation.
- **An exhausted budget halts changes, not people.** Freeze changes/releases except P0 issues and security fixes until back within SLO. Reliability work is mandatory when a code/procedural bug caused the miss, a postmortem finds a hard dependency to soften, or miscategorized errors hid a real miss; non-reliability work may continue for company-wide outages, another team's frozen dependency, out-of-scope users (load/pen tests), or miscategorized errors with no user impact.
- **Outage thresholds:** a single incident consuming >20% of the four-week budget requires a postmortem with ≥1 P0 root-cause action; a single outage class >20% of the quarterly budget requires a P0 item in next quarter's plan; budget disagreements escalate to the CTO.

## SLO and error-budget document governance

- **An SLO document is a controlled, revisitable record**, not an informal target: Status, Author, Date, Reviewers, Approvers, Approval Date, Revisit Date; Service Overview; an SLI/SLO table (category, human-readable SLI + exact query, one or more SLOs); Rationale (measurement dates, rounding rules, evidence limits, whether user-experience correlation was verified); a separate per-objective Error Budget (100% − goal; e.g. 1,000,000 requests at 97% ⇒ 30,000 errors); and Clarifications/Caveats (measurement boundary, which status codes count, prober size).
- **Every objective gets its own error budget**, and the policy triggers when ANY objective exhausts its budget — never hide one failing objective behind an aggregate budget.
- **An error-budget policy states goals and non-goals explicitly** (protect customers from repeated misses; incentivize balance; NOT punishment), the freeze/exception rules, outage thresholds, and escalation. Document even weakly-evidenced numbers so future readers can judge whether to invest in more evidence.

## Latency-trend monitoring and uncontaminated SLOs

- **Monitor latency trends ahead of threshold alerts.** Data-volume growth, distribution skew, index-selectivity drift, and working-set eviction cause sudden non-linear cliffs; trend the distribution, not just the current percentile.
- **Measure end-to-end business-function completion time, not micro-query averages.** A page issuing 100 queries each "under 100 ms" can still take 10 s; SLO the user journey, not the inner call.
- **Set SMART performance goals** — including logarithmic scaling vs. data growth and lock-wait ceilings — and audit/retire unused legacy reports (questioning report intent has cut reporting traffic ~40%).
- **Keep the four agreement tiers distinct:** SLI = indicator, SLO = internal objective, SLA = external contract, OLA = internal cross-team agreement. Never conflate them.
- **Isolate intentionally-long paths from fast paths.** A blocking LRO wait route must not share a latency SLO with fast polling; separate `GET /operations/{id}:wait` from `GET /operations/{id}` (never multiplex on `?wait=true`) so long-held waits cannot poison fast-read histograms.
- **Cap scan duration via `maxPageSize`/partial pages** so a query-complexity change is distinguishable from an infrastructure SLO regression.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Cite zero errors in logs or high uptime as proof of reliability. | Users still find the service unreliable; the team optimizes the wrong thing. | Judge reliability by whether the service does what users need. |
| Target 100% or chase nines as the end goal. | 99.99%/30 d leaves ~4.5 min of tolerated unreliability; cost rises superlinearly. | Set a target between perfection and abandonment from user tolerance + affordability. |
| Make an SLO for every metric/component. | Noisy decisions, hard-to-explain status, multiple-comparison rabbit holes. | Keep a small user-focused set; keep component metrics for diagnosis. |
| Treat an SLO as an SLA/immutable contract. | Cannot revise an inaccurate target; it stops being a learning tool. | Keep it an objective with rationale and a review path. |
| Set the service target above a hard dependency. | Service misses its target whenever the dependency is slow/down. | Measure the dependency from your view; add cache/fallback; lower the target. |
| Assume many 99.9% components make a 99.9% service. | 40 × 99.9% ⇒ ≈ 96% (product of ceilings). | Do the composition math; set a realistic target. |
| Store only count + total latency, then alert on P95/P99. | Averages cancel the slow tail; high percentiles cannot be reconstructed. | Retain distributions (histograms/raw events); never pre-aggregated quantiles. |
| Tag metrics with raw HTTP paths/query params/customer IDs/hostnames. | Cardinality explodes cost; aggregation is defeated. | Use canonical endpoint names; bound tag cardinality. |
| Set 99.95% on a metric with 60 s resolution. | One bad observation (60 s) exceeds the 43.2 s/day budget. | Raise resolution, lower the target, or require sustained/two-observation violation. |
| Discard the slowest 5% to "meet" a P95 target. | Tail regressions invisible; users notice microsecond→second shifts. | Add P98/P99 objectives, each met a high fraction of the time. |
| Freeze all releases on budget exhaustion. | Changes queue and ship together at reset → burst-induced incident. | Keep releases flowing with risk-appropriate vetting; stagger post-reset. |
| Exclude scheduled maintenance but keep counting its samples. | Known downtime incorrectly burns budget and triggers action. | Remove the excluded period's events from the calculation or don't collect them. |
| Judge low-traffic reliability from tiny per-second samples. | One failure dominates a sparse denominator; percentages swing. | Larger window, defined active hours, or confidence intervals. |
| Let isolated noisy spikes burn the budget. | A false positive becomes a bad event with no real user impact. | Qualify bad events after sustained violation (5 min, or 50% bad over 5 min). |

## Exact formulas and thresholds

- **Event ratio:** `good fraction = good events / total events`. A page load ≤ 2 s is good, > 2 s bad; `59,982 / 60,000 = 0.9997` (99.7%).
- **Error budget:** `error budget % = 100% − SLO target %`. **Actual failure %** `= failures / total`. **Remaining %** `= budget % − actual %`. **Fraction left** `= remaining / budget`.
  - Worked: 99.8% ⇒ 0.2% budget; `36,513 / 20,000,000 = 0.18%`; `0.2 − 0.18 = 0.02%`; `0.02 / 0.2 = 10%` left.
  - Exhausted: `153,872 / 20,000,000 = 0.76%`; `0.2 − 0.76 = −0.56`; `−0.56 / 0.2 = −2.8` (2.8× exhausted).
- **Daily bad-time at target T:** `(1 − T) × 86,400` seconds. 99.95% ⇒ `43.2 s/day`; 99.9% ⇒ `86.4 s/day` (~86 s).
- **Target → bad-time (per 30-day = 2,592,000 s):** 99.9% ⇒ `2,592 s = 43.2 min` (`99.9%` quarterly / `91.25 d` ≈ `2 h 11 m`); 99.99% ⇒ `259.2 s = 4.32 min`; 99.95% ⇒ `1,296 s = 21.6 min`.
- **30-day / 1-s window:** `2,592,000` observations; 99.7% ⇒ budget `7,776 s = 2 h 9 m 36 s`; `3,888` bad ⇒ `99.85%` reliability, `3,888 s = 1 h 4 m 48 s` remaining.
- **Time-budget unit arithmetic:** 86,400 one-second samples/day; 30-s resolution ⇒ `2,880/day`; non-leap quarter = `91.25` days ⇒ `262,800` samples/quarter at 30-s.
- **Composition:** `R = ∏ R_i`; `0.999^40 = 0.96077021`.
- **Hardware scale for failure-rate measurement:** enough observations to avoid outlier dominance (e.g. `2,000 servers × 8 drives = 16,000` points), or use public aggregate data.
- **Excluded-time example:** 02:00–04:00 daily removes `7,200 s` from `86,400 s/day`.

## Event-based SLIs and request-level events

- **Prefer event-based SLIs over time-based ones.** Time-based pre-aggregates by bucket ("P95 < 300 ms per 5-min window"); event-based computes per event ("proportion of events < 300 ms in a rolling window"). Event-based is more reliable and granular and is not pre-aggregated by time bucket.
- **Qualify then evaluate each event.** Select eligible events (e.g. request path `/home`), then apply the success criterion; an event at/over the duration bound is an error even if its status code is success. Eligibility failure yields NULL and is excluded from the budget; a qualifying event is TRUE (good) or FALSE (failed).
- **Store request-level events and SLO decisions at raw resolution** so qualification rules can be recomputed/backfilled. A 94%-good minute charged as 100% bad burns 25% of a 4.38-minute four-nines monthly budget; per-request accounting charges only the 6% that were bad.
- **Frame the SLO window as a sliding/trailing window, not a calendar reset.** Fixed windows reset abruptly and don't match customer memory or recency bias; trailing windows burn and recover smoothly so low steady burn doesn't exhaust the budget. A refund for a month-end outage does not make customers tolerant of an outage two days later.

## LLM-drafted SLOs — draft generator, never an authority

- **Six fields:** `name`, `description`, `time period in days`, `rate`, `SLI alias`, `SLI expression` (computed per event). Use affirmative journey-specific titles/descriptions; add eligibility and evaluation criteria (often a numeric bound or boolean success); eligibility failure → NULL; expression as simple as possible; any rewrite must be functionally equivalent.
- **Validate like a PR against real telemetry and grammar:** target vs prompt (a draft silently changed 99.99 → 99.9), window, units, scope (root/server-span filter `NOT(EXISTS($trace.parent_id))` so internal spans aren't counted twice), method/route, status semantics, and health-probe exclusion (e.g. `NOT(STARTS_WITH($user_agent.original, "kube-probe"))`). Run against production-like data; treat generated target/expression/downtime math as review findings, not truth.

## Additional worked arithmetic

- **Event budget = total eligible requests × (1 − SLO).** 10,000,000 monthly requests at 99.9% → 10,000 allowed failures.
- **Time equivalents:** 99.9% permits ≤ 8 h 45 min 57 s unavailable/year or 43 min 50 s/month; 99.95% ≈ 21 min 54 s/month.
- **Brownout equivalence:** a 1% brownout of a 99.99% system ≈ (in budget time) a 100% outage of a 99% system — both leave more than seven hours to remediate before the monthly budget is exhausted.
