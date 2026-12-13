<#
.SYNOPSIS
  B3 native 集成自测：真实 JVM + 已构建 DLL 的 CFLH 路径（PID 门 + native 生成）。

.DESCRIPTION
  与 run-hollowgen-selftest.ps1（纯离线生成器）互补：
    1) 编译 NativeHollowTarget/LateTarget；
    2) 用同一份 ss_hollowgen.c 的 harness 生成 LateTarget 打空字节，放进 hollow/classes；
    3) 用 -agentpath 启动目标 JVM（不 attach、不启动 Forge）；
    4) 目标打印 PID 后，脚本写 active.tsv（PID 门）+ 触发 flag；
    5) 目标加载 LateTarget 并调用 probe()，断言返回 0；
    6) 断言 native 日志出现 source=nativeGenerated 且没有 dispatch.loadhollow.fail。

  通过：最后一行 NATIVE HOLLOW SELFTEST OK，退出码 0。
  环境缺失：退出码 2；断言失败：退出码 1。

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\hollowgen\run-native-hollow-selftest.ps1
#>
[CmdletBinding()]
param(
    [string]$Dll = '',
    [string]$JdkHome = '',
    [switch]$Keep
)

$ErrorActionPreference = 'Stop'

function Write-Step([string]$msg) { Write-Host "[native-hollow] $msg" -ForegroundColor Cyan }
function Fail([string]$msg) { Write-Host "[native-hollow] FAIL: $msg" -ForegroundColor Red; exit 1 }
function Missing([string]$msg) { Write-Host "[native-hollow] SKIP: $msg" -ForegroundColor Yellow; exit 2 }

# ---- JDK --------------------------------------------------------------------
if (-not $JdkHome) { $JdkHome = $env:JDK_HOME }
$commonJdk17 = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
if (-not $JdkHome -and (Test-Path -LiteralPath $commonJdk17)) { $JdkHome = $commonJdk17 }
if (-not $JdkHome) { $JdkHome = $env:JAVA_HOME }
if (-not $JdkHome -or -not (Test-Path -LiteralPath (Join-Path $JdkHome 'bin\javac.exe'))) {
    Missing "找不到 JDK（需要 bin\javac.exe）；用 -JdkHome 指定 JDK 17。"
}
$JdkHome = (Resolve-Path -LiteralPath $JdkHome).Path
$javac = Join-Path $JdkHome 'bin\javac.exe'
$java = Join-Path $JdkHome 'bin\java.exe'

# ---- gcc --------------------------------------------------------------------
$gcc = Join-Path $env:LOCALAPPDATA 'native-toolchain\msys2\mingw64\bin\gcc.exe'
if (-not (Test-Path -LiteralPath $gcc)) {
    $cmd = Get-Command gcc.exe -ErrorAction SilentlyContinue
    if ($cmd) { $gcc = $cmd.Source } else { Missing "找不到 gcc.exe（期望 $gcc）。" }
}
$gccBin = Split-Path -Parent $gcc
$env:PATH = "$gccBin;$env:PATH"

# ---- 路径 -------------------------------------------------------------------
$here = $PSScriptRoot
$jvmtiRoot = (Resolve-Path -LiteralPath (Join-Path $here '..\..')).Path
$srcDir = Join-Path $jvmtiRoot 'src'
if (-not $Dll) { $Dll = Join-Path $jvmtiRoot 'build-gen\starsword_jvmti.dll' }
if (-not (Test-Path -LiteralPath $Dll)) {
    Missing "找不到已构建 DLL：$Dll（先按 README 用 gcc 构建 build-gen）"
}
$Dll = (Resolve-Path -LiteralPath $Dll).Path

