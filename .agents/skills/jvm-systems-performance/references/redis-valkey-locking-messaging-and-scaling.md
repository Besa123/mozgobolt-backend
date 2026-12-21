# Redis & Valkey Locking, Messaging, Scripting & Scaling

Distributed locking and fencing tokens, semaphores, task queues, Streams vs. Sharded Pub/Sub, Lua/Functions semantics, Cluster hash slots/`{hash_tag}`, replication/`PSYNC2`/diskless sync, and failover for Redis 7.x/8.x & Valkey 8.x.

## 1. Contention Spectrum: `WATCH` vs. Locks vs. Lua/Functions

| Strategy | Contention Behavior (Hot Key) | Rollback / Atomicity | Use When |
|---|---|---|---|
| `WATCH` + `MULTI`/`EXEC` | **Collapses under contention** (marketplace: `161k` retries, `<600` buys, `498 ms` avg; autocomplete: `57k` tries / `6k` ok) | Atomic serial exec, **NO SQL-style rollback** (failed cmd does not undo prior queued writes!) | Low-contention optimistic updates across rare conflicts |
| Coarse distributed lock | Serializes everything (`~14 ms`, 0 retries) | Mutual exclusion across external I/O (with fencing) | Short multi-step ops spanning external RDBMS/HTTP |
| Fine-grained entity lock | High concurrency (`<3 ms`, 0 retries, canonical multi-lock ordering) | Mutual exclusion per entity | Contended external-I/O workflows touching distinct entities |
| **Atomic Lua / Function** | Fastest (`~0.61 ms`, 0 retries — **`>4.25×` fine lock**, **`>20×` `WATCH`**) | Single-threaded atomic server exec | All involved state lives in one Redis/Valkey shard |

- **Dogpiling mechanism:** Hot-key writes invalidate every concurrent `WATCH` client → tight retry loops lengthen each request → overlap probability climbs even higher → throughput collapses.
- **Locking throughput:** Atomic Lua acquire/release beats client `WATCH` release by `+40%` (1 client), `+87%` (2 clients), and `>100%` (5–10 clients).

## 2. Distributed Locks, GC-Pause Expiry & Fencing Tokens

- **Mandatory acquire (single atomic command):**
  `SET <lock-key> <opaque-token> NX PX <ttl_ms>`
  (`<opaque-token>` = 128-bit CSPRNG/UUID unique per acquisition — never static `"1"` or host ID alone.)
- **Mandatory release (atomic Lua/Function compare-and-delete, inside `finally`):**
  ```lua
  if redis.call("GET", KEYS[1]) == ARGV[1] then
      return redis.call("DEL", KEYS[1])
  else
      return 0
  end
  ```
  Wrap every post-acquire path in `try { ... } finally { releaseLock() }` so early returns/exceptions never leak the lock until TTL expiry.
- **Legacy `TTL` truthiness trap:** Never repair missing expiry via `if not ttl(key): expire(key, t)`. Redis `TTL` returns `-1` (no expiry) or `-2` (missing key) — both are **truthy** in Python/dynamic languages, so `EXPIRE` never runs → permanent deadlock. Atomic `SET ... NX PX` eliminates the window.
- **Multi-lock ordering:** Acquiring `>1` entity lock requires one canonical sorted key order to prevent deadlock.
- **GC pauses & fencing tokens (non-negotiable safety rule):**
  - JVM **stop-the-world GC pauses** behave identically to omission faults / node crashes: heartbeats stop, `φ`-accrual suspicion spikes, and TTL leases expire while the stalled process still believes it holds the lock.
  - Async primary-to-replica failover can likewise drop an acknowledged lock write (lost mutual exclusion).
  - **TTL locks provide efficiency/liveness ONLY — never strict correctness.** Redlock does **not** solve GC pauses or clock jumps and lacks fencing.
  - Whenever mutual exclusion guards authoritative writes, issue a **monotonic fencing token** (e.g., increasing sequence integer) and reject stale tokens at the downstream DB/storage layer (`UPDATE ... SET ..., fencing_token = :tok WHERE id = :id AND fencing_token < :tok`).

## 3. Semaphores, Task Queues & Messaging Patterns

- **Counting semaphores (clock-skew & race safe):**
  - Timestamp-only `ZSET` semaphores suffer **clock-skew theft** (host B 10 ms behind A inserts earlier score, stealing slot and leaving `limit + 1` active holders). Multi-RTT `INCR` + `ZADD` + `ZRANK` also races.
  - **Sound fix:** One atomic Lua/Function running `ZREMRANGEBYSCORE` + `ZCARD < limit` + `ZADD` scored by server **`redis.call('TIME')`** (safe under Redis 7+/Valkey 8 script effects replication).
