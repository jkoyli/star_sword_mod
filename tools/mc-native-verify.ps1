# mc-native-verify.ps1
#
# One-command real-Minecraft verification for the method-layer channel of the
# star sword mod. It runs the dedicated Forge test server in C:\mcv with a
# freshly built mod jar plus the native JVMTI wiring, then asserts through RCON
# and through server logs that the native channel really took over.
#
# What a run does:
#   1) backs up mods\star_sword_mod-*.jar and user_jvm_args.txt
#   2) deploys the built mod jar and appends the native JVM arguments
#   3) starts the server via C:\mcv\scripts\mcserver.ps1
#   4) waits for "Done (" in C:\mcv\logs\server.out.log
#   5) RCON: "starsword agent status" and "starsword scope", assert the channel
#   6) asserts the mod log transition and the native agent log markers
#   7) stops the server and restores mods / user_jvm_args (unless -KeepOpen)
#
# Exit codes:
#   0 = verification passed (prints MC NATIVE VERIFY OK)
#   1 = verification failed (prints MC NATIVE VERIFY FAILED + failed items)
#   2 = input artifact missing (mod jar not built)
#
# This .ps1 is deliberately ASCII-only. Windows PowerShell 5.1 reads a BOM-less
# script as ANSI, so non-ASCII literals would corrupt. Chinese log/RCON strings
# are therefore expressed as .NET regex \uXXXX escapes. The script itself is
# encoding agnostic and works in both Windows PowerShell 5.1 and PowerShell 7.
#
# No player needs to be online. The exact scenario "dedicated server, zero
# players, agent status must still report NATIVE / NATIVE_ACTIVE" is what this
# script verifies (the AgentStatus fix of 2026-12-08).
#
# -Scenario (P0-3): the default scenario 'm0' keeps the flow above EXACTLY as it
# was (in-process auto-native, RCON must report NATIVE plus a method-layer state
# of NATIVE_ACTIVE or ACTIVE). The m0 method-layer assertion is SEMANTIC, not a
# single literal (2026-12-11): a hybrid channel is "NATIVE + Java hooks" with
# state ACTIVE because the Java hooks are reconciled, and that is a healthy
# native channel. m0 therefore accepts state in {NATIVE_ACTIVE, ACTIVE}; when the
# hybrid shape is seen it prints "hybrid accepted: java hooks active". Pass
# -StrictNativeOnly to restore the old literal-only assertion (native-only, no
# Java hooks: state must be exactly NATIVE_ACTIVE). The other
# scenarios deliver the native agent through an EXTERNAL attach (the pure-JDK
# tool in tools\jvmti-attach) instead of the mod's own wiring, and then assert
# on the native agent log with scenario-specific expectations:
#   m3-early  = attach as soon as the server JVM PID appears (before "Done (")
#   m3-late   = attach only after the server reached "Done ("
#   jniops    = -JniOpsFile must be loaded and finish cleanly (M4)
#   watchdog  = -PatchDir plus a watchdog interval must keep ticking (M5)
# Note on timing: asynchronous agent work (checkclasses delay, jniops delay,
# watchdog intervals) must fit into -TimeoutSec after the attach; m3-late only
# sees load-time patches of classes loaded after the attach, so pass the
# runner's own -AttachOptions (e.g. a retransform target) when needed.
# For every non-m0 scenario the mod-side auto-native path is disabled by writing
# -Dstar_sword.agent.channel=java (the external attach delivers the native
# channel), unless -ExternalAttach $false is passed explicitly. The RCON checks
# of external-attach scenarios do not require NATIVE: they only require the
# server to be healthy and the mod NOT to have auto-attached native.
# This script never contains third-party mod class/package names: patchDir,
# checkclasses and jniops targets all come from parameters or the runner's own
# local files.
#
# Exit codes are unchanged by -Scenario.
#
# Examples:
#   powershell -ExecutionPolicy Bypass -File tools\mc-native-verify.ps1
#   powershell -ExecutionPolicy Bypass -File tools\mc-native-verify.ps1 -KeepOpen
#   powershell -ExecutionPolicy Bypass -File tools\mc-native-verify.ps1 -ExpectChannel java
#   powershell -ExecutionPolicy Bypass -File tools\mc-native-verify.ps1 -NativeOptions "maxPerClass=2,maxTotal=500"
#   powershell -ExecutionPolicy Bypass -File tools\mc-native-verify.ps1 -Scenario m3-early -PatchDir C:\mcv\patchdir
#   powershell -ExecutionPolicy Bypass -File tools\mc-native-verify.ps1 -Scenario m3-late -PatchDir C:\mcv\patchdir -AttachOptions "retransform=<fqcn>"
#   powershell -ExecutionPolicy Bypass -File tools\mc-native-verify.ps1 -Scenario jniops -JniOpsFile C:\mcv\jniops.tsv -JniWaitClass <fqcn>
#   powershell -ExecutionPolicy Bypass -File tools\mc-native-verify.ps1 -Scenario watchdog -PatchDir C:\mcv\patchdir -WatchdogMs 2000
#   # -ExternalAttach is a [bool]: Windows PowerShell 5.1 cannot bind it through
#   # -File (all -File arguments arrive as strings), so pass it from a -Command:
#   powershell -ExecutionPolicy Bypass -Command "& .\tools\mc-native-verify.ps1 -Scenario jniops -ExternalAttach `$false -ExpectChannel native -JniOpsFile C:\mcv\jniops.tsv"
#
# The server controller (C:\mcv\scripts\mcserver.ps1) hard-codes the RCON
# endpoint 127.0.0.1:25575 / password "harness"; -McvRoot only relocates the
# test server tree.

[CmdletBinding()]
param(
    # Mod jar to deploy. Default: newest build\libs\star_sword_mod-*.jar.
    [string]$ModJar = '',

    # Native library for -Dstar_sword.native.lib.
    # Default: %LOCALAPPDATA%\native-toolchain\out\starsword_jvmti\starsword_jvmti.dll
    [string]$NativeLib = '',

    # Extra native agent options for -Dstar_sword.native.options.
    [string]$NativeOptions = 'sampleprefixes=net.minecraft.world.entity.,maxPerClass=2,maxTotal=500',

    # Expected method-layer channel; also selects which JVM args are written.
    [ValidateSet('native', 'java')]
    [string]$ExpectChannel = 'native',

    # Overall budget for server startup (seconds).
    [int]$TimeoutSec = 300,

    # Leave the server running and the deployment in place after verification.
    [switch]$KeepOpen,

    # Extra JVM arguments appended to user_jvm_args.txt (one per entry).
    [string[]]$ExtraJvmArgs = @(),

    # Test server root (the directory that contains server\ and scripts\).
    [string]$McvRoot = 'C:\mcv',

    # java.exe used for the RCON helper. Default: %JAVA_HOME% or the pinned JDK 17.
    [string]$JavaExe = '',

    # Verification scenario. 'm0' is the original in-process auto-native flow and
    # keeps every existing assertion/restore behavior unchanged. All other
    # scenarios default to an external attach and add scenario-specific native
    # log assertions. See the header comment for details.
    [ValidateSet('m0', 'm3-early', 'm3-late', 'jniops', 'watchdog')]
    [string]$Scenario = 'm0',

    # Use the external attach tool (tools\jvmti-attach) instead of the mod's own
    # auto-native wiring. When not passed explicitly: $true for every non-m0
    # scenario, $false for m0. Passing $false for a non-m0 scenario means "let
    # the mod load native itself" and therefore requires -ExpectChannel native.
    [bool]$ExternalAttach = $false,

    # m0 only: require the literal native-only state NATIVE_ACTIVE instead of the
    # semantic "NATIVE + state in {NATIVE_ACTIVE, ACTIVE}". Use this only when you
    # deliberately want to assert that no Java hooks were appended (native-only).
    [switch]$StrictNativeOnly,

    # Extra native agent options appended AFTER the composed scenario options
    # (comma/semicolon separated key=value, see native\starsword_jvmti\PROTOCOL.md).
    [string]$AttachOptions = '',

    # Optional patchDir for the native agent (manifest.tsv + classes\). When set,
    # patch.load/patch.apply are asserted and patch.reject is treated as failure.
    [string]$PatchDir = '',

    # Optional class name(s) for the runtime bytecode read-back feature
    # (checkclasses=...). Accepts -CheckClasses a.b.C,d.e.F or a string array.
    [string[]]$CheckClasses = @(),

    # Seconds before the checkclasses read-back runs (checkdelay=...), default 30.
    [int]$CheckDelay = 30,

    # Optional jniops declaration file (jniops=...). Required by -Scenario jniops.
    [string]$JniOpsFile = '',

    # Optional class name(s) the jniops executor waits for (jniopswaitclass=...).
    [string[]]$JniWaitClass = @(),

    # Watchdog interval in milliseconds (watchdog=...). 0 = off, except for
    # -Scenario watchdog where 0 means the default 2000 ms.
    [int]$WatchdogMs = 0,

    # Upper bound (seconds) for waiting until the server JVM PID appears.
    [int]$EarlyTimeoutSec = 60,

    # Attach tool log file. Default: <work dir>\starsword-attach.log.
    [string]$AttachLog = ''
)

