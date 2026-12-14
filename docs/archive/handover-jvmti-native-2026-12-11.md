# 交接文档：JVMTI + native 通道（2026-12-09 整理）【已归档】

> **已归档（2026-12-14）**：本文是 **2.3.30** 时的交接快照，已被 2.6.3 交接取代。
> **当前入口**：[`../handover-2.6.3.md`](../handover-2.6.3.md)；
> **架构/运行手册**：[`../jvmti-native.md`](../jvmti-native.md)。
> 文中版本号、产物大小、"当前/下一轮"均为当时状态，仅作历史存证，不再维护。
>
> 原适用版本：2.3.30 · 最后核对：2026-12-11

> **给下一个会话（历史）**：架构/运行手册看 [`jvmti-native.md`](../jvmti-native.md)；
> 三件套总览看 [`../../native/README.md`](../../native/README.md)；机器契约看
> [`../../native/starsword_jvmti/PROTOCOL.md`](../../native/starsword_jvmti/PROTOCOL.md) 与
> [`../../tools/jvmti-attach/README.md`](../../tools/jvmti-attach/README.md)。
> **历史执行全文**（M0–M5 逐轮记录、E0/E1/E2''/E6 实验、评审与路线草稿）见
> [`handover-jvmti-native-full-2026-12-09.md`](handover-jvmti-native-full-2026-12-09.md)（只读参考）。
> 证据日志索引见 §8。

---

## 0. 一句话现状

**JVMTI 机制层已实机验证；防御线（E0–E6/E5）目前仅离线 e2e，真机验收见 §9.1**：原生 JVMTI 三件套（attach 器 / native agent / 离线 patch 工具）通用化；
**Phase 2 分发路线成立**（`JAVA_TOOL_OPTIONS` env premain → 拉起 helper → native 早附加，无外部常驻进程）；
对目标对手（2.8.2 / 2.8.3）**补丁集收敛到 5 类/11 方法并实机关闭 mixin 剥离**（Entity 184,202/184,256）；
**M-E 三件套完成**（M-E-a 类字节基线/检测/恢复、M-E-b 结构/事件不变量检测、M-E-c drift 自动恢复）。
**下一轮主线：A1–A3 native 攻击面（双通道）**；**防御线（防移除 E0–E3 + E6 A/B + E5 客户端兜底）已首轮落地**，见 §0.1；**dist 产物已重建**（`dist/star_sword_mod-2.3.30.JAR` 2,342,563 B / sha `31d9002c…`，内嵌 0.4.0-e6 DLL）；其余候选见 §9。

### 0.1 防御线（防移除）入口

> 设计/落地文档：`_research/01-调研/05-攻击层级/防移除-玩家存在性防御设计.md`（§11 = 首轮落地）。
> 工作日志：`docs/defense-worklog.md` §17（E0–E3）/ §18（E6 首轮）/ §19（E6 收尾 + E5）。

| 落点 | 文件 | 状态 |
| --- | --- | --- |
| E0 存在性权威 | `helper/ExistenceLedger.java` + `helper/ExistenceAuthority.java` | ✅ 离线 e2e（36 项） |
| E1/E3 分型+验证 | `helper/RemovalTriage.java`、`EntityIntegrityProbe.readStructure` | ✅ 离线 e2e（36 项） |
| E2 恢复执行 | `hijack/ProtectedEntityWatchdog.java`（枚举源=PlayerList∪权威表；全链重挂补 tick 表；恢复后显式验证） | ✅ 离线；真机红队待跑 |
| 红队驱动 | `helper/EntityRemover.playerDeepRemove`（默认攻击侧豁免受保护玩家） | ✅ 开关就绪 |
| E6-A 备份回灌 | `native/starsword_jvmti/src/ss_fieldwatch.c`（fieldbackup）+ `src/main/java/.../helper/NativeFieldGuard.java`（`noteNativeBackup`） | ✅ 离线 e2e（清空 Java 表→native 灌回） |
| E6-B 冗余触发 | `native/starsword_jvmti/src/ss_ticktrigger.c` + `helper/NativeTickBridge.java` + 同 tick 去重 | ✅ 离线 e2e（9 项；MethodEntry→Java） |
| E5 客户端兜底 | `client/LocalPlayerPresence*.java` + `RemovalPacketFilter` + `ClientPacketListenerMixin`（见 defense-worklog §19） | ✅ 离线 e2e（19 项）；真机待验 |
| native tag 备份 | — | ⏳ 未做（E6-A 已用 native 独立 global ref 集合做等效备份） |

### 0.2 里程碑总表

| 里程碑 | 状态 | 一句话结果 |
| --- | --- | --- |
| M0 attach + 探针 | ✅ 真机（服务端） | 自动 native 通道、能力位、`hook.callback` 有真实 MC 类 |
| M1 retransform + 字节 dump | ✅ 真机 | `RetransformClasses ok=1` 无 NPE；dump 与磁盘对比证明 hook 在 Mixin/ModLauncher 之后 |
| M2 patchdir 应用 | ✅ 真机 | 运行期 dump→patchdir→`patch.apply`→`checkclasses` 回读目标方法 `04ac→03ac`；错指纹 `patch.reject` |
| M3 真实目标补丁 | ✅ 客户端 | C7：pig2 关/开均进世界、0 crash；早注入 + load 期 patchdir + `patch.reapply` 顶回；ext2→ext3 最小集 **5 类/11 方法**，Entity 184,202 |
| M4 jniops | ✅ 离线 + 真机最小验 | 6 类 JNI 操作 + `jniopsrepeat`；**66 项**自测；服务端真实目标行为翻转 |
| M5 watchdog 防覆盖 | ✅ 离线 e2e | `patch.reapply` 回放 + `watchdog` 周期 retransform；retransform/redefineClasses 双覆盖路径；**92 项** |
| M-A 混合通道 | ✅ 客户端 | native 反腐蚀 + Java 钩子并存：`NATIVE + Java 钩子（hybrid…）`；pig2 在场亦工作 |
| M-E-a 类字节基线/检测/恢复 | ✅ 离线 e2e | `baselinedir`/`verify`/`restore`；**77 项**，恢复延迟 ~454 ms @ verify=500 |
| M-E-b 结构/事件不变量检测 | ✅ 离线 + 客户端 | `invariants`/`invariantms` 数据驱动；**153 项**；无补丁时第 7–8 轮报结构劫持 `launch_plugins_class → MyLaunchPluginHandler`、`service_lookup_size 4→3` |
| M-E-c drift 自动恢复 | ✅ 离线 + 客户端 | 基线捕获 + `restore` 动作 + 立即复探 + 限次保护；实机 `restore ok=1`（劫持对象被写回），对手再劫持时重试至上限后 `restore.limit` |
| Phase 2 分发路线 | ✅ 客户端 | env premain → `Attacher` helper → native 早附加（DLL 自 mods jar 内嵌提取）；Entity 184,202 |
| 通用性（版本升级） | ✅ 客户端 | 2.8.3 零代码改动（只换 spec/patchdir）→ Entity 184,256、结构 OK、哨兵等价恢复 |
| **A1–A3 native 攻击面** | ⏳ 未开始 | 见 §9（A1 调度器 / A2 句柄集合 / A3-L5 原语包） |

