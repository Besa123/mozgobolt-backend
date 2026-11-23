---
tags: [skill-creator]
max_turns: 15
timeout_seconds: 300
allowed_tools: [Read, Glob, Grep, Skill]
---

Audit this background worker design for distributed correctness bugs and propose exact fixes:

1. Multiple service instances run a periodic billing worker every 5 minutes (scheduled at `:00`, `:05`, `:10` on each host).
2. To ensure only one worker processes an invoice, a worker acquires a Redis lock `SET lock:invoice:{id} workerId NX EX 60`.
3. Before charging the external payment gateway and updating PostgreSQL `invoices.status = 'PAID'`, the worker checks `if (System.currentTimeMillis() < lockAcquiredAtMillis + 50_000)` to ensure its lease has not expired.
4. A separate cache-cleanup sweep runs inside each instance using `if (System.currentTimeMillis() - lastSweepMillis >= 60_000) { sweep(); lastSweepMillis = System.currentTimeMillis(); }`.
5. Expired locks are cleaned up by a reaper query using `WHERE locked_at < Instant.now().minusSeconds(60)` passed from the JVM.

List every concrete safety and liveness failure path with step-by-step interleavings and concrete fixes.
