# Android SAF Probe (`android/saf-probe`)

Status as of 2026-12-08. Independent static review and Android 16 AVD verification passed for both debug APKs across same-UID, cross-UID persistence, `ACTION_VIEW`/`ACTION_SEND` temporary-grant recovery, provider-side cross-UID URI revocation (`revokeUriPermission`), and real system `Downloads` storage-provider pick + external deletion revalidation.

## Purpose

This module is the synthetic Android SAF picker/pipe diagnostic for the A02 source-access
feasibility experiment (Experiment 2: source access, identity and deletion).

It builds two minimal disposable Android APKs from one source tree:

- `org.leafreader.spike.saf` — the accepted same-UID diagnostic app (provider + `SafProbeActivity`).
- `org.leafreader.spike.saf.consumer` — the minimal distinct debug client added for the cross-UID
  continuation (`android/consumer` Gradle module); it runs under its own Linux UID and reuses the
  shared cross-UID consumer flow in `probe-core`.

The same-UID activity exercises these picker and read paths.

1. `ACTION_OPEN_DOCUMENT` for single and multiple (`ClipData` + single `data`) selection
   through a synthetic `DocumentsProvider` (`SafDocumentsProvider`).
2. Strict pre-validation against the exact known synthetic authority
   (`org.leafreader.spike.saf`) and canonical toy document URIs before any grant or read.
3. Read-only persistable URI grants via `takePersistableUriPermission` only when both
   `FLAG_GRANT_READ_URI_PERMISSION` and `FLAG_GRANT_PERSISTABLE_URI_PERMISSION` are offered,
   followed by confirmation of a read-only `UriPermission` (`isReadPermission() && !isWritePermission()`),
   plus an explicit action to release only synthetic diagnostic grants.
4. Worker-thread, cancellable, bounded reads (64 KiB cap with a 1-byte exact EOF probe) of
   fixed UTF-8 synthetic documents (under cap, exact 64 KiB cap, and over 64 KiB cap) served
   over a bounded async read-only `ParcelFileDescriptor` pipe with unknown size
   (`COLUMN_SIZE = null`).

It is deliberately disposable: no real books, no real library, no network/Internet or
storage permissions, no arbitrary paths, no copies of selected bytes into app data, and
diagnostics limited to fixed status tokens and integer counters.

## Shared activity and layout

- Both APKs are built from one source tree and share the single `BaseSafProbeActivity` implementation
  (`android/probe-core`) plus the shared `android/probe-core` `activity_main` layout.
- The accepted same-UID app (`org.leafreader.spike.saf`) previously carried an obsolete
  `android/app/src/main/res/layout/activity_main.xml` override that replaced the shared layout and
  omitted the cross-UID-only controls (`btn_probe_direct`, `btn_reopen_persisted`). Because
  `BaseSafProbeActivity` resolves those controls unconditionally, the override made the same-UID
  startup path dereference null buttons. The obsolete override was removed; the shared layout now
  preserves the existing behavior, including the hidden cross-app controls that the shared base hides
  through `isCrossUidConsumer()`.

## Same-UID proof boundary

Because `SafDocumentsProvider` and `SafProbeActivity` are packaged in the same APK and run
under the same Linux UID (`org.leafreader.spike.saf`), this harness provides **same-UID
proof only** of:

- `ACTION_OPEN_DOCUMENT` picker discovery and single/multi selection.
- Persistable URI permission observation (`getPersistedUriPermissions`) and diagnostic grant
  release.
- Unknown-size, non-seekable, read-only pipe streaming across under-cap, exact-cap, and
  over-cap boundaries.

It does **not** prove cross-UID URI grant enforcement, cross-UID revocation, or grant
recovery/re-pick flows (those require a distinct provider UID or real external Android
providers).

The distinct debug client APK (`org.leafreader.spike.saf.consumer`) is the cross-UID
continuation: it is a separate app under a distinct Linux UID that launches the same genuine
`ACTION_OPEN_DOCUMENT` picker flow against the same synthetic provider, so picker-issued
read-only persistable grants are exercised end-to-end across UIDs. The same-UID proof above
remains valid for the accepted provider/client packaging in `org.leafreader.spike.saf`.

