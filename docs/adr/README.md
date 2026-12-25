# Architecture Decision Records

An ADR records only a **non-obvious, costly-to-reverse choice** so future developers and agents do not accidentally
simplify it away. Routine patterns already covered by `README.md`, `CLAUDE.md`, or `ARCHITECTURE.md` do not need an ADR.

Keep each record short: **Status, Context, Decision, Consequences**. Use the next available four-digit number.

## Decisions

- [0004 — Refresh-token family rotation](0004-refresh-token-family-rotation.md)
- [0006 — Durable sync outbox and cursor pull](0006-multi-device-sync-outbox-and-cursor-pull.md)
- [0011 — TIMESTAMPTZ and InstantTimestamptzColumnType for instant storage](0011-timestamptz-for-instant-storage.md)
- [0013 — Observability & SRE: correlation IDs, auth SLO, data-safety gauges, version label](0013-observability-sre.md)
- [0014 — Architecture, erasure, and retention](0014-architecture-erasure-and-retention.md)
- [0015 — JVM systems performance and concurrency](0015-jvm-systems-performance-and-concurrency.md)

Cross-cutting Slices A1–A7 security controls, threat-model updates, and the 22-table retention/erasure matrix are
maintained in [../threat-model-and-sdr.md](../threat-model-and-sdr.md),
[../data-retention-and-erasure-matrix.md](../data-retention-and-erasure-matrix.md), and
[../runbooks/network-and-realtime-ops-checklist.md](../runbooks/network-and-realtime-ops-checklist.md).
