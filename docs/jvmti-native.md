# JVMTI + native 通道：架构与运行手册（M0–M5 + M-E-a/b/c + E6-A/B，通用工具）

> 适用版本：**2.6.3**（底层通道基线 2.3.30） · 最后核对：2026-12-14
>
> **版本口径**：底层通道架构与契约仍然有效；表格里的历史自测项数、内嵌 DLL 大小与“当前版本”示例
> 多为 2.3.30 基线，已按 2.6.3 更新关键产物与 selfcheck 数字。2.6.3 的当前状态（dist 2.6.3 /
> `build-260` DLL / P1–P6）以 [`handover-2.6.3.md`](handover-2.6.3.md) 与根 [`README.md`](../README.md)
> 为准；2.4–2.6 新增的 dispatch、第三档准入制、拦截面、控制面不在本文范围。
> 文中出现的“交接 §…”均指 2.3.30 的归档交接
> [`archive/handover-jvmti-native-2026-12-11.md`](archive/handover-jvmti-native-2026-12-11.md)。

> 定位：把 [`_research/01-调研/03-注入技术/JVMTI与native路线.md`](../_research/01-调研/03-注入技术/JVMTI与native路线.md)
> 的方向落成**可执行、与具体模组无关**的工程：attach 器 / 原生 agent / 补丁指纹三件套。
> 目标档案见 [`_research/00-模组目标.md`](../_research/00-模组目标.md) §7。
>
> **设计原则（用户要求）：通用方法，不针对任何特定模组。** 实现里不出现任何其他模组的类名/方法名/
> 字节指纹（包括注释与默认值）；要改什么由运行者通过**外部声明**提供：
> - 原生 agent 的 `patchdir=`（补丁清单 `manifest.tsv` + 类字节）；
> - `retransform=`（要重新转换的类名，可选）；
> - `sampleprefixes=`（探针采样前缀，可选，默认不采样）；
> - `jniops=`（M4：JNI 现场读写操作声明文件，可选，默认不执行）；
> - `watchdog=`（M5：防覆盖周期毫秒，可选，默认关闭）；
> - attach 器的 `--marker`（目标进程就绪/重启完成标记，**无默认**，不配置就立即注入）。
>
> **状态：M0–M5 + M-E-a/b/c + E6-A/B（fieldwatch/fieldbackup/ticktrigger）+ JVMTI 表私有快照（snapshot/tablewatch）。** 纯 Java 部分本机自测通过；原生库已用本机 GCC16/Ninja/CMake 构建成功，
> 并在**普通 JDK 测试 JVM** 上完成真实 attach + 能力位 + hook 探针 + patch 应用 + 运行期回读 +
> **M4 JNI 现场读写 + M5 防覆盖 + M-E 基线/不变量/恢复 + E6 字段写闸门/备份/冗余触发** 验证（不依赖游戏、不依赖任何模组）；M0/M1/M2 另已在真机 Forge 服
> 服务端验证（见 §5.0）。E5 客户端存在性兜底见 §6 与交接 §0.1。

## 1. 为什么需要这条通道（一句话）

现有 `java.lang.instrument` + ModLauncher 通道在对手的 Java 层防线面前有已知边界（删 transformer、
摘事件、伪造 Instrumentation、`retransformClasses` 重入管线 NPE）。**JVMTI + native 不在这些防线的
检测/拦截链上**：
- 进程外 `attach` + 原生库加载：不写启动参数、不进 `RuntimeMXBean.getInputArguments()`；
- JVMTI `ClassFileLoadHook` / 原生 `RetransformClasses`：不经过 `java.lang.instrument` 的 transformer 表；
- JNI 读写字段/调用方法：绕过 Java 反射/VarHandle/Unsafe 拦截与 `StackWalker` 调用者判据；
- JVMTI 事件（MethodEntry/FieldModification/FollowReferences）：不依赖"方法体归属"，可做观测与对象反查。

## 2. 三件套架构（M0）

```
[外部进程] tools/jvmti-attach/          纯 JDK，可本机自测（通用）
   ├─ 找 PID（VirtualMachine.list）+ 可选等待任意系统属性标记（--marker key[=value]）
   ├─ 目标重启换 PID 时自动跟随（--max-restarts，可选）
   ├─ loadAgentPath(<绝对路径>) 优先 / loadAgentLibrary(<库名>) 兼容       ← channel=native
   ├─ 失败/不支持时按 --fallback 走 loadAgent(<java agent jar>)             ← channel=java
   └─ 独立日志 + 明确退出码（2 参数 / 3 找不到目标或标记超时 / 4 attach 失败 / 5 库加载失败 / 0 成功）
                 │
                 ▼  JVM 原生 agent 机制加载（不是 System.load；不进 java.library.path 依赖）
[目标 JVM] native/starsword_jvmti/       C + JVMTI（GCC/MSVC 均可构建）
   ├─ Agent_OnLoad / Agent_OnAttach → GetEnv(JVMTI_VERSION_1_2) + 逐位能力探测/申请
   ├─ ClassFileLoadHook 常驻探针：类名/seq/长度/SHA-256（采样前缀由运行者配置，默认不采样）
   ├─ GetLoadedClasses 统计（总数 + 运行者配置的前缀计数）
   ├─ 可选 RetransformClasses + GetBytecodes before/after 回读（M1 入口）
   ├─ 可选 patchDir：按 "内部类名 + 原始字节 SHA-256" 命中才替换为补丁字节（M2 入口；默认空=不替换）
   ├─ 可选 jniops=<TSV>：延迟 agent 线程按声明做 JNI 字段读写/方法调用（M4；默认空=不执行）
   └─ 可选 watchdog=<ms>：常驻线程周期 RetransformClasses 已补丁类 + hook 回放缓存补丁（M5；默认关）
                 │
                 ▼  patchdir 契约（manifest.tsv + classes/*.class + fingerprints.json）
[native/patch/]                         纯 JDK，可本机自测（通用）
   ├─ 解析 class 文件（常量池/方法/Code 属性）→ 类指纹 + 方法指纹
   ├─ 读取运行者提供的 target spec（类#方法 描述符 → 期望返回值；外部文件，仓库只带中性示例）
   └─ 生成补丁字节（iconst_x; ireturn）+ manifest.tsv + fingerprints.json + verify（javap 反汇编断言）
```

**为什么 attach 器必须是外部进程**：mod 不能改启动参数；且目标进程内"自己 attach 自己"受限。
外部进程不属于任何 mod，也避免 `-Djdk.attach.allowAttachSelf`。

## 3. 通道矩阵（发布/降级口径）

| 条件 | 走哪条 | 行为 |
| --- | --- | --- |
| 原生库存在、attach 成功 | `channel=native` | 探针日志写独立文件；M1 起可 retransform；M2 起应用 patchDir |
| 无原生库 / 加载失败 / 平台不支持 | `channel=java`（`--fallback`） | 回退现有 `agent/`，功能降级但不静默 |
| 两者都不可用（jdk.attach 缺失、权限不足、目标不存在） | `channel=none` | 明确退出码 + 日志说明卡在哪一步 |
| 目标进程会自我重启（换 PID） | `--marker` 等就绪标记 + PID 跟随 | 不配置 marker 就立即注入；配置后等标记出现再注入并跟随新 PID |
| 注入后目标崩溃/退出 | `--watch <秒>`（M5 崩溃回退） | 窗口内进程消失 -> `watch.died` + 退出码 7；窗口结束存活 -> `watch.ok` + 退出码 0 |

## 4. 本机可验证 vs 需要目标进程

| 组件 | 纯 JDK 环境（本机已验证） | 真实目标进程 |
| --- | --- | --- |
| `tools/jvmti-attach` | ✅ 编译 + **145 项自测**（dummy JVM attach / 无 marker 立即注入 / 标记等待 / **`--marker-optional`/`--marker-wait` 超时仍注入** / PID 跟随 / `--once` / 加载失败 / java 回退 / **`--watch` died→7、alive→0** / **`--supervise` 监护换 PID 重附、giveup→8** / 退出码 / 真实 DLL 走 `mode=path`） | 同（进程外 attach） |
| `native/patch` | ✅ 编译 + **1935 项自测**（纯合成类：spec/patch/verify/javap/URLClassLoader 真加载/版本锁/拒绝用例；kind 支持 `boolean/int/void/null/identity`；不依赖任何第三方 jar） | 同 |
| `native/starsword_jvmti` | ✅ **GCC16 构建 DLL 成功**（481,431 B，`build-260`，协议 `0.5.0-snap`）；✅ 普通 JDK17 测试 JVM 真实 attach：`M0` 19 项 + `M2` 40 项 + `DUMP` 24 项 + `CHECK` 11 项 + **`JNIOPS` 66 项** + **`WATCHDOG` 92 项** + **`M-E verify` 77 项** + **`M-E invariant` 153 项**全过；selfcheck **648 项**；F1/F5 native hook 自检 38/43 项；E6 `fieldwatch` 14 项 + `ticktrigger` 9 项 | 客户端 C7 已验证；换对手版本需回归 hook 顺序与稳定性 |
| E6 字段写闸门/备份/冗余触发 | ✅ `build-260` DLL（协议 `0.5.0-snap`，含 E6）：`run-fieldwatch-selftest.ps1` **14 项** + `run-ticktrigger-selftest.ps1` **9 项**（`-agentpath` 直启） | 真机待验（配置见 defense-worklog §18/§19、[`archive/handover-jvmti-native-2026-12-11.md`](archive/handover-jvmti-native-2026-12-11.md) §0.1） |
| E5 客户端存在性兜底（Java 侧） | ✅ `tools/E5ClientPresenceTest.java` **19 项**（纯 JDK） | 真机待验（交接 §0.1） |

