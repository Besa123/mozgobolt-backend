# Segment 5 — Outboxes, Multi-Device Sync & Background Workers (Audit + Plan)

Audit date: 2026-12-17. Scope: `user_email_outbox`, `sync_hint_outbox`,
`vehicle_location_history_outbox`, `feature/sync/**`, `VehicleAssignmentStaleSessionReaper`,
retention purgers, and `core/resilience/**`. Reference reading was fanned out to two read-only
researchers (all 7 `distributed-correctness` references, all 6
`event-streaming-and-kafka` files, and the 3 relevant `postgres-internals-and-ops` references);
every file was opened, none skimmed. Kafka broker-specific gates are N/A — this deployment has no
Kafka; only the transferable delivery/outbox invariants are applied.

No schema change is required for this segment: every fix below fits the existing pre-launch
`V1` schema and its constraints/indexes.

## 1. Protected invariants

**Safety (must hold under crashes, retries, pauses and multiple instances):**

- S1 — A domain mutation, its `sync_events` row, and its `sync_hint_outbox` rows commit or roll
  back in one PostgreSQL transaction; no network call runs inside that transaction.
- S2 — Outbox claims are exclusive for the life of a claim: claim and lease update are one
  transaction using `FOR UPDATE SKIP LOCKED`, and every completion/retry/fail transition is a
  conditional write keyed by the claim's unique `lease_token` (plus `failed_at IS NULL`) whose
  affected-row count must be `1`.
- S3 — Lease deadlines are compared only with PostgreSQL's authoritative time
  (`clock_timestamp()` inside the transaction). A worker after a GC/process pause cannot complete
  a lease that another worker has reclaimed: the token differs and zero rows update. Elapsed
  local waits use coroutine `delay` / `TimeSource.Monotonic`, never wall-clock arithmetic.
- S4 — Vertex-to-vertex history staging (`vehicle_location_history_outbox`) is claimed, copied to
  `vehicle_locations`, and deleted in one transaction, so a crash leaves the point available and
  row locks disappear with the transaction.
- S5 — A per-user transaction-scoped advisory lock is held through commit, so sync event IDs for
  one user are allocated in commit order. A late-committing transaction can never be skipped by a
  cursor that already observed a higher ID for that user.
- S6 — Sync pull is authoritative and user-scoped (`WHERE user_id = ? AND id > cursor`); hints
  (PostgreSQL `NOTIFY`, SSE `changed`, FCM, PubNub) are volatile accelerators only. Losing every
  hint delays, never loses, a sync change.
- S7 — Terminal outbox rows never become claimable again; quarantined history points are excluded
  from both claim and lag computations; retention deletes only expired/completed state.

**Liveness (conditional on recovery and fairness):**

- L1 — Every pending outbox row (unless quarantined or expired) is eventually claimed: expired
  leases are reclaimable via the comparable eligibility predicate, retries are re-scheduled from
  DB time, and the background poll loop survives transient failures.
- L2 — The stale-session reaper drains all stale assignments (not just one page per 15-minute
  tick) and never lets one locked row stall another worker's batch.
- L3 — Retries are bounded per layer, full-jitter exponential, and owned by exactly one layer for
  each external effect so an outage cannot multiply attempts across nested retry loops.

## 2. Reference-by-reference coverage matrix

Legend: PASS = code already satisfies the transferable gate (evidence below); GAP = concrete
finding, fixed in this segment; N/A = broker-specific, not applicable to this PostgreSQL design.

