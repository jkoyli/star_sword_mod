<#
.SYNOPSIS
  D-segment ctrl control-plane self test (pure JVM fixture, no game).

.DESCRIPTION
  Builds the JVMTI DLL with CMake + Ninja from the local native toolchain, then starts a
  fixture JVM with:

    -agentpath:<dll>=nativecmd=<tmp>,nativecmdms=50,ctrl=<tmp>/mechanic.state.tsv,
                     ctrlms=50,ctrlbudget=3,deathtrap=0,log=...

  The fixture only keeps the JVM alive (sleep + exit-file polling). PowerShell drives the
  documented file protocol and asserts:
    * initial ctrl.dump -> 38 rows, snapshot line parseable, compile-time defaults correct;
    * ctrl.set attack_dispatch_hollow 1 -> state.tsv row, ctrl.get / ctrl.dump agree;
    * external state.tsv edit (value 0 + one broken line) -> ctrl.reload within 400ms,
      ctrl.reload.skip for the bad line, dump reads 0 back (by stays java);
    * gate: hollow with switch 0 -> ok=0 reason=switch-off, log nativecmd.refuse, no class row;
      switch 1 -> no switch-off (business failure is acceptable);
    * budget: 3 hollow attempts allowed, 4th -> reason=budget, log used=3;
    * panic is a safety exception: never reason=switch-off even with all switches off;
    * unknown ctrl.set id -> unknown-id and state.tsv never gains the id;
    * numeric ctrl.set round-trips (%.17g + ctrl.get).

.PARAMETER JdkHome
  JDK17 path. Default: -JdkHome > JDK_HOME > known local JDK17 > JAVA_HOME.

.PARAMETER DllPath
  Use an existing DLL instead of building one.

.PARAMETER BuildDir
  CMake build directory. Default: <repo>\native\starsword_jvmti\build-ctrl.

.PARAMETER NoBuild
  Do not run CMake; require DllPath or an existing build output.

.PARAMETER Keep
  Keep the temp working directory on success.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\run-ctrl-selftest.ps1
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$DllPath = "",
    [string]$BuildDir = "",
    [switch]$NoBuild,
    [switch]$Keep
)

$ErrorActionPreference = 'Stop'
$script:Checks = 0
$script:Failures = New-Object System.Collections.ArrayList
$script:Utf8NoBom = New-Object System.Text.UTF8Encoding($false)

function Write-Info([string]$msg) { Write-Host ("[ctrl] " + $msg) }
function Write-Ok([string]$msg) {
    $script:Checks++
    Write-Host ("[ ok ] " + $msg)
}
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
        if ($candidate -and (Test-Path (Join-Path $candidate 'bin\javac.exe'))) {
            return $candidate
        }
    }
    throw 'JDK 17 not found. Pass -JdkHome.'
}

function Read-Utf8([string]$path) {
    if (-not (Test-Path -LiteralPath $path)) { return $null }
    return [System.IO.File]::ReadAllText($path, [System.Text.Encoding]::UTF8)
}

