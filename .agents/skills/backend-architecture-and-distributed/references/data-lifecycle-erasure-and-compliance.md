# Data Lifecycle, GDPR Erasure, Retention, Compliance, Backups & Naming

## 1. GDPR Art. 17 Erasure vs. Immutable Logs, Audit & Backups
- **Regulatory anchors:**
  - **GDPR Art. 83(5):** Max fine **`€20M` or `4%` global annual turnover** (higher of the two); lower Art. 83(4) tier = `€10M` / `2%`.
  - **GDPR Art. 33(1):** Personal-data breach notification to supervisory authority without undue delay, **`<= 72 hours`** after awareness (Art. 34 to data subjects without undue delay on high risk).
  - **GDPR Art. 5(1)(e):** Storage limitation — never archive unredacted PII indefinitely in `Message Store`, `Wire Tap`, DLQs, IMCs, logs, or analytics.
  - **GDPR Art. 17(3)(b)/(e) legal-hold carve-out:** Separate statutory financial/tax/legal-claims retention **from erasable PII**! Preserve non-PII financial facts and pseudonymized/redacted audit trails while erasing or shredding identity-linking PII.
- **Hardened Forgettable Payload (AEAD Crypto-Shredding) for immutable stores:**
  - Never write raw erasable PII into immutable Event Stores, Kafka logs, Merkle trees, consensus checkpoints, or append-only audit logs.
  - Encrypt PII fields using **AEAD** (`AES-GCM` / `ChaCha20-Poly1305`) with a **unique nonce per event** under a per-subject/per-aggregate **`<data-encryption-key>`** wrapped by **`<kms-master-key>`**.
  - **CRITICAL KEY ISOLATION:** Store `<data-encryption-key>`s in an external mutable KMS/KV store **STRICTLY EXCLUDED from immutable backups, WAL archives, and consensus logs**! Otherwise backup restore resurrects erased decryption keys.
  - **Beyond key deletion (complete erasure checklist):**
    1. Destroy `<data-encryption-key>` for the subject.
    2. Strip identifying metadata (`email`, `name`, IP) from **unencrypted** event headers/metadata/trace attributes.
    3. Tombstone/purge plaintext copies in **every downstream store:** CQRS read projections, caches (Valkey), search indexes (OpenSearch), DLQs/IMCs, `Wire Tap`/`Message Store`, analytical **Data Product Quanta (DPQs)**, and logs.
    4. Record non-PII deletion receipt under legal hold if required for proof of compliance.
- **Kafka compacted-topic erasure mechanics:**
  - Log retention expiry (e.g., 7 d) handles uncompacted topics; compacted topics require **tombstones (`key -> null`)**.
  - Bound **`segment.ms`** (+ `segment.jitter.ms`) and **`max.compaction.lag.ms`** so head segments roll promptly (compaction ignores active head segment!).
  - Understand **`delete.retention.ms`** (window consumers see tombstones before removal).
  - When topic ordering key ≠ `subjectId`, use composite key `[OrderingKey][SubjectId]` + custom partitioner on `OrderingKey` (or crypto-shred).
- **Synthetic canary erasure verification:** Never test destructive GDPR purge scripts against raw production user PII. Run automated live erasure verification against **isolated synthetic canary test-subject accounts** (and non-booking "junk" ledgers).

## 2. Retention Matrix, Capacity Dimensioning & Partition-Drop TTL
- **Soft-delete & retention column (replace magic sentinels):** Never use `remove_date = 0` (`long`) sentinels! Use nullable PostgreSQL **`TIMESTAMPTZ`**:
  ```sql
  removed_at TIMESTAMPTZ NULL -- + partial index: CREATE INDEX ... WHERE removed_at IS NULL
  ```
  Retention timers MUST transition soft-deleted PII into **hard erasure or crypto-shredding** within statutory SLA across OLTP and DPQs.
- **Up-front lifecycle capacity dimensioning:** Compute before launch:
  `Total Rows/Bytes = entities × events_per_entity_per_day × projected_growth × legal_retention_years`
  Select declarative partitioning granularity (daily/monthly/yearly) **before** tables approach PostgreSQL's **32 TB** table ceiling or 1 GB segment-file explosion (~32,000 files at 32 TB).
