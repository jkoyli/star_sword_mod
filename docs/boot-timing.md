# 启动时序与“一劳永逸”

> 适用版本：**2.6.3**（基线 2.5.0） · 最后核对：2026-12-15 · 默认姿态：**coexist（不做主动清除；独立基线 attachguard=block / jvmtilock.mode=error / injectguard=deny 仍生效）**
>
> 目标：**每次启动，在对手第一行代码执行前让它不存在。**
> 这不是“附加得更快”，而是把进场时机、跨重启状态、整组打空、链尾保证四件事同时做到。

## 1. 进场层

| 层 | 入口 | 时机 | 本模组用法 |
| --- | --- | --- | --- |
| ① premain | `-javaagent` / `-agentpath` | 早于 ModLauncher/Launcher | 启动器显式参数时的最快层：`StarSwordAgent.premain`（可选 `nativeattach=` 预启动 helper）/ native `Agent_OnLoad`；不要求玩家配置 |
| ② ModLauncher 服务 | `ITransformationService`（ITS）/ `ITransformerDiscoveryService`（ITDS） | 早于 mod 发现 | **不靠启动器参数的默认最早层**：`mods/star_sword_early.jar` 提供 ITS `cn.autoforged.star_sword_early.EarlyEntryService`，写 marker、启动 policy、并起 **T-1 helper 预启动**（native attach）；`transformers()` 恒空 |
| ③ mod | Forge `@Mod` | 普通 mod 加载 | 功能层、面板、命令；`PocAgentBootstrap` 在 `FMLLoadComplete` 追加 Java 钩子，并在预启动失败时走 native→java→self→jcmd 阶梯兜底 |
| ④ Mixin | 编译期织入 | 类加载时 | 最后兜底，失败可见；EventGate 已改为运行时反射包装（见 `docs/echoes-adopted.md` §3） |

**实测加载规则（Forge 47 / ModLauncher 10，2026-12-15 真机服务端验证）**

- `ModDirTransformerDiscoverer` 只从 `mods/` 扫描提供 `ITransformationService` / `IModLocator` /
  `IDependencyLocator` 的 jar，并把该 jar 从普通 mod 发现中排除；因此**主 mod jar 不能再带 ITS 服务声明**，
  否则会被当成早期服务而不会作为 mod 加载。分发包现在是主 jar + `star_sword_early.jar`（资源内嵌，
  模组启动时自部署到 `mods/`，下次启动生效）。
- 早期服务 jar 必须与主 jar **不同 Java 包**：两个模块导出同一 package 会在 ModLauncher
  构建模块层时抛 `ResolutionException`（实测 2026-12-15 修复为 `cn.autoforged.star_sword_early`）。
- 放在 `mods/` 里的 `META-INF/services/...ITransformerDiscoveryService` **不会**被 ModLauncher 加载：
  ITDS 只从启动 classpath 服务层发现。`EarlyDiscoveryHook` 仅作为 classpath 安装的适配保留，
  默认路径靠 ITS。不要把“ITDS 在 mods 里”当作生效前提。
- `order.premain`：`-agentpath`、或 ITS/ITDS 已执行（`star_sword.earlyentry=its|itds`）均记为 `first`；
  marker 的 `order.premain=first` 写入 `logs/star_sword_early.marker`，policy/agent status 同源显示。

**3-0 自动进场顺序与可验证字段**

1. 服务层（ITS）先写 marker/`entry.selected=its`（或 ITDS 的 `itds`），随即启动 T-1 helper 预启动：
   从主 jar 解出内嵌 agent jar 与 native DLL 到 `config/star_sword/early/`，helper 进程 `Attacher`
   以 `--lib` 调 `loadAgentPath`（native 最快通道），`logs/star_sword_entry.log` 记录
   `entry.prestart=pending` → `entry.prestart=ok` 或 `entry.fallback reason=...`。
2. 预启动成功：`entry.selected=its+helper`；`PocAgentBootstrap` 读到 `entry.prestart=ok` 后跳过 native 阶梯，
   只追加 Java 钩子（`EntryMode=EARLY_PRESTART`）。
