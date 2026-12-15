# Leaf Android App

The Android app includes the guarded EPUB import pipeline, source revalidation, browse and reader views, offline appearance controls, and optional cloud translation.

- `src/` + `web/`: Capacitor React 18 web bundle (typed bridge contract, charcoal-and-sage shell with unified Home/Library screen, Lithium-inspired full-viewport touch `AndroidReaderView` + `reader-layout` helpers, Settings, import/conflict/recovery/relink/cover flows)
- `core-java/`: domain/storage contracts, guarded streaming EPUB validator, image bounds prober, import/conflict/recovery coordinator, and source revalidation/erasure coordinator
- `android/`: Android host app (Capacitor WebView + typed bridge including chunked `readSessionArchiveChunk` delivery + dual-DB SQLite store + no-backup cover store + `ACTION_OPEN_DOCUMENT`/`ACTION_VIEW`/`ACTION_SEND` entry points + AndroidX `OnBackPressedCallback`)
- `scripts/build-apk.ps1`: offline debug build + manifest verification
- `scripts/build-release-apk.ps1`: signed release APK build + `apksigner` / `aapt2` verification + `SHA256SUMS.txt` generation

## What this slice includes

- Offline Capacitor Android host project (`:app` + `:capacitor-android`, `minSdk 35`, `targetSdk 36`)
- Fail-closed WebView host (`https://localhost` allowlist only, no legacy JS interfaces, no external navigation delegation, strict CSP without `'unsafe-inline'`)
- Typed `LeafBridge` Capacitor plugin backed by `core-java` domain logic
- Dual SQLite stores:
  - app-private library DB: `databases/leaf_library.db` (`journal_mode=DELETE`, foreign keys on)
  - backup-excluded device URI bindings DB: `no_backup/leaf_device_bindings.db` (`journal_mode=DELETE`, foreign keys on), attached via `ATTACH DATABASE ... AS bindings` onto `libraryDb` so a single SQLite transaction atomically commits or rolls back both files via SQLite's master journal
- Versioned schema migrations (`schema_migrations`, schema version 1)
- Backup/transfer exclusions and manifest hardening (zero storage, media, or location permissions; `android.permission.INTERNET` for native pinned-host font downloads, cloud translation, and GitHub Release updates; `android.permission.REQUEST_INSTALL_PACKAGES` + cache-scoped `FileProvider` strictly for verified in-app APK upgrades; `LeafGuardedWebViewClient` continues to reject external WebView/network requests with HTTP `403`)
- Charcoal-and-sage responsive shell (`A07`): 2-tab navigation (**Home** and **Settings**, with no separate Library or Reader tabs), safe-area-aware topbar with symmetric vertical padding, phone sticky bottom navigation bar + Add book FAB (`<760dp`), full-width tablet layout with inline segmented topbar switcher + Add book button (`>=760dp`, no wasted left sidebar), wide 5-column book grid (`>=1120dp`), unified **Home** screen with a compact horizontal Continue reading banner above the persisted Library section (`All`, `Reading`, `To read`, `Finished` filters derived from progress), separate `48px` card action button opening an accessible focus-trapped Book details sheet with two-step confirmed removal, Settings with collapsible Host diagnostics, and Android hardware Back unwinding (`MainActivity` `OnBackPressedCallback` -> `window.__leafHandleBack`).
- Three source-preserving EPUB entry points & guarded validation (`A08`):
  - **Add books inside Leaf** (`ACTION_OPEN_DOCUMENT`, multi-select), **Open with Leaf** (`ACTION_VIEW`, `content://`), and **Share to Leaf** (`ACTION_SEND`, `content://`, staying in Library with confirmation per owner decision).
  - Pre-allocation streaming archive & image validation (`GuardedEpubValidator` + `HeaderImageBoundsProber` + Android `BitmapFactory(inJustDecodeBounds=true)`): enforces provisional archive/entry/expanded/cover bounds, rejects DRM `encryption.xml`, fixed-layout `pre-paginated`, `scripted` items, SMIL/`media-overlay`, XML `DOCTYPE`/`ENTITY`, path traversal, and corrupt archives; keeps originals untouched.
  - Content-based duplicate preservation/relinking, same-URI changed-bytes replacement confirmation, distinct-URI `packageIdHint` conflict choices (**Replace**, **Add separately**, **Cancel**), temporary-grant recovery (`ACTION_OPEN_DOCUMENT` SHA-256 verification before committing lasting DB rows), versioned no-backup cover keys (`AndroidCoverStore`), and bounded TTL/capacity pending tokens (`ImportCoordinator`).
