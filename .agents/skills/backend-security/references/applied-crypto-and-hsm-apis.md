# Applied Cryptography, KMS/HSM APIs, Asymmetric & Post-Quantum

Concrete cryptographic modeling invariants, CSPRNG/rejection sampling, KMS/HSM/PKCS#11 API hardening, symmetric/hash/MAC/AEAD/MRAE rules, RSA/DH/ECC hardening, and hybrid PQC migration.

---

## 1. Cryptographic Modeling, Security Floors & CSPRNG Hygiene

- **Kerckhoffs (All 6 Principles), Explicit Models & Zero Negotiation:**
  - Rely solely on key secrecy (zero custom ciphers/PRNGs/AEAD modes; never patch OS/library PRNGs; obscurity adds value ONLY paired with active probe detection + response; crypto must be easy to use without mental strain).
  - **Eliminate cipher/algorithm negotiation:** Pin one opinionated vetted suite per key/endpoint + versioned `kid`/suite IDs backed by an **automated CI crypto upgrade/key-rotation test suite**.
  - State **Attack Model** (`COA < KPA < CPA < CCA` + **Gray-Box** timing/cache/power/fault/1-bit validity oracles) and **Security Goal** (`IND-CCA <=> NM-CCA => NM-CPA => IND-CPA`; `IND-CPA` does NOT prevent bit-flipping malleability, and public-key encryption's default model is `CPA`). **No AuthN = no Confidentiality** (MITM defeats unauthenticated encryption); in crypto semantics **"trusted" means *capable of betraying you*** — minimize trusted intermediaries.
- **Full Attack Cost & Security Floors:**
  - Factor **parallelism**, **memory hierarchy** (register ~1 cycle vs. L3 ~20 vs. DRAM >=100), **precomputation/TMTO**, and **multi-target speedup** (`2^n / M` across `M` targets).
  - **Minimum floor:** **128-bit** symmetric security; **256-bit** recommended for long-lived data & post-quantum (Grover) resilience (>256-bit symmetric adds zero practical benefit). Ban 64/80-bit keys and 512/1024-bit asymmetric support.
  - **Provable-security caveat:** Proofs are relative reductions to one model — proofs can have flaws or be bypassed entirely by side channels and misconfiguration knobs.
- **CSPRNG & Entropy Discipline:**
  - Use OS CSPRNG exclusively (`SecureRandom()` / Linux `getrandom(2)` or `/dev/urandom` / Windows `BCryptGenRandom`). **Avoid `/dev/random` and Linux JVM `SecureRandom.getInstanceStrong()`** (entropy-depletion estimator causes self-inflicted DoS). Load-test CSPRNG throughput against starvation.
  - **Ban non-crypto PRNGs** (`java.util.Random`, `libc rand`, `mt_rand`, Python `random`, Mersenne Twister — linear recurrences allow full state recovery after ~624 outputs). **Statistical suites (NIST STS, Diehard, TestU01) CANNOT prove cryptographic security.**
  - **Boot-time & VM-clone guard:** Guarantee OS boot entropy is initialized (`getrandom`) before generating long-term keys; erase seed files after consumption and never clone pre-seeded VM/container RNG state (identical seeds produce duplicate keys or RSA moduli sharing prime `p`, factored globally via `GCD(n1, n2)`). Check `CF == 1` on hardware `RDRAND`/`RDSEED` and mix with OS entropy.
  - **Unbiased bounded sampling:** Never use raw random bytes `% N` for non-power-of-two `N`. Use `SecureRandom.nextInt(bound)` or rejection sampling with **strict `<`** (`val < limit`, NEVER `<=` — off-by-one biases `0` and collapses entropy).

---

## 2. KMS, HSM & PKCS#11 Cryptographic API Hardening

Individually "safe" crypto API commands compose into full key extraction at machine speed via featuritis, backward compatibility, and non-atomic wrappers:
1. **Strict Immutable Key-Usage Typing & Command Pruning:** Bind every KMS/HSM/PKCS#11 key to one immutable purpose (`ENCRYPT_DECRYPT`, `SIGN_VERIFY`, `MAC`, or `KEY_WRAP`; `extractable=false` for roots); forbid arbitrary `<key-A>` wrapping `<key-B>`; disable every unused legacy command. **FIPS 140-3 hardware badges NEVER validate host/crypto API logic.**
2. **Ban XOR Key Combining & XOR Identifier Binding:** Combining shares via XOR lets an attacker supply the same wrapped share twice (`<k> XOR <k> = <zero-key>`); binding secrets via XOR (`<pin> XOR <pan>`) creates format-error oracles -> use **HKDF/HMAC** (with unique-share validation) to combine shares and **AEAD AAD** to bind identifiers.
3. **Ban Split Key-Half Wrapping & Unsalted Zero-Block KCVs:** Unlinked multi-part keys + deterministic zero-block key check values + unthrottled keygen enable meet-in-the-middle + half-swap recovery -> use atomic >=128/256-bit keys wrapped strictly under **AES-KWP (RFC 5649)** / AEAD, and salt/HMAC check values or throttle keygen.
4. **Ban Caller-Tunable Crypto Params & Variable-Length Prefix+Secret Framing:** Caller-supplied transform tables enable differential protocol oracles extracting secrets in dozens of queries; concatenating variable attacker input ahead of a raw key in ECB/CBC enables $256 \times \text{bytes}$ block-alignment key extraction -> fix/authenticate all parameters inside the trust boundary and use dedicated authenticated key-wrap only.
5. **Threshold `(k, n)` Sharing & Key Escrow Ban:** Use Shamir/Blakley `(k, n)` sharing with **succession-safe separation** (promotion/deputy succession never merges shares) + **Proactive Security** periodic share refresh against slow mobile adversaries. **NEVER build 3-party key escrow / backdoors or escrow signing keys** (breaks 2-party protocol invariants, creates centralized honeypots, and destroys legal non-repudiation).
6. **Key Wrapping vs. On-the-Fly Password Keys & Ingress Encryption:** Never derive bulk encryption keys directly from user passwords without a wrapped DEK. Remember encryption hides plaintext, **NOT traffic metadata** (timing, frequency, ciphertext length — pad where length leaks matter). Encrypt ultra-sensitive inputs at frontend ingress with the backend vault's **public key** (hybrid ECIES/OAEP+AEAD) so intermediate services never hold the private key.

---

## 3. Symmetric Ciphers, Hashes, MACs & AEAD / MRAE Invariants

- **Block/Stream Ciphers & Side Channels:**
  - Use **128-bit block ciphers** (`AES-128`/`AES-256`) or ARX counter stream ciphers (**`ChaCha20`** / `Salsa20`). Ban `DES`, `3DES` (112-bit MitM + 64-bit Sweet32 collisions), and **`RC4`** (severe keystream biases).
  - **Table-based software AES = cache-timing leak:** Verify production hosts/containers expose hardware **AES-NI** (`AESENC` + `CLMUL` for GCM; ~10x faster and constant-time) — otherwise prefer **`ChaCha20-Poly1305`** (naturally constant-time in software, ideal for mobile ARM). Never micro-optimize crypto code (e.g., XOR-swap `x ^= y` zeroing state when `i == j`).
- **Cryptographic Hashes & Iterated-Hash Traps:**
  - **Ban MD5 and SHA-1** (practical collisions). Use **`SHA-256`**, **`SHA-512`**, **`SHA-3` / `SHAKE128`/`256`** (FIPS 202), or **`BLAKE2b`/`BLAKE2s`** (RFC 7693, immune to length extension, faster than SHA-2/3). Never use CRCs, non-crypto hashes, or **process-randomized `hashCode()` / `string.GetHashCode()`** for security, integrity, sharding, or persistence keys.
  - **Merkle–Damgård length-extension:** Raw `SHA-256`/`SHA-512` allow computing `Hash(M || pad || M_ext)` from `Hash(M)` without knowing `M`.
  - **Proof-of-storage ordering invariant:** `Hash(File || Challenge)` is broken on **ALL** iterated hashes (SHA-2, SHA-3, AND BLAKE2 — server saves intermediate chaining state and deletes `File`). Always put the random challenge first: **`Hash(Challenge || File)`**.
- **MACs, Non-Repudiation Limit & RAM-Dump Resilience:**
  - **PRF > MAC:** Prefer `HMAC-SHA-256/512`, `CMAC-AES` (RFC 4493 with `L = E(K, 0^128)` subkeys), `KMAC`, keyed `BLAKE2`, or `SipHash-2-4`/`4-8` (for `HashDoS` & short inputs <128B). Use fixed 256-bit HMAC keys (`<= blockSize`). Compare exclusively via **`MessageDigest.isEqual(a, b)`** — **NEVER use `Thread.sleep`** for timing defense.
  - **MAC != Non-Repudiation:** Symmetric MACs protect wire integrity between trusted peers, **NOT disputes between peers** -> require per-principal **asymmetric signatures** (`Ed25519`) for non-repudiation.
  - **Ban broken DIY MACs:** Never use `Hash(K || M)`, `Hash(M || K)`, or raw `CBC-MAC` on variable-length messages (`M1 || (M2 ^ T1)` forgery).
  - **`Poly1305` & Sponge-MAC caveats:** `Poly1305` requires a **strictly one-time key/nonce per message** (reuse breaks authenticity). Permutation-based MACs (keyed SHA-3, SipHash) use invertible permutations so a mid-hash RAM/core dump leaks the key — prefer non-invertible compression-function MACs (`HMAC-SHA-256`, keyed `BLAKE2`) when memory disclosure is in scope.
- **AEAD, Context-Bound AAD, Nonce Discipline & Tag Sizing:**
  - **AEAD or Encrypt-then-MAC (EtM)** with distinct keys (`K1 != K2`, covering IV + AAD) ONLY. For encrypted DB cells/records, always bind **`(table, column, row_id, kid)` as AAD** so attackers cannot splice another row's ciphertext. Ban AES-ECB, unauthenticated AES-CTR/CBC (PKCS#7 padding oracles decrypt in ~128 queries/byte), Encrypt-and-MAC, and MAC-then-Encrypt (exception: formally proven SIV). Suppress all decryption/padding error details (uniform `401`).
  - **Single-purpose key separation:** Never reuse one key across encryption and MAC/signing, or use an HKDF master key directly.
  - **NEVER release, parse, or forward decrypted plaintext before constant-time tag verification succeeds** (chunk huge files/streams into independently authenticated AEAD frames with monotonic chunk sequence numbers + final-chunk flag).
  - **AES-GCM hazards (NIST SP 800-38D):**
    1. *Nonce-reuse catastrophe:* Single `(key, nonce)` reuse destroys **both confidentiality (`P1 ^ P2`) AND authenticity (GHASH key `H` recovery -> universal forgery)**. Safe in TLS 1.3 (implicit sequence nonces); **unsafe** with random 64-bit nonces (birthday at `2^32`), UDP/DTLS retransmissions, file-edit reuse, or distributed `alg: "dir"` JWEs.
    2. *Tag truncation amplification:* **NEVER truncate AES-GCM tags below 128 bits** — an `n`-bit tag on a `2^m`-block message degrades forgery odds to `2^m / 2^n` (48-bit tag on 4GB = `1/2^20`).
  - **Preferred alternatives:** **`ChaCha20-Poly1305`** (RFC 8439, Java 12+), **`AES-CCM`** (128-bit `_CCM` tag; avoid 64-bit `_CCM_8` unless strictly rate-limited), **`OCB3`** (RFC 7253, single-pass), **NaCl `SecretBox` (`XSalsa20`/`XChaCha20-Poly1305`)** (192-bit random nonce), and **Misuse-Resistant AEAD (`AES-SIV` RFC 5297 / `AES-GCM-SIV` RFC 8452)** (nonce reuse leaks ONLY exact-plaintext equality with zero authenticity loss; pass fresh CSPRNG IV as final SIV AAD block; **NOT streamable** — two-pass requires chunking large payloads to avoid OOM).

---

## 4. Asymmetric Crypto (RSA, DH, ECC) & Post-Quantum Readiness

- **Parameter Sizing:** Never equate symmetric bit-security with RSA/DH key length.
  - **Preferred:** **`X25519`** (ECDH) + **`Ed25519`** (signatures) / `X448`+`Ed448` (~128-bit security at 256 bits, complete constant-time addition laws, ~150x faster signing and 8x smaller signatures than RSA-4096).
  - **Acceptable (FIPS/interop):** NIST `P-256`/`P-384` with **RFC 6979 deterministic ECDSA** + full Weierstrass curve/subgroup point validation.
  - **RSA (interop / sign-once verify-many only):** Ban `<=1024`-bit; `2048`-bit absolute minimum; `3072–4096`-bit for 128-bit security.
- **RSA Hardening:**
  - Signing is NOT "encrypting with the private key" (never use OAEP for signing).
  - **Ban textbook RSA** (multiplicatively malleable `y1*y2 = (x1*x2)^e`, trivial `0/1/n-1` forgery, blinding `(R^e M)^d / R = M^d`) and **`PKCS#1 v1.5` encryption** (padding oracle). Mandate **`RSA-OAEP-SHA256`** (hybrid DEK wrap only) and **`RSA-PSS-SHA256`**, with `e = 65537`.
  - **NEVER share an RSA modulus `n` across two key pairs `(n, e1, d1)` / `(n, e2, d2)`:** Any holder of `(e, d)` factors `n` in milliseconds via `ed - 1 = k*phi(n)` and recovers every peer's private key.
  - Require constant-time blinded libraries and CRT signature re-verification before output (defeats fault-injection `GCD(x - x', n) = p` on deterministic RSA-CRT).
- **Diffie–Hellman & ECC Defenses:**
  - **Key-agreement goals:** Mutual authentication (AKA), no key control (reject trivial `A = 1`/small-order shares), forward secrecy (ephemeral `(EC)DHE`), and KCI resistance. Ban anonymous DH (`ADH`/`AECDH`). Use **directional key confirmation** (`Hash(pubA || pubB, S)` vs. `Hash(pubB || pubA, S)`).
  - **ALWAYS pass raw DH/ECDH shared secrets through `HKDF`/KDF** — raw group elements have biased bit encodings.
  - **Safe DH primes:** Require RFC 7919 safe primes (`p` and `(p-1)/2` prime, >=2048–3072-bit); ban 512/1024-bit DH.
  - **ECDSA nonce-reuse & subliminal channel:** Reused/biased random `k` exposes private key `d = (k*s1 - h1)/r`, and signer-chosen random `k` lets a subverted signer smuggle covert bits in `r` -> mandate **Ed25519** or **deterministic ECDSA (RFC 6979)**.
  - **Recipient binding:** Always include sender, intended audience (`aud`), purpose/domain separator, and expiry inside signed payloads so a recipient cannot re-encrypt and replay your signature to a third party.
  - **Invalid-curve attack on ECDH:** Always use **ephemeral ECDHE** AND validate curve equation + subgroup order (or twist-secure `X25519`). For ECC encryption, use hybrid **ECIES** (ephemeral ECDH -> KDF -> AEAD).
- **Post-Quantum Migration (Shor vs. Grover):**
  - Shor breaks RSA/DH/ECC completely; Grover halves symmetric/hash bits (**256-bit symmetric/hashes keep >=128-bit PQ security**).
  - **Prioritize PQ Confidentiality (KEX / Encryption) over PQ Signatures** ("harvest now, decrypt later" vs. revocable signatures). Deploy **hybrid classical + NIST PQC** (`X25519 + ML-KEM-768` FIPS 203; later `ML-DSA` FIPS 204 / `SLH-DSA` FIPS 205) with `kid` crypto-agility.
- **Integrity Checksums vs. Cryptographic Hashes, Replication & E2E Encrypted Messaging:**
  - Split hardware bit-rot detection (**CRC32C**) from tamper-resistant integrity (**SHA-256 / SHA-3 / BLAKE3**); **NEVER** use MD5 for integrity verification. In distributed **anti-entropy / read-repair**, non-cryptographic hashes and MD5 detect *accidental divergence only*; adversarial/Byzantine (BFT) consensus and inter-node replication require collision-resistant digests (`SHA-256`/`SHA-3`), **TLS 1.3**, and MAC/public-key authentication (`<hmac-tag>`, `<public-key>`). Prefer high-level misuse-resistant libraries (e.g., **Tink AEAD + KMS**) over hand-wired low-level cipher calls.
  - On end-to-end encrypted broker/queue payloads, **disable producer/broker compression** (ciphertext is incompressible, and compressing mixed attacker+secret data pre-encryption creates a CRIME/BREACH length oracle) and derive PII partition keys via **keyed hash / HMAC** (carrying encrypted original key in payload/header) to preserve partition affinity without leaking PII.

---

## 5. Failure Trace Reference

| Temptation / Bug | Exact Attack Trace | Sound Fix |
|---|---|---|
| Non-crypto PRNG (`Random`/`mt_rand`), VM-clone RNG seed, or `<=` rejection sampling | 624 MT outputs predict all tokens; shared RSA prime `p` factored via `GCD(n1, n2)`; `val <= limit` biases `0` & drops entropy. | OS CSPRNG (`SecureRandom()`/`getrandom`); erase/never clone RNG seeds; `nextInt(bound)` or strict `<` bound. |
| Software T-table AES without AES-NI, unauthenticated CBC, or <128b AES-GCM tag | Cache-timing leaks AES key; padding oracle decrypts CBC (~128 reqs/byte); 48-bit GCM tag on 4GB yields `2^28/2^48 = 1/2^20` forgery. | Require AES-NI (or `ChaCha20-Poly1305`); AEAD/EtM only with full 128-bit tags; uniform `401` on all decrypt/tag errors. |
| AES-GCM / stream-cipher nonce reuse (random 64b, DTLS, file edits, `alg: "dir"` at scale) | Single `(key, nonce)` collision exposes `P1 ^ P2` AND GHASH key `H` -> universal forgery. | TLS 1.3 implicit nonces, `ChaCha20-Poly1305`, `A128CBC-HS256` EtM, or MRAE (`AES-GCM-SIV`/`AES-SIV`, tag-verified before release). |
| DIY `Hash(K \|\| M)` / `CBC-MAC`, `Hash(File \|\| C)`, or sponge MAC on dumpable RAM | Length-extension / `M1 \|\| (M2 ^ T1)` forgery; server deletes `File` keeping hash state; core dump inverts SHA-3/SipHash permutation. | `HMAC-SHA-256`/`CMAC`/keyed `BLAKE2`; put challenge first `Hash(C \|\| File)`; non-invertible compression MACs if RAM leaks are in scope. |
| Textbook RSA / `PKCS#1 v1.5`, shared RSA `n`, unvalidated ECDH point, or random-`k` ECDSA | Blinding forges sig; `ed - 1` factors shared `n` recovering peer's `d2`; off-curve point leaks static `d_B`; reused `k` leaks `d`. | `Ed25519`/`X25519` (or RFC 6979 ECDSA + point validation; or >=2048/3072b `RSA-OAEP`/`PSS`, distinct `n`, CRT re-verify); KDF all DH secrets. |
| HSM XOR key combine, split key-half KCV, caller-tunable tables, or prefix+key ECB/CBC | `<k> XOR <k> = <zero-key>` exports keys; KCV MitM + half-swap forges key; table perturbation extracts secret in dozens of calls; prefix alignment extracts key in $256 \times \text{bytes}$. | Strict immutable single-purpose KMS/HSM keys + AES-KWP/AEAD; ban XOR combine/binding, unsalted KCV+split halves, caller-tunable params & unused legacy commands. |
| Build 3-party key escrow or escrow signing keys | Escrowing signing keys destroys non-repudiation & breaks 2-party protocol invariants while creating a central honeypot. | Never build crypto backdoors or escrow signing keys; use succession-safe `(k, n)` threshold sharing where recovery is genuinely required. |
