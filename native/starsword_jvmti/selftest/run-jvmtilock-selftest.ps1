<#
.SYNOPSIS
  P4-F1 JVMTI 47 槽 native 锁离线自检（纯 JDK + 夹具 DLL，不需要游戏）。

.DESCRIPTION
  通过夹具 DLL 取得第二 JVMTI env 并调用敏感槽 GetLoadedClasses，验证：
    report / silent / error / off 四态；我方 env 不受影响；无 JVM 崩溃/死锁；
    E1–E7 判定对照（self/platform/unknown/foreign）；第三档 tier=3 不改变 F1 判定。
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$DllPath = "",
    [switch]$Build,
    [switch]$Keep
)

$ErrorActionPreference = 'Continue'
$script:Failures = New-Object System.Collections.ArrayList
$script:CheckCount = 0

function Write-Info([string]$msg) { Write-Host ("[jvmtilock] " + $msg) }
function Write-Ok([string]$msg) { $script:CheckCount++; Write-Host ("[ ok ] " + $msg) }
function Add-Failure([string]$msg) {
    [void]$script:Failures.Add($msg)
    Write-Host ("[FAIL] " + $msg) -ForegroundColor Red
}
function Check([bool]$condition, [string]$msg) {
    if ($condition) { Write-Ok $msg } else { Add-Failure $msg }
}
function Read-Log([string]$path) {
    if (Test-Path -LiteralPath $path) { return (Get-Content -LiteralPath $path -Raw) }
    return ''
}
function Wait-For([scriptblock]$probe, [int]$timeoutSeconds, [string]$what) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (& $probe) { return $true }
        Start-Sleep -Milliseconds 100
    }
    Write-Host ("       timeout waiting for " + $what) -ForegroundColor Red
    return $false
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
$toolchainBin = "$env:LOCALAPPDATA\native-toolchain\msys2\mingw64\bin"
$cmake = Join-Path $toolchainBin 'cmake.exe'
$gcc = Join-Path $toolchainBin 'gcc.exe'
if (-not $DllPath) {
    $DllPath = Join-Path $repo 'native\starsword_jvmti\build-ag\starsword_jvmti.dll'
}
if ($Build -or -not (Test-Path $DllPath)) {
    if (-not (Test-Path $cmake)) { throw "cmake not found: $cmake" }
    $env:PATH = $toolchainBin + ';' + $env:PATH
    & $cmake --build (Join-Path $repo 'native\starsword_jvmti\build-ag') | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'cmake build failed' }
}
if (-not (Test-Path $DllPath)) { throw "DLL not found: $DllPath" }
Write-Info ("JDK=" + $jdk + " DLL=" + $DllPath)

$work = Join-Path $env:TEMP ("ss-jvmtilock-" + (Get-Date -Format 'yyyyMMdd-HHmmss'))
New-Item -ItemType Directory -Force -Path $work | Out-Null
$fixtureSrc = Join-Path $repo 'native\starsword_jvmti\selftest\src\starsword\selftest'
$classes = Join-Path $work 'classes'
New-Item -ItemType Directory -Force -Path $classes | Out-Null
& (Join-Path $jdk 'bin\javac.exe') -encoding UTF-8 -d $classes `
    (Join-Path $fixtureSrc 'GuardFixture.java') `
    (Join-Path $fixtureSrc 'GuardTarget.java') *> (Join-Path $work 'javac.txt')
if ($LASTEXITCODE -ne 0) {
    Get-Content (Join-Path $work 'javac.txt') | ForEach-Object { Write-Host $_ }
    throw 'fixture javac failed'
}
$fixtureDll = Join-Path $work 'guard_fixture.dll'
$env:PATH = $toolchainBin + ';' + $env:PATH
& $gcc -shared -O2 -std=c11 `
    -I (Join-Path $jdk 'include') -I (Join-Path $jdk 'include\win32') `
    (Join-Path $fixtureSrc 'guard_fixture.c') -o $fixtureDll
