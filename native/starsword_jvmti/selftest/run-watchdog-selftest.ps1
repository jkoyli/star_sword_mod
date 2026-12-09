<#
.SYNOPSIS
  starsword_jvmti M5 (watchdog anti-overwrite) end-to-end selftest.

.DESCRIPTION
  Reuses the generic synthetic fixture from native/selftest (build/patchdir, build/inputs.jar,
  build/before.txt, build/after.txt) to verify that the M5 watchdog keeps a patched class
  patched even when a java agent ("tamper agent") tries to overwrite it back to the original
  bytes.

  Overwrite paths covered (TamperAgent mode):
    - retransform: register a retransformable ClassFileTransformer returning the on-disk
      original bytes, then retransformClasses(target). This always goes through
      ClassFileLoadHook, so the hook layer can replay the cached patch bytes (patch.reapply).
    - redefine: call Instrumentation.redefineClasses(target, originalBytes) directly. Whether
      the VM sends ClassFileLoadHook for a redefine is an implementation fact; this selftest
      measures it and asserts one of the two truthful outcomes:
        (a) a transient revert to the original behavior is observed -> with the watchdog
            enabled assert that the next watchdog tick replays the patch (patch.reapply) and
            the behavior recovers to the patched value; without the watchdog assert the
            overwrite sticks (comparison evidence);
        (b) no transient revert is observed -> assert the redefine was intercepted
            synchronously by ClassFileLoadHook (patch.reapply appears between the redefine and
            the next STATE line) and that the final behavior is still the patched value.
      A control case redefines an *unpatched* class to the *patched* bytes to prove that
      Instrumentation.redefineClasses really changes behavior in this environment (so outcome
      (b) is interception, not a failed redefine).

  Cases:
    1) retransform-on   : patchdir + watchdog=500,  tamper mode=retransform
    2) retransform-off  : patchdir, no watchdog,     tamper mode=retransform (comparison)
    3) redefine-control : no patchdir, watchdog=500, tamper mode=redefine to patched bytes
                          (expected BEFORE -> AFTER; proves the redefine path works)
    4) redefine-on      : patchdir + watchdog=1000, tamper mode=redefine to original bytes
    5) redefine-off    : patchdir, no watchdog,     tamper mode=redefine (first-layer isolation)

  Injection modes:
    -Injection attach (default): external process attach through the JDK Attach API
      (AttachMain / TamperAttachMain), same as the original M5 selftest. This needs a normal
      desktop session: some restricted/sandboxed sessions block the Win32 named pipes used by
      the Attach API and Start-Process stdio redirection.
    -Injection startup: no cross-process attach at all. The native agent is passed at JVM
      startup via -agentpath:<dll>=<options> and the tamper agent via
      -javaagent:<jar>=<args>; the target stdout/stderr are redirected to files by a temporary
      .bat launcher. The DLL, the patchdir path, the hook and the watchdog thread are exactly
      the same, so this mode exercises the same M5 mechanism and is fully runnable in
      restricted sessions.

  Fixture contract (from make-fixture.ps1):
    BEFORE: GUARD allow=false limit=1 untouched=5
    AFTER:  GUARD allow=true  limit=42 untouched=5

  This script NEVER rebuilds the native DLL (the Lead builds it); it only builds the java
  selftest classes and the small tamper-agent jar. Temporary output goes to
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
  Max seconds to wait for the tamper result / watchdog reaction. Default 12.

.PARAMETER Injection
  attach (default) = external JDK Attach API; startup = -agentpath/-javaagent at JVM startup.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-watchdog-selftest.ps1 -Keep

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-watchdog-selftest.ps1 -Injection startup -Keep
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$DllPath = "",
    [switch]$Keep,
    [int]$WaitSeconds = 35,
    [int]$TamperWaitSeconds = 12,
    [ValidateSet('attach', 'startup')]
    [string]$Injection = 'attach'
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

