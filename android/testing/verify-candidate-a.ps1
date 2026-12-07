#Requires -Version 5.1
<#
.SYNOPSIS
Tests the Candidate A isolation diagnostic on an already-running disposable emulator.
.DESCRIPTION
Supply Android SDK adb and aapt2. When testing the forced legacy APK, the
runner restores and launches the modern diagnostic afterward.
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory)][ValidatePattern('^emulator-\d+$')][string]$Serial,
    [Parameter(Mandatory)][ValidatePattern('^[A-Za-z0-9._-]+$')][string]$ExpectedAvd,
    [Parameter(Mandatory)][string]$ModernApkPath,
    [string]$ForcedLegacyApkPath,
    [string]$AdbPath = 'adb',
    [string]$Aapt2Path = 'aapt2'
)

Set-StrictMode -Version Latest
$ErrorActionPreference = 'Stop'
$appId = 'org.leafreader.spike.isolation'
$dumpPath = '/data/local/tmp/leaf-candidate-a-' + [guid]::NewGuid().ToString('N') + '.xml'
$runButtonLabel = 'Run isolation check'
$legacyError = 'The reader could not start securely.'

function Format-NativeArgument {
    param([Parameter(Mandatory = $true)][AllowEmptyString()][string]$Value)

    if ($Value.Length -eq 0) {
        return '""'
    }

    if ($Value -notmatch '[\s"]') {
        return $Value
    }

    $escaped = [regex]::Replace($Value, '(\\*)"', '$1$1\"')
    $escaped = [regex]::Replace($escaped, '(\\+)$', '$1$1')
    return '"' + $escaped + '"'
}

function Invoke-NativeCommand {
    param(
        [Parameter(Mandatory = $true)][string]$FilePath,
        [Parameter(Mandatory = $false)][string[]]$Arguments = @(),
        [Parameter(Mandatory = $false)][int]$TimeoutMs = 60000
    )

    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = $FilePath
    $psi.Arguments = (@($Arguments) | ForEach-Object { Format-NativeArgument -Value $_ }) -join ' '
    $psi.UseShellExecute = $false
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $psi.StandardOutputEncoding = [Text.Encoding]::UTF8
    $psi.StandardErrorEncoding = [Text.Encoding]::UTF8
    $psi.CreateNoWindow = $true

    $process = New-Object System.Diagnostics.Process
    $process.StartInfo = $psi

    try {
        $elapsed = [Diagnostics.Stopwatch]::StartNew()
        if (-not $process.Start()) {
            throw "Failed to start native executable: $([System.IO.Path]::GetFileName($FilePath))"
        }

        $stdoutTask = $process.StandardOutput.ReadToEndAsync()
        $stderrTask = $process.StandardError.ReadToEndAsync()

        $exited = $process.WaitForExit($TimeoutMs)
        if (-not $exited) {
            try { $process.Kill() } catch { }
            return [pscustomobject]@{
                ExitCode = -1
                StdOut   = ''
                StdErr   = "Command timed out after ${TimeoutMs}ms."
                TimedOut = $true
            }
        }

        $remaining = [Math]::Max(0, $TimeoutMs - [int]$elapsed.ElapsedMilliseconds)
        if (![Threading.Tasks.Task]::WaitAll([Threading.Tasks.Task[]]@($stdoutTask, $stderrTask), $remaining)) {
            return [pscustomobject]@{ ExitCode = -1; StdOut = ''; StdErr = ''; TimedOut = $true }
        }
        $stdout = $stdoutTask.GetAwaiter().GetResult()
        $stderr = $stderrTask.GetAwaiter().GetResult()

        return [pscustomobject]@{
            ExitCode = [int]$process.ExitCode
            StdOut   = [string]$stdout
            StdErr   = [string]$stderr
            TimedOut = $false
        }
    }
    finally {
        $process.Dispose()
    }
}

function Invoke-Adb {
    param([string[]]$Arguments, [int]$TimeoutMs = 15000)
    $result = Invoke-NativeCommand -FilePath $adbExecutable -Arguments (@('-s', $Serial) + $Arguments) -TimeoutMs $TimeoutMs
    if ($result.TimedOut) { throw "adb $($Arguments[0]) timed out on $Serial." }
    if ($result.ExitCode -ne 0) {
        throw "adb $($Arguments[0]) failed on $Serial (exit $($result.ExitCode))."
    }
    return $result.StdOut
}

