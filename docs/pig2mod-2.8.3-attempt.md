# pig2mod 1.20.1-2.8.3 尝试记录（真实服务端 + HMCL 客户端）

> 日期：2026-12-16。版本：star_sword_mod 2.6.3（批次 5 产物）。对手/样本：
> `pig2mod-1.20.1-2.8.3.jar`（988,028 B，sha256 `40af7684524b479426ced039a28594ddb7efb4e872937bd9db051f771d9b5dcc`）。
> 既有拆解针对 2.8.2（`_research/07-其他模组拆解分析/pig2mod/`）；本文只记录 2.8.3 的实测与差异。
> 证据（不入库）：`build/pig2-2.8.3/`（只读副本、解包、反编译、解密源码、备份）、
> `build/timing-verify/runs/pig2-adv1/`（服务端）、`build/client-run/pig2-adv1|pig2-adv2/`（客户端）。
> 测试后 HMCL `mods/` 已按 `build/pig2-2.8.3/backups/original-mods.txt` 恢复原状（pig2mod 与 r300 均为 `.disabled`）。

## 1. 结论摘要

1. **“检测到其他模组就关闭游戏进程”在客户端实测成立**：pig2mod 2.8.3 发现 `mods/` 里有别的
   带 `META-INF/services/cpw.mods.modlauncher.api.ITransformationService` 的 jar（我们的
   `star_sword_early.jar`）时，会在 **ITS 静态初始化阶段** 重拼命令行并启动一个新游戏进程
   （带 `-javaagent:<pig2_agent>`、`-DPig2.hukkatsu=true`，由 `MyCheckB.f03` 构造），然后对旧进程
   `Runtime.halt(0)`。两次运行都在 +8 s 出现旧进程消失、新 pid 出现（harness `SELF-RESTART detected`）。
2. **我方早进场（ITS）在客户端被压制**：第一次进程里 `star_sword:timing` / marker 没有出现（pig2 的
   ITS 先加载并在重启前摘掉其它 ITS 席位；同场 ITS 的先后由 ModLauncher `serviceLookup` 的 HashMap
   迭代序决定——若 r300 与 pig2 同时在场且都能实例化，静态复算为 `[mixin, pig2xform, fml,
   yongye_watch, star_sword_earlyentry]`，pig2 的 ITS 先于 r300，见 timing 报告 §3.1）；重启后进程的 `ModDirTransformerDiscoverer.candidates`
   被 pig2 内嵌 agent 改写为只保留 `pig2mod`（`kakiku.MyAgent` 的 ClassFileTransformer），
   我方 `star_sword_early.jar` 的 ITS 不再被发现：无 marker、无 T-1 helper，
   `policy.startup order.premain=later`、`seatguard.capture.fail reason=no-own-seat`，
   我方按设计回退到运行期 attach（`agent.entrymode=RUNTIME_ATTACH`）。

   > **2026-12-16 更正（provider 实例化序）**：上面“同场 ITS 先后由 `serviceLookup` 的 HashMap 决定”描述的是
   > 服务表/`onLoad` 阶段的顺序，**不是 provider 实例化顺序**。ModLauncher 通过 JDK `ServiceLoader` 遍历
   > SERVICE 层实例化 provider；`Configuration.modules()` 是 `Set.of(...)`，每个 JVM 的迭代序随机。
   > 所以 `pig2xform` 可能先于 `star_sword_earlyentry` 被实例化，pig2 在 `<clinit>` 内直接重启，
   > 我方 early 类和 `EarlyExecGuard` 都来不及加载；`Automatic-Module-Name` 不能保证顺序。
   > 实测见 [`pig2-default-restart-crash.md`](pig2-default-restart-crash.md)。

3. **“默认进入我们的拦截白名单”本次未复现**：当前 2.6.3 在服务端与客户端两次进程里都记录
   `admission.deny jar=…pig2mod-1.20.1-2.8.3.jar sha12=40af7684524b reason=not-whitelisted vectors=V9,V8,…`；
   W1/W2/W3 里只有我们自己的两个 jar（`reason=W2`）；`trust.jsonl` 不存在/为空。
   默认 `pluginguard.tier=1` 时 `admission.skip state=off tier=1`（不做动作）。
   其它拦截面也没有把 pig2mod 当“白名单”：`attachguard=block`、`injectguard=deny`、`libguard=report`
   均按默认武装（详见 §3）。如果此前确实出现过 `admission.allow …pig2mod…`，请给当时的日志行/版本，
   本次无法复现，不能据此改动默认口径。
