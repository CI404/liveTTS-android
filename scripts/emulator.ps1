#Requires -Version 5.1
<#
.SYNOPSIS
    Creates / starts / stops the shared test AVD used to verify the APK.

.DESCRIPTION
    Default AVD: livetts_test (x86_64). The image that is actually installed on
    this machine is android-37.0 google_apis_playstore x86_64; pass -SystemImage
    to switch (for example to system-images;android-33;default;x86_64 once it is
    downloaded).

    Boots headless (-no-window) with software GPU so screencap works on a
    machine without a usable desktop compositor.

.EXAMPLE
    pwsh -File scripts\emulator.ps1 -Action up
    pwsh -File scripts\emulator.ps1 -Action status
    pwsh -File scripts\emulator.ps1 -Action down
#>
[CmdletBinding()]
param(
    [ValidateSet('up', 'down', 'status', 'create')]
    [string]$Action = 'up',
    [string]$AvdName = 'livetts_test',
    [string]$SystemImage = 'system-images;android-33;default;x86_64',
    [string]$Device = 'medium_phone',
    [string]$GpuMode = 'swiftshader',
    [int]$MemoryMb = 3072,
    [switch]$Windowed,
    [int]$BootTimeoutSec = 300,
    [string]$SdkRoot = 'C:\Users\CI404\AppData\Local\Android\Sdk'
)

# Windows PowerShell 5.1 turns any native stderr line into a terminating error
# when this is 'Stop', and both avdmanager and adb write warnings to stderr.
# Every failure path below throws explicitly instead.
$ErrorActionPreference = 'Continue'

$Adb = Join-Path $SdkRoot 'platform-tools\adb.exe'
$Emulator = Join-Path $SdkRoot 'emulator\emulator.exe'
$AvdManager = Join-Path $SdkRoot 'cmdline-tools\latest\bin\avdmanager.bat'

function Test-AvdExists([string]$Name) {
    $list = & $AvdManager list avd 2>&1
    return [bool]($list | Select-String -SimpleMatch "Name: $Name")
}

function New-TestAvd {
    if (Test-AvdExists $AvdName) {
        Write-Host "AVD $AvdName already exists"
        return
    }
    Write-Host "Creating AVD $AvdName from $SystemImage"
    $createArgs = @('create', 'avd', '-n', $AvdName, '-k', $SystemImage, '--force')
    if ($Device) { $createArgs += @('-d', $Device) }
    'no' | & $AvdManager @createArgs 2>&1 | ForEach-Object { Write-Host "  $_" }
    if (-not (Test-AvdExists $AvdName)) {
        throw "Failed to create AVD $AvdName"
    }
}

function Get-BootState {
    $state = & $Adb shell getprop sys.boot_completed 2>&1
    return ($state -join '').Trim()
}

switch ($Action) {
    'create' {
        New-TestAvd
        break
    }
    'status' {
        & $Adb devices -l
        Write-Host ("boot_completed = '{0}'" -f (Get-BootState))
        break
    }
    'down' {
        & $Adb emu kill 2>&1 | ForEach-Object { Write-Host $_ }
        Write-Host 'emulator stopped'
        break
    }
    'up' {
        New-TestAvd

        & $Adb start-server | Out-Null
        $devices = (& $Adb devices) -join "`n"
        if ($devices -match 'emulator-\d+\s+device') {
            Write-Host 'An emulator is already attached, reusing it'
        } else {
            $emuArgs = @(
                '-avd', $AvdName,
                '-no-boot-anim',
                '-no-snapshot',
                '-no-audio',
                '-gpu', $GpuMode,
                '-memory', "$MemoryMb",
                '-netdelay', 'none',
                '-netfast'
            )
            if (-not $Windowed) { $emuArgs += '-no-window' }

            Write-Host ("Starting emulator: {0} {1}" -f $Emulator, ($emuArgs -join ' '))
            Start-Process -FilePath $Emulator -ArgumentList $emuArgs -WindowStyle Hidden | Out-Null
        }

        Write-Host 'Waiting for boot (this is the slow part on first start) ...'
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        while ($sw.Elapsed.TotalSeconds -lt $BootTimeoutSec) {
            Start-Sleep -Seconds 5
            if ((Get-BootState) -eq '1') {
                $pkg = & $Adb shell getprop ro.build.version.sdk 2>&1
                Write-Host ("Booted in {0:N0}s (API {1})" -f $sw.Elapsed.TotalSeconds, (($pkg -join '').Trim())) -ForegroundColor Green
                & $Adb shell wm size
                return
            }
        }
        throw "Emulator did not finish booting within $BootTimeoutSec seconds"
    }
}
