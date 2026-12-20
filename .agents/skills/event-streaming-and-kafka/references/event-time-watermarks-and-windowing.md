# Event Time, Watermarks, Triggers & Advanced Windowing

## 1. Time Domains & Skew Physics
- **Event time ($E$):** Timestamp when an event actually occurred at the source (mobile device, vehicle, payment, user action).
- **Processing time ($P$):** Wall-clock timestamp when the pipeline observes the event.
- **Lag / Skew Equivalence:** At any point on the `(E, P)` plane, processing-time lag (vertical distance from `P = E`) and event-time skew (horizontal distance from `P = E`) are identical legs of the same right triangle. Because network congestion, partitions, shared CPU, key skew, and offline mobile devices (tunnels, airplane mode) make `P - E` vary arbitrarily over time:
  - **Event-time windowing** is order-agnostic in the limit — mandatory whenever *when events occurred* affects correctness (trip summaries, shift analytics, billing, anomaly detection).
  - **Processing-time windowing** (including tuple-count windows) is sensitive to observation order — valid **only** when analyzing ingress/system dynamics as observed (e.g., API QPS outage detection).
  - **Approximation sketches** (approximate Top-N, streaming k-means, time-decayed counters): provable error bounds assuming in-order arrival silently break under unordered, skewed event-time streams.

## 2. Four Orthogonal Axes of Stream Processing
Decompose every stateful streaming pipeline across four independent decisions:
1. **What** is computed -> *Transformations* (element-wise maps, filters, incremental sums/histograms).
2. **Where** in event time -> *Windowing* (**tumbling/fixed** non-overlapping, **hopping** fixed-size/fixed-step overlapping [distinct from event-driven **sliding** windows], **sessions**, custom, or global).
3. **When** in processing time outputs materialize -> *Triggers + Watermarks* (each materialized emission for a window is a **pane**; a **watermark** is a monotonic event-time progress cursor $W(t)$, whereas post-watermark window retention is **`allowedLateness` / grace**).
4. **How** multiple panes for the same window relate -> *Accumulation mode* (discarding, accumulating, accumulating & retracting).

## 3. Watermarks: Definition, Creation & Propagation
- **Formal Definition:** A **watermark** is a monotonically increasing timestamp of the oldest uncompleted work (`F(P) -> E`), asserting no further on-time records `< E` remain.
- **Two Properties:**
  1. **Completeness:** Passing window end signals safe emission and enables reasoning about **absence of data** (outer-join timeouts, anomalous dip detection, missing-heartbeat/offline detection).
  2. **Visibility:** Even a **single stuck/poisoned key** freezes the watermark and pinpoints the exact offending record — throughput/rate metrics completely miss single-key stalls.

### Source Watermark Taxonomy
| Watermark Type | How Constructed | Late Data? | Use When |
|---|---|---|---|
| **Perfect (Ingress Time)** | Overwrite event time with arrival time (`P = E`) | Zero | Processing-time monitoring only (destroys original event time!) |
| **Perfect (Known Ordered Partitions)** | `min(oldest unread event_time)` across a known set of monotonically ordered partitions/logs | Zero | Server-timestamped partitioned logs (e.g., Kafka partitions with monotonic per-partition event times) |
| **Heuristic** | Partition growth rates, bounded reorder bands, or dual-subscription backlog inspection | Yes (must handle late firings) | Unordered brokers, dynamic unknown log sets, or mobile clients going offline arbitrarily |
| **Percentile ($p$-th)** | $p$-th percentile of in-flight event-time distribution instead of 100th-percentile minimum | Explicit tail drops | Latency-critical pipelines (abuse/fraud alerts) willing to drop extreme stragglers |

- **All-or-Nothing Snapshot Completeness Gates (Replacing Naive Arrival Gaps):** Never declare a daily/periodic batch ingestion snapshot "complete" based on a naive fixed arrival-timestamp gap (e.g., 1 minute with no new rows). Enforce all-or-nothing completeness using **four combined signals**: (1) **event-time low watermark** past the cutoff, (2) **Kafka partition end-offset continuity** (zero missing producer offset/sequence gaps), (3) **explicit producer heartbeat / end-of-epoch markers**, and (4) **statistical volume/anomaly gates** before promoting the snapshot.
- **Unordered Broker Dual-Subscription Heuristic:** When a broker does not guarantee per-partition ordering (e.g., managed Pub/Sub) but exposes oldest-unacknowledged publish time (`pt`): run a cheap **tracking subscription** alongside the **base** processing subscription, persist `(pt, et)` in compact sparse histograms, and compute `min(et)` over all messages newer than `min(base_oldest_unacked_pt, now - estimation_band)` (e.g., `estimation_band >= 10s`). Advance near real-time after an idle timeout (e.g., `2 min` with empty backlog) so sparse streams do not stall indefinitely.
- **Idle-Partition Stalling:** Because `stageInputWM = min(all upstream partition outputWMs)`, one quiet shard freezes every downstream window unless the engine configures an explicit idle-source timeout (e.g., Flink `withIdleness`) to temporarily exclude idle partitions from the `min`.