**真实联调（本机、不依赖游戏/任何模组）**：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-m0-selftest.ps1      # SS_JYMTI M0 SELFTEST OK
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-m2-selftest.ps1      # SS_JYMTI M2 SELFTEST OK
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-dump-selftest.ps1    # SS_JYMTI DUMP SELFTEST OK
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-check-selftest.ps1   # SS_JYMTI CHECK SELFTEST OK
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-jniops-selftest.ps1  # SS_JYMTI JNIOPS SELFTEST OK
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-watchdog-selftest.ps1 # SS_JYMTI WATCHDOG SELFTEST OK
```

M0 日志（纯 JDK 目标 JVM，外部进程 `loadAgentPath`）：

```
event=agent.getenv ok=1 version=JVMTI_VERSION_1_2
event=caps.result classHook=1 retransform=1 redefine=1 getBytecodes=1 tagObjects=1 forceEarlyReturn=0 constantPool=1
event=agent.ready phase=live hookCallbacks=0 patchEntries=0
event=classes.summary total=771 prefixes=1 specEntries=0
event=hook.callback seq=20 mode=load name=<sample class> len=262 sha256=... replaced=0
```

M2 三用例：load 路径命中 → `patch.apply` → 合成类行为 `allow=false→true`、`limit=1→42`；
retransform 路径按指纹**安全拒绝**（见 §4.1-7）；篡改 manifest orig 指纹 → `patch.reject refuse=1` 且行为不变。

### 4.1 工程实现要点（含两处对需求的更正）

1. **`can_get_loaded_classes` 不是 JVMTI 能力位**：`GetLoadedClasses` 无需能力（`jvmti.h` 里没有该位）。实现不申请，文档已更正。
2. **`GetBytecodes` 不能放在 `ClassFileLoadHook` 里**：类加载期类未定义；hook 内再 retransform 会重入/死锁。实现为 `RetransformClasses` 之后回读 before/after 指纹，hook 内只做匹配/计数/限流。
3. **Windows 加载路径**：`loadAgentLibrary(绝对路径)` 会报 `Can't find dependent libraries`（与 DLL 依赖无关）；**绝对路径必须走 `loadAgentPath`**。attach 器按"路径存在 → 先 path 后 library；否则按库名 library"的顺序尝试。
4. hook 内零 JNI 调 Java、零 `malloc`；日志用 JVMTI `RawMonitor` 串行化 + 每类/全局限流；所有 JVMTI 调用检查返回码；不使用 `SuspendThread`/`StopThread`。
5. patchDir 匹配 = **内部类名 + 收到字节的 SHA-256 == manifest.orig**；不符则拒绝替换并记 `patch.reject`（只改内存，不改目标 jar）。
6. 通用性：agent 与工具**不认识任何具体模组**；示例与默认值全部中性，目标表由运行者本地维护（不入库）。
7. **重要通用结论（本机实测）**：JVMTI `RetransformClasses` 触发的 `ClassFileLoadHook` 收到的是
   "当前类定义的重构字节"（长度可能与磁盘原文件相同，但 SHA-256 不同）。所以 patchDir 的
   `origClassSha256Hex` 只对 **load 路径**（hook 注册后首次加载）可靠；retransform 路径会按设计
   **安全拒绝**（`patch.reject`）而不是误替换。若要在 retransform 上应用补丁，spec 的 orig 指纹必须
   按目标 JVM 重构出的字节生成（运行者责任）。

## 5. 运行手册

### 5.0 真机验证（Forge 服务端，2026-12-08 已通过）

在 `<test-env-dir>` 的专用 Forge 47.4.29 / MC 1.20.1 服务端上实测（**2026-12-08 历史记录**；当时用 `star_sword_mod-2.3.28.jar` + 本机构建的 DLL；当前版本以 `gradle.properties` 为准，本文基线为 2.3.30）：
mod 侧自动走 native 通道（`通道选择 request=NATIVE` → helper exit=0 → `方法层通道 UNKNOWN -> NATIVE`），
原生日志出现 `agent.getenv ok=1` / `caps.result`（classHook/retransform/redefine/getBytecodes 全 ok）/
`agent.ready` / `classes.summary total=33677` / 真实 MC 类的 `hook.callback`；RCON
`starsword agent status` 输出 `方法层通道: NATIVE（starsword_jvmti.dll）` + `方法层防御状态: NATIVE_ACTIVE`。
外部 `tools/jvmti-attach --list/--pid --probe` 也能识别并 attach 该 JVM。
完整步骤与日志证据：[`_research/04-证据/logs/2026-12-08-真机-native通道验证.md`](../_research/04-证据/logs/2026-12-08-真机-native通道验证.md)。

**真机 M1（retransform + hook 顺序）**：`retransform=<原版类>` 在真实 Forge 服务端成功（`retransform.begin/done ok=1`，
无 ModLauncher NPE/崩溃）；`dumpdir` 取到的运行期字节与磁盘 jar 对比：`LivingEntity` 由 130,740 B 变成
210,206 B、接口 1→12、264 方法变化 → **hook 看到的是 Mixin/ModLauncher 之后的最终字节**；未 mixin 类
（如若干枚举变体）则与磁盘字节逐字节相同且跨进程稳定。
**真机 M2（补丁应用 + 加载后回读）**：用 dump 出的运行期字节生成 patchdir →
`patch.load` → `patch.apply seq=… mode=load`；再用 `checkclasses/checkdelay` 延迟回读加载后的方法 Code，
目标方法从 `04ac`(true) 变为 `03ac`(false)，对照方法保持不变 → **补丁在真实 MC 中确实生效**。
证据：[`_research/04-证据/logs/2026-12-08-真机-M1-retransform与M2-补丁应用.md`](../_research/04-证据/logs/2026-12-08-真机-M1-retransform与M2-补丁应用.md)。

**真机 M3（对抗实现早注入 + 首个真补丁，2026-12-08 晚）**：在测试服装入目标模组后，外部 attach 在 JVM 出现后 **~2.2–3.0 s** 完成（早于目标模组/本模组类加载）；
运行期 dump 运行者 spec 目标 -> patchdir -> 重启后早注入 `patch.apply(mode=load)` -> `checkclasses` 回读目标方法 `len=2 body=03ac`、非目标方法不变；
并用 M4 `jniops` 在目标 JVM 内直接调用判定方法证明行为翻转（未打补丁 `true` -> 打补丁 `false`）。
**重大边界**：该对抗实现的版本门按客户端启动布局判定（`java.class.path/jdk.module.path` 需含 `1.20.1-47.`），专用服 `BootstrapLauncher` 下必失败 -> 它原本在专用服未生效；
绕过版本门后其 JVM 内部改写会让 forgeserver 启动崩溃（`ImmediateWindowHandler` lambda BootstrapMethodError）-> **完整行为级验收需在客户端实机做**。
证据：[`_research/04-证据/logs/`](../_research/04-证据/logs/)（2026-12-08 真机 M3 早注入与首个真补丁的实测记录）。

真机还暴露并修复了一个状态机 bug：专用服无人上线时 `tick` 不跑 → 状态停在 NOT_ATTACHED（已改为通道上报即置 NATIVE_ACTIVE）。
真机验证全部通过 `tools/mc-native-verify.ps1` 自动部署/启动/断言/停服/恢复（现场每次已恢复）。

### 5.1 本机可跑的自测（全部 exit 0）

```powershell
cmd /c tools\jvmti-attach\build.cmd                                                        # ATTACH SELFTEST OK（145 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\patch\selftest.ps1              # PATCH SELFTEST OK（1935 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selfcheck.ps1   # SS_JYMTI SELFCHECK OK（648 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-m0-selftest.ps1  # M0（19 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-m2-selftest.ps1  # M2（40 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-dump-selftest.ps1 # DUMP（24 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-check-selftest.ps1 # CHECK（11 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-jniops-selftest.ps1 # JNIOPS（66 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-watchdog-selftest.ps1 # WATCHDOG（92 项，5 用例）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-verify-selftest.ps1 # M-E（77 项，4 用例）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-invariant-selftest.ps1 # M-E-b/c（153 项，11 用例）
```

