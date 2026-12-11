# PROTOCOL —— starsword_jvmti 外部契约（日志 / options / patchDir）

> 本文是 `native/starsword_jvmti` 与外部工具（attach 器、补丁生成器、离线验证脚本）之间的
> **机器可解析契约**。agent 是通用工具：所有"目标"都由运行者通过 options / patchDir 声明，
> 本文不包含任何第三方模组名、方法名或真实字节指纹。
>
> 版本：`0.3.0-me`（与 `ss_types.h` 的 `SS_AGENT_VERSION` 一致；M4 = jniops，M5 = watchdog，
> M-E = 类字节基线 + 周期完整性检测 + 自动恢复）。

## 1. 为什么需要独立协议

- attach 器是**独立进程**：只能通过"agent 返回值 + 日志文件"判断注入是否成功、处于哪一步、能力是否齐全；
- 补丁生成器与 agent 由不同源码树生成/读取补丁，必须共享**同一套 SHA-256 与目录约定**，
  否则"永远不命中"会伪装成"补丁无效"；
- 日志会持续增长，需要限定字段与转义规则，避免解析器被类名/线程名里的特殊字符破坏。

## 2. options 语法

JVM 通过 `Agent_OnLoad(vm, options, reserved)` / `Agent_OnAttach(vm, options, reserved)` 传一个
**UTF-8（JVM 规范为 modified UTF-8）字符串**。本 agent 的语法：

```text
options      := segment ( ("," | ";") segment )*
segment      := key "=" value          ; 普通键值
              | value                  ; 续值：追加到上一个"列表型" key
key          := [ "ss_" ] name         ; ss_ 前缀兼容旧文档写法（ss_log=...）
name         := 见 §2.2（大小写不敏感）
value        := 两侧空白/成对双引号会被去掉
```

### 2.1 容错规则（重要）

| 情况 | 行为 | 日志 |
| --- | --- | --- |
| options 为 NULL / 空串 | 全部使用默认值 | `options.parse` |
| 未知 key | 忽略，记录一次 | `options.unknown key=<key> action=ignored` |
| 标量 key 重复 | 后值覆盖前值 | `options.duplicate key=<key> action=lastWins` |
| 列表 key 重复 | 第二次起**追加**（第一次出现会清空该 key 的默认值） | 不告警 |
| 无 `=` 且无上一个列表 key | 当未知 token 记录 | `options.unknown` |
| 值超长 / 列表超容量 | 截断并计数 | `options.truncated count=<n>` |
| 非法数值/布尔 | 用默认值（int 会钳到合法区间） | `options.truncated count++` |
| `logLevel` 非法值 | 保持默认 `info` | 同上 |

### 2.2 key 定义

| key（小写比较） | 类型 | 默认值 | 合法值 / 上限 |
| --- | --- | --- | --- |
| `log` | 路径 | `starsword_jvmti.log` | `< 1024` 字节；UTF-8（Windows 内部 `_wfopen`） |
| `loglevel` | 枚举 | `info` | `error` `warn` `warning` `info` `debug` `trace` |
| `patchdir` | 路径 | **空（禁用替换）** | `< 1024` 字节；见 §4 |
| `sampleprefixes` | 列表 | **空（不采样）** | 最多 16 个点号前缀；`*` = 全采样 |
| `retransform` | 列表 | 空 | 最多 32 个类名（点号或斜杠形式） |
| `dumpdir` | 路径 | **空（禁用导出）** | `< 1024` 字节；空 = 不导出运行期字节；见 §4.3 |
| `dumpclasses` | 列表 | **空（不导出）** | 最多 16 个点号前缀；`*` = 全部命中；空 = 一个类都不导出 |
| `maxdumpclass` | int | `2` | `0..1000`；每个类最多导出几次（0 = 不导出） |
| `maxdumpfiles` | int | `200` | `1..1000000`；导出 `.class` 文件总数上限 |
| `maxperclass` | int | `3` | `0..1000`；0 = 只计数不写 hook 采样日志 |
| `maxtotal` | int | `20000` | `1..1000000`；也作为 `check.bytecodes` 日志行的上限（见 §4.5，实际取 `min(500, maxtotal)`） |
| `selftest` | bool | `1` | `0/off/false/no`，`1/on/true/yes` |
| `checkclasses` | 列表 | **空（关闭）** | 最多 16 个点号/斜杠类名（`a.b.C` 或 `a/b/C`）；空 = 不起延迟回读线程，行为与旧版一致 |
| `checkdelay` | int | `30` | `0..3600` 秒；延迟多久后回读（0 = attach 后立即）。仅在 `checkclasses` 非空时有意义 |
| `jniops` | 路径 | **空（关闭）** | `< 1024` 字节；jniops 操作声明文件（运行者本地 TSV，见 §4.6）；空 = 不读文件、不起线程 |
| `jnioplayat` | int | `10` | `0..3600` 秒；attach 后延迟多久执行 jniops（0 = 立即）。仅在 `jniops` 非空时有意义 |
| `jniopswaitclass` | 列表 | **空（不等待）** | 最多 16 个点号/斜杠类名（`a.b.C` 或 `a/b/C`）；执行操作前轮询等待这些类**全部已加载**；`*` **不允许**（不是前缀语义，会被跳过）；空 = 不等待，行为与旧版一致 |
| `jniopstries` | int | `0` | `0..100000`；等待最大轮询次数。`0` = 按 `jniopsinterval` 轮询到超时上限（默认 60s，`SS_JNIOPS_WAIT_DEFAULT_MS`）；`>0` 时等待预算 = `tries*interval` |
| `jniopsinterval` | int | `1000` | `100..60000` 毫秒；等待轮询间隔（小于 100 钳到 100，避免忙等）。仅在 `jniopswaitclass` 非空时有意义 |
| `jniopsrepeat` | int | `0`（关） | `0` 或 `100..600000` 毫秒；同一 attach 内多时刻快照的**轮间隔**（非 0 但过小时钳到 100）。`0` = 只执行一轮，行为与旧版完全一致 |
| `jniopsrepeatcount` | int | `1` | `1..64`；同一 attach 内的**总执行次数**（含第一轮）。仅在 `jniopsrepeat>0` 时生效，`jniopsrepeat=0` 时忽略 |
| `watchdog` | int | `0`（关） | `0` 或 `100..3600000` 毫秒；对 patchdir 中**已成功应用**的类做周期 RetransformClasses 防覆盖（见 §4.7）；0 = 不创建线程，行为与旧版一致 |
| `baselinedir` | 路径 | **空（关闭）** | `< 1024` 字节；M-E 类字节基线目录（`manifest.tsv` + `<点号内部名>.class`，见 §4.8）；空 = 不加载基线，行为与旧版一致 |
| `verify` | int | `0`（关） | `0` 或 `500..3600000` 毫秒；M-E 周期完整性检测间隔（对基线类做 `GetBytecodes` 指纹比对）；0 = 不创建线程，行为与旧版一致 |
| `restore` | bool | `1` | M-E：检测到 drift 时是否用基线整类字节自动恢复；`0` = 只检测并记 `verify.drift`、不调用 `RetransformClasses`；仅在 `baselinedir` 非空且 `verify>0` 时有意义 |
| `invariants` | 路径 | **空（关闭）** | `< 1024` 字节；M-E-b 结构/事件不变量数据文件（运行者本地 TSV，见 §4.9）；空 = 不读文件、不起检测线程，行为与旧版一致 |
| `invariantms` | int | `2000` | `0` 或 `500..3600000` 毫秒；M-E-b 周期检测间隔；`0` = 关闭；仅在 `invariants` 非空时有意义 |
| `invariantrestore` | bool | `1` | M-E-c：`1`（默认）= 文件里声明了 restore 列即自动恢复；`0` = 全局只检测不恢复 |
| `invariantrestoremax` | int | `3` | M-E-c：每行最多恢复次数（`0..1000`）；`0` = 该行只报告不恢复；达到上限/连续失败 3 次后停止该行恢复并记 `invariant.restore.limit` |
| `fieldwatch` | 列表 | **空（关闭）** | E6 字段写闸门目标，最多 4 条：`<点号类>:<字段>[:null\|capture]`；字段名可用 `/` 写多个候选（运行期映射可能是 SRG 或官方名，如 `f_146795_/removalReason`）；空 = 不注册 FieldModification watch、不起线程，行为与旧版一致 |
| `fieldguard` | spec | **空（不 arm）** | E6 受保护对象来源：`<点号类>:<静态方法>`（签名固定 `()[Ljava/lang/Object;`，也接受返回单个 Object）；native 线程每 `fieldwatchms` 调一次 |
| `fieldreport` | spec | **空（不回传）** | E6 回写回调（可选）：`<点号类>:<静态方法>`（签名固定 `(Ljava/lang/String;)V`）；native 每次成功回写后调一次，供 Java 侧计数展示 |
| `fieldwatchms` | int | `1000` | E6 受保护对象集合同步周期（`100..60000` 毫秒）；guard 线程本身在事件通知下立即回写，不依赖该周期 |
| `fieldbackup` | spec | **空（不回灌）** | E6-A 抗篡改：`<点号类>:<静态方法>`（签名固定 `([Ljava/lang/Object;)V`）；native 侧独立持有的受保护实例周期性灌回 Java（对手清空 Java 表时的恢复通道） |
| `fieldbackupms` | int | `5000` | E6-A 回灌周期（`100..60000` 毫秒）；同时决定 disarm grace（`max(1000, 2*backupms)` 毫秒内不因"guard 暂时返回空"立刻 disarm） |
| `tickmethod` | spec | **空（关闭）** | E6-B 冗余触发：`<点号类>:<方法>`（`()V`），如服务端 tick 入口；空 = 不申请 MethodEntry、不起线程，旧行为不变 |
| `tickthread` | 字符串 | **空（必填）** | E6-B：只在该线程名上开启 `MethodEntry`（如服务端线程），避免全 JVM 事件开销 |
| `tickbridge` | spec | **空（必填）** | E6-B：`<点号类>:<静态方法>`（`()V`），命中时 JNI 调用它（Java 侧跑 patrol） |
| `tickms` | int | `0` | E6-B 节流：两次 Java 回调最小间隔毫秒（`0..10000`；0 = 每个事件都调） |

> `sampleprefixes` 默认空：agent 不内置任何目标前缀。不配置时 hook 只做计数，
> DEBUG 级别每 1000 次回调写一条 `hook.count`，不写逐条 `hook.callback`。

> `dumpdir` / `dumpclasses` 任一为空 = 不导出（记 `dump.disabled`）。两者都配置后，
> 只有**命中 `dumpclasses` 前缀**的类会把"收到的原字节"写到 `dumpdir`，并受
> `maxdumpclass`（每类次数，默认 2）与 `maxdumpfiles`（总文件数，默认 200）双重限流。
> 导出格式是机器可解析契约，见 §4.3。

> `checkclasses` 默认空 = 不启用运行期回读（不创建 agent 线程）。非空时 attach/VMInit 后
> 用 JVMTI `RunAgentThread` 起一条独立 agent 线程，睡 `checkdelay` 秒后枚举已加载类并逐方法
> `GetBytecodes`，格式见 §4.5。

> `jniopswaitclass` 默认空 = 不等待：jniops agent 线程按 `jnioplayat` 延迟后**直接**执行操作
> （与引入该能力前完全一致）。非空时在延迟之后、执行操作之前轮询 `GetLoadedClasses` +
> `GetClassSignature`，全部类加载后才执行；`jniopstries`/`jniopsinterval` 控制轮询次数/间隔，
> 超时后仍继续执行（逐条操作自行报 `classNotFound`）。见 §4.6。

> `jniopsrepeat` 默认 `0` = 单轮执行（与引入多时刻快照前完全一致）。非 0 时同一 attach 内
> 先执行第 0 轮，之后每 `jniopsrepeat` 毫秒执行一轮，共 `jniopsrepeatcount` 轮；每轮执行前
> 记 `jniops.run index=<0基> atMs=<相对 attach 的毫秒>`，每轮结束各自记一条 `jniops.done run=<0基>`。
> `jniopswaitclass` 只在第一轮之前等一次；VM 退出（`shutting_down`）时轮间睡眠立即中断。见 §4.6。

