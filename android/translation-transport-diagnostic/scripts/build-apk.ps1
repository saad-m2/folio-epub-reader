param(
    [string]$ProofDir = "",
    [string]$GradleWrapper = "",
    [string]$JavaHome = "",
    [string]$AndroidSdk = "",
    [switch]$Online
)

$ErrorActionPreference = "Continue"

$projectDir = (Resolve-Path (Join-Path $PSScriptRoot "..")).Path

if ([string]::IsNullOrWhiteSpace($JavaHome)) {
    if ($env:JAVA_HOME) {
        $JavaHome = $env:JAVA_HOME
    } else {
        $JavaHome = Join-Path $env:LOCALAPPDATA "LeafAndroidSpike\jdk-21.0.13.1+2"
    }
}

if ([string]::IsNullOrWhiteSpace($AndroidSdk)) {
    if ($env:ANDROID_HOME) {
        $AndroidSdk = $env:ANDROID_HOME
    } elseif ($env:ANDROID_SDK_ROOT) {
        $AndroidSdk = $env:ANDROID_SDK_ROOT
    } else {
        $AndroidSdk = Join-Path $env:LOCALAPPDATA "LeafAndroidSpike\sdk"
    }
}

if (-not $env:GRADLE_USER_HOME) {
    $env:GRADLE_USER_HOME = Join-Path $env:USERPROFILE ".gradle"
}

if ([string]::IsNullOrWhiteSpace($ProofDir)) {
    if ($env:LEAF_TRANSLATION_ADAPTER_PROOF_DIR) {
        $ProofDir = $env:LEAF_TRANSLATION_ADAPTER_PROOF_DIR
    } else {
        $ProofDir = Join-Path (Split-Path $projectDir -Parent) "translation-adapter-proof"
    }
}

if ([string]::IsNullOrWhiteSpace($GradleWrapper)) {
    $GradleWrapper = Join-Path (Split-Path $projectDir -Parent) "translation-routing-proof\gradlew.bat"
}

$keytool = Join-Path $JavaHome "bin\keytool.exe"
$rawDir = Join-Path $projectDir "app\src\main\res\raw"
$validKeystore = Join-Path $rawDir "loopback_valid.p12"
$wrongHostKeystore = Join-Path $rawDir "loopback_wrong_host.p12"
$keystorePassword = "leaf-diag-loopback"

foreach ($check in @(
    @{ Name = "JDK"; Path = (Join-Path $JavaHome "bin\java.exe") },
    @{ Name = "JDK keytool"; Path = $keytool },
    @{ Name = "Android SDK platform 36"; Path = (Join-Path $AndroidSdk "platforms\android-36\android.jar") },
    @{ Name = "translation-adapter-proof transport"; Path = (Join-Path $ProofDir "src\main\kotlin\org\leafreader\translation\adapters\HttpsProviderTransport.kt") },
    @{ Name = "Gradle wrapper"; Path = $GradleWrapper }
)) {
    if ([string]::IsNullOrWhiteSpace($check.Path) -or -not (Test-Path $check.Path)) {
        throw "Required tool/source not found ($($check.Name)). Check the build arguments."
    }
}

New-Item -ItemType Directory -Force -Path $rawDir | Out-Null

if (-not (Test-Path $validKeystore)) {
    Write-Output "Generating loopback_valid.p12..."
    & $keytool -genkeypair -alias loopback -keyalg RSA -keysize 2048 -storetype PKCS12 `
        -keystore $validKeystore -storepass $keystorePassword -keypass $keystorePassword `
        -dname "CN=127.0.0.1" -ext "SAN=ip:127.0.0.1,dns:localhost" -validity 3650 2>&1 | ForEach-Object { "$_" }
    if ($LASTEXITCODE -ne 0) { throw "keytool failed for loopback_valid.p12" }
}

if (-not (Test-Path $wrongHostKeystore)) {
    Write-Output "Generating loopback_wrong_host.p12..."
    & $keytool -genkeypair -alias loopback -keyalg RSA -keysize 2048 -storetype PKCS12 `
        -keystore $wrongHostKeystore -storepass $keystorePassword -keypass $keystorePassword `
        -dname "CN=wrong.invalid" -ext "SAN=dns:wrong.invalid" -validity 3650 2>&1 | ForEach-Object { "$_" }
    if ($LASTEXITCODE -ne 0) { throw "keytool failed for loopback_wrong_host.p12" }
}

