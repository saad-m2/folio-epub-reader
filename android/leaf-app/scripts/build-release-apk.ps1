[CmdletBinding()]
param(
  [switch]$Online,
  [string]$SigningDir = (Join-Path $env:LOCALAPPDATA 'LeafAndroidReleaseSigning'),
  [string]$OutputDir
)

$ErrorActionPreference = 'Stop'

function Resolve-LeafSpikeRoot {
  if ($env:LEAF_SPIKE_ROOT) {
    return (Resolve-Path -LiteralPath $env:LEAF_SPIKE_ROOT).Path
  }
  return (Join-Path $env:LOCALAPPDATA 'LeafAndroidSpike')
}

function Resolve-BuildTool {
  param([string]$SdkRoot, [string]$ToolName)
  $buildTools = Join-Path $SdkRoot 'build-tools'
  if (Test-Path -LiteralPath $buildTools) {
    $candidate = Get-ChildItem -LiteralPath $buildTools -Directory | Sort-Object Name -Descending |
      ForEach-Object { Join-Path $_.FullName $ToolName } |
      Where-Object { Test-Path -LiteralPath $_ } |
      Select-Object -First 1
    if ($candidate) { return $candidate }
  }
  throw "$ToolName not found in Android SDK build-tools under $SdkRoot."
}

$appRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$androidDir = Join-Path $appRoot 'android'
$buildGradlePath = Join-Path $androidDir 'app\build.gradle'
$buildGradleText = Get-Content -Raw -LiteralPath $buildGradlePath
$versionNameMatch = [Regex]::Match($buildGradleText, 'versionName\s+"([^"]+)"')
if (-not $versionNameMatch.Success) {
  throw "Could not read versionName from $buildGradlePath"
}
$versionName = $versionNameMatch.Groups[1].Value

$spikeRoot = Resolve-LeafSpikeRoot
$jdkRoot = Join-Path $spikeRoot 'jdk-21.0.13.1+2'
$sdkRoot = Join-Path $spikeRoot 'sdk'
$gradleHome = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $spikeRoot 'gradle' }
$gradlew = (Resolve-Path -LiteralPath (Join-Path $appRoot '..\candidate-a\android\gradlew.bat')).Path

$keystorePath = Join-Path $SigningDir 'leaf-release.p12'
$dpapiPath = Join-Path $SigningDir 'password.dpapi'

if (-not (Test-Path -LiteralPath $jdkRoot)) { throw "JDK not found at $jdkRoot" }
if (-not (Test-Path -LiteralPath $sdkRoot)) { throw "Android SDK not found at $sdkRoot" }
if (-not (Test-Path -LiteralPath $gradlew)) { throw "Gradle wrapper not found at $gradlew" }
if (-not (Test-Path -LiteralPath $keystorePath)) { throw "Release keystore not found at $keystorePath" }
if (-not (Test-Path -LiteralPath $dpapiPath)) { throw "Release signing DPAPI password not found at $dpapiPath" }

$aapt2 = Resolve-BuildTool -SdkRoot $sdkRoot -ToolName 'aapt2.exe'
$zipalign = Resolve-BuildTool -SdkRoot $sdkRoot -ToolName 'zipalign.exe'
$apksigner = Resolve-BuildTool -SdkRoot $sdkRoot -ToolName 'apksigner.bat'

New-Item -ItemType Directory -Force -Path $gradleHome | Out-Null
New-Item -ItemType Directory -Force -Path (Join-Path $androidDir 'app\src\main\assets\public') | Out-Null

Push-Location $appRoot
try {
  Write-Host '==> Building web bundle'
  & pnpm run build:web
  if ($LASTEXITCODE -ne 0) { throw "pnpm run build:web failed with exit code $LASTEXITCODE" }
} finally {
  Pop-Location
}

$env:JAVA_HOME = $jdkRoot
$env:ANDROID_HOME = $sdkRoot
$env:ANDROID_SDK_ROOT = $sdkRoot
$env:GRADLE_USER_HOME = $gradleHome
$env:Path = "$jdkRoot\bin;$sdkRoot\platform-tools;$sdkRoot\cmdline-tools\latest\bin;$env:Path"

Write-Host "==> Assembling unsigned release APK (version $versionName, leafFaultInject=none)"
$gradleArgs = @('-p', $androidDir, ':app:assembleRelease', '-PleafFaultInject=none', '--no-daemon')
if (-not $Online) { $gradleArgs += '--offline' }
& $gradlew @gradleArgs
if ($LASTEXITCODE -ne 0) { throw "Gradle release assemble failed with exit code $LASTEXITCODE" }

$releaseDir = Join-Path $androidDir 'app\build\outputs\apk\release'
$unsignedApk = Join-Path $releaseDir 'app-release-unsigned.apk'
if (-not (Test-Path -LiteralPath $unsignedApk)) {
  throw "Unsigned release APK not found at $unsignedApk"
}

if (-not $OutputDir) {
  $OutputDir = $releaseDir
}
New-Item -ItemType Directory -Force -Path $OutputDir | Out-Null

$apkFileName = "Leaf-Android-$versionName.apk"
$alignedApk = Join-Path $releaseDir "app-release-aligned.apk"
$signedApk = Join-Path $OutputDir $apkFileName
$sumsFile = Join-Path $OutputDir 'SHA256SUMS.txt'

Write-Host '==> Aligning release APK (16 KB page alignment)'
& $zipalign -p -P 16 -f 4 $unsignedApk $alignedApk
if ($LASTEXITCODE -ne 0) { throw "zipalign failed with exit code $LASTEXITCODE" }

