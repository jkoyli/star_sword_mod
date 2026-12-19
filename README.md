# 星辉剑 · star_sword_mod

> Minecraft **1.20.1** / **Forge 47.x** 的「管理员武器」模组：一把剑 + 一套可观测、可降级的
> 攻击 / 防御机制，用于在多人服务器中对抗**恶意模组对玩家血量、死亡判定、实体存在性与移除通道的接管**。
>
> *An admin weapon mod for Minecraft 1.20.1 Forge. It ships a sword plus observable, degradable
> attack/defense layers that keep a player's health, death state and entity presence authoritative
> when another mod (or transformer) tries to take them over.*

## 定位与权限（第一原则）

> **本模组是服务器管理员的工具，对所在 JVM 实例拥有最高权限。**
>
> 实例内的任何组件都在处置范围内：其他模组、ModLauncher 服务
> （`ITransformationService` / `ILaunchPluginService` / `ITransformerDiscoveryService` / `IModLocator`）、
> 运行期 agent、类加载器、实体、容器结构、存档数据。
>
> 我们不以"不碰别人"为约束。约束是另外三条：
> **① 点名**（操作对象必须明确，不做无差别扫描误伤）、**② 可观测**（逐条日志：目标、方法数、失败原因）、
> **③ 可撤销**（只对本次进程生效，重启即恢复；不修改对手 jar 文件）。
>
> 危险能力**默认关闭**，由管理员显式开启；面板/命令/配置文件都是入口。详见
> [管理员定向处置](docs/dispatch.md) 与 [共享契约保护设计](_research/01-调研/05-攻击层级/共享契约保护-设计.md)。

**进场层**：本模组在所有可用的最早时机进场——`-javaagent`/`-agentpath`（premain，早于 Launcher）、
ModLauncher 服务层（与"抢跑"的对手同级）、Forge mod 层。
"在 mod 发现之前就跑代码"的服务层 jar 属于**可观测、可处置**对象，不是不可触碰的前提。

