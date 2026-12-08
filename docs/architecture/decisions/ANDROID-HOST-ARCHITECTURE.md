# Android Host and Reader Architecture Decision (`A05`)

**Status:** **Accepted** — **Candidate A** selected by owner on 2026-12-08 after independent architecture review (`ACCEPT` by `antigravity/gemini-4-hydrogen`). Owner narrowed the minimum OS target to **Android 15+ (API 35+)** (older Android versions below 15 are out of scope) while keeping **physical tablet verification** in scope and queued on the owner's tablet. `EA02` (`A06`) is now unlocked. Recorded 2026-12-08 against spike branch `spike/android-feasibility`.

See [ANDROID-DELIVERY.md](../../product/epics/ANDROID-DELIVERY.md) for full story criteria and evidence logs, [ANDROID-SPIKE.md](../ANDROID-SPIKE.md) for experiment definitions, and [ANDROID-PROPOSAL.md](../ANDROID-PROPOSAL.md) for the candidate options.

---

## Decision

Select **Candidate A — Single guarded Capacitor WebView hosting Leaf's shared `ReaderAdapter` (`epub.js`) paired with native Android (Java/Kotlin) storage, SAF, SQLite, Keystore, resource-budget, and HTTPS translation services**, provided the owner explicitly accepts the recorded hardware-coverage scope below (or defers `EA02` until Android 12 and physical tablet checks run).

### Why Candidate A over B and C

- **Candidate A passed every implemented spike boundary** on both Android 16 AVD (`leaf-bridge-api36`, API 36, `com.android.webview` `133.0.6943.137`) and a physical ARM64 phone (`Xiaomi 2306EPN60G`, Android 15 / API 35, `com.google.android.webview` `158.0.8127.92`) without forking Capacitor or `epub.js`:
  - Modern `WebViewCompat.addWebMessageListener` bridge with fail-closed startup blocking (`listener_unavailable`, `listener_registration_failed`, and legacy `addJavascriptInterface("androidBridge")` fallback all stop before loading WebView/publication content).
  - Zero bridge globals (`androidBridge`, `Capacitor`, `CapacitorCookiesAndroidInterface`, `CapacitorHttpAndroidInterface`) exposed in sandboxed `epub.js` or synthetic publication frames (`sandbox="allow-same-origin"` without `allow-scripts`).
  - Fail-closed `GuardedWebViewClient` + `DownloadListener` blocking unapproved navigation, HTTP `403` subresources, and Chromium download-pipeline attempts (`Hostile blocked downloads: 1 (total 1)`).
  - Shared desktop `ReaderAdapter` (`src/renderer/reader-adapter.ts`), `reader-location.ts`, and `validatePublicationProfile` (`src/renderer/publication-validation.ts`) run cleanly on Android in both continuous and paginated modes with zero regressions on Windows (`pnpm check` PASS; `pnpm test` 28 files / 446 tests passed).
- **Candidate B (separate trusted reader WebView) is rejected:** Adding a second WebView increases memory footprint, focus/selection routing complexity, and lifecycle synchronization with no isolation benefit because Candidate A already achieves bridge-global absence and fail-closed startup in one WebView. Retain Candidate B only as a contingency if a future Android 12 or OEM WebView build breaks `addWebMessageListener` isolation.
- **Candidate C (Kotlin UI + Readium navigator) is rejected:** Rewriting the reader engine and semantic restoration layer is unnecessary while the shared `ReaderAdapter` passes isolation, reflow, selection, TOC navigation, and pagination on physical Android 15 hardware. Storage-provider deletion ambiguity is an Android platform property and would not change under Readium.

---

## Trust Boundary and Channel Architecture

