# Premain native early-attach self test (agent/selftest/premain-nativeattach-selftest.ps1).
#
# Verifies the "-javaagent:<agent.jar>=nativeattach=auto" feature: at premain (before any
# framework/mod class is loaded) the agent spawns the existing attach helper (Attacher) as a
# SEPARATE process, which loads the native JVMTI agent (DLL + options) into this JVM. The native
# agent then applies its own patchdir at class load, which is the path that was measured to
# actually take effect for classes a java transformer cannot hold.
#
# What it does:
#   1) builds the agent jar (:agent:jar)
#   2) compiles synthetic neutral fixtures:
#        premaintest.Guard.flag()  -> true (the patch changes it to false)
#        premaintest.Main          -> waits for the native log to say the agent is ready, then
#                                     loads Guard via reflection and prints "flag=<value>"
#   3) builds a patchdir for Guard with native/patch/patchtool.ps1 (patch + verify)
#   4) runs child JVMs, each with its own fixture "game dir" (= JVM working directory):
#        A) config <gameDir>/config/star_sword/agent.properties provides native.lib + native.options
#           with log/patchdir -> native attaches, patch applies at Guard class load
#        B) same but the DLL is only inside <gameDir>/mods/star_sword_mod-*.JAR (extraction path),
#           with mode=native -> extraction + native-only premain
#        C) DLL path given explicitly in the agent option (nativeattach=<dll path>)
#        D) negative: configured DLL path does not exist -> premain.native.disabled, premain still OK
#        E) regression: no nativeattach option at all -> no premain.native.* lines, old behaviour
#        F) nativeattach=off explicitly disables it
#        G) real-machine shape: JAVA_TOOL_OPTIONS carries our -javaagent; the spawned helper must get
#           a CLEANED environment (no "Picked up JAVA_TOOL_OPTIONS" in its log, exactly one
#           premain.native.start, start pid == child JVM pid, patch applied in the child JVM)
#        H) retry path: invalid DLL -> helper fails, retry once, final failure logged, premain healthy
#
# Helper-side guards covered: env cleanup (JAVA_TOOL_OPTIONS/_JAVA_OPTIONS/JDK_JAVA_OPTIONS removed),
# small helper heap flags, helper marker property (anti-recursion), one retry per attach failure.
#
# The native DLL defaults to the local toolchain output; when it is missing the whole test prints
# "SS PREMAIN NATIVEATTACH SELFTEST SKIP (...)" and exits 0 (nothing can be verified without it).
#
# Success => prints "SS PREMAIN NATIVEATTACH SELFTEST OK (N checks)" and exits 0.
# All artifacts stay under agent/build/selftest/premain-nativeattach/ (git-ignored).
#
# Usage:
#   powershell -NoProfile -ExecutionPolicy Bypass -File agent\selftest\premain-nativeattach-selftest.ps1
#   ... -NativeDll C:\path\starsword_jvmti.dll      # override the DLL
#   ... -SkipBuild                                  # reuse the existing agent jar
param(
    [string]$NativeDll = 'C:\Users\luoxi\AppData\Local\native-toolchain\out\starsword_jvmti\starsword_jvmti.dll',
    [switch]$SkipBuild
)

$ErrorActionPreference = 'Stop'

$scriptDir = $PSScriptRoot
$repoRoot = (Resolve-Path (Join-Path $scriptDir '..\..')).Path
$agentDir = Join-Path $repoRoot 'agent'
$patchTool = Join-Path $repoRoot 'native\patch\patchtool.ps1'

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

Write-Host 'SS PREMAIN NATIVEATTACH SELFTEST'
Write-Host "  repoRoot  = $repoRoot"
Write-Host "  jdk       = $jdk"
Write-Host "  nativeDll = $NativeDll"

if (-not (Test-Path $NativeDll)) {
    Write-Host "SS PREMAIN NATIVEATTACH SELFTEST SKIP (native dll not found: $NativeDll)"
    Write-Host '  pass -NativeDll <path> to point at a built starsword_jvmti.dll'
    exit 0
}
$NativeDll = (Resolve-Path $NativeDll).Path
$nativeDllSha = (Get-FileHash $NativeDll -Algorithm SHA256).Hash.ToLowerInvariant()
$nativeDllSha12 = $nativeDllSha.Substring(0, 12)

