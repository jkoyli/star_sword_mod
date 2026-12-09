<#
.SYNOPSIS
  starsword_jvmti M5 (watchdog anti-overwrite) end-to-end selftest.

.DESCRIPTION
  Reuses the generic synthetic fixture from native/selftest (build/patchdir, build/inputs.jar,
  build/before.txt, build/after.txt) to verify that the M5 watchdog keeps a patched class
  patched even when an external java agent tries to overwrite it back to the original bytes.

  Two cases:
    1) watchdog enabled (watchdog=<ms>):
       attach the native agent to WatchdogTargetMain; target then loads starsword.selftest.Guard
       (ClassFileLoadHook patch path -> RESULT = AFTER). A second external process loads
       TamperAgent.jar into the target; TamperAgent registers a retransformable
       ClassFileTransformer that replaces the currently-patched bytes with the original
       on-disk bytes, then retransforms the class (one-shot).
       Assertions: agent log has watchdog.start, patch.apply, and (after the tamper) at least
       one patch.reapply; target stays alive; the LAST "STATE GUARD ..." line is still AFTER
       (i.e. the overwrite did not stick).
    2) watchdog disabled (default / regression):
       same attach but without watchdog=; assert watchdog.disabled is logged, target does not
       crash, patch.apply still happens, and record the final STATE as comparison evidence.

  Fixture contract (from make-fixture.ps1):
    BEFORE: GUARD allow=false limit=1 untouched=5
    AFTER:  GUARD allow=true  limit=42 untouched=5

  This script NEVER rebuilds the native DLL (the Lead builds it); it only builds the java
  selftest classes and the small TamperAgent jar. Temporary output goes to
  %TEMP%\starsword_jvmti_m5 and is removed on success unless -Keep is given.

.PARAMETER JdkHome
  JDK17 home. Default order: this parameter > $env:JDK_HOME > pinned path > $env:JAVA_HOME.

.PARAMETER DllPath
  starsword_jvmti.dll path; default = native toolchain output.

.PARAMETER Keep
  Keep the temporary directory (classes/logs/console output) for troubleshooting.

.PARAMETER WaitSeconds
  Max seconds for each target/attach wait phase. Default 35.

.PARAMETER TamperWaitSeconds
  Max seconds to wait for the watchdog to react after the tamper. Default 12.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-watchdog-selftest.ps1 -Keep
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$DllPath = "",
    [switch]$Keep,
    [int]$WaitSeconds = 35,
    [int]$TamperWaitSeconds = 12
)

$ErrorActionPreference = 'Stop'
$script:Failures = New-Object System.Collections.ArrayList
$script:KeyLines = New-Object System.Collections.ArrayList
$script:CheckCount = 0

function Write-Info([string]$msg) { Write-Host ("[m5] " + $msg) }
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

function Find-Line([string[]]$lines, [string]$pattern) {
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match $pattern) { return $i }
    }
    return -1
}

function Find-All([string[]]$lines, [string]$pattern) {
    $r = @()
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match $pattern) { $r += $i }
    }
    return $r
}

function Assert-Line([string[]]$lines, [string]$pattern, [string]$label) {
    $idx = Find-Line $lines $pattern
    if ($idx -lt 0) {
        Add-Failure ($label + " (log has no match: " + $pattern + ")")
        return -1
    }
    Write-Ok $label
    [void]$script:KeyLines.Add($lines[$idx])
    return $idx
}

function Wait-RegexInFile([string]$path, [string]$pattern, [int]$seconds) {
    $deadline = (Get-Date).AddSeconds($seconds)
    while ((Get-Date) -lt $deadline) {
        foreach ($ln in (Read-Lines $path)) {
            if ($ln -match $pattern) { return $true }
        }
        Start-Sleep -Milliseconds 100
    }
    return $false
}

# Returns the first new line (from index >= Skip) matching Pattern, or $null.
function Wait-NewRegex([string]$path, [int]$skip, [string]$pattern, [int]$seconds) {
    $deadline = (Get-Date).AddSeconds($seconds)
    while ((Get-Date) -lt $deadline) {
        $lines = @(Read-Lines $path)
        if ($lines.Count -gt $skip) {
            for ($i = $skip; $i -lt $lines.Count; $i++) {
                if ($lines[$i] -match $pattern) { return $lines[$i] }
            }
        }
        Start-Sleep -Milliseconds 100
    }
    return $null
}