- **Messaging & streaming selection matrix:**

| Primitive | Delivery & Replay | Cluster Scaling | Best Fit & Critical Guard |
|---|---|---|---|
| **Global `PUBLISH`/`SUBSCRIBE`** | At-most-once, fire-and-forget | **Broadcasts to ALL cluster nodes** (amplification!) | Ephemeral signals only. Tighten **`client-output-buffer-limit pubsub`** below `32mb 8mb 60`; call `pubsub.reset()` on socket error. |
| **Sharded Pub/Sub** (`SPUBLISH`/`SSUBSCRIBE`, 7.0+/Valkey 8) | At-most-once, fire-and-forget | **Slot-scoped** (no cluster-wide broadcast) | Multi-instance SSE/cache-invalidation fan-out in Cluster. |
| **Redis Streams** (`XADD`/`XREADGROUP`/`XACK`/`XAUTOCLAIM`/`XPENDING`/`XTRIM`) | At-least-once, persistent log, consumer groups, crash reclaim | Per-shard slot-local | Durable work queues, recovery of dead consumers via `XAUTOCLAIM`, replayable event buffers. **Preferred** replacement for custom `LIST`/`ZSET` queues. |
| **Kafka / Durable DB queue** | Strong retention, compaction, EOS | High-throughput multi-TB | Cross-service event backbones & long retention (not Valkey). |

- **Legacy `LIST` queue traps:**
  - `BLPOP`/`BRPOP` inside `MULTI/EXEC` **silently degrades** to non-blocking `LPOP`/`RPOP` (returning `nil` immediately).
  - Sharded `LIST` blocking helpers that pipeline `EVAL` (pushing a `DUMMY` sentinel) + `BLPOP` lose the sentinel to competing consumers → spurious stalls. Use **Streams (`XREADGROUP ... BLOCK`)** instead.
  - Delayed job `ZSET`s (`10–100 ms` poll) require bounded batch size (`POSTS_PER_PASS = 1000` style) and idempotent consumers.
- **Hybrid fan-out & stateless streaming:** For large follower graphs, push synchronously to the first `~1,000` recipients (`99.9%` of users) and offload celebrity fan-out (`>1k`) asynchronously by score cursor. On streaming deletes, emit full JSON with `"deleted": true` tombstones so stateless per-connection filters propagate removals without per-client server state.

## 4. Lua Scripting, `EVALSHA` & Redis Functions

- **Redis Functions (7.0+/Valkey 8) vs. Lua `EVALSHA`:**
  - **`FUNCTION LOAD` / `FCALL` / `FCALL_RO`:** First-class named libraries **persisted in RDB/AOF** and **automatically replicated** to replicas — preferred for reusable server logic (locks, semaphores, rate limiters).
  - **`SCRIPT LOAD` + `EVALSHA`:** Valid for ad-hoc scripts; must handle `NOSCRIPT` fallback to `EVAL` after restart/failover (in pipelines, force `EVAL` or preload via startup hook).
- **`KEYS[]` & ACL contract:** Pass **every** accessed key in `KEYS[]` (`1`-indexed; parameters in `ARGV[]`). **Never** construct keys dynamically via Lua string concatenation (`'status:' .. id`) or call `CONFIG GET` inside runtime scripts (breaks Cluster routing with `CROSSSLOT`/non-local errors and fails ACL checks).
- **Runaway script kill trap:** Exceeding `lua-time-limit` freezes every client on the main loop. **`SCRIPT KILL` is REJECTED after the script executes its first write** (preserving atomicity/AOF consistency) — the only escape is **`SHUTDOWN NOSAVE`**, losing un-persisted writes! **Hard rule:** bound every loop (e.g., max batch `64`), ban unbounded scans/`while 1`, and load-test scripts before rollout.
- **Lua type & precision coercion:**
  - `true → 1`, `false → nil` (falsy), **embedded `nil` truncates arrays early**.
  - Floats truncate (`1.5 → 1`); huge floats overflow (`1e30 → min int`); exact integers limited to **`±(2^53 - 1)`**. Return numeric IDs/high-precision values **as strings** explicitly.
- **Effects replication & `TIME`:** Redis 7.0+ and Valkey 8 use **script effects replication exclusively** (emitting deterministic resulting writes to AOF/replicas). Calling **`redis.call('TIME')`** before writes is safe (`redis.replicate_commands()` is obsolete; `server.set_repl()` controls targets).
- **External I/O boundary:** Never attempt to replace a distributed lock with Lua when external I/O (PostgreSQL, HTTP, S3) executes mid-operation — Lua blocks the entire shard and cannot leave Redis.

