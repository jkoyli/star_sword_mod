<#
.SYNOPSIS
  B-segment nativecmd file-based command channel self test (pure JVM, no game).

.DESCRIPTION
  Builds the JVMTI DLL with CMake + Ninja from the local native toolchain, then starts
  a fixture JVM with:

    -agentpath:<dll>=nativecmd=<tmp>,nativecmdms=50,nativecmdspec=...,deathtrap=0,log=...

  The fixture drives the documented on-disk protocol and asserts:
    * status                    -> ok=1 (+ stat/cache line)
    * hollow <target>           -> target method becomes a default-returning no-op
    * restore <target>          -> original behaviour is back
    * wrong pid header          -> whole file rejected, reason=pid-mismatch
    * hollow java.lang.String   -> rejected, reason=platform-class
    * one good + one bad class  -> good succeeds, bad fails, per-class isolation
    * every <seq>.res.tsv is parseable (pid/seq/cmd/ok/count/done/failed/reason/ms/class)

  Assertions read the fixture stdout, the result files and the native agent log
  (nativecmd.begin / nativecmd.done / nativecmd.skip / nativecmd.summary).

.PARAMETER JdkHome
  JDK17 path. Default: -JdkHome > JDK_HOME > known local JDK17 > JAVA_HOME.

.PARAMETER DllPath
  Use an existing DLL instead of building one.

.PARAMETER BuildDir
  CMake build directory. Default: <repo>\native\starsword_jvmti\build-nativecmd.

.PARAMETER NoBuild
  Do not run CMake; require DllPath or an existing build output.

.PARAMETER Keep
  Keep the temp working directory on success.

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\run-nativecmd-selftest.ps1
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$DllPath = "",
    [string]$BuildDir = "",
    [switch]$NoBuild,
    [switch]$Keep
)

$ErrorActionPreference = 'Stop'
$script:Checks = 0
$script:Failures = New-Object System.Collections.ArrayList

function Write-Info([string]$msg) { Write-Host ("[nativecmd] " + $msg) }
function Write-Ok([string]$msg) {
    $script:Checks++
    Write-Host ("[ ok ] " + $msg)
}
function Add-Failure([string]$msg) {
    [void]$script:Failures.Add($msg)
    Write-Host ("[FAIL] " + $msg) -ForegroundColor Red
}
function Check([bool]$condition, [string]$msg) {
    if ($condition) { Write-Ok $msg } else { Add-Failure $msg }
}

function Find-Jdk17([string]$explicit) {
    $candidates = @()
    if ($explicit) { $candidates += $explicit }
    if ($env:JDK_HOME) { $candidates += $env:JDK_HOME }
    $candidates += 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    foreach ($candidate in $candidates) {
        if ($candidate -and (Test-Path (Join-Path $candidate 'bin\javac.exe'))) {
            return $candidate
        }
    }
    throw 'JDK 17 not found. Pass -JdkHome.'
}

$selfDir = Split-Path -Parent $MyInvocation.MyCommand.Path
$srcDir = Split-Path -Parent $selfDir
$repo = Split-Path -Parent (Split-Path -Parent $srcDir)
$fixtureSrc = Join-Path $selfDir 'src\starsword\selftest'

$jdk = Find-Jdk17 $JdkHome
Write-Info ("JDK = " + $jdk)

if (-not $BuildDir) {
    $BuildDir = Join-Path $srcDir 'build-nativecmd'
}

