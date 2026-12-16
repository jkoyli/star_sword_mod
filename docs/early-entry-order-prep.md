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
5. **现状（2026-12-16 起）**：`EarlyEntryService` 的**静态初始化**会先装 `EarlyExecGuard`（默认开启，`-Dstar_sword.earlyguard=off` 可关），再调用 `EntryActivation.activateOnce`，在 provider **实例化阶段**就写
   marker/属性并启动 `EntryEarlyAttach` 的 T-1 helper 预启动；`initialize()` 只在尚未进场时兜底
   （`activateOnce` 幂等，不重复写、不重复起 helper、不打 duplicate 告警）。`src/early` 与 `src/main` 两份
   同名实现同步。历史：此前激活只在 `initialize()`（全部 provider 实例化之后），会被对手在
   `onLoad/initialize` 前摘席位而丢失。T-1 helper 的 attach 本身仍需百毫秒~秒级（**赶不上**对手在
   ITS `clinit` 里的即时重启）；即时阻断靠同层 clinit 的 SecurityManager 窗口。
6. 对手重启用例（pig2mod 2.8.3）：`MyXformService.<clinit>` → `MyCheck.check1()` → `f10()` → `f03()`
   （ProcessBuilder 起新进程 + `Runtime.halt(0)`）；它在 provider **实例化**阶段就触发，早于任何
   `onLoad/initialize`。r300 的 ITS 在 `onLoad` 才有可观测动作（目录/模块/服务名序见上）。
7. **（2026-12-16 当时结论；同日默认复现已更正，见本节末尾）实例化序 = 模块名 HashMap 桶序，不是字典序**：
   - 源码链（JDK 17）：`Module.defineModules` 用 `HashMap<String,Module> nameToModule`（容量按本层模块数
     `numModules/0.75+1` 再 tableSizeFor）→ `ModuleLayer.getServicesCatalog()` 迭代 `nameToModule.values()`
     注册 `ServicesCatalog`（每个服务一个 CopyOnWriteArrayList）→ `ServiceLoader.load(serviceLayer, …)`
     按该列表顺序实例化 provider。故顺序 = 模块名 spread-hash 的**桶号升序**（同桶按插入序）。
   - 实验 1 实测（`build/timing-verify/runs/`，不入库）：`aaa_probe.jar`(AMN `zzz.mod`) + `!zzz_probe.jar`
     (AMN `aaa.mod`)：`STATIC` 顺序 = `Z(aaa.mod)` → `A(zzz.mod)`，与文件名序相反；重复 2 次一致
     （`amn-order-run1/2`，run3 另加 `mmm.mod` 得 `aaa.mod → zzz.mod → mmm.mod`，即桶序 2→3→7，
     排除字典序 `aaa, mmm, zzz`）。
   - 选名实测（`amn2-E-P`、`amn2-E-R`、`amn2-E-P-R`）：模块名 `star.sword.early.a`（spread&31=0，容量
     4/8/16/32 均为桶 0）与 `pig2mod`（桶 4@cap8）、`Forever.Night.Sword.r300`（桶 6@cap8）同场时，
     `STATIC E` 均先于 P、R 出现（含 2 模块 cap4 场景，E 与 pig2mod 同为桶 0 时按插入序 E 在前）。
   - 注意：容量随 SERVICE 层模块数（即带 ITS 服务的 mods jar 数）变化，对手可增删模块改变容量/同桶插入序，
     属军备竞赛；完整防护仍需实验 2 的 clinit 内通用动作。

   > **更正（2026-12-16 默认客户端）**：上述“实例化序 = 模块名 HashMap 桶序”不再成立为
   > **保证**。真实客户端的默认形态（dist early + pig2）8 次运行中 5 次 `pig2xform` 先、
   > 3 次 `star_sword_earlyentry` 先；失败 run 的父 debug 显示两 jar 都被发现，但
   > `EarlyEntryService.<clinit>` 未执行。JDK 17 的 `Configuration.modules()` 是 `Set.of(...)`
   > （每 JVM 随机迭代），`ServiceLoader` 的 provider 遍历顺序随之变化；早先探针的 2 次一致
   > 不能证明稳定顺序。完整记录见 [`pig2-default-restart-crash.md`](pig2-default-restart-crash.md)。
   > 前文 §1.1–§1.6 的“`onLoad/initialize` 按 `serviceLookup` HashMap 序”仍只是实例化后的服务表顺序，
   > 不能用来推断 provider 的 `clinit` 谁先。