$passFile = Join-Path $env:TEMP ("leaf-sign-" + [Guid]::NewGuid().ToString('N') + '.tmp')
try {
  $dpapiHex = (Get-Content -Raw -LiteralPath $dpapiPath).Trim()
  $secure = ConvertTo-SecureString $dpapiHex
  $plain = [System.Net.NetworkCredential]::new('', $secure).Password
  [System.IO.File]::WriteAllText($passFile, $plain, [System.Text.UTF8Encoding]::new($false))
  $plain = $null

  Write-Host '==> Signing aligned release APK'
  & $apksigner sign --ks $keystorePath --ks-type PKCS12 --ks-pass "file:$passFile" --out $signedApk $alignedApk
  if ($LASTEXITCODE -ne 0) { throw "apksigner sign failed with exit code $LASTEXITCODE" }
} finally {
  if (Test-Path -LiteralPath $passFile) {
    [System.IO.File]::WriteAllText($passFile, ('0' * 64))
    Remove-Item -Force -LiteralPath $passFile -ErrorAction SilentlyContinue
  }
  if (Test-Path -LiteralPath $alignedApk) {
    Remove-Item -Force -LiteralPath $alignedApk -ErrorAction SilentlyContinue
  }
}

Write-Host '==> Verifying APK signature'
& $apksigner verify --print-certs $signedApk
if ($LASTEXITCODE -ne 0) { throw "apksigner verify failed with exit code $LASTEXITCODE" }

$sha = (Get-FileHash -LiteralPath $signedApk -Algorithm SHA256).Hash.ToLowerInvariant()
$size = (Get-Item -LiteralPath $signedApk).Length
[System.IO.File]::WriteAllText($sumsFile, "$sha  $apkFileName`n", [System.Text.UTF8Encoding]::new($false))

Write-Host "SIGNED_APK: $signedApk"
Write-Host "SHA256SUMS: $sumsFile"
Write-Host "SHA256: $sha"
Write-Host "Bytes: $size"

Write-Host '==> aapt2 badging'
$badging = & $aapt2 dump badging $signedApk
if ($LASTEXITCODE -ne 0) { throw "aapt2 dump badging failed with exit code $LASTEXITCODE" }

$badgingText = ($badging | Out-String)
$requiredPatterns = @(
  "package: name='org.leafreader.android'",
  "versionName='$versionName'",
  "minSdkVersion:'35'",
  "targetSdkVersion:'36'"
)
foreach ($pattern in $requiredPatterns) {
  if ($badgingText -notmatch [Regex]::Escape($pattern)) {
    throw "aapt2 badging missing expected value: $pattern"
  }
}

Write-Host '==> aapt2 xmltree AndroidManifest.xml'
$manifest = & $aapt2 dump xmltree --file AndroidManifest.xml $signedApk
if ($LASTEXITCODE -ne 0) { throw "aapt2 dump xmltree failed with exit code $LASTEXITCODE" }
$manifestText = ($manifest | Out-String)

$requiredManifestPatterns = @(
  'android\.permission\.INTERNET',
  'android\.permission\.REQUEST_INSTALL_PACKAGES',
  'android:allowBackup\(.*\)=(\(type 0x12\)0x0|false)',
  'android:usesCleartextTraffic\(.*\)=(\(type 0x12\)0x0|false)',
  'android:fullBackupContent\(.*\)=(@0x7f|\(type 0x1\)@0x7f)',
  'android:dataExtractionRules\(.*\)=(@0x7f|\(type 0x1\)@0x7f)'
)
foreach ($pattern in $requiredManifestPatterns) {
  if ($manifestText -notmatch $pattern) {
    throw "Manifest missing expected attribute pattern: $pattern"
  }
}

$forbiddenManifestPatterns = @(
  'android.permission.READ_EXTERNAL_STORAGE',
  'android.permission.WRITE_EXTERNAL_STORAGE',
  'android.permission.MANAGE_EXTERNAL_STORAGE',
  'android.permission.READ_MEDIA_IMAGES',
  'android.permission.READ_MEDIA_VIDEO',
  'android.permission.READ_MEDIA_AUDIO',
  'android:screenOrientation'
)
foreach ($pattern in $forbiddenManifestPatterns) {
  if ($manifestText -match [Regex]::Escape($pattern)) {
    throw "Manifest contains forbidden permission/reference: $pattern"
  }
}

# Exact uses-permission allowlist
$allowedPermissions = @(
  'android.permission.INTERNET',
  'android.permission.REQUEST_INSTALL_PACKAGES',
  'org.leafreader.android.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'
)
$declaredPermissions = & $aapt2 dump permissions $signedApk | ForEach-Object {
  if ($_ -match "uses-permission: name='([^']+)'") { $Matches[1] }
} | Sort-Object -Unique
foreach ($perm in $declaredPermissions) {
  if ($allowedPermissions -notcontains $perm) {
    throw "Release APK manifest contains non-allowlisted uses-permission: $perm"
  }
}

Write-Host '==> Verifying 16 KB ELF alignment and arm64-v8a-only release ABIs'
$elfCheckScript = Join-Path $PSScriptRoot 'verify-apk-elf16k.cjs'
& node $elfCheckScript $signedApk --release-arm64-only
if ($LASTEXITCODE -ne 0) { throw "Release 16 KB ELF alignment check failed with exit code $LASTEXITCODE" }

Write-Host '==> Verifying signed release APK 16 KB zipalign'
& $zipalign -c -P 16 -v 4 $signedApk | Out-Null
if ($LASTEXITCODE -ne 0) { throw "zipalign -c -P 16 -v 4 failed on release APK with exit code $LASTEXITCODE" }

Write-Host '==> Release APK verification passed'