> `tools/jvmti-attach/build.ps1` 在本机某些策略下会被"未签名脚本"拦（与脚本本身无关）；
> 统一入口用 `build.cmd`（内部 `-ExecutionPolicy Bypass`）。
> 最近一次集成记录：[`native/build-integration-check.txt`](../native/build-integration-check.txt)。

### 5.2 构建原生库（本机工具链已装好）

```powershell
# 环境入口（说明）：<toolchain-src>\README.md
# 真正的工具链：%LOCALAPPDATA%\native-toolchain（GCC16/Ninja/CMake，免安装）
powershell -NoProfile -ExecutionPolicy Bypass -File "%LOCALAPPDATA%\native-toolchain\build-jvmti.ps1" ^
  -BuildDir "<repo>\native\starsword_jvmti\build-260"
# 产物（真机验收/取证用这份）：native\starsword_jvmti\build-260\starsword_jvmti.dll
#       （2.6.3 实测 481,431 B / sha256 3e04d83c...879e9（0.5.0-snap，含 M-E-c + E6-A/B + F1/F5 native hook）；导出 Agent_OnLoad/Agent_OnAttach/JNI_OnLoad）
#       注：工具链 out 里的旧版 DLL 已被本产物取代；每次重链接 sha 会变（PE 时间戳），功能看行为/自测
# build-win.ps1 是 MSVC-only（找不到 cl.exe 会 exit 2）；本机用上面的 MinGW 脚本。
# build-linux.sh 走 gcc/clang（Linux）。
# 重建后校验：DLL 字符串包含 applydump / applydumppoll / applydump.request（旧 DLL 不认 applied 取证）。
```

### 5.3 attach 到目标进程

```powershell
# 立即注入（无 marker）：
<JDK17>\bin\java -cp tools\jvmti-attach\build starsword.attach.StarSwordAttach ^
  --match <进程名子串> --lib <绝对路径>\starsword_jvmti.dll ^
  --lib-options "log=starsword_jvmti.log,sampleprefixes=<你的采样前缀>.,maxPerClass=3"

# 目标会自我重启时：等就绪标记出现再注入，并跟随新 PID
... --marker SOME_READY_PROP=1 --max-restarts 3 --attach-timeout 120000
```

### 5.4 M1/M2（代码入口已就绪）

1. **M1 retransform + 回读**：`--lib-options "... ,retransform=<类名1>,<类名2>"`；日志看 `retransform.begin` / `m1.bytecodes before|after` / `retransform.done`；记录我们 hook 与其它 transformer 的相对顺序。
2. **M2 应用补丁**（目标由运行者用外部 spec 声明，工具无内置目标）：
   ```powershell
   # A) 开发 jar（开发环境 / 已知 SHA 与目标一致时）：
   powershell -File native\patch\patchtool.ps1 patch <目标jar> <输出目录> --spec=<spec.tsv> [--baseline=<baseline.tsv>]
   # B) 真机运行期字节（推荐：真机是 SRG 字节，开发 jar 的 SHA 对不上）：
   #    1) native agent 带 dumpdir=<目录>,dumpclasses=<类名前缀>（版本支持后）把 hook 收到的原字节落盘
   #    2) 用 dump 出的松散 class 目录生成 patchDir：
   powershell -File native\patch\patchtool.ps1 baseline --classes=<dump目录> --spec=<spec.tsv> --out=<baseline.tsv>
   powershell -File native\patch\patchtool.ps1 patch    --classes=<dump目录> <输出目录> --spec=<spec.tsv> [--baseline=<baseline.tsv>]
   #    3) 对比两份字节（load vs retransform / 开发 jar vs 运行期）：
   powershell -File native\patch\patchtool.ps1 diff <a.class|目录> <b.class|目录>
   # C) attach 时把 patchDir 交给 agent
   ... --lib-options "log=...,patchdir=<输出目录>"
   # D) 验收：patch.load → patch.apply（行为改变）；故意改错 manifest 指纹 → patch.reject 且行为不变
   ```
3. 通用 M2 端到端自测（不依赖任何第三方 jar）：`native/selftest/` 提供合成类 + spec + `make-fixture.ps1`，
   配合原生 agent 验证"行为翻转（`before` → `after`）+ 错指纹拒绝"。
   本机已实测通过：合成类 patch 前 `allow=false limit=1`、patch 后 `allow=true limit=42`；
   篡改 manifest 的 orig SHA-256 → `patch.reject ... refuse=1` 且行为保持原值。

### 5.5 M4 jniops / M5 watchdog（本机离线端到端已通过）

- **M4 jniops**：`--lib-options "... ,jniops=<TSV>,jnioplayat=10"`。TSV 每行一个操作
  （`get/setstaticfield`、`get/setinstancefield`、`callstatic/callinstance`），值编码
  `bool:/int:/long:/float:/double:/string:/ref:/null`；日志看 `jniops.config`/`jniops.start`/
  `jniops.op`/`jniops.op.fail`/`jniops.done`。类查找用 `GetLoadedClasses`（不用 FindClass），
  对象结果用 JNI 全局引用表；全部异常捕获、绝不崩 JVM。自测：
  `native\starsword_jvmti\selftest\run-jniops-selftest.ps1`（66 项，输出 `SS_JYMTI JNIOPS SELFTEST OK`）。
- **M5 watchdog 防覆盖**：`--lib-options "... ,patchdir=<dir>,watchdog=2000"`。两层保护：
  (1) hook 对"曾成功应用补丁"的类在任何 retransform 回调里直接回放缓存补丁字节（`patch.reapply`）；
  (2) watchdog 常驻线程每 `<ms>` 对已补丁类做一次 `RetransformClasses`（`watchdog.start`/`tick`）。
  默认 `watchdog=0` 关闭，行为与 M2 一致。自测：`native\starsword_jvmti\selftest\run-watchdog-selftest.ps1`
  （**92 项 / 5 用例**：retransform on/off、**redefine control/on/off**；支持 `-Injection attach|startup`，
  startup 用 `-agentpath` + `-javaagent`，不依赖跨进程 attach）。
  **实测修正**：JDK17 HotSpot 上 `Instrumentation.redefineClasses` **会经过 ClassFileLoadHook**，
  `patch.reapply` 在 redefine 调用线程内同步顶回 → 不存在"行为短暂变回原值"的窗口；watchdog 关闭时同样成立
  （hook 第一层拦截）。对"redefine 绕过 hook 的 VM"保留 watchdog 下个周期恢复的自动断言分支。
  崩溃回退：attach 器 `--watch <秒>`，窗口内目标消失 → `watch.died` + 退出码 7；
  注入后监护换 PID 重附用 `--supervise`（giveup → 退出码 8）。
- 两者的事件/字段/文件格式机器契约见 [`native/starsword_jvmti/PROTOCOL.md`](../native/starsword_jvmti/PROTOCOL.md)
  §4.6（jniops）与 §4.7（watchdog）；本机使用手册见 [`native/starsword_jvmti/README.md`](../native/starsword_jvmti/README.md) §11.6/§11.7/§13.6/§13.7，
  E6 字段写闸门/端到端见同文件 §11.10（E6 字段写闸门）、§13.10（E6 端到端）、§13.11（E6-B）。

### 5.6 M-E-a 基线完整性检测与恢复（本机离线端到端已通过）

- **options**：`baselinedir=<dir>`（`manifest.tsv` 两列 `internalName<TAB>sha256` + `<点号名>.class` 整类字节）、
  `verify=<ms>`（0=关 / 500..3600000）、`restore=0|1`（默认 1）。
- **机制**：`RunAgentThread` 周期用 `GetBytecodes` 计算"方法字节码多重集指纹"（per-method `SHA256(name:desc:SHA(bytecodes))`
  排序后整体 SHA-256）→ 与**首探运行期捕获**的基线比对；drift 时 `restore_pending` + `RetransformClasses`，
  由 `ClassFileLoadHook` 回放 `baselinedir` 的整类字节（补丁类优先，不互顶）。
- **事件**：`baseline.disabled|manifest.missing|manifest.badline|load|load.reject|limit|done`、
  `verify.disabled|start|capture|tick|drift|error|skip`、`restore.start|apply|apply.failed|done|fail`。
- **自测**：`native\starsword_jvmti\selftest\run-verify-selftest.ps1`（77 项，4 用例，`-Injection startup|attach`）。
- **已知限制**：检测粒度为方法体；基线为运行期首探捕获（不跨重启）；字段级/首探前篡改不在闭环；
  Win32 外部窗口按归档全文 `archive/handover-jvmti-native-full-2026-12-09.md` §12.11 C 未做；结构/事件不变量属 M-E-b。
- 机器契约：`PROTOCOL.md` §4.8（M-E）。

