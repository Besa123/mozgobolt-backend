---
name: eu-hungary-legal-compliance
description: >-
  Map EU and Hungarian statutory law into Kotlin/JVM, Ktor, Exposed, PostgreSQL, Valkey, S3, and
  SSE code, schemas, APIs, retention purgers, moderation flows, and frontend contracts. Use for
  GDPR, Infotv., Mt. § 11/A & NAIH workplace GPS, EDPB 01/2020–3/2025, Ekertv., DSA, Grt. § 6,
  Eht. § 155(4), Ptk. § 2:48, 45/2014 Korm. r., Fgytv., Sztv. § 169 8-yr retention, Áfa tv./NAV,
  Art., 210/2009 mozgóbolt, Kibertantv./NIS2, EAA, Data Act, and AI Act. Not for PbD/de-ID craft
  (privacy-and-human-factors) or HTTP/JWT/crypto controls (backend-security).
---

# EU & Hungary Legal-to-Code Compliance

Principal-level statutory compliance execution spec mapping currently effective EU regulations and Hungarian acts (`verified: 2026-12-25`) into concrete backend schemas, APIs, purgers, moderation workflows, and frontend contract invariants. Engineering enforces statutory mechanics; Hungarian legal counsel/DPO owns formal legal sign-offs (DPIA, balancing tests, ÁSZF/Privacy Notice prose).

## Activate When
- **PII, consent, DSAR, retention & breaches:** Adding/modifying PII columns, consent ledgers, `Art. 15/17/18/20/22` endpoints, purgers, backup/PITR erasure, deceased-user claims (`Infotv. § 25`), NAIH holds (`Infotv. § 61(6)–(7)`), or non-EEA processors (Sentry/FCM/PubNub).
- **GPS, shifts & vehicle telemetry:** Touching vehicle assignment, shift start/pause/end, GPS ingestion/retention, buyer live-map exposure, vehicle plates/driver contacts, or intra-company sync (`Mt. §§ 9–11/A`, `NAIH`, `EDPB 01/2020`).
- **Platform UGC, ads, comms & consumer checkout:** Adding vendor profiles/uploads (`Ptk. § 2:48`), moderation/takedowns (`DSA Arts. 16–17`, `Ekertv. §§ 12–13`), marketing pushes/emails (`Grt. § 6`), device SDKs/cookies (`Eht. § 155(4)`), or B2C orders/withdrawals/complaints (`45/2014 Korm. r.`, `Fgytv. § 17/A`).
- **Billing, *mozgóbolt* & scale thresholds:** Adding B2B/B2C invoicing (`Sztv. § 169`, `Áfa tv.`/NAV, `Art.`), *mozgóbolt* vendor metadata (`210/2009 Korm. r.`), SaaS data export (`Data Act Ch. VI`), accessibility (`EAA`), cybersecurity (`Kibertantv.`), or AI features (`AI Act`).

Sibling boundaries: `privacy-and-human-factors` (PbD/FAIR/de-ID/ceremonies craft), `backend-security` (HTTP/JWT/AuthZ/crypto/KMS), `geospatial-telemetry-and-fanout` (H3/PostGIS/SSE mechanics).

## Tie-Breaker Order (Apply Strictly on Conflict)
1. **Statutory Legal Hold & Mandatory Accounting Retention > Erasure Automation.** Never let a GDPR purger destroy `Infotv. § 61(6)–(7)` NAIH/litigation-held records, active `EDPB 1/2022` DSAR snapshots, or `Sztv. § 169` 8-year / `Art. § 78(6a)` 10-year statutory accounting vouchers (`GDPR Art. 17(3)(b)`).
2. **Hard Structural Isolation & Irreversible Deletion > Soft Flags & Policy Promises.** Separate operational PII from immutable accounting snapshots, enforce `Art. 18` restriction across DB/Valkey/SSE, and use true deletion/key-shred (`Infotv. § 3(13)`) rather than `deleted_at`.
3. **Shift-Scoped Vehicle Tracking & Explicit Opt-In > Default-On Collection.** Never rely on coerced employee consent (`NAIH`, `EDPB 5/2020`), auto-start GPS, or Hungarian electronic "soft opt-in" (`Grt. § 6(1)` has none).
4. **Verify Exact Thresholds & Escalate Legal Judgment > Guessing.** Enforce exact headcount/turnover/user thresholds (`DSA`, `Kibertantv.`, `EAA`, `Data Act`, `AI Act`) and flag non-code legal sign-offs explicitly (`TODO(legal/product)`).