```mermaid
flowchart LR
  subgraph Native["Native Android Layer (Java / Kotlin)"]
    SAF["SAF ContentResolver / DocumentsProvider\n(read-only persistable grants, no EPUB copies)"]
    Budgets["Pre-allocation Guards\n(ArchiveBudgetScanner + BitmapFactory inJustDecodeBounds)"]
    SQLite["Transactional SQLite Store\n(library records, locators, no backup)"]
    Keystore["Android Keystore TEE\n(AES-256-GCM non-exportable keys)"]
    HTTPS["HttpsURLConnection Transport\n(Android OkHttp/Conscrypt, 5 providers,\nactive abort, no redirects)"]
  end

  subgraph Channels["Validated Native-WebView Boundaries"]
    Startup["Fail-Closed Startup Gate\n(WebViewFeature.WEB_MESSAGE_LISTENER;\nrejects legacy addJavascriptInterface)"]
    Bridge["Capacitor WebMessage Bridge\n(addWebMessageListener -> named @CapacitorPlugin intents)"]
    HttpGuard["GuardedWebViewClient + DownloadListener\n(shouldOverrideUrlLoading, shouldInterceptRequest,\nHTTP 403 default deny, download block)"]
  end

  subgraph WebView["Single Guarded WebView"]
    Shell["Trusted App Shell (https://localhost/)\n(strict CSP, ReaderAdapter, UI)"]
    Pub["Sandboxed epub.js Publication Frames\n(sandbox='allow-same-origin', no allow-scripts,\nno bridge globals, no network)"]
  end

  SAF --> Budgets --> Bridge
  Budgets -. "or session-scoped route\n(A03/A06 choice)" .-> HttpGuard
  SQLite <--> Bridge
  Keystore --> HTTPS <--> Bridge
  Startup --> Bridge
  Bridge <--> Shell
  HttpGuard <--> Shell
  Shell -- "same-origin DOM +\nephem. blob: resources" --> Pub
```

### Channel inventory and caller invariants

| Channel | Mechanism | Caller / Origin Validation | Allowed Operations |
| --- | --- | --- | --- |
| **Startup gate** | `ModernBridgeWebView` + `MainActivity` pre-load check | Native process only (before `super.load()`) | Refuses startup if `WEB_MESSAGE_LISTENER` is missing, registration fails, or legacy `addJavascriptInterface("androidBridge")` is requested; shows native error with zero WebView surface. |
| **Named plugin bridge** | `WebViewCompat.addWebMessageListener` (`MessageHandler` -> `@CapacitorPlugin`) | Trusted top-level `https://localhost` shell only; child frames rejected by `MessageHandler`; opaque `bookId`/`sessionId` validation | SAF picker/import triggers, library/checkpoint CRUD (rejecting `selectionText`/`translationText`), explicit-only translation requests/cancellations, and bounded archive-session handoff. |
| **HTTP / asset & resource guard** | `GuardedWebViewClient` (`shouldOverrideUrlLoading`, `shouldInterceptRequest`) + `DownloadListener` | Main-frame GET allowlist (`/` and `/index.html`); non-main-frame GET allowlist + local `blob:https://localhost/...`, `about:blank`/`about:srcdoc`, `data:image/*` & `data:font/*` | Serves local bundled shell assets (and, if chosen in `A06`, a single session-scoped archive stream route); denies all other schemes/hosts/paths with HTTP `403` and blocks downloads without external intents. |
| **Publication DOM channel** | `ReaderAdapter` (`epub.js`) -> sandboxed `<iframe sandbox="allow-same-origin">` | Trusted shell reads/styles frame DOM; publication frames have no `allow-scripts` and zero app bridge globals | Reflow, appearance CSS, TOC/anchor navigation, selection capture, and semantic location capture. |

### Archive-delivery choice (`A03` / `A06`)

Both bounded archive-delivery options remain valid under Candidate A and will be finalized in `A06`:
1. **Bounded binary chunk transfer** over the named plugin bridge (never whole-archive base64 JSON), or
2. **Session-scoped native resource route** inside `GuardedWebViewClient.shouldInterceptRequest` (opaque single-use session token, no arbitrary paths, no cross-session visibility, no persistent cache). If a native resource route is added in `A06`, `A01` Experiment 1 isolation checks must be re-run against that route.

---

## Candidate / Device / OS Evidence Matrix

