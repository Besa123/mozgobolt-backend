# Storage Engines, On-Disk Layouts, Flash/I/O Physics & Engine Selection

## 1. On-Disk Storage Layout: Heap vs. IOT, Slotted Pages & B-Tree Mechanics

### Heap-Organized vs. Index-Organized Tables (IOT) & Indirection Cost
- **PostgreSQL uses Heap-Organized Tables:** Heap pages store tuples in unordered write order; **every** index (primary and secondary) stores direct physical tuple locators (`ctid = (page_id, slot_id)`).
  - *Read win:* A secondary-index lookup needs only 1 index descent + 1 direct heap page fetch (no extra PK B-tree descent).
  - *Write amplification penalty:* Any non-HOT `UPDATE` (modifying an indexed column or overflowing the current heap page) relocates `ctid` and forces random writes + WAL FPIs into **every secondary index** on the table. Minimize secondary indexes, keep hot columns unindexed for HOT, and update only changed columns.
- **Index-Organized Tables (e.g., MySQL InnoDB):** Primary B+-tree leaves store complete rows in PK order (1 fewer seek on PK lookups and fast PK range scans); secondary indexes point to the **PK** instead of a physical offset (eliminating secondary-index rewrites on row move, at the cost of a double B-tree lookup on every secondary read and bloated secondary indexes when the PK is wide).
- **Hashed Files:** Direct bucket lookup (`O(1)` equality), zero range-scan support.

### Fixed-Size Slotted Pages, Overflow & Binary Integrity
- **Slotted-Page Contract (PostgreSQL 8 KB pages):** Fixed header (page LSN, flags, `pd_lower`/`pd_upper` free-space bounds, layout version) → left-growing **slot/line-pointer array** (kept in key order on index pages for `O(log2 n)` binary search via indirection pointers) → free gap → right-growing variable-size cells appended in insertion order.
  - External references use stable slot IDs (`(page_id, slot_id)`), allowing intra-page compaction/defragmentation without breaking external pointers.
  - Deleting cells removes/nullifies slot pointers (or marks MVCC dead), leaving scattered non-contiguous garbage bytes that require periodic defragmentation/vacuuming even when logical free space exists.
- **Overflow Pages & Blob Limits:** Variable-size payloads exceeding `page_size / fanout` spill into linked overflow pages (PostgreSQL **TOAST** table) so B-tree fanout never collapses. When *all* records are large binary payloads, store objects in dedicated blob/object storage (e.g., S3) rather than bloating database overflow chains.
- **Checksums vs. CRCs vs. Cryptographic MACs:**
  - Parity/XOR checksums miss multi-bit errors.
  - Per-page **CRCs / non-cryptographic checksums** (PostgreSQL `CRC-32C` WAL + `data_checksums` page headers) detect accidental multi-bit hardware/storage burst corruption without invalidating entire files — **NEVER** rely on them to detect adversarial tampering.
  - Tamper detection requires **cryptographic MACs / AEAD / hash chains** at the application or KMS layer.
- **Format Versioning & Alignment:** Never rely on implicit struct padding or host endianness in binary storage/wire formats; prefer length-prefixed strings (`O(1)` slice) and bitmask flags; version binary formats via immutable header prefixes, magic numbers, or dedicated version files (`PG_VERSION`).

### PostgreSQL `Blink-Tree` (Lehman-Yao) & Write-Path Optimizations
- **High Fanout, Low Height:** Unlike binary search trees (`O(log2 N)` random seeks and frequent rotations), B+-trees store values only in leaves and pack hundreds of separator keys per page (`log_K M` block transfers; upper levels stay pinned hot in RAM).
- **`Blink-Tree` High Keys + Right-Sibling Pointers:** Each node stores an upper-bound **high key** (`K_{N+1}`) and sibling link. During a concurrent **half-split** (new right sibling linked before parent pointer is installed), readers seeing `search_key > high_key` follow the right-sibling link without holding parent latches — keeping held latches constant and structurally preventing ascending-split deadlocks.
- **Breadcrumbs (`BTStack`):** Avoid persisting parent pointers; record the root-to-leaf descent path in an in-memory stack to propagate splits/merges upward.
- **Rightmost-Page `fastpath`:** Monotonically increasing keys (`bigint GENERATED ALWAYS AS IDENTITY`, PG 18 `uuidv7()`) hit the cached rightmost leaf directly, skipping full root-to-leaf descent, keeping leaf fill high, and eliminating random mid-tree splits and WAL FPI explosions caused by random UUIDv4 PKs.
- **Bottom-Up Bulk Loading:** Presorted data builds B-trees bottom-up at the leaf level with zero mid-tree splits and minimal RAM (only the rightmost spine).
- **Compression Trade-Offs:** Whole-file compression breaks random updates; page-wise compression risks unaligned multi-block reads unless backed by an indirection table (as in immutable LSM files); payload/column compression (TOAST `lz4`/`pglz`) decouples framing from compression. Always evaluate codecs on **4 axes**: RAM overhead, compression speed, decompression speed, and ratio.

