# starsword_jvmti —— 通用 JVMTI 原生 agent（M0–M5 / M-E）

> 定位：一个**通用**的 JVMTI 原生 agent 骨架/探针。它**不内置任何目标类、方法名或字节指纹**：
> 观测什么由运行者的 `samplePrefixes` / `retransform` 声明，改什么由运行者的 `patchDir`
> （manifest.tsv + 预生成类字节）声明，**导出什么运行期字节**由运行者的 `dumpDir` / `dumpClasses`
> 声明，**回读哪些已加载类的方法体**由运行者的 `checkClasses` / `checkDelay` 声明，
> **读写哪些字段/方法**由运行者的 `jniops` 声明文件声明，**防覆盖周期**由 `watchdog` 声明。
> agent 本身不认识任何具体第三方模组。
>
> 阶段：M0（attach + 探针 + patchDir 加载/指纹校验）/ M1（retransform + 字节码回读）/
> M2（按 patchDir 应用补丁）/ dump（运行期字节导出）/ check（加载后回读）/
> **M4（jniops：JNI 现场读写执行器）** / **M5（watchdog：常驻 hook 防覆盖 + patch.reapply 回放）**
> 均已实现并有离线端到端自测。协议见 [PROTOCOL.md](PROTOCOL.md)。

## 1. 通用性约定（重要）

- 默认 `samplePrefixes` **为空**：不配置就不写逐条 `hook.callback` 采样日志（只做计数，
  DEBUG 级别每 1000 次回调打一条 `hook.count`）；运行者按需自填前缀（如 `com.example.`）。
- 默认 `patchDir` **为空**：不加载、不替换任何字节；运行者提供补丁目录才生效。
- 默认 `dumpDir` / `dumpClasses` **为空**：不导出任何运行期字节；两者都由运行者显式声明，
  且只导出命中 `dumpClasses` 前缀的类（每类默认最多 2 次、总文件默认最多 200 个）。
- 默认 `checkClasses` **为空**：不创建延迟回读 agent 线程、不调用 `GetBytecodes`，行为与旧版一致；
  运行者显式声明类名后才在 `checkDelay` 秒后回读这些类每个方法的当前字节码。
- 默认 `jniops` **为空**：不读操作声明文件、不创建 JNI 执行线程；运行者显式提供 `jniops=<TSV>` 后，
  才在 `jniopsAt` 秒后按声明执行字段读写/方法调用（每次只操作声明过的成员）。
  默认 `jniopsRepeat=0` = 同一 attach 内只执行一轮；给 `jniopsRepeat=<毫秒>` + `jniopsRepeatCount=<次数>`
  后可在同一次 attach 内按固定间隔做**多时刻快照**（如 +2/+4/+6s），每轮执行前记 `jniops.run`。
- 默认 `watchdog` **为 0（关）**：不创建常驻线程、不做周期 retransform，行为与 M2 完全一致；
  运行者显式给 `watchdog=<毫秒>` 后才对 patchdir 里已成功应用补丁的类做周期防覆盖。
- 代码/注释/文档中的示例一律用中性占位符（`com.example.Target`、`a.b.C#m()Z`），
  不含任何第三方模组名、方法名或真实 SHA-256 字节指纹。
- 匹配规则固定为"内部类名 + **原始字节** SHA-256"双匹配：清单里写哪个类的原始指纹，
  就只替换哪个类的哪个版本，指纹不符一律拒绝并记日志。

## 2. 本机验证状态（2026-12-08）

| 项 | 结果 |
| --- | --- |
| 原生工具链 | 已装：CMake + Ninja + GCC（MinGW-w64），`%LOCALAPPDATA%\native-toolchain\` |
| DLL 构建 | ✅ `build-jvmti.ps1 -Direct` 构建成功：`out\starsword_jvmti\starsword_jvmti.dll`，**151,781 字节**，SHA-256 `d4c0c34579a0c46df768c5793634c6d18091d15126ae504f18b783b2fcd8b2cb`（MinGW 链接会写入 PE 时间戳，重复链接的 SHA 会变、功能不变） |
| 导出符号 | ✅ `Agent_OnLoad` / `Agent_OnAttach` / `JNI_OnLoad`（objdump 确认） |
| M0 真实联调 | ✅ `selftest/run-m0-selftest.ps1` 通过（19 项检查）：纯 JDK 目标 JVM + 外部进程 attach；日志有 `agent.start`→`agent.getenv ok=1`→`caps.result`（classHook/retransform/getBytecodes 均 1）→`agent.ready`→`classes.summary`→3 条 `hook.callback`（seq/name/len/sha256） |
| 静态自检 | ✅ `selfcheck.ps1`：**548 项检查全绿**（截至 2026-12-10），输出 `SS_JYMTI SELFCHECK OK`（含 dump / check / jniops / watchdog / redefine 覆盖路径静态断言） |
| M2 通用端到端 | ✅ `selftest/run-m2-selftest.ps1` 通过（40 项检查）：load 期指纹命中 -> 字节替换 -> 行为翻转；retransform 路径按指纹安全拒绝；错指纹拒绝且行为不变 |
| 运行期字节导出联调 | ✅ `selftest/run-dump-selftest.ps1` 通过（24 项检查）：`.class` + sidecar SHA（Get-FileHash 一致）+ `dump-index.tsv`（load 与 retransform 两种 mode）；输出 `SS_JYMTI DUMP SELFTEST OK` |
| 运行期已加载类字节回读联调 | ✅ `selftest/run-check-selftest.ps1` 通过（11 项检查）：attach 后才加载的 `Sample` 被延迟 1s 的 agent 线程回读到 `check.class present=1`、`check.bytecodes method=allow len=31 sha12=<...> body=<...>`、`check.done ok=1`；输出 `SS_JYMTI CHECK SELFTEST OK` |
| **M4 jniops 端到端** | ✅ `selftest/run-jniops-selftest.ps1` 通过（**66 项检查**）：6 类操作 + jniopswaitclass 等待/超时用例（get/set static+instance field、call static+instance）全部生效；坏类名走 `jniops.op.fail reason=classNotFound`；默认单轮恰好一条 `jniops.run index=0`；`jniopsRepeat=300/Count=3` 用例产生 3 条 `jniops.run`（index=0/1/2、`atMs` 递增）+ 3 条 `jniops.done run=0/1/2`；目标 `STATE` 由 `flag=false counter=7 ...` 变为 `flag=true counter=142 ... box=100`；输出 `SS_JYMTI JNIOPS SELFTEST OK` |
| **M5 watchdog 端到端** | ✅ `selftest/run-watchdog-selftest.ps1` 通过（**92 项检查**，`-Injection startup`）：覆盖 **retransform 覆盖**与 **redefineClasses 覆盖**两条路径。retransform：tamper 覆盖后 `patch.reapply` 顶回、最终 `STATE GUARD` 仍为 AFTER。redefine：控制组先把未补丁类 redefine 成补丁字节（BEFORE->AFTER，证明 redefine 真的生效），再对已补丁类 redefine 回原字节——**本机 JDK17 实测 RedefineClasses 会经过 ClassFileLoadHook**，`patch.reapply` 在 redefine 调用线程内当场顶回（无 transient revert 窗口），脚本按实测分支断言（若某 VM 上 redefine 绕过 hook，脚本会自动改断言"transient revert -> watchdog 下个周期回放恢复"）。`-Injection attach`（外部 attach，原 M5 用例）保留；输出 `SS_JYMTI WATCHDOG SELFTEST OK` |
| **E6 字段写闸门端到端** | ✅ `selftest/run-fieldwatch-selftest.ps1` 通过（**14 项检查**）：合成夹具写受保护对象的私有字段（字节码 PUT）→ native `FieldModification` 回调 + guard 线程回写 → 字段被压回 `null`；未受保护对象不被误写；`fieldreport` 回调计数；实测回写窗口 **avg≈0.2ms（偶发 15–17ms）**；输出 `SS_JYMTI FIELDWATCH SELFTEST OK`；另含 E6-A 抗篡改用例（清空 Java 侧集合 → `fieldwatch.backup` 灌回） |
| **E6-B 冗余触发端到端** | ✅ `selftest/run-ticktrigger-selftest.ps1` 通过（**9 项检查**）：`tickmethod`/`tickthread`/`tickbridge` → 声明线程上 MethodEntry → JNI 调 Java bridge（calls≈2000）；其它线程不触发；输出 `SS_JYMTI TICKTRIGGER SELFTEST OK` |
| attach 器崩溃回退 | ✅ `tools/jvmti-attach` 自测通过（**145 项**）：新增 `--watch`；注入后目标窗口内死亡 -> `watch.died` + exit 7，存活 -> `watch.ok` + exit 0 |

## 3. 能力清单（M0）

| # | 能力 | 状态 |
| --- | --- | --- |
| 1 | `Agent_OnLoad` / `Agent_OnAttach`，`GetEnv(JVMTI_VERSION_1_2)` | ✅ |
| 2 | `GetPotentialCapabilities` + 逐位 `AddCapabilities`（all_class_hook / retransform / redefine / get_bytecodes；tag_objects / force_early_return / constant_pool 可选） | ✅ |
| 3 | `ClassFileLoadHook` 常驻：seq / mode(load/redef/null-name) / 类名 / 长度 / SHA-256；按运行者前缀采样 + 每类限流 + 全局上限 | ✅ |
| 4 | `GetLoadedClasses`：总数、采样前缀命中数、patchDir 清单里每个 spec 是否已加载 | ✅ |
| 5 | M1 入口：`retransform=<类名,...>` 时在 attach/VMInit 后调 `RetransformClasses`，`GetBytecodes` 回读 before/after 指纹 | ✅（默认关） |
| 6 | patchDir：manifest.tsv 4 列 + `classes/<内部名>.class`，SHA-256 双匹配才替换，不符拒绝 | ✅（默认关） |
| 7 | 独立日志（时间戳/线程/级别）、RawMonitor 串行化、写文件限流 | ✅ |
| 8 | options 解析（逗号/分号、`ss_` 前缀兼容、未知/重复 key 不致命） | ✅ |
| 9 | 自包含 SHA-256（FIPS 180-4）+ 启动自测 | ✅ |
| 10 | CMake / build-win.ps1 / build-linux.sh / selfcheck.ps1 / selftest / PROTOCOL | ✅ |
| 11 | **运行期字节导出**：`dumpDir` + `dumpClasses` -> `<内部名>.class` + sidecar SHA + `dump-index.tsv`；每类/总量双限流 | ✅（默认关） |
| 12 | **运行期已加载类字节回读**：`checkClasses` + `checkDelay` -> `RunAgentThread` 延迟线程 -> `GetLoadedClasses`/`GetClassMethods`/`GetBytecodes` -> `check.class`/`check.bytecodes`/`check.done` | ✅（默认关） |
| 13 | **M4 jniops：JNI 现场读写**：`jniops=<TSV>` + `jniopsAt` -> `RunAgentThread` 延迟线程 -> `GetLoadedClasses` 查类 -> `Get/SetStatic*Field`、`Get/Set*Field`、`Get/Set*MethodID` + `Call*MethodA` -> `jniops.op`/`jniops.op.fail`/`jniops.done`；对象结果用 JNI 全局引用表 | ✅（默认关） |
| 14 | **M5 watchdog：常驻防覆盖**：`watchdog=<ms>` -> 常驻 agent 线程周期对已补丁类 `RetransformClasses`；hook 对 `applied=1` 条目直接回放缓存补丁字节（`patch.reapply`） | ✅（默认关） |

M0–M2 明确**不做**：不主动改方法体（除运行者显式 patchDir 命中）、不做事件层
（MethodEntry/FieldModification）、不做 `SuspendThread`/`StopThread`；M4 只在**运行者声明的成员**上
做 JNI 读写/调用，全部异常捕获、绝不崩 JVM；M5 的周期 retransform 有 CPU/内存代价，默认关闭。

## 4. 目录结构

```
native/starsword_jvmti/
├─ CMakeLists.txt          # 跨平台构建（-DSS_JDK_HOME= 或 JDK_HOME/JAVA_HOME）
├─ build-win.ps1           # Windows：MSVC 直编，或自动 cmake+VS（无工具链时给出步骤）
├─ build-linux.sh          # Linux/macOS：gcc/clang -fPIC -shared/-dynamiclib
├─ selfcheck.ps1           # 无编译器静态自检（含真实 JDK17 头文件 API 对拍）
├─ README.md / PROTOCOL.md
├─ src/
│  ├─ ss_types.h           # 共享类型/常量/全局状态（options、patch 表、dump 表、counters）
│  ├─ ss_util.h/.c         # 字符串/UTF-8 路径/递归建目录/UTC 时间/线程 id/原子计数
│  ├─ ss_sha256.h/.c       # 自包含 SHA-256 + 已知向量自测
│  ├─ ss_log.h/.c          # 独立日志（RawMonitor 串行化）
│  ├─ ss_options.h/.c      # options 解析
│  ├─ ss_patch.h/.c        # patchDir manifest 加载/校验/查表
│  ├─ ss_dump.h/.c         # 运行期类字节导出（.class + sidecar SHA + dump-index.tsv，限流）
│  ├─ ss_check.h/.c        # 运行期已加载类字节回读（RunAgentThread 延迟线程 + GetBytecodes）
│  ├─ ss_jniops.h/.c       # M4：JNI 现场读写执行器（jniops TSV 声明 + RunAgentThread 延迟线程）
│  ├─ ss_watchdog.h/.c     # M5：常驻 hook 防覆盖（周期 RetransformClasses + patch.reapply 回放）
│  ├─ ss_hook.h/.c         # ClassFileLoadHook 探针（热路径；调用 ss_dump 导出原字节 / patch 应用 / patch.reapply）
│  └─ ss_agent.c           # 入口/能力/事件/类统计/M1 retransform/生命周期
└─ selftest/
   ├─ src/starsword/selftest/{DummyMain,Sample,SampleAux,AttachMain,M2TargetMain,M4TargetMain,M4Box,TamperAgent,TamperAttachMain,WatchdogTargetMain}.java
   ├─ run-m0-selftest.ps1    # 真实 M0 联调（外部进程 attach + 日志断言）
   ├─ run-m2-selftest.ps1    # M2 通用端到端（patchDir 行为翻转/拒绝）
   ├─ run-dump-selftest.ps1  # 运行期字节导出（.class/sidecar/dump-index.tsv 断言）
   ├─ run-check-selftest.ps1 # 运行期已加载类字节回读（checkClasses/checkDelay 断言）
   ├─ run-jniops-selftest.ps1    # M4 端到端（jniops 读写字段/调方法 + 目标侧状态断言）
   ├─ run-watchdog-selftest.ps1  # M5 端到端（retransform/redefine 覆盖 -> patch.reapply 顶回；-Injection attach/startup）
   └─ README.md
