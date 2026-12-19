# SLO Burn-Rate Alerting & Monitoring — Multi-Window Multi-Burn-Rate

Imperative discipline for replacing internal-attribute threshold alerts with user-experience SLO alerting on a Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis backend. Page on budget burn rate, never on raw symptoms.

## Core rules

- **Alert on user experience, not internal state.** CPU, memory, and internal counters are at best proxies (fixation + fidelity failures). Alert on latency, errors, correctness — the SLO-worthy outcomes.
- **Every alert must be real, urgent, and actionable.** Human attention is a scarce resource; an unactionable or low-signal alert trains responders to ignore pages.
- **Alert before the budget is exhausted — not at exhaustion, and not after any loss.** Alert partway through the budget so a human can respond before it is gone.
- **Human response time is a hard input.** Budget at least ~5 minutes for a responder to receive a page and start acting. Human-in-the-paging-path alerting usually works only up to ~99.95%; beyond that choose a looser SLO or auto-remediation.
- **Distinguish the two failure classes.** A near-100% outage interrupts the good-event stream; a slow burn is intermittent errors that exhaust the budget without a full outage. Thresholds are stateless; slow-burn alerts must be stateful (aggregating across a window).
- **Never page on raw threshold symptoms.** A fixed CPU/qps threshold ratchets tighter as traffic grows and after each outage, and drift makes it noise. Page on burn rate instead.

## Monitoring with purpose (signal design)

- **Monitoring serves five jobs:** alerting on conditions needing attention; investigating/diagnosing; displaying information visually; understanding resource/health trends for long-term planning; comparing behavior before/after a change or between experiment groups. Choose the stack against which job matters most.
- **Data freshness bounds both detection and causal reasoning.** More than ~4–5 minutes of staleness can significantly slow incident response and make an operator infer a false cause/effect.
- **Metrics and logs are complementary.** Metrics are numeric samples at regular intervals — near-real-time but coarse; structured logs are append-only, high-granularity, with inherent visibility delay. Alerts/dashboards use metrics; logs find root cause when the detail is not a metric; non-time-sensitive reports use logs (more accurate).
- **Monotonic counters plus windowed rates are the basis of burn-based alerting.** Prefer monotonically incrementing counters; derive rates over windows up to a month.
- **Percentiles expose tails the mean masks.** Report p50/p95/p99; if percentiles are unavailable, mean = `sum(seconds)/count`, or scan/sample logs.
- **Metric labels must be bounded and decision-relevant.** HTTP status code (bounded) is a fine label; entity IDs (millions of values) stay in logs with a documented query script, never in metrics.
- **Logs and metrics must agree on user-impact classification.** A shared request-time library writes the user-impact decision to logs and exports the same decision as a metric, so SLO-impacting errors in logs also move the SLI.
- **Alerting metrics and debugging metrics have different stability requirements.** Alerting metrics change dramatically only in a problem state and stay stable otherwise; debugging metrics point to likely causes once an alert fires.
- **Every exposed metric serves a purpose.** Resist easy-to-generate metrics; let postmortems request metrics that would have shortened diagnosis.
- **SLI metrics belong first on the dashboard**, surrounded by diagnostic telemetry: intended changes (binary version, feature flags, dynamic-config version, build timestamp), direct dependencies (bytes/latency/status per peer, from a shared RPC client), resource saturation (hard + soft limits), and served-traffic status (all response codes + quota denials).
- **Monitoring configuration is code.** Version-control it, lint it, review it, and prefer intent-based config over UI-only CRUD.
- **Test alerting in three tiers:** (1) metric export changes as expected; (2) rule evaluation fires the expected alerts; (3) label-based routing reaches the right destination. Use synthetic time series + assertions, or a known-metric exporter.

## Burn rate and multi-window alerting

- **Burn rate** is the budget-consumption rate relative to what the SLO allows: `burn rate = observed errors / allowable errors` over a chosen window. `> 1` means faster than allowed; do not alert exactly at the `1.0` crossing (too many false positives).
- **Use multi-window, multi-burn-rate alerting.** Fast burns use short windows; slow burns use long windows. Canonical pairings: **2% of budget burned in 1 hour ⇒ page**; **10% in 3 days ⇒ ticket/low severity**. A common fast/slow configuration is 1% in 1 hour and 10% in 1 week on a 99.9%/30-day SLO.
- **Two hard alert conditions are always required:**
  1. An **all-out failure alert** (the SLO is failing entirely; burn rate is irrelevant).
  2. A **short-window budget-exceeded alert**: for a window substantially shorter than the SLO evaluation window, `SUM(errors) / SUM(all requests) > 1.0 − SLO`.
