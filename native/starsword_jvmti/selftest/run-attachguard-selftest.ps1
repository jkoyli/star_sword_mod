<#
.SYNOPSIS
  ⑩ attachguard 的离线联调（纯 JDK + 合成 fixture，不需要游戏）：-agentpath 直启 + 真实 attach。

.DESCRIPTION
  验证 Phase B（block 可选，默认 audit）：
    a. audit 档：hook 装上（attachguard.armed）、真实 attach 一次
       -> 有 `attachguard.audit call=1 ... trusted=?`、attach 成功、JVM 不崩；
    b. block 档：带对 sskey 放行；外来 attach 返回非 0（attach 侧真实失败）并记
       `attachguard.blocked ... source=unknown`；JVM 不崩、不卡死；
    c. off 档：不装 hook（attachguard.off action=noHook），无 attachguard.armed，
       attach 仍然成功（守卫不存在 = 老行为）；
    d. 默认档（不给 attachguard=）：等于 audit（audit 是默认值，最小干预的可观测档）；
    e. 长跑：SoakMain 在 audit 档下跑 -SoakSeconds（默认 60）秒，期间再 attach 一次，
       断言 0 崩溃 / 0 死锁 / 进程正常退出；
    f. native 入口回归：`tools/jvmti-attach --lib` 不经过 instrument.dll，block 也不拦它；
    g. block + trust 路径命中（无 sskey）放行；
    h. trust 路径命中但 SHA 写错：native 仍按路径放行（SHA 变不回滚）；
    i. trust TSV 缺失：记 unavailable，只剩 sskey，attach 仍按档位放行；
    j. block + 无 key + 无 trust + 无就绪文件：先按 audit 装 hook（ready.pending），
       超时 -> `attachguard.degraded reason=ready-timeout`，保持 audit、不拒绝；
    k. log 档：识别但放行，记 reason=untrusted(dryrun)；
    l. 就绪文件在启动前就位（ready early）-> 直接提升 block；
    m. 就绪文件晚到（ready late）-> 先 audit，读到后提升 block，之后外来 attach 被拒；
    n. 就绪文件 skew（ts 早于本进程启动）-> 视为未就绪，保持 audit；
    o. 就绪文件写 mode=audit -> 明确不提升（panic 语义）；
    p. `-Dstar_sword.attachguard=off` 命令行 panic + 就绪文件 mode=block -> 不装 hook、不提升。

  attach 侧用仓库自带 `tools/jvmti-attach`（build/classes 已编译；缺了就现场编译）。
  本脚本只断言"日志 + 退出码 + 进程存活"，不读游戏状态。

.PARAMETER JdkHome
  JDK17 路径。默认：$env:JDK_HOME > 已知本地 JDK17 > $env:JAVA_HOME。

.PARAMETER DllPath
  starsword_jvmti.dll 路径。默认 <repo>\native\starsword_jvmti\build-ag\starsword_jvmti.dll。

.PARAMETER Build
  先用本机 MinGW 工具链 + cmake 构建（输出到 build-ag）。

.PARAMETER SoakSeconds
  长跑秒数（默认 60；真机 10 分钟请传 600）。

.PARAMETER Keep
  保留临时工作目录（类 / agent 日志 / attach 日志 / 控制台输出）。

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-attachguard-selftest.ps1 -Build
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$DllPath = "",
    [switch]$Build,
    [int]$SoakSeconds = 60,
    [switch]$Keep
)

$ErrorActionPreference = 'Continue'
$script:Failures = New-Object System.Collections.ArrayList
$script:CheckCount = 0

function Write-Info([string]$msg) { Write-Host ("[attachguard] " + $msg) }
function Write-Ok([string]$msg) { $script:CheckCount++; Write-Host ("[ ok ] " + $msg) }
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
        if ($candidate -and (Test-Path (Join-Path $candidate 'bin\javac.exe')) -and
            (Test-Path (Join-Path $candidate 'include\jvmti.h'))) {
            return $candidate
        }
    }
    throw 'JDK 17 (with include/jvmti.h) not found. Pass -JdkHome.'
}

$repo = Split-Path -Parent (Split-Path -Parent (Split-Path -Parent $PSScriptRoot))
$jdk = Find-Jdk17 $JdkHome
Write-Info "JDK = $jdk"

$toolchainBin = "$env:LOCALAPPDATA\native-toolchain\msys2\mingw64\bin"
$cmake = Join-Path $toolchainBin 'cmake.exe'
if (-not $DllPath) {
    $DllPath = Join-Path $repo 'native\starsword_jvmti\build-ag\starsword_jvmti.dll'
}

$work = Join-Path $env:TEMP ("ss-attachguard-" + (Get-Date -Format 'yyyyMMdd-HHmmss'))
New-Item -ItemType Directory -Force -Path $work | Out-Null

