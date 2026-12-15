# 星辉剑 · 血量与死亡语义防御实现说明

> 适用版本：2.6.3（血量/死亡分层基线 2.3.30） · 最后核对：2026-12-14
>
> 本文描述"玩家血量怎么被接管、死亡语义怎么被解耦"，
> 以及这两件事各自落在哪一层、为什么这么分层、边界在哪。
>
> 相关代码集中在 `hijack/`（接管实现）、`agent/`（运行时字节码注入）、`mixin/`（编译期注入）、
> `helper/`（纯策略与工具）。纯策略类刻意不依赖 Minecraft 类型，便于离线验证。

---

## 0. 一句话概括

**血量不是"改一个数"，而是把「谁说了算」搬到一个我们独占的地方**：写侧拦住减血、读侧纠正返回值、
发包侧重写/丢包、存档侧修正落盘；**死亡不是"血量到 0"，而是一个可以整体替换的判定**：把
`isDeadOrDying() / tickDeath() / die()` 三个入口统一交给同一份权威判定，让"死"这个状态不再由血量数值决定。

---

## 1. 对抗模型：我们要防的是什么

外部实现（另一个模组、或对手的 transformer）有五类打法，本模组的层与之一一对应：

| # | 攻击方式 | 我们的落点 |
|---|---|---|
| A | **整体替换 `getHealth()` 方法体**，返回按它自己状态算出的读数 | 读侧：方法层 `BODY` 替换 + Mixin `RETURN` + 数据项代理 + 字段直读 |
| B | **直接写血量数据项字段** / 调 `entityData.set(...)` | 写侧：`SynchedEntityData.set` HEAD 硬拒 + 数据项代理 `setValue` 钳制 |
| C | **自己构造包发给客户端** | 发包侧：`Connection.send` 改写/丢包 |
| D | **绕过 `hurt` 直接调 `die` / 改 `dead` / 改 `deathTime` / 塞自己的浮点通道决定"是否算死"** | 死亡语义：三入口统一判定 + 每 tick 复位字段 + 私有通道中和 |
| E | **改存档**（把负数/`DeathTime` 写盘） | 存档侧：`addAdditionalSaveData` TAIL 改写 + `readAdditionalSaveData` TAIL 修复 |

关键前提：**读的是字段、判的是语义，都不经过可被替换的方法**。
`RawState`（[RawState.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/RawState.java)）只反射读字段
（`SynchedEntityData.entity/itemsById`、`DataItem.value`），因此外部把 `getHealth()`、
`SynchedEntityData.get(...)`、`DataItem.getValue()` 全部换掉也读不到假值。

---

## 2. 分层总览

```
┌──────────────────────────────────────────────────────────────────────────┐
│ 策略层（纯 JDK，可离线测）                                                │
│   HealthReadPolicy   读取裁决：非法读数回退 lastGood/maxHealth            │
│   HealthWritePolicy  写入裁决：默认只拦减血+非法值；strict 锁死            │
│   ReadSideGuard      读取侧自检纯逻辑 + 私有通道冻结计数器                 │
└───────────────▲──────────────────────────────────────────▲───────────────┘
                │                                          │
┌───────────────┴──────────────────────────────────────────┴───────────────┐
│ 语义层                                                                    │
│   HealthAuthority        读/写/渲染三条出口，统一问它                     │
│   AuthorityHealthStore   权威血量存储（堆外 + XOR），Map 适配              │
│   HealthJudgement        「算不算死了」的唯一权威判定器                    │
│   HealthDataItemProxy    血量数据项的读写代理（读/写/发包天然收口）        │
└───────────────▲──────────────────────────────────────────▲───────────────┘
                │                                          │
┌───────────────┴──────────────────────────────────────────┴───────────────┐
│ 接管层（真正插进原版调用链的地方）                                        │
│   agent（运行期 retransform）：getHealth BODY / isDeadOrDying BODY /      │
│                               isAlive BODY / setHealth HEAD / hurt HEAD / │
│                               die HEAD / tickDeath HEAD / save HEAD /     │
│                               SynchedEntityData.set HEAD / send HEAD      │
│   mixin（编译期）：同上各点的等价入口 + 客户端包处理 + 存档读写           │
│   PlayerDefense：所有判定与每 tick 维护的中枢                             │
└──────────────────────────────────────────────────────────────────────────┘
```

**三通道**：agent + mixin + native JVMTI。

