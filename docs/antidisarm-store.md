# 防缴械 E 段：自有存储 + 槽 0 直写 + 取消 drop 源

> 适用版本：2.4.1 之后（E 段，2026-12-14；2.6.3 核对）· 状态：离线验收通过，**未真机**
> 涉及：`helper/AntiDisarm.java`、新增 `helper/AntiDisarmStore.java`、
> `event/ModForgeEvents.java`、新增 `mixin/PlayerDropMixin.java`、
> `tools/AntiDisarmStoreTest.java`、`tools/AntiDisarmRestoreTest.java`

## 1. 为什么改

旧实现把防缴械开关与剑备份写进玩家 `PersistentData`（`AntiDisarmEnabled` /
`StarSwordBackup`），每 tick 校验路径会读 NBT；回填走 `Inventory.add(...)` /
“挪到其它槽位 / 掉地再捡回”。这两点都不满足 E 段要求：

- 开关/备份属于**服务端自有状态**，不该混进玩家存档 NBT；
- 恢复必须**直写快捷栏第 0 格**，不能在恢复路径里出现 add/掉落/拾取；
- 被缴械时应在 `Player.drop` **源头取消**，而不是等物品掉出来再捡回。

## 2. 存储布局（`config/star_sword/antidisarm/`）

```text
config/star_sword/antidisarm/
  state.tsv              # 首行 "version 1"；随后每行 <uuid>\t<0|1>\t<updatedAtMs>
  backup/<uuid>.bin      # ItemStack 的 CompoundTag，NbtIo.write 的未压缩 NBT
```

- `state.tsv` **没有 pid 行**；读取时损坏行（字段数不对、UUID/0|1/时间戳非法）只记
  `antidisarm.store.state.skip line=… reason=…` 并跳过，绝不抛出。
- 写入一律 `tmp + Files.move(ATOMIC_MOVE)`；不支持原子移动时回退普通 REPLACE。
- `AntiDisarmStore` 只在加载/写盘时碰 NBT；`getEnabled` / `getBackup` 只读内存缓存。
  `AntiDisarm` 的每 tick 校验与恢复路径只走内存副本（`MEMORY_BACKUP`）。

## 3. 旧 NBT 一次性迁移（登录）

启动时不再读旧键；登录事件里的 `AntiDisarm.onLogin` 调 `migrateLegacy`：

1. 读 `getPersistentData()` 的 `AntiDisarmEnabled` / `StarSwordBackup`（**本类唯一允许
   读玩家持久化旧键的方法**）；
2. 备份先写 `AntiDisarmStore.putBackup`，开关再写 `setEnabled`；
3. 两步都成功 → `data.remove(...)` 删除两个旧键 → `flush()` → 记
   `antidisarm.migrate uuid=… enabled=… hasBackup=…`；
4. 任一步写失败 → **保留旧键**、记 `WARN antidisarm.migrate.fail …`，下次登录重试；
5. 幂等：键删掉后再调用直接返回 false。

迁移后玩家 NBT 不再出现这两个键；原版 Clone 也不再搬运它们（按 UUID 走自有存储）。

## 4. 槽 0 直写（恢复唯一入口）

`AntiDisarm.ensureInSlot0(ServerPlayer, ItemStack)`：

```java
Inventory inv = player.getInventory();
ItemStack old = inv.items.get(0);
inv.items.set(0, sword);
inv.selected = 0;
handleOccupiedSlot0(player, old);
inv.setChanged();
persistBackup(player, sword);
syncSlot(player, 0);
player.inventoryMenu.broadcastChanges();
```

- 恢复路径**不出现** `inv.add(...)`、`addToNonZeroSlots(...)`、`player.drop(...)`、
  `ItemEntity`、`pickup`；这些由 `AntiDisarmRestoreTest` 对方法体做源码断言。
