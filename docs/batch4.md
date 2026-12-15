# 批次 4：接线、观测语义与绕过面

> 适用版本：2.6.3（2026-12-15 批次 4）。默认档位全部未变：
> `attachguard=block`、`jvmtilock.mode=error`、`injectguard=deny` 仍是独立基线；
> `exitblock=log`、`tier=1`、`libguard/mixinguard/renderguard/fieldguard/serviceGuard=report`、
> `threadguard=off`。本批只补生产调用点、计数、日志、证据与可解释字段。

## 1. 4-0a attachguard 启动窗口（ready-pending）

- **窗口成因**：`-agentpath`/T-1 helper 先装 native agent，此时 Java 侧还没有 trust/sskey；
  native 以 `audit` 武装等 `config/star_sword/.attachguard-ready`，Java agent 就绪后写文件
  并把 native 提升为 `block`。
- **本批收紧（不改默认，不破坏自身信任引导）**：
  - ready-pending 窗口内只放行我方 Java agent 引导（文件名 `star_sword_agent*.jar` 或 T-1 放出的
    `config/star_sword/early/agent/<sha>/star_sword_agent.jar`），**其它外部 attach 直接返回拒绝**
    （`attachguard.pending.blocked`）；我方引导放行记 `attachguard.pending.bootstrap.allow`。
  - `READY_WAIT_MS` 由 `300000` 缩短为 `30000`（EntryEarlyAttach 主/早两份）。
  - 窗口、耗时与原因始终可见：`attachguard.ready.pending ... waitMs=... window=open`、
    `attachguard.promoted ... window=pending->block tookMs=...`、
    `attachguard.degraded reason=ready-timeout waited=... waitMs=... window=closed`。
  - `attachguard.status` 新增字段：`state=running|pending|exited`、`peak=block|...`、`peakArmed=0|1`、
    `waitMs=`、`waitedMs=`、`window=open|closed`；`AgentStatus` 的 attachguard 行追加
    `[window=.. waitedMs=../waitMs=.. state=.. peak=..]`。
- **仍保留的 fail-open（有明确理由）**：ready-pending 之外，若 block 自检失败或超时仍会保持
  `audit`（否则会误拒自己人）；每次降级都有 `attachguard.degraded/unavailable` 日志与
  `reason=` 状态，且窗口内已由上面的细化判据收紧。默认基线没有因此"形同虚设"。

## 2. 4-0b early companion 分发

- 主 jar 仍内嵌 `/early/star_sword_early.jar`，首次启动仅放主 jar 时走运行期 attach
  (`entry.fallback`)，并在 mods/ 自部署 companion；**下次启动**才由 ITS 早进场。
- 首次/更新部署现在总是显式提示（`System.out` + `logs/star_sword_entry.log`）：
  `entry.companion.deploy action=installed|updated ... 本次启动=fallback/runtime-attach
  下次启动=early-ITS-active 提示=请重启游戏使其生效`；并记录系统属性
  `star_sword.entry.companion=installed-next-launch|updated-next-launch|present`。
- 开发/验证双 jar 包：`.\gradlew.bat devDualJar ...` 产出 `build/dev-dual/`（主 reobf jar +
  `star_sword_early.jar` + `README.txt`），**不触碰 `dist/`、不改版本号**。
- 发布包是否随包提供第二个 jar 需用户确认（本批未改 `dist/`）。建议方案：发布说明同时提供
  `star_sword_early.jar`，与主 jar 一起放入 mods/ 可首启即早进场；只放主 jar 也能在下次启动生效。

## 3. 4-0c 加载期退出诊断

- 新增 `entry/StartupDiagnostics`：mod 构造开始即安装退出钩子，始终写
  `logs/star_sword_entry.log`：`mod.phase name=mod-construct-start|...` 与
  `jvm.shutdown.start pid=... phase=... entry=... selected=... prestart=... fallback=... companion=...`。
