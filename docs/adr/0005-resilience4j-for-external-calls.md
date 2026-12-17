# ADR 0005: Resilience policies for external calls

**Status:** Accepted (retrospectively documented)

## Context

Email, storage, password-breach, push, and virus-scanning integrations can fail or become slow independently of the
backend. Ad-hoc retries at call sites risk retrying permanent failures or multiplying load.

## Decision

External calls use the configured Resilience4j policies through `ResiliencePolicy.execute`. Where both controls apply,
the circuit breaker wraps retry, and retries are limited to transient failures.

### Amendment (Segment 5, 2026-12-17): one retry layer per external effect

When a durable transactional outbox owns retries, its retry loop is the single retry layer for
that external effect. The immediate resilience policy may still apply its circuit breaker,
bulkhead and deadline, but must not add another retry loop on top of the outbox:

- Email is sent only by `UserEmailOutboxWorker`; `createEmailResiliencePolicy()` therefore has no
  retry. The worker retries transient failures with full-jitter exponential backoff and
  quarantines a message after `USER_EMAIL_OUTBOX_MAX_ATTEMPTS` (12) failed claims.
- Sync-hint push delivery uses `PushNotificationSender.sendOnce` through
  `DeviceInstallationService.sendPushOnce`. That path keeps the push circuit breaker, bulkhead
  and deadline but skips the Resilience4j retry loop, leaving retries to the `sync_hint_outbox`
  worker. Request-path push callers keep `sendPush(...)`, which still applies the push retry
  policy because they have no durable retry of their own.
- PubNub hint delivery already had no Resilience4j retry; the sync-hint outbox owns its retries.

Backoff for durable outbox retries is full-jitter exponential (1 s initial cap, 300 s maximum
cap) through the shared `outboxRetryDelayMillis` helper. This prevents synchronized retry bursts
across instances after a provider outage.

## Consequences

Callers share explicit resilience profiles and do not invent local retry loops. A database transaction is never held
across a network call, and remote side effects are not described as exactly-once.