## 2. 下一会话要检查/可能要改的硬编码名称清单

> 目标：若要尝试“模块名排前 + provider clinit 内做通用防护”，先确认这些固定名各自影响什么。
> **优先方案设想：保留 jar 文件名 `star_sword_early.jar`（不动自豁免/部署器），只通过 manifest 的
> `Automatic-Module-Name` 改模块名** —— 需要先用探针确认实例化序是否看模块名（见 §3 实验 1）。

| 固定项 | 位置 | 作用 / 改名时的影响 |
| --- | --- | --- |
| `star_sword_early.jar`（jar 文件名 / 内嵌资源名） | `build.gradle:395`（`archiveFileName`）、`:433`（主 jar 内嵌重命名）、`:584-604`（`devDualJar`）；`EarlyCompanionDeployer.java:28`（`RESOURCE="/early/star_sword_early.jar"`）、`:30`（`TARGET_NAME`）；`SelfExempt.java:45`（`SELF_EARLY_JAR`）；另有 `tools/supervisor/check-premain.ps1`、`tools/watchdog/StarSwordWatchdog.ps1`、`policyeditor/Diagnostics.java`、`EditorSelfTest.java`、`StarSwordMod.java:22` 注释等引用（多为 marker 路径而非 jar 名） | 部署器每轮按固定名写 `mods/star_sword_early.jar`；`SelfExempt.isSelfJar` 按“主 jar 同目录 + 固定名”判定 W2/E1；`build.gradle` 的打包/内嵌/双 jar 开发包。硬编码 `star_sword_early.jar` 的 `.java` 测试仅 `EarlyCompanionDeployer`/`SelfExempt` 与 `SeatGuardTest`（`star_sword_earlyentry`）；`EntryLayerTest` 引用 marker 名与 `EarlyEntryService` 类名，`P4TransformTest` 引用主 jar 内 `entry.EarlyEntryService`，`Batch4WiringTest` 无 early 引用 |
| 服务 `name()` = `star_sword_earlyentry` | `src/early/.../EarlyEntryService.java:27`，`src/main/.../entry/EarlyEntryService.java:27`（两份同名类；以 early 包为准） | 决定 **onLoad/initialize 的 HashMap 顺序**；不是实例化序。改它会影响 `Found transformer services` 列表与日志/测试/文档引用 |
| 包前缀 `cn.autoforged.star_sword_early.` | `SelfExempt.java:43`（`SELF_PACKAGE_EARLY`）、`EarlyEntryService` 等 | E3 自身类判定；也是模块层 split package 的判据（不能与别的 jar 共享） |
| 自动模块名 | `build.gradle` earlyJar manifest：**已加** `Automatic-Module-Name: star.sword.early.a`（原先由文件名派生 `star.sword.early`） | **不控制** provider 实例化序（见 §1.7 更正）；保留仅为稳定模块名/诊断；不改 jar 文件名，`SelfExempt`/部署器不受影响。实测 `java --module-path … --list-modules` 显示 `star.sword.early.a`，真实专用服运行无 `ResolutionException`（`amn-real-early-r300`） |
| 服务注册文件 | `early-resources/META-INF/services/…`（**不是** `src/early/resources`）（`ITransformationService` → `EarlyEntryService`，`ITransformerDiscoveryService` → `EarlyDiscoveryHook`） | 加/去服务文件会改变是否被 ITS/ITDS 发现 |
| 自豁免的 SHA 兜底 | `SelfExempt.isSelfJar` 末尾 `SELF_SHA.contains(sha)`（`SelfExempt.java`） | 实测 `order-bang-adv` 里 `!!star_sword_early.jar` 仍 `admission.allow … reason=W2`（按 SHA），但路径式 `SELF_EARLY_JAR` 检查会失效；别把“W2 没坏”当成“改名无损” |
| 主 jar 名 / 部署 | `EarlyCompanionDeployer` 写固定名；`EntryEarlyAttach.findMainJar` 找 `star_sword_mod-*` | 主 jar 改动不在本主题内；但改名 early 后主 jar 会再生成固定名副本（本轮实测） |
| 版本/发布 | `gradle.properties` 2.6.3；`dist/` 未动；不打 tag | 本批及后续实验都不得改 `dist/` 历史包、版本号、tag |

