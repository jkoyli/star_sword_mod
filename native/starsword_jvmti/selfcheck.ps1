# ---------------------------------------------------------------------------
# selfcheck.ps1 — starsword_jvmti 静态自检（不需要 C 编译器）
#
# 本机（Windows）已有原生工具链（CMake + Ninja + GCC），真实构建与 M0 联调分别在
# 工具链脚本 / selftest/run-m0-selftest.ps1 中完成；本脚本仍坚持"不依赖编译器"，
# 用于快速检查源码/构建脚本/文档是否满足交付契约，以及 C 代码的"关键结构"是否正确。
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File selfcheck.ps1
#   pwsh -File selfcheck.ps1
#
# 通过：最后一行输出 SS_JYMTI SELFCHECK OK，退出码 0
# 失败：输出失败清单与 SS_JYMTI SELFCHECK FAIL，退出码 1
# ---------------------------------------------------------------------------
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'

$script:Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$script:Checks = 0
$script:Failures = New-Object System.Collections.ArrayList

function Write-Ok([string]$msg) {
    $script:Checks++
    Write-Host ("[ ok ] {0}" -f $msg)
}

function Write-Fail([string]$msg) {
    $script:Checks++
    [void]$script:Failures.Add($msg)
    Write-Host ("[FAIL] {0}" -f $msg) -ForegroundColor Red
}

function Check([bool]$condition, [string]$msg) {
    if ($condition) { Write-Ok $msg } else { Write-Fail $msg }
}

function Read-Text([string]$relPath) {
    $full = Join-Path $script:Root $relPath
    if (-not (Test-Path -LiteralPath $full)) { return $null }
    return [System.IO.File]::ReadAllText($full, [System.Text.Encoding]::UTF8)
}

function Read-TextStrict([string]$relPath) {
    # 严格 UTF-8 检查：非法字节会被替换成 U+FFFD，这里把它当作编码错误
    $text = Read-Text $relPath
    if ($null -eq $text) { return $null }
    if ($text.Contains([string][char]0xFFFD)) {
        Write-Fail ("UTF-8 解码失败（含非法字节）：{0}" -f $relPath)
        return $null
    }
    return $text
}

Write-Host '=== SS_JYMTI 静态自检（无编译器） ==='
Write-Host ("目录：{0}" -f $script:Root)
Write-Host ("PowerShell：{0}" -f $PSVersionTable.PSVersion.ToString())
Write-Host ''

# ===========================================================================
# 1. 必需文件清单
# ===========================================================================
$requiredFiles = @(
    'CMakeLists.txt',
    'README.md',
    'PROTOCOL.md',
    'build-win.ps1',
    'build-linux.sh',
    'selfcheck.ps1',
    'src/ss_types.h',
    'src/ss_util.h',   'src/ss_util.c',
    'src/ss_sha256.h', 'src/ss_sha256.c',
    'src/ss_log.h',    'src/ss_log.c',
    'src/ss_options.h','src/ss_options.c',
    'src/ss_patch.h',  'src/ss_patch.c',
    'src/ss_dump.h',   'src/ss_dump.c',
    'src/ss_check.h',  'src/ss_check.c',
    'src/ss_hook.h',   'src/ss_hook.c',
    'src/ss_jniops.h', 'src/ss_jniops.c',
    'src/ss_watchdog.h','src/ss_watchdog.c',
    'src/ss_baseline.h','src/ss_baseline.c',
    'src/ss_verify.h',  'src/ss_verify.c',
    'src/ss_invariant.h','src/ss_invariant.c',
    'src/ss_agent.c',
    'selftest/README.md',
    'selftest/run-m0-selftest.ps1',
    'selftest/run-dump-selftest.ps1',
    'selftest/run-check-selftest.ps1',
    'selftest/run-jniops-selftest.ps1',
    'selftest/run-watchdog-selftest.ps1',
    'selftest/run-verify-selftest.ps1',
    'selftest/run-invariant-selftest.ps1',
    'selftest/src/starsword/selftest/DummyMain.java',
    'selftest/src/starsword/selftest/Sample.java',
    'selftest/src/starsword/selftest/SampleAux.java',
    'selftest/src/starsword/selftest/AttachMain.java',
    'selftest/src/starsword/selftest/M2TargetMain.java',
    'selftest/src/starsword/selftest/M4TargetMain.java',
    'selftest/src/starsword/selftest/M4Box.java',
    'selftest/src/starsword/selftest/TamperAgent.java',
    'selftest/src/starsword/selftest/TamperAttachMain.java',
    'selftest/src/starsword/selftest/WatchdogTargetMain.java',
    'selftest/src/starsword/selftest/inv/A.java',
    'selftest/src/starsword/selftest/inv/B.java',
    'selftest/src/starsword/selftest/inv/Holder.java',
    'selftest/src/starsword/selftest/inv/InvariantTargetMain.java',
    'selftest/run-m2-selftest.ps1'
)
$missing = @()
foreach ($f in $requiredFiles) {
    if (-not (Test-Path -LiteralPath (Join-Path $script:Root $f))) { $missing += $f }
}
Check ($missing.Count -eq 0) ("必需文件齐全（{0} 个）" -f $requiredFiles.Count)
if ($missing.Count -gt 0) {
    Write-Host ("       缺少：{0}" -f ($missing -join ', ')) -ForegroundColor Red
}

# ===========================================================================
# 2. 读取所有文本文件（同时验证 UTF-8）
# ===========================================================================
$cFiles = @(Get-ChildItem -LiteralPath (Join-Path $script:Root 'src') -Filter '*.c' -File | Sort-Object Name)
$hFiles = @(Get-ChildItem -LiteralPath (Join-Path $script:Root 'src') -Filter '*.h' -File | Sort-Object Name)
Check ($cFiles.Count -ge 5) ("C 源文件数量 >= 5（实际 {0}）" -f $cFiles.Count)
Check ($hFiles.Count -ge 5) ("C 头文件数量 >= 5（实际 {0}）" -f $hFiles.Count)

$cText = @{}
$hText = @{}
$utf8Bad = 0
foreach ($f in ($cFiles + $hFiles)) {
    $rel = 'src/' + $f.Name
    $txt = Read-TextStrict $rel
    if ($null -eq $txt) { $utf8Bad++ }
    elseif ($f.Extension -eq '.c') { $cText[$f.Name] = $txt }
    else { $hText[$f.Name] = $txt }
}
Check ($utf8Bad -eq 0) 'C 源码均为合法 UTF-8（中文注释可被 MSVC /utf-8 / gcc 正确解析）'

$textFiles = @('CMakeLists.txt', 'README.md', 'PROTOCOL.md', 'build-win.ps1', 'build-linux.sh',
    'selfcheck.ps1', 'selftest/README.md', 'selftest/run-m0-selftest.ps1',
    'selftest/run-m2-selftest.ps1', 'selftest/run-dump-selftest.ps1',
    'selftest/run-check-selftest.ps1', 'selftest/run-jniops-selftest.ps1',
    'selftest/run-watchdog-selftest.ps1', 'selftest/run-verify-selftest.ps1',
    'selftest/run-invariant-selftest.ps1')
foreach ($rel in $textFiles) {
    $null = Read-TextStrict $rel
}

$cAll = ''
foreach ($name in ($cText.Keys | Sort-Object)) { $cAll += "`n/* ==== $name ==== */`n" + $cText[$name] }
$hAll = ''
foreach ($name in ($hText.Keys | Sort-Object)) { $hAll += "`n/* ==== $name ==== */`n" + $hText[$name] }

# ===========================================================================
# 3. 每个 .c 至少 include 一个项目头；头文件有 include guard
# ===========================================================================
$noInclude = @()
foreach ($f in $cFiles) {
    if ($cText[$f.Name] -notmatch '#include\s+"ss_') { $noInclude += $f.Name }
}
Check ($noInclude.Count -eq 0) '每个 .c 都 include 了项目头文件（ss_*.h）'
if ($noInclude.Count -gt 0) { Write-Host ("       {0}" -f ($noInclude -join ', ')) -ForegroundColor Red }

$guardBad = @()
foreach ($f in $hFiles) {
    $t = $hText[$f.Name]
    if (-not ($t -match '#ifndef\s+SS_[A-Z0-9_]+' -and $t -match '#define\s+SS_[A-Z0-9_]+')) { $guardBad += $f.Name }
}
Check ($guardBad.Count -eq 0) '所有头文件都有 #ifndef/#define 包含守卫'
if ($guardBad.Count -gt 0) { Write-Host ("       {0}" -f ($guardBad -join ', ')) -ForegroundColor Red }

# ===========================================================================
# 4. 入口符号 / JVMTI 环境
# ===========================================================================
Check (($cAll + $hAll) -match '#include\s*<jvmti\.h>') '包含 jvmti.h'
Check ($cAll -match 'JNIEXPORT\s+jint\s+JNICALL\s+Agent_OnLoad\s*\(') '导出 Agent_OnLoad'
Check ($cAll -match 'JNIEXPORT\s+jint\s+JNICALL\s+Agent_OnAttach\s*\(') '导出 Agent_OnAttach'
Check ($cAll -match 'JNIEXPORT\s+jint\s+JNICALL\s+JNI_OnLoad\s*\(') '导出 JNI_OnLoad（可选但建议）'
Check ($cAll -match 'JNIEXPORT\s+void\s+JNICALL\s+Agent_OnUnload\s*\(') '导出 Agent_OnUnload（收尾）'
Check ($cAll -match 'GetEnv\s*\(\s*vm\s*,\s*\(void\s*\*\*\)\s*&g_ss\.jvmti\s*,\s*JVMTI_VERSION_1_2\s*\)') 'GetEnv(JVMTI_VERSION_1_2)'
Check ($cAll -match 'SS_RC_GETENV') 'GetEnv 失败有独立返回码（attach 侧可见）'

# ===========================================================================
# 5. 能力位（逐位探测 + 申请）
# ===========================================================================
Check ($cAll -match 'GetPotentialCapabilities') 'GetPotentialCapabilities 先探测'
Check ($cAll -match 'AddCapabilities') 'AddCapabilities 逐位申请'
$requiredCaps = @(
    'can_generate_all_class_hook_events',
    'can_retransform_classes',
    'can_redefine_classes',
    'can_get_bytecodes',
    'can_tag_objects',
    'can_force_early_return',
    'can_get_constant_pool'
)
$capsMissing = @()
foreach ($cap in $requiredCaps) {
    if ($cAll -notmatch [regex]::Escape($cap)) { $capsMissing += $cap }
}
Check ($capsMissing.Count -eq 0) '能力位：all_class_hook / retransform / redefine / get_bytecodes + 3 个可选位'
if ($capsMissing.Count -gt 0) { Write-Host ("       缺少：{0}" -f ($capsMissing -join ', ')) -ForegroundColor Red }

# can_get_loaded_classes 不是 JVMTI 能力位（jvmti.h 无此字段），不能写 potential.can_get_loaded_classes
Check (-not ($cAll -match 'potential\.can_get_loaded_classes')) '未把 can_get_loaded_classes 当能力位误用'
Check ($cAll -match 'GetLoadedClasses') '使用 GetLoadedClasses（无需能力位）'
Check ($cAll -match 'IsModifiableClass') 'RetransformClasses 前检查 IsModifiableClass'

# ===========================================================================
# 6. 事件注册
# ===========================================================================
Check ($cAll -match 'SetEventCallbacks') 'SetEventCallbacks 注册回调'
Check ($cAll -match 'callbacks\.ClassFileLoadHook\s*=\s*ss_class_file_load_hook') 'callback.ClassFileLoadHook 指向 hook 实现'
Check ($cAll -match 'JVMTI_EVENT_CLASS_FILE_LOAD_HOOK') '开启 ClassFileLoadHook 事件'
Check ($cAll -match 'SetEventNotificationMode') 'SetEventNotificationMode 开启事件'
Check ($cAll -match 'JVMTI_EVENT_VM_INIT') '注册 VM_INIT（OnLoad 模式延迟初始化）'
Check ($cAll -match 'JVMTI_EVENT_VM_DEATH') '注册 VM_DEATH（收尾日志）'

# ===========================================================================
# 7. 线程安全：RawMonitor + 原子计数
# ===========================================================================
Check ($cAll -match 'CreateRawMonitor') 'CreateRawMonitor 创建日志/限流锁'
Check ($cAll -match 'RawMonitorEnter' -and $cAll -match 'RawMonitorExit') '日志写入使用 RawMonitorEnter/Exit'
Check ($cAll -match '_InterlockedIncrement64' -and $cAll -match '__sync_add_and_fetch') '计数器原子自增（MSVC + GCC/Clang 两条实现）'

# ===========================================================================
# 8. SHA-256 自包含实现（常量/初值/测试向量）
# ===========================================================================
$shaText = $cText['ss_sha256.c']
if ($null -eq $shaText) { $shaText = '' }
$kMatch = [regex]::Match($shaText, '(?s)SS_SHA256_K\s*\[64\]\s*=\s*\{(?<body>.*?)\};')
$kCount = 0
if ($kMatch.Success) {
    $kCount = ([regex]::Matches($kMatch.Groups['body'].Value, '0x[0-9a-fA-F]{8}u')).Count
}
Check ($kCount -eq 64) ("SHA-256 轮常量 K 表恰好 64 项（实际 {0}）" -f $kCount)
Check ($kMatch.Success -and $kMatch.Groups['body'].Value -match '0x428a2f98' -and $kMatch.Groups['body'].Value -match '0xc67178f2') 'K 表首尾常量正确（428a2f98 / c67178f2）'

