# Data Retention & Cross-Store Erasure Matrix

> **Purpose:** Closes `docs/backend-engineering-playbook.md` **P1-16** (table-by-table retention matrix)
> and documents **P0-6** (cross-store account erasure architecture & remaining external-store follow-ups)
> and **R13** (SSE per-vehicle conflation invariant). Grounded directly in `V1__init_schema.sql` and
> live Kotlin purgers/services as of `2026-12-20`. Legal retention durations not defined in code are
> marked `TODO(legal/product)` — engineering must not invent statutory windows.

---

## 1. Table-by-Table Retention Matrix (All 19 `V1__init_schema.sql` Tables)

| Table | Owner / Domain | Legal Basis | Retention Window | Enforcement Mechanism | Legal Hold / Pause | Deletion / Erasure Behavior on Account Delete |
|---|---|---|---|---|---|---|
| `users` | User / Auth | Contract | Account lifetime | User-initiated `DELETE` (`UserSessionServiceI.deleteAccount`) | `users_last_company_admin_delete` CHECK (`23514`) blocks deleting last admin | Hard delete inside `tx.transactional` under `FOR UPDATE` lock |
| `refresh_tokens` | User / Auth | Security / Contract | Token expiry + sweep | `UserSecurityDataRetentionPurger` (`1h` interval, `purgeExpiredAuthenticationTokens`) | Pause via purger stop/config | Revoked + FK cascade on user delete; `revocationBus.notifyUserRevoked` post-commit |
| `email_verification_tokens` | User / Auth | Security | `7d` post-expiry (`ONE_TIME_TOKEN_RETENTION_PERIOD`) | `UserSecurityDataRetentionPurger` (`1h`) | Pause via purger stop/config | FK cascade on user delete |
| `password_reset_tokens` | User / Auth | Security | `7d` post-expiry (`ONE_TIME_TOKEN_RETENTION_PERIOD`) | `UserSecurityDataRetentionPurger` (`1h`) | Pause via purger stop/config | FK cascade on user delete |
| `user_email_outbox` | User / Outbox | Security / Delivery | Expired rows purged (`purgeExpired`) | `UserSecurityDataRetentionPurger` (`1h`) | Pause via purger stop/config | FK cascade on user delete; never stores raw email (re-reads `UsersTable.email` on claim); `scheduleRetry`/`markFailed` lease-fenced with `leaseUntil > now` |
| `idempotency_keys` | Core / API | Reliability | Record TTL (`expires_at`) | `IdempotencyRetentionPurger` (`1h`) | Pause via purger stop/config | **Closed (P0-6):** atomically erased by `principal_scope = userPrincipalScope(userId)` inside `UserSessionServiceI.deleteAccount`'s `tx.transactional { }` (leading column of `pk_idempotency_keys`) |
| `companies` | Company | Contract | Company lifetime | Explicit company delete | `TODO(legal/product)` tax/billing hold | Not deleted on single member delete (last-admin guard) |
| `company_memberships` | Company | Contract | Membership lifetime | Leave / remove / cascade | None | FK cascade on user delete; `COMPANY_MEMBERSHIP` `DELETE` sync tombstone recorded for surviving members |
| `vehicles` | Vehicle | Contract | Vehicle lifetime | Explicit vehicle delete / company cascade | None | Retained if owned by company; **Gap (P0-6):** orphan S3 images on vehicle/company delete rely on existing cleanup outbox/lifecycle |
| `vehicle_assignments` | Vehicle Assignment | Contract | Assignment lifetime; inactive stale reaper (`12h` no telemetry) | Active assignment terminator + `assignmentFences` 24h sweep | None | FK cascade on user delete; `VEHICLE_ASSIGNMENT` `DELETE` tombstone recorded for surviving members; post-commit `notifyEndedAssignments` |
| `vehicle_locations` | Vehicle Tracking | Payroll / Hours (`30d` post-session) | `30d` rows (`LOCATION_RETENTION_PERIOD`); **`35d` weekly partition drop** (`PARTITION_RETENTION_PERIOD`) | `VehicleLocationRetentionPurger` (`24h`) + `VehicleLocationPartitionManager.dropExpiredPartitions` | `TODO(legal/product)` export before drop if disputed | Partition-drop TTL bounds history; **Gap (P0-6):** subject-scoped immediate erasure vs. `30d` window needs explicit policy |
| `vehicle_location_history_outbox` | Vehicle Tracking / Outbox | Delivery staging | `30d` (`LOCATION_RETENTION_PERIOD`) | `VehicleLocationRetentionPurger` (`24h`) | Pause via purger stop/config | Rows purged by cutoff; pending rows for deleted session drained/ignored idempotently |
| `company_favorites` | Favorites | User preference | Account / company lifetime | User unfavorite / FK cascade | None | FK cascade on user delete |
| `user_saved_locations` | User Locations | User preference | Account lifetime | User delete / FK cascade | None | FK cascade on user delete |
| `vehicle_pings` | Vehicle Ping | Anti-spam cooldown | `PING_COOLDOWN` | `VehiclePingRetentionPurger` (`1m`) | None | FK cascade or rapid TTL expiry |
| `device_installations` | Sync / Push | Contract / Push delivery | Device lifetime / uninstall | Logout / stale token cleanup (`TODO(product)` max idle age) | None | **Gap (P0-6):** confirm FCM/push token deregistration on account delete |
| `proximity_notifications` | Notification | User preference / Delivery | `TODO(product)` retention TTL | Not yet swept by a dedicated purger | None | **Gap (P1-16):** add explicit retention sweep window |
| `sync_events` | Sync | Multi-device cursor pull | `TODO(product)` cursor TTL (`sync_events` compaction/horizon) | `SyncService.recordChanges` | None | Deleted user's rows cascade; surviving members receive `DELETE` tombstones |
| `sync_hint_outbox` | Sync / Outbox | Push hint delivery | Sent rows deleted on `markAttempted`; failed rows purged via `purgeFailedBefore` | `SyncHintOutboxWorker` | None | FK cascade on user delete; lease-fenced with `leaseUntil > now` |

