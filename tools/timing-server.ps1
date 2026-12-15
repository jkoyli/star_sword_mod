# timing-server.ps1 - launch a real Forge dedicated server for timing verification.
#
# Measurement only: every stdout/stderr line is timestamped by this wrapper the
# moment it is read (wall clock + process-relative uptime), so our own log lines
# (which carry ISO-8601 timestamps) and third-party System.out lines can be
# ordered in the same launch. The wrapper never modifies the server or any jar.
#
# Usage:
#   powershell -NoProfile -ExecutionPolicy Bypass -File tools\timing-server.ps1 `
#       -ServerDir build\timing-verify\server -OutDir build\timing-verify\runs\s1a `
#       -JvmArgs "-Xms1G -Xmx2G -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -Dstar_sword.log=true" `
#       -DoneTimeoutSec 240 -SettleSec 25 -HardTimeoutSec 330
#
# Exit code: 0 = server reached Done and was stopped after settle; 2 = process
# exited before Done (see summary.txt / timeline.txt); 3 = timeout.

param(
    [Parameter(Mandatory = $true)][string]$ServerDir,
    [Parameter(Mandatory = $true)][string]$OutDir,
    [string]$Java = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot\bin\java.exe',
    [string]$JvmArgs = '-Xms1G -Xmx2G -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8',
    [string]$ForgeArgsFile = 'libraries/net/minecraftforge/forge/1.20.1-47.4.29/win_args.txt',
    [string]$ProgramArgs = 'nogui',
    [int]$DoneTimeoutSec = 240,
    [int]$SettleSec = 25,
    [int]$HardTimeoutSec = 360,
    [switch]$KeepAlive
)

$ErrorActionPreference = 'Stop'

function NowStamp { return (Get-Date).ToString('yyyy-MM-dd HH:mm:ss.fff') }

$serverFull = (Resolve-Path -LiteralPath $ServerDir).Path
New-Item -ItemType Directory -Force -Path $OutDir | Out-Null
$outFull = (Resolve-Path -LiteralPath $OutDir).Path
$timelinePath = Join-Path $outFull 'timeline.txt'
$summaryPath = Join-Path $outFull 'summary.txt'
$cmdPath = Join-Path $outFull 'run-server.cmd'
$utf8 = New-Object System.Text.UTF8Encoding($false)

if (-not (Test-Path -LiteralPath $Java)) { throw "java not found: $Java" }
if (-not (Test-Path -LiteralPath (Join-Path $serverFull $ForgeArgsFile))) { throw "forge args file missing under server dir: $ForgeArgsFile" }

$cmdBody = "@echo off`r`n" +
    "setlocal`r`n" +
    "cd /d `"$serverFull`"`r`n" +
    "`"$Java`" $JvmArgs @user_jvm_args.txt @$ForgeArgsFile $ProgramArgs`r`n"
[IO.File]::WriteAllText($cmdPath, $cmdBody, (New-Object System.Text.ASCIIEncoding))

$started = Get-Date
$sw = [System.Diagnostics.Stopwatch]::StartNew()
$writer = New-Object System.IO.StreamWriter($timelinePath, $false, $utf8)
$writer.AutoFlush = $true

$psi = New-Object System.Diagnostics.ProcessStartInfo
$psi.FileName = $env:ComSpec
$psi.Arguments = '/d /s /c ""' + $cmdPath + '" 2>&1"'
$psi.WorkingDirectory = $serverFull
$psi.UseShellExecute = $false
$psi.CreateNoWindow = $true
$psi.RedirectStandardOutput = $true
$psi.RedirectStandardError = $true
$psi.RedirectStandardInput = $true
$psi.StandardOutputEncoding = $utf8
$psi.StandardErrorEncoding = $utf8

$p = [System.Diagnostics.Process]::Start($psi)
$pidValue = $p.Id
Write-Output ("started cmd pid=" + $pidValue + " serverDir=" + $serverFull + " outDir=" + $outFull)

$done = $false
$doneAt = $null
$exitedEarly = $false
$timedOut = $false
$lineTask = $p.StandardOutput.ReadLineAsync()
$errTask = $p.StandardError.ReadLineAsync()
$stopDeadline = $null

function Write-Line([string]$line, [string]$source) {
    $rel = $sw.ElapsedMilliseconds
    $writer.WriteLine(("[{0}] [+{1,7}ms] [{2}] {3}" -f (NowStamp), $rel, $source, $line))
}