| Experiment / Proof | Android 16 AVD (`leaf-bridge-api36`, API 36, WebView `133.0.6943.137`) | Physical Xiaomi Phone `2306EPN60G` (MT6896, 8 GB, Android 15 / API 35, WebView `158.0.8127.92`) | Physical Xiaomi Tablet `2410CRP4CG` (`SM7675`, 8 GB, `2136×3200` @ `440 dpi`, Android 16 / API 36, WebView `158.0.8127.92`) | Android <15 |
| --- | --- | --- | --- | --- |
| **A01 Isolation, hostile fixture, download block, fault modes** | **PASS** (`#run`, `#run-hostile` `blockedDownloads=1`, `listener_unavailable` & `listener_registration_failed` fault APKs, 13/13 EPUB 2/3 TOC) | **PASS** (`#run`, `#run-hostile` `blockedDownloads=1`, EPUB 2/3 continuous + EPUB 3 paginated, Sepia 22px, selection, rotation) | **PASS** (`#run`, `#run-hostile` `blockedDownloads=1`, EPUB 3 paginated, Sepia 22px, selection, clean close) | Out of scope (owner decision: Android 15+ only) |
| **A02 SAF grants, temp-grant recovery, cross-UID revocation, real `Downloads` delete** | **PASS** (cross-UID persist/reopen/release, `VIEW`/`SEND` SHA-256 recovery, provider `4/4` revoke, `downloads.documents` delete -> `SecurityException`; `30 s` reboot survived, `0 s` immediate reboot lost grant -> `STATUS_REOPEN_NO_GRANTS`) | **PASS** (cross-UID `4/4` revoke -> `denied=3`; HyperOS `downloads.documents` pick `3,506 B` -> external delete -> `persisted=false` + `SecurityException`) | **PASS** (cross-UID `4/4` revoke -> `denied=3`; HyperOS `downloads.documents` pick `3,506 B` -> external delete -> `persisted=false` + `SecurityException`) | Out of scope |
| **A02/A03 SQLite transactional erasure (`sqlite-erasure-diagnostic`)** | **PASS** (`7/7` twice, `DB_FILES: 0`, `PRIVATE_FILES: 0`) | **PASS** (`7/7` twice, `DB_FILES: 0`, `PRIVATE_FILES: 0`) | **PASS** (`7/7` twice, `DB_FILES: 0`, `PRIVATE_FILES: 0`) | Out of scope |
| **A03 Pre-allocation archive & `BitmapFactory` budget (`resource-budget-diagnostic`)** | **PASS** (`7/7` twice, `fullDecodeCalls=0` on oversized PNGs, 20-cycle heap `17.39 MB -> 17.39 MB` Pass 1 / `18.06 MB -> 18.06 MB` Pass 2) | **PASS** (`7/7` twice, `fullDecodeCalls=0`, 20-cycle ARM64 heap `32.27 MB -> 32.27 MB` Pass 1 / `32.70 MB -> 32.71 MB` Pass 2) | **PASS** (`7/7` twice, `fullDecodeCalls=0`, 20-cycle ARM64 heap `20.96 MB -> 20.98 MB` Pass 1 / `21.27 MB -> 21.28 MB` Pass 2) | Out of scope |
| **A04 Reflow, cold-launch checkpoint, explicit-only stub translation** | **PASS** (`#a04-reflow`, `#a04-checkpoint-*` cold `openBook=none`, `#a04-stub-translate`) | **PASS** (`#a04-reflow`, `#a04-checkpoint-*` cold `openBook=none`, `#a04-stub-translate`, paginated EPUB 3 `TOTAL PSS: 188,013 kB`) | **PASS** (`#a04-reflow`, `#a04-checkpoint-*` cold `openBook=none`, `#a04-stub-translate`, paginated EPUB 3 `TOTAL PSS: 217,468 kB`) | Out of scope |
| **A14 Android Keystore crypto (`credential-keystore-diagnostic`)** | **PASS** (`7/7` twice, software-backed emulator Keystore) | **PASS** (`7/7` twice, hardware `sec_level=TRUSTED_ENVIRONMENT`, `export_rejected=true`) | **PASS** (`7/7` twice, hardware `sec_level=TRUSTED_ENVIRONMENT`, `export_rejected=true`) | Out of scope |
| **A15 Active-abort HTTPS transport (`translation-transport-diagnostic`)** | **PASS** (`8/8` twice loopback `HttpsURLConnection` / Android OkHttp+Conscrypt, deadline `<=316 ms`, cancel `<=2 ms`) | **PASS** (`8/8` twice loopback `HttpsURLConnection` / Android OkHttp+Conscrypt, deadline `301–302 ms`, cancel `1 ms`) | **PASS** (`8/8` twice loopback `HttpsURLConnection` / Android OkHttp+Conscrypt, deadline `301–303 ms`, cancel `1–2 ms`) | Out of scope |
| **Offline JVM & Desktop regression suites** | **PASS**: Windows `pnpm check` + `pnpm test` (`28` files / `446` tests); `source-access-proof` `98/98`; `archive-budget-proof` `19/19`; `image-budget-proof` `13/13`; `translation-routing-proof` `44/44`; `credential-keystore-proof` `14/14`; `translation-adapter-proof` `149/149` | N/A | N/A | N/A |
| **TalkBack, 200% scaling, physical reboot, cloud/OEM providers, live 5-vendor accounts** | Synthetic AVD `30 s` reboot passed (`0 s` reboot dropped grant); others `unrun` | `unrun` (deferred to `A18`/`A20`) | `unrun` (deferred to `A18`/`A20`) | Out of scope |