$base = Join-Path $agentDir 'build\selftest\premain-nativeattach'
if (Test-Path $base) { Remove-Item -Recurse -Force $base }
$fixtureSrc = Join-Path $base 'src'
$fixtureClasses = Join-Path $base 'classes'
$patchDir = Join-Path $base 'patchdir'
New-Item -ItemType Directory -Force -Path (Join-Path $fixtureSrc 'premaintest'), $fixtureClasses | Out-Null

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
    if ($path -and (Test-Path $path)) {
        return [System.IO.File]::ReadAllText($path)
    }
    return ''
}

function Write-FixtureConfig([string]$gameDir, [string]$lib, [string]$options) {
    $dir = Join-Path $gameDir 'config\star_sword'
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $lines = @()
    if ($lib) { $lines += "star_sword.native.lib=$lib" }
    if ($options) { $lines += "star_sword.native.options=$options" }
    $text = (($lines -join "`n") + "`n")
    [System.IO.File]::WriteAllText((Join-Path $dir 'agent.properties'), $text,
        (New-Object System.Text.UTF8Encoding($false)))
}

function New-SyntheticModJar([string]$jarPath, [string]$entryName, [string]$file) {
    $dir = Split-Path $jarPath -Parent
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $zip = [System.IO.Compression.ZipFile]::Open($jarPath, 'Create')
    try {
        [void][System.IO.Compression.ZipFileExtensions]::CreateEntryFromFile($zip, $file, $entryName)
    } finally {
        $zip.Dispose()
    }
}

# ==================================================================
# 1) build the agent jar
# ==================================================================
Write-Host ''
Write-Host '=== [1/5] build agent jar ==='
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

public final class Guard {
    private Guard() {
    }

    public static boolean flag() {
        return true;
    }
}
'@ | Set-Content -Encoding ASCII (Join-Path $fixtureSrc 'premaintest\Guard.java')
@'
package premaintest;

public final class Main {
    public static void main(String[] args) throws Exception {
        System.out.println("pid=" + ProcessHandle.current().pid());
        String nativeLog = System.getProperty("premaintest.nativeLog");
        long waitMs = Long.getLong("premaintest.waitMs", 30000L);
        long settleMs = Long.getLong("premaintest.settleMs", 2500L);
        long deadline = System.currentTimeMillis() + waitMs;
        while (nativeLog != null && System.currentTimeMillis() < deadline) {
            if (ready(nativeLog)) {
                break;
            }
            Thread.sleep(100L);
        }
        boolean ready = nativeLog != null && ready(nativeLog);
        if (ready && settleMs > 0) {
            Thread.sleep(settleMs);
        }
        Class<?> guard = Class.forName("premaintest.Guard");
        Object value = guard.getMethod("flag").invoke(null);
        System.out.println("flag=" + value);
        System.out.println("nativeReady=" + ready);
    }

    private static boolean ready(String path) {
        try {
            java.nio.file.Path file = java.nio.file.Path.of(path);
            if (!java.nio.file.Files.isRegularFile(file)) {
                return false;
            }
            String text = java.nio.file.Files.readString(file);
            return text.contains("agent.ready") || text.contains("agent.attach.ready");
        } catch (Throwable t) {
            return false;
        }
    }
}
'@ | Set-Content -Encoding ASCII (Join-Path $fixtureSrc 'premaintest\Main.java')

& $javac -encoding UTF-8 -d $fixtureClasses `
    (Join-Path $fixtureSrc 'premaintest\Guard.java') `
    (Join-Path $fixtureSrc 'premaintest\Main.java')
Check 'fixture classes compile' ($LASTEXITCODE -eq 0)
Check 'fixture premaintest/Guard.class produced' (Test-Path (Join-Path $fixtureClasses 'premaintest\Guard.class'))

