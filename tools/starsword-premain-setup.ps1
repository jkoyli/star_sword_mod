<#
.SYNOPSIS
  Stage the star_sword agent jar for the "E6" JAVA_TOOL_OPTIONS premain entry.

.DESCRIPTION
  The E6 entry injects a java agent through the JAVA_TOOL_OPTIONS environment variable
  (-javaagent:<jar>=mode=probe). It needs NO external process and runs BEFORE ModLauncher,
  which makes it the earliest available entry point. Two facts from the client evidence run
  (the "E6 env premain" evidence log under _research/04-.../logs/, dated 2026-12-09) drive
  this script:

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

.PARAMETER ClientLaunchBat
  Optional. Path to the launcher/start .bat that the generated wrapper cmd should call.

.PARAMETER WriteLauncherCmd
  Optional. Write a wrapper .cmd (set JAVA_TOOL_OPTIONS + call ClientLaunchBat or a TODO
  placeholder) to this path. A launcher shortcut can point at the wrapper.

.PARAMETER Verify
  Default true. After copying, re-read the staged jar: SHA-256 must match the source and the
  MANIFEST must still contain Premain-Class. The source jar MANIFEST is always validated first.

.PARAMETER DryRun
  Print the plan and the usage instructions without creating/copying any file.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File tools\starsword-premain-setup.ps1 ^
      -CompatPathSegment compat-segment

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File tools\starsword-premain-setup.ps1 ^
      -GameDir "D:\mc\instance" -AgentJar "agent\build\libs\star_sword_agent-1.0.0.jar" ^
      -CompatPathSegment compat-segment -WriteLauncherCmd "D:\mc\start-with-starsword.cmd" ^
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
    [string]$ClientLaunchBat = '',
    [string]$WriteLauncherCmd = '',
    [bool]$Verify = $true,
    [switch]$DryRun
)

$ErrorActionPreference = 'Stop'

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
    $agentArg = '-javaagent:' + $targetJar + '=mode=probe'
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

    if ($DryRun) {
        Write-Info 'dry-run: nothing will be created or copied'
    } else {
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
    }

    # ---- optional wrapper cmd ----
    if (-not [string]::IsNullOrWhiteSpace($WriteLauncherCmd)) {
        if (-not $DryRun) {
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
        } else {
            Write-Info ('dry-run: would write wrapper cmd: ' + $WriteLauncherCmd)
        }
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
    Write-Host '# launcher integration (choose one):'
    Write-Host '#   A) wrapper cmd: re-run with -WriteLauncherCmd <path.cmd> [-ClientLaunchBat <your start.bat>]'
    Write-Host '#      and point the shortcut/launcher at that wrapper.'
    Write-Host '#   B) persistent user env (setx above) + fully restart the launcher (env is read at process start).'
    Write-Host '#   C) launcher-native environment setting, if your launcher version has one.'
    if (-not [string]::IsNullOrWhiteSpace($ClientLaunchBat)) {
        Write-Host ('#   ClientLaunchBat: ' + $ClientLaunchBat)
    }
    Write-Host '# expected log: <gameDir>\logs\starsword-agent.log contains "loaded via premain"'
    Write-Host '# a restarted JVM still inherits JAVA_TOOL_OPTIONS, so premain keeps running;'
    Write-Host '# -Dstar_sword.* switches are dropped on restart -> keep switches in config/star_sword/agent.properties.'
    Write-Host ''
    if ($DryRun) {
        Write-Host 'STARSWORD PREMAIN SETUP OK (dry-run)'
    } else {
        Write-Host 'STARSWORD PREMAIN SETUP OK'
    }
    exit 0
} catch {
    Write-Host ('[FAIL] ' + $_.Exception.Message) -ForegroundColor Red
    exit 1
}
