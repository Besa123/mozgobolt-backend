# JVM DB, I/O, Networking, Crypto, Parsing & Serialization Performance

App↔DB RTT physics, HikariCP/PgBouncer/`pgjdbc`, PostgreSQL OLTP seams, Netty/`io_uring`/socket/TLS tuning, `RE2`, LangSec/copy-in safety, CPU/crypto profiles & constant-time intrinsics, binary codecs, decoded bitmap RAM, and async logging.

## 1. App↔DB RTT Physics, Batching & Pool Multiplication

- **Latency vs. throughput:** CPUs and horizontal nodes widen concurrency (throughput) — they do **not** cut single-request latency caused by algorithmic waste, sequential RTTs, or extra prod firewall/NAT hops.
- **RTT dominates bandwidth:** `1–2 ms` app↔DB RTT dwarfs a `~0.1 ms` PK lookup; packet headers dominate tiny messages. Sequential N+1 loops leave both app and DB **99% idle** waiting on wire hops — one SQL `JOIN` duplicating parent columns beats N+1 client loops every time.
- **JDBC/JPA batching & caching (`400,896` inserts benchmark):**
  - `autoCommit=true`, no batch: `537 s` (`400k` commits) → `autoCommit=false`, chunked commits: `57 s` → batching + autocommit: `4.6 s` → **batching + scoped commit: `3.8 s` (`141×` faster)**. Keep transactions small under contention (row locks!).
  - JPA: `@OneToOne`/`@ManyToOne` default `EAGER` and often fire **`1 + N` SQL calls** (not a `JOIN`!); use `JOIN FETCH` for uncached read-once graphs, PK `find()` + L2 traversal for warm PK graphs, `FetchType.LAZY` on LOBs, build-time/`-javaagent` bytecode enhancement (dirty tracking + lazy loading), `createNamedQuery`, and `setFetchSize(N)` on large scans.
  - **Single-layer `PreparedStatement` caching:** Enable in **either** the JDBC driver (preferred) **or** the pool/JPA layer — **never both** (duplicates heavy per-connection heap).
  - Optimistic locking (`version` column) avoids locks under low contention, but `OptimisticLockException` is **never auto-retried** — bound app retries. Keep aggregates small; benchmark stream-length distribution and `p99` before adding event-sourcing snapshots.
- **Connection-pool multiplication trap:** Generous HikariCP pools × `N` app pods yield thousands of mostly-idle PG backends → `ProcArray` snapshot contention, scheduler overhead, and thundering-herd meltdown on burst. **Fix:** Keep per-pod HikariCP tight (shrink **below** worker count when DB bottlenecks to throttle load!) and front PostgreSQL with **PgBouncer in `transaction` mode** (`1.21+` `max_prepared_statements > 0` for LRU protocol-level prepared statements; avoid `prepareThreshold=0` overhead). Note `pgjdbc` ignores `pg_service.conf`. Local co-located hops over **Unix domain sockets** beat TCP `127.0.0.1` by `~60%` tiny-query TPS.

## 2. `pgjdbc` Protocol, `LISTEN` & PostgreSQL OLTP Seams