- 槽 0 被普通物品占用：默认**覆盖**，日志 `antidisarm.slot0.overwrite item=<id>`；
  `-Dstar_sword.antidisarm.occupied=toss` 时才由 `handleOccupiedSlot0` 丢弃旧物
  （`player.drop(old,false)` 仅用于丢弃旧物，**不是**稍后捡回的路径）。
- 备份刷新：`sword.copy()` → `AntiDisarmStore.putBackup`（不写玩家 NBT）；
  内容未变化时不落盘，避免每 tick 磁盘 I/O。

## 5. 取消 drop 源（E3）

`mixin/PlayerDropMixin` 注入 `Player.drop(ItemStack, boolean)` HEAD：

- 判据：被丢的是本玩家（或未绑定）的星辉剑 **且** 该玩家防缴械开启；
- 默认 `-Dstar_sword.antidisarm.cancelDrop=on` → `ci.cancel()`，日志
  `antidisarm.drop.cancel uuid=…`；`off` 时只记录不取消；
- 本模组自己的回收掉落（`ModConstants.RECOVERING`）放行，避免“自己拦自己”；
- 只注入 2 参重载；`ServerPlayer.drop(ItemStack, boolean, boolean)` 是另一个方法，
  常见缴械路径（Q 键 / `player.drop(stack,false)`）都会经过被注入的 2 参方法；
- 注入失败 fail-open：不报错（错误处理器记录），E2 每 tick 回填仍会补回。

**取舍**：不区分“主动 Q 键丢弃 vs 被其它模组缴械”。1.20.1 没有可靠的发起者上下文，
防缴械语义就是开关开启时不允许把剑丢出去；玩家要丢弃应先关开关。

## 6. E4 native 恢复（待办，需真机）

本轮只留接口/注释，不改 `native/`：

- `AntiDisarm.restoreViaNative(ServerPlayer)` 恒返回 false 并记 `antidisarm.restore 待办…`；
- 计划命令名：`antidisarm.restore <uuid>`；
- native 侧只按 UUID 从 `AntiDisarmStore` 取备份回填槽 0，失败回落 Java `ensureInSlot0`。

## 7. 离线验收

```powershell
# 1) 编译
.\gradlew.bat compileJava -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline

# 2) 新增测试（需要 MC 的 NBT 类；classpath 见 build/tmp-cp.txt）
$cp = "build/classes/java/main;build/moddev/artifacts/forge-1.20.1-47.4.10.jar;" + (Get-Content build/tmp-cp.txt -Raw).Trim()
javac -encoding UTF-8 -cp $cp -d build/tools-test tools\AntiDisarmStoreTest.java tools\AntiDisarmRestoreTest.java
java -cp "build/tools-test;$cp" AntiDisarmStoreTest .
java -cp build/tools-test AntiDisarmRestoreTest .

# 3) 既有回归
java -cp "build/tools-test;build/classes/java/main;agent/build/classes/java/main;$cp" MixinCoverageTest .
java -cp "build/tools-test;build/classes/java/main;agent/build/classes/java/main;$cp" DeathTrapTest
java -cp "build/tools-test;$cp" MechanicDangerousTest
java -cp "build/tools-test;$cp" DispatchTest
```

本轮结果：`AntiDisarmStoreTest` **39 checks**、`AntiDisarmRestoreTest` **34 checks**；
`MixinCoverageTest` **131**、`DeathTrapTest` **90**、`MechanicDangerousTest` **111**、
`DispatchTest` **94**，全部 0 failure。

## 8. 边界

- 未真机：Mixin 实际织入、`broadcastChanges` 客户端表现、退服刷盘时机都只做了静态/离线验证。
- 迁移写失败会保留旧键并可重试；但同一会话内开关不会从旧 NBT 回读（保持“去 NBT”）。
- 覆盖档会丢弃槽 0 原有普通物品（默认语义）；需要保留旧物请设 `occupied=toss`。
- 不改 `helper/MechanicRegistry.java` / `MechanicService.java` / `client/` / `native/` / hotkey。
