# pig2mod 2.8.3 默认设置重启与重启后 C2 崩溃：实测定位（2026-12-16）

> 适用：star_sword_mod 2.6.3 / Minecraft 1.20.1 / Forge 47.4.23 / JDK 17.0.11（Microsoft build 17.0.11+9）/ HMCL 3.16.3。
> 对手样本：`pig2mod-1.20.1-2.8.3.jar`，988,028 B，sha256 `40af7684524b479426ced039a28594ddb7efb4e872937bd9db051f771d9b5dcc`。
> 证据（不入库）：`build/pig2-default/`；初始 mods/config 备份 `build/pig2-default/backup-20261216-164314/`。
>
> 本轮没有修改运行逻辑、默认口径、版本号、`dist/` 或 tag。只新增本记录、更新 handover/索引，并更正
> `build.gradle` 与 `EarlyEntryService` 中已被实测推翻的顺序注释。

## 1. 结论摘要（先证据后结论）

### A. 默认设置下 pig2 为什么没有被拦住

**有两个同时成立、但必须分开的原因。**

1. **本次现场（2026-12-16 16:32 的实例）根本不是当前发布形态**：`mods/` 里是
   3,641,037 B 的旧主包（无内嵌 `early/star_sword_early.jar`）和 17,773 B 的旧 companion
   （无 `EarlyExecGuard` 类、无 AMN）。两个 jar 都不含 guard，因此 16:35 的崩溃子进程里
   不可能安装 `EarlyExecGuard`。这是“旧装配”问题，不是 guard 被绕过。
2. **即使使用当前 dist 的两个 jar，默认设置也存在可复现的失败**：`releasepair-pig2-1` 装上 guard 并拦下
   `MyCheckB#f01`；同样的两个 jar、同样的无参数启动，`releasepair-pig2-2` 却由 pig2 在
   `MyXformService.<clinit>` 里先启动新进程并 `halt` 老进程，**guard 根本没有安装**。
   根因是 **ModLauncher 的 `ITransformationService` provider 实例化顺序不可控**：
   ModLauncher 通过 JDK `ServiceLoader` 遍历 SERVICE 层，`Configuration.modules()` 是
   `Set.of(...)`（每个 JVM 的迭代序随机）；`Automatic-Module-Name: star.sword.early.a` 的
   “HashMap 桶 0” 假设不成立（`build.gradle` 旧注释和 handover 旧记录已更正）。
   当 `pig2xform` 先被实例化时，`MyXformService.<clinit> → MyCheck.check1 → f10 → f07(f17)`
   已扫描到我们的 `star_sword_early.jar` 并触发重启，`EarlyEntryService.<clinit>` 从未执行，
   guard 自然没有 `install.ok`。这不是 guard 的 checkExec/checkExit 被逃过，而是**安装点没有机会运行**。
   该失败已复现两次（`releasepair-pig2-2`、`releasepair-pig2-recheck-2`）；后者保留了显示
   `pig2mod` 与 `star_sword_early.jar` 同时被发现的父进程 debug 日志（见 §9）。

### B. 重启后的崩溃是什么，是否由对手导致

受控的 `releasepair-pig2-off-1`（当前 dist 两包 + pig2，显式 `-Dstar_sword.earlyguard=off`）
复现了重启子进程崩溃；16:35 的旧包子进程也保留了同一类 hs_err。两次都是：

- 崩溃线程 `C2 CompilerThread*`，Problematic frame 为 **`jvm.dll`**；
- `Current CompileTask` 都是 **`java.lang.invoke.MethodHandleImpl$CountingWrapper::maybeStopCounting`**
  （25 bytes）；不是 Java 异常、不是 pig2 的 `System.exit`、不是我们的 guard；
- 子进程命令行都带 `-DPig2.hukkatsu=true`、`-javaagent:<Temp>/pig2_agent.jar`，没有 `-Dstar_sword.*`；
- 崩溃前数秒，pig2 用运行时 redefine 改写了自己的一批类（`kakiku.pig2mod.xform.*` 与
  `kakiku.MyAgent*`，`count=2`）。

`releasepair-pig2-off-1` 的 hs_err **没有加载 `starsword_jvmti.dll`**，说明这次崩溃不是我方 native DLL
造成的；`releasepair-pig2-off-1` 的 guard 是关的，也不是 `EarlyExecGuard` 造成的。
对照：无 pig2 的 `only-ours-1` 不崩；只有 pig2、没有别的 ITS 的 `only-pig2-1` 不重启也不崩；
没有我方主包的 pig2 子进程共 7 次（旧 early 4 次 + 新 early 3 次）也没有崩（小样本）。因此当前证据支持：
**这是 pig2 自重启子进程里的 JDK C2/JVM 稳定性问题，与 pig2 的 agent/redefine 及重启链强相关；
不是对手 Java 层的显式崩溃，也不是我方 native/guard 的直接结果。** 但“pig2 的 redefine 是 C2 崩溃的
充分原因”与“我方主包只是提高了触发概率”都尚未被统计证明，不能写成已经定因。

## 2. 环境、产物与现场

### 2.1 环境

| 项 | 值 |
| --- | --- |
| 实例 | `C:\Users\luoxi\AppData\Roaming\.minecraft\versions\1.20.1-Forge` |
| 游戏/加载器 | Minecraft 1.20.1 / Forge 47.4.23（客户端） |
| Java | Microsoft OpenJDK 17.0.11+9 |
| 启动器 | HMCL 3.16.3（`launch-client.cmd` 由 `tools/mc-client-verify.ps1` 的 launch.bat 模板生成） |
| 起点 | 2026-12-16 16:39 左右；当时 git HEAD `48d1adf`、工作树干净 |
| mods 全量备份 | `build/pig2-default/backup-20261216-164314/`（341 MB）+ 同目录 `config/` 副本 |

### 2.2 产物 hash

| 产物 | 大小 | sha256 |
| --- | --- | --- |
| `dist/star_sword_mod-2.6.3.JAR` | 3,756,744 B | `0e847fb6add2dad67081c00cef5f14d76a08c81a0b4a03040326eaaa9ed5bd67` |
| 主包内嵌 `early/star_sword_early.jar` | 25,849 B | `eef5da84447239e16fe1746f6c4cc87df6cfbbb7155920ea213792657321b541` |
| `dist/star_sword_early.jar` | 25,849 B | 同上（逐字节一致） |
| 现场旧主包 `mods/star_sword_mod-2.6.3.JAR` | 3,641,037 B | `98c48ca53ab4d3bb2c4cac5c741f4744538fbfaa253c4d732f809cf056b6f6aa` |
| 现场旧 companion `mods/star_sword_early.jar` | 17,773 B | `3610ccf33d8b71937e6c35939a65dcaa5771b86d39fa89571d2db918c5e564bf` |
| pig2 样本 | 988,028 B | `40af7684524b479426ced039a28594ddb7efb4e872937bd9db051f771d9b5dcc` |

