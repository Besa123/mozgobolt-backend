# Secrets Rotation & Workload Identity Runbook (`P0-1`)

> **Hygiene rule (`AGENTS.md`):** This runbook names **secret keys only** — never paste live, dummy,
> or placeholder credential values here. Supply all values exclusively via your secrets manager /
> KMS / file-mounted secret volume (`TODO`: configure vault provider per deployment target).

---

## 1. Deployment Target Requirements (No Static Long-Lived Keys)

- Deliver production secrets from a managed secrets store (Vault / OpenBao / AWS Secrets Manager /
  GCP Secret Manager) mounted as read-only files or injected at container startup.
- Use **OIDC / Workload Identity** for S3-compatible object storage and cloud APIs instead of static
  `OBJECT_STORAGE_ACCESS_KEY_ID` / `OBJECT_STORAGE_SECRET_ACCESS_KEY`.
- Never bake secrets into Docker images, `application.conf`, Git, CI logs, or `security_audit_log`.
- Record every rotation event in `security_audit_log` (`CONFIG_CHANGED`, redacted `changed_fields`
  containing key *names* only — never values).

---

## 2. Standard 4-Step Rotation Pattern

Every rotation follows **Add-New → Roll-Consumers → Revoke-Old → Prove-Old-Fails**:

1. **Add-New:** Generate a new CSPRNG key/credential in the secrets manager under a new version ID
   while keeping the previous key active for verification/decryption.
2. **Roll-Consumers:** Perform a rolling restart of all Ktor replicas so every instance loads the
   new key and passes `/ready`. Confirm zero errors across metrics and logs.
3. **Revoke-Old:** Wait past the maximum token/cache/outbox TTL, remove the old key from the
   active config / DB role / provider console.
4. **Prove-Old-Fails:** Execute a negative check proving a token/credential signed or authenticated
   with the revoked key is rejected (`401` / auth failure), and record date + operator + evidence.

---

## 3. Per-Credential Rotation Procedures

### A. Ed25519 JWT Signing Keys (`JWT_KEY_ID`, `JWT_PRIVATE_KEY`, `JWT_PUBLIC_KEY`, `JWT_VERIFICATION_PUBLIC_KEYS`)
1. Generate a new Ed25519 keypair in KMS / secrets manager (`TODO: key ID v2`).
2. Append the **current** `kid:base64PublicKey` to `JWT_VERIFICATION_PUBLIC_KEYS`.
3. Update `JWT_KEY_ID`, `JWT_PRIVATE_KEY`, and `JWT_PUBLIC_KEY` to the new keypair.
4. Roll all Ktor instances; confirm new access tokens carry the new `kid` and old tokens still verify.
5. Wait `>= JWT_ACCESS_TOKEN_EXPIRATION` (default `15m`) + clock skew (`5m`).
6. Remove the old public key from `JWT_VERIFICATION_PUBLIC_KEYS` and roll again.
7. **Prove-old-fails:** Replay an access token signed with the old key → assert `401 Unauthorized`.

### B. Email Outbox Encryption Key (`EMAIL_OUTBOX_KEY_ID`, `EMAIL_OUTBOX_KEY`, `EMAIL_OUTBOX_PREVIOUS_KEYS`)
1. Generate a new 256-bit key in secrets manager (`TODO: key ID v2`).
2. Move the current `EMAIL_OUTBOX_KEY_ID:EMAIL_OUTBOX_KEY` entry into `EMAIL_OUTBOX_PREVIOUS_KEYS`.
3. Set `EMAIL_OUTBOX_KEY_ID` and `EMAIL_OUTBOX_KEY` to the new key.
4. Roll all Ktor instances (new queued rows encrypt with the new key; existing rows decrypt via `EMAIL_OUTBOX_PREVIOUS_KEYS`).
5. Confirm zero pending `user_email_outbox` rows reference the old `key_id` (all delivered or expired).
6. Remove the old key from `EMAIL_OUTBOX_PREVIOUS_KEYS`, roll, and verify old ciphertext fails decryption.