$env:JAVA_HOME = (Resolve-Path $JavaHome).Path
$env:ANDROID_HOME = (Resolve-Path $AndroidSdk).Path
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$resolvedProofDir = (Resolve-Path $ProofDir).Path

$gradleArgs = @(
    "-p", $projectDir,
    ":app:assembleDebug",
    "-PtranslationAdapterProofDir=$resolvedProofDir",
    "--no-daemon"
)
if (-not $Online) {
    $gradleArgs += "--offline"
}

Write-Output "Building A15 Transport diagnostic APK..."
Write-Output "  GRADLE_USER_HOME=$($env:GRADLE_USER_HOME)"
Write-Output "  JAVA_HOME=$($env:JAVA_HOME)"
Write-Output "  ANDROID_HOME=$($env:ANDROID_HOME)"
Write-Output "  ProofDir=$resolvedProofDir"

& $GradleWrapper @gradleArgs 2>&1 | ForEach-Object { $_.ToString() }
if ($LASTEXITCODE -ne 0) {
    throw "Gradle assembleDebug failed with exit code $LASTEXITCODE"
}

$apkPath = Join-Path $projectDir "app\build\outputs\apk\debug\app-debug.apk"
if (-not (Test-Path $apkPath)) {
    throw "Expected debug APK not found at: $apkPath"
}

$hash = (Get-FileHash -Path $apkPath -Algorithm SHA256).Hash
Write-Output "APK built: $apkPath"
Write-Output "APK SHA256: $hash"

$aapt2 = Join-Path $env:ANDROID_HOME "build-tools\35.0.0\aapt2.exe"
if (-not (Test-Path $aapt2)) {
    $aapt2 = Join-Path $env:ANDROID_HOME "build-tools\36.0.0\aapt2.exe"
}
if (-not (Test-Path $aapt2)) {
    throw "Android SDK aapt2 is required to verify the diagnostic APK."
}

Write-Output ""
Write-Output "Verifying APK manifest properties via aapt2..."

$perms = & $aapt2 dump permissions $apkPath
if ($LASTEXITCODE -ne 0) {
    throw "aapt2 dump permissions failed"
}
$usesPerms = @($perms | Where-Object { $_ -match "uses-permission" })
if ($usesPerms.Count -ne 1 -or -not ($usesPerms[0] -match "android\.permission\.INTERNET")) {
    throw "Expected ONLY android.permission.INTERNET. Got: $($usesPerms -join '; ')"
}
Write-Output "  Permissions: ONLY android.permission.INTERNET (verified)"

$xmlTree = & $aapt2 dump xmltree $apkPath --file AndroidManifest.xml
if ($LASTEXITCODE -ne 0) {
    throw "aapt2 dump xmltree failed"
}

$allowBackupFalse = ($xmlTree | Select-String -Pattern "allowBackup.*=false").Count -gt 0
if (-not $allowBackupFalse) {
    throw "Expected android:allowBackup=false in merged AndroidManifest.xml"
}
Write-Output "  allowBackup=false: verified"

$usesCleartextFalse = ($xmlTree | Select-String -Pattern "usesCleartextTraffic.*=false").Count -gt 0
if (-not $usesCleartextFalse) {
    throw "Expected android:usesCleartextTraffic=false in merged AndroidManifest.xml"
}
Write-Output "  usesCleartextTraffic=false: verified"

foreach ($attribute in @("fullBackupContent", "dataExtractionRules")) {
    if (-not ($xmlTree | Select-String -SimpleMatch $attribute)) {
        throw "Expected backup policy attribute in merged AndroidManifest.xml: $attribute"
    }
    Write-Output "  ${attribute}: present (verified)"
}

$badging = & $aapt2 dump badging $apkPath
if ($LASTEXITCODE -ne 0) {
    throw "aapt2 dump badging failed"
}
if (-not ($badging -match "^package: name='org\.leafreader\.diagnostic\.transport\.debug'")) {
    throw "Expected package org.leafreader.diagnostic.transport.debug"
}
Write-Output "  package=org.leafreader.diagnostic.transport.debug: verified"
if (-not ($badging -match "^application-debuggable")) {
    throw "Expected application-debuggable"
}
Write-Output "  application-debuggable: verified"

foreach ($line in ($badging | Select-Object -First 5)) {
    Write-Output "  $line"
}

