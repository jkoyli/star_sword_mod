<#
.SYNOPSIS
  P4-F5 注入 API / Agent_OnAttach / GetEnv native hook 离线自检。

.DESCRIPTION
  report 记录 / deny 拒绝 / E1–E7 豁免 / 未知调用 fail-open / hook 失败不崩；
  attachguard 的 native Agent_OnAttach 解析覆盖（GetProcAddress）也会实测。
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$DllPath = "",
    [switch]$Build,
    [switch]$Keep
)

$ErrorActionPreference = 'Continue'
$script:Failures = New-Object System.Collections.ArrayList
$script:CheckCount = 0

function Write-Info([string]$msg) { Write-Host ("[injectguard] " + $msg) }
function Write-Ok([string]$msg) { $script:CheckCount++; Write-Host ("[ ok ] " + $msg) }
function Add-Failure([string]$msg) {
    [void]$script:Failures.Add($msg)
    Write-Host ("[FAIL] " + $msg) -ForegroundColor Red
}
function Check([bool]$condition, [string]$msg) {
    if ($condition) { Write-Ok $msg } else { Add-Failure $msg }
}
function Read-Log([string]$path) {
    if (Test-Path -LiteralPath $path) { return (Get-Content -LiteralPath $path -Raw) }
    return ''
}
function Wait-For([scriptblock]$probe, [int]$timeoutSeconds, [string]$what) {
    $deadline = (Get-Date).AddSeconds($timeoutSeconds)
    while ((Get-Date) -lt $deadline) {
        if (& $probe) { return $true }
        Start-Sleep -Milliseconds 100
    }
    Write-Host ("       timeout waiting for " + $what) -ForegroundColor Red
    return $false
}
function Find-Jdk17([string]$explicit) {
    $candidates = @()
    if ($explicit) { $candidates += $explicit }
    if ($env:JDK_HOME) { $candidates += $env:JDK_HOME }
    $candidates += 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
    if ($env:JAVA_HOME) { $candidates += $env:JAVA_HOME }
    foreach ($candidate in $candidates) {
        if ($candidate -and (Test-Path (Join-Path $candidate 'bin\javac.exe')) -and
            (Test-Path (Join-Path $candidate 'include\jvmti.h'))) {
            return $candidate
        }
    }
    throw 'JDK 17 (with include/jvmti.h) not found. Pass -JdkHome.'
}

$repo = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
$jdk = Find-Jdk17 $JdkHome
$toolchainBin = "$env:LOCALAPPDATA\native-toolchain\msys2\mingw64\bin"
$cmake = Join-Path $toolchainBin 'cmake.exe'
$gcc = Join-Path $toolchainBin 'gcc.exe'
if (-not $DllPath) {
    $DllPath = Join-Path $repo 'native\starsword_jvmti\build-ag\starsword_jvmti.dll'
}
if ($Build -or -not (Test-Path $DllPath)) {
    if (-not (Test-Path $cmake)) { throw "cmake not found: $cmake" }
    $env:PATH = $toolchainBin + ';' + $env:PATH
    & $cmake --build (Join-Path $repo 'native\starsword_jvmti\build-ag') | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'cmake build failed' }
}
if (-not (Test-Path $DllPath)) { throw "DLL not found: $DllPath" }
Write-Info ("JDK=" + $jdk + " DLL=" + $DllPath)

$work = Join-Path $env:TEMP ("ss-injectguard-" + (Get-Date -Format 'yyyyMMdd-HHmmss'))
New-Item -ItemType Directory -Force -Path $work | Out-Null
$fixtureSrc = Join-Path $repo 'native\starsword_jvmti\selftest\src\starsword\selftest'
$classes = Join-Path $work 'classes'
New-Item -ItemType Directory -Force -Path $classes | Out-Null
& (Join-Path $jdk 'bin\javac.exe') -encoding UTF-8 -d $classes `
    (Join-Path $fixtureSrc 'GuardFixture.java') `
    (Join-Path $fixtureSrc 'GuardTarget.java') *> (Join-Path $work 'javac.txt')
if ($LASTEXITCODE -ne 0) {
    Get-Content (Join-Path $work 'javac.txt') | ForEach-Object { Write-Host $_ }
    throw 'fixture javac failed'
}
$fixtureDll = Join-Path $work 'guard_fixture.dll'
$env:PATH = $toolchainBin + ';' + $env:PATH
& $gcc -shared -O2 -std=c11 `
    -I (Join-Path $jdk 'include') -I (Join-Path $jdk 'include\win32') `
    (Join-Path $fixtureSrc 'guard_fixture.c') -o $fixtureDll
