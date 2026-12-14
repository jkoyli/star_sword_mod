# 防御侧改动记录（star_sword_mod，2.1.0 → 2.4.1；2.6.3 核对）

> 适用版本：2.1.0–2.4.1（2.6.3 核对） · 最后核对：2026-12-14
> 版本分段：**§1–§16 = 2.2.20 会话；§10.5 = 2.3.28；§17–§19 = 2.3.30；§20 = 2.4.1 E 段**。
> 本文件记录防御侧跨 3 个会话的累计改动，供接手攻击侧的会话阅读。
> 每条都写清：**问题 → 改法 → 涉及文件 → 开关 → 验证 → 边界**。
> 声明：**§1–§16 未进游戏；native 自测也只是 `-agentpath` 直启夹具（非游戏内）**。
> 下文所有"验证"都是编译 + 离线断言 + 代码/字节码阅读；
> 运行期行为仍需实机确认，未验证项集中列在 §14。

---

## 0. 版本归属（先分清哪些是谁做的）

### 0.1 2.1.0–2.2.20

| 版本 | 内容 | 归属 |
|---|---|---|
| 2.1.0 | 阶段 4（注入自检 `mixinmon/`）+ 阶段 2（权威血量状态 `hijack/authority/`） | 2.2.20 会话 |
| 2.2.0 | 阶段 3（死亡语义解耦：`HealthJudgement` + agent `Position.BODY`） | 2.2.20 会话 |
| 2.2.1 ~ 2.2.14 | `ForeignChannelGuard`、`VanillaStateLock`、`AttributeGuard`、`SanitizedFloatItemProxy`、`EntityIntegrityProbe`、`RejectStats`、`MethodLayerState`、`SelfTest`、`LocalPlayerMixin`、`Rules` 等 | **其它迭代**，2.2.20 会话未改动，仅在其上接线 |
| 2.2.15 | P0-1 `defaultRequire`、P0-3 生命周期安装、P1-1 restore/forget | 2.2.20 会话 |
| 2.2.16 | P1-2 写入语义开关（`HealthWritePolicy`） | 2.2.20 会话 |
| 2.2.17 | P1.5 负血/NaN 读取回退（`HealthReadPolicy`） | 2.2.20 会话 |
| 2.2.18 | P2 逐钩子存活（`HookLiveness`） | 2.2.20 会话 |
| 2.2.19 | P3 通道趋势（`ChannelTrend`） | 2.2.20 会话 |
| 2.2.20 | P1-1 尾巴：数据项换装加原版写锁（`f_135346_`） | 2.2.20 会话 |

### 0.2 2.3.x

| 版本 | 主题 | 章节 |
|---|---|---|
| 2.3.21–2.3.27 | 攻击侧剑攻击对齐 rootclass / 换字段后清旧容器 / 字段级身份清扫 / "Entity is already tracked!" 修复（防御侧未改） | —（见 `attack-handover.md`） |
| 2.3.28 | 出站 channel 层 + 重挂载看门狗 + `StaticContainerIsolator` 容器身份隔离 | §10.5 |
| 2.3.30 | 防移除 E0–E3 + E6-A/B + E5 + L5 第 4 档 | §17 / §18 / §19 |

> **版本口径提醒**：`docs/client-evidence-checklist.md` 里写的是"目标版本 2.9.6"，与本文件的版本号
> **不一致**。以 `gradle.properties` 的 `mod_version` 为准（截至 2026-12-10 为 2.3.30）；那份清单来自另一条线，
> 阅读时注意它提到的"2.9.6 已加载"在当前构建里不会出现。

---

## 1. 阶段 4：注入自检（`mixinmon/` 包，4 类）

### 问题
Mixin 配置改成 `required:false` 之后，`@At` 未命中的注入**只记一条 WARN**甚至完全静默：
目标类里 `handler` 方法名照样存在（MAIN pass 就合并了），所以"按名字探测"看不见注入点失败。
排查时无法判断"我们的防线到底在不在"。

### 改法
| 类 | 职责 |
|---|---|
| `MixinFailureRegistry` | 失败记录表：按字段去重、只记本模组、上限 256 条、`Never throws` |
| `StarSwordMixinErrorHandler` | 全局错误处理器，抄送 `onPrepareError`/`onApplyError`；**始终返回 `null`**，绝不把 WARN 抬成崩溃 |
| `StarSwordMixinConfigPlugin` | 在 mixin 配置被选中时（早于任何注入）注册错误处理器，并写系统属性 `star_sword.mixin.plugin=ok` |
| `MixinProbe` | `FMLLoadCompleteEvent` 时逐条检查 27 个 `starSword$*` handler 是否真在目标类里，缺失逐条列出 |

接线：`star_sword_mod_1785589476.mixins.json` 增加 `plugin`；`ModBusEvents.onLoadComplete` 里**先跑 `MixinProbe::run` 再装 agent**（这样量到的是 Mixin 单独的结果）；`AgentStatus.describe()` 追加失败明细（最多 8 条）。

### 硬约束
这四个类里前三个会在 MC 类加载**之前**被 Mixin 装载，**只允许引用** `java.*` / `sponge` / `asm` / `log4j`。
引一个 `net.minecraft.*` 或 `ModLog` 就是 `NoClassDefFoundError`（`ModLog` 会拉进 `Entity` 与 `FMLEnvironment`）。
`MixinProbe` 是唯一可以碰 MC 的（它跑在加载完成之后）。

### 验证
三件套在**只含 log4j + mixin + asm、没有 MC/Forge** 的 classpath 上编译并运行，
断言"去重 / 丢弃外部失败 / 探针记录"三项 → `SIZE=3`、`RESULT=PASS`。

---

## 2. 阶段 2：权威血量状态 + 数据项代理（`hijack/authority/`）

### 问题
此前只在**外围**打补丁（`SynchedEntityData.set` 闸门、`assignValues` 钳制、`Connection.send` 改写），
三条路各自漏一条，且注入点会被外部实现整体覆盖。

### 改法
| 类 | 职责 |
|---|---|
| `OffHeapFloatStore` | 权威值放**堆外**（`ByteBuffer.allocateDirect` + XOR 掩码），防"扫堆找跟着变的 float"；槽满/不可用退堆内兜底。**与母本差异**：星-穹用 `sun.misc.Unsafe` + `core.unsafe`，本实现用 ByteBuffer 等价替代（已写在类注释里） |
| `AuthorityHealthStore` | 门面 + `asMap()` 适配，使 `PlayerDefense.REAL_HEALTH` 的 37 处调用**零改写**即换掉存储 |
| `HealthAuthority` | 读/写裁决单一出口：`read` / `renderRead` / `renderWrite` / `write` |
| `HealthDataItemProxy` | 继承 `SynchedEntityData.DataItem<Float>`，覆写 `setValue/getValue/value/isSetToDefault` |
| `HealthDataItemInstaller` | 把 `itemsById` 里的血量 `DataItem` 换成代理项 / 还原；幂等；诊断计数 |

**关键设计：存储只有一份**。值存在代理**继承来的** `value` 字段里，被替换的原始项只用于还原。
这样 `RawState.rawFloatOf` / `writeRawFloat` 这类"反射直读直写字段"的代码读写的也是同一份数据，不会漂移。

