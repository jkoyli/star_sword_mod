<#
.SYNOPSIS
    Read-only premain check for star_sword_mod 2.5.0.

.DESCRIPTION
    Checks two independent facts and prints a warning when either is missing:

      1. <GameDir>\logs\star_sword_early.marker exists
         (written by the ModLauncher ITDS/ITS early-entry services).
      2. The launch arguments contain -agentpath: or -javaagent:
         BEFORE -jar, in <GameDir>\user_jvm_args.txt and/or the command
         line of -Pid.

    The script never edits any file. When a check fails it prints the
    command that prints ready-to-paste arguments (tools\gen-launch-args.ps1)
    and exits 2. Pasting those arguments is left to the operator.

    Launch-argument notes:
      - Forge servers read user_jvm_args.txt (one argument per line, # comments).
      - Client launchers (HMCL/PCL) usually keep JVM args outside the game dir;
        pass -Pid after the game starts to check the live process.
      - A Forge server may put -jar in win_args.txt, so "no -jar found" is
        reported as a note, not a failure.

.PARAMETER GameDir
    Game directory that contains logs\ and optionally user_jvm_args.txt.
    When omitted, tries $env:STARSWORD_GAME_DIR, the current directory,
    %APPDATA%\.minecraft and %USERPROFILE%\.minecraft.

.PARAMETER ProcessId
    Optional process id (also accepted as -Pid). When set, the process
    command line is checked too. Use this for a running client/server whose
    arguments are not in user_jvm_args.txt.

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File tools\supervisor\check-premain.ps1 -GameDir "C:\mcv\server"

.EXAMPLE
    powershell -ExecutionPolicy Bypass -File tools\supervisor\check-premain.ps1 -GameDir "C:\Games\.minecraft" -Pid 12345

.NOTES
    Exit codes: 0 = OK, 2 = warning, 1 = bad input (no game directory).
    Read-only: this script only calls Write-Host/Get-Content/Get-CimInstance;
    it does not start Java, does not call gen-launch-args.ps1, and does not
    change any configuration file.
#>
[CmdletBinding()]
param(
    [string]$GameDir = '',

    # -Pid is an alias: $PID itself is a read-only PowerShell automatic variable.
    [Alias('Pid')]
    [int]$ProcessId = 0
)

$ErrorActionPreference = 'Continue'
$script:warnings = New-Object System.Collections.Generic.List[string]

function Emit-Ok([string]$Message) {
    Write-Host ('[OK]   ' + $Message)
}

function Emit-Warn([string]$Message) {
    Write-Host ('[WARN] ' + $Message)
    [void]$script:warnings.Add($Message)
}

function Emit-Note([string]$Message) {
    Write-Host ('[note] ' + $Message)
}

# ---------------------------------------------------------------- game dir
if ([string]::IsNullOrWhiteSpace($GameDir)) {
    $candidates = New-Object System.Collections.Generic.List[string]
    if (-not [string]::IsNullOrWhiteSpace($env:STARSWORD_GAME_DIR)) {
        [void]$candidates.Add($env:STARSWORD_GAME_DIR)
    }
    [void]$candidates.Add((Get-Location).Path)
    if (-not [string]::IsNullOrWhiteSpace($env:APPDATA)) {
        [void]$candidates.Add((Join-Path $env:APPDATA '.minecraft'))
    }
    if (-not [string]::IsNullOrWhiteSpace($env:USERPROFILE)) {
        [void]$candidates.Add((Join-Path $env:USERPROFILE '.minecraft'))
    }
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath $candidate -PathType Container) {
            $GameDir = (Resolve-Path -LiteralPath $candidate).Path
            Emit-Note ('game dir not passed; using ' + $GameDir)
            break
        }
    }
}

if ([string]::IsNullOrWhiteSpace($GameDir)) {
    Write-Host '[FAIL] game directory not found; pass -GameDir <dir>'
    exit 1
}

if (-not (Test-Path -LiteralPath $GameDir -PathType Container)) {
    Emit-Warn ('game directory not found: ' + $GameDir)
    Write-Host ''
    Write-Host 'CHECK PREMAIN: WARN (1 warning)'
    exit 2
}

$resolvedGameDir = (Resolve-Path -LiteralPath $GameDir).Path

# ---------------------------------------------------------------- marker
$marker = Join-Path $resolvedGameDir 'logs\star_sword_early.marker'
if (Test-Path -LiteralPath $marker -PathType Leaf) {
    Emit-Ok ('early marker found: ' + $marker)
    $markerLines = @(Get-Content -LiteralPath $marker -TotalCount 50 -ErrorAction SilentlyContinue)
    $orderLine = $markerLines | Where-Object { $_ -match '^\s*order\.premain\s*=' } | Select-Object -First 1
    if ($orderLine) {
        $orderText = ([string]$orderLine).Trim()
        if ($orderText -match '=\s*later\s*$') {
            Emit-Warn ('marker reports order.premain=later: ' + $orderText)
        }
        else {
            Emit-Ok ('marker order: ' + $orderText)
        }
    }
    else {
        Emit-Note 'marker has no order.premain line (older marker format); existence is still evidence that early entry ran'
    }
}
else {
    Emit-Warn ('early marker missing: ' + $marker + ' (premain/ModLauncher early entry did not run, or -GameDir is not the game working directory)')
}

