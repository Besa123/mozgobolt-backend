---
type: llm
focus: trace
weight: 1
---

Identifies the 3^3 = 27x multi-layer retry amplification hazard and prescribes retrying at a single layer with capped exponential backoff and jitter, and specifies a concrete read-your-writes solution (leader routing or LSN/version cursor) for GET /orders on the async read replica.