# ---- 1) DLL: explicit path wins, otherwise CMake + Ninja -------------------
if (-not $DllPath) {
    if (-not $NoBuild) {
        $tool = Join-Path $env:LOCALAPPDATA 'native-toolchain'
        $cmake = Join-Path $tool 'msys2\mingw64\bin\cmake.exe'
        $ninja = Join-Path $tool 'msys2\mingw64\bin\ninja.exe'
        if (-not (Test-Path -LiteralPath $cmake)) {
            throw "native toolchain missing: $cmake"
        }
        if (-not (Test-Path -LiteralPath $ninja)) {
            throw "native toolchain missing: $ninja"
        }
        . (Join-Path $tool 'env.ps1') | Out-Null
        Write-Info "building DLL with CMake + Ninja ..."
        & $cmake -S $srcDir -B $BuildDir -G Ninja "-DSS_JDK_HOME=$($jdk -replace '\\','/')"
        if ($LASTEXITCODE -ne 0) { throw "cmake configure failed ($LASTEXITCODE)" }
        & $cmake --build $BuildDir
        if ($LASTEXITCODE -ne 0) { throw "cmake build failed ($LASTEXITCODE)" }
    }
    $DllPath = Join-Path $BuildDir 'starsword_jvmti.dll'
}
if (-not (Test-Path -LiteralPath $DllPath)) {
    throw "native DLL not found: $DllPath"
}
Check (Test-Path -LiteralPath $DllPath) ("native DLL exists: " + $DllPath)
Write-Info ("DLL = " + $DllPath + " (" + (Get-Item -LiteralPath $DllPath).Length + " bytes)")

# ---- 2) temp workspace + fixture compile -----------------------------------
$work = Join-Path $env:TEMP ("ss-nativecmd-" + (Get-Date -Format 'yyyyMMdd-HHmmss') + '-' + $PID)
$cmdDir = Join-Path $work 'nativecmd'
$classes = Join-Path $work 'classes'
New-Item -ItemType Directory -Force -Path $cmdDir | Out-Null
New-Item -ItemType Directory -Force -Path $classes | Out-Null
Write-Info ("work = " + $work)

$javac = Join-Path $jdk 'bin\javac.exe'
$javacLog = Join-Path $work 'javac.txt'
$sources = @('NCTarget.java', 'NCObserver.java', 'NCHolder.java', 'NCMain.java',
    'NCSleepMain.java') |
    ForEach-Object { Join-Path $fixtureSrc $_ }
& $javac -encoding UTF-8 -d $classes @sources *> $javacLog
Check ($LASTEXITCODE -eq 0) 'fixture compiles'
if ($LASTEXITCODE -ne 0) {
    Get-Content -LiteralPath $javacLog -ErrorAction SilentlyContinue |
        ForEach-Object { Write-Host $_ }
    throw 'javac failed'
}

# ---- 3) start the fixture JVM ---------------------------------------------
$nativeLog = Join-Path $work 'native.log'
$outFile = Join-Path $work 'fixture.out.txt'
$cmdOpt = $cmdDir -replace '\\', '/'
$logOpt = $nativeLog -replace '\\', '/'
# D 段闸门：hollow/restore 需要 attack_dispatch_hollow=1；B 的用例要多次执行，预算放宽。
$ctrlState = Join-Path $work 'mechanic.state.tsv'
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
[System.IO.File]::WriteAllText($ctrlState,
    "version 1`npid 1`nattack_dispatch_hollow`tbool`t1`t0`tjava`n", $utf8NoBom)
$ctrlOpt = $ctrlState -replace '\\', '/'
$options = 'nativecmd=' + $cmdOpt +
    ',nativecmdms=50' +
    ',nativecmdspec=starsword.selftest.NCHolder:REREG_LISTENER:EVENT_BUS:EXPECTED_LISTENERS' +
    ',deathtrap=0' +
    ',ctrl=' + $ctrlOpt +
    ',ctrlbudget=1000' +
    ',log=' + $logOpt +
    ',loglevel=info'
$java = Join-Path $jdk 'bin\java.exe'
Write-Info ("running: java -agentpath:" + $DllPath + "=nativecmd=" + $cmdOpt + ",...")
& $java "-agentpath:$DllPath=$options" -cp $classes starsword.selftest.NCMain $cmdDir $ctrlState *> $outFile
$exit = $LASTEXITCODE
Write-Info "fixture exit=$exit"

$outLines = @()
if (Test-Path -LiteralPath $outFile) { $outLines = Get-Content -LiteralPath $outFile }
$outText = ($outLines -join "`n")
$logLines = @()
if (Test-Path -LiteralPath $nativeLog) { $logLines = Get-Content -LiteralPath $nativeLog }
$logText = ($logLines -join "`n")

