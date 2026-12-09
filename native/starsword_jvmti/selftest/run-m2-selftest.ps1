<#
.SYNOPSIS
  starsword_jvmti M2 通用端到端自测（纯 JDK 目标 JVM + 外部进程 attach + 通用 patchDir）。

.DESCRIPTION
  用 `native/selftest/` 的**通用合成夹具**（无任何真实模组名/方法名）验证 M2：
    1) load 路径：目标 JVM 先等 attach，attach 后才加载 starsword.selftest.Guard ->
       ClassFileLoadHook 收到原始字节，SHA-256 命中 patchDir manifest -> 替换 -> 行为翻转；
    2) retransform 路径：目标 JVM 在 attach 前已加载 Guard，attach 时用 retransform=... 重转换 ->
       验证 hook 收到重转换字节、按指纹校验；JVMTI 对 retransform 传的是"当前类定义的重构字节"，
       通常不等于磁盘原始字节，因此正确行为是安全拒绝（refuse=1）且行为不变；
    3) 拒绝用例：复制 patchDir 并篡改 manifest 的 origClassSha256（只改前 12 位内的一个字符）->
       日志出现 patch.reject ... refuse=1，且目标 JVM 行为保持未补丁值（不替换）。

  期望行为（来自夹具 build/before.txt / after.txt，不硬编码字节指纹）：
    BEFORE: GUARD allow=false limit=1 untouched=5
    AFTER:  GUARD allow=true limit=42 untouched=5

  夹具由 `native/selftest/make-fixture.ps1` 生成（缺失时本脚本会自动调用一次）。
  本脚本只读夹具、不修改其源码；临时产物写到 %TEMP%\starsword_jvmti_m2。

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
  powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-m2-selftest.ps1 -Keep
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

function Write-Info([string]$msg) { Write-Host ("[m2] " + $msg) }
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
function Find-All([string[]]$lines, [string]$pattern) {
    $r = @()
    for ($i = 0; $i -lt $lines.Count; $i++) {
        if ($lines[$i] -match $pattern) { $r += $i }
    }
    return $r
}
function Assert-Line([string[]]$lines, [string]$pattern, [string]$label) {
    $idx = Find-Line $lines $pattern
    if ($idx -lt 0) {
        Add-Failure ($label + "（日志缺少匹配：" + $pattern + "）")
        return -1
    }
    Write-Ok $label
    [void]$script:KeyLines.Add($lines[$idx])
    return $idx
}

$selftestDir = $PSScriptRoot
$agentRoot = Split-Path -Parent $selftestDir
$repoRoot = Split-Path -Parent (Split-Path -Parent $agentRoot)
$fixtureDir = Join-Path $repoRoot 'native\selftest'
$fixtureBuild = Join-Path $fixtureDir 'build'
$fixturePatchDir = Join-Path $fixtureBuild 'patchdir'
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
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI M2 SELFTEST FAIL' -ForegroundColor Red; exit 1 }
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
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI M2 SELFTEST FAIL' -ForegroundColor Red; exit 1 }
$DllPath = (Resolve-Path -LiteralPath $DllPath).Path
$dllSha = (Get-FileHash -LiteralPath $DllPath -Algorithm SHA256).Hash.ToLower()
Write-Info ("DLL = " + $DllPath + "  size=" + (Get-Item -LiteralPath $DllPath).Length + "  sha256=" + $dllSha)

# ---------------------------------------------------------------------------
# 3) 夹具（native/selftest，只读使用；缺失时调用其生成脚本）
# ---------------------------------------------------------------------------
$makeFixture = Join-Path $fixtureDir 'make-fixture.ps1'
$manifestPath = Join-Path $fixturePatchDir 'manifest.tsv'
if (-not (Test-Path -LiteralPath $manifestPath)) {
    if (-not (Test-Path -LiteralPath $makeFixture)) {
        Add-Failure "缺少 M2 夹具生成脚本：$makeFixture"
    } else {
        Write-Info "夹具缺失，调用 make-fixture.ps1 生成 ..."
        $psExe2 = (Get-Command powershell.exe -ErrorAction SilentlyContinue).Source
        if (-not $psExe2) { $psExe2 = Join-Path $env:SystemRoot 'System32\WindowsPowerShell\v1.0\powershell.exe' }
        & $psExe2 -NoProfile -ExecutionPolicy Bypass -File $makeFixture 2>&1 |
            ForEach-Object { Write-Host ("    " + $_) }
        if ($LASTEXITCODE -ne 0) { Add-Failure "make-fixture.ps1 失败（exit=$LASTEXITCODE）" }
    }
}
foreach ($p in @($manifestPath, (Join-Path $fixtureBuild 'inputs.jar'),
                 (Join-Path $fixtureBuild 'before.txt'), (Join-Path $fixtureBuild 'after.txt'))) {
    if (-not (Test-Path -LiteralPath $p)) { Add-Failure "夹具产物缺失：$p" }
}
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI M2 SELFTEST FAIL' -ForegroundColor Red; exit 1 }