- **Extended Query Protocol:** Batch fetching removes per-row RTT without SQL cursor `cursor_tuple_fraction` bias (`1→10` huge win; `100→1000` diminishing). Server-side prepared statements live per backend and flip to a **generic plan on execution #6** (`plan_cache_mode = auto`) — watch skewed-parameter generic-plan poisoning.
- **HikariCP `7.1.0` defaults & gotchas:** `maxPoolSize=10`, `minIdle=maxPoolSize`, `connectionTimeout=30s` (floor `250ms`), `maxLifetime=30m` (up to **25%** jitter subtracted), `keepaliveTime=2m` (since `6.2.1`, up to **20%** jitter), `aliveBypassWindowMs=500ms`. `ConcurrentBag` has zero `synchronized` blocks (`7.1.0` uses `parkNanos(10µs)` on VTs). Avoid lazy no-arg `HikariDataSource` init on JDK 21 VTs; `setCredentialsProviderClassName()` has a `7.1.0` bug (use `setCredentialsProvider(instance)`); `ProxyConnection.setSchema()` adds an extra `getSchema()` RTT.
- **`pgjdbc` (`42.7.15+`) defaults & PgBouncer traps:** `prepareThreshold=5` (`0` = unnamed; **`-1` forces binary + named statements!**), `preparedStatementCacheQueries=256`/`5MiB`, `defaultRowFetchSize=0` (**silent no-op under `autoCommit=true`**), `reWriteBatchedInserts=false` (cap `32,768` since `42.7.13`), `socketTimeout=0` (infinite!), `tcpKeepAlive=false`, `loginTimeout=0` (ignores `DriverManager.getLoginTimeout()`), `sslmode` defaults **`prefer`** (not `require`). **`autosave=conservative` is a subtransaction bomb** (creates `SAVEPOINT` without releasing!). `flushCacheOnDdl`/`Deallocate` only bump the **single** connection observing the tag.
- **`LISTEN` isolation:** `PGConnection.getNotifications(timeout)` returns immediately unless txn state is `IDLE`, `timeout=0` **blocks forever**, and polling blocks concurrent statements. **Always** isolate PostgreSQL `LISTEN` onto a **dedicated non-pooled JDBC connection** outside HikariCP and PgBouncer transaction pools.
- **Memory, JIT & read-path physics:**
  - **`work_mem`:** Applies **per sort/materialization/bitmap node × parallel workers**; `Hash Join`/`HashAggregate`/`Memoize` use `work_mem * hash_mem_multiplier`. Keep global value conservative; elevate per-query via `SET LOCAL`. Monitor `max_parallel_workers` exhaustion jitter.
  - **`jit = off` globally on latency-sensitive OLTP:** Plan-time LLVM compilation adds tens–hundreds of ms `p99` jitter.
  - **Read-path write amplification & buffer-ring bypass:** Read-only `SELECT`s dirty buffers via lazy hint-bit writes (emitting FPIs under `data_checksums`/`wal_log_hints`) and opportunistic pruning. Bulk `UPDATE`/`DELETE`, TOAST fetches, and full `Index Scan`s bypass PG's 256 KB ring buffer and evict hot `shared_buffers`. Only `Bitmap Heap Scan` uses `posix_fadvise` (`effective_io_concurrency`); parallel plans charge 100% I/O (split CPU only; `Gather Merge` adds `1.05×` IPC stall).
  - **Cold-cache restart cliff:** After failover/restart with cold `shared_buffers` and OS page cache, `5,000` random reads × `5 ms = 25 s` (`100×+` cliff for 30–60 min). Restore hot set via **`pg_prewarm` / `autoprewarm`**.

## 3. Netty, Ktor, Sockets, TLS & Zero-Copy I/O

- **Event loops & buffer pooling:** Ktor `3.6.3` `ktor-server-netty` (Netty `4.2.22`) selects `KQueue` → `Epoll` → `Nio` (**zero stock `io_uring` dependency/wiring** — requires custom `configureBootstrap`). Lettuce `7.9` selects `Epoll > Kqueue > IOUring > NIO` (UDS excludes `io_uring`). Keep `PooledByteBufAllocator`, pair retained `ByteBuf`s with `release()` (`ResourceLeakDetector` in staging), and guard JNI against `FD_SETSIZE=1024`. Ktor does **not** explicitly set `TCP_NODELAY` or `ALLOCATOR` (inherits Netty defaults). **Never** run blocking disk I/O on event loops.
- **Ktor Netty runtime guards:** `runningLimit = 32` throttles **HTTP/1 only** (`NettyHttp2Handler` ignores it, lacks `maxConcurrentStreams`, uses `Channel.UNLIMITED` `contentActor`) — enforce HTTP/2 stream limits explicitly. `stop(grace, timeout)` runs `timeout` twice with `100 ms` per-group floors (up to `~2× timeout + 300 ms`); `gracePeriodMillis` is Netty's `quietPeriod`. `shareWorkGroup = true` pins calls onto I/O loops (blocking stalls sibling sockets). HTTP/1 `RequestBodyHandler` uses `Channel.UNLIMITED` — enforce app-level body limits. `Route.sse` auto-emits `X-Accel-Buffering: no`, `Cache-Control: no-store`, `Connection: keep-alive` (HTTP/1.x); direct `SSEServerContent` omits them. Heartbeat (`30 s` default) fires immediately; `DefaultServerSSESession` flushes under a `Mutex` per `send()`. Install `CallId` at app scope for `CallLogging` MDC (`CallIdConfig.generate()` uses non-CSPRNG `Random`, `verify` defaults `reject = false`).
- **TCP/socket tuning:**
  - **BDP (`Bandwidth × RTT`):** Even a 1 Gbps 1 ms LAN has `122.1 KB > 64 KB` unscaled window — verify RFC 7323 window scaling. Leave Linux auto-tuning (`tcp_rmem`/`tcp_wmem`) active (hardcoding tiny `SO_SNDBUF`/`SO_RCVBUF` disables auto-tuning!).
  - **`TCP_NODELAY`:** Enable (or coalesce via `writev()`) to avoid `40–200 ms` Nagle + Delayed ACK stalls on write-write-read RPCs.
  - **Modern loss/congestion:** RACK-TLP (RFC 8985), PRR (RFC 6937), CUBIC (RFC 9438, `β=0.7`, `C=0.4`), BBR+`fq`, DC TCP Incast (`200 ms` `TCP_RTO_MIN` stalls → `rto_min` / DCTCP RFC 8257).
  - **Proxy edge:** Upstream NGINX keepalive (`keepalive N` + client `keepalive_requests 1000`) cuts TCP/TLS churn; `proxy_buffering on` shields Ktor coroutines from slow clients (override `off` **only** on dedicated SSE/WS routes). Tune `somaxconn`/`fs.file-max`/`worker_rlimit_nofile`/`ip_local_port_range`.