Check ($exit -eq 0) ("fixture exit=0 (actual " + $exit + ")")
Check ($outText -match 'SS_JYMTI NATIVECMD FIXTURE OK') 'fixture reports OK'
Check ($outText -notmatch '\[FAIL\]') 'fixture has no failed checks'
Check ($outText -notmatch 'fatal error|hs_err|EXCEPTION_ACCESS_VIOLATION') 'no JVM crash/error'

$pidMatch = [regex]::Match($outText, '(?m)^PID=(\d+)\s*$')
Check $pidMatch.Success 'fixture printed its pid'
$fixturePid = if ($pidMatch.Success) { $pidMatch.Groups[1].Value } else { '' }

# ---- 4) result file helpers ------------------------------------------------
function Read-Result([int]$seq) {
    $path = Join-Path $cmdDir ("$seq.res.tsv")
    if (-not (Test-Path -LiteralPath $path)) { return $null }
    return (Get-Content -LiteralPath $path -Raw)
}

function Get-Field([string]$text, [string]$name) {
    if (-not $text) { return $null }
    $m = [regex]::Match($text, "(?m)^" + [regex]::Escape($name) + "=(.*)$")
    if ($m.Success) { return $m.Groups[1].Value } else { return $null }
}

function Get-ClassLine([string]$text, [string]$className) {
    if (-not $text) { return $null }
    $prefix = "class=" + $className + "`t"
    foreach ($line in ($text -split "`n")) {
        if ($line.StartsWith($prefix, [System.StringComparison]::Ordinal)) { return $line }
    }
    return $null
}

function Get-Digest([string]$text, [string]$className) {
    $line = Get-ClassLine $text $className
    if (-not $line) { return $null }
    $m = [regex]::Match($line, '\tdigest=([0-9a-f]{64})')
    if ($m.Success) { return $m.Groups[1].Value } else { return $null }
}

$resultTexts = @{}
foreach ($seq in 1..14) {
    $text = Read-Result $seq
    $resultTexts[$seq] = $text
    Check ($null -ne $text) ("result file " + $seq + ".res.tsv exists")
}

# every result must expose the documented top-level fields
foreach ($seq in 1..14) {
    $text = $resultTexts[$seq]
    if (-not $text) { continue }
    $missing = @()
    foreach ($key in @('pid', 'seq', 'cmd', 'ok', 'count', 'done', 'failed', 'reason', 'ms')) {
        if ($null -eq (Get-Field $text $key)) { $missing += $key }
    }
    Check ($missing.Count -eq 0) ("result " + $seq + " fields parseable" +
        $(if ($missing.Count -gt 0) { " (missing " + ($missing -join ',') + ")" } else { '' }))
    Check ((Get-Field $text 'pid') -eq $fixturePid) ("result " + $seq + " pid matches fixture")
    Check ((Get-Field $text 'seq') -eq "$seq") ("result " + $seq + " seq field matches")
}

# ---- 5) status -------------------------------------------------------------
$r1 = $resultTexts[1]
Check ((Get-Field $r1 'cmd') -eq 'status') 'status: cmd=status'
Check ((Get-Field $r1 'ok') -eq '1') 'status: ok=1'
Check ((Get-Field $r1 'count') -eq '0') 'status: count=0'
Check ((Get-Field $r1 'done') -eq '0' -and (Get-Field $r1 'failed') -eq '0') 'status: done=failed=0'
Check ($r1 -match '(?m)^stat\t.*cache=') 'status: stat/cache line present'

