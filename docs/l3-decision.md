# L3 基线来源决策：不实现（C）

> 适用版本：2.3.30 起（2.6.3 核对） · 最后核对：2026-12-14
>
> 日期：2026-12-13 · 任务：L3 的最后一层（双门之二：连续确认 + 执行）之前，先决定
> "原版字节"从哪里来。结论：**C —— 关闭 L3，不保留空壳档位**。
> 上游设计：[`共享契约保护-设计.md`](../_research/01-调研/05-攻击层级/共享契约保护-设计.md) §4。

## 1. 结论（先看这一段）

**L3 不实现。** 不是"暂时没做"，而是任务 0 的硬约束判定方案 A/B 都不可行：

| 候选 | 判定 | 原因 |
| --- | --- | --- |
| A. 构建期生成"原版 + 我方注入"整类基线 | **不可行** | 能生成、可复现，但真实运行期类经过 Mixin 后多出 `handler$…` 方法；JVMTI `RedefineClasses` 禁止删除方法，整类基线 redefine 稳定失败 |
| B. 运行期从 Forge srg 产物读 | **不可行** | 同样的结构问题；且路径/版本绑定、跨端不同，比 A 更差 |
| C. 关闭 L3 | **采用** | L2 回滚（运行期 applied 字节）+ S3′ 可逆隔离 + attachguard 已覆盖"持续未授权效果" |

**为什么不是"先做个不可达的 L3 开关"**：结构指纹会在门二之前就拒绝（运行期 structure ≠
构建期 structure），执行永远到不了；留下这样的开关等于假装有能力。按任务要求**不留空壳档位**。

**状态行**（`/starsword agent status`）：

```text
l3: unavailable(reason=no-baseline)
```

代码侧只有 [`helper/L3Availability`](../src/main/java/cn/autoforged/star_sword_mod_1785589476/helper/L3Availability.java)
的常量和 `AgentStatus.describeL3()`；没有 `star_sword.l3` 开关、没有 request/apply 入口、
没有门二状态机。门一 [`ReclaimUnlock`](../agent/src/main/java/cn/autoforged/star_sword_mod_1785589476/agent/ReclaimUnlock.java)
仍保留（已有回归），但**不接任何执行动作**；L2 的开关是 `contractl2`，与它无关。

## 2. 方案 A 的生成实验：能生成，但不能用

### 2.1 生成（通过）

从构建期已有的 SRG 产物生成"原版 + 我方注入"整类基线：

- SRG 产物：`~/.gradle/caches/forge_gradle/minecraft_user_repo/net/minecraftforge/forge/1.20.1-47.4.10/forge-1.20.1-47.4.10-srg.jar`
- 映射：`build/moddev/artifacts/namedToIntermediate.tsrg`
- 注入管线：`GuardTransformer`（`Mode.BRIDGE`，与运行期同一张 `Rules` 表）
- 目标：`net.minecraft.world.entity.LivingEntity`

实际输出：

```text
vanilla bytes=124688 structure=763cd2c9
[ss-agent] mapping loaded: 7436 classes from namedToIntermediate.tsrg
[ss-agent]   injected into m_21223_()F at BODY (named=getHealth)
[ss-agent]   injected into m_6469_(Lnet/minecraft/world/damagesource/DamageSource;F)Z at HEAD (named=hurt)
[ss-agent]   injected into m_21153_(F)V at HEAD (named=setHealth)
[ss-agent]   injected into m_21224_()Z at BODY (named=isDeadOrDying)
[ss-agent]   injected into m_6153_()V at HEAD (named=tickDeath)
[ss-agent]   injected into m_6667_(Lnet/minecraft/world/damagesource/DamageSource;)V at HEAD (named=die)
[ss-agent]   injected into m_6668_(Lnet/minecraft/world/damagesource/DamageSource;)V at HEAD (named=dropAllDeathLoot)
[ss-agent]   injected into m_7380_(Lnet/minecraft/nbt/CompoundTag;)V at TAIL (named=addAdditionalSaveData)
[ss-agent]   injected into m_7378_(Lnet/minecraft/nbt/CompoundTag;)V at HEAD (named=readAdditionalSaveData)
[ss-agent]   applied 9 injection(s) | bytes 124688 -> 125106
patched bytes=125106 sameStructure=true structure=763cd2c9
```

**SRG 名称一致性**：9 条规则全部按 `m_…` 命中，说明"构建期 SRG 产物 + MappingTable"这条路
的名字解析是对的。基线结构指纹 `763cd2c9`。

### 2.2 可复现（通过）

同一份 SRG 输入连续生成两次，字节级一致：