| Skill / reference | Key invariant / gate applied | Status | Codebase evidence | Fix / rationale |
|---|---|---|---|---|
| `distributed-correctness` SKILL.md | DB truth; hints are volatile; claims fenced at the storage server | PASS | `SyncHintOutboxRepositoryI.kt:80-207`, `UserEmailOutboxRepositoryI.kt:79-243`, `SyncRepositoryI.kt:70-105` | Existing conditional token writes verified by real-DB tests (see §4) |
| `distributed-correctness/formal-correctness.md` | State-transition closure; every stuck state recoverable; no terminal resurrection | PASS | outbox states: `failed_at IS NULL` in claim predicates; history quarantine excluded in `VehicleLocationHistoryOutboxRepositoryI.kt:88-89,175-193` | No change needed |
| `distributed-correctness/transactions-and-isolation.md` | Mutation + sync event + outbox in one ACID transaction; `FOR UPDATE SKIP LOCKED`; no network in tx | PASS | `SyncServiceI.kt:46-80`, `VehicleLocationHistoryOutboxWorker.kt:141-168`, claim predicates; `UserEmailOutboxRepositoryI.kt:79-157` | Existing transactional outbox pattern confirmed |
| `distributed-correctness/clocks-pauses-and-fencing.md` | Authoritative DB clock for leases; monotonic local timers; fresh fence per acquisition; atomic rejection of stale owner | PASS (with S5.1/S5.2 changes) | `SyncHintOutboxWorker.kt:95-106,155-207`; `UserEmailOutboxRepositoryI.kt:159-243`; `PostgresDatabaseClock.kt:12-15`; `VehicleLocationHistoryOutboxWorker.kt:142,290` | `lease_token` is a fresh UUID per claim, checked atomically with DB time — equivalent fencing to a monotonic epoch; no wall-clock lease code found |
| `distributed-correctness/retries-idempotency-and-failures.md` | One retry layer, bounded, classified, capped exponential + jitter; timeouts are not proof of non-execution; at-least-once external effects | **GAP → S5.1** | `EmailResilienceProfile.kt:29-35` (3 inner attempts) wrapped by `UserEmailOutboxWorker.kt:121-151` (unbounded inner claim retries until expiry); `PushResilienceProfile.kt:32-38` (3 attempts) × `SyncHintOutboxWorker.kt:153-169` (8 outer attempts); linear backoff at `UserEmailOutboxWorker.kt:208-211`, `SyncHintOutboxWorker.kt:215-218`, `VehicleLocationHistoryOutboxWorker.kt:251-254` | S5.1: outbox is the single retry owner for email and outbox-originated push; full-jitter backoff shared by all three workers; permanent classification retained; outer email worker gains an explicit attempt cap |
| `distributed-correctness/replication-consistency-and-caching.md` | Read-your-writes; no cursor skips a late commit; monotonic cursor | PASS | `SyncRepositoryI.kt:70-84` (xact advisory lock held to commit), `SyncRoutes.kt:233-264` (strict cursor parsing), `SyncPage.kt`; tests `SyncServiceTest.kt:191-246,247-305,451-489` | Confirmed: lock serializes per user through commit so ID order == commit order |
| `distributed-correctness/messaging-streams-and-evolution.md` | Outbox written with business tx; durable polling survives missed NOTIFY; reconnect boundary; terminal events not dropped | PASS | `PostgresNotifyListener.kt:86-127` + 5 s outbox poll (`SyncHintOutboxWorker.kt:59-79`); `InMemorySyncEventHub` keeps newest hint (DROP_OLDEST on 1-slot shared flow) and SSE is documented advisory; `SyncRoutes.kt:93-132` | Missed NOTIFY/SSE only delays pull; cursor pull is authoritative (`API-4` handoff) |
| `distributed-correctness/security-at-distributed-boundaries.md` | Cursor is not authorization; user-scoped pull/subscription; bounded SSE/revocation | PASS | `SyncRepositoryI.kt:95` user filter; `SyncRoutes.kt:94-131` token/session validation; `SyncServiceTest.kt:339-392` cross-user test | No change needed |
| `event-streaming-and-kafka` SKILL.md | Define determinism boundary, at-least-once, no exactly-once claim | PASS | Frozen payload columns in each outbox table; transport payload built from stored row; mark only after send | Documented at-least-once (see `docs/network-and-realtime-ops-checklist.md`) |
| `event-time-watermarks-and-windowing.md` | Separate business event time from processing/lease wall clock; late-data policy | PASS | `recorded_at`/`received_at` stored separately (`VehicleLocationHistoryOutboxTable.kt:28-30`); stale cutoff uses DB time; in-memory 5-min lease in DB clock | History worker uses processing-time `next_attempt_at`; event-time lag is measured, not used for lease decisions |
| `streams-tables-state-and-joins.md` | Single writer, stable key, no snapshot-as-changelog | PASS | `sync_events` append log with per-user lock; all entity mutations go through `SyncService.recordChange`/`recordChanges` | Verified by grep across `feature/**/service` — no bypass found |
| `delivery-consistency-and-side-effects.md` | Determinism boundary before external I/O; duplicate possibility on timeout; frozen payload/key | PASS | `UserEmailOutboxRepositoryI.kt:49-64` encrypts token at enqueue; `UserEmailOutboxWorker.kt:102-143` uses persisted ciphertext; history point payload is immutable | At-least-once duplicates are accepted for advisory hints; email duplicates are bounded by token validity and single-claim token |
| `event-driven-logs-schemas-and-views.md` | Append-only change facts; poison quarantine; rollout tolerance | PASS | `sync_events` never rewritten; `failed_at` + `last_failure_type` quarantine columns; unknown enum names preserved (`SyncServiceTest.kt:62-90`) | No change needed |
| `kafka-clients-rebalancing-and-admin.md` | Acknowledge only after success; never skip failed item; ownership loss leaves no stale commit | PASS | `SyncHintOutboxRepositoryI.kt:155-207`, `UserEmailOutboxRepositoryI.kt:183-235`; `markDelivered` after successful send (`UserEmailOutboxWorker.kt:129-143`) | Confirmed: conditional token updates mean stale owner affects zero rows |
| `kafka-internals-connect-mirroring-and-ops.md` | DLQ/quarantine, bounded retries, independent observability | **PARTIAL → S5.1/S5.4** | history: `failed_at`, `recordHistoryOutboxPointsFailed` (`VehicleTrackingMetrics.kt`), no lease metrics for email/sync-hint; terminal logs only (`SyncHintOutboxWorker.kt:197-213`) | S5.1 adds bounded attempt cap + quarantine path for email; S5.4 records the ops observation checklist (alert on `last_failure_type`/failed rows and oldest pending lag); no Kafka DLQ introduced |
| `postgres-internals-and-ops/locks-and-concurrency-primitives.md` | Row-lock claims; lease is protocol state; notify is commit-only and lossy; SKIP LOCKED | **GAP → S5.2** | outboxes: correct `SKIP_LOCKED` (`SyncHintOutboxRepositoryI.kt:111-116`, `UserEmailOutboxRepositoryI.kt:103-108`, `VehicleLocationHistoryOutboxRepositoryI.kt:94-98`); reaper uses blocking `forUpdate()` (`VehicleAssignmentRepositoryI.kt:104-122`) | S5.2: reaper switches to `FOR UPDATE SKIP LOCKED`; drain loop bounds one run; idempotent `endAssignment` conditional remains the CAS |
| `postgres-internals-and-ops/mvcc-isolation-and-horizons.md` | No read-then-write without lock/CAS; no long idle tx; whole-transaction retry; timeouts | PASS | claim + update in single tx; `TransactionalRunner.kt:138-152,231-246` applies per-tx timeouts; `SyncHintOutboxWorker.kt:124-180` does network I/O outside tx | Confirmed: no held transaction across transport calls |
| `postgres-internals-and-ops/vacuum-hot-freezing-and-bloat.md` | High-churn outbox: fillfactor/autovacuum, bounded purge, partial due indexes | PASS | `V1__init_schema.sql:125-131,333-338,472-477` (fillfactor 80, tuned autovacuum); partial due indexes at `:330-332`, `:470-471`; `user_email_outbox_failed_at_next_attempt_at_lease_until` | Purges are set-based and bounded by retention; no new index needed (claim predicates already covered) |
| `design-by-contract` | Repository interfaces state clock/lease preconditions | PASS | `SyncHintOutboxRepository.kt:12-65`, `UserEmailOutboxRepository.kt` | Extend doc comments for new `sendOnce`/retry-cap contracts in S5.1 |
| `code-craft` | Flat, explicit predicates; no flag matrices | PASS | Claim predicates are `AND`-combined null-safe conditions | No change needed |
| `testing-craft` | Real-PG concurrency proof for claim/lease; skipped Docker tests are BLOCKED, not passed | PASS / local BLOCKED | Existing real-DB suites `SyncHintOutboxRealDatabaseTest`, `UserEmailOutboxRepositoryRealDatabaseTest`, `VehicleLocationHistoryOutboxRealDatabaseTest`, `SyncServiceTest` | New behavior covered by unit tests here; Docker-gated tests compile but are skipped on this host (see §4) |
| `safe-refactoring` | Preserve load-bearing guards; no behavior+structure mixing | PASS | `git log` + `docs/adr/0005,0006,0010,0011` checked before changing retry/schedule behavior | Each slice is independently green; no test-only hooks in production |
| `self-review` | Flat control flow, bounded complexity, no lazy suppressions | PASS (post-slice) | see final self-review report | Verify Detekt on changed files |