**`isSetToDefault()` 恒 false**：`ServerEntity` 用 `getNonDefaultValues()` 给新追踪者做全量同步，按
`isSetToDefault()`（比较 `initialValue` 与字段）过滤。代理安装时复制了当时的血量（如 20），满血时会被判为
default、整条血量项被省略 → 新追踪的客户端停在 `LivingEntity` 默认 1.0F，且等值写入又被 `set` 的
`Objects.equals` 短路、永不纠正。

### 验证
`AuthorityStoreProbe`：11 条断言（put/get/containsKey/size/旧值返回/NaN 即移除/remove/clear/entrySet）
全 PASS，`STORE=direct=true slots=4096 used=0 fallback=0`（堆外确实可用）。

---

## 3. 阶段 3：死亡语义解耦（2.2.0）

### 问题
原版链条是 `getHealth() <= 0 → isDeadOrDying() → tickDeath() → deathTime++`。
外部实现替换 `getHealth()` 后，这条链的**输入**就是它的公式；此前只能在 `deathTime` 已被推进之后
每 tick 复位，形成两个写者的拉锯（实测：`deathTime` 恒为 1，模型立正、背包打不开）。

### 改法
- `HealthJudgement`：唯一死亡判定。`isDeathBlocked`（受保护 **或** 有权威血量）为真时一律"没死"；
  否则按权威血量 `<= 0` 判。**绝不调用 `isDeadOrDying()`**（会递归）。
- `LivingEntityMixin.starSword$isDeadOrDying`：改为委托 `HealthJudgement`。
- agent：`GuardTransformer` 新增 `Position.BODY`，用 javassist `setBody` 把 `isDeadOrDying()` **整段替换**成
  `return AgentHooks.isDeadOrDying($0);`。替换失败自动退回 HEAD 注入（`Injection.fallback`）。

### 验证
在**真实 `LivingEntity` 字节码**上跑 `setBody`：`BEFORE bodyLen=15` → `AFTER bytes=126228`、`RESULT=PASS`。

### 边界
只解决"防御态下不再进死亡流程"。**不解决**"外部把 `getHealth()` 换成公式后，其它模组读到负数"——
那由读侧钩子（agent HEAD / Mixin RETURN）与 §6 的读取回退兜。

---

## 4. P0-1：`injectors.defaultRequire`（2.2.15）

### 问题
Mixin 0.8.5 的 `defaultRequire` 默认 **0**。`@At` 未命中时，`InjectionInfo.validateTargets()` 在
`requiredCallbackCount==0` 时**直接 return，无异常无日志**。所以 `required` 设成 true 也没用——
它只决定"已经产生的异常"是 ERROR 还是 WARN，**不负责发现未命中**。

| 组合（`@At` 未命中） | 结果 |
|---|---|
| `required:false` + `defaultRequire:0` | 完全静默（改前状态） |
| `required:true` + `defaultRequire:0` | 同样完全静默 |
| `required:false` + `defaultRequire:1` | 抛异常 → 捕获 → **一条 WARN**，不崩 |
| `required:true` + `defaultRequire:1` | 升级为 `MixinApplyError`，**崩启动** |

### 改法
`star_sword_mod_1785589476.mixins.json` 增加：

```json
"injectors": { "defaultRequire": 1 }
```

### 约束
- **必须与 `required:false` 成对**。谁把 `required` 改回 true，任一 `@At` 漂移会崩启动。
- 只对 default group 且未显式写 `require` 的注入器生效；`@Accessor/@Invoker` 不受影响。
- 允许"目标方法可选"的注入点应单独写 `@Inject(require = 0)` 豁免，**不要**把 `defaultRequire` 改回 0。

---

## 5. P0-3：生命周期里补装数据项代理（2.2.15）

### 问题
改前唯一的安装点在 `PlayerDefense.forceWriteVanillaHealth`，而它只在 `serverTick` 的 `isProtected`
分支里执行。**死亡 → 重生后通常已丢剑 → 保护为 false → 新 `ServerPlayer` 上完全没装代理**；
登录瞬间、跨维度同样如此。这些正是 `SynchedEntityData` 刚重建、外部最容易写进去的窗口。

### 改法
`ModForgeEvents`：
- `onPlayerLoggedIn`：在发剑 / `syncRealHealth` / 广播保护状态**之后**补装；
- `onPlayerClone`：`HealthDataItemInstaller.restore(旧对象)` + 给新对象补装；
- `onPlayerRespawn`：**放在 `isProtected` 早退之前**补装；
- 统一入口 `ensureAuthorityProxy(Player)`，门控 `SwordGuard.isProtected(p) || PlayerDefense.hasRealHealth(p)`。

**为什么门控而不是无条件装**：`onProtectionExpired` 会还原代理（见 §7），
若给所有玩家无条件装，未受保护玩家每 tick 会形成"装—还原"往返。未受保护玩家本就不需要裁决，
一旦进入防御态，`serverTick` 的安装点会接手。

---

## 6. P1-2：写入语义开关（2.2.16）

### 问题
改前 `HealthAuthority.renderWrite` 只拦"减血"，允许任意抬高且**无上限**；
而 `PlayerDefense.filterHealthWrite` 对有权威记录的写入**无条件 `return real`**。
两层口径不一致 → 只在代理层加开关会形同虚设。

### 改法
新增 `helper/HealthWritePolicy`（纯 JDK）：

| 口径 | 行为 | 触发 |
|---|---|---|
| 宽松（**默认**） | 只拦「减血 + 非法值」，**允许**合法抬高（治疗 / 重生回满 / 登录 `setHealth(20)`） | 不设属性 |
| 严格 | 只要存在锁定值就**忽略入参**，一律写锁定值 | `-Dstar_sword.health.lockStrict=true`（开发运行 `-PssLockStrict=true`） |

两层**同口径**委托：`HealthAuthority.renderWrite` 与 `PlayerDefense.filterHealthWrite`。
两种口径都做**上限夹取**（超过 `maxHealth` 收到上限），防止外部写 `1e9`。

### 语义细节（易被误解）
宽松模式下，"治疗"只能把血**抬到锁值之上**，不能停在锁值之下：锁 20 时被写 18 属于"减血"，会被压回 20。
这是刻意的——否则"锁 20 时被写 18"会漏过去。若要让"锁值以下也允许治疗"，需要区分写入来源，属于另一套语义。

### 验证
离线断言 14 条（宽松/严格各 7），覆盖：减血、等值、抬高、NaN、负数、治疗（上限 40）、无锁+上限。

---

## 7. P1.5：负血 / NaN 的读取回退（2.2.17）

### 问题（本轮的起因）
外部把**算式**（而不是值）写进血量，例如 `20 × (1 − 累加值)`，结果是负数。
改前三处都把负数"净化成 0"：`HealthAuthority.read`（→ `HealthJudgement.isDead`）、
数据项代理 `getValue`（→ HUD 与发包）、`AgentHooks` 兜底（→ 原样外泄）。
**而 0 在死亡语义里就是"死"**（`isDeadOrDying()` 就是 `<= 0`），于是"负血"被消毒成"零血"，
客户端照样判死、弹死亡界面、锁住移动——就是此前遇到的"客户端单方面认为玩家死了"。

### 改法
- 新增 `helper/HealthReadPolicy`：合法读数 = 有限且 `>= 0`（**0 合法**，真实死亡不受影响）；
  非法读数（负数 / NaN / 无穷）**不当作血量**，回退到「最近一次合法正值」→ 没有则 `maxHealth` → 最后才 0。