- **Balance baseline and lookahead.** A burn forecast from too little history extrapolated too far alarms on blips (15 min → 3 days is warned against). A slow projection (2% in 24 h ⇒ ~50 days to exhaustion) cannot defend a 30-day budget — the alert window refreshes before exhaustion.
- **Forecast budget gain and loss independently.** Gain ≈ `(1.0 − SLO) × successful requests`; loss ≈ `errors`. In known low-traffic periods you can legitimately lower sensitivity to errors.
- **Require sustainment on short alerts.** Waiting for the condition to persist avoids firing on 30–60 s internet/infra blips (route reconvergence, VM migration). Note: a sustained-wait 1% alert effectively becomes ~2%; a 2% alert never catches a 1.7% sustained loss — that is caught by the next larger-window alert.
- **Deduplicate or suppress overlapping windows**, or consciously accept the extra signal (not sustainable long-term).

### Canonical multi-window tables (99.9% / 30-day SLO — Google canonical numbers)

**Burn rate → error rate → time to exhaustion:**

| Burn rate | Error rate (99.9% SLO) | Time to exhaustion |
|---:|---:|---|
| 1 | 0.1% | 30 days |
| 2 | 0.2% | 15 days |
| 10 | 1% | 3 days |
| 1,000 | 100% | 43 minutes |

**Recommended windows, burn rates, and budget fractions:**

| Severity | Long window | Short window | Burn rate | Budget consumed |
|---|---|---:|---:|---:|
| Page | 1 hour | 5 minutes | 14.4 | 2% |
| Page | 6 hours | 30 minutes | 6 | 5% |
| Ticket | 3 days | 6 hours | 1 | 10% |

- **Burn-rate multiplier:** `burn rate = (budget fraction × period) / window`. 14.4 = 0.02×30×24/1; 6 = 0.05×30×24/6; 1 = 0.10×30×24/72.
- **Short confirmation window ≈ long/12** (5m/1h, 30m/6h, 2h/24h, 6h/3d). Fire only when BOTH long and short averages exceed the same threshold; the short window confirms the budget is still actively burning and shortens reset (~5 min for the 1 h window) without losing the long-window budget guarantee. (The Google example also carries an optional 24h/2h @3x ticket branch not in the table above — treat it as an additional example branch, not part of the recommended baseline.)
- **The six approaches, increasing fidelity:** (1) threshold over a short window (good detection, poor precision); (2) larger window (precision, but terrible reset time); (3) alert `for` duration (poor recall — severity-independent detection, and a momentary return resets the timer); (4) single burn-rate (misses lower sustained burns, e.g. a 35x burn never crossing a 36x threshold); (5) multiple burn rates (needs dedup); (6) multiwindow multi-burn-rate — the recommended default.
- **Never use an alert `for` duration for SLO-based alerting.** It makes detection severity-independent (a 100% outage and a 0.2% outage both alert after one hour) and a momentary return within SLO resets the timer.
- **Low-traffic services:** one failure in 10 requests/hour is a 1000× burn for a 99.9% SLO and pages immediately. Options: synthesize traffic (black-box probes; cannot cover all real-user paths), aggregate related services sharing a failure domain, add retry/fallback to reduce single-failure harm, or negotiate a lower SLO/longer window.
- **Extreme availability:** a 90% target means a 100% outage consumes only 1.4%/hour, so the 2%/1h page can never fire — retune. A 99.999% monthly target exhausts in ~26 s, below notification time — design out total outage and use a 1% canary (~43 min to exhaustion) instead.
- **Group request types into a few classes instead of per-endpoint SLOs:** CRITICAL (99.99%, 100 ms p90 / 200 ms p99), HIGH_FAST (99.9%, same latency), HIGH_SLOW (99.9%, 1,000 ms p90 / 5,000 ms p99), LOW (99%, no latency), NO_SLO (dark launches/alpha). Fewer, meaningful buckets beat bespoke SLOs.

## Guardrails and limits

