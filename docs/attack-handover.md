# 攻击侧交接文档（2.3.18 起，基线 2.3.30）

> 适用版本：2.3.30 基线（2.6.3 核对） · 最后核对：2026-12-14
> 交给下一个会话：这是**攻击侧**（主动改血量 / 读侧劫持 / 移除 / 血量发现器）的现状说明。
> 防御侧另有 `docs/defense-worklog.md`，两边共享同一批文件，改动前请先读本文件的 §7。
> 本文结论来自读代码 + 编译验证；历史实机记录见 §0.1 与 §5，2.3.25 之后的改动未实机复测。
> 2.4.0 起新增的 dispatch、第三档准入制、拦截面、控制面不在本文范围；当前总览见
> [`handover-2.6.3.md`](handover-2.6.3.md) 与 [`README.md`](README.md)。

---

## 0. 元信息

### 0.1 版本演进

| 版本 | 主题 | 验证状态 |
|---|---|---|
| 2.3.18 | 攻击侧交接基线（移除 / 断根 / 发现器） | 实机（2026-12-06 等） |
| 2.3.21 | 剑攻击对齐 `rootclass`（补清持有类 + `autoHolderFallback` 缓存） | 实机部分验证 |
| 2.3.23 | 换字段后清旧容器 + 断根后清理窗口（`PURGE_WINDOW_TICKS=60`） | 未实机复测 |
| 2.3.24 / 2.3.25 | 字段级身份清扫，移除统一为 `VANILLA` / `LIST` 两档 | 2.3.25 实机（复现 already tracked）；修复未复测 |
| 2.3.26 / 2.3.27 | 修 "Entity is already tracked!"、去硬编码（通用 tracking / 同前缀静态容器清扫） | **实机未复测**（仅编译 + 离线自测） |
| 2.3.28 | `channelGuard` / 重挂载看门狗 / `StaticContainerIsolator`（防御侧） | 仅离线 |
| 2.3.30 | 防移除 E0–E3 + E6-A/B + E5 + L5 第 4 档（防御侧） | 仅离线（native 为 `-agentpath` 夹具） |
| 2.4.0–2.6.3 | dispatch / 第三档准入制 / P4 拦截面 / 控制面（主要落在策略与防御侧） | 见 [`handover-2.6.3.md`](handover-2.6.3.md)；攻击侧 2.3.25 后仍未整体真机复测 |

### 0.2 产物与构建

| 项 | 值 |
|---|---|
| 产物 | 开发包：`build/libs/star_sword_mod-<version>.jar`；发布：`gradlew distJar` → `dist/*.JAR` + `.sha256` |
| 构建 | 见 §8（**必须** JDK 17 + offline pins init 脚本） |

---

## 1. 文件地图

### 1.1 入口层（谁触发攻击）

| 文件 | 职责 |
|---|---|
| `helper/StarSwordAttack.java` | **唯一的攻击路由**：`ray`（左键）、`projectileImpact`（投射物）、`area`（Shift+右键清场）、`throwProjectile` |
| `event/ModForgeEvents.java` | Forge 事件：`onAttackEntity`（转调 `ray`）、`onServerTick`（死亡锁/延迟补刀/发现器复核）、`onServerStopped`（清理）、玩家生命周期 |
| `item/StarSwordItem.java` | 物品属性（无限攻击力）、右键入口、每 tick 防御子系统兜底 |
| `networking/packet/LightningStrikePacket.java` | 客户端射线命中包（**服务端会自己校验距离/视线，不信任客户端**） |

### 1.2 内核层（怎么写死一个目标）

| 文件 | 职责 |
|---|---|
| `helper/KillHelper.java` | 攻击主流程：`executeFullAttack` / `executeFullAttackWithHealthZero` / `executeReflectionKill` / `applyAllDamageTypes` / 延迟补刀 / **死亡锁**（`lockTarget` + `enforceDeathLocks`） |
| `helper/AttackHealthWriter.java` | **写血量的唯一出口**：`write`（按 `WriteLayer` 选层）、`applyMaxHealth`、`zeroMaxHealth` |
| `util/ReflectionHelper.java` | 三层直写：`setHealthDirectly(target, value, layer)`：字段路径 → 同步数据键 → `setHealth`；候选逐个试写并校验 |
| `util/HealthFieldResolver.java` | 字段路径解析：ASM 读 `getHealth()` 的 GETFIELD 序列 + 对象图兜底，**多候选**（`candidates()`）+ 两级负缓存 + 声明者缓存 + 字节码来源分级（`BytecodeSource`） |
| `helper/ZeroingChain.java` | 反射清零链：写血量 → 清同步数据 → 清状态字段，按 `ZeroingMode` 拆分 |
| `util/ShadowFieldSampler` / `ShadowFieldDetector` | 影子字段：采样 + 常量同值/皮尔逊判定，写血时一并写（防"改了又变回去"） |

### 1.3 移除层

| 文件 | 职责 |
|---|---|
| `helper/EntityRemover.java` | **唯一移除实现**：按"引用身份"直接清扫实体存储的底层容器（不调任何 `remove` 方法）+ 直写 `removalReason/levelCallback` + **回读验证**（L1–L8 见 §10.1；L5 第 4 档开关见 §10.2）；对外 `clearFromLists`（LIST 档）+ `tickRechecks/clearRechecks`（延迟复扫队列）；VANILLA 档由 `LootHelper.forceRemoveAndDrop` 收尾 |
| `helper/RemoveDepth.java` | 两档：`VANILLA(0)` 原版 remove / `LIST(1)` 字段级身份清扫（2.3.25 起旧 HARD 并入 LIST；旧编码 1、2 与 `hardRemove` 字符串都映射到 LIST） |
| `helper/LootHelper.java` | 主动掉落（`dropAllDeathLoot` 反射调用 + 单次保证） |

### 1.4 读侧 / 通道

| 文件 | 职责 |
|---|---|
| `helper/AttackReadSide.java` | `getHealth()` 读侧劫持入口：开关 / 内部读豁免 / 受保护玩家豁免 |
| `helper/ModifyHpDamageChannel.java` | `DATA_MODIFY_HP_DAMAGE_ID` 通道：命中累加，`min(真实读数, maxHealth×(1−累计))` |
| `helper/AttackTargets.java` | 攻击窗口登记，**引用计数**（嵌套调用不会互相抹除） |
| `helper/KillLockProfile.java` | 死亡锁重放档位：伤害口径 / 是否清零 / 是否移除 + 档位 |
| `helper/AttackOptions.java` | **攻击侧开关总表**（按玩家 + 全局），含 `WriteLayer`、`ZeroingMode` 枚举 |

### 1.5 发现器（P1–P4，新增子系统）

| 文件 | 职责 |
|---|---|
| `discovery/ValueHandle.java` | 任意持有者 + float 字段的读写句柄（**根不限于实体**） |
| `discovery/HealthCandidate.java` | 候选：`Kind`（存储/计算/派生）+ `Polarity`（health/damage）+ score + evidence |
| `discovery/FieldSnapshot` / `HealthDiffer` / `DiscoveryReport` | **P1 差分**：伤害前后全字段快照 → 打分 → 报告；含 3 tick 派生复核队列 |
| `discovery/ObjectGraphWalker` / `StaticRootWalker` / `LoadedClassProvider` | **P2 静态根**：实体引用图 BFS + 模组包静态 Map/List 展开；扫描包 = 本模组包 + **目标实体所属 mod 的包** + CSV 白名单 |
| `discovery/FieldUsageAnalyzer` / `PolarityClassifier` | **P3 极性**：ASM 扫读写点/常量比较/死亡流程 → 判 health 型 vs damage 型 |
| `discovery/DiscoveryWriter.java` | **P4 写回**：聚合并按极性写入，三重安全阀（归属过滤 / 候选上限 / 写后复读） |
| `discovery/DiscoveryOptions.java` | 发现器开关（独立于 `AttackOptions`） |
| `agent/AgentInstrumentation.java` + `agent/…/StarSwordAgent` | 运行期类枚举桥接（`Instrumentation` 从 agent 推给模组，失败自动降级） |

