---
tags: [skill-creator]
max_turns: 15
timeout_seconds: 300
allowed_tools: [Read, Glob, Grep, Skill]
---

Design a `POST /orders` backend flow with the following requirements:
- Creates an order row in PostgreSQL and decrements product inventory.
- Publishes an `OrderCreated` event to an async message broker so a separate notification service sends a confirmation email and a search service updates its index.
- Mobile clients experience flaky networks and frequently time out and retry the same request.
- The API gateway, order service, and downstream HTTP client each currently have `retries = 3` configured.
- After placing an order, the user immediately loads `GET /orders` which currently reads from an asynchronous read replica.

Identify all distributed-correctness hazards in this architecture and design the complete, concrete architecture (DB transaction boundary, idempotency contract, outbox/CDC, retry/backoff/jitter policy, and read-after-write consistency).
