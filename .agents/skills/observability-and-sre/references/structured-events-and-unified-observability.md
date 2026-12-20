# Structured Events & Unified Observability — Wide Events, Cardinality, Read-Time Aggregation

Imperative discipline for representing telemetry as one wide, high-cardinality structured event per unit of work in a single store — the foundation the whole skill builds on. Applies to a Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey/Redis backend.

## Core rules

- **Model one flat structured event per unit of work, never three siloed datatypes.** A structured event parses into key-value pairs with no nested fields; a metric, a log line, and a span are all *views* you derive at read time from that one record. The data shape you choose in advance constrains the questions you can ask later.
- **Store raw once; aggregate at read time.** Preserve raw wide events/traces and compute aggregates — including aggregates nobody has defined yet — only when a question is asked. A system that forces you to declare questions in advance will only ever find what you expected to look for.
- **Preserve high cardinality and high dimensionality.** Cardinality is the number of unique values in a field (binary status = 2; UUID = maximum). Dimensionality is the number of independent fields. Each added field creates new combinations with every existing field — that combinatorial compounding is the superpower that finds a specific request later. User IDs, trace IDs, build IDs, session IDs are maximum-cardinality and must be kept, not bucketed.
- **Never pre-aggregate, bucket, or downsample at write time.** Collapsing errors to `5xx`, bucketing names by prefix, or aggregating before disk is a one-way trip: the individual events and their relationships are permanently destroyed and a novel incident cannot be investigated.
- **"Three pillars" (metrics→TSDB, logs→aggregator, traces→tracer) is a legacy infrastructure-era storage model.** It destroys relationships at write time and forces manual correlation. For code you own, use one unified store; reserve three-pillar tooling for third-party/infrastructure components you did not write and cannot change. One source of truth or many — not both.
- **Store in a columnar, high-cardinality event store** (not a relational TSDB and not PostgreSQL-as-metrics). Queries must return in seconds; every field of every event must be queryable at pre-aggregate resolution. Time and service/tenant are the only privileged dimensions.
- **Enforce a uniform cross-service observability contract ("good-citizen" services).** Emit identical JSON log envelopes, correlation fields, and health/telemetry schemas across every service regardless of runtime so downstream pipelines and operators work uniformly.
- **Treat wide logs as production human-computer interaction (HCI) and emit asynchronously.** Strip `DEBUG`/`TRACE` logs in CI/release builds; reserve `ERROR` strictly for actionable failures/bugs (never expected input validation); log state transitions and correlation IDs. Emit structured JSON directly in-app over non-blocking async appenders (`stdout` push shipping) so forwarders never starve CPUs on multi-line regexes and request threads never block on log I/O.
- **Archive raw logs in object storage, not search indexes-as-DB.** Keep hot/columnar telemetry for fast interactive slicing and retain immutable raw/audit logs in cheap object storage with warm/cold retention (`>= 180–365 days`).
- **Guard against OOM and full-disk reentrant logger traps.** Bound in-memory log queues with an explicit drop/shed policy under surges so logging cannot OOM the app, degrade dual-write sinks gracefully without blocking OLTP transactions, and never write logs to a local disk whose full-disk error triggers recursive error logging.
- **Cardinality economics are self-defeating when fragmented.** Paying 10–20 tools means paying 10–20× per request and hemorrhaging the most valuable data (cardinality/context) to cap cost. Sampled, representative raw events beat pre-aggregated metrics for cost *and* fidelity.

## The wide-event field checklist (emit these, audit automatic defaults against them)