> `invariants` 默认空 = **不启用结构/事件不变量检测**（不读文件、不创建检测线程，行为与旧版完全一致）。
> 非空时初始化期解析声明文件，post-init 阶段用 `RunAgentThread` 起常驻线程，每 `invariantms`
> 毫秒执行一轮探测；`invariantms=0` 也可显式关闭。单行失败只记 `invariant.error`，不崩 JVM。见 §4.9。
>
> `invariantrestore` 默认 1 = **只有当行里声明了 restore 列才自动恢复**（没写 restore 的旧文件行为完全不变）；
> `invariantrestore=0` 或 `invariantrestoremax=0` 时只检测不恢复。恢复是**写操作**（setfield/call），
> 要求不变量文件可信；有每行次数上限与连续失败保护（见 §4.9）。

> `fieldwatch` 默认空 = **不启用字段写闸门**（不申请 `FieldModification` 事件、不创建线程，行为与旧版完全一致）。
> 非空时 post-init 阶段注册 watch，并用 `RunAgentThread` 起 guard 线程：`fieldguard` 返回的对象被 arm，
> 其目标字段被写时由 guard 线程**立即回写**（实测窗口 < 1ms），记 `fieldwatch.*` 事件。见 §4.10。
> `fieldwatchms` 只管"受保护对象集合多久同步一次"，不影响回写延迟。

> `fieldbackup` 默认空 = 不做 native→Java 回灌。配置后 native 线程把**自己独立持有的** armed 实例集合
> 周期推给 Java（`NativeFieldGuard.noteNativeBackup`），用于对手清空 Java 侧受保护集合/存在性权威表后自动恢复；
> 同时 disarm 改成按时间 grace（`max(1000, 2*fieldbackupms)`），保证回灌至少有一次机会。见 §4.10.4。

> `tickmethod` 默认空 = **不启用冗余触发**（不申请 `MethodEntry`、不起线程，行为与旧版完全一致）。
> 非空时 native 用 `MethodEntry` 只挂在 `tickthread` 声明的线程上，命中 `tickmethod` 就 JNI 调 `tickbridge`；
> 这是"对手摘掉 Forge 事件总线后"的根触发通道（Java 侧对应 `NativeTickBridge.gameTick()`）。见 §4.11。

### 2.3 示例（中性占位符）

```text
log=logs/starsword_jvmti.log,logLevel=debug,samplePrefixes=com.example.,maxPerClass=2
patchDir=D:/spec,retransform=com.example.Target,com.example.Other,maxTotal=5000
dumpDir=D:/dump/spec,dumpClasses=com.example.,maxDumpClass=3,maxDumpFiles=300
checkClasses=com.example.Target,com.example.Other,checkDelay=30
jniops=D:/spec/jniops.tsv,jniopsAt=10
jniops=D:/spec/jniops.tsv,jniopsAt=10,jniopsWaitClass=com.example.Target,com.example.Other,jniopsTries=0,jniopsInterval=1000
jniops=D:/spec/jniops.tsv,jniopsAt=2,jniopsRepeat=2000,jniopsRepeatCount=4
patchDir=D:/spec,watchdog=2000
baselineDir=D:/baseline,verify=1000,restore=1
invariants=D:/spec/invariants.tsv,invariantms=2000
fieldwatch=com.example.Holder:f_1_/field,f_2_/callback:capture,fieldguard=com.example.Side:watched,fieldreport=com.example.Side:noteRestore,fieldwatchms=1000
fieldbackup=com.example.Side:backup,fieldbackupms=5000,tickmethod=com.example.Server:tick,tickthread=Server thread,tickbridge=com.example.Side:onTick,tickms=0
ss_log=legacy.log,ss_selftest=off
```

## 3. 日志协议

### 3.1 文件与写入方式

- 默认路径：`starsword_jvmti.log`（工作目录相对路径；建议 attach 时传绝对路径）；
- 打开模式：**追加**（`ab`），不覆盖历史；每行写完立即 `fflush`；
- 多线程写入由 JVMTI `RawMonitor` 串行化；若 RawMonitor 创建失败，降级为无锁写并记录
  `agent.monitor ok=0 action=degradedUnlockedLog`（极端情况下行可能交错，解析器应容忍尾行不完整）；
- 编码：UTF-8，无 BOM。

### 3.2 行格式（正则契约）

```text
^ts=(?<ts>\d{4}-\d{2}-\d{2}T\d{2}:\d{2}:\d{2}\.\d{3}Z) level=(?<level>ERROR|WARN|INFO|DEBUG) tid=(?<tid>\d+) thread="(?<thread>[^"]*)" event=(?<event>[a-z0-9][a-z0-9._-]*)(?: (?<fields>.*))?$
```

