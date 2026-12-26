# Platform, E-Commerce, DSA, Direct Comms, Image Rights & Consumer Law Reference

> **Verified:** `2026-12-25` against `Ekertv.` (`2001. évi CVIII. tv.`, *hatályos 2026-11-20*), `DSA` (`(EU) 2022/2065`), `EDPB 3/2025` (DSA–GDPR Interplay v2.0, *adopted 2026-09-17*), `Grt.` (`2008. évi XLVIII. tv.`, *hatályos 2026-10-24*), `ePrivacy` (`2002/58/EC`) + `Eht.` (`2003. évi C. tv. § 155(4)`, *hatályos 2026-11-20*), `Ptk.` (`2013. évi V. tv. §§ 2:42–2:54`, *hatályos 2026-12-09*), `45/2014. (II. 26.) Korm. r.` (*hatályos 2026-09-27*), and `Fgytv.` (`1997. évi CLV. tv.`, *hatályos 2026-10-01*).

---

## 1. Hungarian E-Commerce (`Ekertv.`) & DSA Interplay (`(EU) 2022/2065` + `EDPB 3/2025`)

### A. Mandatory Platform Baseline (Applies to ALL Hosting/Platform Providers — NO Microenterprise Exemption!)
1. **Public *Impresszum* (`Ekertv. § 4(a)–(h)`):** Continuously and easily accessible: name, seat/address, regularly monitored email, registering court + reg. number, licensing authority/number (if any), VAT number (*adószám*), regulated profession details, AND **hosting provider's seat & contact email (`§ 4(h)`)**.
2. **Single Electronic Points of Contact (`DSA Arts. 11–12`):** Authority contact + accepted languages (`Art. 11`); direct, fast user contact **explicitly NOT relying solely on automated tools/chatbots (`Art. 12(1)`)**.
3. **Machine-Readable T&Cs (`DSA Art. 14(1)–(4)`, `Ekertv. § 5(1)`):** Storable/retrievable ÁSZF + **machine-readable** disclosure of moderation policies, algorithmic tools, human review, and internal complaints; notify significant changes (`Art. 14(2)`).
4. **4-Track Moderation & Takedown Engine (`DSA Arts. 16–18`, `Ekertv. §§ 7, 12–13`):**
   - *(Note: `Ekertv. §§ 8–11` were repealed in favor of `DSA Arts. 4–6`, `Ekertv. § 7(2)` — but national `§§ 12, 12/A, 13` remain in force!)*
   - **Track 1 — `DSA_ART16` (General Illegal Content / T&C):** Electronic Notice-and-Action capturing all 4 `Art. 16(2)(a)–(d)` elements (substantiated reason, exact URL/ID, notifier name/email **EXCEPT CSAM `2011/93/EU`**, good-faith statement). Allow anonymous reporting unless strictly necessary (`EDPB 3/2025 § 31`). Send prompt receipt ack (`Art. 16(4)`), decision + redress (`Art. 16(5)`), and automated-means disclosure (`Art. 16(6)`).
   - **Track 2 — `DSA_ART17` Statement of Reasons (SoR):** Mandatory on ANY visibility/payment/service/account restriction (`Art. 17(1)(a)–(d)`) at latest when restriction takes effect (`Art. 17(2)`), containing all 6 fields (`Art. 17(3)(a)–(f)`): measure/scope/duration, facts (disclose reporter identity **ONLY when strictly necessary** + prior `GDPR Art. 13` notice, `EDPB 3/2025 § 32`), automated detection/decision disclosure, legal ground + explanation, T&C ground + explanation, and redress options.
   - **Track 3 — `EKERTV_13_IP` & `EKERTV_13_MINOR`:**
     - *IP/Trademark (`§ 13(1)–(12)`):* Full-probative deed -> remove within **12 hours** (`§ 13(4)`), notify uploader in **3 business days** naming rightsholder -> **8-day** counter-notice (`§ 13(6)`) -> **immediate restore** (`§ 13(7)`) -> re-remove within **12h** on court interim injunction (`§ 13(9)` 10-bd window).
     - *Minor's Personality Rights (`§ 13(13)–(15)`):* Notify uploader in **1 business day**, **keep reporter identity secret (`§ 13(14)(d)`)**, keep removed even if uploader unidentifiable.
   - **Track 4 — `AUTHORITY_ORDER` (`DSA Art. 9`, `Ekertv. §§ 12, 12/A`):** Cybersecurity Authority or Criminal Court order -> execute within **1 business day** (**restorable quarantine** in S3/DB for temporary orders!), display authority/court + decision number to users, restore within **1 business day** upon expiry/lift.
   - **Life/Safety Alert (`DSA Art. 18`):** Immediate notice to law enforcement/Europol on suspected offence threatening life or safety.