### 1.6 断根层（`sever/`，2026-12-04 新增，来自外部研究工具 harness-agent-sever）

> 定位：**"本体外置"目标（杀不死）的通用移除**——从所有已加载类的静态字段出发做对象图 BFS，
> 找"能到达目标的容器"，再用 Unsafe 直接改容器底层存储把"通向目标的引用链"摘掉。
> 详细设计/验证见 `_research/06-工具与代码/harness-agent-sever/` 与
> `_research/03-实验记录/2026-12-04-断根工具最终版跑通.md`。

| 文件 | 职责 |
|---|---|
| `sever/SeverOptions.java` | **断根开关表**（按玩家 + 全局默认；纯 JDK，可离线断言）。面板/编辑器只需读写这里的 getter/setter |
| `sever/SeverScan.java` | 静态根枚举 + 对象图 BFS + 两轮命中（纯 JDK） |
| `sever/SeverSurgery.java` | 容器手术：压缩摘除 / 静态字段换同类型空容器 / 数组重建（纯 JDK，不改方法体、不改字节码） |
| `sever/IdentitySweeper.java` | 通用"按引用身份清扫容器"：Map/Collection/嵌套对象 + 包装解包；Map 的 key 命中；保护 ArrayList 退化写 `elementData/size`（纯 JDK） |
| `sever/StaticContainerIsolator.java` | **目标模组静态容器的身份隔离**（纯 JDK）：整表相关→换空/黑洞容器 + 清旧容器；混合→过滤式重建 + 清旧；受保护容器→就地摘除；换字段后回读验证 |
| `sever/SeverReflect.java` / `sever/SeverStorage.java` | Unsafe 字段读写 + `ArrayList.elementData/size` 底层访问（纯 JDK） |
| `sever/SeverLog.java` | 纯 JDK 日志接口（运行期注入 `ModLog`，离线注入捕获实现） |
| `sever/SeverEngine.java` | 模组侧门面：开关裁决 → 从 `LoadedClassProvider` 取已加载类 → 扫描/手术 → 可选实体移除 → 冷却/限频 → 日志 |

接入点（共享文件只加"接线的一行"）：`KillHelper.executeFullAttack`（左键/投射物/清场的内层攻击后）、
`KillHelper.executeReflectionKill`、`KillHelper.enforceLockedTarget`（死亡锁每 tick 重放前，有冷却）、
`ModForgeEvents.onServerStopped`（清冷却表）；另有调试入口（op/控制台，仍受 `SeverOptions` 总闸裁决）：
- `/starsword root <target>`：对指定实体跑一次断根 + 实体移除（验收 L3 用）；
- `/starsword rootclass <类名或唯一子串>`：按"持有类"清所有静态容器（`severclass` 兜底）。
  用于 Flashfur 这类"根在静态 final 列表、但目标实体不可达"的场景，
  例：`/starsword rootclass MetapotentFlashfurLevel`；找不到唯一类时会打印候选全限定名。
  类名 token 解析已按"全限定名 → 简单名精确 → 排除生成类后唯一子串"分层（lambda/`__Xxx` 生成桥类
  不会再让选择失败）；也可给 `-Dstar_sword.sever.fallbackClassTokens=...` 让 `find` 无命中时自动走这条路。
  **清容器后会继续移除代理实体**（元素引用 + 同包孤儿扫描，开关 `removeOrphanEntities` 默认开），
  并清理 BOSS 血条、调用持有类 `clearDirectory` 清落盘（`clearHolderPersistence` 默认开）；
  否则只会"渲染消失、碰撞箱/血条还在、重进静止透明实体"。
  逆向依据：`_research/未归档/2026-12-04-Metapotent Flashfur-remove防御提炼.md`。

**验证状态（2026-12-04）**：
- `.\gradlew.bat compileJava -x createMinecraftArtifacts -I gradle\offline-pins.gradle` 通过；
  `jar` 产物内含 **2.3.18 快照 24、2.3.30 实测 27** 个 `sever/` 条目（含 `SeverSinkContainers` 黑洞容器、`IdentitySweeper` 身份清扫器）；
- 离线自测 `tools/SeverSelfTest.java` 全 PASS（受保护集合、List/Map/数组手术、大 Map 跳过、
  共享 controller 第二轮回补、无 agent 降级、开关表默认值/读写）；
- **实机验收已做（2026-12-04 22:37–22:41，专用测试服）**：`/starsword root` 后实体真正移除，
  **区块卸载→重载、整服 stop→start 均不再出现**；证据见
  `_research/04-证据/logs/2026-12-04-断根L3-真移除验收.md`；
- ⚠ 实体移除判定不能只看 `@e` / `execute if entity`：那只证明 L1 `EntityLookup` 被摘。
  必须连 **L3 `EntitySection.remove`** 一起做（`EntityRemover` HARD 已实现），
  并用"区块卸载→重载 + 整服重启"验收；`isRemoved()` 因 agent BODY 注入不可信。
  外部 harness-agent sever 仍是 L1/L2（假移除），只作研究参考。
- **2026-12-04 23:28/23:40 客户端实机**：立方兽 `/starsword root` → L3 移除成功、无残影；
  Flashfur `rootclass` token 已修（`replaced=1`），但"清列表"只让渲染消失，碰撞箱/血条/粒子仍在
  → 已按逆向结论补"直调 final `remove(RemovalReason)` + 移除代理实体 + BOSS 血条 + 清落盘"
  （见 §5 S7），待用新 jar 复测。
- **2026-12-05 00:04–00:07 专用服回归**（final remove + `EntityRemover.hardRemove` 组合）：
  立方兽 `finalRemove=true`、`EntitySection` 摘除；区块卸载→重载、整服 stop→start 后均不出现。
- **2026-12-06 16:54–16:57 客户端实机（两个子代理交叉分析）**：
  - 服务端断根延迟已修好：28 次攻击 → 28 个目标全部移除，**69ms–1.08s**（中位 113ms），
    不再有 21s 案例；`finalRemove=true` 56 次、`false` 0 次；
  - 客户端**无卡顿**（`Can't keep up`=0、Watchdog=0、40-tick 心跳稳定 2s）；
  - **剩余问题（未修，见 §5 S9）**：目标 Boss 在无限复制（67s 内 2393 个不同 UUID，峰值 ~59/s），
    断根速度 ~1/s，且清完 2–5ms 内就出现新个体 → 看起来"没生效"，实际是"删不完"；
  - 两处诊断日志已加（`RootSever 跳过：断根总闸关闭`、`已发送 ClientboundRemoveEntitiesPacket`），
    方便下一轮确认"总闸是否真的开着"和"客户端是否收到移除包"。
- **2026-12-06 17:3x 修复（`star_sword_mod-2.3.21`，已实机验证部分生效）**：剑攻击与 `/starsword rootclass`
  语义对齐——BFS 命中后补清持有类（整表+落盘）、`autoHolderFallback` 增加"命名约定 + 缓存由 rootclass 写入"、
  不可杀目标冷却期走"缓存持有类快速兜底"；详见同目录 S9 证据文档 §7。实机结果：Monolith 三条路都能清，
  Flashfur 仍"清完又出现"（见下一条）。
- **2026-12-06 18:20 修复（`star_sword_mod-2.3.23`，未实机复测）**：17:3x 的"剑攻击对齐 rootclass"实机后
  Monolith 已能清，但 Flashfur 仍"删一只补一只 / 命令要两次"。日志复盘定位到：
  **`SeverSurgery` 只把静态字段换成新空容器、没清旧容器**，旧列表仍被 tick/渲染引用
  （`severclass REPLACED ... size=0` 与服务器线程 `Metapotent Flashfur` 构造日志同时出现）。
  2.3.23 修：① 换字段后**旧容器就地清空**（`oldSizeAfter=0`）；② 新增**断根后清理窗口**
  （`PURGE_WINDOW_TICKS=60`，`ModForgeEvents.onServerTickStart` → `SeverEngine.tickPostSeverPurge`
  每 tick 再清持有类/同包孤儿）。详见 `_research/04-证据/logs/2026-12-06-S9-复制风暴-字节码定位.md` §8。