## Scope and boundaries

In scope:

- Minimal Android app module with `SafDocumentsProvider` and `SafProbeActivity` (same-UID app).
- Minimal distinct debug client module (`android/consumer`) with
  `org.leafreader.spike.saf.consumer.SafConsumerProbeActivity` for cross-UID
  `ACTION_OPEN_DOCUMENT` permission checks against the synthetic provider.
- Fixed UTF-8 synthetic toy documents only (`saf-probe-toy-small`, `saf-probe-toy-exact`,
  `saf-probe-toy-over`); no real EPUBs or user library content.
- Unknown-size (`COLUMN_SIZE = null`), non-seekable, bounded async read-only pipe reads with
  a 64 KiB cap and 1-byte exact EOF probe.
- Offline debug APK build and built-manifest inspection (`aapt2`).

Out of scope (pending, intentionally not claimed here):

- Cross-UID revocation and real cross-UID provider behavior.
- Real Android providers (device storage, removable storage, cloud providers).
- Physical-device reboot, broader device coverage, and transactional storage/session deletion.

## Permissions and grants

- The built debug manifest declares **no** `uses-permission` entries (`android.permission.INTERNET`
  is explicitly removed via `tools:node="remove"`, and no storage permissions are declared).
- `android:allowBackup="false"` is set on `<application>`.
- `SafDocumentsProvider` is exported, grants URI permissions, is protected by
  `android:permission="android.permission.MANAGE_DOCUMENTS"`, and declares the
  `android.content.action.DOCUMENTS_PROVIDER` intent filter.
- The app requests read and persistable flags and persists only read access with
  `ContentResolver.takePersistableUriPermission`. Android 16 DocumentsUI also offered temporary
  write access during the runtime check. The provider accepts reads of the synthetic fixtures.
- The distinct debug client (`org.leafreader.spike.saf.consumer`) uses the shared read-only
  persistence flow and declares zero permissions. Its direct probe checks access to the three
  fixed fixture URIs and reports whether Android denies each read.
- The same-UID app also declares `SafTempShareProvider` (`android:exported=true`,
  `android:grantUriPermissions=true`, `android:authorities="org.leafreader.spike.saf.temp"`,
  `android:readPermission="android.permission.MANAGE_DOCUMENTS"`) to issue non-persistable
  temporary read-only URI grants (`FLAG_GRANT_READ_URI_PERMISSION` only) via `ACTION_VIEW` and
  `ACTION_SEND` for cross-UID recovery testing without persistence on the temp URI.
- The distinct debug client (`org.leafreader.spike.saf.consumer`) declares `ACTION_VIEW` and
  `ACTION_SEND` intent filters (`mimeType="application/epub+zip"`) plus narrowly scoped
  package-visibility `<queries>` entries for only the two synthetic authorities
  (`org.leafreader.spike.saf` and `org.leafreader.spike.saf.temp`), with no storage permissions.
  This keeps provider resolution ahead of OS permission checks, rejects untrusted authorities, and
  preserves strict `DocumentsContract.isDocumentUri` synthetic-URI validation for recovery via
  `ACTION_OPEN_DOCUMENT`.
- The provider root document summary is intentionally neutral: "Synthetic SAF probe collection; no
  real books are served."
- No app-private copy of selected bytes is made; reads stream from the pipe and are discarded.

## Access status counters

- The direct diagnostic status token is `STATUS_DIRECT_PROBE` and reports: `checked`, `persisted`,
  `temp_active`, `read_ok`, `denied`, `other_failed`, `unexplained_access`, `under_cap`, `exact_cap`,
  `over_cap`, and `bytes`.
- `temp_active` counts temporary access only when an active read grant was observed on a
  non-persisted URI; persisted URI entries are covered by `persisted` and are not temporary access.
- `temp_active` is derived from observed active grants during the run and cannot by itself prove the
  absence of overlapping accesses; it is not an overlap proof.