- **Service & ownership:** `service.name`, `service.environment`, `service.team`, `service.slack_channel` (keep current via a service catalog).
- **Infrastructure/orchestration:** `instance.id`, `instance.memory_mb`, `instance.cpu_count`, `instance.type`; `container.id`, `container.name`; `k8s.cluster.name`, `k8s.pod.name`; `cloud.availability_zone`, `cloud.region`.
- **Build/deploy provenance (answer "what changed?"):** `service.version`, `service.build.id`, `service.build.git_hash`, `service.build.pull_request_url`, `service.build.diff_url`, `service.build.deployment.at`, `service.build.deployment.user`, `service.build.deployment.trigger`, `service.build.deployment.age_minutes`.
- **Feature flags per request:** `feature_flag.<name>` = true/false — so treatment vs control can be compared during progressive rollout.
- **Component versions:** runtime, framework, datastore, and major library versions (scope a new CVE or resource regression).
- **HTTP context:** `server.address`, `url.path`, `url.scheme`, `url.query`, `http.request.id`, `http.request.method`, `http.request.body_size`, `http.response.status_code`, `http.response.body_size`, relevant headers.
- **User-Agent parsed at emission:** `user_agent.original` + derived `user_agent.device`, `user_agent.OS`, `user_agent.browser`, `user_agent.browser_version`; custom-caller `user_agent.service`/`app` + version.
- **Route patterns, not raw paths:** `http.route` = matched template (`/team/{team_id}/user/{user_id}`); extracted params as `http.route.param.<name>`; response-relevant query params separately.
- **Timings on the main event:** `auth.duration_ms`, `payload_parse.duration_ms`, etc. — groupable with user/region/build without a self-join.
- **Async fan-out rolled up on the initiating event:** `stats.http_requests_count`/`_duration_ms`, `stats.postgres_query_count`/`_duration_ms`, `stats.redis_query_count`/`_duration_ms`, vendor-call counts+durations.
- **Errors with a searchable location:** `error` (bool), `exception.message`, `exception.type`, `exception.stacktrace`, `exception.expected` (benign), `exception.slug` (static unique literal per throw site).
- **User/business context:** `user.id`, `user.type`, `user.auth_method`, `user.team.id`, `user.org.id`, `user.creation_timestamp`, `user.assumed`/`user.assumed_by`.
- **Rate-limit decision:** `ratelimit.limit`, `ratelimit.remaining`, `ratelimit.used`, `ratelimit.reset_at` (+ algorithm params).
- **Cache path & localization:** `cache.session_info`, `cache.feature_flags` (hit/miss/fallback); `localization.language_dir`, `localization.country` (self-associated), `localization.currency`.
- **Uptime:** `uptime_sec` and `uptime_sec_log_10` (log-scaled to expose crash loops).
- **Cached runtime context (diagnostic only):** `metrics.memory_mb`, `metrics.cpu_load`, `metrics.gc_count`, `metrics.gc_pause_time_ms`, `metrics.go_routines_count`, `metrics.event_loop_latency_ms` — poll ~every 10 s, cache on in-flight events. These exist only while traffic flows, so they are NOT a sound time-based P90 and must never drive alerts.
- **Boundary marker:** `main=true` on the single span/event summarizing the request/response/job; filter the inbound error rate on it so outbound child-span status codes don't corrupt the numerator/denominator.

## Derived views and the metric record contract

- **Metric record:** timestamp (rounded to interval start), name, measurement, aggregation type, optional tags. Identity = name + tag set + time interval; counters add, gauges keep last, histograms keep distribution info.
- **Never use an unweighted mean of means across unequal groups.** Three instances reporting 120/230/200 ms average to 183 ms unweighted; with request counts 100/57/98 and totals 12,000/13,110/19,600 ms the true mean is 44,710/255 ≈ 175 ms. Keep counts + sums (or histograms/raw events).
- **P99 and arbitrary regroupings are read-time projections** (`PERCENTILE_DISC(0.99) WITHIN GROUP (ORDER BY duration_ms)` after filtering successful completed events), possible only because the raw event facts were preserved.
- **Span five structural fields:** trace ID, span ID, parent ID (absent on root), start timestamp, duration. Context propagation needs only trace ID + current span ID; the parent ID lives in the child span.

## Security-, privacy-, and audit-aware logging