- **2026-12-06 21:0x 重构（`star_sword_mod-2.3.25`，未实机复测）**：移除不再分两份实现——
  `EntityRemover` 只保留**一套字段级身份清扫**（`sever/IdentitySweeper`，纯 JDK）：按引用身份清
  `EntityLookup`(byId/byUuid)、`EntitySection`(**allInstances + byClass 的 List**)、`EntityTickList`、
  `PESM.knownUuids/loadingInbox`，直写 `removalReason` + `levelCallback` 字段，再**回读验证**
  （残留则重扫一次）；旧 HARD 实现已并入 LIST（编码/字符串兼容映射）。对"所有 remove 方法都被 mixin 封死"的目标模组
  也不依赖方法调用。**移除档位同时收敛为两档：`VANILLA` / `LIST`**（面板滑杆 0..1；旧存档 1/2 都是 LIST），
  不再保留"行为相同的两个档位"。离线自测新增 `IdentitySweeper` 用例（嵌套 byClass / 保护 ArrayList 底层清空）。
- **2026-12-07 00:52 修复（`star_sword_mod-2.3.26`/`2.3.27`）**：2.3.25 对**普通 Flashfur（`BossEntity` +
  `IRespawningEntity`）** 实机崩溃：`IllegalStateException: Entity is already tracked!`
  （`Respawning.respawnEntity → EntityUtil.forceAddEntity → PESM.addNewEntityWithoutEvent → ChunkMap.addEntity`）。
  原因：移除清掉了 section/lookup，但 **`ChunkMap` 的 tracking 记录还在**，
  目标模组下一 tick 发现"实体不在世界"就 forceAdd，撞上"already tracked"。
  2.3.26 先加了 L6 `ChunkMap` tracking 清扫 + L7 目标模组重生注册表清扫；
  **2.3.27 按"通用"原则重写，去掉硬编码**：L6 不再点名 `entityMap`/`TrackedEntity`，改为在 `ChunkMap`
  字段里找"值类型含 `Entity` 字段的 Map"（tracking 表的通用特征）后做身份清扫 + **包装解包**
  （`IdentitySweeper` 支持"Map value / Collection 元素是包装对象、内部字段引用目标"时删该条目）；
  L7 不再点名 `Respawning`/`RESPAWNING_ENTITIES`，改为**从目标类包名前两段推导模组根前缀**，
  枚举同前缀已加载类的静态 Collection/Map 做身份清扫（agent 不可用则静默跳过）。
  全程只用 `Field.get/set` + JDK 容器操作，不调用目标模组方法；回读验证覆盖 `ChunkMap`/同前缀静态容器。
- **2026-12-08 改动（2.3.28）：L7 从"就地删条目"升级为"容器身份隔离"**
  （`sever/StaticContainerIsolator`，纯 JDK、可离线自测）。原因是"只删条目"删不掉"目标模组每 tick 登记"：
  容器对象还是那一个，模组下一 tick `add()` 加回的仍是**当前生效的同一张表**。现在按"有没有附带损失"分三档：
  ① **整表相关** → 换同类型空容器（黑洞模式下换 sink 容器，吞掉未来写入）+ **旧容器就地清空**，O(1) 不复制；
  ② **混合表** → 过滤式重建（新建同类型容器、复制条目、换字段、在新容器上身份清扫）+ 旧容器清空，
  **保留无关条目**（不误伤同模组其它实体）；③ 构造/写入被保护（`add` 是空操作）/验证失败 → 退回就地摘除。
  两处相对现成做法的取舍：**换完必须清旧**（只换字段时 JIT/别处缓存的旧引用仍能看到目标，2.3.23 实测）、
  **先探测再复制**（受保护容器会静默丢条目）。另外 L7 候选静态字段按模组前缀缓存（失效条件=已加载类数量变化），
  不再每次移除重扫 ~6 万类；`IdentitySweeper` 的 Map 清扫同时支持 **key 身份命中**（目标作 key 的条目也会清）。

---

## 2. 调用链

### 2.1 左键（唯一入口 `StarSwordAttack.ray`）

```
ModForgeEvents.onAttackEntity ─┐
LightningStrikePacket.handle ──┴→ StarSwordAttack.ray(level, player, target, shift)
        ├ 彩雷特效（shift 时补雷鸣）
        ├ shift → KillHelper.executeFullAttackWithHealthZero(target, player, level)
        │           └ 非玩家 → scheduleDelayedKill
        └ 否则  → KillHelper.executeFullAttack(target, player, level)
```

`executeFullAttack(target, player, level, allowZeroing)` 内部顺序：
1. `B1_PROCESSING` 递归防护
2. `lockTarget` + `setLockProfile`（记录本次档位）
3. `AttackTargets.enter`
4. **P1 发现器**：`diffEnabled` 时先快照
5. `target.hurt(star_sword_absolute, MAX)`（+ 新的 `applyStarDamage` 口径）
6. `ModifyHpDamageChannel.addHit`（`getHealth` 开关）
7. 反射清零（`zeroingRequested` → `ZeroingChain.apply` + `applyMaxHealth`）
8. A2：`applyAllDamageTypes`（按玩家开关）
9. 禁生标记
10. **P1 后处理**：差分 → 报告 → `recheck(3 tick)`
11. `finally`：`AttackTargets.exit` / 解除 B1

### 2.2 Shift+右键清场（`StarSwordAttack.area`）

```
attractItemsInRadius（A11，可关）
→ 逐实体彩雷
→ 逐实体：玩家只打不摘；生物 → executeFullAttackWithHealthZero(..., allowZeroing=false)
→ 移除：只有两个开关
         clearRemove（摘不摘＝总闸）
         removeDepth（怎么摘）：VANILLA / LIST
         ⚠ 旧的「移除模式 Shift+C」与「硬摘除 clearHardRemove」已并入 removeDepth
→ 收尾 clearGroundDrops（掉落物 / 经验球，各自开关）
```

### 2.3 反射之符（`executeReflectionKill`）

写血量两次 → 星辉伤害 → `ZeroingChain.zeroChannels` → 延迟补刀 → 胜负判定后强制掉落。
**不含**虚空伤害（已全部移除，仅 A2 的 30 种里保留一条）。

### 2.4 死亡锁（每 tick）

```
onServerTickStart → KillHelper.enforceDeathLocks(server)
   每 tick：TTL-1 → 归属玩家的 deathLock 开关复核 → enforceLockedTarget
       enforceLockedTarget：按 KillLockProfile 重放
         星辉伤害（恒定）
         + applyAllDamageTypes（仅当档位记录过 且 玩家此刻仍开）
         + setHealth 直写（受 A14 开关）
         + 反射清零（仅当档位记录过）
         + 移除（仅当档位记录"会移除"且玩家此刻仍开 clearRemove）
```

### 2.5 发现器写回（P4）

`AttackHealthWriter.write` 在写之前先试 `DiscoveryWriter.tryWrite`：
命中并写成功 → 直接返回；未命中 → 走常规三层。

### 2.6 断根（`SeverEngine.trySever`，默认关）

```
executeFullAttack / executeReflectionKill 的 finally 之后
enforceLockedTarget 的"移除"步骤之前
        └→ SeverEngine.trySever(target, player, level, reason)
              ├ SeverOptions.enabled(playerId)?（默认 false，关掉 = 能力不存在）
              ├ onlyWhenSurvives && target 已死/已移除 → 跳过
              ├ 冷却（同目标 cooldownTicks 内不重复扫，防死亡锁每 tick 重扫）
              ├ LoadedClassProvider.loadedClasses()（没有 agent 能力 → 限频日志 + 跳过）
              ├ SeverScan.scan(target, classes, limits, log)（同步，硬预算 scanBudgetMs）
              ├ mode=FIND → 只打命中日志；mode=SEVER → SeverSurgery.sever(...)
              └ removeEntity && 手术数>0 → EntityRemover.clearFromLists(target, level)
                    = L1–L8 见 §10.1 表；默认受保护玩家豁免（`-Dstar_sword.attack.playerDeepRemove=true` 才深扫）
                      + L5 第 4 档开关（延迟复扫/收尾/客户端直写/SCC/经验）见 §10.2
                      + **回读验证** + 通知客户端（不依赖任何 remove 方法）
```

