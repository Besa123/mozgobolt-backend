# Redis & Valkey Internals, Persistence, Memory & Caching

Event loop mechanics, command complexity, compact encodings, pipelining, RDB/MP-AOF/CoW RAM sizing, non-blocking ops, ACLs/TLS, eviction policies, stampede defenses, multi-tier Caffeine W-TinyLFU, probabilistic structures, and replicated cache math for Redis 7.x/8.x & Valkey 8.x.

## 1. Event Loop, Client Pooling & RTT Pipelining

- **Execution model:** Command execution remains **single-threaded per shard** (`10 ms/cmd` caps node at `100 cmds/s`; multi-million-element set ops stall everyone). `io-threads` (keep `<` physical cores; Redis 8 deprecates `io-threads-do-reads`; Valkey 8 overhauls I/O threads) offloads socket read/parse/write only — **not** command execution.
- **Singleton pooled clients (Lettuce `7.9`):** Never open a TCP socket per command (ephemeral port exhaustion → `Cannot assign requested address`, `TIME_WAIT`). Share one `StatefulRedisConnection` per endpoint/DB for concurrent non-blocking ops (**dedicate separate connections** for `MULTI`/`EXEC`/`WATCH` [unsynchronized state!], `SELECT`/`READONLY`/`AUTH`, `BLPOP`, `PubSub`, and `MONITOR`). Unconfigured `protocolVersion` sends `HELLO 3` (`RESP3`) with `RESP2` fallback (explicit `RESP3` disables fallback). Cap **`requestQueueSize`** (default `Integer.MAX_VALUE` + `autoReconnect=true` buffers unboundedly → OOM!). Never block non-`*Async` `RedisFuture` callbacks or default `publishOnScheduler = false` (both run on the Netty IO thread). `TimeoutOptions.create()` disables timeouts (unlike `ClientOptions.DEFAULT_TIMEOUT_OPTIONS`). Transport order: `Epoll > Kqueue > IOUring > NIO` (UDS excludes `io_uring`). `withPassword()` sends username **`"default"`** on `HELLO 3` (use `withAuthentication(user, pass)` if `default` is disabled). `SslConnectionBuilder` reloads keystore/truststore + rebuilds `SslContext` on every reconnect; `keepAlive(boolean)` disables `extendedKeepAlive`.
- **Non-transactional pipelining:** Unpipelined sequences pay `N × RTT`. Batch independent reads/writes with pipelining (no `MULTI`/`EXEC` server queuing):
  - Unix socket (`0.015 ms`): `~1.7×` | TCP loopback (`0.015 ms`): `~1.8×` | 1 Gbps LAN (`0.27 ms`): `~3.8×` | WAN/VPN (`48 ms`): `~5.0×`.
- **Aggregate locally first:** Reducing `10M` events across `300` buckets in-process cuts `10M` remote writes to `300`. Local immutable lookup tables (e.g., GeoIP MMDB) hit `~200k+ lookups/s` with zero RTT.
- **Throughput ceilings:** Single-row RDBMS writes plateau at `200–2,000 rows/s/node`; one Valkey/Redis shard handles `>= 20k` multi-command updates/s and `100k–225k` simple ops/s.

## 2. Core Data Structures & Command Complexity Matrix

