param(
    [string]$JavaHome = $env:JAVA_HOME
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

$javac = Join-Path $JavaHome "bin\javac.exe"
$java = Join-Path $JavaHome "bin\java.exe"
if (-not (Test-Path $javac)) {
    throw "javac was not found under JAVA_HOME: $JavaHome"
}
if (-not (Test-Path $java)) {
    throw "java was not found under JAVA_HOME: $JavaHome"
}

$root = Split-Path -Parent $PSScriptRoot
$out = Join-Path $root "out\jvm"
if (Test-Path $out) {
    Remove-Item -Recurse -Force $out
}
New-Item -ItemType Directory -Path $out | Out-Null

$sources = @(
    Get-ChildItem -Path (Join-Path $root "src\main\java") -Recurse -Filter *.java
    Get-ChildItem -Path (Join-Path $root "test") -Recurse -Filter *.java
) | Select-Object -ExpandProperty FullName

& $javac --release 17 -Xlint:all -Werror -encoding UTF-8 -d $out $sources
if ($LASTEXITCODE -ne 0) {
    throw "javac failed with exit code $LASTEXITCODE"
}

& $java -cp $out org.leafreader.credential.crypto.CredentialCipherProofTest
if ($LASTEXITCODE -ne 0) {
    throw "CredentialCipherProofTest failed with exit code $LASTEXITCODE"
}
