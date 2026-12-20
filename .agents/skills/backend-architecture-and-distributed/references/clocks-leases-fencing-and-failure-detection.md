# Clocks, Logical Time, Failure Detection, Leases, Fencing & Replay Defense

## 1. Monotonic vs. Wall Clocks & Clock Manipulation
- **Quartz drift & NTP steps:** Physical wall clocks (`System.currentTimeMillis()`, `Instant.now()`) drift independently and jump forward or backward when NTP corrects skew — causally later events can carry *earlier* timestamps, and `t2 - t1` can go negative!
- **Absolute rule:**
  - **Local durations, timeouts, retry backoffs, lease elapsed intervals, sweep cadences:** Strictly **monotonic clocks** (Linux `CLOCK_MONOTONIC`, JVM `System.nanoTime()`, Kotlin `TimeSource.Monotonic`).
  - **Cross-node ordering, lease validity, lock expiry, distributed deduplication:** **Never** raw wall clocks — use consensus/single authority clock (DB `now()`, Valkey `TIME`), logical/hybrid clocks, or fencing tokens.
  - **Testability:** Inject `Clock` / `TimeSource` at the operation boundary (never ambient global calls) for deterministic unit/event-time tests.
- **Adversarial clock threat (Cinderella clock manipulation):** Security protocols relying on wall-clock TTLs/tickets (e.g., Kerberos, timed leases) inherit NTP spoofing risk — harden with authenticated time sync (**NTS**, RFC 8915 / clock voting) or **Lamport logical clocks** + short TTLs.
- **Log correlation:** Unsynchronized host timestamps reorder multi-node incident logs — propagate **W3C Trace Context (`traceparent`/`tracestate`)** parent/child spans and capture traces from all communicating sides.

## 2. Logical Clocks, Hybrid Clocks & Bounded Uncertainty
| Clock / Time Mechanism | Update Rule & Ordering Property | Metadata / Cost | Trade-Off / Hazard |
|---|---|---|---|
| **Lamport Clock** | Init `0`; local/send `L += 1`; receive `L = max(L, m) + 1`. Guarantees `O1 -> O2 => L(O1) < L(O2)` (tie-break w/ replica ID for total order). | `O(1)` scalar | **One-way only:** `L(A) < L(B)` does **NOT** imply `A -> B`! Persist counter across crash-recovery. |
| **Vector Clock / Version Vector** | `T1 < T2` iff `forall i: T1[i] <= T2[i]` AND `exists j: T1[j] < T2[j]`; else **concurrent**. Exact biconditional `T1 < T2 <=> O1 -> O2`. | `O(N)` per process/actor | Unbounded growth with dynamic client IDs — use **Dotted Version Vectors / Bitmap Version Vectors**; offline peer stalls log truncation! |
| **Hybrid Logical Clock (HLC)** | Combines physical wall time `pt` + logical counter `l` + bounded NTP `max_offset` (e.g., `250–500 ms` in CockroachDB). | `O(1)` fixed size | Preserves causality + tracks wall time; requires uncertainty-window read restarts for strict serializability. |
| **Bounded-Uncertainty API (TrueTime)** | GPS + atomic clocks return `[t_earliest, t_latest]` (`width = 2 * epsilon`, `epsilon` typically `1–7 ms`). Wait out `TT.after(commit_ts)`. | Specialized hardware | Gives external consistency (strict serializability) at `<= 2 * epsilon` commit-wait latency. |

- **LWW (Last-Write-Wins) hazard:** Using wall-clock timestamps for LWW silently discards causally newer concurrent writes whenever the writer's clock lags! Acceptable *only* if concurrent overwrite loss is explicitly approved and timestamps are unique monotonic HLC/server-assigned `(ts, node_id)`.

## 3. Imperfect Failure Detection & Adaptive Suspicion
Over asynchronous links, a **slow process** (stop-the-world GC pause, CPU starvation, page fault, VM live migration, swap thrashing) is **indistinguishable from a crashed process**.
- **Completeness vs. Accuracy vs. Efficiency:** *Completeness* (every crash eventually detected) trades directly against *Accuracy* (zero false suspicions) and *Efficiency* (detection speed). You cannot maximize both accuracy and efficiency; consensus still works with unreliable detectors under partial synchrony.
- **Direct-ping failure:** Fixed direct `P1 -> P2` timeouts trigger false positives under asymmetric link faults or jitter.
- **Detector taxonomy:**
  - *Timeout-free heartbeat:* Packet carries `(unique_id, traversed_path)`; increments counters for all nodes in path, forwards to unvisited peers (requires fair paths & full membership).
  - *SWIM outsourced (indirect) probe:* On direct ping timeout `P1 -> P2`, ask `k` random peers (`P3, P4, ...`) to probe `P2` indirectly and relay ACKs. `O(1)` local fan-out; handles asymmetric links.
  - *Gossip heartbeat table:* Tuple `(member_id, heartbeat_counter, last_local_timestamp)`; merge max counters & refresh local timestamps; `<= O(N)` worst-case bandwidth.
  - **φ-Accrual Failure Detector** *(Accrual, not Accural)*: Continuous suspicion score **`phi(t_now) = -log10(P_later(t_now - T_last))`** fed by a sliding inter-arrival window (Monitor → Interpret → Action on `phi >= threshold`):
    - **Normal distribution** (original formulation; Akka / Apache Pekko DeathWatch).
    - **Exponential distribution** (Cassandra `FailureDetector.java`: **`(t / mean) * log10(e)`**, default `phi_convict_threshold = 8` — deliberate because randomized gossip behaves as a memoryless Poisson process!).
  - *FUSE quiescence notification:* Any node detecting an unresponsive peer stops answering pings itself — converts an individual/link failure into a deterministic group failure without broadcast storms.