# ==================================================================
# 3) build the patchdir with the offline patch tool
# ==================================================================
Write-Host ''
Write-Host '=== [3/5] build patchdir with native/patch/patchtool.ps1 ==='
$guardClass = Join-Path $fixtureClasses 'premaintest\Guard.class'
$guardSha = (Get-FileHash $guardClass -Algorithm SHA256).Hash.ToLowerInvariant()
$spec = Join-Path $base 'spec.tsv'
Set-Content -Encoding ASCII $spec ("premaintest.Guard`tboolean`tfalse`tflag`t()Z`t" + $guardSha + "`n")

$patchLog = Join-Path $base 'patchtool-patch.log'
& powershell -NoProfile -ExecutionPolicy Bypass -File $patchTool patch "--classes=$fixtureClasses" $patchDir "--spec=$spec" *> $patchLog
Check 'PatchTool patch exit=0' ($LASTEXITCODE -eq 0)
if ($LASTEXITCODE -ne 0) { Write-Host (Get-Text $patchLog) }
$verifyLog = Join-Path $base 'patchtool-verify.log'
& powershell -NoProfile -ExecutionPolicy Bypass -File $patchTool verify "--classes=$fixtureClasses" $patchDir "--spec=$spec" *> $verifyLog
Check 'PatchTool verify exit=0' ($LASTEXITCODE -eq 0)
Check 'PatchTool verify reports VERIFY OK' ((Get-Text $verifyLog) -match 'VERIFY OK')

# ==================================================================
# child JVM helper
# ==================================================================
function Invoke-FixtureJvm([string]$name, [string[]]$jvmArgs, [hashtable]$envOverrides = @{}) {
    $gameDir = Join-Path $base ("gamedir-" + $name)
    New-Item -ItemType Directory -Force -Path $gameDir | Out-Null
    $outFile = Join-Path $gameDir 'stdout.log'
    $errFile = Join-Path $gameDir 'stderr.log'
    # Apply scenario-specific environment (e.g. JAVA_TOOL_OPTIONS) only around this child JVM.
    $previousEnv = @{}
    foreach ($key in $envOverrides.Keys) {
        $previousEnv[$key] = [System.Environment]::GetEnvironmentVariable($key, 'Process')
        [System.Environment]::SetEnvironmentVariable($key, [string]$envOverrides[$key], 'Process')
    }
    Push-Location $gameDir
    try {
        # Native children may legitimately write to stderr (e.g. "Picked up JAVA_TOOL_OPTIONS"); with
        # $ErrorActionPreference=Stop that becomes a (harmless) terminating NativeCommandError. Keep
        # stderr redirected to a file and do not let an expected stderr line abort the test.
        $previousPreference = $ErrorActionPreference
        $ErrorActionPreference = 'Continue'
        try {
            & $java @jvmArgs 1> $outFile 2> $errFile
            $exitCode = $LASTEXITCODE
        } finally {
            $ErrorActionPreference = $previousPreference
        }
    } finally {
        Pop-Location
        foreach ($key in $previousEnv.Keys) {
            [System.Environment]::SetEnvironmentVariable($key, $previousEnv[$key], 'Process')
        }
    }
    $agentLogFile = Join-Path $gameDir 'logs\starsword-agent.log'
    $text = (Get-Text $outFile) + "`n" + (Get-Text $errFile) + "`n" + (Get-Text $agentLogFile)
    # Normalize CRLF so line-anchored assertions ((?m)^...) can use a plain $.
    $text = $text -replace "`r`n", "`n"
    return [pscustomobject]@{
        Name       = $name
        ExitCode   = $exitCode
        GameDir    = $gameDir
        Text       = $text
        AgentLog   = $agentLogFile
        NativeLog  = (Join-Path $gameDir 'native.log')
        HelperLog  = (Join-Path $gameDir 'logs\premain-attacher.log')
        HelperLog2 = (Join-Path $gameDir 'logs\premain-attacher.attempt2.log')
    }
}

function Get-Index([string]$text, [string]$pattern) {
    $match = [regex]::Match($text, $pattern)
    if ($match.Success) { return $match.Index }
    return -1
}

function Get-MatchCount([string]$text, [string]$pattern) {
    return ([regex]::Matches($text, $pattern)).Count
}