| Type / Command | Complexity | Key Operational Rule / Modern Replacement |
|---|---|---|
| `STRING` `GET`/`SET`/`INCR`/`MGET`/`APPEND`/`BITFIELD` | `O(1)` (`O(k)` multi/slice) | `INCR`/`DECR` are signed **64-bit** ints. Max `STRING` = **`512 MB`**; high sparse `SETRANGE`/`SETBIT` offsets zero-fill synchronously! Use `SET ... EX/PX`, `GETRANGE` (not `SUBSTR`), `BITFIELD`. |
| `HASH` `HSET`/`HGET`/`HMGET`/`HINCRBY` | `O(1)` (`O(k)` variadic) | Variadic `HSET` (replaces `HMSET`). Never run unbounded `HGETALL` → use `HSCAN`. Never put passwords/emails/PII in public profile hashes. |
| `LIST` `LPUSH`/`RPUSH`/`LPOP`/`RPOP` | `O(1)` (`LINDEX`/`LREM`/`LRANGE` `O(N)`) | Backed by `quicklist` (doubly-linked `listpack` nodes, ~8 KB default). Bound with `LTRIM`. |
| `SET` `SADD`/`SREM`/`SISMEMBER`/`SCARD` | `O(1)` | `SINTER`/`SINTERSTORE` `O(N×M)` (small-set driven); `SUNION`/`SDIFF` `O(N)`. Never unbounded `SMEMBERS` → use `SSCAN`. |
| `ZSET` `ZADD`/`ZREM`/`ZRANK`/`ZRANGE` | `O(log N)` (`ZCARD` **`O(1)`**) | Hash table + skip list. Scores are **IEEE 754 doubles (53-bit exact int)**; don't pack >53-bit keys into scores. Prefer **`ZCARD` (`O(1)`)** over `INFO keyspace` for shard counts. Use **`ZRANGE ... BYLEX`** (mutation-free autocomplete) and non-storing **`ZINTER`/`ZUNION`/`ZDIFF`** (no temp keys/AOF). |
| `PFADD`/`PFCOUNT`/`PFMERGE` (HyperLogLog) | `O(1)` (`PFMERGE` `O(N)`) | ~12 KB fixed RAM, `0.81%` std error — replaces sharded 56-bit `intset`s for approximate cardinality. |
| `EXPIRE` / `TTL` / `PTTL` | `O(1)` | **Key-level only** — never expires individual `HASH`/`SET`/`LIST`/`ZSET` members. Bound collections via trim daemons (`ZREMRANGEBYRANK`) or time-bucketed keys. |
| `SORT ... BY ... LIMIT` | `O(N + M log M)` | Single-attribute sort only; avoid huge unsorted sets. |
| `MEMORY USAGE` / `OBJECT ENCODING` | `O(1)` (sampled) | Replaces `@dangerous` `DEBUG OBJECT`. |

- **Query-order invariant:** In multi-factor `ZSET` scoring/ad-targeting, **intersect small required filter `SET`s (`weight=0`) against each term `ZSET` first**, then union — unioning common words first materializes huge temporary sets and stalls the event loop.

## 3. Compact Encodings, Latency Cliffs & Intra-Server Sharding

- **Modern encodings:** `listpack` (Redis 7+/Valkey 8) replaces `ziplist` (`hash-max-listpack-entries 512`, `zset-max-listpack-entries 128`, `*-max-listpack-value 64`, `set-max-listpack-entries 128` / `set-max-listpack-value 64` in 7.2+/Valkey 8); `quicklist` backs `LIST` (`list-max-listpack-size -2` ≈ 8 KB); `intset` (`512`) backs small integer-only sets.
- **One-way promotion invariant:** Crossing `-entries`, `-value`, or inserting a non-int / >64-bit integer **permanently promotes** to `hashtable`/`skiplist` (`3×–10×` RAM bloat). Later deletes **never demote back**.
- **`listpack`/`ziplist` latency cliff:** Contiguous buffer `memmove`/decode makes huge compact encodings `O(N²)`: throughput collapses from `~50k ops/s` (`<= 1,000` entries) → `~36.7k` (`10k`) → `~16.7k` (`50k`) → **`~553 ops/s` (`100k`)**. **Sweet spot:** `500–2,000` entries (e.g., `> 2,000` to survive pre-trim peak of a `1,000`-item timeline) and `<= 64–128 B` values. Keep key/field prefixes short.
- **Intra-server sharding:** Dense sequential ints: `id / shardSize`; sparse/strings: `shards = 2 * totalElements / shardSize`, `crc32(key) % shards`. **Keep `totalElements` and `shardSize` immutable** unless executing a planned reshard. Packing `HASH`es cuts RAM ~70% (`3.5×` capacity); packing dense byte arrays into `USERS_PER_SHARD = 2^20` (~2 MB/key) avoids the `512 MB` `STRING` cap and sparse zero-fill stalls. (Use HLL instead of 56-bit UUID `intset`s for approximate uniques.)

