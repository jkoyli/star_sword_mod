<#
.SYNOPSIS
  I2 heartbeat self test: a plain JDK JVM loaded with starsword_jvmti must write
  <GameDir>/logs/star_sword.heartbeat every ~2s, with the exact key=value contract
  the out-of-process watchdog (tools/watchdog/StarSwordWatchdog.ps1) parses.

.DESCRIPTION
  No game / no mod jar is needed. The target JVM is started with
  -agentpath:<dll>=log=<agent.log>; the fixture only sleeps until stdin EOF, so the
  test can also exercise the VMDeath "state=stopped" final heartbeat.

  Checks:
    1) DLL exists / target JVM starts;
    2) <GameDir>/logs/star_sword.heartbeat appears (default path from user.dir);
    3) all 9 contract keys exist (pid/ts/epoch/channel/seat/selfguard/policy/
       order.premain/cflh) and values are inside the watchdog enums;
    4) pid == target JVM pid; ts/epoch parse; cflh >= 0;
    5) a second sample ~3.5s later has a larger ts AND a larger file mtime (2s refresh);
    6) no leftover .tmp next to the heartbeat (atomic write);
    7) agent log has event=heartbeat.start;
    8) after the target JVM exits the heartbeat stops refreshing (ts/mtime frozen);
       clean stdin-EOF exit must also leave state=stopped and event=heartbeat.stop.

.PARAMETER DllPath
  starsword_jvmti.dll to test. Default: <repo>\native\starsword_jvmti\build-snap\starsword_jvmti.dll.

.PARAMETER JdkHome
  JDK17 path (needs include/jvmti.h). Default: $env:JDK_HOME > known local JDK17 > $env:JAVA_HOME.

.PARAMETER Build
  Build the DLL first via the local native toolchain (build-jvmti.ps1) into a temp
  BuildDir. Never writes to the repo build-snap directory.

.PARAMETER Keep
  Keep the temp working dir (GameDir / agent log) for inspection.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-heartbeat-selftest.ps1

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-heartbeat-selftest.ps1 -Build -Keep
#>
[CmdletBinding()]
param(
    [Alias('DLL')]
    [string]$DllPath = '',
    [string]$JdkHome = '',
    [switch]$Build,
    [switch]$Keep,
    [int]$RefreshWaitMs = 3500,
    [int]$ExitWaitSec = 20
)

$ErrorActionPreference = 'Stop'
$script:Failures = New-Object System.Collections.ArrayList
$script:CheckCount = 0

function Write-Info([string]$msg) { Write-Host ('[heartbeat] ' + $msg) }
function Write-Ok([string]$msg) { $script:CheckCount++; Write-Host ('[ ok ] ' + $msg) }
function Add-Failure([string]$msg) {
    [void]$script:Failures.Add($msg)
    Write-Host ('[FAIL] ' + $msg) -ForegroundColor Red
}
function Check([bool]$condition, [string]$msg) {
    if ($condition) { Write-Ok $msg } else { Add-Failure $msg }
}

function Test-Key([hashtable]$Fields, [string]$Key) {
    return ($Fields.ContainsKey($Key) -and -not [string]::IsNullOrEmpty([string]$Fields[$Key]))
}

function Read-Heartbeat([string]$Path) {
    $result = @{ Exists = $false; Fields = @{}; Error = ''; MtimeTicks = 0 }
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        $result.Error = 'missing'
        return $result
    }
    $result.Exists = $true
    $result.MtimeTicks = (Get-Item -LiteralPath $Path).LastWriteTimeUtc.Ticks
    $text = $null
    for ($i = 0; $i -lt 3; $i++) {
        try {
            $text = [System.IO.File]::ReadAllText($Path)
            break
        } catch {
            Start-Sleep -Milliseconds 50
        }
    }
    if ($null -eq $text) {
        $result.Error = 'read-failed'
        return $result
    }
    $fields = @{}
    foreach ($line in ($text -split "`r?`n")) {
        $t = $line.Trim()
        if ($t -eq '') { continue }
        $idx = $t.IndexOf('=')
        if ($idx -lt 1) {
            $result.Error = 'bad-line'
            return $result
        }
        $fields[$t.Substring(0, $idx).Trim()] = $t.Substring($idx + 1).Trim()
    }
    $result.Fields = $fields
    return $result
}