$h0Match = [regex]::Match($shaText, '(?s)SS_SHA256_H0\s*\[8\]\s*=\s*\{(?<body>.*?)\};')
$h0Count = 0
if ($h0Match.Success) {
    $h0Count = ([regex]::Matches($h0Match.Groups['body'].Value, '0x[0-9a-fA-F]{8}u')).Count
}
Check ($h0Count -eq 8) ("SHA-256 初始哈希 H0 表 8 项（实际 {0}）" -f $h0Count)
Check ($h0Match.Success -and $h0Match.Groups['body'].Value -match '0x6a09e667' -and $h0Match.Groups['body'].Value -match '0x5be0cd19') 'H0 首尾常量正确（6a09e667 / 5be0cd19）'
Check ($shaText -match 'e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855') 'SHA-256 空串测试向量正确'
Check ($shaText -match 'ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad') 'SHA-256 "abc" 测试向量正确'
Check ($shaText -match '248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1') 'SHA-256 448-bit 测试向量正确'
Check ($shaText -match 'ss_sha256_selftest') '提供启动期 SHA-256 自测函数'
Check ($shaText -match 'sizeof\(unsigned int\)\s*==\s*4') '含 32-bit unsigned int 编译期断言'
Check ($shaText -match 'SS_ROTR' -and $shaText -match 'SS_CH' -and $shaText -match 'SS_MAJ') '轮函数宏齐全（ROTR/CH/MAJ/Sigma）'
Check ($cAll -match 'sha256\.selftest') 'agent 启动期调用 SHA-256 自测并记日志'

# ===========================================================================
# 9. patchDir 契约（manifest.tsv + classes/ + 指纹命中才替换）
# ===========================================================================
$patchText = $cText['ss_patch.c']
if ($null -eq $patchText) { $patchText = '' }
Check ($cAll -match 'manifest\.tsv') '读取 manifest.tsv'
Check ($cAll -match '"classes/' -or $cAll -match 'classes/%s\.class') '按 classes/<内部名>.class 读取补丁字节'
Check ($cAll -match 'fingerprints\.json' -or (Read-Text 'PROTOCOL.md') -match 'fingerprints\.json') '文档说明 fingerprints.json（C 侧不解析）'
Check ($cAll -match 'ss_hex_equal') '按 SHA-256 指纹比较（非按类名盲替换）'
Check ($cAll -match 'orig_sha') '使用 manifest 的 origClassSha256Hex'
Check ($cAll -match 'patched_sha') '加载时校验 patchedClassSha256Hex'
Check ($cAll -match '\*\s*new_class_data\s*=') '补丁命中时回填 new_class_data 指针'
Check ($cAll -match '\*\s*new_class_data_len\s*=') '补丁命中时回填 new_class_data_len 长度'
Check ($cAll -match 'Allocate') '补丁字节使用 JVMTI Allocate（生命周期交给 VM）'
Check ($cAll -match 'patch\.reject' -and $cAll -match 'refuse=1') '指纹不符时记 patch.reject 并拒绝替换'
Check ($cAll -match 'patch\.apply') '替换成功记 patch.apply'
Check ($cAll -match 'patch\.disabled') 'patchDir 为空时记 patch.disabled（M0 默认不替换）'
Check ($patchText -match 'fnv') 'manifest 显式声明非 SHA-256 算法时拒绝（避免两边算法不一致）'

# hook 内逻辑顺序：先比指纹再 Allocate
$hookMatch = [regex]::Match($cAll, '(?s)void JNICALL ss_class_file_load_hook\s*\(.*?\)\s*\{(?<body>.*?)\r?\n\}\r?\n')
$hookBody = ''
if ($hookMatch.Success) { $hookBody = $hookMatch.Groups['body'].Value }
Check ($hookMatch.Success) '能定位 ClassFileLoadHook 函数体（结构检查前提）'
if ($hookMatch.Success) {
    # M5 引入 patch.reapply 回放分支（已补丁类直接回放，不再比对指纹）后，这里改为：
    # 断言"原始指纹命中分支"里先 ss_hex_equal 再 Allocate（首次替换仍必须先验指纹）。
    $origBranch = [regex]::Match($hookBody, '(?s)if\s*\(\s*ss_hex_equal\(sha,\s*patch->orig_sha\)\s*\)\s*\{(?<b>.*?)\n\s*\}')
    $idxEqual = if ($origBranch.Success) { $origBranch.Value.IndexOf('ss_hex_equal') } else { -1 }
    $idxAlloc = if ($origBranch.Success) { $origBranch.Value.IndexOf('Allocate') } else { -1 }
    Check ($origBranch.Success -and $idxEqual -ge 0 -and $idxAlloc -gt $idxEqual) 'hook 原始指纹命中分支内先做指纹校验再 Allocate 补丁字节'
}

# ===========================================================================
# 10. 热路径纪律（hook 内不得有的东西）+ 禁止 API
# ===========================================================================
if ($hookMatch.Success) {
    $forbiddenInHook = @(
        @('RetransformClasses', 'hook 内不得调用 RetransformClasses（会重入/死锁）'),
        @('GetBytecodes', 'hook 内不得调用 GetBytecodes（类尚未定义）'),
        @('GetLoadedClasses', 'hook 内不得调用 GetLoadedClasses（重活）'),
        @('malloc\(', 'hook 内不得 malloc（热路径零动态分配）'),
        @('free\(', 'hook 内不得 free'),
        @('fopen', 'hook 内不得直接 fopen（日志写入由 ss_log 限流处理）'),
        @('CallStatic', 'hook 内不得 JNI 调 Java（类加载期不安全）')
    )
    foreach ($pair in $forbiddenInHook) {
        Check (-not ($hookBody -match $pair[0])) $pair[1]
    }
    Check ($hookBody -match 'ss_atomic_inc64') 'hook 内计数器使用原子自增'
    Check ($hookBody -match 'RawMonitorEnter') 'hook 内限流判断使用 RawMonitor'
    Check ($hookBody -match 'max_per_class|maxPerClass|ss_sample_allow_locked') 'hook 内按每类上限限流'
    Check ($hookBody -match 'max_total') 'hook 内检查全局日志上限（maxTotal）'
}

$forbiddenAll = @(
    @('SuspendThread\s*\(', '未使用 SuspendThread（禁止）'),
    @('StopThread\s*\(', '未使用 StopThread（禁止）'),
    @('System\.load\s*\(', '未依赖 System.load（由 JVM attach 机制加载）'),
    @('JNI_CreateJavaVM', '未自己创建 JVM'),
    @('RedefineClasses\s*\(', 'M0 未调用 RedefineClasses（M2 再评估）')
)
foreach ($pair in $forbiddenAll) {
    Check (-not ($cAll -match $pair[0])) $pair[1]
}
Check (-not ($cAll -match 'java\.lang\.instrument|import\s+java\.instrument')) '不依赖 java.lang.instrument'

# ===========================================================================
# 11. options 解析
# ===========================================================================
$optText = $cText['ss_options.c']
if ($null -eq $optText) { $optText = '' }
$optKeys = @('log', 'loglevel', 'patchdir', 'sampleprefixes', 'retransform',
    'dumpdir', 'dumpclasses', 'maxdumpclass', 'maxdumpfiles',
    'maxperclass', 'maxtotal', 'selftest', 'checkclasses', 'checkdelay',
    'jniops', 'jnioplayat', 'watchdog',
    'jniopswaitclass', 'jniopstries', 'jniopsinterval',
    'jniopsrepeat', 'jniopsrepeatcount')
$optMissing = @()
foreach ($k in $optKeys) {
    if ($optText -notmatch ('"' + $k + '"')) { $optMissing += $k }
}
Check ($optMissing.Count -eq 0) 'options 支持 log/logLevel/patchDir/samplePrefixes/retransform/dumpDir/dumpClasses/maxDumpClass/maxDumpFiles/maxPerClass/maxTotal/selftest/checkClasses/checkDelay/jniops/jniopsAt/watchdog/jniopsRepeat/jniopsRepeatCount'
if ($optMissing.Count -gt 0) { Write-Host ("       缺少：{0}" -f ($optMissing -join ', ')) -ForegroundColor Red }
Check ($optText -match '"ss_"') '兼容 ss_ 前缀的 key'
Check ($optText -match 'unknown') '未知 key 有记录（不静默）'
Check ($optText -match 'duplicate') '重复 key 有记录（标量 lastWins）'
Check (($cAll + $optText) -match 'strchr\(seg,\s*''\=''\)') 'options 支持逗号/分号分段与列表续值'
Check ($hText['ss_options.h'] -match 'ss_options_parse') 'options 解析接口声明'

# ===========================================================================
# 11.2 运行期字节导出（dumpDir/dumpClasses）静态契约
# ===========================================================================
$dumpText = $cText['ss_dump.c']
if ($null -eq $dumpText) { $dumpText = '' }
$dumpHeader = $hText['ss_dump.h']
if ($null -eq $dumpHeader) { $dumpHeader = '' }
$utilText = $cText['ss_util.c']
if ($null -eq $utilText) { $utilText = '' }
$typesText = $hText['ss_types.h']
if ($null -eq $typesText) { $typesText = '' }

Check (($dumpText + $dumpHeader) -match 'ss_dump_emit') 'ss_dump 提供 ss_dump_emit（hook 调用的导出入口）'
Check ($dumpText -match 'dump-index\.tsv') 'dump 写 dump-index.tsv 元数据索引'
Check ($dumpText -match '\.sha256') 'dump 写 <class>.sha256 sidecar'
Check ($dumpText -match '"dump\.file"' -and $dumpText -match '"dump\.limit"' -and $dumpText -match '"dump\.fail"') 'dump 事件 dump.file/dump.limit/dump.fail 齐全'
Check ($dumpText -match 'isa=') 'dump-index.tsv 行含 isa= 来源标记（第 5 列）'
Check ($dumpText -match 'ss_sha256_hex_of') 'dump 用 SHA-256（与 patchDir 同一算法）'
Check ($dumpText -match 'RawMonitorEnter' -and $dumpText -match 'RawMonitorExit') 'dump 写文件用 RawMonitor 串行化（并发 hook 安全）'
Check ($dumpText -match 'max_dump_per_class|dump_max_per_class') 'dump 有每类次数上限（maxDumpClass）'
Check ($dumpText -match 'dump_max_files') 'dump 有总文件数上限（maxDumpFiles）'
Check ($dumpText -notmatch 'RetransformClasses|GetBytecodes|CallStatic') 'dump 模块不调用 RetransformClasses/GetBytecodes/JNI 调 Java'
Check ($dumpText -notmatch 'malloc\(|free\(') 'dump 模块无 malloc/free（限流表定长）'
Check ($utilText -match 'int ss_mkdir_p') 'ss_util 提供 ss_mkdir_p（递归建 dumpDir）'
Check ($utilText -match 'CreateDirectoryW' -and $utilText -match 'mkdir\(') 'ss_mkdir_p 兼容 Windows（CreateDirectoryW）与 POSIX（mkdir）'
Check ($typesText -match 'dump_dir' -and $typesText -match 'dump_classes' -and $typesText -match 'dump_max_files') 'ss_types 定义 dump 相关 options 字段'
Check ($typesText -match 'jrawMonitorID dump_lock') 'ss_types 定义 dump_lock（dump 文件写串行化）'
Check ($cAll -match 'CreateRawMonitor\([^;]*"starsword_jvmti_dump"') 'agent 创建 name=starsword_jvmti_dump 的 RawMonitor'
Check ($cAll -match 'ss_dump_init\(\)') 'agent 初始化期调用 ss_dump_init（建目录/限流配置）'
Check ($hookBody -match 'ss_dump_emit\(') 'hook 内调用 ss_dump_emit 导出替换前原字节'
Check ($hookBody -notmatch 'ss_dump_emit\([^;]*patch|ss_dump_emit\([^;]*new_class_data') 'hook 导出的不是替换后字节（在 patch 应用之前）'
Check ($cAll -match '"options\.dumpclass"') 'agent 记录 options.dumpclass（导出前缀）'
Check ($cAll -match 'dumpEnabled') 'agent.ready 带 dumpEnabled 状态'

$protocolDump = ((Read-Text 'PROTOCOL.md') -match '4\.3 运行期字节导出契约') -and
    ((Read-Text 'PROTOCOL.md') -match 'dump-index\.tsv') -and
    ((Read-Text 'PROTOCOL.md') -match 'isa=<load\|retransform>|isa=')
Check $protocolDump 'PROTOCOL 记录 dumpDir/dumpClasses 导出契约（§4.3，.class/sidecar/index）'
Check ((Read-Text 'PROTOCOL.md') -match 'dump\.file' -and (Read-Text 'PROTOCOL.md') -match 'dump\.limit' -and (Read-Text 'PROTOCOL.md') -match 'dump\.fail') 'PROTOCOL 事件表含 dump.file/dump.limit/dump.fail'

