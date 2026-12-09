<#
.SYNOPSIS
  starsword_jvmti M0 真实联调自测（纯 JDK 目标 JVM + 外部进程 attach，不依赖游戏/任何第三方类）。

.DESCRIPTION
  流程（全部在本机可复现）：
    1) 定位 JDK17 / DLL（默认用本机原生工具链产物；可 -Build 现场构建）；
    2) javac 编译 selftest/src 下的 4 个纯 JDK 类；
    3) Start-Process 起一个目标 JVM（starsword.selftest.DummyMain）：打印 PID/READY 后等待标记文件；
    4) Start-Process 起**外部** attach 进程（starsword.selftest.AttachMain）用 JDK Attach API
       的 loadAgentPath 把 DLL 注入目标 JVM（同一 JVM 内 self-attach 不允许，必须外部进程）；
    5) 写标记文件 -> 目标 JVM 在 hook 注册之后才加载 Sample/SampleAux -> 产生 load 期 hook.callback；
    6) 断言 agent 日志顺序与内容：agent.start -> agent.getenv ok=1 -> caps.result -> agent.ready
       -> classes.summary（含配置的采样前缀计数）-> 至少 2 条 hook.callback（seq/name/len/sha256）；
    7) 清理并输出 SS_JYMTI M0 SELFTEST OK / FAIL。

  说明：M2（用 patchDir 让合成类行为翻转 + 错指纹 patch.reject）依赖 native/selftest 夹具，
  夹具就绪后在本脚本基础上扩展；当前只覆盖 M0。

.PARAMETER JdkHome
  JDK17 路径；缺省顺序：本参数 > $env:JDK_HOME > 本机常见 JDK17 路径 > $env:JAVA_HOME。

.PARAMETER DllPath
  starsword_jvmti.dll 路径；缺省为原生工具链产物
  C:\Users\luoxi\AppData\Local\native-toolchain\out\starsword_jvmti\starsword_jvmti.dll。

.PARAMETER Build
  先用原生工具链脚本现场构建 DLL（CMake+Ninja+GCC），再跑联调。

.PARAMETER Keep
  保留临时目录（class/日志/控制台输出）便于排查；默认结束后清理。

.PARAMETER WaitSeconds
  各等待阶段的最大秒数，默认 30。

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-m0-selftest.ps1 -Build -Keep
#>
[CmdletBinding()]
param(
    [string]$JdkHome = "",
    [string]$DllPath = "",
    [switch]$Build,
    [switch]$Keep,
    [int]$WaitSeconds = 30
)

$ErrorActionPreference = 'Stop'
$script:Failures = New-Object System.Collections.ArrayList
$script:KeyLines = New-Object System.Collections.ArrayList
$script:CheckCount = 0

function Write-Info([string]$msg) { Write-Host ("[selftest] " + $msg) }
function Write-Ok([string]$msg) { $script:CheckCount++; Write-Host ("[ ok ] " + $msg) }
function Add-Failure([string]$msg) {
    [void]$script:Failures.Add($msg)
    Write-Host ("[FAIL] " + $msg) -ForegroundColor Red
}
function Check([bool]$condition, [string]$msg) {
    if ($condition) { Write-Ok $msg } else { Add-Failure $msg }
}

