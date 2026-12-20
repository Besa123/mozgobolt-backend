# Instrumentation & OpenTelemetry — Trace-First, Auto vs Custom, Span Design

Imperative discipline for instrumenting a Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis backend with OpenTelemetry as the vendor-neutral standard, so emitted telemetry is trace-first, backend-agnostic, and designed rather than maximal.

## Core rules

- **Instrumentation is the practice of adding code so the app emits data about what it does while it runs.** It is a primary deliverable that evolves with the system (like tests), owned by the engineers who write the app — not an ops afterthought. Discuss telemetry in feature planning, review it in code review, and close telemetry gaps in post-incident review.
- **OpenTelemetry is trace-first because shared context is the glue.** With an active context, every signal (span/metric/log) can be associated with the same unit of work; without it, metrics and logs still have value but lose the cross-signal benefit. Application code emits through OTel APIs; the destination is configuration and can fan out to multiple backends.
- **Combine automatic and custom instrumentation.** Automatic covers technical plumbing (HTTP, DB queries, external calls) for breadth; custom captures domain workflows, business-rule decisions, critical user journeys, and domain errors ("email already in use", "invalid coupon", "wrong experiment group"). Automatic alone cannot explain business context.
- **Propagate context both between and within processes.** Inter-process via HTTP headers (W3C `traceparent`/`tracestate`), message envelopes, RPC headers, or env vars; intra-process via a request/coroutine-scoped context so new spans/metrics/logs inherit it.
- **Do not create a span for every function.** Apply the two-gate test: *interesting* (meaningful latency/failure impact) and *aggregable* (grouping by name+attributes yields useful trends). Create spans for HTTP handlers, DB queries, external calls, cache lookups, queue publish/consume, I/O validation, and business transactions/sagas. Omit helpers, loop iterations, getters/setters, pure-CPU validation, and orchestration that only sums already-instrumented children.
- **Choose true component boundaries, not organizational ones.** Traces should mirror the actual service/component domain, not team org charts.
- **Names must be descriptive, stable, and groupable.** Dot notation, snake_case; move identifiers/variable route segments from names into attribute values; normalize dynamic routes to templates (`/users/{id}`). Keep units in metadata, never baked into names (`http.server.request.duration`, not `_ms`).
- **Keep instrumentation backend-agnostic and defer processing.** Do not pre-decide drops/transforms based on a backend's limits; normalize, reduce, and filter PII in the pipeline. Emit portably now; you can always drop later, never recover what was never collected.
- **Emit asynchronously and support dynamic verbosity.** Export spans/metrics/logs on bounded non-blocking queues so collector backpressure never stalls Ktor request threads; support runtime dynamic verbosity / authorized debug-header tracing without redeploying.
- **Offload cross-cutting plumbing to a sidecar/service mesh when appropriate.** Standardize uniform access logs, edge transport metrics, and header propagation in the sidecar/mesh rather than duplicating instrumentation plumbing across shared libraries and polyglot services, while keeping domain/business attributes in-app.
- **Layering is not duplication.** Traces give causality/full-request context; metrics give cheap long-term storage and fast alerting; logs/events cover rare-vs-common and audit. Derive low-cardinality metrics from spans via the Collector — not a second instrumentation pass.
- **Emit a span AND a histogram for handled requests, splitting `queue_time` vs `processing_time`.** Keep reliable histograms for last-ditch RED alerting when high throughput forces trace head-sampling (never derive accurate RED metrics from head-sampled spans — support is experimental). Split `queue_time` from `processing_time` to distinguish worker saturation from slow execution; prefer OTel semantic conventions with Prometheus `3.x` native OTLP, Exponential Histograms, and Exemplars (`trace_id` links) over Pushgateway.
- **Treat telemetry like software under test.** For a migration or AI-assisted change, capture before/after telemetry, diff legacy vs OTel output, and validate against a checked-in schema.

## Span design for hard topologies

