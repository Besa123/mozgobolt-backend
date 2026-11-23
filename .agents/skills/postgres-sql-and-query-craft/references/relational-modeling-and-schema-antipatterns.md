# Relational Modeling, Normalization, Hierarchies & Schema Antipatterns

## 1. Proper Relation Criteria & Normal Forms (1NF–6NF)

### Five Proper Relation Criteria
A table is a proper relation only when:
1. **No implicit row order:** Results have arbitrary order unless `ORDER BY` is specified.
2. **No implicit column order:** Never reference columns by ordinal position (`SELECT *` + index lookup or column-less `INSERT VALUES(...)`).
3. **No duplicate rows:** Every table has a `PRIMARY KEY` (or `NOT NULL UNIQUE` candidate key).
4. **One atomic type and meaning per column across all rows:** A column value must mean the same thing on every row (violated by EAV `attr_value` and Polymorphic `entity_id`).
5. **No hidden physical components:** Storage pointers (`ctid`, `OID`) are not domain attributes.

### Normalization Progression & Myths Debunked
- **Purpose:** Normalization exists to **prevent update/insert/delete anomalies and enforce integrity declaratively** — NOT to micro-optimize every single query. Denormalization speeds one access path while penalizing all others; **normalize first, then measure before denormalizing**. Normalization has nothing to do with adding surrogate keys or EAV.
- **Normal Forms:**
  - **1NF:** Proper relation with **no repeating groups** — neither comma-separated lists inside one column nor numbered sibling columns (`tag1`, `tag2`, `tag3`).
  - **2NF:** With a composite PK `(a, b)`, every non-key attribute depends on the **entire** key, not a subset (e.g., `tag_coiner` depends on `tag`, not `(bug_id, tag)` -> move to `tags`).
  - **3NF:** Every non-key attribute depends directly on the key (no transitive dependency like storing `assigned_email` in `bugs` when it depends on `assigned_to -> accounts`).
  - **BCNF:** Across overlapping candidate keys, **every** determinant (even of key columns) is a candidate key (e.g., if `(bug_id, tag)` and `(bug_id, tag_type)` are candidate keys and `tag -> tag_type`, move `tag_type` to `tags`).
  - **4NF (>20% of 3NF business schemas violate this!):** Never bundle two or more independent many-to-many relationships into one intersection table (`bugs_accounts(bug_id, reported_by, assigned_to, verified_by)` forces nullable PKs and Cartesian row duplication -> split into `bugs_reported`, `bugs_assigned`, `bugs_verified`).
  - **5NF:** Never bundle independent M:N relationships that have a join dependency (`bugs_assigned(bug_id, assigned_to, product_id)` cannot record which products an idle engineer supports -> split into `bugs_assigned` + `engineer_products`).
  - **DKNF / 6NF:** DKNF expresses all rules via domain + key constraints (cross-column rules still require `CHECK`/triggers); 6NF splits every column into temporal history tables (Anchor Modeling — overkill for standard OLTP).
- **Point-in-Time Historical Facts Are NOT Redundancy:** Storing `orders.unit_price` alongside `products.current_price` does **not** violate 3NF — `orders.unit_price` captures the distinct historical fact of what the customer paid on that date after discounts (same for player-team-per-game rosters or credited actor names per film).

---

## 2. Multivalued Attributes, Keys & Foreign Key Integrity

### Ban Delimited Lists & Numbered Columns
- **Delimited Strings (`'12,34'`):** Destroy `FOREIGN KEY` and type validation (`'12,34,banana'`), force unindexed regex/substring cross-joins, break `COUNT`/`SUM`, force read-modify-write removals, break when values contain the delimiter, and cap cardinality by ID digit length. *(PostgreSQL native `bigint[]`/`text[]` arrays + `GIN` improve scalar search and `string_to_table()`/`unnest()` split legacy CSVs, **but PostgreSQL still cannot enforce element-wise `FOREIGN KEY` constraints on arrays**.)*
- **Numbered Multicolumn Attributes (`tag1`, `tag2`, `tag3`):** Force `OR` searches across every column, race on concurrent add/remove, cannot enforce cross-column uniqueness (`tag2 = tag3`), impose an arbitrary cap, and require `ALTER TABLE ADD COLUMN` + rewriting every query to grow. *(Legitimate ONLY when columns hold distinct semantic roles such as `reported_by`, `assigned_to`, `verified_by`.)*
- **Sound Fix:** Create a normalized **intersection / dependent table** (`PRIMARY KEY (parent_id, item_id)` + FKs + reverse index `(item_id, parent_id)`). Supports unlimited entries, per-association attributes (`added_at`, `is_primary`), and indexed joins.

