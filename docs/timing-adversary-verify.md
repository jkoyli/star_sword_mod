# 批次 5：分段时机验证（对抗目标 `!Forever_Night_Sword-r300.jar`）

> 适用版本：**2.6.3**（2026-12-16 批次 5）。默认口径未改：`attachguard=block`、`jvmtilock.mode=error`、
> `injectguard=deny` 为独立基线；`exitblock=log`、`pluginguard.tier=1`、`threadguard=off`。
> 本任务只做验证与留证；仅两处代码改动：① `EntryActivation` 增加一行只读计时诊断输出；
> ② 修复验证中暴露的 native 崩溃（`ss_guardhooks.c` 的 TLS 用法，见 §6）。
> 对手 jar 不进入仓库、不进入发行包；证据目录在 `build/timing-verify/`、`build/client-run/timing-*`（均不入库）。

**一句话结论**：在真实 Forge 服务端/客户端里，**对手 r300 的 ITS 先于我方 ITS 执行**——真实原因是
ModLauncher 把 ITS 提供者收进以服务 `name()` 为键的 `HashMap`（`TransformationServicesHandler.discoverServices`
→ `Collectors.toMap(ITransformationService::name, …)`），`onLoad/initialize` 按 `HashMap.values()` 迭代，
实测顺序 `[mixin, fml, yongye_watch, star_sword_earlyentry]`；**与 jar 文件名/`!` 前缀无关**（§3.1 的
`!!star_sword_early.jar` 对照实验已证伪“目录名序”解释）。它的 `ILaunchPluginService` 在类加载期先改写原版
`Entity/LivingEntity/Player/ServerPlayer/SynchedEntityData`，我方 Java agent 在 FMLLoadComplete 之后才
`retransform` 同一批类，因此“最早改写同一目标类”这一项**我方落后**（落后的是阶段，不是几毫秒）。
我方预启动 native helper 仍按“服务层最早”在对手 ITS 之后约 15 ms 启动、约 4.1 s 完成；默认拦截基线
在服务端保持武装并通过我方自身引导（promoted），但**对手在 Forge 47.4.29 mods jar 环境下根本不发起
运行期 attach**（其 `ownJarPath()` 取到 `union:` URL），所以“attachguard 拦住对手自附加 agent”这一条
对 r300 本身**未取到**；真实客户端里同场的 OmniMobs agent 自附加被默认 `attachguard=block` 在
ready-pending 窗口内拒绝（`attachguard.pending.blocked`），可作为默认拦截生效的实测证据。
另发现并修复了我方 native agent 的确定性崩溃（`starsword_jvmti.dll` 在 `ss_inject_denied` 入口做
模块静态 TLS 访问，0xC0000005；对手同场时复现 2/2，修复后 3/3 不崩），详见 §6。

---

## 1. 对手静态拆解（r300，含与既有 r285 拆解的差异）

既有拆解：`_research/07-其他模组拆解分析/forever-night-sword/`（`README.md`、`01-机制拆解.md`、
`02-防御结论.md`、`03-启动抢跑时序.txt`、`_research/04-证据/dumps/forever-night-sword/`），**对应 r285**。

| 项 | r285（既有拆解） | r300（本次实测） |
| --- | --- | --- |
| 文件名 / 大小 | `Forever_Night_Sword-r285.jar` / 1,086,338 B | `!Forever_Night_Sword-r300.jar` / **1,210,695 B** |
| SHA-256 | `efc62c253fe86230…` | **`e21d72c21abfcbb77294fb18af30d4fd26c9167ebe354f3f8005f804fddc53c4`** |
| mods.toml | `version="1.0.0-r285"` | `version="1.0.0-r300"`（其余 loader/modId/依赖不变） |
| 文件数 | 304 | **329**（新增 25 个，无删除；57 个文件内容变化） |
| MANIFEST | `Agent-Class/Premain-Class=…watch.YongyeAgent`、`Can-Retransform/Redefine-Classes`、`MixinConfigs` 两条 | 同 r285，`MixinConfigs` 增加 `mc1_20_1_1_0.ghost.mixins.json` |
| `META-INF/services`（4 条） | ITS=`YongyeWatchService`；ILPS=`YongyeShieldService`；ITDS=`YongyeDiscoveryHook`；IModLocator=`YongyeSelfLocator` | **完全一致**（包名仍 `cn.blockforge.generated.mc120110.watch`） |
| Mixin 配置 | swing（12 条）+ dlights（3 条，Sodium） | 同上 + **ghost（3 条）**：`CyreneNoDieEntityMixin`/`LookupMixin`/`CallbackMixin`（`defaultRequire=0`） |
| 新增类 | — | `ChunkGlitchFx`、`CyreneUnbanSelf`、`DeathBreakHooks`、`FieldLedgerHooks`、`RosterMirror`、`RosterSyncPacket`、`client.FeetHaloRenderer/SwordTooltipPicture/TooltipBorderFx`、`ghost.GhostKeeper` + 3 个 ghost mixin、**`watch.YongyeDeathBreak`** |
| 变化的关键 watch 类 | — | `YongyeShieldService`（+20 KB，新增 DeathBreak 门）、`YongyeWatchService`（+5 KB）、`YongyeStasisLock`、`WatchSettings`、`BytecodeWatch`、`ShieldFire` |

r300 的进场通道（与 r285 同构，本次静态复核）：

1. **`ITransformerDiscoveryService`**（`YongyeDiscoveryHook`）：`earlyInitialization()` 调
   `CoreCoexistence.enable(null)` + `YongyeGuard.arm(null)`。Forge 的 `ModDirTransformerDiscoverer`
   会把提供 ITS/IModLocator 的 jar 从普通 mod 发现中剔除，所以 **ITDS 在 `mods/` 里不会被 ModLauncher 发现**
   （与既有结论一致），该通道在 mods jar 场景不生效。
2. **`ITransformationService`**（`YongyeWatchService`）：从 `mods/` 被发现，**服务层最早档之一**。
   `onLoad()` 调 `CoreCoexistence.enable(env)` + `YongyeGuard.arm(this)`；`initialize()` 再 enable、读
   `config/yongye_watch.cfg`，`System.out.println("[永夜哨兵] 字节码哨兵已上岗…")`；`transformers()` 返回
   `WatchTransformer`（盯 10 个自家要害类）与 `LightTransformer`（`BlockLightSectionStorage`）。
3. **`ILaunchPluginService`**（`YongyeShieldService`）：`initializeLaunch()` 打印
   `[永夜护盾] 永爱同款拦截工位已上线…`、武装 `YongyeGuard`、`sweepOnStartup`、`YongyeStasisLock.arm()`；
   `processClass()` 在**类加载期**对每个类跑 `inspect()`：默认开启的档位为
   `anti_intercept_core / core_coexist / aegis_shell / anti_intercept_bus / reverse_call_detection /
   transformer_register`（由运行时输出逐字确认），其它 `intercept_*`、`anti_injection`、`all_try`、
   `field_restore` 等默认关；`aegis_shell=on` 时对原版
   `Entity / LivingEntity / Player / ServerPlayer` 的 `hurt/die/kill` 与 `SynchedEntityData.set`
   注入 HEAD 门（`YongyeAegis.apply`），r300 新增 `YongyeDeathBreak` 对死亡/掉线/处理器方法插门。
   `javaAgentEnabled()` 只取决于 `shield=on`（默认 on），因此 `ModEvents.onServerStarting` 会尝试
   `YongyeAgentAttach.tryAttachOnce()`（`VirtualMachine.attach(self).loadAgent(ownJar)`）。
   **实测**：`ownJarPath()` 用 `YongyeAgent.class.getProtectionDomain().getCodeSource().getLocation()`，
   在 mods jar 下得到 `union:/…/mods/_Forever_Night_Sword-r300.jar%23102!/`，不是 `file:`，返回 null；
   于是它打印 `[agent挂载] … 挂不上：本模组不在独立 jar 里（开发环境）`，**从未真正发起 attach**。
