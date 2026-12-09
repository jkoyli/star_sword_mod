<#
.SYNOPSIS
  starsword_jvmti M-E (class-byte baseline + periodic integrity check + auto restore) selftest.

.DESCRIPTION
  Reuses the generic synthetic fixture from native/selftest (build/classes/.../Guard.class =
  BEFORE behavior, build/patchdir/classes/starsword.selftest.Guard.class = AFTER behavior) to
  verify the M-E closed loop:

    baselineDir manifest.tsv + <dotName>.class   -> loaded as the agent's baseline
    verify=<ms>                                  -> periodic GetBytecodes fingerprint compare
    tamper java agent (mode=retransform)         -> rewrites Guard from BEFORE to AFTER bytes
    verify.drift                                 -> fingerprint mismatch detected
    restore=1 + RetransformClasses               -> ClassFileLoadHook pushes baseline bytes back
    restore.start / restore.apply / restore.done -> recovery evidence, behavior back to BEFORE

  Cases:
    1) verify-on        : baselineDir + verify=500 restore=1, tamper to AFTER bytes
                          expect verify.capture -> verify.drift -> restore.done -> final BEFORE
    2) drift-no-restore : baselineDir + verify=500 restore=0, tamper to AFTER bytes
                          expect verify.drift but NO restore.*, final behavior stays AFTER
    3) verify-off       : baselineDir + verify=0, tamper to AFTER bytes
                          expect verify.disabled reason=notConfigured, no drift, final AFTER
    4) no-baseline      : verify=500 without baselineDir, tamper to AFTER bytes
                          expect verify.disabled reason=noBaselineEntries, no drift, final AFTER

  Injection modes:
    -Injection startup (default): native agent via -agentpath:<dll>=<options> and the tamper
      agent via -javaagent:<jar>=<args> at JVM startup. No cross-process attach; runs in
      restricted sessions. The DLL, baselineDir, verify thread and hook are exactly the same.
    -Injection attach: external JDK Attach API (AttachMain / TamperAttachMain), same as the
      M5 watchdog selftest. Needs a normal desktop session.

  This script NEVER rebuilds the native DLL (the Lead builds it); it only builds the java
  selftest classes and the small tamper-agent jar. Temporary output goes to
  %TEMP%\starsword_jvmti_me and is removed on success unless -Keep is given.

.PARAMETER JdkHome
  JDK17 home. Default order: this parameter > $env:JDK_HOME > pinned path > $env:JAVA_HOME.

.PARAMETER DllPath
  starsword_jvmti.dll path; default = native toolchain output.

.PARAMETER Keep
  Keep the temporary directory (classes/logs/console output) for troubleshooting.

.PARAMETER WaitSeconds
  Max seconds for each target/attach wait phase. Default 35.

.PARAMETER TamperWaitSeconds
  Max seconds to wait for the tamper result / verify reaction. Default 15.

.PARAMETER Injection
  startup (default) = -agentpath/-javaagent at JVM startup; attach = external JDK Attach API.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-verify-selftest.ps1

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-verify-selftest.ps1 -Injection attach -Keep
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$DllPath = "",
    [switch]$Keep,
    [int]$WaitSeconds = 35,
    [int]$TamperWaitSeconds = 15,
    [ValidateSet('attach', 'startup')]
    [string]$Injection = 'startup'
)

$ErrorActionPreference = 'Stop'
$script:Failures = New-Object System.Collections.ArrayList
$script:KeyLines = New-Object System.Collections.ArrayList
$script:CheckCount = 0

function Write-Info([string]$msg) { Write-Host ("[me] " + $msg) }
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

