---
type: llm
focus: trace
weight: 1
---

Identifies the composition failure where the upstream Redis subscriber's FIFO DROP_OLDEST buffer can drop a terminal AuctionClosed event during a burst before it ever reaches the downstream per-key conflating AuctionHub, plus the fire-and-forget publisher reordering hazard and volatile Pub/Sub loss requiring epoch fencing and anti-entropy reconciliation.
