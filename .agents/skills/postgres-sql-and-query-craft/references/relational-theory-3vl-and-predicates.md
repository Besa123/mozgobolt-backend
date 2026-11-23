# Relational Theory, 3VL, Predicate Logic, Empty Sets & View Semantics

## 1. Relational Foundations, Closure & Set vs. Bag Discipline

- **Relation vs. Relvar & Uniform Representation:** A *relation* is an immutable value (unordered heading of named typed attributes + unordered set of tuples); a *relvar* (`CREATE TABLE`) is a mutable variable holding a relation. Never expose SQL column ordinals, implicit physical row order, `ctid`, or `SELECT *` shapes as logical contracts — every fact belongs in explicit named attribute values.
- **Closure & Alias Discipline:** Every relational query producing a table for downstream composition must preserve closure:
  - Always alias every computed expression and every duplicate column name with `AS` (anonymous or duplicate output columns break outer queries and JSON/ORM maps).
  - Always **dot-qualify every column** with an explicit range-variable alias (`s.city`, `sp.sno`) in multi-table queries and correlated subqueries; adding a column with the same name to an inner table later otherwise **silently captures** an unqualified outer column reference with zero error.
  - Never use `NATURAL JOIN` (adding shared audit columns like `updated_at` or `status` silently alters join predicates with zero error -> always use explicit `JOIN ... ON` / `USING (explicit_cols)`).
  - Never rely on positional set operations: PostgreSQL does **not** implement SQL `UNION/INTERSECT/EXCEPT CORRESPONDING` -> always align explicit named column lists in identical order and identical types across all branches (mismatched numeric/text types trigger implicit coercion that can emit rows present in *neither* operand!).
  - Apply `ORDER BY` only at the outermost presentation or pagination boundary — ordered output is a cursor/sequence, not a relation.
- **Irreducible Candidate Keys & Set vs. Bag Semantics:**
  - Every base table must declare at least one **irreducible** candidate key (`PRIMARY KEY` or `UNIQUE` where no proper subset is unique). Declaring a reducible superkey weakens integrity enforcement and propagates redundant functional dependencies into referencing tables.
  - **Duplicate multiplicity breaks algebra & optimization:** On duplicate-allowing tables or duplicate-producing 1:N joins, logically equivalent queries return wildly different row multiplicities (e.g., `SELECT sno FROM s JOIN sp` duplicates suppliers whereas `WHERE sno IN (SELECT sno FROM sp)` does not), `"delete one duplicate"` is ambiguous, and optimizer rewrites lose equivalence.
  - Use **`UNION`** for true set union, and **`UNION ALL`** only when branches are **provably disjoint** (avoiding pointless `Sort`/`HashAggregate` deduplication). Use `SELECT DISTINCT` or semijoins (`EXISTS`) whenever projecting across 1:N joins. Remember `INTERSECT ALL` and `EXCEPT ALL` propagate existing multiplicities.
- **Equality Substitutability & Nondeterministic Collations:**
  - True equality requires substitutability: if `a = b` is `TRUE`, every operator `f(a)` must agree with `f(b)`.
  - **`CHAR(n)` (`bpchar`) & ICU Nondeterministic Collations (`deterministic = false`):** `CHAR(n)` ignores trailing spaces in `=` while preserving/diverging in `length()`/`LIKE` (ban `CHAR(n)` -> use `TEXT`). Nondeterministic collations (e.g., case/accent-insensitive ICU) make distinct byte strings compare equal, turning `DISTINCT`, `GROUP BY`, `MIN`/`MAX`, `UNION`, and `UNIQUE` indexes **possibly nondeterministic** (arbitrary representative selected; `LIKE` unsupported until PG 18). Use deterministic collations (`C.UTF-8` / deterministic ICU) for keys, identifiers, and constraints, and canonicalize Unicode NFC/case at write ingress.
- **1NF Atomicity vs. Base-Table Structured Columns:** True 1NF means every tuple holds exactly one value of its declared type in every attribute position (no nulls, no unencapsulated repeating columns `tag1..tag3`). Structured values (`JSONB`, arrays, composites) do not technically violate 1NF, **but** nesting symmetric relational facts inside base-table structured attributes creates asymmetric updates and awkward queries — normalize symmetric relationships into child tables with FKs and reserve `JSONB`/arrays for genuinely opaque/semi-structured documents or transient presentation aggregates (`jsonb_agg`/`array_agg`).

---