⚠ **"假移除"陷阱（2.3.25 起重新定义验收）**：只摘 `EntityLookup`/`EntityTickList` 会让
`@e`/`execute if entity` 看不见、tick 停止，但实体仍在 L3 `EntitySection → ClassInstanceMultiMap`
的 `allInstances/byClass` 里，区块卸载再加载会重建（立方兽实测残影）。
2.3.25 起 `EntityRemover` **不再调 `EntitySection.remove` 等方法**（目标模组可能把整个 remove 家族封死，
调了会被静默 cancel），而是按引用身份直接清 `allInstances` **和 `byClass` 里的 List**，
然后**回读验证** `lookup/section/ticklist/knownUuids/removalReason`；
验证通过 + "区块卸载→重载 + 整服重启后不出现"才算真移除，`@e` 看不见不是判据。

⚠ 断根是**同步跑在服务端线程**的重手段：真实整合包里一次扫描可达数百毫秒到 1 秒（`scanBudgetMs` 默认 1000），
开启后每次命中都会造成一次服务端卡顿；因此**默认关闭**，且同一目标有 200 tick 冷却。

---

## 3. 开关总表

### 3.1 攻击（`star_sword.attack.*`；面板 id 见 `MechanicRegistry`）

| 属性 | 面板 id | 默认 | 作用 |
|---|---|---|---|
| `setHealth` | `attack_set_health` | 开 | 直写当前血量的总闸 |
| `setHealthValue` | `attack_set_health_value` | 0 | 直写值（自由改值） |
| `writeLayer` | `attack_write_layer` | AUTO | `AUTO` 三层 / `SYNCED` 只写同步键 / `SETHEALTH` 只调 setHealth |
| `bytecodeHealth` | `attack_bytecode_health` | 开 | 层1 字节码字段路径开关 |
| `maxHealth` / `maxHealthValue` | `attack_max_health(_value)` | 关 / 20 | 改写目标血量上限（不可逆） |
| `starDamage` / `starDamageValue` | `attack_star_damage(_value)` | 开 | 星辉伤害口径 |
| `bladeDamage` | `attack_blade_damage` | — | 剑身基础伤害 |
| `allDamageTypes` | `attack_all_damage_types` | 关 | A2 30 种伤害轮打 |
| `deathLock` | `attack_death_lock` | 开 | 死亡锁 |
| `itemAttraction` | `attack_item_attraction` | 开 | 远距离拾取 |
| `areaRadius` | `attack_area_radius` | 128 | 清场半径 |
| `projectileSplash` | `attack_projectile_splash` | 6 | 投射物溅射 |
| `clearRemove` | `attack_clear_remove` | 开 | 清场是否移除生物（**移除总闸**） |
| `clearHardRemove` | **无面板项** | 关（代码默认 `false`） | ⚠ **已废弃的死开关**：`AttackOptions` 里还留着 getter/setter，但攻击路径已无读者（旧语义并入 `removeDepth`），**因无读者，实际不影响行为**，不要误以为它还能关掉硬摘除 |
| `clearItems` / `clearXp` | `attack_clear_items` / `attack_clear_xp` | 开 / 关 | 清场收尾清掉落物 / 经验球 |
| `removeDepth` | `attack_remove_depth` | `-D` 默认 VANILLA | 两档：`VANILLA` 原版 remove / `LIST` 清列表（**字段级身份清扫**：扫实体存储底层容器 + 直写 `removalReason/levelCallback` + 回读验证，不依赖 remove 方法；旧 HARD 并入 LIST） |
| `removeRecheck` | 无面板项 | true | §10.2 延迟复扫（2/10/40 tick） |
| `removeDeathFacade` | 无面板项 | true | §10.2 死亡收尾 facade + 死亡动画 / GameEvent |
| `removeClientDirect` | 无面板项 | true | §10.2 直写 Netty channel 发移除包 |
| `removeSccRemove` | 无面板项 | true | §10.2 原版 `ServerChunkCache.removeEntity` 清 tracking |
| `removeXp` | 无面板项 | true | §10.2 经验掉落（`lastHurtByPlayerTime` + 兜底 award） |
| `playerDeepRemove` | 无面板项 | 关 | §10.2 红队回归：受保护玩家默认豁免，`true` 才深扫 |
| `removeFinishHooks` | `attack_remove_finish_hooks` | 开 | 清列表档补 `stopRiding`/乘客/`invalidateCaps` |
| `getHealth` | `attack_get_health` | 关 | 读侧劫持（走 `DATA_MODIFY_HP_DAMAGE_ID` 通道） |
| `reflectionZeroing` | `attack_reflection_zeroing` | 开 | 反射清零唯一开关（总闸） |
| `blindZeroing` | `attack_blind_zeroing` | 开 | 无差别清扫子闸（扫同步数据/字段） |
| `zeroingMode` | `attack_zeroing_mode` | BOTH | `BOTH` / `WRITE_ONLY` / `CHANNELS_ONLY` |
| `shadowWrite` | `attack_shadow_write` | 关 | 影子字段一并写入 |
| `rayDistanceCheck` / `rayLosCheck` | `attack_ray_distance_check` / `attack_ray_los_check` | 开 / 开 | 服务端射线校验 |
| `rayMaxDistance` | — | 80 | 射线距离上限（仅 `-D`） |

### 3.2 发现器（`star_sword.discovery.*`，**都不在攻击表里**）

| 属性 | 默认 | 作用 |
|---|---|---|
| `enabled` | 关 | 总闸 |
| `diff` | 关 | P1 差分 |
| `staticRoots` | 关 | P2 静态根 + 实体引用图 |
| `writeBack` | 关 | P4 写回 |
| `maxCandidates` | 8 | 候选上限 |
| `staticDepth` | 3 | BFS 深度 |
| `maxElements` | 64 | 容器元素上限 |
| `followEntityPackage` | **开** | 静态根是否跟随目标实体所属包 |
| `scanPackages` | 空 | CSV 额外白名单 |

### 3.3 断根（`SeverOptions`，`star_sword.sever.*`；**不在攻击表里**）

| 属性 | 类型 | 默认 | 作用 |
|---|---|---|---|
| `enabled` | 按玩家 bool | 关 | **总闸**：关掉 = 断根能力完全不存在（不扫描、不写内存） |
| `mode` | 按玩家枚举 | `SEVER` | `FIND` 只扫描+报告（只读探针）/ `SEVER` 真正做容器手术 |
| `removeEntity` | 按玩家 bool | 开 | 断根成功后是否再调 `EntityRemover.clearFromLists`（字段级身份清扫 L1–L4 + 回读验证）把实体从世界移除 |
| `onlyWhenSurvives` | 按玩家 bool | 开 | 只在目标还活着/未移除时断根（已死就没必要重手段） |
| `cooldownTicks` | 全局 int | 200 | 同一目标两次断根尝试的最小间隔（防死亡锁每 tick 重扫） |
| `maxScansPerTick` | 全局 int | 1 | 同一服务端 tick 内最多几次扫描（保护 AoE 清场：几十只怪不会每只都扫一遍） |
| `fallbackClassTokens` | 全局 CSV | 空 | `find` 无命中时按"持有类"自动清静态容器（等价自动 `rootclass`）；Flashfur 可配 `MetapotentFlashfurLevel`。**默认空 = 不误伤**，配置前确认该类就是目标持有者 |
| `removeOrphanEntities` | 全局 bool | 开 | `rootclass` 清容器后，顺着元素引用 + 同包扫描把代理实体（如 `MetapotentFlashfurEntity`）也移除；关掉则只清容器、实体留着（会出现"渲染消失但碰撞箱/血条还在"） |
| `clearHolderPersistence` | 全局 bool | 开 | `rootclass` 后调持有类自己的 `clearDirectory(MinecraftServer, String)` 清存档目录（Flashfur：`world/metapotent_flashfurs/*.omnimob`）。不清理的话"列表空跳过保存"会留旧文件、重进世界从文件重建 |
| `autoHolderFallback` | 全局 bool | 开 | `find hits=0` 时在**目标实体同包**自动探测持有类（静态容器里装着与实体同名前缀的对象；Flashfur → `MetapotentFlashfurLevel`），唯一命中则自动 rootclass。让攻击路径也能无条件断根，不再只能手敲命令；多候选只记日志不猜 |
| `containerMode` | 全局字符串 | `empty` | `empty` = 同类型空容器；`blackhole` = **字段声明类型是接口**（`List/Collection/Set/Map`）时换成吞掉一切写入的恒空容器，防止清理后被重新 `add` 回来（磁盘重载/重生逻辑）。具体类字段（`ArrayList`/`ProtectedArrayList`）仍回退空容器。**默认 `empty`；`blackhole` 为可选激进模式，默认不启用**，只在"清空后仍被重新填回"的目标上开 |
| `maxStaticFields` | 全局 int | 20000 | 单次扫描最多枚举的静态引用字段 |
| `maxNodes` | 全局 int | 200000 | BFS 节点上限 |
| `scanBudgetMs` | 全局 int | 1000 | 单次扫描时间预算（同步跑在服务端线程） |
| `maxElements` | 全局 int | 5000 | 单容器元素上限 |
| `maxDepth` | 全局 int | 6 | 引用路径最大跳数 |
| `maxHits` | 全局 int | 200 | 命中条数上限 |