---

## 2. Cross-Store Account Erasure Flow (P0-6)

### What Already Holds (Verified in `UserSessionServiceI.deleteAccount`)
1. **Password verification outside DB lock:** Argon2id check runs before opening the write transaction (no connection/lock held across CPU-bound hashing).
2. **Atomic TOCTOU protection:** Re-reads user row with `FOR UPDATE`, re-verifies `passwordHash` equality, captures `activeAssignment` and `syncChanges` inside the same `tx.transactional { }`.
3. **Last-admin safety invariant:** DB constraint `users_last_company_admin_delete` (`SQLSTATE 23514`) prevents stranding a company without an admin.
4. **Atomic revocation + tombstones:** `revokeAllTokensForUser` + `deleteUser` + `syncService.recordChanges(syncChanges)` execute in one transaction (surviving company members receive `DELETE` tombstones).
5. **Post-commit fan-out:** `revocationBus?.notifyUserRevoked(userId)` and `vehicleAssignmentSessionTerminator.notifyEndedAssignments(...)` fire strictly **after** commit (rollback emits nothing).

### Remaining External-Store Follow-Ups (Tracked for Pre-Launch Closure)
1. **Durable erasure outbox/tombstone ledger:** Drive external-store cleanup from an idempotent outbox task (at-least-once with retry/DLQ) rather than fire-and-forget post-commit notifications alone:
   - Object storage (S3): verify orphaned user/company/vehicle media keys are scheduled for deletion (no dangling public URLs).
   - Push/realtime: deregister FCM/PubNub channels & tokens for deleted `device_installations`.
   - Error tracking (Sentry): document user-ID scrubbing / deletion API workflow (`beforeSend` already drops PII per `P0-8`).
   - Backups & WAL (PITR): document bounded backup retention expiry + GDPR Art. 17 restoration re-erasure checklist (if restoring an older snapshot, replay the erasure tombstone ledger before serving traffic).

---

## 3. SSE Per-Vehicle Conflation Verification (R13)

- `VehicleLocationHub` emits `VehicleLiveEvent.Offline` alongside position updates and explicitly documents and implements **per-vehicle latest-state conflation** — intermediate positions may be skipped for a slow consumer, but the latest state (including terminal `Offline`) is preserved rather than evicted by a FIFO `DROP_OLDEST` buffer.
- `runSseCollectionWithReconnectWarning` (`SseConventions.kt`) remains mandatory for all `GET .../live` routes (`R12`).
- **Docker-gated proof:** Live multi-client burst convergence under slow consumer load remains verified by `runLiveLoadTest` on a Docker host (see ADR 0012 / playbook `P1-14`).
