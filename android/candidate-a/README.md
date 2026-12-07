# Candidate A bridge diagnostic

This diagnostic pairs Capacitor 8.6.3 with two script-disabled synthetic HTML frames and a benign real-EPUB reader checkpoint covering both EPUB 3 and EPUB 2. The synthetic frames (`srcdoc` and `fixture.html`) preserve the original direct-bridge isolation probe and startup guard. The real-EPUB checkpoint opens two tiny deterministic, inert synthetic bundled fixtures through the actual `src/renderer/publication-validation.ts` (`validatePublicationProfile`) and `src/renderer/reader-adapter.ts` (`ReaderAdapter`) bundled with the repository root's pinned Vite toolchain:

- **EPUB 3 (`sample.epub`):** reproduced from `scripts/generate-epub3-fixture.mjs` (nested EPUB 3 Nav, two multi-viewport chapters, `#inner` and `#two-anchor` fragment targets, local CSS `.leaf-css-marker`, 1x1 PNG, and inert toy text only).
- **EPUB 2 (`sample-epub2.epub`):** reproduced from `scripts/generate-epub2-fixture.mjs` (NCX with two multi-viewport chapters, `#ch1-marker` and `#ch2-anchor` fragment targets, local CSS `.leaf-css-marker`, 1x1 PNG, and inert toy text only).

The application uses a disposable ID, has no internet permission, and accepts no real user files, credentials, or external app actions.

## Build and run

From the repository root, ensure pinned root dependencies are installed (`pnpm install --frozen-lockfile`) so `scripts/build-web.mjs` can reuse root Vite, `epubjs`, and `jszip`.

From this directory, use Node 24, pnpm 12.5.1, JDK 21, Android SDK Platform 36, Build-Tools 35.0.0, and an isolated Android 12-or-newer emulator or test device. Set `JAVA_HOME` and `ANDROID_HOME` for the build shell and put Android platform-tools on its path.

```powershell
pnpm install --frozen-lockfile
pnpm run check:web
pnpm run sync
Push-Location android
.\gradlew.bat :app:assembleDebug
Pop-Location
adb devices -l
adb -s 'TEST_DEVICE_SERIAL' install -r android/app/build/outputs/apk/debug/app-debug.apk
```

`pnpm run sync` runs `pnpm run build:web` before `cap sync android`. `scripts/build-web.mjs` cleans `web/generated/` (gitignored via `.gitignore`), generates the deterministic inert EPUB 3 fixture to `web/generated/sample.epub` via `scripts/generate-epub3-fixture.mjs`, generates the deterministic inert EPUB 2 fixture to `web/generated/sample-epub2.epub` via `scripts/generate-epub2-fixture.mjs`, and bundles `src/reader-checkpoint.ts` (importing `src/renderer/publication-validation.ts` and `src/renderer/reader-adapter.ts`) to `web/generated/reader-checkpoint.js`. If any input or build step fails, it removes `web/generated/` and exits non-zero.

Replace `TEST_DEVICE_SERIAL` with the isolated device’s serial from `adb devices -l`. Open **Leaf Isolation Test**:

1. Tap **Run isolation check** to verify the original synthetic `srcdoc` and app-origin frames, native `SpikeControl.ping`, legacy plugin global blocking, and both guarded negative checks (a benign disallowed main-frame navigation that stays on the original page and a disallowed resource fetch that returns HTTP `403` and increments the native guard counter).
2. In **Real-EPUB reader checkpoint**, tap **Open bundled EPUB** (EPUB 3) or **Open bundled EPUB 2** (EPUB 2) to fetch the allowlisted asset, run `validatePublicationProfile(archiveBytes)`, open it through `ReaderAdapter`, and inspect:
   - `Publication validation (validatePublicationProfile): PASS`
   - Live `epub.js` iframe sandbox (`allow-same-origin` without `allow-scripts`), inspected frame count, and direct bridge global absence (`none (PASS)`).
   - Expected chapter/anchor passage markers, positive local CSS check (loaded publication stylesheet rules + fixture-specific computed style), and positive local image check (`scheme`, `complete`, non-zero dimensions).
   - Fresh semantic location from both `ReaderSnapshot` (`href`, `cfi`, `navId`, progress, and enriched `quote`) and `ReaderAdapter.captureLocation()`.
3. Tap **Switch mode (paginated)** / **Switch mode (continuous)** to call `ReaderAdapter.setMode(...)` and verify updated mode, incremented transition counter, fresh semantic location, and re-audited frame sandbox/bridge isolation on the recreated rendition frames.
4. Tap the rendered **TOC: ...** buttons (derived from `snapshot.toc` for EPUB 3 Nav and EPUB 2 NCX chapters and `#anchor` markers) to call `ReaderAdapter.goTo(...)` and verify target chapter/anchor markers, fresh semantic location, and post-transition frame sandbox/bridge audit.
5. Tap **Apply appearance** to call `ReaderAdapter.applyAppearance(...)` and observe updated host/frame styles, refreshed location, and frame audit.
6. Long-press a passage in the reader surface (or tap **Select sample passage** for a deterministic `selectionchange` trigger) to observe `ReaderAdapter`'s selection API (`chars`, `rects`, `cfi`, and bounded plain-text preview).
7. Tap **Close EPUB** to call `ReaderAdapter.close()` and confirm `frameCount=0` and cleared TOC/selection state.