- `EntryEarlyAttach` 重复预启动记 `entry.prestart.duplicate`；`EntryActivation` 重复进场记
  `entry.activate.duplicate tag=... previous=...`；`EarlyCompanionDeployer` 重复部署记
  `entry.companion.deploy.duplicate`。这些诊断不依赖 ModLog 开关。

## 4. 4-1 F4/F6/F7 生产接线与 F2 enforce

- `guard/GuardProbe` 由 `GuardService` 每 5s 调用（`GuardProbe.tick()`）：
  - F6 字段：`FieldWriteGuard.analyze` 扫 mods/ 下未受信任 jar 的已加载类（每 tick 最多 24 个，游标轮转），
    有未授权写入时发 `fieldguard.report`；
  - F4 Mixin：`MixinHandlerEraser.verify/transform`（report 只计数）扫同类，发 `mixinguard.report`；
  - F6 线程：只对"栈里没有平台/我方帧、且有 mods/ 未受信任 jar 帧"的线程调用 `ThreadGuard.evaluate`，
    `threadguard` 默认仍 `off`；
  - F7 渲染：`RenderGuard.evaluateAll`；另有 `client/RenderGuardProbe` 在客户端 tick 采样
    `Minecraft.getWindow()` 与 `getMainRenderTarget()` 对象身份（只报告，不改对象/不清屏；
    enforce 的 Java 可见层边界记 `renderguard.enforce.readonly`）。
- F6 lib：`NativeChannel.bundledLibrary` 提取内嵌 DLL 后调用 `LibGuard.check`（默认 report，
  `deny` 时拒绝加载并记日志）。
- F2 enforce：新增 `guard/ServiceTableAdapter`，`serviceGuard=enforce` 时反射从 ModLauncher
  `Launcher.transformationServicesHandler.serviceLookup` 与 `launchPlugins.plugins` 摘除未授权条目，
  记 `service.enforce.removed` / `service.enforce.adapter.fail`；边界：已注册进 `TransformStore`
  的转换链不会撤销。默认 `report` 不调用适配器。
- **计数落盘**：`GuardService` 把完整状态写入 `logs/star_sword_guards.status`（始终写，不依赖
  ModLog 开关），内容含 `probe={...}` 与 `serviceEnforceRemoved=N`。

## 5. 4-2 injectguard 路径规范化

