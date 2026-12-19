---
name: star-sword
description: star_sword_mod 仓库的专用开发手册：源码地图、文档路由、构建验收与故障排查（Minecraft 1.20.1 / Forge 47.x）。在本仓库修改、调试、验证任何 Java/Mixin/native/策略/测试代码时使用。
whenToUse: 在本仓库内进行代码修改、构建、调试、测试，或需要定位某个子系统/类/契约时
---

# star-sword 项目开发手册

本技能是 [`AGENTS.md`](../../../AGENTS.md) 的操作版。仓库内路径均相对仓库根目录；本技能附带的文件在
`references/` 目录下。

## 开工三件事（低成本）

1. `git status --short`、`git log -1 --oneline`，确认工作树与基线；
2. 版本/依赖看 [`gradle.properties`](../../../gradle.properties)，不要猜当前版本；
3. 只按需读文档：目录与构建看 [`docs/workspace-map.md`](../../../docs/workspace-map.md)，
   现状/坑/缺口看 [`docs/handover-2.6.3.md`](../../../docs/handover-2.6.3.md) §5/§6/§8，
   主题索引看 [`docs/README.md`](../../../docs/README.md)。

随后用 `todo_write` 建需求清单；跨子系统或预计多轮的任务先 `create_goal`。

## 源码地图（包 → 职责 → 入口类）

主代码根：`src/main/java/cn/autoforged/star_sword_mod_1785589476/`。
逐文件用途索引见 [`docs/code-index.md`](../../../docs/code-index.md)（由 `tools/code-index.ps1` 生成）：先用关键词 grep 索引，再只读命中文件片段；不要整读索引或整个 `src/`。

| 包 | 职责 | 优先看 |
| --- | --- | --- |
| `entry/` | 最早进场、ModLauncher 服务、插件扫描、席位守卫、启动时序 | `EarlyEntryService`, `EntryActivation`, `PluginJarScanner`, `SeatGuardRuntime` |
| `mixin/` + `mixinmon/` | 平台类注入与注入自检/错误处理 | `MinecraftSetScreenMixin`, `ClientPacketListenerMixin`, `LivingEntityMixin`, `PlayerMixin`, `StarSwordMixinErrorHandler` |
| `helper/` | 攻击/血量/移除/读侧/防缴械等核心实现 | `KillHelper`, `AttackHealthWriter`, `EntityRemover`, `StarSwordAttack`, `AttackReadSide`, `SwordGuard`, `DeathTrapJudge` |
| `hijack/` | 权威血量、死亡/复活、受保护实体 | `hijack/authority/*`, `HealthDataItemProxy`, `HealthJudgement`, `PlayerDefense`, `ProtectedEntityWatchdog` |
| `discovery/` | 血量字段发现（差分、静态根、极性、写回） | `HealthDiffer`, `ObjectGraphWalker`, `PolarityClassifier`, `DiscoveryWriter` |
| `sever/` | 断根：静态根 BFS + 容器手术 | `SeverEngine`, `SeverScan`, `SeverSurgery`, `IdentitySweeper` |
| `dispatch/` | 定向处置、hollow、容器交换、native 命令桥 | `DispatchEngine`, `HollowPatcher`, `ContainerSwap`, `NativeCmdBridge` |
| `admission/` + `pluginguard/` | 第三档准入、白名单/黑名单、限流 | `AdmissionHold`, `AdmissionWhitelist`, `PluginGuardScanner` |
| `guard/` | P4 拦截面（事件闸门/字段/注入/JVMTI 锁/服务表/渲染/线程） | `EventGate`, `FieldWriteGuard`, `JvmtiLock`, `ServiceTableGuard`, `MixinHandlerEraser` |
| `policy/` + `policyeditor/` | 策略总表、解析、运行期、热加载；独立 Swing 编辑器 | `PolicyCatalog`, `PolicyResolver`, `PolicyRuntime`, `PolicyEditorMain` |
| `client/` | 客户端屏幕/HUD/热键/在场检测/状态写回、本地玩家身份与死亡载荷防护 | `FakeDeathScreenGuard`, `ManagedLocalPlayer`, `LocalPlayerIdentityGuard`, `DeathPacketGuard`, `ClientScreenBypass`, `LocalPlayerPresence` |
| `agent/` | 嵌入主 jar 的 Java agent、注入规则与混合通道 | `GuardTransformer`, `Rules`, `AgentHooks`, `MappingTable`, `NativeChannel`, `AgentInstrumentation`, `HybridChannelPolicy` |
| `networking/`、`event/`、`item/`、`entity/`、`datagen/` | Forge 接入面 | `ModForgeEvents`, `ModBusEvents`, `StarSwordItem`, `ModItems` |
| `selfguard/`, `watchdog/` | 身份/关键类自保护、运行期指纹、进程外看门狗启动器 | `PlayerIdentityGuard`, `ManagedServerPlayer`, `ObjectClassSwap`, `SelfGuard`, `GuardRuntime`, `SelfGuardRestorer`, `WatchdogLauncher` |
| `util/` | 字节码来源、血量字段解析、反射、影子字段 | `HealthFieldResolver`, `ReflectionHelper`, `BytecodeSource` |