## Pre-Work Algorithm
### Mode A: Designing or Implementing a Feature
1. **Classify role & actor boundary:** Identify whether `mozgokofa` acts as `GDPR` **Controller**, **Processor** (`Art. 28`), or **Joint Controller** (`Art. 26`), and whether the affected user is B2C consumer, B2B sole proprietor, or `Mt.` employee driver.
2. **Open ONLY the matching reference(s) below** — never load all 4 files for a narrow change.
3. **Map statutory triggers to schema/API/purger/frontend:** Add required tables/columns (append-only consent, `legal_hold_records`, `processing_restriction_state`, immutable billing snapshots, moderation SLAs), update `docs/data-retention-and-erasure-matrix.md`, and flag any required UI controls for frontend.
4. **Mark lawyer-escalation items explicitly:** Never invent statutory retention windows or legal prose in code comments; tag unresolved legal decisions `TODO(legal/product)`.

### Mode B: Auditing or Reviewing Existing Code / Diffs
1. **Check every touched table, DTO, route, purger, and S3/SSE path** against the applicable reference's `Temptation → Violation → Fix` table.
2. **Verify deadlines, retention windows & deletion locks:** Confirm purgers respect `legal_hold_records`, `Sztv. § 169` 8y, `Fgytv. § 17/A(7)` 3y, `DSA Art. 30(5)` 6m, and `EDPB 01/2020 para 94` 6m access-log bounds.
3. **Report concrete violations:** Cite exact `§`/Article, trace the code path violating it, state the minimal structural fix, and separate code fixes from lawyer escalations.

## Binary Gates (Must Pass)
- [ ] **GDPR, Infotv. & DSAR Gate:** Append-only `consent_records` with frozen notice versions (zero silent switch to `Art. 6(1)(f)`); `processing_restriction_state` (`Art. 18`) enforced across DB/Valkey/SSE + `Art. 18(3)` pre-lift notice; `legal_hold_records` (`Infotv. § 61(6)–(7)` + DSAR receipt snapshot) checked by every purger; hard delete + backup erasure-replay ledger; `Infotv. § 5(3)–(5)` 3-yr review / 10-yr log for open-ended statutory datasets; `Art. 15` tailored export + enum legend + `Art. 15(4)` redaction; `Art. 33(5)` breach register & EEA/Ch. V sub-processor guard.
- [ ] **GPS, Workplace & Mobility Gate:** Mandatory employee shift GPS backed by `Art. 6(1)(f)` + `Mt. § 11/A` + timestamped Hungarian written notice (`Mt. § 22(2)a)`), never employee consent; mid-shift pause/private-use (`magánút`) stops ingestion & live broadcast without ending shift; buyer routes never leak `licensePlate` or driver phone/chat links when not actively opted-in; intra-company sync scoped to authorized roles; zero persisted speed/offence/Wi-Fi/BLE fields; raw GPS TTL minimal (never justified as "30d payroll").
- [ ] **Platform, DSA, Comms & Consumer Gate:** Public *impresszum* (`Ekertv. § 4(a)–(h)`) + non-chatbot-only `DSA Art. 12` contact + `DSA Arts. 16–17` Notice-and-Action & 6-field SoR; 4-track takedowns (`DSA Art. 16`, `Ekertv. § 13` 12h IP / 1bd minor, `§§ 12, 12/A` 1bd restorable authority orders); S3 signed URLs + EXIF strip + `Ptk. § 2:48` photo attestation; `Grt. § 6` explicit opt-in & immediate registry purge (no HU soft opt-in); `Eht. § 155(4)` device-storage opt-in; B2C checkout uses exact `„fizetési kötelezettséggel járó megrendelés”` (`45/2014 § 15(2)`) + 2026 `„elállás a szerződéstől”` (`§ 22(1a)–(1c)`) + `Fgytv. § 17/A(7)` 3-yr complaint retention.
- [ ] **Tax, *Mozgóbolt* & Threshold Gate:** Operational PII split from append-only `accounting_invoices` (`Sztv. § 169` 8y / `Art. § 78(6a)` 10y, S3 WORM, referencing storno only per `Áfa tv. § 170`); B2B invoicing delegated to NAV-certified provider (`10. melléklet`); no unauthorized consumer POS/receipting (`Áfa tv. § 160` joint liability); free B2B SaaS export (`Data Act Ch. VI`, 0 egress fee post-2027-01-12); EAA accessible vendor list alongside map; zero `AI Act Art. 5` / `Annex III pt 4(b)` worker scoring.

