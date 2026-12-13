# Minecraft client verification harness (JVMTI / native-channel work).
#
# Consolidates the ad-hoc C:\mcv\client\*.ps1 experiments into one script with
# backup/restore discipline. It does NOT reimplement game logic: it prepares the
# mods folder, launches the client from the HMCL launch.bat argument line,
# optionally attaches the native agent, monitors logs, writes evidence, and
# restores the mods folder (unless -KeepOpen / -NoRestore).
#
# Scenarios (what to observe is still a human job for visual items):
#   baseline : adversary disabled, our mod enabled  -> baseline for render/panel checks (E0)
#   adversary: adversary enabled,  our mod enabled  -> adversary present (requires -AdversaryJarRegex)
#   custom   : only prepare + launch, no adversary handling
#
# The adversary is runner-supplied: this harness hardcodes no third-party mod name,
# class, file prefix or keyword. -AdversaryJarRegex identifies the adversary jar(s) in
# the mods folder (required for -Scenario adversary; backup/restore covers our own
# star_sword jar plus whatever this regex matches). Include a ".bak" alternative in
# the regex if the harness should also recognize jars it disabled on a previous run.
# -AdversaryLogTokens adds runner keywords to the evidence timeline.
# -AdversaryJvmArgPrefixes drops stale adversary JVM switches from the template
# launch.bat (empty = keep everything). Experiment-specific JVM flags (e.g. an
# adversary restart-suppression marker) go through -ExtraJvmArgs.
#
# Agent modes:
#   mod      : product path; the mod extracts the embedded DLL from its own jar and
#              self-attaches (default, no external process)
#   external : an external attach watcher is started BEFORE the client, using
#              --wait-target to inject as early as possible (needs -NativeDll)
#   none     : -Dstar_sword.poc.agent=0 (method layer off; data layer still on)
#
# Env injection (E6): -Env "NAME=VALUE;NAME2=VALUE2" sets environment variables for
# the client java process chain only (written as `set` lines into the generated
# launcher .cmd); the harness process itself is not polluted.
#
# Robustness (2026-12-09 rewrite, fixes the "monitor loop hang"):
#   * the client is launched through a generated .cmd launcher, so the game's
#     stdout/stderr are plain file handles opened by cmd (no PowerShell pipe pump,
#     no dependency on the monitor process staying alive);
#   * all log reads are bounded tail reads (<= 256 KB, cached on LastWriteTime),
#     no more full 1 MB / 5 MB re-reads every 2 s;
#   * a hard deadline (MonitorSec + HardTimeoutSec) always breaks the monitor loop
#     and continues with evidence -> stop client -> restore mods;
#   * an independent watchdog process (generated under -OutDir) kills the client
#     and restores the mods if the monitor process dies without writing done.flag,
#     or if the whole run exceeds MonitorSec + HardTimeoutSec + 180 s;
#   * try/finally guarantees evidence + cleanup + mods restore on any exception.
#
# Examples:
#   powershell ... -Scenario baseline -MonitorSec 150 -QuickPlay "<save-name>" -KeepOpen
#   powershell ... -Scenario adversary -AdversaryJarRegex '<runner-regex>' -KeepOpen
#   powershell ... -Scenario adversary -AdversaryJarRegex '<runner-regex>' `
#       -AdversaryLogTokens '<token1,token2>' -AgentMode external -NativeOptions "log=...\early.log" -KeepOpen
#   powershell ... -Scenario adversary -AdversaryJarRegex '<runner-regex>' -AgentMode none `
#       -Env "JAVA_TOOL_OPTIONS=-javaagent:<agent-jar-path>=mode=probe"
#   powershell ... -Scenario adversary -AdversaryJarRegex '<runner-regex>' `
#       -AdversaryJvmArgPrefixes '<arg-prefix1,arg-prefix2>' -ExtraJvmArgs "<runner-jvm-arg>"
#
# Exit codes: 0 = launched + monitored (and PASS checks met), 1 = setup/monitor failure.
#
# IMPORTANT: run it with file redirection, NOT through a PowerShell pipeline:
#   powershell -NoProfile -ExecutionPolicy Bypass -File tools\mc-client-verify.ps1 ... > out.txt 2>&1
# The game process is launched via cmd.exe (no redirected pipes), so it no longer
# inherits the caller's stdout pipe; the wrapper still exits once the client is
# stopped. Only -KeepOpen intentionally leaves the game running.
#
# ASCII-only on purpose: Windows PowerShell 5.1 mis-parses non-ASCII .ps1 without BOM.
param(
    [ValidateSet('baseline', 'adversary', 'custom')]
    [string]$Scenario = 'baseline',
    [string]$ModJar = '',
    [ValidateSet('mod', 'external', 'none')]
    [string]$AgentMode = 'mod',
    [string]$NativeDll = '',
    [string]$NativeOptions = '',
    [string]$ExtraJvmArgs = '',
    # Acceptance fixture (tools/TrapFixture). When set, its jar is added as a
    # -javaagent so the fake death screen / screen pin / close-halt are active.
    [string]$FixtureJar = '',
    # Extra JVM args for the fixture run (default keeps the product defaults).
    [string]$FixtureJvmArgs = '',
    [string]$Env = '',
    [string]$QuickPlay = '',
    [int]$MonitorSec = 120,
    [int]$PostWorldSec = 75,
    [int]$HardTimeoutSec = 240,
    [int]$StallSec = 60,
    [string]$OutDir = '',
    [string]$LaunchBat = '',
    [string]$AdversaryJarRegex = '',
    [string]$AdversaryLogTokens = '',
    [string]$AdversaryJvmArgPrefixes = '',
    [switch]$KeepOpen,
    [switch]$NoRestore,
    [switch]$NoWatchdog,
    # Control-group A for the r285 NPE attribution: deploy NO star_sword jar at all.
    # Backup/restore discipline is unchanged (managed star_sword files are still
    # backed up and restored); only the deploy step is skipped and existing
    # star_sword jars are removed for the duration of the run.
    [switch]$NoMod,
    # Static mixin registration coverage (tools/MixinCoverageTest.java). Runs before
    # every client launch so "new mixin not registered in MixinProbe.EXPECTED" fails
    # here instead of silently becoming a missing injection at runtime.
    [switch]$SkipMixinCoverage
)
$ErrorActionPreference = 'Stop'

# ---------------------------------------------------------------------------
# runner-supplied adversary declarations (no opponent name is hardcoded here)
# ---------------------------------------------------------------------------
$script:adversaryJarRegex = $AdversaryJarRegex.Trim()
if ($Scenario -eq 'adversary' -and -not $script:adversaryJarRegex) {
    throw '-Scenario adversary requires -AdversaryJarRegex (runner declares how to identify the adversary jar in mods/)'
}
if ($script:adversaryJarRegex) {
    try { [void]([regex]::new($script:adversaryJarRegex)) } catch {
        throw ('invalid -AdversaryJarRegex: ' + $_.Exception.Message)
    }
}
function Test-AdversaryName([string]$name) {
    if (-not $script:adversaryJarRegex) { return $false }
    return [bool]($name -match $script:adversaryJarRegex)
}
function Test-ManagedName([string]$name) {
    return [bool](($name -match '^star_sword') -or (Test-AdversaryName $name))
}
$adversaryLogTokenList = @()
if ($AdversaryLogTokens) {
    $adversaryLogTokenList = @(($AdversaryLogTokens -split ',') | ForEach-Object { $_.Trim() } | Where-Object { $_ })
}
$script:adversaryLogRegex = ''
if ($adversaryLogTokenList.Count -gt 0) {
    $script:adversaryLogRegex = (($adversaryLogTokenList | ForEach-Object { [regex]::Escape($_) }) -join '|')
}
$timelineBasePattern = 'star_sword|StarSword|ss-agent|MixinConfig|self.?restart|BootstrapLauncher'
$debugBasePattern = 'star_sword|StarSword'
if ($script:adversaryLogRegex) {
    $timelineBasePattern = $timelineBasePattern + '|' + $script:adversaryLogRegex
    $debugBasePattern = $debugBasePattern + '|' + $script:adversaryLogRegex
}
$script:timelineRegex = $timelineBasePattern
$script:debugTimelineRegex = $debugBasePattern
$adversaryJvmArgPrefixList = @()
if ($AdversaryJvmArgPrefixes) {
    $adversaryJvmArgPrefixList = @(($AdversaryJvmArgPrefixes -split ',') | ForEach-Object { $_.Trim() } | Where-Object { $_ })
}

