# 攻击开关：2.3.12 → 2.3.18（含 2.3.25 修订）14 个组合问题的修法

> 适用版本：2.3.12 → 2.3.18（含 2.3.25 修订） · 最后核对：2026-12-14（2.6.3 核对）

这 14 条都是"单个开关看起来能用、组合起来互相打架"的问题。下面每条给出：现象 → 修法 → 落点。

## 1. A14 setHealth 只能关层 1，层 2 无开关

**现象**：三层是"依次尝试"，层 1 关掉后层 2 几乎必成功，于是既没法"只用 setHealth"（温和写入），
也没法"只写同步数据键"。

**修法**：新增 `attack_write_layer`（面板三选一，`-Dstar_sword.attack.writeLayer=auto|synced|sethealth`）。

| 取值 | 行为 |
|---|---|
| `auto`（默认） | 字段路径 → 同步数据键 → setHealth，原行为 |
| `synced` | 只写同步数据键；拿不到键就**失败**，不回退（否则没有意义） |
| `sethealth` | 只调 `setHealth`，让模组自己的限伤/钩子生效 |

落点：`AttackOptions.WriteLayer`、`ReflectionHelper#setHealthDirectly(target, value, layer)`、
`AttackHealthWriter#write` 按 `actor` 取层。

## 2. A26 影子写入 ↔ A14 混在一起

**现象**：`enabled() = setHealth || shadowWrite`，只开影子写入就把血直写了，`MAX_HEALTH` 也被归零
（不可逆）。

**修法**：拆成两个判断——`writeEnabled()`（父，写不写）与 `shadowEnabled()`（子，写的时候要不要连带写
影子字段）。`zeroMaxHealth` **只认** `writeEnabled()`；影子写入不再具备触发能力。

落点：`AttackHealthWriter#writeEnabled/#shadowEnabled/#zeroMaxHealth`。

## 3. A17 清场移除闸门是"或"，关掉关不掉

**现象**：`remove = 移除模式 || clearRemove || clearHard`，于是关掉「清场移除」仍然会摘实体——
只要「硬摘除」开着就够。

**修法**：`clearRemove` 做总闸，子项只决定"走哪一档"：

```java
boolean remove = clearRemove && (modeHard || clearHard);
boolean bypassRemove = remove && (modeHard || clearHard);
```

落点：`StarSwordAttack#area`、`EntitySearchHelper#clearMobsInRadius`、`KillLockProfile#wantsRemove`。

> 这条覆盖了 2.3.11 里"父关子仍生效"的写法：清场移除是**能力总闸**，不是并列项。

## 4. A15 getHealth ↔ A9 反射清零互相破坏

**现象**：清零链不在内部读保护里，`getHealth()` 被折算后血量字段判据失效 → 字段清扫把真实血量扫成 0，
并触发 `HealthFieldResolver` 的 5 秒负缓存。

**修法**：整条链在 `AttackReadSide.internal(...)` 里执行（内部读不劫持，拿到真实读数）。

落点：`ZeroingChain#apply` / `#zeroChannels`。

## 5. A15 getHealth ↔ A26 影子检测基准被劫持

**现象**：影子检测以 `getHealth()` 为基准，劫持后基准恒 0 → 所有"恒定 0"的字段被判成影子字段并写入。

**修法**：采样与影子写入都包在 `AttackReadSide.internal(...)` 里，基准始终是真实血量。

落点：`AttackHealthWriter#write` 里两处 `AttackReadSide.internal`。

## 6. A9 总闸与「反射之符」是与关系

**现象**：只开总闸，左键不清零（还要求玩家级反射之符），面板显示"开"但行为没变。

**修法**：**总闸开即生效**——`zeroingRequested = allowZeroing && (反射之符 || 反射清零总闸)`。
（另一种"把符提升为玩家级再选择"没有采用：总闸本来就是"这套能力存在与否"的裁决，让它立即生效语义更直。）

落点：`KillHelper#executeFullAttack` 的 `zeroingRequested`。

## 7. A9 与 A14 重叠：关掉清扫后退化成"只写血"

**修法**：新增 `attack_zeroing_mode`（三选一）：