# ---- 6) hollow -------------------------------------------------------------
$r2 = $resultTexts[2]
Check ((Get-Field $r2 'cmd') -eq 'hollow') 'hollow: cmd=hollow'
Check ((Get-Field $r2 'ok') -eq '1') 'hollow: ok=1'
Check ((Get-Field $r2 'count') -eq '1') 'hollow: count=1'
Check ((Get-Field $r2 'done') -eq '1' -and (Get-Field $r2 'failed') -eq '0') 'hollow: done=1 failed=0'
$hollowClass = Get-ClassLine $r2 'starsword.selftest.NCTarget'
Check ($null -ne $hollowClass) 'hollow: class line for NCTarget present'
Check ($hollowClass -match 'ok=1') 'hollow: class line ok=1'
Check ($hollowClass -match 'undo=available') 'hollow: class line undo=available'
Check ($outText -match 'HOLLOW_RET=0 HOLLOW_COUNTER=1 HOLLOW_RET2=0 HOLLOW_COUNTER2=1') `
    'hollow: fixture saw default return + frozen counter'

# ---- 7) restore ------------------------------------------------------------
$r3 = $resultTexts[3]
Check ((Get-Field $r3 'cmd') -eq 'restore') 'restore: cmd=restore'
Check ((Get-Field $r3 'ok') -eq '1') 'restore: ok=1'
Check ((Get-Field $r3 'done') -eq '1' -and (Get-Field $r3 'failed') -eq '0') 'restore: done=1 failed=0'
$restoreClass = Get-ClassLine $r3 'starsword.selftest.NCTarget'
Check ($null -ne $restoreClass) 'restore: class line for NCTarget present'
Check ($restoreClass -match 'ok=1') 'restore: class line ok=1'
Check ($restoreClass -match 'bytes=[1-9][0-9]*') 'restore: class line bytes>0'
Check ($outText -match 'RESTORE_RET=107 RESTORE_COUNTER=2') `
    'restore: fixture saw original behaviour back'

# ---- 8) wrong pid is rejected ---------------------------------------------
$r4 = $resultTexts[4]
Check ((Get-Field $r4 'ok') -eq '0') 'pid-mismatch: ok=0'
Check ((Get-Field $r4 'reason') -eq 'pid-mismatch') 'pid-mismatch: reason=pid-mismatch'
Check ((Get-Field $r4 'count') -eq '0' -and (Get-Field $r4 'done') -eq '0' -and
    (Get-Field $r4 'failed') -eq '0') 'pid-mismatch: no command executed'
Check ($r4 -notmatch '(?m)^class=') 'pid-mismatch: no class result lines'
Check ($outText -match 'PID_MISMATCH_RET=107 PID_MISMATCH_COUNTER=3') `
    'pid-mismatch: fixture saw target untouched'

# ---- 9) platform class rejection ------------------------------------------
$r5 = $resultTexts[5]
Check ((Get-Field $r5 'ok') -eq '0') 'platform: ok=0'
Check ((Get-Field $r5 'count') -eq '1') 'platform: count=1'
Check ((Get-Field $r5 'done') -eq '0' -and (Get-Field $r5 'failed') -eq '1') 'platform: done=0 failed=1'
Check ((Get-Field $r5 'reason') -eq 'platform-class') 'platform: reason=platform-class'
$platformClass = Get-ClassLine $r5 'java.lang.String'
Check ($null -ne $platformClass -and $platformClass -match 'reason=platform-class') `
    'platform: class line reason=platform-class'
Check ($outText -match 'PLATFORM_RET=107 PLATFORM_COUNTER=4') `
    'platform: fixture saw target untouched'

# ---- 10) per-class failure isolation --------------------------------------
$r6 = $resultTexts[6]
Check ((Get-Field $r6 'ok') -eq '0') 'isolation: overall ok=0'
Check ((Get-Field $r6 'count') -eq '2') 'isolation: count=2'
Check ((Get-Field $r6 'done') -eq '1' -and (Get-Field $r6 'failed') -eq '1') `
    'isolation: done=1 failed=1'
Check ((Get-Field $r6 'reason') -eq 'not-loaded') 'isolation: reason=not-loaded'
$goodClass = Get-ClassLine $r6 'starsword.selftest.NCTarget'
$badClass = Get-ClassLine $r6 'starsword.selftest.NoSuchTarget'
Check ($null -ne $goodClass -and $goodClass -match 'ok=1') 'isolation: good class succeeded'
Check ($null -ne $badClass -and $badClass -match 'ok=0' -and
    $badClass -match 'reason=not-loaded') 'isolation: bad class failed independently'
