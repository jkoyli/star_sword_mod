# 机制面板（Mechanic Panel）

> 适用版本：2.6.3（38 项） · 最后核对：2026-12-14

游戏内实时查看并切换本模组机制开关的界面。Java 侧开关状态**全部持久化**：攻击侧与玩家四项写玩家 NBT
（跟存档、跨死亡克隆、跨重启），全服两项写世界存档。

> **2.6.0 起的控制面口径**：运行期机制开关以 native 持有的
> `config/star_sword/mechanic.state.tsv` 为权威（见文末「控制面」）；本文件前半描述的
> Java 面板 / NBT / 世界存档路径仍作为回退与既有持久化实现保留。两者关系以文末为准。

> 版本：`2.3.0` 引入面板，`2.3.1` 增加持久化并移除 `Shift+Z` / `Shift+C` 快捷键，
> `2.3.2` 增加「删除存档项」与启动拦截（启动即弹面板，点「启动游戏」才进主菜单），
> `2.3.3` 新增**独立配置编辑器** `mechanic-editor`（游戏进程之外的启动前配置），
> `2.3.9` 攻击侧开关改为按玩家、并新增「范围半径 / 投射物溅射」两个滑杆，
> **`2.3.10` 取消启动拦截**：游戏加载完直接进主菜单，不再弹配置页。
> **`2.3.11`**：面板改为 **6 组标签页**、25 项按**父子**层级展示（父关时子仍可单独开）、
> **全部开关默认关闭**、`remove` 两档（普通 remove / 清列表）互斥。
> **`2.3.13`**：当前血量 / 血量上限拆成两个独立开关 + 两个数值项；
> **`2.3.14`**：删除防御组的「移除模式」面板项；移除语义只保留「清场移除」+「移除深度」；
> **`2.3.17`**：新增「星辉伤害」总开关 + 伤害值；
> **`2.3.18`**：新增「剑攻击力」（输入框，0–4096）；
> **`2.3.25`**：移除深度由三档收敛为两档（`VANILLA(0)` / `LIST(1)`，旧 hardRemove 并入 LIST）；
> **`2.3.30`**：面板项以 `MechanicRegistry` 为唯一来源，当前 **35 项 / 6 组**（含断根 4 项、
> 清零模式、写血量层等）。
> **`2.4.0`**：新增**危险区**三条（打空目标类 / 重建容器 / 移除不豁免玩家），当前 **38 项 / 6 组**；
> 三条默认全关、默认要求 OP level ≥ 2，面板里单独一小节 + 红/灰警示（见下文「危险区」）。

## 两种打开方式（按「离游戏进程多远」排）

### A. 独立编辑器 `mechanic-editor`（2.3.3，真正的「启动前」）

```powershell
.\start-editor.bat          # 推荐：先挑一个 Java 17+，再启动编辑器
```

> **不要直接双击 `mechanic-editor\build\libs\*.jar`。**
> 这台机器上 `.jar` 的文件关联指向 `C:\Program Files\Java\jre1.8.0_xxx\bin\javaw.exe`，
> 用 Java 8 去跑编译自 Java 17 的类会在进入 `main` 之前抛 `UnsupportedClassVersionError`，
> 弹出系统通用的「A Java Exception has occurred.」——那不是编辑器坏了，是 JDK 选错了。
>
> `start-editor.bat` 会调用 `run-editor.ps1`：先扫描 `JAVA_HOME`、`C:\Program Files\{Java,
> Eclipse Adoptium,Microsoft,Zulu,BellSoft}` 与 PATH，挑出 **17..24 里最低的那个**（Gradle 8.14
> 支持上限是 24；本机 `JAVA_HOME` 是 25，会跳过它选 JDK 17），再：
> - 有已构建的 `star_sword_mechanic_editor-java17.jar` → 直接用它的 `javaw` 启动（绕过 .jar 关联）；
> - 没有 → 用这个 JDK 跑 `gradlew :mechanic-editor:run`。
>
> 自检（不弹窗）：`$env:STAR_SWORD_EDITOR_DRYRUN=1; .\start-editor.bat`。

它是一个**独立 JVM 进程**（JDK 17 + Swing，零第三方依赖、不 import Minecraft/Forge），
在游戏加载任何类之前就能运行。**它是给真实游戏（HMCL 实例）用的，不是开发环境**：

#### 选实例 → 装 mod → 保存并启动

