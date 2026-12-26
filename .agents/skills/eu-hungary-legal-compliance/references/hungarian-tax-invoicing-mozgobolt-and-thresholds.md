# Hungarian Tax, Invoicing, Mozgóbolt & Threshold-Gated Laws Reference

> **Verified:** `2026-12-25` against `Sztv.` (`2000. évi C. tv.`, *hatályos 2026-12-01*), `Áfa tv.` (`2007. évi CXXVII. tv.`, *hatályos 2026-12-01*), `Art.` (`2017. évi CL. tv.`, *hatályos 2026-12-01*), `210/2009. (IX. 29.) Korm. r.` (*hatályos 2026-12-09*), `Kibertantv.` (`2024. évi LXIX. tv.`, *hatályos 2026-10-01*), `EAA` (`2022. évi XVII. tv.`, *hatályos 2026-01-01*), `EU Data Act` (`(EU) 2023/2854`), and `EU AI Act` (`(EU) 2024/1689`).

---

## 1. Accounting/Tax Retention vs. GDPR Erasure & NAV Invoicing (`Sztv.`, `Art.`, `Áfa tv.`)

### A. Statutory Retention Hierarchy (`Sztv. § 169` vs. `Art. § 202` vs. `GDPR Art. 17(3)(b)`)
- **8-Year Accounting Retention (`Sztv. § 169(1)–(6)`):** Financial statements, ledgers, and ALL supporting vouchers (including voided/spoiled strict-accounting vouchers, `(3)`) MUST be retained for **at least 8 years** (`>= 8y` from closed fiscal year-end -> use **9 years rolling** in code). Electronic vouchers MUST be archived **electronically** (`§ 169(5)`) so they remain legible, producible without delay, and **impossible to modify subsequently**.
- **Tax Limitation (`Art. §§ 78(3),(6a),(8)–(9), 202(1), 203`):** Tax assessment right expires **5 years** after Dec 31 of filing year (`§ 202(1)`), extended to **10 years** for double-taxation-treaty items (`§ 78(6a)`). Default penalties reach **2,000,000 HUF** (`Art. § 228`) plus per-invoice multipliers for missing NAV Online Számla reporting (`Art. § 229`).
- **GDPR Art. 17(3)(b) Split Architecture (Exposed + PostgreSQL + S3):**
  1. **Never** put `ON DELETE CASCADE` on `accounting_invoices` / `billing_ledger` when deleting `users` or `companies`.
  2. **Append-only immutability (`Sztv. § 167(7), § 169(5)`, `Áfa tv. §§ 168/A, 170`):** Block `UPDATE`/`DELETE` on issued fiscal columns; corrections/refunds emit a new `invoice_adjustments` / storno record referencing `original_invoice_id`.
  3. **Snapshot statutory fields:** Store `supplier_tax_id`, `buyer_name`, `buyer_address`, `buyer_tax_id`, net/VAT/gross in HUF, FX rate, issue/fulfillment dates, `external_invoice_number`, `nav_tx_id`, `archive_storage_key` (S3 WORM/Object-Lock PDF+XML), `archive_sha256`, and `legal_hold_until = fiscal_year_end + 8y` (or `10y` if treaty-relevant) directly on `accounting_invoices` (`company_id` `ON DELETE RESTRICT` or `SET NULL` post-snapshot).
  4. On GDPR `Art. 17` erasure: hard-delete operational PII (`users`, `vehicle_locations`, tokens, preferences) immediately while preserving `accounting_invoices` strictly for statutory defense (excluded from operational/marketing queries per `Art. 18(2)`).

