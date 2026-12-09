<#
.SYNOPSIS
  starsword_jvmti M4 jniops end-to-end self-test (plain JDK target JVM + external attach + TSV op file).

.DESCRIPTION
  Verifies the M4 "jniops" feature (JNI field access / method call executor driven by an
  external TSV declaration file). The agent embeds no class names; this test uses neutral
  synthetic fixtures only:

    target class : starsword.selftest.M4TargetMain  (static members + static methods)
    instance class: starsword.selftest.M4Box        (instance field / methods)

  Flow:
    1) check JDK17 and the prebuilt DLL (this script NEVER rebuilds the DLL; if missing it
       fails and points at the native toolchain build script, which the Lead runs);
    2) javac the whole selftest/src tree into a temp dir (falls back to the jniops fixtures
       only if other in-flight sources do not compile; the final acceptance run compiles all);
    3) write the jniops TSV with 17 valid ops (6 kinds) + 1 deliberate failure op;
    4) start M4TargetMain (stdout/stderr redirected to files), wait for READY;
    5) attach from a separate process via AttachMain with
       log=...,sampleprefixes=starsword.selftest.,jniops=...,jnioplayat=N,
       jniopswaitclass=<M4TargetMain>,<M4Box slash form>;
    6) assert agent log events: jniops.config, jniops.start (with wait config),
       jniops.wait.ok (all declared classes already loaded -> tries=1), 17 x jniops.op with
       the expected result= encodings, exactly one jniops.op.fail (classNotFound), jniops.done
       (ok=1 ops=18 okOps=17 failed=1 refs=3 ...), and NO jniops.disabled / jniops.wait.timeout;
    7) assert the target JVM STATE lines: initial (flag=false counter=7 ... box=1) and final
       (flag=true counter=142 big=9000000000 label=hello box=100), proving the JNI writes and
       the instance method call really took effect; target JVM must stay alive (no crash);
    8) second attach round on a fresh target JVM: jniopswaitclass names a class that never
       loads + jniopstries=2,jniopsinterval=100 -> assert jniops.wait.timeout
       (classes=1 tries=2 action=continue) and that the following jniops.op still executes.
    9) third attach round on a fresh target JVM: jniopsrepeat=300,jniopsrepeatcount=3 with
       jnioplayat=1 -> assert 3 x jniops.run (index=0/1/2, monotonically increasing atMs)
       and 3 x jniops.done (run=0/1/2), one per round; the default scenario also asserts
       that without jniopsrepeat there is exactly ONE jniops.run/jniops.done (old behavior).

  Success prints "SS_JYMTI JNIOPS SELFTEST OK" and exits 0; otherwise prints FAIL + list.

.PARAMETER JdkHome
  JDK17 path; default order: this parameter > $env:JDK_HOME > common local JDK17 path > $env:JAVA_HOME.

.PARAMETER DllPath
  starsword_jvmti.dll path; default is the native toolchain output.

.PARAMETER Keep
  Keep the temp directory (classes/logs/console output) for troubleshooting.

.PARAMETER WaitSeconds
  Per-stage wait limit in seconds, default 30.

.PARAMETER JniOpsDelay
  jniops execution delay in seconds (jnioplayat=N), default 2.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-jniops-selftest.ps1 -Keep
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$DllPath = "",
    [switch]$Keep,
    [int]$WaitSeconds = 30,
    [int]$JniOpsDelay = 2
)

$ErrorActionPreference = 'Stop'
$script:Failures = New-Object System.Collections.ArrayList
$script:KeyLines = New-Object System.Collections.ArrayList
$script:CheckCount = 0

function Write-Info([string]$msg) { Write-Host ("[jniops] " + $msg) }
function Write-Ok([string]$msg) { $script:CheckCount++; Write-Host ("[ ok ] " + $msg) }
function Add-Failure([string]$msg) {
    [void]$script:Failures.Add($msg)
    Write-Host ("[FAIL] " + $msg) -ForegroundColor Red
}
function Check([bool]$condition, [string]$msg) {
    if ($condition) { Write-Ok $msg } else { Add-Failure $msg }
}
function Find-Line([string[]]$lines, [string]$pattern) {
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match $pattern) { return $i }
    }
    return -1
}
function Test-LineHas([string]$line, [string]$needle) {
    return ($line.IndexOf($needle, [System.StringComparison]::Ordinal) -ge 0)
}
# Locate one log line by pattern, then require every literal field on it (order-insensitive;
# the agent log field order is an implementation detail, the field presence/values are the contract).
function Assert-LineFields([string[]]$lines, [string]$linePattern, [string[]]$fields, [string]$label) {
    $idx = Find-Line $lines $linePattern
    if ($idx -lt 0) {
        Add-Failure ($label + " (no line matching: " + $linePattern + ")")
        return
    }
    $line = $lines[$idx]
    $missing = @($fields | Where-Object { -not (Test-LineHas $line $_) })
    if ($missing.Count -eq 0) {
        Write-Ok $label
    } else {
        Add-Failure ($label + " (line lacks: " + ($missing -join ', ') + ")")
    }
    [void]$script:KeyLines.Add($line)
}

