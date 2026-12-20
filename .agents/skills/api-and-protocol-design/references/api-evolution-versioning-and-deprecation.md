# API Evolution, Versioning, Compatibility & Deprecation

## 1. Asymmetric Breaking-Change Matrix (Success + Error Bodies, Headers, Paths, Flows)
- **Output (responses):**
  - *Compatible:* Adding new fields, optional -> required, and tightening `maxLength`.
  - *Breaking:* Renaming, moving, removing required fields, required -> optional, changing type/format/unit/meaning, **adding enum values** (if interpreted strictly by consumers), and **increasing `maxLength`** (overflows consumer DB `VARCHAR(N)` columns!).
- **Input (requests):**
  - *Compatible:* Adding optional fields (even containing required sub-fields), required -> optional, expanding numeric/length bounds, and **adding enum values**.
  - *Breaking:* Adding required fields, optional -> required, renaming/moving, tightening numeric/length bounds (e.g., adding `maxItems`), removing enum values, **retrofitting pagination** without defaulting to legacy full results, and adding mandatory `If-Match`.
- **Paths, Methods, Statuses, Flows, Security & Implicit Contracts:**
  - Changing paths/methods (`404`/`405`), changing status codes (`200 -> 201` breaks strict `=== 200`; `400 -> 422`), inserting mandatory flow steps (silent break), replacing security schemes, shrinking scopes, altering undocumented gateway `429` shapes, or regressing latency past client timeouts are **breaking**. Expanding scopes carelessly causes **security breaches**.
  - **Structural vs. semantic breaks:** Automated OpenAPI structural diffs (e.g., `oasdiff` in CI) catch wire-shape regressions, NOT behavioral/semantic changes (e.g., changing sort order, unit interpretation, or empty-list semantics). Catch semantic breakages with **Consumer-Driven Contracts (CDCs)** executed against real provider responses.
  - **Edge-proxy forward compatibility:** Verify API gateways, WAFs, and reverse proxies pass unknown additive headers/fields cleanly without stripping or rejecting them (`400`), otherwise additive releases break through the edge layer.

## 2. Three-Layer Schema Decoupling & Versioning Discipline
- **Three-layer decoupling:** Maintain independent schemas across (1) **external wire API contract** (OpenAPI 3.1 / JSON Schema Draft 2020-12 / Protobuf), (2) **internal domain model**, and (3) **persistence storage schema** (e.g., internal `EXPIRATION_DT DATE` never dictates external `expirationDate` or leaks SQL column changes to clients).
- **Version the contract, NEVER implementation builds:** Use semantic contract versions (`info.version: "1.2"`, optional `.PATCH` for doc-only edits — never `app-build.2025...`).
- **Prefix `/v1` upfront & choose URI vs. header versioning deliberately:**
  - Prefix path-level major versions from day one (**`/v1`** via OpenAPI `servers.url`) — retrofitting `/v1` later breaks unversioned clients. **NEVER version individual resources or operations** inside one API (`/v1/a` + `/v2/b`).
  - *Path versioning (`/v2`)*: Explicit, cache-friendly, trivially routable at proxies/CDNs and inspectable in logs.
  - *Header / media-type versioning (`Accept: application/vnd.example.v2+json`)*: Preserves clean resource URIs, but harder for browsers/manual tooling and **requires `Vary: Accept`** to prevent cross-version cache poisoning.
  - Avoid query-param versioning (`?version=2`).
- **Multi-protocol versioning:** On shared services exposing REST + gRPC + async messaging together, track compatibility per protocol surface (e.g., REST `/vN`, Protobuf package `v1`/`v2` field numbers, AsyncAPI/Schema Registry compatibility) rather than forcing lockstep major bumps across unaffected protocols.
- **Versioning strategies:** *Perpetual Stability* (stay on `v1`, batch breaks for `v2`), *Agile Instability* (sliding `Preview`/`Current`/`Deprecated`), or *SemVer* / *ISO-date* (`YYYY-MM-DD`).

