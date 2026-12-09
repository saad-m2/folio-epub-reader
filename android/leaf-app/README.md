# Leaf Android App (EA02 complete: A06–A09 foundation, shell, entry points & revalidation)

This folder contains the production Android host, responsive UI shell, guarded EPUB import pipeline, and source revalidation/erasure engine for Leaf (`EA02`):

- `src/` + `web/`: Capacitor React 18 web bundle (typed bridge contract, Play Books / ReadEra charcoal-and-sage shell, Home, Library, Reader pick-a-book, Settings, import/conflict/recovery/relink/cover flows)
- `core-java/`: domain/storage contracts, guarded streaming EPUB validator, image bounds prober, import/conflict/recovery coordinator, and source revalidation/erasure coordinator
- `android/`: Android host app (Capacitor WebView + typed bridge + dual-DB SQLite store + no-backup cover store + `ACTION_OPEN_DOCUMENT`/`ACTION_VIEW`/`ACTION_SEND` entry points + AndroidX `OnBackPressedCallback`)
- `scripts/build-apk.ps1`: offline build + manifest verification

## What this slice includes

- Offline Capacitor Android host project (`:app` + `:capacitor-android`, `minSdk 35`, `targetSdk 36`)
- Fail-closed WebView host (`https://localhost` allowlist only, no legacy JS interfaces, no external navigation delegation, strict CSP without `'unsafe-inline'`)
- Typed `LeafBridge` Capacitor plugin backed by `core-java` domain logic
- Dual SQLite stores:
  - app-private library DB: `databases/leaf_library.db` (`journal_mode=DELETE`, foreign keys on)
  - backup-excluded device URI bindings DB: `no_backup/leaf_device_bindings.db` (`journal_mode=DELETE`, foreign keys on), attached via `ATTACH DATABASE ... AS bindings` onto `libraryDb` so a single SQLite transaction atomically commits or rolls back both files via SQLite's master journal
- Versioned schema migrations (`schema_migrations`, schema version 1)
- Backup/transfer exclusions and manifest hardening (no `INTERNET`, no storage permissions)
- Charcoal-and-sage responsive shell (`A07`): phone sticky bottom navigation bar + Add book FAB (`<760dp`), tablet sticky `240px` side rail (`>=760dp`, ending cleanly with Settings), wide 5-column grid & conditional 2-column Home layout (`>=1120dp`), real persisted Home & Library reading-state views (`All`, `Reading`, `To read`, `Finished` derived from progress), separate `48px` card action button opening an accessible focus-trapped Book details sheet with two-step confirmed removal, Reader pick-a-book state, Settings with collapsible Host diagnostics, and Android hardware Back unwinding (`MainActivity` `OnBackPressedCallback` -> `window.__leafHandleBack`).
- Three source-preserving EPUB entry points & guarded validation (`A08`):
  - **Add books inside Leaf** (`ACTION_OPEN_DOCUMENT`, multi-select), **Open with Leaf** (`ACTION_VIEW`, `content://`), and **Share to Leaf** (`ACTION_SEND`, `content://`, staying in Library with confirmation per owner decision).
  - Pre-allocation streaming archive & image validation (`GuardedEpubValidator` + `HeaderImageBoundsProber` + Android `BitmapFactory(inJustDecodeBounds=true)`): enforces provisional archive/entry/expanded/cover bounds, rejects DRM `encryption.xml`, fixed-layout `pre-paginated`, `scripted` items, SMIL/`media-overlay`, XML `DOCTYPE`/`ENTITY`, path traversal, and corrupt archives; keeps originals untouched.
  - Content-based duplicate preservation/relinking, same-URI changed-bytes replacement confirmation, distinct-URI `packageIdHint` conflict choices (**Replace**, **Add separately**, **Cancel**), temporary-grant recovery (`ACTION_OPEN_DOCUMENT` SHA-256 verification before committing lasting DB rows), versioned no-backup cover keys (`AndroidCoverStore`), and bounded TTL/capacity pending tokens (`ImportCoordinator`).
