# Authorization, RBAC, ABAC, Capabilities & Macaroons

Concrete rules for fail-closed access control, privilege-escalation prevention, groups/LDAP, domain-scoped RBAC, ABAC/OPA policy architectures, capability URIs, and Macaroons.

---

## 1. Fail-Closed Authorization & Privilege-Escalation Invariants

- **Layered Control Inversion, 3D Access Triples & Minimal TCB:** Moving up `Hardware -> OS -> Middleware -> App` boosts expressiveness while reducing dependability. Integrity requires **3D access triples `(subject, program/TP, object)`** (never bare 2D ACLs alone so data mutates only through validated logic); separate **groups** (affiliation/rank) from **roles** (temporary formal handover). Keep the **Reference Monitor / TCB** small enough to verify; beware **composition downgrade** (joining individually secure subsystems or crude SSO degrades to the weakest link). Recognize the crypto/access-control fault line: public-key/attribute certificates reimplement capabilities (fast runtime checks, harder per-object audit/revocation).
- **Complete Mediation (3 Compliance Tiers):** Protect **every** path to an asset with equivalent enforcement (including direct downloads, PDF exports, and alternate UIs — e.g., hiding Tax ID on screen while printing it on a replacement tax PDF defeats policy):
  - *High (target):* Single chokepoint/bottleneck guard controlling all resource access.
  - *Medium (acceptable fallback):* Multiple paths invoking the **exact same shared guard code**.
  - *Low (reject in audit):* Inconsistent ad-hoc checks across paths.
- **Prevent Confused Deputy & Preserve Caller Context:** Whenever high-privilege code acts for a lower-privilege caller, propagate the caller's principal/trust context end-to-end (shared `Deputy -> Utility` helpers unaware of low-trust callers execute dangerous ops on their behalf; audit privileged side effects like logging so untrusted input cannot corrupt them).
- **Fine-Grained Access Policies & Self-Declared "Relief Valves":** Go beyond coarse OS/CRUD read-write: enforce per-principal rate/volume caps (e.g., max 20 tx/hr or 100 customer records/shift), time-of-day/shift windows, **no self-service** (staff blocked from own accounts), and **dual-principal approval** above thresholds. To avoid setting overly broad static caps for rare spikes, pair a tight baseline limit with a temporary **self-declared exception** requiring a logged rationale, audited asynchronously and used to tune limits legitimately.
- **401 vs. 403 vs. 404 precision:** Return `401 Unauthorized` (+ `WWW-Authenticate`) when identity is missing/invalid/expired; return `403 Forbidden` when identity is authenticated but lacks permission/scope — or **`404 Not Found`** when concealing the existence of private tenant/object IDs (anti-BOLA enumeration). When ACID constraints force sensitive tables to share a service, enforce **defense-in-depth AuthZ at both API gateway / Policy Proxy and service/mesh layers**.
- **Fail-closed default:** Absent ACL/role rows MUST resolve to empty permissions (`orElse(emptySet())` -> `403`), never NPE/`500` or implicit allow. Use typed non-empty `EnumSet`/sealed sets rather than fragile string regexes (e.g., `r?w?d?` silently accepts `""`).
- **Atomic initial ownership:** Create a new domain resource AND insert its initial owner ACL/role row inside the **same database transaction**.
- **Monotonic permission delegation:** Any endpoint granting permissions/roles to another user (e.g., `addMember`, invite, share) MUST enforce either:
  1. `requestedPerms ⊆ callerPerms` (caller can never grant more authority than they possess), OR
  2. An explicit admin/owner privilege gate (`rwd` / `OWNER`).
- **Domain-Operation APIs & Read/Write Privilege Separation:** Expose **domain operations** (`addLegalAgreement`, `addConfirmedPayment`, `transfer`), NEVER anemic CRUD state setters (`setCustomerActivated(id, true)`) or split primitives (`withdraw` + `deposit`) that let callers bypass invariants. Pass read-only **Entity Snapshots** to read-only flows so mutators are structurally unreachable.
- **Aggregate Encapsulation:** Expose repositories ONLY for Aggregate Roots; require all cross-entity mutations inside an aggregate to flow through Root methods.

---

## 2. Groups, LDAP, RBAC & Separation of Duties