## 3. Three-Phase Expand-and-Contract API Evolution
Execute unavoidable breaking changes without synchronized big-bang deployments:
1. **Expand:** Add the new endpoint/field/version alongside the old contract (additive, backward-compatible). Serve concurrent major versions from **one runtime via thin request/response controller adapters** (`V1 -> V2 -> V3` endpoint emulation mapping legacy shapes onto the current domain model) rather than duplicating services/databases.
2. **Migrate:** Point callers incrementally to the new contract. Track active legacy-version traffic via **`User-Agent` / client-key / API-key usage telemetry** so sunset decisions rest on observed caller lists, not guesswork.
3. **Contract:** Once telemetry hits zero (or the published window expires), disable and physically remove the legacy route/field. Return **`410 Gone`** briefly during shutdown transition before decommissioning if clients need an explicit permanent-removal signal.

## 4. Deprecation, External Security Notes & Zombie API Elimination (OWASP API9)
- **Standard deprecation headers:** Emit **RFC 9745 (`Deprecation: @<unix-epoch>` RFC 9651 Date item — NOT boolean `true` or HTTP-date!)** + **RFC 8594 (`Sunset: <HTTP-date>`)** + **RFC 8288 `Link: <...>; rel="deprecation"` / `rel="sunset"`** with published removal timelines.
- **Proportional deprecation windows:** Tie deprecation window length to each API/protocol's rate of change and consumer upgrade cadence (short for controlled internal services; longer for partner integrations and slow app-store mobile clients).
- **External Security Notes (ESNs):** Publish validation ownership, caller obligations (e.g., webhook HMAC verification), unsupported use cases, and non-requirements directly in **OpenAPI 3.1** specs (RFC 3552 pattern). Redesign any API callers repeatedly misuse instead of piling on doc warnings.
- **Authoritative inventory & zero-trust third parties:** Maintain an authoritative OpenAPI inventory + Spectral + **`oasdiff`** semantic diff in CI and physically decommission deprecated `/v1` zombie routes (OWASP API9). Apply identical zero-trust validation to all third-party API responses, redirects, and webhooks (OWASP API10).

## 5. Failure Traces
| Temptation / Bug | Concrete Failure / Attack Trace | Sound Fix |
|---|---|---|
| Relying solely on structural OpenAPI diff without CDCs | Provider changes `amount` unit (cents -> dollars) or reverses default sort order; JSON schema stays identical, CI passes green, callers misbill or paginate wrong data. | Pair CI **`oasdiff`** structural checks with **Consumer-Driven Contracts (CDCs)** verifying semantics and invariants. |
| Shipping unversioned `/` endpoints and retrofitting `/v1` later | Adding breaking changes forces duplicate paths or breaks existing mobile/SDK clients that hardcoded root routes. | Prefix `/v1` upfront, decouple API/domain/storage schemas, and evolve via 3-phase Expand-and-Contract. |
| Sunsetting `/v1` without `User-Agent`/client-key tracking or leaving zombie routes running | Premature removal breaks silent high-value partner integrations; forgotten legacy `/v1` bypasses new AuthZ/rate-limit rules (OWASP API9). | Emit RFC 9745 `Deprecation` + RFC 8594 `Sunset`, track callers by client key/`User-Agent`, return `410 Gone` briefly, then physically delete `/v1`. |
| Using header versioning without `Vary: Accept` | CDN caches `v2` JSON response under bare URL and serves it to `v1` clients, crashing strict parsers. | Prefer path `/vN` versioning; if media-type versioning is mandatory, emit `Vary: Accept` on every response. |
| Tightly binding SQL table columns straight to JSON wire fields | Renaming DB column `EXPIRATION_DT` or migrating `DATE` -> `TIMESTAMPTZ` immediately breaks external JSON contracts. | Enforce three-layer decoupling between external API contract, internal domain model, and storage schema. |
