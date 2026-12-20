# Account Lifecycles, Biometrics, Recovery & Human-Factors Ceremonies

Concrete rules for non-1:1 account models, immutable identity keys, symmetric attribute edits, atomic termination, biometric limits, recovery hardening, security ceremonies, anti-scamicry, and config UX.

---

## 1. Account Models, Surrogate Keys & Data-Linkage Integrity

- **Account != Identity (Non-1:1 Principal Models):** Never assume `1 login == 1 human`. Model explicit multi-principal relationships — **Several** (unilateral peers), **Shared** (all view, subset acts), **Subordinate** (guardian/manager supervision), and **Nominee** (incapacity/delegation) — with clean **member-departure** workflows so users never share raw passwords. Defend against multi-account **Sybil / sockpuppet** social-proof fabrication.
- **Surrogate Keys, Names & National ID Bans:**
  - Key every account on an immutable internal surrogate **`UUID` PK** (`AccountId`) — **NEVER** human names, recyclable emails, or national IDs/SSNs. Note RFC 9562 **`UUIDv7`** (`uuidv7()`) leaks ~ms-precision creation timestamps — never expose raw UUIDv7s externally when creation timing/volume is sensitive, and never use UUIDv7 as a secret capability token.
  - Store human names as a single opaque Unicode `TEXT` (`full_name`) + optional `preferred_greeting` (no mandatory first/last split, ASCII-only regex, or "real name" policing).
  - **NEVER** use SSNs/national IDs as PKs, handles, or authenticators (~1/3 typo collision with no check digit, reissuable post-fraud, statistically predictable from DOB/birthplace, public in death registries). Make Zooko's Triangle (*Decentralized / Secure / Human-Meaningful*) trade-offs explicit.
- **Data-Linkage Provenance & Sticky Overrides:** Store per-field provenance (`source_id`, `observed_at`) and **sticky user-verified override tombstones** so recurring third-party batch ingests cannot silently revert corrected user records.

---

## 2. Attribute Mutability, Atomic Termination, AuthN & Biometrics

- **Every Human Attribute Is Mutable:** Name, phone, email, address, DOB, national ID, and **even biometrics** (aging, injury, medical treatment) change.
- **Symmetric Attribute-Change Auth (Anti-Chained-Takeover):**
  - Adding or modifying *any* auth- or recovery-capable attribute MUST require authentication **at least as strong as the privilege that attribute grants** (never allow weak support/billing checks to add a recovery email or payment card).
  - Notify **both old and new** channels immediately.
  - Activate an elevated risk-scoring window (**~30 days**) and consider activation delays for high-risk payouts or recovery channels.
- **Atomic Full Termination (Changing `<user-password>` Is NOT Termination):**
  - Execute an ACID transaction + outbox/pub-sub fanout (`account:terminated:{id}`) revoking **all** sessions, refresh/API tokens, **live SSE/WebSocket streams**, forwarding rules, scheduled jobs/webhooks, and **all recovery paths** within a bounded global SLA.
  - Pair user-initiated deletion with a short authenticated grace guard against rogue wipes, followed by complete cross-table/payment/backup `Destroy`, explicit owned-object disposition, and **permanent reservation (never recycling)** of terminated handles/namespaces.
