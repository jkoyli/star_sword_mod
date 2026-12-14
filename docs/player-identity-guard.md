# 玩家对象身份守卫 + native 字节码自愈（原型）

> 适用版本：2.6.3 工作树（原型，未改版本号/未打 tag） · 最后核对：2026-12-14
>
> 状态：**身份守卫固定开启、不提供档位修改**；native `selfheal` 仍默认关闭、需显式给 option。离线测试通过；未做 Minecraft 真机验证。
> 本能力不是 MPatch/JCplrMsg 这类“任意 CFLH 改类/隐藏类执行”的解决方案，也不能替代它们必须在服务端入口拒绝的结论。

## 1. 问题

外部实现（supersteve 的 `PLZBase#klassPtr`）用 Unsafe 直接改对象头 klass 指针：

- `ServerPlayer` → `DeathServerPlayer` / `SafeServerPlayer` / `DeathLocalPlayer` 等隐藏子类；
- 子类覆写 `getHealth/isDeadOrDying/isAlive/hurt/kill` 后，**父类上的 agent/Mixin 钩子不再执行**；
- `SynchedEntityData` 也可能被换成 `SafeSynchedEntityData` / `HurtSynchedEntityData`。

父类方法注入 / 数据项代理可以保“数据”，但保不住“当前对象的实际类”。本原型分三层补齐：

| 层 | 做什么 | 默认 |
| --- | --- | --- |
| 只读身份检测 | 对受保护玩家观察实际类、`SynchedEntityData` 实际类并记日志 | 固定开启 |
| 立即身份恢复 | 受保护玩家实际类偏离 managed（exact/foreign）→ 每个 tick 立即恢复到无实例字段的 `ManagedServerPlayer`（不设次数预算） | 固定开启 |
| native CFLH 自愈 | `selfheal=1` 时在 retransform/redefine 回调中回放类字节基线（需链尾/attachguard 前提） | 关闭 |

## 2. Java 身份守卫

### 2.1 固定开启（无档位）

身份守卫**固定开启，不提供 off/report/repair 档位，也不提供可切换的系统属性**。行为固定为：

- 对受保护玩家只读观察实际类与 `SynchedEntityData` 实际类，状态变化时写 `identity.observe ...` 日志；
- 只要受保护玩家对象实际类不是 `ManagedServerPlayer`（exact `ServerPlayer` 或任何 foreign 子类），
  **每个 tick 立即恢复**到 `ManagedServerPlayer`；
- 前提是目标无实例字段且布局一致。**不设次数预算**：恢复失败也只在下一 tick 继续尝试并限频日志，
  不因为失败次数停止。

### 2.2 入口与状态行

- 服务端每 tick：`ModForgeEvents.onPlayerTick` → `PlayerIdentityGuard.serverTick(serverPlayer)`；
  内部只处理 `SwordGuard.isProtected(player)` 的玩家。任何异常都被吞掉并限频记录，不向 tick 抛。
- `/starsword agent status` 输出一行：

```text
玩家身份: enabled=1 fixed=1 checked=0 exact=0 managed=0 foreign=0 entityDataForeign=0 repairOk=0 repairFailed=0 restoreOk=0 restoreFailed=0 last=none lastError=none
```

- 日志（`ModLog` 防御分类，发布版需 `-Dstar_sword.log=true` 才落盘）：

```text
identity.observe actual=net.minecraft.server.level.ServerPlayer base=... state=exact_base entityData=... entityDataState=exact action=swap_to_managed reason=layout-ok
identity.observe actual=foo.DeathServerPlayer ... state=foreign_subclass ... action=swap_to_managed reason=foreign-layout-ok
identity.repair.failed stage=layout reason=target-has-instance-fields
identity.repair.ok from=... to=... reason=layout-ok
```

### 2.3 布局前提与立即恢复

`IdentityGuardPolicy.checkLayout(source, target, base)` 只通过：

1. `source` 是 `base` 本身或其子类（当前对象仍在 `ServerPlayer` 层级内，external 换类只改 klass）；
2. `target.getSuperclass() == base`（直接子类）；
3. target 自己声明的非静态字段为 **0**（不新增实例字段）。

因此 `DeathServerPlayer`/`SafeServerPlayer` 这类 foreign 子类**立即恢复**到 managed；
带实例字段的 managed 目标仍被拒绝（`target-has-instance-fields`）。换类用 `ObjectClassSwap` 读写对象头
偏移 8 的 klass 值：换前保存原始值，换后验证 `getClass()`，失败即尝试还原并记录。恢复没有次数预算，
下一 tick 检测到偏离会再次执行；日志按 20 tick 限频。

`ManagedServerPlayer` 只覆写 `getHealth/isAlive/isDeadOrDying` 并全部委托 `super`，不绕过父类上
Forge/Mixin/agent 的既有钩子；它不声明实例字段。

### 2.4 客户端 LocalPlayer（单独设计）