4. **服务端（本机专用服布局）pig2mod 2.8.3 的 ITS 没起来**：`MyLib2.checkForgeVersion()` 抛
   `RuntimeException: This Pig2 mod is only for Forge-1.20.1.`，ModLauncher 记
   `ServiceConfigurationError` 后继续启动（与 2.8.2 在 `build/dispatch-server` 的既有边界相同）；
   因此它的反制/重启/退出逻辑在服务端**未执行**，我方 ITS + helper 正常，`Done (2.4s)`。
5. **pig2 重启会丢掉我方 `-Dstar_sword.*`**：重启进程只复制 pig2 自己白名单里的 `-D`；客户端
   `-Dstar_sword.log=true` 在新进程中丢失，表现为 ModLog 文件停在上一轮（harness 标 `STALE`）。
   这是既有静态结论（`MyCheckB.f02`）的实机印证；持久姿态应依赖 `config/star_sword/*`。
6. 重启后的新进程**没有崩溃**：第一次运行 harness 报 `CLIENT STALLED (latest.log 61s 无写入)`，
   实为**误报**——`jstack` 显示 Render thread 停在 `GLFW.glfwWaitEventsTimeout`
   （主菜单空闲）；第二次运行 170 s 判定 `CLIENT ALIVE at +172s`（`stallSec=150`）。

## 2. 2.8.3 静态差异（相对既有 2.8.2 拆解）

- 结构：131 个 class（2.8.2 为 415,401 B）；`META-INF/services` 仍只有
  `ITransformationService -> kakiku.pig2mod.xform.MyXformService`；MANIFEST 仍有 `MixinConfigs: mixins.pig2.json`；
  内嵌 `assets/pig2mod/libs/pig2_agent.jar`（6,597 B）与 `pig2_lib0.jar`（3,962 B）。