旧 companion 的 MANIFEST 无 `Automatic-Module-Name`，jar 内无 `EarlyExecGuard.class`；
旧主包无 `early/star_sword_early.jar` 条目。当前 dist 两包则分别带 guard 类与 AMN。
`dist` 的 `sha256` 记录（`star_sword_mod-2.6.3.sha256`、`star_sword_early.jar.sha256`）与上表一致。

### 2.3 启动参数与配置

- 16:32/16:36 的 HMCL 实际启动参数里**没有** `-Dstar_sword.earlyguard=*`。
- `config/star_sword/policy.state.tsv` 与 `mechanic.state.tsv` 没有 `earlyguard` 项；
  `logs` 下也没有由配置覆盖该属性的记录。
- 所有对照的失败/成功差异只随 `mods/` 中 jar 版本与显式 `-Dstar_sword.earlyguard=on|off` 变化，
  未改任何 world、Forge 配置、Java 安全策略或 `-Dstar_sword.*` 的其他项。
- 16:35 的崩溃子进程命令行由 pig2 `MyCheckB.f03/f02` 重建：保留了 pig2 agent 和 `-DPig2.hukkatsu`，
  丢掉了 `-Dstar_sword.*`；这也是重启后没有 early guard 日志的原因之一（但更早的根因是 ITS 未被加载）。

## 3. 复现与对照矩阵

### 3.1 方法

使用 `tools/mc-client-verify.ps1` 的工作区诊断副本
`build/pig2-default/tools/mc-client-verify-local.ps1`：唯一功能差异是**把备份目录改到工作区**
（原脚本写 `C:\mcv\mods-archive`，本机工作区外不可写），并给本地 `-NoMod` 增加
`-KeepEarlyWithNoMod` 以便构造“只有旧 early 作为 ITS 竞争者、没有我方主包”的对照。原
`tools/mc-client-verify.ps1` 未改。每次 run 的 `mods` 与 `config` 由 harness 备份/恢复；
任务结束再按 `backup-20261216-164314` 做最终恢复。

### 3.2 运行表

时间取自 harness wrapper 与游戏日志；`+` 表示相对启动的秒数。

| Run | 启动时间 | mods / 参数 | 老 pid → 新 pid | guard | 结果 |
| --- | --- | --- | --- | --- | --- |
| 现场旧包（16:32） | 16:32:47 marker | 旧主包 + 旧 early + pig2；无参数 | 19812 → 24512（16:35:14 hs_err） | 无 guard 类 | 子进程 C2 崩溃（原始 hs_err） |
| `oldpair-1` | 17:00:44 | 旧主包 + 旧 early + pig2；无参数 | 21860 → 25388 (+6s) | 无 | 重启；无崩溃；harness 因 120s 无日志记 STALLED，进程存活至被 kill |
| `releasepair-pig2-1` | 17:04:38 | dist 主包 + dist early + pig2；无参数 | 24016，无新 pid | `install.ok` + `blocked` pid=24016 | 无重启；存活 +131s；无崩溃 |
| `releasepair-pig2-2` | 17:10:22 | 同上两包 + pig2；无参数 | 5428 → 10448 (+6s) | **无新 install/blocked** | 重启；无崩溃；存活 +131s |
| `releasepair-pig2-recheck-1` | 17:40:02 | 同上两包 + pig2；无参数 | 7536，无新 pid | `install.ok` + `blocked` pid=7536 | 无重启；无崩溃；存活 +91s |
| `releasepair-pig2-recheck-2` | 17:41:52 | 同上两包 + pig2；无参数 | 15192 → 20144 (+6s) | **无新 install/blocked** | 重启；无崩溃；存活 +90s；父进程 debug 已保存 |
| `stale-companion-1` | 17:07:45 | dist 主包 + **旧 early** + pig2；无参数 | 6492 → 21296 (+6s) | 本次无 install；子进程内 deployer `action=updated` | 重启；无崩溃；存活 +131s |
| `releasepair-pig2-on-1` | 17:15:14 | dist 两包 + pig2；`-Dstar_sword.earlyguard=on` | 6612，无新 pid | `install.ok` + `blocked` pid=6612 | 无重启；存活 +91s |
| `releasepair-pig2-off-1` | 17:17:08 | dist 两包 + pig2；`-Dstar_sword.earlyguard=off` | 24728 → 2540 (+6s) | 无（off） | 重启；**子进程 C2 崩溃**（17:17:59） |
| `releasepair-pig2-off-2` | 17:32:09 | 同上 + off | 6624 → 12444 (+6s) | 无（off） | 重启；无崩溃；存活 +75s |
| `only-ours-1` | 17:18:40 | dist 两包；无 pig2（pig2 改 `.bak_clientverify`）；无参数 | 7832，无新 pid | `install.ok` pid=7832 | 无重启；无崩溃；存活 +92s |
| `only-pig2-1` | 17:20:50 | 仅 pig2 + 旧 disabled jar；无我方 jar；无参数 | 22836，无新 pid | 不适用 | 无重启；无崩溃；存活 +90s |
| `old-early-only-pig2-1..4` | 17:22–17:32 | 仅旧 early（17,773 B）+ pig2；`-NoMod -KeepEarlyWithNoMod` | 4/4 重启（见 §3.3） | 不适用 | 4 次均重启；**0 次崩溃** |
| `old-early-only-pig2-5..8`（实际是 **new early**，目录名为历史命名） | 17:34–17:39 | 仅 dist early（25,849 B）+ pig2，无我方主包；`-NoMod -KeepEarlyWithNoMod` | 5/6/8 重启；7 未重启 | 7：`install.ok` + `blocked` | 3 次重启子进程无崩溃；1 次 guard 先装、无重启 |