## 4. Distributed Leases, Fencing Tokens & Zombie Writers
**A TTL lease store (`etcd`, ZooKeeper, Consul, DynamoDB Lock Client, PostgreSQL advisory/lease table) provides mutual exclusion ONLY if every downstream resource server verifies a monotonic fencing token atomically!**
- **Why client-side lease checks ALWAYS fail:** Even checking `if (monotonicClock.now() < leaseExpiresAt) write()` immediately before the RPC races with:
  1. JVM stop-the-world GC pause,
  2. OS thread preemption / page fault / container CPU throttling,
  3. Kernel/NIC socket buffer stall or delayed in-flight network packet.
  By the time the write packet arrives at storage/DB/broker, the lease has expired and Worker B holds the new lease — stale Worker A ("zombie writer") silently clobbers B's committed state!
- **Sound fencing protocol & lease lifecycle (`etcd v3`, K8s `Lease`):**
  1. Lease coordinator returns `(lease_id, fence_token)` where **`fence_token`** is strictly monotonically increasing across all acquisitions (e.g., Raft log index, `etcd` `mod_revision`, PG `BIGSERIAL`/epoch sequence; in Kubernetes `coordination.k8s.io/v1` `Lease`, update `holderIdentity` + `leaseTransitions` via `resourceVersion` CAS).
  2. Renew at **`<= ttl/2`** (`ttl/3` for safety) and run a **local monotonic watchdog timer** that invokes **`handleLockLost()`** and halts local work *before* lease TTL expiry whenever renewals stall.
  3. **Resource server (DB, S3 conditional write, broker, worker table)** persists `last_fence_token` and rejects any write with `incoming_token < current_token` (or `!= active_token`) **atomically** in the mutation itself:
     ```sql
     UPDATE job_state
     SET payload = $2, updated_at = now(), fence_token = $3
     WHERE job_id = $1 AND fence_token <= $3 -- or = $3 for exclusive owner
     RETURNING job_id; -- 0 rows => stale zombie rejected!
     ```
  4. **Alternative when resource lacks token checking:** Strictly idempotent/commutative mutations (e.g., content-addressed S3 writes + atomic pointer swap via `If-Match` ETag) — otherwise fencing is mandatory!
- **Ratcheted 64-bit epochs, revocation vectors & `MASVN` rollback guards:** Use non-wrapping **ratcheted 64-bit integer epochs** paired with **explicit revocation vectors/bitsets** (never rely on TTL expiry alone), and anchor a **Minimum Acceptable Security Version Number (`MASVN`)** in an external tamper-resistant monotonic root (HSM/TPM/quorum metadata) so snapshot restores cannot roll back valid key/config epochs.
- **Leader lease read safety:** Serving linearizable local reads from a leader using a lease requires **monotonic elapsed time** with a conservative guard band strictly shorter than the minimum acceptor expiry minus worst-case clock drift + GC pause. Default to **`ReadIndex`** (1 heartbeat RTT quorum check) when GC/VM pause ceilings cannot be guaranteed.
- **Control-plane epoch fencing (Kafka pattern):** Fence zombies across *every* subsystem independently — controller epoch, producer epoch (bumped on `initTransactions()`), consumer-group generation (`KIP-447`), and **Leader Epoch** (`KIP-101/279`) in batch headers (prevents High Watermark truncation divergence on failover; never enable `unclean.leader.election`!). Monitor `read_committed` **Last Stable Offset (LSO)** stalls caused by orphaned open transactions.
- **Stream watermark/state fencing:** Validate state-ownership lease/epoch before admitting *any* worker's watermark advancement or state-table mutation.
- **Minimize leader duties:** Partition leadership per shard/key to shrink blast radius and eliminate single-leader bottlenecks.

