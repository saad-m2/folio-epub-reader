# Android SAF Probe (`android/saf-probe`)

Status: offline debug build and built-manifest inspection verified on 2026-12-07; emulator/device runtime verification pending.

## Purpose

This module is the synthetic Android SAF picker/pipe diagnostic for the A02 source-access
feasibility experiment (Experiment 2: source access, identity and deletion).

It builds a minimal disposable Android app (`org.leafreader.spike.saf`) that exercises:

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

## Scope and boundaries

In scope:

- Minimal Android app module with `SafDocumentsProvider` and `SafProbeActivity`.
- Fixed UTF-8 synthetic toy documents only (`saf-probe-toy-small`, `saf-probe-toy-exact`,
  `saf-probe-toy-over`); no real EPUBs or user library content.
- Unknown-size (`COLUMN_SIZE = null`), non-seekable, bounded async read-only pipe reads with
  a 64 KiB cap and 1-byte exact EOF probe.
- Offline debug APK build and built-manifest inspection (`aapt2`).

Out of scope (pending, intentionally not claimed here):

- Cross-UID grant enforcement, revocation, and recovery/re-pick flows.
- `ACTION_VIEW` / `ACTION_SEND` entry points.
- Real Android providers (device storage, removable storage, cloud providers).
- Lifecycle, reboot, process-death grant persistence, storage/session deletion.
- Emulator/device runtime verification and independent review.

## Permissions and grants

- The built debug manifest declares **no** `uses-permission` entries (`android.permission.INTERNET`
  is explicitly removed via `tools:node="remove"`, and no storage permissions are declared).
- `android:allowBackup="false"` is set on `<application>`.
- `SafDocumentsProvider` is exported, grants URI permissions, is protected by
  `android:permission="android.permission.MANAGE_DOCUMENTS"`, and declares the
  `android.content.action.DOCUMENTS_PROVIDER` intent filter.
- The only grant surface used is the read-only persistable URI grant
  (`Intent.FLAG_GRANT_READ_URI_PERMISSION` + `Intent.FLAG_GRANT_PERSISTABLE_URI_PERMISSION` +
  `ContentResolver.takePersistableUriPermission`).
- No app-private copy of selected bytes is made; reads stream from the pipe and are discarded.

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
.\gradlew.bat --no-daemon --offline :app:assembleDebug
```

The debug APK is written to:
`android/saf-probe/android/app/build/outputs/apk/debug/app-debug.apk`.

## Verification status

- **Offline debug build (JDK 21 + Android SDK 36 + Gradle 8.14.3)**: **passed** on 2026-12-07.
  - Command: `.\scripts\build.ps1 -JavaHome "<JDK21>"` with `ANDROID_HOME` pointed at local SDK 36 (`--no-daemon --offline :app:assembleDebug`).
  - Result: `BUILD SUCCESSFUL in 16s`, output `app-debug.apk` (39,427 bytes).
- **Built APK badging and manifest inspection (`aapt2` 36.0.0)**: **passed** on 2026-12-07.
  - Commands: `aapt2 dump badging <apk>` and `aapt2 dump xmltree --file AndroidManifest.xml <apk>`.
  - Verified:
    - Debug package: `org.leafreader.spike.saf`, `versionCode=1`, `versionName=1.0`,
      `minSdkVersion=31`, `targetSdkVersion=36`, `compileSdkVersion=36`,
      `android:debuggable=true` (`application-debuggable`).
    - Requested permissions: none (zero `uses-permission` elements in built manifest).
    - Backup disabled: `android:allowBackup=false`.
    - Provider protected and discoverable: `org.leafreader.spike.saf.SafDocumentsProvider`
      with `android:exported=true`, `android:grantUriPermissions=true`,
      `android:authorities="org.leafreader.spike.saf"`,
      `android:permission="android.permission.MANAGE_DOCUMENTS"`, and
      `<action android:name="android.content.action.DOCUMENTS_PROVIDER" />`
      (`provides-component:'document-provider'`).
- **Emulator/device runtime picker/grant/pipe verification**: **not run** in this step
  (separate A01 runtime testing is ongoing; A02 runtime verification and independent review
  follow).

## A02 remainder

The remaining A02 work is tracked against the source-access slice and the delivery backlog:
emulator/device runtime verification, cross-UID / real providers, persisted grants across
restart/reboot, no-copy/real stream evidence, same-stream integration, transactional
erasure/session invalidation/late-write rejection, and independent review.
