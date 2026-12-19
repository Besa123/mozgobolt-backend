# SLO Statistics & Reliability Math — Availability, Queueing, Durability

Imperative discipline for the probability/statistics that back reliability targets on a Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis backend. Use these to turn sparse measurements into defensible SLO targets and capacity decisions; report uncertainty, never a bare point estimate.

## Availability composition and independence

- **Compose availability by multiplication only under independence.** `R_total = ∏ R_component`. A single data center that must succeed for the frontend to succeed sets `P(frontend ok) ≥ P(dc ok)`; the caller's target cannot exceed the dependency's.
- **Two independent 99% failure domains can back a 99.99% caller.** For two data centers, success = everything except double failure: `P(f)² < 0.0001 ⇒ P(f) < 0.01`. Redundancy across *independent* domains buys orders of magnitude.
- **Independence is an assumption, not a fact.** Retries, overload, correlated rollouts, and shared fate (power/network/lightning) violate it. State it, test it, and model correlated failure separately.
- **Never retry the same request on the same host during a correlated outage.** Fail over to a second failure domain; cap and delay retries to avoid amplification.
- **Counts of outcomes prove nothing without probabilities.** "Four successes vs one failure" tells you nothing if the single double-failure outcome is more likely than all four successes combined.

## Point estimation, priors, and uncertainty

- **Maximum likelihood estimation (MLE).** For a binomial, `p̂ = k/n` — the observed success fraction. More data sharpens the likelihood without moving the MLE (4/5 and 400/500 both maximize at `.8`, but 500 falls off far more steeply).
- **Maximum a posteriori (MAP).** Maximize `P(p | E) ∝ P(E | p) P(p)`. MLE is MAP with a uniform prior. A prior biases inference explicitly; a bad prior changes the answer drastically — declare it and show sensitivity.
- **Never let a steady-state-only prior hide a down state.** A prior equivalent to "999 successes, 1 failure" yields a MAP ≈ `.998` after one observed failure and ≈ `.994` even after five — a fully down service would never page. Use a mixture prior `P(p) = a·P(p|up) + b·P(p|down)` that gives weight to `p = 0`.
- **Report a full posterior / highest-density interval (HDI) for small samples.** A point estimate discards uncertainty. With a flat prior, `n=30, k=30` gives posterior `31·p^30` (mode 1, but lower values credible); one failure can leave a 95% HDI including `.998`; two failures include a 99.9% SLO only with ~33+ samples.
- **Low-QPS is statistically unstable.** Five requests in five minutes with one failure reports 80% against a 99.9% SLO; a truly 99.99% service can produce that by chance (median wait to a failure ≈ `⌈−1/log₂(1−q)⌉ ≈ 6,932` requests for `q = 0.0001`). Report sample count + confidence, use a longer window or representative probes, and distinguish synthetic from production evidence.
- **Credible ≠ confidence interval.** A credible interval is a posterior-probability statement; a confidence interval is a repeated-sampling statement.

## Arrivals, queueing, and latency

- **Poisson counts model independent random arrivals** with `P(k) = (μt)^k e^(−μt) / k!` (= `λ^k e^(−λ)/k!` for `λ = μt`). Variance equals the mean (`σ = √μ`); larger volume ⇒ larger absolute variation.
- **A queue is stable only when arrival rate ≤ completion rate** (`μ_a ≤ μ_c`). **Little's law:** `N = μ_a · w` at steady state (number in system = arrival rate × mean time in system), regardless of the arrival/processing distribution.
- **M/M/1 mean latency:** `L = 1 / (μ_s − μ_a)` (service rate, not exit rate). Latency explodes as the rates converge; it looks insensitive to utilization `ρ = μ_a / μ_s` until it suddenly is not.
- **High percentiles are the leading indicator.** High percentiles exceed the mean and climb with `ρ`; monitor them even though few requests see the tail. Note sample cost: a P95 needs ~20 observations.
- **Adding workers is not simply additive.** M/M/c gives total service rate `c·μ_s`, but shared network/disk/DB reduces each worker's effective rate; measure contention after scaling.
- **Never plan capacity from the average alone.** Provision against the variance and high quantiles (Poisson mean 100/h ⇒ 95th percentile ≈ 117).

## Durability vs availability

- **Durability ≠ availability.** Availability = can a client get stored data now; durability = will a known-healthy copy exist when accessed later. Request success is the wrong durability SLI: 10,000 QPS can sustain 1 error/s at 99.99% availability while losing 1 byte in 10,000 destroys trust. Durability events are data-loss events.
- **Model durability as expected data lifetime**, `E[t] = ∫ t f(t) dt`, of the unit of data (e.g. a kilobyte). Expectations add for sums and multiply for independent products, but the variance is lost and the result is parameter-sensitive.
- **Drive failure is modeled as a Poisson process** with rate `μ` per drive (independent rates add; a nonhomogeneous rate `μ(t)` models bathtub behavior). Latent failures are measurable when replication exists, without hurting customers.
- **Too reliable to measure ⇒ use a prior upper bound.** 1,000 drives watched a month with zero failures ⇒ MLE = 0, which is not evidence of immunity. Use MAP/Bayesian with a prior.
- **Replica loss-time is a modeled baseline, not a guarantee.** Two drives: `E_2 = (μ+λ)/(2μ²) + 1/μ`; three drives: `E_3 = ((μ+λ)(2μ+λ))/(6μ³) + (μ+λ)/(2μ²) + 1/μ` (λ = recovery rate, repair back to full health). At `μ = 1/1,000,000`/h and `λ = 1`, `E_2 ≈ 60,000` yr and `E_3 ≈ 1.9×10¹³` yr — a baseline for engineering protections, never a guarantee against software bugs or unmodeled causes.
- **Monitor durability with leading indicators, not raw degraded counts.** Track the P90-something time blocks stay replica-degraded and the velocity of time-/percent-degraded metrics to detect tipping points before loss exceeds budget.

