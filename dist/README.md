# 发布产物与下载

> 正式下载请走 GitHub Releases：<https://github.com/jkoyli/star_sword_mod/releases>
> 最新版直链：<https://github.com/jkoyli/star_sword_mod/releases/latest/download/star_sword_mod-2.6.3.JAR>
>
> 本目录保留发布包副本与 SHA-256 表，便于在仓库内核对；新版本由 `v*` 标签触发
> `.github/workflows/release.yml` 自动发布。

| 版本 | 文件 | SHA-256 | 内容摘要 |
|---|---|---|---|
| 2.6.3 | [star_sword_mod-2.6.3.JAR](star_sword_mod-2.6.3.JAR) | `f6227ceaaae94cf29143128f0b66b3150c53f1f1b66887a8ec0f044eb7254c62` | 3,779,391 B。**P1 假死屏闭环 + P2 closeall + P3 第三档准入制 + P4 拦截面 + P5 控制面 + P6 六页编辑器 + P7 文档**：默认仍 `coexist`；`deathtrap.closeall=off`、`pluginguard.tier=1`、`learn=auto`、`threadguard=off`。P1 判据（DeathScreen 快速命中 / 行为+60tick≥3）、入口拦、KeyboardHandler priority 2000、HUD 走 `RenderGuiEvent.Post`；P2 on 时每 tick 清 screen、不触发反击；P3 `tier=3` 对 `mods/` 未白名单 jar 全向量拦截（V1 不可逆，重启复位），W1/W2/W3 与 E1–E7 豁免，限流 3/60s、20/session；P4 F1/F5 为真实 native hook（47 槽 JVMTI 锁 + 注入 API/Agent_OnAttach/GetEnv，默认 report/audit），F2/F3/F4/F6/F7/F8 仍按各自文档状态；P5 native 权威 `mechanic.state.tsv` + 面板 `control=`；P6 `dist/policy-editor.cmd` 双击，六页签（档位/开关总表/第三档/targets/启动参数/诊断）。内嵌 `starsword/native/win-x64/starsword_jvmti.dll` **496,465 B**、sha256 `924e8aa1354c3470b026c80309cb7c79614a6995cdc5a6c3293b74f4143e9a94`（`build-p0-2b`）；内嵌 `agent/star_sword_agent.jar` 1,095,364 B（sha256 `4b659b6f6aee32e15c742e3912f6ffae20ca3751e7c49897474a2aa2f79295c6`）；内嵌 early companion `early/star_sword_early.jar` 28,922 B（`Automatic-Module-Name: star.sword.early.a`）；`mods.toml` 版本 2.6.3；`Main-Class` 保留。**已知未验证：① 真机双击编辑器与真实 Forge 进程内六页签；② P1 真实死亡屏/panic 时序；③ P3 第三档真机全向量（仅离线 T1–T8）；④ P4 F1/F5 native hook 已实装并通过离线夹具，未做真机；F2/F4/F6/F7 仍为判定层/计划；⑤ 本版 DLL 未做真机 attach。** **2.6.0 已撤回**：2.6.0 的 dist 是手工 staging，未跑 `reobfJar`（SRG 引用仅 10 个类），运行期会 `NoSuchMethodError`；2.6.3 用 `gradlew jar reobfJar` 重建（SRG 引用 129 个类）；2.6.3 另修：编辑器第三档开启不再依赖扫描；**修关键自毁 bug**——Forge 生产环境 CodeSource 是 union: URL 时 SelfExempt.selfJar() 返回 null，导致 W2 失效、第三档把自己的 jar 打空（DispatchCommand.build() 变 return null → RegisterCommandsEvent NPE 崩溃）；现支持 union:/jar:/file: 解析，并加 E3 类级硬豁免、`hasSelfIdentity()` 自检失败拒绝执行、命令注册崩溃隔离。**2026-12-14 原地重打（同一版本）**：修复编辑器启动参数在找不到 native DLL 时仍输出失效 `-agentpath` 的问题（旧逻辑在 `C:\Windows\System32` 工作目录会生成不存在的路径，导致 JVM 初始化失败、日志只有几行）；现在会改用 `-javaagent` 或从发布 jar 提取内嵌 DLL；`--self-test` 203/203。**2026-12-14 23:35 再次原地重打（同一版本）**：修复机制面板危险区在 native 模式下的编辑自锁（开关默认关闭时被自身当前值当成闸门，面板误报“需要管理员权限”且无法打开）；现编辑准入只保留 OP、持剑与限频，native 执行面判定不变；`CtrlPlaneTest` 37/37、`MechanicDangerousTest` 111/111。**2026-12-15 01:46 再次原地重打（同一版本）**：实装 F1 JVMTI 47 槽 native 锁与 F5 注入 API/Agent_OnAttach/GetEnv native hook（默认档位不变、与第三档白名单解耦；attachguard 覆盖 `GetProcAddress` 路径，native direct call 仍未覆盖）；含玩家身份守卫/selfheal 原型（默认 off）；`--self-test` 211/211、`PolicyEditorTest` 236/236、native selfcheck 648 项。**2026-12-16 11:19 再次原地重打（同一版本）**：早进场 companion 加 `Automatic-Module-Name: star.sword.early.a`（provider 实例化抢前）、marker/属性/T-1 预启动前移到 clinit、`EarlyExecGuard` 默认开启（窗口默认 0 整局，`off` 可关）；native 换为 `build-timing`（TLS 修复，491,799 B）；`--self-test` 210/210、`EarlyExecGuardTest` 30/30。 |
| 2.5.1 | [star_sword_mod-2.5.1.JAR](star_sword_mod-2.5.1.JAR) | `de55c896452735a71acb0b7425fbda10fd106d03c9a324cea7a7621d65f47454` | 3,325,295 B。**策略编辑器：每档位中文说明 + 校验可操作**：11 个开关的每个档位值都有 `valueDocs`（做什么/什么时候用/代价），每个开关有 `scopeDoc`（管什么/不管什么），三种模式有 3–5 行 `modeDocs`（含“代价”）；模式页三张卡片直接显示全文；开关总表选中行下方显示 scope + 当前值说明，值下拉/当前值 tooltip 同步；校验错误改为结构化 `code+params`，保存失败对话框为中文原因 + 修复建议 + `[去 targets 页添加]` / `[改为 defend 并保存]` / `[取消]`；`purge` 缺 targets 时保存按钮禁用并在卡片内红字提示、不弹窗。**规则不变：purge 仍需至少 1 个 targets。** 内嵌 `starsword/native/win-x64/starsword_jvmti.dll` **437,605 B**、sha256 `756fe5077a58fc40d09c7fb49bbd81a76e33c5f02e8aa502c1ab3482c52bcdf8`（含 I1/I2 的 seatguard/heartbeat/自保护命令）；内嵌 `agent/star_sword_agent.jar` 1,087,052 B；`mods.toml` 版本 2.5.1。**已知未验证：真机双击编辑器与真实 Forge 进程内的编辑器 UI；本版 native DLL 未做新的真机 attach 验收。** |
| 2.5.0 | [star_sword_mod-2.5.0.JAR](star_sword_mod-2.5.0.JAR) | `2cf1317be7bb1ef712a17a2e613efa8355f36b08ac232ad2aacc101bbb1de36f` | 3,239,287 B。**启动时序层 + 双击策略编辑器**：`policy.json`（coexist/defend/purge，`override > mode > default`，坏文件回落 coexist，主动清除强制回落并记 `policy.forced coexist`）、`PolicyCatalog` 唯一开关总表、200ms 热加载、`policy.state.tsv` native 200ms 轮询 + `policy.status` 命令；`order.premain=first|later` / `pluginsSeen` / `pluginJars` 进 `agent status`；ITDS/ITS 服务层只点火（`candidates()`/`transformers()` 恒空）；P2 抢跑者 jar 静态识别（`sha12 + interfaces`）；P3 pluginguard（tags / 批量 / 四态 / 链序拒绝 / keepclinit）；P4 selfguard（基线/restore/三通道）；P5 T1–T5 离线夹具。**同一个 jar 带 `Main-Class`；启动编辑器请双击 `dist/policy-editor.cmd`，不要双击 `.JAR`**——Windows 的 `.jar` 关联常指向 Java 8 的 `javaw`，会报 `UnsupportedClassVersionError`（class 61 vs 52）；`.cmd` 会自动找 JDK 17 并用 `--self-test` 预检。（纯 JDK Swing，不加载 MC/Forge，不改 `mods/*.jar`）。内嵌 `starsword/native/win-x64/starsword_jvmti.dll` **417,762 B**、sha256 `596880f49b5bb09c722c6a7080f4cd0c900dbd684e006b96a621ed4c2411d724`（MinGW gcc 16.2.0 + CMake/Ninja 从当前源码构建，目录 `native/starsword_jvmti/build-250`，含 `ss_policy.c`；构建成功、非直编）；内嵌 `agent/star_sword_agent.jar` 1,087,052 B。**默认姿态 coexist（只记录，不主动清除）**。**已知未验证：① 真机启动顺序自检（`order.premain=first` 在真实 Forge 客户端/服务端的表现）；② 黏性 T1–T5 真机版（FreshLoader/attachLate 实际 5s 时序）；③ 编辑器双击（**已定位**：`.jar` 关联到 Java 8 会 `UnsupportedClassVersionError`，改用 `policy-editor.cmd` 后命令行验证通过、GUI 进程可拉起；真机手动双击待确认）；④ 本版 native DLL 未做真机 attach 验收。** |
| 2.4.1 | [star_sword_mod-2.4.1.JAR](star_sword_mod-2.4.1.JAR) | `f9b69a0bb61474f41c3047eb7812aaadaaeb6c2a0eea26b7fd55964795815bba` | 2,876,461 B。2.4.0 之后工作树的快照发布。**新增「危险区面板」**：机制面板（M）的攻击栏/移除栏底部各加一节红字「危险区」，三条开关（`attack_dispatch_hollow`、`attack_dispatch_swapcontainer`、`attack_remove_including_players`）**默认全关**、需 OP（`star_sword.mechanic.dangerousOpLevel`，**默认 ≥ 2**）、每会话限 3 次、**重启即恢复默认**；服务端在攻击那一刻再做一次权限/目标/潜行门校验。**「管理员定向处置」（dispatch，2.4.0 引入、本版沿用）**：点名 jar / 默认关 / `--confirm` / 逐条日志 / 重启即撤销；`hollow`、`swapcontainer`、`remove_including_players`。native CFLH **优先在 C 侧生成打空字节**（`source=nativeGenerated`），失败回退 Java 预生成/原字节。内嵌 `starsword/native/win-x64/starsword_jvmti.dll` **319,149 B**、sha256 `2501ab30e932399243a16c627c4f266470716b5b98198292a7b5031fc05c2cdb`（MinGW gcc 16.2.0 从当前源码直编，源集含 `ss_hollow.c` + `ss_hollowgen.c` + MinHook；本机 CMake/Ninja 的 try-compile 在本会话沙箱内会挂住，故改用与 CMakeLists 等价的 gcc 命令直编）；内嵌 `agent/star_sword_agent.jar` 1,087,052 B。**已知未验证：① 危险区面板的真机交互（M 面板点击 / 潜行攻击触发）未在真机验收；② dispatch 的 D1–D5 与 dist 冒烟均在 workspace 等价 Forge 1.20.1 专用服完成，未在 `C:\mcv` 原服复跑；③ 本版 native DLL 未做真机 attach 验收。** |
| 2.4.1-cosmic-on | [star_sword_mod-2.4.1-cosmic-on.jar](star_sword_mod-2.4.1-cosmic-on.jar) | `3fcc8f3f90443ba0b8d4d9d66b637db045f69e3eefdd4df394d2ccc853b8883d` | 3,022,671 B。**当前工作树（A2/B/D/E）特化构建：宇宙特效默认开启**（`star_sword.fx.cosmic` 默认 true，仅本包；源码默认仍为 false）。内嵌新 native DLL 407,992 B / sha256 `454028c8c12be25cb0a7ba4e41ece5c25de8064ecbecdff0ab338532cddd1961`。**未做真机验证。** |
| 2.4.1-cosmic-off | [star_sword_mod-2.4.1-cosmic-off.jar](star_sword_mod-2.4.1-cosmic-off.jar) | `6f9b4c26323a4e11067054c2152de063f8d56b196724ece239c6d3a1330a212f` | 3,022,680 B。同一工作树的**特效默认关闭**变体（标准默认，`star_sword.fx.cosmic` 默认 false）；内嵌同上新 native DLL。**未做真机验证。** |
| 2.4.0 | [star_sword_mod-2.4.0.JAR](star_sword_mod-2.4.0.JAR) | `da66632b83434bd4f192c849be6f57449b96c674dcd9caa524ff49d72ba9d424` | 2,850,908 B。**管理员定向处置（dispatch）**：点名 jar / 默认关 / `--confirm` / 逐条日志 / 重启即撤销；`hollow`、`swapcontainer`。native CFLH **优先在 C 侧生成打空字节**（`source=nativeGenerated`），失败回退 Java 预生成/原字节。内嵌 `starsword/native/win-x64/starsword_jvmti.dll` **301,904 B**、sha256 `04cc6a97a344257ec884b02927c8e4bc862e4a870415e5290f6ff65cd881ae17`（MinGW gcc 直编，含 `ss_hollow.c` + `ss_hollowgen.c`）；内嵌 `agent/star_sword_agent.jar` 1,087,052 B。**边界：A 段真机死亡→复活→重进已跑通（清剑等宽限过期后 `/kill`，收到 Respawn，重进成功）；B 段 D1–D5 只在 workspace 等价 Forge 1.20.1 专用服跑过，不是 `C:\mcv` 原服；native 生成已在真实 Forge 服务器命中 `source=nativeGenerated`；本 dist 只在 workspace 等价服做过启动/命令面冒烟，未在客户端冒烟。** |
| 2.3.30 | [star_sword_mod-2.3.30.JAR](star_sword_mod-2.3.30.JAR) | `31d9002c2ec55a3ab6feb5e1569330f2121d0a4bbe40628e37a3abf415c313cd` | 上一版：防移除链 E0–E3 + E6 + E5 客户端兜底；内嵌 0.4.0-e6 native DLL（213,445 B）。 |
| 2.3.28 | [star_sword_mod-2.3.28.jar](star_sword_mod-2.3.28.jar) | `805c4e136c7d05e0028eda44f955ce681330a46d2f5091d250877447650c1370` | 出站 channel 层拦截 + 容器巡检/重挂载看门狗 + 静态容器身份隔离。 |
| 2.3.27 | [star_sword_mod-2.3.27.jar](star_sword_mod-2.3.27.jar) | `d03542d6c68b2f4e257601be64756bb55ff668b70c2bd56a16a1655cf237981c` | 移除两档化 + Flashfur 崩溃修复 + 静态容器身份清扫。 |

