<#
.SYNOPSIS
  Build starsword_jvmti.dll with the bundled MinGW-w64 toolchain (CMake + Ninja).

.DESCRIPTION
  Repository-local, offline build entry. It fixes the two issues that made batch 2's
  native rebuild fail on this machine:

    1. MinHook headers/sources live in <repo>/native/minhook; CMakeLists.txt already
       wires them, and the Direct gcc branch below also passes them explicitly.
    2. The compiler temp directory must be a writable ASCII path. We set TMP/TEMP to
       <repo>/build/tmp-native (workspace-writable) instead of the toolchain's
       %LOCALAPPDATA%\native-toolchain\tmp.

  Output defaults to <repo>/native/starsword_jvmti/build-batch3/starsword_jvmti.dll.
  The build is offline: it only uses the local toolchain and the local JDK 17 headers.

.PARAMETER JdkHome
  JDK 17 home (must contain include/jvmti.h).

.PARAMETER BuildDir
  CMake build directory. Default: <repo>/native/starsword_jvmti/build-batch3.

.PARAMETER Toolchain
  native-toolchain root. Default: $env:NATIVE_TOOLCHAIN or %LOCALAPPDATA%\native-toolchain.

.PARAMETER Direct
  Skip CMake and invoke gcc directly (same flags CMakeLists uses, plus MinHook).

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\build-mingw.ps1
#>
[CmdletBinding()]
param(
    [string]$JdkHome = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot',
    [string]$BuildDir = '',
    [string]$Toolchain = '',
    [switch]$Direct
)

$ErrorActionPreference = 'Stop'
$repo = Split-Path -Parent (Split-Path -Parent $PSScriptRoot)
$srcDir = Join-Path $repo 'native\starsword_jvmti'
$mhRoot = Join-Path $repo 'native\minhook'
if (-not $BuildDir) { $BuildDir = Join-Path $srcDir 'build-batch3' }
if (-not $Toolchain) {
    $Toolchain = if ($env:NATIVE_TOOLCHAIN) { $env:NATIVE_TOOLCHAIN } else { Join-Path $env:LOCALAPPDATA 'native-toolchain' }
}

if (-not (Test-Path -LiteralPath (Join-Path $JdkHome 'include\jvmti.h'))) {
    throw "JDK 17 jvmti.h not found: $JdkHome"
}
$mhHeader = Join-Path $mhRoot 'include\MinHook.h'
if (-not (Test-Path -LiteralPath $mhHeader)) {
    throw "MinHook header not found: $mhHeader (vendored dependency native/minhook)"
}
foreach ($rel in @('src\hook.c', 'src\buffer.c', 'src\trampoline.c', 'src\hde\hde32.c', 'src\hde\hde64.c')) {
    $p = Join-Path $mhRoot $rel
    if (-not (Test-Path -LiteralPath $p)) { throw "MinHook source not found: $p" }
}

# Writable ASCII temp dir inside the workspace.
$tmp = Join-Path $repo 'build\tmp-native'
New-Item -ItemType Directory -Force -Path $tmp | Out-Null
$env:TMP = $tmp
$env:TEMP = $tmp
New-Item -ItemType Directory -Force -Path $BuildDir | Out-Null

$bin = Join-Path $Toolchain 'msys2\mingw64\bin'
if (-not (Test-Path -LiteralPath (Join-Path $bin 'gcc.exe'))) {
    throw "MinGW toolchain not found: $bin"
}
$env:PATH = $bin + ';' + $env:PATH
$env:NATIVE_TOOLCHAIN = $Toolchain
Write-Host "[native] toolchain = $Toolchain"
Write-Host "[native] TMP/TEMP  = $tmp"
Write-Host "[native] MinHook   = $mhRoot"

if (-not $Direct) {
    $cmake = Join-Path $bin 'cmake.exe'
    $jdkUnix = $JdkHome -replace '\\', '/'
    Write-Host '== CMake(Ninja) build =='
    & $cmake -S $srcDir -B $BuildDir -G Ninja "-DSS_JDK_HOME=$jdkUnix"
    if ($LASTEXITCODE -ne 0) { throw "cmake configure failed (exit=$LASTEXITCODE)" }
    & $cmake --build $BuildDir
    if ($LASTEXITCODE -ne 0) { throw "cmake build failed (exit=$LASTEXITCODE)" }
} else {
    Write-Host '== direct gcc build =='
    $args = @('-shared', '-O2', '-std=c11', '-Wall', '-Wextra',
        '-I', (Join-Path $JdkHome 'include'),
        '-I', (Join-Path $JdkHome 'include\win32'),
        '-I', (Join-Path $srcDir 'src'),
        '-I', (Join-Path $mhRoot 'include'),
        '-I', (Join-Path $mhRoot 'src\hde'))
    $sources = @()
    $sources += Get-ChildItem -LiteralPath (Join-Path $srcDir 'src') -Filter *.c | ForEach-Object { $_.FullName }
    $sources += @('src\hook.c', 'src\buffer.c', 'src\trampoline.c', 'src\hde\hde32.c', 'src\hde\hde64.c') |
        ForEach-Object { Join-Path $mhRoot $_ }
    $args += $sources
    $args += @('-o', (Join-Path $BuildDir 'starsword_jvmti.dll'))
    & (Join-Path $bin 'gcc.exe') @args
    if ($LASTEXITCODE -ne 0) { throw "gcc build failed (exit=$LASTEXITCODE)" }
}

$dll = Join-Path $BuildDir 'starsword_jvmti.dll'
if (-not (Test-Path -LiteralPath $dll)) { throw "build finished but DLL is missing: $dll" }
$exports = (& (Join-Path $bin 'objdump.exe') -p $dll | Out-String)
foreach ($sym in @('Agent_OnLoad', 'Agent_OnAttach', 'JNI_OnLoad')) {
    if ($exports -notmatch [regex]::Escape($sym)) { throw "DLL missing export: $sym" }
}
$sha = (Get-FileHash -LiteralPath $dll -Algorithm SHA256).Hash.ToLowerInvariant()
$size = (Get-Item -LiteralPath $dll).Length
Write-Host ''
Write-Host ("[OK] DLL = {0} ({1} bytes)" -f $dll, $size) -ForegroundColor Green
Write-Host ("[OK] sha256 = {0}" -f $sha) -ForegroundColor Green
Write-Host '[OK] exports = Agent_OnLoad / Agent_OnAttach / JNI_OnLoad' -ForegroundColor Green
exit 0
