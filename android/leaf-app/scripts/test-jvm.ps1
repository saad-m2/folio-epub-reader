param(
    [string]$JavaHome = (Join-Path $env:LOCALAPPDATA "LeafAndroidSpike\jdk-21.0.13.1+2")
)

$ErrorActionPreference = "Stop"

if ([string]::IsNullOrWhiteSpace($JavaHome)) {
    throw "JAVA_HOME/JDK path is not set. Pass -JavaHome or set LOCALAPPDATA for the default Temurin JDK 21 location."
}

$javac = Join-Path $JavaHome "bin\javac.exe"
$java = Join-Path $JavaHome "bin\java.exe"
if (-not (Test-Path $javac)) {
    throw "javac was not found: $javac"
}
if (-not (Test-Path $java)) {
    throw "java was not found: $java"
}

$root = Split-Path -Parent $PSScriptRoot
$out = Join-Path $root "core-java\out"
if (Test-Path $out) {
    Remove-Item -Recurse -Force $out
}
New-Item -ItemType Directory -Path $out | Out-Null

$sources = @(
    Get-ChildItem -Path (Join-Path $root "core-java\src\main\java") -Recurse -Filter *.java
    Get-ChildItem -Path (Join-Path $root "core-java\src\test\java") -Recurse -Filter *.java
) | Select-Object -ExpandProperty FullName

& $javac --release 17 -Xlint:all -Werror -encoding UTF-8 -d $out $sources
if ($LASTEXITCODE -ne 0) {
    throw "javac failed with exit code $LASTEXITCODE"
}

& $java -cp $out org.leafreader.android.core.LeafCoreContractAndStoreTest
if ($LASTEXITCODE -ne 0) {
    throw "LeafCoreContractAndStoreTest failed with exit code $LASTEXITCODE"
}

& $java -cp $out org.leafreader.android.core.EpubValidationAndImportTest
if ($LASTEXITCODE -ne 0) {
    throw "EpubValidationAndImportTest failed with exit code $LASTEXITCODE"
}

& $java -cp $out org.leafreader.android.core.SourceRevalidationAndErasureTest
if ($LASTEXITCODE -ne 0) {
    throw "SourceRevalidationAndErasureTest failed with exit code $LASTEXITCODE"
}
& $java -cp $out org.leafreader.android.core.FontCatalogManagerTest
if ($LASTEXITCODE -ne 0) {
    throw "FontCatalogManagerTest failed with exit code $LASTEXITCODE"
}
& $java -cp $out org.leafreader.android.core.AndroidUpdatePolicyTest
if ($LASTEXITCODE -ne 0) {
    throw "AndroidUpdatePolicyTest failed with exit code $LASTEXITCODE"
}
& $java -cp $out org.leafreader.android.core.PeerProtocolConformanceTest
if ($LASTEXITCODE -ne 0) {
    throw "PeerProtocolConformanceTest failed with exit code $LASTEXITCODE"
}
& $java -cp $out org.leafreader.android.core.PeerStorageCoreTest
if ($LASTEXITCODE -ne 0) {
    throw "PeerStorageCoreTest failed with exit code $LASTEXITCODE"
}