try {
    while ($true) {
        if ($lineTask -ne $null -and $lineTask.Wait(50)) {
            $line = $lineTask.Result
            if ($line -eq $null) {
                $lineTask = $null
            } else {
                Write-Line $line 'out'
                if ($line -match 'Done \([0-9.]+s\)! For help, type') {
                    $done = $true
                    $doneAt = Get-Date
                    if (-not $KeepAlive) { $stopDeadline = (Get-Date).AddSeconds($SettleSec) }
                }
                $lineTask = $p.StandardOutput.ReadLineAsync()
            }
        }
        if ($errTask -ne $null -and $errTask.Wait(10)) {
            $eline = $errTask.Result
            if ($eline -eq $null) {
                $errTask = $null
            } else {
                Write-Line $eline 'err'
                $errTask = $p.StandardError.ReadLineAsync()
            }
        }
        if ($p.HasExited) {
            $exitedEarly = -not $done
            break
        }
        $now = Get-Date
        if ($stopDeadline -and $now -ge $stopDeadline) { break }
        if (-not $done -and $sw.Elapsed.TotalSeconds -ge $DoneTimeoutSec) { $timedOut = $true; break }
        if ($sw.Elapsed.TotalSeconds -ge $HardTimeoutSec) { $timedOut = $true; break }
    }

    # Drain what is left briefly.
    $drainEnd = (Get-Date).AddSeconds(2)
    while ((Get-Date) -lt $drainEnd -and $lineTask -ne $null) {
        if ($lineTask.Wait(50)) {
            $line = $lineTask.Result
            if ($line -eq $null) { $lineTask = $null }
            else {
                Write-Line $line 'out'
                $lineTask = $p.StandardOutput.ReadLineAsync()
            }
        } else { break }
    }
}
finally {
    if (-not $p.HasExited) {
        # stop the whole tree (cmd -> java)
        & taskkill.exe /PID $pidValue /T /F 2>&1 | Out-Null
        if (-not $p.WaitForExit(10000)) {
            try { $p.Kill() } catch { }
        }
    }
    $sw.Stop()
    $writer.Dispose()
}

$exitCode = $null
try { $exitCode = $p.ExitCode } catch { }

# ---- collect evidence ------------------------------------------------------
$evi = Join-Path $outFull 'evidence'
New-Item -ItemType Directory -Force -Path $evi | Out-Null
$copies = @(
    'logs', 'config\star_sword', 'config\yongye_watch.cfg', 'config\yongye_selfrescue.txt',
    'crash-reports', 'hs_err_pid*.log', 'replay_pid*.log'
)
foreach ($rel in $copies) {
    $items = @(Get-ChildItem -Path (Join-Path $serverFull $rel) -ErrorAction SilentlyContinue)
    foreach ($it in $items) {
        $dest = Join-Path $evi $it.Name
        if ($it.PSIsContainer) {
            if (Test-Path -LiteralPath $dest) { Remove-Item -Recurse -Force -LiteralPath $dest }
            Copy-Item -LiteralPath $it.FullName -Destination $dest -Recurse -Force
        } else {
            Copy-Item -LiteralPath $it.FullName -Destination $dest -Force
        }
    }
}
$mods = @(Get-ChildItem -LiteralPath (Join-Path $serverFull 'mods') -File -ErrorAction SilentlyContinue | ForEach-Object { "$($_.Name)|$($_.Length)|$((Get-FileHash -LiteralPath $_.FullName -Algorithm SHA256).Hash.ToLower())" })
[IO.File]::WriteAllLines((Join-Path $outFull 'mods.txt'), $mods, $utf8)

$crashFiles = @()
$crashDir = Join-Path $serverFull 'crash-reports'
if (Test-Path -LiteralPath $crashDir) {
    $crashFiles = @(Get-ChildItem -LiteralPath $crashDir -File -ErrorAction SilentlyContinue | Where-Object { $_.LastWriteTime -ge $started.AddSeconds(-2) } | ForEach-Object { $_.FullName })
}
$hsErr = @(Get-ChildItem -LiteralPath $serverFull -Filter 'hs_err_pid*.log' -File -ErrorAction SilentlyContinue | Where-Object { $_.LastWriteTime -ge $started.AddSeconds(-2) } | ForEach-Object { $_.FullName })

$verdict = if ($done -and -not $exitedEarly) { 'DONE' } elseif ($timedOut) { 'TIMEOUT' } else { 'EXITED_EARLY' }
$summary = @()
$summary += "verdict=$verdict"
$summary += "started=$($started.ToString('yyyy-MM-dd HH:mm:ss.fff'))"
$summary += "ended=$((Get-Date).ToString('yyyy-MM-dd HH:mm:ss.fff'))"
$summary += "elapsedMs=$($sw.ElapsedMilliseconds)"
$summary += "reachedDone=$done"
$summary += "doneAt=$(if ($doneAt) { $doneAt.ToString('yyyy-MM-dd HH:mm:ss.fff') } else { '-' })"
$summary += "processExitCode=$exitCode"
$summary += "cmdPid=$pidValue"
$summary += "serverDir=$serverFull"
$summary += "jvmArgs=$JvmArgs"
$summary += "forgeArgsFile=$ForgeArgsFile"
$summary += "programArgs=$ProgramArgs"
$summary += "crashReports=$($crashFiles.Count)"
$summary += "hsErr=$($hsErr.Count)"
$summary += "mods=$($mods.Count)"
foreach ($m in $mods) { $summary += "mod=$m" }
[IO.File]::WriteAllLines($summaryPath, $summary, $utf8)
Write-Output ("verdict=$verdict done=$done elapsedMs=$($sw.ElapsedMilliseconds) crashReports=$($crashFiles.Count) hsErr=$($hsErr.Count)")

if ($done -and -not $exitedEarly) { exit 0 } elseif ($timedOut) { exit 3 } else { exit 2 }