5. **ISS Data Processing (`Ekertv. § 13/A(1)–(9)`):** Contract/billing ID & address (`(1)`), invoicing time/duration/location (`(2)`), technically indispensable data only (`(3)`). Secondary analytics/ad efficiency requires prior purpose + consent, continuous opt-out, **prohibition on linking to user ID**, and zero 3P transfer without consent (`(4)–(6)`). Delete immediately post-purpose/contract/billing (`(7)`).
6. **Encrypted User Comms (`Ekertv. §§ 3/B, 13/B`) & e-Evidence (`§§ 14/D–14/E`, eff. 2026-11-20):** If offering encrypted user-to-user messaging, `§ 13/B` imposes 1-year metadata retention; cross-border EU service triggers `§§ 14/D–14/E` NMHH establishment/rep notice.

### B. Micro/Small Exemption vs. Scale/Marketplace Triggers (`DSA Arts. 15(2), 19(1), 29(1)`)
- **Micro & Small Enterprise (`Rec. 2003/361/EC`: `< 50` staff & `<= €10M` turnover/balance sheet, +12m grace):** Exempt from `Art. 15(1)` annual report, `Arts. 20–28` (except `Art. 24(3)` request-based AMAR), and `Arts. 30–32` (marketplace KYBC).
- **Triggered Above Threshold (or Best-Practice Guardrails):**
  - `Art. 20(6)` internal appeals `>= 6m` with **meaningful human review** (`human_reviewer_id NOT NULL`; token rubber-stamp violates `GDPR Art. 22(1)`, `EDPB 3/2025 §§ 23, 33–38`).
  - `Art. 23` abuse suspension with prior warning & finite retention; `Art. 24(5)` PII-scrubbed SoR submission to EC Transparency DB.
  - `Art. 25` **Dark Patterns ban** (equal visual prominence, no nagging popups, cancel `<=` subscribe steps; `EDPB 3/2025 §§ 44–50`).
  - `Art. 26(3)` **absolute ban on profiling ads using direct or inferred `GDPR Art. 9(1)` data** (e.g., inferring religion from geolocation/food purchases, `EDPB 3/2025 § 77 Ex. 2`), even if GDPR would allow it (`§ 78`).
  - `Art. 27` recommender parameter disclosure + non-profiling sort UI (**zero shadow-profile collection while non-profiling mode is active**, `EDPB 3/2025 § 94`).
  - `Art. 28` minors protection (**never collect government ID or store raw DOB** solely for `Art. 28`; store eligibility boolean only, `EDPB 3/2025 §§ 100–101`).
  - `Art. 30` **Marketplace KYBC:** Collect trader ID, address, contact, ID/eIDAS, IBAN, trade register, EU compliance self-cert; verify best-effort; display `(a),(d),(e)`; **delete 6 months after contract end (`Art. 30(5)`)**.
  - *Russmedia* (`C-492/23`, `EDPB 3/2025 §§ 82–86`): Organizing/monetizing user ads can trigger `Art. 26` joint controllership — verify `Art. 9(1)` consent/derogation pre-publication & block bulk scraping (`Art. 32`).

---

