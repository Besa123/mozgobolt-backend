# ÁSZF, Moderációs Szabályzat és Mozgóbolt Felelősségi Nyilatkozat (Sablon)

> **Jogszabályi alap:** `DSA Art. 14, 16–18`, `Ekertv. §§ 5, 12, 12/A, 13`, `Ptk. § 2:48`, `210/2009. (IX. 29.) Korm. r.`, `EU Data Act Ch. VI`.

## 1. Szolgáltatás jellege és Mozgóbolt felelősségi határ (`210/2009. Korm. r.`)
- A platform élő térképes megjelenítési és flottakövetési szolgáltatást nyújt; nem működik fizetési közvetítőként vagy kereskedőként.
- A mozgóbolt / mozgó vendéglátóhely üzemeltetésének minden hatósági feltétele — különösen a székhely szerinti jegyzői bejelentés (`210/2009. Korm. r. §§ 2 a), 6`), a járművön történő jól látható cégnév és székhely feltüntetés (`§ 14(2)`), a tiltott termékek (`§ 14(1)` élő állat, nemesfém; `3. melléklet`) betartása, a közterületi/útkezelői engedélyek (`§ 16(1)`), valamint az NÉBIH/HACCP/NTAK/NAV pénztárgép- és számlázási kötelezettségek — **kizárólag az adott kereskedő (Vendor) felelőssége**.

## 2. Képfeltöltés és képmáshoz való jog (`Ptk. § 2:48`)
- Járműfotó kizárólag a platform saját feltöltési végpontján tölthető fel (külső URL nem engedélyezett), ahol automatikus vírusvizsgálat és EXIF-metaadat törlés fut.
- A feltöltő minden feltöltéskor (`X-Photo-Consent-Attested: true`) szavatolja, hogy a képen felismerhető természetes személy kizárólag előzetes hozzájárulásával (`Ptk. § 2:48(1)`) vagy tömegfelvétel kivétel (`§ 2:48(2)`) alapján szerepel.

## 3. Tartalommoderáció és Jogsértő Tartalom Bejelentése (`DSA Arts. 14, 16–18`, `Ekertv. §§ 12–13`)
- **Bejelentés (`DSA Art. 16`):** Bárki bejelenthet jogsértő tartalmat a `POST /api/v1/moderation/reports` űrlapon (anonim bejelentés engedélyezett; CSAM esetén bejelentői adat nem kerül gyűjtésre).
- **Határidők:**
  - Szerzői jogi / védjegy bejelentés (`Ekertv. § 13`): **12 órán belül** eltávolítás, **3 munkanapon belül** értesítés, **8 napos** kifogási határidő.
  - Kiskorú személyiségi jogai (`Ekertv. § 13(13)–(15)`): **1 munkanapon belül** értesítés, bejelentő személyazonossága szigorúan titkos.
  - Hatósági / bírósági végzés (`Ekertv. §§ 12, 12/A`, `Infotv. § 61/A`): **1 munkanapon belül** helyreállítható karantén (törlés nélkül).
  - Általános `DSA Art. 16` bejelentés: **72 órán belüli** elbírálás + `DSA Art. 17(3)` indokolás (Statement of Reasons) emberi felülvizsgálattal.

## 4. B2B SaaS Adathordozhatóság (`EU Data Act Ch. VI`)
- Céges adminisztrátorok (`COMPANY_ADMIN`) bármikor, **díjmentesen (0 Ft kilépési/egress díj)** exportálhatják cégük adatait gépileg olvasható JSON formátumban (`GET /api/v1/companies/{id}/export`).