- Source availability revalidation & confirmed-deletion erasure (`A09`):
  - Event-driven revalidation (`revalidateLibrary` on mount, foreground return, and Home/Library entry — zero background polling timers), stale-generation guards, and pre-open bounded SHA-256 verification (`prepareOpenBook`) preserving saved entries and routing changed files into validated replacement confirmation.
  - Non-destructive retention on real Android providers (`new SourceAccessClassifier()` authorizes zero external providers for automatic permanent erasure per `A02`/`A05` ADR), explicit **Re-select file** relinking (`relinkBook`), and controlled-provider confirmed-deletion erasure (immediate session invalidation, late write rejection, atomic DB + cover removal, fresh `0%` re-import).

## Verification

From `android/leaf-app`:

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\test-jvm.ps1
pnpm run check:web
pnpm run build:web
powershell -ExecutionPolicy Bypass -File .\scripts\build-apk.ps1
```

From the repository root:

```powershell
pnpm check
pnpm test
pnpm build
```

Verified on 2026-12-09:
- Pure Java 17 core (`--release 17 -Xlint:all -Werror`): `36 passed, 0 failed`.
- Root Windows Electron checks: `pnpm check`, `pnpm test` (`29` files / `461` tests including `tests/android-bridge-contract.test.ts` `15/15`), and `pnpm build` passed.
- Offline debug APK (`leafFaultInject=none`, `org.leafreader.android`, `minSdk 35`, `targetSdk 36`, zero `-Xlint:all -Werror` warnings): `9,457,022` bytes, SHA-256 `c2ce4cdaa05b57dfe27117d0c54822c3fc100c60b2e945c8f11946b2c987b6f2`, `aapt2` badging & `xmltree` checks passed.
- Android 16 AVD (`API 36`, WebView `133.0.6943.137`): default APK launched cleanly with zero bridge/runtime warnings, `#verify-bridge` reported `A06 bridge foundation: PASS`, `databases/leaf_library.db` (`45,056` B) and `no_backup/leaf_device_bindings.db` (`32,768` B) created with no WAL files; fault-injected `listener_unavailable` APK failed closed on the native error layout with `0` WebViews.

## Prerequisites (local, offline)

The build script expects the local Android spike toolchain layout:

- `$env:LEAF_SPIKE_ROOT` (optional override), otherwise `%LOCALAPPDATA%\LeafAndroidSpike`
- JDK: `%LOCALAPPDATA%\LeafAndroidSpike\jdk-21.0.13.1+2`
- Android SDK: `%LOCALAPPDATA%\LeafAndroidSpike\sdk`
- Gradle cache/home: `%LOCALAPPDATA%\LeafAndroidSpike\gradle`
- Capacitor Android module from sibling spike: `../candidate-a/node_modules/.pnpm/@capacitor+android@8.6.3_@capacitor+core@8.6.3/...`

## Build (default, no fault injection)

From `android/leaf-app`:

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\build-apk.ps1
```

The script:
1. Runs `pnpm run build:web` (builds `web/generated/app.js` and copies web assets into `android/app/src/main/assets/` when present)
2. Assembles `:app:assembleDebug` offline using the sibling Candidate A Gradle wrapper
3. Prints APK SHA-256
4. Verifies manifest/package with `aapt2` (package/min/target SDK, backup/cleartext flags, and forbidden permissions absent)

## Fault-injection builds (debug-only)

Allowed values: `none`, `listener_unavailable`, `listener_registration_failed`.

```powershell
powershell -ExecutionPolicy Bypass -File .\scripts\build-apk.ps1 -FaultInject listener_unavailable
powershell -ExecutionPolicy Bypass -File .\scripts\build-apk.ps1 -FaultInject listener_registration_failed
powershell -ExecutionPolicy Bypass -File .\scripts\build-apk.ps1 -FaultInject none
```

Invalid values fail during Gradle configuration. Non-`none` values are rejected for release and aggregate (`assemble` / `bundle`) tasks.

## Notes

- This slice is the Android offline foundation (library/settings/fonts/session/guard bridge + local stores). SAF import/persisted grants and reader rendering are follow-on slices.
- The plugin returns safe bridge envelopes only; no document URIs or raw filesystem paths are exposed to web content.