| 字段 | 说明 |
| --- | --- |
| `ts` | UTC，毫秒精度，固定 `YYYY-MM-DDTHH:MM:SS.mmmZ` |
| `level` | `ERROR` / `WARN` / `INFO` / `DEBUG`（由 `logLevel` 过滤，默认 info） |
| `tid` | OS 线程 id（Windows `GetCurrentThreadId`，Linux `gettid`，macOS `pthread_self`）。**不是** Java 线程 id |
| `thread` | Java 线程名（live phase 通过 JVMTI `GetCurrentThread`+`GetThreadInfo` 取；失败为 `?`）；`"` `\` 控制字符替换为 `_` |
| `event` | 事件名（见 §3.3），稳定标识，解析器按它分发 |
| `fields` | 空格分隔的 `key=value`；值不含空格/引号/换行（类名等已转换为安全的点号/斜杠形式） |

> 字段值约定：本版日志字段值**不含空格**（类名用点号形式、路径尽量无空格）。解析器按
> `(\S+)=(\S+)` 取字段即可；若路径包含空格，解析器应以"整行正则 + 已知 key 前缀"方式容错。

### 3.3 事件表（event 名 + 关键字段）

| event | level | 关键字段 | 含义 |
| --- | --- | --- | --- |
| `agent.start` | INFO | `name` `version` `mode=onload|attach` | 入口开始 |
| `agent.getenv` | INFO/ERROR | `ok=0/1` `err` `required=JVMTI_VERSION_1_2` | 取 JVMTI 环境；`ok=0` 为致命，attach 返回 10 |
| `agent.phase` | INFO/WARN | `phase=onload|live|...` | 当前 JVMTI phase |
| `agent.monitor` | INFO/WARN | `ok=0/1` `name=starsword_jvmti_log|starsword_jvmti_dump` | 日志/dump 串行化 RawMonitor 创建（分别一条） |
| `agent.hook` | ERROR | `ok=0` `action=failAttach|continueWithoutHook` | ClassFileLoadHook 未开启（attach 返回 12） |
| `agent.attach.ready` | INFO | `ok=1` `action=runPostInit` | attach 初始化完成，开始类统计/retransform |
| `agent.onload.ready` | INFO | `ok=1` `action=waitVMInit` | OnLoad 模式等待 VMInit |
| `agent.ready` | INFO | `phase=live` `hookCallbacks` `patchEntries` `retransformTargets` `dumpEnabled=0/1` | 延迟初始化开始 |
| `agent.post-init.done` | INFO | `hookCallbacks` `retransformCallbacks` `patched` `rejects` `logDropped` `dumpFiles` `dumpSkipped` `dumpFailures` | M0 自动动作结束 |
| `agent.unload` | INFO | `hookCallbacks` `patched` `rejects` `dumpFiles` `dumpFailures` | Agent_OnUnload |
| `options.parse` | INFO | `maxPerClass` `maxTotal` `samplePrefixes` `retransformTargets` `selftest` `logLevel` `patchDir` `dumpDir` `dumpClasses` `maxDumpPerClass` `maxDumpFiles` `jniops` `jniopsDelay` `jniopsRepeatMs` `jniopsRepeatCount` `watchdogMs` | options 摘要 |
| `options.prefix` | INFO | `index` `prefix` | 采样前缀 |
| `options.dumpclass` | INFO | `index` `pattern` | 导出（dumpClasses）前缀 |
| `options.retransform` | INFO | `index` `name` | M1 retransform 目标 |
| `options.checkclass` | INFO | `index` `name` | 运行期字节回读目标（checkClasses） |
| `options.unknown` | WARN | `key` `action=ignored` | 未知 key |
| `options.duplicate` | WARN | `key` `action=lastWins` | 标量 key 重复 |
| `options.truncated` | WARN | `count` | 值/列表超容量次数 |
| `sha256.selftest` | INFO/ERROR | `ok=0/1` `vectors=3` `failedVector` `action=disablePatches` | SHA-256 已知向量自测 |
| `patch.disabled` | INFO/WARN | `reason=noPatchDir|sha256SelftestFailed` | 未启用补丁替换（默认） |
| `patch.manifest.missing` | WARN | `path` | patchDir 下没有 manifest.tsv（降级为无补丁） |
| `patch.manifest.done` | INFO | `dir` `entries=<n>` | manifest 扫描完成 |
| `patch.manifest.alg` | ERROR | `supported=sha256` `line` `action=refuseAll` | manifest 声明了非 SHA-256 算法，整体拒绝 |
| `patch.manifest.badline` | WARN | `line` `fields`/`reason` | manifest 行格式错误 |
| `patch.load` | INFO | `name` `len` `methodCount` `origSha12` `patchedSha12` | 成功加载一个补丁条目 |
| `patch.load.reject` | WARN/ERROR | `name` `reason=classFileUnreadable|patchedShaMismatch` `expected`/`actual` | 条目加载失败被跳过 |
| `patch.load.truncated` | WARN | `maxEntries` `line` | 条目数超上限 |
| `patch.apply` | INFO | `seq` `mode` `name` `origSha12` `patchedLen` `applyCount` | **替换成功**（`new_class_data` 指向补丁字节） |
| `patch.apply.failed` | ERROR | `seq` `name` `err` `action=keepOriginal` | 替换失败（分配失败等），原样放行 |
| `patch.reject` | WARN | `seq` `mode` `name` `expectedOrigSha12` `actualSha12` `refuse=1` | 指纹不符，**拒绝替换** |
| `caps.potential` | INFO | `ok=1` `note=can_get_loaded_classes_requires_no_capability` | 能力探测 |
| `caps.add` | INFO/WARN | `cap` `ok=0/1` `err` `reason=notInPotential` | 单个能力位申请结果 |
| `caps.result` | INFO | `classHook` `retransform` `redefine` `getBytecodes` `tagObjects` `forceEarlyReturn` `constantPool` `fieldModification` `methodEntry` | 能力位汇总 |
| `caps.degraded` | WARN | `reason` `effect` | 关键能力缺失的降级说明 |
| `event.callbacks` | INFO/ERROR | `ok=1` `count=3` | SetEventCallbacks |
| `event.enable` | INFO/WARN | `event` `ok=0/1` `err` | SetEventNotificationMode |
| `event.enable.failed` | ERROR | `event=class_file_load_hook` `err` | hook 事件开启失败 |
| `hook.first` | INFO | `seq=1` `mode` `name` `len` | 第一次 hook 回调（确认常驻） |
| `hook.count` | DEBUG | `seq` `callbacks` `retransform` `patched` `prefixes` | 未配置采样前缀时的周期计数（每 1000 次） |
| `hook.callback` | INFO | `seq` `mode=load|retransform|null-name` `name` `len` `sha256` `replaced=0` | 采样到的类字节定型回调 |
| `hook.badData` | DEBUG | `seq` `mode` `name` `len` | 回调数据异常（防御路径） |
| `log.cap` | WARN | `maxTotal` `action=stopHookSamples` | hook 采样日志到全局上限 |
| `dump.disabled` | INFO/WARN | `reason=noDumpDir|noDumpClasses|mkdirFailed` `dir` | 未启用运行期字节导出（默认） |
| `dump.mkdir` | WARN | `ok=0` `dir` `rc` `action=disableDump` | dumpDir 创建失败 |
| `dump.config` | INFO | `ok=1` `dir` `classes` `maxPerClass` `maxFiles` `index=dump-index.tsv` | 导出已启用及限流配置 |
| `dump.file` | INFO | `name` `sha12` `mode=load|retransform` `len` `overwrite=0/1` `index` | 成功导出一个类文件（class+sidecar+index 行） |
| `dump.limit` | WARN | `maxDumpFiles` `action=stopDumping` `skipped` | 总文件数到顶（只警告一次） |
| `dump.fail` | WARN | `name` `sha12` `mode` `stage=class|sidecar|index` `rc` `action=continue` | 导出写文件失败（不影响类字节放行） |
| `classes.summary` | INFO | `total` `prefixes` `specEntries` | GetLoadedClasses 总数 + 配置采样前缀数 + patchDir spec 数 |
| `classes.prefix` | INFO | `index` `prefix` `count` | 各采样前缀命中数 |
| `classes.spec` | INFO | `index` `name` `present=0/1` | patchDir manifest 声明的 spec 当前是否已加载 |
| `retransform.skip` | INFO/ERROR | `reason=notConfigured|no_retransform_capability` | 未做 M1 retransform |
| `retransform.classes` | ERROR | `step=GetLoadedClasses` `err` | 枚举已加载类失败 |
| `retransform.notfound` | WARN | `name` `desc` `action=skip` | 目标类未加载（M0 不重试；M1 可改 ClassPrepare 延迟） |
| `retransform.notmodifiable` | WARN | `name` `action=skip` | 类不可 retransform（`IsModifiableClass==false`） |
| `retransform.begin` | INFO | `name` `mode=JVMTI_RetransformClasses` | 即将 retransform |
| `retransform.done` | INFO/ERROR | `name` `ok=0/1` `err` | retransform 结果 |
| `m1.methods.failed` | WARN | `phase` `err` | GetClassMethods 失败 |
| `m1.methods.truncated` | DEBUG | `phase` `class` `total` `logged` | 方法数超打印上限 |
| `m1.bytecodes` | INFO | `phase=before|after` `class` `method` `sig` `len` `sha256` | GetBytecodes 回读校验 |
| `m1.bytecodes.skip` | DEBUG | `phase` `class` `method` `sig` `reason|err` | 方法无字节码（native/abstract）或无能力 |
| `check.disabled` | DEBUG/WARN | `reason=notConfigured|noJvmtiEnv|newThreadObjectFailed|runAgentThreadFailed` `err`/`errName` | 运行期回读未启用/启动失败（不致命） |
| `check.start` | INFO | `delay` `classes` `maxMethodsPerClass` `maxLines` `mode=RunAgentThread` | 延迟回读线程已启动（立即打印） |
| `check.class` | INFO/WARN | `index` `name` `present=0/1` `methods` `err`/`errName` | 回读时目标类是否存在 |
| `check.bytecodes` | INFO | `class` `method` `desc` `len` `sha12` `body` | 一个方法的**当前已加载字节码**（body=前 32 字节 hex，sha12=SHA-256 前 12 位） |
| `check.bytecodes.skip` | DEBUG | `class` `method` `desc` `reason=no_get_bytecodes|err` `errName` | 该方法无法回读（native/abstract/无能力） |
| `check.limit` | DEBUG/WARN | `reason=methodLimit|lineCap` `name`/`maxMethods`/`maxLines` `action=stopBytecodes` | 每类方法数或日志行数到顶 |
| `check.done` | INFO/WARN | `ok=0/1` `classes` `present` `bytecodes` `skipped` `lineCap` `loadedTotal`；失败带 `step` `err` `errName` | 回读汇总（一次 attach 只打一次）。VM 已开始退出时线程直接静默退出，可能没有本行 |
| `jniops.disabled` | INFO/WARN | `reason=noJniOpsFile`/`readFailed`/`noOps`/`noJvmtiEnv`/`newThreadObjectFailed`/`runAgentThreadFailed` `path` | M4 未启用/启用失败（不致命）；`noJniOpsFile` 为默认 INFO |
| `jniops.config` | INFO | `file` `ops` `skipped` `delay` | jniops 声明文件解析完成（`ops` = 有效操作数，`skipped` = 坏行数） |
| `jniops.start` | INFO | `delay` `ops` `mode=RunAgentThread` `waitClasses` `tries` `intervalMs` `repeatMs` `repeatCount` | jniops 延迟执行线程已启动（`waitClasses`/`tries`/`intervalMs` 为等待类配置摘要，未配置时 `waitClasses=0`；`repeatMs`/`repeatCount` 为多时刻快照配置摘要，未配置时 `repeatMs=0 repeatCount=1`） |
| `jniops.wait.ok` | INFO | `classes` `tries` `elapsedMs` | `jniopswaitclass` 声明的类**全部已加载**，随后执行操作（`classes` = 配置数，`tries` = 实际轮询次数，含首次立即探测；多轮执行时只在第一轮之前打印一次） |
| `jniops.wait.timeout` | WARN | `classes` `tries` `elapsedMs` `action=continue` | 等待超时：**继续执行**操作（未加载的类由单条操作自行报 `jniops.op.fail reason=classNotFound`），不中断整个 jniops |
| `jniops.run` | INFO | `index` `atMs` | 即将开始第 `index`（0 基）**轮**执行；`atMs` = 相对 attach（jniops 执行线程启动）的毫秒数，单调递增 |
| `jniops.op` | INFO | `seq` `op` `name` `member` `desc` `result` | 一个 jniops 操作**成功**；`result` 编码见 §4.6（`none` = void/set） |
| `jniops.op.fail` | WARN | `seq` `op` `name` `member` `desc` `reason` `detail` | 一个 jniops 操作失败（只跳过该操作，不崩 JVM） |
| `jniops.parse.badline` | DEBUG | `line` | jniops 声明文件某行格式非法被跳过（汇总在 `jniops.config skipped=`） |
| `jniops.done` | INFO/WARN | `ok=0/1` `ops` `okOps` `failed` `refs` `loadedTotal` `run`；失败带 `step` `err` | M4 一轮执行汇总（`run` = 0 基轮号）；`jniopsrepeat>0` 时一次 attach 内每轮各一条 |
| `watchdog.disabled` | DEBUG/WARN | `reason=notConfigured`/`noPatchEntries`/`noRetransformCapability`/`noJvmtiEnv`/`newThreadObjectFailed`/`runAgentThreadFailed` | M5 未启用/启用失败；`notConfigured`（watchdog=0）为默认 DEBUG |
| `watchdog.start` | INFO | `intervalMs` `entries` `mode=RunAgentThread` | watchdog 常驻线程已启动 |
| `watchdog.tick` | INFO/DEBUG | `tick` `targets` `retransformed` `failed` | 一个 watchdog 周期；首 tick 与"本 tick 发生回放"时 INFO，其余 DEBUG |
| `watchdog.skip` | DEBUG/WARN | `name` `reason=notFound`/`notModifiable`/`retransformFailed` `err`；`GetLoadedClasses` 失败时 `name=-` | 某个已补丁类本 tick 未重转换（只跳过，不中断） |
| `watchdog.done` | INFO | `ticks` `retransformed` `failed` | watchdog 线程退出汇总（VM 退出时静默，可能没有本行） |
| `patch.reapply` | INFO | `seq` `mode` `name` `patchedLen` `reapplyCount` `refuse=0` | **M5 防覆盖命中**：对"已成功应用补丁"的类在 retransform 回调里直接回放缓存补丁字节（对手的覆盖被顶回去）。`reapplyCount<=10` 或每 100 次打印一条 |
| `baseline.disabled` | DEBUG/WARN | `reason=noBaselineDir`/`sha256SelftestFailed`/`noEntries` | M-E 基线未启用（默认）/加载后无可用条目（不致命） |
| `baseline.manifest.missing` | WARN | `path` | baselineDir 下没有 manifest.tsv（降级为无基线） |
| `baseline.manifest.badline` | WARN | `line` `fields`/`reason` | baseline manifest 行格式错误（跳过该行） |
| `baseline.load` | INFO | `name` `len` `sha12` | 成功加载一条基线（文件 SHA 与 manifest 一致） |
| `baseline.load.reject` | WARN | `name` `reason=classFileUnreadable`/`shaMismatch` `expectedSha12`/`actualSha12` | 基线条目被拒（跳过该条，不中断） |
| `baseline.limit` | WARN | `maxEntries` `line`/`entries` | 基线/索引容量到顶（只加载上限内条目） |
| `baseline.done` | INFO | `dir` `entries` `rejects` | 基线加载汇总 |
| `verify.disabled` | DEBUG/WARN | `reason=notConfigured`/`noBaselineEntries`/`noGetBytecodesCapability`/`noJvmtiEnv`/`newThreadObjectFailed`/`runAgentThreadFailed` | M-E 周期检测未启用/启动失败；`notConfigured`（`verify=0`）为默认 DEBUG |
| `verify.start` | INFO | `intervalMs` `baselines` `restore` `maxMethods` `mode=RunAgentThread` | verify 常驻线程已启动 |
| `verify.capture` | INFO | `name` `methods` `sha12` `baselineLen` | 某个基线类**首次探测**：用 `GetBytecodes` 捕获运行期方法字节码聚合指纹（后续比对基准） |
| `verify.tick` | INFO/DEBUG | `tick` `intervalMs` `targets` `checked` `ok` `drift` `errors` `restores` `missing` `skippedPatch` `elapsedMs` `loadedTotal` | 一个检测周期；首 tick 或本周期发生 drift/restore 时 INFO，其余 DEBUG |
| `verify.drift` | WARN | `name` `methods` `expectedSha12` `actualSha12` `driftCount` | 方法字节码指纹与捕获基线不一致（检测命中）。`driftCount<=10` 或每 100 次打印一条 |
| `verify.error` | WARN/DEBUG | `name` `reason=getClassMethodsFailed`/`noCodeMethods`/`notLoaded`；`GetLoadedClasses` 失败时 `step=GetLoadedClasses` `err` `errName` | 探测失败/类未加载（只跳过，不中断；`notLoaded` 每个类只记一次 DEBUG） |
| `verify.skip` | DEBUG | `name` `reason=patchManaged` | 该基线类同时有可用补丁条目：由 patch.reapply 负责，基线检测跳过 |
| `restore.start` | INFO | `name` `reason=verifyDrift` `expectedSha12` `actualSha12` `methods` | 即将对 drift 类做 `RetransformClasses`（restore=1） |
| `restore.apply` | INFO | `seq` `mode=retransform` `name` `len` `baselineSha12` `restoreCount` | **hook 内**用基线整类字节替换（恢复真正发生）。`restoreCount<=10` 或每 100 次打印一条 |
| `restore.apply.failed` | ERROR | `seq` `name` `err` `action=keepOriginal` | hook 内申请替换字节失败（原样放行） |
| `restore.done` | INFO | `name` `ok=1` `applied` `baselineLen` `baselineSha12` `elapsedMs` | 恢复完成（retransform 返回且 hook 确实回放成功） |
| `restore.fail` | WARN | `name` `reason=noRetransformCapability`/`notModifiable`/`retransformFailed`/`hookNotApplied` `err`/`errName`/`baselineLen` `elapsedMs` | 恢复失败（只记日志，下个周期重试） |
| `invariant.disabled` | DEBUG/WARN | `reason=noFile`/`badFile`/`badInterval`/`noJvmtiEnv`/`newThreadObjectFailed`/`runAgentThreadFailed` `path`/`skipped` | M-E-b 未启用/启用失败（不致命）；`noFile`（未配置）为 DEBUG |
| `invariant.config` | INFO | `file` `entries` `skipped` | invariants 文件解析完成（`entries` = 有效行数，`skipped` = 坏行数） |
| `invariant.limit` | WARN | `maxEntries` `line` | 不变量条目数到顶（只加载上限内条目） |
| `invariant.start` | INFO | `entries` `intervalMs` `restore=0/1` `restoreMax` `mode=RunAgentThread` | 不变量周期检测线程已启动（`restore`/`restoreMax` 为 M-E-c 自动恢复配置摘要） |
| `invariant.tick` | INFO/DEBUG | `round` `intervalMs` `checks` `ok` `drift` `error` `recovered` `tookMs` `hookCallbacks` `patchApplies` `watchdogTicks` `loadedTotal` | 一轮检测汇总；首轮/有 drift/recovered/error 时 INFO，其余 DEBUG；末尾 4 项是健康计数器（hook 回调/补丁应用/watchdog tick/已加载类） |
| `invariant.drift` | WARN | `round` `name` `expected` `actual` `prevActual` `line` | 不变量从 ok/unknown **翻转为 drift**（只在状态翻转时记一次，避免每轮刷屏）；`prevActual` 为上一轮实际值（首轮为 `-`） |
| `invariant.recovered` | INFO | `round` `name` `actual` `prevActual` | 不变量从 drift **恢复为 ok**（状态翻转时记一次）；M-E-c 自动恢复成功后由下一轮 tick 自然产生 |
| `invariant.error` | WARN/DEBUG | `round` `name` `reason=notFound`/`exception`/`refInvalid`/`badProbe` `line`；`GetLoadedClasses` 失败时 `reason=exception step=GetLoadedClasses err`；文件解析坏行带 `round=0 detail=badName`/`badMatcher`/`badRestore`/`expectedTooLong` | 单条 probe/行失败（只跳过该行，其它行继续）；同一行持续失败只在首次翻转时记。`detail=badRestore` 表示 restore 列语法坏，该行仍有检测能力但不恢复 |
| `invariant.baseline` | INFO | `name` `actual` `line`；捕获失败时 `ok=0 reason=globalRefFailed`（DEBUG） | **M-E-c**：某行首次成功求值时捕获恢复基线（仅声明了 restore 的行），只记一次 |
| `invariant.restore` | INFO | `name` `ok=0/1` `before` `after` `baseline` `attempt` `tookMs` | **M-E-c**：执行 restore 动作后立即复探的结果；`ok=1` 表示复探回到 matcher 期望（下一轮 tick 会记 `invariant.recovered`）；`before/after` 是复探前后的 actual 值 |
| `invariant.restore.fail` | WARN | `name` `reason=notFound`/`exception`/`refInvalid`/`badSpec`/`badBaseline`/`baselineUnavailable`/`badValue` `attempt` | **M-E-c**：restore 动作执行失败（只记日志并计入连续失败，不崩 JVM） |
| `invariant.restore.limit` | WARN | `round` `name` `reason=maxAttempts`/`consecutiveFailures` `attempts` `failStreak` `max` | **M-E-c**：该行达到恢复次数上限/连续失败上限，之后不再尝试恢复（只记一次） |
| `invariant.done` | INFO | `rounds` `checks` `drifts` `recovered` `errors` `baselines` `restoreAttempts` `restoreOk` `restoreFail` `restoreLimits` | 卸载汇总（Agent_OnUnload；线程未启动则不记） |
| `fieldwatch.disabled` | DEBUG/WARN | `reason` | E6 未启用/启用失败（不致命，见 §4.10.3） |
| `fieldwatch.config` | INFO | `index` `class` `field` `desc` `mode` | E6 target 解析成功 |
| `fieldwatch.watch` | INFO | `index` `class` `field` `desc` `mode` `ok=1` | E6 `SetFieldModificationWatch` 成功 |
| `fieldwatch.hook` | INFO | `kind` `class` `method` `desc` `ok=1` | E6 Java 侧 guard/report 方法解析成功 |
| `fieldwatch.arm` | INFO | `armed` `targets` `added` `removed` | E6 受保护对象集合变化 |
| `fieldwatch.restore` | WARN | `field` `new` `expected` `restores` | E6 回写成功（被写值的类 → 回写期望值类） |
| `fieldwatch.done` | INFO | `events` `restores` `errors` `armed` `syncs` | E6 卸载汇总 |
| `fieldwatch.backup` | INFO | `armed` `ok=1` | E6-A native→Java 回灌成功（armed 实例数） |
| `fieldwatch.backup.fail` | WARN | `armed` `reason` `class` | E6-A 回灌失败（Java 异常/数组类不可用等，不致命） |
| `ticktrigger.start` | INFO | `class` `method` `threadName` `bridge` `throttleMs` `module=methodEntry` | E6-B 配置解析完成、开始等待类/线程 |
| `ticktrigger.watch` | INFO | `class` `method` `threadName` `bridge` `bridgeMethod` `throttleMs` `ok=1` | E6-B MethodEntry 已在声明线程上开启 |
| `ticktrigger.wait` | INFO | `attempt` `target` `bridge` `thread` `method` `threadName` | E6-B 类/方法/线程尚未就绪（前 5 次打印，之后静默重试） |
| `ticktrigger.call` | DEBUG | `count` `method` | E6-B 已回调 Java（每 1000 次记一条 DEBUG） |
| `ticktrigger.disabled` | WARN | `reason` `err` `spec` | E6-B 未启用/启用失败（不致命） |
| `ticktrigger.done` | INFO | `events` `calls` `errors` `ready` | E6-B 卸载汇总 |
| `vm.init` | INFO | `ok=1` `phase=live` | OnLoad 模式 VMInit 回调 |
| `vm.death` | INFO | `hookCallbacks` `patched` `rejects` `dumpFiles` `dumpFailures` | VMDeath（随后关闭日志） |

### 3.4 attach 器判定建议

| 判据 | 含义 |
| --- | --- |
| `Agent_OnAttach` 返回 0 且日志出现 `agent.ready`（或 `agent.attach.ready`） | native 通道注入成功 |
| 返回 10 | `GetEnv` 失败（JVM 无 JVMTI / 版本不符） |
| 返回 11 | `SetEventCallbacks` 失败 |
| 返回 12 | `ClassFileLoadHook` 开启失败 |
| 返回 0 但日志只有 `agent.onload.ready` | 走的是 `-agentpath` 启动模式（不是 attach 通道） |
| 日志出现 `caps.degraded reason=no_all_class_hook_events` | 仅 retransform 触发的 hook 生效，首次加载类观测不到 |
| 目标 JVM 在 attach 后消失 | 判定崩溃，停止重试并回退其它通道 |
| 日志出现 `patch.reject` | 版本/指纹不符：**不要**当作成功，回退或重新生成补丁 |

## 4. patchDir 契约

### 4.1 目录结构

```text
patchDir/
├─ manifest.tsv                  # UTF-8，无 BOM；每行 4 个 TAB 分隔字段
├─ classes/
│  ├─ com.example.Target.class   # 点号内部名 + .class
│  └─ com.example.Other.class
└─ fingerprints.json             # 明细（C 侧不解析；供离线验证/人工排查）
```

`manifest.tsv` 行格式：

```text
internalName <TAB> origClassSha256Hex <TAB> patchedClassSha256Hex <TAB> methodCount
```

- `internalName`：点号形式（`com.example.Target`），也接受斜杠形式（读入后归一化）；
- `origClassSha256Hex`：**原始**（未打补丁）类字节的 SHA-256，64 位小写 hex；
- `patchedClassSha256Hex`：`classes/<internalName>.class` 文件内容的 SHA-256，加载时校验，必须一致；
- `methodCount`：补丁涉及的方法数（仅日志用）；
- 注释行以 `#` 开头；可选的算法声明行写 `# sha256` 或 `# alg=sha256`。
  **显式声明 `fnv`/`sha1`/`md5` 时本 agent 拒绝所有补丁**（记 `patch.manifest.alg`），
  因为与补丁生成工具的 SHA-256 不一致会导致"永远不命中"。