$runDump = Read-Text 'selftest/run-dump-selftest.ps1'
if ($null -eq $runDump) { $runDump = '' }
Check ($runDump -match 'Start-Process') 'DUMP 联调用 Start-Process 起外部进程（非 self-attach）'
Check ($runDump -match 'loadAgentPath') 'DUMP 联调用 loadAgentPath 注入 DLL'
Check ($runDump -match 'dumpdir=' -and $runDump -match 'dumpclasses=') 'DUMP 联调把 dumpdir=/dumpclasses= 传给 agent'
Check ($runDump -match 'dump-index\.tsv') 'DUMP 联调断言 dump-index.tsv'
Check ($runDump -match 'Get-FileHash') 'DUMP 联调用 Get-FileHash 校验 sidecar SHA == 文件字节'
Check ($runDump -match '\.sha256') 'DUMP 联调断言 <class>.sha256 sidecar'
Check ($runDump -match 'mode=retransform|retransform') 'DUMP 联调覆盖 retransform 路径（load 与 retransform 都导出）'
Check ($runDump -match 'SS_JYMTI DUMP SELFTEST OK') 'DUMP 脚本输出 SS_JYMTI DUMP SELFTEST OK'
$selfTestReadmeText = Read-Text 'selftest/README.md'
if ($null -eq $selfTestReadmeText) { $selfTestReadmeText = '' }
Check ($selfTestReadmeText -match 'DUMP' -and $selfTestReadmeText -match 'dump-index\.tsv') 'selftest/README 说明 DUMP 用例与断言'

# ===========================================================================
# 11.3 运行期已加载类字节回读（checkClasses/checkDelay）静态契约
# ===========================================================================
$checkText = $cText['ss_check.c']
if ($null -eq $checkText) { $checkText = '' }
$checkHeader = $hText['ss_check.h']
if ($null -eq $checkHeader) { $checkHeader = '' }

Check (($checkText + $checkHeader) -match 'ss_check_start') 'ss_check 提供 ss_check_start（agent 调用的延迟回读入口）'
Check ($checkText -match 'RunAgentThread') 'ss_check 用 JVMTI RunAgentThread 起独立 agent 线程（不阻塞 attach 线程）'
Check ($checkText -match 'java/lang/Thread' -and $checkText -match 'NewObject') 'RunAgentThread 前用 JNI 新建 java.lang.Thread 实例（规范要求；传 NULL 会 INVALID_THREAD）'
Check ($checkText -match 'JVMTI_THREAD_NORM_PRIORITY') 'RunAgentThread 使用标准优先级 JVMTI_THREAD_NORM_PRIORITY'
Check ($checkText -match 'ss_sleep_ms') '回读线程用 ss_sleep_ms 睡 checkDelay 秒（不阻塞 Attach Listener）'
Check ($utilText -match 'void ss_sleep_ms' -and ($utilText -match 'Sleep\(' -or $utilText -match 'nanosleep')) 'ss_util 提供跨平台 ss_sleep_ms（Windows Sleep / POSIX nanosleep）'
Check ($checkText -match 'GetLoadedClasses') 'ss_check 用 GetLoadedClasses 枚举已加载类'
Check ($checkText -match 'GetClassSignature') 'ss_check 用 GetClassSignature 做点号/斜杠类名匹配'
Check ($checkText -match 'GetClassMethods') 'ss_check 用 GetClassMethods 取方法表'
Check ($checkText -match 'GetBytecodes') 'ss_check 用 GetBytecodes 回读已加载方法字节码'
Check ($checkText -match 'PushLocalFrame' -and $checkText -match 'PopLocalFrame') 'ss_check 用 JNI 局部引用帧管理 jclass（不缓存到全局）'
Check ($checkText -notmatch 'SuspendThread|StopThread') 'ss_check 不使用 SuspendThread/StopThread'
Check ($checkText -match 'ss_atomic_inc64') 'ss_check 的全局计数使用原子自增'
Check ($typesText -match 'check_classes' -and $typesText -match 'check_delay') 'ss_types 定义 check_classes/check_delay options 字段'
Check ($typesText -match '#define SS_CHECK_MAX_METHODS\s+200') '每类方法数上限 200（SS_CHECK_MAX_METHODS）'
Check ($typesText -match '#define SS_CHECK_MAX_LINES\s+500') '回读日志行上限 500（SS_CHECK_MAX_LINES）'
Check ($checkText -match 'SS_CHECK_MAX_METHODS' -and $checkText -match 'SS_CHECK_MAX_LINES') 'ss_check 落实每类/总行数双重限流'
Check ($checkText -match '"check\.start"' -and $checkText -match '"check\.class"' -and $checkText -match '"check\.bytecodes"' -and $checkText -match '"check\.done"') 'ss_check 事件 check.start/check.class/check.bytecodes/check.done 齐全'
Check ($checkText -match 'sha12=' -and $checkText -match 'body=') 'check.bytecodes 带 sha12/body 字段'
Check ($checkText -match 'present=') 'check.class 带 present=0/1（找不到也记录）'
Check ($optText -match 'SS_KEY_CHECKCLASSES' -and $optText -match 'SS_KEY_CHECKDELAY') 'options 解析 checkclasses/checkdelay（含列表续值分支）'
Check ($optText -match 'opts->check_delay = ss_parse_int\([^;]*0,\s*3600\)') 'checkDelay 范围钳制 0..3600'
Check ($optText -match 'opts->check_delay = 30') 'checkDelay 默认 30 秒'
Check ($cAll -match 'ss_check_start\(g_ss\.jvmti\)') 'agent 在 post-init 阶段启动延迟回读线程'
Check ($hookBody -notmatch 'GetBytecodes') 'hook 内仍不调用 GetBytecodes（回读只在 agent 线程做）'
Check ($hookBody -notmatch 'RunAgentThread|ss_check_start') 'hook 内不创建 agent 线程（避免类加载期重入）'
Check ($cAll -match '"options\.checkclass"') 'agent 记录 options.checkclass（回读目标）'
Check ($cAll -match 'checkTargets=%d') 'agent.ready 带 checkTargets 状态'
Check ((Read-Text 'PROTOCOL.md') -match 'checkclasses' -and (Read-Text 'PROTOCOL.md') -match 'checkdelay') 'PROTOCOL 记录 checkClasses/checkDelay options（§2.2）'
Check ((Read-Text 'PROTOCOL.md') -match '4\.5 运行期已加载类字节回读') 'PROTOCOL 记录运行期回读契约（§4.5）'
Check ((Read-Text 'PROTOCOL.md') -match 'check\.bytecodes' -and (Read-Text 'PROTOCOL.md') -match 'check\.done') 'PROTOCOL 事件表含 check.bytecodes/check.done'

$runCheck = Read-Text 'selftest/run-check-selftest.ps1'
if ($null -eq $runCheck) { $runCheck = '' }
Check ($runCheck -match 'Start-Process') 'CHECK 联调用 Start-Process 起外部进程（非 self-attach）'
Check ($runCheck -match 'loadAgentPath') 'CHECK 联调用 loadAgentPath 注入 DLL'
Check ($runCheck -match 'checkclasses=' -and $runCheck -match 'checkdelay=') 'CHECK 联调把 checkclasses=/checkdelay= 传给 agent'
Check ($runCheck -match 'present=1') 'CHECK 联调断言 check.class present=1'
Check ($runCheck -match 'method=allow') 'CHECK 联调断言 check.bytecodes method=allow'
Check ($runCheck -match 'check\.done') 'CHECK 联调断言 check.done 汇总'
Check ($runCheck -match 'SS_JYMTI CHECK SELFTEST OK') 'CHECK 脚本输出 SS_JYMTI CHECK SELFTEST OK'
Check ($selfTestReadmeText -match 'CHECK' -and $selfTestReadmeText -match 'checkClasses') 'selftest/README 说明 CHECK 用例与断言'
Check ((Read-Text 'README.md') -match 'checkClasses' -and (Read-Text 'README.md') -match 'SS_JYMTI CHECK SELFTEST OK') 'README 说明 checkClasses/checkDelay 与 CHECK 联调期望输出'

# ===========================================================================
# 11.5 通用性：agent 不自带任何目标/前缀/指纹（目标由运行者声明）
# ===========================================================================
$defaultsMatch = [regex]::Match($optText, '(?s)void ss_options_defaults\(ss_options \*opts\)\s*\{(?<body>.*?)\r?\n\}')
$defaultsBody = ''
if ($defaultsMatch.Success) { $defaultsBody = $defaultsMatch.Groups['body'].Value }
Check ($defaultsMatch.Success -and ($defaultsBody -match 'opts->prefix_count = 0;') -and -not ($defaultsBody -match 'opts->prefixes')) '默认采样前缀为空（ss_options_defaults 不写入任何前缀字面量）'
Check ($cAll -match 'hook\.count') '未配置采样前缀时只做 DEBUG 计数（hook.count）'
Check (-not ($cAll -match 'classes\.target')) '无内置目标类检查事件（classes.target 已移除）'
Check ($cAll -match 'classes\.spec') 'spec 存在性完全来自 patchDir manifest（classes.spec）'
$cHexMatches = @([regex]::Matches($cAll, '\b[0-9a-f]{64}\b') |
    ForEach-Object { $_.Value } | Sort-Object -Unique)
$cHexOutsideVectors = @($cHexMatches | Where-Object { $shaText -notmatch [regex]::Escape($_) })
Check ($cHexOutsideVectors.Count -eq 0) 'C 源码除 SHA-256 测试向量外不含 64-hex 指纹常量'

# ===========================================================================
# 12. CMake / 构建脚本
# ===========================================================================
$cmakeText = Read-Text 'CMakeLists.txt'
if ($null -eq $cmakeText) { $cmakeText = '' }
Check ($cmakeText -match 'add_library\s*\(\s*starsword_jvmti\s+SHARED') 'CMake 目标为 starsword_jvmti 共享库'
Check ($cmakeText -match 'WINDOWS_EXPORT_ALL_SYMBOLS') 'CMake 开启 WINDOWS_EXPORT_ALL_SYMBOLS'
Check ($cmakeText -match 'SS_JDK_HOME') 'CMake 支持 -DSS_JDK_HOME='
Check ($cmakeText -match 'JDK_HOME' -and $cmakeText -match 'JAVA_HOME') 'CMake 支持 JDK_HOME/JAVA_HOME 环境变量'
Check ($cmakeText -match 'include/win32' -and $cmakeText -match 'include/linux' -and $cmakeText -match 'include/darwin') 'CMake 覆盖 win32/linux/darwin 头目录'
Check ($cmakeText -match '/utf-8') 'MSVC 编译选项包含 /utf-8（UTF-8 中文注释必需）'
Check ($cmakeText -match 'C_STANDARD\s+11') 'CMake 使用 C11'

$winText = Read-Text 'build-win.ps1'
if ($null -eq $winText) { $winText = '' }
Check ($winText -match 'cl\.exe') 'build-win.ps1 支持 cl.exe 直编'
Check ($winText -match 'starsword_jvmti\.dll') 'build-win.ps1 产物为 starsword_jvmti.dll'
Check ($winText -match '/utf-8') 'build-win.ps1 传 /utf-8'
Check ($winText -match 'dumpbin') 'build-win.ps1 用 dumpbin 校验导出符号'
Check ($winText -match 'exit\s+2') 'build-win.ps1 无工具链时以退出码 2 提示环境不足'
Check ($winText -match 'cmake') 'build-win.ps1 支持 CMake 回退路径'

$linuxText = Read-Text 'build-linux.sh'
if ($null -eq $linuxText) { $linuxText = '' }
Check ($linuxText -match '-fPIC') 'build-linux.sh 使用 -fPIC'
Check ($linuxText -match 'LINK_MODE' -and $linuxText -match '-shared') 'build-linux.sh 生成共享库'
Check ($linuxText -match '-D_GNU_SOURCE') 'build-linux.sh 定义 _GNU_SOURCE（clock_gettime/syscall）'
Check ($linuxText -match 'include/\$PLATFORM_INC|include/linux|include/darwin') 'build-linux.sh 按平台选 JDK 头目录'
Check ($linuxText -match 'libstarsword_jvmti') 'build-linux.sh 产物为 libstarsword_jvmti.so/.dylib'

# ===========================================================================
# 13. 文档契约
# ===========================================================================
$readme = Read-Text 'README.md'
if ($null -eq $readme) { $readme = '' }
$protocol = Read-Text 'PROTOCOL.md'
if ($null -eq $protocol) { $protocol = '' }

Check ($readme -match '原生工具链' -and $readme -match 'Ninja') 'README 说明本机原生工具链（CMake+Ninja+GCC）已装并验证'
Check ($readme -match 'MSVC' -and $readme -match 'gcc') 'README 给出 Windows/Linux 构建矩阵'
Check ($readme -match 'cmake' -or $readme -match 'CMake') 'README 说明 CMake 构建'
Check ($readme -match 'loadAgentPath' -and $readme -match 'loadAgentLibrary') 'README 说明两种加载方式（并指出 Windows 绝对路径须用 loadAgentPath）'
Check ($readme -match 'dependent libraries') 'README 记录 loadAgentLibrary 绝对路径的实测失败信息'
Check ($readme -match 'manifest\.tsv' -and $readme -match 'patchDir') 'README 说明 patchDir 契约'
Check ($readme -match '崩溃隔离' -or $readme -match 'JVM 崩溃' -or $readme -match 'native 崩溃') 'README 说明崩溃隔离与回退'
Check ($readme -match '运行者' -and $readme -match '第三方模组名') 'README 说明目标由运行者声明、不含第三方模组名'
Check ($readme -match 'samplePrefixes.*空') 'README 说明 samplePrefixes 默认空（不采样 hook.callback）'
Check ($readme -match 'patchDir.*空') 'README 说明 patchDir 默认空（不替换字节）'
Check ($readme -match 'SS_JYMTI SELFCHECK OK') 'README 说明 selfcheck 期望输出'
Check ($readme -match 'SS_JYMTI M0 SELFTEST OK') 'README 说明 M0 真实联调期望输出'
Check ($readme -match 'DLL 构建' -and $readme -match '导出符号') 'README 记录 DLL 实测构建与导出符号结果'
Check ($readme -match 'dumpDir' -and $readme -match 'dumpClasses') 'README 说明 dumpDir/dumpClasses（运行期字节导出）'
Check ($readme -match 'SS_JYMTI DUMP SELFTEST OK') 'README 说明 DUMP 真实联调期望输出'
Check ($readme -match 'dump-index\.tsv' -and $readme -match 'maxDumpFiles') 'README 记录 dump 产物布局与限流上限'
Check ($readme -match 'jniops' -and $readme -match 'jniopsAt') 'README 说明 M4 jniops（操作声明文件 + 延迟执行）'
Check ($readme -match 'SS_JYMTI JNIOPS SELFTEST OK') 'README 说明 JNIOPS 真实联调期望输出'
Check ($readme -match 'watchdog' -and $readme -match 'patch\.reapply') 'README 说明 M5 watchdog 与 patch.reapply 回放'
Check ($readme -match 'SS_JYMTI WATCHDOG SELFTEST OK') 'README 说明 WATCHDOG 真实联调期望输出'
Check ($readme -match '--watch' -and $readme -match 'watch\.died') 'README 说明 attach 崩溃回退 --watch / watch.died'
Check ($protocol -match 'jnioplayat' -and $protocol -match 'watchdog' -and $protocol -match 'baselinedir' -and $protocol -match 'verify' -and $protocol -match 'restore') 'PROTOCOL options 表含 jniops/jniopsAt/watchdog + M-E baselinedir/verify/restore'

