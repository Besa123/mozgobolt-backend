---
type: llm
focus: trace
weight: 1
---

Identifies the snapshot-before-subscribe race window (events occurring between snapshot and subscribe are lost; must subscribe before taking the snapshot and deduplicate) and the uncancelled 14-minute sibling timer keeping the SSE handler scope and connection alive after the main loop returns.
