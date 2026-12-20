# Sagas, Try-Confirm/Cancel (TCC), 2PC/3PC & Durable Workflows

## 1. Local ACID vs. BASE & Atomic Commitment Hazards
ACID holds strictly inside **one service's database**. Splitting an operation across independent service databases permanently surrenders cross-record atomicity and isolation — distributed workflows obey **BASE** (*Basic Availability*, *Soft State* for in-flight business states, *Eventual Consistency*).

- **Two-Phase Commit (2PC) is blocking uniform consensus:** Unlike majority consensus (Paxos/Raft), atomic commitment requires *unanimous* `Yes` votes — any participant may unilaterally abort — and cannot tolerate Byzantine faults.
  - Phase 1 (`Prepare`): cohorts lock rows, persist undo/redo + `Prepared`, surrender unilateral abort.
  - Phase 2 (`Commit`/`Abort`): coordinator decides and broadcasts.
  - **Two points of no return:** Coordinator crash *after* Phase 1 leaves cohorts locked in an uncertainty window indefinitely; committing cohorts release locks sequentially, breaking isolation during delivery windows. Availability multiplies (`prod(A_i)`).
- **Database-internal 2PC ≠ cross-microservice 2PC:** Cloud Spanner runs 2PC over **Paxos-replicated shards** with bounded TrueTime uncertainty inside one logical SQL database — removing the unreplicated coordinator SPOF. Cross-service 2PC/XA across independent DBs/brokers/HTTP remains an anti-pattern.
- **PostgreSQL 14–18 `PREPARE TRANSACTION` rule:** Keep **`max_prepared_transactions = 0`** unless managed by a consensus-backed external TM with automated orphan reaping. Abandoned prepared transactions hold row/relation locks and pin `VACUUM` `xmin` horizons indefinitely toward wraparound. Every Hot Standby MUST set **`max_prepared_transactions >= primary`** or recovery aborts/pauses.
- **Three-Phase Commit (3PC) fatal flaw:** Adds a `PreCommit` phase + dual-sided timeouts to avoid blocking, assuming a *synchronous, partition-free* network. Under a real WAN/AZ partition, Side A times out in `Prepared` and **commits**, while Side B never saw `PreCommit`, times out, and **aborts** → irreversible **split brain**. Do not deploy 3PC on partitionable networks.

## 2. Unified 8-Pattern Dynamic Quantum Coupling Matrix
Every distributed workflow sits at the intersection of **Communication** (`s`ync/`a`sync), **Consistency** (`a`tomic/`e`ventual), and **Coordination** (`o`rchestrated/`c`horeographed):

| Pattern | Code | Comm | Consistency | Coord | Coupling | Ops Complexity | Resp / Avail | Scale / Elast | Verdict |
|---|---|---|---|---|---|---|---|---|---|
| `Epic Saga` | `sao` | Sync | Atomic | Orch | Very high | **High** | Low | Very low | Avoid (monolith emulation, fragile undo, leaks) |
| `Phone Tag Saga` | `sac` | Sync | Atomic | Chor | High | High | Low | Low | Avoid (unwinds linearly; brittle chains) |
| `Fairy Tale Saga` | `seo` | Sync | Eventual | Orch | High | Very low | Medium | High | Good default when sync call is acceptable |
| `Time Travel Saga` | `sec` | Sync | Eventual | Chor | Medium | Low | Medium | High | Simple one-way sync Pipes & Filters |
| `Fantasy Fiction Saga` | `aao` | Async | Atomic | Orch | **Very high** | High | Low | Low | Avoid (overlapping pending TXs & races) |
| `Horror Story` | `aac` | Async | Atomic | Chor | **Anti-pattern** | Very high | Low | Medium | **BANNED** (out-of-order concurrent undo races) |
| `Parallel Saga` | `aeo` | Async | Eventual | Orch | Low | Low | High | High | **Best for complex high-throughput workflows** |
| `Anthology Saga` | `aec` | Async | Eventual | Chor | Very low | High | High | Very high | **Best for simple linear high-throughput flows** |