Check ($outText -match 'ISOLATION_RET=0 ISOLATION_COUNTER=4') `
    'isolation: good class was still hollowed'

# ---- 11) cleanup + rereg ---------------------------------------------------
$r7 = Read-Result 7
Check ((Get-Field $r7 'cmd') -eq 'restore' -and (Get-Field $r7 'ok') -eq '1') `
    'cleanup: final restore ok=1'
Check ($outText -match 'CLEAN_RET=107 CLEAN_COUNTER=5') 'cleanup: behaviour restored'

# ---- 11b) classdigest: 运行期 GetBytecodes 指纹 -----------------------------
$r8 = $resultTexts[8]
Check ((Get-Field $r8 'cmd') -eq 'rereg' -and (Get-Field $r8 'ok') -eq '1') `
    'rereg: cmd=rereg ok=1'
$r9 = $resultTexts[9]
Check ((Get-Field $r9 'cmd') -eq 'classdigest' -and (Get-Field $r9 'ok') -eq '1') `
    'classdigest base: cmd/ok'
Check ((Get-Field $r9 'count') -eq '1' -and (Get-Field $r9 'done') -eq '1' -and
    (Get-Field $r9 'failed') -eq '0') 'classdigest base: count=1 done=1 failed=0'
$baseDigest = Get-Digest $r9 'starsword.selftest.NCTarget'
Check ($null -ne $baseDigest) 'classdigest base: 64-hex digest present'

$r10 = $resultTexts[10]
Check ((Get-Field $r10 'cmd') -eq 'classdigest' -and (Get-Field $r10 'ok') -eq '1') `
    'classdigest repeated: cmd/ok'
$sameDigest = Get-Digest $r10 'starsword.selftest.NCTarget'
Check ($null -ne $sameDigest -and $sameDigest -eq $baseDigest) `
    'classdigest repeated read stable'

$r11 = $resultTexts[11]
Check ((Get-Field $r11 'cmd') -eq 'hollow' -and (Get-Field $r11 'ok') -eq '1') `
    'classdigest test hollow ok=1'
$r12 = $resultTexts[12]
Check ((Get-Field $r12 'cmd') -eq 'classdigest' -and (Get-Field $r12 'ok') -eq '1') `
    'classdigest after hollow: cmd/ok'
$hollowDigest = Get-Digest $r12 'starsword.selftest.NCTarget'
Check ($null -ne $hollowDigest -and $hollowDigest -ne $baseDigest) `
    'classdigest changes after hollow'

$r13 = $resultTexts[13]
Check ((Get-Field $r13 'cmd') -eq 'restore' -and (Get-Field $r13 'ok') -eq '1') `
    'classdigest test restore ok=1'
$r14 = $resultTexts[14]
Check ((Get-Field $r14 'cmd') -eq 'classdigest' -and (Get-Field $r14 'ok') -eq '1') `
    'classdigest after restore: cmd/ok'
$restoredDigest = Get-Digest $r14 'starsword.selftest.NCTarget'
Check ($null -ne $restoredDigest -and $restoredDigest -eq $baseDigest) `
    'classdigest returns to baseline after restore'
Check ($outText -match 'DIGEST_BASE=[0-9a-f]{64} DIGEST_HOLLOW=[0-9a-f]{64} DIGEST_RESTORED=[0-9a-f]{64}') `
    'fixture printed all three digest values'

# ---- 12) native log events -------------------------------------------------
Check ($logText -match 'event=nativecmd\.start .*intervalMs=50 .*maxClasses=50 classIntervalMs=50') `
    'log: nativecmd.start with defaults (poll 50ms, 50 classes, 50ms/class)'