---

## Storage-Provider Deletion Limits (`A02`)

Empirical testing on both Android 16 AVD and physical Xiaomi HyperOS (Android 15) shows that when a file picked via `com.android.providers.downloads.documents` is deleted from `/sdcard/Download/` and rescanned, Android drops the persisted grant (`persisted=false`) and returns `SecurityException` on both `ContentResolver.query()` and `openFileDescriptor()`. That signal is indistinguishable from permission revocation or provider state loss.

**Architecture rule:** No real or default Android `DocumentsProvider` is authorized to trigger automatic permanent erasure of library records or reading progress. Ambiguous, unavailable, or `SecurityException` states preserve the library record and saved locator and offer user recovery (re-pick or explicit **Remove from Leaf**). Permanent erasure runs only on explicit user confirmation (or exact controlled test-provider signals in unit/diagnostic proofs), invalidating active sessions atomically and restarting identical-byte re-imports at `0%`.

---

## Resource Budgets and Checkpoint Loss Bounds (`A03` / `A04`)

- **Archive & image pre-allocation enforcement:** All EPUB imports, cover extractions, and book opens pass through streaming compressed/entry/expanded bounds (`ArchiveBudgetScanner`) and `BitmapFactory(inJustDecodeBounds = true)` pixel/axis bounds before full allocation or WebView handoff. Desktop's 128 MiB compressed limit is **not** automatically adopted for Android; final frozen numeric archive/image caps remain provisional pending lowest-memory target phone profiling (or explicit owner cap selection in `A06`).
- **Measured baselines (provisional):** On physical Xiaomi `2306EPN60G` (8 GB RAM, ARM64), 20-cycle ZIP-to-PNG decode/recycle held steady at `32.27–32.71 MB` native heap, and Candidate A with a live paginated EPUB 3 open measured `188,013 kB TOTAL PSS` (`28,972 kB` Native Heap, `6,368 kB` Dalvik Heap).
- **Checkpoint launch semantics and loss bounds:**
  - **Verified semantics:** Cold launch (`savedInstanceState == null`) always opens Library (`openBook="none"`) even when a persisted reading checkpoint exists; task restoration (`savedInstanceState != null`) resumes the active book. Checkpoints exclude `selectionText` and `translationText` (enforced recursively and verified on `SharedPreferences` inspection after `#a04-checkpoint-save` -> `am force-stop`).
  - **Declared production checkpoint targets (for `A06`/`A10`):** Save debounced semantic locator checkpoints on reading settle and at a **5-second periodic interval** during active reading, plus an immediate synchronous flush on `onPause`/`onStop`, targeting a **maximum checkpoint age of <= 10 seconds** (falling back to the last persisted section-start anchor on abrupt process kill).
  - **Measurement gap:** `#a04-checkpoint-save` -> `am force-stop` verified explicit checkpoint survival across cold stop, but periodic background-flush loss under abrupt LMK eviction, screen lock, and activity recreation during continuous live reading remains **unmeasured** until `A10`/`A20` instrumentation.

---

## Pinned Toolchain, Dependencies, and Patch Record

