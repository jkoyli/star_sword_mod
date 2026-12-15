# 早进场顺序 · 参考准备（给后续会话）

> 用途：后续会话要“检查相关硬编码名称并修改，尝试早于对手（pig2mod / r300 一类 ITS 对手）”。
> 本文只做参考准备，**不改变任何默认口径/行为**；日期 2026-12-16；对应版本 2.6.3。
> 约束（用户明确）：**不硬编码对手的类名/方法名**；不降低默认拦截基线；不提交对手 jar/世界/日志。
> 详细实测与证据见 [`timing-adversary-verify.md`](timing-adversary-verify.md)、
> [`pig2mod-2.8.3-attempt.md`](pig2mod-2.8.3-attempt.md)（含 §8 的军备竞赛评估）。

## 1. 已验证的顺序事实（先看这个，别重复踩）

1. **ModLauncher 服务编排**（`cpw.mods.modlauncher.TransformationServicesHandler`）：
   - `discoverServices()`：`ServiceLoader.load(bootLayer, ITransformerDiscoveryService.class)`（ITDS，仅 boot 层）
     → `candidates()`（Forge `ModDirTransformerDiscoverer` 用 `Files.walk(mods,1)`，目录顺序）
     → 把候选加进 SERVICE 层 → `buildLayer(SERVICE)` → `earlyInitialization()`（ITDS）→
     `ServiceLoader.load(serviceLayer, ITransformationService.class).stream()` **逐个实例化**
     → `Collectors.toMap(ITransformationService::name, …)` 放进 HashMap；
   - `onLoad` / `initialize` 按这个 **HashMap 的 `values()`** 迭代（键 = 服务 `name()`，不是文件名/模块名）。
2. **实测**（`build/timing-verify/runs/its-order-probe2/`，不入库）：探针 jar `!zzz_probe.jar`（文件序前，模块
   `zzz.probe`）与 `aaa_probe.jar`（文件序后，模块 `aaa.probe`）同时放入 mods：
   - provider **静态初始化（实例化阶段）** = `STATIC A` → `STATIC Z`（**跟模块名，不跟文件/候选序**）；
   - `Found transformer services : [mixin,fml,probe_z,probe_a,star_sword_earlyentry]`（onLoad/initialize = HashMap 服务名序）。
3. **`!` 前缀**：自动模块名会剥掉前导非字母数字（`!`/`!!`/`!!!star_sword_early.jar` → 模块名都是
   `star.sword.early`；`!0star…` 不是合法模块名），且不改服务 `name()` → **对实例化序与 onLoad/initialize 序都无效**
   （`order-bang-adv` 实测 `!!star_sword_early.jar` 仍未改变顺序）。文件改名还会触发
   `EarlyCompanionDeployer` 重新部署固定名 jar → 下轮双 ITS；两个同包 ITS 模块会直接
   `java.lang.module.ResolutionException: … contains package …, module … exports package …`（探针实测）。
4. **ITDS**：我们的 `EarlyDiscoveryHook` 在 `mods/` 不被发现；把它追加到专用服 `win_args.txt` 的 `-p`
   （`--add-modules ALL-MODULE-PATH` 已开）也**没有触发** `earlyInitialization`
   （`itds-classpath-probe2`：无 `tag=itds`/无 marker）。要利用“早于 ITS 实例化”的 ITDS 入口，需先解决
   boot 层放置（未解决）。
5. **现状**：`EarlyEntryService`（`cn.autoforged.star_sword_early`）没有静态初始化动作；激活
   `EntryActivation.activate` 在 `initialize()`（在全部 provider 实例化之后）；`EntryEarlyAttach` 的 T-1 helper
   在 `activate` 里启动（attach 需百毫秒~秒级，**赶不上**对手在 ITS `clinit` 里的即时重启）。
6. 对手重启用例（pig2mod 2.8.3）：`MyXformService.<clinit>` → `MyCheck.check1()` → `f10()` → `f03()`
   （ProcessBuilder 起新进程 + `Runtime.halt(0)`）；它在 provider **实例化**阶段就触发，早于任何
   `onLoad/initialize`。r300 的 ITS 在 `onLoad` 才有可观测动作（目录/模块/服务名序见上）。

## 2. 下一会话要检查/可能要改的硬编码名称清单

> 目标：若要尝试“模块名排前 + provider clinit 内做通用防护”，先确认这些固定名各自影响什么。
> **优先方案设想：保留 jar 文件名 `star_sword_early.jar`（不动自豁免/部署器），只通过 manifest 的
> `Automatic-Module-Name` 改模块名** —— 需要先用探针确认实例化序是否看模块名（见 §3 实验 1）。

