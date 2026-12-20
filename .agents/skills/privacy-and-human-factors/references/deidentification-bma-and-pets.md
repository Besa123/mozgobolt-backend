# De-Identification, Record Isolation (BMA), Statistical Bounds & PETs

Concrete rules for preventing re-identification, multilateral record isolation, statistical disclosure bounds, search-index isolation, finite-domain PII cryptography, and retention liability.

---

## 1. Centralization Double-Bind & Multilateral Record Splitting (BMA 9 Principles)

- **Centralization Double-Bind:** Insider abuse risk scales with `asset_value × authorized_principals` and invites *lawful access creep* (data gathered for one purpose gets opened to broader staff/agencies).
- **Record-Splitting Rule:** Define a database record/table as the **maximal set of facts sharing the exact same ACL**. Physically split sensitive PII/clinical/location-history tables from scheduling, billing, or admin metadata so operational staff never see sensitive records.
- **BMA Operational Guardrails:**
  1. Per-record ACLs + single responsible controller per record.
  2. Explicit consent + owner notification on ACL changes.
  3. Retention persistence (derived copies inherit original retention/ACL bounds).
  4. Full user-level attribution on every read and write.
  5. **Stateful flow invariant:** Data copied from `A -> B` must satisfy $\text{ACL}(B) \subseteq \text{ACL}(A)$.
  6. **Special notification on bulk-access aggregation** (alert when one principal queries across many records).
  7. **Break-glass emergency access** automatically notifies the data owner and triggers post-hoc audit review.
  8. **Billing-aligned access auditing** (compare read/access logs against legitimate billed/active work orders).
  9. **Read-volume anomaly alerts + honey-trap VIP records** (detect curious insiders browsing unallocated accounts).

---

## 2. Privacy Architecture Plane, Nymity Ratchet & Search Isolation

- **2D Privacy Architecture Plane (`Identifiability × Centralization`):** Push schemas toward *Pseudonymized & Not Linkable* and push sensitive processing toward the client/edge domain rather than central cloud warehouses.
- **One-Way Nymity Ratchet:** Moving left on `Verinymity -> Persistent Pseudonym -> Linkable Anonymity -> Unlinkable Anonymity` is one-way across app data, TLS/IP logs, and telemetry — once a link is recorded, it cannot be unlinked later.
- **Anonymity Crowds & Metadata Dominance:** Specialized anonymity tools used only by high-risk users single them out ("anonymity loves company"). Traffic analysis and metadata (URLs, cell triangulation, timestamps, packet sizes) frequently reveal more than encrypted payloads.
- **Private-Data Search Exclusion (Critical Leak Vector):** **Physically exclude private user attributes from public search, autocomplete, and ranking indices.** Feeding private fields (e.g., private ZIP, birth year, hidden tags) into a public search index lets attackers run chained binary-search queries to extract every private field even when hidden in the UI.

---

## 3. Re-Identification & Statistical Disclosure Bounds

- **Stripping Names/Emails NEVER Anonymizes Data:**
  - `DOB + gender + 5-digit ZIP` uniquely identifies **63%–87%** of US adults.
  - **4 spatiotemporal GPS points uniquely identify 95%** of individuals.
  - Long-tail sparsity and temporal patterns break "anonymized" query/rating/purchase logs (e.g., public rating cross-joins, pharmacy vacation-dip inference).
  - **Non-Composability Invariant:** Two individually de-identified releases can completely re-identify subjects when joined. Call utility datasets *de-identified* (never "anonymized"), while recognizing imperfect de-identification still carries operational value by **defeating commercial mission creep**.
- **Query & Table Statistical Disclosure Bounds:**
  1. **Dual Query-Size Bounds:** Enforce **both** lower and upper population bounds: $t \le |Q| \le N - t$ with $t \ge 3$ (a lower bound alone is trivially broken by 2-query subtraction: `avg(all) - avg(all except target)`).
  2. **General Trackers:** In unrestricted boolean query engines where $n < N/4$, an attacker can *always* construct a general tracker isolating any single individual despite query-size floors.
  3. **Complementary Cell Suppression Blowup:** Suppressing one sensitive cell in an $m$-dimensional table requires suppressing $2^m - 1$ complementary cells to block subtraction recovery.
  4. **Active & Collusion Attacks:** Guard against synthetic-record/chosen-value injection and Sybil collusion (which defeats query-overlap auditing).
  5. **De-Identification Metrics & Differential Privacy:** Bound `k-anonymity`/`K-Map` (identity), `l-diversity`/`t-closeness` (attribute), and `δ-presence` (membership). For recurring analytical queries, prefer formal **$(\epsilon, \delta)$-Differential Privacy** with strict per-subject privacy-budget tracking, or vetted pre-aggregation + opt-in consent.

---

## 4. 3-Tier Privacy Crypto Hierarchy, Finite-Domain PII & GDPR Art. 17 / Erasure