### Primary Key, Surrogate Key & Sequence Gap Discipline
- **Every Table Must Have a `PRIMARY KEY`:** Prevents duplicate rows, enables FKs, and is required for PostgreSQL **logical replication** `UPDATE`/`DELETE` (tables without PK or `REPLICA IDENTITY` error on write replication).
- **PK Is a Constraint, Not a Mandatory `id` Column:**
  - **Intersection tables:** Never slap an unguarded `id bigint PRIMARY KEY` onto `(article_id, tag_id)` — it silently permits duplicate `(article_id, tag_id)` rows and inflates `COUNT(*)`. Use composite `PRIMARY KEY (article_id, tag_id)` directly (or if an ORM demands `id`, add `UNIQUE (article_id, tag_id)`).
  - **Descriptive PK Names:** Prefer entity-scoped PK names (`bug_id`, `account_id`) where conventions allow to prevent join column-name collisions in JSON/maps and enable concise `JOIN ... USING (bug_id)`.
- **`INT` vs. `BIGINT` Capacity Math:** At `10,000` inserts/min, signed 32-bit `INT` (`2.14B`) exhausts in **149 days**; signed 64-bit `BIGINT` (`9.22 × 10^18`, `2^32×` larger) lasts **1.75 billion years**. Default to `bigint GENERATED ALWAYS AS IDENTITY` (or PG 18+ `uuidv7()` for multi-node distributed generation; avoid random UUIDv4 as hot B-tree PK).
- **Sequence Gap & Concurrency Rules:**
  - **NEVER allocate IDs with `SELECT MAX(id) + 1`** (concurrent collision unless locking the entire table). Sequences intentionally operate outside transaction rollback so concurrent writers never block.
  - **NEVER fill gaps or renumber existing PKs:** Breaks external references/audit trails, risks reassigning a deleted/banned user's ID to an innocent new user, and the next sequence value immediately reopens a gap.
  - **NEVER build blocking per-group auto-increment counters or spawn one sequence per subgroup:** Compute contiguous display numbering or per-group ordinals at query time via **`ROW_NUMBER() OVER ([PARTITION BY group_col] ORDER BY sort_col, pk)`**.

### Declarative Foreign Keys & 11-Item Standard SQL / PostgreSQL FK Checklist
- **Poka-Yoke Over App Checks:** Omitting FKs forces app-side `SELECT`-before-`INSERT`/`DELETE` checks (vulnerable to TOCTOU races without table locks), periodic orphan-hunting scripts that cannot synthesize lost references, and silent corruption from other services or ad-hoc SQL. Use FKs (`ON UPDATE CASCADE`, `ON DELETE RESTRICT|CASCADE|SET NULL|SET DEFAULT`) so the DB enforces integrity atomically across all callers.
- **11-Item FK Checklist (PostgreSQL-Aligned):**
  1. **Direction:** Place the FK on the **many (child)** table (`child.parent_id REFERENCES parent`), never on the parent.
  2. **Creation Order & Mutual Cycles:** Create parent before child; break mutual A<->B cycles in 3 steps (`CREATE A`, `CREATE B (FK->A)`, `ALTER TABLE A ADD FK->B`); self-referencing FKs work inline.
  3. **Target Key:** Parent columns **must** form a full `PRIMARY KEY` or `UNIQUE` constraint/index (never a non-unique or partial prefix index).
  4. **Composite FKs:** Reference a composite parent PK with **one composite `FOREIGN KEY (a, b) REFERENCES parent(a, b)`**, never two separate single-column FKs.
  5. **Column Order:** Match the exact column order of the referenced composite key (swapped compatible types compile silently and then reject valid inserts!).
  6. **Data Types:** Use identical data types on child and parent columns (avoids creation errors and silent index-defeating casts on joins).
  7. **Collations:** String FKs must share matching character encoding and collation.
  8. **Pre-Existing Orphans:** Before adding a FK to a live table, probe orphans (`LEFT JOIN parent ON ... WHERE parent.pk IS NULL`), remediate, then add online via `ADD CONSTRAINT ... NOT VALID` + `VALIDATE CONSTRAINT`.
  9. **`SET NULL` Nullability:** `ON DELETE/UPDATE SET NULL` requires nullable child FK column(s) (**PG 15+** supports partial `ON DELETE SET NULL (col_list)` on composite FKs!).
  10. **Explicit Naming & Child Indexes:** Name constraints deterministically (`fk_child_parent`); **PostgreSQL does NOT auto-index child FK columns** — create child FK indexes explicitly (`CREATE INDEX CONCURRENTLY`) to prevent parent `UPDATE`/`DELETE` Seq Scans.
  11. **Table Persistence & Partitions:** Both tables must share persistence class (persistent <-> persistent, or temp <-> temp); PostgreSQL supports FKs on partitioned tables since PG 12.