- **Partition-drop TTL (never mass `DELETE`):** Expire old time-series/audit/outbox partitions via `ALTER TABLE ... DETACH PARTITION ... CONCURRENTLY` → `DROP TABLE` (no `DEFAULT` partition on `DETACH CONCURRENTLY` tables!). Avoid high-churn row-by-row deletes causing bloat and autovacuum storms.
- **Catalog PII surface (`pg_statistic*`):** `pg_statistic` and `pg_statistic_ext_data` store raw column samples (MCVs/histograms). Restrict unprivileged roles to privilege-checked `pg_stats*` views.
- **Multi-stage EOL decommissioning:** Design end-of-life data/backup/key/index teardown upfront — including verifying downstream consumer detachment, revocation of service credentials, and verified backup expiry.

## 3. Backups, DR Topologies, Cross-Border Residency & PCI Zones
- **Isolated immutable backups ("no Schrödinger backups"):** Store backups in a **separate cloud account, region, and/or provider** with Object Lock / immutability so a single compromised admin credential cannot delete live DBs + backups together. Periodically run automated **restore drills** + `pg_verifybackup` / checksums. Never confuse RAID, snapshots, or streaming replicas with backups.
- **Multi-region DR topology selection:**
  - *Stretch cluster:* `>= 3` low-latency AZs (`< 50 ms` RTT; **never** 2 DCs without a witness quorum).
  - *Active-Standby:* Async cross-region replication ⇒ **`RPO > 0`** and breaks cross-topic atomicity. **CRITICAL post-failover rule:** after unplanned failover, **scrape/wipe the old primary** before reversing replication/mirroring (prevents split-history corruption).
  - *Active-Active:* Prefix replicated topics (`<dc>.<topic>`) or provenance headers to break mirror loops; pin users to home DC; define deterministic conflict resolution.
- **Cross-border privacy & residency:** *Schrems II* invalidated Privacy Shield; **EU-US Data Privacy Framework (DPF, July 2023)** restores adequacy for certified US entities. Keep **EU multi-region residency + BYOK** as defense-in-depth under ongoing legal scrutiny.
- **PCI DSS v4.0.1 CDE zone isolation:** Isolate Cardholder Data Environment ("red zone" — **including the ingress gateway!**) from non-regulated "green zone" services. Level 1 requires annual ROC (QSA), quarterly external ASV scans (`11.3.2`), quarterly authenticated internal scans (`11.3.1.2`, mandatory Mar 2025), and segmentation pen-tests annually (`11.4.5`) / semi-annually for service providers (`11.4.6`).
- **Financial reconciliation (3-tier settlement mismatch triage):** Pair ledger/event-sourced systems with automated reconciliation classifying discrepancies into: (1) auto-adjustable (known rounding/timing drift), (2) manual-classifiable exception queue, (3) manual-unclassifiable investigation (halt payout/alert!).

## 4. Account Lifecycle, Multi-Principal Modeling & Naming Architecture
- **`Account != Identity` (model non-1:1 relationships natively):** Real products need **Several** (one human, multiple accounts), **Shared** (household/org inbox), **Subordinate** (child/employee scoped authority), and **Nominee** (power-of-attorney/delegate). Design explicit **member-departure & revocation flows** so organizations aren't forced into password sharing!
- **Atomic termination & namespace hygiene:**
  - Model full account termination as an explicit state machine: revoke sessions/tokens within a **bounded global convergence SLA** across caches/SSE streams, execute **owned-object disposition** (transfer org assets vs. delete personal data), erase/shred PII, and preserve non-PII legal-hold records.
  - **Non-recycling namespaces:** Never recycle deleted usernames, email aliases, tenant slugs, or numeric external IDs (prevents account takeover of lingering third-party grants, password resets, or audit misattribution).
  - Model **attribute mutability & decay** (verified phone/email expiration on carrier recycle or inactivity).
- **10 Naming Architecture Principles (for IDs, keys & policies):**
  1. Never couple cryptographic keys/ACLs to mutable org hierarchies.
  2. Never assume bounded ID widths (e.g., 13→16-digit card numbers, UUIDs).
  3. Never reuse public/pseudonymous IDs as authenticators/capabilities.
  4. Never merge incompatible public Gov IDs with secret Commercial IDs.
  5. Separate names (stable identifiers) from addresses (mutable locations) and attributes.
  6. Avoid overloading one ID across domains/lifecycles (e.g., dedup key ≠ business key).
  7. Design explicit scoping/uniqueness namespaces with collision handling.
  8. Plan naming evolution & federation upfront (reverse-DNS/URIs/tenant scoping).
  9. Document human vs. machine readability goals explicitly.
  10. **Zooko's Triangle:** Consciously pick **at most 2 of 3**: `{globally unique, decentralized, human-meaningful}` — document the sacrificed property!

