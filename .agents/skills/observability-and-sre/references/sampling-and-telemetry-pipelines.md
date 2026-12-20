# Sampling & Telemetry Pipelines — Weighted Reconstruction, Target-Rate, Consistent Trace Sampling, Pipelines

Imperative discipline for sampling telemetry without losing the ability to reconstruct the population, and for running a telemetry pipeline that decouples producers from consumers. Applies to a Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis backend.

## Sampling core rules

- **Sampling is weighted reconstruction, not silent deletion.** Keep representative events (including enough *good* events to compare against failures) and carry the metadata to reconstruct the shape and volume of the unsampled population.
- **Every retained event/span carries the rate in force when it was kept.** Rates vary by service, within a service, and over time; without the recorded weight a collector cannot reconstruct counts or latency sums after a rate change.
- **Constant-probability counts and sums must be reweighted.** A retained event represents `sampleRate` similar events: estimated count = `Σ sampleRate_i`; estimated duration sum = `Σ (duration_i × sampleRate_i)`. Only for a truly *constant* probability do ordering/quantiles (median, P99) need no adjustment.
- **A changing rate makes weights mandatory in every reconstruction.** Never average values with unequal weights; expand each value by its weight (weighted percentile). Worked: `{1,5}, {3,2}, {7,9}` → unweighted median 3, weighted median 7.
- **Fixed probability is statistically weak exactly where tails matter.** A 1% head sample can miss an error occurring in 0.1% of requests, underrepresent low-volume customers, let one high-volume customer dominate, and fail to cap load during a surge. Use importance/key/recent-volume/target-rate sampling instead.
- **Head vs tail is a decision-timing question.** Head sampling can use only properties known at initiation and must propagate its decision downstream; status/latency/outcome fields require a tail decision, which cannot recover upstream context already discarded. Complete tail sampling buffers the whole trace externally (collector-side), not inside instrumented code.
- **Consistent trace sampling uses one propagated random value, not fresh coin flips.** A root generates/derives a central sampling ID; with the same ID and keep predicate, a rarer child (larger weight) is kept only when its lower-weight parent is also kept. Require `s_parent <= s_child` (parent weight ≤ child weight) — parent 10 (1/10) and child 1000 (1/1000) means every kept child has a kept parent; the reverse produces orphan spans.
- **Head and tail can coexist, but head retention overrides local sparsity.** When a parent propagates a head decision and rate, every child accepting it must be recorded even if its local rate would not have kept it; only with no head sample does a child make an independent tail decision.
- **Target-rate sampling is a closed-loop budget.** Recompute the next inverse-probability weight from the prior interval's observed count and the desired events/sec; clamp to ≥ 1; reset the counter; record the per-event weight.
- **Per-key targets contain runaway categories.** Give errors/slow outliers their own measured count and target so an error storm consumes the outlier budget instead of forcing every error through or exhausting the ordinary budget. Generalize to arbitrary keys (error message, backend shard, latency bucket); use a negative-rate sentinel for known-noisy events (keep-alives, health checks) and fall back to keeping an unseen key until a rate exists.

## Telemetry pipeline core rules

- **The pipeline is `collect → normalize/secure → enrich → reduce → route`,** supported by data resilience and pipeline control/observability.
- **Normalize and secure as early as possible.** Parse/coerce unstructured logs into structured events, fix timestamps, enforce schemas, and apply PII redaction + access/retention/residency policy before bad or sensitive data reaches every downstream tool.
- **Enrich early** with infrastructure, business, and resolved external context (pod, node, region, AZ, customer, environment, service tier, IP→location, DNS→hostname).
- **Reduction belongs centrally and must preserve visibility.** Filter low-value logs, deduplicate repeats, aggregate to higher-level views, and apply head/tail/adaptive sampling; keep a high signal-to-noise ratio and allow real-time policy change.
- **Routing is fan-out, not duplication.** One standardized stream feeds SIEM/APM/analytics/compliance archives; adding a tool becomes configuration, not reinstrumentation.
- **Resilience must absorb backend/network/volume shocks.** Enforce collector ingress rate limits, async non-blocking in-app emission with bounded queues (shed telemetry before OOMing or stalling app threads), adjustable collector buffers with optional disk persistence, exponential-backoff retries with backpressure, and redundant agents/gateways/control planes.
- **Keep agents lightweight, gateways survivable.** Run a node-level **Fluent Bit DaemonSet** (not heavy per-pod `fluentd` sidecars) with explicit CPU/memory limits and in-app JSON emission (avoiding regex-forwarder CPU starvation); gateways scale horizontally with redundancy/load-balancing and carry reduction/compliance/routing/buffering, exposing queue depth, latency, and error health.
- **Brownfield adoption is phased and reversible.** Prove a greenfield path → redirect existing agents into gateways → replace legacy agents only after confidence. Run old and new side by side; prioritize high-value streams.
- **Cost control happens before expensive ingest.** Filter/dedupe/sample/drop/redact before premium backends; route only critical signals to premium stores and archive raw logs cheaply in **object storage** (not expensive search indexes-as-DB); make cost drivers explicit with real-time flow visibility.