## 2. Direct Marketing (`Grt.`), Terminal Storage (`Eht. § 155(4)`) & Image Rights (`Ptk. § 2:48`)

- **Direct Marketing (`Grt. § 6(1)–(8)`, `Ekertv. §§ 14, 14/A, 16/D`):**
  - **NO electronic soft opt-in in Hungary (`Grt. § 6(1)`):** Every promotional email/push to a natural person requires prior, unambiguous, explicit opt-in consent (`§ 6(4)` applies only to addressed postal mail `>= 500`!).
  - Capture declarant name, scope, voluntary consent (+ DOB/POB only if age-gated) in a consent registry (`§ 6(2),(5)`).
  - Offer **both email AND postal** free withdrawal (`§ 6(6)`), include opt-out contact in every message (`§ 6(7)`), and **immediately delete** personal data from the active marketing registry on withdrawal (`§ 6(3)`).
  - Consent-request messages cannot contain ads (`§ 6(8)`) and themselves require opt-in (`Ekertv. § 14(2)`). NMHH fines **50k–500k HUF** (repeatable, **no warning**, documentary proof required `Ekertv. § 16/D(5)–(6)`).
  - Strictly segregate **transactional/service SSE & push events** (user-requested order status / subscribed arrival ping) from promotional notifications.
  - Retain paid advertiser identity/tax ID/conformity declaration for **3 years** (`Grt. § 5(1)–(3)`). **Ban alcohol ads on website opening page** (`Grt. § 18(2)(a)`).
- **Terminal Equipment Storage / Cookies / SDKs (`Eht. § 155(4)`, `ePrivacy Art. 5(3)`):**
  - Storing or reading data on user devices (cookies, `localStorage`, SDK device IDs, analytics/crash telemetry) requires prior clear, comprehensive info + **opt-in consent** (`Eht. § 155(4)`), exempt ONLY when strictly necessary for transmission or an explicitly user-requested service (`ePrivacy Art. 5(3)`, `Ekertv. § 13/A(3)`). Backend ingest endpoints must drop/reject non-essential telemetry lacking consent.
- **Image & Voice Rights (`Ptk. §§ 2:43(g), 2:48, 2:51–2:53`):**
  - Consent required **BOTH to capture AND to publish** identifiable photos/voice of individuals, except crowd shots (*tömegfelvétel*) or public-life appearances (`2:48(2)`). Strict no-fault injunction/deletion (`2:51`) + *sérelemdíj* moral damages without proving extra harm (`2:52(2)`).
  - *S3 Media Pipeline:* Strip EXIF GPS/device metadata; require `photo_consent_attested: Boolean` on upload; serve via signed/controlled URLs (never raw public bucket) + restorable quarantine bucket for `12h`/`1bd` takedowns.

---

## 3. B2C Distance Contracts (`45/2014. Korm. r.`) & Consumer Complaints (`Fgytv.`)

*(Applies to B2C paid orders/subscriptions AND digital services paid with personal data beyond service delivery (`45/2014 § 1(1a)`). Pure B2B vendor subscriptions are exempt from 45/2014 & consumer Fgytv.)*

- **Electronic Contracting & Checkout (`Ekertv. §§ 5–6`, `45/2014 §§ 8/A, 11, 11/A, 15, 18–19`):**
  - Zero pre-ticked paid extras (`45/2014 § 8/A`); effective **pre-submit input-error review/edit step** (else not a contractual declaration, `Ekertv. § 6(1)`); prompt electronic receipt confirmation (**max 48 hours**, else buyer released, `Ekertv. § 6(2)–(3)`).
  - Disclose 24 pre-contractual items (`§ 11`) + marketplace ranking parameters, vendor trader-status declaration (`§ 11/A(b)`), non-trader warning (`§ 11/A(c)`), and obligation split (`§ 11/A(d)`).
  - **Mandatory CTA wording (`45/2014 § 15(2)`):** **`„fizetési kötelezettséggel járó megrendelés”`** — missing wording renders the contract **VOID (`semmis`)**!
  - Send contract confirmation on **durable medium** (email/PDF, `§ 18`). Waiving 14-day withdrawal for immediate digital/service start requires **express prior consent + simultaneous withdrawal-loss acknowledgment** (`§§ 19, 29(1)(a),(m)`), else consumer owes **0 HUF** (`§ 27`).