## 4. Persistence, `fork()` CoW 2× RAM, Non-Blocking Ops & Security

| Setting | Production Anchor (Redis 7/8 & Valkey 8) | Operational Physics / Trap |
|---|---|---|
| Primary RAM vs. host RAM | **RSS `<= 50–65%` of host RAM (2× worst-case headroom)** | `BGSAVE`/`BGREWRITEAOF`/diskless sync `fork()` dirties pages via **Copy-on-Write (CoW)** up to 2× RSS; exceeding RAM triggers swap cliffs (`15–20 min` stalls) or OOM kill. |
| `fork()` pause latency | Bare metal / KVM: `~10–20 ms/GB` | Legacy Xen stalls **`200–300 ms/GB`** (`4–15+ s` freeze on 20–50 GB). Disable `save` on large primaries when offloaded to replicas. |
| `appendonly` / `appenddirname` | `yes` / `appendonlydir` (**Multi-Part AOF**) | Base + incremental + history + manifest; eliminates monolithic rewrite stalls. Keep **`aof-use-rdb-preamble yes`** (default 7.0+). |
| `appendfsync` | **`everysec`** | Async `fsync` once/sec (`<= 1 s` loss). **Never** `always` on SSDs (severe write amplification burns flash in months); avoid `no` (unpredictable hangs/loss). Set `no-appendfsync-on-rewrite no` unless durability trade-off accepted. |
| AOF disk sizing | `ops/s × payload_bytes` | `400k` tiny cmds = few MB/s vs. `100k × 1 KB = 100 MB/s` sustained SSD throughput + IOPS. |
| `UNLINK` / `lazyfree-lazy-*` | `UNLINK` + `{eviction,expire,server-del} yes` | Background memory free + `BIO_CLOSE_FILE` eliminates synchronous `DEL`/multi-GB old-AOF `unlink()` stalls on the main loop. |
| `SCAN` / `SSCAN` / `HSCAN` / `ZSCAN` | Cursor-based incremental | Weak snapshot consistency, duplicate-tolerant; **`KEYS *` sits in `@dangerous` and is banned in prod.** |
| `maxmemory` + `maxmemory-policy` | **Explicit!** `noeviction` vs. `allkeys-lfu`/`volatile-lru` | `noeviction` mandatory for locks, queues, rate limits, primary state. LRU/LFU strictly for reconstructible caches. |
| ACLs & TLS | `ACL SETUSER <acl-user> on ><user-password> +@all -@dangerous` + `tls-port` | Least privilege per app user (scoped key/channel patterns; blocks `CONFIG`/`DEBUG`/`KEYS`/`FLUSHALL`/`SHUTDOWN`); native TLS 1.3/mTLS replaces bare `requirepass` and SSH tunnels. |
| `client-output-buffer-limit pubsub` | Lower sharply below default `32mb 8mb 60` | Prevents slow/half-open Pub/Sub subscribers exhausting `maxmemory`/OOM. |
| Backup verification | `sha256sum` + `redis-check-rdb` + `redis-check-aof` | Verify `rdb_last_bgsave_status`; note `server.lastsave` updates on save **completion**, not start. |

## 5. Cache Architecture, Stampede Defense & Multi-Tier Sizing

- **3-tier SQL caching ladder (match staleness SLA before adding Valkey):**
  1. Dynamic `VIEW` (`0` staleness — readability only).
  2. `MATERIALIZED VIEW` + `REFRESH ... CONCURRENTLY` (minutes/hours TTL).
  3. Append-only log + async single-writer daemon flushing batched JSON `ON CONFLICT DO UPDATE` **or** Valkey/Redis (sub-second / few-second staleness, lock-free hot-key writes).