---

## 2. Locks vs. Latches, Concurrency Families & Recovery Taxonomy

### Locks vs. Latches (Engine Boundary)
| Dimension | Locks (Logical Concurrency Control) | Latches (Physical Structure Integrity — PG `LWLock` / Buffer Pins) |
|---|---|---|
| **Protects** | Keys, rows, relations, transaction isolation | In-memory pages, B-tree splits/merges, shared-memory structs |
| **Duration** | Transaction (or statement) lifetime | Microseconds (single page read/mutation) |
| **MVCC / Lockless Txns** | Reduced/replaced by snapshots | **Always required** even in MVCC/OCC engines |
| **Deadlock Handling** | Waits-for graph detector (`deadlock_timeout`) or Wait-Die / Wound-Wait | **ZERO deadlock detector** — prevented structurally by strict ordering (`Latch Crabbing` / `Blink-Tree` right-link traversal) |

- **Two-Phase Locking (2PL) ≠ Two-Phase Commit (2PC):** 2PL (growing phase acquires all locks; shrinking phase releases; zero new locks after first release) enforces single-node serializability; 2PC is a distributed atomic commit protocol across partitions/nodes.
- **Deadlock Prevention vs. Detection:** Waits-for graph detects cycles periodically and aborts a victim; timestamp-priority prevention uses **Wait-Die** (older waits for younger, younger aborts) or **Wound-Wait** (older preempts/wounds younger, younger waits).
- **OCC vs. Timestamp Ordering vs. MVCC:**
  - **OCC** (Read → atomic backward/forward Validation → Write) performs well under low conflict but collapses under high-contention retry storms.
  - **Timestamp Ordering** tracks `max_read_ts` / `max_write_ts` per item (**Thomas Write Rule** ignores obsolete writes `ts < max_write_ts` when `ts >= max_read_ts`; aborted txns must restart with a fresh timestamp).
  - **Serializability ≠ Linearizability:** Serializability guarantees multi-operation transaction equivalence to *some* serial order; linearizability guarantees single-object real-time recency order.

### Recovery Policies: ARIES vs. PostgreSQL No-Undo MVCC
- **Steal / No-Steal:** `Steal` lets the buffer manager evict dirty pages from uncommitted transactions (prevents RAM exhaustion on large txns, requires rollback filtering/undo); `No-Steal` forbids evicting uncommitted dirty pages.
- **Force / No-Force:** `No-Force` commits via sequential WAL `fsync` without flushing random data pages (fast commits, requires Redo); `Force` flushes all dirty pages at commit (slow random I/O).
- **ARIES (`steal`/`no-force`):** Three phases — **Analysis** (dirty page table + active txns) → **Redo** (physical/physiological repeating history) → **Undo** (logical reverse-order rollback writing **CLRs** so crashes mid-recovery never repeat undone work) — plus fuzzy checkpoints (`begin_checkpoint` / `end_checkpoint`).
- **PostgreSQL Distinction (`steal`/`no-force`, Redo-Only):** PostgreSQL uses fuzzy checkpoints and physiological WAL redo **with ZERO ARIES undo log or undo phase**. Uncommitted/aborted tuples stolen to disk carry `xmin`/`xmax` resolved via `pg_xact` (`CLOG`), remain invisible to all readers, and are reclaimed asynchronously by `VACUUM`. Trade-off: instant abort and fast redo-only crash recovery, at the cost of dead-tuple bloat after rolled-back bulk writes.

