# tools/hotkey/build-hotkey.ps1
#
# Build hotkey.exe with the local offline MinGW toolchain.
# (ASCII-only on purpose: Windows PowerShell 5.1 reads BOM-less .ps1 as ANSI,
#  and non-ASCII comments can corrupt parsing. README.md carries the Chinese docs.)
#
# Usage (from any directory in the repo):
#   powershell -NoProfile -ExecutionPolicy Bypass -File tools/hotkey/build-hotkey.ps1
#   pwsh -File tools/hotkey/build-hotkey.ps1        # if PowerShell 7 is installed
#
# Success: prints the absolute exe path and size, exits 0.
# Failure: throws / exits non-zero.

[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'

$toolDir = $PSScriptRoot
$repoRoot = (Resolve-Path -LiteralPath (Join-Path $toolDir '..\..')).Path

# Reuse the shared toolchain bootstrap: prepends mingw64\bin to PATH and points
# TMP/TEMP at an ASCII-only directory (as.exe/ld.exe cannot handle CJK paths).
$envScript = Join-Path $env:LOCALAPPDATA 'native-toolchain\env.ps1'
if (-not (Test-Path -LiteralPath $envScript)) {
    throw "[hotkey] missing toolchain env script: $envScript"
}
. $envScript

$bin = Join-Path $env:LOCALAPPDATA 'native-toolchain\msys2\mingw64\bin'
$gcc = Join-Path $bin 'gcc.exe'
if (-not (Test-Path -LiteralPath $gcc)) {
    throw "[hotkey] missing gcc.exe: $gcc"
}

$buildDir = Join-Path $toolDir 'build'
New-Item -ItemType Directory -Force -Path $buildDir | Out-Null
$source = Join-Path $toolDir 'hotkey.c'
$exe = Join-Path $buildDir 'hotkey.exe'
if (-not (Test-Path -LiteralPath $source)) {
    throw "[hotkey] missing source: $source"
}

Push-Location $repoRoot
try {
    Write-Host "[hotkey] gcc = $gcc"
    Write-Host "[hotkey] TMP = $env:TMP"
    Write-Host "[hotkey] compile tools\hotkey\hotkey.c -> tools\hotkey\build\hotkey.exe"
    # Plain Win32 console app; no -municode (argv stays ANSI). No extra libs.
    & $gcc -O2 -Wall -Wextra -std=gnu99 `
        -o 'tools\hotkey\build\hotkey.exe' `
        'tools\hotkey\hotkey.c' `
        -luser32 -ladvapi32
    $compileExit = $LASTEXITCODE
} finally {
    Pop-Location
}

if ($compileExit -ne 0) {
    throw "[hotkey] gcc failed (exit $compileExit)"
}
if (-not (Test-Path -LiteralPath $exe)) {
    throw "[hotkey] gcc returned 0 but exe is missing: $exe"
}

$item = Get-Item -LiteralPath $exe
Write-Host ("[hotkey] ok: {0} ({1} bytes)" -f $item.FullName, $item.Length)
exit 0