Check (($protocol -match 'ts=') -and ($protocol -match 'ERROR\|WARN\|INFO\|DEBUG') -and ($protocol -match 'thread="')) 'PROTOCOL 定义日志行格式'
Check ($protocol -match 'manifest\.tsv' -and $protocol -match 'origClassSha256Hex' -and $protocol -match 'patchedClassSha256Hex') 'PROTOCOL 定义 manifest.tsv 四列格式'
Check ($protocol -match 'Agent_OnAttach' -and $protocol -match '返回 0') 'PROTOCOL 给出 attach 成功/失败判据'
Check ($protocol -match 'can_get_loaded_classes.*无需能力位|无需能力位') 'PROTOCOL 澄清 can_get_loaded_classes 不是能力位'
$versionMatch = [regex]::Match($hText['ss_types.h'], 'SS_AGENT_VERSION\s+"([^"]+)"')
Check ($versionMatch.Success -and $protocol.Contains($versionMatch.Groups[1].Value)) 'PROTOCOL 标注协议版本与代码版本一致'
Check ($protocol -match 'com\.example\.') 'PROTOCOL 示例使用中性占位符（com.example.*）'
Check ($protocol -match 'sampleprefixes.*空') 'PROTOCOL 说明 sampleprefixes 默认空'
Check ($protocol -match 'hook\.count') 'PROTOCOL 记录 hook.count（未配置前缀时的 DEBUG 计数）'
Check ($versionMatch.Success -and $protocol.Contains($versionMatch.Groups[1].Value)) 'ss_types.h 版本号与 PROTOCOL 一致'

# 日志事件名与 PROTOCOL 交叉核对（新增 event 必须写进 PROTOCOL，否则解析器会漏）
$eventMatches = [regex]::Matches($cAll, '"(?<ev>(?:agent|options|sha256|patch|caps|event|hook|log|classes|retransform|m1|vm|dump|check|jniops|watchdog|baseline|verify|restore|invariant)\.[a-z0-9._-]+)"')
$events = @($eventMatches | ForEach-Object { $_.Groups['ev'].Value } | Sort-Object -Unique)
Check ($events.Count -ge 20) ("提取到 {0} 个日志 event 名（>=20）" -f $events.Count)
$missingEvents = @()
foreach ($ev in $events) {
    if ($protocol -notmatch [regex]::Escape($ev)) { $missingEvents += $ev }
}
Check ($missingEvents.Count -eq 0) '所有日志 event 名都在 PROTOCOL.md 事件表中'
if ($missingEvents.Count -gt 0) { Write-Host ("       未写入 PROTOCOL：{0}" -f ($missingEvents -join ', ')) -ForegroundColor Red }

# ===========================================================================
# 14. C 源码结构健全性（大括号配平 + 无 TODO 占位实现）
# ===========================================================================
$braceBad = @()
foreach ($f in ($cFiles + $hFiles)) {
    $t = if ($f.Extension -eq '.c') { $cText[$f.Name] } else { $hText[$f.Name] }
    $open = ([regex]::Matches($t, '\{')).Count
    $close = ([regex]::Matches($t, '\}')).Count
    if ($open -ne $close) { $braceBad += ("{0}({1}/{2})" -f $f.Name, $open, $close) }
}
Check ($braceBad.Count -eq 0) '所有 C 源/头大括号配平'
if ($braceBad.Count -gt 0) { Write-Host ("       {0}" -f ($braceBad -join ', ')) -ForegroundColor Red }

Check (-not ($cAll -match 'TODO|FIXME|XXX')) 'C 源码无 TODO/FIXME 占位'
Check ($cAll -match '日志|log') '源码含中文注释与日志'

# ===========================================================================
# 15. JDK 头文件 API 对拍（若本机有 JDK 头文件则做；没有则跳过）
#
# 目的：在没有 C 编译器的机器上，用真实 jvmti.h/jni.h 校验 C 代码里出现的
#       - JVMTI/JNI 函数名（(*env)->X / (*jvmti)->X）
#       - JVMTI_* 常量、JNI_* 常量
#       - jvmtiCapabilities 能力字段名、jvmtiEventCallbacks 回调字段名
# 这些是最容易"只在编译期才暴露"的错误，本检查能提前抓出来。
# ===========================================================================
$jdkCandidates = @()
if ($env:JDK_HOME) { $jdkCandidates += $env:JDK_HOME }
# 本项目目标 JDK 17：优先用本仓库开发机上的 Microsoft JDK 17 做 API 对拍
$jdkCandidates += 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
if ($env:JAVA_HOME) { $jdkCandidates += $env:JAVA_HOME }
$jvmtiHeader = $null
$jniHeader = $null
foreach ($cand in ($jdkCandidates | Select-Object -Unique)) {
    $p = Join-Path $cand 'include\jvmti.h'
    if (Test-Path -LiteralPath $p) {
        $jvmtiHeader = $p
        $jniHeader = Join-Path $cand 'include\jni.h'
        break
    }
}

if ($jvmtiHeader) {
    Write-Host ("       对拍 JDK 头文件：{0}" -f $jvmtiHeader)
    $jtText = [System.IO.File]::ReadAllText($jvmtiHeader, [System.Text.Encoding]::UTF8)
    $jniText = ''
    if ($jniHeader -and (Test-Path -LiteralPath $jniHeader)) {
        $jniText = [System.IO.File]::ReadAllText($jniHeader, [System.Text.Encoding]::UTF8)
    }

    # 头文件里所有函数指针名（含 JVMTI/JNI/JNIInvoke 三张函数表、回调 typedef）
    $apiNames = @{}
    foreach ($hdrText in @($jtText, $jniText)) {
        if (-not $hdrText) { continue }
        foreach ($m in [regex]::Matches($hdrText, '\(\s*(?:JNICALL\s+)?\*\s*([A-Za-z_][A-Za-z0-9_]*)\s*\)')) {
            $apiNames[$m.Groups[1].Value] = 1
        }
    }
    $usedFns = @()
    foreach ($m in [regex]::Matches($cAll, '\(\*[A-Za-z0-9_.]+\)->\s*([A-Za-z_][A-Za-z0-9_]*)\s*\(')) {
        $usedFns += $m.Groups[1].Value
    }
    $usedFns = @($usedFns | Sort-Object -Unique)
    $unknownFns = @($usedFns | Where-Object { -not $apiNames.ContainsKey($_) })
    Check ($unknownFns.Count -eq 0) ("所有 JVMTI/JNI 函数名都在 JDK 头文件中（对拍 {0} 个）" -f $usedFns.Count)
    if ($unknownFns.Count -gt 0) {
        Write-Host ("       头文件中不存在的函数名：{0}" -f ($unknownFns -join ', ')) -ForegroundColor Red
    }

    # JVMTI_* / JNI_* 常量
    $hdrAll = $jtText + "`n" + $jniText
    $constToks = @([regex]::Matches($cAll, '\b(JVMTI_[A-Z0-9]+(?:_[A-Z0-9]+)*|JNI_VERSION_[0-9_]+|JNI_OK|JNI_FALSE|JNI_TRUE)\b') |
        ForEach-Object { $_.Groups[1].Value } | Sort-Object -Unique)
    $badConsts = @($constToks | Where-Object { $hdrAll -notmatch ('\b' + [regex]::Escape($_) + '\b') })
    Check ($badConsts.Count -eq 0) ("所有 JVMTI_/JNI_ 常量都在 JDK 头文件中（对拍 {0} 个）" -f $constToks.Count)
    if ($badConsts.Count -gt 0) {
        Write-Host ("       头文件中不存在的常量：{0}" -f ($badConsts -join ', ')) -ForegroundColor Red
    }

    # jvmtiCapabilities 能力字段
    $capBlock = [regex]::Match($jtText, '(?s)typedef struct \{(?<body>[^}]*can_tag_objects[^}]*)\}\s*jvmtiCapabilities;')
    $capFields = @()
    if ($capBlock.Success) {
        $capFields = @([regex]::Matches($capBlock.Groups['body'].Value, '(can_[a-z0-9_]+)\s*:') |
            ForEach-Object { $_.Groups[1].Value } | Sort-Object -Unique)
    }
    $usedCaps = @([regex]::Matches($cAll, 'SS_TRY_CAPABILITY\(\s*(can_[a-z0-9_]+)') |
        ForEach-Object { $_.Groups[1].Value } | Sort-Object -Unique)
    $badCaps = @($usedCaps | Where-Object { $capFields -notcontains $_ })
    Check ($capBlock.Success -and $badCaps.Count -eq 0 -and $usedCaps.Count -ge 7) (
        "能力位字段名与 jvmti.h 的 jvmtiCapabilities 一致（申请 {0} 个，头文件共 {1} 个）" -f $usedCaps.Count, $capFields.Count)
    if ($badCaps.Count -gt 0) {
        Write-Host ("       jvmtiCapabilities 中不存在的字段：{0}" -f ($badCaps -join ', ')) -ForegroundColor Red
    }

    # jvmtiEventCallbacks 回调字段
    $cbBlock = [regex]::Match($jtText, '(?s)typedef struct \{(?<body>[^}]*ClassFileLoadHook[^}]*)\}\s*jvmtiEventCallbacks;')
    $cbFields = @()
    if ($cbBlock.Success) {
        $cbFields = @([regex]::Matches($cbBlock.Groups['body'].Value, 'jvmtiEvent[A-Za-z]+\s+([A-Za-z_][A-Za-z0-9_]*)\s*;') |
            ForEach-Object { $_.Groups[1].Value } | Sort-Object -Unique)
    }
    $usedCb = @([regex]::Matches($cAll, 'callbacks\.([A-Za-z_][A-Za-z0-9_]*)\s*=') |
        ForEach-Object { $_.Groups[1].Value } | Sort-Object -Unique)
    $badCb = @($usedCb | Where-Object { $cbFields -notcontains $_ })
    Check ($cbBlock.Success -and $badCb.Count -eq 0 -and $usedCb.Count -ge 3) (
        "回调字段名与 jvmti.h 的 jvmtiEventCallbacks 一致（注册 {0} 个）" -f $usedCb.Count)
    if ($badCb.Count -gt 0) {
        Write-Host ("       jvmtiEventCallbacks 中不存在的字段：{0}" -f ($badCb -join ', ')) -ForegroundColor Red
    }
} else {
    Write-Host '       [skip] 未找到 JDK 头文件（设置 JDK_HOME/JAVA_HOME 或安装 JDK 17 后可做 API 名称对拍）'
}

# ===========================================================================
# 16. selftest（真实 M0 联调脚本 / 纯 JDK 测试类）
# ===========================================================================
$runM0 = Read-Text 'selftest/run-m0-selftest.ps1'
if ($null -eq $runM0) { $runM0 = '' }
$attachMain = Read-Text 'selftest/src/starsword/selftest/AttachMain.java'
if ($null -eq $attachMain) { $attachMain = '' }
$dummyMain = Read-Text 'selftest/src/starsword/selftest/DummyMain.java'
if ($null -eq $dummyMain) { $dummyMain = '' }
$selfTestReadme = Read-Text 'selftest/README.md'
if ($null -eq $selfTestReadme) { $selfTestReadme = '' }

Check ($runM0 -match 'Start-Process') 'M0 联调用 Start-Process 起外部进程（非 self-attach）'
Check ($runM0 -match 'loadAgentPath') 'M0 联调用 loadAgentPath 注入 DLL'
Check ($runM0 -match 'agent\.getenv' -and $runM0 -match 'caps\.result' -and $runM0 -match 'classes\.summary') 'M0 联调断言 agent.getenv/caps.result/classes.summary'
Check ($runM0 -match 'agent\.ready' -and $runM0 -match 'hook\.callback') 'M0 联调断言 agent.ready 与 hook.callback'
Check ($runM0 -match 'sha256=' -and $runM0 -match 'SS_JYMTI M0 SELFTEST OK') 'M0 联调断言 sha256 字段并输出 SS_JYMTI M0 SELFTEST OK'
Check ($attachMain -match 'VirtualMachine\.attach') 'AttachMain 使用 JDK Attach API attach 目标 PID'
Check ($attachMain -match 'loadAgentPath') 'AttachMain 使用 loadAgentPath（绝对路径加载）'
$javaImports = @([regex]::Matches($attachMain, '(?m)^import\s+([^\s;]+);') | ForEach-Object { $_.Groups[1].Value })
$badImports = @($javaImports | Where-Object { $_ -notmatch '^(java\.|com\.sun\.tools\.attach)' })
Check ($badImports.Count -eq 0) 'AttachMain 只依赖 JDK/Attach API（无第三方依赖）'
Check ($dummyMain -match 'Class\.forName\("starsword\.selftest\.Sample"\)') '目标 JVM 在 hook 注册后再加载采样类（保证 load 期 hook.callback）'
Check ($dummyMain -match 'READY' -and $dummyMain -match 'SAMPLE_FLAG=') '目标 JVM 打印 READY/SAMPLE_FLAG 供外部断言'
Check ($selfTestReadme -match 'M0' -and $selfTestReadme -match 'M2') 'selftest/README 说明 M0 断言与 M2 用例'

