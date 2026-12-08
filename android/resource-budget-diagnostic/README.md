# Resource Budget Diagnostic (`A03`/`A04`)

Disposable Android debug diagnostic for the `A03` archive-budget scanner and `A04` BitmapFactory image-budget adapter. It runs seven deterministic in-memory checks against synthetic fixtures only.

## What it proves (on-device)

- Archive scanner enforces under/exact compressed-entry-expanded caps on a non-seekable short-chunk stream.
- Over archive/entry/expanded limits (including unknown declared size) reject, close the stream, and the same scanner instance accepts a fresh valid archive.
- Cooperative mid-scan cancellation aborts cleanly and a fresh scan succeeds afterward.
- `BitmapFactoryImageAdapter` admits a valid in-memory 16x12 PNG and decodes exact dimensions.
- Per-axis and pixel-only overrun cases fail closed with `fullDecodeCalls == 0`.
- Empty/truncated/random bytes fail closed; mutating a caller byte array after `EncodedImageBytes.copyOf(...)` does not affect the snapshot.
- 20 consecutive stream->scan->bounded extract->preflight/decode->recycle cycles pass and report sanitized native-heap before/after bytes.

## Privacy / safety

- No `<uses-permission>` entries.
- `android:allowBackup="false"` plus backup/data-extraction rules excluding all domains.
- No `android.util.Log` calls, no disk I/O, no SharedPreferences/SQLite, no network.
- Synthetic in-memory fixtures only; output is sanitized PASS/FAIL lines.

## Read-only proof sources

`app/build.gradle` mounts these read-only sources (not copied):

- `../archive-budget-proof/src` (`ArchiveBudgetScanner.java` + budget types)
- `../image-budget-proof/src` (guarded image-budget core)
- `../image-budget-proof/src-android` (`BitmapFactoryImageAdapter.java`)

Overrides: `-ParchiveBudgetProofDir` / `-PimageBudgetProofDir` or `LEAF_ARCHIVE_BUDGET_PROOF_DIR` / `LEAF_IMAGE_BUDGET_PROOF_DIR`.

## Build (offline)

```powershell
.\scripts\build-apk.ps1
```

The script defaults to the local spike toolchain under `%LOCALAPPDATA%\LeafAndroidSpike` and builds with:

```text
gradlew.bat -p <project> :app:assembleDebug --no-daemon --offline
```

It prints the APK SHA-256 and verifies with `aapt2` that the APK declares zero permissions, has `allowBackup=false`, includes backup/data-extraction rules, and is the debuggable `org.leafreader.diagnostic.budget.debug` package.

## Verification status (2026-12-08)

- **Offline build & `aapt2`:** `.\scripts\build-apk.ps1` passed on JDK 21 / Android SDK 36 / AGP `8.13.0` / Gradle `8.14.3` with `-Xlint:all -Werror` (`BUILD SUCCESSFUL`). Accepted APK SHA-256: `30BE271CB9A3D2BD573A8D35B679C37097F38A887D55F6496BBFE78F1DF0555A`. `aapt2` verified zero `uses-permission`, `allowBackup=false`, `fullBackupContent`, `dataExtractionRules`, `org.leafreader.diagnostic.budget.debug`, and `application-debuggable`.
- **Independent review:** Read-only re-review (`antigravity/gemini-4-hydrogen`) returned **`ACCEPT`** (zero findings), confirming both upstream proof directories remain unmodified.
- **Android 16 AVD (`leaf-bridge-api36`, API 36) runtime:** Passed all 7 checks twice (`STATUS: PASS (7/7, API 36)` on both Pass 1 and Pass 2 after `btn_clear_output`; 20-cycle ZIP-stream + `BitmapFactory` decode/recycle native heap before/after: `17,392,064 B -> 17,392,752 B` on Pass 1 and `18,061,952 B -> 18,063,520 B` on Pass 2; zero files created in app-private storage). Evidence saved under [`release-artifacts/android-spike/a03-resource-budget-diagnostic-2026-12-08/`](../../release-artifacts/android-spike/a03-resource-budget-diagnostic-2026-12-08/).
- **Scope gaps:** Synthetic in-memory fixtures only; does not establish frozen production numeric budgets, real EPUB OCF/OPF/XML validation, WebView/Skia chapter-image heap ceilings, Android 12, or physical-device coverage.