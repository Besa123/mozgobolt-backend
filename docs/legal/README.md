# Legal Page & Internal Register Templates (`docs/legal/`)

> **Important:** These are **engineering-ready starter templates** mapped to verified EU & Hungarian statutes (`2026-12-26`). Every `TODO(legal/product)` placeholder **must** be filled in and approved by Hungarian legal counsel / DPO before public launch.

## 1. Public Static Pages (Hand Off to Frontend Agent -> Web/App HTML & Screens)
| File | Statutory Basis | Target Route / Screen |
|---|---|---|
| [impresszum-template.md](impresszum-template.md) | `Ekertv. § 4(a)–(h)`, `DSA Arts. 11–12` | `/impresszum` (footer + App Settings) |
| [adatkezelesi-tajekoztato-template.md](adatkezelesi-tajekoztato-template.md) | `GDPR Arts. 13–14`, `Infotv.`, `Eht. § 155(4)`, `Grt. § 6` | `/adatvedelem` (registration + footer + App Settings) |
| [munkahelyi-gps-tajekoztato-template.md](munkahelyi-gps-tajekoztato-template.md) | `Mt. §§ 9(2), 11/A`, `NAIH II.5`, `EDPB 01/2020` | 2-layer driver pre-shift gate + Driver Privacy Center |
| [aszf-es-moderacio-template.md](aszf-es-moderacio-template.md) | `DSA Art. 14`, `Ekertv. §§ 5, 12–13`, `Ptk. § 2:48`, `210/2009 Korm. r.` | `/aszf` (downloadable/retrievable) |

## 2. Internal Founder / DPO Registers (Keep Out of Production App DB!)
| File | Statutory Basis | Owner |
|---|---|---|
| [internal-compliance-registers-template.md](internal-compliance-registers-template.md) | `GDPR Art. 33(5)` Breach Register, `Infotv. § 5(3)–(5)` 3-Yr Review / 10-Yr Log, `Infotv. § 25` Deceased Claims | Founder / DPO (Git/Notion/encrypted vault) |