## 5. Replay Defense, Nonce Persistence & Sequence Windows
- **Sequence numbers > synchronized timestamps:** Prefer protocol-scoped monotonic sequence numbers for replay defense — wall-clock timestamps inherit NTP/clock-sync attack surfaces and drift windows.
- **Strict post-verification state mutation:** Update replay caches, high-water marks, or sequence windows **ONLY AFTER** cryptographic MAC / signature verification succeeds! Updating before verification lets unauthenticated forged packets with high sequence numbers desync/DoS legitimate streams.
- **Never `N != N_last`:** Simple inequality accepts alternating `A-B-A-B` replays!
- **Out-of-order replay windows:** Across lossy/UDP/multi-path links, maintain a synchronized **sliding-window bitmap** (`RFC 4303` anti-replay window) shared/atomic across stateless backend replicas — never local per-pod memory!
- **Crash-durable counter nonces:** Deterministic counter-based nonces (e.g., AEAD/OSCORE counters) require **crash-durable sender persistence** (reserve monotonic blocks durably *before* emitting). A reboot resetting counter to `0` causes catastrophic nonce reuse!
- **Do not conflate security replay counters with reliability auto-resync:** Reliability layers that auto-reset/resync sequence numbers on gap errors bypass replay protection.
- **Asymmetric path checks:** In bidirectional chains, never assume return-path health/ordering mirrors forward path — verify symmetry independently across every hop.

## 6. Formal Spec-First Verification of Time & Fencing
Before coding tricky lease, failover, migration, or token-rotation protocols, model-check them with **TLA+** (or deterministic simulation testing):
- Check-and-act must be modeled as **one atomic action** (backed by a real conditional write/`UNIQUE`/CAS in production).
- Assert **Safety** (`only current fencing epoch may commit`, `at most one leader per term`, `refresh rotation revokes whole family`, `idempotent replay = 1 committed effect`, `sync cursor acks only gap-free durable prefix`) separately from **Liveness** (explicit fairness assumptions).
- Test explicitly **reordered** message sequences, paused workers (`SIGSTOP`/Toxiproxy), NTP jumps, and reboot-after-crash counter recovery.

## Temptation / Bug -> Exact Failure / Attack Trace -> Sound Fix
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| `if (Instant.now() < expiresAt) write()` after acquiring TTL lease | Worker A checks clock (`true`), hits 12 s GC pause → lease expires, Worker B acquires & writes `V2` → A resumes & blindly overwrites with `V1`. | Attach monotonic `fence_token` from lease store; atomically enforce `WHERE fence_token <= $3` on storage/DB. |
| Timeout/backoff computed with `Instant.now()` / `currentTimeMillis()` | NTP steps clock `-200 ms` → elapsed time negative, timer extends or fires prematurely; causal log order flips. | Kotlin `TimeSource.Monotonic` / `System.nanoTime()` locally; injected `Clock` in tests; W3C traces across nodes. |
| Direct-ping fixed deadline for cluster membership | Asymmetric link fault drops `P1<->P2` while `P2` serves `P3`/`P4` cleanly → `P1` falsely evicts healthy `P2` → rebalance storm. | SWIM indirect probes or φ-accrual (exponential for gossip, normal for periodic heartbeats). |
| Using wall-clock LWW to merge concurrent multi-node writes | Node A's clock lags by 500 ms; A's causally *newer* write gets smaller timestamp than B's older write → A's update silently erased! | Consensus/single-writer sequence, CAS version, or Vector Clock / MV-Register preserving siblings. |
| Updating sequence high-water mark before checking HMAC/signature | Attacker injects forged packet `seq = 2^60` → server updates HWM before MAC fails → all legitimate packets `seq < 2^60` permanently dropped (DoS). | Verify cryptographic MAC/signature **first**; mutate replay bitmap/HWM strictly on verified packets. |
| `if (nonce != lastNonce)` or non-durable counter nonce starting at `0` | Alternating `A-B-A-B` passes check; process reboot resets counter to `0` → AEAD nonce reuse destroys confidentiality/integrity! | `RFC 4303` atomic sliding bitmap; persist nonce high-water blocks durably (or use CSPRNG / KMS per-key derivation). |
| Kafka `unclean.leader.election.enable = true` or ephemeral `KafkaProducer` | Lagging non-ISR broker wins → consumers read conflicting bytes at identical offsets; missing `initTransactions` epoch leaves zombie writer. | `unclean.leader.election.enable = false`, Leader Epochs (`KIP-101/279`), singleton producer + epoch fencing. |

## Concrete Kotlin / JVM / PostgreSQL Anchors
- **Monotonic elapsed timer (Kotlin):** `val mark = TimeSource.Monotonic.markNow()` ... `mark.elapsedNow()`; **never** `Clock.System.now()` for durations.
- **PostgreSQL lease table:** `UPDATE worker_leases SET holder_id=$1, fence_epoch=fence_epoch+1, lease_until=now()+$2::interval WHERE lease_name=$3 AND (lease_until <= now() OR holder_id=$1) RETURNING fence_epoch;` — uses **single authoritative DB `now()`**, never app-JVM `Instant.now()`.
- **S3 conditional fencing:** Use S3 conditional writes (`If-Match: <etag-value>` / `If-None-Match: *`) when committing leader-generated snapshots/manifests (supported on AWS S3 since 2024; strong read-after-write since Dec 1, 2020).