# ---- M2 通用端到端（native/selftest 合成夹具；本目录只读使用夹具） ----
$runM2 = Read-Text 'selftest/run-m2-selftest.ps1'
if ($null -eq $runM2) { $runM2 = '' }
$m2Target = Read-Text 'selftest/src/starsword/selftest/M2TargetMain.java'
if ($null -eq $m2Target) { $m2Target = '' }
Check ($runM2 -match 'Start-Process') 'M2 联调用 Start-Process 起外部进程（非 self-attach）'
Check ($runM2 -match 'loadAgentPath') 'M2 联调用 loadAgentPath 注入 DLL'
Check ($runM2 -match 'patchdir=') 'M2 联调把 patchdir= 传给 agent（目标由夹具 manifest 声明）'
Check ($runM2 -match 'patch\.apply' -and $runM2 -match 'patch\.reject') 'M2 断言 patch.apply（命中）与 patch.reject（拒绝）'
Check ($runM2 -match 'retransform\.begin' -and $runM2 -match 'retransform\.done') 'M2 断言 retransform 路径被触发'
Check ($runM2 -match 'RESULT GUARD' -and $runM2 -match 'PRELOAD GUARD') 'M2 断言目标 JVM 行为前后输出'
Check ($runM2 -match 'SS_JYMTI M2 SELFTEST OK') 'M2 脚本输出 SS_JYMTI M2 SELFTEST OK'
Check ($m2Target -match 'Class\.forName\("starsword\.selftest\.Guard"\)') 'M2 目标 JVM 加载合成类 Guard（中性夹具类）'
Check ($m2Target -match 'two-phase') 'M2 目标 JVM 支持多阶段时序（load/preload/two-phase）'

# ===========================================================================
# 11.4 M4 jniops（JNI 现场读写执行器）静态契约
# ===========================================================================
$jniopsText = $cText['ss_jniops.c']
if ($null -eq $jniopsText) { $jniopsText = '' }
$jniopsHeader = $hText['ss_jniops.h']
if ($null -eq $jniopsHeader) { $jniopsHeader = '' }

Check (($jniopsText + $jniopsHeader) -match 'ss_jniops_init' -and ($jniopsText + $jniopsHeader) -match 'ss_jniops_start') 'ss_jniops 提供 init/start 两个入口（agent 初始化 + post-init 启动）'
Check ($jniopsText -match 'GetLoadedClasses' -and $jniopsText -match 'GetClassSignature') 'jniops 用 GetLoadedClasses + GetClassSignature 查目标类（不用 FindClass 找目标）'
Check ($jniopsText -match 'RunAgentThread') 'jniops 用 JVMTI RunAgentThread 起独立 agent 线程（不阻塞 attach 线程）'
Check ($jniopsText -match 'java/lang/Thread' -and $jniopsText -match 'NewObject') 'jniops 的 RunAgentThread thread 参数用 JNI 新建的 java.lang.Thread 实例'
Check ($jniopsText -match 'ss_sleep_ms') 'jniops 用 ss_sleep_ms 实现 jniopsAt 延迟（不持锁睡眠）'
Check ($jniopsText -notmatch 'SuspendThread|StopThread') 'jniops 不使用 SuspendThread/StopThread'
Check ($jniopsText -match 'GetStaticFieldID' -and $jniopsText -match 'GetFieldID') 'jniops 用 GetStaticFieldID / GetFieldID 解析字段'
Check ($jniopsText -match 'GetStaticMethodID' -and $jniopsText -match 'GetMethodID') 'jniops 用 GetStaticMethodID / GetMethodID 解析方法'
Check ($jniopsText -match 'SetStaticObjectField' -and $jniopsText -match 'CallStaticIntMethodA') 'jniops 覆盖 SetStatic* 字段写与 CallStatic* 方法调用'
Check ($jniopsText -match 'NewGlobalRef' -and $jniopsText -match 'DeleteGlobalRef') 'jniops 对象结果用 NewGlobalRef 保存、执行结束 DeleteGlobalRef 释放'
Check ($jniopsText -match 'ExceptionCheck' -and $jniopsText -match 'ExceptionClear') 'jniops 对 JNI 异常做 ExceptionCheck/Clear（只记 op.fail，不向 VM 抛）'
Check ($jniopsText -match 'PushLocalFrame' -and $jniopsText -match 'PopLocalFrame') 'jniops 用 JNI 局部引用帧管理 jclass/jobject'
Check ($jniopsText -notmatch 'RedefineClasses|RetransformClasses') 'jniops 不调用 RedefineClasses/RetransformClasses（只读写/调用）'
foreach ($ev in @('jniops.disabled', 'jniops.config', 'jniops.start', 'jniops.op', 'jniops.op.fail', 'jniops.done')) {
    Check ($jniopsText -match ('"' + [regex]::Escape($ev) + '"')) ("jniops 事件 {0} 已实现" -f $ev)
}
Check ($jniopsText -match 'getstaticfield' -and $jniopsText -match 'setstaticfield' -and $jniopsText -match 'getinstancefield' -and $jniopsText -match 'setinstancefield' -and $jniopsText -match 'callstatic' -and $jniopsText -match 'callinstance') 'jniops 支持 6 种操作（get/set static/instance field + call static/instance）'
Check ($jniopsText -match 'ref:' -and $jniopsText -match 'bool:' -and $jniopsText -match 'int:' -and $jniopsText -match 'long:' -and $jniopsText -match 'string:') 'jniops 值编码支持 bool/int/long/float/double/string/ref/null 前缀'
Check ($jniopsText -notmatch '\bstrcpy\(|\bsprintf\(') 'jniops 不使用 strcpy/sprintf（越界安全）'
Check ($typesText -match 'jniops_file' -and $typesText -match 'jniops_delay' -and $typesText -match 'watchdog_ms') 'ss_types 定义 jniops_file/jniops_delay/watchdog_ms options 字段'
Check ($typesText -match 'SS_JNIOPS_MAX_OPS' -and $typesText -match 'SS_JNIOPS_MAX_ARGS' -and $typesText -match 'SS_JNIOPS_MAX_REFS') 'ss_types 定义 jniops 操作数/参数数/引用表上限'
Check ($optText -match 'SS_KEY_JNIOPS' -and $optText -match 'SS_KEY_JNIOPSAT') 'options 解析 jniops/jnioplayat'
Check ($optText -match '"jnioplayat"') 'options 的 key 名是 jnioplayat（与 PROTOCOL/脚本一致）'
Check ($optText -match 'opts->jniops_delay = 10') 'jniopsAt 默认 10 秒'
Check ($optText -match 'opts->jniops_delay = ss_parse_int\([^;]*0,\s*3600\)') 'jniopsAt 范围钳制 0..3600'
Check ($cAll -match 'ss_jniops_init\(g_ss_opts\.jniops_file\)') 'agent 初始化期解析 jniops 声明文件'
Check ($cAll -match 'ss_jniops_start\(g_ss\.jvmti\)') 'agent 在 post-init 阶段启动 jniops 线程'
Check ($cAll -match 'jniopsOps=%d') 'agent.ready 带 jniopsOps 状态'
Check ($protocol -match '4\.6 JNI 现场读写执行器') 'PROTOCOL 记录 jniops 契约（§4.6）'
foreach ($ev in @('jniops.config', 'jniops.op.fail', 'jniops.done', 'jniops.parse.badline')) {
    Check ($protocol -match [regex]::Escape($ev)) ("PROTOCOL 事件表含 {0}" -f $ev)
}
# M4 wait-class（P0-4 前置能力）：jniopswaitclass/jniopstries/jniopsinterval
Check ($jniopsText -match 'jniops\.wait\.ok' -and $jniopsText -match 'jniops\.wait\.timeout') 'jniops 等待类事件 jniops.wait.ok / jniops.wait.timeout 已实现'
Check ($jniopsText -match 'ss_jniops_wait' -and $jniopsText -match 'shutting_down') 'jniops 等待循环独立实现且 VM 退出时安全返回'
Check ($optText -match 'SS_KEY_JNIOPWAITCLASS' -and $optText -match 'SS_KEY_JNIOPSTRIES' -and $optText -match 'SS_KEY_JNIOPSINTERVAL') 'options 解析 jniopswaitclass/jniopstries/jniopsinterval'
Check ($optText -match '"jniopswaitclass"' -and $optText -match '"jniopstries"' -and $optText -match '"jniopsinterval"') 'options 的 wait key 名与 PROTOCOL 一致'
Check ($typesText -match 'jniops_wait_classes' -and $typesText -match 'jniops_tries' -and $typesText -match 'jniops_interval') 'ss_types 定义 jniops 等待相关 options 字段'
Check ($protocol -match 'jniopswaitclass' -and $protocol -match 'jniopsinterval') 'PROTOCOL options 表含 jniopswaitclass/jniopsinterval'
Check ($protocol -match 'jniops\.wait\.ok' -and $protocol -match 'jniops\.wait\.timeout') 'PROTOCOL 事件表含 jniops.wait.ok / jniops.wait.timeout'
# M4 多时刻快照（P0-5 前置能力）：jniopsrepeat/jniopsrepeatcount/jniops.run
Check ($jniopsText -match 'jniops\.run') 'jniops 多时刻快照事件 jniops.run 已实现'
Check ($jniopsText -match 'jniops_repeat_ms' -and $jniopsText -match 'jniops_repeat_count' -and $jniopsText -match 'ss_jniops_sleep_interruptible') 'jniops 同一 attach 内多轮执行，轮间睡眠可被 shutting_down 中断'
Check ($jniopsText -match 'atMs=%lld' -and $jniopsText -match 'run=%d') 'jniops.run 带 index/atMs，jniops.done 带 run 轮号'
Check ($optText -match 'SS_KEY_JNIOPSTREPEAT' -and $optText -match 'SS_KEY_JNIOPSTREPEATCOUNT') 'options 解析 jniopsrepeat/jniopsrepeatcount'
Check ($optText -match '"jniopsrepeat"' -and $optText -match '"jniopsrepeatcount"') 'options 的 repeat key 名与 PROTOCOL 一致'
Check ($optText -match 'opts->jniops_repeat_ms = 0' -and $optText -match 'opts->jniops_repeat_count = 1') 'jniopsRepeat 默认 0（关）、jniopsRepeatCount 默认 1'
Check ($optText -match 'SS_JNIOPS_REPEAT_MIN' -and $optText -match 'SS_JNIOPS_REPEAT_COUNT_MAX') 'jniopsrepeat 范围钳制 100..600000、jniopsRepeatCount 1..64'
Check ($typesText -match 'jniops_repeat_ms' -and $typesText -match 'jniops_repeat_count') 'ss_types 定义 jniopsrepeat/jniopsrepeatcount options 字段'
Check ($protocol -match 'jniopsrepeat' -and $protocol -match 'jniopsrepeatcount') 'PROTOCOL options 表含 jniopsrepeat/jniopsrepeatcount'
Check ($protocol -match 'jniops\.run' -and $protocol -match 'atMs') 'PROTOCOL 事件表/执行模型含 jniops.run（index/atMs 多时刻快照）'

$runJniops = Read-Text 'selftest/run-jniops-selftest.ps1'
if ($null -eq $runJniops) { $runJniops = '' }
$m4Target = Read-Text 'selftest/src/starsword/selftest/M4TargetMain.java'
if ($null -eq $m4Target) { $m4Target = '' }
$m4Box = Read-Text 'selftest/src/starsword/selftest/M4Box.java'
if ($null -eq $m4Box) { $m4Box = '' }
Check ($runJniops -match 'Start-Process') 'JNIOPS 联调用 Start-Process 起外部进程（非 self-attach）'
Check ($runJniops -match 'AttachMain') 'JNIOPS 联调复用 AttachMain 注入 DLL'
Check ($runJniops -match 'jniops=' -and $runJniops -match 'jnioplayat=') 'JNIOPS 联调把 jniops=/jnioplayat= 传给 agent'
Check ($runJniops -match 'jniops\.start' -and $runJniops -match 'jniops\.done') 'JNIOPS 联调断言 jniops.start/jniops.done'
Check ($runJniops -match 'jniops\.op' -and $runJniops -match 'jniops\.op\.fail') 'JNIOPS 联调断言 jniops.op 与 jniops.op.fail'
Check ($runJniops -match 'getstaticfield' -and $runJniops -match 'callinstance') 'JNIOPS 联调覆盖 static/instance 两类操作'
Check ($runJniops -match 'SS_JYMTI JNIOPS SELFTEST OK') 'JNIOPS 脚本输出 SS_JYMTI JNIOPS SELFTEST OK'
Check ($runJniops -match 'jniopswaitclass') 'JNIOPS 联调覆盖等待类用例（jniopswaitclass）'
Check ($runJniops -match 'jniops\.wait\.ok') 'JNIOPS 联调断言 jniops.wait.ok'
Check ($runJniops -match 'jniops\.wait\.timeout') 'JNIOPS 联调断言 jniops.wait.timeout（超时路径）'
Check ($runJniops -match 'jniopsrepeat=' -and $runJniops -match 'jniopsrepeatcount=') 'JNIOPS 联调把 jniopsrepeat=/jniopsrepeatcount= 传给 agent'
Check ($runJniops -match 'jniops\.run' -and $runJniops -match 'atMs') 'JNIOPS 联调断言 jniops.run（index/atMs 多时刻快照）'
Check ($m4Target -match 'READY' -and $m4Target -match 'STATE flag=') 'M4 目标 JVM 打印 READY 与 STATE（供外部断言 JNI 写真的生效）'
Check ($m4Box -match 'getValue' -and $m4Box -match 'setValue') 'M4Box 提供实例字段读写方法'
Check ($selfTestReadmeText -match 'JNIOPS' -and $selfTestReadmeText -match 'jniops') 'selftest/README 说明 JNIOPS 用例与断言'
Check ($selfTestReadmeText -match 'jniopsrepeat' -and $selfTestReadmeText -match 'jniops\.run') 'selftest/README 说明 jniopsrepeat 多时刻快照用例'
Check ($readme -match 'jniopsRepeat' -and $readme -match 'jniopsRepeatCount') 'README 选项表说明 jniopsRepeat/jniopsRepeatCount'