function Build-Dll() {
    if (-not (Test-Path $cmake)) { throw "cmake not found: $cmake (pass -DllPath instead)" }
    $srcRoot = Join-Path $repo 'native\starsword_jvmti'
    $buildDir = Join-Path $srcRoot 'build-ag'
    $env:PATH = $toolchainBin + ';' + $env:PATH
    & $cmake -S $srcRoot -B $buildDir -G Ninja -DCMAKE_BUILD_TYPE=Release `
        ("-DSS_JDK_HOME=" + $jdk.Replace('\', '/')) | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'cmake configure failed' }
    & $cmake --build $buildDir | Out-Null
    if ($LASTEXITCODE -ne 0) { throw 'cmake build failed' }
    Write-Info ("DLL built: " + $DllPath)
}

if ($Build -or -not (Test-Path $DllPath)) {
    Build-Dll
}
Write-Info ("DLL = " + $DllPath + " (" + (Get-Item $DllPath).Length + " bytes)")

# ---- 被测入口的正确性说明（很重要，别再用 native attach 测这条守卫） ----
# 运行期 native 库（loadAgentPath/loadAgentLibrary）由 AttachListener 自己
# GetProcAddress("Agent_OnAttach") 到**那个 DLL** 上，不经过 instrument.dll；
# instrument.dll!Agent_OnAttach 接的是**Java agent jar**（loadAgent / 运行期 -javaagent）,
# 也就是 echoes 的 EchoEarlyAttach 那条路。所以本脚本用 "tiny agent jar" 触发守卫。
$tinyDir = Join-Path $work 'tiny'
New-Item -ItemType Directory -Force -Path $tinyDir | Out-Null
$tinySrc = Join-Path $tinyDir 'SsTinyAgent.java'
$tinyText = @'
public final class SsTinyAgent {
    private SsTinyAgent() { }
    public static void agentmain(String options, java.lang.instrument.Instrumentation inst) {
        System.out.println("TINY_AGENT_ATTACHED options=" + options);
        System.out.flush();
    }
}
'@
[System.IO.File]::WriteAllText($tinySrc, $tinyText, (New-Object System.Text.UTF8Encoding($false)))
& (Join-Path $jdk 'bin\javac.exe') -encoding UTF-8 -d $tinyDir $tinySrc
if ($LASTEXITCODE -ne 0) { throw 'tiny agent compile failed' }
$tinyManifest = Join-Path $tinyDir 'MANIFEST.MF'
[System.IO.File]::WriteAllText($tinyManifest,
    "Manifest-Version: 1.0`r`nAgent-Class: SsTinyAgent`r`n`r`n",
    (New-Object System.Text.UTF8Encoding($false)))
$tinyJar = Join-Path $work 'ss-tiny-agent.jar'
& (Join-Path $jdk 'bin\jar.exe') cfm $tinyJar $tinyManifest -C $tinyDir 'SsTinyAgent.class'
if ($LASTEXITCODE -ne 0) { throw 'tiny agent jar failed' }
Write-Ok 'tiny java agent jar ready (its Agent_OnAttach goes through instrument.dll)'

# 直接调用 VirtualMachine.loadAgent 的最小 attach 器。
# 为什么不用 tools/jvmti-attach 打这一条：该工具的 --lib 是 native 入口（AttachListener 自己
# GetProcAddress 到目标 DLL，**不经过** instrument.dll），用它测这个守卫永远是"没命中"。
# tools/jvmti-attach 仍用于 case f（native 入口回归：守卫存在时 native attach 照样成功）。
$attacherSrc = Join-Path $tinyDir 'SsAttach.java'
$attacherText = @'
import com.sun.tools.attach.VirtualMachine;

public final class SsAttach {
    private SsAttach() { }
    public static void main(String[] args) throws Exception {
        // args: <pid> <agentJar> [options]
        String pid = args[0];
        String jar = args[1];
        String options = args.length > 2 ? args[2] : "";
        VirtualMachine vm = VirtualMachine.attach(pid);
        try {
            vm.loadAgent(jar, options);
            System.out.println("SS_ATTACH_OK pid=" + pid + " options=" + options);
        } finally {
            vm.detach();
        }
    }
}
'@
[System.IO.File]::WriteAllText($attacherSrc, $attacherText, (New-Object System.Text.UTF8Encoding($false)))
& (Join-Path $jdk 'bin\javac.exe') -encoding UTF-8 -d $tinyDir $attacherSrc
if ($LASTEXITCODE -ne 0) { throw 'tiny attacher compile failed' }
Write-Ok 'tiny loadAgent attacher ready'

# ---- fixture：DummyMain（等标记文件后加载类并 DONE）+ SoakMain（长跑） ----
$classes = Join-Path $work 'classes'
New-Item -ItemType Directory -Force -Path $classes | Out-Null
$fixtureSrc = Join-Path $repo 'native\starsword_jvmti\selftest\src\starsword\selftest'
& (Join-Path $jdk 'bin\javac.exe') -encoding UTF-8 -d $classes `
    (Join-Path $fixtureSrc 'DummyMain.java') `
    (Join-Path $fixtureSrc 'Sample.java') `
    (Join-Path $fixtureSrc 'SampleAux.java') `
    (Join-Path $fixtureSrc 'SoakMain.java') *> (Join-Path $work 'javac.txt')
if ($LASTEXITCODE -ne 0) {
    Get-Content (Join-Path $work 'javac.txt') | ForEach-Object { Write-Host $_ }
    throw 'javac failed'
}
Write-Ok 'fixture compiles (DummyMain + Sample + SampleAux + SoakMain)'

# ---- tools/jvmti-attach：优先用现成 build/classes，缺了现场编译 ----
$attachClasses = Join-Path $repo 'tools\jvmti-attach\build\classes'
if (-not (Test-Path (Join-Path $attachClasses 'starsword\attach\StarSwordAttach.class'))) {
    New-Item -ItemType Directory -Force -Path $attachClasses | Out-Null
    $attachSrc = Join-Path $repo 'tools\jvmti-attach\src\starsword\attach'
    & (Join-Path $jdk 'bin\javac.exe') -encoding UTF-8 -d $attachClasses `
        (Get-ChildItem -LiteralPath $attachSrc -Filter *.java | ForEach-Object { $_.FullName })
    if ($LASTEXITCODE -ne 0) { throw 'jvmti-attach compile failed' }
}
Write-Ok 'tools/jvmti-attach classes ready'

$java = Join-Path $jdk 'bin\java.exe'

function Start-Target([string]$name, [string]$agentOptions, [string]$mainClass, [int]$seconds,
                      [string]$extraOptions = '', [string[]]$jvmPrefixArgs = @()) {
    $agentLog = Join-Path $work ($name + '.agent.log')
    $statusFile = Join-Path $work ($name + '.status.txt')
    $outFile = Join-Path $work ($name + '.out.txt')
    $readyFile = Join-Path $work ($name + '.ready')
    $options = $agentOptions + ',log=' + $agentLog + ',attachguardstatus=' + $statusFile
    if ($options -notmatch 'attachguardready=' -and $extraOptions -notmatch 'attachguardready=') {
        $options = $options + ',attachguardready=' + $readyFile
    }
    if ($extraOptions) { $options = $options + ',' + $extraOptions }
    $args = @()
    foreach ($extra in $jvmPrefixArgs) { if ($extra) { $args += $extra } }
    $args += @(
        ('-agentpath:' + $DllPath + '=' + $options),
        '-cp', $classes, $mainClass
    )
    if ($mainClass -eq 'starsword.selftest.SoakMain') { $args += @([string]$seconds) }
    else { $args += @((Join-Path $work ($name + '.go')), '30') }
    # 每个用例使用独立工作目录，避免命中仓库里的 config/star_sword/policy.state.tsv
    # （否则 native 的 policy 消费者会把仓库旧 state 应用到本用例的显式档位）。
    $caseCwd = Join-Path $work ($name + '-cwd')
    New-Item -ItemType Directory -Force -Path $caseCwd | Out-Null
    Write-Info ("start " + $name + ": java " + ($jvmPrefixArgs -join ' ') + " -agentpath:...=" + $options + " (cwd=" + $caseCwd + ")")
    $proc = Start-Process -FilePath $java -ArgumentList $args -PassThru -RedirectStandardOutput $outFile -WorkingDirectory $caseCwd
    return [pscustomobject]@{
        Name = $name; Proc = $proc; Out = $outFile; Log = $agentLog
        Status = $statusFile; Marker = (Join-Path $work ($name + '.go')); Ready = $readyFile
        Cwd = $caseCwd
    }
}