```

## 5. 构建矩阵

| 平台 | 工具链 | 命令 | 产物 |
| --- | --- | --- | --- |
| Windows x64（**本机已实测**） | CMake + Ninja + GCC（MinGW-w64，工具链目录见 §2） | `powershell -NoProfile -ExecutionPolicy Bypass -File "%LOCALAPPDATA%\native-toolchain\build-jvmti.ps1"` | `...\out\starsword_jvmti\starsword_jvmti.dll` |
| Windows x64 | CMake + VS / MSVC | `cd native\starsword_jvmti; .\build-win.ps1`（或 `-UseCmake`） | `build\starsword_jvmti.dll` |
| Linux x64 | gcc/clang | `JDK_HOME=<JDK17> ./build-linux.sh` | `build/libstarsword_jvmti.so` |
| macOS | clang (Xcode CLT) | `JDK_HOME=<JDK17> ./build-linux.sh` | `build/libstarsword_jvmti.dylib` |

- JDK 定位优先级：`-DSS_JDK_HOME=` / `-JdkHome` > `$env:JDK_HOME` > 本机常见 JDK17 路径 >
  `$env:JAVA_HOME`。构建脚本/CMake 在 JDK 主版本 ≠ 17 时会打印 WARN；
  **注意本机 `$env:JAVA_HOME` 可能指向别的 JDK**，构建时建议显式指定 JDK 17。
- 只用 JDK 头文件 + C 标准库，无第三方库；不链接 `jvm.lib`/`libjvm`。
- Windows 上必须带 `/utf-8`（源码为 UTF-8 中文注释）；CMake 与 build-win.ps1 已加。
- 若被执行策略拦截：`powershell -ExecutionPolicy Bypass -File .\build-win.ps1`；
  Linux/macOS 脚本无执行位时用 `bash build-linux.sh`。

## 6. 导出符号（Windows `.dll`）

| 符号 | 必需性 | 说明 |
| --- | --- | --- |
| `Agent_OnAttach` | **必需**（运行期 attach 通道） | `JNIEXPORT jint JNICALL Agent_OnAttach(JavaVM*, char*, void*)`；返回非 0 = attach 失败可见 |
| `Agent_OnLoad` | **必需**（`-agentpath` 启动通道） | 同签名；本 agent 在 `Agent_OnLoad` 失败时仍返回 0（返回非 0 会终止 VM） |
| `JNI_OnLoad` | 可选（本工程提供空实现） | JVMTI 加载路径不依赖它；提供是为了部分启动器/校验工具"符号可解析"检查，以及误用 `System.load` 时 JVM 能找到标准入口 |
| `Agent_OnUnload` | 可选 | 收尾日志 + 释放 patch 字节（attach 场景 JVM 一般不调用） |

导出双保险：`jni_md.h` 里 `JNIEXPORT = __declspec(dllexport)`，CMake 另开
`WINDOWS_EXPORT_ALL_SYMBOLS`。Linux 下不隐藏符号（否则 `dlsym` 找不到入口）。

## 7. 加载方式（不要用 System.load）

由 JVM 的 agent 机制加载（运行期 attach 或启动参数），不经过 `System.load`：

```text
# 方式 A（推荐，运行期 attach）：外部进程用 JDK Attach API
VirtualMachine.attach(pid)
  .loadAgentPath("<绝对路径>/starsword_jvmti.dll", "<options>")   # 绝对路径
  .detach()

# 方式 B（启动期，仅调试用）
java -agentpath:<绝对路径>/starsword_jvmti.dll=<options> ...
```

- **Windows 上 `loadAgentLibrary(<绝对路径>)` 会报 "Can't find dependent libraries"**（实测），
  用绝对路径时请用 `loadAgentPath`；`loadAgentLibrary("starsword_jvmti")` 仅适用于
  把库放在 `PATH`/`LD_LIBRARY_PATH` 且用库名解析的场景。
- attach 必须是**外部进程**（JVMTI 不允许同 JVM self-attach）；`selftest/run-m0-selftest.ps1`
  演示了 `Start-Process` + `loadAgentPath` 的完整流程。

## 8. options 参考

完整语法/容错规则见 [PROTOCOL.md §2](PROTOCOL.md)。所有 key 大小写不敏感、兼容可选 `ss_` 前缀；
逗号或分号分隔；**列表型 key 的续值可继续用逗号写**（`retransform=a,b` = 两个类名）。

| key | 默认 | 说明 |
| --- | --- | --- |
| `log` | `starsword_jvmti.log` | 独立日志文件路径（UTF-8；Windows 支持中文路径） |
| `logLevel` | `info` | `error`/`warn`/`info`/`debug` |
| `patchDir` | **空** | 补丁目录（manifest.tsv + classes/）；空 = 不替换任何字节 |
| `samplePrefixes` | **空** | 采样点号前缀列表；空 = 不写 hook.callback（DEBUG 只计数）；`*` = 全采样 |
| `retransform` | 空 | M1 入口：attach/VMInit 后对这些类调 `RetransformClasses` 并回读字节码 |
| `dumpDir` | **空** | 运行期字节导出目录；空 = 不导出。非空时还需 `dumpClasses`；见 §11 |
| `dumpClasses` | **空** | 导出前缀列表（点号前缀，`*` = 全部）；空 = 一个类都不导出 |
| `maxDumpClass` | `2` | 每个类最多导出几次（0 = 不导出）；retransform 会覆盖同名文件、index 追加历史 |
| `maxDumpFiles` | `200` | 导出 `.class` 文件总数上限，到顶写一条 `dump.limit` |
| `maxPerClass` | `3` | 每个类名最多写几条 `hook.callback`（0 = 只计数不写） |
| `maxTotal` | `20000` | hook 采样日志全局上限，到顶写一条 `log.cap`；也作为 `check.bytecodes` 行上限（取 `min(500, maxTotal)`） |
| `selftest` | `1` | 启动时做 SHA-256 已知向量自测；失败则禁用 patchDir 替换 |
| `checkClasses` | **空** | 运行期回读目标类名列表（点号/斜杠均可，最多 16 个）；空 = 不创建延迟回读线程 |
| `checkDelay` | `30` | 延迟多少秒后回读（`0..3600`，0 = attach 后立即）；见 §11.5 |
| `jniops` | **空** | M4：jniops 操作声明文件（运行者本地 TSV，见 §11.6）；空 = 不读文件、不起线程 |
| `jniopsAt` | `10` | M4：attach 后延迟多少秒执行 jniops（`0..3600`，0 = 立即） |
| `jniopsWaitClass` | **空** | M4：执行前等待这些类全部已加载（点号/斜杠，逗号分隔，最多 16）；空 = 不等待 |
| `jniopsTries` | `0` | M4：等待最大轮询次数（`0..100000`；0 = 按 `jniopsInterval` 轮询到 60s 超时上限） |
| `jniopsInterval` | `1000` | M4：等待轮询间隔毫秒（`100..60000`） |
| `jniopsRepeat` | `0` | M4：多时刻快照轮间隔毫秒（`0` 或 `100..600000`）；`0` = 只执行一轮（默认，行为与旧版一致） |
| `jniopsRepeatCount` | `1` | M4：同一 attach 内总执行次数（`1..64`，含第一轮）；仅在 `jniopsRepeat>0` 时生效 |
| `watchdog` | `0` | M5：防覆盖周期毫秒（`0` 或 `100..3600000`）；0 = 不创建常驻线程、行为不变；见 §11.7 |
| `snapshot` | `1` | JVMTI 表私有快照：GetEnv 成功后 `memcpy` 整张 `jvmtiInterface_1_`，写类/查类/注册回调优先走副本；`0` = 全部走原 env；失败 fail-open（只记 WARN）；见 §11.12 |
| `snapshottest` | `none` | **取证开关**：`getversion` 时在同一函数内短暂替换 `GetVersionNumber` 槽并完整还原；发布形态不得开启；见 §11.12 |
| `tablewatch` | `0` | 只读表变化观测：`0` 或 `100..3600000` 毫秒；复用 watchdog 常驻线程逐槽比对"当前表 vs 快照"，只记 `jvmti.table.changed/restored`，绝不修表；见 §11.12 |
| `baselineDir` | **空** | M-E：类字节基线目录（`manifest.tsv` + `<点号内部名>.class`）；空 = 不加载基线、行为不变；见 §11.8 |
| `verify` | `0` | M-E：周期完整性检测间隔毫秒（`0` 或 `500..3600000`）；0 = 不创建检测线程、行为不变 |
| `restore` | `1` | M-E：检测到 drift 时是否用基线整类字节自动恢复；`0` = 只检测不恢复（对照/取证模式） |
| `invariants` | **空** | M-E-b：结构/事件不变量数据文件（运行者本地 TSV，4~6 列；第 6 列是 M-E-c restore）；空 = 不读文件、不起检测线程、行为不变；见 §11.9 |
| `invariantms` | `2000` | M-E-b：不变量周期检测间隔毫秒（`0` = 关闭；非 0 范围 `500..3600000`） |
| `invariantrestore` | `1` | M-E-c：`1` = 文件里声明了 restore 列即自动恢复；`0` = 全局只检测不恢复 |
| `invariantrestoremax` | `3` | M-E-c：每行最多恢复次数（`0..1000`）；`0` = 该行只报告不恢复；超限/连续失败 3 次停止该行恢复并记 `invariant.restore.limit` |

示例（中性占位符）：

```text
log=C:\tmp\agent.log,samplePrefixes=com.example.,maxPerClass=3,maxTotal=2000
patchDir=C:\tmp\spec,retransform=com.example.Target
dumpDir=C:\tmp\dump,dumpClasses=com.example.,maxDumpClass=2,maxDumpFiles=200
checkClasses=com.example.Target,com.example.Other,checkDelay=30
jniops=C:\tmp\spec\jniops.tsv,jniopsAt=10
jniops=C:\tmp\spec\jniops.tsv,jniopsAt=2,jniopsRepeat=2000,jniopsRepeatCount=4
patchDir=C:\tmp\spec,watchdog=2000
baselineDir=C:\tmp\baseline,verify=1000,restore=1
invariants=C:\tmp\spec\invariants.tsv,invariantms=2000
```

## 9. 运行行为与时序（一次 attach）

1. 解析 options -> 打开独立日志 -> SHA-256 自测 -> 扫描 patchDir（默认空，记 `patch.disabled`）
   -> 初始化 dumpDir（默认空，记 `dump.disabled`；配置了则递归建目录并记 `dump.config`）；
2. `GetEnv(JVMTI_VERSION_1_2)`（失败：`agent.getenv ok=0`，attach 返回 10）；
2.5. **立即取 JVMTI 表快照**（`snapshot=1` 默认）：`memcpy` + 校验 6 个关键槽；
   可选 `snapshottest=getversion` 做一次"锁表后快照仍可用"的取证自测；记 `jvmti.snapshot` / `jvmti.version`；
3. `CreateRawMonitor` 串行化日志与 dump 文件写入（各自一把锁；失败降级为无锁，不致命）；
4. `GetPotentialCapabilities` -> 逐位 `AddCapabilities`（每条 `caps.add`，缺能力写 `caps.degraded`）；
5. `SetEventCallbacks` + `Enable(ClassFileLoadHook/VMInit/VMDeath)`；
6. attach 模式立即执行：`GetLoadedClasses` 统计（`classes.summary` / `classes.prefix` / `classes.spec`），
   再按 `retransform=` 做 M1 回读（默认跳过，写 `retransform.skip reason=notConfigured`）；
   最后若 `checkClasses` 非空，用 `RunAgentThread` 起延迟回读线程（`check.start`，本线程立即返回）；
   若 `jniops` 非空，起 jniops 延迟执行线程（`jniops.start`）；若 `watchdog>0` 且有 patchdir 条目，
   起 watchdog 常驻线程（`watchdog.start`）——三者都是独立 agent 线程，不阻塞本线程；
7. 之后每次类字节定型都会进 hook：命中运行者采样前缀才写 `hook.callback`（限流），
   patchDir 声明且原始指纹命中的类会被替换为预生成字节（`patch.apply`），
   **dumpClasses 命中的类**会在替换前把收到的原字节导出（`dump.file`，限流）；
   M5 启用时，对已成功应用补丁的类在任何 retransform 回调里直接回放缓存补丁字节（`patch.reapply`）；
8. 延迟回读线程在 `checkDelay` 秒后独立执行：`GetLoadedClasses` 找类 -> 逐方法 `GetBytecodes`
   -> `check.class` / `check.bytecodes` / `check.done`（全程不阻塞其它线程）；
9. jniops 线程在 `jniopsAt` 秒后按声明文件逐条执行 JNI 字段读写/方法调用
   （`jniops.run` / `jniops.op` / `jniops.op.fail` / `jniops.done`），对象结果用全局引用表保存、
   每轮结束时释放；若配置 `jniopsRepeat`/`jniopsRepeatCount`，同一 attach 内按固定间隔重复执行
   多轮（每轮一条 `jniops.run` + 一条 `jniops.done`）；
10. watchdog 线程每 `watchdog` 毫秒对已补丁且已加载的类做一次 `RetransformClasses`
    （`watchdog.tick`），把对手可能的覆盖在下一个周期顶回补丁值；
11. `verify` 线程每 `verify` 毫秒枚举已加载类，对 `baselineDir` 声明的类做 `GetBytecodes`
    方法字节码指纹比对（首次探测记 `verify.capture`，之后不一致记 `verify.drift`）；
    `restore=1` 时对 drift 类 `RetransformClasses`（`restore.start`），hook 用基线整类字节顶回
    （`restore.apply`），线程随后记 `restore.done`/`restore.fail`；
12. `invariantms` 线程每 `invariantms` 毫秒按 `invariants` 文件逐行执行只读 probe
    （`GetLoadedClasses` 一次快照 + JNI 字段读/方法调用，支持 `save=`/`ref:` 跨行引用），
    用 matcher 比对并记 `invariant.tick`；状态翻转时记 `invariant.drift` / `invariant.recovered`，
    单行失败记 `invariant.error` 后继续；
13. **M-E-c** 自动恢复：声明了 restore 列的行首次成功求值时捕获基线（`invariant.baseline`），
    drift 且未超限时执行 restore 写动作 + 立即复探（`invariant.restore`），复探成功则下一轮 tick
    记 `invariant.recovered`；达到次数上限/连续失败记 `invariant.restore.limit` 并停止该行恢复。

> **时序要点（M0 实测）**：`ClassFileLoadHook` 只对 hook **注册之后**发生的类加载/retransform 生效。
> 若目标类在 attach 之前已加载，需用 `retransform=<类名>` 主动触发一次；或等运行期新类加载。
> `selftest/` 的 dummy 就是"attach 后再加载采样类"来稳定断言 load 期 hook.callback 的。

## 10. patchDir 契约（M2 入口）

```text
patchDir/
├─ manifest.tsv     # UTF-8：internalName<TAB>origClassSha256Hex<TAB>patchedClassSha256Hex<TAB>methodCount
├─ classes/<点号内部名>.class
└─ fingerprints.json  # 人类可读明细（C 侧不解析）
```

- 匹配：hook 里对**收到的原始类字节**算 SHA-256（小写 hex），与 manifest 的 `origClassSha256Hex`
  相等才替换为 `classes/<内部名>.class` 的字节；不符则 `patch.reject`（含期望/实际指纹前 12 位）并原样放行。
- 加载期校验 `patchedClassSha256Hex` 与类文件内容一致；manifest 可写 `# sha256` 算法注释，
  显式声明其它算法会拒绝全部补丁（必须与生成补丁的工具算法一致）。
