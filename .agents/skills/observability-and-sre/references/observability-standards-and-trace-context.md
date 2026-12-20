# Observability Standards & Trace Context — W3C, OTel Spec, Prometheus, USE, Coordinated Omission

Imperative discipline derived from the public standards that anchor this skill. These are the normative references for reconciliation; apply them before inventing anything proprietary.

## W3C Trace Context 1.0 (Recommendation 2021-11-23)

- **`traceparent` = `version-trace-id-parent-id-flags`**: `version` `00` (2 hex), `trace-id` 32 hex (16 bytes), `parent-id` 16 hex (8 bytes), `flags` 2 hex (`0x01` = sampled).
- **If a received `traceparent` is shorter than 55 characters, restart the trace** (generate new IDs) — never trust a malformed value.
- **`tracestate`** carries vendor extensions, versioned via the `traceparent` version prefix; entries must round-trip unchanged.
- **Propagate** via HTTP headers, message envelopes, RPC metadata, or environment variables; intra-process via the current thread/coroutine context. This supersedes any `Sampling-ID`/`Upstream-Sample-Rate` sketch header.

## OpenTelemetry (v1.5x, semantic conventions v1.43)

- **Scope:** context, propagators, tracing (spans), metrics, logs, semantic-conventions. **Trace-first:** an active context associates every signal with the same unit of work.
- **API contract:** emit through OTel APIs; destination is configuration (fan out to many backends). Library API defaults to a no-op with no overhead unless configured.
- **Stable semantic names:** `http.request.method`, `http.response.status_code` (older `http.status_code` deprecated), `http.route`, `db.system`, `exception.type`, `user_agent.original`, `trace.trace_id`/`trace.span_id`/`trace.parent_id`. Dot-separated namespaces, specificity left→right; actors as client/server or producer/consumer. `duration_ms` is provider-specific — OTel span duration is nanoseconds.
- **Tooling:** OpenTelemetry Collector (receivers/processors/exporters/extensions), OTel Collector Builder (OCB) for tailored distributions, Weaver for telemetry schemas, OpAMP for collector fleet management.

## Prometheus conventions

- **Metric naming & Prometheus 3.x OTLP:** snake_case with a domain prefix (`http_requests_total`); unit expressed by the name (`_seconds`, `_bytes`), never a `_ms` suffix in an arbitrary position. Prefer Prometheus `3.x` native OTLP ingestion with Exponential/Native Histograms and Exemplars (linking outlier histogram samples directly to `trace_id`) over legacy Pushgateway patterns.
- **Four Golden Signals & separate error latency:** track Latency, Traffic, Errors, and Saturation; always measure **error latency separately from success latency** because fast `500` failures pull down combined latency percentiles and mask slow degraded `200`s.
- **Histogram buckets:** the defaults (`.005, .01, .025, .05, .1, .25, .5, 1, 2.5, 5, 10`) assume HTTP latency in seconds. **Re-bucket to SLO thresholds** (or use Native/Exponential Histograms) so the SLO percentile can be computed accurately.
- **Recording rules:** named `level:metric:operations` (e.g. `job:request_duration_seconds:rate5m`); use them to pre-compute low-cardinality aggregates and reduce cardinality.
- **Cardinality:** strictly low-cardinality label sets; a high-cardinality identifier (`transaction.id`, `user_id`) belongs in logs/events/traces, never as a metric label.

## USE Method (Brendan Gregg)

- **For every resource check Utilization / Saturation / Errors.** Utilization = time/resource busy; saturation = queue/backlog of waiting work; errors = count of failed operations.
- **Flame graphs** are the standard CPU-profile visualization (width = time incl. children; stacking = call relationship).

## Coordinated omission (Gil Tene)

- **A load generator that waits for a response before the next request omits the bad results exactly when the system stalls.** During a stall it records zero slow samples, biasing the reported distribution optimistic.
- **Worked:** a 100 s test with one 50 s stall can report p99 < 1 ms while the true mean is ~25 s.
- **Never report mean latency alone** (means hide multimodal/tail behavior); report histograms + p95/p99/p99.9. **Measure from the request's true arrival time** (schedule the next request on a timer independent of the response) so stalls still generate timed-out samples.

- **Measure real per-hop and tail latency with HDR/exponential histograms, never averages or rules of thumb.** Measure actual inter-service hop latency (network, authZ, DB, `queue_time` vs `processing_time`) via OTel distributed traces and HDR/exponential histograms (`p90`/`p99`/`p99.99`) — never assume static rules of thumb (e.g. `300 ms` per hop) or arithmetic averages. Anchor latency to human-perception thresholds (0–100 ms instant, 100–300 ms perceptible, 300–1,000 ms working, >1,000 ms context switch, >10,000 ms abandonment).
- **Pair isolated synthetic transactions with Real-User Measurement.** Controlled synthetic probes (using dedicated test tenants isolated from production billing/side-effects) detect regressions deterministically; RUM (navigation/resource/user timing) captures real cache state, devices, and wireless weather. Use both.

## How the unified-storage model aligns with these standards

- The unified-storage model (one wide high-cardinality structured event per unit of work, raw, columnar, read-time aggregation) is **aligned with, not in conflict with**, these standards: OTel supplies portable instrumentation and trace context; W3C Trace Context supplies wire propagation; Prometheus supplies the *derived* low-cardinality metric view. All are emission-time or read-time projections of the same structured events.
- **The one hard override:** replace the three-pillars *storage* model (separate stores) with unified columnar storage for developer-owned code — a storage/architecture choice, not a rejection of the OTel/W3C/Prometheus signal formats. Emit OTel/W3C-compatible telemetry into a unified columnar store; still derive Prometheus metrics from the same events.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Parse/emit a `traceparent` < 55 chars. | Malformed IDs trusted downstream; the trace is corrupt. | Restart the trace on a short header. |
| Use default Prometheus buckets for a latency SLO. | The SLO percentile can't be computed exactly from `.005…10` HTTP buckets. | Re-bucket to SLO thresholds. |
| Put a high-cardinality ID in a metric label. | Cardinality explosion; cost and query degradation. | Keep IDs in events/traces; recording rules for low-cardinality aggregates. |
| Load test that waits for each response. | p99 < 1 ms reported during a 50 s stall; true mean ~25 s. | Measure from true arrival time; report histograms + high percentiles. |
| Report arithmetic mean latency. | Multimodal/tail behavior hidden. | Histograms + p95/p99/p99.9. |
| Check only utilization, ignore saturation/errors. | A saturated resource (queue) looks "busy but fine". | USE: utilization + saturation + errors. |
| Emit `Sampling-ID` instead of W3C `traceparent`. | Non-standard propagation; breaks interop. | W3C Trace Context headers. |
| Use `http.status_code` in a new integration. | Deprecated semconv name. | `http.response.status_code` (check current version). |
