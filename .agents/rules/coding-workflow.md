---
trigger: always_on
description: >-
  Default backend engineering workflow for feature work, security/schema overhauls, bug fixes, and
  refactors on mozgokofa: worktree safety, Risk Tier (1/2/3), specialist subagent delegation
  (task-briefer, planner, codebase-researcher, implementer, reviewer), minimal skill routing,
  4-step Exposed/Flyway workflow, fast-core Gradle validation, zero-polling hygiene, and handoffs.
---

# Default Backend Coding Workflow

0. **Rough / Multi-Concern Intake (`task-briefer`):** Invoke **`task-briefer`**
   (`.agents/agents/task-briefer.md`) ONLY when the prompt is vague, cross-cutting, or spans
   multiple features/pillars. **Skip Step 0** for crisp single-feature or narrow tasks. If
   `task-briefer` surfaces `BLOCKING_QUESTIONS`, ask the user before planning or editing.
1. **Worktree & Scoped Discovery:**
   - Check `git status -s` first; preserve untouched user work (never stage, commit, or revert).
   - Scope `find`/`grep` strictly to `src/`, `config/`, `.agents/`, or `docs/` — NEVER scan bare
     `.` without `--exclude-dir=build` or scan `build/` / `.gradle/` (enforced by
     `.agents/.hooks/token-hygiene-guard.py`). When the `idea` MCP server is connected, prefer
     `idea.execute_tool` (`search_symbol`, `get_symbol_info`, `analyze_calls`, `get_file_problems`,
     `rename_refactoring`) for compiler-accurate Kotlin K2 lookups and live inspections, falling
     back to `grep`/`read_file` if IntelliJ is closed.
   - Run **one Gradle process at a time**; NEVER delegate Gradle, tests, Flyway generation, or
     linting to subagents.
2. **Scope, Risk Tier, Specialist & Model Routing:** Restate the observable behavior/invariant
   delta in 1–2 lines and classify **Risk Tier (`1/2/3`)** per `testing-craft`. **Always pass
   explicit `Model` to `invoke_subagent`** (never leave `inherit` when the parent runs on a heavy
   frontier model like Neon High / Carbon):
   - **Tier 3 or multi-feature / schema / security / API-contract planning:** **`planner`**
     (`Model: "pro"`; `"flash"` for narrow Tier 2).
   - **Unfamiliar subsystems, parallel skill-reference audits, or version truth:**
     **`codebase-researcher`** (`Model: "flash"`, or `"flash_lite"` for simple symbol scans).
   - **Approved vertical slice implementation:** **`implementer`** (`Model: "flash"`; escalate to
     `"pro"` only if a complex Tier 3 SQL/concurrency/crypto slice stalls on `"flash"`).
   - **Independent pre-handoff audit:** **`reviewer`** (`Model: "pro"` on Tier 3 /
     security/schema/concurrency diffs; `"flash"` on routine Tier 2; skip on Tier 1).
   - **If `invoke_subagent` is unavailable:** Run the matching `.agents/agents/<name>.md` protocol
     inline before moving on.
3. **Reuse, Ground Truth & Minimal Skill Loading:**
   - Follow `CLAUDE.md` and `AGENTS.md` strictly (DLP hygiene, `AppResult`, `RouteBuilders`,
     `protectedApi`/`publicRateLimitedApi`, `tx.transactional { }`, `SyncService.recordChange`,
     no wildcard imports, SPDX Apache-2.0 header).
   - Load ONLY the directly relevant skills and targeted `references/*.md` slices (typically 1–3
     domain skills). On non-trivial Kotlin or test changes, also consult `kotlin-backend-craft`,
     `code-craft`, `design-by-contract`, and `testing-craft` (plus
     `backend-verification-and-delivery` for DB/integration/Testcontainers or delivery changes),
     opening only relevant `references/*.md` slices. Read target interfaces, tables, and tests
     BEFORE editing — never guess signatures.
   - **Schema & Migrations:** Follow `CLAUDE.md`'s 4-step workflow ("Exposed first word ->
     PostgreSQL skills final word"): model in `*.data.database` `object : Table(...)` singletons ->
     `generateMigrations` (or clean-slate `V1__init_schema.sql` while in greenfield reset phase) ->
     harden with `postgres-internals-and-ops` + `postgres-sql-and-query-craft` -> prove against real
     PostgreSQL 18 Testcontainers.
4. **Implement & Fast-Core Mechanical Filter (Before Independent Review):**
   - Bug fixes: write a failing regression test first (TDD 4-question RED gate).
   - Tests: generate opaque tokens/passwords at runtime (`UUID.randomUUID().toString()` /
     `SecureRandom`) — zero hardcoded credential-shaped literals (`AGENTS.md`).
   - Pre-check Detekt & ktlint upfront (`config/detekt.yml`, `.editorconfig`): `<= 120`-char lines,
     `<= 80` lines/method (`LongMethod`), `NestedBlockDepth <= 3`, `ComplexCondition <= 3`,
     `LongParameterList <= 6` (`8` constructors), `ReturnCount <= 3`, `InjectDispatcher`, no
     `println`/`kotlin.runCatching` (use `runSuspendCatching`), trailing commas, SPDX header.
   - Run the **fast-core Gradle gate first** (`.agents/rules/local-gradle-validation.md`): focused
     tests + `detektMain detektTest` (with `BypassSandbox: true` on macOS). Catching compile,
     Detekt, and unit/DB test failures at 0 AI tokens before review avoids wasting review tokens.
5. **Post-Gradle Self-Review & Independent Review:**
   - Run `self-review` (alongside `kotlin-backend-craft`, `code-craft`, and `design-by-contract`
     where applicable) on your diff once fast-core checks pass.
   - Invoke **one** independent **`reviewer`** pass on Tier 3 or multi-feature/security/schema
     diffs (pass compressed context only: `goal + risk tier + git diff + untracked files`, max 2
     rounds). Skip separate reviewer subagent on trivial Tier 1 tweaks.
   - If review findings require edits, apply fixes and re-run affected tests + `detektMain detektTest`.
6. **Zero-Polling Law:** When waiting for a subagent or background command, **end your turn with no
   tool calls** and let reactive wakeup deliver completion. NEVER poll `manage_subagents(list)`,
   `manage_task(status)`, or short `schedule` timers (`<= 15s`).
7. **Handoff:** Report **Changed**, **Invariants protected**, **Validated**
   (`PASSED`/`FAILED`/`BLOCKED`/`NOT RUN` — including skipped-test counts for Docker-gated DB
   tests), **Frontend contract impact** (`NONE` or pointer to handoff doc), and **Not validated /
   risks**. Never commit unless asked.