$root = Split-Path -Parent $MyInvocation.MyCommand.Path
$agentRoot = Split-Path -Parent $root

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
if (-not $jdk) { Add-Failure "找不到 JDK17：请用 -JdkHome 指定"; }
if ($jdk -and -not (Test-Path -LiteralPath $jdk)) { Add-Failure "JDK 路径不存在：$jdk" }
if ($jdk) { $jdk = (Resolve-Path -LiteralPath $jdk).Path }
$javac = if ($jdk) { Join-Path $jdk 'bin\javac.exe' } else { '' }
$java = if ($jdk) { Join-Path $jdk 'bin\java.exe' } else { '' }
if (-not (Test-Path -LiteralPath $javac)) { Add-Failure "找不到 javac：$javac" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI M0 SELFTEST FAIL' -ForegroundColor Red; exit 1 }
Write-Info ("JDK17 = " + $jdk)

# ---------------------------------------------------------------------------
# 2) DLL（默认用已装好的原生工具链产物；-Build 现场构建）
# ---------------------------------------------------------------------------
$toolchain = 'C:\Users\luoxi\AppData\Local\native-toolchain'
$toolchainScript = Join-Path $toolchain 'build-jvmti.ps1'
$toolchainDll = Join-Path $toolchain 'out\starsword_jvmti\starsword_jvmti.dll'
if (-not $DllPath) { $DllPath = $toolchainDll }

if ($Build -or -not (Test-Path -LiteralPath $DllPath)) {
    if (-not (Test-Path -LiteralPath $toolchainScript)) {
        Add-Failure "缺少原生工具链构建脚本：$toolchainScript（请确认工具链已安装，不要重装/联网）"
    } else {
        Write-Info "用原生工具链构建 DLL：$toolchainScript"
        $psExe = (Get-Command powershell.exe -ErrorAction SilentlyContinue).Source
        if (-not $psExe) { $psExe = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe' }
        & $psExe -NoProfile -ExecutionPolicy Bypass -File $toolchainScript 2>&1 |
            ForEach-Object { Write-Host ("    " + $_) }
        if ($LASTEXITCODE -ne 0) { Add-Failure "工具链构建失败（exit=$LASTEXITCODE）" }
    }
}
if ($DllPath -and -not (Test-Path -LiteralPath $DllPath)) { Add-Failure "DLL 不存在：$DllPath" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI M0 SELFTEST FAIL' -ForegroundColor Red; exit 1 }
$DllPath = (Resolve-Path -LiteralPath $DllPath).Path
$dllInfo = Get-Item -LiteralPath $DllPath
$dllSha = (Get-FileHash -LiteralPath $DllPath -Algorithm SHA256).Hash.ToLower()
Write-Info ("DLL = " + $DllPath)
Write-Info ("DLL size = " + $dllInfo.Length + "  sha256 = " + $dllSha)

# 导出符号快速确认（工具链自带 objdump；没有就跳过，不阻塞）
$objdump = Join-Path $toolchain 'msys2\mingw64\bin\objdump.exe'
if (Test-Path -LiteralPath $objdump) {
    $exports = (& $objdump -p $DllPath | Out-String)
    foreach ($sym in @('Agent_OnLoad', 'Agent_OnAttach', 'JNI_OnLoad')) {
        Check ($exports -match [regex]::Escape($sym)) ("DLL 导出 " + $sym)
    }
} else {
    Write-Info "未找到 objdump，跳过导出符号确认（工具链构建脚本本身会校验）"
}

# ---------------------------------------------------------------------------
# 3) 工作目录（纯 ASCII 路径）与编译
# ---------------------------------------------------------------------------
$work = Join-Path $env:TEMP 'starsword_jvmti_m0'
if ($work -notmatch '^[\x20-\x7E]+$') { $work = 'C:\starsword_jvmti_m0' }
if (Test-Path -LiteralPath $work) { Remove-Item -LiteralPath $work -Recurse -Force }
$classesDir = Join-Path $work 'classes'
$logsDir = Join-Path $work 'logs'
New-Item -ItemType Directory -Force -Path $classesDir, $logsDir | Out-Null
$agentLog = Join-Path $logsDir 'agent.log'
Write-Info ("work = " + $work)

$srcs = @(Get-ChildItem -LiteralPath (Join-Path $root 'src') -Recurse -Filter '*.java' -File |
    ForEach-Object { $_.FullName })
if ($srcs.Count -lt 3) { Add-Failure "selftest/src 下 Java 源文件不足（$($srcs.Count)）" }
Write-Info ("javac " + $srcs.Count + " 个源文件")
& $javac -encoding UTF-8 -d $classesDir @srcs
if ($LASTEXITCODE -ne 0) { Add-Failure "javac 编译失败（exit=$LASTEXITCODE）" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI M0 SELFTEST FAIL' -ForegroundColor Red; exit 1 }

# ---------------------------------------------------------------------------
# 4) 起目标 JVM（等待 attach 完成后再加载采样类）
# ---------------------------------------------------------------------------
$marker = Join-Path $work 'go.load'
$dummyOut = Join-Path $logsDir 'dummy.out.log'
$dummyErr = Join-Path $logsDir 'dummy.err.log'
$options = "log=$agentLog,sampleprefixes=starsword.selftest.,maxPerClass=3,maxTotal=500,retransform=starsword.selftest.DummyMain"

$dummy = Start-Process -FilePath $java `
    -ArgumentList @('-cp', $classesDir, 'starsword.selftest.DummyMain', $marker, '60') `
    -RedirectStandardOutput $dummyOut -RedirectStandardError $dummyErr `
    -WindowStyle Hidden -PassThru
Write-Info ("目标 JVM 已启动 pid=" + $dummy.Id)

$deadline = (Get-Date).AddSeconds($WaitSeconds)
$ready = $false
while ((Get-Date) -lt $deadline) {
    if ($dummy.HasExited) { break }
    if (Test-Path -LiteralPath $dummyOut) {
        $txt = Get-Content -LiteralPath $dummyOut -Raw -ErrorAction SilentlyContinue
        if ($txt -and $txt -match 'READY') { $ready = $true; break }
    }
    Start-Sleep -Milliseconds 100
}
Check $ready '目标 JVM 打印 READY（纯 JDK dummy 启动成功）'
if (-not $ready) {
    if (Test-Path -LiteralPath $dummyErr) { Write-Host (Get-Content -LiteralPath $dummyErr -Raw) -ForegroundColor Red }
    Add-Failure '目标 JVM 未就绪'
}

# ---------------------------------------------------------------------------
# 5) 外部进程 attach（Start-Process + JDK Attach API loadAgentPath）
# ---------------------------------------------------------------------------
if ($script:Failures.Count -eq 0) {
    $attachOut = Join-Path $logsDir 'attach.out.log'
    $attachErr = Join-Path $logsDir 'attach.err.log'
    $attach = Start-Process -FilePath $java `
        -ArgumentList @('-cp', $classesDir, 'starsword.selftest.AttachMain', "$($dummy.Id)", $DllPath, $options) `
        -RedirectStandardOutput $attachOut -RedirectStandardError $attachErr `
        -WindowStyle Hidden -PassThru -Wait
    $attachText = ''
    if (Test-Path -LiteralPath $attachOut) { $attachText = Get-Content -LiteralPath $attachOut -Raw }
    $attachErrText = ''
    if (Test-Path -LiteralPath $attachErr) { $attachErrText = Get-Content -LiteralPath $attachErr -Raw }
    Check ($attach.ExitCode -eq 0 -and $attachText -match 'ATTACH OK') '外部进程 loadAgentPath attach 成功（ATTACH OK）'
    if ($attach.ExitCode -ne 0) {
        Add-Failure "attach 进程退出码 $($attach.ExitCode)"
        if ($attachErrText) { Write-Host ("attach stderr: " + $attachErrText) -ForegroundColor Yellow }
    }
}

# ---------------------------------------------------------------------------
# 6) 触发 attach 之后的类加载，然后断言 agent 日志
# ---------------------------------------------------------------------------
$hookCallbacks = 0
if ($script:Failures.Count -eq 0) {
    Start-Sleep -Milliseconds 400
    [System.IO.File]::WriteAllText($marker, 'go')

    $deadline = (Get-Date).AddSeconds($WaitSeconds)
    $samplesLoaded = $false
    while ((Get-Date) -lt $deadline) {
        if (Test-Path -LiteralPath $dummyOut) {
            $t = Get-Content -LiteralPath $dummyOut -Raw -ErrorAction SilentlyContinue
            if ($t -and $t -match 'SAMPLE_AUX=') { $samplesLoaded = $true; break }
        }
        if ($dummy.HasExited) { break }
        Start-Sleep -Milliseconds 100
    }
    Check $samplesLoaded 'hook 注册后的类加载完成（SAMPLE_FLAG/SAMPLE_AUX 已打印）'
    Check (-not $dummy.HasExited) '目标 JVM 在 attach 后仍存活（未崩溃）'

    # 等 agent 日志写完最后几行
    Start-Sleep -Milliseconds 800
    if (-not (Test-Path -LiteralPath $agentLog)) {
        Add-Failure "agent 日志不存在：$agentLog"
    } else {
        $lines = @(Get-Content -LiteralPath $agentLog)
        Write-Info ("agent 日志行数 = " + $lines.Count)

        function Find-Index([string]$pattern) {
            for ($i = 0; $i -lt $lines.Count; $i++) {
                if ($lines[$i] -match $pattern) { return $i }
            }
            return -1
        }
        function Find-All([string]$pattern) {
            $result = @()
            for ($i = 0; $i -lt $lines.Count; $i++) {
                if ($lines[$i] -match $pattern) { $result += $i }
            }
            return $result
        }
        function Assert-Line([string]$name, [string]$pattern) {
            $idx = Find-Index $pattern
            if ($idx -lt 0) {
                Add-Failure ($name + "（日志缺少匹配：" + $pattern + "）")
                return -1
            }
            Write-Ok $name
            [void]$script:KeyLines.Add($lines[$idx])
            return $idx
        }

        $iStart = Assert-Line 'agent.start 出现' 'event=agent\.start'
        $iGetenv = Assert-Line 'agent.getenv ok=1' 'event=agent\.getenv .*ok=1'
        $iCaps = Assert-Line 'caps.result 出现（能力位汇总）' 'event=caps\.result'
        $iReady = Assert-Line 'agent.ready 出现' 'event=agent\.ready'
        $iSummary = Assert-Line 'classes.summary 出现' 'event=classes\.summary'
        $iPrefix = Assert-Line 'classes.prefix 显示采样前缀计数' 'event=classes\.prefix .*prefix=starsword\.selftest\. count=[1-9][0-9]*'

        $capsLine = ''
        if ($iCaps -ge 0) { $capsLine = $lines[$iCaps] }
        Check ($capsLine -match 'classHook=1') '能力位：can_generate_all_class_hook_events 已获得（可观测 load 期字节）'
        Check ($capsLine -match 'retransform=1') '能力位：can_retransform_classes 已获得'
        Check ($capsLine -match 'getBytecodes=1') '能力位：can_get_bytecodes 已获得'

        if (($iStart -ge 0) -and ($iGetenv -ge 0) -and ($iCaps -ge 0) -and ($iReady -ge 0) -and ($iSummary -ge 0)) {
            Check ($iStart -lt $iGetenv -and $iGetenv -lt $iCaps -and $iCaps -lt $iReady -and $iReady -lt $iSummary) `
                '日志顺序：agent.start -> getenv -> caps.result -> agent.ready -> classes.summary'
        }

        $cbIdx = @(Find-All 'event=hook\.callback')
        $hookCallbacks = $cbIdx.Count
        Write-Info ("hook.callback 条数 = " + $hookCallbacks)
        Check ($hookCallbacks -ge 2) 'hook.callback 至少 2 条（retransform + attach 后 load 期，均由采样前缀命中）'
        $cbOk = 0
        foreach ($idx in $cbIdx) {
            $line = $lines[$idx]
            if ($line -match 'seq=[0-9]+' -and $line -match 'name=starsword\.selftest\.' `
                -and $line -match 'len=[0-9]+' -and $line -match 'sha256=[0-9a-f]{64}') { $cbOk++ }
            if ($script:KeyLines.Count -lt 40) { [void]$script:KeyLines.Add($line) }
        }
        Check ($cbOk -ge 2 -and $cbOk -eq $hookCallbacks) '每条 hook.callback 带 seq/name/len/sha256（采样前缀命中）'

        # 展示关键行（供人工核对 / 回报 Lead）
        Write-Host ''
        Write-Host '=== agent 日志关键行 ===' -ForegroundColor Cyan
        foreach ($line in $script:KeyLines) { Write-Host $line }
        Write-Host ''
        Write-Host '=== 目标 JVM 控制台 ===' -ForegroundColor Cyan
        if (Test-Path -LiteralPath $dummyOut) {
            Get-Content -LiteralPath $dummyOut | Where-Object { $_ -match 'PID=|READY|SAMPLE_|DONE' } | ForEach-Object { Write-Host $_ }
        }
    }
}

# ---------------------------------------------------------------------------
# 7) 清理 + 汇总
# ---------------------------------------------------------------------------
if ($dummy -and -not $dummy.HasExited) {
    try { Stop-Process -Id $dummy.Id -Force -ErrorAction SilentlyContinue } catch { }
}
if (Test-Path -LiteralPath $agentLog) {
    Write-Info ("agent 日志：" + $agentLog)
    if (-not $Keep) { Write-Info "（加 -Keep 可保留 $work 目录）" }
}

if ($script:Failures.Count -eq 0) {
    if ($Keep) {
        Write-Info ("保留临时目录：" + $work)
    } else {
        Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
    }
    Write-Host ''
    Write-Host ("M0 联调通过：" + $script:CheckCount + " 项检查，0 项失败；hook.callback=" + $hookCallbacks) -ForegroundColor Green
    Write-Host 'SS_JYMTI M0 SELFTEST OK'
    exit 0
} else {
    Write-Host ''
    Write-Host ("M0 联调失败：" + $script:CheckCount + " 项检查，" + $script:Failures.Count + " 项失败") -ForegroundColor Red
    foreach ($f in $script:Failures) { Write-Host ("  - " + $f) -ForegroundColor Red }
    Write-Host ("临时目录（保留用于排查）：" + $work)
    Write-Host 'SS_JYMTI M0 SELFTEST FAIL'
    exit 1
}
