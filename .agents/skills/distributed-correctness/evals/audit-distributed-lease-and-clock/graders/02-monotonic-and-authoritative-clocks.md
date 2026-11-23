---
type: llm
focus: trace
weight: 1
---

Identifies both clock flaws: (a) using wall-clock System.currentTimeMillis() for local elapsed sweep intervals breaks on backward NTP steps and should use a monotonic clock, and (b) passing JVM Instant.now() for shared expiry comparisons introduces cross-node clock skew and should use a single authoritative clock (such as database NOW()) plus fencing.