- `HealthAuthority` 增加 `LAST_GOOD`（每 UUID 的最近合法值）+ `forget/forgetAll`；
  `read` / `renderRead` 走该策略，只有合法正值才更新基线（0 不更新，避免"把尸体救活"）。
- 写入侧同步收紧：`HealthWritePolicy.resolve` 增加 `current` 参数——**非法写入保持原值**，不再落成 0。
- 决策点改用带裁决的读数：`PlayerDefense.clientRecoverDeathStateIfNeeded`、`AgentHooks.getHealth` 兜底。
- `HealthDataItemInstaller.forget/forgetAll` 同时清 `LAST_GOOD`。

### 验证
离线断言 14 条（宽松/严格各 14）含关键项：

| 用例 | 期望 |
|---|---|
| 负数 + 最近合法 20 | 20 |
| 负数 + 无最近合法 + 上限 20 | 20 |
| NaN + 最近合法 12 | 12 |
| 负数 + 锁定 20 | 20 |
| **真实死亡 0** | **0（不回退）** |
| 无锁写入负数 / NaN | 保持当前 20（不写成 0） |

### 边界
只治"值已落在血量项里"的情形。**不治**"外部把 `getHealth()` 整体换成算式"——那时负数没经过数据项，
仍取决于 agent BODY 替换、Mixin 的 `getHealth` 钩子、客户端死亡态恢复这三层是否还活着。

---

## 8. P2：逐钩子存活率（2.2.18）

### 为什么不走"字节码哈希巡检"
先说清准确语义（`java.lang.instrument.ClassFileTransformer` 的 javadoc）：重放的链首输入是**上次
`defineClass` 的字节；若该类被 `redefineClasses` 过，则取最后一次重定义的字节**，再叠加不可重变换
transformer 的旧输出。于是两种覆盖要分开看：

- 对手用 `redefineClasses` 安装自己的版本 → **基线被改写**，输入哈希会变，字节指纹**能**抓到；
- 对手用 `retransformClasses` + 自己的 transformer 在链上改写方法体 → 基线不变，输入哈希恒等于
  基线，字节指纹**抓不到**。

早先这里写的"别人的 `redefineClasses` 不会反映进去、所以字节指纹永远等于基线"是错的：那句话只对
第二种覆盖成立。把字节指纹当唯一手段才会出假绿灯（星-穹的 `MethodIntegrityGuard` 正是这个形态：
登记表恒空、`verifyAll()` 恒返回空、每 100 tick 打"无异常"）。

唯一**通用**且不需要 native 的信号是**行为**：注入还在，方法就会被调用、计数就涨；被整体替换，计数立刻停。


### 改法
`helper/HookLiveness`：
- 每钩子一个 `LongAdder` + 最后调用时间；`mark()` 只做查表 + 自增 + 一次普通 long 写；
- `tickWindow()` 折算窗口增量：**先涨过、随后整窗口不涨** → 记静默；
- 只有 `getHealth / isDeadOrDying / isAlive` 参与静默判定（"世界在跑就必然被调用"）；
- 从未涨过**不算**静默（那属于"没装上"，由 `MixinProbe` 与 agent 注入日志负责）。

接线：`AgentHooks` 6 个入口打点（`getHealth` / `isDeadOrDying` / `isAlive` / `hurt` / `isRemoved` / `synchedSet`）；
`ModForgeEvents.onServerTick` 每 100 tick（≈5s）推进窗口，新静默时打一条
`HookLiveness[层=方法层] 受监控钩子进入静默，注入可能已被改写`；`AgentStatus` 增加 `逐钩子存活:` 一行。

### 验证
9 条断言（首窗口无静默、describe 含增量、整窗口无打点→3 个静默、非受监控钩子不误报、
恢复后解除、`reset` 后从未触发不报静默）全 PASS。

### 边界
只发现"注入不再被调用"，发现不了"注入还在但返回值被别的层改写"。判定有 ~5 秒延迟（一个窗口），是刻意的。

---

## 9. P3：外部通道趋势（2.2.19）

### 前置核查
`ForeignChannelGuard`（其它迭代）已经完成了"枚举 `itemsById` 全部 Float 项 + 白名单（血量/吸收量）排除 +
`decide()` 四段门控 + 灰度观测"。P3 只补**趋势/相关性**，**没有改动**它的判定。

### 改法
`helper/ChannelTrend`：
- 按（实体, 通道 id）累计：首值 / 末值 / 峰值 / 增量总和 / 连续递增次数 / 样本数 / 是否越线；
- **首次越过 1.0** 返回 `true`（`20 × (1 − v)` 在 `v > 1` 后为负），调用方立即打日志；
- `accumulators()`：连续递增 ≥3 次；`describe()`：按增量排序前 5 条；
- `pearson(x, y)`：**零方差返回 `NaN` 而不是 0**（锁血时血量是常数，必须得到"算不了"，否则被误读成"无关"）。

接线：`ForeignChannelGuard.neutralize` 记录趋势并在首次越线时打
`外部通道首次越过负值临界点（v>1 ⇒ 换算式变负） id=8 值=1.19｜外部通道趋势：…`；
`AgentStatus` 增加 `外部通道趋势:` 一行；退服 `resetOwner(uuid)`、停服 `reset()`。

### 验证
20 条断言（用实测 id=8 的走势 `0.03→1.19→3.28→8.58`）：首次越线正好发生在 1.19、首末峰值/样本数、
连续递增 3 次、增量总和、列入累加器、回落打断、另一通道不越线、Pearson ±1 与 NaN 语义、`resetOwner` 全 PASS。

---

## 10. P1-1 尾巴：数据项换装的**原版写锁**（2.2.20）

### 问题
`SynchedEntityData.itemsById` 不是并发容器，原版用**它自己的** `ReadWriteLock lock`（SRG `f_135346_`）
保护全部读写（`set` / `assignValues` / `get` / `getNonDefaultValues` / `packDirty`）。
我们直接 `items.put(...)` 换代理项，没有拿这把锁，可能造成：

1. **换装被写回孤儿项**：原版 `set` 在写锁下"先取项、再写值"，我们在两者之间换表项 →
   值写进即将丢弃的旧项，这次写入彻底丢失且不报错；
2. **遍历中改表**：`assignValues` 在写锁下遍历 `itemsById`，并发 `put` 可能让它看到结构性改动
   （`ConcurrentModificationException` 会被包处理层吞掉，那一包实体数据丢失）；
3. **可见性**：`Int2ObjectOpenHashMap` 非并发，无锁 `put` 不保证读者能看到新项 → 代理"像没装上"。

客户端确实有真并发：`onClientTick`（渲染线程）安装，同一条实体数据正被 netty 线程 `assignValues` 写。

### 改法
`HealthDataItemInstaller`：
- 反射 `SynchedEntityData.lock`（`f_135346_` / `lock`），`underItemsLock(...)` 在**写锁内**执行安装/还原；
- 锁内**重新** `items.get(id)`（消除 TOCTOU）；
- 拿不到锁字段时退化为直接执行（等价改动前行为），`lockAvailable()` 在状态里显示"缺失（退回无锁）"。

**必须是同一把锁**：`synchronized` 不行——那是另一把锁，与原版互不排除。

### 验证
`javap` 核对两个 jar（`forge-1.20.1-47.4.10.jar` 与 `-merged.jar`）均有
`private final Int2ObjectMap<...DataItem<?>> itemsById` 与 `private final ReadWriteLock lock`；
SRG 名 `f_135346_` 取自 `namedToIntermediate.tsrg`。
**并发收益无法离线证明**——需要实机。

