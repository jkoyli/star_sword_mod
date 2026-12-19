# 对抗守卫与覆盖（star-sword）

适用：2026-12-19 之后的工作树。覆盖 P0-1（server managed）、P0-2（SelfGuard 运行期指纹）与 P0-3（客户端 0 血/假死亡屏）的实现约定。**未实机**，所有运行期效果仍需日志/客户端证据。

## 1. 先记住覆盖顺序

```text
类加载期 Mixin（进入初始字节）
  → 我方 Java agent（GuardTransformer；retransform 常被对手置空，watchdog 优先 redefine）
  → 对手 Java agent（supersteve 的 SSTransformer 对自身类返回 jar 字节）
  → 运行期对象头/类字节/数据项：谁最后成功写入谁生效
```

- supersteve 的 `AgtCallback.afterTransform` 只放行它自己 Instrumentation 的变换结果；本模组的 `retransform`/reclaim 结果可能被置空。**看 hook 计数或 `GetBytecodes` 回读，不看 transform 日志。**
- `GuardTransformer` 的 BODY 替换会覆盖同一方法里的 Mixin/其它 transformer 结果；Mixin 在这些方法上只是 fallback，不能算两套独立覆盖。
- `SelfGuard` 的资源字节比较无法发现运行期 `retransform`；必须同时走运行期指纹来源。
- 对象头换类（`ObjectClassSwap`/对手 `Unsafe`）完全在方法字节之外；类字节修好了也不能替代身份守卫。

## 2. 新增/修改 Managed 身份类时的必做项

| 类 | 位置 | 关键动作 |
| --- | --- | --- |
| `ManagedServerPlayer` | `selfguard/identity/` | 服务端身份守卫目标；已在 `Rules`、`GuardTransformer.defaultTargets()`、`MappingTable` |
| `ManagedLocalPlayer` | `client/` | 客户端身份守卫目标；同样要在 targets/rules/SRG 表中 |
| `PlayerIdentityGuard` | `selfguard/identity/` | 服务端固定恢复；失败只有日志/限频 |
| `LocalPlayerIdentityGuard` | `client/` | 客户端受保护本地玩家恢复；接入 `FakeDeathScreenGuard.tick` |
| `ObjectClassSwap` | `selfguard/identity/` | 只接受无实例字段目标；64 位 HotSpot + `sun.misc.Unsafe` |
| `IdentityGuardPolicy` | `selfguard/identity/` | exact/managed/foreign 状态与布局判定 |

任何 `Managed*` 类只要**声明了** `getHealth` / `isDeadOrDying`（哪怕只委托 super），就必须同时改：

1. `agent/.../Rules.java`：常量 + `managed_*.getHealth` / `managed_*.isDeadOrDying` 规则；
2. `agent/.../GuardTransformer.java`：`defaultTargets()`；
3. `agent/.../MappingTable.java`：内置 SRG 表；
4. 测试：[`tools/ManagedIdentityRulesTest.java`](../../../../tools/ManagedIdentityRulesTest.java)。

reobf 后覆写会改名为 `m_21223_` / `m_21224_`（`getHealth` / `isDeadOrDying`）。缺 SRG 映射的后果是规则在生产环境被判“方法不存在”并静默跳过。

**SelfGuard 与 agent 的边界**：`ManagedServerPlayer` 被列入 SelfGuard 清册，但 restore 委托给 agent（`SelfGuard.AGENT_OWNED_CLASSES`），因为它的运行期字节含 P0-1 注入，用 jar 原字节 redefine 会撤掉注入。不要把它从委托名单移走。

## 3. SelfGuard 运行期字节回读

- `SelfGuard.RuntimeDigestSource`：返回类名 → 方法字节码聚合 SHA-256；缺失项 = 不可回读，**不是未篡改**。
- 默认实现：`GuardRuntime` 反射 `dispatch.NativeCmdClient.classDigests(List)`。
- nativecmd 命令：`classdigest`（只读，**不经过危险命令开关**）；native 侧 `ss_check_class_digest` 对方法逐个 `GetBytecodes`，聚合“类名+方法数+方法名/描述符/长度/每方法 SHA-256”。
- 比较规则：资源字节与运行期指纹任一变化都判 tamper；`restore` 后用运行期指纹复核。资源字节不变、运行期被 retransform/redefine 改变时，日志为 `selfguard.tampered ... source=runtime`。
- 通道不可用时写 `selfguard.runtime.unavailable` 并回落到资源字节路径，不能声称运行期已保护。
- `ManagedLocalPlayer` 目前不进 SelfGuard 清册（client-only 且由 agent 方法层覆盖）；不要把它随意加进需要 jar 字节 restore 的清册。

自测：[`tools/SelfGuardRuntimeDigestTest.java`](../../../../tools/SelfGuardRuntimeDigestTest.java)；native 命令由 [`run-nativecmd-selftest.ps1`](../../../../native/starsword_jvmti/selftest/run-nativecmd-selftest.ps1) 覆盖（当前 129 项）。

## 4. 客户端 0 血/假死亡屏