> 按玩家项 `null` 玩家（离线投掷者/后台逻辑）回落 `-D` 启动默认值。
> **面板/编辑器侧**：面板项 id 由 `SeverOptions` 声明为稳定契约（本类只声明、不注册）：
> `attack_root_sever` / `attack_root_sever_mode` / `attack_root_sever_remove_entity` /
> `attack_root_sever_only_when_survives`；读写 `SeverOptions.enabled/mode/removeEntity/onlyWhenSurvives(UUID)`
> 与对应 setter。状态输出用 `SeverOptions.describe(UUID)`、`SeverEngine.describe(player)`、`SeverEngine.stats()`。
> 这一层刻意不改 `MechanicRegistry`（面板项归另一条线）。

---

## 4. 关键契约（改动会直接破坏行为，务必先读完）

1. **只经 `AttackHealthWriter` 写血量**。不要在别处直接调 `ReflectionHelper.setHealthDirectly`——否则开关、改值、层选择、发现器、影子字段全部绕过。
2. **`AttackReadSide.internal(...)` 是内部读豁免**。任何"需要真实血量读数"的解析（字段定位、影子采样、差分、极性判定）都必须在这层里做；读侧劫持开着时，否则读到的是伪造值。
3. **`HealthJudgement` 是死亡判定的唯一权威**，且**不读 `getHealth()`**（读存储血量）。所以读侧劫持"杀不死"本模组在场的实体，只影响其它读者——这是设计，不是 bug。
4. **`B1_PROCESSING` / `AttackTargets` 是防递归 + 攻击窗口**：`AttackTargets` 是**引用计数**，不要退回 `Set`（嵌套会互相抹除）。
5. **死亡锁按 `KillLockProfile` 重放**，不要写死"三件套"；玩家中途关开关必须下一 tick 生效（`wantsRemove` 每 tick 重读）。
6. **`RemoveDepth` 两档互斥**，且只在"允许绕过"（`clearRemove`）时生效；2.3.25 起只剩
   `VANILLA` / `LIST`（旧 HARD 实现已并入 LIST，不再有"调存储对象方法"的第二份实现）。
7. **极性约定（已裁定）**：`DAMAGE_LIKE` 写 1.0，`HEALTH_LIKE`/`UNKNOWN` 写 `setHealthValue`。**判不出也照写**，不得因为极性不明而放弃。
8. **`getHealth()` 层的读侧改写只走 `AttackReadSide.apply`**，两个出口（agent 的 `getHealthBody` 与 Mixin 的 RETURN）必须一致。
9. **断根必须只经 `SeverEngine.trySever(...)`**：不要在别处直接调 `SeverScan`/`SeverSurgery`——否则开关、冷却、
   能力探测、实体移除、日志全部绕过；也不要在客户端线程/非服务端线程调用（扫描遍历的都是服务端对象图）。
10. **断根开关默认关闭，且关掉 = 能力不存在**：`SeverOptions.enabled(playerId)` 为 false 时连扫描都不能发生；
    不要为了"顺手"在攻击路径里无条件调用扫描。
11. **断根不替换方法体**：实现是 Unsafe 字段/集合底层写 + 反射调用，**没有任何字节码改写**；
    不要为了"更彻底"往 sever 包里塞 ASM/Transformer。
12. **"移除"的完成判据是"回读验证通过"，不是 remove 调用成功**（2.3.25 起）：
    `EntityRemover.removeCore` 按引用身份清扫 L1 `EntityLookup`（byId/byUuid）、L2 `EntityTickList`、
    L3 `EntitySection`（**allInstances + byClass 的 List，byClass 空 key 也删**）、L4 PESM
    `knownUuids/loadingInbox`，直写 `removalReason/levelCallback`，然后**回读**这些位置确认不再包含目标；
    任何"调 remove 方法后打成功日志"的写法都不合格（mixin 会静默 cancel）。`@e` 看不见 / `isRemoved()`
    也不能当完成判据（agent 可能改它的 BODY）。（2.3.30 起判据扩展见 §10.1 末行；`五层` 只是历史日志词，层数已到 L8）
13. **实体"真删除"方法要按签名解析，不能按名字/只调 remove()**：
    `Entity` 上真正执行移除链的是 `void(RemovalReason)` + **final** 的 `setRemoved`
    （1.20.1：生产 SRG `m_142467_`、开发映射 `setRemoved`；可覆写的 `remove`=`m_142687_`
    可能被目标模组掏空成空方法——Flashfur 代理掏空的就是它）。`SeverReflect.findFinalRemovalMethod`
    用**精确参数类型 + final + 跳过 static/bridge/synthetic + 沿父类查找**解析；某些环境
    （本模组 agent / coremod 变换）final 标记会丢，此时按名字兜底顺序
    `m_142467_ → setRemoved → m_142687_ → remove`；找不到就返回 null 并回退
    `EntityRemover.removeCore`（字段级身份清扫 + 回读验证），**绝不盲猜**。
    注意：`setRemoved` 只是"尽量触发原版副作用"，**它不是正确性保证**（目标模组可以再加一个同款
    mixin 把它封掉）；真正的兜底是第 12 条的字段清扫。
14. **"攻击路径"必须与 `/starsword rootclass` 语义对齐**（2.3.21 起强制）：`trySever0` 的 BFS 命中
    只摘"通向本次目标的一条引用链"——命中持有类静态列表时**必须补一次 `trySeverClass`**
    （整表 + 同包孤儿 + 清落盘），否则就是"剑只清一条链、命令清干净"；
    `autoHolderClass` 在容器为空时靠**命名约定 + `AUTO_HOLDER_CACHE`** 兜底，该缓存由
    **任何一次 `trySeverClass`（含手敲 rootclass）** 写入——不要改成只由自动探测写，否则
    手动清过一次后剑攻击会"永远探测不到持有类"。

---

## 5. 已知缺陷 / 待裁决（交接时要一并带过去）

