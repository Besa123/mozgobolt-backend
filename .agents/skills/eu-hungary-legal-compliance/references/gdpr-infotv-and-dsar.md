# GDPR, Hungarian Infotv. & DSAR / Breach Engineering Reference

> **Verified:** `2026-12-25` against `GDPR (EU) 2016/679`, `Infotv.` (`2011. évi CXII. tv.`, *hatályos 2026-10-01*), and `EDPB` Guidelines `4/2019` (PbD), `5/2020` (Consent), `7/2020` (Controller/Processor), `1/2022` (Right of Access), `9/2022` (Breach Notification).

---

## 1. Hungarian Infotv. Supplements (`2011. évi CXII. tv.`)

Under `Infotv. 2. § (2)`, **GDPR applies directly** to private-sector processing; ONLY the enumerated Infotv. clauses supplement it (do NOT apply `Infotv. 5. § (1)` or `14–21. §` to private GDPR controllers — those belong to non-GDPR/law-enforcement scope under `2. § (3)`):

1. **3-Year Mandatory Periodic Review (`Infotv. 5. § (3)–(5)`):** For statutory/mandatory processing (`GDPR Art. 6(1)(c)` or `(e)`) where statute fixes no exact retention duration or review interval, review necessity **at least every 3 years** (including at processors), document circumstances and result, and **retain that review record for 10 years** (`5. § (5)`).
   - *Code anchor:* Table `statutory_retention_reviews` (`dataset_key`, `legal_basis_ref`, `last_reviewed_at`, `next_review_due_at <= +36m`, `reviewer_id`, `outcome_summary`, `retain_record_until = last_reviewed_at + 10y`) with scheduled alert before 36 months.
2. **Irreversible Erasure (`Infotv. 3. § 13., 16.`):** `adattörlés` means making data unrecognizable so **restoration is no longer possible**. Reversible `deleted_at` soft-deletes do NOT satisfy erasure.
3. **Deceased Data Subject Rights (`Infotv. 25. § (1)–(5)`):**
   - **5-year window post-death:** Lifetime-designated person (administrative, public, or full-probative private deed filed with controller; latest prevails) may exercise `GDPR Arts. 15–18 & 21` (`25. § (1)`).
   - **Close relative fallback (`25. § (2)`):** Absent designation, a Ptk. close relative may within **5 years** exercise `Arts. 16 & 21`, and `Arts. 17 & 18` *only if* processing was unlawful in lifetime or purpose ceased on death — **first close relative to exercise prevails** (lock winner in DB!).
   - **Verification (`25. § (4)–(5)`):** Verify death certificate/court decision + public ID deed, purge scan immediately post-check, and notify close relative of action unless deceased prohibited it in `(1)`.
4. **Digital Age of Consent (`GDPR Art. 8(1)` + `Infotv.`):** Infotv. does NOT lower the age -> **16 years** in Hungary.
5. **NAIH Litigation / Deletion Lock (`Infotv. 61. § (6)–(7)`):** Data subject to a contested NAIH decision (until litigation deadline/final judgment) or found unlawfully processed while related criminal/authority/court proceedings are pending **MUST NOT be deleted or destroyed**.
6. **1-Working-Day NAIH Takedown (`Infotv. 61/A–61/D. §`):** Hosting/intermediary providers must execute NAIH temporary removal/blocking within **1 working day** (100k–20M HUF fine) for irreparable serious harm involving child, special-category, or criminal data.
7. **NAIH Deadlines & Caps (`55–61. §, 75/A. §`):** Inquiry `2 months` (`55. § (1)`), `30 days` remediation (`56. § (2)`), proceeding `150 days` (`60/A. § (1)`). Private businesses face **GDPR Art. 83** caps (€10M/2% or €20M/4%).

---

## 2. Controller / Processor / Joint Controller Boundaries (`GDPR Arts. 26, 28`, `EDPB 7/2020`)

- **B2B SaaS Tenant Mode (`Processor`, `Art. 28`, `EDPB 7/2020 paras 30, 84, 110`):** When a vendor `Company` uses `mozgokofa` for internal shift/fleet management, the `Company` is Controller and `mozgokofa` is Processor.
  - Enforce strict `company_id` tenant scoping across all queries, Valkey keys, S3 prefixes, and SSE channels (`EDPB 4/2019 para 72`).
  - **Zero unauthorized secondary reuse (`Art. 28(10)`, `para 150`):** Never feed tenant shift/GPS data into cross-tenant analytics, ML training, or consumer ad targeting — doing so illegally converts Processor into an uncompliant Controller.
  - Provide tenant offboarding export + cryptographic wipe across PostgreSQL, Valkey, S3, and SSE (`Art. 28(3)(g)`), retaining only `mozgokofa`'s own B2B billing records under `Art. 17(3)(b)`.