### B2. TOTP Secret Encryption Key (`TOTP_ENCRYPTION_KEY_ID`, `TOTP_ENCRYPTION_KEY`, `TOTP_ENCRYPTION_PREVIOUS_KEYS`) & DPoP Enforcement (`DPOP_REQUIRED`)
1. Generate a new 256-bit key in secrets manager (`TODO: key ID v2`), distinct from `EMAIL_OUTBOX_KEY` and all other app secrets (enforced at startup in prod).
2. Move the current `TOTP_ENCRYPTION_KEY_ID:TOTP_ENCRYPTION_KEY` entry into `TOTP_ENCRYPTION_PREVIOUS_KEYS`.
3. Set `TOTP_ENCRYPTION_KEY_ID` and `TOTP_ENCRYPTION_KEY` to the new key and roll all Ktor instances (AES-256-GCM envelope ciphertext carries the `key_id` prefix, so existing `users.totp_*_encrypted` rows continue to decrypt seamlessly while new enrollments encrypt under the new key).
4. Re-encrypt remaining rows under the new `key_id` during a maintenance job before removing the old key from `TOTP_ENCRYPTION_PREVIOUS_KEYS`.
5. **DPoP rollout (`DPOP_REQUIRED`):** Keep `DPOP_REQUIRED=false` during dual-mode rollout (clients presenting a `DPoP` header receive sender-constrained `cnf.jkt` tokens; legacy `Bearer` clients continue working). Flip `DPOP_REQUIRED=true` only after all production clients send RFC 9449 DPoP proofs.

### C. PostgreSQL Roles (`DB_USER`/`DB_PASSWORD`, `DB_MIGRATION_USER`/`DB_MIGRATION_PASSWORD`)
1. Provision a new versioned runtime role (e.g., `mozgobolt_app_v2`) with `NOSUPERUSER NOCREATEDB NOCREATEROLE NOBYPASSRLS` and identical least-privilege `GRANT`s (see `docs/runbooks/postgres-ops-and-admin-checklist.md` §6; `REVOKE UPDATE, DELETE, TRUNCATE ON security_audit_log`).
2. Update `DB_USER` / `DB_PASSWORD` in the secrets manager and roll all Ktor instances.
3. Confirm `pg_stat_activity` shows zero active sessions on the old role.
4. Disable login (`ALTER ROLE <old_role> NOLOGIN;`) and revoke grants, then drop after soak window.
5. **Prove-old-fails:** Attempt connection with `<old_role>` → assert auth failure (`28P01`).

### D. Single-Key HMAC / Pepper / Third-Party Keys
- **`TOKEN_HMAC_KEY`, `RATE_LIMIT_HMAC_KEY`, `IDEMPOTENCY_HMAC_KEY`, `PAGINATION_CURSOR_KEY`, `PASSWORD_PEPPER`:**
  - *Note:* Rotating `RATE_LIMIT_HMAC_KEY`, `IDEMPOTENCY_HMAC_KEY`, or `PAGINATION_CURSOR_KEY` invalidates in-flight ephemeral buckets/keys/cursors only; rotate during low traffic and monitor `429`/`400`.
  - Rotating `TOKEN_HMAC_KEY` invalidates stored hashed refresh/verification/reset tokens (forces re-login) — plan maintenance window or add dual-verify transition before retiring the old key.
  - Rotating `PASSWORD_PEPPER` requires a dual-pepper rehash-on-login transition (never swap blindly in place or existing logins fail).
- **External API keys (`RESEND_API_KEY`, `FCM_SERVICE_ACCOUNT_JSON`, `PUBNUB_*`, `METRICS_AUTH_TOKEN`, `SENTRY_DSN`):**
  - Mint secondary key in provider console → update secrets manager → roll Ktor instances → verify healthy traffic → revoke old key in provider console → confirm old key rejected (`401`/`403`).
- **Valkey / Redis (`REDIS_URL`):**
  - Create new ACL user (`-@dangerous`, explicit key/channel patterns; avoid `default` user) → update `REDIS_URL` with explicit username → roll Ktor instances → remove old ACL user (`ACL DELUSER <old_user>`).

---

## 4. Rotation Verification Record Template

| Date (UTC) | Key / Role Name | Action (`Add`/`Roll`/`Revoke`/`Prove-Fail`) | Operator | Evidence (no values) |
|---|---|---|---|---|
| `YYYY-MM-DD` | `<SECRET_NAME>` | `TODO` | `<owner>` | `TODO` |