- 细则与事件字段见 [PROTOCOL.md §4](PROTOCOL.md)。示例（中性占位符）：

```text
com.example.Target	<64-hex 原始类指纹>	<64-hex 补丁类指纹>	1
```

## 11. 运行期字节导出（dumpDir / dumpClasses）

> 解决"开发 jar 的 SHA-256 对不上真机"的问题：真机类常被 SRG/混淆/重构处理，离线补丁工具需要
> **运行期真实类字节**来生成 `patchDir` 的 `origClassSha256Hex`。`dumpDir` 把
> `ClassFileLoadHook` 收到的**原字节（patchDir 替换之前）**原样落盘。

```text
dumpDir/
├─ com.example.Target.class          # 点号内部名 + .class（收到的原始字节）
├─ com.example.Target.class.sha256   # 64 位小写 hex + 换行（文件字节的 SHA-256）
├─ com.example.Other.class
├─ com.example.Other.class.sha256
└─ dump-index.tsv                    # 追加写：sha256<TAB>mode<TAB>internalName<TAB>length<TAB>isa=...
```

- **两种 mode 都导出**：`load`（首次加载期字节）与 `retransform`（`RetransformClasses` 回调里
  JVM 给的**重构字节**，实测常与磁盘 class 不同——这正是要喂给离线工具的运行期字节）。
  同类的 retransform 导出会覆盖同名 `.class`，但 `dump-index.tsv` 追加两行保留 load/retransform 历史；
- **安全边界**：只有 `dumpDir` 非空 + `dumpClasses` 非空 + 类名命中前缀才写文件（`*` = 全部）；
  每类最多 `maxDumpClass` 次（默认 2）、总文件最多 `maxDumpFiles` 个（默认 200）；
  写失败只记 `dump.fail` 并继续，**不影响类字节放行**；
- 数组类 / `name==NULL` 的隐藏类不导出（无稳定文件名）；文件名里的非法字符替换为 `_`；
- 文件 IO 收口在 `src/ss_dump.c`，由 `g_ss.dump_lock`（RawMonitor）串行化；hook 内**没有**
  `fopen`/`malloc`，也不做 `RetransformClasses`/`GetBytecodes`/JNI 调 Java；
- `dumpDir` 在初始化期递归创建一次；相对路径按**目标 JVM 工作目录**解析，建议 attach 时传绝对路径，
  并避免路径里出现 `,`/`;`（会破坏 options 分段）。

契约与 `dump-index.tsv` 字段见 [PROTOCOL.md §4.3](PROTOCOL.md)。示例（中性占位符）：

```text
<64-hex dumped sha256>	load	com.example.Target	1234	isa=load
<64-hex dumped sha256>	retransform	com.example.Target	1234	isa=retransform
```

## 11.5 运行期已加载类字节回读（checkClasses / checkDelay）

> 解决"M1 的 `retransform=` 只覆盖 attach 那一刻已加载的类"的问题：目标类常常在 attach 之后
> 才被游戏/服务端加载，此时用 `checkClasses` 让 agent 在 **attach 后延迟 `checkDelay` 秒**再回读
> 已加载类的方法字节码，用来**证明运行期补丁确实被 JVM 接受**（加载后的方法体变成补丁后的常量返回）。

机制（实现：`src/ss_check.c`）：

1. `checkClasses` 为空 -> `check.disabled reason=notConfigured`（DEBUG），**不创建线程**，行为不变；
2. 非空 -> attach/VMInit 后的 post-init 阶段用 JVMTI `RunAgentThread` 创建**独立 agent 线程**
   （按规范先用 JNI `NewObject` 新建 `java.lang.Thread` 实例作为 `thread` 参数，
   `JVMTI_THREAD_NORM_PRIORITY`），`Agent_OnAttach` 立即返回，
   **不阻塞 Attach Listener / Server 线程**；写 `check.start delay=<秒> classes=<n> ...`；
3. agent 线程睡 `checkDelay` 秒（`ss_sleep_ms`，不持任何锁），然后 `GetLoadedClasses`
   + `GetClassSignature` 按"点号转斜杠"匹配每个目标类；
4. 找到 -> `check.class index=<i> name=<点号类名> present=1 methods=<n>`；找不到 -> `present=0`；
5. 对命中类的每个方法（每类最多 200 个）`GetMethodName` + `GetBytecodes`，写
   `check.bytecodes class=<类> method=<方法> desc=<签名> len=<字节数> sha12=<SHA-256 前 12 位> body=<前 32 字节 hex>`；
6. 最后 `check.done ok=1 classes=<配置数> present=<命中数> bytecodes=<回读方法数> skipped=<跳过数> lineCap=<上限> loadedTotal=<已加载类总数>`。

限流与安全：

- 每类最多 200 个方法（`SS_CHECK_MAX_METHODS`）；`check.bytecodes` 行数上限 `min(500, maxTotal)`，
  到顶记一条 `check.limit reason=lineCap` 并停止回读（不再增长日志）；
- `can_get_bytecodes` 缺失时该步骤整体跳过（`check.limit reason=no_get_bytecodes`），不 crash；
- 不做 `SuspendThread`/`StopThread`；`jclass` 只在该线程的 JNI 局部引用帧内使用；
- agent 线程只读 options + 写日志（RawMonitor 串行化），计数用原子自增。

如何用它验证"真机补丁生效"：patchDir 命中后目标类的**下一次加载**方法体已是补丁字节；
attach 后等该类加载完成（可配合 `dumpDir`/`samplePrefixes` 观察），把类名填进 `checkClasses`，
`checkDelay` 给足（默认 30s），然后看 `check.bytecodes` 里目标方法的 `len`/`sha12`/`body` 是否等于
补丁类文件里对应方法的 Code（例如 `iconst_1; ireturn`）。与 `retransform=` 相比，它不依赖
"attach 时类已加载"，也不改字节、只回读。

```text
event=check.start delay=1 classes=1 maxMethodsPerClass=200 maxLines=500 mode=RunAgentThread
event=check.class index=0 name=starsword.selftest.Sample present=1 methods=3
event=check.bytecodes class=starsword.selftest.Sample method=allow desc=()Z len=<n> sha12=<12hex> body=<hex>
event=check.done ok=1 classes=1 present=1 bytecodes=3 skipped=0 lineCap=500 loadedTotal=<n>
```

## 11.6 M4：JNI 现场读写执行器（jniops / jniopsAt）

> 解决"Java 反射/VarHandle/Unsafe 被 caller 判据拦截"的问题：agent 用 JNI 在**目标 JVM 内部**
> 直接读写字段、调用方法，不受 Java 侧访问检查限制。与 patchDir 一样是通用工具：
> **操作完全由运行者本地声明文件驱动**，agent 不内置任何类名/方法名/指纹。

`jniops=<TSV 文件>`（UTF-8 无 BOM，空行与 `#` 忽略；TAB 分列）：

```text
getstaticfield    <classDot>  <field>   <desc>
setstaticfield    <classDot>  <field>   <desc>  <value>
getinstancefield  <refId>     <field>   <desc>
setinstancefield  <refId>     <field>   <desc>  <value>
callstatic        <classDot>  <method>  <desc>  [arg...]
callinstance      <refId>     <method>  <desc>  [arg...]
```

- `<classDot>`：点号内部名（也接受斜杠）；`<refId>`：前面某个返回对象结果的 get/call 的 **op 序号（0 基）**；
- `value`/`arg`：`bool:true`/`bool:false`（也接受裸 `true`/`false`）、`int:N`、`long:N`、`float:N.N`、
  `double:N.N`、`string:<整段文本>`、`null`、`ref:<opIndex>`；参数个数必须与 descriptor 一致；
- 上限：操作 ≤ 256、单 call 参数 ≤ 8、全局引用 ≤ 256。

机制（实现：`src/ss_jniops.c`）：

1. 初始化期解析文件（`jniops.config file=.. ops=N skipped=.. delay=..`）；未配置/空文件记
   `jniops.disabled` 且**不起线程**；
2. post-init 阶段 `RunAgentThread` 起独立 agent 线程，睡 `jniopsAt` 秒后执行（不阻塞 Attach Listener）；
   若配置了 `jniopsWaitClass`，在延迟之后、执行操作之前先轮询等待目标类全部加载（见 §11.6 等待语义）；
3. **多时刻快照（可选）**：`jniopsRepeat=0`（默认）只执行一轮；`jniopsRepeat>0` 时同一 attach 内
   先执行第 0 轮，之后每 `jniopsRepeat` 毫秒执行一轮、共 `jniopsRepeatCount` 轮（上限 64）。
   每轮执行前记 `jniops.run index=<0基> atMs=<相对 attach 的毫秒>`，每轮结束各自记
   `jniops.done ... run=<0基>`；轮间睡眠按 100ms 切片检查 `shutting_down`，VM 退出时立即停止；
4. 类查找用 `GetLoadedClasses` + `GetClassSignature`（**不用 FindClass**：ModLauncher GAME 层类加载器
   不一定能从 agent 线程解析目标类）；一次扫描快照复用给该轮全部操作；
5. 每操作独立容错：JNI 异常一律 `ExceptionClear` + `jniops.op.fail`（`reason` 如 `classNotFound` /
   `fieldNotFound` / `methodNotFound` / `badValue` / `refInvalid` / `badSyntax` / `exception`），继续下一个；
6. 对象/字符串结果 `NewGlobalRef` 存入按 op 序号索引的全局引用表，每轮结束时统一 `DeleteGlobalRef`；
7. 每轮汇总 `jniops.done ok=1 ops=<n> okOps=<n> failed=<n> refs=<n> loadedTotal=<n> run=<0基>`。

`jniops.op` 的 `result=` 编码：`bool:true/false`、`int:N`、`long:N`、`float:N`、`double:N`、
`string:<内容>`、`object:<点号类名>`、`null`、`none`（void / set 操作）。
字段/方法/类型与事件字段的机器可解析契约见 [PROTOCOL.md §4.6](PROTOCOL.md)。

安全纪律：只操作运行者明确声明的成员；全部异常捕获，**绝不把异常抛回 VM、绝不崩 JVM**；
hook 内不调 JNI。

## 11.7 M5：常驻 hook 防覆盖（watchdog / patch.reapply）

> 解决"补丁生效后，对手再 redefine/retransform 把方法改回去"的问题。两层保护：

1. **hook 层（总是生效，只要有 patchdir 且该条目曾成功应用补丁）**：
   补丁在 load 期命中后给 manifest 条目打 `applied=1`；之后任何 **retransform/redefine** 回调再看到该类，
   **不再比对原始指纹**，而是直接回放缓存补丁字节，记 `patch.reapply ... refuse=0`。
   对手通过 retransform 改回去会被立即顶回。`reapplyCount<=10` 或每 100 次打印一条（防刷屏）。
2. **watchdog 层（`watchdog=<ms>` 且 patchdir 有条目时启用）**：
   `RunAgentThread` 起常驻线程，每 `<ms>` 对 manifest 里 `applied=1` 且已加载、`IsModifiableClass`
   为真的类做一次 `RetransformClasses`（`watchdog.start` / `watchdog.tick` / `watchdog.skip` /
   `watchdog.done`），强制当前定义再经过一次 hook，从而触发第 1 层回放。
   这样即使对手用了让 hook 观测不到的覆盖路径，下一个周期也会被压回。

> **redefineClasses 覆盖路径（2026-12-09 离线 e2e 实测）**：`selftest/run-watchdog-selftest.ps1`
> 新增 `TamperAgent mode=redefine`（`Instrumentation.redefineClasses` 直接把已补丁类换回磁盘原始字节）。
> **本机 JDK17 HotSpot 实测：hook 已启用时 RedefineClasses 会经过 ClassFileLoadHook**，因此第 1 层在
> `redefineClasses()` 调用线程内就完成 `patch.reapply`，行为不会出现"变回原值"的窗口
> （`redefine-off` 用例同样成立：即使 watchdog=0，第一层也拦截了 redefine）。
> 脚本对两种实现事实都做了断言分支：若某 VM 上 redefine **绕过** hook，则行为会短暂变回原值，
> 此时断言 watchdog 下一个 tick 的 `patch.reapply` 把行为压回补丁值（并给出恢复延迟上限）。
> 控制组（无 patchdir，把未补丁类 redefine 成补丁字节）证明 `redefineClasses` 本身真的改变行为，
> 排除"redefine 没生效"的假阳性。

- 默认 `watchdog=0` -> `watchdog.disabled reason=notConfigured`（DEBUG），**不创建线程，行为与 M2 一致**；
- 代价：周期越短、补丁类越多，`RetransformClasses` 的 CPU/内存开销越大；建议只在需要防覆盖时开启，
  周期取秒级；失败只 `watchdog.skip`，不中断；VM 退出时线程静默退出；
- 契约见 [PROTOCOL.md §4.7](PROTOCOL.md)。

## 11.8 M-E：类字节基线 + 周期完整性检测 + 自动恢复（baselineDir / verify / restore）

> 交接文档 §12.6 M-E-a / §12.11 C 的落地：**先做检测+恢复，Win32 外部窗口不做**。
> 目标：对手运行期用 redefine/retransform 篡改本模组/模板类的方法体时，native 侧能周期发现
> 并用基线整类字节顶回；`restore=0` 可只检测取证、`verify=0`/无基线时完全关闭（默认）。

**基线目录（运行者本地声明，仓库不放真实目标）：**

```text
baselineDir/
├─ manifest.tsv                 # UTF-8 无 BOM、无表头：internalName<TAB>sha256Hex（.class 文件 SHA）
└─ <点号内部名>.class           # 基线整类字节（恢复时的 replacement）
```

**三层职责（与 M5 的分工一致）：**

1. `ss_baseline.c`：初始化期加载 manifest + 类字节、校验 SHA、建 O(1) 哈希索引；坏条只记日志跳过；
2. `ss_verify.c`（`verify=<ms>` 且基线非空时启用）：`RunAgentThread` 起常驻线程，周期枚举已加载类，
   只处理基线条目对应的类；对每个方法 `GetBytecodes` 计算"方法字节码多重集指纹"
   （`SHA-256(name+':'+desc+':'+SHA-256(bytecodes))`，排序后整体再 SHA-256），首次探测捕获为运行期基线
   （`verify.capture`），之后不一致 -> `verify.drift`；`restore=1` 时调用 `RetransformClasses`
   并置一次性 `restore_pending` 标记（`restore.start`）；
3. `ss_hook.c`：在 retransform/redefine 回调里看到 `restore_pending` 的基线类时，`Allocate` + 复制
   **基线整类字节**作为 replacement（`restore.apply`）；补丁条目优先（`patch.reapply` 不变）。

> **为什么检测用 GetBytecodes 而不是整类字节 SHA（实测结论）**：HotSpot 的 retransform 回读字节
> 是 JVM 重构字节（与磁盘 class 的 SHA 不同，见 §15.9），直接比整类 SHA 会误报；而 `GetBytecodes`
> 在同一进程内对同一类定义稳定、对 redefine/retransform 的方法体改动敏感。因此 manifest 的 SHA-256
> 用于**加载期校验基线文件**，真正的运行期比对基准是首探捕获的**方法字节码指纹**。
> 局限：只覆盖方法体（Code 属性）篡改；字段/注解/常量池层面与"首探之前已被篡改"的类不在本闭环内
> （详见 §15 与 PROTOCOL §4.8）。