if ($LASTEXITCODE -ne 0) { throw 'fixture gcc failed' }
Write-Ok 'fixture classes + guard_fixture.dll ready'

# ---- tiny java agent jars (A=outside libraries, B=under mods) + attacher ----
function New-AgentJar([string]$agentClass, [string]$jarPath, [string]$dir) {
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $src = Join-Path $dir ($agentClass + '.java')
    $text = @"
public final class $agentClass {
    private $agentClass() { }
    public static void agentmain(String options, java.lang.instrument.Instrumentation inst) {
        System.out.println("TINY_AGENT_ATTACHED class=$agentClass options=" + options);
        System.out.flush();
    }
}
"@
    [System.IO.File]::WriteAllText($src, $text, (New-Object System.Text.UTF8Encoding($false)))
    & (Join-Path $jdk 'bin\javac.exe') -encoding UTF-8 -d $dir $src
    if ($LASTEXITCODE -ne 0) { throw 'tiny agent compile failed' }
    $manifest = Join-Path $dir 'MANIFEST.MF'
    [System.IO.File]::WriteAllText($manifest,
        "Manifest-Version: 1.0`r`nAgent-Class: $agentClass`r`n`r`n",
        (New-Object System.Text.UTF8Encoding($false)))
    New-Item -ItemType Directory -Force -Path (Split-Path -Parent $jarPath) | Out-Null
    & (Join-Path $jdk 'bin\jar.exe') cfm $jarPath $manifest -C $dir ($agentClass + '.class')
    if ($LASTEXITCODE -ne 0) { throw 'tiny agent jar failed' }
}
New-AgentJar 'SsTinyAgentA' (Join-Path $work 'libraries\ss-tiny-outside.jar') (Join-Path $work 'tinyA')
New-AgentJar 'SsTinyAgentB' (Join-Path $work 'mods\ss-tiny-mods.jar') (Join-Path $work 'tinyB')
$attacherDir = Join-Path $work 'attacher'
New-Item -ItemType Directory -Force -Path $attacherDir | Out-Null
$attacherSrc = Join-Path $attacherDir 'SsAttach.java'
$attacherText = @'
import com.sun.tools.attach.VirtualMachine;

public final class SsAttach {
    private SsAttach() { }
    public static void main(String[] args) throws Exception {
        String pid = args[0];
        String jar = args[1];
        String options = args.length > 2 ? args[2] : "";
        VirtualMachine vm = VirtualMachine.attach(pid);
        try {
            vm.loadAgent(jar, options);
            System.out.println("SS_ATTACH_OK pid=" + pid);
        } finally {
            vm.detach();
        }
    }
}
'@
[System.IO.File]::WriteAllText($attacherSrc, $attacherText,
    (New-Object System.Text.UTF8Encoding($false)))
& (Join-Path $jdk 'bin\javac.exe') -encoding UTF-8 -d $attacherDir $attacherSrc
if ($LASTEXITCODE -ne 0) { throw 'attacher compile failed' }

# foreign native agent DLL: exports Agent_OnAttach (for native attach coverage test)
$foreignDll = Join-Path $work 'foreign_native_agent.dll'
$foreignSrc = Join-Path $work 'foreign_agent.c'
$foreignText = @'
#include <windows.h>
__declspec(dllexport) int __stdcall Agent_OnAttach(void *vm, char *options, void *reserved)
{
    (void)vm; (void)options; (void)reserved;
    return 0;
}
'@
[System.IO.File]::WriteAllText($foreignSrc, $foreignText,
    (New-Object System.Text.UTF8Encoding($false)))
& $gcc -shared -O2 $foreignSrc -o $foreignDll
if ($LASTEXITCODE -ne 0) { throw 'foreign agent gcc failed' }
Write-Ok 'tiny agent jars + attacher + foreign native agent DLL ready'