- **TLS & HTTP client reuse:**
  - Software TLS costs **`< 1%` CPU** (benchmark TLS 1.3/AEAD — never drop crypto over guessed overhead). Tune per-conn TLS buffers (`~5 KB` vs. `~50 KB` OpenSSL default) and dynamic TLS record sizing (`~1,400 B` slow-start → `16 KB` bulk).
  - Share **singleton** `HttpClient` (JDK 21+ `AutoCloseable`). `jdk.httpclient.connectionPoolSize` defaults `0` (unbounded, HTTP/1.1 keep-alive only; **HTTP/2 multiplexes streams on 1 conn/origin**). `HttpURLConnection` defaults `http.maxConnections=5` idle-only (spawns transient unthrottled sockets beyond 5).
  - **JVM DNS TTL:** Set `networkaddress.cache.ttl=30` (and short `negative.ttl`) + HTTP pool `maxLifeTime` so JVMs don't pin dead failover IPs. **Note:** Lettuce's default `DnsAddressResolverGroup` uses Netty `DefaultDnsCache` and **ignores** JVM DNS properties unless overridden.
- **Direct buffers, zlib, `sendfile` & storage I/O:**
  - Reuse `ByteBuffer.allocateDirect()` slices (`java.nio.BufferPool.direct` MBean; `-XX:MaxDirectMemorySize=0` = `-Xmx`). Close `Inflater`/`Deflater`/zip streams in `try-with-resources` (promoted wrappers leak native zlib RAM invisible to NMT). New off-heap code targets **`VarHandle` + FFM API (JDK 22+)**, not deprecated `sun.misc.Unsafe` (JEP 471).
  - **Zero-copy `sendfile`:** Append-only logs transfer OS page cache → NIC bypassing JVM heap/GC. **Note:** TLS disables `sendfile` (`~20–30%` CPU overhead), as does message format down-conversion (v2→v1). Avoid per-message sync `fsync`; amortize commits over batches (~3% overhead at 100 ms for 1 KB msgs).
  - **Small files & ultra-low latency:** Millions of tiny files waste 4 KB blocks and inodes → pack into multi-GB append-only container files with **per-core RW files** + local SQLite mapping + compaction. For ultra-low-latency engines: `mmap` sequential WAL, O(1) price-level structures, single-threaded CPU-pinned loop, `/dev/shm` cache-line-padded ring buffers, SBE zero-copy encoding. OpenJDK 13+ uses `POSIX_SPAWN` (`jspawnhelper`), avoiding `fork()` overcommit on huge heaps.

## 4. Safe Parsing, LangSec, Copy-In & `RE2`

- **Regex ReDoS:** Untrusted or complex regexes on backtracking engines (`java.util.regex`) suffer exponential CPU stalls. Use **`RE2` / linear-time automata** (`re2j`), cap input lengths, and **hoist compiled `Pattern`/`Regex` to constants** (per-request compilation inside routers burns huge hidden CPU invisible to distributed tracing!).
- **LangSec safe parsing:** Prefer unambiguous non-Turing-complete, single-encoding formats with explicit finite-state parsers and **idempotent canonicalization** (`canonicalize(x) == x`). Fuzzing is a detector, **not** a parser-design mitigation.
- **Copy-in / pass-by-value vs. zero-copy TOCTOU:** **Never** validate mutable shared buffers or references across trust boundaries for "zero-copy speed" — copy untrusted bytes into callee-owned immutable memory/value objects first, validate once, and execute solely on the validated copy.

## 5. CPU Hierarchy, Cryptographic Performance & Constant-Time Intrinsics

- **Memory hierarchy multiplier:** Register read `~1 cycle` | L3 cache `~20 cycles` | DRAM `>= 100 cycles` → contiguous access patterns & compact structures yield **`100×` runtime swings**.
- **Symmetric, hash & MRAE profiles:**