- A read that succeeds without any observed grant on a non-persisted URI is surfaced separately via
  the `unexplained_access` counter, without hiding the denial/error counters (`denied`,
  `other_failed`).

## Build commands (offline reproducible)

Requires JDK 21, Android SDK Platform 36, Android Build-Tools 35.0.0/36.0.0, AGP 8.13.0, and
the pinned Gradle 8.14.3 wrapper with a populated local Gradle cache. No AndroidX or Capacitor
dependencies are used.

Set `JAVA_HOME` (JDK 21) and `ANDROID_HOME` (Android SDK 36), then run the helper script from
`android/saf-probe`:

```powershell
$env:JAVA_HOME = "<path-to-jdk-21>"
$env:ANDROID_HOME = "<path-to-android-sdk>"
.\scripts\build.ps1
```

Or pass `-JavaHome` explicitly:

```powershell
$env:ANDROID_HOME = "<path-to-android-sdk>"
.\scripts\build.ps1 -JavaHome "<path-to-jdk-21>"
```

Or invoke the Gradle wrapper directly from `android/saf-probe/android`:

```powershell
$env:JAVA_HOME = "<path-to-jdk-21>"
$env:ANDROID_HOME = "<path-to-android-sdk>"
.\gradlew.bat --no-daemon --offline :app:assembleDebug :consumer:assembleDebug
```

The debug APKs are written to:

- `android/saf-probe/android/app/build/outputs/apk/debug/app-debug.apk` (`org.leafreader.spike.saf`).
- `android/saf-probe/android/consumer/build/outputs/apk/debug/consumer-debug.apk`
  (`org.leafreader.spike.saf.consumer`).

## Verification status

- **Offline debug build of both APKs (JDK 21 + Android SDK 36 + Gradle 8.14.3)**: **passed** on 2026-12-07
  (extended from the prior single-APK build to both APKs; re-run after the independent-review fixes).
  - Command: `.\scripts\build.ps1 -JavaHome "<path-to-jdk-21>"`
    with `ANDROID_HOME=<path-to-android-sdk>`
    (`--no-daemon --offline :app:assembleDebug :consumer:assembleDebug`).
  - Result: `BUILD SUCCESSFUL in 57s`, 84 actionable tasks: 21 executed, 63 up-to-date (fix-driven
    recompile of `:probe-core` and `:app`, consumer manifest merge, resource merges).
  - Outputs: `app-debug.apk` (65,509 bytes, SHA-256
    `42E09024219591CE0A1703707ACE19EFC4EFBCEF13E6B966DBA6CF288BDDAE83`) and
    `consumer-debug.apk` (67,669 bytes, SHA-256
    `2949309973D187EDF0DAEC2D44E923931C2E7449A45E29A3F6E34A99C0346E6E`).
- **Built APK badging and manifest inspection (`aapt2` 36.0.0)**: **passed** on 2026-12-07 (this step
  extended the prior inspection to both APKs, and re-inspected after the independent-review fixes).
  - Commands: `aapt2 dump badging <apk>` and `aapt2 dump xmltree --file AndroidManifest.xml <apk>`;
    `aapt2 dump resources <apk>` for layout/ID resolution.
  - Verified for both APKs:
    - Debug package: `org.leafreader.spike.saf` / `org.leafreader.spike.saf.consumer`,
      `versionCode=1`, `versionName=1.0`, `minSdkVersion=31`, `targetSdkVersion=36`,
      `compileSdkVersion=36`, `android:debuggable=true` (`application-debuggable`).
    - Requested permissions: none (zero `uses-permission` elements in both built manifests).
    - Backup disabled: `android:allowBackup=false`.
    - Same-UID app still declares the protected synthetic provider
      (`org.leafreader.spike.saf.SafDocumentsProvider`, `android:exported=true`,
      `android:grantUriPermissions=true`, `android:authorities="org.leafreader.spike.saf"`,
      `android:permission="android.permission.MANAGE_DOCUMENTS"`, and
      `<action android:name="android.content.action.DOCUMENTS_PROVIDER" />` providing
      `document-provider`).
    - Consumer app declares exactly one narrowly scoped package-visibility `<queries>` entry with the
      single provider authority `android:authorities="org.leafreader.spike.saf"` (package visibility
      only, no permission); no provider is declared under `<application>`.
    - Rebuilt app layout: `aapt2 dump resources` resolves `layout/activity_main` containing the
      control ids `btn_probe_direct`, `btn_pick_single`, `btn_pick_multi`, `btn_reopen_persisted`,
      `btn_release_grants`, `tv_scope_note`, and `tv_status`; the shared layout is used by both APKs
      after the obsolete same-UID app override was removed.