function Confirm-DiagnosticApk {
    param([string]$Path)
    if (!(Test-Path -LiteralPath $Path -PathType Leaf)) { throw 'Diagnostic APK file is missing.' }
    $resolved = (Resolve-Path -LiteralPath $Path).Path
    $manifest = Invoke-NativeCommand -FilePath $aapt2Executable -Arguments @('dump', 'badging', $resolved) -TimeoutMs 30000
    $expectedPackage = [regex]::Escape($appId)
    if ($manifest.ExitCode -ne 0 -or $manifest.StdOut -notmatch "(?m)^package:\s+name='$expectedPackage'" -or
        $manifest.StdOut -notmatch '(?m)^application-debuggable\s*$' -or
        $manifest.StdOut -match 'android\.permission\.INTERNET') {
        throw "APK must be a debuggable $appId build without internet permission."
    }
    return $resolved
}

function Confirm-TargetEmulator {
    if ((Invoke-Adb @('get-state')).Trim() -cne 'device') { throw 'Test emulator is offline.' }
    $name = (Invoke-Adb @('emu', 'avd', 'name')).Split([char[]]"`r`n", [StringSplitOptions]::RemoveEmptyEntries)
    if ($name.Count -ne 2 -or $name[0] -cne $ExpectedAvd -or $name[1] -cne 'OK') {
        throw "Emulator identity does not match the disposable AVD $ExpectedAvd."
    }
}

function Install-DiagnosticApk {
    param([string]$Path)
    $null = Invoke-Adb @('shell', 'am', 'force-stop', $appId)
    if ((Invoke-Adb @('install', '-r', $Path) 120000) -notmatch '(?m)^Success\s*$') {
        throw 'Installing the diagnostic APK did not report success.'
    }
    $start = Invoke-Adb @('shell', 'am', 'start', '-W', '-n', "$appId/.MainActivity") 30000
    if ($start -notmatch '(?m)^Status: ok\s*$') { throw 'The diagnostic activity failed to launch.' }
}

function Wait-DiagnosticUi {
    param([scriptblock]$Ready, [string]$Description)
    for ($attempt = 0; $attempt -lt 12; $attempt++) {
        try {
            $null = Invoke-Adb @('shell', 'rm', '-f', $dumpPath)
            $null = Invoke-Adb @('shell', 'uiautomator', 'dump', $dumpPath) 15000
            $xml = [xml](Invoke-Adb @('shell', 'cat', $dumpPath))
            $nodes = $xml.SelectNodes("//node[@package='$appId']")
            if (& $Ready $nodes) { return ,$nodes }
        }
        catch {
            Write-Verbose 'Diagnostic hierarchy is not available yet.'
        }
        Start-Sleep -Seconds 1
    }
    throw "Timed out waiting for $Description."
}

function Get-DiagnosticText {
    param($Nodes)
    return ($Nodes | ForEach-Object { $_.GetAttribute('text'); $_.GetAttribute('content-desc') }) -split '\r?\n'
}

function Find-IsolationButton {
    param($Nodes)
    foreach ($node in $Nodes) {
        if ($node.GetAttribute('text') -cne $runButtonLabel -or $node.GetAttribute('enabled') -cne 'true') { continue }
        $bounds = [regex]::Match($node.GetAttribute('bounds'), '^\[(\d+),(\d+)\]\[(\d+),(\d+)\]$')
        if (!$bounds.Success) { continue }
        $left = [int]$bounds.Groups[1].Value
        $top = [int]$bounds.Groups[2].Value
        $right = [int]$bounds.Groups[3].Value
        $bottom = [int]$bounds.Groups[4].Value
        if ($left -lt $right -and $top -lt $bottom) {
            return @{ X = ($left + $right) -shr 1; Y = ($top + $bottom) -shr 1 }
        }
    }
}

function Resolve-Application {
    param([string]$Path)
    $commands = @(Get-Command -Name $Path -CommandType Application -ErrorAction Stop)
    if ($commands.Count -ne 1) { throw 'Specify one executable path.' }
    return $commands[0].Source
}

