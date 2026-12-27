# Data Retention & Cross-Store Erasure Matrix

> **Purpose:** Closes `docs/backend-engineering-playbook.md` **P1-16** (table-by-table retention matrix),
> **P0-6** (cross-store account erasure architecture & stale device-installation cleanup), **R13**
> (SSE per-vehicle conflation invariant), and EU & Hungary statutory compliance (consolidated into `V1__init_schema.sql`, Slices L1–L6 as of
> `2026-12-26`). Legal retention durations not fixed by statute are marked `TODO(legal/product)` for DPIA/counsel sign-off.

---

## 1. Table-by-Table Retention Matrix (All 30 `V1__init_schema.sql` Tables)

| Table | Owner / Domain | Legal Basis | Retention Window | Enforcement Mechanism | Legal Hold / Pause | Deletion / Erasure Behavior on Account Delete |
|---|---|---|---|---|---|---|
| `users` | User / Auth | Contract / GDPR Art. 18 | Account lifetime (includes encrypted TOTP columns `totp_secret_encrypted`, `totp_pending_secret_encrypted`, `totp_enabled_at`, `last_used_totp_step`) | User-initiated `DELETE` (`UserSessionServiceI.deleteAccount`); `processing_restriction_state`; TOTP secrets cleared on disable/delete | `legal_hold_records` (`Infotv. § 61(6)–(7)`) returns `409 LEGAL_HOLD_ACTIVE`; `users_last_company_admin_delete` CHECK (`23514`) blocks deleting last admin | Hard delete inside `tx.transactional` under `FOR UPDATE` lock + appends zero-PII HMAC entry to `erasure_tombstone_ledger` |
| `user_mfa_recovery_codes` | User / Auth | Security / Contract | Until used or TOTP disabled / account deleted | Consumed atomically on recovery login; deleted on `POST /auth/mfa/totp/disable` or new TOTP confirm | Pause via account legal hold | FK `ON DELETE CASCADE` on `users` delete (stores keyed HMAC digests only; zero raw codes) |
| `refresh_tokens` | User / Auth | Security / Contract | Token expiry + sweep (includes non-PII `dpop_jkt`, `user_agent_summary`, `last_used_at`) | `UserSecurityDataRetentionPurger` (`1h` interval, `purgeExpiredAuthenticationTokens`) | Pause via purger stop/config | Revoked + FK cascade on user delete; `revocationBus.notifyUserRevoked` post-commit |
| `email_verification_tokens` | User / Auth | Security | `7d` post-expiry (`ONE_TIME_TOKEN_RETENTION_PERIOD`) | `UserSecurityDataRetentionPurger` (`1h`) | Pause via purger stop/config | FK cascade on user delete |
| `password_reset_tokens` | User / Auth | Security | `7d` post-expiry (`ONE_TIME_TOKEN_RETENTION_PERIOD`) | `UserSecurityDataRetentionPurger` (`1h`) | Pause via purger stop/config | FK cascade on user delete |
| `user_email_outbox` | User / Outbox | Security / Delivery | Expired rows purged (`purgeExpired`) | `UserSecurityDataRetentionPurger` (`1h`); `claimBatch()` skips expired rows without deleting them | `legal_hold_records` checked by purger | FK cascade on user delete; never stores raw email (re-reads `UsersTable.email` on claim); `scheduleRetry`/`markFailed` lease-fenced with `leaseUntil > now` |
| `idempotency_keys` | Core / API | Reliability | Record TTL (`expires_at`) | `IdempotencyRetentionPurger` (`1h`) | `legal_hold_records` (global hold defers all purges; user-scoped holds exclude `userPrincipalScope(userId)` while purging unheld expired records) | **Closed (P0-6):** atomically erased by `principal_scope = userPrincipalScope(userId)` inside `UserSessionServiceI.deleteAccount`'s `tx.transactional { }` (leading column of `pk_idempotency_keys`) |
| `companies` | Company | Contract | Company lifetime | Explicit company delete | `legal_hold_records` (`company_id`) blocks `DELETE /api/v1/companies/{id}` (`409 LEGAL_HOLD_ACTIVE`) | Not deleted on single member delete (last-admin guard) |
| `company_memberships` | Company | Contract | Membership lifetime | Leave / remove / cascade | None | FK cascade on user delete; `COMPANY_MEMBERSHIP` `DELETE` sync tombstone recorded for surviving members |
| `vehicles` | Vehicle | Contract | Vehicle lifetime | Explicit vehicle delete / archive / company cascade | None | Retained if owned by company; picture replacement or vehicle archive enqueues `pictureStorageKey` into `media_deletion_outbox` for deferred S3 deletion; `photo_consent_attested_by_user_id` cleared to `NULL` on delete (`VehicleRepository.clearPhotoConsentAttestedBy`) without modifying `photo_consent_attested_at` or `version` |
| `vehicle_assignments` | Vehicle Assignment | Contract | Assignment lifetime; inactive stale reaper (`12h` no telemetry) | Active assignment terminator + `assignmentFences` 24h sweep | None | FK cascade on user delete; `VEHICLE_ASSIGNMENT` `DELETE` tombstone recorded for surviving members; post-commit `notifyEndedAssignments` |
| `vehicle_locations` | Vehicle Tracking | Operational live-map / DPIA (`72h` default, `Mt. § 134` summaries moved to `vehicle_assignments`) | `72h` rows (`RETENTION_VEHICLE_LOCATIONS_HOURS`, `TODO(legal/product)` via DPIA); `TTL + 7d` weekly partition drop | `VehicleLocationRetentionPurger` (`24h`) + `VehicleLocationPartitionManager.dropExpiredPartitions` | `legal_hold_records` (global hold defers partition drop; `ScopedLegalHolds` by `subject_user_id`, `vehicle_id`, `company_id` excludes held records in row/outbox/erasure-queue purges & defers only weekly partitions containing held rows, `Infotv. § 61(6)–(7)`) | Synchronous cascade FKs removed; account delete enqueues `user_location_erasure_queue`; driver handover wipe via `DELETE /vehicles/assignments/{id}/location-history` |
| `vehicle_location_history_outbox` | Vehicle Tracking / Outbox | Delivery staging | `30d` (`LOCATION_RETENTION_PERIOD`) | `VehicleLocationRetentionPurger` (`24h`) | Pause via purger stop/config | Rows purged by cutoff; pending rows for deleted session drained/ignored idempotently |
| `company_favorites` | Favorites | User preference | Account / company lifetime | User unfavorite / FK cascade | None | FK cascade on user delete |
| `user_saved_locations` | User Locations | User preference | Account lifetime | User delete / FK cascade | None | FK cascade on user delete |
| `vehicle_pings` | Vehicle Ping | Anti-spam cooldown | `PING_COOLDOWN` | `VehiclePingRetentionPurger` (`1m`) | None | FK cascade or rapid TTL expiry |
| `device_installations` | Sync / Push | Consent (`Eht. § 155(4)`) / Push delivery | `90d` idle (`RETENTION_DEVICE_INSTALLATION_IDLE_DAYS`) | Logout / `DeviceInstallationRetentionPurger` (`24h` chunked sweep) | `legal_hold_records` (`LegalHoldChecker`) | **Closed (P0-6):** FK cascade + idle purger + session logout deletion |
| `proximity_notifications` | Notification | User preference / Delivery | `30d` default (`RETENTION_PROXIMITY_NOTIFICATIONS_DAYS`) | `ProximityNotificationRetentionPurger` (`24h` interval, chunked batch deletes) | Pause via purger stop/config | FK cascade on user delete; bounded `30d` TTL sweep |
| `sync_events` | Sync | Multi-device cursor pull | `30d` default (`RETENTION_SYNC_EVENTS_DAYS`) | `SyncEventRetentionPurger` (`24h` interval, chunked batch deletes) + `SyncService.recordChanges` | Pause via purger stop/config | Deleted user's rows cascade; surviving members receive `DELETE` tombstones |
| `sync_hint_outbox` | Sync / Outbox | Push hint delivery | Sent rows deleted on `markAttempted`; failed rows purged via `purgeFailedBefore` | `SyncHintOutboxWorker` | None | FK cascade on user delete; lease-fenced with `leaseUntil > now` |
| `media_deletion_outbox` | Core / Media | Storage hygiene / Erasure | Deleted immediately upon successful S3 object removal; terminal failures quarantined via `failed_at` (`MEDIA_DELETION_OUTBOX_MAX_ATTEMPTS = 10`) | `MediaDeletionOutboxWorker` (`5s` poll, `FOR UPDATE SKIP LOCKED`) | None | Ensures superseded/archived vehicle picture objects are deleted from S3 asynchronously with bounded retries |
| `user_location_erasure_queue` | Vehicle Tracking | GDPR Art. 17 erasure | Until drained (`0` remaining rows for `user_id`) | `VehicleLocationRetentionPurger` (`24h`) | None | Populated on account delete; drained in bounded chunks before removing queue row |
| `security_audit_log` | Core / Audit | Security / Forensics | `365d` default (`RETENTION_SECURITY_AUDIT_LOG_DAYS`); `RETENTION_VEHICLE_ACCESS_AUDIT_LOG_DAYS <= 180d` validated in `AppConfig` for future dedicated vehicle-access logs (`EDPB 01/2020 para 94`) | `SecurityAuditLogRetentionPurger` (`24h` interval, pre-creates/drops monthly partitions) | `legal_hold_records` (global hold defers all partition drops; `ScopedLegalHolds` by `userIds`, `companyIds`, `vehicleIds` defers only expired monthly partitions containing matching actor/target rows) | Pseudonymized subject/IP (`AUDIT_IP_HMAC_KEY`) retained for security audit horizon; dropped automatically via monthly partition expiry |
| `legal_document_versions` | Compliance | `GDPR Art. 7` / `DSA Art. 14` | Permanent (append-only trigger) | Immutable frozen notice versions | Append-only (`42501`) | Never deleted (contains no user PII) |
| `consent_records` | Compliance | `GDPR Art. 7(1)` / `EDPB 5/2020` | Account lifetime (append-only `UPDATE` blocked) | Append-only consent ledger (`POST`/`DELETE /consents`) | `legal_hold_records` blocks account delete | Cascade deleted ONLY on GDPR `Art. 17` hard user delete (`consent_records_append_only` trigger) |
| `user_policy_acknowledgements` | Compliance | `Mt. §§ 9(2), 11/A, 22(2)a), 24(4)` | Account / company lifetime | Append-only `BEFORE UPDATE OR DELETE` trigger (`42501`; FK cascade delete allowed only when parent `users` or `companies` row is removed) | `legal_hold_records` | Cascade deleted on user/company delete |
| `vehicle_assignment_pause_intervals` | Vehicle Assignment | `Mt. §§ 86(3), 11/A` / `NAIH II.5` | Assignment lifetime | Shift pause/resume windows | `legal_hold_records` | Cascade deleted with `vehicle_assignments` |
| `legal_hold_records` | Compliance | `Infotv. § 61(6)–(7)` / `GDPR Art. 17(3)(e)` | Until `released_at` / `hold_expires_at` | Checked by ALL purgers & `deleteAccount` | Self-authoritative | Manual release upon legal/NAIH closure |
| `erasure_tombstone_ledger` | Compliance | `EDPB 4/2019 para 82` (PITR re-erasure) | Past backup/PITR horizon (append-only) | Written O(1) on `deleteAccount` (keyed HMAC only, zero PII) | Append-only (`42501`) | Contains zero PII; replayed after PITR restore |
| `content_reports` | Moderation | `DSA Art. 16` / `Ekertv. §§ 12–13` | `TODO(legal/product)` moderation retention | Public/optional-auth intake (`POST /moderation/reports`), CSAM strips reporter PII + `submitted_by_user_id` | `legal_hold_records` | Reporter identity secret on `EKERTV_13_MINOR` (`§ 13(14)(d)`); user references (`submitted_by_user_id`, `reporter_name`, `reporter_email`) anonymized on delete strictly where `submitted_by_user_id = userId` (`ModerationRepository.anonymizeReportsSubmittedBy`) |

