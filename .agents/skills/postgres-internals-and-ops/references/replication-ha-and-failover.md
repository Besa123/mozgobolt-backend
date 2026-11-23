# Replication, High Availability, Failover Fencing & Distributed Pitfalls

## 1. Physical Streaming Replication, Slots & Hot Standby

- **Setup & Transport Security:** Create a dedicated least-privilege `REPLICATION` role (`CONNECTION LIMIT` = standbys + 1 for reconnects), restrict `pg_hba.conf` `hostssl replication <repuser> <cidr> scram-sha-256` (or mTLS `cert`), enforce **`sslmode=verify-full`** in `primary_conninfo`, and keep **`sslcompression=0`** (prevents WALSender CPU saturation on bulk writes and CRIME/BREACH side channels). Only `LOGGED` tables replicate (`UNLOGGED` and `TEMPORARY` tables do NOT replicate in PSR or LSR).
- **Redundancy Topology:** Never run production on a single node if RTO matters. Maintain **`>= 2` standbys** (or cascaded streaming replication from Standby 1 to Standby 2 + backup server to offload primary WALSender/I/O) so maintenance or failure of one standby never removes redundancy.
- **Lag Decomposition & Missing-Standby Blind Spot:**
  - **Replication / flush lag (`sent_lsn` -> `flush_lsn`, `write_lag`/`flush_lag`):** Directly determines async **RPO** (data-loss window).
  - **Replay lag (`flush_lsn` -> `replay_lsn`, `replay_lag`):** Determines standby read staleness and failover **RTO**, NOT RPO once WAL is flushed on standby.
  - **Blind spot:** `pg_stat_replication` lists **connected** standbys only! Always left-join **`pg_replication_slots`** (`WHERE NOT active`) so disconnected standbys never vanish from dashboards. Note `pg_isready` (`0`=OK, `1`=rejecting/starting, `2`=no response, `3`=client error) does NOT distinguish primary from standby — pair with `pg_is_in_recovery()`.
- **Replication Slot Disk-Full Defense:** An inactive/lagging slot prevents WAL recycling indefinitely until `pg_wal` fills disk (**primary PANIC**) AND pins `xmin`/`catalog_xmin` (primary bloat).
  - **Mandatory guards:** Always set **`max_slot_wal_keep_size`** (positive MB/GB bounded by disk headroom minus checkpoint space), alert on `pg_replication_slots WHERE NOT active`, configure **`idle_replication_slot_timeout`** on **PG 18+**, and prefer `restore_command` (WAL archive) over persistent slots for flaky/non-critical standbys.
- **Hot Standby Conflicts & `hot_standby_feedback` Trade-Off:**
  - Standby writes fail with `SQLSTATE 25006`. DDL (`ACCESS EXCLUSIVE`), `VACUUM` pruning/truncation, and buffer pins cancel conflicting standby queries with **`SQLSTATE 40001`** (app read paths must retry `40001`; monitor `pg_stat_database_conflicts`).
  - `max_standby_streaming_delay` / `max_standby_archive_delay` trade failover RTO/replay lag against read continuity (never set `-1` on an HA failover standby).
  - **`hot_standby_feedback = on`** ships standby `xmin` back to primary to eliminate `confl_snapshot` cancellations **at the cost of primary table/index bloat**! **NEVER** combine `hot_standby_feedback = on` with long analytical standby queries or large `recovery_min_apply_delay` (route long analytics to a **logical replica**, which has zero Hot Standby recovery conflicts).
  - **Delayed Standby Buffer:** `recovery_min_apply_delay` delays commit-record replay as a human-error shield (`pg_wal_replay_pause()` freezes state for inspection/extraction); before promoting a delayed standby, reset delay, restart, and let replay catch up first.

---

## 2. Synchronous Replication, Standby-First GUCs & Failover Fencing

- **3-Node Minimum for Sync Rep HA:** With 1 primary + 1 sync standby, any standby reboot or network blip **hangs all primary commits indefinitely** (availability becomes worse than a single server!). Always deploy **`>= 3` nodes** with quorum **`synchronous_standby_names = 'ANY 1 (node_b, node_c)'`** (or `FIRST 1 (...)`, set identically on all nodes; directly connected standbys only — never cascading!).
- **`synchronous_commit` Durability vs. Visibility Hierarchy:**
  - `off` (local async, loss window `<= 3 * wal_writer_delay`), `local` (local WAL flush only), `remote_write` (standby OS cache — loses commits if both crash together), **`on` (standby WAL flushed to disk — RPO = 0, does NOT guarantee standby read-after-write visibility!)**, **`remote_apply`** (standby WAL replayed and visible to queries on that sync standby).
  - **Read-Your-Writes Without `remote_apply`:** After committing on primary (with `synchronous_commit >= local`), capture `pg_current_wal_insert_lsn()` and wait on the standby until `pg_last_wal_replay_lsn() >= target_lsn` (handling `40001` conflict retries).
  - **In-Flight Commit Uncertainty:** If primary crashes mid-commit, the client may receive a connection error even though the transaction committed on the promoted standby -> rely on idempotency keys / deterministic business-key lookup after reconnect before retrying.