## 5. Sharding, Cluster Hash Slots & `{hash_tag}`

- **Cluster model:** `16,384` hash slots (`CRC16(key) mod 16384`). Multi-key commands (`MGET`, `ZINTERSTORE`, `MULTI`/`EXEC`, Lua/Functions) require **all keys in the same slot** or fail with **`CROSSSLOT`**.
- **Hash tags (`{...}`):** Only the substring inside the first non-empty `{...}` is hashed (e.g., `order:{42}:items` and `order:{42}:lock` land in the same slot). **Caution:** Putting high-cardinality entities under a coarse `{tenant}` tag creates hot-slot CPU/RAM skew and breaks horizontal scaling — keep tags fine-grained (entity/pair).
- **Graph & search co-location:** Co-locate symmetric edges by canonical pair `{(min(a,b):max(a,b))}`. Co-locate document attributes on the owning shard to avoid cross-shard scatter-gather.
- **Lettuce `7.9` Cluster defaults:** All **5 adaptive refresh triggers enabled** (`5 s` timeout); periodic refresh off (`60 s`); `validateClusterNodeMembership = false` (for `host:port`; unknown `nodeId` still rejected); `maxRedirects = 5`; `ReadFrom.UPSTREAM` default. One write in `write(Collection)` promotes the **entire batch** to `WRITE` intent; `closeStaleConnections` runs on adaptive refreshes too. Note `7.9` bugs: `adaptiveRefreshTriggersTimeout` validates `refreshPeriod`, and `mutate()`/`builder(ClientOptions)` drop `maintNotificationsConfig`/`replayFilter`/`useHashIndexQueue`.
- **Presharding & multi-core single host:** One Redis process uses one execution thread — run multiple ports/shards per large host (or Cluster nodes) to saturate cores. Presharding (e.g., `256` logical shards mapped to nodes) eases online migration via replication.
- **Query scaling limits:** Writable query replicas (`replica-read-only no`) hold temp keys locally — **without sticky routing**, page 2 hits another replica and misses! Offset pagination `[start, start+num)` across `S` shards fetches `[0, start+num)` from **every** shard (CPU/BW explosion) — move multi-attribute search to PostgreSQL FTS/GIN or OpenSearch/Lucene. Paginate sharded `ZSET`s by **score cursor**, never offset.

## 6. Replication, `PSYNC2`, Diskless Sync & Failover

- **Strict DAG topology:** Primary → Replicas (read-only default `replica-read-only yes`). **NEVER** configure circular `REPLICAOF`/`SLAVEOF` (infinite ping-pong at 100% CPU while losing/overwriting concurrent writes).
- **Full-resync wipe hazard:** On full resync, a replica **discards 100% of its dataset** when the incoming RDB loads. An empty restarted primary (persistence off or wiped disk) ships an empty RDB and **wipes every connected replica!** Gate primary restart on persistence/recovery checks; promote a healthy replica via `REPLICAOF NO ONE` instead.
- **`PSYNC2` & diskless replication (default Redis 7+/Valkey 8):**
  - Size **`repl-backlog-size`** large enough for transient network blips/restarts so replicas perform cheap partial resyncs instead of full dumps.
  - **`repl-diskless-sync yes`** streams RDB directly over sockets (skips disk write/read latency). Throttle concurrency / stagger restarts / use replica trees to prevent **thundering resync storms** saturating primary NIC and tripping `repl-timeout` loops.
  - Offload heavy `BGSAVE`/backups to a replica; note resync compression CPU (`gzip -1` ≈ 24–52 MB/s RDB vs. level 5 `2–3×` CPU / level 9 `5–10×` CPU for tiny gain).
- **Durability verification (`wait_for_sync`):** Write unique marker on primary → confirm `master_link_status == 'up'` → read marker on replica → poll `INFO` `aof_pending_bio_fsync == 0` (bounded timeout) → delete marker. Remember async replication still loses acknowledged writes during hard primary crash (use `WAIT` only knowing it blocks without linearizable safety).
- **Sentinel / failover:** Quorum `PING`/Pub/Sub health checks, leader election, throttled replica repointing (`REPLICAOF` supersedes `SLAVEOF`). Run Linux containers only — native Win32 ports lack POSIX `fork()` and are unsupported.

