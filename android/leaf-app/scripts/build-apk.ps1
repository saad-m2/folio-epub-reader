[CmdletBinding()]
param(
  [string]$FaultInject = 'none',
  [switch]$Online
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

function Resolve-Aapt2 {
  param([string]$SdkRoot)
  $cmd = Get-Command aapt2 -ErrorAction SilentlyContinue
  if ($cmd) { return $cmd.Source }
  return Resolve-BuildTool -SdkRoot $SdkRoot -ToolName 'aapt2.exe'
}

$appRoot = (Resolve-Path -LiteralPath (Join-Path $PSScriptRoot '..')).Path
$androidDir = Join-Path $appRoot 'android'
$spikeRoot = Resolve-LeafSpikeRoot
$jdkRoot = Join-Path $spikeRoot 'jdk-21.0.13.1+2'
$sdkRoot = Join-Path $spikeRoot 'sdk'
$gradleHome = if ($env:GRADLE_USER_HOME) { $env:GRADLE_USER_HOME } else { Join-Path $spikeRoot 'gradle' }
$gradlew = (Resolve-Path -LiteralPath (Join-Path $appRoot '..\candidate-a\android\gradlew.bat')).Path

if (-not (Test-Path -LiteralPath $jdkRoot)) { throw "JDK not found at $jdkRoot" }
if (-not (Test-Path -LiteralPath $sdkRoot)) { throw "Android SDK not found at $sdkRoot" }
if (-not (Test-Path -LiteralPath $gradlew)) { throw "Gradle wrapper not found at $gradlew" }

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

Write-Host "==> Assembling debug APK (leafFaultInject=$FaultInject)"
$gradleArgs = @('-p', $androidDir, ':app:assembleDebug', "-PleafFaultInject=$FaultInject", '--no-daemon')
if (-not $Online) { $gradleArgs += '--offline' }
& $gradlew @gradleArgs
if ($LASTEXITCODE -ne 0) { throw "Gradle assemble failed with exit code $LASTEXITCODE" }

$apk = Join-Path $androidDir 'app\build\outputs\apk\debug\app-debug.apk'
if (-not (Test-Path -LiteralPath $apk)) { throw "APK not found at $apk" }

$sha = (Get-FileHash -LiteralPath $apk -Algorithm SHA256).Hash.ToLowerInvariant()
$size = (Get-Item -LiteralPath $apk).Length
Write-Host "APK: $apk"
Write-Host "SHA256: $sha"
Write-Host "Bytes: $size"

$aapt2 = Resolve-Aapt2 -SdkRoot $sdkRoot
Write-Host '==> aapt2 badging'
$badging = & $aapt2 dump badging $apk
if ($LASTEXITCODE -ne 0) { throw "aapt2 dump badging failed with exit code $LASTEXITCODE" }

$badgingText = ($badging | Out-String)
$requiredPatterns = @(
  "package: name='org.leafreader.android'",
  "minSdkVersion:'35'",
  "targetSdkVersion:'36'"
)
foreach ($pattern in $requiredPatterns) {
  if ($badgingText -notmatch [Regex]::Escape($pattern)) {
    throw "aapt2 badging missing expected value: $pattern"
  }
}

Write-Host '==> aapt2 xmltree AndroidManifest.xml'
$manifest = & $aapt2 dump xmltree --file AndroidManifest.xml $apk
if ($LASTEXITCODE -ne 0) { throw "aapt2 dump xmltree failed with exit code $LASTEXITCODE" }
$manifestText = ($manifest | Out-String)

$requiredManifestPatterns = @(
  'android\.permission\.INTERNET',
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

# Exact uses-permission allowlist (prevents transitive AAR manifest merges from adding network/multicast/camera/storage permissions)
$allowedPermissions = @(
  'android.permission.INTERNET',
  'android.permission.REQUEST_INSTALL_PACKAGES',
  'org.leafreader.android.DYNAMIC_RECEIVER_NOT_EXPORTED_PERMISSION'
)
$declaredPermissions = & $aapt2 dump permissions $apk | ForEach-Object {
  if ($_ -match "uses-permission: name='([^']+)'") { $Matches[1] }
} | Sort-Object -Unique
foreach ($perm in $declaredPermissions) {
  if ($allowedPermissions -notcontains $perm) {
    throw "APK manifest contains non-allowlisted uses-permission: $perm"
  }
}

# Verify 16 KB (0x4000) ELF PT_LOAD alignment on every native .so inside the APK
Write-Host '==> Verifying 16 KB ELF alignment of native .so libraries'
$repoRoot = (Resolve-Path -LiteralPath (Join-Path $appRoot '..\..')).Path
$elfCheckScript = Join-Path $PSScriptRoot 'verify-apk-elf16k.cjs'
& node $elfCheckScript $apk
if ($LASTEXITCODE -ne 0) { throw "16 KB ELF alignment check failed with exit code $LASTEXITCODE" }

$zipalign = Resolve-BuildTool -SdkRoot $sdkRoot -ToolName 'zipalign.exe'
Write-Host '==> Verifying APK 16 KB page alignment (zipalign -c -P 16 -v 4)'
& $zipalign -c -P 16 -v 4 $apk | Out-Null
if ($LASTEXITCODE -ne 0) { throw "zipalign -c -P 16 -v 4 verification failed with exit code $LASTEXITCODE" }

$packageLine = ($badging | Where-Object { $_ -match "package: name=" } | Select-Object -First 1)
$sdkLine = ($badging | Where-Object { $_ -match 'sdkVersion:' } | Select-Object -First 1)
$targetLine = ($badging | Where-Object { $_ -match 'targetSdkVersion:' } | Select-Object -First 1)

Write-Host '==> Manifest verification passed'
Write-Host "AAPT2_PACKAGE: $packageLine"
Write-Host "AAPT2_SDK: $sdkLine"
Write-Host "AAPT2_TARGET_SDK: $targetLine"