> 扩展名说明：本目录的发布包由 `gradlew distJar` 生成为大写 `.JAR`，
> 已内嵌 DLL；`build/libs/` 里的是小写 `.jar` 生产/开发包，两者不要互相改名。
> 早进场伴随包固定名为 `star_sword_early.jar`（无版本后缀），与主包内嵌的
> `early/star_sword_early.jar` 逐字节一致；`distJar` 会自动生成它。

## 2.6.3 附件清单（双 jar）

| 文件 | 大小 | SHA-256 | 用途 |
|---|---|---|---|
| [`star_sword_mod-2.6.3.JAR`](star_sword_mod-2.6.3.JAR) | 3,779,391 B | `f6227ceaaae94cf29143128f0b66b3150c53f1f1b66887a8ec0f044eb7254c62` | 主模组包（大写 `.JAR`，内嵌 native DLL、agent 与 `early/star_sword_early.jar`） |
| [`star_sword_early.jar`](star_sword_early.jar) | 28,922 B | `ab5badc70579fdc960b6dd32b5fd0217b15bfdd24ad56e020087d5dc180f3387` | 早进场 companion（ITS 服务 `EarlyEntryService`；`Automatic-Module-Name: star.sword.early.a`；无 `mods.toml`）。**必须与主包一同放入 `mods/` 才能首启即 ITS 早进场** |
| `star_sword_mod-2.6.3.sha256` | 416 B | — | 主包机器可读记录（大小 / jar sha / 内嵌 DLL sha） |
| `star_sword_early.jar.sha256` | 384 B | — | 早进场包机器可读记录（大小 / jar sha / 内嵌位置） |