$before = ((Get-Content -LiteralPath (Join-Path $fixtureBuild 'before.txt') -Raw)).Trim()
$after = ((Get-Content -LiteralPath (Join-Path $fixtureBuild 'after.txt') -Raw)).Trim()
Write-Info ("夹具 BEFORE = " + $before)
Write-Info ("夹具 AFTER  = " + $after)
Check ($before -match 'allow=false' -and $after -match 'allow=true') '夹具 before/after 行为翻转期望符合（false -> true）'

# manifest.tsv：无表头，4 列 TAB
$manifestLines = @(Get-Content -LiteralPath $manifestPath | Where-Object { $_ -and -not $_.StartsWith('#') })
Check ($manifestLines.Count -ge 1) ("manifest.tsv 有 " + $manifestLines.Count + " 个条目")
$mFields = $manifestLines[0] -split "`t"
Check ($mFields.Count -eq 4) 'manifest 首行列数 = 4（internalName/origSha/patchedSha/methodCount）'
$guardName = $mFields[0]
$origSha = $mFields[1]
$patchedSha = $mFields[2]
$methodCount = $mFields[3]
$orig12 = $origSha.Substring(0, 12)
Check ($guardName -eq 'starsword.selftest.Guard') 'manifest 目标是合成类 starsword.selftest.Guard'
Check ($origSha -match '^[0-9a-f]{64}$' -and $patchedSha -match '^[0-9a-f]{64}$') 'manifest 的 SHA-256 列为 64 位小写 hex'

# ---------------------------------------------------------------------------
# 4) 工作目录 + 编译（纯 JDK）
# ---------------------------------------------------------------------------
$work = Join-Path $env:TEMP 'starsword_jvmti_m2'
if ($work -notmatch '^[\x20-\x7E]+$') { $work = 'C:\starsword_jvmti_m2' }
if (Test-Path -LiteralPath $work) { Remove-Item -LiteralPath $work -Recurse -Force }
$classesDir = Join-Path $work 'classes'
New-Item -ItemType Directory -Force -Path $classesDir, (Join-Path $work 'logs') | Out-Null
Write-Info ("work = " + $work)

$srcs = @(Get-ChildItem -LiteralPath (Join-Path $selftestDir 'src') -Recurse -Filter '*.java' -File |
    ForEach-Object { $_.FullName })
& $javac -encoding UTF-8 -d $classesDir @srcs
if ($LASTEXITCODE -ne 0) { Add-Failure "javac 编译失败（exit=$LASTEXITCODE）" }
if ($script:Failures.Count -gt 0) { Write-Host 'SS_JYMTI M2 SELFTEST FAIL' -ForegroundColor Red; exit 1 }

