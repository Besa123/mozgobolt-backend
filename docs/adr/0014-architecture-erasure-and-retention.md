# ADR 0014: Backend Architecture, Cross-Store Erasure & Retention Governance

**Status:** Accepted  
**Date:** 2026-12-20

## Context

Pillar 8 of `docs/backend-skills/ROADMAP.md` (`backend-architecture-and-distributed`) consolidates
strategic/tactical DDD, async messaging/outbox patterns, sagas, consensus/replication/quorums,
clocks/leases/fencing, isolation/concurrency, background jobs/backfills, and GDPR data lifecycle.
It also owns three `docs/backend-engineering-playbook.md` items: **P0-6** (cross-store account
erasure), **P1-16** (table-by-table retention matrix), and **R13** (SSE per-vehicle conflation),
plus superseding the legacy `.agents/skills/distributed-correctness` skill.

## Decision

1. **Adopt `.agents/skills/backend-architecture-and-distributed` as the canonical architecture &
   distributed-correctness skill.** It synthesizes all Pillar 8 dossiers and both `cross-pillar/09`
   and `cross-pillar/10` inboxes with zero commercial book citations, zero `sources.md`, zero DLP
   hits, `SKILL.md <= 12.8 KB`, and 12 focused references `<= 17.4 KB`. Legacy
   `.agents/skills/distributed-correctness/` is **superseded** and retained read-only solely to
   preserve its `evals/` directory until Pillar 10 harness unification.
2. **Publish `docs/data-retention-and-erasure-matrix.md` as the single living source for P1-16.**
   Every table in `V1__init_schema.sql` (all 19 tables) has an explicit owner, legal basis,
   retention window (`TODO(legal/product)` where statutory/product windows are not yet specified),
   enforcement purger, legal-hold/pause hook, and account-deletion behavior.
3. **Close `idempotency_keys` principal erasure (`P0-6`) and harden email-outbox lease fencing.**
   `UserSessionServiceI.deleteAccount` enforces password verification outside the DB lock, `FOR UPDATE`
   TOCTOU protection, `users_last_company_admin_delete` (`23514`), atomic token revocation + FK
   cascade + **atomic `idempotency_keys` erasure** (`deleteIdempotencyKeysForPrincipalInCurrentTransaction`
   via `userPrincipalScope(userId)`) + surviving-member `DELETE` sync tombstones, and post-commit
   fan-out. `UserEmailOutboxRepositoryI.scheduleRetry`/`markFailed` now enforce `leaseUntil > now`
   matching `SyncHintOutboxRepositoryI`. Before production launch, remaining external-store cleanup
   (S3 orphan sweep, FCM/PubNub token deregistration, Sentry erasure workflow, and PITR restore
   re-erasure replay) should be driven by a durable idempotent erasure outbox/ledger.
4. **Confirm R13 SSE per-vehicle conflation invariant.** `VehicleLocationHub` conflates latest state
   per vehicle (preserving terminal `VehicleLiveEvent.Offline`) without FIFO `DROP_OLDEST` eviction.
   End-to-end slow-consumer convergence remains a Docker-gated `runLiveLoadTest` check (`P1-14`).

## Consequences

- Agents modifying schemas, outboxes, sagas, background workers, retention jobs, or account deletion
  MUST consult `.agents/skills/backend-architecture-and-distributed/SKILL.md`.
- Three concrete retention gaps are now explicitly tracked rather than hidden:
  `proximity_notifications` TTL sweep, `sync_hint_outbox` sent-row purge, and `sync_events`
  cursor-horizon retention.
- Zero runtime Kotlin or SQL behavior was changed in this ADR; pre-launch `V1__init_schema.sql`
  remains untouched.