GitHub Release 只上传当前 tag 版本的四项：`star_sword_mod-2.6.3.JAR`、
`star_sword_mod-2.6.3.sha256`、`star_sword_early.jar`、`star_sword_early.jar.sha256`
（`.github/workflows/release.yml` 从 tag 推导版本，不再使用 `dist/star_sword_mod-*` 通配）。

**两个 jar 一起放 `mods/` 才首启即早进场**：`logs/star_sword_early.marker` 存在、`entry.selected=its`。
只放主 jar 时主包仍内嵌同一份 companion 并会自动部署到 `mods/`，但首次启动走运行期 attach fallback
（`entry.fallback`），下一次启动才 ITS 早进场。主包内嵌副本与随附 jar 同 sha256，均来自同一次 `distJar` 构建。

## 直接下载

- Releases 页面：<https://github.com/jkoyli/star_sword_mod/releases>
- 最新版直链：
  - 主包：<https://github.com/jkoyli/star_sword_mod/releases/latest/download/star_sword_mod-2.6.3.JAR>
  - 早进场包：<https://github.com/jkoyli/star_sword_mod/releases/latest/download/star_sword_early.jar>
- 仓库内副本：[`star_sword_mod-2.6.3.JAR`](star_sword_mod-2.6.3.JAR)、[`star_sword_early.jar`](star_sword_early.jar)