- **Platform / Consumer / Public Map Mode (`Controller` or `Joint Controller`, `Art. 26`):** For consumer accounts, favourites/alerts, platform billing, and public discovery feeds, `mozgokofa` is Controller (or Joint Controller with the vendor if public live-map publication + consumer alerting are co-determined — requires `Art. 26` arrangement & public essence in UI).
- **Sub-Processor Push Notice (`Art. 28(2)`, `EDPB 7/2020 para 128 fn. 54`):** Never rely on a silent webpage update; send proactive email/webhook notice to tenant admins before onboarding/swapping sub-processors with an objection window.

---

## 3. Consent Ledger, Restriction (`Art. 18`) & Legal Holds (`Infotv. § 61(6)–(7)`)

### A. Append-Only Consent Ledger (`GDPR Art. 7`, `EDPB 5/2020 paras 21–123`)
- **Schema (`consent_records` + `legal_document_versions`):** Never `UPDATE` consent booleans in place. Store append-only events: `(id UUIDv7, subject_id, purpose_code, action [GRANTED|WITHDRAWN|EXPIRED], legal_document_version_id, ui_surface, method, parent_verified, occurred_at, expires_at)`. Freeze exact HU/EN notice text (containing all 6 `EDPB 5/2020 para 64` items) in `legal_document_versions`.
- **Granularity & No Tying (`paras 25–45, 75–90`):** Separate per-purpose toggles; zero pre-checked boxes, scrolling/inactivity consent, or cookie/location walls (consumer map must work via manual pan/search without device GPS).
- **Instant Withdrawal & No Silent Basis-Swap (`paras 112–123`):** Withdrawing consent MUST immediately stop processing in API/Valkey/push workers and enqueue deletion of consent-only data. **Forbidden** to silently fall back to `GDPR Art. 6(1)(f)` legitimate interest.

### B. First-Class Processing Restriction (`GDPR Art. 18`)
- Add `processing_restriction_state` (`NONE | RESTRICTED_ACCURACY | RESTRICTED_UNLAWFUL_ALT | RESTRICTED_LEGAL_CLAIM | RESTRICTED_OBJECTION_PENDING`), `restricted_at`, `restriction_reason`.
- **Mandatory cross-store enforcement:**
  1. Every Exposed read/analytics/notification query (outside pure storage-preserving ops and `Art. 18(2)` legal-claim/consent exceptions) MUST filter `processing_restriction_state = 'NONE'`.
  2. Entering `RESTRICTED_*` MUST immediately evict subject/vehicle state from Valkey and emit an SSE unpublish/offline event.
  3. **Pre-lift notice (`Art. 18(3)`):** State machine MUST dispatch an outbox notification to the data subject *before* transitioning `RESTRICTED_* -> NONE`.

### C. Legal Holds & Backup Erasure Replay (`Infotv. § 61(6)–(7)`, `EDPB 1/2022 paras 38–39`, `EDPB 4/2019 para 82`)
- Table `legal_hold_records` (`hold_type [NAIH_CONTESTED | CRIMINAL_OR_COURT_HOLD | DSAR_SNAPSHOT_HOLD | ART_17_3_E_CLAIM]`, `subject_id`, `scope`, `hold_expires_at`, `reference_id`).
- **Every scheduled purger** (`VehicleLocationRetentionPurger`, `SyncEventRetentionPurger`, `ProximityNotificationRetentionPurger`, `SecurityAuditLogRetentionPurger`) MUST skip rows covered by an active `legal_hold_records` entry.
- **DSAR Receipt Snapshot (`EDPB 1/2022 paras 37–39`):** On `Art. 15` intake, freeze/snapshot short-TTL telemetry under `DSAR_SNAPSHOT_HOLD` so purgers do not wipe data mid-request.
- **PITR / Backup Re-Erasure (`EDPB 4/2019 para 82`, `docs/runbooks/backup-and-pitr-restore-runbook.md`):** Maintain an irreversible hashed-ID erasure tombstone ledger (zero PII) replayed automatically after any snapshot/PITR restore before serving traffic.

---

## 4. DSAR (`Arts. 12–22`, `EDPB 1/2022`), Breaches (`Arts. 33–34`, `EDPB 9/2022`) & Transfers (`Arts. 44–49`)

- **DSAR Deadlines (`Art. 12(3)–(4)`):** `due_at = received_at + 1 calendar month` (EU Reg 1182/71); max `+2 months` ONLY with reasoned notice sent *within* month 1; T-7d and T-2d SLA alerts.
- **Proportionate ID Verification (`Art. 12(6)`, `EDPB 1/2022 paras 58–79`):** Authenticated session + step-up OTP suffices for standard accounts; **never** demand a government ID card upload for routine DSARs; purge verification docs immediately if ever inspected.
- **Art. 15 Access vs. Art. 20 Portability:**
  - `Art. 15`: Tailored metadata (actual named sub-processor/vendor recipients per `C-154/21`, per-category TTLs, sources, transfer safeguards) + **all** personal data (provided + raw observed GPS + access/audit logs + controller-inferred scores + pseudonymised data) in JSON + human-readable HTML/CSV **with an enum/status-code legend** (`EDPB 1/2022 Ex. 27`), supporting optional 2-layer download with 1-click full package (`Ex. 29`). Redact third-party PII under `Art. 15(4)` rather than blanket-refusing (`paras 168–174`).
  - `Art. 20`: Strictly `6(1)(a)`/`6(1)(b)` automated **provided/directly observed** data in JSON/CSV — **exclude** controller-inferred/scored data.