1. **Tier 1 — Minimization (*Datensparsamkeit*, Strongest):** Treat **PII as toxic waste** (reserve bespoke engineering for domain-specific privacy/de-identification core domains; adopt OAuth 2.1 / OIDC / TLS 1.3 rather than bespoke AuthN/crypto). **Inspect != Store** (never retain government ID scans unless legally compelled + executive sign-off). **Scrub all PII from production-derived test/staging data.** Enforce purpose-bound TTL destruction — retained data is permanent subpoena and breach liability.
   - **Confidentiality Incidents Are Irreversible (Unlike Availability Outages):** Once unmasked PII is copied to a shared or test environment, **restoring a backup cannot undo the exposure** — mask/hash/tokenize before movement, restrict access, log access, encrypt at rest, and plan erasure upfront.
2. **Tier 2 — Privacy-Enhancing Cryptography & PETs:**
   - **CRITICAL Finite-Domain Hash Warning:** **NEVER bare-hash OR unkeyed-salted-hash finite-domain PII** (`SHA-256(id || row_salt)` when `row_salt` lives in the same DB defeats rainbow tables ONLY — NOT targeted GPU brute-force of $10^9$ SSNs/passports/phone numbers per leaked row in milliseconds!).
   - **Sound Replacements:**
     - **KMS-keyed `HMAC-SHA256`** blind indexes / one-way join tables (secret key isolated outside DB in KMS/HSM).
     - **Probabilistic AEAD** (unique random nonce per write so identical addresses/values produce distinct ciphertexts and cannot be linked across rows).
     - **Isolated Tokenization Vaults** (separate network/IAM/DB boundary mapping opaque tokens to raw PII).
     - **Advanced PETs** where warranted: Differential Privacy (with budget), Mix nets, Zero-Knowledge Proofs / Anonymous Credentials, Private Information Retrieval (PIR), Secure Multi-Party Computation (SMPC), Homomorphic Encryption.
3. **Tier 3 — Compliance & Policy (Weakest):** Necessary for governance, never sufficient without Tiers 1–2.
4. **GDPR Art. 17 Erasure, Immutable Stores, Analytical Stores & Residency (Art. 83(5) `€20M` / `4%` global turnover tier; Art. 33 72h breach notice):**
   - **Immutable consensus logs, checkpoints & Merkle trees:** Keep erasable PII out of committed log payloads via external indirection or per-subject KMS crypto-shredding.
   - **Forgettable Payload (Immutable Event Stores):** Encrypt PII payloads with AEAD + unique nonce per event; store each subject's `<data-encryption-key>` in an **isolated KMS/KV store excluded from immutable backups and WAL**; minimize header metadata; tombstone downstream projections, caches, logs, and retry/DLQ queues; preserve **Art. 17(3)(b)/(e)** legal-hold and immutable-audit carve-outs.
   - **Soft/lazy deletion reconciliation:** Reconcile lazy/soft-deletion pipelines against hard Art. 17 erasure deadlines so expired rows cannot linger indefinitely; **verify erasure end-to-end using isolated synthetic canary accounts**.
   - **Analytical Data Lakes & Cross-Border Residency:** Prevent cross-dataset PII stitching/re-identification with **domain-owned Data Product Quanta (DPQs)** enforcing policy-as-code (sidecar/proxy/catalog/RLS) at read/write time, and propagate Art. 17 erasure into analytical/vector stores. Pair **EU-US DPF (2023)** (post-*Schrems*) with EU multi-region residency and BYOK as defense-in-depth.

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack / Failure Trace | Sound Fix |
|---|---|---|
| Strip names/emails from GPS or analytics feed; store `SHA-256(<national-id> \|\| row_salt)` | Adversary joins `DOB+gender+ZIP` (63%–87% unique) or **4 GPS points (95% unique)**; or dumps DB and GPU-reverses each row's $10^9$ keyspace using its stored `row_salt` in ms. | Minimize, coarsen (`Summarize` to 100m/H3 cell), and `Perturb`/`Mix` telemetry; use **KMS-keyed `HMAC-SHA256`** or probabilistic AEAD; track `k`/`l`/`t`/`δ` or DP. |
| Feed private attributes into public search, bundle admin + sensitive records, or enforce query-size floor alone | Chained public search extracts private ZIP/attributes; admin staff reads sensitive clinical/location notes; 2-query subtraction (`avg(all) - avg(male)`) isolates individual ($n < N/4$ tracker). | Physically exclude private fields from public search indices; split sensitive records into BMA ACL aggregates + bulk-read/break-glass alerts; enforce $t \le |Q| \le N - t$ ($t \ge 3$) or $(\epsilon, \delta)$-DP. |
| Retain raw historical GPS or gov ID scans "just in case" | Breach or subpoena exposes complete movement history/IDs long after operational need ended; non-composable future release re-identifies subjects. | Enforce purpose-bound TTL deletion + destructive purging (never tombstone-only); `Inspect != Store` for gov IDs; apply post-*Schrems* transfer guards. |