- **新增 native**：`kakiku.pig2mod.xform.MyNative` 从 jar 内取 `assets/pig2mod/libs/MyNative.dll` 到
  `%TEMP%\MyNative*.dll` 并 `System.load`；`MyWatcher` 每 500 ms 枚举进程模块：
  phase1（ITS 构造时起）只对不在 Java 白名单里的新 DLL 调空实现 `MyLib2.SystemExitForDebug()`；
  命中 `\temp\`（或 downloads/desktop/documents）或 `renderentity-x64.dll` 时走 `doSomething()`
  （`tryAgain()` → `check1b`，`check2b` 为假则 `System.exit(0)`）；phase2（客户端首屏起）对任何
  不在白名单的新 DLL（`\windows\`、`\program files`、`programdata`、`java.library.path`、
  `tmpdir\mynative`、`extnet.dll`、`openal.dll`、`sunmscapi.dll`、`\jna`、**`\appdata\roaming\`**）
  走 `doSomething()`。注意：HMCL 实例位于 `AppData\Roaming`，因此我方 DLL 在客户端被它当作允许路径。
- **“检测别的 ITS 模组 → 自我重启”链**（已解密源码）：
  `MyXformService.<clinit>` → `new MyCheck().check1()` → `MyCheckB.f10()`：
  设置 `Pig2.paths=paths` 与 `MyXformService.isDebugging=true`；
  `f07()` 首先调 `f17()`：扫 `mods/` 下所有 `*.jar`（排除 `pig2mod*` 与 OptiFine），
  只要某个 jar 含 `META-INF/services/cpw.mods.modlauncher.api.ITransformationService` 就返回 true；
  再检查启动参数里的外部 `-javaagent/-agentlib/-agentpath/…`；两者任一为真且 `f04()` 为真
  （LWJGL 原生库存在）→ `f10()` 返回 true → `check1()` 调 `f03()`：
  用 `java.home/bin/java` 起新进程（`-DPig2.hukkatsu=true`、`-javaagent:<temp>/pig2_agent.jar`，
  只带固定一组 `-D` 与 `-Xmx/-Xms`）、等 2.5 s、`Runtime.halt(0)` 旧进程。
  重启后 `Pig2.hukkatsu=true`，`f10()` 直接返回 false，不会再重启；
  `pig2_agent` 的 premain 把 `ModDirTransformerDiscoverer.candidates` 的返回值里非 `pig2mod` 路径剔除，
  于是别人的 ITS 不再被 ModLauncher 发现。
- **专用服版本门**：`MyLib2.checkForgeVersion()` 要求 `java.class.path + jdk.module.path` 含
  `1.20.1-47.` 且不含 `neoforge`，否则抛异常；本机专用服的 `-cp/--module-path` 只含
  bootstraplauncher/securejarhandler/asm/JarJarFileSystems（`fmlloader-1.20.1-47.4.29.jar` 不在
  这两个属性里），因此专用服上 ITS 实例化失败；客户端 classpath 含 `fmlloader-1.20.1-47.4.23.jar`，
  所以客户端能过。
- 解密：2.8.3 的字符串仍用默认 key `Pig2dummykeyPig2`（`MyCheck.C` 静态块里 `setTrueKey` 反射调用
  签名不匹配，异常被吞，key 实际就是默认值）；本次解出 2076 条，解密源码在
  `build/pig2-2.8.3/decoded/`。

## 3. 实测结果

### 3.1 专用服（真实 Forge 47.4.29，`build/timing-verify/server`）

mods：`pig2mod-1.20.1-2.8.3.jar` + `star_sword_early.jar` + `star_sword_mod-2.6.3.JAR`；
JVM：`-Xms1G -Xmx2G -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -Dstar_sword.log=true`；
命令：`tools/timing-server.ps1 -ServerDir build\timing-verify\server -OutDir build\timing-verify\runs\pig2-adv1 -DoneTimeoutSec 240 -SettleSec 30`。

- 结果：**DONE**（`doneAt=2026-12-16 01:28:50.420`，`crashReports=0 hsErr=0`）。
- pig2mod ITS 未起（`ServiceConfigurationError: Provider kakiku.pig2mod.xform.MyXformService could not be
  instantiated` / `Caused by: java.lang.RuntimeException: This Pig2 mod is only for Forge-1.20.1.`
  / `MyLib2.<clinit>` / `MyXformService.<clinit>`）。
- 我方：marker `at=2026-12-15T17:28:23.541Z entry=its order.premain=first`；`entry.prestart=ok`（tookMs=4488）；
  `entry.selected=its+helper`；`policy.loaded … order.premain=first pluginsSeen=2`。
- 准入：`admission.deny jar=…pig2mod-1.20.1-2.8.3.jar sha12=40af7684524b reason=not-whitelisted vectors=V9,V8,V4,…`；
  `admission.allow …star_sword_early.jar … reason=W2`；`…star_sword_mod-2.6.3.JAR … reason=W2`；
  `admission.skip state=off tier=1 learn=auto denied=1 pending=0`。
- 插件扫描：`plugins jar=pig2mod-1.20.1-2.8.3.jar sha12=40af7684524b interfaces=cpw.mods.modlauncher.api.ITransformationService`。
- 没有退出/重启/崩溃；pig2 的 `MyWatcher`、`check*`、重启、kill 逻辑都未运行（ITS 未起）。

### 3.2 HMCL 客户端（Forge 47.4.23，HMCL 3.16.3）

启用的 3 个 jar：`pig2mod-1.20.1-2.8.3.jar`、`star_sword_early.jar`（含诊断行版本）、
`star_sword_mod-2.6.3.JAR`（由 harness 部署为 dev-dual 主 jar，sha256 `3ee6b0b2…`）；
其余模组（legendreliclib、omnimobs、SlashBladeResharped、沧元×2）保持原样，r300 保持 `.disabled`。
命令：`tools/mc-client-verify.ps1 -Scenario adversary -AdversaryJarRegex 'pig2mod'
-AdversaryLogTokens 'pig2mod,kakiku' -ModJar build\dev-dual\star_sword_mod-2.6.3.jar
-OutDir <绝对路径> -MonitorSec 140/170 -SkipMixinCoverage`。两次结果：

| 观察点 | 第 1 次（pig2-adv1） | 第 2 次（pig2-adv2） |
| --- | --- | --- |
| 老进程 → 新进程 | +8 s 检测到 self-restart，新 pid 6520（老 pid 22592 消失） | +8 s 新 pid 7596（老 pid 24736 消失） |
| 新进程状态 | 主菜单空闲；harness 因 latest.log 60 s 无写入判 `CLIENT STALLED`，但 `jstack` 显示 Render thread 在 `GLFW.glfwWaitEventsTimeout`（非死锁）；无 crash report/hs_err | `CLIENT ALIVE at +172s`，`stallSec=150`，无 crash report/hs_err |
| 我方早进场 | **未发生**：游戏目录 marker 未被本轮更新（仍是上一轮 17:04 的）；首次进程 stdout 无 `[star_sword:timing]`；`seatguard.capture.fail reason=no-own-seat`；`policy.startup order.premain=later earlyEntry=none` | 同（新进程日志 `policy.startup … order.premain=later`） |
| 我方回退 | 新进程 `[ss-agent] agent.entrymode=RUNTIME_ATTACH source=agentmain mode=bridge`；`attachguard.status`：`mode=block request=block armed=1 … waitMs=10000 waitedMs=2344 state=running peak=block` | 同（RUNTIME_ATTACH） |
| 新进程 watchdog | 加载门 `repair.deferred phase=loading … tickCalls=0` 持续 60 s → `repair.gate.degraded waited=60125ms timeout=60000 action=allowRepair` → `watchdog round: applied=7 skipped=0 … retransformed=7` | 同（`repair.gate.degraded` 后重转） |
| `-Dstar_sword.*` | `logs/star_sword_mod_1785589476.log` 未在重启进程写出（harness `modlog-snapshot.log: STALE … mtime=01:06:28`），说明重启命令行丢了 `-Dstar_sword.log=true`；与 `MyCheckB.f02` 静态白名单一致 | 同 |
| 准入 | `admission.deny … pig2mod-1.20.1-2.8.3.jar sha12=40af7684524b reason=not-whitelisted …`（首/次进程各一次）；我方两 jar `reason=W2` | 同 |
| 拦截面 | `guards-native.status`：`attachguard` 我方自证信任并 `mode=block`；`jvmtilock: mode=error hosted calls=36730 denied=0`；`injectguard: mode=deny … deny=683 exempt=1189 outofscope=41`（deny 主要是 `lwjgl.dll` 的 `get_env`）；`eventgate.hook … wrapped=283 listeners=341`（17:32:03，pig2 重启后的新进程） | 同量级 |
| 我方自保 | `selfguard.contested` 行在**无 pig2 的 timing-adv2 日志也存在**（同一组类/老时间戳），不能归因给 pig2；本次未把它当 pig2 证据 | — |

未验证/未取到：
- 新进程的命令行未直接抓取（进程被 harness 停止后才分析）；`-Dstar_sword.log=true` 丢失由
  “ModLog 文件未更新 + `f02` 静态代码”互证；`-DPig2.hukkatsu=true` / `-javaagent:pig2_agent` 为静态结论。
- pig2 的反制（`MyPlugin`/`MyPlugin.transform_*`、`MyHelper.unregisterEventSubscriptionByOtherBadMOD`
  摘事件、削我们的 Mixin 等）在本次主菜单场景里**没有逐项取证**：`eventgate.hook wrapped=283` 只说明
  hook 安装时还在；主菜单空闲后无进一步计数；是否已被 pig2 摘掉我们的监听器/改掉注入，未验证。
- 默认拦截是否“拦截 pig2mod”：`attachguard` 只覆盖运行期 attach，pig2mod 的 agent 是**启动参数
  `-javaagent`**（重启后）或根本不加载（首启），不在 attachguard 覆盖面；`injectguard` 的 deny 计数
  来自 `lwjgl.dll` 的 `get_env`，不是 pig2mod；pig2mod 的 `MyNative.dll` 未出现在 injectguard
  记录里（`libguard=report` 下 `checked=0`）。没有一条“pig2mod 被默认拦截阻断”的实测记录。
- pig2mod 自身 `MyWatcher` 在 `AppData\Roaming` 下把我方 DLL 视为允许路径；若实例不在 Roaming
  （如 `build/` 或 `C:\mcv` 之类），新加载的非白名单 DLL 会进 `containsBadPhase2` → `System.exit(0)`
  （仅客户端首屏后启动 phase2 时）；本次实例在 Roaming，所以未触发。这是需要记录的对手行为边界，
  不是本次失败。

## 4. 判定

- **PASS**：专用服 + pig2mod 2.8.3 可启动到 Done（pig2 ITS 因版本门未激活），我方 ITS/helper 正常。
- **PASS**：客户端两次复现“检测到别的 ITS 模组 → 重启新进程 + `halt(0)` 老进程”（旧进程消失、新 pid
  出现；新进程到主菜单且无崩溃）。
- **FAIL/风险（我方）**：pig2mod 在场时，客户端我方**最早进场（ITS）被压制**——首进程我们的 ITS 没
  执行，重启后其 agent 过滤 `ModDirTransformerDiscoverer.candidates`，我方 ITS 不被发现，回退
  `RUNTIME_ATTACH`；且重启丢掉 `-Dstar_sword.*`（ModLog 丢失）。只记录事实，不改默认。
- **未复现**：pig2mod 默认进入我方准入白名单（当前日志是 `admission.deny … not-whitelisted`）。
- **未验证**：pig2mod 对事件/Mixin/注入的逐项拆除、pig2mod 的 `MyWatcher` 退出路径、in-world 场景。

## 5. 复现步骤

```powershell
# 只读副本/解包/反编译（workdir 根）
Copy-Item <attachment>\pig2mod-1.20.1-2.8.3.jar.disabled build\pig2-2.8.3\pig2mod-1.20.1-2.8.3.jar
# 专用服：mods = pig2mod + star_sword_mod-2.6.3.JAR + star_sword_early.jar
powershell -NoProfile -ExecutionPolicy Bypass -File tools\timing-server.ps1 `
  -ServerDir build\timing-verify\server -OutDir build\timing-verify\runs\pig2-adv1 `
  -JvmArgs '-Xms1G -Xmx2G -Dfile.encoding=UTF-8 -Dsun.stdout.encoding=UTF-8 -Dsun.stderr.encoding=UTF-8 -Dstar_sword.log=true' `
  -DoneTimeoutSec 240 -SettleSec 30 -HardTimeoutSec 360
# 客户端：先把 HMCL mods/ 下 pig2mod 的 .jar.disabled 改回 .jar（测试后恢复），再跑
powershell -NoProfile -ExecutionPolicy Bypass -File tools\mc-client-verify.ps1 `
  -Scenario adversary -AdversaryJarRegex 'pig2mod' -AdversaryLogTokens 'pig2mod,kakiku' `
  -ModJar 'build\dev-dual\star_sword_mod-2.6.3.jar' `
  -OutDir (Join-Path (Get-Location).Path 'build\client-run\pig2-adv1') `
  -MonitorSec 140 -PostWorldSec 15 -HardTimeoutSec 300 -SkipMixinCoverage
# 卡住≠卡死判据：jstack <gamePid>，看 Render thread 是否在 GLFW.glfwWaitEventsTimeout
```