**实测（`selftest/run-verify-selftest.ps1`，`-Injection startup` 与 `-Injection attach` 均 77 项全绿）**：

```text
event=baseline.load name=starsword.selftest.Guard len=378 sha12=<12hex>
event=verify.start intervalMs=500 baselines=1 restore=1 maxMethods=200 mode=RunAgentThread
event=verify.capture name=starsword.selftest.Guard methods=4 sha12=47efeb743235 baselineLen=378
event=verify.drift name=starsword.selftest.Guard methods=4 expectedSha12=47efeb743235 actualSha12=9a6c7833a231 driftCount=1
event=restore.start name=starsword.selftest.Guard reason=verifyDrift expectedSha12=<12hex> actualSha12=<full> methods=4
event=restore.apply seq=130 mode=retransform name=starsword.selftest.Guard len=378 baselineSha12=<12hex> restoreCount=1
event=restore.done name=starsword.selftest.Guard ok=1 applied=1 baselineLen=378 baselineSha12=<12hex> elapsedMs=0
# 目标侧：tamper 把 Guard 改成 AFTER 后，restore 生效，最后 STATE 回到 BEFORE
RESULT GUARD allow=false limit=1 untouched=5
STATE GUARD allow=false limit=1 untouched=5   # 恢复后
```

- 默认 `verify=0` / `baselineDir` 空 -> `verify.disabled` / `baseline.disabled`（DEBUG），
  **不加载基线、不创建线程，行为与 M5 一致**；
- 与 M5 可同时开启：patchdir 命中的类由 `patch.reapply` 负责，基线检测对其跳过
  （`verify.skip reason=patchManaged`），避免两套字节互顶；
- 契约见 [PROTOCOL.md §4.8](PROTOCOL.md)。

## 11.9 M-E-b / M-E-c：结构/事件不变量周期检测 + drift 自动恢复（invariants / invariantms）

> 交接文档 §12.6 M-E 的"检测 + 恢复"部分（类字节恢复由 §11.8 的 M-E-a 负责，Win32 外部窗口不做）。
> 把"运行期结构身份 / 对象成员 / 事件与计数状态"变成**运行者声明的数据文件**，由 native agent
> 周期核对（M-E-b）；M-E-c 再按第 6 列 restore 自动恢复（写动作同样由运行者声明）。代码零目标名。

**不变量文件（UTF-8 TSV，`#` 整行注释、空行忽略，每行 4~6 列；M-E-c 的第 6 列见 §11.9.1）：**

```text
name <TAB> probe <TAB> matcher <TAB> expected [<TAB> flags] [<TAB> restore]
```

- `probe` 复用 §4.6 jniops 的**单条只读操作**语法：`getstaticfield` / `getinstancefield` /
  `callstatic` / `callinstance`，参数用 `key=value`（`class=`、`name=ref:<别名>`、`member=`、
  `desc=`、`a0..a7=`）；`save=<别名>` 把本行对象结果命名，后续行可 `ref:<别名>` 引用
  ⇒ "先取 static 对象、再读它的成员/运行时类"可以跨行表达；
- `matcher`：`equals` / `notEquals` / `contains` / `notContains` / `present` / `absent` / `regex`
  （`regex` 是受限正则：字面量 `.` `*` `+` `?` `^` `$`、字符类 `[...]`、`\d \w \s` 等；
  不支持分组/选择）；
- `actual` 值编码与 §4.6 完全一致：`int:N`、`bool:true`、`string:<内容>`、
  **`object:<点号运行时类名>`**（结构身份判据就靠它）、`null`、`none`；
- `flags` 可选 `once`：该行只在第 1 轮检查一次。

示例（中性占位符）：

```text
marker.class    getstaticfield class=com.example.Holder member=marker desc=Ljava/lang/Object; save=marker    equals    object:com.example.Impl
marker.identity callstatic class=java.lang.System member=identityHashCode desc=(Ljava/lang/Object;)I a0=ref:marker    regex     ^int:[0-9]+$
map.object      getstaticfield class=com.example.Holder member=map desc=Ljava/util/HashMap; save=map    present
map.size        callinstance name=ref:map member=size desc=()I    equals    2
counter         getstaticfield class=com.example.Holder member=counter desc=I    equals    7
```

**实现分工（与 M-E-a 一致的三层结构）：**

1. `ss_invariant.c` 初始化期解析文件（纯文件 IO，条目 ≤128）；解析失败只记
   `invariant.error round=0 reason=badProbe` 并跳过该行；全部失败 -> `invariant.disabled reason=badFile`；
2. post-init 用 `RunAgentThread` 起常驻线程，每 `invariantms` 毫秒一轮（与 verify/watchdog/jniops
   线程互不阻塞）：`GetLoadedClasses` 一次类快照 -> 逐行 probe（`save=` 建当轮 ref 表，对象用
   JNI 局部引用保存、轮末统一释放）-> matcher 比对 -> `invariant.tick`；
3. 状态机 `unknown -> ok/drift/error`，**只在状态翻转时**记 `invariant.drift` /
   `invariant.recovered`（避免每轮刷屏）；`invariant.error` 连续失败只在首次翻转记；
   `invariant.tick` 带健康计数器 `hookCallbacks` / `patchApplies` / `watchdogTicks`。

**实测（`selftest/run-invariant-selftest.ps1`；M-E-b 6 组检测用例 + M-E-c 5 组恢复用例；
`-Injection startup` 153 项、`-Injection attach` 147 项全绿）：**

```text
event=invariant.config file=<...>/ok.tsv entries=5 skipped=0
event=invariant.start entries=5 intervalMs=500 mode=RunAgentThread
event=invariant.tick round=2 intervalMs=500 checks=5 ok=5 drift=0 error=0 recovered=0 tookMs=0 hookCallbacks=274 patchApplies=0 watchdogTicks=0 loadedTotal=813
event=invariant.drift round=3 name=marker.class expected=object:starsword.selftest.inv.A actual=object:starsword.selftest.inv.B prevActual=object:starsword.selftest.inv.A line=1
event=invariant.drift round=3 name=map.size expected=2 actual=int:3 prevActual=int:2 line=4
event=invariant.drift round=3 name=counter expected=7 actual=int:0 prevActual=int:7 line=5
event=invariant.recovered round=4 name=marker.class actual=object:starsword.selftest.inv.A prevActual=object:starsword.selftest.inv.B
# 目标侧（模拟外部结构篡改 -> 还原）
BASELINE marker=starsword.selftest.inv.A mapSize=2 counter=7
MUTATED marker=starsword.selftest.inv.B mapSize=3 counter=0
RESTORED marker=starsword.selftest.inv.A mapSize=2 counter=7
```

- 默认 `invariants` 空 / `invariantms=0` -> `invariant.disabled`（DEBUG），**不读文件、不建线程，
  行为与 M5 一致**；
- 与 M-E-a 互补：M-E-a 看**类字节**（方法字节码指纹），M-E-b 看**对象/字段/方法返回值**层面的
  结构不变量；两者可同时开启（互不共享状态）；
- 已知边界：检测的是"每轮探测时的当前值"；`object:` 只给运行时类名（身份稳定性用
  `System.identityHashCode` 类探针 + `regex`/`equals`）；只读探测（`set*` 记 `badProbe`）；
  首轮目标类未加载时会先记一次 `invariant.error reason=notFound`，类加载后自动转 ok/drift；
- 契约见 [PROTOCOL.md §4.9](PROTOCOL.md)。

### 11.9.1 M-E-c：不变量 drift 自动恢复（restore 列 / invariantrestore / invariantrestoremax）

> 在 M-E-b 检测之上加**运行者声明的恢复动作**：不变量文件第 6 列写一个写动作 spec
> （`setstaticfield`/`setinstancefield` 为主，也允许 `callstatic`/`callinstance`），
> `value=baseline` 表示"本行首次成功探测捕获的基线值"。代码仍零目标名；**只检测不恢复的旧文件
> 行为完全不变**（没写 restore 列 = 检测模式）。

**文件格式（列 6 = restore；兼容旧 4~5 列；第 5 列若直接以恢复 op 名开头则视为 restore）：**

```text
name <TAB> probe <TAB> matcher <TAB> expected [<TAB> flags] [<TAB> restore]
```

```text
marker.class   getstaticfield class=com.example.Holder member=marker desc=Ljava/lang/Object; save=marker   equals   object:com.example.Impl                    setstaticfield class=com.example.Holder member=marker desc=Ljava/lang/Object; value=baseline
counter        getstaticfield class=com.example.Holder member=counter desc=I                                 equals   7                                            setstaticfield class=com.example.Holder member=counter desc=I value=baseline
```

- 多个动作用 `|` 分隔（或用"后接恢复 op 名的 `;`"；JVM descriptor 本身含 `;`，不做无条件分号切分）；
  最多 4 个，按顺序执行，第一个失败即停止；
- `value=ref:<别名>` / `aN=ref:<别名>` 可引用当轮 ref 表；`value=baseline` / `aN=baseline` 用本行基线。

**流程：**

1. 声明了 restore 的行**首次成功求值**时捕获基线（标量存 typed 值，对象/字符串存 JNI 全局引用），
   记一次 `invariant.baseline name=... actual=...`；
2. drift 且 `invariantrestore=1`、`invariantrestoremax>0`、该行未达上限 -> 执行 restore 动作
   （异常隔离；失败记 `invariant.restore.fail`）-> **立即复探同一 probe** ->
   记 `invariant.restore name=... ok=0|1 before=... after=... baseline=... attempt=N tookMs=...`；
3. 复探成功 -> 下一轮 tick 自然记 `invariant.recovered`；每轮每行最多一次恢复，避免同轮反复写；
4. 上限：每行累计恢复 ≤ `invariantrestoremax`（默认 3）且连续失败 3 次也停止；超限只记一次
   `invariant.restore.limit name=... reason=maxAttempts|consecutiveFailures attempts=N`；
5. `invariantrestore=0` 或 `invariantrestoremax=0`：只检测（有 drift、无 `invariant.restore`）；
6. 每次尝试都做 JNI 异常捕获，任何失败都不崩 JVM、不影响其它行。

**实测（`selftest/run-invariant-selftest.ps1`；`-Injection startup` 153 项、`-Injection attach` 147 项全绿）**：

```text
event=invariant.start entries=5 intervalMs=500 restore=1 restoreMax=3 mode=RunAgentThread
event=invariant.baseline name=marker.class actual=object:starsword.selftest.inv.A line=1
event=invariant.baseline name=map.object actual=object:java.util.LinkedHashMap line=3
event=invariant.baseline name=counter actual=int:7 line=5
event=invariant.drift round=3 name=marker.class expected=object:...A actual=object:...B prevActual=object:...A line=1
event=invariant.restore name=marker.class ok=1 before=object:starsword.selftest.inv.B after=object:starsword.selftest.inv.A baseline=object:starsword.selftest.inv.A attempt=1 tookMs=0
event=invariant.restore name=map.object ok=1 before=object:java.util.HashMap after=object:java.util.LinkedHashMap baseline=object:java.util.LinkedHashMap attempt=1 tookMs=0
event=invariant.restore name=counter ok=1 before=int:0 after=int:7 baseline=int:7 attempt=1 tookMs=0
event=invariant.recovered round=4 name=marker.class actual=object:starsword.selftest.inv.A prevActual=object:starsword.selftest.inv.B
# 目标侧：只做替换、从不自己还原；最终 STATE 回到 A/2/7 = native 侧恢复生效
BASELINE marker=starsword.selftest.inv.A mapSize=2 counter=7
REPLACED marker=starsword.selftest.inv.B mapSize=0 counter=0
STATE    marker=starsword.selftest.inv.A mapSize=2 counter=7
```

- 对照用例：`invariantrestore=0`（有 drift、无 restore 事件、状态保持 drift）；
  `invariantrestoremax=1` + 无法修好的 restore 动作 -> `invariant.restore ok=0` 后
  `invariant.restore.limit reason=maxAttempts`；坏 restore spec -> 加载期
  `invariant.error ... detail=badRestore`，该行仍检测但不恢复，其它行继续恢复；
- **高风险**：restore 是写操作（尤其 `call*` 会执行声明方法），只对可信的不变量文件、在专用
  测试环境启用；机制保证"动作执行 + 复探 + 上限/异常隔离"，不保证恢复语义一定正确；
- 契约见 [PROTOCOL.md §4.9](PROTOCOL.md)。

## 11.10 E6：字段写闸门（fieldwatch / fieldguard / fieldreport / fieldwatchms / fieldbackup）

> 解决"private 字段直写没有方法边界"：`removalReason` / `levelCallback` 被 `Field.set`/`Unsafe`/`MethodHandle`
> 直写时，Mixin 与 java agent 都拦不住；只有 JVMTI `FieldModification` 能在写发生时拿到通知。

### 11.10.1 配置

```text
fieldwatch=<点号类>:<字段>[:null|capture][,<点号类>:<字段>...]
fieldguard=<点号类>:<静态方法>            # 返回 Object[]（或单个 Object）= 受保护对象
fieldreport=<点号类>:<静态方法>           # 可选，签名 (Ljava/lang/String;)V，回写后回调
fieldwatchms=1000                        # 受保护对象集合同步周期（100..60000）
```

- 字段名支持 `/` 多候选（运行期映射可能是 SRG 或官方名）：`f_146795_/removalReason`；
- `null` 模式 = 被写后回写 null；`capture` 模式 = arm 时快照原值、被写后回写快照值（适合 `levelCallback`）；
- 默认空 = 不申请事件、不起线程，旧行为完全不变。

### 11.10.2 为什么是"两段式"（重要）

实测（解释器与 JIT 一致）：`FieldModification` 事件发生在**字节码 store 落地之前**，
回调里同步回写会被随后的原始 store 覆盖。因此实现为：

1. 回调（写字段的线程）：身份比较命中后只置 `dirty` + `RawMonitorNotify`；
2. guard 线程（`RunAgentThread`）：被唤醒后读当前值、与期望值不同则回写；`RawMonitorWait` 阻塞等待。

`dirty` 保留最多 3 轮重试，覆盖"回调先于 store"的窄窗口。实测回写窗口典型 **avg≈0.2ms**；偶发单次 **≈15–17ms**（事件先于 store 且写线程被抢占时需要一次等待后回写）。

### 11.10.3 事件与边界

事件：`fieldwatch.disabled/config/config.bad/target.missing/target.fail/watch/watch.fail/lock/event/
hook/hook.missing/arm/arm.limit/restore/done`，契约见 `PROTOCOL.md` §4.10。
边界：只支持对象字段（引用类型）；target ≤4、armed ≤64；默认关闭；能力位缺失时 `fieldwatch.disabled
reason=noFieldModificationCapability`（不致命）。

### 11.10.3b E6-A：native 备份回灌（fieldbackup / fieldbackupms）