## 3. Audit findings and ordered slices

### Finding F1 (HIGH, fixed in S5.1) — nested retry amplification
`ResilientEmailService` retries three times inside every outbox delivery attempt
(`EmailResilienceProfile.kt:29-35`), yet the email outbox is the only caller and it retries on its
own (`UserEmailOutboxWorker.kt:121-169`, unbounded until token expiry). Transient outages multiply
attempts (3 × every claim, indefinitely). The same composition exists for sync-hint push:
`ResilientPushNotificationSender` retries transient errors three times
(`PushResilienceProfile.kt:32-38`) while `SyncHintOutboxWorker` retries each hint up to eight
times (`SyncHintOutboxWorker.kt:154-169`).

Fix: the durable outbox is the single retry owner.
- Email resilience profile becomes retry-less (circuit breaker, bulkhead and deadline stay).
- A new `PushNotificationSender.sendOnce` (default delegates to `send`) and
  `DeviceInstallationService.sendPushOnce` (default delegates to `sendPush`) bypass the
  Resilience4j retry loop for outbox-originated hints only; request-path push users keep the
  existing retry policy.
- Email outbox gains `maxAttempts` (default 12) so a transient error cannot retry until token
  expiry; exhausted rows are quarantined via `failed_at` instead of retrying forever.