其他目录：
- `agent/`、`attacker/`：嵌入式 agent 子项目、敌意 agent 测试夹具（不发布）。
- `mechanic-editor/`：独立 JDK 17 Swing 编辑器。
- `native/`：JVMTI agent、patch 工具、自测夹具；`tools/`：attach 器、离线测试、预览与真机脚本。
- `_research/`：本机调研（不在 git、体量大）；只有任务点名时才按具体路径读。
- 文档中的历史数字以代码为准；**V1 hollow 不可还原、`contested` 要如实显示**。

## 文档路由（按问题选一篇，不要全读）

| 问题 | 文档 |
| --- | --- |
| 当前状态、5 个坑、未完成缺口、工作方式 | [`docs/handover-2.6.3.md`](../../../docs/handover-2.6.3.md) |
| 目录职责、可删/不可删、构建发包 | [`docs/workspace-map.md`](../../../docs/workspace-map.md) |
| 构建命令与完整自测表 | [`README.md`](../../../README.md)「构建」「自测」 |
| 血量/死亡语义与分层防御 | [`docs/health-defense.md`](../../../docs/health-defense.md) |
| 攻击侧代码地图与契约 | [`docs/attack-handover.md`](../../../docs/attack-handover.md) |
| JVMTI / native 架构、自测、attach | [`docs/jvmti-native.md`](../../../docs/jvmti-native.md)、[`native/README.md`](../../../native/README.md) |
| 策略开关、三档、热加载、编辑器验收 | [`docs/policy.md`](../../../docs/policy.md) |
| 启动时序与进场层 | [`docs/boot-timing.md`](../../../docs/boot-timing.md) |
| 第三档准入制语义 | [`docs/learn.md`](../../../docs/learn.md) |
| 定向处置 / hollow / 容器交换 | [`docs/dispatch.md`](../../../docs/dispatch.md) |
| 看门狗 | [`docs/watchdog.md`](../../../docs/watchdog.md) |
| 客户端取证清单 | [`docs/client-evidence-checklist.md`](../../../docs/client-evidence-checklist.md) |
| 玩家对象身份守卫（服务端 ManagedServerPlayer / ObjectClassSwap；客户端本地玩家见新 reference） | [`docs/player-identity-guard.md`](../../../docs/player-identity-guard.md)、[`references/guards-and-coverage.md`](references/guards-and-coverage.md) |
| supersteve 对抗、覆盖与 P0-1/P0-2/P0-3 实施记录 | [`_research/07-其他模组拆解分析/supersteve/README.md`](../../../_research/07-其他模组拆解分析/supersteve/README.md)、[`07-覆盖与相互拦截静态分析.md`](../../../_research/07-其他模组拆解分析/supersteve/07-覆盖与相互拦截静态分析.md) |
| 视觉/渲染与预览 | [`docs/fx-visual.md`](../../../docs/fx-visual.md) |
| 底层实现说明（原 README 正文） | [`docs/design-notes.md`](../../../docs/design-notes.md) |

## 构建与验证（要点）

使用标准入口，完整清单见 `references/verification.md`：

```powershell
# 只验编译（改到 agent 模块/共享 agent 入口时同时编 :agent:compileJava）
.\gradlew.bat compileJava :agent:compileJava -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline
# 可安装产物（必须 reobf）；native DLL 有改动或要指定内嵌版本时加 -PssNativeLib=<绝对路径>
.\gradlew.bat jar reobfJar -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline
# 自动选 JDK 17 的包装
.\build.ps1 clean build
```