> `releasepair-pig2-2` 的 `mods/star_sword_early.jar` 是 25,849 B / `eef5da…`，主包是 3,756,744 B / `0e847f…`；
> 备份目录 `mods-archive/mc-client-verify-20261216-171018/star_sword_early.jar` 同样是 25,849 B。
> 因此这次失败不是“旧 companion”造成的。默认 dist 两包 + pig2（无参数）共 4 次：2 次 guard 先装
> （`releasepair-pig2-1`、`releasepair-pig2-recheck-1`），2 次 pig2 先（`releasepair-pig2-2`、
> `releasepair-pig2-recheck-2`）。再把 §3.3 的 4 次“新 early、无主包”默认运行合并，**8 次里 5 次 pig2 先、
> 3 次 guard 先**；这是“顺序竞争是高频问题”的直接证据，不是一次偶发。

### 3.3 无我方主包的 pig2 对照

这 8 次都没有部署我方主包，子进程没有我方主包/native；`ModDirTransformerDiscoverer.candidates` 被 pig2 agent
过滤为仅 pig2mod，因此子进程也不加载 early。注意目录名 `old-early-only-pig2-*` 是历史命名：1–4 确实是旧
early（17,773 B）；5–8 起跑前的 harness 备份目录（如 `mc-client-verify-20261216-173401`）里 early 是
25,849 B / `eef5da…`，所以 5–8 是 **dist 新 early、无主包** 的默认形态，不能算旧包对照。

| Run | mods 中的 early | 老 pid → 新 pid | 重启 | 崩溃 | guard |
| --- | --- | --- | --- | --- | --- |
| 1 | 17,773 B 旧包 | 12660 → 20284 | 是 | 否（+92s） | n/a |
| 2 | 17,773 B 旧包 | 24716 → 22156 | 是 | 否（+77s） | n/a |
| 3 | 17,773 B 旧包 | 18896 → 20788 | 是 | 否（+76s） | n/a |
| 4 | 17,773 B 旧包 | 5336 → 9704 | 是 | 否（+77s） | n/a |
| 5 | 25,849 B 新包 | 12680 → 21332 | 是 | 否（+77s） | 无本次 install（pig2 先） |
| 6 | 25,849 B 新包 | 7788 → 22820 | 是 | 否（+77s） | 无本次 install（pig2 先） |
| 7 | 25,849 B 新包 | 19340，无新 pid | 否 | 否（+76s） | `install.ok` + `blocked` pid=19340 |
| 8 | 25,849 B 新包 | 12260 → 19664 | 是 | 否（+77s） | 无本次 install（pig2 先） |

这组数据有两个用途：

- 5–8 复现了**即使没有我方主包、只有新 early 与 pig2，默认下也会发生 provider 顺序竞争**（3 次 pig2 先、
  1 次 guard 先）；说明 A 的顺序问题不依赖主包。
- 7 次 pig2 子进程（1–4、5、6、8）都没有我方主包/native，**0 次崩溃**；这是 B 的排除性对照，但样本量
  不足以断言“无我方主包时崩溃率就是 0”。

## 4. A 的假设逐条判定

| # | 假设 | 判定 | 证据 |
| --- | --- | --- | --- |
| 1 | `mods/` 里 early 是旧包；新主包没有覆盖它 | **对 16:32 现场成立；对“deployer 不覆盖”不成立** | 旧主包无内嵌 early、旧 early 无 guard；`stale-companion-1` 中 dist 主包在子进程写出 `entry.companion.deploy action=updated ... bytes=25849`（`build/pig2-default/runs/stale-companion-1/star_sword_entry.log`）。`EarlyCompanionDeployer` 对内容不同的目标执行替换。 |
| 2 | 首启只有主包，companion 尚未部署 | **未验证**（不是本次现场形态） | 本轮没有单独跑“只放 dist 主包”矩阵项；留作未取到/跳过。 |
| 3 | 启动参数或配置禁用了 guard | **否** | 16:32 的 HMCL 参数无 `-Dstar_sword.earlyguard`；`policy.state.tsv` 无该键；`-on` 能装、`-off` 关闭，行为与属性一致。 |
| 4 | guard 已安装但被绕过 | **否**（失败运行未安装） | `releasepair-pig2-2` 没有 pid=5428/10448 的 `install.ok`/`blocked`，marker 仍是 17:04:40；`oldpair-1`、`stale-companion-1` 同。 |
| 5 | 我方 native DLL 或 guard 导致 B | **否（针对崩溃子进程）** | 见 §5；`off-1` 的 hs_err 没有加载 `starsword_jvmti.dll`，且 guard 关闭。 |

补充的父进程证据：失败的 `recheck-2` 的 `parent-debug-1.log.gz` 显示
`Found additional transformation services ... [pig2mod][star_sword_early.jar]`；成功的 `recheck-1`
更显示 `Found transformer services : [mixin,pig2xform,fml,star_sword_earlyentry]`、先 `Loading service pig2xform`
再 `Loading service star_sword_earlyentry`，但 guard 仍然先安装。**日志中的服务表/列表顺序不是 provider
实例化顺序**；这也排除了“没有扫到 early jar”的解释。

更细的“调用栈/code source”问题：失败的运行里**没有 `checkExec/checkExit` 调用可看**，因为
`EarlyExecGuard` 类未初始化；因此不存在“从哪条路径、哪个 code source 逃过”的答案。成功拦下的运行里，
调用栈是 `EarlyExecGuard$Manager.checkExec` ← `ProcessBuilder.start` ← `MyCheckB.f01` ← `MyCheckB.f03`
← `MyCheck.check1` ← `MyXformService.<clinit>`（`releasepair-pig2-1/star_sword_early_guard.log`）。

## 5. B 的崩溃取证与归因

### 5.1 两份 hs_err

| 项 | 原始现场（16:35） | 受控 `off-1`（17:17） |
| --- | --- | --- |
| pid / elapsed | 24512 / 48.49s | 2540 / 48.10s |
| 崩溃线程 | `C2 CompilerThread4` | `C2 CompilerThread6` |
| Problematic frame | `V [jvm.dll+0x34c2d9]` | `V [jvm.dll+0x68f9b1]` |
| CompileTask | `MethodHandleImpl$CountingWrapper::maybeStopCounting (25 bytes)` | 同左 |
| 子进程命令行 | `-DPig2.hukkatsu=true -javaagent:<temp>/pig2_agent.jar` | 同左 |
| pig2 自身类 redefine | 32.52–32.85s 一批 | 45.96–47.02s 一批（`MyXformService`、`MyCheck`、`MyAgent` 等，`count=2`） |
| `MyNative*.dll` | 7.24s / 32.92s 加载 | 8.70s / 47.15s 加载 |
| `starsword_jvmti.dll` | 37.69s 加载 | **未加载** |
| 我方 guard | 无（旧包无 guard） | 显式关闭，无 `install.ok` |
| 我方主包 Java 线程 | 有（旧主包） | 有（`StarSword-GuardRuntime` 等），native 未加载 |

