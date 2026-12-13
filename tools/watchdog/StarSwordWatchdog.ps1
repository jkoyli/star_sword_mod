# StarSwordWatchdog.ps1
#
# Out-of-process watchdog for the StarSword native heartbeat.
# Windows PowerShell 5.1 compatible. Uses Windows built-ins only.
#
# It NEVER reads game memory, never injects, never edits jars/mods/config files.
# It only:
#   - reads  <GameDir>/logs/star_sword.heartbeat
#   - reads  <GameDir>/config/star_sword/policy.json and watchdog.properties
#   - writes <GameDir>/logs/star_sword.watchdog.log / .alert.txt / .watchdog.lock
#   - writes <GameDir>/config/star_sword/nativecmd/<seq>.cmd.tsv (request queue)
#   - optionally runs an operator supplied restart command (Start-Process only)
#
# Exit codes (patrol):
#   0 normal (no anomaly, or nothing to do)
#   1 anomaly found and at least one recovery action was issued
#   2 unrecoverable / fatal (no recovery action could be issued)
# Self-test prints "WATCHDOG SELFTEST OK (N checks)" and exits 0, or exits 1.

[CmdletBinding()]
param(
    [string]$GameDir = '',
    [int]$ParentPid = 0,
    [int]$IntervalMs = 3000,
    [int]$StaleMs = 8000,
    [switch]$SelfTest,
    [switch]$Restart,
    [string]$RestartCommand = '',
    [switch]$Once,
    [switch]$NoNotify,
    [string]$LogDir = ''
)

$ErrorActionPreference = 'Stop'
$script:SelfTestChecks = 0
$script:SelfTestFailures = 0

# Synced with PolicyCatalog (11 ids including policy.mode). Read-only copy.
$script:PolicyModes = @('coexist', 'defend', 'purge')
$script:PolicyAllowed = @{
    'policy.mode'      = @('coexist', 'defend', 'purge')
    'attachguard'      = @('off', 'audit', 'log', 'block')
    'exitblock'        = @('off', 'scan', 'log', 'block')
    'pluginguard'      = @('off', 'report', 'neutralize')
    'seatguard'        = @('off', 'readd-own', 'strip-foreign')
    'selfguard'        = @('off', 'report', 'restore')
    'deathtrap.counter'= @('off', 'report', 'hollow')
    'deathtrap.yield'  = @('on', 'off')
    'contractl2'       = @('off', 'dryrun', 'block')
    's3'               = @('off', 'dryrun', 'audit', 'enforce')
    'dispatch'         = @('off', 'on')
}

# ---------------------------------------------------------------------------
# small helpers
# ---------------------------------------------------------------------------

function Get-NowMs {
    return [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds()
}

function Get-IsoNow {
    return [DateTimeOffset]::UtcNow.ToString('yyyy-MM-ddTHH:mm:ss.fffZ')
}

function ConvertTo-LogText {
    param([string]$Text)
    if ($null -eq $Text) { return '' }
    $t = [string]$Text
    $t = $t -replace "`r", ' '
    $t = $t -replace "`n", ' '
    $t = $t -replace "`t", ' '
    return $t
}

function Test-ProcessAlive {
    param([long]$ProcessId)
    if ($ProcessId -le 0 -or $ProcessId -gt [int]::MaxValue) { return $false }
    try {
        $p = Get-Process -Id ([int]$ProcessId) -ErrorAction Stop
        if ($p.HasExited) { return $false }
        return $true
    } catch {
        return $false
    }
}

function Get-ProcessStartMs {
    param([int]$ProcessId)
    try {
        $p = Get-Process -Id $ProcessId -ErrorAction Stop
        $dto = [DateTimeOffset]$p.StartTime
        return $dto.ToUnixTimeMilliseconds()
    } catch {
        return 0
    }
}

function Read-KeyValueFile {
    param([string]$Path)
    $map = @{}
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return $map }
    try {
        foreach ($line in [System.IO.File]::ReadAllLines($Path)) {
            $t = $line.Trim()
            if ($t -eq '' -or $t.StartsWith('#')) { continue }
            $idx = $t.IndexOf('=')
            if ($idx -lt 1) { continue }
            $k = $t.Substring(0, $idx).Trim().ToLowerInvariant()
            if ($k -eq '') { continue }
            $map[$k] = $t.Substring($idx + 1).Trim()
        }
    } catch {
        # unreadable properties file is treated as absent
    }
    return $map
}

# ---------------------------------------------------------------------------
# logging / rotation
# ---------------------------------------------------------------------------

function Rotate-LogIfNeeded {
    param($State)
    try {
        if (-not (Test-Path -LiteralPath $State.LogPath -PathType Leaf)) { return }
        $len = (Get-Item -LiteralPath $State.LogPath).Length
        if ($len -le $State.LogRotationBytes) { return }
        for ($i = $State.LogKeep; $i -ge 1; $i--) {
            if ($i -eq 1) {
                $src = $State.LogPath
            } else {
                $src = $State.LogPath + '.' + ($i - 1)
            }
            $dst = $State.LogPath + '.' + $i
            if (Test-Path -LiteralPath $src -PathType Leaf) {
                Move-Item -LiteralPath $src -Destination $dst -Force -ErrorAction SilentlyContinue
            }
        }
        [System.IO.File]::WriteAllText($State.LogPath, '', $State.Utf8)
    } catch {
        # rotation must never kill the watchdog
    }
}

function Write-WatchdogLog {
    param($State, [string]$Event, [string]$Detail = '')
    try {
        if ($null -ne $State -and $State.ContainsKey('LogPath')) {
            Rotate-LogIfNeeded -State $State
        }
        $line = (Get-IsoNow) + ' pid=' + $PID + ' event=' + $Event
        if ($Detail -ne '') { $line = $line + ' ' + (ConvertTo-LogText $Detail) }
        if ($null -ne $State -and $State.ContainsKey('LogPath')) {
            [System.IO.File]::AppendAllText($State.LogPath, $line + "`r`n", $State.Utf8)
        }
    } catch {
        Write-Host ('[watchdog] log.warn ' + $_.Exception.Message)
    }
}

# ---------------------------------------------------------------------------
# state
# ---------------------------------------------------------------------------