# Returns the index of the first new line (from index >= Skip) matching Pattern, or -1.
function Wait-NewLineIndex([string]$path, [int]$skip, [string]$pattern, [int]$seconds) {
    $deadline = (Get-Date).AddSeconds($seconds)
    while ((Get-Date) -lt $deadline) {
        $lines = @(Read-Lines $path)
        if ($lines.Count -gt $skip) {
            for ($i = $skip; $i -lt $lines.Count; $i++) {
                if ($lines[$i] -match $pattern) { return $i }
            }
        }
        Start-Sleep -Milliseconds 100
    }
    return -1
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
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI WATCHDOG SELFTEST FAIL' -ForegroundColor Red; exit 1 }
Write-Info ("JDK17 = " + $jdk)
Write-Info ("injection = " + $Injection)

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
$beforeState = 'STATE ' + $before
$guardOrigClass = (Resolve-Path -LiteralPath (Join-Path $fixtureBuild 'classes\starsword\selftest\Guard.class')).Path
$guardPatchedClass = (Resolve-Path -LiteralPath (Join-Path $fixturePatchDir 'classes\starsword.selftest.Guard.class')).Path
$guardDot = 'starsword.selftest.Guard'
Write-Info ("tamper original class = " + $guardOrigClass)
Write-Info ("tamper patched  class = " + $guardPatchedClass)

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

# Agent jar: only TamperAgent classes + MANIFEST.
# Two entry points: Agent-Class (attach) and Premain-Class (startup injection), so the same
# jar can be loaded either way. Can-Retransform-Classes is for mode=retransform,
# Can-Redefine-Classes is for mode=redefine.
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
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI WATCHDOG SELFTEST FAIL' -ForegroundColor Red; exit 1 }
Write-Info ("tamper agent jar = " + $agentJar + "  size=" + (Get-Item -LiteralPath $agentJar).Length)

# The target must live long enough for: RESULT + tamper + reaction window + settle.
$stateSeconds = $TamperWaitSeconds + 8

# ---------------------------------------------------------------------------
# 5) One end-to-end case
#
# TamperMode       retransform | redefine
# TamperBytes      orig   = overwrite with the unpatched (original) class bytes
#                  patched = overwrite with the patched class bytes (control case only)
# UsePatchDir      true  = native agent gets patchdir=<fixture> (Guard loads -> patched)
#                  false = no patchdir at all (control case: Guard stays original)
# WatchdogMs       0 = watchdog disabled; >0 = watchdog interval in ms
# InitialResult    BEFORE | AFTER = expected first "RESULT GUARD" line
# ---------------------------------------------------------------------------
function Invoke-WatchdogCase {
    param(
        [string]$CaseName,
        [int]$WatchdogMs,
        [ValidateSet('retransform', 'redefine')]
        [string]$TamperMode,
        [ValidateSet('orig', 'patched')]
        [string]$TamperBytes,
        [bool]$UsePatchDir,
        [ValidateSet('BEFORE', 'AFTER')]
        [string]$InitialResult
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

    $options = "log=$log,loglevel=debug,sampleprefixes=starsword.selftest.,maxPerClass=5,maxTotal=2000"
    if ($UsePatchDir) { $options += ",patchdir=$fixturePatchDir" }
    if ($WatchdogMs -gt 0) { $options += ",watchdog=$WatchdogMs" }

    $tamperBytesPath = if ($TamperBytes -eq 'patched') { $guardPatchedClass } else { $guardOrigClass }
    $tamperArgs = "mode=$TamperMode;class=$guardDot;bytes=$tamperBytesPath"

    $expectedResultLine = 'RESULT ' + $(if ($InitialResult -eq 'AFTER') { $after } else { $before })
    $finalStateLine = 'STATE ' + $after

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
            # external attach: native agent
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
            Check $agentReady ("[" + $CaseName + "] native agent loaded at startup (-agentpath) and logged agent.ready")
            $startupLine = @(Read-Lines $log | Where-Object { $_ -match 'event=agent\.start .*mode=onload' })
            Check ($startupLine.Count -ge 1) ("[" + $CaseName + "] native agent log shows mode=onload (startup injection)")
        }

        # let the target load Guard only after the native hook is installed (load-time patch path)
        [System.IO.File]::WriteAllText($marker, 'go')
        $gotResult = Wait-RegexInFile $outLog '^RESULT GUARD' $WaitSeconds
        $targetText = Read-Text $outLog
        Check (-not ((Test-PidAlive $targetPid) -eq $false)) ("[" + $CaseName + "] target JVM still alive after agent load (no crash)")
        Check $gotResult ("[" + $CaseName + "] target printed RESULT GUARD")

        $resultLine = Get-LastLineLike $targetText 'RESULT GUARD'
        Write-Info ("[" + $CaseName + "] target RESULT: " + $resultLine)
        Check ($resultLine -eq $expectedResultLine) ("[" + $CaseName + "] first RESULT is the expected initial value (" + $InitialResult + ")")

        $allLines = @(Read-Lines $log)
        $preTamperCount = $allLines.Count
        $outSkip = @(Read-Lines $outLog).Count

        # ------------------------------------------------------------------
        # tamper: overwrite the patched class back to the original bytes
        # ------------------------------------------------------------------
        Write-Info ("[" + $CaseName + "] tampering (mode=" + $TamperMode + ", bytes=" + $TamperBytes + ")")
        if ($Injection -eq 'startup') {
            # the tamper agent waits for this marker, then acts on the daemon thread
            [System.IO.File]::WriteAllText($markerTamper, 'go')
        } else {
            $tamper = Start-Process -FilePath $java `
                -ArgumentList @('-cp', $classesDir, 'starsword.selftest.TamperAttachMain',
                                "$targetPid", $agentJar, $tamperArgs) `
                -RedirectStandardOutput $tamperOut -RedirectStandardError $tamperErr `
                -WindowStyle Hidden -PassThru -Wait
            $tamperText = Read-Text $tamperOut
            if ($tamper.ExitCode -ne 0 -or $tamperText -notmatch 'TAMPER OK') {
                Add-Failure ("[" + $CaseName + "] tamper attach failed (exit=" + $tamper.ExitCode + ")")
                if (Test-Path -LiteralPath $tamperErr) { Write-Host (Read-Text $tamperErr) -ForegroundColor Yellow }
                return
            }
            Write-Ok ("[" + $CaseName + "] external TamperAttachMain loadAgent OK")
        }

        # wait until the tamper agent reports completion inside the target JVM
        $tamperOkPattern = 'TAMPER OK class=' + [regex]::Escape($guardDot) + ' mode=' + $TamperMode
        $tamperRan = Wait-RegexInFile $outLog $tamperOkPattern $TamperWaitSeconds
        Check $tamperRan ("[" + $CaseName + "] tamper agent " + $TamperMode + " path ran inside the target JVM")
        Check (Test-PidAlive $targetPid) ("[" + $CaseName + "] target JVM still alive after tamper (no crash)")

        # mode-specific assertions (waits happen below)
        $newLogLines = @()
        $allLinesAfter = @(Read-Lines $log)
        if ($allLinesAfter.Count -gt $preTamperCount) {
            $newLogLines = @($allLinesAfter | Select-Object -Skip $preTamperCount)
        }
        $newOutLines = @(Read-Lines $outLog | Select-Object -Skip $outSkip)
        $tamperTextAll = ($newOutLines -join "`n")

        if ($UsePatchDir) {
            [void](Assert-Line $allLines 'event=patch\.apply .*name=starsword\.selftest\.Guard' ("[" + $CaseName + "] patch.apply still logged (M2 main path intact)"))
        } else {
            [void](Assert-Line $allLines 'event=patch\.disabled' ("[" + $CaseName + "] patch.disabled logged (control case runs without a patchdir)"))
        }

        if ($UsePatchDir -and $WatchdogMs -gt 0) {
            [void](Assert-Line $allLines 'event=watchdog\.start' ("[" + $CaseName + "] watchdog.start"))
            $tickSeen = Wait-RegexInFile $log 'event=watchdog\.tick' $TamperWaitSeconds
            Check $tickSeen ("[" + $CaseName + "] watchdog.tick")
        } else {
            [void](Assert-Line $allLines 'event=watchdog\.disabled' ("[" + $CaseName + "] watchdog.disabled"))
            $disabledLine = $allLines[(Find-Line $allLines 'event=watchdog\.disabled')]
            [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $disabledLine))
        }

        if ($TamperMode -eq 'retransform') {
            Check (($newOutLines -join "`n") -match 'TAMPER AGENT replace ') ("[" + $CaseName + "] retransform transformer replaced the patched bytes with the original bytes")
            if ($WatchdogMs -gt 0) {
                $reapplyLine = $null
                $tickAfterTamper = $null
                $reapplyLine = Wait-NewRegex $log $preTamperCount 'event=patch\.reapply' $TamperWaitSeconds
                if (-not $reapplyLine) {
                    # patch.reapply is rate limited (first ~10 then every 100th): if the tamper
                    # happened late the INFO line may be suppressed. A post-tamper watchdog tick
                    # with retransformed=1 (INFO only when a reapply actually happened) plus a
                    # still-AFTER final STATE is equivalent evidence.
                    $tickAfterTamper = Wait-NewRegex $log $preTamperCount 'event=watchdog\.tick .*retransformed=1' $TamperWaitSeconds
                }
                Start-Sleep -Seconds 2
                $targetText = Read-Text $outLog
                $lastStateLine = Get-LastLineLike $targetText 'STATE GUARD'
                if ($reapplyLine) {
                    Write-Ok ("[" + $CaseName + "] patch.reapply after tamper (watchdog replayed cached patch bytes)")
                    [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $reapplyLine))
                } elseif ($tickAfterTamper) {
                    Write-Ok ("[" + $CaseName + "] post-tamper watchdog re-retransform confirmed via watchdog.tick retransformed=1 (patch.reapply rate-limited)")
                    [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $tickAfterTamper))
                } else {
                    Add-Failure ("[" + $CaseName + "] no patch.reapply / watchdog re-retransform after tamper within " + $TamperWaitSeconds + "s")
                }
                $reapplyCount = @(Find-All (@(Read-Lines $log) | Select-Object -Skip $preTamperCount) 'event=patch\.reapply').Count
                Check ($reapplyCount -ge 1) ("[" + $CaseName + "] post-tamper patch.reapply count = " + $reapplyCount)
                Check ($lastStateLine -eq $finalStateLine) ("[" + $CaseName + "] final STATE is still the patched AFTER value (overwrite did not stick)")
            } else {
                Start-Sleep -Seconds 3
                $targetText = Read-Text $outLog
                $lastStateLine = Get-LastLineLike $targetText 'STATE GUARD'
                if ($lastStateLine -eq $beforeState) {
                    Write-Info ("[" + $CaseName + "] comparison: without watchdog the overwrite STICKS (final=" + $lastStateLine + ") -> overwrite-effective evidence")
                } elseif ($lastStateLine -eq $expectedState) {
                    Write-Info ("[" + $CaseName + "] comparison: without watchdog the final state is still AFTER (ClassFileLoadHook first layer intercepted it in this JVM)")
                } else {
                    Write-Info ("[" + $CaseName + "] comparison: final state = " + $lastStateLine)
                }
                Check ($lastStateLine -like 'STATE GUARD*') ("[" + $CaseName + "] final STATE line readable as comparison evidence")
            }
        } else {
            # ---------------- redefine path ----------------
            $redefineText = Read-Text $outLog
            $tamperTextAll = $redefineText
            Check ($newOutLines -join "`n" -match 'TAMPER AGENT redefine name=starsword/selftest/Guard') ("[" + $CaseName + "] Instrumentation.redefineClasses was called for the target class")
            Check ($redefineText -match 'redefineSupported=true') ("[" + $CaseName + "] target JVM reports redefineSupported=true")

            if (-not $UsePatchDir) {
                # control case: unpatched class redefined to the patched bytes; behavior must
                # flip BEFORE -> AFTER (proves the redefine path really changes behavior).
                $flip = ($tamperTextAll -match 'behaviorBefore=\[allow=false limit=1\].*behaviorAfter=\[allow=true limit=42\]')
                Check $flip ("[" + $CaseName + "] redefine changed behavior BEFORE -> AFTER inside the target JVM (control)")
                $idxAfter = Wait-NewLineIndex $outLog $outSkip ('^STATE ' + [regex]::Escape($after)) $TamperWaitSeconds
                Check ($idxAfter -ge 0) ("[" + $CaseName + "] target STATE flipped to the AFTER value after redefine (control)")
                $noReapply = @($newLogLines | Where-Object { $_ -match 'event=patch\.reapply' }).Count
                Check ($noReapply -eq 0) ("[" + $CaseName + "] no patch.reapply in the control case (nothing to replay)")
                [void](Assert-Line $allLines 'event=watchdog\.disabled .*reason=noPatchEntries' ("[" + $CaseName + "] watchdog.disabled reason=noPatchEntries (no patchdir in control case)"))
                Start-Sleep -Seconds 1
                $lastStateLine = Get-LastLineLike (Read-Text $outLog) 'STATE GUARD'
                Check ($lastStateLine -eq $finalStateLine) ("[" + $CaseName + "] final STATE is the AFTER value after the control redefine")
            } else {
                # redefine of a patched class back to the original bytes.
                $idxTransient = Wait-NewLineIndex $outLog $outSkip ('^STATE ' + [regex]::Escape($before)) $TamperWaitSeconds
                $syncReapply = @($newLogLines | Where-Object { $_ -match 'event=patch\.reapply' }).Count
                if ($idxTransient -ge 0) {
                    Check ($tamperTextAll -match 'behaviorAfter=\[allow=false limit=1\]') ("[" + $CaseName + "] redefine really reverted the in-JVM behavior (behaviorAfter=allow=false)")
                    Write-Ok ("[" + $CaseName + "] redefine caused a TRANSIENT behavior revert to the original value (ClassFileLoadHook did not prevent this redefine)")
                    if ($WatchdogMs -gt 0) {
                        $tRecoverStart = Get-Date
                        $idxRecover = Wait-NewLineIndex $outLog ($idxTransient + 1) ('^STATE ' + [regex]::Escape($after)) $TamperWaitSeconds
                        $recoveryMs = if ($idxRecover -ge 0) { [int]((Get-Date) - $tRecoverStart).TotalMilliseconds } else { -1 }
                        Check ($idxRecover -ge 0) ("[" + $CaseName + "] behavior recovered to the patched AFTER value after the transient revert")
                        Check ($recoveryMs -ge 0 -and $recoveryMs -le (2 * $WatchdogMs + 3000)) ("[" + $CaseName + "] watchdog recovery latency = " + $recoveryMs + " ms (<= 2*watchdogMs+3000)")
                        $reapplyAfterTamper = Wait-NewRegex $log $preTamperCount 'event=patch\.reapply' $TamperWaitSeconds
                        Check ([bool]$reapplyAfterTamper) ("[" + $CaseName + "] patch.reapply after redefine (watchdog replayed cached patch bytes)")
                        if ($reapplyAfterTamper) { [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $reapplyAfterTamper)) }
                        Start-Sleep -Seconds 1
                        $lastStateLine = Get-LastLineLike (Read-Text $outLog) 'STATE GUARD'
                        Check ($lastStateLine -eq $finalStateLine) ("[" + $CaseName + "] final STATE is the patched AFTER value (watchdog pushed the patch back)")
                    } else {
                        Start-Sleep -Seconds 2
                        $lastStateLine = Get-LastLineLike (Read-Text $outLog) 'STATE GUARD'
                        Check ($lastStateLine -eq $beforeState) ("[" + $CaseName + "] without watchdog the redefine overwrite STICKS (comparison evidence)")
                    }
                } else {
                    # No transient revert window: the redefine was intercepted synchronously
                    # by the ClassFileLoadHook reapply layer (observed on HotSpot 17: a
                    # redefine goes through ClassFileLoadHook when the hook is enabled).
                    Start-Sleep -Seconds 2
                    $targetText = Read-Text $outLog
                    $lastStateLine = Get-LastLineLike $targetText 'STATE GUARD'
                    Check ($tamperTextAll -match 'behaviorAfter=\[allow=true limit=42\]') ("[" + $CaseName + "] redefine did not change behavior before the hook replayed the patch (behaviorAfter is still the patched value)")
                    Check ($syncReapply -ge 1) ("[" + $CaseName + "] redefine was intercepted synchronously by patch.reapply (no transient revert; post-tamper reapply count=" + $syncReapply + ")")
                    Write-Info ("[" + $CaseName + "] NOTE: no transient revert window observed. This JVM's RedefineClasses is delivered through ClassFileLoadHook, so the hook reapply intercepted the overwrite. The watchdog fallback branch is only exercised on VMs where a redefine bypasses the hook.")
                    Check ($lastStateLine -eq $finalStateLine) ("[" + $CaseName + "] final STATE is still the patched AFTER value (redefine overwrite neutralised)")
                }
                # In both branches the cached patch bytes must have been replayed at least once.
                $postTamperLines = @(@(Read-Lines $log) | Select-Object -Skip $preTamperCount)
                $reapplyCount = @($postTamperLines | Where-Object { $_ -match 'event=patch\.reapply' }).Count
                Check ($reapplyCount -ge 1) ("[" + $CaseName + "] post-tamper patch.reapply count = " + $reapplyCount)
            }
        }

        # common evidence
        $targetText = Read-Text $outLog
        $stateCount = @($targetText -split "`r?`n" | Where-Object { $_ -like 'STATE GUARD*' }).Count
        Check ($stateCount -ge 5) ("[" + $CaseName + "] target printed repeated STATE GUARD lines (count=" + $stateCount + ")")
        Check (Test-PidAlive $targetPid) ("[" + $CaseName + "] target JVM alive at the end of the case")

        foreach ($ln in @(Read-Lines $log)) {
            if ($ln -match 'event=(agent\.ready|patch\.apply|patch\.reapply|watchdog\.(start|tick|disabled|done)|patch\.reject)') {
                [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $ln))
            }
        }
    } catch {
        # Report launcher/attach exceptions as a clean case failure instead of aborting the
        # whole selftest (restricted sessions can deny Start-Process / the Attach API).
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

# 6.1 retransform overwrite path + watchdog enabled (original M5 case, unchanged semantics)
Invoke-WatchdogCase -CaseName 'retransform-on' `
    -WatchdogMs 500 -TamperMode 'retransform' -TamperBytes 'orig' `
    -UsePatchDir $true -InitialResult 'AFTER'

# 6.2 retransform overwrite path, watchdog disabled (comparison evidence)
Invoke-WatchdogCase -CaseName 'retransform-off' `
    -WatchdogMs 0 -TamperMode 'retransform' -TamperBytes 'orig' `
    -UsePatchDir $true -InitialResult 'AFTER'

# 6.3 redefine control: no patchdir, redefine the *unpatched* class to the *patched* bytes.
#     Proves Instrumentation.redefineClasses really changes behavior in this environment.
Invoke-WatchdogCase -CaseName 'redefine-control' `
    -WatchdogMs 500 -TamperMode 'redefine' -TamperBytes 'patched' `
    -UsePatchDir $false -InitialResult 'BEFORE'

# 6.4 redefine overwrite of an already-patched class, watchdog enabled
Invoke-WatchdogCase -CaseName 'redefine-on' `
    -WatchdogMs 1000 -TamperMode 'redefine' -TamperBytes 'orig' `
    -UsePatchDir $true -InitialResult 'AFTER'

# 6.5 redefine overwrite of an already-patched class, watchdog disabled
#     (isolates the ClassFileLoadHook reapply layer from the watchdog)
Invoke-WatchdogCase -CaseName 'redefine-off' `
    -WatchdogMs 0 -TamperMode 'redefine' -TamperBytes 'orig' `
    -UsePatchDir $true -InitialResult 'AFTER'

# ---------------------------------------------------------------------------
# 7) Summary
# ---------------------------------------------------------------------------
Write-Host ''
Write-Host '=== M5 key log lines ===' -ForegroundColor Cyan
foreach ($ln in $script:KeyLines) { Write-Host $ln }
Write-Host ''
Write-Info ("injection = " + $Injection)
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