# native 侧日志用 fopen(...,"ab") 持有写句柄；读取方必须显式 FileShare.ReadWrite。
function Read-SharedText([string]$path) {
    if (-not (Test-Path -LiteralPath $path)) { return '' }
    $fs = $null
    $sr = $null
    try {
        $fs = New-Object System.IO.FileStream($path, [System.IO.FileMode]::Open,
            [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
        $sr = New-Object System.IO.StreamReader($fs, [System.Text.Encoding]::UTF8)
        return $sr.ReadToEnd()
    } catch {
        return ''
    } finally {
        if ($null -ne $sr) { try { $sr.Dispose() } catch {} }
        if ($null -ne $fs) { try { $fs.Dispose() } catch {} }
    }
}

function Split-Lines([string]$text) {
    if ($null -eq $text) { return @() }
    return @(($text -split "`n") | ForEach-Object { $_.TrimEnd("`r") })
}

function Get-Field([string]$text, [string]$name) {
    if ($null -eq $text) { return $null }
    $m = [regex]::Match($text, "(?m)^" + [regex]::Escape($name) + "=(.*)$")
    if ($m.Success) { return $m.Groups[1].Value }
    return $null
}

function Get-CtrlRow([string]$text, [string]$id) {
    foreach ($line in (Split-Lines $text)) {
        $parts = $line -split "`t"
        if ($parts.Count -ge 6 -and $parts[0] -eq 'ctrl' -and $parts[1] -eq $id) {
            return $parts
        }
    }
    return $null
}

function Get-CtrlRowCount([string]$text) {
    $n = 0
    foreach ($line in (Split-Lines $text)) {
        if ($line.StartsWith("ctrl`t", [System.StringComparison]::Ordinal)) { $n++ }
    }
    return $n
}

$selfDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$srcDir = Split-Path -Parent (Split-Path -Parent $selfDir)
$repo = Split-Path -Parent (Split-Path -Parent $srcDir)
$fixtureSrc = Join-Path $selfDir 'CtrlFixture.java'

$jdk = Find-Jdk17 $JdkHome
Write-Info ("JDK = " + $jdk)

if (-not $BuildDir) {
    $BuildDir = Join-Path $srcDir 'build-ctrl'
}

# ---- 1) DLL: explicit path wins, otherwise CMake + Ninja -------------------
if (-not $DllPath) {
    if (-not $NoBuild) {
        $tool = Join-Path $env:LOCALAPPDATA 'native-toolchain'
        $cmake = Join-Path $tool 'msys2\mingw64\bin\cmake.exe'
        $ninja = Join-Path $tool 'msys2\mingw64\bin\ninja.exe'
        if (-not (Test-Path -LiteralPath $cmake)) { throw "native toolchain missing: $cmake" }
        if (-not (Test-Path -LiteralPath $ninja)) { throw "native toolchain missing: $ninja" }
        . (Join-Path $tool 'env.ps1') | Out-Null
        Write-Info "building DLL with CMake + Ninja ..."
        & $cmake -S $srcDir -B $BuildDir -G Ninja "-DSS_JDK_HOME=$($jdk -replace '\\','/')" | Out-Null
        if ($LASTEXITCODE -ne 0) { throw "cmake configure failed ($LASTEXITCODE)" }
        & $cmake --build $BuildDir *> (Join-Path $BuildDir 'build-selftest.log')
        if ($LASTEXITCODE -ne 0) { throw "cmake build failed ($LASTEXITCODE)" }
    }
    $DllPath = Join-Path $BuildDir 'starsword_jvmti.dll'
}
if (-not (Test-Path -LiteralPath $DllPath)) { throw "native DLL not found: $DllPath" }
Check (Test-Path -LiteralPath $DllPath) ("native DLL exists: " + $DllPath)
Write-Info ("DLL = " + $DllPath + " (" + (Get-Item -LiteralPath $DllPath).Length + " bytes)")

# ---- 2) temp workspace + fixture compile -----------------------------------
$work = Join-Path $env:TEMP ("ss-ctrl-" + (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + $PID)
$cmdDir = Join-Path $work 'nativecmd'
$stateDir = Join-Path $work 'state'
$statePath = Join-Path $stateDir 'mechanic.state.tsv'
$classes = Join-Path $work 'classes'
$nativeLog = Join-Path $work 'native.log'
New-Item -ItemType Directory -Force -Path $cmdDir | Out-Null
New-Item -ItemType Directory -Force -Path $stateDir | Out-Null
New-Item -ItemType Directory -Force -Path $classes | Out-Null
Write-Info ("work = " + $work)

$javac = Join-Path $jdk 'bin\javac.exe'
$javacLog = Join-Path $work 'javac.txt'
& $javac -encoding UTF-8 -d $classes $fixtureSrc *> $javacLog
Check ($LASTEXITCODE -eq 0) 'fixture compiles'
if ($LASTEXITCODE -ne 0) {
    Get-Content -LiteralPath $javacLog -ErrorAction SilentlyContinue | ForEach-Object { Write-Host $_ }
    throw 'javac failed'
}

$java = Join-Path $jdk 'bin\java.exe'
$cmdOpt = $cmdDir -replace '\\', '/'
$stateOpt = $statePath -replace '\\', '/'
$logOpt = $nativeLog -replace '\\', '/'
$options = 'nativecmd=' + $cmdOpt +
    ',nativecmdms=50' +
    ',ctrl=' + $stateOpt +
    ',ctrlms=50' +
    ',ctrlbudget=3' +
    ',deathtrap=0' +
    ',log=' + $logOpt +
    ',loglevel=info'

$psi = New-Object System.Diagnostics.ProcessStartInfo
$psi.FileName = $java
$psi.Arguments = "-agentpath:$DllPath=$options -cp `"$classes`" CtrlFixture `"$work`""
$psi.UseShellExecute = $false
$psi.CreateNoWindow = $true
$psi.RedirectStandardOutput = $true
$psi.RedirectStandardError = $true
Write-Info ("running: java -agentpath:" + $DllPath + "=... -cp " + $classes + " CtrlFixture " + $work)

$proc = $null
$fixturePid = $null
try {
    $proc = [System.Diagnostics.Process]::Start($psi)

    # ---- 3) wait for the fixture pid file ---------------------------------
    $pidFile = Join-Path $work 'fixture.pid'
    for ($i = 0; $i -lt 300; $i++) {
        if (Test-Path -LiteralPath $pidFile) {
            $fixturePid = (Read-Utf8 $pidFile).Trim()
            break
        }
        if ($proc.HasExited) { break }
        Start-Sleep -Milliseconds 100
    }
    Check ($null -ne $fixturePid -and $fixturePid -match '^[0-9]+$') 'fixture JVM started and wrote its pid'
    if ($null -eq $fixturePid) { throw 'fixture did not start' }

    function Send-Command([int]$seq, [string[]]$commandLines) {
        $tmp = Join-Path $cmdDir ("$seq.cmd.tsv.tmp")
        $final = Join-Path $cmdDir ("$seq.cmd.tsv")
        $res = Join-Path $cmdDir ("$seq.res.tsv")
        $all = @("pid=$fixturePid") + $commandLines
        [System.IO.File]::WriteAllText($tmp, (($all -join "`n") + "`n"), $script:Utf8NoBom)
        if (Test-Path -LiteralPath $res) { Remove-Item -LiteralPath $res -Force }
        Move-Item -LiteralPath $tmp -Destination $final -Force
        for ($i = 0; $i -lt 300; $i++) {
            if (Test-Path -LiteralPath $res) { return (Read-Utf8 $res) }
            if ($proc.HasExited) { return $null }
            Start-Sleep -Milliseconds 50
        }
        return $null
    }

    function Read-NativeLog() {
        return (Read-SharedText $nativeLog)
    }

    function Wait-LogPatterns([string[]]$patterns, [int]$timeoutMs) {
        $sw = [System.Diagnostics.Stopwatch]::StartNew()
        while ($sw.ElapsedMilliseconds -lt $timeoutMs) {
            $t = Read-NativeLog
            $all = $true
            foreach ($p in $patterns) {
                if ($t -notmatch $p) { $all = $false; break }
            }
            if ($all) { return @{ Ok = $true; Ms = $sw.ElapsedMilliseconds } }
            Start-Sleep -Milliseconds 10
        }
        return @{ Ok = $false; Ms = $sw.ElapsedMilliseconds }
    }

    # ================= 1. initial dump / generated state table =================
    $r1 = Send-Command 1 @("ctrl.dump")
    Check ($null -ne $r1) 'ctrl.dump result file exists'
    Check ((Get-Field $r1 'cmd') -eq 'ctrl.dump') 'initial dump: cmd=ctrl.dump'
    Check ((Get-Field $r1 'ok') -eq '1') 'initial dump: ok=1'
    $snap = $null
    foreach ($line in (Split-Lines $r1)) {
        $parts = $line -split "`t"
        if ($parts.Count -eq 5 -and $parts[0] -eq 'snapshot') { $snap = $parts; break }
    }
    Check ($null -ne $snap) 'initial dump: snapshot line present'
    if ($null -ne $snap) {
        Check ($snap[1] -eq '1') 'snapshot: version=1'
        Check ($snap[2] -match '^[0-9]+$') 'snapshot: pid numeric'
        Check ($snap[3] -eq '38') 'snapshot: count=38'
        Check ($snap[4] -match '^[0-9]+$') 'snapshot: atMs numeric'
    }
    Check ((Get-CtrlRowCount $r1) -eq 38) 'initial dump: exactly 38 ctrl rows'
    $boolCount = 0
    $numCount = 0
    foreach ($line in (Split-Lines $r1)) {
        $parts = $line -split "`t"
        if ($parts.Count -ge 6 -and $parts[0] -eq 'ctrl') {
            if ($parts[2] -eq 'bool') { $boolCount++ }
            elseif ($parts[2] -eq 'num') { $numCount++ }
        }
    }
    Check ($boolCount -eq 28 -and $numCount -eq 10) 'initial dump: 28 bool + 10 num rows'

    $defaults = @{
        'anti_disarm' = '0'
        'attack_dispatch_hollow' = '0'
        'attack_dispatch_swapcontainer' = '0'
        'attack_remove_including_players' = '0'
        'attack_blade_damage' = '2048.0'
        'attack_area_radius' = '128.0'
        'attack_projectile_splash' = '6.0'
        'attack_root_sever_mode' = '1.0'
        'attack_root_sever_remove_entity' = '1'
        'attack_root_sever_only_when_survives' = '1'
    }
    foreach ($id in $defaults.Keys) {
        $row = Get-CtrlRow $r1 $id
        Check ($null -ne $row -and $row[3] -eq $defaults[$id]) ("initial default " + $id + "=" + $defaults[$id])
    }

    Check (Test-Path -LiteralPath $statePath) 'state table generated at startup'
    $stateLines = @(Split-Lines (Read-Utf8 $statePath) | Where-Object { $_ -ne '' })
    Check ($stateLines.Count -eq 40) 'state table: version + pid + 38 rows'
    Check ($stateLines[0] -eq 'version 1') 'state table: first line "version 1"'
    Check ($stateLines[1] -eq ("pid " + $fixturePid)) 'state table: pid line is the writer (JVM) pid'
    $hollowState = $stateLines | Where-Object { $_ -match '^attack_dispatch_hollow\tbool\t' } | Select-Object -First 1
    Check ($null -ne $hollowState -and $hollowState -match '\tbool\t0\t[0-9]+\tdefault$') 'state table: hollow default row bool 0 by=default'

    # ================= 2. ctrl.set / ctrl.get / ctrl.dump ======================
    $r2 = Send-Command 2 @("ctrl.set`tattack_dispatch_hollow`t1")
    Check ((Get-Field $r2 'ok') -eq '1') 'ctrl.set hollow 1: ok=1'
    $r2row = Get-CtrlRow $r2 'attack_dispatch_hollow'
    Check ($null -ne $r2row -and $r2row[2] -eq 'bool' -and $r2row[3] -eq '1' -and
        $r2row[5] -eq 'java') 'ctrl.set hollow 1: result row bool/1/by=java'

    $r3 = Send-Command 3 @("ctrl.get`tattack_dispatch_hollow")
    Check ((Get-Field $r3 'ok') -eq '1') 'ctrl.get hollow: ok=1'
    $r3row = Get-CtrlRow $r3 'attack_dispatch_hollow'
    Check ($null -ne $r3row -and $r3row[3] -eq '1' -and $r3row[5] -eq 'java') `
        'ctrl.get hollow: value 1, by java'

    $r4 = Send-Command 4 @("ctrl.dump")
    $r4row = Get-CtrlRow $r4 'attack_dispatch_hollow'
    Check ($null -ne $r4row -and $r4row[3] -eq '1') 'ctrl.dump after set: hollow=1'

    $stateText = Read-Utf8 $statePath
    Check ($stateText -match '(?m)^attack_dispatch_hollow\tbool\t1\t[0-9]+\tjava$') 'state.tsv: hollow row is 1 and by=java'
    $logAfterSet = Read-NativeLog
    Check ($logAfterSet -match 'event=ctrl\.set id=attack_dispatch_hollow old=0 new=1 by=java') 'log: ctrl.set old=0 new=1 by=java'

    # ================= 3. external edit -> reload + bad-line skip ==============
    $now = [System.DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
    $replacement = "attack_dispatch_hollow`tbool`t0`t$now`texternal"
    $edited = [regex]::Replace($stateText, '(?m)^attack_dispatch_hollow\tbool\t[^\r\n]*$', $replacement)
    $edited = $edited + "broken-line-without-tabs`n"
    $stateTmp = $statePath + '.tmp'
    [System.IO.File]::WriteAllText($stateTmp, $edited, $script:Utf8NoBom)
    Move-Item -LiteralPath $stateTmp -Destination $statePath -Force
    $reload = Wait-LogPatterns @('event=ctrl\.reload ', 'event=ctrl\.reload\.skip id=broken-line-without-tabs reason=bad-field-count') 4000
    Check $reload.Ok 'log: ctrl.reload + ctrl.reload.skip after external edit'
    Check ($reload.Ok -and $reload.Ms -le 400) ("external edit reload within 400ms (actual " + $reload.Ms + "ms)")

    $r5 = Send-Command 5 @("ctrl.dump")
    $r5row = Get-CtrlRow $r5 'attack_dispatch_hollow'
    Check ($null -ne $r5row -and $r5row[3] -eq '0') 'ctrl.dump after external edit: hollow reads back 0'
    Check ($null -ne $r5row -and $r5row[5] -eq 'java') 'external reload keeps by=java (manual edits never change by)'

    # ================= 4. gate: switch off -> refuse ===========================
    $r6 = Send-Command 6 @("hollow`tno.such.Class")
    Check ((Get-Field $r6 'ok') -eq '0') 'gate off: ok=0'
    Check ((Get-Field $r6 'reason') -eq 'switch-off') 'gate off: reason=switch-off'
    Check ((Get-Field $r6 'count') -eq '0') 'gate off: count=0 (not executed)'
    Check ($r6 -notmatch '(?m)^class=') 'gate off: no class rows (command not executed)'
    Check ((Read-NativeLog) -match 'event=nativecmd\.refuse seq=6 cmd=hollow reason=switch-off switch=attack_dispatch_hollow') 'log: nativecmd.refuse switch-off'

    # ================= 5. switch on -> business failure, then budget ===========
    $r7 = Send-Command 7 @("ctrl.set`tattack_dispatch_hollow`t1")
    Check ((Get-Field $r7 'ok') -eq '1') 'ctrl.set hollow 1 (again): ok=1'

    $r8 = Send-Command 8 @("hollow`tno.such.Class")
    $r8reason = Get-Field $r8 'reason'
    Check ($null -ne $r8reason -and $r8reason -ne 'switch-off') 'gate on: hollow is not refused by switch-off'
    Check ($r8reason -eq 'not-loaded') 'gate on: nonexistent class fails as not-loaded (business path)'
    Check ((Get-Field $r8 'ok') -eq '0') 'gate on: business failure keeps ok=0'

    $r9 = Send-Command 9 @("hollow`tno.such.Class")
    $r10 = Send-Command 10 @("hollow`tno.such.Class")
    Check ((Get-Field $r9 'reason') -eq 'not-loaded' -and (Get-Field $r10 'reason') -eq 'not-loaded') `
        'budget: attempts 2 and 3 still reach the business path'

    $r11 = Send-Command 11 @("hollow`tno.such.Class")
    Check ((Get-Field $r11 'ok') -eq '0') 'budget: 4th attempt ok=0'
    Check ((Get-Field $r11 'reason') -eq 'budget') 'budget: 4th attempt reason=budget'
    Check ((Read-NativeLog) -match 'event=nativecmd\.refuse seq=11 cmd=hollow reason=budget switch=attack_dispatch_hollow used=3') `
        'log: nativecmd.refuse reason=budget used=3'

    # ================= 6. panic is a safety exception ==========================
    $r12 = Send-Command 12 @("ctrl.set`tattack_dispatch_hollow`t0")
    Check ((Get-Field $r12 'ok') -eq '1') 'ctrl.set hollow 0 before panic: ok=1'
    $r13 = Send-Command 13 @("panic")
    $panicReason = Get-Field $r13 'reason'
    Check ($null -ne $panicReason -and $panicReason -ne 'switch-off') 'panic: never reason=switch-off with all switches off'
    $panicLog = Read-NativeLog
    Check ($panicLog -match 'event=nativecmd\.begin seq=13 cmd=panic') 'panic: executed (nativecmd.begin)'
    Check ($panicLog -notmatch 'event=nativecmd\.refuse seq=13 ') 'panic: no nativecmd.refuse for panic'

    # ================= 7. unknown id / numeric round-trip ======================
    $r14 = Send-Command 14 @("ctrl.set`tnope`t1")
    Check ((Get-Field $r14 'ok') -eq '0') 'ctrl.set unknown id: ok=0'
    Check ((Get-Field $r14 'reason') -eq 'unknown-id') 'ctrl.set unknown id: reason=unknown-id'
    $r15 = Send-Command 15 @("ctrl.get`tnope")
    Check ((Get-Field $r15 'reason') -eq 'unknown-id') 'ctrl.get unknown id: reason=unknown-id'
    $stateFinal = Read-Utf8 $statePath
    Check ($stateFinal -notmatch '(?m)^nope\t') 'state.tsv never gains the unknown id'

    $r16 = Send-Command 16 @("ctrl.set`tattack_area_radius`t256.5")
    Check ((Get-Field $r16 'ok') -eq '1') 'ctrl.set num 256.5: ok=1'
    $r17 = Send-Command 17 @("ctrl.get`tattack_area_radius")
    $r17row = Get-CtrlRow $r17 'attack_area_radius'
    Check ($null -ne $r17row -and $r17row[2] -eq 'num' -and $r17row[3] -eq '256.5') 'ctrl.set num: value 256.5 round-trips'

    # ================= 8. stale pid ownership (1-3) ==========================
    # 此时当前进程 hollow=0（上一步 panic 前已 ctrl.set 回 0）。把 state.tsv 的 pid
    # 改成旧进程并把 hollow 改成 1：本进程必须忽略这份表，当前内存值仍保持 0。
    $staleText = Read-Utf8 $statePath
    $staleText = [regex]::Replace($staleText, '(?m)^pid .*$', 'pid 1')
    $staleText = [regex]::Replace($staleText,
        '(?m)^attack_dispatch_hollow\tbool\t0\t', "attack_dispatch_hollow`tbool`t1`t")
    $staleTmp = $statePath + '.stale.tmp'
    [System.IO.File]::WriteAllText($staleTmp, $staleText, $script:Utf8NoBom)
    Move-Item -LiteralPath $staleTmp -Destination $statePath -Force
    $staleLog = Wait-LogPatterns @('event=ctrl\.pid\.mismatch .*action=ignore-runtime',
        'event=ctrl\.stale .*action=ignore-runtime') 4000
    Check $staleLog.Ok 'log: stale-pid table ignored (ctrl.pid.mismatch + ctrl.stale)'
    $r18 = Send-Command 18 @("ctrl.dump")
    $r18row = Get-CtrlRow $r18 'attack_dispatch_hollow'
    Check ($null -ne $r18row -and $r18row[3] -eq '0') `
        'stale-pid table did not change current execution value (hollow stays 0)'

    # 重复 pid：首条写成当前 pid、末条写成旧 pid。预检必须整体拒绝，不能“首条通过、末条生效”。
    $dupText = Read-Utf8 $statePath
    $dupText = [regex]::Replace($dupText, '(?m)^pid 1$', "pid $fixturePid`npid 1")
    $dupTmp = $statePath + '.dup.tmp'
    [System.IO.File]::WriteAllText($dupTmp, $dupText, $script:Utf8NoBom)
    Move-Item -LiteralPath $dupTmp -Destination $statePath -Force
    $dupLog = Wait-LogPatterns @('event=ctrl\.pid\.mismatch .*hasPid=0 .*action=ignore-runtime') 4000
    Check $dupLog.Ok 'log: duplicate pid rejected (hasPid=0)'
    $r19 = Send-Command 19 @("ctrl.dump")
    $r19row = Get-CtrlRow $r19 'attack_dispatch_hollow'
    Check ($null -ne $r19row -and $r19row[3] -eq '0') `
        'duplicate pid table did not change current execution value (hollow stays 0)'

    # ================= 9. native log lifecycle ================================
    Check ((Read-NativeLog) -match 'event=ctrl\.start .*pollMs=50 budget=3 count=38') 'log: ctrl.start with pollMs/budget/count'
    Check ((Read-NativeLog) -match 'event=ctrl\.init created=1 count=38') 'log: ctrl.init created=1'
    Check ((Read-NativeLog) -match 'event=ctrl\.reload changed=1 skipped=1') 'log: ctrl.reload changed=1 skipped=1'
    Check ((Read-NativeLog) -match 'event=ctrl\.thread ok=1') 'log: ctrl poll thread started'
} finally {
    $exitFile = Join-Path $work 'exit'
    try {
        [System.IO.File]::WriteAllText($exitFile, "exit`n", $script:Utf8NoBom)
    } catch {
    }
    if ($null -ne $proc) {
        if (-not $proc.WaitForExit(10000)) {
            try { $proc.Kill() } catch {}
        }
    }
}

$outText = if ($null -ne $proc) { $proc.StandardOutput.ReadToEnd() } else { '' }
$exitCode = if ($null -ne $proc) { $proc.ExitCode } else { -1 }
$logText = Read-NativeLog
Check ($exitCode -eq 0) ("fixture exit=0 (actual " + $exitCode + ")")
Check ($outText -match 'CTRL_FIXTURE_STARTED' -and $outText -match 'CTRL_FIXTURE_DONE') 'fixture reports start/done'
Check ($outText -notmatch 'fatal error|hs_err|EXCEPTION_ACCESS_VIOLATION') 'no JVM crash/error'
Check ($logText -notmatch 'fatal error|hs_err') 'native log has no crash marker'

Write-Host ''
if ($script:Failures.Count -eq 0) {
    if (-not $Keep) {
        Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
    } else {
        Write-Info ("kept: " + $work)
    }
    Write-Host ("CTRL SELFTEST OK (" + $script:Checks + " checks)") -ForegroundColor Green
    exit 0
}

Write-Host ("CTRL SELFTEST FAILED (" + $script:Failures.Count + " failures, " +
    $script:Checks + " checks)") -ForegroundColor Red
foreach ($f in $script:Failures) { Write-Host ("  - " + $f) -ForegroundColor Red }
Write-Info ("work dir: " + $work)
Write-Info ("native log: " + $nativeLog)
if ($logText) {
    Write-Host '--- native log (tail) ---'
    Split-Lines $logText | Select-Object -Last 50 | ForEach-Object { Write-Host $_ }
}
exit 1
