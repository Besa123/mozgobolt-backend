---
type: llm
focus: trace
weight: 1
---

Replaces the dual write (DB + broker) with a transactional outbox inside the same database transaction (or log-based CDC) paired with idempotent consumers, and explains both reordering and crash-between-writes failure modes of dual writes.