4. **`IModLocator`**（`YongyeSelfLocator`）：`CoreCoexistence` 先把它自己从 Forge 的剔名/模块层里救出，
   再把自己的 jar 作为候选交回 Forge。实测输出 `[永夜自救定位器] 把自己 jar 交给 Forge 模组名单 …`。
5. **Mixin**（swing/dlights/ghost）：类加载时由 Mixin 应用，客户端为主；`defaultRequire=0` 注入失败静默。
6. **`-javaagent`/`Agent-Class`**：只在运行期自附加（上条）才有意义；本次服务端/客户端都**没有**
   以 `-javaagent` 启动对手，也没有成功自附加。

我方（2.6.3）的进场通道与最早执行点（静态 + 本次实测确认）：

| 层 | 入口 | 本次实测最早时间（服务端 s1c，相对启动） |
| --- | --- | --- |
| ① premain | 仅在显式 `-agentpath`/`-javaagent` 启动参数时；本次未用 | 不适用 |
| ② ITS（`mods/star_sword_early.jar`） | `EarlyEntryService.clinit` → `EntryActivation.activateOnce`（2026-12-16 起；此前在 `initialize`）写 marker、`order.premain=first`、起 T-1 helper | **启动后 3.32 s**（历史测量；`star_sword:timing` / marker；后续 `clinit-activation-r300` 复测仍约 3.4 s 且早于 r300 首次 `onLoad`） |
| ②b T-1 helper | 子进程 `Attacher --lib` 调 `loadAgentPath` 装 native | spawn +0.09 s；`entry.prestart=ok` +4.03 s |
| ③ native agent | `Agent_OnLoad/Attach`：attachguard/jvmtilock/injectguard/admission/deathtrap/seatguard | native `agent.start` 启动后 3.97 s（helper 内） |
| ④ mod | `StarSwordMod.<init>` | 启动后 15.2 s（mod-construct-start） |
| ④b Java agent | `PocAgentBootstrap`（FMLLoadComplete）→ helper tier3 → `Instrumentation.retransformClasses` | attachguard 审计 +15.3 s；`retransform` 完成 +16.0 s |
| ⑤ Mixin | 编译期织入，类加载时应用；`MixinProbe` 自检 | 启动后 15.7 s 自检通过 |

**预期先手/待测假设（分段 0 结论；H1 的“目录名序”归因已被 2026-12-16 追加实验证伪，见 §3.1）**：
- H1：`mods/` 里两个带 ITS 的 jar（`!Forever…` 与 `star_sword_early.jar`）都会被
  `ModDirTransformerDiscoverer` 发现（目录顺序只决定候选/提供者发现顺序）；**真正决定
  `onLoad/initialize` 先后的是 ModLauncher `serviceLookup` 的 HashMap 迭代顺序（键 = ITS `name()`）**。
  实测 `[mixin, fml, yongye_watch, star_sword_earlyentry]` ⇒ 对手 ITS 先 onLoad/initialize；
  把我方 jar 改名为 `!!star_sword_early.jar`（文件系统序在 `!Forever…` 之前）后顺序**不变**。
  → **实测成立**（§3.1、§4、§5、§7）。
- H2：对手 ILPS 在 vanilla 类加载期先改写 `LivingEntity` 等；我方 Java agent 在 `FMLLoadComplete` 后
  `retransform` 同一批类，因此**同一目标类上我方后手**，且我方 `retransform` 输入应带对手增量。→ **实测成立**（§5.3）。
- H3：默认 `attachguard=block` 会拒绝外来自附加 agent、放行我方引导；但对手 r300 在 mods jar 下不发起
  attach，故对 r300 本身取不到阻断记录。→ **部分成立**（§5.4、§7：客户端 OmniMobs agent 被拦）。
- H4：`methodcancel` 的 `deathtrap-accel.spec` 指向 r285 的 `ModNetwork.sendKnellTheater`，对 r300 为
  stale；应看到 `methodcancel.spec.stale`，且不得把 stale 当成抢跑失败。→ **实测成立**（§5.4、`§7`）。

---

## 2. 测量方法与边界

- **服务端测试实例**：`build/timing-verify/server/`（真实 Forge 专用服：从 `C:\mcv\server` 复制的
  `libraries` + `eula.txt`/`server.properties`；`C:\mcv` 原实例未改动）。Forge **47.4.29**，MC 1.20.1，
  JDK 17.0.11；launchTarget `forgeserver`，`nogui`；JVM 参数：
  `-Xms1G -Xmx2G -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8`
  （需要 ModLog 行时追加 `-Dstar_sword.log=true`；未使用双 jar 之外的任何 `-Dstar_sword.*`）。
  `mods/` 内容按场景摆放，配置目录 `config/star_sword` 与 `config/yongye_*` 按场景清理/保留；测试实例
  的 mods 在每轮后按 `mods.txt` 记录、最终恢复为原始空状态（原始模组清单与哈希见各 `build/timing-verify/runs/*/mods.txt`）。
- **启动器**：`tools/timing-server.ps1`（新增，仅测量）：用 `cmd /c` 合并 stdout/stderr 并经
  `RedirectStandardOutput` 逐行加时间戳写 `timeline.txt`；按 `Done (…s)!` 判定到达 Done，Settle 后
  `taskkill /T /F` 停服；收集 `logs/`、`config/star_sword/`、`config/yongye*`、`crash-reports/`、`hs_err*`。
  **读时间戳的边界**：wrapper 在输出突发时按行读取有 0.2–0.5 s 积压，绝对读时间不等于写出时间；
  **同一 stdout 文件里的行顺序才是权威顺序**。我方每个时间点另有 `at=`（ISO-8601，100 ns）与
  `nano=`（`System.nanoTime()`）自记，对手只有 `System.out` 行（无自记时间）。
- **计时诊断行**（唯一新增的测量输出；2026-12-16 起由 `EarlyEntryService.clinit` 调用
  `EntryActivation.activateOnce` 时更早打印，`activate` 本身的打印逻辑未变）：`EntryActivation.activate` 写完 marker 后打印
  `[star_sword:timing] at=<Instant> nano=<nanoTime> event=entry.activate tag=its order.premain=first pid=<pid>`，
  让“我方 ITS 激活”与对手 `System.out` 行出现在**同一 stdout 流**里做顺序对比；不改变任何行为/默认值。
- **客户端实例**：HMCL 1.20.1-Forge（Forge 47.4.23，HMCL 3.16.3，真实 `launch.bat` 命令行），
  用 `tools/mc-client-verify.ps1 -Scenario adversary -AdversaryJarRegex 'Forever_Night_Sword'` 两次；
  `mods/` 由 harness 备份（`C:\mcv\mods-archive\mc-client-verify-<ts>`）并恢复；测试时启用的模组见 §7。
- **对手 jar**：`build/timing-verify/adversary/Forever_Night_Sword-r300.jar`（从附件复制的只读副本，
  sha256 校验一致）；解包/反编译产物在 `build/timing-verify/r300-unpacked/`、`r300-decompiled/`
  （CFR 0.152）；r285 对比用既有 `_research/04-证据/dumps/forever-night-sword/Forever_Night_Sword-r285.jar`。
- **构建产物**：主 jar`build/dev-dual/star_sword_mod-2.6.3.jar`；修复前内嵌 DLL
  `fcbdbb96fbba…`（build-batch4，491,877 B），修复后内嵌 DLL **`69964dad977c2b82fccec8e0cfe189be798824066fef6cef93c7467df6776130`**
  （`native/starsword_jvmti/build-timing/starsword_jvmti.dll`，491,799 B）。
  `build/dev-dual/star_sword_early.jar`（含计时诊断）= `3610ccf33d8b71937e6c35939a65dcaa5771b86d39fa89571d2db918c5e564bf`，
  17,773 B。修复前主 jar `f12b546dd9ad…`，修复后主 jar `3ee6b0b2d22c…`。`dist/` 与版本号未动。

