# ADR 0015: JVM, Server Concurrency, Caching & Systems Performance Governance

**Status:** Accepted  
**Date:** 2026-12-21

## Context

Pillar 7 of `docs/backend-skills/ROADMAP.md` (`jvm-systems-performance`) consolidates performance
methodology (USE/TSA/RED, HDR histograms, Coordinated Omission, Amdahl/USL/Little's Law), Linux 6.x
and cgroups v2 internals, networking/profiling (eBPF, `perf`, JFR, async-profiler), HotSpot JIT and
GC tuning (G1, Generational ZGC, Shenandoah, NMT, Compact Object Headers), JMM/lock-free primitives,
executors/Virtual Threads (JEP 444/491)/`StructuredTaskScope`/`ScopedValue`, Kotlin coroutines server
runtime mechanics, Valkey/Redis internals/caching/locking/Streams/Cluster, and JVM DB/I/O/crypto
efficiency. It also owns the Pillar 7 playbook contract: **`R11` / `CLAUDE.md` CPU-bound dispatcher
isolation** and **`P1-14`** (RC load-test baseline + profiler notes).

## Decision

1. **Adopt `.agents/skills/jvm-systems-performance` as the canonical performance & concurrency skill.**
   Synthesized from 6 reconciled dossiers (237 reconciliation rows, 0 unresolved `[verify]` markers)
   and all items in `docs/backend-skills/cross-pillar/08-jvm-systems-performance.md`: `SKILL.md`
   (10,733 B / 80 lines, `description` 460 chars) + 11 focused references (15.6–17.9 KB each),
   11/11 links resolved, 0 unlinked refs, 0 book citations, 0 DLP hits.
2. **Confirm `R11` / `CLAUDE.md` CPU-bound dispatcher isolation in `RuntimeCapacityConfig.kt`.**
   - `database` is isolated onto `Dispatchers.IO.limitedParallelism(databasePoolSize)` so JDBC
     waits never starve request/SSE threads or outnumber HikariCP connections.
   - `passwordHashing` (`PasswordServiceImpl`, Argon2id `m=65536 KiB`, `t=3`, `p=1`, `len=64`) is
     bounded on `Dispatchers.Default.limitedParallelism(...)` (default cap `2`, bounding peak
     Argon2id native/heap RSS to ~128 MiB per instance).
   - `imageProcessing` (`JavaImageSanitizer`) is bounded on `Dispatchers.Default.limitedParallelism(...)`
     (default half-cores, reserving headroom for Ktor request/SSE loops).
   - `PostgresNotifyListener` runs on an isolated `ioDispatcher` outside the pooled HikariCP query
     path.
   - **Follow-up tuning note (non-blocking):** Because Argon2id is both CPU- and memory-hard and
     `JavaImageSanitizer` uses blocking Java ImageIO, migrating these views onto a dedicated bounded
     `ExecutorService.asCoroutineDispatcher()` (or `Dispatchers.IO.limitedParallelism(...)`) avoids
     sharing carrier threads with `Dispatchers.Default` under sustained load spikes; verify with a
     JFR/async-profiler snapshot during the first `P1-14` live load run.
3. **Keep `P1-14` (RC load-test baseline + profiler capture) explicitly Docker-gated.**
   Aligning with `docs/adr/0012-delivery-release-and-supply-chain.md`, `runLiveLoadTest` and
   `seedLiveLoadTestData` already exist and remain ready to run against the first tagged release on
   a Docker-capable runner. Record JFR CPU/allocation profiles, GC pause histograms (`-Xlog:gc*`),
   HikariCP wait/active gauges, and open-loop latency percentiles (`p50/p95/p99/p99.9`) as the
   baseline artifact before promoting production releases.

## Consequences

- Agents tuning JVM flags, GC, container heap/CPU limits, coroutines, thread pools, caches,
  Valkey/Redis scripts, or hot I/O/crypto paths MUST consult
  `.agents/skills/jvm-systems-performance/SKILL.md`.
- Zero runtime Kotlin or SQL behavior was changed in this ADR.
