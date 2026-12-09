<#
.SYNOPSIS
  starsword_jvmti 运行期"已加载类字节回读"自测（checkClasses / checkDelay）。

.DESCRIPTION
  验证延迟 agent 线程（JVMTI RunAgentThread）能在 attach 之后、目标类已加载时回读方法字节码：

    1) 目标 JVM（starsword.selftest.DummyMain）打印 PID/READY 后等待标记文件；
    2) 外部进程用 JDK Attach API loadAgentPath 注入 DLL，options 带
       checkclasses=starsword.selftest.Sample + checkdelay=1（1 秒后回读）；
    3) 写标记文件 -> DummyMain 在 hook 注册后才 Class.forName 加载 Sample
       （所以 attach 那一刻 Sample **还没加载**，这正是 retransform= 覆盖不到的窗口）；
    4) 断言 agent 日志出现：
         check.start（delay=1 classes=1）
         check.class name=starsword.selftest.Sample present=1
         check.bytecodes class=starsword.selftest.Sample method=allow ... len=<n> sha12=<12hex> body=<hex>
         check.done ok=1 present=1 bytecodes>=1
    5) 目标 JVM 全程存活（未崩溃），最后输出 SS_JYMTI CHECK SELFTEST OK。

  通用性：agent 不内置任何目标类；本脚本示例类名全部是中性自测类 starsword.selftest.*。

.PARAMETER JdkHome
  JDK17 路径；缺省顺序：本参数 > $env:JDK_HOME > 本机常见 JDK17 路径 > $env:JAVA_HOME。

.PARAMETER DllPath
  starsword_jvmti.dll 路径；缺省为原生工具链产物。

.PARAMETER Build
  先用原生工具链脚本现场构建 DLL。

.PARAMETER Keep
  保留临时目录（class/日志/控制台输出）便于排查。

.PARAMETER WaitSeconds
  各等待阶段最大秒数，默认 30。

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-check-selftest.ps1 -Keep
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