---

## 10.5 应对"反射深度抹除"：出站 channel 层 + 重挂载看门狗（2026-12-08，P0–P3）

> 威胁模型与逐层判定见
> [`_research/07-其他模组拆解分析/kkkkkillgan/02-防御结论.md`](../_research/07-其他模组拆解分析/kkkkkillgan/02-防御结论.md)
> （kkkkkillgan：不写血量、不调 `hurt/die/remove`，直接重建实体容器 + 直写 `removalReason=DISCARDED`
> + 绕过 `Connection.send` 直写 channel）。该文档判定现有血量/死亡/移除门禁**全部无效**，并给出两个
> 唯一抓手：**出站包底层 hook** 与 **容器状态巡检**。本节就是这两条。

### 问题
1. 现有出站过滤 [`OutgoingFilter`](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/OutgoingFilter.java)
   只覆盖 `Connection.send`（agent 在方法层包装）；对手 `Channel.writeAndFlush(packet)` 直写，
   我们的过滤完全看不见（`ClientboundRemoveEntitiesPacket` / `ClientboundPlayerCombatKillPacket` 都能绕过）。
2. `PlayerDefense` 的每 tick 防御挂在**玩家 tick** 上。对手把实体从 `EntityTickList` 摘掉后，
   **玩家 tick 不再发生**，这层防御随之停摆；即使我们还原了 `removalReason`，实体也回不到
   `EntityLookup` / `EntitySection` / `ChunkMap` —— 服务端"世界"不再认它。

### 改法
| 层 | 类 | 做什么 |
|---|---|---|
| **P0** 出站 channel | `helper/OutgoingChannelGuard` | 登录时在玩家 `Connection` 的 Netty pipeline 尾部挂 `ChannelOutboundHandlerAdapter`。所有出站包（含直写 channel 的）都经过这里：剔除移除包里的"受保护且存活"id、丢击杀包、递归过滤 `ClientboundBundlePacket`；`ForgetLevelChunk` **只观测不拦**（合法换维度/视距也会发）。 |
| **P0** 决策核心 | `helper/ProtectedEntityShield` | 纯 JDK、线程安全、可离线自测：不可变快照 + `filterRemoveIds` / `shouldBlock`。事件循环线程只做集合查找（**不读 world/entity**）。 |
| **P1/P2** 容器巡检 | `hijack/ProtectedEntityWatchdog` | 服务器 tick 上跑（早于玩家 tick）：① 直读 `removalReason`，受保护玩家被写非 `null` 且非合法移除 → 还原；② 身份比较 `EntityLookup.get(uuid) == player`、`players().contains`、`EntityTickList.contains`；③ 缺失则清 `knownUuids` / 当前区块 section 残留 → 走原版入口挂回 → 补玩家列表 → 刷新区块票据。 |
| **P2'** 调度恢复 | 同上 | "仍在查询表但不在 tick 表"（被跳过，路径 B）：`EntityTickList.add(player)` 幂等放回调度。 |

**挂回入口为什么不用 `@Invoker`**：`PersistentEntitySectionManager.addNewEntityWithoutEvent` 是 Forge
新增方法、不在 `namedToIntermediate.tsrg` 里，`@Invoker` 生成不了 refmap 映射；解析失败会让**整个 PESM
accessor mixin 掉线**，连带弄坏攻击侧的 L1/L3。改为运行时按方法名反射解析
（`addNewEntityWithoutEvent` → `m_157533_` → `addNewEntity` 兜底），失败只降级这一个恢复动作。

**为什么"快照 + 谓词"而不是在 channel 里查世界**：Netty 事件循环线程上读 `level` / `entity` 不是线程安全的；
快照由服务端线程每 tick 原子替换，channel 里只做 `containsKey`。

### 开关
| 属性 | 默认 | 作用 |
|---|---|---|
| `-Dstar_sword.defense.channelGuard` | `true` | 出站 channel 层拦截（`false` 退回"只覆盖 `Connection.send`"） |
| `-Dstar_sword.defense.reAttach` | `true` | 容器巡检 + 重挂载看门狗 |

### 验证
- `tools/ProtectedEntityShieldTest`（纯 JDK）：空快照不拦、受保护 id 剔除、全剔除→丢包、无变化不重建、
  合法移除放行、快照整体替换旧 id 立即失效、击杀包判定、普通实体不误伤 → `SHIELD SELFTEST OK`。
- `compileJava` 通过；`@Invoker` 已回退（refmap 里不再有该条目），accessor mixin 保持原样。
- **运行期行为未实机验证**（见 §14）。

### 边界 / 已知缺口
- P0 只能保证**客户端看不到"移除包"**；若对手先一步把 `ServerLevel.players` / 区块票据摘掉，
  仍要靠 P1 的结构恢复，两者必须同时生效。
- `ForgetLevelChunk` 出站只观测；对手用它强删客户端区块时目前不抵消（拦了会破坏合法换维度）。
- 重挂载涉及原版入口调用，只在"检测到结构缺失 + 受保护玩家 + 未合法移除 + 连接仍在"时触发，
  有 5 tick 限频与逐字段 try-catch；**首次实机必须盯下面这条日志**：
  `ProtectedEntityWatchdog[层=重挂载] … 挂回=true`（false 意味着 `knownUuids` 没清干净或入口没解析到）。

---

## 11. 开关总表

| 属性 | 默认 | 作用 |
|---|---|---|
| `-Dstar_sword.log`（`-PssLog`） | 开发 true / 发布 false | 日志总开关（发布版默认全静默） |
| `-Dstar_sword.health.lockStrict`（`-PssLockStrict`） | **false** | 写入语义：false=允许合法抬高/治疗；true=锁定值压过一切 |
| `-Dstar_sword.foreignChannelGuard`（`-PssForeignGuard`） | `observe` | 外部浮点通道：`observe` 只观测 / `clear` 真中和 / `off` 关闭 |
| `-Dstar_sword.stats`（`-PssStats`） | 开发 true | 对账采样 |
| `-Dstar_sword.poc.agent`（`-PssAgent`） | `1`（发布版也开） | 自附加 agent |
| `-Dstar_sword.defense.channelGuard` | **true** | §10.5 出站 channel 层拦截（`false` 关） |
| `-Dstar_sword.defense.reAttach` | **true** | §10.5 容器巡检 + 重挂载看门狗（`false` 关） |
| `-Dstar_sword.defense.existence` | **true** | §17 E0 存在性权威表 |
| `-Dstar_sword.defense.triage` | **true** | §17 E1–E3 统一分型/恢复/验证链（`false` = 回退旧看门狗逻辑） |
| `-Dstar_sword.defense.fieldGuard` | **true** | §18 native 字段写闸门的 Java 侧登记（`false` 关） |
| `-Dstar_sword.defense.nativeTickTrigger` | **true** | §19 E6-B native `MethodEntry` 触发防移除巡检（`false` 关；native 侧还要配 `tickmethod=`） |
| `-Dstar_sword.attack.playerDeepRemove` | **false** | §17 红队回归：允许对受保护玩家做深扫（默认跳过） |

> native options（`fieldwatch/fieldguard/fieldreport/fieldbackup*/tickmethod*` 等）见 §18 / §19。

---

## 12. 观测点（接手方先看这些）

