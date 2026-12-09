<#
.SYNOPSIS
  starsword_jvmti 运行期字节导出（dumpDir/dumpClasses）真实联调自测。

.DESCRIPTION
  用普通 JDK17 JVM + 外部进程 attach 验证"运行期真实类字节导出"：
    1) 目标 JVM 打印 READY 后等标记文件；外部 attach 进程 loadAgentPath 注入 DLL，
       options 带 dumpdir=<临时目录> + dumpclasses=starsword.selftest.；
    2) attach 时 retransform=starsword.selftest.DummyMain：hook 收到 JVM 重构字节 ->
       导出 mode=retransform 的 <点号内部名>.class；
    3) 写标记文件后目标 JVM 才加载 Sample/SampleAux -> hook 收到加载期字节 ->
       导出 mode=load 的 <点号内部名>.class；
    4) 断言（全部基于文件内容，不硬编码任何字节指纹）：
       - dump 目录出现 .class（CAFEBABE 魔数）与 sidecar <.class>.sha256；
       - sidecar 的 SHA-256 == 对应 .class 文件字节的 SHA-256（Get-FileHash 校验）；
       - dump-index.tsv 每行 5 列 TAB：sha256 / mode(load|retransform) / internalName /
         length / isa=<...>；sha 与 sidecar 一致、length 与文件大小一致；
       - index 同时出现 mode=load 与 mode=retransform 行；
       - load 期导出的 Sample.class 与编译产物 classes/starsword/selftest/Sample.class
         字节一致（load 期字节=磁盘字节），而 retransform 的 DummyMain 记录与磁盘
         SHA 不同（实测语义，仅记录，不强制断言）；
       - agent 日志有 dump.config ok=1 与 >=2 条 dump.file；目标 JVM 未崩溃；
    5) 打印关键行与 dump 文件示例路径，清理临时目录（-Keep 保留）。
  期望最后一行：SS_JYMTI DUMP SELFTEST OK

.PARAMETER JdkHome
  JDK17 路径；缺省顺序：本参数 > $env:JDK_HOME > 本机常见 JDK17 路径 > $env:JAVA_HOME。

.PARAMETER DllPath
  starsword_jvmti.dll 路径；缺省为原生工具链产物。

.PARAMETER Build
  先用原生工具链脚本现场构建 DLL。

.PARAMETER Keep
  保留临时目录（class/日志/dump 输出）便于排查。

.PARAMETER WaitSeconds
  各等待阶段最大秒数，默认 30。

.EXAMPLE
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-dump-selftest.ps1 -Keep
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

function Write-Info([string]$msg) { Write-Host ("[dump] " + $msg) }
function Write-Ok([string]$msg) { $script:CheckCount++; Write-Host ("[ ok ] " + $msg) }
function Add-Failure([string]$msg) {
    [void]$script:Failures.Add($msg)
    Write-Host ("[FAIL] " + $msg) -ForegroundColor Red
}
function Check([bool]$condition, [string]$msg) {
    if ($condition) { Write-Ok $msg } else { Add-Failure $msg }
}
function Get-Sha256([string]$path) {
    return (Get-FileHash -LiteralPath $path -Algorithm SHA256).Hash.ToLower()
}

