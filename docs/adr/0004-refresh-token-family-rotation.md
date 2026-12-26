# ADR 0004: Refresh-token family rotation

**Status:** Accepted (retrospectively documented)

## Context

A refresh token can be copied and replayed. Revoking only the presented token after reuse would leave a legitimately
rotated replacement from the same compromised session usable.

## Decision

Refresh tokens rotate, are hashed before persistence, and are associated with a token family. Reuse of a rotated token
invalidates the entire family, including its replacement tokens, except during a bounded 5-second concurrent-rotation
grace window (`REFRESH_ROTATION_GRACE_PERIOD = 5.seconds`) when all of the following hold under the user's row lock:

1. The presented token was explicitly rotated (`rotated_at IS NOT NULL`, unlike logout, password reset, or reuse wipes).
2. Current PostgreSQL time is strictly before `rotated_at + 5.seconds`.
3. The rotated-out row points to a non-null successor (`rotated_to_token_id IS NOT NULL`) whose row still exists, is
   unrevoked (`is_revoked = FALSE`), and has not expired (`expires_at > now` and `family_expires_at > now`).

When all grace conditions hold, the concurrent caller receives `409 Conflict` (`REFRESH_ALREADY_ROTATED`) with
`Retry-After: 1` without wiping the family or clearing the `__Host-refresh_token` cookie. If any condition fails (e.g.,
post-logout replay where `rotated_at IS NULL`, replay after 5 seconds, or replay after the successor has already been
rotated/revoked), the entire family is revoked immediately (`401 TOKEN_REUSE_DETECTED`).

## Consequences

Clients must replace refresh tokens after successful refresh, treat `409 REFRESH_ALREADY_ROTATED` as a transient
concurrent-rotation race (retrying with the updated token/cookie after `Retry-After`), and reauthenticate after a reuse
detection. The family and grace-window invariants are enforced by `UserServiceI`, `UserRepositoryI`, and `AuthRoutes`,
and covered by service, route, and PostgreSQL integration tests.