| 位置 | 文本（片段） | 含义 |
|---|---|---|
| 启动横幅 | `星辉剑 <version> 已加载` | 版本确认 |
| 启动横幅 | `血量数据键 id=N` | 原版血量通道 id（会因其它模组定义同步项而推移） |
| 启动横幅 | `权威血量存储 direct=true slots=4096 …` | 堆外存储是否可用 |
| 启动横幅 | `写入语义 strict=false（允许合法抬高/治疗）` | §6 当前口径 |
| 启动横幅 | `Mixin 注入自检通过：handler N 个全部在目标类里（…）` | §1 自检；有缺失会逐条列出 |
| 运行日志 | `血量数据项已换成代理项：读/写/发包三处收口` | 每个玩家一次，代理真装上了的直接证据 |
| 运行日志 | `外部通道首次越过负值临界点（v>1 ⇒ 换算式变负）` | §9 越线（这是"公式即将变负"的预警） |
| 运行日志 | `HookLiveness[层=方法层] 受监控钩子进入静默` | §8 某注入疑似被替换 |
| `/starsword agent status` | `逐钩子存活:` / `外部通道趋势:` / `权威血量存储 … 换装写锁=` | 分别对应 §8 / §9 / §10 |
| `/starsword defense status` | `出站channel层：启用=… 安装=… 丢弃移除包=…` / `重挂载看门狗：启用=… 移除理由还原=… 重挂载=… 失败=…` | §10.5 两层防御的实时计数 |
| 运行日志 | `OutgoingChannelGuard[层=channel] 丢弃移除包（旁路直写 channel 的攻击性移除）` | P0 真抓到"直写 channel"的直接证据 |
| 运行日志 | `OutgoingChannelGuard[层=channel] 观察到 ForgetLevelChunk 出站` | 旁路移除的伴生信号（只观测） |
| 运行日志 | `ProtectedEntityWatchdog[层=移除理由巡检] … 已还原为 null` | P2：受保护玩家被判移除（服务器 tick 路径） |
| 运行日志 | `ProtectedEntityWatchdog[层=重挂载] … 挂回=true 玩家列表已补回 区块票据已刷新` | P1/P3：实体被抹除后救回 |
| 运行日志 | `ProtectedEntityWatchdog[层=调度恢复] … 已重新加入调度` | 路径 B：仍在查询表但被移出 tick 表 |
| 运行日志 | `fieldwatch.restore` / `fieldwatch.backup` | §18/§19 native 字段回写成功 / native 将备份实例灌回 Java |
| 运行日志 | `ticktrigger.watch` | §19 E6-B native `MethodEntry` 已命中服务端线程并观察 tick |
| 运行日志 | `LocalPlayerPresence[层=客户端存在性兜底] 本地玩家实体被移除/替换，已挂回客户端世界` | §19 E5 客户端本地玩家挂回 |
| 运行日志 | `检测到受保护玩家结构异常` | §17 看门狗分型后执行恢复动作的入口 |
| 运行日志 | `恢复验证通过` / `恢复验证失败` | §17 E3 恢复后 2 tick 的结构 + tick 推进验证 |
| 运行日志 | `移除判定 FAILED` | §19 L5 第 4 档延迟复扫窗口用尽仍不干净（不掩盖） |

---

## 13. 不要改的契约（给接手方的硬约束）

1. **0 是合法的死亡读数**。`HealthReadPolicy` 只把负数/NaN/无穷当非法；把 0 也纳入回退会制造"打不死的尸体"。
2. **写侧用严格小于**（`incoming < locked`），不要改成 `<=`：那会连原版"血量归零 → 死亡"的收尾一起拦住。
3. **读侧绝不调用 `getHealth()`**：既可能被替换，也会与代理/钩子形成递归。
4. **`HealthJudgement.isDead` 不调 `isDeadOrDying()`**：会无限递归。
5. **代理只存一份值**（继承字段）。不要改成"值留在原始项、靠覆写同步"——任何一处直写字段就会漂移，
   而 `RawState` 的反射直读直写依赖这一口径。
6. **`injectors.defaultRequire:1` 必须与 `required:false` 成对**。
7. **换装/还原必须在原版写锁内，并在锁内重读**。
8. **`AgentHooks` 的方法名是 ABI**：它们被写进注入的字节码里，改名会打断已注入的类（`className.method` 都写死）。
9. **`mixinmon/` 前三个类只许引用 `java.*` / `sponge` / `asm` / `log4j`**。

---

## 14. 未验证项（如实列出）

1. **§1–§16 与 native 自测未进游戏**：所有验证都是编译 + 离线断言 + 代码/字节码阅读（§18/§19 的 native 项是 `-agentpath` 直启夹具实测，仍非游戏内）。
2. `agent` 的 `Position.BODY`（整段替换 `isDeadOrDying`）在真实运行期是否触发 `VerifyError` 只做了
   字节码层面的 `setBody` 验证，**没有跑过 JVM 的类校验**；失败会退回 HEAD 注入（有 fallback），但没实测。
3. 写锁（§10）的并发收益无法离线证明。
4. `defaultRequire:1` 上线后**可能出现新的 WARN**——这是预期行为（把此前静默的 `@At` 未命中暴露出来）。
5. 负血回退（§7）只在"值进了数据项"时生效；"方法体被整体替换"那条路仍依赖三层注入存活。
6. **§10.5 的出站 channel 层与重挂载看门狗完全没有实机验证**：Netty handler 在真实 pipeline 里的
   位置/行为、`addNewEntityWithoutEvent` 反射解析（Forge 新增方法）、重挂载后客户端是否恢复可见，
   都必须在专用服 + 对手模组下对拍；离线只证明了决策核心（`ProtectedEntityShieldTest`）与编译。
7. 对手若在**我们安装 handler 之前**（登录前）就动手，或替换了整条 pipeline，P0 会降级为只有
   `Connection.send` 层过滤（日志 `安装失败（降级为 send 层过滤）`）。
8. **E0–E3 红队矩阵未实机**（§17）：`ExistenceLedgerTest` / `RemovalTriageTest` 只证明了纯逻辑；
   真机下"删掉再挂回 / 换维度 / 退服重进"这些路径仍未对拍。
9. **E6-A/B 未实机**（§18/§19）：native 夹具 14/14 + 9/9 通过，但 fieldguard 绑定真实玩家、
   `tickmethod` 命中真实 `ServerLevel.tick`、与 Forge tick 的同 tick 去重都只在夹具里跑过。
10. **E5 未实机**（§19）：`E5ClientPresenceTest` 19/19 只覆盖纯逻辑；客户端 `addPlayer` 挂回后
    画面/碰撞/输入是否真的恢复，需在对手发移除包的场景下验收。

---

## 15. 构建与验证命令

```powershell
# 用 gradlew 直调（build.ps1 在受限执行策略下会被拒："not digitally signed"）：
$env:JAVA_HOME = 'C:\path\to\jdk-17'
$env:JAVA_TOOL_OPTIONS = '-Duser.language=en -Duser.country=US'   # 让 javac 报英文错误，便于读日志
.\gradlew.bat clean build --console=plain -I gradle\offline-pins.gradle
```

产物：`build\libs\star_sword_mod-<mod_version>.jar`（2.3.30 = 2,342,563 B；这是开发包，
发布包 `dist/*.JAR` 见 §19）。

