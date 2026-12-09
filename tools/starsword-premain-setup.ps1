<#
.SYNOPSIS
  Stage the star_sword agent jar for the "E6" JAVA_TOOL_OPTIONS premain entry.

.DESCRIPTION
  The E6 entry injects a java agent through the JAVA_TOOL_OPTIONS environment variable
  (-javaagent:<jar>=mode=probe). It needs NO external process and runs BEFORE ModLauncher,
  which makes it the earliest available entry point. It can also load a load-time patch set
  through the agent's patchdir option:
  -javaagent:<jar>=mode=patch,patchdir=<dir>
  Two facts from the client evidence run (the "E6 env premain" evidence log under
  _research/04-.../logs/, dated 2026-12-09) drive this script:

    1) When the agent jar path contains a specific "compat" fragment, the adversary's
       self-restart watchdog does not treat the -javaagent as dirty (its path-substring
       exemption) and therefore does not restart the game. The caller supplies that
       fragment through -CompatPathSegment; this tool deliberately does NOT hardcode any
       opponent/mod name (examples use the neutral placeholder <compat-segment>).
    2) If a restart still happens, the command line is rebuilt (dropping -javaagent and
       -Dstar_sword.*) but environment variables are inherited by the child JVM, so the
       premain still runs on the restarted JVM. Anything driven by -D switches must
       therefore live in config/star_sword/agent.properties instead (see handover doc 3.1b).

  This script only stages files under <GameDir>\config\star_sword\premain\<CompatPathSegment>\
  and prints instructions. It never changes system/user environment variables and never
  starts Minecraft.

  The JAVA_TOOL_OPTIONS value is ONE whitespace-delimited token: the agent options may not
  contain whitespace, double quotes or (for patchdir=) commas. The tool rejects such values
  before writing anything.

.PARAMETER GameDir
  Game directory (instance dir) that contains config/ and logs/. Default:
  %APPDATA%\.minecraft\versions\1.20.1-Forge

.PARAMETER AgentJar
  Agent jar to stage. Default: newest agent\build\libs\star_sword_agent-*.jar in this repo.

.PARAMETER CompatPathSegment
  Required. A single path segment used as an extra directory level under
  config/star_sword/premain/. The caller chooses a value that its own runtime treats as a
  trusted agent path (neutral placeholder used in examples: compat-segment). Allowed
  characters: A-Z a-z 0-9 . _ -
  No path separators, no "." / "..".

.PARAMETER AgentOptions
  Optional. Raw agent options appended after "-javaagent:<staged jar>=" (default mode=probe).
  Example (neutral): "mode=patch,patchdir=D:\patches\my-patchdir".
  If it contains patchdir=<dir>, that directory is validated exactly like -PatchDir.
  Mutually exclusive with -PatchDir.

.PARAMETER PatchDir
  Optional shortcut for "-AgentOptions mode=patch,patchdir=<dir>". Validates the patch set
  before writing anything: directory exists, manifest.tsv is readable, every data row has
  exactly 4 TAB-separated columns (internalName / origClassSha256Hex / patchedClassSha256Hex
  / methodCount), classes/<internalName>.class exists and its SHA-256 matches column 3.
  Fails with a clear error (no file written) if validation fails. Mutually exclusive with
  -AgentOptions.

.PARAMETER ClientLaunchBat
  Optional. Path to the launcher/start .bat that the generated wrapper cmd should call.

.PARAMETER WriteLauncherCmd
  Optional. Write a wrapper .cmd (set JAVA_TOOL_OPTIONS + call ClientLaunchBat or a TODO
  placeholder) to this path. A launcher shortcut can point at the wrapper.

.PARAMETER Verify
  Default true. After copying, re-read the staged jar: SHA-256 must match the source and the
  MANIFEST must still contain Premain-Class. The source jar MANIFEST is always validated first.