# 在用例工作目录写 config/star_sword/policy.state.tsv（native 200ms 轮询的相对路径）。
# 只写 native 需要的键；缺失键按 native 默认值处理。
function Write-PolicyState([string]$cwd, [string]$attachguard) {
    $dir = Join-Path $cwd 'config\star_sword'
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $path = Join-Path $dir 'policy.state.tsv'
    $text = "version`t1`nmode`tcoexist`nattachguard`t" + $attachguard + "`n"
    [System.IO.File]::WriteAllText($path, $text, (New-Object System.Text.UTF8Encoding($false)))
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

function Invoke-Attach([string]$targetName, [int]$targetPid, [string]$agentOptions) {
    # 走 java agent jar（loadAgent）：这才是 instrument.dll!Agent_OnAttach 的入口
    $outPath = Join-Path $work ($targetName + '.attach.out.txt')
    $args = @('-cp', $tinyDir, 'SsAttach', [string]$targetPid, $tinyJar)
    if ($agentOptions) { $args += @($agentOptions) }
    & $java @args *> $outPath
    $exit = $LASTEXITCODE
    $text = ''
    if (Test-Path -LiteralPath $outPath) { $text = (Get-Content -LiteralPath $outPath -Raw) }
    return [pscustomobject]@{ Exit = $exit; Log = $text; LogPath = $outPath }
}

function Invoke-NativeAttach([string]$targetName, [int]$targetPid, [string]$libOptions) {
    # native 入口回归：tools/jvmti-attach --lib（该路径不经过 instrument.dll）
    $log = Join-Path $work ($targetName + '.native-attach.log')
    $args = @(
        '-cp', $attachClasses, 'starsword.attach.StarSwordAttach',
        '--pid', [string]$targetPid, '--lib', $DllPath, '--no-fallback', '--skip-wait',
        '--once', '--log', $log
    )
    if ($libOptions) { $args += @('--lib-options', $libOptions) }
    & $java @args *> (Join-Path $work ($targetName + '.native-attach.out.txt'))
    return $LASTEXITCODE
}

function Read-Log([string]$path) {
    if (Test-Path -LiteralPath $path) { return (Get-Content -LiteralPath $path -Raw) }
    return ''
}

# trust TSV 与 Java 侧同格式：<sha256>\t<规范化绝对路径>（/ 分隔、小写）。
# native 只按路径匹配，SHA 列只做 64 hex 格式校验；这里故意允许传错误 SHA 来验证
# "路径命中但 SHA 变"的 native 语义（SHA 复核是 Java 侧异步做的）。
function New-TrustTsv([string]$path, [string]$jarPath, [string]$sha) {
    $normalized = [System.IO.Path]::GetFullPath($jarPath).Replace('\', '/').ToLowerInvariant()
    $line = $sha.ToLowerInvariant() + "`t" + $normalized
    [System.IO.File]::WriteAllText($path, $line + "`n", (New-Object System.Text.UTF8Encoding($false)))
    return $normalized
}

function Get-TinyJarSha {
    return (Get-FileHash -LiteralPath $tinyJar -Algorithm SHA256).Hash.ToLowerInvariant()
}

# =====================================================================
# case a: audit（显式）——hook 装上 + 真实 attach 成功 + 有 audit 行
# =====================================================================
$a = Start-Target 'audit' 'attachguard=audit' 'starsword.selftest.DummyMain' 30
$readyA = Wait-For { (Test-Path $a.Out) -and ((Get-Content $a.Out -Raw) -match 'READY') } 30 'audit target READY'
Check $readyA 'case a target JVM started (READY)'
$pidA = 0
if (Test-Path $a.Out) { $m = [regex]::Match((Get-Content $a.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidA = [int]$m.Groups[1].Value } }
Check ($pidA -gt 0) ("case a target pid resolved (pid=" + $pidA + ")")
$armedA = Wait-For { (Read-Log $a.Log) -match 'event=attachguard\.armed' } 20 'attachguard.armed'
Check $armedA 'case a log: attachguard.armed (inline hook installed)'
$logA = Read-Log $a.Log
Check ($logA -match 'event=attachguard\.armed target=instrument\.dll!Agent_OnAttach') 'case a log: hook target is exactly instrument.dll!Agent_OnAttach'

$attachA = Invoke-Attach 'audit' $pidA ''
Check ($attachA.Exit -eq 0) ("case a attach(loadAgent) exit=0 (actual " + $attachA.Exit + ")")
Check ($attachA.Log -match 'SS_ATTACH_OK') 'case a loadAgent reported success (the original Agent_OnAttach ran)'
$auditSeen = Wait-For { (Read-Log $a.Log) -match 'event=attachguard\.audit call=1' } 15 'attachguard.audit call=1'
Check $auditSeen 'case a log: attachguard.audit call=1 (the attach we just did was recorded)'
$logA = Read-Log $a.Log
Check ($logA -match 'event=attachguard\.audit call=1 trusted=0 trust=none path="[^"]*" options=') 'case a log: audit line trusted=0 for a foreign (keyless) attach'
Check ($logA -match 'event=attachguard\.pass rc=0') 'case a log: attachguard.pass rc=0 (original called, real success)'
$statusA = Read-Log $a.Status
Check ($statusA -match 'mode=audit request=audit armed=1') 'case a status file: mode=audit armed=1'
if (Test-Path $a.Marker) { } else { Set-Content -LiteralPath $a.Marker -Value 'go' -Encoding Ascii }
$null = $a.Proc.WaitForExit(40000)
$outA = Read-Log $a.Out
Check ($outA -match 'DONE') 'case a target reached DONE (JVM healthy after hook + attach)'
Check ($outA -notmatch 'EXCEPTION_ACCESS_VIOLATION|hs_err|fatal error') 'case a no JVM crash'

# =====================================================================
# case b: block（Phase B）——带对 key 放行；不带/带错 key 被拒且 attach 侧看到失败
# =====================================================================
$sskey = '0123456789abcdef0123456789abcdef'
$b = Start-Target 'block' ('attachguard=block,sskey=' + $sskey) 'starsword.selftest.DummyMain' 30
$readyB = Wait-For { (Test-Path $b.Out) -and ((Get-Content $b.Out -Raw) -match 'READY') } 30 'block target READY'
Check $readyB 'case b target JVM started (READY)'
$pidB = 0
if (Test-Path $b.Out) { $m = [regex]::Match((Get-Content $b.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidB = [int]$m.Groups[1].Value } }
$null = Wait-For { (Read-Log $b.Log) -match 'event=attachguard\.armed' } 20 'attachguard.armed'
$logB = Read-Log $b.Log
Check ($logB -match 'event=attachguard\.armed target=instrument\.dll!Agent_OnAttach mode=block') 'case b log: block armed'
Check ($logB -match 'event=attachguard\.selfcheck\.ok') 'case b log: pre-arm self-check ok'
Check ($logB -notmatch 'event=attachguard\.degraded') 'case b log: block is NOT downgraded to audit anymore'
Check ($logB -match 'event=attachguard\.trust\.unavailable') 'case b log: trust TSV absent -> trust unavailable (sskey still works)'

$attachB1 = Invoke-Attach 'block-right' $pidB ('sskey=' + $sskey)
Check ($attachB1.Exit -eq 0) ("case b attach with our sskey exit=0 (actual " + $attachB1.Exit + ")")
$trustedB = Wait-For { (Read-Log $b.Log) -match 'event=attachguard\.audit call=1 trusted=1 trust=sskey' } 15 'trusted=1 trust=sskey'
Check $trustedB 'case b log: matching sskey -> trusted=1 trust=sskey'

$attachB2 = Invoke-Attach 'block-foreign' $pidB 'mode=reclaim'
Check ($attachB2.Exit -ne 0) ("case b foreign attach(loadAgent) exit!=0 (actual " + $attachB2.Exit + ")")
$blockedB = Wait-For { (Read-Log $b.Log) -match 'event=attachguard\.blocked options=' } 15 'attachguard.blocked'
Check $blockedB 'case b log: attachguard.blocked options=<unwrapped> source=unknown'
$logB = Read-Log $b.Log
Check ($logB -match 'event=attachguard\.blocked options=.*source=unknown') 'case b log: blocked line carries source=unknown'
Check ($attachB2.Log -match 'AgentLoadException|AgentInitializationException|agent failed to initialize|Agent JAR') ("case b attach side saw a real failure: " + (($attachB2.Log -split "`n" | Select-Object -First 2) -join ' / '))
Check (-not ((Read-Log $b.Log) -match 'event=attachguard\.pass rc=0 trusted=0 reason=untrusted\(audit\)')) 'case b log: block does not take the audit pass path'
$statusB = Read-Log $b.Status
Check ($statusB -match 'mode=block request=block armed=1') 'case b status file: mode=block armed=1'
if (-not (Test-Path $b.Marker)) { Set-Content -LiteralPath $b.Marker -Value 'go' -Encoding Ascii }
$null = $b.Proc.WaitForExit(40000)
$outB = Read-Log $b.Out
Check ($outB -match 'DONE') 'case b target reached DONE (rejection did not crash/hang the JVM)'
Check ($outB -notmatch 'EXCEPTION_ACCESS_VIOLATION|hs_err|fatal error') 'case b no JVM crash'

# =====================================================================
# case c: off（panic）——不装 hook、无 attachguard 日志、attach 仍成功
# =====================================================================
$c = Start-Target 'off' 'attachguard=off' 'starsword.selftest.DummyMain' 30
$readyC = Wait-For { (Test-Path $c.Out) -and ((Get-Content $c.Out -Raw) -match 'READY') } 30 'off target READY'
Check $readyC 'case c target JVM started (READY)'
$pidC = 0
if (Test-Path $c.Out) { $m = [regex]::Match((Get-Content $c.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidC = [int]$m.Groups[1].Value } }
Start-Sleep -Seconds 2
$logC = Read-Log $c.Log
Check ($logC -match 'event=attachguard\.off action=noHook') 'case c log: attachguard.off action=noHook'
Check ($logC -notmatch 'event=attachguard\.armed') 'case c log: no attachguard.armed'
$attachC = Invoke-Attach 'off' $pidC ''
Check ($attachC.Exit -eq 0) ("case c attach exit=0 (actual " + $attachC.Exit + ")")
Start-Sleep -Seconds 1
Check ((Read-Log $c.Log) -notmatch 'event=attachguard\.audit') 'case c log: no attachguard.audit (hook not installed)'
if (-not (Test-Path $c.Marker)) { Set-Content -LiteralPath $c.Marker -Value 'go' -Encoding Ascii }
$null = $c.Proc.WaitForExit(40000)
$outC = Read-Log $c.Out
Check ($outC -match 'DONE') 'case c target reached DONE'
Check ($outC -notmatch 'EXCEPTION_ACCESS_VIOLATION|hs_err|fatal error') 'case c no JVM crash'

# =====================================================================
# case d: 默认档（不给 attachguard=）——等于 audit
# =====================================================================
$d = Start-Target 'default' '' 'starsword.selftest.DummyMain' 30
$null = Wait-For { (Test-Path $d.Out) -and ((Get-Content $d.Out -Raw) -match 'READY') } 30 'default target READY'
$null = Wait-For { (Read-Log $d.Log) -match 'event=attachguard\.armed' } 20 'default attachguard.armed'
$logD = Read-Log $d.Log
Check ($logD -match 'event=attachguard\.init mode=audit') 'case d log: default mode is audit'
Check ($logD -match 'event=attachguard\.armed') 'case d log: default installs the hook'
if (-not (Test-Path $d.Marker)) { Set-Content -LiteralPath $d.Marker -Value 'go' -Encoding Ascii }
$null = $d.Proc.WaitForExit(40000)

# =====================================================================
# case e: 长跑（audit 档常驻 + 期间再 attach 一次）——0 崩 / 0 死锁
# =====================================================================
$e = Start-Target 'soak' 'attachguard=audit' 'starsword.selftest.SoakMain' $SoakSeconds
$readyE = Wait-For { (Test-Path $e.Out) -and ((Get-Content $e.Out -Raw) -match 'READY') } 30 'soak READY'
Check $readyE ("case e soak target READY (planned " + $SoakSeconds + "s)")
$pidE = 0
if (Test-Path $e.Out) { $m = [regex]::Match((Get-Content $e.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidE = [int]$m.Groups[1].Value } }
$null = Wait-For { (Read-Log $e.Log) -match 'event=attachguard\.armed' } 20 'soak attachguard.armed'
Check ((Read-Log $e.Log) -match 'event=attachguard\.armed') 'case e soak: hook installed'
$attachE = Invoke-Attach 'soak' $pidE ''
Check ($attachE.Exit -eq 0) ("case e mid-soak attach exit=0 (actual " + $attachE.Exit + ")")
$soakAttachSeen = Wait-For { (Read-Log $e.Log) -match 'event=attachguard\.audit call=1' } 15 'soak attachguard.audit'
Check $soakAttachSeen 'case e soak: mid-soak attach recorded'
$exited = $e.Proc.WaitForExit(($SoakSeconds + 60) * 1000)
Check $exited 'case e soak process exited before timeout (no hang / no deadlock)'
$outE = Read-Log $e.Out
Check ($outE -match 'DONE') 'case e soak reached DONE'
Check ($outE -notmatch 'EXCEPTION_ACCESS_VIOLATION|hs_err|fatal error|OutOfMemory') 'case e soak: no JVM crash / OOM'

# =====================================================================
# case f: native 入口回归——守卫常驻时 tools/jvmti-attach --lib 照样成功
#         （这条路径不经过 instrument.dll，守卫本来就不该拦它；断言的是"没被误伤"）
# =====================================================================
$f = Start-Target 'native' 'attachguard=audit' 'starsword.selftest.DummyMain' 30
$null = Wait-For { (Test-Path $f.Out) -and ((Get-Content $f.Out -Raw) -match 'READY') } 30 'native target READY'
$pidF = 0
if (Test-Path $f.Out) { $m = [regex]::Match((Get-Content $f.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidF = [int]$m.Groups[1].Value } }
$null = Wait-For { (Read-Log $f.Log) -match 'event=attachguard\.armed' } 20 'native attachguard.armed'
$nativeExit = Invoke-NativeAttach 'native' $pidF ''
Check ($nativeExit -eq 0) ("case f tools/jvmti-attach --lib exit=0 while guard is armed (actual " + $nativeExit + ")")
Start-Sleep -Seconds 1
Check ((Read-Log $f.Log) -notmatch 'event=attachguard\.audit') 'case f log: native --lib attach did not go through the guard (documented path difference)'
if (-not (Test-Path $f.Marker)) { Set-Content -LiteralPath $f.Marker -Value 'go' -Encoding Ascii }
$null = $f.Proc.WaitForExit(40000)

# =====================================================================
# case g: trust 命中（block，无 sskey）——native 只按路径放行
# =====================================================================
$tinySha = Get-TinyJarSha
$trustHit = Join-Path $work 'trust-hit.tsv'
$normalizedTiny = New-TrustTsv $trustHit $tinyJar $tinySha
$g = Start-Target 'trust' 'attachguard=block' 'starsword.selftest.DummyMain' 30 `
    ('attachguard.trust=' + $trustHit)
$null = Wait-For { (Test-Path $g.Out) -and ((Get-Content $g.Out -Raw) -match 'READY') } 30 'trust target READY'
$pidG = 0
if (Test-Path $g.Out) { $m = [regex]::Match((Get-Content $g.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidG = [int]$m.Groups[1].Value } }
$null = Wait-For { (Read-Log $g.Log) -match 'event=attachguard\.armed' } 20 'trust attachguard.armed'
$logG = Read-Log $g.Log
Check ($logG -match 'event=attachguard\.trust\.load file=.*entries=1 match=path-only') 'case g log: trust TSV loaded (entries=1, path-only, no SHA in native)'
Check ($logG -match 'event=attachguard\.selfcheck\.ok .*identity=trust') 'case g log: self-check passes with trust-only identity'
Check ($normalizedTiny -match '^[a-z]:/') 'case g TSV path is normalized absolute (drive lowercase, / separators)'
$attachG = Invoke-Attach 'trust-hit' $pidG ''
Check ($attachG.Exit -eq 0) ("case g block + trust path hit (no sskey) exit=0 (actual " + $attachG.Exit + ")")
$trustPathSeen = Wait-For { (Read-Log $g.Log) -match 'event=attachguard\.audit call=1 trusted=1 trust=path' } 15 'trusted=1 trust=path'
Check $trustPathSeen 'case g log: trust path hit -> trusted=1 trust=path'
Check ((Read-Log $g.Log) -notmatch 'event=attachguard\.blocked') 'case g log: no attachguard.blocked (path was exempt)'
if (-not (Test-Path $g.Marker)) { Set-Content -LiteralPath $g.Marker -Value 'go' -Encoding Ascii }
$null = $g.Proc.WaitForExit(40000)

# =====================================================================
# case h: trust 路径命中但 SHA 变了——native 仍按路径放行（防误伤，不是防伪造）
#         SHA 复核是 Java 侧异步做的（tools/AttachGuardSimTest 已断言 changed + 不回滚）。
# =====================================================================
$badSha = ('deadbeef' * 8)
$trustBadSha = Join-Path $work 'trust-bad-sha.tsv'
$null = New-TrustTsv $trustBadSha $tinyJar $badSha
$h = Start-Target 'trust-sha' 'attachguard=block' 'starsword.selftest.DummyMain' 30 `
    ('attachguard.trust=' + $trustBadSha)
$null = Wait-For { (Test-Path $h.Out) -and ((Get-Content $h.Out -Raw) -match 'READY') } 30 'trust-sha target READY'
$pidH = 0
if (Test-Path $h.Out) { $m = [regex]::Match((Get-Content $h.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidH = [int]$m.Groups[1].Value } }
$null = Wait-For { (Read-Log $h.Log) -match 'event=attachguard\.armed' } 20 'trust-sha attachguard.armed'
Check ((Read-Log $h.Log) -match 'event=attachguard\.trust\.load .*entries=1') 'case h log: TSV sha column is only format-checked (native loads 1 entry)'
$attachH = Invoke-Attach 'trust-sha' $pidH ''
Check ($attachH.Exit -eq 0) ("case h path hit + wrong SHA still passes in block (native path-only; actual " + $attachH.Exit + ")")
Check ((Read-Log $h.Log) -match 'event=attachguard\.audit call=1 trusted=1 trust=path') 'case h log: trusted=1 trust=path despite wrong SHA (documented limitation)'
Check ((Read-Log $h.Log) -notmatch 'event=attachguard\.blocked') 'case h log: no blocked (SHA change never rolls back the native path decision)'
if (-not (Test-Path $h.Marker)) { Set-Content -LiteralPath $h.Marker -Value 'go' -Encoding Ascii }
$null = $h.Proc.WaitForExit(40000)

# =====================================================================
# case i: TSV 缺失（audit）——不武装失败，但 trust 记 unavailable；attach 仍按 audit 放行
# =====================================================================
$missingTsv = Join-Path $work 'no-such-trust.tsv'
$i = Start-Target 'trust-missing' 'attachguard=audit' 'starsword.selftest.DummyMain' 30 `
    ('attachguard.trust=' + $missingTsv)
$null = Wait-For { (Test-Path $i.Out) -and ((Get-Content $i.Out -Raw) -match 'READY') } 30 'trust-missing target READY'
$pidI = 0
if (Test-Path $i.Out) { $m = [regex]::Match((Get-Content $i.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidI = [int]$m.Groups[1].Value } }
$null = Wait-For { (Read-Log $i.Log) -match 'event=attachguard\.armed' } 20 'trust-missing attachguard.armed'
$logI = Read-Log $i.Log
Check ($logI -match 'event=attachguard\.trust\.unavailable reason=open-failed') 'case i log: missing TSV -> attachguard.trust.unavailable reason=open-failed'
Check ($logI -match 'event=attachguard\.selfcheck\.ok .*identity=none') 'case i log: audit + no identity still self-checks ok (identity=none)'
$attachI = Invoke-Attach 'trust-missing' $pidI ''
Check ($attachI.Exit -eq 0) ("case i audit + missing TSV still passes (fail-open; actual " + $attachI.Exit + ")")
if (-not (Test-Path $i.Marker)) { Set-Content -LiteralPath $i.Marker -Value 'go' -Encoding Ascii }
$null = $i.Proc.WaitForExit(40000)

# =====================================================================
# case j: block + 无 key + 无 trust + 无就绪文件
#   ⑩-C 起的新语义：先按 audit 装 hook（记录不拒绝），等就绪文件；
#   超时 -> audit degraded(ready-timeout)（fail-open，绝不以 block 误拒）
# =====================================================================
$j = Start-Target 'selfcheck-pending' 'attachguard=block' 'starsword.selftest.DummyMain' 30 `
    ('attachguard.trust=' + $missingTsv + ',attachguardreadywait=600')
$null = Wait-For { (Test-Path $j.Out) -and ((Get-Content $j.Out -Raw) -match 'READY') } 30 'pending target READY'
$pidJ = 0
if (Test-Path $j.Out) { $m = [regex]::Match((Get-Content $j.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidJ = [int]$m.Groups[1].Value } }
$pendingJ = Wait-For { (Read-Log $j.Log) -match 'event=attachguard\.ready\.pending' } 10 'attachguard.ready.pending'
Check $pendingJ 'case j log: block without identity/ready -> arm audit first (ready.pending)'
$degradedJ = Wait-For { (Read-Log $j.Log) -match 'event=attachguard\.degraded reason=ready-timeout' } 10 'degraded reason=ready-timeout'
Check $degradedJ 'case j log: ready timeout -> attachguard.degraded reason=ready-timeout'
$logJ = Read-Log $j.Log
Check ($logJ -match 'event=attachguard\.armed .*mode=audit .*request=block .*ready=pending') 'case j log: armed in audit (request=block, ready=pending)'
Check ($logJ -notmatch 'event=attachguard\.unavailable reason=selfcheck-fail:no-trusted-identity action=doNotArm') 'case j log: no longer "doNotArm" for no identity (audit-first)'
$statusJ = Read-Log $j.Status
Check ($statusJ -match 'mode=audit request=block armed=1') 'case j status: mode=audit request=block armed=1'
Check ($statusJ -match 'reason=degraded\(ready-timeout\)') 'case j status: reason=degraded(ready-timeout)'
$attachJ = Invoke-Attach 'selfcheck-pending' $pidJ ''
Check ($attachJ.Exit -eq 0) ("case j degraded audit never denies (fail-open; actual " + $attachJ.Exit + ")")
Check ((Read-Log $j.Log) -notmatch 'event=attachguard\.blocked') 'case j log: no attachguard.blocked (degraded audit never denies)'
if (-not (Test-Path $j.Marker)) { Set-Content -LiteralPath $j.Marker -Value 'go' -Encoding Ascii }
$null = $j.Proc.WaitForExit(40000)

# =====================================================================
# case l: 就绪文件在启动前就位（ready early）-> 直接 block
# =====================================================================
$readyKey = 'fedcba9876543210fedcba9876543210'
$lReady = Join-Path $work 'ready-early.ready'
[System.IO.File]::WriteAllText($lReady,
    ("ts=" + [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() + "`nkey=" + $readyKey + "`nmode=block`n"),
    (New-Object System.Text.UTF8Encoding($false)))
$l = Start-Target 'ready-early' 'attachguard=block' 'starsword.selftest.DummyMain' 30 `
    ('attachguardready=' + $lReady + ',attachguardreadywait=3000')
$readyL = Wait-For { (Test-Path $l.Out) -and ((Get-Content $l.Out -Raw) -match 'READY') } 30 'ready-early target READY'
Check $readyL 'case l target JVM started (READY)'
$pidL = 0
if (Test-Path $l.Out) { $m = [regex]::Match((Get-Content $l.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidL = [int]$m.Groups[1].Value } }
$promotedL = Wait-For { (Read-Log $l.Log) -match 'event=attachguard\.promoted mode=block source=ready-file' } 10 'ready early promote'
Check $promotedL 'case l log: ready file at arm time -> attachguard.promoted mode=block'
$statusL = Read-Log $l.Status
Check ($statusL -match 'mode=block request=block armed=1') 'case l status: mode=block armed=1 (early ready)'
$attachLKey = Invoke-Attach 'ready-early-key' $pidL ('sskey=' + $readyKey)
Check ($attachLKey.Exit -eq 0) ("case l ready key passes (actual " + $attachLKey.Exit + ")")
$attachL = Invoke-Attach 'ready-early-foreign' $pidL 'mode=reclaim'
Check ($attachL.Exit -ne 0) ("case l foreign attach rejected after promotion (actual " + $attachL.Exit + ")")
Check ((Read-Log $l.Log) -match 'event=attachguard\.blocked') 'case l log: attachguard.blocked after promotion'
if (-not (Test-Path $l.Marker)) { Set-Content -LiteralPath $l.Marker -Value 'go' -Encoding Ascii }
$null = $l.Proc.WaitForExit(40000)

# =====================================================================
# case m: 就绪文件晚到（ready late）-> audit 先装，读到时提升为 block
# =====================================================================
$mKey = '00112233445566778899aabbccddeeff'
$m = Start-Target 'ready-late' 'attachguard=block' 'starsword.selftest.DummyMain' 30 `
    ('attachguardreadywait=8000')
$readyM = Wait-For { (Test-Path $m.Out) -and ((Get-Content $m.Out -Raw) -match 'READY') } 30 'ready-late target READY'
Check $readyM 'case m target JVM started (READY)'
$pidM = 0
if (Test-Path $m.Out) { $m2 = [regex]::Match((Get-Content $m.Out -Raw), 'PID=(\d+)'); if ($m2.Success) { $pidM = [int]$m2.Groups[1].Value } }
Check (Wait-For { (Read-Log $m.Log) -match 'event=attachguard\.ready\.pending' } 10 'ready pending') 'case m log: audit armed while waiting for the ready file'
$attachBefore = Invoke-Attach 'ready-late-before' $pidM 'mode=reclaim'
Check ($attachBefore.Exit -ne 0) ("case m external attach in ready-pending window is denied by tightened window (actual " + $attachBefore.Exit + ")")
Check ((Read-Log $m.Log) -match 'event=attachguard\.pending\.blocked .*reason=ready-pending .*waitMs=\d+') 'case m log: pending window denial carries reason/waitMs/waitedMs'
Check ((Read-Log $m.Log) -match 'event=attachguard\.ready\.pending .*window=open') 'case m log: ready.pending shows window=open + waitMs'
[System.IO.File]::WriteAllText($m.Ready,
    ("ts=" + [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() + "`nkey=" + $mKey + "`nmode=block`n"),
    (New-Object System.Text.UTF8Encoding($false)))
$promotedM = Wait-For { (Read-Log $m.Log) -match 'event=attachguard\.promoted mode=block source=ready-file' } 10 'ready late promote'
Check $promotedM 'case m log: late ready file -> attachguard.promoted mode=block'
$statusM = Read-Log $m.Status
Check ($statusM -match 'mode=block request=block armed=1') 'case m status: mode=block armed=1 after promotion'
$attachM = Invoke-Attach 'ready-late-foreign' $pidM 'mode=reclaim'
Check ($attachM.Exit -ne 0) ("case m foreign attach rejected after late promotion (actual " + $attachM.Exit + ")")
if (-not (Test-Path $m.Marker)) { Set-Content -LiteralPath $m.Marker -Value 'go' -Encoding Ascii }
$null = $m.Proc.WaitForExit(40000)

# =====================================================================
# case n: 就绪文件 skew（ts 早于本进程启动）-> 视为未就绪，保持 audit
# =====================================================================
$nReady = Join-Path $work 'ready-skew.ready'
[System.IO.File]::WriteAllText($nReady,
    ("ts=" + ([DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() - 3600000) + "`nkey=" + $mKey + "`nmode=block`n"),
    (New-Object System.Text.UTF8Encoding($false)))
$n = Start-Target 'ready-skew' 'attachguard=block' 'starsword.selftest.DummyMain' 30 `
    ('attachguardready=' + $nReady + ',attachguardreadywait=600')
$readyN = Wait-For { (Test-Path $n.Out) -and ((Get-Content $n.Out -Raw) -match 'READY') } 30 'ready-skew target READY'
Check $readyN 'case n target JVM started (READY)'
$pidN = 0
if (Test-Path $n.Out) { $m3 = [regex]::Match((Get-Content $n.Out -Raw), 'PID=(\d+)'); if ($m3.Success) { $pidN = [int]$m3.Groups[1].Value } }
Check (Wait-For { (Read-Log $n.Log) -match 'event=attachguard\.ready\.skew' } 10 'ready skew notice') 'case n log: stale ready file -> attachguard.ready.skew'
Check (Wait-For { (Read-Log $n.Log) -match 'event=attachguard\.degraded reason=ready-timeout' } 10 'skew timeout') 'case n log: skew never promotes -> degraded(ready-timeout)'
$statusN = Read-Log $n.Status
Check ($statusN -match 'mode=audit request=block armed=1') 'case n status: stays audit'
$attachN = Invoke-Attach 'ready-skew-foreign' $pidN 'mode=reclaim'
Check ($attachN.Exit -eq 0) ("case n skew never denies (audit; actual " + $attachN.Exit + ")")
if (-not (Test-Path $n.Marker)) { Set-Content -LiteralPath $n.Marker -Value 'go' -Encoding Ascii }
$null = $n.Proc.WaitForExit(40000)

# =====================================================================
# case o: 就绪文件写 mode=audit（panic 语义）-> 明确不提升
# =====================================================================
$oReady = Join-Path $work 'ready-audit.ready'
[System.IO.File]::WriteAllText($oReady,
    ("ts=" + [DateTimeOffset]::UtcNow.ToUnixTimeMilliseconds() + "`nkey=" + $mKey + "`nmode=audit`n"),
    (New-Object System.Text.UTF8Encoding($false)))
$o = Start-Target 'ready-audit' 'attachguard=block' 'starsword.selftest.DummyMain' 30 `
    ('attachguardready=' + $oReady + ',attachguardreadywait=800')
$readyO = Wait-For { (Test-Path $o.Out) -and ((Get-Content $o.Out -Raw) -match 'READY') } 30 'ready-audit target READY'
Check $readyO 'case o target JVM started (READY)'
$pidO = 0
if (Test-Path $o.Out) { $m4 = [regex]::Match((Get-Content $o.Out -Raw), 'PID=(\d+)'); if ($m4.Success) { $pidO = [int]$m4.Groups[1].Value } }
Check (Wait-For { (Read-Log $o.Log) -match 'event=attachguard\.degraded reason=ready-audit' } 10 'ready-audit degrade') 'case o log: ready mode=audit -> attachguard.degraded reason=ready-audit'
$statusO = Read-Log $o.Status
Check ($statusO -match 'mode=audit request=block armed=1') 'case o status: ready mode=audit blocks promotion'
$attachO = Invoke-Attach 'ready-audit-foreign' $pidO 'mode=reclaim'
Check ($attachO.Exit -eq 0) ("case o ready mode=audit never denies (actual " + $attachO.Exit + ")")
if (-not (Test-Path $o.Marker)) { Set-Content -LiteralPath $o.Marker -Value 'go' -Encoding Ascii }
$null = $o.Proc.WaitForExit(40000)

# =====================================================================
# case p: panic（-Dstar_sword.attachguard=off）+ 就绪文件 mode=block -> 不装 hook、不提升
# =====================================================================
$p = Start-Target 'panic-ready' 'attachguard=block' 'starsword.selftest.DummyMain' 30 `
    ('attachguardready=' + $lReady + ',attachguardreadywait=800') `
    @('-Dstar_sword.attachguard=off')
$readyP = Wait-For { (Test-Path $p.Out) -and ((Get-Content $p.Out -Raw) -match 'READY') } 30 'panic target READY'
Check $readyP 'case p target JVM started (READY)'
$pidP = 0
if (Test-Path $p.Out) { $m5 = [regex]::Match((Get-Content $p.Out -Raw), 'PID=(\d+)'); if ($m5.Success) { $pidP = [int]$m5.Groups[1].Value } }
Start-Sleep -Seconds 1
$logP = Read-Log $p.Log
Check ($logP -match 'event=attachguard\.panic source=commandline') 'case p log: command-line panic wins over ready file'
Check ($logP -notmatch 'event=attachguard\.armed') 'case p log: panic -> no hook armed'
Check ($logP -notmatch 'event=attachguard\.promoted') 'case p log: panic never promotes via ready file'
$attachP = Invoke-Attach 'panic-ready-foreign' $pidP 'mode=reclaim'
Check ($attachP.Exit -eq 0) ("case p panic still allows attach (actual " + $attachP.Exit + ")")
if (-not (Test-Path $p.Marker)) { Set-Content -LiteralPath $p.Marker -Value 'go' -Encoding Ascii }
$null = $p.Proc.WaitForExit(40000)

# =====================================================================
# case k: log 档——识别但放行，记 reason=untrusted(dryrun)
# =====================================================================
$k = Start-Target 'logmode' 'attachguard=log' 'starsword.selftest.DummyMain' 30
$null = Wait-For { (Test-Path $k.Out) -and ((Get-Content $k.Out -Raw) -match 'READY') } 30 'logmode target READY'
$pidK = 0
if (Test-Path $k.Out) { $m = [regex]::Match((Get-Content $k.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidK = [int]$m.Groups[1].Value } }
$null = Wait-For { (Read-Log $k.Log) -match 'event=attachguard\.armed' } 20 'logmode attachguard.armed'
$attachK = Invoke-Attach 'logmode' $pidK 'mode=reclaim'
Check ($attachK.Exit -eq 0) ("case k log mode passes foreign attach (actual " + $attachK.Exit + ")")
Check ((Read-Log $k.Log) -match 'event=attachguard\.pass rc=0 trusted=0 reason=untrusted\(dryrun\)') 'case k log: attachguard.pass reason=untrusted(dryrun)'
Check ((Read-Log $k.Log) -notmatch 'event=attachguard\.blocked') 'case k log: no attachguard.blocked'
if (-not (Test-Path $k.Marker)) { Set-Content -LiteralPath $k.Marker -Value 'go' -Encoding Ascii }
$null = $k.Proc.WaitForExit(40000)

# =====================================================================
# case q: policy.state.tsv attachguard=off（不给 attachguard= option）
#   证明 policy 接线：arm 前 policy.loaded 的 off 被采用 -> 不装 hook、不拦截
# =====================================================================
$qCwd = Join-Path $work 'policy-off-cwd'
New-Item -ItemType Directory -Force -Path $qCwd | Out-Null
Write-PolicyState $qCwd 'off'
$q = Start-Target 'policy-off' '' 'starsword.selftest.DummyMain' 30
$readyQ = Wait-For { (Test-Path $q.Out) -and ((Get-Content $q.Out -Raw) -match 'READY') } 30 'policy-off target READY'
Check $readyQ 'case q target JVM started (READY)'
$pidQ = 0
if (Test-Path $q.Out) { $m = [regex]::Match((Get-Content $q.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidQ = [int]$m.Groups[1].Value } }
$logQ = Read-Log $q.Log
Check ($logQ -match 'event=attachguard\.mode\.applied source=policy value=off') 'case q log: policy off applied (source=policy value=off)'
Check ($logQ -match 'event=attachguard\.off action=noHook') 'case q log: attachguard.off action=noHook'
Check ($logQ -notmatch 'event=attachguard\.armed') 'case q log: no hook armed for policy off'
Check ($logQ -notmatch 'event=attachguard\.pending\.blocked') 'case q log: no ready-pending block for policy off'
$attachQ = Invoke-Attach 'policy-off' $pidQ 'mode=reclaim'
Check ($attachQ.Exit -eq 0) ("case q policy off allows foreign attach (actual " + $attachQ.Exit + ")")
if (-not (Test-Path $q.Marker)) { Set-Content -LiteralPath $q.Marker -Value 'go' -Encoding Ascii }
$null = $q.Proc.WaitForExit(40000)

# =====================================================================
# case r: policy.state.tsv attachguard=audit（不给 attachguard= option）
#   只记录不拦截
# =====================================================================
$rCwd = Join-Path $work 'policy-audit-cwd'
New-Item -ItemType Directory -Force -Path $rCwd | Out-Null
Write-PolicyState $rCwd 'audit'
$r = Start-Target 'policy-audit' '' 'starsword.selftest.DummyMain' 30
$readyR = Wait-For { (Test-Path $r.Out) -and ((Get-Content $r.Out -Raw) -match 'READY') } 30 'policy-audit target READY'
Check $readyR 'case r target JVM started (READY)'
$pidR = 0
if (Test-Path $r.Out) { $m = [regex]::Match((Get-Content $r.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidR = [int]$m.Groups[1].Value } }
$null = Wait-For { (Read-Log $r.Log) -match 'event=attachguard\.armed .*mode=audit' } 20 'policy-audit armed'
$logR = Read-Log $r.Log
Check ($logR -match 'event=attachguard\.mode\.applied source=policy value=audit') 'case r log: policy audit applied (source=policy value=audit)'
$attachR = Invoke-Attach 'policy-audit' $pidR 'mode=reclaim'
Check ($attachR.Exit -eq 0) ("case r policy audit allows foreign attach (actual " + $attachR.Exit + ")")
Check ((Read-Log $r.Log) -match 'event=attachguard\.audit call=1 trusted=0') 'case r log: audit recorded the attach'
Check ((Read-Log $r.Log) -notmatch 'event=attachguard\.blocked') 'case r log: no attachguard.blocked in audit'
if (-not (Test-Path $r.Marker)) { Set-Content -LiteralPath $r.Marker -Value 'go' -Encoding Ascii }
$null = $r.Proc.WaitForExit(40000)

# =====================================================================
# case s: 运行期 policy 切换 block(pending) -> audit -> block -> off
#   1) block 无 key/trust：ready-pending 期间外部 attach 被拒（旧行为）
#   2) policy 改 audit：ready-pending 收紧解除，外部 attach 放行
#   3) policy 改 block：外部 attach 再次被拒
#   4) policy 改 off：hook 直通，外部 attach 放行
# =====================================================================
$s = Start-Target 'policy-runtime' 'attachguard=block' 'starsword.selftest.DummyMain' 30 `
    ('attachguardreadywait=8000')
$readyS = Wait-For { (Test-Path $s.Out) -and ((Get-Content $s.Out -Raw) -match 'READY') } 30 'policy-runtime target READY'
Check $readyS 'case s target JVM started (READY)'
$pidS = 0
if (Test-Path $s.Out) { $m = [regex]::Match((Get-Content $s.Out -Raw), 'PID=(\d+)'); if ($m.Success) { $pidS = [int]$m.Groups[1].Value } }
Check (Wait-For { (Read-Log $s.Log) -match 'event=attachguard\.ready\.pending' } 10 'policy-runtime ready pending') 'case s log: block pending window open'
$attachS1 = Invoke-Attach 'policy-runtime-pending' $pidS 'mode=reclaim'
Check ($attachS1.Exit -ne 0) ("case s block pending still denies external attach (actual " + $attachS1.Exit + ")")
Write-PolicyState $s.Cwd 'audit'
Check (Wait-For { (Read-Log $s.Log) -match 'event=attachguard\.mode\.applied source=policy value=audit' } 10 'policy runtime audit applied') 'case s log: runtime policy audit applied'
$attachS2 = Invoke-Attach 'policy-runtime-audit' $pidS 'mode=reclaim'
Check ($attachS2.Exit -eq 0) ("case s runtime audit lifts ready-pending deny and allows attach (actual " + $attachS2.Exit + ")")
Write-PolicyState $s.Cwd 'block'
Check (Wait-For { (Read-Log $s.Log) -match 'event=attachguard\.mode\.applied source=policy value=block request=block' } 10 'policy runtime block applied') 'case s log: runtime policy block applied'
$attachS3 = Invoke-Attach 'policy-runtime-block' $pidS 'mode=reclaim'
Check ($attachS3.Exit -ne 0) ("case s runtime block denies external attach (actual " + $attachS3.Exit + ")")
Write-PolicyState $s.Cwd 'off'
Check (Wait-For { (Read-Log $s.Log) -match 'event=attachguard\.mode\.applied source=policy value=off' } 10 'policy runtime off applied') 'case s log: runtime policy off applied'
$attachS4 = Invoke-Attach 'policy-runtime-off' $pidS 'mode=reclaim'
Check ($attachS4.Exit -eq 0) ("case s runtime off lets hook pass through (actual " + $attachS4.Exit + ")")
if (-not (Test-Path $s.Marker)) { Set-Content -LiteralPath $s.Marker -Value 'go' -Encoding Ascii }
$null = $s.Proc.WaitForExit(40000)

# =====================================================================
# 汇总
# =====================================================================
Write-Host ''
if ($script:Failures.Count -eq 0) {
    Write-Host ("SS_JYMTI ATTACHGUARD SELFTEST OK (" + $script:CheckCount + " checks)") -ForegroundColor Green
    if ($Keep) { Write-Info ("kept: " + $work) }
    exit 0
}
Write-Host ("SS_JYMTI ATTACHGUARD SELFTEST FAILED (" + $script:Failures.Count + " failures, " +
    $script:CheckCount + " checks)") -ForegroundColor Red
Write-Info ("work dir: " + $work)
foreach ($case in @($a, $b, $c, $d, $e)) {
    $log = Read-Log $case.Log
    if ($log) {
        Write-Host ('--- ' + $case.Name + ' agent log (attachguard lines) ---')
        ($log -split "`n") | Where-Object { $_ -match 'attachguard' } |
            Select-Object -Last 12 | ForEach-Object { Write-Host $_ }
    }
}
exit 1