function Read-SharedText([string]$Path) {
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return '' }
    for ($i = 0; $i -lt 5; $i++) {
        try {
            $fs = [System.IO.File]::Open($Path, [System.IO.FileMode]::Open,
                [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
            try {
                $reader = New-Object System.IO.StreamReader($fs, [System.Text.Encoding]::UTF8)
                return $reader.ReadToEnd()
            } finally {
                if ($null -ne $reader) { $reader.Dispose() }
                $fs.Dispose()
            }
        } catch {
            Start-Sleep -Milliseconds 100
        }
    }
    return ''
}

function Find-Jdk17([string]$Explicit) {
    $candidates = @()
    if ($Explicit) { $candidates += $Explicit }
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
Write-Info ('repo = ' + $repo)
Write-Info ('JDK  = ' + $jdk)

$work = Join-Path $env:TEMP ('ss-heartbeat-' + (Get-Date -Format 'yyyyMMdd-HHmmss'))
New-Item -ItemType Directory -Force -Path $work | Out-Null

$proc = $null
try {
    $buildDir = Join-Path $work 'build'
    if ($Build) {
        $builder = Join-Path $env:LOCALAPPDATA 'native-toolchain\build-jvmti.ps1'
        if (-not (Test-Path -LiteralPath $builder)) {
            throw ('build-jvmti.ps1 not found: ' + $builder)
        }
        Write-Info ('building DLL into ' + $buildDir)
        & powershell.exe -NoProfile -ExecutionPolicy Bypass -File $builder `
            -Project $repo -JdkHome $jdk -BuildDir $buildDir
        if ($LASTEXITCODE -ne 0) {
            throw ('build-jvmti.ps1 failed (exit=' + $LASTEXITCODE + ')')
        }
        $DllPath = Join-Path $buildDir 'starsword_jvmti.dll'
    }
    if (-not $DllPath) {
        $DllPath = Join-Path $repo 'native\starsword_jvmti\build-snap\starsword_jvmti.dll'
    }
    Check (Test-Path -LiteralPath $DllPath -PathType Leaf) ('DLL exists: ' + $DllPath)
    if (-not (Test-Path -LiteralPath $DllPath -PathType Leaf)) {
        throw 'DLL missing (pass -DllPath or -Build)'
    }
    Write-Info ('DLL  = ' + $DllPath + ' (' + (Get-Item $DllPath).Length + ' bytes)')

    $game = Join-Path $work 'game'
    New-Item -ItemType Directory -Force -Path (Join-Path $game 'logs') | Out-Null
    $classes = Join-Path $work 'classes'
    New-Item -ItemType Directory -Force -Path $classes | Out-Null
    $agentLog = Join-Path $work 'heartbeat-agent.log'
    $outLog = Join-Path $work 'target-stdout.txt'
    $errLog = Join-Path $work 'target-stderr.txt'

    # 目标 JVM：纯 JDK，读到 stdin EOF 就干净退出（用于验证 VMDeath 的最后一次心跳）。
    $fixture = @'
public final class HeartbeatTarget {
    public static void main(String[] args) throws Exception {
        System.out.println("TARGET_PID=" + ProcessHandle.current().pid());
        System.out.flush();
        try {
            while (System.in.read() >= 0) { /* drain until EOF */ }
        } catch (Exception ignored) { }
        System.out.println("TARGET_EXIT");
    }
}
'@
    $fixtureSrc = Join-Path $work 'HeartbeatTarget.java'
    [System.IO.File]::WriteAllText($fixtureSrc, $fixture, (New-Object System.Text.UTF8Encoding($false)))
    & (Join-Path $jdk 'bin\javac.exe') -encoding UTF-8 -d $classes $fixtureSrc *> (Join-Path $work 'javac.txt')
    if ($LASTEXITCODE -ne 0) {
        Get-Content (Join-Path $work 'javac.txt') | ForEach-Object { Write-Host $_ }
        throw 'javac failed'
    }
    Write-Ok 'fixture compiles'

    $psi = New-Object System.Diagnostics.ProcessStartInfo
    $psi.FileName = (Join-Path $jdk 'bin\java.exe')
    $psi.WorkingDirectory = $game
    $psi.UseShellExecute = $false
    $psi.CreateNoWindow = $true
    $psi.RedirectStandardInput = $true
    $psi.RedirectStandardOutput = $true
    $psi.RedirectStandardError = $true
    $agentArg = '-agentpath:"' + $DllPath + '"=log="' + $agentLog + '",loglevel=info'
    $psi.Arguments = $agentArg + ' -cp "' + $classes + '" HeartbeatTarget'
    $proc = New-Object System.Diagnostics.Process
    $proc.StartInfo = $psi
    if (-not $proc.Start()) { throw 'failed to start target JVM' }
    $stdoutTask = $proc.StandardOutput.ReadToEndAsync()
    $stderrTask = $proc.StandardError.ReadToEndAsync()
    $targetPid = $proc.Id
    Write-Info ('target JVM pid=' + $targetPid + ' gameDir=' + $game)
    Check ($targetPid -gt 0) 'target JVM started'

    $hbPath = Join-Path $game 'logs\star_sword.heartbeat'
    $deadline = (Get-Date).AddSeconds(15)
    while (-not (Test-Path -LiteralPath $hbPath -PathType Leaf) -and (Get-Date) -lt $deadline) {
        Start-Sleep -Milliseconds 100
    }
    $hb = Read-Heartbeat $hbPath
    Check $hb.Exists ('heartbeat exists at default path <GameDir>/logs/star_sword.heartbeat')
    if (-not $hb.Exists) {
        $earlyLog = Read-SharedText $agentLog
        if ($earlyLog -ne '') {
            Write-Host '--- agent log (tail) ---'
            ($earlyLog -split "`r?`n") | Select-Object -Last 15 | ForEach-Object { Write-Host $_ }
        }
        throw ('heartbeat missing after 15s; agent log=' + $agentLog +
            ' (expected event=heartbeat.start — is ss_heartbeat_start wired in ss_agent.c?)')
    }

    $required = @('pid', 'ts', 'epoch', 'channel', 'seat', 'selfguard', 'policy',
                  'order.premain', 'cflh')
    $missingKeys = @()
    foreach ($k in $required) {
        if (-not (Test-Key $hb.Fields $k)) { $missingKeys += $k }
    }
    Check ($missingKeys.Count -eq 0) ('all contract keys present (' + $required.Count + ' keys)' +
        $(if ($missingKeys.Count -gt 0) { '; missing=' + ($missingKeys -join ',') } else { '' }))
    Check ([string]$hb.Fields['pid'] -eq [string]$targetPid) ('pid equals target JVM pid (' + $targetPid + ')')

    $tsVal = 0L
    Check ([long]::TryParse([string]$hb.Fields['ts'], [ref]$tsVal) -and $tsVal -gt 0) 'ts is a positive epoch-millis integer'
    $dto = [DateTimeOffset]::MinValue
    Check ([DateTimeOffset]::TryParse([string]$hb.Fields['epoch'], [ref]$dto)) 'epoch is a parseable ISO-8601 timestamp'
    Check (@('native', 'agent', 'mod', 'degraded', 'critical') -contains [string]$hb.Fields['channel']) ('channel in watchdog enum: ' + $hb.Fields['channel'])
    Check (@('ok', 'missing') -contains [string]$hb.Fields['seat']) ('seat in watchdog enum: ' + $hb.Fields['seat'])
    Check (@('ok', 'tampered') -contains [string]$hb.Fields['selfguard']) ('selfguard in watchdog enum: ' + $hb.Fields['selfguard'])
    Check (@('coexist', 'defend', 'purge') -contains [string]$hb.Fields['policy']) ('policy in policy enum: ' + $hb.Fields['policy'])
    Check (@('first', 'later') -contains [string]$hb.Fields['order.premain']) ('order.premain in enum: ' + $hb.Fields['order.premain'])
    $cflhVal = -1L
    Check ([long]::TryParse([string]$hb.Fields['cflh'], [ref]$cflhVal) -and $cflhVal -ge 0) 'cflh is a non-negative integer'
    Check (-not (Test-Path -LiteralPath ($hbPath + '.tmp'))) 'no leftover .tmp next to the heartbeat (atomic write)'

    $ts1 = $tsVal
    $mtime1 = $hb.MtimeTicks
    Start-Sleep -Milliseconds $RefreshWaitMs
    $hb2 = Read-Heartbeat $hbPath
    $ts2 = 0L
    [void][long]::TryParse([string]$hb2.Fields['ts'], [ref]$ts2)
    Check ($ts2 -gt $ts1) ('heartbeat ts advances (2s refresh): ' + $ts1 + ' -> ' + $ts2)
    Check ($hb2.MtimeTicks -gt $mtime1) 'heartbeat file mtime advances (overwritten, not appended)'
    Check ([string]$hb2.Fields['pid'] -eq [string]$targetPid) 'pid stays the target JVM pid on the second sample'

    $agentText = Read-SharedText $agentLog
    Check ($agentText -match 'event=heartbeat\.start') 'agent log has event=heartbeat.start'
    Check ($agentText -notmatch 'event=heartbeat\.write\.fail') 'agent log has no heartbeat.write.fail'

    # ---- 干净退出：关 stdin -> fixture 返回 -> VMDeath -> state=stopped ----------
    Check (-not $proc.HasExited) 'target JVM still running before shutdown'
    try { $proc.StandardInput.Close() } catch { }
    if (-not $proc.WaitForExit($ExitWaitSec * 1000)) {
        try { $proc.Kill() } catch { }
        [void]$proc.WaitForExit(5000)
        Add-Failure ('target JVM did not exit within ' + $ExitWaitSec + 's')
    } else {
        Write-Ok 'target JVM exited cleanly after stdin EOF'
    }
    $stdoutText = ''
    $stderrText = ''
    try { $stdoutText = $stdoutTask.Result } catch { }
    try { $stderrText = $stderrTask.Result } catch { }
    Check ($stdoutText -match 'TARGET_EXIT') 'target printed TARGET_EXIT'
    if ($stderrText -match 'fatal error|EXCEPTION_ACCESS_VIOLATION|hs_err') {
        Add-Failure ('target JVM reported a crash-like error: ' + $stderrText)
    } else {
        Write-Ok 'no fatal error / access violation in target stderr'
    }

    Start-Sleep -Milliseconds 500
    $hb3 = Read-Heartbeat $hbPath
    $ts3 = 0L
    [void][long]::TryParse([string]$hb3.Fields['ts'], [ref]$ts3)
    $mtime3 = $hb3.MtimeTicks
    Check ($hb3.Exists) 'heartbeat file still present after exit (stale-by-age, not deleted)'
    Check ([string]$hb3.Fields['state'] -eq 'stopped') 'final heartbeat has state=stopped (VMDeath path)'
    Check ($ts3 -eq $ts2) ('final heartbeat does not refresh ts: ' + $ts2 + ' -> ' + $ts3)

    Start-Sleep -Seconds 3
    $hb4 = Read-Heartbeat $hbPath
    $ts4 = 0L
    [void][long]::TryParse([string]$hb4.Fields['ts'], [ref]$ts4)
    Check ($hb4.MtimeTicks -eq $mtime3) 'heartbeat mtime frozen after the JVM exited (no refresh)'
    Check ($ts4 -eq $ts3) 'heartbeat ts frozen after the JVM exited'

    $agentText2 = Read-SharedText $agentLog
    Check ($agentText2 -match 'event=heartbeat\.stop') 'agent log has event=heartbeat.stop'

    Write-Host ''
    if ($script:Failures.Count -eq 0) {
        Write-Host ('SS_JYMTI HEARTBEAT SELFTEST OK (' + $script:CheckCount + ' checks)') -ForegroundColor Green
        if ($Keep) { Write-Info ('kept: ' + $work) }
        exit 0
    }
    Write-Host ('SS_JYMTI HEARTBEAT SELFTEST FAILED (' + $script:Failures.Count + ' failures, ' +
        $script:CheckCount + ' checks)') -ForegroundColor Red
    Write-Info ('work dir: ' + $work)
    Write-Info ('agent log: ' + $agentLog)
    if ($agentText2 -ne '') {
        Write-Host '--- agent log (tail) ---'
        ($agentText2 -split "`r?`n") | Select-Object -Last 30 | ForEach-Object { Write-Host $_ }
    }
    exit 1
} finally {
    if ($null -ne $proc) {
        try {
            if (-not $proc.HasExited) { $proc.Kill(); [void]$proc.WaitForExit(5000) }
        } catch { }
        try { $proc.Dispose() } catch { }
    }
    # 失败时保留现场（GameDir / agent log）便于排查；成功且未 -Keep 时清理。
    if (-not $Keep -and $script:Failures.Count -eq 0 -and (Test-Path -LiteralPath $work)) {
        try { Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue } catch { }
    }
}