---

## 1. 当前基线（本机，Lead 在 unrestricted 上下文实测）

| 自测 | 项数 | 命令 |
| --- | --- | --- |
| attach 器 | **145** | `cmd /c tools\jvmti-attach\build.cmd` |
| PatchTool | **1935** | `powershell -File native\patch\selftest.ps1` |
| native selfcheck | **548** | `powershell -File native\starsword_jvmti\selfcheck.ps1` |
| M0 / M2 / dump / check / jniops | 19 / 40 / 24 / 11 / 66 | `native\starsword_jvmti\selftest\run-*-selftest.ps1` |
| watchdog（M5） | **92** | `…\run-watchdog-selftest.ps1`（`-Injection startup\|attach`） |
| verify（M-E-a） | **77** | `…\run-verify-selftest.ps1` |
| invariant（M-E-b/c） | **153** | `…\run-invariant-selftest.ps1` |
| E6 字段写闸门 + 备份 | **14** | `…\run-fieldwatch-selftest.ps1`（`-agentpath` 直启，不依赖 attach） |
| E6-B 冗余触发 | **9** | `…\run-ticktrigger-selftest.ps1`（同上） |
| E0（`ExistenceLedgerTest`） | **36** | `javac -encoding UTF-8 -d build/tools-test src/main/java/.../helper/ExistenceLedger.java tools/ExistenceLedgerTest.java` → `java -cp build/tools-test ExistenceLedgerTest` |
| E1/E3（`RemovalTriageTest`） | **36** | 同上换 `helper/RemovalTriage.java` + `tools/RemovalTriageTest.java` → `java -cp build/tools-test RemovalTriageTest` |
| E5（`E5ClientPresenceTest`） | **19** | `javac … client/RemovalPacketFilter.java client/LocalPlayerPresenceLogic.java tools/E5ClientPresenceTest.java` → `java -cp build/tools-test E5ClientPresenceTest` |
| agent 通道 | 24 PASS | `powershell -File tools\agent-channel-selftest.ps1` |
| premain patch / nativeattach | 59 / 92 | `agent\selftest\premain-*-selftest.ps1` |

**产物**：
- 原生 DLL：`native/starsword_jvmti/build-e6/starsword_jvmti.dll` = **213,445 B**，sha256
  `f1a0d27dfa30…2b04`，协议 **0.4.0-e6**（含 E6-A/B）；工具链 out 里的旧版 DLL（已被本产物取代）已弃用。
- 分发 jar：`dist/star_sword_mod-2.3.30.JAR` = **2,342,563 B**，jar sha256
  `31d9002c2ec55a3ab6feb5e1569330f2121d0a4bbe40628e37a3abf415c313cd`，内嵌
  `starsword/native/win-x64/starsword_jvmti.dll`（213,445 B，sha `f1a0d27d…`）；
  `dist/star_sword_mod-2.3.30.sha256` 为准（2026-12-10 00:52:25 由
  `gradlew distJar -PssNativeLib=…build-e6\starsword_jvmti.dll` 重建，jar 与 `build/libs` reobf 包逐字节一致）。
- agent jar：`agent/build/libs/star_sword_agent-1.0.0.jar`（**845,909 B**，含 premain patch/nativeattach），
  由 `distJar` 内嵌进 mod jar（`agent/star_sword_agent.jar`，sha `a17406a1060a0937…`）。

> **E6 增量（2026-12-10）**：native 新增字段写闸门（`fieldwatch*`）+ 备份回灌（`fieldbackup*`）+ 冗余触发（`tickmethod/tickthread/tickbridge/tickms`），协议 **0.4.0-e6**；产物即上方 `build-e6` DLL 与 dist jar（内嵌同一新 DLL；旧版 DLL 已不在包内）。
> 自测：`run-fieldwatch-selftest.ps1`（14 项）/ `run-ticktrigger-selftest.ps1`（9 项），均 `-agentpath` 直启、不依赖 attach。
> **跨进程用例（attach / `--wait-target` 类）在受限上下文（含部分子代理会话）会失败**：
> `VirtualMachine.attach` 被拒、`VirtualMachine.list()` 恒空 —— 环境限制，不是代码回归；换 unrestricted 终端复跑即可。
> 每次 DLL 重链接 sha 都会变（PE 时间戳），功能看行为/自测。

### 1.1 一键回归