| 取值 | 含义 |
|---|---|
| 0 写血+清通道 | 默认，原行为 |
| 1 只写血量 | 链里不碰通道 |
| 2 只清通道 | 不写血量，与直写开关彻底分开 |

落点：`AttackOptions.ZeroingMode`、`ZeroingChain#apply/#zeroChannels`。

## 8. A2 ↔ A7：归属玩家离线时死亡锁永不重放

**现象**：重放要求 `owner != null`，玩家一离线，他的锁就停在那里（还占着 TTL 配额）。

**修法**：只有"归属玩家**在线**且把死亡锁关了"才释放/不重放；离线时按加锁时的
`KillLockProfile` 记录继续重放（含"是否用全部伤害类型""要不要移除"）。

落点：`KillHelper#isOwnerOnline`、`enforceDeathLocks`、`enforceLockedTarget`、`KillLockProfile#wantsRemove`。

## 9. A15 累计值的生命周期

**现象**：累计份额只有停服才清；关开关不清、目标死亡/重生不清 → 再打开时"以为没挨打"却读数已 0。

**修法**：
* 关掉 `attack_get_health` 时 `ModifyHpDamageChannel.resetAll()`（清所有累计）；
* `applyRead` 发现真实血量 `<= 0`（目标已死/正在死亡）就清掉该目标的累计。

落点：`AttackOptions#setGetHealthEnabled`、`ModifyHpDamageChannel#applyRead`。

## 10. 当前血量 / 血量上限彻底拆开（2.3.13）

**现象**：`setHealthValue` 只有 `-D` 能改，且"归零上限"跟着直写开关一起执行——想留 1 滴血
结果把上限也归零了（不可逆）。

**修法**：两项能力各自一个开关 + 一个数值，控制面可直接输入：

| 能力 | 开关 | 数值项 | 写入方法 |
|---|---|---|---|
| 当前血量 | `attack_set_health`（按玩家） | `attack_set_health_value`（0–2048，默认 0） | `ReflectionHelper#setHealthDirectly(..., layer)` |
| 血量上限 | `attack_max_health`（按玩家） | `attack_max_health_value`（0–2048，默认 0） | `ReflectionHelper#setMaxHealthDirectly` |

* 两者互不触发：只开上限不会写当前血量，只写当前血量也不会碰上限。
* 数值项在面板里是**文本输入**（点击输入框 → 键入 → Enter 提交，Esc 取消），
  因为 0–2048 的滑杆每像素好几滴血，根本调不准；0–512 那类仍是滑杆。
* 数值按玩家保存（玩家 NBT `StarSwordMechanic.attack_set_health_value` / `...max_health_value`）。

**"任意控制当前血量"的前提**：写层用 `auto`（默认）时会先走字节码字段、再同步键，绕过模组的
`setHealth` 限伤；只有把写层设成"只调 setHealth"时才会受目标模组限伤影响。

## 11. 「移除模式」（Shift+C）与「硬摘除」并入清场组（2.3.14）

**问题**：防御组里还挂着一个 `remove_mode`（"清场时直接摘除实体（同 Shift+C）"），
它和清场组的 `attack_clear_remove` / `attack_clear_hard_remove` 语义重复，玩家看不出该开哪个。

**修法**：清场只保留两件事——

| 开关 | 回答的问题 |
|---|---|
| `attack_clear_remove` | **摘不摘**（关掉只把血量打到 0） |
| `attack_remove_depth` | **怎么摘**：0 `VANILLA`（普通 remove）/ 1 `LIST`（清列表，字段级身份清扫） |

删掉 `remove_mode` 与 `attack_clear_hard_remove` 两个面板项。旧存档迁移：
登录时若 `StarSwordRemoveMode` 或 `StarSwordMechanic.attack_clear_hard_remove` 为真，
且还没有显式设过深度 → 自动写成「**清场移除 = 开、移除深度 = LIST**」，行为不变。

> **口径变化（2.3.25）**：本节的两档取代 2.3.14 的三档（0 普通 / 1 hardRemove / 2 清列表）。
> 旧编码 1、2 与 `hardRemove` 字符串现在都映射到 `LIST`，旧存档不会失效，只是"1"和"2"等价；
> 完整兼容说明见 `helper/RemoveDepth` 的类注释。

## 12. 全部开关说明重写（2.3.14）