.PARAMETER DryRun
  Print the plan, the exact JAVA_TOOL_OPTIONS line that would be used, the validation
  results and a post-launch verification checklist, without creating/copying any file.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File tools\starsword-premain-setup.ps1 ^
      -CompatPathSegment compat-segment

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File tools\starsword-premain-setup.ps1 ^
      -CompatPathSegment compat-segment -PatchDir D:\patches\my-patchdir -DryRun

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File tools\starsword-premain-setup.ps1 ^
      -GameDir "D:\mc\instance" -AgentJar "agent\build\libs\star_sword_agent-1.0.0.jar" ^
      -CompatPathSegment compat-segment -AgentOptions "mode=patch,patchdir=D:\patches\p1" ^
      -WriteLauncherCmd "D:\mc\start-with-starsword.cmd" ^
      -ClientLaunchBat "D:\mc\HMCL.launch.bat"

.EXAMPLE
  # Dry run: show what would be staged, write nothing.
  powershell -NoProfile -ExecutionPolicy Bypass -File tools\starsword-premain-setup.ps1 ^
      -CompatPathSegment compat-segment -DryRun
#>
[CmdletBinding()]
param(
    [string]$GameDir = (Join-Path $env:APPDATA '.minecraft\versions\1.20.1-Forge'),
    [string]$AgentJar = '',
    [Parameter(Mandatory = $true)][string]$CompatPathSegment,
    [string]$AgentOptions = '',
    [string]$PatchDir = '',
    [string]$ClientLaunchBat = '',
    [string]$WriteLauncherCmd = '',
    [bool]$Verify = $true,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'

$DEFAULT_AGENT_OPTIONS = 'mode=probe'

function Write-Info([string]$Message) {
    Write-Host ('[info] ' + $Message)
}

function Write-Ok([string]$Message) {
    Write-Host ('[ ok ] ' + $Message) -ForegroundColor Green
}

function Write-Warn([string]$Message) {
    Write-Host ('[warn] ' + $Message) -ForegroundColor Yellow
}

# Read META-INF/MANIFEST.MF from a jar (plain JDK zip APIs, no JVM start).
function Read-JarManifest([string]$JarPath) {
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::OpenRead($JarPath)
    try {
        $entry = $zip.GetEntry('META-INF/MANIFEST.MF')
        if (-not $entry) { return $null }
        $reader = New-Object System.IO.StreamReader($entry.Open())
        try {
            return $reader.ReadToEnd()
        } finally {
            $reader.Close()
        }
    } finally {
        $zip.Dispose()
    }
}

# Unfold MANIFEST continuation lines (a header may wrap with a single leading space).
function Expand-Manifest([string]$ManifestText) {
    if ([string]::IsNullOrEmpty($ManifestText)) { return '' }
    return ($ManifestText -replace "\r?\n ", '')
}

function Assert-PremainCapable([string]$JarPath, [string]$Label) {
    $manifest = Read-JarManifest $JarPath
    if ($null -eq $manifest) {
        throw ($Label + ' has no META-INF/MANIFEST.MF: ' + $JarPath)
    }
    $flat = Expand-Manifest $manifest
    if ($flat -notmatch '(?m)^Premain-Class:\s*\S+') {
        throw ($Label + ' MANIFEST has no Premain-Class (not usable for the E6 env premain entry): ' + $JarPath)
    }
    if ($flat -notmatch '(?m)^Agent-Class:\s*\S+') {
        throw ($Label + ' MANIFEST has no Agent-Class (attach entry missing): ' + $JarPath)
    }
}

function Get-Sha256([string]$Path) {
    return (Get-FileHash -LiteralPath $Path -Algorithm SHA256).Hash.ToLower()
}

function Get-RepoRoot {
    return (Resolve-Path (Join-Path $PSScriptRoot '..')).Path
}

# Validate a load-time patch directory (same contract as the native patchdir):
#   manifest.tsv  4 TAB columns: internalName / origClassSha256Hex / patchedClassSha256Hex / methodCount
#   classes/<internalName>.class for every manifest row
# Returns a summary object; throws with an actionable message when the contract is broken.
function Assert-PatchDir([string]$PatchDirPath) {
    if ([string]::IsNullOrWhiteSpace($PatchDirPath)) {
        throw '-PatchDir is empty'
    }
    if (-not (Test-Path -LiteralPath $PatchDirPath -PathType Container)) {
        throw ('patch dir not found: ' + $PatchDirPath + ' (expected a directory containing manifest.tsv and classes\)')
    }
    $resolvedDir = (Resolve-Path -LiteralPath $PatchDirPath).Path
    if ($resolvedDir -match '\s') {
        throw ('patch dir path contains whitespace, which breaks the single-token JAVA_TOOL_OPTIONS value: ' + $resolvedDir + ' (use a path without spaces)')
    }
    if ($resolvedDir -match ',') {
        throw ('patch dir path contains a comma, which breaks the comma-separated agent options: ' + $resolvedDir + ' (move the patch dir to a path without commas)')
    }
    $manifestPath = Join-Path $resolvedDir 'manifest.tsv'
    if (-not (Test-Path -LiteralPath $manifestPath -PathType Leaf)) {
        throw ('patch dir has no manifest.tsv: ' + $resolvedDir + ' (build the patch set first; see the patchdir contract in the handover doc 3.2)')
    }
    $classesDir = Join-Path $resolvedDir 'classes'
    if (-not (Test-Path -LiteralPath $classesDir -PathType Container)) {
        throw ('patch dir has no classes\ directory: ' + $resolvedDir)
    }
    $classFiles = @(Get-ChildItem -LiteralPath $classesDir -Filter '*.class' -File -ErrorAction SilentlyContinue)
    if ($classFiles.Count -eq 0) {
        throw ('patch dir classes\ contains no .class files: ' + $classesDir)
    }
    try {
        $manifestLines = @(Get-Content -LiteralPath $manifestPath -Encoding UTF8 -ErrorAction Stop)
    } catch {
        throw ('patch dir manifest.tsv is not readable: ' + $manifestPath + ' (' + $_.Exception.Message + ')')
    }
    $entries = 0
    $lineNo = 0
    foreach ($line in $manifestLines) {
        $lineNo++
        if ($null -eq $line) { continue }
        $trimmed = $line.Trim()
        if ($trimmed.Length -eq 0) { continue }
        if ($trimmed.StartsWith('#')) { continue }
        $cols = $trimmed -split "`t"
        if ($cols.Count -ne 4) {
            throw ('manifest.tsv line ' + $lineNo + ' has ' + $cols.Count + ' TAB-separated column(s), expected 4 (internalName / origClassSha256Hex / patchedClassSha256Hex / methodCount): ' + $manifestPath)
        }
        $internalName = $cols[0].Trim()
        if ([string]::IsNullOrWhiteSpace($internalName)) {
            throw ('manifest.tsv line ' + $lineNo + ': empty internalName (column 1)')
        }
        if ($cols[1].Trim() -notmatch '^[0-9a-fA-F]{64}$') {
            throw ('manifest.tsv line ' + $lineNo + ': column 2 is not a 64-hex SHA-256: ' + $cols[1])
        }
        if ($cols[2].Trim() -notmatch '^[0-9a-fA-F]{64}$') {
            throw ('manifest.tsv line ' + $lineNo + ': column 3 is not a 64-hex SHA-256: ' + $cols[2])
        }
        if ($cols[3].Trim() -notmatch '^[0-9]+$') {
            throw ('manifest.tsv line ' + $lineNo + ': column 4 is not an integer methodCount: ' + $cols[3])
        }
        $expectedClass = Join-Path $classesDir ($internalName + '.class')
        if (-not (Test-Path -LiteralPath $expectedClass -PathType Leaf)) {
            throw ('manifest.tsv line ' + $lineNo + ' names ' + $internalName + ' but classes\' + $internalName + '.class is missing')
        }
        if ((Get-Item -LiteralPath $expectedClass).Length -eq 0) {
            throw ('patch class file is empty: ' + $expectedClass)
        }
        $actualPatchedSha = Get-Sha256 $expectedClass
        if ($actualPatchedSha -ne $cols[2].Trim().ToLower()) {
            throw ('patch class file SHA-256 does not match manifest column 3 (stale/partial patch dir?): ' + $expectedClass + ' expected=' + $cols[2].Trim().ToLower() + ' actual=' + $actualPatchedSha)
        }
        $entries++
    }
    if ($entries -eq 0) {
        throw ('manifest.tsv has no data rows (expected one 4-column row per patched class): ' + $manifestPath)
    }
    return [pscustomobject]@{
        Dir        = $resolvedDir
        Manifest   = $manifestPath
        Classes    = $classesDir
        Entries    = $entries
        ClassFiles = $classFiles.Count
    }
}

# Extract "patchdir=<dir>" from a raw agent-options string (comma/semicolon separated).
function Get-PatchDirFromOptions([string]$Options) {
    $match = [regex]::Match($Options, '(?i)(?:^|[,;])patchdir=([^,;]+)')
    if ($match.Success) { return $match.Groups[1].Value.Trim() }
    return ''
}

try {
    $repoRoot = Get-RepoRoot

    # ---- validate caller-supplied compat path segment (no opponent name hardcoded) ----
    if ([string]::IsNullOrWhiteSpace($CompatPathSegment)) {
        throw '-CompatPathSegment is required (a single safe path segment chosen by the caller, e.g. compat-segment)'
    }
    $segment = $CompatPathSegment.Trim()
    if ($segment.Length -gt 64) {
        throw ('-CompatPathSegment is too long (>64 chars): ' + $segment)
    }
    if ($segment -notmatch '^[A-Za-z0-9._-]+$' -or $segment -eq '.' -or $segment -eq '..') {
        throw ('-CompatPathSegment must be ONE simple path segment (A-Z a-z 0-9 . _ -), no separators, not "." / "..": ' + $segment)
    }

    # ---- resolve agent options (default mode=probe = unchanged legacy behavior) ----
    if (-not [string]::IsNullOrWhiteSpace($AgentOptions) -and -not [string]::IsNullOrWhiteSpace($PatchDir)) {
        throw 'use either -AgentOptions or -PatchDir, not both (-PatchDir is the shortcut for "mode=patch,patchdir=<dir>")'
    }
    $patchInfo = $null
    $agentOptionsText = $DEFAULT_AGENT_OPTIONS
    if (-not [string]::IsNullOrWhiteSpace($AgentOptions)) {
        $agentOptionsText = $AgentOptions.Trim()
        if ($agentOptionsText -match '\s') {
            throw ('-AgentOptions may not contain whitespace (JAVA_TOOL_OPTIONS is split on whitespace): ' + $agentOptionsText)
        }
        if ($agentOptionsText -match '"') {
            throw ('-AgentOptions may not contain double quotes: ' + $agentOptionsText)
        }
        if ($agentOptionsText -notmatch '=') {
            throw ('-AgentOptions does not look like key=value option list: ' + $agentOptionsText)
        }
        $embeddedPatchDir = Get-PatchDirFromOptions $agentOptionsText
        if ($embeddedPatchDir.Length -gt 0) {
            $patchInfo = Assert-PatchDir $embeddedPatchDir
        } elseif ($agentOptionsText -match '(?i)(^|[,;])mode=patch($|[,;])') {
            Write-Warn '-AgentOptions selects mode=patch but has no patchdir=...; the agent will log patch.disabled reason=noPatchDir and stage no patches'
        }
    } elseif (-not [string]::IsNullOrWhiteSpace($PatchDir)) {
        $patchInfo = Assert-PatchDir $PatchDir
        $agentOptionsText = 'mode=patch,patchdir=' + $patchInfo.Dir
    } else {
        $agentOptionsText = $DEFAULT_AGENT_OPTIONS
    }

    # ---- resolve game dir ----
    if ([string]::IsNullOrWhiteSpace($GameDir) -or -not (Test-Path -LiteralPath $GameDir -PathType Container)) {
        throw ('game dir not found: ' + $GameDir + ' (pass -GameDir <path to the instance dir that contains config\ and logs\>)')
    }
    $gameDirResolved = (Resolve-Path -LiteralPath $GameDir).Path

    # ---- resolve agent jar (explicit or newest build output) ----
    $sourceJar = $null
    if (-not [string]::IsNullOrWhiteSpace($AgentJar)) {
        if (-not (Test-Path -LiteralPath $AgentJar -PathType Leaf)) {
            throw ('-AgentJar not found: ' + $AgentJar)
        }
        $sourceJar = (Resolve-Path -LiteralPath $AgentJar).Path
    } else {
        $libsDir = Join-Path $repoRoot 'agent\build\libs'
        $candidate = $null
        if (Test-Path -LiteralPath $libsDir -PathType Container) {
            $candidate = Get-ChildItem -LiteralPath $libsDir -Filter 'star_sword_agent-*.jar' -File -ErrorAction SilentlyContinue |
                Sort-Object LastWriteTime -Descending | Select-Object -First 1
        }
        if (-not $candidate) {
            throw ('agent jar not found under ' + $libsDir + '; build it first with: gradlew :agent:jar (or pass -AgentJar)')
        }
        $sourceJar = $candidate.FullName
    }

    # ---- read-only validation of the source jar ----
    Assert-PremainCapable $sourceJar 'source agent jar'
    $sourceSha = Get-Sha256 $sourceJar

    $targetDir = Join-Path $gameDirResolved (Join-Path 'config\star_sword\premain' $segment)
    $targetJar = Join-Path $targetDir 'star_sword_agent.jar'
    $agentArg = '-javaagent:' + $targetJar + '=' + $agentOptionsText
    $usageLine = 'set "JAVA_TOOL_OPTIONS=' + $agentArg + '"'

    if (-not [string]::IsNullOrWhiteSpace($ClientLaunchBat) -and -not (Test-Path -LiteralPath $ClientLaunchBat -PathType Leaf)) {
        throw ('-ClientLaunchBat not found: ' + $ClientLaunchBat)
    }

    Write-Info ('repo root       : ' + $repoRoot)
    Write-Info ('game dir        : ' + $gameDirResolved)
    Write-Info ('source agent jar: ' + $sourceJar)
    Write-Info ('source sha256   : ' + $sourceSha)
    Write-Info ('compat segment  : ' + $segment)
    Write-Info ('staged jar      : ' + $targetJar)
    if ($agentOptionsText -ne $DEFAULT_AGENT_OPTIONS) {
        Write-Info ('agent options   : ' + $agentOptionsText)
    }
    if ($patchInfo) {
        Write-Info ('patch dir       : ' + $patchInfo.Dir)
        Write-Ok ('patch dir verified (manifest.tsv: ' + $patchInfo.Entries + ' valid 4-column row(s); classes\: ' + $patchInfo.ClassFiles + ' .class file(s))')
    }

    if ($DryRun) {
        Write-Info 'dry-run: nothing will be created or copied'
        Write-Host ''
        Write-Host '=== dry-run: JAVA_TOOL_OPTIONS that would be used (this script writes no env) ==='
        Write-Host ('  set "JAVA_TOOL_OPTIONS=' + $agentArg + '"')
        Write-Host ('  $env:JAVA_TOOL_OPTIONS = "' + $agentArg + '"')
        Write-Host ('  setx JAVA_TOOL_OPTIONS "' + $agentArg + '"')
        Write-Host ''
        Write-Host '=== dry-run: validation results ==='
        Write-Host ('  agent jar       : OK (' + $sourceJar + ')')
        Write-Host ('                    MANIFEST Premain-Class/Agent-Class present, sha256=' + $sourceSha)
        Write-Host ('  compat segment  : OK (' + $segment + ')')
        Write-Host ('  staged jar path : would be created: ' + $targetJar)
        Write-Host ('  agent options   : OK (' + $agentOptionsText + ')')
        if ($patchInfo) {
            Write-Host ('  patch dir       : OK entries=' + $patchInfo.Entries + ' classes=' + $patchInfo.ClassFiles + ' dir=' + $patchInfo.Dir)
        } elseif ($agentOptionsText -match '(?i)patchdir=') {
            Write-Host '  patch dir       : not re-validated (pass -PatchDir to enable the patchdir contract check)'
        } else {
            Write-Host '  patch dir       : n/a (no patchdir= in the agent options)'
        }
        if (-not [string]::IsNullOrWhiteSpace($WriteLauncherCmd)) {
            Write-Host ('  wrapper cmd     : would be written: ' + $WriteLauncherCmd)
        }
        Write-Host ''
        Write-Host '=== dry-run: verification checklist (after launching through this env) ==='
        Write-Host '  1) game stderr contains: Picked up JAVA_TOOL_OPTIONS: -javaagent:<staged jar>=<agent options>'
        Write-Host '  2) <gameDir>\logs\starsword-agent.log gets a NEW session block with "loaded via premain"'
        $checklistNext = 3
        if ($patchInfo -or ($agentOptionsText -match '(?i)mode=patch')) {
            if ($patchInfo) {
                Write-Host ('  3) patch mode: "loaded via premain | mode=PATCH | patchEntries=' + $patchInfo.Entries + '" then "patch.manifest.done entries=' + $patchInfo.Entries + '"')
            } else {
                Write-Host '  3) patch mode: "loaded via premain | mode=PATCH | patchEntries=N" then "patch.manifest.done entries=N"'
            }
            Write-Host '  4) "patch.apply ..." timestamps precede the first mod/ModLauncher class load; "patch.reject" count is 0'
            $checklistNext = 5
        } else {
            Write-Host '  3) probe/diagnostic mode: no patch.apply / patch.reject lines expected'
            $checklistNext = 4
        }
        Write-Host ('  ' + $checklistNext + ') no dirty self-restart: game java pid timeline shows a single PID (if a restart happens, env is inherited')
        Write-Host '     and premain must appear again in the new JVM; -Dstar_sword.* switches do NOT survive a restart)'
        Write-Host ''
        Write-Host 'STARSWORD PREMAIN SETUP OK (dry-run)'
        exit 0
    }

    New-Item -ItemType Directory -Force -Path $targetDir | Out-Null
    Copy-Item -LiteralPath $sourceJar -Destination $targetJar -Force
    $targetSha = Get-Sha256 $targetJar
    if ($Verify) {
        if ($targetSha -ne $sourceSha) {
            throw ('staged jar SHA-256 mismatch: source=' + $sourceSha + ' staged=' + $targetSha)
        }
        Assert-PremainCapable $targetJar 'staged agent jar'
        Write-Ok ('staged agent jar verified (sha256 matches, Premain-Class/Agent-Class present)')
    } else {
        Write-Warn '-Verify:$false: staged jar was not re-verified'
    }
    Write-Ok ('staged jar: ' + $targetJar + '  sha256=' + $targetSha)

    # ---- optional wrapper cmd ----
    if (-not [string]::IsNullOrWhiteSpace($WriteLauncherCmd)) {
        $cmdPath = $WriteLauncherCmd
        $cmdDir = Split-Path -Parent $cmdPath
        if (-not [string]::IsNullOrWhiteSpace($cmdDir)) {
            New-Item -ItemType Directory -Force -Path $cmdDir | Out-Null
        }
        $lines = New-Object System.Collections.Generic.List[string]
        $lines.Add('@echo off')
        $lines.Add('setlocal')
        $lines.Add('REM Generated by tools/starsword-premain-setup.ps1 (E6 JAVA_TOOL_OPTIONS premain entry).')
        $lines.Add('REM No system environment variable is changed; this wrapper only scopes the variable.')
        $lines.Add('REM agent options: ' + $agentOptionsText)
        $lines.Add('set "JAVA_TOOL_OPTIONS=' + $agentArg + '"')
        if (-not [string]::IsNullOrWhiteSpace($ClientLaunchBat)) {
            $lines.Add('call "' + ((Resolve-Path -LiteralPath $ClientLaunchBat).Path) + '"')
        } else {
            $lines.Add('REM TODO: put your launcher/start command below (replace this block), e.g.:')
            $lines.Add('REM   call "C:\path\to\your\launcher.bat"')
            $lines.Add('echo [starsword-premain] JAVA_TOOL_OPTIONS is set, but no -ClientLaunchBat was given.')
            $lines.Add('pause')
        }
        $lines.Add('endlocal')
        Set-Content -LiteralPath $cmdPath -Value $lines -Encoding Default
        Write-Ok ('wrapper cmd: ' + ((Resolve-Path -LiteralPath $cmdPath).Path))
    }

    # ---- usage instructions (never modifies environment) ----
    Write-Host ''
    Write-Host '=== how to use (this script does NOT modify any environment variable) ==='
    Write-Host '# cmd.exe, current session only:'
    Write-Host ('  ' + $usageLine)
    Write-Host '# PowerShell, current session only:'
    Write-Host ('  $env:JAVA_TOOL_OPTIONS = "' + $agentArg + '"')
    Write-Host '# persistent USER environment variable (affects every java process of this user;'
    Write-Host '# revert with: reg delete HKCU\Environment /v JAVA_TOOL_OPTIONS /f):'
    Write-Host ('  setx JAVA_TOOL_OPTIONS "' + $agentArg + '"')
    Write-Host '# agent options (the part after "-javaagent:<jar>=", always ONE token, no whitespace):'
    Write-Host ('#   current: ' + $agentOptionsText)
    Write-Host '#   mode=probe (default) = read-only diagnostics;'
    Write-Host '#   mode=patch,patchdir=<dir> = load-time class patching from a patchdir during premain.'
    Write-Host '#   pass -AgentOptions "<opts>" for custom options, or -PatchDir <dir> as the validated shortcut.'
    if ($patchInfo) {
        Write-Host ('#   patchdir entries: ' + $patchInfo.Entries + ' (expected "patchEntries=' + $patchInfo.Entries + '" in the agent log)')
    }
    Write-Host '# launcher integration (choose one):'
    Write-Host '#   A) wrapper cmd: re-run with -WriteLauncherCmd <path.cmd> [-ClientLaunchBat <your start.bat>]'
    Write-Host '#      and point the shortcut/launcher at that wrapper.'
    Write-Host '#   B) persistent user env (setx above) + fully restart the launcher (env is read at process start).'
    Write-Host '#   C) launcher-native environment setting, if your launcher version has one.'
    if (-not [string]::IsNullOrWhiteSpace($ClientLaunchBat)) {
        Write-Host ('#   ClientLaunchBat: ' + $ClientLaunchBat)
    }
    Write-Host '# expected log: <gameDir>\logs\starsword-agent.log contains "loaded via premain"'
    if ($patchInfo) {
        Write-Host '# patch mode expected log: "loaded via premain | mode=PATCH | patchEntries=N" (the agent prints the'
        Write-Host '#   mode value uppercase), "patch.manifest.done entries=N", "patch.apply name=..." (before mod classes'
        Write-Host '#   load); "patch.reject" must stay 0.'
    }
    Write-Host '# a restarted JVM still inherits JAVA_TOOL_OPTIONS, so premain keeps running;'
    Write-Host '# -Dstar_sword.* switches are dropped on restart -> keep switches in config/star_sword/agent.properties.'
    Write-Host ''
    Write-Host 'STARSWORD PREMAIN SETUP OK'
    exit 0
} catch {
    Write-Host ('[FAIL] ' + $_.Exception.Message) -ForegroundColor Red
    exit 1
}