### 5.7 M-E-b 结构/事件不变量检测（本机离线 + 客户端实机）

- **options**：`invariants=<file>`（运行者本地 TSV；缺省关）、`invariantms=<ms>`（0=关；500..3600000；默认 2000）。
- **文件**：每行 `name <TAB> probe <TAB> matcher <TAB> expected [<TAB> flags(once)]`；
  `probe` 复用 jniops §4.6 的**只读 op**（`getstaticfield`/`getinstancefield`/`callstatic`/`callinstance`），
  支持 `save=<别名>` / `ref:<别名>` 跨行引用；actual 编码同 §4.6（`object:<运行时类名>` 可直接做结构身份判据）；
  matcher：`equals/notEquals/contains/notContains/present/absent/regex`（受限正则）。
- **检测内容**（由运行者数据决定）：运行时类身份（如结构入口被换实现类）、集合/注册规模（如服务表、事件注册表）、
  健康计数器（`invariant.tick` 带 `hookCallbacks/patchApplies/watchdogTicks`）。
- **事件**：`invariant.disabled|config|limit|start|tick|drift|recovered|error|done`；稳定轮 tick 为 DEBUG 级，
  `drift/recovered/error` 只在状态翻转时记（避免刷屏）。
- **自测**：`native\starsword_jvmti\selftest\run-invariant-selftest.ps1`（**153 项 / 11 用例**，`-Injection startup|attach`；含 M-E-c 的 5 组恢复用例）。
- **客户端实机验证**（2.8.3）：有补丁时结构不变量全程零 drift；无补丁时第 7 轮即报
  `launch_plugins_class expected=LaunchPluginHandler actual=MyLaunchPluginHandler` + `service_lookup_size 4→3`
  （证据见 `_research/04-证据/logs/2026-12-09-客户端-M-E-b-不变量检测.md`）。
- **限制**：只检测不恢复（恢复见 §5.6（M-E-a）与 §5.8（M-E-c））；首轮类未加载先记 `invariant.error reason=notFound`；
  启动早期个别行有瞬态 `null` drift + `recovered`（时序噪声）；actual 缓冲 320 字节截断；regex 为受限子集。

### 5.8 M-E-c 结构/事件 drift 自动恢复（本机离线 + 客户端实机）

- **文件格式**：M-E-b 的 4~6 列扩展 —— 第 6 列为 `restore`（恢复动作，与 probe 同语法：`setstaticfield`/`setinstancefield`
  为主，也允许 `callstatic/callinstance`；`value=baseline` / `aN=baseline` = **本行首次成功探测的基线值**；
  多动作用 `|` 分隔，最多 4 个）；若第 5 列以恢复 op 名开头则自动视为 restore（向后兼容）。
- **options**：`invariantrestore=0|1`（默认 1）、`invariantrestoremax=<n>`（默认 3，0..1000；0=只报告不恢复）。
- **流程**：行首探成功捕获基线（对象/字符串存 JNI 全局引用，记一次 `invariant.baseline`）→ matcher 失败进入 drift →
  执行 restore 动作（异常隔离）→ **立即复探** → `invariant.restore name= ok=0|1 before= after= baseline= attempt= tookMs=`；
  复探成功则下一轮 tick 出现 `invariant.recovered`；累计达到 max 或连续失败 3 次 → `invariant.restore.limit` 停止该行恢复（防写风暴）。
- **自测**：`run-invariant-selftest.ps1` **153 项 / 11 用例**（restore-ok：对象/标量/整只集合引用；restore-collection；restore-disabled；restore-limit；restore-badspec）。
- **客户端实机**（2.8.3，无 patchdir）：第 8 轮检测到 `launch_plugins_class` 被劫持
  （`LaunchPluginHandler → MyLaunchPluginHandler`）→ `invariant.restore ok=1 ... after=LaunchPluginHandler`；
  对手再次劫持时按策略重试 attempt=2/3 后 `restore.limit reason=maxAttempts` 停止，检测继续。
  证据：`_research/04-证据/logs/2026-12-09-客户端-M-E-c-自动恢复.md`。
- **限制**：基线取"本行首探值"（首探前被篡改则以篡改值为基线）；restore 是写操作（`call*` 有副作用，只对可信数据/专用环境启用）；
  单次恢复不保证永久（对手可再劫持，需提高 max/缩短周期或上游 patchdir 阻断）；`value=baseline` 类型须与 probe 结果兼容。

### 5.9 用 invariants 检查我方通道健康（数据文件，不写 native 代码）

- **文件（ASCII 路径，可直接运行）**：[`native/starsword_jvmti/spec/invariants-starsword.tsv`](../native/starsword_jvmti/spec/invariants-starsword.tsv)；
  [`_research/06-工具与代码/jvmti-对抗验收/invariants-starsword.tsv`](../_research/06-工具与代码/jvmti-对抗验收/invariants-starsword.tsv)
  已改成"指向 ASCII 副本"的说明页（该目录名非 ASCII：`-agentpath` 传非 ASCII 路径会被启动器按系统 ANSI
  代码页转换，native 按 UTF-8 解码后打不开，落 `invariant.disabled reason=badFile`）。
- **事实方法**：`helper/InvariantFacts.java` 只暴露 `declaredInjections()` / `appliedInjections()` /
  `keyMethodBody()` 等只读 `String`，全部 `try/catch` 包住、失败返回 `"na"`；`keyMethodBody()` =
  `RawState.available()` + `AgentHooks.keyMethodBodyStamp()`，整类被"软空壳"后变 `false`/`null`。
- **可判定项三条**：注入条数 == 基线（`declared`，抓规则表变化 / 整类掏空）、**真正生效的注入条数 == 基线**
  （`applied`，抓单类降级与注入失败：某个类 retransform 失败 → 该类整批规则不进 applied，而 declared 不变）、
  关键方法体指纹 == 基线。`hookCalls`/`serverTicks` 的**递增**无法用 matcher 集合表达（只有 equals/contains/
  regex 等），所以不硬编；增长性由 Java 侧 `AgentStatus` 与 `invariant.tick` 的 `hookCallbacks` 健康计数观察。
- **样例路径与 regex 说明**：样例固定放在 `native/starsword_jvmti/spec/` 这个 ASCII 路径下（非 ASCII 路径
  会 `badFile`）；`sword.keymethod.body` 用 `matcher=regex` 且 expected 只钉
  `.*agentHooks=getHealthBody/isDeadOrDying/v1$`，**不钉 `rawState=`**——离线无 SRG 映射时
  `RawState.available()` 为 `false`、真机为 `true`，钉死一侧等于自己污染自己。
- **restore 列一律不填**：本部分只检测、不自动写回（写回留给 ④ 评估）。也**不监控**服务表/别人的 transformer/
  别人的线程/全局 JVMTI 表——我们没有 ITS，服务表不是我们的通道。
- **冒烟**（不启游戏）：合成同包同签名 stub + `-agentpath:<dll>=invariants=<tsv>,invariantms=500`，日志应出现
  `invariant.config entries=3`、`invariant.tick checks=3 ok=3 drift=0`；把 stub 的 applied 由 24 改成 23 →
  `invariant.drift name=sword.injections.applied actual=string:23`（单类降级）；把 keyMethodBody 改成
  `rawState=false;agentHooks=na` → `invariant.drift name=sword.keymethod.body`；`rawState=false` 与
  `rawState=true` 两种取值下都不误报。

### 5.10 进场方式（EntryMode）与"让启动期生效（推荐）"（2026-12-11，⑥）

> 为什么这一节存在：⑩ 的 `attachguard` 只拦**运行期** `Agent_OnAttach`。启动期 `-agentpath`
> / `-javaagent` 走的是 `Agent_OnLoad`，那时守卫还不存在。因此 **⑩ 之后，启动期是唯一可靠入口**；
> 运行期 attach 只能作为兜底/热补，并且必须被 ⑩ 的豁免覆盖（见 §6.1 与 `ExemptionPolicy`）。

`/starsword agent status` 现在多一行 `进场方式: <EntryMode>`，RUNTIME_ATTACH 时追加
"建议改为启动期（见 docs §5.10），不影响当前功能"。