本原型**不**在客户端换 `LocalPlayer`，身份守卫只挂服务端 tick。纯策略对 `localPlayer=true`
固定返回 `state=local_player action=none reason=local-player-separate`。后续若做客户端方案，必须单独设计：

- 只处理客户端本地玩家（`Minecraft.player`），不碰远端玩家；
- 换类目标同样必须无实例字段、且与 `LocalPlayer` 布局一致；
- 与 ForceGui/死亡屏处理、`LocalPlayerMixin`（`tickDeath` 等）联动，不能破坏既有 Mixin；
- 客户端方案单独评审、单独实现；不得影响当前服务端固定开启行为；
- 仍不能解决 MPatch/JCplrMsg。

## 3. native 字节码自愈（CFLH/retransform）

### 3.1 位置

`native/starsword_jvmti/src/ss_hook.c` 的 `ClassFileLoadHook` 新增 `selfheal` 分支（位于 patchdir 与
M-E 基线 restore 之后、dispatch 打空之前）：

```text
ClassFileLoadHook (retransform/redefine)
  ├─ patchdir 精确匹配 / reapply（优先）
  ├─ M-E verify 触发的 restore_pending（优先）
  ├─ selfheal：有可用基线 + 收到字节与基线 SHA 不同 → 回放基线整类字节
  │    前提：attachguard=block 已武装（链尾/attachguard 前提）
  │    不满足：selfheal.refuse reason=chain-order action=keepIncoming（fail-open）
  │    分配/写回失败：selfheal.fail ... action=keepIncoming（fail-open）
  └─ dispatch 打空
```

- **只处理 redefined 回调**（retransform/redefine）；load 期不动，避免覆盖 Mixin/ModLauncher 结果。
- **默认关闭**：`selfheal=0`。显式开启：native options 里加 `selfheal=1`。
- 基线与 M-E 共用 `baselinedir=<dir>`（`manifest.tsv` + `<点名>.class`）；基线应是**运行期 applied 字节**，
  不要把含 Mixin 结果的类换成磁盘开发字节。
- 链尾前提沿用项目既有口径：`attachguard=block` 且已武装（`attachguard.armed mode=block`）；
  不满足即拒绝，不自称已证明链尾。
- 日志事件：`selfheal.apply` / `selfheal.refuse` / `selfheal.fail`（均限流）。

### 3.2 验收命令（离线夹具）

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-selfheal-selftest.ps1 `
  -DllPath native\starsword_jvmti\build-proto\starsword_jvmti.dll
```

三个用例：selfheal-on（block 前提满足 → 基线顶回）、chain-refused（audit 前提不满足 → fail-open 拒绝）、
selfheal-off（默认关 → 不动作）。

### 3.3 边界

- 该能力只改 native 回调里的 replacement 字节，不改文件、不改版本；重启即复位。
- `attachguard=block` 只覆盖运行期 `Agent_OnAttach`，启动期 `-agentpath/-javaagent` 的先后仍由链序决定；
  本项目以 `attachguard=block + premain` 作为链尾判据，但**真机仍需验证** native 回调相对 Java
  transformer（如 Cutter）的实际先后。
- 不把“没有异常”当成功；恢复是否生效以 `selfheal.apply` + 后续行为/回读为准。

## 4. 离线测试

```powershell
# 身份策略 + 真实 Unsafe 换类/恢复 + foreign 立即恢复（不设预算）
javac -encoding UTF-8 -d build\tools-identity `
  src\main\java\...\selfguard\identity\IdentityGuardPolicy.java `
  src\main\java\...\selfguard\identity\ObjectClassSwap.java `
  tools\PlayerIdentityGuardTest.java
java -cp "build\tools-identity" PlayerIdentityGuardTest

# native CFLH 自愈夹具（需先构建 DLL；脚本不重建 DLL）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-selfheal-selftest.ps1 -DllPath <dll>
```

## 5. 剩余风险 / 未做

- 没有 Minecraft 真机验证；`ServerPlayer` 对象头换类的实机行为（事件、Forge、Mixin、存档）未测。
- foreign 子类（如 `DeathServerPlayer`/`SafeServerPlayer`）固定立即恢复；不存在只观察档位。
- 恢复无预算，攻击者每 tick 换类时本守卫也每 tick 抢回；这是进程内方法/对象头层面的拉锯，不能替代入口隔离。
- 换类依赖 64 位 HotSpot + `sun.misc.Unsafe`；非压缩类指针下用偏移 8 探测，未在非常规 JVM 上验证。
- CFLH 自愈的链尾前提目前复用 `attachguard=block` 口径；启动期多个 agent 的真实回调顺序需要真机验证。
- 启动/重登不会把对象恢复成 managed；managed 不是存档身份，重启后回到普通 ServerPlayer。
- 仍不涉及 MPatch/JCplrMsg：它们可任意 retransform/定义隐藏类并执行，需服务端入口/准入隔离解决。
