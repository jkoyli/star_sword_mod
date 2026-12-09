<#
.SYNOPSIS
  starsword_jvmti M-E-b (structural/event invariants: data-driven periodic detection) selftest.

.DESCRIPTION
  Exercises the native agent's M-E-b feature end to end with fully synthetic, neutral fixtures
  (starsword/selftest/inv/{A,B,Holder,InvariantTargetMain}):
    invariants=<TSV>   runner-declared invariants (name/probe/matcher/expected)
    invariantms=<ms>   periodic detection interval
    events             invariant.disabled|start|tick|drift|recovered|error|done

  Every probe reuses the jniops op/value contract (PROTOCOL 4.6), plus `save=<alias>` and
  `ref:<alias>` for cross-row structural paths. The target JVM prints a BASELINE line plus
  repeating STATE lines; the script can trigger a state mutation (simulated external structural
  tampering) and a revert through marker files. No bytecode tampering is needed: M-E-b detects
  runtime structural state drift (object identity / map size / counter), unlike M5 which defends
  class bytes.

  Cases:
    1) ok            : invariants match; ticks ok=5 drift=0 error=0; no invariant.drift
    2) drift         : mutate marker (A -> B), map (size 2 -> 3), counter (7 -> 0)
                       expect invariant.drift for all three names -> revert -> invariant.recovered
    3) error         : one probe references a missing member -> invariant.error reason=notFound,
                       other rows still ok, JVM does not crash
    4) off           : no invariants option -> invariant.disabled reason=noFile, no invariant.tick
    5) badfile-format: garbage invariants file -> invariant.disabled reason=badFile, JVM alive
    6) badfile-missing: nonexistent invariants file -> invariant.disabled reason=badFile

  Injection modes:
    -Injection startup (default): native agent via -agentpath at JVM startup (no cross-process
      attach; recommended for restricted sessions / CI).
    -Injection attach: external JDK Attach API (AttachMain), like the M0/M5 selftests.

  This script NEVER rebuilds the native DLL (the Lead builds it); it only compiles the pure-JDK
  selftest sources. Temporary output goes to %TEMP%\starsword_jvmti_me_b and is removed on
  success unless -Keep is given.

.PARAMETER JdkHome
  JDK17 home. Default order: this parameter > $env:JDK_HOME > pinned path > $env:JAVA_HOME.

.PARAMETER DllPath
  starsword_jvmti.dll path; default = native toolchain output.

.PARAMETER Keep
  Keep the temporary directory (classes/logs/console output) for troubleshooting.

.PARAMETER WaitSeconds
  Max seconds for each target/attach wait phase. Default 35.

.PARAMETER ReactionSeconds
  Max seconds to wait for an invariant reaction (drift/recovered/error). Default 15.

.PARAMETER Injection
  startup (default) = -agentpath at JVM startup; attach = external JDK Attach API.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-invariant-selftest.ps1

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-invariant-selftest.ps1 -Injection attach -Keep
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$DllPath = "",
    [switch]$Keep,
    [int]$WaitSeconds = 35,
    [int]$ReactionSeconds = 15,
    [ValidateSet('attach', 'startup')]
    [string]$Injection = 'startup'
)

$ErrorActionPreference = 'Stop'
$script:Failures = New-Object System.Collections.ArrayList
$script:KeyLines = New-Object System.Collections.ArrayList
$script:CheckCount = 0

function Write-Info([string]$msg) { Write-Host ("[meb] " + $msg) }
function Write-Ok([string]$msg) { $script:CheckCount++; Write-Host ("[ ok ] " + $msg) }
function Add-Failure([string]$msg) {
    [void]$script:Failures.Add($msg)
    Write-Host ("[FAIL] " + $msg) -ForegroundColor Red
}
function Check([bool]$condition, [string]$msg) {
    if ($condition) { Write-Ok $msg } else { Add-Failure $msg }
}