function Get-FirstGroup([string]$text, [string]$pattern) {
    $match = [regex]::Match($text, $pattern)
    if ($match.Success -and $match.Groups.Count -ge 2) { return $match.Groups[1].Value }
    return ''
}

$cp = $fixtureClasses
$results = @{}

# ==================================================================
# 4) child JVM scenarios
# ==================================================================
Write-Host ''
Write-Host '=== [4/5] child JVM scenarios ==='

# ---- A) config-driven DLL (native.lib) + native.options with log/patchdir ----
$gdA = Join-Path $base 'gamedir-config'
$nativeLogA = Join-Path $gdA 'native.log'
$optionsA = 'log=' + $nativeLogA + ',patchdir=' + $patchDir
Write-FixtureConfig $gdA $NativeDll $optionsA
$agentArgA = "-javaagent:$agentJar=nativeattach=auto"
$propLogA = "-Dpremaintest.nativeLog=$nativeLogA"
$results['config'] = Invoke-FixtureJvm 'config' @(
    $agentArgA,
    $propLogA,
    '-Dpremaintest.waitMs=30000',
    '-Dpremaintest.settleMs=2500',
    '-cp', $cp, 'premaintest.Main')
$a = $results['config']
Check 'config: child JVM exit=0' ($a.ExitCode -eq 0)
Check 'config: program prints flag=false (patched at load by native agent)' ($a.Text -match '(?m)^flag=false$')
Check 'config: fixture saw native agent ready' ($a.Text -match '(?m)^nativeReady=true$')
Check 'config: agent log has premain.native.locate source=configLib' ($a.Text -match 'premain\.native\.locate source=configLib')
Check 'config: agent log has premain.native.start' ($a.Text -match 'premain\.native\.start pid=\d+ dllSha12=[0-9a-f]{12}')
Check 'config: agent log has premain.native.spawned exit=0' ($a.Text -match 'premain\.native\.spawned exit=0')
Check 'config: no premain.native.failed' (-not ($a.Text -match 'premain\.native\.failed'))
$startIndex = Get-Index $a.Text 'premain\.native\.start'
$loadedViaIndex = Get-Index $a.Text 'loaded via premain'
$spawnedIndex = Get-Index $a.Text 'premain\.native\.spawned'
Check 'config: helper spawn is early (start before loaded via)' (
    $startIndex -ge 0 -and $loadedViaIndex -ge 0 -and $startIndex -lt $loadedViaIndex)
Check 'config: helper result is async (spawned after loaded via)' (
    $spawnedIndex -ge 0 -and $loadedViaIndex -ge 0 -and $spawnedIndex -gt $loadedViaIndex)
Check 'config: attacher helper log says load OK channel=native' ((Get-Text $a.HelperLog) -match 'load OK channel=native')
Check 'config: helper log has no JAVA_TOOL_OPTIONS pickup' (-not ((Get-Text $a.HelperLog) -match 'Picked up JAVA_TOOL_OPTIONS'))
Check 'config: agent log has premain.native.helperEnv javaToolOptions=cleared' ($a.Text -match 'premain\.native\.helperEnv javaToolOptions=cleared')
$configPid = Get-FirstGroup $a.Text '(?m)^pid=(\d+)$'
$configStartPid = Get-FirstGroup $a.Text 'premain\.native\.start pid=(\d+)'
Check 'config: premain.native.start pid equals the fixture JVM pid' (
    $configPid -ne '' -and $configPid -eq $configStartPid)
Check 'config: exactly one premain.native.start (no helper recursion)' (
    (Get-MatchCount (Get-Text $a.AgentLog) 'premain\.native\.start ') -eq 1)
Check 'config: spawned reports attempt=1' ($a.Text -match 'premain\.native\.spawned exit=0 .*attempt=1')
Check 'config: native log has agent.start' ((Get-Text $a.NativeLog) -match 'event=agent\.start')
Check 'config: native log has patch.manifest.done entries=1' ((Get-Text $a.NativeLog) -match 'event=patch\.manifest\.done .*entries=1')
Check 'config: native log has patch.apply for premaintest.Guard mode=load' (
    (Get-Text $a.NativeLog) -match 'event=patch\.apply .* mode=load name=premaintest\.Guard')