$build = Join-Path $here 'build-native'
if (Test-Path -LiteralPath $build) { Remove-Item -LiteralPath $build -Recurse -Force }
$classes = Join-Path $build 'classes'
$hollow = Join-Path $build 'hollow'
$hollowClasses = Join-Path $hollow 'classes'
$tools = Join-Path $build 'tools'
foreach ($d in @($classes, $hollowClasses, $tools)) {
    New-Item -ItemType Directory -Path $d -Force | Out-Null
}
$log = Join-Path $build 'starsword_jvmti.log'
$stdout = Join-Path $build 'target.stdout.txt'
$stderr = Join-Path $build 'target.stderr.txt'
$flag = Join-Path $build 'load.flag'
$result = Join-Path $build 'target.result.txt'
$pidFile = Join-Path $build 'target.pid'
$activeTsv = Join-Path $hollow 'active.tsv'

# ---- 1) 编译目标类 ----------------------------------------------------------
Write-Step "javac NativeHollowTarget + LateTarget"
& $javac -encoding UTF-8 -d $classes `
    (Join-Path $here 'NativeHollowTarget.java') (Join-Path $here 'LateTarget.java') `
    (Join-Path $here 'FallbackOnly.java')
if ($LASTEXITCODE -ne 0) { Fail "javac 失败：$LASTEXITCODE" }
$origLate = Join-Path $classes 'LateTarget.class'
$genLate = Join-Path $hollowClasses 'LateTarget.class'
$origFallback = Join-Path $classes 'FallbackOnly.class'
$fallbackMarker = Join-Path $hollowClasses 'FallbackOnly.class'
# FallbackOnly 没有可打空方法：native 生成必然失败，用原始字节当"预生成 fallback"。
Copy-Item -LiteralPath $origFallback -Destination $fallbackMarker -Force

# ---- 2) 生成目标类的打空字节（作为标记 + fallback） -------------------------
Write-Step "gcc hollowgen harness + 生成 LateTarget 打空字节"
$exe = Join-Path $tools 'hollowgen_harness.exe'
& $gcc -O2 -std=c11 -Wall -Wextra -I $srcDir `
    (Join-Path $here 'hollowgen_harness.c') (Join-Path $srcDir 'ss_hollowgen.c') `
    -o $exe
if ($LASTEXITCODE -ne 0) { Fail "gcc harness 编译失败：$LASTEXITCODE" }
$genOut = (& $exe $origLate $genLate 2>&1) | Out-String
if ($LASTEXITCODE -ne 0) { Write-Host $genOut; Fail "生成 LateTarget 打空字节失败" }
Write-Host ("  " + $genOut.Trim())

# ---- 3) 启动目标 JVM（CFLH + PID 门稍后生效） ------------------------------
Write-Step "启动目标 JVM（-agentpath）"
$agentArg = "-agentpath:$Dll=log=$log,loglevel=debug,hollowdir=$hollow"
$procArgs = @($agentArg, '-cp', $classes, 'NativeHollowTarget', $flag, $result, $pidFile)
$proc = Start-Process -FilePath $java -ArgumentList $procArgs -PassThru -NoNewWindow `
    -RedirectStandardOutput $stdout -RedirectStandardError $stderr
if ($null -eq $proc) { Fail "目标 JVM 启动失败" }

$targetPid = 0
$deadline = [DateTime]::UtcNow.AddSeconds(30)
while ([DateTime]::UtcNow -lt $deadline) {
    if (Test-Path -LiteralPath $pidFile) {
        try {
            $pidText = [System.IO.File]::ReadAllText($pidFile).Trim()
            if ($pidText -match '^(\d+)$') {
                $targetPid = [long]$Matches[1]
                break
            }
        } catch {
            # 目标正在写文件，下一轮再读
        }
    }
    Start-Sleep -Milliseconds 50
}
if ($targetPid -le 0) {
    if (-not $proc.HasExited) { try { $proc.Kill() } catch { } }
    Write-Host (Get-Content -LiteralPath $stdout -ErrorAction SilentlyContinue)
    Write-Host (Get-Content -LiteralPath $stderr -ErrorAction SilentlyContinue)
    Fail "未从目标 pid 文件读到 PID"
}
Write-Host "  target pid=$targetPid"

# active.tsv：只要求 pid 行；class 行是人工核对用的类清单。
$sha = ('0' * 64)
$tsv = "# star_sword dispatch loadhollow active`npid`t$targetPid`njar`t$classes`nsha256`t$sha`ncount`t2`nclass`tLateTarget`nclass`tFallbackOnly`n"
[System.IO.File]::WriteAllText($activeTsv, $tsv, (New-Object System.Text.UTF8Encoding($false)))
Write-Step "写 active.tsv（pid=$targetPid）并触发加载"
[System.IO.File]::WriteAllText($flag, 'load')