## 安装

1. Minecraft 1.20.1 + Forge 47.x；
2. 把 `star_sword_mod-2.6.3.JAR` 与 `star_sword_early.jar` **一同**放进 `mods/`
   （客户端与服务端都要装；单人游戏装客户端即可）。`star_sword_early.jar` 保持固定文件名，不要加版本后缀；
3. 只放主 jar 也可用：首次启动自动部署 companion 并走运行期 attach fallback，下一次启动才 ITS 早进场；
4. 断根相关指令/开关见 [`docs/sever-commands.md`](../docs/sever-commands.md)；
5. 同一份主 jar 可双击打开**策略编辑器**（需要 JDK 17 + `javaw`；也可 `javaw -jar dist\star_sword_mod-2.6.3.JAR --game-dir <dir>`）。
   策略 JSON 默认读写 `<mods>/config/star_sword/policy.json`（无则用 `config/star_sword/policy.json`），state/trust 仍在游戏目录
   `config/star_sword/*`；界面右上角 **创建配置文件夹** 可在模组目录创建并写入 `policy.json`。不碰 `mods/*.jar`；
   策略/开关表见 [`docs/policy.md`](../docs/policy.md)。

## 管理员处置（dispatch，2.4.0）

> 这是管理员定向处置，不是默认防御行为。完整实现与边界见
> [`docs/dispatch.md`](../docs/dispatch.md)。