原来的说明混着"同 Shift+Z""与 X 取与"这类历史包袱，看不出**开它会怎样、关它又会怎样**。
现在每条统一成"做什么 + 关键后果"，例如：

| 开关 | 新说明 |
|---|---|
| 清场移除 | 总开关：开才摘实体；关掉只把血量打到 0 |
| 移除深度 | 摘除方式：普通remove / 清列表（后者不调任何 remove 方法，更强也更险） |
| 写入血量值 | 目标当前血量写成这个数：0=判死，可键入 0–2048 |
| 无差别清扫 | 按值清扫 0<v≤2048 的同步项与字段；会误伤其它模组状态 |
| 射线距离校验 | 服务端自己量距离，拒绝超出 80 格的「点名」 |

面板底部提示也改成："左键开关 · 数值拖动/点击输入 · Esc 关闭"。

## 13. 星辉伤害总开关 + 伤害值（2.3.17）

**问题**：`hurt(star_sword_absolute, Float.MAX_VALUE)` 是写死的、无开关——即使其它开关全关，左键/投射物/清场
仍然各打一次满额伤害。于是"只想做一次 set 写入"做不到。

**修法**：新增两项（都在「攻击」页，按玩家）：

| 项 | 作用 | 默认 |
|---|---|---|
| `attack_star_damage` | 伤害管道总开关；关掉后 `hurt()` 完全不调用 | 关 |
| `attack_star_damage_value` | `0` = 满额（沿用 `Float.MAX_VALUE`）；`1..512` = 固定伤害 | 0 |

落点：`KillHelper#applyStarDamage` 是唯一出口，四处调用点（`executeFullAttack` /
`executeReflectionKill` / `processScheduledKills` / `enforceLockedTarget`）全部改走它。

### 要"只保留 set 写入"，这样配置

1. `attack_star_damage` = 关（不再有任何 hurt 伤害）；
2. `attack_set_health` = 开，`attack_set_health_value` = 目标血量（0 = 判死）；
3. `attack_write_layer` 按需要选：`auto` 会走字段/同步键，`sethealth` 才是"只调 setHealth"；
4. 其余全部保持关：`attack_max_health` / `attack_shadow_write` / `attack_reflection_zeroing` /
   `attack_blind_zeroing` / `attack_get_health` / `attack_all_damage_types` / `attack_death_lock` /
   `attack_clear_*`。

此时**左键**那一下剩下的动作是：落一道纯视觉彩雷（`setVisualOnly`）→ 一次血量 set 写入 → 由原版
死亡流程接管。不消耗无敌帧、不触发对方模组的受击逻辑、不补刀、不清通道、不改上限。

> 注意：**不要用 Shift+左键 / Shift+右键** 做这件事——那两条走 `executeFullAttackWithHealthZero`，
> 在目标死亡后会主动补 `dropAllDeathLoot`（这是"归零血量"语义的一部分，属于额外干扰）。
> 普通左键不会补掉落，掉落仍由原版 `die()` 处理。

## 14. 剑本身的攻击力可调（2.3.18）

**问题**：`StarSwordItem#getDefaultAttributeModifiers` 里把 `ATTACK_DAMAGE` 写死成
`Double.POSITIVE_INFINITY`，近战伤害不可调、也不显示具体数值。

**修法**：新增 `attack_blade_damage`（「攻击」页，输入框，0–4096，默认 2048）。

* 物品属性只提供**默认值**（`AttackOptions#bladeDamageDefault()`），所有玩家共享；
* 每个玩家的实际值由 `helper/BladeDamage` 以**瞬态** `ATTACK_DAMAGE` modifier 补差额：
  `最终 = 玩家基础 1 + 默认值 + (本玩家配置 − 默认值)`；
* 只在**手持**星辉剑时挂，换手/收起立刻摘除，不污染其它武器；数值没变就不碰属性（避免每 tick 重算与同步包）；
* 瞬态 modifier 不写存档，所以每 tick 校准一次（`ModForgeEvents#onPlayerTick` 里一行调用）。

**顺带**：`attack_star_damage_value` 的上限从 512 抬到 **2048**，于是它和剑攻击力一样
走**输入框**（面板规则：`numMax ≥ 1024` 的数值项用文本输入，滑杆对这么大的区间精度不够）。
