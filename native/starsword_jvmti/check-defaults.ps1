# ---------------------------------------------------------------------------
# check-defaults.ps1 — A6：默认值同源检查（ss_options.c <-> PROTOCOL.md）
#
# 目的（来自 echoes_of_legend 拆解 A6）：同一个开关的默认值可能同时存在于
#   1) C 侧初值（src/ss_options.c 的 ss_options_defaults()，**唯一事实来源**）
#   2) 文档（PROTOCOL.md §2.2 的"默认值"列）
#   3) Java 侧覆盖（agent 传给 native 的 options）
# 三处一旦不一致，"看文档"与"看代码"会得出相反结论。本脚本对 1) 与 2) 做**双向**断言：
#   * C 有而文档没有  -> 失败（新增开关没写进协议，解析器/运行者看不到）
#   * 文档有而 C 没有  -> 失败（文档描述了不存在的开关）
#   * 两边都有但值不等 -> 失败（同一开关两个初值）
# Java 侧只展示、不断言（Java 覆盖是合法设计：不同组件同名开关语义不同）。
#
# 约束：纯 PowerShell + 正则；不编译、不联网、不读注册表、不启动任何进程。
# 通过：最后一行 SS_JYMTI DEFAULTS OK，退出码 0
# 失败：输出不一致表格与 SS_JYMTI DEFAULTS FAIL，退出码 1
#
# 用法：
#   powershell -ExecutionPolicy Bypass -File native\starsword_jvmti\check-defaults.ps1
#
# ---- 明确排除项（不是"漏检"，是这里本来就没有"运行期默认值"可对） ----------
#   * ss_options 的 truncated_count / unknown_count / duplicate_count /
#     unknown_keys[] / duplicate_keys[]：解析过程的内部计数器，不是 option，
#     PROTOCOL 不应有同名 key（它们只在 options.truncated / options.unknown /
#     options.duplicate 日志里出现）。
#   * 本 agent 没有"纯输出型、无默认值"的 option：log/dumpdir 等虽然只影响输出，
#     但它们都有明确初值（见 PROTOCOL 表），因此全部纳入比对，不做例外。
#   * Java 侧的同名开关（watchdog/watchdogprobe）语义不同（java agent 的重试周期
#     vs native 的 retransform 周期），只展示不比对，见脚本末尾。
# ---------------------------------------------------------------------------
[CmdletBinding()]
param()

$ErrorActionPreference = 'Stop'

$script:Root = Split-Path -Parent $MyInvocation.MyCommand.Path
$script:RepoRoot = Split-Path -Parent (Split-Path -Parent $script:Root)
$script:Failures = New-Object System.Collections.ArrayList
$script:Checked = 0

function Write-Ok([string]$msg) {
    $script:Checked++
    Write-Host ("[ ok ] {0}" -f $msg)
}

function Add-Failure([string]$msg) {
    $script:Checked++
    [void]$script:Failures.Add($msg)
}