Record the Android API level, WebView version, and every result line. A visible bridge in either synthetic frame or any `epub.js` frame fails the direct-absence check. A missing native response, unexpected navigation, non-403 resource response, unchanged guard counter, or missing passage marker fails or makes the result inconclusive. A pass here covers direct globals, the disposable navigation/resource guard, and the first bundled real-EPUB checkpoint only. It leaves the other [isolation and reading checks](../../docs/architecture/ANDROID-SPIKE.md#experiment-1-isolation-and-real-reader-access) pending.

## Source review

The installed 8.6.3 `MessageHandler.java` registers `androidBridge` with `addWebMessageListener` for the app origin and rejects messages from child frames in its callback. Android documents that registration injects the object into every matching frame. The same Capacitor code falls back to `addJavascriptInterface` if the listener is unavailable or registration fails, even with `useLegacyBridge` set to `false`. [Capacitor 8.6.3 source](https://github.com/ionic-team/capacitor/blob/8.6.3/android/capacitor/src/main/java/com/getcapacitor/MessageHandler.java) · [Android WebView API](https://developer.android.com/reference/androidx/webkit/WebViewCompat)

The diagnostic's custom WebView rejects direct JavaScript interface registration, including the unused HTTP and cookie wrappers. A request to register the legacy `androidBridge` also blocks the initial URL load and displays a native error. The implementation uses the initialization order and interface name in the pinned Capacitor release. Repeat the modern and forced-legacy runs on framework upgrades.

### Navigation and resource allowlist guard

The pinned Capacitor bridge forwards unapproved navigations through `BridgeWebViewClient.shouldOverrideUrlLoading` into `Bridge.launchIntent`, which starts a generic Android `ACTION_VIEW` intent for any host outside the bridge's allow list. In addition, Capacitor's default `CapConfig` sets `android.resolveServiceWorkerRequests = true`, which attaches a `ServiceWorkerClient` directly to `WebViewLocalServer` outside `WebViewClient`.

The disposable diagnostic therefore:

- Registers `SpikeControlPlugin` in `MainActivity.onCreate` before `super.onCreate` so Capacitor creates the bridge with the plugin attached, and installs a no-op `WebView` download listener in `MainActivity.load`.
- Sets `"resolveServiceWorkerRequests": false` in `capacitor.config.json` (matching pinned `CapConfig` 8.6.3) so unused service-worker request interception is disabled.
- Wraps the bridge client in `ModernBridgeWebView.setWebViewClient` with a fail-closed `GuardedWebViewClient`, and publishes the installed guard via a package-private read-only `volatile` reference on `ModernBridgeWebView`. `SpikeControlPlugin.getGuardStats` reads the thread-safe `AtomicInteger` counters from that reference on the `CapacitorPlugins` thread without calling `WebView` getters, and rejects the call if the guarded WebView or guard client is absent.
- Separates main-frame navigation, subframe navigation, app-local HTTPS subresources, and required internal reader schemes:
  - **Main-frame navigation (`shouldOverrideUrlLoading`, `isForMainFrame == true`):** allows only `https://localhost/` and `https://localhost/index.html` (no query or userinfo) directly in WebView; never delegates to `BridgeWebViewClient.shouldOverrideUrlLoading` / `Bridge.launchIntent`.
  - **Subframe navigation (`shouldOverrideUrlLoading`, `isForMainFrame == false`):** allows only `https://localhost/fixture.html`, local-origin `blob:https://localhost/...`, and `about:blank` / `about:srcdoc` directly in WebView; blocks `data:` and all other schemes/hosts/paths.
  - **App-local HTTPS resources (`shouldInterceptRequest`):** allows only `GET` requests for `/` and `/index.html` (main frame) and `/fixture.html`, `/probe.js`, `/generated/sample.epub`, `/generated/sample-epub2.epub`, and `/generated/reader-checkpoint.js` (subresources/subframes) on `https://localhost`, delegating to Capacitor's local asset server and failing closed with HTTP `403` if the delegate is absent or returns `null`.
  - **Internal subresources (`shouldInterceptRequest`, `isForMainFrame == false`):** allows only local-origin `blob:https://localhost/...`, `about:blank` / `about:srcdoc`, and `data:image/*` / `data:font/*` / `data:application/font-*` to resolve in-memory in WebView. `index.html` declares an inline `data:image/png` favicon to avoid incidental `/favicon.ico` requests.
  - All other requests are counted and denied with HTTP `403` (`Content-Security-Policy: sandbox; frame-ancestors 'none'`, `Cache-Control: no-store`). All `WebViewClient` lifecycle callbacks remain forwarded to the wrapped bridge client.

The fail-closed modern bridge, the inert synthetic frames, and the ordinary bundled-EPUB open/appearance/selection flow are preserved. `android/testing/verify-candidate-a.ps1` waits for the single final probe report and requires both `Navigation guard: PASS` (stayed on page with incremented counter) and `Resource guard: PASS` (HTTP `403` with incremented counter) alongside the original synthetic frame and forced-legacy checks.

## Verification

- 2026-12-05 Windows build from Leaf `00b15aea` plus this diagnostic. Node 24.21.0, pnpm 12.5.1, Temurin 21.0.13.1, Gradle 8.14.3, SDK Platform 36 revision 2 and Build-Tools 35.0.0. Frozen install, asset sync and `:app:assembleDebug` succeeded. The packaged manifest has no internet permission.
- 2026-12-05 source/build verification with the navigation/resource guard: `pnpm run check:web` (candidate TypeScript) passed, `pnpm run build:web` regenerated the bundled sample EPUB and reader checkpoint, and the isolated LeafAndroidSpike JDK 21 / Android SDK 36 with Build-Tools 35.0.0 Gradle 8.14.3 build succeeded for `:app:assembleDebug` with the new `GuardedWebViewClient`, MainActivity download rejection and `SpikeControl` guard counters.
- The display logic reported the expected outcomes with mocked frame and native responses.
- 2026-12-05 runtime, Pixel 7 emulator profile on Android 16 (API 36, default x86_64 image revision 2), Android Emulator 37.3.10, WebView `com.android.webview` 133.0.6943.137. The stock diagnostic reached the native control, read both passage markers and reported both bridge globals absent in both script-disabled frames. Direct bridge absence passed on this configuration.
- A second run forced `useLegacyBridge: true` in the generated Android configuration. The APK still reached the native control and displayed both synthetic passages. Both bridge globals again appeared absent in the two script-disabled frames. Stock Capacitor therefore continues into the reader surface in legacy mode, which fails Leaf’s requirement to stop before rendering if that transport is selected. This forced run did not simulate an actual listener registration failure. The original generated configuration and stock APK were restored afterward.
- With the startup guard installed, the same emulator passed the modern run. The two unused legacy plugin globals were absent from the trusted shell, the native test operation responded, and both publication frames passed the direct bridge check.
- With the guard installed and `useLegacyBridge: true` in the generated Android configuration, the activity displayed the native error without a WebView in its UI. Capacitor's local asset request handler logged no page request. The generated configuration and normal APK were restored. To repeat, change only `android/app/src/main/assets/capacitor.config.json` after sync, rebuild, and reinstall on the isolated emulator. Run sync and rebuild to restore the normal APK.
- The bundled EPUB 3 opened through the shared ReaderAdapter on the same Android 16 emulator. Both rendered frames reported scripts disabled and no direct bridge globals. The fixture passage and the bundled image loaded, the adapter changed appearance, and the locator contained a CFI, TOC entry and quote. Both the deterministic sample selection and a native touch long press reported text, bounds and a CFI through the adapter. Closing removed the frames, and reopening rendered the fixture with selection cleared.
- Independent review identified stale locator evidence, ambiguous selection attribution, and incomplete frame inspection. The adapter subscription now owns the latest location, the deterministic selection has its own probe result, and inaccessible frames make the bridge audit incomplete. The review also identified app-origin resource routes and external navigation that must be restricted before opening user-selected EPUBs. The fail-closed navigation/resource allowlist guard implemented for the disposable diagnostic closes that known gap; runtime re-verification of the guard on the emulator remains pending.
- 2026-12-05 source/build verification with the extended benign A01 reader coverage (deterministic inert EPUB 2 fixture, `validatePublicationProfile`, continuous/paginated mode switch, TOC chapter/anchor navigation, positive CSS/image checks, and post-transition frame/location audits): `pnpm run check:web`, `pnpm run sync` (identical SHA-256 across repeated `sample-epub2.epub` generations, gitignored under `web/generated/`), and Gradle `:app:assembleDebug` passed with the isolated LeafAndroidSpike JDK 21 / Android SDK 36 toolchain. `aapt2 dump badging` confirmed `org.leafreader.spike.isolation`, `application-debuggable`, and no `android.permission.INTERNET`. No ADB or emulator runtime check was run in this step.
- Publication script/exploit/attack probes, parent/native call probes, remote/local resource destination probes, listener-unavailable/registration-failure fault injection, runtime emulator verification of the extended benign EPUB 2/3 mode/TOC/validation/CSS checks and navigation/resource guard, Android 12, physical-device coverage, and Experiments 2–4 remain unrun. Retain the [separate reader WebView experiment](../../docs/architecture/ANDROID-SPIKE.md#decision-to-make) as an option if the one-WebView arrangement falls short.