- Source availability revalidation & confirmed-deletion erasure (`A09`):
  - Event-driven revalidation (`revalidateLibrary` on mount, foreground return, and Home/Library entry — zero background polling timers), stale-generation guards, and pre-open bounded SHA-256 verification (`prepareOpenBook`) preserving saved entries and routing changed files into validated replacement confirmation.
  - Non-destructive retention on real Android providers (`new SourceAccessClassifier()` authorizes zero external providers for automatic permanent erasure per `A02`/`A05` ADR), explicit **Re-select file** relinking (`relinkBook`), and controlled-provider confirmed-deletion erasure (immediate session invalidation, late write rejection, atomic DB + cover removal, fresh `0%` re-import).
- Full-viewport EPUB 2/3 touch reader, TOC sheet, layouts & passage-preserving reflow (`A10`):
  - Bounded native archive chunk delivery (`LeafBridgePlugin.readSessionArchiveChunk`, `512 KiB` chunks up to `64 MiB` total, guarded by `LeafLibraryService.getActiveSession` UUID/generation/`BookAvailability.READABLE`/URI-binding validation and a bounded LRU `ParcelFileDescriptor` cache max 2 with explicit invalidation and zero new WebView asset/HTTP routes).
  - Full-viewport Lithium-inspired `Reader` (`AndroidReaderView.tsx` + `reader-layout.ts`): opens directly as a full-screen reading view (hiding `.topbar`, `.topbar-nav`, `.bottom-nav`, `.fab-add`), keeps safe-area margins matched to the active reading theme, hides continuous-mode scrollbars via shared `ReaderAdapter` `hideScrollbars`, turns pages in page-by-page mode via edge taps or horizontal swipes (no Previous/Next buttons), and toggles a minimal icon-only top bar (Back, Contents icon, Settings icon) and bottom progress scrubber on center taps with `.inert` + focused-descendant blur guard.
  - Titleless semantic nested TOC sheet with `#fragment` jumps, active location marker, and auto-collapsing chrome on selection; Reader settings sheet with **Continuous scrolling** / **Page-by-page**, **Single page** / **Two pages** spread preference (`>=760px` threshold with narrow-screen fallback note), and `System` / `Light` / `Sepia` / `Dark` / `Custom` theme switching.
  - Passage-preserving reflow (`ReaderAdapter` `"preserve-passage"` option keeping Windows desktop `"section-start"` intact), no in-app orientation lock (`SCREEN_ORIENTATION_HITS=0`), Android hardware Back unwinding (sheet -> Reader -> prior browse view), and updated `web/index.html` strict CSP (`default-src 'none'` with `blob:`/`srcdoc` publication support).

## Reading appearance and fonts

Use **Settings** or the in-book **Reader settings** sheet to change the theme, text size, page margins, line height, and paragraph spacing. In **Custom colors**, choose **Background** or **Font**, adjust the wheel, brightness, or hex value, then apply the color. Use **Reset font color to automatic** to restore automatic contrast. The saved margin stays the same when a narrow layout needs a smaller inset.

Liberation Sans is bundled for offline reading. Download Atkinson Hyperlegible or Source Serif 4 from the font catalog and select it under **Reading font**. Once installed, the font is available offline in both reading modes. Downloads run through the native Android font catalog and verify the pinned SHA-256 and TTF header before installation.

## Translate while reading

Open **Settings → Cloud translation**, connect one or more providers with your own credentials, then choose a **Translation service**. Leaf supports Microsoft Translator, ZPK, Lara Translate, Traduck, and DeepL. **Check availability** is manual. DeepL reads account usage, while the other providers receive the fixed test phrase `Guten Tag.`. See the [provider setup guide](../../docs/product/CLOUD-TRANSLATION-SETUP.md) for credential types and free-tier limits.

Long-press and select German text in a book, then tap **Translate**. The bottom sheet shows the English result and provider, with **Expand** and **Copy**. Switch the service under **Reader settings**. If the current allowance is exhausted, Leaf can send the selected passage to another connected provider in the fixed fallback order and keep that provider selected.

Accounts are encrypted with Android Keystore, with routing data and ciphertext stored in the app's no-backup directory. Selected passages and results are kept in memory. Leaving the app or locking the screen cancels a running translation. Use **Retry** to send the selection again. Reading works offline.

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