$selftestDir = $PSScriptRoot
$agentRoot = Split-Path -Parent $selftestDir
$repoRoot = Split-Path -Parent (Split-Path -Parent $agentRoot)
$fixtureDir = Join-Path $repoRoot 'native\selftest'
$fixtureBuild = Join-Path $fixtureDir 'build'
$fixturePatchDir = Join-Path $fixtureBuild 'patchdir'
$fixtureInputsJar = Join-Path $fixtureBuild 'inputs.jar'
$toolchainDll = 'C:\Users\luoxi\AppData\Local\native-toolchain\out\starsword_jvmti\starsword_jvmti.dll'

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
$jarExe = if ($jdk) { Join-Path $jdk 'bin\jar.exe' } else { '' }
if (-not (Test-Path -LiteralPath $javac)) { Add-Failure "javac not found: $javac" }
if (-not (Test-Path -LiteralPath $jarExe)) { Add-Failure "jar not found: $jarExe" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI WATCHDOG SELFTEST FAIL' -ForegroundColor Red; exit 1 }
Write-Info ("JDK17 = " + $jdk)

# ---------------------------------------------------------------------------
# 2) DLL (built by the Lead; this script never rebuilds it)
# ---------------------------------------------------------------------------
if (-not $DllPath) { $DllPath = $toolchainDll }
if (-not (Test-Path -LiteralPath $DllPath)) {
    Add-Failure ("DLL not found: " + $DllPath + " (the Lead must build it; this script never rebuilds the native DLL)")
    Write-Host 'SS_JYMTI WATCHDOG SELFTEST FAIL' -ForegroundColor Red
    exit 1
}
$DllPath = (Resolve-Path -LiteralPath $DllPath).Path
$dllSha = (Get-FileHash -LiteralPath $DllPath -Algorithm SHA256).Hash.ToLower()
Write-Info ("DLL = " + $DllPath + "  size=" + (Get-Item -LiteralPath $DllPath).Length + "  sha256=" + $dllSha)

# ---------------------------------------------------------------------------
# 3) Fixture (native/selftest; read-only, generated on demand)
# ---------------------------------------------------------------------------
$manifestPath = Join-Path $fixturePatchDir 'manifest.tsv'
if (-not (Test-Path -LiteralPath $manifestPath)) {
    $makeFixture = Join-Path $fixtureDir 'make-fixture.ps1'
    if (-not (Test-Path -LiteralPath $makeFixture)) {
        Add-Failure "missing fixture generator: $makeFixture"
    } else {
        Write-Info "fixture missing, calling make-fixture.ps1 ..."
        $psExe = (Get-Command powershell.exe -ErrorAction SilentlyContinue).Source
        if (-not $psExe) { $psExe = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe' }
        & $psExe -NoProfile -ExecutionPolicy Bypass -File $makeFixture 2>&1 |
            ForEach-Object { Write-Host ("    " + $_) }
        if ($LASTEXITCODE -ne 0) { Add-Failure "make-fixture.ps1 failed (exit=$LASTEXITCODE)" }
    }
}
foreach ($p in @($manifestPath, $fixtureInputsJar,
                 (Join-Path $fixtureBuild 'before.txt'), (Join-Path $fixtureBuild 'after.txt'),
                 (Join-Path $fixtureBuild 'classes\starsword\selftest\Guard.class'))) {
    if (-not (Test-Path -LiteralPath $p)) { Add-Failure "fixture artifact missing: $p" }
}
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI WATCHDOG SELFTEST FAIL' -ForegroundColor Red; exit 1 }

$before = (Read-Text (Join-Path $fixtureBuild 'before.txt')).Trim()
$after = (Read-Text (Join-Path $fixtureBuild 'after.txt')).Trim()
Write-Info ("fixture BEFORE = " + $before)
Write-Info ("fixture AFTER  = " + $after)
Check (($before -eq 'GUARD allow=false limit=1 untouched=5') -and
       ($after -eq 'GUARD allow=true limit=42 untouched=5')) 'fixture before/after flip expectation (false -> true)'
Check ($before -match 'allow=false' -and $after -match 'allow=true') 'fixture BEFORE/AFTER are the expected AFTER value source'
$expectedResult = 'RESULT ' + $after
$expectedState = 'STATE ' + $after
$guardOrigClass = (Resolve-Path -LiteralPath (Join-Path $fixtureBuild 'classes\starsword\selftest\Guard.class')).Path
$guardDot = 'starsword.selftest.Guard'
Write-Info ("tamper original class = " + $guardOrigClass)

# manifest.tsv: 4 TAB columns, no header
$manifestLines = @(Read-Lines $manifestPath | Where-Object { $_ -and -not $_.StartsWith('#') })
Check ($manifestLines.Count -ge 1) ("manifest.tsv has " + $manifestLines.Count + " entries")
$mFields = $manifestLines[0] -split "`t"
Check ($mFields.Count -eq 4) 'manifest first row has 4 columns'
Check ($mFields[0] -eq $guardDot) 'manifest target is starsword.selftest.Guard'

# ---------------------------------------------------------------------------
# 4) Work dir + compile selftest java + build TamperAgent jar
# ---------------------------------------------------------------------------
$work = Join-Path $env:TEMP 'starsword_jvmti_m5'
if ($work -notmatch '^[\x20-\x7E]+$') { $work = 'C:\starsword_jvmti_m5' }
if (Test-Path -LiteralPath $work) { Remove-Item -LiteralPath $work -Recurse -Force }
$classesDir = Join-Path $work 'classes'
$logsDir = Join-Path $work 'logs'
New-Item -ItemType Directory -Force -Path $classesDir, $logsDir | Out-Null
Write-Info ("work = " + $work)

$srcs = @(Get-ChildItem -LiteralPath (Join-Path $selftestDir 'src') -Recurse -Filter '*.java' -File |
    ForEach-Object { $_.FullName })
& $javac -encoding UTF-8 -d $classesDir @srcs
if ($LASTEXITCODE -ne 0) { Add-Failure "javac failed (exit=$LASTEXITCODE)" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI WATCHDOG SELFTEST FAIL' -ForegroundColor Red; exit 1 }

# Agent jar: only TamperAgent classes + MANIFEST (Agent-Class + Can-Retransform-Classes).
$agentStage = Join-Path $work 'agent-stage'
$agentStageClasses = Join-Path $agentStage 'starsword\selftest'
New-Item -ItemType Directory -Force -Path $agentStageClasses | Out-Null
$tamperClassDir = Join-Path $classesDir 'starsword\selftest'
$tamperClassFiles = @(Get-ChildItem -LiteralPath $tamperClassDir -Filter 'TamperAgent*.class' -File -ErrorAction SilentlyContinue)
if ($tamperClassFiles.Count -eq 0) { Add-Failure "compiled TamperAgent classes not found in $tamperClassDir" }
foreach ($cf in $tamperClassFiles) {
    Copy-Item -LiteralPath $cf.FullName -Destination $agentStageClasses -Force
}
$manifestFile = Join-Path $work 'tamper-manifest.mf'
$manifestText = "Manifest-Version: 1.0`r`nAgent-Class: starsword.selftest.TamperAgent`r`nCan-Retransform-Classes: true`r`n`r`n"
[System.IO.File]::WriteAllText($manifestFile, $manifestText, (New-Object System.Text.ASCIIEncoding))
$agentJar = Join-Path $work 'tamper-agent.jar'
& $jarExe --create --file $agentJar --manifest $manifestFile -C $agentStage .
if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $agentJar)) {
    Add-Failure "failed to build TamperAgent jar ($agentJar)"
}
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI WATCHDOG SELFTEST FAIL' -ForegroundColor Red; exit 1 }
Write-Info ("tamper agent jar = " + $agentJar + "  size=" + (Get-Item -LiteralPath $agentJar).Length)

# Target lives long enough for: RESULT + tamper + reaction window + settle.
$stateSeconds = $TamperWaitSeconds + 18

# ---------------------------------------------------------------------------
# 5) One end-to-end case
# ---------------------------------------------------------------------------
function Invoke-WatchdogCase {
    param(
        [string]$CaseName,
        [string]$ExtraOptions,
        [bool]$WatchdogEnabled
    )

    $caseDir = Join-Path $work ("case-" + $CaseName)
    New-Item -ItemType Directory -Force -Path $caseDir | Out-Null
    $log = Join-Path $caseDir 'agent.log'
    $outLog = Join-Path $caseDir 'target.out.log'
    $errLog = Join-Path $caseDir 'target.err.log'
    $marker = Join-Path $caseDir 'go.load'
    $attachOut = Join-Path $caseDir 'attach.out.log'
    $attachErr = Join-Path $caseDir 'attach.err.log'
    $tamperOut = Join-Path $caseDir 'tamper.out.log'
    $tamperErr = Join-Path $caseDir 'tamper.err.log'
    $options = "log=$log,loglevel=debug,sampleprefixes=starsword.selftest.,maxPerClass=5,maxTotal=2000,patchdir=$fixturePatchDir" + $ExtraOptions

    $target = $null
    try {
        Write-Info ("[" + $CaseName + "] starting target JVM")
        $target = Start-Process -FilePath $java `
            -ArgumentList @('-cp', "$classesDir;$fixtureInputsJar",
                            'starsword.selftest.WatchdogTargetMain', $marker, "$WaitSeconds", "$stateSeconds") `
            -RedirectStandardOutput $outLog -RedirectStandardError $errLog `
            -WindowStyle Hidden -PassThru

        # wait READY
        $ready = $false
        $deadline = (Get-Date).AddSeconds($WaitSeconds)
        while ((Get-Date) -lt $deadline) {
            if ($target.HasExited) { break }
            if ((Read-Text $outLog) -match 'READY') { $ready = $true; break }
            Start-Sleep -Milliseconds 100
        }
        if (-not $ready) {
            Add-Failure ("[" + $CaseName + "] target JVM did not print READY")
            return
        }
        Write-Ok ("[" + $CaseName + "] target JVM READY (pid=" + $target.Id + ")")

        # external attach: native agent
        Write-Info ("[" + $CaseName + "] attaching native agent (options=" + $options + ")")
        $attach = Start-Process -FilePath $java `
            -ArgumentList @('-cp', $classesDir, 'starsword.selftest.AttachMain',
                            "$($target.Id)", $DllPath, $options) `
            -RedirectStandardOutput $attachOut -RedirectStandardError $attachErr `
            -WindowStyle Hidden -PassThru -Wait
        $attachText = Read-Text $attachOut
        if ($attach.ExitCode -ne 0 -or $attachText -notmatch 'ATTACH OK') {
            Add-Failure ("[" + $CaseName + "] attach failed (exit=" + $attach.ExitCode + ")")
            if (Test-Path -LiteralPath $attachErr) { Write-Host (Read-Text $attachErr) -ForegroundColor Yellow }
            return
        }
        Write-Ok ("[" + $CaseName + "] external AttachMain attach OK")

        # let the target load Guard only after the hook is installed (load-time patch path)
        [System.IO.File]::WriteAllText($marker, 'go')
        $gotResult = Wait-RegexInFile $outLog '^RESULT GUARD' $WaitSeconds
        $targetText = Read-Text $outLog
        Check (-not $target.HasExited) ("[" + $CaseName + "] target JVM still alive after attach (no crash)")
        Check $gotResult ("[" + $CaseName + "] target printed RESULT GUARD")

        $resultLine = ''
        $rl = @($targetText -split "`r?`n" | Where-Object { $_ -like 'RESULT GUARD*' } | Select-Object -Last 1)
        if ($rl.Count -gt 0) { $resultLine = $rl[0] }
        Write-Info ("[" + $CaseName + "] target RESULT: " + $resultLine)
        Check ($resultLine -eq $expectedResult) ("[" + $CaseName + "] first RESULT is the patched AFTER value")

        $allLines = @(Read-Lines $log)
        $preTamperCount = $allLines.Count

        # external attach: tamper java agent (one-shot overwrite back to original bytes)
        $tamperArgs = $guardDot + ';' + $guardOrigClass
        Write-Info ("[" + $CaseName + "] running TamperAttachMain (args=" + $tamperArgs + ")")
        $tamper = Start-Process -FilePath $java `
            -ArgumentList @('-cp', $classesDir, 'starsword.selftest.TamperAttachMain',
                            "$($target.Id)", $agentJar, $tamperArgs) `
            -RedirectStandardOutput $tamperOut -RedirectStandardError $tamperErr `
            -WindowStyle Hidden -PassThru -Wait
        $tamperText = Read-Text $tamperOut
        if ($tamper.ExitCode -ne 0 -or $tamperText -notmatch 'TAMPER OK') {
            Add-Failure ("[" + $CaseName + "] tamper attach failed (exit=" + $tamper.ExitCode + ")")
            if (Test-Path -LiteralPath $tamperErr) { Write-Host (Read-Text $tamperErr) -ForegroundColor Yellow }
            return
        }
        Write-Ok ("[" + $CaseName + "] external TamperAttachMain loadAgent OK")

        # wait for the agent log to grow after the tamper
        $reapplyLine = $null
        $tickAfterTamper = $null
        if ($WatchdogEnabled) {
            $reapplyLine = Wait-NewRegex $log $preTamperCount 'event=patch\.reapply' $TamperWaitSeconds
            if (-not $reapplyLine) {
                # patch.reapply is rate limited (first ~10 then every 100th): if the tamper
                # happened late the INFO line may be suppressed. A post-tamper watchdog tick
                # with retransformed=1 (INFO only when a reapply actually happened) plus a
                # still-AFTER final STATE is equivalent evidence.
                $tickAfterTamper = Wait-NewRegex $log $preTamperCount 'event=watchdog\.tick .*retransformed=1' $TamperWaitSeconds
            }
        } else {
            Start-Sleep -Seconds 3
        }
        # let a few watchdog ticks settle before reading the final STATE
        Start-Sleep -Seconds 2

        $targetText = Read-Text $outLog
        $allLines = @(Read-Lines $log)
        $newLines = @()
        if ($allLines.Count -gt $preTamperCount) {
            $newLines = @($allLines | Select-Object -Skip $preTamperCount)
        }
        $linesAfterTamper = $newLines

        Check (-not $target.HasExited) ("[" + $CaseName + "] target JVM still alive after tamper (no crash)")
        Check (($targetText -match 'TAMPER AGENT replace name=starsword/selftest/Guard') -or
               ($targetText -match 'TAMPER AGENT noop')) ("[" + $CaseName + "] tamper agent ran inside target JVM (transformer callback observed)")
        [void](Assert-Line $allLines 'event=patch\.apply .*name=starsword\.selftest\.Guard' ("[" + $CaseName + "] patch.apply still logged (M2 main path intact)"))

        $lastStateLine = ''
        $sl = @($targetText -split "`r?`n" | Where-Object { $_ -like 'STATE GUARD*' } | Select-Object -Last 1)
        if ($sl.Count -gt 0) { $lastStateLine = $sl[0] }
        $stateCount = @($targetText -split "`r?`n" | Where-Object { $_ -like 'STATE GUARD*' }).Count
        Check ($stateCount -ge 5) ("[" + $CaseName + "] target printed repeated STATE GUARD lines (count=" + $stateCount + ")")
        Write-Info ("[" + $CaseName + "] LAST state: " + $lastStateLine)

        if ($WatchdogEnabled) {
            [void](Assert-Line $allLines 'event=watchdog\.start' ("[" + $CaseName + "] watchdog.start"))
            [void](Assert-Line $allLines 'event=watchdog\.tick' ("[" + $CaseName + "] watchdog.tick"))
            if ($reapplyLine) {
                Write-Ok ("[" + $CaseName + "] patch.reapply after tamper (watchdog replayed cached patch bytes)")
                [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $reapplyLine))
            } elseif ($tickAfterTamper) {
                Write-Ok ("[" + $CaseName + "] post-tamper watchdog re-retransform confirmed via watchdog.tick retransformed=1 (patch.reapply rate-limited)")
                [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $tickAfterTamper))
            } else {
                Add-Failure ("[" + $CaseName + "] no patch.reapply / watchdog re-retransform after tamper within " + $TamperWaitSeconds + "s")
            }
            if ($reapplyLine) {
                $reapplyCount = @(Find-All $linesAfterTamper 'event=patch\.reapply').Count
                Check ($reapplyCount -ge 1) ("[" + $CaseName + "] post-tamper patch.reapply count = " + $reapplyCount)
            }
            Check ($lastStateLine -eq $expectedState) ("[" + $CaseName + "] final STATE is still the patched AFTER value (overwrite did not stick)")
        } else {
            [void](Assert-Line $allLines 'event=watchdog\.disabled' ("[" + $CaseName + "] watchdog.disabled"))
            $disabledLine = $allLines[(Find-Line $allLines 'event=watchdog\.disabled')]
            [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $disabledLine))
            if ($lastStateLine -eq ('STATE ' + $before)) {
                Write-Info ("[" + $CaseName + "] comparison: without watchdog the tamper STICKS (final=" + $lastStateLine + ") -> overwrite-effective evidence")
            } elseif ($lastStateLine -eq $expectedState) {
                Write-Info ("[" + $CaseName + "] comparison: without watchdog the final state is still AFTER (tamper did not stick in this run)")
            } else {
                Write-Info ("[" + $CaseName + "] comparison: final state = " + $lastStateLine)
            }
            Check ($lastStateLine -like 'STATE GUARD*') ("[" + $CaseName + "] final STATE line readable as comparison evidence")
        }

        foreach ($ln in $allLines) {
            if ($ln -match 'event=(agent\.ready|patch\.apply|patch\.reapply|watchdog\.(start|tick|disabled|done)|patch\.reject)') {
                [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $ln))
            }
        }
        if ($linesAfterTamper.Count -gt 0) {
            Write-Info ("[" + $CaseName + "] agent log lines after tamper = " + $linesAfterTamper.Count)
        }
    } finally {
        if ($target -and -not $target.HasExited) {
            try { Stop-Process -Id $target.Id -Force -ErrorAction SilentlyContinue } catch { }
        }
    }
}

# ---------------------------------------------------------------------------
# 6) Case 1: watchdog enabled (watchdog=500)
# ---------------------------------------------------------------------------
Invoke-WatchdogCase -CaseName 'watchdog-on' `
    -ExtraOptions ',watchdog=500' -WatchdogEnabled $true

# ---------------------------------------------------------------------------
# 7) Case 2: watchdog disabled (default regression / comparison)
# ---------------------------------------------------------------------------
Invoke-WatchdogCase -CaseName 'watchdog-off' `
    -ExtraOptions '' -WatchdogEnabled $false

# ---------------------------------------------------------------------------
# 8) Summary
# ---------------------------------------------------------------------------
Write-Host ''
Write-Host '=== M5 key log lines ===' -ForegroundColor Cyan
foreach ($ln in $script:KeyLines) { Write-Host $ln }
Write-Host ''
Write-Info ("work = " + $work)
if (-not $Keep -and $script:Failures.Count -eq 0) {
    Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
}

if ($script:Failures.Count -eq 0) {
    Write-Host ("M5 end-to-end passed: " + $script:CheckCount + " checks, 0 failures") -ForegroundColor Green
    Write-Host 'SS_JYMTI WATCHDOG SELFTEST OK'
    exit 0
} else {
    Write-Host ("M5 end-to-end failed: " + $script:CheckCount + " checks, " + $script:Failures.Count + " failures") -ForegroundColor Red
    foreach ($f in $script:Failures) { Write-Host ("  - " + $f) -ForegroundColor Red }
    Write-Host ("temp dir (kept for troubleshooting): " + $work)
    Write-Host 'SS_JYMTI WATCHDOG SELFTEST FAIL'
    exit 1
}