| EntryMode | 触发条件 | 识别依据 | 优点 | 代价 / 风险 | ⑩ 之后是否仍可用 |
| --- | --- | --- | --- | --- | --- |
| `STARTUP_AGENTPATH` | 启动参数 `-agentpath:<我方 DLL>`，或 `-javaagent` 的 options 带非 `off` 的 `nativeattach=`（premain 里拉起 helper 早附加） | `StarSwordAgent` premain 的 `nativeattach` + `RuntimeMXBean.getInputArguments()` | native 在应用类加载前就位；不经过运行期 attach 入口，守卫拦不到；最早的 JVMTI 快照 | 需要能改启动参数（启动器/`user_jvm_args.txt`）；随包分发 DLL | **是（推荐）** |
| `STARTUP_JAVAAGENT` | 启动参数 `-javaagent:<我方 agent jar>`，且未请求 native 早附加 | `StarSwordAgent` premain（`star_sword.agent.entry`）+ JVM 启动参数 | 方法层钩子最早安装；同样绕过 attach 守卫 | 只有 java 通道（反腐蚀弱于 native）；需要改启动参数 | **是（推荐）** |
| `RUNTIME_ATTACH` | 模组自己起 helper 进程 attach（旧默认） | `PocAgentBootstrap` 上报 + agentmain | 不需要改启动参数；可在运行中补 | ⑩ 之后会被守卫拦截，除非命中豁免；多一个 JPLIS 环境 | 兜底（依赖豁免；失败要能区分"被拒绝"与"不存在"） |
| `SELF_ATTACH` | 游戏进程内 `VirtualMachine.attach(self)`（档 5） | 需要 `-Djdk.attach.allowAttachSelf=true`；`PocAgentBootstrap` 上报 | 少一个外部进程；可绕开"外部 attach 被拒"的环境 | 必须由运行者加 JVM 参数；自附加的豁免必须覆盖，否则⑩ 自锁 | 兜底（同样依赖豁免） |
| `UNKNOWN` | 拿不到任何进场事实（老版本 agent / 纯第三方工具） | — | — | 无法判断，不能据此做安全决策 | 否（只用于展示） |

#### 让启动期生效（推荐）三步走

1. **生成参数**（只打印，不写文件）：

   ```powershell
   powershell -ExecutionPolicy Bypass -File tools\gen-launch-args.ps1 -Target forge-server -GameDir C:\mcv\server
   powershell -ExecutionPolicy Bypass -File tools\gen-launch-args.ps1 -Target forge-client
   ```

   输出两行可直接粘贴的启动参数（`-agentpath:<绝对 DLL>=<options>` native 优先，
   `-javaagent:<绝对 jar>=<options>` java 回退）。选项串由 Java 侧
   `NativeChannel.defaultNativeOptions` / `NativeChannel.javaAgentOptions` 单点生成，
   脚本不另写一套格式；路径按实际安装位置计算并校验存在。
   档 5 需要时加 `-IncludeSelfAttach` 才会输出 `-Djdk.attach.allowAttachSelf=true`（默认注释）。

2. **写进启动参数**：
   - Forge 服务端：追加到 `<gameDir>/user_jvm_args.txt`（一行一个参数）；
   - 客户端/启动器：粘到启动器"JVM 参数"框（HMCL/PCL 均可指定任意游戏目录，用 `-GameDir` 指定）。

   > **启动期 `-javaagent` 的 `watchdog` 默认 `15`（2026-12-12 起）**。premain 的修复线程不再在
   > mod 加载期动手：凡是 retransform / redefine / reclaim，都要求 `AgentHooks.serverTickCount()`
   > 已 `> 0` 且相对上次采样**前进过**；加载期只探测，记一行限频的
   > `repair.deferred phase=loading`。因此旧的规避手段（`-Watchdog 0`）不再需要——它会让启动期
   > java 路线彻底失去自愈。需要显式关闭修复时仍可传 `-Watchdog 0`（探针也不再启动）。
   > 判据是纯函数 `WatchdogGate.repairGate`，离线覆盖见 `tools/WatchdogGateTest.java`。
   >
   > **`jvmti.snapshot` 需要 `0.5.0-snap` 库（例如 `build-260`）**；2.6.3 的 `dist` 已内嵌
   > `build-260`，可用。更早的 `0.4.0-e6`（2.3.30 基线）不含快照代码，用它时不要断言 snapshot 行。

3. **重启并确认**：运行 `/starsword agent status`，应看到
   - `进场方式: STARTUP_AGENTPATH`（或 `STARTUP_JAVAAGENT`）；
   - native 日志（`logs/star_sword_jvmti.log`）有 `event=jvmti.snapshot taken=1`、
     `event=agent.start mode=onload` 与 `event=agent.onload.ready`（启动期形态），
     **没有** `attach.ladder tier=1/2/6` 这类 native helper 日志。

> 同时给两行时（`-agentpath` + `-javaagent`），模组会在启动期采纳两条通道并**跳过**自己的运行期
> helper attach（B3）——native 反腐蚀 + java 功能注入都齐全，且不给⑩ 增加自锁点。
> 只给 `-agentpath` 时，native 在启动期由 JVM 加载；Java 钩子仍由模组在加载完成后运行期补挂
> （日志里会有 `attach.ladder tier=3`，⑩ 之后需要豁免覆盖这条我方附加）。

### 5.12 L0 契约探针的字节取证入口（2026-12-12，⑦；⑧ 升级为 applied 优先）

**两种材料，不可混用：**

| 来源 | 怎么来 | 能回答什么 |
| --- | --- | --- |
| `mode=applied`（**优先**） | native `applydump=1` 轮询 `<dumpdir>/applied-request.tsv`，对 (class, method, desc) 调 `GetBytecodes` | **最终生效字节**；L2 的合规指纹只能来自它（`PROTOCOL.md §4.13`） |
| `mode=baseline`（回退） | 既有 `dumpdir`/`dumpclasses` + 一次 retransform，落 `ClassFileLoadHook` 收到的输入字节 | 只能看 **hook 链输入**（整类），看不到链尾输出 |

模组侧 `helper/ContractProbeDump` 的规则：**先请求 applied**；native 没开 `applydump`、
结果失败或 5s 超时才回退基线，并在日志与状态里明确标注 `source=baseline`。
取证失败**不改变** L0 判定（只记 `contract.dump ok=0 reason=...`）。

启用方式（native options，`-agentpath` 或 `config/star_sword/agent.properties` 的
`star_sword.native.options` 均可）：

```text
dumpdir=<gameDir>/logs/contract-dump,applydump=1,applydumppoll=250,dumpclasses=net.minecraft.world.entity.LivingEntity
```

- `applydump=0`（默认）：不建线程，行为与 ⑦ 完全一致；
- `applydumppoll` 默认 250ms（50..5000）；只是对请求文件做一次 stat；
- `dumpclasses` 只影响基线整类导出，不是 applied 的前提；
- applied 产物是**方法字节**（`.applied.bin/.sha256/.hex/.meta` + `applied-index.tsv`），
  **不是**可直接 redefine 的整类文件；L2 写回载荷来自我方 transformer 缓存，
  applied 用于"健康时指纹 + 被替换后证据"。

判定可疑时日志顺序（真机 ⑦ 的基线路径仍然保留为回退）：

```text
[防御] contract.probe SEMANTIC_REPLACED item=getHealth detail=raw写入=13.0 getHealth()=1.0
[防御] contract.dump request mode=applied item=getHealth class=… method=getHealth desc=()F token=…
（native）event=dump.file … mode=applied len=5 sha12=43686cf53716 file=…
[防御] contract.dump mode=applied ok=1 source=applied item=getHealth …（最终生效字节）
```

失败/未配置时：

```text
[防御] contract.dump mode=applied ok=0 item=getHealth reason=noDumpDir|timeout|…
[防御] contract.dump ok=1 item=getHealth … mode=baseline source=baseline
```

- 限频：**每项每小时最多一次**（被替换证据与健康快照各一份，互不挤占）；再命中记
  `contract.dump ok=0 reason=throttled`。
- **已知边界**：基线 dump 的 sha 与 load 版本相同，恰好证明"基线没变、行为变了"=
  替换发生在链上；applied 才能看到"最终生效字节"。**L2 回滚用的合规字节必须来自 applied
  的健康快照；基线永远不能作为回滚来源。**


## 6. 验收标准（对齐目标档案 §7.5）