if ($LASTEXITCODE -ne 0) { throw 'fixture gcc failed' }
Write-Ok 'fixture classes + guard_fixture.dll ready'

$java = Join-Path $jdk 'bin\java.exe'
function Write-Policy([string]$dir, [string]$mode, [string]$tier = '1') {
    $cfg = Join-Path $dir 'config\star_sword'
    New-Item -ItemType Directory -Force -Path $cfg | Out-Null
    $text = "jvmtilock.mode`t$mode`ninjectguard`treport`npluginguard.tier`t$tier`n"
    [System.IO.File]::WriteAllText((Join-Path $cfg 'policy.state.tsv'), $text,
        (New-Object System.Text.UTF8Encoding($false)))
}

function Invoke-Case([string]$name, [string]$mode, [string]$tier = '1') {
    $dir = Join-Path $work $name
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    Write-Policy $dir $mode $tier
    $log = Join-Path $dir 'agent.log'
    $go = Join-Path $dir 'go'
    Set-Content -LiteralPath $go -Value 'go' -Encoding Ascii
    $out = Join-Path $dir 'out.txt'
    $options = "log=$log,attachguard=off,attachguardwait=0"
    $args = @(
        ('-Dss.fixture.dll=' + $fixtureDll),
        ('-agentpath:' + $DllPath + '=' + $options),
        '-cp', $classes, 'starsword.selftest.GuardTarget', 'f1', $go, $mode
    )
    $proc = Start-Process -FilePath $java -ArgumentList $args -WorkingDirectory $dir `
        -PassThru -RedirectStandardOutput $out
    $statusPath = Join-Path $dir 'guards-native.status'
    $null = Wait-For { (Read-Log $out) -match 'F1 self=' } 60 ($name + ' result line')
    # 状态线程 1s 周期；等它把本次调用计数写盘后再读（target 还会再活 2.5s）。
    if ($mode -eq 'report') {
        $null = Wait-For { (Read-Log $statusPath) -match ('jvmtilock: mode=report native=installed.*recorded=[1-9]') } 5 'report status counters'
    } elseif ($mode -eq 'silent' -or $mode -eq 'error') {
        $null = Wait-For { (Read-Log $statusPath) -match ('jvmtilock: mode=' + $mode + ' native=installed.*denied=[1-9]') } 5 ($mode + ' status counters')
    } else {
        $null = Wait-For { (Read-Log $statusPath) -match 'jvmtilock: mode=off native=not-installed' } 5 'off status'
    }
    $status = Read-Log $statusPath
    $exited = $proc.WaitForExit(60000)
    $text = Read-Log $out
    $agentLog = Read-Log $log
    if (-not $exited) {
        try { $proc.Kill() } catch { }
        Check $false ("case " + $name + ": JVM exited before timeout (no deadlock)")
    } else {
        Check $true ("case " + $name + ": JVM exited before timeout (no deadlock)")
    }
    Check (($text -match 'DONE') -and ($text -notmatch 'EXCEPTION_ACCESS_VIOLATION|hs_err|fatal error')) `
        ("case " + $name + ": JVM healthy (DONE, no crash)")
    return [pscustomobject]@{
        Name = $name; Text = $text; Log = $agentLog; Status = $status; Dir = $dir
    }
}

# ---- report ----
$r = Invoke-Case 'report' 'report'
Check ($r.Text -match 'F1 self=0 second=0 last=0') 'report: second env sensitive slot succeeds (record only, original called)'
Check ($r.Text -match 'selfVerdict=0 platformVerdict=0 unknownVerdict=0 foreignVerdict=1 selfModuleVerdict=0') `
    'report: native classifier E1–E7 (foreign=record; self/platform/unknown exempt)'
Check ($r.Log -match 'event=jvmtilock\.install ok=1 slots=47') 'report: log jvmtilock.install ok=1 slots=47'
Check ($r.Log -match 'event=jvmtilock\.deny slot=GetLoadedClasses caller=.* action=report') `
    'report: log jvmtilock.deny action=report (not swallowed)'