## Architecture anchors for SLO-first design

- **Start from user journeys and product/UX research**, not raw system metrics (bytes/QPS have no user context). Define distinct SLIs/SLOs for distinct journeys and for synchronous, asynchronous, and batch paths.
- **The SLO timer spans the full client request → subrequests → response.** End-to-end latency is the design object.
- **Match storage tier to the latency target.** HDD ≈ 10 ms seek + 5–40 ms read (up to ~50 ms for 1 MB); SSD ≈ 1 ms / ~10,000 IOPS; RAM ≈ 0.01 ms / ~100,000 IOPS. A hard disk baseline can consume the latency budget for 10 × 100 KB thumbnails.
- **Account for the MTTR path in the error budget.** Bare-metal `MTTR = hardware time (acquisition + install + setup + verification) + software time (configuration + deployment + verification)`; hosted `MTTR ≈ rescheduling/spin-up time`. A ~3-hour bare-metal repair can exhaust a three-nines quarterly budget.
- **Human-response risk formula:** `1 − SLO = ((MTTD + MTTM) / MTBF) × IMPACT` (MTTD = detect, MTTM = mitigate, MTBF = between failures, IMPACT = % affected requests/users; each a windowed mean).
- **Classify caches and their failure modes.** A capacity cache (serves precomputed results) failure re-routes full traffic and jeopardizes the SLO; a latency cache (hot data from memory) failure is a miss already budgeted. Protect capacity caches on the critical path.
- **Design graceful degradation deliberately.** Prioritize critical request classes under congestion; serve lower-resolution variants lazily; reroute to healthy backends internally.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Copy a four-nines SLO onto a single-data-center dependency. | `P(frontend ok) ≥ P(dc ok)` is the floor; network + other deps make the requirement strictly greater. | Add an independent second domain (`P(f)² < 0.0001 ⇒ P(f) < 0.01`), or renegotiate the slice. |
| Apply binomial/geometric/Poisson math without checking independence. | Retries/backoff/overload/rollouts/lightning correlate failures; estimates carry unquantified error. | Treat independence as an explicit assumption; filter/segment; model correlated failure. |
| Judge low-QPS availability from a 5-minute ratio. | One failure in five = 80% against 99.9%; a 99.99% service shows it ~ every 5 days. | Report confidence + sample size; use posterior/HDI or a calibrated MAP rule. |
| Use a strong steady-state prior and trust every page. | Prior 999:1 ⇒ MAP ≈ .994 even after five failures; a down service never pages. | Use a mixture prior with a down state; relax prior; threshold ~2 missed requests. |
| Report one MLE/MAP number for a tiny sample. | 4/5 and 400/500 share `.8` but differ in evidence. | Report posterior + HDI; increase sample size. |
| Provision capacity from the average arrival rate only. | Poisson variance = mean; high counts occur; queue destabilizes as ρ→1. | Provision against variance/high quantiles; monitor ρ and μ_s. |
| Monitor only average latency. | `L = 1/(μ_s−μ_a)` explodes as rates converge; high percentiles exceed the mean. | Track service time, utilization, and the high-percentile tail. |
| Use request success as the durability SLI. | 1 error/s at 10,000 QPS meets 99.99% while losing 1 byte in 10,000 destroys trust. | Define durability as expected data lifetime; measure latent replica failures/recovery. |
| Treat the replica-loss estimate as a guarantee. | Model assumes instant replication + 1-h repair; omits software bugs; no variance. | Use as a baseline for further protections; monitor actual failure/repair rates. |
| Estimate failure rate as zero from no observations. | MLE = 0 is not immunity; exponential lifetimes allow early failures. | Use MAP/Bayesian upper bound; retain redundancy. |
| Choose big-iron with a nonportable DB and no repair plan. | MTTR includes acquisition/install/setup/verify; ~3 h exhausts a three-nines quarter. | Prefer fungible hosted capacity or a budget-fitting repair path. |
| Treat a capacity-cache failure as a budgeted miss. | Failure re-routes full traffic through the system and jeopardizes the SLO. | Protect capacity caches on the critical path; verify latency-cache timing. |

## Exact formulas

- **Binomial PMF:** `f(k; n, p) = C(n,k) p^k (1−p)^(n−k)`, `C(n,k) = n!/(k!(n−k)!)`; `C(4,2)=6`. p=.6, n=10 ⇒ P(exactly 6) ≈ .25.
- **Geometric PMF:** `f(k,q) = (1−q)^(k−1) q`; `E = 1/q`; median ≈ `⌈−1/log₂(1−q)⌉`.
- **Poisson PMF:** `f(k) = (μt)^k e^(−μt)/k!`; Var = mean.
- **Exponential:** density `μ e^(−μt)`; CDF at the mean ≈ 0.63.
- **MLE:** `p̂ = k/n`. **MAP:** `p̂ = argmax_p P(E|p)P(p)`. **Evidence:** `P(E) = ∫ P(E|p)P(p) dp`.
- **Little's law:** `N = μ_a · w`. **M/M/1:** `L = 1/(μ_s − μ_a)` (55 s service / 60 s interarrival ⇒ 11 min).
- **Utilization:** `ρ = μ_a / μ_s` (single server); `ρ = μ_a / (c·μ_s)` (c servers).
- **Replica loss-time:** `E_2 = (μ+λ)/(2μ²) + 1/μ`; `E_3 = ((μ+λ)(2μ+λ))/(6μ³) + (μ+λ)/(2μ²) + 1/μ`.
- **Risk formula:** `1 − SLO = ((MTTD + MTTM) / MTBF) × IMPACT`.