- **Web / shared reader:** Node `24.x`, pnpm `12.5.1`, Capacitor `8.6.3` (`"resolveServiceWorkerRequests": false` in `capacitor.config.json`; **zero framework forks or patches**), `epub.js` `0.3.93` (**zero fork**), `jszip` `3.10.1`, React `18.3.1`, TypeScript `5.8.3`, Vite `6.4.4`, Zod `4.6.6`.
- **Android native toolchain:** Temurin JDK `21` (`--release 17` Java sources), Gradle `8.14.3`, Android Gradle Plugin `8.13.0`, Kotlin `2.0.21`, Android SDK Platform `36` (`minSdk 31`, `targetSdk 36`, Build-Tools `35.0.0`/`36.0.0`).
- **Transport stack:** Standard Android platform `javax.net.ssl.HttpsURLConnection` (backed by Android's `com.android.okhttp.internal.huc.HttpsURLConnectionImpl` and Conscrypt — no standalone `okhttp3` dependency required).
- **Upgrade requirement:** Repeat the `ModernBridgeWebView` modern + forced-legacy startup-guard checks whenever Capacitor or AndroidX WebKit is upgraded.

---

## Module Ownership Boundary (`EA02`–`EA04`)

- **Reused shared TypeScript modules & schema references:** `src/renderer/reader-adapter.ts`, `src/renderer/reader-location.ts`, `src/renderer/publication-validation.ts`, `src/shared/contracts.ts`, `src/shared/translation.ts`, and `tests/fixtures/cloud-*.json` conformance fixtures (verified via Windows `pnpm check` and `pnpm test` on every shared change).
- **Native Android modules (Kotlin/Java under production `android/` app):**
  - Fail-closed Capacitor host (`ModernBridgeWebView`, `GuardedWebViewClient`, startup guard, `DownloadListener` block, named plugin intents).
  - SAF source access, bounded SHA-256 content identity, and access-state classifier (`source-access-proof` / `saf-probe` designs).
  - Transactional SQLite library store (Room or direct `SQLiteOpenHelper` chosen in `A06`, backup-excluded URI/credential storage).
  - Pre-allocation archive & `BitmapFactory` resource guards (`archive-budget-proof` / `image-budget-proof` designs).
  - Android Keystore TEE credential store (`credential-keystore-proof` design) and 5-provider `HttpsURLConnection` (Android OkHttp/Conscrypt) active-abort HTTPS translation client (`translation-routing-proof` / `translation-adapter-proof` designs).

---

## Updated `EA02`–`EA05` Effort Estimates

Implementation and release qualification are estimated separately (assuming Candidate A reuse and existing accepted JVM/Android proofs):

| Phase / Epic | Scope | Estimated Effort | Notes |
| --- | --- | --- | --- |
| **`EA02` (`A06`–`A09`) Implementation** | Production Android scaffold, typed Capacitor bridge, SQLite/Room transactional store, charcoal-and-sage Home/Library shell, SAF add/open/share + deletion/revalidation | **4–6 engineering days** | Reuses `saf-probe`, `source-access-proof`, and `sqlite-erasure-diagnostic` designs. |
| **`EA03` (`A10`–`A13`) Implementation** | Guarded `ReaderAdapter` integration, pre-allocation archive/image guards, periodic checkpointing, TOC/appearance/gestures, brightness/wake/volume conveniences | **5–7 engineering days** | Reuses `reader-adapter.ts`, `archive-budget-proof`, and `image-budget-proof`. |
| **`EA04` (`A14`–`A17`) Implementation** | Keystore TEE credential persistence, 5-provider routing/transport wiring, explicit-only translation sheet & cancellation lifecycle | **3–5 engineering days** | Reuses accepted `A14`/`A15` Kotlin proofs and shared conformance fixtures. |
| **`EA05` (`A18`–`A19`) Implementation** | TalkBack/200% font scaling accessibility pass, signed personal release APK build/R8 hardening | **2–3 engineering days** | Depends on `EA02`–`EA04` UI surfaces. |
| **`EA05` (`A20`) Release Qualification** | Physical phone/tablet & Android 12 matrix, OEM/cloud provider checks, real 5-account live translation tests, sideload/upgrade checks, 11 release gates | **3–5 engineering days** | Calendar time depends on physical device and live provider-account availability. |

---

## Owner Decisions Recorded (2026-12-08)

All `A05` gate sign-offs were confirmed by the owner on 2026-12-08, unlocking `EA02` (`A06`):

1. **Architecture & hardware scope (`A05`):** **Candidate A accepted.** Minimum supported OS updated to **Android 15+ (API 35+)** (Android versions below 15 are out of scope). **Physical tablet verification** remains required and will run on the owner's physical tablet.
2. **Brief background translation policy (`A17`):** **Cancel in-flight translation on brief app switch or screen lock** (requiring explicit **Retry**; never persisted, no background service).
3. **Library & Share-to-Leaf defaults (`A07`, `A08`):** Automatic reading-state filter derivation from progress (`0%` = **To read**, `1–99%` = **Reading**, `100%` = **Finished**); after **Share to Leaf**, stay in **Library** with confirmation. (Reader-convenience control placement/defaults remain to be finalized in `A12`/`A13`.)
4. **Personal APK updates (`A19`, `A20`):** Explicit user-triggered **Check for updates** button (similar to desktop Leaf) that checks for a newer signed APK release, downloads it, and hands off to Android's package installer (with optional evaluation of zero-permission external updaters such as Obtainium).