## 7. Temptation → Failure Trace → Sound Fix

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| `SETNX lock 1` + `EXPIRE lock 10` + bare `DEL lock` | Crash between cmds leaves immortal lock; GC pause >10 s lets B acquire, then A wakes and `DEL`s **B's lock** → C enters concurrently! | `SET <key> <opaque-token> NX PX <ms>` + Lua compare-and-delete in `finally` + downstream **fencing token**. |
| `if not ttl(lock): expire(lock, 10)` | `TTL` returns `-1` (no expiry) or `-2` (missing) — both truthy → `EXPIRE` never runs → permanent deadlock. | Use single atomic `SET <key> <opaque-token> NX PX <ms>`. |
| Early `return` before releasing lock | Failed precondition exits function → lock stays held until full TTL, stalling retries up to timeout. | Always wrap critical section in `try { ... } finally { releaseLock() }`. |
| Treating TTL lock as strict correctness on JVM | STW GC pause stalls holder past TTL → second holder runs → paused holder resumes and overwrites newer DB state (**split-brain corruption**). | Pass monotonic **fencing token** on every protected write; DB rejects tokens `<= last_seen`. |
| `WATCH` on hot shared key | Every write invalidates all buyers → `161k` retry dogpile collapses `<3 ms` → `498 ms`. | Atomic Lua/Function (Redis-local) or fine-grained entity lock with sorted multi-lock order. |
| Client-clock `ZSET` semaphore or multi-RTT `INCR`+`ZADD` | `10 ms` clock skew steals slots; pause between `INCR` and `ZADD` yields `limit + 1` holders. | Single Lua/Function: `ZREMRANGEBYSCORE` + `ZCARD < limit` + `ZADD` using `redis.call('TIME')`. |
| Global `PUBLISH`/`SUBSCRIBE` for durable queues | Default `32mb` buffer OOMs on slow clients; disconnects silently drop messages; broadcasts to every Cluster node. | **Sharded Pub/Sub** (`SPUBLISH`) for ephemeral Cluster fan-out; **Streams** (`XREADGROUP`/`XAUTOCLAIM`) for durable delivery. |
| `BLPOP` inside `MULTI/EXEC` | Silently downgrades to non-blocking `LPOP` → returns `nil` immediately and spins worker loop. | Standalone blocking Streams (`XREADGROUP ... BLOCK`) or unbundled short-timeout pop. |
| Unbounded `while` loop in mutating Lua | Hits `lua-time-limit`, freezes shard; `SCRIPT KILL` blocked after first write → forced `SHUTDOWN NOSAVE` loses writes. | Cap loop iterations (e.g., max `64`), ban scans, load-test before deploy. |
| Dynamic key concat / `CONFIG GET` in Lua on Cluster | Triggers `CROSSSLOT` / non-local key errors on Cluster and ACL denial on `CONFIG`. | Declare every key in `KEYS[]` aligned via fine-grained `{hash_tag}`; remove `CONFIG` calls. |
| Circular `REPLICAOF` or auto-restart empty primary | Circular loop burns 100% CPU overwriting writes; empty primary ships blank RDB, **wiping all replicas**. | Strict primary→replica DAG; block empty auto-restart; promote replica with `REPLICAOF NO ONE`. |
| `replica-read-only no` without sticky affinity | Search temp key written on Replica A misses on Replica B → page 2 returns empty. | Sticky routing, dedicated cache tier, or stateless non-storing `ZINTER`/`ZUNION`. |

## 8. Review Checklist
- [ ] Locks use atomic `SET NX PX` (128-bit opaque token), Lua/Function compare-and-delete in `finally`, canonical multi-lock ordering, and **monotonic fencing tokens** on authoritative writes.
- [ ] Semaphores run atomically via Lua/Function with `redis.call('TIME')`; durable queues use **Streams** (`XREADGROUP`/`XACK`/`XAUTOCLAIM`), ephemeral Cluster fan-out uses **Sharded Pub/Sub**.
- [ ] Reusable scripts deployed as **Redis Functions** (`FCALL`/`FCALL_RO`); `EVALSHA` handles `NOSCRIPT`; all loops bounded; all keys declared in `KEYS[]` with fine-grained `{hash_tag}`; numeric returns >53-bit emitted as strings.
- [ ] No circular `REPLICAOF`; `repl-backlog-size` sized for `PSYNC2`; `repl-diskless-sync yes` throttled; empty-primary restart protection enabled; `client-output-buffer-limit pubsub` tightened.
- [ ] High-shard scatter-gather search offloaded from Valkey/Redis; offset pagination replaced by score cursors; `wait_for_sync` or replica-aware durability verified where required.