```powershell
cmd /c tools\jvmti-attach\build.cmd
powershell -NoProfile -ExecutionPolicy Bypass -File native\patch\selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selfcheck.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-m0-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-m2-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-dump-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-check-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-jniops-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-watchdog-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-verify-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-invariant-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-fieldwatch-selftest.ps1 -Build
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-ticktrigger-selftest.ps1 -Build
powershell -NoProfile -ExecutionPolicy Bypass -File tools\agent-channel-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File agent\selftest\premain-patch-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File agent\selftest\premain-nativeattach-selftest.ps1 -SkipBuild
# E0/E1/E3/E5 纯 JDK 离线自测（javac 到 build/tools-test 后运行；类名同文件名）
javac -encoding UTF-8 -d build/tools-test src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/ExistenceLedger.java tools/ExistenceLedgerTest.java
java -cp build/tools-test ExistenceLedgerTest
javac -encoding UTF-8 -d build/tools-test src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/RemovalTriage.java tools/RemovalTriageTest.java
java -cp build/tools-test RemovalTriageTest
javac -encoding UTF-8 -d build/tools-test src/main/java/cn/autoforged/star_sword_mod_1785589476/client/RemovalPacketFilter.java src/main/java/cn/autoforged/star_sword_mod_1785589476/client/LocalPlayerPresenceLogic.java tools/E5ClientPresenceTest.java
java -cp build/tools-test E5ClientPresenceTest
# 构建/分发/编译（注意显式 JDK17）：
$env:JAVA_HOME='C:\path\to\jdk-17'
.\gradlew.bat compileJava :agent:compileJava -x createMinecraftArtifacts -I gradle\offline-pins.gradle
.\gradlew.bat distJar -x createMinecraftArtifacts -I gradle\offline-pins.gradle   # → dist/<ver>.JAR + .sha256
```

---

## 2. 代码地图（当前）

### 2.1 三件套（通用工具，零目标名）

| 路径 | 作用 |
| --- | --- |
| `tools/jvmti-attach/` | 进程外 attach 器（纯 JDK）：PID 发现/`--list`、就绪标记 `--marker [--marker-optional/--marker-wait]`、PID 跟随、`--wait-target`、`--lib`(loadAgentPath 优先)/`--lib-dir`/`--lib-options`、`--java-agent-jar` 回退、`--watch`(died→7)、`--supervise`(giveup→8)、独立日志；自测 **145** |
| `native/starsword_jvmti/` | 原生 JVMTI agent（C11）：入口/能力、`ClassFileLoadHook`（探针 + `patchdir` 应用 + M5 `patch.reapply` 回放 + `dumpdir`）、`GetLoadedClasses`、`retransform`+`GetBytecodes`、`checkclasses/checkdelay`、`jniops`（含 repeat/waitclass）、`watchdog`、**`baselinedir/verify/restore`（M-E-a）**、**`invariants/invariantms/invariantrestore/invariantrestoremax`（M-E-b/c）**、**`fieldwatch/fieldguard/fieldreport/fieldwatchms/fieldbackup`（E6 字段写闸门 + 备份回灌）**、**`tickmethod/tickthread/tickbridge/tickms`（E6-B MethodEntry 冗余触发）** |
| `native/patch/` | 纯 JDK 离线补丁工具：`scan/fingerprint/baseline/patch/verify/diff`；jar **或** `--classes=<dir>`；spec 5/6 列 TSV；kind `boolean/int/void/null/identity`；输出 patchdir（manifest 4 列 + classes + fingerprints.json）；自测 **1935** |
| `native/selftest/` | 通用合成夹具 + `make-fixture.ps1`（M2 合成类验证） |

### 2.2 模组/agent 侧接线（Java）

| 文件 | 作用 |
| --- | --- |
| `src/.../agent/NativeChannel.java` | 通道选择（`auto\|native\|java`）+ 原生库搜索（显式→目录→`<gameDir>/mods/star_sword_native`、`config/star_sword/native`→开发目录→工具链 out） |
| `src/.../agent/PocAgentBootstrap.java` | 启动 helper（native `--lib`，失败按 auto 回退 java）；native 成功后再追加 Java 钩子（hybrid） |
| `src/.../agent/HybridChannelPolicy.java` | hybrid 决策纯函数（离线可测） |
| `src/.../agent/AgentConfig.java` | **config 开关**：`<gameDir>/config/star_sword/agent.properties`，优先级 系统属性 > config > 默认（对手重启丢 `-D` 时的保命通道） |
| `agent/src/.../agent/StarSwordAgent.java` | agent 入口：`premain`/`agentmain`；`mode=bridge\|probe\|guard\|patch\|native`；`patchdir=`（纯 Java 加载期补丁，M-E-b 前身）、`nativeattach=auto`（premain 拉起 Attacher，Phase 2）、`libOptions=` |
| `agent/src/.../agent/NativeEarlyAttach.java` | premain → DLL 定位/内嵌提取 → 异步 `Attacher` helper（**已加固**：清 `JAVA_TOOL_OPTIONS`、小内存、防递归标记、失败重试一次） |
| `agent/src/.../agent/PatchDirTransformer.java` | 纯 JDK `ClassFileTransformer`：patchdir 命中判据（类名+SHA） |
| `agent/src/.../agent/Attacher.java` | helper jar 入口（Main-Class）：`--lib` native 模式 + 旧 `loadAgent` 模式 |
| `src/.../helper/AgentStatus.java` | 通道/状态上报（`NATIVE_ACTIVE`；native 上报即置位，别退回 tick 驱动） |
| `src/.../helper/CoverageReport.java` | `/starsword scope` 显示通道与降级提示 |

### 2.3 运行脚本

| 脚本 | 作用 |
| --- | --- |
| `tools/mc-client-verify.ps1` | 客户端一键：mods 备份/部署（大写 `.JAR`）→ 启动 → 证据/日志断言 → 停客户端 → 自动恢复；`-Scenario baseline\|adversary\|custom`；**禁止 PS 管道调用，用文件重定向** |
| `tools/mc-native-verify.ps1` | 服务端一键：部署 mod → 启动 MC 服 → RCON/日志断言 → 停服 → 自动恢复；`-Scenario m0\|m3-early\|m3-late\|jniops\|watchdog` |
| `tools/starsword-premain-setup.ps1` | E6 部署：staging agent jar（含 compat 片段目录）+ MANIFEST/sha 校验 + 打印 `JAVA_TOOL_OPTIONS` 三种形式 + `-WriteLauncherCmd`；`-PatchDir` 校验 patchdir 契约 |
| `tools/agent-channel-selftest.ps1` | 通道/混合/extraction/dist jar/premain 静态检查 |
| `tools/classdump-mixin-diff.ps1` | ModLauncher classDump 的 mixin marker 差分 |
| `agent/selftest/premain-*-selftest.ps1` | premain patch / nativeattach 端到端自测（真实 DLL） |

