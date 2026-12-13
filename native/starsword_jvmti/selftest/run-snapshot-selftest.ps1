<#
.SYNOPSIS
  JVMTI function-table private snapshot self test. Pure JDK + synthetic fixture, no game needed.

.DESCRIPTION
  Verifies the native agent's snapshot / tablewatch / shield path with -agentpath (onload mode):

    a) snapshot=on,snapshottest=getversion
       -> log has `jvmti.snapshot taken=1 size=... funcs=6`
       -> log has `jvmti.shield TEST ok=1 direct=err snapshot=ok`
          (the global GetVersionNumber slot is swapped to a NOT_AVAILABLE stub; the original
          env must fail, the private snapshot copy must still succeed)
    b) snapshot=off
       -> no `jvmti.snapshot.*` and no `jvmti.shield` lines; the agent still works (fail-open)
    c) snapshot=on,tablewatch=500
       -> `jvmti.tablewatch.start`, and no `jvmti.table.changed` while the table is untouched

.PARAMETER JdkHome
  JDK17 path. Default: $env:JDK_HOME > known local JDK17 > $env:JAVA_HOME.

.PARAMETER DllPath
  starsword_jvmti.dll path. Default: <repo>\native\starsword_jvmti\build-snap\starsword_jvmti.dll
  (deliberately NOT build-e6: the snapshot build must not overwrite the previous artifact).

.PARAMETER Build
  Build the DLL first with gcc from the local native toolchain (output kept in build-snap).

.PARAMETER Keep
  Keep the temp working dir (classes / agent logs / console output).

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-snapshot-selftest.ps1 -Build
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

function Write-Info([string]$msg) { Write-Host ("[snapshot] " + $msg) }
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

$toolchainGcc = "$env:LOCALAPPDATA\native-toolchain\msys2\mingw64\bin\gcc.exe"
if (-not $DllPath) {
    $DllPath = Join-Path $repo 'native\starsword_jvmti\build-snap\starsword_jvmti.dll'
}

$work = Join-Path $env:TEMP ("ss-snapshot-" + (Get-Date -Format 'yyyyMMdd-HHmmss'))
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
    (Join-Path $fixtureSrc 'DummyMain.java') `
    (Join-Path $fixtureSrc 'Sample.java') `
    (Join-Path $fixtureSrc 'SampleAux.java') *> (Join-Path $work 'javac.txt')
if ($LASTEXITCODE -ne 0) {
    Get-Content (Join-Path $work 'javac.txt') | ForEach-Object { Write-Host $_ }
    throw 'javac failed'
}
Write-Ok 'fixture compiles'

$marker = Join-Path $work 'go.load'
Set-Content -LiteralPath $marker -Value 'go' -Encoding Ascii

$java = Join-Path $jdk 'bin\java.exe'

function Invoke-SnapshotCase([string]$name, [string]$optionsSuffix) {
    $agentLog = Join-Path $work ($name + '.log')
    $outFile = Join-Path $work ($name + '.out.txt')
    $options = $optionsSuffix + ',log=' + $agentLog
    $argList = @(
        ('-agentpath:' + $DllPath + '=' + $options),
        '-cp', $classes,
        'starsword.selftest.DummyMain', $marker, '10'
    )
    Write-Info ("running case " + $name + ": java -agentpath:" + $DllPath + "=...")
    & $java @argList *> $outFile
    $exit = $LASTEXITCODE
    $lines = @()
    if (Test-Path -LiteralPath $agentLog) { $lines = Get-Content -LiteralPath $agentLog }
    $out = @()
    if (Test-Path -LiteralPath $outFile) { $out = Get-Content -LiteralPath $outFile }
    return [pscustomobject]@{
        Name = $name
        Exit = $exit
        Log = ($lines -join "`n")
        Out = ($out -join "`n")
        LogPath = $agentLog
        OutPath = $outFile
    }
}