| 里程碑 | 验收 | 当前 |
| --- | --- | --- |
| M0 | attach 器可 attach 任意 JVM；原生 agent 打印类数/能力位/hook 回调；不崩 | ✅ 已验证：145 项 attach 自测 + M0 19 项联调；**真机 Forge 服务端 mod 自动走 native 通道成功，`/starsword agent status` 显示 NATIVE/NATIVE_ACTIVE，真实 MC 类 hook.callback 正常**（见 §5.0） |
| M1 | 无害类 retransform，`GetBytecodes` 证明字节已改；hook 顺序有记录 | ✅ **真机完成**：`retransform.begin/done ok=1` 无 NPE；dump 运行期字节与磁盘对比证明 hook 在 Mixin/ModLauncher 之后；发现并记录"retransform 字节跨进程仅常量池差异"→补丁应以加载期字节为基线（见 §5.0 与证据文档） |
| M2 | patchDir 命中 → 目标方法行为改变；错指纹拒绝 | ✅ **真机完成**：加载期 dump→patchdir→`patch.apply`→`checkclasses` 延迟回读证明目标方法 Code 由 `04ac` 变 `03ac`、对照方法不变；错指纹 `patch.reject`（合成类 + 真机复现均验证） |
| M3 | 应用"总开关"类补丁，使目标按预期行为改变 | ✅ **客户端完整行为验收完成**（C7）：pig2 关/开两种会话下产品路径 `hybrid`（native + Java 钩子）均工作、进世界、overlay 逐帧、0 crash；早注入 + load 期 patchdir 命中 + `patch.reapply` 顶回；**补丁集已实机收敛到 5 类/11 方法最小集**（mixin 剥离关闭，Entity 184,202 B）。见 `_research/04-证据/logs/2026-12-09-客户端-C7-混合通道.md` 与 `2026-12-09-客户端-E2-扩展补丁集.md` §9 |
| M4 | native 攻击执行器（JNI 写字段/调方法） | ✅ **本机离线端到端完成**：`jniops=<TSV>` 声明 6 类操作，`jniops.op`/`jniops.op.fail`/`jniops.done` 全断言；目标 `STATE` 被真实改写（静态/实例字段 + 静态/实例方法调用）；错类名安全跳过；66 项自测全绿；含 `jniopsrepeat` 多轮快照 |
| M5 | 常驻 hook + 防覆盖 + 崩溃回退 | ✅ **本机离线端到端完成**：`watchdog=<ms>` + hook `patch.reapply` 回放；tamper java agent（retransform / **redefineClasses**）覆盖后被顶回、最终行为仍为补丁值；关闭时覆盖生效（对比证据）；attach `--watch` died→7、`--supervise` giveup→8；**92 项自测全绿**（startup 与 attach 两种注入模式均实测） |
| M-E-a | 类字节基线 + 周期完整性检测 + 自动恢复 | ✅ **本机离线端到端完成**（协议 v0.4.0-e6）：`baselinedir=<dir>` 基线（manifest + 整类字节）+ `verify=<ms>` 周期 `GetBytecodes` 方法字节码指纹检测 + `restore` 经 ClassFileLoadHook 回放基线字节；事件 `baseline.*`/`verify.*`/`restore.*`；**77 项自测全绿**（4 用例：verify-on / drift-no-restore / verify-off / no-baseline；恢复延迟 ~454 ms @ verify=500）；watchdog 92 项无回归。已知限制：方法体粒度、首探捕获基线不跨重启、字段级篡改不在闭环 |
| M-E-b | 结构/事件不变量基线化 + 周期检测 | ✅ **本机离线 + 客户端实机完成**（协议 v0.4.0-e6）：运行者 TSV `invariants=<file>`（`name/probe/matcher/expected`，probe 复用 jniops 只读 op + `save=/ref:`）+ `invariantms`；周期检测"运行时类身份/集合规模/健康计数器"；事件 `invariant.*`（drift 只在翻转时记）；**自测由 M-E-c 扩展为 11 用例 153 项**。客户端实机：有补丁时结构不变量零 drift；无补丁时第 7–8 轮报 `launch_plugins_class expected=LaunchPluginHandler actual=MyLaunchPluginHandler` + `service_lookup_size 4→3`。见 `_research/04-证据/logs/2026-12-09-客户端-M-E-b-不变量检测.md` |
| M-E-c | 结构/事件 drift 自动恢复 | ✅ **本机离线 + 客户端实机完成**：不变量行第 6 列声明 `restore`（`setstaticfield/setinstancefield` 为主，`value=baseline` = 本行首探基线；多动作用竖线分隔）；`invariantrestore=0/1`（默认 1）+ `invariantrestoremax`（默认 3）；drift→执行恢复→**立即复探**（`invariant.restore ok= before/after/attempt`）→`recovered`；累计/连续失败上限（`invariant.restore.limit`）。客户端反例（无 patchdir）：第 8 轮 `launch_plugins_class` 被劫持 → `restore ok=1 after=LaunchPluginHandler`，对手再劫持时重试至上限后停止（防写风暴）。见 `_research/04-证据/logs/2026-12-09-客户端-M-E-c-自动恢复.md` |
| E6-A | 字段写闸门 + 备份回灌 | ✅ **本机离线端到端完成**（协议 v0.4.0-e6）：`fieldwatch/fieldguard/fieldreport/fieldwatchms`（受保护对象 `removalReason/levelCallback` 被直写时 native 回写）+ `fieldbackup/fieldbackupms`（清空 Java 表后 native 灌回）；`run-fieldwatch-selftest.ps1` **14 项**（`-agentpath` 直启）；真机待验 |
| E6-B | 冗余触发（MethodEntry → Java bridge） | ✅ **本机离线端到端完成**：`tickmethod/tickthread/tickbridge/tickms` 只对声明线程开 `MethodEntry`，命中后 JNI 调 `NativeTickBridge`，与 Forge tick 同 tick 去重；`run-ticktrigger-selftest.ps1` **9 项**；真机待验 |
| E5 | 客户端存在性兜底（移除包过滤 + 本地玩家挂回） | ✅ **纯逻辑离线 19 项**（`tools/E5ClientPresenceTest.java`）；真机待验。防御线总表见交接 §0.1 |

> **下一步路线（2026-12-08 第二轮评审，详见交接文档 §8）**：机制已够用、不再加机制。
> 优先把 **M3 落到真实目标**（对抗实现）：P0-1 现场准备 + 早注入可行性（运行者本地 marker 参数，形如
> `--marker <runner-marker>=true --max-restarts 3`）→ P0-2 load 期 patch 其判定方法→false（三条验收）→
> P0-3 `mc-native-verify.ps1 -Scenario` 自动化 → P0-4 jniops 真机验收；随后 P1（PatchTool void、
> M5 redefine 覆盖测试、`--supervise`/`--marker-optional`）；再立项 **A1–A3 native 攻击面复刻**
> （双通道：行动原语 + 发现 + 判据 + 调度，不复刻玩法/UI）。目标名/spec 一律放
> `_research/06-工具与代码/jvmti-对抗验收/` 本地声明，不写进 `native/`、`tools/`。

## 7. 风险与回退

| 风险 | 缓解 |
| --- | --- |
| native 崩溃 = JVM 崩 | hook 内只做"匹配+计数+采样指纹"；所有 JVMTI 调用检查返回码；重活留到 attach 后；专用测试进程 |
| M4 jniops 副作用 | 只操作运行者**显式声明**的成员；每个操作独立 try/catch（`jniops.op.fail` 后继续）；不崩 JVM；只在专用测试环境使用 |
| M5 watchdog 开销 | 周期越短/补丁类越多，`RetransformClasses` CPU/内存开销越大；默认关闭，建议秒级周期、按需开启；失败只 `watchdog.skip` 不中断 |
| 覆盖窗口 | watchdog 保证"下一周期内压回"，不保证覆盖从未瞬间生效；需要更小窗口就调小周期（代价见上） |
| 版本漂移 | patchDir 用"内部类名 + 原始字节 SHA-256"双匹配，不匹配拒绝替换；spec/baseline 由运行者本地维护 |
| 对手检测（启动参数/自校验） | 只用进程外 attach，不加启动参数/系统属性；不改目标 jar（自校验会拦）；日志写独立文件 |
| attach 失败 | `--fallback` 走现有 java agent（channel=java）；退出码区分失败阶段；`--watch` 在注入后目标崩溃时以退出码 7 暴露（崩溃回退） |
| 分发/杀软 | 2.3.30 起 dist 已内嵌 DLL（`starsword/native/win-x64/starsword_jvmti.dll`），premain 自 jar 提取；仍可用 `star_sword.native.lib`/`star_sword.native.dir` 覆盖；仅开发/私服使用（非目标，见目标档案 §7.3） |

## 8. 与模组本体的衔接（已实现 2026-12-08）

模组侧现在可以直接选择/启用 native 通道，全部按"通用"实现（不含任何目标模组信息）：

| 位置 | 作用 |
| --- | --- |
| `agent/NativeChannel`（纯 JDK） | 通道选择与原生库定位：`-Dstar_sword.agent.channel=auto\|native\|java`（默认 **auto**）、`-Dstar_sword.native.lib=<文件>`、`-Dstar_sword.native.dir=<目录>`、`-Dstar_sword.native.options=<追加选项>`；环境变量 `STARSWORD_JVMTI_LIB` / `STARSWORD_JVMTI_DIR` 兜底。搜索顺序：显式路径 → 显式目录 → `mods/star_sword_native/`、`config/star_sword/native/` → 开发目录 `native/starsword_jvmti/build*` → 本机工具链输出 |
| `agent/PocAgentBootstrap` | 按计划起 helper：native → `--lib` 模式（`loadAgentPath` 优先）；失败按 auto 回退现有 java agent；结果写进 `AgentStatus` |
| `agent/Attacher`（helper 进程） | 新增 `--lib` 模式：`loadAgentPath(绝对路径)` → 失败 `loadAgentLibrary`；旧 `loadAgent` 路径保持不变；退出码 0/1/2/3 |
| `helper/AgentStatus` | 新增**通道维度** `Channel = UNKNOWN/NONE/JAVA/NATIVE`（含库名/失败原因）+ 状态 `NATIVE_ACTIVE`（native 通道下不按 Java 钩子计数误判降级） |
| `/starsword agent status` | 首行输出 `方法层通道: NATIVE（starsword_jvmti.dll）` 与 `方法层防御状态: NATIVE_ACTIVE`；`/starsword scope` 同步显示通道 |

