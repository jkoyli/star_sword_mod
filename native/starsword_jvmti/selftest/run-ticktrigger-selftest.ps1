<#
.SYNOPSIS
  E6-B redundant tick trigger self test (JVMTI MethodEntry -> JNI Java bridge). Pure JDK, no game needed.

.DESCRIPTION
  Verifies the native agent's redundant-trigger path:
    1) java -agentpath:<dll>=tickmethod=...,tickthread=...,tickbridge=... starts a fixture JVM;
    2) fixture runs a thread with the declared name calling TTTarget.tick() many times;
    3) native enables MethodEntry only for that thread and calls TTBridge.gameTick() on each entry;
    4) fixture asserts the bridge got called (proving native MethodEntry -> Java works);
    5) an "other thread" with a different name calls the same method: events must be filtered out
       (bridge calls stay close to LOOPS, not double);
    6) no JVM crash; agent log contains ticktrigger.start/watch/done events.

.PARAMETER JdkHome
  JDK17 path. Default: $env:JDK_HOME > known local JDK17 > $env:JAVA_HOME.

.PARAMETER DllPath
  starsword_jvmti.dll path. Default: <repo>\native\starsword_jvmti\build-e6\starsword_jvmti.dll.

.PARAMETER Build
  Build the DLL first (gcc from the local native toolchain, output kept inside the workspace).

.PARAMETER Keep
  Keep the temp working dir.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-ticktrigger-selftest.ps1 -Build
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

function Write-Info([string]$msg) { Write-Host ("[ticktrigger] " + $msg) }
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

$work = Join-Path $env:TEMP ("ss-ticktrigger-" + (Get-Date -Format 'yyyyMMdd-HHmmss'))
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
    (Join-Path $fixtureSrc 'TTTarget.java') (Join-Path $fixtureSrc 'TTBridge.java') `
    (Join-Path $fixtureSrc 'TTTargetMain.java') *> (Join-Path $work 'javac.txt')
if ($LASTEXITCODE -ne 0) {
    Get-Content (Join-Path $work 'javac.txt') | ForEach-Object { Write-Host $_ }
    throw 'javac failed'
}
Write-Ok 'fixture compiles'

$agentLog = Join-Path $work 'ticktrigger.log'
$options = 'tickmethod=starsword.selftest.TTTarget:tick,' +
    'tickthread=ss-selftest-server-thread,' +
    'tickbridge=starsword.selftest.TTBridge:gameTick,' +
    'tickms=0,log=' + $agentLog
$java = Join-Path $jdk 'bin\java.exe'
$argList = @(
    ('-agentpath:' + $DllPath + '=' + $options),
    '-cp', $classes,
    'starsword.selftest.TTTargetMain'
)
$outFile = Join-Path $work 'fixture.out.txt'
Write-Info ("running: java -agentpath:" + $DllPath + "=...")
& $java @argList *> $outFile
$exit = $LASTEXITCODE
Write-Info "fixture exit=$exit"

$lines = @()
if (Test-Path $agentLog) { $lines = Get-Content $agentLog }
$fixtureOut = @()
if (Test-Path $outFile) { $fixtureOut = Get-Content $outFile }
$text = ($lines -join "`n")
$fixtureText = ($fixtureOut -join "`n")

Check ($exit -eq 0) ("fixture exit=0 (actual " + $exit + ")")
Check ($fixtureText -match 'SS_JYMTI TICKTRIGGER SELFTEST OK') 'fixture prints OK'
Check ($fixtureText -match 'RESULT calls=[1-9][0-9]{2,}') 'fixture behavior: native called Java bridge (calls>=100)'
Check ($text -match 'event=caps\.result .*methodEntry=1') 'capability: can_generate_method_entry_events'
Check ($text -match 'event=ticktrigger\.start ') 'agent log: ticktrigger.start'
Check ($text -match 'event=ticktrigger\.watch .*threadName=ss-selftest-server-thread .*ok=1') 'agent log: ticktrigger.watch on declared thread'
Check ($text -match 'event=ticktrigger\.done events=[1-9][0-9]* calls=[1-9][0-9]*') 'agent log: ticktrigger.done events/calls>0'
Check ($fixtureText -notmatch 'fatal error|hs_err|EXCEPTION_ACCESS_VIOLATION') 'no JVM crash/error'

Write-Host ''
if ($script:Failures.Count -eq 0) {
    Write-Host ("SS_JYMTI TICKTRIGGER SELFTEST OK (" + $script:CheckCount + " checks)") -ForegroundColor Green
    if ($Keep) { Write-Info ("kept: " + $work) }
    exit 0
}
Write-Host ("SS_JYMTI TICKTRIGGER SELFTEST FAILED (" + $script:Failures.Count + " failures, " +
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