- **Independent re-review and Android 16 runtime** passed on `leaf-bridge-api36` (API 36,
  build `BE2A.250530.026.D1`) for the hashes above. The two apps ran as distinct UIDs.
  The consumer got three permission denials before any pick. Genuine DocumentsUI single
  and multi pick confirmed persisted read-only grants and fixed-size counters for pipe reads
  under, at, and over the 64 KiB cap. Cancellation created no grants.
- **Process restart and grant release** passed. `dumpsys activity permissions` showed the
  picker-owned temporary read/write mask and the read-only persisted mask. A force-stop and
  cold relaunch left only persisted read access, and the 103-byte fixture reopened. Release
  after cold relaunch left zero grants. Release in the picking activity left three temporary
  grants with successful reads until force-stop. Direct reads were denied after both kinds of
  cleanup, with zero generic read errors or unexplained successes.
- **Full guest reboot on the same Android 16 AVD.** Immediately rebooting after the picker
  returned and Android reported a persisted read grant lost that grant. The apps remained
  installed, the kernel boot ID changed, and the consumer reported no persisted access.
  Re-picking and waiting 30 seconds before a second reboot preserved the read-only grant
  with no temporary access. Reopen, release, and direct denial passed after the second reboot.
  Preserve the record and progress when the grant is missing and recover access by re-picking.
- **Same-UID regression** passed for launcher, hidden cross-app controls, picker cancel, single
  and multi pick, all three byte boundaries, persisted grant release, and cleanup. Both credential-
  protected private app directories contained zero files after the run.
- **2026-12-08 Temporary-grant `ACTION_VIEW` / `ACTION_SEND` & content-matched re-pick recovery
  (`SafTempShareProvider`, `SafToyCatalog`):**
  - Offline debug build passed (`BUILD SUCCESSFUL in 19s`, JDK 21 + Android SDK 36 + Gradle 8.14.3):
    `app-debug.apk` (69,321 bytes, SHA-256
    `19FC21D8C84206D1DBEC5724BA54F9F0A6C6DBF418107EA5AE6043E2698A7C35`) and `consumer-debug.apk`
    (79,825 bytes, SHA-256 `4FFB1F50972ECD317E3EEC6BBAB958A2D3AD7609F1B987DCCF36A4E01B5F52D0`).
  - `aapt2` manifest/resource inspection confirmed zero `uses-permission`, `allowBackup=false`,
    `SafTempShareProvider` (`org.leafreader.spike.saf.temp`), consumer `VIEW`/`SEND` intent filters
    and two-authority `<queries>`, and all recovery/sender controls (`btn_send_temp_view`,
    `btn_send_temp_send`, `btn_probe_temp`, `btn_recover_repick`) in shared `activity_main`.
  - Independent read-only review (`opencode/big-pickle`) returned **`ACCEPT`** (0 blockers, 0 majors).
  - Android 16 AVD (`leaf-bridge-api36`, API 36) cross-UID verification passed end-to-end: distinct
    UIDs (`10156` / `10157`); baseline direct-probe denials across both doc and temp URIs; both
    `ACTION_VIEW` and `ACTION_SEND` temporary read-only grants (`offered_read=1`,
    `offered_persistable=0`, `persisted=0`, `needs_repick=1`, 103 bytes); mismatch rejection on
    `Saf Probe Toy Exact 64KiB.epub` without persisting (`persisted=0x0` in `dumpsys activity
    permissions`); cancel preserves pending recovery; matching single-pass SHA-256 `ACTION_OPEN_DOCUMENT`
    re-pick persists `org.leafreader.spike.saf` document grant (`temp_persisted=0`); `force-stop` and
    cold relaunch (`PID` `3233 -> 3918` on VIEW, `3918 -> 4353` on SEND) drops temporary access,
    denies direct temp URIs, and reopens the persisted document grant; release leaves zero grants;
    untrusted incoming `VIEW`/`SEND` URIs are rejected; same-UID single pick/release passes; zero
    files exist in either credential-protected app-private directory. Evidence under
    [`release-artifacts/android-spike/a02-temp-grant-recovery-2026-12-08/`](../../release-artifacts/android-spike/a02-temp-grant-recovery-2026-12-08/).