$selftestDir = $PSScriptRoot
$agentRoot = Split-Path -Parent $selftestDir
$toolchain = 'C:\Users\luoxi\AppData\Local\native-toolchain'
$toolchainScript = Join-Path $toolchain 'build-jvmti.ps1'
$toolchainDll = Join-Path $toolchain 'out\starsword_jvmti\starsword_jvmti.dll'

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
if ($jdk -and -not (Test-Path -LiteralPath $jdk)) { Add-Failure "JDK 路径不存在：$jdk" }
if ($jdk) { $jdk = (Resolve-Path -LiteralPath $jdk).Path }
$javac = if ($jdk) { Join-Path $jdk 'bin\javac.exe' } else { '' }
$java = if ($jdk) { Join-Path $jdk 'bin\java.exe' } else { '' }
if (-not (Test-Path -LiteralPath $javac)) { Add-Failure "找不到 javac：$javac" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI DUMP SELFTEST FAIL' -ForegroundColor Red; exit 1 }
Write-Info ("JDK17 = " + $jdk)

# ---------------------------------------------------------------------------
# 2) DLL（默认用已构建好的原生工具链产物；-Build 现场构建）
# ---------------------------------------------------------------------------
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
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI DUMP SELFTEST FAIL' -ForegroundColor Red; exit 1 }
$DllPath = (Resolve-Path -LiteralPath $DllPath).Path
$dllSize = (Get-Item -LiteralPath $DllPath).Length
$dllSha = Get-Sha256 $DllPath
Write-Info ("DLL = " + $DllPath + "  size=" + $dllSize + "  sha256=" + $dllSha)

# ---------------------------------------------------------------------------
# 3) 工作目录（纯 ASCII 路径）与编译
# ---------------------------------------------------------------------------
$work = Join-Path $env:TEMP 'starsword_jvmti_dump'
if ($work -notmatch '^[\x20-\x7E]+$') { $work = 'C:\starsword_jvmti_dump' }
if (Test-Path -LiteralPath $work) { Remove-Item -LiteralPath $work -Recurse -Force }
$classesDir = Join-Path $work 'classes'
$logsDir = Join-Path $work 'logs'
$dumpDir = Join-Path $work 'dumped'
New-Item -ItemType Directory -Force -Path $classesDir, $logsDir | Out-Null
$agentLog = Join-Path $logsDir 'agent.log'
Write-Info ("work = " + $work)

$srcs = @(Get-ChildItem -LiteralPath (Join-Path $selftestDir 'src') -Recurse -Filter '*.java' -File |
    ForEach-Object { $_.FullName })
if ($srcs.Count -lt 3) { Add-Failure "selftest/src 下 Java 源文件不足（$($srcs.Count)）" }
Write-Info ("javac " + $srcs.Count + " 个源文件")
& $javac -encoding UTF-8 -d $classesDir @srcs
if ($LASTEXITCODE -ne 0) { Add-Failure "javac 编译失败（exit=$LASTEXITCODE）" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI DUMP SELFTEST FAIL' -ForegroundColor Red; exit 1 }

# ---------------------------------------------------------------------------
# 4) 起目标 JVM + 外部 attach（带 dumpdir / dumpclasses / retransform）
# ---------------------------------------------------------------------------
$marker = Join-Path $work 'go.load'
$dummyOut = Join-Path $logsDir 'dummy.out.log'
$dummyErr = Join-Path $logsDir 'dummy.err.log'
$options = "log=$agentLog" +
    ",dumpdir=$dumpDir" +
    ",dumpclasses=starsword.selftest." +
    ",maxdumpclass=4" +
    ",maxdumpfiles=50" +
    ",sampleprefixes=starsword.selftest." +
    ",maxPerClass=3,maxTotal=500" +
    ",retransform=starsword.selftest.DummyMain"
Write-Info ("agent options = " + $options)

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

$attachOk = $false
if ($script:Failures.Count -eq 0) {
    $attachOut = Join-Path $logsDir 'attach.out.log'
    $attachErr = Join-Path $logsDir 'attach.err.log'
    $attach = Start-Process -FilePath $java `
        -ArgumentList @('-cp', $classesDir, 'starsword.selftest.AttachMain', "$($dummy.Id)", $DllPath, $options) `
        -RedirectStandardOutput $attachOut -RedirectStandardError $attachErr `
        -WindowStyle Hidden -PassThru -Wait
    $attachText = ''
    if (Test-Path -LiteralPath $attachOut) { $attachText = Get-Content -LiteralPath $attachOut -Raw }
    if ($attach.ExitCode -ne 0 -or $attachText -notmatch 'ATTACH OK') {
        Add-Failure ("attach 失败（exit=" + $attach.ExitCode + "）")
        if (Test-Path -LiteralPath $attachErr) { Write-Host (Get-Content -LiteralPath $attachErr -Raw) -ForegroundColor Yellow }
    } else {
        Write-Ok '外部进程 loadAgentPath attach 成功'
        $attachOk = $true
    }
}

# attach 后触发"hook 注册之后的类加载"
$loaded = $false
if ($attachOk) {
    Start-Sleep -Milliseconds 300
    [System.IO.File]::WriteAllText($marker, 'go')
    $deadline = (Get-Date).AddSeconds($WaitSeconds)
    while ((Get-Date) -lt $deadline) {
        if (Test-Path -LiteralPath $dummyOut) {
            $t = Get-Content -LiteralPath $dummyOut -Raw -ErrorAction SilentlyContinue
            if ($t -and $t -match 'SAMPLE_AUX=') { $loaded = $true; break }
        }
        if ($dummy.HasExited) { break }
        Start-Sleep -Milliseconds 100
    }
    Check $loaded 'hook 注册后的类加载完成（SAMPLE_AUX 已打印）'
    Check (-not $dummy.HasExited) '目标 JVM 在 attach 后仍存活（未崩溃）'
    # 等 dump 文件与日志刷盘
    Start-Sleep -Milliseconds 800
}

# ---------------------------------------------------------------------------
# 5) dump 产物断言
# ---------------------------------------------------------------------------
$sampleName = 'starsword.selftest.Sample'
$auxName = 'starsword.selftest.SampleAux'
$dummyName = 'starsword.selftest.DummyMain'
$indexPath = Join-Path $dumpDir 'dump-index.tsv'

if ($attachOk -and $loaded) {
    Check (Test-Path -LiteralPath $dumpDir) ("dump 目录已创建：" + $dumpDir)

    $classFiles = @()
    if (Test-Path -LiteralPath $dumpDir) {
        $classFiles = @(Get-ChildItem -LiteralPath $dumpDir -Filter '*.class' -File | Sort-Object Name)
    }
    Write-Info ("dump .class 文件数 = " + $classFiles.Count)
    Check ($classFiles.Count -ge 2) 'dump 目录出现 >=2 个 .class 文件'

    # 5.1 每个 .class：CAFEBABE 魔数 + sidecar 存在且 SHA 一致
    $sidecarBad = @()
    $magicBad = @()
    $hashPair = @{}
    foreach ($cf in $classFiles) {
        $sidecar = $cf.FullName + '.sha256'
        if (-not (Test-Path -LiteralPath $sidecar)) { $sidecarBad += $cf.Name; continue }
        $sidecarSha = ((Get-Content -LiteralPath $sidecar -Raw) -replace '\s', '').ToLower()
        if ($sidecarSha -notmatch '^[0-9a-f]{64}$') { $sidecarBad += ($cf.Name + "(bad-content)"); continue }
        $actualSha = Get-Sha256 $cf.FullName
        if ($sidecarSha -ne $actualSha) { $sidecarBad += ($cf.Name + "(mismatch)"); continue }
        $hashPair[$cf.Name] = $actualSha
        $bytes = [System.IO.File]::ReadAllBytes($cf.FullName)
        if ($bytes.Length -lt 4 -or $bytes[0] -ne 0xCA -or $bytes[1] -ne 0xFE -or $bytes[2] -ne 0xBA -or $bytes[3] -ne 0xBE) {
            $magicBad += $cf.Name
        }
    }
    Check ($sidecarBad.Count -eq 0) '每个 .class 都有 sidecar <.class>.sha256，且 SHA-256 == 文件字节（Get-FileHash 校验）'
    if ($sidecarBad.Count -gt 0) { Write-Host ("       问题文件：" + ($sidecarBad -join ', ')) -ForegroundColor Red }
    Check ($magicBad.Count -eq 0) '每个导出的 .class 都有 CAFEBABE 魔数（是合法类文件）'
    if ($magicBad.Count -gt 0) { Write-Host ("       魔数异常：" + ($magicBad -join ', ')) -ForegroundColor Red }

    # 5.2 期望的类都导出（Sample/SampleAux 为 load 期；DummyMain 为 attach 时 retransform）
    Check ($hashPair.ContainsKey($sampleName + '.class')) ('导出 load 期目标类：' + $sampleName + '.class')
    Check ($hashPair.ContainsKey($auxName + '.class')) ('导出 load 期目标类：' + $auxName + '.class')
    Check ($hashPair.ContainsKey($dummyName + '.class')) ('导出 retransform 目标类：' + $dummyName + '.class')

    # 5.3 load 期导出字节 == 磁盘编译产物（load 语义正确性）
    $sampleOnDisk = Join-Path $classesDir 'starsword\selftest\Sample.class'
    if ((Test-Path -LiteralPath $sampleOnDisk) -and $hashPair.ContainsKey($sampleName + '.class')) {
        $diskSha = Get-Sha256 $sampleOnDisk
        Check ($hashPair[$sampleName + '.class'] -eq $diskSha) 'load 期导出的 Sample.class 字节 == 磁盘编译产物（SHA 相同）'
    } else {
        Add-Failure "缺少磁盘 Sample.class 或 dump 产物，无法校验 load 期字节一致性：$sampleOnDisk"
    }

    # 5.4 dump-index.tsv：5 列 TAB + 与 sidecar/文件长度一致 + load/retransform 两种 mode
    if (-not (Test-Path -LiteralPath $indexPath)) {
        Add-Failure ("dump-index.tsv 不存在：" + $indexPath)
    } else {
        $indexLines = @(Get-Content -LiteralPath $indexPath | Where-Object { $_ -and $_.Trim() -ne '' })
        Write-Info ("dump-index.tsv 行数 = " + $indexLines.Count)
        Check ($indexLines.Count -ge 2) 'dump-index.tsv 至少有 2 行元数据'

        $badIndex = @()
        $modes = @{}
        $isaBad = 0
        foreach ($ln in $indexLines) {
            $f = $ln -split "`t"
            if ($f.Count -ne 5) { $badIndex += ("cols=" + $f.Count + ":" + $ln); continue }
            if ($f[0] -notmatch '^[0-9a-f]{64}$') { $badIndex += ("sha:" + $ln); continue }
            if ($f[1] -notin @('load', 'retransform')) { $badIndex += ("mode:" + $ln); continue }
            if ($f[2] -notmatch '^[A-Za-z0-9._$-]+$') { $badIndex += ("name:" + $ln); continue }
            if ($f[3] -notmatch '^[0-9]+$') { $badIndex += ("len:" + $ln); continue }
            if ($f[4] -notmatch '^isa=(load|retransform)$') { $badIndex += ("isa:" + $ln); continue }
            if ($f[4] -ne ('isa=' + $f[1])) { $isaBad++ }
            $classPath = Join-Path $dumpDir ($f[2] + '.class')
            if (-not (Test-Path -LiteralPath $classPath)) { $badIndex += ("missingFile:" + $f[2]); continue }
            if ((Get-Item -LiteralPath $classPath).Length -ne [int64]$f[3]) { $badIndex += ("lenMismatch:" + $f[2]); continue }
            $sideSha = ((Get-Content -LiteralPath ($classPath + '.sha256') -Raw) -replace '\s', '').ToLower()
            if ($sideSha -ne $f[0]) { $badIndex += ("shaMismatchSidecar:" + $f[2]); continue }
            $modes[$f[1]] = 1
        }
        Check ($badIndex.Count -eq 0) 'dump-index.tsv 每行都是 sha256<TAB>mode<TAB>internalName<TAB>length<TAB>isa=... 且与文件一致'
        if ($badIndex.Count -gt 0) { Write-Host ("       问题行：" + ($badIndex -join ' | ')) -ForegroundColor Red }
        Check ($isaBad -eq 0) 'dump-index.tsv 的 isa= 列与 mode= 列一致'
        Check ($modes.ContainsKey('load')) 'dump-index.tsv 含 mode=load 行（加载期字节）'
        Check ($modes.ContainsKey('retransform')) 'dump-index.tsv 含 mode=retransform 行（JVM 重构字节）'
        $indexNames = @($indexLines | ForEach-Object { ($_ -split "`t")[2] })
        Check ($indexNames -contains $sampleName -and $indexNames -contains $auxName) 'dump-index.tsv 记录了 Sample / SampleAux 的 load 期导出'
    }

    # 5.5 只导出命中前缀的类（security：dumpclasses 之外不落盘）
    $unexpected = @($classFiles | Where-Object { $_.BaseName -notmatch '^starsword\.selftest\.' })
    Check ($unexpected.Count -eq 0) 'dump 目录只有命中 dumpclasses 前缀的类（未越权导出）'
    if ($unexpected.Count -gt 0) { Write-Host ("       越权文件：" + (($unexpected | ForEach-Object { $_.Name }) -join ', ')) -ForegroundColor Red }

    # 5.6 语义记录：retransform 字节通常与磁盘不同（实测结论，仅记录不强制）
    $dummyOnDisk = Join-Path $classesDir 'starsword\selftest\DummyMain.class'
    if ((Test-Path -LiteralPath $dummyOnDisk) -and $hashPair.ContainsKey($dummyName + '.class')) {
        $diskDummySha = Get-Sha256 $dummyOnDisk
        $dumpDummySha = $hashPair[$dummyName + '.class']
        Write-Info ("DummyMain 磁盘 SHA = " + $diskDummySha.Substring(0, 12) + " ...")
        Write-Info ("DummyMain retransform dump SHA = " + $dumpDummySha.Substring(0, 12) + " ...")
        if ($diskDummySha -ne $dumpDummySha) {
            Write-Info '记录：retransform 回调字节 != 磁盘 class 字节（正是需要导出的运行期真实字节）'
        } else {
            Write-Info '记录：本次 retransform 字节与磁盘 class 字节相同（版本/VM 行为相关，不作为失败条件）'
        }
    }

    # 5.7 agent 日志：dump.config ok=1 + >=2 条 dump.file
    if (-not (Test-Path -LiteralPath $agentLog)) {
        Add-Failure ("agent 日志不存在：" + $agentLog)
    } else {
        $lines = @(Get-Content -LiteralPath $agentLog)
        Write-Info ("agent 日志行数 = " + $lines.Count)
        $configIdx = -1
        for ($i = 0; $i -lt $lines.Count; $i++) {
            if ($lines[$i] -match 'event=dump\.config .*ok=1') { $configIdx = $i; break }
        }
        Check ($configIdx -ge 0) 'agent 日志有 dump.config ok=1（导出已启用）'
        if ($configIdx -ge 0) { [void]$script:KeyLines.Add($lines[$configIdx]) }
        $dumpFileLines = @($lines | Where-Object { $_ -match 'event=dump\.file ' })
        Write-Info ("dump.file 日志条数 = " + $dumpFileLines.Count)
        Check ($dumpFileLines.Count -ge 2) 'agent 日志有 >=2 条 dump.file'
        $fileOk = 0
        foreach ($ln in $dumpFileLines) {
            if ($ln -match 'name=starsword\.selftest\.' -and $ln -match 'sha12=[0-9a-f]{12}' `
                -and $ln -match 'mode=(load|retransform)' -and $ln -match 'len=[0-9]+' -and $ln -match 'overwrite=[01]') { $fileOk++ }
            if ($script:KeyLines.Count -lt 40) { [void]$script:KeyLines.Add($ln) }
        }
        Check ($fileOk -eq $dumpFileLines.Count) '每条 dump.file 带 name/sha12/mode/len/overwrite 字段'
        Check (@($lines | Where-Object { $_ -match 'event=dump\.fail ' }).Count -eq 0) '没有 dump.fail（写文件全部成功）'
        Check (@($lines | Where-Object { $_ -match 'event=dump\.limit ' }).Count -eq 0) '没有 dump.limit（50 个文件上限未触发）'
    }
}

# ---------------------------------------------------------------------------
# 6) 汇总
# ---------------------------------------------------------------------------
if ($dummy -and -not $dummy.HasExited) {
    try { Stop-Process -Id $dummy.Id -Force -ErrorAction SilentlyContinue } catch { }
}

Write-Host ''
Write-Host '=== dump 实测关键日志行 ===' -ForegroundColor Cyan
foreach ($ln in $script:KeyLines) { Write-Host $ln }
Write-Host ''
Write-Info ("work = " + $work)
if (Test-Path -LiteralPath $dumpDir) {
    Write-Info ("dump 目录（示例产物）：" + $dumpDir)
    Get-ChildItem -LiteralPath $dumpDir | Sort-Object Name | ForEach-Object {
        Write-Info ("  " + $_.Name + "  " + $_.Length + " bytes")
    }
}
if (-not $Keep -and $script:Failures.Count -eq 0) {
    Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
}

if ($script:Failures.Count -eq 0) {
    Write-Host ("DUMP 端到端通过：" + $script:CheckCount + " 项检查，0 项失败") -ForegroundColor Green
    Write-Host 'SS_JYMTI DUMP SELFTEST OK'
    exit 0
} else {
    Write-Host ("DUMP 端到端失败：" + $script:CheckCount + " 项检查，" + $script:Failures.Count + " 项失败") -ForegroundColor Red
    foreach ($f in $script:Failures) { Write-Host ("  - " + $f) -ForegroundColor Red }
    Write-Host ("临时目录（保留用于排查）：" + $work)
    Write-Host 'SS_JYMTI DUMP SELFTEST FAIL'
    exit 1
}