原始 hs_err 与受控 hs_err 分别在：
`build/pig2-default/observed-before/hs_err_pid24512.log`、
`build/pig2-default/runs/releasepair-pig2-off-1/hs_err_pid2540.log`。
`replay_pid24512.log` 与 `replay_pid2540.log` 也已随备份保留。

### 5.2 对照能证明什么

| 对照 | 结果 | 能证明 |
| --- | --- | --- |
| 无 pig2（`only-ours-1`） | 92s 存活，0 crash | 我方两包单独不触发该崩溃 |
| 仅 pig2（`only-pig2-1`） | 90s 存活，无重启 | 没有别的 ITS 时 pig2 不进入重启链，也不崩 |
| 无我方主包的 pig2 子进程（旧 early 4 次 + 新 early 3 次；新 early 另 1 次 guard 先装、无 child） | 7 次 child 均未崩 | 至少在这 7 次子进程样本里，没有我方主包/native 也能进入 pig2 子进程；未看到崩溃 |
| 有 pig2 + 我方主包、重启后的子进程 | 2 次 C2 崩溃 / 7 次重启子进程（含原始现场与 `off-1`） | 崩溃只出现在 pig2 重启子进程；我方主包是否存在可能影响触发率，但样本不足以定因 |
| `off-1` | guard off、native 未加载，仍 C2 | 排除 guard 与我方 native DLL 是这次崩溃的直接原因 |

### 5.3 归因口径

- **直接原因（PASS，证据充分）**：JDK 17.0.11 C2 编译器线程在编译
  `java.lang.invoke.MethodHandleImpl$CountingWrapper::maybeStopCounting` 时访问违例，fault 在
  `jvm.dll`，无 Java 异常栈；属于 JVM 内部崩溃。`crash-reports` 为 0，只有 hs_err；没有 pig2 或我方的
  Java 级 `System.exit`/异常。
- **不是对手“主动崩溃”**：没有证据表明 pig2 调用了能直接造成该 C2 崩溃的 Java API；崩溃也不是
  `checkExec/checkExit` 被绕过后由我方 guard 触发。
- **与对手强相关**：只有 pig2 自重启子进程出现；其 `-javaagent:pig2_agent` 与 `-DPig2.hukkatsu` 存在；
  两次崩溃前都有 pig2 自身类的运行时 redefine；pig2 的 `MyNative` 也在加载。没有 pig2 的重启，
  本机对照没有观察到同类崩溃。
- **未定**：pig2 redefine 与 JDK C2 bug 的因果、我方主包（尤其 MethodHandle/agent 初始化）是否只是
  提高了触发概率、JDK 升级是否消除。现有样本不能把“完全由对手负责”写成结论，也不能证明是我方代码造成。

## 6. 修复状态与方案

### 6.1 本轮不做的“修复”

A 的两个原因都不是可安全地“改一行”的缺陷：

1. 旧装配问题：需要用户把两个 jar 都换成当前发布包；旧主包没有内嵌 early，代码侧无法在本次启动中变出
   guard 类。
2. provider 顺序问题：AMN 不能保证顺序；要让 guard 先于 pig2 安装，需要改运行入口或改变 ITS 暴露方式。
   两种方案都会改变发布/启动形态或依赖对手的扫描实现，不能当作小补丁悄悄合入。

因此本轮**没有改 EarlyExecGuard 默认值、没有改 attachguard/jvmtilock/injectguard 等默认口径、没有
改版本、dist 或 tag**。`build.gradle` 与 `EarlyEntryService` 仅更正了错误的顺序注释，不改变运行行为。

### 6.2 可行方案（需要用户选择）

- **方案 1（发布形态/模块描述符，最接近“两包 + 无参数”）**：
  把 early jar 从“自动模块 + `META-INF/services/...ITransformationService`”改成显式
  `module-info.class` 的 `provides`（同时去掉该 `META-INF/services` 文件）。ModLauncher 的
  `ModDirTransformerDiscoverer` 从 `SecureJar.moduleDataProvider().descriptor().provides()` 发现它；
  pig2 的 `f17` 只做 `new JarFile(...).getEntry("META-INF/services/cpw.mods.modlauncher.api.ITransformationService")`，
  因此不会再因我方 jar 触发重启。**风险/边界**：这是避开 pig2 的检测，不是让 guard 必然先安装；
  若 pig2 被别的 ITS（如 r300）触发，顺序竞争仍在。需要改构建、可能影响 `PluginJarScanner` 对
  `META-INF/services` 的解析，未在本次实现或验证。
- **方案 2（真正的 pre-ITS guard；2026-12-16 晚已实现为可选，见 §11）**：由启动器/安装器在 JVM 启动时以 `-javaagent`/`-agentpath`
  加载一个 premain，在 ModLauncher 之前安装 guard。这是唯一能覆盖“pig2 先实例化”的路线。
  **代价**：必须改启动参数/安装器；pig2 的 `f07` 会检查外部 agent，从而再次尝试重启，但此时 guard
  已安装，可以拦下它的 `exec/exit`。需要用户确认是否接受此发布形态。
- **方案 3（B 的缓解）**：升级客户端 JDK（17.0.11 之后的 17u 或 21）并重复 `off` 对照，确认 C2 崩溃
  是否消失；或在 pig2 存在时阻止其重启（同方案 1/2）。JDK 升级不能替代 A 的顺序修复。

## 7. PASS / FAIL / SKIP / 未取到

**PASS**

- dist 两包 hash 与主包内嵌 early 一致；旧主包无内嵌 early、旧 early 无 guard 类。
- 当前 dist 两包在 `releasepair-pig2-1`、`releasepair-pig2-recheck-1`、`releasepair-pig2-on-1`、
  `only-ours-1` 中安装 guard；`releasepair-pig2-1`、`recheck-1`、`on-1` 的 `MyCheckB#f01` exec 被拦
  （`star_sword_early_guard.log`）。
- 显式 `-off` 时 guard 不安装，pig2 可以重启；显式 `-on` 时本次运行 guard 安装并拦截。
- 仅 pig2、无其他 ITS 时不重启、不崩溃。
- `off-1` 的 C2 崩溃有 hs_err，子进程没有加载我方 native；16:35 原始 hs_err 同 signature。