外部 `ForceGui` 的两步：`LocalPlayer` 对象头换成 `DeathLocalPlayer`（`getHealth=0/isDeadOrDying=true/isAlive=false`），再**直接写 `Minecraft.screen` 字段**为 `SSDeathScreen`（继承 `Screen`，不是 `DeathScreen`）。所以只拦 `setScreen` 或只认 `DeathScreen` 都不够。

现有防线：

- `ManagedLocalPlayer`：受保护时 `getHealth/isDeadOrDying/isAlive` 读权威值/回退最大血量，HUD 不跟 0 血走。
- `LocalPlayerIdentityGuard`：每客户端 tick 恢复对象头到 `ManagedLocalPlayer`。
- `FakeDeathScreenGuard.looksLikeDeathScreen`：按 UI 语义识别死亡屏（`DeathScreen` 或标题/按钮翻译键 `deathScreen.*`），不按对手类名。
- `FakeDeathScreenGuard.effectiveAuthority`：受保护玩家本地血量为 0/不可读时用最大血量做假死判定兜底；`NativeDeathScreenBridge` 同步使用它。
- `AgentHooks.getHealthBody`：客户端受保护且读数 0/NaN 时回退最大血量（避免 agent 接管后 HUD 读 0）。
- `DeathPacketGuard` + `ClientPacketListenerMixin`：记录自定义载荷 `channel + varint packetId`；确认死亡语义屏/受保护后，封锁最近 1.5s 内**唯一最多且至少 2 次**的签名，后续同签名在 HEAD `ci.cancel()`。跳过 `minecraft:` 和我方通道；断线 `reset()`。

边界：

- 第一次 ForceGui 仍可能造成至多一 tick 的显示/界面；tick 修复后，后续重复包被挡。
- 只学“唯一最多”的签名；并列/单次不封锁。对手每次改 channel/id 时自动过滤学不到；根因解仍是服务端不装/封频道。
- `EOPL` 的 `SafeLocalPlayer` 由 SSThread 高频重换时仍可能拉锯；该路径返回 20 血，不是 0 血路径。
- 客户端 `LocalPlayerIdentityGuard` 是采样修复，不是互斥；没有实机时只能证明编译、静态路径与纯逻辑测试。

相关实现：[`ManagedLocalPlayer.java`](../../../../src/main/java/cn/autoforged/star_sword_mod_1785589476/client/ManagedLocalPlayer.java)、[`LocalPlayerIdentityGuard.java`](../../../../src/main/java/cn/autoforged/star_sword_mod_1785589476/client/LocalPlayerIdentityGuard.java)、[`DeathPacketGuard.java`](../../../../src/main/java/cn/autoforged/star_sword_mod_1785589476/client/DeathPacketGuard.java)、[`FakeDeathScreenGuard.java`](../../../../src/main/java/cn/autoforged/star_sword_mod_1785589476/client/FakeDeathScreenGuard.java)。

## 5. 这组改动的验证命令

```powershell
# 主代码 + agent
.\gradlew.bat compileJava :agent:compileJava -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline

# 打包（DLL 有改动/需要确认内嵌版本时显式指定）
.\gradlew.bat jar reobfJar -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline `
  "-PssNativeLib=<绝对路径>\starsword_jvmti.dll"

# 纯逻辑/规则
javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-deathpacket tools\DeathPacketGuardTest.java
java -cp "build\tools-deathpacket;build\classes\java\main" DeathPacketGuardTest

javac -encoding UTF-8 -d build\tools-test -cp "agent\build\classes\java\main" tools\ManagedIdentityRulesTest.java
java -cp "build\tools-test;agent\build\classes\java\main" ManagedIdentityRulesTest
java -cp "build\tools-test;agent\build\classes\java\main" AgentBundleTest build\libs\star_sword_mod-2.6.3.jar build\moddev\artifacts\namedToIntermediate.tsrg
java -cp "build\tools-test;agent\build\classes\java\main" MappingTableTest build\moddev\artifacts\namedToIntermediate.tsrg

# SelfGuard 路径
javac -encoding UTF-8 -cp "build\classes\java\main" -d build\tools-selfguard-digest tools\SelfGuardRuntimeDigestTest.java
java -cp "build\tools-selfguard-digest;build\classes\java\main" SelfGuardRuntimeDigestTest

# nativecmd / classdigest（DLL 路径用绝对路径）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-nativecmd-selftest.ps1 `
  -DllPath "<绝对路径>\starsword_jvmti.dll" -NoBuild
```

native 重建：`powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\build-mingw.ps1 -BuildDir native\starsword_jvmti\build-<name>`；不要用 `build-win.ps1`（MSVC-only）。重建后核对 PE 头（不是全零）和打包 jar 内 DLL SHA-256 一致。

## 6. 诊断日志关键词

- `client.identity.repair` / `client.identity.fail` / `client.identity.layout`
- `deathtrap.accel.auto-learn` / `deathtrap.accel.auto-drop`
- `selfguard.runtime.unavailable` / `selfguard.runtime.missing` / `selfguard.runtime.baseline.late`
- `selfguard.tampered ... source=runtime` / `source=both`
- `nativecmd.classdigest` / `check.bytecodes`

未取到真实客户端日志前，0 血、关屏和自动丢包都只能标 **未验证**。
