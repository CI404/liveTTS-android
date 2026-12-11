#Requires -Version 5.1
<#
.SYNOPSIS
    Builds the debug APK with the pinned Android SDK / JDK.

.DESCRIPTION
    Wraps .\gradlew.bat so that JAVA_HOME and the SDK location never depend on
    the shell environment. Reports the APK path and size on success.

.EXAMPLE
    pwsh -File scripts\build-apk.ps1
    pwsh -File scripts\build-apk.ps1 -NoExternalAssets
    pwsh -File scripts\build-apk.ps1 -Task installDebug
#>
[CmdletBinding()]
param(
    [string]$Task = 'assembleDebug',
    [switch]$NoExternalAssets,
    [switch]$Clean,
    [string]$SdkRoot = ''
)

$ErrorActionPreference = 'Stop'

# ---- SDK 路径解析（开源仓库里不能有本机绝对路径）----
if ([string]::IsNullOrWhiteSpace($SdkRoot)) {
    foreach ($e in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)) {
        if (-not [string]::IsNullOrWhiteSpace($e) -and (Test-Path $e)) { $SdkRoot = $e; break }
    }
}
if ([string]::IsNullOrWhiteSpace($SdkRoot)) {
    $localProps = Join-Path $PSScriptRoot '..\local.properties'
    if (Test-Path $localProps) {
        $line = Select-String -Path $localProps -Pattern '^sdk\.dir=' | Select-Object -First 1
        if ($line) { $SdkRoot = ($line.Line -replace '^sdk\.dir=', '').Trim() }
    }
}
if ([string]::IsNullOrWhiteSpace($SdkRoot) -or -not (Test-Path $SdkRoot)) {
    throw "找不到 Android SDK。请设置 ANDROID_HOME，或在 local.properties 里写 sdk.dir=<路径>。"
}


$RepoRoot = Split-Path -Parent $PSScriptRoot
$Gradlew = Join-Path $RepoRoot 'gradlew.bat'
$JdkHome = Join-Path $RepoRoot 'jdk'

# Prefer the JDK that is pinned in gradle.properties; only used to locate it.
$pinnedJdk = Get-ChildItem -LiteralPath $JdkHome -Directory -ErrorAction SilentlyContinue |
    Where-Object { Test-Path -LiteralPath (Join-Path $_.FullName 'bin\javac.exe') } |
    Sort-Object Name |
    Select-Object -First 1

if ($pinnedJdk) {
    $env:JAVA_HOME = $pinnedJdk.FullName
} else {
    $env:JAVA_HOME = 'C:\Program Files\Android\Android Studio\jbr'
}

$env:ANDROID_HOME = $SdkRoot
$env:ANDROID_SDK_ROOT = $SdkRoot

if (-not (Test-Path -LiteralPath $Gradlew)) {
    throw "gradlew.bat not found: $Gradlew"
}

$gradleArgs = @($Task, '--console=plain')
if ($Clean) { $gradleArgs += 'clean' }
if ($NoExternalAssets) { $gradleArgs += '-PlivettsExternalAssets=false' }

Write-Host "JAVA_HOME    = $env:JAVA_HOME"
Write-Host "ANDROID_HOME = $env:ANDROID_HOME"
Write-Host "gradlew      = $Task"
Write-Host ""

$sw = [System.Diagnostics.Stopwatch]::StartNew()
Push-Location $RepoRoot
try {
    & $Gradlew @gradleArgs
    $exit = $LASTEXITCODE
} finally {
    Pop-Location
}
$sw.Stop()

if ($exit -ne 0) {
    throw "Gradle task '$Task' failed with exit code $exit after $([math]::Round($sw.Elapsed.TotalSeconds,1))s"
}

Write-Host ""
Write-Host ("BUILD OK in {0:N1}s" -f $sw.Elapsed.TotalSeconds) -ForegroundColor Green

$apk = Join-Path $RepoRoot 'app\build\outputs\apk\debug\app-debug.apk'
if (Test-Path -LiteralPath $apk) {
    $item = Get-Item -LiteralPath $apk
    Write-Host ("APK  : {0}" -f $item.FullName)
    Write-Host ("SIZE : {0} MB ({1} bytes)" -f [math]::Round($item.Length / 1MB, 2), $item.Length)
}