`fieldbackup=<点号类>:<静态方法>`（`([Ljava/lang/Object;)V`）把 native 独立持有的 armed 实例
周期推回 Java（`NativeFieldGuard.noteNativeBackup`），用于**对手清空 Java 侧受保护集合/权威表**后自动恢复；
disarm 改为按时间 grace（`max(1000, 2*fieldbackupms)`），保证回灌有机会。事件 `fieldwatch.backup`。

### 11.10.3c E6-B：冗余触发（tickmethod / tickthread / tickbridge / tickms）

`MethodEntry` 只挂在 `tickthread` 声明的线程上，命中 `tickmethod`（`()V`）就 JNI 调 `tickbridge`，
是"Forge 事件总线被摘"时的根触发；Java 侧 `NativeTickBridge.gameTick()` 与 Forge tick 做同 tick 去重。
事件 `ticktrigger.start/watch/wait/call/done`；默认关闭；需要 `can_generate_method_entry_events`。

### 11.10.4 与 mod 侧接线

Java 侧 `helper/NativeFieldGuard`：看门狗在 `CONSISTENT`/恢复验证通过后 `arm(受保护玩家)`，
退服/合法离场 `disarm`；native 的 `fieldguard=` 周期调用 `watchedEntities()`，
`fieldreport=` 调用 `noteNativeRestore(String)` 供 `/starsword scope` 显示原生回写次数。
部署时的 native options 示例（见 `docs/defense-worklog.md` §18）：

```text
fieldwatch=net.minecraft.world.entity.Entity:f_146795_/removalReason,
           net.minecraft.world.entity.Entity:f_146801_/levelCallback:capture
fieldguard=cn.autoforged.star_sword_mod_1785589476.helper.NativeFieldGuard:watchedEntities
fieldreport=cn.autoforged.star_sword_mod_1785589476.helper.NativeFieldGuard:noteNativeRestore
```
## 11.12 JVMTI 函数表私有快照（snapshot / snapshottest / tablewatch）

> 解决：对手把全局 `jvmtiInterface_1_` 的槽位换成 proxy 后，我方仍能完成"写类 / 查类 / 注册回调"。
> **只借"备份全表"这一步**：不锁表、不换槽、不做 proxy、不返回假成功。

- 取点：`GetEnv` 成功后、`SetEventCallbacks` 之前（此时表里还是 JVM 原生指针）。
- 覆盖：`RetransformClasses` / `RedefineClasses`（包装预留、当前无调用点）/ `GetBytecodes` /
  `GetLoadedClasses` / `SetEventCallbacks` / `GetVersionNumber`。
- 失败回退：快照返回 `NOT_AVAILABLE`/`WRONG_PHASE` 时用原 env 重试一次，记
  `jvmti.snapshot.fallback`（限频）；重试失败如实返回错误。
- 不缓存：`DisposeEnvironment`、`RawMonitor*` 永远走原 env（锁身份/生命周期绑定）。
- `tablewatch>0`：复用 watchdog 常驻 agent 线程，周期逐槽 `memcmp`；只记
  `jvmti.table.changed` / `jvmti.table.restored`，**不写表、不改指针、不自动重建快照**。
- `snapshottest=getversion`：仅取证。同一函数内 `VirtualProtect` → 换 `GetVersionNumber` 槽 →
  原 env 期望 `err`、快照期望 `ok` → 还原 → 恢复保护；全程 SEH。发布形态必须保持 `none`。
- **边界**：快照只对"锁表发生在我方取快照之后"有效；若对手先锁表，快照里拿到的是 proxy。
  因此要与启动期 `-agentpath` / 先手 attach 配套（见 `docs/jvmti-native.md`）。

```powershell
# 三组：on+shield（证明锁表后快照仍可用）/ off（fail-open）/ tablewatch（稳态安静）
powershell -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-snapshot-selftest.ps1 -Build
# 期望最后一行：SS_JYMTI SNAPSHOT SELFTEST OK
```

## 12. 线程安全与热路径纪律

- **ClassFileLoadHook 会被多线程并发调用**：日志写入与"每类限流表"都在 JVMTI `RawMonitor` 内；
  全局计数器用原子自增（MSVC `_InterlockedIncrement64` / GCC `__sync_add_and_fetch`）。
- hook 内**只做**：类名匹配、计数、限流判断、SHA-256、patchDir 查表 + 复制预生成字节、
  命中 dumpClasses 时调用 `ss_dump_emit`（文件 IO 收口在 ss_dump.c）；
  **不做**：`malloc/free`（补丁字节在初始化期加载，hook 内只 `jvmti->Allocate` + `memcpy`）、
  JNI 调 Java、`RetransformClasses`/`GetBytecodes`、网络/配置 IO。
- 写日志限流：`maxPerClass` + `maxTotal`，到顶写一条 `log.cap`；每行 `fflush`，崩溃时保留最后上下文。
- dump 写文件限流：`maxDumpClass` + `maxDumpFiles`，在 `starsword_jvmti_dump` 这把 RawMonitor 内完成
  "限流判断 + 写 class + 写 sidecar + 追加 index"，保证并发回调下不超限、index 行不交错。
- `name == NULL` 单独记 `mode=null-name`（JVMTI 无法给出内部名），与 `mode=retransform` 分开统计。

## 13. 自检与真实联调（本机可复现）

### 13.1 静态自检（不需要编译器）

```powershell
cd native\starsword_jvmti
powershell -ExecutionPolicy Bypass -File selfcheck.ps1
# 期望最后一行：SS_JYMTI SELFCHECK OK
```

检查项包括：必需文件/UTF-8、导出符号、`GetEnv(JVMTI_VERSION_1_2)`、能力位、事件注册、
RawMonitor、SHA-256 常量/向量、CMake 目标与平台头目录、build 脚本关键参数、patchDir 契约、
options key、热路径纪律（hook 内无 RetransformClasses/GetBytecodes/malloc）、禁止 API、
日志事件名与 PROTOCOL 交叉核对；若本机有 JDK 头文件，还会用真实 `jvmti.h`/`jni.h`
对拍所有 JVMTI/JNI 函数名、`JVMTI_*` 常量、能力位字段、回调字段。

### 13.2 真实 M0 联调（纯 JDK 目标 JVM + 外部进程 attach）

```powershell
# 默认使用已构建好的 DLL；加 -Build 可现场用原生工具链重新构建
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-m0-selftest.ps1 -Keep
# 期望最后一行：SS_JYMTI M0 SELFTEST OK
```

脚本做的事：javac 编译 4 个纯 JDK 测试类 -> `Start-Process` 起目标 JVM（打印 PID/READY 后等标记文件）
-> `Start-Process` 起外部 attach 进程用 `loadAgentPath` 注入 DLL -> 写标记文件让目标 JVM 在 hook
注册之后加载 `Sample`/`SampleAux` -> 断言 agent 日志顺序与内容（含 ≥2 条 hook.callback）。

本机实测关键日志（中性名）：

```text
event=agent.getenv ok=1 version=JVMTI_VERSION_1_2
event=caps.result classHook=1 retransform=1 redefine=1 getBytecodes=1 tagObjects=1 forceEarlyReturn=0 constantPool=1
event=agent.ready phase=live hookCallbacks=0 patchEntries=0 retransformTargets=1
event=classes.summary total=771 prefixes=1 specEntries=0
event=classes.prefix index=0 prefix=starsword.selftest. count=1
event=hook.callback seq=1 mode=retransform name=starsword.selftest.DummyMain len=2487 sha256=<64hex> replaced=0
event=hook.callback seq=20 mode=load name=starsword.selftest.Sample len=262 sha256=<64hex> replaced=0
event=hook.callback seq=23 mode=load name=starsword.selftest.SampleAux len=270 sha256=<64hex> replaced=0
```

### 13.3 真实 M2 通用端到端（patchDir 行为翻转 + 拒绝用例）

依赖 `native/selftest/` 的**通用合成夹具**（另一个工具生成，只读使用）：

```powershell
# 夹具缺失时脚本会自动调用 native/selftest/make-fixture.ps1 生成
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-m2-selftest.ps1 -Keep
# 期望最后一行：SS_JYMTI M2 SELFTEST OK
```

三个用例（全程中性名 `starsword.selftest.Guard`，无任何真实模组名/方法名/指纹）：

| 用例 | 路径 | 期望 |
| --- | --- | --- |
| load-path | 目标 JVM 等 attach 后才首次加载目标类 | `patch.apply mode=load`，行为 `allow=false limit=1` -> `allow=true limit=42` |
| retransform-path | 目标类在 attach 前已加载，attach 时 `retransform=` 触发重转换 | `retransform.begin/done ok=1` + `hook.callback mode=retransform`；因 JVMTI 传的是重构字节，按指纹**安全拒绝**（`patch.reject refuse=1`），行为保持未补丁值 |
| reject-wrong-sha | 复制 patchDir 并篡改 manifest 的 origClassSha256（前 12 位内改 1 个字符） | `patch.reject ... refuse=1`、无 `patch.apply`、行为保持 `allow=false limit=1` |

本机实测关键日志（中性名，`<...>` 为运行期 SHA 前缀）：

```text
event=patch.load name=starsword.selftest.Guard len=355 methodCount=2 origSha12=<...> patchedSha12=<...>
event=patch.apply seq=88 mode=load name=starsword.selftest.Guard origSha12=<...> patchedLen=355 applyCount=1
event=retransform.begin name=starsword.selftest.Guard mode=JVMTI_RetransformClasses
event=patch.reject seq=1 mode=retransform name=starsword.selftest.Guard expectedOrigSha12=<...> actualSha12=<...> refuse=1
event=hook.callback seq=1 mode=retransform name=starsword.selftest.Guard len=378 sha256=<64hex> replaced=0
event=patch.reject seq=88 mode=load name=starsword.selftest.Guard expectedOrigSha12=<...> actualSha12=<...> refuse=1
```

### 13.4 运行期字节导出联调（dumpDir + dumpClasses）

```powershell
# 默认使用已构建好的 DLL；加 -Build 可现场用原生工具链重新构建
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-dump-selftest.ps1 -Keep
# 期望最后一行：SS_JYMTI DUMP SELFTEST OK
```

脚本做的事：javac 编译纯 JDK 测试类 -> `Start-Process` 起目标 JVM -> 外部进程 `loadAgentPath`
注入 DLL（options 带 `dumpdir=<临时目录>,dumpclasses=starsword.selftest.,retransform=...DummyMain`）
-> attach 时 retransform DummyMain（导出 `mode=retransform`）-> 写标记文件让目标 JVM 在 hook
注册之后加载 Sample/SampleAux（导出 `mode=load`）-> 断言：

- dump 目录出现 `.class`（CAFEBABE 魔数）与 sidecar `<.class>.sha256`；
- sidecar 的 SHA-256 == `.class` 文件字节的 SHA-256（PowerShell `Get-FileHash` 校验）；
- `dump-index.tsv` 每行 5 列 TAB（sha256 / mode / internalName / length / isa=），与文件内容一致；
- index 同时含 `mode=load` 与 `mode=retransform` 行；load 期导出的 Sample.class 与磁盘编译产物字节一致；
- agent 日志有 `dump.config ok=1` 与 >=2 条 `dump.file`，无 `dump.fail`/`dump.limit`；
- dump 目录里只有命中 `dumpclasses` 前缀的类（未越权导出），目标 JVM 未崩溃。

本机实测 key 日志（中性名）：

```text
event=dump.config ok=1 dir=<dumpdir> classes=1 maxPerClass=4 maxFiles=50 index=dump-index.tsv
event=dump.file name=starsword.selftest.DummyMain sha12=<12hex> mode=retransform len=2487 overwrite=0 index=1
event=dump.file name=starsword.selftest.Sample sha12=<12hex> mode=load len=262 overwrite=0 index=2
event=dump.file name=starsword.selftest.SampleAux sha12=<12hex> mode=load len=270 overwrite=0 index=3
```

dump 目录示例（中性名）：

```text
dump-index.tsv
starsword.selftest.DummyMain.class          starsword.selftest.DummyMain.class.sha256
starsword.selftest.Sample.class             starsword.selftest.Sample.class.sha256
starsword.selftest.SampleAux.class          starsword.selftest.SampleAux.class.sha256
```

### 13.5 运行期已加载类字节回读联调（checkClasses / checkDelay）

```powershell
# 默认使用已构建好的 DLL；加 -Build 可现场用原生工具链重新构建
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-check-selftest.ps1 -Keep
# 期望最后一行：SS_JYMTI CHECK SELFTEST OK
```

脚本做的事：javac 编译纯 JDK 测试类 -> `Start-Process` 起目标 JVM -> 外部进程 `loadAgentPath`
注入 DLL（options 带 `checkclasses=starsword.selftest.Sample,checkdelay=1`）-> 写标记文件让目标
JVM 在 hook 注册之后加载 `starsword.selftest.Sample`（attach 那一刻它还**没加载**）-> 断言：

- `check.start delay=1 classes=1`；
- `check.class name=starsword.selftest.Sample present=1`（延迟回读时类已加载）；
- `check.bytecodes class=starsword.selftest.Sample method=allow desc=()Z len=<n> sha12=<12hex> body=<hex>`
  （`allow` 的方法体非空，`len` 稳定非零）；
- `check.bytecodes` >=2 条且每条都带 `len`/`sha12`；`check.done ok=1 present=1 bytecodes>=1`；
- 没有 `check.class ... present=0`；目标 JVM 全程存活（未崩溃）。

本机实测 key 日志（中性名）：

```text
event=check.start delay=1 classes=1 maxMethodsPerClass=200 maxLines=500 mode=RunAgentThread
event=check.class index=0 name=starsword.selftest.Sample present=1 methods=3
event=check.bytecodes class=starsword.selftest.Sample method=allow desc=()Z len=31 sha12=0b47bb235942 body=<hex>
event=check.done ok=1 classes=1 present=1 bytecodes=3 skipped=0 lineCap=500 loadedTotal=<n>
```

### 13.6 M4 jniops 端到端（JNI 现场读写 + 目标侧状态断言）

```powershell
# 默认使用已构建好的 DLL；DLL 缺失会直接 FAIL 并提示先构建（不自动重建）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-jniops-selftest.ps1 -Keep
# 期望最后一行：SS_JYMTI JNIOPS SELFTEST OK
```

脚本做的事：javac 编译 `M4TargetMain`/`M4Box`/`AttachMain` -> `Start-Process` 起目标 JVM（打印
`PID`/`READY`，等 marker）-> 外部进程 `loadAgentPath` 注入 DLL（options 带
`jniops=<临时 TSV>,jnioplayat=2`）-> 写 marker -> 目标 JVM 加载目标类并循环打印
`STATE flag=.. counter=.. big=.. label=.. box=..` -> 断言：

- `jniops.config ops=<n> skipped=0 delay=2`、`jniops.start delay=2 ops=<n> mode=RunAgentThread`；
- 默认（未给 `jniopsRepeat`）恰好一条 `jniops.run index=0 atMs=<n>`，与单轮旧行为一致；
- 每个 `jniops.op` 的 `seq/op/name/member/desc/result=`（get/set static+instance field、
  call static+instance、String/对象结果）；