# ---- 1) C 字段 -> PROTOCOL key（这张表是"结构对账表"，不是默认值来源）------
# 新增 option 时必须同时：在 ss_options 里加字段、在 ss_options_defaults 里给初值、
# 在本表加一行、在 PROTOCOL §2.2 加一行。少任何一处，本脚本都会失败。
$script:FieldToKey = [ordered]@{
    'log_path'              = 'log'
    'log_level'             = 'loglevel'
    'patch_dir'             = 'patchdir'
    'hollow_dir'            = 'hollowdir'
    'prefix_count'          = 'sampleprefixes'
    'retransform_count'     = 'retransform'
    'dump_dir'              = 'dumpdir'
    'dump_class_count'      = 'dumpclasses'
    'dump_max_per_class'    = 'maxdumpclass'
    'dump_max_files'        = 'maxdumpfiles'
    'max_per_class'         = 'maxperclass'
    'max_total'             = 'maxtotal'
    'selftest'              = 'selftest'
    'check_class_count'     = 'checkclasses'
    'check_delay'           = 'checkdelay'
    'jniops_file'           = 'jniops'
    'jniops_delay'          = 'jnioplayat'
    'jniops_wait_class_count' = 'jniopswaitclass'
    'jniops_tries'          = 'jniopstries'
    'jniops_interval'       = 'jniopsinterval'
    'jniops_repeat_ms'      = 'jniopsrepeat'
    'jniops_repeat_count'   = 'jniopsrepeatcount'
    'watchdog_ms'           = 'watchdog'
    'baseline_dir'          = 'baselinedir'
    'verify_ms'             = 'verify'
    'restore'               = 'restore'
    'invariants_file'       = 'invariants'
    'invariant_ms'          = 'invariantms'
    'invariant_restore'     = 'invariantrestore'
    'invariant_restore_max' = 'invariantrestoremax'
    'fieldwatch_count'      = 'fieldwatch'
    'field_guard'           = 'fieldguard'
    'field_report'          = 'fieldreport'
    'fieldwatch_ms'         = 'fieldwatchms'
    'field_backup'          = 'fieldbackup'
    'field_backup_ms'       = 'fieldbackupms'
    'tick_method'           = 'tickmethod'
    'tick_thread'           = 'tickthread'
    'tick_bridge'           = 'tickbridge'
    'tick_ms'               = 'tickms'
    'snapshot'              = 'snapshot'
    'snapshottest'          = 'snapshottest'
    'tablewatch_ms'         = 'tablewatch'
    'apply_dump'            = 'applydump'
    'apply_dump_poll_ms'    = 'applydumppoll'
    'attachguard'           = 'attachguard'
    'attachguard_wait_ms'   = 'attachguardwait'
    'attachguard_status_path' = 'attachguardstatus'
    'attachguard_trust_path' = 'attachguard.trust'
    'attachguard_ready_path' = 'attachguardready'
    'attachguard_ready_wait_ms' = 'attachguardreadywait'
    'attachguard_source'    = 'attachguardsource'
    'attachguard_key'       = 'sskey'
    'attachguard_key_file'  = 'sskeyfile'
}

# 列表型 option：C 侧用 <field>_count = 0 表示"默认空列表"，
# 与文档的"空（...）"是同一个语义，比较前统一归一成空串。
$script:ListOptionKeys = @(
    'sampleprefixes', 'retransform', 'dumpclasses', 'checkclasses',
    'jniopswaitclass', 'fieldwatch'
)

# 枚举型默认值的文本别名（ss_types.h 的 ss_level 顺序；改枚举时同步这里）。
# 这是本脚本唯一"人工语义映射"，其余全部从源码/文档正则提取。
$script:EnumAliases = @{
    'SS_LEVEL_ERROR' = 'error'
    'SS_LEVEL_WARN'  = 'warn'
    'SS_LEVEL_INFO'  = 'info'
    'SS_LEVEL_DEBUG' = 'debug'
    'SS_ATTACHGUARD_OFF'   = 'off'
    'SS_ATTACHGUARD_AUDIT' = 'audit'
    'SS_ATTACHGUARD_LOG'   = 'log'
    'SS_ATTACHGUARD_BLOCK' = 'block'
}

function Read-Utf8([string]$path) {
    if (-not (Test-Path -LiteralPath $path)) { return $null }
    return [System.IO.File]::ReadAllText($path, [System.Text.Encoding]::UTF8)
}

function Normalize-Value([string]$value) {
    if ($null -eq $value) { return @{ kind = 'empty'; text = '' } }
    $t = $value.Trim()
    $t = $t.Trim('`').Trim()
    $t = $t -replace '\*\*', ''
    if ($t -eq '') { return @{ kind = 'empty'; text = '' } }
    if ($t -match '(?i)^(?:true|on|yes)$') { return @{ kind = 'num'; text = '1' } }
    if ($t -match '(?i)^(?:false|off|no)$') { return @{ kind = 'num'; text = '0' } }
    if ($t -match '^0[xX]([0-9a-fA-F]+)$') {
        return @{ kind = 'num'; text = ([Convert]::ToInt64($Matches[1], 16)).ToString() }
    }
    # 带单位后缀（5000 / 5000ms / 30s / 30 seconds）视为同值
    if ($t -match '^(-?\d+)\s*(?:ms|s|sec|secs|second|seconds)?$') {
        return @{ kind = 'num'; text = ([int64]$Matches[1]).ToString() }
    }
    return @{ kind = 'str'; text = $t.ToLowerInvariant() }
}