```text
LivingEntity.class       SHA-256 086746F24F3CDB4A46C31E2AFF7D81DC7809D6D4FBEF383CE0FC75A4CFBE6A64
LivingEntity-run2.class  SHA-256 086746F24F3CDB4A46C31E2AFF7D81DC7809D6D4FBEF383CE0FC75A4CFBE6A64
```

（运行期派生的基线是另一份：`620F35B6…`，见 §2.4。）

### 2.3 试写（失败，决定性）

用**真实运行期类**做 `redefineClasses` 试写：

- 运行期类：`build/client-run/a2-20261213/classDump/net.minecraft.world.entity.LivingEntity.class`
  （真实客户端 dump，136,479 B；该会话为 Forge 47.4.23）
- 基线：上面的构建期产物（125,106 B）
- 方式：测试 agent `premain` 拿 `Instrumentation`，隔离 loader 加载真实 dump，
  调 `instrumentation.redefineClasses(new ClassDefinition(cls, baselineBytes))`

实际结果：

```text
runtime bytes=136479 structure=e09b4a6d
baseline bytes=125106 structure=763cd2c9
sameStructure=false
modifiable=true
TRIAL result=failed class=java.lang.UnsupportedOperationException
message=class redefinition failed: attempted to delete a method
```

**根因**：`javap -p` 对比同一 dump 与 SRG 原版：

```text
runtime LivingEntity: 325 个成员/方法行，含 15 个 handler$ / localvar$ 方法
  handler$zza000$starSword$hurtHead / … / repairPersistedHealth   （我方 Mixin 14 个）
  handler$zzk000$yongye$swingCleave                                （其它模组 1 个）
SRG LivingEntity:     310 个成员/方法行，0 个 handler$
```

Mixin 把 handler 作为**方法**合并进目标类；`redefineClasses` 的新版本不能删除已有方法。
构建期"原版"基线没有这些方法，所以无论名字映射多正确，都会被 JVMTI 拒绝。

### 2.4 反证：只有"运行期字节"能 redefine

同一份运行期 dump，先套用我方 `GuardTransformer`（结构不变，9 条注入），再 redefine：

```text
vanilla bytes=136479 structure=e09b4a6d own-mixin-handlers=true
applied 9 injection(s) | bytes 136479 -> 136592
patched bytes=136592 sameStructure=true structure=e09b4a6d
TRIAL result=redefined
```

结论：**能成功的是"当前运行期字节 + 我方注入"（L2 的 applied 回滚），不是"原版字节"（L3）。**
这正是 L2 已经落地的能力，不需要再叠一层 L3。

> 版本说明：试写用的运行期 dump 是 47.4.23，基线来自 47.4.10。按任务硬约束"换版本即拒绝"，
> 这本身也会被拒绝；但**主因不是版本**：删方法错误与版本无关，且 §2.4 同一份 dump 用运行期
> 派生基线就能成功。版本锁仍然保留在 L2/基线取证路径里（`applied` 来源 + 逐类校验）。

## 3. 方案 B 为什么也不行

运行期读 Forge 的 `-srg.jar` 得到的是**同一份没有 Mixin handler 的类**；它和 A 的基线在
结构上是同一类东西，redefine 同样会"attempted to delete a method"。额外代价：

- 路径/版本绑定（开发端、生产端、不同启动器路径不同）；
- 运行期解析 MC jar 增加启动/IO 风险；
- 仍然无法覆盖"其它模组在目标类上加 handler"的情况。

所以 B 不进入实现候选。

## 4. 关闭 L3 后的替代组合

| 能力 | 载体 | 覆盖什么 | 不覆盖什么 |
| --- | --- | --- | --- |
| L2 回滚 | `ContractL2Policy` + `ContractProbe` + reclaim + `GuardTransformer` 缓存的 applied 整类字节 | 白名单成员的"语义被替换"可干跑、可执行、可验证、有限次、可 panic | 只回滚到"上次健康 applied"，不是"原版"；没有 applied 快照时 `eligible=false` |
| S3′ 可逆隔离 | `S3Quarantine` / `S3QuarantinePatch` / `S3Baseline` | 对 `UNKNOWN` 来源的 transformer 做有界、可逆的 `transform` 方法体隔离 | 不处理"对手自校验 transformer 类"；默认 dryrun |
| attachguard | native `Agent_OnAttach` hook + `GetProcAddress(...,"Agent_OnAttach")` 覆盖点 | 阻止运行期新增 Java agent（默认 block，独立基线不随 mode 降级）；GetProcAddress 覆盖点安装成功时，经该解析的 native `loadAgentPath`/`loadAgentLibrary` 也纳入覆盖 | 不覆盖不经过 GetProcAddress 的直接调用、启动期 `-agentpath` 与进程注入；状态 `covers=` 如实区分 |