## 7. 追加：`!` 命名与“提前处理重启/退出代码”的 PoC（2026-12-16）

### 7.1 `!` / `!!` / `!!!` 前缀

- 把 early jar 改名加 `!` 不改变 ITS 的 `onLoad/initialize` 顺序：顺序是 ModLauncher
  `serviceLookup` 的 HashMap 迭代（键 = 服务 `name()`，如 `yongye_watch`、`pig2xform`、
  `star_sword_earlyentry`），与 jar 文件名/模块名无关。已实测 `!!star_sword_early.jar`
  （文件系统序在 `!Forever…` 前）顺序不变（`docs/timing-adversary-verify.md` §3.1）。
- 自动模块名会剥掉前导 `!`：`!`/`!!`/`!!!star_sword_early.jar` 的模块名都是 `star.sword.early`；
  `!0star…` 无法形成合法模块名（`0star` 不是 Java 标识符）；只有 `!Astar…` 之类才会变成
  `Astar.sword.early`（也不影响 HashMap 服务顺序）。所以 `!!!` 同样无效。
- 对 pig2mod 而言更关键的是：它的重启发生在其 ITS 的**类初始化**阶段（`MyXformService.<clinit>` →
  `MyCheck.check1()` → `f10` → `f03`），早于任何 ITS 的 `onLoad/initialize`；我们的 early ITS 在
  `initialize` 才写 marker/起 helper，改名抢不到这个点。

