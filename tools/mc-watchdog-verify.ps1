# mc-watchdog-verify.ps1
#
# Real-machine acceptance harness for the watchdog / probe / invariants work
# (R-EOL-7/8/9/11/12/13, evidence items (1)-(4)). It reuses the deployment,
# backup, RCON and restore skeleton of tools\mc-native-verify.ps1 and adds one
# scenario per acceptance criterion.
#
# What every scenario does:
#   1) refuses to run on a dirty tree (leftover deployment / leftover JVM args)
#   2) backs up the star sword mod jar(s) + user_jvm_args.txt and the SHA-256 of
#      every third-party jar in mods\ (read-only proof)
#   3) deploys the built mod jar and the scenario's JVM arguments
#   4) rotates logs/starsword-agent.log and logs/star_sword_jvmti.log so only the
#      current run is parsed
#   5) starts the server through C:\mcv\scripts\mcserver.ps1, waits for "Done ("
#   6) runs the scenario body (RCON + log assertions, optional test attacker)
#   7) stops the server (graceful RCON "stop" first, forced kill only as fallback)
#   8) restores mods\ and user_jvm_args.txt and verifies the restoration
#   9) archives server.out.log / latest.log / agent log / native log / mod log
#      into <evidence>\<scenario>\ so S7 can scan every scenario afterwards
#
# Scenarios:
#   s1-attach-timing        R-EOL-7/38  first watchdog round:
#                           - after "watchdog started"
#                           - before any "watchdog probe:" line
#                           - within 2 probe periods after "repair.gate.open"
#                             (the loading gate's own clock; attach->round is NOT
#                             the criterion, because -javaagent may attach 10-20s
#                             before the server starts ticking)
#   s2-idle                 R-EOL-8/11 5 min zero players: no [tamper]; repair spacing
#                           monotonic non-decreasing and >= 0.9x the scheduled interval;
#                           tick rises while hook does not
#   s3-single-overwrite     R-EOL-8  attacker overwrites getHealth once; [tamper]
#                           reason=INJECTION_OVERWRITTEN within 2*activeProbe+1500ms;
#                           next round applied>0 + hookCalls resume; RCON ACTIVE
#   s4-sustained-overwrite  R-EOL-12 attacker re-applies every 5s for 90s; >=2
#                           tampers, growing spacing, no probe-level hot loop
#   s5-shelled              CLASS_SHELLED + R-EOL-9: attacker makes
#                           InvariantFacts.keyMethodBody() return "shelved";
#                           invariant.drift name=sword.keymethod.body, RCON
#                           failure reason CLASS_SHELLED, NONE after removal
#   s6-invariants-baseline  R-EOL-9/13: invariants file, entries=3, stable
#                           drift=0, applied baseline recorded (never hard-coded)
#   s7-compatibility        every third-party mod still loads, no hs_err, clean
#   s8-quarantine           S3' reversible isolation: UNKNOWN candidate -> quarantine
#                           -> s3.effective -> window restore -> attacker recovers
#                           -> second isolation allowed -> third rate-limited.
#                           -S3Mode dryrun only proves candidate output + zero patches.
#                           shutdown, no ERROR from our own loggers
#
# Exit codes:
#   0 = every executed scenario passed
#   1 = at least one scenario failed (MC WATCHDOG VERIFY FAILED + failed items)
#   2 = input artifact / environment precondition missing
#
# This .ps1 is deliberately ASCII-only. Windows PowerShell 5.1 reads a BOM-less
# script as ANSI, so non-ASCII literals would corrupt. Chinese log/RCON strings
# are therefore expressed as .NET regex \uXXXX escapes.
#
# No third-party mod name, class name or package name appears in any assertion:
# the attacker target, intercept and descriptor are parameters, and the probe
# entity is a vanilla entity named only in RCON commands (data, not assertions).

[CmdletBinding()]
param(
    # Scenario to run, or 'all' to run s1..s8. Default for 'all' is SERIAL:
    # each scenario runs in its own child PowerShell process and restarts the
    # server, so one failure/OOM cannot abort the rest. -Fast keeps the legacy
    # in-process batch (smoke only; may OOM on a small machine).
    [ValidateSet('s1-attach-timing', 's2-idle', 's3-single-overwrite', 's4-sustained-overwrite',
        's5-shelled', 's6-invariants-baseline', 's7-compatibility', 's8-quarantine',
    's9-deathtrap', 'all')]
    [string]$Scenario = 's1-attach-timing',

    # Leave the server running and the deployment in place (single scenario only).
    [switch]$KeepOpen,

    # Legacy in-process batch mode for -Scenario all. The default (-Fast absent)
    # runs every scenario in its own child PowerShell process, restarting the
    # server for each scenario and releasing the JVM's memory in between.
    # -Fast is known to OOM on small machines; use it only for a quick smoke.
    [switch]$Fast,

    # Server heap cap in MB. 0 (default) = min(4096, availableMB - 1024), floor
    # 1024, printed as an actual -Xmx value for every started server.
    [int]$ServerMemoryMb = 0,

    # Mod jar to deploy. Default: newest build\libs\star_sword_mod-*.jar.
    [string]$ModJar = '',

    # Native library for -Dstar_sword.native.lib.
    [string]$NativeLib = '',

    # Test attacker jar. Default: attacker\build\libs\attacker.jar.
    [string]$AttackerJar = '',

    # java.exe for the RCON helper / attacker helper.
    [string]$JavaExe = '',

    # Test server root (the directory that contains server\ and scripts\).
    [string]$McvRoot = 'C:\mcv',

    # Startup budget in seconds.
    [int]$TimeoutSec = 300,

    # s2: idle observation window in seconds (criterion says 5 minutes).
    [int]$IdleSeconds = 300,

    # s4: sustained-overwrite window in seconds.
    [int]$SustainedSeconds = 90,

    # s6 phase B: stability window in seconds (criterion says 2 minutes).
    [int]$BaselineSeconds = 120,

    # s6 phase A: measurement window in seconds (only to read the applied baseline).
    [int]$MeasureSeconds = 30,

    # s6: source invariants TSV. Default: native\starsword_jvmti\spec\invariants-starsword.tsv
    [string]$InvariantsSource = '',

    # Evidence root. Default: <McvRoot>\logs\watchdog-verify\<timestamp>.
    [string]$EvidenceRoot = '',

    # Test attacker target/intercept/descriptor (vanilla class by default; the
    # harness never hard-codes a third-party type).
    [string]$AttackerTarget = 'net.minecraft.world.entity.LivingEntity',
    [string]$AttackerIntercept = 'getHealth',
    [string]$AttackerDescriptor = '()F',

    # s5: the read-only fact method that the attacker shells.
    [string]$ShellTarget = 'cn.autoforged.star_sword_mod_1785589476.helper.InvariantFacts',
    [string]$ShellMethod = 'keyMethodBody',
    [string]$ShellDescriptor = '()Ljava/lang/String;',
    [string]$ShellValue = 'shelved',

    # s5: protocol bot classes (a headless player is required because
    # AgentStatus.tick() is driven by the per-player server tick).
    [string]$BotClasses = '',
    [int]$BotStaySeconds = 240,

    # Named -> runtime (SRG) mapping the server actually runs with. The runtime
    # class file has m_XXXXX_ names, so the test attacker must be told the mapped
    # name; the harness resolves it from the mod's own build mapping instead of
    # hard-coding an m_ id.
    [string]$MappingFile = '',

    # s7: expected number of jars in mods\ (12 third-party + our own).
    [int]$ExpectedModJarCount = 13,

    # s8: S3' mode to test. enforce (default) runs the full reversible flow;
    # dryrun only proves candidate output + "would quarantine" with zero patches.
    [ValidateSet('enforce', 'dryrun', 'audit', 'off')]
    [string]$S3Mode = 'enforce',

    # Non-fatal tuning knobs (they never change a pass/fail threshold).
    [int]$ActivityIntervalMs = 400,
    [int]$PollMs = 250
)

$ErrorActionPreference = 'Stop'

# ---------------------------------------------------------------------------
# fixed paths / state
# ---------------------------------------------------------------------------

$script:repoRoot = Split-Path -Parent $PSScriptRoot
$script:mcvRoot = $McvRoot
$script:serverDir = Join-Path $McvRoot 'server'
$script:modsDir = Join-Path $script:serverDir 'mods'
$script:logsDir = Join-Path $script:serverDir 'logs'
$script:outLog = Join-Path (Join-Path $McvRoot 'logs') 'server.out.log'
$script:errLog = Join-Path (Join-Path $McvRoot 'logs') 'server.err.log'
$script:pidFile = Join-Path $script:serverDir '.harness-server.pid'
$script:serverScript = Join-Path $McvRoot 'scripts\mcserver.ps1'
$script:agentLog = Join-Path $script:logsDir 'starsword-agent.log'
$script:jvmtiLog = Join-Path $script:logsDir 'star_sword_jvmti.log'
$script:configDir = Join-Path $script:serverDir 'config\star_sword'

$script:timestamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$script:workDir = Join-Path $env:TEMP ('mc-watchdog-verify-' + $script:timestamp)
$script:backupDir = $null
$script:jvmArgsPath = $null
$script:jvmArgsBackup = $null
$script:keepOpen = [bool]$KeepOpen
$script:scenarioCompleted = $false
$script:failures = @()
$script:report = @()
$script:ranScenarios = @()
$script:serverRunning = $false
$script:javaExeResolved = ''
$script:thirdPartyHashes = @{}
$script:botProcess = $null
$script:botOutFile = $null
$script:modJarSha = ''
$script:lastAppliedBaseline = $null

# Probe period the criteria talk about. It is read from the agent log line, not
# assumed. The detection-latency window (S3) uses the *active* period
# (watchdogprobe.active, default 500ms), also read from "watchdog started".
$script:probePeriodMs = 1500

# Heap cap actually appended to user_jvm_args.txt (printed per run). Computed
# once so every scenario in a serial batch uses the same value.
$script:heapLimitMb = 0

function Get-AvailableMemoryMb {
    # Sandboxed sessions can deny CIM; Get-Counter still works. -1 = unknown.
    try {
        $value = (Get-Counter '\Memory\Available MBytes' -ErrorAction Stop).CounterSamples[0].CookedValue
        if ($null -ne $value -and $value -gt 0) { return [int]$value }
    } catch { }
    try {
        $os = Get-CimInstance Win32_OperatingSystem -ErrorAction Stop
        if ($os -and $os.FreePhysicalMemory -gt 0) {
            return [int]($os.FreePhysicalMemory / 1024)
        }
    } catch { }
    return -1
}

function Resolve-HeapLimitMb {
    if ($ServerMemoryMb -gt 0) { return $ServerMemoryMb }
    $available = Get-AvailableMemoryMb
    if ($available -le 0) {
        Write-Host '  heap: available memory unknown -> -Xmx4096M (historical default; pass -ServerMemoryMb to override)'
        return 4096
    }
    $limit = [Math]::Min(4096, $available - 1024)
    if ($limit -lt 1024) { $limit = 1024 }
    Write-Host ('  heap: -Xmx' + $limit + 'M (available=' + $available + 'MB, cap=min(4096, available-1024))')
    return [int]$limit
}

# ---------------------------------------------------------------------------
# small helpers (same conventions as tools\mc-native-verify.ps1)
# ---------------------------------------------------------------------------

function Write-Step([string]$Text) {
    Write-Host ''
    Write-Host ('=== ' + $Text + ' ===')
}

function Add-Failure([string]$Message) {
    $script:failures += $Message
    Write-Host ('[FAIL] ' + $Message)
}

function Assert-True([string]$Name, [bool]$Condition, [string[]]$Evidence = @()) {
    if ($Condition) {
        Write-Host ('[PASS] ' + $Name)
    } else {
        Add-Failure $Name
    }
    foreach ($line in $Evidence) {
        if ($line) { Write-Host ('       ' + $line.Trim()) }
    }
}

function Verdict([bool]$Condition) {
    if ($Condition) { return 'PASS' }
    return 'FAIL'
}

function Join-Detail([string]$Detail) {
    if ($Detail) { return (' | ' + $Detail) }
    return ''
}

function Add-Report([string]$ScenarioName, [string]$Criterion, [string]$Verdict, [string]$Detail) {
    $script:report += [pscustomobject]@{
        scenario  = $ScenarioName
        criterion = $Criterion
        verdict   = $Verdict
        detail    = $Detail
    }
    Write-Host ('[REPORT] ' + $ScenarioName + ' | ' + $Criterion + ' = ' + $Verdict + (Join-Detail $Detail))
}