Check ($logText -match 'event=nativecmd\.begin seq=1 cmd=status') 'log: nativecmd.begin status'
Check ($logText -match 'event=nativecmd\.done seq=1 cmd=status ok=1') 'log: nativecmd.done status'
Check ($logText -match 'event=nativecmd\.hollow class=starsword\.selftest\.NCTarget ok=1 methods=[1-9][0-9]*') `
    'log: hollow applied methods>0'
Check ($logText -match 'event=nativecmd\.done seq=2 cmd=hollow ok=1 done=1 failed=0') `
    'log: nativecmd.done hollow ok=1 done=1 failed=0'
Check ($logText -match 'event=nativecmd\.restore class=starsword\.selftest\.NCTarget ok=1 bytes=[1-9][0-9]*') `
    'log: restore wrote cached bytes'
Check ($logText -match 'event=nativecmd\.done seq=3 cmd=restore ok=1 done=1 failed=0') `
    'log: nativecmd.done restore ok=1 done=1 failed=0'
Check ($logText -match 'event=nativecmd\.skip seq=4 reason=pid-mismatch') `
    'log: pid mismatch skipped'
Check ($logText -match 'event=nativecmd\.hollow class=java\.lang\.String .*reason=platform-class') `
    'log: platform class rejected'
Check ($logText -match 'event=nativecmd\.summary .*commands=[1-9][0-9]* .*hollowed=[1-9][0-9]* .*restored=[1-9][0-9]*') `
    'log: nativecmd.summary has counters'

# ---- 12) baseline regression: >256 historical files are not replayed -------
$baseDir = Join-Path $work 'nativecmd-baseline'
New-Item -ItemType Directory -Force -Path $baseDir | Out-Null
$utf8NoBom = New-Object System.Text.UTF8Encoding($false)
for ($i = 1; $i -le 260; $i++) {
    [System.IO.File]::WriteAllText((Join-Path $baseDir ("$i.cmd.tsv")),
        "pid=1`nhollow`tjava.lang.String`n", $utf8NoBom)
}
$baseLog = Join-Path $work 'native-baseline.log'
$baseOut = Join-Path $work 'baseline.out.txt'
$baseOpts = 'nativecmd=' + ($baseDir -replace '\\', '/') +
    ',nativecmdms=50,deathtrap=0,log=' + ($baseLog -replace '\\', '/') + ',loglevel=info'
& $java "-agentpath:$DllPath=$baseOpts" -cp $classes starsword.selftest.NCSleepMain *> $baseOut
Check ($LASTEXITCODE -eq 0) 'baseline fixture exit=0'
$baseLogText = ''
if (Test-Path -LiteralPath $baseLog) {
    $baseLogText = (Get-Content -LiteralPath $baseLog -Raw)
}
Check ($baseLogText -match 'event=nativecmd\.start .*baselineSeq=260') `
    'baseline: true max historical seq (260) recorded despite >256 files'
$historyResults = @(Get-ChildItem -LiteralPath $baseDir -Filter '*.res.tsv' -ErrorAction SilentlyContinue)
Check ($historyResults.Count -eq 0) 'baseline: historical .cmd.tsv files are never replayed'

# ---- 13) verdict -----------------------------------------------------------
Write-Host ''
if ($script:Failures.Count -eq 0) {
    if (-not $Keep) {
        Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
    } else {
        Write-Info ("kept: " + $work)
    }
    Write-Host ("NATIVECMD SELFTEST OK (" + $script:Checks + " checks)") -ForegroundColor Green
    exit 0
}

Write-Host ("NATIVECMD SELFTEST FAILED (" + $script:Failures.Count + " failures, " +
    $script:Checks + " checks)") -ForegroundColor Red
foreach ($f in $script:Failures) { Write-Host ("  - " + $f) -ForegroundColor Red }
Write-Info ("work dir: " + $work)
Write-Info ("native log: " + $nativeLog)
if ($outLines.Count -gt 0) {
    Write-Host '--- fixture out (tail) ---'
    $outLines | Select-Object -Last 30 | ForEach-Object { Write-Host $_ }
}
if ($logLines.Count -gt 0) {
    Write-Host '--- native log (tail) ---'
    $logLines | Select-Object -Last 40 | ForEach-Object { Write-Host $_ }
}
exit 1
