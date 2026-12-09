# Premain load-time patchDir self test (agent/selftest/premain-patch-selftest.ps1).
#
# End-to-end check of the Java agent's "load-time patchDir" capability, i.e. the
# "-javaagent:<agent jar>=mode=patch,patchdir=<dir>" entry that replaces a class AT
# DEFINITION TIME, before any framework/application class is loaded. No external attach
# process and no framework transformation service are involved.
#
# What it does (all synthetic / neutral names, no real target anywhere):
#   1) builds the agent jar:  gradlew.bat :agent:jar -x createMinecraftArtifacts -I gradle\offline-pins.gradle
#   2) compiles two neutral fixture classes (premaintest.Target / premaintest.Main)
#   3) generates a patchDir with the generic offline tool native/patch/patchtool.ps1
#      (patch + verify; spec = premain.test Target: boolean false for flag()Z)
#   4) starts child JVMs with different agent options and asserts the printed flag plus the
#      agent's machine-greppable log lines:
#        - mode=patch      + good patchDir -> patch.apply, flag=false
#        - mode=patch      + wrong orig SHA -> patch.reject, flag=true (no replacement)
#        - mode=patch      + tampered class bytes -> manifest skipped / badManifest, flag=true
#        - mode=patch      + no patchdir -> patch.disabled reason=noPatchDir, flag=true
#        - mode=patch      + malformed manifest -> patch.disabled reason=badManifest, flag=true
#        - mode=bridge     + patchDir -> both the guard mode and patch.apply, flag=false
#        - default (no options) -> legacy bridge behaviour unchanged, patchEntries=0, flag=true
#
# Success => prints "SS PREMAIN PATCH SELFTEST OK (N checks)" and exits 0.
# All build outputs stay under agent/build/selftest/premain-patch/ (git-ignored).
#
# Usage:
#   powershell -NoProfile -ExecutionPolicy Bypass -File agent\selftest\premain-patch-selftest.ps1
#   ... -SkipBuild     reuse the existing agent/build/libs jar
param(
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'

$scriptDir = $PSScriptRoot
$repoRoot = (Resolve-Path (Join-Path $scriptDir '..\..')).Path
$agentDir = Join-Path $repoRoot 'agent'
$patchTool = Join-Path $repoRoot 'native\patch\patchtool.ps1'

# ---- pinned JDK 17 (same pin as native/patch and tools/agent-channel-selftest.ps1) ----
$jdk = $null
if (Test-Path 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot\bin\java.exe') {
    $jdk = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
} elseif ($env:JAVA_HOME -and (Test-Path (Join-Path $env:JAVA_HOME 'bin\java.exe'))) {
    $jdk = $env:JAVA_HOME
} else {
    throw "JDK 17 not found. Set JAVA_HOME or install the pinned JDK at C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot"
}
$java = Join-Path $jdk 'bin\java.exe'
$javac = Join-Path $jdk 'bin\javac.exe'

Write-Host "SS PREMAIN PATCH SELFTEST"
Write-Host "  repoRoot = $repoRoot"
Write-Host "  jdk      = $jdk"

$base = Join-Path $agentDir 'build\selftest\premain-patch'
if (Test-Path $base) { Remove-Item -Recurse -Force $base }
$fixtureSrc = Join-Path $base 'src'
$fixtureClasses = Join-Path $base 'classes'
$patchDir = Join-Path $base 'patchdir'
$workRoot = Join-Path $base 'work'
New-Item -ItemType Directory -Force -Path (Join-Path $fixtureSrc 'premaintest'), $fixtureClasses, $workRoot | Out-Null

$script:checks = 0
$script:failures = 0
function Check([string]$name, [bool]$ok) {
    $script:checks++
    if ($ok) {
        Write-Host "  [ok] $name"
    } else {
        $script:failures++
        Write-Host "  [FAIL] $name"
    }
}

function Get-Text([string]$path) {
    if (Test-Path $path) {
        return [System.IO.File]::ReadAllText($path)
    }
    return ''
}

# ==================================================================
# 1) build the agent jar
# ==================================================================
Write-Host ''
Write-Host '=== [1/5] build agent jar ==='
$agentJar = $null
if (-not $SkipBuild) {
    $env:JAVA_HOME = $jdk
    $gradleLog = Join-Path $base 'gradle-build.log'
    Push-Location $repoRoot
    try {
        cmd /c "gradlew.bat :agent:jar -x createMinecraftArtifacts -I gradle\offline-pins.gradle > `"$gradleLog`" 2>&1"
        $gradleExit = $LASTEXITCODE
    } finally {
        Pop-Location
    }
    Check 'agent jar builds (:agent:jar, exit=0)' ($gradleExit -eq 0)
    if ($gradleExit -ne 0) {
        Write-Host (Get-Content $gradleLog -Tail 60 | Out-String)
        throw 'agent jar build failed; see the log above'
    }
}
$jarCandidates = @(Get-ChildItem (Join-Path $agentDir 'build\libs') -Filter 'star_sword_agent-*.jar' -ErrorAction SilentlyContinue |
    Sort-Object LastWriteTime -Descending)
Check 'agent jar exists under agent/build/libs' ($jarCandidates.Count -gt 0)
if ($jarCandidates.Count -eq 0) { throw 'agent jar missing; run: gradlew :agent:jar' }
$agentJar = $jarCandidates[0].FullName
Write-Host "  agent jar = $agentJar"

# ==================================================================
# 2) compile synthetic fixtures
# ==================================================================
Write-Host ''
Write-Host '=== [2/5] compile synthetic fixtures (premaintest.*) ==='
@'
package premaintest;

public final class Target {
    private Target() {
    }

    public static boolean flag() {
        return true;
    }
}
'@ | Set-Content -Encoding ASCII (Join-Path $fixtureSrc 'premaintest\Target.java')
@'
package premaintest;

public final class Main {
    public static void main(String[] args) {
        System.out.println("flag=" + premaintest.Target.flag());
    }
}
'@ | Set-Content -Encoding ASCII (Join-Path $fixtureSrc 'premaintest\Main.java')

& $javac -encoding UTF-8 -d $fixtureClasses `
    (Join-Path $fixtureSrc 'premaintest\Target.java') `
    (Join-Path $fixtureSrc 'premaintest\Main.java')
Check 'fixture classes compile' ($LASTEXITCODE -eq 0)
$targetClass = Join-Path $fixtureClasses 'premaintest\Target.class'
Check 'fixture premaintest/Target.class produced' (Test-Path $targetClass)
$origSha = (Get-FileHash $targetClass -Algorithm SHA256).Hash.ToLowerInvariant()

# ==================================================================
# 3) generate + verify the patchDir with the generic offline tool
# ==================================================================
Write-Host ''
Write-Host '=== [3/5] generate patchDir with native/patch/patchtool.ps1 ==='
$spec = Join-Path $base 'spec.tsv'
Set-Content -Encoding ASCII $spec ("premaintest.Target`tboolean`tfalse`tflag`t()Z`t" + $origSha + "`n")

$patchLog = Join-Path $base 'patchtool-patch.log'
& powershell -NoProfile -ExecutionPolicy Bypass -File $patchTool patch "--classes=$fixtureClasses" $patchDir "--spec=$spec" *> $patchLog
Check 'PatchTool patch exit=0' ($LASTEXITCODE -eq 0)
if ($LASTEXITCODE -ne 0) { Write-Host (Get-Text $patchLog) }

$manifestPath = Join-Path $patchDir 'manifest.tsv'
Check 'patchDir manifest.tsv exists' (Test-Path $manifestPath)
$manifestRows = @()
if (Test-Path $manifestPath) {
    $manifestRows = @(Get-Content $manifestPath | Where-Object { $_.Trim().Length -gt 0 -and -not $_.Trim().StartsWith('#') })
}
Check 'manifest has exactly 1 entry' ($manifestRows.Count -eq 1)
$manifestCols = @()
if ($manifestRows.Count -eq 1) { $manifestCols = @($manifestRows[0].Split("`t")) }
Check 'manifest row has 4 TAB columns' ($manifestCols.Count -eq 4)
Check 'manifest internalName is premaintest.Target' ($manifestCols.Count -ge 1 -and $manifestCols[0] -eq 'premaintest.Target')
Check 'manifest origClassSha256 equals fixture byte SHA' ($manifestCols.Count -ge 2 -and $manifestCols[1].ToLowerInvariant() -eq $origSha)
$patchedClassFile = Join-Path $patchDir 'classes\premaintest.Target.class'
Check 'patchDir classes/premaintest.Target.class exists' (Test-Path $patchedClassFile)
Check 'manifest patchedClassSha256 equals patched file SHA' ($manifestCols.Count -ge 3 -and
    (Test-Path $patchedClassFile) -and
    ((Get-FileHash $patchedClassFile -Algorithm SHA256).Hash.ToLowerInvariant() -eq $manifestCols[2].ToLowerInvariant()))
Check 'manifest patchedMethodCount is 1' ($manifestCols.Count -ge 4 -and $manifestCols[3].Trim() -eq '1')
Check 'patchDir classes/ contains exactly 1 class file' (
    (@(Get-ChildItem (Join-Path $patchDir 'classes') -Recurse -File -Filter '*.class')).Count -eq 1)

$verifyLog = Join-Path $base 'patchtool-verify.log'
& powershell -NoProfile -ExecutionPolicy Bypass -File $patchTool verify "--classes=$fixtureClasses" $patchDir "--spec=$spec" *> $verifyLog
Check 'PatchTool verify exit=0' ($LASTEXITCODE -eq 0)
Check 'PatchTool verify reports VERIFY OK' ((Get-Text $verifyLog) -match 'VERIFY OK')

# ==================================================================
# child JVM helper
# ==================================================================
function Invoke-ChildJvm([string]$name, [string[]]$javaArgs) {
    $work = Join-Path $workRoot $name
    New-Item -ItemType Directory -Force -Path $work | Out-Null
    $outFile = Join-Path $work 'stdout.log'
    $errFile = Join-Path $work 'stderr.log'
    Push-Location $work
    try {
        & $java @javaArgs 1> $outFile 2> $errFile
        $exitCode = $LASTEXITCODE
    } finally {
        Pop-Location
    }
    $agentLogFile = Join-Path $work 'logs\starsword-agent.log'
    $text = (Get-Text $outFile) + "`n" + (Get-Text $errFile) + "`n" + (Get-Text $agentLogFile)
    return [pscustomobject]@{
        Name     = $name
        ExitCode = $exitCode
        Text     = $text
        Work     = $work
        AgentLog = $agentLogFile
    }
}

$cp = $fixtureClasses
$run = @{}

# ==================================================================
# 4) child JVM scenarios
# ==================================================================
Write-Host ''
Write-Host '=== [4/5] child JVM scenarios ==='

# ---- A) mode=patch + good patchDir: the patch must be applied at class load ----
$run['apply'] = Invoke-ChildJvm 'apply' @(
    "-javaagent:$agentJar=mode=patch,patchdir=$patchDir",
    '-cp', $cp, 'premaintest.Main')
$a = $run['apply']
Check 'apply: child JVM exit=0' ($a.ExitCode -eq 0)
Check 'apply: program prints flag=false' ($a.Text -match 'flag=false')
Check 'apply: log has patch.apply name=premaintest.Target' ($a.Text -match 'patch\.apply name=premaintest\.Target')
Check 'apply: log has patch.manifest.done entries=1' ($a.Text -match 'patch\.manifest\.done entries=1')
Check 'apply: log has mode=PATCH' ($a.Text -match 'loaded via premain .*mode=PATCH')
Check 'apply: log has patchEntries=1' ($a.Text -match 'patchEntries=1')
Check 'apply: no patch.reject' (-not ($a.Text -match 'patch\.reject'))
Check 'apply: no patch.error' (-not ($a.Text -match 'patch\.error'))
Check 'apply: agent log file written' ((Test-Path $a.AgentLog) -and ((Get-Text $a.AgentLog) -match 'patch\.apply'))

# ---- B) mode=patch + wrong orig SHA: must refuse and pass the class through ----
$rejectDir = Join-Path $base 'patchdir-reject'
Copy-Item -Recurse $patchDir $rejectDir
$rejectRows = @(Get-Content (Join-Path $rejectDir 'manifest.tsv') | Where-Object { $_.Trim().Length -gt 0 })
$rejectCols = @($rejectRows[0].Split("`t"))
$rejectCols[1] = '0' * 64
Set-Content -Encoding ASCII (Join-Path $rejectDir 'manifest.tsv') (($rejectCols -join "`t") + "`n")
$run['reject'] = Invoke-ChildJvm 'reject' @(
    "-javaagent:$agentJar=mode=patch,patchdir=$rejectDir",
    '-cp', $cp, 'premaintest.Main')
$b = $run['reject']
Check 'reject: child JVM exit=0' ($b.ExitCode -eq 0)
Check 'reject: program prints flag=true (class untouched)' ($b.Text -match 'flag=true')
Check 'reject: log has patch.reject name=premaintest.Target' ($b.Text -match 'patch\.reject name=premaintest\.Target')
Check 'reject: log shows expectedSha12=000000000000' ($b.Text -match 'expectedSha12=000000000000')
Check 'reject: log shows the actual fixture SHA prefix' ($b.Text -match ('actualSha12=' + $origSha.Substring(0, 12)))
Check 'reject: no patch.apply' (-not ($b.Text -match 'patch\.apply'))

# ---- C) tampered patched bytes: manifest entry must be skipped, nothing replaced ----
$tamperDir = Join-Path $base 'patchdir-tampered'
Copy-Item -Recurse $patchDir $tamperDir
$tamperClass = Join-Path $tamperDir 'classes\premaintest.Target.class'
$stream = [System.IO.File]::Open($tamperClass, [System.IO.FileMode]::Append)
try {
    $tail = [byte[]](0x00, 0x01, 0x02)
    $stream.Write($tail, 0, $tail.Length)
} finally {
    $stream.Close()
}
$run['tampered'] = Invoke-ChildJvm 'tampered' @(
    "-javaagent:$agentJar=mode=patch,patchdir=$tamperDir",
    '-cp', $cp, 'premaintest.Main')
$c = $run['tampered']
Check 'tampered: child JVM exit=0' ($c.ExitCode -eq 0)
Check 'tampered: program prints flag=true (class untouched)' ($c.Text -match 'flag=true')
Check 'tampered: log has patch.manifest.skip reason=patchedShaMismatch' (
    $c.Text -match 'patch\.manifest\.skip .*reason=patchedShaMismatch')
Check 'tampered: transformer disabled, patchEntries=0' ($c.Text -match 'patchEntries=0')
Check 'tampered: no patch.apply' (-not ($c.Text -match 'patch\.apply'))

# ---- D) mode=patch without patchdir: no-op, explicit reason ----
$run['nodir'] = Invoke-ChildJvm 'nodir' @(
    "-javaagent:$agentJar=mode=patch",
    '-cp', $cp, 'premaintest.Main')
$d = $run['nodir']
Check 'nodir: child JVM exit=0' ($d.ExitCode -eq 0)
Check 'nodir: program prints flag=true (class untouched)' ($d.Text -match 'flag=true')
Check 'nodir: log has patch.disabled reason=noPatchDir' ($d.Text -match 'patch\.disabled reason=noPatchDir')
Check 'nodir: log has patchEntries=0' ($d.Text -match 'patchEntries=0')
Check 'nodir: no patch.apply' (-not ($d.Text -match 'patch\.apply'))

# ---- E) mode=patch + malformed manifest: disabled with badManifest ----
$badDir = Join-Path $base 'patchdir-bad'
New-Item -ItemType Directory -Force -Path $badDir | Out-Null
Set-Content -Encoding ASCII (Join-Path $badDir 'manifest.tsv') "onlythreecolumns`n"
$run['bad'] = Invoke-ChildJvm 'bad' @(
    "-javaagent:$agentJar=mode=patch,patchdir=$badDir",
    '-cp', $cp, 'premaintest.Main')
$e = $run['bad']
Check 'bad: child JVM exit=0' ($e.ExitCode -eq 0)
Check 'bad: program prints flag=true (class untouched)' ($e.Text -match 'flag=true')
Check 'bad: log has patch.disabled reason=badManifest' ($e.Text -match 'patch\.disabled reason=badManifest')
Check 'bad: no patch.apply' (-not ($e.Text -match 'patch\.apply'))

# ---- F) mode=bridge + patchdir: guard mode still initialises, patchdir still applies ----
$run['bridge'] = Invoke-ChildJvm 'bridge' @(
    "-javaagent:$agentJar=mode=bridge,patchdir=$patchDir,watchdog=0",
    '-cp', $cp, 'premaintest.Main')
$f = $run['bridge']
Check 'bridge: child JVM exit=0' ($f.ExitCode -eq 0)
Check 'bridge: program prints flag=false (patchdir applied alongside guard mode)' ($f.Text -match 'flag=false')
Check 'bridge: log has mode=BRIDGE (legacy guard mode unchanged)' ($f.Text -match 'loaded via premain .*mode=BRIDGE')
Check 'bridge: log has patch.apply' ($f.Text -match 'patch\.apply name=premaintest\.Target')
Check 'bridge: log has patchEntries=1' ($f.Text -match 'patchEntries=1')
Check 'bridge: log has patch.manifest.done' ($f.Text -match 'patch\.manifest\.done')
Check 'bridge: no patch.reject' (-not ($f.Text -match 'patch\.reject'))

# ---- G) no options at all: default bridge behaviour must be unchanged ----
$run['default'] = Invoke-ChildJvm 'default' @(
    "-javaagent:$agentJar",
    '-cp', $cp, 'premaintest.Main')
$g = $run['default']
Check 'default: child JVM exit=0' ($g.ExitCode -eq 0)
Check 'default: program prints flag=true (no patchdir requested)' ($g.Text -match 'flag=true')
Check 'default: log has mode=BRIDGE (default mode unchanged)' ($g.Text -match 'loaded via premain .*mode=BRIDGE')
Check 'default: log has patchEntries=0' ($g.Text -match 'patchEntries=0')
Check 'default: log has patch.disabled reason=noPatchDir' ($g.Text -match 'patch\.disabled reason=noPatchDir')
Check 'default: log keeps mapping=builtin-fallback (bridge init path unchanged)' ($g.Text -match 'mapping=builtin-fallback')
Check 'default: no patch.apply' (-not ($g.Text -match 'patch\.apply'))

# ==================================================================
# 5) summary
# ==================================================================
Write-Host ''
Write-Host '=== [5/5] summary ==='
Write-Host "  artifacts: $base"
if ($script:failures -eq 0) {
    Write-Host "SS PREMAIN PATCH SELFTEST OK ($($script:checks) checks)"
    exit 0
}
Write-Host "SS PREMAIN PATCH SELFTEST FAILED ($($script:failures) of $($script:checks) checks failed)"
foreach ($key in @('apply', 'reject', 'tampered', 'nodir', 'bad', 'bridge', 'default')) {
    if ($run.ContainsKey($key) -and $run[$key].ExitCode -ne 0) {
        Write-Host "  --- child JVM '$key' output ---"
        Write-Host $run[$key].Text
    }
}
exit 1