- `GuardSupport` 新增 `normalizeModulePath`、`isReliablePath`/`pathConfidence`、`extension`、
  `looksLikeNativeModule`；`isUnderMods` 改为规范化后按路径段 `mods` 判断，支持长路径前缀
  `\\?\`/`\\?\UNC\`、引号、`file:` URL、`%20`、大小写与混合分隔符。
- `InjectGuard.classify`：乱码/不可靠路径、Java 类带 `.dll/.exe`、含 mods 段但不可靠的路径
  不再被误判为 OUT_OF_SCOPE，进入 REPORT/DENY；非 mods 原生模块维持更严格行为。
- 事件与 `Decision.reason` 带 `criterion/reason/path/raw/ext/kind/module/reliable` 可定位字段；
  计数新增 `outofscope.not-under-mods`、`exempt.*` 等细分（旧键保留）。`status()` 末尾追加
  `outofscopeDetail=`、`exemptDetail=`、`lastReason=`。

## 6. 4-3 状态文件退出语义

- `attachguard.status`：新增 `state=exited`（`ss_attachguard_disarm` 后）、`peak=`、`peakArmed=`、
  `waitMs=`、`waitedMs=`、`window=`；运行期峰值与退出末态分开保留。
- `guards-native.status`：两行均追加 `state=running|exited`、`peakNative=`、`peakCalls=`、
  `peakHooks=`；`ss_guardhooks_disarm` 写末态前保留峰值。
- `star_sword.heartbeat`：新增 `peakTicks=`，并保留既有 `state=running|stopped`。
- 4-4 相关：`ChannelMonitor` 新增 `modStarted` 判据；server tick 前 mod 通道按 pending 处理，
  不写 `critical.txt`、不写 `mod=dead`。

## 7. 4-4 attribution 与 critical 时机

- `StartupIntegrity.verdict`：`attribution.available()==false`、`total<=0` 一律 `UNKNOWN`，不再把
  空快照（total=0/unknown=0）输出为 CLEAN；`attribution.snapshot` 日志追加
  `state=incomplete|complete`。
- `ChannelMonitor`：mod 通道在 server tick 前为 pending，全死也不进入 CRITICAL、不落盘
  `mod=dead`；进入 tick 后恢复原判据。

## 8. 4-5 ModLog 开关

- 生产默认仍静默。显式打开：`-Dstar_sword.log=true`（或 `1/yes/on`）；显式关闭：
  `-Dstar_sword.log=false`。打开后写控制台/`latest.log`（logger `StarSword`）与
  `logs/star_sword_mod_1785589476.log`（相对游戏工作目录）；开发运行默认已打开。
- agent/helper 通过 `star_sword.log.active` 同步同一决定。

## 9. 4-6 dispatch 条件链

- `DispatchPolicy.Danger.blockedBy` 统一给出互斥条件 id（`switches-off`、`no-permission`、
  `not-sneaking`、`player-target`、`protected-entity`、`platform-class`、`self-class`、
  `unknown-class`、`stale-target`、`session-cap`、`class-window`、`no-server-level`、
  `no-player`、`plan-empty`）；`maybeDangerousDispatch` 每个 early return 都带
  `blockedBy=<id>`，开关全关时 40t 限频记 `dispatch.auto.blocked blockedBy=switches-off`。
- `attack_remove_including_players`：在 `clear_remove` 同时开启且该玩家开关为真时，
  清场移除纳入玩家（仍不做归零/反射清零，走既有 KillLockProfile/EntityRemover/LootHelper 路径）；
  关闭时玩家保持只 AoE 伤害。`StarSwordAttack` 与 `EntitySearchHelper` 共用 `clearTarget`，
  `KillLockProfile.removalBlockedBy` 为唯一规则（`clear-remove-off` / `player-remove-off`）。

## 10. 4-7 pluginguard / attachguard fail-open

- `PluginGuardDispatch.run`：`neutralize` 但策略 targets 为空时显式告警
  `pluginguard.batch warn reason=no-policy-targets requested=neutralize action=fallback-report`
  并回落 report（只出计划、不写字节）。
- attachguard 的 fail-open 见 §1：窗口内已收紧，降级逐条有日志与 `reason=` 状态。

## 11. 4-8 methodcancel spec stale

- `methodcancel.spec.stale class=... method=... expected=<spec sha> actual=<actual|none>
  reason=<sha-mismatch|baseline-reason> [action=skip]`；
  sha 不符两处（已加载/加载期）与 `S3Baseline.acquire` 失败都输出，保留原 `methodcancel.skip` 行。
- spec 无 `source=` 字段时，未加载类无法区分"稍后加载"与"jar 缺失/被禁用"：当前只输出
  `methodcancel.spec.pending ... action=wait`，不误报 stale。是否扩展可选 `source=` 字段待用户确认。

## 12. 离线/真机验证结果（2026-12-16）

- 编译：`compileJava :agent:compileJava`（离线三参数）`BUILD SUCCESSFUL`。
- 离线测试（PASS）：
  - `Batch4WiringTest` 27/27；`Batch4InjectGuardPathTest` 89/89；
    `Batch4DispatchBlockedByTest` 77/77；`Batch4MethodCancelStaleTest` 29/29；
    `StartupIntegrityTest` 41/41；
    `P4NativeGuardTest` 107/107；`MechanicDangerousTest` 111/111；
    `PolicyCoreTest` 584/584；`PluginGuardTest` 111/111；`WhitelistDecouplingTest` 11/11。
  - `java -jar build/libs/star_sword_mod-2.6.3.jar --self-test`：210/210。
- native：`build-mingw.ps1` 产出 `native/starsword_jvmti/build-batch4/starsword_jvmti.dll`
  （491,877 B / sha256 `fcbdbb96fbbaca57dfd6a054228cea017e32c1a7c5027c03466941b4474db538`）；
  `build/libs/star_sword_mod-2.6.3.jar` 内嵌 DLL 哈希一致；
  `selfcheck.ps1` 648 OK、`check-defaults.ps1` 53 OK、
  `run-attachguard-selftest.ps1` 101 OK（含 case m 窗口内外部 attach 被拒 + 日志字段、
  bootstrap 路径放行）。
- 发布包/版本：`dist/` 未改、版本号未改、未打 tag。
- 真机 Forge 客户端（HMCL 1.20.1-Forge 47.4.23，`tools/mc-client-verify.ps1 -Scenario custom`，
  `-ModJar build/libs/star_sword_mod-2.6.3.jar`，`-Dstar_sword.log=true` 由 launch.bat 自带）：
  - 证据目录 `build/client-run/batch4-client2`（进入世界 + overlaySeen、CLIENT ALIVE）与
    `build/client-run/batch4-client3`（主菜单存活 101s、overlaySeen、无 crash）；
  - `logs/star_sword_guards.status`：`ticks=16 render={renderguard mode=report registered=2
    hooked=0 clean=150}`、`lib={libguard ... checked=1 self=1}`、`probe ticks=16`
    （F7 生产探针真实运行；report 计数已落盘）；
  - `logs/star_sword_mod_1785589476.log` 存在并持续写入（发布包 + `-Dstar_sword.log=true`）；
  - `logs/star_sword_entry.log`：`mod.phase`、`entry.companion.deploy action=installed ...
    本次启动=fallback/runtime-attach 下次启动=early-ITS-active`（首次启动提示）；
  - `logs/attachguard.status`：`mode=block ... state=running peak=block peakArmed=1
    waitMs=10000 waitedMs=2515 window=closed`；native 日志
    `attachguard.ready.pending ... window=open policy=pending-tightened` →
    `attachguard.pending.bootstrap.allow path=".../star_sword_agent....jar"` →
    `attachguard.promoted ... window=pending->block tookMs=2515`（自身信任引导未被收紧破坏）；
  - `logs/guards-native.status`：`state=running peakNative=installed peakCalls=...`
    与 `peakHooks=12`；`logs/star_sword.heartbeat` 含 `peakTicks=` 与 `state=running`。
  - `batch4-client2` 中出现一次 `SELF-RESTART detected`（新 game pid），未复现批次 4-0c 的
    "加载期无 crash 退出"；`batch4-client3` 的 summary 因未进入世界标记
    `MC CLIENT VERIFY INCOMPLETE`，但客户端真实启动、存活、overlay 回调与 F7 计数均已取证。

## 13. 离线验证入口（批次 4）

```powershell
.\gradlew.bat compileJava :agent:compileJava -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline
javac -encoding UTF-8 -d build\batch4-main-test -cp "build\classes\java\main" `
  tools\Batch4WiringTest.java tools\Batch4InjectGuardPathTest.java tools\Batch4DispatchBlockedByTest.java
java -cp "build\classes\java\main;build\batch4-main-test" Batch4WiringTest
java -cp "build\classes\java\main;build\batch4-main-test" Batch4InjectGuardPathTest
java -cp "build\classes\java\main;build\batch4-main-test" Batch4DispatchBlockedByTest
# agent 侧测试需 javassist（agent/build/libs 或 gradle 缓存）
java -cp "agent\build\classes\java\main;<javassist.jar>;build\batch4-agent-test" Batch4MethodCancelStaleTest
java -cp "agent\build\classes\java\main;build\batch4-agent-test" StartupIntegrityTest
```