| 项 | 值 |
| --- | --- |
| 当前版本 | **2.6.3**（`gradle.properties` 的 `mod_version`） |
| 正式下载 | [**GitHub Releases**](https://github.com/jkoyli/star_sword_mod/releases) · 直链 [`star_sword_mod-2.6.3.JAR`](https://github.com/jkoyli/star_sword_mod/releases/latest/download/star_sword_mod-2.6.3.JAR) + [`star_sword_early.jar`](https://github.com/jkoyli/star_sword_mod/releases/latest/download/star_sword_early.jar)（两个 jar 一起放 `mods/`；主包内嵌 native DLL，含 native CFLH；策略编辑器请双击 `dist/policy-editor.cmd`） |
| 运行环境 | Minecraft 1.20.1 · Forge 47.x · JDK 17 |
| 构建 | Gradle 8.14.x（wrapper 已带）+ JDK 17 |
| 许可 | All Rights Reserved（见 [许可与声明](#许可与声明)） |

**下载**：优先用 [Releases](https://github.com/jkoyli/star_sword_mod/releases)（每个版本附主包
`star_sword_mod-<ver>.JAR`、随附的 `star_sword_early.jar` 及各自 `.sha256`）；Release 只上传当前 tag
版本的附件。仓库 [`dist/`](dist/README.md) 保留发布包副本与校验表，仅供核对。`dist/` 里是发布包（主包大写 `.JAR`，
早进场伴随包固定名 `star_sword_early.jar`），`build/libs/` 里是本地开发包（小写 `.jar`），两者不要互相改名。

## 2.6.3：假死屏闭环 / 第三档 / 拦截面 / 控制面

> 默认姿态仍是 **coexist**：不做主动清除；独立拦截基线 `attachguard=block`、`jvmtilock.mode=error`、`injectguard=deny` 不随 mode 降级。以下能力全部有开关、有计数、失败 fail-open；
> 唯一不可逆是 **V1 已 hollow 的类**（只对本次进程，重启完全恢复）。

- **P1 假死屏闭环**：`DeathTrapJudge` 同时支持“快速命中（DeathScreen + 权威血量>0）”与
  “行为判据 + 60 tick 内 ≥3 次重复”；`MinecraftSetScreenMixin` 在入口拦，`KeyboardHandlerKeyMixin`
  以 priority 2000 接 panic，HUD 改走 `RenderGuiEvent.Post`（不再 setScreen 提示屏）。
- **P2 无条件关屏总闸**：`deathtrap.closeall=off|on`，默认 **off**。on 时每 client tick 清空
  `screen` 字段，无视白名单/TTL/血量；HUD 常驻“ALL SCREENS CLOSED”；不触发反击；关掉开关立即恢复。
- **P3 第三档准入制**：`pluginguard.tier=3` 时，`mods/` 下不在 W1/W2/W3 白名单里的 jar 会被
  **立即全向量拦截**（V9→V8→V4→V5→V1→V2→V3→V6→V7→V11→V10）。完整后果见
  [`docs/learn.md`](docs/learn.md) 与编辑器“第三档”页；**包括你没有主动怀疑过的模组**。
  - 编辑器「第三档」页可直接操作白名单/黑名单：**取消黑名单（加入白名单）**= 往
    `config/star_sword/trust.jsonl` 写完整 SHA-256 + 路径（W3）；**加入黑名单（移出白名单）**=
    删除对应 trust 条目变回未授权；**没有独立的持久化黑名单**，黑名单 = tier=3 下未授权状态。
    W1 平台 / W2 本模组（含同目录 `star_sword_early.jar` companion）受保护、不能加入黑名单；
    tier=1/2 也可编辑 trust.jsonl，但只有 tier=3 才执行拦截（只有 tier=3 才显示“已拦截”）。
    写盘前确认框列出 jar 名/SHA-12/数量/操作后状态，并提示运行中代价
    （加入白名单会撤销已执行的 V2–V9/V11、V1 不可逆；移出白名单后已加载类可能被处置、V1 不可逆、重启才完全恢复）。
- **P4 拦截面**：F1 JVMTI 47 槽 native 锁、F5 注入 API / Agent_OnAttach / GetEnv native hook
  已实装（独立基线 `attachguard=block` / `jvmtilock.mode=error` / `injectguard=deny`，可显式 override 降级）；F2 服务表、F3 事件闸门、F4 Mixin handler 抹除、
  F6 字段/原生库/线程、F7 渲染层（不白屏）、F8 nativecmd 仍按各自文档标注的判定层/API 状态。
  三态对照见 [`docs/echoes-adopted.md`](docs/echoes-adopted.md)。
- **P5 控制面**：native 持有 `config/star_sword/mechanic.state.tsv` 权威状态；Java 面板只做薄视图，
  顶部显示 `control=native|java-fallback|degraded`。
- **P6 双击编辑器**：双击 `dist/policy-editor.cmd`（自动找 JDK 17 + `--self-test`），六页签：
  档位 / 开关总表 / 第三档 / targets / 启动参数 / 诊断。
- **编辑器启动参数修复（2026-12-14 重打）**：找不到可用 native DLL 时不再输出失效的 `-agentpath`
  （旧逻辑在 `C:\Windows\System32` 工作目录会生成不存在的路径，导致 JVM 初始化失败、日志只剩几行）；
  改为只输出 `-javaagent`，或优先从发布 jar 提取内嵌 DLL。
- **危险区编辑自锁修复（2026-12-14 重打）**：危险区三条此前在 native 模式下把“该开关自己的当前值”
  当编辑闸门，默认关闭时无法从 off 切到 on，面板还误显示「需要管理员权限」；现编辑准入只保留 OP、
  持剑与限频，native 执行前仍按权威状态表判定。
- **一劳永逸的边界**：运行期处置只对本次进程生效；除本模组 `config/star_sword/` 下的策略/状态文件外，
  不改磁盘 jar、存档、注册表、启动器配置；重启后运行期处置完全恢复（V1 已 hollow 的类也随进程结束恢复），
  管理员写下的配置/状态则保留，需手动恢复默认。

## 功能概览

### 攻击侧（星辉剑）

- **伤害与切换**：剑攻击 / 星辉伤害两条独立链路，开关与数值可在机制面板逐项控制。
- **反射之符**：以目标自身的写入路径反打，不依赖目标模组的类名。
- **死亡锁**：对目标持续压制死亡判定，直至移除完成。
- **移除与断根**：两档移除（`VANILLA` / `LIST`）；`LIST` 走「字段级身份清扫 + 回读验证」，
  不依赖任何 `remove` 方法；`/starsword root <目标>`、`/starsword rootclass <类>` 做整类断根。

### 防御侧（不被弄死）

- **权威血量**：堆外存储 + 数据项代理，读 / 写 / 发包三处天然收口；协议层只做显示对齐。
- **死亡语义解耦**：`HealthJudgement` 是唯一死亡裁决，不再被外部替换的 `getHealth()` 牵着走。
- **注入自检**：Mixin 失败会进失败表并可查询，不会静默 WARN。
- **出站与通道**：`legit-only` 移除包过滤、Netty channel 层拦截、容器巡检与重挂载看门狗。
- **防缴械（E 段）**：开关/备份不再在玩家 NBT，改存 `config/star_sword/antidisarm/`（`state.tsv` + `backup/<uuid>.bin`）；
  恢复只直写快捷栏槽 0 并 `selected=0`；被缴械时优先取消 `Player.drop` 源头；旧键登录时迁移并删除。
  细节与离线验收见 [`docs/antidisarm-store.md`](docs/antidisarm-store.md)。
- **防移除链 E0–E3 / E6 / E5**：存在性权威、恢复与验证、native 字段写闸门与备份回灌、客户端存在性兜底。

### 注入通道

| 通道 | 状态 | 说明 |
| --- | --- | --- |
| Mixin | 默认 | 编译期织入，失败可见 |
| Java agent | 默认开（`bridge`） | 从独立进程 attach，方法层注入；可 `-PssAgent=0` 关闭 |
| JVMTI + native | 可选分发 | 2.5.0 起 dist 包内嵌 DLL（2.6.3 为 `build-260`，含 native CFLH 与 policy.state.tsv 200ms 轮询）；三件套见 [`native/README.md`](native/README.md) |

#### 让启动期生效（推荐）

运行期 attach 只能当兜底：一旦上了 attach 守卫（⑩），**启动期是唯一可靠入口**。三步：

```powershell
# 1) 生成启动参数（只打印，不写文件；路径按实际安装位置计算并校验存在）
powershell -ExecutionPolicy Bypass -File tools\gen-launch-args.ps1 -Target forge-client
powershell -ExecutionPolicy Bypass -File tools\gen-launch-args.ps1 -Target forge-server -GameDir C:\mcv\server

# 2) 把输出的两行粘进启动参数：
#    服务端 -> <gameDir>/user_jvm_args.txt（一行一个参数）
#    客户端 -> 启动器的 JVM 参数框（HMCL/PCL 可用 -GameDir 指定游戏目录）

# 3) 重启后 /starsword agent status 应显示 进场方式: STARTUP_AGENTPATH / STARTUP_JAVAAGENT
```

参数串由 Java 侧单点生成（`NativeChannel`），脚本不另写一套格式；档 5（进程内自附加）才需要
`-Djdk.attach.allowAttachSelf=true`（`-IncludeSelfAttach` 才输出，默认注释）。
启动期 `-javaagent` 默认 `watchdog=0`：premain 的修复线程会在 mod 加载期 retransform，
实测会打挂 Forge EventBus（详见 docs §5.10 的说明）。细节与 EntryMode 全表见
[`docs/jvmti-native.md`](docs/jvmti-native.md) §5.10。

### 启动时序与一劳永逸

**目标：每次启动，在对手第一行代码执行前让它不存在。** 四件套缺一不可：

1. **premain 最先**：`-agentpath`/`-javaagent` 在 `-jar` 之前；`agent status` 显示
   `order.premain=first`。编辑器/`tools\supervisor` 会检查；
2. **persist 跨重启**：目标清单、基线、策略写 `config/star_sword/*`，重启先读再处置；
3. **整组打空**：目标 jar 的全部插件型类 + auto-selfheal 候选，方法体→默认返回，
   `<clinit>` 由 `keepclinit` 控制，`<init>` 保留；
4. **链尾保证**：`attachguard=block` 已武装或自证链尾；否则 `refuse reason=chain-order`，
   非 premain 记 `unavailable reason=no-premain`。

JVMTI 链序 = env 创建顺序，**最后说话**；`redefineClasses` 走 CFLH 且返回值被采纳，
这是唯一“拒绝”抓手。对手 5s 一轮摘服务席位、FreshLoader 从 jar 重载、AgentRescan 晚 attach
都已在设计里；native agent 不在 `TransformerManager` 里，席位清扫碰不到。
完整表与判据见 [`docs/boot-timing.md`](docs/boot-timing.md)。

### 对称性

我们承认这是**同一层能力**：对手能做的（服务层抢跑、late attach、改字节），我们也在做；
区别只在于三条约束——**点名、可观测、可撤销**。因此：

- 不把“保住服务席位”当目标（5s 内被摘是预期，丢席位记 `seat.stripped`）；
  `seatguard=readd-own`（默认）只加回**我方**席位，不摘别人；要摘外来得显式
  `strip-foreign` 并点名 targets，且这是消耗战；
- 不假装“永久生效”：所有处置只对本次进程，重启复位；
- 不把 `neutralized` 和 `contested` 混为一谈：链序不满足就报 contested/unavailable。

### 默认共存（coexist）

默认 `mode=coexist`：**不做主动清除**；独立基线仍拦截（`attachguard=block` / `jvmtilock.mode=error` / `injectguard=deny`），仅显式 override 可降级。coexist 下若出现主动清除档
（`pluginguard=neutralize` / `seatguard=strip-foreign` / `deathtrap.counter=hollow` /
`contractl2=block` / `s3=enforce`），运行时会强制回落到安全值并记 `policy.forced coexist`。
要真正处置，必须显式切 `defend`/`purge` 并（对 pluginguard）点名 jar SHA-256。
`selfguard=restore` 不在这份强制回落清单里：coexist 映射给的是 `report`，显式 override
才写回（知情同意），见下一节。
开关总表与热加载见 [`docs/policy.md`](docs/policy.md)。

### 我们只提供能力，不替用户决策（同意模型）

`selfguard=restore` / `pluginguard=neutralize` / `seatguard=strip-foreign` 都可能影响其他
模组的**合法注入/服务**（`restore` 可能顶掉别人的注入，`strip-foreign` 是消耗战，
`neutralize` 需要点名的 targets 且仍可能误伤）。默认全部是保守档：
`selfguard=report`、`pluginguard=report`、`seatguard=readd-own`。

- 用户显式改档即视为**知情同意**：我们不加二次确认弹窗，也不替用户决策；
- 三件保证：**逐条日志**（每次加载/回落/恢复可查，`agent status` 的 `recovery:` 行给出
  `seat=`/`selfguard=`/`channels=`）、**可随时关闭**（hot 项 200ms/5s 内生效，restart 项
  重启生效）、**重启即复位**（运行期处置只改内存字节，不改对手 jar、不加锁、不改名；`config/star_sword/`
  下的管理员配置/状态文件会保留，需手动恢复默认）；
- 建议先 `report` 观察日志再升级；看到 `contested` 就照实上报，不读成 `ok`。

### 双击策略编辑器（2.5.1 起）

发布 jar 的 manifest 带 `Main-Class`，**但请双击 `.cmd`、不要双击 `.JAR`**：

```powershell
dist\policy-editor.cmd C:\mcv\server     # 推荐：自动找 JDK 17 并先自检，再开窗口
# 或
javaw -jar dist\star_sword_mod-2.6.3.JAR --game-dir C:\mcv\server
```

**为什么不能双击 `.JAR`**：Windows 的 `.jar` 文件关联经常指向 **Java 8** 的 `javaw.exe`
（本机实测关联是 `jre1.8.0_481`），而我们的类是 Java 17 字节码，双击会弹
"A Java Exception has occurred"（`UnsupportedClassVersionError`，class file 61 vs 52）。
`policy-editor.cmd` 会依次尝试 `JAVA_HOME`、PATH、常见 JDK 17 安装目录，**先用 `--self-test`
验证这个 Java 真的能跑我们的 jar**，不通过就打印真实原因并停下，不会悄悄失败。

> **启动参数里的 native DLL**：编辑器会按“显式属性 → 工作目录 → 自身 jar 所在目录/仓库根 →
> 游戏目录 → 从自身 jar 提取内嵌库”查找可加载的 DLL；**找不到时只输出 `-javaagent`，不再输出
> 指向不存在文件的 `-agentpath`**（否则 JVM 会在初始化阶段直接退出，导出的日志只有几行，看起来像被清空）。

纯 JDK Swing，不加载 MC/Forge 类；策略 JSON 默认读写 `<mods>/config/star_sword/policy.json`
（`mods` 是编辑器/模组 jar 所在目录，正常安装即游戏 `mods/`；不存在时回退 `config/star_sword/policy.json`），
state/trust 仍在游戏目录 `config/star_sword/*`，不碰 `mods/*.jar`。
主界面右上角有 **创建配置文件夹** 按钮：直接在模组所在目录创建 `config/star_sword` 并写入 `policy.json`。
可以改档位、看开关总表（含 hot/restart）、编 targets/trust、生成 premain 优先启动参数、
看诊断文件；保存原子写，保存时的确认只说明作用范围（只对本次进程、重启复位），
**不替用户决定档位**（显式改档 = 知情同意，见上一节）。

2.5.1 起，编辑器把「解释」也做进 UI：

- **每个开关的每个档位值都有中文说明**（做什么 / 什么时候用 / 代价），并在总表详情区、
  值下拉 tooltip、`docs/policy.md` 同步展示；每个开关还有一句「管什么 / 不管什么」。
- 三张模式卡片直接显示 `modeDocs` 全文（含“代价”），不再只列 id。
- 校验失败改为**可操作**：中文原因 + 修复建议 + `[去 targets 页添加]` /
  `[改为 defend 并保存]` / `[取消]`；`purge` 缺 targets 时保存按钮直接禁用并在卡片内红字提示，
  **不弹窗**。规则不变：`purge` 仍必须先给至少 1 个 64 hex target。

### 视觉与交互

星空流转剑、tooltip 黑洞、彩色闪电、**机制面板**（游戏内 38 项 / 6 组）与**独立 Swing 编辑器**
（`start-editor.bat`，可在游戏外改配置）。
2.5.0 起，同一个发布 jar 还能**双击**打开**策略编辑器**：改策略 JSON（优先
`<mods>/config/star_sword/policy.json`，否则 `config/star_sword/policy.json`）、
开关总表、pluginguard targets、启动参数，见 [`docs/policy.md`](docs/policy.md)。

## 安装

1. Minecraft **1.20.1** + **Forge 47.x**，装 **JDK 17**；
2. 从 [Releases](https://github.com/jkoyli/star_sword_mod/releases) 下载 `star_sword_mod-2.6.3.JAR` 与
   `star_sword_early.jar`，**一同放进 `mods/`**（`star_sword_early.jar` 文件名不要改，不要加版本后缀）；
3. 客户端与服务端都要装（单人游戏只需客户端）；
4. 只放主 jar 也能运行：主包内嵌同一份 `early/star_sword_early.jar`，首次启动会自动部署 companion
   并走运行期 attach fallback（`entry.fallback`），**下一次启动才由 ITS 早进场**；两个 jar 一起放则首启即 ITS 早进场
   （`logs/star_sword_early.marker` 存在 / `entry.selected=its`）。主包内嵌副本与随附 jar 是同一构建产物（sha256 相同）；
5. 断根相关命令与开关见 [`docs/sever-commands.md`](docs/sever-commands.md)。

## 构建

本工程固定用 **JDK 17**（Gradle 8.14.x 不支持更高版本）。仓库**默认不写死** `org.gradle.java.home`
以保持可移植：`build.ps1` 会自动探测 JDK 17 并设置 `JAVA_HOME`，也可用 `STAR_SWORD_JDK17` 指定；
直接调用 `gradlew` 时请先设置 `JAVA_HOME`，或在 `gradle.properties` 里取消注释 `org.gradle.java.home`。

```powershell
# 标准离线构建入口（已验证；-x createMinecraftArtifacts 表示复用已就绪的 MC 工件）
.\gradlew.bat compileJava -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline
.\gradlew.bat jar reobfJar -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline
# 产物：build/libs/star_sword_mod-<ver>.jar（reobf，生产命名空间）

# 开发包：build/libs/star_sword_mod-<ver>.jar
.\build.ps1 clean build

# 依赖已缓存时，跳过所有远程查询
.\build.ps1 --offline build

# 发布包：dist/star_sword_mod-<ver>.JAR + .sha256（自动注入 native DLL）
# 同时自动把主包内嵌的 early/star_sword_early.jar 落到 dist/star_sword_early.jar + .sha256
.\gradlew.bat distJar "-PssNativeLib=native\starsword_jvmti\build-timing\starsword_jvmti.dll" -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline
```

> **构建入口以这两条为准**：`compileJava` 只验编译；`jar reobfJar` 才出可安装产物。
> 不要再用 `javac` + 手工 `jar` 拼接来"绕环境"；若标准命令失败，按真实报错记录为环境缺口。
> （`gradle/local-maven` 只放 `offline-pins.gradle` 自动补的公开 artifact，不手工塞来路不明的包。）

> `maven.neoforged.net` 不通的网络下，`gradle/offline-pins.gradle` 会自动生效：它固定依赖版本并
> 从 `gradle/local-maven/` 补少量缺失 artifact；能正常联网时行为不变。

## 仓库结构

| 目录 | 内容 |
| --- | --- |
| `src/` | 主模组源码（14 个顶层包：攻击、防御、断根、注入自检、网络、渲染等） |
| `agent/` | 嵌入主 jar 的子 agent（Gradle 子项目，产出 `star_sword_agent.jar`） |
| `attacker/` | 敌意 agent 测试夹具，用于验证看门狗能抢回，**不嵌入发布包** |
| `mechanic-editor/` | 独立 Swing 机制编辑器（仅 JDK 17，不依赖 MC/Forge） |
| `native/` | JVMTI + native 三件套：`starsword_jvmti/`（C）、`patch/`、`selftest/` |
| `tools/` | 进程外 attach 器、离线测试、贴图/特效预览、参考脚本 |
| `docs/` | 设计与交接文档，入口 [`docs/README.md`](docs/README.md) |
| `dist/` | 发布产物（`.JAR` + `.sha256` + 版本表） |
| `config/` | 机制配置 JSON 示例 |

## 机制面板：危险区（默认全关）

按 `M` 打开机制面板，**攻击**与**清场**两个标签页底部各有一小节「危险区」。三条都是玩家可操控的
处置能力，语义与回退见 [`docs/mechanic-panel.md`](docs/mechanic-panel.md#危险区3-项默认全关--默认要-op)：

| 开关 | 默认 | 后果 | 回退 |
|---|---|---|---|
| 攻击时打空目标类（方法层）`attack_dispatch_hollow` | 关（op≥2） | 对命中实体的运行时类 `redefine`：连带废掉该类所属模组的全部功能，只对本次进程生效 | 重启服务器 |
| 攻击时重建目标所在容器 `attack_dispatch_swapcontainer` | 关（op≥2） | 替换目标所在维度的实体容器，共享结构、其它模组也受影响 | 重启服务器 |
| 移除不豁免玩家 `attack_remove_including_players` | 关（op≥2） | 移除不再跳过玩家；对方可能卡死/掉线、与复活类模组冲突，不可撤销 | 关开关立即恢复；已移除的需重启/重进 |

- 三条都必须**潜行攻击**才执行（非潜行只记 `dispatch.auto.armed`），同玩家同类 30s 一次、每会话最多 3 次；
- 权限：`-Dstar_sword.mechanic.dangerousOpLevel`（默认 2，0 = 任意玩家）；非 OP 在面板里灰掉，悬停提示「需要管理员权限」；
- 「移除不豁免玩家」**只放宽移除这一层**，血量/死亡/存在性恢复逻辑完全不动；
- 面板开关等价于命令行的 `--confirm`，执行仍逐类日志并提示「如需恢复请重启服务器」。

## 文档

- **总索引**：[`docs/README.md`](docs/README.md)（按「入口 / 手册 / 主题 / 归档」分类，带状态列）
- **当前主线交接**：[`docs/handover-2.6.3.md`](docs/handover-2.6.3.md)（2.3.30 的旧 JVMTI/native 交接已归档到 [`docs/archive/handover-jvmti-native-2026-12-11.md`](docs/archive/handover-jvmti-native-2026-12-11.md)）
- **攻击侧**：[`docs/attack-handover.md`](docs/attack-handover.md) · **防御侧**：[`docs/defense-worklog.md`](docs/defense-worklog.md)
- **血量与死亡语义**：[`docs/health-defense.md`](docs/health-defense.md)
- **JVMTI/native 手册**：[`docs/jvmti-native.md`](docs/jvmti-native.md) · **分发部署**：[`docs/e6-env-premain-deployment.md`](docs/e6-env-premain-deployment.md)
- **机制面板**：[`docs/mechanic-panel.md`](docs/mechanic-panel.md) · **视觉**：[`docs/fx-visual.md`](docs/fx-visual.md)
- **进程外看门狗**：[`docs/watchdog.md`](docs/watchdog.md)（心跳格式 / 巡检项 / 动作分级 / restart 风险）
- **管理员定向处置**：[`docs/dispatch.md`](docs/dispatch.md)（`diag` 四指标 `discovered/eligible/rejected/missing` + 逐类拒绝理由 / agent 在场时补齐 `loaded/loader/codeSource/modifiable` 与 `lps/premain(manifest)` 载体 / 任意路径内嵌 jar 组与 SHA 身份 / launch 服务 `forceRequired=1` / `--persist` 重启后加载期生效）
- **实现说明（原 README 正文）**：[`docs/design-notes.md`](docs/design-notes.md)
- **工作区导览 / 构建产物**：[`docs/workspace-map.md`](docs/workspace-map.md)、[`dist/README.md`](dist/README.md)

## 自测

大部分验证是**纯 JDK、不启动游戏**的离线自测（全部 exit 0）：

| 自测 | 项数 | 命令 |
| --- | --- | --- |
| attach 器 | 145 | `cmd /c tools\jvmti-attach\build.cmd` |
| PatchTool | 1935 | `powershell -ExecutionPolicy Bypass -File native\patch\selftest.ps1` |
| native selfcheck | 648 | `powershell -ExecutionPolicy Bypass -File native\starsword_jvmti\selfcheck.ps1` |
| M0/M2/dump/check/jniops | 19/40/24/11/66 | `native\starsword_jvmti\selftest\run-*-selftest.ps1` |
| watchdog / verify / invariant | 92 / 77 / 153 | 同名 `run-*-selftest.ps1` |
| E6 字段写闸门 / 冗余触发 | 14 / 9 | `run-fieldwatch-selftest.ps1`、`run-ticktrigger-selftest.ps1` |
| E0 存在性 / E1 分型 / E5 客户端 | 36 / 36 / 19 | `javac` + `java` 直接跑 `tools/*Test.java` |
| exitblock（JVM 退出调用） | 62 | `javac ... tools/ExitBlockTest.java` → `java -cp build/tools-test ExitBlockTest` |
| attachguard（附加守卫判据） | 149 | `javac ... tools/AttachGuardSimTest.java` → `java -cp build/tools-test AttachGuardSimTest` |
| ctrl 控制面（含 stale/重复 pid） | 74 | `powershell -ExecutionPolicy Bypass -File native/starsword_jvmti/selftest/ctrl/run-ctrl-selftest.ps1 -DllPath <新 DLL>` |
| attachguard 联调（真 JVM attach + 就绪文件 + policy 接线） | 121 | `native\starsword_jvmti\selftest\run-attachguard-selftest.ps1` |
| 信任锚点（⓪） | 43 | `java -cp "build\tools-test;agent\build\classes\java\main" TrustAnchorTest` |
| 启动完整性（⓪） | 40 | `java -cp "build\tools-test;agent\build\classes\java\main" StartupIntegrityTest` |
| S3′ 候选集/归属 | 43 | `java -cp build\tools-test-s3 TransformerInventoryTest` |
| S3′ 可逆隔离规则/补丁 | 92 | `java -cp build\tools-test-s3 S3QuarantineTest` |
| S3′ 任务 0 fixture（B 可行性） | — | `powershell -ExecutionPolicy Bypass -File tools\s3-fixture\run-task0.ps1` |
| L3 关闭路径（状态 + 不执行） | 27（带 MC classpath 28） | `javac -encoding UTF-8 -d build\tools-l3 -cp "build\classes\java\main;agent\build\classes\java\main" tools\L3GateTest.java` → `java -cp "build\tools-l3;build\classes\java\main;agent\build\classes\java\main" L3GateTest` |
| L3 基线结构证据（为何不可行） | 11 | 同上编译 `tools\L3BaselineTest.java` → `java ... L3BaselineTest` |
| Mixin 覆盖自检（登记缺口） | 141 | `javac -encoding UTF-8 -d build\tools-test tools\MixinCoverageTest.java` → `java -cp build\tools-test MixinCoverageTest`（任何 `tools\mc-client-verify.ps1` 启动前也会先跑它） |
| 危险区（面板三条危险能力） | 111 | `javac -encoding UTF-8 -cp build\classes\java\main -d build\tools-test tools\MechanicDangerousTest.java` → `java -cp "build\tools-test;build\classes\java\main" MechanicDangerousTest` |
| P1/P2 假死屏与 closeall | `TrapGuardTest` 40 | `java -cp "build\tools-260;build\classes-260" TrapGuardTest` |
| P3 第三档准入制 | `AdmissionTest` 51（T1–T8） | 同上，类名换成 `AdmissionTest` |
| P4 JVMTI 47 槽 | `JvmtiLockTest` 17 | 同上，`JvmtiLockTest` |
| P4 事件闸门 | `EventGateTest` 67 | 同上，`EventGateTest` |
| P4 服务表/Mixin/字段 | `P4TransformTest` 107 | 同上（需 ASM 9.x classpath） |
| P4 注入/库/线程/渲染 | `P4NativeGuardTest` 107 | 同上，`P4NativeGuardTest` |
| P6 编辑器 | `PolicyEditorTest` 236 + `--self-test` 211 | `PolicyEditorTest` / `java -jar dist\star_sword_mod-2.6.3.JAR --self-test` |
| 恢复接线 / 同意模型（R-EOL-61/62/63） | PolicyCoreTest 592 + PolicyEditorTest 236 | `java -cp "build\tools-test;build\classes\java\main" PolicyCoreTest`、`PolicyEditorTest`（总表 25 项、`selfguard=report`、`seatguard=readd-own`、`recovery:` 行）；验收点见 [`docs/jvmti-native.md`](docs/jvmti-native.md) §8.9 |
| 批次 1 编辑器路径校验（含 mods 策略路径） | 39 | `java -cp "build\tools-test;build\classes\java\main;mechanic-editor\build\classes\java\main" PolicyPathTest` |
| 策略来源/缺失/字段回落日志 | 42 | `java -cp "build\tools-test;build\classes\java\main" PolicySourceTest` |
| 控制表 pid 归属/快照监听 | 4 | `java -cp "build\tools-test;build\classes\java\main" ControlOwnershipTest` |
| 启动时序/pluginsSeen 自检 | 14 | `java -cp "build\tools-test;build\classes\java\main" StartupTimingCheckTest` |
| 早进场 clinit 窗口防护（`EarlyExecGuard`，默认开启、`off` 可关；可选 premain 路径） | 32 | `javac -encoding UTF-8 -d build\tools-test -cp build\classes\java\early tools\EarlyExecGuardTest.java` → `java -cp "build\tools-test;build\classes\java\early" cn.autoforged.star_sword_early.EarlyExecGuardTest` |

完整清单与真机验收项见 [`docs/handover-2.6.3.md`](docs/handover-2.6.3.md) §3 与
[`native/README.md`](native/README.md)。

真机 watchdog 验收（默认**逐场景串行 + 每场景重启服务端**，单场景失败不中止其余场景）：

```powershell
powershell -ExecutionPolicy Bypass -File tools\mc-watchdog-verify.ps1 -Scenario all `
  -NativeLib native\starsword_jvmti\build-260\starsword_jvmti.dll
# s8（S3′ 可逆隔离）需要含 applydump 的 DLL；dryrun 用 -S3Mode dryrun
# 旧的同进程批量模式只用于冒烟（小内存机器可能 OOM）：加 -Fast
```

## 已知限制（明确取舍）

1. **方法层是对抗性的，不是权威。** 外部反复 `redefineClasses` 时只能靠 watchdog 抢回；抢不回的
   窗口里，稳定的只剩数据层（权威存储、数据项代理、按值中和）。
2. **观测点在被调用方。** 若对手改的是调用点（`@Redirect` / `@INVOKE`）而不是被调用方，裁决会被绕过。
3. **强制复活不补偿已发生的副作用**（聊天消息、统计、任务状态等）。
4. **2.3.25–2.3.27 的移除修复只有编译 + 离线自测**，尚未实机复测；2.3.30 的 E5/E6、2.6.3 的
   P1–P6 同样只在离线夹具/编译级验证，真实时序与真机行为未验（清单见
   [`docs/handover-2.6.3.md`](docs/handover-2.6.3.md) §6 与 [`dist/README.md`](dist/README.md)）。
5. **S9「目标 Boss 无限复制」仍未解**：源头已定位，停 tick 顺序待真机验证。

## 关于 JVM 退出调用（exitblock）

**默认档是 `log`：调用点改写成我方桥接，桥接记录后照常执行原退出**（行为不变，但字节会变）。
`scan` 已删除，旧值兼容为 `log` 并写 `policy.diff reason=deprecated-scan`；`block` 仅显式 override。

三档的区别（默认 `log`）：

| 档位 | 写字节？ | 行为 |
| --- | --- | --- |
| `log`（默认） | 是 | 改写调用点到我方桥接；桥接记录后**照常执行**原退出（行为不变，但字节变了） |
| `block`（显式 override） | 是 | 改写调用点；关窗/退出路径**接管关停**（保存世界→停服务器→正常退出），其它路径记录 WARN 后**不执行**原退出 |
| `off` | 否 | panic：不注册变换器 |

只有 `log` / `block` 才改字节；`off` 不改字节。MC/Forge/JDK 自己的退出路径一个字节都不改。
被处理的是**启动 classpath 之外**的模组类；我方包与 `exitblock.allow=` 显式列出的测试夹具豁免。

发现误伤怎么办（三步）：

1. 先看现场：`grep exitblock logs/starsword-agent.log`（或服务器日志里的
   `[ss-agent] exitblock.*`）与 `/starsword agent status` 的 `exitblock:` 行，
   确认是哪个类/方法触发的。
2. 把档位降回 `off`（完全不动）或显式 `log`：
   `-javaagent:<agent.jar>=...,exitblock=log`，或 panic 一行
   `-Dstar_sword.exitblock=off`；已改写的类会在下一次命中时立即放行，不需要重启也可以恢复行为
   （若走 `policy.json` 切档，`exitblock` 是 restart 项，需重启生效）。
3. 记录模组名 + 日志行反馈；需要长期豁免时把它的包前缀加进 `exitblock.allow=`。

### `exitblock=block` 时关窗会发生什么

**会先保存世界、再正常退出，不是硬杀。** 当被中和的 `Runtime.halt` 来自关窗/退出路径
（渲染线程 + 原版 `Minecraft.close`/`destroy` 阶段）时，本模组会**接管关停**：

1. 调用原版 `IntegratedServer.halt(true)`：服务器线程把玩家/区块落盘并结束；
2. 记 `exitblock.takeover shutdown=clean ok=1 tookMs=…`；
3. 由我方类 `System.exit(0)` 正常退出（退出码 0），不再出现
   "GLFW 已销毁、Server thread 仍在 tick" 的竞态。

若接管异常或超过 30s，记 `exitblock.takeover shutdown=failed` 并**放行原始 halt**
（fail-open，不会停在半关闭）。业务代码里（非关窗路径）的 halt 仍然是"中和 + 日志"，
行为不变。反向验证：`-Dstar_sword.exitblock.takeoverFail=true` 强制失败。
详见 [`docs/exitblock-takeover.md`](docs/exitblock-takeover.md)。

> 关服安全是硬前提：`block` 发布前必须验证"正常 stop 服务器"仍然成功。

## 关于运行期附加守卫（attachguard）

**默认档是 `block`（独立拦截基线，不随 mode 降级）：未登记来源拒绝。** native 在 `instrument.dll!Agent_OnAttach` 和
`GetProcAddress(..., "Agent_OnAttach")` 两个入口做 inline hook；只有显式 override 或自检真正失败才降级 audit（降级逐条日志）。

状态行（`/starsword agent status`）原样输出：

```text
attachguard: block armed (native mode=block target=Agent_OnAttach); covers=java-agent+getprocaddr-agent-on-attach;native-direct-call-not-covered
```

请求 block 但就绪文件没到/超时（详情见下面"启动期 `-agentpath` + block"）：

```text
attachguard: block requested -> audit degraded(ready-timeout); covers=java-agent+getprocaddr-agent-on-attach;native-direct-call-not-covered; ...
```

四档：

| 档位 | 行为 |
| --- | --- |
| `block`（默认基线） | 未登记来源拒绝；自检失败才降级 audit 并记日志 |
| `audit`（显式 override） | 装 hook、记录每次 attach，**永远放行** |
| `log` | 识别并记录，未豁免的也放行（`attachguard.pass reason=untrusted(dryrun)`） |
| `off` | 不装 hook、完全放行（已在场的 hook 只直通）；`-Dstar_sword.attachguard=off` 命令行 panic 也强制 off |

**怎么关 / 怎么切**：在策略配置界面（`PolicyEditor`）开关总表把 `attachguard` 设为
`off`（或 `audit`/`log`）并保存：编辑器原子写 `policy.json` 的同时用同一 `PolicyResolver`
结果同步原子写 `config/star_sword/policy.state.tsv`。下一次启动 `EntryEarlyAttach` /
`NativeChannel` 从实际生效策略（`-Dstar_sword.policy.dir` > `<mods>/config/star_sword/policy.json`
兼容 override > `<gameDir>/config/star_sword/policy.json`）读得有效值，作为
`attachguard=<值>` 传给 native（`attachguard.off action=noHook` + `attachguard.mode.applied
source=policy value=off`），**不需要先启动一局刷新 state**。也可以继续用
`config/star_sword/agent.properties` 的 native options 或 `-Dstar_sword.attachguard=off`
（命令行 `-D` 最高优先）。`policy.json` 缺失/损坏/解析失败一律回落 `block`，绝不会被当成 `off`。

> 默认保证：`attachguard` 在 `PolicyCatalog` 与 native `ss_options_defaults()` 中都默认
> `block`（独立拦截基线，不随 mode 降级）。低于 `block` 的档位只能来自显式 override /
> option 或命令行 panic；`audit`/`log`（含 ready-pending 窗口）只记录不拒绝外部 attach。

**豁免（`block` 下谁能过）**：`sskey` 命中 **或** 路径在
`config/star_sword/trust.jsonl` 里。Java 启动时把 trust 归一化成
`config/star_sword/.trust-cache.tsv`（`<sha256>\t<规范化绝对路径>`），native 只按**路径**
匹配、不算 SHA；SHA 不一致由 Java 侧异步记 `attachguard.trust.changed`，**只告警、不回滚**。
所以 native 的路径匹配是**防误伤，不是防伪造**（复制一个同名 jar 到同一路径即可命中）。
TSV 缺失/为空/读失败 ⇒ trust 不可用，只剩 `sskey`；**绝不因此默认拒绝**。

**武装前自检**：native 会先用同一套判据跑我方 helper / trust 路径的模拟调用；任一
"应当豁免却没豁免" ⇒ **不武装**，日志 `attachguard.selfcheck.fail`、状态
`armed=0 reason=selfcheck-fail:…`。block 档在**启动期**如果还没有 key/trust/就绪文件，
不会直接"不武装"，而是先按 `audit` 装 hook 等 Java 写就绪文件（见下一节）；超时保持 audit
并记 `attachguard.degraded reason=ready-timeout`——**不拒绝（fail-open）**。

### 被 `block` 拦了怎么办（三步，约 5 秒）

`block` 不放宽、不设"转正门"；误伤的唯一处置是**把那个 jar 的精确路径加进 trust**。
每次拒绝都会自动产出一行可直接粘贴的候选：

1. **看候选**：`logs/attach-rejected.jsonl`（每行一个扁平 JSON，字段与 `trust.jsonl` 同名）。
   native 的拒绝日志也带 `candidate=logs/attach-rejected.jsonl`。
   ```json
   {"ts":"2026-12-12T13:20:00Z","path":"c:/.../x.jar","sha256":"<64 hex>","note":"rejected by attachguard","addedBy":"attachguard"}
   ```
   也可以主动列出所有可能是 Java agent 的 jar（`Agent-Class`/`Premain-Class` 清单键 +
   启动参数里的 `-javaagent`），含 SHA / 是否在 trust / 是否出现过 attach 事件：
   ```powershell
   powershell -ExecutionPolicy Bypass -File tools\trust-report.ps1 -Root C:\mcv\server -Agents
   ```
2. **粘贴**：把候选行原样追加到 `config/star_sword/trust.jsonl`（人工复核；工具**不自动信任**）。
3. **重启**：trust TSV 在武装时读一次。

> 默认就是 `block`（独立拦截基线）；只有显式 override 才能降为 `audit`/`log`，代价就是上面三步。
> **不引入 `attachguard.blockack`**（已否决）：不做"先拒绝、再二次确认转正"的门；`block`
> 就是拒绝，豁免只有 `sskey` 与 `trust.jsonl` 两个来源。

### 启动期 `-agentpath` + `block`（就绪文件 + 延迟武装）

`-agentpath` 的 native 比 Java premain 更早武装，旧行为会因 trust/sskey 还没写而"不武装"。
现在：

1. Java 在 **TSV 写好 + sskey 生成 + 自检通过**后原子写
   `config/star_sword/.attachguard-ready`（`ts=<ms>` / `key=<sskey>` / `mode=<block|audit>`）；
2. native 先按 `audit` 装 hook，每 200ms 轮询就绪文件（默认上限 10s）；
3. 读到 `mode=block` 且 ts 不早于本进程启动、自检通过 ⇒ **提升为 block**（同一个 hook，
   不重装），日志 `attachguard.promoted mode=block source=ready-file`；
4. 缺失 / skew / 超时 / `mode=audit` ⇒ **保持 audit**，日志 `attachguard.degraded`，
   不拒绝、不崩。panic 仍有效（`-Dstar_sword.attachguard=off` 不装 hook）。

验证是否真的提升：状态行出现 `block armed (native mode=block ...)`，日志出现
`attachguard.promoted mode=block source=ready-file`，且外来 attach 得到非 0 失败 + `attachguard.blocked`。
注意：生产组合建议 `-agentpath` 与 `-javaagent` 一起用（就绪文件由 premain 尽早写出）；
只有 `-agentpath` 时，Java agent 要等模组加载后才运行期附加，可能超过 10s 就绪窗口。

**它能挡什么 / 挡不了什么（明确写清）**：

- **覆盖范围**：`covers=java-agent+getprocaddr-agent-on-attach;native-direct-call-not-covered`
  （状态行原样显示）。覆盖运行期 Java agent 的 `instrument.dll!Agent_OnAttach`，以及通过
  `GetProcAddress` 解析 native `Agent_OnAttach` 的路径（native `loadAgentPath`/`loadAgentLibrary`、
  JNA 经 `GetProcAddress` 的调用）。启动期 `-agentpath`、不经过 `GetProcAddress` 的直接调用不在覆盖内。
- 能做的：按豁免判据**拒绝**通过 `instrument.dll!Agent_OnAttach` 进来的运行期
  **Java agent jar**（`loadAgent` / 运行期 `-javaagent`），以及经 `GetProcAddress` 解析的
  native `Agent_OnAttach`。
- **attachguard 本身挡不了进程注入**：`WriteProcessMemory` + `CreateRemoteThread` / APC / 映射注入
  完全不经过这个入口。注入 API 是另一层能力（P4 F5，native hook 已实装，默认 `injectguard=deny` / `attachguard=block` 独立基线；
  10 条注入 API + GetEnv + Agent_OnAttach），不要把它算作 attachguard 的覆盖范围。
- **运行期 native 库附加**：经 `GetProcAddress` 的路径已覆盖；直接调用目标 DLL 的
  `Agent_OnAttach` 或启动期 `-agentpath` 仍不在覆盖范围（`native-direct-call-not-covered`）。
- **`sskey` 不是安全边界**：凭据写在"仅本用户可读"的临时文件里，同一个 OS 用户能读就能伪造。
  它只用来**防止我方自己的 helper / reclaim 被自己的守卫误伤**，不防人类 attacker。
- **block 的兼容性代价**：其它模组如果在运行期 `loadAgent` 自己的 agent jar，会被 block
  拒绝（实测 third-party `fe_agent*.jar` 被拒会导致该模组 compat 初始化失败）。开 block
  前必须把这些 jar 的路径加入 `trust.jsonl`，或显式 override 为 `audit`/`log`。

发现误伤（比如某模组自己的 attach 被拒/被记）：先看 `attachguard.audit` 行的
`options=`、`trust=` 与 `attachguard.blocked`；在策略配置界面把 `attachguard` 改成
`off` 并保存（或加 `-Dstar_sword.attachguard=off`）即可关掉（重启生效），不需要卸载模组。
保存后 `logs/star_sword_jvmti.log` 应出现 `attachguard.mode.applied source=policy value=off`
与 `attachguard.off action=noHook`，且不再出现针对该 jar 的 `attachguard.pending.blocked`。

### 启动完整性 / 信任锚点（⓪，只读 + 判定）

跑一次 `/starsword agent status`，看这三行：

```text
启动完整性: 洁净（unknownAtSnapshot=0, manifest=done jars=13）
s3: mode=dryrun dryrun windows=0 max=2/h window=60s（默认 dryrun：只记录"将会隔离谁"，零补丁；enforce 需显式开启）
闭环指标: s3.isolation=0 s3.readd=0 s3.restore=0 s3.flapping=0 s3.effective=0 l2.rollback=0 l2.effective=0 reclaim.call=0
```

- **`trust.jsonl` 是唯一 allowlist**：`config/star_sword/trust.jsonl`，每行路径 + SHA-256。
  空模板 = 没有可信条目（不是"全信任"）；**不自动信任首次见到的 jar**。
  路径命中但哈希变了 = 不信任；文件缺失/坏行 = 整份 `UNKNOWN`，绝不部分信任。
- **不洁净启动**只表示"快照时已有未知来源 transformer"，因此 S3′ 不可用；
  **L0/L1/L2 照常工作**。默认 `observe`，`refuse` 必须显式 opt-in（且只在启动期、清单完成后）。
- 运维报告：`powershell -ExecutionPolicy Bypass -File tools\trust-report.ps1`（三张表 +
  候选行，只打印、不写文件）。完整说明见 [`agent/README.md`](agent/README.md) §⓪。

### S3′ 可逆隔离（默认 dryrun，用户可见）

S3′ 是 L2/reclaim 的**减压器**，不是惩罚手段：当 L0 报"语义被替换"或 watchdog 报 tamper，
且攻击来源是 `UNKNOWN` 的 transformer 类时，它会**临时**把该 transformer 的
`transform(...)` 方法体改成 `return null`，窗口到期或攻击停止后**自动还原**。

| 档位 | 行为 |
| --- | --- |
| `dryrun`（**默认**） | 只枚举候选、只写 `s3.inventory`/`s3.candidate` 与"将会隔离谁"，**零补丁** |
| `audit` | 允许隔离/还原，但不执行任何升级动作 |
| `enforce` | 隔离/还原 + 按 `s3.escalate` 升级（默认 `off`） |
| `off` | panic：立即停止并还原窗口内所有补丁 |

开启方式（写进 `config/star_sword/agent.properties`，或加 `-D`，重启生效）：

```properties
s3=enforce
s3.window=60           # 隔离窗口秒数（默认 60）
s3.maxperhour=2        # 同一来源每小时最多隔离次数（默认 2）
s3.escalate=off        # off|alert|command（command 只运行运行者显式声明的外部命令）
```

**被误隔离了怎么办？** 把该来源（jar 路径 + SHA-256）加进 `config/star_sword/trust.jsonl`；
命中 trust 的来源**永不隔离**（与 ⓪ / attachguard 共用同一份 allowlist）。也可以先
`s3=dryrun` 或 `-Dstar_sword.s3=off` 止血，再补 trust。

**怎么关**：`-Dstar_sword.s3=off` 一行生效（panic，立即还原窗口内补丁）；或把
`s3=off` 写进配置。**默认不会改任何人的字节码**——不显式开 `enforce` 就只是观察。

边界（必须知道）：
- 只处理 `UNKNOWN` 来源；平台（Forge/ModLauncher/Mixin/JDK）/我方/trust 一律不碰。
- 只改 `transform` 方法体，必须过 `ClassStructure`；**没有基线（applydump 校验 + 可读整类字节）
  就不执行**（`s3.patch.noBaseline`），绝不"先改再说"。
- 不删除/替换别人的 transformer 实例、不碰全局 JVMTI 表、不碰对方字段/服务表/线程。
- 对手若对自己的 transformer 类做完整性自校验，本机制可能失效（补丁后覆盖不解除 →
  `s3.effective` 不出现，窗口到期仍会还原），这属于已知边界，不在本版处理。

### L3：不实现（C，2026-12-13）

L3（写回"原版 + 我方"整类字节）**不实现**，也没有操作入口。`/starsword agent status`
固定显示：

```text
l3: unavailable(reason=no-baseline)
```

原因：构建期能从 SRG 产物生成"原版 + 我方注入"整类基线，但真实运行期类经过 Mixin 后会多出
`handler$…` 方法；JVMTI `RedefineClasses` 禁止删除方法，真实试写报
`attempted to delete a method`。能用的只有"当前运行期 applied 字节"（L2），不是"原版字节"（L3）。
**不要**通过配置/命令尝试开启 L3，也不存在这样的开关。

替代组合：**L2 回滚（运行期 applied 字节）+ S3′ 可逆隔离 + attachguard**。
门一 `ReclaimUnlock` 仍保留（已有回归），但**不接任何执行动作**；L2 的开关是 `contractl2`。
证据见 [`docs/l3-decision.md`](docs/l3-decision.md)，实现边界见
[`docs/health-defense.md` §10.4](docs/health-defense.md)。

## 遇到“死亡页锁住”怎么办（用户可见）

> 适用：受保护玩家（背包里有星辉剑）**实际没死**，但客户端被一个死亡页卡住、
> 按钮没反应、甚至关窗就闪退。这是别人的“人质页”，不是你的存档坏了。

**三步解封：**

1. **按 panic 组合键：`右 Shift + 右 Ctrl + F9`**（三个键同时按住，再按 F9）。
   不需要鼠标点、不需要页面有“关闭”按钮；1 秒内应回到游戏。
   - **按下后会发生什么**：这次 F9 被 panic 通道**消费**（`Screen.keyPressed` 返回
     `true`，被钉住的页面不会再处理它）；随后不经过 `Minecraft.setScreen` 直接释放当前屏
     （写 `screen` 字段 → 旧屏 `removed()` → 抢回鼠标 → 恢复启动标题），并**自己重注册**
     我方监听、检查/重建 `starsword-client-guard` 线程。日志一行
     `deathtrap.panic key=… screen=… reregister=… guardThread=…`。
   - **非 panic 键不会被吞**：E 仍然开背包、W 仍然移动（`ScreenKeyMixin` 只在命中组合键时
     返回 `true`，其余按键返回 `false` 放行）。
   - 可改：`-Dstar_sword.deathtrap.panicKeys=RIGHT_SHIFT,RIGHT_CTRL,F9`（键名用 GLFW 名）。
   - 关掉 panic（不推荐）：`-Dstar_sword.deathtrap.panic=false`。
2. 如果又弹回来：这是对方在每 tick 钉页。保证层会**最多每秒关一次**；同一局关满 3 次后，
   改成显示我方提示屏（“检测到异常状态，已阻断本次弹屏”+ 关闭按钮），**不再和它抢屏**。
   此时用第 1 步的 panic 键退出，或直接正常退出游戏。
3. **正常退出**：优先点窗口 X 或走游戏菜单退出。
   - `exitblock` 默认 **`log`**（只记录，不拦；对方若在模组类里 `halt` 仍会退出）。
   - 要防止“X 关窗被 0ms 硬杀 JVM”：启动加 `-Dstar_sword.exitblock=block`
     （只中和**第三方模组类**里的 `System.exit`/`Runtime.halt`，不影响 MC 自己的正常关服/退出）。
     关窗路径上的 `halt` 会被**接管**：先保存世界、停集成服务器，再正常退出（退出码 0）；
     接管失败才放行原始 halt（fail-open）。见 §“`exitblock=block` 时关窗会发生什么”。
   - `-Dstar_sword.exitblock=off` 是 panic（完全不注册变换器）。

**这一版默认行为**：保证层开、panic 开、加速器关。加速器（服务端取消发包 / 客户端丢包）
需要运行者把 spec 放到 `config/star_sword/deathtrap-accel.spec`（或
`-Dstar_sword.deathtrap.spec=<路径>`）并用 `-javaagent:...=methodcancel=<spec>` 启用；
`-Dstar_sword.deathtrap.accel=off` 一键关。**没有 spec 时加速器不生效，但保证层仍然工作。**

**反馈时请附**：

- `logs/star_sword_mod_1785589476.log` 里以下前缀的行（有多少贴多少）：
  `deathtrap.fake-death-screen`、`deathtrap.panic`、`deathtrap.restore`、`deathtrap.accel`；
- `/starsword agent status` 里的 `deathtrap:` 与 `exitblock:` 两行；
- 是否装了什么“死亡/长夜/丧钟”类模组、以及它的版本号（不用贴 jar）。

## 许可与声明

- 本模组许可为 **All Rights Reserved**（`gradle.properties` 的 `mod_license`）。仓库中的 MDK 模板部分
  另见 [`TEMPLATE_LICENSE.txt`](TEMPLATE_LICENSE.txt)。
- 仓库**不包含**任何第三方模组的反编译代码、真实目标指纹或私服运行数据；`native/` 与 `tools/` 只带
  中性示例与合成测试夹具。`tools/ref/avaritia/` 仅作为着色器思路参考，遵循其原始许可。
- 本地调研目录 `_research/`（对手拆解、实验记录）**不随仓库分发**；文档中出现的 `_research/...`
  路径是本机历史引用。
- 请只在你有权限的服务器/存档中使用本模组。

## 相关入口

- 下载与校验：[`dist/README.md`](dist/README.md)
- 启动完整性/信任锚点：[`docs/startup-integrity.md`](docs/startup-integrity.md)
- 工作区与可再生成文件：[`docs/workspace-map.md`](docs/workspace-map.md)
- 断根命令速查：[`docs/sever-commands.md`](docs/sever-commands.md)



---

## 2026-12-14 · 死亡页不再礼让 / native 命令通道 / OS 热键

### 默认值（本版）

| 项 | 默认 | 说明 |
| --- | --- | --- |
| `deathtrap.yield` | **off** | 假死亡屏只做 ≤1 次/秒限频，**永不停止关闭**；`on` 才回滚到“关 3 次切提示屏” |
| `deathtrap.counter` | **report** | 只归因 + 上报，不写任何字节；`hollow` 才只对触发类走 dispatch 本地入口 |
| `deathtrap.counter.maxClasses` | 8 | 每会话最多反击 8 个类，每类 1 次 |
| native 命令通道 | **启用** | `config/star_sword/nativecmd/`；没有命令文件时零动作 |
| OS 热键进程 | 客户端启动时尝试拉起 | 失败只记 WARN，不影响游戏 |

### OS 级热键（输入被吞时的最后出口）

- 组合键：默认 **`Ctrl + Alt + Shift + F9`**（可配）。
- 行为：向 `config/star_sword/nativecmd/` 写一条 `panic` 命令；由 native 执行
  “恢复 hollow + 重注册事件 + 关屏 + 恢复标题”。
- 配置：`-Dstar_sword.hotkey.bin=<exe>`（默认找 `config/star_sword/hotkey.exe` 或
  `tools/hotkey/build/hotkey.exe`）、`-Dstar_sword.hotkey.combo=ctrl+alt+shift+f9`、
  `-Dstar_sword.hotkey=off`。
- 它**不替代**游戏内 panic 键（`右 Shift + 右 Ctrl + F9` 仍然保留）；两者是互补的：
  游戏内键依赖 `Screen.keyPressed`，OS 热键不依赖游戏输入。
- 安全：只识别按键、只写本机文件；不读游戏内存、不注入。

### native 命令通道

- 目录：`config/star_sword/nativecmd/`。命令：`hollow` / `restore` / `deepremove` /
  `swapcontainer` / `rereg` / `status` / `panic`。
- 管理人入口：`/starsword dispatch native ...`（OP 4）；危险命令必须 `--confirm`。
- 安全：命令文件首行必须是本进程 PID；平台/我方类拒绝；每 50ms 最多 1 类、每命令最多 50 类。
- 协议与结果格式见 [`docs/dispatch.md`](docs/dispatch.md) §8。

### 回滚

- 所有 hollow / restore / swap 都只对**当前进程**生效，**重启即撤销**（native 原字节缓存只在内存）。
- 想立刻停手：`deathtrap.counter=off`；想连关闭也不做：`-Dstar_sword.deathtrap=false`。

### A2 补充：native 守卫与 fallback

- `agent status` 的 `deathtrap:` 行会带 `guard=native` 或 `guard=java-fallback`。
- **native 可用**：`Minecraft.setScreen` 入口由 native 判定并关屏（写 `screen=null` 后短路原方法），
  日志 `deathtrap.native.close count=N path=native`。
- **native 不可用**：Java 侧 `FakeDeathScreenGuard` 仍在客户端 tick 关屏，日志
  `deathtrap.close ... path=java`。注意：Java fallback 可能被对手的
  “拦截所有返回”类手段整段短路；这时只有 native 路径能保证关屏。
- 两个路径共用同一判据（`DeathScreen` 父类链 + 本地权威血量 > 0），
  native 命中后 screen 已为 null，不会双关。

## 2026-12-14 · 控制面（机制开关）下沉 native

- **权威状态**：`config/star_sword/mechanic.state.tsv`（38 项，格式见 `docs/mechanic-panel.md`）。
  native 运行期每 200ms 检查文件变化；**直接改这个文件即可改开关**（≤200ms 生效，不需要重启）。
- **三条入口**：游戏内面板（薄视图）、`nativecmd` 的 `ctrl.set/get/dump`、OS 热键
  （`Ctrl+Alt+Shift+F9` = panic，`Ctrl+Alt+Shift+F10` = 切换 `attack_dispatch_hollow`）。
- **面板顶部**显示 `control=native(pid=…, at=…)|degraded|java-fallback`：
  - `native`：读 native 快照，点击发 `ctrl.set`；
  - `degraded`：命令 500ms 无结果，退回 Java 实现，危险区标 `fallback`；
  - `java-fallback`：没有 native 控制面（或 `-Dstar_sword.ctrl=off`），完全走 Java 实现。
- **能力不减少但更易被拦**：native 不可用时机制照常工作，只是少了“状态表 + native 闸门”这层
  抗掏空；危险区三条此时由 Java 自己把关（对手更容易绕过）。
- **面板打不开时**：
  1. 命令文件：`config/star_sword/nativecmd/` 写入
     `pid=<游戏进程pid>` + `ctrl.set<TAB><id><TAB><1|0|数值>`；
  2. OS 热键：`Ctrl+Alt+Shift+F10`（默认写 `ctrl.set attack_dispatch_hollow 1`，可配）；
  3. 手工改 `mechanic.state.tsv`（保存即生效）。
- **回滚**：删除 `mechanic.state.tsv` 并重启进程即回到编译期默认；`-Dstar_sword.ctrl=off` 关闭控制面代理。