function Test-SameValue([string]$cValue, [string]$docValue) {
    $a = Normalize-Value $cValue
    $b = Normalize-Value $docValue
    if ($a.kind -eq 'empty' -and $b.kind -eq 'empty') { return $true }
    if ($a.kind -ne $b.kind) { return $false }
    return ($a.text -ceq $b.text)
}

# ---------------------------------------------------------------------------
# 2) 读取 C 事实：ss_options_defaults() 里的 opts-><name> 赋值
# ---------------------------------------------------------------------------
$optionsPath = Join-Path $script:Root 'src\ss_options.c'
$optionsText = Read-Utf8 $optionsPath
if ($null -eq $optionsText) {
    Write-Host ("[FAIL] 找不到 C 事实来源：{0}" -f $optionsPath) -ForegroundColor Red
    Write-Host 'SS_JYMTI DEFAULTS FAIL'
    exit 1
}

$defaultsMatch = [regex]::Match($optionsText,
    '(?s)void\s+ss_options_defaults\s*\(\s*ss_options\s*\*opts\s*\)\s*\{(?<body>.*?)\r?\n\}')
if (-not $defaultsMatch.Success) {
    Write-Host '[FAIL] 无法定位 ss_options_defaults()（默认值的唯一事实来源）' -ForegroundColor Red
    Write-Host 'SS_JYMTI DEFAULTS FAIL'
    exit 1
}
$defaultsBody = $defaultsMatch.Groups['body'].Value

# 宏常量：#define SS_XXX_NNN <十进制>；扫 src 下所有 .h/.c（定义可在 ss_types.h 里）
$macroTable = @{}
foreach ($f in @(Get-ChildItem -LiteralPath (Join-Path $script:Root 'src') -File)) {
    if ($f.Extension -notin @('.h', '.c')) { continue }
    $text = Read-Utf8 $f.FullName
    if ($null -eq $text) { continue }
    foreach ($m in [regex]::Matches($text, '(?m)^\s*#define\s+(SS_[A-Z0-9_]+)\s+(?<v>[0-9]+)\b')) {
        $macroTable[$m.Groups[1].Value] = [int64]$m.Groups['v'].Value
    }
}

$cFacts = [ordered]@{}
# 2.1 字符串字段：ss_strlcpy(opts->x, "...", ...)
foreach ($m in [regex]::Matches($defaultsBody, 'ss_strlcpy\(\s*opts->(?<f>[a-z0-9_]+)\s*,\s*"(?<v>[^"]*)"')) {
    $cFacts[$m.Groups['f'].Value] = $m.Groups['v'].Value
}
# 2.2 空字符串字段：opts->x[0] = '\0';（C 里用两字符转义表示空串）
foreach ($m in [regex]::Matches($defaultsBody, 'opts->(?<f>[a-z0-9_]+)\[0\]\s*=\s*''[\\]?0''\s*;')) {
    if (-not $cFacts.Contains($m.Groups['f'].Value)) { $cFacts[$m.Groups['f'].Value] = '' }
}
# 2.3 标量字段：opts->x = <expr>;
$unresolved = @()
foreach ($m in [regex]::Matches($defaultsBody, 'opts->(?<f>[a-z0-9_]+)\s*=\s*(?<v>[^;]+);')) {
    $field = $m.Groups['f'].Value
    if ($cFacts.Contains($field)) { continue }
    $expr = $m.Groups['v'].Value.Trim()
    while ($expr.StartsWith('(') -and $expr.EndsWith(')')) { $expr = $expr.Substring(1, $expr.Length - 2).Trim() }
    if ($script:EnumAliases.ContainsKey($expr)) {
        $cFacts[$field] = $script:EnumAliases[$expr]
    } elseif ($macroTable.ContainsKey($expr)) {
        $cFacts[$field] = $macroTable[$expr].ToString()
    } elseif ($expr -match '^[0-9]+$') {
        $cFacts[$field] = $expr
    } else {
        $unresolved += ("{0} = {1}" -f $field, $expr)
        $cFacts[$field] = $expr
    }
}