# ---------------------------------------------------------------------------
# 5) 通用单次用例执行器
# ---------------------------------------------------------------------------
function Invoke-M2Case {
    param(
        [string]$CaseName,
        [string]$Mode,
        [string]$PatchDir,
        [string]$ExtraOptions,
        [string]$ExpectedResultLine,
        [switch]$ExpectReject
    )

    $caseDir = Join-Path $work ("case-" + $CaseName)
    New-Item -ItemType Directory -Force -Path $caseDir | Out-Null
    $log = Join-Path $caseDir 'agent.log'
    $outLog = Join-Path $caseDir 'target.out.log'
    $errLog = Join-Path $caseDir 'target.err.log'
    $marker = Join-Path $caseDir 'go.load'
    $options = "log=$log,sampleprefixes=starsword.selftest.,maxPerClass=5,maxTotal=1000,patchdir=$PatchDir$ExtraOptions"

    $target = $null
    try {
        Write-Info ("[" + $CaseName + "] 启动目标 JVM mode=" + $Mode)
        $target = Start-Process -FilePath $java `
            -ArgumentList @('-cp', "$classesDir;$fixtureBuild\inputs.jar",
                            'starsword.selftest.M2TargetMain', $marker, '60', $Mode) `
            -RedirectStandardOutput $outLog -RedirectStandardError $errLog `
            -WindowStyle Hidden -PassThru

        # 等 READY
        $deadline = (Get-Date).AddSeconds($WaitSeconds)
        $ready = $false
        while ((Get-Date) -lt $deadline) {
            if ($target.HasExited) { break }
            if (Test-Path -LiteralPath $outLog) {
                $t = Get-Content -LiteralPath $outLog -Raw -ErrorAction SilentlyContinue
                if ($t -and $t -match 'READY') { $ready = $true; break }
            }
            Start-Sleep -Milliseconds 100
        }
        if (-not $ready) { Add-Failure ("[" + $CaseName + "] 目标 JVM 未 READY"); return }

        # 外部进程 attach（loadAgentPath）
        $attachOut = Join-Path $caseDir 'attach.out.log'
        $attachErr = Join-Path $caseDir 'attach.err.log'
        $attach = Start-Process -FilePath $java `
            -ArgumentList @('-cp', $classesDir, 'starsword.selftest.AttachMain',
                            "$($target.Id)", $DllPath, $options) `
            -RedirectStandardOutput $attachOut -RedirectStandardError $attachErr `
            -WindowStyle Hidden -PassThru -Wait
        $attachText = ''
        if (Test-Path -LiteralPath $attachOut) { $attachText = Get-Content -LiteralPath $attachOut -Raw }
        if ($attach.ExitCode -ne 0 -or $attachText -notmatch 'ATTACH OK') {
            Add-Failure ("[" + $CaseName + "] attach 失败（exit=" + $attach.ExitCode + "）")
            if (Test-Path -LiteralPath $attachErr) { Write-Host (Get-Content -LiteralPath $attachErr -Raw) -ForegroundColor Yellow }
            return
        }
        Write-Ok ("[" + $CaseName + "] 外部进程 loadAgentPath attach 成功")

        # 让目标 JVM 在 attach 之后加载/调用目标类
        [System.IO.File]::WriteAllText($marker, 'go')
        Start-Sleep -Milliseconds 200
        $deadline = (Get-Date).AddSeconds($WaitSeconds)
        $finished = $false
        while ((Get-Date) -lt $deadline) {
            if ($target.HasExited) { break }
            if (Test-Path -LiteralPath $outLog) {
                $t = Get-Content -LiteralPath $outLog -Raw -ErrorAction SilentlyContinue
                if ($t -and $t -match 'RESULT GUARD') { $finished = $true; break }
            }
            Start-Sleep -Milliseconds 100
        }
        $targetText = ''
        if (Test-Path -LiteralPath $outLog) { $targetText = Get-Content -LiteralPath $outLog -Raw }
        Check (-not $target.HasExited) ("[" + $CaseName + "] 目标 JVM attach 后仍存活（未崩溃）")
        Check $finished ("[" + $CaseName + "] 目标 JVM 打印 RESULT GUARD 行")

        $resultLine = @($targetText -split "`r?`n" | Where-Object { $_ -like 'RESULT GUARD*' } | Select-Object -Last 1)
        $actualResult = ''
        if ($resultLine.Count -gt 0) { $actualResult = $resultLine[0] }
        Write-Info ("[" + $CaseName + "] 目标 JVM 输出：" + $actualResult)
        Check ($actualResult -eq $ExpectedResultLine) ("[" + $CaseName + "] 行为符合期望：" + $ExpectedResultLine)

        if ($Mode -eq 'preload') {
            $preloadLine = @($targetText -split "`r?`n" | Where-Object { $_ -like 'PRELOAD GUARD*' } | Select-Object -Last 1)
            $pl = ''
            if ($preloadLine.Count -gt 0) { $pl = $preloadLine[0] }
            Check ($pl -eq ('PRELOAD ' + $before)) ("[" + $CaseName + "] attach 前（retransform 之前）行为为未补丁值")
        }

        # ---- agent 日志断言 ----
        if (-not (Test-Path -LiteralPath $log)) {
            Add-Failure ("[" + $CaseName + "] agent 日志不存在：$log")
            return
        }
        $lines = @(Get-Content -LiteralPath $log)
        [void](Assert-Line $lines 'event=caps\.result' ("[" + $CaseName + "] caps.result"))
        [void](Assert-Line $lines 'event=agent\.ready' ("[" + $CaseName + "] agent.ready"))
        $expectedPresent = if ($Mode -eq 'preload') { '1' } else { '0' }
        [void](Assert-Line $lines ('event=classes\.spec .*name=' + [regex]::Escape($guardName) + ' present=' + $expectedPresent) ("[" + $CaseName + "] classes.spec 显示目标 spec 加载状态（attach 时 present=" + $expectedPresent + "）"))
        [void](Assert-Line $lines ('event=patch\.load .*name=' + [regex]::Escape($guardName)) ("[" + $CaseName + "] patch.load 加载补丁条目"))

        if ($Mode -eq 'preload') {
            [void](Assert-Line $lines ('event=retransform\.begin .*name=' + [regex]::Escape($guardName)) ("[" + $CaseName + "] retransform.begin（retransform 路径）"))
            [void](Assert-Line $lines ('event=retransform\.done .*name=' + [regex]::Escape($guardName) + ' ok=1') ("[" + $CaseName + "] retransform.done ok=1"))
        }

        if ($ExpectReject) {
            $rej = Assert-Line $lines ('event=patch\.reject .*name=' + [regex]::Escape($guardName) + ' .*refuse=1') ("[" + $CaseName + "] patch.reject 拒绝替换")
            $applyLines = @(Find-All $lines ('event=patch\.apply .*name=' + [regex]::Escape($guardName)))
            Check ($applyLines.Count -eq 0) ("[" + $CaseName + "] 拒绝用例没有 patch.apply（未替换）")
            if ($Mode -eq 'preload') {
                $rejLine = ''
                if ($rej -ge 0) { $rejLine = $lines[$rej] }
                Check ($rejLine -match ('actualSha12=(?!' + [regex]::Escape($orig12) + ')')) ("[" + $CaseName + "] retransform 收到的是重构字节（actualSha12 != 磁盘原始 " + $orig12 + "）")
                [void](Assert-Line $lines ('event=hook\.callback .*mode=retransform .*name=' + [regex]::Escape($guardName)) ("[" + $CaseName + "] hook 观测到 retransform 回调（mode=retransform）"))
            }
        } else {
            $modeExpect = if ($Mode -eq 'preload') { 'retransform' } else { 'load' }
            [void](Assert-Line $lines ('event=patch\.apply .*mode=' + $modeExpect + ' name=' + [regex]::Escape($guardName) + ' origSha12=' + [regex]::Escape($orig12)) ("[" + $CaseName + "] patch.apply（mode=" + $modeExpect + "，origSha12 匹配）"))
        }

        # 每个用例的关键行都收集起来
        foreach ($ln in $lines) {
            if ($ln -match 'event=(caps\.result|agent\.ready|classes\.spec|patch\.load|patch\.apply|patch\.reject|retransform\.begin|retransform\.done)') {
                [void]$script:KeyLines.Add(("[" + $CaseName + "] " + $ln))
            }
        }
    } finally {
        if ($target -and -not $target.HasExited) {
            try { Stop-Process -Id $target.Id -Force -ErrorAction SilentlyContinue } catch { }
        }
    }
}