---

## 3. Hierarchical Data (Trees & DAGs) Decision Matrix

Confirm whether the domain truly needs arbitrary depth before adopting complex tree structures (if depth is strictly fixed at 1–2 levels, plain Adjacency List suffices).

| Model | Tables | Child/Parent Query | Subtree / Ancestor Query | Insert / Move / Delete | FK Integrity | Best Fit & PG Notes |
|---|---|---|---|---|---|---|
| **Adjacency List + `WITH RECURSIVE`** | 1 | Easy (`parent_id`) | Easy (`WITH RECURSIVE`) | Easy (`O(1)` insert/move; `ON DELETE CASCADE` or promote children) | **Yes** | **Default choice** in PostgreSQL (8.4+); add PG 14+ `SEARCH DEPTH/BREADTH FIRST` + `CYCLE col SET is_cycle USING path` + `WHERE NOT is_cycle` + depth cap. |
| **Path Enumeration (`path` / `ltree`)** | 1 | Moderate | Easy (`ltree` `<@`/`@>` GiST/GIN; `LIKE '1/4/%'`) | Easy insert; subtree move rewrites descendant paths | **No** | Breadcrumbs & read-heavy shallow trees via PostgreSQL **`ltree`**; plain string paths share CSV delimiter/length fragility and lack FK checks. |
| **Nested Sets (`nsleft`, `nsright`)** | 1 | Hard (requires anti-join) | Fast (`BETWEEN`) | **Hard (`O(N)` renumbering `UPDATE` locks on insert/move)**; non-leaf delete auto-promotes | **No** | Read-mostly, almost-never-mutated static taxonomies only. |
| **Closure Table (`ancestor, descendant, path_length`)** | 2 | Easy (`path_length = 1`) | Fast (`WHERE ancestor = $1` / `descendant = $1`) | Clean (`O(depth)` rows) | **Yes** | **Most versatile** & **only model supporting DAGs / multi-parent nodes**; trades `O(depth)` extra rows per node for fast non-recursive reads. |

- **PostgreSQL Closure Table Recipes (Always include `(n, n, 0)` self-rows):**
  - *Insert child `new_id` under `parent_id`:* `INSERT INTO tree_paths (ancestor, descendant, path_length) SELECT ancestor, $new_id, path_length + 1 FROM tree_paths WHERE descendant = $parent_id UNION ALL SELECT $new_id, $new_id, 0;`
  - *Move subtree `root_id` under `new_parent_id` (PostgreSQL `DELETE ... USING`, NOT MySQL multi-table `DELETE`):*
    ```sql
    -- 1) Disconnect subtree from old external ancestors (keep internal & self edges)
    DELETE FROM tree_paths t1
    USING tree_paths t2, tree_paths t3
    WHERE t1.descendant = t2.descendant AND t2.ancestor = $root_id
      AND t1.ancestor   = t3.ancestor   AND t3.descendant = $root_id
      AND t3.ancestor  <> t3.descendant;
    -- 2) Reattach all subtree nodes to all new ancestors via CROSS JOIN
    INSERT INTO tree_paths (ancestor, descendant, path_length)
    SELECT sup.ancestor, sub.descendant, sup.path_length + sub.path_length + 1
    FROM tree_paths sup
    CROSS JOIN tree_paths sub
    WHERE sup.descendant = $new_parent_id AND sub.ancestor = $root_id;
    ```