# ---------------------------------------------------------------------------
# 3) 读取文档表：PROTOCOL.md §2.2（key / 类型 / 默认值 / 合法值）
# ---------------------------------------------------------------------------
$protocolPath = Join-Path $script:Root 'PROTOCOL.md'
$protocolText = Read-Utf8 $protocolPath
if ($null -eq $protocolText) {
    Write-Host ("[FAIL] 找不到文档：{0}" -f $protocolPath) -ForegroundColor Red
    Write-Host 'SS_JYMTI DEFAULTS FAIL'
    exit 1
}
$section = [regex]::Match($protocolText, '(?s)###\s*2\.2\s+key\s*定义(?<body>.*?)###\s*2\.3')
if (-not $section.Success) {
    Write-Host '[FAIL] 无法定位 PROTOCOL.md §2.2 key 定义表' -ForegroundColor Red
    Write-Host 'SS_JYMTI DEFAULTS FAIL'
    exit 1
}

$docFacts = [ordered]@{}
foreach ($line in ($section.Groups['body'].Value -split "\r?\n")) {
    $t = $line.Trim()
    if (-not $t.StartsWith('|')) { continue }
    $cells = @($t.Trim('|').Split('|'))
    if ($cells.Count -lt 3) { continue }
    $keyCell = $cells[0].Trim()
    $keyMatch = [regex]::Match($keyCell, '^`(?<k>[a-z][a-z0-9.]*)`$')
    if (-not $keyMatch.Success) { continue }
    $key = $keyMatch.Groups['k'].Value
    $defCell = $cells[2].Trim()
    if ($defCell -match '空') {
        $docFacts[$key] = ''
        continue
    }
    $bt = [regex]::Match($defCell, '`(?<v>[^`]+)`')
    if ($bt.Success) {
        $docFacts[$key] = $bt.Groups['v'].Value.Trim()
    } else {
        $v = $defCell -replace '\*\*', ''
        $v = $v -replace '（[^）]*）', ''
        $v = $v -replace '\([^)]*\)', ''
        $docFacts[$key] = $v.Trim()
    }
}

# ---------------------------------------------------------------------------
# 4) 双向比对
# ---------------------------------------------------------------------------
Write-Host '=== A6 默认值同源检查（事实来源：src/ss_options.c 的 ss_options_defaults()）==='
Write-Host ("C = {0}" -f $optionsPath)
Write-Host ("文档 = {0} §2.2" -f $protocolPath)
Write-Host ''

$rows = @()
foreach ($field in $script:FieldToKey.Keys) {
    $key = $script:FieldToKey[$field]
    if (-not $cFacts.Contains($field)) {
        $rows += [pscustomobject]@{
            Key = $key; C = '<缺失>'; Doc = $(if ($docFacts.Contains($key)) { $docFacts[$key] } else { '<缺失>' })
            Ok = $false; Note = ("ss_options_defaults() 里没有给 {0} 赋初值（字段未初始化 = 依赖 memset 0）" -f $field)
        }
        continue
    }
    $cValue = [string]$cFacts[$field]
    if (($script:ListOptionKeys -contains $key) -and $cValue -eq '0') { $cValue = '' }
    if (-not $docFacts.Contains($key)) {
        $rows += [pscustomobject]@{
            Key = $key; C = $cValue; Doc = '<缺失>'
            Ok = $false; Note = ('PROTOCOL §2.2 没有这个 key（C 字段 {0}）' -f $field)
        }
        continue
    }
    $docValue = [string]$docFacts[$key]
    $same = Test-SameValue $cValue $docValue
    $rows += [pscustomobject]@{
        Key = $key; C = $cValue; Doc = $docValue; Ok = $same
        Note = $(if ($same) { '' } else { 'C 初值与文档默认值不一致' })
    }
}