Check ($r.Status -match 'jvmtilock: mode=report native=installed slots=47') 'report: status native=installed slots=47'
Check ($r.Status -match 'recorded=[1-9]') 'report: status recorded counter incremented'
Check ($r.Status -match 'denied=0') 'report: status denied=0 (no rejection)'

# ---- silent ----
$s = Invoke-Case 'silent' 'silent'
Check ($s.Text -match 'F1 self=0 second=98 last=98') 'silent: second env sensitive slot returns error (JVMTI_ERROR_NOT_AVAILABLE)'
Check ($s.Text -match 'selfVerdict=0 platformVerdict=0 unknownVerdict=0 foreignVerdict=2 selfModuleVerdict=0') `
    'silent: native classifier foreign=deny; self/platform/unknown exempt'
Check ($s.Log -notmatch 'event=jvmtilock\.deny') 'silent: no jvmtilock.deny log for rejected call'
Check ($s.Status -match 'jvmtilock: mode=silent native=installed slots=47') 'silent: status native=installed'
Check ($s.Status -match 'denied=[1-9]') 'silent: status denied counter incremented'
Check ($s.Status -match 'recorded=0') 'silent: status recorded=0'

# ---- error ----
$e = Invoke-Case 'error' 'error'
Check ($e.Text -match 'F1 self=0 second=98 last=98') 'error: second env sensitive slot returns error'
Check ($e.Log -match 'event=jvmtilock\.deny slot=GetLoadedClasses caller=.* action=error') `
    'error: log jvmtilock.deny action=error'
Check ($e.Status -match 'jvmtilock: mode=error native=installed slots=47') 'error: status native=installed'
Check ($e.Status -match 'denied=[1-9]') 'error: status denied counter incremented'

# ---- off ----
$o = Invoke-Case 'off' 'off'
Check ($o.Text -match 'F1 self=0 second=0 last=0') 'off: no lock installed, second env call succeeds'
Check ($o.Text -match 'selfVerdict=0 platformVerdict=0 unknownVerdict=0 foreignVerdict=3 selfModuleVerdict=0') `
    'off: classifier reports mode-off (allow)'
Check ($o.Log -match 'event=jvmtilock\.install ok=0 mode=off reason=mode-off action=noHook') `
    'off: log jvmtilock.install ok=0 mode=off action=noHook'
Check ($o.Log -notmatch 'event=jvmtilock\.deny') 'off: no jvmtilock.deny log'
Check ($o.Status -match 'jvmtilock: mode=off native=not-installed') 'off: status native=not-installed'

# ---- whitelist decoupling: tier=3 must not change F1 ----
$t3 = Invoke-Case 'tier3' 'report' '3'
Check ($t3.Text -match 'F1 self=0 second=0 last=0') 'tier=3: F1 decision unchanged (record + allow)'
Check ($t3.Text -match 'foreignVerdict=1') 'tier=3: F1 foreign verdict unchanged (record)'
Check ($t3.Log -match 'event=jvmtilock\.install ok=1 slots=47') 'tier=3: F1 hook still installed'
Check ($t3.Log -match 'event=jvmtilock\.deny slot=GetLoadedClasses caller=.* action=report') `
    'tier=3: F1 report log still present'
Check ($t3.Status -match 'jvmtilock: mode=report native=installed slots=47') `
    'tier=3: F1 status native=installed (independent of pluginguard.tier)'

Write-Host ''
if ($script:Failures.Count -eq 0) {
    Write-Host ("SS_JYMTI JVMTILOCK SELFTEST OK (" + $script:CheckCount + " checks)") -ForegroundColor Green
    if ($Keep) { Write-Info ("kept: " + $work) }
    exit 0
}
Write-Host ("SS_JYMTI JVMTILOCK SELFTEST FAILED (" + $script:Failures.Count + " failures, " +
    $script:CheckCount + " checks)") -ForegroundColor Red
Write-Info ("work dir: " + $work)
exit 1