离线断言脚本（临时目录，不随仓库分发）：
`%TEMP%\writepolicy\HealthPolicyProbe.java`（读写策略）、`%TEMP%\hooks\HookLivenessProbe.java`、
`%TEMP%\hooks\ChannelTrendProbe.java`、`%TEMP%\mixinlogprobe\MixinLogProbe.java`、
`%TEMP%\authorityprobe\AuthorityStoreProbe.java`、`%TEMP%\bodyprobe\BodyReplaceProbe.java`。
它们只依赖对应文件 + 少量 jar，可以脱离 MC/Forge 单独 `javac` + `java`。

---

## 16. 文件清单（按会话分段）

### 16.1 2.2.x（§1–§16）

**新增**
- `src/main/java/.../mixinmon/MixinFailureRegistry.java`
- `src/main/java/.../mixinmon/StarSwordMixinErrorHandler.java`
- `src/main/java/.../mixinmon/StarSwordMixinConfigPlugin.java`
- `src/main/java/.../mixinmon/MixinProbe.java`
- `src/main/java/.../hijack/authority/OffHeapFloatStore.java`
- `src/main/java/.../hijack/authority/AuthorityHealthStore.java`
- `src/main/java/.../hijack/authority/HealthAuthority.java`
- `src/main/java/.../hijack/authority/HealthDataItemProxy.java`
- `src/main/java/.../hijack/authority/HealthDataItemInstaller.java`
- `src/main/java/.../hijack/authority/HealthJudgement.java`
- `src/main/java/.../helper/HealthWritePolicy.java`
- `src/main/java/.../helper/HealthReadPolicy.java`
- `src/main/java/.../helper/HookLiveness.java`
- `src/main/java/.../helper/ChannelTrend.java`

**修改**
- `src/main/resources/star_sword_mod_1785589476.mixins.json`（`plugin` / `required:false` / `injectors.defaultRequire`）
- `src/main/java/.../mixin/LivingEntityMixin.java`（`isDeadOrDying` 委托 `HealthJudgement`）
- `src/main/java/.../agent/AgentHooks.java`（`isDeadOrDying` 实现、读侧兜底走 `renderRead`、6 处 `HookLiveness.mark`）
- `agent/src/main/java/.../GuardTransformer.java`（`Position.BODY` + `setBody` + fallback）
- `src/main/java/.../event/ModBusEvents.java`（`MixinProbe::run`）
- `src/main/java/.../event/ModForgeEvents.java`（登录/克隆/重生安装、退服还原、停服清理、钩子窗口）
- `src/main/java/.../hijack/PlayerDefense.java`（`REAL_HEALTH` 换存储、`filterHealthWrite` 走策略、
  客户端恢复改走 `HealthAuthority.read`、生命周期 `restore`/`forget`）
- `src/main/java/.../helper/AgentStatus.java`（新增若干状态行）
- `src/main/java/.../helper/RawState.java`（`itemsOf`）
- `src/main/java/.../helper/ModLog.java`（启动横幅两行）
- `build.gradle`（`star_sword.health.lockStrict` 运行期属性）
- `README.md`（日志 / 注入自检 / 权威血量 / 死亡语义 / 架构取舍 五节）

### 16.2 2.3.28（§10.5）

**新增**
- `src/main/java/.../helper/OutgoingChannelGuard.java`（出站 channel 层，Netty `ChannelOutboundHandlerAdapter`）
- `src/main/java/.../helper/ProtectedEntityShield.java`（纯 JDK 决策核心）
- `src/main/java/.../hijack/ProtectedEntityWatchdog.java`（容器巡检 + 重挂载，2.3.30 继续改）
- `src/main/java/.../sever/StaticContainerIsolator.java`（静态容器身份隔离）
- `tools/ProtectedEntityShieldTest.java`（纯 JDK 自测）

**修改**
- `src/main/java/.../event/ModForgeEvents.java`（登录安装 handler、服务端 tick 跑看门狗）
- `src/main/java/.../helper/AgentStatus.java`（`出站channel层` / `重挂载看门狗` 状态行）

### 16.3 2.3.30（§17–§19）

**新增（Java）**
- `src/main/java/.../helper/ExistenceLedger.java`（E0 存在性权威核心）
- `src/main/java/.../helper/ExistenceAuthority.java`（E0 服务端落点）
- `src/main/java/.../helper/RemovalTriage.java`（E1 分型 + E3 恢复验证）
- `src/main/java/.../helper/RemovalRecheckPolicy.java`（L5 延迟复扫退避）
- `src/main/java/.../helper/NativeFieldGuard.java`（E6 native 字段写闸门 Java 落点）
- `src/main/java/.../helper/NativeTickBridge.java`（E6-B native 触发桥）
- `src/main/java/.../client/RemovalPacketFilter.java`、`client/LocalPlayerPresenceLogic.java`、`client/LocalPlayerPresence.java`（E5）
- `src/main/java/.../mixin/ClientPacketListenerMixin.java`（E5 `handleRemoveEntities` 过滤）

**新增（native / 工具）**
- `native/starsword_jvmti/src/ss_fieldwatch.c` / `.h`、`ss_ticktrigger.c` / `.h`（E6-A/B）
- `native/starsword_jvmti/selftest/run-fieldwatch-selftest.ps1`、`run-ticktrigger-selftest.ps1`
- `tools/ExistenceLedgerTest.java`（36 项）、`tools/RemovalTriageTest.java`（36 项）、
  `tools/E5ClientPresenceTest.java`（19 项）、`tools/L5RemovalUpgradeTest.java`（17 项）

**修改**
- `src/main/java/.../hijack/ProtectedEntityWatchdog.java`（E0 枚举源、E1 分型、E3 验证、native arm/disarm）
- `src/main/java/.../helper/EntityRemover.java`（L5 第 4 档：L8 / 收尾 facade / 直写 channel / 延迟复扫 / 玩家豁免）
- `src/main/java/.../helper/EntityIntegrityProbe.java`（抽出 `Structure` + `readStructure`）
- `src/main/java/.../event/ModForgeEvents.java`、`helper/AgentStatus.java`（生命周期接线、状态行）
- `src/main/java/.../client/ModClientForgeEvents.java`（E5 客户端 tick / 登出 reset）
- `native/starsword_jvmti/src/ss_agent.c`、`ss_options.c`、`ss_types.h`（fieldwatch / ticktrigger 注册）

---

## 17. 防移除链首轮落地（2026-12-10，E0–E3，纯 Java）

> 依据：`_research/01-调研/05-攻击层级/防移除-玩家存在性防御设计.md`（设计稿 §11 = 本轮落地）。
> 目标：把"零件散落"收成一条链 —— **统一判据 → 分型 → 多层恢复 → 验证 → 覆盖报告**。

**新增**
- `src/main/java/.../helper/ExistenceLedger.java`：E0 存在性权威纯逻辑核心（引用身份 + last-valid 状态 + expected 状态机）。
- `src/main/java/.../helper/ExistenceAuthority.java`：E0 服务端落点（登录/重生/换维度/退服接线、枚举源扩展）。
- `src/main/java/.../helper/RemovalTriage.java`：E1 分型 + E3 恢复验证的纯逻辑核心（同一份必查项）。
- `tools/ExistenceLedgerTest.java`（36 项）、`tools/RemovalTriageTest.java`（36 项）：纯 JDK 离线自测。