## 2. Three-Valued Logic (3VL), NULL Traps & Missing-Information Modeling

SQL `NULL` is a non-value marker ("missing"), producing 3VL over `{TRUE, FALSE, UNKNOWN}` (`FALSE` dominates `AND`; `TRUE` dominates `OR`; `NOT UNKNOWN = UNKNOWN`; `WHERE` keeps only `TRUE`).

### Six Broken Classical Identities Under 3VL
1. **Excluded Middle Fails (`p OR NOT p` != `TRUE`):** `WHERE city = city` drops `NULL` rows. `WHERE s.city <> p.city OR p.city <> 'Paris'` drops `(S1, P1)` when `p.city IS NULL`, even though for *every* possible real-world city value at least one disjunct is true!
2. **Contradiction Fails (`p AND NOT p` != `FALSE`):** Evaluates to `UNKNOWN` when `p` is `UNKNOWN`.
3. **Boolean & Composite Negation Diverge:**
   - For nullable booleans: **`NOT b` != `b IS NOT TRUE`** (when `b IS NULL`, `NOT b` is `UNKNOWN` [rejected by `WHERE`], whereas `b IS NOT TRUE` is `TRUE` [kept!]). Always declare boolean columns `NOT NULL`, or write explicit `IS TRUE` / `IS NOT TRUE`.
   - For composite/row values `r = (1, NULL)`: **BOTH `r IS NULL` AND `r IS NOT NULL` evaluate to `FALSE`!** Therefore `NOT (r IS NULL)` (`TRUE`) != `r IS NOT NULL` (`FALSE`). Never test partially-nullable row constructors with `IS [NOT] NULL` — test individual scalar columns or use `IS [NOT] DISTINCT FROM`.
4. **Equality Transitivity Fails:** `a = b AND b = c` does NOT safely entail `a = c` when `b` is nullable (unsafe predicate transitive closure).
5. **SQL's 3-Way NULL Inconsistency:** Comparisons treat `NULL = NULL` as `UNKNOWN` (not equal); default `UNIQUE` treats NULLs as distinct (use PG 15+ `UNIQUE NULLS NOT DISTINCT` when at most one `NULL` is legal); `DISTINCT`, `GROUP BY`, `UNION`, `INTERSECT`, and `EXCEPT` treat all NULLs as equal duplicates!
6. **`CHECK` Accepts `UNKNOWN` & `NOT IN` Poisons to Zero Rows:**
   - **`CHECK (qty > 0)` PASSES on `INSERT (NULL)`** because `CHECK` rejects only `FALSE`, violating the Assignment Principle (`INSERT` succeeds, then `WHERE qty > 0` excludes the row!). Always pair `CHECK` with `NOT NULL` (or explicit `IS NOT NULL`).
   - **`DEFAULT` is NOT a constraint:** `col text DEFAULT 'x'` still allows explicit `INSERT (NULL)` -> pair with `NOT NULL`.
   - **`x NOT IN (SELECT y FROM t)`** expands via De Morgan's Law to `x <> y1 AND x <> y2 AND ...`; a single `NULL` in `t.y` turns every row to `UNKNOWN` -> **0 rows returned** and blocks Hash Anti-Join. Always rewrite as **`WHERE NOT EXISTS (SELECT 1 FROM t WHERE t.y = outer.x)`**.