---

## 3. 契约速查（改代码前必看）

### 3.1 native agent options（逗号分隔，大小写不敏感，`ss_` 前缀兼容）

| key | 默认 | 说明 |
| --- | --- | --- |
| `log` / `loglevel` | `starsword_jvmti.log` / info | 独立日志；info/warn/error/debug（**稳定轮 invariant.tick 为 DEBUG**） |
| `patchdir` | 空 | 补丁目录（manifest.tsv + classes/） |
| `sampleprefixes` | 空（不采样） | hook 抽样前缀（点号），`*`=全部 |
| `retransform` | 空 | attach 后一次性 retransform 的类 |
| `maxperclass` / `maxtotal` | 3 / 20000 | hook 日志限流 |
| `dumpdir` / `dumpclasses` | 空 | 运行期字节导出（hook 收到的替换前字节） |
| `maxdumpclass` / `maxdumpfiles` | 2 / 200 | dump 限流 |
| `checkclasses` / `checkdelay` | 空 / 30 | attach 后延迟回读的类（最多 16） |
| `jniops` / `jnioplayat` | 空 / 10 | M4：JNI 现场操作声明文件（PROTOCOL §4.6） |
| `jniopswaitclass` / `jniopstries` / `jniopsinterval` | 空 / 0 / 1000 | 执行前等待类加载（tries=0 → 轮询上限 60 s） |
| `jniopsrepeat` / `jniopsrepeatcount` | 0 / 1 | 多时刻快照（每轮 `jniops.run index= atMs=`） |
| `watchdog` | 0 | M5：防覆盖周期毫秒（0/100..3600000），对已补丁类周期 retransform |
| `baselinedir` | 空 | M-E-a：类字节基线（manifest + `<点号名>.class`） |
| `verify` / `restore` | 0 / 1 | M-E-a：方法字节码指纹周期检测间隔 / 检测到 drift 时是否恢复 |
| `invariants` / `invariantms` | 空 / 2000 | M-E-b：结构/事件不变量声明文件 + 周期（0=关；500..3600000） |
| `invariantrestore` / `invariantrestoremax` | 1 / 3 | M-E-c：是否启用 restore 列 / 每行累计恢复上限（0..1000，0=只报告） |
| `fieldwatch` | 空 | E6：`<点号类>:<字段>[:null|capture]`，字段名可写 `f_146795_/removalReason` 多候选；空 = 关闭 |
| `fieldguard` | 空 | E6：`<点号类>:<静态方法>`（`()[Ljava/lang/Object;`）返回受保护对象；不配则 arm 不到 |
| `fieldreport` | 空 | E6：`<点号类>:<静态方法>`（`(Ljava/lang/String;)V`）回写回调，供 Java 侧计数 |
| `fieldwatchms` | 1000 | E6：受保护对象集合同步周期（100..60000ms；回写由事件唤醒，不受它限制） |
| `fieldbackup` / `fieldbackupms` | 空 / 5000 | E6-A：`<点号类>:<静态方法>`（`([Ljava/lang/Object;)V`）native→Java 备份回灌周期 |
| `tickmethod` / `tickthread` / `tickbridge` / `tickms` | 空 | E6-B：`<类>:<方法>` + 线程名 + `<类>:<静态方法>` + 节流；MethodEntry 冗余触发 |
| `selftest` | 1 | SHA-256 自测开关 |

### 3.2 patchDir 契约

```
patchdir/
  manifest.tsv        # UTF-8 无表头 4 列 TAB：internalName  origClassSha256Hex  patchedClassSha256Hex  methodCount
  classes/<点号内部名>.class
  fingerprints.json
```
匹配 = **内部类名 + 收到字节 SHA-256 == manifest.orig**；不符 `patch.reject refuse=1` 原样放行。
**用加载期字节生成 patchdir**（运行期 dump / jar 内字节），**不要用上次 retransform 字节**（跨进程不稳定）。

### 3.3 dump 产物

```
<dumpdir>/<点号内部名>.class
<dumpdir>/<点号内部名>.class.sha256
<dumpdir>/dump-index.tsv   # sha256 TAB mode(load|retransform) TAB internalName TAB length TAB isa=…
```

### 3.4 外部 attach 器（tools/jvmti-attach）

`--pid/--list/--match`、`--marker <属性[=值]>`、`--marker-optional` / `--marker-wait <秒>`、`--timeout/--interval/--delay/--max-restarts/--once`、`--wait-target <秒>`、`--probe [--props-prefix]`、`--lib <路径或库名>`、`--lib-dir`、`--lib-options`、`--java-agent-jar/--agent-options/--fallback`、`--log`、`--watch <秒>`（died→7）、`--supervise`（giveup→8）。
退出码：0 成功 / 2 参数 / 3 未找到或未注入 / 4 加载失败 / 5 配置 / 7 `--watch` died / 8 `--supervise` giveup。

### 3.5 离线 PatchTool

```
PatchTool scan|fingerprint|baseline|patch|verify (--classes=<dir> | <jar>) --spec=<spec.tsv> [--baseline=...] [--out=...]
PatchTool diff <a.class|dirA> <b.class|dirB>     # 有差异 exit 1
spec 行：internalName TAB kind(boolean|int|void|null|identity) TAB value TAB methodName TAB methodDescriptor [TAB origClassSha256]
```
jar 模式：orig SHA 由 jar 计算（天然版本锁）；`--classes` 模式：orig 取 dump 字节 SHA。

### 3.6 agent jar（premain / native 早附加，Phase 2）