function New-WatchdogState {
    param(
        [string]$GameDir,
        [string]$LogDir,
        [bool]$ForceRestart = $false,
        [string]$RestartCommand = '',
        [bool]$NoNotify = $false,
        [int]$IntervalMs = 3000,
        [int]$StaleMs = 8000
    )

    $game = [System.IO.Path]::GetFullPath($GameDir)
    if ($LogDir -eq '') {
        $log = Join-Path $game 'logs'
    } else {
        $log = [System.IO.Path]::GetFullPath($LogDir)
    }
    if (-not (Test-Path -LiteralPath $log -PathType Container)) {
        New-Item -ItemType Directory -Path $log -Force | Out-Null
    }

    $configDir = Join-Path (Join-Path $game 'config') 'star_sword'
    $props = Read-KeyValueFile -Path (Join-Path $configDir 'watchdog.properties')

    $restartEnabled = $ForceRestart
    if (-not $restartEnabled -and $props.ContainsKey('watchdog.restart')) {
        $v = ([string]$props['watchdog.restart']).Trim().ToLowerInvariant()
        if ($v -eq 'on' -or $v -eq 'true' -or $v -eq '1' -or $v -eq 'yes') {
            $restartEnabled = $true
        }
    }

    $notifyMode = 'console'
    if ($props.ContainsKey('watchdog.notify')) {
        $n = ([string]$props['watchdog.notify']).Trim().ToLowerInvariant()
        if (@('console', 'desktop', 'both', 'none') -contains $n) { $notifyMode = $n }
    }
    if ($NoNotify) { $notifyMode = 'none' }

    $utf8 = New-Object System.Text.UTF8Encoding -ArgumentList @($false)
    $gameLogs = Join-Path $game 'logs'

    return @{
        GameDir           = $game
        LogDir            = $log
        ConfigDir         = $configDir
        HeartbeatPath     = (Join-Path $gameLogs 'star_sword.heartbeat')
        MarkerPath        = (Join-Path $gameLogs 'star_sword_early.marker')
        PolicyPath        = (Join-Path $configDir 'policy.json')
        NativeCmdDir      = (Join-Path $configDir 'nativecmd')
        PropsPath         = (Join-Path $configDir 'watchdog.properties')
        LogPath           = (Join-Path $log 'star_sword.watchdog.log')
        AlertPath         = (Join-Path $log 'star_sword.alert.txt')
        LockPath          = (Join-Path $log 'star_sword.watchdog.lock')
        Utf8              = $utf8
        IntervalMs        = $IntervalMs
        StaleMs           = $StaleMs
        RestartEnabled    = $restartEnabled
        RestartCommand    = $RestartCommand
        NotifyMode        = $notifyMode
        NoNotify          = $NoNotify
        CommandDedupeMs   = 10000
        AlertDedupeMs     = 60000
        LogRotationBytes  = 1048576
        LogKeep           = 3
        CheckNumber       = 0
        LastKnownPid      = 0
        LastHeartbeat     = @{}
        SeatMissingSince  = 0
        SelfguardTamperedSince = 0
        LastPolicyHash    = ''
        LastCommandAt     = @{}
        LastAlertAt       = @{}
        LockAcquired      = $false
        StartMs           = (Get-NowMs)
    }
}

# ---------------------------------------------------------------------------
# single instance lock
# ---------------------------------------------------------------------------

function Read-LockInfo {
    param([string]$Path)
    $info = @{ Pid = 0; StartMs = 0L; GameDir = '' }
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) { return $info }
    $pidVal = 0
    $startVal = 0L
    $gameVal = ''
    try {
        foreach ($line in [System.IO.File]::ReadAllLines($Path)) {
            $t = $line.Trim()
            $idx = $t.IndexOf('=')
            if ($idx -lt 1) { continue }
            $k = $t.Substring(0, $idx).Trim().ToLowerInvariant()
            $v = $t.Substring($idx + 1).Trim()
            if ($k -eq 'pid') { [void][int]::TryParse($v, [ref]$pidVal) }
            elseif ($k -eq 'startms') { [void][long]::TryParse($v, [ref]$startVal) }
            elseif ($k -eq 'gamedir') { $gameVal = $v }
        }
    } catch {
        # unreadable / partially written lock is treated as stale
    }
    $info.Pid = $pidVal
    $info.StartMs = $startVal
    $info.GameDir = $gameVal
    return $info
}

function Enter-WatchdogLock {
    param($State)
    $lock = $State.LockPath
    for ($attempt = 0; $attempt -lt 4; $attempt++) {
        if (Test-Path -LiteralPath $lock -PathType Leaf) {
            $info = Read-LockInfo -Path $lock
            $alive = Test-ProcessAlive -ProcessId $info.Pid
            $sameOwner = $false
            if ($alive -and $info.StartMs -gt 0) {
                $curStart = Get-ProcessStartMs -ProcessId ([int]$info.Pid)
                if ($curStart -eq 0 -or [Math]::Abs($curStart - $info.StartMs) -le 2000) {
                    $sameOwner = $true
                }
            } elseif ($alive) {
                $sameOwner = $true
            }
            if ($alive -and $sameOwner) {
                Write-WatchdogLog -State $State -Event 'watchdog.lock.busy' -Detail ('path=' + $lock + ' holderPid=' + $info.Pid + ' holderGameDir=' + $info.GameDir)
                return $false
            }
            try {
                Remove-Item -LiteralPath $lock -Force -ErrorAction Stop
            } catch {
                Start-Sleep -Milliseconds 200
                continue
            }
        }

        try {
            $myStart = Get-ProcessStartMs -ProcessId $PID
            $body = 'pid=' + $PID + "`n" +
                    'startMs=' + $myStart + "`n" +
                    'started=' + (Get-IsoNow) + "`n" +
                    'gameDir=' + $State.GameDir + "`n"
            $fs = [System.IO.File]::Open($lock, [System.IO.FileMode]::CreateNew, [System.IO.FileAccess]::Write, [System.IO.FileShare]::None)
            try {
                $bytes = $State.Utf8.GetBytes($body)
                $fs.Write($bytes, 0, $bytes.Length)
                $fs.Flush()
            } finally {
                $fs.Dispose()
            }
            $State.LockAcquired = $true
            Write-WatchdogLog -State $State -Event 'watchdog.lock.acquired' -Detail ('path=' + $lock)
            return $true
        } catch [System.IO.IOException] {
            Start-Sleep -Milliseconds 150
        } catch {
            Write-WatchdogLog -State $State -Event 'watchdog.lock.error' -Detail $_.Exception.Message
            Start-Sleep -Milliseconds 150
        }
    }
    Write-WatchdogLog -State $State -Event 'watchdog.lock.fail' -Detail ('path=' + $lock)
    return $false
}

function Exit-WatchdogLock {
    param($State)
    if (-not $State.LockAcquired) { return }
    try {
        if (Test-Path -LiteralPath $State.LockPath -PathType Leaf) {
            $info = Read-LockInfo -Path $State.LockPath
            if ($info.Pid -eq $PID) {
                Remove-Item -LiteralPath $State.LockPath -Force -ErrorAction SilentlyContinue
            }
        }
    } catch {
        # best effort
    }
    $State.LockAcquired = $false
}

# ---------------------------------------------------------------------------
# heartbeat / policy
# ---------------------------------------------------------------------------

