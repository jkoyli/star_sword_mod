# 断根（RootSever）指令 / 开关速查

> 适用：`star_sword_mod-2.3.27` 及之后的版本（当前发布 `2.6.3`）。2.3.28 起主要是**防御侧**新增
> 开关，2.3.30 对 `sever` 包的改动是内部实现 `StaticContainerIsolator`，本文的断根命令与开关仍然适用
> （以实际 jar 的 `/starsword` 行为为准；2.4.0 起的 `dispatch` / `agent status` 扩展见 [`dispatch.md`](dispatch.md)）。
> 含 2026-12-06 的 69ms–1.08s 断根延迟修复、`autoHolderFallback` 缓存、
> final `setRemoved`（日志里叫 final remove）、BOSS 血条与落盘清理；**2.3.21 含"剑攻击对齐 rootclass"；
> 2.3.23 含"换字段后旧容器就地清空 + 断根后清理窗口"；2.3.25 起移除只剩两档
> （`VANILLA` / `LIST`，旧 HARD 实现并入 LIST、编码 1/2 与 hardRemove 字符串都映射到 LIST），
> `LIST` 走 `IdentitySweeper` 字段级身份清扫 + 回读验证，不依赖任何 remove 方法**）。
> 所有命令注册在 `ModForgeEvents.onRegisterCommands`，
> 没有 `.requires(...)`，因此**所有玩家**都能输入；是否真正执行由 `SeverOptions` 的每玩家总闸裁决。

## 1. 游戏内命令（`/starsword ...`）

| 命令 | 作用 | 备注 |
| --- | --- | --- |
| `/starsword agent status` | agent / 运行期类枚举能力的状态快照（逐行写聊天栏 + 日志） | 排查"断根不可用"第一步 |
| `/starsword scope` | 覆盖范围报告（伤害/防御/对账/自身保护） | 只发给调用者 |
| `/starsword root <target>` | 对指定实体执行一次断根：静态根 BFS → 容器手术 → 实体真正移除（L1/L2/L3 + final remove） | `<target>` 是实体选择器，不是 UUID |
| `/starsword rootclass <name>` | 按"持有类"清静态容器，并顺带清代理实体、BOSS 血条、持有类落盘 | `<name>` 全限定名或唯一简单名/子串 |

### 1.1 `/starsword root` 的 target 写法

`<target>` 是 `EntityArgument.entity()`，支持：

```mcfunction
# ✅ 合法
/starsword root @e[type=flashfur.omnimobs.entities.metapotent_flashfur.MetapotentFlashfurEntity,limit=1]
/starsword root @e[type=the_trial_monolith:tesseract_beast,limit=1]
/execute as @e[type=...,limit=1] run starsword root @s
/starsword root @p

# ❌ 不合法（UUID 不能直接当实体参数）
/starsword root 0e7b0c1e-...
```

常用写法：

- 只对最近的一只：`/starsword root @e[type=...,sort=nearest,limit=1]`
- 只对玩家自己：`/execute as @s run starsword root @s`（等价 `/starsword root @s`）
- 用 UUID 定位：`/execute as @e[uuid=...] run starsword root @s`

返回：聊天栏 + 日志出现
`starsword root | root sever 目标=<uuid> executed=true/false 能力=... stats={...}`。
`executed=false` 通常表示：总闸关 / 模式 FIND / 冷却中 / 目标已不在 / 本 tick 扫描配额用完。

### 1.2 `/starsword rootclass` 的 name 写法

按优先级解析：**全限定名精确 → 简单名精确 → 排除生成类后唯一子串 → 唯一任意子串**。

```mcfunction
# ✅ Flashfur 本体根（推荐）
/starsword rootclass MetapotentFlashfurLevel
# 也可以写全限定名，避免任何歧义
/starsword rootclass flashfur.omnimobs.entities.metapotent_flashfur.MetapotentFlashfurLevel
```

找不到唯一类时聊天栏会打印候选全限定名，复制更精确的名字再试。
执行后日志会出现：

```text
RootSever rootclass 完成 | class=... write=true replaced=N 清理实体=M
RootSever 移除代理实体 ... finalRemove=true
RootSever 已清理 BOSS 血条（对象图，removeAllPlayers+setVisible false）
RootSever 已调用 ...MetapotentFlashfurLevel.clearDirectory 清存档目录
```