# ===========================================================================
# 11.6 M5 watchdog（常驻 hook 防覆盖）静态契约
# ===========================================================================
$wdText = $cText['ss_watchdog.c']
if ($null -eq $wdText) { $wdText = '' }
$wdHeader = $hText['ss_watchdog.h']
if ($null -eq $wdHeader) { $wdHeader = '' }
$hookText = $cText['ss_hook.c']
if ($null -eq $hookText) { $hookText = '' }

Check (($wdText + $wdHeader) -match 'ss_watchdog_start') 'ss_watchdog 提供 ss_watchdog_start（agent post-init 调用）'
Check ($wdText -match 'RunAgentThread') 'watchdog 用 JVMTI RunAgentThread 起常驻 agent 线程'
Check ($wdText -match 'ss_sleep_ms') 'watchdog 用 ss_sleep_ms 周期睡眠（不持锁）'
Check ($wdText -match 'RetransformClasses') 'watchdog 周期对已补丁类做 RetransformClasses'
Check ($wdText -match 'IsModifiableClass') 'watchdog retransform 前检查 IsModifiableClass'
Check ($wdText -match 'GetLoadedClasses' -and $wdText -match 'GetClassSignature') 'watchdog 用 GetLoadedClasses + GetClassSignature 定位类'
Check ($wdText -notmatch 'SuspendThread|StopThread') 'watchdog 不使用 SuspendThread/StopThread'
Check ($wdText -notmatch 'RedefineClasses\s*\(') 'watchdog 不调用 RedefineClasses'
Check ($wdText -match 'entry->applied') 'watchdog 只对 applied=1（曾成功应用补丁）的条目做重转换'
Check ($wdText -match 'shutting_down') 'watchdog 线程在 VM 退出（shutting_down）时退出'
foreach ($ev in @('watchdog.disabled', 'watchdog.start', 'watchdog.tick', 'watchdog.skip', 'watchdog.done')) {
    Check ($wdText -match ('"' + [regex]::Escape($ev) + '"')) ("watchdog 事件 {0} 已实现" -f $ev)
}
Check ($hookText -match 'patch\.reapply') 'hook 对已补丁类在 retransform 时记 patch.reapply（防覆盖第一层）'
Check ($hookText -match 'patch->applied = 1') 'hook 成功替换时给条目打 applied=1'
Check ($typesText -match 'volatile int applied' -and $typesText -match 'reapply_count') 'ss_patch_entry 含 applied 标记与 reapply_count 计数'
Check ($optText -match 'SS_KEY_WATCHDOG') 'options 解析 watchdog'
Check ($optText -match '"watchdog"') 'options 的 key 名是 watchdog（与 PROTOCOL/脚本一致）'
Check ($optText -match 'opts->watchdog_ms = 0') 'watchdog 默认 0（关闭，不改变旧行为）'
Check ($optText -match 'SS_WATCHDOG_MAX_MS|3600000') 'watchdog 上限钳制到 1 小时'
Check ($cAll -match 'ss_watchdog_start\(g_ss\.jvmti\)') 'agent 在 post-init 阶段启动 watchdog 线程'
Check ($cAll -match 'watchdogMs=%d') 'agent.ready 带 watchdogMs 状态'
Check ($protocol -match '4\.7 常驻 hook 防覆盖') 'PROTOCOL 记录 watchdog 契约（§4.7）'
foreach ($ev in @('watchdog.start', 'watchdog.tick', 'watchdog.done', 'patch.reapply')) {
    Check ($protocol -match [regex]::Escape($ev)) ("PROTOCOL 事件表含 {0}" -f $ev)
}

$runWd = Read-Text 'selftest/run-watchdog-selftest.ps1'
if ($null -eq $runWd) { $runWd = '' }
$tamper = Read-Text 'selftest/src/starsword/selftest/TamperAgent.java'
if ($null -eq $tamper) { $tamper = '' }
$tamperAttach = Read-Text 'selftest/src/starsword/selftest/TamperAttachMain.java'
if ($null -eq $tamperAttach) { $tamperAttach = '' }
$wdTarget = Read-Text 'selftest/src/starsword/selftest/WatchdogTargetMain.java'
if ($null -eq $wdTarget) { $wdTarget = '' }
Check ($runWd -match 'Start-Process') 'WATCHDOG 联调用 Start-Process 起外部进程'
Check ($runWd -match 'AttachMain') 'WATCHDOG 联调复用 AttachMain 注入 DLL'
Check ($runWd -match 'patchdir=' -and $runWd -match 'watchdog=') 'WATCHDOG 联调把 patchdir=/watchdog= 传给 agent'
Check ($runWd -match 'watchdog\.start') 'WATCHDOG 联调断言 watchdog.start'
Check ($runWd -match 'patch\.reapply') 'WATCHDOG 联调断言 patch.reapply（覆盖被顶回）'
Check ($runWd -match 'watchdog\.disabled') 'WATCHDOG 联调覆盖 watchdog 关闭路径（watchdog.disabled）'
Check ($runWd -match 'Can-Retransform-Classes') 'WATCHDOG 联调的 tamper agent jar 声明 Can-Retransform-Classes'
Check ($runWd -match 'SS_JYMTI WATCHDOG SELFTEST OK') 'WATCHDOG 脚本输出 SS_JYMTI WATCHDOG SELFTEST OK'
Check ($tamper -match 'agentmain' -and $tamper -match 'ClassFileTransformer') 'TamperAgent 是 java agent + ClassFileTransformer（模拟对手覆盖）'
Check ($tamper -match 'retransformClasses') 'TamperAgent 用 retransformClasses 触发覆盖'
Check ($tamperAttach -match 'VirtualMachine\.attach' -and $tamperAttach -match 'loadAgent') 'TamperAttachMain 用 Attach API loadAgent 加载 tamper agent'
Check ($wdTarget -match 'READY' -and $wdTarget -match 'STATE GUARD') 'WatchdogTargetMain 打印 READY/RESULT/STATE 供外部断言'
Check ($selfTestReadmeText -match 'WATCHDOG' -and $selfTestReadmeText -match 'patch\.reapply') 'selftest/README 说明 WATCHDOG 用例与 patch.reapply 断言'
# M5 redefine 覆盖路径（2026-12-09 新增）：tamper 用 Instrumentation.redefineClasses 覆盖已补丁方法
Check ($tamper -match 'redefineClasses' -and $tamper -match 'ClassDefinition') 'TamperAgent 用 Instrumentation.redefineClasses 覆盖已补丁类（ClassDefinition）'
Check ($tamper -match 'premain' -and $tamper -match 'agentmain') 'TamperAgent 同时支持 -javaagent 启动期（premain）与 attach（agentmain）两种加载方式'
Check ($tamper -match 'mode=retransform|"retransform"\.equals' -and $tamper -match 'redefine') 'TamperAgent 支持 mode=retransform / mode=redefine 两条覆盖路径'
Check ($tamper -match 'marker' -and $tamper -match 'waitForMarker') 'TamperAgent premain 模式等 marker 文件后再篡改（保证先补丁后覆盖的时序）'
Check ($runWd -match 'mode=redefine') 'WATCHDOG 联调把 mode=redefine 传给 tamper agent'
Check ($runWd -match 'redefine-control' -and $runWd -match 'redefine-on' -and $runWd -match 'redefine-off') 'WATCHDOG 联调含 redefine 控制组 + watchdog 开/关三个用例'
Check ($runWd -match "Injection" -and $runWd -match 'startup' -and $runWd -match 'agentpath') 'WATCHDOG 联调支持 -Injection startup（-agentpath/-javaagent 启动期注入，无需跨进程 attach）'
Check ($runWd -match 'behaviorAfter=' -and $runWd -match 'redefineSupported=true') 'WATCHDOG 联调断言 redefine 真的执行（behaviorBefore/After + redefineSupported）'
Check ($runWd -match 'transient' -and $runWd -match 'patch\.reapply') 'WATCHDOG 联调按实测分支断言 redefine 后 transient revert / 同步 patch.reapply 拦截'
Check ($runWd -match 'Can-Redefine-Classes') 'WATCHDOG 联调的 tamper agent jar 声明 Can-Redefine-Classes'
Check ($selfTestReadmeText -match 'redefine' -and $selfTestReadmeText -match 'redefineClasses') 'selftest/README 说明 redefine 覆盖路径与断言'
Check ($readme -match 'redefineClasses' -and $readme -match 'redefine') 'README 说明 M5 redefine 覆盖路径与实测结论'

# ===========================================================================
# 11.7 M-E 类字节基线 / 周期完整性检测 / 自动恢复 静态契约
# ===========================================================================
$blText = $cText['ss_baseline.c']
if ($null -eq $blText) { $blText = '' }
$blHeader = $hText['ss_baseline.h']
if ($null -eq $blHeader) { $blHeader = '' }
$vfText = $cText['ss_verify.c']
if ($null -eq $vfText) { $vfText = '' }
$vfHeader = $hText['ss_verify.h']
if ($null -eq $vfHeader) { $vfHeader = '' }
$runVf = Read-Text 'selftest/run-verify-selftest.ps1'
if ($null -eq $runVf) { $runVf = '' }

# --- 基线加载（ss_baseline）---
Check (($blText + $blHeader) -match 'ss_baseline_load_dir') 'ss_baseline 提供 ss_baseline_load_dir（agent 初始化期加载）'
Check ($blText -match 'manifest\.tsv') 'ss_baseline 读取 baselineDir/manifest.tsv'
Check ($blText -match 'ss_read_file_all' -and $blText -match 'SS_BASELINE_MAX_BYTES') 'ss_baseline 读取基线整类字节并限制单条上限'
Check ($blText -match 'ss_sha256_hex_of' -and $blText -match 'ss_hex_equal') 'ss_baseline 用 SHA-256 校验基线文件与 manifest 一致'
Check ($blText -match 'baseline\.load\.reject' -and $blText -match 'shaMismatch') '基线条目不可读/指纹不符被拒绝（只跳过不崩）'
Check ($blText -match 'baseline\.limit' -and $blText -match 'SS_MAX_BASELINE_ENTRIES') '基线条目数上限 + baseline.limit'
Check ($blText -match 'ss_baseline_find' -and $blText -match 's_index_slot') 'ss_baseline_find 走 O(1) 哈希索引（hook 热路径可用）'
Check ($blText -match 'ss_baseline_free' -and $blText -match 'free\(') '基线字节在卸载/释放路径 free'
Check (($typesText) -match 'SS_MAX_BASELINE_ENTRIES\s+512') '常量 SS_MAX_BASELINE_ENTRIES=512'
Check ($typesText -match 'typedef struct ss_baseline_entry' -and $typesText -match 'restore_pending' -and $typesText -match 'capture_sha') 'ss_types 定义 ss_baseline_entry（含 restore_pending/capture_sha）'

# --- 周期检测（ss_verify）---
Check (($vfText + $vfHeader) -match 'ss_verify_start') 'ss_verify 提供 ss_verify_start（agent post-init 调用）'
Check ($vfText -match 'RunAgentThread') 'verify 用 JVMTI RunAgentThread 起常驻 agent 线程'
Check ($vfText -match 'ss_sleep_ms') 'verify 用 ss_sleep_ms 周期睡眠（不持锁）'
Check ($vfText -match 'GetLoadedClasses' -and $vfText -match 'GetClassSignature') 'verify 用 GetLoadedClasses + GetClassSignature 定位基线类'
Check ($vfText -match 'GetBytecodes' -and $vfText -match 'GetClassMethods') 'verify 用 GetClassMethods + GetBytecodes 计算方法字节码指纹'
Check ($vfText -match 'ss_vf_fingerprint' -and $vfText -match 'qsort') '方法指纹做排序聚合（与方法返回顺序无关）'
Check ($vfText -match 'verify\.capture') '首次探测捕获运行期基线（verify.capture）'
Check ($vfText -match 'verify\.drift' -and $vfText -match 'verify\.tick' -and $vfText -match 'verify\.error') '检测事件 verify.tick/verify.drift/verify.error 已实现'
Check ($vfText -match 'RetransformClasses' -and $vfText -match 'IsModifiableClass') 'restore 前检查 IsModifiableClass 再 RetransformClasses'
Check ($vfText -match 'restore\.start' -and $vfText -match 'restore\.done' -and $vfText -match 'restore\.fail') '恢复事件 restore.start/restore.done/restore.fail 已实现'
Check ($vfText -match 'restore_pending') 'restore 通过 restore_pending 标记交给 hook 替换'
Check ($vfText -match 'shutting_down') 'verify 线程在 VM 退出（shutting_down）时退出'
Check ($vfText -notmatch 'SuspendThread|StopThread') 'verify 不使用 SuspendThread/StopThread'
Check ($vfText -notmatch 'RedefineClasses\s*\(') 'verify 不调用 RedefineClasses（只用 RetransformClasses）'
Check ($vfText -match 'g_ss_opts\.restore') 'restore=0 时只检测不恢复'