| # | 项 | 说明 |
|---|---|---|
| D2 | 右键 AoE 不排除玩家 | `aoeAttackInRadius` 的过滤条件是 `e != player && e.isAlive()` |
| D3 | 无差别清零阈值 `0<v<=2048` | 按值匹配，会连带清掉其它模组状态；已有总开关但阈值本身未改 |
| D4 | `MAX_HEALTH = 0` 不可逆 | 除非再次写回；目标没被移除就带着 0 上限活着 |
| A33 | P5 对象根移除（调 `controller.remove()`） | **不建议做**：方法名/副作用不可控；通用做法是 P4 写权威字段，让它走自己的死亡流程 |
| A35 | 静态根"唯一候选豁免" | 现在要求持有者**直接引用**目标实体；无回指的控制器会被丢弃。可加"只剩 1 个候选时跳过关系过滤"（默认关） |
| — | 极性判错面 | 字段先存局部再比较 / 阈值来自静态字段 / SRG 混淆名 / 读的是磁盘字节（被 Coremod 改写时可能过期） |
| — | 发现器性能 | 静态根依赖 agent attach；类枚举 1.5s TTL 缓存；差分只在 `diff` 开关 + 攻击时做 |
| — | **`clearHardRemove` 是死开关** | `AttackOptions` 仍有 getter/setter，但 `StarSwordAttack.area` 只读 `clearRemove` + `removeDepth`；面板也已无该项。要么删掉，要么恢复语义并接回，别留着误导 |
| — | 清场注释与代码有残留不一致 | `StarSwordAttack.area` 第 124–127 行注释还提到"三项相斥（remove_mode / clear_remove / clear_hard_remove）"，实际只剩两项 + 深度 |
| S1 | **断根扫描开销** | 同步跑在服务端线程；真实整合包里静态字段/节点上限经常触顶，单次扫描数百 ms~1s（受 `star_sword.sever.scanBudgetMs` 约束）。默认关闭；开启后每次命中都有可感知卡顿 |
| S2 | 断根只覆盖"静态根" | 根不在静态字段里的形态（`ThreadLocal`、仅 lambda 捕获、原生内存、`WeakReference`）扫不到；需要 tick 期采样定位器才能更通用 |
| S3 | 断根 v1 的容器限制 | HashMap 内部 Node 链不摘（只在小 Map / 整表相关时换静态字段，`size>32` 且混合条目跳过）；fastutil 不做内部哈希手术；混合内容的自定义 Collection 只报告 |
| S4 | 断根开关**尚未接持久化** | `SeverOptions` 目前只有运行期镜像（按玩家 `ConcurrentHashMap` + `-D` 默认值）；面板/编辑器接进来时若要"重启保留"，需要按 `AttackOptions` 那套把它接进 `MechanicPlayerState`（另一条线负责） |
| S5 | 断根依赖 agent | 没有 `Instrumentation`（agent 未安装/未接通）时 `LoadedClassProvider.loadedClasses()` 返回空，`SeverEngine` 会限频打日志并跳过；这是降级，不是错误 |
| S6 | **"假移除"风险（2.3.25 已重构）** | 只摘 L1 `EntityLookup`/L2 `EntityTickList` 是假移除；L3 `EntitySection` 的 `allInstances` **和 `byClass` 的 List** 都必须清。2.3.25 起 `EntityRemover` 统一走字段级身份清扫（不调任何 remove 方法）+ 回读验证；目标模组即使把 remove 家族全封（omni 的 `despawn_immunity` 九件套只对 `BossEntity` 生效），也仍能靠 `IdentitySweeper` + `removalReason/levelCallback` 直写完成并验证。外部 harness-agent sever 仍是 L1/L2（研究用），不要拿它的"@e 看不见"当已移除。**2.3.30 起 `clearFromLists` 默认跳过受保护玩家，红队才深扫（`-Dstar_sword.attack.playerDeepRemove=true`）** |
| S8 | 断根是同步重手段 | 真实整合包一次扫描可达 ~1s（`scanBudgetMs` 限 1000ms），即使在半径 128 的清场里每 tick 只允许 1 次扫描也挡不住持续攻击 → 单机/服务端都会卡。开关默认关；**不要**在 AoE 清场里开断根做压力测试，用 `/starsword root` 单次命令 |
| S9 | **目标 Boss "无限复制"（当前最大未解问题；源头已静态定位）** | 16:54 实测：`Metapotent Flashfur` 在 67s 内出现 **2393 个不同 UUID**（峰值 ~59/s），而断根 ~1/s；每次清完 2–5ms 内就出现新个体，且 `metapotentFlashfurList` 早已 `size=0` → 表现为"杀一个、旁边还有上千个"，用户误以为断根没生效。客户端无卡顿、服务端每次删除都成功。**2026-12-06 离线字节码定位（`omnimobs-0.3.5.jar` 全 181 类 javap，见 `_research/04-证据/logs/2026-12-06-S9-复制风暴-字节码定位.md`）**：Boss 本体没有复制路径（只在刷怪蛋/`makeNewFlashfur` 读盘时创建）；"复制"的真正来源是 **`MetapotentFlashfur.tick()` 每 tick 检查 `metapotentFlashfurProxy` 为 null 或 `!isAlive()`，条件成立就 `new MetapotentFlashfurEntity` + `EntityUtil.forceAddEntity`**——删掉一只代理，下一 tick 本体就补一只**新 UUID** 的代理，这就是"删不完"；`forceAddEntity` 走 `addNewEntityWithoutEvent`，绕过 `EntityJoinLevelEvent`。另有两个放大/混淆项：客户端渲染 `renderMetapotentFlashfurs` 每帧 per-本体 `new` 一只不入世界的克隆（UUID 全新），以及普通 Flashfur 的 `Respawning` 子系统（静态 `RESPAWNING_ENTITIES`，每 tick 发现实体不在 `EntityUtil.getAllEntities` 里就 `removalReason=null` + `forceAddEntity`）。→ **下一步不是调断根速度，而是按该文档 §6.2 打 3 个点确认本体为何仍在 tick；断根顺序应改为"先清列表停 tick → 再对代理做一次性 final `setRemoved` → 死亡锁不再每 tick 重放移除"**（注意：代理的 `discard()` 会被它覆写的空 `remove` 吞掉，不会自毁，别等它自己消失）。**另一条独立结论（同文档 §7）**：`/starsword rootclass` 与剑攻击**不是同一套入口**——命令走 `trySeverClass`（清持有类全部静态容器 + 同包孤儿实体 + 清落盘，无存活/冷却/配额门）；剑走 `trySever`，先 BFS，命中时只摘"通向本次目标的一条引用链"就早退（不清落盘、不清同包其它 boss），只有 `hits=0`/手术 `acted=0` 才回退到 `trySeverClass`，而回退依赖 `autoHolderClass`（要求静态容器当前非空或内存缓存；**手动 rootclass 不写缓存、服务端 stop 会清缓存**）→ 这就是"命令能清、剑清不掉"的直接原因。2.3.21 修复了"剑不走到 rootclass"；**2.3.23 修复了"走到了也清不掉"**（换字段后旧容器就地清空 + 断根后 60 tick 清理窗口），待实机复测。**2026-12-07 之后：2.3.25 实机复现 `already tracked` → 2.3.26/2.3.27 通用修复（仅离线）→ 2.3.28/2.3.30 见 §1.6 / §10；S9 仍未解** |
| S7 | Flashfur：清列表成功但代理实体残留（已按逆向 + 多轮实测补齐） | 23:28 证明 agent 正常；当时失败是 `rootclass` 类名 token 歧义（已修）。23:40 实测"渲染消失但碰撞箱/血条/粒子还在、重进是静止透明实体"。**方法映射（已用 namedToIntermediate.tsrg + merged jar 核实）**：`remove(RemovalReason)`=`m_142687_`（可覆写；代理把它掏空成空方法）；`setRemoved(RemovalReason)`=`m_142467_`（**final**，真正写 removalReason + levelCallback.onRemove + section 删除链，代理未覆写）。所以"直调 final `setRemoved`（m_142467_）"才是对的；客户端日志里出现 `final=false` 是本模组 agent/coremod 变换丢 final 标记，按名字兜底仍能拿到同一方法。**已修**：① 移除路径不再用 `isRemoved()` 当闸门；② `cleanupBossEventsAround` 清 `ServerBossEvent`；③ `autoHolderFallback` 同包自动探测持有类（Flashfur → `MetapotentFlashfurLevel`），并加**探测缓存**（第二只起列表已空也能复用）；④ `acted==0` → 兜底持有类失败后**直接移除目标**；⑤ 无命中且血量 Infinity/超大 → 直接移除；⑥ 冷却跳过/总闸关闭都打日志；⑦ 可选 `containerMode=blackhole`（仅接口类型字段，默认关；Flashfur 的 `ProtectedArrayList` 是具体类，不适用）。完整链：rootclass 快照元素 → 清容器 → 元素引用/同包孤儿移除 → 直调 final `setRemoved`（best-effort，只为触发原版副作用）+ `EntityRemover` 字段级身份清扫 L1/L2/L3/L4 + 回读验证 → 清 BOSS 血条 → `clearDirectory(server,"omnimob")` 清落盘。**16:54 实测**：28/28 目标移除，69ms–1.08s（中位 113ms），无 21s 案例；剩余"体感没生效"是目标 Boss 复制风暴（见 S9） |