## Distinct cross-UID debug client (`org.leafreader.spike.saf.consumer`)

This step finished the isolated A02 cross-app SAF diagnostic draft by adding the minimal
distinct debug client APK/UID that was still missing:

- New Gradle module `android/consumer` (`com.android.application`, namespace and
  applicationId `org.leafreader.spike.saf.consumer`, minSdk 31 / targetSdk 36 / compileSdk 36,
  versionCode 1 / versionName 1.0, debug build type) depending on `:probe-core`.
- New launchable activity `org.leafreader.spike.saf.consumer.SafConsumerProbeActivity` extending
  the shared `BaseSafProbeActivity`, overriding `isCrossUidConsumer()` to return `true`.
- New manifest (`android/consumer/src/main/AndroidManifest.xml`): no `uses-permission`, no
  provider under `<application>`, no `android:allowBackup` change, exported launcher activity only,
  plus the narrow package-visibility `<queries><provider android:authorities="org.leafreader.spike.saf" />
  </queries>` entry.
- New local resources: `@string/app_name` (`Saf Probe Consumer`) and `@mipmap/ic_launcher`.
- `android/saf-probe/android/settings.gradle` already expected `:consumer`; the module now exists.

Decision rationale: the accepted same-UID app (`org.leafreader.spike.saf`) already contained the
provider, the strict synthetic URI pre-validation, the read-only persistable grant flow, the
bounded pipe reads and cleanup. The missing piece for the A02 cross-app continuation was a client
that runs under a *distinct* Linux UID while reusing that proven flow, so the change is additive
(new module + one-line activity override) instead of a rewrite.

`BaseSafProbeActivity` implements the following cross-UID consumer flow.

1. **Persistable read-only selection**: launch `ACTION_OPEN_DOCUMENT` with
   `CATEGORY_OPENABLE`, type `application/epub+zip`, flags
   `FLAG_GRANT_READ_URI_PERMISSION | FLAG_GRANT_PERSISTABLE_URI_PERMISSION` (plus
   `EXTRA_ALLOW_MULTIPLE` for the multi button). On result: bounded selection extraction
   (`raw`, `valid`, `rejected`, `capped`), strict validation of the exact synthetic authority
   `org.leafreader.spike.saf` + canonical toy document URIs, read-grant/persistable-offer checks,
   `takePersistableUriPermission`, read-only persisted permission confirmation, and fixed-output
   status tokens (`STATUS_PICKER_LAUNCHED`, `STATUS_PICKER_UNAVAILABLE`, `STATUS_CANCELLED`,
   `STATUS_NO_URI`, `STATUS_REJECTED_URI`, `STATUS_NO_READ_GRANT`, `STATUS_WORKING`,
   `STATUS_DONE`, `STATUS_WORKER_UNAVAILABLE`).
2. **Reopen from persisted synthetic grant after restarting the client**: after a client process
   restart, `ContentResolver.getPersistedUriPermissions()` yields the persisted read-only grant and
   the bounded pipe read is retried (`STATUS_REOPEN_NO_GRANTS`, `STATUS_REOPEN_DONE`).
3. **Release and report access status after the system's temporary grant has ended**:
   `releasePersistableUriPermission` releases only synthetic diagnostic grants, then the cross-UID
   release report counts persisted remaining and still-active temporary grants
   (`STATUS_GRANTS_RELEASED`).