# --- hook 恢复路径 ---
Check ($hookText -match 'ss_baseline_find' -and $hookText -match 'restore_pending') 'hook 在 retransform 回调里命中 restore_pending 的基线类'
Check ($hookText -match 'restore\.apply') 'hook 用基线整类字节替换并记 restore.apply'
Check ($hookText -match 'base->bytes' -and $hookText -match 'Allocate') 'hook 只 Allocate+memcpy 基线字节（不做重活）'
Check ($hookText -match 'patch == NULL') '补丁条目优先（patch 存在时不走基线恢复，避免互顶）'

# --- options / 接线 ---
Check ($optText -match 'SS_KEY_BASELINEDIR' -and $optText -match 'SS_KEY_VERIFY' -and $optText -match 'SS_KEY_RESTORE') 'options 解析 baselinedir/verify/restore'
Check ($optText -match '"baselinedir"' -and $optText -match '"verify"' -and $optText -match '"restore"') 'options key 名 baselinedir/verify/restore 与 PROTOCOL/脚本一致'
Check ($optText -match 'opts->verify_ms = 0' -and $optText -match 'opts->restore = 1') 'verify 默认 0（关）、restore 默认 1'
Check ($optText -match 'SS_VERIFY_MIN_MS' -and $optText -match 'SS_VERIFY_MAX_MS') 'verify 范围钳制 500..3600000'
Check ($typesText -match 'baseline_dir' -and $typesText -match 'verify_ms' -and $typesText -match 'int  restore') 'ss_types 定义 baseline_dir/verify_ms/restore options 字段'
Check ($cAll -match 'ss_baseline_load_dir\(g_ss_opts\.baseline_dir\)') 'agent 初始化期加载 baselineDir'
Check ($cAll -match 'ss_verify_start\(g_ss\.jvmti\)') 'agent 在 post-init 阶段启动 verify 线程'
Check ($cAll -match 'ss_baseline_free\(\)') 'agent 在卸载路径释放基线字节'
Check ($cAll -match 'baselineEntries=%d' -and $cAll -match 'verifyMs=%d') 'agent.ready 带 baselineEntries/verifyMs/restore 状态'
Check ($cAll -match 'baseline_entries' -and $typesText -match 'verify_drifts' -and $typesText -match 'restore_applied') 'ss_agent_state 含 M-E 计数器'

# --- selftest 脚本 ---
Check ($runVf -match 'Start-Process') 'VERIFY 联调用 Start-Process 起外部进程'
Check ($runVf -match 'baselineDir|baseline\$|baseline\\' -and $runVf -match 'manifest\.tsv') 'VERIFY 联调生成 baselineDir/manifest.tsv'
Check ($runVf -match 'baselinedir=' -and $runVf -match 'verify=' -and $runVf -match 'restore=') 'VERIFY 联调把 baselinedir=/verify=/restore= 传给 agent'
Check ($runVf -match 'verify\.drift') 'VERIFY 联调断言 verify.drift'
Check ($runVf -match 'restore\.done' -and $runVf -match 'restore\.apply') 'VERIFY 联调断言 restore.done/restore.apply'
Check ($runVf -match 'verify-on' -and $runVf -match 'drift-no-restore' -and $runVf -match 'verify-off' -and $runVf -match 'no-baseline') 'VERIFY 联调含 恢复/只检测/关闭检测/无基线 四组用例'
Check ($runVf -match 'Can-Retransform-Classes') 'VERIFY 联调的 tamper agent jar 声明 Can-Retransform-Classes'
Check ($runVf -match "Injection" -and $runVf -match 'startup' -and $runVf -match 'agentpath') 'VERIFY 联调支持 -Injection startup（-agentpath/-javaagent 启动期注入）'
Check ($runVf -match 'SS_JYMTI VERIFY SELFTEST OK') 'VERIFY 脚本输出 SS_JYMTI VERIFY SELFTEST OK'
Check ($runVf -match 'mode=retransform') 'VERIFY 联调复用 TamperAgent 的 mode=retransform 覆盖路径'

# --- 文档契约 ---
Check ($protocol -match '4\.8 类字节基线') 'PROTOCOL 记录 M-E 契约（§4.8）'
foreach ($ev in @('baseline.load', 'baseline.done', 'verify.start', 'verify.capture', 'verify.tick', 'verify.drift', 'verify.error', 'restore.start', 'restore.apply', 'restore.done', 'restore.fail')) {
    Check ($protocol -match [regex]::Escape($ev)) ("PROTOCOL 事件表含 {0}" -f $ev)
}
Check ($readme -match 'M-E' -and $readme -match 'baselineDir' -and $readme -match 'verify\.capture' -and $readme -match 'restore\.done') 'README 说明 M-E（baselineDir/verify/restore）'
Check ($readme -match 'SS_JYMTI VERIFY SELFTEST OK') 'README 说明 VERIFY 真实联调期望输出'
Check ($readme -match '11\.8 M-E') 'README 有 M-E 专门章节（§11.8）'
Check ($selfTestReadmeText -match 'M-E' -and $selfTestReadmeText -match 'verify\.drift' -and $selfTestReadmeText -match 'restore\.done') 'selftest/README 说明 M-E 用例与断言'

# ===========================================================================
# 11.9 M-E-b 结构/事件不变量周期检测 静态契约
# ===========================================================================
$invText = $cText['ss_invariant.c']
if ($null -eq $invText) { $invText = '' }
$invHeader = $hText['ss_invariant.h']
if ($null -eq $invHeader) { $invHeader = '' }
$runInv = Read-Text 'selftest/run-invariant-selftest.ps1'
if ($null -eq $runInv) { $runInv = '' }
$invTarget = Read-Text 'selftest/src/starsword/selftest/inv/InvariantTargetMain.java'
if ($null -eq $invTarget) { $invTarget = '' }
$invHolder = Read-Text 'selftest/src/starsword/selftest/inv/Holder.java'
if ($null -eq $invHolder) { $invHolder = '' }

# --- 模块与 options ---
Check (($invText + $invHeader) -match 'ss_invariant_init') 'ss_invariant 提供 ss_invariant_init（初始化期加载）'
Check (($invText + $invHeader) -match 'ss_invariant_start') 'ss_invariant 提供 ss_invariant_start（agent post-init 调用）'
Check (($invText + $invHeader) -match 'ss_invariant_done') 'ss_invariant 提供 ss_invariant_done（卸载汇总）'
Check ($optText -match 'SS_KEY_INVARIANTS' -and $optText -match 'SS_KEY_INVARIANTMS') 'options 解析 invariants/invariantms'
Check ($optText -match '"invariants"' -and $optText -match '"invariantms"') 'options key 名 invariants/invariantms 与 PROTOCOL/脚本一致'
Check ($optText -match 'opts->invariant_ms = SS_INVARIANT_DEFAULT_MS') 'invariantms 默认 2000ms（SS_INVARIANT_DEFAULT_MS）'
Check ($optText -match 'SS_INVARIANT_MIN_MS' -and $optText -match 'SS_INVARIANT_MAX_MS') 'invariantms 范围钳制 500..3600000'
Check ($typesText -match 'invariants_file' -and $typesText -match 'invariant_ms') 'ss_types 定义 invariants_file/invariant_ms options 字段'
Check ($typesText -match 'SS_INVARIANT_MAX_ENTRIES' -and $typesText -match 'SS_INVARIANT_MAX_REFS') 'ss_types 定义不变量条目/ref 表上限'
Check ($cAll -match 'ss_invariant_init\(g_ss_opts\.invariants_file\)') 'agent 初始化期加载 invariants 文件'
Check ($cAll -match 'ss_invariant_start\(g_ss\.jvmti\)') 'agent 在 post-init 阶段启动 invariant 线程'
Check ($cAll -match 'ss_invariant_done\(\)') 'agent 在卸载路径汇总 invariant 计数'
Check ($cAll -match 'invariantEntries=%d' -and $cAll -match 'invariantMs=%d') 'agent.ready 带 invariantEntries/invariantMs 状态'
Check ($typesText -match 'invariant_rounds' -and $typesText -match 'invariant_drifts' -and $typesText -match 'invariant_thread_started') 'ss_agent_state 含 M-E-b 计数器'

# --- 文件解析 / probe / matcher ---
Check ($invText -match 'invariant\.config' -and $invText -match 'invariant\.limit') '不变量文件解析事件 invariant.config/invariant.limit 已实现'
Check ($invText -match 'save_alias' -and $invText -match '"save"' -and $invText -match '"ref:"') 'probe 支持 save=<别名> / ref:<别名> 跨行引用'
Check ($invText -match 'getstaticfield' -and $invText -match 'getinstancefield' -and $invText -match 'callstatic' -and $invText -match 'callinstance') 'probe 复用 §4.6 的四类只读 op'
Check ($invText -match 'set\*|badProbe') '写操作/非法 probe 记 badProbe（只读探测）'
foreach ($m in @('equals', 'notequals', 'contains', 'notcontains', 'present', 'absent', 'regex')) {
    Check ($invText -match ('"' + $m + '"')) ("matcher 支持 {0}" -f $m)
}
Check ($invText -match 'ss_inv_regex' -and $invText -match 'cls_start' -and $invText -match '\\d') 'regex matcher 实现受限正则（字面量/量词/字符类/\\d 等）'
Check ($invText -match 'SS_INV_M_EQUALS' -and $invText -match 'SS_INV_M_NOT_EQUALS') 'NOT_* matcher 与正向 matcher 分离（避免递归取反）'
Check ($invText -match 'object:%s' -and $invText -match 'string:%s' -and $invText -match '"null"') 'actual 值编码与 §4.6 一致（object:/string:/null）'
Check ($invText -match 'GetLoadedClasses' -and $invText -match 'GetClassSignature') 'invariant 用 GetLoadedClasses + GetClassSignature 找类'
Check ($invText -match 'PushLocalFrame' -and $invText -match 'PopLocalFrame') '当轮对象引用用 JNI 局部引用帧管理'
Check ($invText -match 'ExceptionClear' -or $invText -match 'ss_inv_capture_exception') 'JNI 异常一律捕获清除（不崩 JVM）'
Check ($invText -match 'invariant\.error' -and $invText -match 'notFound' -and $invText -match 'refInvalid' -and $invText -match 'badProbe') 'invariant.error 覆盖 notFound/refInvalid/badProbe 等原因'

# --- 线程 / 事件 / 刷新策略 ---
Check ($invText -match 'RunAgentThread') 'invariant 用 JVMTI RunAgentThread 起常驻 agent 线程'
Check ($invText -match 'ss_sleep_ms') 'invariant 周期睡眠（不持锁）'
Check ($invText -match 'shutting_down') 'invariant 线程在 VM 退出（shutting_down）时退出'
Check ($invText -notmatch 'SuspendThread|StopThread|RedefineClasses\s*\(') 'invariant 不使用 SuspendThread/StopThread/RedefineClasses'
foreach ($ev in @('invariant.disabled', 'invariant.start', 'invariant.tick', 'invariant.drift', 'invariant.recovered', 'invariant.error', 'invariant.done')) {
    Check ($invText -match ('"' + [regex]::Escape($ev) + '"')) ("不变量事件 {0} 已实现" -f $ev)
}
Check ($invText -match 'invariant\.tick' -and $invText -match 'hookCallbacks=%lld' -and $invText -match 'patchApplies=%lld' -and $invText -match 'watchdogTicks=%lld') 'invariant.tick 带健康计数器（hookCallbacks/patchApplies/watchdogTicks）'
Check ($invText -match 'SS_INV_ST_DRIFT' -and $invText -match 'e->state != SS_INV_ST_DRIFT') 'drift 只在状态翻转时记（避免每轮刷屏）'
Check ($invText -match 'prev_actual' -and $invText -match 'prevActual=%s') 'drift/recovered 报告 prevActual（上一轮实际值）'
Check ($invText -match 'g_ss_opts\.invariant_ms') '线程周期来自 invariantms option'

