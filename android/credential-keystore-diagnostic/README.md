# A14 Android Keystore Runtime Diagnostic (Disposable)

Status: disposable debug-only Android runtime diagnostic APK for exercising the independently accepted `A14` credential crypto/Keystore boundary (`android/credential-keystore-proof`) on an Android 12+ emulator or test device. This module is **not** production app code and does not qualify `A14` or `A19`.

## Read-only reuse (zero copied crypto)

`app/build.gradle` mounts the exact accepted Java core (`src/main/java`) and Android Keystore adapter (`src-android`) from `android/credential-keystore-proof` directly as read-only Gradle `sourceSets`:

- Explicit Gradle property: `-PcredentialKeystoreProofDir=<path/to/android/credential-keystore-proof>`
- Environment variable fallback: `LEAF_CREDENTIAL_KEYSTORE_PROOF_DIR`
- Documented sibling fallback: `../credential-keystore-proof`

No crypto or Keystore adapter code is copied or reimplemented here, and the proof module is never modified.

## What the diagnostic verifies

Using only app-owned synthetic run-scoped aliases (`leaf.diag.a14.<16-hex>`) and fixed in-memory toy values (never logged, never persisted, never read from external input), tapping **Run Diagnostics** runs seven checks on a background thread and displays sanitized result lines:

1. **`unused_alias_default_seal_open`**: Default `CredentialCipher.seal(...)` and `open(...)` against an unused alias return `KEY_ABSENT`, `sealInitialRecord(...)` with `DENY_PRIOR_ENVELOPES_EXIST` returns `KEY_PROVISIONING_DENIED`, and the alias remains absent in `AndroidKeyStore` (no implicit key generation).
2. **`explicit_initial_provisioning`**: `sealInitialRecord(...)` with `ALLOW_NO_PRIOR_ENVELOPES` provisions the native key, seals the toy value, round-trips via `open(...)`, and verifies `wipe()` closes plaintext access.
3. **`existing_key_update_roundtrip`**: Default `seal(...)` updates under the existing key with a fresh provider-generated 12-byte GCM nonce and round-trips to the updated toy value.
4. **`mismatched_binding_rejected`**: Opening the sealed envelope with a mismatched account, purpose, or provider returns `AUTHENTICATION_FAILED` with no plaintext access and no leaked text in `toString()`.
5. **`second_resolver_same_alias_read`**: A second `AndroidKeystoreCredentialKeyResolver` instance bound to the same alias opens both the initial and updated envelopes.
6. **`native_keystore_metadata_non_exportable`**: Inspects `KeyInfo` via `SecretKeyFactory.getInstance("AES", "AndroidKeyStore")` without calling `getEncoded()` or exporting key material, confirming 256-bit AES, `ORIGIN_GENERATED`, `GCM`/`NoPadding`, `PURPOSE_ENCRYPT | PURPOSE_DECRYPT`, `userAuthenticationRequired=false`, non-exportability (`SecretKeySpec` rejected with `InvalidKeySpecException`), and reporting `securityLevel`.
7. **`exact_alias_cleanup`** (in `finally`): Deletes **only** the exact temporary alias created for this run via `KeyStore.deleteEntry(runAlias)` and confirms both `AndroidKeyStore` and the resolver report it `ABSENT`.

## Security and manifest properties

- Debug test-only application ID: `org.leafreader.diagnostic.keystore.debug` (never a production Leaf ID).
- Zero permissions declared (no `INTERNET`, no network, no storage permissions).
- `android:allowBackup="false"` plus explicit `dataExtractionRules` and `fullBackupContent` exclusions.
- Zero logging (`android.util.Log` is never used), zero disk/SharedPreferences/SQLite/Bundle persistence, and toy byte arrays are zeroed in `finally`.

## Predictable UI controls (for separate emulator test)

Launcher activity: `org.leafreader.diagnostic.keystore.debug/org.leafreader.diagnostic.keystore.DiagnosticActivity`

| Resource ID | Role | Behavior |
| --- | --- | --- |
| `txt_summary` | Status banner | Shows `STATUS: READY`, `STATUS: RUNNING`, `STATUS: PASS (7/7, API N)`, or `STATUS: FAIL (...)` |
| `btn_run_diagnostics` | Button (`Run Diagnostics`) | Runs all 7 checks under a fresh synthetic run alias and cleans up that exact alias in `finally` |
| `btn_cleanup_alias` | Button (`Cleanup Alias`) | Idempotently deletes only the exact tracked run alias if one still exists; never touches any other alias |
| `btn_clear_output` | Button (`Clear Output`) | Resets displayed text to `STATUS: READY` |
| `txt_results` | Monospace output | Sanitized numbered `PASS` / `FAIL` lines |

## Reproducible offline build

No Gradle wrapper copy is committed here; the build invokes the existing pinned Gradle `8.14.3` wrapper via `-p` using the local JDK 21, local Android SDK 36, and cached AGP `8.13.0`:

```powershell
.\scripts\build-apk.ps1
```

When the diagnostic is in a separate worktree, pass paths to the spike checkout:

```powershell
$spikeRoot = 'path\to\epub-reader-android-spike'
.\scripts\build-apk.ps1 `
  -ProofDir (Join-Path $spikeRoot 'android\credential-keystore-proof') `
  -GradleWrapper (Join-Path $spikeRoot 'android\candidate-a\android\gradlew.bat')
```

Output APK: `app\build\outputs\apk\debug\app-debug.apk`.

## Android 16 runtime evidence

Independent verification on 2026-12-07 ran the diagnostic twice on the disposable `leaf-bridge-api36` AVD (Android 16, API 36). Both runs passed all seven cases. Android Keystore reported `SECURITY_LEVEL_SOFTWARE` and rejected exporting the key via `SecretKeySpec`. Both runs removed the exact synthetic alias and a separate cleanup action found no remaining active alias. The verifier removed the temporary UI dump, uninstalled the diagnostic, and stopped the AVD.

- Runtime-tested worktree APK SHA-256: `FEDEE144746A45988C97FBB1A260252C83DB6AE30263CF17E644F1A32C52C1CA`.
- Integration verified all 14 authored file hashes. The subsequent spike rebuild passed offline with zero requested permissions and backup disabled. Rebuilt APK SHA-256: `B4716BB4053C9B9A1F680CAFF3CC2042905729F40A814C9433F63E67BA4779FB`.

## Explicit scope gaps (still pending)
- Real device reboot durability, OS/lock-screen key invalidation (`KeyPermanentlyInvalidatedException` / `UnrecoverableKeyException`), and StrongBox/hardware behavior remain unrun.
- Durable transactional credential storage, production backup/restore wiring (`A19`), multi-process locking, and production Settings/Reader UI remain pending.