### 7.2 现有可用的预处理代码与实测

- 我们的 `StarSwordAgent` 支持作为 **premain** 启动：`-javaagent:<agent.jar>=methodcancel=<spec>[,exitblock=…,patchdir=…,nativeattach=…]`；
  `MethodCancel` 在类加载期按 `class/method/desc/整类 sha256/mode=cancel` 取消指定方法（spec 为运行者本地
  文件）。agent jar 在 `build/pig2-2.8.3/star_sword_agent.jar`（从主 jar 解出、测试用）。
- PoC 命令（客户端，HMCL mods 里只启用 pig2mod + 我方两 jar；本地 spec 不入库）：
  `tools/mc-client-verify.ps1 … -ExtraJvmArgs "-javaagent:<...>/star_sword_agent.jar=methodcancel=<...>/neutralize-pig2.spec"`
- 结果（`build/client-run/pig2-neutralize1|2|3/`）：
  1. `neutralize1`（spec 含 `MyCheckB.f03/f95/f96/f97` 等 6 条）：agent 以 premain 加载、`methodcancel.ready entries=6`，
     但同一类只应用了**最后一条**（`MyCheckB.f97`）——`MethodCancel` 的 `byClass` 是
     `Map<className, Entry>`（**每类仅一条**）；`f03` 未取消 → +8 s 仍自重启。
  2. `neutralize2`：spec 首行带 UTF-8 BOM → `class=` 未识别、`MyCheckB` 整条被跳过（`line=1 reason=no-class`）
     → 仍重启。
  3. `neutralize3`（无 BOM，spec 为 `MyCheckB.f03`、`MyWatcher.doSomething`、`MyHelper.setDebugVal1` 各一条）：
     `methodcancel.applied class=…MyCheckB method=f03 shaMatch=true site=load` 且
     `methodcancel.hit site=…MyCheckB.f03 count=1`（f03 被调用但已变空）→ **+8 s 的自重启没有发生**；
     但 +29 s 仍出现新的 game pid（stdout 被重定向到 `logs/system.out.log`，是 f03 式重启），说明还有
     **另一个类加载器里的同一份 pig2 类**（service 层 / 游戏层双副本）在跑未取消的 `f03`：
     `MethodCancel` 的 `applied` 是按类名全局的 `Set`，第二份副本不再改写（也不打 applied 日志）。
     同时 `exitblock`（默认 `log`）对 `MyKaizo`/`MyCheck` 报
     `exitblock skip … bridge cn.autoforged…AgentHooks not visible from this loader`：我们的 exitblock 桥在
     ModLauncher 的模组类加载器里不可见，当前写法对这类模组类不生效；且 pig2 的 `f03/f95/f97` 用反射调
     `System.exit/Runtime.halt`，调用点改写本身也拦不到。
