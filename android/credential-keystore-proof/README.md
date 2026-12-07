# A14 credential encryption proof (Android Keystore boundary slice)

Status: implemented narrow proof slice; offline JVM verification and SDK compile passed locally on
2026-12-07. Device-backed Android Keystore runtime, durable storage, backup rules, migration, and UI
remain unrun. This module is not production host code and does not qualify `A14` or `A19`.

## Purpose

`A14` requires provider credentials to be encrypted natively with Android Keystore AES/GCM keys,
bound to their record, with no plaintext fallback and no silent re-key when a Keystore key becomes
unavailable or invalidated. The already accepted host-independent routing proof
(`android/translation-routing-proof/`) covers provider selection only and was treated as read-only.
This module adds the missing crypto boundary before any app storage or Settings/UI choice:

- a non-exportable native-key adapter (`AndroidKeystoreCredentialKeyResolver`);
- a host-independent cipher boundary (`CredentialCipher`) that seals and opens bounded, versioned
  envelopes with authenticated provider/account/purpose binding.

It uses only public JCA and Android SDK APIs (`javax.crypto`, `java.security`,
`android.security.keystore`). No dependency, security framework, Gradle project, or network access
is added.

## Design

### Envelope (version 1)

| Offset | Size | Field |
| --- | --- | --- |
| 0 | 1 | format version = `1` |
| 1 | 1 | nonce length = `12` |
| 2 | 4 | ciphertext+tag length, big-endian unsigned int32 |
| 6 | 12 | provider-generated GCM nonce |
| 18 | N | ciphertext followed by the 16-byte GCM tag |

Caps: plaintext `1..2048` bytes, ciphertext+tag `17..2064` bytes, envelope `35..2082` bytes. All
caps are proof values, not a frozen product format.

Parsing is strict and happens before any key lookup: unknown version, wrong nonce length, a
ciphertext shorter than tag+1, or a declared length that does not exactly match the input (with no
trailing bytes) fail closed. Accessors return defensive copies; parsed data is copied out of the
caller's array.

### Binding / associated data

AAD is `"leaf.credential.aad.v1"` followed by three length-prefixed fields:

```
uint16 len | providerId (ASCII, [a-z][a-z0-9-]{0,31})
uint16 len | accountId  (valid UTF-8, 1..128 bytes, no ISO control characters)
uint16 len | purpose    (fixed ASCII token)
```

Length prefixes prevent concatenation ambiguity (provider `ab` + account `c` cannot collide with
provider `a` + account `bc`). Account identifiers must be well-formed UTF-8 (unpaired surrogates are
rejected, so two distinct Java strings cannot be encoded identically); they are not trimmed,
case-folded, or Unicode-normalized. Purposes are a fixed enum (`api-key`, `api-secret`,
`application-id`, `access-key-id`, `account-region`), not caller-supplied strings.

### Nonce and key rules

- `CredentialCipher.seal(...)` and `CredentialCipher.sealInitialRecord(...)` call
  `Cipher.init(ENCRYPT_MODE, key)` with no IV and read the provider-generated nonce. There is no
  API to supply or reuse a nonce; a missing or non-12-byte nonce returns `NONCE_INVALID`.
- Sealing performs a best-effort check on `Cipher.getParameters()` (`GCMParameterSpec.getTLen()`)
  when exposed by the provider and strictly requires exact `plaintext.length + 16` ciphertext+tag
  output (128-bit GCM tag). Opening requires a 128-bit `GCMParameterSpec` and exact plaintext
  length matching `ciphertext.length - 16`.
- The Android adapter generates AES-256 keys with `KeyGenParameterSpec`:
  `PURPOSE_ENCRYPT | PURPOSE_DECRYPT`, `BLOCK_MODE_GCM`, `ENCRYPTION_PADDING_NONE`,
  `setKeySize(256)`, `setRandomizedEncryptionRequired(true)`, no user-authentication or
  unlocked-device requirement. Android Keystore keys are opaque, non-exportable native keys; the
  adapter never calls `getEncoded()` and never copies key bytes.
- `resolveExisting(...)` never generates, rotates, deletes, or replaces a key. Missing ->
  `ABSENT`; unusable entry -> `INVALIDATED`; locked/throwing provider -> `UNAVAILABLE`. Both
  `CredentialCipher.open(...)` and default `CredentialCipher.seal(...)` (used for updates and
  additional rows) call only `resolveExisting(...)` and never trigger key generation.
- One-time initial key provisioning is strictly isolated to
  `CredentialCipher.sealInitialRecord(..., CredentialProvisioningGate)` ->
  `ensureKeyIfAbsent(...)`. The gate is fail-closed: only `ALLOW_NO_PRIOR_ENVELOPES` permits
  calling `ensureKeyIfAbsent(...)`; `DENY_PRIOR_ENVELOPES_EXIST`, `DENY_STORE_UNAVAILABLE`,
  `null`, or any thrown runtime exception returns `KEY_PROVISIONING_DENIED` without touching the
  key resolver. Even when authorized, an existing invalidated key is reported as `KEY_INVALIDATED`
  and never replaced.