时间统一写作**本地 CST（UTC+8）**；我方日志里的 `at=` 为 UTC（+8 h 即表内时间）。

---

## 3. 分段 0 — 静态进场清单

见 §1 的两张表与 H1–H4。补充静态事实：

- Forge `ModDirTransformerDiscoverer.scan()` 用 `Files.walk(modsDir, 1)` 后逐个 `visitFile`，对
  `*.jar` 检查是否含 4 个服务文件之一（ITS/IModLocator/IDependencyLocator/ImmediateWindowProvider）；
  `found` 是 `ArrayList`（保持 walk 顺序）。本机 `dir /b /on` 顺序：
  `!Forever_Night_Sword-r300.jar` → `star_sword_early.jar` → `star_sword_mod-2.6.3.JAR`。
- 我方 ITS 只写 marker、`order.premain=first`、启动 T-1 helper；`transformers()` 恒空。
- 对手 ITS `onLoad/initialize` 先于 `ILaunchPluginService.initializeLaunch` 与 mod 发现；其
  `YongyeShieldService.processClass` 会在类加载时改写原版类；它对我方 jar/类**无点名代码**
  （在 r300 反编译中检索 `star_sword|autoforged` 无命中），其默认档位只做自我防护 + 原版门。
- 对手默认配置（`config/yongye_watch.cfg` 由它自己写出）实测关键行：`mode=watch`、`shield=on`、
  `aegis_shell=on`、`core_coexist=on`、`anti_intercept_core=on`、`transformer_register=on`、
  其余 `intercept_*`/`anti_injection`/`asm_autoblock`/`entity_list_guard`/`all_try` 等为 `off`。
- `deathtrap-accel.spec`（客户端 `config/star_sword/deathtrap-accel.spec`）仍为 r285 版本：
  `class=cn.blockforge.generated.mc120110.ModNetwork method=sendKnellTheater`
  `sha256=59ee5c0a03139f5d230143287eef36321c2ce86275e8b98ded3e3975c2f51ba6`；
  实测 **r285** 的 `ModNetwork.class` sha256 正是 `59ee5c0a…`，**r300** 的为
  `b22c8a7743baa59ddea6bdccdeb4ce83d8dd4fe61666a675460d3b658a511d64`（不符，确认 spec stale）。

---

### 3.1 服务顺序的真实决定因素（`!` 对照实验，2026-12-16 追加）

**结论：jar 文件名（含 `!` 前缀）不影响 ITS 的 `onLoad/initialize` 先后。**

- ModLauncher 10.0.9 `TransformationServicesHandler.discoverServices` 用
  `ServiceLoader.load(serviceLayer, ITransformationService.class)` 取提供者，再
  `Collectors.toMap(ITransformationService::name, TransformationServiceDecorator::new)` 放进
  **HashMap**；`loadTransformationServices`（onLoad）与 `initialiseTransformationServices`（initialize）
  都按 `serviceLookup.values()`（HashMap 迭代序）执行。
- 实机 `debug.log`（`build/timing-verify/runs/order-bang-adv/evidence/debug.log`，run5 相同）：
  `Found transformer services : [mixin,fml,yongye_watch,star_sword_earlyentry]`。用 Java HashMap 对这四个
  `name()` 复算，迭代序完全一致（与插入顺序无关）。若 r300 与 pig2mod 同时在且都能实例化，同法复算为
  `[mixin, pig2xform, fml, yongye_watch, star_sword_earlyentry]`（pig2 的 ITS 名字在 r300 之前；
  该组合未单独实跑，属静态推演）。
- 对照实验 `order-bang-adv`（专用服，mods = `!!star_sword_early.jar` + `!Forever_Night_Sword-r300.jar`
  + 主 jar）：`dir /b /on` 与 `Directory.GetFiles` 都是 `!!star_sword_early.jar` 在前；
  自动模块名 `!!star_sword_early.jar` → `star.sword.early`、`!Forever…` → `Forever.Night.Sword.r300`；
  但 `debug.log` 服务顺序仍是 `[mixin,fml,yongye_watch,star_sword_earlyentry]`，同一 stdout 流里
  对手 ITS 输出（`[永夜护身]` 约 39.5、`[永夜哨兵]` 40.185）仍在我方
  `[star_sword:timing] at=17:41:39.735` 之前；`entry.selected=its+helper` 正常。
- 附带副作用（该实验也观察到）：主 jar 在 mod 构造时仍按固定名重新部署了 `star_sword_early.jar`
  （`entry.companion.deploy action=installed`），若不改部署逻辑就把 early jar 改名，下一次启动会出现
  两个同包 ITS provider（模块层 split package / 同名服务冲突风险），因此“改名”不是可随手用的方案。
- 推论：想靠改 jar 名/加 `!` 抢在别人前面**无效**；ITS 顺序由 `name()` 的哈希桶决定（改名服务 `name()`
  同样脆弱，且 `mixin`/`fml` 恒在最前）；真正更早的层是 premain（`-agentpath`/`-javaagent`），
  但那要改启动参数/发布形态，且对 pig2mod 会被其 `f07` 检测并在重启时丢掉（见
  `docs/pig2mod-2.8.3-attempt.md`）。

## 4. 分段 1 — 服务端纯我方时机基线

命令（每段一条；`ops.ps1` 仅做 mods/配置清理并在 `build/` 下）：

```powershell
# (a) 仅主 jar 首次启动（默认，无 -Dstar_sword.*）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\timing-server.ps1 `
  -ServerDir build\timing-verify\server -OutDir build\timing-verify\runs\s1a-main-first