`-javaagent:<agent jar>=<opts>`（`opts` 逗号分隔）：
- `mode=bridge`（默认，Java 方法层守卫）｜`probe`（只读诊断）｜`guard`｜`patch`（只装 patchdir 变换器）｜`native`（只做 nativeattach，不装 Java 守卫）
- `patchdir=<dir>`（与 §3.2 同契约；`mode=patch` 或与 bridge/probe 组合）
- `nativeattach=auto|<dll 绝对路径>`：premain 里定位 DLL（显式 → config `star_sword.native.lib`/`native.dir` →
  `<gameDir>/mods/star_sword_mod-*.JAR` 内嵌资源解到 `config/star_sword/premain/native/<sha12>/`），异步拉起
  `java -cp <agent.jar> …Attacher <pid> --lib <dll> --lib-options "<opts>"`（helper 小内存、清 `JAVA_TOOL_OPTIONS`、防递归标记、失败重试一次）
- `libOptions=<单选项>`（多选项请写 config）
- 日志：`loaded via premain|agentmain | mode=… | patchEntries=N`、`patch.*`、`premain.native.*`（start/spawned/disabled/failed/retry/helperEnv）

**部署形态（客户端产品路线，已实机验证）**：

```properties
# <gameDir>/config/star_sword/agent.properties  （UTF-8；重启不丢；优先级见 §3.8：`-D` > config > 默认）
star_sword.native.options=log=<gameDir>/logs/star_sword_jvmti.log,patchdir=<patchdir 绝对路径>[,invariants=...,invariantms=2000,...]
# native.lib 可省略：从 mods/star_sword_mod-*.JAR 内嵌提取
```
```
JAVA_TOOL_OPTIONS=-javaagent:<gameDir>\config\star_sword\premain\<compat-segment>\star_sword_agent.jar=mode=native,nativeattach=auto
```

### 3.7 不变量声明（M-E-b/c，运行者本地 TSV；PROTOCOL §4.9）

```
name<TAB>probe<TAB>matcher<TAB>expected[<TAB>flags(once)][<TAB>restore]
```
- probe：jniops §4.6 **只读 op**（`getstaticfield/getinstancefield/callstatic/callinstance`），`key=value` 语法，`save=<别名>` / `ref:<别名>` 跨行引用；
- matcher：`equals/notEquals/contains/notContains/present/absent/regex`（受限正则）；actual 编码同 §4.6，`object:<运行时类名>` 做结构身份判据；
- restore（M-E-c）：`setstaticfield/setinstancefield` 为主（也允许 `call*`）；`value=baseline` = 本行首探基线；多动作 `|` 分隔；异常隔离 + 限次。
- 建议：`invariantms=2000~5000`、只声明少量关键不变量；有补丁场景应全程 `drift=0`。

### 3.8 开关落 config（`<gameDir>/config/star_sword/agent.properties`）

> 动机：对手的判脏自重启会重建命令行，`-Dstar_sword.*` 会全部丢失；落 config 后新进程重新读文件，开关仍生效。

- **优先级**：显式系统属性 > config 文件 > 默认值；config 文件在进程内首次读取后缓存；key 区分大小写。
- **语法**：每行 `key=value`；空行忽略；`#`/`;` 整行注释；非法行只记日志（`[AgentConfig] 忽略非法行 line=N`）不抛异常；重复 key 后者覆盖。
- **覆盖 key**（与代码常量一致）：`star_sword.agent.channel`（`auto|native|java`，默认 auto）、
  `star_sword.native.lib` / `star_sword.native.dir` / `star_sword.native.options`（追加给 native agent 的 options）、
  `star_sword.poc.hooks`（native 就绪后是否追加 Java 钩子，默认 1；0=native-only）。
- **回退**：文件不存在 = 与无此功能完全一致（全部走系统属性/默认值，不写日志）；读失败只记一条后按无配置处理。
- **文件必须 UTF-8**；示例见 §3.6 部署形态。

---

## 4. 环境与构建