| Primitive | Throughput / Memory Profile | Production Rule |
|---|---|---|
| **AES-NI** (`AESENC` ~4c lat / 1c tput) | Sequential CBC encrypt: `~40 c/blk` (`~736 MB/s` @ 2 GHz); **parallel CTR/GCM/CBC decrypt**: `~10 c/blk` (`~3 GB/s`) | Use JCA `AES/GCM/NoPadding` or `ChaCha20-Poly1305` (HotSpot AES-NI/constant-time intrinsics); avoid sequential CBC encrypt & naive T-table AES! |
| **`SHA-512` / `BLAKE2b` (`BLAKE2bp`)** | 64-bit `SHA-512` often beats 32-bit `SHA-256` on 64-bit CPUs; `BLAKE2b` hits `~2 Gbps+` | Prefer `BLAKE2b`/`SHA-512` over `SHA-256` for non-mandated high-rate hashing (never MD5/SHA-1). |
| **MRAE (`AES-SIV` RFC 5297, `AES-GCM-SIV` RFC 8452)** | **Two-pass, NOT streamable** — buffers full payload in RAM (OOM risk on huge files!) | **Chunk large streams** into bounded AEAD frames with unique per-chunk nonces/counters. |
| **ECC (`P-256`/`Ed25519`) vs. RSA** | 256-bit ECC signs **`~150×` faster** than RSA-4096 (`~15×` RSA-2048), `8×` smaller sig; RSA-2048 verify (`e=65537`, 17 mults) is **`~3×` faster** than ECDSA-256 verify | Default to `Ed25519`/`ECDSA P-256` (+ hybrid asymmetric/symmetric for bulk). Consider RSA-2048 only on proven sign-once/verify-many hot paths; mandate **RSA blinding + CRT post-verify**. |

- **Constant-time & side-channel guards:**
  - Naive T-table AES leaks keys via cache misses in hundreds of ops (shared cloud CPUs); unblinded RSA leaks remotely in `~1M` timings; short-circuit byte compares leak secrets byte-by-byte; multi-tenant OS/VM covert-channel floor is **`~1 bit/s`** (256-bit key in ~4 min → isolate root keys in KMS/HSM).
  - Use **`MessageDigest.isEqual`**, branchless primitives, and dummy KDF work. **NEVER** use `Thread.sleep` fixed delays to mask timing leaks (breaks under GC/scheduler jitter and enables thread-pool DoS!).
  - **Argon2id & auth budgets:** Calibrate memory-hard cost against modern GPUs; isolate on bounded `Dispatchers.IO.limitedParallelism(N, name)` behind pre-auth rate limits; bound pre-auth JSON/decompression CPU & heap; decrement retry counters **before** verify. For extreme-rate verification pipelines, evaluate offline statistical batch sampling with HSM-diversified MACs before paying real-time asymmetric signatures per item.
  - **PRNG & entropy:** Always `ThreadLocalRandom` (never shared `Random` CAS contention: `52 µs` vs. `3,763 µs`). Linux 5.6+ unifies `/dev/random` and `/dev/urandom` post-seed (`rngd`/egd only on older kernels; config at `$JAVA_HOME/conf/security/java.security`).

## 6. Binary Serialization, Codecs, Strings, Bitmaps & Async Logging