### Propagation, Leases & Output Timestamps
- **Propagation Law:** Once created at sources, engines propagate watermarks **perfectly** through downstream stages:
  - `inputWM(stage) = min(outputWMs of all upstream shards/stages)`.
  - `outputWM(stage) = min(inputWM(stage), oldest non-late active event_time across input buffers, state components, and output buffers)`.
  - `stageEventTimeLag = inputWM - outputWM` (e.g., a 10s window adds >= 10s lag).
- **Distributed Aggregation Safety:**
  1. Treat any unreported shard/key-range as **unknown** — NEVER advance the aggregate watermark until every active range reports.
  2. Enforce strict **monotonicity** — late records must never pull a watermark backward.
  3. **Fencing lease check:** Admit a worker's watermark update ONLY if that worker still holds the valid lease on its key range's persistent state (prevents paused/zombie workers from prematurely advancing watermarks past newly reassigned keys).
- **In-Band vs. Out-of-Band Propagation:**
  - *In-band punctuation* (Flink): low propagation latency, no central SPoF, naturally scalable; harder for global fleet visibility and idle-source heuristics.
  - *Out-of-band central/sharded aggregator*: single source of truth for monitoring, backpressure throttling, and global source heuristics; requires sharding and lease fencing.
- **Output Timestamps:** Valid output timestamps for a window span `[earliest_non_late_element_ts, +inf)`.
  - **NEVER use `window.start`:** the first element may occur after `window.start`, so the watermark was never held at `window.start` (violates monotonicity).
  - Default to **`END_OF_WINDOW`** for smoothest watermark progression and representative window bounds. Using `EARLIEST` element timestamp holds back downstream watermarks until window close AND shifts which downstream bucket a re-windowed result lands in.
  - **Overlapping Sliding-Window Holdback Fix:** Chaining overlapping sliding windows with `EARLIEST` output timestamps causes upstream windows `N+1` and `N+2` to hold back stage 2's watermark past window `N`, stalling all 3 until they burst out together. Enforce `outputTs(window N+1) > end(window N)`.

## 4. Dual-Domain Lag Diagnostics & Pipeline Completeness SLIs
Never diagnose pipeline health with throughput rate or event-time watermark alone:
- **Event-time watermark lag** (`now - eventTimeWM`): measures total data delay (skew + buffering + system delay).
- **Processing-time watermark lag / System Lag** (`now - oldestUncompletedOperationProcessingTime`): tracks stuck RPCs, slow I/O, or failing retries.
- **Operational Bucket Assignment & Timeliness / Skewness / Completeness Separation:** For operational ingestion/accounting buckets where closed buckets cannot silently mutate post-close, assign immutable storage/SLA buckets by **server-received timestamp** (distinct from **event-time** business windows) so late client arrivals do not rewrite closed buckets. Track three independent SLIs: **timeliness** (bucket close latency), **skewness** (late arrivals falling outside closed buckets), and **completeness** (fraction of expected events captured), and audit **published-vs-delivered counts daily**.

| Event-Time Lag | Processing-Time Lag | Diagnosis & Action |
|---|---|---|
| Rising | **Rising** | **System stuck** (failing I/O, network partition, crash/retry loop) -> page operator, inspect oldest in-flight key/buffer. |
| Rising | **Flat / Small** | **Healthy buffering or historical backlog** (e.g., waiting for window end or draining replay) -> do NOT false-page as stuck I/O. |
| Flat | Flat | Healthy steady state. |

## 5. Triggers, Allowed Lateness & Accumulation Modes
### Trigger Composition
- **Repeated update triggers:** Per-record (`AfterCount(1)`, chatty), **Aligned delay** (microbatching — causes $N$-key synchronized load spikes), **Unaligned delay** (per-window/key phase-shifted delay — smooths load evenly at identical average latency).
- **Completeness triggers (`AfterWatermark`):** Single authoritative firing on watermark pass; suffers from two intrinsic failure modes: **too slow** (one straggler delays all windows) and **too fast** (heuristic watermark misses late events).
- **Compound Early / On-Time / Late Trigger (Production Default for Heuristic Sources):**
  1. `0+` **Early** speculative panes (periodic unaligned delay) -> solves "too slow" for live dashboards.
  2. `1` **On-Time** pane at watermark pass -> authoritative signal for missing-data logic (outer joins, dip alerts).
  3. `0+` **Late** correction panes (`AfterCount(1)` or short delay) -> solves "too fast" for correctness.
- **Trigger Asynchronicity:** Triggers guarantee *at-least* semantics (`AfterWatermark`, `AfterCount(N)`), never exact boundary firing — never write logic assuming firing occurs at exact `watermark == windowEnd`.
- **Stateful Aggregator Completeness Policies:** When building custom correlation/batching aggregators, choose completeness closure explicitly — **Wait-for-All** (bounded by watermark/deadline), **Watermark-Timeout** (emit partial on expiry), or **Override/First-Best** — and route post-expiry stragglers to **late-arrival tombstones / audit logs** rather than silently mutating closed outputs.