---

## 4. Subtypes vs. EAV, Polymorphic Associations, Fluid Enums, Table Cloning & Blobs

### Subtypes vs. EAV ("Inner-Platform Effect") & Polymorphic Associations
- **Ban Entity-Attribute-Value (EAV):** Reimplements RDBMS metadata poorly in rows (`entity_id, attr_name, attr_value`). Sacrifices `NOT NULL`, SQL types, per-attribute FKs, and consistent attribute names (`date_reported` vs `report_date`), and explodes row reconstruction into `K` self-joins. *If forced to read legacy EAV:* fetch all rows for `entity_id` vertically in one query and hydrate in application code instead of self-joining `K` times.
- **Ban Polymorphic Associations (`entity_type` + `entity_id`):** Mixes metadata (table names) into data columns, making `FOREIGN KEY` constraints impossible and forcing multi-parent outer joins.
- **Four Sound Modeling Alternatives:**
  1. **Single Table Inheritance (STI):** 1 table with `subtype` discriminator + nullable subtype columns + PostgreSQL `CHECK` constraints enforcing required/forbidden columns per subtype. Best when subtypes & sparse columns are few.
  2. **Concrete Table Inheritance:** 1 independent table per subtype (+ `UNION ALL` view for shared columns). Best when queries rarely span subtypes; cannot enforce cross-table uniqueness or a single FK target.
  3. **Class Table Inheritance (CTI / Common Super-Table):** Base table `issues(issue_id, issue_type, ...)` + 1:1 subtype tables (`bugs`, `features`) whose PK is also FK to `issues`. Child tables (`comments`) reference `issues(issue_id)` with a real FK! **Close CTI single-subtype exclusivity declaratively in PostgreSQL:** declare `UNIQUE (issue_id, issue_type)` on `issues`, add `issue_type TEXT NOT NULL CHECK (issue_type = 'BUG')` to `bugs`, and declare `FOREIGN KEY (issue_id, issue_type) REFERENCES issues (issue_id, issue_type)` — makes it impossible for one row to exist in two subtype tables!
  4. **Reverse the Reference (for unrelated parents):** Create one intersection table per parent (`bugs_comments`, `features_comments`) with FKs to both sides (+ `UNIQUE (comment_id)` for 1:N) instead of putting `entity_type` on `comments`.
  5. **Semistructured `JSONB`:** Use ONLY when attributes are genuinely unbounded/dynamic per row (add `CHECK` constraints & targeted expression B-tree indexes for hot keys).

### Fluid Enumerations, Reserved Words & Data-Spawned Table/Column Cloning
- **Fluid Value Sets (`Lookup Table` vs. `ENUM` / `CHECK`):** Baking evolving lists (`status`, `salutation`, `category`) into `ENUM` or `CHECK (col IN (...))` requires DDL migrations to evolve, forces metadata parsing to populate UI pickers, and cannot softly retire obsolete values referenced by historical rows (and PostgreSQL `ENUM` has **no `DROP VALUE`** without type recreation/rewrite, and sorts by declaration ordinal). **Fix:** Use a **lookup table** (`PRIMARY KEY (code)` + `is_active boolean NOT NULL DEFAULT true`) referenced by a `FOREIGN KEY (code) REFERENCES lookup(code) ON UPDATE CASCADE`. Reserve `CHECK`/`ENUM` for truly immutable invariants (e.g., `start_at < end_at`).
- **Reserved Words Guard:** Never use SQL reserved keywords (`order`, `user`, `table`, `default`, `from`, `rows`, `row_number`, `to`) as unquoted identifiers; audit identifiers against newly reserved words before major PostgreSQL upgrades.
- **Ban Data-Spawned Table/Column Cloning (Never Let Data Spawn Schema Objects):** Never clone tables per year/tenant (`bugs_2024`, `bugs_2025`) or columns per period (`revenue_2024`, `revenue_2025`) — breaks on Jan 1, breaks FKs and cross-bucket `UPDATE`s, drifts schemas, and forces growing `UNION`s. Use declarative **horizontal partitioning** (`PARTITION BY RANGE/LIST/HASH`) for large tables and normalized **dependent tables** `(project_id, year, revenue)` for growing period columns.
  - **PostgreSQL Vertical Partitioning Nuance:** Unlike legacy MyISAM fixed-width `CHAR` myths, PostgreSQL auto-**TOAST**s large `TEXT`/`BYTEA`/`JSONB` (> ~2 KB) out-of-line. Split into a 1:1 satellite table in PostgreSQL **only** to keep a hot table's main heap rows narrow (higher buffer density, faster Seq Scans, and isolating frequently updated columns from wide cold columns for HOT updates).

