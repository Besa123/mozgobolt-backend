# Replication, Consistency Models, Caching, Partitioning, and Tail Latency

Grounded in Kleppmann (DDIA Ch. 1, 5, 6, 9, 12) and van Steen & Tanenbaum (Ch. 1, 5, 7).

Use this reference whenever designing or auditing read replicas, multi-instance caches, derived views, client-facing read-after-write flows, quorum stores, sharding/partitioning, fan-out, or latency/capacity bottlenecks.

## Table of Contents

1. [Data-centric consistency models](#1-data-centric-consistency-models)
2. [Client-centric consistency models and implementations](#2-client-centric-consistency-models-and-implementations)
3. [Replication and failover hazards](#3-replication-and-failover-hazards)
4. [Leaderless quorums and their hidden edge cases](#4-leaderless-quorums-and-their-hidden-edge-cases)
5. [Caching, leases, and derived views](#5-caching-leases-and-derived-views)
6. [Partitioning, hotspots, and secondary indexes](#6-partitioning-hotspots-and-secondary-indexes)
7. [Tail-latency amplification and the utilization queueing cliff](#7-tail-latency-amplification-and-the-utilization-queueing-cliff)

---

## 1. Data-centric consistency models

From strongest to weakest (van Steen Ch. 7.2; DDIA Ch. 5, 9):

| Model | Guarantee | Cost / trade-off |
|---|---|---|
| **Linearizability** | Single-copy real-time recency: once a write completes (or any read observes it), every later read sees that value or newer. | High coordination latency; unavailable on minority side of partition. |
| **Sequential consistency** | All processes observe one common global order preserving each process's own program order (no real-time bound). | Still requires global ordering; **not compositional** across independent objects. |
| **Causal consistency** | Causally related operations (`a → b`) are seen in the same order everywhere; concurrent writes may be seen in different orders. | Strongest model achievable with high availability during partitions; requires causal metadata (e.g., version/offset dependencies). |
| **Continuous consistency (Conits)** *(van Steen Ch. 7.2)* | Bounds staleness explicitly along 3 axes for a consistency unit (*conit*): **numerical deviation**, **staleness age**, and **ordering deviation** (uncommitted ops). | Turns vague "eventual consistency" into explicit, measurable SLAs (e.g., "stale by at most 30s"). |
| **Eventual consistency** | If writes stop and communication heals, replicas eventually converge. | **No time bound**, no recency, no read-your-writes, no monotonic reads unless layered on top! |

**Engineering rule:** Never stop at "it's eventually consistent." Specify the **conit** (what state), the **maximum acceptable staleness/divergence**, and the **convergence/repair mechanism**.

---

## 2. Client-centric consistency models and implementations

When a user interacts with multiple backend instances, read replicas, or asynchronous derived views, guarantee the specific client-centric properties the UX/domain needs (van Steen Ch. 7.3; DDIA Ch. 5, 12):

| Guarantee | What breaks without it | Concrete implementation mechanisms |
|---|---|---|
| **Read-Your-Writes** *(read-after-write)* | User saves profile/item, reloads page, and their own change disappears (read hit a lagging replica/cache). | (1) Route user's own mutable-entity reads to the leader; (2) Route to leader for a short window (e.g., 1 min) after their write; (3) **Best (general):** return the write's **logical timestamp / WAL LSN / sync cursor** to the client, and wait/route subsequent reads until the replica/view reaches `>= cursor`. (For cross-device users, track the cursor centrally per user.) |
| **Monotonic Reads** | User refreshes twice and time goes backward (first read hit fresh replica 1, second hit lagging replica 2). | Pin the client/session to one replica (with re-pinning on failure), or carry the client's `lastSeenVersion`/`cursor` and reject/wait on any replica behind it. |
| **Monotonic Writes** | Two sequential edits by the same user apply out of order (`v2` then `v1`), reverting the newer edit. | Route a client's writes to one leader/partition in order, carry previous write sequence/version (CAS), or serialize per entity key. |
| **Writes-Follow-Reads** *(session causality)* | User replies to a comment they just saw, but their write lands on a replica that hasn't received the original comment yet. | Attach the causal dependency version/cursor read by the client and enforce delivery/application order at the writer/replica. |
| **Consistent Prefix Reads** | Observer sees an answer before the question because partitioned/replicated streams arrived out of causal order. | Keep causally related writes in the same partition/log or attach explicit causal dependencies (Lamport/vector/offset metadata). |

---

## 3. Replication and failover hazards

Single-leader replication (synchronous, semi-synchronous, or asynchronous) hides critical failure modes during leader failover (DDIA Ch. 5):

1. **Async write loss on failover:** A leader crashes before streaming recently committed writes to the promoted follower. The new leader never had those writes; when the old leader rejoins, its conflicting writes are discarded.
2. **Cross-system identifier collision after failover (the classic MySQL/Redis failure pattern, DDIA Ch. 5):**
   - Old DB leader generated auto-increment IDs `1001..1005` and wrote corresponding entries into an external cache/store (e.g., Redis) keyed by that ID.
   - Old leader crashed before replicating `1001..1005`. Promoted follower starts generating new rows reusing IDs `1001..1005` for **different users/records**, silently colliding with the old Redis entries and leaking private data across accounts!
   - **Rule:** Never rely on auto-increment IDs surviving async failover as collision-free cross-store keys without fencing/globally unique IDs (UUIDv7/UUIDv4) or synchronous durability + cache invalidation/versioning.
3. **Split brain:** Both the old (briefly paused/partitioned) leader and the newly promoted leader accept writes simultaneously, causing unrecoverable divergence. Prevent with strict fencing/demotion (STONITH, quorum leases, epoch tokens).
4. **False failovers from aggressive timeouts:** Short health-check timeouts during load spikes trigger unnecessary failovers that worsen congestion.

---

## 4. Leaderless quorums and their hidden edge cases

For \(n\) replicas with write quorum \(w\) and read quorum \(r\), the textbook rule \(w + r > n\) (and \(w > n/2\) for overlapping writes, van Steen Ch. 7.5) is **NOT sufficient for linearizability or even freshness**!

DDIA Ch. 5 documents six concrete ways even \(w + r > n\) returns stale data:

1. **Sloppy quorums & hinted handoff:** Writes go to temporary non-home nodes during a partition, so read and write sets no longer overlap until handoff completes.
2. **Concurrent writes:** Without a total order, replicas apply concurrent writes in different orders (and wall-clock LWW silently drops data).
3. **Concurrent read and write:** A write reaches only some replicas before a concurrent read completes, leaving the read indeterminate.
4. **Partial write failure without rollback:** A write succeeds on 1 of 3 nodes (`w = 2` fails and reports error to client), **but the 1 node does NOT roll back**—subsequent reads may suddenly surface the "failed" write!
5. **Node restored from an older replica:** A node that held the new value fails and is restored from a stale copy, dropping the replica count with the new value below \(w\).
6. **Edge timing without read-repair synchronization:** Two sequential reads can see new then old (violating monotonic reads and linearizability) unless readers also perform synchronous read-repair before returning.

**Anti-entropy rule:** Read repair alone never heals cold/rarely-read keys—always pair with background anti-entropy reconciliation.

---

## 5. Caching, leases, and derived views

Caches and in-memory projections are **replicated state** with all the consistency hazards of replication (van Steen Ch. 7.4–7.6):

- **TTL is bounded staleness, NOT consistency.** Never cache security-critical state (permissions, revoked sessions, ownership) behind an un-invalidated long TTL unless that staleness window is explicitly accepted in the threat model.
- **Cache-aside race condition:**
  ```text
  T1 (reader): cache miss -> reads DB value V1
  T2 (writer): updates DB to V2 -> deletes cache key
  T1 (reader): writes stale V1 into cache -> cache serves stale V1 until TTL!
  ```
  **Fixes:** Use **versioned keys** (immutable content-addressed/version-tagged keys—changing content changes the key, eliminating invalidation races!), compare-and-set/lease tokens on cache fill, or ordered CDC/log-driven cache updates.
- **Push vs. Pull vs. Leases (van Steen Ch. 7.4):**
  - **Push (invalidation/update):** low staleness, but origin must track subscribers and can be overwhelmed by high fan-out or write-heavy workloads.
  - **Pull (polling/conditional GET):** stateless origin, scales easily, higher staleness and wasted polls.
  - **Leases:** server promises invalidation notifications for a bounded lease duration; lease expiry must account for clock skew and network delay.
- **Cache stampede / thundering herd:** When a hot key expires, hundreds of concurrent misses hammer the DB simultaneously. Mitigate with request coalescing (single-flight), probabilistic early refresh, or stale-while-revalidate.

---

## 6. Partitioning, hotspots, and secondary indexes

Key invariants from DDIA Ch. 6:

- **Never partition with `hash(key) mod N`:** Adding or removing one node remaps almost every key, causing massive data movement and cache misses. Use fixed many-partitions (virtual nodes), consistent hashing, or dynamic range splits.
- **Guard against skewed / hot keys:** Hashing distributes uniform keys well, **not** celebrity/hot keys (e.g., one popular entity or current-timestamp bucket). Mitigate with bounded key salting (splitting the hot key across \(k\) sub-keys and fanning-in on read) or hybrid fan-out isolation (DDIA Ch. 1 Twitter timeline: push for normal users, pull-merge for high-fanout accounts).
- **Local vs. Global secondary indexes:**
  - **Local (document-partitioned):** fast local writes, but reads scatter/gather across **all** partitions (tail-latency amplification!).
  - **Global (term-partitioned):** fast single-partition reads, but writes touch multiple partitions and are usually updated **asynchronously** (index lags primary writes).
- **Rebalancing hazard:** Automatic rebalancing triggered by false failure detection can saturate network/disk and cascade an overload into a total outage. Throttle rebalancing transfers and keep ownership handoffs versioned and fenced.

---

## 7. Tail-latency amplification and the utilization queueing cliff

Two mathematical laws from DDIA Ch. 1 and van Steen Ch. 1.2 that govern real backend reliability:

1. **Utilization queueing cliff (van Steen Ch. 1.2):** In any queueing system, wait time scales roughly as \(\frac{1}{1 - \rho}\) where \(\rho\) is utilization. Pushing CPU, DB connection pools, thread pools, or Redis buffers near 90–100% does **not** degrade latency smoothly—it causes sudden, non-linear queueing blowups and timeout cascades. Keep sustained utilization well below saturation and enforce bounded queues + load shedding.
2. **Tail-latency amplification (DDIA Ch. 1):** If a single user request fans out to \(k\) parallel backend/shard calls and waits for all of them, its latency is the **maximum** of the \(k\) calls. Even if each individual call has a 99% chance of being fast (`p99`), the chance that at least one of \(k = 50\) calls hits the slow tail is \(1 - 0.99^{50} \approx 39.5\%\)!
   - **Rules:** Measure **p95 / p99 / p999** client-side (never average percentiles across hosts—aggregate histograms); bound parallel fan-out; isolate slow/CPU-heavy work from latency-sensitive paths; enforce end-to-end deadlines; test under realistic skew and open-loop load (so load generators don't artificially hide queueing delay!).
