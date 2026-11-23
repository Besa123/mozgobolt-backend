---
type: llm
focus: trace
weight: 1
---

Explains why SELECT ... FOR UPDATE fails for the booking overlap check (phantom: zero rows exist to lock) with a two-transaction interleaving, and recommends a PostgreSQL exclusion constraint (EXCLUDE USING gist with range overlap) or parent-row locking / SERIALIZABLE SSI.
