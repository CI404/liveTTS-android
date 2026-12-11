#Requires -Version 5.1
<#
.SYNOPSIS
    Builds libllama_jni.so for Android from the read-only llama.cpp tree.

.DESCRIPTION
    Compiles llama.cpp + ggml as static libraries against the NDK toolchain and
    links them into one self-contained shared library per ABI:

        app/src/main/jniLibs/arm64-v8a/libllama_jni.so
        app/src/main/jniLibs/x86_64/libllama_jni.so

    The upstream llama.cpp checkout is only read, never modified. Build trees live under
    <repo>\build\native\<abi>.

.EXAMPLE
    pwsh -File scripts\build-llama.ps1
    pwsh -File scripts\build-llama.ps1 -Abi x86_64
    pwsh -File scripts\build-llama.ps1 -Clean
#>
[CmdletBinding()]
param(
    [ValidateSet('all', 'arm64-v8a', 'x86_64')]
    [string]$Abi = 'all',
    [switch]$Clean,
    [int]$Jobs = 0,
    # 默认取仓库/工作区里的 native/llama.cpp；clone 下来没有就用 -LlamaSrc 指定。
    # 这里刻意不写任何本机绝对路径，方便别人直接跑。
    [string]$LlamaSrc = '',
    # 留空则依次尝试 ANDROID_HOME / ANDROID_SDK_ROOT / 常见安装位置
    [string]$SdkRoot = ''
)

$ErrorActionPreference = 'Stop'

# ---- 路径解析（开源仓库里不能有本机绝对路径）----
if ([string]::IsNullOrWhiteSpace($LlamaSrc)) {
    $candidates = @(
        (Join-Path $PSScriptRoot '..\native\llama.cpp'),
        (Join-Path $PSScriptRoot '..\..\native\llama.cpp')
    )
    foreach ($c in $candidates) {
        if (Test-Path (Join-Path $c 'CMakeLists.txt')) { $LlamaSrc = (Resolve-Path $c).Path; break }
    }
}
if ([string]::IsNullOrWhiteSpace($LlamaSrc) -or -not (Test-Path (Join-Path $LlamaSrc 'CMakeLists.txt'))) {
    throw "找不到 llama.cpp 源码。请用 -LlamaSrc <目录> 指定（该目录下应有 CMakeLists.txt）。"
}

if ([string]::IsNullOrWhiteSpace($SdkRoot)) {
    foreach ($e in @($env:ANDROID_HOME, $env:ANDROID_SDK_ROOT)) {
        if (-not [string]::IsNullOrWhiteSpace($e) -and (Test-Path $e)) { $SdkRoot = $e; break }
    }
}
if ([string]::IsNullOrWhiteSpace($SdkRoot) -or -not (Test-Path $SdkRoot)) {
    throw "找不到 Android SDK。请设置 ANDROID_HOME 或用 -SdkRoot 指定。"
}


# Pinned by A1; change here and in scripts\NOTES-A1.md together.
$NdkVersion = '27.0.12077973'
$CmakeVersion = '3.22.1'
$ApiLevel = 26

$RepoRoot = Split-Path -Parent $PSScriptRoot
$NdkRoot = Join-Path $SdkRoot "ndk\$NdkVersion"
$CmakeBin = Join-Path $SdkRoot "cmake\$CmakeVersion\bin"
$CmakeExe = Join-Path $CmakeBin 'cmake.exe'
$NinjaExe = Join-Path $CmakeBin 'ninja.exe'
$ToolchainFile = Join-Path $NdkRoot 'build\cmake\android.toolchain.cmake'
$ReadElf = Join-Path $NdkRoot 'toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe'
$NativeDir = Join-Path $RepoRoot 'native'
$BuildRoot = Join-Path $RepoRoot 'build\native'
$JniLibsDir = Join-Path $RepoRoot 'app\src\main\jniLibs'

function Assert-File([string]$Path, [string]$What) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        throw "Missing $What : $Path"
    }
}