- **Art. 19 Propagation & Art. 22 Automated Decisions:** Propagate `Art. 16/17(1)/18` via outbox to downstream processors (`Art. 19`). For `Art. 22`, token human rubber-stamping still violates `Art. 22(1)` — require meaningful human override + explanation + contest endpoint (`Art. 22(3)`).
- **Breach Register & 72h Clock (`Arts. 33–34`, `EDPB 9/2022`):**
  - 72h NAIH clock starts at **reasonable certainty** of PII compromise (`paras 31–40`); submit phased `Art. 33(4)` notices rather than waiting weeks for full forensics.
  - Maintain tamper-evident `Art. 33(5)` internal breach register for **EVERY** PII breach (even non-notifiable) with risk score, facts, and non-notification rationale — zero raw PII in register (`paras 121–129`).
  - **Encryption safe harbor (`Art. 34(3)(a)`, `paras 76–80`):** KMS/HSM keys strictly isolated from DB/S3/Valkey dumps + tested restorable backups; pseudonymisation alone is NOT unintelligible (`para 112`). Maintain out-of-band Art. 34 user-notification channel (`paras 89, 92`).
- **International Transfers (`Arts. 44–49`):** Default cloud/DB/Valkey/S3 to EEA regions (`eu-central-*`); scrub PII/GPS/IP/email in `Sentry.beforeSend` and keep FCM/PubNub hints opaque; verify current Art. 45/46 mechanism + TIA for any non-EEA processor (never rely on Art. 49(1)(b) for systematic SaaS telemetry).

---

## 5. Failure Traces (`Temptation → Violation → Sound Fix`)

| Temptation / Bug | Legal Violation | Sound Fix |
|---|---|---|
| `UPDATE users SET deleted_at = NOW()` soft-delete or silent switch from withdrawn consent to `legitimate_interest` | `GDPR Arts. 5(1)(e), 17(1)`, `Infotv. § 3(13)` (not irreversible); `EDPB 5/2020 paras 117–123` (illegal basis swap) | True hard delete / key-shred across PG/Valkey/S3 + PITR tombstone replay; immediately halt & purge consent-only data on withdrawal |
| Purger deletes 30d telemetry without checking open DSARs or NAIH disputes | `EDPB 1/2022 paras 38–39` (evasive deletion); `Infotv. § 61(6)–(7)` (statutory deletion ban during proceedings) | Check `legal_hold_records` in every purger; snapshot short-TTL telemetry on DSAR receipt |
| `Art. 15` export dumps only `users` row + generic privacy-policy URL, demanding ID-card selfie | `GDPR Arts. 12(6), 15(1)–(3)`, `EDPB 1/2022 paras 16–23, 72–79, 93–141` | Verify via session + OTP; export tailored named recipients + observed/log/inferred data + enum legend + `Art. 15(4)` redaction |
| `Art. 18` restriction is an unqueried flag; vehicle stays live on SSE or lifts silently | `GDPR Art. 18(2)–(3)` (continued processing + missing pre-lift notice) | Filter `processing_restriction_state = 'NONE'` everywhere, evict Valkey/SSE immediately, require `Art. 18(3)` outbox before lift |
| Feed B2B tenant shift GPS into `mozgokofa` cross-tenant ML/ads | `GDPR Art. 28(10)`, `EDPB 7/2020 para 150` (unlawful Processor-to-Controller conversion) | Strict `company_id` isolation & zero cross-tenant reuse outside documented tenant instruction |
| Wait 2 weeks for full forensics before NAIH breach notice, or omit "minor" breaches from log | `GDPR Art. 33(1),(4),(5)`, `EDPB 9/2022 paras 31–40, 121–129` | Start 72h clock at reasonable certainty + phased `Art. 33(4)` reporting; log *all* PII breaches in `Art. 33(5)` register |

## 6. Lawyer-Escalation Boundaries
- Controller vs. Processor vs. `Art. 26` Joint Controller allocation for public live-map & consumer alerts.
- Formal `Art. 35–36` DPIA (`Infotv. § 25/G`), mandatory `Art. 37(1)(b)` DPO check, and `Infotv. § 5(3)` table classification.
- Current `GDPR Ch. V` adequacy/SCC/TIA validation for non-EEA processors (Sentry/FCM/PubNub) and `Art. 8` child-service applicability.
- Final `Art. 33–34` breach risk classification/filing text and contested `Art. 15(4)` / `12(5)` / `Infotv. § 25` refusals.