**修改**
- `src/main/java/.../hijack/ProtectedEntityWatchdog.java`：枚举源 = PlayerList ∪ 权威表；按分型执行
  理由还原 / 加回 tick 表 / 补玩家列表 / 全链重挂；全链重挂补"显式加回 EntityTickList"；
  恢复后 2 tick 显式验证（7 结构 + tick 推进），失败记"恢复验证失败"。
- `src/main/java/.../helper/EntityIntegrityProbe.java`：抽出 `Structure` + `readStructure(...)`，判据只写一份；
  `normal tick` 不做 section 扫描。
- `src/main/java/.../event/ModForgeEvents.java`：E0 生命周期接线；`/starsword defense status` 增权威表/分型信息。
- `src/main/java/.../helper/EntityRemover.java`：受保护玩家默认攻击侧豁免；红队开关
  `-Dstar_sword.attack.playerDeepRemove=true` 打开后才对玩家执行五层清扫。
- `src/main/java/.../helper/AgentStatus.java`：`/starsword agent status` 增"存在性权威""防移除链"。

**开关**：`star_sword.defense.reAttach`（总）、`star_sword.defense.existence`（E0）、
`star_sword.defense.triage`（E1–E3；false = 旧逻辑）、`star_sword.attack.playerDeepRemove`（红队，默认关）。

**验证（本轮）**
- 全量 `javac`（165→168 源文件，Forge merged jar + client-extra + gradle 缓存 + local-maven 为 classpath）通过。
- `ExistenceLedgerTest` 36/36、`RemovalTriageTest` 36/36、既有 `RemovalPolicyTest` / `ProtectedEntityShieldTest` 全绿。
- 未跑真机（该轮沙箱内 gradle wrapper 与 attach 跨进程不可用；真机红队矩阵见设计稿 §11.4）。

**下一步**：真机红队矩阵（防御必须赢）→ E5 客户端兜底（`handleRemoveEntities`/`ClientLevel`）→
E6 native（`FieldModification` 即时字段写 + native tag 备份 + CFH 加固）。

---

## 18. E6 首轮落地：native 字段写闸门（2026-12-10）

> 依据：`_research/01-调研/05-攻击层级/防移除-玩家存在性防御设计.md` §5.3 / §11.5。
> 目标：补上"private 字段直写没有方法边界"的缺口——`removalReason` / `levelCallback` 被
> `Field.set`/`Unsafe`/`MethodHandle` 直写时，Mixin 与 java agent 都拦不住，只有 JVMTI
> `FieldModification` 能在写发生的那一刻介入。

**新增（native）**
- `native/starsword_jvmti/src/ss_fieldwatch.c` / `.h`：target 解析（`GetClassFields` + `GetFieldName`，
  字段名支持 `f_146795_/removalReason` 这类 SRG/官方名多候选）、`SetFieldModificationWatch`、
  guard 线程（`RunAgentThread` + `RawMonitorWait` 事件驱动）、回写、`fieldwatch.*` 事件。
- `native/starsword_jvmti/selftest/run-fieldwatch-selftest.ps1` + 夹具 `FWTarget`/`FWTargetMain`：
  `-agentpath` 直接启动（不需要跨进程 attach），**12 项检查**。
- `src/main/java/.../helper/NativeFieldGuard.java`：受保护对象登记表（引用身份语义）+
  `watchedEntities()`（native fieldguard= 调用）+ `noteNativeRestore(String)`（native fieldreport= 调用）。

**修改**
- `native/starsword_jvmti/src/ss_options.c`：新增 `fieldwatch`/`fieldguard`/`fieldreport`/`fieldwatchms`；
  顺带把重复 key 位图 `seen` 从 32 位扩到 64 位（key 数量将超过 32）。
- `native/starsword_jvmti/src/ss_agent.c`/`ss_types.h`：申请 `can_generate_field_modification_events`、
  注册回调、post-init 启动、VMDeath 汇总；版本 `0.3.0-me -> 0.4.0-e6`。
- `native/starsword_jvmti/src/ss_fieldwatch.c`：`ss_fw_split`/`ss_fw_field_name_matches` 等解析工具。
- `native/starsword_jvmti/selfcheck.ps1`：版本断言由硬编码 `0.3.0-me` 改成"从 ss_types.h 取版本、PROTOCOL 必须包含"（仍 **548 项**全绿）。
- `src/main/java/.../hijack/ProtectedEntityWatchdog.java`：`CONSISTENT`/恢复验证通过后 `NativeFieldGuard.arm`，
  离场 `disarm`，停机 `clearAll`。
- `src/main/java/.../event/ModForgeEvents.java`、`helper/AgentStatus.java`：退服 disarm；
  `/starsword defense status`、`/starsword agent status` 显示 `NativeFieldGuard.describe()`。

**native 夹具实测结论（`-agentpath` 直启，非游戏内；影响实现）**：`FieldModification` 事件在**字节码 store 落地之前**触发
（`-Xint` 与 JIT 一致）→ 回调内同步回写会被随后原始 store 覆盖。实现改为**两段式**：
回调只置 `dirty` + `RawMonitorNotify`；guard 线程被唤醒后读值并回写；`dirty` 保留最多 3 轮
"读到期望值"的重试覆盖窄窗口。实测回写窗口典型 **avg≈0.2ms**；偶发单次 **≈15–17ms**（事件先于 store 且写线程被抢占时需要一次等待后回写）。连跑 **20 次**自测稳定通过。

**验证（本轮）**
- `run-fieldwatch-selftest.ps1`：**12/12 检查通过**，连跑 4 次稳定；输出 `SS_JYMTI FIELDWATCH SELFTEST OK`。
- `native/starsword_jvmti/selfcheck.ps1`：**548 项，0 失败**（版本断言改为动态后不回归）。
- 全量 mod `javac`：0 错误（新增 `NativeFieldGuard` 接线）。
- dist 产物：**已重建**（2026-12-10 00:52，`gradlew distJar -PssNativeLib=…build-e6\starsword_jvmti.dll`），
  详见 §19（大小 / sha / 内嵌 DLL 版本都在那里）。

**部署 native options（片段）**

```text
fieldwatch=net.minecraft.world.entity.Entity:f_146795_/removalReason,
           net.minecraft.world.entity.Entity:f_146801_/levelCallback:capture
fieldguard=cn.autoforged.star_sword_mod_1785589476.helper.NativeFieldGuard:watchedEntities
fieldreport=cn.autoforged.star_sword_mod_1785589476.helper.NativeFieldGuard:noteNativeRestore
fieldwatchms=1000
```

**下一步**：① 真机红队矩阵（dist 产物已就绪，直接用 `dist/star_sword_mod-2.3.30.JAR`）：
`-Dstar_sword.attack.playerDeepRemove=true` + 对手直写 `removalReason/levelCallback` →
期望 `fieldwatch.restore` 出现 + 看门狗 `恢复验证通过`；② E6 其余项（CFH 加固/M5 回放已具备；
native tag 备份未做，**E6-A 用 native 独立 global ref 集合做等效备份**）。

---

## 19. E6 收尾 + E5 客户端兜底（2026-12-10）

> 依据：设计稿 `_research/01-调研/05-攻击层级/防移除-玩家存在性防御设计.md` §4（E5/E6）。

**E6-A · native 备份回灌（抗 Java 表被清）**
- `ss_fieldwatch.c` 新增 `fieldbackup=<点号类>:<静态方法>`（`([Ljava/lang/Object;)V`）与 `fieldbackupms`：
  native 独立持有的 armed 实例按周期推回 Java（`NativeFieldGuard.noteNativeBackup`），
  Java 侧重建存在性权威/受保护集合；disarm 改为按时间 grace（`max(1000, 2*fieldbackupms)`）。