**FAIL**

- “默认设置下 guard 一定安装并拦住 pig2”：`releasepair-pig2-2` 与 `releasepair-pig2-recheck-2` 使用同一对
  dist 包、无参数，仍然重启；guard 无新 `install.ok`/`blocked`。两者的父进程 debug 均显示 early jar 被发现。
- “AMN 保证 provider 先于 pig2”：被上述运行与 JDK `Set.of` 随机迭代推翻；旧注释已更正。

**SKIP / 未取到**

- SKIP：只放 dist 主包的首启形态（未跑）；in-world 场景、长时间 soak、真实服务端矩阵（本轮聚焦客户端默认）。
- 未取到：`releasepair-pig2-2` 的**父进程** `debug-1.log.gz` 未在后续日志轮转前复制（但其
  “Found additional transformation services … pig2mod … star_sword_early.jar” 行已在现场读取；
  当前仅保留该行与子进程日志，未保留完整 parent gz）；Windows 事件查看器/WER 未收集；
  JDK 未生成 minidump（hs_err 明确 “No core dump will be written”）；7 次无我方主包子进程均未崩，
  无法对“无主包时崩溃率”作统计结论。

## 8. 复现步骤（只读原脚本，未改产品）

1. 备份 HMCL 实例 `mods/`、`config/`（本轮备份 `build/pig2-default/backup-20261216-164314/`）。
2. 确认 `mods/` 只有测试用 pig2、`star_sword_early.jar`、主 JAR；记录三者 sha256（见 §2.2）。
3. 先跑默认发布形态（两包 + pig2，无参数）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File build\pig2-default\tools\mc-client-verify-local.ps1 `
  -Scenario custom -ModJar dist\star_sword_mod-2.6.3.JAR `
  -MonitorSec 90 -PostWorldSec 20 -HardTimeoutSec 60 -StallSec 150 -SkipMixinCoverage `
  -OutDir build\pig2-default\runs\releasepair-recheck
```

   重复 ≥2 次。每次看：`wrapper.log` 的 `SELF-RESTART`、`summary.md`、`logs/star_sword_early.marker` 的 pid、
   `logs/star_sword_early_guard.log` 是否有本次 pid 的 `install.ok`/`blocked`。失败 run 的表现为
   “有新 pid、没有本次 guard 行、marker 还是上一轮”。
4. `off` 对照：在上面命令加 `-ExtraJvmArgs '-Dstar_sword.earlyguard=off'`；`on` 对照把 `off` 换成 `on`。
5. 仅我方对照：加 `-Scenario baseline -AdversaryJarRegex '^pig2mod-.*\.jar(\.bak_clientverify)?$'`。
6. 仅 pig2 对照：加 `-NoMod`（本地 harness 会移除 `star_sword_early.jar` 与主包）。
7. 无我方主包、只让旧 early 触发 pig2：把 `star_sword_early.jar` 换成本轮 17,773 B 旧包，再加
   `-NoMod -KeepEarlyWithNoMod`。
8. 结束后按备份恢复 `mods/` 与 `config/`；不要提交 pig2、日志、`build/` 证据。

> 说明：`mc-client-verify-local.ps1` 是诊断副本，原 `tools/mc-client-verify.ps1` 未改；诊断副本把备份目录
> 改到工作区并增加 `-KeepEarlyWithNoMod`，不改游戏/模组行为。运行前确认没有遗留游戏进程；harness 会
> 在结束时 kill 并恢复它自己备份的 star_sword 文件。

## 9. 证据索引

- 初始现场：`build/pig2-default/observed-before/`（原始 `hs_err_pid24512.log`、`replay_pid24512.log`）。
- 运行目录：`build/pig2-default/runs/<run>/`，各有 `wrapper.log`、`summary.md`、`launch-args.txt`、
  `star_sword_early.marker`、`star_sword_early_guard.log`（如有）、`star_sword_entry.log`、
  `latest.log`、`debug.log`、`hs_err_pid*.log`（如有）。
- 失败 run 的父进程证据：`build/pig2-default/runs/releasepair-pig2-recheck-2/parent-debug-1.log.gz`，
  内含 `Found additional transformation services from discovery services: [...pig2mod...][...star_sword_early.jar]`；
  证明 early jar 已被发现，失败不是“没扫到 jar”。
- 成功 run 的父进程证据：`build/pig2-default/runs/releasepair-pig2-recheck-1/parent-debug-2026-12-16-1.log.gz`
  同时显示 `Found transformer services : [mixin,pig2xform,fml,star_sword_earlyentry]`、`Loading service pig2xform`
  再 `Loading service star_sword_earlyentry`，而该 run 的 guard 仍先安装。**日志列表顺序不是 provider 实例化顺序**，
  这直接反驳了“按 HashMap/list 顺序先装”的解释。
- 初始备份：`build/pig2-default/backup-20261216-164314/`。
- 旧包测试输入：`build/pig2-default/inputs/star_sword_mod-2.6.3-old.JAR`、`star_sword_early-old.jar`。
- pig2 只读副本/反编译：`build/pig2-2.8.3/`（不入库）。

## 10. 遗留风险

1. **A 的顺序竞争仍未修**：当前默认发布形态在部分 JVM 启动中先跑 pig2，guard 无法安装。用户看到的
   “默认设置下重启”可能就来自这里，也可能是旧装配；两者都需要处理。
2. **B 的 C2 崩溃仍未消除**：已确认不是 guard/我方 native 的直接产物，但 pig2 重启子进程仍可能崩溃；
   在 A 修好之前，任何允许 pig2 重启的路径（`off`、旧包、对手其他触发）都可能进入该子进程。
3. **不要用 `-Dstar_sword.earlyguard=on` 掩盖 A**：它只在 `EarlyEntryService.<clinit>` 有机会执行时
   才生效；若 pig2 先完成 provider 实例化，`on` 同样无效（`releasepair-pig2-2` 是无参数运行，
   但顺序相同）。
4. 旧主包没有内嵌 companion，无法通过“重启前自动部署”补救；安装说明必须明确**两个 jar 都是当前
   构建产物**（README 已写明；本轮实测再次证明旧包会绕过 guard）。

## 11. 2026-12-16 晚：方案 2 已实现为可选 premain（源码；未改 v2.6.3 发布包）