All reads remain worker-thread, cancellable, bounded (64 KiB cap with 1-byte exact EOF probe) and
cleaned up; no bytes are copied and no permission bypass or exploit path is used.

## Changed files, commands, results, and runtime steps (this session)

- Changed files (all inside the isolated T3 worktree; no edits to the sibling spike or main
  checkout):
  - Added `android/saf-probe/android/consumer/build.gradle`
  - Added `android/saf-probe/android/consumer/proguard-rules.pro`
  - Added `android/saf-probe/android/consumer/src/main/AndroidManifest.xml`
  - Added `android/saf-probe/android/consumer/src/main/java/org/leafreader/spike/saf/consumer/SafConsumerProbeActivity.java`
  - Added `android/saf-probe/android/consumer/src/main/res/values/strings.xml`
  - Added `android/saf-probe/android/consumer/src/main/res/mipmap-mdpi/ic_launcher.xml`
  - Confirmed `android/saf-probe/android/settings.gradle` already contained `include ':consumer'`
    (no edit made; the module now resolves)
  - Updated `android/saf-probe/scripts/build.ps1` (build both APKs)
  - Updated `android/saf-probe/README.md`
  - Removed obsolete `android/saf-probe/android/app/src/main/res/layout/activity_main.xml` (shared
    probe-core layout is now used; cross-UID-only controls are hidden via `isCrossUidConsumer()`).
  - Updated `android/saf-probe/android/consumer/src/main/AndroidManifest.xml` (narrow
    `<queries><provider android:authorities="org.leafreader.spike.saf" /></queries>`).
  - Updated `android/saf-probe/android/probe-core/src/main/java/org/leafreader/spike/saf/core/BaseSafProbeActivity.java`
    (direct-diagnostic temporary-access accounting plus separate `unexplained_access` counter).
  - Updated `android/saf-probe/android/app/src/main/java/org/leafreader/spike/saf/SafDocumentsProvider.java`
    (neutral provider root summary).
- Decision rationale: additive new `:consumer` application module over the accepted same-UID app;
  the independent-review fixes were scoped to the shared activity/layout override, consumer package
  visibility, direct-diagnostic accounting, and documentation only.
- Exact commands/results (offline, no network, no ADB/emulator, no real files/books):
  - `.\scripts\build.ps1 -JavaHome "<path-to-jdk-21>"` with
    `ANDROID_HOME=<path-to-android-sdk>` from `android/saf-probe`
    (`--no-daemon --offline :app:assembleDebug :consumer:assembleDebug`):
    `BUILD SUCCESSFUL in 57s`, 84 actionable tasks: 21 executed, 63 up-to-date.
  - `.\gradlew.bat --no-daemon --offline :app:assembleDebug :consumer:assembleDebug` from
    `android/saf-probe/android` with `JAVA_HOME=<path-to-jdk-21>`,
    `ANDROID_HOME=<path-to-android-sdk>`:
    `BUILD SUCCESSFUL in 57s`, 84 actionable tasks: 21 executed, 63 up-to-date.
  - Outputs: `android/saf-probe/android/app/build/outputs/apk/debug/app-debug.apk` (65,509 bytes,
    SHA-256 `42E09024219591CE0A1703707ACE19EFC4EFBCEF13E6B966DBA6CF288BDDAE83`, package
    `org.leafreader.spike.saf`) and `android/saf-probe/android/consumer/build/outputs/apk/debug/consumer-debug.apk`
    (67,669 bytes, SHA-256 `2949309973D187EDF0DAEC2D44E923931C2E7449A45E29A3F6E34A99C0346E6E`, package
    `org.leafreader.spike.saf.consumer`).
  - `aapt2 dump badging` + `aapt2 dump xmltree --file AndroidManifest.xml` on both APKs and
    `aapt2 dump resources` for the rebuilt app APK (aapt2 36.0.0):
    - Consumer manifest now contains the single narrow `<queries>` provider entry
      (`android:authorities="org.leafreader.spike.saf"`) and no permission/provider; the accepted
      same-UID app manifest is unchanged (no `uses-permission`, protected synthetic provider with
      `grantUriPermissions=true` + `MANAGE_DOCUMENTS`, no backup, exported launcher activity).
    - Rebuilt app layout resolves all control ids from the shared probe-core layout
      (`btn_probe_direct`, `btn_pick_single`, `btn_pick_multi`, `btn_reopen_persisted`,
      `btn_release_grants`, `tv_scope_note`, `tv_status`).
