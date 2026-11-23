---
type: llm
focus: trace
weight: 1
---

Explains why PostgreSQL REPEATABLE READ (Snapshot Isolation) allows write skew on the on-call roster (both transactions read count = 2 and update disjoint rows) and provides a concrete fix (locking the shift parent row or active rows FOR UPDATE with proper snapshot timing, or SERIALIZABLE isolation with full-transaction retry on SQLSTATE 40001).
