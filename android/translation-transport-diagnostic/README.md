# A15 HTTPS Transport Runtime Diagnostic (Disposable)

Status as of 2026-12-08. Disposable debug-only Android runtime diagnostic APK for exercising the accepted `A15` HTTPS transport proof (`android/translation-adapter-proof`) on Android 12+. This module is **not** production app code and does not qualify `A15` or `A19`. Independent read-only re-review (`antigravity/gemini-4-hydrogen`) returned **`ACCEPT`**, and Android 16 AVD verification passed `8/8` checks twice.

## Read-only reuse (zero copied transport)

`app/build.gradle` mounts the exact accepted adapter-proof Kotlin sources (`src/main/kotlin`) from `android/translation-adapter-proof` directly as a read-only Gradle `sourceSets` entry:

- Explicit Gradle property: `-PtranslationAdapterProofDir=<path/to/android/translation-adapter-proof>`
- Environment variable fallback: `LEAF_TRANSLATION_ADAPTER_PROOF_DIR`
- Documented sibling fallback: `../translation-adapter-proof`

No transport/adapter code is copied or reimplemented here, and the proof module is never modified.

## What the diagnostic verifies

Tapping **Run Diagnostics** runs 8 checks on a background thread (single-flight UI) against in-process `127.0.0.1` loopback servers only. No real vendor is contacted. Results are numbered sanitized `PASS` / `FAIL` lines reporting the runtime `HttpsURLConnection` class name and elapsed ms.

1. **`android_huc_runtime_200_ok`**: Real HTTPS POST through `HttpsProviderTransport` (`https://api-free.deepl.com/v2/translate` redirected by a test-only opener to `127.0.0.1`) verifies HTTP 200, exact JSON response, `requestCount == 1`, `Connection: close`, and records the Android `HttpsURLConnection` runtime class name.
2. **`tls_handshake_stall_hard_deadline`**: Raw TCP `ServerSocket` stalls before TLS handshake; `overallTimeoutMillis=300`, `connectTimeoutMillis=5000`, `readTimeoutMillis=5000`; verifies `TIMEOUT` in `< 2000ms`.
3. **`response_header_stall_coroutine_cancel`**: `SSLServerSocket` completes TLS, reads the full request, signals a latch, then stalls before the status line; cancelling the coroutine after the latch fires must unwind with `CancellationException` in `< 2000ms`.
4. **`response_body_stall_hard_deadline`**: `SSLServerSocket` sends `200 OK` headers + partial body then stalls; `overallTimeoutMillis=300`, `readTimeoutMillis=5000`; verifies `TIMEOUT` in `< 2000ms`.
5. **`redirect_302_refused_without_follow`**: `SSLServerSocket` returns `302 Found` with `Location: https://127.0.0.1:<port>/followed`; verifies `NETWORK` (redirect blocked) and server `requestCount == 1`.
6. **`oversized_response_rejected_bounded`**: `SSLServerSocket` returns `200 OK` with a 4096-byte body vs `maxResponseBytes=256`; verifies `INVALID_OUTPUT` (`RESPONSE_TOO_LARGE` bounded rejection).
7. **`untrusted_self_signed_cert_rejected`**: Connects to a `loopback_valid.p12` server using Android's unmodified default `SSLSocketFactory` (no custom TrustManager); verifies fail-closed `NETWORK`.
8. **`wrong_hostname_cert_rejected`**: Connects to a `loopback_wrong_host.p12` server trusting that cert CA only while keeping Android's unmodified default `HostnameVerifier`; verifies fail-closed `NETWORK`.

## Test-only loopback keystores

Two PKCS#12 keystores are generated offline by JDK 21 `keytool.exe` into `app/src/main/res/raw/` (storepass/keypass `leaf-diag-loopback`):

- `loopback_valid.p12`: self-signed RSA 2048, `CN=127.0.0.1`, `SAN=ip:127.0.0.1,dns:localhost`, validity 3650 days.
- `loopback_wrong_host.p12`: self-signed RSA 2048, `CN=wrong.invalid`, `SAN=dns:wrong.invalid`, validity 3650 days.

`scripts/build-apk.ps1` ensures both files exist before building.

## Security and manifest properties

- Debug test-only application ID: `org.leafreader.diagnostic.transport.debug` (never a production Leaf ID).
- Declares ONLY `android.permission.INTERNET` (required for local loopback socket connections on Android).
- `android:usesCleartextTraffic="false"`, `android:allowBackup="false"`, with explicit `dataExtractionRules` and `fullBackupContent` exclusions.
- Zero logging (`android.util.Log` is never used), zero WebView, zero disk/SharedPreferences/SQLite persistence, and no secret/payload retention.

## Predictable UI controls (for separate emulator test)