| 固定项 | 位置 | 作用 / 改名时的影响 |
| --- | --- | --- |
| `star_sword_early.jar`（jar 文件名 / 内嵌资源名） | `build.gradle:395`（`archiveFileName`）、`:427`（主 jar 内嵌重命名）、`:578-598`（`devDualJar`）；`EarlyCompanionDeployer.java:28`（`RESOURCE="/early/star_sword_early.jar"`）、`:30`（`TARGET_NAME`）；`SelfExempt.java:45`（`SELF_EARLY_JAR`）；docs/tools 56/9 处引用 | 部署器每轮按固定名写 `mods/star_sword_early.jar`；`SelfExempt.isSelfJar` 按“主 jar 同目录 + 固定名”判定 W2/E1；`build.gradle` 的打包/内嵌/双 jar 开发包；`tools/EntryLayerTest.java`（10 处）、`SeatGuardTest.java`、`P4TransformTest.java`、`Batch4WiringTest.java`、`tools/check-premain.ps1`、`tools/watchdog/StarSwordWatchdog.ps1`、`policyeditor/Diagnostics.java`、`EditorSelfTest.java`、`StarSwordMod.java:22` 注释 |
| 服务 `name()` = `star_sword_earlyentry` | `src/early/.../EarlyEntryService.java:27`，`src/main/.../entry/EarlyEntryService.java:27`（两份同名类；以 early 包为准） | 决定 **onLoad/initialize 的 HashMap 顺序**；不是实例化序。改它会影响 `Found transformer services` 列表与日志/测试/文档引用 |
| 包前缀 `cn.autoforged.star_sword_early.` | `SelfExempt.java:43`（`SELF_PACKAGE_EARLY`）、`EarlyEntryService` 等 | E3 自身类判定；也是模块层 split package 的判据（不能与别的 jar 共享） |
| 自动模块名（当前由文件名派生 `star.sword.early`） | `build.gradle` earlyJar manifest 目前只有 `Implementation-Title/Version`，**没有 `Automatic-Module-Name`** | 若要控制模块名：加 `Automatic-Module-Name`（不改文件名）；或改 jar 文件名（牵动上一行全部固定名） |
| 服务注册文件 | `src/early/resources/META-INF/services/…`（`ITransformationService` → `EarlyEntryService`，`ITransformerDiscoveryService` → `EarlyDiscoveryHook`） | 加/去服务文件会改变是否被 ITS/ITDS 发现 |
| 自豁免的 SHA 兜底 | `SelfExempt.isSelfJar` 末尾 `SELF_SHA.contains(sha)`（`SelfExempt.java`） | 实测 `order-bang-adv` 里 `!!star_sword_early.jar` 仍 `admission.allow … reason=W2`（按 SHA），但路径式 `SELF_EARLY_JAR` 检查会失效；别把“W2 没坏”当成“改名无损” |
| 主 jar 名 / 部署 | `EarlyCompanionDeployer` 写固定名；`EntryEarlyAttach.findMainJar` 找 `star_sword_mod-*` | 主 jar 改动不在本主题内；但改名 early 后主 jar 会再生成固定名副本（本轮实测） |
| 版本/发布 | `gradle.properties` 2.6.3；`dist/` 未动；不打 tag | 本批及后续实验都不得改 `dist/` 历史包、版本号、tag |

> 注意：`SelfExempt.isSelfJar` 的判定在 2.6.3 还包含 SHA 兜底（实测 `!!star_sword_early.jar` 仍 W2），
> 但 `EarlyCompanionDeployer` 固定名、`build.gradle` 打包、测试/文档都直接用到 `star_sword_early.jar`；
> 改名前先跑全量离线测试（见 §4）。

## 3. 建议的下一步实验（后续会话按此做）

**实验 1（关键，先做）——实例化序到底看什么**：
- 目的：确认 provider 实例化序 = 模块名序（而不是文件名/候选序/哈希偶然）。
- 做法：复用/重建探针（`build/timing-verify/fixtures/itsorder/`，本机已有源码与编译产物，不入库）：
  - 两个 jar 都**显式写 `Automatic-Module-Name`**，让“文件名序”和“模块名序”相反；
    例如 jar1=`aaa_probe.jar` + AMN `zzz.mod`，jar2=`!zzz_probe.jar` + AMN `aaa.mod`；
    各自 provider 的 `static {}` 打印标记（`[probe] STATIC …`）。
  - 放到专用服 mods/，跑 `tools/timing-server.ps1`，看 stdout 的 `STATIC` 顺序 + `debug.log` 的
    `Found transformer services`；重复 2–3 次（排除偶然）；再加第三个模块观察是否改变顺序/容量。
- 预期/判读：若 `STATIC` 顺序跟 AMN（`aaa.mod` 先）→ 实例化序由模块名决定；此时给我们的
  `star_sword_early.jar` 加 `Automatic-Module-Name: astar.sword.early`（示例，需合法且排在前）即可
  在不改文件名的情况下抢到对手 `pig2mod`/`Forever.Night.Sword.r300` 之前实例化。若跟文件名/别的规则，
  结论不同，不要直接改名。