- **Binary wire craft:** Enforce explicit **endianness**, never trust implicit struct padding or cross-allocation contiguity (off-by-one silently corrupts), treat IEEE-754 floats as approximations, prefer **length-prefixed Pascal strings** (`O(1)` length + slice) over NUL-terminated, pack flags into power-of-two bitmasks. Benchmark **`lz4` / `zstd` / `Snappy` / `zLib`** on **all 4 axes**: RAM overhead, compress speed, decompress speed, ratio.
- **Serialization & JSON:** Protobuf / SBE beat JSON/XML CPU & bytes. In JSON: pull parser (`86–770 µs`, early-exit wins) > generic tree > Jackson `ObjectMapper` (`~1.5 ms`). **Share one singleton `ObjectMapper`** and global parser factory (per-call instances emit dynamic classes → Metaspace OOM). In JDK serialization: mark derived fields `transient`, keep object-graph identity (don't bypass handle tracking in `writeObject`), and interpose **`BufferedOutputStream`** between `ObjectOutputStream` and `GZIPOutputStream` (`21.3 ms → 5.7 ms`).
- **Decoded bitmap RAM math:** An RGBA image consumes **`width × height × 4 bytes`** decoded (4000×3000 = `48 MB` RAM!). Resize and re-encode server-side (`AVIF`/`WebP`) instead of shipping raw oversized assets.
- **Strings, JNI & collections:** Never `s += x` in loops (`2,463 µs → 38 µs` with `StringBuilder`; 1-line `+` uses `invokedynamic` cleanly). Keep `-XX:+CompactStrings` (default `true`, ~25% heap saved); consider G1 `-XX:+UseStringDeduplication`; `StringTable` is dynamic/concurrent since JDK 11. Pre-size `ArrayList`/`StringBuilder`/`ByteArrayOutputStream`. Keep **JNI critical regions tiny** (`Get*ArrayCritical` blocks safepoints via `GC Locker`).
- **Async logging:** Offload blocking log syscalls to a **bounded background queue** (cheaper than hot success path; explicit flush on shutdown + drop/saturation policy). Guard expensive args with **`isLoggable()` / lazy lambdas**. Log numeric IPs + epoch timestamps in high-volume access logs.

## 7. Temptation → Failure Trace → Sound Fix

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| N+1 client loop / JPA default `EAGER` | `66,817` round trips (`22.7 s`), app & DB 99% idle on wire RTT; more CPUs don't help. | Single set-based SQL `JOIN` / `JOIN FETCH` (or batched PK + L2). |
| Generous HikariCP × `N` pods straight to PG | Thousands of idle PG backends → `ProcArray` contention & burst meltdown. | Tight HikariCP + PgBouncer `transaction` mode (`max_prepared_statements > 0`). |
| PG `LISTEN` on pooled HikariCP/PgBouncer conn | `getNotifications` blocks sibling statements or silently breaks across tx-pooled backends. | Dedicated non-pooled JDBC connection outside poolers. |
| `jit = on` on OLTP or large global `work_mem` | LLVM adds tens–hundreds ms `p99` spikes; `work_mem × nodes × workers` OOMs DB host. | Global `jit = off` on OLTP; conservative `work_mem` + `SET LOCAL` per heavy query. |
| Encrypting multi-GB file via one `AES-SIV` call | Two-pass MRAE buffers entire plaintext in RAM → instant OOM crash. | Chunk stream into bounded AEAD frames (`AES-GCM` / `ChaCha20-Poly1305`) with unique counters. |
| `Thread.sleep(fixed)` to hide timing leak | Fails under JVM GC/scheduler jitter and turns auth endpoint into thread-pool DoS vector. | Constant-time `MessageDigest.isEqual`, JCA intrinsics, dummy KDF work. |
| Backtracking regex / per-request `Regex(...)` | Catastrophic backtracking freezes CPU (ReDoS); router compile burns hidden CPU invisible to traces. | `RE2` linear-time regex (`re2j`), hoisted constants, capped input lengths. |
| Zero-copy validation on mutable shared buffer | Caller mutates buffer between check and use (**TOCTOU bypass**). | Copy untrusted bytes into immutable callee-owned value object, validate once, use copy. |
| Unbuffered `ObjectOutputStream → GZIPOutputStream` | Writes 1 byte per call into block compressor (`4×` slower: `21.3 ms → 5.7 ms`). | Interpose `BufferedOutputStream` between object stream and gzip stream. |
| Per-request `ObjectMapper` / `s += x` in loop | Dynamic class gen bloats Metaspace → OOM; loop `+` runs O(N²) (`2,463 µs → 38 µs`). | Singleton `ObjectMapper`; explicit `StringBuilder` inside loops. |

## 8. Review Checklist
- [ ] Zero N+1 queries; bulk writes use `autoCommit=false` + batching; `PreparedStatement` cached in **one** layer; tight HikariCP + PgBouncer `transaction` mode; `LISTEN` on dedicated conn.
- [ ] OLTP Postgres sets `jit = off`, conservative global `work_mem`, and `pg_prewarm`/`autoprewarm`; `plan_cache_mode` checked on skewed queries.
- [ ] `TCP_NODELAY`, OS buffer auto-tuning, DNS TTL `30 s`, singleton `HttpClient` + `ObjectMapper`, NGINX keepalive + route-scoped SSE unbuffering, blocking disk I/O off event loops.
- [ ] `RE2` linear regexes hoisted to constants; LangSec canonicalization + immutable copy-in validation before execution.
- [ ] Constant-time JCA intrinsics (`AES-GCM`/`ChaCha20-Poly1305`), `MessageDigest.isEqual`, chunked MRAE streaming, bounded `limitedParallelism` for Argon2id, `ThreadLocalRandom`, no `Thread.sleep` masks.
- [ ] Explicit endianness + Pascal strings; 4-axis codec benchmark; server-side RGBA image resize; `BufferedOutputStream` before block compressors; async bounded logging with `isLoggable()`.