- **实现**：`src/early/java/cn/autoforged/star_sword_early/EarlyPremain.java` + `build.gradle` earlyJar manifest
  增加 `Premain-Class: cn.autoforged.star_sword_early.EarlyPremain`。启动参数加
  `-javaagent:<gameDir>/mods/star_sword_early.jar` 时，`EarlyExecGuard` 在 ModLauncher/ITS 之前安装；
  `-Dstar_sword.earlyguard=off`（或 `star_sword.earlyentry=off`）仍可关。该 jar 同时仍可作为 ITS 被
  service layer 加载；provider 的 clinit 会看到已有 SecurityManager，记 `install.skip reason=existing-security-manager`
  并继续写 marker/起 helper。
- **实机验证（`build/client-run/premain-pig2-1`、`premain-pig2-2`，不入库）**：当前 `build/dev-dual` 两包
  （early jar 26,723 B / sha256 `cefa1fead956a4e4144d772fc2a25380f7b376f95dc624e873cc425426ff36a8`，带
  `Premain-Class`；主 jar sha256 `42b9f75f…`）+ pig2，`-javaagent:<gameDir>/mods/star_sword_early.jar`，
  无其他参数：
  - guard 在进程启动即 `install.ok windowSec=forever`（11:36:13.906 / 11:38:39.366），远早于 marker
    （11:36:23.753 / 11:38:43.269）；
  - pig2 `MyCheckB#f01` 的 exec 被拦（11:36:17.448 / 11:38:43.428 及后续多次），`SELF-RESTART=False`，
    存活 +127s / +126s；marker `entry=its`、helper `prestart=ok`；两次 `in-world=False`（未传 QuickPlay），
    harness `PASS(wrapper checks)=False`，核心启动/拦截项 PASS；
  - 后期 `ServiceTableGuard` 的反射 ServiceLoader 再次触发了 pig2 的 clinit（`MyXformService.<clinit>` →
    `f03` → `f01`），同样被 premain 的 guard 拦下（同一 pid 的 `blocked=exec` 栈）。
- **结论（当时口径）**：无参数的 default 形态仍是 8 次 5 次 pig2 先（§3），无法保证；要可靠阻止重启，当时
  必须在每次 JVM 启动时带 `-javaagent:<gameDir>/mods/star_sword_early.jar`（客户端 HMCL/启动器 JVM 参数；服务端
  `user_jvm_args.txt`）。它只是把 guard 的安装提前到 ModLauncher 之前，不依赖对手类名/方法名。
  后续 §13 已为**客户端**补上无参数稳定先手（IWP）；premain 仍是服务端/early window 关闭时的可靠路径。
- **发布状态**：v2.6.3 已打 tag 并有 GitHub Release（`0e847f…` 主包 + `eef5da…` early；不含 premain）；
  本改动只在新源码/dev-dual，**不要覆盖已发布 tag/资产**；若要把可靠的 premain 路径交付用户，需要新版本
  （例如 2.6.4）并同步 dist/README/安装说明/启动参数生成引导（待用户决定）。
## 12. 顺序的精确决定链（JDK 17 源码 + 最小复现，2026-12-16 晚）

> 目的：回答“到底是什么决定 provider 实例化先后”。结论：**不是** Forge/Minecraft、jar 文件名或
> `Automatic-Module-Name` 排序；是 JDK 17 模块层 `ServicesCatalog` 的顺序，实际由
> `ModuleLayer.nameToModule`（`HashMap<String,Module>`）的桶序决定；在**只有 2 个 SERVICE 层模块**时，
> 我方与 pig2 的模块名在容量 4 的 HashMap 里**同桶（bucket 0）**，于是退化成插入序，而插入序来自
> `Configuration.modules()`/`Resolver.finish` 的随机 HashMap 迭代序 → 每次 JVM 随机。

### 12.1 源码链（JDK 17.0.11+9，`lib/src.zip`）

1. ModLauncher：`TransformationServicesHandler.discoverServices` 用
   `ServiceLoader.load(serviceLayer, ITransformationService.class)` + `ServiceLoaderUtils.streamServiceLoader(...)`
   （`build/timing-verify/modlauncher-decompiled/.../TransformationServicesHandler.java:124`）。`ServiceLoader.stream()`
   按 provider 迭代顺序 `get()`；`Loading service ...` 日志在 `TransformationServiceDecorator.onLoad`（不是实例化序），
   `Found transformer services : [...]` 是 `serviceLookup`（HashMap）的 keySet 序，也不是实例化序。
2. JDK `ServiceLoader`：`LayerLookupIterator.providers(layer)` = `ServicesCatalog.findServices(serviceName)`
   （`java.base/java/util/ServiceLoader.java:929-931`）；先 SERVICE 层、再逐父层（`:943-951`）。`ServiceLoader.java` 行号按本机 JDK 17.0.11 src.zip。
3. `ModuleLayer.getServicesCatalog()` 惰性建 catalog，按 `nameToModule.values()` 顺序 `register(m)`
   （`java.base/java/lang/ModuleLayer.java:935-947`）；`ServicesCatalog` 每个服务是 `CopyOnWriteArrayList`
   （`java.base/jdk/internal/module/ServicesCatalog.java:99-112`），`findServices` 返回该列表；所以 provider 顺序
   = `nameToModule` 的迭代顺序。
4. `nameToModule` 是 `Module.defineModules` 里 `new HashMap<>(cap)`，`cap=(int)(numModules/0.75f+1.0f)`，
   然后按 `resolvedModules` 数组顺序 `put`（`java.base/java/lang/Module.java:1133-1143,1185`）。HashMap 迭代：
   先桶号（`spread(name.hashCode()) & (tableCapacity-1)`）升序，同桶按插入序。
5. `resolvedModules = cf.modules().toArray(...)`；`Configuration.modules = Set.of(moduleArray)`
   （`java.base/java/lang/module/Configuration.java:140-156`），`moduleArray` 按 `resolver.finish(this).keySet()`
   顺序（`Resolver.makeGraph` 是 `HashMap<ResolvedModule,Set<...>>`，`ResolvedModule.hashCode() = cf.hashCode() ^ mref.hashCode()`，
   `Configuration`/`ModuleReference` 为标识哈希，见 `Resolver.java:499-506`、`ResolvedModule.java:118-119`）。
   更直接的是 `Set.of`：
   - 2 个模块 → `ImmutableCollections.Set12`；其 `iterator()` 用全局 `REVERSE` 翻转 `e0/e1`
     （`ImmutableCollections.java:819-841`），`REVERSE` 由 `SALT32L` 最低位决定、`SALT32L` 由
     `System.nanoTime()` 派生（`:66-87`）→ 即使 2 个模块，`cf.modules()` 顺序也随 JVM 翻转；
   - ≥3 个模块 → `ImmutableCollections.SetN`，按 `SALT32L` 散列/反转决定迭代序（`:899-990`）。