示例（占位符，真实值由运行者的补丁工具生成）：

```text
com.example.Target	<64-hex 原始类指纹>	<64-hex 补丁类指纹>	1
com.example.Other	<64-hex 原始类指纹>	<64-hex 补丁类指纹>	2
```

### 4.2 匹配与应用算法（ClassFileLoadHook 内）

1. hook 收到字节时，按 JVMTI 斜杠内部名查表（`name==NULL` 或数组类不参与）；
2. 命中条目后，对**收到的原始字节**计算 SHA-256（小写 hex）；
3. 若 `sha256 == origClassSha256Hex`：用 `jvmti->Allocate` 分配补丁长度、`memcpy` 补丁字节，
   把 `*new_class_data` 指向新缓冲、`*new_class_data_len` 改为补丁长度。**内存生命周期**：
   按 JVMTI 规范，ClassFileLoadHook 里用 `Allocate` 分配的新类字节由 VM 在消费后释放，agent 不 `Deallocate`；
4. 若指纹不符：**不替换**，写 `patch.reject`（含期望/实际指纹前 12 位），原样放行；
5. 同一个类每次 retransform 都会重新匹配（补丁幂等：替换后的字节再次经过 hook 时其 SHA-256
   不再等于 orig，不会重复套补丁；若被其它转换者改成既非 orig 也非 patched 的字节，
   会记 `patch.reject`，这是有意的"版本漂移告警"）。
6. **M5 例外（防覆盖）**：若该条目**曾成功应用过补丁**（`applied=1`），则 retransform/redefine 回调里
   不再比对 orig 指纹，而是直接回放缓存补丁字节并记 `patch.reapply`（见 §4.7）。这样对手的覆盖
   会被立即顶回；`patch.reject` 只发生在"从未成功应用过"的类上。

> **retransform 的字节语义（实测）**：JVMTI 在 `RetransformClasses` 触发的 ClassFileLoadHook 中传入的是
> "当前类定义的重构字节"，通常**不等于**磁盘原始 class 文件的 SHA-256（长度可能相同、内容不同）。
> 因此 `origClassSha256Hex` 只对 **load 期**（hook 注册后首次加载）可靠；retransform 路径会按指纹
> 安全拒绝（`patch.reject ... refuse=1`），不会误替换。若确实要在 retransform 上应用补丁，清单里的
> orig 指纹必须按目标 JVM 的重构字节生成（这属于运行者的 spec 责任）。

> 默认 `patchDir` 为空：不加载、不替换，只写 `patch.disabled reason=noPatchDir`。

### 4.3 运行期字节导出契约（dumpDir / dumpClasses）

> 用途：把 **ClassFileLoadHook 里收到的原字节**（即 agent 应用 patchDir 替换**之前**的字节）
> 导出成磁盘文件，供离线补丁工具生成"能命中真机"的 patchDir。真机类常被 SRG/混淆/重构处理，
> 开发 jar 里的 class 文件 SHA-256 与其不一致；这里导出的才是运行期真实字节。

```text
dumpDir/
├─ com.example.Target.class          # 点号内部名 + .class；内容 = 收到的原始字节
├─ com.example.Target.class.sha256   # sidecar：64 位小写 hex + 换行（= 上者文件字节的 SHA-256）
├─ com.example.Other.class
├─ com.example.Other.class.sha256
└─ dump-index.tsv                    # 追加写；每行 5 个 TAB 分隔字段
```

`dump-index.tsv` 行格式：

```text
sha256 <TAB> mode <TAB> internalName <TAB> length <TAB> isa=<load|retransform>
```

| 字段 | 说明 |
| --- | --- |
| `sha256` | 导出文件字节的 SHA-256（64 位小写 hex），与 sidecar 一致 |
| `mode` | `load`（首次加载）或 `retransform`（retransform/redefine 回调） |
| `internalName` | 点号内部名（与 `.class` 文件名一致；文件名里非法字符被替换为 `_`） |
| `length` | 类文件字节数（十进制） |
| `isa=` | 回调来源标记，与 `mode` 一致（`isa=load` / `isa=retransform`） |

导出规则（安全边界）：

1. 只有 `dumpDir` 非空、`dumpClasses` 非空且**类名命中前缀**时才写文件；`*` = 全部；
   数组类（内部名以 `[` 开头）/ `name==NULL` 的隐藏类不导出（无稳定文件名）；
2. **同一类**：`mode=retransform` 的导出会覆盖 load 版本的同名 `.class`，
   但 `dump-index.tsv` **追加两行**（保留历史，便于对比 load 与 retransform 字节差异）；