3. 预启动失败/不可用：写 `entry.fallback reason=<main-jar-not-found|agent-jar-missing|native-lib-missing|helper-exit-N|helper-timeout|...>`，
   运行期仍按 native→java→self→jcmd 阶梯兜底，成功时 `entry.selected=runtime-attach`（`self-attach`/`jcmd` 同理）。
4. 验证入口：服务端/客户端看 `logs/star_sword_early.marker`、`logs/star_sword_entry.log`、
   `/starsword agent status` 的 `entry: entry=its ... entry.selected=... entry.prestart=... [entry.fallback=...]`；
   native 侧 `logs/star_sword_jvmti.log` 应出现 `attachguard.ready.pending`（默认 block 等 Java 就绪）与
   后续 `attachguard.promoted mode=block source=ready-file ... key=present`；Java agent 侧写
   `.trust-cache.tsv`/`.attachguard-ready`，证明自己的 Java agent 在 block 预留下仍被放行并完成转正。

## 2. JVMTI 链序规则

- **链序 = env 创建顺序，最后创建的最后说话。** 每个 `Agent_OnLoad`/`Agent_OnAttach` 创建的环境
  都会按创建顺序参与 ClassFileLoadHook 回调；不是“注册一次就永远在链尾”。
- `redefineClasses` 会走 CFLH，并且 **返回值被采纳**——这是唯一“拒绝”抓手：
  在链尾的 transformer 返回标准字节，可以否决这次改写。
- 所以“在链尾”不是身份，是**位置**。每多一个后附加的 agent，我们就不在链尾了。

## 3. 对手反制（已建模）

| 反制 | 表现 | 我方应对 |
| --- | --- | --- |
| 5s 一轮摘外来服务席位 | 我方注册的 ModLauncher 服务席位 5s 内被摘 | **预期**；丢席位记 `seat.stripped`（限频），默认不重加；不把席位当生命线 |
| FreshLoader 从 jar 重载 | 已打空的类被原始字节覆盖 | premain 最先 + persist 跨重启 + 整组打空（含 `<clinit>`、loader/patrol）；neutralize 状态机区分 contested |
| AgentRescan 晚 attach | 对手后创建 env，排到我方之后 | `attachguard=block` 武装（拒绝未豁免 attach）或自证链尾；否则不显示 neutralized |
| StasisLock 清外来席位 | 服务层被清空 | 不依赖服务层；native agent 不在 `TransformerManager` 里，席位清扫碰不到 |

## 4. 我方优势

- native JVMTI agent **不是 jar 出处的 CFT**，不在 Forge/ModLauncher 的 `TransformerManager` 里，
  服务席位清扫、`TransformerInventory` 对账都碰不到它。
- 它可以在 `Agent_OnLoad` 阶段（premain）就拿到 `jvmtiEnv`，早于 Launcher。
- 代价：它只覆盖 JVM 层，不替我们做 Java 业务；且重启后必须重新进场。

## 5. 四件套（一劳永逸的完整条件）

1. **premain 最先**：`-agentpath`（native）或 `-javaagent`（Java）在 `-jar` 之前；
   `order.premain=first` 必须能在 `agent status` 里看到。注意两处同名值：marker 里的
   `order.premain` 由 `EntryActivation` 写（ITDS/ITS 已执行），`policy.state.tsv`/`agent status`
   里的由 `PolicyRuntime` 写（只认 `-agentpath`；只给 `-javaagent` 时仍是 `later`，
   但进场方式会是 `STARTUP_JAVAAGENT`）。
2. **persist 跨重启**：目标清单、基线、策略写到 `config/star_sword/*`；
   重启后先读状态再决定处置，不靠“这次进程里碰巧打空了”。
3. **整组打空**：目标 jar 的全部插件型类 + auto-selfheal 候选；方法体→默认返回；
   `<clinit>` 由 `keepclinit` 控制（默认 0=清）；`<init>` 保留；先 loader/自愈类再其余。
4. **链尾保证**：`attachguard=block` 已武装，或能自证在链尾；否则 `refuse reason=chain-order`，
   `--force` 才执行。非 premain ⇒ `unavailable reason=no-premain` + late hollow 标记。

## 6. 状态机（不要混用）

