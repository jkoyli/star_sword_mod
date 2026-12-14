<#
.SYNOPSIS
  starsword_jvmti selfheal (CFLH baseline self-heal) selftest.

.DESCRIPTION
  Offline end-to-end fixture using the generic native/selftest Guard BEFORE/AFTER class:

    -agentpath:<dll>=selfheal=1,baselinedir=<dir>,attachguard=block,sskey=<key>
    -javaagent:<tamper.jar>=mode=redefine;class=starsword.selftest.Guard;bytes=<AFTER.class>;marker=<file>

  Cases:
    1) selfheal-on    : selfheal=1 + attachguard=block (armed) + baseline.
                        A direct redefine to AFTER bytes is answered by the native
                        ClassFileLoadHook with the baseline BEFORE bytes; behavior stays BEFORE,
                        log has event=selfheal.apply and no selfheal.refuse.
    2) chain-refused  : selfheal=1 but attachguard=audit (chain-tail precondition not met).
                        Hook refuses fail-open (event=selfheal.refuse reason=chain-order),
                        redefinition sticks (behavior AFTER), no selfheal.apply, JVM stays alive.
    3) selfheal-off   : baseline + attachguard=block but selfheal=0 (default).
                        No selfheal.* events; redefinition sticks (behavior AFTER).

  This script never rebuilds the DLL. Pass -DllPath.
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$DllPath = "",
    [switch]$Keep
)

$ErrorActionPreference = 'Stop'
$script:Failures = New-Object System.Collections.ArrayList
$script:Checks = 0