function Read-HeartbeatFile {
    param([string]$Path)
    $r = [pscustomobject]@{
        Exists    = $false
        Parsed    = $false
        Error     = ''
        Fields    = @{}
        FileAgeMs = 0L
    }
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        $r.Error = 'missing'
        return $r
    }
    $r.Exists = $true
    try {
        $item = Get-Item -LiteralPath $Path -ErrorAction Stop
        $mtime = [DateTimeOffset]$item.LastWriteTimeUtc
        $r.FileAgeMs = (Get-NowMs) - $mtime.ToUnixTimeMilliseconds()
    } catch {
        $r.Error = 'stat-failed'
        return $r
    }

    $text = $null
    $read = $false
    for ($i = 0; $i -lt 3; $i++) {
        try {
            $text = [System.IO.File]::ReadAllText($Path)
            $read = $true
            break
        } catch {
            Start-Sleep -Milliseconds 50
        }
    }
    if (-not $read) {
        $r.Error = 'read-failed'
        return $r
    }

    $fields = @{}
    foreach ($line in ($text -split "`r?`n")) {
        $t = $line.Trim()
        if ($t -eq '' -or $t.StartsWith('#')) { continue }
        $idx = $t.IndexOf('=')
        if ($idx -lt 1) { $r.Error = 'bad-line'; return $r }
        $k = $t.Substring(0, $idx).Trim()
        $v = $t.Substring($idx + 1).Trim()
        if ($k -eq '') { $r.Error = 'bad-line'; return $r }
        $fields[$k] = $v
    }

    foreach ($k in @('pid', 'ts', 'epoch', 'channel', 'seat', 'selfguard', 'policy', 'order.premain', 'cflh')) {
        if (-not $fields.ContainsKey($k)) {
            $r.Error = 'missing-key:' + $k
            return $r
        }
    }

    $pidVal = 0
    if (-not [int]::TryParse([string]$fields['pid'], [ref]$pidVal) -or $pidVal -le 0) {
        $r.Error = 'bad-pid'
        return $r
    }
    $tsVal = 0L
    if (-not [long]::TryParse([string]$fields['ts'], [ref]$tsVal) -or $tsVal -le 0) {
        $r.Error = 'bad-ts'
        return $r
    }
    $dto = [DateTimeOffset]::MinValue
    if (-not [DateTimeOffset]::TryParse([string]$fields['epoch'], [ref]$dto)) {
        $r.Error = 'bad-epoch'
        return $r
    }
    if (@('native', 'agent', 'mod', 'degraded', 'critical') -notcontains [string]$fields['channel']) {
        $r.Error = 'bad-channel'
        return $r
    }
    if (@('ok', 'missing') -notcontains [string]$fields['seat']) {
        $r.Error = 'bad-seat'
        return $r
    }
    if (@('ok', 'tampered') -notcontains [string]$fields['selfguard']) {
        $r.Error = 'bad-selfguard'
        return $r
    }
    if ($script:PolicyModes -notcontains [string]$fields['policy']) {
        $r.Error = 'bad-policy-mode'
        return $r
    }
    if (@('first', 'later') -notcontains [string]$fields['order.premain']) {
        $r.Error = 'bad-order-premain'
        return $r
    }
    $cflhVal = 0L
    if (-not [long]::TryParse([string]$fields['cflh'], [ref]$cflhVal) -or $cflhVal -lt 0) {
        $r.Error = 'bad-cflh'
        return $r
    }

    $r.Fields = $fields
    $r.Parsed = $true
    return $r
}

function Test-PolicyFile {
    param([string]$Path)
    $result = [pscustomobject]@{
        Exists        = $false
        Valid         = $false
        Error         = ''
        Mode          = ''
        Hash          = ''
        OverrideCount = 0
    }
    if (-not (Test-Path -LiteralPath $Path -PathType Leaf)) {
        $result.Error = 'missing'
        return $result
    }
    $result.Exists = $true

    try {
        $bytes = [System.IO.File]::ReadAllBytes($Path)
        $sha = [System.Security.Cryptography.SHA256]::Create()
        try {
            $digest = $sha.ComputeHash($bytes)
        } finally {
            $sha.Dispose()
        }
        $result.Hash = ([System.BitConverter]::ToString($digest) -replace '-', '').ToLowerInvariant()
    } catch {
        $result.Error = 'read-failed'
        return $result
    }

    $doc = $null
    try {
        $text = [System.IO.File]::ReadAllText($Path)
        if ($text.Trim() -eq '') { throw 'empty' }
        $doc = ConvertFrom-Json -InputObject $text
    } catch {
        $result.Error = 'parse'
        return $result
    }
    if ($null -eq $doc) {
        $result.Error = 'parse'
        return $result
    }

    $modeProp = $doc.PSObject.Properties['mode']
    if ($null -eq $modeProp -or $null -eq $modeProp.Value) {
        $result.Error = 'no-mode'
        return $result
    }
    $mode = [string]$modeProp.Value
    if ($script:PolicyModes -notcontains $mode) {
        $result.Error = 'bad-mode:' + $mode
        return $result
    }
    $result.Mode = $mode

    $ovProp = $doc.PSObject.Properties['override']
    if ($null -ne $ovProp -and $null -ne $ovProp.Value) {
        if ($ovProp.Value -isnot [System.Management.Automation.PSCustomObject]) {
            $result.Error = 'bad-override'
            return $result
        }
        foreach ($p in $ovProp.Value.PSObject.Properties) {
            $id = [string]$p.Name
            if (-not $script:PolicyAllowed.ContainsKey($id)) {
                $result.Error = 'bad-override-id:' + $id
                return $result
            }
            $val = [string]$p.Value
            if ($script:PolicyAllowed[$id] -notcontains $val) {
                $result.Error = 'bad-override-value:' + $id + '=' + $val
                return $result
            }
            $result.OverrideCount = $result.OverrideCount + 1
        }
    }

    $tProp = $doc.PSObject.Properties['pluginguardTargets']
    if ($null -ne $tProp -and $null -ne $tProp.Value) {
        foreach ($t in @($tProp.Value)) {
            $s = [string]$t
            if ($s -notmatch '^[0-9a-fA-F]{64}$') {
                $result.Error = 'bad-target'
                return $result
            }
        }
    }

    $result.Valid = $true
    return $result
}

# ---------------------------------------------------------------------------
# nativecmd request writer (protocol: <seq>.cmd.tsv, pid line + command)
# ---------------------------------------------------------------------------

function Get-NextNativeSeq {
    param([string]$Dir)
    $max = 0L
    if (Test-Path -LiteralPath $Dir -PathType Container) {
        foreach ($f in @(Get-ChildItem -LiteralPath $Dir -Filter '*.cmd.tsv' -File -ErrorAction SilentlyContinue)) {
            if ($f.Name -match '^(\d+)\.cmd\.tsv$') {
                $n = 0L
                if ([long]::TryParse($Matches[1], [ref]$n) -and $n -gt $max) { $max = $n }
            }
        }
    }
    return ($max + 1)
}