---

## 3. SSD Flash Physics, Log Stacking & I/O Alignment

- **SSD Geometry & Flash Translation Layer (FTL):**
  - Read/program unit = **page** (2–16 KB); erase unit = **erase block** (64–512 pages, written sequentially after erase).
  - The **FTL** maps logical to physical pages, performs **wear leveling** (finite program/erase cycles), and runs background **garbage collection** (relocating live pages out of partially dead blocks before erasing). Random and unaligned writes trigger heavy FTL GC pauses and write amplification.
- **The Log-Stacking Penalty:**
  - Stacking uncoordinated log/CoW layers (**DB WAL/LSM → CoW/Log Filesystem [ZFS/Btrfs] → SSD FTL**) duplicates metadata/GC work. When an upper layer discards a segment misaligned with lower-layer erase blocks, the lower layer copies and relocates live neighbors needlessly.
  - **Interleaved Write Streams:** Running concurrent sequential streams (e.g., `pg_wal` + heap/checkpoint writes) onto one physical disk interleaves blocks into random physical writes, destroying sequentiality and triggering FTL fragmentation.
- **Concrete Alignment Rules (DB-Admin/IaC **(B)**):**
  1. Align partitions and filesystem block sizes to PostgreSQL's **8 KB** page size (e.g., `recordsize=8k` on ZFS if used); mount with `noatime`.
  2. Isolate write-heavy **`pg_wal`** onto a dedicated block device/volume separate from heap/index data.
  3. On Linux/ext4/XFS, keep **`data_sync_retry = off`** (Linux clears dirty flags on failed `fsync()` and `errseq_t` does not report prior writeback errors to newly opened FDs — retrying `fsync()` silently loses data!).
  4. On PG 18+, evaluate native Asynchronous I/O (`io_method = worker` default or `io_uring` on modern Linux) to eliminate synchronous read stalls without forfeiting readahead.

---

## 4. Storage Engine Selection, RUM Conjecture & Anti-Hype Benchmarking

### Three Design Axes & The RUM Conjecture
Every storage structure trades along **Buffering**, **Immutability**, and **Ordering**, bounded by the **RUM Conjecture** (**R**ead, **U**pdate, **M**emory/Space overhead — improving any two degrades the third):

| Engine / Structure | Buffering / Immutability / Ordering | Strengths | Core Trade-Offs / Failure Modes |
|---|---|---|---|
| **Mutable B+-Tree (PostgreSQL)** | Page cache / Mutable / Ordered | Low read amp (point + range), ACID MVCC, rich SQL | High write amp on random/non-HOT updates (8 KB pages + FPIs + all secondary indexes); 50–90% page fill + bloat |
| **Copy-on-Write B-Tree (LMDB)** | `mmap` / Immutable CoW / Ordered | Zero WAL/compaction, latch-free MVCC readers, crash-atomic | Single-writer serialization; full root-to-leaf path copy amp; no sibling links |
| **Lazy B-Tree (WiredTiger / LA-Tree)** | Per-node skiplist or subtree buffers / Mutable / Ordered | Amortizes repeated random writes to hot leaves | Read-time merge/reconciliation + higher RAM footprint |
| **Bw-Tree + LLAMA** | Delta chains + LSS buffers / Immutable / Consolidated ordered | Lock-free CAS mapping table; epoch-based reclamation; GC consolidates deltas | Read cost grows with delta chain length; complex SMO cooperation |
| **Multicomponent LSM (RocksDB / Cassandra)** | Memtable + WAL / Immutable SSTables / Ordered | High sequential ingest throughput; 100%-packed immutable files | Deferred write amp (leveled compaction 10–30×); read amp across SSTables (mitigated by **Bloom filters** — 0 false negatives); **size-tiered table starvation** & **tombstone resurrection** if dropped before bottommost level / `gc_grace_seconds` |
| **Unordered LSM (Bitcask / WiscKey)** | Append-only log / Immutable / Unordered (WiscKey: sorted key LSM + unordered `vLog`) | Bitcask: 1-seek `O(1)` point reads, no separate WAL; WiscKey: low write amp for large values | Bitcask: all keys must fit in RAM, zero range scans; WiscKey: random I/O on range scans + key-tree liveness scan for `vLog` GC |
| **Column-Oriented (ClickHouse / Parquet)** | Batch / Immutable / Column-contiguous | Scans only queried columns, SIMD vectorization, high per-type compression | Slow single-row OLTP point updates; requires virtual-ID tuple reconstruction |
| **Wide-Column (Bigtable / HBase / Cassandra)** | Memtable + SSTable / Immutable / Row-wise per column family | Fast row-key/prefix lookups & time-versioned column families | **NOT columnar!** Poor fit for ad-hoc OLAP scans across arbitrary columns |