function Write-Info([string]$msg) { Write-Host ("[selfheal] " + $msg) }
function Write-Ok([string]$msg) { $script:Checks++; Write-Host ("[ ok ] " + $msg) }
function Add-Failure([string]$msg) {
    [void]$script:Failures.Add($msg)
    Write-Host ("[FAIL] " + $msg) -ForegroundColor Red
}
function Check([bool]$condition, [string]$msg) {
    if ($condition) { Write-Ok $msg } else { Add-Failure $msg }
}
function Read-Lines([string]$path) {
    if (-not (Test-Path -LiteralPath $path)) { return @() }
    try { return @(Get-Content -LiteralPath $path -ErrorAction Stop) } catch { return @() }
}
function Read-Text([string]$path) {
    if (-not (Test-Path -LiteralPath $path)) { return '' }
    try { return (Get-Content -LiteralPath $path -Raw -ErrorAction Stop) } catch { return '' }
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
function Get-LastLineLike([string]$text, [string]$prefix) {
    $found = @($text -split "`r?`n" | Where-Object { $_ -like ($prefix + '*') })
    if ($found.Count -eq 0) { return '' }
    return $found[$found.Count - 1]
}
function Test-PidAlive([int]$processId) {
    if ($processId -le 0) { return $false }
    try { $null = Get-Process -Id $processId -ErrorAction Stop; return $true } catch { return $false }
}

$selftestDir = $PSScriptRoot
$nativeRoot = Split-Path -Parent $selftestDir
$repoRoot = Split-Path -Parent (Split-Path -Parent $nativeRoot)
$fixtureDir = Join-Path $repoRoot 'native\selftest'
$fixtureBuild = Join-Path $fixtureDir 'build'
$fixtureInputsJar = Join-Path $fixtureBuild 'inputs.jar'
$fixtureGuard = Join-Path $fixtureBuild 'classes\starsword\selftest\Guard.class'
$fixtureAfter = Join-Path $fixtureBuild 'patchdir\classes\starsword.selftest.Guard.class'

$jdk = $JdkHome
if (-not $jdk) { $jdk = $env:JDK_HOME }
if (-not $jdk -and (Test-Path 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot')) {
    $jdk = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
}
if (-not $jdk) { $jdk = $env:JAVA_HOME }
if (-not $jdk) { throw 'JDK 17 not found. Pass -JdkHome.' }
$jdk = (Resolve-Path -LiteralPath $jdk).Path
$javac = Join-Path $jdk 'bin\javac.exe'
$java = Join-Path $jdk 'bin\java.exe'
$jarExe = Join-Path $jdk 'bin\jar.exe'

if (-not $DllPath) {
    $candidates = @(
        (Join-Path $nativeRoot 'build-proto\starsword_jvmti.dll'),
        (Join-Path $nativeRoot 'build-260\starsword_jvmti.dll'),
        (Join-Path $env:LOCALAPPDATA 'native-toolchain\out\starsword_jvmti\starsword_jvmti.dll')
    )
    foreach ($candidate in $candidates) {
        if (Test-Path -LiteralPath $candidate) { $DllPath = $candidate; break }
    }
}
if (-not $DllPath -or -not (Test-Path -LiteralPath $DllPath)) {
    throw "DLL not found. Pass -DllPath (this script never rebuilds the DLL)."
}
$DllPath = (Resolve-Path -LiteralPath $DllPath).Path

if (-not (Test-Path -LiteralPath $fixtureInputsJar) -or -not (Test-Path -LiteralPath $fixtureGuard)) {
    Write-Info 'fixture missing, running native\selftest\make-fixture.ps1 ...'
    & powershell.exe -NoProfile -ExecutionPolicy Bypass -File (Join-Path $fixtureDir 'make-fixture.ps1') | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'make-fixture.ps1 failed' }
}
foreach ($p in @($fixtureInputsJar, $fixtureGuard, $fixtureAfter)) {
    if (-not (Test-Path -LiteralPath $p)) { throw "fixture artifact missing: $p" }
}

$before = (Read-Text (Join-Path $fixtureBuild 'before.txt')).Trim()
$after = (Read-Text (Join-Path $fixtureBuild 'after.txt')).Trim()
$guardDot = 'starsword.selftest.Guard'
$guardOrigSha = (Get-FileHash -LiteralPath $fixtureGuard -Algorithm SHA256).Hash.ToLowerInvariant()

$work = Join-Path $env:TEMP 'starsword_jvmti_selfheal'
if (Test-Path -LiteralPath $work) { Remove-Item -LiteralPath $work -Recurse -Force }
$classesDir = Join-Path $work 'classes'
$baselineDir = Join-Path $work 'baseline'
New-Item -ItemType Directory -Force -Path $classesDir, $baselineDir | Out-Null

$srcs = @(Get-ChildItem -LiteralPath (Join-Path $selftestDir 'src') -Recurse -Filter '*.java' -File |
    ForEach-Object { $_.FullName })
& $javac -encoding UTF-8 -d $classesDir @srcs
if ($LASTEXITCODE -ne 0) { throw 'javac selftest sources failed' }

Copy-Item -LiteralPath $fixtureGuard -Destination (Join-Path $baselineDir ($guardDot + '.class')) -Force
[System.IO.File]::WriteAllText((Join-Path $baselineDir 'manifest.tsv'),
    ($guardDot + "`t" + $guardOrigSha + "`n"), (New-Object System.Text.ASCIIEncoding))

$agentStage = Join-Path $work 'agent-stage'
$agentStageClasses = Join-Path $agentStage 'starsword\selftest'
New-Item -ItemType Directory -Force -Path $agentStageClasses | Out-Null
Get-ChildItem -LiteralPath (Join-Path $classesDir 'starsword\selftest') -Filter 'TamperAgent*.class' -File |
    ForEach-Object { Copy-Item -LiteralPath $_.FullName -Destination $agentStageClasses -Force }
$manifestFile = Join-Path $work 'tamper-manifest.mf'
$manifestText = "Manifest-Version: 1.0`r`n" +
    "Agent-Class: starsword.selftest.TamperAgent`r`n" +
    "Premain-Class: starsword.selftest.TamperAgent`r`n" +
    "Can-Retransform-Classes: true`r`n" +
    "Can-Redefine-Classes: true`r`n`r`n"
[System.IO.File]::WriteAllText($manifestFile, $manifestText, (New-Object System.Text.ASCIIEncoding))
$tamperJar = Join-Path $work 'tamper-agent.jar'
& $jarExe --create --file $tamperJar --manifest $manifestFile -C $agentStage .
if ($LASTEXITCODE -ne 0) { throw 'failed to build tamper agent jar' }

function Invoke-SelfHealCase {
    param(
        [string]$Name,
        [string]$NativeExtra,
        [bool]$ExpectApply,
        [ValidateSet('BEFORE', 'AFTER')]
        [string]$ExpectedFinal,
        [string]$ExpectedLogEvent
    )
    $caseDir = Join-Path $work ("case-" + $Name)
    New-Item -ItemType Directory -Force -Path $caseDir | Out-Null
    $log = Join-Path $caseDir 'agent.log'
    $outLog = Join-Path $caseDir 'target.out.log'
    $markerLoad = Join-Path $caseDir 'go.load'
    $markerTamper = Join-Path $caseDir 'go.tamper'
    $stateSeconds = 12
    $waitSeconds = 30
    if ($Name -eq 'selfheal-on') {
        $options = "log=$log,loglevel=debug,sampleprefixes=starsword.selftest.,maxPerClass=50,maxTotal=20000," +
            "selfheal=1,baselinedir=$baselineDir,attachguard=block,sskey=0123456789abcdef0123456789abcdef," +
            "verify=0,restore=0"
    } elseif ($Name -eq 'chain-refused') {
        $options = "log=$log,loglevel=debug,sampleprefixes=starsword.selftest.,maxPerClass=50,maxTotal=20000," +
            "selfheal=1,baselinedir=$baselineDir,attachguard=audit,verify=0,restore=0"
    } else {
        $options = "log=$log,loglevel=debug,sampleprefixes=starsword.selftest.,maxPerClass=50,maxTotal=20000," +
            "selfheal=0,baselinedir=$baselineDir,attachguard=block,sskey=0123456789abcdef0123456789abcdef," +
            "verify=0,restore=0"
    }
    $tamperArgs = "mode=redefine;class=$guardDot;bytes=$(($fixtureAfter -replace '\\','/'))" +
        ";marker=$(($markerTamper -replace '\\','/'));markerseconds=$waitSeconds"
    $bat = Join-Path $caseDir 'target.bat'
    $batText = "@echo off`r`n" +
        '"' + $java + '" -agentpath:"' + $DllPath + '=' + $options + '"' +
        ' -javaagent:"' + $tamperJar + '=' + $tamperArgs + '"' +
        ' -cp "' + $classesDir + ';' + $fixtureInputsJar + '"' +
        ' starsword.selftest.WatchdogTargetMain "' + $markerLoad + '" ' + $waitSeconds + ' ' + $stateSeconds +
        ' > "' + $outLog + '" 2>&1' + "`r`n"
    [System.IO.File]::WriteAllText($bat, $batText, (New-Object System.Text.ASCIIEncoding))

    $target = $null
    $targetPid = 0
    try {
        Write-Info ("[" + $Name + "] starting target JVM")
        $target = Start-Process -FilePath (Join-Path $env:SystemRoot 'System32\cmd.exe') `
            -ArgumentList @('/c', ('"' + $bat + '"')) -WindowStyle Hidden -PassThru
        $ready = Wait-RegexInFile $outLog 'READY' $waitSeconds
        Check ([bool]$ready) ("[" + $Name + "] target READY")
        $agentReady = Wait-RegexInFile $log 'event=agent\.ready' $waitSeconds
        Check ([bool]$agentReady) ("[" + $Name + "] native agent.ready")
        if ($Name -eq 'selfheal-on') {
            $armed = Wait-RegexInFile $log 'event=attachguard\.armed .*mode=block' $waitSeconds
            Check ([bool]$armed) ("[" + $Name + "] attachguard=block armed (chain-tail precondition)")
        }
        [System.IO.File]::WriteAllText($markerLoad, 'go')
        $result = Wait-RegexInFile $outLog '^RESULT GUARD' $waitSeconds
        Check ([bool]$result) ("[" + $Name + "] target loaded Guard and printed RESULT")
        $resultLine = Get-LastLineLike (Read-Text $outLog) 'RESULT GUARD'
        Check ($resultLine -eq ('RESULT ' + $before)) ("[" + $Name + "] first RESULT is baseline BEFORE")

        [System.IO.File]::WriteAllText($markerTamper, 'go')
        $tamperOk = Wait-RegexInFile $outLog 'TAMPER OK' $waitSeconds
        Check ([bool]$tamperOk) ("[" + $Name + "] tamper redefinition ran and printed TAMPER OK")
        $tamperLine = Get-LastLineLike (Read-Text $outLog) 'TAMPER AGENT redefine'
        Write-Info ("[" + $Name + "] " + $tamperLine)

        if ($ExpectApply) {
            $applyLine = Wait-RegexInFile $log ('event=selfheal\.apply .*name=' + [regex]::Escape($guardDot)) 10
            Check ([bool]$applyLine) ("[" + $Name + "] selfheal.apply logged")
            if ($applyLine) { Write-Info ("[" + $Name + "] " + $applyLine) }
            $refuse = @(Read-Lines $log | Where-Object { $_ -match 'event=selfheal\.refuse' })
            Check ($refuse.Count -eq 0) ("[" + $Name + "] no selfheal.refuse")
            Check (($tamperLine -match 'behaviorAfter=\[allow=false limit=1')) ("[" + $Name + "] redefine saw baseline behavior after (BEFORE)")
        } else {
            if ($ExpectedLogEvent) {
                $eventLine = Wait-RegexInFile $log $ExpectedLogEvent 10
                Check ([bool]$eventLine) ("[" + $Name + "] expected log event present: " + $ExpectedLogEvent)
                if ($eventLine) { Write-Info ("[" + $Name + "] " + $eventLine) }
            }
            $apply = @(Read-Lines $log | Where-Object { $_ -match 'event=selfheal\.apply' })
            Check ($apply.Count -eq 0) ("[" + $Name + "] no selfheal.apply")
            Check (($tamperLine -match 'behaviorAfter=\[allow=true limit=42')) ("[" + $Name + "] redefine stuck (AFTER behavior)")
        }

        $expectedFinalLine = if ($ExpectedFinal -eq 'AFTER') { 'STATE ' + $after } else { 'STATE ' + $before }
        $deadline = (Get-Date).AddSeconds(8)
        $finalSeen = $false
        while ((Get-Date) -lt $deadline) {
            $lastState = Get-LastLineLike (Read-Text $outLog) 'STATE GUARD'
            if ($lastState -eq $expectedFinalLine) { $finalSeen = $true; break }
            Start-Sleep -Milliseconds 150
        }
        Check $finalSeen ("[" + $Name + "] final STATE is expected " + $ExpectedFinal)
        $m = [regex]::Match((Read-Text $outLog), 'PID=(\d+)')
        if ($m.Success) { $targetPid = [int]$m.Groups[1].Value }
        Check (Test-PidAlive $targetPid) ("[" + $Name + "] target JVM still alive after selfheal case")
    } finally {
        if ($targetPid -le 0) {
            $pm = [regex]::Match((Read-Text $outLog), 'PID=(\d+)')
            if ($pm.Success) { $targetPid = [int]$pm.Groups[1].Value }
        }
        if ($targetPid -gt 0) {
            try { Stop-Process -Id $targetPid -Force -ErrorAction SilentlyContinue } catch { }
        }
        if ($target -and -not $target.HasExited) {
            try { Stop-Process -Id $target.Id -Force -ErrorAction SilentlyContinue } catch { }
        }
    }
}

# 6.1 chain-tail precondition met (attachguard=block armed) + selfheal=1 -> baseline wins
Invoke-SelfHealCase -Name 'selfheal-on' -NativeExtra 'on' -ExpectApply $true -ExpectedFinal 'BEFORE'

# 6.2 chain-tail precondition not met (attachguard=audit) -> fail-open refusal, tamper sticks
Invoke-SelfHealCase -Name 'chain-refused' -NativeExtra 'on' -ExpectApply $false -ExpectedFinal 'AFTER' `
    -ExpectedLogEvent 'event=selfheal\.refuse .*reason=chain-order'

# 6.3 selfheal=0 (default) -> no selfheal.* events, tamper sticks
Invoke-SelfHealCase -Name 'selfheal-off' -NativeExtra 'off' -ExpectApply $false -ExpectedFinal 'AFTER'

Write-Host ''
if ($script:Failures.Count -eq 0) {
    Write-Host ("SS_JYMTI SELFHEAL SELFTEST OK (" + $script:Checks + " checks)")
    if (-not $Keep) { Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue }
    exit 0
}
Write-Host ("SS_JYMTI SELFHEAL SELFTEST FAIL (" + $script:Checks + " checks, " + $script:Failures.Count + " failures)")
foreach ($f in $script:Failures) { Write-Host ("  - " + $f) -ForegroundColor Red }
Write-Host ("work dir kept: " + $work)
exit 1