### Finding F2 (MEDIUM, fixed in S5.1) — deterministic retry backoff
All three outbox workers compute `1s << (attempt - 1)` capped at 300 s with no jitter
(`UserEmailOutboxWorker.kt:208-211`, `SyncHintOutboxWorker.kt:215-218`,
`VehicleLocationHistoryOutboxWorker.kt:251-254`). Instances with the same failure schedule stay
synchronized, and a provider outage produces a synchronized retry burst.

Fix: one shared `fullJitterDelayMillis(attempt, maxBackoffMillis=300_000, randomMillis)`
helper; each worker takes an injectable `(Int) -> Long` retry-delay provider whose default is the
full-jitter implementation (tests inject a deterministic provider).

### Finding F3 (MEDIUM, fixed in S5.2) — reaper blocks on locked stale rows and drains only 100/tick
`findStaleActiveBefore` uses `forUpdate()` without `SKIP LOCKED`
(`VehicleAssignmentRepositoryI.kt:118-121`). Two Ktor instances reaping concurrently make the
second wait on the first instance's row locks (up to `lock_timeout`, surfacing as 55P03 and losing
the whole tick). `expireStaleAssignments()` processes at most one 100-row batch per 15-minute
sleep (`VehicleAssignmentStaleSessionReaper.kt:80-120`), so a backlog of N stale sessions takes
`ceil(N/100) × 15 min`.

Fix: `FOR UPDATE SKIP LOCKED`; the reaper loops over batches inside one public call with a
bounded per-run batch count (default 20) and stops on a short batch; startup scheduling retains
no immediate-run expectation. `endAssignment(... endedAt IS NULL)` stays the atomic CAS so a
concurrent manual end still wins exactly once.