- **Critical Write-Amp Nuance:** Never claim "LSM always has lower write amp than B-tree." B-tree write amp comes from repeated full-page dirty writebacks, FPIs, and secondary-index updates; LSM write amp comes from multi-level compaction rewrites. Always measure on your real workload.
- **TTL / Time-Series Twin Pattern:** In LSM stores, **Time-Window Compaction Strategy (TWCS)** drops expired time-bucket files with zero rewrite amplification. In PostgreSQL, achieve the exact same physics via daily/weekly **range partitioning + `DETACH PARTITION CONCURRENTLY` + `DROP TABLE`** instead of row-by-row `DELETE` + `VACUUM` storms.
- **Anti-Hype Evaluation & Soak-Benchmark Rule:** Never select a database from popularity rankings, language, or buzzwords. Define schema/record sizes, clients, access patterns, R/W rates, growth, expansion/maintenance workflows, and upgrade history upfront. Run **long-running realistic soak benchmarks** (short in-RAM YCSB/TPC-C bursts hide B-tree fragmentation, MVCC bloat, LSM compaction storms, and SSD FTL GC cliffs). Lack of a realistic randomized stress tool is a red flag; prefer a store that writes slightly slower over one that risks data loss.

---

## 5. Failure Traces

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| Setting `data_sync_retry = on` on Linux after checkpoint `EIO` | Linux clears dirty bits on failed writeback & hides prior `EIO` from newly opened checkpointer FDs -> retry returns `0` -> checkpoint advances & recycles WAL -> permanent silent data loss | Keep `data_sync_retry = off` on Linux/ext4/XFS (PANIC + WAL replay); fix storage hardware |
| Updating a hot column on a PG heap table with 8 secondary indexes | Non-HOT update moves `ctid` -> random writes + WAL FPIs into **all 8 indexes** (unlike InnoDB PK indirection) -> IOPS & bloat cliff | Keep hot columns unindexed (HOT), set `fillfactor < 100`, update changed cols only, drop unused indexes |
| Random UUIDv4 PK on high-ingest B-tree table | Defeats rightmost-page `fastpath`, scatters writes across random leaves, triggers 50%-fill splits, thrashes cache & inflates FPIs | Use `bigint GENERATED ALWAYS AS IDENTITY` or PG 18 `uuidv7()` |
| Unaligned CoW FS + SSD FTL or interleaved `pg_wal` + heap streams on one disk | Misaligned discards trigger FTL live-page relocation; interleaved writes destroy sequentiality -> write amp & p99 GC spikes | Align FS/partition to 8 KB pages, mount `noatime`, isolate `pg_wal` on a dedicated volume |
| Row-by-row `DELETE` + `VACUUM` for TTL telemetry | Continuous page fragmentation, dead-tuple bloat, index vacuum churn, and SSD write amp | Time-range partition + `DETACH PARTITION CONCURRENTLY` + `DROP TABLE` (TWCS equivalent) |
| Relying on `data_checksums` (CRC) for tamper detection | CRCs detect accidental hardware bursts only; trivially forged by an attacker with disk/backup write access | Keep `data_checksums` for bit-rot AND enforce app/KMS AEAD/HMAC/hash-chains for tamper resistance |
| Judging a storage engine from a 5-minute synthetic benchmark | Working set fits in RAM/memtable, hiding steady-state B-tree bloat, LSM compaction cliffs, and FTL GC | Run multi-hour realistic soak benchmarks sized to steady-state disk footprint & real R/W mix |
