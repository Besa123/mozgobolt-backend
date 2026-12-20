# Datastore Reliability, Operational Visibility & Backup/Recovery

Imperative discipline for keeping a stateful datastore observable, recoverable, and inside its reliability targets on a Kotlin/JVM, Ktor, Exposed, PostgreSQL 18, Valkey/Redis backend. Recovery is the objective; backups, replication, and WAL archiving are only means. Judge every datastore decision by whether it can meet a defined, measured recovery target — not by whether "a backup job exists".

## RPO and RTO — the two numbers every datastore must have

- **RPO (Recovery Point Objective) = maximum acceptable data loss**, measured in time: how far back in time (how much recent committed work) the business can afford to lose. It bounds the backup + write-ahead-log/replication cadence, not just the backup schedule.
- **RTO (Recovery Time Objective) = maximum acceptable time to restore**, measured in time: the longest duration recovery may take before the service/data must be usable again. It bounds restore/failover speed, not just "eventually".
- **Derive them from service-level targets, never assume them.** Durability SLO → backup + log-replication cadence → RPO. Availability SLO → restore/failover speed → RTO. A backup/log strategy that cannot meet the RPO, or a restore path that cannot meet the RTO, is not acceptable regardless of how it is labelled.
- **Do not confuse the two.** Replication can satisfy a near-zero RPO and still fail the RTO if promotion is manual; a fast physical restore can satisfy the RTO and still lose the last N minutes (RPO) if logs live only on the failed node.

## Backup and WAL freshness gauges (monitor the RPO continuously)

Expose these as gauges with alert thresholds tied to the declared RPO — never "backup ran" as a boolean:

- **Last successful backup age** (`now − last_successful_full/incremental`) — must stay well below the RPO window; alert on failure, not only on staleness.
- **WAL/redo archive lag** — time since the oldest un-archived WAL segment was written; bounds the maximum data that is lost if the primary dies before the next backup.
- **Replication lag vs RPO** — for async/semi-sync replicas, the leader→follower apply lag is the floor on RPO at failover. Measure with heartbeat rows observed on both sides, not with local wall-clock timestamps (clocks disagree across hosts).
- **Latest automated replica rebuild from backup** — a restore is not proven until a replica was rebuilt from the artifact and rejoined the stream.
- **Restore-validation age** — time since the latest restore was proven good (see below); a long gap means backups can have silently broken.

## Restore validation — prove recovery, tiered by cost

- **A starting database is not a restored database.** A green `SELECT 1` hides missing or corrupted rows. Validate in two passes, cheap first: metadata/schema checksums and object definitions, then successful database start and replication-thread connection; slow second: data checksums over immutable/insert-only subsets, table row counts, and the latest auto-increment/sequence ID.
- **Restore continually, not monthly or quarterly.** Fold recovery into daily builds, test environments, or scheduled node replacement; otherwise continuously restore the latest backup and validate it. Occasional testing leaves a window in which backups can silently stop working.
- **Instrument every recovery for time, size, and pressure.** Capture per-component and end-to-end time (uncompress, copy, log apply, validation), compressed and uncompressed backup size, and throughput/load placed on storage. These feed RTO calibration and expose capacity threats before recovery becomes unviable.
- **Exercise the rollback path on every deploy.** For schema/data changes, run apply → quick tests → rollback → quick tests → reapply → quick tests, and treat a missing or untested rollback as a release blocker. A rollback that was never re-applied is unproven.

- **Rebuild non-production from replicated event logs, not mutated DB copies, and use event-sourced logs for time-travel debugging.** Routinely regenerate UAT/staging by replaying the immutable command/event log, so rebuild/rollback tooling stays continuously battle-tested — operators rightly distrust recovery scripts they rarely run. Immutable, strongly consistent event-sourced audit logs also eliminate "distributed murder mystery" forensics by preserving exact inbound inputs and enabling retroactive time-travel replay to the exact failure state.

## Datastore operational-visibility SLIs

Start from the four critical-path signals, then drill into datastore subsystems — never start from "is the host up?":

- **Latency** (how long client calls take), **Availability** (how many calls error), **Call Rates** (how often calls arrive), **Utilization** (USE method on the critical resource). These are the SLO-critical path; everything else is diagnosis.
- **Sample at the resolution of the risk.** Anything that can move an SLO within 1–10 s (connection queues, flush/checkpoint, lock waits) at ≤1 s; slow signals (disk space, availability) at ≥1 m. Keep a small, standardized set of resolutions.
- **Store by role, not by hostname/IP.** In an ephemeral estate a master switch must not fork or erase history. Aggregate short-lived instances into the service and use service discovery to keep the role label.
- **Keep raw values, not only derived means.** Retain raw success/error and latency samples so distributions and other windows can be recomputed; means hide the tail.
- **Datastore subsystem coverage:**
  - *Connection layer* — configured cap vs actual, connection states, queue length and wait timeouts, kernel file/process limits, thread-pool utilization, network throughput. Interpret utilization, saturation, and errors together.
  - *Internal* — throughput by read/write/other; flush/checkpoint/compaction progress (dirty buffers, checkpoint age, pending compaction, tracked dirty bytes); cache utilization/churn/hit ratio; lock-wait time, deadlocks, rollbacks, semaphore/mutex waits; JVM GC/heap where applicable.
  - *Replication* — three unhealthy states, each observed separately: **lag** (apply is behind), **broken** (threads erroring / stream stopped), **drift** (copies silently diverge). Detect drift with range checksums over immutable data, or post-transaction hashes carried through the stream for mutable data.
  - *Objects* — storage per object/key/index, growth rate, time-to-limit, cardinality, and shard distribution (hot spots).
  - *Queries* — capture rich fields (rows read/written, execution/wait time, plan, indexes used) under load control (wire capture, less-loaded replica, fixed windows, or slow-only), never unrestricted on a busy primary.