- 结论：**“有代码可用”是真的**（`methodcancel`/`patchdir`/`exitblock`/premain 都在），但当前 `methodcancel`
  有两个限制会挡住完整预处理：① 每类只能一条（要取消 `f03/f95/f96/f97` 必须改数据结构）；
  ② `applied` 按类名全局、多加载器副本不生效。要真把 pig2 的重启/退出全处理掉，需要在**我们被加载为
  premain**（或 `-agentpath`）的前提下，把 `MethodCancel` 扩成“每类多条 + 按 (类名, loader) 记录”，
  或用 `patchdir` 做整类替换（覆盖双副本；patchdir 的 dedupe 行为本次未验），并对 `MyCheckB`/`MyWatcher`/
  `MyHelper` 提供本地 spec/patch。均为需要你确认的代码/发布形态改动，本批未动默认口径与源码。

### 7.3 需要你确认

1. 是否允许改 `MethodCancel`（每类多条 + 按 loader 记录 applied）并补离线测试，然后用 premain + 本地 spec
   再做一次“不重启、不退出”的客户端回归；
2. 或者先用 `patchdir` 整类替换（不改 Java 代码）验证；若要 exitblock 也覆盖 ModLauncher 模组类，需另外
   解决桥类可见性（当前 `exitblock skip … not visible from this loader`）；
3. 发布形态是否接受 `-javaagent`/`-agentpath`（这是唯一早于 pig2 的 ITS/clinit 的层；pig2 的 `f07` 会检测
   外部启动 agent，必须先用上述预处理把 `f03` 等关掉，否则它的重启会把我们的 agent 参数丢掉）。

## 8. 追加（2026-12-16）：ServiceLoader 实例化顺序 / ITDS 实测与“军备竞赛”评估

### 8.1 两个关键实测（专用服，证据在 `build/timing-verify/runs/`，不入库）

- `its-order-probe2`：两个探针 ITS jar `!zzz_probe.jar`（文件系统序在前，模块 `zzz.probe`）与
  `aaa_probe.jar`（文件系统序在后，模块 `aaa.probe`）。结果：
  - provider **静态初始化（实例化阶段）**顺序 = `STATIC A`（`aaa_probe`）→ `STATIC Z`（`!zzz_probe`）
    —— **不是文件/候选顺序**，与模块名序一致；
  - `Found transformer services : [mixin,fml,probe_z,probe_a,star_sword_earlyentry]` —— onLoad/initialize
    顺序仍是 `serviceLookup` HashMap（服务 `name()`）序。
  - 说明：`!`/`!!`/`!!!` 前缀会被自动模块名剥掉（`!zzz` 仍是 `zzz.probe`），且不改变服务 `name()`，
    因此**既不能改实例化顺序，也不能改 onLoad/initialize 顺序**；且两个探针同包 `probe` 时模块层直接
    `ResolutionException`（split package），这是“改名多出一份 early jar”的同类风险。
- `itds-classpath-probe2`：把 `star_sword_early.jar` 追加到专用服 `win_args.txt` 的 `-p`（module path，
  `--add-modules ALL-MODULE-PATH` 已开），mods 只留主 jar + 探针。结果：`EarlyDiscoveryHook.earlyInitialization`
  **没有被调用**（无 `[star_sword:timing] tag=itds`、无 marker、无 `entry=itds`；探针/普通 ITS 正常，Done）。
  所以“把 early jar 放上 `-p` 就得到比 ITS 更早的 ITDS 入口”在本机未成立，需要更多 boot 层接线后才能用；
  `mods/` 里的 ITDS 本来就不被发现（既有结论）。实验后 `win_args.txt` 与 `mods/` 已恢复。

### 8.2 对六个选项的评估（约束：不硬编码对手类名/方法名）