## 5. Retention & Erasure Matrix Template
| Data Class | Primary Store | Immutable Log / Backup Strategy | Retention SLA | Erasure Mechanism | Legal-Hold Exception |
|---|---|---|---|---|---|
| User profile / PII | PG (`removed_at`) | Out of logs, or AEAD per-subject DEK | Active + grace | Hard delete + DEK shred + downstream tombstones | None (unless subpoena) |
| Payment / tax ledger | Append-only PG | Surrogate `subject_id` (no PII) | Statutory (e.g. 7–10 y) | Link broken via DEK shred | **Art. 17(3)(b)** |
| Security / audit log | Append-only store | Pseudonymized actor/event IDs | Policy (e.g. 1–7 y) | Shred identity map; keep event fact | **Art. 17(3)(e)** |
| DLQ / IMC / Wire Tap | Broker / S3 | Scrub/tokenize before tap | Short (days–weeks) | Automated TTL purge | None |
| Analytical DPQ | Lake / PG OLAP | Aggregated or DEK-encrypted | Bounded policy | Propagated Art. 17 delete/shred | Aggregated k-anon only |
| Backups / WAL | Separate-acct S3 | Object-locked ciphertext | Rolling (e.g. 30–90 d) | Natural expiry + **DEK excluded from backup** | Freeze only w/ legal hold |

## Temptation / Bug -> Exact Failure / Attack Trace -> Sound Fix
| Temptation / Bug | Exact Failure / Attack Trace | Sound Fix |
|---|---|---|
| Per-subject DEK backed up inside same DB snapshot / KMS backup | Art. 17 erasure deletes live DEK; DR restore recovers old snapshot **with DEKs** → erased PII resurrected! | Store DEKs in isolated mutable KMS/KV store strictly **excluded** from immutable backups/WAL. |
| Raw email/name in Event Store headers or DLQ/Message Store | Payload is crypto-shredded, yet unencrypted `metadata.email` and 90-day DLQ retain plaintext PII → GDPR Art. 83(5) exposure. | Strip PII from headers/metadata/traces; scrub `Wire Tap`, TTL-purge DLQs/IMCs, tombstone all projections/DPQs. |
| Soft-delete `remove_date = 0` with no hard-erasure job | "Deleted" users stay queryable indefinitely behind magic sentinel; ETL ignores `!= 0` rule → PII leak & broken Art. 17. | Nullable `TIMESTAMPTZ removed_at` + partial index + automated SLA erasure/shred job. |
| Testing GDPR purge script on real prod customer rows | Buggy `WHERE` clause wipes unintended real accounts permanently; or test logs copy raw PII into CI/dev. | Synthetic isolated canary test-subject accounts + dry-run count checks + separate-acct immutable backups. |
| Production VMs + admin keys + backups in 1 cloud account | Single phished credential deletes VMs, DBs, and every backup snapshot simultaneously → business-ending loss. | Separate backup account/region/provider + Object Lock + WebAuthn MFA + short-lived `<1 h` operator creds. |
| Recycling deleted usernames/emails after account close | New user registers old handle → receives prior owner's third-party OAuth webhooks, receipts, or reset links. | Non-recycling immutable tombstoned namespaces + atomic token revocation SLA. |
| Using unencrypted K8s Secrets or shared DB password across backups | Plain base64 `etcd` dump exposes DB/KMS credentials; broad static password hides noisy query owner. | `EncryptionConfiguration` + KMS v2 / External Secrets Operator + short-lived workload identity/Vault creds. |
| Unwiped old primary rejoined after unplanned failover | Old primary holds diverged writes post-partition; reversing replication overwrites new primary or splits history. | Wipe/re-clone old primary (or verified `pg_rewind` on PG physical rep) before reversing direction. |

## Concrete Standards Anchors
- **GDPR:** `Art. 5(1)(e)`, `Art. 17(1)`, `Art. 17(3)(b)/(e)`, `Art. 33(1)` (72 h), `Art. 83(4)/(5)`; **EU-US DPF (July 2023)**; **PCI DSS v4.0.1** (`11.3.1.2`, `11.3.2`, `11.4.5`, `11.4.6`).
- **Crypto / PG:** AEAD `AES-256-GCM` / `ChaCha20-Poly1305` (unique nonce per encryption); PG `DETACH PARTITION CONCURRENTLY`, `pg_verifybackup`, `pg_stats*` vs `pg_statistic*`.