- 一条故意坏类名产生 `jniops.op.fail ... reason=classNotFound`（其余操作继续执行）；
- `jniops.done ok=1 ops=<n> okOps=<n-1> failed=1 refs=<n> loadedTotal=<n> run=0`；
- 多时刻快照用例（`jniopsRepeat=300,jniopsRepeatCount=3`）：3 条 `jniops.run`（`index=0/1/2`，
  `atMs` 单调递增）、每轮一条 `jniops.done ... run=<0基>`、每轮操作都成功、目标 JVM 未崩溃；
- 目标 JVM 的 `STATE` 反映 JNI 写入（如 `flag=true counter=<改后> label=hello box=<改后>`），且全程未崩溃。

本机实测 key 日志（中性名，`Sm` 为示例目标类）：

```text
event=jniops.start delay=1 ops=13 mode=RunAgentThread repeatMs=0 repeatCount=1
event=jniops.run index=0 atMs=1002
event=jniops.op seq=0 op=getstaticfield name=Sm member=counter desc=I result=int:7
event=jniops.op seq=1 op=setstaticfield name=Sm member=counter desc=I result=none
event=jniops.op seq=6 op=callstatic name=Sm member=add desc=(II)I result=int:5
event=jniops.op seq=7 op=getstaticfield name=Sm member=box desc=LBox; result=object:Box
event=jniops.op seq=8 op=getinstancefield name=ref:7 member=value desc=I result=int:1
event=jniops.op.fail seq=11 op=getstaticfield name=NoSuchClass member=x desc=I reason=classNotFound
event=jniops.done ok=1 ops=13 okOps=11 failed=2 refs=2 loadedTotal=720 run=0
event=jniops.run index=1 atMs=1305
event=jniops.op seq=0 op=getstaticfield name=Sm member=counter desc=I result=int:142
event=jniops.done ok=1 ops=13 okOps=11 failed=2 refs=4 loadedTotal=721 run=1
```

多时刻快照用例（`jnioplayat=1,jniopsRepeat=300,jniopsRepeatCount=3`）的核心日志：

```text
event=jniops.start delay=1 ops=2 mode=RunAgentThread waitClasses=0 tries=0 intervalMs=1000 repeatMs=300 repeatCount=3
event=jniops.run index=0 atMs=1001
event=jniops.op seq=0 op=getstaticfield name=Sm member=counter desc=I result=int:142
event=jniops.done ok=1 ops=2 okOps=2 failed=0 refs=0 loadedTotal=721 run=0
event=jniops.run index=1 atMs=1304
...
event=jniops.run index=2 atMs=1606
...
event=jniops.done ok=1 ops=2 okOps=2 failed=0 refs=0 loadedTotal=721 run=2
```

### 13.7 M5 watchdog 端到端（tamper 覆盖 -> patch.reapply 顶回；retransform + redefine 两条路径）

```powershell
# 方式 A（默认，同旧版）：外部 attach（JDK Attach API）注入 native agent 与 tamper agent
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-watchdog-selftest.ps1 -Keep

# 方式 B（推荐在受限/CI 环境）：启动期注入，不做任何跨进程 attach
#   native agent: -agentpath:<dll>=<options>；tamper agent: -javaagent:<tamper.jar>=<args>
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-watchdog-selftest.ps1 -Injection startup -Keep
# 期望最后一行：SS_JYMTI WATCHDOG SELFTEST OK
```

脚本做的事：编译 `native/starsword_jvmti/selftest/src` -> 用 `jar.exe` 打 tamper java agent
（`TamperAgent`：`premain`（启动期，等 marker 后执行）/ `agentmain`（attach），
`mode=retransform|redefine`）-> 对 5 个用例起目标 JVM、加载合成 `Guard`（`patchdir` 命中则为 AFTER）、
再让 tamper agent 覆盖 -> 断言：

| 用例 | 配置 | 断言要点 |
| --- | --- | --- |
| `retransform-on` | patchdir + watchdog=500，tamper mode=retransform | `patch.apply`（M2 主路径未破坏）、`watchdog.start`、`watchdog.tick`、tamper 后 `patch.reapply ... refuse=0`、最后 `STATE GUARD` 仍为 AFTER、目标未崩溃 |
| `retransform-off` | patchdir，无 watchdog，tamper mode=retransform | `watchdog.disabled reason=notConfigured`；记录最后 STATE 作为对比证据（本机 JDK17 上第一层仍会拦截，日志明确说明） |
| `redefine-control` | 无 patchdir，watchdog=500，tamper mode=redefine 到**补丁字节** | 目标初始为 BEFORE；redefine 后 `behaviorAfter=allow=true limit=42` 且 `STATE` 翻到 AFTER —— 证明 `Instrumentation.redefineClasses` 真的会改变行为（排除"redefine 没生效"的假阳性） |
| `redefine-on` | patchdir + watchdog=1000，tamper mode=redefine 回**原始字节** | `redefineSupported=true`、`TAMPER AGENT redefine`；实测 JDK17 上 redefine 经过 ClassFileLoadHook -> `patch.reapply` 在 redefine 调用线程内同步顶回（无 transient revert），最终仍 AFTER；若某 VM 上 redefine 绕过 hook，脚本改为断言 transient BEFORE + watchdog 下个 tick 恢复 AFTER（恢复延迟 <= 2*watchdogMs+3000ms） |
| `redefine-off` | patchdir，无 watchdog，tamper mode=redefine | 隔离第一层：即使没有 watchdog，ClassFileLoadHook 回放仍拦截 redefine（最终 AFTER，tamper 线程产生 `patch.reapply`） |

本机实测 key 日志（中性名；`-Injection startup`，92 项检查全绿）：

```text
event=agent.start name=starsword_jvmti version=0.4.0-e6 mode=onload
event=watchdog.start intervalMs=1000 entries=1 mode=RunAgentThread
event=patch.apply seq=88 mode=load name=starsword.selftest.Guard origSha12=<12hex> patchedLen=355 applyCount=1
event=patch.reapply seq=274 mode=retransform name=starsword.selftest.Guard patchedLen=355 reapplyCount=1 refuse=0   # tamper-agent-worker 线程（redefine 同步拦截）
event=watchdog.tick tick=4 targets=1 retransformed=1 failed=0
```

目标侧证据（redefine 用例）：

```text
RESULT GUARD allow=true limit=42 untouched=5                      # 补丁后行为
TAMPER AGENT redefine name=starsword/selftest/Guard outBytes=<n> behaviorBefore=[allow=true limit=42] behaviorAfter=[allow=true limit=42]
TAMPER OK class=starsword.selftest.Guard mode=redefine
STATE GUARD allow=true limit=42 untouched=5                       # tamper 之后仍为补丁值
```

> **环境限制**：`-Injection attach` 需要正常的桌面会话（JDK Attach API 依赖 Windows 命名管道，
> 且脚本用 `Start-Process` 重定向子进程 stdio）。受限制的沙箱/CI 会话里 attach 会对目标进程报
> `IOException: no such process` / `Start-Process ... Access is denied`；这时用
> `-Injection startup` 复跑即可（同一 DLL、同一 patchdir、同一 hook/watchdog 线程）。

### 13.8 M-E 端到端（基线 + 周期检测 + 自动恢复；tamper 改方法体 -> verify.drift -> restore.done）

```powershell
# 方式 A（默认，受限环境推荐）：启动期注入（-agentpath + -javaagent，不做跨进程 attach）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-verify-selftest.ps1 -Keep

# 方式 B：外部 attach（JDK Attach API；正常桌面会话）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-verify-selftest.ps1 -Injection attach -Keep
# 期望最后一行：SS_JYMTI VERIFY SELFTEST OK
```

脚本做的事：复用 `native/selftest` 的合成夹具（`Guard` BEFORE=`allow=false limit=1`，
补丁/篡改版本 AFTER=`allow=true limit=42`）-> 用 BEFORE 字节在临时目录生成
`baselineDir/manifest.tsv + starsword.selftest.Guard.class` -> 编译 `selftest/src` 并打
tamper java agent jar -> 4 个用例起目标 JVM、加载 `Guard`（基线版本）、确认 `verify.capture`
后让 tamper agent 用 `mode=retransform` 把方法体改成 AFTER -> 断言：

| 用例 | 配置 | 断言要点 |
| --- | --- | --- |
| `verify-on` | baselineDir + verify=500 restore=1，tamper 到 AFTER | `baseline.load`、`verify.start`、`verify.capture`、`verify.drift`、`restore.start`、`restore.apply`、`restore.done ok=1`、恢复延迟 <= 3*verifyMs+4000ms、最终 `STATE` 回到 BEFORE、目标未崩溃 |
| `drift-no-restore` | baselineDir + verify=500 restore=0，tamper 到 AFTER | `verify.drift` 有、**无任何 `restore.*`**、最终行为保持 AFTER（对照证据：不恢复则篡改留下） |
| `verify-off` | baselineDir + verify=0，tamper 到 AFTER | `verify.disabled reason=notConfigured`、无 drift/restore、最终 AFTER |
| `no-baseline` | verify=500 但无 baselineDir，tamper 到 AFTER | `verify.disabled reason=noBaselineEntries`、无 drift/restore、最终 AFTER |

本机实测（`-Injection startup` **77 项检查全绿**；`-Injection attach` 同样 77 项全绿）：

```text
event=baseline.load name=starsword.selftest.Guard len=378 sha12=<12hex>
event=verify.capture name=starsword.selftest.Guard methods=4 sha12=47efeb743235 baselineLen=378
event=verify.drift name=starsword.selftest.Guard methods=4 expectedSha12=47efeb743235 actualSha12=9a6c7833a231 driftCount=1
event=restore.start name=starsword.selftest.Guard reason=verifyDrift ...
event=restore.apply seq=130 mode=retransform name=starsword.selftest.Guard len=378 baselineSha12=<12hex> restoreCount=1
event=restore.done name=starsword.selftest.Guard ok=1 applied=1 baselineLen=378 baselineSha12=<12hex> elapsedMs=0
RESULT GUARD allow=false limit=1 untouched=5     # 初次加载 = 基线值
STATE  GUARD allow=false limit=1 untouched=5     # tamper -> drift -> restore 后回到基线值
```

### 13.9 M-E-b/M-E-c 端到端（不变量：invariants + invariantms -> tick/drift/recovered/error；restore 列 -> baseline/restore/limit）

```powershell
# 方式 A（默认，受限沙箱/CI 推荐）：启动期注入（-agentpath，不做跨进程 attach）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-invariant-selftest.ps1 -Keep

# 方式 B：外部 attach（JDK Attach API；正常桌面会话）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-invariant-selftest.ps1 -Injection attach -Keep
# 期望最后一行：SS_JYMTI INVARIANT SELFTEST OK (N checks)
```

脚本做的事：编译纯 JDK 合成夹具 `selftest/src/starsword/selftest/inv/`
（`A`/`B` 两个类型、`Holder.marker` 声明类型 Object + `Holder.map` 声明 Map/初值 LinkedHashMap
（预置 2 项）+ `Holder.counter` + `InvariantTargetMain`）-> 在临时目录生成不变量声明文件
（ok/drift/error/badformat/restore/restore-collection/restore-limit/restore-badspec + 不存在的路径）
-> 起目标 JVM 并加载 `Holder`、打印 `BASELINE`/持续 `STATE` -> 由标记文件触发**运行期结构篡改**
（`go.mutate`：marker 换 B / map 加一项 / counter 清零；`go.restore`：还原；`go.replace`：marker 换 B /
整只 map 引用换空 HashMap / counter 清零，**目标自己不还原**）-> 断言：

| 用例 | 配置 | 断言要点 |
| --- | --- | --- |
| `ok` | invariants=ok.tsv + invariantms=500 | `invariant.start entries=5`、`invariant.tick checks=5 ok=5 drift=0 error=0`、tick 带 `hookCallbacks/patchApplies/watchdogTicks` 健康计数器、无 `invariant.drift`、目标未崩溃 |
| `drift` | invariants=drift.tsv + invariantms=500，先篡改再还原 | 3 条 `invariant.drift`（`marker.class` A->B、`map.size` 2->int:3、`counter` 7->int:0，含 `expected/actual/prevActual`）；目标 STATE 变 B/3/0；还原后 3 条 `invariant.recovered`、tick 回到 `ok=5 drift=0`、STATE 回到 A/2/7 |
| `error` | invariants=error.tsv（一行引用不存在成员） | `invariant.error reason=notFound`；同一 tick `ok=3 error=1`（其它行继续）；无 drift；进程不崩 |
| `off` | 不传 invariants | `invariant.disabled reason=noFile`（DEBUG）；无 `invariant.tick`；行为不变、进程不崩 |
| `badfile-format` | 内容是坏格式的 invariants 文件 | `invariant.disabled reason=badFile skipped=N`；无 tick；进程不崩 |
| `badfile-missing` | 不存在的 invariants 路径 | `invariant.disabled reason=badFile`；无 tick；进程不崩 |
| `restore-ok` | invariants=restore.tsv（3 行带 `value=baseline`），目标 `go.replace` 后**不还原** | `invariant.baseline` ×3；3 条 `invariant.drift`（marker A->B、map.object LinkedHashMap->HashMap、counter->int:0）；3 条 `invariant.restore ok=1 after=...A / object:...LinkedHashMap / int:7`；3 条 `invariant.recovered`；tick 回 `ok=5 drift=0`；最终 STATE 回 A/2/7 **且目标自身没有 RESTORED 行**（恢复是 native 侧做的） |
| `restore-collection` | invariants=restore-collection.tsv（map 整只引用 + size 两行） | `invariant.baseline`（map 对象）；`invariant.drift map.object`；`invariant.restore ok=1 after=object:java.util.LinkedHashMap`（整只集合引用恢复）；`invariant.recovered`；`STATE` mapSize 回 2 |
| `restore-disabled` | invariantrestore=0 + restore.tsv | 有 `invariant.drift`、**无任何 `invariant.restore` 事件**、无 `invariant.recovered`、tick 仍 drift、进程不崩（只检测模式） |
| `restore-limit` | invariantrestoremax=1 + restore 动作写非基线值（无法修好） | `invariant.restore ok=0`（动作执行了但复探仍 drift）→ `invariant.restore.limit reason=maxAttempts`；尝试次数受上限约束；无 recovered、不崩 |
| `restore-badspec` | restore spec 语法坏（缺 desc） | 加载期 `invariant.error round=0 detail=badRestore`；该行仍检测（drift），但**从不尝试恢复**；其它行照常 `invariant.restore ok=1` + `invariant.recovered`；进程不崩 |

本机实测：`-Injection startup` **153 项检查全绿**；`-Injection attach` **147 项全绿**（attach 少了
startup 专属断言）。key 日志：