$ErrorActionPreference = 'Stop'

$script:repoRoot = Split-Path -Parent $PSScriptRoot
$script:failures = @()
$script:keepOpen = [bool]$KeepOpen
$script:backupDir = $null
$script:jvmArgsPath = $null
$script:jvmArgsBackup = $null
$script:serverScript = Join-Path $McvRoot 'scripts\mcserver.ps1'
$script:serverDir = Join-Path $McvRoot 'server'
$script:modsDir = Join-Path $script:serverDir 'mods'
$script:logsDir = Join-Path $script:serverDir 'logs'
$script:outLog = Join-Path (Join-Path $McvRoot 'logs') 'server.out.log'
$script:errLog = Join-Path (Join-Path $McvRoot 'logs') 'server.err.log'
$script:pidFile = Join-Path $script:serverDir '.harness-server.pid'
$script:workDir = $null

# --- -Scenario state (all of it is only consumed when Scenario != m0) --------
$script:jvmtiLogPath = Join-Path $script:logsDir 'star_sword_jvmti.log'
$script:attachClassesDir = Join-Path $script:repoRoot 'tools\jvmti-attach\build\classes'
$script:attachLogPath = $null
$script:attachExitCode = $null
$script:attachOutput = ''
$script:patchDirResolved = $null
$script:jniOpsFileResolved = $null
$script:checkClasses = @()
$script:jniWaitClasses = @()
$script:watchdogMsEffective = 0
$script:composedNativeOptions = ''
$script:scenarioDeadline = $null

# ---------------------------------------------------------------------------
# small helpers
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