3. 双重限流：每类最多 `maxDumpClass` 次（默认 2）、总文件最多 `maxDumpFiles` 个（默认 200）；
4. 写失败只记 `dump.fail` 并继续，**不改变 hook 放行的类字节**；
5. hook 内不做 `RetransformClasses`/`GetBytecodes`/JNI 调 Java；文件 IO 收口在
   `ss_dump.c`，由 `dumpDir` 命中触发，并受 `RawMonitor` 串行化；
6. `dumpDir` 在 agent 初始化期用递归 `mkdir` 创建一次；相对路径按 **目标 JVM 工作目录**解析，
   建议 attach 时传绝对路径（路径内含 `,`/`;` 会破坏 options 分段，应避免）。

示例（中性占位符）：

```text
<64-hex sha256 of dumped bytes>	load	com.example.Target	1234	isa=load
<64-hex sha256 of dumped bytes>	retransform	com.example.Target	1234	isa=retransform
```

### 4.4 目标由清单声明（示例，中性）

| 场景 | 清单里怎么写 | 说明 |
| --- | --- | --- |
| 让某个布尔方法返回 `true` | `com.example.Target` + orig/patched 指纹，`methodCount=1` | 补丁字节由外部工具把目标方法 Code 改为 `iconst_1; ireturn` |
| 让某个布尔方法返回 `false` | `a.b.C` + 指纹 | 改为 `iconst_0; ireturn` |
| 同一类多个重载方法 | 同一行 `methodCount=N` | 由补丁工具在同一个类字节里一起改 |

> agent 不判断"这个方法该返回什么"：它只做"清单里声明的类 + 原始指纹命中 -> 用对应字节替换"。
> 因此支持任意布尔/整数/其它返回类型的方法，只要运行者的补丁工具生成合法类字节。

### 4.5 运行期已加载类字节回读（checkClasses / checkDelay）

> 用途：证明"运行期补丁真的被 JVM 接受了"。`retransform=` 只在 attach/VMInit 那一刻对
> **当时已加载**的类做一次性回读；如果目标类是在 attach 之后才加载（游戏/服务端常见），
> 那一刻它还不存在。`checkclasses=` 用**延迟 agent 线程**补上这个窗口：等 `checkdelay` 秒
> （期间目标类通常已加载），再枚举已加载类并逐方法调用 `GetBytecodes`，把**加载后的方法体**
> 长度/指纹/前若干字节写进日志。补丁生效时，回读的字节码应与补丁类文件里对应方法的
> Code 一致（如 `iconst_1; ireturn` 之类的常量返回）。

执行模型：

1. `checkclasses` 为空 -> 记录 DEBUG `check.disabled reason=notConfigured`，**不创建线程**，
   行为与旧版完全一致；
2. 非空 -> 在 attach 后 / `VMInit` 后的 post-init 阶段用 JVMTI `RunAgentThread` 创建一条
   **独立 agent 线程**（按规范先用 JNI `NewObject` 新建一个 `java.lang.Thread` 实例作为
   `thread` 参数；priority `JVMTI_THREAD_NORM_PRIORITY`），`Agent_OnAttach` 立即返回，
   **不阻塞 Attach Listener / Server 线程**；
3. agent 线程先按 `checkDelay` 秒睡眠（`ss_sleep_ms`，不持任何 RawMonitor），
   到点后 `GetLoadedClasses` + `GetClassSignature` 按"点号转斜杠"匹配每个目标类；
4. 类存在 -> 记 `check.class present=1`，`GetClassMethods` 取该方法表，逐个 `GetMethodName`
   + `GetBytecodes`（需要 `can_get_bytecodes`，能力缺失时记 `check.limit reason=no_get_bytecodes` 并跳过）；
5. 每个类最多回读 200 个方法（`SS_CHECK_MAX_METHODS`）；`check.bytecodes` 日志行数上限
   `min(500, maxTotal)`，到顶记一条 `check.limit reason=lineCap`；
6. 结束时记 `check.done`：`classes`（配置数）/`present`/`bytecodes`/`skipped`/`lineCap`/`loadedTotal`。

字段约定（`check.bytecodes`）：

| 字段 | 说明 |
| --- | --- |
| `class` | 点号内部名（与 `checkclasses` 声明一致） |
| `method` | 方法名（构造器为 `<init>`） |
| `desc` | 方法签名（JVM descriptor，如 `()Z`、`(ILjava/lang/String;)V`） |
| `len` | 该方法**当前字节码**长度（字节数，>0；native/abstract 方法会走 `check.bytecodes.skip`） |
| `sha12` | 整个方法字节码 SHA-256 的前 12 位小写 hex（便于肉眼对比补丁前后的方法体是否变化） |
| `body` | 字节码前 32 字节的小写 hex（`body` 字段本身不含空格） |

安全/线程约定：

- agent 线程只读 options、只写日志（日志由 `ss_log` 的 RawMonitor 串行化），
  全局计数用原子自增；
- `jclass` 只在回读线程的 JNI 局部引用帧内使用（`PushLocalFrame`/`PopLocalFrame`），
  不缓存到全局，避免引用失效；
- 不使用 `SuspendThread`/`StopThread`；`RunAgentThread` 不要求额外 capability。

示例（中性占位符，`<...>` 为运行期值）：

```text
event=check.start delay=30 classes=2 maxMethodsPerClass=200 maxLines=500 mode=RunAgentThread
event=check.class index=0 name=com.example.Target present=1 methods=12
event=check.bytecodes class=com.example.Target method=allow desc=()Z len=5 sha12=<12hex> body=04ac000a...
event=check.class index=1 name=com.example.Other present=0
event=check.done ok=1 classes=2 present=1 bytecodes=12 skipped=0 lineCap=500 loadedTotal=842
```

### 4.6 JNI 现场读写执行器（jniops）——M4

> 用途：用 JNI 直接读写字段 / 调方法（绕过 Java 反射/VarHandle/Unsafe 的 caller 判据），
> 作为攻击侧 L8 与观测层。与 patchDir 一样是**通用工具**：操作完全由运行者的本地声明文件驱动，
> agent 不内置任何类名/方法名/指纹。

`jniops=<文件>`：TSV，UTF-8 无 BOM；空行与 `#` 开头行忽略；每行一个操作：
（执行时机可用 `jnioplayat` 延迟，并用 `jniopswaitclass`/`jniopstries`/`jniopsinterval`
在延迟之后等待目标类全部加载，见下方"执行模型"与"等待类语义"。）

```text
getstaticfield    <classDot>  <field>   <desc>
setstaticfield    <classDot>  <field>   <desc>  <value>
getinstancefield  <refId>     <field>   <desc>
setinstancefield  <refId>     <field>   <desc>  <value>
callstatic        <classDot>  <method>  <desc>  [arg...]
callinstance      <refId>     <method>  <desc>  [arg...]
```

| 项 | 约定 |
| --- | --- |
| `<classDot>` | 点号内部名（也接受斜杠形式），如 `com.example.Target` |
| `<refId>` | 十进制操作序号（0 基），指向**前面某个返回对象结果的 get/call 操作**；该结果以 JNI 全局引用保存（按 op 序号索引） |
| `<desc>` | JVM descriptor：字段如 `I`/`Z`/`J`/`Ljava/lang/String;`，方法如 `(II)I`/`()Ljava/lang/Object;` |
| `<value>`/`arg` | `bool:true`/`bool:false`（也接受裸 `true`/`false`）、`int:N`、`long:N`、`float:N.N`、`double:N.N`、`string:<整段文本>`、`null`、`ref:<opIndex>` |
| 值类型约束 | **`Ljava/lang/String;`** 参数/字段可用 `string:<文本>`（也可裸文本）或 `ref:<opIndex>`；**其它 `L...;`/数组（含 `Ljava/lang/Object;`）没有字面量编码**，只能用 `ref:<opIndex>`（指向前面返回对象的 get/call）或 `null`；类型不符记 `jniops.op.fail reason=badValue` |
| 上限 | 操作数 ≤ 256（`SS_JNIOPS_MAX_OPS`）；单个 call* 参数 ≤ 8；全局引用 ≤ 256 |

执行模型：

1. 初始化期解析文件（纯文件 IO），记 `jniops.config`；未配置/空文件记 `jniops.disabled`，**不起线程**；
2. post-init 阶段用 `RunAgentThread` 起独立 agent 线程，先睡 `jnioplayat` 秒（不持锁、不阻塞 Attach Listener）；
3. **等待类（可选）**：`jniopswaitclass` 非空时，在延迟之后、执行操作之前轮询等待这些类全部加载（见下方
   "等待类语义"）；空 = 跳过，直接执行；多轮执行时**只在第一轮之前等一次**；
4. **多时刻快照（可选）**：`jniopsrepeat=0`（默认）= 只执行一轮，与单轮版本逐字段一致；`jniopsrepeat>0`
   时先执行第 0 轮，之后每 `jniopsrepeat` 毫秒执行一轮，共 `jniopsrepeatcount`（默认 1）轮。
   每轮执行前记 `jniops.run index=<0基> atMs=<相对 attach 的毫秒>`；第 0 轮的 `atMs` 约等于
   `jnioplayat*1000`，后续轮按 `jniopsrepeat` 递增；
5. 每轮执行全部操作。类查找用 `GetLoadedClasses` + `GetClassSignature`（**不用 FindClass**：ModLauncher GAME 层
   类加载器不一定能从 agent 线程解析目标类）；一次扫描快照复用给该轮全部操作；
6. 每个操作独立容错：JNI 异常一律 `ExceptionClear` + `jniops.op.fail`（`reason` 见事件表），继续下一个；
   **绝不向 VM 抛异常、绝不崩 JVM**；
7. 每轮结束统一 `DeleteGlobalRef` 释放该轮对象引用，记 `jniops.done`（带 `run=<0基>`）；多轮时下一轮重新
   扫描类快照、重新建立引用；
8. VM 进入 `shutting_down`（VMDeath/OnUnload）时：延迟/轮间睡眠立即中断（轮间按 100ms 切片检查），
   不再开始新一轮、不再执行后续操作。

等待类语义（`jniopswaitclass` / `jniopstries` / `jniopsinterval`）：

| 项 | 约定 |
| --- | --- |
| 轮询方式 | 每轮 `GetLoadedClasses` + 逐类 `GetClassSignature`，与本轮数组一起 `Deallocate`，**不跨轮缓存** `jclass`；等待循环里不持 RawMonitor、不 malloc |
| 期望集合 | 声明里的**全部**类都出现才算成功（`all` 语义，不是任意一个）；最多 16 个；点号/斜杠两种写法等价；`*` 非法（跳过并计入 `options.truncated`） |
| 成功 | 记 `jniops.wait.ok classes=<n> tries=<n> elapsedMs=<n>` 后继续执行操作 |
| 超时 | 记 `jniops.wait.timeout classes=<n> tries=<n> elapsedMs=<n> action=continue` 后**继续执行**：未加载的类由单条操作自行记 `jniops.op.fail reason=classNotFound`，不中断后续操作 |
| 超时上限 | `jniopstries=0`：按 `jniopsinterval` 轮询到 `60000ms` 上限；`jniopstries>0`：最多轮询 `tries` 次（等待预算 `tries*interval`，先到先算超时） |
| 退出 | VM 进入 `shutting_down`（VMDeath/OnUnload）时等待循环立即返回，不再执行后续操作 |
| 线程 | 等待发生在 jniops agent 线程内（`jnioplayat` 之后），不阻塞 Attach Listener / Server 线程 |

`result` 编码（`jniops.op`）：

| 返回/字段类型 | `result=` |
| --- | --- |
| `Z` | `bool:true` / `bool:false` |
| `B`/`C`/`S`/`I` | `int:N` |
| `J` | `long:N` |
| `F` | `float:N` |
| `D` | `double:N` |
| `Ljava/lang/String;` | `string:<内容>` |
| 其它 `L...;` / 数组 | `object:<点号类名>` |
| `null` 对象 | `null` |
| `void` / set 操作 | `none` |

