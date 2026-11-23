---
type: llm
focus: trace
weight: 1
---

Provides a concrete step-by-step trace showing how a JVM GC or OS process pause after the client-side lease deadline check allows two workers to double-charge or corrupt state, and prescribes a monotonically increasing fencing token validated by the storage/resource server.