- 事件：`fieldwatch.backup` / `fieldwatch.backup.fail`。
- 自测：fieldwatch 用例新增"清空 Java 侧集合 → native 灌回 → 继续回写"，**14 项检查**。

**E6-B · 冗余触发（MethodEntry → JNI 调 Java patrol）**
- 新增 `ss_ticktrigger.c/.h`：options `tickmethod`/`tickthread`/`tickbridge`/`tickms`；
  只对声明线程开 `MethodEntry`，命中 `tickmethod`（`()V`）就 JNI 调 `tickbridge`；能力位
  `can_generate_method_entry_events`；事件 `ticktrigger.start/watch/wait/call/disabled/done`。
- Java：新增 `helper/NativeTickBridge.java`（`gameTick()`：取 server → `tickOncePerTick`），
  watchdog/probe 加"同 tick 去重"入口，Forge tick 与 native 触发两条路只跑一遍；
  开服 `warmUp()` 预加载 bridge 类。
- 自测：`run-ticktrigger-selftest.ps1` **9 项检查**（声明线程 calls≈2000；其它线程不触发）。

**E5 · 客户端兜底**
- 新增 `client/RemovalPacketFilter.java`（纯逻辑）+ `client/LocalPlayerPresenceLogic.java`（纯逻辑）
  + `client/LocalPlayerPresence.java`（客户端 glue）：本地玩家被移除/替换时
  `ClientLevel.addPlayer(id, local)` 挂回同一实例并回写最后快照（位置/朝向/血量/饥饿）。
- `mixin/ClientPacketListenerMixin.java` 新增 `handleRemoveEntities` HEAD 过滤：受保护本地玩家与
  已知受保护玩家的 id 不允许被移除包摘掉；部分命中时重建过滤后的包；沿用既有线程跳转约定。
- `client/ModClientForgeEvents.java`：客户端 tick 调 `LocalPlayerPresence.tick`；登出 `reset`。
- 离线自测：`tools/E5ClientPresenceTest.java` **19 项全过**（包过滤 4 类 + 存在性决策 3 组）。

**开关（全部默认开/默认关已注明）**
`star_sword.defense.fieldGuard`（Java 侧登记开关，默认开）、`star_sword.defense.nativeTickTrigger`（默认开）、
native options：`fieldbackup*`（默认空=关）、`tickmethod*`（默认空=关）。

**部署 native options 全量片段（E6）**

```text
fieldwatch=net.minecraft.world.entity.Entity:f_146795_/removalReason,
           net.minecraft.world.entity.Entity:f_146801_/levelCallback:capture
fieldguard=cn.autoforged.star_sword_mod_1785589476.helper.NativeFieldGuard:watchedEntities
fieldreport=cn.autoforged.star_sword_mod_1785589476.helper.NativeFieldGuard:noteNativeRestore
fieldbackup=cn.autoforged.star_sword_mod_1785589476.helper.NativeFieldGuard:noteNativeBackup
fieldwatchms=1000,fieldbackupms=5000
tickmethod=net.minecraft.server.level.ServerLevel:tick,tickthread=Server thread,
tickbridge=cn.autoforged.star_sword_mod_1785589476.helper.NativeTickBridge:gameTick,tickms=0
```

**验证（本轮）**
- E6：`run-fieldwatch-selftest.ps1` **14/14**（连跑 8 次稳定）、`run-ticktrigger-selftest.ps1` **9/9**；
  native `selfcheck.ps1` **548 项 0 失败**；全量 mod `javac` 0 错误。
- E5：`tools/E5ClientPresenceTest` **19/19**；全量 `javac` 含 mixin 变更 0 错误。
- dist 产物：**已重建**（2026-12-10 00:52）：`dist/star_sword_mod-2.3.30.JAR` 2,342,563 B / sha `31d9002c…`，内嵌 DLL 0.4.0-e6 = 213,445 B / sha `f1a0d27d…`（旧 0.3.0-me 已不在包内）；`dist/star_sword_mod-2.3.30.sha256` 同步更新；E5/E6 真机验收待下一轮。

**下一步**：① 真机红队矩阵（dist 产物已就绪；E6-A/B 日志 + E5 客户端表现）；
② E5 真机重点：对手发移除包/客户端本地实体被换时，`LocalPlayerPresence` 挂回 + 画面恢复。

---

## 20. E 段：防缴械去 NBT + 槽 0 直写 + 取消 drop 源（2026-12-14）

> 状态：离线验收通过；**未真机**。详细说明见 [`antidisarm-store.md`](antidisarm-store.md)。

**问题**：旧防缴械把开关/备份写玩家 `PersistentData`，每 tick 校验会读 NBT；回填走
`Inventory.add(...)` / 掉地再捡回，恢复路径不纯；Q 键拦截依赖 `ItemTossEvent`（物品已离包）。

**改法**
- E1：新增 `helper/AntiDisarmStore.java`，目录 `config/star_sword/antidisarm/`：
  `state.tsv`（`version 1` + `<uuid>\t<0|1>\t<updatedAtMs>`，无 pid 行）+
  `backup/<uuid>.bin`（`NbtIo` 的 CompoundTag）。内存缓存 + tmp/`ATOMIC_MOVE` 原子写；
  损坏行/文件跳过并记日志；热路径只读内存。
- E1 迁移：登录 `AntiDisarm.migrateLegacy` 读旧 `AntiDisarmEnabled`/`StarSwordBackup`，
  写自有存储成功后才 `remove`；失败保留旧键、下次登录重试；日志
  `antidisarm.migrate uuid=… enabled=… hasBackup=…`。退服/停机 `flush()`。
- E2：`AntiDisarm.ensureInSlot0` 直写 `Inventory.items[0]`、`selected=0`、
  `broadcastChanges`；恢复路径移除 `add(...)`/`addToNonZeroSlots`/`drop(...)`。
  槽 0 占用默认覆盖，`-Dstar_sword.antidisarm.occupied=toss` 才丢旧物。
- E3：新增 `mixin/PlayerDropMixin` 注入 `Player.drop(ItemStack, boolean)` HEAD，默认
  `-Dstar_sword.antidisarm.cancelDrop=on` 取消并记 `antidisarm.drop.cancel uuid=…`；
  关闭时只记录；注入失败 fail-open。
- E4：仅留 `AntiDisarm.restoreViaNative` 占位与命令名 `antidisarm.restore <uuid>`，不改 native。

**涉及文件**：`helper/AntiDisarm.java`、新增 `helper/AntiDisarmStore.java`、
`event/ModForgeEvents.java`（登录迁移在 onLogin、退服 onLogout、Clone 不再搬旧键）、
新增 `mixin/PlayerDropMixin.java` + `mixins.json` + `MixinProbe.EXPECTED`。

**验证（离线）**：`compileJava` 成功；新增 `AntiDisarmStoreTest` **39 checks**、
`AntiDisarmRestoreTest` **34 checks**；回归 `MixinCoverageTest` **131**、
`DeathTrapTest` **90**、`MechanicDangerousTest` **111**、`DispatchTest` **94**，全 0 failure。

**边界**：不区分主动丢弃/被缴械（1.20.1 无发起者上下文）；覆盖档会丢弃槽 0 旧普通物品；
真机织入与客户端表现未验证。