> **结果截断（已知边界）**：`jniops.op` 的 `result=` 缓冲为 256 字节（`SS_JNIOPS_ARG_LEN`），
> `string:` 内容超过约 248 字节会被**静默截断**（不报错、没有省略号标记，且按字节截断可能切断
> 多字节 UTF-8 字符）；需要完整内容时请分段读取或改取长度/哈希。方法内部抛出的异常仍照常记
> `jniops.op.fail reason=exception`（detail=异常类点号名）。
>
> `jniops.done` 的 `refs=` 是**该 attach 内累计**创建的全局引用数（多轮时递增，不是单轮值）；
> `jniops.run atMs` 的参考点是 jniops 执行线程启动时刻（紧随 attach/post-init，误差毫秒级）。

示例（中性占位符）：

```text
event=jniops.start delay=10 ops=3 mode=RunAgentThread waitClasses=2 tries=0 intervalMs=1000
event=jniops.wait.ok classes=2 tries=1 elapsedMs=0
event=jniops.op seq=0 op=getstaticfield name=com.example.Target member=flag desc=Z result=bool:false
event=jniops.op seq=1 op=setstaticfield name=com.example.Target member=flag desc=Z result=none
event=jniops.op seq=2 op=callstatic name=com.example.Target member=check desc=(I)Z result=bool:true
event=jniops.done ok=1 ops=3 okOps=3 failed=0 refs=0 loadedTotal=842
```

等待超时的示例（`jniopstries=2,jniopsinterval=100`，类一直没出现）：

```text
event=jniops.wait.timeout classes=1 tries=2 elapsedMs=101 action=continue
event=jniops.op.fail seq=0 op=getstaticfield name=com.example.NotYetLoaded member=flag desc=Z reason=classNotFound
```

多时刻快照示例（`jnioplayat=2,jniopsrepeat=2000,jniopsrepeatcount=3`，每次快照 1 个操作）：

```text
event=jniops.start delay=2 ops=1 mode=RunAgentThread waitClasses=0 tries=0 intervalMs=1000 repeatMs=2000 repeatCount=3
event=jniops.run index=0 atMs=2003
event=jniops.op seq=0 op=getstaticfield name=com.example.Target member=flag desc=Z result=bool:false
event=jniops.done ok=1 ops=1 okOps=1 failed=0 refs=0 loadedTotal=842 run=0
event=jniops.run index=1 atMs=4005
event=jniops.op seq=0 op=getstaticfield name=com.example.Target member=flag desc=Z result=bool:false
event=jniops.done ok=1 ops=1 okOps=1 failed=0 refs=0 loadedTotal=845 run=1
event=jniops.run index=2 atMs=6007
event=jniops.op seq=0 op=getstaticfield name=com.example.Target member=flag desc=Z result=bool:false
event=jniops.done ok=1 ops=1 okOps=1 failed=0 refs=0 loadedTotal=847 run=2
```

### 4.7 常驻 hook 防覆盖（watchdog）——M5

> 用途：对手在补丁生效后再做 redefine/retransform 把方法改回去时，把补丁重新压回去。
> 两层保护，`watchdog=0`（默认）时两层都不激活，行为与 M2 一致。

`watchdog=<毫秒>`（`0` 或 `100..3600000`）：

1. **hook 层（总是生效，只要有 patchdir 且该条目已成功应用过补丁）**：
   补丁在 load 期命中后给条目打 `applied=1`；之后任何 **retransform/redefine** 回调再看到该类时，
   不再比对原始指纹，而是**直接回放缓存的补丁字节**，记 `patch.reapply`（`refuse=0`）。
   这样对手通过 retransform 改回去会被立即顶回。
2. **watchdog 层（`watchdog>0` 且 patchdir 有条目时启用）**：
   `RunAgentThread` 起常驻线程，每 `<毫秒>` 对 manifest 里 `applied=1` 且已加载、可修改的类做一次
   `RetransformClasses`（记 `watchdog.start`/`tick`/`skip`/`done`），强制当前定义再经过一次 hook，
   从而触发第 1 层回放。对手若用了让 hook 观测不到的覆盖路径，这一层也会在下一个周期把补丁压回。
3. 线程只读 options/patch 表、只写日志与计数器；关类失败只 `watchdog.skip`，不中断；
   VM 退出（`shutting_down`）时静默退出。
4. 代价：watchdog 周期越短、补丁类越多，`RetransformClasses` 的 CPU/内存开销越大；
   建议只在确实需要防覆盖时开启，周期取秒级。

示例（中性占位符）：

```text
event=watchdog.start intervalMs=2000 entries=1 mode=RunAgentThread
event=watchdog.tick tick=1 targets=0 retransformed=0 failed=0
event=patch.apply seq=88 mode=load name=com.example.Target origSha12=<12hex> patchedLen=355 applyCount=1
event=patch.reapply seq=106 mode=retransform name=com.example.Target patchedLen=355 reapplyCount=1 refuse=0
event=watchdog.tick tick=2 targets=1 retransformed=1 failed=0
```

### 4.8 类字节基线 + 周期完整性检测 + 自动恢复（M-E）

> 用途：给"本模组/模板类"建立类字节基线，运行期周期核对方法字节码是否被外部
> redefine/retransform 篡改；`restore=1`（默认）时用基线整类字节自动顶回。
> `baselineDir` 为空或 `verify=0`（默认）时**不加载基线/不创建线程**，行为与旧版一致。

**基线目录结构（运行者本地声明，仓库不放真实目标）：**

```text
baselineDir/
├─ manifest.tsv                       # UTF-8 无 BOM、无表头；每行 2 个 TAB 字段
│                                     #   internalName <TAB> sha256Hex
└─ <点号内部名>.class                 # 基线整类字节（恢复时的 replacement）
```

- `internalName` 点号/斜杠均可；`sha256Hex` = `.class` 文件字节的 SHA-256（加载期校验，
  不一致记 `baseline.load.reject reason=shaMismatch` 并跳过该条，不中断整体加载）；
- 上限 512 条（`SS_MAX_BASELINE_ENTRIES`）、单条字节上限 16 MiB；超限记 `baseline.limit`；
- 全部条目加载失败时记 `baseline.disabled reason=noEntries`，verify 不会启动。

**检测语义（重要，与 M2 的"retransform 回读字节"结论一致）：**

- 检测对象是**方法字节码**（JVMTI `GetBytecodes` 返回的 Code 属性数组），不是整类文件字节；
- 比对基准是**运行期捕获**：每个基线类**第一次**被 verify 线程探测到时，把"方法字节码
  多重集指纹"记为 `verify.capture`（每个方法 = `SHA-256(name + ':' + desc + ':' +
  SHA-256(bytecodes))`，按十六进制串排序后再整体 SHA-256 ⇒ 与 `GetClassMethods` 顺序无关），
  之后每 `verify` 毫秒重算并与它比对；
- 不直接用"整类字节 SHA-256 vs manifest"作检测，因为 HotSpot 的 `RetransformClasses` 回读字节
  会被 JVM 重新构造常量池（跨进程不稳定/与磁盘 class 不同，见 README §15.9），会把合法重构误判成
  drift。manifest 的 SHA-256 只用于**加载期校验基线文件没被改坏**；
- 因此检测覆盖的是**运行期方法体篡改**（redefine/retransform 改方法体）；字段/注解/常量池层面的
  篡改、以及"verify 首探之前就已被篡改"的类不在本闭环内（后者可通过重启前先加载基线类缓解）；
- 同时存在可用补丁条目（patchdir 命中该类的类）时**补丁优先**，基线检测跳过（`verify.skip
  reason=patchManaged`），避免基线字节与补丁字节互顶。

**恢复语义：**

- `restore=1` 且检测到 drift：verify 线程对该类调用 `RetransformClasses`（`restore.start`），
  并给基线条目置一次性 `restore_pending` 标记；ClassFileLoadHook 在 retransform 回调里看到该标记后
  `Allocate` + 复制**基线整类字节**作为 replacement（`restore.apply`），失败只记
  `restore.apply.failed` 原样放行；本线程随后记 `restore.done`（成功）或 `restore.fail`（失败/被拒）；
- `restore=0`：只检测（`verify.drift`），不调用 `RetransformClasses`，篡改会保持（对照证据）；
- 恢复完成后下一次检测应回到 `ok`（`verify.tick ... drift=0`），恢复不修改运行期捕获基线。

示例（中性占位符）：

```text
event=baseline.load name=com.example.Target len=378 sha12=<12hex>
event=baseline.done dir=D:/baseline entries=1 rejects=0
event=verify.start intervalMs=1000 baselines=1 restore=1 maxMethods=200 mode=RunAgentThread
event=verify.capture name=com.example.Target methods=4 sha12=<12hex> baselineLen=378
event=verify.drift name=com.example.Target methods=4 expectedSha12=<12hex> actualSha12=<12hex> driftCount=1
event=restore.start name=com.example.Target reason=verifyDrift expectedSha12=<12hex> actualSha12=<12hex> methods=4
event=restore.apply seq=277 mode=retransform name=com.example.Target len=378 baselineSha12=<12hex> restoreCount=1
event=restore.done name=com.example.Target ok=1 applied=1 baselineLen=378 baselineSha12=<12hex> elapsedMs=0
```

### 4.9 结构/事件不变量周期检测 + drift 自动恢复（invariants）——M-E-b / M-E-c

> 用途：把"运行期结构身份 / 对象成员 / 事件与计数状态"变成**运行者声明的数据文件**，由
> native agent 周期核对（M-E-b）；M-E-c 再按文件里的 restore 列**自动恢复**（恢复动作也是
> 运行者声明的写动作）。`invariants` 为空或 `invariantms=0` 时**不读文件、不创建线程**，
> 行为与旧版一致。代码零目标名：所有目标/期望值/恢复动作都来自运行者本地文件。

**不变量文件格式（UTF-8 无 BOM，TSV，`#` 整行注释、空行忽略，每行 4~6 列）：**

```text
name <TAB> probe <TAB> matcher <TAB> expected [<TAB> flags] [<TAB> restore]
```

| 列 | 约定 |
| --- | --- |
| `name` | 不变量名（日志 `name=`；建议唯一，长度 < 80） |
| `probe` | 一条**只读探测**：`<op> key=value ...`，op 名/值编码复用 §4.6（`getstaticfield`/`getinstancefield`/`callstatic`/`callinstance`；`set*` 视为 `badProbe`） |
| `matcher` | `equals` / `notEquals` / `contains` / `notContains` / `present` / `absent` / `regex` |
| `expected` | 期望字符串（`present`/`absent` 可空；与 `actual` 共用 §4.6 值编码） |
| `flags`（可选，列 5） | 目前支持 `once`（只在第 1 轮检查一次）；可空 |
| `restore`（可选，列 6） | **M-E-c 恢复动作**：与 probe 同语法的写动作（见下）；空 = 该行只检测不恢复 |

> **向后兼容**：若列 5 以恢复 op 名（`setstaticfield` / `setinstancefield` / `callstatic` /
> `callinstance`）开头，则视为 restore 列（旧写法"不写 flags 直接写 restore"）；否则列 5 按 flags 解析。

probe 的 key：

| key | 适用 op | 说明 |
| --- | --- | --- |
| `class=<点号类名>` | `*static*` | 目标类（点号/斜杠均可）；用 `GetLoadedClasses` 查找，**不用 FindClass** |
| `name=ref:<别名>` | `*instance*` | 引用前面某行 `save=<别名>` 保存的对象 |
| `member=<名>` / `desc=<descriptor>` | 全部 | 字段/方法名与 JVM descriptor（同 §4.6） |
| `save=<别名>` | `*get*`/`*call*` 返回对象时 | 把本行对象结果命名，供后续行 `ref:<别名>` 引用（行间共享当轮 ref 表） |
| `a0=<值>` … `a7=<值>` | `call*` | 参数（必须是 `a0` 起连续）；值编码同 §4.6：`int:N`/`bool:true`/`string:...`/`ref:<别名>`/`null` |

matcher 语义：