> 注意：`SelfExempt.isSelfJar` 的判定在 2.6.3 还包含 SHA 兜底（实测 `!!star_sword_early.jar` 仍 W2），
> 但 `EarlyCompanionDeployer` 固定名、`build.gradle` 打包、测试/文档都直接用到 `star_sword_early.jar`；
> 改名前先跑全量离线测试（见 §4）。

## 3. 建议的下一步实验（后续会话按此做）

> **进度（2026-12-16 本次会话）**：实验 1 当时结论“实例化序看模块名 HashMap 桶序”已被同日默认客户端
> 复现更正为**顺序随机、AMN 不保证**（见 §1.7 更正）；`build.gradle` 的 earlyJar manifest 仍保留
> `Automatic-Module-Name: star.sword.early.a` 仅作模块名稳定/诊断，文件名不变。实验 2 已实现：
> `EarlyExecGuard`（SecurityManager 窗口）在
> `EarlyEntryService`/`EarlyDiscoveryHook` 静态初始化安装与卸下；**默认开启**（用户 2026-12-16 后续要求），
> `-Dstar_sword.earlyguard=off` 可关；窗口 `-Dstar_sword.earlyguard.windowSec`（**默认 0=不自动卸下/整局保持**），被拦截调用栈写
> `logs/star_sword_early_guard.log`；详见 [`boot-timing.md`](boot-timing.md) §11。验证：新
> `EarlyExecGuardTest` 30/30；`EntryLayerTest` 106（新增 clinit 写 marker 断言）、`SeatGuardTest` 48、
> `P4TransformTest` 107、`Batch4WiringTest` 27、`SelfGuardTest` 101、主 jar `--self-test` 210/210 全 PASS；
> 专用服与客户端回归见 §3 实验 2 结果。`dist/`、版本号、tag 均未动。
> 后续（同一日）：marker/属性/T-1 helper 预启动已前移到 `EarlyEntryService` 的 `clinit`（`activateOnce` 幂等，
> `initialize` 兜底），`src/early` 与 `src/main` 同名实现同步；实测 pig2 客户端即使摘掉 ITS 席位，
> marker/`entry.selected=its`/helper `prestart=ok` 仍产生（`build/client-run/clinit-pig2-1`），
> 服务端 r300 场景 `[star_sword:timing]` 早于 r300 首次 `onLoad` 输出（`build/timing-verify/runs/clinit-activation-r300`）。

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

**实验结果（2026-12-16，已落地；默认开启、`off` 可关）**：

- 新增 `src/early/java/cn/autoforged/star_sword_early/EarlyExecGuard.java`（纯 JDK，不 import MC/Forge）：
  默认（`-Dstar_sword.earlyguard` 未设）或显式 on 时，在 provider `clinit` 安装；`off`/`false`/`0`/`no` 或 `star_sword.earlyentry=off` 时不安装
  SecurityManager 窗口（只覆写 `checkExec`/`checkExit`，其余 `checkPermission` 放行）。判据按调用帧的
  code source 是否位于 `mods/` 且非我方包（不点名对手类/方法），阻断其 `exec` 与 `exit/halt`；
  我方包与平台/JDK/Forge 放行；被拦调用栈写入 `logs/star_sword_early_guard.log`。