6. 即：`ServiceLoader` 顺序 = `nameToModule`（HashMap）桶序 = 模块名 hash 桶 + 同桶插入序（插入序 = 随机
   `cf.modules()` 数组序）。**所有随机性在 JDK 模块层，不在游戏源码。**

### 12.2 关键数值（本机 JDK 计算，`String.hashCode()` 后 `h^(h>>>16)`）

| 模块名 | spread 桶@4 | @8 | @16 | @32 | @64 | @128 | @256 | @512 | @1024 |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `star.sword.early.a`（我们的 early） | **0** | 0 | 0 | 0 | 32 | 32 | 160 | 416 | 928 |
| `pig2mod`（pig2mod-1.20.1-2.8.3.jar 自动模块） | **0** | 4 | 4 | 20 | 52 | 52 | 180 | 436 | 436 |

- 现场父 debug 的 `Found additional transformation services` 只有两个路径：`pig2mod-1.20.1-2.8.3.jar` 与
  `star_sword_early.jar`。SERVICE 层 `numModules=2` → `Module.defineModules` 的 `nameToModule` HashMap 容量 4
  → 两个名字**都在 bucket 0** → 同桶插入序随机 → 8 次 5 次 pig2 先、3 次 guard 先。
- 之前 3 模块探针（`aaa_probe.jar`/`!zzz_probe.jar`/early 等）为何看起来“桶序稳定”：模块数 ≥3 时容量 ≥8，
  名字落在不同桶，桶序压过插入序（并且探针的 `cf.modules()` 序在容量 8 时不再影响这两者的相对序）。
- 只要 SERVICE 层有 ≥3 个模块（容量 8..512），我们的模块名桶号 0 就稳定小于 pig2 的桶号 4/4/20/52/52/180/436
  → 我方 provider 在 pig2 前实例化；容量 ≥1024（≥768 个 SERVICE 层模块）时反过来，实际不常见。

### 12.3 最小复现（JDK 17，本机 `build/ordertest2/`，不入库）

构造一个只含 2 个模块的 `ModuleLayer`（`pig2mod-1.20.1-2.8.3.jar`、`star_sword_early.jar`，分别提供
`java.util.spi.ToolProvider`），`ServiceLoader.load(layer, ToolProvider.class)` 观察 provider 顺序：
- **2 个模块**：8 次独立 JVM 中 `cf.modules()` 顺序在 `[pig2mod, star.sword.early.a]` 与反向之间变化（`Set12` 的
  `REVERSE` 每 JVM 翻转），provider 顺序每次都与 `cf.modules()` 顺序一致（`p.P` 先或 `e.E` 先）；容量 4 下两名同桶，
  HashMap 迭代退化为插入序。
- **加第 3 个模块**（`zzz_dummy.jar`，模块 `zzz.dummy`）：8 次独立 JVM 中 `cf.modules()` 仍随机，但 provider
  顺序 8/8 都是 `e.E` → `p.P` → `d.D`（桶 0、4、…），与源码推导一致。

### 12.4 推论（可选方案，尚未做真机验证）

- **只放两个 jar、无参数时改模块名无用**：容量 4 时 pig2 已占 bucket 0（最小桶），任何新名字要么同桶
  （仍靠随机插入序）、要么落 1..3（排在 pig2 后）。无法靠 `Automatic-Module-Name` 保证先手。
- **可能让“默认无参数”确定化的一条路**：在 `mods/` 里再提供一个**独立、无害的第三模块**（jar 含
  `ITransformationService` / `IModLocator` / `IDependencyLocator` / `ImmediateWindowProvider` 服务之一，
  使用唯一包名/模块名），使 SERVICE 层模块数从 2 变 ≥3 → HashMap 容量 8 → 我们的模块桶 0 稳定先于 pig2 桶 4。
  - 这是利用 JDK 内部 HashMap 容量/桶碰撞的“填充模块”技巧，脆弱：依赖模块数/容量/模块名 hash/JDK 版本；
    其他模组服务 jar 会改变容量（8..512 内仍对我方有利，≥1024 可能反转）；stub 不能与现有模块同包。
  - 可在发行中随附第三个 jar（或由主包的 companion deployer 下一轮部署）；本轮**未实现、未做真机验证**。
- **稳健方案仍是启动参数 premain**（§11，已实现并两次真机验证）：`-javaagent:<gameDir>/mods/star_sword_early.jar`
  在 ModLauncher 前装 guard，不依赖模块顺序。
- 这也说明 `build.gradle`/文档里原来“AMN 桶 0 保证先手”的结论是**在 2 模块场景漏看了容量 4 的同桶碰撞**；
  保留 AMN 仅稳定模块名。
- 后续（§13）已在**客户端**实现更早的 IWP 钩子：它不依赖第三个模块，也不依赖启动参数；本节“填充模块”
  方案未实现，也不再是首选。

## 13. 2026-12-16 晚：IWP 早钩子让客户端无参数稳定先手（仿 echoes-of-legend）

- **参考对象**：`_research/07-其他模组拆解分析/echoes-of-legend/` 的 `EchoWindowProvider`（`ImmediateWindowProvider`）。
  它稳定在 pig2 前的关键不是 ITS 排序，而是 Forge 提供了一个比 ITS 更早的枚举点——IWP。
- **Forge 链（本机 47.4.23 `fmlloader` javap 核对）**：`ModDirTransformerDiscoverer.earlyInitialization` 调用
  `ImmediateWindowHandler.load`；后者在 `forgeclient*` 且 early window 开启时，用
  `ServiceLoader.load(serviceLayer, ImmediateWindowProvider.class)` 枚举 IWP。此调用发生在 ModLauncher
  `discoverServices` 实例化任何 `ITransformationService` **之前**；IWP provider 只要被枚举/实例化，其
  `<clinit>` 就执行。默认配置要到 `fmlearlywindow`（父层）才匹配，而 SERVICE 层的 IWP provider 先被遍历，
  因此不要求我们成为唯一/匹配的窗口 provider。
