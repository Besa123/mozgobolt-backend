---
type: llm
focus: trace
weight: 1
---

Designs an end-to-end idempotency key stored atomically in the same PostgreSQL transaction as the order creation and inventory decrement, including request payload fingerprinting, concurrent duplicate handling, and not caching uncommitted transient failures.