## Metrics collection topology and TSDB engineering

- **Choose pull vs push deliberately.** Pull wins on `/metrics` debugging, instant target-down health check, and source authenticity; push wins on short-lived batch/serverless jobs and cross-firewall egress. Shard a pull collector pool by consistent hashing so each target is scraped exactly once; a local push agent's disk buffer is lost on ephemeral autoscaled hosts. Prefer Prometheus `3.x` native OTLP ingestion, Exponential Histograms, and Exemplars over Pushgateway when an OTel Collector pipeline is available.
- **Size the time-series store for access skew and cardinality.** Most queries hit the recent window (last ~1 day); use double-delta timestamp encoding and tiered downsampling (`raw 7 d → 1 m 30 d → 1 h 1 y` + cold storage). Enforce low-cardinality labels strictly; high-cardinality IDs stay in events/traces.
- **Model the alerting pipeline as a durable state machine.** Alert manager: rule cache, per-instance filter/merge/dedupe, durable KV state `inactive/pending/firing/resolved`, and decoupled delivery through a queue. A stateless evaluator re-fires or drops alerts across restarts.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Pre-aggregate everything instead of sampling raw events. | Per-dimension context lost; can't drill into an emergent failure or compare good vs bad. | Keep representative raw events with dimensions and weights. |
| Treat `sampleRate` as the keep fraction. | Condition inverted; counts and latency sums wrong. | Keep when `r < 1 / sampleRate`; record `sampleRate` as the represented population per kept event. |
| Compute a variable-rate median/count without weights. | `{1,5},{3,2},{7,9}` gives median 3 unweighted vs 7 weighted. | Expand by weight or use a weighted percentile. |
| Let each service sample the same trace independently. | Downstream span retained while upstream parent spans were dropped. | Propagate one sampling ID/decision; test the parent/child threshold implication. |
| Late tail decision after upstream already sampled. | Only downstream outliers survive; the upstream context is gone. | Buffer complete traces at the collector, or make the head decision early and propagate it. |
| Per-key target without a lower clamp or interval recompute. | A rate < 1 claims to keep >100%; a stale rate misses surges. | `max(1, count / (interval × target))` from the prior interval, reset the counter. |
| Unsynchronized counters/rates in concurrent handlers. | Lost increments, torn reads, biased samples. | Atomics or a synchronized snapshot; test under concurrent load. |
| Point each app at every backend with proprietary agents. | Adding a tool = reinstrumenting producers; policy changes repeated per team. | Standard pipeline with receivers/processors/exporters. |
| Send raw/unredacted logs straight downstream. | Sensitive data and wrong timestamps propagate to every tool. | Normalize/secure at the earliest stage. |
| No buffering/retry/backpressure/redundancy. | Backend outage loses telemetry; retry storms; single gateway = SPOF. | Adjustable buffers, exponential backoff, backpressure, redundant gateways. |
| Heavy processing/buffers on the app host. | Collection competes with the workload it observes. | Lightweight agents; heavy work in gateways. |
| Big-bang replacement of the brownfield estate. | Disruption, lost confidence, fragile apps block the majority. | Phased, reversible, side-by-side migration. |

## Exact formulas and anchors

- **Keep predicate / weight:** keep when `random r < 1 / sampleRate`; a retained event represents `sampleRate` events. Estimated count = `Σ sampleRate_i`; estimated duration sum = `Σ duration_i × sampleRate_i`; constant rate with K kept = `sampleRate × K` (never report K).
- **Recent-volume target rate:** `s_new = R / (60 × T)` for target T events/sec and prior-minute count R over a 60 s window; clamp `sampleRate = max(1.0, s_new)`.
- **Per-key target rate:** `newRate[k] = counts[k] / (interval × targetRates[k])`, clamp below 1 to 1.0, reset each category counter; gate recording on `sampleRate > 0`.
- **Consistent trace nesting:** `s_parent <= s_child` (equivalently keep-probability parent ≥ child); example parent `s=10` (1/10), child `s=1000` (1/1000).
- **Illustrative defaults (not mandates):** fixed rate 1000; ordinary target 4/s, outlier target 1/s; outlier = `err != nil` or elapsed > 500 ms; parent/child 10/1000. Choose from workload shape.
- **Pipeline stages:** collect → normalize → secure → enrich → reduce → route; foundations: data resilience + pipeline control/observability (throughput/error/latency visibility, policy enforcement, runtime config, incident reroute/rehydrate, fleet health + versioned rollouts).