**实验 2（若实验 1 成立）——把“通用防护”放进 provider 的 `clinit`**：
- 目标：实例化序抢先后，在 `EarlyEntryService` 的静态初始化内（`initialize` 之前、对手 `clinit` 之前）
  装一个**通用**防护，不点名任何对手类/方法：
  - 候选实现：**SecurityManager 窗口**（JDK 17 可用、已 deprecated）：`System.setSecurityManager` 一个
    仅覆写 `checkExec`/`checkExit` 的管理器，其余 `checkPermission` 全放行；在 ITS 实例化/启动窗口内
    对“调用来源属于 `mods/` 且非我方/平台”的进程启动与 JVM 退出/halt 抛 `SecurityException`
    （反射 `ProcessBuilder.start`/`System.exit`/`Runtime.halt` 最终都会走 `checkExec`/`checkExit`）；
    窗口结束后移除（在 `initialize`/首个 mod 构造/固定时间点；由后续会话设计并测试）。
  - 纯 Java 在 `clinit` 里拿不到 Instrumentation，不能用 Transformer；T-1 helper/attach 太慢（见 §1.5）；
    SecurityManager 是当前想到的唯一“零启动参数 + 通用”的即时防护，需评估对 Forge/其他模组的影响并做回归。
  - 需要允许“我方自身”的 helper 启进程（按 self 类/包判定，不点名对手），并记录被拦的调用栈，便于验收。
- 必须配套的回归：`EntryLayerTest`、`SeatGuardTest`、`P4TransformTest`、`Batch4WiringTest`、`SelfExempt` 相关
  离线测试、jar `--self-test`、native selfcheck；以及真实客户端（pig2mod + 我方、r300 + 我方）场景下：
  无“+8s/+29s 重启”、无异常退出、我方 helper 仍能工作、`-Dstar_sword.log=true` 不被丢。

**实验 3（ITDS，若仍想走更早的纯 Java 层）**：先确认 ModLauncher boot 层如何纳入我们的 jar
（当前 `-p` 追加未触发；可能需要放进 bootstraplauncher 的 MC-BOOTSTRAP 层/启动 classpath 的正确位置，
或通过 Forge 的 ITDS 通道）。在能触发 `earlyInitialization` 之前不要基于它设计；触发后同样只能做
通用防护（不能写 `Pig2.hukkatsu` 这类对手指纹）。

**实验 4（启动参数路线，备选）**：`-agentpath`/`-javaagent` premain 装通用防火墙（见
`pig2mod-2.8.3-attempt.md` §8）；用户已明确 **Native/JVMTI 需要启动参数**，因此该路线要用户先确认
发布形态；pig2 的 `f07` 会检测外部 agent，但防火墙先装好后其 `f03` 进程启动与 `f95/f97` 退出都会被拦。

## 4. 改动/验收注意事项

- **不改默认口径**：`attachguard=block`、`jvmtilock=error`、`injectguard=deny` 基线不变；`exitblock=log`、
  `tier=1` 等不因本主题改动；任何 SecurityManager/防护若会影响默认行为，需用户确认后作为显式选项。
- **不硬编码对手**：不使用对手类名/方法名/属性名（如 `Pig2.hukkatsu`、`MyCheckB.f03`、`kakiku.*`）作为
  匹配条件；防护按“调用来源（mods/ 非平台非我方）+ 行为（exec/exit/halt）”判定。上一轮用对手类名写
  `methodcancel` spec 的 PoC 只作能力证据，**不符合该约束，不作为正路**。
- **不破坏自身**：保留 `star_sword_early.jar` 文件名；若改 AMN/模块名，确认 `SelfExempt`、
  `EarlyCompanionDeployer`、`build.gradle`（内嵌/`devDualJar`/earlyJar manifest）、测试、文档同步；
  避免双 ITS/split package（探针已实测 `ResolutionException`）。
- **证据/留证**：每步启动单独留 `build/timing-verify/runs/<scene>/`、客户端用 `tools/mc-client-verify.ps1`
  （`-OutDir` 用绝对路径）；测试后恢复 mods/配置/`win_args.txt`；对手 jar/世界/日志不入库。
- **已知边界**：ServiceLoader 的内部顺序在不同 JDK/模块集合下可能变化（实验 1 要重复）；SecurityManager
  在 JDK 17 已 deprecated（若启动参数带 `-Djava.security.manager=disallow` 则不可用）；我们的 provider `clinit`
  里做任何事都必须 try/catch、纯 JDK，不能阻断启动；pig2 的 `killOtherXformFromMainThread()` 可能在
  我们之后移除我们的 ITS 席位——因此若要在 `initialize` 前完成动作，必须放在 `clinit`。

## 5. 参考入口

- 进层次序与既有结论：[`docs/boot-timing.md`](boot-timing.md)
- r300 分段验证与顺序修正（§3.1）：[`docs/timing-adversary-verify.md`](timing-adversary-verify.md)
- pig2mod 2.8.3 实测（自重启/压制 ITS/`!` PoC/军备竞赛 §8）：[`docs/pig2mod-2.8.3-attempt.md`](pig2mod-2.8.3-attempt.md)
- 既有拆解：`_research/07-其他模组拆解分析/pig2mod/`（2.8.2）、`_research/07-其他模组拆解分析/forever-night-sword/`（r285）
- 本机探针夹具（不入库）：`build/timing-verify/fixtures/itsorder/`（源码/class/probe jar），
  `build/timing-verify/runs/{its-order-probe2,itds-classpath-probe2,order-bang-adv}/`