---

## 2. Cross-Store Account Erasure Flow (P0-6)

### What Already Holds (Verified in `UserSessionServiceI.deleteAccount`)
1. **Password verification outside DB lock:** Argon2id check runs before opening the write transaction (no connection/lock held across CPU-bound hashing).
2. **Atomic TOCTOU protection:** Re-reads user row with `FOR UPDATE`, re-verifies `passwordHash` equality, captures `activeAssignment` and `syncChanges` inside the same `tx.transactional { }`.
3. **Last-admin safety invariant:** DB constraint `users_last_company_admin_delete` (`SQLSTATE 23514`) prevents stranding a company without an admin.
4. **Atomic revocation + tombstones:** `revokeAllTokensForUser` + `deleteUser` + `syncService.recordChanges(syncChanges)` execute in one transaction (surviving company members receive `DELETE` tombstones).
5. **Post-commit fan-out:** `revocationBus?.notifyUserRevoked(userId)` and `vehicleAssignmentSessionTerminator.notifyEndedAssignments(...)` fire strictly **after** commit (rollback emits nothing).

### Implemented Durable Erasure Mechanisms & Privacy Export Scope
1. **GDPR Art. 15 / 20 export scope:** `GET /api/v1/privacy/export?scope=access` covers core user profile, company memberships, company favorites, user saved locations, vehicle assignments, consents, policy acknowledgements, `deviceInstallations` (omitting `installationIdHash`), and `vehiclePings` (alongside legal basis summary, configured processors, and retention metadata). `scope=portability` returns `null` (omitted in JSON) for `deviceInstallations`, `vehiclePings`, `companyMemberships`, `policyAcknowledgements`, and `metadata`.
2. **Implemented durable DB-backed cleanup:**
   - **Object storage (S3):** `media_deletion_outbox` + `MediaDeletionOutboxWorker` (`FOR UPDATE SKIP LOCKED`, bounded retries up to 10 attempts) asynchronously deletes superseded/archived vehicle image keys.
   - **User location history:** `user_location_erasure_queue` + `VehicleLocationRetentionPurger` drains deleted-user rows in bounded chunks.
   - **Retention purgers:** `SyncEventRetentionPurger` (`30d`), `ProximityNotificationRetentionPurger` (`30d`), and `SecurityAuditLogRetentionPurger` (`365d` monthly partitions) run on bounded schedules alongside token/idempotency/location purgers.
3. **Remaining external-store / operational follow-ups (tracked for pre-launch closure):**
   - Push/realtime: deregister FCM/PubNub channels & tokens for deleted `device_installations`.
   - Error tracking (Sentry): document user-ID scrubbing / deletion API workflow (`beforeSend` already drops PII per `P0-8`).
   - Backups & WAL (PITR): document bounded backup retention expiry + GDPR Art. 17 restoration re-erasure checklist (if restoring an older snapshot, replay the erasure tombstone ledger before serving traffic).

---

## 3. SSE Per-Vehicle Conflation Verification (R13)

- `VehicleLocationHub` emits `VehicleLiveEvent.Offline` alongside position updates and explicitly documents and implements **per-vehicle latest-state conflation** — intermediate positions may be skipped for a slow consumer, but the latest state (including terminal `Offline`) is preserved rather than evicted by a FIFO `DROP_OLDEST` buffer.
- `runSseCollectionWithReconnectWarning` (`SseConventions.kt`) remains mandatory for all `GET .../live` routes (`R12`).
- **Docker-gated proof:** Live multi-client burst convergence under slow consumer load remains verified by `runLiveLoadTest` on a Docker host (see ADR 0012 / playbook `P1-14`).
