# tools/trust-report.ps1
#
# Read-only operator report for the startup-integrity trust anchor.
# It NEVER writes trust.jsonl, never changes configuration, and never attaches
# to a JVM. Candidate lines are printed to stdout only; paste them manually
# after review.
#
# Tables:
#   1) disk jars that are NOT in trust.jsonl            (candidate lines)
#   2) trust.jsonl entries missing on disk / hash changed
#   3) unknown transformer sources from the agent log   (attribution.unknown)
#   4) with -Agents: Java-agent entrypoints (manifest Agent-Class/Premain-Class
#      in mods\*.jar + -javaagent in the server launch parameters). Table only:
#      path / sha256 / already-in-trust / seen-in-attach-events. Candidate lines
#      are printed to stdout; nothing is written and nothing is auto-trusted.
#
# This script is deliberately ASCII-only. Windows PowerShell 5.1 reads a
# BOM-less .ps1 as ANSI, so non-ASCII literals would corrupt.
#
# Exit codes:
#   0 = report generated (findings do not fail the command)
#   2 = trust.jsonl is missing / malformed / unreadable (all lookups UNKNOWN)
#
# Examples:
#   powershell -ExecutionPolicy Bypass -File tools\trust-report.ps1
#   powershell -ExecutionPolicy Bypass -File tools\trust-report.ps1 -Root C:\mcv\server
#   powershell -ExecutionPolicy Bypass -File tools\trust-report.ps1 -ModsDir C:\mcv\server\mods -NoCandidates
#   powershell -ExecutionPolicy Bypass -File tools\trust-report.ps1 -Root C:\mcv\server -Agents

[CmdletBinding()]
param(
    [string]$Root = (Get-Location).Path,
    [string]$TrustFile = '',
    [string]$ModsDir = '',
    [string]$AgentLog = '',
    [int]$MaxRows = 200,
    [switch]$NoCandidates,
    # Report Java-agent entrypoints only (mods manifest + -javaagent launch args).
    [switch]$Agents,
    # Extra launch-args files (comma separated). Default: user_jvm_args.txt and
    # *.bat/*.cmd/*.sh under -Root.
    [string]$ServerArgs = ''
)

$ErrorActionPreference = 'Stop'

function Resolve-UnderRoot {
    param([string]$PathValue, [string]$RootValue)
    if ([string]::IsNullOrWhiteSpace($PathValue)) { return '' }
    if ([System.IO.Path]::IsPathRooted($PathValue)) {
        return [System.IO.Path]::GetFullPath($PathValue)
    }
    return [System.IO.Path]::GetFullPath((Join-Path $RootValue $PathValue))
}