| 项 | 值 |
| --- | --- |
| JDK | `C:\path\to\jdk-17`（显式设 `JAVA_HOME`，本机默认可能是更高版本） |
| 原生工具链 | `%LOCALAPPDATA%\native-toolchain`（GCC16/Ninja/CMake 免安装）；构建 `powershell -File "%LOCALAPPDATA%\native-toolchain\build-jvmti.ps1"`（`-Direct` 单条 gcc 更快） |
| mod 构建 | `$env:JAVA_HOME='…jdk-17.0.11.9-hotspot'; .\gradlew.bat distJar -x createMinecraftArtifacts -I gradle\offline-pins.gradle` |
| 服务端 | `<test-env-dir>`（Forge 47.4.29 / MC 1.20.1 专用服）；控制 `<server-dir>\scripts\mcserver.ps1 start\|stop\|status`；日志 `<server-dir>\logs\server.out.log`；mod 日志 `<server-dir>\logs\star_sword_mod_*.log`；native 日志 `<server-dir>\logs\star_sword_jvmti.log` |
| RCON | 127.0.0.1:25575，密码 `<rcon-password>`；`java -cp "<server-dir>\tmp\rcon;<test-env-dir>\harness-bot\out" RconSend "<cmd>"` |
| 客户端 | HMCL 3.16.3 / 1.20.1-Forge 47.4.23 / JDK17；gameDir `%APPDATA%\.minecraft\versions\1.20.1-Forge`；launch.bat `<client-dir>\launch.bat` |
| 客户端现场 | mods 当前：`pig2mod-1.20.1-2.8.2.jar.bak_clienttest2`（禁用）、`pig2mod-1.20.1-2.8.3.jar`（新样本，启用）、`star_sword_mod-2.3.30.JAR`；证据 `<client-dir>\evidence\<ts>-<scenario>\`；备份 `<client-dir>\mods-archive\mc-client-verify-<ts>\` |
| 脚本编码 | PS 5.1：`.ps1` 必须 **ASCII-only 或 UTF-8 with BOM**；运行加 `-ExecutionPolicy Bypass`；`build.ps1` 被策略拦时用 `build.cmd` |
| config | `<gameDir>/config/star_sword/agent.properties` 必须 **UTF-8**（用 ascii 写中文路径会变 `?`）；路径尽量 ASCII |

---

## 5. 真机操作手册

### 5.1 客户端：Phase 2 产品路线（env premain → native 早附加）

```powershell
$repo='<repo>'
$gd='%APPDATA%\.minecraft\versions\1.20.1-Forge'
# 1) 运行者数据：config（UTF-8）+ patchdir（由运行者本地 spec/PatchTool 生成）
#    star_sword.native.options=log=<gd>/logs/star_sword_jvmti.log,patchdir=<abs patchdir>
# 2) staging agent jar（compat 片段由运行者给）
powershell -File "$repo\tools\starsword-premain-setup.ps1" -CompatPathSegment <compat> -AgentOptions "mode=native,nativeattach=auto"
# 3) 客户端会话（文件重定向，勿用 PS 管道）
powershell -File "$repo\tools\mc-client-verify.ps1" -Scenario adversary -AdversaryJarRegex '<对手 jar 正则>' `
  -ExtraJvmArgs "-D<对手重启抑制键>=true" -AgentMode none `
  -Env "JAVA_TOOL_OPTIONS=-javaagent:<staged>=mode=native,nativeattach=auto" -QuickPlay '<存档>' `
  -MonitorSec 240 -PostWorldSec 40 -OutDir "<client-dir>\evidence\<ts>-<name>" *> "$env:TEMP\run.out.txt"
```
判据：`MC CLIENT VERIFY OK`；agent 日志 `premain.native.spawned exit=0`（单 helper）+ `helperEnv … cleared`；
native 日志 `agent.start`/`patch.manifest.done`/`patch.apply mode=load`；classDump `Entity≈184,202/184,256`（恢复级，
被剥离时 ≈156,752–156,973）；进世界、0 crash、无自重启。
**本对手版本必须显式传重启抑制键**（不传 +10~12 s 判脏重启，重启后对手 transformer 自旋会卡死）。

### 5.2 客户端：外部 attach 实验路线（早注入 / 补丁实验 / 结构探针）

```powershell
# external 模式：attach 器先起（--wait-target），再启动客户端；native options 由 -NativeOptions 给
powershell -File tools\mc-client-verify.ps1 -Scenario adversary -AdversaryJarRegex '<对手 jar 正则>' `
  -AgentMode external -NativeDll '<DLL>' `
  -NativeOptions "log=<out>\agent.log,patchdir=<patchdir>,jniops=<probe.tsv>,jnioplayat=2,jniopsrepeat=2000,jniopsrepeatcount=10,..." `
  -ExtraJvmArgs "-D<重启抑制键>=true" -QuickPlay '<存档>' -MonitorSec 240 -PostWorldSec 40 -OutDir <out>
```
- 结构观测：`jniops` 读 `Launcher.INSTANCE`/`launchPlugins`/`transformStore`/`serviceLookup`；
  正常 `launchPlugins=object:cpw.mods.modlauncher.LaunchPluginHandler`，被劫持为对手实现类。
- `jniops` 声明格式见 PROTOCOL §4.6（TSV，op + 位置参数，`ref:<opIndex>` 引用前面结果）。

### 5.3 服务端：mc-native-verify 一键（M0/M1/M2 回归）

```powershell
powershell -File tools\mc-native-verify.ps1
# 可选：-NativeOptions "<agent options>" -ModJar/-NativeLib/-ExpectChannel/-TimeoutSec/-KeepOpen
# 期望：MC NATIVE VERIFY OK；RCON 输出 方法层通道: NATIVE / 方法层防御状态: NATIVE_ACTIVE
# M2 流程：先纯 dump → PatchTool 生成 patchdir → attach 应用 + checkclasses 回读
```
- 启动前确认 `mcserver.ps1 status`=not running；**不要在服务端运行时重建 DLL**（文件占用）。
- 脚本自动备份/恢复 `<server-dir>\mods` 与 `user_jvm_args.txt`；`-KeepOpen` 不恢复，用完手工收尾。

---

## 6. 坑清单（都踩过，务必读）

1. **Windows 绝对路径必须 `loadAgentPath`**：`loadAgentLibrary(绝对路径)` 报 `Can't find dependent libraries`。
2. **retransform 回读字节不稳定**（跨进程/跨会话常量池差异）→ patchdir 的 orig 只对 **load 路径**可靠；重打 patchdir 用运行期 load dump / jar 字节。
3. **hook 看到的是 ModLauncher/Mixin 之后的字节**（mixin 目标类 ≠ 磁盘字节）；未 mixin 类才与 jar 一致。
4. **专用服无玩家不 tick**：`AgentStatus.tick` 靠玩家 tick 驱动 → native 上报即 `NATIVE_ACTIVE`（别退回）。
5. **`RunAgentThread(thread=NULL)` 报 INVALID_THREAD**：传真实 `java/lang/Thread` 对象。
6. **`can_get_loaded_classes` 不是能力位**；`GetLoadedClasses` 无需能力位。
7. **hook 内禁重活**（Retransform/GetBytecodes/调 Java/大 malloc）→ 放 agent 线程。
8. **DLL 重建与运行中目标冲突**（Windows 文件占用）；构建前查 `mcserver status`。
9. **PS 5.1 编码**：`.ps1` ASCII-only 或 UTF-8 BOM；**禁止用 PS 管道调用 `mc-client-verify.ps1`**（用文件重定向）；`&` 捕获子进程输出可能死锁。
10. **`-KeepOpen` 不恢复现场**：用完手工停服/恢复 mods/user_jvm_args。
11. **`Select-Object -First` 截断 native 命令输出会杀 java 进程**（诊断时输出重定向到文件）。
12. **dump 上限**：`maxdumpclass` 默认 2、`maxdumpfiles` 200；dumpdir 用绝对路径且不含 `,`/`;`。
13. **checkclasses 只在 delay 后扫一次**；`present=0` 多是类还没加载 → 加大 `checkdelay`。
14. **DLL sha 每次重链接都变**（PE 时间戳）；文档 sha 只是当次产物标识。
15. **实现目录零对手名**（`native/`、`tools/jvmti-attach/`、`agent/`、`src/main/java` 的注释/默认值/示例）；对手名/spec/patchdir 只放 `_research/` 或 `<test-env-dir>`（运行者数据）。
16. **premain helper 子进程会继承 `JAVA_TOOL_OPTIONS`** → 递归 spawn premain、attach 到 helper 自己、孤儿进程吃内存 → 必须在 `ProcessBuilder.environment()` 清掉 `JAVA_TOOL_OPTIONS/_JAVA_OPTIONS/JDK_JAVA_OPTIONS`，helper 用小内存 + 防递归标记（已修，勿退回）。
17. **mods 目录多版本对手并存会污染结论**：`-AdversaryJarRegex` 必须覆盖运行期**所有**可能生效的对手 jar；判据异常先 `dir mods\*.jar` 核对。
18. **对手判脏自重启**：本环境必须显式 `-ExtraJvmArgs "-D<重启抑制键>=true"`；否则 +10–12 s 重启，且重启后对手 transformer 在 `Cipher.getInstance` 路径自旋导致卡死 → **"接受一次重启"分发路线不可行**。
19. **java-agent 层替换对手自有类不可靠**（能打上但挡不住结构劫持）；补丁执行面用 **native CFH**；`mode=patch` 仅用于"非对手自有类"的加载期修正。
20. **native 探针里的 `Class.forName` 用系统类加载器解析不到 MC 类** → 需经 `Minecraft.getInstance().getClass().getClassLoader()`。
21. **`EventBus.listeners.size` 启动期增长、跨会话不稳** → 不变量用 `regex` 判"规模仍大"，不用固定 equals；精确值只作标定参考。
22. **稳定轮 `invariant.tick` 是 DEBUG 级**（首轮/有 drift/error 时 INFO）→ 需要每轮汇总时 `loglevel=debug`。
23. **M-E-c 的 restore 是写操作**：`call*` 有业务副作用；基线取"首探值"（首探前被篡改则以篡改值为基线）；单次恢复不永久（对手可再劫持），累计上限后只检测。
24. **harness 的 in-world 判据**已修"时间戳不可解析不采信"（旧版会被上一会话 stale latest.log 误判 in-world）；仍建议关注 `progress.log` 的 `restart/inWorld`。
25. **受限上下文（沙箱/子代理）内 attach、跨进程、真机都不可用**（列表空/拒绝访问/启动子进程报 Win32Exception）→ 不是代码回归，换 unrestricted 终端。
26. **config 文件必须 UTF-8**；路径避免中文（ascii 写入会把中文变 `?`，native options 找不到 invariants/patchdir）。