| 状态 | 含义 |
| --- | --- |
| `off` | 开关关闭，不扫描/不处置 |
| `report` | 只记录候选与计划，不写字节 |
| `neutralized` | 已按点名清单打空，且能证明补丁仍生效 |
| `contested` | 补丁被覆盖/链序不在链尾；**绝不显示 neutralized** |
| `unavailable` | 前提不满足（非 premain、无 CFLH、无 targets 等） |

## 7. 如何判断“在链尾”

可观测判据（任一即可，按可信度排序）：

1. `attachguard=block` 已武装：运行期新 `Agent_OnAttach` 会被拒绝，链尾不会被后来者插队；
2. 自证链尾：在 CFLH 里记录本次回调的 env 顺序/最后一跳，连续 N 次 reload 后补丁仍是最终字节；
3. 夹具验证：FreshLoader 连续 5 次 reload，最终字节仍为打空版（T1）；
4. 不满足时，状态必须是 `contested`/`unavailable`，不能报 `neutralized`。

## 8. 做不到的部分（写清楚）

- **对手更早**：如果对手在 `-agentpath` 之前（bootclasspath、JVM 启动包装器、更早的
  `-javaagent`）进场，我们无法“第一行之前”；
- **bootclasspath 注入**：不改平台类/启动类路径，这是硬约束；
- **重启复位**：所有处置只对本次进程生效；重启后对手恢复，必须重新走四件套；
- **文件层手段不做**：不改/不加锁/不改名对手 jar，FreshLoader 从 jar 重载是读操作，我们只接受；
- **服务层席位战是消耗战**：5s 一轮被摘属预期，不把“保住席位”当目标。

## 9. 运维入口

```powershell
# 外部监督：检查本次启动是否 premain 先手（只读，不自动改配置）
powershell -ExecutionPolicy Bypass -File tools\supervisor\check-premain.ps1 -GameDir C:\mcv\server

# 游戏内
/starsword agent status     # 看 order.premain / policy / pluginsSeen / 四态

# 编辑器
javaw -jar dist\star_sword_mod-2.6.3.JAR --game-dir C:\mcv\server
```

相关文档：[策略与开关总表](policy.md)、[JVMTI native](jvmti-native.md)、
[管理员定向处置](dispatch.md)、[机制面板](mechanic-panel.md)。

## 10. 2.6.0：准入与常驻拦截面在时序中的位置

1. **进场层**：`-agentpath` premain 最前（`-agentpath` 必须排在所有 `-javaagent` 之前）；
   `PolicyRuntime` 在 200ms 内完成首轮 `policy.loaded`。
2. **链序**：JVMTI 链按 env 创建顺序；后附加者最后说话。`attachguard=block` 或自证链尾，
   否则不显示 neutralized。
3. **四件套**：进场层、跨重启状态（`policy.state.tsv` / `mechanic.state.tsv`）、
   整组打空（V1–V11）、链尾保证。
4. **P3 第三档**：在 `FMLLoadCompleteEvent` 后开始扫描；新 jar 出现时补扫；
   只对 `mods/` 未授权 jar，E1–E7 永远优先；V1 不可逆。
5. **P4 常驻拦截面**：F2 每 5s、F1 47 槽、F3/F4 在 CFLH/事件调用点、F5/F6/F7 在各自入口；
   全部 fail-open，全部有开关与计数。

## 11. 早进场顺序与启动窗口防护（实验 2，默认开启、可关）

- **实例化序（2026-12-16 更正）**：ModLauncher 通过 JDK `ServiceLoader` 遍历 SERVICE 层实例化 provider，
  顺序由 `Configuration.modules()` 的随机迭代决定（`Set.of(...)`，每个 JVM 不同）；**不是**由
  `Automatic-Module-Name` 的哈希桶序保证。`star_sword_early.jar` 保留 AMN 仅为模块名稳定/诊断，
  不能保证先于 pig2。默认客户端同一 dist early + pig2 的 8 次运行（4 次有主包、4 次无主包）
  实测 5 次 pig2 先、3 次 guard 先；
  根因与证据见 [`pig2-default-restart-crash.md`](pig2-default-restart-crash.md)，
  早先“桶序”结论见 [`early-entry-order-prep.md`](early-entry-order-prep.md) §1.7（已标注更正）。