$selftestDir = $PSScriptRoot
$agentRoot = Split-Path -Parent $selftestDir
$repoRoot = Split-Path -Parent (Split-Path -Parent $agentRoot)
$fixtureDir = Join-Path $repoRoot 'native\selftest'
$fixtureBuild = Join-Path $fixtureDir 'build'
$fixturePatchDir = Join-Path $fixtureBuild 'patchdir'
$fixtureInputsJar = Join-Path $fixtureBuild 'inputs.jar'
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
$jarExe = if ($jdk) { Join-Path $jdk 'bin\jar.exe' } else { '' }
if (-not (Test-Path -LiteralPath $javac)) { Add-Failure "javac not found: $javac" }
if (-not (Test-Path -LiteralPath $jarExe)) { Add-Failure "jar not found: $jarExe" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI VERIFY SELFTEST FAIL' -ForegroundColor Red; exit 1 }
Write-Info ("JDK17 = " + $jdk)
Write-Info ("injection = " + $Injection)

# ---------------------------------------------------------------------------
# 2) DLL (built by the Lead; this script never rebuilds it)
# ---------------------------------------------------------------------------
if (-not $DllPath) { $DllPath = $toolchainDll }
if (-not (Test-Path -LiteralPath $DllPath)) {
    Add-Failure ("DLL not found: " + $DllPath + " (the Lead must build it; this script never rebuilds the native DLL)")
    Write-Host 'SS_JYMTI VERIFY SELFTEST FAIL' -ForegroundColor Red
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
                 (Join-Path $fixtureBuild 'classes\starsword\selftest\Guard.class'),
                 (Join-Path $fixturePatchDir 'classes\starsword.selftest.Guard.class'))) {
    if (-not (Test-Path -LiteralPath $p)) { Add-Failure "fixture artifact missing: $p" }
}
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI VERIFY SELFTEST FAIL' -ForegroundColor Red; exit 1 }

$before = (Read-Text (Join-Path $fixtureBuild 'before.txt')).Trim()
$after = (Read-Text (Join-Path $fixtureBuild 'after.txt')).Trim()
Write-Info ("fixture BEFORE = " + $before)
Write-Info ("fixture AFTER  = " + $after)
Check (($before -eq 'GUARD allow=false limit=1 untouched=5') -and
       ($after -eq 'GUARD allow=true limit=42 untouched=5')) 'fixture before/after flip expectation (false -> true)'
$expectedResult = 'RESULT ' + $before
$beforeState = 'STATE ' + $before
$afterState = 'STATE ' + $after
$guardDot = 'starsword.selftest.Guard'
$guardOrigClass = (Resolve-Path -LiteralPath (Join-Path $fixtureBuild 'classes\starsword\selftest\Guard.class')).Path
$guardTamperedClass = (Resolve-Path -LiteralPath (Join-Path $fixturePatchDir 'classes\starsword.selftest.Guard.class')).Path
$guardOrigSha = (Get-FileHash -LiteralPath $guardOrigClass -Algorithm SHA256).Hash.ToLower()
Write-Info ("baseline class  = " + $guardOrigClass)
Write-Info ("tampered class  = " + $guardTamperedClass)

# ---------------------------------------------------------------------------
# 4) Work dir + compile selftest java + build TamperAgent jar
# ---------------------------------------------------------------------------
$work = Join-Path $env:TEMP 'starsword_jvmti_me'
if ($work -notmatch '^[\x20-\x7E]+$') { $work = 'C:\starsword_jvmti_me' }
if (Test-Path -LiteralPath $work) { Remove-Item -LiteralPath $work -Recurse -Force }
$classesDir = Join-Path $work 'classes'
$logsDir = Join-Path $work 'logs'
$baselineDir = Join-Path $work 'baseline'
New-Item -ItemType Directory -Force -Path $classesDir, $logsDir, $baselineDir | Out-Null
Write-Info ("work = " + $work)

$srcs = @(Get-ChildItem -LiteralPath (Join-Path $selftestDir 'src') -Recurse -Filter '*.java' -File |
    ForEach-Object { $_.FullName })