### Practical Missing-Information & 2VL-Restoration Rules (PostgreSQL 14–18)
- **Default `NOT NULL` + Decomposition When Semantics Diverge:** Default every base column `NOT NULL`. When an optional attribute applies only to a subset of entities, carries distinct business reasons for absence ("unknown" vs. "not applicable" vs. "not yet supplied"), or participates in FKs/uniqueness/authz, decompose vertically into a separate optional-fact table (or explicit `(entity_id, reason)` / tagged state) rather than overloading one nullable column. Reserve full 6NF decomposition for high-invariant sub-predicates because PostgreSQL lacks `CREATE ASSERTION` and native multi-relvar assignment (so cross-table mutual-exclusion/coverage constraints require triggers + locking, and excessive joins add `24 B` tuple-header overhead).
- **Never Replace `NULL` with Magic Sentinels (`-1`, `'N/A'`, Dummy Parent Rows):** Sentinels silently poison `AVG()`/`SUM()`, force bogus FK parent rows, and collide once the sentinel becomes valid data. Watch for quoted `'NULL'` string literals (`col <> 'NULL'` accidentally matching).
- **When `NULL` Is Deliberately Retained (or Manufactured by `LEFT JOIN`), Restore 2VL Explicitly:**
  - **`IS [NOT] DISTINCT FROM`:** Always returns `TRUE`/`FALSE` (`NULL` equals `NULL`). Mandatory for:
    - Boolean aggregates (`bool_and(pos IS NOT DISTINCT FROM 1)` — plain `bool_and(pos = 1)` skips `NULL` rows!).
    - No-op update / row-diff guards (`(t.c1, t.c2) IS DISTINCT FROM (s.c1, s.c2)` — `<>` returns `NULL` on `NULL <-> value` flips and silently drops updates!).
  - **`LEFT JOIN` Hygiene:** Put right-table filters in `ON` (`LEFT JOIN r ON r.fk = l.pk AND r.active`), never in `WHERE` (which silently turns `LEFT JOIN` into `INNER JOIN`). Count matched right rows with `count(r.pk)` or `count(r.*)`, never `count(*)`.
  - **Composite FKs:** Default `MATCH SIMPLE` silently skips FK validation whenever *any* column in a composite FK is `NULL` -> make columns `NOT NULL` or specify `MATCH FULL`.
  - **Explicit `CASE ... ELSE`:** Omitting `ELSE` implicitly returns `NULL` -> always specify `ELSE` explicitly.
  - **Division Hygiene:** Cast integer operands to `numeric` (or multiply by `100.0`) before dividing (`ceil(100 * a / b)` truncates before `ceil`), and wrap denominators in `NULLIF(denom, 0)` to prevent `22012 division_by_zero`.

---

## 3. Formal Predicate Logic, Quantifiers & Non-Short-Circuiting Guards

### Systematic Calculus-to-SQL Derivation Laws
Formalize natural-language requirements into predicate logic **before** writing complex SQL — it exposes ambiguities immediately (e.g., *"every part they supply is in the same city"* is ambiguous between *"at most 1 distinct city, allowing 0 or 1 parts"* vs. *"at least 2 parts all sharing one city"*).

| Logical Form | Provably Equivalent SQL Form (Over 2VL / `NOT NULL`) | Key Caveat |
|---|---|---|
| Implication `p -> q` | `(NOT p) OR q` ≡ `NOT (p AND NOT q)` ≡ `NOT q -> NOT p` | Never write `CASE WHEN p THEN q END` without `ELSE TRUE` (missing `ELSE` yields `NULL`). |
| Universal `FORALL x (p(x))` | `NOT EXISTS (SELECT 1 FROM X WHERE NOT (p(x)))` | **Vacuous truth:** returns `TRUE` when `X` is empty! Add `AND EXISTS (SELECT 1 FROM X)` if empty range should be `FALSE`. |
| Existential `EXISTS x (p(x))` | `EXISTS (SELECT 1 FROM X WHERE p(x))` | Short-circuits on first witness; prefer over `COUNT(*) > 0`. |
| Exact Uniqueness `UNIQUE x (p(x))` | `(SELECT count(*) FROM (SELECT 1 FROM X WHERE p(x) LIMIT 2) s) = 1` | PostgreSQL does **NOT** support SQL `UNIQUE (subquery)` predicate (which means *at most one*, `TRUE` on empty — not *exactly one*!). |

- **Non-Short-Circuiting `AND`/`OR` (CRITICAL PostgreSQL Trap):** Never assume left-to-right operand evaluation in `WHERE` or `CHECK` (`WHERE x > 0 AND 100 / x > 5`, `WHERE is_int(s) AND s::int > 5`, `WHERE x >= 0 AND sqrt(x) <= 100`). PostgreSQL's planner freely reorders `AND`/`OR` operands by cost, selectivity, and index pushdown -> runtime crash! Guard unsafe expressions with **`CASE WHEN x > 0 THEN 100 / x > 5 ELSE false END`** (note: constant subexpressions still fold at plan time) or **`NULLIF(x, 0)`** (and PG 16+ `pg_input_is_valid()`).
- **Ban Subquery `ALL`/`ANY` Quantifiers (Keep Array `= ANY($1::type[])`):**
  - `x <> ALL (SELECT ...)` equals `NOT IN` (poisoned by `NULL`).
  - `x > ALL (SELECT y FROM empty)` is **vacuously `TRUE`** (returns every row!), whereas `x > (SELECT max(y) FROM empty)` compares `x > NULL` -> `UNKNOWN` (returns **0 rows**!). Rewrite subquery `ALL`/`ANY` explicitly with `NOT EXISTS` / `EXISTS`.
  - **PostgreSQL exception:** Keep **`col = ANY($1::bigint[])`** strictly for typed **array parameter binding** (enables B-tree `ScalarArrayOpExpr` index scans without dynamic `IN` lists; remember empty arrays return `FALSE` and `NULL` array elements yield `UNKNOWN`).