---

## 7. 关键结论（本轮沉淀，替代历史推断）

1. **分发形态成立**：大写 `.JAR`（躲对手大小写敏感扫描）+ 内嵌 DLL 自提取 + hybrid（native 反腐蚀 + Java 功能钩子）+ env premain 早触发。
2. **补丁集最小化**：`ext2 → ext3` 收敛到 **5 类/11 方法**（结构拦截核心 + MyMixin 编辑端），实机 Entity 184,202；`ext2-scan` 分支（扫描端）为目标类可命中时的等价方案。
3. **redefineClasses 在本机 VM 会经过 CFH**（hook 内同步 `patch.reapply` 顶回），不存在"短暂回原值"窗口；watchdog 仍是对"绕过 hook 的 VM"的兜底。
4. **M-E-b/c 验证了"检测→恢复"链**：无补丁时结构劫持在 +14 s 左右被检测（`launch_plugins_class` 换实现类、`service_lookup_size 4→3`）；M-E-c 能将劫持对象写回（`restore ok=1`），但对手会再劫持 → 稳定对抗靠上游 patchdir/早注入，恢复作为兜底。
5. **通用性 = 机制通用 + 知识数据化**：同族版本升级零代码（2.8.2→2.8.3 只换 spec/patchdir）；不同机制（反射/容器重建型，如 kkkkkillgan）不在方法层，需要新原语（字段写闸门/容器巡检/包层拦截）。

---

## 8. 证据索引（`_research/04-证据/logs/`）

| 主题 | 文件 |
| --- | --- |
| 服务端 M0/M1/M2 + native 通道 | `2026-12-08-真机-native通道验证.md`、`2026-12-08-真机-M1-retransform与M2-补丁应用.md` |
| M3 服务端早注入与补丁 | `2026-12-08-真机-M3-pig2mod早注入与补丁.md` |
| 客户端产品路径/M3 早注入 | `2026-12-09-客户端-M3早注入与产品路径.md` |
| E0 classDump 归因 | `2026-12-09-客户端-E0-classDump对比与mixin归属.md` |
| E1 时序 / E6 env premain | `2026-12-09-客户端-E1-服务时序与自重启.md`、`2026-12-09-客户端-E6-env-premain.md` |
| E2'' 结构快照 / 服务通道 | `2026-12-09-客户端-E2-结构快照.md`、`2026-12-09-客户端-E2-服务通道快照.md` |
| ext2/ext3 补丁集与最小集 | `2026-12-09-客户端-E2-扩展补丁集.md` |
| C7 混合通道（M-A 闭环） | `2026-12-09-客户端-C7-混合通道.md` |
| Phase 2 env premain 早注入 | `2026-12-09-客户端-Phase2-premain早注入.md` |
| 2.8.3 通用性回归 | `2026-12-09-客户端-2.8.3-通用性回归.md` |
| M-E-b 不变量检测 | `2026-12-09-客户端-M-E-b-不变量检测.md` |
| M-E-c 自动恢复 | `2026-12-09-客户端-M-E-c-自动恢复.md` |