Launcher activity: `org.leafreader.diagnostic.transport.debug/org.leafreader.diagnostic.transport.TransportDiagnosticActivity`

| Resource ID | Role | Behavior |
| --- | --- | --- |
| `txt_summary` | Status banner | Shows `STATUS: READY`, `STATUS: RUNNING`, `STATUS: PASS (8/8, API N)`, or `STATUS: FAIL (...)` |
| `btn_run_diagnostics` | Button (`Run Diagnostics`) | Runs all 8 checks once (single-flight; ignored while running) |
| `btn_clear_output` | Button (`Clear Output`) | Resets displayed text to `STATUS: READY` |
| `txt_results` | Monospace output | Sanitized numbered `PASS` / `FAIL` lines (name, elapsed ms, detail) |

## Reproducible offline build

No Gradle wrapper copy is committed here; the build invokes the existing pinned Gradle `8.14.3` wrapper via `-p` using the local JDK 21, local Android SDK 36, and cached AGP/Kotlin artifacts:

```powershell
.\scripts\build-apk.ps1
```

Defaults (overridable by parameters / env vars):
- JDK: `%LOCALAPPDATA%\LeafAndroidSpike\jdk-21.0.13.1+2` (or `JAVA_HOME`)
- Android SDK: `%LOCALAPPDATA%\LeafAndroidSpike\sdk` (or `ANDROID_HOME` / `ANDROID_SDK_ROOT`)
- Gradle wrapper: `../translation-routing-proof/gradlew.bat`
- Adapter proof: `../translation-adapter-proof` (or `-PtranslationAdapterProofDir` / `LEAF_TRANSLATION_ADAPTER_PROOF_DIR`)
- `GRADLE_USER_HOME` defaults to `%USERPROFILE%\.gradle` when unset

Output APK: `app\build\outputs\apk\debug\app-debug.apk`.

## Verification status (2026-12-08)

- **Offline build & `aapt2`:** `.\scripts\build-apk.ps1` passed on JDK 21 / Android SDK 36 / AGP `8.13.0` / Kotlin `2.0.21` (`:gradle85` classifier in `GRADLE_USER_HOME=%USERPROFILE%\.gradle`) with Gradle `8.14.3` (`BUILD SUCCESSFUL in 32s`). Accepted APK SHA-256: `5CC29B2223FF0B7B96058F285E3E6DEF7CE5CAEFE71109EED192508B91CEE577`. `aapt2` verified ONLY `android.permission.INTERNET` declared, `usesCleartextTraffic=false`, `allowBackup=false`, `fullBackupContent`, `dataExtractionRules`, `org.leafreader.diagnostic.transport.debug`, and `application-debuggable`.
- **Independent review:** Read-only re-review (`antigravity/gemini-4-hydrogen`) returned **`ACCEPT`** (zero remaining findings), confirming zero diagnostic modifications in `android/translation-adapter-proof/`.
- **Android 16 AVD (`leaf-bridge-api36`, API 36) runtime:** Passed all 8 checks twice (`STATUS: PASS (8/8, API 36)` on Pass 1 and Pass 2 after `btn_clear_output`, zero files in app-private storage):
  - Observed `HttpsURLConnection` implementation: `com.android.okhttp.internal.huc.HttpsURLConnectionImpl` (`200 OK` exact body, `Connection: close`, `requestCount=1`: `973 ms` / `498 ms`).
  - TLS handshake stall hard deadline (`300 ms` vs `5000 ms` socket timeouts): `TIMEOUT` in `304 ms` (Pass 1) and `316 ms` (Pass 2).
  - Response-header stall coroutine cancel: `CancellationException` in `2 ms` (Pass 1) and `1 ms` (Pass 2).
  - Response-body stall hard deadline (`300 ms` vs `5000 ms` read timeout): `TIMEOUT` in `308 ms` (Pass 1) and `306 ms` (Pass 2).
  - 302 redirect refused (`requestCount=1`), `maxResponseBytes=256` rejected (`INVALID_OUTPUT` on 4096 B), default trust rejected self-signed cert (`NETWORK`), and default `HostnameVerifier` rejected CN `wrong.invalid` (`NETWORK`).
  - Evidence saved under [`release-artifacts/android-spike/a15-android-transport-diagnostic-2026-12-08/`](../../release-artifacts/android-spike/a15-android-transport-diagnostic-2026-12-08/).

## Explicit scope gaps (still pending)
- Uses in-process `127.0.0.1` loopback TLS only; real vendor endpoint TLS/certificate behavior, DNS/proxy behavior, and live network conditions remain unrun.
- Android 12 and physical-device runtime checks remain unrun.
- Production routing, Android Keystore credential storage, Settings/Reader UI, live vendor accounts (`A20`), and Play/signed-release qualification remain out of scope.