function Write-NativeCommand {
    param($State, [string]$CommandName, [int]$TargetPid)
    $result = [pscustomobject]@{ Ok = $false; Seq = 0L; Deduped = $false; Error = '' }
    if ($TargetPid -le 0) {
        $result.Error = 'no-pid'
        return $result
    }
    if (-not (Test-ProcessAlive -ProcessId $TargetPid)) {
        $result.Error = 'process-gone'
        return $result
    }

    $now = Get-NowMs
    if ($State.LastCommandAt.ContainsKey($CommandName)) {
        $last = [long]$State.LastCommandAt[$CommandName]
        if (($now - $last) -lt $State.CommandDedupeMs) {
            $result.Ok = $true
            $result.Deduped = $true
            return $result
        }
    }

    try {
        if (-not (Test-Path -LiteralPath $State.NativeCmdDir -PathType Container)) {
            New-Item -ItemType Directory -Path $State.NativeCmdDir -Force | Out-Null
        }
        $written = $false
        for ($attempt = 0; $attempt -lt 5 -and -not $written; $attempt++) {
            $seq = Get-NextNativeSeq -Dir $State.NativeCmdDir
            $target = Join-Path $State.NativeCmdDir ($seq.ToString() + '.cmd.tsv')
            if (Test-Path -LiteralPath $target) {
                Start-Sleep -Milliseconds 20
                continue
            }
            $tmp = Join-Path $State.NativeCmdDir ($seq.ToString() + '.cmd.tsv.' + [Guid]::NewGuid().ToString('N') + '.tmp')
            $text = 'pid=' + $TargetPid + "`n" + $CommandName + "`n"
            [System.IO.File]::WriteAllText($tmp, $text, $State.Utf8)
            try {
                [System.IO.File]::Move($tmp, $target)
                $written = $true
                $result.Ok = $true
                $result.Seq = $seq
                $State.LastCommandAt[$CommandName] = $now
                Write-WatchdogLog -State $State -Event 'watchdog.nativecmd.write' -Detail ('cmd=' + $CommandName + ' seq=' + $seq + ' pid=' + $TargetPid)
            } catch {
                try { Remove-Item -LiteralPath $tmp -Force -ErrorAction SilentlyContinue } catch { }
                Start-Sleep -Milliseconds 30
            }
        }
        if (-not $written) { $result.Error = 'write-failed' }
    } catch {
        $result.Error = 'write-error:' + $_.Exception.Message
    }

    if (-not $result.Ok) {
        Write-WatchdogLog -State $State -Event 'watchdog.nativecmd.fail' -Detail ('cmd=' + $CommandName + ' error=' + $result.Error)
    }
    return $result
}

# ---------------------------------------------------------------------------
# optional operator restart (never kills anything itself)
# ---------------------------------------------------------------------------

function Invoke-WatchdogRestart {
    param($State)
    $result = [pscustomobject]@{ Ok = $false; Detail = ''; ProcessId = 0 }
    $cmd = $State.RestartCommand
    if ($null -eq $cmd) { $cmd = '' }
    $cmd = ([string]$cmd).Trim()
    if ($cmd -eq '') {
        $result.Detail = 'not-configured'
        return $result
    }

    try {
        $p = $null
        if (Test-Path -LiteralPath $cmd -PathType Leaf) {
            $ext = [System.IO.Path]::GetExtension($cmd).ToLowerInvariant()
            if ($ext -eq '.ps1') {
                $argLine = '-NoProfile -ExecutionPolicy Bypass -File "' + $cmd + '"'
                $p = Start-Process -FilePath 'powershell.exe' -ArgumentList $argLine -WorkingDirectory $State.GameDir -PassThru -WindowStyle Hidden
            } else {
                $p = Start-Process -FilePath $cmd -WorkingDirectory $State.GameDir -PassThru -WindowStyle Hidden
            }
        } else {
            $shell = $env:ComSpec
            if ($null -eq $shell -or $shell -eq '') { $shell = 'cmd.exe' }
            $p = Start-Process -FilePath $shell -ArgumentList @('/c', $cmd) -WorkingDirectory $State.GameDir -PassThru -WindowStyle Hidden
        }
        $result.Ok = $true
        $result.ProcessId = $p.Id
        $result.Detail = 'pid=' + $p.Id
        Write-WatchdogLog -State $State -Event 'watchdog.restart.run' -Detail ('cmd=' + $cmd + ' pid=' + $p.Id)
    } catch {
        $result.Detail = 'error:' + $_.Exception.Message
        Write-WatchdogLog -State $State -Event 'watchdog.restart.fail' -Detail ('cmd=' + $cmd + ' error=' + $_.Exception.Message)
    }
    return $result
}

# ---------------------------------------------------------------------------
# alert + notification
# ---------------------------------------------------------------------------

function Write-WatchdogAlert {
    param($State, [int]$CheckNo, $Issues)
    $count = 0
    $now = Get-NowMs
    foreach ($issue in @($Issues)) {
        $action = $issue.Action
        if ($null -eq $action -or $action -eq '') { $action = 'none' }
        $key = $issue.Reason + '|' + $action
        if ($State.LastAlertAt.ContainsKey($key)) {
            $last = [long]$State.LastAlertAt[$key]
            if (($now - $last) -lt $State.AlertDedupeMs) { continue }
        }
        $State.LastAlertAt[$key] = $now
        $line = 'at=' + (Get-IsoNow) +
                ' check=' + $CheckNo +
                ' action=' + (ConvertTo-LogText $action) +
                ' reason=' + (ConvertTo-LogText $issue.Reason) +
                ' detail=' + (ConvertTo-LogText $issue.Detail)
        try {
            [System.IO.File]::AppendAllText($State.AlertPath, $line + "`r`n", $State.Utf8)
            $count = $count + 1
        } catch {
            Write-WatchdogLog -State $State -Event 'watchdog.alert.fail' -Detail $_.Exception.Message
        }
    }
    return $count
}

function Send-WatchdogNotification {
    param($State, [string]$Title, [string]$Message)
    if ($State.NoNotify -or $State.NotifyMode -eq 'none') { return }
    if ($State.NotifyMode -eq 'console' -or $State.NotifyMode -eq 'both') {
        Write-Host ('[watchdog] ' + $Title + ': ' + $Message)
    }
    if ($State.NotifyMode -eq 'desktop' -or $State.NotifyMode -eq 'both') {
        try {
            Add-Type -AssemblyName System.Windows.Forms -ErrorAction Stop
            Add-Type -AssemblyName System.Drawing -ErrorAction Stop
            $icon = [System.Drawing.SystemIcons]::Warning
            $ni = New-Object System.Windows.Forms.NotifyIcon
            $ni.Icon = $icon
            $ni.BalloonTipTitle = $Title
            $ni.BalloonTipText = $Message
            $ni.Visible = $true
            $ni.ShowBalloonTip(4000)
            Start-Sleep -Milliseconds 400
            $ni.Dispose()
        } catch {
            Write-WatchdogLog -State $State -Event 'watchdog.notify.warn' -Detail ('desktop failed: ' + $_.Exception.Message)
        }
    }
}

# ---------------------------------------------------------------------------
# one patrol
# ---------------------------------------------------------------------------

function New-WatchdogIssue {
    param(
        [string]$Reason,
        [string]$Detail,
        [string]$Severity = 'critical',
        [string]$Action = ''
    )
    return [pscustomobject]@{ Reason = $Reason; Detail = $Detail; Severity = $Severity; Action = $Action }
}