> Flashfur 即使列表已经为空，再执行一次 `rootclass` 也会走"同包孤儿实体扫描"，
> 用来清理之前测试留下的静止透明实体。

## 2. 游戏内开关（面板）

由面板线实现（当前 `/starsword` 没有 `set` 子命令），面板 id 是稳定契约：

| 面板 id | 类型 | 默认 | 作用 |
| --- | --- | --- | --- |
| `attack_root_sever` | 按玩家 bool | 关 | 总闸：关 = 断根完全不存在 |
| `attack_root_sever_mode` | 按玩家枚举 | `SEVER` | `FIND` 只扫描报告 / `SEVER` 真正手术 |
| `attack_root_sever_remove_entity` | 按玩家 bool | 开 | 断根后是否真正移除目标实体 |
| `attack_root_sever_only_when_survives` | 按玩家 bool | 开 | 是否只在"血量 > 0"时断根（Flashfur 血量 Infinity → 会处理） |

## 3. JVM `-D` 开关（全局默认，重启生效；面板按玩家值优先）

| 属性 | 默认 | 作用 |
| --- | --- | --- |
| `star_sword.sever.enabled` | `false` | 全局总闸默认值 |
| `star_sword.sever.mode` | `sever` | `find` / `sever` |
| `star_sword.sever.removeEntity` | `true` | 断根后是否移除实体 |
| `star_sword.sever.onlyWhenSurvives` | `true` | 只在血量 > 0 时断根 |
| `star_sword.sever.cooldownTicks` | `200` | 同一目标冷却（tick） |
| `star_sword.sever.maxScansPerTick` | `1` | 每 tick 最多扫描次数（AoE 保护） |
| `star_sword.sever.maxStaticFields` | `20000` | 单次枚举静态字段上限 |
| `star_sword.sever.maxNodes` | `200000` | BFS 节点上限 |
| `star_sword.sever.scanBudgetMs` | `1000` | 单次扫描时间预算（同步在服务端线程） |
| `star_sword.sever.maxElements` | `5000` | 单容器元素上限 |
| `star_sword.sever.maxDepth` | `6` | BFS 深度上限 |
| `star_sword.sever.maxHits` | `200` | 命中上限 |
| `star_sword.sever.fallbackClassTokens` | 空 | `find hits=0` 时按 token 自动 rootclass（CSV） |
| `star_sword.sever.removeOrphanEntities` | `true` | rootclass 后移除元素可达实体 + 同包孤儿实体 |
| `star_sword.sever.clearHolderPersistence` | `true` | rootclass 后调持有类 `clearDirectory` 清落盘 |
| `star_sword.sever.autoHolderFallback` | `true` | `find hits=0` 时同包自动探测持有类并 rootclass |
| `star_sword.sever.containerMode` | `empty` | `empty` / `blackhole`：黑洞仅替换**接口声明类型**的静态容器（吞掉后续 `add` 防复活）；具体类字段仍回退空容器。默认关 |

最常用的启动参数（客户端 / 集成服）：

```text
-Dstar_sword.sever.enabled=true
-Dstar_sword.sever.fallbackClassTokens=MetapotentFlashfurLevel
```

> `fallbackClassTokens` 不是必须的：默认 `autoHolderFallback=true` 已能对 Flashfur 自动探测；
> 配它是更明确、少一次探测。
>
> `containerMode=blackhole` 是防御"清空后又被 add 回来"的强化项：只对字段声明为
> `List/Collection/Set/Map` 的静态字段生效；Flashfur 的 `metapotentFlashfurList` 声明类型是具体类
> `ProtectedArrayList`，**不会**被黑洞替换（仍走空容器），所以默认值保持 `empty` 即可。

## 4. 推荐验收流程（Flashfur / 立方兽）

1. 换新 jar（当前 `dist/star_sword_mod-2.6.3.JAR`；`build/libs/` 为开发包，旧版发布包在 `dist/`），开总闸（面板或 `-D...enabled=true`），mode=SEVER；
2. **攻击路径**：直接左键攻击 Flashfur，日志应自动出现
   `RootSever 自动持有类探测命中 … holder=…MetapotentFlashfurLevel` → `rootclass 完成 … 清理实体=N`
   → `移除代理实体 … finalRemove=true`；