Check 'config: native log classes.summary has specEntries=1 (target JVM scale)' (
    (Get-Text $a.NativeLog) -match 'event=classes\.summary total=\d+ .*specEntries=1')
Check 'config: native log agent.ready reports patchEntries=1' (
    (Get-Text $a.NativeLog) -match 'event=agent\.ready .*patchEntries=1')
Check 'config: java guard mode still initialised (mode=BRIDGE)' ($a.Text -match 'loaded via premain \| mode=BRIDGE')

# ---- B) DLL extracted from mods/star_sword_mod-*.JAR + mode=native ----
$gdB = Join-Path $base 'gamedir-jar'
$modsDir = Join-Path $gdB 'mods'
New-Item -ItemType Directory -Force -Path $modsDir | Out-Null
New-SyntheticModJar (Join-Path $modsDir 'star_sword_mod-synthetic.JAR') 'starsword/native/win-x64/starsword_jvmti.dll' $NativeDll
$nativeLogB = Join-Path $gdB 'native.log'
$optionsB = 'log=' + $nativeLogB + ',patchdir=' + $patchDir
Write-FixtureConfig $gdB '' $optionsB
$agentArgB = "-javaagent:$agentJar=mode=native"
$propLogB = "-Dpremaintest.nativeLog=$nativeLogB"
$results['jar'] = Invoke-FixtureJvm 'jar' @(
    $agentArgB,
    $propLogB,
    '-Dpremaintest.waitMs=30000',
    '-Dpremaintest.settleMs=2500',
    '-cp', $cp, 'premaintest.Main')