```text
event=invariant.start entries=5 intervalMs=500 restore=1 restoreMax=3 mode=RunAgentThread
event=invariant.baseline name=marker.class actual=object:starsword.selftest.inv.A line=1
event=invariant.baseline name=map.object actual=object:java.util.LinkedHashMap line=3
event=invariant.baseline name=counter actual=int:7 line=5
event=invariant.drift round=3 name=marker.class expected=object:...A actual=object:...B prevActual=object:...A line=1
event=invariant.restore name=marker.class ok=1 before=object:starsword.selftest.inv.B after=object:starsword.selftest.inv.A baseline=object:starsword.selftest.inv.A attempt=1 tookMs=0
event=invariant.restore name=map.object ok=1 before=object:java.util.HashMap after=object:java.util.LinkedHashMap baseline=object:java.util.LinkedHashMap attempt=1 tookMs=0
event=invariant.restore name=counter ok=1 before=int:0 after=int:7 baseline=int:7 attempt=1 tookMs=0
event=invariant.recovered round=4 name=marker.class actual=object:starsword.selftest.inv.A prevActual=object:starsword.selftest.inv.B
REPLACED marker=starsword.selftest.inv.B mapSize=0 counter=0
# 目标自身没有 RESTORED 行；下一行 STATE 是 native restore 生效后的值
STATE marker=starsword.selftest.inv.A mapSize=2 counter=7
```

### 13.10 E6 字段写闸门端到端（FieldModification -> guard 回写 + 备份回灌）

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-fieldwatch-selftest.ps1 -Build -Keep
# 期望：SS_JYMTI FIELDWATCH SELFTEST OK (14 checks)；DLL 内部重建（gcc，工作区内 TMP）
```

### 13.11 E6-B 冗余触发端到端（MethodEntry -> JNI Java bridge）

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-ticktrigger-selftest.ps1 -Build -Keep
# 期望：SS_JYMTI TICKTRIGGER SELFTEST OK (9 checks)
```

### 13.12 JVMTI 表快照端到端（snapshot + shield + tablewatch）

```powershell
# 默认 build-snap\starsword_jvmti.dll；-Build 现场用 gcc 重建（不覆盖 build-e6）
powershell -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-snapshot-selftest.ps1 -Build
# 期望：SS_JYMTI SNAPSHOT SELFTEST OK (N checks)
#   a) snapshot=on,snapshottest=getversion -> jvmti.snapshot taken=1 + jvmti.shield TEST ok=1 direct=err snapshot=ok
#   b) snapshot=off -> 无 jvmti.snapshot.* / jvmti.shield，agent 仍正常（fail-open）
#   c) snapshot=on,tablewatch=500 -> 稳态无 jvmti.table.changed
```

## 14. 崩溃隔离与回退约定
- **native 崩溃 = 整个 JVM 崩溃**：所有 JVMTI 调用检查返回值；入口/回调只做最小动作；不在 hook 内做重活；
  不使用 `SuspendThread`/`StopThread`。
- attach 侧根据 `Agent_OnAttach` 返回值与日志判定：
  - 返回 0 且日志有 `agent.ready` -> native 通道成功；
  - 返回 10/11/12 -> attach 失败 -> 回退其它通道（如 java agent）；
  - attach 后目标 JVM 消失 -> 停止重试。
- **崩溃回退（attach 器侧）**：`tools/jvmti-attach` 支持 `--watch <秒>`：注入成功后每 500ms 轮询目标
  PID，窗口内进程消失/崩溃 -> 记 `watch.died` 并以**退出码 7** 结束；窗口结束仍存活 -> `watch.ok` + 退出码 0。
  与 `--max-restarts`/PID 跟随并存时只监护"最终成功注入的那个 PID"（换 PID 视为 died）。
- mod 侧：`/starsword agent status` 显示通道；native 初始化失败时 `channel=auto` 会回退 java agent。
- 原生库独立目录、不打包进任何 mod jar、默认不加载；只作为开发者/本地测试工具。
- 版本漂移：patchDir 用"内部类名 + 原始字节 SHA-256"双匹配，不匹配一律拒绝。

## 15. 已知限制 / 待实测

1. **`can_generate_all_class_hook_events` 的可用性随 VM/phase 变化**：本机 JDK17 运行期 attach 实测可拿到
   （`classHook=1`）；拿不到时写 `caps.degraded`，此时只能观测 retransform 触发的 hook。
2. **hook 顺序**：运行期 attach 的 native agent 与其它 ClassFileLoadHook 注册者的相对顺序待实测；
   `seq` 只表示"我们被调用的第几次"，不代表跨 agent 顺序。
3. **原生 `RetransformClasses` 对完整转换管线的影响**：取决于目标 JVM 的 instrument 实现，待按环境实测。
4. **`mode=null-name`**：JVMTI 对隐藏类可能不给内部名；当前单独统计、不参与 patch 匹配。
5. **`GetBytecodes` 时机**：只在 `RetransformClasses` 返回后回读（hook 内类尚未定义，无法回读）。
6. **Windows 杀软/EDR**：DLL 注入 JVM 可能被误报；仅本地/开发环境使用。
7. **`Agent_OnLoad` 失败不终止 VM**：探针版选择"日志 + 返回 0"；需要严格模式时可后续加 option。
8. **hook 内取线程名**：`GetThreadInfo` 在 ClassFileLoadHook 内调用，开销/锁竞争待高并发实测。
9. **retransform 的字节不是磁盘原字节**：实测 JVMTI 对 `RetransformClasses` 触发的是"当前类定义的
   重构字节"（长度可能与磁盘 class 相同，但 SHA-256 不同）；因此 patchDir 的 `origClassSha256Hex`
   只对 **load 期**（hook 注册后首次加载）可靠。retransform 路径会按设计安全拒绝（`patch.reject`），
   不会误替换。若要在 retransform 上应用补丁，清单里的 orig 指纹必须按重构字节生成（或改为 load 期补丁）。
10. **dump 的时序 = hook 的时序**：只导出 hook **注册之后**发生的类加载/retransform。attach 前已加载的类
    需要 `retransform=<类名>` 主动触发一次才能导出其运行期字节。
11. **dump 有上限**：每类默认最多导出 2 次（`maxDumpClass`）、总文件默认最多 200 个（`maxDumpFiles`），
    到顶只记 `dump.limit` 并停止导出。同名 `.class` 会被同类后续 retransform 导出覆盖（index 保留历史，
    文件只保留最后一次）。
12. **retransform 字节与磁盘字节是否不同取决于 VM/转换链**：本次 dump selftest 实测两者相同；
    不要把"retransform 导出一定不同于磁盘"当作断言，离线工具应以 `dump-index.tsv` 记录的 sha256 为准。
13. **导出不做类文件解析/校验**：只写收到的原字节（hook 内不做重活）；数组类与 `name==NULL` 的隐藏类
    不导出，因此无法用本功能导出隐藏类的运行期字节。
14. **运行期回读的粒度是"方法字节码"，不是类文件字节**：`check.bytecodes` 的 `len`/`sha12`/`body`
    是 JVM 里**已定义方法**的 Code 属性字节码（不含常量池/类文件头），不能直接和 `.class` 文件
    SHA-256 对比；要判断"补丁是否生效"，应看目标方法的 `len`/`body`（常量返回通常是
    `iconst_x; ireturn` 这类极短序列）或用兼容的离线工具反汇编对比。
15. **延迟回读只回读一次**：线程在 `checkDelay` 秒后扫一遍就退出；若目标类在那之后才加载，
    会记 `check.class ... present=0`（不会重试）。需要更晚/多次观察时，可重复 attach 或把
    `checkDelay` 调到覆盖目标类加载时间。每类最多 200 个方法、`check.bytecodes` 最多
    `min(500, maxTotal)` 行，超限只记 `check.limit`。
16. **回读线程与 VM 退出**：`checkDelay` 很大时若目标 JVM 在到点前退出，线程可能来不及回读；
    线程在睡眠结束/回读循环里发现 `shutting_down`（VMDeath/OnUnload 已开始）会**直接静默退出**，
    不再调用 JVMTI、不再写日志（避免 dead phase 取线程名/枚举类的风险），因此这种情况下可能
    没有 `check.done` 行（不 crash）。
17. **延迟回读目前只在 attach 路径实测**：`selftest/run-check-selftest.ps1` 覆盖的是
    `Agent_OnAttach` + post-init 起线程；`-agentpath` 启动期的 `VMInit` 路径虽同样调用
    `ss_check_start`（VMInit 时已 live），但尚未单独联调（该路径下 JNI `NewObject(Thread)`
    在 VMInit 回调里的时序未验证）。默认 `checkClasses` 为空时两条路径都不起线程、行为一致。
18. **M4 jniops 的操作时机**：只能操作**当时已加载**的类；目标类在 `jniopsAt` 之后才加载时会
    `jniops.op.fail reason=classNotFound`。需要更晚执行时调大 `jniopsAt`、重复 attach，
    或用 `jniopsRepeat`/`jniopsRepeatCount` 在**同一 attach 内**做多时刻快照（每轮重新枚举已加载类，
    因此 +2/+4/+6s 各轮可看到不同时刻的类/字段状态；注意每轮都会真实执行声明的写操作）。
    字段/方法必须与声明文件完全一致（名字 + descriptor），否则 `fieldNotFound`/`methodNotFound`。
    jniops 会**真实执行目标代码**（set 字段 / 调方法可能有业务副作用），只应操作运行者明确声明的成员，
    且只在专用测试环境使用。`jniopsRepeat=0`（默认）时行为与单轮版本一致。
19. **M5 watchdog 的代价与边界**：watchdog 每周期对每个已补丁类做一次 `RetransformClasses`，
    补丁类多/周期短时 CPU 与类元数据 churn 明显；周期越短副作用窗口越小、开销越大。
    watchdog 只保证"下一个周期内把补丁压回"，不保证"覆盖从未瞬间生效"；
    若对手的覆盖发生在两次 tick 之间，目标可能在该窗口内看到被覆盖的版本。
    **redefine 覆盖**在本机 JDK17 实测会被第一层（ClassFileLoadHook 回放）当场拦截，因此
    watchdog 主要是"hook 观测不到的覆盖路径"的兜底；换 VM/换实现应重跑
    `run-watchdog-selftest.ps1 -Injection startup` 确认断言分支。
20. **M5 hook 回放的前提**：条目必须**先成功应用过一次**补丁（`applied=1`）才会走 `patch.reapply`；
    从未命中过的类在 retransform 路径仍按指纹安全拒绝（`patch.reject`，M2 行为不变）。
21. **jniops / watchdog 的注入路径**：`-Injection startup` 下 native agent 走 `-agentpath`（VMInit 后
    post-init，watchdog/check/jniops 同一套启动逻辑），M5 watchdog 已在该路径实测通过（92 项）；
    `checkClasses` 的启动期路径尚未单独联调；默认关闭时两条路径行为一致（不创建线程）。
22. **M5 端到端自测的两种注入方式**：`-Injection attach` 需要 JDK Attach API 可用（正常桌面会话）；
    受限沙箱/CI 用 `-Injection startup`（`-agentpath` + `-javaagent`，不依赖跨进程 attach）。
    两者用同一 DLL、同一 patchdir 与同一 watchdog 线程，断言集合也一致。
23. **M-E 的检测粒度是"方法字节码"，不是整类字节**：`verify` 比对的是 `GetBytecodes` 的
    方法 Code 属性指纹，能发现 redefine/retransform 改方法体；字段/注解/常量池层面的篡改、
    以及"verify 首探之前就已被篡改"的类不会被发现。manifest 的 SHA-256 只保证加载的基线文件
    与声明一致（不参与运行期比对），原因见 §15.9（retransform 回读字节是 JVM 重构字节）。
24. **M-E 的运行期基线是进程内捕获的**：每个类第一次被 verify 探测时捕获指纹作为比对基准，
    因此没有跨进程/跨重启的持久基线；若需要"跨重启也以磁盘字节为准"，应在类加载后、
    可能的篡改发生前就让它被首探一次（把 `verify` 调小/类尽早加载），并在部署文档里写明时序。
25. **M-E 与 M5 同时开启**：patchdir 命中（有可用补丁条目）的类由 `patch.reapply` 负责，
    基线检测跳过该类的比对与恢复（`verify.skip reason=patchManaged`）；两套机制不要对同一类
    同时声明，否则以补丁为准。
26. **M-E 恢复的前提**：需要 `can_retransform_classes`（否则 `restore.fail
    reason=noRetransformCapability`，检测仍可用）且类可修改（`IsModifiableClass`）；
    hook 只在 retransform 回调里替换字节，若某 VM 的 retransform 不触发 ClassFileLoadHook，
    会记 `restore.fail reason=hookNotApplied`（本机 JDK17 实测正常触发）。
    **转换链顺序**：若在本次 retransform 的链尾还有其它 transformer 继续改写该类字节，
    我们回放的基线字节可能被它们再次覆盖（本 selftest 的 tamper transformer 是 one-shot，
    不构成干扰）；这种环境下下一个 verify 周期会再次检测到 drift 并重试恢复（`driftCount` 递增），
    属于"对抗转换链"的已知边界，不是崩溃路径。
27. **M-E 的代价**：每个 tick 会 `GetLoadedClasses` + 对每个基线类逐方法 `GetBytecodes`，
    基线类多/`verify` 周期短时 CPU 开销明显；建议只对少量关键类建基线、周期取秒级。
    每次恢复会触发一次 `RetransformClasses`（类元数据 churn），频繁 drift 时每个周期都会重试。
28. **M-E-b 只检测；M-E-c 恢复由文件声明**：不写 restore 列的旧不变量文件行为完全不变（只记
    `invariant.drift`）；写了 restore 列且 `invariantrestore=1`（默认）才会自动写回。
    `invariantrestore=0` 或 `invariantrestoremax=0` 时保持只检测。目标值/恢复动作全部来自运行者文件。
29. **M-E-b 的 probe 是只读的**：`getstaticfield`/`getinstancefield`/`callstatic`/`callinstance`；
    写动作只允许出现在 restore 列（`setstaticfield`/`setinstancefield`/`callstatic`/`callinstance`）；
    把 set* 写进 probe 记 `invariant.error reason=badProbe`（真实任意写仍走 §4.6 jniops，职责分离）。
30. **M-E-b 的 matcher 是字符串语义**：`actual` 走 §4.6 值编码（`object:` 只给运行时类名，
    不含对象身份 hash）；需要身份稳定性时用 `System.identityHashCode` 这类探针 + `regex`/`equals`。
    超长字符串按 320 字节缓冲截断；`regex` 是受限子集（无分组/选择）。首轮目标类未加载时该行
    会先记一次 `invariant.error reason=notFound`，类加载后自动转为 ok/drift。
31. **M-E-b 的代价**：每轮 `GetLoadedClasses` 一次 + 每行 probe 的 JNI 调用；不变量行数/周期
    过大时开销上升，建议只声明少量关键不变量、周期取秒级。检测线程与 verify/watchdog/jniops
    线程互不阻塞、不共享可变状态。
32. **M-E-c 的基线捕获语义**：只对**声明了 restore 的行**，在**首次成功求值**时捕获该行 probe 的
    结果（标量存 typed 值、对象/字符串存 JNI 全局引用）；因此 `value=baseline` 的目标类型应与
    probe 结果类型兼容（probe 读哪个字段，通常 restore 就写哪个字段；"整只集合引用被替换"时
    probe 用 `getstaticfield member=<map> save=<别名>` + 同一字段 `setstaticfield value=baseline`）。
    首探之前已被篡改的会以"已被篡改的值"作为基线（时序边界，部署时先让类加载/首探再防护）。