- **Audit logging is dual-phase and durable.** Emit a `before` event at request start and a correlated `after`/`finally` event at response end joined by one `audit_id`, so an attacker who crashes the process still leaves the request-start half. Place the audit hook AFTER authentication (capture the `subject`) and BEFORE access control (capture denied `401`/`403` probes).
- **Never filter system or privileged service accounts out of audit logs.** Masking service-account activity is how abuse goes unnoticed; automation and delegated actors are first-class audit subjects. When one principal acts on another's behalf, preserve the delegation/`act` chain end-to-end so the full authorizing actor is reconstructable.
- **Give audit logs three explicit missions** — ops debugging, forensics, and business-dispute resolution — and tag security events (`category="security"`). Log the auth *method* at session creation; keep log I/O off the OLTP path.
- **Do not write audit/application logs to local disk; stream them off-host.** Local files break confidentiality (IAM/download), integrity (chain of custody), and availability (repave/disk-full). Normalize to structured JSON inside the service, sign (SHA-256) with `(serviceName, exact SemVer, instanceId)`, and stream over TLS to an append-only central store, correlated by hierarchical trace IDs.
- **Route `audit`, `behavior`, and `error` into physically separate stores/streams — never filter views over one mixed log.** A view bug over a mixed log leaks protected fields; separate stores make the leak structurally impossible. Treat audit logs as PII-confidential and enforce Separation of Duties: operators must not be the only people able to read or purge the audit trail.
- **Declare every log field's disposition in an explicit schema** (`non-sensitive`, `private`, `minute` rounding, `country` geo-bucketing). Default staff to a filtered view of per-session digest-derived pseudonyms plus safe shape hints. Forbid exact-value searches on filtered fields (an exact-value probe would unmask the pseudonym); allow queries only on the displayed pseudonym.
- **Make break-glass unfiltered access ticketed and meta-audited.** Require scoped access, a time window, a separate approver, and an independent recorder logging every read/approval; add a post-investigation note reviewed by the approver, a UI prompt to renounce access early, and `Cache-Control: no-store`. Rotate the raw-field encryption key daily; alert on storage time-to-exhaustion.
- **Make the audit log tamper-evident and truncation-proof.** Ship out-of-band to append-only storage under separate admin control; add log heartbeats + hash-chain/Merkle chaining against silent truncation; choose fail-open vs fail-closed on wrap-around deliberately; beware naive deduplication collapsing distinct events.
- **Model infrastructure/hosting logs as a bidirectional information vector.** CDN/proxy dashboards capture client IPs even when application code omits them; apply minimize/abstract/restrict to infra access logs too.
- **`Record` without `Audit` is not observability maturity.** Logging every PII read with no automated anomaly detection or periodic review leaves unauthorized lookups invisible. Close the loop: record + audit (including out-of-band channels) + report up to accountable owners. Apply minimization, transparency, and proportionality to internal/employee telemetry — monitoring staff creates a secondary at-risk population. Capture kernel/eBPF `execve` and syscall audit trails (`auditd`/Tetragon) rather than trusting shell history (`bash`/`script(1)` are trivially evaded).
- **Never log unchecked or derived strings.** Ban raw input verbatim (second-order XSS in a browser log UI), `toString()` of an evolving data class (silent PII leak), business data inside a technical exception, and raw parser/exception messages in `error` logs. Alert on domain-invariant runtime exceptions instead of burying them in unmonitored logs.
- **Audit runtime feature-toggle changes** (who / what / when) as they happen.
- **Separate support logging from diagnostic logging.** Raise support-facing facts as domain events through a logger port and dispatch them in the controller; test only those. Diagnostic logs are untested implementation detail.
- **Disallow user-chosen resource IDs.** IDs flow unredacted into logs, traces, and dashboards; a user-supplied ID can embed PII and violate scrubbing guarantees. Use server-generated opaque IDs.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Pre-aggregate or bucket telemetry at write time to cut cost. | The bucket is permanent; when an SLO burns there is no way to select violating events and see slow requests came from one region on one canary build with a DNS-timeout error string. | Store raw wide events once, aggregate at read time; use sampling (not pre-aggregation) for volume. |
| Keep metrics/logs/traces in separate silos for in-house code. | A checkout's metrics can't say why or for whom, logs need mental reconstruction, and the trace can't be joined to logs; relationships are recreated by hand and the data is paid for repeatedly. | Unified storage: one wide canonical event per request, relationships intact. |
| Average per-instance averages. | 120/230/200 ms → 183 ms, but true mean is 175 ms once the 100/57/98 request counts are re-applied. | Retain counts + sums; compute the weighted mean/distribution. |
| Parse multi-line logs with regex to recover fields. | One event spans lines; each query pays regex cost over message text. | Emit one machine-parsable structured event with typed fields. |
| Stop at automatic instrumentation defaults. | "Slow" with no route/build/tenant/cache-path/downstream attribution; the fields were never emitted. | Audit defaults against the wide-event checklist and add the missing fields. |
| Include child-span status codes in the error rate. | Outbound subrequest 500s inflate the inbound error rate. | Filter to `main=true`. |
| Alert on traffic-sampled CPU/memory/GC values. | Idle-period behavior is missing and traffic biases the sample; not a sound P90. | Use for diagnostic heatmaps only; alert on continuous metrics. |
| Interpolate variable data into `exception.slug`. | Unusable cardinality; failures can't be searched to a code location. | Static unique literal per throw site; query `error=true AND slug IS NULL` for gaps. |

## Exact formulas and anchors

- **Dimensionality combinations:** n fields → n(n−1)/2 pairwise, 2^n − 1 total. 4 → 6/15; 8 → 28/255; 30 → 435/1.1 billion. Adding the 30th attribute to a 29-field event adds as much value as the preceding 29 combined.
- **Weighted mean:** `Σ(total_ms) / Σ(count)`; worked 44,710 / 255 ≈ 175 ms.
- **Read-time P99 (SQL):** `PERCENTILE_DISC(0.99) WITHIN GROUP (ORDER BY duration_ms)` over good, completed events, grouped `date_trunc('minute', timestamp)`.
- **Unified store freshness contract:** queries in seconds, data queryable within seconds of receipt, every field at pre-aggregate resolution, only time/service privileged.
