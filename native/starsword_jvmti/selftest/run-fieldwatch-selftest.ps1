<#
.SYNOPSIS
  E6 field-write gate (FieldModification watch) self test. Pure JDK + synthetic fixture, no game needed.

.DESCRIPTION
  Verifies the native agent's FieldModification path:
    1) java -agentpath:<dll>=... starts a fixture JVM (onload path, no cross-process attach);
    2) fixture writes a watched private object field of a "protected" object via bytecode PUT;
    3) native callback must restore the field immediately (null mode) and log `fieldwatch.restore`;
    4) writes to an unprotected object must NOT be restored (no false positives);
    5) native fieldreport callback must increment the Java-side restore counter;
    6) agent log must contain fieldwatch.start/watch/arm/restore/done events.

.PARAMETER JdkHome
  JDK17 path. Default: $env:JDK_HOME > known local JDK17 > $env:JAVA_HOME.

.PARAMETER DllPath
  starsword_jvmti.dll path. Default: <repo>\native\starsword_jvmti\build-e6\starsword_jvmti.dll.

.PARAMETER Build
  Build the DLL first (gcc from the local native toolchain, output kept inside the workspace).

.PARAMETER Keep
  Keep the temp working dir (classes / agent log / console output).

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-fieldwatch-selftest.ps1 -Build
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$DllPath = "",
    [switch]$Build,
    [switch]$Keep
)

$ErrorActionPreference = 'Stop'
$script:Failures = New-Object System.Collections.ArrayList
$script:CheckCount = 0

function Write-Info([string]$msg) { Write-Host ("[fieldwatch] " + $msg) }
function Write-Ok([string]$msg) { $script:CheckCount++; Write-Host ("[ ok ] " + $msg) }
function Add-Failure([string]$msg) {
    [void]$script:Failures.Add($msg)
    Write-Host ("[FAIL] " + $msg) -ForegroundColor Red
}
function Check([bool]$condition, [string]$msg) {
    if ($condition) { Write-Ok $msg } else { Add-Failure $msg }
}

function Find-Jdk17([string]$explicit) {
    $candidates = @()
    if ($explicit) { $candidates += $explicit }
    if ($env:JDK_HOME) { $candidates += $env:JDK_HOME }
    $candidates += 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    foreach ($candidate in $candidates) {
        if ($candidate -and (Test-Path (Join-Path $candidate 'bin\javac.exe')) -and
            (Test-Path (Join-Path $candidate 'include\jvmti.h'))) {
            return $candidate
        }
    }
    throw 'JDK 17 (with include/jvmti.h) not found. Pass -JdkHome.'
}

$repo = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
$jdk = Find-Jdk17 $JdkHome
Write-Info "JDK = $jdk"

$toolchainGcc = 'C:\Users\luoxi\AppData\Local\native-toolchain\msys2\mingw64\bin\gcc.exe'
if (-not $DllPath) {
    $DllPath = Join-Path $repo 'native\starsword_jvmti\build-e6\starsword_jvmti.dll'
}

$work = Join-Path $env:TEMP ("ss-fieldwatch-" + (Get-Date -Format 'yyyyMMdd-HHmmss'))
New-Item -ItemType Directory -Force -Path $work | Out-Null

function Build-Dll() {
    if (-not (Test-Path $toolchainGcc)) {
        throw "gcc not found: $toolchainGcc (install native toolchain or pass -DllPath)"
    }
    $srcDir = Join-Path $repo 'native\starsword_jvmti\src'
    $outDir = Split-Path -Parent $DllPath
    New-Item -ItemType Directory -Force -Path (Join-Path $outDir 'tmp') | Out-Null
    $env:TMP = Join-Path $outDir 'tmp'
    $env:TEMP = $env:TMP
    $env:PATH = (Split-Path -Parent $toolchainGcc) + ';' + $env:PATH
    $srcs = (Get-ChildItem -LiteralPath $srcDir -Filter *.c | ForEach-Object { $_.FullName }) -join ' '
    $log = Join-Path $outDir 'gcc.log'
    $cmd = '"' + $toolchainGcc + '" -shared -O2 -std=c11 -Wall -Wextra ' +
        '-I "' + (Join-Path $jdk 'include') + '" ' +
        '-I "' + (Join-Path $jdk 'include\win32') + '" ' +
        '-I "' + $srcDir + '" ' + $srcs + ' -o "' + $DllPath + '"'
    cmd /c ($cmd + ' > "' + $log + '" 2>&1')
    if ($LASTEXITCODE -ne 0) {
        Get-Content $log | ForEach-Object { Write-Host $_ }
        throw "gcc failed (exit=$LASTEXITCODE)"
    }
    Write-Info ("DLL built: " + $DllPath + " (" + (Get-Item $DllPath).Length + " bytes)")
}

if ($Build -or -not (Test-Path $DllPath)) {
    Build-Dll
} else {
    Write-Info ("DLL = " + $DllPath + " (" + (Get-Item $DllPath).Length + " bytes)")
}

