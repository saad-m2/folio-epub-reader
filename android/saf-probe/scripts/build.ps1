param(
    [string]$JavaHome = $env:JAVA_HOME
)

$ErrorActionPreference = "Stop"

if ([string]::IsNullOrWhiteSpace($JavaHome)) {
    throw "JAVA_HOME is not set. Point it at JDK 21 or pass -JavaHome."
}

$project = Join-Path (Split-Path -Parent $PSScriptRoot) "android"
$gradle = Join-Path $project "gradlew.bat"

if (-not (Test-Path -LiteralPath $gradle -PathType Leaf)) {
    throw "Gradle wrapper was not found."
}

$originalJavaHome = $env:JAVA_HOME
Push-Location -LiteralPath $project
try {
    $env:JAVA_HOME = $JavaHome
    & $gradle --no-daemon --offline :app:assembleDebug :consumer:assembleDebug
    if ($LASTEXITCODE -ne 0) {
        throw "Gradle assembleDebug failed with exit code $LASTEXITCODE"
    }
} finally {
    $env:JAVA_HOME = $originalJavaHome
    Pop-Location
}

Write-Host "Built debug APKs with Gradle 8.14.3 and Android SDK 36 (applicationId org.leafreader.spike.saf and org.leafreader.spike.saf.consumer)"