33. **M-E-c 是写操作（高风险）**：`callstatic/callinstance` 会执行运行者声明的方法，可能有业务副作用；
    只应对可信的不变量文件、在专用测试环境启用。实现保证动作次数上限（`invariantrestoremax`，默认 3）、
    连续失败 3 次停止、每次 JNI 异常隔离，但**不保证恢复语义一定正确**。
34. **M-E-c 的恢复上限/停止**：每行累计恢复 ≤ max 且连续失败 3 次即停，记一次
    `invariant.restore.limit`；之后即使再次 drift 也不再尝试（只继续检测/记 drift）。
    每轮每行最多尝试一次，避免同一轮反复写；多动作 restore 用 `|` 分隔（或"后接恢复 op 名的 `;`"），
    descriptor 里的 `;` 不会被误切；最多 4 个动作，第一个失败即停止后续动作。
35. **M-E-c 的基线全局引用**：每行最多 1 个（≤128 行）；`Agent_OnUnload` 时若还能拿到 JNIEnv 则释放，
    VM 正在退出时交给进程退出回收，不构成跨进程泄漏。

## 16. 里程碑状态与下一步

- **M0 / M1 / M2 / dump / check（已完成）**：attach + 探针、retransform + 字节码回读、
  patchDir 行为翻转与错指纹拒绝、运行期字节导出、加载后回读，均有离线端到端自测。
- **M4 jniops（已完成）**：`selftest/run-jniops-selftest.ps1` 验证 JNI 字段读写/方法调用
  + 目标侧 `STATE` 断言 + `jniops.op.fail` 容错；`jniopsrepeat`/`jniopsrepeatcount` 多时刻快照
  （同一 attach 内多轮执行，每轮 `jniops.run`/`jniops.done`）。下一步：真机对"攻击侧清单"里的真实目标
  逐层做（需先有目标模组 + M3 的 dump/spec/patchdir 流程）。
- **M5 watchdog（已完成）**：`selftest/run-watchdog-selftest.ps1`（92 项）用 tamper java agent 模拟对手
  **retransform 覆盖**与 **`redefineClasses` 覆盖**，验证 `patch.reapply` 顶回 + 最终行为仍为补丁值；
  新增 `-Injection startup`（`-agentpath` + `-javaagent`，无需跨进程 attach）与 redefine 控制组。
  实测结论（JDK17 HotSpot）：hookEnabled 时 redefine 会经过 ClassFileLoadHook -> 第一层当场回放；
  脚本对"redefine 绕过 hook"的实现也保留 transient-revert -> watchdog 恢复的断言分支。
  下一步：真机（MC 专用服/客户端）同 M2 流程 + 人为覆盖后 `checkclasses` 仍为补丁值；观察长跑开销。
- **M-E 类字节基线/周期检测/自动恢复（已完成）**：`selftest/run-verify-selftest.ps1`（77 项，
  `-Injection startup` 与 `-Injection attach` 均全绿）验证 `baselineDir` + `verify` + `restore`
  闭环：tamper 改方法体 -> `verify.drift` -> `restore.done` -> 行为回到基线值；含 `restore=0`、
  `verify=0`、无基线三组对照。检测用 `GetBytecodes` 方法字节码指纹（进程内捕获基线），
  恢复用基线整类字节经 ClassFileLoadHook 顶回；Win32 外部窗口按 §12.11 C 不做。
  下一步：真机对真实关键类建基线并观察长跑误报/开销。
- **M-E-b 结构/事件不变量周期检测（已完成）**：`selftest/run-invariant-selftest.ps1`
  （`-Injection startup` + `attach`，含 M-E-c 共 153/147 项，均全绿）验证 `invariants` 数据文件 +
  `invariantms` 周期检测：跨行 `save=/ref:` probe（复用 §4.6 op/值契约）、matcher
  （equals/notEquals/contains/notContains/present/absent/regex）、状态翻转才记的
  `invariant.drift`/`invariant.recovered`、`invariant.tick` 健康计数器、单行失败隔离
  （`invariant.error` + 进程不崩）、off/badFile 关闭路径。**只检测不恢复**（恢复由 M-E-a 负责）。
  下一步：真机把"结构身份/事件注册数/补丁应用数"写成不变量文件，观察长跑误报与漂移。
- **M-E-c 不变量 drift 自动恢复（已完成）**：同一 selftest 新增 5 组恢复用例（restore-ok：
  marker 对象 + counter 标量 + 整只 map 引用 `value=baseline` 恢复；restore-collection：整只集合
  引用恢复；restore-disabled：`invariantrestore=0` 只检测；restore-limit：无法修好的动作触发
  `invariant.restore.limit`；restore-badspec：坏 spec 只报 `invariant.error detail=badRestore`、
  其它行照常恢复）。`ss_invariant.c` 新增基线捕获（标量/全局引用）、restore 动作解析执行
  （set*/call*、`value=baseline`、`|` 多动作、异常隔离）、次数上限与连续失败保护；
  实测 `-Injection startup` **153 项**、`-Injection attach` **147 项**，0 失败。
  下一步：真机（反例场景：无 patchdir 时结构被劫持）观察 `invariant.drift` -> `invariant.restore ok=1`
  -> `invariant.recovered` 的时延与恢复正确性，并评估写动作的业务副作用。
- **M3（真实目标模组应用）**：机制已通，需运行者提供目标模组 + 运行期 dump -> spec -> patchdir；
  本仓库不携带任何真实目标。

复跑全部离线回归（本机，全部 exit 0）：

```powershell
cmd /c ..\..\tools\jvmti-attach\build.cmd
powershell -NoProfile -ExecutionPolicy Bypass -File .\selfcheck.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-m0-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-m2-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-dump-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-check-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-jniops-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-watchdog-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-verify-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-invariant-selftest.ps1
# 受限沙箱/CI（无跨进程 attach）：同样的断言，启动期注入
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-watchdog-selftest.ps1 -Injection startup
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-verify-selftest.ps1 -Injection startup
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-invariant-selftest.ps1 -Injection startup
```

---

## ⑩ attachguard（运行期附加守卫；Phase B：`block` 可选，默认 `audit`）

### 一句话

在 `instrument.dll!Agent_OnAttach` 上装**一个** inline hook：每次有运行期 Java agent
附加进来就记录并判豁免。默认 `audit` 永远放行；`block` 只拒绝未豁免的 Java agent jar
（返回非 0，attach 侧看到真实失败），**绝不默认拒绝**。
`/starsword agent status` 的 `attachguard:` 行显示 native 是否真的武装、trust 条目数、
自检结果，以及固定覆盖边界。

### 档位

| 档位 | 行为 |
| --- | --- |
| `audit`（默认） | 装 hook、记录每次 attach、**永远放行** |
| `log` | 记录并放行；未豁免记 `attachguard.pass reason=untrusted(dryrun)` |
| `block` | 未豁免（`sskey` 与 trust 路径都未命中）→ 返回 `JNI_ERR` + `attachguard.blocked` |
| `off` | 不装 hook（panic）；`-Dstar_sword.attachguard=off` 命令行命中也会强制 off |

**入口边界（实测，必须记住）**：运行期 **native 库**（`loadAgentPath`/`loadAgentLibrary`）
由 AttachListener 自己 `GetProcAddress("Agent_OnAttach")` 到**那个 DLL**，不经过
`instrument.dll`；本 hook 接的是**运行期 Java agent jar**（`loadAgent` / 运行期
`-javaagent`）——那正是 echoes 的 `EchoEarlyAttach` 那条路。native DLL 附加仍可进来
（这是能力上限，见 `docs/jvmti-native.md`）。`tools/jvmti-attach --lib` 在 block 档下
仍然成功，是**已知未覆盖**，不是守卫失效。

### 选项（PROTOCOL.md §2.2 同源）

- `attachguard=off|audit|log|block`（默认 `audit`）
- `attachguardwait=<毫秒>`（默认 3000，0..30000）：等 `instrument.dll` 的上限；
  超时后只尝试**一次**显式 `LoadLibrary`，仍失败 → 不武装（fail-open）。
- `attachguardstatus=<路径>`：武装/自检失败/摘除时写一行状态（默认放日志同目录 `attachguard.status`）。
- `attachguard.trust=<TSV>`：Java 归一化的 `<sha256>\t<规范化绝对路径>`；native **只按路径
  匹配、不算 SHA**（防误伤，不是防伪造）。缺失/空/坏格式 ⇒ `attachguard.trust.unavailable`，
  只剩 sskey。
- `attachguardready=<路径>`（默认 `config/star_sword/.attachguard-ready`）/
  `attachguardreadywait=<毫秒>`（默认 10000，0..60000）：⑩-C 的就绪文件 + 延迟武装。
- `sskey=<hex>` / `sskeyfile=<路径>`：豁免凭据（与 trust 路径是 OR 关系）。

### 就绪文件 + 延迟武装（⑩-C，启动期 `-agentpath` + block）

`-agentpath` 的 native 在 Java premain 之前 arm，此时 trust TSV/sskey/自检都不存在。
现在流程：

1. Java 在 **TSV + sskey + 自检**完成后原子写
   `config/star_sword/.attachguard-ready`：`ts=<epoch ms>\nkey=<sskey>\nmode=<block|audit>`。
2. native 遇到 `attachguard=block` 但还没有就绪文件时，**先按 audit 语义装 hook**
   （记录不拒绝），后台每 200ms 轮询就绪文件。
3. 读到 `ts` 不早于本进程启动 + `mode=block` + 自检通过 ⇒ **只把 mode 提升为 block**
   （同一个 hook，不重装/不重打补丁），记
   `attachguard.promoted mode=block source=ready-file`。
4. 缺失 / skew（ts 早于进程启动）/ 超时 / `mode=audit` / 自检失败 ⇒ **保持 audit** +
   `attachguard.degraded reason=ready-timeout|ready-audit|selfcheck-fail:...`，
   **不拒绝（fail-open）**。panic 仍有效（`-Dstar_sword.attachguard=off` 不装 hook）。

状态文件格式新增 `request=<请求档位>` 与 `ready=<pending|applied>`；状态行三态：
`block armed` / `block requested -> audit degraded(ready-timeout)` /
`block unavailable(selfcheck-fail:…)`。

### 拒绝即产出候选行（⑩-C）

`attachguard.blocked` 行带 `path="<规范化绝对路径>"` 与
`candidate=logs/attach-rejected.jsonl`；Java 侧 `TrustCandidate` 读日志尾、异步算 SHA，
追加可直接粘贴进 `trust.jsonl` 的单行 JSON。**native 只多记路径字段，不改
`ss_attachguard_is_trusted()` 判据；工具绝不自动信任。**

### 武装前自检（硬门）

武装前用同一套 `ss_attachguard_is_trusted()` 跑模拟调用：
helper 的 sskey、trust TSV 前 4 条路径的 `<path>=` 与 `<path>=mode=reclaim` 变体、
空 options / 外来路径负向。任一"应当豁免却没豁免" ⇒ **不武装**：
`attachguard.selfcheck.fail reason=<vector> action=doNotArm`，状态
`armed=0 reason=selfcheck-fail:<vector>`。运行期 block 档下无 key 且无 trust 时仍拒绝武装
（否则第一条 reclaim 就被自己锁死）；**启动期 `-agentpath` 是例外**：它先按 audit 装 hook
并等就绪文件（见上节），超时降级而不是"不武装"。这是 fail-open：不武装/降级 = 不拦截。

### 典型日志

```text
event=attachguard.trust.load file=... entries=2 match=path-only sha=java-async
event=attachguard.selfcheck.ok vectors=8 identity=sskey+trust trustEntries=2
event=attachguard.init mode=block key=present trustEntries=2 waitMs=3000
event=attachguard.armed target=instrument.dll!Agent_OnAttach mode=block patch=atomic8 ...
event=attachguard.audit call=1 trusted=0 trust=none options=<...> truncated=0
event=attachguard.blocked options=<剥壳后> source=unknown rc=-1 truncated=0
event=attachguard.pass rc=0 trusted=1 reason=sskey
```

装不上/自检不过时**不会假装成功**：

```text
event=attachguard.unavailable reason=module-not-loaded action=failOpen
event=attachguard.unavailable reason=symbol-not-found action=failOpen
event=attachguard.unavailable reason=prologue-unsupported action=failOpen
event=attachguard.unavailable reason=selfcheck-fail:no-trusted-identity action=doNotArm
```

### MinHook 的用法（为什么只借一半）

`MH_CreateHook` 只**构建 trampoline**（搬运目标函数前几条指令并接回），本身不写目标函数、
不暂停线程。真正落补丁/摘补丁的 `MH_EnableHook`/`MH_DisableHook`/`MH_RemoveHook` 内部会挂起
全进程线程——A5-5/A5-6 禁止，所以这三个 API 一个都不调用：

- 补丁由本仓库自己构造 8 字节（`E9 rel32` + 原字节 `[5..8)`）并用 **`InterlockedExchange64`**
  一次落下（要求目标函数 8 字节对齐，否则 `unavailable(reason=target-not-8byte-aligned)`）；
- 还原是同一 8 字节的原子写回；**不释放 trampoline**（in-flight 调用不会跳进已释放内存）。

### A5 纪律（由 `selfcheck.ps1 §11.11` 文本断言强制）

- **A5-3**：引入 `MH_*` 的**那个文件**必须有 `__try/__except`（MSVC）或
  `__try1/__except1`（MinGW）；MinGW 下 `#define asm __asm__`、函数
  `noinline,noclone,optimize("O0")`（-O2 会把 SEH 元数据优化掉，实测崩）。
  同一翻译单元只允许一次。
- **A5-4**：写代码段的文件里必须真的出现 `InterlockedExchange64(` **调用**（不是注释）。
- **A5-5/A5-6**：不调用 Freeze / SuspendThread / StopThread / TerminateThread。
- **A5-2**：不 `FreeLibrary`（DLL 生命周期归 JVM）。

### 自测

```powershell
# 离线：A5 + 默认值同源 + 全部历史断言
powershell -NoProfile -ExecutionPolicy Bypass -File .\selfcheck.ps1

# 真 JVM：audit / block(拒绝) / block+trust / trust 缺失 / 自检失败不武装 / log / off / 默认档 + 长跑 + native 入口回归
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-attachguard-selftest.ps1 -SoakSeconds 600
```

> 构建需要 MinHook（`native/minhook`，vendored、只读、随 DLL 一起编译）。
> 没有 cmake 时 `-DllPath` 指一个已构建的 DLL 即可。

### 明确不做

- 不 hook `GetEnv`、不 hook 注入 API、不碰全局 `jvmtiInterface_1_`（设计 §5.1/§7）。
- 不按"空 options"判自己人（echoes 的已知 bug）；没有 `sskey` 也没有 trust 路径就永远不是自己人。
- `sskey` **不是安全边界**：同用户能读凭据文件就能伪造；它只防我方 helper/reclaim 被误伤。
- trust 的 native 路径匹配同样**不是防伪造**（复制同名 jar 到同一路径即可命中）；SHA 复核在
  Java 侧异步做，只告警不回滚。