| matcher | 判定 |
| --- | --- |
| `equals` | `actual == expected`；宽松：`actual` 带 `int:`/`object:`/`string:`/`bool:`/`long:`/`float:`/`double:` 前缀时，也接受 `expected` 只写负载（如 `actual=int:2` 与 `expected=2` 相等） |
| `notEquals` | 上述判定取反 |
| `contains` / `notContains` | `actual` 包含 / 不包含 `expected`（同样尝试去掉类型前缀后的负载） |
| `present` / `absent` | `actual` 不是 / 是 `null` 或 `none` |
| `regex` | 受限正则全文匹配（`^` 开头为锚定起点）：支持字面量、`.`、`*`、`+`、`?`、`^`、`$`、字符类 `[...]`（含 `a-z` 范围与 `^` 取反）、`\d \D \w \W \s \S`；**不支持**分组/选择/嵌套字符类 |

**结果语义：** `actual` 使用与 §4.6 相同的值编码——`bool:true`、`int:N`、`long:N`、`float:N`、
`double:N`、`string:<内容>`、`object:<点号运行时类名>`、`null`、`none`。
因此"结构身份"可以直接写成 `matcher=equals expected=object:com.example.Impl`（判定对象**运行时类**）。

**restore 动作（M-E-c，列 6；与 probe 同语法）：**

| 项 | 约定 |
| --- | --- |
| 允许 op | `setstaticfield` / `setinstancefield`（主要）；`callstatic` / `callinstance`（高级，运行者自担风险）；`get*` 不允许（`badProbe`） |
| key | 与 probe 相同：`class=`（static）、`name=ref:<别名>`（instance）、`member=`、`desc=`；set* 用 `value=`；call* 用 `a0..a7=` |
| `value=baseline` / `aN=baseline` | **本行首次成功探测捕获的基线值**（对象存 JNI 全局引用，标量存 typed 值）；目标类型必须与基线类型兼容，否则 `invariant.restore.fail reason=badBaseline` |
| `value=ref:<别名>` / `aN=ref:<别名>` | 引用当轮 ref 表里的对象（行间共享；恢复动作在该行 probe 之后执行，可用本行及之前行 `save=` 的别名） |
| 其它值 | 与 §4.6 一致（`int:N`/`bool:true`/`string:...`/`null`…） |
| 多个动作 | 用 `|` 或"后面紧跟恢复 op 名的 `;`"分隔（JVM descriptor 本身含 `;`，因此分号只在后接 op 名时才当分隔符），最多 4 个；按声明顺序执行，遇第一个失败即停止 |

**基线捕获（M-E-c）：** 声明了 restore 的行，在**首次成功求值**（非 error）时记录该行 probe 的
返回/字段值为基线：标量存 `int:`/`bool:`/... typed 值（内部以 result 字符串保存），对象/字符串
存 **JNI 全局引用**；只记一次 `invariant.baseline name=... actual=...`。没有 restore 列的行不捕获基线。

**恢复流程（M-E-c）：**

1. 某行 matcher 失败（drift）且该行有 restore，且 `invariantrestore=1`、`invariantrestoremax>0`、
   该行未达上限：执行 restore 动作（异常隔离；动作失败记 `invariant.restore.fail name=... reason=...`）；
2. **立即复探同一 probe**，记 `invariant.restore name=... ok=0|1 before=... after=... baseline=... attempt=N tookMs=...`；
   只有复探回到 matcher 期望才算 `ok=1`；
3. 复探成功后**下一轮 tick 自然**记 `invariant.recovered`（沿用状态翻转逻辑）；每轮每行最多尝试一次，
   避免同一轮反复写；
4. 上限：每行累计恢复次数 ≤ `invariantrestoremax`（默认 3；`0` = 该行只报告不恢复）；连续失败
   `SS_INVARIANT_RESTORE_FAIL_STREAK`=3 次也停止；达到上限后该行不再尝试并只记一次
   `invariant.restore.limit name=... reason=maxAttempts|consecutiveFailures attempts=N`；
5. `invariantrestore=0`：全局只检测不恢复（有 drift、无 `invariant.restore` 事件）；
6. 恢复动作之间/行之间不持锁，不阻塞其它不变量行；JNI 异常一律 `ExceptionClear`，绝不崩 JVM。

**执行模型：**

1. 初始化期解析文件（纯文件 IO），记 `invariant.config`；空/坏文件记 `invariant.disabled`，**不起线程**；
2. post-init 阶段 `RunAgentThread` 起常驻线程，每 `invariantms` 毫秒执行一轮（与 verify/watchdog/jniops 线程互不阻塞）；
3. 每轮：`GetLoadedClasses` 一次类快照 -> 逐行执行 probe（`save=` 建当轮 ref 表，对象用 JNI 局部引用保存、轮末统一释放）-> 用 matcher 比对 ->（M-E-c）drift 且有 restore 则执行恢复并复探 -> 记 `invariant.tick`；
4. 状态机：`unknown -> ok/drift/error`；**只有状态翻转**才记 `invariant.drift` / `invariant.recovered` / `invariant.error`（避免每轮刷屏）；每轮 tick 始终带计数；
5. 单行失败只跳过该行（`invariant.error`），其它行继续；JNI 异常一律 `ExceptionClear`，绝不崩 JVM；
6. VM 进入 `shutting_down` 时线程静默停止；`Agent_OnUnload` 记 `invariant.done` 汇总并尽量释放基线全局引用。

**轮次语义与已知边界：**

- `round` 从 1 开始；若首轮时目标类尚未加载，该行会先 `invariant.error reason=notFound`（只在首次翻转记），
  类加载后自动转为 ok/drift（无需重新 attach）；基线也只会在首次成功求值时才建立；
- 检测的是**探测时的当前值**；`contains/regex` 依赖 `actual` 字符串（超长值会按缓冲 320 字节截断，
  且 `object:` 只给运行时类名、不给对象身份 hash——需要身份稳定性时用 `System.identityHashCode` 类探针 + `regex`/`equals`）；
- 只读探测：`set*` 一律 `badProbe`（写动作只允许出现在 restore 列；"攻击入口"仍由 §4.6 jniops 承载）；
- **恢复是写操作（高风险）**：`callstatic/callinstance` 会执行任意声明方法，只应对可信的不变量文件、
  在专用测试环境使用；有次数上限/连续失败保护，但**不能保证**恢复语义正确（只保证"动作执行 + 复探"）；
- 基线捕获的是**整行 probe 的结果**：因此 restore 列的 `value=baseline` 目标类型应与 probe 结果类型兼容
  （如 probe 读 `marker` 字段 -> restore 写 `marker` 字段；probe 读 map -> restore 写 map 引用）；
  若要把"被替换的集合引用"恢复，probe 用 `getstaticfield ... member=<map> save=<别名>` 并把该行 restore
  写成同字段 `setstaticfield ... member=<map> value=baseline`；
- 基线对象全局引用在卸载时尽量释放；VM 正在退出时交给进程退出回收（最多每行 1 个，≤128 行）；
- 不变量文件是**运行者本地数据**，仓库不携带真实目标；示例一律用中性占位符。

示例（中性占位符；列间实际用 TAB 分隔，下面用空格对齐示意）：

```text
# name                     probe                                                              matcher  expected                          flags  restore
marker.class              getstaticfield class=com.example.Holder member=marker desc=Ljava/lang/Object; save=marker   equals   object:com.example.Impl                  setstaticfield class=com.example.Holder member=marker desc=Ljava/lang/Object; value=baseline
marker.identity           callstatic class=java.lang.System member=identityHashCode desc=(Ljava/lang/Object;)I a0=ref:marker   regex    ^int:[0-9]+$
map.object                getstaticfield class=com.example.Holder member=map desc=Ljava/util/Map; save=map   equals   object:java.util.LinkedHashMap            setstaticfield class=com.example.Holder member=map desc=Ljava/util/Map; value=baseline
map.entry.count           callinstance name=ref:map member=size desc=()I                  equals   2
counter                   getstaticfield class=com.example.Holder member=counter desc=I  equals   7                                       setstaticfield class=com.example.Holder member=counter desc=I value=baseline
```

日志示例：

```text
event=invariant.config file=D:/spec/invariants.tsv entries=5 skipped=0
event=invariant.start entries=5 intervalMs=2000 restore=1 restoreMax=3 mode=RunAgentThread
event=invariant.baseline name=marker.class actual=object:com.example.Impl line=2
event=invariant.tick round=1 intervalMs=2000 checks=5 ok=5 drift=0 error=0 recovered=0 tookMs=1 hookCallbacks=120 patchApplies=0 watchdogTicks=0 loadedTotal=812
event=invariant.drift round=7 name=marker.class expected=object:com.example.Impl actual=object:com.example.Other prevActual=object:com.example.Impl line=2
event=invariant.restore name=marker.class ok=1 before=object:com.example.Other after=object:com.example.Impl baseline=object:com.example.Impl attempt=1 tookMs=0
event=invariant.tick round=7 intervalMs=2000 checks=5 ok=3 drift=2 error=0 recovered=0 tookMs=0 hookCallbacks=121 patchApplies=0 watchdogTicks=0 loadedTotal=812
event=invariant.recovered round=9 name=marker.class actual=object:com.example.Impl prevActual=object:com.example.Other
event=invariant.restore.limit round=9 name=other.row reason=maxAttempts attempts=3 failStreak=3 max=3
```

## 4.10 字段写闸门（FieldModification watch）——E6

> 用途：`removalReason` / `levelCallback` 这类 private 字段**没有方法边界**，外部实现的
> `Field.set` / `Unsafe` / `MethodHandle` 直写拦不住；JVMTI `FieldModification` 是唯一能在
> "写发生的那一刻"拿到通知的通道。与 §4.6 jniops（一次性计划）互补：这里做**常驻字段写闸门**。

### 4.10.1 target / guard / report

- `fieldwatch=<点号类>:<字段>[:null|capture]`（可多条，最多 4）：
  - `null`（默认）= 字段被写后立即回写 `null`（对应 `removalReason`）；
  - `capture` = arm 时快照当前值，被写后回写快照值（对应 `levelCallback`：攻击者把它写成 no-op 回调）；
  - 字段名可用 `/` 写多个候选名（运行期映射可能是 SRG 或官方名，如 `f_146795_/removalReason`），
    解析时按 `GetClassFields` + `GetFieldName` 匹配**第一个存在的名字**；只支持对象类型字段；
- `fieldguard=<点号类>:<静态方法>`：受保护对象来源，签名固定 `()[Ljava/lang/Object;`
  （也接受返回单个 Object）。agent 线程按 `fieldwatchms` 周期调用，返回值集合即 arm 集合：
  新对象 `NewGlobalRef` 后 arm，消失的对象 `DeleteGlobalRef` 后 disarm；
- `fieldreport=<点号类>:<静态方法>`：可选回写回调，签名固定 `(Ljava/lang/String;)V`，
  每次成功回写后调用一次（参数 = 字段名），Java 侧据此计数展示；
- `fieldwatchms=<毫秒>`：集合同步周期（100..60000，默认 1000）。**不决定回写延迟**（见下）。

### 4.10.2 执行模型（重要：事件先于 store 落地）

实测（解释器与 JIT 一致）：`FieldModification` 事件在**字节码 store 真正写入字段之前**触发。
因此**不能在回调里同步回写**（会被随后的原始 store 覆盖）。实现是两段式：

1. 回调（写字段的线程，热路径）：O(armed) 身份比较命中后只置 `dirty` 并
   `RawMonitorNotify` 唤醒 guard 线程；不做分配/日志/JVMTI 重活；
2. guard 线程（独立 agent 线程，`RunAgentThread`）：被唤醒后读当前值，与期望值不同则回写；
   `RawMonitorWait` 阻塞等待，事件驱动无忙等。

实测回写窗口（合成夹具忙等测量）：**avg ≈ 0.17ms，max ≈ 0.56ms**（同一进程、JDK17）。
`dirty` 有"读到期望值仍保留最多 3 轮"的重试，覆盖"回调先于 store"的窄窗口。