- **Stampede (thundering herd) defenses:**
  - **Jittered TTLs:** Add random skew (`±10–20%`) to avoid synchronized key expirations.
  - **`XFetch` (probabilistic early recomputation):** Recompute asynchronously/early when
    $$\text{now} - \delta \cdot \beta \cdot \ln(\text{rand}(0, 1]) \ge \text{expiry}$$
    ($\delta$ = recompute time, $\beta \ge 1$ aggressiveness). Hot keys refresh *before* expiry with zero lock wait.
  - **Singleflight / request coalescing (`Memoizer`):** Coalesce concurrent misses per key via `ConcurrentHashMap.putIfAbsent(k, futureTask)` (run only if `putIfAbsent` returned `null`; `remove(k, f)` on `CancellationException` to stop pollution). **Do not** run slow/blocking/recursive work inside `CHM.computeIfAbsent` (holds bin lock!). At the edge, pair `proxy_cache_lock` + `use_stale updating`.
  - **Stale-while-error & cache-off survival:** Retain expired local/cache entries during origin outages (disable eviction on upstream error). **Always** test cache-off survival so caches never become a silent SPOF.
- **Multi-tier caching (Caffeine W-TinyLFU + Valkey):**
  - **Caffeine (W-TinyLFU):** Admission LRU → **Count-Min Sketch** frequency filter → Probation → Protected. Near-optimal hit rate, scan-resistant, bounded size/memory/TTL. **Never** use `SoftReference` caches (40 B wrapper + `>= 2` GC cycles + `SoftRefLRUPolicyMSPerMB=1000` retains GBs until 4 consecutive Full GCs thrash and wipe *all* soft refs simultaneously).
  - **Staleness amplification:** Stacked TTLs **add** (`58 s` local + `60 s` remote = **`118 s` worst-case staleness**). Use Valkey Sharded Pub/Sub invalidation (or event-driven eviction) when tighter coherence is required, accepting transient network misses.
- **Replicated in-memory cache sizing:** Total cluster RAM = $\text{cache\_size} \times \sum \text{instances}$ (plus GC live-set overhead — 3.1 GB live heap costs `540–730 ms` Full GC vs. `70 ms` small). Replicated local caches multiply cold-start hydration traffic against the DB on rolling deploys; weigh against shared Caffeine-L1 + Valkey-L2. (Also weigh sidecar/pod RAM overhead vs. shared-library JARs across fleet counts.)
- **Cache blobs:** Keep large payloads (`>= 1 MB`) out of row caches/Valkey — store in S3 with presigned URLs.

## 6. Replacement Policies & Probabilistic / Concurrent Structures

- **Replacement algorithms:**
  - **Bélády's Anomaly:** Under naive FIFO, *increasing* cache capacity can paradoxically *increase* evictions.
  - **Plain LRU:** Linked-list relinking creates global lock contention under multi-threaded reads, and sequential scans thrash hot keys.
  - **Scan-resistant choices:** **2Q / LRU-K**, lock-free CAS **CLOCK-sweep** (paired with circular ring buffers for bulk scans), or **W-TinyLFU** (Caffeine).
- **Probabilistic in-memory structures:**
  - **Bloom filter:** **0 false negatives**; false positives bounded by bit-array size $m$ and hash count $k$ for expected cardinality $n$. For high-throughput dedup catalogs, use **time-bucketed Bloom filters** (e.g., 10-min buckets keyed by monotonic sender timestamps, persisted on restart) so `false` skips disk/KV I/O completely and bucket rotation prevents saturation.
  - **Count-Min Sketch (CMS):** Sublinear approximate frequency counting (used inside W-TinyLFU admission; overestimates only, never underestimates).
  - **HyperLogLog (HLL):** Fixed ~12 KB cardinality estimator (`0.81%` SE; `PFADD`/`PFCOUNT`/`PFMERGE`).
- **Concurrent ordered maps:** Skiplists (`ConcurrentSkipListMap`, `fully_linked` CAS + epoch-based reclamation) give lock-free deadlock-free top-down traversal, though with weaker CPU cache locality than unrolled linked lists or in-memory B-trees.