五条硬条件：

1. **点名**：只处理管理员显式给出的 jar 路径 / SHA-256，或 `--classes` 点名的类；
2. **默认关**：dispatch 默认不启用；没有 `--confirm` 只打印计划，不写任何字节；
3. **`--confirm`**：执行处置的唯一入口；
4. **逐条日志**：目标 jar、类名、方法数、失败原因逐条写入 `logs/star_sword_mod_1785589476.log`；
5. **重启即撤销**：只对本次进程生效，不改目标 jar，**不回退目标已经写入存档的内容**。

补充：`swapcontainer` 换的是服务端共享容器（其它模组也会看到新容器），只对本次进程生效、重启恢复；
`loadclass` 是验收门控命令（需 `-Dstar_sword.dispatch.testload=true`），不属于生产命令面。

## 默认姿态（2.6.3：coexist）

| 开关 | 默认 | 说明 |
|---|---|---|
| `policy.mode` | `coexist` | **只记录，不主动清除**；主动清除档在 coexist 下强制回落并记 `policy.forced coexist` |
| `attachguard` | `audit` | 只记录运行期 java agent；`block` 需显式开启（restart） |
| `exitblock` | `log` | 只记录 exit/halt；`block` 需显式开启（restart） |
| `pluginguard` | `report` | 只扫描/打标；`neutralize` 需显式 + targets SHA-256（restart） |
| `seatguard` | `readd-own` | 只加回我方席位，不摘外来（hot） |
| `selfguard` | `report` | 只记录关键类字节变化；`restore` 需显式开启（hot） |
| `deathtrap.counter` / `deathtrap.yield` | `report` / `on` | 死亡陷阱默认只报告/礼让原生屏（hot） |
| `deathtrap.closeall` | **`off`** | 无条件关屏总闸；开即所有界面打不开，关掉立即恢复（hot） |
| `pluginguard.tier` / `learn` | `1` / `auto` | 第三档默认关；`tier=3` 才是准入制全向量拦截（hot） |
| `jvmtilock.mode` / `daemon` | `report` / `on` | JVMTI 47 槽默认只报告；native 守护默认开（restart） |
| `serviceGuard` / `eventgate` / `mixinguard` / `injectguard` / `fieldguard` / `libguard` / `renderguard` | `report` | 2.6.3 拦截面默认只记录 |
| `threadguard` | **`off`** | 线程清理默认关；`interrupt` 才动作，绝不用 Thread.stop |
| `contractl2` / `s3` | `dryrun` / `dryrun` | 只写计划/只审计（hot） |
| `dispatch` 执行 | 关 | 无 `--confirm` 只出计划 |
| 危险区三条开关（hollow / swapcontainer / 移除不豁免玩家） | 关 | 2.4.1 起上机制面板；OP 门控（默认 OP ≥ 2）、每会话限 3 次、重启即恢复默认 |
| `loadclass` 测试命令 | 不注册 | 仅验收服显式开启 |

## 说明

- 本目录只放发布用构建产物，源码构建见仓库根 [`README.md`](../README.md)。
- 每个版本的 SHA-256 以本表为准；校验命令（PowerShell）：
  `Get-FileHash -Algorithm SHA256 .\star_sword_mod-2.6.3.JAR`、
  `Get-FileHash -Algorithm SHA256 .\star_sword_early.jar`
- 各版本的 `.sha256` 是机器可读记录（jar 大小 / jar sha / 内嵌 DLL sha），
  与上表冲突时以对应版本的文件为准（当前版为 `star_sword_mod-2.6.3.sha256`）；
  早进场包对应 `star_sword_early.jar.sha256`（大小 / sha / 内嵌位置，当前版与主包内嵌副本一致）。
- 目录结构、可再生成文件、清理命令见 [`docs/workspace-map.md`](../docs/workspace-map.md)。