- 窗口结束：`-Dstar_sword.earlyguard.windowSec=<秒>`（默认 0=整局保持；显式正数才到点自动卸下），到点自动
  `System.setSecurityManager(null)`；`checkExec/checkExit` 内也判到期；已有其它 SecurityManager 时放弃安装。
- 离线：`tools/EarlyExecGuardTest.java` 30/30（默认开启/off 关闭、开关解析、我方 exec/exit 放行、模拟 mods 来源
  被拦、日志含调用栈、幂等、卸下、自动到期、off/earlyentry=off 不安装）；`EntryLayerTest` 106
  （新增 provider clinit 写 marker 断言）、`SeatGuardTest` 48、
  `P4TransformTest` 107、`Batch4WiringTest` 27、`SelfGuardTest` 101 均 PASS
  （仓库内无 `SelfExemptSelfTest` 类，`SelfExempt` 相关离线覆盖由 `SelfGuardTest`/`P4TransformTest` 承担）。
- 专用服（`build/timing-verify/runs/guard-on-*`，不入库）：窗口开启时 r300 场景到达 Done、`entry.selected=its`、
  helper prestart ok、无被拦调用；pig2mod 场景 pig2 的 ITS 因 `MyLib2.checkForgeVersion()` 版本门在 clinit
  即失败（服务端不进入其重启/退出逻辑），我方正常。
- 客户端（`build/client-run/guard-on-*`，不入库；`-Dstar_sword.earlyguard=on`）：
  - pig2mod + 我方（2 次）：我方 provider 先实例化装好窗口；pig2 的 `MyCheckB.f01` 两次 `exec` 被拦
    （`blocked=exec`），**无自重启**，进程存活到监控结束；第一次运行 +74s 出现一次 C2 编译器线程 `hs_err`
    （见下方边界），第二次无崩溃。
  - r300 + 我方：无 `blocked` 记录，`entry.selected=its`、helper 预启动 ok、无重启/崩溃。
  - 无对手、窗口开启：存活到监控结束，无重启/崩溃。
- **默认开启后的实机验证（2026-12-16）**：不带 `-Dstar_sword.earlyguard` 的默认启动——专用服 r300
  （`build/timing-verify/runs/default-guard-r300`）`install.ok windowSec=forever`、Done、无被拦调用、
  marker/helper ok；客户端 pig2（`build/client-run/default-guard-pig2-1`）`install.ok windowSec=forever`、
  pig2 `MyCheckB#f01` 的 exec 被拦、无自重启、存活到 +127s，marker/prestart ok（本轮只出现 pig2 一个被拦来源）。
  边界：判据是“mods 来源且非我方”，**不读 trust 名单**，所以“未知”=所有非我方模组；窗口默认整局保持，
  其他模组合法的 exec/exit（如调用外部程序）也会被拦；只拦 Java `checkExec`/`checkExit`（含反射路径），
  native exit/`ProcessHandle` 等其他关闭方式不在内；SecurityManager 可被有权限代码替换/移除；已有其它
  SecurityManager 时不安装；需要 `star_sword_early.jar` 在场（首启仅主 jar 时先部署 companion，下一轮才生效）。
- **席位被摘场景（已修复）**：pig2 在 clinit 后摘掉我方 ITS 席位时，原先的 `initialize` 不执行，导致 marker/
  `entry.selected=its`/helper 预启动缺失；现已把这三项前移到 `EarlyEntryService.clinit`（`activateOnce` 幂等，
  `initialize` 仅兜底）。同一 pig2 客户端场景复测（`build/client-run/clinit-pig2-1`）：marker
  `entry=its`/`entry.selected=its`、`entry.prestart=ok`（helper 启动+attach 完成）、guard `install.ok`、
  pig2 `MyCheckB#f01` 多次 exec 被拦、无自重启、进程存活到监控结束；agent 仍记录 `RUNTIME_ATTACH`（说明
  ITS 席位确实被摘，早进场靠 clinit + helper 保留）。`in-world=False`（本次未传 QuickPlay），
  harness 的 `PASS(wrapper checks)` 为 False；核心启动/顺序/重启项为 PASS。