function Read-TextShared([string]$Path) {
    if (-not $Path -or -not (Test-Path -LiteralPath $Path)) { return '' }
    $fs = $null
    try {
        $fs = New-Object System.IO.FileStream($Path, [System.IO.FileMode]::Open,
            [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
        $reader = New-Object System.IO.StreamReader($fs, [System.Text.Encoding]::UTF8, $true)
        return $reader.ReadToEnd()
    } catch {
        return ''
    } finally {
        if ($fs) { $fs.Dispose() }
    }
}

function Get-MatchingLines([string]$Text, [string]$Pattern) {
    if (-not $Text) { return @() }
    return @(($Text -split "\r?\n") | Where-Object { $_ -match $Pattern } | ForEach-Object { $_.Trim() })
}

function Get-TailLines([string]$Path, [int]$Count) {
    $text = Read-TextShared $Path
    if (-not $text) { return @() }
    $lines = @($text -split "\r?\n")
    if ($lines.Length -eq 0) { return @() }
    $start = [Math]::Max(0, $lines.Length - $Count)
    return @($lines[$start..($lines.Length - 1)])
}

function Get-FieldLong([string]$Line, [string]$Name) {
    if (-not $Line) { return $null }
    $m = [regex]::Match($Line, [regex]::Escape($Name) + '=(-?\d+)')
    if ($m.Success) { return [long]$m.Groups[1].Value }
    return $null
}

function Get-FieldText([string]$Line, [string]$Name) {
    if (-not $Line) { return '' }
    $m = [regex]::Match($Line, [regex]::Escape($Name) + '=([^ ]+)')
    if ($m.Success) { return $m.Groups[1].Value }
    return ''
}

function Get-ServerPid {
    if (-not (Test-Path -LiteralPath $script:pidFile)) { return 0 }
    $raw = Get-Content -LiteralPath $script:pidFile -Raw -ErrorAction SilentlyContinue
    if (-not $raw) { return 0 }
    $procId = 0
    if (-not [int]::TryParse($raw.Trim(), [ref]$procId)) { return 0 }
    if ($null -eq (Get-Process -Id $procId -ErrorAction SilentlyContinue)) { return 0 }
    return $procId
}

function Test-ServerRunning {
    return ((Get-ServerPid) -gt 0)
}

function Quote-ProcessArgument([string]$Value) {
    if ($null -eq $Value -or $Value -eq '') { return '""' }
    if ($Value -match '[\s"]') {
        return ('"' + ($Value -replace '"', '\"') + '"')
    }
    return $Value
}

function Invoke-ChildCapture([string]$FilePath, [string[]]$Arguments, [int]$WaitSec, [switch]$WaitForExit) {
    # File redirection instead of pipelines: a long-lived grandchild (the server
    # JVM, the protocol bot) may inherit the stdout pipe and block a pipe reader
    # forever. This mirrors tools\mc-native-verify.ps1.
    $id = [guid]::NewGuid().ToString('N')
    $outFile = Join-Path $script:workDir ($id + '.out')
    $errFile = Join-Path $script:workDir ($id + '.err')
    if ($WaitForExit) {
        $proc = Start-Process -FilePath $FilePath -ArgumentList $Arguments `
            -RedirectStandardOutput $outFile -RedirectStandardError $errFile -PassThru -NoNewWindow -Wait
        $exitCode = $proc.ExitCode
    } else {
        $proc = Start-Process -FilePath $FilePath -ArgumentList $Arguments `
            -RedirectStandardOutput $outFile -RedirectStandardError $errFile -PassThru -NoNewWindow
        $watch = [System.Diagnostics.Stopwatch]::StartNew()
        while (-not $proc.HasExited) {
            if ($watch.Elapsed.TotalSeconds -ge $WaitSec) {
                try { $proc.Kill() } catch { }
                return [pscustomobject]@{ ExitCode = $null; TimedOut = $true; Text = ''; Error = 'timeout after ' + $WaitSec + 's' }
            }
            Start-Sleep -Milliseconds 100
        }
        $exitCode = $null
    }
    try { $proc.Dispose() } catch { }
    return [pscustomobject]@{
        ExitCode = $exitCode
        TimedOut = $false
        Text     = (Read-TextShared $outFile)
        Error    = (Read-TextShared $errFile)
    }
}

function Invoke-ServerScript([string]$Action) {
    $psExe = Join-Path $PSHOME 'powershell.exe'
    if (-not (Test-Path -LiteralPath $psExe)) { $psExe = 'powershell.exe' }
    $argList = @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', ('"' + $script:serverScript + '"'), $Action)
    $result = Invoke-ChildCapture $psExe $argList 120
    if ($result.TimedOut) { return 'timeout' }
    return (($result.Text + "`n" + $result.Error).Trim())
}

function Invoke-Rcon([string]$Command) {
    $argList = @(
        '-Dfile.encoding=UTF-8',
        '-Dsun.stdout.encoding=UTF-8',
        '-Dsun.stderr.encoding=UTF-8',
        '-cp', $script:rconCp,
        'RconSend',
        ('"' + $Command + '"')
    )
    $result = Invoke-ChildCapture $script:javaExeResolved $argList 60 -WaitForExit
    return [pscustomobject]@{
        ExitCode = $result.ExitCode
        Text     = $result.Text
        Error    = $result.Error
        TimedOut = $result.TimedOut
    }
}

function Invoke-RconOk([string]$Command) {
    # Fire-and-forget variant for activity traffic; returns the raw text.
    $r = Invoke-Rcon $Command
    if ($r.ExitCode -ne 0) {
        Write-Host ('  rcon command failed (' + $Command + '): ' + ($r.Error -replace "\r?\n", ' '))
    }
    return $r.Text
}

function Wait-RconCommand([string]$Command, [datetime]$Deadline) {
    $last = $null
    while ((Get-Date) -lt $Deadline) {
        $last = Invoke-Rcon $Command
        if ($last.ExitCode -eq 0 -and $last.Text.Trim()) { return $last }
        Start-Sleep -Milliseconds 500
    }
    return $last
}

function Wait-FilePattern([string]$Path, [string]$Pattern, [datetime]$Deadline) {
    while ((Get-Date) -lt $Deadline) {
        $text = Read-TextShared $Path
        if ($text -and ($text -match $Pattern)) {
            return [pscustomobject]@{ Matched = $true; Text = $text; ElapsedMs = 0 }
        }
        Start-Sleep -Milliseconds $PollMs
    }
    return [pscustomobject]@{ Matched = $false; Text = (Read-TextShared $Path); ElapsedMs = 0 }
}

function Wait-AgentPattern([string]$Pattern, [datetime]$Deadline) {
    return (Wait-FilePattern $script:agentLog $Pattern $Deadline)
}

function Get-AgentText {
    return (Read-TextShared $script:agentLog)
}

function Get-NativeText {
    return (Read-TextShared $script:jvmtiLog)
}

function Get-NewestModLog {
    if (-not (Test-Path -LiteralPath $script:logsDir)) { return $null }
    return (Get-ChildItem -LiteralPath $script:logsDir -Filter 'star_sword_mod_*.log' -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1)
}

function Get-ModLogText {
    $log = Get-NewestModLog
    if (-not $log) { return '' }
    return (Read-TextShared $log.FullName)
}

function Get-ScenarioDir([string]$Name) {
    $dir = Join-Path $script:evidenceRoot $Name
    if (-not (Test-Path -LiteralPath $dir)) { New-Item -ItemType Directory -Force -Path $dir | Out-Null }
    return $dir
}

# ---------------------------------------------------------------------------
# environment: deploy / restore / start / stop
# ---------------------------------------------------------------------------

function Test-DirtyTree {
    # A leftover deployment makes the backup step archive our own build as the
    # "original" jar, which would silently destroy the 2.2.13 baseline. Refuse.
    $problems = @()
    $deployedName = Split-Path -Leaf $script:modJar
    $deployedPath = Join-Path $script:modsDir $deployedName
    if (Test-Path -LiteralPath $deployedPath) {
        $hash = (Get-FileHash -LiteralPath $deployedPath -Algorithm SHA256).Hash
        if ($hash -eq $script:modJarSha) {
            $problems += ('mods\' + $deployedName + ' is this build already (leftover deployment)')
        }
    }
    if (Test-Path -LiteralPath $script:jvmArgsPath) {
        $argsText = Read-TextShared $script:jvmArgsPath
        if ($argsText -match '-Dstar_sword\.agent\.channel=') {
            $problems += 'user_jvm_args.txt still contains -Dstar_sword.agent.channel (leftover)'
        }
    }
    return $problems
}

function Initialize-BackupAndDeploy([string]$JvmArgsBlock, [string]$Label) {
    # One backup directory per server start: S6 starts the server twice, and a
    # shared directory would archive the *deployed* jar as an "original" on the
    # second start, leaving two star sword jars in mods\ after the restore.
    $script:backupDir = Join-Path (Join-Path $script:mcvRoot 'mods-archive\mc-watchdog-verify-') $script:timestamp
    $script:backupDir = Join-Path $script:backupDir $Label
    if (-not (Test-Path -LiteralPath $script:backupDir)) {
        New-Item -ItemType Directory -Force -Path $script:backupDir | Out-Null
    }

    $existing = @(Get-ChildItem -LiteralPath $script:modsDir -Filter 'star_sword_mod-*.jar' -File -ErrorAction SilentlyContinue)
    foreach ($f in $existing) {
        Move-Item -LiteralPath $f.FullName -Destination (Join-Path $script:backupDir $f.Name) -Force
    }
    Write-Host ('  archived ' + $existing.Count + ' existing star sword jar(s) -> ' + $script:backupDir)

    $script:jvmArgsPath = Join-Path $script:serverDir 'user_jvm_args.txt'
    if (-not (Test-Path -LiteralPath $script:jvmArgsPath)) { throw ('user_jvm_args.txt not found: ' + $script:jvmArgsPath) }
    $script:jvmArgsBackup = Join-Path $script:backupDir 'user_jvm_args.txt.bak'
    Copy-Item -LiteralPath $script:jvmArgsPath -Destination $script:jvmArgsBackup -Force

    $deployedJar = Join-Path $script:modsDir (Split-Path -Leaf $script:modJar)
    Copy-Item -LiteralPath $script:modJar -Destination $deployedJar -Force
    Write-Host ('  deployed ' + (Split-Path -Leaf $script:modJar) + ' (' + $script:modJarSha.Substring(0, 12) + ')')

    $lines = @($JvmArgsBlock -split "\r?\n" | Where-Object { $_ -ne '' })
    if ($script:heapLimitMb -gt 0) {
        # mcserver.ps1 passes -Xms2G -Xmx4G *before* @user_jvm_args.txt; later
        # flags win, so these are the heap the JVM actually runs with.
        $xms = [Math]::Min(2048, $script:heapLimitMb)
        $lines += @(('-Xms' + $xms + 'M'), ('-Xmx' + $script:heapLimitMb + 'M'))
        Write-Host ('  heap args appended: -Xms' + $xms + 'M -Xmx' + $script:heapLimitMb + 'M')
    }
    Add-Content -LiteralPath $script:jvmArgsPath -Value $lines -Encoding ASCII
    Write-Host '  appended JVM args:'
    foreach ($line in $lines) { Write-Host ('    ' + $line) }

    # Rotate the two append-only logs so this run is parsed in isolation.
    if (Test-Path -LiteralPath $script:agentLog) {
        Move-Item -LiteralPath $script:agentLog -Destination ($script:agentLog + '.prev-' + $Label) -Force
    }
    if (Test-Path -LiteralPath $script:jvmtiLog) {
        Move-Item -LiteralPath $script:jvmtiLog -Destination ($script:jvmtiLog + '.prev-' + $Label) -Force
    }
}

function Stop-ServerGraceful {
    if (-not (Test-ServerRunning)) {
        Write-Host '  server already stopped'
        if (Test-Path -LiteralPath $script:pidFile) { Remove-Item -LiteralPath $script:pidFile -Force }
        return
    }
    # Prefer the vanilla console "stop" over a hard kill: only a real shutdown
    # produces "Stopping server", the Agent_OnUnload summary (invariant.done) and
    # a clean log tail, which S7 has to judge.
    $r = Invoke-Rcon 'stop'
    Write-Host ('  rcon stop issued (exit=' + $r.ExitCode + ')')
    $deadline = (Get-Date).AddSeconds(90)
    while ((Get-Date) -lt $deadline) {
        if (-not (Test-ServerRunning)) {
            Write-Host '  server process exit confirmed (graceful)'
            if (Test-Path -LiteralPath $script:pidFile) { Remove-Item -LiteralPath $script:pidFile -Force }
            return
        }
        Start-Sleep -Milliseconds 500
    }
    Write-Host '  graceful stop timed out; falling back to the controller stop'
    $out = Invoke-ServerScript 'stop'
    Write-Host ('  mcserver: ' + $out)
    $hardDeadline = (Get-Date).AddSeconds(20)
    while ((Get-Date) -lt $hardDeadline) {
        if (-not (Test-ServerRunning)) { break }
        Start-Sleep -Milliseconds 500
    }
    if (Test-Path -LiteralPath $script:pidFile) { Remove-Item -LiteralPath $script:pidFile -Force }
    if (Test-ServerRunning) {
        $procId = Get-ServerPid
        if ($procId -gt 0) { Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue }
        Start-Sleep -Seconds 2
    }
}

function Restore-Environment {
    if (-not $script:backupDir -or -not (Test-Path -LiteralPath $script:backupDir)) {
        Write-Host '  nothing to restore (no backup dir)'
        return
    }
    $expectedJars = @(Get-ChildItem -LiteralPath $script:backupDir -Filter '*.jar' -File -ErrorAction SilentlyContinue |
        ForEach-Object { $_.Name } | Sort-Object)
    $deployed = @(Get-ChildItem -LiteralPath $script:modsDir -Filter 'star_sword_mod-*.jar' -File -ErrorAction SilentlyContinue)
    foreach ($f in $deployed) { Remove-Item -LiteralPath $f.FullName -Force }
    $backedUp = @(Get-ChildItem -LiteralPath $script:backupDir -Filter '*.jar' -File -ErrorAction SilentlyContinue)
    foreach ($f in $backedUp) {
        Move-Item -LiteralPath $f.FullName -Destination (Join-Path $script:modsDir $f.Name) -Force
    }
    Write-Host ('  restored ' + $backedUp.Count + ' original star sword mod jar(s)')

    $expectedArgs = $null
    if ($script:jvmArgsBackup -and (Test-Path -LiteralPath $script:jvmArgsBackup)) {
        $expectedArgs = Read-TextShared $script:jvmArgsBackup
        Copy-Item -LiteralPath $script:jvmArgsBackup -Destination $script:jvmArgsPath -Force
        Write-Host '  restored user_jvm_args.txt'
    }

    $nowJars = @(Get-ChildItem -LiteralPath $script:modsDir -Filter 'star_sword_mod-*.jar' -File -ErrorAction SilentlyContinue |
        ForEach-Object { $_.Name } | Sort-Object)
    $jarsOk = (($nowJars -join '|') -eq ($expectedJars -join '|'))
    $jarEvidence = @()
    if ($nowJars.Count -gt 0) { $jarEvidence += ('mods now: ' + ($nowJars -join ', ')) } else { $jarEvidence += 'mods now: <none>' }
    if ($expectedJars.Count -gt 0) { $jarEvidence += ('expected: ' + ($expectedJars -join ', ')) } else { $jarEvidence += 'expected: <none>' }
    Assert-True 'environment restored: star sword mod jar(s) match the backup' $jarsOk $jarEvidence

    if ($null -ne $expectedArgs) {
        $nowArgs = Read-TextShared $script:jvmArgsPath
        Assert-True 'environment restored: user_jvm_args.txt matches the backup' ($nowArgs -eq $expectedArgs)
    }
    Assert-True 'environment restored: server is stopped' (-not (Test-ServerRunning))
}

function Start-ScenarioServer([string]$JvmArgsBlock, [string]$Label) {
    $script:scenarioCompleted = $false
    Initialize-BackupAndDeploy $JvmArgsBlock $Label

    Write-Host '  starting server ...'
    $startOut = Invoke-ServerScript 'start'
    Write-Host ('  mcserver: ' + $startOut)
    if ($startOut -notmatch 'started pid=') {
        throw ('server start failed: ' + $startOut)
    }
    $script:serverRunning = $true

    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    $done = $false
    while ((Get-Date) -lt $deadline) {
        $outText = Read-TextShared $script:outLog
        if ($outText -match 'Done \(') { $done = $true; break }
        if (-not (Test-ServerRunning)) { break }
        Start-Sleep -Seconds 2
    }
    if (-not $done) {
        Write-Host '  server did not reach "Done (":'
        foreach ($line in (Get-TailLines $script:outLog 25)) { if ($line.Trim()) { Write-Host ('    ' + $line.Trim()) } }
        throw ('server did not reach "Done (" within ' + $TimeoutSec + 's')
    }
    Write-Host '  server reached "Done ("'
    Clear-TestEntities
}

function Complete-ScenarioServer {
    param([string]$Name)
    if ($script:scenarioCompleted) { return }
    $script:scenarioCompleted = $true
    if ($script:keepOpen) {
        Write-Host '  -KeepOpen: server and deployment left in place'
        return
    }
    Stop-Bot
    Stop-Activity
    Stop-ServerGraceful
    Restore-Environment
    Copy-ScenarioEvidence $Name
    if ((Test-Path -LiteralPath $script:backupDir) -and -not (Test-ServerRunning)) {
        $left = @(Get-ChildItem -LiteralPath $script:backupDir -Force -ErrorAction SilentlyContinue)
        if ($left.Count -le 1) { Remove-Item -LiteralPath $script:backupDir -Recurse -Force -ErrorAction SilentlyContinue }
    }
}

function Copy-ScenarioEvidence([string]$Name) {
    if (-not $script:evidenceRoot) { return }
    $dir = Get-ScenarioDir $Name
    $pairs = @(
        @{ Source = $script:outLog; Leaf = 'server.out.log' },
        @{ Source = $script:errLog; Leaf = 'server.err.log' },
        @{ Source = (Join-Path $script:logsDir 'latest.log'); Leaf = 'latest.log' },
        @{ Source = $script:agentLog; Leaf = 'starsword-agent.log' },
        @{ Source = $script:jvmtiLog; Leaf = 'star_sword_jvmti.log' },
        @{ Source = (Join-Path $script:logsDir 'star_sword_mod_1785589476.log'); Leaf = 'star_sword_mod.log' }
    )
    foreach ($pair in $pairs) {
        if ($pair.Source -and (Test-Path -LiteralPath $pair.Source)) {
            Copy-Item -LiteralPath $pair.Source -Destination (Join-Path $dir $pair.Leaf) -Force -ErrorAction SilentlyContinue
        }
    }
    $summary = @()
    $summary += ('scenario  : ' + $Name)
    $summary += ('timestamp : ' + $script:timestamp)
    $summary += ('mod jar   : ' + $script:modJar + '  sha256=' + $script:modJarSha)
    $summary += ('native lib: ' + $script:NativeLib)
    $summary += ('evidence  : ' + $dir)
    foreach ($row in @($script:report | Where-Object { $_.scenario -eq $Name })) {
        $summary += ('  ' + $row.criterion + ' = ' + $row.verdict + (Join-Detail $row.detail))
    }
    $summary | Out-File -LiteralPath (Join-Path $dir 'summary.txt') -Encoding UTF8
}

# ---------------------------------------------------------------------------
# activity generator (RCON damage on a vanilla probe entity)
# ---------------------------------------------------------------------------

$script:activityLoops = 0

function Send-Activity {
    # Keep a tagged pool of vanilla entities alive and hurt one of them at
    # random. Every getHealth call runs the injected guard, so hookCalls only
    # advances while the injection is alive. Two details matter for a clean
    # measurement:
    #   * the pool is kept alive by regeneration (max_health alone did NOT set
    #     the current health: a fresh pig spawns at 10 HP and the pool died after
    #     ~30s, which froze hookCalls and fabricated a false tamper);
    #   * sort=random hits a non-invulnerable entity instead of the same one.
    $script:activityLoops++
    if (($script:activityLoops % 10) -eq 1) {
        Invoke-RconOk 'forceload add 0 0' | Out-Null
        # Single-quoted NBT: the RCON argument is wrapped in double quotes by
        # RconSend, so inner double quotes never survive the command line.
        $spawn = "summon minecraft:pig 8 100 8 {NoAI:1b,NoGravity:1b,Silent:1b,PersistenceRequired:1b,Tags:['ss_verify'],Health:1000f,Attributes:[{Name:'minecraft:generic.max_health',Base:1000.0}]}"
        Invoke-RconOk $spawn | Out-Null
        Invoke-RconOk 'effect give @e[type=minecraft:pig,tag=ss_verify] minecraft:regeneration 1000000 9 true' | Out-Null
    }
    Invoke-RconOk 'damage @e[type=minecraft:pig,tag=ss_verify,sort=random,limit=1] 2 minecraft:generic' | Out-Null
}

function Stop-Activity {
    # Only our own tagged entities are removed; nothing else in the world is touched.
    Invoke-RconOk 'kill @e[type=minecraft:pig,tag=ss_verify]' | Out-Null
}

function Clear-TestEntities {
    # Every scenario starts from a world without harness leftovers. Without this
    # a previous run's probe entities keep calling getHealth and turn the "idle"
    # window into a busy one, which would invalidate the R-EOL-11 measurement.
    Invoke-RconOk 'kill @e[type=minecraft:pig,tag=ss_verify]' | Out-Null
}

function Read-HookCalls {
    # The status line carries the last sampled hook counter.
    $r = Invoke-Rcon 'starsword agent status'
    if (-not $r.Text) { return $null }
    $m = [regex]::Match($r.Text, '\u94a9\u5b50\u8ba1\u6570=(-?\d+)')
    if ($m.Success) { return [long]$m.Groups[1].Value }
    return $null
}

function Wait-HookAdvance([long]$From, [int]$Delta, [int]$TimeoutSec, [switch]$KeepActivity) {
    # Polls status until hookCalls grew by at least $Delta since $From.
    # -KeepActivity keeps feeding getHealth traffic: without it, an idle server
    # would legitimately never call the hook again and "no growth" would be a
    # measurement artefact rather than a repair failure.
    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    $last = $From
    while ((Get-Date) -lt $deadline) {
        if ($KeepActivity) { Send-Activity }
        $current = Read-HookCalls
        if ($null -ne $current) {
            $last = $current
            if ($current -ge ($From + $Delta)) { return $current }
        }
        if (-not $KeepActivity) { Start-Sleep -Milliseconds 500 }
        else { Start-Sleep -Milliseconds $ActivityIntervalMs }
    }
    return $last
}

# ---------------------------------------------------------------------------
# attacker (test fixture) attach
# ---------------------------------------------------------------------------

function Start-Attacker([string]$Options, [string]$LogLabel) {
    $procId = Get-ServerPid
    if ($procId -le 0) {
        Add-Failure 'cannot attach the test attacker: server JVM pid is unknown'
        return $null
    }
    $logPath = Join-Path $script:workDir ('attacker-' + $LogLabel + '.log')
    $argList = @(
        '-Dfile.encoding=UTF-8',
        '-jar', (Quote-ProcessArgument $script:attackerJar),
        [string]$procId,
        (Quote-ProcessArgument $script:attackerJar),
        (Quote-ProcessArgument $Options)
    )
    Write-Host ('  attacker: java -jar attacker.jar ' + $procId + ' <jar> ' + $Options)
    $result = Invoke-ChildCapture $script:javaExeResolved $argList 120 -WaitForExit
    $text = (($result.Text + "`n" + $result.Error).Trim())
    $text | Out-File -LiteralPath $logPath -Encoding UTF8
    foreach ($line in ($text -split "\r?\n")) {
        if ($line.Trim()) { Write-Host ('    ' + $line.Trim()) }
    }
    if ($result.ExitCode -ne 0) {
        Add-Failure ('test attacker attach failed with exit=' + $result.ExitCode + ' (log: ' + $logPath + ')')
        return $null
    }
    Write-Host ('[PASS] test attacker attach exited 0 (pid=' + $procId + ')')
    return $logPath
}

# ---------------------------------------------------------------------------
# scenario context helpers
# ---------------------------------------------------------------------------

function New-NativeOptions([string]$Extra) {
    $segments = @()
    $segments += 'sampleprefixes=net.minecraft.world.entity.,maxPerClass=2,maxTotal=500'
    $segments += ('log=' + ($script:jvmtiLog -replace '\\', '/'))
    if ($Extra) { $segments += $Extra }
    return ($segments -join ',')
}

function New-JvmArgsHybrid([string]$NativeOptions, [string]$Extra) {
    # Production default: native anti-corruption + java hooks (hybrid). The java
    # agent (and therefore the method-layer watchdog) is part of this path.
    $lines = @()
    $lines += '-Dstar_sword.agent.channel=native'
    $lines += ('-Dstar_sword.native.lib=' + ($script:NativeLib -replace '\\', '/'))
    $lines += ('-Dstar_sword.native.options=' + $NativeOptions)
    if ($Extra) { $lines += $Extra }
    return ($lines -join "`n")
}

function Get-FirstIndex([string]$Text, [string]$Pattern) {
    if (-not $Text) { return -1 }
    $m = [regex]::Match($Text, $Pattern)
    if ($m.Success) { return $m.Index }
    return -1
}

# ---------------------------------------------------------------------------
# named -> runtime (SRG) method lookup
# ---------------------------------------------------------------------------

function Resolve-MappedMethodName([string]$ClassName, [string]$MethodName, [string]$Descriptor) {
    # The dedicated server runs SRG-named classes, so a transformer that looks
    # for "getHealth" finds nothing; the runtime name is m_XXXXX_. The mod's own
    # build mapping is the authoritative source, so the harness reads it instead
    # of hard-coding an m_ id.
    if (-not $script:mappingFile -or -not (Test-Path -LiteralPath $script:mappingFile)) {
        return ''
    }
    $internalName = $ClassName -replace '\.', '/'
    $inClass = $false
    $result = ''
    $reader = $null
    try {
        $reader = [System.IO.File]::OpenText($script:mappingFile)
        while ($null -ne ($line = $reader.ReadLine())) {
            if (-not $line.StartsWith("`t")) {
                $inClass = $false
                $parts = $line -split ' '
                if ($parts.Length -ge 2 -and $parts[0] -eq $internalName) {
                    $inClass = $true
                }
                continue
            }
            if (-not $inClass) { continue }
            $fields = $line.Trim() -split '\s+'
            if ($fields.Length -ge 3 -and $fields[0] -eq $MethodName -and $fields[1] -eq $Descriptor) {
                $result = $fields[2]
                break
            }
        }
    } catch {
        return ''
    } finally {
        if ($reader) { $reader.Dispose() }
    }
    return $result
}

# ---------------------------------------------------------------------------
# S1: attach timing (R-EOL-7)
# ---------------------------------------------------------------------------

function Invoke-ScenarioS1 {
    $name = 's1-attach-timing'
    Write-Step ($name + ' (R-EOL-7/38: first round after started / before any probe / <= 2 probes after repair.gate.open)')
    $nativeOptions = New-NativeOptions ''
    Start-ScenarioServer (New-JvmArgsHybrid $nativeOptions '') $name

    $deadline = (Get-Date).AddSeconds(90)
    $wait = Wait-AgentPattern 'watchdog round:' $deadline
    $text = Get-AgentText

    Assert-True 'agent log has "watchdog started"' ($text -match 'watchdog started') @(Get-MatchingLines $text 'watchdog started')
    Assert-True 'agent log has "watchdog round"' ($wait.Matched) @(Get-MatchingLines $text 'watchdog round:')

    $roundLines = @(Get-MatchingLines $text 'watchdog round:')
    $startedLines = @(Get-MatchingLines $text 'watchdog started')
    if ($roundLines.Count -eq 0 -or $startedLines.Count -eq 0) {
        Add-Report $name 'first-round sinceAttach' 'FAIL' 'missing agent log lines'
        return
    }

    $firstRound = $roundLines[0]
    $sinceAttach = Get-FieldLong $firstRound 'sinceAttach'
    if ($null -eq $sinceAttach) {
        Add-Report $name 'first-round sinceAttach' 'FAIL' 'no sinceAttach field on the first watchdog round'
        Add-Failure 'first watchdog round has no sinceAttach field (timing not verifiable)'
        return
    }
    Write-Host ('  first watchdog round: ' + $firstRound)
    Write-Host ('  first-round sinceAttach (context only): ' + $sinceAttach + 'ms')

    $probePeriod = Get-FieldLong $firstRound 'probeMs'
    if ($null -ne $probePeriod -and $probePeriod -gt 0) { $script:probePeriodMs = [int]$probePeriod }

    # ---- R-EOL-38: the loading gate owns the clock -------------------------
    # Since 閳额毑0L1 the first repair is intentionally deferred until the server
    # tick advances (tick=0 / unreadable => repair.deferred). A startup
    # -javaagent can attach 10-20s before the first tick, so "attach -> first
    # round" measures mod loading time, not repair latency. The criterion is:
    #   repair.gate.open -> first round <= 2 probe periods.
    $gateLines = @(Get-MatchingLines $text 'repair\.gate\.open')
    $gateOk = ($gateLines.Count -gt 0)
    Assert-True 'agent log has "repair.gate.open" (loading gate opened)' $gateOk @($gateLines)
    if (-not $gateOk) {
        Add-Report $name 'gate-open -> first round <= 2 probes' 'FAIL' 'no repair.gate.open line'
        return
    }
    $gateLine = $gateLines[0]
    $gateSinceAttach = Get-FieldLong $gateLine 'sinceAttach'
    $gateToRound = $sinceAttach - $gateSinceAttach
    $gateLimit = [Math]::Max(2 * [int]$script:probePeriodMs, 2000)
    $gateCond = ($null -ne $gateSinceAttach -and $gateToRound -ge 0 -and $gateToRound -le $gateLimit)
    Assert-True ('first watchdog round appears <= 2 probe periods after repair.gate.open (gate->round ' + $gateToRound + 'ms, limit ' + $gateLimit + 'ms)') $gateCond @($gateLine, $firstRound)
    Add-Report $name 'gate-open -> first round <= 2 probes' (Verdict ($gateCond)) ('gateSinceAttach=' + $gateSinceAttach + 'ms roundSinceAttach=' + $sinceAttach + 'ms delta=' + $gateToRound + 'ms limit=' + $gateLimit + 'ms')

    # No repair.deferred may appear after the gate opened: once tick advances,
    # the first repair must not be deferred again.
    $gateIdx = Get-FirstIndex $text 'repair\.gate\.open'
    $deferredAfter = $false
    if ($gateIdx -ge 0) {
        $nextDeferred = $text.IndexOf('repair.deferred', $gateIdx + 1)
        $deferredAfter = ($nextDeferred -ge 0 -and $nextDeferred -lt $text.IndexOf($firstRound))
    }
    Assert-True 'no repair.deferred between gate-open and the first round' (-not $deferredAfter)

    $startedIdx = Get-FirstIndex $text 'watchdog started'
    $roundIdx = Get-FirstIndex $text 'watchdog round:'
    $probeIdx = Get-FirstIndex $text 'watchdog probe:'
    $order1 = ($startedIdx -ge 0 -and $roundIdx -gt $startedIdx)
    Assert-True 'first watchdog round appears after "watchdog started"' $order1 @(('started at char ' + $startedIdx + ', first round at char ' + $roundIdx))
    $order2 = ($startedIdx -ge 0 -and $gateIdx -gt $startedIdx -and $roundIdx -gt $gateIdx)
    Assert-True 'gate opens after "watchdog started" and before the first round' $order2 @(('started=' + $startedIdx + ' gate=' + $gateIdx + ' round=' + $roundIdx))
    # Structural property preserved: the gate-open transition no longer prints a
    # "watchdog probe:" line (see StarSwordAgent), so the first round must still
    # precede any probe line.
    $order3 = ($probeIdx -lt 0 -or $probeIdx -gt $roundIdx)
    Assert-True 'first watchdog round appears before any "watchdog probe" line' $order3 @(('first watchdog probe at char ' + $probeIdx + ', first round at char ' + $roundIdx))
    Add-Report $name 'round after started / before any probe' (Verdict ($order1 -and $order2 -and $order3)) ('startedIdx=' + $startedIdx + ' gateIdx=' + $gateIdx + ' roundIdx=' + $roundIdx + ' probeIdx=' + $probeIdx)

    # Informational: the bootstrap round may log probe.notReady, which is not a
    # probe line (it is the first-round baseline notice). Keep it visible.
    $notReady = @(Get-MatchingLines $text 'probe\.notReady')
    if ($notReady.Count -gt 0) { Write-Host ('  note: bootstrap line present -> ' + $notReady[0]) }
}

# ---------------------------------------------------------------------------
# S2: idle 5 min (R-EOL-8 / R-EOL-11)
# ---------------------------------------------------------------------------

function Invoke-ScenarioS2 {
    $name = 's2-idle'
    Write-Step ($name + ' (R-EOL-8/11: ' + $IdleSeconds + 's with zero players)')
    Start-ScenarioServer (New-JvmArgsHybrid (New-NativeOptions '') '') $name

    # Zero players: verify through RCON, then just wait.
    $listResp = Invoke-Rcon 'list'
    Write-Host ('  RCON list: ' + (($listResp.Text -replace "\r?\n", ' ').Trim()))
    $noPlayers = ($listResp.Text -match 'There are 0 of a max of')
    Assert-True 'server runs with 0 players during the idle window' $noPlayers @($listResp.Text)

    $probePeriod = $script:probePeriodMs
    Write-Host ('  idling for ' + $IdleSeconds + 's (probe period ' + $probePeriod + 'ms) ...')
    $deadline = (Get-Date).AddSeconds($IdleSeconds)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Seconds 5
        if (-not (Test-ServerRunning)) {
            Add-Failure 'server died during the idle window'
            break
        }
    }

    $text = Get-AgentText
    $rounds = @(Get-MatchingLines $text 'watchdog round:')
    $tampers = @(Get-MatchingLines $text '\[tamper\]')
    # One tamper event writes two [tamper] lines (stalled + re-registered), so
    # count the events, not the lines.
    $tamperEvents = @(Get-MatchingLines $text '\[tamper\] hook counter stalled')
    $probes = @(Get-MatchingLines $text 'watchdog probe:')

    Write-Host ('  watchdog rounds=' + $rounds.Count + ' tamper events=' + $tamperEvents.Count + ' (' + $tampers.Count + ' [tamper] lines) probe transitions=' + $probes.Count)
    foreach ($line in $tamperEvents) { Write-Host ('    tamper: ' + $line) }

    $tamperOk = ($tamperEvents.Count -eq 0)
    Assert-True ('idle window produced 0 [tamper] events (measured ' + $tamperEvents.Count + ' events / ' + $tampers.Count + ' lines)') $tamperOk ([string[]]@($tamperEvents | Select-Object -First 3))
    Add-Report $name 'tamper count == 0' (Verdict ($tamperOk)) ('events=' + $tamperEvents.Count + ' lines=' + $tampers.Count)

    # Repair spacing: the watchdog re-applies at the (doubling) repair interval.
    $times = @()
    $intervals = @()
    foreach ($line in $rounds) {
        $t = Get-FieldLong $line 'sinceAttach'
        $ri = Get-FieldLong $line 'repairInterval'
        if ($null -ne $t) { $times += $t; $intervals += $ri }
    }
    $spacing = @()
    for ($i = 1; $i -lt $times.Count; $i++) { $spacing += ($times[$i] - $times[$i - 1]) }

    Write-Host ('  round sinceAttach   : ' + (($times | ForEach-Object { $_ }) -join ', '))
    Write-Host ('  round repairInterval: ' + (($intervals | ForEach-Object { $_ }) -join ', '))
    Write-Host ('  measured spacing(ms): ' + (($spacing | ForEach-Object { $_ }) -join ', '))

    # Deterministic spacing assertion (R-EOL-7/12 criterion fix, per 5B section S2):
    # the probe timer has an unknown phase inside each repair interval, so requiring
    # an exact alignment with 15s/30s/60s produced a periodic FAIL/PASS flip
    # (measured once as spacing[1]=5336ms while the same run was otherwise green).
    # Assert instead (a) adjacent spacings are monotonic non-decreasing and (b) each
    # spacing is at least 0.9x the interval that round scheduled for the next repair.
    # The scheduled interval is the logged repairInterval of the *starting* round:
    # the bootstrap round (index 0) does not double, later rounds double (15,30,60,120).
    $spacingOk = $true
    $spacingDetail = @()
    if ($spacing.Count -lt 3) {
        $spacingOk = $false
        $spacingDetail += ('only ' + $spacing.Count + ' spacing(s), need at least 3')
    }
    for ($i = 0; $i -lt $spacing.Count; $i++) {
        $ri = $null
        if ($i -lt $intervals.Count) { $ri = $intervals[$i] }
        if ($null -eq $ri) {
            $spacingOk = $false
            $spacingDetail += ('missing repairInterval[' + $i + ']')
            continue
        }
        if ($i -eq 0) {
            $expectedMs = [long]$ri * 1000
        } else {
            $expectedMs = [Math]::Min([long]$ri * 2000, 120000)
        }
        $minMs = [long]($expectedMs * 0.9)
        $ok = ($spacing[$i] -ge $minMs)
        if (-not $ok) { $spacingOk = $false }
        $spacingDetail += ('spacing[' + $i + ']=' + $spacing[$i] + 'ms expected>=' + $minMs + 'ms (0.9*' + $expectedMs + ')')
    }
    for ($i = 1; $i -lt $spacing.Count; $i++) {
        # Non-decreasing *within sampling jitter*. At the 120s cap the scheduled
        # interval is constant, so two consecutive spacings can differ by a few
        # tens of ms purely from probe phase (measured 120767 vs 120755ms). Allow
        # max(2s, 2%) but still catch a real regression (e.g. 120s -> 60s).
        $tol = [Math]::Max(2000, [long]($spacing[$i - 1] * 0.02))
        if ($spacing[$i] -lt ($spacing[$i - 1] - $tol)) {
            $spacingOk = $false
            $spacingDetail += ('spacing[' + $i + ']=' + $spacing[$i] + ' < spacing[' + ($i - 1) + ']=' + $spacing[$i - 1] + ' - jitter ' + $tol + 'ms (not monotonic)')
        }
    }
    Assert-True 'repair spacing is monotonic (within 2%/2s jitter) and each >= 0.9x the scheduled interval' $spacingOk $spacingDetail
    Add-Report $name 'repair spacing monotonic / >=0.9x scheduled' (Verdict ($spacingOk)) ($spacingDetail -join '; ')

    # The logged interval is the one the round *used*: round 1 is the bootstrap
    # round (always 15s, and the bootstrap does not consume a backoff step), so
    # the three repair rounds log 15, 30 and 60 at indices 1..3. This is about the
    # backoff sequence (deterministic), not about aligning observed spacing to it.
    $loggedSeq = @()
    if ($intervals.Count -ge 4) {
        $loggedSeq = @($intervals[1], $intervals[2], $intervals[3])
    }
    $loggedOk = ($loggedSeq.Count -eq 3 -and $loggedSeq[0] -eq 15 -and $loggedSeq[1] -eq 30 -and $loggedSeq[2] -eq 60)
    Assert-True 'repairInterval logged as 15s,30s,60s on the first three repairs' $loggedOk @(('logged: ' + (($intervals | ForEach-Object { $_ }) -join ',') + ' (repairs: ' + (($loggedSeq | ForEach-Object { $_ }) -join ',') + ')'))
    Add-Report $name 'logged repairInterval 15/30/60' (Verdict ($loggedOk)) ('logged=' + (($intervals | ForEach-Object { $_ }) -join ','))

    # tick rises / hook does not / no tamper judged.
    $prevTick = $null
    $prevHook = $null
    $tickRose = $false
    $hookFlat = $false
    $tickRegressions = 0
    foreach ($line in $rounds) {
        $hook = Get-FieldLong $line 'hookCalls'
        $tick = Get-FieldLong $line 'tickCalls'
        if ($null -eq $tick -or $null -eq $hook) { continue }
        if ($null -ne $prevTick) {
            if ($tick -gt $prevTick) { $tickRose = $true }
            if ($tick -lt $prevTick) { $tickRegressions++ }
            if ($tick -gt $prevTick -and $hook -eq $prevHook) { $hookFlat = $true }
        }
        $prevTick = $tick
        $prevHook = $hook
    }
    Assert-True 'server tick counter keeps rising across watchdog rounds' ($tickRose -and $tickRegressions -eq 0) @(('tickRegressions=' + $tickRegressions))
    Assert-True 'hook counter stays flat while ticks rise (no tamper judged)' $hookFlat
    Add-Report $name 'tick rises / hook flat' (Verdict ($tickRose -and $hookFlat)) ('tickRose=' + $tickRose + ' hookFlat=' + $hookFlat)
}

# ---------------------------------------------------------------------------
# S3: single overwrite (R-EOL-8 detection latency)
# ---------------------------------------------------------------------------

function Invoke-ScenarioS3 {
    $name = 's3-single-overwrite'
    Write-Step ($name + ' (R-EOL-8: single overwrite must be detected within 2*activeProbe+1500ms)')
    Start-ScenarioServer (New-JvmArgsHybrid (New-NativeOptions '') '') $name

    # Detection window follows the *active* probe period, read from the agent's
    # "watchdog started" line (adaptive probe: 500ms while demand is live).
    # Rationale (5B section S3): threshold = 2*activeProbe + 1500ms covers the
    # DEFAULT_STALL_THRESHOLD (2 probes) + one probe of phase uncertainty +
    # scheduling/repair-line overhead. Hard-coding 2*1500ms assumed the slow
    # period and ignored that demand makes the probe faster.
    $activeProbe = 500
    $startedLines = @(Get-MatchingLines (Get-AgentText) 'watchdog started')
    if ($startedLines.Count -gt 0) {
        $parsedActive = Get-FieldLong $startedLines[0] 'probeActive'
        if ($null -ne $parsedActive -and $parsedActive -gt 0) { $activeProbe = [int]$parsedActive }
    }
    Write-Host ('  active probe period = ' + $activeProbe + 'ms')

    $script:activityLoops = 0
    Send-Activity
    $base = Read-HookCalls
    if ($null -eq $base) { $base = 0 }
    Write-Host ('  hookCalls baseline = ' + $base)
    $advanced = Wait-HookAdvance $base 3 30
    $activityOk = ($advanced -ge ($base + 3))
    Assert-True 'RCON activity makes the injected hook counter advance' $activityOk @(('hookCalls ' + $base + ' -> ' + $advanced))
    if (-not $activityOk) {
        Add-Report $name 'activity moves hookCalls' 'FAIL' ('hookCalls stuck at ' + $advanced)
        Add-Failure 'test activity did not move hookCalls; overwrite detection cannot be attributed'
        return
    }
    $beforeTamper = @(Get-MatchingLines (Get-AgentText) '\[tamper\]').Count
    Write-Host ('  tamper lines before the attack = ' + $beforeTamper)

    $runtimeIntercept = Resolve-MappedMethodName $AttackerTarget $AttackerIntercept $AttackerDescriptor
    if (-not $runtimeIntercept) {
        $runtimeIntercept = $AttackerIntercept
        Write-Host ('  WARN: could not resolve the runtime name of ' + $AttackerIntercept + $AttackerDescriptor + ' from ' + $script:mappingFile + '; using the named form')
    } else {
        Write-Host ('  runtime method name: ' + $AttackerIntercept + $AttackerDescriptor + ' -> ' + $runtimeIntercept)
    }
    $optionString = ('target=' + $AttackerTarget + ',intercept=' + $runtimeIntercept + ',descriptor=' + $AttackerDescriptor + ',value=1.0,reapplySeconds=0')
    $attachStarted = Get-Date
    $logPath = Start-Attacker $optionString 's3'
    if (-not $logPath) { Add-Report $name 'tamper detection latency' 'FAIL' 'attacker attach failed'; return }
    # Latency is measured from the moment the overwrite is fully installed (the
    # attach helper has returned), not from the JVM startup of the helper.
    $attachAt = Get-Date
    Write-Host ('  attacker attach took ' + [int](((Get-Date) - $attachStarted).TotalMilliseconds) + 'ms')

    # Keep the activity flowing while waiting: the hook counter now stalls
    # *because* the guard is gone, not because the server is idle.
    $deadline = (Get-Date).AddSeconds(30)
    $tamperLine = $null
    $latency = -1
    while ((Get-Date) -lt $deadline) {
        Send-Activity
        $text = Get-AgentText
        $tamperHits = @(Get-MatchingLines $text '\[tamper\] .*reason=INJECTION_OVERWRITTEN')
        if ($tamperHits.Count -gt $beforeTamper) {
            $tamperLine = $tamperHits[$tamperHits.Count - 1]
            $latency = [int](((Get-Date) - $attachAt).TotalMilliseconds)
            break
        }
        Start-Sleep -Milliseconds $PollMs
    }

    $window = 2 * $activeProbe + 1500
    if ($tamperLine) {
        Write-Host ('  first [tamper]: ' + $tamperLine)
        $latOk = ($latency -le $window)
        Assert-True ('[tamper] reason=INJECTION_OVERWRITTEN within 2*activeProbe+1500ms (' + $window + 'ms, measured ' + $latency + 'ms)') $latOk @($tamperLine)
        Add-Report $name 'tamper within 2*activeProbe+1500ms' (Verdict ($latOk)) ('measured=' + $latency + 'ms window=' + $window + 'ms activeProbe=' + $activeProbe + 'ms')
        Assert-True 'tamper reason is INJECTION_OVERWRITTEN' ($tamperLine -match 'reason=INJECTION_OVERWRITTEN') @($tamperLine)
        Add-Report $name 'reason=INJECTION_OVERWRITTEN' (Verdict ($tamperLine -match 'reason=INJECTION_OVERWRITTEN')) $tamperLine
    } else {
        Add-Failure '[tamper] reason=INJECTION_OVERWRITTEN did not appear within 30s of the overwrite'
        Add-Report $name 'tamper within 2*activeProbe+1500ms' 'FAIL' 'no tamper line within 30s'
        Write-Host '  agent log tail:'
        foreach ($line in (Get-TailLines $script:agentLog 12)) { if ($line.Trim()) { Write-Host ('    ' + $line.Trim()) } }
    }

    # Next repair round: applied>0 and hookCalls resumed.
    $repairDeadline = (Get-Date).AddSeconds(45)
    $repaired = $null
    $tamperHook = $null
    if ($tamperLine) { $tamperHook = Get-FieldLong $tamperLine 'hookCalls' }
    while ((Get-Date) -lt $repairDeadline) {
        Send-Activity
        $rounds = @(Get-MatchingLines (Get-AgentText) 'watchdog round:.*\(tamper\)|watchdog round:')
        if ($rounds.Count -gt 0) {
            $last = $rounds[$rounds.Count - 1]
            $applied = Get-FieldLong $last 'applied'
            if ($null -ne $applied -and $applied -gt 0) {
                # A tamper repair is followed by hook advancement again.
                $repaired = $last
                break
            }
        }
        Start-Sleep -Milliseconds $PollMs
    }
    if ($repaired) {
        Write-Host ('  post-repair round: ' + $repaired)
        $appliedOk = ((Get-FieldLong $repaired 'applied') -gt 0)
        Assert-True 'next watchdog round after the tamper re-applied (applied>0)' $appliedOk @($repaired)
        Add-Report $name 'post-repair round applied>0' (Verdict ($appliedOk)) $repaired
        $hookAfter = Wait-HookAdvance ([long](Get-FieldLong $repaired 'hookCalls')) 2 30 -KeepActivity
        $hookOk = ($hookAfter -gt (Get-FieldLong $repaired 'hookCalls'))
        Stop-Activity
        Assert-True 'hookCalls resumes growing after the repair' $hookOk @(('hookCalls after round=' + (Get-FieldLong $repaired 'hookCalls') + ' -> ' + $hookAfter))
        Add-Report $name 'hookCalls resumes after repair' (Verdict ($hookOk)) ('after=' + $hookAfter)
    } else {
        Add-Failure 'no watchdog round with applied>0 appeared within 45s after the tamper'
        Add-Report $name 'post-repair round applied>0' 'FAIL' 'no repair round observed'
    }

    $status = Wait-RconCommand 'starsword agent status' ((Get-Date).AddSeconds(20))
    $statePattern = '\u65b9\u6cd5\u5c42\u9632\u5fa1\u72b6\u6001:\s*ACTIVE'
    $activeOk = ($status.Text -match $statePattern)
    Assert-True 'RCON reports the channel state back at ACTIVE' $activeOk @(Get-MatchingLines $status.Text '\u65b9\u6cd5\u5c42\u9632\u5fa1\u72b6\u6001')
    Add-Report $name 'RCON state ACTIVE' (Verdict ($activeOk)) (($status.Text -split "\r?\n" | Select-String 'ACTIVE' | Select-Object -First 1) -join ' ')
}

# ---------------------------------------------------------------------------
# S4: sustained overwrite (R-EOL-12)
# ---------------------------------------------------------------------------

function Invoke-ScenarioS4 {
    $name = 's4-sustained-overwrite'
    Write-Step ($name + ' (R-EOL-12: attacker re-applies every 5s for ' + $SustainedSeconds + 's)')
    Start-ScenarioServer (New-JvmArgsHybrid (New-NativeOptions '') '') $name

    $script:activityLoops = 0
    Send-Activity
    $base = Read-HookCalls
    if ($null -eq $base) { $base = 0 }
    $advanced = Wait-HookAdvance $base 3 30
    if ($advanced -lt ($base + 3)) {
        Add-Failure 'test activity did not move hookCalls; sustained-overwrite detection cannot be attributed'
        Add-Report $name 'activity moves hookCalls' 'FAIL' ('hookCalls stuck at ' + $advanced)
        return
    }

    $runtimeIntercept = Resolve-MappedMethodName $AttackerTarget $AttackerIntercept $AttackerDescriptor
    if (-not $runtimeIntercept) {
        $runtimeIntercept = $AttackerIntercept
        Write-Host ('  WARN: could not resolve the runtime name of ' + $AttackerIntercept + $AttackerDescriptor + ' from ' + $script:mappingFile + '; using the named form')
    } else {
        Write-Host ('  runtime method name: ' + $AttackerIntercept + $AttackerDescriptor + ' -> ' + $runtimeIntercept)
    }
    $optionString = ('target=' + $AttackerTarget + ',intercept=' + $runtimeIntercept + ',descriptor=' + $AttackerDescriptor + ',value=1.0,reapplySeconds=5')
    $logPath = Start-Attacker $optionString 's4'
    if (-not $logPath) { Add-Report $name 'tamper count >= 2' 'FAIL' 'attacker attach failed'; return }

    $deadline = (Get-Date).AddSeconds($SustainedSeconds)
    while ((Get-Date) -lt $deadline) {
        Send-Activity
        if (-not (Test-ServerRunning)) { Add-Failure 'server died during the sustained window'; break }
        Start-Sleep -Milliseconds $ActivityIntervalMs
    }

    $text = Get-AgentText
    Stop-Activity
    $tampers = @(Get-MatchingLines $text '\[tamper\] hook counter stalled')
    $repairRounds = @(Get-MatchingLines $text 'watchdog round:')
    Write-Host ('  tamper lines=' + $tampers.Count + ' rounds=' + $repairRounds.Count)
    foreach ($line in $tampers) { Write-Host ('    ' + $line) }

    $countOk = ($tampers.Count -ge 2)
    Assert-True ('[tamper] appeared at least twice (measured ' + $tampers.Count + ')') $countOk ([string[]]@($tampers | Select-Object -First 4))
    Add-Report $name 'tamper count >= 2' (Verdict ($countOk)) ('measured=' + $tampers.Count)

    $tamperTimes = @()
    foreach ($line in $tampers) {
        $t = Get-FieldLong $line 'sinceAttach'
        if ($null -ne $t) { $tamperTimes += $t }
    }
    $gaps = @()
    for ($i = 1; $i -lt $tamperTimes.Count; $i++) { $gaps += ($tamperTimes[$i] - $tamperTimes[$i - 1]) }
    Write-Host ('  tamper sinceAttach: ' + (($tamperTimes | ForEach-Object { $_ }) -join ', '))
    Write-Host ('  tamper gaps(ms)   : ' + (($gaps | ForEach-Object { $_ }) -join ', '))

    $increasing = $true
    $gapVerdict = 'PASS'
    if ($gaps.Count -lt 2) {
        # With only two tampers there is exactly one gap: "growing spacing"
        # cannot be observed, so this is reported as untested, never as PASS.
        $gapVerdict = 'UNTESTED'
        $increasing = $null
    } else {
        for ($i = 1; $i -lt $gaps.Count; $i++) {
            if ($gaps[$i] -le $gaps[$i - 1]) { $increasing = $false }
        }
        if (-not $increasing) { $gapVerdict = 'FAIL' }
    }
    if ($gapVerdict -eq 'UNTESTED') {
        Write-Host ('[UNMEASURED] adjacent tamper intervals: only ' + $tamperTimes.Count + ' tamper event(s) in ' + $SustainedSeconds + 's; growing spacing needs at least 3')
    } else {
        Assert-True 'adjacent tamper intervals grow (15s -> 30s -> 60s order)' ($gapVerdict -eq 'PASS') @(('gaps=' + (($gaps | ForEach-Object { $_ }) -join ',')))
    }
    Add-Report $name 'tamper gaps increasing' $gapVerdict ('gaps=' + (($gaps | ForEach-Object { $_ }) -join ',') + ' tamperEvents=' + $tamperTimes.Count)

    # "No probe-level hot loop": anything under 2s between two repairs is a fail.
    $repairTimes = @()
    foreach ($line in $repairRounds) {
        $t = Get-FieldLong $line 'sinceAttach'
        if ($null -ne $t) { $repairTimes += $t }
    }
    $hot = @()
    for ($i = 1; $i -lt $repairTimes.Count; $i++) {
        $delta = $repairTimes[$i] - $repairTimes[$i - 1]
        if ($delta -lt 2000) { $hot += $delta }
    }
    $noHotLoop = ($hot.Count -eq 0)
    Assert-True 'no probe-level hot loop (no two repairs closer than 2s)' $noHotLoop @(('deltas<2s: ' + (($hot | ForEach-Object { $_ }) -join ',')))
    Add-Report $name 'no repair hot loop (<2s)' (Verdict ($noHotLoop)) ('violations=' + $hot.Count)
}

# ---------------------------------------------------------------------------
# S5: CLASS_SHELLED + R-EOL-9
# ---------------------------------------------------------------------------

function Invoke-ScenarioS5 {
    $name = 's5-shelled'
    Write-Step ($name + ' (CLASS_SHELLED + invariant.drift sword.keymethod.body)')

    $invariants = Prepare-InvariantsCopy -Suffix 's5'
    $nativeOptions = New-NativeOptions ('invariants=' + ($invariants -replace '\\', '/'))
    Start-ScenarioServer (New-JvmArgsHybrid $nativeOptions '') $name

    # A headless player is mandatory here: AgentStatus.tick() runs on the
    # per-player server tick, so with zero players the CLASS_SHELLED sampler
    # never executes.
    $botOk = Start-Bot
    if (-not $botOk) {
        Add-Report $name 'headless player online' 'FAIL' 'protocol bot did not reach PLAY'
        Add-Failure 'no headless player; CLASS_SHELLED sampling needs a per-player server tick'
        return
    }

    $baselineDeadline = (Get-Date).AddSeconds(90)
    $baselinePattern = '\u901a\u9053\u5065\u5eb7\u57fa\u7ebf: keyMethodBody='
    $modLog = Get-NewestModLog
    if (-not $modLog) {
        Add-Failure 'mod log not found; cannot verify the keyMethodBody baseline'
        Add-Report $name 'keyMethodBody baseline' 'FAIL' 'mod log missing'
        return
    }
    $baselineWait = Wait-FilePattern $modLog.FullName $baselinePattern $baselineDeadline
    $baselineLine = ''
    if ($baselineWait.Matched) { $baselineLine = @(Get-MatchingLines (Get-ModLogText) $baselinePattern)[0] }
    Assert-True 'mod sampled the keyMethodBody baseline before the attack' $baselineWait.Matched @($baselineLine)
    if (-not $baselineWait.Matched) {
        Add-Report $name 'keyMethodBody baseline' 'FAIL' 'baseline line not found'
        return
    }

    $stopMarker = Join-Path $script:workDir 'attacker-s5.stop'
    if (Test-Path -LiteralPath $stopMarker) { Remove-Item -LiteralPath $stopMarker -Force }
    $optionString = ('target=' + $ShellTarget + ',intercept=' + $ShellMethod + ',descriptor=' + $ShellDescriptor + ',mode=replaceString,value=' + $ShellValue + ',reapplySeconds=0,stopFile=' + ($stopMarker -replace '\\', '/'))
    $logPath = Start-Attacker $optionString 's5'
    if (-not $logPath) { Add-Report $name 'invariant.drift' 'FAIL' 'attacker attach failed'; return }

    $driftDeadline = (Get-Date).AddSeconds(60)
    $driftPattern = 'event=invariant\.drift .*name=sword\.keymethod\.body'
    $drift = Wait-FilePattern $script:jvmtiLog $driftPattern $driftDeadline
    $driftLine = ''
    if ($drift.Matched) { $driftLine = @(Get-MatchingLines (Get-NativeText) $driftPattern)[0] }
    Assert-True 'native log reports invariant.drift name=sword.keymethod.body' $drift.Matched @($driftLine)
    Add-Report $name 'invariant.drift keymethod.body' (Verdict ($drift.Matched)) $driftLine
    if ($drift.Matched) {
        Assert-True 'the drift actual value is the shelved value' ($driftLine -match [regex]::Escape($ShellValue)) @($driftLine)
    }

    $rconDeadline = (Get-Date).AddSeconds(60)
    $shelledPattern = '\u5931\u8d25\u539f\u56e0:\s*CLASS_SHELLED'
    $shelledLine = ''
    $shelledOk = $false
    while ((Get-Date) -lt $rconDeadline) {
        $status = Invoke-Rcon 'starsword agent status'
        $hit = Get-MatchingLines $status.Text $shelledPattern
        if ($hit.Count -gt 0) { $shelledOk = $true; $shelledLine = $hit[0]; break }
        Start-Sleep -Seconds 1
    }
    Assert-True 'RCON reports failure reason CLASS_SHELLED' $shelledOk @($shelledLine)
    Add-Report $name 'RCON fail reason CLASS_SHELLED' (Verdict ($shelledOk)) $shelledLine

    # The attacker removes itself on request (marker file) and retransforms the
    # class, so the fact method must come back and the reason must clear.
    New-Item -ItemType File -Path $stopMarker -Force | Out-Null
    Write-Host ('  stop marker written: ' + $stopMarker)
    $removed = Wait-FilePattern $script:outLog 'transformer removed' ((Get-Date).AddSeconds(90))
    Assert-True 'test attacker removed its transformer' $removed.Matched @(Get-MatchingLines $removed.Text 'transformer removed')
    if ($removed.Matched) {
        $clearDeadline = (Get-Date).AddSeconds(90)
        $cleared = $false
        $noneLine = ''
        while ((Get-Date) -lt $clearDeadline) {
            $status = Invoke-Rcon 'starsword agent status'
            if ($status.Text -and -not ($status.Text -match '\u5931\u8d25\u539f\u56e0:')) { $cleared = $true; break }
            $noneHit = Get-MatchingLines $status.Text '\u5931\u8d25\u539f\u56e0:\s*NONE'
            if ($noneHit.Count -gt 0) { $cleared = $true; $noneLine = $noneHit[0]; break }
            Start-Sleep -Seconds 1
        }
        Assert-True 'failure reason returns to NONE after the attacker left' $cleared @($noneLine)
        Add-Report $name 'failure reason NONE after removal' (Verdict ($cleared)) ''
        $recovered = @(Get-MatchingLines (Get-NativeText) 'event=invariant\.recovered .*name=sword\.keymethod\.body')
        Write-Host ('  native invariant.recovered lines: ' + $recovered.Count)
        if ($recovered.Count -gt 0) { Write-Host ('    ' + $recovered[0]) }
    }
}

# ---------------------------------------------------------------------------
# S6: invariants baseline (R-EOL-9/13)
# ---------------------------------------------------------------------------

function Prepare-InvariantsCopy([string]$Suffix) {
    if (-not (Test-Path -LiteralPath $script:configDir)) {
        New-Item -ItemType Directory -Force -Path $script:configDir | Out-Null
    }
    $target = Join-Path $script:configDir ('invariants-verify-' + $Suffix + '.tsv')
    Copy-Item -LiteralPath $script:invariantsSource -Destination $target -Force
    return $target
}

function Update-InvariantsExpected([string]$Path, [string]$RowName, [string]$Value) {
    $lines = @(Get-Content -LiteralPath $Path -Encoding UTF8)
    $out = @()
    $changed = $false
    foreach ($line in $lines) {
        if ($line -match ('^' + [regex]::Escape($RowName) + "`t")) {
            $parts = $line -split "`t"
            if ($parts.Length -ge 4) {
                $parts[3] = $Value
                $line = ($parts -join "`t")
                $changed = $true
            }
        }
        $out += $line
    }
    # The native parser rejects a BOM ("badFile"), so write UTF-8 without one.
    $encoding = New-Object System.Text.UTF8Encoding($false)
    [System.IO.File]::WriteAllLines($Path, [string[]]$out, $encoding)
    return $changed
}

function Invoke-ScenarioS6 {
    $name = 's6-invariants-baseline'
    Write-Step ($name + ' (R-EOL-9/13: entries=3, stable drift=0, applied baseline recorded)')

    # Phase A: measure the environment's applied baseline with the untouched
    # sample (expected=24 is the client value, so a dedicated server is expected
    # to drift once -- that drift line is the measurement).
    $measure = Prepare-InvariantsCopy -Suffix 's6-measure'
    $nativeOptionsA = New-NativeOptions ('invariants=' + ($measure -replace '\\', '/'))
    Start-ScenarioServer (New-JvmArgsHybrid $nativeOptionsA '') ($name + '-a')
    # A headless player is required for the same reason as in S5: InvariantFacts
    # is only loaded when AgentStatus.tick() samples it. With zero players every
    # row reports invariant.error reason=notFound and "drift=0" would be empty
    # data, not a passing check.
    if (-not (Start-Bot)) {
        Add-Failure 'phase A: no headless player, so the invariant rows would never evaluate'
        Add-Report $name 'invariant rows evaluate' 'FAIL' 'bot did not join'
        return
    }
    Write-Host ('  measuring for ' + $MeasureSeconds + 's ...')
    Start-Sleep -Seconds $MeasureSeconds
    Complete-ScenarioServer ($name + '-a')
    $nativeTextA = Get-NativeText
    $configLineA = @(Get-MatchingLines $nativeTextA 'event=invariant\.config')
    Assert-True 'phase A: native log has invariant.config' ($configLineA.Count -gt 0) ([string[]]@($configLineA | Select-Object -First 1))
    $entries = $null
    if ($configLineA.Count -gt 0) { $entries = Get-FieldLong $configLineA[0] 'entries' }
    Assert-True 'phase A: invariant.config entries=3' ($entries -eq 3) @(('entries=' + $entries))
    Add-Report $name 'invariant.config entries=3' (Verdict ($entries -eq 3)) ('entries=' + $entries)

    $tickLinesA = @(Get-MatchingLines $nativeTextA 'event=invariant\.tick')
    $okRows = $null
    $errRows = $null
    if ($tickLinesA.Count -gt 0) {
        $lastA = $tickLinesA[$tickLinesA.Count - 1]
        $okRows = Get-FieldLong $lastA 'ok'
        $errRows = Get-FieldLong $lastA 'error'
    }
    # Phase A deliberately uses the untouched sample (expected applied=24, the
    # client value), so one drift is the *measurement*, not a failure; what must
    # hold is that every row really evaluated (error=0).
    $rowsEvaluated = ($errRows -eq 0)
    Assert-True 'phase A: all invariant rows evaluated (invariant.tick error=0)' $rowsEvaluated @([string[]]@($tickLinesA | Select-Object -Last 1))
    Add-Report $name 'invariant rows evaluate (error=0)' (Verdict ($rowsEvaluated)) ('ok=' + $okRows + ' error=' + $errRows)

    $driftLines = @(Get-MatchingLines $nativeTextA 'event=invariant\.drift')
    $appliedBaseline = $null
    $declaredBaseline = $null
    foreach ($line in $driftLines) {
        if ($line -match 'name=sword\.injections\.applied') {
            $m = [regex]::Match($line, 'actual=string:(-?\d+)')
            if ($m.Success) { $appliedBaseline = [int]$m.Groups[1].Value }
        }
        if ($line -match 'name=sword\.injections\.declared') {
            $m = [regex]::Match($line, 'actual=string:(-?\d+)')
            if ($m.Success) { $declaredBaseline = [int]$m.Groups[1].Value }
        }
    }
    if ($null -eq $appliedBaseline) {
        # No drift means the sample expected value already equals the baseline.
        if ($rowsEvaluated) {
            $expr = @(Get-Content -LiteralPath $measure -Encoding UTF8 | Where-Object { $_ -match '^sword\.injections\.applied' })
            if ($expr.Count -gt 0) {
                $parts = $expr[0] -split "`t"
                if ($parts.Length -ge 4 -and $parts[3] -match '^(\d+)$') { $appliedBaseline = [int]$Matches[1] }
            }
        }
    }
    $script:lastAppliedBaseline = $appliedBaseline
    Write-Host ('  applied baseline measured = ' + $appliedBaseline)
    foreach ($line in $driftLines) { Write-Host ('    ' + $line) }
    Add-Report $name 'applied baseline recorded' (Verdict ($null -ne $appliedBaseline)) ('applied=' + $appliedBaseline + ' declared=' + $declaredBaseline)

    # Phase B: an environment-adjusted copy (expected = the measured baseline).
    # This is exactly what the sample's own header instructs; the number is
    # measured, never hard-coded to 24 or 22.
    if ($null -eq $appliedBaseline) {
        Add-Failure 'could not determine the applied baseline; phase B stability run skipped'
        Add-Report $name 'stable drift=0' 'FAIL' 'baseline unknown'
        return
    }
    $stable = Prepare-InvariantsCopy -Suffix 's6-stable'
    [void](Update-InvariantsExpected $stable 'sword.injections.applied' ([string]$appliedBaseline))
    if ($null -ne $declaredBaseline) {
        [void](Update-InvariantsExpected $stable 'sword.injections.declared' ([string]$declaredBaseline))
    }
    Write-Host '  adjusted invariants file for the dedicated-server baseline:'
    foreach ($line in (Get-Content -LiteralPath $stable -Encoding UTF8 | Where-Object { $_ -match '^sword\.' })) {
        Write-Host ('    ' + $line)
    }

    $nativeOptionsB = New-NativeOptions ('invariants=' + ($stable -replace '\\', '/'))
    Start-ScenarioServer (New-JvmArgsHybrid $nativeOptionsB '') ($name + '-b')
    if (-not (Start-Bot)) {
        Add-Failure 'phase B: no headless player, so the invariant rows would never evaluate'
        Add-Report $name 'stable drift=0' 'FAIL' 'bot did not join'
        return
    }
    Write-Host ('  stability window ' + $BaselineSeconds + 's ...')
    $deadline = (Get-Date).AddSeconds($BaselineSeconds)
    while ((Get-Date) -lt $deadline) {
        Start-Sleep -Seconds 5
        if (-not (Test-ServerRunning)) { Add-Failure 'server died during the stability window'; break }
    }

    $nativeTextB = Get-NativeText
    Complete-ScenarioServer ($name + '-b')
    $textFinal = Get-NativeText
    if ($textFinal) { $nativeTextB = $textFinal }

    $configLine = @(Get-MatchingLines $nativeTextB 'event=invariant\.config')
    $entriesB = $null
    if ($configLine.Count -gt 0) { $entriesB = Get-FieldLong $configLine[0] 'entries' }
    Assert-True 'phase B: invariant.config entries=3' ($entriesB -eq 3) @(('entries=' + $entriesB))
    Add-Report $name 'phase B entries=3' (Verdict ($entriesB -eq 3)) ('entries=' + $entriesB)

    $driftB = @(Get-MatchingLines $nativeTextB 'event=invariant\.drift')

    $tickLines = @(Get-MatchingLines $nativeTextB 'event=invariant\.tick')
    $tickOk = $false
    $tickEvaluated = $false
    $lastTick = $null
    if ($tickLines.Count -gt 0) {
        $lastTick = $tickLines[$tickLines.Count - 1]
        $drift = Get-FieldLong $lastTick 'drift'
        $okB = Get-FieldLong $lastTick 'ok'
        $errB = Get-FieldLong $lastTick 'error'
        # drift=0 only means something when the rows were actually evaluated.
        $tickEvaluated = ($errB -eq 0 -and $okB -eq 3)
        $tickOk = ($drift -eq 0 -and $tickEvaluated)
    }

    $noDrift = ($driftB.Count -eq 0)
    if ($noDrift -and $tickEvaluated) {
        Assert-True 'phase B: no invariant.drift over the whole window' $true @()
        Add-Report $name 'stable drift=0' 'PASS' ('drift events=0, rows ok=3')
    } elseif (-not $tickEvaluated) {
        Write-Host ('[UNMEASURED] phase B rows did not evaluate: ' + $lastTick)
        Add-Report $name 'stable drift=0' 'UNTESTED' ('drift events=' + $driftB.Count + ', rows not evaluated')
    } else {
        Assert-True 'phase B: no invariant.drift over the whole window' $false ([string[]]@($driftB | Select-Object -First 3))
        Add-Report $name 'stable drift=0' 'FAIL' ('drift events=' + $driftB.Count)
    }
    if ($tickLines.Count -eq 0) {
        Add-Failure 'phase B: no invariant.tick line at all'
        Add-Report $name 'invariant.tick drift=0' 'FAIL' 'no tick line'
    } elseif (-not $tickEvaluated) {
        Write-Host ('[UNMEASURED] phase B rows did not evaluate: ' + $lastTick)
        Add-Report $name 'invariant.tick drift=0' 'UNTESTED' ('rows not evaluated: ' + $lastTick)
    } else {
        Assert-True 'phase B: invariant.tick reports drift=0 with all 3 rows ok' $tickOk @([string[]]@($lastTick))
        Add-Report $name 'invariant.tick drift=0 (ok=3)' (Verdict ($tickOk)) ([string]$lastTick)
    }

    $doneLines = @(Get-MatchingLines $nativeTextB 'event=invariant\.done')
    if ($doneLines.Count -gt 0) {
        $rounds = Get-FieldLong $doneLines[0] 'rounds'
        $drifts = Get-FieldLong $doneLines[0] 'drifts'
        $doneOk = ($drifts -eq 0)
        Assert-True 'phase B: shutdown summary invariant.done drifts=0' $doneOk @($doneLines[0])
        Add-Report $name 'invariant.done drifts=0' (Verdict ($doneOk)) ('rounds=' + $rounds + ' drifts=' + $drifts)
        if ($null -ne $rounds) { Write-Host ('  invariant rounds completed = ' + $rounds) }
    } else {
        Write-Host '  note: no invariant.done line (Agent_OnUnload is not emitted on a stop command); rounds are covered by invariant.tick'
        Add-Report $name 'invariant.done drifts=0' 'UNTESTED' 'no invariant.done event on shutdown'
    }
    Write-Host ('  applied baseline (recorded, not asserted as 24): ' + $appliedBaseline)
}

# ---------------------------------------------------------------------------
# S7: compatibility
# ---------------------------------------------------------------------------

function Invoke-ScenarioS7 {
    $name = 's7-compatibility'
    Write-Step ($name + ' (all third-party mods still load; clean shutdown; no hs_err)')

    $mods = @(Get-ChildItem -LiteralPath $script:modsDir -Filter '*.jar' -File -ErrorAction SilentlyContinue)
    $countOk = ($mods.Count -eq $ExpectedModJarCount)
    Assert-True ('mods\ contains exactly ' + $ExpectedModJarCount + ' jars (measured ' + $mods.Count + ')') $countOk @(($mods | ForEach-Object { $_.Name }) -join ', ')
    Add-Report $name ('mod jar count == ' + $ExpectedModJarCount) (Verdict ($countOk)) ('measured=' + $mods.Count)

    if ($script:thirdPartyHashes.Count -gt 0) {
        $changed = @()
        foreach ($entry in $script:thirdPartyHashes.GetEnumerator()) {
            $path = Join-Path $script:modsDir $entry.Key
            if (-not (Test-Path -LiteralPath $path)) { $changed += ($entry.Key + ' (missing)'); continue }
            $hash = (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash
            if ($hash -ne $entry.Value) { $changed += ($entry.Key + ' (sha256 changed)') }
        }
        $unchangedOk = ($changed.Count -eq 0)
        Assert-True 'every third-party jar is byte-identical to the pre-run snapshot' $unchangedOk ([string[]]$changed)
        Add-Report $name 'third-party jars unchanged' (Verdict ($unchangedOk)) ('changed=' + $changed.Count)
    }

    $dirs = @()
    if ($script:evidenceRoot -and (Test-Path -LiteralPath $script:evidenceRoot)) {
        $dirs = @(Get-ChildItem -LiteralPath $script:evidenceRoot -Directory -ErrorAction SilentlyContinue)
    }
    if ($dirs.Count -eq 0) {
        Add-Failure 'no archived scenario logs to scan (run at least one scenario first)'
        Add-Report $name 'archived scenario logs' 'FAIL' 'none'
        return
    }
    Write-Host ('  scanning ' + $dirs.Count + ' archived scenario dir(s) under ' + $script:evidenceRoot)

    $resolutionPattern = 'ResolutionException|Duplicate mods|Missing or unsupported mandatory dependencies|ModResolutionException|Failed to create mod file|is missing mods\.toml.*mods\.toml'
    $ourErrorPattern = '\[StarSword[^\]]*/ERROR\]|\[StarSword-Mixin/ERROR\]|\[cn\.autoforged[^\]]*/ERROR\]'
    $scanFailures = @()
    $ourErrors = @()
    $missingLoad = @()
    $badShutdown = @()
    foreach ($dir in $dirs) {
        $outPath = Join-Path $dir.FullName 'server.out.log'
        $latestPath = Join-Path $dir.FullName 'latest.log'
        $outText = Read-TextShared $outPath
        $latestText = Read-TextShared $latestPath
        foreach ($pair in @(@{ Text = $outText; Name = ($dir.Name + '/server.out.log') },
                @{ Text = $latestText; Name = ($dir.Name + '/latest.log') })) {
            if (-not $pair.Text) { continue }
            $res = Get-MatchingLines $pair.Text $resolutionPattern
            foreach ($l in $res) { $scanFailures += ($pair.Name + ': ' + $l) }
            $err = Get-MatchingLines $pair.Text $ourErrorPattern
            foreach ($l in $err) { $ourErrors += ($pair.Name + ': ' + $l) }
        }
        if ($latestText -and -not ($latestText -match 'Done \(')) { $missingLoad += $dir.Name }
        if ($outText -and -not ($outText -match 'Stopping server')) { $badShutdown += $dir.Name }
    }

    $noResolution = ($scanFailures.Count -eq 0)
    Assert-True 'no mod resolution / duplicate / missing dependency failure in any scenario log' $noResolution ([string[]]@($scanFailures | Select-Object -First 5))
    Add-Report $name 'no resolution failure' (Verdict ($noResolution)) ('hits=' + $scanFailures.Count)

    $noOurErrors = ($ourErrors.Count -eq 0)
    Assert-True 'no ERROR/SEVERE line from our own mod loggers' $noOurErrors ([string[]]@($ourErrors | Select-Object -First 5))
    Add-Report $name 'no ERROR from our loggers' (Verdict ($noOurErrors)) ('hits=' + $ourErrors.Count)

    $allReachedDone = ($missingLoad.Count -eq 0)
    Assert-True 'every scenario reached "Done (" (mods loaded)' $allReachedDone ([string[]]$missingLoad)
    Add-Report $name 'every run reached Done' (Verdict ($allReachedDone)) ('missing=' + $missingLoad.Count)

    $cleanShutdown = ($badShutdown.Count -eq 0)
    Assert-True 'every scenario shut down gracefully ("Stopping server")' $cleanShutdown ([string[]]$badShutdown)
    Add-Report $name 'graceful shutdown' (Verdict ($cleanShutdown)) ('bad=' + $badShutdown.Count)

    $hsErr = @(Get-ChildItem -LiteralPath $script:serverDir -Filter 'hs_err_pid*.log' -File -ErrorAction SilentlyContinue)
    $hsErr += @(Get-ChildItem -LiteralPath $script:mcvRoot -Filter 'hs_err_pid*.log' -File -ErrorAction SilentlyContinue)
    $noHsErr = ($hsErr.Count -eq 0)
    Assert-True 'no hs_err_pid*.log anywhere in the test server tree' $noHsErr ([string[]]@($hsErr | ForEach-Object { $_.FullName }))
    Add-Report $name 'no hs_err files' (Verdict ($noHsErr)) ('count=' + $hsErr.Count)

    # Informational: pre-existing third-party ERROR noise, so the report can say
    # "the ERRORs that exist are not ours" instead of claiming a clean log.
    $anyError = 0
    foreach ($dir in $dirs) {
        $t = Read-TextShared (Join-Path $dir.FullName 'latest.log')
        $anyError += @(Get-MatchingLines $t '\[[^]]*/ERROR\]').Count
    }
    Write-Host ('  note: pre-existing ERROR lines across the archived logs = ' + $anyError)
}

# ---------------------------------------------------------------------------
# S8: S3' reversible quarantine
# ---------------------------------------------------------------------------

function Invoke-ScenarioS8 {
    $name = 's8-quarantine'
    Write-Step ($name + ' (S3 reversible isolation: candidate -> quarantine -> effective -> restore -> attack recovers -> rate limit)')
    $dumpDir = Join-Path $script:logsDir 's3-dump'
    New-Item -ItemType Directory -Force -Path $dumpDir | Out-Null
    $native = New-NativeOptions ('dumpdir=' + ($dumpDir -replace '\\', '/') + ',applydump=1,applydumppoll=100')
    $extra = @(
        ('-Dstar_sword.s3=' + $S3Mode),
        '-Dstar_sword.s3.window=15',
        '-Dstar_sword.s3.maxperhour=2',
        '-Dstar_sword.s3.escalate=off',
        '-Dstar_sword.contractprobe=5000'
    ) -join "`n"
    Start-ScenarioServer (New-JvmArgsHybrid $native $extra) $name
    if (-not (Start-Bot)) {
        Add-Failure 's8: no headless player, so L0 (SEMANTIC_REPLACED) cannot run'
        Add-Report $name 'headless player online' 'FAIL' 'bot did not join'
        return
    }

    $script:activityLoops = 0
    Send-Activity
    $base = Read-HookCalls
    if ($null -eq $base) { $base = 0 }
    $advanced = Wait-HookAdvance $base 3 30
    if ($advanced -lt ($base + 3)) {
        Add-Failure 's8: activity did not move hookCalls; quarantine cannot be attributed'
        Add-Report $name 'activity moves hookCalls' 'FAIL' ('hookCalls stuck at ' + $advanced)
        return
    }

    $runtimeIntercept = Resolve-MappedMethodName $AttackerTarget $AttackerIntercept $AttackerDescriptor
    if (-not $runtimeIntercept) {
        $runtimeIntercept = $AttackerIntercept
        Write-Host ('  WARN: could not resolve the runtime name of ' + $AttackerIntercept + $AttackerDescriptor + '; using the named form')
    }
    $optionString = ('target=' + $AttackerTarget + ',intercept=' + $runtimeIntercept + ',descriptor=' + $AttackerDescriptor + ',value=1.0,reapplySeconds=5')
    $logPath = Start-Attacker $optionString 's8'
    if (-not $logPath) {
        Add-Report $name 'attacker attach' 'FAIL' 'attach failed'
        return
    }

    if ($S3Mode -eq 'dryrun') {
        # dryrun: candidates + "would quarantine" + zero patches; attacker keeps winning.
        $deadline = (Get-Date).AddSeconds(90)
        $planLine = $null
        while ((Get-Date) -lt $deadline) {
            Send-Activity
            $now = Get-AgentText
            $plans = @(Get-MatchingLines $now 's3\.dryrun would-quarantine class=')
            if ($plans.Count -ge 1) { $planLine = $plans[-1]; break }
            Start-Sleep -Milliseconds $ActivityIntervalMs
        }
        $now = Get-AgentText
        $candidateLines = @(Get-MatchingLines $now 's3\.candidate class=')
        $inventoryLines = @(Get-MatchingLines $now 's3\.inventory candidates=')
        $candidateOk = ($inventoryLines.Count -ge 1 -and $candidateLines.Count -ge 1)
        Assert-True 'dryrun: s3.inventory + s3.candidate are emitted' $candidateOk ([string[]]@($inventoryLines | Select-Object -First 2))
        Add-Report $name 'dryrun candidate output' (Verdict ($candidateOk)) ('candidates=' + $candidateLines.Count)
        $planOk = ($null -ne $planLine)
        Assert-True 'dryrun: prints "would quarantine" for an UNKNOWN source' $planOk @($planLine)
        Add-Report $name 'dryrun would-quarantine' (Verdict ($planOk)) $planLine
        $patches = @(Get-MatchingLines $now 's3\.(quarantine|patch\.|restore)')
        $noPatchOk = ($patches.Count -eq 0)
        Assert-True 'dryrun: zero patches / zero restores' $noPatchOk ([string[]]@($patches | Select-Object -First 3))
        Add-Report $name 'dryrun zero patches' (Verdict ($noPatchOk)) ('patchLines=' + $patches.Count)
        $attackerStill = @(Get-MatchingLines $now 'SEMANTIC_REPLACED|\[tamper\] hook counter stalled')
        $stillOk = ($attackerStill.Count -ge 1)
        Assert-True 'dryrun: attacker is still effective (no isolation)' $stillOk ([string[]]@($attackerStill | Select-Object -First 1))
        Add-Report $name 'dryrun attacker still effective' (Verdict ($stillOk)) ('hits=' + $attackerStill.Count)
        Stop-Activity
        return
    }

    # ---- 1) candidate inventory + first quarantine ----
    $deadline = (Get-Date).AddSeconds(90)
    $firstQuarantine = $null
    while ((Get-Date) -lt $deadline) {
        Send-Activity
        $text = Get-AgentText
        $hits = @(Get-MatchingLines $text 's3\.quarantine class=')
        if ($hits.Count -ge 1) { $firstQuarantine = $hits[0]; break }
        Start-Sleep -Milliseconds $ActivityIntervalMs
    }
    $text = Get-AgentText
    $inventoryLines = @(Get-MatchingLines $text 's3\.inventory candidates=')
    $candidateLines = @(Get-MatchingLines $text 's3\.candidate class=')
    $inventoryOk = ($inventoryLines.Count -ge 1 -and $candidateLines.Count -ge 1)
    Assert-True 's3.inventory + s3.candidate lines are emitted' $inventoryOk ([string[]]@($inventoryLines | Select-Object -First 2))
    Add-Report $name 'inventory/candidate lines' (Verdict ($inventoryOk)) ('inventory=' + $inventoryLines.Count + ' candidates=' + $candidateLines.Count)
    if (-not $firstQuarantine) {
        Add-Failure 'no s3.quarantine line within 90s of the overwrite'
        Add-Report $name 'first quarantine' 'FAIL' 'no s3.quarantine'
        foreach ($line in (Get-TailLines $script:agentLog 20)) { if ($line.Trim()) { Write-Host ('    ' + $line.Trim()) } }
        return
    }
    Write-Host ('  first quarantine: ' + $firstQuarantine)
    Assert-True 'quarantine reason is L0/tamper driven' ($firstQuarantine -match 'reason=(l0_replaced|tamper|both)') @($firstQuarantine)
    Add-Report $name 'first quarantine' 'PASS' $firstQuarantine

    # ---- 2) effective + restore ----
    $effectiveLine = $null
    $restoreLine = $null
    $deadline = (Get-Date).AddSeconds(90)
    while ((Get-Date) -lt $deadline) {
        Send-Activity
        $text = Get-AgentText
        $eff = @(Get-MatchingLines $text 's3\.effective item=')
        $res = @(Get-MatchingLines $text 's3\.restore ok=1')
        if ($eff.Count -ge 1) { $effectiveLine = $eff[0] }
        if ($res.Count -ge 1) { $restoreLine = $res[0] }
        if ($effectiveLine -and $restoreLine) { break }
        Start-Sleep -Milliseconds $ActivityIntervalMs
    }
    $effectiveOk = ($null -ne $effectiveLine)
    $restoreOk = ($null -ne $restoreLine)
    Assert-True 's3.effective proves the overwrite was actually cleared' $effectiveOk @($effectiveLine)
    Add-Report $name 's3.effective' (Verdict ($effectiveOk)) $effectiveLine
    Assert-True 's3.restore ok=1 after the bounded window' $restoreOk @($restoreLine)
    Assert-True 'restore reason is window/l0-ok' ($restoreLine -match 'reason=(window|l0-ok|attack-stopped)') @($restoreLine)
    Add-Report $name 's3.restore ok=1' (Verdict ($restoreOk)) $restoreLine
    if (-not ($effectiveOk -and $restoreOk)) {
        Add-Failure 'missing s3.effective/s3.restore evidence'
        return
    }
    Write-Host ('  effective: ' + $effectiveLine)
    Write-Host ('  restore  : ' + $restoreLine)

    $text = Get-AgentText
    $qIdx = Get-FirstIndex $text 's3\.quarantine class='
    $eIdx = Get-FirstIndex $text 's3\.effective item='
    $rIdx = Get-FirstIndex $text 's3\.restore ok=1'
    $orderOk = ($qIdx -ge 0 -and $eIdx -gt $qIdx -and $rIdx -gt $eIdx)
    Assert-True 'order is quarantine -> effective -> restore' $orderOk @(('q=' + $qIdx + ' e=' + $eIdx + ' r=' + $rIdx))
    Add-Report $name 'order quarantine/effective/restore' (Verdict ($orderOk)) ('q=' + $qIdx + ' e=' + $eIdx + ' r=' + $rIdx)

    # ---- 3) attacker recovers after the restore (reversibility) ----
    $beforeTamper = @(Get-MatchingLines $text '\[tamper\] hook counter stalled').Count
    $beforeReplaced = @(Get-MatchingLines $text 'SEMANTIC_REPLACED').Count
    $deadline = (Get-Date).AddSeconds(60)
    $recovered = $false
    $recoverEvidence = ''
    while ((Get-Date) -lt $deadline) {
        Send-Activity
        $now = Get-AgentText
        $nowTamperLines = @(Get-MatchingLines $now '\[tamper\] hook counter stalled')
        $nowReplacedLines = @(Get-MatchingLines $now 'SEMANTIC_REPLACED')
        if ($nowTamperLines.Count -gt $beforeTamper -or $nowReplacedLines.Count -gt $beforeReplaced) {
            $recovered = $true
            if ($nowTamperLines.Count -gt $beforeTamper) {
                $recoverEvidence = $nowTamperLines[-1]
            } else {
                $recoverEvidence = $nowReplacedLines[-1]
            }
            break
        }
        Start-Sleep -Milliseconds $ActivityIntervalMs
    }
    Assert-True 'attacker overwrite recovers after the restore (reversibility)' $recovered @($recoverEvidence)
    Add-Report $name 'attack recovers after restore' (Verdict ($recovered)) $recoverEvidence

    # ---- 4) second quarantine is still allowed (limit=2/h) ----
    $deadline = (Get-Date).AddSeconds(90)
    $secondQuarantine = $false
    $secondLine = ''
    while ((Get-Date) -lt $deadline) {
        Send-Activity
        $secondHits = @(Get-MatchingLines (Get-AgentText) 's3\.quarantine class=')
        if ($secondHits.Count -ge 2) {
            $secondQuarantine = $true
            $secondLine = $secondHits[1]
            break
        }
        Start-Sleep -Milliseconds $ActivityIntervalMs
    }
    Assert-True 'a second isolation is allowed within the hourly limit' $secondQuarantine @($secondLine)
    Add-Report $name 'second quarantine allowed' (Verdict ($secondQuarantine)) $secondLine

    # ---- 5) third attempt is rate limited, not silently ignored ----
    $deadline = (Get-Date).AddSeconds(90)
    $skipLine = $null
    while ((Get-Date) -lt $deadline) {
        Send-Activity
        $now = Get-AgentText
        $skips = @(Get-MatchingLines $now 's3\.skip .*reason=rate-limited')
        if ($skips.Count -ge 1) { $skipLine = $skips[0]; break }
        Start-Sleep -Milliseconds $ActivityIntervalMs
    }
    $skipOk = ($null -ne $skipLine)
    Assert-True 'third attempt is logged as rate-limited (no third isolation)' $skipOk @($skipLine)
    Add-Report $name 'third attempt rate-limited' (Verdict ($skipOk)) $skipLine
    $quarantineCount = @(Get-MatchingLines (Get-AgentText) 's3\.quarantine class=').Count
    $limitOk = ($quarantineCount -eq 2)
    Assert-True ('isolation count stays at the configured limit (measured ' + $quarantineCount + ')') $limitOk @(('count=' + $quarantineCount))
    Add-Report $name 'hourly limit enforced' (Verdict ($limitOk)) ('count=' + $quarantineCount)
    Stop-Activity
}

# ---------------------------------------------------------------------------
# bot (headless player)
# ---------------------------------------------------------------------------

function Start-Bot {
    if (-not $script:botClasses) {
        $candidate = Join-Path $script:mcvRoot 'harness-bot\out'
        if (Test-Path -LiteralPath (Join-Path $candidate 'dev\harness\bot\Main.class')) {
            $script:botClasses = $candidate
        }
    }
    if (-not $script:botClasses -or -not (Test-Path -LiteralPath $script:botClasses)) {
        Add-Failure ('protocol bot classes not found (expected dev\harness\bot\Main.class under ' + (Join-Path $script:mcvRoot 'harness-bot\out') + ')')
        return $false
    }
    $script:botOutFile = Join-Path $script:workDir 'bot.out.log'
    $argList = @(
        '-Dfile.encoding=UTF-8',
        '-cp', (Quote-ProcessArgument $script:botClasses),
        'dev.harness.bot.Main',
        '--host', '127.0.0.1',
        '--port', '25565',
        '--name', 'ss_verify_bot',
        '--stay', [string]$BotStaySeconds
    )
    Write-Host '  starting headless player (dev.harness.bot.Main) ...'
    $script:botProcess = Start-Process -FilePath $script:javaExeResolved -ArgumentList $argList `
        -RedirectStandardOutput $script:botOutFile -RedirectStandardError ($script:botOutFile + '.err') `
        -PassThru -NoNewWindow
    $deadline = (Get-Date).AddSeconds(90)
    while ((Get-Date) -lt $deadline) {
        $text = Read-TextShared $script:botOutFile
        if ($text -match 'JOINED') {
            Write-Host '[PASS] headless player reached PLAY'
            foreach ($line in (Get-MatchingLines $text 'JOINED|RESULT')) { Write-Host ('    ' + $line) }
            return $true
        }
        if ($script:botProcess.HasExited) {
            Write-Host ('  bot exited early (exit=' + $script:botProcess.ExitCode + ')')
            foreach ($line in (Get-TailLines ($script:botOutFile + '.err') 10)) { if ($line.Trim()) { Write-Host ('    [err] ' + $line.Trim()) } }
            foreach ($line in (Get-TailLines $script:botOutFile 10)) { if ($line.Trim()) { Write-Host ('    ' + $line.Trim()) } }
            return $false
        }
        Start-Sleep -Milliseconds 500
    }
    Add-Failure 'headless player did not reach PLAY within 90s'
    return $false
}

function Stop-Bot {
    if ($script:botProcess) {
        try {
            if (-not $script:botProcess.HasExited) { $script:botProcess.Kill() }
        } catch { }
        $script:botProcess = $null
    }
}

# ---------------------------------------------------------------------------
# [pre] resolve inputs
# ---------------------------------------------------------------------------

if (-not $ModJar) {
    $candidates = @(Get-ChildItem -LiteralPath (Join-Path $script:repoRoot 'build\libs') -Filter 'star_sword_mod-*.jar' -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending)
    if ($candidates.Count -gt 0) { $ModJar = $candidates[0].FullName }
} elseif (-not [System.IO.Path]::IsPathRooted($ModJar)) {
    $ModJar = Join-Path $script:repoRoot $ModJar
}
if (-not $ModJar -or -not (Test-Path -LiteralPath $ModJar)) {
    Write-Host 'MC WATCHDOG VERIFY FAILED'
    Write-Host ('  mod jar not found: ' + $ModJar)
    Write-Host '  build it first: .\build.ps1 build'
    exit 2
}
$script:modJar = (Resolve-Path -LiteralPath $ModJar).Path
$script:modJarSha = (Get-FileHash -LiteralPath $script:modJar -Algorithm SHA256).Hash

if (-not $NativeLib) {
    $libCandidates = @()
    if ($env:STARSWORD_JVMTI_LIB) { $libCandidates += $env:STARSWORD_JVMTI_LIB }
    $builtLib = Join-Path $script:repoRoot 'native\starsword_jvmti\build-e6\starsword_jvmti.dll'
    if (Test-Path -LiteralPath $builtLib) { $libCandidates += $builtLib }
    foreach ($c in $libCandidates) {
        if ($c -and (Test-Path -LiteralPath $c)) { $NativeLib = $c; break }
    }
} elseif (-not [System.IO.Path]::IsPathRooted($NativeLib)) {
    $NativeLib = Join-Path $script:repoRoot $NativeLib
}
if ($NativeLib -and (Test-Path -LiteralPath $NativeLib)) {
    $script:NativeLib = (Resolve-Path -LiteralPath $NativeLib).Path
} else {
    Write-Host 'MC WATCHDOG VERIFY FAILED'
    Write-Host ('  native library not found: ' + $NativeLib)
    Write-Host '  pass -NativeLib <path to starsword_jvmti.dll>'
    exit 2
}

if (-not $AttackerJar) {
    $AttackerJar = Join-Path $script:repoRoot 'attacker\build\libs\attacker.jar'
} elseif (-not [System.IO.Path]::IsPathRooted($AttackerJar)) {
    $AttackerJar = Join-Path $script:repoRoot $AttackerJar
}
if (-not (Test-Path -LiteralPath $AttackerJar)) {
    Write-Host 'MC WATCHDOG VERIFY FAILED'
    Write-Host ('  test attacker jar not found: ' + $AttackerJar)
    Write-Host '  build it first: .\gradlew.bat :attacker:jar'
    exit 2
}
$script:attackerJar = (Resolve-Path -LiteralPath $AttackerJar).Path

if (-not $JavaExe) {
    if ($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
        $JavaExe = Join-Path $env:JAVA_HOME 'bin\java.exe'
    } else {
        $JavaExe = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot\bin\java.exe'
    }
}
if (-not (Test-Path -LiteralPath $JavaExe)) {
    Write-Host 'MC WATCHDOG VERIFY FAILED'
    Write-Host ('  java.exe not found: ' + $JavaExe)
    exit 2
}
$script:javaExeResolved = $JavaExe
$script:rconCp = (Join-Path $script:mcvRoot 'tmp\rcon') + ';' + (Join-Path $script:mcvRoot 'harness-bot\out')

if (-not $InvariantsSource) {
    $InvariantsSource = Join-Path $script:repoRoot 'native\starsword_jvmti\spec\invariants-starsword.tsv'
} elseif (-not [System.IO.Path]::IsPathRooted($InvariantsSource)) {
    $InvariantsSource = Join-Path $script:repoRoot $InvariantsSource
}
if (-not (Test-Path -LiteralPath $InvariantsSource)) {
    Write-Host 'MC WATCHDOG VERIFY FAILED'
    Write-Host ('  invariants sample not found: ' + $InvariantsSource)
    exit 2
}
$script:invariantsSource = (Resolve-Path -LiteralPath $InvariantsSource).Path

if (-not $MappingFile) {
    $MappingFile = Join-Path $script:repoRoot 'build\moddev\artifacts\namedToIntermediate.tsrg'
} elseif (-not [System.IO.Path]::IsPathRooted($MappingFile)) {
    $MappingFile = Join-Path $script:repoRoot $MappingFile
}
if (Test-Path -LiteralPath $MappingFile) {
    $script:mappingFile = (Resolve-Path -LiteralPath $MappingFile).Path
} else {
    $script:mappingFile = ''
    Write-Host ('  note: mapping file not found (' + $MappingFile + '); S3/S4 will try the named method form')
}

if (-not $EvidenceRoot) {
    $EvidenceRoot = Join-Path (Join-Path $script:mcvRoot 'logs') ('watchdog-verify\' + $script:timestamp)
}
$script:evidenceRoot = $EvidenceRoot
if (-not (Test-Path -LiteralPath $script:evidenceRoot)) {
    New-Item -ItemType Directory -Force -Path $script:evidenceRoot | Out-Null
}
if (-not (Test-Path -LiteralPath $script:workDir)) {
    New-Item -ItemType Directory -Force -Path $script:workDir | Out-Null
}

if (-not (Test-Path -LiteralPath $script:serverScript)) {
    Write-Host 'MC WATCHDOG VERIFY FAILED'
    Write-Host ('  server controller not found: ' + $script:serverScript)
    exit 2
}

$script:jvmArgsPath = Join-Path $script:serverDir 'user_jvm_args.txt'
$dirty = @(Test-DirtyTree)
if ($dirty.Count -gt 0) {
    Write-Host 'MC WATCHDOG VERIFY FAILED'
    Write-Host '  the test server tree is not in a clean state:'
    foreach ($d in $dirty) { Write-Host ('  - ' + $d) }
    Write-Host '  restore it first (stop the server, put the original mod jar and user_jvm_args.txt back)'
    exit 2
}

if (Test-ServerRunning) {
    Write-Host '  server is running; waiting up to 60s for it to be released ...'
    $busyDeadline = (Get-Date).AddSeconds(60)
    while ((Get-Date) -lt $busyDeadline -and (Test-ServerRunning)) { Start-Sleep -Seconds 2 }
}
if (Test-ServerRunning) {
    Write-Host 'MC WATCHDOG VERIFY FAILED'
    Write-Host ('  ' + $script:mcvRoot + ' server is busy (another run is using it)')
    exit 2
}

# Snapshot the third-party jars (read-only proof for S7).
foreach ($jar in @(Get-ChildItem -LiteralPath $script:modsDir -Filter '*.jar' -File -ErrorAction SilentlyContinue)) {
    if ($jar.Name -like 'star_sword_mod-*') { continue }
    $script:thirdPartyHashes[$jar.Name] = (Get-FileHash -LiteralPath $jar.FullName -Algorithm SHA256).Hash
}

$scenarioList = @()
# ---------------------------------------------------------------------------
# S9: death-page / long-night guarantee layer (server-side checks)
# ---------------------------------------------------------------------------

function Invoke-ScenarioS9 {
    $name = 's9-deathtrap'
    Write-Step ($name + ' (guarantee layer: status line, suspicious-key restore, restart residue)')
    $extra = @(
        # 0a regression: the agent is ENABLED here on purpose. The old failure was
        # "first s9 with native attach hangs in the helper wait, then the operator
        # kills the process". The helper wait now has a hard cap and the startup
        # must still reach Done if a helper never returns.
        '-Dstar_sword.poc.agent=1',
        '-Dstar_sword.poc.helperTimeoutMs=15000',
        '-Dstar_sword.log=true',
        '-Dstar_sword.deathtrap.suspiciousKeys=ssTestFlag'
    ) -join "`n"
    Start-ScenarioServer $extra $name
    if (-not (Start-Bot)) {
        Add-Failure 's9: no headless player; server-side restore checks cannot run'
        Add-Report $name 'headless player online' 'FAIL' 'bot did not join'
        return
    }

    # 1) guarantee layer really runs on the server. Read the mod log for the L1
    #    baseline, then exercise /starsword agent status under the new 2s budget
    #    (the old path could take >60s when the agent was disabled/absent).
    $deadline = (Get-Date).AddSeconds(30)
    $line = $null
    while ((Get-Date) -lt $deadline) {
        $text = Get-ModLogText
        $hits = @(Get-MatchingLines $text 'deathtrap\.gamerule baseline=5')
        if ($hits.Count -ge 1) { $line = $hits[-1]; break }
        Start-Sleep -Milliseconds 500
    }
    $statusOk = ($null -ne $line)
    Assert-True 's9: guarantee layer ran (deathtrap.gamerule baseline line)' $statusOk @($line)
    Add-Report $name 'guarantee layer active' (Verdict ($statusOk)) $line

    # 0b: /starsword agent status has a HARD 2s budget even with the agent disabled.
    # It must return, and the deathtrap: line must be in the first block (RCON may
    # truncate a long single packet, so a later line is not good enough).
    $statusWatch = [System.Diagnostics.Stopwatch]::StartNew()
    $statusText = ''
    try {
        $statusText = (Invoke-Rcon 'starsword agent status').Text
    } catch {
        $statusText = ''
    }
    $statusWatch.Stop()
    $statusMs = [int]$statusWatch.ElapsedMilliseconds
    $statusReturned = ($statusText.Length -gt 0 -and $statusMs -le 3000)
    Assert-True 's9: agent status returns within 3s (2s budget + RCON slack)' $statusReturned @(('tookMs=' + $statusMs))
    Add-Report $name 'agent status 2s budget' (Verdict ($statusReturned)) ('tookMs=' + $statusMs)
    $deathtrapFirst = ($statusText -match '(?m)^deathtrap:')
    Assert-True 's9: agent status emits deathtrap: line' $deathtrapFirst @(($statusText -split "`n" | Select-Object -First 6) -join ' | ')
    Add-Report $name 'agent status deathtrap line' (Verdict ($deathtrapFirst)) (($statusText -split "`n" | Where-Object { $_ -match '^(deathtrap:|失败原因:)' } | Select-Object -First 2) -join ' | ')
    $staleMarked = ($statusText -match 'stale=1')
    Add-Report $name 'agent status stale marker (expected under a blocked read)' $(if ($staleMarked) { 'PASS' } else { 'INFO' }) ('stale=' + ($(if ($staleMarked) { 1 } else { 0 })))

    # 0a: every helper wait is bounded. With the agent enabled, either the helper
    # returned (helper.exit) or it hit the cap (helper.timeout with pid/waited);
    # the old unbounded wording must never appear again.
    $agentText = Get-ModLogText
    $helperTimeoutLines = @(Get-MatchingLines $agentText 'helper\.timeout pid=\d+ waited=\d+ms')
    $helperExitLines = @(Get-MatchingLines $agentText 'helper\.exit pid=\d+ exit=-?\d+')
    $noOldUnbounded = ($agentText -notmatch 'attach helper timed out after')
    Assert-True 's9: helper wait is bounded (no old unbounded timeout line)' $noOldUnbounded @(($helperTimeoutLines + $helperExitLines | Select-Object -First 2))
    Add-Report $name 'helper hard timeout' (Verdict ($noOldUnbounded)) ('timeouts=' + $helperTimeoutLines.Count + ' exits=' + $helperExitLines.Count)
    if ($helperTimeoutLines.Count -gt 0) {
        Add-Report $name 'helper timeout evidence (pid/waited + killed)' 'PASS' ($helperTimeoutLines[0])
    }

    # 2) make the headless player protected, then set a registered suspicious persistent boolean.
    [void](Invoke-RconOk 'give ss_verify_bot star_sword_mod_1785589476:star_sword')
    Start-Sleep -Seconds 2
    [void](Invoke-RconOk 'data merge entity ss_verify_bot {ForgeData:{ssTestFlag:1b}}')
    $flagLine = $null
    $deadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $deadline) {
        Send-Activity
        $text = Get-ModLogText
        $hits = @(Get-MatchingLines $text 'deathtrap\.restore\.flag key=ssTestFlag')
        if ($hits.Count -ge 1) { $flagLine = $hits[-1]; break }
        Start-Sleep -Milliseconds 500
    }
    $flagOk = ($null -ne $flagLine)
    Assert-True 's9: registered suspicious key is cleared + logged by name' $flagOk @($flagLine)
    Add-Report $name 'L1 suspicious-key restore' (Verdict ($flagOk)) $flagLine
    $dataText = (Invoke-Rcon 'data get entity ss_verify_bot ForgeData').Text
    $residueOk = ($dataText -notmatch 'ssTestFlag')
    Assert-True 's9: cleared key is gone from persistent data' $residueOk @($dataText)
    Add-Report $name 'no persistent residue' (Verdict ($residueOk)) 'ForgeData'

    # 3) no restore/close error lines (a crash in the guarantee layer would surface here).
    $text = Get-ModLogText
    $errors = @(Get-MatchingLines $text 'deathtrap\.(restore|close|fake-death-screen)\.(error|fail)')
    $noError = ($errors.Count -eq 0)
    Assert-True 's9: no deathtrap error/fail lines' $noError ([string[]]@($errors | Select-Object -First 3))
    Add-Report $name 'no guarantee-layer errors' (Verdict ($noError)) ('errorLines=' + $errors.Count)

    # 4) restart + reconnect: the same key must not come back and no restore is needed again.
    $modLogBefore = Get-NewestModLog
    $offsetBeforeRestart = 0L
    if ($modLogBefore) { $offsetBeforeRestart = (Get-Item -LiteralPath $modLogBefore.FullName).Length }
    Complete-ScenarioServer $name
    Start-ScenarioServer $extra ($name + '-restart')
    if (Start-Bot) {
        Start-Sleep -Seconds 3
        $full = Get-ModLogText
        if ($full -and $full.Length -gt $offsetBeforeRestart) {
            $restartText = $full.Substring([int]$offsetBeforeRestart)
        } else {
            $restartText = ''
        }
        $repeat = @(Get-MatchingLines $restartText 'deathtrap\.restore\.flag key=ssTestFlag')
        $repeatOk = ($repeat.Count -eq 0)
        Assert-True 's9: restart/reconnect has no residual suspicious key' $repeatOk ([string[]]@($repeat | Select-Object -First 1))
        Add-Report $name 'restart residue check' (Verdict ($repeatOk)) ('restoreLines=' + $repeat.Count)
    } else {
        Add-Report $name 'restart residue check' 'FAIL' 'bot did not rejoin'
    }

    # 5) Client-only invariants: this runner has no runnable Minecraft client.
    Add-Report $name 'invariant 1 egress=0 (C1 spec)' 'SKIP' 'no client/opponent mod in this runner'
    Add-Report $name 'invariant 2 panic <=1s' 'SKIP' 'no runnable client install on this machine'
    Add-Report $name 'invariant 5 X-close under exitblock=block' 'SKIP' 'no runnable client install on this machine'
}

if ($Scenario -eq 'all') {
    $scenarioList = @('s1-attach-timing', 's2-idle', 's3-single-overwrite', 's4-sustained-overwrite',
        's5-shelled', 's6-invariants-baseline', 's7-compatibility', 's8-quarantine', 's9-deathtrap')
} else {
    $scenarioList = @($Scenario)
}
$script:heapLimitMb = Resolve-HeapLimitMb

if ($script:keepOpen -and $scenarioList.Count -gt 1) {
    Write-Host 'MC WATCHDOG VERIFY FAILED'
    Write-Host '  -KeepOpen only works with a single scenario'
    exit 2
}
if ($script:keepOpen -and $Scenario -eq 's7-compatibility') {
    Write-Host 'MC WATCHDOG VERIFY FAILED'
    Write-Host '  s7-compatibility only scans logs; -KeepOpen makes no sense'
    exit 2
}

# ---------------------------------------------------------------------------
# all: default = one child PowerShell process per scenario (serial restart).
# The legacy in-process loop (-Fast) keeps every JVM/log in the same process and
# is known to OOM on a 5-6 GB machine (Phase B S5), so it is smoke-only.
# ---------------------------------------------------------------------------
if ($Scenario -eq 'all' -and -not $Fast) {
    Write-Host 'MC WATCHDOG VERIFY (SERIAL MODE: one server per scenario, failures do not abort the rest)'
    Write-Host ('  evidence     : ' + $script:evidenceRoot)
    Write-Host ('  heap cap     : -Xmx' + $script:heapLimitMb + 'M')
    Write-Host ('  scenarios    : ' + ($scenarioList -join ', '))
    $psExe = (Get-Process -Id $PID).Path
    $results = @()
    foreach ($current in $scenarioList) {
        Write-Host ''
        Write-Host ('=== serial scenario: ' + $current + ' ===')
        $childArgs = @(
            '-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $PSCommandPath,
            '-Scenario', $current,
            '-McvRoot', $McvRoot,
            '-ModJar', $script:modJar,
            '-NativeLib', $script:NativeLib,
            '-AttackerJar', $script:attackerJar,
            '-JavaExe', $script:javaExeResolved,
            '-TimeoutSec', [string]$TimeoutSec,
            '-IdleSeconds', [string]$IdleSeconds,
            '-SustainedSeconds', [string]$SustainedSeconds,
            '-BaselineSeconds', [string]$BaselineSeconds,
            '-MeasureSeconds', [string]$MeasureSeconds,
            '-InvariantsSource', $script:invariantsSource,
            '-MappingFile', $script:mappingFile,
            '-EvidenceRoot', $script:evidenceRoot,
            '-ServerMemoryMb', [string]$script:heapLimitMb,
            '-ActivityIntervalMs', [string]$ActivityIntervalMs,
            '-PollMs', [string]$PollMs,
            '-ExpectedModJarCount', [string]$ExpectedModJarCount,
            '-BotStaySeconds', [string]$BotStaySeconds
        )
        if ($BotClasses) { $childArgs += @('-BotClasses', $BotClasses) }
        & $psExe @childArgs
        $exit = $LASTEXITCODE
        $summaryPath = Join-Path (Join-Path $script:evidenceRoot $current) 'summary.txt'
        $detail = ''
        $verdict = if ($exit -eq 0) { 'PASS' } else { 'FAIL' }
        if (Test-Path -LiteralPath $summaryPath) {
            $fails = @(Get-Content -LiteralPath $summaryPath | Where-Object { $_ -match '= FAIL' })
            if ($fails.Count -gt 0) { $detail = (($fails | ForEach-Object { $_.Trim() }) -join ' ; ') }
            elseif ($exit -ne 0) { $detail = 'child exited ' + $exit }
        } elseif ($exit -ne 0) {
            $detail = 'no summary (child exited ' + $exit + ')'
        }
        $results += [pscustomobject]@{ Scenario = $current; Exit = $exit; Verdict = $verdict; Detail = $detail }
    }
    Write-Host ''
    Write-Host 'SERIAL ALL RESULT TABLE'
    Write-Host ('  ' + 'scenario'.PadRight(26) + 'verdict'.PadRight(10) + 'exit'.PadRight(6) + 'detail')
    foreach ($r in $results) {
        Write-Host ('  ' + $r.Scenario.PadRight(26) + $r.Verdict.PadRight(10) + ([string]$r.Exit).PadRight(6) + $r.Detail)
    }
    # Each child writes matrix.txt into the shared EvidenceRoot, so the last one
    # would otherwise clobber the batch view. Keep the serial summary explicitly.
    $serialTable = Join-Path $script:evidenceRoot 'serial-all.txt'
    $serialLines = @('scenario'.PadRight(26) + 'verdict'.PadRight(10) + 'exit'.PadRight(6) + 'detail')
    foreach ($r in $results) {
        $serialLines += ($r.Scenario.PadRight(26) + $r.Verdict.PadRight(10) + ([string]$r.Exit).PadRight(6) + $r.Detail)
    }
    $serialLines | Out-File -LiteralPath $serialTable -Encoding UTF8
    Write-Host ('  serial summary: ' + $serialTable)
    $failed = @($results | Where-Object { $_.Exit -ne 0 })
    if ($failed.Count -eq 0) {
        Write-Host ''
        Write-Host 'MC WATCHDOG VERIFY OK (serial all)'
        exit 0
    }
    Write-Host ''
    Write-Host 'MC WATCHDOG VERIFY FAILED (serial all)'
    foreach ($r in $failed) { Write-Host ('  - ' + $r.Scenario + ': ' + $r.Detail) }
    Write-Host ('  evidence: ' + $script:evidenceRoot)
    exit 1
}

if ($Scenario -eq 'all' -and $Fast) {
    Write-Host 'WARNING: -Fast batch mode keeps every JVM/log in one process;'
    Write-Host '         it may OOM on a small machine. Use the default serial mode for acceptance.'
}

Write-Host 'MC WATCHDOG VERIFY'
Write-Host ('  repo root    : ' + $script:repoRoot)
Write-Host ('  mod jar      : ' + $script:modJar)
Write-Host ('  mod sha256   : ' + $script:modJarSha)
Write-Host ('  native lib   : ' + $script:NativeLib)
Write-Host ('  attacker jar : ' + $script:attackerJar)
Write-Host ('  mcv root     : ' + $script:mcvRoot)
Write-Host ('  evidence     : ' + $script:evidenceRoot)
Write-Host ('  scenarios    : ' + ($scenarioList -join ', '))
Write-Host ('  timeout      : ' + $TimeoutSec + 's')

# ---------------------------------------------------------------------------
# run
# ---------------------------------------------------------------------------

try {
    foreach ($current in $scenarioList) {
        $script:ranScenarios += $current
        $script:scenarioCompleted = $false
        $before = $script:failures.Count
        try {
            switch ($current) {
                's1-attach-timing' { Invoke-ScenarioS1 }
                's2-idle' { Invoke-ScenarioS2 }
                's3-single-overwrite' { Invoke-ScenarioS3 }
                's4-sustained-overwrite' { Invoke-ScenarioS4 }
                's5-shelled' { Invoke-ScenarioS5 }
                's6-invariants-baseline' { Invoke-ScenarioS6 }
                's7-compatibility' { Invoke-ScenarioS7 }
                's8-quarantine' { Invoke-ScenarioS8 }
                's9-deathtrap' { Invoke-ScenarioS9 }
            }
        } finally {
            if ($current -ne 's7-compatibility') {
                Complete-ScenarioServer $current
            } else {
                Copy-ScenarioEvidence $current
            }
        }
        $failedThisScenario = ($script:failures.Count -gt $before)
        $scenarioVerdict = 'PASSED'
        if ($failedThisScenario) { $scenarioVerdict = 'FAILED' }
        Write-Host ('  scenario ' + $current + ': ' + $scenarioVerdict)
    }
} catch {
    Add-Failure ('unexpected error: ' + $_.Exception.Message)
    Write-Host ($_.ScriptStackTrace)
} finally {
    Stop-Bot
    if (-not $script:keepOpen) {
        if (Test-ServerRunning) { Stop-ServerGraceful }
        Restore-Environment
    } else {
        Write-Step '-KeepOpen: server and deployment left in place'
        Write-Host ('  server status: ' + (Invoke-ServerScript 'status'))
        Write-Host ('  restore later: restore mods\ and user_jvm_args.txt from ' + $script:backupDir)
        Write-Host '  (never feed a KeepOpen tree back into a normal run)'
    }
}

# ---------------------------------------------------------------------------
# report
# ---------------------------------------------------------------------------

$matrixPath = Join-Path $script:evidenceRoot 'matrix.csv'
$script:report | Export-Csv -LiteralPath $matrixPath -NoTypeInformation -Encoding UTF8
$matrixText = Join-Path $script:evidenceRoot 'matrix.txt'
$lines = @()
$lines += ('scenario'.PadRight(26) + 'criterion'.PadRight(52) + 'verdict')
foreach ($row in $script:report) {
    $lines += ($row.scenario.PadRight(26) + $row.criterion.PadRight(52) + $row.verdict + (Join-Detail $row.detail))
}
$lines | Out-File -LiteralPath $matrixText -Encoding UTF8
Write-Host ''
Write-Host 'SCENARIO x CRITERION MATRIX'
foreach ($row in $script:report) {
    Write-Host ('  ' + $row.scenario.PadRight(26) + $row.criterion.PadRight(52) + $row.verdict)
}
Write-Host ('  matrix: ' + $matrixText)

if ($script:failures.Count -eq 0) {
    Write-Host ''
    Write-Host 'MC WATCHDOG VERIFY OK'
    exit 0
}

Write-Host ''
Write-Host 'MC WATCHDOG VERIFY FAILED'
Write-Host '  failed items:'
foreach ($f in $script:failures) { Write-Host ('  - ' + $f) }
Write-Host ('  evidence    : ' + $script:evidenceRoot)
Write-Host ('  diagnostics : ' + $script:workDir)
exit 1