function Get-NormalizedPath {
    param([string]$PathValue)
    return ([System.IO.Path]::GetFullPath($PathValue)).Replace('\', '/').ToLowerInvariant()
}

function Get-RelativeDisplay {
    param([string]$FullPath, [string]$RootValue)
    try {
        $rootFull = [System.IO.Path]::GetFullPath($RootValue)
        $full = [System.IO.Path]::GetFullPath($FullPath)
        $prefix = $rootFull.TrimEnd('\') + '\'
        if ($full.StartsWith($prefix, [System.StringComparison]::OrdinalIgnoreCase)) {
            return $full.Substring($prefix.Length).Replace('\', '/')
        }
        return $full.Replace('\', '/')
    } catch {
        return $FullPath.Replace('\', '/')
    }
}

function Get-Sha256Hex {
    param([string]$FilePath)
    return (Get-FileHash -LiteralPath $FilePath -Algorithm SHA256).Hash.ToLowerInvariant()
}

# Read Agent-Class / Premain-Class from a jar manifest (manifest 72-byte
# continuation lines are unfolded first). Returns e.g. @('Agent-Class=a.b.C').
function Get-JarAgentEntrypoints {
    param([string]$JarPath)
    try {
        Add-Type -AssemblyName System.IO.Compression.FileSystem -ErrorAction SilentlyContinue
    } catch { }
    $zip = $null
    try {
        $zip = [System.IO.Compression.ZipFile]::OpenRead($JarPath)
        $entry = $zip.Entries | Where-Object { $_.FullName -eq 'META-INF/MANIFEST.MF' } |
            Select-Object -First 1
        if (-not $entry) { return @() }
        $reader = New-Object System.IO.StreamReader($entry.Open())
        $text = $reader.ReadToEnd()
        $reader.Close()
        $unfolded = New-Object System.Collections.ArrayList
        foreach ($raw in ($text -split "`r?`n")) {
            if ($raw.StartsWith(' ')) {
                if ($unfolded.Count -gt 0) {
                    $unfolded[$unfolded.Count - 1] = [string]$unfolded[$unfolded.Count - 1] + $raw.Substring(1)
                }
            } else {
                [void]$unfolded.Add($raw)
            }
        }
        $keys = @()
        foreach ($line in $unfolded) {
            if ($line -match '^(Agent-Class|Premain-Class)\s*:\s*(\S+)') {
                $keys += ($matches[1] + '=' + $matches[2])
            }
        }
        return $keys
    } catch {
        return @()
    } finally {
        if ($zip) { $zip.Dispose() }
    }
}

# Launch-args files: explicit -ServerArgs, else user_jvm_args.txt plus bat/cmd/sh
# under -Root (and <root>\server).
function Get-LaunchArgFiles {
    param([string]$RootValue, [string]$Extra)
    $files = New-Object System.Collections.ArrayList
    $seen = @{}
    if (-not [string]::IsNullOrWhiteSpace($Extra)) {
        foreach ($part in $Extra.Split(',')) {
            $p = $part.Trim()
            if (-not $p) { continue }
            $full = Resolve-UnderRoot -PathValue $p -RootValue $RootValue
            if ((Test-Path -LiteralPath $full -PathType Leaf) -and -not $seen.ContainsKey($full.ToLowerInvariant())) {
                $seen[$full.ToLowerInvariant()] = $true
                [void]$files.Add($full)
            }
        }
    } else {
        $candidates = @(
            (Join-Path $RootValue 'user_jvm_args.txt'),
            (Join-Path $RootValue 'server\user_jvm_args.txt')
        )
        foreach ($dir in @($RootValue, (Join-Path $RootValue 'server'))) {
            if (Test-Path -LiteralPath $dir -PathType Container) {
                foreach ($f in Get-ChildItem -LiteralPath $dir -File -ErrorAction SilentlyContinue) {
                    if ($f.Extension -in @('.bat', '.cmd', '.sh')) { $candidates += $f.FullName }
                }
            }
        }
        foreach ($c in $candidates) {
            if ((Test-Path -LiteralPath $c -PathType Leaf) -and -not $seen.ContainsKey($c.ToLowerInvariant())) {
                $seen[$c.ToLowerInvariant()] = $true
                [void]$files.Add($c)
            }
        }
    }
    return $files
}

# Paths that appeared in attachguard events: native log path="..." fields and
# logs/attach-rejected.jsonl candidate lines (read-only).
function Get-AttachEventPaths {
    param([string]$RootValue, [string]$ExtraAgentLog)
    $paths = @{}
    $logs = New-Object System.Collections.ArrayList
    foreach ($p in @(
        (Join-Path $RootValue 'logs\star_sword_jvmti.log'),
        (Join-Path $RootValue 'server\logs\star_sword_jvmti.log'),
        (Join-Path $RootValue 'logs\starsword-agent.log'),
        (Join-Path $RootValue 'server\logs\starsword-agent.log'),
        (Join-Path $RootValue 'logs\attach-rejected.jsonl'),
        (Join-Path $RootValue 'server\logs\attach-rejected.jsonl')
    )) { [void]$logs.Add($p) }
    if ($ExtraAgentLog -and (Test-Path -LiteralPath $ExtraAgentLog)) { [void]$logs.Add($ExtraAgentLog) }
    foreach ($log in ($logs | Select-Object -Unique)) {
        if (-not (Test-Path -LiteralPath $log -PathType Leaf)) { continue }
        try {
            foreach ($line in [System.IO.File]::ReadAllLines($log)) {
                if ($line -match 'attachguard\.') {
                    $m = [regex]::Match($line, 'path="([^"]+)"')
                    if ($m.Success) {
                        $paths[(Get-NormalizedPath $m.Groups[1].Value)] = $true
                        continue
                    }
                }
                if ($log -like '*attach-rejected.jsonl') {
                    try {
                        $obj = $line | ConvertFrom-Json
                        if ($obj.path) { $paths[(Get-NormalizedPath ([string]$obj.path))] = $true }
                    } catch { }
                }
            }
        } catch { }
    }
    return $paths
}

function Quote-Json {
    param([string]$Value)
    if ($null -eq $Value) { $Value = '' }
    $escaped = $Value.Replace('\', '\\').Replace('"', '\"')
    return '"' + $escaped + '"'
}

$rootFull = [System.IO.Path]::GetFullPath($Root)
if ([string]::IsNullOrWhiteSpace($TrustFile)) {
    $TrustFile = Join-Path $rootFull 'config\star_sword\trust.jsonl'
}
if ([string]::IsNullOrWhiteSpace($ModsDir)) {
    $ModsDir = Join-Path $rootFull 'mods'
}
if ([string]::IsNullOrWhiteSpace($AgentLog)) {
    $AgentLog = Join-Path $rootFull 'logs\starsword-agent.log'
}
$TrustFile = Resolve-UnderRoot -PathValue $TrustFile -RootValue $rootFull
$ModsDir = Resolve-UnderRoot -PathValue $ModsDir -RootValue $rootFull
$AgentLog = Resolve-UnderRoot -PathValue $AgentLog -RootValue $rootFull

Write-Output '=== star_sword trust report (read-only) ==='
Write-Output ("root      : " + $rootFull)
Write-Output ("trust     : " + $TrustFile)
Write-Output ("mods      : " + $ModsDir)
Write-Output ("agent log : " + $AgentLog)
Write-Output ''

# ---------------------------------------------------------------- trust.jsonl
$trustValid = $true
$trustError = ''
$trustEntries = New-Object System.Collections.ArrayList
$trustByPath = @{}

if (-not (Test-Path -LiteralPath $TrustFile -PathType Leaf)) {
    $trustValid = $false
    $trustError = 'file-missing'
} else {
    try {
        $lineNo = 0
        foreach ($line in [System.IO.File]::ReadAllLines($TrustFile)) {
            $lineNo++
            $trimmed = $line.Trim()
            if ($trimmed.Length -eq 0) { continue }
            if ($trimmed.StartsWith('#') -or $trimmed.StartsWith('//')) { continue }
            try {
                $obj = $trimmed | ConvertFrom-Json
            } catch {
                throw ("line-" + $lineNo + ":bad-json")
            }
            if ($null -eq $obj.path -or [string]::IsNullOrWhiteSpace([string]$obj.path)) {
                throw ("line-" + $lineNo + ":path-missing")
            }
            $sha = ([string]$obj.sha256).ToLowerInvariant()
            if ($sha -notmatch '^[0-9a-f]{64}$') {
                throw ("line-" + $lineNo + ":sha256-invalid")
            }
            $full = Resolve-UnderRoot -PathValue ([string]$obj.path) -RootValue $rootFull
            $key = Get-NormalizedPath $full
            $entry = [pscustomobject]@{
                Path = [string]$obj.path
                Full = $full
                Key = $key
                Sha256 = $sha
                Note = [string]$obj.note
                Sig = $obj.sig
            }
            [void]$trustEntries.Add($entry)
            if (-not $trustByPath.ContainsKey($key)) {
                $trustByPath[$key] = New-Object System.Collections.ArrayList
            }
            [void]$trustByPath[$key].Add($sha)
        }
    } catch {
        $trustValid = $false
        $trustError = $_.Exception.Message
    }
}

if (-not $trustValid) {
    Write-Output ("[ANCHOR INVALID] " + $trustError)
    Write-Output 'All trust lookups are UNKNOWN. No partial trust is assumed.'
    Write-Output ''
}

# ---------------------------------------------------------------- agents mode
if ($Agents) {
    Write-Output '--- AGENTS: Java-agent entrypoints (manifest Agent-Class/Premain-Class + -javaagent) ---'
    $agentRows = New-Object System.Collections.ArrayList
    $seenAgent = @{}
    $attachPaths = Get-AttachEventPaths -RootValue $rootFull -ExtraAgentLog $AgentLog

    # 1) jars in mods\ (and one level down) that carry an agent manifest key
    if (Test-Path -LiteralPath $ModsDir -PathType Container) {
        $jars = New-Object System.Collections.ArrayList
        foreach ($f in Get-ChildItem -LiteralPath $ModsDir -File -Filter '*.jar' -ErrorAction SilentlyContinue) {
            [void]$jars.Add($f)
        }
        foreach ($d in Get-ChildItem -LiteralPath $ModsDir -Directory -ErrorAction SilentlyContinue) {
            foreach ($f in Get-ChildItem -LiteralPath $d.FullName -File -Filter '*.jar' -ErrorAction SilentlyContinue) {
                [void]$jars.Add($f)
            }
        }
        foreach ($f in $jars) {
            $entryKeys = @(Get-JarAgentEntrypoints $f.FullName)
            if ($entryKeys.Count -eq 0) { continue }
            $key = Get-NormalizedPath $f.FullName
            if ($seenAgent.ContainsKey($key)) { continue }
            $seenAgent[$key] = $true
            [void]$agentRows.Add([pscustomobject]@{
                Path = Get-RelativeDisplay -FullPath $f.FullName -RootValue $rootFull
                Full = $f.FullName
                Key = $key
                Source = 'mods-manifest'
                Entry = ($entryKeys -join ',')
            })
        }
    }

    # 2) -javaagent:<jar> in the server launch parameters
    foreach ($launch in (Get-LaunchArgFiles -RootValue $rootFull -Extra $ServerArgs)) {
        $launchDir = Split-Path -Parent $launch
        try {
            foreach ($line in [System.IO.File]::ReadAllLines($launch)) {
                foreach ($m in [regex]::Matches($line, '-javaagent:(?:"([^"]+)"|([^\s"]+))')) {
                    $raw = $m.Groups[1].Value
                    if ([string]::IsNullOrWhiteSpace($raw)) { $raw = $m.Groups[2].Value }
                    $raw = $raw.Split('=')[0]
                    if ($raw -notmatch '\.jar$') { continue }
                    $full = Resolve-UnderRoot -PathValue $raw -RootValue $launchDir
                    if (-not (Test-Path -LiteralPath $full -PathType Leaf)) { continue }
                    $key = Get-NormalizedPath $full
                    if ($seenAgent.ContainsKey($key)) { continue }
                    $seenAgent[$key] = $true
                    [void]$agentRows.Add([pscustomobject]@{
                        Path = Get-RelativeDisplay -FullPath $full -RootValue $rootFull
                        Full = $full
                        Key = $key
                        Source = 'launch-args'
                        Entry = ''
                    })
                }
            }
        } catch { }
    }

    if ($agentRows.Count -eq 0) {
        Write-Output '(none)'
        Write-Output ''
    } else {
        $pathWidth = 40
        foreach ($row in $agentRows) {
            if ($row.Path.Length + 2 -gt $pathWidth) { $pathWidth = $row.Path.Length + 2 }
        }
        if ($pathWidth -gt 110) { $pathWidth = 110 }
        Write-Output ('  ' + 'path'.PadRight($pathWidth) + 'sha256'.PadRight(20) + 'trust'.PadRight(14) + 'attachEvent')
        foreach ($row in ($agentRows | Sort-Object Full)) {
            $sha = ''
            try { $sha = Get-Sha256Hex $row.Full } catch { $sha = '<hash-error>' }
            $trustState = 'ANCHOR-INVALID'
            if ($trustValid) {
                if ($trustByPath.ContainsKey($row.Key)) {
                    if ($trustByPath[$row.Key] -contains $sha) { $trustState = 'TRUSTED' }
                    else { $trustState = 'CHANGED' }
                } else {
                    $trustState = 'NOT-LISTED'
                }
            }
            $seen = 'no'
            if ($attachPaths.ContainsKey($row.Key)) { $seen = 'yes' }
            $displayPath = [string]$row.Path
            if ($displayPath.Length + 2 -gt $pathWidth) {
                $displayPath = '...' + $displayPath.Substring($displayPath.Length - ($pathWidth - 5))
            }
            Write-Output ('  ' + $displayPath.PadRight($pathWidth) +
                $sha.Substring(0, [Math]::Min(12, $sha.Length)).PadRight(20) +
                $trustState.PadRight(14) + $seen + '  source=' + $row.Source + '  entry=' + $row.Entry)
        }
        Write-Output ''
        Write-Output '--- CANDIDATE LINES (agent jars; stdout only; paste after review) ---'
        $today = (Get-Date).ToString('yyyy-MM-dd')
        $printed = 0
        foreach ($row in ($agentRows | Sort-Object Full)) {
            $sha = ''
            try { $sha = Get-Sha256Hex $row.Full } catch { continue }
            $state = 'NOT-LISTED'
            if ($trustValid -and $trustByPath.ContainsKey($row.Key)) {
                if ($trustByPath[$row.Key] -contains $sha) { $state = 'TRUSTED' } else { $state = 'CHANGED' }
            }
            if ($state -eq 'TRUSTED') { continue }
            $json = '{"path":' + (Quote-Json $row.Full.Replace('\', '/')) +
                ',"sha256":' + (Quote-Json $sha) +
                ',"note":' + (Quote-Json 'agent-entrypoint review-before-trust') +
                ',"addedBy":' + (Quote-Json 'operator') +
                ',"addedAt":' + (Quote-Json $today) +
                ',"sig":null}'
            Write-Output $json
            $printed++
        }
        if ($printed -eq 0) { Write-Output '(none)' }
        Write-Output '# This tool does not write trust.jsonl and never auto-trusts.'
    }
    Write-Output ''
    if (-not $trustValid) { exit 2 }
    exit 0
}

# ---------------------------------------------------------------- disk jars
$disk = New-Object System.Collections.ArrayList
if (Test-Path -LiteralPath $ModsDir -PathType Container) {
    $jars = New-Object System.Collections.ArrayList
    foreach ($f in Get-ChildItem -LiteralPath $ModsDir -File -Filter '*.jar' -ErrorAction SilentlyContinue) {
        [void]$jars.Add($f)
    }
    foreach ($d in Get-ChildItem -LiteralPath $ModsDir -Directory -ErrorAction SilentlyContinue) {
        foreach ($f in Get-ChildItem -LiteralPath $d.FullName -File -Filter '*.jar' -ErrorAction SilentlyContinue) {
            [void]$jars.Add($f)
        }
    }
    foreach ($f in ($jars | Sort-Object FullName)) {
        try {
            $sha = Get-Sha256Hex $f.FullName
            [void]$disk.Add([pscustomobject]@{
                Path = Get-RelativeDisplay -FullPath $f.FullName -RootValue $rootFull
                Full = $f.FullName
                Key = Get-NormalizedPath $f.FullName
                Size = $f.Length
                Mtime = ([DateTimeOffset]$f.LastWriteTimeUtc).ToUnixTimeMilliseconds()
                Sha256 = $sha
                InTrust = $false
                TrustState = 'UNKNOWN'
            })
        } catch {
            [void]$disk.Add([pscustomobject]@{
                Path = Get-RelativeDisplay -FullPath $f.FullName -RootValue $rootFull
                Full = $f.FullName
                Key = Get-NormalizedPath $f.FullName
                Size = -1
                Mtime = 0
                Sha256 = ''
                InTrust = $false
                TrustState = 'HASH-ERROR'
            })
        }
    }
} else {
    Write-Output ('[mods dir missing] ' + $ModsDir)
    Write-Output ''
}

foreach ($d in $disk) {
    if ($trustValid -and $trustByPath.ContainsKey($d.Key)) {
        $d.InTrust = $true
        if ($trustByPath[$d.Key] -contains $d.Sha256) {
            $d.TrustState = 'TRUSTED'
        } else {
            $d.TrustState = 'CHANGED'
        }
    } elseif (-not $trustValid) {
        $d.TrustState = 'ANCHOR-INVALID'
    } else {
        $d.TrustState = 'NOT-LISTED'
    }
}

# Table 1
Write-Output '--- TABLE 1: disk jar NOT in trust.jsonl ---'
$notListed = @($disk | Where-Object { $_.TrustState -eq 'NOT-LISTED' -or $_.TrustState -eq 'ANCHOR-INVALID' })
if ($notListed.Count -eq 0) {
    Write-Output '(none)'
} else {
    $notListed | Select-Object -First $MaxRows |
        ForEach-Object { Write-Output ("  " + $_.Path + "  sha256=" + $_.Sha256) }
    if ($notListed.Count -gt $MaxRows) {
        Write-Output ("  ... " + ($notListed.Count - $MaxRows) + " more")
    }
}
Write-Output ''

# Table 2
Write-Output '--- TABLE 2: trust.jsonl entry missing on disk or hash changed ---'
$diskByKey = @{}
foreach ($d in $disk) { $diskByKey[$d.Key] = $d }
$badEntries = 0
foreach ($entry in $trustEntries) {
    if (-not $diskByKey.ContainsKey($entry.Key)) {
        $badEntries++
        Write-Output ("  MISSING  " + $entry.Path)
    } else {
        $d = $diskByKey[$entry.Key]
        if ($d.Sha256 -ne $entry.Sha256) {
            $badEntries++
            Write-Output ("  CHANGED  " + $entry.Path)
            Write-Output ("           expected=" + $entry.Sha256)
            Write-Output ("           actual  =" + $d.Sha256)
        }
    }
}
if ($badEntries -eq 0) {
    Write-Output '(none)'
}
Write-Output ''

# Table 3
Write-Output '--- TABLE 3: unknown transformer sources (from agent log) ---'
$unknownRows = New-Object System.Collections.ArrayList
if (Test-Path -LiteralPath $AgentLog -PathType Leaf) {
    $pattern = 'attribution\.unknown source=(\S+) class=(\S+)'
    foreach ($line in [System.IO.File]::ReadAllLines($AgentLog)) {
        $m = [regex]::Match($line, $pattern)
        if ($m.Success) {
            [void]$unknownRows.Add([pscustomobject]@{
                Source = $m.Groups[1].Value
                Class = $m.Groups[2].Value
            })
        }
    }
    if ($unknownRows.Count -eq 0) {
        Write-Output '(none in log; run the agent and check attribution.unknown)'
    } else {
        $unknownRows | Select-Object -First $MaxRows |
            ForEach-Object { Write-Output ("  " + $_.Source + "  class=" + $_.Class) }
        if ($unknownRows.Count -gt $MaxRows) {
            Write-Output ("  ... " + ($unknownRows.Count - $MaxRows) + " more")
        }
    }
} else {
    Write-Output ('(no agent log at ' + $AgentLog + ')')
}
Write-Output ''

# ---------------------------------------------------------------- candidates
if (-not $NoCandidates) {
    Write-Output '--- CANDIDATE LINES (stdout only; review before pasting) ---'
    $candidateCount = 0
    if ($notListed.Count -gt 0) {
        $today = (Get-Date).ToString('yyyy-MM-dd')
        foreach ($d in ($notListed | Select-Object -First $MaxRows)) {
            if ([string]::IsNullOrEmpty($d.Sha256)) { continue }
            $json = '{"path":' + (Quote-Json $d.Path) +
                ',"sha256":' + (Quote-Json $d.Sha256) +
                ',"note":' + (Quote-Json 'review-before-trust') +
                ',"addedBy":' + (Quote-Json 'operator') +
                ',"addedAt":' + (Quote-Json $today) +
                ',"sig":null}'
            Write-Output $json
            $candidateCount++
        }
    }
    # Unknown transformer sources are often agent jars outside mods/. Offer them
    # too, but only when the path is a real local file; still print-only.
    $seenCandidatePaths = @{}
    foreach ($d in $notListed) { $seenCandidatePaths[$d.Full.ToLowerInvariant()] = $true }
    foreach ($u in $unknownRows) {
        $src = $u.Source
        if ([string]::IsNullOrWhiteSpace($src) -or $src -eq '<none>') { continue }
        if ($src -notmatch '\.(jar|dll)$') { continue }
        try {
            $full = [System.IO.Path]::GetFullPath($src)
            if (-not (Test-Path -LiteralPath $full -PathType Leaf)) { continue }
            if ($seenCandidatePaths.ContainsKey($full.ToLowerInvariant())) { continue }
            $seenCandidatePaths[$full.ToLowerInvariant()] = $true
            $sha = Get-Sha256Hex $full
            $today = (Get-Date).ToString('yyyy-MM-dd')
            $json = '{"path":' + (Quote-Json $full.Replace('\', '/')) +
                ',"sha256":' + (Quote-Json $sha) +
                ',"note":' + (Quote-Json 'review-before-trust') +
                ',"addedBy":' + (Quote-Json 'operator') +
                ',"addedAt":' + (Quote-Json $today) +
                ',"sig":null}'
            Write-Output $json
            $candidateCount++
        } catch {
            # skip unreadable source
        }
    }
    if ($candidateCount -eq 0) {
        Write-Output '(none)'
    }
    Write-Output '# This tool does not write trust.jsonl. Paste only after review.'
}

if (-not $trustValid) { exit 2 }
exit 0
