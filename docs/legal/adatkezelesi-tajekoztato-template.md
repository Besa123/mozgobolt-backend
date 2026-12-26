# Adatkezelési Tájékoztató (Sablon — 1.0 verzió)

> **Jogszabályi alap:** `GDPR (EU) 2016/679 Arts. 13–14`, `Infotv.` (`2011. évi CXII. tv.`), `Eht. § 155(4)`, `Grt. § 6`.
> **Megjegyzés:** Jogi felülvizsgálat és `TODO(legal/product)` mezők kitöltése kötelező éles indulás előtt.

## 1. Adatkezelő és Adatvédelmi Tisztviselő (DPO)
- **Adatkezelő:** `TODO(legal/product): [Cégnév, székhely, e-mail]`
- **DPO / Adatvédelmi kapcsolat:** `TODO(legal/product): [privacy@domain.hu]`

## 2. Kezelt adatok, jogalapok és megőrzési idők
| Adatkör | Cél | Jogalap | Megőrzési idő |
|---|---|---|---|
| Fiókadatok (e-mail, név, szerepkör, jelszó-hash) | Regisztráció (min. **16 éves kor**, `GDPR Art. 8`), belépés | Szerződés teljesítése (`Art. 6(1)(b)`) | Fiók törléséig (`POST /api/v1/auth/delete-account`) |
| Munkamenet- és biztonsági tokenek (`__Host-refresh_token`) | Hitelesítés, visszaélés-megelőzés | Szerződés / jogos érdek (`Art. 6(1)(b),(f)`) | Lejárat + `7 nap` (egyszeri tokenek) |
| Kedvencek és mentett helyek | Vevői térképhasználat | Szerződés (`Art. 6(1)(b)`) | Fiók vagy elem törléséig |
| Közelségi értesítések és eszköz-tokenek (`Eht. § 155(4)`) | Kifejezetten kért közelségi push értesítés | Hozzájárulás (`Art. 6(1)(a)`, `Eht. § 155(4)`) | Visszavonásig / `90 nap` inaktivitásig (`30 nap` értesítési napló) |
| Élő jármű-helyadatok (`vehicle_locations`) | Élő térkép megjelenítés, műszak-szolgáltatás | Szerződés / jogos érdek (`Art. 6(1)(b),(f)`) | **`72 óra`** (DPIA által jóváhagyandó, `TODO(legal/product)`) |
| Biztonsági napló (`security_audit_log`) | Incidenskezelés, visszaélés-felismerés | Jogos érdek (`Art. 6(1)(f)`) | `365 nap` (jármű-hozzáférési napló max `180 nap`, `EDPB 01/2020 para 94`) |
| Hozzájárulási napló (`consent_records`) | `GDPR Art. 7(1)` bizonyíthatóság | Jogi kötelezettség (`Art. 6(1)(c)`) | Fiók törléséig (vagy elévülésig) |

## 3. Adatfeldolgozók és EEA adattovábbítás (`GDPR Arts. 28, 44–49`)
- Tárhely / DB / S3: `TODO(legal/product): [EEA régió, pl. eu-central-1]`
- Hibakövetés (Sentry — PII/GPS/userId automatikusan szűrve): `TODO(legal/product): [EU/DE DSN]`
- E-mail (Resend) / Push (FCM) / Valós idejű jelzés (PubNub): `TODO(legal/product): [DPA + EU-US DPF / SCC + TIA]`

## 4. Érintetti jogok (`GDPR Arts. 15–22`, `Infotv. § 25`)
- **Hozzáférés és adathordozhatóság (`Arts. 15, 20`):** Önkiszolgáló export: `GET /api/v1/privacy/export?scope=access|portability` (1 hónapos SLA).
- **Helyesbítés (`Art. 16`) és törlés (`Art. 17`):** Profil szerkesztése / végleges fióktörlés (kivéve `Infotv. § 61(6)–(7)` jogi visszatartás / `Art. 17(3)(b)`).
- **Korlátozás (`Art. 18`):** `POST /api/v1/privacy/restriction` (azonnali leállítás a live térképről és értesítésekből).
- **Hozzájárulás visszavonása (`Art. 7(3)`, `Grt. § 6(3)`):** 1 kattintással a Beállításokban (`DELETE /api/v1/consents/{purposeCode}`), ingyenesen, e-mailben és postai úton is.
- **Elhunyt érintett jogai (`Infotv. § 25`):** A halált követő **5 éven belül** meghatalmazott vagy közeli hozzátartozó útján.
- **Panaszjog (`GDPR Art. 77`):** Nemzeti Adatvédelmi és Információszabadság Hatóság (**NAIH**), 1055 Budapest, Falk Miksa utca 9–11., `ugyfelszolgalat@naih.hu`, https://www.naih.hu.