- Baseline runtime steps from the build handoff.
  1. Install both APKs on a disposable Android SDK 36 emulator (system image `android-36`, standard
     debug signing, distinct application IDs).
  2. Launch the same-UID app (`org.leafreader.spike.saf`), start `ACTION_OPEN_DOCUMENT` picker,
     select one toy document, confirm read-only persisted grant, then release.
  3. Relaunch/restart the distinct client (`org.leafreader.spike.saf.consumer`), run its
     `ACTION_OPEN_DOCUMENT` picker flow, observe fixed-output status tokens, restart the client
     before reopen, then release and observe post-release status.
  4. Record honest `pass / fail / unrun` outcomes and unresolved platform semantics; no real books,
     no network, no permission bypass.

## A02 cross-UID revocation and real system-provider probe (2026-12-08)

- **Build and review:** Updated `probe-core` (`BaseSafProbeActivity.java`, `activity_main.xml`, `strings.xml`) with provider-side `btn_revoke_doc_grants` (`revokeUriPermission` on root and all 3 synthetic doc URIs) and consumer-side `btn_probe_system_provider` / `btn_revalidate_external` (`ACTION_OPEN_DOCUMENT` without `EXTRA_INITIAL_URI`, reporting only sanitized authority labels, persistence state, query/open outcomes, byte count, and 8-char SHA-256 prefix without logging URIs or display names). Clean offline `:probe-core:clean :app:clean :consumer:clean :app:assembleDebug :consumer:assembleDebug` passed (`BUILD SUCCESSFUL in 15s`, 87 tasks): `app-debug.apk` SHA-256 `E0C0E2AD6026A54459989C47149ED55CC9A47C0C8D0C695C40060C74541D50C9`, `consumer-debug.apk` SHA-256 `147B1A913FF8364E80D866F7F4AFDE620EB04D2C0C56C54624D4B1B0B708BE27`; `aapt2` verified `minSdk=31`, `targetSdk=36`, zero `uses-permission`, and `allowBackup=false`. Independent read-only review (`antigravity/gemini-4-hydrogen`) returned `ACCEPT`.
- **Android 16 AVD (`leaf-bridge-api36`, API 36) runtime results:**
  - **Cross-UID provider revocation:** After consumer picked and persisted `Saf Probe Toy Small.epub` (`persisted=1`, `read_ok=1`, `bytes=103`), provider `btn_revoke_doc_grants` returned `providerRevoke=OK targets=4 revokedCount=4 denied=0 errors=0 roles=root,small,exact,over`; force-stopping and cold-relaunching consumer yielded `STATUS_REOPEN_NO_GRANTS persisted=0 temp_active=0 skipped=0` and `STATUS_DIRECT_PROBE checked=3 persisted=0 read_ok=0 denied=3 unexplained_access=0`.
  - **Real system-provider pick + external deletion:** Picking `/sdcard/Download/leaf-a02-probe.epub` via system DocumentsUI Downloads returned `externalProbe=ok authority=com.android.providers.downloads.documents persistableAttempt=taken persisted=true query=ok open=ok bytes=3506 sha256Prefix=6f890cab`. Deleting the file on disk and triggering media scan produced `externalRevalidate=security_exception authority=com.android.providers.downloads.documents persisted=false query=security_exception open=security_exception bytes=0 sha256Prefix=none` both immediately and after `force-stop` cold relaunch; `btn_release_grants` cleared state (`external_uri_cleared=1`) with zero consumer private files.

## A02 remainder

A02 still requires physical-device coverage across OEM internal storage, removable/cloud providers, Android 12 baseline, and physical-device reboot. Refer to the Android delivery ledger in the spike checkout for evidence and gate status.