function Write-Step([string]$Message) {
    Write-Host ""
    Write-Host "==> $Message" -ForegroundColor Cyan
}

# PowerShell 5.1 raises NativeCommandError on the first stderr line of a native
# program when $ErrorActionPreference is Stop (cmake writes "CMAKE_BUILD_TYPE=..."
# to stderr, which would abort the build). Redirect through files instead of
# using "2>&1 | Tee-Object".
function Invoke-Native([string]$Exe, [string[]]$Arguments, [string]$LogFile) {
    $outFile = "$LogFile.out"
    $errFile = "$LogFile.err"
    $proc = Start-Process -FilePath $Exe -ArgumentList $Arguments -NoNewWindow -Wait -PassThru `
        -RedirectStandardOutput $outFile -RedirectStandardError $errFile
    $combined = @()
    if (Test-Path -LiteralPath $outFile) { $combined += Get-Content -LiteralPath $outFile }
    if (Test-Path -LiteralPath $errFile) { $combined += Get-Content -LiteralPath $errFile }
    $combined | Set-Content -LiteralPath $LogFile -Encoding UTF8
    Remove-Item -LiteralPath $outFile, $errFile -ErrorAction SilentlyContinue
    return $proc.ExitCode
}

# ---------------------------------------------------------------- preflight
Write-Step "preflight"
Assert-File $CmakeExe 'cmake.exe'
Assert-File $NinjaExe 'ninja.exe'
Assert-File $ToolchainFile 'NDK toolchain file'
Assert-File (Join-Path $LlamaSrc 'CMakeLists.txt') 'llama.cpp source'
Assert-File (Join-Path $NativeDir 'CMakeLists.txt') 'native/CMakeLists.txt'

$ndkProps = Join-Path $NdkRoot 'source.properties'
if (Test-Path -LiteralPath $ndkProps) {
    $rev = (Select-String -LiteralPath $ndkProps -Pattern '^Pkg.Revision').Line
    Write-Host "NDK      : $NdkRoot"
    Write-Host "           $rev"
}
Write-Host "CMake    : $(& $CmakeExe --version | Select-Object -First 1)"
Write-Host "llama.cpp: $LlamaSrc"
Write-Host "API level: $ApiLevel"

if ($Abi -eq 'all') {
    $abis = @('arm64-v8a', 'x86_64')
} else {
    $abis = @($Abi)
}

New-Item -ItemType Directory -Force -Path $BuildRoot | Out-Null

$summary = @()

foreach ($currentAbi in $abis) {
    $buildDir = Join-Path $BuildRoot $currentAbi
    $logFile = Join-Path $PSScriptRoot ("logs\build-llama-{0}.log" -f $currentAbi)
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $logFile) | Out-Null

    if ($Clean -and (Test-Path -LiteralPath $buildDir)) {
        Write-Step "clean $currentAbi"
        Remove-Item -LiteralPath $buildDir -Recurse -Force
    }

    Write-Step "configure $currentAbi"
    $configureArgs = @(
        '-S', $NativeDir,
        '-B', $buildDir,
        '-G', 'Ninja',
        "-DCMAKE_MAKE_PROGRAM=$NinjaExe",
        "-DCMAKE_TOOLCHAIN_FILE=$ToolchainFile",
        "-DANDROID_ABI=$currentAbi",
        "-DANDROID_PLATFORM=android-$ApiLevel",
        '-DANDROID_STL=c++_static',
        '-DCMAKE_BUILD_TYPE=Release',
        '-DCMAKE_POSITION_INDEPENDENT_CODE=ON',
        '-DCMAKE_EXPORT_COMPILE_COMMANDS=ON',
        "-DLLAMA_CPP_SRC=$LlamaSrc"
    )
    $configureExit = Invoke-Native -Exe $CmakeExe -Arguments $configureArgs -LogFile $logFile
    if ($configureExit -ne 0) {
        Write-Host "configure failed, last log lines:" -ForegroundColor Red
        Get-Content -LiteralPath $logFile -Tail 40
        throw "cmake configure failed for $currentAbi"
    }

    Write-Step "build $currentAbi"
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    $buildArgs = @('--build', $buildDir, '--target', 'llama_jni')
    if ($Jobs -gt 0) { $buildArgs += @('--parallel', "$Jobs") }
    $buildExit = Invoke-Native -Exe $CmakeExe -Arguments $buildArgs -LogFile $logFile
    $sw.Stop()
    if ($buildExit -ne 0) {
        Write-Host "build failed, last log lines:" -ForegroundColor Red
        Get-Content -LiteralPath $logFile -Tail 60
        throw "cmake build failed for $currentAbi"
    }

    $builtSo = Join-Path $buildDir "dist\$currentAbi\libllama_jni.so"
    Assert-File $builtSo "built libllama_jni.so ($currentAbi)"

    $targetDir = Join-Path $JniLibsDir $currentAbi
    New-Item -ItemType Directory -Force -Path $targetDir | Out-Null
    Copy-Item -LiteralPath $builtSo -Destination $targetDir -Force
    $finalSo = Join-Path $targetDir 'libllama_jni.so'
    $unstrippedBytes = (Get-Item -LiteralPath $finalSo).Length

    # Ship a stripped copy: Release builds keep full debug info in the .so and
    # the JNI wrapper does not need it. The unstripped file stays in the CMake
    # output tree for addr2line / ndk-stack when a native crash is reported.
    $stripExe = Join-Path $NdkRoot 'toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-strip.exe'
    if (Test-Path -LiteralPath $stripExe) {
        & $stripExe --strip-unneeded $finalSo
        if ($LASTEXITCODE -ne 0) {
            throw "llvm-strip failed for $currentAbi (exit $LASTEXITCODE)"
        }
    } else {
        Write-Host "    !! llvm-strip not found, shipping unstripped .so" -ForegroundColor Yellow
    }

    $sizeMb = [math]::Round((Get-Item -LiteralPath $finalSo).Length / 1MB, 2)
    $sizeBytes = (Get-Item -LiteralPath $finalSo).Length
    $unstrippedMb = [math]::Round($unstrippedBytes / 1MB, 2)

    $machine = 'unknown'
    if (Test-Path -LiteralPath $ReadElf) {
        $header = & $ReadElf -h $finalSo
        $m = $header | Select-String -Pattern 'Machine:'
        if ($m) { $machine = ($m.Line -split ':', 2)[1].Trim() }
    }

    Write-Host ("    -> {0}  stripped {1} MB ({2} bytes), unstripped {3} MB  [{4}]  {5:N1}s" -f `
        $targetDir, $sizeMb, $sizeBytes, $unstrippedMb, $machine, $sw.Elapsed.TotalSeconds) -ForegroundColor Green

    $summary += [pscustomobject]@{
        Abi = $currentAbi
        StrippedMb = $sizeMb
        StrippedBytes = $sizeBytes
        UnstrippedMb = $unstrippedMb
        Seconds = [math]::Round($sw.Elapsed.TotalSeconds, 1)
        Machine = $machine
        Path = $finalSo
    }
}

Write-Step "summary"
$summary | Format-Table -AutoSize Abi, StrippedMb, StrippedBytes, UnstrippedMb, Seconds, Machine | Out-Host

foreach ($row in $summary) {
    if (Test-Path -LiteralPath $ReadElf) {
        $symbols = & $ReadElf --dyn-syms $row.Path | Select-String -Pattern 'Java_com_livetts_'
        Write-Host ("{0}: {1} exported JNI symbol(s)" -f $row.Abi, $symbols.Count)
        foreach ($s in $symbols) {
            Write-Host ("    " + $s.Line.Trim())
        }
    }
}

Write-Host ""
Write-Host "OK. Artifacts copied to app\src\main\jniLibs\<abi>\libllama_jni.so" -ForegroundColor Green
