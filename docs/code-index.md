# 代码索引（逐文件用途）

> 自动生成，**请勿手改**；由 `tools/code-index.ps1` 扫描各源码根目录下的文件头部注释生成。
> 仅用于**定位入口**：先用关键词 grep 本文件，再按相对路径只读命中的源码片段；完整语义以源码为准。不要为了“了解全貌”整读本文件或整个 `src/`。
> 重新生成（仓库根目录）：`powershell -NoProfile -ExecutionPolicy Bypass -File tools\code-index.ps1`（PowerShell 7 可用 `pwsh -NoProfile -File tools\code-index.ps1`）。
> 范围：`src/main/java`、`src/test/java`、`agent/src`、`mechanic-editor/src`、`attacker/src`、`tools/jvmti-attach/src` 的 Java 文件，以及 `native/` 的 C/C++/Java 文件；排除第三方 `native/minhook/`、构建产物与生成代码。
> 共 462 个文件（无头部注释 7 个）；生成日期：2026-12-15。

## 主模组 `src/main/java`（303 个文件）

| 文件（相对本节根目录） | 用途（文件头部注释首行） |
| --- | --- |
| `cn/autoforged/star_sword_mod_1785589476/admission/AdmissionExecutor.java` | P3 向量执行器：按 AdmissionVector#executionOrder() 逐个执行， 单个向量失败只记录并继续，绝不让一个坏动作吞掉后面的向量。 |
| `cn/autoforged/star_sword_mod_1785589476/admission/AdmissionHold.java` | P3 准入持有表（进程内持久）：被拒绝 jar 的类在这里登记， ClassFileLoadHook 侧只需问 #isHeld(String) 就能“不加载/不生效”。 |
| `cn/autoforged/star_sword_mod_1785589476/admission/AdmissionNativeHold.java` | 3-4：把 AdmissionHold 里 V1（全类 hollow）持有的类同步给 native CFLH。 |
| `cn/autoforged/star_sword_mod_1785589476/admission/AdmissionPlan.java` | 一个未授权 jar 的向量计划：类名清单 + 每个向量要碰的目标。 |
| `cn/autoforged/star_sword_mod_1785589476/admission/AdmissionPolicy.java` | P3 准入策略：只回答“现在该不该动手”，不执行任何向量。 |
| `cn/autoforged/star_sword_mod_1785589476/admission/AdmissionRateLimiter.java` | P3 准入限速：#MAX_PER_WINDOW 个 jar / #WINDOW_MSms， 整会话最多 #MAX_PER_SESSION 个。 |
| `cn/autoforged/star_sword_mod_1785589476/admission/AdmissionRecord.java` | 一个 jar 的准入档案：扫描事实 + 计划 + 已执行的向量。 |
| `cn/autoforged/star_sword_mod_1785589476/admission/AdmissionRuntime.java` | P3 准入运行时：daemon 调度 + 扫描 + 限速 + 执行 + trust 撤销 + 状态行。 |
| `cn/autoforged/star_sword_mod_1785589476/admission/AdmissionScanner.java` | P3 准入扫描器：扫描 mods/、算哈希、判白名单、列类名、生成向量计划。 |
| `cn/autoforged/star_sword_mod_1785589476/admission/AdmissionState.java` | P3 准入制四态：off / scan / enforced / contested。 |
| `cn/autoforged/star_sword_mod_1785589476/admission/AdmissionVector.java` | P3 第三档准入制的全向量表（唯一来源）。 |
| `cn/autoforged/star_sword_mod_1785589476/admission/AdmissionWhitelist.java` | P3 准入白名单（W1/W2/W3 + E7 边界）。 |
| `cn/autoforged/star_sword_mod_1785589476/admission/ReflectiveVectorAction.java` | 默认向量动作（反射调用既有 API）。 |
| `cn/autoforged/star_sword_mod_1785589476/admission/TrapScreenSink.java` | V6 trap 屏回调：准入执行器只负责“点名”，真正把窗口/按键入口标成 trap 的代码在客户端层（client.TrapScreenRegistry 等）。 |
| `cn/autoforged/star_sword_mod_1785589476/agent/AgentConfig.java` | Agent 通道开关的配置文件读取层（纯 JDK，不依赖 Minecraft/Forge/日志实现）。 |
| `cn/autoforged/star_sword_mod_1785589476/agent/AgentConfigSelfTest.java` | AgentConfig 的离线自测（纯 JDK，不启动游戏、不需要 MC/Forge/日志实现）。 |
| `cn/autoforged/star_sword_mod_1785589476/agent/AgentHooks.java` | Bridge between the self-attaching agent and the mod's defence layer. |
| `cn/autoforged/star_sword_mod_1785589476/agent/AgentInstrumentation.java` | agent → 模组侧的运行期类枚举桥接：把 agent 手里的 java.lang.instrument.Instrumentation 接到模组这一侧，让 cn.autoforged.star_sword_mod_1785589476.discovery.LoadedClassProvider 能拿到 "当前 JVM 已加载的类清单"，P2 静态根... |
| `cn/autoforged/star_sword_mod_1785589476/agent/ForceDieTest.java` | Development-only hook: walks a live ServerPlayer through the whole death / removal pipeline once, so the agent-injected gates there can actually be observed. |
| `cn/autoforged/star_sword_mod_1785589476/agent/HybridChannelPolicy.java` | "native + java 钩子"混合通道的纯决策逻辑（纯 JDK，不依赖 Minecraft/Forge/日志实现）。 |
| `cn/autoforged/star_sword_mod_1785589476/agent/HybridChannelSelfTest.java` | 混合通道（native + java 钩子）决策逻辑的离线自测（纯 JDK，不启动游戏、不需要 MC/Forge）。 |
| `cn/autoforged/star_sword_mod_1785589476/agent/NativeChannel.java` | 模组侧的"方法层通道"选择与原生库定位（纯 JDK，不依赖 Minecraft）。 |
| `cn/autoforged/star_sword_mod_1785589476/agent/NativeLibExtractionSelfTest.java` | 离线自测：NativeChannel 的"jar 内嵌原生库自提取"逻辑（纯 JDK，不启动游戏、不需要真实 DLL）。 |
| `cn/autoforged/star_sword_mod_1785589476/agent/PocAgentBootstrap.java` | Installs the method-layer channel (java agent or native JVMTI agent). |
| `cn/autoforged/star_sword_mod_1785589476/client/AnomalyNoticeScreen.java` | 同一会话假死亡屏出现 ≥3 次后，改为显示的我方自有普通屏。 |
| `cn/autoforged/star_sword_mod_1785589476/client/AntiDisarmClientState.java` | 客户端本地防缴械状态：开关 + 剑备份，来自服务端的 SyncAntiDisarmPacket。 |
| `cn/autoforged/star_sword_mod_1785589476/client/ClientGuardSentinel.java` | 我方监听存活探针：每客户端 tick 写一次时间戳。 |
| `cn/autoforged/star_sword_mod_1785589476/client/ClientGuardThreads.java` | 我方关键线程 + 监听自愈（只操作我方类）。 |
| `cn/autoforged/star_sword_mod_1785589476/client/ClientMechanicPresets.java` | 启动面板的「预设」：进服之前玩家在标题界面调好的开关与数值。 |
| `cn/autoforged/star_sword_mod_1785589476/client/ClientMechanicState.java` | 客户端缓存的机制开关权威快照（来自 MechanicSnapshotPacket）。 |
| `cn/autoforged/star_sword_mod_1785589476/client/ClientScreenBypass.java` | 不经过 Minecraft.setScreen 的硬关屏（panic 与假死亡屏共用）。 |
| `cn/autoforged/star_sword_mod_1785589476/client/ClientTitleMemory.java` | 启动时记住原始窗口标题，panic/关屏时恢复。 |
| `cn/autoforged/star_sword_mod_1785589476/client/CommandDescHelper.java` | 命令中文说明工具：指令用途文本统一从语言文件读取（确保中文本地化）， 并为命令参数名提供中文对照，用于生成“参数说明 / 用法提示”。 |
| `cn/autoforged/star_sword_mod_1785589476/client/CommandPanelStore.java` | 命令面板的本地状态：已执行命令历史（最多缓存 20 条，最新在前）与锁定快捷命令。 |
| `cn/autoforged/star_sword_mod_1785589476/client/ExitBlockTakeover.java` | exitblock 的"关停接管"：只在窗口关闭/退出路径上，把被中和的 Runtime.halt 补成一次干净的关停（保存世界 → 停集成服务器 → 正常退出）。 |
| `cn/autoforged/star_sword_mod_1785589476/client/FakeDeathScreenGuard.java` | 客户端保证层：假死亡屏判定 + 归因 + 反击（名字无关）。 |
| `cn/autoforged/star_sword_mod_1785589476/client/FakeDeathScreenHud.java` | P1-C HUD：停用 AnomalyNoticeScreen 的 setScreen 路径，改在 RenderGuiEvent.Post 画 3 秒淡出提示 + 计数。 |
| `cn/autoforged/star_sword_mod_1785589476/client/gui/CommandPanelScreen.java` | 星辉剑命令面板：命令输入 + 中文功能描述 / 用法提示 + 历史记录 + 随机快捷根命令。 |
| `cn/autoforged/star_sword_mod_1785589476/client/gui/CommandTreeScreen.java` | “更多”二级界面：按原版 TAB 补全的顺序（指令树的子节点顺序）以层级结构展示所有可用指令。 |
| `cn/autoforged/star_sword_mod_1785589476/client/gui/MechanicPanelScreen.java` | 星辉剑机制面板：一张独立的白底小卡片（HMCL 风格）。 |
| `cn/autoforged/star_sword_mod_1785589476/client/HotkeyCheckpoints.java` | P1-C 外部热键 5 检查点。 |
| `cn/autoforged/star_sword_mod_1785589476/client/HotkeyLauncher.java` | OS 级热键进程的启动器（C 段）。 |
| `cn/autoforged/star_sword_mod_1785589476/client/LocalPlayerPresence.java` | E5-3：本地玩家存在性兜底（客户端）：本地实体被移除/替换时把它挂回客户端世界并回写最后快照。 |
| `cn/autoforged/star_sword_mod_1785589476/client/LocalPlayerPresenceLogic.java` | E5-2：本地玩家存在性兜底决策（纯逻辑，不含 Minecraft 类型，可离线验证）。 |
| `cn/autoforged/star_sword_mod_1785589476/client/MechanicStateWriter.java` | 游戏 -> 独立编辑器的心跳/状态回写（「游戏到底在不在、预设到底生效没有」的唯一证据）。 |
| `cn/autoforged/star_sword_mod_1785589476/client/ModClientForgeEvents.java` | 客户端不再需要单独“安装防御织入”：原 ByteBuddy PlayerDefenseHijack 已移除， 防御改由 Mixin（LivingEntityMixin/EntityIsRemovedMixin/PlayerMixin/ ServerPlayerMixin）在类加载期对所有端统一生效，物理服务端与客户端一致。 |
| `cn/autoforged/star_sword_mod_1785589476/client/ModKeybinds.java` | 星辉剑命令面板的键位绑定：默认 H，可在游戏键位设置中更换。 |
| `cn/autoforged/star_sword_mod_1785589476/client/NativeDeathScreenBridge.java` | native A2 守卫的输入桥。 |
| `cn/autoforged/star_sword_mod_1785589476/client/PanicKey.java` | panic 通道：默认 RIGHT_SHIFT + RIGHT_CTRL + F9（可配，公开写进 README）。 |
| `cn/autoforged/star_sword_mod_1785589476/client/RemovalPacketFilter.java` | E5-1：实体移除包过滤（纯逻辑，不含 Minecraft 类型，可离线验证）。 |
| `cn/autoforged/star_sword_mod_1785589476/client/render/BlackHoleCard.java` | 星辉剑介绍框：右侧放一颗"进阶档"黑洞，左侧是原来的彩色文字。 |
| `cn/autoforged/star_sword_mod_1785589476/client/render/cosmic/CosmicEvents.java` | 每帧把玩家朝向喂给 cosmic 着色器。 |
| `cn/autoforged/star_sword_mod_1785589476/client/render/cosmic/CosmicModel.java` | 星辉剑的宇宙着色模型包装器。 |
| `cn/autoforged/star_sword_mod_1785589476/client/render/cosmic/CosmicRenderTypes.java` | 星辉剑专用的 RenderType：只把着色器换成 cosmic，其余状态照抄原版物品。 |
| `cn/autoforged/star_sword_mod_1785589476/client/render/cosmic/CosmicShaders.java` | 星辉剑"球面星空"着色器的注册与 uniform 更新。 |
| `cn/autoforged/star_sword_mod_1785589476/client/render/FxDraw.java` | 界面上画"加色/半透明四边形"的最小工具。 |
| `cn/autoforged/star_sword_mod_1785589476/client/render/LensField.java` | 黑洞背后的深空照片 + 伪引力透镜。 |
| `cn/autoforged/star_sword_mod_1785589476/client/render/lightning/ColoredLightningRenderer.java` | 彩色闪电渲染器：几何完全沿用 LightningBoltRenderer，只给**本模组生成的**闪电换顶点色， 并按触发方式取不同色系。 |
| `cn/autoforged/star_sword_mod_1785589476/client/render/lightning/LightningFx.java` | 把 EntityType.LIGHTNING_BOLT 的渲染器换成 ColoredLightningRenderer。 |
| `cn/autoforged/star_sword_mod_1785589476/client/render/lightning/LightningTintBufferSource.java` | 鎶婂師鐗堥棯鐢电殑椤剁偣鑹叉崲鎴愬僵鑹诧紝鍏朵綑涓€寰嬪師鏍疯浆鍙戙€? * 涓轰粈涔堝寘涓€灞傝€屼笉鏄鍒?LightningBoltRenderer锛氶棯鐢电殑鍑犱綍鏄竴娈? * 甯﹂殢鏈哄亸绉荤殑閿娇鍥涜竟褰紝鍘熺増 render() 閲屾湁 4 灞備寒搴?脳 3 娈靛垎鍙夈€? * 鍗佸嚑涓瓟鏁般€傚鍒讳竴浠藉氨绛変簬鎶婅繖娈靛嚑... |
| `cn/autoforged/star_sword_mod_1785589476/client/render/lightning/StarBoltProjectileRenderer.java` | 投射物的渲染器：什么都不画，并且关掉影子。 |
| `cn/autoforged/star_sword_mod_1785589476/client/render/NebulaField.java` | 会流动的星云：一张在 CPU 上逐帧重算、再上传成动态纹理的贴图。 |
| `cn/autoforged/star_sword_mod_1785589476/client/TrapScreenRegistry.java` | P1-B trap 集合：运行时类名 → 到期 tick 与计数。 |
| `cn/autoforged/star_sword_mod_1785589476/datagen/DataGenerators.java` | （无头部注释） |
| `cn/autoforged/star_sword_mod_1785589476/datagen/ModItemModelProvider.java` | （无头部注释） |
| `cn/autoforged/star_sword_mod_1785589476/discovery/DiscoveryOptions.java` | 发现器的开关表（独立于 AttackOptions，避免和攻击侧那张表互相覆盖）。 |
| `cn/autoforged/star_sword_mod_1785589476/discovery/DiscoveryReport.java` | 把 P1 差分定位的候选列表渲染成人可读的多行报告，并负责打到 ModLog。 |
| `cn/autoforged/star_sword_mod_1785589476/discovery/DiscoveryWriter.java` | P4：把发现结果接进写入路径（"本体不在实体上"时的唯一写入入口）。 |
| `cn/autoforged/star_sword_mod_1785589476/discovery/FieldSnapshot.java` | 某个 LivingEntity 在某一瞬间的全部 float/double 实例字段快照。 |
| `cn/autoforged/star_sword_mod_1785589476/discovery/FieldUsageAnalyzer.java` | 只读的字节码字段用法分析器：回答"这个 float/double 字段在本类体系里被谁读、被谁写、 和哪些常量比较过、哪些方法在比较之后进了死亡流程"。 |
| `cn/autoforged/star_sword_mod_1785589476/discovery/HealthCandidate.java` | 一个"候选血量字段"及其证据。 |
| `cn/autoforged/star_sword_mod_1785589476/discovery/HealthDiffer.java` | P1 差分定位：不依赖字段名，用"施加一次已知伤害 → 比对前后所有 float/double 字段"找出 "哪个字段是血量"。 |
| `cn/autoforged/star_sword_mod_1785589476/discovery/LoadedClassProvider.java` | "运行期已加载类清单"的能力探测与优雅降级入口。 |
| `cn/autoforged/star_sword_mod_1785589476/discovery/ObjectGraphWalker.java` | 从任意对象出发的只读对象图遍历器：做受限 BFS，收集图中所有 float/double 字段的 ValueHandle（每个句柄带一条人可读的路径 origin）。 |
| `cn/autoforged/star_sword_mod_1785589476/discovery/PolarityClassifier.java` | 把 FieldUsageAnalyzer 的字节码事实翻译成 HealthCandidate（语义类型 + 数值方向 + 证据）。 |
| `cn/autoforged/star_sword_mod_1785589476/discovery/StaticRootWalker.java` | P2 静态根扩散：在模组类的静态字段里找"隐藏状态容器"，再交给 ObjectGraphWalker 展开成 ValueHandle 列表。 |
| `cn/autoforged/star_sword_mod_1785589476/discovery/ValueHandle.java` | 一个"血量/伤害字段"的值句柄：任意持有者 + 一个 float/double 字段。 |
| `cn/autoforged/star_sword_mod_1785589476/dispatch/ContainerSwap.java` | B4 容器重建：只做两类最可控的共享容器。 |
| `cn/autoforged/star_sword_mod_1785589476/dispatch/DispatchCommand.java` | /starsword dispatch ...：管理员定向处置入口。 |
| `cn/autoforged/star_sword_mod_1785589476/dispatch/DispatchEngine.java` | dispatch 执行队列：只在 server 主线程推进，每 tick 有类预算。 |
| `cn/autoforged/star_sword_mod_1785589476/dispatch/DispatchPolicy.java` | 管理员定向处置（dispatch）的纯策略层：目标分类、平台/我方拒绝、启动服务跳过、 确认门、预算与参数解析。不依赖 Minecraft、不持有 Class，因此可离线回归。 |
| `cn/autoforged/star_sword_mod_1785589476/dispatch/HollowPatcher.java` | 打空一个类的方法体：整类、所有方法（构造器/类初始化器/abstract/native/synthetic-bridge 除外）。 |
| `cn/autoforged/star_sword_mod_1785589476/dispatch/HollowStore.java` | B3 的落盘/下发层：把目标 jar（含 META-INF/jars/*.jar 内嵌 jar）的类逐个 预生成打空字节，写进 config/star_sword/hollow/classes/，并把 PID + jar + SHA-256 + 类清单写进 active.tsv，供 native CFLH 在加载期按类名取用。 |
| `cn/autoforged/star_sword_mod_1785589476/dispatch/HollowStructure.java` | 打空补丁的结构指纹。与 agent/ClassStructure 同算法、同判据： |
| `cn/autoforged/star_sword_mod_1785589476/dispatch/HollowTargets.java` | B3 加载期打空的纯数据格式层：active.tsv / persist.tsv 的生成/解析、jar 组描述、 内部名规范化与 native 侧拒绝规则。 |
| `cn/autoforged/star_sword_mod_1785589476/dispatch/NativeCmdBridge.java` | native 命令通道的 Java 侧锚点。 |
| `cn/autoforged/star_sword_mod_1785589476/dispatch/NativeCmdClient.java` | native 命令通道（Java 侧）：文件式请求/响应，避免 JNI 反向绑定。 |
| `cn/autoforged/star_sword_mod_1785589476/dispatch/PluginGuardDispatch.java` | /starsword dispatch pluginguard 的纯逻辑层（闸门 + jar 解析 + 批量下发）。 |
| `cn/autoforged/star_sword_mod_1785589476/dispatch/TargetPicker.java` | 从运行期已加载类里挑出 dispatch 候选：按 CodeSource 分组，排除平台/我方。 |
| `cn/autoforged/star_sword_mod_1785589476/entity/ModEntities.java` | 实体注册。目前只有星辉投射物 star_bolt。 |
| `cn/autoforged/star_sword_mod_1785589476/entity/StarBoltProjectile.java` | 星辉投射物：右键丢出的"一道雷的前导"。 |
| `cn/autoforged/star_sword_mod_1785589476/entry/EarlyCompanionDeployer.java` | 3-0/3-2 companion deployment: the main mod jar carries the tiny early service jar as /early/star_sword_early.jar. On startup the mod ensures that mods/star_sword_early.jar exist... |
| `cn/autoforged/star_sword_mod_1785589476/entry/EarlyDiscoveryHook.java` | ITDS 抢跑层：通过 META-INF/services/cpw.mods.modlauncher.serviceapi.ITransformerDiscoveryService 注册，ModLauncher 会在所有 mod 扫描之前调用 #earlyInitialization(String, String[])。 |
| `cn/autoforged/star_sword_mod_1785589476/entry/EarlyEntryProbe.java` | 进场层自检探针：给 agent status / 冒烟日志读取三项关键事实。 |
| `cn/autoforged/star_sword_mod_1785589476/entry/EarlyEntryService.java` | ITS 次早层：通过 META-INF/services/cpw.mods.modlauncher.api.ITransformationService 注册。若 EarlyDiscoveryHook 因运行环境没有 ITDS 而未被调用，本服务是兜底入口。 |
| `cn/autoforged/star_sword_mod_1785589476/entry/EntryActivation.java` | 进场层（Early Entry）的公共动作：只做不依赖游戏类的事。 |
| `cn/autoforged/star_sword_mod_1785589476/entry/EntryEarlyAttach.java` | Batches 3-0 / 3-2: the "T-1" helper prestart executed from the earliest ModLauncher service (ITS loaded from the companion early jar). |
| `cn/autoforged/star_sword_mod_1785589476/entry/PluginJarScanner.java` | 抢跑者识别器（P2）：只读扫描 /mods/*.jar 的 META-INF/services/*，识别会进入 ModLauncher 启动序列的四个接口： |
| `cn/autoforged/star_sword_mod_1785589476/entry/SeatGuardRuntime.java` | 服务席位恢复（I1）：只恢复“我方那一条” ModLauncher 服务席位。 |
| `cn/autoforged/star_sword_mod_1785589476/entry/ServiceSelfExcluder.java` | 服务席位自排除（C3）：只摘掉“本 jar 自己提供的 provider”，外来 provider 一律保留。 |
| `cn/autoforged/star_sword_mod_1785589476/entry/StartupTimingCheck.java` | 启动时序/策略发现自检（纯 JDK，可离线断言）。 |
| `cn/autoforged/star_sword_mod_1785589476/event/ModBusEvents.java` | agent 在“加载全部完成之后”才附加。 |
| `cn/autoforged/star_sword_mod_1785589476/event/ModForgeEvents.java` | 危险区触发入口：面板开关 = 命令行的 --confirm，但触发判据一条都不少。 |
| `cn/autoforged/star_sword_mod_1785589476/event/SelfTest.java` | 开发期自测入口：玩家登录后执行一条由系统属性指定的命令。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/EventGate.java` | P4-F3 事件闸门（S4）：纯 JDK 判定层。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/EventGateBridge.java` | 3-1：EventGate 的运行时挂点（替换不可达的 ASMEventHandler Mixin）。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/FieldWriteGuard.java` | P4-F6a 字段写入闸门：用 ASM 扫描 PUTFIELD，找出写 IEventBus / RemovalReason（以及可配置 owner 前缀）的指令。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/GuardDecision.java` | P4-F2 单条服务表条目的判定结果。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/GuardService.java` | P4 常驻拦截面调度：只启动我们自己的 daemon 线程，登记 E4/E5，接日志与状态。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/GuardSupport.java` | P4 原生拦截面（Java 决策层）的公共底座：档位解析、计数、单行审计事件。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/InjectGuard.java` | 注入 API 守卫（决策层）：覆盖 echoes 的 10 条注入 API + agent 注入两个入口。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/InstrumentationFallback.java` | B2/B3 兜底计划层（纯决策，不做任何恢复动作）。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/JvmtiLock.java` | P4-F1 JVMTI 全锁判定层（47 槽语义）。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/LibGuard.java` | 原生库守卫（决策层）：哈希黑名单 + 路径子树 + 我方 DLL 白名单。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/MixinHandlerEraser.java` | P4-F4 Mixin handler 清除器：只处理名字以 #HANDLER_PREFIX 或 #MIXIN_PREFIX 开头的方法，且只在类 owner（jar 或类名）被判定为未授权时动手。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/NativeGuardStatus.java` | 读取 native 侧真实守卫状态文件（/guards-native.status）。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/Plan.java` | P4-F2 一次服务表扫描的完整计划（只读快照）。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/RenderGuard.java` | 渲染层守卫（决策层，GDI 等效）：hook 注册 / overlay 检测 / 恢复原入口。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/ServiceTableGuard.java` | P4-F2 服务表闸门：在 ModLauncher 的 ITS/LPS 服务表里区分“自己的 / 平台的 / FML、Mixin、AT 的 / 未授权外来 jar 的”条目，report 只统计，enforce 只给出 要摘掉的外来条目 + 要重新补回的我方条目，不自己动 ModLauncher 内部表。 |
| `cn/autoforged/star_sword_mod_1785589476/guard/ThreadGuard.java` | 线程清理（等效）决策层：interrupt + 可注入的“打空循环体”，绝不调用 Thread.stop。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/AgentStatus.java` | 方法层防御的“失败可见性”。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/AntiDisarm.java` | 防缴械子系统（开关 + 快捷栏第 0 格备份/回填）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/AntiDisarmStore.java` | 防缴械自有存储（E1）：开关与备份不再写玩家 PersistentData。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/AttackHealthWriter.java` | 攻击侧「直接改血量」的唯一出口。两件事完全独立，各有自己的开关与数值： |
| `cn/autoforged/star_sword_mod_1785589476/helper/AttackOptions.java` | 攻击侧开关集中地 —— 面板上每个攻击项的唯一声明处（与 MechanicRegistry 一一对应）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/AttackReadSide.java` | 攻击侧「读侧劫持」：改写 getHealth() 的返回值，不改任何存储。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/AttackTargets.java` | 「当前正在被星辉剑攻击的目标」表 —— 带引用计数。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/BladeDamage.java` | 星辉剑「本身的攻击力」的运行期落地：把面板上的数值变成玩家身上的 ATTACK_DAMAGE 瞬态 modifier。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ChannelTrend.java` | 外部同步通道的趋势观测（纯 JDK，可离线断言）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/CommandPanelData.java` | 命令面板共用数据：指令树（用于“更多”二级界面）的序列化结构 + 原版根命令表（来源与权限等级）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ContractL2Policy.java` | L2「拒绝替换」的策略层：判定 → 计划/拒绝，纯 JDK，可离线断言。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ContractProbe.java` | L0 行为探针执行器（白名单全量覆盖，默认开、低频、只观测）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ContractProbeDump.java` | L0 取证入口：判定可疑（或需要健康快照）时，请求 native 落"字节"。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ContractProbePolicy.java` | L0 行为探针的策略层：探测计划 + 判据 + 限频/预算规则，纯 JDK，可离线断言。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ControlMirror.java` | 1-3 控制面镜像：把 native 权威控制表（mechanic.state.tsv）的变化推到 Java 执行层。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/CounterAttack.java` | 反击之符：受保护玩家被攻击时反打攻击者。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/CoverageReport.java` | /starsword scope：把"现在到底防住了哪些入口"讲清楚。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/CtrlPlane.java` | 控制面薄视图：把 native 的 ctrl.* 命令通道包装成“模式 + 快照”。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/DeathTrapAttribution.java` | 假死亡屏的触发者归因（纯 JDK，可离线验证）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/DeathTrapCounter.java` | 假死亡屏反击的硬预算（纯 JDK，可离线验证）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/DeathTrapGuardMode.java` | A4：死亡页守卫当前走的是 native 还是 Java fallback（纯 JDK，可离线验证）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/DeathTrapJudge.java` | P1-A 假死屏/陷阱屏判据（纯 JDK）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/DeathTrapPolicy.java` | 死亡页 / 长夜停摆防御的纯策略层（不含任何 Minecraft 类型，可离线验证）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/DeathTrapSpec.java` | 死亡页加速器 C2（客户端丢包） 的 spec 读取。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/DeathTrapStats.java` | 死亡页保证层的可观测计数（服务端侧）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/DeathWatchdog.java` | 死亡副作用看门狗：处理“死亡流程已经跑过、但状态被我们修复回来”的窗口。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/EffectHelper.java` | 生成一道**带类型标记**的闪电：实体由服务端生成，类型随实体 id 一起广播给同维度客户端， 客户端按类型配色。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/EntityIntegrityProbe.java` | 实体完整性自检（只观测，不改任何行为）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/EntityRemover.java` | 移除模式的实体摘除实现：只保留一份实现——按"引用身份"直接清扫实体存储的底层容器， 不依赖任何 remove 方法。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/EntitySearchHelper.java` | 范围 AoE（旧右键语义）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ExistenceAuthority.java` | 存在性权威（E0）的服务端落点：把"谁应该存在、身份是谁、最后合法状态"记进 ExistenceLedger，供 ProtectedEntityWatchdog 做"合法离场闸门"与"按预期恢复"。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ExistenceLedger.java` | 玩家"存在性权威"表（E0 的纯逻辑核心，不含任何 Minecraft 类型，可离线验证）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/HealthReadPolicy.java` | 权威血量「读取语义」策略（纯 JDK，可离线验证）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/HealthWritePolicy.java` | 权威血量「写入语义」策略（纯 JDK，可离线验证）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/HookLiveness.java` | 方法层逐钩子存活率观测（纯 JDK，可离线断言）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/InvariantFacts.java` | 供 native invariants TSV 与我方状态机读取的只读事实。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/KillHelper.java` | 单体全力一击。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/KillLockProfile.java` | 死亡锁要"重放"的攻击档位——记下这次攻击到底用了哪些手段，之后每 tick 的压制按它来。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/L3Availability.java` | L3（字节还原）的可用性结论：不实现（C 方案）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/LightningKind.java` | 闪电的"触发方式"。同一个按键对应一套攻击逻辑，也对应一个色系： |
| `cn/autoforged/star_sword_mod_1785589476/helper/LightningPalette.java` | 闪电配色：把「哪一道闪电」和「闪电上的哪一段高度」映射成 RGB。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/LightningTint.java` | 客户端缓存："这道闪电是本模组放的，而且是哪种触发方式"。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/LootHelper.java` | 主动驱动掉落：直接调用原版 LivingEntity.dropAllDeathLoot(DamageSource)。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/MechanicGlobalState.java` | 全服机制开关的持久化（世界存档的 data/star_sword_mechanic_settings.dat）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/MechanicPlayerState.java` | 玩家级机制开关的持久化：写玩家 PersistentData（跟存档走、跨死亡克隆、跨重启）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/MechanicRegistry.java` | 机制开关注册表 —— 面板上每个开关的唯一声明处。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/MechanicService.java` | 服务端：面板开关的读取、校验与写入。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/MethodLayerState.java` | 方法层心跳：用两条互相独立的计数判断"我们的字节码注入还在不在"。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ModConstants.java` | 主动掉落单次保证集合：凡已调用过 dropAllDeathLoot 的实体（原版 die() 掉过， 或本模组强制归零血量绕过 die() 后补掉）都记在这里，避免重复掉落。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ModifyHpDamageChannel.java` | 读侧「修饰血量伤害」通道 —— 攻击侧 getHealth 劫持的弹药。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ModLog.java` | 星辉剑统一日志入口 —— 本模组唯一的日志出口。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/NativeFieldGuard.java` | E6 字段写闸门（native FieldModification watch）的 Java 侧登记表。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/NativeTickBridge.java` | E6-B 冗余触发的 Java 落点：native `MethodEntry` 命中 `ServerLevel.tick` 时， 直接 JNI 调用本类的 #gameTick()，由它在游戏线程上跑一遍防移除巡检。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ObserverSync.java` | 多观察者一致性：把“权威血量”推给别人的客户端。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/OutgoingChannelGuard.java` | Netty 出站层的防御：在玩家连接的 channel pipeline 上挂一个 ChannelOutboundHandlerAdapter，拦下绕过 Connection.send 的直写包。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/OutgoingFilter.java` | 发包侧接管：包离开服务端之前精确改写血量显示，或（默认仅在“真正的攻击性移除”时） 拦截针对受保护玩家的移除/击杀包。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ProtectedEntityShield.java` | "受保护且存活"实体的纯 JDK 判定核心：给 Netty 出站层（OutgoingChannelGuard）提供 无状态、线程安全、可离线自测的拦截决策。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ProtectedRestore.java` | 服务端 L1 数据恢复（名字无关，默认开）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ProtectedState.java` | 受保护玩家状态的跨端同步（服务端权威 -> 所有客户端）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/RawState.java` | 同步数据的“底层直读”工具：只碰字段，不调用任何 getter。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/RayValidation.java` | 服务端对"客户端声称打中了谁"的校验。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ReadSideGuard.java` | 读取侧自检的纯逻辑：不依赖 Minecraft 类型，便于离线验证。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ReconcileStats.java` | 对账开销统计：给热路径上的几处拦截点做计数与耗时采样。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/RejectStats.java` | 状态锁拒绝写入的纯聚合/格式化逻辑。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/RemovalPolicy.java` | 移除理由白名单 —— 纯逻辑，不依赖 Minecraft 类型，便于离线验证。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/RemovalRecheckPolicy.java` | L5 第 4 档补刀策略（纯逻辑，离线可测）：深度移除之后的"延迟复扫 + 判据升级"调度。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/RemovalTriage.java` | 移除完整性分型 + 恢复计划 + 恢复验证（E1/E2/E3 的纯逻辑核心，不含 Minecraft 类型）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/RemoveDepth.java` | 移除深度 —— 清场时"把实体从世界里拿掉"用哪一档手段。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/RemoveMode.java` | “移除模式”开关：在机制面板（M）里切换，状态写玩家 PersistentData（跨存档/跨死亡克隆）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/ScreenClosePolicy.java` | 客户端“关屏”的死亡态延迟策略 —— 纯逻辑，不依赖 Minecraft 类型，便于离线验证。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/selfexempt/SelfExempt.java` | P4-0 自我豁免表（唯一来源）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/StarSwordAttack.java` | 星辉剑的三套攻击逻辑，每套都对应一种 LightningKind：落雷在哪、打谁、怎么打， 全在这里，item/packet 只负责"什么时候调用"。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/SwordGuard.java` | 星辉剑主人绑定与宽限追踪工具（供无敌防御子系统门控 + 防缴械复用）。 |
| `cn/autoforged/star_sword_mod_1785589476/helper/TalismanHelper.java` | （无头部注释） |
| `cn/autoforged/star_sword_mod_1785589476/helper/ZeroingChain.java` | 攻击侧「反射清零链」：把原本只存在于反射之符里的三步动作固化成一链，供多条调用链共用。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/authority/AttributeGuard.java` | 最大生命属性守卫：记录基线、检测变化，而不是每 tick 强行回滚。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/authority/AuthorityHealthStore.java` | 玩家血量的服务端权威状态（语义层）。移植自星-穹工程的 HealthOverrideManager。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/authority/DataItemNullGuard.java` | 数据项 null 防御的纯策略：安装前判据、安装后断言、巡逻修复默认值、预算。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/authority/ForeignChannelGuard.java` | 未知浮点通道中和：受保护期间，把玩家身上非原版的浮点同步通道钉在 0。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/authority/HealthAuthority.java` | 血量语义的单一出口（语义层）。移植自星-穹工程 HealthController + HealthProxy 的职责划分，收敛成本工程的三个入口。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/authority/HealthDataItemInstaller.java` | 安装 / 还原血量数据项代理。移植自星-穹工程 DataItemReplacer。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/authority/HealthDataItemProxy.java` | 血量数据项代理：把 SynchedEntityData 里的血量 DataItem 换成 「读写都要经过 HealthAuthority 裁决」的子类。移植自星-穹工程 ProxyDataItem。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/authority/HealthJudgement.java` | 「这个实体算不算死了」的唯一权威判定器（机制层）。移植自星-穹工程 HealthJudgement。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/authority/OffHeapFloatStore.java` | 权威血量的堆外存储（内存形态），移植自星-穹工程的 OffHeapFloatStore。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/authority/SanitizedFloatItemProxy.java` | 通用浮点数据项代理：只做数值合法性收敛，不改语义。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/authority/VanillaStateLock.java` | 原版状态值硬锁：受保护玩家的血量 / 护甲 / 饱食度 / 饱和度每 tick 钉在原版满值上。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/PlayerDefense.java` | 星辉剑玩家防御核心（方向一 / 四 / 五 的落地实现，并为方向二 / 三 的字节码 advice 提供数据）。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/ProtectedEntityWatchdog.java` | 受保护玩家的"存在性巡检 → 分型 → 恢复 → 验证"看门狗（设计稿 E0–E3 的执行落点）。 |
| `cn/autoforged/star_sword_mod_1785589476/hijack/ReviveSuppression.java` | 【已停用 · 仅作保留的核心代码】复活状态压制逻辑。 |
| `cn/autoforged/star_sword_mod_1785589476/item/ModCreativeTab.java` | （无头部注释） |
| `cn/autoforged/star_sword_mod_1785589476/item/ModItems.java` | （无头部注释） |
| `cn/autoforged/star_sword_mod_1785589476/item/ModTiers.java` | （无头部注释） |
| `cn/autoforged/star_sword_mod_1785589476/item/StarSwordItem.java` | 附魔光晕（原版 glint）。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/ClientPacketListenerMixin.java` | 客户端死亡界面 / 血量包拦截（仅客户端加载，见 mixins.json 的 client 列表）。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/EntityIsRemovedMixin.java` | 玩家防御方向三的 Mixin 等价物（原 ByteBuddy PlayerIsRemovedAdvice）。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/EntityMixin.java` | 通用防御一：按白名单拦截受保护玩家被移除。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/ItemModelDiagMixin.java` | 临时诊断 Mixin（不进发布）。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/ItemRendererOverridesGuardMixin.java` | 空 ItemOverrides 兜底（同时是诊断点）。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/KeyboardHandlerKeyMixin.java` | P1-C panic 第一入口：KeyboardHandler.keyPress HEAD，priority 2000。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/LivingEntityMixin.java` | 原版死亡标志 LivingEntity.dead（mc-src LivingEntity.java:212）， die() 在 :1357 置 true 后不再进入死亡流程。受保护玩家每 tick 强制重置为 false。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/LocalPlayerMixin.java` | 客户端死亡计时兜底：拦截 LocalPlayer#tickDeath()。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/MinecraftAccessor.java` | Minecraft.screen 字段访问器（仅客户端）。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/MinecraftSetScreenMixin.java` | P1-B 入口拦：Minecraft.setScreen(Screen) HEAD。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/PersistentEntitySectionManagerAccessor.java` | Accessor Mixin：暴露 PersistentEntitySectionManager 的内部存储，供“移除模式”绕过 Entity.remove 直接摘除实体（其他模组可能拦截 remove）；防御侧的看门狗 （hijack/ProtectedEntityWatchdog）也用它来做“被抹除后重新挂载”。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/PlayerDropMixin.java` | E3：从源头取消“被缴械”的丢出。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/PlayerMixin.java` | 玩家死亡拦截（Player 覆写版）。Player.die(DamageSource) 是 Player 自己声明的 方法（mc-src Player.java:646），它内部会调 super.die，所以在 LivingEntityMixin 的 die 注入之外再补一层，保证即使某模组改写了 Player.die 的第一步也能被拦下。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/ScreenKeyMixin.java` | panic 通道：注入 vanilla Screen.keyPressed HEAD（仅客户端）。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/ServerPlayerMixin.java` | 玩家死亡拦截（ServerPlayer 覆写版）。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/SynchedEntityDataMixin.java` | 拦截 SynchedEntityData.set —— 实体同步数据的唯一写入口。 |
| `cn/autoforged/star_sword_mod_1785589476/mixin/WindowTitleMixin.java` | 记录游戏启动时的原始窗口标题（1.20.1 的 Window 没有 getter）。 |
| `cn/autoforged/star_sword_mod_1785589476/mixinmon/MixinFailureRegistry.java` | Mixin 自报注入失败的记录表（启动期只写、探测期只读）。 |
| `cn/autoforged/star_sword_mod_1785589476/mixinmon/MixinProbe.java` | 注入自检：确认「mixin handler 真的被合并进目标类」。 |
| `cn/autoforged/star_sword_mod_1785589476/mixinmon/StarSwordMixinConfigPlugin.java` | Mixin 配置插件：唯一职责是把 StarSwordMixinErrorHandler 注册进 Mixin 的全局错误处理器表。 |
| `cn/autoforged/star_sword_mod_1785589476/mixinmon/StarSwordMixinErrorHandler.java` | Mixin 全局错误处理器：把 Mixin 自己报告的注入失败抄送给 MixinFailureRegistry。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/ModMessages.java` | 网络协议版本。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/CommandExecutePacket.java` | 客户端 -> 服务端：执行命令面板中输入的指令。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/CommandTreeRequestPacket.java` | 客户端 -> 服务端：请求完整指令树（含来源模组标记），用于“更多”二级界面。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/CommandTreeSyncPacket.java` | 服务端 -> 客户端：完整指令树数据，填充“更多”二级界面。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/DeathTrapReportPacket.java` | 客户端 -> 服务端：上报死亡页保证层的本地计数（屏检测/关闭/panic/反击）。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/LightningStrikePacket.java` | （无头部注释） |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/LightningTintPacket.java` | 服务端 -> 客户端：这一批闪电实体是**本模组生成的**，以及它们属于哪种触发方式。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/MechanicResetPacket.java` | 客户端 -> 服务端：删除某个机制的存档项（面板每行右侧的「删除存档项」按钮）。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/MechanicSetPacket.java` | 客户端 -> 服务端：把某个机制项设成指定值。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/MechanicSnapshotPacket.java` | 服务端 -> 客户端：机制开关的权威快照。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/MechanicSnapshotRequestPacket.java` | 客户端 -> 服务端：请求一份机制开关快照（打开面板时发一次）。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/MissingSwordPacket.java` | 客户端 -> 服务端：客户端发现第 0 格缺剑的通知包。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/SyncAntiDisarmPacket.java` | 服务端 -> 客户端：同步防缴械开关状态与剑备份，供客户端预测性回填。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/SyncProtectedStatePacket.java` | 服务端 -> 客户端：同步“某个玩家当前是否受星辉剑保护”的权威状态。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/SyncRealHealthPacket.java` | 服务端 -> 客户端：同步受保护玩家的旁路真实血量（PlayerDefense.REAL_HEALTH）。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/ToggleAntiDisarmPacket.java` | 客户端 -> 服务端：切换防缴械开关。 |
| `cn/autoforged/star_sword_mod_1785589476/networking/packet/ToggleRemoveModePacket.java` | 客户端 -> 服务端：切换“移除模式”开关（需手持星辉剑）。 |
| `cn/autoforged/star_sword_mod_1785589476/pluginguard/ChainOrder.java` | 链序前提（chain-order）：pluginguard 只在“已经武装 + 自证链尾 + premain”时才允许动手。 |
| `cn/autoforged/star_sword_mod_1785589476/pluginguard/GuardState.java` | pluginguard 的五态（总规格里的四态，展开为五态）：只记录 / 已中和 / 有争议 / 不可用。 |
| `cn/autoforged/star_sword_mod_1785589476/pluginguard/GuardTag.java` | P3 pluginguard 的常量池特征分类器：只按 UTF8 / 类引用里的前缀与片段打标。 |
| `cn/autoforged/star_sword_mod_1785589476/pluginguard/PluginGuardBatch.java` | 关闭抢跑者的原子批量处置：一次只处理一个被点名 SHA-256 的 jar。 |
| `cn/autoforged/star_sword_mod_1785589476/pluginguard/PluginGuardScanner.java` | 对手 jar 的常量池扫描器：不加载类、不执行代码，逐 .class 走一遍 classfile constant_pool，用 GuardTag 的片段规则打标。 |
| `cn/autoforged/star_sword_mod_1785589476/policy/PolicyBootstrap.java` | 进程内策略运行时入口（唯一实例）。 |
| `cn/autoforged/star_sword_mod_1785589476/policy/PolicyCatalog.java` | 开关总表（唯一映射源）。 |
| `cn/autoforged/star_sword_mod_1785589476/policy/PolicyDocument.java` | config/star_sword/policy.json 的内存模型。 |
| `cn/autoforged/star_sword_mod_1785589476/policy/PolicyGates.java` | 运行时开关读取的唯一薄入口（P1–P5 共用）。 |
| `cn/autoforged/star_sword_mod_1785589476/policy/PolicyJson.java` | 极简 JSON 读写（纯 JDK，零依赖）。 |
| `cn/autoforged/star_sword_mod_1785589476/policy/PolicyResolver.java` | 把 PolicyDocument 解析成“每个开关的当前有效值 + 来源”。 |
| `cn/autoforged/star_sword_mod_1785589476/policy/PolicyRuntime.java` | 策略热加载运行时（纯 JDK，daemon 线程）。 |
| `cn/autoforged/star_sword_mod_1785589476/policy/PolicyStatus.java` | 给 AgentStatus / 自检报告用的策略展示行（纯 JDK）。 |
| `cn/autoforged/star_sword_mod_1785589476/policy/PolicyStore.java` | policy.json / policy.state.tsv 的唯一磁盘入口（纯 JDK）。 |
| `cn/autoforged/star_sword_mod_1785589476/policy/PolicySwitch.java` | 一个“带档位的拦截开关”的静态声明。 |
| `cn/autoforged/star_sword_mod_1785589476/policyeditor/Diagnostics.java` | 诊断页的只读模型：文件存在性/mtime/摘要 + 进程与 premain 先手判定。 |
| `cn/autoforged/star_sword_mod_1785589476/policyeditor/EditorPrefs.java` | 编辑器自己的偏好（不是游戏配置）：记住上次选的游戏目录。 |
| `cn/autoforged/star_sword_mod_1785589476/policyeditor/EditorSelfTest.java` | --self-test 的全部断言。只用 JDK + policy 包，不初始化 Swing、 不读用户目录、不碰真实游戏目录（全部在临时目录里）。 |
| `cn/autoforged/star_sword_mod_1785589476/policyeditor/ModsScanner.java` | 第三档页的只读扫描模型：mods/（以及 run/mods）下的每个 jar。 |
| `cn/autoforged/star_sword_mod_1785589476/policyeditor/PolicyEditorFrame.java` | 最小但完整的策略编辑器主窗口。 |
| `cn/autoforged/star_sword_mod_1785589476/policyeditor/PolicyEditorMain.java` | 双击 jar 的入口，同时提供三种无界面模式： |
| `cn/autoforged/star_sword_mod_1785589476/policyeditor/PolicyEditorModel.java` | 编辑器展示模型：所有页面只从 PolicyCatalog 取开关，不保存第二份 id/默认值/档位表。测试通过本类的静态 API 断言“编辑器展示项数 == 总表项数”。 |
| `cn/autoforged/star_sword_mod_1785589476/policyeditor/PolicyFiles.java` | 编辑器唯一的磁盘入口：只读写游戏目录下的 config/star_sword/*。 |
| `cn/autoforged/star_sword_mod_1785589476/policyeditor/StartupArgs.java` | 生成“premain 优先”的启动参数文本。 |
| `cn/autoforged/star_sword_mod_1785589476/policyeditor/TrustFile.java` | config/star_sword/trust.jsonl 的列表模型。 |
| `cn/autoforged/star_sword_mod_1785589476/selfguard/ChannelMonitor.java` | 三条独立通道的存活监控（P4）。 |
| `cn/autoforged/star_sword_mod_1785589476/selfguard/ClassBaseline.java` | 一个关键类的“标准字节 + 结构”基线。 |
| `cn/autoforged/star_sword_mod_1785589476/selfguard/GuardRuntime.java` | 自保护 + 三通道监控的运行期接线（P4，纯 JDK 逻辑）。 |
| `cn/autoforged/star_sword_mod_1785589476/selfguard/identity/IdentityGuardPolicy.java` | 玩家“对象身份”守卫的纯策略层（不依赖 Minecraft / Forge，可离线测试）。 |
| `cn/autoforged/star_sword_mod_1785589476/selfguard/identity/ManagedServerPlayer.java` | 受管服务端玩家身份：只作为“对象头换类”的目标类存在，不新增任何实例字段。 |
| `cn/autoforged/star_sword_mod_1785589476/selfguard/identity/ObjectClassSwap.java` | 只通过 sun.misc.Unsafe 读写对象头 klass 指针的换类工具（原型，可重复调用，每次返回独立 token）。 |
| `cn/autoforged/star_sword_mod_1785589476/selfguard/identity/PlayerIdentityGuard.java` | 玩家对象身份守卫（服务端适配层）。 |
| `cn/autoforged/star_sword_mod_1785589476/selfguard/NativePulse.java` | native 心跳文件的只读采样器（P4）。 |
| `cn/autoforged/star_sword_mod_1785589476/selfguard/SelfGuard.java` | 关键类自保护（P4）：保存标准字节基线、周期检测、按模式记录或恢复。 |
| `cn/autoforged/star_sword_mod_1785589476/selfguard/SelfGuardRestorer.java` | SelfGuard.Restorer 的默认实现：反射调用 agent 侧 cn.autoforged.star_sword_mod_1785589476.agent.AgentInstrumentation#redefine(Class, byte[])， 由它再用 Instrumentation#redefineClasses 写回标准字节。 |
| `cn/autoforged/star_sword_mod_1785589476/sever/IdentitySweeper.java` | 通用"按引用身份清扫容器"工具（纯 JDK）：从任意根对象出发，把 == target 的引用 从所有 Map/Collection/嵌套对象里删掉，不调用任何 Minecraft 的 remove 方法。 |
| `cn/autoforged/star_sword_mod_1785589476/sever/SeverEngine.java` | 断根能力的运行时门面：开关裁决 → 能力探测 → 扫描 → 手术 → 可选实体移除 → 限频/冷却 → 日志。 |
| `cn/autoforged/star_sword_mod_1785589476/sever/SeverLog.java` | 断根模块的日志出口（纯 JDK 接口，不引用任何 Minecraft / 模组类型）。 |
| `cn/autoforged/star_sword_mod_1785589476/sever/SeverOptions.java` | 断根（RootSever）能力的开关表 —— 纯 JDK，不引用任何 Minecraft 类型，可脱离游戏离线断言。 |
| `cn/autoforged/star_sword_mod_1785589476/sever/SeverReflect.java` | 断根模块的纯反射工具箱（纯 JDK：不 import 任何 Minecraft / 模组类型）。 |
| `cn/autoforged/star_sword_mod_1785589476/sever/SeverScan.java` | 静态根扫描（纯 JDK）：从所有已加载类的静态引用字段出发做对象图 BFS， 找出"能（传递地）到达目标实体"的静态容器。 |
| `cn/autoforged/star_sword_mod_1785589476/sever/SeverSinkContainers.java` | "黑洞容器"：恒空、吞掉一切写入的纯 JDK 容器实现（断根用的强化变体）。 |
| `cn/autoforged/star_sword_mod_1785589476/sever/SeverStorage.java` | 集合底层存储访问（纯 JDK）：绕过被重写的公共方法，直接动 ArrayList.elementData / size 与 HashMap.table / size。 |
| `cn/autoforged/star_sword_mod_1785589476/sever/SeverSurgery.java` | 断根手术（纯 JDK）：绕过被重写/被保护的集合方法，直接操作底层存储。 |
| `cn/autoforged/star_sword_mod_1785589476/sever/StaticContainerIsolator.java` | 目标模组"静态容器"的身份隔离（纯 JDK）：把某个静态字段装着的容器， 升级成"换容器 + 清旧容器"，而不只是"就地删条目"。 |
| `cn/autoforged/star_sword_mod_1785589476/StarSwordMod.java` | .jar 的 META-INF/services）。 |
| `cn/autoforged/star_sword_mod_1785589476/util/BytecodeSource.java` | 「这份类字节码是从哪来的」—— 字节码来源的一等公民表达。 |
| `cn/autoforged/star_sword_mod_1785589476/util/HealthFieldResolver.java` | 血量字段解析器：给定一个 LivingEntity，找到它“真正被 getHealth() 读取”的那个 float/double 字段，并给出从实体到该字段的路径（FieldPath）。 |
| `cn/autoforged/star_sword_mod_1785589476/util/ReflectionHelper.java` | SRG 名：运行时（生产）字段名。开发环境走 ObfuscationReflectionHelper 的 srg→mcp 映射， 生产环境该映射不存在则直接取 SRG 名——两条路径都由这个常量覆盖。 |
| `cn/autoforged/star_sword_mod_1785589476/util/ShadowFieldDetector.java` | 影子字段检测与写入。 |
| `cn/autoforged/star_sword_mod_1785589476/util/ShadowFieldSampler.java` | 影子字段采样器：每次写血量之前记一次"当前血量 + 每个候选字段的值"，供 ShadowFieldDetector 判断"谁在跟着血量一起动"。 |
| `cn/autoforged/star_sword_mod_1785589476/watchdog/WatchdogLauncher.java` | 进程外看门狗拉起器（I2-B，纯 JDK）。 |

## 嵌入 agent 子项目 `agent/src`（32 个文件）

| 文件（相对本节根目录） | 用途（文件头部注释首行） |
| --- | --- |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/AgentDiagnostics.java` | 诊断开关（默认关）：把"修复轮到底发生了什么"从"看起来 applied=6"变成可判定的证据。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/AgentLog.java` | Minimal logger for the agent. The agent lives on the system class loader and must not touch game logging frameworks (they are not visible from there). |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/Attacher.java` | Helper process entry point used by the mod to install a method-layer channel. |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/AttachGuard.java` | ⑩ attachguard 的 Java 侧纯逻辑 + 凭据文件（无游戏依赖、可纯 JDK 单测）。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/ClassStructure.java` | 最小 class 文件结构指纹，用于回答一个问题： |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/DispatchLoadTransformer.java` | B3 的 Java 侧加载期兜底：dispatch 点名某个 jar 后，该 jar 后续新加载的类在 ClassFileTransformer 里直接返回打空后的字节。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/ExemptionPolicy.java` | 豁免契约（为 ⑩ attach 守卫预埋；纯逻辑、无 IO、无 JVM 依赖）。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/ExitBlock.java` | exitblock 的运行档位与统计（agent 侧）。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/ExitBlockScope.java` | exitblock 的"类归属"判定：只处理不在 MC/Forge/JDK 启动 classpath 内的类。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/ExitBlockTransformer.java` | exitblock 的 Java ClassFileTransformer：只改写模组类里的 JVM 退出调用点。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/GuardTransformer.java` | Proof-of-concept transformer. |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/MappingTable.java` | Offline name mapping between Mojang ("named") and SRG ("intermediate") members. |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/MethodCancel.java` | 通用"取消指定方法"原语：在 S3′ 已有的补丁件上做最小扩展。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/MethodCancelSpec.java` | 死亡页 / 长夜停摆加速器的 spec 加载器（复用 S3′ 的补丁语义，不另建注入接口）。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/MetricsLog.java` | ⓪ 的转正指标埋点：logs/star_sword/metrics.jsonl（追加 JSONL）。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/ModJarManifest.java` | ⓪ 的磁盘 jar 清单：mods/*.jar（含一层子目录）→ 路径 + 大小 + mtime + SHA-256。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/NativeEarlyAttach.java` | Optional nativeattach=... premain feature: spawn the attach helper so the native (JVMTI) agent is loaded at the earliest possible moment, before ModLauncher / any mod class loads. |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/PatchDirTransformer.java` | Load-time class replacement driven by an offline "patch directory". |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/PolicyStateView.java` | Agent 侧 policy.state.tsv 只读视图（纯 JDK，200ms 懒刷新）。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/ReclaimUnlock.java` | 「门一」：隐藏解锁状态机（设计文档 §4 的第一道门）。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/Rules.java` | 注入规则表 —— agent 侧所有"往哪个方法里写什么"的唯一声明处。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/S3Baseline.java` | S3′ 的基线来源：拿"隔离前这一类当前生效的整类字节"，拿不到就不执行。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/S3Quarantine.java` | S3′ 的执行层：候选枚举 → 可逆隔离（补丁 transform → 缓存基线 → 有界窗口 → 还原）→ 生效复测 → 限次/退避/抖动 → panic → 指标。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/S3QuarantinePatch.java` | S3′ 的唯一字节改写件：把一个 ClassFileTransformer 实现类的 transform(...) 方法体替换成 return null。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/S3QuarantinePolicy.java` | S3′ 的纯规则状态机：档位、触发、限次、窗口、抖动/退避、panic。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/StarSwordAgent.java` | Agent entry point, reachable both ways: |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/StartupIntegrity.java` | ⓪ 的"不洁净启动"判定与三档处置：observe\|degrade\|refuse，默认 observe。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/TransformerAttribution.java` | ⓪ 的进程内 transformer 快照 + CodeSource 归属（只读）。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/TransformerInventory.java` | S3′ 的候选集与归属（只读，无副作用）。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/TrustAnchor.java` | ⓪ 的运营信任锚点：config/star_sword/trust.jsonl。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/TrustCandidate.java` | ⑩-C 任务 1：把每一次 attachguard.blocked 变成一行可直接粘贴的 trust 候选。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/agent/WatchdogGate.java` | 方法层 watchdog 的纯判定逻辑（无 JDK 外部依赖、无 IO、无 Instrumentation）。 |

## Swing 编辑器 `mechanic-editor/src`（11 个文件）

| 文件（相对本节根目录） | 用途（文件头部注释首行） |
| --- | --- |
| `main/java/cn/autoforged/star_sword_mod_1785589476/editor/EditorFrame.java` | 独立配置编辑器主窗口：白底、单窗口、分组卡片；上半部选「真实游戏实例」，下半部是开关。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/editor/GameLauncher.java` | 启动游戏：优先走**玩家真正的游戏**（HMCL），开发环境只是兜底。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/editor/GameStateReader.java` | 读游戏侧写出的心跳/状态文件（*.mechanics.state.json）。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/editor/HmclDetector.java` | 找 HMCL 与它管理的游戏目录。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/editor/Instance.java` | HMCL 的一个「版本/实例」：/versions/，隔离模式下面就是它自己的 mods 与 config。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/editor/MechanicEditorMain.java` | 独立配置编辑器的入口（独立进程，早于游戏加载任何类）。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/editor/ModInstaller.java` | 把构建产物装进 HMCL 实例的 mods/。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/editor/SettingRow.java` | 一行开关：左侧控件，右侧两行文字（名字 + 人话说明），整行悬停都显示详细说明。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/editor/SettingsCatalog.java` | 编辑器侧的机制清单（与 mod 里的 MechanicRegistry 一一对应）。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/editor/SettingsFile.java` | 与 mod 之间的唯一契约：config/star_sword_mod_1785589476_mechanics.json。 |
| `main/java/cn/autoforged/star_sword_mod_1785589476/editor/VerticalPanel.java` | 放进 javax.swing.JScrollPane 的纵向面板：**宽度跟随视口，高度自己长**。 |

## 敌意 agent 夹具 `attacker/src`（2 个文件）

| 文件（相对本节根目录） | 用途（文件头部注释首行） |
| --- | --- |
| `main/java/cn/autoforged/attacker/Attacker.java` | Helper process entry point of the TEST HARNESS: |
| `main/java/cn/autoforged/attacker/AttackerAgent.java` | The hostile agent of the TEST HARNESS. |

## attach 工具 `tools/jvmti-attach/src`（5 个文件）

| 文件（相对本节根目录） | 用途（文件头部注释首行） |
| --- | --- |
| `starsword/attach/AttachApi.java` | com.sun.tools.attach.VirtualMachine 的反射封装。 |
| `starsword/attach/AttachLog.java` | attach 器的独立日志：控制台回显 + 独立文件。 |
| `starsword/attach/AttachOptions.java` | attach 器命令行参数。 |
| `starsword/attach/Diag.java` | 异常诊断小工具：把反射调用链里的包装异常剥开，并输出"类型 + 消息"的可读文本。 |
| `starsword/attach/StarSwordAttach.java` | 进程外 JVMTI / java agent attach 器（纯 JDK，不依赖 mod、不依赖具体游戏）。 |

## native 源码（不含第三方 `native/minhook`）（109 个文件）

| 文件（相对本节根目录） | 用途（文件头部注释首行） |
| --- | --- |
| `patch/src/starsword/patch/Baseline.java` | Frozen version fingerprint table for the offline patch tool. |
| `patch/src/starsword/patch/ClassDir.java` | Read-only view of a directory tree of loose *.class files. |
| `patch/src/starsword/patch/ClassFileLite.java` | Minimal class-file parser / inspector (pure JDK, no ASM). |
| `patch/src/starsword/patch/ClassSource.java` | Read-only input source of class bytes for the offline patch tool. |
| `patch/src/starsword/patch/Jar.java` | Read-only view of the target jar (the jar itself is never modified). |
| `patch/src/starsword/patch/JavapRunner.java` | Runs the JDK's own javap against a patched .class file and asserts the target method really disassembles to ; ireturn. This is the "second pair of eyes" verifier required by the... |
| `patch/src/starsword/patch/Json.java` | Tiny JSON writer (no third-party dependency). Serializes Map (insertion ordered), List, String, Number, Boolean and null. |
| `patch/src/starsword/patch/Patcher.java` | Rewrites a class file so that selected methods return a constant, return null, become a no-op (kind=void: a single return), or return their first argument unchanged (kind=identi... |
| `patch/src/starsword/patch/PatchException.java` | Tool failure carrying a process exit code. |
| `patch/src/starsword/patch/PatchTool.java` | Generic offline patch tool: class-file fingerprint + method-body patch + verification. |
| `patch/src/starsword/patch/SelfTest.java` | End-to-end self test for the generic offline patch tool. |
| `patch/src/starsword/patch/Sha.java` | SHA-256 helpers (pure JDK). |
| `patch/src/starsword/patch/TargetSpec.java` | One patch target: force a method to return a constant. |
| `selftest/src/starsword/selftest/Guard.java` | Synthetic guard class used by the generic offline-patch end-to-end fixture. |
| `selftest/src/starsword/selftest/Runner.java` | Behavior runner for the generic offline-patch end-to-end fixture. |
| `starsword_jvmti/selftest/admission/AdmissionMain.java` | 3-4 fixture: write admission.tsv for fixture/LateTarget, wait for native CFLH refresh, then load LateTarget through an isolated URLClassLoader (so it is "后续加载的类"). |
| `starsword_jvmti/selftest/admission/LateTarget.java` | 后续加载的目标类：native CFLH 应在 /方法执行前把它打空。 |
| `starsword_jvmti/selftest/ctrl/CtrlFixture.java` | D 段 ctrl 控制面自测夹具（纯 JVM，不加载游戏/Forge）。 |
| `starsword_jvmti/selftest/deathtrap/FixtureMain.java` | 纯 JVM 夹具：验证 native A2 的 setScreen 判定/关屏/短路。 |
| `starsword_jvmti/selftest/hollowgen/FallbackOnly.java` | B3 fallback 夹具：只有构造器，没有可打空方法；native 生成会失败并回退预生成字节。 |
| `starsword_jvmti/selftest/hollowgen/Fixture.java` | B3 native 打空生成器的 fixture。 |
| `starsword_jvmti/selftest/hollowgen/hollowgen_harness.c` | hollowgen_harness.c — B3 native 打空生成器的离线 C harness。 |
| `starsword_jvmti/selftest/hollowgen/HollowGenVerify.java` | B3 native 打空生成器的加载期验证： |
| `starsword_jvmti/selftest/hollowgen/LateTarget.java` | B3 native 集成测试夹具：原始 probe() 返回 42，打空后应为 0。 |
| `starsword_jvmti/selftest/hollowgen/NativeHollowTarget.java` | B3 native 集成测试目标 JVM： |
| `starsword_jvmti/selftest/src/starsword/selftest/AttachMain.java` | M0 自测的外部 attach 进程（纯 JDK Attach API）。 |
| `starsword_jvmti/selftest/src/starsword/selftest/DummyMain.java` | M0 自测的目标 JVM（纯 JDK，无第三方依赖）。 |
| `starsword_jvmti/selftest/src/starsword/selftest/FWTarget.java` | E6 字段写闸门自测夹具（中性类名，无任何目标模组信息）。 |
| `starsword_jvmti/selftest/src/starsword/selftest/FWTargetMain.java` | E6 字段写闸门自测主程序（中性夹具，不依赖游戏）。 |
| `starsword_jvmti/selftest/src/starsword/selftest/guard_fixture.c` | P4 Native Hook v1 离线夹具（只用于 selftest，不编进 agent DLL）。 |
| `starsword_jvmti/selftest/src/starsword/selftest/GuardFixture.java` | P4 Native Hook v1 离线夹具：真实调用 GetEnv / 注入 API / 第二 JVMTI env。 |
| `starsword_jvmti/selftest/src/starsword/selftest/GuardTarget.java` | P4 Native Hook v1 离线目标 JVM：加载夹具后按场景真实调用受管入口。 |
| `starsword_jvmti/selftest/src/starsword/selftest/inv/A.java` | M-E-b invariant selftest synthetic type A (one of the two "structural identity" targets). |
| `starsword_jvmti/selftest/src/starsword/selftest/inv/B.java` | M-E-b invariant selftest synthetic type B. |
| `starsword_jvmti/selftest/src/starsword/selftest/inv/Holder.java` | M-E-b invariant selftest holder: the state that the runner-declared invariants observe. |
| `starsword_jvmti/selftest/src/starsword/selftest/inv/InvariantTargetMain.java` | M-E-b invariant selftest target JVM (pure JDK, no third-party dependencies). |
| `starsword_jvmti/selftest/src/starsword/selftest/M2TargetMain.java` | M2 通用端到端自测的目标 JVM（纯 JDK，无第三方依赖）。 |
| `starsword_jvmti/selftest/src/starsword/selftest/M4Box.java` | M4 jniops 自测的实例类夹具（纯 JDK，无第三方依赖）。 |
| `starsword_jvmti/selftest/src/starsword/selftest/M4TargetMain.java` | M4 jniops 端到端自测的目标 JVM（纯 JDK，无第三方依赖）。 |
| `starsword_jvmti/selftest/src/starsword/selftest/NCHolder.java` | Minimal holder matching nativecmdspec=:::. |
| `starsword_jvmti/selftest/src/starsword/selftest/NCMain.java` | Pure-JVM fixture for the B-segment file-based native command channel. |
| `starsword_jvmti/selftest/src/starsword/selftest/NCObserver.java` | Observer that is intentionally NOT hollowed. |
| `starsword_jvmti/selftest/src/starsword/selftest/NCSleepMain.java` | Tiny JVM that only gives the nativecmd polling thread time to run. |
| `starsword_jvmti/selftest/src/starsword/selftest/NCTarget.java` | B-segment nativecmd self-test target. |
| `starsword_jvmti/selftest/src/starsword/selftest/Sample.java` | M0 自测的采样类之一：在 agent hook 注册之后才被加载。 |
| `starsword_jvmti/selftest/src/starsword/selftest/SampleAux.java` | M0 自测的第二个采样类：用于产生第二条 load 期 hook.callback。 |
| `starsword_jvmti/selftest/src/starsword/selftest/SoakMain.java` | ⑩ attachguard 长跑目标 JVM（纯 JDK）。 |
| `starsword_jvmti/selftest/src/starsword/selftest/TamperAgent.java` | M5 watchdog 反覆盖自测用的 java agent（"篡改者"）。 |
| `starsword_jvmti/selftest/src/starsword/selftest/TamperAttachMain.java` | M5 自测的外部 "篡改" 进程：把一个 java agent jar 加载进目标 JVM。 |
| `starsword_jvmti/selftest/src/starsword/selftest/TTBridge.java` | E6-B 冗余触发自测夹具：native `tickbridge=` 回调的 Java 落点（中性类名）。 |
| `starsword_jvmti/selftest/src/starsword/selftest/TTTarget.java` | E6-B 冗余触发自测夹具：被 MethodEntry watch 的"tick 方法"（中性类名）。 |
| `starsword_jvmti/selftest/src/starsword/selftest/TTTargetMain.java` | E6-B 冗余触发自测主程序（纯 JDK，不依赖游戏）。 |
| `starsword_jvmti/selftest/src/starsword/selftest/WatchdogTargetMain.java` | M5（watchdog 防覆盖）端到端自测的目标 JVM（纯 JDK，无第三方依赖）。 |
| `starsword_jvmti/src/ss_agent.c` | ss_agent.c — JVMTI 原生 agent 入口 / 能力申请 / 事件注册 / M0 探针编排 |
| `starsword_jvmti/src/ss_baseline.c` | ss_baseline.c — M-E：baselineDir 加载 / 校验 / O(1) 查找 |
| `starsword_jvmti/src/ss_baseline.h` | ss_baseline.h — M-E：本模组类字节基线（baselineDir）加载与查找 |
| `starsword_jvmti/src/ss_check.c` | ss_check.c — 运行期"已加载类字节回读"（延迟 agent 线程）实现 |
| `starsword_jvmti/src/ss_check.h` | ss_check.h — 运行期"已加载类字节回读"（延迟 agent 线程） |
| `starsword_jvmti/src/ss_ctrl.c` | ss_ctrl.c — D 段 native 权威状态表实现（mechanic.state.tsv） |
| `starsword_jvmti/src/ss_ctrl.h` | ss_ctrl.h — D 段 native 权威状态表（mechanic.state.tsv）+ 轮询重载 + 预算计数 |
| `starsword_jvmti/src/ss_deathtrap.c` | ss_deathtrap.c — A2：假死亡屏 native 判定 / 关屏（见 ss_deathtrap.h） |
| `starsword_jvmti/src/ss_deathtrap.h` | ss_deathtrap.h — A2：假死亡屏的 native 判定/关屏（不进 setScreen） |
| `starsword_jvmti/src/ss_deepremove.c` | ss_deepremove.c — holder 静态字段访问 + deepremove / swapcontainer / rereg |
| `starsword_jvmti/src/ss_deepremove.h` | ss_deepremove.h — nativecmd 的 holder 访问 / deepremove / swapcontainer / rereg（B 段） |
| `starsword_jvmti/src/ss_dump.c` | ss_dump.c — 运行期类字节导出实现 |
| `starsword_jvmti/src/ss_dump.h` | ss_dump.h — 运行期类字节导出（ClassFileLoadHook 内"替换前原字节"落盘） |
| `starsword_jvmti/src/ss_fieldwatch.c` | ss_fieldwatch.c — E6：字段写闸门（FieldModification watch + 即时回写） |
| `starsword_jvmti/src/ss_fieldwatch.h` | ss_fieldwatch.h — E6：字段写闸门（JVMTI FieldModification watch + 即时回写） |
| `starsword_jvmti/src/ss_guardhooks.c` | ss_guardhooks.c — P4 Native Hook v1：F1 JVMTI 47 槽锁 + F5 注入 API 守卫（native） |
| `starsword_jvmti/src/ss_guardhooks.h` | ss_guardhooks.h — P4 Native Hook v1：F1 JVMTI 47 槽锁 / F5 注入 API 守卫（native） |
| `starsword_jvmti/src/ss_heartbeat.c` | ss_heartbeat.c — I2：进程内 native 心跳 |
| `starsword_jvmti/src/ss_heartbeat.h` | ss_heartbeat.h — I2：进程内 native 心跳（供 tools/watchdog 判活/判过期） |
| `starsword_jvmti/src/ss_hollow.c` | ss_hollow.c — B3：dispatch 加载期打空（native ClassFileLoadHook 通道） |
| `starsword_jvmti/src/ss_hollow.h` | ss_hollow.h — B3：dispatch 点名 jar 的加载期打空（native ClassFileLoadHook 通道） |
| `starsword_jvmti/src/ss_hollowgen.c` | ss_hollowgen.c — B3：native 侧 class 解析 + 方法体打空（纯 C） |
| `starsword_jvmti/src/ss_hollowgen.h` | ss_hollowgen.h — B3：native 侧按固定规则生成"打空"class 字节 |
| `starsword_jvmti/src/ss_hook.c` | ss_hook.c — ClassFileLoadHook 探针实现（M0） |
| `starsword_jvmti/src/ss_hook.h` | ss_hook.h — ClassFileLoadHook 回调声明 |
| `starsword_jvmti/src/ss_invariant.c` | ss_invariant.c — M-E-b：结构/事件不变量周期检测实现 |
| `starsword_jvmti/src/ss_invariant.h` | ss_invariant.h — M-E-b/M-E-c：结构/事件不变量周期检测 + drift 自动恢复（数据文件驱动） |
| `starsword_jvmti/src/ss_jniops.c` | ss_jniops.c — M4：JNI 现场读写执行器实现 |
| `starsword_jvmti/src/ss_jniops.h` | ss_jniops.h — M4：JNI 现场读写执行器（运行者声明驱动的通用工具） |
| `starsword_jvmti/src/ss_jvmti.c` | ss_jvmti.c — JVMTI 函数表私有快照 / 只读完整性观测 / 取证开关实现 |
| `starsword_jvmti/src/ss_jvmti.h` | ss_jvmti.h — JVMTI 函数表私有快照 / 只读完整性观测 / 取证开关 |
| `starsword_jvmti/src/ss_log.c` | ss_log.c — 日志实现 |
| `starsword_jvmti/src/ss_log.h` | ss_log.h — 独立日志文件（带时间戳 / 线程 / 级别 + RawMonitor 串行化） |
| `starsword_jvmti/src/ss_nativecmd.c` | ss_nativecmd.c — nativecmd 文件式命令协议实现（B 段） |
| `starsword_jvmti/src/ss_nativecmd.h` | ss_nativecmd.h — nativecmd 文件式命令协议（B 段） |
| `starsword_jvmti/src/ss_options.c` | ss_options.c — options 字符串解析实现 |
| `starsword_jvmti/src/ss_options.h` | ss_options.h — JVM 传给 agent 的 options 字符串解析 |
| `starsword_jvmti/src/ss_patch.c` | ss_patch.c — patchDir 预生成补丁加载 / 匹配 |
| `starsword_jvmti/src/ss_patch.h` | ss_patch.h — patchDir 预生成补丁加载与匹配（M2 入口，M0 只加载/校验、不替换） |
| `starsword_jvmti/src/ss_policy.c` | ss_policy.c — 200ms 轮询 config/star_sword/policy.state.tsv |
| `starsword_jvmti/src/ss_policy.h` | ss_policy.h — 策略状态文件（policy.state.tsv）native 侧 200ms 轮询 |
| `starsword_jvmti/src/ss_restore.c` | ss_restore.c — nativecmd 的原字节抓取缓存与 RedefineClasses 回写 |
| `starsword_jvmti/src/ss_restore.h` | ss_restore.h — nativecmd 的"原字节抓取 / 回写"缓存（B 段） |
| `starsword_jvmti/src/ss_seatguard.c` | ss_seatguard.c — I1：每 5000ms 触发一次 Java SeatGuardRuntime.tick()V |
| `starsword_jvmti/src/ss_seatguard.h` | ss_seatguard.h — I1：Java 席位恢复的 native 兜底触发 |
| `starsword_jvmti/src/ss_sha256.c` | ss_sha256.c — 自包含 SHA-256 实现（FIPS 180-4，无第三方依赖） |
| `starsword_jvmti/src/ss_sha256.h` | ss_sha256.h — 自包含 SHA-256（FIPS 180-4）接口 |
| `starsword_jvmti/src/ss_ticktrigger.c` | ss_ticktrigger.c — E6：冗余触发（MethodEntry -> JNI 调 Java patrol）实现 |
| `starsword_jvmti/src/ss_ticktrigger.h` | ss_ticktrigger.h — E6：冗余触发（MethodEntry -> JNI 调 Java patrol） |
| `starsword_jvmti/src/ss_types.h` | ss_types.h — starsword_jvmti 共享类型 / 常量 / 全局状态 |
| `starsword_jvmti/src/ss_util.c` | ss_util.c — 跨平台小工具实现 |
| `starsword_jvmti/src/ss_util.h` | ss_util.h — 跨平台小工具（字符串 / 文件 / 时间 / 线程 id / 原子计数） |
| `starsword_jvmti/src/ss_verify.c` | ss_verify.c — M-E：周期完整性检测（GetBytecodes 方法字节码指纹）+ 自动恢复 |
| `starsword_jvmti/src/ss_verify.h` | ss_verify.h — M-E：周期完整性检测 + 自动恢复（verify 线程） |
| `starsword_jvmti/src/ss_watchdog.c` | ss_watchdog.c — M5：常驻 hook 防覆盖（watchdog）实现 |
| `starsword_jvmti/src/ss_watchdog.h` | ss_watchdog.h — M5：常驻 hook 防覆盖（watchdog） |