- **agent**（运行期 retransform）与 **mixin**（编译期注入）覆盖同一批入口，agent 因为是在 Mixin 之后再
  retransform，实际执行更靠前；两者共用同一份判定函数，且用 `AgentHooks.hasAgentInjection(key)` 去重
  （[SynchedEntityDataMixin#guardHealthWrite](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/SynchedEntityDataMixin.java)、
  [LivingEntityMixin#sanitizeHealth](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/LivingEntityMixin.java)），
  避免同一次写入被过滤两遍（拒绝计数翻倍、对手高频写入白跑两遍）。agent 没挂上时 mixin 自动顶上。
- **native JVMTI** 是第三条通道，不是前两者的替代：native 负责**反腐蚀**（尽早改字节码，防止对抗实现
  摘事件、改判定），Java 钩子负责**功能**（血量过滤、死亡语义、移除/断根等）。两者的叠加关系由
  [HybridChannelPolicy](../src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/HybridChannelPolicy.java)
  裁决：默认 `star_sword.poc.hooks` 开启，native 就绪后再追加 Java 钩子；显式设为 `0/false/off`
  才退化成"native 仅反腐蚀"。

### 2.1 三通道之外：存在性 / 防移除（E0–E5）

血量与死亡语义之外，2.3.30 还把"玩家实体是否还存在"单独做成一条防御线，入口与状态表见
[`archive/handover-jvmti-native-2026-12-11.md` §0.1](archive/handover-jvmti-native-2026-12-11.md#01-防御线防移除入口)：

- **E0 存在性权威**：`ExistenceLedger` + `ExistenceAuthority`；
- **E1/E3 分型 + 验证**：`RemovalTriage`、`EntityIntegrityProbe.readStructure`；
- **E2 恢复执行**：`ProtectedEntityWatchdog`（枚举源 = PlayerList ∪ 权威表；恢复后显式验证）；
- **E6-A/B**：native 字段备份回灌（`NativeFieldGuard.noteNativeBackup`）与冗余触发（`NativeTickBridge`）；
- **E5 客户端兜底**：`LocalPlayerPresence*` + `RemovalPacketFilter` + `ClientPacketListenerMixin`。

这条线目前是**离线 e2e 通过、真机验收待跑**，不要把它当成与血量同等级的已验收能力。改动前先读
上表与 [`archive/handover-jvmti-native-2026-12-11.md` §0.1](archive/handover-jvmti-native-2026-12-11.md#01-防御线防移除入口) 的状态表。

---

## 3. 血量读取（get）防御

### 3.1 四道读取口，从"最容易被替换"到"无法被替换"递减

| 顺序 | 落点 | 实现 | 被替换的后果 |
|---|---|---|---|
| 1 | `LivingEntity.getHealth()` **方法体** | agent `BODY` 替换 → `AgentHooks.getHealthBody` → `overriddenGetHealth` | 外部若在我们之后再 retransform，会整体覆盖 |
| 2 | `LivingEntity.getHealth()` **RETURN** | [LivingEntityMixin#forceGetHealth](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/LivingEntityMixin.java) → `PlayerDefense.forceGetHealth` | 若方法体已被整段替换（无 RETURN 可注入点），此层失效 |
| 3 | **数据项 `getValue()`** | [HealthDataItemProxy#getValue](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/authority/HealthDataItemProxy.java) 覆写 → `HealthAuthority.renderRead` | 外部换掉的是方法，数据项对象仍是我们的代理 |
| 4 | **字段直读** | `RawState.rawFloatOf` → `HealthAuthority.read` | 不经过任何方法，无法拦截 |

### 3.2 `forceGetHealth` 的裁决顺序（[PlayerDefense#forceGetHealth](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/PlayerDefense.java)）

1. 正在做"原生读数探测"（`isRawReadProbe()`）→ **原样放行**，否则永远看不到被替换方法体的真实输出；
2. 非玩家实体 → 原样返回（**不干扰普通生物**）；
3. **权威归属门控**：`isAuthorityLocal(player)` 为假（客户端的远端玩家）→ 只做**显示性修正**：
   读数非法（负/NaN/∞）时先用 `rawSyncedHealth` 的可用原始值，再退 `getMaxHealth`，都不行就原样返回；
   **不读本地权威表、不写数据项、不锁属性**；
4. 客户端本地玩家仍处于登录空窗（尚未收到保护状态）且读数为负/NaN → 一次性回退 `maxHealth`，
   只影响显示，不建立权威；
5. 有旁路记录 `REAL_HEALTH[uuid]` 且未退役 → **返回旁路值**；同时若底层返回值是负数/NaN/无穷，
   记一次"读取口已被替换"（`READ_TAMPERED`），供私有通道冻结使用；
6. 无旁路记录（典型是客户端）→ 退回**原版数据项**（`rawSyncedHealth`，字段直读）；
7. 数据项也是 0/读不到 → **客户端受保护玩家且未退役、并且 `returned < maxHealth`** 时兜底返回
   `maxHealth`（绝不让扣血值/负值进入客户端显示）；服务端则原样放行（否则普通玩家的真实死亡会被一起"救活"）。

### 3.3 非法读数不是"净化成 0"

`HealthReadPolicy.resolve`（[HealthReadPolicy#resolve](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/HealthReadPolicy.java)）：

```
有锁定值且合法        → 锁定值
读数合法（有限且 >=0）→ 读数本身（0 是合法值，就是死了）
读数非法（负/NaN/∞）  → lastGood（最近一次合法正值）→ maxHealth → 0
```

**为什么不净化成 0**：原版 `isDeadOrDying()` 就是 `getHealth() <= 0`，把 `-Infinity` 消毒成 `0`
等于亲手把玩家写成"已死"（负血被消毒成零血 → 客户端照样弹死亡屏、锁移动）。
`lastGood` 只记录 **> 0** 的值，避免把尸体"救活"（[HealthReadPolicy#shouldRecordLastGood](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/HealthReadPolicy.java)）。

---

## 4. 血量写入（set）防御

### 4.1 五个写入口

| 顺序 | 落点 | 实现 |
|---|---|---|
| 1 | `LivingEntity.setHealth(float)` 入参 | agent `HEAD` 改写 `$1` → `AgentHooks.filterSetHealthArg`；mixin `@ModifyVariable` 兜底 [LivingEntityMixin#sanitizeHealth](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/LivingEntityMixin.java) |
| 2 | `SynchedEntityData.set(key,value,force)` | agent / mixin `HEAD` 直接 `cancel` → `PlayerDefense.shouldBlockSynchedWrite` [PlayerDefense#shouldBlockSynchedWrite](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/PlayerDefense.java) |
| 3 | 数据项 `setValue` | [HealthDataItemProxy#setValue](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/authority/HealthDataItemProxy.java) 钳制后再落盘（保证 `字段 == getValue()`，避免解锁瞬间血量跳变） |
| 4 | 客户端收包 `assignValues` | `@ModifyVariable` → `PlayerDefense.sanitizeAssignedValues` [SynchedEntityDataMixin#sanitizeAssignedValues](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/SynchedEntityDataMixin.java) |
| 5 | 每 tick 强制写回 | `LivingEntity.tick` HEAD/RETURN → `PlayerDefense.forceWriteVanillaHealth`（覆盖 tick 中途被篡改的同步数据） |

### 4.2 写入语义：`HealthWritePolicy`（[HealthWritePolicy#resolve](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/HealthWritePolicy.java)）

```
无锁定：非法写入 → 保持当前值（不是写成 0）；合法 → 上限夹取
有锁定（默认）：非法或 小于锁定值 → 锁定值；否则放行（允许治疗/回血）
有锁定（strict，-Dstar_sword.health.lockStrict=true）→ 一律锁定值
```

三个刻意的设计点：

1. **只拦"严格小于"锁定值**，不拦等值——否则会连原版"血量归零 → 死亡"的收尾流程一起拦住，制造打不死的卡死实体；
2. **默认允许合法抬高**（治疗/重生回满/登录时的 `setHealth(20)`）——目标是"打不死"，不是"不许回血"；
3. **加高频写入门**（`countWrite` / `overLimit`）：对手每 tick 疯狂写时，本 tick 内一律压回权威值，
   避免"每次写入都走一遍完整裁决"。

### 4.3 为什么还要"数据项代理"

外围绕过 `set` 的路太多：`assignValues`（客户端收包）、`packDirty`（发包）、直接字段写。
把 `DataItem` 换成 `HealthDataItemProxy` 后，**读、写、发包三处天然收口**（`getValue()` / `setValue()` / `value()` 全在我们手里），
而且 `isSetToDefault()` 恒为 `false`（[HealthDataItemProxy#isSetToDefault](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/authority/HealthDataItemProxy.java)），
否则满血时整条血量项会被 `ServerEntity` 当默认值省略，新追踪的客户端会停在 `1.0F` 且再无纠正包。

换装必须在 `SynchedEntityData` 自己的写锁（`f_135346_`）内做，且锁内重新取项——否则原版 `set`
会在"取项"和"写值"之间写进一个马上被丢弃的旧项，这次写入就丢了
（[HealthDataItemInstaller#underItemsLock](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/authority/HealthDataItemInstaller.java)）。

### 4.4 数据项 `value==null`（Bug 1，2026-12-12）

崩溃栈：`Player.m_6103_()`（`getAbsorptionAmount`）→ `SynchedEntityData.get(absorption)` →
`DataItem.getValue()` 返回 `null`，自动拆箱 NPE。归因边界：**栈只能证明"项存在、值为 null"，
不能证明 null 是谁写进去的**；可能是第三方反射/Unsafe 直写字段，也可能是 `assignValues`
收包路径塞进 null。没有现场写者证据时报告必须写"未定位，已自愈"，不能编一个实现名。

防线分四层：

| 层 | 行为 |
| --- | --- |
| 代理出口 | 两个代理的 `getValue()` 在 `super.getValue()==null` 时收敛为合法值（吸收 0，血量 1），先保证调用方不拆箱 NPE |
| 安装门 | 构造前置校验 original 非 null、accessor 非 null、值必须是 `Float`；非 Float/null 记 `proxy.skip reason=non-float` 并返回 false；装后断言失败立即回滚原 item 并记 `proxy.rollback` |
| 热路径守卫 | **仅吸收量代理开关打开时**每 tick 检查吸收量槽位；`item==null || getValue()==null || 反射字段==null` 立即写回 `0.0F` 并记 `dataprobe.repair … mode=hotpath`。崩溃点在 HUD/伤害结算的即时拆箱，40t 巡逻的 2 秒窗口不够 |
| 巡逻 | 每 40 tick 检查我方代理过的 id；`item==null || getValue()==null`（含反射直读字段 null）写回默认值并记 `dataprobe.repair … wasNull=1`；单轮最多 4 个、每会话最多 256 个，超预算只记一次 `dataprobe.repair.budget`；巡逻在 `underItemsLock` 内，异常逐个吞掉 |

吸收量代理的开关是 `-Dstar_sword.health.absorptionProxy=true`，**默认 false**：关闭时不 new 代理、
不改表，只保留 40t 巡逻（仅针对曾经装过代理的 id/玩家）；确认稳定后再放量。`restore()` 现在同时
还原血量与吸收量代理，且吸收量还原不会因为血量 key 解析失败而跳过。

打点默认开（`-Dstar_sword.health.dataprobe.debug=false` 可整体关闭）：`proxy.pre`、
`proxy.restore.before/after`、`dataprobe.set`、`dataprobe.assign` 每 key 40t 限频；
吸收量 id 上出现 null 时记录前 6 个栈帧，用于定位"谁写了 null"；正常写入路径不拼长字符串。

---

## 5. 发包侧（服务端 → 客户端）

`OutgoingFilter`（[OutgoingFilter#filterOutgoing](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/OutgoingFilter.java)）
挂在 `Connection.send` 的 HEAD（agent 注入），处理四类包：

| 包 | 处理 |
|---|---|
| `ClientboundSetHealthPacket` | 用权威值**重建**整个包（血量/饥饿/饱和） |
| `ClientboundSetEntityDataPacket` | 只改**血量 accessor 那一项**，且只在该项低于权威值时改写；吸收量与其它 FLOAT 通道原样通过 |
| `ClientboundRemoveEntitiesPacket` | 默认 `legit-only`：只剔除「仍受保护 + 有有效权威血量 + 非合法移除」的玩家 id，剔空才**丢包** |
| `ClientboundPlayerCombatKillPacket` | 默认 `legit-only`：只丢「目标仍受保护 + 有权威血量 + 非合法移除」的击杀包（客户端死亡屏的直接来源） |

默认模式是 `RemovalGuardMode.LEGIT_ONLY`（`-Dstar_sword.outbound.removalGuard`，取值
`legit-only|legacy|off`）。旧的无条件丢包是 `legacy`：只要目标受保护就拦，**多人环境会吞掉合法退服/换维度
的移除包，产生幽灵实体**；`off` 则完全不拦。合法移除由 `PlayerDefense.markLegitimateRemoval(entityId)`
在服务端打标记后放行。

丢包用"返回 `null` + 注入片段里 `if ($1 == null) return;`"表示——`Connection.send` 是 void，
把 null 交给原方法会在 `getProtocolForPacket` 里 NPE。

客户端侧还有三道（[ClientPacketListenerMixin.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/ClientPacketListenerMixin.java)）：

- `handleSetHealth` → HEAD 取消，用旁路值 `acceptSyncedRealHealth` 覆盖，食物/饱和照常同步；
- `handleSetEntityData` → `@ModifyVariable` 在进入原版处理前纠正血量项；
- `handlePlayerCombatKill` → HEAD 取消整个包处理（原版在这里 `setScreen(DeathScreen)`），
  并走"死亡态安全入口"关屏，避免 `setScreen(null)` 在死亡态下被 Forge 换成新的 DeathScreen 形成自递归。

---

## 6. 存档侧

| 时机 | 落点 | 行为 |
|---|---|---|
| 存盘后 | `addAdditionalSaveData` TAIL（[LivingEntityMixin#afterVanillaSave](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/LivingEntityMixin.java)）/ agent `beforeSave` | 把 tag 里的 `Health` 改写为权威值、`DeathTime` 置 0（[PlayerDefense#afterVanillaSave](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/PlayerDefense.java)） |
| 读档后 | `readAdditionalSaveData` TAIL（[LivingEntityMixin#repairPersistedHealth](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/LivingEntityMixin.java)） | `Health<=0` 或 `DeathTime != 0` 视为被污染，改写为旁路值（没有则 `maxHealth`），堵住"重登继续是负数"的循环（[PlayerDefense#repairPersistedHealth](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/PlayerDefense.java)） |
| 登录/克隆 | `syncRealHealth` / `SyncRealHealthPacket` | 主动补发一次旁路血量给客户端（不受 20t 限频） |

旁路值本身还会写进玩家 PersistentData（`StarSwordRealHealth`，[PlayerDefense#saveRealHealth](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/PlayerDefense.java)），
`PlayerEvent.Clone` 时手动拷贝。

---

## 7. 死亡语义解耦（核心）

### 7.1 问题：原版死亡链的"输入"可以被替换

```
getHealth() <= 0  →  isDeadOrDying()  →  tickDeath()  →  deathTime++
       ↑
   外部实现可以整体替换这一环
```

如果只在 `deathTime` 已经被推进之后每 tick 复位，就变成**两个写者的拉锯**：日志里表现为
`deathTime` 恒为 1、模型立正、背包打不开——我们赢在 tick 边界，输在渲染帧。

### 7.2 解法：把判定从链上摘出来

`HealthJudgement`（[HealthJudgement.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/authority/HealthJudgement.java)）
提供两条谓词：

| 谓词 | 语义 | 使用者 |
|---|---|---|
| `isDeathBlocked(self)` | 受保护 **或** 有有效权威血量 → 我们"有意见" | `isDeadOrDying` / `tickDeath` / `die` 三个拦截点 |
| `isDead(self)` | 有意见时**一律 `false`（没死）**；否则按权威血量 `<= 0` 判 | 同上 |

要点：

- **绝不调用 `LivingEntity.isDeadOrDying()`**（可能已被我们重定向，会无限递归）；`HealthAuthority.read`
  走字段直读，不经过 `getHealth()`。
- 只对**玩家**持有意见（`self instanceof Player`），普通生物的死亡流程完全不受影响。
- **Never throws**，异常一律返回"没死"（一次偶发异常不该把实体判死）。

### 7.3 三个拦截点

| 方法 | 落点 | 行为 |
|---|---|---|
| `isDeadOrDying()` | agent `BODY` 替换 + mixin HEAD cancel（[LivingEntityMixin#isDeadOrDying](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/LivingEntityMixin.java)） | 委托 `HealthJudgement.isDead`；于是 `LivingEntity.tick()` 里的 `if (isDeadOrDying()) tickDeath();` 根本不执行 |
| `tickDeath()` | mixin HEAD cancel（[LivingEntityMixin#tickDeath](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/LivingEntityMixin.java)）+ LocalPlayer 同名注入 | 取消后**立刻** `PlayerDefense.forceRevive`，清掉前几 tick 已累积的死亡状态 |
| `die(DamageSource)` | LivingEntity / Player / ServerPlayer / LocalPlayer 四处（`ServerPlayer.die` 不调 super，必须单独注入） | 只在**绕过 `hurt`**时取消（看调用栈里有没有 `hurt`/`m_6469_`）；正常伤害管道的死亡放行 |

### 7.4 配套：字段级复位与副作用补偿

| 机制 | 落点 | 说明 |
|---|---|---|
| `dead` 标志复位 | `tick` HEAD | `die()` 一旦把 `LivingEntity.dead` 置 true，后续 `die()` 会因 `!dead` 直接跳过；每 tick 清掉 |
| `deathTime/hurtTime/hurtDuration` 清零 | `PlayerDefense.clearDeathFieldsEveryTick` + 客户端 `clientRecoverDeathStateIfNeeded` | 每 tick 执行，**日志是 40t 限频**（两者是分开的，别把限频当成行为限频） |
| `hurt` 取消 | `hurt` HEAD cancel（[LivingEntityMixin#hurtHead](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/LivingEntityMixin.java)） | 受保护玩家直接返回 false（不受伤），副作用是"反击之符"从这里触发（默认关闭） |
| 移除语义 | `Entity.remove` / `setRemoved` HEAD cancel + `isRemoved` RETURN 压制（[EntityMixin.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/EntityMixin.java)、[EntityIsRemovedMixin.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/EntityIsRemovedMixin.java)） | 血量 > 0 时，白名单外的 `removalReason`（KILLED/DISCARDED/未知）一律还原为 `null` |
| 死亡掉落 | `dropAllDeathLoot` HEAD cancel + `LOOT_DROPPED` 单次标记 | 受保护玩家不洒落背包（防缴械）；星辉剑目标则保证"只掉一次" |
| 死亡副作用 | `DeathWatchdog`（[DeathWatchdog.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/DeathWatchdog.java)） | `LivingDeathEvent` 一旦 post 就无法撤销，已通知出去的世界要补偿 → 做一次**伪重生**（清死亡标志、着火、窒息、KILLED 理由，恢复权威血量） |
| 死亡屏 | 服务端丢 `ClientboundPlayerCombatKillPacket` + 客户端取消该包处理 | 死亡屏是**服务端发击杀包**才弹的，所以服务端不判死 = 永不弹屏 |

### 7.5 退役（RETIRED）：别把玩家永远按在"没死"上

`REAL_HEALTH` 记录存在 ≠ 记录权威。保护到期时保留记录但标记 `RETIRED`
（[PlayerDefense#onProtectionExpired](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/PlayerDefense.java)），
`HealthAuthority.isAuthoritative` 会把退役值排除。否则退役值会无限期压住死亡判定与写入，
表现为"血量 0 却不死、`deathTime` 冻结"。

---

## 8. 保护范围的门控：什么算"受保护玩家"

- **服务端**：`SwordGuard.isProtected(player)` = 背包（主背包/护甲/副手）里有星辉剑；
  剑离开后仍有 `GRACE_TICKS = 400`（20 秒）宽限期，期间找回即永久续期。
- **客户端**：不依赖本地物品栏（登录包与物品栏同步包之间有 empty 窗口），改读服务端广播的
  `SyncProtectedStatePacket` 缓存（[ProtectedState.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/ProtectedState.java)）。
- **方向 B（未知即暂保）已被推翻，现默认 fail-open**：客户端尚未收到权威状态时按**不受保护**处理
  （回原版行为），避免把任意未知 UUID 当成受保护对象——旧行为在多人下会让客户端对远端玩家执行整套
  防御，LAN 同 JVM 时还会把客户端写入污染到服务端权威表。登录空窗只保留一次性的"非法读数显示兜底"
  （`PlayerDefense#forceGetHealth` 的客户端分支），不建立权威、不锁属性。
  只有单机对抗测试需要复现旧语义时才加 `-Dstar_sword.client.failClosedProtection=true`；
  收到 `protected=false` 后仍由 `clearClientProtectionArtifacts` 清理临时保护残留，之后不再介入。
  细节与 P0-3 的取舍见 [`multiplayer-fix-notes.md`](multiplayer-fix-notes.md) §一。

三类"额外接管"都挂在保护态之上：

| 机制 | 触发 | 作用 |
|---|---|---|
| `VanillaStateLock` | 受保护 | 把血量/护甲/饱食度/饱和度钉在原版满值（默认 `scope=client`），并让写侧进入"硬拒非本模组写入" |
| `ForeignChannelGuard` | 命中未知浮点通道 | 观测/中和对手用私有通道表达的状态（白名单：血量键、吸收键） |
| `AttributeGuard` | 受保护 | 记录 `MAX_HEALTH` 基线并检测变化（`baseValue` + `modifier` 都看），默认只告警不回滚 |

---

## 9. 每 tick 的服务端流水线

`PlayerDefense.serverTick`（[PlayerDefense#serverTick](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/PlayerDefense.java)），
同一 tick 内幂等（`LAST_GUARD_TICK`）：

```
1. 不受保护 → onProtectionExpired，直接返回
2. RETIRED.remove(id)                        // 重新进入防御态，恢复权威性
3. clearDeathFieldsEveryTick(player)          // dead/deathTime/hurtTime 清零
4. REAL_HEALTH[id] = 20（BYPASS_HEALTH）      // 唯一权威来源，不读原版血量回填
5. forceWriteVanillaHealth(player)            // 写回 DATA_HEALTH_ID
6. VanillaStateLock.applyOn / flushRejectedWrites
7. ForeignChannelGuard.neutralize(player)     // 私有通道按值中和
8. AttributeGuard.check(player)
9. ensureAbsorptionSanitized(player)          // 吸收量通道装净化代理
10. tickReadHealth(player)                    // 读取侧自检（判定是否被整体替换）
11. syncToClient(stored)                      // 20t 限频补发旁路值
12. removalReason 白名单校验 → 还原 null
13. 锁定窗口内每 tick 覆盖；窗口结束还原 invulnerable
```

---

## 10. 运行时自愈与可观测性

| 机制 | 文件 | 作用 |
|---|---|---|
| 方法层心跳 | [MethodLayerState.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/MethodLayerState.java) | 两条独立计数（事件侧 tick 自增 / agent 侧 `getHealth` 调用数）判断"注入还在不在"；客户端没有服务端那套自检，靠它 |
| 注入对账 | `AgentHooks.describeInjectionState` | `声明 N 条 / 已应用 M 条 / 方法不存在 K 条`，缺哪条可见 |
| watchdog 重放 | [PocAgentBootstrap](../src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/PocAgentBootstrap.java) | 定时 retransform 目标类，被外部覆盖后可自愈；间隔由 `-Dstar_sword.poc.watchdog` 指定（**秒**，默认 `15`，`0` 关闭），对应 native 选项 `watchdog=15` |
| Mixin 注入自检 | [MixinProbe.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixinmon/MixinProbe.java) | 逐个检查 handler 是否真的合并进目标类（失败可见性） |
| 状态命令 | `/starsword agent status` | 打印上面这些 + 权威存储 + 同步键 + 实体完整性；**同时整段落 `logs/star_sword_mod_1785589476.log`**（前缀 `agent status |`） |
| 客户端埋点 | `clientStateBEGIN/END`、`hudHealthRead` | 成对采样"恢复前/恢复后"的 `health/raw/xxa/zza/attackAnim/swingTime/deathTime`；HUD 绘制前再取一次，判断"HUD 读的是不是我们接管的那条" |
| 统计 | [ReconcileStats.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/ReconcileStats.java) | `getHealth/writeGate/outgoing/observer` 四类热路径的窗口计数与耗时 |
| 契约探针（L0） | [ContractProbe.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/ContractProbe.java) · [ContractProbePolicy.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/ContractProbePolicy.java) | 白名单 21 项行为探针（默认 60s、只观测、沙箱同 tick 清理）；**分帧**：每 tick 只做预算内原子步（`contractprobe.budget` 默认 5ms）。判据/分帧状态机纯 JDK 可离线测。结果进 `契约探针(L0)` / `契约异常:` |
| 契约取证（L0） | [ContractProbeDump.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/ContractProbeDump.java) | **applied 优先**：请求 native `applydump=1` 用 `GetBytecodes` 落"当前已应用字节"；失败/未配置才回退基线并标 `source=baseline`（每项每小时一次，不影响判定） |
| L2 策略（干跑默认） | [ContractL2Policy.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/ContractL2Policy.java) | `contractl2=off|dryrun|block`（**默认 dryrun**）；评审表 + applied 来源 + 限次 + panic 的纯逻辑 |
| 加载期门 | [WatchdogGate.java](../agent/src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/WatchdogGate.java) | `repairGate(tick,lastTick)`：`tick>0` 且前进过才允许 retransform/redefine/reclaim；加载期只探测 |

---

## 10.1 契约探针与结果裁决的分工（L0 / L1）

两条线解决的是**不同问题**，不要互相替代：

| | L0 契约探针（`ContractProbe`） | L1 结果裁决（现有实现） |
|---|---|---|
| 回答 | "白名单里的原版方法，**语义**还是不是原版那一套" | "我们自己的权威值与真实值**是否一致**，被覆盖后能不能补回" |
| 判据 | 行为探针：字段直读写 X → 方法读回是否等于 X；沙箱 1 点伤害；`removalReason` 是否真被写入；玩家/名册只读自洽 | `RawState` 字段直读、权威血量、存在性账本、移除看门狗、E0–E6 |
| 频率 | 默认 **60s**（`-Dstar_sword.contractprobe=<ms>`，0=关），只在服务端且有玩家时跑 | 每 tick / 每 40t 窗口 |
| 副作用 | 只读 + 可丢弃沙箱实体（同 tick 清理，名字 `[contract-probe]`） | 只写我方权威/我方对象 |
| 结果 | `AgentStatus` 的 `契约探针(L0)` / `契约异常: …` + `FailureReason.SEMANTIC_REPLACED`；**只上报** | 写回权威值、还原 removalReason、恢复玩家列表等 |
| 不做什么 | 不处置（处置是 ⑧ 的 L2）、不写别人字段、不改别人类 | 不判"原版语义是否被替换"（它只看自己的账本） |

**L1 不做什么**（硬边界，别越界）：不写别人的字段、不改别人的类、不夺权。它只维护**我方**
权威（权威血量、存在性账本、移除看门狗）与**可观测性**（状态行/日志），
不替全局做警察（例如不监控非玩家实体的实体表、不遍历/删除别人的 transformer、
不按服务表做筛选）。

**为什么不能只留一条**：L1 能保证"我们说了算"（血量/死亡/移除的对外结果被纠正），
但如果对手把 `getHealth()` 换成常量、而我们的注入点恰好也被覆盖，L1 仍会"看起来一切正常"
（账本里数是对的）。L0 是唯一直接回答"原版契约还在不在"的那一层；反过来，L0 判出替换后
也只有 L1 能先把结果兜住，给 ⑧ 争取时间。

**取证**（`ContractProbeDump`）：任一项判 `SEMANTIC_REPLACED` 时，向 `logs/contract-dump/`
写一份人工分析索引，并请 agent 对目标类做一次 retransform，由既有 native `dumpdir` 落盘
（每项每小时最多一次；失败只记 `contract.dump ok=0 reason=…`，不影响判定）。
dump **不做自动比对**——自动比对/写回属于 ⑧。入口与限制见
[`jvmti-native.md` §5.12](jvmti-native.md#512-l0-契约探针的字节取证入口2026-12-12)。

**已知开销（真机实测 ⑦）**：首轮 166–196ms（实体注册 + 受伤事件链），稳态 5–15ms。
⑧ 起改为**分帧**：一轮拆成 9 个原子步（`sandbox.memory` → `items.health` → `items.hurt` →
`items.death` → `sandbox.memory.cleanup` → `items.player` → `items.roster` →
`sandbox.world` → `publish`），每 tick 只做预算内能装下的步（`contractprobe.budget`，默认 5ms），
单步打 `contract.probe.step step=… tookMs=… budget=…ms over=0/1`。跨 tick 的一致性选择是
**"一个原子步内部的探针在同一 tick 内开始并结束"**；内存沙箱跨 tick 存活但它不加入世界、
不参与 tick，只是载体。玩家全部下线/整轮超时 → `contract.probe.abort` 丢弃半轮、不 publish。

---

## 10.2 L2 的分工与边界

L2 把 L0 的"判定"变成"可干跑、可开启、可回滚、可验证"，但**默认不处置**。

| 角色 | 载体 | 做什么 | 不做什么 |
| --- | --- | --- | --- |
| 策略 | `helper/ContractL2Policy`（纯 JDK） | 读 `contractl2` 档位；按 §5.1 评审表决定 `eligible`；校验 applied 来源、reclaim 能力、限次、panic；生成计划行 | 不写字节、不调 agent、不做自动升级 |
| 判定输入 | `ContractProbe`（L0） | 只有 `SEMANTIC_REPLACED` 才进入计划；健康时给首批项做 applied 快照 | 不因为"可疑"就处置 |
| 执行 | `agent/StarSwordAgent`（`mode=bridge` 的 watchdog 线程） | 只在 `block` 且策略 `eligible=true` 时，经 reclaim 环境写回 `GuardTransformer` 缓存的整类字节 | 不遍历/删除别人的 transformer、不改别人的类、不碰血量通道类 |
| 生效验证 | `ContractProbe` 下一轮 | 重跑对应 L0 项：OK → `contract.l2 effective after=N probe(s)`；否则 `ineffective` + **立即停用该类** | 不把"没抛异常"当成功；不重复瞎试 |

**两级开关与默认值**

- `contractl2=off|dryrun|block`，**默认 `dryrun`**：`dryrun` 只写
  `contract.l2 plan item=… class=… method=… source=applied|baseline bytelen=… action=ROLLBACK eligible=…`
  与一行 `contract.l2 evidence item=… detail=<L0 raw 读数> dumpdir=…`，**不写回任何字节**；
- `off` 是 panic：本次运行不再出现任何 plan/rollback；系统属性改动即时生效；
- 评审表首批只接 `getHealth` / `isDeadOrDying`；`die`、`Player.*`、`actuallyHurt`、
  `setHealth`/`hurt`（首批不接）、`PlayerList`/`Level`/`SectionManager`/`EntityLookup`
  一律 `eligible=false` 并把原因写进计划行；
- **applied 硬约束**：`source=baseline` 的计划永远 `eligible=false`（`no-applied-bytes`）；
  L2 的 `before` 指纹只来自"健康时"的 applied 快照——被替换之后 dump 到的是对手的字节；
- **限次**：每类每小时默认 2 次（`contractl2.maxperclass`）；同一项连续 3 次 ineffective
  本会话停用；**第一次 ineffective 即停止该类**（比"连续 3 次"更保守，避免与 attacker 反复赛跑）；
- **reclaim 不可用**：记 `contract.l2 EXHAUSTED reason=noReclaim action=escalateL1`，不假装执行。

**干跑→执行的门**：必须先有"连续 ≥3 轮干跑、覆盖 ≥2 个项、无误报"的证据，才允许把默认值
从 `dryrun` 改成 `block`。本任务**没有**改默认值；门的证据在
`_research/04-证据/logs/2026-12-12-真机-⑧补验.md`（2 项 × 4 轮，全部 `source=applied`）。

## 10.3 exitblock：JVM 退出调用（默认只记录）

`exitblock=off|log|block`，**默认 `log`**（`scan` 已删除，旧值兼容为 `log` 并写 `policy.diff reason=deprecated-scan`；`block` 仅显式 override）。它和 L0/L1/L2 是**不同维度**：L2 处理"原版契约被替换"，
exitblock 处理"第三方模组要退出整个 JVM"。

| 档位 | 行为 | 用户可见性 |
| --- | --- | --- |
| `log`（默认） | 调用点改写成桥接；桥接记录命中后**照常执行**原 `System.exit`/`Runtime.halt` | `exitblock.hit class=… method=… call=… arg=const|var value=…`；状态行 `exitblock: log(…)` |
| `block` | 记录 WARN 后**不执行**原退出，返回默认值 | `exitblock.blocked …（已中和，未退出 JVM）`；状态行含拦截次数 |
| `off`（panic） | 不注册变换器；运行期改属性也会让桥接立即放行 | `exitblock: off（…改写 0 类）` |

- **作用面**：只处理启动 classpath 之外的模组类；MC/Forge/JDK 一个字节都不改。
- **只改三条调用**：`System.exit`、`Runtime.halt`（可选 `ProcessHandle.destroy*`）；
  不含 `ProcessBuilder`/`Runtime.exec`，不做方法体掏空。
- **fail-open**：快筛未命中/解析失败/结构校验不通过/桥接不可见 → 放弃改写并记日志。
- **关服安全是硬前提**：`block` 发布前必须真机验证"正常 stop 服务器"成功；
  客户端正常退出同样要在有客户端的环境补验。
- 详细证据：`_research/04-证据/logs/2026-12-12-真机-⑨exitblock.md`。

---

## 10.4 L3：不实现（C，2026-12-13）

L3（写回"原版 + 我方"整类字节）**不实现**，状态行固定为
`l3: unavailable(reason=no-baseline)`。原因不是"没时间"，而是任务 0 的硬约束判定
方案 A/B 不可行：

- 构建期能从 SRG 产物生成"原版 + 我方注入"整类基线（可复现、9 条注入、结构不变）；
- 但真实运行期类先经过 Mixin，目标类会多出 `handler$…` 方法；
- JVMTI `RedefineClasses` 禁止删除方法，真实试写报
  `UnsupportedOperationException: class redefinition failed: attempted to delete a method`；
- 同一份运行期 dump 套用我方注入（结构不变）再 redefine 则成功——能用的只有
  **运行期 applied 字节**，那是 L2，不是 L3。

因此**不保留 L3 开关/门二状态机/空壳档位**；门一 `ReclaimUnlock` 仍保留（已有回归），
但**不接任何执行动作**；L2 的开关是 `contractl2`，与它无关。
替代组合：**L2 回滚（运行期 applied 字节）+ S3′ 可逆隔离 + attachguard**。
完整证据、试写输出与复现命令见 [`l3-decision.md`](l3-decision.md)。

---

## 11. 已知边界与坑（写在这里避免重复踩）

1. **id 数值化白名单不可靠**：Forge 的 `defineId` 池按继承链单调递增，任何模组多定义几个同步项就会
   把后续 id 整体位移（历史实测值：血量键 = 14、吸收键 = 41，**勿当常量**）。白名单的键应该是 **`EntityDataAccessor` 对象身份**
   （`slotAccessor == healthKey`），不是 `getId()` 的数值。
2. **"非法值净化成 0" = 写成死亡**：读写两侧都刻意避免（读侧回退 `lastGood`，写侧保持当前值）。
3. **`scanAndZeroFields` 这类"全字段清零"会误伤**：它按"类型 + 值域"一刀切，连 `Entity.id` 也会清成 0，
   造成 UUID 冲突与实体吊死（历史事故）。字段操作应走白名单。
4. **限频只管日志，不管行为**：`clientRecoverDeathStateIfNeeded` 的 40t 是 `ModLog.defenseThrottled` 的键，
   恢复动作每 tick 都执行。改这里之前先确认限定的是哪一层。
5. **恢复时机可能晚于消费者**：客户端恢复挂在 `ClientTickEvent.END`，而 `LivingEntity.aiStep`
   在原版 `isImmobile()` 分支里会清 `xxa/zza`（WASD 失电）、`Player.serverAiStep` 才调 `updateSwingTime`
   （挥剑动画）。日志里 `clientStateBEGIN` 只是"对手刚写完"的瞬时值，判断"我们有没有修"要看 `END`。
6. **`deathTime` 不控制移动**：原版全文只有 5 处引用它（声明 / `tickDeath` 递增 / 20t 后移除 / 存档读写），
   没有任何一处用它门控移动或挥剑。修它可以消掉死亡动画残留，但**不能解释"走不动"**。
7. **发包侧只覆盖 `Connection.send`**：直接 `channel.writeAndFlush`、或把包塞进
   `ClientboundBundlePacket` 内层，都会绕过 `OutgoingFilter`。
8. **重映射（reobf）是发布硬前提**：本仓库的 jar 必须重映射到 SRG 才能在生产端加载；
   离线打包时用 `tools/Reobf.java`（含 `BAD_REMAP` / `BAD_LAMBDA` 校验，覆盖 JDK 成员被误映射、
   lambda 的 SAM 名漏映射这两类"只有真机启动才暴露"的错误）。

---

## 12. 关键文件索引

| 文件 | 职责 |
|---|---|
| [hijack/PlayerDefense.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/PlayerDefense.java) | 中枢：旁路存储、读写裁决、每 tick 维护、存档/客户端恢复 |
| [hijack/authority/HealthAuthority.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/authority/HealthAuthority.java) | 血量语义单一出口（`read/renderRead/renderWrite/write`） |
| [hijack/authority/HealthJudgement.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/authority/HealthJudgement.java) | 死亡判定唯一权威 |
| [hijack/authority/AuthorityHealthStore.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/authority/AuthorityHealthStore.java) | 权威血量存储（堆外 + `Map` 适配） |
| [hijack/authority/HealthDataItemInstaller.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/authority/HealthDataItemInstaller.java) | 数据项代理安装/还原 + 同步项清单与血量键自检 |
| [hijack/authority/HealthDataItemProxy.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/hijack/authority/HealthDataItemProxy.java) | 读/写/发包三处收口 |
| [helper/HealthReadPolicy.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/HealthReadPolicy.java) · [HealthWritePolicy.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/HealthWritePolicy.java) | 纯策略，可离线验证 |
| [helper/RawState.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/RawState.java) | 字段直读/直写，绕过一切 getter |
| [helper/OutgoingFilter.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/OutgoingFilter.java) | 发包侧改写/丢包 |
| [mixin/LivingEntityMixin.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/LivingEntityMixin.java) · [SynchedEntityDataMixin.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/SynchedEntityDataMixin.java) · [ClientPacketListenerMixin.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/mixin/ClientPacketListenerMixin.java) | 编译期注入点 |
| [agent/AgentHooks.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/AgentHooks.java) | 运行期注入的桥接层（无游戏逻辑，只问"要不要覆盖、覆盖成什么"） |
| [helper/SwordGuard.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/SwordGuard.java) · [ProtectedState.java](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/ProtectedState.java) | 保护范围门控与跨端同步 |


---

## 13. 死亡页反击与事件重注册的边界（2026-12-14）

### 13.1 取消礼让（A1）

- `deathtrap.yield` **默认 `off`**：关闭动作只受 ≤1 次/秒限频，**永不因为“关得太多”而停手**；
  旧“关闭 ≥3 次切 `AnomalyNoticeScreen`、不再抢屏”的路径只在显式 `yield=on` 时保留（回滚用）。
- 日志：`deathtrap.close count=N reason=normal|rate-limited class=... hp=... detected=...`。
  限频只表示“这一 tick 不关”，下一秒继续关；`detected/closes` 持续增长。
- 判据不变：`screen instanceof DeathScreen && 本地权威血量 > 0`。

### 13.2 归因与反击（A2/A3）

- 在 `Minecraft.setScreen` HEAD 抓栈，取第一个 **CodeSource 属于模组 jar** 的帧；
  平台帧（JDK/MC/Forge/ModLauncher/Mixin/LWJGL/Netty…）与我方帧一律跳过。
- 只有平台帧 ⇒ `deathtrap.trigger unknown`，**只上报、不打空**；绝不“无归属就乱打”。
- `deathtrap.counter` 默认 `report`：先收集归因，不写字节；`hollow` 才走
  `DispatchEngine.enqueueForClasses(单类)`。
- 硬护栏：目标必须是第三方模组 jar、必须 `modifiable`、每会话 ≤8 类、每类 ≤1 次；
  拒绝记 `deathtrap.counter.refuse reason=platform|self|unmodifiable|budget-class|budget-classes|unknown`。

### 13.3 事件重注册（B4）的边界

- native 每 2s 读一次 `IEventBus.getListenerCount()`；少于发布时的预期值就调用
  `register(listener)`，并记 `events.restored`。
- **如果我们的监听器类本身被掏空**，`register` 仍是 no-op；这时计数不会回到预期，
  native 记 `events.restore.noop` 并持续报警。**这不是恢复成功**，不要把它当成“事件通道已修复”。
- 若总线类/方法被替换到读不到计数，native 记 `nativecmd.rereg reason=no-count` 并跳过，
  不猜测、不重复注册（避免监听器重复触发）。

### 13.4 回滚语义

- 死亡页归因/反击只对**当前进程**生效；重启进程即恢复默认（`report`、无 hollow 缓存）。
- native 的 restore 缓存只在内存；进程退出即失效，与“重启即撤销”一致。

---

## 14. A2：假死亡屏判定/关屏下沉 native（2026-12-14）

### 14.1 数据流（native 可用时）

```text
Minecraft.setScreen(screen) 入口
  └─ JVMTI MethodEntry（只对 Render thread 开启）
       ├─ GetLocalObject(slot=1) 取 screen
       ├─ IsAssignableFrom(runtime, DeathScreen) —— 沿父类链，不认具体子类
       ├─ 读 NativeDeathScreenBridge.AUTHORITY_HEALTH（float，NaN = 不可用）
       ├─ 命中：removed() → 写 Minecraft.screen=null → grabMouse() → ForceEarlyReturnVoid
       └─ 未命中/血量<=0/NaN：fail-open，原方法照常执行
```

- 命中时**不调用 `Minecraft.setScreen`**，只写字段并短路原方法；因此不会与 Java 侧形成递归。
- native 武装成功会写 `config/star_sword/.deathtrap-native`（`pid/armed/path=native`）；
  `agent status` 的 `deathtrap:` 行据此显示 `guard=native`。
- 没有 DLL / CFLH 注入失败 / 目标类未加载 / 缺少 `can_access_local_variables` 或
  `can_force_early_return` 时显示 `guard=java-fallback`，由 `FakeDeathScreenGuard` 的 tick 关屏。
- **Java fallback 的已知弱点**：若对手用 `intercept_all_return` 之类手段把 Java 守卫整段
  短路，fallback 可能失效；此时 native 路径才是最后一道（前提是 native 已武装）。
- 双关防护：native 命中后 `screen` 已为 null，Java tick 看不到 `DeathScreen`；
  native 未命中时 Java tick 才关屏。两者不会对同一帧关两次。

### 14.2 配置（`PROTOCOL.md` §4.16）

默认值面向 Minecraft；纯 JVM 夹具通过同名选项覆盖类名/签名/字段名。
`deathtrapsig` / `deathtrapscreendesc` / `deathtrapmousedesc` 里的 `#` 会被还原成 `;`
（options 顶层以 `,`/`;` 分隔，无法直接传 JNI 描述符）。

### 14.3 边界

- 只读局部变量拿 `Screen`，不注入字节码、不改原方法体；
- MethodEntry 仅对配置线程开启（默认 `Render thread`），不对全 JVM 开启；
- 血量发布值来自 `NativeDeathScreenBridge`，它在客户端 tick 更新；读到 NaN 一律 fail-open。
## 11. 2.6.0：假死屏判据矩阵与 5 检查点

| 输入 | 快速命中 | 行为判据 | 结果 |
|---|---|---|---|
| `DeathScreen`（含子类）+ hp>0 | 是 | - | trap，入口拦 + tick 关 |
| `DeathScreen` + hp≤0/NaN | 否 | - | 放行；NaN 记 `deathtrap.hp-invalid` |
| 基类 Screen + 三项≥2 + 60tick≥3 | 否 | 是 | trap |
| 基类 Screen + 三项≥2 + 重复不足 | 否 | 是 | 只记录，不关 |
| TitleScreen / 背包 / 暂停 / 聊天 | 否 | 否 | 零误伤 |
| 我方屏（包前缀） | 否 | 排除 | 零误伤 |
| 原版必要屏 | 否 | 排除 | 零误伤 |

5 检查点（按顺序，缺哪行=断在哪）：

| 缺哪行 | 断在哪 | 先看 |
|---|---|---|
| `hotkey.proc` | 键盘事件没到我们 | KeyboardHandlerKeyMixin / MixinProbe |
| `hotkey.detect` | 组合键没匹配 | `deathtrap.panic.key` + InputConstants |
| `hotkey.write` | hardClose 没执行 | ClientScreenBypass |
| `nativecmd.consume` | native 命令没消费 | nativecmd 目录/PID |
| `deathtrap.panic` | 计数/日志没落 | FakeDeathScreenGuard.notePanic |

`agent status` 输出：`hotkey: hotkey=alive|dead missing=... proc=.. detect=..`。