**能力上限要如实写**：reclaim 到上限或不可用时，L2 只能"检测 + 上报 + 交给 L1"，
不能假装写回成功；L3 不提供"整类原版还原"。

## 5. 复现命令（本机，2026-12-13）

> 这些是任务 0 的实验件，位于 `build/t0-evidence/`（构建产物目录，不随仓库分发）。
> 关键输入都来自仓库/本机 Gradle 缓存；没有改任何产品代码。

```powershell
$jv  = (Get-ChildItem "$env:USERPROFILE\.gradle\caches\modules-2\files-2.1\org.javassist\javassist" -Recurse -Filter '*.jar' | Select-Object -First 1).FullName
$srg = "$env:USERPROFILE\.gradle\caches\forge_gradle\minecraft_user_repo\net\minecraftforge\forge\1.20.1-47.4.10\forge-1.20.1-47.4.10-srg.jar"

# 1) 生成构建期基线（两次，SHA 应一致）
javac -encoding UTF-8 -d build\t0-evidence\classes -cp "agent\build\classes\java\main;build\classes\java\main;$jv" build\t0-evidence\GenBaseline.java
java -cp "build\t0-evidence\classes;agent\build\classes\java\main;build\classes\java\main;$jv" GenBaseline $srg build\moddev\artifacts\namedToIntermediate.tsrg build\classes\java\main agent\build\classes\java\main $jv net.minecraft.world.entity.LivingEntity build\t0-evidence\baseline\LivingEntity.class
Get-FileHash build\t0-evidence\baseline\LivingEntity.class -Algorithm SHA256

# 2) 真实 redefine 试写（构建期基线 → 失败）
javac -encoding UTF-8 -d build\t0-evidence\classes -cp "agent\build\classes\java\main;$jv" build\t0-evidence\RedefineTrial.java
jar --create --file build\t0-evidence\l3trial.jar --manifest build\t0-evidence\MANIFEST.MF -C build\t0-evidence\classes .
java '@build\t0-evidence\trial.args'
# 预期：UnsupportedOperationException: ... attempted to delete a method

# 3) 反证：运行期派生基线 → 成功
java -cp "build\t0-evidence\classes;agent\build\classes\java\main;build\classes\java\main;$jv" GenBaseline $srg build\moddev\artifacts\namedToIntermediate.tsrg build\classes\java\main agent\build\classes\java\main $jv net.minecraft.world.entity.LivingEntity build\t0-evidence\baseline\LivingEntity-runtime.class build\client-run\a2-20261213\classDump\net.minecraft.world.entity.LivingEntity.class
# 把 trial.args 的 baseline 换成 LivingEntity-runtime.class 再跑
# 预期：TRIAL result=redefined
```

> 证据分层：`build/t0-evidence/` 是本地实验件（不随仓库）；真实客户端 dump 是本地证据。
> 其中"运行期多出 handler 方法 → 结构指纹不同 → 整类基线不能 redefine"这条**结构性规则**
> 由 `tools/L3BaselineTest.java` 用合成类在干净工作区复现；真实 MC 类的试写输出见 §2.3。

离线回归（不启动游戏）：

```powershell
javac -encoding UTF-8 -d build\tools-l3 -cp "build\tools-l3;build\classes\java\main;agent\build\classes\java\main" tools\L3GateTest.java tools\L3BaselineTest.java
java -cp "build\tools-l3;build\classes\java\main;agent\build\classes\java\main" L3GateTest
java -cp "build\tools-l3;build\classes\java\main;agent\build\classes\java\main" L3BaselineTest
```

## 6. 未做与风险

- **未做**：L3 门二状态机、连续 3 轮/2 轮复检、L3 执行器、L3 限次、L3 panic、基线资源打包。
  这些不是"遗留"，是 C 方案的明确不做项。
- **未做**：构建期基线 Gradle 任务（`starsword/baseline/<fqcn>.class`）。实验证明产物不可用于
  redefine，打包进 jar 只会增加体积与误导。
- **风险**：没有 L3 后，"对手持续把原版方法整段替换"只能靠 L2 的 applied 回滚（每次每小时
  有限次）+ S3′ 隔离 + L1 结果裁决；对手反复覆盖时仍可能进入拉锯，状态会显示 `EXHAUSTED`/
  `ineffective`，而不是"已还原"。
- **版本锁**：如果将来要重开 A，必须先证明目标类的运行期结构与构建期基线**逐方法一致**
  （包括 Mixin handler），并在同一 MC/Forge 版本上做真实 redefine 试写；否则仍是 C。
