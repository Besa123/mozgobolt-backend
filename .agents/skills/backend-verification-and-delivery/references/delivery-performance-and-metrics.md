# Delivery Performance & Metrics — DORA Four Keys, Capabilities, Culture

Anchored to the Kotlin/JVM backend. Evidence-based practice for measuring and improving *software delivery performance* — the release/delivery outcome metrics that close P0-4/P1-14 and feed SLO/SRE work.

## 1. Measure the four global delivery outcomes

The four key metrics classify teams into high/medium/low performers. Instrument all four; never substitute proxies:

1. **Deployment frequency** — how often code is deployed to production.
2. **Lead time for changes** — commit-to-production elapsed time.
3. **Time to restore service (MTTR)** — time from a production incident to recovery.
4. **Change-failure rate** — % of production changes causing failure requiring remediation.

- **"Software delivery performance" is a latent construct** of three metrics (lead time, release frequency, MTTR); **change-failure rate is a separate but highly-correlated outcome**. Report all four, not a collapsed single number.
- **Never report LOC, velocity-as-productivity, "activity", or 100% utilization** as delivery performance. Utilization is a *negative* predictor of delivery; optimization against a non-bottleneck is waste.
- **There is no speed–stability tradeoff.** Tempo and stability improve *together* when quality is built in. Reject any plan that "goes fast" by deferring quality or security.

## 2. Continuous delivery — the capability that drives the metrics

Continuous delivery is the strongest predictor of the four metrics. Its foundations:

1. **Version control for all production artifacts** — code, config, scripts, migrations, docs.
2. **Every-commit CI** with fast automated tests.
3. **Short-lived trunk-based integration** (no long-lived branches).
4. **On-demand test data** (never production dumps; generated/versioned test data).
5. **Loosely-coupled, testable, deployable architecture** + empowered teams.

- **Developers own acceptance tests and testability**: keep the suite reliable, quarantine/delete flaky tests, run broader suites daily, preserve exploratory testers.
- **Test data management is a first-class capability** — isolate, generate, and version test data; a shared mutable test database blocks delivery.

## 3. Architecture for delivery

- **Loosely coupled, testable, deployable** architecture: bounded contexts and versioned APIs between components; teams can test/deploy independently without cross-team orchestration.
- Use **test doubles/virtualization** to decouple from hard-to-provision dependencies in tests.
- **Inverse Conway's Law**: evolve team structure to match the desired architecture, not the reverse.
- Empowered teams need the six autonomy freedoms (choose tools, choose how to work, own quality, own delivery, own specs, own improvement) — pick **usable** tools, not mandated ones.

## 4. Shift-left security (the delivery-friendly control)

- **Involve infosec from design through demos**; automate security tests in the pipeline; provide **preapproved libraries/toolchains** so teams don't hand-roll crypto/parsing.
- **External change-advisory-board (CAB) approval slows delivery without improving stability.** Prefer **non-author peer review + a fully automated, auditable deployment pipeline** for code, infrastructure, and database changes. (This is the evidence for replacing manual approval gates with automated change management + audit trail.)

## 5. Lean management & sustainable delivery

- **WIP limits only work combined with visual quality/productivity displays, obstacle removal, and daily production-monitoring feedback.** Small batches (<1 week).
- **Deployment pain is a defect signal**: painful/out-of-hours deployments indicate architecture+process defects. Make production reproducible from VCS and automate tests/integration/deployment until deploy is routine ("boring").
- **Burnout is a system defect, not an individual one**: fix workload, control, rewards, community, fairness, values. "Human error" is never the root cause — look for the process/system failure.

## 6. Culture & leadership

- **Westrum culture model** (pathological / bureaucratic / generative) predicts delivery, org performance, and job satisfaction. Generative culture = messengers not punished, failure leads to inquiry, responsibilities shared, novelty encouraged.
- **Culture changes through routines, not mandates**: management learns first → teams experiment → standardize what works → share → monitor. Go deep before wide; develop internal coaches; lead by example. Never copy/outsource culture.
- **Leadership is measurable and acts indirectly**: transformational leadership improves delivery *only through* technical + lean practices. Top-decile leaders don't outperform without suitable architecture/practices/team execution. Quality-first under pressure, psychological safety, protected improvement time.

## 7. Evidence discipline (when designing delivery metrics)

- **Theory/hypothesis first**; descriptive/exploratory findings never warrant causal language; correlational (regression/PLS/cluster) results are *not* causation.
- **Define a latent construct, use multiple manifest items**, pass convergent/discriminant validity and reliability before hypothesis testing; retest after a system/environment change.
- **All measures are proxies**: triangulate multi-metric telemetry + practitioner survey + SMEs/community/literature; system data is blind outside its boundary and can silently drift.
- **Sampling honesty**: state representativeness limits and never universalize dataset-bound numbers.

## 8. CI/CD pipelines as observable production systems

Treat the build/release pipeline as a production feedback system, not an unmeasured script runner:

- **Model CI/CD as traces:** map `workflow → job → step` as `trace → spans`, reconstruct the workflow **DAG**, and optimize **only the critical path** (speeding up a non-critical parallel job changes end-to-end delivery time by zero).
- **Declare build SLIs/SLOs:** track (1) pipeline success rate, (2) end-to-end validated lead time, (3) **flake rate** (detected via jobs that pass on retry after failing), (4) main-branch failure rate, and (5) compute/resource cost per validated change.
- **Deterministic-input caching is a correctness contract:** reuse a cached artifact, image layer, digest, or test result **only** when identical declared inputs guarantee byte-identical outputs (including compiler/toolchain version and env inputs).
- **Measure the retry tail-latency tax:** before hiding a flaky job behind automatic retries, compare **P50 vs P90** duration and inspect success-after-failure spans; retries inflate tail latency and mask real regressions.
- **Cross-tool trace stitching:** propagate trace context across machine/container boundaries **explicitly** (never assume ambient `TRACEPARENT` or local disk survives remote workers); use **one** native instrumentation mechanism per step (never double-instrument both Docker OTel and an external `otel-cli` wrapper); stitch CI job/step traces directly to BuildKit/build-daemon command traces via matching trace/span IDs.

## 9. Kotlin/JVM anchors

- Instrument the four metrics in the pipeline and telemetry: deploy frequency/lead time from CI/CD events, MTTR from incident tooling, change-failure rate from release+rollback records; compare RC against prior-release baseline (P1-14).
- Gradle/GitHub-Actions emit build/deploy events for lead-time measurement; Flyway + PostgreSQL migration success/failure feeds change-failure rate.
