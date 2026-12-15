# 启动时序与“一劳永逸”

> 适用版本：**2.6.3**（基线 2.5.0） · 最后核对：2026-12-15 · 默认姿态：**coexist（不做主动清除；独立基线 attachguard=block / jvmtilock.mode=error / injectguard=deny 仍生效）**
>
> 目标：**每次启动，在对手第一行代码执行前让它不存在。**
> 这不是“附加得更快”，而是把进场时机、跨重启状态、整组打空、链尾保证四件事同时做到。

## 1. 进场层

| 层 | 入口 | 时机 | 本模组用法 |
| --- | --- | --- | --- |
| ① premain | `-javaagent` / `-agentpath` | 早于 ModLauncher/Launcher | **首选**：`StarSwordAgent.premain` / native `Agent_OnLoad`；编辑器生成参数 |
| ② ModLauncher 服务 | `ITransformationService` / `ILaunchPluginService` / `ITransformerDiscoveryService` | 与抢跑者同级，早于 mod 发现 | 声明 `EarlyEntryService` / `EarlyDiscoveryHook`；只做点火（marker、policy），`transformers()`/`candidates()` 为空 |
| ③ mod | Forge `@Mod` | 普通 mod 加载 | 功能层、面板、命令 |
| ④ Mixin | 编译期织入 | 类加载时 | 最后兜底，失败可见 |

> 注意：`ITransformerDiscoveryService` 由 Forge 的 `ModDirTransformerDiscoverer` 从 `mods/`
> 扫描（抢跑者 jar 就在 `mods/` 里也能生效）；`ITransformationService` 走启动 classpath 的
> `ServiceLoader`，普通 `mods/` 安装通常不会被当作 ITS 加载。两者不要混为一谈。

## 2. JVMTI 链序规则

- **链序 = env 创建顺序，最后创建的最后说话。** 每个 `Agent_OnLoad`/`Agent_OnAttach` 创建的环境
  都会按创建顺序参与 ClassFileLoadHook 回调；不是“注册一次就永远在链尾”。
- `redefineClasses` 会走 CFLH，并且 **返回值被采纳**——这是唯一“拒绝”抓手：
  在链尾的 transformer 返回标准字节，可以否决这次改写。
- 所以“在链尾”不是身份，是**位置**。每多一个后附加的 agent，我们就不在链尾了。

## 3. 对手反制（已建模）

| 反制 | 表现 | 我方应对 |
| --- | --- | --- |
| 5s 一轮摘外来服务席位 | 我方注册的 ModLauncher 服务席位 5s 内被摘 | **预期**；丢席位记 `seat.stripped`（限频），默认不重加；不把席位当生命线 |
| FreshLoader 从 jar 重载 | 已打空的类被原始字节覆盖 | premain 最先 + persist 跨重启 + 整组打空（含 `<clinit>`、loader/patrol）；neutralize 状态机区分 contested |
| AgentRescan 晚 attach | 对手后创建 env，排到我方之后 | `attachguard=block` 武装（拒绝未豁免 attach）或自证链尾；否则不显示 neutralized |
| StasisLock 清外来席位 | 服务层被清空 | 不依赖服务层；native agent 不在 `TransformerManager` 里，席位清扫碰不到 |

## 4. 我方优势

- native JVMTI agent **不是 jar 出处的 CFT**，不在 Forge/ModLauncher 的 `TransformerManager` 里，
  服务席位清扫、`TransformerInventory` 对账都碰不到它。
- 它可以在 `Agent_OnLoad` 阶段（premain）就拿到 `jvmtiEnv`，早于 Launcher。
- 代价：它只覆盖 JVM 层，不替我们做 Java 业务；且重启后必须重新进场。

## 5. 四件套（一劳永逸的完整条件）

1. **premain 最先**：`-agentpath`（native）或 `-javaagent`（Java）在 `-jar` 之前；
   `order.premain=first` 必须能在 `agent status` 里看到。注意两处同名值：marker 里的
   `order.premain` 由 `EntryActivation` 写（ITDS/ITS 已执行），`policy.state.tsv`/`agent status`
   里的由 `PolicyRuntime` 写（只认 `-agentpath`；只给 `-javaagent` 时仍是 `later`，
   但进场方式会是 `STARTUP_JAVAAGENT`）。