### 4.10.3 事件

| 事件 | 级别 | 字段 | 说明 |
| --- | --- | --- | --- |
| `fieldwatch.disabled` | DEBUG/WARN | `reason=notConfigured`/`noFieldModificationCapability`/`noValidTargets`/`enableEventFailed`/`runAgentThreadFailed` | E6 未启用/启用失败（不致命）；`notConfigured` 为 DEBUG |
| `fieldwatch.config` | INFO | `index` `class` `field` `desc` `mode` | 一条 target 解析成功（`desc` 为运行期解析出的签名） |
| `fieldwatch.config.bad` | WARN | `index`/`key` `spec` `reason=badSpec` | target/guard/report spec 非法被跳过 |
| `fieldwatch.target.missing` | WARN | `index` `class` `reason=classNotLoaded` `tries` | 目标类还没加载（前 3 次打印，之后静默重试） |
| `fieldwatch.target.fail` | WARN | `index` `class` `field` `reason=noSuchFieldOrNotObject`/`notObjectField`/`GetClassFields` | 字段不存在/非对象字段/枚举失败（该 target 不再重试） |
| `fieldwatch.watch` | INFO | `index` `class` `field` `desc` `mode` `ok=1` | `SetFieldModificationWatch` 成功（至少一个成功后 E6 生效） |
| `fieldwatch.watch.fail` | WARN | `index` `class` `field` `err` | 注册 watch 失败 |
| `fieldwatch.lock` | INFO/WARN | `ok` `err` `action=degradedUnlocked` | guard 锁创建结果 |
| `fieldwatch.event` | INFO | `event=field_modification` `ok=1` | 事件已开启 |
| `fieldwatch.hook` | INFO | `kind=guard/report` `class` `method` `desc` `ok=1` | Java 侧静态方法解析成功 |
| `fieldwatch.hook.missing` | WARN | `kind` `class` `method` `desc` `reason=classNotLoaded`/`noSuchMethod` | guard/report 方法暂时/永久不可用（只记一次） |
| `fieldwatch.arm` | INFO | `armed` `targets` `added` `removed` | 受保护对象集合发生变化（arm/disarm 计数） |
| `fieldwatch.arm.limit` | WARN | `max` `reason=armedCapacity` | arm 对象数到顶（`SS_FIELDWATCH_MAX_ARMED`，其余对象不 arm） |
| `fieldwatch.restore` | WARN | `field` `new` `expected` `restores` | 回写成功：`new` = 被攻击写入的值的类（`null` 表示写的是 null），`expected` = 回写的期望值类；`restores` = 累计次数 |
| `fieldwatch.restore.rewrite` | WARN | `field` `rewrites` | 回写后自旋复读时又发现原始 store 落地，再次回写（事件先于 store 的竞态兜底；`rewrites` = 本轮补写次数） |
| `fieldwatch.done` | INFO | `events` `restores` `errors` `armed` `syncs` | VMDeath/卸载汇总 |

### 4.10.5 边界

- 只 watch **对象字段**（引用类型）；基本类型字段不支持（回写需要按类型派生）；
- arm 集合上限 `SS_FIELDWATCH_MAX_ARMED`（64 个对象）；target 上限 4 条；
- private 字段由 `GetClassFields` 拿 `jfieldID`，不需要描述符，所以 options 里不会出现 `;`；
- 事件先于 store 落地的语义是 JVM 实现细节，agent 已用"标记 + 紧接回写"适配；
  如果某 JVM 改成 store 后发事件，本实现仍然正确（只是多一轮判断）；
- 默认关闭：不配置 `fieldwatch=` 时不申请事件、不起线程，旧行为完全不变。

### 4.10.4 E6-A：native 侧备份回灌（fieldbackup）与 disarm grace

> 动机（防御设计稿 §4.1 P2 / §6）：对手可以反射清空 Java 侧的"存在性权威表 / 受保护集合"。
> native 侧的 `s_armed` 是**独立于 Java 的**实例集合（持有全局引用），可作为抗篡改备份：
> 周期把实例推回 Java，Java 侧据此重建 `expected=true` 与受保护集合，fieldguard 下一轮又能看到它们。

- `fieldbackup=<点号类>:<静态方法>`：签名固定 `([Ljava/lang/Object;)V`；armed 非空且距上次
  ≥ `fieldbackupms` 时调用一次，参数是当前 armed 实例数组（全局引用 → 局部引用数组）；
- **disarm grace**：`fieldguard` 暂时不返回某对象时，不立刻 disarm，而是等
  `max(1000, 2*fieldbackupms)` 毫秒仍没再出现才释放（保证回灌至少有一次机会）；
- 事件：成功 `fieldwatch.backup armed=N ok=1`；失败 `fieldwatch.backup.fail`（不致命）；
- 默认关闭：不配置 `fieldbackup=` 时不做回灌，旧行为不变。

## 4.11 E6-B：冗余触发（MethodEntry → JNI 调 Java patrol）

> 动机（防御设计稿 §5.4）：对手能反射清空 Forge `EVENT_BUS` 里我们模组的监听，导致"每 tick 巡检"
> 失去触发。JVMTI `MethodEntry` 是**不依赖事件总线**的触发通道：挂在服务端 tick 方法上，
> 每次进入直接 JNI 调用 Java 的 `gameTick()`（由 Java 在游戏线程上跑 patrol）。

### 4.11.1 配置

```text
tickmethod=<点号类>:<方法>      # 目标方法，必须 ()V（如服务端 tick 入口；运行者声明）
tickthread=<线程名>             # 只在该线程上开启 MethodEntry（如 "Server thread"）
tickbridge=<点号类>:<静态方法>  # 命中时调用的 Java 静态方法，必须 ()V
tickms=0..10000                # 两次回调最小间隔（0 = 每个事件都调）
```

- 默认 `tickmethod=` 空 = 完全不启用（不申请事件、不起线程、旧行为不变）；
- 类/方法/线程可能晚于 attach 就绪：agent 线程每 200ms 重试解析（前 5 次记 `ticktrigger.wait`）；
- 只对声明的线程开启 `MethodEntry`，避免全 JVM 事件开销；
- 线程名/类名/方法名全部来自运行者 options，agent 不内置任何 MC 名字。

### 4.11.2 执行模型与边界

1. 解析成功 → `SetEventNotificationMode(ENABLE, METHOD_ENTRY, thread)` → `ticktrigger.watch ok=1`；
2. `MethodEntry` 回调（目标线程）：`methodID` 比较 + 节流（`tickms`）→ `CallStaticVoidMethod(bridge)`；
   异常一律 ExceptionClear；回调内有再入保护；
3. 卸载/VMDeath 记 `ticktrigger.done events= calls= errors= ready=`；
4. **已知边界**：在 MethodEntry 回调里跑 Java 业务代码属于重活（设计稿认可、需真机验证）；
   默认关闭，只在确认 Forge 事件被摘时开启；Java 侧 `NativeTickBridge` 与 Forge tick 入口
   做同 tick 去重（`tickOncePerTick`），两条触发同时活着也只跑一遍巡检。

## 5. 能力位说明

| 需求 | 能力位 | 说明 |
| --- | --- | --- |
| 观测所有类的加载期字节 | `can_generate_all_class_hook_events` | 运行期 attach 可能申请不到（版本差异）；本机 JDK17 实测可拿到 |
| M1 重转换 | `can_retransform_classes` | 必需 |
| M5 watchdog 防覆盖 | `can_retransform_classes` | 必需；缺失时 `watchdog.disabled reason=noRetransformCapability`（hook 层回放仍可工作） |
| M2 redefine | `can_redefine_classes` | 预留给"不触发 retransform 链"的写法 |
| M1 字节码回读 | `can_get_bytecodes` | `GetBytecodes` 必需 |
| M-E 周期完整性检测 | `can_get_bytecodes` | 检测必需（缺失时 `verify.disabled reason=noGetBytecodesCapability`） |
| M-E 自动恢复 | `can_retransform_classes` | 恢复必需（缺失时 `restore.fail reason=noRetransformCapability`，检测仍可工作） |
| M-E-b 结构不变量检测 | **无需额外能力位** | 只用 JNI 字段读/方法调用 + `GetLoadedClasses`；`invariants` 为空时不起线程 |
| M-E-c 不变量 drift 自动恢复 | **无需额外能力位** | 只用 JNI 字段写/方法调用（有次数上限与异常隔离）；`invariantrestore=0` 时只检测 |
| E6 字段写闸门（FieldModification） | `can_generate_field_modification_events` | 必需；缺失时 `fieldwatch.disabled reason=noFieldModificationCapability`
| 对象反查/早期返回 | `can_tag_objects` / `can_force_early_return` | 可选，失败不致命 |
| 已加载类枚举 | **无需能力位** | `GetLoadedClasses` 不需要 capability；`jvmti.h` 中不存在 `can_get_loaded_classes` 位 |

## 6. 版本兼容

- 日志协议版本随 `SS_AGENT_VERSION` 递增；新增 event **只加不改**，字段只加不删；
  0.2.0-m4m5 新增 `jniops.*`（M4）、`watchdog.*` 与 `patch.reapply`（M5）事件，
  `jniops.wait.ok`/`jniops.wait.timeout` 为 jniops 等待类能力的补充事件，
  `jniops.run` 为 jniops 多时刻快照（`jniopsrepeat`/`jniopsrepeatcount`）的补充事件，
  `options.parse`/`jniops.start` 只追加 `jniopsRepeatMs`/`jniopsRepeatCount`、
  `repeatMs`/`repeatCount` 字段、`jniops.done` 只追加 `run` 字段，旧 event 语义不变；
  - 0.3.0-me 新增 M-E：`baseline.*`、`verify.*`、`restore.*` 事件与 `baselinedir`/`verify`/`restore`
    三个 options；`agent.ready` 只追加 `baselineEntries`/`verifyMs`/`restore` 字段，
    `options.parse` 只追加 `baselineDir`/`verifyMs`/`restore` 字段，旧 event 语义不变；
  - 0.3.0-me 同时新增 M-E-b：`invariant.*` 事件与 `invariants`/`invariantms` 两个 options；
    `agent.ready` 只追加 `invariantEntries`/`invariantMs` 字段、`options.parse` 只追加
    `invariants`/`invariantMs` 字段；不变量文件/事件均为本版新增，旧 event 语义不变；
  - 0.3.0-me 再新增 M-E-c：不变量文件扩展第 6 列 restore（兼容旧 4~5 列文件）、
    `invariantrestore`/`invariantrestoremax` 两个 options、`invariant.baseline` /
    `invariant.restore` / `invariant.restore.fail` / `invariant.restore.limit` 事件；
    `invariant.start` 只追加 `restore`/`restoreMax` 字段、`invariant.done` 只追加计数，
    `agent.ready`/`options.parse` 只追加 `invariantRestore`/`invariantRestoreMax` 字段，
    旧 event 语义不变；
- **0.4.0-e6** 新增 E6 字段写闸门：`fieldwatch`/`fieldguard`/`fieldreport`/`fieldwatchms` 四个 options 与
  `fieldwatch.*` 事件（见 §4.10）；E6-A 新增 `fieldbackup`/`fieldbackupms` 与 `fieldwatch.backup*` 事件；
  E6-B 新增 `tickmethod`/`tickthread`/`tickbridge`/`tickms` 与 `ticktrigger.*` 事件（见 §4.11）；
  `caps.result` 追加 `fieldModification`/`methodEntry` 字段，`agent.ready` 追加
  `fieldwatchTargets`/`fieldwatchMs` 字段，`options.parse` 追加对应字段；旧 event 语义不变；
- 解析器遇到未知 event 应忽略并计数，不要报错；
- `manifest.tsv` 算法标识缺失时默认按 SHA-256；
- dump 导出产物（§4.3）是**只增不改**的离线输入：`dump-index.tsv` 只追加，`.class`/sidecar
  允许被同类的后续 retransform 导出覆盖（索引保留全部历史，最后一次覆盖为最新字节）；
- 该协议面向本仓库内部工具，不承诺跨项目兼容。