- **hs_err 分析（首次 pig2 客户端，+74s）**：`build/client-run/guard-on-pig2-client1/hs_err_pid9740.log`
  （另有 `replay_pid9740.log`）：`EXCEPTION_ACCESS_VIOLATION`，`Problematic frame: V [jvm.dll+0x34c2d9]`，
  线程 `C2 CompilerThread0`，编译任务是纯 JDK 的 `java.lang.invoke.MethodHandleImpl$CountingWrapper::maybeStopCounting`
  （25 bytes）；崩溃栈全部是 jvm.dll 帧，无 `starsword_jvmti.dll`/pig2 帧。hs_err 的 Events 显示
  56.1–57.5s 有一波 redefined class（pig2 的 `MyCheckB`/`MyXformer2`/`MyLib2`、`ChangYuanFaZhe…`、我们的
  early 类、`kakiku.MyAgent/MyLib3` 等；随后加载 `MyNative…dll`），与 C2 崩溃（74.5s）相隔约 17s。
  结论：直接崩溃点是**宿主 JDK 的 C2 编译器（jvm.dll）**，不是我们的 native 库；是否由对手的大规模
  retransform/自附加 agent 波间接诱发尚未证实；第二次 pig2、r300、基线均未复现。保留 replay 文件供后续
  用 `-XX:ReplayCompiles` 复现/提 JDK bug 用，不计入通过项。

**实验 3（ITDS，若仍想走更早的纯 Java 层）**：先确认 ModLauncher boot 层如何纳入我们的 jar
（当前 `-p` 追加未触发；可能需要放进 bootstraplauncher 的 MC-BOOTSTRAP 层/启动 classpath 的正确位置，
或通过 Forge 的 ITDS 通道）。在能触发 `earlyInitialization` 之前不要基于它设计；触发后同样只能做
通用防护（不能写 `Pig2.hukkatsu` 这类对手指纹）。

**实验 4（启动参数路线；2026-12-16 晚已实现为可选）**：`star_sword_early.jar` 加 `Premain-Class`，
`-javaagent:<gameDir>/mods/star_sword_early.jar` 在 ModLauncher 前安装 EarlyExecGuard；实测
`premain-pig2-1/2` 两次 guard 均在进程启动安装、pig2 的 exec 被拦、无重启、marker/prestart ok
（见 `docs/pig2-default-restart-crash.md` §11）。当时无参数默认仍受 provider 随机顺序影响（8 次 5 次 pig2 先）；
客户端后来已由实验 5 的无参数 IWP 路径解决；服务端仍建议使用启动参数。

**实验 5（IWP 早钩子；2026-12-16 晚已实现并真机验证，参考 echoes-of-legend）**：不是 ITS 排序，而是
`ImmediateWindowProvider`。Forge 的 `ModDirTransformerDiscoverer.earlyInitialization` 在实例化任何 ITS provider
之前调用 `ImmediateWindowHandler.load`，用 `ServiceLoader.load(serviceLayer, ImmediateWindowProvider.class)`
枚举 IWP；provider 被实例化时 `<clinit>` 就能在 ITS 之前执行。`star_sword_early.jar` 新增
`EarlyWindowHook`（`name()="star_sword_early"`，永不被选中）+ 服务文件
`META-INF/services/net.minecraftforge.fml.loading.ImmediateWindowProvider`；其 clinit 安装 EarlyExecGuard 并调用
`EntryActivation.activateOnce("its", null)`。两次 `build/client-run/iwp2-pig2-1/2`（SERVICE 层仅 pig2+early
2 个模块、r300 已禁用、无 javaagent）均在 `Trying GL version` 前出现 guard `install.ok` 与
`[star_sword:timing]`，pig2 exec 被拦、无重启、marker/prestart ok。客户端默认路径由此获得确定先手；服务端不枚举 IWP，
仍走 ITS/premain。详见 `docs/pig2-default-restart-crash.md` §13。当前源 `<clinit>` 文本中的
“最早执行点”以本条（IWP）为准。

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