---

## 6. 观测点（实机排查先看这些）

| 层 | 日志关键字 |
|---|---|
| 左键路由 | `StarSwordAttack.ray 左键命中降彩雷` |
| 攻击内核 | `executeFullAttack 开始 / 完成`、`target.hurt(star_sword_absolute` |
| 写血量 | `AttackHealthWriter 直写当前血量 … 层=AUTO result=true 影子字段=N` |
| 三层命中 | `setHealthDirectly[层1/字段路径] 成功直写并校验生效` / `[层2/同步数据键]` / `[层3/setHealth兜底]` |
| 候选试写 | `setHealthDirectly[层1/字段路径] 候选字段写入无效，试下一个` |
| 反射清零 | `ZeroingChain 反射清零 来源=… 同步数据=… 状态字段=…` |
| 死亡锁 | `enforceLockedTarget[…按档位重放] 档位=伤害=… 反射清零=… 移除=…` |
| 移除 | `EntityRemover 移除完成 档位=…`、`finishHooks`；2.3.25 新增：`EntityRemover.sweep[层=EntityLookup/EntitySection/EntityTickList/PESM.knownUuids/PESM.loadingInbox]`、2.3.27 新增 `EntityRemover.sweep[层=ChunkMap] tracking 身份清扫` / `[层=同mod静态容器] 身份清扫`、2.3.30 新增 `EntityRemover.sweep[层=navigatingMobs] 已移出导航集合`、`EntityRemover[层=移除验证] 五层存储已确认清空`（或 `仍有残留`，括注 `ChunkMap`/`同mod静态容器`/`navigatingMobs`）[^layers]、`EntityRemover[层=通知客户端] 已发送 ClientboundRemoveEntitiesPacket` / `已直写 Netty channel 发送移除包（绕过 send）`（直写 channel）、`EntityRemover[层=tracking收尾] ServerChunkCache.removeEntity`（失败可忽略）、`EntityRemover[层=死亡收尾] 已补死亡 facade（停速/清药水/死亡姿态/停AI/移出导航集合）`（死亡收尾 facade）、`EntityRemover[层=延迟复扫] 补刀成功` / `仍有残留` / `移除判定 FAILED`（延迟复扫） |
| 读侧 | `AttackReadSide`、`ModifyHpDamageChannel 累加` |
| 发现器 | `DiscoveryReport 结论`、`StaticRootWalker.summary`、`DiscoveryWriter 静态根扫描范围 包=[…]` |
| agent | `logs/starsword-agent.log` 的 `runtime class enumeration bridge installed` |
| 断根 | `RootSever 开始` / `RootSever 扫描` / `RootSever[HIT] FIND …` / `RootSever 完成`（含 `acted`、`removed`）；`自动持有类探测命中（缓存）` / `手术被跳过 … 已直接移除目标` / `未找到根但目标疑似不可杀` / `移除代理实体 … finalRemove=true` / `rootclass 完成 … 清理实体=N`；`RootSever 跳过：断根总闸关闭`（总闸没开）；`已发送 ClientboundRemoveEntitiesPacket`（客户端移除包已发）；只报告模式写 `RootSever 只报告模式`；能力缺失写 `RootSever 不可用`（限频）；2.3.21 新增：`RootSever BFS 后补清持有类`、`自动持有类探测命中（命名约定）`、`持有类探测缓存已登记`、`冷却期快速兜底完成`、`快速兜底：持有类已清`；2.3.23 新增：`severclass REPLACED … oldSizeAfter=0`（旧容器已就地清空）、`开启断根后清理窗口`、`断根后清理窗口：又清了一轮`、`断根后清理窗口结束` |

[^layers]: 日志原文如此（`五层存储`），实际判据含 L5–L8，见 §10.1。

---

## 7. 交接注意事项（重要）

1. **这个工作区有另一个会话在并行改**，高频冲突文件：
   `helper/AttackOptions.java`、`helper/MechanicRegistry.java`、`helper/AttackHealthWriter.java`、`helper/KillHelper.java`、`event/ModForgeEvents.java`、`build.gradle`。
   **约定**：改这些文件前先 `read` 一次再改；新增能力优先放**新文件**（如 `discovery/` 那样），共享文件只加"接线的一行"。
2. **面板/编辑器归另一条线**：`MechanicRegistry` 里的 `global(...)`/`player(...)`/`number(...)` 是"每项一个声明"，`SettingsCatalog`（编辑器侧）要同步加一行；攻击侧只需保证 `AttackOptions` / `DiscoveryOptions` 有 `getter/setter/describe`。
3. **`AttackOptions` 是按玩家 + 全局混合**：`@Nullable UUID` 为 `null` 表示"没有玩家上下文"（离线投掷者、后台维护），此时回落到启动默认值（`-D`）。
4. **不要删开关再"顺手"删实现**：用户的要求是"开关关掉 = 能力不存在"，但代码要保留（可重新打开）。
5. 发现器是**只读分析 + 可选写回**，默认全关；`writeBack` 打开时也先过三重安全阀。
6. **构建侧共享文件**：`build.ps1`、`gradle/offline-pins.gradle`、`gradle/local-maven/` 归"环境/构建"这条线维护；
   本次交接时它被补过两处（见 §8）：修掉 init script 顶层用 `rootDir` 的报错、补齐 NFRT 外部工具的 pin 清单。
   改动这些文件前请先读，避免双方互相覆盖。

---

## 8. 构建与验证

**首选（工程自带脚本）**：

```powershell
.\build.ps1 build            # 自动选 JDK 17，内部带 -I gradle\offline-pins.gradle
.\build.ps1 clean build
```

**直接调 gradlew**：

```powershell
$env:JAVA_HOME = 'C:\path\to\jdk-17'
.\gradlew.bat build --no-daemon --console=plain -I gradle\offline-pins.gradle
```

> 为什么必须带 `-I gradle\offline-pins.gradle`：本机网络下 `maven.neoforged.net` 不可达，
> 而 ModDevGradle 把它注册成**第一个**仓库，一次连接超时就会让整条依赖解析失败。
> 该脚本做的事：
> ① 把 `net.jodah:typetools`、`log4j-api/core`、`cpw.mods:modlauncher` 这些**动态版本**固定成
>    具体版本（否则需要联网拉 `maven-metadata.xml`）；
> ② 把 `gradle/local-maven` 顶到仓库列表最前，并从可达镜像（forge maven / central / sponge）
>    把缺的构件下载进去——包括 NFRT 外部工具 `DiffPatch` / `jst-cli-bundle` / `mergetool` /
>    `Quack` / `fastutil` / `commons-lang3` / `commons-compress` / `xz` / `asm*` / `srgutils`。
>    这些是 `:createMinecraftArtifacts` 的输入，缺一个就是
>    `No cached version available for offline mode`。

**两个已知坑**：

1. **`--offline` 在"新增仓库"后不可用**：Gradle 的元数据缓存按仓库关联，新仓库里的构件在
   `--offline` 下不会被发现（表现为明明文件就在 `gradle/local-maven` 里却报 no cached version）。
   需要时去掉 `--offline`。
2. **`net.neoforged:neoform-runtime` 只在 neoforged 上、forge 镜像没有**。如果
   `:createMinecraftArtifacts` 一定要重跑而又拿不到它，可以用已经生成的工件跳过该任务：

   ```powershell
   .\gradlew.bat build -x createMinecraftArtifacts -I gradle\offline-pins.gradle
   ```

   前提是 `build/moddev/artifacts/` 里已有 `forge-1.20.1-47.4.10*.jar` 与 `namedToIntermediate.tsrg`
   （正常构建过一次就有）。这是**绕过**，不是修复；真正的修复要么能连 neoforged，要么把
   neoform-runtime 也补进 `gradle/local-maven`。