### Database `BYTEA` vs. External Object Storage (S3) Contract
External file paths stored in `TEXT` bypass 6 database guarantees: `DELETE` GC, transaction isolation, `ROLLBACK` atomicity, snapshot-consistent backups, SQL ACLs, and path/existence validation.
- **Use `bytea` (auto-TOASTed, <= 1 GB; avoid legacy `lo`)** for small (< ~1 MB), low-churn blobs requiring strict ACID/rollback/backup coupling.
- **Use Object Storage (S3) + DB Metadata** for large/high-volume/CDN media **ONLY** when all 4 failure modes are engineered explicitly:
  1. **Immutable keys (UUID/content-hash):** Never overwrite objects in place (preserves reader isolation & rollback safety).
  2. **Upload-then-commit + Async GC:** Upload object before DB commit; on `DELETE` or abandoned upload, enqueue an outbox/tombstone record and sweep orphaned objects asynchronously (never `unlink`/`deleteObject` before `COMMIT`!).
  3. **DB-Backed AuthZ:** Serve private media via short-lived pre-signed URLs minted only after DB authorization checks (never guessable local `/var` paths or public buckets).
  4. **Coordinated Durability:** Enable bucket versioning, replication, and lifecycle retention aligned with DB PITR windows.

---

## 5. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| CSV IDs (`'12,34'`) or numbered columns (`tag1..tag3`) | Breaks FKs/types (`'banana'`), forces unindexed regex/`OR` scans, races on updates, caps list size arbitrarily. | Normalized intersection/dependent table `PRIMARY KEY (parent_id, item_id)` + FKs + reverse index. |
| Superfluous `id` PK on intersection table without `UNIQUE(a, b)` | Silently permits duplicate `(a, b)` pairs -> inflates `COUNT(*)` and joins. | Composite `PRIMARY KEY (a, b)` (or add `UNIQUE (a, b)` if ORM requires `id`). |
| Omitting FKs in favor of app `SELECT`-then-`INSERT`/`DELETE` | Concurrent write slips between check and `DELETE` (TOCTOU orphan); cron cleanup cannot recover lost references. | Declarative `FOREIGN KEY` (`NOT VALID` + `VALIDATE` online) + explicit child FK index in PG. |
| `SELECT MAX(id)+1`, gap-filling, PK renumbering, or per-group sequences | Concurrent duplicate-key collisions or table locks; renumbering breaks audits & reassigns deleted user IDs. | `bigint GENERATED ALWAYS AS IDENTITY` (or `uuidv7()`); accept gaps; compute ordinals via `ROW_NUMBER()`. |
| EAV or Polymorphic `entity_type`+`entity_id` | Loses `NOT NULL`, types, and FKs; attribute names drift; `K`-way self-joins explode. | STI (`CHECK`), CTI (`(id, subtype)` composite FK), reverse intersection tables, or `JSONB` for truly dynamic attributes. |
| Cloning `bugs_2025` / `revenue_2025` tables/columns or fluid `ENUM`s | App crashes on Jan 1; breaks FKs & cross-period updates; fluid `ENUM` cannot `DROP VALUE` or soft-retire history. | Declarative partitioning, normalized dependent tables, and lookup tables + FK + `is_active`. |
| Unlinking/mutating external files inside a DB transaction | `ROLLBACK` restores DB row while file stays permanently deleted; backups miss files; SQL ACLs bypassed. | `bytea` for `< 1 MB` ACID blobs; for S3 enforce immutable keys, outbox/GC sweep post-commit, and pre-signed URLs. |