- **Low event counts break percentage SLOs.** With N discrete events per period and at least one allowed error, the ceiling is `(N − 1) / N` (10 events ⇒ ≤ 90%). Require all to succeed, lower the target, or recast the SLO over finer underlying work (rows reconciled per batch, not batch runs).
- **Tight SLOs are harder than linearly.** "One more nine = 10× harder" is not a strict relationship; some constraints become impossible at enough nines. Quantify alert volume/operational load from history before committing; prefer auto-remediation where a human cannot meet the response floor.
- **Troubleshoot slow burns breadth-first.** A slow burn is usually a high-cardinality exceptional event on particular code paths. Form a theory, search top-level possibilities breadth-first, then use tracing/observability to zoom into failing requests, find what distinguishes them from successes, and zoom out to compare.
- **Migration order for brownfield:** stop internal-attribute alerting first, then SLI thresholds, then move to SLO alerting. Run old and new in parallel only with the old system de-escalated (not paging) and a committed sunset date.
- **Alerting platform must support:** count/display metrics, multiple severities, flexible/runtime-definable rules, and simple deduplication. A platform lacking these is a blocker, not a workaround.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Keep a January CPU/qps threshold all year. | Growth from 100→116 qps makes a 90-qps threshold relatively tighter (23% below peak) and noisier; CPU ignores client-side/disk latency. | Alert on user-experience SLI/SLO; make targets reviewable. |
| Set the threshold at the last outage level, lower it after each failure. | Each outage lowers the trigger (63% CPU becomes an alert); alert fatigue + fog of war. | Replace proxied threshold tuning with SLO alerting; deliberately revise/remove alerts upward. |
| Rely on simple threshold alerts only. | Slow burns exhaust the budget without ever tripping a 100% outage threshold. | Add stateful slow-burn SLO alerting + the two hard alert conditions. |
| Alert only when burn rate crosses 1.0, or wait until budget zero. | At 1.0 the budget is merely consumed at the allowed rate (false alerts); at zero there is no time to act. | Alert partway (2%/1 h page, 10%/3 d ticket). |
| Use any rolling window without checking baseline/lookahead. | 15 min → 3 days alarms on blips; a 50-day projection cannot defend a 30-day budget. | Balance baseline/lookahead; separate gain/loss; enforce short-window + fail-entirely alerts. |
| Fire immediately on a 1%/1 h signal, or assume a 2% alert catches everything. | 60 s wait turns 1% → ~2%; a 2% alert never catches a 1.7% loss. | Wait only while effective loss stays below declared boundaries; rely on the larger window. |
| Set a 99% SLO on a 10-event period. | Half a request cannot succeed; 10 events cannot support >90% if one error is allowed. | Require all to succeed, cap at 90%, or recast over underlying work. |
| Pursue five/six nines by tightening alerts. | Human response minimums exceed the budget; a full outage is beyond auto-remediation. | Quantify alert load; treat as a business trade-off; use auto-remediation. |
| Rip out old alerts immediately, or run old+new indefinitely. | Stakeholders resist without evidence; running both while old pages doubles toil. | Audit the old corpus; run in parallel with old de-escalated + a sunset date. |
| Treat a slow-burn alert like a fast-burn one (depth-first). | Slow burns are high-cardinality exceptional events; depth-first wastes time. | Theory-first, breadth-first; zoom into failing vs successful requests. |
| Add alerts with no counter-pressure to remove them. | Incentives ratchet thresholds downward; fatigue and noise grow. | Require a deliberate revision/removal mechanism (governance). |

## Exact formulas and thresholds

- **Burn rate:** `burn rate = observed errors[window] / allowable errors[window]`; `allowable errors = (1 − SLO) × total[window]`.
- **Short-window budget-exceeded condition:** `SUM(errors) / SUM(all requests) > 1.0 − SLO`.
- **Worked 99.9% / 30-day example:** window = `2,592,000 s`; budget = `0.1% × 2,592,000 = 2,592 s = 43.2 min`. 1% of budget = `25.92 s` (~25 s of complete outage in 1 h); 10% = `259.2 s` in 1 week.
- **Days-to-exhaustion table:** `days = window_hours × 100 / loss% / 24`. 1 h at 10% ⇒ `0.42 d`; 24 h at 2% ⇒ `50 d`; 24 h at 1% ⇒ `100 d`; 8 h at 5% ⇒ `6.67 d`.
- **Low-event ceiling:** `(N − 1) / N` with at least one allowed error (10 ⇒ 90%).
- **Canonical pairings (multi-window multi-burn-rate):** 2% / 1 h (page) + 10% / 3 d (ticket); alternative 1% / 1 h + 10% / 1 wk.
- **Sustainment:** wait while effective loss stays below declared boundaries; calibrate from the inactionable-blip duration (e.g. 90% of blips < 30 s ⇒ wait ≥ 30 s).

## Helpful-alert gate and event-based SLIs

- **A helpful alert has four criteria, then a stricter two-part test.** Urgent user impact; actionable; novel; requires investigation rather than rote action. Operational subset: (1) it reliably indicates degraded UX, and (2) it is solvable systematically (not purely rote-automatable) without the responder divining the action. Delete alerts that fail both.
- **Thresholds fit known-unknowns, not unknown-unknowns.** A known-unknown is a recognized gap you can name/measure and have a plan for (disk 95% full, queue depth >70%, cert expiring in 10 days). Unknown-unknowns — emergent interactions, cascading retries, partial brownouts, cache-eviction churn — are the default at scale and need event-based SLO alerting + first-principles debugging, not a longer static-threshold list.
- **SLO alerts separate "what" from "why".** They detect the user-visible symptom and leave the cause to investigation; a potential-cause threshold prematurely asserts the why. Only delete noisy alerts once rich wide telemetry lets you debug safely in production.