*(Original single-DB long-lived-transaction sagas didn't have distributed partial failure; distributed microservice sagas additionally require Transactional Outbox/CDC, idempotent endpoints, semantic locks/countermeasures, and handling non-reversible external side effects.)*

## 3. Orchestration vs. Choreography & State Management
- **Per-workflow orchestrator (never global ESB):** One orchestrator per business workflow (`OrderProcessor`, `ReturnsProcessor`). Hub-and-spoke keeps error/cancellation paths bounded, centralizes retries/timeouts/visibility, and makes workflow status trivially queryable. Trade-offs: potential bottleneck/SPOF (needs active redundancy) and risk of **anemic participant services** — keep entity FSM invariants *inside* participant services!
- **Choreography:** Services react to broadcast events on durable topics/logs. Eliminates central coupling and fits simple linear, low-error flows across multiple teams — **explodes under branching, cancellation, and reassignment paths** (hidden cross-links).
- **Choreography state-management trilemma:** Without an orchestrator, track progress via: (a) *Front Controller* (first service holds state via callbacks → becomes chatty pseudo-orchestrator), (b) *Stateless scatter-gather* query on read (high network cost), or (c) *Stamp Coupling* (embed workflow state in messages — bloated contracts, no live query). Always propagate `correlation-id` + W3C `traceparent` and project a dedicated read-only saga-status view.
- **Selection heuristic:** Single owning team or complex error/branching → **Orchestration** (`Parallel Saga(aeo)` / `Fairy Tale Saga(seo)`). Multi-team, linear, rare errors, max elasticity → **Choreography** (`Anthology Saga(aec)`). Nested hybrid (choreographed outer handoffs, orchestrated inner boundary) works well at org seams.
- **Code-first over visual BPM:** Drag-and-drop GUI BPM tools resist diffs, code review, and automated tests. Express workflows in code (durably checkpointed PG state machine, **Temporal** [MIT/Apache-2.0], **Restate**, or developer-centric **Camunda 8 / Zeebe** [Raft-backed, check licensing]).

## 4. Saga Step Taxonomy, FSM Design & Isolation Countermeasures
- **Business failures ≠ technical failures:** Sagas recover from *business rejections* (insufficient funds, out of stock) via **backward recovery** (new forward compensating action — never erasing history!) and/or **forward recovery** (persistent state + idempotent retry, ops escalation). Technical failures (timeouts, `5xx`) use bounded retries, jitter, circuit breakers, and deadlines.
- **3 step classes & reordering rule:**
  1. **Compensatable** (`T_1..T_{p-1}`): Have undo actions `C_1..C_{p-1}` run in reverse order on failure.
  2. **Pivot transaction** (`T_p`): Go/no-go commit point. Once `T_p` succeeds, the saga *will* run to completion. Pull failure-prone validation/reservation steps *before* `T_p`.
  3. **Retriable** (`T_{p+1}..T_n`): Guaranteed to succeed eventually via idempotent retry (push hard-to-compensate actions like emails, loyalty points, analytics *after* `T_p`!).
- **Lack of isolation countermeasures:** Sagas expose intermediate committed states ("dirty" business reads). Defend via:
  - **Semantic lock** (`PENDING`, `RESERVING`, `dirty` flag blocking conflicting concurrent ops until commit/cancel).
  - **Commutative updates** (additive/subtractive ops where order doesn't matter, guarded by floor checks).
  - **Pessimistic view** (reorder step execution to minimize business risk of abort).
  - **Reread value** (optimistic re-check right before committing compensation).
  - **Version file** (log step operations so concurrent steps reconcile cleanly).
  - **Explicit Saga FSM table:** `(Initiating State, Transition State, Transaction Action)` — e.g., `START -> CREATED -> ASSIGNED -> ACCEPTED -> {COMPLETED | REASSIGN}`, `COMPLETED -> {CLOSED | NO_SURVEY}`, `NO_SURVEY -> CLOSED` (repair state avoids blocking expert on a downed survey service!).
- **Traceability:** Tag service entrypoints participated in workflows (`@Saga(workflows = ["NEW_TICKET", "CANCEL_TICKET"])`) and run CI/CLI code-walkers to compute exact regression scope and blast radius.

## 5. Saga & TCC Edge-Case Correctness (Out-of-Order, Empty Compensation, Suspension)
Every compensatable `T_i` / `C_i` pair MUST handle three distributed anomalies atomically using a persisted per-`(saga_id, step_id)` **phase status table** inside the participant's local DB:

1. **Duplicate delivery (`T_i` or `C_i` retried):** Return the persisted outcome idempotently (`UNIQUE(saga_id, step_id, phase)`).
2. **Empty compensation (`Cancel` arrives before `Try` ever ran or after `Try` rolled back locally):** `C_i` sees no `TRIED` row → **must still succeed AND insert a `CANCELLED` tombstone** (never simply return `404` or no-op silently!).
3. **Out-of-order / hanging `Try` (`Cancel-before-Try` / suspension):** Delayed `T_i` arrives *after* `C_i` already completed. `T_i` checks the status table (same TX, guarded by `UNIQUE(saga_id, step_id)` or `INSERT ... ON CONFLICT DO NOTHING`), observes `CANCELLED` tombstone, **aborts immediately without mutating resources**, and returns aborted status — preventing permanent phantom reservations/charges!

### Try-Confirm/Cancel (TCC) Specific Invariants
TCC splits each participant action into 2 local ACID transactions: **Try** (reserve/freeze resources) → **Confirm** (finalize reserved resources, retriable/idempotent) OR **Cancel** (release reservation, retriable/idempotent).
- **Mandatory debit/reserve-first ordering:** In transfers/allocations, `Try` MUST **debit/reserve funds first** (`A: -$100 frozen`, `C: NOP`). **NEVER credit first in `Try`** — recipient could withdraw/spend unconfirmed funds before `Cancel` fires!
- **Phase status table co-location:** Store saga/TCC phase state (`TRYING`/`TRIED`/`CONFIRMING`/`CONFIRMED`/`CANCELLED`) in the **debit/resource owner's DB** inside the exact same ACID transaction as the balance/reservation mutation. Accept that temporary unbalanced intermediate states (frozen funds not yet credited) are visible to reconciliation jobs — label them explicitly (`PENDING`/`HELD`).
- **Eventual cleanup reaper:** Background sweeper scans expired `TRIED` reservations past saga TTL (via monotonic/DB clock + fencing epoch) and drives idempotent `Cancel` — never strand frozen customer funds forever.
- **Kafka EOS boundary:** Kafka transactions (`read_committed`, `sendOffsetsToTransaction`) cover *only* Kafka-in/Kafka-out. External DB/HTTP/email calls and rolling back already-committed upstream events remain the domain of Sagas + Outbox/Inbox.

## Temptation / Bug -> Exact Failure / Attack Trace -> Sound Fix
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Cross-service 2PC (`Customer` + `PendingEnrollments`) or orphaned PG `PREPARE` | Coordinator stalls post-`YES` → locks hang forever, readers see half-committed state, PG `xmin` pin blocks `VACUUM` until wraparound. | Keep coupled tables in 1 DB ACID TX, or use Saga + Outbox; keep PG `max_prepared_transactions = 0`. |
| 3PC over multi-AZ/WAN link | Partition separates cohorts after `PreCommit`: Side A times out and commits, Side B times out and aborts → irreversible split brain. | Never run 3PC on partitionable networks; use consensus-replicated coordinator or Sagas. |
| `Epic Saga(sao)` emitting analytics event inside `Ticket.complete` | `Survey` fails → `Ticket` compensates `complete -> in-progress`, but `Analytics` already recorded completion; failed compensation deadlocks retries! | Switch to `Fairy Tale(seo)` / `Parallel(aeo)` FSM (`COMPLETED -> NO_SURVEY`) + Outbox + async retry. |
| `Horror Story(aac)` async + atomic + choreographed | Workflow `Alpha` and `Beta` overlap on `X`/`Y`; `Alpha` fails at `Z` → unordered async undos clobber `Beta`'s committed writes. | Ban `aac`. Use `Parallel(aeo)` (orchestrated) or `Anthology(aec)` (simple linear eventual). |
| Uncheckpointed orchestrator crash | Emits `T1` (book flight), crashes before saving progress, restarts, re-emits `T1` → double booking. | Durably checkpoint state + outbound command in 1 ACID TX (Outbox) + idempotent `T_i`/`C_i` endpoints. |
| Empty compensation no-op (`Cancel` finds no `Try` row, returns OK w/o tombstone) | Network delays `Try` → timeout fires `Cancel` (no-ops) → delayed `Try` lands and reserves funds/seat **permanently** (phantom leak). | Persist `CANCELLED` tombstone on empty `Cancel`; `Try` atomically checks tombstone inside same DB TX. |
| TCC credit-first `Try` (`Recipient += $100` before `Sender` confirms) | Recipient immediately withdraws/transfers `$100` → `Sender` fails check → `Cancel` fails due to zero balance → unbacked loss. | **Always debit/reserve first** in `Try`; execute credit only in `Confirm` after pivot commits. |
| Choreography for rich error/refund/backorder flow | `Order->Payment->Fulfillment->Email` grows backward links across all 4 services → hidden coupling, impossible to debug stuck orders. | Use one per-workflow orchestrator for branching/compensations; keep choreography linear. |
| Email/loyalty side effect placed *before* pivot step | Late payment decline triggers rollback → already-sent email/spent loyalty points cannot be undone. | Reorder validation/reserve before pivot; move hard-to-compensate/external effects to **retriable** post-pivot steps. |

## Concrete PostgreSQL / Kotlin Schema & State Machine Anchor
```sql
CREATE TABLE saga_step_log (
    saga_id    uuid        NOT NULL,
    step_id    text        NOT NULL,
    status     text        NOT NULL CHECK (status IN ('TRIED', 'CONFIRMED', 'CANCELLED')),
    updated_at timestamptz NOT NULL DEFAULT now(),
    PRIMARY KEY (saga_id, step_id)
);
-- Inside Try TX (debit/reserve first):
-- INSERT INTO saga_step_log(saga_id, step_id, status) VALUES ($1, $2, 'TRIED')
--   ON CONFLICT (saga_id, step_id) DO NOTHING RETURNING status;
-- 0 rows => SELECT status: if 'CANCELLED' abort (tombstone!); if 'TRIED'/'CONFIRMED' return cached OK.
-- Inside Cancel TX (empty-comp safe):
-- INSERT INTO saga_step_log(saga_id, step_id, status) VALUES ($1, $2, 'CANCELLED')
--   ON CONFLICT (saga_id, step_id) DO UPDATE SET status = 'CANCELLED', updated_at = now()
--   WHERE saga_step_log.status = 'TRIED' RETURNING xmax; -- xmax = 0 => empty comp tombstone (no balance release)
```
- **HTTP & durable execution:** Return `202 Accepted` + status resource URL (`Location`) for async sagas; propagate W3C `traceparent` + `saga_id` + `idempotency_key`; use `Temporal` / `Restate` / PG-backed FSM worker for crash-survivable retries.