- `SerializedAliasKeyResolver` serializes `containsAlias` + `generateKey` + `loadExistingKey` per
  alias across all resolver instances within one JVM/Android process, preventing concurrent
  same-alias first setup from overwriting a newly generated native key.

### Outcomes

| Code | Meaning | Expected caller response |
| --- | --- | --- |
| `EMPTY_PLAINTEXT`, `PLAINTEXT_TOO_LARGE` | input rejected before gate/key access | fix input |
| `UNSUPPORTED_ENVELOPE_VERSION` | future/unknown format | do not decrypt; surface version issue |
| `MALFORMED_ENVELOPE`, `ENVELOPE_TOO_LARGE` | structural rejection before key access | treat record as unreadable; never fall back |
| `KEY_ABSENT` | no key for an existing-key `open` or default `seal`/update | reconnect/reconfigure; never auto-create a key over prior envelopes |
| `KEY_PROVISIONING_DENIED` | explicit initial provisioning lacked durable-store confirmation of zero prior envelopes | refuse re-key; surface reconnect/reset or retry store check |
| `KEY_INVALIDATED` | provider rejected the key (e.g. permanently invalidated) | explicit user-driven reset/reconnect |
| `KEY_UNAVAILABLE` | keystore locked/temporarily unavailable/threw | retry later; keep record |
| `NONCE_INVALID` | provider did not honor 12-byte nonce | fail closed |
| `AUTHENTICATION_FAILED` | binding, key, or ciphertext does not verify | treat as tamper/mismatch; no detail is exposed |
| `CRYPTO_UNAVAILABLE` | required algorithm/provider operation or tag-length check failed | fail closed |

`AUTHENTICATION_FAILED` deliberately conflates wrong account/provider/purpose, wrong key, and
tampering.

### Privacy properties enforced here

- Expected failures return fixed enum codes with constant messages; exception objects, messages,
  and causes are never attached or propagated by the cipher boundary.
- Unexpected runtime exceptions from a key resolver are normalized to `KEY_UNAVAILABLE`; their text
  is discarded (covered by a sentinel test).
- Results render only `success` or the failure enum name. Plaintext, ciphertext, nonce, AAD, keys,
  and identifiers are not rendered.
- The cipher encrypts a private plaintext copy and zeroes it in `finally`; `CredentialOpenResult`
  offers `wipe()`, after which plaintext access fails closed. These are best-effort JVM/Android
  array wipes, not a guarantee against heap copies or provider-internal buffers.
- No logging is performed anywhere in the module.

## Files

Host-independent core (`src/main/java/`, zero `android.*` imports):

- `CredentialFailureCode.java` — fixed codes and constant messages.
- `CredentialPurpose.java` — fixed value-slot tokens.
- `CredentialBinding.java` — validated provider/account/purpose binding.
- `CredentialAad.java` — canonical length-prefixed associated data.
- `CredentialEnvelope.java` — bounded v1 encode/parse with defensive copies.
- `CredentialKeyResolver.java` — native key-source contract (existing-key-only vs explicit one-time provisioning).
- `CredentialProvisioningGate.java` — fail-closed durable-store authorization gate for initial provisioning.
- `SerializedAliasKeyResolver.java` — process-local per-alias serialization coordinator and narrow JVM test seam.
- `CredentialKeyLookup.java` — available/absent/invalidated/unavailable result.
- `CredentialSealResult.java`, `CredentialOpenResult.java` — failure-code results, wipe, copies.
- `CredentialCipher.java` — AES-256-GCM existing-key seal/open and gated initial-provisioning coordinator.

Thin Android adapter (`src-android/`):

- `org/leafreader/credential/keystore/AndroidKeystoreCredentialKeyResolver.java` — Android
  Keystore key generation/read delegating per-alias serialization to `SerializedAliasKeyResolver`.

Offline JVM tests (`test/`):

- `org/leafreader/credential/crypto/CredentialCipherProofTest.java` — 14 test groups using
  **test-only software keys** (`SecretKeySpec`) and a test-only in-memory keystore seam,
  explicitly not Android Keystore. No device, emulator, adb, network, or real credential; all
  identifiers are synthetic.

Build scripts (`scripts/`):

- `test.ps1` — compile core+tests with `--release 17 -Xlint:all -Werror`, run the test main.
- `compile-android-adapter.ps1` — compile core, then the adapter against `android.jar`.

## Exact commands and observed results

Environment used: JDK **Temurin 21.0.13.1+2** at
`$env:LOCALAPPDATA\LeafAndroidSpike\jdk-21.0.13.1+2`; Android SDK platform 36
`android.jar` at
`$env:LOCALAPPDATA\LeafAndroidSpike\sdk\platforms\android-36\android.jar`. The scripts
fall back to these locations when `JAVA_HOME` is unset; both accept explicit overrides.

From `android/credential-keystore-proof`:

```powershell
.\scripts\test.ps1
```

Observed:

```
PASS bindingValidation
PASS aadCanonicalization
PASS sealOpenRoundTrip
PASS freshNoncePerSeal
PASS bindingMismatchRejected
PASS tamperRejected
PASS envelopeBounds
PASS envelopeParseStrictness
PASS openNeverCreatesOrRotatesKey
PASS existingKeyAbsentSealAndUpdateRejected
PASS explicitFirstCreateProvisioning
PASS concurrentSameAliasEnsureSerialized
PASS tagLengthAndFailurePrivacy
PASS defensiveCopiesAndWipe
CredentialCipherProofTest: 14 passed, 0 failed
```

```powershell
.\scripts\compile-android-adapter.ps1
```

Observed:

```
Compiled 12 core files and 1 Android adapter file(s) against the Android SDK
```

Compilation artifacts go only to the git-ignored `out/` directory. No user credential, real book,
or app data path is read or written; no APK is built or installed, and no `adb` command is run.

## Coverage notes

The JVM tests exercise: strict binding validation including malformed UTF-16 and byte bounds;
canonical AAD including concatenation ambiguity; round trip; a distinct nonce per seal; rejection of
provider/account/purpose swaps; tampering of version, nonce, ciphertext, and tag; truncation and
trailing bytes; declared-length mismatches and unsigned oversized lengths; empty and oversized
plaintext rejected before gate or key access; the 2048-byte boundary; parse-before-key-lookup;
decrypt and default seal/update never creating or replacing a key; explicit first-create
provisioning requiring `ALLOW_NO_PRIOR_ENVELOPES` and failing closed on prior envelopes, store
unavailability, `null`, or throwing gates; per-alias concurrency serialization across two distinct
resolver instances proving single key generation and cross-open compatibility; absent/invalidated/
unavailable statuses; normalizing resolver, gate, and operations exceptions without leaking their
messages; exact 128-bit GCM tag overhead and fixed failure messages; failed results having no
plaintext/envelope; defensive copies; and `wipe()`.

## Explicit scope gaps and remaining work

This proof does **not** establish or implement:

1. **Device-backed Keystore runtime.** Key generation, non-exportability assertions,
   `KeyPermanentlyInvalidatedException`/`UnrecoverableKeyException` behavior, locked-keystore and
   reboot behavior, OEM/API differences (Android 12–16), and StrongBox are unrun. Only API
   compatibility against `android.jar` is shown.
2. **Backup exclusion.** `dataExtractionRules`/`fullBackupContent`, database/file backup
   exclusions, device-to-device transfer, and restore-on-new-keystore behavior belong to `A19` and
   are untouched here. This module writes no storage at all.
3. **Durable credential transactions and multi-process ownership.** No SQLite/Room schema, atomic
   save/clear, record invalidation, crash consistency, or cross-process locking exists here.
   `SerializedAliasKeyResolver` serializes lookup+initialization+generation only **within one
   JVM/Android process**; it does not coordinate across separate OS processes sharing an alias.
   Likewise, `CredentialProvisioningGate` models the fail-closed check, but production storage
   must enforce single-process ownership (or an OS/database transaction lock) atomically across
   "confirm zero prior envelopes", "provision + seal initial record", and "persist envelope".
4. **Production key migration/reset.** No alias versioning, per-account/per-provider aliases,
   rotation, key deletion, or user-confirmed reset flow. All records share whatever alias the
   caller passes. No migration from any earlier scheme.
5. **Android UI and app wiring.** No Settings/Reader forms, write-only field handling, clipboard,
   lifecycle, or session checks. No `A16`/`A17` work.
6. **Provider transport.** No HTTP, provider adapters, conformance fixtures, or live accounts
   (`A15`); the accepted routing module remains unchanged and unused at runtime here.
7. **Storage of non-secret account metadata.** Whether provider ID, account label, region, and
   envelope go in one row or separate rows, and how account identity is assigned, is undecided.
8. **Production caps and format freeze.** The 2048-byte plaintext bound and envelope layout are
   proof values. Any future credential or multi-field record needs an explicit format decision;
   version 2 parsing does not exist.
9. **Hard memory guarantees.** Array zeroing cannot remove copies made by the JCA provider, GC,
   core dumps, or crash reporters. Crash-dump/log-scrubbing verification is unrun.
10. **Threat modeling beyond this boundary.** Root/compromised-device attackers, screen-lock
    credential binding, and Keystore hardware attestation are out of scope.

## Independent review asks

- Confirm the envelope parse order and length checks fail closed and cannot be reached with an
  inconsistent declared length.
- Confirm AAD encoding is unambiguous for all accepted identifiers and that account identity rules
  (no normalization, strict UTF-8) match product expectations.
- Confirm neither `open` nor default `seal`/update can create/replace a key, that explicit initial
  provisioning (`sealInitialRecord`) fails closed without `ALLOW_NO_PRIOR_ENVELOPES`, and that
  same-alias lookup+generation is serialized across resolver instances in one process.
- Confirm no failure path carries plaintext, ciphertext, key material, AAD, or resolver exception
  text into results, logs, or `toString()`.
- Confirm the Android adapter uses only public Keystore APIs and does not delete, migrate, or export
  keys.