| 选项 | 是否真实有效 | 说明 |
| --- | --- | --- |
| 1. 改名加 `!`/`!!`/`!!!` | **无效** | 实例化序跟模块名（`aaa` 先于 `zzz`）而非文件序；`!` 被模块名剥掉；服务名不变 → HashMap 序不变；还破坏 `SelfExempt` 固定名/`EarlyCompanionDeployer`、产生双 ITS/split package 风险 |
| 2. 抢 ServiceLoader 实例化顺序 | 方向对但**当前不可靠** | 重启确实发生在 ITS `clinit`（早于 onLoad/initialize）；但实例化序不可靠地受我们控制（需改模块名排序，非通用），且我们的 provider `clinit` 目前无动作；要利用需把“通用防护”放进 `clinit` |
| 3. ITDS `earlyInitialization` | 理论早于 ITS，本机**未打通** | 源码顺序确实早于 ITS 实例化；但 our ITDS 只在 boot layer 被发现，`mods/` 不加载，`-p` 试验也没触发；`System.setProperty("Pig2.hukkatsu","true")` 是点名对手指纹（且跳过 f07/f04 改变行为），违反“不硬编码对手类/方法”的约束，不建议 |
| 4. ITS 阶段 helper attach | **来不及** | helper 启动+attach 是百毫秒~秒级，pig2 的 clinit 重启是即时；只能当重启后的兜底（当前 `RUNTIME_ATTACH` 行为） |
| 5. 抢先自重启 | 原理可行，**最后选项** | 新进程可用我们的 premain（最早层）；但 UX 与对手一样差、需要通用触发条件（不能点名）并保留参数、还要防它二次重启 |
| 6. Native/JVMTI | **有效，成本最高** | `-agentpath` 启动最早，CFLH/MethodEntry 可做与类加载器无关的通用拦截；运行期 attach 太晚 |

**不硬编码对手、真正通用的方向**：在启动参数层（`-agentpath` 或 `-javaagent` premain，先于
ModLauncher/ITS 实例化）装一个**通用启动窗口防火墙**：在 ITS 实例化/启动窗口内，对来源属于
`mods/`（非平台/非我方）的代码阻断“启动外部进程”和“退出/halt JVM”——
（a）SecurityManager 窗口（只重写 `checkExec`/`checkExit`，其余放行；JDK 17 可用但已 deprecated；
反射调用最终也走这两个检查，因此可覆盖 pig2 的反射 `exit/halt` 与 ProcessBuilder.start）；
（b）native CFLH 在类加载期对 `ProcessBuilder.start`/`Runtime.exec`/`System.exit`/`Runtime.halt`
做按来源的通用改写/拦截，不受类加载器副本与桥类可见性影响。
两者都不需要知道对手的类名/方法名，且对双副本、任意对手通用。前提仍是愿意加启动参数（pig2 的
`f07` 会检测外部 agent，但防火墙先装好后它的 `f03` 进程启动会被拦、`f95/f97` 退出也会被拦，不会重启/退出）。
现有 `exitblock=block` 不够：默认是 `log`、桥类 `AgentHooks` 在 ModLauncher 模组加载器不可见
（`exitblock skip … not visible from this loader`）、且只改 `exit/halt` 调用点、不覆盖 `ProcessBuilder.start`/反射。
以上均属新功能/发布形态决定，本批没有改默认口径或源码。

## 9. 席位战补充：SeatGuard 对 pig2 的捕获时机 + 三方客户端（pig2 + r300 + 我方）

### 9.1 我们的席位保护对 pig2 摘席位不可用（现有代码）

- 现有代码：`SeatGuardRuntime`（`policy` 默认 `seatguard=readd-own`）在 `StarSwordMod` 构造里 `start()`，捕获
  我方 ITS/LPS 条目（`Launcher.INSTANCE.transformationServicesHandler.serviceLookup` / `launchPlugins.plugins`）的
  blueprint，之后每 5s 只把已捕获的我方条目 `put` 回去（`SeatGuardTest` 48 项 PASS）；`ServiceTableGuard` 只产出
  扫描/计划，不自己改 ModLauncher 表。
- pig2 的摘席位机制：`MyXformService.name()/onLoad()/initialize()/transformers()` 均调用
  `MyLib2.killOtherXformFromMainThread()`；其中 `invalidOtherXformService()`（`build/pig2-2.8.3/decoded/.../MyLib2.java.decoded.txt`
  606–630）把 `serviceLookup` 换成**只保留非 `isThisNameOtherBadMOD` 的新 HashMap**（即把我们的
  `star_sword_earlyentry`、r300 的 `yongye_watch` 等全部拿掉）；`killOtherXform()` 同时摘别的 CFT、替换
  `LaunchPluginHandler`，并由 5s 线程持续执行。
- 时序：ModLauncher 在所有 provider 实例化并 `collect(toMap)` 之后才给 `serviceLookup` 赋值；pig2 的
  `onLoad()` 阶段就换表，早于我们的 `StarSwordMod` 构造 → `SeatGuardRuntime.start()` 捕获时席位已不在：
  实测日志 `seatguard.capture.fail reason=no-own-seat`（pig2 客户端 `02:01:15`、三方客户端 `02:50:58`；
  `clinit-pig2-1` / `threeway-pig2-r300-1`）。没有 blueprint 就无从 readd。