- 固定 **JDK 17**；直接调 `gradlew` 前先设好 `JAVA_HOME`，或走 `build.ps1`。
- 离线编译三个参数（`-x createMinecraftArtifacts`、`-I gradle\offline-pins.gradle`、`--offline`）不能省。
- 不得用 `javac` + 手工 `jar` 绕过标准构建；标准命令失败就按真实报错修或报告。
- 自测类目录存在历史差异；先 `Test-Path`/检查 classpath，缺类再按 docs 里的 `javac` 命令行编译。
- 改动后至少：编译 + 相关离线测试；发布用 `distJar`；真机脚本默认路径要替换成本机路径。

## 实现约定

- 单一事实来源：写血量 `helper/AttackHealthWriter`；移除 `helper/EntityRemover`；攻击路由 `helper/StarSwordAttack`；
  开关/默认值 `policy/PolicyCatalog`（`PolicyResolver`/`PolicyRuntime` 消费它）。先复用，别新开平行通道。
- 新增/修改策略开关：同步 `PolicyCatalog` 的 id/默认值/档位映射，并按 [`docs/policy.md`](../../../docs/policy.md) 的默认值断言与测试更新。
- 新增/修改 Mixin：同步 mixin JSON/配置与 `mixinmon/` 自检；跑 `MixinCoverageTest`；目标方法签名以映射/反编译源码为准。
- 新增/修改 `Managed*` 身份类（`ManagedServerPlayer` / `ManagedLocalPlayer` 等）：只要声明了 `getHealth`/`isDeadOrDying`，同步 `agent/.../Rules`、`GuardTransformer.defaultTargets()`、`MappingTable` 的 SRG 表，并跑 `ManagedIdentityRulesTest`、`AgentBundleTest`、`MappingTableTest`；否则规则在 reobf 生产环境会静默跳过。
- 自保护/运行期指纹：不要只给 `SelfGuard` 清册加类名（classpath 资源字节抓不到运行期 retransform）；需要同时确认 `RuntimeDigestSource`/nativecmd `classdigest` 可用，接入 `SelfGuardRuntimeDigestTest` 与 nativecmd 自测。agent 负责恢复的类（如 `ManagedServerPlayer`）不要从 `AGENT_OWNED_CLASSES` 移除，SelfGuard restore 会撤掉 agent 注入。
- 客户端假死亡屏/0 血：识别按 UI 语义（`deathScreen.*` 标题/按钮）而非对手类名；对象头恢复在 `LocalPlayerIdentityGuard`，重复死亡载荷由 `DeathPacketGuard` 按 `channel+id` 自动学习。不要硬编码对手 channel/类名；第一次 ForceGui 的即时修复与后续丢弃边界见 `references/guards-and-coverage.md`。
- 改动 native C：按 `native/README.md` 用本机 MinGW 脚本（`native\starsword_jvmti\build-mingw.ps1 -BuildDir <目录>` 或工具链脚本）重建，跑 `selfcheck.ps1` 与对应 `run-*-selftest.ps1`；
  `build-win.ps1` 是 MSVC-only，本机不可用。改动后核对 PE 头与打包 jar 内 DLL SHA-256。
- 只读原则：不修改其他模组的磁盘 jar；运行期处置仅限本进程；策略/状态文件只写既定 `config/star_sword/` 位置。
- 多代理：共享文件只有 lead 改；子代理只改自己认领的文件。

## 遇到失败时

先看 `references/troubleshooting.md` 的症状表，再按 [`AGENTS.md`](../../../AGENTS.md) §4 的“难题处理协议”走：
读原始错误 → 本地证据 → 至少 3 个不同方案（优先等价实现）→ 仍无解才带证据向用户报告。
**不得以“复杂/风险”为由悄悄降级、留 TODO 或缩范围。** 只有用户明确批准才能改验收标准。

## 技能内参考

- [`references/verification.md`](references/verification.md)：构建、测试矩阵、证据清单。
- [`references/troubleshooting.md`](references/troubleshooting.md)：症状 → 原因 → 处理。
- [`references/guards-and-coverage.md`](references/guards-and-coverage.md)：supersteve 覆盖顺序、Managed 身份类、SelfGuard 运行期指纹、客户端假死亡屏与自动丢包载荷的边界和验证命令。
