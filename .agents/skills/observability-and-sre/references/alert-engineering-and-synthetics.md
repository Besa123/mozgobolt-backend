# Alert Engineering, Synthetics & Anomaly Guardrails — Rules, Seasonality, Chaos Plane

Operational alerting rules, Alertmanager hygiene, synthetic probes, seasonality baselines, and security-reliability tripwires for Kotlin/JVM, Ktor, PostgreSQL, and Valkey/Redis. Complements [slo-burn-rate-alerting-and-monitoring.md](./slo-burn-rate-alerting-and-monitoring.md) without bloating burn-rate math.

## Alert quality criteria and Prometheus rule hygiene

- **Apply EEMUA alert quality criteria to every alert.** Every alert must be relevant, unique, timely, prioritized, understandable, diagnostic, advisory, and focusing — not just "the metric crossed N". Prevent alert-storm cascades by design.
- **Aggregate across ephemeral hosts and test alerting rules in CI.** Write PromQL aggregations across pools (`sum without (instance) (rate(...[10m]))`) so autoscaling or pod churn never breaks alert math. Unit-test alerting rules in CI (e.g., `promtool test rules`) against synthetic time series before merging.
- **Guard non-SLO operational alerts with `for >= 2` evaluation intervals and a volume floor.** For infra/saturation rules (disk, queue depth, cert expiry), require `for >= 2` scrape/eval intervals plus a minimum request/event volume guard to suppress single-scrape blips. (Keep SLO burn-rate alerts on multi-window burn pairs rather than `for`.)
- **Use Alertmanager deduplication and inhibition.** Group related alerts via `group_by` and suppress downstream symptom pages via `inhibit_rules` when a higher-severity root failure (e.g., primary DB down) is already firing.
- **Keep a human in the loop on anomaly alerts.** Never wire uncalibrated "AI anomaly detection" straight to on-call pages or automated traffic blocking; route anomaly detectors to enrichment/dashboards or require multi-signal corroboration.

## Seasonality, Moiré spikes, and runaway-operation guards

- **Model diurnal and weekly traffic with `hour-of-week` baselines (`mean ± 2σ`).** Pair `1s → 1m → 1h` rollups with same-hour-of-week comparisons so predictable weekday peaks or weekend troughs neither trigger false pages nor mask off-peak regressions.
- **Detect Moiré spike interference.** Periodic jobs, cache refreshes, and client retry timers aligning on minute/hour boundaries create beat-frequency load spikes across shared DB/Valkey pools. Correlate periodic latency spikes with cron schedules and jitter timers.
- **Alert on `10x p95` delete or decommission volume.** A sudden `10×` jump over trailing `p95` deletion/purge rate signals a runaway batch bug, bad filter, or destructive automation before backups must be invoked.

## Gray-area outages, dead-man alerts, and out-of-DC synthetics

- **Monitor `4xx` gray-area outages explicitly.** A spike in `400`/`401`/`403` from a broken auth deploy, expired signing key, or schema mismatch is a full customer outage even when `5xx` stays at zero. Alert on `4xx` rate anomalies alongside `5xx` burn.
- **Deploy dead-man ("absence of errors" / `absent()`) alerts for low-volume and scheduled flows.** Zero errors when traffic or a scheduled job silently died looks "100% healthy" on a naive error-ratio chart. Alert on missing expected heartbeats or traffic floors.
- **Run synthetic probes expecting `0%` failures — and place them outside the datacenter.** In-process logging and metrics go blind during JVM OOM, full-disk reentrant logger traps, or DC network partitions. Pair internal telemetry with out-of-DC synthetic transactions and external business counters.
- **Instrument circuit breakers and enforce `>80%` observer sanity.** Emit counters/metrics for every breaker state transition (`closed` / `open` / `half-open`) and rejected call. If `>80%` of fleet instances trip or fail a health probe simultaneously, treat it as a shared dependency or observer fault rather than evicting healthy fleet capacity.
- **Run chaos experiments on an independent observability plane.** Never evaluate chaos blast-radius or abort triggers exclusively through the same control plane, log pipeline, or network path being fault-injected.

## Covert tripwires and compartment-boundary alerts

- **Deploy covert tripwires and canary records.** Seed decoy endpoints, unused credentials, or VIP canary DB rows that legitimate traffic never touches; any access is a high-precision alert immune to the base-rate paradox.
- **Alert on unexpected cross-compartment successes.** A `200`/allow crossing a trust or tenant compartment boundary that policy forbids is a critical security/isolation failure even though zero errors were logged.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Exclude all `4xx` from outage detection. | Expired signing key or broken client validation returns `401`/`400` to 100% of users while `5xx` stays 0%. | Alert on `4xx` baseline jumps and classify server-induced `4xx` regressions. |
| Rely on error-rate alerts alone for low-volume jobs. | Worker crashes or queue disconnects; `0 errors / 0 runs` never fires an error alert. | Add `absent()` / dead-man traffic-floor alerts and `Test Message` probes expecting `0%` failure. |
| Rely only on in-app logs/metrics during JVM OOM. | Heap exhaustion stalls log flushers and metrics endpoints; alerts go silent during the outage. | Pair internal signals with out-of-DC synthetic probes and external business counters. |
| Evict pods when `>80%` fail a dependency probe simultaneously. | Fleet drains to zero because the downstream dependency or probe network broke, not the pods. | Enforce `>80%` observer-sanity check and breaker transition telemetry before eviction. |
| Deploy PromQL rules without `without (instance)` or CI tests. | Pod autoscaling breaks `sum` math or typoed rules silently never fire in production. | Use `sum without (instance) (...)`, Alertmanager inhibition, and CI `promtool test rules`. |

## Exact anchors

- **PromQL aggregation:** `sum without (instance) (rate(...[10m]))`; `for >= 2` eval intervals + volume floor on non-SLO rules.
- **Seasonality & abuse thresholds:** `hour-of-week` `mean ± 2σ` with `1s → 1m → 1h` rollups; `10x p95` delete/decommission alert.
- **Sanity & probe invariants:** `>80%` simultaneous failure = observer/shared-dependency check; synthetic probes expect `0%` failures; independent chaos observability plane.
