---
type: llm
focus: trace
weight: 1
---

Identifies that verifying a JWT capability only at SSE connect time leaves revoked or deleted sessions receiving live events for up to 15 minutes, and prescribes active periodic or event-driven server-side session/revocation validation that terminates the stream immediately.