### B. Invoicing, E-Invoicing, Receipts & NAV Online Számla (`Áfa tv. §§ 159–179, 10.–11. melléklet`)
- **Deadlines (`§ 163(2)`):** **Immediately** if paid on/before fulfillment (`(2)(b)`), within **8 days** otherwise (`(2)(c)`), 15th of following month for intra-EU exempt/reverse-charge (`(2)(a)`).
- **Mandatory Fields (`§ 169 a)–r)`):** Issue date, gapless sequential number, supplier tax ID, domestic VAT-registered customer tax ID (first 8 digits, `dc)`), names + addresses, description/qty, fulfillment date, net/discount/base, VAT rate, **VAT amount in HUF even on FX invoices (`§ 172`)**.
- **E-Invoicing (`§§ 175(2)–(3), 179(2)`):** Requires recipient consent (`§ 175(3)(b)`); electronic invoices MUST be stored **electronically only** with integrity/authenticity metadata.
- **Delegation & Joint Liability (`§§ 160–161`):** Issuing invoices on another trader's behalf requires **prior written agreement** (`§ 160(1)`), creates **joint and several liability** (`§ 160(2)`), and allows only one delegate per transaction (`§ 160(3)`).
- **NAV Real-Time Reporting (`10. melléklet` & `11. melléklet` eff. 2026-09-01):** Every covered invoice/modification must be reported in real time via XML (B2C natural-person name & address omitted from NAV XML per `10. melléklet pt 4`). Receipts (`§ 165(1)(b)`, B2C `< 900k HUF`) MUST be **Hungarian only (`§ 178(4)`)** (`e-nyugta` eff. 2025-07-01 via NAV *nyugtatár*).
- **Engineering Rule:** Delegate B2B SaaS invoicing (`mozgokofa` -> Vendor) to a NAV-certified Hungarian provider (**Számlázz.hu** or **Billingo**) via an idempotent outbox worker. Keep consumer POS/receipting off-platform unless building a dedicated certified integration under written mandate.
- **Payment Processing Boundary (PSD2 / `Pft.`):** Delegate card/online payments and 3DS/SCA to a licensed PSP (Stripe/Barion/SimplePay); never store raw PAN/CVV or act as an unlicensed payment institution.

---

## 2. Mobile Shop (*Mozgóbolt*) Regulation (`210/2009. (IX. 29.) Korm. rendelet`)

- **Authority & Notification (`§ 2 a), § 6(1),(4)`, `1.–2. melléklet A)`):** Competent authority is the municipal clerk (*jegyző*) of the **trader's registered seat (*székhely*)**. Notification requires trader name/seat, company/EV/small-producer reg. number, **operating area & route schedule** (`1. melléklet A) I. 3.2.`), and product categories (`6. melléklet`); changes reported **without delay** (`§ 6(4)`).
- **Mandatory Vehicle Signage & Electronic Inspection Proof (`§ 14(2), § 24(1)`):** Trader's name and *székhely* must be visibly displayed on the vehicle (`§ 14(2)`); driver may prove notification during inspection via an **electronically stored document (`§ 24(1)`)**.
- **Product & Catering Restrictions:**
  - **Banned on *mozgóbolt* (`§ 14(1)`):** **Live animals** and **precious-metal jewelry/ornaments/items**.
  - **Shop-only (`§ 7(1)` + `3. melléklet`):** Hazardous chemicals, weapons/ammo/pyrotechnics, vet/plant-protection meds, highly flammable goods. Also public-road carriageway ban (`§ 16(1)`), energy drinks `<18` (`§ 20/B`), alcohol near schools (`§ 21`).
  - **Mobile hospitality (`4. melléklet pt 11`, *mozgó vendéglátóhely*):** Continuously moving self-service unit without seating; stationed/general catering triggers **NTAK** & *vendéglátó szoftver* (`§ 6(2c), § 27/A` — 200k HUF fine + closure!).
- **Platform Boundary:** Optionally collect `legal_name`, `registered_seat`, `tax_number`, `registration_number`, `commercial_register_number`, onboarding self-attestation, and optional electronic *jegyzői igazolás* PDF vault (`§ 24(1)`). Do **not** claim to certify offline compliance (*jegyző* filing, physical signage, NÉBIH/HACCP/NTAK, calibrated scales) unless integrating with the authentic public register (`2. melléklet A)`).

---

## 3. Threshold-Gated EU & Hungarian Laws (Exact Triggers)