## Alert quality under base rates, coverage, and silent failures

- **The base-rate paradox decides alert value before any threshold.** With few real attacks and any nonzero false-positive rate, false alarms swamp true ones (10 attacks per 10^6 sessions at 0.1% FP ⇒ ~100 false per true). False-positive rates above ~15% measurably degrade operators and cause responders to ignore pages; slash noise and prefer high-precision state-invariant alerts over volume.
- **Inject frequent synthetic canaries and honeytrap records.** Synthetic canary alerts cut missed-detection rates (shifts miss 60–75% → ~20%); high-value canary/VIP records and bulk-read volume anomalies surface misuse per-event rules miss. Never wire a noisy, spoofable detector to automatic blocking (self-inflicted denial).
- **Map telemetry coverage against the attack/kill chain.** List every telemetry source (access/auth logs, DB DDL/audit, cache ACL, container/firewall) against the non-sequential transitions (entry → foothold → lateral movement → target access → execute → exfil). An empty column is a detection blind spot; an unmapped source row is wasted spend.
- **Detect and analyze are two jobs.** Detection needs quantitative SLAs; analysis needs enough captured state transitions to reconstruct the timeline. Keep them separate.
- **Four complementary pillars:** change detection (strict change control), signature detection, anomaly detection (tolerating "normal abnormalities" like a quarter-end batch), and business-impact reconciliation (ledger vs. shipped inventory) — the last catches correctness exploits no raw threshold sees.
- **"Who watches the watchers": never route an infrastructure tier's alerts exclusively through that same tier.** Pair internal metrics with external objective probes (synthetic produce/consume canaries, lag-velocity) that survive the component they watch.
- **Alert on silent failures, not just loud ones.** Background thread death (log compactor/cleaner), silent quota throttle-time delay, RAID battery/SMART failure, and Linux load average counting uninterruptible `D`-state I/O sleep are outages with no error log. Avoid mixing `.` and `_` in topic/entity names (metric-normalization collisions).
- **Horizon alerts are known-unknowns to page on.** Monitor partner/third-party TLS certificate expirations (not just your own), 32-bit counter ceilings, and 2038-style time rollovers well before the deadline.

## Relative, predictive, and context-aware burn

- **Relative burn compares observed failures with failures allowed over the FULL SLO period, not a fixed short-window error %.** The allowed count derives from the expected total request rate over the whole period, so low traffic does not turn one failure in twenty requests into a spurious high-burn alert.
- **Predictive burn needs a baseline (lookback) and a lookahead of the same order of magnitude.** Never extrapolate a short baseline more than ~4× without seasonality compensation: 1 h baseline → 4 h horizon; 6 h → 24 h; a 30-day SLO projected 4 days ahead uses 26 trailing days.
- **Short-term and context-aware forecasts answer different questions.** Short-term extrapolates only the recent baseline; context-aware burn uses the whole trailing SLO window (including already-spent budget) and can make an error more urgent when little budget remains. Cache or incrementally maintain the rolling totals — naive whole-window recomputation at every evaluation interval can cost thousands/day in serverless compute for small datasets.
- **Multiple burn projections can trigger out of order** (a 2 h projection fires while a 1-day one does not, because baselines differ). Deploy multiple horizons and act on any that fire; the short window catches sudden change, the long window supports prioritization without hourly noise.
- **Preemptive forecasting is most preventive through ~99.95%.** Above that, calculations still report degradation but afford little lead time; very stringent targets require automated remediation rather than a human responder.

## Additional worked arithmetic

- **Event budget = total eligible requests × (1 − SLO).** 10,000,000 monthly requests at 99.9% → 10,000 allowed failures; the 43,800-unit month at 99% → 438 failures.
- **Relative-burn windows:** 2,880 fifteen-minute windows/month → ~3.4 allowed failures/window. A 4× alert fires above 13 failures in any trailing 15 min; a 20× alert above 68.
- **Time equivalents:** 99.9% = 8 h 45 min 57 s/year or 43 min 50 s/month; 99.95% ≈ 21 min 54 s/month.
- **Predictive linear equation:** `projected = baseline_failures × (lookahead / baseline)`; 24 h data of 1,440 units with 50 failures → `50 × (24/24) = 50`; six-hour data of 360 units with 5 failures → `5 × 24/6 = 20`. Proportional variant: 50% failure rate × 1,440 units/day = 720 failures/day vs 438 allowed → exhaustion in ~half a day.