- **实现**：`src/early/java/cn/autoforged/star_sword_early/EarlyWindowHook.java` 实现
  `ImmediateWindowProvider`（`name()="star_sword_early"`，永不被选中，所有窗口方法无操作）；其 `<clinit>`/构造器调用
  `EarlyExecGuard.installIfEnabled()`，再调用 `EntryActivation.activateOnce("its", null)`，使 guard、marker、
  `star_sword.earlyentry` 属性、T-1 helper 预启动都在 ITS provider 实例化之前开始。服务声明文件：
  `early-resources/META-INF/services/net.minecraftforge.fml.loading.ImmediateWindowProvider`。
  `EarlyEntryService` 的 clinit 仍保留且幂等（服务端/early window 关闭时兜底）；premain 也保留为可选。
- **真机验证（`build/client-run/iwp2-pig2-1`、`iwp2-pig2-2`，不入库；当前 dev-dual：early 28,922 B
  sha256 `eea279ad…`、main 3,759,390 B sha256 `4e1e94c1…`）**：
  - 场景：mods 仅 pig2 + early + main（SERVICE 层模块 = pig2、early 共 2 个；r300 已 `.disabled`），
    **无 `-javaagent`/`-agentpath`**；
  - `[star_sword:timing]` 在 `Loading ImmediateWindowProvider fmlearlywindow` 之后、**`Trying GL version 4.6`
    之前**输出（12:35:49.860 / 12:38:16.281）；guard `install.ok` 同一时刻（12:35:49.854 / 12:38:16.271）；
  - pig2 `MyCheckB#f01` 的 exec 被拦（12:35:54.366 起多次）；`SELF-RESTART=False`；存活 +126s / +127s；
  - marker/helper `entry.prestart=ok`（tookMs=4018 / 4182），`in-world=False`（未传 QuickPlay）。
  - 另两轮仅装 guard 的 IWP 变体（`iwp-pig2-2/3`，同样 2 模块无参数）：guard `install.ok` 分别为 12:28:07.031、
    12:33:03.330，早于 ITS timing 12:28:14.420、12:33:04.050；pig2 exec 均被拦、无重启。
- **边界/观察**：
  - IWP 只在客户端 `forgeclient*` 且 early window 未禁用时执行；专用服务端不枚举 IWP，仍走 ITS clinit
    （best-effort）或 premain。`star_sword_early.jar` 仍带 `Premain-Class`。
  - 少数 pig2 运行中 T-1 helper 预启动线程未完成（如 `iwp-pig2-2`、早先 `premain-pig2-1`，entry 只有
    `prestart=pending`）；这与 IWP 的 guard 安装无关（guard 已 `install.ok`），疑似 pig2 的
    `MyLib2.stopBadThreads()`（每 100ms；`MyLib2.java:315-370` 按线程栈判定并 suspend 第三方线程）挂起了
    `ss-early-prestart` 线程；最终 IWP+activation 两轮 prestart=ok。该 prestart 线程竞态是独立遗留问题，
    运行期 agent attach 兜底仍在；不要把它误读成 guard 未先手。
  - 发布状态：当前 v2.6.3 tag/Release 未包含 IWP（early 仍为 25,849 B `eef5da…`），需要新版本发布。

## 14. 2026-12-16 晚追加：世界图标自动截图 lwjgl 崩溃（新世界触发、可复现、未定因）

- **两份日志同一签名**：20:01（pid 3944，世界 `新的世界 (6)`）与 20:45（pid 2140，世界 `新的世界 (7)`）均在
  加入世界后 2–3 秒崩在 `lwjgl.dll+0x1318`；hs_err Java 栈：
  `STBImageWrite.nstbi_write_png_to_func` ← `NativeImage.writeToChannel` ← `NativeImage.writeToFile` ←
  `GameRenderer.lambda$takeAutoScreenshot$68`，读地址 `0xffffffffffffffff`。两次世界 `icon.png` 都是 0 字节；
  两次都是 v2.6.3 发布两包（early `eef5da…`、main `0e847f…`）+ r300 + pig2；**都不是 IWP 构建**（没有
  `EarlyWindowHook`/IWP 服务；guard 仍在 ITS provider clinit 安装）。
- **为什么“复跑同一世界”不崩**：Minecraft 1.20.1 `GameRenderer.tryTakeScreenshotIfNeeded()`（本机 sources：
  `GameRenderer.java:1025-1043`）只在 `!hasWorldScreenshot` 且本地世界时、`icon.png` **不是普通文件**才调用
  `takeAutoScreenshot`；0 字节的 icon.png 仍是普通文件，所以下次进入不再重试。**只有新建世界（或删掉 icon.png）
  才会再次触发**。
- **复现**（`build/client-run/iconprobe-release-r300-long`、`...-2`，不入库）：把 `新的世界 (7)` 复制成
  `saves/ss_icon_probe` 并删除其 `icon.png`，用 harness 的 `-QuickPlay ss_icon_probe`（`-PostWorldSec 45`，
  世界启动后要等足够久；`-PostWorldSec 10` 的早退样本可能看不到崩溃）。v2.6.3 两包 + r300 + pig2：
  exit=1、hs_err（pid 26488/15228）、icon 0 字节，**2/2 复现**。该复现证明它不是“只能靠手动新建世界”；
  **之前“复跑同一世界不崩”不构成“该崩溃不存在”的证据**。
- **对照中观察到的差异（小样本，未定因果）**：同一 `ss_icon_probe` 复现步骤下，换成当前 dev-dual 两包
  （仅 early companion 变化：新增 IWP Hook/Premain；main 源码自 tag 未改）后，r300 + pig2 两次均未崩、图标
  生成（`build/client-run/iconprobe-iwp-r300-long`/`-2`，icon 6,003/6,742 B）；无 r300 一次也未崩
  （`iconprobe-iwp-nor300-long`，icon 6,523 B）。两组各 2 次，样本小，不能据此断言 IWP 修复了该原生崩溃；
  只能说**崩溃与“旧 early 包/其启动时序”或两者交互相关，而非仅由 r300 单独决定**（r300 在 IWP 对照里仍加载）。
  旧 early + 无 r300 的对照因 pig2 先重启（`SELF-RESTART=True`，hs_err 来自重启子进程）而不成立，未取到。
- **状态**：未改产品代码、未实现 workaround；该崩溃仍未归因到具体代码。需要更多新世界样本/变体（不同 early
  时序、guard on/off、去掉 pig2）才能定位。用户端当前客户端已恢复为 release 两包 + r300/pig2 启用状态。