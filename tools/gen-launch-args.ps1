# gen-launch-args.ps1
#
# Prints ready-to-paste startup arguments for the method-layer channel:
#   -agentpath:<absolute DLL>=<native options>   (native, preferred)
#   -javaagent:<absolute jar>=<java options>     (java fallback)
# and optionally -Djdk.attach.allowAttachSelf=true (tier 5 self-attach).
#
# Why startup args: an attach guard (the future attachguard) can only block the
# RUNTIME Agent_OnAttach entry. The startup -agentpath / -javaagent entry goes
# through Agent_OnLoad, before any guard exists, so it is the reliable entry once
# the guard ships. This script only PRINTS; it never writes a file and never
# starts a JVM with the arguments.
#
# The option strings are NOT re-implemented here: they come from the Java side
# (NativeChannel.defaultNativeOptions / NativeChannel.javaAgentOptions) through
# NativeChannel's tooling entry point, so the mod runtime and this generator can
# never drift into two formats.
#
# Targets (where the game directory is looked up; -GameDir always wins):
#   forge-client  %APPDATA%\.minecraft, %USERPROFILE%\.minecraft
#   forge-server  $PWD, C:\mcv\server, %USERPROFILE%\server
#   hmcl          %APPDATA%\.minecraft, %USERPROFILE%\.minecraft, %APPDATA%\HMCL\.minecraft
#   pcl           %APPDATA%\.minecraft, %USERPROFILE%\.minecraft, %APPDATA%\PCL\.minecraft
#   generic       $PWD (pass -GameDir for anything else)
#
# Usage:
#   powershell -ExecutionPolicy Bypass -File tools\gen-launch-args.ps1 -Target forge-server
#   powershell -ExecutionPolicy Bypass -File tools\gen-launch-args.ps1 -Target forge-client -GameDir "C:\Games\.minecraft"
#   ... -Dll <path> -AgentJar <path> -NativeOptions "sampleprefixes=net.minecraft.world.entity."
#   ... -JavaNativeAttach auto     # java line also pulls native via a premain helper
#   ... -IncludeSelfAttach         # also print -Djdk.attach.allowAttachSelf=true
#   ... -Watchdog 0                # disable the premain repair watchdog (default 15; see note below)
#   ... -NativeOnly | -JavaOnly    # print only one of the two lines
#
# Exit codes: 0 = printed; 1 = a required path is missing / invalid input.
#
# ASCII-only by design (Windows PowerShell 5.1 reads BOM-less scripts as ANSI).
[CmdletBinding()]
param(
    [Parameter(Mandatory = $true)]
    [ValidateSet('forge-client', 'forge-server', 'hmcl', 'pcl', 'generic')]
    [string]$Target,

    # Game directory (contains mods/ and logs/). Default: per-target candidates.
    [string]$GameDir = '',

    # Native DLL. Default: repo build-e6, then the local native toolchain output.
    [string]$Dll = '',

    # Agent jar. Default: newest agent\build\libs\star_sword_agent-*.jar.
    [string]$AgentJar = '',

    # Extra native agent options appended after log=<gameDir>/logs/... (comma separated).
    [string]$NativeOptions = '',

    # Java agent options (mode/targets/mapping/watchdog/watchdogprobe).
    [string]$JavaMode = 'bridge',
    [string]$JavaTargets = '',
    [string]$JavaMapping = '',
    # watchdog=15 is ON by default again (2026-12-12): the agent now defers every
    # retransform/reclaim until the server tick heartbeat has started and advanced
    # (`repair.deferred phase=loading` while mods load). The previous workaround was
    # `-Watchdog 0`, which cost the startup path its self-healing entirely.
    # 0 still means "no repair watchdog in the startup java line".
    [string]$Watchdog = '15',
    [string]$WatchdogProbe = '',

    # What the java line does about native:
    #   off  = native already loaded by the -agentpath line (default)
    #   auto = let the premain helper attach native early (java-only deployments)
    #   dll  = premain helper attaches -Dll explicitly
    [ValidateSet('off', 'auto', 'dll')]
    [string]$JavaNativeAttach = 'off',

    # Also print -Djdk.attach.allowAttachSelf=true (tier 5; not needed for startup).
    [switch]$IncludeSelfAttach,

    # Print only one of the two entry lines.
    [switch]$NativeOnly,
    [switch]$JavaOnly,

    # JDK used to run the Java-side option builder. Default: JAVA_HOME, then the pinned JDK.
    [string]$JavaHome = ''
)

