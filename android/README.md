# Android development

This directory is the workspace for Leaf's Android feasibility prototype and, if it passes, the Android application.

Start with the document relevant to the task:

- [Product requirements](../docs/product/ANDROID-REQUIREMENTS.md): scope, user-facing behavior, owner decisions and open product questions.
- [Architecture proposal](../docs/architecture/ANDROID-PROPOSAL.md): framework options, code reuse, native services, delivery planning and feasibility gates.
- [Delivery backlog and evidence](../docs/product/epics/ANDROID-DELIVERY.md) records current milestones, checks, and open gates.
- [Architecture spike plan](../docs/architecture/ANDROID-SPIKE.md): ordered experiments, pass/fail criteria, evidence and host/engine selection.

Keep those documents as the source of truth instead of copying their contents here.

The [Candidate A diagnostic](candidate-a/README.md) checks Capacitor with synthetic HTML and a bundled EPUB opened through Leaf's reader adapter. On the Android 16 emulator, the modern connection worked and the startup guard blocked the forced legacy connection before loading the reader. Broader reader and isolation tests and architecture selection remain pending.

The [verification runner](testing/verify-candidate-a.ps1) repeats this check on an already-running disposable emulator. From the repository root, use the SDK's `adb` and `aapt2`:

```powershell
& 'android/testing/verify-candidate-a.ps1' `
  -Serial 'emulator-5564' -ExpectedAvd 'leaf-bridge-api36' `
  -AdbPath "$env:ANDROID_HOME/platform-tools/adb.exe" `
  -Aapt2Path "$env:ANDROID_HOME/build-tools/35.0.0/aapt2.exe" `
  -ModernApkPath 'android/candidate-a/android/app/build/outputs/apk/debug/app-debug.apk'
```

Provide `-ForcedLegacyApkPath` with the separately built diagnostic APK to check the native startup warning and restore the modern build afterward. The runner checks the AVD and debug app ID before installing. Both configurations passed on the Android 16 test emulator, and an incorrect AVD name was refused before installation.

Independent review tightened the runner to require results from both synthetic frames, bound subprocess output collection, ignore stale UI snapshots, and verify that the modern diagnostic opens again after restoration. The updated runner passed both scenarios on Android 16.