# ---------------------------------------------------------------------------
# paths
# ---------------------------------------------------------------------------
$repoRoot = (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
$gameDir = Join-Path $env:APPDATA '.minecraft\versions\1.20.1-Forge'
$modsDir = Join-Path $gameDir 'mods'
$latestLog = Join-Path $gameDir 'logs\latest.log'
$debugLog = Join-Path $gameDir 'logs\debug.log'
$modLog = Join-Path $gameDir 'logs\star_sword_mod_1785589476.log'
$nativeLog = Join-Path $gameDir 'logs\star_sword_jvmti.log'
$agentLog = Join-Path $gameDir 'logs\starsword-agent.log'
$jdk = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
if (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe')) { $jdk = $env:JAVA_HOME }
$java = Join-Path $jdk 'bin\java.exe'
$attachClasses = Join-Path $repoRoot 'tools\jvmti-attach\build\classes'
$ts = Get-Date -Format 'yyyyMMdd-HHmmss'
$runMarker = 'star_sword.verify.run=' + $ts

# Static registration gate: MixinProbe.EXPECTED must cover every handler in the
# mixin sources, and every @Inject mixin must be declared in mixins.json.
# Runs before the (expensive) client launch; a missing registration fails fast.
function Invoke-MixinCoverageCheck {
    if ($SkipMixinCoverage) { Log 'mixin coverage: skipped (-SkipMixinCoverage)'; return }
    $source = Join-Path $repoRoot 'tools\MixinCoverageTest.java'
    $outDir = Join-Path $repoRoot 'build\tools-test'
    $javac = Join-Path $jdk 'bin\javac.exe'
    if (-not (Test-Path -LiteralPath $source)) { throw ('MixinCoverageTest.java not found: ' + $source) }
    New-Item -ItemType Directory -Force -Path $outDir | Out-Null
    & $javac -encoding UTF-8 -d $outDir $source
    if ($LASTEXITCODE -ne 0) { throw 'MixinCoverageTest compile failed' }
    $output = & $java -cp $outDir MixinCoverageTest $repoRoot 2>&1
    $text = ($output | Out-String)
    Write-Output $text
    if ($LASTEXITCODE -ne 0 -or $text -notmatch 'MIXIN COVERAGE OK') {
        throw 'MixinCoverageTest FAILED (mixin registration coverage is incomplete)'
    }
    Log 'mixin coverage: OK'
}

function Resolve-LaunchBat([string]$explicit) {
    if ($explicit) {
        if (-not (Test-Path -LiteralPath $explicit)) { throw "launch.bat not found: $explicit" }
        return (Resolve-Path -LiteralPath $explicit).Path
    }
    $desktop = Join-Path $env:USERPROFILE 'Desktop'
    $found = @(Get-ChildItem -Path $desktop -Recurse -Depth 4 -Filter 'launch.bat' -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending)
    if ($found.Count -eq 0) { throw "no launch.bat found under $desktop (pass -LaunchBat)" }
    return $found[0].FullName
}

function Resolve-ModJar([string]$explicit) {
    if ($explicit) {
        if (-not (Test-Path -LiteralPath $explicit)) { throw "mod jar not found: $explicit" }
        return (Resolve-Path -LiteralPath $explicit).Path
    }
    $dist = @(Get-ChildItem -LiteralPath (Join-Path $repoRoot 'dist') -Filter 'star_sword_mod-*.JAR' -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending)
    if ($dist.Count -eq 0) { throw 'no dist/star_sword_mod-*.JAR; run: gradlew distJar' }
    return $dist[0].FullName
}

function Resolve-NativeDll([string]$explicit) {
    if ($explicit) {
        if (-not (Test-Path -LiteralPath $explicit)) { throw "native dll not found: $explicit" }
        return (Resolve-Path -LiteralPath $explicit).Path
    }
    $candidates = @(
        (Join-Path $repoRoot 'build\generated\nativeResources\starsword\native\win-x64\starsword_jvmti.dll'),
        (Join-Path $env:LOCALAPPDATA 'native-toolchain\out\starsword_jvmti\starsword_jvmti.dll')
    )
    foreach ($c in $candidates) { if (Test-Path -LiteralPath $c) { return $c } }
    throw 'native dll not found; build native/starsword_jvmti or pass -NativeDll'
}

function Split-CmdLine([string]$line) {
    $list = New-Object System.Collections.Generic.List[string]
    $sb = New-Object System.Text.StringBuilder
    $inQ = $false; $has = $false
    for ($i = 0; $i -lt $line.Length; $i++) {
        $c = $line[$i]
        if ($c -eq '"') { $inQ = -not $inQ; $has = $true; continue }
        if (-not $inQ -and [char]::IsWhiteSpace($c)) {
            if ($has) { $list.Add($sb.ToString()); [void]$sb.Clear(); $has = $false }
            continue
        }
        [void]$sb.Append($c); $has = $true
    }
    if ($has) { $list.Add($sb.ToString()) }
    return ,$list.ToArray()
}

function Log([string]$message) {
    $line = '[' + (Get-Date -Format 'HH:mm:ss.fff') + '] ' + $message
    if ($script:progressFile) {
        try {
            [IO.File]::AppendAllText($script:progressFile, $line + "`r`n", (New-Object System.Text.UTF8Encoding($false)))
        } catch { }
    }
    Write-Output $line
}

# Fail fast before backup/launch: registration coverage is a static property.
Invoke-MixinCoverageCheck

# Full read through a shared handle (small files / snapshots).
function Read-Share([string]$path) {
    try {
        $fs = New-Object System.IO.FileStream($path, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read,
            ([System.IO.FileShare]::ReadWrite -bor [System.IO.FileShare]::Delete))
        $sr = New-Object System.IO.StreamReader($fs, [System.Text.Encoding]::UTF8)
        $text = $sr.ReadToEnd(); $sr.Close(); $fs.Close(); return $text
    } catch { return $null }
}

# Bounded tail read: only the last MaxBytes of a possibly huge, growing log.
function Read-Tail([string]$path, [int]$maxBytes = 262144) {
    try {
        $fs = New-Object System.IO.FileStream($path, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read,
            ([System.IO.FileShare]::ReadWrite -bor [System.IO.FileShare]::Delete))
        try {
            $len = $fs.Length
            if ($len -gt $maxBytes) { [void]$fs.Seek($len - $maxBytes, [System.IO.SeekOrigin]::Begin) }
            $sr = New-Object System.IO.StreamReader($fs, [System.Text.Encoding]::UTF8)
            $text = $sr.ReadToEnd()
            $sr.Close()
            return $text
        } finally { $fs.Close() }
    } catch { return $null }
}

# Client java processes belonging to this run: BootstrapLauncher cmdline OR our marker.
function Get-GameJava([string]$marker, [datetime]$since) {
    $list = @()
    try {
        $procs = @(Get-CimInstance Win32_Process -Filter "Name='java.exe'" -OperationTimeoutSec 10 -ErrorAction SilentlyContinue)
    } catch { return $list }
    foreach ($p in $procs) {
        $cmd = $p.CommandLine
        if (-not $cmd) { continue }
        # never count our own external attach watcher / helper java as the game client
        if ($cmd -match 'StarSwordAttach|starsword\.attach|--wait-target') { continue }
        $hit = ($cmd -match 'BootstrapLauncher')
        if (-not $hit -and $marker -and $cmd.Contains($marker)) { $hit = $true }
        if (-not $hit) { continue }
        $ct = $null
        try { $ct = [datetime]$p.CreationDate } catch { $ct = $null }
        if ($ct -and $since -and $ct -lt $since) { continue }
        $list += [pscustomobject]@{ Id = [int]$p.ProcessId; Creation = $ct; CommandLine = $cmd }
    }
    return $list
}

function Stop-ClientProcesses([string]$marker) {
    $killed = 0
    try {
        $procs = @(Get-CimInstance Win32_Process -Filter "Name='java.exe'" -OperationTimeoutSec 10 -ErrorAction SilentlyContinue)
    } catch { $procs = @() }
    foreach ($p in $procs) {
        $cmd = $p.CommandLine
        if (-not $cmd) { continue }
        if ($cmd -match 'StarSwordAttach|starsword\.attach|--wait-target') { continue }
        if ($cmd -match 'BootstrapLauncher' -or ($marker -and $cmd.Contains($marker))) {
            [void](Log ('kill client java pid=' + $p.ProcessId))
            try { Stop-Process -Id $p.ProcessId -Force -ErrorAction SilentlyContinue; $killed++ } catch { }
        }
    }
    if ($script:cmdPid) {
        try { Stop-Process -Id $script:cmdPid -Force -ErrorAction SilentlyContinue } catch { }
    }
    return $killed
}

function Kill-LeftoverJava() {
    $n = Stop-ClientProcesses ''
    if ($n -gt 0) { Log "killed $n leftover game java process(es)" }
    Start-Sleep -Seconds 2
}

# Parse a leading "[HH:MM:SS]" log timestamp into today's DateTime (null if absent).
function Parse-LogTime([string]$line) {
    $m = [regex]::Match($line, '^\[(\d{2}):(\d{2}):(\d{2})\]')
    if (-not $m.Success) { return $null }
    try {
        $now = Get-Date
        return $now.Date.AddHours([int]$m.Groups[1].Value).AddMinutes([int]$m.Groups[2].Value).AddSeconds([int]$m.Groups[3].Value)
    } catch { return $null }
}

function Get-EpochSec { return [int]([DateTime]::UtcNow - (Get-Date '1970-01-01')).TotalSeconds }

# ---------------------------------------------------------------------------
# setup
# ---------------------------------------------------------------------------
if (-not (Test-Path -LiteralPath $gameDir)) { throw "game dir not found: $gameDir" }
$launchBat = Resolve-LaunchBat $LaunchBat
if ($NoMod) {
    $modJar = ''
    $jarVersion = ''
    $deployedJar = ''
} else {
    $modJar = Resolve-ModJar $ModJar
    $jarVersion = [IO.Path]::GetFileNameWithoutExtension([IO.Path]::GetFileName($modJar)) -replace '^star_sword_mod-', ''
    $deployedJar = Join-Path $modsDir ('star_sword_mod-' + $jarVersion + '.JAR')
}
Log ('runMarker=' + $runMarker + ' monitorSec=' + $MonitorSec + ' postWorldSec=' + $PostWorldSec + ' hardTimeoutSec=' + $HardTimeoutSec + ' stallSec=' + $StallSec)
if (-not $OutDir) { $OutDir = Join-Path 'C:\mcv\client\evidence' ($ts + '-' + $Scenario) }
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$script:progressFile = Join-Path $OutDir 'progress.log'
[IO.File]::WriteAllText($script:progressFile, '', (New-Object System.Text.UTF8Encoding($false)))
$monitorWindowEnd = (Get-Date).AddSeconds($MonitorSec)
$hardWindowEnd = (Get-Date).AddSeconds($MonitorSec + $HardTimeoutSec)
Log ('monitor window: starts now, soft end ~' + $monitorWindowEnd.ToString('HH:mm:ss') + ', hard end ~' + $hardWindowEnd.ToString('HH:mm:ss'))
$script:doneFlag = Join-Path $OutDir 'done.flag'
$script:cmdPid = 0
$clientStdout = Join-Path $OutDir 'client.stdout.log'
$clientStderr = Join-Path $OutDir 'client.stderr.log'
$launcherPath = Join-Path $OutDir 'launch-client.cmd'
$exitCodePath = Join-Path $OutDir 'client.exitcode.txt'

Log "scenario=$Scenario agentMode=$AgentMode modJar=$modJar"
Log "launchBat=$launchBat"
Log "gameDir=$gameDir outDir=$OutDir"
Log "runMarker=$runMarker monitorSec=$MonitorSec postWorldSec=$PostWorldSec hardTimeoutSec=$HardTimeoutSec"

Kill-LeftoverJava

$backupDir = Join-Path 'C:\mcv\mods-archive' ('mc-client-verify-' + $ts)
New-Item -ItemType Directory -Force -Path $backupDir | Out-Null
$state = @(Get-ChildItem -LiteralPath $modsDir -File | Where-Object { Test-ManagedName $_.Name })
foreach ($f in $state) { Copy-Item -LiteralPath $f.FullName -Destination (Join-Path $backupDir $f.Name) -Force }
[IO.File]::WriteAllText((Join-Path $backupDir 'mods-state.txt'),
    (($state | ForEach-Object { $_.Name }) -join "`r`n"), (New-Object System.Text.UTF8Encoding($false)))
Log "backup: $backupDir ($($state.Count) files)"
if (-not $script:adversaryJarRegex) {
    Log 'backup: no -AdversaryJarRegex given -> only star_sword files are managed'
}

# deploy our mod jar as <name>.JAR (uppercase extension: hides it from the
# case-sensitive mods-folder scan some third-party mods use; Forge itself lowercases
# before matching).
@(Get-ChildItem -LiteralPath $modsDir -File | Where-Object { $_.Name -match '^star_sword_mod-' }) |
    ForEach-Object { Remove-Item -LiteralPath $_.FullName -Force; Log "deploy: removed $($_.Name)" }
if ($NoMod) {
    Log 'deploy: -NoMod -> no star_sword jar deployed (control group A)'
} else {
    Copy-Item -LiteralPath $modJar -Destination $deployedJar -Force
    Log "deploy: copied $(Split-Path -Leaf $modJar) -> $(Split-Path -Leaf $deployedJar)"
}

if ($Scenario -ne 'custom') {
    $adv = @(Get-ChildItem -LiteralPath $modsDir -File | Where-Object { Test-AdversaryName $_.Name })
    if ($Scenario -eq 'baseline') {
        foreach ($f in $adv) {
            if ($f.Name -match '\.jar$') {
                $bakName = $f.Name + '.bak_clientverify'
                # A previous crashed run may have left the .bak copy behind; renaming
                # onto it fails with "file already exists" and aborts the whole run.
                if (Test-Path -LiteralPath (Join-Path $modsDir $bakName)) {
                    Remove-Item -LiteralPath (Join-Path $modsDir $bakName) -Force
                    Log "deploy: removed stale $bakName"
                }
                Rename-Item -LiteralPath $f.FullName -NewName $bakName -Force
                Log "deploy: adversary disabled ($($f.Name))"
            }
        }
    } elseif ($Scenario -eq 'adversary') {
        $active = @($adv | Where-Object { $_.Name -match '\.jar$' })
        if ($active.Count -eq 0) {
            $bak = @($adv | Select-Object -First 1)
            if ($bak.Count -gt 0) {
                $newName = ($bak[0].Name -replace '\.bak.*$', '')
                Rename-Item -LiteralPath $bak[0].FullName -NewName $newName -Force
                Log "deploy: adversary enabled ($newName)"
            } else { Log 'deploy: WARNING adversary jar not present, -Scenario adversary runs without it' }
        }
    }
}
$modsNow = @(Get-ChildItem -LiteralPath $modsDir -File | Where-Object { Test-ManagedName $_.Name } | ForEach-Object { $_.Name })
Log ('mods now: ' + ($modsNow -join ' | '))

# ---------------------------------------------------------------------------
# launch argument line
# ---------------------------------------------------------------------------
$raw = [IO.File]::ReadAllText($launchBat)
$line = $raw.Trim().TrimStart([char]0xFEFF)
$tokens = Split-CmdLine $line
$javaFromBat = $tokens[0].Replace('\\', '\')
if (Test-Path -LiteralPath $javaFromBat) { $java = $javaFromBat }

$av = New-Object System.Collections.Generic.List[string]
# NOTE: no adversary-specific JVM flag is injected here. Experiment flags (e.g. an
# adversary restart-suppression marker) are runner-supplied through -ExtraJvmArgs.
$av.Add('-D' + $runMarker)
if ($AgentMode -eq 'none') { $av.Add('-Dstar_sword.poc.agent=0') }
if ($ExtraJvmArgs) { foreach ($x in (Split-CmdLine $ExtraJvmArgs)) { $av.Add($x) } }
if ($FixtureJar) {
    $fixturePath = $FixtureJar
    if (-not [System.IO.Path]::IsPathRooted($fixturePath)) { $fixturePath = Join-Path $repoRoot $fixturePath }
    if (-not (Test-Path -LiteralPath $fixturePath)) { throw ('fixture jar not found: ' + $fixturePath) }
    $av.Add('-javaagent:' + (Resolve-Path -LiteralPath $fixturePath).Path)
    Log ('fixture: -javaagent:' + $fixturePath)
    if ($FixtureJvmArgs) { foreach ($x in (Split-CmdLine $FixtureJvmArgs)) { $av.Add($x) } }
}
for ($i = 1; $i -lt $tokens.Count; $i++) {
    $t = $tokens[$i]
    # Drop only stale CHANNEL switches from previous experiments; keep unrelated
    # -Dstar_sword.* flags from launch.bat (e.g. -Dstar_sword.log=true drives dev logging).
    if ($t -match '^-Dstar_sword\.(poc\.agent|native\.(lib|dir|options)|agent\.channel|poc\.hooks)(=|$)') { continue }
    $dropAdversaryArg = $false
    foreach ($p in $adversaryJvmArgPrefixList) {
        if ($t.StartsWith($p, [System.StringComparison]::OrdinalIgnoreCase)) { $dropAdversaryArg = $true; break }
    }
    if ($dropAdversaryArg -or $t -like '-javaagent:*' -or $t -like '-agentpath:*') { continue }
    if ($t -eq '--accessToken') { $av.Add($t); $av.Add('0'); $i = $i + 2; continue }
    if ($t -like '${*}') { $av.Add('0'); continue }
    $av.Add($t)
}
if ($QuickPlay) { $av.Add('--quickPlaySingleplayer'); $av.Add($QuickPlay) }
$spArgs = New-Object System.Collections.Generic.List[string]
foreach ($a in $av) { if ($a -match '\s') { $spArgs.Add('"' + $a + '"') } else { $spArgs.Add($a) } }
$argString = $spArgs -join ' '
[IO.File]::WriteAllText((Join-Path $OutDir 'launch-args.txt'), $argString, (New-Object System.Text.UTF8Encoding($false)))
Log "launch: java=$java quickPlay=$QuickPlay argsLen=$($argString.Length)"

# ---------------------------------------------------------------------------
# generated cmd launcher: gives the client plain file stdio handles and applies -Env
# ---------------------------------------------------------------------------
$launcherLines = New-Object System.Collections.Generic.List[string]
$launcherLines.Add('@echo off')
$launcherLines.Add('setlocal')
$envApplied = @()
if ($Env) {
    foreach ($pair in ($Env -split ';')) {
        $pair = $pair.Trim()
        if (-not $pair) { continue }
        $eq = $pair.IndexOf('=')
        if ($eq -le 0) { Log "env: WARNING ignoring '$pair' (expected NAME=VALUE)"; continue }
        $name = $pair.Substring(0, $eq).Trim()
        $value = $pair.Substring($eq + 1).Trim()
        $value = $value.Replace('%', '%%')
        $launcherLines.Add('set "' + $name + '=' + $value + '"')
        $envApplied += $name
    }
}
$cmdArgs = $argString.Replace('%', '%%')
$launcherLines.Add('"' + $java + '" ' + $cmdArgs + ' > "' + $clientStdout + '" 2> "' + $clientStderr + '"')
$launcherLines.Add('echo %ERRORLEVEL% > "' + $exitCodePath + '"')
[IO.File]::WriteAllText($launcherPath, (($launcherLines -join "`r`n") + "`r`n"), [Text.Encoding]::Default)
Log ('launcher: ' + $launcherPath + ' envApplied=[' + ($envApplied -join ',') + ']')

# ---------------------------------------------------------------------------
# optional external early attach (started BEFORE the client)
# ---------------------------------------------------------------------------
$attachProc = $null
if ($AgentMode -eq 'external') {
    $dll = Resolve-NativeDll $NativeDll
    if (-not (Test-Path (Join-Path $attachClasses 'starsword\attach\StarSwordAttach.class'))) {
        throw "attach classes missing ($attachClasses); run: cmd /c tools\jvmti-attach\build.cmd"
    }
    $opts = $NativeOptions
    if (-not $opts) { $opts = 'log=' + (Join-Path $OutDir 'agent.log') }
    $attachLog = Join-Path $OutDir 'attach.log'
    $attachArgs = @('-cp', $attachClasses, 'starsword.attach.StarSwordAttach',
        '--match', 'BootstrapLauncher', '--wait-target', '180', '--interval', '200',
        '--timeout', '180', '--lib', $dll, '--lib-options', $opts, '--log', $attachLog)
    $attachProc = Start-Process -FilePath $java -ArgumentList $attachArgs -NoNewWindow -PassThru `
        -RedirectStandardOutput (Join-Path $OutDir 'attach.stdout.log') `
        -RedirectStandardError (Join-Path $OutDir 'attach.stderr.log')
    Log "external attach watcher pid=$($attachProc.Id) dll=$dll"
}

# ---------------------------------------------------------------------------
# generated watchdog (independent process; last-resort cleanup)
# ---------------------------------------------------------------------------
$watchdogPath = Join-Path $OutDir 'watchdog.ps1'
if (-not $NoWatchdog) {
    $wdBody = @'
$ErrorActionPreference = 'SilentlyContinue'
$MonitorPid = @@MONITORPID@@
$OutDir = @@OUTDIR@@
$BackupDir = @@BACKUPDIR@@
$ModsDir = @@MODSDIR@@
$DoneFlag = @@DONEFLAG@@
$Marker = @@MARKER@@
$DeadlineSec = @@DEADLINESEC@@
$KeepOpen = @@KEEPOPEN@@
$NoRestore = @@NORESTORE@@
$AdvRegex = @@ADVERSARYREGEX@@

function Test-ManagedWatchdogName([string]$name) {
    if ($name -match '^star_sword_mod-') { return $true }
    if ($AdvRegex -and ($name -match $AdvRegex)) { return $true }
    return $false
}

$wdLog = Join-Path $OutDir 'watchdog.log'
function WLog([string]$m) {
    try { [IO.File]::AppendAllText($wdLog, ('[' + (Get-Date -Format 'HH:mm:ss.fff') + '] ' + $m + "`r`n"), (New-Object System.Text.UTF8Encoding($false))) } catch { }
}
WLog ('watchdog start pid=' + $PID + ' monitorPid=' + $MonitorPid + ' deadlineSec=' + $DeadlineSec)
$wdStart = Get-Date
$reason = ''
while ($true) {
    if (Test-Path -LiteralPath $DoneFlag) { WLog 'done flag seen -> watchdog exit'; exit 0 }
    $mon = Get-Process -Id $MonitorPid -ErrorAction SilentlyContinue
    if (-not $mon) { $reason = 'monitor-died'; WLog 'monitor process is gone'; break }
    if (((Get-Date) - $wdStart).TotalSeconds -gt $DeadlineSec) { $reason = 'deadline'; WLog 'watchdog deadline exceeded'; break }
    Start-Sleep -Seconds 3
}
WLog ('cleanup reason=' + $reason)
if (Get-Process -Id $MonitorPid -ErrorAction SilentlyContinue) {
    WLog 'stopping monitor process'
    Stop-Process -Id $MonitorPid -Force
    Start-Sleep -Seconds 2
}
$procs = @(Get-CimInstance Win32_Process -Filter "Name='java.exe'" -OperationTimeoutSec 10 -ErrorAction SilentlyContinue)
foreach ($p in $procs) {
    $cmd = $p.CommandLine
    if (-not $cmd) { continue }
    if ($cmd -match 'BootstrapLauncher' -or ($Marker -and $cmd.Contains($Marker))) {
        WLog ('kill client java pid=' + $p.ProcessId)
        Stop-Process -Id $p.ProcessId -Force
    }
}
Start-Sleep -Seconds 3
if (-not $KeepOpen -and -not $NoRestore) {
    if (Test-Path -LiteralPath $BackupDir) {
        try {
            Get-ChildItem -LiteralPath $ModsDir -File | Where-Object { Test-ManagedWatchdogName $_.Name } | ForEach-Object { Remove-Item -LiteralPath $_.FullName -Force }
            Get-ChildItem -LiteralPath $BackupDir -File | Where-Object { $_.Name -ne 'mods-state.txt' } | ForEach-Object { Copy-Item -LiteralPath $_.FullName -Destination (Join-Path $ModsDir $_.Name) -Force }
            WLog 'mods folder restored'
        } catch { WLog ('restore failed: ' + $_.Exception.Message) }
    }
}
try {
    [IO.File]::WriteAllText((Join-Path $OutDir 'watchdog-fired.txt'),
        ($reason + ' at ' + (Get-Date -Format 'yyyy-MM-dd HH:mm:ss') + "`r`n"), (New-Object System.Text.UTF8Encoding($false)))
} catch { }
WLog 'watchdog exit'
exit 2
'@
    $wdBody = $wdBody.Replace('@@MONITORPID@@', ([string]$PID))
    $wdBody = $wdBody.Replace('@@OUTDIR@@', ("'" + $OutDir.Replace("'", "''") + "'"))
    $wdBody = $wdBody.Replace('@@BACKUPDIR@@', ("'" + $backupDir.Replace("'", "''") + "'"))
    $wdBody = $wdBody.Replace('@@MODSDIR@@', ("'" + $modsDir.Replace("'", "''") + "'"))
    $wdBody = $wdBody.Replace('@@DONEFLAG@@', ("'" + $script:doneFlag.Replace("'", "''") + "'"))
    $wdBody = $wdBody.Replace('@@MARKER@@', ("'" + $runMarker.Replace("'", "''") + "'"))
    $wdBody = $wdBody.Replace('@@DEADLINESEC@@', ([string]($MonitorSec + $HardTimeoutSec + 180)))
    $wdBody = $wdBody.Replace('@@KEEPOPEN@@', $(if ($KeepOpen) { '$true' } else { '$false' }))
    $wdBody = $wdBody.Replace('@@NORESTORE@@', $(if ($NoRestore) { '$true' } else { '$false' }))
    $wdBody = $wdBody.Replace('@@ADVERSARYREGEX@@', ("'" + $script:adversaryJarRegex.Replace("'", "''") + "'"))
    [IO.File]::WriteAllText($watchdogPath, $wdBody, (New-Object System.Text.UTF8Encoding($false)))
}

# ---------------------------------------------------------------------------
# run: launch, monitor, evidence, cleanup (all inside try/finally)
# ---------------------------------------------------------------------------
$tStart = Get-Date
$deadline = $tStart.AddSeconds($MonitorSec + $HardTimeoutSec)
$verdict = '(not run)'
$summaryWritten = $false
$exitCode = $null
$exited = $false
$forcedTimeout = $false
$fatal = $false
$pass = $false
$inWorld = $false
$inWorldAt = $null
$worldLine = ''
$winHandle = 0
$javaTimeline = New-Object System.Collections.Generic.List[string]
$seenPids = @{}
$restartDetected = $false
$restartPid = 0
$nativeLines = @()
$channelLines = @()
$hybridLines = @()
$helperLines = @()
$overlaySeen = $false
$classDumpDirs = @()
$classDumpKept = @()
$classDumpDir = $null
$latestSnapshot = ''
$ltStamp = [datetime]::MinValue
$modStamp = [datetime]::MinValue
$nativeStamp = [datetime]::MinValue
$agentStamp = [datetime]::MinValue
$debugStamp = [datetime]::MinValue
$debugTail = ''
$loopIterations = 0
$loopEndReason = 'not-started'
$watchdogProc = $null
$softDeadline = $tStart.AddSeconds($MonitorSec)
$ltLastWrite = [datetime]::MinValue
$emptyPolls = 0
$stalled = $false
$nextBeat = $tStart.AddSeconds(10)

try {
    if (-not $NoWatchdog) {
        $watchdogProc = Start-Process -FilePath 'powershell' -ArgumentList @('-NoProfile', '-ExecutionPolicy', 'Bypass', '-File', $watchdogPath) -PassThru -WindowStyle Hidden
        Log "watchdog pid=$($watchdogProc.Id) file=$watchdogPath"
    }

    # ---- launch client through generated cmd launcher ----
    $cmdProc = Start-Process -FilePath 'cmd.exe' -ArgumentList @('/c', ('"' + $launcherPath + '"')) -WorkingDirectory $gameDir -PassThru -WindowStyle Hidden
    $script:cmdPid = $cmdProc.Id
    Log "client launcher cmd pid=$($cmdProc.Id)"

    # wait until the game java shows up (up to 60 s)
    $firstPid = 0
    $waitStart = Get-Date
    while (((Get-Date) - $waitStart).TotalSeconds -lt 60 -and $firstPid -eq 0) {
        $found = @(Get-GameJava $runMarker $tStart.AddSeconds(-10))
        if ($found.Count -gt 0) { $firstPid = $found[0].Id; break }
        if ($cmdProc.HasExited -and -not (Test-Path -LiteralPath $exitCodePath)) {
            Log 'launcher cmd exited before a game java appeared'
            break
        }
        Start-Sleep -Milliseconds 500
    }
    Log "client pid=$firstPid started (+$([int](((Get-Date) - $tStart).TotalSeconds))s)"
    if ($firstPid -eq 0) { throw 'client java process never appeared (see client.stderr.log)' }

    # ---- monitor loop ----
    while ($true) {
        $loopIterations++
        $iterStart = Get-Date
        $now = Get-Date
        if ($now -ge $deadline) {
            $forcedTimeout = $true
            $loopEndReason = 'HARD-TIMEOUT (MonitorSec+HardTimeoutSec exceeded)'
            Log "HARD TIMEOUT at +$([int](($now - $tStart).TotalSeconds))s -> forced break"
            break
        }
        if ($now -ge $softDeadline) {
            $loopEndReason = 'monitor window elapsed (MonitorSec)'
            Log "monitor window done at +$([int](($now - $tStart).TotalSeconds))s"
            break
        }
        try {
            # java process tracking / self-restart and exit detection
            $procs = @(Get-GameJava $runMarker $tStart.AddSeconds(-10))
            foreach ($p in $procs) {
                if (-not $seenPids.ContainsKey($p.Id)) {
                    $seenPids[$p.Id] = $true
                    $delta = if ($p.Creation) { [int](($p.Creation - $tStart).TotalSeconds) } else { -1 }
                    $line = "pid=$($p.Id) creationDelta=${delta}s"
                    $javaTimeline.Add("+$([int]((Get-Date) - $tStart).TotalSeconds)s first-seen $line")
                    if ($restartDetected -eq $false -and $p.Id -ne $firstPid -and $javaTimeline.Count -gt 1) {
                        $restartDetected = $true
                        $restartPid = $p.Id
                        Log "SELF-RESTART signal: new game java pid=$($p.Id) (+$([int]((Get-Date) - $tStart).TotalSeconds)s)"
                    }
                    Log "game java seen $line"
                }
            }
            if ($procs.Count -eq 0 -and $seenPids.Count -gt 0) {
                # debounce: an adversary self-restart can briefly leave zero matching processes
                $emptyPolls++
                if ($emptyPolls -ge 5) {
                    $exited = $true
                    if (Test-Path -LiteralPath $exitCodePath) {
                        $ec = Read-Share $exitCodePath
                        if ($ec) { $ec = $ec.Trim(); if ($ec -match '^-?\d+$') { $exitCode = [int]$ec } }
                    }
                    $loopEndReason = "CLIENT EXITED exit=$exitCode"
                    Log "client exited code=$exitCode at +$([int](((Get-Date) - $tStart).TotalSeconds))s"
                    break
                }
            } else {
                $emptyPolls = 0
            }
            # window handle (from the first still-alive pid)
            if ($winHandle -eq 0) {
                foreach ($p in $procs) {
                    try {
                        $gp = Get-Process -Id $p.Id -ErrorAction SilentlyContinue
                        if ($gp -and $gp.MainWindowHandle -ne 0) {
                            $winHandle = $gp.MainWindowHandle
                            Log "MainWindowHandle=$winHandle at +$([int](((Get-Date) - $tStart).TotalMilliseconds))ms"
                            break
                        }
                    } catch { }
                }
            }
            # latest.log tail (bounded, cached by LastWriteTime)
            $lt = $null
            if (Test-Path -LiteralPath $latestLog) {
                $fi = Get-Item -LiteralPath $latestLog -ErrorAction SilentlyContinue
                if ($fi) {
                    $ltLastWrite = $fi.LastWriteTime
                    if ($fi.LastWriteTime -gt $ltStamp) {
                        $ltStamp = $fi.LastWriteTime
                        $lt = Read-Tail $latestLog 262144
                    }
                }
            }
            if ($lt) {
                if (-not $inWorld) {
                    foreach ($pat in @('Starting integrated minecraft server', 'Joining world', 'Done \(', 'Time elapsed:')) {
                        $mm = [regex]::Match($lt, '(?m)^.*' + $pat + '.*$')
                        if ($mm.Success) {
                            $when = Parse-LogTime $mm.Value.Trim()
                            # reject stale lines: latest.log may still hold the previous
                            # session until the client rotates it, so the line timestamp
                            # itself must be at/after this launch. When the timestamp is
                            # missing/unparseable we must NOT accept the line: an old log
                            # left over from the previous session would otherwise be a
                            # false-positive "in-world at +1s" (see 2026-12-09 Phase 2 A).
                            if (-not $when) { continue }
                            if ($when -lt $tStart.AddSeconds(-10)) { continue }
                            $inWorld = $true; $inWorldAt = Get-Date; $worldLine = $mm.Value.Trim()
                            Log "in-world detected at +$([int](((Get-Date) - $tStart).TotalSeconds))s :: $worldLine"
                            break
                        }
                    }
                }
                if ([regex]::IsMatch($lt, 'onRenderGuiOverlay|onClientTick')) { $overlaySeen = $true }
            }
            # mod log tail
            if (Test-Path -LiteralPath $modLog) {
                $fi = Get-Item -LiteralPath $modLog -ErrorAction SilentlyContinue
                if ($fi -and $fi.LastWriteTime -gt $modStamp) {
                    $modStamp = $fi.LastWriteTime
                    $mt = Read-Tail $modLog 262144
                    if ($mt) {
                        $tail = @(($mt -split "`r?`n") | Select-Object -Last 400)
                        $channelLines = @($tail | Where-Object { $_ -match '\[agent\]|NATIVE|helper|channel' } | Select-Object -Last 10)
                        $hybridLines = @($tail | Where-Object { $_ -match 'hybrid' } | Select-Object -Last 5)
                    }
                }
            }
            # native log tail
            if (Test-Path -LiteralPath $nativeLog) {
                $fi = Get-Item -LiteralPath $nativeLog -ErrorAction SilentlyContinue
                if ($fi -and $fi.LastWriteTime -gt $nativeStamp) {
                    $nativeStamp = $fi.LastWriteTime
                    $nt = Read-Tail $nativeLog 262144
                    if ($nt) {
                        $nativeLines = @(($nt -split "`r?`n") | Where-Object {
                                $_ -match 'event=agent\.start|agent\.ready|classes\.summary|patch\.apply|patch\.reject|patch\.reapply|watchdog'
                            } | Select-Object -Last 12)
                    }
                }
            }
            # java agent log tail
            if (Test-Path -LiteralPath $agentLog) {
                $fi = Get-Item -LiteralPath $agentLog -ErrorAction SilentlyContinue
                if ($fi -and $fi.LastWriteTime -gt $agentStamp) {
                    $agentStamp = $fi.LastWriteTime
                    $at = Read-Tail $agentLog 262144
                    if ($at) {
                        $helperLines = @(($at -split "`r?`n") | Where-Object {
                                $_ -match 'loaded via|ready|retransformed=|watchdog started|injection'
                            } | Select-Object -Last 10)
                    }
                }
            }
            # client stall detection: no latest.log write for too long before the world loads
            # (this is exactly the 2026-12-09 18:07 run-2 freeze pattern: game alive but logging dead)
            if (-not $inWorld -and $seenPids.Count -gt 0) {
                $stallRef = $tStart
                if ($ltLastWrite -gt $tStart) { $stallRef = $ltLastWrite }
                $stallFor = [int](((Get-Date) - $stallRef).TotalSeconds)
                if ($stallFor -gt $StallSec) {
                    $stalled = $true
                    $loopEndReason = 'CLIENT STALLED: latest.log no write for ' + $stallFor + 's'
                    Log ("CLIENT STALLED at +$([int](((Get-Date) - $tStart).TotalSeconds))s: latest.log last write " +
                        $stallRef.ToString('HH:mm:ss') + ' (' + $stallFor + 's ago)')
                    break
                }
            }
            if ($inWorld -and $inWorldAt -and ((Get-Date) - $inWorldAt).TotalSeconds -gt $PostWorldSec) {
                $loopEndReason = 'post-world window elapsed'
                break
            }
            # heartbeat: proves the monitor loop is alive (counter based, cannot be skipped
            # by jitter in the 2 s poll interval)
            if ((Get-Date) -ge $nextBeat) {
                $total = [int]((Get-Date) - $tStart).TotalSeconds
                $ltAge = if ($ltLastWrite -gt [datetime]::MinValue) { [int]((Get-Date) - $ltLastWrite).TotalSeconds } else { -1 }
                Log ("monitor +$($total)s iter=$loopIterations pids=$($procs.Count) restart=$restartDetected inWorld=$inWorld latestLogAgeSec=$ltAge nativeLines=$($nativeLines.Count) helperLines=$($helperLines.Count)")
                $nextBeat = (Get-Date).AddSeconds(10)
            }
            # per-iteration slow-op warning
            $dur = [int](((Get-Date) - $iterStart).TotalMilliseconds)
            if ($dur -gt 5000) { Log "monitor iteration $loopIterations slow: ${dur}ms" }
        } catch {
            Log "monitor iteration error (continuing): $($_.Exception.Message)"
        }
        Start-Sleep -Seconds 2
    }
    if (-not $loopEndReason) { $loopEndReason = 'monitor window elapsed' }
    Log ('monitor loop end: ' + $loopEndReason)

    # final process state
    $finalProcs = @(Get-GameJava $runMarker $tStart.AddSeconds(-10))
    if ($finalProcs.Count -eq 0 -and -not $exited) {
        $exited = $true
        if (Test-Path -LiteralPath $exitCodePath) {
            $ec = Read-Share $exitCodePath
            if ($ec) { $ec = $ec.Trim(); if ($ec -match '^-?\d+$') { $exitCode = [int]$ec } }
        }
    }
    if ($exited) {
        $verdict = "CLIENT EXITED exit=$exitCode"
    } elseif ($stalled) {
        $verdict = "CLIENT STALLED (no latest.log write for > ${StallSec}s; game process alive but frozen)"
    } else {
        $verdict = "CLIENT ALIVE at +$([int](((Get-Date) - $tStart).TotalSeconds))s"
    }
    Log $verdict
    Log "in-world=$inWorld :: $worldLine"
    Log "overlaySeen=$overlaySeen restartDetected=$restartDetected newPid=$restartPid hybridLines=$($hybridLines.Count) nativeLines=$($nativeLines.Count)"

    # -----------------------------------------------------------------------
    # evidence (snapshots are mtime-checked against tStart: files not written by
    # this session are recorded as stale and excluded from the verdict data)
    # -----------------------------------------------------------------------
    $snapshotLines = New-Object System.Collections.Generic.List[string]
    $snapSpecs = @(
        @{ Src = $modLog; Dst = 'modlog-snapshot.log'; Key = 'mod' },
        @{ Src = $nativeLog; Dst = 'native-snapshot.log'; Key = 'native' },
        @{ Src = $agentLog; Dst = 'java-agent-snapshot.log'; Key = 'agent' },
        @{ Src = $latestLog; Dst = 'latest-snapshot.log'; Key = 'latest' }
    )
    $snapFresh = @{ mod = $false; native = $false; agent = $false; latest = $false }
    $snapMtime = @{}
    $snapText = @{}
    foreach ($s in $snapSpecs) {
        $fresh = $false
        $mtime = [datetime]::MinValue
        $bytes = 0
        if (Test-Path -LiteralPath $s.Src) {
            try {
                $fi = Get-Item -LiteralPath $s.Src -ErrorAction SilentlyContinue
                if ($fi) { $mtime = $fi.LastWriteTime }
                $txt = Read-Share $s.Src
                if ($null -ne $txt -and $txt.Length -gt 0) {
                    $bytes = $txt.Length
                    $snapText[$s.Key] = $txt
                    [IO.File]::WriteAllText((Join-Path $OutDir $s.Dst), $txt, (New-Object System.Text.UTF8Encoding($false)))
                }
                if ($mtime -ge $tStart) { $fresh = $true }
                if ($s.Key -eq 'latest' -and $fresh) { $latestSnapshot = $txt }
            } catch { }
        }
        $snapFresh[$s.Key] = $fresh
        $snapMtime[$s.Key] = $mtime
        $snapState = if ($fresh) { 'fresh' } else { 'STALE (not written by this session, excluded from verdict data)' }
        $snapshotLines.Add('- ' + $s.Dst + ': ' + $snapState + ' mtime=' + $mtime.ToString('HH:mm:ss') + ' chars=' + $bytes)
    }
    if (-not $snapFresh['native']) { $nativeLines = @() }
    elseif ($snapText['native']) {
        # native log is append-only across runs: keep only lines written by this session
        $cutUtc = $tStart.ToUniversalTime().AddSeconds(-5).ToString('yyyy-MM-ddTHH:mm:ss')
        $nativeLines = @($nativeLines | Where-Object { if ($_ -match 'ts=(\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2})') { $Matches[1] -ge $cutUtc } else { $true } })
        $snapshotLines.Add('- native-snapshot.log: kept ' + $nativeLines.Count + ' line(s) newer than ' + $cutUtc + 'Z')
    }
    if (-not $snapFresh['agent']) { $helperLines = @() }
    if (-not $snapFresh['mod']) { $channelLines = @(); $hybridLines = @() }
    # debug.log tail (class-load timing evidence; the full file can be tens of MB)
    $debugFresh = $false
    if (Test-Path -LiteralPath $debugLog) {
        try {
            $dfi = Get-Item -LiteralPath $debugLog -ErrorAction SilentlyContinue
            if ($dfi -and $dfi.LastWriteTime -ge $tStart) { $debugFresh = $true }
            $debugTail = Read-Tail $debugLog 2097152
            if ($debugTail) { [IO.File]::WriteAllText((Join-Path $OutDir 'debug-tail-2mb.log'), $debugTail, (New-Object System.Text.UTF8Encoding($false))) }
        } catch { }
    }
    if (-not $debugFresh) { $debugTail = '' }
    foreach ($l in $snapshotLines) { Log $l }

    # ModLauncher classDump dirs created by this run (more than one -> self restart).
    # Every client launch creates exactly one new dir, so the cutoff is the launch time.
    $dumpRoots = @(Get-ChildItem -Path $env:TEMP -Directory -Filter 'classDump*' -ErrorAction SilentlyContinue |
        Where-Object { $_.CreationTime -ge $tStart.AddSeconds(-10) } | Sort-Object CreationTime)
    $classDumpDirs = @($dumpRoots | ForEach-Object { $_.FullName })
    if ($dumpRoots.Count -gt 0) {
        $classDumpDir = $dumpRoots[$dumpRoots.Count - 1].FullName
        $keep = @(
            'net.minecraft.world.entity.Entity.class',
            'net.minecraft.world.entity.LivingEntity.class',
            'net.minecraft.world.entity.player.Player.class',
            'net.minecraft.client.Minecraft.class',
            'net.minecraft.client.renderer.GameRenderer.class',
            'net.minecraft.client.gui.screens.Screen.class'
        )
        $dumpKeep = Join-Path $OutDir 'classDump'
        New-Item -ItemType Directory -Force -Path $dumpKeep | Out-Null
        foreach ($rel in $keep) {
            $src = Join-Path $classDumpDir $rel
            if (Test-Path -LiteralPath $src) {
                Copy-Item -LiteralPath $src -Destination (Join-Path $dumpKeep ([IO.Path]::GetFileName($rel))) -Force
                $classDumpKept += $rel
            }
        }
        Log "classDump: newest=$classDumpDir dirs=$($dumpRoots.Count) kept=$($classDumpKept.Count)"
    } else {
        Log 'classDump: none created after launch'
    }

    # timeline extraction (E1): our-mod / generic markers plus the runner-supplied
    # -AdversaryLogTokens, with ms delta from launch
    $timeline = New-Object System.Collections.Generic.List[string]
    $timeline.Add('# launch at ' + $tStart.ToString('yyyy-MM-dd HH:mm:ss.fff'))
    $timeline.Add('# columns: deltaMs | source | line')
    if ($latestSnapshot) {
        foreach ($l in ($latestSnapshot -split "`r?`n")) {
            if ($l -match $script:timelineRegex) {
                $wt = Parse-LogTime $l
                $d = if ($wt) { [int](($wt - $tStart).TotalMilliseconds) } else { -1 }
                $timeline.Add(($d.ToString() + ' | latest.log | ' + $l.Trim()))
            }
        }
    }
    if ($debugTail) {
        foreach ($l in ($debugTail -split "`r?`n")) {
            if ($l -match $script:debugTimelineRegex) {
                $wt = Parse-LogTime $l
                $d = if ($wt) { [int](($wt - $tStart).TotalMilliseconds) } else { -1 }
                $timeline.Add(($d.ToString() + ' | debug.tail | ' + $l.Trim()))
            }
        }
    }
    foreach ($d in $dumpRoots) {
        $dumpMs = [int](($d.CreationTime - $tStart).TotalMilliseconds)
        $timeline.Add($dumpMs.ToString() + ' | classDump | ' + $d.Name)
    }
    foreach ($l in $javaTimeline) { $timeline.Add(('n/a | process | ' + $l)) }
    [IO.File]::WriteAllText((Join-Path $OutDir 'timeline.txt'), ($timeline -join "`r`n"), (New-Object System.Text.UTF8Encoding($false)))

    $jarSha = if ($deployedJar -and (Test-Path -LiteralPath $deployedJar)) {
        (Get-FileHash -LiteralPath $deployedJar -Algorithm SHA256).Hash
    } else { 'n/a (-NoMod)' }
    $crash = @(Get-ChildItem (Join-Path $gameDir 'crash-reports') -File -ErrorAction SilentlyContinue |
        Where-Object { $_.LastWriteTime -ge $tStart })
    $hsErr = @(Get-ChildItem $gameDir -Filter 'hs_err*' -File -ErrorAction SilentlyContinue |
        Where-Object { $_.LastWriteTime -ge $tStart })
    foreach ($f in $crash) { Copy-Item -LiteralPath $f.FullName -Destination (Join-Path $OutDir $f.Name) -Force }
    foreach ($f in $hsErr) { Copy-Item -LiteralPath $f.FullName -Destination (Join-Path $OutDir $f.Name) -Force }

    $pass = (-not $exited) -and $inWorld
    $summary = New-Object System.Collections.Generic.List[string]
    $summary.Add('# MC client verify: ' + $Scenario)
    $summary.Add('')
    $summary.Add('- outDir: ' + $OutDir)
    $summary.Add('- time: ' + $tStart.ToString('yyyy-MM-dd HH:mm:ss') + '  launcherCmdPid=' + $script:cmdPid + '  gamePid=' + $firstPid + '  hwnd=' + $winHandle)
    $summary.Add('- mod jar: ' + $(if ($deployedJar) { Split-Path -Leaf $deployedJar } else { '(none, -NoMod)' }) + '  sha256=' + $jarSha)
    $summary.Add('- mods: ' + ($modsNow -join ' | '))
    $summary.Add('- agentMode: ' + $AgentMode + '  envApplied: [' + ($envApplied -join ',') + ']')
    $summary.Add('- monitor: iterations=' + $loopIterations + ' end=' + $loopEndReason + ' forcedTimeout=' + $forcedTimeout)
    $summary.Add('')
    $summary.Add('## verdict')
    $summary.Add('')
    $summary.Add('- ' + $verdict)
    $summary.Add('- in-world: ' + $inWorld + ' :: ' + $worldLine)
    $summary.Add('- overlay callback seen: ' + $overlaySeen)
    $restartText = ''
    if ($restartPid -ne 0) { $restartText = ' (new pid=' + $restartPid + ')' }
    $summary.Add('- SELF-RESTART detected: ' + $restartDetected + $restartText)
    $summary.Add('- stalled: ' + $stalled + ' (StallSec=' + $StallSec + ')')
    $summary.Add('- game java pids seen: ' + (($seenPids.Keys | Sort-Object) -join ','))
    $summary.Add('- classDump dirs this run (' + $classDumpDirs.Count + '): ' + ($classDumpDirs -join ', '))
    $summary.Add('- crash-reports: ' + $crash.Count + '  hs_err: ' + $hsErr.Count)
    $summary.Add('- PASS(wrapper checks): ' + $pass)
    $summary.Add('')
    $summary.Add('## evidence snapshots (mtime checked against launch)')
    $summary.Add('')
    foreach ($l in $snapshotLines) { $summary.Add($l) }
    $summary.Add('- debug.log: fresh=' + $debugFresh)
    $summary.Add('')
    $summary.Add('## java process timeline')
    $summary.Add('')
    foreach ($l in $javaTimeline) { $summary.Add('- ' + $l) }
    $summary.Add('')
    $summary.Add('## channel / native')
    $summary.Add('')
    foreach ($l in $channelLines) { $summary.Add('- ' + $l) }
    $summary.Add('')
    $summary.Add('## java agent (hybrid hooks / premain)')
    $summary.Add('')
    foreach ($l in $helperLines) { $summary.Add('- ' + $l) }
    $summary.Add('')
    $summary.Add('## native log')
    $summary.Add('')
    foreach ($l in $nativeLines) { $summary.Add('- ' + $l) }
    [IO.File]::WriteAllText((Join-Path $OutDir 'summary.md'), ($summary -join "`r`n"), (New-Object System.Text.UTF8Encoding($false)))
    $summaryWritten = $true
    Log "evidence: $OutDir"
} catch {
    $fatal = $true
    $loopEndReason = 'FATAL: ' + $_.Exception.Message
    Log ('FATAL: ' + $_.Exception.Message)
    try { Log ('FATAL stack: ' + $_.ScriptStackTrace) } catch { }
} finally {
    # ---- stop client + restore mods (always, unless -KeepOpen) ----
    try {
        if ($attachProc -and -not $attachProc.HasExited) { Stop-Process -Id $attachProc.Id -Force -ErrorAction SilentlyContinue }
    } catch { }
    if ($KeepOpen) {
        Log ('-KeepOpen: client left running; mods folder NOT restored (see ' + $backupDir + ')')
    } else {
        try {
            $killed = Stop-ClientProcesses $runMarker
            if ($killed -gt 0) { Log "client stopped (killed=$killed)" } else { Log 'client already stopped' }
            Start-Sleep -Seconds 3
        } catch { Log ('stop-client error: ' + $_.Exception.Message) }
        if (-not $NoRestore) {
            try {
                @(Get-ChildItem -LiteralPath $modsDir -File | Where-Object { $_.Name -match '^star_sword_mod-' -or (Test-AdversaryName $_.Name) }) |
                    ForEach-Object { Remove-Item -LiteralPath $_.FullName -Force }
                foreach ($f in (Get-ChildItem -LiteralPath $backupDir -File | Where-Object { $_.Name -ne 'mods-state.txt' })) {
                    Copy-Item -LiteralPath $f.FullName -Destination (Join-Path $modsDir $f.Name) -Force
                }
                Log ('mods folder restored from ' + $backupDir)
            } catch { Log ('restore error: ' + $_.Exception.Message) }
        }
    }
    # release the watchdog
    try { [IO.File]::WriteAllText($script:doneFlag, 'done ' + (Get-Date -Format 'yyyy-MM-dd HH:mm:ss') + "`r`n", (New-Object System.Text.UTF8Encoding($false))) } catch { }
    if ($watchdogProc) {
        try {
            Start-Sleep -Milliseconds 500
            if (-not $watchdogProc.HasExited) { $watchdogProc.WaitForExit(4000) | Out-Null }
            if (-not $watchdogProc.HasExited) { Log 'watchdog still running; leaving it (it will see done.flag)' }
            else { Log "watchdog exited code=$($watchdogProc.ExitCode)" }
        } catch { }
    }
    if ($fatal) {
        try {
            $fatalText = "# MC client verify: $Scenario`r`n`r`nFATAL: $loopEndReason`r`n`r`n- outDir: $OutDir`r`n- backup: $backupDir`r`n"
            if (-not $summaryWritten) { [IO.File]::WriteAllText((Join-Path $OutDir 'summary.md'), $fatalText, (New-Object System.Text.UTF8Encoding($false))) }
        } catch { }
    }
}

if ($pass) {
    Write-Output 'MC CLIENT VERIFY OK'
    exit 0
}
Write-Output 'MC CLIENT VERIFY INCOMPLETE (inspect summary.md)'
exit 1