# (a') 同上，加 -Dstar_sword.log=true 以取 ModLog 的 entry.selected/reason 行
# (b) 第二次启动（mods/ 已有 companion）：仅删 logs/，保留 config/star_sword
# (c) build/dev-dual 双 jar 首次启动：清 config/star_sword，mods=主 jar + early jar
```

| 场景 | ITS activate（本地） | prestart spawn → ok | native `agent.start` | mod-construct-start | Java agent 审计 → promoted | entry.selected | Done |
| --- | --- | --- | --- | --- | --- | --- | --- |
| 1a 仅主 jar 首启（无 -D） | 无（无 marker） | —（无 helper） | 20:… 见 1a' | 00:33:07.150 | 00:33:20.462 → 00:33:20.642 | 无 ITS：运行期 `RUNTIME_ATTACH`（agent log） | 00:33:32.179 |
| 1a' 仅主 jar 首启（`-Dstar_sword.log=true`） | 无 | —（无 ITS，native 由运行期阶梯附加） | 00:34:43.54x（运行期 helper 内） | 00:34:31.335 | 00:34:43.541 → 00:34:43.657 | `entry.selected=none entry.prestart=none`（00:34:37.046）→ `entry.selected=runtime-attach detail=native helper`（00:34:42.382）；companion `action=installed`（00:34:31.335） | 00:34:54.957 |
| 1b 第二次启动（companion 已部署） | **00:35:30.006** | 00:35:30.106 → 00:35:34.088（tookMs=4007） | 00:35:30.966 | 00:35:40.541 | 00:35:43.360 → 00:35:43.504 | `its+helper`（runtime 侧 00:35:41.369 读到 `prestart=ok`） | 00:35:54.996 |
| 1c 双 jar 首启 | **00:36:30.299**（marker；诊断行 at=30.306） | 00:36:30.400 → 00:36:34.410（tookMs=4031） | 00:36:30.966 | 00:36:42.196 | 00:36:45.298 → 00:36:45.472 | `its+helper`（00:36:43.204 读到 `prestart=ok`） | 00:36:57.062 |

结论（均有日志，非推断）：
- **PASS**：“只放主 jar 首启走运行期 attach（`entry.selected=runtime-attach` / `RUNTIME_ATTACH`）并在
  mods/ 自部署 `star_sword_early.jar`（`entry.companion.deploy action=installed`）”；第二次启动/双 jar
  首启走 ITS + helper（marker `entry=its order.premain=first`、`entry.selected=its+helper`、
  `entry.prestart=ok`）。
- **PASS**：“默认最快服务进程、依次向后保底”：1b/1c 中 ITS 激活（+3.3 s）→ native 已在（+4.0 s 完成）→
  mod 构造（+14–15 s）→ Java agent 附加并 retransform（+15–16 s）→ Done。ITS 不可用时的回退见 §8。
- 1c 的 `entry.prestart.spawned`/`ok` 与 `attachguard.ready.pending`（`window=open`, waitMs=30000）、
  `attachguard.pending.bootstrap.allow`（我方临时 agent jar，`waitedMs=14313`）、
  `attachguard.promoted mode=block`（`tookMs=14484`）均在证据里；我方自身 agent 未被默认 block 拦。
- 未取到：1a 首次启动在**无 ITS**时没有 `entry.fallback reason=…`（该行只在“ITS 已跑但 prestart 失败”
  时写，见 §8 的 s4c/s4d）；1a 的“fallback”语义由 `entry.selected=runtime-attach` +
  `entry.companion.deploy … 本次启动=fallback/runtime-attach` + `agent.entrymode=RUNTIME_ATTACH` 三条互证。

---

## 5. 分段 2 — 服务端对抗（对手同场）

mods = `!Forever_Night_Sword-r300.jar` + `star_sword_early.jar` + `star_sword_mod-2.6.3.JAR`
（3 个 jar 的顺序见 §3；配置在首轮前清空 `config/star_sword` 与 `config/yongye_*`，第二轮保留）。

### 5.1 运行结果（旧 DLL `fcbdbb96`：run1 通过，run2/run3 崩溃）

| 轮次 | DLL | 结果 | 说明 |
| --- | --- | --- | --- |
| `s2-adv-run1` | fcbdbb96 | **DONE**（00:37:57.669） | 首轮；对手 ITS 输出在前，我方 ITS `at=00:37:32.204`；我方 retransform 输入已含对手增量（见 §5.3） |
| `s2-adv-run2` | fcbdbb96 | **FAIL（JVM 崩溃）** | 00:39:26 WER：`java.exe` 0xC0000005，故障模块 `starsword_jvmti.dll` 偏移 `0x15983`；无 crash report/hs_err；详见 §6 |
| `s2-adv-run3` | fcbdbb96 | **FAIL（JVM 崩溃）** | 00:40:44 WER：同模块同偏移；`/T /F` 后仍留下 run2 的 tier-3 Attacher helper 进程（孤儿）占住日志文件，导致 run3 的 `star_sword_jvmti.log` 证据被 run2 文件污染（已记录边界，见 §6） |

### 5.2 修复后（DLL `69964dad`）：run4/run5/run6 连续 3 次 DONE

| 轮次 | 结果 | 我方 ITS activate（本地） | 我方 prestart ok | mod-construct-start | agent 审计 → promoted | LivingEntity retransform | Done |
| --- | --- | --- | --- | --- | --- | --- | --- |
| `s2-adv-run4-fixdll` | DONE | 00:51:50.236 | 00:51:54.422（tookMs=4126） | 00:52:01.431 | 00:52:04.636 → 00:52:04.864 | 输入 136,817 B → 136,722 B | 00:52:16.346 |
| `s2-adv-run5-fixdll` | DONE | 00:52:54.131（marker 54.119；entry log 54.149） | 00:52:58.266（tookMs=4077） | 00:53:05.933 | 00:53:09.231 → 00:53:09.476 | 00:53:09.994（输入 136,817 → 136,722） | 00:53:21.139 |
| `s2-adv-run6-fixdll` | DONE | 00:53:56.581 | 00:54:00.805（tookMs=4151） | 00:54:08.146 | 00:54:11.527 → 00:54:11.639 | 输入 136,817 → 136,722 | 00:54:23.589 |

### 5.3 同一目标类上谁先改写（字节证据）

我方 Java agent 的 `retransform` 输入/输出字节数（`build/timing-verify/runs/*/evidence/starsword-agent.log`）：

| 类 | 纯我方 s1b 输入 | 对手同场 run1/run4/run5/run6 输入 | 增量 | 我方注入（两边相同） |
| --- | --- | --- | --- | --- |
| `net.minecraft.server.level.ServerPlayer` | 86,644 | **87,029** | +385 | 1 处（输出 +98） |
| `net.minecraft.network.syncher.SynchedEntityData` | 16,698 | **16,896** | +198 | 1 处 |
| `net.minecraft.world.entity.player.Player` | 88,989 | **89,454** | +465 | 1 处 |
| `net.minecraft.world.entity.LivingEntity` | 135,431 | **136,817** | **+1,386** | **9 处**（输出 136,722） |
| `net.minecraft.world.entity.Entity` | 140,414 | **141,560** | +1,146 | 4 处 |
| `net.minecraft.network.Connection` | 23,210 | 23,210 | 0 | 1 处 |

判读：
- 我方 agent 的日志显示这些类在附加时**已经加载**（`retransformed already-loaded …`），且它拿到的
  输入字节比纯我方基线多出 198–1,386 B —— 这正是对手 `ILaunchPluginService` 在类加载期写入的改动
  （对手默认只开 `aegis_shell`/`transformer_register` 等自我防护档，`intercept_all_return` 等关闭，
  增量集中在这 5 个原版目标类上，与 `YongyeAegis` 的目标表一致）。→ **对手先改写**；我方
  `retransform` 后手执行，且把我们自己的 1/1/1/9/4 处注入叠加上去（注入计数与纯我方一致）。
- **PASS**：我方 `setHealth/getHealth` 所在的方法注入确实被应用并获得执行机会的**字节级前提**：
  `LivingEntity` 9 处、`Player`/`ServerPlayer`/`SynchedEntityData` 各 1 处注入被写入，
  `MixinProbe` 在对手同场时自检 `25/25 handler 全部在目标类里（LivingEntity 14/14，Player 2/2，
  ServerPlayer 1/1，Entity 3/3，SynchedEntityData 2/2，PersistentEntitySectionManager 3/3）`
  （run1 时间线 00:37:44.600）。
- **未验证**：注入的**运行期行为**（实际调用 `getHealth/setHealth` 的返回/副作用）本次未做游戏内探针；
  最终类字节里对手 HEAD 门与我方注入是否逐指令共存，也未做反编译级复核。建议的取证方式见 §9。

### 5.4 默认基线（对手同场）

| 项 | 实测证据（服务端 run5） | 判定 |
| --- | --- | --- |
| `policy` 默认 | `policy.loaded mode=coexist attachguard=block …`；`policy.baseline id=attachguard effective=block`、`jvmtilock.mode=error`、`injectguard=deny` | PASS |
| `attachguard=block` 是否拦住对手自附加 agent | **未取到**：对手 r300 在 mods jar 下 `ownJarPath()=null`，只打印 `[agent挂载] … 挂不上：本模组不在独立 jar 里（开发环境）`，没有发起 `VirtualMachine.loadAgent`。native 侧因此没有对手的 `attachguard.audit/blocked` 记录 | 未取到（对手场景） |
| 默认 block 是否真的拒绝外来自附加 | 客户端同场 OmniMobs 的 agent 自附加（`%TEMP%\omnimobs_agent*.jar`）在 ready-pending 窗口被拒：`attachguard.pending.blocked … reason=ready-pending waitedMs=17625 waitMs=30000 action=deny rc=-1`（两次运行各一次，§7） | PASS（外来自附加，非对手） |
| 我方自身 agent 是否被信任放行 | `attachguard.audit call=1 trusted=0 trust=none path=…/star_sword_agent*.jar` → `attachguard.pending.bootstrap.allow … waitedMs=13765 waitMs=30000 action=allowBootstrap` → `attachguard.promoted mode=block source=ready-file … trustEntries=1 window=pending->block tookMs=14000`；`attachguard.status`：`mode=block armed=1 trust=1 ready=applied state=running peak=block …` | PASS |
| `jvmtilock.mode=error` / `injectguard=deny` | `guards-native.status`：`jvmtilock: mode=error native=installed slots=47 calls=5216300 recorded=0 denied=0`、`injectguard: mode=deny native=installed points=12 injectApis=10 hooks=12/12 report=0 deny=0 unknown=0 exempt=3046 outofscope=0`；安装成功但服务端运行中**没有可拒绝的注入调用**（deny=0，如实记录，不是“通过”） | 基线武装 PASS；对手注入未被拦截（不适用/未触发） |
| EventGate | `eventgate.hook kind=reflection-asmeventhandler-handler eventClasses=92 wrapped=132 listeners=167`；`eventgate.stats` 持续写（run5：seen=17535 skipped=0 exempt=1035 registration=4 unknown=16496） | PASS |
| AdmissionHold | `admission.hold.load active=0 classes=0 keepclinit=0`（tier=1 默认不持有；与对手无关） | PASS（默认语义） |
| deathtrap | `deathtrap.native.start class=net.minecraft.client.Minecraft method=setScreen thread=…`；随后按运行环境正常走 Java fallback | PASS |
| `methodcancel` spec stale | 服务端无 spec → `methodcancel.disabled reason=noSpec`；客户端有 r285 spec → 见 §5.5/§7：`methodcancel.spec.stale class=…ModNetwork method=sendKnellTheater expected=59ee5c0a… actual=none reason=no-class-bytes action=skip`（expected 为 r285；r300 实际类 sha 为 b22c8a77…）。**不把该告警算作抢跑失败** | PASS（告警按预期触发） |

### 5.5 抢跑判定（服务端）

- **最早进场**：同一 stdout 流顺序（run5）：对手 `[永夜护身]…`（行 5，ITS.onLoad → arm）→ 对手
  `[永夜共存] 排查报告已写`（行 6）→ … → 对手 `[永夜哨兵] 字节码哨兵已上岗`（行 43，ITS.initialize 收尾）
  → **我方 `[star_sword:timing] … tag=its`（行 44，at=00:52:54.131）**。即**对手 ITS 先执行，且其
  initialize 收尾才轮到我方 ITS.initialize**。用我方自记时间做锚：我方 activate=00:52:54.131；对手
  ITS.initialize 收尾行的 wrapper 读时间 00:52:54.503、我方行读时间 00:52:54.519（该突发段 wrapper 读
  延迟约 0.39 s，按同一延迟折算对手收尾约 00:52:54.11 ⇒ 约早 20 ms）；对手**最早**输出（onLoad 武装
  值守）读时间 00:52:53.865，折算写出约 00:52:53.48，即**早于我方 ITS 约 0.65 s**（读延迟不确定性
  约 ±0.3 s，故只能给区间）。对手没有自记毫秒时钟，其真实毫秒无法直接测到，上述为有界估计。
- **同一目标类谁先改写**：对手（类加载期，ILPS）先；我方 Java agent 后（FMLLoadComplete 之后，
  run5 在 00:53:09.994 才 retransform `LivingEntity`；比对手 ITS 晚约 16 s，比对手的类加载期改写
  晚一个“类加载→mod 构造→FMLLoadComplete”的阶段）。**我方在“最早改写同一目标类”上不是抢跑方。**
- **落后在哪个阶段**：不在 helper/attach（预启动在对手 ITS 之后 15 ms 就起了，4.1 s 内完成），
  而在**服务层 ITS 的初始化顺序**（ModLauncher `serviceLookup` 的 HashMap 迭代序；本次
  `yongye_watch` 恰在 `star_sword_earlyentry` 之前；改 jar 名/加 `!` 无效，见 §3.1）以及**Java agent 的挂载时机**
  （`PocAgentBootstrap` 在 FMLLoadComplete 才运行；native helper 只装 native，不改类字节）。
  也就是说：这是**架构上的后手**（Java 方法注入在 mod 阶段），不是“启动参数缺失/helper 未拉起/
  ready-pending 超时”导致的偶然后手——启动参数方面本次没有用 `-javaagent/-agentpath`，但那是
  设计内的“不要求玩家配置”路径。
- **默认拦截是否阻断对手**：对手对同一目标类的改写走 `ILaunchPluginService`（加载期字节码变换），
  不是 `attachguard`（运行期附加）或 `injectguard`（注入 API）的覆盖面；服务端 `injectguard.deny=0`、
  无对手 attach 记录。因此**默认拦截没有、也不应当被宣称“阻断”对手的加载期改写**；对手自附加
  agent 在 mods jar 场景不发起，故该项未取到。注：对手 r300 存活期间其 5 s 巡逻线程会检查外部
  服务席位；本次输出显示它把 `star_sword_earlyentry` 视为“外来服务席位 1 个（Core 共存模式开=不清）”，
  未摘除我方席位（`seat.stripped` 未出现）。

---

## 6. 崩溃专项（FAIL → 根因 → 最小修复 → 回归）

**触发**：分段 2 旧 DLL 的第 2、3 次启动（`s2-adv-run2/3`）。
**现象**：进程在 `Done` 之前消失，退出码 `-1073741819`（0xC0000005）；无 `crash-reports`、无
`hs_err_pid*.log`、无 Java 异常/日志尾部堆栈；`latest.log` 最后一行是
`[StarSword] [agent] nativecmd.submit …`，我方 Java agent 刚进入 `retransform` 序列
（输出止于 `retransformed already-loaded net.minecraft.network.Connection`）。

**证据**：
- Windows 事件日志 `Application Error`（两次一致）：
  `Faulting application name: java.exe, version 17.0.11.0`；
  `Faulting module name: starsword_jvmti.dll, version 0.0.0.0, time stamp 0x6b21646c`；
  `Exception code: 0xc0000005`；`Fault offset: 0x0000000000015983`；
  模块路径 `…\config\star_sword\early\native\fcbdbb96fbba\starsword_jvmti.dll`。
  两次的 `Faulting process id` 分别为 `0x2A20`（run2，pid 10784）与 `0x2EC8`（run3，pid 11976）。
  WER 报告：`C:\ProgramData\Microsoft\Windows\WER\ReportArchive\AppCrash_java.exe_…`（含相同 signature）。
- 崩溃时间：run2 00:39:26（`Application Error`），进程结束 00:39:32.147；run3 00:40:44，结束 00:40:49.374。
- 我方可观测尾迹：`star_sword_jvmti.log` 最后是 `attachguard.promoted … tookMs=13187`（00:39:25.595）
  与 `policy.loaded`（00:39:25.644），之后无输出；`starsword-agent.log` 最后是 Connection retransform。
- **偏移映射**（对 `native/starsword_jvmti/build-batch4/starsword_jvmti.dll` 用 objdump）：
  ImageBase `0x2962a0000`，RVA `0x15983` 落在 `ss_inject_denied+0x33`，指令为
  `mov (%rax,%rsi,8),%r8`（`rax = gs:[0x58]` 即 TEB `ThreadLocalStoragePointer`）——
  **模块静态 TLS（`__thread`）访问**。`ss_inject_denied` 在入口读 `s_tls_depth`，其上一行
  `ss_atomic_inc64(&s_inj_calls)` 已执行；再往下是 `s_tls_self_thread`。同一文件里
  `ss_guard_java_home()` 也用 `static __thread`。触发崩溃的是 GetEnv/注入 API 的 F5 hook 在某条
  线程上被调用，而该线程没有本 DLL 的静态 TLS 槽（该 DLL 是通过 JVMTI `loadAgentPath`/LoadLibrary
  在运行期装入的；源码里 `ss_fieldwatch.c` 早已注明“MinGW DLL 的 TLS 属性不可靠”，`ss_guardhooks.c`
  却仍在用）。

**根因**：`ss_guardhooks.c` 的递归保护/自我线程标记/`java.home` 缓存使用了 `__thread` 静态 TLS；
在运行期 attach 的 DLL 中，这对“DLL 加载前已存在/由 JVM 内部创建的线程”不可靠，命中即访问违例
（0xC0000005），进程直接消失。对手同场会改变线程/JIT/类加载时序并触发该 hook 路径；我方单独运行
（`ctl-ouronly-persist`，同样保留配置、`-Dstar_sword.log=true`）未崩，对手单独运行
（`ctl-advonly`）未崩，说明**缺陷在我方 native 代码**，对手只是触发条件之一（不是对手的字节码/agent
直接导致）。

**对照实验**（均为真实服务端、同一实例）：

| 对照组 | 内容 | 结果 |
| --- | --- | --- |
| A `ctl-ouronly-persist` | 只我方（主+early，保留上一轮配置，`-Dstar_sword.log=true`） | DONE（00:41:38.465），无崩溃 |
| B `ctl-advonly` | 只对手（`!Forever_Night_Sword-r300.jar`，无我方任何 jar） | DONE（00:42:35.036），无崩溃 |
| C 旧 DLL + 对手 | run1（新配置）DONE；run2/run3（保留配置）**崩溃 2/2** | FAIL ×2 |
| D 新 DLL + 对手 | run4/run5/run6（保留配置）**DONE 3/3** | PASS |

**最小修复**（`native/starsword_jvmti/src/ss_guardhooks.c`，不改默认档位/行为）：
- 删除 `SS_TLS`/`__thread` 变量，改用 Windows TLS API（`TlsAlloc` 懒分配 + `TlsGetValue/TlsSetValue`）
  保存 `s_tls_depth` 与 `s_tls_self_thread`（语义不变：逐线程递归保护与 E4 自身线程豁免）；
- `ss_guard_java_home()` 改为进程级一次性初始化（`InterlockedCompareExchange` 状态 0→1→2，
  计算后 `InterlockedExchange` 到 2），不再逐线程缓存；
- 其它行为、默认值、日志字段均未改。新 DLL：`build-timing/starsword_jvmti.dll`
  （491,799 B，sha256 `69964dad…`）；主 jar 内嵌哈希一致。

**回归**：
- `native/starsword_jvmti/selfcheck.ps1`：648 项 OK；`check-defaults.ps1`：53 项 OK；
  `run-injectguard-selftest.ps1 -DllPath …build-timing…`：43 项 OK；`run-jvmtilock-selftest.ps1`：38 项 OK；
  `run-attachguard-selftest.ps1`：101 项 OK。
- 构建：`compileJava jar reobfJar devDualJar :agent:jar :mechanic-editor:jar -PssNativeLib="…build-timing\starsword_jvmti.dll"…`
  BUILD SUCCESSFUL；`java -jar build\dev-dual\star_sword_mod-2.6.3.jar --self-test` = 210/210。
- 真实服务端：run4/5/6 均 DONE（见 §5.2），`attachguard`/retransform 语义与修复前 run1 一致。

**遗留边界（如实记录）**：
- run2 崩溃后其 tier-3 helper（`Attacher`）成为孤儿进程并持有 `star_sword_jvmti.log`，导致 run3 的
  “清 logs” 失败、该证据目录里的 native 日志混入 run2 内容；run3 的崩溃判定以 WER（00:40:44，同模块
  同偏移）与退出码为准。该 helper 已清理；这是“目标进程在 attach 中途崩溃”的附带现象，不是第二个缺陷。
- 崩溃时无 `hs_err_pid*.log`（JVM 未及写错误文件），Windows 事件日志/WER 是唯一原生栈来源。

---

## 7. 分段 3 — 客户端同场景（真实 Forge 客户端，HMCL）

启动（两次相同；`-OutDir` 必须传**绝对路径**，否则该 harness 生成的 `launch-client.cmd` 用相对
重定向、cmd 立即退出并报 `client java process never appeared`——本次第一次尝试即因此失败，记录为
环境/用法问题，不计入结果）：

```powershell
$out = Join-Path (Get-Location).Path 'build\client-run\timing-adv1'   # 第二轮 timing-adv2
powershell -NoProfile -ExecutionPolicy Bypass -File tools\mc-client-verify.ps1 `
  -Scenario adversary -AdversaryJarRegex 'Forever_Night_Sword' `
  -AdversaryLogTokens '永夜,长夜终锁,神盾,agent挂载' `
  -ModJar 'build\dev-dual\star_sword_mod-2.6.3.jar' -OutDir $out `
  -MonitorSec 115 -PostWorldSec 10 -HardTimeoutSec 220 -SkipMixinCoverage
```

客户端环境：HMCL 版本目录 `%APPDATA%\.minecraft\versions\1.20.1-Forge`（Forge 47.4.23，HMCL 3.16.3）；
`launch.bat` 含 `-Dstar_sword.log=true`；实际启用模组（`mods/` 中 3 个 `.jar`）：
`!Forever_Night_Sword-r300.jar`、`star_sword_early.jar`（本次替换为含诊断行的新版本，事后恢复）、
`star_sword_mod-2.6.3.JAR`（由 harness 部署），另有 `legendreliclib`、`omnimobs`、`SlashBladeResharped`、
`沧元刀影`、`沧元意志` 等（其余为 `.disabled`）。两次均停在主菜单 115 s 后由 harness 结束
（`CLIENT ALIVE at +116s`、`in-world False`、`overlaySeen True`、`crashReports=0/hs_err=0`）；
`PASS(wrapper checks)=False` 是 harness 的 `(-not exited) -and inWorld` 条件，不表示崩溃。

| 项 | 第 1 次（timing-adv1） | 第 2 次（timing-adv2） |
| --- | --- | --- |
| 我方 ITS marker | `at=17:02:05.8658978Z`（本地 01:02:05.866） | `at=17:04:36.0859657Z`（本地 01:04:36.086） |
| 我方 prestart ok | 01:02:10.086（tookMs=4163） | 01:04:40.256（tookMs=4110） |
| 对手 stdout 与我的顺序 | 对手 `[永夜护身]` 为 stdout 第 6 行、`[永夜共存]` 第 7 行、`[永夜哨兵]` 第 51 行；**我方 `[star_sword:timing]` 第 52 行** → 对手 ITS 先 | 完全相同：6/7/51/52 行 |
| `attachguard` | `pending.blocked`（OmniMobs agent，`waitedMs=17625`）→ `pending.bootstrap.allow`（我方 agent，`waitedMs=22266`）→ `promoted`（`tookMs=24187`）；`attachguard.status mode=block armed=1 trust=1 ready=applied waitedMs=24187` | 同：`pending.blocked`（OmniMobs，`waitedMs=17672`）→ `bootstrap.allow`（`waitedMs=22266`）→ `promoted tookMs=22391` |
| `injectguard` | `guards-native.status`：`mode=deny native=installed … deny=25 unknown=0 exempt=3362 outofscope=78` | `deny=26 … exempt=3207 outofscope=58` |
| `jvmtilock` | `mode=error native=installed … calls=305991 denied=0` | `calls=367460 denied=0` |
| 我方 Java agent | `RUNTIME_ATTACH`，retransform 7 个类（含 `LivingEntity` 140,843 B 输入、9 处注入） | 同（`LivingEntity` 140,843 → 140,642，9 处） |
| `methodcancel.spec.stale` | `expected=59ee5c0a… actual=none reason=no-class-bytes action=skip` | 同 |
| 对手 `[agent挂载]` | 未出现（主菜单未触发 `ServerStarting`；服务端同场时也因 `union:` 不发起） | 未出现 |

说明：
- `injectguard` 的 `deny=25/26` 在本次客户端运行里来自 `get_env`，调用方为
  `lwjgl.dll`（`…\natives-windows-x86_64\lwjgl.dll`）——这是默认 `deny` 口径下对非 mods 原生模块
  `GetEnv` 的拒绝（每次运行约 25 次）。客户端存活 116 s、无崩溃，但这是默认口径的**实测副作用**，
  下一批若讨论 `injectguard` 分类边界，应以这条真实证据为依据（本次未改默认）。
- `methodcancel`：客户端保留了 r285 的 `deathtrap-accel.spec`，r300 的 `ModNetwork.class` sha256
  为 `b22c8a77…`（r285 为 spec 中的 `59ee5c0a…`），确认 stale；agent 打出了
  `methodcancel.spec.stale` 并 `action=skip`，未执行取消。**该告警按预期触发，不影响抢跑判定。**
- 客户端“默认拦截是否阻断对手 agent”：对手在客户端本次未发起 attach；阻断证据来自同场 OmniMobs
  agent（`attachguard.pending.blocked … reason=ready-pending … rc=-1`）。我方 agent 仍被
  `bootstrap.allow` 放行并转正为 block。
- 客户端主菜单未进入世界，`LivingEntity` 的客户端加载期改写时刻没有独立时间戳（对手无逐类日志）；
  以客户端的类加载→我们的 retransform 阶段与“输入字节已含对手增量”作为“对手先改写”的证据
  （输入 140,843 B 与纯我方服务端/客户端基线不同，说明类加载期已有外来改动）。

---

## 8. 分段 4 — 时序/回退边界

| 场景 | 做法 | 观测（本地时间） | 判定 |
| --- | --- | --- | --- |
| 首启仅主 jar（fallback） | 清空 `config/star_sword`，mods=主 jar | `entry.companion.deploy action=installed`（00:56:08.150）；`entry.selected=none/prestart=none`（00:56:13.782）→ `entry.selected=runtime-attach`（00:56:19.104）→ `RUNTIME_ATTACH`（00:56:20.253）；Done 00:56:32.160 | PASS |
| 删除 companion | 在上一轮后删除 `mods/star_sword_early.jar`、保留主 jar 与配置 | 主 jar 重新部署 companion：`action=installed`（00:57:12.286）；`entry.selected=none`（00:57:17.858）→ `runtime-attach`（00:57:22.256）；Done 00:57:35.401 | PASS |
| 缺失 helper（agent jar 缺失） | `-Dstar_sword.entry.modjar=<fixture main-noagent.jar>`，mods=主+early | `entry.selected=its entry.prestart=pending`（00:58:10.435）→ **`entry.fallback reason=agent-jar-missing action=runtime-attach-later`**（00:58:10.449，entry.log + runtime 侧 00:58:22.309）→ `entry.selected=runtime-attach`（00:58:27.401）→ `RUNTIME_ATTACH`（00:58:29.503）；Done 00:58:41.152 | PASS |
| helper 延迟/超时 | `-Dstar_sword.entry.modjar=<fixture main-slowhelper.jar>`（内嵌替身 Attacher 睡 60 s） | spawn 00:59:13.706；runtime 侧 5 s 等待后先走阶梯：`entry.prestart=pending`（00:59:30.570）→ `runtime-attach`（00:59:35.019）→ `RUNTIME_ATTACH`（00:59:36.133）；**最终 `entry.fallback reason=helper-timeout:30030ms`（00:59:43.716，entry.log）**；Done 00:59:47.680 | PASS（超时回退可见）；**注意**：runtime 阶梯并未等满 30 s（5 s 后即并行推进），因此出现“runtime-attach 已成功、随后 prestart 线程又写 helper-timeout”的迟到回退字段（语义不一致但可见，见 §9 建议） |
| 对手先启动（无 early） | 清空配置，mods=主 jar + 对手（无 `star_sword_early.jar`） | 对手 `[永夜护身]`（01:00:23.961）→ `[永夜哨兵]`（01:00:24.617）→ 我方 companion `action=installed`（01:00:35.598）→ `entry.selected=none`（01:00:41.568）→ `runtime-attach`（01:00:46.907）→ `RUNTIME_ATTACH`（01:00:48.029）；我方 retransform 的 `LivingEntity` 输入仍是 136,817 B（含对手改动）；Done 01:01:00.152 | PASS（对手先手，我方按设计回退运行期 attach） |
| 重复进场/重复部署告警 | 未专门构造重复路径（本次各轮入口只走一次：marker 每轮覆盖、未见 `entry.activate.duplicate`/`entry.prestart.duplicate`/`entry.companion.deploy.duplicate`） | 未取到 | SKIP（静态路径存在；需同一 JVM 内双 ITS 服务或两次 deploy 才能触发） |

---

## 9. 分段 5 — 汇总

### 9.1 每段“谁先手”

| 段 | 场景 | 谁先手 | 依据 |
| --- | --- | --- | --- |
| 0 | 静态 | 对手 ITS 先（服务 `name()` 的 HashMap 迭代序，非 jar 名），类加载期改写先于我方 Java 注入 | §1/§3.1 |
| 1 | 服务端纯我方 | 我方 ITS（服务层）+ T-1 helper；Java agent 后置（设计内） | §4 |
| 2 | 服务端对手同场 | **对手先**：ITS 先执行；`LivingEntity` 等 5 类由对手 ILPS 先改；我方 native 预启动在对手 ITS 之后 15 ms 起，4.1 s 完成；我方 Java retransform 晚约 16 s（stage 级落后） | §5 |
| 3 | 客户端对手同场 | **对手先**（同 stdout 顺序与字节增量）；默认 attachguard 拦下同场 OmniMobs agent、放行我方 agent | §7 |
| 4 | 回退边界 | 我方按设计回退（首启/删 companion/缺 helper/超时/对手先启），全部可见 | §8 |
| 5 | 汇总 | 见下 | — |

### 9.2 PASS / FAIL / SKIP 清单

**PASS**
1. 静态进场清单与 r300 差异（含 ITDS 在 mods 不生效、对手自附加在 mods jar 下不发起、目标类/默认档位）——§1/§3。
2. 服务端纯我方基线 1a/1a'/1b/1c：fallback→companion 部署→二次 ITS+helper；marker/entry/prestart/policy.order 时间点齐全——§4。
3. 服务端对手同场（修复后）run4/5/6：真实启动 DONE、无 crash；对手 ITS 先、我方 ITS 后（顺序 + 自记时间）；默认基线武装；我方 agent 被信任放行并 promoted。
4. 同一目标类字节级证据：我方 retransform 输入比纯我方基线多 198–1,386 B（对手先改），我方注入计数不变——§5.3。
5. 默认 `attachguard=block` 实测拒绝外来自附加（客户端 OmniMobs agent，两次）并放行我方 agent——§7。
6. `jvmtilock.mode=error` / `injectguard=deny` 安装与计数（服务端/客户端），默认基线未被 coexist/defend 降级——§5.4/§7。
7. EventGate/AdmissionHold/deathtrap 在对手同场时有预期日志——§5.4。
8. `methodcancel.spec.stale` 按预期触发且未被误判——§5.4/§7。
9. 分段 4 五类回退场景可见（首启、删 companion、缺 agent、helper 超时、对手先启）——§8。
10. 崩溃根因定位到 `ss_guardhooks.c` 静态 TLS，修复后自测/原生测试/真实服务端回归通过——§6。

**FAIL**
1. 旧 DLL（`fcbdbb96`）在对手同场、保留配置的第 2/3 次启动：`starsword_jvmti.dll` 0xC0000005 崩溃（2/2）。
   已定位并修复；修复后 3/3 通过。**这是本批次最重要的发现。**

**SKIP / 未取到 / 未验证**
1. 对手 r300 自身发起运行期 attach 被 `attachguard=block` 拒绝的记录：**未取到**（它在 mods jar 下
   `ownJarPath()=null`，从未发起）。替代证据是 OmniMobs agent 被拒（§7）。
2. 对手 `YongyeAegis` 每类注入的精确时间戳：未取到（对手无逐类日志）；用“类加载期先改 + 我方输入
   字节增量 + 我方后置 retransform”证明先后。
3. 我方 `setHealth/getHealth` 注入的**运行期行为**（真实调用结果）与最终类字节里双方改动的逐指令
   共存性：未验证（无游戏内探针、未反编译最终字节）。建议最小取证：在验证实例用
   `-Dstar_sword.jvmti.options=…dumpclasses=net.minecraft.world.entity.LivingEntity,…` 或 agent 的
   类字节导出口令，在 `retransform` 完成后 dump 一次最终字节并检索 `AegisHooks`/我方 hook 标记。
4. 重复进场/重复部署告警（`entry.activate.duplicate` / `entry.prestart.duplicate` /
   `entry.companion.deploy.duplicate`）：未构造出触发条件（SKIP，代码路径静态存在）。
5. 客户端进入世界（in-world）的对抗矩阵：两次均为真实客户端主菜单存活（in-world=False）；
   世界内行为未测。
6. 对手“改写调用点”的专项：本次只看到对手对原版方法 HEAD 插门（aegis）与字节增量；未对“调用点
   改写”做单独取证/未发现其默认档改写我方类（并在 r300 反编译中检索不到对我方包名的点名代码）。

### 9.3 缺口与最小修复建议（不降低默认口径）

1. **服务层抢跑的结构性劣势**：对手 ITS 先加载的原因是 ModLauncher `serviceLookup` 的 HashMap
   迭代序（服务 `name()` 哈希；实测 `yongye_watch` 在 `star_sword_earlyentry` 之前），不是 jar 名序；
   我方没有 premain 启动参数时只能在 ITS 顺序中排后。若要改善“最早进场”，可选方案（需用户决策，
   本批未做）：
   ① 发布包/启动器显式带 `-javaagent`/`-agentpath`（`order.premain=first`，设计已有；但 pig2mod 会在
      `f07` 检测后重启并丢掉外部 agent 参数）；
   ② ~~我方早期服务包改名以在目录序上占先~~（**已证伪**：`!!star_sword_early.jar` 实验顺序不变，§3.1）；
   ③ 把方法注入从“FMLLoadComplete 后的 Java agent”提前到 native CFLH（工程量大，属设计级）。
   本批只报告事实与选项，未动默认/包名。
2. **native TLS 防御**：本次已修 `ss_guardhooks.c`；建议在 `selfcheck.ps1` 增加“源码不得出现
   `__thread`/`__declspec(thread)` 于 `ss_guardhooks.c`”断言，并在 CI/离线测试里至少保留一条
   “运行期加载 DLL 后从 JIT/新线程调用注入 hook”的夹具；另建议 `Attacher` 在目标进程崩溃时
   有超时自杀，避免测试/现场留下孤儿进程。
3. **helper 超时与 runtime 阶梯的竞态**：s4d 显示 runtime 阶梯 5 s 后即并行推进，而 prestart
   线程在 30 s 超时后才写 `entry.fallback`，会留下“runtime-attach 已成功但 fallback=helper-timeout”
   的迟到字段。最小修复建议（需确认）：超时回退写入前检查 `entry.selected` 是否已变成
   `runtime-attach`；若是，只记录 `entry.prestart=late-timeout`（不覆盖 fallback）或由
   `EntryEarlyAttach` 取消等待一旦 runtime 已选中。本批未改行为。
4. **字节级最终态取证**：补上 §9.2-3 的最终字节 dump/检索，才能把“我方注入有执行机会”从
   “注入已应用”提升到“注入与对手门共存且可执行”。
5. **客户端 in-world 对抗**：下一批在 HMCL 用例里加 `--quickPlaySingleplayer <save>` 或
   进入世界后再跑一次（需接受对手渲染链可能崩溃的排查成本）。

### 9.4 下一批建议（按优先级）

1. 客户端 in-world 对手矩阵 + 最终字节 dump 取证（补齐 §9.2-3/5）。
2. 原生 hook 的线程安全回归：把本次崩溃场景固化成 selftest（运行期 LoadLibrary + 多线程
   GetEnv/NtProtectVirtualMemory 调用），并把“无静态 TLS”写进 selfcheck。
3. 重复进场/重复部署告警的可触发夹具（同 JVM 两个 ITS、两次 deploy）。
4. `injectguard` 对 `lwjgl.dll` `get_env` 的默认拒绝是否属于期望（客户端语义审查，需用户决策；
   本批只记录 deny 计数与调用方）。
5. premain 路径的发布形态（是否随包提供启动参数/第二个 jar）仍待用户确认（批次 4 遗留）。

---

## 10. 复现步骤（最小集）

```powershell
# 0) 构建（JDK17；离线参数不可省；native 修复版 DLL）
$env:JAVA_HOME = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\build-mingw.ps1 -BuildDir 'native\starsword_jvmti\build-timing'
.\gradlew.bat compileJava jar reobfJar devDualJar :agent:jar :mechanic-editor:jar `
  -PssNativeLib="native\starsword_jvmti\build-timing\starsword_jvmti.dll" `
  -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline
java -jar build\dev-dual\star_sword_mod-2.6.3.jar --self-test

# 1) 服务端测试实例（首次创建；之后复用）
robocopy "C:\mcv\server\libraries" "build\timing-verify\server\libraries" /E
Copy-Item C:\mcv\server\eula.txt,C:\mcv\server\server.properties,C:\mcv\server\user_jvm_args.txt build\timing-verify\server\

# 2) 场景：mods 摆放（示例：对手同场 = 主 jar + early + 对手）
#    build/timing-verify/ops.ps1 -Action clear-mods | reset-state | reset-logs | add-mod -Name <jar> -Dest <name>
powershell -NoProfile -ExecutionPolicy Bypass -File build\timing-verify\ops.ps1 -Action clear-mods
#    （随后把 build\dev-dual\star_sword_mod-2.6.3.jar、star_sword_early.jar、对手 jar 放入 mods/）

# 3) 启动并取证（绝对或相对 OutDir 均可；服务端 wrapper 不使用 cmd 相对重定向）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\timing-server.ps1 `
  -ServerDir build\timing-verify\server -OutDir build\timing-verify\runs\s2-adv-runN `
  -JvmArgs '-Xms1G -Xmx2G -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -Dstar_sword.log=true' `
  -DoneTimeoutSec 300 -SettleSec 30 -HardTimeoutSec 400

# 4) 崩溃排查（如有）
Get-WinEvent -FilterHashtable @{LogName='Application'; StartTime=(Get-Date).AddMinutes(-10)} |
  Where-Object { $_.ProviderName -match 'Application Error|Windows Error Reporting' }
#    偏移映射：objdump -p <dll> 取 ImageBase；objdump -d --start-address=<base+0x偏移> <dll>；nm -n <dll> 找最近符号

# 5) 客户端两次（OutDir 用绝对路径）
$out = Join-Path (Get-Location).Path 'build\client-run\timing-adv1'
powershell -NoProfile -ExecutionPolicy Bypass -File tools\mc-client-verify.ps1 `
  -Scenario adversary -AdversaryJarRegex 'Forever_Night_Sword' `
  -AdversaryLogTokens '永夜,长夜终锁,神盾,agent挂载' `
  -ModJar 'build\dev-dual\star_sword_mod-2.6.3.jar' -OutDir $out `
  -MonitorSec 115 -PostWorldSec 10 -HardTimeoutSec 220 -SkipMixinCoverage
```

证据位置：
- 服务端各轮：`build/timing-verify/runs/<场景>/{summary.txt,timeline.txt,mods.txt,evidence/}`；
- 客户端两次：`build/client-run/timing-adv1/`、`timing-adv2/`（`summary.md`、`client.stdout.log`、
  `client.stdout.utf8.log`、`evidence-state/`）；
- 对手解包/反编译：`build/timing-verify/r300-unpacked/`、`r300-decompiled/`；
- 对手只读副本与哈希：`build/timing-verify/adversary/Forever_Night_Sword-r300.jar`。