- **Standby-First `RESTART ALL` Invariant (CRITICAL):** Five `postmaster` GUCs enforce **`primary <= standby`**: `max_connections`, `max_worker_processes`, `max_wal_senders`, `max_prepared_transactions`, and `max_locks_per_transaction`. To **increase** any of them, increase & restart **all standbys first**, verify, then increase & restart primary — otherwise standbys halt WAL replay on the parameter-change record!
- **Switchover, Consensus Fencing, Patroni HA & `pg_rewind`:**
  - Planned switchover: stop primary with `-m fast` (or `-m smart`, **NEVER `-m immediate`**) -> promote standby via `pg_ctl promote` / `pg_promote()`. Check replay pause state via `pg_get_wal_replay_pause_state()` (`not paused`/`pause requested`/`paused`); pausing replay via `pg_wal_replay_pause()` keeps WAL streaming & flushing to standby disk while halting apply as a pre-DDL safety shield.
  - **Ban Homegrown Failover Scripts & Enforce Consensus Fencing:** PostgreSQL **never auto-fences** old primaries. Custom failover scripts routinely promote a lagging replica (losing committed WAL and forking WAL timelines so peer replicas cannot follow without `pg_rewind`) or promote across a network partition while the old primary still accepts writes (**split-brain**). Use proven consensus-backed HA orchestrators: **Patroni** + odd-numbered 3/5-node Raft/etcd quorum or **CloudNativePG** (K8s leases) — prefer DCS-backed quorum over `repmgr` (which lacks a consensus store).
  - Under async Patroni failover, worst-case data loss is bounded by **`maximum_lag_on_failover + write_rate * ttl`**. Set Patroni systemd `OOMScoreAdjust=-1000`, `KillSignal=SIGINT`, `KillMode=process`, use member tags (`nofailover`/`noloadbalance`/`clonefrom`/`nosync`), enforce TLS/mTLS + auth on etcd (`2379`/`2380`) and Patroni REST (`8008`) (**never** disable SELinux or run plaintext DCS), and route clients via multi-host `target_session_attrs=read-write` DSNs, HAProxy REST checks, or `vip-manager`.
  - **Removed Legacy Directives (PG 12–13):** `recovery.conf` and `standby_mode = on` were **removed in PG 12** (use `$PGDATA/recovery.signal` or `standby.signal` + `primary_conninfo` in `postgresql.auto.conf`); `wal_keep_segments` was **removed in PG 13** (use `wal_keep_size` in MB).
  - **Fast Old-Primary Rejoin (`pg_rewind`):** Resyncs only diverged blocks across timeline switch without full `pg_basebackup`; requires **`wal_log_hints = on`** OR **`data_checksums = on`** (drill beforehand).
  - **Kubernetes (CloudNativePG) & Naming Hygiene:** CNPG exposes three `ClusterIP` Services (`<cluster>-rw` primary, `<cluster>-ro` standbys, `<cluster>-r` any instance; expose externally via L4 TCP, never HTTP `Ingress`) and fast volume-snapshot standby cloning. Never name cluster nodes `primary`/`standby` or geographic locations (roles swap on switchover); set `cluster_name` and `primary_conninfo` `application_name` to immutable host/node IDs.

---

## 3. Logical Replication, Split-Node RMW Ban & Multi-Master Guardrails

- **Logical Replication Mechanics (`wal_level = logical`):**
  - Replicates row-level DML + `TRUNCATE` per database; **does NOT replicate DDL, sequences, `UNLOGGED`/`TEMPORARY` tables, locks, or `NOTIFY`**. Subscriber triggers do not fire by default (`session_replication_role = replica`). Revoke non-replication write grants on subscriber replicated tables.
  - Requires **`REPLICA IDENTITY`** (`DEFAULT` PK, `USING INDEX` non-null unique index, or `FULL`) on published tables for `UPDATE`/`DELETE`. Same-instance testing (`CREATE SUBSCRIPTION` between two DBs on one server) deadlocks unless you pre-create the slot manually (`pg_create_logical_replication_slot(..., 'pgoutput')`) and pass `WITH (create_slot = false)`.
  - **Modern PG 14–17 Upgrades:** PG 14 `streaming = on` & PG 16 `streaming = 'parallel'` stream large in-progress transactions before commit (cuts replication lag spikes); PG 15 row filters (`WHERE`) & column lists; PG 16 logical publishing from a physical standby and `origin = none`; **PG 17 failover-safe logical slots** (`sync_replication_slots = on`, `synchronized_standby_slots`, `CREATE SUBSCRIPTION ... (failover = true)`) so CDC/logical subscribers survive physical failover without rebuild, plus **`pg_createsubscriber`** (converts a physical standby directly into a logical replica without full-table network copy).
