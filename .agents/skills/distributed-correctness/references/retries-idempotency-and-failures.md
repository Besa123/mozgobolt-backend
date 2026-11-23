# Retries, Idempotency, Failure Semantics, 2PC, and Consensus

Grounded in van Steen & Tanenbaum (Ch. 8), Kleppmann (DDIA Ch. 1, 7, 8, 9, 12), and AWS Builders' Library (*Timeouts, retries, and backoff with jitter*; *Making retries safe with idempotent APIs*).

Use this reference whenever designing or auditing mutating APIs, idempotency stores, HTTP/RPC clients, retry policies, timeouts, background workers, failure detection, distributed transactions, or leader-election/coordination services.

## Table of Contents

1. [Five RPC/request failure classes](#1-five-rpcrequest-failure-classes)
2. [Delivery semantics and the End-to-End Argument](#2-delivery-semantics-and-the-end-to-end-argument)
3. [Designing atomic idempotent APIs](#3-designing-atomic-idempotent-apis)
4. [Timeouts, retries, backoff, and jitter](#4-timeouts-retries-backoff-and-jitter)
5. [Failure detectors, 2PC blocking, and consensus boundaries](#5-failure-detectors-2pc-blocking-and-consensus-boundaries)

---

## 1. Five RPC/request failure classes

Van Steen Ch. 8.3 and DDIA Ch. 8 classify five distinct ways a remote call can fail—and **from the caller's perspective, cases 2, 3, and 4 are indistinguishable on timeout**:

| Failure class | What actually happened | Server state mutated? | Caller observes |
|---|---|---|---|
| **1. Server unreachable** | DNS/connect refused before request leaves. | No | Immediate connect error (safe to retry). |
| **2. Request lost** | Packet/request dropped before reaching handler. | No | Timeout. |
| **3. Server crashes before execution** | Handler never committed. | No | Timeout / connection reset. |
| **4. Server crashes after commit, OR reply lost** | **Mutation ALREADY committed**; response never reached client. | **YES!** | **Identical timeout / connection reset!** |
| **5. Client crashes mid-request** | Server keeps executing an **orphan** computation after caller is gone. | Possibly | Caller reboots with no memory of the in-flight request. |

**Fundamental rule:** A timeout or broken socket is **suspicion, never proof of non-execution**. Retrying a non-idempotent mutation after a timeout can silently double-charge, create duplicate orders, or corrupt state.

**Orphan mitigation:** Bound every server handler with a request timeout/deadline, cancel downstream DB/HTTP work when the client disconnects (cooperative cancellation), and never leave unbounded orphan work running indefinitely.

---

## 2. Delivery semantics and the End-to-End Argument

| Semantic | Meaning | Reality under crashes |
|---|---|---|
| **Maybe** | Fire and forget; no retries, no deduplication. | May run 0 or 1 times; caller never knows. |
| **At-least-once** | Retry until acknowledged. | Runs 1 or more times; **duplicates happen** on lost replies. |
| **At-most-once** | Server deduplicates request IDs, no infinite retry. | Runs 0 or 1 times; safe against duplicates. |
| **Effectively-once** *(end-to-end)* | At-least-once delivery + idempotent/deduplicated atomic execution. | Achievable **only** when deduplication is atomic with the state change. |

### The End-to-End Argument (DDIA Ch. 12)

Lower-layer guarantees are strictly local:
- TCP deduplicates packets only within a single TCP connection—not across a reconnect/retry.
- A database transaction guarantees atomicity only within one transaction—not when a client times out after commit and sends a second HTTP request.
- A stream framework's checkpointing guarantees effectively-once only inside its own managed state—not across external HTTP/email/payment calls.

Therefore, duplicate suppression **must be end-to-end**: a client-generated unique request identifier (`Idempotency-Key` / `ClientToken`) propagated all the way into a durable uniqueness check **inside the same database transaction** as the business mutation.

---

## 3. Designing atomic idempotent APIs

For any retry-sensitive mutating endpoint (`POST`, state transition, payment, resource creation):

### Core invariants

1. **Same-transaction atomicity:** Recording the idempotency key and its semantic response MUST happen inside the **same ACID transaction** as the business write. Storing the key in Redis or a separate transaction creates a dual-write crash window where the mutation commits but the key is never saved (or vice versa).
2. **Concurrency control on the key:** Two simultaneous retries with the same key must not both execute the handler. Acquire a per-key lock (e.g., transactional advisory lock or `INSERT ... ON CONFLICT DO NOTHING` claiming an in-progress row) before executing the handler. Reject concurrent in-flight duplicates cleanly (e.g., `409 Conflict` / retryable `REQUEST_IN_PROGRESS`).
3. **Request payload fingerprinting:** Hash the canonical request payload (using a keyed MAC such as HMAC-SHA256 if the request contains sensitive fields—never store raw credentials/tokens!). If the same key is reused with a **different** payload, reject with `422 Unprocessable Entity` / `400` rather than silently replaying the wrong response.
4. **Semantically equivalent replay:** Replaying a completed key returns the stored response (status + body) without re-executing business mutations or re-firing post-commit side effects.
5. **Retryable failure handling:** If the handler returns a transient/uncommitted error (or throws before commit), **do not cache** that failure—roll back and release the key so the client's retry can succeed.
6. **Stale in-progress recovery & bounded retention:** Define an explicit lock-expiry window (using one authoritative clock, e.g., DB `NOW()`) for crashed in-progress records and a retention purge window (e.g., 24h) for completed responses.
7. **Post-commit side effects:** Never execute external network calls inside the idempotency transaction. Either enqueue a **transactional outbox** record inside the transaction (durable, at-least-once) or attach an explicit `afterCommitBestEffort` action that runs **only** on first commit (never on replay).

---

## 4. Timeouts, retries, backoff, and jitter

Grounded in AWS Builders' Library (*Timeouts, retries, and backoff with jitter*) and DDIA Ch. 1, 8:

### Timeouts
- **Set explicit timeouts on EVERY cross-process or remote call** (even localhost): connect timeout, DNS/TLS handshake coverage, and overall end-to-end request deadline. Never rely solely on low-level read timeouts (`SO_RCVTIMEO`) that omit DNS/TLS or reset per chunk.
- **Calibrate from latency distributions, not guesses:** Start from downstream `p99.9` (acceptable false-timeout rate ~0.1%) plus realistic network margin and padding when `p99.9 ≈ p50`.
- **Beware both extremes:**
  - Too high → hung calls hold threads, DB connections, sockets, and memory until pool exhaustion.
  - Too low → normal jitter triggers mass false timeouts, turning small latency bumps into retry-driven outages.
- **Warm connections at startup** (or separate connect timeout) so cold TLS/connection handshakes after deployment don't trip tight request timeouts.

### Retries, backoff, and jitter
- **Retries are selfish:** Under partial/transient errors they improve availability; under **overload** they amplify traffic and prevent recovery.
- **Retry at a SINGLE layer in the call stack:** If a 5-hop stack retries 3× at every hop, downstream load multiplies by \(3^5 = 243\times\) during a slowdown! Let one designated layer own retries (typically the caller closest to the boundary with idempotency context).
- **Use capped exponential backoff + jitter + max attempts:**
  - Formula (full jitter): `sleep = random(0, min(cap, base * 2^attempt))`.
  - Without **jitter**, clients that failed together retry in synchronized waves (thundering herd).
  - Without a **max attempt cap** (or overall request deadline), clients keep hammering forever after callers have already given up.
- **Prefer retry token-bucket throttling over modal circuit breakers alone:** A local retry budget (allowing retries up to e.g. 10% of normal traffic) degrades smoothly without the modal testing/recovery-delay pitfalls of hard circuit breakers.
- **Jitter periodic background jobs deterministically per host:** Cron jobs, reconcilers, and stale-session reapers on multiple instances naturally align on minute/hour boundaries. Add **consistent per-host jitter** (seeded from host/instance ID, not fresh random each run) so load spreads evenly while overload patterns stay reproducible when debugging!
- **Classify retryable vs. permanent errors:** Never retry deterministic validation/auth/constraint errors (`400`, `401`, `403`, `422`, SQL constraint violations `22xxx`/`23xxx`)—except when explicitly handling transient eventual-consistency races or retryable DB conflicts (`40001` serialization failure, `40P01` deadlock).

---

## 5. Failure detectors, 2PC blocking, and consensus boundaries

### Failure detectors are always imperfect (van Steen Ch. 8.2; DDIA Ch. 8)
Heartbeats and timeouts yield **suspicions**, never certainty. A slow JVM GC, overloaded NIC, or transient partition looks identical to a crashed process.
- False positives trigger unnecessary failovers and split-brain risks.
- False negatives delay recovery.
- Adaptive detectors (e.g., **Phi Accrual**) model historical inter-arrival distributions rather than fixed thresholds, and **consensus/fencing** ensures a false suspicion never violates safety.

### Two-Phase Commit (2PC) and why to avoid cross-service 2PC/XA (van Steen Ch. 8.5; DDIA Ch. 9)
In 2PC:
1. **Prepare:** Coordinator asks participants to vote yes/no. Voting `YES` requires durably flushing state and **surrendering the right to abort** while holding all row/table locks.
2. **Commit/Abort:** Coordinator durably writes the decision (the **commit point**) and broadcasts it.

**Fatal operational weakness:** If the coordinator crashes after a participant votes `YES`, that participant is **in doubt**. It CANNOT unilaterally commit or abort without risking divergence—so it **blocks indefinitely holding locks** until the coordinator recovers (or an operator manually intervenes). 3PC tries to avoid blocking, but requires bounded network delays (false in real networks).

**Practical rule:** Do not use heterogeneous 2PC/XA across application services, databases, and message brokers. Use **single-database ACID transactions + transactional outbox + idempotent consumers** (or compensating workflows/sagas).

### Consensus, FLP, and CAP precisely (van Steen Ch. 8.2; DDIA Ch. 9)
- **Consensus properties:** Uniform agreement (no two nodes decide differently), Integrity (decide at most once), Validity (chosen value was proposed), Termination (all non-faulty nodes eventually decide).
- **FLP impossibility:** In a purely asynchronous system with even 1 crash fault, no deterministic consensus algorithm guarantees termination.
- **How Paxos / Raft / Zab work in practice:** Monotonic **epochs/terms/ballots**, one leader per epoch, overlapping **strict-majority quorums** (\(2k+1\) nodes tolerate \(k\) crash faults; \(3k+1\) for Byzantine faults), and recovery rules preserving previously chosen values. Safety holds unconditionally; liveness relies on partial synchrony (eventual stable leader).
- **CAP theorem (exact statement):** During a network partition, a system must choose between **linearizability** and **availability** to every node. Even *without* a partition, linearizability imposes a latency penalty proportional to network delay uncertainty.
- **When to use coordination services (ZooKeeper / etcd):** Outsource small, low-throughput coordination state (leader election, lease epochs, partition ownership, membership) to a dedicated 3- or 5-node consensus cluster—never roll your own leader election or distributed lock over an uncoordinated cache!
