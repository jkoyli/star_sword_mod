# 联机正确性修复说明（P0 第一批）

> 适用版本：2.2.15+（2026-12-14 复核仍与代码一致）
> E5/E6 后续见 defense-worklog §17–§19 与归档交接 §0.1（[`archive/handover-jvmti-native-2026-12-11.md`](archive/handover-jvmti-native-2026-12-11.md)）
> §五 复测点需 `-Dstar_sword.log=true`

本文件记录 2026-11 这轮“折中方案”的修复内容、保留的对抗能力、以及两个**默认关闭**开关的原因。
命令面板（`CommandExecutePacket` 的权限 4 后门）本轮**刻意未改**，后期单独处理。

## 一、这轮改了哪些（P0-1 / P0-2 / P0-3）

### P0-1 出站过滤不再误丢包（治幽灵实体）
- `OutgoingFilter` 的移除/击杀拦截从“按受保护丢包”改为默认 `legit-only`：
  只有 **目标仍受保护 + 有有效权威血量 + 不是合法移除/下线** 时才拦截。
- 合法移除的来源在服务端打标记：`PlayerDefense.markLegitimateRemoval(entityId)`
  （登出事件、allowed-removal 回调、换维度 Clone）。
- 血量改写收窄为**只改血量 accessor 那一项**；吸收量与其它模组的 FLOAT 通道不再被改成血量值。
- agent 只注入 `Connection.send(Packet, PacketSendListener)`（一参重载内部委派），每个包只过滤一次
  （旧实现两个重载都注入 → 双次过滤）。
- 击杀屏拦截仍由客户端本地完成，不再依赖“丢服务端包”。

### P0-2 客户端只干预本地玩家（治“互相看不到动作/血量”）
- 新增统一门控：`PlayerDefense.isAuthorityLocal(entity)`。
  - 服务端：所有实体都算本进程权威；
  - 客户端：只有本地玩家算。
- 所有“干预型”路径在 `SwordGuard.isProtected` 之上再加这道门控：
  `HealthJudgement`、`AgentHooks`（getHealth/isAlive/hurt/die/tickDeath/掉落/移除）、
  `LivingEntityMixin`、`EntityMixin`、`PlayerDefense`（读/写/移除/同步写回/状态锁）。
- 客户端上的**远端玩家**改为“只做显示性修正”：非法读数回退最大血量，不写数据项、不跑 tick 钩子、
  不取消死亡、不拒写。这样“别人客户端看得对”保留，破坏性干预去掉。

### P0-3 去掉“未知即保护” + 生命周期清理
- `ProtectedState.clientIsProtected` 未收到服务端状态时默认返回 **false**（fail-open）；
  登录空窗只保留一次性的“非法读数回显”兜底（`PlayerDefense.forceGetHealth` 客户端分支）。
- 登出：`SwordGuard.markLeaving` + `PlayerDefense.markLegitimateRemoval`，让退服瞬间的合法移除包放行。
- 登录/重生/Clone：`SwordGuard.clearLeaving` 复位；`loadRealHealth` 改为
  **只有登录时持剑（保护态）才恢复 NBT 权威记录** —— 保留“持剑重登仍无敌”，去掉“无剑重登复活权威”。
- 宽限期计时从 `level().getGameTime()` 改为服务端全局 tick（跨维度不再错乱）。
- `isLiveSessionPlayer` 同时要求 `playersByUUID` 与 `players` 列表都指向该实体（修 `respawn` 的
  `DISCARDED` 顺序误判，避免同 UUID 双实体）。
- 停机清空 `SwordGuard.STATES/LEAVING` 与合法移除标记。

### P0-4 权威状态按端隔离（治 LAN 同 JVM 污染）
- `AuthorityHealthStore` 新增**客户端显示缓存表**（`asClientMap()`）：
  - 服务端仍用原 `OffHeapFloatStore`（堆外 + XOR，防扫堆）；
  - 客户端只写普通 Map 的显示缓存，服务端代码永远读不到。
- `PlayerDefense` 的旁路血量访问改为 `healthMap(player)` 按实体所在端路由（约 20 处调用点）；
  `HealthAuthority` 新增 `isAuthoritative(LivingEntity)` 重载并在内部按端取表
  （`read`/`renderRead`/`renderWrite`/`write` 全部走端内表）。
- 客户端断开/退出服务器时清空显示缓存（`ModClientForgeEvents.onClientLoggingOut`），
  停机时 `AuthorityHealthStore.clearAll()` 两张表一起清。
- 效果：LAN 集成服里客户端写入不会再被服务端读到——未持剑的房主不会再被写入权威/装代理。

## 二、P1 功能问题（第二批）

### P1-5 血量镜像真正写回 `DATA_HEALTH_ID`
- 新增 `PlayerDefense.writeMirrorHealth(player, value)`：三参 `entityData.set(key, value, true)`（force 绕过
  等值短路）+ `SYNCED_WRITE_BYPASS`。
- `forceWriteVanillaHealth` / `acceptSyncedRealHealth` / `lockHealth` 全部改走它。
- **根因**：`getHealth()` 被 agent 覆盖成权威值后，`setHealth(v)` 的 `if (v != getHealth())` 与
  `SynchedEntityData.set` 的等值比较都会短路，旧实现因此永远写不进底层字段（正式环境 `raw=1.0`）。