实机跑法：

```powershell
# 只观测发现器（不写任何血量）
.\gradlew.bat runClient -PssDiscovery=true -PssDiscoveryStatic=true
# 打开写回（按极性写）
.\gradlew.bat runClient -PssDiscovery=true -PssDiscoveryStatic=true -PssDiscoveryWriteBack=true
# 关掉所有日志噪音（发布口径）
.\gradlew.bat runClient -PssLog=false
```

---

## 9. 历史待办（截至 2.3.18，多数未动）

1. **D4**（`MAX_HEALTH=0` 不可逆）——风险最实，且不需要新能力。
2. **D2**（AoE 不排除玩家）——一行过滤条件。
3. **D3**（无差别清零阈值）——把 `0<v<=2048` 换成"只清判定为影子/可写通道的字段"。
4. **A35**（唯一候选豁免）——若有"无回指的控制器"用例。
5. 若要继续做"本体不在实体上"的**移除**，走 **P4 写权威字段驱动它自己的死亡流程**（不要做 A33 的方法调用式）。

### 9.1 当前下一轮：真机红队矩阵 + E5/E6 验收

1. **真机红队矩阵**（当前 2.6.3 的 dist 产物已就绪；攻击侧仍按 2.3.30 基线）：`-Dstar_sword.attack.playerDeepRemove=true`
   + 对手直写 `removalReason/levelCallback` / 清 Java 侧集合 / 直写 channel，逐项对齐
   `docs/defense-worklog.md` §14 未验证项 8–10。
2. **E6-A/B 验收**：`fieldwatch.restore`、`fieldwatch.backup`、`ticktrigger.watch` 必须出现；
   `tickmethod` 命中真实 `ServerLevel.tick` 且与 Forge tick 只跑一遍。
3. **E5 验收**：对手发移除包 / 客户端本地实体被替换时，`LocalPlayerPresence` 挂回且画面/碰撞/输入恢复。
4. 以上通过后，再回 §9 的 D2/D3/D4/A35（历史项，优先级低于红队矩阵）。

---

## 10. L5 第 4 档强化（2026-12-10，对齐 more-avaritia 拆解结论）

> 依据：`_research/07-其他模组拆解分析/more-avaritia/03-攻击复用.md` §2 结论——
> **"我们 L5 第 4 档应吸收三家之长：kkkkkillgan 的容器重建 + MoreAvaritia 的掉落/收尾/自定义包 +
> 自己的判据（L7）；同时注意三者都覆盖不到的本体外置/代理重建型目标。"**
> 落地文件：`helper/EntityRemover.java`（深度移除唯一实现）、`helper/RemovalRecheckPolicy.java`（新）、
> `helper/LootHelper.java`（沿用）。测试：`tools/L5RemovalUpgradeTest.java`（17 项）。

### 10.1 对照结论逐项补齐

| 结论要点 | 原实现 | 本轮补齐 |
| --- | --- | --- |
| **掉落/收尾**（MoreAvaritia：重建掉落表 + 经验 + ForgeHooks） | `LootHelper.dropDeathLoot` 反射调原版 `dropAllDeathLoot`（含 loot table / 自定义掉落 / ForgeHooks），但**经验不掉**：伤害源自建、没有玩家攻击者 → `lastHurtByPlayerTime=0` | 移除前直写 `LivingEntity.lastHurtByPlayerTime=60`，让原版 `dropAllDeathLoot` 走 XP 分支；字段解析失败时按 Forge `getExperienceReward()` 口径 `ExperienceOrb.award` 手动兜底（只补一次） |
| **死亡收尾 facade** | 只做 `stopRiding` / 放下乘客 / `invalidateCaps` | 新增 `finishDeathFacade`：停速、`removeAllEffects`、`Pose.DYING`、`canUpdate(false)`、`onRemovedFromWorld()`、直写 `dead=true`、`Mob.setNoAi(true)`；另发死亡动画 `ClientboundEntityEventPacket(id,3)` + `GameEvent.ENTITY_DIE`（观感/sculk 一致） |
| **容器/索引**（kkkkkillgan 重建 map） | L1 lookup / L2 ticklist / L3 section / L4 knownUuids+loadingInbox / L6 ChunkMap / L7 同模组静态容器 | 新增 **L8 `ServerLevel.navigatingMobs`**（正在寻路的 Mob 集合，kkkkkillgan/MoreAvaritia 都清）；索引**不做整体重建**（身份清扫与重建等价，重建字段类型/构造器版本敏感，风险大于收益）——改为"延迟复扫"兜底 |
| **自定义包/客户端**（kkkkkillgan 绕 `Connection.send` 直写 channel） | 只走 `broadcastAndSend` / 逐玩家 `connection.send` | 新增**第二通道**：`player.connection.connection.channel().writeAndFlush(removePacket)` 直写 Netty channel；并调原版 `ServerChunkCache.removeEntity(entity)` 清 tracking（MoreAvaritia 同款收尾） |
| **判据（L7）** | removalReason / lookup / section / knownUuids / loadingInbox / ticklist / chunkMap / 静态容器 | 追加：`levelCallback != EntityInLevelCallback.NULL`、`level.getEntity(id) != null`、`navigatingMobs` 残留 |
| **本体外置/代理重建型** | 单次同步清扫 + 一轮内联重扫；失败只记"仍有残留" | 新增 `RemovalRecheckPolicy` + 延迟复扫队列：移除后按 **2/10/40 tick** 退避再扫+再验证（弱引用持有，服务端 tick 处理）；干净即停，用完仍脏显式记 **`移除判定 FAILED`**（不掩盖）。覆盖"扫完又被加回/代理重建"的窗口；**真正的本体外置型仍需断根/持续清理窗口**（文档已注明，不冒充解决） |

### 10.2 开关（系统属性，缺省开；`playerDeepRemove` 除外）

| 开关 | 缺省 | 作用 |
| --- | --- | --- |
| `star_sword.attack.removeRecheck` | true | 延迟复扫（2/10/40 tick） |
| `star_sword.attack.removeDeathFacade` | true | 死亡收尾 facade + 死亡动画/GameEvent |
| `star_sword.attack.removeClientDirect` | true | 直写 Netty channel 发移除包 |
| `star_sword.attack.removeSccRemove` | true | 原版 `ServerChunkCache.removeEntity` 清 tracking |
| `star_sword.attack.removeXp` | true | 经验掉落（lastHurtByPlayerTime + 兜底 award） |
| `star_sword.attack.playerDeepRemove` | false | 红队回归：对受保护玩家深扫（默认跳过） |

### 10.3 约束与已知边界

1. 只在 `RemoveDepth.LIST`（唯一强制移除实现）生效；`VANILLA` 档不改变原版行为。
2. 延迟复扫的日志会明确区分：`延迟复扫 补刀成功` / `仍有残留` / `移除判定 FAILED`；
   FAILED 表示"复扫窗口内目标被持续重建"，处置手段是断根（清静态根/落盘）或持续清理窗口，不是再加扫。
3. 直写 Netty channel 是**绕过 `Connection.send` 的兜底**（防对手把 send 改了）；对同一实体重复 remove 包
   在客户端幂等。若目标客户端有自己的实体重建逻辑，仍需客户端侧兜底（本模组自己的客户端由 E5 处理）。
4. `navigatingMobs` 只对 `Mob` 有意义；字段解析失败时静默跳过（不阻塞移除）。
5. 版本锁：字段名（`f_143246_`/`f_20889_`/`f_20890_` 等）按 1.20.1 SRG；换版本先跑 PatchTool/映射核对。

### 10.4 验证

- 全量 mod `javac`：0 错误。
- 纯逻辑自测：`tools/L5RemovalUpgradeTest.java` **17/17 通过**（退避表/判定/边界/摘要）。
- 运行期验收（真机）：清场打一个会被"每 tick 重建"的目标 → 期望日志
  `延迟复扫 补刀成功` 或 `移除判定 FAILED`（二者都必须可见，不能静默）；掉落含经验；
  客户端不残留幽灵（`ClientboundRemoveEntitiesPacket` 两条通道）。