$classes = Join-Path $work 'classes'
New-Item -ItemType Directory -Force -Path $classes | Out-Null
$fixtureSrc = Join-Path $repo 'native\starsword_jvmti\selftest\src\starsword\selftest'
& (Join-Path $jdk 'bin\javac.exe') -encoding UTF-8 -d $classes `
    (Join-Path $fixtureSrc 'FWTarget.java') (Join-Path $fixtureSrc 'FWTargetMain.java') *> (Join-Path $work 'javac.txt')
if ($LASTEXITCODE -ne 0) {
    Get-Content (Join-Path $work 'javac.txt') | ForEach-Object { Write-Host $_ }
    throw 'javac failed'
}
Write-Ok 'fixture compiles'

$agentLog = Join-Path $work 'fieldwatch.log'
$options = 'fieldwatch=starsword.selftest.FWTarget:payload,' +
    'fieldguard=starsword.selftest.FWTarget:watchedEntities,' +
    'fieldreport=starsword.selftest.FWTarget:noteNativeRestore,' +
    'fieldbackup=starsword.selftest.FWTarget:backup,fieldbackupms=500,' +
    'fieldwatchms=200,log=' + $agentLog
$java = Join-Path $jdk 'bin\java.exe'
$argList = @(
    ('-agentpath:' + $DllPath + '=' + $options),
    '-cp', $classes,
    'starsword.selftest.FWTargetMain'
)
$outFile = Join-Path $work 'fixture.out.txt'
$errFile = Join-Path $work 'fixture.err.txt'
Write-Info ("running: java -agentpath:" + $DllPath + "=...")
# 注意：受限环境里 Start-Process 可能被拒（Win32Exception）；只用"直接调用 + 文件重定向"。
Write-Info ('cache debug: javaExists=' + (Test-Path $java) + ' argCount=' + $argList.Count + ' arg0=' + $argList[0])
& $java @argList *> $outFile
$exit = $LASTEXITCODE
Write-Info "fixture exit=$exit"

$lines = @()
if (Test-Path $agentLog) { $lines = Get-Content $agentLog }
$fixtureOut = @()
if (Test-Path $outFile) { $fixtureOut = Get-Content $outFile }
$fixtureErr = @()
if (Test-Path $errFile) { $fixtureErr = Get-Content $errFile }

Check ($exit -eq 0) ("fixture exit=0 (actual " + $exit + ")")
Check (($fixtureOut -join "`n") -match 'SS_JYMTI FIELDWATCH SELFTEST OK') 'fixture prints OK'
Check (($fixtureOut -join "`n") -match 'RESULT OK') 'fixture behavior assertions pass'
Check (($lines -join "`n") -match 'event=fieldwatch\.start targets=1') 'agent log: fieldwatch.start targets=1'
Check (($lines -join "`n") -match 'event=fieldwatch\.watch .*field=payload .*ok=1') 'agent log: fieldwatch.watch field=payload ok=1'
Check (($lines -join "`n") -match 'event=fieldwatch\.arm armed=1') 'agent log: fieldwatch.arm armed=1'
Check (($lines -join "`n") -match 'event=fieldwatch\.restore field=payload') 'agent log: fieldwatch.restore field=payload'
Check (($lines -join "`n") -match 'event=fieldwatch\.done .*restores=[1-9]') 'agent log: fieldwatch.done restores>0'
Check (($lines -join "`n") -match 'event=fieldwatch\.backup armed=[1-9]') 'agent log: fieldwatch.backup (native -> Java 回灌)'
Check (($fixtureOut -join "`n") -match 'BACKUP ok') 'fixture: Java table cleared then restored by native backup'
Check (($lines -join "`n") -match 'event=caps\.result .*fieldModification=1') 'capability: can_generate_field_modification_events'
Check (($fixtureOut -join "`n") -match 'restores=[1-9]') 'java-side fieldreport callback counted restores'
Check (($fixtureErr -join "`n") -notmatch 'fatal error|hs_err|EXCEPTION_ACCESS_VIOLATION') 'no JVM crash/error'

Write-Host ''
if ($script:Failures.Count -eq 0) {
    Write-Host ("SS_JYMTI FIELDWATCH SELFTEST OK (" + $script:CheckCount + " checks)") -ForegroundColor Green
    if ($Keep) { Write-Info ("kept: " + $work) }
    exit 0
}
Write-Host ("SS_JYMTI FIELDWATCH SELFTEST FAILED (" + $script:Failures.Count + " failures, " +
    $script:CheckCount + " checks)") -ForegroundColor Red
Write-Info ("work dir: " + $work)
Write-Info ("agent log: " + $agentLog)
if ($fixtureOut.Count -gt 0) {
    Write-Host '--- fixture out (tail) ---'
    $fixtureOut | Select-Object -Last 20 | ForEach-Object { Write-Host $_ }
}
if ($lines.Count -gt 0) {
    Write-Host '--- agent log (tail) ---'
    $lines | Select-Object -Last 30 | ForEach-Object { Write-Host $_ }
}
exit 1
