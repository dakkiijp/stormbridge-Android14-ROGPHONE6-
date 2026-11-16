param(
    [string]$DeviceAddress = '',
    [string]$DeviceSerial = '',
    [string]$AdbPath = '',
    [switch]$CheckOnly
)

$ErrorActionPreference = 'Stop'

function Invoke-Adb {
    param([string[]]$AdbArguments, [switch]$AllowFailure)
    $previousPreference = $ErrorActionPreference
    try {
        $ErrorActionPreference = 'Continue'
        $adbOutput = & $AdbPath @AdbArguments 2>&1
        $adbExitCode = $LASTEXITCODE
    } finally {
        $ErrorActionPreference = $previousPreference
    }
    $outputText = (($adbOutput | ForEach-Object {
        if ($_ -is [System.Management.Automation.ErrorRecord]) { $_.Exception.Message }
        else { [string]$_ }
    }) -join [Environment]::NewLine).Trim()
    if ($adbExitCode -ne 0 -and -not $AllowFailure) { throw $outputText }
    return $outputText
}

try {
    if (-not $AdbPath) {
        $adbCommand = Get-Command adb.exe -ErrorAction SilentlyContinue
        if ($null -ne $adbCommand) { $AdbPath = $adbCommand.Source }
        else { $AdbPath = Join-Path $env:LOCALAPPDATA 'Android\Sdk\platform-tools\adb.exe' }
    }
    if (-not (Test-Path -LiteralPath $AdbPath)) {
        throw 'ADB was not found. Install Android SDK Platform Tools, add it to PATH, or pass -AdbPath.'
    }

    $deviceList = Invoke-Adb -AdbArguments @('devices', '-l')
    $devices = @([regex]::Matches($deviceList, '(?m)^([^\s]+)\s+(device|unauthorized|offline)(?:\s|$)') |
        ForEach-Object { [pscustomobject]@{ Serial=$_.Groups[1].Value; State=$_.Groups[2].Value } })

    if ($DeviceSerial) {
        $usbDevices = @($devices | Where-Object { $_.Serial -eq $DeviceSerial })
        if ($usbDevices.Count -ne 1) { throw 'The requested USB serial is not connected.' }
    } elseif (-not $DeviceAddress) {
        $usbDevices = @($devices | Where-Object { $_.Serial -notmatch ':' -and $_.Serial -notmatch '^emulator-' })
    } else { $usbDevices = @() }

    if ($usbDevices.Count -gt 1) { throw 'Multiple USB devices are connected. Pass -DeviceSerial to choose one.' }
    if ($usbDevices.Count -eq 1) {
        if ($usbDevices[0].State -ne 'device') {
            throw 'Unlock the phone, approve USB debugging, and run the launcher again.'
        }
        $DeviceSerial = $usbDevices[0].Serial
        if ($CheckOnly) {
            Write-Host $deviceList
            Write-Host (Invoke-Adb -AdbArguments @('-s', $DeviceSerial, 'shell', 'pm', 'path', 'moe.shizuku.privileged.api'))
            Write-Host 'Read-only check complete. No phone settings or services were changed.'
            exit 0
        }
        $wifiInfo = Invoke-Adb -AdbArguments @('-s', $DeviceSerial, 'shell', 'ip', '-4', 'addr', 'show', 'wlan0')
        if ($wifiInfo -notmatch '\binet\s+(\d+\.\d+\.\d+\.\d+)/') {
            throw 'Connect the phone and computer to the same trusted local network. Internet is not required.'
        }
        $DeviceAddress = $Matches[1] + ':5555'
        Write-Host 'Enabling ADB on local TCP port 5555. Use a trusted network; reboot to clear this mode.'
        Write-Host (Invoke-Adb -AdbArguments @('-s', $DeviceSerial, 'tcpip', '5555'))
        Read-Host 'Disconnect the PC USB cable, attach the receiver to the phone, then press Enter' | Out-Null
    }

    if (-not $DeviceAddress) {
        $networkDevices = @($devices | Where-Object { $_.Serial -match '^\d+\.\d+\.\d+\.\d+:\d+$' -and $_.State -eq 'device' })
        if ($networkDevices.Count -eq 1) { $DeviceAddress = $networkDevices[0].Serial }
        elseif ($networkDevices.Count -gt 1) { throw 'Multiple network devices are connected. Pass -DeviceAddress.' }
        elseif ($CheckOnly) { throw 'No authorized device is connected. Connect USB or specify -DeviceAddress.' }
        else { $DeviceAddress = Read-Host 'Enter the phone IPv4 address (for example 192.0.2.10:5555)' }
    }
    if ($DeviceAddress -match '^\d+\.\d+\.\d+\.\d+$') { $DeviceAddress += ':5555' }
    if ($DeviceAddress -notmatch '^\d+\.\d+\.\d+\.\d+:\d+$') {
        throw 'Expected a phone IPv4 address and port, such as 192.0.2.10:5555.'
    }
    if (-not $CheckOnly) { Write-Host (Invoke-Adb -AdbArguments @('connect', $DeviceAddress)) }
    $connectionState = Invoke-Adb -AdbArguments @('-s', $DeviceAddress, 'get-state')
    if ($connectionState -ne 'device') { throw 'The phone is not authorized or reachable through ADB.' }
    $apkPath = Invoke-Adb -AdbArguments @('-s', $DeviceAddress, 'shell', 'pm', 'path', 'moe.shizuku.privileged.api')
    if ($CheckOnly) {
        Write-Host $deviceList
        Write-Host $apkPath
        Write-Host 'Read-only check complete. No phone settings or services were changed.'
        exit 0
    }

    $serverPidText = Invoke-Adb -AdbArguments @('-s', $DeviceAddress, 'shell', 'pidof', 'shizuku_server') -AllowFailure
    if ($serverPidText -notmatch '^\d+(\s+\d+)*$') {
        if ($apkPath -notmatch '^package:(/data/app/[A-Za-z0-9_~=/+.-]+)/base\.apk$') {
            throw 'Could not locate Shizuku. Install the official app and check its startup instructions.'
        }
        $apkDirectory = $Matches[1]
        $deviceAbi = Invoke-Adb -AdbArguments @('-s', $DeviceAddress, 'shell', 'getprop', 'ro.product.cpu.abi')
        $libraryDirectory = switch -Regex ($deviceAbi) {
            '^arm64' { 'arm64'; break }
            '^armeabi' { 'arm'; break }
            '^x86_64$' { 'x86_64'; break }
            '^x86$' { 'x86'; break }
            default { throw 'Unknown ABI. Use the exact start command displayed in the Shizuku app.' }
        }
        $starterPath = $apkDirectory + '/lib/' + $libraryDirectory + '/libshizuku.so'
        Write-Host (Invoke-Adb -AdbArguments @('-s', $DeviceAddress, 'shell', $starterPath))
        for ($attempt = 0; $attempt -lt 10; $attempt++) {
            Start-Sleep -Milliseconds 500
            $serverPidText = Invoke-Adb -AdbArguments @('-s', $DeviceAddress, 'shell', 'pidof', 'shizuku_server') -AllowFailure
            if ($serverPidText -match '^\d+(\s+\d+)*$') { break }
        }
        if ($serverPidText -notmatch '^\d+(\s+\d+)*$') { throw 'Shizuku did not start.' }
    }

    Write-Host (Invoke-Adb -AdbArguments @('-s', $DeviceAddress, 'shell', 'am', 'start', '-n', 'com.example.stormbridge/.MainActivity'))
    Write-Host 'Shizuku is running. Check that StormBridge shows a ready virtual gamepad and an active USB receiver.'
    Write-Host 'The computer and internet connection are not part of the controller data path.'
} catch {
    Write-Host ('Error: ' + $_.Exception.Message) -ForegroundColor Red
    Write-Host 'If necessary, connect USB, select Photo transfer / PTP, enable USB debugging, and authorize this computer.'
    Write-Host 'Keep the phone and computer on the same trusted local network during setup. Internet is not required.'
    exit 1
}
