param(
    [string]$ArchiveBudgetProofDir = "",
    [string]$ImageBudgetProofDir = "",
    [string]$GradleWrapper = "",
    [string]$JavaHome = "",
    [string]$AndroidSdk = "",
    [string]$GradleUserHome = "",
    [switch]$Online
)

$ErrorActionPreference = "Stop"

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

if ([string]::IsNullOrWhiteSpace($GradleUserHome)) {
    if ($env:GRADLE_USER_HOME) {
        $GradleUserHome = $env:GRADLE_USER_HOME
    } else {
        $GradleUserHome = Join-Path $env:LOCALAPPDATA "LeafAndroidSpike\gradle"
    }
}

if ([string]::IsNullOrWhiteSpace($ArchiveBudgetProofDir)) {
    if ($env:LEAF_ARCHIVE_BUDGET_PROOF_DIR) {
        $ArchiveBudgetProofDir = $env:LEAF_ARCHIVE_BUDGET_PROOF_DIR
    } else {
        $ArchiveBudgetProofDir = Join-Path (Split-Path $projectDir -Parent) "archive-budget-proof"
    }
}

if ([string]::IsNullOrWhiteSpace($ImageBudgetProofDir)) {
    if ($env:LEAF_IMAGE_BUDGET_PROOF_DIR) {
        $ImageBudgetProofDir = $env:LEAF_IMAGE_BUDGET_PROOF_DIR
    } else {
        $ImageBudgetProofDir = Join-Path (Split-Path $projectDir -Parent) "image-budget-proof"
    }
}

if ([string]::IsNullOrWhiteSpace($GradleWrapper)) {
    $GradleWrapper = Join-Path (Split-Path $projectDir -Parent) "candidate-a\android\gradlew.bat"
}

foreach ($check in @(
    @{ Name = "JDK"; Path = (Join-Path $JavaHome "bin\java.exe") },
    @{ Name = "Android SDK platform 36"; Path = (Join-Path $AndroidSdk "platforms\android-36\android.jar") },
    @{ Name = "archive-budget-proof scanner"; Path = (Join-Path $ArchiveBudgetProofDir "src\org\leafreader\spike\archivebudget\ArchiveBudgetScanner.java") },
    @{ Name = "image-budget-proof adapter"; Path = (Join-Path $ImageBudgetProofDir "src-android\org\leafreader\spike\imagebudget\android\BitmapFactoryImageAdapter.java") },
    @{ Name = "Gradle wrapper"; Path = $GradleWrapper }
)) {
    if ([string]::IsNullOrWhiteSpace($check.Path) -or -not (Test-Path $check.Path)) {
        throw "Required tool/source not found ($($check.Name)). Check the build arguments."
    }
}

$env:JAVA_HOME = (Resolve-Path $JavaHome).Path
$env:ANDROID_HOME = (Resolve-Path $AndroidSdk).Path
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:GRADLE_USER_HOME = $GradleUserHome
$resolvedArchiveProofDir = (Resolve-Path $ArchiveBudgetProofDir).Path
$resolvedImageProofDir = (Resolve-Path $ImageBudgetProofDir).Path

$gradleArgs = @(
    "-p", $projectDir,
    ":app:assembleDebug",
    "-ParchiveBudgetProofDir=$resolvedArchiveProofDir",
    "-PimageBudgetProofDir=$resolvedImageProofDir",
    "--no-daemon"
)
if (-not $Online) {
    $gradleArgs += "--offline"
}

Write-Output "Building resource-budget diagnostic APK..."

& $GradleWrapper @gradleArgs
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
if (Test-Path $aapt2) {
    Write-Output ""
    Write-Output "Verifying APK manifest properties via aapt2..."
    $perms = & $aapt2 dump permissions $apkPath
    if ($LASTEXITCODE -ne 0) {
        throw "aapt2 dump permissions failed"
    }
    $usesPerms = @($perms | Where-Object { $_ -match "uses-permission" })
    if ($usesPerms.Count -gt 0) {
        throw "Unexpected permissions declared in APK: $($usesPerms -join '; ')"
    }
    Write-Output "  Permissions: NONE (verified)"

    $xmlTree = & $aapt2 dump xmltree $apkPath --file AndroidManifest.xml
    if ($LASTEXITCODE -ne 0) {
        throw "aapt2 dump xmltree failed"
    }
    $allowBackupFalse = ($xmlTree | Select-String -Pattern "allowBackup.*=false").Count -gt 0
    if (-not $allowBackupFalse) {
        throw "Expected android:allowBackup=false in merged AndroidManifest.xml"
    }
    Write-Output "  allowBackup=false: verified"

    foreach ($attribute in @("fullBackupContent", "dataExtractionRules")) {
        if (-not ($xmlTree | Select-String -SimpleMatch $attribute)) {
            throw "Expected backup policy attribute in merged AndroidManifest.xml: $attribute"
        }
        Write-Output "  ${attribute}: verified"
    }

    $badging = & $aapt2 dump badging $apkPath
    if ($LASTEXITCODE -ne 0) {
        throw "aapt2 dump badging failed"
    }
    if (-not ($badging -match "^package: name='org\.leafreader\.diagnostic\.budget\.debug' ")) {
        throw "Expected the disposable debuggable resource-budget diagnostic package."
    }
    Write-Output "  package=org.leafreader.diagnostic.budget.debug: verified"
    if (-not ($badging -match "^application-debuggable")) {
        throw "Expected application-debuggable in badging."
    }
    Write-Output "  application-debuggable: verified"
    foreach ($line in ($badging | Select-Object -First 3)) {
        Write-Output "  $line"
    }
} else {
    throw "Android SDK aapt2 is required to verify the diagnostic APK."
}