$selftestDir = $PSScriptRoot
$srcRoot = Join-Path $selftestDir 'src'
$toolchainScript = 'C:\Users\luoxi\AppData\Local\native-toolchain\build-jvmti.ps1'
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
if (-not (Test-Path -LiteralPath $javac)) { Add-Failure "javac not found: $javac" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI JNIOPS SELFTEST FAIL' -ForegroundColor Red; exit 1 }
Write-Info ("JDK17 = " + $jdk)

# ---------------------------------------------------------------------------
# 2) DLL: must be prebuilt by the Lead. This script must NOT rebuild it.
# ---------------------------------------------------------------------------
if (-not $DllPath) { $DllPath = $toolchainDll }
if (-not (Test-Path -LiteralPath $DllPath)) {
    Add-Failure ("DLL not found: " + $DllPath)
    Add-Failure ("build it first (Lead): powershell -NoProfile -ExecutionPolicy Bypass -File `"" + $toolchainScript + "`"")
    Write-Host 'SS_JYMTI JNIOPS SELFTEST FAIL' -ForegroundColor Red
    exit 1
}
$DllPath = (Resolve-Path -LiteralPath $DllPath).Path
$dllInfo = Get-Item -LiteralPath $DllPath
$dllSha = (Get-FileHash -LiteralPath $DllPath -Algorithm SHA256).Hash.ToLower()
Write-Info ("DLL = " + $DllPath + "  size=" + $dllInfo.Length + "  sha256=" + $dllSha)

# ---------------------------------------------------------------------------
# 3) Work dir + compile selftest java sources
# ---------------------------------------------------------------------------
$work = Join-Path $env:TEMP 'starsword_jvmti_jniops'
if ($work -notmatch '^[\x20-\x7E]+$') { $work = 'C:\starsword_jvmti_jniops' }
if (Test-Path -LiteralPath $work) { Remove-Item -LiteralPath $work -Recurse -Force }
$classesDir = Join-Path $work 'classes'
New-Item -ItemType Directory -Force -Path $classesDir | Out-Null
Write-Info ("work = " + $work)

$allSrcs = @(Get-ChildItem -LiteralPath $srcRoot -Recurse -Filter '*.java' -File |
    ForEach-Object { $_.FullName })
Write-Info ("javac " + $allSrcs.Count + " source files (whole selftest/src tree)")
& $javac -encoding UTF-8 -d $classesDir @allSrcs
if ($LASTEXITCODE -ne 0) {
    # Tolerant fallback: while several teammates are editing selftest/src concurrently the
    # whole-tree compile may be temporarily broken. The jniops fixtures must always compile.
    Write-Info 'whole-tree javac failed; retrying with jniops fixtures only'
    $needSrcs = @(
        (Join-Path $srcRoot 'starsword\selftest\AttachMain.java'),
        (Join-Path $srcRoot 'starsword\selftest\M4TargetMain.java'),
        (Join-Path $srcRoot 'starsword\selftest\M4Box.java'))
    & $javac -encoding UTF-8 -d $classesDir @needSrcs
    if ($LASTEXITCODE -ne 0) { Add-Failure "javac failed for jniops fixtures (exit=$LASTEXITCODE)" }
}
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI JNIOPS SELFTEST FAIL' -ForegroundColor Red; exit 1 }

# ---------------------------------------------------------------------------
# 4) jniops TSV declaration (UTF-8, no BOM, TAB separated, no header)
#
# Expected number of ops: 18 (17 valid + 1 deliberate classNotFound failure).
# NOTE: instance ops take a BARE DECIMAL op index in column 2 ("8"), NOT "ref:8";
# "ref:<opIndex>" is only the value/arg encoding of set*field value / call* arg
# (the agent log then shows the instance op as name=ref:8).
# Final target state after the 17 valid ops:
#   flag=true counter=142 big=9000000000 label=hello box=100
#   (counter: set 42 then bump() adds 100; box: setinstancefield 99 then setValue(100))
# ---------------------------------------------------------------------------
$targetClass = 'starsword.selftest.M4TargetMain'
$boxClass = 'starsword.selftest.M4Box'
# jniopswaitclass success case: both target classes are already loaded before attach
# (M4TargetMain is the main class; M4Box is created by its static initializer), so the
# first poll sees them all -> jniops.wait.ok tries=1. The second entry deliberately uses
# the slash form to also cover the dot/slash normalization inside the agent.
$waitClasses = "$targetClass,starsword/selftest/M4Box"
$opsFile = Join-Path $work 'jniops.tsv'
$tsv = @(
    "getstaticfield`t$targetClass`tflag`tZ",
    "setstaticfield`t$targetClass`tflag`tZ`tbool:true",
    "getstaticfield`t$targetClass`tcounter`tI",
    "setstaticfield`t$targetClass`tcounter`tI`tint:42",
    "getstaticfield`t$targetClass`tbig`tJ",
    "setstaticfield`t$targetClass`tbig`tJ`tlong:9000000000",
    "getstaticfield`t$targetClass`tlabel`tLjava/lang/String;",
    "setstaticfield`t$targetClass`tlabel`tLjava/lang/String;`tstring:hello",
    "getstaticfield`t$targetClass`tbox`tLstarsword/selftest/M4Box;",
    "getinstancefield`t8`tvalue`tI",
    "setinstancefield`t8`tvalue`tI`tint:99",
    "callstatic`t$targetClass`tadd`t(II)I`tint:3`tint:4",
    "callstatic`t$targetClass`tgreet`t(Ljava/lang/String;)Ljava/lang/String;`tstring:world",
    "callstatic`t$targetClass`tbump`t()I",
    "callinstance`t8`tgetValue`t()I",
    "callinstance`t8`tsetValue`t(I)V`tint:100",
    "callinstance`t8`tgetValue`t()I",
    "getstaticfield`tstarsword.selftest.NoSuchClass`twhatever`tI"
)
[System.IO.File]::WriteAllText($opsFile, (($tsv -join "`n") + "`n"),
    (New-Object System.Text.UTF8Encoding($false)))
$opsCount = $tsv.Count
$okOpsCount = $tsv.Count - 1
Check ($opsCount -eq 18) ("jniops TSV written with " + $opsCount + " ops (17 valid + 1 deliberate failure)")

$opCases = @(
    @{ Seq = 0;  Op = 'getstaticfield';   Name = $targetClass; Member = 'flag';     Desc = 'Z';   Result = 'bool:false' },
    @{ Seq = 1;  Op = 'setstaticfield';   Name = $targetClass; Member = 'flag';     Desc = 'Z';   Result = 'none' },
    @{ Seq = 2;  Op = 'getstaticfield';   Name = $targetClass; Member = 'counter';  Desc = 'I';   Result = 'int:7' },
    @{ Seq = 3;  Op = 'setstaticfield';   Name = $targetClass; Member = 'counter';  Desc = 'I';   Result = 'none' },
    @{ Seq = 4;  Op = 'getstaticfield';   Name = $targetClass; Member = 'big';      Desc = 'J';   Result = 'long:1' },
    @{ Seq = 5;  Op = 'setstaticfield';   Name = $targetClass; Member = 'big';      Desc = 'J';   Result = 'none' },
    @{ Seq = 6;  Op = 'getstaticfield';   Name = $targetClass; Member = 'label';    Desc = 'Ljava/lang/String;'; Result = 'string:start' },
    @{ Seq = 7;  Op = 'setstaticfield';   Name = $targetClass; Member = 'label';    Desc = 'Ljava/lang/String;'; Result = 'none' },
    @{ Seq = 8;  Op = 'getstaticfield';   Name = $targetClass; Member = 'box';      Desc = 'Lstarsword/selftest/M4Box;'; Result = ('object:' + $boxClass) },
    @{ Seq = 9;  Op = 'getinstancefield'; Name = 'ref:8';      Member = 'value';    Desc = 'I';   Result = 'int:1' },
    @{ Seq = 10; Op = 'setinstancefield'; Name = 'ref:8';      Member = 'value';    Desc = 'I';   Result = 'none' },
    @{ Seq = 11; Op = 'callstatic';       Name = $targetClass; Member = 'add';      Desc = '(II)I'; Result = 'int:7' },
    @{ Seq = 12; Op = 'callstatic';       Name = $targetClass; Member = 'greet';    Desc = '(Ljava/lang/String;)Ljava/lang/String;'; Result = 'string:hi world' },
    @{ Seq = 13; Op = 'callstatic';       Name = $targetClass; Member = 'bump';     Desc = '()I';  Result = 'int:142' },
    @{ Seq = 14; Op = 'callinstance';     Name = 'ref:8';      Member = 'getValue'; Desc = '()I'; Result = 'int:99' },
    @{ Seq = 15; Op = 'callinstance';     Name = 'ref:8';      Member = 'setValue'; Desc = '(I)V'; Result = 'none' },
    @{ Seq = 16; Op = 'callinstance';     Name = 'ref:8';      Member = 'getValue'; Desc = '()I'; Result = 'int:100' }
)

$initialState = 'STATE flag=false counter=7 big=1 label=start box=1'
$finalState = 'STATE flag=true counter=142 big=9000000000 label=hello box=100'

# ---------------------------------------------------------------------------
# 5) Start target JVM (waits for marker; then prints STATE every 200 ms)
# ---------------------------------------------------------------------------
$marker = Join-Path $work 'go.m4'
$agentLog = Join-Path $work 'agent.log'
$targetOut = Join-Path $work 'target.out.log'
$targetErr = Join-Path $work 'target.err.log'
$targetRunSeconds = 90
$options = ("log=$agentLog,sampleprefixes=starsword.selftest.,jniops=$opsFile,jnioplayat=$JniOpsDelay," +
            "jniopswaitclass=$waitClasses,maxPerClass=5,maxTotal=5000")

$target = $null
try {
    Write-Info ("starting target JVM: M4TargetMain " + $marker + " " + $targetRunSeconds)
    $target = Start-Process -FilePath $java `
        -ArgumentList @('-cp', $classesDir, 'starsword.selftest.M4TargetMain', $marker, "$targetRunSeconds") `
        -RedirectStandardOutput $targetOut -RedirectStandardError $targetErr `
        -WindowStyle Hidden -PassThru
    Write-Info ("target JVM pid=" + $target.Id)

    $deadline = (Get-Date).AddSeconds($WaitSeconds)
    $ready = $false
    while ((Get-Date) -lt $deadline) {
        if ($target.HasExited) { break }
        if (Test-Path -LiteralPath $targetOut) {
            $txt = Get-Content -LiteralPath $targetOut -Raw -ErrorAction SilentlyContinue
            if ($txt -and $txt -match 'READY') { $ready = $true; break }
        }
        Start-Sleep -Milliseconds 100
    }
    Check $ready 'target JVM printed READY'
    if (-not $ready) {
        if (Test-Path -LiteralPath $targetErr) { Write-Host (Get-Content -LiteralPath $targetErr -Raw) -ForegroundColor Red }
        throw 'target JVM not ready'
    }
    $readyText = Get-Content -LiteralPath $targetOut -Raw
    Check ($readyText -match 'PID=[1-9][0-9]*') 'target JVM printed PID'

    # Let the target enter its STATE loop BEFORE attach, so pre-write STATE lines exist.
    [System.IO.File]::WriteAllText($marker, 'go')
    Start-Sleep -Milliseconds 300

    # -----------------------------------------------------------------------
    # 6) External attach (separate process, loadAgentPath)
    # -----------------------------------------------------------------------
    $attachOut = Join-Path $work 'attach.out.log'
    $attachErr = Join-Path $work 'attach.err.log'
    Write-Info 'attaching agent from external process (AttachMain)'
    $attach = Start-Process -FilePath $java `
        -ArgumentList @('-cp', $classesDir, 'starsword.selftest.AttachMain', "$($target.Id)", $DllPath, $options) `
        -RedirectStandardOutput $attachOut -RedirectStandardError $attachErr `
        -WindowStyle Hidden -PassThru -Wait
    $attachText = ''
    if (Test-Path -LiteralPath $attachOut) { $attachText = Get-Content -LiteralPath $attachOut -Raw }
    Check ($attach.ExitCode -eq 0 -and $attachText -match 'ATTACH OK') 'external process loadAgentPath attach succeeded (ATTACH OK)'
    if ($attach.ExitCode -ne 0) {
        if (Test-Path -LiteralPath $attachErr) { Write-Host (Get-Content -LiteralPath $attachErr -Raw) -ForegroundColor Yellow }
        throw 'attach failed'
    }

    # -----------------------------------------------------------------------
    # 7) Wait for jniops.done in the agent log (delay = JniOpsDelay seconds)
    # -----------------------------------------------------------------------
    $deadline = (Get-Date).AddSeconds($WaitSeconds)
    $doneSeen = $false
    while ((Get-Date) -lt $deadline) {
        if (Test-Path -LiteralPath $agentLog) {
            $t = Get-Content -LiteralPath $agentLog -Raw -ErrorAction SilentlyContinue
            if ($t -and $t -match 'event=jniops\.done') { $doneSeen = $true; break }
        }
        if ($target.HasExited) { break }
        Start-Sleep -Milliseconds 100
    }
    Check $doneSeen 'agent log contains jniops.done'

    # -----------------------------------------------------------------------
    # 8) Wait for the target STATE to reflect all JNI writes
    # -----------------------------------------------------------------------
    $deadline = (Get-Date).AddSeconds($WaitSeconds)
    $finalSeen = $false
    while ((Get-Date) -lt $deadline) {
        if (Test-Path -LiteralPath $targetOut) {
            $t = Get-Content -LiteralPath $targetOut -Raw -ErrorAction SilentlyContinue
            if ($t -and (Test-LineHas $t $finalState)) { $finalSeen = $true; break }
        }
        if ($target.HasExited) { break }
        Start-Sleep -Milliseconds 100
    }
    Check $finalSeen ('target STATE reflects all JNI writes: ' + $finalState)
    Check (-not $target.HasExited) 'target JVM still alive after jniops (no crash)'

    # -----------------------------------------------------------------------
    # 9) Assertions on target stdout
    # -----------------------------------------------------------------------
    $targetText = ''
    if (Test-Path -LiteralPath $targetOut) { $targetText = Get-Content -LiteralPath $targetOut -Raw }
    Check (Test-LineHas $targetText $initialState) ('target printed initial STATE (pre-JNI values): ' + $initialState)
    if (Test-LineHas $targetText $finalState) {
        $finalLine = @($targetText -split "`r?`n" | Where-Object { Test-LineHas $_ $finalState } | Select-Object -Last 1)
        [void]$script:KeyLines.Add(('target: ' + $finalLine[0]))
    }

    # -----------------------------------------------------------------------
    # 10) Assertions on the agent log
    # -----------------------------------------------------------------------
    if (-not (Test-Path -LiteralPath $agentLog)) {
        Add-Failure "agent log does not exist: $agentLog"
    } else {
        $lines = @(Get-Content -LiteralPath $agentLog)
        Write-Info ("agent log lines = " + $lines.Count)

        Assert-LineFields $lines 'event=jniops\.config' @("ops=$opsCount", "delay=$JniOpsDelay", 'jniops.tsv', 'skipped=0') 'jniops.config declares file/ops/delay (skipped=0)'
        Assert-LineFields $lines 'event=jniops\.start' @("delay=$JniOpsDelay", "ops=$opsCount",
            'waitClasses=2', 'tries=0', 'intervalMs=1000') 'jniops.start (delay + ops + waitClasses/tries/intervalMs)'
        Assert-LineFields $lines 'event=jniops\.start' @('repeatMs=0', 'repeatCount=1') 'jniops.start repeatMs=0 repeatCount=1 (repeat disabled by default)'

        # Default single-round behavior (no jniopsrepeat): exactly one jniops.run / jniops.done.
        $runLines = @($lines | Where-Object { $_ -match 'event=jniops\.run ' })
        Check ($runLines.Count -eq 1) ("default single-round: exactly one jniops.run (actual " + $runLines.Count + ")")
        Assert-LineFields $lines 'event=jniops\.run ' @('index=0', 'atMs=') 'default single-round: jniops.run index=0 atMs=<n>'
        $doneLines = @($lines | Where-Object { $_ -match 'event=jniops\.done' })
        Check ($doneLines.Count -eq 1) ("default single-round: exactly one jniops.done (actual " + $doneLines.Count + ")")

        # Wait classes (success path): all loaded -> jniops.wait.ok before the first op line.
        Assert-LineFields $lines 'event=jniops\.wait\.ok' @('classes=2', 'tries=1', 'elapsedMs=') 'jniops.wait.ok classes=2 tries=1 (all wait classes already loaded)'
        $waitIdx = Find-Line $lines 'event=jniops\.wait\.ok'
        $firstOpIdx = Find-Line $lines 'event=jniops\.op .*\bseq=0\b'
        Check ($waitIdx -ge 0 -and $firstOpIdx -ge 0 -and $waitIdx -lt $firstOpIdx) 'jniops.wait.ok logged before the first jniops.op'
        $waitTimeoutLines = @($lines | Where-Object { $_ -match 'event=jniops\.wait\.timeout' })
        Check ($waitTimeoutLines.Count -eq 0) 'no jniops.wait.timeout in the success scenario'

        $disabledLines = @($lines | Where-Object { $_ -match 'event=jniops\.disabled' })
        Check ($disabledLines.Count -eq 0) 'no jniops.disabled line (jniops was actually enabled)'

        # 17 successful ops: seq + op + name + member + desc + result all as declared.
        foreach ($oc in $opCases) {
            $idx = Find-Line $lines ('event=jniops\.op .*\bseq=' + $oc.Seq + '\b')
            $label = ('jniops.op seq=' + $oc.Seq + ' ' + $oc.Op + ' ' + $oc.Member + ' -> ' + $oc.Result)
            if ($idx -lt 0) {
                Add-Failure ($label + " (op line missing)")
                continue
            }
            $line = $lines[$idx]
            $want = @(
                ('op=' + $oc.Op),
                ('name=' + $oc.Name),
                ('member=' + $oc.Member),
                ('desc=' + $oc.Desc),
                ('result=' + $oc.Result))
            $missing = @($want | Where-Object { -not (Test-LineHas $line $_) })
            if ($missing.Count -eq 0) {
                Write-Ok $label
            } else {
                Add-Failure ($label + " (line lacks: " + ($missing -join ', ') + ")")
            }
            [void]$script:KeyLines.Add($line)
        }

        # Exactly one deliberate failure (bad class name -> classNotFound).
        $failLines = @($lines | Where-Object { $_ -match 'event=jniops\.op\.fail ' })
        Check ($failLines.Count -eq 1) ("exactly one jniops.op.fail line (actual " + $failLines.Count + ")")
        Assert-LineFields $lines 'event=jniops\.op\.fail .*\bseq=17\b' @(
            'op=getstaticfield', 'name=starsword.selftest.NoSuchClass', 'member=whatever', 'desc=I',
            'reason=classNotFound') 'jniops.op.fail seq=17 reason=classNotFound'

        $opLines = @($lines | Where-Object { $_ -match 'event=jniops\.op ' })
        Check ($opLines.Count -eq $okOpsCount) ("jniops.op lines = " + $okOpsCount + " (actual " + $opLines.Count + ")")

        Assert-LineFields $lines 'event=jniops\.done' @(
            'ok=1',
            "ops=$opsCount",
            "okOps=$okOpsCount",
            'failed=1',
            'refs=3',
            'loadedTotal=',
            'run=0') 'jniops.done ok=1 ops=18 okOps=17 failed=1 refs=3 loadedTotal run=0'

        Write-Host ''
        Write-Host '=== M4 jniops key log lines ===' -ForegroundColor Cyan
        foreach ($line in $script:KeyLines) { Write-Host $line }
        Write-Host ''
    }
} catch {
    Write-Info ("aborted early: " + $_.Exception.Message)
} finally {
    if ($target -and -not $target.HasExited) {
        try { Stop-Process -Id $target.Id -Force -ErrorAction SilentlyContinue } catch { }
    }
}

# ---------------------------------------------------------------------------
# 11) Second attach round: jniopswaitclass timeout -> action=continue
#
# Start a fresh target JVM (no repeated attach into the same process) and wait for a class
# that never loads:
#   jniopswaitclass=starsword.selftest.M4NeverLoadedClass,jniopstries=2,jniopsinterval=100
# -> after two polls the wait times out (tries*interval = 200ms budget):
#    jniops.wait.timeout classes=1 tries=2 action=continue; the following ops still run
#    (the op target here is the already-loaded M4TargetMain, so jniops.op succeeds normally),
#    proving a wait timeout does not abort the whole jniops batch.
# ---------------------------------------------------------------------------
$waitTimeoutLog = Join-Path $work 'agent-wait-timeout.log'
$waitTimeoutOut = Join-Path $work 'target-wait.out.log'
$waitTimeoutErr = Join-Path $work 'target-wait.err.log'
$waitTimeoutMarker = Join-Path $work 'go.wait'
$waitTimeoutTs = Join-Path $work 'jniops-wait-timeout.tsv'
$waitMissingClass = 'starsword.selftest.M4NeverLoadedClass'
[System.IO.File]::WriteAllText($waitTimeoutTs, ("getstaticfield`t$targetClass`tflag`tZ`n"),
    (New-Object System.Text.UTF8Encoding($false)))
$waitTimeoutOptions = ("log=$waitTimeoutLog,sampleprefixes=starsword.selftest.,jniops=$waitTimeoutTs," +
                       "jnioplayat=1,jniopswaitclass=$waitMissingClass,jniopstries=2,jniopsinterval=100," +
                       "maxPerClass=5,maxTotal=2000")
$timeoutTarget = $null
try {
    Write-Info 'starting second target JVM for jniopswaitclass timeout scenario'
    $timeoutTarget = Start-Process -FilePath $java `
        -ArgumentList @('-cp', $classesDir, 'starsword.selftest.M4TargetMain', $waitTimeoutMarker, '60') `
        -RedirectStandardOutput $waitTimeoutOut -RedirectStandardError $waitTimeoutErr `
        -WindowStyle Hidden -PassThru
    Write-Info ("timeout scenario target JVM pid=" + $timeoutTarget.Id)

    $deadline = (Get-Date).AddSeconds($WaitSeconds)
    $ready2 = $false
    while ((Get-Date) -lt $deadline) {
        if ($timeoutTarget.HasExited) { break }
        if (Test-Path -LiteralPath $waitTimeoutOut) {
            $txt = Get-Content -LiteralPath $waitTimeoutOut -Raw -ErrorAction SilentlyContinue
            if ($txt -and $txt -match 'READY') { $ready2 = $true; break }
        }
        Start-Sleep -Milliseconds 100
    }
    Check $ready2 'timeout scenario: target JVM printed READY'
    if (-not $ready2) { throw 'second target JVM not ready' }
    [System.IO.File]::WriteAllText($waitTimeoutMarker, 'go')
    Start-Sleep -Milliseconds 300

    $attach2Out = Join-Path $work 'attach-wait.out.log'
    $attach2Err = Join-Path $work 'attach-wait.err.log'
    $attach2 = Start-Process -FilePath $java `
        -ArgumentList @('-cp', $classesDir, 'starsword.selftest.AttachMain', "$($timeoutTarget.Id)", $DllPath, $waitTimeoutOptions) `
        -RedirectStandardOutput $attach2Out -RedirectStandardError $attach2Err `
        -WindowStyle Hidden -PassThru -Wait
    $attach2Text = ''
    if (Test-Path -LiteralPath $attach2Out) { $attach2Text = Get-Content -LiteralPath $attach2Out -Raw }
    Check ($attach2.ExitCode -eq 0 -and $attach2Text -match 'ATTACH OK') 'timeout scenario: external loadAgentPath attach succeeded (ATTACH OK)'

    $deadline = (Get-Date).AddSeconds($WaitSeconds)
    $done2 = $false
    while ((Get-Date) -lt $deadline) {
        if (Test-Path -LiteralPath $waitTimeoutLog) {
            $t = Get-Content -LiteralPath $waitTimeoutLog -Raw -ErrorAction SilentlyContinue
            if ($t -and $t -match 'event=jniops\.done') { $done2 = $true; break }
        }
        if ($timeoutTarget.HasExited) { break }
        Start-Sleep -Milliseconds 100
    }
    Check $done2 'timeout scenario: agent log contains jniops.done'
    Check (-not $timeoutTarget.HasExited) 'timeout scenario: target JVM still alive (no crash)'

    if (-not (Test-Path -LiteralPath $waitTimeoutLog)) {
        Add-Failure "timeout scenario: agent log does not exist: $waitTimeoutLog"
    } else {
        $lines2 = @(Get-Content -LiteralPath $waitTimeoutLog)
        Write-Info ("timeout scenario agent log lines = " + $lines2.Count)

        Assert-LineFields $lines2 'event=jniops\.start' @(
            'delay=1', 'ops=1', 'waitClasses=1', 'tries=2', 'intervalMs=100') 'timeout scenario: jniops.start (wait config reflected)'
        Assert-LineFields $lines2 'event=jniops\.wait\.timeout' @(
            'classes=1', 'tries=2', 'elapsedMs=', 'action=continue') 'jniops.wait.timeout classes=1 tries=2 action=continue'
        $waitOk2 = @($lines2 | Where-Object { $_ -match 'event=jniops\.wait\.ok' })
        Check ($waitOk2.Count -eq 0) 'timeout scenario: no jniops.wait.ok (class never loaded)'
        Assert-LineFields $lines2 'event=jniops\.op .*\bseq=0\b' @(
            'op=getstaticfield', "name=$targetClass", 'member=flag', 'desc=Z',
            'result=bool:false') 'timeout scenario: jniops.op still executes after wait timeout'
        $opFail2 = @($lines2 | Where-Object { $_ -match 'event=jniops\.op\.fail' })
        Check ($opFail2.Count -eq 0) 'timeout scenario: no jniops.op.fail (op target class was loaded)'
        Assert-LineFields $lines2 'event=jniops\.done' @(
            'ok=1', 'ops=1', 'okOps=1', 'failed=0') 'timeout scenario: jniops.done ok=1 ops=1 okOps=1 failed=0'

        Write-Host ''
        Write-Host '=== M4 jniops wait-timeout key log lines ===' -ForegroundColor Cyan
        $key2 = @($lines2 | Where-Object { $_ -match 'event=jniops\.(start|wait\.|op |done)' })
        foreach ($line in $key2) { Write-Host $line }
        Write-Host ''
    }
} catch {
    Write-Info ("timeout scenario aborted early: " + $_.Exception.Message)
} finally {
    if ($timeoutTarget -and -not $timeoutTarget.HasExited) {
        try { Stop-Process -Id $timeoutTarget.Id -Force -ErrorAction SilentlyContinue } catch { }
    }
}

# ---------------------------------------------------------------------------
# 11.5) Third attach round: multi-snapshot (jniopsrepeat / jniopsrepeatcount)
#
# Fresh target JVM + one attach with jnioplayat=1, jniopsrepeat=300, jniopsrepeatcount=3:
#   - exactly 3 x jniops.run (index=0/1/2) with monotonically increasing atMs (ms since attach);
#   - exactly 3 x jniops.done (run=0/1/2), one per round; each round runs the same 2 ops;
#   - target JVM stays alive, no jniops.op.fail, no jniops.disabled.
# This proves "multiple identity snapshots inside one attach" (E2'' +2/+4/+6s style).
# ---------------------------------------------------------------------------
$repeatLog = Join-Path $work 'agent-repeat.log'
$repeatOut = Join-Path $work 'target-repeat.out.log'
$repeatErr = Join-Path $work 'target-repeat.err.log'
$repeatMarker = Join-Path $work 'go.repeat'
$repeatTs = Join-Path $work 'jniops-repeat.tsv'
$repeatCountWant = 3
$repeatMsWant = 300
$repeatTsv = @(
    "getstaticfield`t$targetClass`tflag`tZ",
    "callstatic`t$targetClass`tadd`t(II)I`tint:3`tint:4"
)
[System.IO.File]::WriteAllText($repeatTs, (($repeatTsv -join "`n") + "`n"),
    (New-Object System.Text.UTF8Encoding($false)))
$repeatOptions = ("log=$repeatLog,sampleprefixes=starsword.selftest.,jniops=$repeatTs," +
                  "jnioplayat=1,jniopsrepeat=$repeatMsWant,jniopsrepeatcount=$repeatCountWant," +
                  "maxPerClass=5,maxTotal=2000")
$repeatTarget = $null
try {
    Write-Info 'starting third target JVM for jniopsrepeat (multi-snapshot) scenario'
    $repeatTarget = Start-Process -FilePath $java `
        -ArgumentList @('-cp', $classesDir, 'starsword.selftest.M4TargetMain', $repeatMarker, '60') `
        -RedirectStandardOutput $repeatOut -RedirectStandardError $repeatErr `
        -WindowStyle Hidden -PassThru
    Write-Info ("repeat scenario target JVM pid=" + $repeatTarget.Id)

    $deadline = (Get-Date).AddSeconds($WaitSeconds)
    $ready3 = $false
    while ((Get-Date) -lt $deadline) {
        if ($repeatTarget.HasExited) { break }
        if (Test-Path -LiteralPath $repeatOut) {
            $txt = Get-Content -LiteralPath $repeatOut -Raw -ErrorAction SilentlyContinue
            if ($txt -and $txt -match 'READY') { $ready3 = $true; break }
        }
        Start-Sleep -Milliseconds 100
    }
    Check $ready3 'repeat scenario: target JVM printed READY'
    if (-not $ready3) { throw 'third target JVM not ready' }
    [System.IO.File]::WriteAllText($repeatMarker, 'go')
    Start-Sleep -Milliseconds 300

    $attach3Out = Join-Path $work 'attach-repeat.out.log'
    $attach3Err = Join-Path $work 'attach-repeat.err.log'
    $attach3 = Start-Process -FilePath $java `
        -ArgumentList @('-cp', $classesDir, 'starsword.selftest.AttachMain', "$($repeatTarget.Id)", $DllPath, $repeatOptions) `
        -RedirectStandardOutput $attach3Out -RedirectStandardError $attach3Err `
        -WindowStyle Hidden -PassThru -Wait
    $attach3Text = ''
    if (Test-Path -LiteralPath $attach3Out) { $attach3Text = Get-Content -LiteralPath $attach3Out -Raw }
    Check ($attach3.ExitCode -eq 0 -and $attach3Text -match 'ATTACH OK') 'repeat scenario: external loadAgentPath attach succeeded (ATTACH OK)'

    # Wait until all expected rounds finished (done lines == repeatcount).
    $deadline = (Get-Date).AddSeconds($WaitSeconds)
    $repeatDone = $false
    while ((Get-Date) -lt $deadline) {
        if (Test-Path -LiteralPath $repeatLog) {
            $t = Get-Content -LiteralPath $repeatLog -Raw -ErrorAction SilentlyContinue
            if ($t -and ([regex]::Matches($t, 'event=jniops\.done')).Count -ge $repeatCountWant) {
                $repeatDone = $true
                break
            }
        }
        if ($repeatTarget.HasExited) { break }
        Start-Sleep -Milliseconds 100
    }
    Check $repeatDone ("repeat scenario: agent log contains " + $repeatCountWant + " x jniops.done")

    if (-not (Test-Path -LiteralPath $repeatLog)) {
        Add-Failure "repeat scenario: agent log does not exist: $repeatLog"
    } else {
        $lines3 = @(Get-Content -LiteralPath $repeatLog)
        Write-Info ("repeat scenario agent log lines = " + $lines3.Count)

        Assert-LineFields $lines3 'event=jniops\.start' @(
            'delay=1', 'ops=2', "repeatMs=$repeatMsWant", "repeatCount=$repeatCountWant") 'repeat scenario: jniops.start reflects repeatMs/repeatCount'

        $runLines3 = @($lines3 | Where-Object { $_ -match 'event=jniops\.run ' })
        Check ($runLines3.Count -eq $repeatCountWant) ("repeat scenario: jniops.run lines = " + $repeatCountWant + " (actual " + $runLines3.Count + ")")

        for ($ri = 0; $ri -lt $repeatCountWant; $ri++) {
            Assert-LineFields $lines3 ('event=jniops\.run .*\bindex=' + $ri + '\b') @(
                "index=$ri", 'atMs=') ("repeat scenario: jniops.run index=$ri atMs=<n>")
        }

        $runMs = @()
        foreach ($rl in $runLines3) {
            $m = [regex]::Match($rl, 'atMs=(\d+)')
            if ($m.Success) { $runMs += [long]$m.Groups[1].Value }
        }
        $increasing = ($runMs.Count -eq $repeatCountWant)
        for ($ri = 1; $ri -lt $runMs.Count; $ri++) {
            if ($runMs[$ri] -le $runMs[$ri - 1]) { $increasing = $false }
        }
        Check $increasing ("repeat scenario: jniops.run atMs strictly increasing (" + ($runMs -join ',') + ")")

        $doneLines3 = @($lines3 | Where-Object { $_ -match 'event=jniops\.done' })
        Check ($doneLines3.Count -eq $repeatCountWant) ("repeat scenario: jniops.done lines = " + $repeatCountWant + " (actual " + $doneLines3.Count + ")")
        for ($ri = 0; $ri -lt $repeatCountWant; $ri++) {
            Assert-LineFields $lines3 ('event=jniops\.done .*\brun=' + $ri + '\b') @(
                'ok=1', 'ops=2', 'okOps=2', 'failed=0', "run=$ri") ("repeat scenario: jniops.done run=$ri ok=1 ops=2 okOps=2 failed=0")
        }

        $opLines3 = @($lines3 | Where-Object { $_ -match 'event=jniops\.op ' })
        Check ($opLines3.Count -eq ($repeatCountWant * 2)) ("repeat scenario: jniops.op lines = " + ($repeatCountWant * 2) + " (actual " + $opLines3.Count + ")")
        $opFail3 = @($lines3 | Where-Object { $_ -match 'event=jniops\.op\.fail' })
        Check ($opFail3.Count -eq 0) 'repeat scenario: no jniops.op.fail (all rounds succeeded)'
        $disabled3 = @($lines3 | Where-Object { $_ -match 'event=jniops\.disabled' })
        Check ($disabled3.Count -eq 0) 'repeat scenario: no jniops.disabled line'
        Check (-not $repeatTarget.HasExited) 'repeat scenario: target JVM still alive (no crash)'

        Write-Host ''
        Write-Host '=== M4 jniops multi-snapshot (jniopsrepeat) key log lines ===' -ForegroundColor Cyan
        $key3 = @($lines3 | Where-Object { $_ -match 'event=jniops\.(start|run|op |done)' } |
            Select-Object -First 24)
        foreach ($line in $key3) { Write-Host $line }
        Write-Host ''
    }
} catch {
    Write-Info ("repeat scenario aborted early: " + $_.Exception.Message)
} finally {
    if ($repeatTarget -and -not $repeatTarget.HasExited) {
        try { Stop-Process -Id $repeatTarget.Id -Force -ErrorAction SilentlyContinue } catch { }
    }
}

# ---------------------------------------------------------------------------
# 12) Summary
# ---------------------------------------------------------------------------
Write-Info ("work = " + $work)
if ($script:Failures.Count -eq 0) {
    if ($Keep) {
        Write-Info ("kept temp directory: " + $work)
    } else {
        Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
    }
    Write-Host ''
    Write-Host ("JNIOPS end-to-end passed: " + $script:CheckCount + " checks, 0 failures") -ForegroundColor Green
    Write-Host 'SS_JYMTI JNIOPS SELFTEST OK'
    exit 0
} else {
    Write-Host ''
    Write-Host ("JNIOPS end-to-end failed: " + $script:CheckCount + " checks, " + $script:Failures.Count + " failures") -ForegroundColor Red
    foreach ($f in $script:Failures) { Write-Host ("  - " + $f) -ForegroundColor Red }
    Write-Host ("temp directory (kept for troubleshooting): " + $work)
    Write-Host 'SS_JYMTI JNIOPS SELFTEST FAIL'
    exit 1
}
