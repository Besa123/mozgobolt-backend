# Belső Megfelelési Nyilvántartások (Alapító / DPO Sablon — NEM kerül az App DB-be!)

> **Miért itt, és nem a PostgreSQL app adatbázisban?** Kisvállalati / startup méretben az incidensnaplót (`GDPR Art. 33(5)`), a 3 éves felülvizsgálati jegyzőkönyvet (`Infotv. § 5(3)–(5)`) és az elhunyt érintettek kérelmeit (`Infotv. § 25`) az éles ügyfél-adatbázistól **elkülönített**, verziózott/titkosított belső nyilvántartásban érdemes vezetni.

---

## 1. Adatvédelmi Incidens-nyilvántartás (`GDPR Art. 33(5)`, `EDPB 9/2022 paras 121–129`)
*(Minden személyes adatot érintő incidenst rögzíteni kell — a NAIH felé nem bejelentésköteleseket is! **Tilos nyers PII-t rögzíteni ebben a naplóban.** A 72 órás NAIH óra az ésszerű bizonyosság pillanatától indul; `Art. 33(4)` szakaszos bejelentés használható.)*

| Incidens ID | Észlelés (UTC) | Bizonyosság / 72h óra start | Típus (`C/I/A`) | Érintett adatkör & becsült szám | Titkosítás / kulcs sértetlen? (`Art. 34(3)(a)`) | NAIH bejelentés? (Dátum / indoklás ha nem) | Érintett értesítés? (`Art. 34`) | Megtett intézkedések |
|---|---|---|---|---|---|---|---|---|
| `INC-YYYY-001` | — | — | — | — | — | — | — | — |

---

## 2. 3 Éves Kötelező Adatkezelési Felülvizsgálat (`Infotv. § 5(3)–(5)`)
*(Olyan `GDPR Art. 6(1)(c)/(e)` kötelező adatkezelésekre, ahol jogszabály nem határoz meg pontos időtartamot. A felülvizsgálat jegyzőkönyvét **10 évig** meg kell őrizni!)*

| Adatkör / Tábla | Jogszabályi alap | Felülvizsgálat dátuma | Következő határidő (`<= +3 év`) | Eredmény / Döntés | Jegyzőkönyv megőrzés vége (`+10 év`) | Felelős |
|---|---|---|---|---|---|---|
| `TODO(legal/product)` | — | — | — | — | — | DPO / Alapító |

---

## 3. Elhunyt Érintett Joggyakorlási Kérelmek (`Infotv. § 25`)
*(Halált követő **5 éven belül**: 1. életében tett közokirat/teljes bizonyító erejű magánokirat meghatalmazás (`Arts. 15–18, 21`); 2. ennek hiányában Ptk. közeli hozzátartozó (`Arts. 16, 21`, illetve `17–18` ha jogellenes/cél megszűnt) — **az elsőként fellépő közeli hozzátartozó jogosult**. A halotti anyakönyvi kivonat / személyi igazolvány másolatát ellenőrzés után **azonnal törölni kell**!)*

| Kérelem ID | Érintett ID (hash) | Halál dátuma | 5 éves határ | Jogcím (`Meghatalmazott` / `Első közeli hozzátartozó`) | Igazolás ellenőrizve & másolat törölve? | Teljesítés dátuma |
|---|---|---|---|---|---|---|
| `DEC-YYYY-001` | — | — | — | — | Igen / Nem | — |