- **可靠先手（可选 premain；2026-12-16 晚已实现并验证）**：`star_sword_early.jar` manifest 增加
  `Premain-Class: cn.autoforged.star_sword_early.EarlyPremain`。JVM 启动参数加
  `-javaagent:<gameDir>/mods/star_sword_early.jar` 时，guard 在 ModLauncher 之前安装，不再依赖
  SERVICE 层 provider 的随机实例化序；之后 `EarlyEntryService.<clinit>` 的 `installIfEnabled` 会因
  已有 SecurityManager 记 `install.skip reason=existing-security-manager`。实测（当前 dev-dual 两包 + pig2，
  两次）：`premain-pig2-1/2` guard 在进程启动即 `install.ok`（11:36:13.906 / 11:38:39.366），早于
  marker（11:36:23.753 / 11:38:43.269）；pig2 `MyCheckB#f01` 的 exec 被拦、无重启、存活到 +126/127s、
  marker/prestart ok。当时无参数默认仍是随机顺序（8 次 5 次 pig2 先）；客户端后来已由下方 IWP 钩子解决（服务端仍建议 premain）。
- **IWP 早钩子（2026-12-16 晚；客户端无参数确定先手，仿 echoes-of-legend）**：`star_sword_early.jar` 增加
  `META-INF/services/net.minecraftforge.fml.loading.ImmediateWindowProvider` → `EarlyWindowHook`。Forge 的
  `ModDirTransformerDiscoverer.earlyInitialization` 会在实例化 ITS provider **之前**调用
  `ImmediateWindowHandler.load` 枚举 IWP；`EarlyWindowHook.<clinit>` 安装 `EarlyExecGuard` 并调用
  `EntryActivation.activateOnce("its", null)`。两次
  `build/client-run/iwp2-pig2-1/2`（SERVICE 层仅 2 个模块：pig2 + early；r300 已禁用；无 `-javaagent`/`-agentpath`）
  实测 `[star_sword:timing]` 与 `install.ok` 都出现在 `Loading ImmediateWindowProvider fmlearlywindow` 之后、
  `Trying GL version` 之前（12:35:49.860/49.854、12:38:16.281/16.271），pig2 `MyCheckB#f01` exec 被拦、
  `SELF-RESTART=False`、存活 +126/+127s、marker/helper `prestart=ok`。服务端不枚举 IWP，仍走 ITS/premain；
  IWP 只在客户端 early window 开启时生效。详情见
  [`pig2-default-restart-crash.md`](pig2-default-restart-crash.md) §13。
- **早进场前移（实验 2 后续，2026-12-16）**：`EarlyEntryService` 的 `clinit` 在装 guard 后还会调用
  `EntryActivation.activateOnce`（`src/early` / `src/main` 两份实现同步；`initialize` 仅在未进场时兜底），
  因此 marker、`star_sword.earlyentry`/`order.premain` 属性与 `EntryEarlyAttach` 的 T-1 helper 预启动都在
  **provider 实例化阶段**完成，不再依赖 `onLoad/initialize`；`activateOnce` 幂等（已进场则静默跳过，
  不重复写 marker、不重复起 helper、不打 duplicate 告警）。实测：pig2 客户端摘掉我方 ITS 席位后仍产生
  marker/`entry.selected=its`/helper `prestart=ok`（`build/client-run/clinit-pig2-1`）；r300 服务端
  `[star_sword:timing]` 早于 r300 首次 `onLoad` 输出（`build/timing-verify/runs/clinit-activation-r300`）。