### P1-6 `attack_set_health` 从清零链解耦
- `KillHelper.executeFullAttack` 里血量写入与血量上限改写改为**独立步骤**（各自开关控制），
  `ZeroingChain` 只负责清通道；与 `docs/attack-switch-fixes.md` §13 的“只开 set 就能写血”一致。

### P1-7 `HealthJudgement` 尊重读侧劫持
- `isDead` 的输入改为 `AttackReadSide.apply(self, HealthAuthority.read(self))`：可见血量与死亡判定
  同源，`attack_get_health` 才能真正驱动死亡（旧实现读原始表 → 永远无效）。

### P1-8 agent 存档注入点语义修正
- `Rules` 新增 `Kind.TAIL`（javassist `insertAfter`），`living.save` 从 HEAD 改为 TAIL 调用
  `AgentHooks.afterSave`；`beforeSave` 保留为兼容别名。
- 失败只降级这一条规则（不影响同类其它注入）；日志不再出现误导性的「写入=0.0 -> 20.0」。

## 三、P2 稳定性/安全（第三批）

### P2-9 协议版本与解码校验
- `ModMessages.PROTOCOL_VERSION` `"1"` → `"2"`（线格式变过就必须升版；旧实现因此出现“构建不一致
  仍能连上、解码错位 → 单个客户端瞬间断线”）。提供 `-Dstar_sword.protocol.lenient=true` 灰度开关（默认关）。
- `CommandPanelData` 编解码长度上限成对（128/64）+ 解码深度/节点夹取；`CommandTreeSyncPacket`
  根数量夹取；`LightningTintPacket` / `MechanicSnapshotPacket` 解码**读完包体**，避免剩余字节导致后续包错位；
  `MechanicSnapshotPacket` 未知 kind 直接停止解码（不再按 boolean 误读后续）。

### P2-10 客户端 Mixin 主线程化
- `ClientPacketListenerMixin.handlePlayerCombatKill` 先 `PacketUtils.ensureRunningOnSameThread`
  （netty 线程上会重排到主线程，`Connection` 吞 `RunningOnDifferentThreadException`，与原版一致）；
- `handleSetHealth` 从 HEAD 取消改为 `@At("TAIL")` 事后纠正（原版在主线程先完成标准应用）；
- 移除 netty 线程上的 `handleSetEntityData` 包级过滤，统一交给主线程 `SynchedEntityDataMixin.assignValues`；
  `MixinProbe` 期望同步更新。

### P2-12 HookLiveness 诊断修正
- `isAlive` 移出“静默告警”监控集：1.20.1 服务端主路径用 `isRemoved`/`isDeadOrDying` 更多，
  `isAlive` 调用少属正常（正式环境日志 `isAlive=+0(共9)` 不应当作注入丢失证据）；
- `describe()` 新增“未观测到调用（可能未注入/尚未进入窗口）”，与“静默失真”分开；
  注入是否生效仍以 `AgentStatus` 的注入对账为准。

**P2-11 命令面板权限：本轮刻意未改（按约定后期处理）。**

## 四、两个默认关闭的开关（保留能力，默认关）

| 系统属性 | 默认 | 作用 | 为什么默认关闭 |
|---|---|---|---|
| `-Dstar_sword.client.failClosedProtection` | `false` | 恢复旧“未知即保护”（客户端未收到状态时把玩家当受保护） | 旧行为在本地身份未标记时对**任意 UUID** 返回 true，客户端会对远端玩家实体执行整套防御（实测日志：房主客户端对 `RemotePlayer` 写血/换数据项）；LAN 集成服里客户端与服务端同 JVM，客户端写入会污染服务端权威表（实测：未持剑的房主被服务端装上血量代理）。默认关；只在单机对抗测试需要复现旧行为时打开。 |
| `-Dstar_sword.outbound.removalGuard` | `legit-only` | `legit-only`=只拦攻击性移除；`legacy`=旧“受保护就丢包”；`off`=不拦 | `legacy` 在发包层拿不到“移除原因”，无法区分“对手硬删”与“玩家正常退服”；多人环境必然吞掉合法移除包 → 幽灵实体（实测日志：退服后 `OutgoingFilter ... 丢弃实体移除包 ids=[190]`）。默认关；单机对抗测试可用 `legacy` 恢复旧止损，但**多人不要开**。 |

## 五、复测验证点

1. **幽灵**：成员（持剑）退服后，房主端 2 秒内实体消失；日志不再出现
   `OutgoingFilter ... 丢弃实体移除包`。
2. **房主显示**：房主端日志不再出现 `实体=RemotePlayer ... 血量数据项已换成代理项`；
   房主看成员走路/挥手/受伤正常。
3. **误保护**：LAN 下不再出现 `acceptSyncedRealHealth 玩家=jakbad`（未持剑的房主不能被写入权威）。
4. **保护仍生效**：房主攻击成员不掉血；成员攻击生物/被生物攻击行为符合配置。
5. **血量镜像**：客户端 `hudHealthRead raw=20.0`（不再是 1.0）；存档日志不再出现 `写入=0.0 -> 20.0`。
6. **攻击开关**：只开 `attack_set_health` 左键 → 出现 `AttackHealthWriter 直写当前血量` 且目标血量变化；
   只开 `attack_get_health` 攻击 → 目标进入死亡。
7. **协议**：两端版本不一致时应在进入服务器前明确拒绝（不再连上后随机断线）。