- **14-Day Withdrawal & 2026 Online Button (`45/2014 §§ 20–23, 29`):**
  - 14 calendar days (+12 months if omitted, `§ 21(1)`); refund within **14 days** (`§ 23(1)`).
  - **2026 mandatory online withdrawal function (`§ 22(1a)–(1c)`):** Continuously prominent **`„elállás a szerződéstől”`** -> simple form (name, contract ID, receipt email) -> **`„elállás megerősítése”`** -> immediate timestamped durable-medium receipt (`§ 22(1c)`).
  - **Key `mozgokofa` exceptions (`§ 29(1)`):** perishable/short-shelf-life goods (`(d)` — fresh street food/produce), unsealed hygiene goods (`(e)`), dated catering (`(l)`).
- **Consumer Complaints (`Fgytv. §§ 17/A, 29`):**
  - Publish *békéltető testület* details (`§ 17/A(1a)`); send **immediate email receipt** for electronic complaints (`§ 17/A(6a)`, eff. 2025-07-23) with unique ID (`§ 17/A(5)(g)`); substantive written reply within **30 days** (`§ 17/A(6)`) including *békéltető testület* + `§ 36/C` submission status on rejection (`§ 17/A(8)`).
  - **Retention (`§ 17/A(7)`):** Retain complaint protocols, written complaints, and replies for **3 YEARS** (updated from 5y eff. 2025-07-23!). Respond within **15 days** + mandatory participation in *békéltető testület* proceedings (`§ 29(8),(11)`).

---

## 4. Failure Traces (`Temptation → Violation → Sound Fix`)

| Temptation / Bug | Legal Violation | Sound Fix |
|---|---|---|
| Send promo push/email to existing buyers via EU "soft opt-in" | `Grt. § 6(1)` (NO electronic soft opt-in in HU); `Ekertv. § 16/D` (50k–500k HUF fine, no warning) | Explicit unbundled opt-in + immediate registry purge on opt-out + email & postal withdrawal channels |
| Chatbot-only support contact or silent content removal without SoR | `DSA Arts. 12(1), 17(1)–(3)` (applies even to microenterprises!) | Human-reachable electronic Point of Contact + 6-field `Art. 17(3)` SoR delivered at restriction time |
| Public S3 bucket URLs for vendor photos without EXIF strip or consent check | `Ptk. § 2:48` (*sérelemdíj* strict liability); breaks `12h`/`1bd` takedowns (`Ekertv. §§ 12–13`) | Signed/controlled URLs, EXIF strip, `photo_consent_attested`, restorable quarantine bucket |
| B2C checkout button says "Tovább / Fizetés" or lacks `„elállás a szerződéstől”` | `45/2014 § 15(2)` (contract **VOID**); `§ 22(1a)–(1c)` | Exact Hungarian statutory button labels + durable-medium receipts + `§ 29(1)(d)` perishable notice |
| Delete consumer complaints after 1y or omit instant email receipt | `Fgytv. § 17/A(6a), (7)` (3-year retention + immediate ack) | Automated receipt email + 30d SLA alert + 3-year retention purger |

## 5. Lawyer-Escalation Boundaries
- Full **Ptk. Book 6 (`§§ 6:77–6:106`)** ÁSZF incorporation & unfair consumer terms review.
- DSA Hosting -> Online Platform -> Online Marketplace tier & `Rec. 2003/361/EC` linked-enterprise consolidation.
- *Russmedia* (`C-492/23`) joint-controller exposure if promoted vendor listings/ads are monetized.
- Drafting ÁSZF, *impresszum*, `Fgytv. § 36/C` *békéltető testület* submission decision, and `Grt. § 6(3)` deletion vs. suppression-list proof.