# 文档有而 C 没有（key 级反向检查；C 里多出来的字段由上面的 field->key 表覆盖）
$knownKeys = @($script:FieldToKey.Values)
foreach ($key in $docFacts.Keys) {
    if ($knownKeys -notcontains $key) {
        $rows += [pscustomobject]@{
            Key = $key; C = '<缺失>'; Doc = $docFacts[$key]
            Ok = $false; Note = 'PROTOCOL §2.2 描述了 C 侧不存在的 option（未解析/拼写错误）'
        }
    }
}

# C 里出现但没纳入对账表的字段（新增开关忘记登记 -> 这里必须失败）
foreach ($field in $cFacts.Keys) {
    if (-not $script:FieldToKey.Contains($field)) {
        $rows += [pscustomobject]@{
            Key = ('<' + $field + '>'); C = [string]$cFacts[$field]; Doc = '<未登记>'
            Ok = $false; Note = 'ss_options_defaults() 里有未登记字段：新增开关必须在 FieldToKey 与 PROTOCOL 同时登记'
        }
    }
}

foreach ($r in $rows) {
    if ($r.Ok) {
        Write-Ok ("{0,-20} C={1,-24} 文档={2}" -f $r.Key, $r.C, $r.Doc)
    }
}

$bad = @($rows | Where-Object { -not $_.Ok })
if ($bad.Count -gt 0) {
    Write-Host ''
    Write-Host '不一致项（name / C / 文档 / 建议）：' -ForegroundColor Red
    Write-Host ('  {0,-20} {1,-24} {2,-24} {3}' -f 'name', 'C', '文档', '建议') -ForegroundColor Red
    Write-Host ('  {0,-20} {1,-24} {2,-24} {3}' -f ('-' * 20), ('-' * 24), ('-' * 24), ('-' * 40)) -ForegroundColor Red
    foreach ($r in $bad) {
        $advice = if ($r.Doc -eq '<缺失>') {
            '把该 key 补进 PROTOCOL §2.2（默认值列写 C 的实际初值）'
        } elseif ($r.C -eq '<缺失>') {
            'PROTOCOL 有而 C 没有：删掉该行，或在 ss_options.c 补解析+初值'
        } else {
            '先确认真实行为：默认值以 ss_options_defaults() 为准；文档笔误则只改文档'
        }
        Write-Host ('  {0,-20} {1,-24} {2,-24} {3}' -f $r.Key, $r.C, $r.Doc, $advice) -ForegroundColor Red
        Add-Failure ("默认值不一致：{0}（{1}）" -f $r.Key, $r.Note)
    }
    Write-Host ''
    Write-Host '注意：本脚本只报告，不自动改默认值。任何"改 C 默认值会改变行为"的情况必须先人工确认。' -ForegroundColor Yellow
}

if ($unresolved.Count -gt 0) {
    Write-Host ''
    Write-Host '无法解析的 C 默认值表达式（宏既不在 src 的 #define 里，也不是枚举别名）：' -ForegroundColor Red
    foreach ($u in $unresolved) { Write-Host ("  - {0}" -f $u) -ForegroundColor Red }
    Add-Failure ('无法解析的 C 默认值：' + ($unresolved -join '; '))
}

# ---------------------------------------------------------------------------
# 5) Java 侧覆盖值（只展示，不断言）
#    读 StarSwordAgent / PocAgentBootstrap / NativeChannel / AgentConfig 的默认值来源；
#    找不到文件时显式打印 skip 原因（本脚本可在只有 native 目录的机器上跑）。
# ---------------------------------------------------------------------------
Write-Host ''
Write-Host '=== Java 侧覆盖值（只展示，不断言：Java 覆盖同名开关是合法设计）==='

