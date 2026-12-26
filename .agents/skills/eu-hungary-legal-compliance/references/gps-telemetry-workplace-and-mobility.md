# Hungarian Workplace GPS, Shift Telemetry & Mobility App Compliance Reference

> **Verified:** `2026-12-25` against `Mt.` (`2012. évi I. tv.`, *hatályos 2026-11-14*), `NAIH` Workplace Data Processing Guidance (`2016-11-15`, reconciled with post-2019 `Mt. §§ 9–11/A` & GDPR), and `EDPB 01/2020` (Connected Vehicles & Mobility-Related Applications v2.0, `2021-03-09`).

---

## 1. Statutory Rules: `Mt.` + `NAIH` + `EDPB 01/2020`

### A. Hungarian Labor Code (`Mt.`, 2012. évi I. tv.)
- **Scope (`Mt. §§ 3(2), 294(1)f)`):** Applies cumulatively with GDPR whenever a `Company` employs drivers (*munkavállaló*) regularly working in Hungary. Non-employee sole proprietors (*egyéni vállalkozó*) are outside `Mt.`, but GDPR + `ePrivacy Art. 5(3)` + `EDPB 01/2020` still apply in full.
- **Strict Necessity & Proportionality (`Mt. § 9(1)–(3)`):** Incorporates `Ptk. 2:42–54. §`. Personality-right restrictions require strict necessity (*feltétlenül szükséges*) + proportionality + prior written notice stating: **(a)** mode, **(b)** conditions, **(c)** expected duration, and **(d)** necessity/proportionality rationale (`§ 9(2)`). General advance waivers are void (`§ 9(3)`).
- **Technical Monitoring & BYOD (`Mt. §§ 10(1)–(5), 11/A(1)–(5)`):**
  - Employer may monitor **ONLY employment-related conduct** (`§ 11/A(1)`) and **ONLY with prior written notice** (`§§ 10(5), 11/A(1)`).
  - Employer IT devices are work-only absent contrary agreement (`§ 11/A(2)`); employer may inspect **only employment-related data** (`§ 11/A(3)–(4)`), including on **BYOD personal smartphones** used by agreement (`§ 11/A(5)`).
- **Biometrics Prohibited for Shift Login (`Mt. § 11(1)–(2)`):** Biometric identification is allowed ONLY to prevent serious/mass irreversible harm to life/health or statutory high-value/classified hazards — **banned** for ordinary shift login, attendance, or van check-in.
- **Electronic "In Writing" Proof (`Mt. §§ 22(2)a)–b), 24(4)`):** Electronic notice satisfies writing if reproducible unchanged with declarant + timestamp (`§ 22(2)a)`); **employer bears burden of proving delivery** (`§ 24(4)`).
- **Working Time vs. Breaks/Commute (`Mt. §§ 86(1)–(3), 134(1)–(2)`):** Working time **excludes rest breaks (`§ 86(3)a)`) and home-to-work commuting (`§ 86(3)b)`)**. Working-time records require daily start/end timestamps (`§ 134(1)–(2)`), **NOT** raw GPS breadcrumbs!
- **Works Council (`Mt. § 264(1), (2)c)–d)`):** If `üzemi tanács` exists (`>= 50` staff per `§ 236`), consult **>= 15 days before deciding** on employee data/monitoring policies.

### B. NAIH Workplace GPS Rules (Reconciled with Post-2019 `Mt. § 11/A` & GDPR)
- *(Reconciliation: Pre-2019 `Mt. § 11(1)` is now `Mt. § 11/A(1)` + `§ 9(1)–(2)`; pre-GDPR `Infotv.`/NAIH registration citations are superseded by `GDPR Arts. 5, 6, 7, 13, 30, 35, Ch. V`.)*
- **Employee consent is INVALID (`NAIH I.2.1`, `GDPR Art. 6(1)(a), 7, Recital 43`):** Subordination voids consent for mandatory work tracking. Use `GDPR Art. 6(1)(f)` legitimate interest + documented **5-step balancing test** (`NAIH I.2.3`) + safeguards (**graduality** *fokozatosság elve* and **employee presence** during conduct inspections).
- **Vehicle vs. Person & Off-Hours Kill Switch (`NAIH II.5`, pp. 33–34):**
  1. GPS data = **driver's personal data**; locate the **vehicle** for work organization/logistics/safety — never continuously surveil the person.
  2. Monitoring allowed **ONLY during working hours**; off-hours location **CANNOT be monitored**.
  3. Driver **MUST have a switch to turn GPS off** (*lehetőséget kell adni arra, hogy a GPS-t kikapcsolja*) during breaks, commute, and private trips (*magánút*).
  4. **Internal access restriction (`NAIH I.3, II.5`):** Notice must name exact internal roles allowed to view GPS data per purpose; unauthorized peers or non-executive corporate owners (`NAIH I.2.4`) cannot access raw driver tracks.