2. **persist 跨重启**：目标清单、基线、策略写到 `config/star_sword/*`；
   重启后先读状态再决定处置，不靠“这次进程里碰巧打空了”。
3. **整组打空**：目标 jar 的全部插件型类 + auto-selfheal 候选；方法体→默认返回；
   `<clinit>` 由 `keepclinit` 控制（默认 0=清）；`<init>` 保留；先 loader/自愈类再其余。
4. **链尾保证**：`attachguard=block` 已武装，或能自证在链尾；否则 `refuse reason=chain-order`，
   `--force` 才执行。非 premain ⇒ `unavailable reason=no-premain` + late hollow 标记。

## 6. 状态机（不要混用）

| 状态 | 含义 |
| --- | --- |
| `off` | 开关关闭，不扫描/不处置 |
| `report` | 只记录候选与计划，不写字节 |
| `neutralized` | 已按点名清单打空，且能证明补丁仍生效 |
| `contested` | 补丁被覆盖/链序不在链尾；**绝不显示 neutralized** |
| `unavailable` | 前提不满足（非 premain、无 CFLH、无 targets 等） |

## 7. 如何判断“在链尾”

可观测判据（任一即可，按可信度排序）：

1. `attachguard=block` 已武装：运行期新 `Agent_OnAttach` 会被拒绝，链尾不会被后来者插队；
2. 自证链尾：在 CFLH 里记录本次回调的 env 顺序/最后一跳，连续 N 次 reload 后补丁仍是最终字节；
3. 夹具验证：FreshLoader 连续 5 次 reload，最终字节仍为打空版（T1）；
4. 不满足时，状态必须是 `contested`/`unavailable`，不能报 `neutralized`。

## 8. 做不到的部分（写清楚）

- **对手更早**：如果对手在 `-agentpath` 之前（bootclasspath、JVM 启动包装器、更早的
  `-javaagent`）进场，我们无法“第一行之前”；
- **bootclasspath 注入**：不改平台类/启动类路径，这是硬约束；
- **重启复位**：所有处置只对本次进程生效；重启后对手恢复，必须重新走四件套；
- **文件层手段不做**：不改/不加锁/不改名对手 jar，FreshLoader 从 jar 重载是读操作，我们只接受；
- **服务层席位战是消耗战**：5s 一轮被摘属预期，不把“保住席位”当目标。

## 9. 运维入口

```powershell
# 外部监督：检查本次启动是否 premain 先手（只读，不自动改配置）
powershell -ExecutionPolicy Bypass -File tools\supervisor\check-premain.ps1 -GameDir C:\mcv\server

# 游戏内
/starsword agent status     # 看 order.premain / policy / pluginsSeen / 四态

# 编辑器
javaw -jar dist\star_sword_mod-2.6.3.JAR --game-dir C:\mcv\server
```

相关文档：[策略与开关总表](policy.md)、[JVMTI native](jvmti-native.md)、
[管理员定向处置](dispatch.md)、[机制面板](mechanic-panel.md)。

## 10. 2.6.0：准入与常驻拦截面在时序中的位置

1. **进场层**：`-agentpath` premain 最前（`-agentpath` 必须排在所有 `-javaagent` 之前）；
   `PolicyRuntime` 在 200ms 内完成首轮 `policy.loaded`。
2. **链序**：JVMTI 链按 env 创建顺序；后附加者最后说话。`attachguard=block` 或自证链尾，
   否则不显示 neutralized。
3. **四件套**：进场层、跨重启状态（`policy.state.tsv` / `mechanic.state.tsv`）、
   整组打空（V1–V11）、链尾保证。
4. **P3 第三档**：在 `FMLLoadCompleteEvent` 后开始扫描；新 jar 出现时补扫；
   只对 `mods/` 未授权 jar，E1–E7 永远优先；V1 不可逆。
5. **P4 常驻拦截面**：F2 每 5s、F1 47 槽、F3/F4 在 CFLH/事件调用点、F5/F6/F7 在各自入口；
   全部 fail-open，全部有开关与计数。