$b = $results['jar']
$extracted = Join-Path $gdB ("config\star_sword\premain\native\" + $nativeDllSha12 + "\starsword_jvmti.dll")
Check 'jar: child JVM exit=0' ($b.ExitCode -eq 0)
Check 'jar: program prints flag=false (native patch applied)' ($b.Text -match '(?m)^flag=false$')
Check 'jar: fixture saw native agent ready' ($b.Text -match '(?m)^nativeReady=true$')
$extractPattern = 'premain\.native\.extract sha12=' + $nativeDllSha12
Check 'jar: agent log has premain.native.extract' ($b.Text -match $extractPattern)
Check 'jar: agent log has premain.native.locate source=modsJar' ($b.Text -match 'premain\.native\.locate source=modsJar')
Check 'jar: extracted DLL exists' (Test-Path $extracted)
Check 'jar: extracted DLL sha256 equals source DLL' (
    (Test-Path $extracted) -and ((Get-FileHash $extracted -Algorithm SHA256).Hash.ToLowerInvariant() -eq $nativeDllSha))
Check 'jar: agent log has premain.native.spawned exit=0' ($b.Text -match 'premain\.native\.spawned exit=0')
Check 'jar: mode=native skips java guard (loaded via premain | mode=NATIVE)' ($b.Text -match 'loaded via premain \| mode=NATIVE')
Check 'jar: native-only readiness line present' ($b.Text -match 'ready \(native-only')
Check 'jar: native log has agent.start' ((Get-Text $b.NativeLog) -match 'event=agent\.start')
Check 'jar: native log has patch.manifest.done entries=1' ((Get-Text $b.NativeLog) -match 'event=patch\.manifest\.done .*entries=1')
Check 'jar: native log has patch.apply for premaintest.Guard' (
    (Get-Text $b.NativeLog) -match 'event=patch\.apply .*name=premaintest\.Guard')
Check 'jar: no premain.native.failed' (-not ($b.Text -match 'premain\.native\.failed'))
$jarPid = Get-FirstGroup $b.Text '(?m)^pid=(\d+)$'
$jarStartPid = Get-FirstGroup $b.Text 'premain\.native\.start pid=(\d+)'
Check 'jar: premain.native.start pid equals the fixture JVM pid' (
    $jarPid -ne '' -and $jarPid -eq $jarStartPid)
Check 'jar: exactly one premain.native.start (no helper recursion)' (
    (Get-MatchCount (Get-Text $b.AgentLog) 'premain\.native\.start ') -eq 1)
Check 'jar: helper log has no JAVA_TOOL_OPTIONS pickup' (-not ((Get-Text $b.HelperLog) -match 'Picked up JAVA_TOOL_OPTIONS'))
Check 'jar: spawned reports attempt=1' ($b.Text -match 'premain\.native\.spawned exit=0 .*attempt=1')

# ---- C) explicit DLL path in the agent option ----
$gdC = Join-Path $base 'gamedir-explicit'
$nativeLogC = Join-Path $gdC 'native.log'
$optionsC = 'log=' + $nativeLogC + ',patchdir=' + $patchDir
Write-FixtureConfig $gdC '' $optionsC
$agentArgC = "-javaagent:$agentJar=nativeattach=$NativeDll"
$propLogC = "-Dpremaintest.nativeLog=$nativeLogC"
$results['explicit'] = Invoke-FixtureJvm 'explicit' @(
    $agentArgC,
    $propLogC,
    '-Dpremaintest.waitMs=30000',
    '-Dpremaintest.settleMs=2500',
    '-cp', $cp, 'premaintest.Main')
$c = $results['explicit']
Check 'explicit: child JVM exit=0' ($c.ExitCode -eq 0)
Check 'explicit: program prints flag=false' ($c.Text -match '(?m)^flag=false$')
Check 'explicit: agent log has premain.native.locate source=explicit' ($c.Text -match 'premain\.native\.locate source=explicit')
Check 'explicit: agent log has premain.native.spawned exit=0' ($c.Text -match 'premain\.native\.spawned exit=0')
Check 'explicit: native log has patch.apply for premaintest.Guard' (
    (Get-Text $c.NativeLog) -match 'event=patch\.apply .*name=premaintest\.Guard')
$explicitPid = Get-FirstGroup $c.Text '(?m)^pid=(\d+)$'
$explicitStartPid = Get-FirstGroup $c.Text 'premain\.native\.start pid=(\d+)'
Check 'explicit: premain.native.start pid equals the fixture JVM pid' (
    $explicitPid -ne '' -and $explicitPid -eq $explicitStartPid)
Check 'explicit: helper log has no JAVA_TOOL_OPTIONS pickup' (-not ((Get-Text $c.HelperLog) -match 'Picked up JAVA_TOOL_OPTIONS'))

# ---- D) negative: configured DLL path does not exist ----
$gdD = Join-Path $base 'gamedir-missing'
$nativeLogD = Join-Path $gdD 'native.log'
$optionsD = 'log=' + $nativeLogD + ',patchdir=' + $patchDir
Write-FixtureConfig $gdD (Join-Path $gdD 'no-such.dll') $optionsD
$propLogD = "-Dpremaintest.nativeLog=$nativeLogD"
$results['missing'] = Invoke-FixtureJvm 'missing' @(
    "-javaagent:$agentJar=nativeattach=auto",
    $propLogD,
    '-Dpremaintest.waitMs=6000',
    '-Dpremaintest.settleMs=0',
    '-cp', $cp, 'premaintest.Main')
$d = $results['missing']
Check 'missing: child JVM exit=0 (premain not broken by missing DLL)' ($d.ExitCode -eq 0)
Check 'missing: program prints flag=true (nothing patched)' ($d.Text -match '(?m)^flag=true$')
Check 'missing: fixture never saw a native agent' ($d.Text -match '(?m)^nativeReady=false$')
Check 'missing: agent log has premain.native.disabled reason=libNotFound' ($d.Text -match 'premain\.native\.disabled reason=libNotFound')
Check 'missing: no premain.native.start (nothing spawned)' (-not ($d.Text -match 'premain\.native\.start'))
Check 'missing: no native.log written' (-not (Test-Path $d.NativeLog))
Check 'missing: premain still initialised the java guard (mode=BRIDGE)' ($d.Text -match 'loaded via premain \| mode=BRIDGE')

# ---- E) regression: no nativeattach option at all ----
$results['none'] = Invoke-FixtureJvm 'none' @(
    "-javaagent:$agentJar",
    '-Dpremaintest.waitMs=1000',
    '-Dpremaintest.settleMs=0',
    '-cp', $cp, 'premaintest.Main')
$e = $results['none']
Check 'none: child JVM exit=0' ($e.ExitCode -eq 0)
Check 'none: program prints flag=true' ($e.Text -match '(?m)^flag=true$')
Check 'none: zero premain.native.* log lines (option absent = old behaviour)' (-not ($e.Text -match 'premain\.native\.'))
Check 'none: default mode still BRIDGE' ($e.Text -match 'loaded via premain \| mode=BRIDGE')

# ---- F) nativeattach=off explicitly disables it ----
$results['off'] = Invoke-FixtureJvm 'off' @(
    "-javaagent:$agentJar=mode=native,nativeattach=off",
    '-Dpremaintest.waitMs=1000',
    '-Dpremaintest.settleMs=0',
    '-cp', $cp, 'premaintest.Main')
$f = $results['off']
Check 'off: child JVM exit=0' ($f.ExitCode -eq 0)
Check 'off: program prints flag=true' ($f.Text -match '(?m)^flag=true$')
Check 'off: agent log has premain.native.disabled reason=disabledByOption' ($f.Text -match 'premain\.native\.disabled reason=disabledByOption')
Check 'off: no premain.native.start' (-not ($f.Text -match 'premain\.native\.start'))
Check 'off: mode=native without native still exits premain cleanly' ($f.Text -match 'ready \(native-only')

# ---- G) real-machine shape: JAVA_TOOL_OPTIONS carries our -javaagent; helper env must be cleaned ----
# This is the regression test for the first real-client failure: the spawned helper inherited
# JAVA_TOOL_OPTIONS, re-ran this premain and spawned another helper (recursion), then attached the
# native agent to the helper JVM instead of the game JVM.
$gdG = Join-Path $base 'gamedir-env'
$nativeLogG = Join-Path $gdG 'native.log'
$optionsG = 'log=' + $nativeLogG + ',patchdir=' + $patchDir
Write-FixtureConfig $gdG $NativeDll $optionsG
$propLogG = "-Dpremaintest.nativeLog=$nativeLogG"
$envAgent = "-javaagent:$agentJar=nativeattach=auto"
$results['env'] = Invoke-FixtureJvm 'env' @(
    $propLogG,
    '-Dpremaintest.waitMs=30000',
    '-Dpremaintest.settleMs=2500',
    '-cp', $cp, 'premaintest.Main') @{ JAVA_TOOL_OPTIONS = $envAgent }
$g = $results['env']
Check 'env: child JVM exit=0' ($g.ExitCode -eq 0)
Check 'env: child JVM really picked up JAVA_TOOL_OPTIONS' ($g.Text -match 'Picked up JAVA_TOOL_OPTIONS')
Check 'env: program prints flag=false (native patch applied in the child JVM)' ($g.Text -match '(?m)^flag=false$')
Check 'env: fixture saw native agent ready' ($g.Text -match '(?m)^nativeReady=true$')
Check 'env: exactly one premain.native.start (no recursive helper chain)' (
    (Get-MatchCount (Get-Text $g.AgentLog) 'premain\.native\.start ') -eq 1)
$envPid = Get-FirstGroup $g.Text '(?m)^pid=(\d+)$'
$envStartPid = Get-FirstGroup $g.Text 'premain\.native\.start pid=(\d+)'
Check 'env: premain.native.start pid equals the child JVM pid' (
    $envPid -ne '' -and $envPid -eq $envStartPid)
Check 'env: helper env cleaned (premain.native.helperEnv javaToolOptions=cleared)' (
    $g.Text -match 'premain\.native\.helperEnv javaToolOptions=cleared')
Check 'env: helper log has NO "Picked up JAVA_TOOL_OPTIONS"' (
    -not ((Get-Text $g.HelperLog) -match 'Picked up JAVA_TOOL_OPTIONS'))
Check 'env: helper log says load OK channel=native' ((Get-Text $g.HelperLog) -match 'load OK channel=native')
Check 'env: spawned reports exit=0 attempt=1' ($g.Text -match 'premain\.native\.spawned exit=0 .*attempt=1')
Check 'env: no premain.native.disabled reason=helperProcess (helper never re-ran premain)' (
    -not ($g.Text -match 'premain\.native\.disabled reason=helperProcess'))
Check 'env: native log has patch.apply for premaintest.Guard' (
    (Get-Text $g.NativeLog) -match 'event=patch\.apply .*name=premaintest\.Guard')
Check 'env: no premain.native.failed' (-not ($g.Text -match 'premain\.native\.failed'))

# ---- H) retry path: invalid DLL -> helper fails twice, premain stays healthy ----
$gdH = Join-Path $base 'gamedir-retry'
New-Item -ItemType Directory -Force -Path $gdH | Out-Null
$fakeDll = Join-Path $gdH 'fake_jvmti.dll'
[System.IO.File]::WriteAllBytes($fakeDll, [byte[]](1..64))
$nativeLogH = Join-Path $gdH 'native.log'
$optionsH = 'log=' + $nativeLogH + ',patchdir=' + $patchDir
Write-FixtureConfig $gdH $fakeDll $optionsH
$propLogH = "-Dpremaintest.nativeLog=$nativeLogH"
$results['retry'] = Invoke-FixtureJvm 'retry' @(
    "-javaagent:$agentJar=nativeattach=auto",
    $propLogH,
    '-Dpremaintest.waitMs=5000',
    '-Dpremaintest.settleMs=0',
    '-cp', $cp, 'premaintest.Main')
$h = $results['retry']
Check 'retry: child JVM exit=0 (premain not broken by a failing helper)' ($h.ExitCode -eq 0)
Check 'retry: program prints flag=true (nothing patched)' ($h.Text -match '(?m)^flag=true$')
Check 'retry: agent log has premain.native.retry attempt=1' ($h.Text -match 'premain\.native\.retry attempt=1 ')
Check 'retry: final failure reports attempt=2 attempts=2' (
    $h.Text -match 'premain\.native\.failed .*attempt=2 attempts=2')
Check 'retry: no premain.native.spawned' (-not ($h.Text -match 'premain\.native\.spawned'))
Check 'retry: attempt-1 helper log exists' (Test-Path $h.HelperLog)
Check 'retry: attempt-2 helper log exists (retry really ran)' (Test-Path $h.HelperLog2)
Check 'retry: attempt-2 helper log has no JAVA_TOOL_OPTIONS pickup' (
    -not ((Get-Text $h.HelperLog2) -match 'Picked up JAVA_TOOL_OPTIONS'))
Check 'retry: native.log absent (native never loaded)' (-not (Test-Path $h.NativeLog))
Check 'retry: premain still initialised the java guard (mode=BRIDGE)' ($h.Text -match 'loaded via premain \| mode=BRIDGE')

# ==================================================================
# 5) summary
# ==================================================================
Write-Host ''
Write-Host '=== [5/5] summary ==='
Write-Host "  artifacts: $base"
if ($script:failures -eq 0) {
    Write-Host "SS PREMAIN NATIVEATTACH SELFTEST OK ($($script:checks) checks)"
    exit 0
}
Write-Host "SS PREMAIN NATIVEATTACH SELFTEST FAILED ($($script:failures) of $($script:checks) checks failed)"
foreach ($key in @('config', 'jar', 'explicit', 'missing', 'none', 'off', 'env', 'retry')) {
    if ($results.ContainsKey($key) -and $results[$key].ExitCode -ne 0) {
        Write-Host "  --- child JVM '$key' output ---"
        Write-Host $results[$key].Text
    }
}
foreach ($key in @('config', 'jar', 'explicit', 'env', 'retry')) {
    if ($results.ContainsKey($key)) {
        $helper = Get-Text $results[$key].HelperLog
        if ($helper) { Write-Host "  --- helper log ($key) ---"; Write-Host $helper }
        $helper2 = Get-Text $results[$key].HelperLog2
        if ($helper2) { Write-Host "  --- helper log attempt2 ($key) ---"; Write-Host $helper2 }
    }
}
exit 1
