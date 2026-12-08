param(
    [string]$JavaHome = $env:JAVA_HOME
)

$ErrorActionPreference = "Stop"

if ([string]::IsNullOrWhiteSpace($JavaHome)) {
    throw "JAVA_HOME is not set. Point it at a JDK 17+ installation or pass -JavaHome."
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
$out = Join-Path $root "out"
if (Test-Path $out) {
    Remove-Item -Recurse -Force $out
}
New-Item -ItemType Directory -Path $out | Out-Null

$sources = @(
    Get-ChildItem -Path (Join-Path $root "src\main\java") -Recurse -Filter *.java
    Get-ChildItem -Path (Join-Path $root "src\test\java") -Recurse -Filter *.java
) | Select-Object -ExpandProperty FullName

& $javac --release 17 -Xlint:all -Werror -encoding UTF-8 -d $out $sources
if ($LASTEXITCODE -ne 0) {
    throw "javac failed with exit code $LASTEXITCODE"
}

& $java -cp $out org.leafreader.spike.sourceaccess.AccessClassifierTest
if ($LASTEXITCODE -ne 0) {
    throw "AccessClassifierTest failed with exit code $LASTEXITCODE"
}

& $java -cp $out org.leafreader.spike.sourceaccess.identity.BoundedIdentityTest
if ($LASTEXITCODE -ne 0) {
    throw "BoundedIdentityTest failed with exit code $LASTEXITCODE"
}

& $java -cp $out org.leafreader.spike.sourceaccess.erasure.TransactionalErasureTest
if ($LASTEXITCODE -ne 0) {
    throw "TransactionalErasureTest failed with exit code $LASTEXITCODE"
}