function Invoke-Patrol {
    param($State)

    $State.CheckNumber = [int]$State.CheckNumber + 1
    $checkNo = [int]$State.CheckNumber
    $now = Get-NowMs
    $issues = New-Object System.Collections.ArrayList
    $hb = Read-HeartbeatFile -Path $State.HeartbeatPath
    $hbState = 'missing'
    $fields = @{}
    $ageMs = 0L
    $fileAgeMs = 0L

    if ($hb.Exists) {
        if (-not $hb.Parsed) {
            $hbState = 'invalid'
        } else {
            $fields = $hb.Fields
            $ageMs = $now - [long]$fields['ts']
            $fileAgeMs = $hb.FileAgeMs
            if ($ageMs -gt $State.StaleMs -or $fileAgeMs -gt $State.StaleMs) {
                $hbState = 'stale'
            } else {
                $hbState = 'fresh'
            }
            $State.LastHeartbeat = $fields
        }
    }

    Write-WatchdogLog -State $State -Event 'watchdog.check' -Detail ('check=' + $checkNo + ' heartbeat=' + $hbState + ' ageMs=' + $ageMs + ' fileAgeMs=' + $fileAgeMs)

    if ($hbState -eq 'missing') {
        [void]$issues.Add((New-WatchdogIssue -Reason 'heartbeat-missing' -Detail ('heartbeat file absent: ' + $State.HeartbeatPath) -Severity 'critical'))
        if ($State.RestartEnabled) {
            $rr = Invoke-WatchdogRestart -State $State
            if ($rr.Ok) {
                $issues[0].Action = 'restart:' + $State.RestartCommand
                $issues[0].Detail = $issues[0].Detail + ' restartPid=' + $rr.ProcessId
            } elseif ($rr.Detail -eq 'not-configured') {
                [void]$issues.Add((New-WatchdogIssue -Reason 'restart-not-configured' -Detail 'watchdog.restart is on but no -RestartCommand was supplied' -Severity 'fatal'))
            } else {
                [void]$issues.Add((New-WatchdogIssue -Reason 'restart-failed' -Detail $rr.Detail -Severity 'fatal'))
            }
        }
    } elseif ($hbState -eq 'invalid') {
        [void]$issues.Add((New-WatchdogIssue -Reason 'heartbeat-invalid' -Detail ('cannot parse heartbeat: ' + $hb.Error) -Severity 'fatal'))
    } else {
        $targetPid = 0
        [void][int]::TryParse([string]$fields['pid'], [ref]$targetPid)
        $alive = Test-ProcessAlive -ProcessId $targetPid

        if (-not $alive) {
            [void]$issues.Add((New-WatchdogIssue -Reason 'process-dead' -Detail ('heartbeat pid=' + $targetPid + ' is not alive') -Severity 'fatal'))
        } else {
            $State.LastKnownPid = $targetPid

            if ($hbState -eq 'stale') {
                [void]$issues.Add((New-WatchdogIssue -Reason 'heartbeat-stale' -Detail ('tsAgeMs=' + $ageMs + ' fileAgeMs=' + $fileAgeMs + ' staleMs=' + $State.StaleMs) -Severity 'critical'))
            }

            # native 心跳在 Java 侧类尚未加载时会显式写 java=absent。此时 seat/selfguard
            # 字段是保守占位（不是真实故障），先不做恢复动作；等 java=present 再巡检，
            # 避免每次启动都误报 seat-missing / selfguard-tampered。
            $javaValue = [string]$fields['java']
            $javaPresent = -not ($javaValue -eq 'absent')
            if ($javaValue -eq 'absent') {
                $State.SeatMissingSince = 0
                $State.SelfguardTamperedSince = 0
            }

            # seat missing -> seatguard.readd on first (and every dedupe-expired) observation
            if ($javaPresent -and [string]$fields['seat'] -eq 'missing') {
                if ($State.SeatMissingSince -eq 0) { $State.SeatMissingSince = $now }
                $dur = $now - [long]$State.SeatMissingSince
                $issue = New-WatchdogIssue -Reason 'seat-missing' -Detail ('seat=missing for ' + $dur + 'ms') -Severity 'critical'
                $cmd = Write-NativeCommand -State $State -CommandName 'seatguard.readd' -TargetPid $targetPid
                if ($cmd.Ok) {
                    if ($cmd.Deduped) {
                        $issue.Action = 'nativecmd:seatguard.readd deduped'
                    } else {
                        $issue.Action = 'nativecmd:seatguard.readd seq=' + $cmd.Seq
                    }
                } else {
                    $issue.Action = 'nativecmd:seatguard.readd failed'
                    $issue.Severity = 'fatal'
                    $issue.Detail = $issue.Detail + ' error=' + $cmd.Error
                }
                [void]$issues.Add($issue)
            } else {
                $State.SeatMissingSince = 0
            }

            # selfguard tampered -> selfguard.restore
            if ($javaPresent -and [string]$fields['selfguard'] -eq 'tampered') {
                if ($State.SelfguardTamperedSince -eq 0) { $State.SelfguardTamperedSince = $now }
                $dur = $now - [long]$State.SelfguardTamperedSince
                $issue = New-WatchdogIssue -Reason 'selfguard-tampered' -Detail ('selfguard=tampered for ' + $dur + 'ms') -Severity 'critical'
                $cmd = Write-NativeCommand -State $State -CommandName 'selfguard.restore' -TargetPid $targetPid
                if ($cmd.Ok) {
                    if ($cmd.Deduped) {
                        $issue.Action = 'nativecmd:selfguard.restore deduped'
                    } else {
                        $issue.Action = 'nativecmd:selfguard.restore seq=' + $cmd.Seq
                    }
                } else {
                    $issue.Action = 'nativecmd:selfguard.restore failed'
                    $issue.Severity = 'fatal'
                    $issue.Detail = $issue.Detail + ' error=' + $cmd.Error
                }
                [void]$issues.Add($issue)
            } else {
                $State.SelfguardTamperedSince = 0
            }

            # policy.json validity + change detection; never writes the file
            $policy = Test-PolicyFile -Path $State.PolicyPath
            if (-not $policy.Valid) {
                $issue = New-WatchdogIssue -Reason 'policy-invalid' -Detail ('policy check failed: ' + $policy.Error) -Severity 'critical'
                $cmd = Write-NativeCommand -State $State -CommandName 'policy.reload' -TargetPid $targetPid
                if ($cmd.Ok) {
                    if ($cmd.Deduped) {
                        $issue.Action = 'nativecmd:policy.reload deduped'
                    } else {
                        $issue.Action = 'nativecmd:policy.reload seq=' + $cmd.Seq
                    }
                } else {
                    $issue.Action = 'nativecmd:policy.reload failed'
                    $issue.Severity = 'fatal'
                    $issue.Detail = $issue.Detail + ' error=' + $cmd.Error
                }
                [void]$issues.Add($issue)
            } else {
                if ($State.LastPolicyHash -eq '') {
                    $State.LastPolicyHash = $policy.Hash
                } elseif ($State.LastPolicyHash -ne $policy.Hash) {
                    $oldHash = [string]$State.LastPolicyHash
                    $issue = New-WatchdogIssue -Reason 'policy-changed' -Detail ('policy.json hash changed ' + $oldHash.Substring(0, 12) + ' -> ' + $policy.Hash.Substring(0, 12)) -Severity 'critical'
                    $cmd = Write-NativeCommand -State $State -CommandName 'policy.reload' -TargetPid $targetPid
                    if ($cmd.Ok) {
                        if ($cmd.Deduped) {
                            $issue.Action = 'nativecmd:policy.reload deduped'
                        } else {
                            $issue.Action = 'nativecmd:policy.reload seq=' + $cmd.Seq
                        }
                        $State.LastPolicyHash = $policy.Hash
                    } else {
                        $issue.Action = 'nativecmd:policy.reload failed'
                        $issue.Severity = 'fatal'
                        $issue.Detail = $issue.Detail + ' error=' + $cmd.Error
                    }
                    [void]$issues.Add($issue)
                }
            }

            # marker + premain order are advisory (they do not flip the exit code)
            if (-not (Test-Path -LiteralPath $State.MarkerPath -PathType Leaf)) {
                [void]$issues.Add((New-WatchdogIssue -Reason 'marker-missing' -Detail ('early marker absent: ' + $State.MarkerPath) -Severity 'advisory'))
            }
            if ([string]$fields['order.premain'] -eq 'later') {
                [void]$issues.Add((New-WatchdogIssue -Reason 'premain-later' -Detail 'order.premain=later' -Severity 'advisory'))
            }
        }
    }

    $issueArray = $issues.ToArray()
    $alertCount = Write-WatchdogAlert -State $State -CheckNo $checkNo -Issues $issueArray
    if ($alertCount -gt 0) {
        $reasons = @()
        foreach ($i in $issueArray) { if ($reasons -notcontains $i.Reason) { $reasons += $i.Reason } }
        Send-WatchdogNotification -State $State -Title ('StarSword watchdog check ' + $checkNo) -Message ($reasons -join ',')
    }

    $critical = @($issueArray | Where-Object { $_.Severity -ne 'advisory' })
    $fatal = @($issueArray | Where-Object { $_.Severity -eq 'fatal' })
    $recovery = @($issueArray | Where-Object { $_.Action -match '^(nativecmd|restart):' })

    $exitCode = 0
    if ($critical.Count -eq 0) {
        $exitCode = 0
    } elseif ($fatal.Count -gt 0) {
        $exitCode = 2
    } elseif ($recovery.Count -gt 0) {
        $exitCode = 1
    } else {
        $exitCode = 2
    }

    $actionNames = @()
    foreach ($i in $issueArray) {
        if ($i.Action -ne '' -and $null -ne $i.Action) { $actionNames += $i.Action }
    }
    Write-WatchdogLog -State $State -Event 'watchdog.result' -Detail ('check=' + $checkNo + ' heartbeat=' + $hbState + ' exit=' + $exitCode + ' issues=' + $issueArray.Count + ' actions=' + ($actionNames -join ';'))

    return [pscustomobject]@{
        ExitCode  = $exitCode
        Heartbeat = $hbState
        Issues    = $issueArray
        Check     = $checkNo
    }
}