---

## 4. Empty-Set, Range & Tuple-Comparison Traps

Verify every aggregate, subquery, grouping, and cursor query against an **empty input set** (`0` rows):

- **Aggregate & `GROUP BY ()` Cardinality Split:**
  - `SELECT count(*) FROM t WHERE false` -> **1 row `(0)`**, whereas `SELECT sum(1) FROM t WHERE false` -> **1 row `(NULL)`** (`COUNT(*)` != `SUM(1)` on empty tables!).
  - `SELECT sum(qty) FROM t WHERE false` (implicit `GROUP BY ()`) -> **1 row `(NULL)`** (`HAVING count(*) = 0` also returns 1 row!).
  - `SELECT k, sum(qty) FROM t WHERE false GROUP BY k` -> **0 rows**!
  - `HAVING sum(qty) < 250` silently drops 0-child groups because `SUM` yields `NULL` (`NULL < 250` is `UNKNOWN`) -> drive from the parent entity (`LEFT JOIN` / correlated subquery) and wrap with **`COALESCE(SUM(qty), 0)`**.
- **Empty Subquery Coercion:**
  - Scalar subquery `(SELECT qty FROM sp WHERE false)` returning 0 rows silently coerces to **`NULL`** (`> 1` rows raises `21000 cardinality_violation`). Wrap with `COALESCE(..., 0)` when a numeric zero is intended.
  - Row subquery returning 0 rows coerces to an **all-`NULL` row `(NULL, ..., NULL)`** (not an empty set!).
- **Lexicographical `ROW(a, b) > ($1, $2)` & `BETWEEN` Asymmetry:**
  - `(a, b) > ($1, $2)` means `a > $1 OR (a = $1 AND b > $2)` — ideal for composite B-tree **keyset pagination**, **provided** (a) every cursor column is `NOT NULL` (any `NULL` turns the tuple comparison to `UNKNOWN` and drops rows!) and (b) sort directions match (`ORDER BY a DESC, b ASC` cannot use one tuple inequality; expand to `(a < $1) OR (a = $1 AND b > $2)`).
  - `x BETWEEN a AND b` is strictly `x >= a AND x <= b` (returns `FALSE` when `a > b`, inclusive on both ends -> breaks half-open time windows). Always use half-open **`ts >= $start AND ts < $end`** or `tstzrange` for timestamps/continuous intervals.

---

## 5. Views, Snapshots & Immediate vs. Deferred Constraints

- **Views as Virtual Relvars & `WITH CASCADED CHECK OPTION`:**
  - Views evaluate via **query substitution + relational simplification** (never materialize ordinary views during retrieval). Define output names via `AS` inside the `SELECT` list rather than a separate column-name list on `CREATE VIEW v (c1, c2)` to prevent drift.
  - PostgreSQL auto-updates only simple single-table views (no `DISTINCT`, `GROUP BY`, `HAVING`, `LIMIT`, `UNION`, SRFs, windows, or joins); complex writable views require `INSTEAD OF` triggers.
  - **Assignment Principle on Views:** Always attach **`WITH CASCADED CHECK OPTION`** to updatable filtered views so `INSERT`/`UPDATE` cannot write a row that immediately vanishes out of the view's predicate (and checks all underlying views). **NEVER use `WITH LOCAL CHECK OPTION`** (skips predicates of underlying views that omitted `CHECK OPTION`).
  - **Security Views (PG 15+):** Combine `WITH (security_barrier = true, security_invoker = true)` + `WITH CASCADED CHECK OPTION` for writable restricted views.
  - **Views vs. Snapshots (`MATERIALIZED VIEW`):** Never conflate a live virtual `VIEW` with a `MATERIALIZED VIEW` (a physically stored snapshot cache that is stale until `REFRESH MATERIALIZED VIEW [CONCURRENTLY]`).