$adbExecutable = Resolve-Application $AdbPath
$aapt2Executable = Resolve-Application $Aapt2Path
$modern = Confirm-DiagnosticApk $ModernApkPath
$legacy = if ($ForcedLegacyApkPath) { Confirm-DiagnosticApk $ForcedLegacyApkPath }
if ($legacy -and ((Get-FileHash -LiteralPath $modern).Hash -eq (Get-FileHash -LiteralPath $legacy).Hash)) {
    throw 'The modern and forced legacy APKs must differ.'
}
Confirm-TargetEmulator

$release = (Invoke-Adb @('shell', 'getprop', 'ro.build.version.release')).Trim()
$api = (Invoke-Adb @('shell', 'getprop', 'ro.build.version.sdk')).Trim()
$webView = ((Invoke-Adb @('shell', 'dumpsys', 'webviewupdate')) -split '\r?\n') |
    Select-String 'Current WebView package' | Select-Object -First 1
Write-Output "AVD: $ExpectedAvd | Android: $release (API $api)"
if ($webView) { Write-Output $webView.Line.Trim() }

$legacyInstalled = $false
$mainSucceeded = $false
try {
    Install-DiagnosticApk $modern
    $nodes = Wait-DiagnosticUi { param($appNodes)
        $null -ne (Find-IsolationButton $appNodes)
    } 'the isolation check button'
    $point = Find-IsolationButton $nodes
    $null = Invoke-Adb @('shell', 'input', 'tap', "$($point.X)", "$($point.Y)")

    $nodes = Wait-DiagnosticUi { param($appNodes)
        (Get-DiagnosticText $appNodes) -match '^(Resource guard:|Inconclusive\.)'
    } 'the isolation check result'
    $lines = Get-DiagnosticText $nodes
    $failure = $lines -match '(: FAIL$|^Inconclusive\.)' | Select-Object -First 1
    if ($failure) { throw "Modern diagnostic: $failure" }
    $checks = @(
        'Trusted native control: OK',
        'Publication DOM access: OK',
        'Legacy plugin globals blocked in shell: OK',
        'Synthetic EPUB chapter: no bridge globals',
        'Synthetic chapter loaded from the app origin: no bridge globals',
        'Direct bridge absence check: PASS',
        'Navigation guard: PASS',
        'Resource guard: PASS'
    )
    foreach ($check in $checks) {
        if ($check -cnotin $lines) { throw "Missing passing diagnostic result: $check" }
        Write-Output $check
    }
    $navDetail = $lines -match '^Blocked navigation attempts: [1-9]\d* \(stayed on page: yes\)$' | Select-Object -First 1
    if (-not $navDetail) { throw 'Missing blocked navigation confirmation with page preserved.' }
    Write-Output $navDetail
    $resourceDetail = $lines -match '^Blocked resource attempts: [1-9]\d* \(status: 403\)$' | Select-Object -First 1
    if (-not $resourceDetail) { throw 'Missing blocked resource confirmation with HTTP 403 status.' }
    Write-Output $resourceDetail
    if ($legacy) {
        $legacyInstalled = $true
        Install-DiagnosticApk $legacy
        $nodes = Wait-DiagnosticUi { param($appNodes)
            $legacyError -cin (Get-DiagnosticText $appNodes)
        } 'the native legacy startup warning'
        if (($nodes | Where-Object { $_.GetAttribute('class') -like '*WebView*' -or
             $_.GetAttribute('resource-id') -like '*:id/webview' }) -or
            ($runButtonLabel -cin (Get-DiagnosticText $nodes))) {
            throw 'The forced legacy build exposed a reader surface.'
        }
        Write-Output 'Forced legacy: native warning shown and no reader surface observed.'
    }
    $mainSucceeded = $true
}
finally {
    try {
        Confirm-TargetEmulator
        try {
            if ($legacyInstalled) {
                Install-DiagnosticApk $modern
                $null = Wait-DiagnosticUi { param($appNodes)
                    $null -ne (Find-IsolationButton $appNodes)
                } 'the restored modern isolation check button'
                Write-Output 'Modern APK restored.'
            }
        }
        finally {
            $null = Invoke-Adb @('shell', 'rm', '-f', $dumpPath)
        }
    }
    catch {
        if ($mainSucceeded) { throw }
        Write-Warning "Could not finish emulator cleanup: $($_.Exception.Message)"
    }
}