function Write-Info([string]$msg) { Write-Host ("[check] " + $msg) }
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
if (-not $jdk) { Add-Failure "找不到 JDK17：请用 -JdkHome 指定" }
if ($jdk -and -not (Test-Path -LiteralPath $jdk)) { Add-Failure "JDK 路径不存在：$jdk" }
if ($jdk) { $jdk = (Resolve-Path -LiteralPath $jdk).Path }
$javac = if ($jdk) { Join-Path $jdk 'bin\javac.exe' } else { '' }
$java = if ($jdk) { Join-Path $jdk 'bin\java.exe' } else { '' }
if (-not (Test-Path -LiteralPath $javac)) { Add-Failure "找不到 javac：$javac" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI CHECK SELFTEST FAIL' -ForegroundColor Red; exit 1 }
Write-Info ("JDK17 = " + $jdk)

# ---------------------------------------------------------------------------
# 2) DLL（默认用已构建好的原生工具链产物；-Build 现场构建）
# ---------------------------------------------------------------------------
$toolchain = 'C:\Users\luoxi\AppData\Local\native-toolchain'
$toolchainScript = Join-Path $toolchain 'build-jvmti.ps1'
$toolchainDll = Join-Path $toolchain 'out\starsword_jvmti\starsword_jvmti.dll'
if (-not $DllPath) { $DllPath = $toolchainDll }

if ($Build -or -not (Test-Path -LiteralPath $DllPath)) {
    if (-not (Test-Path -LiteralPath $toolchainScript)) {
        Add-Failure "缺少原生工具链构建脚本：$toolchainScript"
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
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI CHECK SELFTEST FAIL' -ForegroundColor Red; exit 1 }
$DllPath = (Resolve-Path -LiteralPath $DllPath).Path
$dllInfo = Get-Item -LiteralPath $DllPath
$dllSha = (Get-FileHash -LiteralPath $DllPath -Algorithm SHA256).Hash.ToLower()
Write-Info ("DLL = " + $DllPath + "  size=" + $dllInfo.Length + "  sha256=" + $dllSha)

# ---------------------------------------------------------------------------
# 3) 工作目录 + 编译纯 JDK 测试类
# ---------------------------------------------------------------------------
$work = Join-Path $env:TEMP 'starsword_jvmti_check'
if ($work -notmatch '^[\x20-\x7E]+$') { $work = 'C:\starsword_jvmti_check' }
if (Test-Path -LiteralPath $work) { Remove-Item -LiteralPath $work -Recurse -Force }
$classesDir = Join-Path $work 'classes'
$logsDir = Join-Path $work 'logs'
New-Item -ItemType Directory -Force -Path $classesDir, $logsDir | Out-Null
$agentLog = Join-Path $logsDir 'agent.log'
Write-Info ("work = " + $work)

$srcs = @(Get-ChildItem -LiteralPath (Join-Path $root 'src') -Recurse -Filter '*.java' -File |
    ForEach-Object { $_.FullName })
Write-Info ("javac " + $srcs.Count + " 个源文件")
& $javac -encoding UTF-8 -d $classesDir @srcs
if ($LASTEXITCODE -ne 0) { Add-Failure "javac 编译失败（exit=$LASTEXITCODE）" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI CHECK SELFTEST FAIL' -ForegroundColor Red; exit 1 }

# ---------------------------------------------------------------------------
# 4) 起目标 JVM（等待外部 attach；attach 之后才加载 Sample）
# ---------------------------------------------------------------------------
$marker = Join-Path $work 'go.load'
$dummyOut = Join-Path $logsDir 'dummy.out.log'
$dummyErr = Join-Path $logsDir 'dummy.err.log'
$checkClass = 'starsword.selftest.Sample'
$options = "log=$agentLog,maxPerClass=3,maxTotal=500,checkclasses=$checkClass,checkdelay=1"

$dummy = Start-Process -FilePath $java `
    -ArgumentList @('-cp', $classesDir, 'starsword.selftest.DummyMain', $marker, '60') `
    -RedirectStandardOutput $dummyOut -RedirectStandardError $dummyErr `
    -WindowStyle Hidden -PassThru
Write-Info ("目标 JVM 已启动 pid=" + $dummy.Id)

try {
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

    # -----------------------------------------------------------------------
    # 5) 外部进程 attach（loadAgentPath；options 带 checkclasses/checkdelay）
    # -----------------------------------------------------------------------
    if ($script:Failures.Count -eq 0) {
        $attachOut = Join-Path $logsDir 'attach.out.log'
        $attachErr = Join-Path $logsDir 'attach.err.log'
        $attach = Start-Process -FilePath $java `
            -ArgumentList @('-cp', $classesDir, 'starsword.selftest.AttachMain', "$($dummy.Id)", $DllPath, $options) `
            -RedirectStandardOutput $attachOut -RedirectStandardError $attachErr `
            -WindowStyle Hidden -PassThru -Wait
        $attachText = ''
        if (Test-Path -LiteralPath $attachOut) { $attachText = Get-Content -LiteralPath $attachOut -Raw }
        Check ($attach.ExitCode -eq 0 -and $attachText -match 'ATTACH OK') '外部进程 loadAgentPath attach 成功（ATTACH OK）'
        if ($attach.ExitCode -ne 0 -and (Test-Path -LiteralPath $attachErr)) {
            Write-Host (Get-Content -LiteralPath $attachErr -Raw) -ForegroundColor Yellow
        }
    }

    # -----------------------------------------------------------------------
    # 6) attach 之后才加载 Sample，然后等延迟回读线程（checkdelay=1）输出
    # -----------------------------------------------------------------------
    if ($script:Failures.Count -eq 0) {
        [System.IO.File]::WriteAllText($marker, 'go')

        $deadline = (Get-Date).AddSeconds($WaitSeconds)
        $checkDone = $false
        while ((Get-Date) -lt $deadline) {
            if (Test-Path -LiteralPath $agentLog) {
                $t = Get-Content -LiteralPath $agentLog -Raw -ErrorAction SilentlyContinue
                if ($t -and $t -match 'event=check\.done ok=1') { $checkDone = $true; break }
            }
            if ($dummy.HasExited) { break }
            Start-Sleep -Milliseconds 100
        }
        Check $checkDone '延迟回读完成（日志出现 check.done ok=1）'
        Check (-not $dummy.HasExited) '目标 JVM 在延迟回读后仍存活（未崩溃）'

        if (-not (Test-Path -LiteralPath $agentLog)) {
            Add-Failure "agent 日志不存在：$agentLog"
        } else {
            $lines = @(Get-Content -LiteralPath $agentLog)
            Write-Info ("agent 日志行数 = " + $lines.Count)

            $iStart = Find-Line $lines 'event=check\.start .*delay=1 classes=1'
            Check ($iStart -ge 0) 'check.start 带 delay=1 classes=1'
            if ($iStart -ge 0) { [void]$script:KeyLines.Add($lines[$iStart]) }

            $iClass = Find-Line $lines ('event=check\.class .*name=' + [regex]::Escape($checkClass) + ' present=1')
            Check ($iClass -ge 0) 'check.class 显示目标类 present=1（attach 后已加载）'
            if ($iClass -ge 0) { [void]$script:KeyLines.Add($lines[$iClass]) }

            $iAllow = Find-Line $lines ('event=check\.bytecodes .*class=' + [regex]::Escape($checkClass) +
                ' method=allow desc=\S+ len=[1-9][0-9]* sha12=[0-9a-f]{12} body=[0-9a-f]+')
            Check ($iAllow -ge 0) 'check.bytecodes 回读到 method=allow（len/sha12/body 齐全）'
            if ($iAllow -ge 0) { [void]$script:KeyLines.Add($lines[$iAllow]) }

            $iDone = Find-Line $lines 'event=check\.done ok=1 .*present=1 .*bytecodes=[1-9][0-9]*'
            Check ($iDone -ge 0) 'check.done 汇总 present=1 且 bytecodes>=1'
            if ($iDone -ge 0) { [void]$script:KeyLines.Add($lines[$iDone]) }

            $bcLines = @($lines | Where-Object { $_ -match 'event=check\.bytecodes ' })
            Check ($bcLines.Count -ge 2) ("check.bytecodes 至少 2 条（实际 " + $bcLines.Count + "，含 <init>/flag/allow）")
            $badBc = @($bcLines | Where-Object { $_ -notmatch 'sha12=[0-9a-f]{12}' -or $_ -notmatch 'len=[1-9][0-9]*' })
            Check ($badBc.Count -eq 0) '每条 check.bytecodes 都带 len/sha12'
            foreach ($ln in $bcLines) { if ($script:KeyLines.Count -lt 40) { [void]$script:KeyLines.Add($ln) } }

            # 配置了 checkclasses 时不应出现"目标类不存在"
            $absent = @($lines | Where-Object { $_ -match ('event=check\.class .*name=' + [regex]::Escape($checkClass) + ' present=0') })
            Check ($absent.Count -eq 0) '没有 "check.class ... present=0"（目标类确实已加载）'

            Write-Host ''
            Write-Host '=== agent 日志关键行（check） ===' -ForegroundColor Cyan
            foreach ($line in $script:KeyLines) { Write-Host $line }
            Write-Host ''
        }
    }
} finally {
    if ($dummy -and -not $dummy.HasExited) {
        try { Stop-Process -Id $dummy.Id -Force -ErrorAction SilentlyContinue } catch { }
    }
}

# ---------------------------------------------------------------------------
# 7) 清理 + 汇总
# ---------------------------------------------------------------------------
if ($script:Failures.Count -eq 0) {
    if ($Keep) {
        Write-Info ("保留临时目录：" + $work)
    } else {
        Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
    }
    Write-Host ''
    Write-Host ("CHECK 联调通过：" + $script:CheckCount + " 项检查，0 项失败") -ForegroundColor Green
    Write-Host 'SS_JYMTI CHECK SELFTEST OK'
    exit 0
} else {
    Write-Host ''
    Write-Host ("CHECK 联调失败：" + $script:CheckCount + " 项检查，" + $script:Failures.Count + " 项失败") -ForegroundColor Red
    foreach ($f in $script:Failures) { Write-Host ("  - " + $f) -ForegroundColor Red }
    Write-Host ("临时目录（保留用于排查）：" + $work)
    Write-Host 'SS_JYMTI CHECK SELFTEST FAIL'
    exit 1
}