### Users, Groups & AuthN/AuthZ Layering
- **Resolve identity attributes at AuthN, enforce at AuthZ:** Resolve user groups/claims during authentication (e.g., from IdP/OIDC/LDAP/user store) and attach them to the request context — do not hard-couple authorization filters to local `group_members` SQL JOINs.
- **LDAP security & performance:**
  - Use a dedicated least-privilege service bind account for directory lookups.
  - **Prevent LDAP injection:** Always use JNDI parameterized search filters (`{0}`, `{1}` with `Object[]`), never string concatenation.
  - Prefer directory-maintained virtual user attributes (`isMemberOf`) + short-TTL caching over slow dynamic groups (`groupOfURLs`).
- **Dynamic group SQL safety:** When querying ACLs for a variable list of groups, build parameterized SQL placeholders or transaction-scoped temp-table JOINs — zero string concatenation.

### Domain-Scoped RBAC
- **Role indirection invariant:** Assign permissions exclusively to **roles**, never directly to individual users or groups; assign users/groups to roles (enables instant auditing: "who can do X?").
- **Tenant / resource realm scoping & Data Classification Zones:** Always scope role assignments and **tenant SSO identity boundaries** to a domain/tenant/resource (`company_id`, `space_id`) so an `OWNER` of Company A holds zero privileges in Company B. Validate assigned role names against a strict allowlist, enforce **Public / Private / Secret** classification zones across services and stores, and split unrelated mixed-topic records (e.g., billing vs. abuse/fraud contexts) so compromised or contested topics cannot contaminate billing or bypass fraud controls.
- **Separation of Duties (Parallel, Serial & Dynamic SoD) + Clark-Wilson Limits:** Enforce mutually exclusive roles (sysadmin cannot edit/delete audit logs; payment requester cannot approve; assign across different executive chains). **Serial SoD** (request -> approve -> reconcile -> pay) scales better operationally than parallel dual control; enforce **Dynamic SoD** (`approver_id != creator_id` history check) so promotions/role edits never retroactively collapse SoD; enforce **mandatory consecutive access-revoked leave** (>=10 days / <=15 mo) and minimize omnipotent admins. Under **Clark-Wilson** (UDI -> CDI exclusively via validated TPs + append-only audit CDI), guard against its 4 failure modes: stateful TCB sprawl, syntactic balance != semantic correctness (paying wrong payee), undefined SoD policy, and Rule-9 security-officer privilege concentration (one rogue officer minting two manager accounts).
- **Authorization–Environment–Intent Triad for Irreversible Actions:** Gate destructive/catastrophic operations (bulk deletes, key zeroization, mass payouts, prod rotations) behind three orthogonal checks: (1) cryptographic authority (`k-of-n` / dual approval), (2) verified environmental/target precondition, and (3) explicit typed intent confirmation bound to exact parameters. **Never model serial human checklists as independent fault multipliers** ($p^k$ Minot–Barksdale correlated-failure fallacy).
- **Mandatory, Multilevel (MLS) & Multilateral Isolation Models:**
  - **Bell-LaPadula (Confidentiality: No Read Up / No Write Down)** & **Biba (Integrity: No Read Down / No Write Up; Low-Water-Mark)**: prevent Trojan exfiltration and untrusted-input corruption (High-Water-Mark causes label creep; unrestrained downgraders break BLP — McLean's System Z).
  - **Type Enforcement (TE) & OS MAC:** Bind privileges to code domains (assured pipelines); prefer **label/SID-mediated MAC (SELinux Flask / seccomp-bpf)** over mutable path-based rules (AppArmor fails on renames, symlinks, `/tmp`, non-file objects).
  - **MLS Composition, Covert & Polyinstantiation Traps:** (1) **Feedback breaks noninterference** (OTP-XOR counterexample — always re-verify composed boundaries & use buffered randomized-ACK diodes like NRL Pump across asymmetric trust levels); (2) **Cascade Problem** (chaining overlapping span-limited components violates span bounds); (3) **~1 bit/sec OS covert floor** leaks 256-bit keys in ~4 min -> isolate root keys in hardware HSM/KMS; (4) **Polyinstantiation** — isolate tenant namespaces and return uniform non-existence responses so High/Tenant-A object names never leak to Low/Tenant-B.
  - **Multilateral Models:** Use **Lattice compartmentation**, **Brewer-Nash Chinese Wall** (free initial client choice + mandatory conflict-of-interest lock-in + \*-property blocking Trojan cross-tenant laundering), and **BMA stateful flow** ($\text{ACL}(B) \subseteq \text{ACL}(A)$) to stop lateral cross-tenant leaks.
- **Per-request lookup efficiency:** Execute a single `JOIN` (`role_permissions ⋈ user_roles`) in one authz pre-filter and cache effective permissions on the request context for downstream guards.

---

## 3. Attribute-Based Access Control (ABAC) & Policy Architectures

- **Four attribute dimensions:** Subject (`user`, `groups`, `acr`, `auth_time`), Resource (URI, tenant/resource ID, classification), Action (HTTP method/op), Environment (`timeOfDay`, client IP, active shift state — inject clock/environment as explicit inputs so policies are deterministically unit-testable).
- **Combining algorithm invariant:**
  - Standalone ABAC MUST use **default-deny + deny-overrides** (require >=1 explicit `PERMIT` and 0 `DENY`s).
  - Default-permit + deny-overrides is permissible **only** when ABAC runs as an additive restriction filter layered *on top of* mandatory RBAC/ACL enforcement.
- **NIST ABAC / XACML Topology:**
  - **PEP** (Policy Enforcement Point: middleware/gateway) intercepts requests -> queries **PDP** (Policy Decision Point: e.g., OPA/Rego, Drools) -> pulls attributes from **PIP** (Policy Information Point: DB/UserInfo) -> governed via **PAP** (Policy Administration Point).
  - Always `dispose()` stateful per-request rule engine sessions in `finally`.
- **Defending Against Silent Schema-Drift Bypass (ABAC's #1 prod failure):**
  1. Layer ABAC over a simpler RBAC backstop (defense-in-depth).
  2. Run automated **negative end-to-end tests against live API schemas** (stale unit mocks miss XPath/JSON-path field renames that silently break `DENY` rules and fail open).
  3. Store policies in VCS with code review and rollback.
  4. Avoid hyper-centralizing every rule (bureaucratic bottlenecks cause teams to leave overly broad rules violating POLA).
  5. Continuously benchmark policy evaluation latency.

---

## 4. Capability-Based Security, Capability URIs & Macaroons

Capabilities eliminate **ambient authority** (cookies, IP allowlists) and **Confused Deputy** attacks by bundling an unforgeable reference to a specific resource together with its explicit permissions.

### Capability URIs & HATEOAS Rules
- **Path & attenuation verification:** Server MUST verify exact `token.path == request.pathInfo()` before applying `token.perms`. Every child HATEOAS capability URI minted during a request MUST have `childPerms ⊆ callerPerms`.
- **Leakage vector controls:**
  - Path (`/res/<cap>`) and query (`?access_token=<cap>`) leak via server/proxy logs, `Referer`, and browser history — keep TTLs short, emit `Referrer-Policy` + `rel="noreferrer"`, avoid in browser-navigated pages, and never use userinfo (`https://<cap>@host` — phishing/blocked).
  - **Browser Web-Keys (`#<capability-token>`):** Fragments are never sent to servers or `Referer`. Static cacheable JS shell extracts `new URL(url).hash.substring(1)`, clears hash, and calls API via `fetch`.
  - **CRITICAL 3xx Redirect Fragment Leak:** Browsers copy `#fragment` onto external `3xx` redirect targets unless `Location` explicitly includes a fragment! Always append an explicit `#` on external redirect `Location` headers, and do not let SPA History API routing strip real `#` fragments.
- **Combining Capabilities with Identity Cookies (Anti-Identity-Attribution CSRF):**
  - Pairing an *unlinked* capability URI with an identity cookie lets an attacker use their own valid capability to CSRF a victim's browser so the action is attributed to the victim's cookie.
  - **Fix:** Bind `capability.username == request.subject`. Now stolen capabilities fail without the `HttpOnly`/`Secure` cookie, and cookies cannot be CSRF'd without the victim's capability. Support controlled sharing via a `/capabilities` exchange endpoint verifying `path` match and `requestedPerms ⊆ tokenPerms`.
- **Storage bound:** Avoid never-expiring DB-backed capabilities (unbounded DB growth); use self-contained cryptographic tokens (JWT/Macaroons) or reuse identical capability tokens.

### Macaroons (Offline Attenuable Capabilities)
- **Construction:** Root tag $T_0 = \text{HMAC-SHA256}(\text{rootKey}, \text{id})$; each caveat $C_i$ folds $T_i = \text{HMAC-SHA256}(T_{i-1}, C_i)$ and discards $T_{i-1}$. Any bearer can append narrowing caveats offline without secret keys or API roundtrips; removing caveats is infeasible.
- **Mandatory Macaroon Invariants:**
  1. **Monotonic restriction ONLY:** Caveats may ONLY narrow authority (`time < ...`, `method = GET`, `geofence ...`) — NEVER grant permissions or trust asserted claims inside a caveat.
  2. **Fail-closed verification:** Reject if ANY caveat fails OR has no registered verifier. Verify final MAC with `MessageDigest.isEqual`.
  3. **Untrusted `location` & no confidentiality:** `location` is NOT MAC-protected (untrusted hint only). Macaroons provide integrity only — wrap a `ConfidentialTokenStore` for confidentiality.
  4. **Contextual caveats:** Clients keep base macaroons locally and append tight ephemeral caveats (`method = PUT`, `time < now+5s`) immediately before sending over untrusted channels.
  5. **Third-party caveats & discharge macaroons:** Encrypt a 256-bit random `<caveat-secret>` under the API's key inside the macaroon; client obtains a cryptographically bound discharge macaroon from the third party (even ahead of time for offline verification!).
  6. **Never paste production macaroons into online debuggers** (e.g., `macaroons.io`).

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack Trace | Sound Fix |
|---|---|---|
| Allow any member (`r`) to invoke `addMember` with arbitrary `perms` | Read-only user registers sockpuppet account and grants it `rwd` -> full moderator takeover. | Enforce `requestedPerms ⊆ callerPerms` or require owner/full `rwd` privilege. |
| Standalone ABAC with default-permit or untested XPath/JSON-path `DENY` rules | Upstream API renames a JSON field -> `DENY` rule silently stops matching -> unauthorized access fails open while stale unit tests stay green. | Default-deny + deny-overrides; layer ABAC over RBAC; run automated negative tests against real schemas. |
| Mint child HATEOAS capability URIs with hardcoded `rwd` | Read-only caller fetches parent resource and receives `rwd` link to child messages -> privilege escalation. | Derive every minted child capability strictly as a subset of caller's active `perms`. |
| Redirect from `#fragment` Web-Key page without `#` on `Location` | Browser copies `#<capability-token>` onto external redirect target -> third party steals capability. | Always append explicit `#` to external redirect `Location` headers. |
| Unlinked capability URI + session cookie without CSRF protection | Attacker triggers victim's browser to POST to attacker's valid capability URI; victim's cookie attributes the forged action to victim. | Bind `capability.username == subject` and mint shared capabilities via an explicit `/capabilities` exchange endpoint. |
| Ignore unrecognized macaroon caveats or trust caveat claims | Attacker appends unknown/forged caveat or bypasses newly introduced caveat type on older service replica. | Fail closed on any unsatisfied or unregistered caveat; enforce monotonic restriction only. |
| Incomplete mediation across alternate path or context-losing shared `Utility` | Employee blocked from Tax ID column prints replacement PDF tax form containing Tax ID; low-priv caller invokes `Deputy -> Utility` which runs `doDangerous()`. | Enforce High-compliance single chokepoint guard across all paths; propagate caller trust context and shield internal utilities. |
| Static-only SoD, single rogue security officer, or serial human checklists | Promoted user approves own earlier request; rogue admin mints 2 manager accounts (Clark-Wilson Rule 9); 5 human checkers all assume others checked (Minot–Barksdale). | Enforce dynamic SoD (`approver != creator`), split admin provisioning (2-admin dual control), mandatory consecutive leave, and automated Auth–Environment–Intent gates. |
| Unmediated cross-boundary feedback, mutable path MAC, or shared tenant namespace | Feedback loop cancels isolation (OTP-XOR); symlink/rename bypasses path-only AppArmor rule; `"already exists"` error leaks cross-tenant secret resource names (polyinstantiation). | Re-verify composed seams without unmediated feedback; use label/SID MAC (SELinux/seccomp); isolate per-tenant namespaces with uniform responses. |