### C. EDPB 01/2020 Connected Vehicles & Mobility Apps (v2.0)
- **Scope & ePrivacy Art. 5(3) (`paras 3, 10–18, 21, 28, 49–56`):** Explicitly covers standalone smartphone mobility apps and shared multi-driver fleet vehicles. Smartphone = terminal equipment; accessing device storage/IDs/GPS SDKs requires prior opt-in consent unless strictly necessary for an explicitly user-requested service (`paras 17–18`). **Zero `GDPR Art. 6(4)` secondary repurposing** of Art. 5(3) data (`paras 53–55`).
- **7 Mandatory Geolocation Controls (`para 64`):** (1) proportional frequency/granularity; (2) explicit history disclosure (*"Are histories stored? Why?"*); (3) unbundled opt-in (when consent-based); (4) **never default-on / auto-start**; (5) **persistent active visual indicator** (`paras 64, 89`); (6) **one-tap deactivation at any time**; (7) **limited retention ceiling**.
- **Offence-Revealing Speed & Passive Wireless (`paras 34, 67–68, 101–102, 160`):** Instantaneous speed + precise GPS reveals traffic offences (`GDPR Art. 10`) -> **never persist raw speed/hard-braking/offence telemetry in cloud**; never scan/upload Wi-Fi SSID/BSSID or BLE MACs.
- **Hybrid Processing, Handover & Retention (`paras 46, 73–94, 113, 126, 160`):**
  - Deliver 2-layer notice directly to the **actual driver** in their language (Hungarian, `paras 46, 77, 87`) — never assume fleet admin informed them.
  - Prefer local/hybrid processing (`paras 73–78, 113`): store aggregate shift summary, purge raw GPS breadcrumbs promptly.
  - Provide driver profile manager + **one-tap local/history delete button** (`para 91`) + automatic local/cache wipe on vehicle reassignment/handover/sale (`paras 77, 92`).
  - **Vehicle-system security/access logs max 6 months (`<= 180d`, `para 94`)**; logically separate direct driver identity from high-frequency location streams (`para 160`); per-vehicle/tenant key isolation (`para 93`); **mandatory DPIA (`Art. 35`, `para 82`)**.

---

## 2. Backend, Schema, API, SSE & Purger Invariants (`mozgokofa`)

1. **Mid-Shift Pause / Private-Use (`magánút`) State (`VehicleAssignmentsTable`):**
   - Support `pause`/`resume` (`trackingPaused: Boolean` + separate `shareLocationWithCustomers: Boolean`) without terminating the employment shift record (`Mt. § 134`).
   - Reject/drop telemetry ingestion (`POST /vehicle-tracking/telemetry`) for any point whose `recordedAt` falls inside a paused window or outside `[startedAt, endedAt]`.
   - On `pause`, `unlink`, `end-active`, or `deleteAccount`, fire `hub.markOffline(vehicleId, assignmentId)` **post-commit** via conflated `PendingVehicleLocationEvents` (preserving terminal `Offline`) + `runSseCollectionWithReconnectWarning`.
2. **Timestamped Written Notice Gate (`Mt. §§ 9(2), 11/A(1), 22(2)a), 24(4)`):**
   - Persist `user_policy_acknowledgements(user_id, company_id, policy_version, notice_sha256, acknowledged_at)` and gate first vehicle link per policy version (`428` / `409`).
   - Decouple mandatory employee shift tracking (`Art. 6(1)(f)` + `Mt. § 11/A`) from genuinely optional customer live-map sharing (`shareLocationWithCustomers`) and distinguish `EMPLOYEE` vs. `CONTRACTOR_SOLE_PROPRIETOR` policy flags.
3. **Buyer Live-Map Minimization & Anti-Leak Guards (`VehicleRoutes`, `VehicleResponseDto`, `BuyerLocationPrecision`):**
   - Buyers may resolve vehicles **ONLY** via active rotating ephemeral `vehicleAlias` (`LiveVehicleAliasCodec`, 900s rotation) AND active assignment with `sharesLocationWithCustomers == true` — never allow arbitrary buyer enumeration of `GET /vehicles/{id}` when sharing is off.
   - Omit `licensePlate` from buyer responses unless strictly justified for physical pickup; gate `currentDriverPhoneNumber` / WhatsApp / Viber / Messenger links behind explicit per-driver/per-shift opt-in (`NAIH I.2.4`, `EDPB paras 29, 97, 119`).
   - Keep `BUYER_COORDINATE_PRECISION_SCALE` coarsening (~111m) and 30s timestamp bucketing on buyer feeds.
