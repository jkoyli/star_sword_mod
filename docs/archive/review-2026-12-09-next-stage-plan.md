# 下一阶段方案评估（v2，2026-12-09 修订）

> **已归档（2026-12-11）**：这是 2026-12-09 时点的计划评审，文中数字均为**当时中间快照**，不是最终产物。
> 落地结果：Phase 0/1/2/4 已完成，2.3.30 已发布（`dist/star_sword_mod-2.3.30.JAR` = 2,342,563 B /
> sha `31d9002c…`，内嵌 DLL 0.4.0-e6 = 213,445 B / `f1a0d27d…`）；M-C/M-D 未做。剩余待办已并入
> [`handover-jvmti-native-2026-12-11.md`](handover-jvmti-native-2026-12-11.md) §9。文中“交接文档 §11–§12”等节号指已归档的
> [`handover-jvmti-native-full-2026-12-09.md`](handover-jvmti-native-full-2026-12-09.md)，非当前入口。

> 评审对象：交接文档 §11–§12 的五项计划（M-A ~ M-E）。
> 依据：交接文档 §11–§12、`_research/04-证据/logs/2026-12-09-客户端-M3早注入与产品路径.md`、
> `<client-dir>\exp2\P2.md` + `<client-dir>\P2-agent.log` + `<client-dir>\dump-P2\`、pig2mod 反编译证据
> `_research/04-证据/dumps/pig2mod/decoded/`、以及本轮对工作区/产物的实际核对。

**v2 修订记录（采纳用户纠正）**
1. **撤回 v1 的 E2'**：`patchdir` 把 `killOtherXform*` 空实现**已经跑过**（P2 / `patchdir-m3ext3`），**负结果**，
   不能原样重跑。改为用户提出的 **E2''**（`--wait-target` 抢 <+1 s + 竞争窗口覆盖 + 结构身份观测快照）。
2. 补两个被漏掉的可利用点：**`pig2_agent` 子串绕过 f07**、**E6 环境变量 premain**。
3. 本轮新查出的两处**证据级反证**（见 §2.3 / §2.4），会影响 E2'' 的判据设计，必须一并采纳。

**执行状态（2026-12-09 18:30，Lead 维护）**

- **Phase 0 工程债：完成**。`stageNative`/`distJar`（大写 `.JAR` + 内嵌 DLL + UTF-8 `.sha256`）；`agent-channel-selftest.ps1` 接入
  `HybridChannelSelfTest`/`NativeLibExtractionSelfTest`（含真实 dist jar 提取断言）；交接 §5 基线改为 attach **95 项**+沙箱说明；
  `tools/mc-client-verify.ps1` 入库。实跑：attach 95 / patch 1866 / selfcheck 330（后随 native 改动升到 344）/ agent-channel OK / distJar OK。
- **E0：完成（数据部分）**。pig2 关/开均可进世界、overlay 逐帧、无 crash；classDump A/B/C 对比证明"被剥的是其它模组 mixin，
  本模组 mixin 恒在"（§2.3，证据文档 `_research/04-证据/logs/2026-12-09-客户端-E0-classDump对比与mixin归属.md`，
  归档 `<client-dir>\evidence\classdump-archive-20261209\`）。
- **E2'' 工具链：就绪**。
  - native `jniopsrepeat=<ms>` / `jniopsrepeatcount=<n>` 已实现并重建 DLL（151,781 B，sha256 `d4c0c34579a0…`）；
    selfcheck 344 / jniops 自测 66 / M0 19 全绿。
  - runner-local：`_research/06-工具与代码/jvmti-对抗验收/` 下 `E2-structural-probe.tsv`（33 ops×5 轮）、
    `E2-patchdir-killxform.tsv`、`E2-runbook.md`、`E2-validate-jniops.ps1`（Lead 复跑 361 项通过）。
  - 通用对比工具 `tools/classdump-mixin-diff.ps1`（A/B classDump 的 mixin marker 差分）。
  - 另有 teammate 在做：`E2-analyze.ps1`（快照自动解析+VERDICT）、合成夹具 JVM 验证（避免浪费客户端实验）。
- **进行中（2026-12-09 18:45 更新）：E0 → E2'' → E1 → E6 已全部跑完首轮，正在做 E2''-ext（v2 长窗口）**
  - **E1 ✅**（`_research/04-证据/logs/2026-12-09-客户端-E1-服务时序与自重启.md`）：pig2 未判脏、未自重启；
    时序 pig2 transformer/launch-plugin **+18~21 s**、本模组 MixinConfigPlugin +21 s、`StarSwordMod.<init>` +43 s、进世界 +150 s。
  - **E6 ✅**（`.../2026-12-09-客户端-E6-env-premain.md`）：`JAVA_TOOL_OPTIONS=-javaagent:<路径含 pig2_agent>` **可行**：
    premain 确实在 ModLauncher 前执行、pig2 未判脏（env 不进命令行 + 命名双保险）→ "无外部进程 + 最早入口"成立。
  - **E2'' 首轮 + ext（v2 长窗口）✅ — 决定性结果（证据 `.../2026-12-09-客户端-E2-结构快照.md` §7）**：
    - **无补丁组 B-v2 在 run5（atMs=12671，≈启动后 +17 s）发生完整结构替换**：`Launcher.launchPlugins` →
      `kakiku.pig2mod.xform.MyLaunchPluginHandler`、`plugins` → `MyLaunchPluginsMap`(size 8→9)、key **`pig2xform`** 出现；
    - **打补丁组 C-v2 全 10 轮（+2..+21 s）未发生**：`launchPlugins` 恒为 `LaunchPluginHandler`、从不出现 `pig2xform`；
    - ⇒ **E2'' 主判据 PASS：`killOtherXform*`→void 补丁确实阻止了 pig2 的结构替换**（与 P2 负结果相反的原因是：
      v1/P2 的窗口太短（≤+10.5 s）+ 只枚举 8 对 key，替换时刻在 +12.7 s、第 9 个 key 才是 `pig2xform`）；
    - C-v2 里 `plugins` HashMap→LinkedHashMap 的新增 key 是**其它模组正常注册的 launch plugin**
      （`changyuanfazhe`、`the_trial_monolith_plugin`），属环境噪声——analyzer 已按此修正判定语义（非对手 transition 不判 FAIL）；
    - **mixin 剥离与结构替换无关**：B-v2/C-v2 都丢 25 个 A-only 标记（Entity A=181,270 / B=156,752 / C=156,919），
      C 结构已拦住但哨兵不恢复 → 剥离走结构替换之外的通道（候选：pig2 自身 Mixin `MxEntity` / `MyXformer`（本补丁只覆盖
      `MyXformer2`）/ `MyXformer2` 的 `(String,[B)` 重载 / `MyPlugin` AFTER 改写）。这是下一阶段主目标。
  - **结论修订**：killOtherXform 补丁是有效的（拦结构替换）；下一阶段转向"剥离通道定位 + E6 env premain 作为最早入口"。
  - **E2''-v3（serviceLookup 层，2026-12-09 19:15）**：新增证据
    `_research/04-证据/logs/2026-12-09-客户端-E2-服务通道快照.md`
    - **B-v3**（无补丁）：`serviceLookup` 首见 run5（atMs=12750 ≈ +15.9 s）= `HashMap` size=3，key `mixin/pig2xform/fml`，
      **缺 `changyuanfazheService`**（其它模组 service 被剔除）；与 `launchPlugins→MyLaunchPluginHandler` 同轮；run5–9 恒定。
    - **C-v3**（+patchdir）：`serviceLookup` 首见 run4（atMs=10906）size=4，key `mixin/pig2xform/fml/changyuanfazheService`
      （其它模组保留），run4–9 **全程不变**；`Launcher.transformStore` 与 `TransformationServicesHandler.transformStore` 两轮均同一对象。
    - ⇒ `invalidOtherXformService` 的 **serviceLookup 清洗通道确实存在且被 killOtherXform 补丁阻止**；
      但 C 的 mixin 哨兵仍 lost 25 ⇒ **mixin 剥离既不在 launchPlugins 层、也不在 serviceLookup 层**，
      下一阶段目标：pig2 自身 Mixin（`MxEntity` 等）/ `MyXformer`(非-2)/ `MyXformer2` 的 `(String,[B)` 重载 / `MyPlugin` AFTER。
    - 严格性注记：两轮 serviceLookup 在 +2~+12 s 均为 null（ModLauncher 未填充），"B 被清洗"是
      "首见即缺项 + 与劫持同轮 + C 对照保留"的强推断（非逐帧观测替换动作）。
  - **E6 自重启对照（2026-12-09 19:24）✅**：命令行放不合规 `-javaagent` 触发 f07 → pig2 自重启（pid 14784→1508，+10 s），
    `f03` 重建命令行丢掉了命令行 `-javaagent` 与 `-Dstar_sword.*`，但 **`JAVA_TOOL_OPTIONS` 被新 JVM 继承** →
    JVM2 里 premain **仍执行且仍最早**（`loaded via premain` + `no target class loaded yet`）⇒ **env premain 在自重启场景可靠**，
    可作为 Phase 2 分发路线首选。
    证据：`_research/04-证据/logs/2026-12-09-客户端-E6-env-premain.md` §6/§7。
  - **重要修正**：harness 固定注入 `-DPig2.hukkatsu=true` 会让 `MyCheckB.f10()` 直接 return false、**连首次判脏重启一起抑制**；
    因此 E1/E6 首轮"无重启"只能读作"**hukkatsu 前提下未重启**"，不能当作"pig2 判定干净"的证明（E1 文档已加修正）。
    重启检测不能用 classDump 数/`ModLauncher running` 计数（f03 重启不产生新 dump），要用 game java pid 时间线 + agent 会话。
  - **M-A 开关落 config ✅**：`agent/AgentConfig.java`（`<gameDir>/config/star_sword/agent.properties`，系统属性 > config > 默认，
    缺文件行为不变）已接 `NativeChannel`/`PocAgentBootstrap`；`AgentConfigSelfTest` 54 项、agent-channel PASS、`compileJava` 通过。
    E6 实验证实了动机（自重启确实丢 `-Dstar_sword.poc.agent=0`/`-Dstar_sword.log=true`）。
  - **当时中间 dist 产物（非最终）**：`dist/star_sword_mod-2.3.30.JAR` 2,244,076 B，jar sha256 `09d5372f…`，内嵌 DLL sha256 `d4c0c345…`；最终版见文首。

---

## 0. 结论摘要（TL;DR）

1. **方向不变、顺序重排，但先要做的是"把基线钉死"，不是继续加机制。**
   P2 的负结果说明：**目前连"到底有没有被剥离、是谁在剥离"都没钉死**（§2.3 给出反证），
   在这个前提下再叠 M-B/M-C/M-D/M-E，成本高风险大。
2. **P2 负结果不能归因于"33 ms 抢输"**：P2 日志显示 `MyLib2` 在**首次加载**就被 `patch.apply(mode=load)` 打上
   （`refuse=0`），之后任何 `killOtherXformFromMainThread()` 调用都落在空实现里；33 ms 的窗口**不可能**让一次
   未打补丁的调用溜过去（调用 MyLib2 必须先加载 MyLib2）。→ 负结果更可能是**机制归因错误**或**基线不可比**，
   E2'' 的首要目的应是**判定**，而不是"再抢 33 ms"。
3. **`dump-P2` 的 Entity 里，本模组 mixin 和其它模组 mixin 都在**（§2.3）：`cn.autoforged...mixin.EntityMixin`、
   `EntityIsRemovedMixin`、stardome/rainbow/jerotes/irons_spellbooks/trialmonolith/omnimobs/l2library/youkaishomecoming
   等的 mixin 痕迹齐全。→ "pig2 剥离所有其它 mod 的 mixin"至少在 P2 会话**不成立**；
   "Entity 181,270 → 156,752 B"的干净基线**在当前磁盘上找不到对应工件**（搜遍 `<test-env-dir>` 只有 `dump-P2` 的 156,919 B）。
4. **"面板无文字 / 闪电渲染不全"与"其它 mod mixin 被剥离"之间缺少因果链**：本模组 mixin 只碰
   `Entity/LivingEntity/Player/ServerPlayer/SynchedEntityData/PersistentEntitySectionManager/ClientPacketListener/LocalPlayer`，
   **不碰** `Screen/GameRenderer/LevelRenderer/Font/ParticleEngine`。所以 §9 "209 类变小 → 面板/闪电异常"的推断
   在机制上不闭环。→ **E0（pig2 关闭的视觉基线）必须先做**，否则后续全是给未验证假设付成本。
5. **两个可利用点成立且成本低**：
   - **f07 只按子串判 `-javaagent`**：路径含 `pig2_agent` 即不判脏（§2.4 A）→ 对抗性命名可让"我们的 premain
     在 pig2 眼里不是敌人"，这条能重新打开 `-javaagent`/E6 路线；
   - **E6 环境变量 premain**：`f03` 重建的是**命令行**，env 会被子进程继承 → 重启后仍生效（§2.4 B），值得先测。
6. **M-A 仍应最先闭环**（成本最低、收益明确），但两项工程债（DLL 未进 jar、无 dist 自动化）必须一起补。
7. **M-B 定位降级为"分发形态候选"**：新增 `ITransformationService` 本身触发 pig2 自重启（§12.3 未写），
   且 `transformers()` 晚于 pig2 `<clinit>`，"首次 killOtherXform 空操作"这个验收**做不到**（v1 结论保留）。
8. **M-D 最低优先级**（`.JAR` 已覆盖当前对手）；**M-E 砍掉 Win32 窗口**，保留"基线+检测+恢复"。

---

## 1. 本轮核对到的基线

| 项 | 交接文档 | 本轮实测 | 判定 |
| --- | --- | --- | --- |
| PatchTool 自测 | 1866 项 | 实跑 `PATCH SELFTEST OK (1866 checks)` | ✅ |
| native selfcheck | 330 项 | 实跑 `330 项检查，0 项失败` | ✅ |
| attach 自测 | §11.2 **95 项** / §5 仍写 **78 项** | **本环境无法复跑**：`VirtualMachine.attach` 报"拒绝访问"、`list()` 恒空（hsperfdata 不可见）→ DSH 沙箱限制，非代码回归 | ⚠ 数字不一致 + 需非沙箱复跑 |
| 2.3.30 构建 | 已构建、待注 DLL | jar 2,164,181 B（14:26:49，晚于最后源码改动 14:26:13）→ 与源码一致；`jar tf` **无** `starsword/native/...dll`（只有 `agent/star_sword_agent.jar`） | ✅ 与文档一致 |
| 构建自动化 | 手工 `jar --update` | `build.gradle` 无 native staging；无 dist 脚本做"DLL 注入 + 改名 `.JAR` + sha 记录" | ❌ 工程债 |
| 新自测接线 | — | `HybridChannelSelfTest`、`NativeLibExtractionSelfTest` 仓库内**无任何 runner 引用** | ❌ 死代码 |
| 红线 | grep=0 | `native/`、`tools/jvmti-attach/src` 仅命中自身 `star_sword` 字样 | ✅ |

---

## 2. 关键证据（含本轮新查）

### 2.1 P2 复算（E2' 的实际结果，已发生）

- 补丁集 `<client-dir>\spec-m3ext3.tsv`：`MyLib2` 5 方法（2 判定 → false、`killOtherXform`/`killOtherXformFromMainThread`/
  `killOtherXformFromMyThread` → void）+ `MyXformer2.transform([B)` → null。
- `P2-agent.log` 时序（客户端启动为 0 点）：
  - `+3,279 ms` 有效 attach（`load OK channel=native mode=path`）；
  - `MyXformService` 加载（seq=1859）与 `MyPlugin` 加载（seq=1861）同一毫秒；
  - **`+3.9 s` `MyLib2` `patch.apply mode=load`（seq=1969，`applyCount=1`）**；
  - `+8.7 s` `MyXformer2` `patch.apply mode=load`；`+11.2 s` / `+16.1 s` 两次 `patch.reapply refuse=0`；
  - `patch.apply` 覆盖 2 类，无 reject。
- 结果：客户端活 +79 s、进世界、无 crash；**`dump-P2` 的 `Entity = 156,919 B`**（Clean 基线 §9 记 181,270 B；
  用户引用 156,752 B —— 两个数在当前磁盘上都没有对应工件，见 §2.3）。
- **逻辑推论**：`MyLib2` 在首次加载时就被打上补丁，之后任何 `killOtherXform*` 调用都进空实现；
  "MyPlugin 比 MyLib2 只早 33 ms → 输在 33 ms"**不成立**（没有类能在 MyLib2 加载前调用它）。

### 2.2 pig2 的启动参数清洗与自我重启（`MyCheckB`）

- `f07` 判脏 → `f10` → `f03`：按白名单**重建命令行**并重启；`Pig2.hukkatsu=true` 抑制二次重启。
- 判脏项：任何 `-javaagent`（不含 `pig2_agent`）、`-agentlib`/`-agentpath`、`-Xbootclasspath`、`--patch-module`、
  `-Djava.system.class.loader`、`-Djava.security.manager`；`--add-opens/--add-exports` 越界；
  **`ITransformationService` provider 数 ≥4 且存在非白名单 provider**。
- 影响：§11.5 的 `-javaagent` 路线被否（v1 结论保留）；M-B 的 early jar 触发一次重启；重启丢 `-Dstar_sword.*`（开关要落 config）。

### 2.3 【已查清】classDump A/B/C 对比：pig2 剥的是"其它模组"的 mixin，本模组 mixin 全部存活

> v2 初稿这里只用了 `dump-P2`（native dump）做反证；本轮把 **ModLauncher classDump**
> （`%TEMP%\classDump<随机号>`，每次启动一个）也纳入对比，覆盖 A/B/C 三组同 mod 集会话，
> 证据见 `_research/04-证据/logs/2026-12-09-客户端-E0-classDump对比与mixin归属.md`。
> 结论如下（替代 v2 初稿"反证/基线不可比"的不确定表述）：

三组对照（同 mod 集、同一 dump 机制，只差 pig2 与补丁集）：

| 组 | 条件 | Entity | LivingEntity | Player | 本模组 mixin | pig2 mixin |
| --- | --- | --- | --- | --- | --- | --- |
| **A** | pig2 关闭（18:05 / 18:07，2.3.30） | 181,270 | 191,799 | 109,572 | 存在 | 无 |
| **B** | pig2 启用，无补丁（13:02 W2） | 156,752 | 168,390 | 98,199 | 存在 | `MxEntity` |
| **C** | pig2 启用 + P2 patchdir（13:50） | 156,919 | 169,121 | 98,862 | 存在 | `MxEntity` |

对 Entity 常量池 mixin 标记做差分：
- **B/C 丢失、A 存在**：`cn.autoforged.stardome.*`、`cn.autoforged.rainbow_enchantment_mod.*`、
  `com.jerotes.jerotesvillage.*`、`dev.xkmc.l2library.*`、`dev.xkmc.youkaishomecoming.*`、
  `flashfur.omnimobs.*` 等**其它模组**的 mixin 与注入方法（`EntityRemovalMixin.remove`、
  `EntityGuardMixin.*`、`EntityTickGuardMixin.tick` 等）；
- **只在 B/C**：`kakiku.pig2mod.mixin.MxEntity`（pig2 自己 mixin 进 Entity）；
- **本模组 `cn.autoforged.star_sword_mod_1785589476.mixin` 在 A/B/C 三组都存在**（Entity/LivingEntity/Player 同）。

→ 因此：
1. **§9 的"209 个类变小"成立**，但被剥的是**其它模组的 mixin**；本模组没被剥（`.JAR` 让 pig2 看不见我们）。
2. **"Entity 回到 181,270 B" 只能当"全局结构替换层是否被关掉"的机制信号**（若关掉，其它模组被剥的 mixin 应恢复），
   **不能**当"本模组是否被腐蚀"的判据。
3. "面板文字 / 闪电渲染"问题**不能**用"本模组 mixin 被剥"解释——本模组在 `Screen`/`GameRenderer`/`LevelRenderer`
   上本来就没有 mixin（`Screen` 34,747→32,183、`GameRenderer` 66,210→63,120 的变化来自其它模组）。需人工观感对照或另找原因。
4. **P2 负结果要重新解释**：C 组已把 `killOtherXform*`→void、`MyXformer2.transform`→null、判定→false，
   Entity 仍 156,919 → 只能说明"这几个补丁点没阻止其它模组 mixin 被剥"，**不能**直接判定 `killOtherXform` 不是机制；
   也可能是剥离走 `MyPlugin`（AFTER 改 ClassNode）或 pig2 自己的 `MxEntity`。→ E2'' 必须用**结构身份快照**区分。

### 2.4 【新】两个可利用点（补充采纳）

**A. `pig2_agent` 子串绕过**（`MyCheckB.f07`）：

```java
if (x23.startsWith("-javaagent") && !x23.contains("pig2_agent") || x23.startsWith("-agentlib") || ...)
```

→ 只要我们的 agent jar **路径**含 `pig2_agent`（如 `<gameDir>/config/star_sword/pig2_agent_compat/star_sword_premain.jar`），
该参数**不判脏、不触发重启**。属于"对抗性命名"，按纪律放**数据规则**（运行者本地配置），不进 `native/`、`tools/` 源码。
注意：这只是绕过"判脏重启"，不是隐身；且 `MyXformer2.mBadCalleeNames` 含 `java.lang.instrument.Instrumentation.`、
`com.sun.tools.attach.VirtualMachine.` 等机制名——它仍会改写"坏模组类"里的这些**调用**，所以我们的类必须继续靠
`.JAR` 隐身，两者叠加使用。

**B. E6 环境变量 premain（✅ 2026-12-09 实测可行）**：`f03` 重建的是**命令行**，不清理环境变量；`JDK_JAVA_OPTIONS`/`JAVA_TOOL_OPTIONS` 会被
`java` launcher 读取并注入 `-javaagent`，重启后的子进程**继承 env** → 仍生效。实测结论（
`_research/04-证据/logs/2026-12-09-客户端-E6-env-premain.md`）：
① premain 确实执行且**早于 ModLauncher/模组类加载**（agent 日志 `loaded via premain` + `no target class loaded yet`）；
② 用 `JAVA_TOOL_OPTIONS=-javaagent:<路径含 pig2_agent 的 jar>` 时 **pig2 未判脏、未自重启**（env 不出现在进程命令行里，
且路径含 `pig2_agent` 双保险）→ **"无外部进程 + 最早入口"成立**；
③ 未触发重启，故"重启后 premain 仍执行"本会话 N/A（env 继承链已由 `Picked up JAVA_TOOL_OPTIONS` 证明，缺一次"可判脏"对照）。

### 2.5 M-B 的服务时序（v1 结论保留，供 E2'' 参考）

- pig2 的破坏动作在 `MyXformService.<clinit>`（`check1(); MyXformer2.doIt(); killOtherXformFromMainThread();`），
  而 `transformers()` 在**所有服务实例构造之后**才回调 → 纯 Java 服务 transformer 注册必然晚于 pig2 clinit。
- 且新增服务本身触发一次自重启（§2.2）→ M-B = "接受一次重启 + 只能防之后的类"，验收标准要按此改写。

---

## 3. 逐项评估（M-A ~ M-E）

| 项 | 前提 | 收益 | 成本 | 主要风险 | 建议 |
| --- | --- | --- | --- | --- | --- |
| **M-A 混合通道** | ✅ | 高：恢复断根/清场/血量/攻击取消 | 低（2.3.30 已就绪） | 双 helper 两次 spawn；pig2 重启丢 `-D` | **先做**：DLL staging → `.JAR` → selftest 接线 → C7（pig2 关/开） |
| **E2''（新，替代 E2'）** | ⚠ 需先解决 §2.3 的可比性 | 决定性：判定"谁剥离/是否剥离" | 低~中（现成工具） | Entity 判据不可靠；T5c 接口方法补丁崩溃 | **与 M-A 并行做**，见 §4 Phase 1 |
| **M-B 最早期加载** | ⚠ 部分不成立（§2.2/§2.5） | 中：零外部进程的分发形态 | 高 | 必触发一次重启；无法阻止 clinit 那次 | 降级为分发候选，E2''/E1 之后再定 |
| **M-C 预防破坏** | ⚠ 依赖 M-B | 中：通用化 | 中 | 能力守卫误伤；DSL 与 patchdir 重复 | 复用 patchdir/PatchTool spec，不新造 DSL；守卫先只观测 |
| **M-D 隐藏类** | ✅ 技术可行 | 低（`.JAR` 已覆盖） | 高（薄引擎/JPMS） | 只引 JDK 类；对手换启发式即失效 | 最低优先级，第二样本触发再做 |
| **M-E 周期检查/恢复** | ✅ | 中：长跑/反复篡改 | 中~高 | 不能逆已剥离类；Win32 窗口与核心无关 | 拆：E-a 基线+检测+恢复先做；E-b 窗口砍掉；E-c 归 A1–A3 |

---

## 4. 重排后的路线

```
Phase 0（0.5–1 天）基线归位
  ├─ gradle stageNative + distJar（DLL 注入 / .JAR 改名 / sha 记录）
  ├─ agent-channel-selftest.ps1 接 HybridChannelSelfTest / NativeLibExtractionSelfTest
  ├─ 非沙箱终端复跑 attach/JVMTI 系自测，统一 §5 基线数字（78→95）
  └─ 交接注明"跨进程验收禁在 DSH 沙箱内跑"

Phase 1（2–3 天）判定 + 决定性实验（与 M-A 并行）
  ├─ E0：pig2 关闭的视觉基线（面板文字/彩雷/闪电）—— 判定视觉问题是否 pig2 相关
  ├─ E2''：--wait-target 把 attach 压到 <+1 s；补丁集覆盖竞争窗口（见下），
  │        同时在 +2/+4/+6/+10 s 快照结构身份；用"同 mod 集、同 dump 参数"做 A/B/C 三组对照
  ├─ E1：provider 计数 / pig2 clinit 时序 / 是否重启
  └─ E6：env premain 可行性（含 f07 是否看见 env 注入项）

Phase 2 分发路线定选（按 Phase 1）
  ├─ E2'' 证明"可阻止且可抢"→ 产品 = 外部早注入 patcher（随包/启动器预命令）
  ├─ 否则 → E6 / `-javaagent` + pig2_agent 命名绕过；再不行才 M-B（接受一次重启）
  └─ 若 E0 显示视觉问题与 pig2 无关 → 转回本模组自身修复（另一条并发线），M-B..E 全部降级

Phase 3 M-C 规则化（patchdir spec 格式复用）+ 能力守卫仅观测
Phase 4 M-E-a 基线/检测/恢复（无窗口）
Phase 5 M-D（第二样本触发，默认不做）
```

### 4.1 E2'' 的具体设计（采纳用户方案 + 本轮补强）

**时序（用户指定）**
- `--wait-target` 常驻等待目标出现 → 有效 attach 压到 **<+1 s**（P2 受工具 JVM 启动开销限制只到 +3.28 s）；
- 补丁集在 P2 基础上补**竞争窗口**：
  - `MyLib2.killOtherXformFromMainThread()V` / `killOtherXformFromMyThread()V` / `killOtherXform()V` → void；
  - `MyLib2` 2 判定 → false；
  - `MyXformer2.transform(...)[B` → null；
  - **MyPlugin.processClass(Phase,ClassNode,Type,String) / processClass(ClassNode)** —— 第 63 行 `initializeLaunch`
    也调 `killOtherXformFromMainThread`；**但 T5c 的 `classNode is null` 崩溃教训**：先只**观测**该方法的调用/返回，
    确认安全后再纳入补丁集（本次不要默认打）。
  - 若仍不行，再考虑 T5d 的**保守集**（MyPlugin 20 个内部 `transform_*`/`makeMethodEmpty`→false，已证不崩）。

**判据（用户指定 + 补强）**
1. **结构身份观测**（核心，取代"Entity 大小"当第一判据）：在 +2/+4/+6/+10 s 快照
   `Launcher.INSTANCE.launchPlugins` 实际类型/类名/`plugins` 内容、`TransformStore.classNeedsTransforming` 对象身份 + size、
   `Launcher.classLoader` 对象身份；用日志/证据文件落盘，先钉死"谁在何时替换"。
2. **补丁生效证明**（防"true→true 无效翻转"旧坑）：`checkclasses=...MyLib2...` 在补丁后回读
   `killOtherXform` 方法体应只有单条 `return`（len=1）、`isThisNameOtherBadMOD` 常量 false；`refuse=0`。
3. **同 mod 集 A/B/C 三组 dump 对照**（已具备基线，见 `_research/04-证据/logs/2026-12-09-客户端-E0-classDump对比与mixin归属.md`）：
   - A：pig2 关闭；B：pig2 启用无补丁；C：pig2 启用 + E2'' 补丁；
   - **同一 mod 集**（`.disabled` 状态锁定）、**同一 dump 参数**、同一次会话顺序；
   - **主判据是"其它模组 mixin 哨兵是否从 A 组恢复"**（本模组 mixin 恒在，不能当判据）；Entity 字节大小只作汇总指标。
4. **我们自己的可观测性**：`ModClientForgeEvents.onRenderGuiOverlay` 回调计数、`LightningFx`/`CosmicShaders` 注册日志、
   面板文字持续时长——这些才是用户观的验收，优先级高于字节大小。
5. **本轮已确认（E0）**：pig2 关/开两种会话都能进世界、`onRenderGuiOverlay` 逐帧、无 crash；
   2.3.30 产品形态（内嵌 DLL 自附加）在 pig2 关闭时 `NATIVE` + java 钩子（`starsword-agent.log` ready/retransformed/watchdog）均成功。

**为什么不是"33 ms 再抢"**：见 §0-2 / §2.1。E2'' 的"<+1 s"价值在于**扩大安全边际**和**更早覆盖结构替换**，
而不是弥补一次"已经不存在"的迟到补丁。

> **E2'' 前置**：需要 native 侧多时刻快照能力（jniops 目前只跑一次）。最小改动：`jnioplayat=<秒>` 之外加
> `jniopsrepeat=<ms>` / `jniopsrepeatcount=<n>`（或让 `jnioplayat` 接受逗号列表），每次执行打 `jniops.run index=… at=…`；
> 再用运行者本地 TSV 读取 `Launcher.INSTANCE` → `launchPlugins`/`transformStore`/`classLoader` 的
> `System.identityHashCode` / `object:<类名>` / `size()` / `toString()`。

---

## 5. 实验清单

| 编号 | 目的 | 关键步骤 | 判定 |
| --- | --- | --- | --- |
| **E0** | 视觉问题归因 | pig2 禁用 + 2.3.30（`.JAR`），进世界看面板文字/彩雷/闪电 | 正常 → 问题属 pig2；同样异常 → 先修本模组自身 |
| **E2''** | 判定+抢占结构替换 | §4.1 | 结构身份是否被替换、何时、被谁；A/B/C 三组 dump + mixin 哨兵；补丁 body 回读证明 |
| **E1** | 服务时序/重启 | `--wait-target` + 日志 provider 数、pig2 clinit、我们服务 clinit 时间戳 | 确认是否重启、provider=4、`transformers()` 晚于 pig2 clinit |
| **E6** | env premain | `JAVA_TOOL_OPTIONS`/`JDK_JAVA_OPTIONS` + `-javaagent`（路径含 `pig2_agent`） | 新进程 premain 仍执行、f07 是否判脏、无重启循环 |
| **C7** | M-A 混合通道 | 2.3.30（含 DLL、`.JAR`）+ pig2 关/开，星辉剑打 Flashfur | `java 钩子通道已附加（hybrid…）`、`NATIVE + Java 钩子`、断根生效 |
| **E4** | 看门狗恢复 | 人为篡改 → 观测恢复时延/次数 | N 秒内恢复、无误报、30 min 无泄漏 |

---

## 6. 必须补的工程债

1. `build.gradle`：`stageNative`（DLL → `src/main/resources/starsword/native/win-x64/`）+ `distJar`
   （输出 `dist/star_sword_mod-<ver>.JAR` 大写扩展名 + sha256）。当前手敲 `jar --update` 是 M-A 卡住的直接原因。
2. 自测接线：`HybridChannelSelfTest`、`NativeLibExtractionSelfTest` 加入 `tools/agent-channel-selftest.ps1`。
3. 客户端验收脚本入库（现全在 `<client-dir>\*.ps1`）：建议 `tools/mc-client-verify.ps1 -Scenario ...`，
   对齐 `mc-native-verify.ps1` 的"自动恢复现场"纪律。
4. 基线数字/复现环境：attach 78→95；注明沙箱内 `attach`/`--wait-target` 不可用。
5. 开关落 config（`star_sword.poc.hooks`、`star_sword.agent.channel` 等）：pig2 重启会丢 `-D`。
6. dump 工件保留策略：每次 A/B/C 对照的 dump 目录 + `dump-index.tsv` + 结构快照一起归档到 `_research/04-证据/`，
   否则无法复核（§2.3 就是丢了干净基线）。

---

## 7. 风险与回退

- **一次自重启**（M-B / E6 判脏时）：验证 quickPlay/启动参数不丢；不可接受就只能走"外部 patcher"路线。
- **补丁集自检**：pig2 `MyCheck`/`MyKaizo` 有完整性自检；换版本先小步 + `checkclasses` 回读 + `refuse=0` + jar sha 不变。
- **失败回退**：所有新机制保留"关闭即回到 W2 形态（`.JAR` + 内嵌 DLL + hybrid）"的配置开关。
- **纪律**：`native/`、`tools/` 零对手名；对手规则/命名绕过只放 `_research` 或运行期配置；不改对手 jar；
  不用 StopThread/SuspendThread；不覆盖并发线（ProtectedEntityShield / OutgoingChannelGuard 等）改动。
- **TS 混用**：`killOtherXform*` 是 void = 安全面；`processClass(Phase,...)` 是接口方法 = 高危面（T5c），先观测。

---

## 8. 与交接文档的差异清单

| 交接文档 | 本评估（v2） |
| --- | --- |
| §12.3 "只要求注册早于类加载" | 不成立：`transformers()` 晚于 pig2 clinit；新增服务本身触发一次自重启 |
| §11.5 路线 2 `-javaagent` | f07 会删；但**路径含 `pig2_agent` 可绕过**（数据规则），E6 env premain 待测 |
| §12.7 实验清单 | 加 E0（视觉归因）、**E2''**（判定+抢占，替代原 E2'）、E6（env premain） |
| §9 "209 类变小 = 其它 mod mixin 被剥离" | **P2 会话反证**：dump-P2 Entity 里本模组与多模组 mixin 均在；干净基线工件缺失 → 需 A/B/C 同 mod 集重测 |
| §8.2 P1 "killOtherXform* 空实现" | **已试（P2/m3ext3）且负结果**；不能原样重跑，改 E2'' |
| §5 回归基线 attach 78 | 应为 95；跨进程用例需非沙箱环境 |
| §12.1 依赖链 M-B→M-C→M-D→M-E | 先 E0/E2'' 判定，再定 M-B；M-D 降最后；M-E 砍窗口 |

---

## 9. 后续结果（2026-12-09 19:50）

- **probe v3（serviceLookup）B/C 对照 ✅**：B-v3 首个非 null 快照 size=3 且缺 `changyuanfazheService`、与 launchPlugins 劫持同轮；
  C-v3 size=4 保留且全程不变 ⇒ `invalidOtherXformService` 结构清洗通道**存在且被 killOtherXform 补丁阻止**。
- **剥离通道已定位 ✅**：`patchdir-ext2`（5 类 15 方法）使 Entity **156,919 → 184,202 B**、mixin 哨兵 **lost 25 → 8**（8 个为
  `handler$zjh000$*`/`mixinextras$bridge$*` 的同源 hash/序号改名 artifacts，等价恢复）；
  二分（scan vs mixin）两组**各自单独都能恢复** ⇒ 剥离是 pig2 **"扫描（`MyLib2.processJarStream`/`MyPlugin.initializeLaunch`）→
  Mixin 编辑剔除（`MyMixin.onLoad/myMain/editClassNodeMethods/editMethods`）"流水线**，断开任一端即失效。
  证据：`_research/04-证据/logs/2026-12-09-客户端-E2-扩展补丁集.md` §7/§8。
- **E6 env premain 工程化 ✅**：`tools/starsword-premain-setup.ps1` + `docs/e6-env-premain-deployment.md`；agent-channel selftest 20 PASS。
- **M-A 开关落 config ✅**：`agent/AgentConfig.java`（缺文件行为不变；自重启丢 `-D` 的动机已被 E6 实验证实）。
- 可选后续：层内最小集二分（预测 `MyMixin.editClassNodeMethods/editMethods` 为核心）以收敛 patchdir；E2' 修正与 M-B/M-C 取舍按 §4 路线继续。