# ---- 4) 等目标退出并断言 ----------------------------------------------------
Write-Step "等待目标 JVM 退出"
if (-not $proc.WaitForExit(40000)) {
    try { $proc.Kill() } catch { }
    Fail "目标 JVM 40s 未退出"
}
$targetOut = if (Test-Path -LiteralPath $stdout) { [System.IO.File]::ReadAllText($stdout) } else { '' }
$targetErr = if (Test-Path -LiteralPath $stderr) { [System.IO.File]::ReadAllText($stderr) } else { '' }
Write-Host $targetOut.Trim()
if ($targetErr.Trim().Length -gt 0) { Write-Host $targetErr }

if ($targetOut -notmatch 'PROBE=0') {
    Fail "LateTarget.probe() 未返回 0（stdout 见上）"
}
Write-Host '  [ ok ] LateTarget.probe() == 0（native 打空字节生效）'
if ($targetOut -notmatch 'FALLBACK_LOADED') {
    Fail "FallbackOnly 未成功加载（回退路径失败）"
}
Write-Host '  [ ok ] FallbackOnly 成功加载（生成失败 -> 预生成回退）'

if (-not (Test-Path -LiteralPath $log)) { Fail "native 日志不存在：$log" }
$logText = [System.IO.File]::ReadAllText($log)
if ($logText -notmatch 'dispatch\.loadhollow class=LateTarget methods=2 bytes=\d+ source=nativeGenerated') {
    Write-Host $logText
    Fail "LateTarget 未走 native 生成（日志缺少 source=nativeGenerated methods=2）"
}
Write-Host '  [ ok ] LateTarget 走 source=nativeGenerated（methods=2）'
if ($logText -notmatch 'dispatch\.loadhollow\.fail class=FallbackOnly reason=noHollowableMethods action=failOpen') {
    Write-Host $logText
    Fail "FallbackOnly 未记录预期的生成失败日志"
}
Write-Host '  [ ok ] FallbackOnly 记录 reason=noHollowableMethods action=failOpen'
if ($logText -notmatch 'dispatch\.loadhollow class=FallbackOnly bytes=\d+ source=preGenerated fallback=1') {
    Write-Host $logText
    Fail "FallbackOnly 未回退到预生成字节"
}
Write-Host '  [ ok ] FallbackOnly 回退 source=preGenerated fallback=1'

$failCount = ([regex]::Matches($logText, 'dispatch\.loadhollow\.fail')).Count
if ($failCount -ne 1) {
    Write-Host $logText
    Fail "dispatch.loadhollow.fail 次数异常：$failCount（期望只有 FallbackOnly 的 1 次）"
}
Write-Host '  [ ok ] 仅 1 次预期内的 fail（LateTarget 无失败）'

$hit = [regex]::Match($logText, 'dispatch\.loadhollow class=LateTarget methods=(\d+) bytes=(\d+) source=nativeGenerated count=\d+')
if (-not $hit.Success) {
    Fail "找不到完整的 dispatch.loadhollow 生成日志"
}
Write-Host ("  [ ok ] " + $hit.Value)

if (-not $Keep) {
    # 保留日志便于审计；只提示路径，不自动删除。
    Write-Host "  日志：$log"
} else {
    Write-Host "  -Keep：保留 $build 便于排查"
}

Write-Host 'NATIVE HOLLOW SELFTEST OK' -ForegroundColor Green
exit 0