- **Streaming, Outbox & Saga envelopes:** serialize W3C `traceparent`/`tracestate` alongside `event-id`, `correlation-id`, `aggregate-id`, and `timestamp` in every message envelope to stitch distributed traces end-to-end across Outbox, broker, consumer, and Saga steps. Producer emits `messaging.publish` with destination/business attributes; consumer emits `messaging.process` *linked* to the producer (not a direct child). Carry a hashed unique transaction ID for cross-trace correlation. Alert on stage counters/histograms (publish-to-process latency, stages per transaction), not sampled spans.
- **Fan-out/fan-in:** use a root + span links to worker tasks + a final summarization span that rolls up success/failure.
- **Long-running jobs:** model each long stage as its own trace linked by span links/correlation IDs — never make hours-long transforms direct children (million-children trace hazard). Do not periodically flush/update an existing stored span (most stores reject or mishandle updates); emit additive status via metrics/logs or one wide completion event.
- **Serverless:** prefer a small number of rich custom spans (one well-designed invocation span with key attributes) over a sprawling hierarchy; budget cold-start and memory. A "sleeping" span persisted before freeze and sent after thaw exposes the cold/warm cycle.
- **eBPF/OBI** is a gap filler for uninstrumented/legacy paths and kernel detail, not a replacement for application intent — it carries privilege/conflict concerns.

## Naming & schema anchors

- Follow OTel semantic conventions (v1.43): `http.request.method`, `http.response.status_code` (older `http.status_code` deprecated), `http.route`, `db.system`, `exception.type`, `user_agent.original`. Domains namespaced specificity left→right; actors as client/server or producer/consumer.
- Make telemetry conventions schema-driven and versioned in source control (attribute names, types, units, org-wide concepts). Verify at compile/runtime; drop mystery attributes in the pipeline; normalize in flight before alerting.
- Sensitive telemetry needs defense in depth: stable one-way hashing for identifiers, SDK/Collector filtering and allowlists, and PII transforms before the event leaves the process.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Use only automatic instrumentation. | A 200 ms query is visible but not that it was a registration flow failing because the email was in use. | Add custom instrumentation for journeys, domain errors, pipeline stages, flags, user segments, request source. |
| Instrument every function/loop/getter. | A trace with dozens of two-millisecond spans is expensive and buries the signal. | Apply interesting + aggregable; roll small work into a parent attribute or use profiling. |
| Publish to a queue without serializing context. | The consumer's span can't link to the producer; async work appears orphaned. | Inject context into the envelope; producer/consumer spans + span links + a hashed transaction ID. |
| Model an hours-long ETL as one root's children. | Million-children trace, costly and unusable; parent completion waits on every stage. | Separate linked stage traces, status metrics/logs, or one wide completion event. |
| Periodically update a stored root span. | Most tracing stores reject updates; the record is missing or corrupt. | Emit additive status via metrics/logs; close the root once. |
| Derive RED metrics from head-sampled spans. | Sampling removes events non-deterministically; rates/durations are biased. | Use regular histogram instrumentation; treat metrics-from-sampled-spans as experimental. |
| Put raw IDs/route values/units into span names. | Every user ID creates a new name; unit suffixes create inconsistent keys. | Normalized route/operation templates; dynamic values in attributes; units in metadata. |
| Send raw sensitive user values "just telemetry". | PII/identity numbers spread across vendors and complicate retention/audit. | Stable hashing, SDK/Collector filtering, PII transforms, controlled re-identification. |
| Shape spans to team ownership. | The trace reflects org structure, not real dependencies. | Model actual component/service domain boundaries. |
| Let an AI agent make broad instrumentation edits without a plan. | It copies the dominant local pattern (good or bad), invents attributes, produces an unreviewable diff. | Reviewed span/name/attribute/signal plan first; small targeted diffs; schema validation in CI. |

## Exact formulas and anchors

- **Span-selection gate:** create a span iff `interesting(meaningful latency/failure) AND aggregable(useful group-by trends)`; otherwise omit or fold into a parent attribute.
- **Noise heuristic:** a trace with ~100 two-millisecond spans is too granular; favor a few meaningful spans over both extremes.
- **Streaming metric vocabulary:** stage counters (`processed_total`, `failed_total`), histograms (publish-to-process latency, stages per transaction), exemplars (outlier metric point → specific trace/span).
- **Context propagation contract:** W3C Trace Context `traceparent` (`version-trace-id-parent-id-flags`) + `tracestate`; intra-process current-context scope inherited by child spans/metrics/logs.