function Read-TextShared([string]$Path) {
    # Read a file that a live server may hold open for writing.
    if (-not $Path -or -not (Test-Path -LiteralPath $Path)) { return '' }
    $fs = $null
    try {
        $fs = New-Object System.IO.FileStream($Path, [System.IO.FileMode]::Open, [System.IO.FileAccess]::Read, [System.IO.FileShare]::ReadWrite)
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

function Get-ServerPid {
    # Reads the controller PID file and returns the live server JVM pid (0 when
    # the file is missing/stale). The controller writes the java.exe pid itself,
    # so this is the correct --pid for the external attach tool.
    if (-not (Test-Path -LiteralPath $script:pidFile)) { return 0 }
    $raw = Get-Content -LiteralPath $script:pidFile -Raw -ErrorAction SilentlyContinue
    if (-not $raw) { return 0 }
    $procId = 0
    if (-not [int]::TryParse($raw.Trim(), [ref]$procId)) { return 0 }
    if ($null -eq (Get-Process -Id $procId -ErrorAction SilentlyContinue)) { return 0 }
    return $procId
}

function Wait-ServerPid([int]$TimeoutSec) {
    # Polls the PID file until the server JVM shows up (used by m3-early, which
    # attaches before the server reaches "Done (").
    $deadline = (Get-Date).AddSeconds([Math]::Max(1, $TimeoutSec))
    while ((Get-Date) -lt $deadline) {
        $procId = Get-ServerPid
        if ($procId -gt 0) { return $procId }
        Start-Sleep -Milliseconds 200
    }
    return 0
}

function Quote-ProcessArgument([string]$Value) {
    # Start-Process joins -ArgumentList entries with spaces, so any entry that
    # may contain whitespace or quotes has to be quoted here.
    if ($null -eq $Value -or $Value -eq '') { return '""' }
    if ($Value -match '[\s"]') {
        return ('"' + ($Value -replace '"', '\"') + '"')
    }
    return $Value
}

function Wait-LogPatterns([string]$Path, [string[]]$Patterns, [datetime]$Deadline, [string[]]$AbortPatterns = @()) {
    # Polls a log file until every pattern matches, the deadline expires, or one
    # of -AbortPatterns shows up (fail fast on an event that makes the remaining
    # expectations impossible, e.g. patch.reject).
    $text = ''
    $missing = @($Patterns)
    while ($true) {
        $text = Read-TextShared $Path
        if ($text) {
            $missing = @()
            foreach ($p in $Patterns) {
                if (-not ($text -match $p)) { $missing += $p }
            }
            if ($missing.Count -eq 0) {
                return [pscustomobject]@{ Text = $text; Missing = @(); Aborted = $false; AbortPattern = $null }
            }
            foreach ($a in $AbortPatterns) {
                if ($text -match $a) {
                    return [pscustomobject]@{ Text = $text; Missing = $missing; Aborted = $true; AbortPattern = $a }
                }
            }
        }
        if ((Get-Date) -ge $Deadline) { break }
        Start-Sleep -Milliseconds 500
    }
    return [pscustomobject]@{ Text = $text; Missing = $missing; Aborted = $false; AbortPattern = $null }
}

function New-ComposedNativeOptions {
    # Composes the native agent options for a non-m0 run: the base -NativeOptions
    # plus the scenario inputs, an explicit absolute native log path, and finally
    # the caller's -AttachOptions (last wins for scalar keys).
    # No target class/package name is ever added here.
    $segments = @()
    if ($NativeOptions) { $segments += $NativeOptions }
    if ($script:patchDirResolved) {
        $segments += ('patchdir=' + ($script:patchDirResolved -replace '\\', '/'))
    }
    if ($script:checkClasses.Count -gt 0) {
        $segments += ('checkclasses=' + ($script:checkClasses -join ','))
        $segments += ('checkdelay=' + $CheckDelay)
    }
    if ($script:jniOpsFileResolved) {
        $segments += ('jniops=' + ($script:jniOpsFileResolved -replace '\\', '/'))
        if ($script:jniWaitClasses.Count -gt 0) {
            $segments += ('jniopswaitclass=' + ($script:jniWaitClasses -join ','))
        }
    }
    if ($script:watchdogMsEffective -gt 0) {
        $segments += ('watchdog=' + $script:watchdogMsEffective)
    }
    # Native log must land where this script reads it (absolute path).
    $segments += ('log=' + ($script:jvmtiLogPath -replace '\\', '/'))
    if ($AttachOptions) { $segments += $AttachOptions }
    return ($segments -join ',')
}

function Get-ScenarioRequiredPatterns {
    # Minimum set of native log events a scenario must produce. The m0-equivalent
    # core is always required; scenario features add their own events.
    $patterns = @(
        'agent\.getenv ok=1',
        'event=caps\.result',
        'event=agent\.ready',
        'event=classes\.summary'
    )
    if ($script:patchDirResolved) {
        $patterns += 'event=patch\.load'
        $patterns += 'event=patch\.apply'
    }
    if ($script:checkClasses.Count -gt 0) {
        $patterns += 'event=check\.start'
        $patterns += 'event=check\.done'
    }
    if ($script:jniOpsFileResolved) {
        if ($script:jniWaitClasses.Count -gt 0) { $patterns += 'event=jniops\.wait\.ok' }
        $patterns += 'event=jniops\.done'
    }
    if ($script:watchdogMsEffective -gt 0) {
        $patterns += 'event=watchdog\.start'
        $patterns += 'event=watchdog\.tick'
    }
    return $patterns
}

function Assert-ScenarioNativeAssertions([string]$Text) {
    # Scenario-specific native agent log assertions for non-m0 runs. Each check
    # mirrors one row of native\starsword_jvmti\PROTOCOL.md section 3.3.
    Assert-True 'native log has agent.getenv ok=1' ($Text -match 'agent\.getenv ok=1') (Get-MatchingLines $Text 'agent\.getenv ok=1')
    Assert-True 'native log has caps.result' ($Text -match 'event=caps\.result') (Get-MatchingLines $Text 'event=caps\.result')
    Assert-True 'native log has agent.ready' ($Text -match 'event=agent\.ready') (Get-MatchingLines $Text 'event=agent\.ready')
    Assert-True 'native log has classes.summary' ($Text -match 'event=classes\.summary') (Get-MatchingLines $Text 'event=classes\.summary')

    if ($script:patchDirResolved) {
        Assert-True 'native log has patch.load' ($Text -match 'event=patch\.load') (Get-MatchingLines $Text 'event=patch\.load')
        Assert-True 'native log has patch.apply (patch really applied)' ($Text -match 'event=patch\.apply') (Get-MatchingLines $Text 'event=patch\.apply')
        $patchRejects = @(Get-MatchingLines $Text 'event=patch\.reject')
        Assert-True 'native log has no patch.reject (fingerprint mismatch)' ($patchRejects.Count -eq 0) $patchRejects
    }

    if ($script:checkClasses.Count -gt 0) {
        Assert-True 'native log has check.start' ($Text -match 'event=check\.start') (Get-MatchingLines $Text 'event=check\.start')
        Assert-True 'native log has check.done ok=1' ($Text -match 'event=check\.done ok=1') (Get-MatchingLines $Text 'event=check\.done')
    }

    if ($script:jniOpsFileResolved) {
        if ($script:jniWaitClasses.Count -gt 0) {
            Assert-True 'native log has jniops.wait.ok (all wait classes loaded)' ($Text -match 'event=jniops\.wait\.ok') (Get-MatchingLines $Text 'event=jniops\.wait\.ok')
        }
        Assert-True 'native log has jniops.config' ($Text -match 'event=jniops\.config') (Get-MatchingLines $Text 'event=jniops\.config')
        Assert-True 'native log has jniops.done ok=1' ($Text -match 'event=jniops\.done ok=1') (Get-MatchingLines $Text 'event=jniops\.done')
        $jniOpFails = @(Get-MatchingLines $Text 'event=jniops\.op\.fail')
        Assert-True 'native log has no jniops.op.fail' ($jniOpFails.Count -eq 0) $jniOpFails
    }

    if ($script:watchdogMsEffective -gt 0) {
        Assert-True 'native log has watchdog.start' ($Text -match 'event=watchdog\.start') (Get-MatchingLines $Text 'event=watchdog\.start')
        Assert-True 'native log has watchdog.tick' ($Text -match 'event=watchdog\.tick') (Get-MatchingLines $Text 'event=watchdog\.tick')
        $wdDisabled = @(Get-MatchingLines $Text 'event=watchdog\.disabled reason=noPatchEntries')
        Assert-True 'watchdog was not disabled for missing patch entries' ($wdDisabled.Count -eq 0) $wdDisabled
    }
}

function Invoke-ExternalAttach([int]$TargetPid) {
    # Runs tools\jvmti-attach against the server JVM and asserts that the native
    # channel was really loaded. Targets are passed through parameters only.
    if (-not $script:attachLogPath) {
        $script:attachLogPath = Join-Path $script:workDir 'starsword-attach.log'
    }
    $attachLogDir = Split-Path -Parent $script:attachLogPath
    if ($attachLogDir -and -not (Test-Path -LiteralPath $attachLogDir)) {
        New-Item -ItemType Directory -Force -Path $attachLogDir | Out-Null
    }
    $argList = @(
        '-Dfile.encoding=UTF-8',
        '-cp', (Quote-ProcessArgument $script:attachClassesDir),
        'starsword.attach.StarSwordAttach',
        '--pid', [string]$TargetPid,
        '--lib', (Quote-ProcessArgument $NativeLib),
        '--lib-options', (Quote-ProcessArgument $script:composedNativeOptions),
        '--log', (Quote-ProcessArgument $script:attachLogPath),
        '--timeout', [string]$TimeoutSec,
        '--interval', '1000',
        '--max-restarts', '3'
    )
    Write-Host ('  attach pid   : ' + $TargetPid)
    Write-Host ('  attach log   : ' + $script:attachLogPath)
    Write-Host '  running tools\jvmti-attach (external process) ...'
    $result = Invoke-ChildCapture $script:javaExe $argList 180 -WaitForExit
    $script:attachExitCode = $result.ExitCode
    $script:attachOutput = (($result.Text + "`n" + $result.Error).Trim())
    if ($result.TimedOut) {
        Add-Failure ('external attach timed out after 180s (pid=' + $TargetPid + ')')
        return
    }
    if ($result.ExitCode -ne 0) {
        Add-Failure ('external attach failed with exit code ' + $result.ExitCode + ' (log: ' + $script:attachLogPath + ')')
        foreach ($line in (($result.Text + "`n" + $result.Error) -split "\r?\n")) {
            if ($line.Trim()) { Write-Host ('    ' + $line.Trim()) }
        }
        return
    }
    Write-Host ('[PASS] external attach exited 0 (pid=' + $TargetPid + ')')
    $attachLogText = Read-TextShared $script:attachLogPath
    Assert-True 'attach log reports load OK channel=native' ($attachLogText -match 'load OK channel=native') (Get-MatchingLines $attachLogText 'load OK channel=native')
}

function Test-ServerRunning {
    if (-not (Test-Path -LiteralPath $script:pidFile)) { return $false }
    $raw = Get-Content -LiteralPath $script:pidFile -Raw -ErrorAction SilentlyContinue
    if (-not $raw) { return $false }
    $procId = 0
    if (-not [int]::TryParse($raw.Trim(), [ref]$procId)) { return $false }
    return ($null -ne (Get-Process -Id $procId -ErrorAction SilentlyContinue))
}

function Invoke-ChildCapture([string]$FilePath, [string[]]$Arguments, [int]$WaitSec, [switch]$WaitForExit) {
    # Runs a child with stdout/stderr redirected to files. Without -WaitForExit
    # it polls for the child's own exit. Deliberately avoids "&": a long-lived
    # grandchild process (the Minecraft server) may inherit the stdout pipe of
    # this script, in which case PowerShell's pipe reader would wait for EOF
    # forever. File redirection has no such coupling.
    # -WaitForExit additionally captures the child exit code. Windows
    # PowerShell 5.1 only populates ExitCode for -Wait invocations, so use it
    # only for children that spawn no long-lived descendants (e.g. RconSend).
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
        # Exit code is not reliable here on Windows PowerShell 5.1; callers
        # that need it use -WaitForExit instead.
        $exitCode = $null
    }
    # Release the redirect handles owned by this process; a grandchild may
    # still hold an inherited copy, so read with shared access.
    try { $proc.Dispose() } catch { }
    $text = Read-TextShared $outFile
    $errText = Read-TextShared $errFile
    return [pscustomobject]@{ ExitCode = $exitCode; TimedOut = $false; Text = $text; Error = $errText }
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
    # RconSend prints UTF-8 to stdout. Force the JVM encodings and capture the
    # raw redirected file, so the host console code page never affects parsing.
    # RconClient has connect/read timeouts, so -WaitForExit cannot hang forever.
    $argList = @(
        '-Dfile.encoding=UTF-8',
        '-Dsun.stdout.encoding=UTF-8',
        '-Dsun.stderr.encoding=UTF-8',
        '-cp', $script:rconCp,
        'RconSend',
        ('"' + $Command + '"')
    )
    $result = Invoke-ChildCapture $script:javaExe $argList 60 -WaitForExit
    return [pscustomobject]@{ ExitCode = $result.ExitCode; Text = $result.Text; Error = $result.Error; TimedOut = $result.TimedOut }
}

function Wait-Rcon([string]$Command, [datetime]$Deadline) {
    $last = $null
    while ((Get-Date) -lt $Deadline) {
        $last = Invoke-Rcon $Command
        if ($last.ExitCode -eq 0 -and $last.Text.Trim()) { return $last }
        Start-Sleep -Seconds 1
    }
    return $last
}

function Get-NewestModLog {
    if (-not (Test-Path -LiteralPath $script:logsDir)) { return $null }
    return (Get-ChildItem -LiteralPath $script:logsDir -Filter 'star_sword_mod_*.log' -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1)
}

function Stop-ServerAndWait {
    if (-not (Test-ServerRunning)) {
        Write-Host '  server already stopped'
        return
    }
    $out = Invoke-ServerScript 'stop'
    Write-Host ('  mcserver: ' + $out)
    $stopDeadline = (Get-Date).AddSeconds(30)
    while ((Get-Date) -lt $stopDeadline) {
        if (-not (Test-ServerRunning)) {
            Write-Host '  server process exit confirmed'
            return
        }
        Start-Sleep -Milliseconds 500
    }
    # Last resort: the controller lost track of the pid, kill it directly.
    $procId = 0
    if (Test-Path -LiteralPath $script:pidFile) {
        $raw = Get-Content -LiteralPath $script:pidFile -Raw -ErrorAction SilentlyContinue
        if ($raw) { [void][int]::TryParse($raw.Trim(), [ref]$procId) }
    }
    if ($procId -gt 0) {
        Stop-Process -Id $procId -Force -ErrorAction SilentlyContinue
        Start-Sleep -Seconds 2
    }
    if (Test-ServerRunning) { Add-Failure 'server process is still running after mcserver.ps1 stop' }
    else { Write-Host '  server process exit confirmed after forced kill' }
}

function Restore-Environment {
    # Puts back the original star sword jar(s) and user_jvm_args.txt, then
    # verifies the restoration. Safe to call even when nothing was deployed.
    if (-not $script:backupDir -or -not (Test-Path -LiteralPath $script:backupDir)) {
        Write-Host '  nothing to restore (backup dir was not created)'
        return
    }
    $expectedJars = @(Get-ChildItem -LiteralPath $script:backupDir -Filter '*.jar' -File -ErrorAction SilentlyContinue |
        ForEach-Object { $_.Name } | Sort-Object)

    # Remove whatever star sword jar this run deployed, then move the originals back.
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

    # --- verify the restoration ---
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
    Write-Host 'MC NATIVE VERIFY FAILED'
    Write-Host ('  mod jar not found: ' + $ModJar)
    Write-Host '  build it first:  .\gradlew.bat build'
    Write-Host '  expected output: build\libs\star_sword_mod-<version>.jar'
    exit 2
}
$ModJar = (Resolve-Path -LiteralPath $ModJar).Path

if (-not $NativeLib) {
    $libCandidates = @()
    if ($env:STARSWORD_JVMTI_LIB) { $libCandidates += $env:STARSWORD_JVMTI_LIB }
    if ($env:LOCALAPPDATA) {
        $libCandidates += (Join-Path $env:LOCALAPPDATA 'native-toolchain\out\starsword_jvmti\starsword_jvmti.dll')
    }
    foreach ($c in $libCandidates) {
        if ($c -and (Test-Path -LiteralPath $c)) { $NativeLib = $c; break }
    }
} elseif (-not [System.IO.Path]::IsPathRooted($NativeLib)) {
    $NativeLib = Join-Path $script:repoRoot $NativeLib
}
if ($NativeLib -and (Test-Path -LiteralPath $NativeLib)) {
    $NativeLib = (Resolve-Path -LiteralPath $NativeLib).Path
}

if (-not $JavaExe) {
    if ($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
        $JavaExe = Join-Path $env:JAVA_HOME 'bin\java.exe'
    } else {
        $JavaExe = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot\bin\java.exe'
    }
}

$script:javaExe = $JavaExe
$script:rconCp = (Join-Path $McvRoot 'tmp\rcon') + ';' + (Join-Path $McvRoot 'harness-bot\out')

# ---------------------------------------------------------------------------
# [pre] scenario resolution (-Scenario; everything below is a no-op for m0)
# ---------------------------------------------------------------------------

$isM0 = ($Scenario -eq 'm0')
# Default: external attach for every non-m0 scenario, in-process for m0.
$useExternal = if ($PSBoundParameters.ContainsKey('ExternalAttach')) { [bool]$ExternalAttach } else { -not $isM0 }
if ($isM0 -and $useExternal) {
    Write-Host 'MC NATIVE VERIFY FAILED'
    Write-Host '  -Scenario m0 is the in-process auto-native flow; do not combine it with -ExternalAttach $true'
    Write-Host '  use a non-m0 scenario (-Scenario m3-early|m3-late|jniops|watchdog) for external attach'
    exit 1
}

# Resolve optional scenario inputs; relative paths are repo-relative.
if ($PatchDir) {
    if (-not [System.IO.Path]::IsPathRooted($PatchDir)) { $PatchDir = Join-Path $script:repoRoot $PatchDir }
    if (Test-Path -LiteralPath $PatchDir -PathType Container) {
        $script:patchDirResolved = (Resolve-Path -LiteralPath $PatchDir).Path
    } else {
        Write-Host 'MC NATIVE VERIFY FAILED'
        Write-Host ('  -PatchDir not found (directory with manifest.tsv + classes\): ' + $PatchDir)
        exit 1
    }
}
if ($JniOpsFile) {
    if (-not [System.IO.Path]::IsPathRooted($JniOpsFile)) { $JniOpsFile = Join-Path $script:repoRoot $JniOpsFile }
    if (Test-Path -LiteralPath $JniOpsFile -PathType Leaf) {
        $script:jniOpsFileResolved = (Resolve-Path -LiteralPath $JniOpsFile).Path
    } else {
        Write-Host 'MC NATIVE VERIFY FAILED'
        Write-Host ('  -JniOpsFile not found (jniops TSV declaration): ' + $JniOpsFile)
        exit 1
    }
}
if ($AttachLog) {
    if (-not [System.IO.Path]::IsPathRooted($AttachLog)) { $AttachLog = Join-Path $script:repoRoot $AttachLog }
    $script:attachLogPath = $AttachLog
}

# The native options string is comma/semicolon separated, so such a character
# inside a path would silently split it into bogus segments: reject early.
foreach ($checked in @(
        [pscustomobject]@{ Name = '-PatchDir'; Value = $script:patchDirResolved },
        [pscustomobject]@{ Name = '-JniOpsFile'; Value = $script:jniOpsFileResolved })) {
    if ($checked.Value -and ($checked.Value -match '[,;]')) {
        Write-Host 'MC NATIVE VERIFY FAILED'
        Write-Host ('  ' + $checked.Name + ' path contains "," or ";" which breaks native agent options: ' + $checked.Value)
        Write-Host '  move the file/directory to a path without comma/semicolon and retry'
        exit 1
    }
}

# Normalize the comma-separated / array class lists for checkclasses and
# jniopswaitclass. The native options parser appends list values for repeated
# segments, so "a.b.C,d.e.F" is a valid two-entry list.
foreach ($c in $CheckClasses) {
    if (-not $c) { continue }
    foreach ($part in ($c -split ',')) {
        $trimmed = $part.Trim()
        if ($trimmed) { $script:checkClasses += $trimmed }
    }
}
foreach ($c in $JniWaitClass) {
    if (-not $c) { continue }
    foreach ($part in ($c -split ',')) {
        $trimmed = $part.Trim()
        if ($trimmed) { $script:jniWaitClasses += $trimmed }
    }
}

# Effective watchdog interval: explicit value wins, otherwise the watchdog
# scenario gets a sane 2000 ms default.
if ($WatchdogMs -gt 0) {
    $script:watchdogMsEffective = $WatchdogMs
} elseif ($Scenario -eq 'watchdog') {
    $script:watchdogMsEffective = 2000
}

# Scenario input contracts (fail early, before touching the server tree).
if (-not $isM0 -and $Scenario -eq 'jniops' -and -not $script:jniOpsFileResolved) {
    Write-Host 'MC NATIVE VERIFY FAILED'
    Write-Host '  -Scenario jniops needs -JniOpsFile (the runner-local jniops TSV declaration)'
    exit 1
}
if (-not $isM0 -and $Scenario -eq 'watchdog' -and -not $script:patchDirResolved) {
    Write-Host 'MC NATIVE VERIFY FAILED'
    Write-Host '  -Scenario watchdog needs -PatchDir (watchdog is disabled without patch entries)'
    exit 1
}
if (-not $isM0 -and -not $useExternal -and $ExpectChannel -ne 'native') {
    Write-Host 'MC NATIVE VERIFY FAILED'
    Write-Host '  non-m0 with -ExternalAttach $false lets the mod load native itself; it needs -ExpectChannel native'
    exit 1
}
if (-not $script:patchDirResolved -and -not $isM0) {
    Write-Host '  note: no -PatchDir given; patch.load/patch.apply assertions are skipped'
}
if ($script:watchdogMsEffective -gt 0 -and -not $script:patchDirResolved) {
    Write-Host '  note: -WatchdogMs given without -PatchDir; the agent will log watchdog.disabled reason=noPatchEntries'
}

# Composed native agent options (shared by external attach and in-process runs).
if (-not $isM0) {
    $script:composedNativeOptions = New-ComposedNativeOptions
}

# hard preconditions that must not disturb the server tree
if (-not (Test-Path -LiteralPath $script:serverScript)) {
    Write-Host 'MC NATIVE VERIFY FAILED'
    Write-Host ('  server controller not found: ' + $script:serverScript)
    exit 1
}
if (-not (Test-Path -LiteralPath $script:javaExe)) {
    Write-Host 'MC NATIVE VERIFY FAILED'
    Write-Host ('  java.exe not found: ' + $script:javaExe)
    Write-Host '  set -JavaExe or JAVA_HOME'
    exit 1
}
$rconSendClass = Join-Path $McvRoot 'tmp\rcon\RconSend.class'
$rconClientClass = Join-Path $McvRoot 'harness-bot\out\dev\harness\bot\RconClient.class'
if (-not (Test-Path -LiteralPath $rconSendClass) -or -not (Test-Path -LiteralPath $rconClientClass)) {
    Write-Host 'MC NATIVE VERIFY FAILED'
    Write-Host ('  RCON helper classes not found under ' + $McvRoot)
    Write-Host ('    need: ' + $rconSendClass)
    Write-Host ('    need: ' + $rconClientClass)
    exit 1
}
if ($ExpectChannel -eq 'native' -and (-not $NativeLib -or -not (Test-Path -LiteralPath $NativeLib))) {
    Write-Host 'MC NATIVE VERIFY FAILED'
    Write-Host ('  native library not found: ' + $NativeLib)
    Write-Host '  build it with the native toolchain (see native\starsword_jvmti) or pass -NativeLib'
    exit 1
}
# External attach always needs the native lib (the mod-side channel stays java),
# plus the compiled attach tool classes.
if ($useExternal) {
    if (-not $NativeLib -or -not (Test-Path -LiteralPath $NativeLib)) {
        Write-Host 'MC NATIVE VERIFY FAILED'
        Write-Host ('  native library not found: ' + $NativeLib)
        Write-Host '  external attach needs it: build native\starsword_jvmti or pass -NativeLib'
        exit 1
    }
    $attachClass = Join-Path $script:attachClassesDir 'starsword\attach\StarSwordAttach.class'
    if (-not (Test-Path -LiteralPath $attachClass)) {
        Write-Host 'MC NATIVE VERIFY FAILED'
        Write-Host ('  attach tool classes not found: ' + $script:attachClassesDir)
        Write-Host '  build them first: tools\jvmti-attach\build.cmd -CompileOnly'
        exit 1
    }
}

$timestamp = Get-Date -Format 'yyyyMMdd-HHmmss'
$script:workDir = Join-Path $env:TEMP ('mc-native-verify-' + $timestamp)
New-Item -ItemType Directory -Force -Path $script:workDir | Out-Null

# ASCII-only channel expectations: Chinese strings via .NET regex \u escapes.
# The channel line is: "channel label: " + channel, where the label is
# U+65B9 U+6CD5 U+5C42 U+901A U+9053 (method layer channel).
$m0ChannelExpected = if ($ExpectChannel -eq 'native') { 'NATIVE' } else { 'JAVA' }
if ($isM0) {
    $channelExpected = $m0ChannelExpected
} elseif ($useExternal) {
    # External attach: the mod-side channel is deliberately java; NATIVE is
    # delivered by the attach tool and asserted on the native agent log.
    $channelExpected = 'JAVA'
} else {
    $channelExpected = 'NATIVE'
}
$channelPattern = '\u65b9\u6cd5\u5c42\u901a\u9053\s*:\s*' + $channelExpected
$transitionPattern = '\u65b9\u6cd5\u5c42\u901a\u9053 UNKNOWN -> ' + $channelExpected
# m0 semantic method-layer state (2026-12-11). The status line is
#   "<method-layer defence state>: <state> (<hint>)"  (Chinese label is \u escaped)
# native-only reports NATIVE_ACTIVE; hybrid (native + Java hooks) reports ACTIVE
# because the state machine reconciles Java hooks. Both mean "native channel is
# live", so m0 accepts the set unless -StrictNativeOnly asks for the literal.
# Chinese labels are .NET regex \u escapes: the file stays ASCII-only.
$statePattern = '\u65b9\u6cd5\u5c42\u9632\u5fa1\u72b6\u6001\s*:\s*(NATIVE_ACTIVE|ACTIVE)'
$strictStatePattern = '\u65b9\u6cd5\u5c42\u9632\u5fa1\u72b6\u6001\s*:\s*NATIVE_ACTIVE'
$logStatePattern = '\u65b9\u6cd5\u5c42\u72b6\u6001 -> (NATIVE_ACTIVE|ACTIVE)'
$strictLogStatePattern = '\u65b9\u6cd5\u5c42\u72b6\u6001 -> NATIVE_ACTIVE'
$hybridPattern = 'hybrid|NATIVE \+ Java'

Write-Host 'MC NATIVE VERIFY'
Write-Host ('  repo root    : ' + $script:repoRoot)
Write-Host ('  mod jar      : ' + $ModJar)
if ($isM0 -and $ExpectChannel -eq 'native') {
    Write-Host ('  native lib   : ' + $NativeLib)
    Write-Host ('  native opts  : ' + $NativeOptions)
}
Write-Host ('  expect       : channel=' + $ExpectChannel)
Write-Host ('  mcv root     : ' + $McvRoot)
Write-Host ('  timeout      : ' + $TimeoutSec + 's')
if ($ExtraJvmArgs.Count -gt 0) { Write-Host ('  extra jvm    : ' + ($ExtraJvmArgs -join ' ')) }
if (-not $isM0) {
    Write-Host ('  scenario     : ' + $Scenario)
    if ($useExternal) {
        Write-Host '  attach       : external (tools\jvmti-attach)'
        Write-Host ('  native lib   : ' + $NativeLib)
        Write-Host ('  native opts  : ' + $script:composedNativeOptions)
        Write-Host ('  attach classes: ' + $script:attachClassesDir)
    } else {
        Write-Host '  attach       : in-process (mod auto-native, native options from -Scenario)'
    }
    if ($script:patchDirResolved) { Write-Host ('  patch dir    : ' + $script:patchDirResolved) }
    if ($script:jniOpsFileResolved) { Write-Host ('  jniops file  : ' + $script:jniOpsFileResolved) }
    if ($script:checkClasses.Count -gt 0) {
        Write-Host ('  check classes: ' + ($script:checkClasses -join ',') + ' delay=' + $CheckDelay + 's')
    }
    if ($script:watchdogMsEffective -gt 0) { Write-Host ('  watchdog ms  : ' + $script:watchdogMsEffective) }
}

# ---------------------------------------------------------------------------
# [0] environment check - never disturb a concurrent run
# ---------------------------------------------------------------------------

Write-Step '[0/6] environment check'
if (Test-ServerRunning) {
    Write-Host '  server is running; waiting up to 60s for it to be released...'
    $busyDeadline = (Get-Date).AddSeconds(60)
    while ((Get-Date) -lt $busyDeadline -and (Test-ServerRunning)) { Start-Sleep -Seconds 2 }
}
if (Test-ServerRunning) {
    Write-Host 'MC NATIVE VERIFY FAILED'
    Write-Host ('  ' + $McvRoot + ' server is busy (another run is using it); retry later')
    exit 1
}
Write-Host '  server is not running, safe to take over'

$serverStarted = $false
$doneSeen = $false
$preModLogPath = $null
$preModLogLength = 0
$jvmtiLogPath = $script:jvmtiLogPath

try {
    # -----------------------------------------------------------------------
    # [1] backup and deploy
    # -----------------------------------------------------------------------
    Write-Step '[1/6] backup and deploy'
    $script:backupDir = Join-Path $McvRoot ('mods-archive\mc-native-verify-' + $timestamp)
    New-Item -ItemType Directory -Force -Path $script:backupDir | Out-Null

    $existingJars = @(Get-ChildItem -LiteralPath $script:modsDir -Filter 'star_sword_mod-*.jar' -File -ErrorAction SilentlyContinue)
    foreach ($f in $existingJars) {
        Move-Item -LiteralPath $f.FullName -Destination (Join-Path $script:backupDir $f.Name) -Force
    }
    Write-Host ('  archived ' + $existingJars.Count + ' existing star sword jar(s) -> ' + $script:backupDir)

    $script:jvmArgsPath = Join-Path $script:serverDir 'user_jvm_args.txt'
    if (-not (Test-Path -LiteralPath $script:jvmArgsPath)) { throw ('user_jvm_args.txt not found: ' + $script:jvmArgsPath) }
    $script:jvmArgsBackup = Join-Path $script:backupDir 'user_jvm_args.txt.bak'
    Copy-Item -LiteralPath $script:jvmArgsPath -Destination $script:jvmArgsBackup -Force
    Write-Host '  backed up user_jvm_args.txt'

    $deployedJar = Join-Path $script:modsDir (Split-Path -Leaf $ModJar)
    Copy-Item -LiteralPath $ModJar -Destination $deployedJar -Force
    Write-Host ('  deployed ' + (Split-Path -Leaf $ModJar))

    $jvmLines = @()
    if ($useExternal) {
        # External attach mode: the mod must NOT auto-load the native library
        # (that would be a second attach and pollute the scenario conclusions);
        # the external attach tool delivers the native channel instead.
        $jvmLines += '-Dstar_sword.agent.channel=java'
    } else {
        $jvmLines += ('-Dstar_sword.agent.channel=' + $ExpectChannel)
    }
    if (-not $useExternal -and $ExpectChannel -eq 'native') {
        $jvmLines += ('-Dstar_sword.native.lib=' + ($NativeLib -replace '\\', '/'))
        if ($isM0) {
            # m0: the original option set, exactly as before.
            $jvmLines += ('-Dstar_sword.native.options=' + $NativeOptions)
        } else {
            # non-m0 in-process: same composed options the external path uses.
            $jvmLines += ('-Dstar_sword.native.options=' + $script:composedNativeOptions)
        }
    }
    foreach ($a in $ExtraJvmArgs) { if ($a) { $jvmLines += $a } }
    Add-Content -LiteralPath $script:jvmArgsPath -Value $jvmLines -Encoding ASCII
    Write-Host '  appended JVM args to user_jvm_args.txt:'
    foreach ($line in $jvmLines) { Write-Host ('    ' + $line) }

    # Native log is appended across runs; move it aside so only this run is read.
    if (Test-Path -LiteralPath $jvmtiLogPath) {
        Move-Item -LiteralPath $jvmtiLogPath -Destination ($jvmtiLogPath + '.prev') -Force
        Write-Host ('  rotated previous native log -> ' + (Split-Path -Leaf $jvmtiLogPath) + '.prev')
    }
    $preModLog = Get-NewestModLog
    if ($preModLog) {
        $preModLogPath = $preModLog.FullName
        $preModLogLength = (Read-TextShared $preModLogPath).Length
        Write-Host ('  mod log baseline: ' + [System.IO.Path]::GetFileName($preModLogPath) + ' (' + $preModLogLength + ' chars)')
    }

    # -----------------------------------------------------------------------
    # [2] start and wait for "Done ("
    # -----------------------------------------------------------------------
    Write-Step '[2/6] start server'
    $startOut = Invoke-ServerScript 'start'
    Write-Host ('  mcserver: ' + $startOut)
    if ($startOut -notmatch 'started pid=') {
        throw ('server start failed: ' + $startOut)
    }
    $serverStarted = $true

    if ($useExternal -and $Scenario -eq 'm3-early') {
        # m3-early: attach as soon as the server JVM PID exists, i.e. before the
        # server finishes starting (the classic "early hook registration" case).
        $earlyPid = Wait-ServerPid $EarlyTimeoutSec
        if ($earlyPid -le 0) {
            Add-Failure ('server JVM PID did not appear within ' + $EarlyTimeoutSec + 's (m3-early attach skipped)')
        } else {
            Invoke-ExternalAttach $earlyPid
        }
    }

    $deadline = (Get-Date).AddSeconds($TimeoutSec)
    while ((Get-Date) -lt $deadline) {
        $outText = Read-TextShared $script:outLog
        if ($outText -match 'Done \(') { $doneSeen = $true; break }
        if (-not (Test-ServerRunning)) { break }
        Start-Sleep -Seconds 2
    }

    if (-not $doneSeen) {
        Write-Host '  server did not reach "Done (":'
        foreach ($line in (Get-TailLines $script:outLog 20)) { if ($line.Trim()) { Write-Host ('    ' + $line.Trim()) } }
        foreach ($line in (Get-TailLines $script:errLog 10)) { if ($line.Trim()) { Write-Host ('    [err] ' + $line.Trim()) } }
        throw ('server did not reach "Done (" within ' + $TimeoutSec + 's')
    }
    Write-Host '  server reached "Done ("'

    if ($useExternal -and $Scenario -ne 'm3-early') {
        # m3-late / jniops / watchdog: the server is ready now, attach against a
        # fully initialized JVM (late hook registration / applied patches need
        # the runner's own retransform= or lazily-loaded targets).
        $latePid = Get-ServerPid
        if ($latePid -le 0) {
            Add-Failure 'server JVM PID is not available after "Done (" (late attach skipped)'
        } else {
            Invoke-ExternalAttach $latePid
        }
    }

    if (-not $isM0) {
        # Budget for asynchronous agent threads (checkclasses delay, jniops
        # delay, watchdog intervals); measured from the point the agent is loaded.
        $script:scenarioDeadline = (Get-Date).AddSeconds($TimeoutSec)
        # RCON must not inherit the (possibly almost expired) startup deadline in
        # scenario mode, where an attach step happens after startup.
        $rconDeadline = (Get-Date).AddSeconds(60)
    } else {
        $rconDeadline = $deadline
    }

    # -----------------------------------------------------------------------
    # [3] RCON assertions
    # -----------------------------------------------------------------------
    Write-Step '[3/6] RCON assertions'
    $statusAnswered = $false
    $scopeAnswered = $false
    $statusResp = Wait-Rcon 'starsword agent status' $rconDeadline
    if (-not $statusResp -or $statusResp.ExitCode -ne 0 -or -not $statusResp.Text.Trim()) {
        Add-Failure 'RCON "starsword agent status" did not answer'
        if ($statusResp -and $statusResp.Error) { Write-Host ('  rcon stderr: ' + $statusResp.Error.Trim()) }
    } else {
        $statusAnswered = $true
        Write-Host '  RCON starsword agent status:'
        foreach ($line in ($statusResp.Text -split "\r?\n")) {
            if ($line.Trim()) { Write-Host ('    ' + $line.Trim()) }
        }
    }

    $scopeResp = Wait-Rcon 'starsword scope' $rconDeadline
    if (-not $scopeResp -or $scopeResp.ExitCode -ne 0 -or -not $scopeResp.Text.Trim()) {
        Add-Failure 'RCON "starsword scope" did not answer'
    } else {
        $scopeAnswered = $true
        Write-Host '  RCON starsword scope:'
        foreach ($line in ($scopeResp.Text -split "\r?\n")) {
            if ($line.Trim()) { Write-Host ('    ' + $line.Trim()) }
        }
    }

    $rconText = ''
    if ($statusResp) { $rconText += $statusResp.Text + "`n" }
    if ($scopeResp) { $rconText += $scopeResp.Text + "`n" }
    $channelEvidence = Get-MatchingLines $rconText $channelPattern
    if ($useExternal) {
        # External attach: RCON only has to prove that the server is healthy and
        # that the mod did NOT auto-attach native (that would be a double attach,
        # which would invalidate the scenario). NATIVE is asserted in the native
        # agent log instead.
        Assert-True 'RCON "starsword agent status" answered' $statusAnswered
        Assert-True 'RCON "starsword scope" answered' $scopeAnswered
        $unexpectedActive = Get-MatchingLines $rconText 'NATIVE_ACTIVE'
        Assert-True 'RCON does not report NATIVE_ACTIVE (mod auto-native is off)' (-not ($rconText -match 'NATIVE_ACTIVE')) $unexpectedActive
        if ($channelEvidence.Count -gt 0) {
            Write-Host ('  note: mod-side channel line (informational): ' + ($channelEvidence -join ' | '))
        } else {
            Write-Host '  note: mod-side channel line not found (informational only)'
        }
    } else {
        Assert-True ('RCON reports method-layer channel ' + $channelExpected) ($rconText -match $channelPattern) $channelEvidence
        if ($ExpectChannel -eq 'native') {
            # Semantic assertion: channel contains NATIVE (asserted above) and the
            # method-layer state is NATIVE_ACTIVE or ACTIVE. Do NOT collapse this
            # back to a single literal: hybrid is a healthy native channel.
            $isHybrid = [bool]($rconText -match $hybridPattern)
            $stateSeen = [bool]($rconText -match $statePattern)
            if ($StrictNativeOnly) {
                $strictEvidence = Get-MatchingLines $rconText $strictStatePattern
                Assert-True 'RCON reports method-layer state NATIVE_ACTIVE (-StrictNativeOnly)' ($rconText -match $strictStatePattern) $strictEvidence
                Assert-True 'RCON reports native-only channel, no Java hooks (-StrictNativeOnly)' (-not $isHybrid)
            } else {
                $stateEvidence = Get-MatchingLines $rconText $statePattern
                Assert-True 'RCON reports method-layer state in {NATIVE_ACTIVE, ACTIVE}' $stateSeen $stateEvidence
                if ($isHybrid -and $stateSeen) {
                    Write-Host 'hybrid accepted: java hooks active'
                }
            }
        } else {
            Assert-True 'RCON does not report NATIVE_ACTIVE (java channel expected)' (-not ($rconText -match 'NATIVE_ACTIVE'))
        }
    }

    # -----------------------------------------------------------------------
    # [4] mod log assertion (only lines written by this run)
    # -----------------------------------------------------------------------
    Write-Step '[4/6] mod log assertion'
    $newModLog = Get-NewestModLog
    $modNewText = ''
    if ($newModLog) {
        $modFullText = Read-TextShared $newModLog.FullName
        if ($preModLogPath -and $newModLog.FullName -eq $preModLogPath -and $modFullText.Length -ge $preModLogLength) {
            $modNewText = $modFullText.Substring($preModLogLength)
        } else {
            $modNewText = $modFullText
        }
    }
    if (-not $newModLog) {
        Add-Failure ('mod log not found under ' + $script:logsDir)
    } elseif ($useExternal) {
        # External attach: the mod-side dispatch must stay on its java channel.
        # A native transition here would mean the mod auto-attached a second
        # native agent, invalidating the scenario.
        Write-Host ('  checking ' + $newModLog.Name + ' (this run only)')
        $autoNativePattern = '\u65b9\u6cd5\u5c42\u901a\u9053 UNKNOWN -> NATIVE'
        $autoNativeEvidence = Get-MatchingLines $modNewText $autoNativePattern
        Assert-True 'mod log has no auto-native transition (external attach mode)' (-not ($modNewText -match $autoNativePattern)) $autoNativeEvidence
        Assert-True 'mod log reports no NATIVE_ACTIVE state (external attach mode)' (-not ($modNewText -match '\u65b9\u6cd5\u5c42\u72b6\u6001 -> NATIVE_ACTIVE'))
    } else {
        Write-Host ('  checking ' + $newModLog.Name + ' (this run only)')
        $transitionEvidence = Get-MatchingLines $modNewText $transitionPattern
        Assert-True ('mod log has channel transition UNKNOWN -> ' + $channelExpected) ($modNewText -match $transitionPattern) $transitionEvidence
        if ($ExpectChannel -eq 'native') {
            # Same semantic rule as the RCON assertion: the log line is
            # "method-layer state -> NATIVE_ACTIVE" (reported when the native channel is
            # installed) and a hybrid run additionally logs the "NATIVE + Java"
            # line. -StrictNativeOnly keeps the literal native-only requirement.
            $logHybrid = [bool]($modNewText -match $hybridPattern)
            if ($StrictNativeOnly) {
                $activeLogEvidence = Get-MatchingLines $modNewText $strictLogStatePattern
                Assert-True 'mod log reports NATIVE_ACTIVE state (-StrictNativeOnly)' ($modNewText -match $strictLogStatePattern) $activeLogEvidence
                Assert-True 'mod log reports native-only channel (-StrictNativeOnly)' (-not $logHybrid)
            } else {
                $activeLogEvidence = Get-MatchingLines $modNewText $logStatePattern
                Assert-True 'mod log reports method-layer state in {NATIVE_ACTIVE, ACTIVE}' ($modNewText -match $logStatePattern) $activeLogEvidence
            }
        }
    }

    # -----------------------------------------------------------------------
    # [5] native agent log assertions
    # -----------------------------------------------------------------------
    Write-Step '[5/6] native agent log assertions'
    if ($isM0) {
        # m0: the original assertions, unchanged.
        $jvmtiText = Read-TextShared $jvmtiLogPath
        if ($ExpectChannel -eq 'native') {
            if (-not $jvmtiText) {
                Add-Failure ('native agent log is missing or empty: ' + $jvmtiLogPath)
            } else {
                Assert-True 'native log has agent.getenv ok=1' ($jvmtiText -match 'agent\.getenv ok=1') (Get-MatchingLines $jvmtiText 'agent\.getenv ok=1')
                Assert-True 'native log has caps.result' ($jvmtiText -match 'event=caps\.result') (Get-MatchingLines $jvmtiText 'event=caps\.result')
                Assert-True 'native log has classes.summary' ($jvmtiText -match 'event=classes\.summary') (Get-MatchingLines $jvmtiText 'event=classes\.summary')
                $hookCount = ([regex]::Matches($jvmtiText, 'event=hook\.callback')).Count
                Write-Host ('  hook.callback count = ' + $hookCount)
                if ($hookCount -eq 0) { Write-Host '  note: no class load hook fired yet (server idle); count is informational only' }
            }
        } else {
            Write-Host '  skipped (ExpectChannel=java)'
        }
    } else {
        # Scenario mode: wait for the asynchronous agent threads (checkclasses
        # delay, jniops delay, watchdog ticks) before asserting.
        $requiredPatterns = @(Get-ScenarioRequiredPatterns)
        Write-Host ('  scenario      : ' + $Scenario)
        Write-Host ('  waiting up to ' + $TimeoutSec + 's for: ' + ($requiredPatterns -join ' '))
        $waitDeadline = $script:scenarioDeadline
        if (-not $waitDeadline) { $waitDeadline = (Get-Date).AddSeconds($TimeoutSec) }
        $abortPatterns = @(
            'event=patch\.reject',
            'event=jniops\.op\.fail',
            'agent\.getenv ok=0',
            'event=agent\.hook .*ok=0'
        )
        $waitResult = Wait-LogPatterns $jvmtiLogPath $requiredPatterns $waitDeadline $abortPatterns
        if ($waitResult.Aborted) {
            Write-Host ('  abort pattern matched, stopping the wait early: ' + $waitResult.AbortPattern)
        }
        if ($waitResult.Missing.Count -gt 0) {
            Write-Host ('  missing events: ' + ($waitResult.Missing -join ' '))
        }
        $jvmtiText = $waitResult.Text
        if (-not $jvmtiText) {
            Add-Failure ('native agent log is missing or empty: ' + $jvmtiLogPath)
        } else {
            Assert-ScenarioNativeAssertions $jvmtiText
            $hookCount = ([regex]::Matches($jvmtiText, 'event=hook\.callback')).Count
            Write-Host ('  hook.callback count = ' + $hookCount + ' (informational)')
            if ($script:attachLogPath) {
                Write-Host ('  attach log    : ' + $script:attachLogPath)
            }
        }
    }

    # -----------------------------------------------------------------------
    # [finally-like] stop + restore happen in the finally block below
    # -----------------------------------------------------------------------
} catch {
    Add-Failure ('unexpected error: ' + $_.Exception.Message)
} finally {
    if ($script:keepOpen) {
        Write-Step '[6/6] -KeepOpen: server and deployment left in place'
        Write-Host ('  server status: ' + (Invoke-ServerScript 'status'))
        Write-Host ('  deployed jar : ' + (Join-Path $script:modsDir (Split-Path -Leaf $ModJar)))
        Write-Host ('  jvm args     : ' + $script:jvmArgsPath)
        if ($script:backupDir) { Write-Host ('  backup dir   : ' + $script:backupDir) }
        if (-not $isM0) {
            Write-Host ('  scenario     : ' + $Scenario)
            Write-Host ('  native log   : ' + $script:jvmtiLogPath)
            if ($script:attachLogPath) { Write-Host ('  attach log   : ' + $script:attachLogPath) }
        }
        Write-Host '  restore later with: powershell -File tools\mc-native-verify.ps1 (normal run)'
    } else {
        Write-Step '[6/6] stop server and restore environment'
        Stop-ServerAndWait
        Restore-Environment
        Assert-True 'environment restored: server is stopped' (-not (Test-ServerRunning))
    }
}

# ---------------------------------------------------------------------------
# report
# ---------------------------------------------------------------------------

Write-Host ''
if ($script:failures.Count -eq 0) {
    Write-Host 'MC NATIVE VERIFY OK'
    if (-not $script:keepOpen) {
        # successful run: drop the temporary backup copies (restore already verified)
        if ($script:backupDir -and (Test-Path -LiteralPath $script:backupDir)) {
            $jvmBak = Join-Path $script:backupDir 'user_jvm_args.txt.bak'
            if (Test-Path -LiteralPath $jvmBak) { Remove-Item -LiteralPath $jvmBak -Force }
            $left = @(Get-ChildItem -LiteralPath $script:backupDir -Force -ErrorAction SilentlyContinue)
            if ($left.Count -eq 0) { Remove-Item -LiteralPath $script:backupDir -Force -ErrorAction SilentlyContinue }
        }
        if ($script:workDir -and (Test-Path -LiteralPath $script:workDir)) {
            Remove-Item -LiteralPath $script:workDir -Recurse -Force -ErrorAction SilentlyContinue
        }
    }
    exit 0
}

Write-Host 'MC NATIVE VERIFY FAILED'
Write-Host '  failed items:'
foreach ($f in $script:failures) { Write-Host ('  - ' + $f) }
if ($script:workDir -and (Test-Path -LiteralPath $script:workDir)) {
    Write-Host ('  diagnostics kept in: ' + $script:workDir)
}
if ($script:backupDir -and (Test-Path -LiteralPath $script:backupDir)) {
    Write-Host ('  backup dir kept in : ' + $script:backupDir)
}
if (-not $isM0) {
    Write-Host ('  scenario           : ' + $Scenario)
    Write-Host ('  native log         : ' + $script:jvmtiLogPath)
    if ($script:attachLogPath -and (Test-Path -LiteralPath $script:attachLogPath)) {
        Write-Host ('  attach log         : ' + $script:attachLogPath)
    }
}
exit 1