function Show-JavaOverlay([string]$relPath, [string]$what, [string]$pattern, [string]$label) {
    $p = Join-Path $script:RepoRoot $relPath
    if (-not (Test-Path -LiteralPath $p)) {
        Write-Host ("       [skip] {0}：仓库里没有 {1}（只交付 native 子树时属正常）" -f $label, $relPath) -ForegroundColor Yellow
        return
    }
    $t = Read-Utf8 $p
    if ($null -eq $t) {
        Write-Host ("       [skip] {0}：读不到 {1}" -f $label, $relPath) -ForegroundColor Yellow
        return
    }
    $m = [regex]::Match($t, $pattern)
    if ($m.Success) {
        $value = $m.Groups['v'].Value
        # Java 数字字面量允许下划线分隔（1_500），展示时去掉
        if ($value -match '^\d[\d_]*$') { $value = $value -replace '_', '' }
        Write-Host ("       {0,-20} Java={1,-14} 来源={2}（{3}）" -f $label, $value, $relPath, $what)
    } else {
        Write-Host ("       [skip] {0}：{1} 里没有匹配 {2} 的默认值" -f $label, $relPath, $pattern) -ForegroundColor Yellow
    }
}

Show-JavaOverlay 'agent\src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\StarSwordAgent.java' `
    'java agent 的防覆盖周期，默认开' 'getOrDefault\(\s*"watchdog"\s*,\s*"(?<v>[0-9]+)"\s*\)' 'watchdog'
Show-JavaOverlay 'agent\src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\StarSwordAgent.java' `
    'java agent 的探针周期' 'DEFAULT_PROBE_MILLIS\s*=\s*(?<v>[0-9_]+)' 'watchdogprobe'
Show-JavaOverlay 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\PocAgentBootstrap.java' `
    'PocAgentBootstrap 传给 agent jar 的 watchdog 覆盖' 'star_sword\.poc\.watchdog"\s*,\s*"(?<v>[0-9]+)"' 'watchdog'
Show-JavaOverlay 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\PocAgentBootstrap.java' `
    'PocAgentBootstrap 传给 agent jar 的 watchdogprobe 覆盖' 'star_sword\.poc\.watchdogprobe"\s*,\s*"(?<v>[0-9]+)"' 'watchdogprobe'
Show-JavaOverlay 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\NativeChannel.java' `
    'defaultNativeOptions 只覆盖 log= 路径（游戏目录下 logs/star_sword_jvmti.log）' 'sb\.append\("log="\)\.append\((?<v>[^;]*)\);' 'log'

$agentConfigPath = Join-Path $script:RepoRoot 'src\main\java\cn\autoforged\star_sword_mod_1785589476\agent\AgentConfig.java'
if (Test-Path -LiteralPath $agentConfigPath) {
    Write-Host '       AgentConfig         Java=通用键值读取层  来源=src\...\agent\AgentConfig.java（不定义任何 native 默认值）'
} else {
    Write-Host '       [skip] AgentConfig：仓库里没有该文件（只交付 native 子树时属正常）' -ForegroundColor Yellow
    Write-Host '       [skip] NativeChannel.defaultNativeOptions：同上' -ForegroundColor Yellow
}

Write-Host ''
Write-Host '说明：native `watchdog` 默认 0 = 关（不建常驻线程）；java agent 的 `watchdog` 默认 15s = 开（防覆盖重试）。'
Write-Host '      这是两个组件的两个周期，不是同一个开关的两种初值；因此只展示、不纳入 A6 断言。'

# ---------------------------------------------------------------------------
# 6) 汇总
# ---------------------------------------------------------------------------
Write-Host ''
if ($script:Failures.Count -eq 0) {
    Write-Host ("默认值同源检查通过：{0} 项（C 与文档双向一致），0 项失败。" -f $script:Checked) -ForegroundColor Green
    Write-Host 'SS_JYMTI DEFAULTS OK'
    exit 0
} else {
    Write-Host ("默认值同源检查失败：{0} 项检查，{1} 项失败。" -f $script:Checked, $script:Failures.Count) -ForegroundColor Red
    foreach ($f in $script:Failures) { Write-Host ("  - {0}" -f $f) -ForegroundColor Red }
    Write-Host 'SS_JYMTI DEFAULTS FAIL'
    exit 1
}
