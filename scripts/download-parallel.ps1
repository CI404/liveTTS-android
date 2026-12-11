#Requires -Version 5.1
<#
.SYNOPSIS
    Segmented HTTP(S) downloader for the big toolchain archives.

.DESCRIPTION
    Per-connection throughput on this machine is limited (roughly 280 KB/s from
    dl.google.com), so large archives are fetched as N byte ranges in parallel
    and concatenated in order. Safe to re-run: completed parts are kept, the
    final size is verified against Content-Length.

.EXAMPLE
    pwsh -File scripts\download-parallel.ps1 -Url https://x/y.zip -OutFile <输出文件>.zip -Parts 8
#>
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)][string]$Url,
    [Parameter(Mandatory = $true)][string]$OutFile,
    [int]$Parts = 8,
    [int]$Retries = 6,
    [string]$CurlExe = 'C:\Windows\System32\curl.exe'
)

$ErrorActionPreference = 'Stop'

function Get-RemoteSize([string]$Target) {
    $headers = & $CurlExe -sIL -m 30 --retry 3 $Target 2>&1
    $line = $headers | Select-String -Pattern '^content-length:\s*(\d+)' -CaseSensitive:$false |
        Select-Object -Last 1
    if (-not $line) { return 0 }
    return [int64]$line.Matches[0].Groups[1].Value
}

$remoteSize = Get-RemoteSize $Url
if ($remoteSize -le 0) {
    throw "Could not read Content-Length for $Url"
}
Write-Host ("remote size : {0} bytes ({1} MB)" -f $remoteSize, [math]::Round($remoteSize / 1MB, 1))

if ((Test-Path -LiteralPath $OutFile) -and ((Get-Item -LiteralPath $OutFile).Length -eq $remoteSize)) {
    Write-Host "already complete: $OutFile"
    return
}

$partsDir = "$OutFile.parts"
New-Item -ItemType Directory -Force -Path $partsDir | Out-Null

$chunk = [int64][math]::Ceiling($remoteSize / $Parts)
$jobs = @()

for ($i = 0; $i -lt $Parts; $i++) {
    $start = $i * $chunk
    if ($start -ge $remoteSize) { continue }
    $end = [math]::Min($start + $chunk - 1, $remoteSize - 1)
    $expected = $end - $start + 1
    $partFile = Join-Path $partsDir ("part{0:D2}" -f $i)
    $jobs += [pscustomobject]@{
        Index = $i
        Start = $start
        End = $end
        Expected = $expected
        File = $partFile
    }
}

$sw = [System.Diagnostics.Stopwatch]::StartNew()
$running = @()

foreach ($job in $jobs) {
    $have = 0
    if (Test-Path -LiteralPath $job.File) { $have = (Get-Item -LiteralPath $job.File).Length }
    if ($have -eq $job.Expected) { continue }

    $proc = Start-Process -FilePath $CurlExe `
        -ArgumentList @('-sL', '--retry', "$Retries", '--retry-delay', '2',
        '-r', ("{0}-{1}" -f $job.Start, $job.End), '-o', $job.File, $Url) `
        -WindowStyle Hidden -PassThru
    $running += [pscustomobject]@{ Job = $job; Proc = $proc }
    Write-Host ("part {0:D2} : {1} .. {2} ({3} MB)" -f $job.Index, $job.Start, $job.End, [math]::Round($job.Expected / 1MB, 1))
}

Write-Host ("downloading {0} segment(s) in parallel ..." -f @($running).Count)
$lastReport = [datetime]::MinValue
while (@($running).Count -gt 0) {
    Start-Sleep -Seconds 10
    $stillRunning = @()
    foreach ($r in @($running)) {
        if (-not $r.Proc.HasExited) { $stillRunning += $r }
    }
    $running = $stillRunning
    $have = 0
    foreach ($job in $jobs) {
        if (Test-Path -LiteralPath $job.File) { $have += (Get-Item -LiteralPath $job.File).Length }
    }
    if (((Get-Date) - $lastReport).TotalSeconds -ge 20) {
        $lastReport = Get-Date
        $pct = [math]::Round(100 * $have / $remoteSize, 1)
        $rate = [math]::Round($have / 1KB / [math]::Max($sw.Elapsed.TotalSeconds, 1), 0)
        Write-Host ("  {0,5}%  {1,7} MB / {2} MB  {3} KB/s  ({4:N0}s)" -f `
            $pct, [math]::Round($have / 1MB, 1), [math]::Round($remoteSize / 1MB, 0), $rate, $sw.Elapsed.TotalSeconds)
    }
}

$missing = @()
foreach ($job in $jobs) {
    $have = 0
    if (Test-Path -LiteralPath $job.File) { $have = (Get-Item -LiteralPath $job.File).Length }
    if ($have -ne $job.Expected) {
        $missing += ("part{0} expected {1} got {2}" -f $job.Index, $job.Expected, $have)
    }
}
if ($missing.Count -gt 0) {
    throw ("incomplete segments: " + ($missing -join '; '))
}

Write-Host "concatenating ..."
if (Test-Path -LiteralPath $OutFile) { Remove-Item -LiteralPath $OutFile -Force }
$out = [System.IO.File]::Create($OutFile)
try {
    foreach ($job in $jobs) {
        $in = [System.IO.File]::OpenRead($job.File)
        try { $in.CopyTo($out) } finally { $in.Dispose() }
    }
} finally {
    $out.Dispose()
}

$finalSize = (Get-Item -LiteralPath $OutFile).Length
$sw.Stop()
if ($finalSize -ne $remoteSize) {
    throw "size mismatch after concat: $finalSize vs $remoteSize"
}

Remove-Item -LiteralPath $partsDir -Recurse -Force
Write-Host ("OK {0} bytes ({1} MB) in {2:N0}s" -f $finalSize, [math]::Round($finalSize / 1MB, 1), $sw.Elapsed.TotalSeconds) -ForegroundColor Green