- **通用防护（默认开启；无参数时只能在 provider 被实例化后安装）**：默认在 `EarlyEntryService` / `EarlyDiscoveryHook` 的静态初始化里安装
  SecurityManager 窗口（provider 实例化阶段，早于 `onLoad/initialize` 与对手 `clinit`）；
  `-Dstar_sword.earlyguard=off`（/`false`/`0`/`no`）或 `star_sword.earlyentry=off` 时不安装：
  - 只覆写 `checkExec` / `checkExit`，其余权限检查全部放行；对“调用来源 code source 位于 `mods/` 且
    非我方包（`cn.autoforged.star_sword_early.*` / `cn.autoforged.star_sword_mod_1785589476.*`）”的
    `ProcessBuilder.start` / `Runtime.exec` 与 `System.exit` / `Runtime.exit|halt` 抛 `SecurityException`；
    平台/JDK/Forge 与非 mods 来源、我方 helper 进程启动均放行。不点名任何对手类/方法。
  - 窗口时长：`-Dstar_sword.earlyguard.windowSec=<秒>`（默认 0 = 不自动卸下，整局保持；显式正数则到点自动卸下）；
    也可显式卸下。已有其它 SecurityManager 时放弃安装；安装/卸载失败只记一行，不阻断启动。
    `-Dstar_sword.earlyentry=off` 时不安装。
  - 被拦调用栈写入 `<gameDir>/logs/star_sword_early_guard.log` 并在 stderr 打一行
    `[star_sword:earlyguard] blocked=...`；安装/卸载写 `install.ok` / `disarm` 行。
- **实测边界**（2026-12-16，证据在 `build/` 不入库）：
  - 专用服（pig2mod 2.8.3 + r300 + 我方，窗口开启）：pig2 的 ITS 因 `MyLib2.checkForgeVersion()`
    版本门在 `clinit` 就失败，服务端**未执行**其重启/退出逻辑；我方 `entry.selected=its`、helper ok。
  - 客户端（pig2mod + 我方，窗口开启）：我方 provider 先实例化并装好窗口，pig2 的
    `MyCheckB.f01` 多次 `exec` 被拦（`blocked=exec`），**无自重启**；pig2 在 `clinit` 后仍摘掉我方 ITS 席位，
    早期（`guard-on-pig2-client1/2`）因此没有 marker/`entry.selected=its`/helper 预启动，运行期按
    `runtime-attach` 兜底附加；把这三项前移到 `EarlyEntryService.clinit` 后复测
    （`clinit-pig2-1`）marker/`entry.selected=its`/helper `prestart=ok` 均已产生（仍用 `runtime-attach` 作
    Java agent 通道），验证“席位被摘也保留早进场”。（两次均为 `in-world=False`，因未传 QuickPlay；
    harness `PASS(wrapper checks)=False`，核心启动/顺序/重启项 PASS。）
  - 客户端（r300 + 我方，窗口开启）：无 `blocked` 记录，`entry.selected=its`、helper 预启动 ok，无重启/崩溃。
  - 客户端（无对手、窗口开启）：存活到监控结束，无重启/崩溃。
  - **默认开启实测（不带任何 earlyguard 参数）**：专用服 r300（`build/timing-verify/runs/default-guard-r300`）
    `install.ok windowSec=forever`、Done、无 blocked、marker/helper ok；客户端 pig2
    （`build/client-run/default-guard-pig2-1`）`install.ok windowSec=forever`、pig2 `MyCheckB#f01` 的 exec 被拦、
    无自重启、存活到 +127s、marker/prestart ok（只出现 pig2 一个被拦来源）。默认窗口 0=整局保持。
  - **默认开启的边界**：判据为“mods 来源且非我方”，**不读 trust 名单**；所有非我方模组的合法 exec/exit
    也会被拦（如调用外部程序）；仅 Java `checkExec`/`checkExit`（覆盖反射路径），不拦 native exit 等其他关闭方式；
    SecurityManager 可被有权限代码替换/移除；已有其它 SecurityManager 时不安装；需要 early jar 在场
    （首启仅主 jar 时由 companion 部署，下一轮才生效）。
  - 第一次 pig2 客户端运行在 +74 s 出现一次 C2 编译器线程 `hs_err`（`EXCEPTION_ACCESS_VIOLATION`，
    编译 `MethodHandleImpl$CountingWrapper::maybeStopCounting`）；崩溃栈全是 `jvm.dll` 帧（无我方 native/pig2
    帧），hs_err 的 Events 显示此前 56.1–57.5 s 有一波他人类 redefinition（含 pig2/第三方/我方 early 类）；
    第二次 pig2、r300、基线均未复现；直接原因是宿主 JDK C2 编译器，是否被对手 retransform 波间接诱发未证实。
    详见 [`early-entry-order-prep.md`](early-entry-order-prep.md) §3 的 hs_err 分析（保留 `replay_pid9740.log`）。