# ---------------------------------------------------------------------------
# self-test (five inputs, temporary dirs only)
# ---------------------------------------------------------------------------

function Add-SelfTestCheck {
    param([bool]$Condition, [string]$Name)
    $script:SelfTestChecks = $script:SelfTestChecks + 1
    if ($Condition) {
        Write-Host ('PASS ' + $Name)
    } else {
        $script:SelfTestFailures = $script:SelfTestFailures + 1
        Write-Host ('FAIL ' + $Name)
    }
}

function New-SelfTestCase {
    param(
        [string]$Root,
        [string]$Name,
        [bool]$ForceRestart = $false,
        [bool]$RestartViaConfig = $false
    )
    $dir = Join-Path $Root $Name
    $logs = Join-Path $dir 'logs'
    $cfg = Join-Path (Join-Path $dir 'config') 'star_sword'
    New-Item -ItemType Directory -Path $logs -Force | Out-Null
    New-Item -ItemType Directory -Path $cfg -Force | Out-Null
    New-Item -ItemType Directory -Path (Join-Path $cfg 'nativecmd') -Force | Out-Null

    $utf8 = New-Object System.Text.UTF8Encoding -ArgumentList @($false)
    $policy = '{"version":1,"mode":"coexist","override":{"selfguard":"restore"},"pluginguardTargets":[],"updatedAt":"2026-01-01T00:00:00Z","by":"selftest"}'
    [System.IO.File]::WriteAllText((Join-Path $cfg 'policy.json'), $policy, $utf8)
    [System.IO.File]::WriteAllText((Join-Path $logs 'star_sword_early.marker'), ('at=' + (Get-IsoNow) + "`npid=" + $PID + "`nentry=selftest`norder=first`n"), $utf8)

    if ($RestartViaConfig) {
        [System.IO.File]::WriteAllText((Join-Path $cfg 'watchdog.properties'), "watchdog.restart=on`nwatchdog.notify=none`n", $utf8)
    }

    $restartCmd = Join-Path $dir 'fake-restart.cmd'
    $restartMarker = Join-Path $dir 'restart.marker'
    $cmdText = '@echo off' + "`r`n" + 'echo restarted>>"' + $restartMarker + '"' + "`r`n"
    [System.IO.File]::WriteAllText($restartCmd, $cmdText, $utf8)

    $state = New-WatchdogState -GameDir $dir -LogDir $logs -ForceRestart $ForceRestart -RestartCommand $restartCmd -NoNotify $true
    return [pscustomobject]@{
        Dir           = $dir
        Logs          = $logs
        State         = $state
        RestartMarker = $restartMarker
        RestartCmd    = $restartCmd
        Utf8          = $utf8
    }
}

function Write-SelfTestHeartbeat {
    param(
        $Case,
        [int]$AgeMs = 0,
        [string]$Seat = 'ok',
        [string]$Selfguard = 'ok',
        [string]$PolicyMode = 'coexist',
        [string]$Channel = 'native',
        [string]$Order = 'first'
    )
    $ts = (Get-NowMs) - $AgeMs
    $epoch = [DateTimeOffset]::FromUnixTimeMilliseconds($ts).ToString('yyyy-MM-ddTHH:mm:ss.fffZ')
    $lines = @(
        'pid=' + $PID
        'ts=' + $ts
        'epoch=' + $epoch
        'channel=' + $Channel
        'seat=' + $Seat
        'selfguard=' + $Selfguard
        'policy=' + $PolicyMode
        'order.premain=' + $Order
        'cflh=0'
    )
    $hb = Join-Path $Case.Logs 'star_sword.heartbeat'
    [System.IO.File]::WriteAllText($hb, (($lines -join "`n") + "`n"), $Case.Utf8)
    if ($AgeMs -gt 0) {
        try {
            (Get-Item -LiteralPath $hb).LastWriteTimeUtc = [DateTime]::UtcNow.AddMilliseconds(-$AgeMs)
        } catch {
            # ts age still makes it stale
        }
    }
    return $hb
}