function Read-Lines([string]$path) {
    if (-not (Test-Path -LiteralPath $path)) { return @() }
    try {
        return @(Get-Content -LiteralPath $path -ErrorAction Stop)
    } catch {
        return @()
    }
}

function Read-Text([string]$path) {
    if (-not (Test-Path -LiteralPath $path)) { return '' }
    try {
        return (Get-Content -LiteralPath $path -Raw -ErrorAction Stop)
    } catch {
        return ''
    }
}

function Wait-RegexInFile([string]$path, [string]$pattern, [int]$seconds) {
    $deadline = (Get-Date).AddSeconds($seconds)
    while ((Get-Date) -lt $deadline) {
        foreach ($ln in (Read-Lines $path)) {
            if ($ln -match $pattern) { return $ln }
        }
        Start-Sleep -Milliseconds 100
    }
    return $null
}

function Wait-TickLine([string]$path, [string]$pattern, [int]$seconds) {
    return (Wait-RegexInFile $path $pattern $seconds)
}

function Test-PidAlive([int]$processId) {
    if ($processId -le 0) { return $false }
    try {
        $null = Get-Process -Id $processId -ErrorAction Stop
        return $true
    } catch {
        return $false
    }
}

function Get-LastLineLike([string]$text, [string]$prefix) {
    $found = @($text -split "`r?`n" | Where-Object { $_ -like ($prefix + '*') })
    if ($found.Count -eq 0) { return '' }
    return $found[$found.Count - 1]
}

function Count-Regex([string[]]$lines, [string]$pattern) {
    $n = 0
    foreach ($ln in $lines) {
        if ($ln -match $pattern) { $n++ }
    }
    return $n
}

$selftestDir = $PSScriptRoot
$agentRoot = Split-Path -Parent $selftestDir
$repoRoot = Split-Path -Parent (Split-Path -Parent $agentRoot)
$fixtureDir = Join-Path $repoRoot 'native\selftest'
$toolchainDll = 'C:\Users\luoxi\AppData\Local\native-toolchain\out\starsword_jvmti\starsword_jvmti.dll'
$cmdExe = Join-Path $env:SystemRoot 'System32\cmd.exe'