4. **Intra-Company Sync Scoping (`NAIH I.3, II.5`):**
   - Scope `VEHICLE_ASSIGNMENT` sync events and shift/location history reads strictly to authorized company roles (`COMPANY_ADMIN` / disclosed dispatcher) + the assigned driver's own record — never broadcast peer drivers' shift trails to all `company_memberships`.
5. **Strict Telemetry & Access-Log Retention Ceilings:**
   - **Never** justify 30-day raw `vehicle_locations` retention as `"payroll/hours verification"` (`Mt. § 134` needs start/end timestamps in `vehicle_assignments`, not 30d raw breadcrumbs). Compute shift aggregates at shift end (`EDPB paras 78, 113`) and keep raw GPS TTL minimal (e.g., `24h–72h`, `TODO(legal/product)` via DPIA).
   - Cap vehicle-telemetry access logs at `<= 180d` (`EDPB para 94`) unless separate Hungarian law mandates longer for auth/billing logs.
   - Keep `VehicleLocationsTable` deletion path consistent (avoid synchronous FK cascade blocking `user_location_erasure_queue`) and expose a driver handover/history-wipe endpoint (`EDPB paras 91–92`).
   - Reject/strip `speed`, `acceleration`, `braking`, `wifiSsid`, `bssid`, `bluetoothMac`, `imei` from telemetry DTOs; keep `GpsPlausibility` speed checks purely transient in memory (`EDPB paras 34, 67–68`).

---

## 3. Failure Traces (`Temptation → Violation → Sound Fix`)

| Temptation / Bug | Legal Violation | Sound Fix |
|---|---|---|
| Base mandatory employee shift tracking on `locationSharingConsentedAt` checkbox | `NAIH I.2.1`, `GDPR Art. 6(1)(a), 7, Recital 43`, `EDPB 01/2020 para 48` (coerced employee consent is void) | Use `Art. 6(1)(f)` + `Mt. § 11/A` + 5-step balancing test + timestamped written notice; reserve opt-in consent for genuinely optional public sharing |
| Only support full `/unlink` with no mid-shift GPS pause (`magánút` / break) | `NAIH II.5 p. 34`, `Mt. §§ 9(2), 86(3)a)–b)`, `EDPB 01/2020 paras 64, 91` | Add `pause`/`resume` endpoint + immediate client OS GPS stop; drop telemetry in paused windows while preserving `Mt. § 134` shift timestamps |
| Retain raw `vehicle_locations` for `30d` justified as "payroll/hours" | `Mt. § 134`, `NAIH I.1.2, II.5`, `EDPB paras 64, 113, 126` (disproportionate storage) | Compute aggregate shift duration/distance at shift end; shorten raw GPS TTL to DPIA-approved operational minimum (`24h–72h`) |
| `GET /vehicles/{id}` returns `licensePlate` & driver phone/chat links to any buyer even when `shareLocationWithCustomers == false` | `NAIH I.2.4`, `Mt. § 10`, `GDPR Art. 5(1)(c)`, `EDPB paras 29, 97, 119` | Require active `vehicleAlias` + `sharesLocationWithCustomers == true`, omit `licensePlate`, opt-in gate driver contact links |
| Broadcast `VEHICLE_ASSIGNMENT` `SyncChange`s to all `company_memberships` | `NAIH I.3, II.5` (internal access must be restricted to disclosed authorized roles) | Scope assignment/location sync & reads to `COMPANY_ADMIN`/disclosed dispatcher + driver's own record |
| Server-side biometric shift login or persisting raw speed/braking/Wi-Fi scans | `Mt. § 11(1)–(2)` (biometrics banned); `EDPB paras 34, 67–68` (`GDPR Art. 10` traffic offences) | Local-only OS biometric app unlock with PIN fallback; keep speed plausibility purely transient; reject wireless scan fields |
| Auto-start GPS on app launch/Bluetooth without visual icon, or keep vehicle access logs 365d | `EDPB paras 14–18, 64, 89, 94`, `Mt. § 11/A(1)` | Explicit user-triggered start + persistent visual icon + foreground notification; cap vehicle access logs `<= 180d` |

## 4. Lawyer-Escalation Boundaries
- Employee (`Mt.`) vs. independent contractor/sole proprietor (`Mt. § 294(1)f)`) classification & `GDPR Art. 26` joint-controllership with tenant `Company`.
- Formal Hungarian 5-step balancing test (`NAIH I.2.3`), `GDPR Art. 35` DPIA (`EDPB para 82`), `Mt. § 264` 15-day works-council consultation (`>= 50` staff), and exact DPIA-approved raw GPS TTL.
- BYOD agreement & cost reimbursement (`Mt. §§ 11/A(5), 51(2)`), and `GDPR Ch. V` transfer verification for Sentry/FCM/PubNub.
