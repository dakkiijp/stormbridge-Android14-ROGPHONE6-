$ErrorActionPreference = 'Stop'
$projectRoot = Split-Path $PSScriptRoot -Parent
$testRoot = Join-Path $projectRoot ('build\launcher-tests\' + [guid]::NewGuid().ToString('N'))
New-Item -ItemType Directory -Path $testRoot -Force | Out-Null
$mockPath = Join-Path $testRoot 'mock-adb.cmd'
$mockScript = Join-Path $testRoot 'mock-adb.ps1'
$logPath = Join-Path $testRoot 'calls.log'
$launcherPath = Join-Path $PSScriptRoot 'Start-StormBridge.ps1'

Set-Content -LiteralPath $mockPath -Encoding Ascii -Value @'
@echo off
powershell.exe -NoProfile -ExecutionPolicy Bypass -File "%~dp0mock-adb.ps1" %*
'@
Set-Content -LiteralPath $mockScript -Encoding Ascii -Value @'
$command = $args -join ' '
Add-Content -LiteralPath $env:STORMBRIDGE_TEST_LOG -Value $command
if ($command -eq 'devices -l') {
    Write-Output 'List of devices attached'
    switch ($env:STORMBRIDGE_TEST_SCENARIO) {
        'usb' { Write-Output 'TEST-USB device model:TestPhone' }
        'network' { Write-Output '192.0.2.10:5555 device model:TestPhone' }
        'unauthorized' { Write-Output 'TEST-USB unauthorized' }
        'multiple' { Write-Output 'TEST-ONE device'; Write-Output 'TEST-TWO device' }
        'empty' { }
    }
    exit 0
}
if ($command -match '^-s \S+ get-state$') { Write-Output 'device'; exit 0 }
if ($command -match '^-s \S+ shell pm path moe\.shizuku\.privileged\.api$') {
    Write-Output 'package:/data/app/moe.shizuku.privileged.api-TEST==/base.apk'
    exit 0
}
Write-Output ('Unexpected ADB command: ' + $command)
exit 9
'@

$oldScenario = $env:STORMBRIDGE_TEST_SCENARIO
$oldLog = $env:STORMBRIDGE_TEST_LOG
try {
    $env:STORMBRIDGE_TEST_LOG = $logPath
    $cases = @(
        @{ Name='USB auto-selection'; Scenario='usb'; Exit=0; Message='Read-only check complete' },
        @{ Name='Network auto-selection'; Scenario='network'; Exit=0; Message='Read-only check complete' },
        @{ Name='Reject unauthorized USB'; Scenario='unauthorized'; Exit=1; Message='approve USB debugging' },
        @{ Name='Reject ambiguous USB'; Scenario='multiple'; Exit=1; Message='Multiple USB devices' },
        @{ Name='Reject missing device'; Scenario='empty'; Exit=1; Message='No authorized device' }
    )
    foreach ($case in $cases) {
        $env:STORMBRIDGE_TEST_SCENARIO = $case.Scenario
        Set-Content -LiteralPath $logPath -Value '' -Encoding Ascii
        $output = & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $launcherPath -AdbPath $mockPath -CheckOnly 2>&1
        $exitCode = $LASTEXITCODE
        if ($exitCode -ne $case.Exit -or ($output -join "`n") -notmatch [regex]::Escape($case.Message)) {
            throw ($case.Name + ' failed. Output: ' + ($output -join "`n"))
        }
        $calls = Get-Content -LiteralPath $logPath
        foreach ($call in $calls) {
            if (-not $call.Trim()) { continue }
            if ($call -ne 'devices -l' -and $call -notmatch '^-s \S+ (get-state|shell pm path moe\.shizuku\.privileged\.api)$') {
                throw ('Read-only mode issued an unexpected command: ' + $call)
            }
        }
        Write-Host ('PASS: ' + $case.Name)
    }
    Write-Host 'All 5 launcher checks passed. No phone was contacted.'
} finally {
    $env:STORMBRIDGE_TEST_SCENARIO = $oldScenario
    $env:STORMBRIDGE_TEST_LOG = $oldLog
}

# The last negative scenario intentionally returns 1. Do not leak that native
# process exit code into a successful test run (including GitHub's shell wrapper).
exit 0