### Finding F4 (LOW, documented; partial S5.3) — multi-instance cron overlap
Retention purgers and the reaper have no leader election and start on every instance. The
operations themselves are idempotent (`DELETE ... WHERE expires_at < $now`, conditional
`ended_at IS NULL`, set-based partition DDL), and correctness does not depend on single
ownership. Concurrent runs can still contend on the same rows (bounded by `SKIP LOCKED` fixed in
S5.2 and PostgreSQL's own locking). No leader-election infrastructure is introduced (YAGNI);
the ops checklist records the overlap and the pg_stat_statements/DB-lock observation to watch
under scale. The queued outbox workers already use `SKIP LOCKED` and are multi-instance-safe.

### Finding F5 (INFO, PASS) — sync cursor / read-your-writes
`SyncRepositoryI.record` takes `pg_advisory_xact_lock(hash(userId), namespace)` before inserting
and holds it through commit; per-user event IDs therefore become visible in commit order.
`findSince` uses `id > cursor ORDER BY id LIMIT + 1` scoped by `user_id`. Existing concurrency
tests (`SyncServiceTest.kt:191-305,409-489`) prove the no-skip and offline catch-up behavior.
No change.

### Finding F6 (INFO, PASS) — crash recovery and at-least-once
Email: expired leases become claimable because `claimBatch` admits `lease_until IS NULL OR
lease_until <= now`; a paused worker's completion updates zero rows once a new claim changes
`lease_token`. Sync hints: identical model; a provider acceptance followed by lease expiry can
redeliver the same advisory hint (accepted, documented by
`SyncHintOutboxRealDatabaseTest.kt:585-631`). History: claim+insert+delete are one transaction
(`VehicleLocationHistoryOutboxWorker.kt:141-168`), so there is no leased window to lose. No
change.

### Ordered slices
| Slice | Change | Tests |
|---|---|---|
| **S5.1** | Shared full-jitter backoff; email profile retry-less; outbox-originated push bypasses inner retry; email attempt cap | Unit: worker retry scheduling assertions with deterministic delay provider; `ResiliencePolicyTest` updated to assert email/push profile shape; `ResilientEmailServiceTest` asserts single attempt; push `sendOnce` test |
| **S5.2** | Reaper `SKIP LOCKED` + drain loop with bounded batches | Unit: fake repository returns >100 stale rows across pages and a concurrently-ended row; repository compile-level check for `SKIP_LOCKED` |
| **S5.3** | Documentation: ADR 0005 note, ops checklist, frontend ledger row (no wire change), plan ACTIVE_STATE + session log | markdown only |
| **S5.4** | Full verification: focused tests, `detektMain detektTest`, full non-Docker `test`; record Docker-gated skipped count and pre-existing static/kover debt | Gradle output |

Frontend contract impact: **NONE** (no wire/DTO/SSE change). `sync_hint_outbox` retention and
retry timing are internal.

### PubNub decision (deferred from Segment 2)
PubNub sync hints remain an opt-in transport (`pubNub.enabled`), gated by the existing
`/api/v1/sync/pubnub-access` contract. Removing it would be a product/wire decision, not a
correctness fix, so it is retained unchanged. Its resilience policy already has no retry loop;
after S5.1 the sync-hint outbox is its single retry owner, like the FCM hint path.

## 4. Verification status on this host (after S5.1–S5.4)

- Independent skeptical reviewer (`deepseek-v4-pro`, read-only): **APPROVE** — no CRITICAL or
  REQUIRED findings. Its three NITs were addressed before handoff: retry-less push failure log
  wording no longer claims retries, the history outbox 0-vs-1-based attempt normalization has a
  comment, and the default random sampler is covered by a bounds test.
- JDK 21 / Gradle 9.9.2 available. Full non-Docker `./gradlew test`: **1,692 tests, 0 failures,
  0 errors, 253 skipped** (all `skipIfNoDocker()` Testcontainers suites, including the adapted
  reaper SKIP-LOCKED interleaving test). Docker CLI is not installed (`docker` not found), so
  those tests remain **BLOCKED (skipped)**, not passed. The new real-PG interleaving expectation
  in `VehicleAssignmentServiceRealDatabaseTest` still needs a Docker run to move from
  BLOCKED to PASSED.
- `./gradlew detektMain detektTest`: **FAILED on pre-existing repo debt** — the report contains
  134 main + 65 test weighted issues. Changed/new files contain only the pre-existing
  `BooleanPropertyNaming`/`RedundantSuspendModifier`/`DataClassContainsFunctions` findings that
  were already reported on untouched lines; the one new finding introduced during this segment
  was fixed and the test count is back to the baseline 65.
- `./gradlew ktlintCheck`: **BLOCKED before linting** — this Windows host's ktlint dependency
  resolution fails on the pre-existing `io.sentry:sentry-bom:8.64.0` not being part of the
  dependency lock state (`loadKtlintReporters`), with or without the configuration cache. No
  lockfile or dependency change was made. Changed files were manually checked for the 120-char
  line bound and follow existing formatting.
- `./gradlew koverVerify`: **FAILED** with 253 Docker tests skipped — lines 71.96% vs 92 and
  branches 58.98% vs 62 (baseline was 71.92% / 58.85%). The segment added unit tests for the new
  helper/max-attempt/reaper drain behavior; floors were not lowered.