## Hard NEVER Guards
- **NEVER** use `ON DELETE CASCADE` on issued accounting/invoice records, `UPDATE` issued invoice fiscal columns in place, or self-roll uncertified PDF invoices without NAV Online Számla reporting (`Sztv. § 169`, `Áfa tv. §§ 168/A, 170, 10. melléklet`).
- **NEVER** treat `deleted_at` soft-delete as GDPR erasure (`Infotv. § 3(13)`), delete data under `Infotv. § 61(6)–(7)` NAIH/litigation hold or active DSAR (`EDPB 1/2022`), or silently switch withdrawn consent to `Art. 6(1)(f)` (`EDPB 5/2020`).
- **NEVER** rely on employee consent for mandatory GPS tracking (`NAIH`), auto-start GPS without explicit shift action & visual indicator, omit an off-shift/private-use GPS kill switch (`Mt. § 11/A`, `EDPB 01/2020`), persist raw speed/offence or Wi-Fi/BLE scans, or use server-side biometrics for shift login (`Mt. § 11(1)–(2)`).
- **NEVER** send marketing emails/pushes in Hungary under EU "soft opt-in" (`Grt. § 6(1)`), put ads inside a consent-request message (`Grt. § 6(8)`), or expose alcohol ads on the opening page (`Grt. § 18(2)(a)`).
- **NEVER** ship B2C checkout without `„fizetési kötelezettséggel járó megrendelés”` (contract **void**, `45/2014 § 15(2)`), ship chatbot-only DSA contact (`DSA Art. 12(1)`), or deploy `AI Act Art. 5` / `Annex III pt 4(b)` driver performance scoring.

## Routing Table (Open Only What Applies)
| Statutory Domain or Engineering Boundary | Open Reference |
|---|---|
| GDPR Arts. 5–49, Infotv. (2011. évi CXII. tv.), EDPB 4/2019, 5/2020, 7/2020, 1/2022, 9/2022 — consent ledger, `Art. 18` restriction, `Infotv. § 61(6)–(7)` legal holds, `§ 25` deceased rights, `§ 5(3)–(5)` 3-yr review, DSAR/portability/redaction, `Art. 33(5)` breach register, Ch. V transfers | [references/gdpr-infotv-and-dsar.md](./references/gdpr-infotv-and-dsar.md) |
| Mt. §§ 9–11/A, 22, 86, 134, 264, NAIH workplace/GPS guidance, EDPB 01/2020 Connected Vehicles & Mobility Apps — shift vs. off-duty pause (`magánút`), written notice proof, buyer plate/phone leaks, intra-company sync scoping, GPS & 6m access-log retention, handover wipe | [references/gps-telemetry-workplace-and-mobility.md](./references/gps-telemetry-workplace-and-mobility.md) |
| Ekertv. §§ 4–16/D, DSA Arts. 4–32, EDPB 3/2025 DSA–GDPR Interplay, Grt. §§ 5–6, 18, ePrivacy / Eht. § 155(4), Ptk. § 2:48, 45/2014 Korm. r., Fgytv. § 17/A — *impresszum*, 4-track takedowns, SoR, photo *képmás*, direct marketing, device SDK opt-in, B2C checkout, 2026 withdrawal button, 3-yr complaints | [references/platform-ecommerce-dsa-and-comms.md](./references/platform-ecommerce-dsa-and-comms.md) |
| Sztv. §§ 165–169 (8y), Áfa tv. §§ 159–179 & 10.–11. melléklet (NAV), Art. §§ 78, 202 (5y/10y), GDPR Art. 17(3)(b) split, 210/2009 Korm. r. (*mozgóbolt*), Kibertantv. (NIS2), EAA (2022. évi XVII. tv.), EU Data Act Ch. VI, EU AI Act Arts. 5/6/50, PSD2/PSP boundary | [references/hungarian-tax-invoicing-mozgobolt-and-thresholds.md](./references/hungarian-tax-invoicing-mozgobolt-and-thresholds.md) |