运行者数据（spec / 不变量文件 / runbook）在 `_research/06-工具与代码/jvmti-对抗验收/`；
客户端原始证据在 `<client-dir>\evidence\`。**历史全文**：[`handover-jvmti-native-full-2026-12-09.md`](handover-jvmti-native-full-2026-12-09.md)。

---

## 9. 下一轮路线

**主线：A1–A3 native 攻击面（双通道）** —— 不重写玩法，只给被对手拦掉的通道各修一条 native 路；
**防御线已先行**（E0–E3 + E6 字段写闸门/备份/冗余触发 + E5 客户端兜底，见 §0.1）：

| 编号 | 内容 | 验收 |
| --- | --- | --- |
| **A1 调度器** | 把 `jniops` 从"一次性 TSV"升级为**计划文件**：op 序列 + `wait/until`（等类/等实体/等条件）+ `repeat/interval` + 失败重试；用 `MethodEntry` 挂在 `ServerLevel.tick` 上在**游戏线程**执行（世界状态安全）；事件 `plan.*` | 计划"等实体出现→读注册表→写字段→读回"全程在游戏线程跑通；`jniops.op` 语义不变 |
| **A2 句柄/发现层** | 封装 `FollowReferences`/`GetObjectsWithTags`/`IterateThroughHeap` 最小集合 + 数组/集合操作（size/get/iterator/next/toArray）+ 实体枚举器（L0/L6） | 能列出世界实体句柄并按类型/存活过滤；能对静态根对象反查 |
| **A3 双通道仲裁 + L5 原语包** | `attack_*` 开关映射成 native 计划；同层 Java/native 两实现，运行期探测 Java 通道被摘/被覆盖 → 自动切 native；`/starsword scope` 报 `L2=JAVA\|NATIVE\|DEGRADED` | pig2 同装不破防时 L2/L5 native 路径真实作用于目标 |

其它候选（按需）：
1. **持续恢复策略**：M-E-c 恢复成功后按漂移频率自适应提高 max/缩短周期；或与 patchdir 叠加"阻断+兜底"。
2. **综合长跑**：`patchdir + verify + watchdog + invariants(+restore)` 全开 30 min，看开销/误报/恢复次数。
3. **M-E 条目级恢复**：集合"同对象内条目被删"用 `callinstance put/putAll` + 集合快照修复。
4. **用户人工验收项**：对手开 + 2.3.30，进世界后星辉剑打 Flashfur 验断根；观察面板文字/闪电是否恢复。

### 9.1 防御线真机验收（下一轮）

开 `-Dstar_sword.attack.playerDeepRemove=true`，对受保护玩家跑
`/starsword root <玩家>` 打五层清扫，期望 `检测到受保护玩家结构异常 → 已执行恢复动作 → 恢复验证通过`；
对手直写 `removalReason/levelCallback` 时期望 native `fieldwatch.restore`（配置见 defense-worklog §18）；
E6-A 期望 `fieldwatch.backup armed=N`；E6-B 期望 `ticktrigger.watch ok=1` + Java 侧 `NativeTickBridge` 计数增长；
E5 期望客户端本地玩家不再"立正/透明"（`LocalPlayerPresence[层=客户端存在性兜底]` 日志）。

---

## 10. 纪律与并发提醒

1. **零对手名**：`native/`、`tools/jvmti-attach/`、`agent/`、`src/main/java` 内不出现其他模组类名/方法名/文件名/关键字
   （含注释、默认值、示例）；对手相关值只出现在 ①`_research/` 运行者本地声明、②运行时参数
   （harness `-AdversaryJarRegex`/`-AdversaryLogTokens`、analyzer `-OpponentPluginKeys`/`-OtherMod*` 等，工具内默认空）。
2. **不改对手 jar**、不用 `StopThread/SuspendThread`、不用 `-agentpath`/启动参数入场（会被判脏洗掉）。
3. **工作区有另一条并发线**（受保护实体护盾 / OutgoingChannelGuard / 2.3.28 / `docs/archive/borrowed-from-stardome-editor-2026-12-06.md` 等）：
   不要回滚/覆盖；提交时只挑 JVMTI 相关文件。
4. 每个通用机制用"**新对手样本回归**"作为验收（2.8.3 已验证；后续换样本只需运行者数据）。
5. 改动后跑 §1 回归；真机/客户端运行前后确认现场恢复（mods、config、进程、hs_err）。
6. `.ps1` ASCII-only/BOM；`config` UTF-8；文档示例中性占位符。

---

## 11. 下一次会话的第一组命令

```powershell
cd <repo>
git status --short
git log --oneline -5
# 现状核对（本机基线见 §1）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selfcheck.ps1   # 548
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-invariant-selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-fieldwatch-selftest.ps1 -Build
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-ticktrigger-selftest.ps1 -Build
cmd /c tools\jvmti-attach\build.cmd                                                          # 145
powershell -NoProfile -ExecutionPolicy Bypass -File native\patch\selftest.ps1               # 1935
# 然后按 §9 接 A1–A3（先读 PROTOCOL.md §4.6/§4.9 与 native/starsword_jvmti/README.md）
```

---

## 12. 历史轮次索引（详见归档全文）

| 轮次 | 关键内容 | 归档位置（`archive/handover-jvmti-native-full-2026-12-09.md`） |
| --- | --- | --- |
| 2026-12-07 前 | 断根/清场/血量防御（另一条线） | `docs/archive/handover-2026-12-07.md`、`docs/defense-worklog.md` |
| 第一轮（12-08） | M0/M1/M2 真机 + 三件套落地 | 归档 §0–§10 |
| 第二轮（12-08 晚） | P0 早注入、M3 服务端、M4/M5、插件/窗口评估 | 归档 §8–§12 |
| 第三轮（12-09） | Phase 0 工程债、E0/E2''/E1/E6、ext2/ext3 最小集、M-A/C7 | 归档 §13–§14 |
| 第四轮（12-09 深夜） | Phase 2 env premain、2.8.3 通用性、M-E-b、M-E-c | 归档 §15–§18 |