$attachClasses = Join-Path $repo 'tools\jvmti-attach\build\classes'
if (-not (Test-Path (Join-Path $attachClasses 'starsword\attach\StarSwordAttach.class'))) {
    New-Item -ItemType Directory -Force -Path $attachClasses | Out-Null
    $attachSrc = Join-Path $repo 'tools\jvmti-attach\src\starsword\attach'
    & (Join-Path $jdk 'bin\javac.exe') -encoding UTF-8 -d $attachClasses `
        (Get-ChildItem -LiteralPath $attachSrc -Filter *.java | ForEach-Object { $_.FullName })
    if ($LASTEXITCODE -ne 0) { throw 'jvmti-attach compile failed' }
}

$java = Join-Path $jdk 'bin\java.exe'
function Write-Policy([string]$dir, [string]$injectMode, [string]$tier = '1') {
    $cfg = Join-Path $dir 'config\star_sword'
    New-Item -ItemType Directory -Force -Path $cfg | Out-Null
    $text = "injectguard`t$injectMode`njvmtilock.mode`treport`npluginguard.tier`t$tier`n"
    [System.IO.File]::WriteAllText((Join-Path $cfg 'policy.state.tsv'), $text,
        (New-Object System.Text.UTF8Encoding($false)))
}
function Start-Target([string]$name, [string]$injectMode, [string]$agentOptions, [string]$tier = '1') {
    $dir = Join-Path $work $name
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    Write-Policy $dir $injectMode $tier
    $log = Join-Path $dir 'agent.log'
    $go = Join-Path $dir 'go'
    $out = Join-Path $dir 'out.txt'
    $ready = Join-Path $dir 'ready'
    $options = "log=$log,$agentOptions,attachguardready=$ready"
    $args = @(
        ('-Dss.fixture.dll=' + $fixtureDll),
        ('-agentpath:' + $DllPath + '=' + $options),
        '-cp', $classes, 'starsword.selftest.GuardTarget', 'f5', $go, $injectMode
    )
    $proc = Start-Process -FilePath $java -ArgumentList $args -WorkingDirectory $dir `
        -PassThru -RedirectStandardOutput $out
    if (-not (Wait-For { (Test-Path $out) -and ((Read-Log $out) -match 'READY') } 30 ($name + ' READY'))) {
        Add-Failure ("case " + $name + ": target JVM READY timeout")
    }
    $pidVal = 0
    if (Test-Path $out) {
        $m = [regex]::Match((Read-Log $out), 'PID=(\d+)')
        if ($m.Success) { $pidVal = [int]$m.Groups[1].Value }
    }
    return [pscustomobject]@{
        Name = $name; Dir = $dir; Proc = $proc; Log = $log; Go = $go; Out = $out
        Status = (Join-Path $dir 'guards-native.status')
        AttachStatus = (Join-Path $dir 'attachguard.status'); Pid = $pidVal
    }
}
function Invoke-LoadAgent($target, [int]$pidVal, [string]$jar, [string]$outSuffix) {
    $outPath = Join-Path $target.Dir ('attach-' + $outSuffix + '.txt')
    & $java -cp $attacherDir SsAttach ([string]$pidVal) $jar '' *> $outPath
    return [pscustomobject]@{
        Exit = $LASTEXITCODE; Log = (Read-Log $outPath)
    }
}
function Start-Result($target, [string]$label) {
    if (-not (Test-Path $target.Go)) {
        Set-Content -LiteralPath $target.Go -Value 'go' -Encoding Ascii
    }
    $seen = Wait-For { (Read-Log $target.Out) -match 'F5 env=' } 60 ($label + ' result line')
    if (-not $seen) { Add-Failure ("case " + $label + ": F5 result line timeout") }
    # 状态线程 1s 周期；等它把本次调用计数写盘后再读（target 还会再活 2.5s）。
    Start-Sleep -Milliseconds 1300
}
function Complete-Target($target, [string]$label) {
    $exited = $target.Proc.WaitForExit(60000)
    if (-not $exited) {
        try { $target.Proc.Kill() } catch { }
    }
    Check $exited ("case " + $label + ": JVM exited before timeout (no deadlock)")
    $text = Read-Log $target.Out
    Check (($text -match 'DONE') -and ($text -notmatch 'EXCEPTION_ACCESS_VIOLATION|hs_err|fatal error')) `
        ("case " + $label + ": JVM healthy (DONE, no crash)")
    return $text
}

# =====================================================================
# case report: 10 API + GetEnv 真实调用 -> 记录后放行；Agent_OnAttach 记录放行
# =====================================================================
$r = Start-Target 'report' 'report' 'attachguard=audit,attachguardwait=0'
$rPid = 0
if (Test-Path $r.Out) { $m = [regex]::Match((Read-Log $r.Out), 'PID=(\d+)'); if ($m.Success) { $rPid = [int]$m.Groups[1].Value } }
Start-Sleep -Milliseconds 1800
$attachR = Invoke-LoadAgent $r $rPid (Join-Path $work 'mods\ss-tiny-mods.jar') 'mods'
Check ($attachR.Exit -eq 0) ("report: Agent_OnAttach(foreign mods jar) allowed (actual exit " + $attachR.Exit + ")")
Start-Result $r 'report'
$rLog = Read-Log $r.Log
$rStatus = Read-Log $r.Status
$rAttachStatus = Read-Log $r.AttachStatus
$rText = Complete-Target $r 'report'
$rStatusFinal = Read-Log $r.Status
Check ($rText -match 'F5 env=0 apc=1 unknown=1 selfThreadApc=1 hookFail=0') `
    'report: GetEnv/QueueUserAPC succeed; unknown caller fail-open; hook-fail no crash'
Check ($rText -match 'selfVerdict=0 platformVerdict=1 unknownVerdict=2 outOfScopeVerdict=3 reportVerdict=4') `
    'report: native classifier E1–E7 (self/platform/unknown/out-of-scope/report)'
Check ($rLog -match 'event=injectguard\.install ok=1 point=get_env') 'report: log GetEnv hook installed'
Check ($rLog -match 'event=injectguard\.install ok=1 point=queue_user_apc') 'report: log QueueUserAPC hook installed'
Check ($rLog -match 'event=injectguard\.report point=queue_user_apc caller=.* allowed=1') `
    'report: log injectguard.report for foreign API call'
Check ($rLog -match 'event=injectguard\.report point=agent_on_attach caller=.* allowed=1') `
    'report: log injectguard.report for Agent_OnAttach'
Check ($rLog -match 'event=injectguard\.unknown point=queue_user_apc') 'report: log injectguard.unknown for unknown caller'
Check ($rLog -match 'event=injectguard\.install ok=0 point=selftest reason=selftest-simulated action=failOpen') `
    'report: simulated hook failure logs failOpen and JVM continues'
Check ($rStatus -match 'injectguard: mode=report native=installed points=12 injectApis=10 hooks=12/12') `
    'report: status injectguard native=installed hooks=12/12'
Check ($rStatusFinal -match 'report=[1-9]') 'report: status report counter incremented'
Check ($rAttachStatus -match 'covers=java-agent\+getprocaddr-agent-on-attach') `
    'report: attachguard status covers includes native getprocaddr coverage'
Check ($rAttachStatus -match 'armed=1') 'report: attachguard armed (audit)'

# =====================================================================
# case report-tier3: 第三档 tier=3 不改变 F5 安装/判定/状态
# =====================================================================
$t3 = Start-Target 'report-tier3' 'report' 'attachguard=audit,attachguardwait=0' '3'
Start-Result $t3 'report-tier3'
$t3Log = Read-Log $t3.Log
$t3Status = Read-Log $t3.Status
$t3Text = Complete-Target $t3 'report-tier3'
Check ($t3Text -match 'F5 env=0 apc=1 unknown=1 selfThreadApc=1 hookFail=0') `
    'tier=3: F5 report decision unchanged (GetEnv/QueueUserAPC allowed, unknown fail-open)'
Check ($t3Log -match 'event=injectguard\.install ok=1 point=queue_user_apc') `
    'tier=3: F5 hook still installed'
Check ($t3Log -match 'event=injectguard\.report point=queue_user_apc caller=.* allowed=1') `
    'tier=3: F5 report log still present'
Check ($t3Status -match 'injectguard: mode=report native=installed') `
    'tier=3: F5 status native=installed (independent of pluginguard.tier)'

# =====================================================================
# case deny: 已识别外来调用方拒绝；未知/我方线程/平台放行；out-of-scope 放行
# =====================================================================
$d = Start-Target 'deny' 'deny' 'attachguard=audit,attachguardwait=0'
$dPid = 0
if (Test-Path $d.Out) { $m = [regex]::Match((Read-Log $d.Out), 'PID=(\d+)'); if ($m.Success) { $dPid = [int]$m.Groups[1].Value } }
Start-Sleep -Milliseconds 1800
$attachOut = Invoke-LoadAgent $d $dPid (Join-Path $work 'libraries\ss-tiny-outside.jar') 'outside'
Check ($attachOut.Exit -eq 0) ("deny: out-of-scope Agent_OnAttach allowed (actual exit " + $attachOut.Exit + ")")
$attachMods = Invoke-LoadAgent $d $dPid (Join-Path $work 'mods\ss-tiny-mods.jar') 'mods'
Check ($attachMods.Exit -ne 0) ("deny: foreign mods Agent_OnAttach rejected (actual exit " + $attachMods.Exit + ")")
Start-Result $d 'deny'
$dLog = Read-Log $d.Log
$dStatus = Read-Log $d.Status
$dText = Complete-Target $d 'deny'
$dStatusFinal = Read-Log $d.Status
Check ($dText -match 'F5 env=-3 apc=0 unknown=1 selfThreadApc=1 hookFail=0') `
    'deny: GetEnv returns JNI_EVERSION; foreign QueueUserAPC fails; unknown/self-thread fail-open'
Check ($dText -match 'selfVerdict=0 platformVerdict=1 unknownVerdict=2 outOfScopeVerdict=3 reportVerdict=5') `
    'deny: native classifier foreign=deny; self/platform/unknown/out-of-scope exempt'
Check ($dLog -match 'event=injectguard\.deny point=get_env caller=.* allowed=0') `
    'deny: log injectguard.deny for GetEnv'
Check ($dLog -match 'event=injectguard\.deny point=queue_user_apc caller=.* allowed=0') `
    'deny: log injectguard.deny for QueueUserAPC'
Check ($dLog -match 'event=injectguard\.deny point=agent_on_attach caller=.* allowed=0') `
    'deny: log injectguard.deny for Agent_OnAttach'
Check ($dLog -match 'event=injectguard\.outofscope point=agent_on_attach') `
    'deny: log injectguard.outofscope for jar outside mods'
Check ($dLog -match 'event=injectguard\.unknown point=queue_user_apc') `
    'deny: unknown caller still fail-open with injectguard.unknown'
Check ($dLog -notmatch 'event=injectguard\.deny point=queue_user_apc caller=GuardFixture') `
    'deny: E4-marked self thread not denied'
Check ($dStatus -match 'injectguard: mode=deny native=installed') 'deny: status injectguard native=installed'
Check ($dStatusFinal -match 'deny=[1-9]' -and $dStatusFinal -match 'unknown=[1-9]' -and $dStatusFinal -match 'exempt=[1-9]') `
    'deny: status deny/unknown/exempt counters incremented'

# =====================================================================
# case native-block: attachguard=block + 外来 DLL 解析 Agent_OnAttach 被阻止
# =====================================================================
$n = Start-Target 'native-block' 'report' 'attachguard=block,sskey=0123456789abcdef0123456789abcdef,attachguardwait=0'
$nPid = 0
if (Test-Path $n.Out) { $m = [regex]::Match((Read-Log $n.Out), 'PID=(\d+)'); if ($m.Success) { $nPid = [int]$m.Groups[1].Value } }
$armed = Wait-For { (Read-Log $n.Log) -match 'event=attachguard\.coverage ok=1' } 20 'attachguard native coverage'
Check $armed 'native-block: GetProcAddress(Agent_OnAttach) coverage hook installed'
$nativeAttachOut = Join-Path $n.Dir 'native-attach.txt'
& $java -cp $attachClasses starsword.attach.StarSwordAttach --pid ([string]$nPid) `
    --lib $foreignDll --no-fallback --skip-wait --once `
    --log (Join-Path $n.Dir 'native-attach.log') *> $nativeAttachOut
$nativeExit = $LASTEXITCODE
Check ($nativeExit -ne 0) ("native-block: foreign native loadAgentPath rejected (actual exit " + $nativeExit + ")")
$nLog = Read-Log $n.Log
Check ($nLog -match 'event=attachguard\.native\.blocked symbol=Agent_OnAttach module=.*foreign_native_agent\.dll') `
    'native-block: log attachguard.native.blocked for foreign native agent'
Start-Result $n 'native-block'
$nAttachStatus = Read-Log $n.AttachStatus
$null = Complete-Target $n 'native-block'
Check ($nAttachStatus -match 'covers=java-agent\+getprocaddr-agent-on-attach') `
    'native-block: status covers reflects native coverage honestly'

Write-Host ''
if ($script:Failures.Count -eq 0) {
    Write-Host ("SS_JYMTI INJECTGUARD SELFTEST OK (" + $script:CheckCount + " checks)") -ForegroundColor Green
    if ($Keep) { Write-Info ("kept: " + $work) }
    exit 0
}
Write-Host ("SS_JYMTI INJECTGUARD SELFTEST FAILED (" + $script:Failures.Count + " failures, " +
    $script:CheckCount + " checks)") -ForegroundColor Red
Write-Info ("work dir: " + $work)
exit 1