### Allowed Lateness (Event-Time Garbage Collection)
- Bound window state lifetime with **`allowedLateness`** / explicit grace period evaluated against the **event-time low watermark** (`drop if watermark > windowEnd + allowedLateness`). Standardize all stream timestamps to **UTC** across the entire pipeline (carry original timezone separately if needed). In Kafka Streams 3.0+, always use explicit grace constructors (`TimeWindows.ofSizeAndGrace(...)` / `ofSizeWithNoGrace(...)` and `JoinWindows.ofTimeDifferenceAndGrace(...)` / `ofTimeDifferenceWithNoGrace(...)`) rather than legacy defaults that silently retain windows for 24h and bloat RocksDB.
- **Low Watermark vs. High Watermark:**
  - *Low watermark* (oldest unprocessed event time): adapts safely to arbitrary spikes in event-time skew.
  - *High watermark* (`maxEventTime - fixedThreshold`): silently discards valid data whenever real skew spikes or a single device sends a future-skewed timestamp.
- **NEVER use processing-time TTLs** to expire event-time windows — worker crashes or stalls advance processing time while the pipeline makes zero progress, silently discarding valid late records.
- Perfect watermarks use `allowedLateness = 0`. Global windows without finite lateness are safe ONLY over a strictly bounded, small keyspace.

### Accumulation Modes
| Mode | Stored State on Fire | Emitted Payload | Safe Downstream Use | Danger |
|---|---|---|---|---|
| **Discarding (Delta)** | Cleared | Independent delta since last pane | Downstream aggregates/sums deltas | Final pane alone is incomplete |
| **Accumulating (Value)** | Retained | Full cumulative value for `(key, window)` | Idempotent overwrite in KV store keyed by `(key, window)` | **Overcounts** in multi-stage groupings; leaves ghost rows on merged sessions |
| **Accumulating & Retracting** | Retained + prior panes | New value **plus** explicit `undo`/`-prev` retractions | **Mandatory** for multi-stage groupings & merging/shrinking windows | Highest state & network cost |

## 6. Session Windows & Custom Windowing
- **Processing-Time Emulation Pitfalls:** Emulating processing-time windows via global-window triggers + discarding mode causes multi-stage records to drift across adjacent windows ($N \pm 1$); overwriting event time with ingress time keeps stages aligned via watermarks but permanently erases true occurrence times.
- **Event-Time Sessions:** Assign each element to a proto-session `[event_time, event_time + gapDuration)` and merge overlapping intervals at grouping time (sort + union). Late bridging events merge previously emitted sub-sessions -> requires **accumulating & retracting** mode.
- **Three High-Value Custom Windowing Patterns:**
  1. **Unaligned Fixed Windows:** Phase-shift per key (`perKeyShift = hash(key) % size`) so $N$ keys close evenly over time instead of creating `:00` thundering herds (trade-off: no cross-key aligned comparison).
  2. **Per-Key / Per-Element Fixed Windows:** Read window duration from element/tenant metadata inside `assignWindows` rather than forking $K$ separate pipelines.
  3. **Bounded Sessions:** Cap merged session duration (`maxSize - gapDuration`) or element count inside `mergeWindows` -> blocks infinite-session bot/runaway-sensor DoS and bounds emission latency while preserving `O(1)` incremental combining (`CombineFn`).

## 7. Failure Traces
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Window mobile GPS/billing telemetry by **processing time** | Phone offline in tunnel 20 min uploads burst on reconnect -> past events land in current window, fabricating fake spike now and fake drop 20 min ago; reordering shifts totals completely. | Window by **event time** with low watermark + early/on-time/late refinement; use processing-time windows only for infra QPS. |
| Emit outer joins or missing-data alerts after fixed **30s wall-clock delay** | Network lag spikes to 90s -> skew exceeds 30s -> flood of false dip alerts and premature `NULL` partial joins. | Gate absence-of-data logic on an **event-time low watermark** (with explicit idle-source timeout). |
| Expire window state with **processing-time TTL** or **high watermark** | Worker crash stalls pipeline 10 min (processing-time TTL deletes active windows) OR one future-skewed device clock advances high watermark past legitimate records -> silent data loss. | Use **event-time low watermark** + event-time `allowedLateness`; clamp/reject absurd future client timestamps at ingress. |
| Use **aligned fixed windows** across 1M keys with watermark trigger | All 1M windows close at `:00` simultaneously -> CPU/DB/fan-out thundering herd requiring 5–10x peak provisioning. | Use **unaligned phase-shifted fixed windows** (`hash(key) % size`) and **unaligned delay triggers** unless cross-key alignment is required. |
| Use **accumulating mode without retractions** for multi-stage groupings or sessions | Stage 1 emits `3` then `12` -> Stage 2 sums to `15` (silent overcount); late bridging event merges sessions `5` & `22` into `36`, leaving ghost sessions in KV sink. | Enable **accumulating & retracting** (`undo`/`redo`) for multi-stage groupings and merging windows. |
| Run **unbounded sessions** on mobile/public streams | Runaway sensor or bot sends 1 event every `gap - 1s` forever -> session never closes, unbounded state growth, OOM/DoS. | Enforce **bounded sessions** (max duration and/or element count) inside window merge logic. |