- 即使能在事后把条目补回 `serviceLookup`，ModLauncher 也不会重跑 `onLoad/initialize/transformers`；我们
  ITS 的 `transformers()` 本来就是空的，所以补回只恢复表内存在，不能恢复早进场。早进场已由
  `EarlyEntryService.clinit`（`activateOnce`，见 [`boot-timing.md`](boot-timing.md) §11）保证，不再依赖席位。
- 结论：**席位保护代码本身可用（对“启动时已捕获、之后被摘”的场景），但对 pig2 这次“在捕获前就摘掉”的场景
  不可用**；要让它可用必须把捕获前移到 pig2 `onLoad` 之前（并接受 ModLauncher 不会重跑阶段），当前不建议
  依赖它；`strip-foreign` 默认关闭且需显式 targets，不要硬编码对手去开。

### 9.2 三方客户端实测：pig2 摘 r300 席位时发生了什么

场景：`build/client-run/threeway-pig2-r300-1/`（pig2mod 2.8.3 + !Forever_Night_Sword-r300 + 我方 2.6.3，
`-Dstar_sword.earlyguard=on`，未传 QuickPlay；`dist/`、版本未动）：

- 启动：`guard install.ok`（02:50:38.100）；`[star_sword:timing]`/marker `entry=its`、`entry.selected=its`
  （02:50:38.120）；pig2 的 `MyCheckB#f01` 多次 `exec` 被拦；`SELF-RESTART=False`、进程存活到 +141s；
  我方 seatguard 仍 `capture.fail no-own-seat`，Java agent 仍 `RUNTIME_ATTACH`（席位被摘，但 clinit 早进场已生效）。
- pig2 摘了 r300 的 ITS 与 LPS：r300 日志
  `[永夜护身] 哨兵登记位被摘——已把自家服务补回服务表`
  `[永夜护身] 护盾登记位被摘——已把自家实例补回插件表`（首轮巡逻前）。
- r300 的首轮巡逻：
  `处理器：别家增强处理器在岗（不抢桌，只补席）｜插件表：已修复：登记位被摘｜服务表：已修复：登记位被摘，外来服务席位 1 个（pig2xform；Core 共存模式开=不清，永爱同款放行）`
  - 它**只补自己**（处理器被谁接管了不抢回、只补席）并**报告**外来席位（`pig2xform`）；默认
    `core_coexist=on` 时**不清**（`YongyeGuard.java:387–430` 的 `sweepForeignServices` 仅在
    `core_coexist=off` 且 `currentShieldMode()` 为 `shield`/`allreturn` 时才 `lookup.keySet().removeAll(foreign)`；
    `coreCoexistOn()` 默认 `on`，`:432–449`）。
  - 本场**没有出现** r300 删除/注销我们模组的行为；r300 源码里也未见删除他人 jar（其“除名/模块层摘除”
    `CoreCoexistence.delist/stripFromConfiguration` 只针对**自己**的 jar/模块名）。
  - 我们的席位在 pig2 `/onLoad()` 被摘（`invalidOtherXformService`），r300 的巡逻看到的外来席位只剩
    `pig2xform`；即“我们席位没了”是 pig2 直接做的，不是 r300 反击。
- 之前“r300 会尝试删除/注销我们的模组”的原因（按代码）：r300 的“永夜护身/长夜终锁”不区分合法第三方与攻击者，
  只要不在 `yongye_*`/fml/mixin/AT/基础设施名单里的服务、监听器、CFT 都可被当作外来清理：
  `YongyeGuard.sweepForeignServices`（外来服务席位）、`EventBusGate`（摘外来事件监听器）、
  `YongyeStasisLock`（摘外来 CFT/agent）等；模式切到 `shield`/`allreturn`（或 `core_coexist=off`）时这些清理
  才会生效。若在某次实验里看到它把我们“注销”，应检查那次 r300 的 `config/yongye_watch.cfg`
  （`core_coexist`、`intercept_core`、`intercept_javaagent`、`intercept_all_return`、`shield`）；
  默认配置（我们几次运行均为 `Core 共存模式开=不清`）不会做这件事。提供那次的 `client.stdout.log`
  或 `config/yongye_selfrescue.txt` 可进一步定位。
- 结论：**pig2 摘 r300 时确实出现了**（r300 自报登记位被摘并自行补回）；但**没有出现** r300 删除/注销我们
  模组；需要 r300 的反击清理生效，前提是它的配置进入 `core_coexist=off`/`shield`/`allreturn` 或触发长夜终锁。