# ---- case a: snapshot on + shield test ------------------------------------
$a = Invoke-SnapshotCase 'snapshot-shield' 'snapshot=on,snapshottest=getversion'
Check ($a.Exit -eq 0) ("case a exit=0 (actual " + $a.Exit + ")")
Check ($a.Out -match 'DONE') 'case a fixture reached DONE'
Check ($a.Log -match 'event=jvmti\.snapshot taken=1 size=\d+ funcs=6') 'case a log: jvmti.snapshot taken=1 size=... funcs=6'
Check ($a.Log -match 'event=jvmti\.shield TEST ok=1 direct=err snapshot=ok') 'case a log: jvmti.shield TEST ok=1 direct=err snapshot=ok'
Check ($a.Log -notmatch 'event=jvmti\.shield TEST restore\.fail') 'case a log: no jvmti.shield TEST restore.fail'
Check ($a.Log -match 'event=jvmti\.version ok=1') 'case a log: jvmti.version ok=1 (wrapper path works)'
Check ($a.Log -match 'event=agent\.ready') 'case a log: agent.ready'
Check ($a.Out -notmatch 'hs_err|EXCEPTION_ACCESS_VIOLATION|fatal error') 'case a no JVM crash'

# ---- case b: snapshot off (fail-open, no snapshot/shield logs) ------------
$b = Invoke-SnapshotCase 'snapshot-off' 'snapshot=off,snapshottest=getversion'
Check ($b.Exit -eq 0) ("case b exit=0 (actual " + $b.Exit + ")")
Check ($b.Out -match 'DONE') 'case b fixture reached DONE (agent still works)'
Check ($b.Log -notmatch 'event=jvmti\.snapshot') 'case b log: no jvmti.snapshot line'
Check ($b.Log -notmatch 'event=jvmti\.shield') 'case b log: no jvmti.shield line (test ignored)'
Check ($b.Log -match 'event=agent\.ready' -and $b.Log -match 'event=classes\.summary') 'case b log: agent.ready + classes.summary present'
Check ($b.Out -notmatch 'hs_err|EXCEPTION_ACCESS_VIOLATION|fatal error') 'case b no JVM crash'

# ---- case c: tablewatch on, table untouched -> quiet ----------------------
$c = Invoke-SnapshotCase 'tablewatch-quiet' 'snapshot=on,tablewatch=500'
Check ($c.Exit -eq 0) ("case c exit=0 (actual " + $c.Exit + ")")
Check ($c.Out -match 'DONE') 'case c fixture reached DONE'
Check ($c.Log -match 'event=jvmti\.snapshot taken=1') 'case c log: jvmti.snapshot taken=1'
Check ($c.Log -match 'event=jvmti\.tablewatch\.start intervalMs=500') 'case c log: jvmti.tablewatch.start intervalMs=500'
Check ($c.Log -notmatch 'event=jvmti\.table\.changed') 'case c log: no jvmti.table.changed in steady state'
Check ($c.Log -notmatch 'event=jvmti\.table\.restored') 'case c log: no spurious jvmti.table.restored'
Check ($c.Out -notmatch 'hs_err|EXCEPTION_ACCESS_VIOLATION|fatal error') 'case c no JVM crash'

Write-Host ''
if ($script:Failures.Count -eq 0) {
    Write-Host ("SS_JYMTI SNAPSHOT SELFTEST OK (" + $script:CheckCount + " checks)") -ForegroundColor Green
    if ($Keep) { Write-Info ("kept: " + $work) }
    exit 0
}
Write-Host ("SS_JYMTI SNAPSHOT SELFTEST FAILED (" + $script:Failures.Count + " failures, " +
    $script:CheckCount + " checks)") -ForegroundColor Red
Write-Info ("work dir: " + $work)
foreach ($case in @($a, $b, $c)) {
    if ($case.Log) {
        Write-Host ('--- ' + $case.Name + ' agent log (jvmti lines) ---')
        ($case.Log -split "`n") | Where-Object { $_ -match 'jvmti|agent\.ready|agent\.getenv' } |
            Select-Object -Last 20 | ForEach-Object { Write-Host $_ }
    }
}
exit 1
