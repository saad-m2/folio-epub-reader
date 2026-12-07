param(
    [string]$JavaHome = $env:JAVA_HOME,
    [string]$AndroidJar
)

$ErrorActionPreference = "Stop"

if ([string]::IsNullOrWhiteSpace($JavaHome)) {
    $spikeJdk = Join-Path $env:LOCALAPPDATA "LeafAndroidSpike\jdk-21.0.13.1+2"
    if (Test-Path (Join-Path $spikeJdk "bin\javac.exe")) {
        $JavaHome = $spikeJdk
    }
}
if ([string]::IsNullOrWhiteSpace($JavaHome)) {
    throw "JAVA_HOME is not set and the spike JDK was not found. Pass -JavaHome."
}

if ([string]::IsNullOrWhiteSpace($AndroidJar)) {
    $AndroidJar = Join-Path $env:LOCALAPPDATA "LeafAndroidSpike\sdk\platforms\android-36\android.jar"
}
if (-not (Test-Path $AndroidJar)) {
    throw "Android SDK platform jar was not found. Pass -AndroidJar."
}

$javac = Join-Path $JavaHome "bin\javac.exe"
if (-not (Test-Path $javac)) {
    throw "javac was not found under JAVA_HOME: $JavaHome"
}

$root = Split-Path -Parent $PSScriptRoot
$coreOut = Join-Path $root "out\android-core"
$adapterOut = Join-Path $root "out\android-adapter"
foreach ($path in @($coreOut, $adapterOut)) {
    if (Test-Path $path) {
        Remove-Item -Recurse -Force $path
    }
    New-Item -ItemType Directory -Path $path | Out-Null
}

$coreSources = @(Get-ChildItem -Path (Join-Path $root "src\main\java") -Recurse -Filter *.java |
    Select-Object -ExpandProperty FullName)
& $javac --release 17 -Xlint:all -Werror -encoding UTF-8 -d $coreOut $coreSources
if ($LASTEXITCODE -ne 0) {
    throw "core javac failed with exit code $LASTEXITCODE"
}

$adapterSources = @(Get-ChildItem -Path (Join-Path $root "src-android") -Recurse -Filter *.java |
    Select-Object -ExpandProperty FullName)
& $javac --release 17 -Xlint:all -Werror -encoding UTF-8 -cp "$coreOut;$AndroidJar" -d $adapterOut $adapterSources
if ($LASTEXITCODE -ne 0) {
    throw "android adapter javac failed with exit code $LASTEXITCODE"
}

Write-Host "Compiled $($coreSources.Count) core files and $($adapterSources.Count) Android adapter file(s) against the Android SDK"