# ---------------------------------------------------------------------------
# 6) 用例 1：load 路径（首次加载时替换）
# ---------------------------------------------------------------------------
Invoke-M2Case -CaseName 'load-path' -Mode 'load' -PatchDir $fixturePatchDir -ExtraOptions '' `
    -ExpectedResultLine ('RESULT ' + $after)

# ---------------------------------------------------------------------------
# 7) 用例 2：retransform 路径（类已加载；attach 时用 retransform= 触发重转换）
#
# 注意（实测）：JVMTI 在 retransform 时把"当前类定义的重构字节"交给 ClassFileLoadHook，
# 它通常不等于磁盘原始 class 文件的 SHA-256；因此 patchDir 的"原字节指纹"不会命中，
# 正确行为是**拒绝替换**（patch.reject + 行为不变）。本用例验证：
#   - retransform 路径确实触发 hook（retransform.begin/done ok=1 + hook.callback mode=retransform）；
#   - 指纹不符时安全拒绝（patch.reject ... refuse=1），不会误把错误版本字节打进去。
# ---------------------------------------------------------------------------
Invoke-M2Case -CaseName 'retransform-path' -Mode 'preload' -PatchDir $fixturePatchDir `
    -ExtraOptions ',retransform=starsword.selftest.Guard' `
    -ExpectedResultLine ('RESULT ' + $before) -ExpectReject

# ---------------------------------------------------------------------------
# 8) 用例 3：拒绝（篡改 manifest 的 origClassSha256 前 12 位内一个字符）
# ---------------------------------------------------------------------------
$wrongPatchDir = Join-Path $work 'patchdir-wrong'
New-Item -ItemType Directory -Force -Path $wrongPatchDir, (Join-Path $wrongPatchDir 'classes') | Out-Null
Copy-Item -Path (Join-Path $fixturePatchDir 'classes\*') -Destination (Join-Path $wrongPatchDir 'classes') -Force
if (Test-Path -LiteralPath (Join-Path $fixturePatchDir 'fingerprints.json')) {
    Copy-Item -LiteralPath (Join-Path $fixturePatchDir 'fingerprints.json') -Destination $wrongPatchDir -Force
}
$mutIndex = 5
$mutChar = $origSha.Substring($mutIndex, 1)
$newChar = if ($mutChar -eq 'a') { 'b' } else { 'a' }
$wrongOrig = $origSha.Substring(0, $mutIndex) + $newChar + $origSha.Substring($mutIndex + 1)
$wrong12 = $wrongOrig.Substring(0, 12)
Check ($wrongOrig -ne $origSha -and $wrongOrig -match '^[0-9a-f]{64}$') '拒绝用例：已构造合法但错误的 origClassSha256'
$wrongManifest = $guardName + "`t" + $wrongOrig + "`t" + $patchedSha + "`t" + $methodCount + "`r`n"
[System.IO.File]::WriteAllText((Join-Path $wrongPatchDir 'manifest.tsv'), $wrongManifest, (New-Object System.Text.UTF8Encoding($false)))
Write-Info ("拒绝用例 patchdir = " + $wrongPatchDir + "  （错误 origSha12=" + $wrong12 + "，正确 origSha12=" + $orig12 + "）")
Invoke-M2Case -CaseName 'reject-wrong-sha' -Mode 'load' -PatchDir $wrongPatchDir -ExtraOptions '' `
    -ExpectedResultLine ('RESULT ' + $before) -ExpectReject

# ---------------------------------------------------------------------------
# 9) 汇总
# ---------------------------------------------------------------------------
Write-Host ''
Write-Host '=== M2 实测关键日志行 ===' -ForegroundColor Cyan
foreach ($ln in $script:KeyLines) { Write-Host $ln }
Write-Host ''
Write-Info ("work = " + $work)
if (-not $Keep -and $script:Failures.Count -eq 0) {
    Remove-Item -LiteralPath $work -Recurse -Force -ErrorAction SilentlyContinue
}

if ($script:Failures.Count -eq 0) {
    Write-Host ("M2 端到端通过：" + $script:CheckCount + " 项检查，0 项失败") -ForegroundColor Green
    Write-Host 'SS_JYMTI M2 SELFTEST OK'
    exit 0
} else {
    Write-Host ("M2 端到端失败：" + $script:CheckCount + " 项检查，" + $script:Failures.Count + " 项失败") -ForegroundColor Red
    foreach ($f in $script:Failures) { Write-Host ("  - " + $f) -ForegroundColor Red }
    Write-Host ("临时目录（保留用于排查）：" + $work)
    Write-Host 'SS_JYMTI M2 SELFTEST FAIL'
    exit 1
}