$ErrorActionPreference = 'Stop'
$script:repoRoot = Split-Path -Parent $PSScriptRoot
$script:failures = @()

function Fail([string]$Message) {
    $script:failures += $Message
}

function Resolve-Jdk {
    if ($JavaHome) {
        if (Test-Path -LiteralPath (Join-Path $JavaHome 'bin\java.exe')) { return $JavaHome }
        Fail ('-JavaHome does not contain bin\java.exe: ' + $JavaHome)
        return $null
    }
    if ($env:JAVA_HOME -and (Test-Path -LiteralPath (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
        return $env:JAVA_HOME
    }
    $pinned = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
    if (Test-Path -LiteralPath (Join-Path $pinned 'bin\java.exe')) { return $pinned }
    Fail 'JDK not found (set JAVA_HOME or pass -JavaHome)'
    return $null
}

function Resolve-GameDir {
    if ($GameDir) {
        if (-not (Test-Path -LiteralPath $GameDir -PathType Container)) {
            Fail ('-GameDir is not a directory: ' + $GameDir)
            return $null
        }
        return (Resolve-Path -LiteralPath $GameDir).Path
    }
    $candidates = @()
    if ($env:STARSWORD_GAME_DIR) { $candidates += $env:STARSWORD_GAME_DIR }
    switch ($Target) {
        'forge-client' {
            if ($env:APPDATA) { $candidates += (Join-Path $env:APPDATA '.minecraft') }
            if ($env:USERPROFILE) { $candidates += (Join-Path $env:USERPROFILE '.minecraft') }
        }
        'forge-server' {
            # Prefer a real server tree (it has user_jvm_args.txt or mods/) over the
            # current directory: the generator must not silently target the repo.
            $candidates += 'C:\mcv\server'
            $candidates += (Get-Location).Path
            if ($env:USERPROFILE) { $candidates += (Join-Path $env:USERPROFILE 'server') }
        }
        'hmcl' {
            if ($env:APPDATA) {
                $candidates += (Join-Path $env:APPDATA '.minecraft')
                $candidates += (Join-Path $env:APPDATA 'HMCL\.minecraft')
            }
            if ($env:USERPROFILE) { $candidates += (Join-Path $env:USERPROFILE '.minecraft') }
        }
        'pcl' {
            if ($env:APPDATA) {
                $candidates += (Join-Path $env:APPDATA '.minecraft')
                $candidates += (Join-Path $env:APPDATA 'PCL\.minecraft')
            }
            if ($env:USERPROFILE) { $candidates += (Join-Path $env:USERPROFILE '.minecraft') }
        }
        default {
            $candidates += (Get-Location).Path
        }
    }
    foreach ($candidate in $candidates) {
        if ($candidate -and (Test-Path -LiteralPath $candidate -PathType Container)) {
            return (Resolve-Path -LiteralPath $candidate).Path
        }
    }    Fail ('game directory not found for target=' + $Target + '; pass -GameDir <dir>')
    return $null
}

function Resolve-Dll {
    if ($Dll) {
        if (-not (Test-Path -LiteralPath $Dll -PathType Leaf)) {
            Fail ('-Dll not found: ' + $Dll)
            return $null
        }
        return (Resolve-Path -LiteralPath $Dll).Path
    }
    $candidates = @()
    $candidates += (Join-Path $script:repoRoot 'native\starsword_jvmti\build-e6\starsword_jvmti.dll')
    $candidates += (Join-Path $script:repoRoot 'native\starsword_jvmti\build\starsword_jvmti.dll')
    $candidates += (Join-Path $script:repoRoot 'native\starsword_jvmti\build\Release\starsword_jvmti.dll')
    if ($env:LOCALAPPDATA) {
        $candidates += (Join-Path $env:LOCALAPPDATA 'native-toolchain\out\starsword_jvmti\starsword_jvmti.dll')
    }
    foreach ($candidate in $candidates) {
        if ($candidate -and (Test-Path -LiteralPath $candidate -PathType Leaf)) {
            return (Resolve-Path -LiteralPath $candidate).Path
        }
    }
    Fail 'native DLL not found; build native\starsword_jvmti or pass -Dll <path>'
    return $null
}

function Resolve-AgentJar {
    if ($AgentJar) {
        if (-not (Test-Path -LiteralPath $AgentJar -PathType Leaf)) {
            Fail ('-AgentJar not found: ' + $AgentJar)
            return $null
        }
        return (Resolve-Path -LiteralPath $AgentJar).Path
    }
    $newest = Get-ChildItem -LiteralPath (Join-Path $script:repoRoot 'agent\build\libs') `
        -Filter 'star_sword_agent-*.jar' -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($newest) { return $newest.FullName }
    Fail 'agent jar not found; run: gradlew :agent:jar (or pass -AgentJar <path>)'
    return $null
}

function Get-OptionStrings([string]$Jdk, [string]$Dir, [string]$NativeAttach) {
    # Ask the Java side for the exact option strings. No format is re-implemented here.
    $java = Join-Path $Jdk 'bin\java.exe'
    $javac = Join-Path $Jdk 'bin\javac.exe'
    $nativeChannel = Join-Path $script:repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\NativeChannel.java'
    $agentConfig = Join-Path $script:repoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\AgentConfig.java'
    $classPath = $null
    $tempDir = $null

    $built = Get-ChildItem -LiteralPath (Join-Path $script:repoRoot 'build\libs') `
        -Filter 'star_sword_mod-*.jar' -File -ErrorAction SilentlyContinue |
        Sort-Object LastWriteTime -Descending | Select-Object -First 1
    if ($built) {
        $classPath = $built.FullName
    } elseif ((Test-Path -LiteralPath $javac) -and (Test-Path -LiteralPath $nativeChannel)) {
        # No built jar yet: compile the two pure-JDK sources into a temp dir (removed below).
        $tempDir = Join-Path $env:TEMP ('ss-launchargs-' + [guid]::NewGuid().ToString('N').Substring(0, 8))
        New-Item -ItemType Directory -Force -Path $tempDir | Out-Null
        & $javac -encoding UTF-8 -d $tempDir $nativeChannel $agentConfig 2>&1 | Out-Null
        if ($LASTEXITCODE -ne 0) {
            Fail 'failed to compile NativeChannel/AgentConfig for option assembly'
            return $null
        }
        $classPath = $tempDir
    } else {
        Fail 'neither build\libs\star_sword_mod-*.jar nor javac is available for option assembly'
        return $null
    }

    $arguments = @(
        '-cp', $classPath,
        'cn.autoforged.star_sword_mod_1785589476.agent.NativeChannel',
        '--emit-options',
        '--game-dir', $Dir,
        '--mode', $JavaMode,
        '--nativeattach', $NativeAttach
    )
    # Only pass optional switches when they have a value: an empty value would
    # shift the whole option string (the Java side also guards against this).
    if ($Watchdog) { $arguments += @('--watchdog', $Watchdog) }
    if ($WatchdogProbe) { $arguments += @('--watchdogprobe', $WatchdogProbe) }
    if ($NativeOptions) { $arguments += @('--native-extra', $NativeOptions) }
    if ($JavaTargets) { $arguments += @('--targets', $JavaTargets) }
    if ($JavaMapping) { $arguments += @('--mapping', $JavaMapping) }

    $output = & $java $arguments 2>&1
    if ($tempDir) { Remove-Item -LiteralPath $tempDir -Recurse -Force -ErrorAction SilentlyContinue }
    if ($LASTEXITCODE -ne 0) {
        Fail ('Java-side option assembly failed (exit ' + $LASTEXITCODE + ')')
        return $null
    }
    $native = ''
    $javaOptions = ''
    foreach ($line in $output) {
        $text = [string]$line
        if ($text.StartsWith('native.options=')) { $native = $text.Substring('native.options='.Length) }
        if ($text.StartsWith('java.options=')) { $javaOptions = $text.Substring('java.options='.Length) }
    }
    if (-not $native -or -not $javaOptions) {
        Fail 'Java-side option assembly printed no option lines'
        return $null
    }
    return [pscustomobject]@{ Native = $native; Java = $javaOptions }
}

# ---------------------------------------------------------------------------
# resolve inputs
# ---------------------------------------------------------------------------
$jdk = Resolve-Jdk
$dir = Resolve-GameDir
$dllPath = $null
$jarPath = $null
if (-not $JavaOnly) { $dllPath = Resolve-Dll }
if (-not $NativeOnly) { $jarPath = Resolve-AgentJar }

$script:gameDirWarning = ''
if ($dir) {
    # The native options string is comma/semicolon separated: a comma in the log
    # path would silently split it into bogus segments. Reject early.
    if ($dir -match '[,;]') {
        Fail ('game directory contains "," or ";" which breaks native agent options: ' + $dir)
    }
    # A Minecraft game dir normally has mods/ and/or user_jvm_args.txt. Do not
    # fail (fresh installs exist), but make it obvious when we may have picked
    # the wrong directory.
    if (-not (Test-Path -LiteralPath (Join-Path $dir 'mods')) -and
        -not (Test-Path -LiteralPath (Join-Path $dir 'user_jvm_args.txt'))) {
        $script:gameDirWarning = ('game directory has no mods/ or user_jvm_args.txt; pass -GameDir if this is wrong: ' + $dir)
    }
}

$nativeAttachValue = switch ($JavaNativeAttach) {
    'auto' { 'auto' }
    'dll' { if ($dllPath) { $dllPath } else { 'auto' } }
    default { 'off' }
}

$options = $null
if ($jdk -and $dir) {
    # Only the requested line(s) need assembling, but one call returns both.
    $options = Get-OptionStrings $jdk $dir $nativeAttachValue
}

if ($script:failures.Count -gt 0) {
    Write-Host 'GEN LAUNCH ARGS FAILED'
    foreach ($failure in $script:failures) { Write-Host ('  - ' + $failure) }
    exit 1
}

$selfAttachArg = '-Djdk.attach.allowAttachSelf=true'

Write-Host ('# target        : ' + $Target)
Write-Host ('# game dir      : ' + $dir)
Write-Host ('# native DLL    : ' + $(if ($dllPath) { $dllPath } else { '<skipped>' }))
Write-Host ('# agent jar     : ' + $(if ($jarPath) { $jarPath } else { '<skipped>' }))
if ($script:gameDirWarning) { Write-Host ('# warning       : ' + $script:gameDirWarning) }
Write-Host ''
Write-Host '# Startup arguments (paste one line per argument).'
Write-Host '# -agentpath is the native entry: Agent_OnLoad runs before any attach guard exists.'
if ($dir -match '\s') {
    Write-Host '# note: the game directory contains spaces; quote the whole argument when pasting.'
}
Write-Host ''
if (-not $JavaOnly) {
    Write-Host '# native (preferred)'
    Write-Host ('-agentpath:' + $dllPath + '=' + $options.Native)
    Write-Host ''
}
if (-not $NativeOnly) {
    Write-Host '# java fallback (java hooks; nativeattach=' + $JavaNativeAttach + '; watchdog=' + $Watchdog + ')'
if ($JavaMode -eq 'bridge' -and $Watchdog -eq '0') {
    Write-Host '# NOTE: watchdog=0 disables the premain repair watchdog: the startup java path'
    Write-Host '#       loses self-healing (overwrites of our injections are not repaired).'
}
Write-Host ('-javaagent:' + $jarPath + '=' + $options.Java)
    Write-Host ''
}Write-Host '# optional: tier 5 in-process self-attach (only needed for runtime attach, not for startup)'
if ($IncludeSelfAttach) {
    Write-Host $selfAttachArg
} else {
    Write-Host ('# ' + $selfAttachArg)
}
Write-Host ''
Write-Host '# When both lines are used, the mod skips its runtime helper attach (startup entry wins).'
exit 0