function Get-SelfTestCommandFiles {
    param($Case)
    $dir = $Case.State.NativeCmdDir
    if (-not (Test-Path -LiteralPath $dir -PathType Container)) { return @() }
    return @(Get-ChildItem -LiteralPath $dir -Filter '*.cmd.tsv' -File | Sort-Object Name)
}

function Get-SelfTestCommandNames {
    param($Case)
    $out = @()
    foreach ($f in @(Get-SelfTestCommandFiles -Case $Case)) {
        try {
            $lines = [System.IO.File]::ReadAllLines($f.FullName)
            if ($lines.Count -ge 2) { $out += $lines[1].Trim() }
        } catch { }
    }
    return $out
}

function Wait-SelfTestFile {
    param([string]$Path, [int]$TimeoutMs)
    $sw = [System.Diagnostics.Stopwatch]::StartNew()
    while ($sw.ElapsedMilliseconds -lt $TimeoutMs) {
        if (Test-Path -LiteralPath $Path -PathType Leaf) { return $true }
        Start-Sleep -Milliseconds 100
    }
    return (Test-Path -LiteralPath $Path -PathType Leaf)
}

function Invoke-WatchdogSelfTest {
    $root = Join-Path ([System.IO.Path]::GetTempPath()) ('ss-watchdog-selftest-' + (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + $PID)
    New-Item -ItemType Directory -Path $root -Force | Out-Null
    Write-Host ('selftest workdir=' + $root)

    try {
        # ---- 1) fresh: exit 0, no action --------------------------------
        $c = New-SelfTestCase -Root $root -Name 'fresh'
        [void](Write-SelfTestHeartbeat -Case $c -AgeMs 0)
        $r = Invoke-Patrol -State $c.State
        Add-SelfTestCheck ($r.ExitCode -eq 0) 'fresh: exit 0'
        Add-SelfTestCheck ((Get-SelfTestCommandFiles -Case $c).Count -eq 0) 'fresh: no nativecmd files'
        Add-SelfTestCheck (-not (Test-Path -LiteralPath $c.State.AlertPath -PathType Leaf)) 'fresh: no alert file'
        $allIdsPolicy = '{"version":1,"mode":"coexist","override":{"policy.mode":"coexist","attachguard":"audit","exitblock":"log","pluginguard":"report","seatguard":"readd-own","selfguard":"restore","deathtrap.counter":"report","deathtrap.yield":"on","contractl2":"dryrun","s3":"dryrun","dispatch":"off"}}'
        [System.IO.File]::WriteAllText((Join-Path $c.State.ConfigDir 'policy.json'), $allIdsPolicy, $c.Utf8)
        $pv = Test-PolicyFile -Path $c.State.PolicyPath
        Add-SelfTestCheck ($pv.Valid -and $pv.OverrideCount -eq 11) 'policy whitelist: all 11 ids accepted'

        # ---- 2) stale: commands + alert, restart must NOT run -----------
        $c = New-SelfTestCase -Root $root -Name 'stale' -ForceRestart $true
        [void](Write-SelfTestHeartbeat -Case $c -AgeMs 20000 -Seat 'missing' -Selfguard 'tampered')
        $r = Invoke-Patrol -State $c.State
        $files = @(Get-SelfTestCommandFiles -Case $c)
        $names = @(Get-SelfTestCommandNames -Case $c)
        Add-SelfTestCheck ($r.ExitCode -eq 1) 'stale: exit 1 (recovery action issued)'
        Add-SelfTestCheck ($files.Count -eq 2) 'stale: wrote exactly 2 nativecmd files'
        Add-SelfTestCheck ($names -contains 'seatguard.readd') 'stale: wrote seatguard.readd'
        Add-SelfTestCheck ($names -contains 'selfguard.restore') 'stale: wrote selfguard.restore'
        $alertText = ''
        if (Test-Path -LiteralPath $c.State.AlertPath -PathType Leaf) {
            $alertText = [System.IO.File]::ReadAllText($c.State.AlertPath)
        }
        Add-SelfTestCheck (($alertText -match 'heartbeat-stale') -and ($alertText -match 'seat-missing') -and ($alertText -match 'selfguard-tampered')) 'stale: alert has stale/seat/selfguard'
        Add-SelfTestCheck (-not (Test-Path -LiteralPath $c.RestartMarker -PathType Leaf)) 'stale: restart not triggered'
        $r2 = Invoke-Patrol -State $c.State
        Add-SelfTestCheck ((Get-SelfTestCommandFiles -Case $c).Count -eq 2) 'stale: command dedupe within 10s'
        Add-SelfTestCheck ($r2.ExitCode -eq 1) 'stale: second check exit 1'

        # ---- 3a) missing, restart off: exit 2, alert only ---------------
        $c = New-SelfTestCase -Root $root -Name 'missing-restart-off'
        $r = Invoke-Patrol -State $c.State
        $alertText = ''
        if (Test-Path -LiteralPath $c.State.AlertPath -PathType Leaf) {
            $alertText = [System.IO.File]::ReadAllText($c.State.AlertPath)
        }
        Add-SelfTestCheck ($r.Heartbeat -eq 'missing') 'missing: detected as missing'
        Add-SelfTestCheck ($r.ExitCode -eq 2) 'missing(restart=off): exit 2'
        Add-SelfTestCheck ((Get-SelfTestCommandFiles -Case $c).Count -eq 0) 'missing(restart=off): no nativecmd files'
        Add-SelfTestCheck ($alertText -match 'heartbeat-missing') 'missing: alert has heartbeat-missing'
        Add-SelfTestCheck (-not (Test-Path -LiteralPath $c.RestartMarker -PathType Leaf)) 'missing(restart=off): restart not triggered'

        # ---- 3b) missing, restart on via watchdog.properties ------------
        $c = New-SelfTestCase -Root $root -Name 'missing-restart-on' -RestartViaConfig $true
        $r = Invoke-Patrol -State $c.State
        Add-SelfTestCheck ($c.State.RestartEnabled) 'missing: watchdog.restart=on honored'
        Add-SelfTestCheck ($r.ExitCode -eq 1) 'missing(restart=on): exit 1'
        Add-SelfTestCheck (Wait-SelfTestFile -Path $c.RestartMarker -TimeoutMs 5000) 'missing(restart=on): restart command ran'
        $rlog = ''
        if (Test-Path -LiteralPath $c.State.LogPath -PathType Leaf) {
            $rlog = [System.IO.File]::ReadAllText($c.State.LogPath)
        }
        Add-SelfTestCheck ($rlog -match 'watchdog\.restart\.run') 'missing(restart=on): log watchdog.restart.run'

        # ---- 4) seat missing with fresh heartbeat -----------------------
        $c = New-SelfTestCase -Root $root -Name 'seat-missing'
        [void](Write-SelfTestHeartbeat -Case $c -AgeMs 0 -Seat 'missing')
        $r = Invoke-Patrol -State $c.State
        $files = @(Get-SelfTestCommandFiles -Case $c)
        $names = @(Get-SelfTestCommandNames -Case $c)
        Add-SelfTestCheck ($r.ExitCode -eq 1) 'seat missing: exit 1'
        Add-SelfTestCheck ($files.Count -eq 1) 'seat missing: wrote exactly 1 nativecmd file'
        Add-SelfTestCheck ($names -contains 'seatguard.readd') 'seat missing: wrote seatguard.readd'
        if ($files.Count -ge 1) {
            $lines = [System.IO.File]::ReadAllLines($files[0].FullName)
            Add-SelfTestCheck ($lines[0] -eq ('pid=' + $PID)) 'seat missing: nativecmd first line is pid'
            Add-SelfTestCheck ($lines[1] -eq 'seatguard.readd') 'seat missing: nativecmd second line is command'
        } else {
            Add-SelfTestCheck $false 'seat missing: nativecmd first line is pid'
            Add-SelfTestCheck $false 'seat missing: nativecmd second line is command'
        }
        Add-SelfTestCheck (@(Get-ChildItem -LiteralPath $c.State.NativeCmdDir -Filter '*.tmp' -File -ErrorAction SilentlyContinue).Count -eq 0) 'seat missing: no leftover .tmp files'

        # ---- 5) bad policy ----------------------------------------------
        $c = New-SelfTestCase -Root $root -Name 'bad-policy'
        [void](Write-SelfTestHeartbeat -Case $c -AgeMs 0)
        [System.IO.File]::WriteAllText((Join-Path $c.State.ConfigDir 'policy.json'), '{ bad json', $c.Utf8)
        $r = Invoke-Patrol -State $c.State
        $names = @(Get-SelfTestCommandNames -Case $c)
        $alertText = ''
        if (Test-Path -LiteralPath $c.State.AlertPath -PathType Leaf) {
            $alertText = [System.IO.File]::ReadAllText($c.State.AlertPath)
        }
        Add-SelfTestCheck ($r.ExitCode -eq 1) 'bad policy: exit 1'
        Add-SelfTestCheck ($names -contains 'policy.reload') 'bad policy: wrote policy.reload'
        Add-SelfTestCheck ($alertText -match 'policy-invalid') 'bad policy: alert has policy-invalid'
    } catch {
        $script:SelfTestFailures = $script:SelfTestFailures + 1
        Write-Host ('FAIL selftest exception: ' + $_.Exception.Message)
        Write-Host $_.ScriptStackTrace
    }

    if ($script:SelfTestFailures -eq 0) {
        Write-Host ('WATCHDOG SELFTEST OK (' + $script:SelfTestChecks + ' checks)')
        return 0
    }
    Write-Host ('WATCHDOG SELFTEST FAILED (' + $script:SelfTestFailures + ' failures / ' + $script:SelfTestChecks + ' checks)')
    return 1
}

# ---------------------------------------------------------------------------
# main
# ---------------------------------------------------------------------------

if ($SelfTest) {
    $rc = Invoke-WatchdogSelfTest
    exit $rc
}

if ($IntervalMs -lt 250 -or $IntervalMs -gt 3600000) {
    Write-Host ('watchdog: invalid -IntervalMs ' + $IntervalMs + ' (250..3600000)')
    exit 2
}
if ($StaleMs -lt 1000 -or $StaleMs -gt 3600000) {
    Write-Host ('watchdog: invalid -StaleMs ' + $StaleMs + ' (1000..3600000)')
    exit 2
}

if ($GameDir -eq '') {
    $gamePath = (Get-Location).Path
} else {
    $gamePath = [System.IO.Path]::GetFullPath($GameDir)
}
if (-not (Test-Path -LiteralPath $gamePath -PathType Container)) {
    Write-Host ('watchdog: game dir not found: ' + $gamePath)
    exit 2
}

$state = New-WatchdogState -GameDir $gamePath -LogDir $LogDir -ForceRestart ([bool]$Restart) -RestartCommand $RestartCommand -NoNotify ([bool]$NoNotify) -IntervalMs $IntervalMs -StaleMs $StaleMs

Write-WatchdogLog -State $state -Event 'watchdog.start' -Detail ('gameDir=' + $state.GameDir + ' logDir=' + $state.LogDir + ' intervalMs=' + $IntervalMs + ' staleMs=' + $StaleMs + ' restart=' + $state.RestartEnabled + ' once=' + [bool]$Once)

if ($ParentPid -gt 0 -and -not (Test-ProcessAlive -ProcessId $ParentPid)) {
    Write-WatchdogLog -State $state -Event 'watchdog.parent.gone' -Detail ('parentPid=' + $ParentPid)
    exit 0
}

$locked = Enter-WatchdogLock -State $state
if (-not $locked) {
    exit 0
}

$exitCode = 0
try {
    if ($Once) {
        try {
            $r = Invoke-Patrol -State $state
            $exitCode = [int]$r.ExitCode
            if (-not $NoNotify) {
                Write-Host ('[watchdog] once heartbeat=' + $r.Heartbeat + ' issues=' + $r.Issues.Count + ' exit=' + $exitCode)
            }
        } catch {
            Write-WatchdogLog -State $state -Event 'watchdog.error' -Detail $_.Exception.Message
            Write-Host ('[watchdog] error: ' + $_.Exception.Message)
            $exitCode = 2
        }
    } else {
        while ($true) {
            if ($ParentPid -gt 0 -and -not (Test-ProcessAlive -ProcessId $ParentPid)) {
                Write-WatchdogLog -State $state -Event 'watchdog.parent.gone' -Detail ('parentPid=' + $ParentPid)
                $exitCode = 0
                break
            }
            try {
                [void](Invoke-Patrol -State $state)
            } catch {
                Write-WatchdogLog -State $state -Event 'watchdog.error' -Detail $_.Exception.Message
            }
            $waited = 0
            while ($waited -lt $IntervalMs) {
                $slice = 250
                if (($IntervalMs - $waited) -lt $slice) { $slice = $IntervalMs - $waited }
                Start-Sleep -Milliseconds $slice
                $waited = $waited + $slice
                if ($ParentPid -gt 0 -and -not (Test-ProcessAlive -ProcessId $ParentPid)) { break }
            }
            if ($ParentPid -gt 0 -and -not (Test-ProcessAlive -ProcessId $ParentPid)) {
                Write-WatchdogLog -State $state -Event 'watchdog.parent.gone' -Detail ('parentPid=' + $ParentPid)
                $exitCode = 0
                break
            }
        }
    }
} finally {
    Exit-WatchdogLock -State $state
    Write-WatchdogLog -State $state -Event 'watchdog.stop' -Detail ('pid=' + $PID + ' exit=' + $exitCode)
}

exit $exitCode