Verified on 2026-12-09 (`A10`):
- Pure Java 17 core (`--release 17 -Xlint:all -Werror`): `71 passed, 0 failed` (`LeafCoreContractAndStoreTest: 39`, `EpubValidationAndImportTest: 19`, `SourceRevalidationAndErasureTest: 13`).
- `android/leaf-app` `pnpm run check:web` & `pnpm run build:web` (`app.js` `1,503,370` bytes, `0` `process.env` hits).
- Root checks: `pnpm run check`, `pnpm test` (`31` test files / `506` tests passed, including `tests/reader-adapter.test.ts` `33`, `tests/android-bridge-contract.test.ts` `29`, `tests/android-shell.test.ts` `18`, `tests/android-reader.test.ts` `8`), and `pnpm run build` all exited `0`.
- Offline debug APK (`leafFaultInject=none`, `org.leafreader.android`, `minSdk 35`, `targetSdk 36`, zero `-Xlint:all -Werror` warnings): `9,949,599` bytes, SHA-256 `2c6077bbae26c1758ea6bfb46efa362170171bf140267a59f4bc8e4900f97969`; `aapt2` badging, permissions (only `DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION`), and `xmltree` (`allowBackup=false`, `usesCleartextTraffic=false`, `0` `screenOrientation` attributes) passed.
- Android 16 AVD (`API 36`, WebView `133.0.6943.137`): verified live `ACTION_OPEN_DOCUMENT` EPUB 3 & EPUB 2 import with unchanged original SHA-256 hashes, continuous opening -> blank center tap chrome toggle (`0` `Blocked aria-hidden` errors) -> nested TOC + `#fragment` jumps -> paginated/double/Sepia reflow preserving `"Second"` with narrow-phone note -> Back unwinding (TOC sheet -> Library `Reading · 50%`) -> EPUB 2 tablet resize (`1100dp` `effectiveLayout=double`, Chapter 2) -> Back to Library -> cold relaunch persistence (`Library` progress, Settings `paginated`/`double`/`sepia`, and reopening EPUB 3 restored `"Second"` with `consoleErrors=[]` and `exceptions=[]`).

## Prerequisites (local, offline)

The build script expects the local Android spike toolchain layout:

- `$env:LEAF_SPIKE_ROOT` (optional override), otherwise `%LOCALAPPDATA%\LeafAndroidSpike`
- JDK: `%LOCALAPPDATA%\LeafAndroidSpike\jdk-21.0.13.1+2`
- Android SDK: `%LOCALAPPDATA%\LeafAndroidSpike\sdk`
- Gradle cache/home: `$env:GRADLE_USER_HOME` when set, otherwise `%LOCALAPPDATA%\LeafAndroidSpike\gradle`. Run the build with `-Online` to cache missing Maven dependencies for subsequent offline builds.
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

- Gestures, links, and reading conveniences (A12 and A13) are follow-on slices.
- The plugin returns safe bridge envelopes only; no document URIs or raw filesystem paths are exposed to web content.

## In-app Android updates

Leaf checks GitHub Releases (`android-v*`) automatically in the background on launch and on demand under **Settings → App updates**. When a newer signed release is published, Leaf downloads the APK over pinned HTTPS, verifies its SHA-256 digest and signing certificate against the currently installed app, and surfaces a 1-tap **Install update** action on **Home** and in **Settings**. On first upgrade, Android asks once to allow installs from Leaf; your library, reading positions, preferences, downloaded fonts, and translation credentials are preserved across upgrades.

## Personal Android prerelease

The signed Android alpha is distributed separately from the Windows updater. Run `powershell -ExecutionPolicy Bypass -File .\scripts\build-release-apk.ps1` from `android/leaf-app` to build the web bundle, assemble the Gradle release variant (`leafFaultInject=none`), align and sign the APK with the dedicated Leaf Android release key, verify with `apksigner verify --print-certs` and `aapt2`, and generate `SHA256SUMS.txt`. Keep the keystore and its password outside Git and back them up securely. Later APKs must use that same signing identity and a higher version code to upgrade in place.

A debug installation uses a different signing key. Android requires removal of that debug installation before installing the signed alpha under the same application ID. Removing the debug app erases its Leaf library references, reading positions, settings, and downloaded fonts. Original EPUB files remain in their own locations.