| 步骤 | 编辑器做什么 | 落在哪 |
|---|---|---|
| ① 自动探测 | 找「有 `HMCL*.exe` 且有 `.hmcl\`」的目录作 HMCL 根；再读 `.hmcl\config\game-directories.json` 得到它管理的游戏目录（相对路径按 HMCL 根展开） | 只读 |
| ② 列实例 | 扫每个游戏目录的 `versions\*`，按「有 `mods\` / `.hmcl\` / `<名字>.json`」识别实例，并显示 MC 版本、mod 数、已装的星辉剑版本 | 只读 |
| ③ 选实例 | 默认选**已装星辉剑**的那个（本机是 `1.20.1-Forge`，27 个 mod） | — |
| ④ 保存配置 | 写 `<实际 gameDir>\config\star_sword_mod_1785589476_mechanics.json`；HMCL 版本隔离开启时 gameDir=实例目录，未隔离时 gameDir=HMCL 游戏根目录 | 与 mod 默认读取路径**完全一致**，所以不需要任何 `-D`；编辑器界面同时显示实例目录与实际 gameDir |
| ⑤ 装到实例 | 把 `build/libs/star_sword_mod-*.jar` 复制进 `<实例>\mods\`，旧 jar 移到 `mods\.star-sword-backup\` | 实例 mods |
| ⑥ 保存并启动 | 打开 HMCL（不传参数） | 由你在 HMCL 里点一次启动 |

**为什么不在 ⑥ 里直接进游戏**：HMCL 3.16 只提供 `-Dhmcl.*` 这类调试属性，没有「命令行启动指定版本」
的开关（见 [HMCL 文档：JVM 选项与环境变量](https://docs.hmcl.net/launcher/jvm-options-and-env.html)）。
硬要绕过它就得自己拼 Forge 的 `--launchTarget`/模块路径/鉴权参数，那是重写启动器，脆弱且不值。
所以这里选择「打开 HMCL + 心跳确认」：你点启动后，编辑器会自己看到游戏起来、进世界、预设是否生效。

自检（不弹窗，直接看它认的是哪个实例）：

```powershell
java -jar mechanic-editor\build\libs\star_sword_mechanic_editor-java17.jar --selftest   # 认到哪个实例/哪份配置
java -jar mechanic-editor\build\libs\star_sword_mechanic_editor-java17.jar --dump       # 打印组件树（排查「窗口空白」）
java -jar mechanic-editor\build\libs\star_sword_mechanic_editor-java17.jar --uitest     # 自动截图到 build/editor-uitest.png
```

> **以下是 2.3.4 时期的本机历史快照**，实例名/路径/已装 jar 版本仅用于对照格式，不是当前状态；
> 当前版本以 `gradle.properties` 的 `mod_version` 为准。

本机实测输出（节选）：`HMCL = ...\桌面\文件夹\游戏\HMCL-3.16.3.exe`、`默认实例 = 1.20.1-Forge`、
`配置文件 = ...\versions\1.20.1-Forge\config\star_sword_mod_1785589476_mechanics.json`、
`已装 mod = star_sword_mod-2.3.4.jar`（历史快照）。

> **界面曾经是空白的**，原因有两个，都记在这里免得再犯：
> ① `JScrollPane` 里的内容面板用普通 `JPanel + BoxLayout` 时，BoxLayout 会按子组件的
> `maximumSize`（我们为了横向铺满写成了 `Integer.MAX_VALUE`）算出 2147483647 的首选宽度，
> 所有组件被布局到屏幕外。修法：内容面板实现 `Scrollable.getScrollableTracksViewportWidth()=true`
> （现为 `VerticalPanel`）。
> ② 主按钮曾用「深蓝底 + 白字」，但 Windows LAF 忽略 `setBackground`，结果白底白字变成空白按钮；
> 现在只加粗、不改配色。

「开发启动」按钮是给改代码时用的：走 `gradlew runClient`，并通过 `JAVA_TOOL_OPTIONS` 注入
`-Dstar_sword.mech.file=<配置绝对路径>`。

启动方式优先级（仅开发启动路径）：`-Dstar_sword.launch.command=...` → 工程根
`star_sword-launch.bat` → `gradlew(.bat) runClient`。

#### 编辑器怎么知道游戏在不在（心跳，2.3.4）

编辑器是独立进程，不能直接查游戏内部状态；只靠「我 spawn 了进程」也回答不了「模组加载了吗 /
进世界了吗 / 预设被接受了吗」。所以采用**单向文件心跳 + 进程句柄**双证据：

| 证据 | 谁写 | 谁读 | 能回答什么 |
|---|---|---|---|
| `*.mechanics.state.json`（每 2s 原子重写；标题界面也写） | mod 客户端 `MechanicStateWriter` | 编辑器 `GameStateReader`（1s 轮询） | 游戏在跑吗、模组加载了吗、进世界了吗、玩家/维度、本次是否已下发预设、**服务端权威值**、最近错误 |
| spawn 出来的 `Process` 句柄 | 编辑器自己 | 编辑器 | 进程是否还活着/已退出（区分「没启动」与「启动了但模组没装」） |

状态文件字段：

```json
{
  "mod_version": "2.6.3",
  "loaded_at": 1700000000000,
  "heartbeat": 1700000001234,
  "in_world": true,
  "player": "Steve",
  "dimension": "minecraft:overworld",
  "presets_pushed": true,
  "presets_pushed_at": 1700000000000,
  "last_error": "",
  "values": { "anti_disarm": true, "...": false }
}
```

编辑器据此给出 6 种状态：未启动 / 正在启动（进程活着但无心跳）/ 运行中（尚未进入世界）/
运行中（显示玩家与维度）/ 心跳停止（>8s 无更新）/ 进程已退出。并做**预设对账**：
把界面上的每一项与 `values`（服务端权威值）**逐项**比较（开关比布尔、数值比到 1e-6），
数量随 `MechanicRegistry` 变化；显示「预设已全部生效」或「未完全生效：禁止生成、范围半径 ——
写入要求手持星辉剑；全服项需要 op2」。

> 这是单向的：游戏只写状态、不读编辑器；编辑器只读状态、不往游戏里塞指令。
> 好处是不需要端口、不穿防火墙、不会因为 socket 被拦而让游戏卡住；代价是最长 2 秒延迟。

### B. 启动拦截（2.3.2 引入，**2.3.10 取消**）

> **已取消，代码已删除。** 2.3.2 ~ 2.3.9 里，客户端启动后第一帧标题界面会被机制配置面板顶掉，
> 必须点「启动游戏」才进主菜单。2.3.10 起不再拦截：游戏加载完直接进主菜单，
> 配置改由 **A（启动前独立编辑器）** 或 **C（游戏内 `M` 面板）** 完成。
> `-Dstar_sword.mech.startupPanel` 这个开关也随之删除（写了也没有效果）。
>
> 为什么当初只能做到「顶住标题界面」而不是「真正的进程启动前」：MC 的窗口与 Screen 系统在
> 标题界面之前就已就绪，这是「能画 GUI」的最早点；更早的 mod 构造期/premain 根本没有窗口。
> 真正「早于类加载」只能像 A 那样做成独立进程——这也是现在唯一的「启动前」入口。

预设文件（`config/star_sword_mod_1785589476_mechanics.json`）仍然有效，但不是给启动面板用的：
编辑器保存它 → 游戏首次**手持星辉剑**进世界时，客户端把预设逐项下发给服务端复核
（持剑 / op / 限频照旧），成功后回发权威快照。撤销：删掉那个 json 即可回到默认。

### C. 游戏内面板

| 操作 | 说明 |
|---|---|
| `M`（默认） | 打开/关闭机制面板；键位可在「选项 → 控制 → 按键绑定 → 星辉剑」里改 |
| `Esc` / 再按一次绑定键 / 右上角 `×` | 关闭 |
| 条件 | 与命令面板一致：必须手持星辉剑、且当前没有其它界面打开 |

面板打开期间每 20 tick 向服务端拉一次快照，用来跟上「面板之外发生的状态变化」
（例如其他玩家改了全服项「禁止生成」）。

> **快捷键已取消**：`Shift+Z`（防缴械）与 `Shift+C`（移除模式）两条快捷键已删除，
> 这两个开关现在只能从面板切换；符咒右键仍然保留。

## 面板里的 38 项（6 组标签页）

当前 **38 项**按组分成 **6 个标签页**（顶部标签切换，只显示当前组的行）；项数以
`MechanicRegistry` 为唯一来源，2.3.11 起就是 6 组，之后只增项不增组。
子项按 `parent` 缩进 12px 并带一条左侧竖线标记。这样卡片高度固定，不会因为项数增长变成一长条。

| 组 | 面板项 | 控件 | 作用域 | 默认 |
|---|---|---|---|---|
| 防御 | 防缴械 | 开关 | 按玩家 | 关 |
| 防御 | 反击之符 | 开关 | 按玩家 | 关 |
| 防御 | 反射之符 | 开关 | 按玩家 | 关 |
| 防御 | 禁止生成 | 开关 | 全服 op2 | 关 |
| 防御 | 严格写入语义 | 开关 | 全服 op2 | 关 |
| 攻击 | 剑攻击力 | 输入框 0–4096 | 按玩家 | 2048 |
| 攻击 | 星辉伤害 **（父）** | 开关 | 按玩家 | 关 |
| 攻击 | └ 星辉伤害值 | 输入框 0–2048 | 按玩家 | 0（满额） |
| 攻击 | 全部伤害类型轮打 | 开关 | 按玩家 | 关 |
| 攻击 | 死亡锁 | 开关 | 按玩家 | 关 |
| 攻击 | 远距离拾取 | 开关 | 按玩家 | 关 |
| 攻击 | 范围半径 | 滑杆 1–512 格 | 按玩家 | 128 |
| 攻击 | 投射物溅射 | 滑杆 0–512 格 | 按玩家 | 6 |
| 攻击 | **危险区**：攻击时打空目标类（方法层） | 开关（红字警示） | 按玩家 op≥2 | 关 |
| 攻击 | **危险区**：攻击时重建目标所在容器 | 开关（红字警示） | 按玩家 op≥2 | 关 |
| 清场 | 清场移除 **（父 / 总闸）** | 开关 | 按玩家 | 关 |
| 清场 | └ 清掉落物 | 开关 | 按玩家 | 关 |
| 清场 | └ 清经验球 | 开关 | 按玩家 | 关 |
| 清场 | └ 移除深度 | 滑杆两档 0/1 | 按玩家 | 0 VANILLA（1=LIST） |
| 清场 | └ 移除收尾 | 开关 | 全服 op2 | 关 |
| 清场 | 断根 **（父）** | 开关 | 按玩家 | 关 |
| 清场 | └ 断根模式 | 滑杆两档 0/1 | 按玩家 | 1 执行断根（0=只报告） |
| 清场 | └ 断根后移除实体 | 开关 | 按玩家 | 开 |
| 清场 | └ 仅存活时断根 | 开关 | 按玩家 | 开 |
| 清场 | **危险区**：移除不豁免玩家 | 开关（红字警示） | 按玩家 op≥2 | 关 |
| 血量 | 直写血量 **（父）** | 开关 | 按玩家 | 关 |
| 血量 | └ 写入血量值 | 输入框 0–2048 | 按玩家 | 0（=判死） |
| 血量 | 血量上限 **（父）** | 开关 | 按玩家 | 关 |
| 血量 | └ 写入上限值 | 输入框 0–2048 | 按玩家 | 0（=上限归零） |
| 血量 | └ 字节码定位字段 | 开关 | 全服 op2 | 关 |
| 血量 | └ 影子字段写入 | 开关 | 全服 op2 | 关 |
| 血量 | └ 写血量层 | 滑杆三档 0/1/2 | 按玩家 | 0 自动 |
| 血量 | 读侧劫持 | 开关 | 全服 op2 | 关 |
| 清零 | 反射清零 **（父）** | 开关 | 全服 op2 | 关 |
| 清零 | └ 无差别清扫 | 开关 | 全服 op2 | 关 |
| 清零 | └ 清零模式 | 滑杆三档 0/1/2 | 按玩家 | 0 写血+清通道 |
| 校验 | 射线距离校验 **（父）** | 开关 | 全服 op2 | 关 |
| 校验 | └ 射线视线校验 | 开关 | 全服 op2 | 关 |

### 父子集：只适用于能力组；清场移除是总闸

父子是**集**不是**与**，但这条规则只适用于防御/血量这类"能力组"：

* 父项 = 「这一组能力整体可用」；子项 = 「只让这一项生效」；
* 闸门判定统一写成 `父 || 子`，所以**父项关掉时子项依然生效**，面板也不会灰掉子项：
  * `attack_blind_zeroing` 单独开 → 即使「反射清零」关着，清扫仍会执行；
  * `attack_shadow_write` 单独开 → 即使「直写血量」关着，也会为了写影子字段而写入权威血量。
* **清场组不是并集**：`attack_clear_remove` 是**能力总闸**——关掉时不摘实体，且移除深度被强制按
  `VANILLA` 走（`StarSwordAttack#area` / `EntitySearchHelper#clearMobsInRadius` 里的
  `remove ? removeDepth : VANILLA`）。这与"父关子仍生效"是相反语义，原因与修法见
  [`attack-switch-fixes.md` §3](attack-switch-fixes.md#3-a17-清场移除闸门是或关掉关不掉)。
* 互斥只发生在一处：**`attack_remove_depth` 的两档**（0 VANILLA / 1 LIST）
  是同一个枚举的两个取值，任意时刻只能是其中一档——这就是"两档相斥"的实现，不需要额外规则。

### 默认值：顶层开关全部关闭

2.3.11 起**顶层开关默认关闭**（= 什么都不额外做，只有基础伤害管道），需要哪个手动打开。
断根的两个子项（移除实体 / 仅存活时断根）默认开，但父总闸关着，所以不生效。
数值项保留可用的默认值（范围半径 128、溅射 6、移除深度 0 VANILLA、剑攻击力 2048）。
启动参数（`-Dstar_sword.attack.*` / `-Pss*`）仍然只作为"启动默认值"参与，存档里已有该项时以存档为准。

**攻击侧为什么按玩家**：这几项描述的是「我的剑怎么打」。做成全服会出现「别人关了死亡锁，
我的手感跟着变」。因此闸门读的是「打这一下的那个玩家」的设置，见
`AttackOptions.deathLock(uuid)` / `areaRadius(uuid)` / `projectileSplash(uuid)`。
投射物速度与射程**没有面板项**，只有 `-Dstar_sword.attack.projectileSpeed/projectileRange`。

## 危险区（3 项，默认全关 + 默认要 OP）

面板在**攻击**与**清场**两个标签页各插入一小节「**危险区**」（红字标题 + 一行灰色副标），
里面是三条"玩家可操控的处置能力"。它们与其它开关的区别是**三处硬约束**，都由
`dispatch/DispatchPolicy.Danger`（纯函数）统一裁决，面板与服务端读同一份：

| 面板项 | id | 默认 | 作用 | 后果 | 回退 |
|---|---|---|---|---|---|
| 攻击时打空目标类（方法层） | `attack_dispatch_hollow` | **关** | 对**本次命中实体**的运行时类做 `redefine`：方法体→默认返回 | 只对本次进程生效；**连带废掉该类所属模组的全部功能** | 重启服务器 |
| 攻击时重建目标所在容器 | `attack_dispatch_swapcontainer` | **关** | 替换**目标所在维度**的实体容器（`EntityTickList`） | 共享结构，其它模组也看到新容器；用于打断"把我加回来"型自愈 | 重启服务器 |
| 移除不豁免玩家 | `attack_remove_including_players` | **关** | 只放宽 `RemovalPolicy` 的**玩家豁免**分支 | 对方客户端可能卡死/掉线、与复活类模组冲突；不可撤销 | 关开关**立即**恢复；已发生的移除需重启/重进 |

通用规则：

* **默认全关**：三条 `defaultValue` 在 `MechanicRegistry.dangerousPlayer` 里写死为 `false`，
  单条注册改不动；全关时攻击路径 0 动作、0 日志。
* **默认要 OP**：新增配置 `-Dstar_sword.mechanic.dangerousOpLevel`（默认 **2**，`0` = 任意玩家，私服用）。
  非 OP 在面板里**灰掉不可点**，悬停显示「需要管理员权限」；服务端在写入与执行时各校验一次
  （不能只靠客户端置灰）。
* **面板开关 = 命令行的 `--confirm`**，但触发判据一条都不少：必须**潜行攻击**
  （`isShiftKeyDown`）；非潜行只记一条 `dispatch.auto.armed`（40t 限频）。
* **目标 = 本次命中的实体**：`AttackTargets.last(playerId)` 记录最近命中的**非玩家**实体 UUID + 运行时类；
  处置目标就是它的 `getClass()`（`-Dstar_sword.dispatch.scope=class|jar`，默认 `class`）。
* **排除面**：玩家 / 我方受保护实体 / 平台类 / 我方类 ⇒ 只记 `dispatch.auto.skip reason=…`，不执行。
* **限频**：同一玩家同一目标类 30s 内最多 1 次；每会话每玩家最多 3 次
  （`-Dstar_sword.dispatch.maxPerSession`，0–100）。
* **单一路径**：一律走 server 主线程 + `DispatchEngine`（队列 / 每 tick 20 类预算 / 平台与 launch 服务拒绝面），
  不存在"攻击时直接 redefine"的第二条实现。
* **逐类日志**：执行时每条 `dispatch.hollow class=… methods=… ok=1`，结束时打印
  「本次处置只对当前进程生效；如需恢复请重启服务器」；容器重建打 `swap.done`。

「移除不豁免玩家」的**行为边界**（刻意只放宽一层）：

| 层 | 开关关闭 | 开关打开 |
|---|---|---|
| 移除理由白名单（`RemovalPolicy`） | 当前会话玩家：只放行 `UNLOADED_WITH_PLAYER` / `CHANGED_DIMENSION`，其余拒绝 | 当前会话玩家：**一律放行**，并记 `removal.player.removed reason=…` |
| 旧实体（重生替换/重复登录清理） | 一律放行 | 一律放行（不变） |
| 血量写入 / 死亡流程 / 存在性恢复 | 原判据 | **原判据（完全不动）** |
| 开关生效时机 | — | 打开立刻放宽；关闭立刻恢复（无需重启）；玩家退服/停机自动收回 |

打开/关闭各留一条审计：`removal.exempt.disabled player=…` / `removal.exempt.restored player=…`；
`RemovalPolicy` 本身保持"零 Minecraft 依赖"，审计出口由 `MechanicPlayerState` 接到 `ModLog`。

> **边界说明（刻意为之）**：这条只放宽「这次移除该不该被拒」这一层。看门狗的重挂载/存在性恢复、
> 血量权威、死亡压制仍然按原逻辑跑——所以对受保护玩家可能出现"移除了又被加回来"。
> 那是"不豁免玩家"没有、也不应该覆盖的部分；想连恢复一起压住属于另一条能力，不在本开关语义里。

**死亡锁按玩家怎么实现**：锁在创建时记下归属玩家（`ModConstants.KILL_LOCK_OWNER`），
每 tick 的压制按归属玩家的开关决定要不要继续；归属玩家关掉开关后，他的锁在一次 tick 内被释放。

每行右侧的「删档」按钮 = **删除该项的存档项并回到默认**。

**数值项的操作**：拖动滑杆时只改本地预览，松手才发包——服务端有 80ms 写频限制，
拖动中每帧发包会被丢掉大半，看起来像卡住。松手后约 1 秒内仍显示本地预览，
之后一律以服务端快照为准（被拒也会自己纠正回来）。

### 删档是否即时生效

| 层面 | 何时生效 |
|---|---|
| 内存值（本局行为） | **立刻**。`MechanicRegistry.reset` 删完马上把值改回默认（全服项调 setter，玩家项清 NBT 后读到的就是默认） |
| 玩家 NBT | 立刻从 `PersistentData` 移除；随玩家下一次保存/下线写盘 |
| 世界存档 | 立刻从内存的 `values` 移除并 `setDirty()`；**落盘在下一次世界保存/停机** |
| 跨保存是否保持 | 是。`MechanicGlobalState.cleared` 会跳过被删的项，自动保存不会把默认值重新写回去；只有再次切换该项才会重新写入 |

所以「删档」的语义是：**这一秒行为就变了，且重启后仍是默认/`-D`**，而不是「等重启才生效」。

## 持久化的读写时机

| 时机 | 动作 |
|---|---|
| 面板切换成功 | 玩家项写玩家 NBT；全服项写存档并 `setDirty()` |
| 玩家登录 | `MechanicPlayerState.syncFromNbt` 把反击/反射灌回内存表 |
| 玩家死亡克隆 | `MechanicPlayerState.copyTo` 搬运 `StarSwordCounterAttack` / `StarSwordReflection` |
| 服务端启动 | `MechanicGlobalState.get(server)` 读档并**逐项套用**（`ServerStartedEvent`） |
| 世界保存/停机 | 原版 `SavedData` 机制把 `values` 写盘，写盘前按内存当前值刷新 |

「严格写入语义」对应 `HealthWritePolicy`：开启后只要存在权威值，任何血量写入都被替换为该权威值
（治疗也突破不了）；关闭则只拦减血与非法值，允许合法抬高。

## 界面样式

独立的白底小卡片（HMCL 风格）：固定 **400** GUI 像素宽、居中显示；纯白卡片 + 浅灰标题栏
（30px，含标题、副标题与右上角 `×`）+ **20px 分组标签页**（当前组蓝色实心、其余浅灰，
悬停淡蓝）+ 深灰正文 + 蓝色开关滑轨；卡片四周只叠一层很淡的纱（`0x26` 黑），
不整屏压暗，也不调用 `renderBackground`（保留世界画面）。字体一律不描边。
行高 32px，子项左侧缩进 12px 并带一条 1px 竖线标记父子关系；**数值行 46px 三行**（名称+取值 / 说明 / 整宽滑杆），避免档位名称压住右侧「删档」按钮。
**危险区**另有两档高度：小节标题行 26px（红字「危险区」+ 一行灰色副标），危险项行 48px
（名称 + 最多三行红/灰警示小字，超出截断加省略号）；警示小字按同一个纯函数
`DispatchPolicy.Danger.fitLines` 折行，宽度上限 320px（面板 400px 宽也不会溢出）。

## 权限与校验（服务端）

1. 手持星辉剑（`ModConstants.isHoldingSword`）；
2. 该开关存在（`MechanicRegistry.byId`）；
3. `player.hasPermissions(def.opLevel())` —— 玩家项 0，全局项 2，**危险区三项默认 2**
   （`-Dstar_sword.mechanic.dangerousOpLevel`，0 = 任意玩家）；
4. 同一玩家两次写入间隔 ≥ 80ms（防拖拽刷包）。

任何一条不通过都会记 `ModLog.defense` 并丢弃，**不会**回发假状态。通过后回发全量快照，
界面永远显示服务端权威值（这也顺带补上了「移除模式原本没有回同步」的缺口）。

## 网络协议（追加式，既有 packet id 不变）

| id | 包 | 方向 | 内容 |
|---|---|---|---|
| 10 | `MechanicSnapshotPacket` | S2C | 全量快照：id / 类型 / 值 / 是否可改。**2.3.9 起按类型分叉**：开关写 boolean，数值项写 double |
| 11 | `MechanicSetPacket` | C2S | id + 是否数值 + 目标值（幂等，不是取反）。开关与数值项共用一个包，服务端按注册表类型复核 |
| 12 | `MechanicSnapshotRequestPacket` | C2S | 空包，请求一份快照 |
| 13 | `MechanicResetPacket` | C2S | id，删除该项的存档记录 |

> **协议不兼容**：2.3.9 改了 10 / 11 的载荷布局（加了 type + double），
> 必须客户端与服务端同一版本。混用旧版会解出乱值（长度不符时由 buf 越界暴露），
> 因此这版同时把 `mods.toml` 的版本推到 2.3.9。

## 新增文件

```
src/main/java/.../helper/MechanicRegistry.java          开关声明（id/作用域/权限/默认值/读写器）
src/main/java/.../helper/MechanicService.java           服务端：快照、校验、限频、写入
src/main/java/.../client/ClientMechanicState.java       客户端权威快照缓存
src/main/java/.../client/gui/MechanicPanelScreen.java   面板界面
src/main/java/.../networking/packet/MechanicSnapshotPacket.java
src/main/java/.../networking/packet/MechanicSetPacket.java
src/main/java/.../networking/packet/MechanicSnapshotRequestPacket.java
src/main/java/.../networking/packet/MechanicResetPacket.java
```

改动（均为追加，无行为改写）：

- `networking/ModMessages.java`：注册 4 个新包（id 10–13，含 `MechanicResetPacket`）+ 4 个发送方法；
- `helper/MechanicRegistry.java`：面板写「防缴械」时补发一次 `AntiDisarm.syncToClient`。这是
  既有入口 `ToggleAntiDisarmPacket` 的副作用（写完自有存储 `config/star_sword/antidisarm/state.tsv`
  后同步「开关 + 备份」给客户端），
  客户端那半条防缴械（本地预判回填 / 缺剑通知）以它为总闸，漏了就变成「面板显示已开、
  客户端逻辑仍按关闭跑」；旧玩家 NBT 的两个键只在登录时迁移并删除，见
  [`antidisarm-store.md`](antidisarm-store.md)；
- `event/ModForgeEvents.java`：登出时清掉面板写入限频表（`MechanicService.forget`）；
- `client/ModKeybinds.java`：新增 `OPEN_MECHANIC_PANEL`（默认 `M`）；
- `client/ModClientForgeEvents.java`：新增面板开关键处理；`forceClientScreenRecovery` 现在**只关死亡界面**
  （2026-12-06 起取消了"非白名单界面每 tick 强制关闭"，否则会把其它模组 GUI 一起关掉；机制面板无需再登记白名单）；
- `resources/assets/.../lang/{zh_cn,en_us}.json`：各新增对应面板文案键——每个注册项一对
  `gui.<modid>.mech.<id>` / `.desc`，另有分组名、标题、按钮等通用键；数量随 `MechanicRegistry` 变化，不写死。

## 想继续扩的话

加一个开关只需在 `MechanicRegistry` 里加一行 `player(...)` 或 `global(...)`，
再补两行语言键（`gui.<modid>.mech.<id>` 与 `.desc`）——网络层与界面都不用动。


---

## 控制面（2026-12-14，D 段）

机制开关有三条控制入口，**权威状态在 native**（`ss_ctrl`）：

| 入口 | 路径 | 说明 |
| --- | --- | --- |
| 游戏内面板 | `MechanicPanelScreen` | 薄视图：读 native 快照渲染，点击只发命令 |
| 命令文件 | `config/star_sword/nativecmd/<seq>.cmd.tsv` 的 `ctrl.set/ctrl.get/ctrl.dump` | 面板打不开时用 |
| OS 热键 | `tools/hotkey`（`Ctrl+Alt+Shift+F9` panic / `F10` 切换 `attack_dispatch_hollow`） | 输入被吞时的最后出口 |

### 状态文件

```text
config/star_sword/mechanic.state.tsv
version 1
pid <最后写入者 pid>
<id>	<bool|num>	<value>	<updatedAtMs>	<by>
```

- native 启动时不存在则按 38 项默认表生成；运行期每 200ms 检查 mtime，外部修改会重读并记
  `ctrl.reload changed=N`；坏行跳过并记 `ctrl.reload.skip id=... reason=...`。
- **手工改**：直接编辑该文件（保存后 ≤200ms 生效）；值写 `1/0`、`true/false`、数值。
  **`pid` 必须保持当前进程的 pid**：旧进程的 `pid` 表会被 native 拒绝（`ctrl.pid.mismatch` /
  `ctrl.stale action=ignore-runtime`），Java 侧 `ctrl.dump` 也会忽略非当前进程的 snapshot，
  不会把旧进程状态当成本次执行态。手工改表前请把 `pid` 更新为当前游戏进程 pid。
- Java 侧 `ControlMirror` 在每次成功的 `ctrl.dump` 后把**变化项**推到 Java 执行层
  （`AttackOptions`、`HealthWritePolicy`、`spawn_prevention` 等），面板显示与执行层使用同一份
  native 权威值；该镜像不反向写玩家状态。首次快照里 `by=default` 的条目视为“本进程尚未显式设置”，
  会用 Java 当前值（`-D`/NBT）灌回 native，避免编译期默认值静默覆盖既有设置；之后 `by!=default`
  的 native 值才作为权威。会写玩家 NBT/同步包的镜像动作统一切到服务端主线程。
- 写文件请整体替换/原子保存；运行中的 Java 面板**不会**直接写这个文件，它只发 `ctrl.set`。

### 三档语义（面板顶部 `control=`）

| 档 | 判定 | 行为 |
| --- | --- | --- |
| `native` | 500ms 内 `ctrl.dump` 成功 | 面板读 native 快照；点击发 `ctrl.set` |
| `degraded` | 命令 500ms 无结果 | 退回 Java 实现，危险区标 `fallback`，日志 `ctrl.timeout`（限频） |
| `java-fallback` | 无 DLL / 命令通道关闭 | 完全走现有 Java 实现，能力不减但更易被拦 |

### 危险区与执行闸门

- 危险区三条（`attack_dispatch_hollow` / `attack_dispatch_swapcontainer` /
  `attack_remove_including_players`）的**编辑准入**与其它开关一致：OP 权限（默认 2）、
  手持星辉剑、限频。当前开关值只用于显示，**不会**因为 native 快照里该开关仍为关闭
  就禁止把它打开；面板与服务端都不会再用“当前值/闸门”卡住编辑（否则默认关闭时会自锁）。
- **执行面**仍由 native 把关：native 执行 `hollow/restore/swapcontainer/deepremove` 前会查
  权威状态表，开关为关闭时记 `nativecmd.refuse reason=switch-off`，**不执行**；这只是
  执行时的判定，不是编辑权限。
- 每进程每个开关最多执行 3 次（`ctrlbudget`），超限 `reason=budget`。
- `rereg` / `panic` 是安全例外：不受开关门控（否则 panic 会被锁死），但仍受目标/预算校验。

### 回滚

- 状态表是**当前进程**的控制面；删除该文件并重启即回到编译期默认（不会改任何默认值）。
- 关掉 native 控制面：`-Dstar_sword.ctrl=off`（退回 Java 实现）。