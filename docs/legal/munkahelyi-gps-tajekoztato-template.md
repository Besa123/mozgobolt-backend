# Munkahelyi és Sofőr GPS Helymeghatározási Tájékoztató (2 Rétegű Sablon)

> **Jogszabályi alap:** `Mt. §§ 9(2), 10(5), 11/A(1), 22(2)a), 24(4), 86(3), 134`, `NAIH 2016 II.5`, `EDPB 01/2020 paras 46, 64, 77, 87, 91`.
> **Frontend:** Az 1. réteget jelenítsd meg közvetlenül a sofőrnek az első jármű-hozzárendelés (`/vehicles/{id}/link`) előtt, és rögzítsd a nyugtázást a `POST /api/v1/companies/{companyId}/tracking-notice/acknowledge` végponton (`428` kapu). **SOHA ne kérj „hozzájárulást” munkavállalói kötelező műszak-követéshez!**

## 1. Réteg — Gyors Összefoglaló (Képernyő-kártya)
- **Miért történik helymeghatározás?** Kizárólag a **jármű** munkaidő alatti logisztikai helyzetének megjelenítésére (és külön, opcionális kapcsolóval a vevői élő térképen való megjelenítésre). Nem személyek folyamatos megfigyelésére szolgál (`NAIH II.5`).
- **Jogalap:** Munkavállalók esetén munkáltatói jogos érdek (`GDPR Art. 6(1)(f)` + `Mt. § 11/A`, `TODO(legal/product): 5 lépéses érdekmérlegelési teszt csatolandó`); egyéni vállalkozók esetén szerződés teljesítése (`Art. 6(1)(b)`). A vevői élő térképes megjelenítés és a sofőr telefonszámának megjelenítése **külön, önkéntes opt-in kapcsoló**.
- **Tárolunk-e helyelőzményt?** Igen, a nyers GPS-pontok kizárólag **`72 óráig`** (`TODO(legal/product): DPIA szerinti végleges érték`) kerülnek tárolásra működési és hibaelhárítási célból; a munkaidő-nyilvántartáshoz (`Mt. § 134`) csak a műszak kezdő/záró ideje és összesített időtartama marad meg.
- **Ki láthatja az adatokat?** Kizárólag a cég kijelölt adminisztrátorai (`COMPANY_ADMIN`); más sofőr kollégák nem látják a Te műszak- és helyadataidat. A vevői térkép csak kb. 111m-re kerekített pozíciót és 15 percenként forgó álnevet lát — rendszámot nem.
- **Munkaközi szünet és magánút (`Mt. § 86(3)`, `NAIH II.5`):** A GPS **csak aktív műszakban** működik. A **„Szünet / Magánút (GPS ki)”** gombbal (`/assignments/me/pause`) bármikor, egyetlen érintéssel leállíthatod a helymeghatározást a műszak megszakítása nélkül.

## 2. Réteg — Részletes Jogi Tájékoztató (`Mt. § 9(2)` & `GDPR Art. 13`)
- **Szükségesség és arányosság indoklása (`Mt. § 9(2)`):** `TODO(legal/product): [Munkáltatói érdekmérlegelési teszt kivonata]`
- **Ellenőrzés fokozatossága és munkavállaló jelenléte (`NAIH I.2.3, II.5`):** `TODO(legal/product): [Eljárásrend, ellenőrzésre jogosult személyek]`
- **BYOD / Saját eszköz használat (`Mt. § 11/A(5)`):** A munkáltató kizárólag a munkaviszonnyal összefüggő adatokat tekintheti meg; magánadatokat, sebességet, Wi-Fi/Bluetooth azonosítókat az alkalmazás nem gyűjt.
- **Műszak-előzmény törlése (`EDPB 01/2020 para 91`):** A sofőr bármikor kérheti saját műszak nyers GPS-előzményének törlését (`DELETE /api/v1/vehicles/assignments/{id}/location-history`), kivéve aktív jogi visszatartás esetén.
- **Jogorvoslat:** Munkáltatói panasz, **NAIH** (`ugyfelszolgalat@naih.hu`), munkaügyi bíróság (`Mt.`).