# ---------------------------------------------------------------------------
# 1) JDK17
# ---------------------------------------------------------------------------
$jdk = $JdkHome
if (-not $jdk) { $jdk = $env:JDK_HOME }
if (-not $jdk) {
    $common = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
    if (Test-Path -LiteralPath $common) { $jdk = $common }
}
if (-not $jdk) { $jdk = $env:JAVA_HOME }
if ($jdk -and -not (Test-Path -LiteralPath $jdk)) { Add-Failure "JDK path does not exist: $jdk" }
if ($jdk) { $jdk = (Resolve-Path -LiteralPath $jdk).Path }
$javac = if ($jdk) { Join-Path $jdk 'bin\javac.exe' } else { '' }
$java = if ($jdk) { Join-Path $jdk 'bin\java.exe' } else { '' }
if (-not (Test-Path -LiteralPath $javac)) { Add-Failure "javac not found: $javac" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI INVARIANT SELFTEST FAIL' -ForegroundColor Red; exit 1 }
Write-Info ("JDK17 = " + $jdk)
Write-Info ("injection = " + $Injection)

# ---------------------------------------------------------------------------
# 2) DLL (built by the Lead; this script never rebuilds it)
# ---------------------------------------------------------------------------
if (-not $DllPath) { $DllPath = $toolchainDll }
if (-not (Test-Path -LiteralPath $DllPath)) {
    Add-Failure ("DLL not found: " + $DllPath + " (the Lead must build it; this script never rebuilds the native DLL)")
    Write-Host 'SS_JYMTI INVARIANT SELFTEST FAIL' -ForegroundColor Red
    exit 1
}
$DllPath = (Resolve-Path -LiteralPath $DllPath).Path
$dllSha = (Get-FileHash -LiteralPath $DllPath -Algorithm SHA256).Hash.ToLower()
Write-Info ("DLL = " + $DllPath + "  size=" + (Get-Item -LiteralPath $DllPath).Length + "  sha256=" + $dllSha)

# ---------------------------------------------------------------------------
# 3) Work dir + compile pure-JDK selftest sources
# ---------------------------------------------------------------------------
$work = Join-Path $env:TEMP 'starsword_jvmti_me_b'
if ($work -notmatch '^[\x20-\x7E]+$') { $work = 'C:\starsword_jvmti_me_b' }
if (Test-Path -LiteralPath $work) { Remove-Item -LiteralPath $work -Recurse -Force }
$classesDir = Join-Path $work 'classes'
$logsDir = Join-Path $work 'logs'
$invDir = Join-Path $work 'invariants'
New-Item -ItemType Directory -Force -Path $classesDir, $logsDir, $invDir | Out-Null
Write-Info ("work = " + $work)

$srcs = @(Get-ChildItem -LiteralPath (Join-Path $selftestDir 'src') -Recurse -Filter '*.java' -File |
    ForEach-Object { $_.FullName })
& $javac -encoding UTF-8 -d $classesDir @srcs
if ($LASTEXITCODE -ne 0) { Add-Failure "javac failed (exit=$LASTEXITCODE)" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI INVARIANT SELFTEST FAIL' -ForegroundColor Red; exit 1 }
foreach ($cls in @('starsword\selftest\inv\A.class', 'starsword\selftest\inv\B.class',
                   'starsword\selftest\inv\Holder.class',
                   'starsword\selftest\inv\InvariantTargetMain.class')) {
    if (-not (Test-Path -LiteralPath (Join-Path $classesDir $cls))) {
        Add-Failure ("compiled selftest class missing: " + $cls)
    }
}
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI INVARIANT SELFTEST FAIL' -ForegroundColor Red; exit 1 }

# ---------------------------------------------------------------------------
# 4) Invariants files (runner-declared data; ASCII, TSV, 4-5 columns)
#    name <TAB> probe <TAB> matcher <TAB> expected [<TAB> flags]
# ---------------------------------------------------------------------------
$invOkLines = @(
    "marker.class`tgetstaticfield class=starsword.selftest.inv.Holder member=marker desc=Ljava/lang/Object; save=marker`tequals`tobject:starsword.selftest.inv.A",
    "marker.identity`tcallstatic class=java.lang.System member=identityHashCode desc=(Ljava/lang/Object;)I a0=ref:marker`tregex`t^int:[0-9]+$`t",
    "map.object`tgetstaticfield class=starsword.selftest.inv.Holder member=map desc=Ljava/util/HashMap; save=map`tpresent`t",
    "map.size`tcallinstance name=ref:map member=size desc=()I`tequals`t2",
    "counter`tgetstaticfield class=starsword.selftest.inv.Holder member=counter desc=I`tequals`t7"
)
$invErrorLines = @(
    "counter`tgetstaticfield class=starsword.selftest.inv.Holder member=counter desc=I`tequals`t7",
    "missing.member`tgetstaticfield class=starsword.selftest.inv.Holder member=doesNotExistMember desc=Ljava/lang/Object;`tpresent`t",
    "map.object`tgetstaticfield class=starsword.selftest.inv.Holder member=map desc=Ljava/util/HashMap; save=map`tpresent`t",
    "map.size`tcallinstance name=ref:map member=size desc=()I`tequals`t2"
)
$invBadFormatLines = @(
    "this is not a valid invariant line",
    "only`tthree`tcolumns"
)
$invOkFile = Join-Path $invDir 'ok.tsv'
$invDriftFile = Join-Path $invDir 'drift.tsv'
$invErrorFile = Join-Path $invDir 'error.tsv'
$invBadFormatFile = Join-Path $invDir 'badformat.tsv'
$invMissingFile = Join-Path $invDir 'does-not-exist.tsv'
$enc = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($invOkFile, (($invOkLines -join "`n") + "`n"), $enc)
[System.IO.File]::WriteAllText($invDriftFile, (($invOkLines -join "`n") + "`n"), $enc)
[System.IO.File]::WriteAllText($invErrorFile, (($invErrorLines -join "`n") + "`n"), $enc)
[System.IO.File]::WriteAllText($invBadFormatFile, (($invBadFormatLines -join "`n") + "`n"), $enc)
Check (Test-Path -LiteralPath $invOkFile) 'invariants ok.tsv written (5 declared invariants)'
Check ((Read-Lines $invOkFile).Count -eq 5) 'ok.tsv has 5 lines'
Check (Test-Path -LiteralPath $invErrorFile) 'invariants error.tsv written (one bad member probe)'
Check (Test-Path -LiteralPath $invBadFormatFile) 'invariants badformat.tsv written (garbage lines)'

$stateSeconds = $ReactionSeconds + 20

# ---------------------------------------------------------------------------
# 5) One end-to-end case
# ---------------------------------------------------------------------------
function Invoke-InvariantCase {
    param(
        [string]$CaseName,
        [string]$InvFile = '',
        [int]$IntervalMs = 0,
        [ValidateSet('none', 'mutate-restore')]
        [string]$TamperMode = 'none',
        [ValidateSet('', 'ok', 'error')]
        [string]$Mode = 'ok',
        [string]$ExpectDisabledReason = ''
    )

    $caseDir = Join-Path $work ("case-" + $CaseName)
    New-Item -ItemType Directory -Force -Path $caseDir | Out-Null
    $log = Join-Path $caseDir 'agent.log'
    $outLog = Join-Path $caseDir 'target.out.log'
    $errLog = Join-Path $caseDir 'target.err.log'
    $loadMarker = Join-Path $caseDir 'go.load'
    $mutateMarker = Join-Path $caseDir 'go.mutate'
    $restoreMarker = Join-Path $caseDir 'go.restore'
    $attachOut = Join-Path $caseDir 'attach.out.log'
    $attachErr = Join-Path $caseDir 'attach.err.log'

    $options = "log=$log,loglevel=debug,sampleprefixes=starsword.selftest.,maxPerClass=5,maxTotal=5000"
    if ($InvFile) { $options += ",invariants=$InvFile" }
    if ($IntervalMs -gt 0) { $options += ",invariantms=$IntervalMs" }
    $expectedEntries = 0
    if ($InvFile -and (Test-Path -LiteralPath $InvFile)) {
        $expectedEntries = @(Read-Lines $InvFile | Where-Object { $_.Trim() -ne '' -and -not $_.Trim().StartsWith('#') }).Count
    }

    $target = $null
    $targetPid = 0
    try {
        Write-Info ("[" + $CaseName + "] starting target JVM (injection=" + $Injection + ")")
        $targetArgs = @($loadMarker, "$WaitSeconds", "$stateSeconds", $mutateMarker, $restoreMarker)
        if ($Injection -eq 'startup') {
            $bat = Join-Path $caseDir 'target.bat'
            $batText = "@echo off`r`n" +
                '"' + $java + '" -agentpath:"' + $DllPath + '=' + $options + '"' +
                ' -cp "' + $classesDir + '"' +
                ' starsword.selftest.inv.InvariantTargetMain "' + $loadMarker + '" ' +
                $WaitSeconds + ' ' + $stateSeconds + ' "' + $mutateMarker + '" "' + $restoreMarker + '"' +
                ' > "' + $outLog + '" 2>&1' + "`r`n"
            [System.IO.File]::WriteAllText($bat, $batText, (New-Object System.Text.ASCIIEncoding))
            $target = Start-Process -FilePath $cmdExe -ArgumentList @('/c', ('"' + $bat + '"')) `
                -WindowStyle Hidden -PassThru
        } else {
            $target = Start-Process -FilePath $java `
                -ArgumentList (@('-cp', $classesDir, 'starsword.selftest.inv.InvariantTargetMain') + $targetArgs) `
                -RedirectStandardOutput $outLog -RedirectStandardError $errLog `
                -WindowStyle Hidden -PassThru
        }

        # wait READY
        $ready = $false
        $deadline = (Get-Date).AddSeconds($WaitSeconds)
        while ((Get-Date) -lt $deadline) {
            if ($Injection -eq 'attach' -and $target.HasExited) { break }
            if ((Read-Text $outLog) -match 'READY') { $ready = $true; break }
            Start-Sleep -Milliseconds 100
        }
        if (-not $ready) {
            Add-Failure ("[" + $CaseName + "] target JVM did not print READY")
            if (Test-Path -LiteralPath $errLog) { Write-Host (Read-Text $errLog) -ForegroundColor Yellow }
            return
        }
        $pidMatch = [regex]::Match((Read-Text $outLog), 'PID=(\d+)')
        if ($pidMatch.Success) { $targetPid = [int]$pidMatch.Groups[1].Value }
        if ($targetPid -le 0) { $targetPid = $target.Id }
        Write-Ok ("[" + $CaseName + "] target JVM READY (pid=" + $targetPid + ")")

        if ($Injection -eq 'attach') {
            Write-Info ("[" + $CaseName + "] attaching native agent (options=" + $options + ")")
            $attach = Start-Process -FilePath $java `
                -ArgumentList @('-cp', $classesDir, 'starsword.selftest.AttachMain',
                                "$targetPid", $DllPath, $options) `
                -RedirectStandardOutput $attachOut -RedirectStandardError $attachErr `
                -WindowStyle Hidden -PassThru -Wait
            $attachText = Read-Text $attachOut
            if ($attach.ExitCode -ne 0 -or $attachText -notmatch 'ATTACH OK') {
                Add-Failure ("[" + $CaseName + "] attach failed (exit=" + $attach.ExitCode + ")")
                if (Test-Path -LiteralPath $attachErr) { Write-Host (Read-Text $attachErr) -ForegroundColor Yellow }
                return
            }
            Write-Ok ("[" + $CaseName + "] external AttachMain attach OK")
        } else {
            $agentReady = Wait-RegexInFile $log 'event=agent\.ready' $WaitSeconds
            Check ([bool]$agentReady) ("[" + $CaseName + "] native agent loaded at startup (-agentpath) and logged agent.ready")
            $startupLine = @(Read-Lines $log | Where-Object { $_ -match 'event=agent\.start .*mode=onload' })
            Check ($startupLine.Count -ge 1) ("[" + $CaseName + "] native agent log shows mode=onload (startup injection)")
        }

        if ($ExpectDisabledReason) {
            $disabledLine = Wait-RegexInFile $log ('event=invariant\.disabled .*reason=' + [regex]::Escape($ExpectDisabledReason)) $WaitSeconds
            Check ([bool]$disabledLine) ("[" + $CaseName + "] invariant.disabled reason=" + $ExpectDisabledReason)
            if ($disabledLine) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $disabledLine)) }
            [System.IO.File]::WriteAllText($loadMarker, 'go')
            $baseline = Wait-RegexInFile $outLog '^BASELINE ' $WaitSeconds
            Check ([bool]$baseline) ("[" + $CaseName + "] target printed BASELINE")
            Start-Sleep -Seconds 2
            $all = @(Read-Lines $log)
            Check ((Count-Regex $all 'event=invariant\.tick') -eq 0) ("[" + $CaseName + "] no invariant.tick (detection thread not started)")
            Check (Test-PidAlive $targetPid) ("[" + $CaseName + "] target JVM alive (disabled path does not crash)")
            return
        }

        # configured path: thread must start, target class must be observed as ok
        $startLine = Wait-RegexInFile $log 'event=invariant\.start ' $WaitSeconds
        Check ([bool]$startLine) ("[" + $CaseName + "] invariant.start")
        if ($startLine) {
            [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $startLine))
            $entryMatch = [regex]::Match($startLine, 'entries=(\d+)')
            Check ($entryMatch.Success -and ([int]$entryMatch.Groups[1].Value -eq $expectedEntries)) ("[" + $CaseName + "] invariant.start entries=" + $expectedEntries + " (all declared rows loaded)")
        } else {
            Add-Failure ("[" + $CaseName + "] invariant.start entries=" + $expectedEntries)
        }
        $checkCount = $expectedEntries

        [System.IO.File]::WriteAllText($loadMarker, 'go')
        $baseline = Wait-RegexInFile $outLog '^BASELINE ' $WaitSeconds
        Check ([bool]$baseline) ("[" + $CaseName + "] target printed BASELINE")
        if ($baseline) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $baseline)) }

        $healthyPattern = 'event=invariant\.tick .*checks=' + $checkCount + ' ok=' + $checkCount + ' drift=0'
        if ($Mode -eq 'error') {
            $healthyPattern = 'event=invariant\.tick .*checks=' + $checkCount + ' ok=' + ($checkCount - 1) + ' .*error=1'
        }
        $healthyTick = Wait-RegexInFile $log $healthyPattern $ReactionSeconds
        Check ([bool]$healthyTick) ("[" + $CaseName + "] first healthy invariant.tick (" + $healthyPattern + ")")
        if ($healthyTick) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $healthyTick)) }
        $healthCounters = Wait-RegexInFile $log 'event=invariant\.tick .*hookCallbacks=\d+ patchApplies=\d+ watchdogTicks=\d+' 5
        Check ([bool]$healthCounters) ("[" + $CaseName + "] invariant.tick carries health counters (hookCallbacks/patchApplies/watchdogTicks)")

        if ($Mode -eq 'error') {
            $errLine = Wait-RegexInFile $log 'event=invariant\.error .*name=missing\.member reason=notFound' $ReactionSeconds
            Check ([bool]$errLine) ("[" + $CaseName + "] invariant.error reason=notFound for the bad member probe")
            if ($errLine) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $errLine)) }
            $errTick = Wait-RegexInFile $log 'event=invariant\.tick .*ok=3 .*error=1' $ReactionSeconds
            Check ([bool]$errTick) ("[" + $CaseName + "] tick reports error=1 while other rows stay ok=3")
            $driftCount = Count-Regex @(Read-Lines $log) 'event=invariant\.drift'
            Check ($driftCount -eq 0) ("[" + $CaseName + "] no invariant.drift (probe errors are not drift)")
            Check (Test-PidAlive $targetPid) ("[" + $CaseName + "] target JVM alive after probe error (no crash)")
            return
        }

        if ($TamperMode -eq 'mutate-restore') {
            $logSkip = @(Read-Lines $log).Count
            $outSkip = @(Read-Lines $outLog).Count
            [System.IO.File]::WriteAllText($mutateMarker, 'go')
            $mutated = Wait-RegexInFile $outLog '^MUTATED ' $ReactionSeconds
            Check ([bool]$mutated) ("[" + $CaseName + "] target mutated marker/map/counter")
            if ($mutated) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $mutated)) }

            $driftMarker = Wait-RegexInFile $log 'event=invariant\.drift .*name=marker\.class expected=object:starsword\.selftest\.inv\.A actual=object:starsword\.selftest\.inv\.B' $ReactionSeconds
            Check ([bool]$driftMarker) ("[" + $CaseName + "] invariant.drift marker.class A -> B (actual/expected captured)")
            if ($driftMarker) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $driftMarker)) }
            $driftMap = Wait-RegexInFile $log 'event=invariant\.drift .*name=map\.size .*actual=int:3' $ReactionSeconds
            Check ([bool]$driftMap) ("[" + $CaseName + "] invariant.drift map.size -> int:3")
            if ($driftMap) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $driftMap)) }
            $driftCounter = Wait-RegexInFile $log 'event=invariant\.drift .*name=counter .*actual=int:0' $ReactionSeconds
            Check ([bool]$driftCounter) ("[" + $CaseName + "] invariant.drift counter -> int:0")
            if ($driftCounter) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $driftCounter)) }
            $postMutate = @(Read-Lines $log | Select-Object -Skip $logSkip)
            Check ((Count-Regex $postMutate 'event=invariant\.drift') -ge 3) ("[" + $CaseName + "] >=3 drift transitions after mutation")
            Check ($mutated -match 'MUTATED marker=starsword\.selftest\.inv\.B mapSize=3 counter=0') ("[" + $CaseName + "] target runtime state really mutated (MUTATED line B/3/0)")
            $mutatedState = $null
            $deadline = (Get-Date).AddSeconds(5)
            while ((Get-Date) -lt $deadline) {
                $candidate = Get-LastLineLike (Read-Text $outLog) 'STATE '
                if ($candidate -match 'STATE marker=starsword\.selftest\.inv\.B mapSize=3 counter=0') {
                    $mutatedState = $candidate
                    break
                }
                Start-Sleep -Milliseconds 100
            }
            Check ([bool]$mutatedState) ("[" + $CaseName + "] target STATE reflects mutated state (B/3/0)")

            [System.IO.File]::WriteAllText($restoreMarker, 'go')
            $restored = Wait-RegexInFile $outLog '^RESTORED ' $ReactionSeconds
            Check ([bool]$restored) ("[" + $CaseName + "] target restored the baseline state")
            if ($restored) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $restored)) }
            $recMarker = Wait-RegexInFile $log 'event=invariant\.recovered .*name=marker\.class' $ReactionSeconds
            Check ([bool]$recMarker) ("[" + $CaseName + "] invariant.recovered marker.class")
            if ($recMarker) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $recMarker)) }
            $recMap = Wait-RegexInFile $log 'event=invariant\.recovered .*name=map\.size' $ReactionSeconds
            Check ([bool]$recMap) ("[" + $CaseName + "] invariant.recovered map.size")
            $recCounter = Wait-RegexInFile $log 'event=invariant\.recovered .*name=counter' $ReactionSeconds
            Check ([bool]$recCounter) ("[" + $CaseName + "] invariant.recovered counter")
            $postRestore = @(Read-Lines $log | Select-Object -Skip $logSkip)
            Check ((Count-Regex $postRestore 'event=invariant\.recovered') -ge 3) ("[" + $CaseName + "] >=3 recovered transitions after revert")
            Check ([bool](Wait-RegexInFile $log 'event=invariant\.tick .*checks=5 ok=5 drift=0' $ReactionSeconds)) ("[" + $CaseName + "] tick back to ok=5 drift=0 after revert")
            $restoredState = $null
            $deadline = (Get-Date).AddSeconds(5)
            while ((Get-Date) -lt $deadline) {
                $candidate = Get-LastLineLike (Read-Text $outLog) 'STATE '
                if ($candidate -match 'STATE marker=starsword\.selftest\.inv\.A mapSize=2 counter=7') {
                    $restoredState = $candidate
                    break
                }
                Start-Sleep -Milliseconds 100
            }
            Check ([bool]$restoredState) ("[" + $CaseName + "] target runtime state back to baseline (STATE A/2/7)")
        } else {
            $driftCount = Count-Regex @(Read-Lines $log) 'event=invariant\.drift'
            Check ($driftCount -eq 0) ("[" + $CaseName + "] no invariant.drift (all invariants stay ok)")
            $recoveredCount = Count-Regex @(Read-Lines $log) 'event=invariant\.recovered'
            Check ($recoveredCount -eq 0) ("[" + $CaseName + "] no invariant.recovered (never drifted)")
        }

        Start-Sleep -Milliseconds 1200
        $stateCount = @((Read-Text $outLog) -split "`r?`n" | Where-Object { $_ -like 'STATE *' }).Count
        Check ($stateCount -ge 5) ("[" + $CaseName + "] target printed repeated STATE lines (count=" + $stateCount + ")")
        Check (Test-PidAlive $targetPid) ("[" + $CaseName + "] target JVM alive at the end of the case")
        foreach ($ln in @(Read-Lines $log)) {
            if ($ln -match 'event=(agent\.ready|invariant\.(start|tick|drift|recovered|error|disabled|done))') {
                [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $ln))
            }
        }
    } catch {
        Add-Failure ("[" + $CaseName + "] unexpected error: " + $_.Exception.Message)
    } finally {
        if ($targetPid -gt 0) {
            try { Stop-Process -Id $targetPid -Force -ErrorAction SilentlyContinue } catch { }
        }
        if ($target -and -not $target.HasExited) {
            try { Stop-Process -Id $target.Id -Force -ErrorAction SilentlyContinue } catch { }
        }
    }
}

# ---------------------------------------------------------------------------
# 6) Cases
# ---------------------------------------------------------------------------

# 6.1 all invariants match (full data-driven path: probe/ref/matcher/regex/tick counters)
Invoke-InvariantCase -CaseName 'ok' -InvFile $invOkFile -IntervalMs 500 -Mode 'ok' -TamperMode 'none'

# 6.2 runtime structural tampering -> drift, revert -> recovered
Invoke-InvariantCase -CaseName 'drift' -InvFile $invDriftFile -IntervalMs 500 -Mode 'ok' -TamperMode 'mutate-restore'

# 6.3 one bad probe (missing member) -> invariant.error, other rows keep checking, no crash
Invoke-InvariantCase -CaseName 'error' -InvFile $invErrorFile -IntervalMs 500 -Mode 'error' -TamperMode 'none'

# 6.4 no invariants option -> disabled reason=noFile, no detection thread
Invoke-InvariantCase -CaseName 'off' -InvFile '' -IntervalMs 0 -Mode 'ok' -ExpectDisabledReason 'noFile'

# 6.5 garbage invariants file -> disabled reason=badFile, no crash
Invoke-InvariantCase -CaseName 'badfile-format' -InvFile $invBadFormatFile -IntervalMs 500 -Mode 'ok' -ExpectDisabledReason 'badFile'

# 6.6 nonexistent invariants file -> disabled reason=badFile
Invoke-InvariantCase -CaseName 'badfile-missing' -InvFile $invMissingFile -IntervalMs 500 -Mode 'ok' -ExpectDisabledReason 'badFile'

# ---------------------------------------------------------------------------
# 7) Summary
# ---------------------------------------------------------------------------
Write-Host ''
Write-Host '=== M-E-b key log lines ===' -ForegroundColor Cyan
foreach ($ln in $script:KeyLines) { Write-Host $ln }
Write-Host ''
Write-Info ("injection = " + $Injection)
Write-Info ("work = " + $work)
if (-not $Keep -and $script:Failures.Count -eq 0) {
    Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
}

if ($script:Failures.Count -eq 0) {
    Write-Host ("M-E-b end-to-end passed: " + $script:CheckCount + " checks, 0 failures") -ForegroundColor Green
    Write-Host ("SS_JYMTI INVARIANT SELFTEST OK (" + $script:CheckCount + " checks)")
    exit 0
} else {
    Write-Host ("M-E-b end-to-end failed: " + $script:CheckCount + " checks, " + $script:Failures.Count + " failures") -ForegroundColor Red
    foreach ($f in $script:Failures) { Write-Host ("  - " + $f) -ForegroundColor Red }
    Write-Host ("temp dir (kept for troubleshooting): " + $work)
    Write-Host 'SS_JYMTI INVARIANT SELFTEST FAIL'
    exit 1
}