- **Ban Homemade Bi-Directional Multi-Master Logical Replication:**
  - Wiring native unidirectional publications in both directions fails in production even with PG 16 `WITH (origin = NONE)` (which stops WAL ping-pong loops):
    1. **Global sequence desync:** Sequences are local -> inserting on node B immediately collides on `id = 1` (`23505 duplicate key`).
    2. **Non-replicated DDL crash loops:** Any column rename/DDL on node B without lockstep global coordination throws the apply worker into an infinite exit-code-1 crash/restart loop (`missing replicated column`).
    3. **Mixed-origin initial sync & conflict resolution:** `copy_data` with `origin = NONE` cannot verify row origins, and concurrent conflicting updates have no deterministic conflict-resolution protocol.
  - Only adopt multi-master (using proven native engines such as PGD/Spock) when geo-local writes or extreme zero-downtime upgrade availability strictly justify the operational and application-level complexity.
- **Ban Splitting One Atomic Read-Modify-Write Across Standby + Primary (CAP/PACELC):**
  - Reading an account balance or state from an async read replica (`100`) and writing the computed update to the primary (`90`, then stale-read `+50 -> 150`) silently **loses updates** under replication lag — and `PREPARE TRANSACTION` (2PC) cannot span a read-only standby.
  - Execute every read-modify-write transaction **exclusively on the primary**; offload strictly independent, lag-tolerant read-only queries to standbys (or enforce `remote_apply` / LSN wait when read-your-writes is required).

---

## 4. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Deploying 1 primary + 1 sync standby expecting HA | Single standby reboot or network blip hangs all primary commits indefinitely -> total write outage. | Deploy `>= 3` nodes (`ANY 1 (s1, s2)` or `FIRST 1 (s1, s2)`). |
| Assuming `synchronous_commit = on` gives standby read-after-write visibility | `on` waits for standby WAL disk *flush*, not *replay* -> immediate standby `SELECT` reads stale pre-commit state. | Use `synchronous_commit = remote_apply` (or wait for `pg_last_wal_replay_lsn() >= primary_lsn`). |
| Increasing `max_connections` (or `max_locks_per_transaction`) on primary first | Primary writes WAL parameter-change record -> standbys with lower cap refuse to replay WAL and halt recovery. | Raise & restart **all standbys first**, verify, then raise & restart primary. |
| Leaving `max_slot_wal_keep_size = -1` on physical/logical slots | Offline standby/CDC consumer retains WAL & `xmin` forever -> `pg_wal` fills disk -> primary PANIC + severe bloat. | Set `max_slot_wal_keep_size` (+ PG 18 `idle_replication_slot_timeout`) and alert on `NOT active` slots. |
| Pairing `hot_standby_feedback = on` with long standby analytics or `recovery_min_apply_delay` | Standby pins primary's global `xmin` horizon for hours -> primary `VACUUM` stalls -> catastrophic primary bloat. | Route long analytics to a logical replica (no Hot Standby conflicts) or cap `max_standby_streaming_delay` without `hot_standby_feedback`. |
| Writing custom failover scripts without consensus quorum/fencing | Lagging replica promoted -> lost WAL & diverged timelines break sibling standbys; network partition triggers two-primary **split-brain**. | Use consensus-backed HA orchestrator (**Patroni** + 3/5-node DCS or **CloudNativePG**) with fencing & `pg_rewind`. |
| Wiring native bidirectional logical replication as DIY multi-master | Node B sequence collides on `id = 1` (`23505`); any column rename puts apply worker into infinite crash/restart loop. | Stay single-primary; only adopt proven multi-master engines (PGD/Spock) when geo-local writes strictly demand it. |
| Reading balance on async read replica and writing computed adjustment to primary | Replication lag yields stale read -> overwrites concurrent primary debit -> silent lost update (2PC cannot involve read-only standbys). | Keep all read-modify-write transactions exclusively on primary; use standbys for lag-tolerant reads only. |