& $javac -encoding UTF-8 -d $classesDir @srcs
if ($LASTEXITCODE -ne 0) { Add-Failure "javac failed (exit=$LASTEXITCODE)" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI VERIFY SELFTEST FAIL' -ForegroundColor Red; exit 1 }

# Baseline dir: manifest.tsv (2 TAB columns) + <dotName>.class (BEFORE bytes).
# The manifest SHA-256 is the on-disk SHA of the baseline class file (agent re-verifies it).
Copy-Item -LiteralPath $guardOrigClass -Destination (Join-Path $baselineDir ($guardDot + '.class')) -Force
$baselineManifest = Join-Path $baselineDir 'manifest.tsv'
$baselineManifestText = $guardDot + "`t" + $guardOrigSha + "`n"
[System.IO.File]::WriteAllText($baselineManifest, $baselineManifestText, (New-Object System.Text.ASCIIEncoding))
Check (Test-Path -LiteralPath $baselineManifest) 'baselineDir manifest.tsv created'
Check ((Read-Text $baselineManifest) -match [regex]::Escape($guardOrigSha)) 'baseline manifest carries the baseline class SHA-256'
[void]$script:KeyLines.Add(("[baseline] " + $baselineManifest))
[void]$script:KeyLines.Add(("[baseline] " + (Read-Text $baselineManifest).Trim()))

# Agent jar: TamperAgent + MANIFEST (Agent-Class for attach, Premain-Class for startup).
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
$manifestText = "Manifest-Version: 1.0`r`n" +
    "Agent-Class: starsword.selftest.TamperAgent`r`n" +
    "Premain-Class: starsword.selftest.TamperAgent`r`n" +
    "Can-Retransform-Classes: true`r`n" +
    "Can-Redefine-Classes: true`r`n`r`n"
[System.IO.File]::WriteAllText($manifestFile, $manifestText, (New-Object System.Text.ASCIIEncoding))
$agentJar = Join-Path $work 'tamper-agent.jar'
& $jarExe --create --file $agentJar --manifest $manifestFile -C $agentStage .
if ($LASTEXITCODE -ne 0 -or -not (Test-Path -LiteralPath $agentJar)) {
    Add-Failure "failed to build TamperAgent jar ($agentJar)"
}
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI VERIFY SELFTEST FAIL' -ForegroundColor Red; exit 1 }
Write-Info ("tamper agent jar = " + $agentJar + "  size=" + (Get-Item -LiteralPath $agentJar).Length)

$stateSeconds = $TamperWaitSeconds + 8

# ---------------------------------------------------------------------------
# 5) One end-to-end case
#
# TamperMode    retransform (this selftest always uses the retransform overwrite path)
# UseBaseline   true = native agent gets baselinedir=<fixture baseline>; false = no baseline
# VerifyMs      0 = verify thread disabled; >0 = verify interval in ms
# Restore       0 = detect only; 1 = auto restore baseline bytes
# ExpectDrift   true = assert verify.drift after tamper
# ExpectRestore true = assert restore.start/apply/done and final BEFORE behavior
# ---------------------------------------------------------------------------
function Invoke-VerifyCase {
    param(
        [string]$CaseName,
        [int]$VerifyMs,
        [int]$Restore,
        [bool]$UseBaseline,
        [bool]$ExpectDrift,
        [bool]$ExpectRestore,
        [ValidateSet('BEFORE', 'AFTER')]
        [string]$FinalState
    )

    $caseDir = Join-Path $work ("case-" + $CaseName)
    New-Item -ItemType Directory -Force -Path $caseDir | Out-Null
    $log = Join-Path $caseDir 'agent.log'
    $outLog = Join-Path $caseDir 'target.out.log'
    $errLog = Join-Path $caseDir 'target.err.log'
    $marker = Join-Path $caseDir 'go.load'
    $markerTamper = Join-Path $caseDir 'go.tamper'
    $attachOut = Join-Path $caseDir 'attach.out.log'
    $attachErr = Join-Path $caseDir 'attach.err.log'
    $tamperOut = Join-Path $caseDir 'tamper.out.log'
    $tamperErr = Join-Path $caseDir 'tamper.err.log'

    $options = "log=$log,loglevel=debug,sampleprefixes=starsword.selftest.,maxPerClass=5,maxTotal=5000"
    if ($UseBaseline) { $options += ",baselinedir=$baselineDir" }
    if ($VerifyMs -gt 0) { $options += ",verify=$VerifyMs,restore=$Restore" }

    $tamperArgs = "mode=retransform;class=$guardDot;bytes=$guardTamperedClass"

    $target = $null
    $targetPid = 0
    try {
        Write-Info ("[" + $CaseName + "] starting target JVM (injection=" + $Injection + ")")
        if ($Injection -eq 'startup') {
            $tamperStartupArgs = $tamperArgs + ";marker=$markerTamper;markerseconds=$WaitSeconds"
            $bat = Join-Path $caseDir 'target.bat'
            $batText = "@echo off`r`n" +
                '"' + $java + '" -agentpath:"' + $DllPath + '=' + $options + '"' +
                ' -javaagent:"' + $agentJar + '=' + $tamperStartupArgs + '"' +
                ' -cp "' + $classesDir + ';' + $fixtureInputsJar + '"' +
                ' starsword.selftest.WatchdogTargetMain "' + $marker + '" ' + $WaitSeconds + ' ' + $stateSeconds +
                ' > "' + $outLog + '" 2>&1' + "`r`n"
            [System.IO.File]::WriteAllText($bat, $batText, (New-Object System.Text.ASCIIEncoding))
            $target = Start-Process -FilePath $cmdExe -ArgumentList @('/c', ('"' + $bat + '"')) `
                -WindowStyle Hidden -PassThru
        } else {
            $target = Start-Process -FilePath $java `
                -ArgumentList @('-cp', "$classesDir;$fixtureInputsJar",
                                'starsword.selftest.WatchdogTargetMain', $marker, "$WaitSeconds", "$stateSeconds") `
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

        # baseline load / verify thread state (before the target class is even loaded)
        if ($UseBaseline) {
            $baselineLine = Wait-RegexInFile $log ('event=baseline\.load .*name=' + [regex]::Escape($guardDot)) $WaitSeconds
            Check ([bool]$baselineLine) ("[" + $CaseName + "] baseline.load for " + $guardDot)
            if ($baselineLine) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $baselineLine)) }
        }
        if ($VerifyMs -gt 0 -and $UseBaseline) {
            $verifyStart = Wait-RegexInFile $log 'event=verify\.start' $WaitSeconds
            Check ([bool]$verifyStart) ("[" + $CaseName + "] verify.start (periodic integrity thread)")
            if ($verifyStart) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $verifyStart)) }
        }

        # let the target load Guard only after the native hook is installed (load-time path)
        [System.IO.File]::WriteAllText($marker, 'go')
        $gotResult = Wait-RegexInFile $outLog '^RESULT GUARD' $WaitSeconds
        Check (-not ((Test-PidAlive $targetPid) -eq $false)) ("[" + $CaseName + "] target JVM still alive after agent load (no crash)")
        Check ([bool]$gotResult) ("[" + $CaseName + "] target printed RESULT GUARD")
        $resultLine = Get-LastLineLike (Read-Text $outLog) 'RESULT GUARD'
        Write-Info ("[" + $CaseName + "] target RESULT: " + $resultLine)
        Check ($resultLine -eq $expectedResult) ("[" + $CaseName + "] first RESULT is the baseline BEFORE value")

        if ($VerifyMs -gt 0 -and $UseBaseline) {
            # runtime baseline must be captured BEFORE we tamper (deterministic timing)
            $captureLine = Wait-RegexInFile $log ('event=verify\.capture .*name=' + [regex]::Escape($guardDot)) $TamperWaitSeconds
            Check ([bool]$captureLine) ("[" + $CaseName + "] verify.capture (runtime GetBytecodes baseline captured)")
            if ($captureLine) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $captureLine)) }
        } elseif ($UseBaseline) {
            [void](Assert-Line (@(Read-Lines $log)) 'event=verify\.disabled .*reason=notConfigured' ("[" + $CaseName + "] verify.disabled reason=notConfigured (verify=0)"))
        } else {
            [void](Assert-Line (@(Read-Lines $log)) 'event=verify\.disabled .*reason=noBaselineEntries' ("[" + $CaseName + "] verify.disabled reason=noBaselineEntries (no baselineDir)"))
        }

        $allLines = @(Read-Lines $log)
        $preTamperCount = $allLines.Count
        $outSkip = @(Read-Lines $outLog).Count

        # ------------------------------------------------------------------
        # tamper: rewrite Guard from BEFORE bytes to AFTER (patched) bytes
        # ------------------------------------------------------------------
        Write-Info ("[" + $CaseName + "] tampering (mode=retransform, bytes=AFTER)")
        $tamperStart = Get-Date
        if ($Injection -eq 'startup') {
            [System.IO.File]::WriteAllText($markerTamper, 'go')
        } else {
            $tamper = Start-Process -FilePath $java `
                -ArgumentList @('-cp', $classesDir, 'starsword.selftest.TamperAttachMain',
                                "$targetPid", $agentJar, $tamperArgs) `
                -RedirectStandardOutput $tamperOut -RedirectStandardError $tamperErr `
                -WindowStyle Hidden -PassThru -Wait
            if ($tamper.ExitCode -ne 0 -or (Read-Text $tamperOut) -notmatch 'TAMPER OK') {
                Add-Failure ("[" + $CaseName + "] tamper attach failed (exit=" + $tamper.ExitCode + ")")
                if (Test-Path -LiteralPath $tamperErr) { Write-Host (Read-Text $tamperErr) -ForegroundColor Yellow }
                return
            }
            Write-Ok ("[" + $CaseName + "] external TamperAttachMain loadAgent OK")
        }

        $tamperOkPattern = 'TAMPER OK class=' + [regex]::Escape($guardDot) + ' mode=retransform'
        $tamperRan = Wait-RegexInFile $outLog $tamperOkPattern $TamperWaitSeconds
        Check ([bool]$tamperRan) ("[" + $CaseName + "] tamper agent retransform path ran inside the target JVM")
        Check (Test-PidAlive $targetPid) ("[" + $CaseName + "] target JVM still alive after tamper (no crash)")
        $newOutLines = @(Read-Lines $outLog | Select-Object -Skip $outSkip)
        Check (($newOutLines -join "`n") -match 'TAMPER AGENT replace ') ("[" + $CaseName + "] tamper transformer really replaced the class bytes")

        if ($ExpectDrift) {
            $driftLine = Wait-RegexInFile $log ('event=verify\.drift .*name=' + [regex]::Escape($guardDot)) $TamperWaitSeconds
            Check ([bool]$driftLine) ("[" + $CaseName + "] verify.drift (method-bytecode fingerprint mismatch detected)")
            if ($driftLine) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $driftLine)) }
        } else {
            $driftLine = Wait-RegexInFile $log ('event=verify\.drift .*name=' + [regex]::Escape($guardDot)) 3
            Check (-not [bool]$driftLine) ("[" + $CaseName + "] no verify.drift (detection disabled / no baseline)")
        }

        if ($ExpectRestore) {
            $restoreStart = Wait-RegexInFile $log ('event=restore\.start .*name=' + [regex]::Escape($guardDot)) $TamperWaitSeconds
            Check ([bool]$restoreStart) ("[" + $CaseName + "] restore.start")
            if ($restoreStart) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $restoreStart)) }
            $restoreApply = Wait-RegexInFile $log ('event=restore\.apply .*name=' + [regex]::Escape($guardDot)) $TamperWaitSeconds
            Check ([bool]$restoreApply) ("[" + $CaseName + "] restore.apply (hook pushed baseline class bytes back)")
            if ($restoreApply) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $restoreApply)) }
            $restoreDone = Wait-RegexInFile $log ('event=restore\.done .*name=' + [regex]::Escape($guardDot) + ' .*ok=1') $TamperWaitSeconds
            $restoreLatency = [int]((Get-Date) - $tamperStart).TotalMilliseconds
            Check ([bool]$restoreDone) ("[" + $CaseName + "] restore.done ok=1")
            if ($restoreDone) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $restoreDone)) }
            $latencyLimit = 3 * $VerifyMs + 4000
            Check ($restoreLatency -ge 0 -and $restoreLatency -le $latencyLimit) ("[" + $CaseName + "] restore latency = " + $restoreLatency + " ms (<= 3*verifyMs+4000)")
        } else {
            $restoreCount = @(@(Read-Lines $log) | Where-Object { $_ -match 'event=restore\.(start|apply|done)' }).Count
            Check ($restoreCount -eq 0) ("[" + $CaseName + "] no restore.* events (restore disabled / no baseline)")
        }

        # final behavior: wait for a post-tamper STATE line matching the expected final value
        $expectedFinal = if ($FinalState -eq 'AFTER') { $afterState } else { $beforeState }
        $finalLine = $null
        $deadline = (Get-Date).AddSeconds($TamperWaitSeconds)
        while ((Get-Date) -lt $deadline) {
            $states = @(Read-Lines $outLog | Select-Object -Skip $outSkip | Where-Object { $_ -like 'STATE GUARD*' })
            if ($states.Count -gt 0) {
                $candidate = $states[$states.Count - 1]
                if ($candidate -eq $expectedFinal) { $finalLine = $candidate; break }
            }
            Start-Sleep -Milliseconds 150
        }
        Start-Sleep -Seconds 1
        $lastStateLine = Get-LastLineLike (Read-Text $outLog) 'STATE GUARD'
        Write-Info ("[" + $CaseName + "] last STATE: " + $lastStateLine)
        Check ([bool]$finalLine) ("[" + $CaseName + "] post-tamper STATE reached the expected final value(" + $FinalState + ")")
        Check ($lastStateLine -eq $expectedFinal) ("[" + $CaseName + "] final STATE is the expected " + $FinalState + " value (" + $expectedFinal + ")")

        # common evidence
        $stateCount = @((Read-Text $outLog) -split "`r?`n" | Where-Object { $_ -like 'STATE GUARD*' }).Count
        Check ($stateCount -ge 5) ("[" + $CaseName + "] target printed repeated STATE GUARD lines (count=" + $stateCount + ")")
        Check (Test-PidAlive $targetPid) ("[" + $CaseName + "] target JVM alive at the end of the case")
        if ($VerifyMs -gt 0 -and $UseBaseline) {
            [void](Assert-Line (@(Read-Lines $log)) 'event=verify\.tick' ("[" + $CaseName + "] verify.tick logged (period counters)"))
        }

        foreach ($ln in @(Read-Lines $log)) {
            if ($ln -match 'event=(agent\.ready|baseline\.(load|done|disabled)|verify\.(start|tick|capture|drift|error|disabled)|restore\.(start|apply|done|fail))') {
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

# 6.1 full closed loop: detect drift and restore baseline bytes
Invoke-VerifyCase -CaseName 'verify-on' -VerifyMs 500 -Restore 1 -UseBaseline $true `
    -ExpectDrift $true -ExpectRestore $true -FinalState 'BEFORE'

# 6.2 detect only: restore=0 -> drift logged but the tamper sticks (comparison evidence)
Invoke-VerifyCase -CaseName 'drift-no-restore' -VerifyMs 500 -Restore 0 -UseBaseline $true `
    -ExpectDrift $true -ExpectRestore $false -FinalState 'AFTER'

# 6.3 detection disabled: verify=0 -> no thread, no drift, tamper sticks
Invoke-VerifyCase -CaseName 'verify-off' -VerifyMs 0 -Restore 1 -UseBaseline $true `
    -ExpectDrift $false -ExpectRestore $false -FinalState 'AFTER'

# 6.4 no baseline: verify=500 but no baselineDir -> verify.disabled, no drift
Invoke-VerifyCase -CaseName 'no-baseline' -VerifyMs 500 -Restore 1 -UseBaseline $false `
    -ExpectDrift $false -ExpectRestore $false -FinalState 'AFTER'

# ---------------------------------------------------------------------------
# 7) Summary
# ---------------------------------------------------------------------------
Write-Host ''
Write-Host '=== M-E key log lines ===' -ForegroundColor Cyan
foreach ($ln in $script:KeyLines) { Write-Host $ln }
Write-Host ''
Write-Info ("injection = " + $Injection)
Write-Info ("work = " + $work)
if (-not $Keep -and $script:Failures.Count -eq 0) {
    Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
}

if ($script:Failures.Count -eq 0) {
    Write-Host ("M-E end-to-end passed: " + $script:CheckCount + " checks, 0 failures") -ForegroundColor Green
    Write-Host 'SS_JYMTI VERIFY SELFTEST OK'
    exit 0
} else {
    Write-Host ("M-E end-to-end failed: " + $script:CheckCount + " checks, " + $script:Failures.Count + " failures") -ForegroundColor Red
    foreach ($f in $script:Failures) { Write-Host ("  - " + $f) -ForegroundColor Red }
    Write-Host ("temp dir (kept for troubleshooting): " + $work)
    Write-Host 'SS_JYMTI VERIFY SELFTEST FAIL'
    exit 1
}