- **Constraints, Empty-Table Vacuity & Immediate vs. `DEFERRABLE` Checking:**
  - **Golden Rule:** No committed or observable database state may violate a declared constraint. Because an inconsistent database is a contradictory set of propositions, queries evaluated against a temporarily invalid state can return arbitrary wrong answers.
  - PostgreSQL has **NO `CREATE ASSERTION`** and forbids subqueries in `CHECK` constraints; row-level `CHECK` constraints pass **vacuously on empty tables** (`0` rows). Enforce non-empty or cross-table invariants via FKs, exclusion constraints (`EXCLUDE USING`), triggers, or transactional app guards.
  - **Immediate Checking by Default:** Keep constraints immediate (`NOT DEFERRABLE`). Reserve `DEFERRABLE INITIALLY DEFERRED` strictly for cyclic FK inserts or PostgreSQL's row-by-row `UNIQUE` check during multi-row shift updates (`UPDATE t SET pos = pos + 1`). When deferring, **never read dependent tables** in the same transaction before running `SET CONSTRAINTS ... IMMEDIATE` (note PG distinction: `NO ACTION` is deferrable, whereas `RESTRICT` is ALWAYS immediate).

---

## 6. Failure Traces (`Temptation -> Failure Trace -> Sound Fix`)

| Temptation / Bug | Exact Failure Trace | Sound Fix |
|---|---|---|
| `WHERE x > 0 AND 100 / x > 5` (assuming short-circuit `AND`) | Planner reorders predicates by cost/index pushdown -> evaluates `100 / x` at `x = 0` -> `22012 division_by_zero`. | `CASE WHEN x > 0 THEN 100 / x > 5 ELSE false END` or `100 / NULLIF(x, 0) > 5`. |
| `CHECK (qty > 0)` without `NOT NULL` | `INSERT (NULL)` evaluates `qty > 0` to `UNKNOWN` -> `CHECK` passes, violating Assignment Principle (`WHERE qty > 0` hides it). | Always declare `NOT NULL` alongside `CHECK` (or `CHECK (qty IS NOT NULL AND qty > 0)`). |
| `WHERE x NOT IN (SELECT y FROM t)` or `x > ALL (SELECT y FROM empty)` | Single `NULL` in `t.y` returns 0 rows; `> ALL (empty)` returns ALL rows (vacuous `TRUE`) while `> (SELECT max(y) FROM empty)` returns 0 rows (`NULL`). | Rewrite with `NOT EXISTS` / `EXISTS` + explicit nonempty guard if vacuous truth is unwanted. |
| `NOT (row_val IS NULL)` on partially-NULL `(1, NULL)` | Both `(1, NULL) IS NULL` and `(1, NULL) IS NOT NULL` are `FALSE` -> `NOT (r IS NULL)` (`TRUE`) != `r IS NOT NULL` (`FALSE`). | Test scalar fields individually or use `IS [NOT] DISTINCT FROM`. |
| `HAVING sum(qty) < 250` or `SELECT sum(1)` on empty table | Empty `SUM` returns `NULL` (`NULL < 250` drops 0-child groups; `SUM(1)` = `NULL` != `COUNT(*)` = `0`; `GROUP BY ()` returns 1 row vs `GROUP BY k` 0 rows). | Drive from parent (`LEFT JOIN`), wrap `COALESCE(SUM(qty), 0)`, and explicitly test empty inputs. |
| Filtered updatable view without `WITH CASCADED CHECK OPTION` (or using `LOCAL`) | `INSERT`/`UPDATE` writes row to base table that immediately disappears from the view; `LOCAL` skips nested view predicates. | Always attach `WITH CASCADED CHECK OPTION` (never `LOCAL`). |
| Unqualified column inside correlated subquery (`WHERE city = 'Paris'`) | Adding a `city` column to the inner table later silently captures the outer column reference with zero error. | Dot-qualify every column with explicit aliases (`s.city`, `sp.sno`). |
| Nondeterministic ICU collation or `CHAR(n)` on key / `DISTINCT` / `GROUP BY` | Distinct strings compare equal -> `DISTINCT`/`GROUP BY`/`MIN`/`MAX`/`UNIQUE` pick arbitrary representatives; `length()`/`LIKE` break substitutability. | Ban `CHAR(n)` (`TEXT` only); use deterministic `C.UTF-8`/ICU collations on keys & canonicalize NFC/case on write. |
| Reading tables mid-transaction after deferring a `DEFERRABLE` constraint | Subsequent queries observe contradictory intermediate state and compute/leak wrong answers before `COMMIT`. | Keep constraints immediate; if deferred for cyclic FK/unique shift, run `SET CONSTRAINTS ... IMMEDIATE` before dependent reads. |