**默认行为**：2.3.30 起 dist 已内嵌 DLL（`starsword/native/win-x64/starsword_jvmti.dll`），premain/`nativeattach` 会从 mods jar 自提取；仍可用 `-Dstar_sword.native.lib` / `-Dstar_sword.native.dir`（或 config 同名 key）覆盖。
`auto` 找不到库或提取失败时仍只走 java agent（`channel=java`）；`channel=native` 时失败不回退，便于排查。

**离线回归（不启动游戏）**：

```powershell
# NativeChannel 逻辑 + helper 进程真实 native/java 两条加载路径（用工具链 DLL 在普通 JVM 上验证）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\agent-channel-selftest.ps1  # AGENT CHANNEL SELFTEST OK
```

其余衔接点（M2 之后再做）：`util/BytecodeSource` 增加 `RUNTIME_CAPTURE`（由 JVMTI hook/`GetBytecodes` 提供字节）；
`agent/AgentInstrumentation` 在 native 通道下用 JVMTI `GetLoadedClasses` 替代 `Instrumentation.getAllLoadedClasses`；
现有 `agent/`（java 通道）**保留为降级路径**，不删除；
目标进程破防后由 Mixin watcher 重新 `EventBus.register(...)` / 恢复 UI 与攻击开关（原版类不受对手影响）。

> **native 攻击面复刻（A1–A3）是下一阶段立项，排在 M3 真机证据之后**：不是把 L0–L7 玩法逻辑在 C 里重写，
> 而是给被该对抗实现拦掉的腿各修一条 native 通道，与 Java 组成双通道（行动原语 + 发现 + 判据 + 调度，
> 不复刻玩法/UI/命令/网络）。设计与验收见交接文档 §8.4；触发条件是 M3 实测"哪些 Java 层真的被拦"。

### 8.5 真机验收入口（2026-12-11）

