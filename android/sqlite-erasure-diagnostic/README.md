# SQLite Erasure Diagnostic (`A02`)

Disposable Android debug diagnostic for the `A02` source-access erasure/lifecycle proof. It runs seven deterministic checks against the read-only `SourceLifecycleCoordinator` using a real on-device SQLite `TransactionalStoreBackend` (private app storage, `PRAGMA journal_mode=DELETE`).

## What it proves (on-device)

- Import persists a record in real SQLite and survives close/reopen.
- Erasure/removal atomically removes the record and invalidates active reader/translation sessions (stale writes rejected).
- Explicit rollback and unique-constraint failure rollback leave no partial DB row or staged in-memory session state.
- Close/reopen simulates process restart: persisted rows remain, in-memory active sessions are dropped.
- Erasing then re-importing identical bytes creates a fresh `0%` progress record (no leaked locator/cover/progress).
- Replacement confirmation guards reject fingerprint-surface mismatches and cross-book URI/packageIdHint collisions; confirmed replacement resets progress to `0%`.
- `deleteDatabaseCompletely()` leaves zero residual files in `databases/` and `filesDir/`.

## Privacy / safety

- No `<uses-permission>` entries (no network, no storage permissions).
- `android:allowBackup="false"` plus backup/data-extraction rules excluding all domains.
- No logging, no network, no SharedPreferences export, no persisted diagnostic output.
- Synthetic in-memory inputs only; output is sanitized PASS/FAIL lines.

## Read-only proof sources

`app/build.gradle` mounts read-only sources (not copied):

- `../source-access-proof/src/main/java` (`SourceLifecycleCoordinator`, erasure model, and classifier/identity types)

Override: `-PsourceAccessProofDir=<path>` or `LEAF_SOURCE_ACCESS_PROOF_DIR`.

The SQLite backend lives only in this module: `app/src/main/java/org/leafreader/spike/sourceaccess/erasure/SqliteTransactionalLibraryStore.java`.

## Build (offline)

```powershell
.\scripts\build-apk.ps1
```

The script defaults to the local spike toolchain under `%LOCALAPPDATA%\LeafAndroidSpike` and builds with:

```text
gradlew.bat -p <project> :app:assembleDebug --no-daemon --offline
```

It prints the APK SHA-256 and verifies with `aapt2` that the APK declares zero permissions, has `allowBackup=false`, includes backup/data-extraction rules, and is the debuggable `org.leafreader.diagnostic.erasure.debug` package.

## Verification status

- **Offline build & `aapt2`:** `.\scripts\build-apk.ps1` passed on JDK 21 / Android SDK 36 / AGP `8.13.0` / Gradle `8.14.3` with `-Xlint:all -Werror` (`BUILD SUCCESSFUL`, 34 tasks up-to-date on verification rerun). APK SHA-256: `8D285A019199FC1672979D2B5611B6B2BBA4C11AAB8266F13DFA525E5DDCDD56`. `aapt2` verified zero `uses-permission`, `allowBackup=false`, `fullBackupContent`, `dataExtractionRules`, `org.leafreader.diagnostic.erasure.debug`, and `application-debuggable`. Independent read-only review (`antigravity/gemini-4-hydrogen`) returned `ACCEPT` (0 blockers/majors).
- **Android 16 AVD (`leaf-bridge-api36`, API 36) runtime:** Passed all 7 real on-device SQLite checks twice (`STATUS: PASS (7/7, API 36)` on Pass 1 and Pass 2), verifying persisted baseline import (`rowCount=1`, `progress=42`), atomic erasure + stale reader/translation session invalidation (`rowCount=0`, `sessionsRemaining=0`), explicit and constraint-failure transaction rollback, DB close/reopen dropping active sessions while retaining committed rows, identical-byte re-import restarting at `0%` (`generation=1`), replacement confirmation mismatches/collisions/confirmed reset (`generation=2`), and clean deletion (`DB_FILES: 0`, `PRIVATE_FILES: 0`; `run-as ... ls -la files databases` empty).
- **Scope gaps:** Synthetic in-memory inputs only; does not prove Android SAF/provider behavior, real EPUB parsing, production DB schema/migrations, Android 12, or physical-device coverage.