3. **手动路径**：`/starsword rootclass MetapotentFlashfurLevel`，同样一次到位；
4. 检查碰撞箱/血条/粒子是否消失；重进世界看是否还有静止透明实体；
5. 立方兽验收：`/starsword root @e[type=the_trial_monolith:tesseract_beast,limit=1]`，
   然后区块卸载→重载（`forceload remove/add`）或整服重启，确认不再出现；
6. 查询实体：`execute if entity <uuid>` / `execute as @e[type=...] run data get entity @s UUID`。

日志文件：`logs/star_sword_mod_1785589476.log`，排查关键词（ASCII）：
`RootSever`、`finalRemove`、`清理实体`、`自动持有类探测`、`clearDirectory`、`EntitySection`、
`RootSever 跳过：断根总闸关闭`（总闸没开）、`已发送 ClientboundRemoveEntitiesPacket`（客户端移除包已发）、
`手术被跳过`（MAP 阈值/无根，已走兜底或直接移除）。
2.3.21 新增（"剑攻击 vs rootclass"排查用）：
`BFS 后补清持有类`（剑路径 BFS 命中后补整表+落盘）、`自动持有类探测命中（命名约定）`（列表空也能认出持有类）、
`持有类探测缓存已登记`（任意 rootclass 都会登记，供后续攻击复用）、
`冷却期快速兜底完成` / `快速兜底：持有类已清`（同 UUID 连续攻击不再被 10s 冷却吞掉）。
2.3.23 新增（"清完又重建 / 命令要两次"排查用）：
`severclass REPLACED … oldSizeAfter=0`（旧容器已就地清空）、
`开启断根后清理窗口` / `断根后清理窗口：又清了一轮` / `断根后清理窗口结束`
（成功 rootclass 后 60 tick 内每 tick 继续清持有类+同包孤儿实体）。
2.3.25 新增（移除路径改成"不依赖 remove 方法"）：
`EntityRemover.sweep[层=EntityLookup/EntitySection/EntityTickList/PESM.knownUuids/PESM.loadingInbox]`
（按引用身份清底层容器）、`EntityRemover[层=移除验证] 五层存储已确认清空`（或 `仍有残留`）、
`EntityRemover[层=通知客户端] 已发送 ClientboundRemoveEntitiesPacket`。
2.3.27 新增（普通 Flashfur 崩溃修复 / `Entity is already tracked!`，**通用实现、不点名模组类/字段**）：
`EntityRemover.sweep[层=ChunkMap] tracking 身份清扫`、
`EntityRemover.sweep[层=同mod静态容器] 身份清扫 | prefix=…`
（从目标类包根推导前缀，枚举同前缀已加载类的静态 Collection/Map 按身份摘目标）；
验证日志里若出现 `ChunkMap` / `同mod静态容器` 说明还有残留。
2026-12-08 新增（L7 升级为"容器身份隔离"）：
`EntityRemover.sweep[层=同mod静态容器] 容器身份隔离 | <类>#<字段> → CLEAR_SWAP/FILTER_REBUILD/ARRAY_REBUILD/INPLACE
total=… related=… kept=… oldSizeAfter=…`（每个被处理的容器一行，最多 8 行）、
聚合行 `… 身份清扫 | prefix=… 候选=… 换空=… 过滤重建=… 数组重建=… 就地=… 失败=…`；
出现 `旧容器未完全清空，持有旧引用的代码可能仍看到目标` 说明换字段成功但旧容器没能清空（复活风险，优先看这行）。

> 2026-12-06 实测补充：断根服务端延迟已降到 69ms–1.08s；若仍觉得"很久才生效"，先看
> [attack-handover.md](attack-handover.md) §5 **S9**——目标 Boss 可能在无限复制（断根删 1 只、它生 40 只/秒），
> 那不是断根延迟，需要先定位 spawn 源头。

## 5. 测试服脚本（仅本机开发环境，不是游戏命令）

```powershell
& '<server-dir>\scripts\mcserver.ps1' start|stop|status
# RCON（端口 25575，密码 `<rcon-password>`）
java -cp "<server-dir>\tmp\rcon" RconSend "<命令>"
```

当前测试服已还原为 `star_sword_mod-2.2.13.jar` 且服务端停止；要复测需换回 **2.3.27** 并加
`-Dstar_sword.sever.enabled=true`。