| Statute | Effective | Exact Trigger / Exemption | Mandatory Code / Ops Obligations Once Triggered |
|---|---|---|---|
| **Kibertantv.** (`2024. évi LXIX. tv.`, NIS2) | In force | Covers **online marketplaces** (`3. melléklet pt 13 a)`, `§ 4(82)`) at `>= 50` staff OR (`turnover > €10M` AND `balance sheet > €10M`) (`§ 1(1)(d)` -> Important Entity); OR authority designation at `>= 20,000` users (`§ 1(6)(7)`). Pure discovery map without contract conclusion is outside `§ 4(82)`. | **SZTFH registration <= 30d** (`§ 8(5)`), 14d change notice (`§ 8(3)(a)`), `alap`/`jelentős`/`magas` classification (`§ 10`), CISO (`§ 11`), auditor contract <= 120d + biennial audit (`§ 16`), incident reporting (`§ 66(2)` + `418/2024 Korm. r.` / NIS2 Art. 23(4): **24h / 72h / 1m**). |
| **EAA** (`2022. évi XVII. tv.`, Dir. 2019/882) | `2025-06-28` | Covers B2C **e-commerce services** concluding consumer contracts (`§ 2(11)`). **Microenterprise exempt (`§ 3(3), § 2(28)`):** `< 10` staff AND (`turnover <= €2M` OR `balance sheet <= €2M`). **Maps exempt (`§ 1(3)(a)`)** ONLY IF essential navigation info has an accessible digital alternative. | POUR web/mobile UI (`1. melléklet` pts 3.2–3.3, 4.7, 7.2), synchronized accessible vendor list alongside map, non-biometric auth fallback (`1.3.12`), accessible checkout (`4.7.2–4.7.3`), public **`Akadálymentesítési nyilatkozat`** (`§ 6(1)`). |
| **EU Data Act** (`(EU) 2023/2854`) | `2025-09-12` (0 fee `2027-01-12`) | **Ch. II (IoT):** Does NOT trigger for pure smartphone apps (`Recital 16`); triggers only for proprietary IoT hardware above micro/small size (`Art. 7(1)`: `<50` staff & `<= €10M`). **Ch. VI (SaaS Switching, `Arts. 23–31`):** Applies to B2B SaaS providers with **NO SME exemption**! | Provide free, documented, machine-readable JSON/CSV export API for vendor-owned company/vehicle/menu/billing data (`Arts. 25, 26(b), 30(5)`), max 2m notice + 30d transition + 30d retrieval, **0 switching/egress fees from 2027-01-12** (`Art. 29(1)`). |
| **EU AI Act** (`(EU) 2024/1689`) | `Art. 5`: `2025-02-02`; General/`Art. 50`: `2026-08-02` | Deterministic SQL/PostGIS rules are outside scope (`Art. 3(1)`). Triggers if ML/AI inference is added. | **NEVER build (`Art. 5`, €35M/7%):** manipulative AI, social scoring, facial scraping, workplace emotion recognition. **Avoid (`Annex III pt 4(b)`):** AI worker evaluation/monitoring/task-assignment scoring. **If chatbot/synthetic media (`Art. 50`, €15M/3%):** EAA-accessible disclosure at/before first interaction (`50(1),(5)`) + C2PA/watermarking (`50(2),(4)`). |

---

## 4. Failure Traces (`Temptation → Violation → Sound Fix`)

| Temptation / Bug | Legal Violation | Sound Fix |
|---|---|---|
| `ON DELETE CASCADE` on `invoices` on GDPR user/company delete | `Sztv. § 169` (8y), `Art. §§ 78, 202, 228` (2M HUF fine); `GDPR Art. 17(3)(b)` exempts statutory vouchers | Split operational PII from append-only `accounting_invoices` snapshot + `legal_hold_until` + S3 WORM |
| In-place `UPDATE` on issued invoice amount/address or self-rolled OpenPDF invoice | `Sztv. §§ 167(7), 168, 169(5)`; `Áfa tv. §§ 168/A, 169 b), 170, 10. melléklet`; `Art. § 229` | Append-only ledger + storno adjustments; delegate B2B invoicing to Számlázz.hu/Billingo via outbox |
| Auto-generate consumer receipts for vendors without written mandate/NTAK | `Áfa tv. § 160(1)–(2)` (joint liability), `§ 178(4)` (HU-only), `210/2009 § 27/A` (200k fine + closure) | Keep consumer POS off-platform unless certified integration + prior written mandate |
| Block B2B SaaS vendor data export or charge egress fees after `2027-01-12` | `EU Data Act Arts. 23, 25, 29(1)` (NO SME exemption!) | Free self-service JSON/CSV export of vendor-owned datasets |
| Map-only e-commerce UI (non-micro) or ML driver performance/dispatch scoring | `2022. évi XVII. tv. § 1(3)(a)`; `EU AI Act Annex III pt 4(b)` / `Art. 5(1)(c)` | Synchronized accessible vendor list alongside map; keep dispatch/ranking deterministic |

## 5. Lawyer-Escalation Boundaries
- Crossing into in-app B2C checkout/marketplace payments (simultaneously triggers EAA, `Kibertantv. § 4(82)`, `Áfa tv. § 160` joint liability, and PSD2/`Pft.`).
- Food-truck catering / NTAK / *vendéglátó szoftver* qualification (`210/2009. Korm. r. § 27/A`).
- Internal accounting policy (*számviteli politika*), `1/2018. ITM r.` digital archiving, and cross-border FX/OSS VAT (`Art. § 78(6a)`, `Áfa tv. § 172`).
- Crossing `10` staff/€2M (EAA), `50` staff/€10M or `20,000` users (`Kibertantv.` + `418/2024 Korm. r.`), IoT hardware (`Data Act`), or any AI feature (`AI Act`).