- **Brute-Force, Factor Independence & Enumeration:**
  - Separate **online** brute-force defense (clamped progressive backoff `(f - 3) * 10s` or `(f - 5)^2 s` scoped per account/IP/subnet; avoid permanent lockout DoS; surface delay transparently so users don't think they forgot their password) from **offline** defense (unique per-account salt + Argon2id).
  - Never ship static or MAC-derived factory credentials; disable legacy auth downgrade; never delegate admin auth to consumer social IdPs; require **2-admin dual control + broadcast alert** for privileged admin provisioning.
  - **True Factor Independence:** Two knowledge checks != MFA; a phone synced to a compromised desktop or SMS forwarded via VoIP collapses independence. Remember **20%–50%** of legitimate users routinely clear cookies — never silently lock them out via hidden KBA fallback.
  - **Domain-Scoped Enumeration Policy:** Constant-time dummy KDF + uniform responses across login/signup/recovery are mandatory on privacy-sensitive services.
- **Biometrics Limits (Local Unlocker ONLY):**
  - **1:1 vs. 1:N Birthday Collapse:** Never repurpose 1:1 biometric verification for 1:N identification — at FAR=$10^{-6}$, birthday false-match exceeds **50% at just 1,609 records**.
  - Biometrics are non-revocable, suffer demographic failure-to-enroll ("goats" forcing fallback downgrade attacks), and leak via match-score hill-climbing.
  - **Rules:** Treat biometrics strictly as **local on-device unlockers** for origin-bound **FIDO2/WebAuthn Passkeys** — **NEVER** transmit raw biometric templates over the network, **NEVER** expose match similarity scores, and enforce equal assurance on fallback paths.

---

## 3. Account Recovery Rules (Harder Than Primary Auth)

1. **Recover the account, NEVER the password:** Zero reversible/plaintext password storage.
2. **High-entropy single-use reset tokens:** **128–1024 bits** CSPRNG, stored strictly as **SHA-256 hash**, TTL-bounded, single-use, verified against an **active non-bounced** reset request (never emailed temporary plaintext passwords or `MD5(ts||rand)` tokens); omit username from reset emails when `username != email`.
3. **Time & Shedding Controls:** Apply post-login recovery cooldowns, broadcast abort alerts across **all** registered channels, expire stale recovery options, and consider **post-recovery data shedding** (purging saved cards/addresses).
4. **Ban KBA (NIST SP 800-63B-4):** ~20% forgotten in 3 months, ~25% guessable by close contacts, broken by social media & data brokers (and last-4 card digits are public). Audit every recovery flow against **6 attacker personas**: spouse/ex, friend/coworker, social-network contact, current-account scraper, linked-account attacker (chained/interlocked auth), and data-broker criminal.

---

## 4. Human-Factors Security Ceremonies, Anti-Scamicry & Config UX

- **Treat Humans as First-Class Protocol Nodes (Ceremony Swim Lanes):**
  1. **Nothing is out of band:** Model emails, SMS, helpdesk, admin CLI, browser chrome, and physical handoffs in-band via swim lanes — unmodeled channels are attacker-controlled.
  2. **Design for real human cognition:** Account for absent-indicator blindness (missing TLS locks go unnoticed), System 1 vs. System 2, default-anchoring (**secure defaults** mandatory), routine cued tasks erring at **~1 in $10^5$** while rare high-stress ceremonies (e.g., master-key gen) exceed **50% error odds** (automate/rehearse on dedicated audited hardware), and transparent crypto UX (hide key plumbing behind safe defaults; **never set `autocomplete="off"`**, which blocks origin-bound password managers).
  3. **Habituation & Compliance Budget:** A 5-second prompt/alert 30x/day costs ~16 hrs/yr -> ignoring noisy warnings or SRE alerts is economically rational. Slash false positives ruthlessly (~2x/yr rare alerts -> ~95% safe compliance) and provide immediate, unambiguous feedback.
- **Six Ceremony Analysis Heuristics:**
  1. *Missing Information* -> display decision inputs early and adjacent to the action.
  2. *Distracting Information* -> hide/de-emphasize spoofable lookalikes (display names/avatars) beside verified claims.
  3. *Underspecified Trust Bootstraps* -> specify root CA/IdP trust explicitly.
  4. *Fuzzy Comparison* -> humans miss interior swaps in long hex fingerprints; automate via WebAuthn/OIDC/mTLS or use short chunked SAS wordlists / 4–5 char groups.
  5. *Cognitive/Behavioral Walk* -> trace real user mental models and error paths step by step.
  6. *Social-Engineering Triggers* -> audit exposure to *Distraction, Social Compliance, Herd, Dishonesty, Kindness, Need & Greed, and Time/Urgency*.
- **Conditioned-Safe Ceremonies (CSCs), Anti-Scamicry & Warnings:**
  - **CSCs:** Condition *only safe rules* + >=1 *immunizing rule* (e.g., origin-bound Passkeys); never rely on voluntary unconditioned human steps.
  - **Anti-Scamicry & Path to Safety:** Send 100% of auth, recovery, and security emails from **exact first-party domains** (zero 3rd-party click-tracking redirectors), avoid artificial urgency ("act in 2h!"), and mirror every security notice inside the bookmarked authenticated dashboard.
  - **NEAT + SPRUCE Warnings & Forcing Functions:** Interrupt only when architecturally **N**ecessary; **E**xplain via **SPRUCE** (*Source, Process, Risk, Unique user knowledge, Choices, Evidence*); make **A**ctionable; **T**est in **both benign AND malicious** habituated scenarios. Gate destructive admin/ops actions behind a **Forcing Function** (typing exact target cluster/tenant slug + 500ms focus-steal guard, never reflexive `y`/`--yes`).
- **5W1H Configuration & Extrinsic Enforcement UX:** Expose dry-run **"Effective Permissions / View As"** previews and change diffs; enforce **extrinsic** policies (e.g., "block user") centrally across **all** channels (REST, SSE, WebSockets, background jobs); choose clean permission precedence early (precedence models are path-dependent and nearly impossible to migrate post-launch).
- **Accessible Security & Auth UX (UK Equality Act 2010 / EU EAA -> WCAG 2.2 AA):** Keep authentication, MFA, recovery, consent, and security warning flows compliant with **WCAG 2.2 AA** so users with visual, motor, or cognitive disabilities are never forced onto weaker fallback paths or locked out.

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack / Failure Trace | Sound Fix |
|---|---|---|
| Add recovery email/card via weak billing check | Attacker adds new card/email at support -> uses new attribute as auth on next provider -> chains across accounts to hijack primary email. | Require auth >= privilege of edited attribute + notify old & new channels + ~30-day elevated risk; never treat public info/last-4 as auth. |
| Terminate account via password change only, partial delete, or recycled handle | Offboarded user keeps live JWTs/refresh/SSE/jobs or resets via unrevoked recovery; partial delete leaves real names in payment tables; recycled handle leaks 3rd-party accounts. | Atomic termination revoking tokens, SSE (`account:terminated`), recovery & jobs + short grace guard + full cross-table/backup `Destroy` + permanent handle reservation. |
| Rely on KBA, synced SMS/VoIP, or silent cookie-based KBA fallback | Close contact/data broker guesses KBA (~25%); desktop compromise reads synced SMS/VoIP; 20%–50% cookie-clearing users lock themselves out. | Ban KBA (NIST 800-63B-4); verify true factor independence; use Passkeys/WebAuthn + 128b+ single-use hashed email tokens + cooldown & abort broadcasts. |
| Route auth/reset emails via 3rd-party click trackers with urgent deadlines | Scamicry trains users to click opaque domains under time pressure -> phishing steals `<user-password>` effortlessly. | Exact first-party domains on all security emails; zero artificial urgency; mirror alerts in bookmarked Path to Safety; adopt origin-bound Passkeys. |
| Transmit raw biometrics, expose match scores, or run 1:N biometric auth | Leaked template is permanently unrevocable; score hill-climbing reconstructs biometric; 1:N hits >50% birthday collisions at 1,609 records (FAR=$10^{-6}$). | Keep biometrics local on-device unlocking FIDO2/WebAuthn keys; never expose similarity scores; enforce equal-assurance fallbacks. |
| 30+ noisy alerts/day or unpreviewed RBAC / REST-only user blocks | Compliance budget collapses -> operators reflexively click past real breaches; REST block leaves live SSE stream open. | Slash alert FP rate; NEAT+SPRUCE + typed-slug forcing functions; centralize extrinsic AuthZ across REST+SSE; ship dry-run effective-permissions previews. |
| Blindly upsert 3rd-party batch feeds or use `<national-id>` as PK | Typo hits valid person (~1/3 odds); fraud reissuance breaks FKs; batch feed silently reverts verified user corrections. | Immutable UUID PKs; opaque Unicode `full_name`; per-field provenance + sticky override tombstones; never store gov ID scans without legal compulsion. |