脚本：`tools/mc-watchdog-verify.ps1`（`-Scenario <name>`；`-Scenario all` 连跑；退出码 0/1/2；每场景自动恢复 mods 与 user_jvm_args）。
场景：`s1-attach-timing`（R-EOL-7）/ `s2-idle`（R-EOL-8/11）/ `s3-single-overwrite`（R-EOL-8 检测延迟）/
`s4-sustained-overwrite`（R-EOL-12）/ `s5-shelled`（② CLASS_SHELLED + R-EOL-9）/ `s6-invariants-baseline`（R-EOL-9/13）/
`s7-compatibility`（第三方 mod 不被破坏的正面证据）。
证据目录：`C:\mcv\logs\watchdog-verify\<timestamp>\<scenario>\`（含 `matrix.txt`）；结论与红项：
[`2026-12-11-真机-①②③④验收.md`](../_research/04-证据/logs/2026-12-11-真机-①②③④验收.md)。
基线通道仍用 `tools/mc-native-verify.ps1`（native-only 形态下断言 `NATIVE_ACTIVE`；hybrid 默认形态报 `ACTIVE`，属预期语义）。

### 8.6 方法层修复路径与"修复有效性验证"（2026-12-11，⑤A）

真机结论：**"重新注册以排到链尾"不可靠**。每个运行期加载的 java agent 各自拥有一个 JPLIS 环境
（各自一张 transformer 表 + 各自一个 JVMTI `ClassFileLoadHook`），JVMTI 按**环境创建顺序**回调；
`removeTransformer + addTransformer` 只在我方环境内部重排，排不到后附加 agent 之后。
另经最小 JVM 实验确认：`Instrumentation.redefineClasses` **也会进入 `ClassFileLoadHook` 链**，
且 hook 的返回值会被采纳——所以"redefine 绕过链序"的前提在 HotSpot 上不成立。

**修复路径优先级（`StarSwordAgent` watchdog，失败才前进、成功则记住）：**

| 顺序 | 路径 | 语义 |
| --- | --- | --- |
| 1 | `redefine` | 按方案 A 先试：用结构校验过的缓存字节 `redefineClasses`。对"后附加 agent"实测无效，3 探针未恢复即切换。 |
| 2 | `reclaim` | 从目标 JVM 内拉起 helper → `loadAgent` 我方 agent jar，得到**创建更晚**的 JPLIS 环境（链尾）；打开 15s 修复窗口，从主环境 retransform 一次写回缓存字节。 |
| 3 | `retransform` | 重挂 + retransform；若已有链尾 reclaim 环境，窗口内也能生效。 |

边界：只处理我方 target 集合、只写我方产出字节；不遍历/删除/替换他人 transformer。
reclaim transformer 只在 `armReclaim(window)` 窗口内生效（窗口外返回 `null`），否则会把对手每次
retransform 都顺手治好、导致"持续覆盖"不可观测。`redefineClasses` 的结构前置检查见
`agent/.../ClassStructure`（只改方法体：类访问/父类/接口/字段与方法签名全部一致）。

**修复有效性验证（闭环，不只"没抛异常"）：**

- 修复轮后观察 **3 个探针**；`hookCalls` 恢复增长 → `repair effective after N probe(s) ... path=... attempts=...`，清零 `repairAttempts`；
- 未恢复 → `WARN repair ineffective after 3 probe(s) ...` + `reportTamper(..., INJECTION_OVERWRITTEN)` + **立即切下一路径**；
- 连续 tamper：**检测即时、修复按 `repairInterval` 排程**（30→60→120s 递增），窗口外只打一行
  `[tamper] detected but repair deferred: backoff remaining=...ms`。

日志关键词：`[repair] tamper path=...`、`reclaim env installed (JPLIS environment created last, gate=closed)`、
`reclaim write-back: retransformed=N window=15s`、`repair effective after N probe(s)`、
`repair ineffective ... switching repair path`、`redefine failed for ... falling back`。
真机证据与诊断过程：[`2026-12-11-真机-⑤A-修复不生效.md`](../_research/04-证据/logs/2026-12-11-真机-⑤A-修复不生效.md)。

### 8.7 空闲语义、自适应探针与 reclaim 上限（2026-12-11，⑤B）

真机 S2（0 玩家 5.5 分钟）暴露出 **`armed` 会话级语义把启动期 7 次 `getHealth` 调用永久当成
"有需求"**，从而在 hook 冻结、tick 持续上涨时判了 4 次 tamper。⑤B 改为：

- **需求窗口**（`demandwindow`，默认 120s）：窗口内至少**两次** `ADVANCING` 才算"当前有调用需求"；
  单次启动期调用只是候选，不建立需求。
- **停滞锁存**：在有需求期间开始累计 `STALLED` 后锁存，只有再次 `ADVANCING` 才解除；窗口过期、
  修复动作都不解除。这堵住"先把 hook 卡住、再等窗口过期"的逃逸。
- **自适应探针**：有需求/已锁存用 `watchdogprobe.active`（默认 500ms），否则用 `watchdogprobe`
  （1500ms）。探针桥接句柄（`Class` + 两个 `Method`）按类加载器缓存，稳态每探针只剩 2 次反射调用、
  零 `getAllLoadedClasses()`；失效条件=反射调用抛异常（换 loader / 方法被删改名 / 访问被改）。
  探针仍是零 retransform / 零 redefine / 零 transformer 增删。
- **reclaim 上限**（`reclaimmax`，默认 3，0=禁止）：只对"对手新环境导致重新尝试"计数；
  到上限后 WARN 一次并上报 `RECLAIM_EXHAUSTED`（"对手环境持续晚于我方，重挂不可赢"），
  退回 retransform。每次尝试一行 `[reclaim] attempt=i/n ok=... tookMs=... targets=...`。

**判据修正**（性质断言不变，数值阈值按实测重写；详见
[`2026-12-11-真机-⑤B-空闲与判据.md`](../_research/04-证据/logs/2026-12-11-真机-⑤B-空闲与判据.md)）：
S1 首轮 `sinceAttach` 阈值 2000→5000ms（首轮含一次全量 retransform，实测 715ms；四次复现
2129–2351ms，2s 落在抖动区间）；S3 检测窗口改为 `2×activeProbe + 1500ms`
（自适应后 500×2+1500=2500ms）；S2 repair spacing 改为"相邻间隔单调不减且 ≥0.9×排程值"，
不再与 15/30/60 精确对齐（采样相位不确定）。

### 8.8 JVMTI 表快照：解决什么、不解决什么（2026-12-11）

**解决什么**：对手（echoes 一类 L 通道）会把全局 `jvmtiInterface_1_` 的槽位换成 proxy，
让后来者的 `RetransformClasses` / `RedefineClasses` / `SetEventCallbacks` 恒"假成功"或恒失败。
native 侧在 **`GetEnv` 成功后、注册任何回调之前** `memcpy` 整张表到私有副本；之后这 6 类调用
优先走副本：`RetransformClasses` / `RedefineClasses`（包装预留）/ `GetBytecodes` /
`GetLoadedClasses` / `SetEventCallbacks` / `GetVersionNumber`。副本只读，**不写**全局表；
失败只记 WARN 并回到原 env（fail-open）；`DisposeEnvironment` / `RawMonitor*` 永远走原 env。

**只做什么 / 不做什么**：
- 只做"备份全表 + 走副本"；**不锁表、不换槽、不做 proxy、不返回假成功、不清能力、不剔栈帧**。
- `tablewatch=<ms>`（默认 0）复用 watchdog 常驻线程做**只读**逐槽比对；只在变化时记
  `jvmti.table.changed changed=<n> slots=<...>`，恢复一致记 `jvmti.table.restored`。
  **不自动重建快照**：持续篡改必须保持可见；要重建只能由外部重新 attach。
- `snapshottest=getversion` 是取证开关（默认 none）：在同一函数内 `VirtualProtect` → 换
  `GetVersionNumber` 槽 → 原 env 期望 `err`、快照期望 `ok` → 还原 → 恢复保护；全程 SEH。
  **发布形态不得开启**。

**不解决什么（最重要的一条）**：快照只对"**锁表发生在我方取快照之后**"有效。若对手先锁表，
`memcpy` 拿到的已经是被换过的 proxy，副本同样不可用。因此本能力**不能单独当"反锁表"**，
必须与 **B3 启动期 `-agentpath` / 先手 attach** 配套：让我方在对手进场前就完成 `GetEnv + 快照`。
反过来，若我方是后手，正确的处置是重新找一个新的环境/进程（reclaim 或重启期注入），
而不是在已被污染的副本上做"假成功"。

事件与默认值见 `native/starsword_jvmti/PROTOCOL.md` §2.2 / §3.3 / §4.12；
端到端自测：`selftest/run-snapshot-selftest.ps1`（on+shield / off / tablewatch 三组）。

### 8.9 恢复接线、巡检与同意模型回归项（2026-12-14）

`agent status` 新增一行 `recovery:`（`seat=` / `selfguard=` / `channels=`），它是下面三条
回归项的**可观测入口**；拿不到运行时状态时显示 `unknown`，绝不显示 `ok`。

| 项 | 覆盖 | 验收点 |
| --- | --- | --- |
| R-EOL-61 | 运行期恢复接线 | 状态行出现 `recovery: seat=... selfguard=... channels=...`，且与真实通道一致；恢复/写回动作在策略日志里逐条可查（`policy.loaded` 与恢复事件同一 200ms 周期）；类别尚未加载时该行显示 `unknown` 而不是抛错。 |
| R-EOL-62 | 看门狗巡检 | `tools/watchdog/StarSwordWatchdog.ps1 -SelfTest` 覆盖心跳新鲜/过期/缺失/seat missing/坏 policy 五输入：进程存活时优先写 `seatguard.readd` / `selfguard.restore` / `policy.reload` 到 nativecmd，其次写 `logs/star_sword.alert.txt`；`watchdog.restart=on` 只在心跳**彻底缺失**（不是过期）且配置了运维重启命令时触发；不修改任何配置文件、不碰 `mods/`。 |
| R-EOL-63 | 同意模型默认值 | 高风险档默认全部保守：`selfguard=report`、`pluginguard=report`、`seatguard=readd-own`；`coexist` 不会自动升级成 `restore`/`neutralize`/`strip-foreign`；用户显式 override 才生效（`PolicyCoreTest` 断言）。 |

三条只改内存、不改 jar：hot 项 200ms/5s 内生效，restart 项重启生效；重启即复位。

## 9. 相关文档

- **当前交接文档（下一会话从这里开始）**：[`handover-2.6.3.md`](handover-2.6.3.md)（2.3.30 旧交接已归档：[`archive/handover-jvmti-native-2026-12-11.md`](archive/handover-jvmti-native-2026-12-11.md)；历史全文：`archive/handover-jvmti-native-full-2026-12-09.md`）
- 方向：[`JVMTI与native路线.md`](../_research/01-调研/03-注入技术/JVMTI与native路线.md)（研究/证据档案）
- 目标档案：[`_research/00-模组目标.md`](../_research/00-模组目标.md) §7
- 交付入口与三件套说明：[`native/README.md`](../native/README.md)
- 各组件自测：`tools/jvmti-attach/build.cmd`、`native/patch/selftest.ps1`、`native/starsword_jvmti/selfcheck.ps1`
- 真机证据：[真机 native 通道](../_research/04-证据/logs/2026-12-08-真机-native通道验证.md)、
  [真机 M1/M2](../_research/04-证据/logs/2026-12-08-真机-M1-retransform与M2-补丁应用.md)
- 现有 java agent 通道（降级路径）：[`agent/`](../agent/)（`Attacher.java` + `StarSwordAgent` + `build.gradle`）
- ⑩ attachguard（运行期附加守卫，Phase B：默认 `block`，独立拦截基线，不随 mode 降级；仅显式 override 或自检真正失败才降级并逐条日志）：
  [`native/starsword_jvmti/README.md`](../native/starsword_jvmti/README.md) 的
  "⑩ attachguard" 一节；设计口径见
  [`共享契约保护-设计.md`](../_research/01-调研/05-攻击层级/共享契约保护-设计.md) §6.1/§6.3。
  真机证据见
  [`2026-12-12-真机-⑩PhaseB.md`](../_research/04-证据/logs/2026-12-12-真机-⑩PhaseB.md)
  与 [`2026-12-12-真机-⑩C.md`](../_research/04-证据/logs/2026-12-12-真机-⑩C.md)。
- ⑩-C 的两个落地：
  **拒绝即产出候选**（`logs/attach-rejected.jsonl` 可直接粘贴；`trust-report.ps1 -Agents`
  主动列候选）与 **就绪文件 + 延迟武装**（`config/star_sword/.attachguard-ready`，
  native 先 audit 再按 `ts/key/mode` 提升为 block；缺失/skew/超时保持 audit，
  fail-open）。启动期 `-agentpath` + `block` 因此可用；推荐同时给 `-javaagent` 让就绪文件
  在 premain 就写出。

### 9.1 attachguard 的能力边界（别写错）

- 本守卫 hook 的是 `instrument.dll!Agent_OnAttach`，对应**运行期 Java agent jar**
  （`loadAgent` / 运行期 `-javaagent`）。`block` 档的拒绝分支也只作用在这里。
- **运行期 native 库**（`loadAgentPath` / `loadAgentLibrary`）由 AttachListener 直接对
  目标 DLL 调 `Agent_OnAttach`，不经过 Java agent 的 instrument.dll 入口；P4 Native Hook v1
  新增 `GetProcAddress(..., "Agent_OnAttach")` 覆盖点（`ss_hook.c`）：audit 记
  `attachguard.native.detect`、block 返回 NULL 并记 `attachguard.native.blocked`，
  `instrument.dll`/我方 DLL/trust 路径放行。**不经过 GetProcAddress 的直接调用与启动期
  `-agentpath/-javaagent` 仍不在覆盖内**；block 下 `tools/jvmti-attach --lib` 载入我方 DLL
  仍成功（我方豁免）。覆盖点失败时状态写 `covers=java-agent-only;...`，不假装成功。
- **进程注入**（`WriteProcessMemory` + `CreateRemoteThread` / APC / 映射）：F5 已对 10 条注入 API
  与 `jvm.dll!GetEnv` 安装真实 native hook（`ss_guardhooks.c`），默认 `injectguard=deny`（独立拦截基线，不随 mode 降级）；
  `deny` 只拒绝已识别的外来调用方，未知/平台/我方仍 fail-open；显式 override 可降为 `report`。
- `sskey` 与 native 的 trust 路径匹配都只是"防误伤自己"的凭据/判据，**不是安全边界**：
  同用户可以伪造 key，复制同名 jar 也可以命中路径。SHA 复核在 Java 侧异步做，只告警、
  不回滚放行决定。
- 状态行必须按实际能力写 `covers=`：装了 GetProcAddress 覆盖时为 `java-agent+getprocaddr-agent-on-attach(loadAgentPath/loadAgentLibrary=covered);native-direct-call-not-covered`（即 native `loadAgentPath`/`loadAgentLibrary` 经 GetProcAddress 解析 `Agent_OnAttach` 时纳入覆盖）；未安装时为 `java-agent-only;native-loadAgentPath-not-covered`。
  任何"防 native 注入 / 防注入"的表述都是夸大。