# --- selftest 脚本 / 夹具 ---
Check ($runInv -match 'Start-Process') 'INVARIANT 联调用 Start-Process 起外部进程'
Check ($runInv -match 'invariants=' -and $runInv -match 'invariantms=') 'INVARIANT 联调把 invariants=/invariantms= 传给 agent'
Check ($runInv -match 'invariant\.drift' -and $runInv -match 'invariant\.recovered') 'INVARIANT 联调断言 drift 与 recovered'
Check ($runInv -match 'invariant\.error' -and $runInv -match 'reason=notFound') 'INVARIANT 联调断言 error（不存在成员）'
Check ($runInv -match 'invariant\.disabled' -and $runInv -match 'noFile' -and $runInv -match 'badFile') 'INVARIANT 联调断言 off/badFile 关闭路径'
Check ($runInv -match 'invariant\.tick' -and $runInv -match 'hookCallbacks=' -and $runInv -match 'watchdogTicks=') 'INVARIANT 联调断言 tick 健康计数器'
Check ($runInv -match 'SS_JYMTI INVARIANT SELFTEST OK') 'INVARIANT 脚本输出 SS_JYMTI INVARIANT SELFTEST OK'
Check ($runInv -match 'Injection' -and $runInv -match 'startup' -and $runInv -match 'agentpath') 'INVARIANT 联调支持 -Injection startup（-agentpath 启动期注入）'
Check ($runInv -match 'MUTATED' -and $runInv -match 'RESTORED' -and $runInv -match 'BASELINE') 'INVARIANT 联调有目标侧 BASELINE/MUTATED/RESTORED 断言'
Check ($invTarget -match 'BASELINE' -and $invTarget -match 'MUTATED' -and $invTarget -match 'RESTORED' -and $invTarget -match 'STATE ') 'InvariantTargetMain 打印 BASELINE/STATE/MUTATED/RESTORED'
Check ($invHolder -match 'marker' -and $invHolder -match 'map' -and $invHolder -match 'counter') 'Holder 夹具含 marker/map/counter 三个不变量目标'
Check ($runInv -match "'ok'" -and $runInv -match "'drift'" -and $runInv -match "'error'" -and $runInv -match "'off'" -and $runInv -match 'badfile') 'INVARIANT 联调含 ok/drift/error/off/badfile 用例'

# --- 文档契约 ---
Check ($protocol -match '4\.9 结构/事件不变量') 'PROTOCOL 记录 M-E-b 契约（§4.9）'
Check ($protocol -match 'invariants' -and $protocol -match 'invariantms') 'PROTOCOL options 表含 invariants/invariantms'
foreach ($ev in @('invariant.disabled', 'invariant.start', 'invariant.tick', 'invariant.drift', 'invariant.recovered', 'invariant.error', 'invariant.done')) {
    Check ($protocol -match [regex]::Escape($ev)) ("PROTOCOL 事件表含 {0}" -f $ev)
}
Check ($readme -match 'M-E-b' -and $readme -match 'invariants' -and $readme -match 'invariant\.drift' -and $readme -match 'invariant\.recovered') 'README 说明 M-E-b（invariants/invariantms/事件）'
Check ($readme -match '11\.9 M-E-b') 'README 有 M-E-b 专门章节（§11.9）'
Check ($readme -match 'SS_JYMTI INVARIANT SELFTEST OK') 'README 说明 INVARIANT 真实联调期望输出'
Check ($selfTestReadmeText -match 'M-E-b' -and $selfTestReadmeText -match 'invariant\.drift' -and $selfTestReadmeText -match 'invariant\.recovered') 'selftest/README 说明 M-E-b 用例与断言'

# ===========================================================================
# 11.10 M-E-c 不变量 drift 自动恢复 静态契约
# ===========================================================================
Check ($optText -match 'SS_KEY_INVARIANTRESTORE' -and $optText -match 'SS_KEY_INVARIANTRESTOREMAX') 'options 解析 invariantrestore/invariantrestoremax'
Check ($optText -match '"invariantrestore"' -and $optText -match '"invariantrestoremax"') 'options key 名 invariantrestore/invariantrestoremax 与 PROTOCOL/脚本一致'
Check ($optText -match 'opts->invariant_restore = 1') 'invariantrestore 默认 1（有 restore 列即自动恢复）'
Check ($optText -match 'opts->invariant_restore_max = SS_INVARIANT_RESTORE_DEFAULT_MAX') 'invariantrestoremax 默认 3（SS_INVARIANT_RESTORE_DEFAULT_MAX）'
Check ($optText -match 'SS_INVARIANT_RESTORE_MAX_LIMIT') 'invariantrestoremax 上限钳制到 SS_INVARIANT_RESTORE_MAX_LIMIT'
Check ($typesText -match 'invariant_restore' -and $typesText -match 'invariant_restore_max') 'ss_types 定义 invariant_restore/invariant_restore_max options 字段'
Check ($typesText -match 'SS_INVARIANT_MAX_RESTORE_ACTIONS' -and $typesText -match 'SS_INVARIANT_RESTORE_FAIL_STREAK' -and $typesText -match 'SS_INVARIANT_RESTORE_SPEC_LEN') 'ss_types 定义 restore 动作数/连续失败/文本上限常量'
Check ($typesText -match 'invariant_restore_attempts' -and $typesText -match 'invariant_restore_ok' -and $typesText -match 'invariant_restore_limits') 'ss_agent_state 含 M-E-c 恢复计数器'

# --- restore spec 解析 / 基线捕获 ---
Check ($invText -match 'typedef struct ss_inv_restore_action' -and $invText -match 'SS_INV_OP_SET_STATIC_FIELD' -and $invText -match 'SS_INV_OP_SET_INSTANCE_FIELD') 'ss_invariant 定义 restore 动作结构（含 set* op）'
Check ($invText -match 'ss_inv_parse_restore_action') 'ss_invariant 提供 restore spec 解析'
Check ($invText -match '"setstaticfield"' -and $invText -match '"setinstancefield"' -and $invText -match '"callstatic"' -and $invText -match '"callinstance"') 'restore spec 支持 set*/call* 四类写动作'
Check ($invText -match '"baseline"' -and $invText -match 'arg_baseline_mask') 'restore spec 支持 value=baseline / aN=baseline'
Check ($invText -match 'ss_inv_is_restore_op' -and $invText -match 'col5') '第 5 列若以恢复 op 名开头则视为 restore（向后兼容旧 5 列）'
Check ($invText -match 'char \*fields\[6\]' -and $invText -match 'restore_spec') '不变量文件解析支持第 6 列 restore'
Check ($invText -match "== '\|'") 'restore 多动作支持 | 分隔（避免 descriptor 里的分号被误切）'
Check ($invText -match 'ss_inv_parse_scalar_baseline' -and $invText -match 'baseline_repr') '标量基线以 typed repr 保存并在恢复时解析'
Check ($invText -match 'baseline_global' -and $invText -match 'NewGlobalRef') '对象/字符串基线以 JNI 全局引用保存'
Check ($invText -match 'baseline_captured' -and $invText -match '!e->baseline_captured') '基线只在首次成功求值时捕获一次'
Check ($invText -match '"invariant\.baseline"') '基线捕获事件 invariant.baseline 已实现'
Check ($invText -match 'invariant_baselines') '基线捕获计入 g_ss 计数'

# --- 恢复执行 / 复探 / 上限 ---
Check ($invText -match 'ss_inv_apply_restore') 'ss_invariant 提供 restore 动作执行（异常隔离）'
Check ($invText -match 'ss_inv_action_value' -and $invText -match 'ss_inv_vt_assignable' -and $invText -match 'badBaseline') 'baseline 值类型兼容性检查（badBaseline）'
Check ($invText -match '"invariant\.restore"' -and $invText -match 'before=%s after=%s baseline=%s') '恢复事件 invariant.restore 带 before/after/baseline'
Check ($invText -match 'ss_inv_try_restore' -and $invText -match 'ss_inv_eval\(ctx, e, after') '恢复后立即复探同一 probe（ss_inv_eval）'
Check ($invText -match '"invariant\.restore\.fail"') '恢复动作失败事件 invariant.restore.fail 已实现'
Check ($invText -match '"invariant\.restore\.limit"' -and $invText -match 'maxAttempts' -and $invText -match 'consecutiveFailures') '恢复上限事件 invariant.restore.limit（次数/连续失败）'
Check ($invText -match 'invariant_restore_max > 0' -and $invText -match 'restore_attempts >= g_ss_opts\.invariant_restore_max') '恢复次数受 invariantrestoremax 约束（0 = 不恢复）'
Check ($invText -match 'SS_INVARIANT_RESTORE_FAIL_STREAK' -and $invText -match 'restore_fail_streak') '连续失败达到阈值停止该行恢复'
Check ($invText -match 'g_ss_opts\.invariant_restore' -and $invText -match 'e->restore_action_count > 0') '只有声明 restore 且全局开启时才尝试恢复'
Check ($invText -match 'g_ss\.shutting_down' -and $invText -notmatch 'SuspendThread|StopThread') '恢复路径在 VM 退出时静默且不使用 SuspendThread/StopThread'
Check ($invText -match '"invariant\.done"' -and $invText -match 'restoreAttempts=%lld') 'invariant.done 汇总恢复计数'
Check ($invText -match 'ss_invariant_free' -and $invText -match 'DeleteGlobalRef') 'ss_invariant_free 释放基线全局引用'
Check ($cAll -match 'ss_invariant_free\(\)') 'agent 卸载路径调用 ss_invariant_free'
Check ($cAll -match 'invariantRestore=%d' -and $cAll -match 'invariantRestoreMax=%d') 'agent.ready/options.parse 带 M-E-c 配置字段'

# --- selftest 脚本 / 夹具（M-E-c 用例）---
Check ($runInv -match 'Invoke-RestoreCase') 'INVARIANT 联调有 M-E-c 恢复用例函数'
Check ($runInv -match 'value=baseline' -and $runInv -match 'restore\.tsv') 'INVARIANT 联调生成 value=baseline 恢复声明'
Check ($runInv -match "'restore-ok'" -and $runInv -match "'restore-collection'" -and $runInv -match "'restore-disabled'" -and $runInv -match "'restore-limit'" -and $runInv -match "'restore-badspec'") 'INVARIANT 联调含 5 组 M-E-c 用例'
Check ($runInv -match 'invariant\.baseline' -and $runInv -match 'invariant\.restore ok=1' -and $runInv -match 'invariant\.restore\.limit') 'INVARIANT 联调断言 baseline/restore/limit 事件'
Check ($runInv -match 'invariantrestore=' -and $runInv -match 'invariantrestoremax=') 'INVARIANT 联调把 invariantrestore=/invariantrestoremax= 传给 agent'
Check ($runInv -match '-RestoreFlag 0' -and $runInv -match '-RestoreMax 1') 'INVARIANT 联调覆盖 restore-disabled/-limit 参数'
Check ($runInv -match 'REPLACED' -and $runInv -match 'go\.replace') 'INVARIANT 联调用 go.replace 制造整只引用替换'
Check ($runInv -match 'no RESTORED|never reverted|RESTORED 行') 'INVARIANT 联调证明目标自身未还原（恢复是 native 侧做的）'
Check ($runInv -match 'LinkedHashMap' -and $runInv -match 'after=object:java\.util\.LinkedHashMap') 'INVARIANT 联调断言整只 map 引用恢复后的运行时类'
Check ($invTarget -match 'REPLACED' -and $invTarget -match 'go\.replace' -and $invTarget -match 'HashMap') 'InvariantTargetMain 支持 replace 变体（整只 map 引用替换）'
Check ($invHolder -match 'LinkedHashMap' -and $invHolder -match 'Map<String, Object> map') 'Holder.map 声明为 Map 且初值 LinkedHashMap（可观察整只引用替换）'
Check ($runInv -match 'SS_JYMTI INVARIANT SELFTEST OK') 'INVARIANT 脚本输出包含 M-E-c 用例的 OK 行'

# --- 文档契约（M-E-c）---
Check ($protocol -match 'restore 动作（M-E-c' -or $protocol -match 'restore 动作') 'PROTOCOL §4.9 记录 M-E-c restore 动作契约'
Check ($protocol -match 'invariantrestore' -and $protocol -match 'invariantrestoremax') 'PROTOCOL options 表含 invariantrestore/invariantrestoremax'
Check ($protocol -match 'invariant\.baseline' -and $protocol -match 'invariant\.restore\.limit' -and $protocol -match 'invariant\.restore\.fail') 'PROTOCOL 事件表含 M-E-c 新事件'
Check ($protocol -match 'value=baseline' -and $protocol -match '首次成功探测') 'PROTOCOL 说明 value=baseline 语义'
Check ($readme -match '11\.9\.1 M-E-c' -and $readme -match 'invariant\.baseline' -and $readme -match 'invariant\.restore') 'README 说明 M-E-c 自动恢复（§11.9.1）'
Check ($readme -match 'invariantrestoremax' -and $readme -match 'invariant\.restore\.limit') 'README 说明恢复上限与 restore.limit'
Check ($readme -match '153 项' -or $readme -match '153') 'README 记录 INVARIANT 联调实测项数'
Check ($selfTestReadmeText -match 'M-E-c' -and $selfTestReadmeText -match 'invariant\.restore' -and $selfTestReadmeText -match 'restore-collection') 'selftest/README 说明 M-E-c 恢复用例'
Check ($selfTestReadmeText -match '153 项' -or $selfTestReadmeText -match '153') 'selftest/README 记录实测项数'

# ===========================================================================
# 汇总
# ===========================================================================
Write-Host ''
if ($script:Failures.Count -eq 0) {
    Write-Host ("自检通过：{0} 项检查，0 项失败。" -f $script:Checks) -ForegroundColor Green
    Write-Host '提示：本自检不编译不运行；真实构建与联调见 README §13（工具链脚本 / selftest/*.ps1）。'
    Write-Host 'SS_JYMTI SELFCHECK OK'
    exit 0
} else {
    Write-Host ("自检失败：{0} 项检查，{1} 项失败：" -f $script:Checks, $script:Failures.Count) -ForegroundColor Red
    foreach ($f in $script:Failures) { Write-Host ("  - {0}" -f $f) -ForegroundColor Red }
    Write-Host 'SS_JYMTI SELFCHECK FAIL'
    exit 1
}