- **An aliveness heartbeat is not health.** Latency can double, a fraction of requests can fail, the store can be read-only-but-readable, replicas can lag, RAID can degrade, and a single hot row can stall — all while "up" is true. Build the health library from real failure modes, not a guessed checklist.

## Risk-based alerting (reserve the page for SLO danger)

- **Score risk as likelihood × consequence** and work unacceptable/high risks first; include the rare-but-catastrophic (full datacenter, data loss, privacy breach) even though they are unlikely.
- **Alert only on imminent SLO danger.** Route non-imminent work to tickets, context to notifications, suitable actions to automation, and patterns to dashboards. Page on budget burn rate, never on raw threshold symptoms; pager fatigue destroys the signal.
- **Minimum data-safety monitors:** three live copies up; replication threads running and lag bounded; latest backup succeeded; latest automated replica rebuild succeeded. Mission-critical data needs ≥3 live copies (primary + ≥2 secondaries, or replication factor 3); n+1 is acceptable only when loss is affordable or data is reconstructable from an immutable log.
- **Treat human error as a symptom, not a root cause.** Find the process/environment defect (fragile tooling, missing checks, sleep-deprived handoff) that made the error likely and fix that.

## Failure-trace table

| Temptation / anti-pattern | Exact failure trace | Sound fix |
|---|---|---|
| Treat "we have backups" as proof of recoverability. | Artifacts are unusable, incompatible, or cannot satisfy the actual scenario; detected only during a real disaster. | Prove with continuous/tiered restore validation; answer scenario-specific, never a bare yes. |
| Treat replication or RAID as backup. | A destructive DML, app bug, or corruption is copied through replication; mirror/parity preserves the bad state. | Keep independent full/incremental physical + logical/object recovery; replication is movement, RAID is redundancy. |
| Keep transaction logs only on node-local storage after a full backup. | Losing the node discards every transaction since the last backup; the RPO is silently violated. | Replicate/archive WAL to independent storage; derive cadence from the durability SLO. |
| Test restores monthly or quarterly. | Backups silently stop working for months; detection arrives only when recovery is urgent. | Restore continually, or fold recovery into daily builds/test/node replacement; test offsite tiers occasionally. |
| Take a "consistent" full backup from an async replica. | The replica may lag or be incomplete; the artifact is not a trustworthy point-in-time copy. | Use a primary with lock/shutdown snapshot when possible; else account for replica divergence explicitly. |
| Sample SLO-critical metrics at one-minute granularity. | Spikes between samples disappear; the alert fires minutes after the threshold was crossed. | Sample SLO-related metrics at ≤1 s; choose resolution from whether it can move an SLO in 1–10 s. |
| Store metrics by hostname/IP in an ephemeral estate. | A master switch creates a new identity; history fragments or vanishes across failover. | Store by role/service label; aggregate short-lived instances via service discovery. |
| Page humans on raw thresholds or every non-imminent trend. | False positives and trend warnings create pager fatigue; responders learn to ignore pages. | Page only on imminent SLO danger / burn rate; ticket the rest; tune thresholds. |
| Treat "service is alive" as health. | Latency, partial errors, read-only state, lag, degraded RAID, and hot rows all hide behind a green heartbeat. | Observe latency/error/throughput/utilization + replication/checkpoint/lock/query subsystems. |
| Judge Linux memory by the Free Memory gauge. | Page cache makes memory look exhausted; the gauge misleads and masks the real saturation. | Understand page cache; use swap/pagescan signals and the USE method by same-role pool. |
| Ignore replication lag, broken threads, or drift. | Stale reads are served, failover loses data, broken streams go unnoticed, drift makes replicas dangerous. | Monitor lag/broken/drift separately; detect drift with rolling/sampled checksums or stream hashes. |
| Turn on unrestricted query logging on a busy primary. | The query firehose consumes CPU/I/O and causes its own latency/availability outage. | Wire capture, sampled less-loaded replica, fixed windows, or slow-only capture. |
| Compare replica lag using local wall-clock timestamps. | Skewed/unsynchronized clocks distort the lag conclusion. | Use heartbeat rows observed on both sides; treat local time as relative evidence only. |
| Blame the operator and stop there. | The same fragile process will recur; the real defect is unaddressed. | Fix the process/environment defect and its contributing factors, not the person. |

## Exact anchors

- **Risk score:** `risk = likelihood × consequence`; likelihood bands ≈ almost certain >50%, likely 26–50%, possible 11–25%, unlikely 5–10%, rare <5% over the SLO window. Severe = whole service degraded/unavailable beyond the latency threshold for ≥10 min for ≥5% of users, or data corruption/exposure.
- **Three live copies:** primary + ≥2 secondaries (or replication factor 3) for data that matters; n+1 only when loss is affordable or reconstructable from immutable logs.
- **Backup/WAL gauges to alert on:** last-successful-backup age vs RPO; WAL archive lag; replica apply lag vs RPO; restore-validation age; latest automated replica rebuild.
- **Restore validation order:** metadata/schema checksums + start + replication connect (fast) → data checksums + row counts + latest sequence/ID (slow).
- **Recovery telemetry to capture:** per-component time (uncompress, copy, log apply, validation), compressed/uncompressed size, storage throughput/pressure.
- **Sampling:** SLO-affecting metrics ≤1 s; slow signals (disk, availability) ≥1 m; fewer than five distinct resolutions.