## 7. Temptation → Failure Trace → Sound Fix

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Fresh Redis socket per request | Exhausts ephemeral ports (`TIME_WAIT`), caps throughput at `25–30%` of baseline, logs `Cannot assign requested address`. | Singleton multiplexed Lettuce conn (or Jedis pool) + RESP3 + pipelining. |
| `KEYS *` / unbounded `SMEMBERS` / huge `DEL` | Blocks single-threaded command loop for seconds → client timeouts, Sentinel failover flap, cascade. | `SCAN`/`SSCAN`/`HSCAN`/`ZSCAN` cursor iteration + `UNLINK` / `lazyfree-lazy-*`. |
| Raising `*-max-listpack-entries` to `100,000` | Every mutation decodes/memmoves huge contiguous buffer → `RPOPLPUSH` collapses `~50k → ~553 ops/s`. | Keep `500–2,000` (`> 2,000` pre-trim peak), `<= 64–128 B` values; shard larger structures. |
| Primary RSS at 85% of host RAM during `BGSAVE` | `fork()` CoW dirties pages toward 2× RSS → Linux swaps heavily (`15–20 min` stall) or OOM-kills primary. | Cap RSS `<= 50–65%` RAM (2× headroom); run KVM/bare-metal; offload snapshots to replica. |
| `appendfsync always` on SSD | Uncoalesced per-write `fsync()` drives severe SSD write amplification → wears flash out in months, caps throughput. | `appendfsync everysec` + Multi-Part AOF + `aof-use-rdb-preamble yes` + replication. |
| Omitting `maxmemory-policy` on cache/lock node | Default `noeviction` stops cache writes on fill; conversely `allkeys-lru` on a lock node silently **evicts active locks/queues**. | Separate cache vs. state instances; explicit `noeviction` for locks/queues, `allkeys-lfu` for caches. |
| `INFO keyspace` on hot path for shard count | Expensive parse/overhead compared to direct counter lookup. | Use **`ZCARD` (`O(1)`)** / `SCARD` / `HLEN` / `LLEN` (`O(1)`). |
| Unioning hot `ZSET`s before intersecting filter `SET` | Materializes massive global temp sets only to discard 99% on required filter → stalls event loop. | Intersect small required filter `SET` (`weight=0`) against each term `ZSET` first, then union. |
| Sparse `SETRANGE`/`SETBIT` at `user_id * 2` | Exceeds `512 MB` max `STRING` cap at 750M users; high offsets zero-fill hundreds of MB synchronously. | Shard packed byte/bit `STRING`s at `2^20` users (~2 MB/key). |
| `SoftReference` heap cache | Massive retention until 4 Full GCs thrash, then clears *every* entry at once → DB stampede. | Bounded **Caffeine (W-TinyLFU)** + TTL jitter + `XFetch`/singleflight + stale-while-error. |
| Blocking miss compute in `CHM.computeIfAbsent` | Holds bin lock across network/DB call → stalls unrelated same-bin writers and deadlocks on recursion. | `Memoizer` (`putIfAbsent` + `FutureTask`, remove on `CancellationException`). |
| Unauthenticated Redis or `default` ACL user | Exposed `CONFIG`/`DEBUG`/`FLUSHALL` + plaintext credentials/PII on wire. | Per-user ACLs (`-@dangerous`, key scopes) + native TLS 1.3/mTLS; no PII in public hashes. |

## 8. Review Checklist
- [ ] Singleton client pool + RESP3 + pipelining for batched multi-key calls; local in-process aggregation before remote flushes.
- [ ] Primary RSS `<= 50–65%` RAM (2× CoW), `appendfsync everysec`, Multi-Part AOF + RDB preamble, `lazyfree`/`UNLINK`, verified backups.
- [ ] Explicit `maxmemory` + `maxmemory-policy` matching workload (`noeviction` for state/locks vs. LFU/LRU for caches); separate instances if mixed.
- [ ] Zero `KEYS *`/unbounded `HGETALL`/`SMEMBERS`/`DEBUG`; `listpack` caps in `500–2,000` / `<= 64–128 B`; `ZCARD` `O(1)` over `INFO keyspace`; TTLs set on whole keys.
- [ ] Per-user ACLs (`-@dangerous`) + TLS 1.3; PII/passwords absent from public hashes; tight `client-output-buffer-limit pubsub`.
- [ ] Multi-tier cache uses bounded Caffeine W-TinyLFU + jittered TTL + `XFetch`/singleflight + stale-while-error + documented additive TTL (`L1 + L2`) and replicated RAM (`size × N`).