# ---------------------------------------------------------------- args
function Get-ArgTokens([string]$Text) {
    $tokens = New-Object System.Collections.Generic.List[string]
    if ([string]::IsNullOrWhiteSpace($Text)) {
        return @()
    }
    foreach ($line in ($Text -split "`r?`n")) {
        $trimmed = $line.Trim()
        if ($trimmed.Length -eq 0) { continue }
        if ($trimmed.StartsWith('#')) { continue }
        foreach ($match in [regex]::Matches($trimmed, '"[^"]*"|\S+')) {
            $value = $match.Value
            if ($value.Length -ge 2 -and $value.StartsWith('"') -and $value.EndsWith('"')) {
                $value = $value.Substring(1, $value.Length - 2)
            }
            [void]$tokens.Add($value)
        }
    }
    return ,$tokens.ToArray()
}

function Test-AgentOrder([string]$Label, [string[]]$Tokens) {
    $agentIndex = -1
    $jarIndex = -1
    $kind = ''
    if ($null -eq $Tokens) { $Tokens = @() }

    for ($i = 0; $i -lt $Tokens.Count; $i++) {
        $token = [string]$Tokens[$i]
        if ($agentIndex -lt 0) {
            if ($token -match '^-agentpath(:|$)') {
                $agentIndex = $i
                $kind = '-agentpath'
            }
            elseif ($token -match '^-javaagent(:|$)') {
                $agentIndex = $i
                $kind = '-javaagent'
            }
        }
        if ($jarIndex -lt 0 -and $token -match '^-jar($|:)') {
            $jarIndex = $i
        }
    }

    if ($agentIndex -lt 0) {
        Emit-Warn ($Label + ': no -agentpath: / -javaagent: argument found')
        return
    }
    if ($jarIndex -lt 0) {
        Emit-Ok ($Label + ': ' + $kind + ' present; no -jar in the checked args (launcher may wrap it)')
        return
    }
    if ($agentIndex -lt $jarIndex) {
        Emit-Ok ($Label + ': ' + $kind + ' at #' + $agentIndex + ' is before -jar at #' + $jarIndex)
    }
    else {
        Emit-Warn ($Label + ': ' + $kind + ' at #' + $agentIndex + ' is AFTER -jar at #' + $jarIndex + '; the JVM ignores agents after -jar')
    }
}

$checkedAny = $false

$jvmArgsFile = Join-Path $resolvedGameDir 'user_jvm_args.txt'
if (Test-Path -LiteralPath $jvmArgsFile -PathType Leaf) {
    $checkedAny = $true
    $text = Get-Content -LiteralPath $jvmArgsFile -Raw -ErrorAction SilentlyContinue
    $tokens = [string[]](Get-ArgTokens ([string]$text))
    Test-AgentOrder 'user_jvm_args.txt' $tokens
}
else {
    Emit-Note ('no user_jvm_args.txt in ' + $resolvedGameDir + ' (client launchers keep JVM args outside the game dir)')
}

if ($ProcessId -gt 0) {
    $checkedAny = $true
    $procs = @(Get-CimInstance Win32_Process -Filter ('ProcessId = ' + $ProcessId) -ErrorAction SilentlyContinue)
    if ($procs.Count -eq 0) {
        Emit-Warn ('pid not found: ' + $ProcessId)
    }
    else {
        $proc = $procs[0]
        if ([string]::IsNullOrWhiteSpace([string]$proc.CommandLine)) {
            Emit-Warn ('cannot read the command line of pid ' + $ProcessId + ' (permission denied?)')
        }
        else {
            $tokens = [string[]](Get-ArgTokens ([string]$proc.CommandLine))
            Test-AgentOrder ('pid ' + $ProcessId) $tokens
        }
    }
}
else {
    Emit-Note 'no -Pid: the live process command line was not checked'
}

if (-not $checkedAny) {
    Emit-Warn 'no launch-args source could be checked (no user_jvm_args.txt and no -Pid)'
}

# ---------------------------------------------------------------- summary
Write-Host ''
if ($script:warnings.Count -eq 0) {
    Write-Host 'CHECK PREMAIN: OK (0 warnings)'
    exit 0
}

Write-Host ('CHECK PREMAIN: WARN (' + $script:warnings.Count + ' warning(s))')
Write-Host ''
Write-Host 'Suggested fix (this script does NOT edit any file):'

$target = 'forge-client'
if (Test-Path -LiteralPath $jvmArgsFile -PathType Leaf) {
    $target = 'forge-server'
}
elseif (Test-Path -LiteralPath (Join-Path $resolvedGameDir 'server.properties') -PathType Leaf) {
    $target = 'forge-server'
}

Write-Host ('  powershell -ExecutionPolicy Bypass -File tools\gen-launch-args.ps1 -Target ' + $target + ' -GameDir "' + $resolvedGameDir + '"')
Write-Host '  Paste the printed -agentpath / -javaagent lines into user_jvm_args.txt (server)'
Write-Host '  or the launcher JVM-args box (client), BEFORE -jar, then restart the game.'
Write-Host '  Then rerun this check. See tools/supervisor/README.md for the criteria.'
exit 2
