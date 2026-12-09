# 交接文档：JVMTI + native 通道（2026-12-08 第三轮：P0 / M3 早注入完成）

> ⚠ **本文件为 2026-12-09 深夜归档的历史全文**（含 M0–M5 逐轮记录、实验与评审草稿）。
> **当前入口文档**：[`../handover-jvmti-native.md`](../handover-jvmti-native.md)。新会话请读当前版；本文件仅作历史参考。
> 归档时未改动正文，其中的基线数字/结论以当前版与 `_research/04-证据/` 为准。

> 给下一个会话：**M0–M5 机制全部完成；M-A 混合通道已在客户端实机闭环（C7，pig2 关/开均 PASS）；
> ext2/ext3 补丁集已收敛到 5 类/11 方法并在实机验证；P1（`--supervise`/`--marker` 可选化/M5 redefine）已完成；
> **M-E-a（基线/检测/恢复）完成；Phase 2 分发路线已成立（E6 env premain → helper → native 早附加，
> 实测 Entity=184,202、无外部常驻进程）**。**下一轮首选：新对手版本（2.8.3）通用性回归 → M-E-b → A1–A3**。
> **先读 §13 + §14 + §15（最新进展与结论）**，再按 §5 跑回归、§7 看坑；§8–§12 是历史路线与评估，仍有效但部分结论已被
> §14.2/§15 修正（尤其 §8.2 的 redefine 假设、"接受一次重启"路线、纯 Java premain 补丁能力）。

---

## 0. 一句话现状

- **三件套已就绪并通用化**：`tools/jvmti-attach/`（外部 attach 器，`--watch` 崩溃回退）、
  `native/starsword_jvmti/`（C 原生 JVMTI agent，M4 `jniops` 含 wait-class / M5 `watchdog`）、
  `native/patch/`（离线指纹/补丁字节生成，**新增 spec kind `void`**）。
- **模组侧已接线**：`PocAgentBootstrap` 按 `-Dstar_sword.agent.channel=auto|native|java` 选通道，`AgentStatus` / `/starsword agent status` 显示 `NATIVE/NATIVE_ACTIVE`。
- **真机（C:\mcv Forge 47.4.29 / MC 1.20.1 专用服）已验证**：M0/M1/M2 + **P0/M3**（见下）。
- **2026-12-08 第三轮（P0）结果**：
  - **P0-1 ✅**：外部 attach 在 JVM 出现后 **~2.2–3.0 s** 完成（早于目标模组/本模组类加载）；专用服不自我重启。
  - **P0-2 ✅**：运行期 dump→patchdir→早注入 `patch.apply(mode=load)`→`checkclasses` 回读两目标方法
    `len=2 body=03ac`、非目标方法不变；**jniops 在目标 JVM 内直接调用**证明行为翻转
    （未打补丁 `isThisNameOtherBadMOD(本模组类名)=true` → 打补丁 `false`，`isThisNameOtherMOD` 保持 `true`）；
    pig2mod jar sha256 未变。
  - **⚠ P0 重大发现**：pig2mod 2.8.2 的版本门按**客户端启动布局**判定（`java.class.path/jdk.module.path`
    需含 `1.20.1-47.`），专用服 `BootstrapLauncher` 下必失败 → 它原本在专用服根本没生效；绕过版本门后
    其 JVM 内部改写会让 forgeserver **启动崩溃**（`ImmediateWindowHandler` lambda BootstrapMethodError）。
    → **完整行为级验收（事件不被摘/面板恢复/Pig2 可杀）必须在客户端实机做**。
  - **P0-3 ✅**：`tools/mc-native-verify.ps1` 新增 `-Scenario m0|m3-early|m3-late|jniops|watchdog`
    （m0 回归 10 PASS；`-Scenario m3-early` 外部 attach 14 PASS，现场自动恢复）。
  - **P0-4 ✅ 最小验证**：jniops 已在真实 Forge 服务端对目标类做真实 JNI 调用（L8 最小能力）；
    Pig2 注册表/实体读写留给客户端环境。
  - **P1 部分完成**：PatchTool `kind=void`（`PATCH SELFTEST OK` 1866 项）；证据：
    [`_research/04-证据/logs/2026-12-08-真机-M3-pig2mod早注入与补丁.md`](../../_research/04-证据/logs/2026-12-08-真机-M3-pig2mod早注入与补丁.md)。
- **本机所有离线自测 + 真机一键脚本全部可复跑**（数字见 §5）。
- **实现原则（用户硬要求）**：`native/`、`tools/` 里**不得出现任何其他模组的类名/方法名/字节指纹**（含注释与默认值）；
  目标是"通用工具 + 运行者外部声明"（spec / patchdir / dumpclasses / retransform / sampleprefixes / jniops / watchdog / --marker）。
  当前实现目录 grep 目标名 = 0，请保持。

---

## 1. 已完成 / 未完成

| 里程碑 | 状态 | 说明 |
| --- | --- | --- |
| M0 attach + 探针 | ✅ 真机 | `tools/mc-native-verify.ps1` 真机通过：mod 自动 native、能力位正常、`hook.callback` 有真实 MC 类 |
| M1 retransform + hook 顺序 | ✅ 真机 | 真机 `RetransformClasses ok=1` 无 ModLauncher NPE；`dump` 运行期字节 vs 磁盘证明 hook 在 Mixin/ModLauncher 之后 |
| M2 patchdir 应用 | ✅ 真机 | 运行期 dump → patchdir → `patch.apply` → `checkclasses` 回读：目标方法 `04ac(true)`→`03ac(false)`，对照方法不变 |
| M2 错指纹拒绝 | ✅ | 合成类 + 真机（retransform 字节跨进程不同导致）均出现 `patch.reject refuse=1`、不误替换 |
| M3 真实目标应用 | 🟡 方法层+行为层已验 / 完整行为待客户端 | pig2mod 已装载：早注入 dump→patchdir→`patch.apply`→`checkclasses` 回读 `03ac`；jniops 证明判定方法 `true→false`。**但 pig2mod 与专用服启动链路不兼容**（版本门 + JVM 内部改写崩溃）→ 事件/面板/Pig2 可杀等完整行为验收必须到客户端做（见 §8.1 执行状态 + 证据文档） |
| M4 native 攻击执行器（JNI 字段/方法） | ✅ 离线 e2e + 真机最小验 | `jniops=<TSV>` + `jniopsAt` + `jniopsWaitClass/Tries/Interval`；6 类操作 + 值编码 + 全局引用表；`run-jniops-selftest.ps1` **45 项**；真机已对目标类做真实 JNI 调用（P0-2 行为证明） |
| M5 常驻 hook 防覆盖 + 崩溃回退 | ✅ 离线 e2e | hook `patch.reapply` 回放 + `watchdog=<ms>` 周期 retransform；attach `--watch`（退出码 7）；`run-watchdog-selftest.ps1` 32 项；真机复测待客户端/环境 |

---

## 2. 代码地图（本轮新增/修改）

### 2.1 三件套

| 路径 | 作用 |
| --- | --- |
| `tools/jvmti-attach/` | 进程外 attach 器（纯 JDK）：PID 发现/`--list`、可选就绪标记 `--marker key[=value]`、PID 跟随、`loadAgentPath`（绝对路径优先）/`loadAgentLibrary`（库名）、`--fallback` 回退 java agent、**`--watch <秒>` 崩溃回退（died→exit 7 / alive→0）**、独立日志、退出码 0/2/3/4/5/7。源码 `src/starsword/attach/*.java`，自测 `SelfTest.java`（78 项），入口 `build.cmd`（PS 未签名策略坑）。 |
| `native/starsword_jvmti/` | 原生 JVMTI agent（C11，GCC/MSVC 均可构建）：入口/能力、`ClassFileLoadHook`（探针 + `patchdir` 应用 + **M5 已补丁类 `patch.reapply` 回放** + `dumpdir` 导出）、`GetLoadedClasses`、`retransform=` + `GetBytecodes` 回读、`checkclasses/checkdelay` 延迟回读、**`jniops`（M4 新增）**、**`watchdog`（M5 新增）**、独立日志。关键文件：`ss_agent.c`、`ss_hook.c`、`ss_patch.c`、`ss_dump.c`、`ss_check.c`、`ss_jniops.c`、`ss_watchdog.c`、`ss_options.c`、`ss_log.c`、`ss_sha256.c`、`ss_util.c`。 |
| `native/patch/` | 纯 JDK 离线补丁工具：`scan/fingerprint/baseline/patch/verify/diff`；输入 jar **或** `--classes=<dir>`（松散 class，用于运行期 dump）；外部 spec（5/6 列 TSV，仓库无内置目标）；输出 `patchdir/`（manifest.tsv 4 列 + classes/ + fingerprints.json）。 |
| `native/selftest/` | 通用 e2e 夹具（合成类 + spec + `make-fixture.ps1`），供 M2 合成类验证。 |
| `native/README.md` | 三件套总入口 + 一键回归 + 已知限制。 |
| `docs/jvmti-native.md` | 架构、通道矩阵、运行手册、真机验证（§5.0）、里程碑状态（§6）。 |
| `native/build-integration-check.txt` | 最近一次集成验收记录（数字/真机结论）。 |

### 2.2 模组侧接线（Java）

| 文件 | 作用 |
| --- | --- |
| `src/.../agent/NativeChannel.java`（新，纯 JDK） | 通道选择 + 原生库搜索/定位 + options/helper 命令行。props：`star_sword.agent.channel=auto\|native\|java`、`star_sword.native.lib`、`star_sword.native.dir`、`star_sword.native.options`；env `STARSWORD_JVMTI_LIB/DIR`。搜索：显式 → 目录 → `<game>/mods/star_sword_native`、`config/star_sword/native` → 开发目录 → 本机工具链 out。 |
| `src/.../agent/PocAgentBootstrap.java` | 按计划起 helper：native → `--lib` 模式，失败按 auto 回退 java agent；结果写入 `AgentStatus`。 |
| `agent/src/.../agent/Attacher.java`（helper jar 入口） | `--lib` native 模式（loadAgentPath 优先/loadAgentLibrary 兜底）+ 旧 `loadAgent` 模式；退出码 0/1/2/3。 |
| `src/.../helper/AgentStatus.java` | 新增 `Channel` 维度（UNKNOWN/NONE/JAVA/NATIVE）+ `NATIVE_ACTIVE` 状态；**native 通道在上报时立即置 NATIVE_ACTIVE**（专用服无玩家 tick 的坑已修）；`describe()` 首行显示通道。 |
| `src/.../helper/CoverageReport.java` | `/starsword scope` 显示通道；native 下提示"Java 规则表仅供参考"。 |
| `tools/NativeChannelTest.java` | 通道逻辑离线回归（41 checks）。 |
| `tools/agent-channel-selftest.ps1` | 端到端：通道逻辑 + helper 真实 native/java 两条加载路径。 |
| `tools/mc-native-verify.ps1` | 真机一键：备份→部署 mod→启动 MC 服→RCON/日志断言→停服→**自动恢复现场**（失败也恢复；`-KeepOpen` 保留现场）。 |

### 2.4 M4/M5 新增（本轮）

| 路径 | 作用 |
| --- | --- |
| `native/starsword_jvmti/src/ss_jniops.c/.h` | M4：解析 `jniops=<TSV>`（6 类操作），`RunAgentThread` 延迟执行 JNI 字段读写/方法调用；异常捕获不崩 JVM；对象结果用全局引用表。 |
| `native/starsword_jvmti/src/ss_watchdog.c/.h` | M5：常驻 agent 线程每 `watchdog=<ms>` 对已补丁类 `RetransformClasses`；hook 回放缓存补丁字节。 |
| `native/starsword_jvmti/selftest/run-jniops-selftest.ps1` + `M4TargetMain.java`/`M4Box.java` | M4 端到端（32 项）：6 类操作 + 失败容错 + 目标 `STATE` 断言。 |
| `native/starsword_jvmti/selftest/run-watchdog-selftest.ps1` + `TamperAgent.java`/`TamperAttachMain.java`/`WatchdogTargetMain.java` | M5 端到端（32 项）：tamper java agent 覆盖 -> `patch.reapply` 顶回 -> 行为仍为补丁值；关闭时覆盖生效（对比证据）。 |

### 2.3 证据文档

- `_research/04-证据/logs/2026-12-08-真机-native通道验证.md`（M0 + 状态机 bug）
- `_research/04-证据/logs/2026-12-08-真机-M1-retransform与M2-补丁应用.md`（M1/M2 + retransform 字节不稳定结论 + 决定性回读证据）
- `_research/01-调研/03-注入技术/`（方向/目标清单；`00-模组目标.md` §7 是目标档案）

---

## 3. 契约速查（改代码前必看）

### 3.1 原生 agent options（逗号/分号分隔，大小写不敏感，`ss_` 前缀兼容）

| key | 默认 | 说明 |
| --- | --- | --- |
| `log` | `starsword_jvmti.log` | 独立日志文件 |
| `loglevel` | info | info/warn/error/debug |
| `patchdir` | 空（关） | 补丁目录（manifest.tsv + classes/） |
| `sampleprefixes` | **空（不采样）** | hook 抽样前缀（点号），`*`=全部 |
| `retransform` | 空 | attach 后一次性 retransform 的类（点号，逗号分隔） |
| `maxperclass` / `maxtotal` | 3 / 20000 | hook 日志限流 |
| `dumpdir` | 空（关） | 运行期字节导出目录（hook 收到的替换前原字节） |
| `dumpclasses` | 空（不导出） | 导出前缀（点号，逗号分隔，`*`=全部） |
| `maxdumpclass` / `maxdumpfiles` | 2 / 200 | dump 限流 |
| `checkclasses` | 空（关） | attach 后延迟回读的类（点号，逗号分隔，最多 16） |
| `checkdelay` | 30 | 回读延迟秒（0..3600） |
| `jniops` | 空（关） | **M4**：jniops 操作声明文件路径（运行者本地 TSV，6 类操作；见 PROTOCOL §4.6） |
| `jnioplayat` | 10 | **M4**：attach 后延迟多少秒执行（0..3600） |
| `jniopswaitclass` / `jniopstries` / `jniopsinterval` | 空 / 0 / 1000 | **M4**：执行前等待类全部加载（tries=0 = 按 interval 轮询到 60s 上限） |
| `jniopsrepeat` / `jniopsrepeatcount` | 0（关）/ 1 | **2026-12-09 新增**：同一 attach 内多次执行 jniops（repeat 毫秒 100..600000，count 1..64，=总轮数）；每轮前打 `event=jniops.run index= atMs=`，可用于结构身份多时刻快照 |
| `watchdog` | 0（关） | **M5**：防覆盖周期毫秒（0 或 100..3600000）；对已补丁类周期 retransform，hook 回放 `patch.reapply` |
| `selftest` | 1 | SHA-256 自测开关 |

### 3.1b 开关落 config（2026-12-09 新增；pig2 重启后仍生效）

> **动机**：pig2 的自重启逻辑会**重建命令行白名单**，把 `-Dstar_sword.*` 系统属性全部丢掉 ⇒
> 用 `-D` 设置的通道开关在重启后的新进程里失效、通道退回默认值。把开关落到 gameDir 下的 config
> 文件后，重启只是新进程重新读同一个文件，开关依旧生效；系统属性保留为开发期临时覆盖入口。

- **配置文件**：`<gameDir>/config/star_sword/agent.properties`（UTF-8；`<gameDir>` 与
  `PocAgentBootstrap.gameDir()` 一致，即 Forge `FMLPaths.GAMEDIR`，开发态为项目根目录）；
- **语法**：每行 `key=value`；空行忽略；`#` 或 `;` 开头的**整行**是注释；key/value 两侧空白 trim；
  同一个 key 出现多次时**后值覆盖前值**；非法行（没有 `=` / key 为空）只记日志
  （`[AgentConfig] 忽略非法行 line=N`）并跳过，不影响其它行、不抛异常；
- **优先级**：**显式系统属性 > config 文件 > 默认值**。`AgentConfig.get(key)` 每次都先查
  `System.getProperty`（开发期覆盖），文件内容在进程内**首次读取后缓存**；key 区分大小写；
- **覆盖 key**（与 `NativeChannel.PROP_*` / `HybridChannelPolicy.PROP_HOOKS` 完全一致）：

| key | 默认 | 说明 |
| --- | --- | --- |
| `star_sword.agent.channel` | `auto` | `auto`（有原生库先 native，失败回退 java）/ `native` / `java` |
| `star_sword.native.lib` | 空 | 原生库文件路径（显式指定，优先级最高） |
| `star_sword.native.dir` | 空 | 原生库搜索目录 |
| `star_sword.native.options` | 空 | 追加给原生 agent 的 options（逗号分隔，如 `log=...,jniops=...`） |
| `star_sword.poc.hooks` | `1` | native 就绪后是否**追加** java 钩子；`0`/`false` = native-only（仅反腐蚀） |

  示例（`<gameDir>/config/star_sword/agent.properties`）：

  ```properties
  # 方法层通道：auto = 有原生库先 native，失败自动回退 java
  star_sword.agent.channel=auto
  # 显式指定原生库（分发形态可留空：jar 内嵌库会自动提取到 config/star_sword/native/<sha12>/）
  #star_sword.native.lib=C:/mcv/client/e2pp/bin/starsword_jvmti-d4c0c34579a0.dll
  #star_sword.native.dir=C:/mcv/client/e2pp/bin
  star_sword.native.options=log=C:/mcv/client/e2pp/data/agent.log,jniops=C:/mcv/client/e2pp/data/probe.tsv
  # 0 = 只走 native（仅反腐蚀）；1/缺省 = native + java 钩子混合通道
  star_sword.poc.hooks=1
  ```

- **回退/兼容**：**文件不存在 = 与没有这个功能完全一致**（全部走系统属性与原有默认值，且不写日志）；
  文件读失败只记一条 `[AgentConfig] 读取配置失败 ...` 后按无配置处理，不中断 agent 安装；
  开发期仍可用 `-Dstar_sword.agent.channel=...` 临时覆盖 config（优先级更高）。
- **验证**：`AgentConfigSelfTest`（54 项，输出 `AGENT CONFIG SELFTEST OK`）已接进
  `tools/agent-channel-selftest.ps1` 的 `[1d]` 段。

### 3.2 patchDir 契约

```
patchdir/
  manifest.tsv        # UTF-8 无表头 4 列 TAB：internalName  origClassSha256Hex  patchedClassSha256Hex  methodCount
  classes/<点号内部名>.class   # 补丁后的完整类字节
  fingerprints.json   # 人类可读明细
```
匹配判据 = **内部类名 + hook 收到字节的 SHA-256 == manifest.orig**；不符 → `patch.reject refuse=1` 原样放行。
**真机注意**：用"运行期 dump 的加载期字节"生成 patchdir；**不要用上一次 retransform 的字节**（跨进程常量池差异，见 §7.2）。

### 3.3 dump 产物契约

```
<dumpdir>/<点号内部名>.class
<dumpdir>/<点号内部名>.class.sha256        # 64hex + 换行
<dumpdir>/dump-index.tsv                  # sha256 TAB mode(load|retransform) TAB internalName TAB length TAB isa=…
```

### 3.4 外部 attach 器（tools/jvmti-attach）常用参数

`--pid/--list/--match`、`--marker <属性[=值]>`（无默认=立即）、`--timeout/--interval/--delay/--max-restarts/--once`、
`--probe [--props-prefix]`、`--lib <路径或库名>`、`--lib-dir`、`--lib-options`、`--java-agent-jar/--agent-options/--fallback`、`--log`。
**2026-12-09 新增**：`--supervise`（注入后监护，目标死亡→发现新 PID→自动重附；giveup 退出码 **8**，与 `--watch` 的 7 区分）、
`--marker-optional` / `--marker-wait <秒>`（等标记超时后**仍注入**，`marker.timeout action=continue`；`--marker-wait` 隐含 optional）。
自测基线 **145 项**（非沙箱终端实测全绿；需要真实 attach 的用例在受限上下文会失败，属环境限制）。

### 3.5 离线 patch 工具

```
PatchTool scan|fingerprint|baseline|patch|verify (--classes=<dir> | <jar>) --spec=<spec.tsv> [--baseline=...] [--out=...]
PatchTool diff <a.class|dirA> <b.class|dirB>     # 有差异 exit 1
spec 行：internalName TAB kind(boolean|int) TAB value TAB methodName TAB methodDescriptor [TAB origClassSha256]
```

---

## 4. 环境与构建

| 项 | 值 |
| --- | --- |
| JDK | `C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot`（注意本机 `JAVA_HOME` 可能是 JDK 25，构建要显式指 17） |
| 原生工具链 | `C:\Users\luoxi\AppData\Local\native-toolchain`（GCC16/Ninja/CMake，免安装）；构建：`powershell -NoProfile -ExecutionPolicy Bypass -File "C:\Users\luoxi\AppData\Local\native-toolchain\build-jvmti.ps1"`（`-Direct` 走单条 gcc 更快） |
| DLL 产物 | `C:\Users\luoxi\AppData\Local\native-toolchain\out\starsword_jvmti\starsword_jvmti.dll`（当前 **151,239 B, sha256 `2a4f7fec895108d8668b157f3aa5dc1312c903121871326a2ae80ac0d337da55`**；重链接只会变 PE 时间戳 → sha 变、功能不变） |
| mod 构建 | `$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'; .\gradlew.bat :agent:jar jar -x createMinecraftArtifacts -I gradle\offline-pins.gradle` |
| mod jar | `build\libs\star_sword_mod-<version>.jar`（当前工作区版本 2.3.28；`dist/` 里那份是另一条线的产物，勿混用） |
| 测试服 | `C:\mcv`（Forge 47.4.29 / MC 1.20.1 专用服）；控制：`C:\mcv\scripts\mcserver.ps1 start\|stop\|status`；日志 `C:\mcv\logs\server.out.log` |
| RCON | 127.0.0.1:25575，密码 `harness`；客户端 `java -cp "C:\mcv\tmp\rcon;C:\mcv\harness-bot\out" RconSend "<cmd>"` |
| 服务端日志 | mod：`C:\mcv\server\logs\star_sword_mod_1785589476.log`；native：`C:\mcv\server\logs\star_sword_jvmti.log` |
| 脚本编码 | 本机 PowerShell 5.1：`.ps1` 必须 **ASCII-only** 或 **UTF-8 with BOM**；运行加 `-ExecutionPolicy Bypass`；`build.ps1` 可能被"未签名脚本"策略拦 → 用 `build.cmd` |

---

## 5. 一键回归（本机，全部 exit 0；数字是当前基线）

> **2026-12-09 晚 最终基线**（本机，Lead 在 danger-full-access 会话实测）：
> attach **145** / patch **1935** / selfcheck **548** / M0 **19** / M2 **40** / dump **24** / check **11** /
> jniops **66** / watchdog **92**（5 用例，attach 与 startup 两种注入模式均 92）/ **verify(M-E-a) 77**（4 用例）/
> **invariant(M-E-b/c) 153**（11 用例，两种注入模式）。DLL 当前 **190,911 B**（sha `43b08c10…`，协议 0.3.0-me 含 M-E-c）。
> 跨进程用例（attach / `--wait-target` / 真机）在**受限于 attach 的上下文**（含部分子代理会话）仍会失败
> （`VirtualMachine.attach` 拒绝访问、`list()` 恒空）——这是环境限制，不是代码回归；在 unrestricted 会话可全绿。
> （旧稿数字：attach 78/95、patch 1866、selfcheck 330/344/356、jniops 45、watchdog 32。）
> - 新增 **`gradlew stageNative` / `distJar`**：DLL 自动打进 jar 资源，产出 `dist/star_sword_mod-<ver>.JAR`
>   （大写扩展名，源为 `reobfJar` 生产包）+ `.sha256` 记录。**不要再手工 `jar --update`**。
> - `tools/agent-channel-selftest.ps1` 已接入 `HybridChannelSelfTest` / `NativeLibExtractionSelfTest`
>   （含"真实 dist jar 内嵌 DLL + 提取链路"断言）。
> - 新增 `tools/mc-client-verify.ps1`（客户端一键：mods 备份/部署/启动/日志监控/证据/自动恢复）。

```powershell
cmd /c tools\jvmti-attach\build.cmd                                                      # ATTACH SELFTEST OK（145 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\patch\selftest.ps1            # PATCH SELFTEST OK（1935 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selfcheck.ps1 # SS_JYMTI SELFCHECK OK（493 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-m0-selftest.ps1     # M0（19 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-m2-selftest.ps1     # M2（40 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-dump-selftest.ps1   # DUMP（24 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-check-selftest.ps1  # CHECK（11 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-jniops-selftest.ps1 # JNIOPS（66 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-watchdog-selftest.ps1 # WATCHDOG（92 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-verify-selftest.ps1  # M-E-a（77 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-invariant-selftest.ps1 # M-E-b/c（153 项）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\agent-channel-selftest.ps1      # AGENT CHANNEL SELFTEST OK（含 hybrid/extraction/dist jar）
# 构建 + 分发产物（DLL 自动内嵌，输出 dist/<ver>.JAR + .sha256）：
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'; .\gradlew.bat distJar -x createMinecraftArtifacts -I gradle\offline-pins.gradle
# 编译检查：
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'; .\gradlew.bat compileJava :agent:compileJava -x createMinecraftArtifacts -I gradle\offline-pins.gradle
```

客户端一键（备份 mods → 部署 `.JAR` → 启动 → 日志/通道断言 → 证据 → 自动恢复）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\mc-client-verify.ps1 -Scenario pig2-off -MonitorSec 150 -KeepOpen
# 可选：-Scenario pig2-off|pig2-on|custom、-AgentMode mod|external|none、-NativeOptions、-NativeDll、
#        -Jar <dist/...JAR>、-QuickPlay "<存档名>"、-OutDir、-LaunchBat、-NoRestore
```


真机一键（部署→启动→RCON/日志断言→停服→自动恢复）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\mc-native-verify.ps1
# 可选：-NativeOptions "<agent options>" -ModJar/-NativeLib/-ExpectChannel/-TimeoutSec/-KeepOpen
```

> 最近一次真机冒烟（2026-12-08 23:16，新 DLL 151,239 B）：`MC NATIVE VERIFY OK`；
> `方法层通道: NATIVE` / `NATIVE_ACTIVE`、`classes.summary total=33677`、`hook.callback=39`，
> 现场已自动恢复（mods 回到 `star_sword_mod-2.2.13.jar`、user_jvm_args 还原、服务端停止）。

---

## 6. 真机操作手册（复跑 M0/M1/M2）

### 6.1 环境/现场纪律
- 启动前确认 `mcserver.ps1 status` = not running；**不要在服务端运行时重建 DLL**（文件占用）。
- `mc-native-verify.ps1` 自己备份/恢复 `C:\mcv\server\mods` 的 star sword jar 与 `user_jvm_args.txt`；
  **`-KeepOpen` 时不恢复**，用完后手工停服并恢复（备份在 `C:\mcv\mods-archive\mc-native-verify-<ts>\`，
  内含原 jar 与 `user_jvm_args.txt.bak`）。
- 当前测试服已恢复：mods 只有 `star_sword_mod-2.2.13.jar`、`user_jvm_args.txt` 410 B 无 native 行、服务端停止。

### 6.2 M0（通道/状态）
```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\mc-native-verify.ps1
# 期望：MC NATIVE VERIFY OK；RCON 输出 方法层通道: NATIVE / 方法层防御状态: NATIVE_ACTIVE
```

### 6.3 M1（retransform + 运行期字节 dump）
```powershell
$opts = 'retransform=net.minecraft.world.entity.LivingEntity,net.minecraft.SharedConstants,' +
        'dumpdir=C:/mcv/server/logs/ssdump,dumpclasses=net.minecraft.world.entity.LivingEntity,net.minecraft.SharedConstants,' +
        'sampleprefixes=net.minecraft.world.entity.,maxPerClass=5,maxTotal=2000'
powershell -NoProfile -ExecutionPolicy Bypass -File tools\mc-native-verify.ps1 -NativeOptions $opts
# 看 native 日志：retransform.begin/done、m1.bytecodes before/after、dump.file
# 用 PatchTool diff 对比 dump 与磁盘 jar（见证据文档 §1）
```

### 6.4 M2（真机补丁；核心流程）
```powershell
# 1) 先做一次纯 dump（加载期路径、目标类在 attach 之后加载、且未 mixin → 字节稳定）
$opts = 'dumpdir=C:/mcv/server/logs/ssdumpN,dumpclasses=com.example.target.,maxdumpfiles=300,maxdumpclass=1'
powershell -File tools\mc-native-verify.ps1 -NativeOptions $opts

# 2) 用 dump 目录生成 patchdir（--classes 模式；origClassSha256 = 运行期字节 SHA）
java -cp native\patch\build\classes starsword.patch.PatchTool patch --classes=C:\mcv\server\logs\ssdumpN <outDir> --spec=<spec.tsv>
# 3) 应用 + 延迟回读（checkclasses 用来证明 JVM 里的方法体真的变了）
$opts = 'patchdir=<outDir>,checkclasses=<目标类>,checkdelay=8,sampleprefixes=<前缀>,maxPerClass=5,maxTotal=500'
powershell -File tools\mc-native-verify.ps1 -NativeOptions $opts
# 期望：patch.load → patch.apply；check.bytecodes 目标方法 body 等于补丁常量（如 04ac），对照方法不变
```

> 本机已实测案例记录在证据文档（目标方法 true→false 翻转 + 对照方法不变）。**验收看"加载后字节回读"，
> 不要只看 `patch.apply` 日志**（曾出现 true→true 的无效翻转案例，回读 body 相同无法区分）。

### 6.5 M4 jniops（离线 e2e 已跑通；真机按需）
```powershell
# 1) 写运行者本地 jniops TSV（见 PROTOCOL §4.6；6 类操作，值编码 bool:/int:/long:/...）
# 2) attach 时带上：
$opts = 'log=C:/mcv/server/logs/star_sword_jvmti.log,sampleprefixes=<前缀>,jniops=C:/mcv/server/logs/jniops.tsv,jnioplayat=10'
powershell -File tools\mc-native-verify.ps1 -NativeOptions $opts
# 期望：jniops.config -> jniops.start -> 每条 jniops.op（含 result=） -> jniops.done ok=1
# 失败单条不影响其它：jniops.op.fail reason=classNotFound|fieldNotFound|methodNotFound|badValue|refInvalid
```

### 6.6 M5 watchdog（离线 e2e 已跑通；真机按需）
```powershell
$opts = 'patchdir=<outDir>,watchdog=2000,sampleprefixes=<前缀>,maxPerClass=5,maxTotal=500'
powershell -File tools\mc-native-verify.ps1 -NativeOptions $opts
# 期望：patch.apply -> watchdog.start -> watchdog.tick；人为覆盖（另一 agent retransform）后
#       出现 patch.reapply，且 checkclasses 回读仍为补丁值。
# 崩溃回退：tools/jvmti-attach ... --watch 30 -> 目标窗口内死亡则 watch.died + 退出码 7。
```

---

## 7. 坑清单（都踩过，务必读）

1. **Windows 绝对路径必须 `loadAgentPath`**：`loadAgentLibrary(绝对路径)` 会报 `Can't find dependent libraries`（与 DLL 依赖无关）。
2. **retransform 回调字节跨进程不稳定**：同方法指纹、长度相同，仅常量池/属性差异（两次启动 SHA 不同）→
   **不要用上次 retransform 的 SHA 做 patchdir 锁**；用加载期字节（未 mixin 类=磁盘字节，稳定）或同进程字节。
3. **hook 位置**：`ClassFileLoadHook` 拿到的是 ModLauncher/Mixin 之后的最终字节（LivingEntity 130KB→210KB、接口 1→12 已证）；
   未 mixin 类则与磁盘 jar 一致。
4. **专用服无玩家不 tick**：`AgentStatus.tick` 靠玩家 tick 驱动 → native 通道下已改为"上报即 NATIVE_ACTIVE"（已修，别退回）。
5. **`RunAgentThread(thread=NULL)` 在 JDK17 报 INVALID_THREAD**：要传真实 `java/lang/Thread` 对象（`ss_check.c` 已处理）。
6. **`can_get_loaded_classes` 不是能力位**；`GetLoadedClasses` 无需能力。
7. **hook 内禁止** RetransformClasses/GetBytecodes/调 Java/malloc 大块；重活放 agent 线程（check/dump 已有先例）。
8. **DLL 重建与测试服冲突**：构建前 `mcserver.ps1 status`，运行中重建会 `Permission denied`。
9. **PS5.1 编码**：`.ps1` 必须 ASCII-only 或 UTF-8 BOM，否则中文注释导致语法错误；`&` 捕获子进程输出会因
   MC 服务端继承 stdout 管道而死锁（mc-verify 用文件重定向 + 显式轮询解决，参照它）。
10. **`-KeepOpen`** 不恢复现场：用完必须手工停服、恢复 mods/user_jvm_args（备份目录里都有）。
11. **`select-object -First` 截断 native 命令输出**会杀掉 java 进程（`PATCH_EXIT=-1` 且 manifest 不写）——
    诊断时把输出重定向到文件再读。
12. **dump 上限**：`maxdumpclass` 默认 2、`maxdumpfiles` 默认 200，超限 `dump.limit` 后不再写；dumpdir 建议绝对路径且不含 `,`/`;`。
13. **checkclasses 只回读一次**（delay 到点扫一遍），`present=0` 说明那时类还没加载 → 加大 `checkdelay`。
14. **DLL sha 每次重链接都会变**（PE 时间戳），文档里的 sha 只是当次产物标识，功能看行为/自测。
15. 实现目录（`native/`、`tools/jvmti-attach/`）**不得出现其他模组类名/方法名/真实指纹**；spec/baseline/dump/patchdir
    属于运行者本地数据，不要提交进仓库（`native/patch/build/`、`native/selftest/build/` 已在 .gitignore）。

---

## 8. 下一步任务（2026-12-08 第二轮评审后的路线图）

> **结论先行：机制（M0–M5）已经够用，下一步不该继续加机制，而是把 M3 落到真实目标，并把
> "进场时机 + 早注入窗口"做成可验收的闭环。** M4/M5 的机制实现已完成，但都只是"离线 e2e"：
> 真机还没跑过 jniops/watchdog/tamper，`mc-native-verify.ps1` 也还没有对应 `-Scenario`。

### 8.0 为什么是这个判断（读 §8.1 前必看）

1. **pig2mod 的关键不是"覆盖"，是"进场时机"**：它在**加载期**就改我们的类、摘我们的事件；
   晚 attach 再打补丁，救不回已经被改坏的类。最优解是**早 attach（JVM 启动即注入）+ load 期 patchdir**，
   让它在处理我们的类之前就被关掉——比"事后恢复"简单得多。
2. **现有 attach 器已能处理它的自我重启**：`--marker Pig2.hukkatsu=true --max-restarts 3` 正好对上
   （它的 f02 会在新命令行里带 `-DPig2.hukkatsu=true`）。专用服若没有 lwjgl（f04 为 false）多半不重启，
   此时直接立即 attach。
3. **PatchTool 目前只能把方法改成 boolean/int 常量返回**——所以"一击破防"的目标应选返回 boolean 的
   判定方法（`isThisNameOtherBadMOD(...)`），而不是 void 的空实现；要清 void 反制方法需扩展 spec kind（见 P1）。
4. **真实目标就绪状态**：测试服 `C:\mcv\server\mods` 没有 pig2mod；pig2mod/kkkkkillgan 的 jar 都在
   `_research/附件` 里，**先装进测试服**。
5. **本地声明纪律**：目标名/目标 spec 这类"本地声明"放 `_research/06-工具与代码/jvmti-对抗验收/`
   （本机调研区），**不要写进 `native/`、`tools/`**（硬规则：实现里零目标名）。

### 8.1 P0（建议本周就做，按顺序）

> **本轮执行状态（2026-12-08 傍晚）**：
> - **P0-1 ✅ 完成**：pig2mod + 本模组装入测试服，外部 attach 在 JVM 出现后 **~2.2–3.0 s** 完成
>   （`agent.ready` 时仅 3–4 千类，远早于 pig2mod/本模组类加载）；PID 未变（专用服不自我重启）；
>   dump 到 141 个 load 期类；`MyLib2` load 字节 == jar 字节（跨进程稳定）。
> - **P0-2 ✅ 方法层 + 行为层验收达成**：运行期 dump→patchdir→早注入 `patch.apply`（mode=load）→
>   `checkclasses` 回读两目标方法 `len=2 body=03ac`、非目标方法不变；**jniops 在目标 JVM 内直接调用**
>   证明行为翻转：未打补丁 `isThisNameOtherBadMOD(本模组类名)=true` → 打补丁 `false`，
>   而 `isThisNameOtherMOD` 保持 `true`。pig2mod jar sha256 未变、MyKaizo 未触发。
> - **⚠ 真机重大发现（决定下一轮策略）**：pig2mod 2.8.2 在**专用服**上原本就没跑起来 ——
>   `MyLib2.checkForgeVersion()` 用 `java.class.path/jdk.module.path` 判定版本，专用服
>   `BootstrapLauncher` 布局下两属性都不含 `1.20.1-47.` → 抛 `RuntimeException("This Pig2 mod is only
>   for Forge-1.20.1.")`、`MyXformService` 初始化失败 → 它的反制链从未生效。绕过版本门（补一条
>   forge 风格 `-Djava.class.path` 或 patch `checkForgeVersion` 为 void）后它真正初始化，但其
>   **JVM 内部类改写会让 forgeserver 启动崩溃**（`ImmediateWindowHandler` lambda BootstrapMethodError）；
>   再屏蔽 `MyXformer2.isThisNameTarget` 仍崩。→ **完整行为级验收（事件不被摘/面板恢复/Pig2 可杀）
>   必须在客户端实机做**；服务端能证明的已证明到位。详见证据文档
>   [`_research/04-证据/logs/2026-12-08-真机-M3-pig2mod早注入与补丁.md`](../../_research/04-证据/logs/2026-12-08-真机-M3-pig2mod早注入与补丁.md)。
> - **P0-3 ✅ 完成**：`tools/mc-native-verify.ps1` 新增 `-Scenario m0|m3-early|m3-late|jniops|watchdog`
>   + `-ExternalAttach/-PatchDir/-CheckClasses/-JniOpsFile/-JniWaitClass/-WatchdogMs/...`；m0 行为不变，
>   非 m0 走外部 attach 并场景化断言（无任何第三方目标名）。
> - **P0-4 ✅ 部分完成（最小验证）**：`jniops` 已能在真实 Forge 服务端对 pig2mod 类做 `callstatic` 判定
>   （见 P0-2 行为层）；`jniopswaitclass/jniopstries/jniopsinterval` 已实现（45 项离线自测）。
>   对 Pig2 存活注册表/实体的读写操作（`jniops-pig2-example.tsv`）因 pig2mod 在专用服无法稳定运行而未做，
>   留给客户端环境。
> - 另一条 A/B 结论：本模组类字节相对 jar 的差异来自 **Forge RuntimeDistCleaner**（DEDICATED_SERVER
>   剥离 client-only 代码），不是 pig2mod —— 不能拿它当"pig2mod 腐蚀本模组类"的证据（已用无 pig2mod
>   对照证明）。
>
> **客户端实机补充（2026-12-09，HMCL 1.20.1-Forge）**：pig2mod 在客户端**正常工作**（会注册
> `MyXformer`/生成 `kakiku.pig2mod.__MyHelper_on*` 等），因此客户端是完整行为验收环境。
> - **产品路径 ✓**：客户端加 `-Dstar_sword.native.lib=<DLL 绝对路径>`（mod 自加载、无外部 attach）→
>   helper `exit=0`、`方法层通道 NATIVE`/`NATIVE_ACTIVE`、native 日志 `classes.summary total=40985`
>   （pig2mod 禁用时）；证明"绝对路径 DLL + 打包进 jar 自加载"链路可用。
> - **早注入 + M3 patchdir ✓**：pig2mod 启用时外部 attach 在 **+3.07 s**（进程一出现立即起 attach）；
>   `patch.apply(mode=load)` 命中 `MyLib2`（首次 load 即打上）、`patch.reapply` 顶回 pig2mod 的
>   retransform 覆盖；客户端存活 +244 s 并进世界；日志显示 `ModClientForgeEvents.onRenderGuiOverlay`
>   逐帧仍被回调 → **pig2mod 的 Forge 事件摘除被中和**（UI/特效应恢复）。
> - **⚠ 新问题：pig2mod 会阻断 mod 自身 helper 自加载**：pig2mod 在场时 mod 自己的 helper 启动必现
>   `NPE: "helper" is null`（`PocAgentBootstrap.runHelper`），而 pig2mod 禁用时同版本 helper 成功 →
>   说明 pig2mod 在类加载期腐蚀了 `PocAgentBootstrap`（`ProcessBuilder.start()` 结果被改写为 null）。
>   仅 patch `isThisNameOtherBadMOD/isThisOtherBadMOD` 不足以阻止（腐蚀入口还有
>   `MyXformer2.transform`/`MyPlugin.processClass`/`MyXformer.transform` 等，门控走 `isThisOtherMOD` 旁路）。
> - **✅ T5d：pig2mod 在场时 mod 自加载 DLL 成功（最终形态）**：先起 attach 守望进程 → 有效 attach
>   **+3.38 s**（用 DLL 副本做 patcher），补丁集 = `MyLib2` 2 判定→false + `MyXformer2.transform(...)[B`→null
>   + **`MyPlugin` 全部 20 个内部 `transform_*`/`makeMethodEmpty`→false**（3 类 23 方法，无 reject）；
>   随后 mod 自身 helper `exit=0` → `方法层通道 NATIVE`/`NATIVE_ACTIVE`，正式 DLL 出现第二段 `agent.start`
>   （`classes.summary total=41000`），客户端进世界无崩溃。
>   - **补丁纪律（T5c 踩坑）**：**不要**给 ModLauncher 接口方法（`processClass`/`handlesClass`）或
>     `ITransformer.transform(ClassNode)` 打 null/常量返回——`transform→null` 会把 null ClassNode 传进
>     插件链（`TheTrialMonolithPlugin` NPE，客户端 +26 s 崩溃）。只打内部 boolean 决策方法与
>     java-agent `transform(byte[])→null`。
>   - 补丁集归档：`_research/06-工具与代码/jvmti-对抗验收/pig2mod-2.8.2-spec-m3ext2.tsv`。
> - **结论（分发形态）**：pig2mod 这类加载期腐蚀型对手，**不能只靠 mod 内 helper 自加载**；需要
>   "外部早注入 patcher（本仓库 attach 工具 + DLL 副本/或 launcher 集成）+ 保守扩展补丁集" 先关腐蚀，
>   之后 mod 自加载正式 DLL 完全成功。若有"零外部进程"要求，可把 helper 启动提前到 MixinConfigPlugin
>   静态初始化期（早于对手 java-agent/launch-plugin 生效，约 +2–3 s）作为下一步工程化。
>   T5d 验收客户端在监控 +74 s 后退出（无 crash-report/hs_err，退出原因未定，长跑稳定性下一轮观察）。
>   证据：
>   [`_research/04-证据/logs/2026-12-09-客户端-M3早注入与产品路径.md`](../../_research/04-证据/logs/2026-12-09-客户端-M3早注入与产品路径.md)。


#### P0-1 现场准备 + 早注入可行性验证（不改任何东西）

- 把 `pig2mod-1.20.1-2.8.2.jar` 拷进 `C:\mcv\server\mods`（**备份现场**；**不要改 jar**：
  MyKaizo SHA-256 不符会 `System.exit(0)`）。
- 用**外部 attach 器**（不是 mod 自带的 auto-native），在 JVM 一出现就
  `--marker Pig2.hukkatsu=true --max-restarts 3`（无重启时去掉 marker 立即 attach）；
  先 `--probe --props-prefix Pig2.` 确认属性。
- 记录：① 是否自我重启（PID 变化）；② attach 相对 Forge / 我们的 mod 的**类加载顺序**
  （native 日志里 ClassFileLoadHook 第一个 `kakiku/pig2mod/*`、`cn/autoforged/*` 出现的时刻）；
  ③ `hook.callback` 是否覆盖到 pig2mod 与我们的类。
- 验收：能稳定 attach；能判定"pig2mod 判定类在我们的类之前加载"——这决定 P0-2 走
  **"早注入"** 还是 **"晚注入 + 恢复"**。

#### P0-2 M3 第一个真补丁：`isThisNameOtherBadMOD(...)` → false（收益最大）

- 目标选 `kakiku.pig2mod.xform.MyLib2.isThisNameOtherBadMOD*`（**所有重载**，boolean 返回，
  PatchTool 原生支持）；用 `scan --list-methods` 枚举 descriptor。
- 流程（**全程同一进程内做**，M2 已证明跨进程 retransform 字节不稳定）：
  启动服 → `attach#1`（`dumpclasses=kakiku.pig2mod.*` + `retransform=...`）→
  `PatchTool baseline/patch --classes=<dump>` 生成 patchdir → 重启后**尽早** `attach#2`
  （`patchdir=...,checkclasses=...,watchdog=2000`）→ `checkclasses` 回读 `03ac`。
- 验收（**三条缺一不可**）：
  1. `patch.apply` + 回读 body 变化；
  2. **pig2mod 不再删我们的 transformer、不再摘事件、不再杀我们的线程**
     （本模组同装、重注册后特效/面板/命令恢复）；
  3. 服务端正常、**jar 哈希未变**、MyKaizo 未触发退出。
- 这一步做完，"反制失效"就从静态推断变成实测结论；再叠 `isOshimai()` → true（同样 boolean）
  进 P1，用于 Pig2 可杀。

#### P0-3 把 M3 自动化进 `mc-native-verify.ps1 -Scenario`

- 新增 `-Scenario m3-early|m3-late|jniops|watchdog|tamper`：启动/停止服、**外部 attach 的时机控制**、
  RCON/日志断言、自动恢复现场；注意**同装时把 mod 侧 auto-native 关掉**
  （`-Dstar_sword.agent.channel=java` 或等价），避免"双 attach"干扰结论。

#### P0-4 M4 真机验收：用 jniops 做"第一次真实 JNI 现场操作"

pig2mod 装好后，用 jniops TSV（按 PROTOCOL §4.6 的 ref 链）做两件小事：

1. `getstaticfield` 拿到 Pig2 存活注册表对象 → `callinstance size()` 读数量 →
   `callinstance clear()`（或 `iterator()/next()` 拿到某只 Pig2 的 ref 再 `getinstancefield removalReason`）
   → 观察"保护是否随之失效"；
2. `callstatic isOshimai()Z` 读总开关。

验收：`jniops.op` 有真实结果、目标行为可复现变化；这同时是攻击侧 **L8 的最小验证**
（绕过 Java 访问控制与 caller 判据）。

> **顺带补一个小能力**：jniops 目前是"attach 后固定延迟 10s 跑一次"，真机上目标实体/注册表未必已存在
> → 建议加 `jniopswaitclass` / `jniopstries+interval`（或"按 ClassPrepare 触发"），否则会白跑。

### 8.2 P1（M3 之后，按需）

> **本轮已做**：`PatchTool` 新增 spec `kind=void`（方法 Code → 单条 `return` 的空实现；
> 拒绝 `<init>/<clinit>`、descriptor 必须 `)V`），`PATCH SELFTEST OK` 由 1797 → **1866**，
> 后续新增 `kind=identity`/`null` → **1935 项**。
> **2026-12-09 晚 P1 全部完成**：
> - **M5 redefineClasses 覆盖路径**：离线 e2e 新增 5 用例（retransform on/off + redefine control/on/off），
>   `WATCHDOG` 自测 32 → **92 项**，startup 与 attach 两种注入模式实测全绿。**实测修正**：JDK17 HotSpot 上
>   `Instrumentation.redefineClasses` **会经过 ClassFileLoadHook**，`patch.reapply` 同步顶回 → 不存在
>   "redefine 期间行为短暂变回原值"的窗口（watchdog 关闭时同样成立）；对"redefine 绕过 hook 的 VM"
>   保留 watchdog 下一周期恢复的自动断言分支。
> - **`--supervise`**（注入后监护换 PID 重附，giveup→退出码 8）与 **`--marker-optional`/`--marker-wait`**
>   （等标记超时仍注入）已实现，attach 自测 95 → **145 项**（非沙箱实测全绿）。
> - `PatchTool kind=void` 证据见 `_research/04-证据/logs/2026-12-08-真机-M3-pig2mod早注入与补丁.md`。

- **PatchTool 扩展 spec kind**：`void`（空方法体），可选 `object:null`/字符串常量。这样
  `MyHelper.unregisterEventSubscriptionByOtherBadMOD`、`MyLib2.killOtherXform*`、
  `MyHelper.removeAllServerSide` 这类 void 反制方法可以直接空实现（"精确清场"目标 #3/#4）。
- **M5 真机 + 对抗验收**：TamperAgent 两种覆盖路径都要测——`retransform`（已测）和
  **`redefineClasses`**（ClassFileLoadHook 在 redefine 时**可能根本不触发**，只能靠 watchdog 下个周期压回）；
  测覆盖后恢复延迟、watchdog 周期开销（30min 长跑看 tick/内存）、崩溃回退 `--watch` 在真机的退出码。
- **重启跟随补齐**：现有 `--marker/--max-restarts` 覆盖"启动期重启后注入"；但若**目标注入后再重启**
  （崩溃/重启），需要 attach 器加 `--supervise`（注入成功后监护 + 换 PID 自动重附）。离线用
  "自重启 fixture"（target spawn 新 JVM → 父进程 halt）加自测。
- **`--marker` 可选化**：专用服不重启时 marker 永不出现 → 加"等 N 秒 marker，超时仍注入"
  （`--marker-optional`/`--marker-wait`），否则同一脚本无法同时跑 client/server。

### 8.3 P2（再往后）

- **观测/判据层**：接 `MethodEntry`/`FieldModification`/`FollowReferences`/`GetObjectsWithTags`
  → L6/L7；把 jniops 从"一次性"升级成"事件驱动"。
- **M6 裁决闭环**：哨兵（补丁方法返回魔数）+ 周期 `GetBytecodes`/探针校验 + "对手 redefine 后重新压回"；
  `AgentStatus` 增 `NATIVE_DEGRADED`/`PATCH_STALE`/`RESTART_WAIT`，`/starsword scope` 能报
  "补丁是否在最终字节/是否被覆盖"。
- **对"纯反射抹除"型（kkkkkillgan）的防守**：它用 `Field.set(entity, removalReason/levelCallback)` +
  重建容器，天然绕过方法层补丁；需要 native 侧字段写闸门（patch `java.lang.reflect.Field.set*`
  按字段名+调用方裁决）或"快照 + 周期巡检恢复"。可以拿 kkkkillgan 当第二个真实靶验证。
- **分发/长跑/安全**：DLL 独立、测试服白名单、崩溃隔离、attach 成功率（管理员/同用户/杀软）、
  每版本重新冻结 spec/指纹。

### 8.4 预期下一主线：native 攻击面复刻（A1–A3）——排在 M3 之后

> **该做，但要说清"复刻什么"**：不是把 L0–L7 的游戏逻辑在 C 里重写一遍，而是**给被 pig2mod 拦掉的
> 那几条腿各修一条 native 通道**，让它和现有 Java 管道组成**"双通道"**。pig2mod 拆的是**通道**
> （事件总线、反射、字段写、线程、transformer），不是我们的玩法逻辑；native 的价值是"另一条路"，不是替代品。

| 层 | 要不要 native 版 | 怎么做（要点） |
| --- | --- | --- |
| L0 目标获取/枚举 | 要 | JNI 枚举实体（调 `ServerLevel` 的实体接口或直接读 `entityManager`/tick 表），输出实体句柄列表（id/type/health/removalReason）；比"刷怪/射线"简单得多 |
| L1 伤害管道 | 要（薄） | 只是 JNI `CallBooleanMethod hurt(...)` / `CallVoidMethod die(...)`，不重写 30 种伤害类型，`DamageSource` 仍用 Java 构造 |
| L2 写血 | 要 | `SetFloatField`/`CallVoidMethod setHealth` + 直写 `DataItem.value`（jniops 已有原语） |
| L3 读侧 | 要 | 读 `getHealth`/`DataItem.value`/字段（JNI 绕过 Java 拦截） |
| L4 死亡锁/压制 | 要（调度） | 不是重写锁，而是"在**游戏线程**上周期/条件执行 L1/L2 原语"——见 A1 |
| L5 实体移除 | 要（最值钱） | `remove`/`setRemoved`/`discard` + 写 `removalReason` + 容器重建的 native 原语包；kkkkkillgan 的教训说明这段 Java 最容易全灭 |
| L6 状态发现 | 要 | `FollowReferences`/`GetObjectsWithTags`/`IterateThroughHeap` + JNI 字段/集合遍历；补 `StaticRootWalker` 只扫静态的短板 |
| L7 完成判据 | 要（小） | JNI 探针：`isRemoved`/`removalReason`/tick 表成员/客户端可见性；统一输出一份证据 |
| L8 方法层裁决 | 已经是 native（M0–M5） | 继续按 M5/M6 做哨兵+回压 |
| 武器/UI/命令/配置/网络 | **不要** | 必须 Java：渲染、tooltip、面板、`/starsword`、packet；native 只负责"破防后重注册/恢复" |

一句话：**复刻"行动原语 + 发现 + 判据 + 调度"，不复刻"玩法与呈现"；并且只在 Java 通道被摘/被覆盖时切换过去
（双通道，不是双份实现）。**

**为什么现在值得立项（但排在 M3 后面）**：实机已经证明 pig2mod 同装时事件/UI/命令全灭，
Java 攻击侧 L1–L6 大概率大面积失效（`_research/01-调研/03-注入技术/07/pig2mod/04-攻击侧影响与对策.md`
有逐层推演），native 通道是唯一能"不受它清洗"的执行面。现有 M4 jniops 正好是 L2/L3/L5 的原语，
但还缺 3 样东西才叫"攻击面"：

1. **游戏线程调度**（现在 `RunAgentThread` 延迟 10s 跑一次，不能在服务端线程里安全操作世界）；
2. **对象句柄/集合/数组**（枚举实体、拿 `Set.iterator()`、读数组元素）；
3. **计划/触发**（循环、按 tick/类加载/实体出现触发、条件判断、失败重试）。

这些同样反哺防御：恢复被摘层、重注册事件、快照/回滚——和攻击面共用同一套原语。

**建议立一个新里程碑 A1–A3（避免和 M1–M5 混淆）**：

- **A1 · native 执行器 v2（最关键，M4 的升级版）**：
  从"一次性 TSV 操作"升级为**计划文件**：op 序列 + `wait/until`（等类/等实体/等条件）+
  `repeat/interval` + 简单分支 + 失败重试；对象结果进句柄表（已有基础）。
  **调度**：`MethodEntry` 挂在 `ServerLevel.tick`（1 次/tick，开销可测）上执行计划
  → JNI 调用发生在**服务端线程**，世界状态安全；或按 `ClassPrepare`/`MethodEntry(实体 tick)` 事件触发。
  验收：计划里"等 Pig2 出现 → 读注册表 size → 写字段/调方法 → 再读回"全程在游戏线程跑通；
  `jniops.op` 语义不变、新增 `plan.*` 事件。
- **A2 · 发现/句柄层**：加 `FollowReferences`/`GetObjectsWithTags`/`IterateThroughHeap` 的最小封装
  + 数组/集合操作（size/get/iterator/next/toArray），加"实体枚举器"（L0/L6）。
  验收：能列出当前世界所有实体的 handle，并按类型/存活状态过滤；能对静态根
  （如 Pig2 的存活注册表）做对象反查。
- **A3 · L0–L7 native 计划包 + 双通道仲裁**：把 `attack_*` 开关（现有 config/面板语义）映射成
  "native 计划"；同一层有 Java 与 native 两个实现，运行时探测 Java 通道是否被摘/被覆盖，
  失效自动切 native；证据格式与现有日志一致（`/starsword` 能报"当前层由谁执行/是否降级"）。
  验收：pig2mod 同装、不破防的情况下，L2/L5 的 native 路径能真实作用于 Pig2；
  `/starsword scope` 显示 `L2=JAVA|NATIVE|DEGRADED`。

**明确"不做"**：L1 的伤害类型组合、L4 的整套 kill lock 语义、L7 的所有判据都不在 C 里重写，
只做"原语 + 调度 + 句柄"。

**如果只做三件（最小 native 攻击面）**：A1 调度器、A2 句柄/集合、A3-L5 原语包。
这三件做完，"复刻攻击面"就有了可用的 60%；剩下 L6/L7 的发现与判据，正好可以和防御侧的
恢复/观测共用 A2 的能力。

### 8.5 明确建议"现在不要做"

- **不要先做 M6 的事件层/FollowReferences**——M3 真机证据没有之前，做观测层是在给未验证的假设加成本。
- **不要动 `native/`、`tools/` 里的目标名**（硬规则）；靶子用 `_research` 下本地 spec/脚本声明。
- **不要用 `-agentpath`/启动参数**（会被 f07 洗掉并重启）；**不要改 pig2mod jar**；**不要 StopThread/SuspendThread**。
- **不要覆盖工作区里另一条并发线的改动**（ProtectedEntityShield/OutgoingChannelGuard 等，§9 已列）。

### 8.6 如果只做一件事

**P0-1 + P0-2**：把 pig2mod 装进测试服，用外部 attach 器在 JVM 启动早期注入，
load 期 patch `isThisNameOtherBadMOD` → false，然后实机看"pig2mod 是否不再摘事件/腐蚀我们的类"。
这一条跑通，M0–M5 才从"工具完成"变成"对这类模组真的有效"；之后 M4/M5 真机验收、`-Scenario`
自动化才有意义。

---

## 9. 工作区并发提醒（重要）

本工作区存在**另一条并发工作线**（"受保护实体护盾 / 2.3.28 / 其它"），其改动不是 JVMTI 任务的：
`helper/ProtectedEntityShield.java`、`helper/OutgoingChannelGuard.java`、`hijack/ProtectedEntityWatchdog.java`、
`tools/ProtectedEntityShieldTest.java`、`dist/star_sword_mod-2.3.28.jar`、`gradle.properties`、`build.gradle`、
`dist/README.md`、`docs/defense-worklog.md`、`docs/handover-2026-12-07.md`、`event/ModForgeEvents.java`、
`mixin/PersistentEntitySectionManagerAccessor.java` 等。
**不要回滚/覆盖它们**；提交时只挑 JVMTI 相关文件（`native/`、`tools/jvmti-attach/`、`docs/jvmti-native.md`、
`docs/handover-2026-12-08-jvmti-native.md`、`agent/NativeChannel.java`、`PocAgentBootstrap.java`、`Attacher.java`、`AgentStatus.java`、`CoverageReport.java`、
`tools/NativeChannelTest.java`、`tools/agent-channel-selftest.ps1`、`tools/mc-native-verify.ps1`、证据文档）。
本轮新增的 JVMTI 文件：`native/starsword_jvmti/src/ss_jniops.c/.h`、`ss_watchdog.c/.h`、
`native/starsword_jvmti/selftest/run-jniops-selftest.ps1`、`run-watchdog-selftest.ps1`、
`selftest/src/starsword/selftest/{M4TargetMain,M4Box,TamperAgent,TamperAttachMain,WatchdogTargetMain}.java`。

---

## 10. 下一个会话的第一组命令

```powershell
# 1) 工作区状态（区分上面两条线）
git status --short
# 2) 读本页 + docs/jvmti-native.md §5/§6 + native/README.md + native/starsword_jvmti/README.md §11.6/§11.7
# 3) 跑全部离线回归（§5），确认基线数字（当前：attach 95 / patch 1866 / selfcheck 330 / M0 19 / M2 40 /
#    dump 24 / check 11 / jniops 45 / watchdog 32 / agent-channel 41）
# 4) 真机 M0 冒烟（确认环境仍可用；会自动恢复现场）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\mc-native-verify.ps1
# 5) 下一轮优先级（§8）：P0-1 现场准备/早注入可行性 -> P0-2 M3 真补丁(isThisNameOtherBadMOD->false)
#    -> P0-3 mc-native-verify.ps1 -Scenario -> P0-4 jniops 真机验收 -> P1 -> A1-A3（native 攻击面）
```
---

## 11. 2026-12-09 客户端实机交接（重写整理版；工作已暂停过一轮，后续按下表推进）

> 本节汇总 2026-12-09 客户端实战与讨论结论。**当前代码工作区有未提交改动**（含已构建的 2.3.30），
> 恢复前先读本节 + §12（下一阶段计划）+ 证据文档
> `_research/04-证据/logs/2026-12-09-客户端-M3早注入与产品路径.md`。

### 11.1 现场与产物

| 项 | 值 |
| --- | --- |
| 客户端 | HMCL 3.16.3 / 1.20.1-Forge 47.4.23 / JDK17，gameDir `C:\Users\luoxi\AppData\Roaming\.minecraft\versions\1.20.1-Forge` |
| 当前 mods | `star_sword_mod-2.3.29.JAR`（official，启用）｜`pig2mod-1.20.1-2.8.2.jar.bak_clienttest2`（**pig2 当前禁用**）｜`star_sword_mod-2.3.25.jar.bak_clienttest` |
| 官方分发 jar（已验证） | `C:\mcv\client\dist\official\star_sword_mod-2.3.29.jar`，2,224,294 B，sha256 `E127165B…52DB8E`；mods.toml version=2.3.29、内含 DLL 资源 `starsword/native/win-x64/starsword_jvmti.dll`（DLL sha256 `2A4F7FEC…DA55` 未变） |
| 新构建（未部署） | `build\libs\star_sword_mod-2.3.30.jar`，2,164,181 B，sha256 `e5aa1365…c2c0a`；mods.toml version=2.3.30；已含 `HybridChannelPolicy`/`HybridChannelSelfTest`（混合通道已编译）；**未注入 DLL、未改名 `.JAR`、未部署、未客户端验证** |
| 客户端实验产物 | `C:\mcv\client\{exp2\*, RUNBOOK-RESULT.md, patchdir*, dump-*, ss_jvmti_boot.dll, dist\official\...}`；`exp2` 下有 T1/T2/T3/T5/T5c/T5d/W1/W2/W2FINAL/C1..C5/P1/P2 的 md 与日志 |
| 服务端 | 未触碰；`mcserver status = not running` |

### 11.2 本轮已达成（可复用的结论）

1. **分发形态（W1/W2/W2-FINAL）成立**：单 jar + DLL 内嵌 + 自提取 + 自附加；pig2 在场时也能
   `attach helper exit=0` → `NATIVE_ACTIVE`。
   - 关键技巧：pig2 的 `MyLib2.findModClassFromJar()` 用 `mods.listFiles(name -> name.endsWith(".jar"))`
     （**大小写敏感**）扫描，Forge 的 `ModsFolderLocator` 先 `toLowerCase()` 再判 `.jar` →
     把 mod 文件命名成**大写扩展名 `.JAR`**，pig2 看不到我们 → 包名进入"未知包名=白名单"分支 →
     `isThisNameOtherBadMOD=false` → 不腐蚀类、不摘事件、helper 不被改写。
   - 分发要求：mod 文件名保持大写 `.JAR`；不要传 `-Dstar_sword.native.lib/.dir`（走内嵌自提取）。
2. **客户端 M3 补丁真机生效（T3）**：pig2 启用 + 外部 attach +3.07 s + patchdir，`patch.apply(mode=load)`
   命中 `MyLib2`、`patch.reapply` 顶回 pig2 的 retransform 覆盖；客户端存活 +244 s 进世界。
3. **扩展补丁集（T5 系列）**：PatchTool 新增 `kind=null`；T5d 保守集让 pig2 在场时 mod 自加载 DLL 成功。
   - 补丁纪律：**不要**给 ModLauncher 接口方法或 `ITransformer.transform(ClassNode)` 打 null/常量返回
     （T5c 的 `classNode is null` 崩溃教训）。
4. **`tools/jvmti-attach` 新增 `--wait-target`**（常驻等待目标出现；自测 78→**95 项**全绿；
   实测目标出现→attach 落点约 1.77 s，可用于压缩 attach 时延）。

### 11.3 本轮新定位的两个"第二层"问题

**(1) pig2 会剥离其它 mod 对 vanilla 类的 mixin 注入**
- classDump（pig2 开/关）对比：**209 个类变小**（`Entity -24.5KB`、`LivingEntity -23.4KB`、
  `Player -11.4KB`、`Minecraft -4.6KB`、`GameRenderer -3.3KB`、`Screen -2.6KB`…）。
- 机制：`MyLib2.killOtherXform()`（`MyPlugin.processClass` / `MyXformService` 生命周期调用）用反射替换
  `Launcher.launchPlugins`、`TransformStore.classNeedsTransforming`、`Launcher.classLoader`，
  过滤其它 mod 的 launch-plugin/mixin 路径。
- P2 实测时序（客户端启动为 0 点）：attach 成功 +2.6~3.3 s；pig2 `MyXformService/MyPlugin` 类加载
  **+4.0 s**；我们的 `MyLib2` 补丁 apply **+4.03 s**（**只晚 33 ms**）→ 未抢到首次 `killOtherXform`；
  `StarSwordMixinConfigPlugin` 类加载 **+14.8 s**，`StarSwordMod` **+37.8 s**。
- 修正此前判断："把 helper 启动提前到 MixinConfigPlugin 阶段"（+14.8 s）**晚于 pig2 +4 s 初始化**，
  单靠它不能阻止该次替换；要抢在之前必须 **<+4 s 注入** 或用 §12.3 的早期服务 transformer 路线。

**(2) native 通道与 mod 本体功能冲突（断根失效）**
- 防御功能依赖 **java agent 注入的 `AgentHooks`**；但 `PocAgentBootstrap.install()` native 成功后直接
  `return`（只报 `Channel.NATIVE`），Java 钩子从未安装；`AgentStatus` 又把 NATIVE 固定为
  `NATIVE_ACTIVE`（"Java 钩子计数不适用"）→ 断根/清场/血量过滤/攻击取消失效。
- 实验矩阵：

| 实验 | pig2 | native 通道 | 结论 |
| --- | --- | --- | --- |
| C2 | 关 | 关（`-Dstar_sword.poc.agent=0`） | 视觉正常；方法层关闭故断根不可用（对照） |
| C3 | 开 | 关 | 已跑（窗口较短，未拿到用户观感） |
| C4 | 关 | 开（jar 内嵌 DLL 自附加） | **攻击异常、断根对 Flashfur 失效** → native 缺 Java 钩子 |
| C5 | 关 | `-Dstar_sword.agent.channel=java` | `AgentHooks` 持续生效 → 根因确认 |

### 11.4 混合通道修复进展（已编译构建，未验证）

- 方案：native 继续负责反腐蚀/看门狗；native 成功后再追加运行 java helper 安装 `AgentHooks`。
- 已改文件（工作区未提交）：`agent/PocAgentBootstrap.java`、`agent/HybridChannelPolicy.java`（新增）、
  `agent/HybridChannelSelfTest.java`（新增）、`helper/AgentStatus.java`、`helper/CoverageReport.java`、
  `helper/MethodLayerState.java`；开关 `-Dstar_sword.poc.hooks=0` 可退回旧行为。
- 2.3.30 已构建成功（见 11.1），剩余步骤：注入 DLL 资源 → 改名大写 `.JAR` → 部署 mods →
  C7 客户端验证（预期 `java 钩子通道已附加（hybrid…）`、`/starsword agent status` = `NATIVE + Java 钩子`）。

### 11.5 分发路线（尚未最终定，供 §12 使用）

1. **外部早注入**：`--wait-target` 常驻等待 → attach 压到 +0.5~1 s，抢在 pig2 +4 s 前打补丁；
   代价是一个随包启动器/进程。需跑 P3（dump 对照 `Entity≈181KB`）。
2. **`-javaagent` 一行参数**：mod jar 声明 `Premain-Class`，HMCL JVM 参数加一行；premain 在 ModLauncher
   之前注册 transformer，从源头阻止 +4 s 剥离；需实现 premain + 运行期补丁生成（不内嵌第三方字节）。
3. **纯 jar 自附加**：最早只能 MixinConfigPlugin 阶段（+14.8 s），晚于 pig2；只能事后自愈/看门狗。

### 11.6 native 看门狗方向（通用实现，不硬编码对手方法）

- 检测：本模组类加载字节的**预期指纹比对**（基线数据化）+ 通道/事件健康标志；
- 游戏外窗口：native 用 Win32 独立窗口（不依赖 MC/GL）；
- 攻击调用：native **配置化 JNI 调用器**（`class#method(descriptor)` 运行期解析），与 `jniops` 复用；
- 红线：`native/`、`tools/` 保持零目标名；对手相关规则只以 `_research` 或运行期数据文件出现。

### 11.7 已决策 / 仍待定

- **已定（2026-12-09 讨论）**：按 §12 的五项推进（混合通道 → 最早期加载 → 预防破坏 → 隐藏关键类 →
  native 周期检查恢复）。
- 仍待定：§11.5 分发路线最终选型；观察期实验（P3/E1~E5）的先后；对手规则数据的存放/更新方式。

### 11.8 恢复工作时的命令清单

```powershell
# 0) 现场：C:\mcv\client 下脚本/证据；mods 当前 pig2=禁用、star_sword_mod-2.3.29.JAR=启用
# 1) 基线回归（patch 1866 / selfcheck 330 / attach 95 / M2 40 / jniops 45 / watchdog 32 …）
powershell -NoProfile -ExecutionPolicy Bypass -File native\patch\selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selfcheck.ps1
cmd /c tools\jvmti-attach\build.cmd
# 2) 2.3.30 收尾：注入 DLL 资源 + 改名大写 + 部署
#    jar --update --file build\libs\star_sword_mod-2.3.30.jar -C <stage> starsword/native/win-x64/starsword_jvmti.dll
#    copy 到 C:\mcv\client\dist\star_sword_mod-2.3.30.JAR
# 3) C7 客户端验证混合通道（先 pig2 关，再 pig2 开；用星辉剑打 Flashfur 验断根）
# 4) P3：先起 attach 等待进程（--wait-target 600 --interval 200）再启动客户端，dump 对照 Entity 大小
# 5) 恢复现场：pig2mod-*.jar.bak_clienttest2 改回 .jar；2.3.25 改回 .jar（如需）
```

### 11.9 本轮新增/更新的文件索引

- 证据：`_research/04-证据/logs/2026-12-09-客户端-M3早注入与产品路径.md`（§7 W1、§8 W2、§9 剥离机制、
  §10 native 冲突、§11 讨论结论与路线）
- 本地声明：`_research/06-工具与代码/jvmti-对抗验收/pig2mod-2.8.2-spec-m3ext2.tsv`、
  `pig2mod-2.8.2-spec-m3ext3.tsv`
- 工具：`tools/jvmti-attach`（`--wait-target`，95 项自测）
- mod 源码未提交改动：`agent/PocAgentBootstrap.java`、`agent/HybridChannelPolicy.java`、
  `agent/HybridChannelSelfTest.java`、`agent/NativeChannel.java`、`helper/AgentStatus.java`、
  `helper/CoverageReport.java`、`helper/MethodLayerState.java` 等（构建前先 review）
- 新构建：`build\libs\star_sword_mod-2.3.30.jar`（sha256 `e5aa1365…`）

---

## 12. 下一阶段实施计划（2026-12-09 讨论定稿，按用户指定五项）

> 五项：① 修复 native 与 java 注入的冲突；② 实现最早期加载；③ 预防其他模组破坏；
> ④ 隐藏自己的关键类；⑤ native 随时检查并恢复本模组代码。
> 纪律：`native/`、`tools/` 零目标名；对手相关规则一律数据化；每项先做实验再实现；改动前后跑离线回归。

### 12.1 总览与依赖顺序

```
M-A 混合通道（修 native↔java 冲突）
  └─ 依赖：2.3.30 已构建 → 收尾 + C7 验证
M-B 最早期加载（early jar / ITransformationService）
  └─ 依赖：E1 时序实验（当前 pig2 +4.0s / Mixin +14.8s 已知）
M-C 预防其他模组破坏（早期 transformer / 数据规则；可选能力守卫）
  └─ 依赖：M-B 的服务注册点；E2 验证 classDump 209→恢复
M-D 隐藏关键类（native JNI DefineClass loader=NULL + 名字伪装）
  └─ 依赖：M-E 的 native 执行面；E5 API/可见性实验
M-E native 周期检查与恢复（基线 + 看门狗 + 外部窗口 + 配置化 JNI 调用）
  └─ 依赖：M-A 的 native 通道 + M-B/E1 的基线捕获点
```

### 12.2 M-A：混合通道（修复 native↔java 冲突）

- **目标**：native 反腐蚀 + java `AgentHooks` 功能注入共存，断根/清场/血量/攻击恢复。
- **状态**：源码+2.3.30 已构建；剩 DLL 注入、改名、部署、C7 验证。
- **完成定义**：pig2 关/开两种情况下，客户端日志出现 `java 钩子通道已附加（hybrid…）`，
  `/starsword agent status` 显示 `NATIVE + Java 钩子`，星辉剑对 Flashfur 断根生效；离线回归全绿。
- **回退**：`-Dstar_sword.poc.hooks=0`。

### 12.3 M-B：最早期加载（early jar）

- **目标**：在 pig2 生命周期前进入 JVM（理论节点：`ITransformationService` 静态初始化/服务层构建，
  早于 `ModDirTransformerDiscoverer.earlyInitialization`、远早于 Mixin +14.8s / mod ctor +37.8s）。
- **形态**：独立的**小写 `.jar`**（例如 `star_sword_early.jar`）放 mods；声明
  `META-INF/services/cpw.mods.modlauncher.api.ITransformationService` + 一个空壳服务类。
  注意：此类 jar 会被 `allExcluded()` 排除在普通 mod 加载外，因此**不能与主 mod 同 jar**；
  主 mod 仍保持大写 `.JAR` 躲 pig2 扫描。
- **两种用法**：
  - ① **纯 Java 预防（首选）**：服务 `transformers()` 返回数据规则驱动的 `ITransformer`，
    在 pig2 的 `MyLib2/MyXformer2/MyPlugin` **类加载时**打补丁（`killOtherXform`→void 等）——
    不依赖 attach 时延、不赌 ServiceLoader 顺序（只要"注册早于类加载"，服务层构建阶段即满足）；
  - ② **顺带 native 自附加**（可选）：静态块/`initialize` 里 self-attach（注意 helper 启动/attach
    约 1.5~3s，可能来不及；优先用 ①，native 交给 M-E 晚些 attach）。
- **实验**：E1 时序（我们的服务 vs pig2 的静态块/构造/initialize/beginScanning 时间戳）；
  E2 transformer 抢跑（classDump 209 个类是否恢复；视觉是否不再被剥）。
- **验收**：E2 后 `Entity≈181KB`、`GameRenderer≈66KB`；pig2 首次 `killOtherXform` 成为空操作（日志/证据）。

### 12.4 M-C：预防其他模组破坏（通用、不逐对手改）

- **数据驱动规则 transformer**：规则 = `class#method(desc) → kind(value)`，与 PatchTool 同格式；
  规则文件放运行期配置/`_research`，native/工具零名字。
- **通用能力守卫（可选二阶）**：拦截"反射写关键字段 / `Unsafe.put*` / `Instrumentation.removeTransformer` /
  `EventBus.unregister`"等**机制**（不是对手方法），策略白名单 + 记录调用栈；
  这是"零 per-mod 改动"的强预防，但风险/工作量最高，放在 M-B 验证之后评估。
- **验收**：在 M-B 的 E2 基础上，人为篡改（模拟对手）→ 我们的规则 transformer/守卫能阻止或恢复；
  换一个"同类扫描/替换型"模组样本做回归，**不改 native 代码**即可自保。

### 12.5 M-D：隐藏关键类（native JNI DefineClass + 名字伪装）

- **依据**：pig2 `MyLib2.isThisOtherMODSub` 有 `if (clazz.getClassLoader() == null) return false;`
  → **bootstrap/null loader 的类被它判定"不是其它模组"**。
- **做法**：native agent 用 JNI `DefineClass(env, name, loader=NULL, bytes, ...)` 定义"普通类"
  （非 hidden class，会出现在 `GetLoadedClasses` 中），类名使用 pig2 视为原版的前缀
  （如 `oshi.starsword.*` / `joptsimple.starsword.*`，避开真实模块包避免 JPMS split-package）。
  - 该类只能直接引用 JDK 类 → 做成**薄引擎**：通过反射/`Class`、`Method` 句柄桥接 mod 侧；
    native 负责把需要的句柄传进去（与 M-E 的配置化 JNI 调用器配合）。
  - 类字节不进入 mods 目录 jar（运行时由 native 定义），pig2 的 jar 扫描永远看不到。
- **JDK17 实测**：`jdk.internal.misc.Unsafe.defineClass(...)` 存在（Java 侧需模块导出），
  但 **JNI `DefineClass` 更干净**（loader=NULL 可控、无需 `--add-exports`）。
- **实验 E5**：JNI DefineClass 成功性；`getClassLoader()==null`；`GetLoadedClasses` 可见性；
  CFH 是否触发；pig2 三个判定（`isThisNameOtherMOD/isThisOtherMODSub/isThisNameOtherBadMOD`）是否为 false；
  能否被我们自己 retransform/redefine；能否通过反射调用 mod 侧方法。
- **风险**：空 loader 类只能见 JDK 类；若对手用"枚举所有已加载类 + 自定义启发式"仍可能发现；
  "无迹可寻"是相对它现有判定维度而言。

### 12.6 M-E：native 周期检查与恢复（含外部窗口/攻击调用）

- **基线**：最早入口（M-B 的 early jar）捕获并保存：`Launcher.launchPlugins` 原实例、
  `TransformStore.classNeedsTransforming` 原实例、`Launcher.classLoader` 原实例、本模组关键类指纹清单；
  跨类加载器共享用 gameDir 下数据文件（`config/star_sword/baseline.json` 等）。
- **检测**：native 周期（或按类加载事件）核对不变量：结构身份/类名、本模组类字节指纹、事件订阅数、
  transformer 回调计数、通道健康；发现异常置故障标志并记录证据（前后值 + 调用栈/来源，代码零对手名）。
- **恢复**：
  - 结构类 → native 通过**配置化 JNI 调用器**调用 Java 侧恢复方法（反射写回原引用/重建）；
  - 类字节类 → native retransform/redefine 回原始字节（本模组类，基线来自 jar）；
  - 事件/注册类 → 调 Java 侧重注册入口；
  - 记录恢复动作与结果（evidence 格式与现有日志一致）。
- **外部窗口**：native 用 Win32 创建独立窗口（状态、通道、恢复次数、手动触发按钮），不依赖 MC/GL。
- **攻击调用**：同一配置化 JNI 调用器承载"class#method(desc)"攻击入口；不在 native 写死业务方法。
- **验收**：人为注入篡改（改字段/摘 transformer/改类字节）→ 看门狗在 N 秒内发现并恢复；
  pig2 场景下结构不再被替换（与 M-C 的 E2 联合验证）；长跑 30 min 无泄漏/误报。

### 12.7 实验清单（先实验后实现）

| 编号 | 目的 | 关键观测 |
| --- | --- | --- |
| P3 | 外部 `--wait-target` 极早注入能否阻止剥离 | attach 时刻（<+1s）、dump `Entity≈181KB`、视觉 |
| E1 | 早期服务时序 | 我们的服务 vs pig2 的静态块/构造/生命周期时间戳 |
| E2 | 早期 transformer 抢跑 | classDump 209 类恢复、`killOtherXform` 空操作 |
| E5 | null-loader 隐形类 | loader==null、判定 false、CFH/可见性、可修改性 |
| C7 | 混合通道 | `NATIVE + Java 钩子`、断根 Flashfur、回归 |
| E4 | 看门狗恢复 | 人为篡改→恢复时延/次数/误报 |

### 12.8 通用性红线与工作纪律

- `native/`、`tools/` 中**零对手类名/方法名**；对手规则、smoke 清单、patch 规则全部数据化；
- 每个"通用机制"都用一个**新对手样本**回归（不改 native 代码即自保）作为验收标准；
- 不覆盖工作区另一条并发线改动（§9 已列）；不启动 MC 客户端除非由测试子代理统一调度；
- 每次改动后跑离线回归（patch 1866 / selfcheck 330 / attach 95 / M2 40 / jniops 45 / watchdog 32）。

### 12.9 风险与回退

- 最早入口/transformer 路线：顺序与 `castVote` 需实测；失败回退到现有 patchdir 早注入路线。
- 能力守卫：可能影响正常 mod，先做观测（只记录不拦截）再决定是否拦截。
- null-loader 隐形类：只引用 JDK 的限制、JPMS/模块边界、调试困难 → 只放薄引擎，不承载业务。
- 所有新机制保留开关（properties）与"关闭即回到当前已验证形态"的回退路径。

### 12.10 文件作用域规划（避免与并发线冲突）

- 新增：`early/`（独立早期 jar 子项目：服务类 + transformer 引擎 + 规则资源；构建脚本）
- native 侧：`native/starsword_jvmti/src/ss_guard.c/.h`（看门狗/不变量）、`ss_window.c/.h`（Win32 窗口）、
  `ss_invoke.c/.h`（配置化 JNI 调用器/DefineClass 辅助）；相应 selftest 与 PROTOCOL/README。
- mod 侧：`agent/HybridChannelPolicy`/`PocAgentBootstrap`/`AgentStatus`/`CoverageReport`/`MethodLayerState`、
  `agent/BootstrapBaseline`（基线捕获）、`agent/ModLauncherGuard`（结构恢复）；
- 数据：`_research/06-工具与代码/jvmti-对抗验收/` 下规则/实验脚本；客户端产物仍放 `C:\mcv\client\`。
### 12.11 另一会话评估（2026-12-09）与本节修订

> 评估来源：另一会话独立评估（结论"五项方向没错，但重心/顺序要改：现在的瓶颈是验证 + 用已有机制解决第二层破坏"）。
> 下列条目为本轮**逐条复核**（对照我们自己的反编译证据）后的采纳结论。

**A. 已证实、直接采纳**
1. **`-javaagent` 路线不可行**（§11.5 路线 2 作废）。证据：`MyCheckB.f07()` 判脏列表包含"任何不含
   `pig2_agent` 的 `-javaagent`、`-agentlib`、`-agentpath`、`-Xbootclasspath`、`--patch-module`、
   `-Djava.system.class.loader`、`-Djava.security.manager`"，以及非白名单的 `--add-opens/--add-exports`；
   判脏后 `f03()` 按白名单重建命令行重启，`-Dstar_sword.*` 会一并丢失。
2. **早期服务 jar 会触发一次重启**：`f07()` 还会检查 `ITransformationService` provider 列表——
   若 provider **≥4 且存在非白名单服务**（白名单只有 `FMLServiceProvider`/`MixinTransformationService`/
   `OptiFineTransformationService`/pig2 自己）→ 判脏 → 重启。所以 §12.3 的早期 jar 一装上会重启一次，
   原计划未写；且第二次重启命令行被重建 → 依赖 `-D` 的开关会失效。
3. **M-B 的"注册早于类加载"在 ModLauncher 内不成立**：`MyXformService` 的 `name()`/`onLoad()`/
   `initialize()` 等方法（反编译第 67–121 行）**每个生命周期入口都先调 `MyLib2.killOtherXformFromMainThread()`**，
   而 `transformers()` 是所有服务构造/生命周期开始后才回调 → 早期 jar 的 transformer 注册**必然晚于**
   第一次结构替换。§12.3 应收缩为"分发形态候选/时序实验（E1）"，不能再声称能阻止首次 `killOtherXform`。
4. **第二层（全局结构替换）才是当前真问题，且可能用现成 patchdir 解决**：T3 已证明 `patch.apply(mode=load)`
   能在 `MyLib2` 首次加载时命中；`kind=void` 已支持 → 把 `MyLib2.killOtherXform()V` 及两个 wrapper
   空实现是成本最低的决定性实验（E2'），优先于 M-B/M-C 的新机制。
5. **Phase 0 的工程缺口属实**：2.3.30 jar 里没有 DLL 资源、没有 gradle 任务做"DLL staging + `.JAR` 改名"、
   `HybridChannelSelfTest`/`NativeLibExtractionSelfTest` 未接任何 runner → M-A 目前无法验证。
   需要补：`stageNative`/`distJar` 任务、自测接线、客户端脚本入库（`tools/` 或 `scripts/`）、基线复跑。
6. **attach 自测环境限制**：本机（DSH 沙箱）`VirtualMachine.attach` 报"拒绝访问"、`VirtualMachine.list()`
   恒空；源码 mtime 与绿跑一致（非回归），需**非沙箱终端**复跑。基线数字统一：**attach 95 项**
   （旧文档 §5 写的 78 是 `--wait-target` 之前的老基线）。

**B. 复核后要补充/修正的点（与评估略不同）**
1. **E2' 不是"没跑过"，而是"跑过但负结果，需要更严格设计"**：P2 已用 `patchdir-m3ext3`（含
   `killOtherXform×3` 空返回 + 两判定 + `MyXformer2.transform→null`）在 attach 约 +2.6~3.3 s 注入，
   `MyLib2` 在 +4.03 s apply，但 dump-P2 的 `Entity=156,752B` 仍是**被剥离**状态。
   说明仅打 `killOtherXform` 可能不够，或替换发生在补丁生效之前（`MyPlugin.processClass` 第 63 行
   在 `MyPlugin` 类加载后即可能调用、和 `MyLib2` 加载有 33 ms 竞争）。E2' 建议升级为：
   - 用 `--wait-target` 把 attach 压到 **<+1 s**；
   - 补丁集同时包含 `MyLib2` killOtherXform 3 个 + **`MyPlugin` 的接口 `processClass(...)`→false**
     （或先观测确认首次替换来自哪条路径再定）；
   - 观测 `Launcher.launchPlugins` 实际类名/`TransformStore` 对象身份在 +2/+4/+6/+10 s 的变化，
     确认"到底谁在何时替换"（这是 E2' 的真正判据，而不是只看视觉）。
2. **pig2 f07 还有一个可利用漏洞（比 -javaagent 更隐蔽）**：判脏条件是
   `-javaagent` 且 **path 不包含 `pig2_agent`**。即我们的 java agent jar 只要路径名含 `pig2_agent`
   （如 `pig2_agent_starsword.jar`）就不会被 f07 判脏 → 可行（属于"对抗性命名"，需在数据规则里声明）。
   `--add-opens` 等仍判脏，所以不能靠模块导出走 Unsafe。
3. **环境变量 premain（E6）确实值得测**：`JDK_JAVA_OPTIONS`/`JAVA_TOOL_OPTIONS` 由 launcher 读取，
   pig2 的 f03 重建的是**命令行**，环境变量会被子进程继承 → 若 f07 未把它判脏，则重启后依然生效，
   是唯一"无外部进程 + 早于 ModLauncher"的候选。需实测：f07 是否能看到 env 注入的参数、重启后是否保留。
4. **M-A 开关落 config 正确**：pig2 重启会丢 `-Dstar_sword.*`；`star_sword.poc.hooks` 等应改为
   `config/star_sword/agent.json`（或 toml）读取，系统属性仅作覆盖。

**C. 修订后的顺序（采纳评估建议，补充上述修正）**
- **Phase 0（0.5–1 天）**：`stageNative`/`distJar` 任务 + 自测接线 + 客户端脚本入库 + 基线复跑
  （patch 1866/selfcheck 330；attach 95 需非沙箱终端）；2.3.30 注入 DLL、改名 `.JAR`、部署。
- **Phase 1（1–2 天，决定性）**：
  - E0：pig2 关闭 + 2.3.30（混合通道）→ 视觉/断根基线（确认问题归属 + M-A 闭环）；
  - E2''：`--wait-target` 早注入 + `MyLib2` killOtherXform 空返回 + 结构身份观测（+2/+4/+6/+10 s），
    必要时补 `MyPlugin.processClass` 补丁；判据 = `Entity≈181,271B` / 209 类恢复 / 结构类名回到
    `cpw.mods.modlauncher.LaunchPluginHandler`；
  - E1：早期服务 jar 的时序与"触发重启"复核（`f07` provider≥4），决定 M-B 是否仅作分发候选。
- **Phase 2**：按 E2'' 结果决定分发路线：外部早注入 patcher（已验证工具）或 E6 env-premain；
  若都不行，接受"早期 jar 触发一次重启"再在重启后的 JVM 里做预防。
- **M-A** 立即闭环（config 开关）；**M-C** 复用 patchdir spec（不新造 DSL）；
  **M-E** 先做"检测+恢复"，Win32 外部窗口降为后续可选；**M-D** 降为最低优先级（`.JAR` 已覆盖当前对手）。

**D. 一句话**：如果只做一件事——**先 E0 + E2''**（两天内给出"第二层能否被关掉"的硬结论），
再决定 M-B/M-C/M-D/M-E 的投入；这比现在继续造新机制更划算。

---

## 13. 2026-12-09 晚 · Phase 0 / E0 执行状态（Lead 维护，接 §12）

### 13.1 已完成并验证

| 项 | 结果 |
| --- | --- |
| `stageNative` | DLL 自动进 jar 资源 `starsword/native/win-x64/starsword_jvmti.dll`；找不到 DLL 只告警 |
| `distJar` | 产出 `dist/star_sword_mod-<ver>.JAR`（大写扩展名，**源为 `reobfJar` 生产包**）+ UTF-8 `.sha256`；当前 2.3.30 = 2,244,076 B，jar sha `09d5372f…`，内嵌 DLL sha `d4c0c345…`（含 AgentConfig/M-A config 改动） |
| 自测接线 | `tools/agent-channel-selftest.ps1` 已接 `HybridChannelSelfTest`/`NativeLibExtractionSelfTest`（含真实 dist jar 内嵌 DLL 提取），实跑 OK |
| attach 基线 | **95 项**（不是旧稿的 78）；跨进程用例需非沙箱终端 |
| 客户端脚本 | `tools/mc-client-verify.ps1`（mods 备份/部署、launch.bat 解析、pig2 开关、external attach、watchdog、证据、自动恢复）；**禁止用 PowerShell 管道调用它** |
| 新工具 | `tools/classdump-mixin-diff.ps1`（ModLauncher classDump 的 mixin marker 差分） |

### 13.2 E0 结论（重要归因修正）

- pig2 关/开两种会话都能进世界、`onRenderGuiOverlay` 逐帧、无 crash；2.3.30 产品形态在 pig2 关闭时
  `NATIVE` + Java 钩子（`starsword-agent.log` ready/retransformed/watchdog）都成功。
- **classDump A/B/C 对比（同 mod 集）**：A(pig2 关) Entity=181,270；B(pig2 开无补丁)=156,752；
  C(pig2 开+P2 patchdir)=156,919。被剥的是**其它模组**的 mixin（stardome/rainbow/jerotes/l2library/
  youkaishomecoming/omnimobs…），pig2 自己新加 `MxEntity`；**本模组 mixin 在 A/B/C 全部存在**。
- 因此 "Entity 恢复 181KB" 只能当"全局结构替换层是否被关掉"的机制信号，**不能**当"本模组被腐蚀"的判据；
  "面板文字/闪电"问题也不能用"我们的 mixin 被剥"解释（本模组在 Screen/GameRenderer 上没有 mixin）。
- 证据：`_research/04-证据/logs/2026-12-09-客户端-E0-classDump对比与mixin归属.md`；
  classDump 归档 `C:\mcv\client\evidence\classdump-archive-20261209\`。

### 13.3 E2'' 工具链（已就绪）

- native：`jniopsrepeat=<ms>` / `jniopsrepeatcount=<n>` 已实现（多轮 `event=jniops.run index= atMs=`；
  默认单轮行为不变）。DLL 151,781 B，sha256 `d4c0c34579a0…`；selfcheck **344**、jniops 自测 **66**、M0 **19** 全绿。
- runner-local（`_research/06-工具与代码/jvmti-对抗验收/`）：`E2-structural-probe.tsv`（33 ops × 5 轮）、
  `E2-patchdir-killxform.tsv`、`E2-runbook.md`、`E2-validate-jniops.ps1`（361 项校验通过）。
- 结构身份最强信号：`Launcher.launchPlugins`/`plugins` 的 `object:<运行时类>`
  （正常 `cpw.mods.modlauncher.LaunchPluginHandler` / `java.util.HashMap`；被劫持则 `MyLaunchPluginHandler`/`MyLaunchPluginsMap`）+ key 里是否出现 pig2 plugin。

### 13.4 E1 / E6 / E2'' 首轮结果（2026-12-09 18:45 更新）

**E1（pig2 启用、无补丁；证据 `_research/04-证据/logs/2026-12-09-客户端-E1-服务时序与自重启.md`）**
- **无自重启**（单 game JVM、`ModLauncher running`×1、新 classDump×1、无 crash，存活 +211 s、进世界 +150 s）。
- 时序（相对启动 0 点）：pig2 `MyXformer` 加入 TransformStore **+18 s**、`MyPlugin` 进 LaunchPluginHandler AFTER **+21 s**；
  本模组 `StarSwordMixinConfigPlugin` **+21 s**、`StarSwordMod.<init>` **+43 s**；MixinProbe 26/26 +138 s。

**E6（env premain；证据 `.../2026-12-09-客户端-E6-env-premain.md`）→ ✅ 可行**
- `JAVA_TOOL_OPTIONS=-javaagent:<路径含 pig2_agent 的 agent jar>`：premain **确实执行且早于 ModLauncher/模组类加载**；
  **pig2 未判脏、未自重启**（env 不进进程命令行 + 路径含 `pig2_agent` 双保险）。
- 这是当前唯一"**无外部进程 + 早于 ModLauncher**"的可用入口（`.JAR` 自附加最早只到 MixinConfigPlugin +21 s）。
- 遗留：需一次"可判脏"对照验证"重启后 premain 仍执行"（本轮未触发重启，N/A）。

**E2'' 首轮 + ext（v2 长窗口）—— ✅ 决定性结果（证据 `.../2026-12-09-客户端-E2-结构快照.md` §7）**
- **无补丁组 B-v2 在 run5（atMs=12671 ≈ 启动后 +17 s）发生完整结构替换**：
  `Launcher.launchPlugins` → `kakiku.pig2mod.xform.MyLaunchPluginHandler`（identity 504039516→499549569）、
  `plugins` → `MyLaunchPluginsMap`（size 8→9）、key **`pig2xform`** 出现（run5–9 恒在）；run7 `set.size` 0→32、run8 classLoader→TransformingClassLoader。
- **打补丁组 C-v2 全 10 轮（+2..+21 s）未发生替换**：`launchPlugins` 恒 `LaunchPluginHandler`、从不出现 `pig2xform`；
  补丁落地已证（`check.bytecodes`：killOtherXform*=`b1`、判定=`03ac`、MyXformer2.transform=`01b0`；reject=0；apply 早于 round0）。
- ⇒ **E2'' 主判据 PASS：`killOtherXform*`→void 补丁确实阻止了 pig2 的结构替换。**
  首轮 v1 的"C FAIL / B 未观测到替换"是**假结论**（窗口只到 +10.5 s < 替换时刻 +12.7 s；只枚举 8 对 key，第 9 个才是 `pig2xform`）。
- C-v2 中 `plugins` HashMap→LinkedHashMap 的新增 key 是**其它模组正常注册的 launch plugin**（`changyuanfazhe`、`the_trial_monolith_plugin`），
  属环境噪声；analyzer 判定语义已修正（非对手 transition 不判 FAIL）。
- **mixin 剥离与结构替换无关**：B-v2/C-v2 都丢 25 个 A-only 标记（Entity：A=181,270 / B=156,752 / C=156,919），
  C 结构已拦住但哨兵不恢复 → 剥离走结构替换之外的通道（候选：pig2 自身 Mixin `MxEntity` / `MyXformer`（本补丁只覆盖 `MyXformer2`）/
  `MyXformer2` 的 `(String,[B)` 重载 / `MyPlugin` AFTER 改写）。这是下一阶段主目标。
- 证据目录：B-v2 `C:\mcv\client\evidence\20261209-e2pp-B-v2`、C-v2 `...-C-v2`；analyzer 报告
  `_research/06-工具与代码/jvmti-对抗验收/E2-{B,C}-v2-report-v3.md`（v3 噪声语义：C-v2=**PARTIAL/exit3**
  「结构已阻止但哨兵 lost 25 → 剥离走另一通道」、B-v2=**FAIL/exit1**「MyLaunchPluginHandler+MyLaunchPluginsMap+pig2xform run5–9」）。
- 交付物现状：`dist/star_sword_mod-2.3.30.JAR` 已重建为**内嵌新 DLL**（2,230,964 B，jar sha256 `200e25fe…`，
  native sha256 `d4c0c345…`）；`tools/agent-channel-selftest.ps1` 用新 dist jar 复跑 **OK**（含真实 jar 提取断言）。

### 13.5 下一阶段接续（2026-12-09 收尾）

- **E2''-v3（serviceLookup 层）已完成**（2026-12-09 19:15，证据
  `_research/04-证据/logs/2026-12-09-客户端-E2-服务通道快照.md`）：
  - **B-v3**（无补丁）：`serviceLookup` 首见 run5（atMs=12750 ≈ +15.9 s）= `HashMap` size=3，
    key `mixin/pig2xform/fml`，**缺 `changyuanfazheService`**（其它模组 service 被剔除）；与 launchPlugins 劫持同轮；run5–9 恒定。
  - **C-v3**（+patchdir）：首见 run4 size=4，key 含 `changyuanfazheService`（其它模组保留），run4–9 **全程不变**；
    `Launcher.transformStore` vs `TransformationServicesHandler.transformStore` 两轮均同一对象。
  - ⇒ **`invalidOtherXformService` 的 serviceLookup 清洗通道存在，且被 killOtherXform 补丁阻止**；
    但 C 的 mixin 哨兵仍 lost 25 ⇒ **mixin 剥离既不在 launchPlugins 层也不在 serviceLookup 层**。
  - 严格性：+2~+12 s 两轮 serviceLookup 均 null（ModLauncher 未填充），"B 被清洗"是三点强推断（首见即缺项 +
    与劫持同轮 + C 对照保留），非逐帧观测替换动作。
- **剥离通道定位（继续）**：下一阶段主目标 = pig2 自身 Mixin（`MxEntity` 等）/ `MyXformer`（非-2，本补丁未覆盖）/
  `MyXformer2` 的 `(String,[B)` 重载 / `MyPlugin` AFTER 改写；扩展 patchdir 时注意 T5c 教训（不要给
  `ITransformer.transform(ClassNode)` 打 null；可考虑"返回原 ClassNode"的 spec kind 或先观测）。
- **E6 env premain（含自重启对照）：✅ 完全成立**（证据 `.../2026-12-09-客户端-E6-env-premain.md` §6/§7）：
  - 2026-12-09 19:19 组合注入实验：命令行放**不合规命名** `-javaagent:<plain_agent 路径>` 触发 f07 判脏 → pig2 自重启
    （pid 14784 → 1508，+10 s），`f03` 重建的命令行**丢掉了命令行 `-javaagent` 与 `-Dstar_sword.*`**；
  - 但 **`JAVA_TOOL_OPTIONS` 被新 JVM 继承** → JVM2 里 premain **仍执行且仍最早阶段**
    （`starsword-agent.log`：`loaded via premain | mode=PROBE` + `no target class loaded yet`）→
    **env premain 在自重启场景下可靠**，这是 Phase 2 分发路线首选。
  - **E1/E6 首轮结论修正**：harness 固定注入的 `-DPig2.hukkatsu=true` 会让 `MyCheckB.f10()` 直接 return false、
    连第一次判脏重启也抑制 ⇒ 首轮"无重启"只能写成"**hukkatsu 前提下未重启**"，不能当"pig2 判定干净"的证明。
  - **重启检测纪律**：f03 重建命令行的重启**不产生新 classDump、latest.log 被轮转** → 不能按 classDump 数/`ModLauncher running`
    计数判重启，要用 **game java pid 时间线 + agent 会话**。
- **M-A 开关落 config：已完成**（`agent/AgentConfig.java`：`<gameDir>/config/star_sword/agent.properties`，
  优先级 系统属性 > config > 默认，缺文件行为不变；已接 `NativeChannel`/`PocAgentBootstrap`；
  `AgentConfigSelfTest` 54 项 + agent-channel PASS，`compileJava` 通过；说明见 §3.1b）。
  动机已被 E6 实验证实：自重启会丢 `-Dstar_sword.*`（`poc.agent=0`、`log=true` 均丢失）。
- **剥离通道定位（下一阶段）**：主目标 = pig2 自身 Mixin（`MxEntity` 等）/ `MyXformer`（非-2，本补丁未覆盖）/
  `MyXformer2` 的 `(String,[B)` 重载 / `MyPlugin` AFTER 改写；扩展 patchdir 时注意 T5c 教训（不要给
  `ITransformer.transform(ClassNode)` 打 null；可考虑"返回原 ClassNode"的 spec kind 或先观测）。
- **扩展补丁集定位（2026-12-09 19:40，C-ext）**：PatchTool 新增 `identity` kind（selftest **1935**）+ 运行期 load 字节 dump
  （`C:\mcv\client\e2pp\dump-ext-load`，61 类，load sha 与 jar 一致）+ `patchdir-ext`（4 类 9 方法：原 m3ext3 集 +
  `MyXformer.transform`→identity + `MyPlugin.processClass`×2→false；PatchTool verify OK）。
  **C-ext 结果：补丁全部生效（apply 全成功、reapply refuse=0、check.bytecodes 回读符合），客户端健康、结构仍未被劫持，
  但 Entity 仍 156,919 / A-only lost 仍 25 ⇒ 剥离通道不在 MyXformer.transform / MyPlugin.processClass。**
  证据：`_research/04-证据/logs/2026-12-09-客户端-E2-扩展补丁集.md`。
  下一步候选（client-runner 建议，已按优先级排序）：
  1. **类扫描阶段剔除**（首选）：`MyPlugin.handlesClass`（→`EnumSet.noneOf`）/ `offerScanResultsToPlugins` / `initializeLaunch`，
     或 `MyLib2.processJarStream`/`findModClassFromJar`/`getModClassDataFromJar`（在其它模组 mixin 配置进入 Mixin 前剔除，
     符合"marker 是没应用而非被改写"；注意 `handlesClass` 返回 EnumSet，PatchTool 需 `null`/新 kind，谨慎——null 可能被 ModLauncher NPE）；
  2. **pig2 自身 Mixin**（次选）：`kakiku.pig2mod.mixin.MyMixin` / `MxEntity`。
  建议 `patchdir-ext2` 用同一 load dump 字节，先二分 1–2 个方法；已证安全项（MyXformer identity、processClass false）保留对照。
- **最终 dist 产物**：`dist/star_sword_mod-2.3.30.JAR` 2,244,076 B，jar sha256 `09d5372f…`，
  native sha256 `d4c0c345…`（含 AgentConfig 改动 + 新 DLL）。
- 基线（2026-12-09 19:25 终局回归）：selfcheck **344** / jniops 自测 **66** / attach **95**（18:00 全量；19:25 复跑因 self-test 自身长尾被 Lead 中止，非失败）/
  patch **1866** / agent-channel **OK**（含新 `AgentConfigSelfTest` 54 项）/ `compileJava :agent:compileJava` **BUILD SUCCESSFUL** /
  `distJar` **OK**（新 jar 内嵌 DLL 与 AgentConfig 类已核对）。
- analyzer 语义演进：v3.1（serviceLookup baseline=首个非 null 轮；`pig2xform` 是 pig2 合法自有 service，不判对手新增）；
  真实回归 B-v3=FAIL、C-v3=PARTIAL（旧 v3 的 C FAIL 为误报）。

### 13.6 剥离通道已定位（2026-12-09 19:50 收官）

- **ext2（扩展补丁集）成功关闭 mixin 剥离**：`patchdir-ext2`（5 类 15 方法：原 killxform 集 + `MyXformer.transform`→identity +
  `MyPlugin.processClass`×2→false + `MyPlugin.initializeLaunch`→void + `MyLib2.processJarStream`→void +
  `MyMixin.onLoad/myMain/editClassNodeMethods/editMethods`→void）
  → **Entity 156,919 → 184,202 B**，mixin 哨兵 **lost 25 → 8**（剩余 8 为 `handler$zjh000$*`/`mixinextras$bridge$*` 的
  同源 hash/序号改名 artifacts，对应新出现的 `handler$zmd000$*` 等，属**等价恢复**），added 含 `MxEntity`（pig2 自身 mixin 正常）。
- **二分结果**：`patchdir-ext2-scan`（ext + initializeLaunch + processJarStream）与 `patchdir-ext2-mixin`（ext + MyMixin 4 方法）
  **各自单独都能恢复**（两组 Entity 均 184,202、lost 均同 ext2）⇒ 剥离是 pig2 一条
  **"扫描阶段收集（`MyLib2.processJarStream`/`MyPlugin.initializeLaunch`）→ Mixin 应用阶段编辑剔除（`MyMixin.onLoad/myMain/editClassNodeMethods/editMethods`）"流水线，
  断开任一端即失效**。
- 证据：`_research/04-证据/logs/2026-12-09-客户端-E2-扩展补丁集.md` §7/§8；analyzer 报告 `E2-C-ext2{,-scan,-mixin}-report.md`；
  会话目录 `C:\mcv\client\evidence\20261209-e2pp-C-ext2{,-scan,-mixin}`。
- 可选的下一步收敛（非必须，安全考虑）：层内再二分到 2–3 方法最小集（预测 MyMixin 的 `editClassNodeMethods`/`editMethods` 为核心）。

### 13.7 E6 env premain 工程化（2026-12-09 19:41 交付）

- `tools/starsword-premain-setup.ps1`：暂存 agent jar 到 `<gameDir>/config/star_sword/premain/<CompatPathSegment>/`，
  校验 MANIFEST `Premain-Class`/`Agent-Class` + sha256，打印 `set`/`$env:`/`setx` 用法，可选 `-WriteLauncherCmd` 生成包装 cmd；
  `-CompatPathSegment` 由运行者传入（文档示例 `pig2_agent`，工具不硬编码对手名）。
- `docs/e6-env-premain-deployment.md`：原理（f03 丢命令行 `-javaagent`/`-Dstar_sword.*`、f07 路径子串豁免、env 继承）、
  HMCL/PCL/包装 cmd 三选一部署、验证（`Picked up JAVA_TOOL_OPTIONS`、`loaded via premain`、pid 时间线判重启、
  `/starsword agent status`）、回退、限制（片段必要性、env 全链生效、开关必须走 config）。
- `tools/agent-channel-selftest.ps1` 新增 2 个只读 MANIFEST 检查 → **PASS=20/0**。

### 13.8 通用化原则（2026-12-09 22:00 用户明确，**长期纪律**）

> **研究对手只是为了理解"新的层级"——仓库里的模组源码、native、tools 不应硬编码对手的类名/方法名/文件名/关键字。**
> 对手相关的具体值只能出现在两类位置：
> 1. **运行者本地声明**：`_research/06-工具与代码/jvmti-对抗验收/` 下的 spec/TSV/runbook 命令、`C:\mcv\client\` 实验数据；
> 2. **运行者运行时参数**：客户端 harness 的 `-AdversaryJarRegex` / `-AdversaryLogTokens`、analyzer 的
>    `-OpponentPluginKeys` / `-OpponentServiceKeys` / `-OtherMod*` 等（工具内默认空，不内置任何对手名）。

**分层落点**
| 层 | 要求 |
| --- | --- |
| `src/main/java/**`（模组本体） | 零对手名（注释也只能用"对抗实现/腐蚀型模组"等中性词）；本次已清理 6 处注释 |
| `native/**`、`tools/**` | 零对手名（含注释/默认值/示例）；工具只接受运行者参数 |
| `build.gradle`/构建脚本 | 零对手名 |
| `_research/**` | 允许出现对手名（证据/数据/runbook/spec/实验命令）；这是"运行者本地声明"层 |
| `docs/**` | 主文档用中性术语；实测证据引用指向 `_research`，不在部署/工具文档里写对手名 |

**本次审计（2026-12-09 22:05）**
- `native/`、`agent/`：0 命中（此前红线检查一致）。
- `src/main/java`：原 6 处注释命中（`PocAgentBootstrap`×2、`NativeChannel`、`HybridChannelPolicy`、`AgentConfig`、
  `ClientMechanicPresets`）→ 已改为中性表述（"某些对抗实现/对抗实现/同类编辑器工具"），源码 0 命中。
- `tools/`：`mc-client-verify.ps1`、`starsword-premain-setup.ps1` 原含对手名（场景名/正则/示例），正在按
  task-21（harness 通用化：`-Scenario baseline|adversary|custom` + `-AdversaryJarRegex` + `-AdversaryLogTokens`）与
  task-22（premain setup/部署文档去对手名）改造，完成后应 0 命中；自查命令：
  `Select-String -Path tools\*.ps1 -Pattern 'pig2|kakiku|MyLib|MyXformer|MyPlugin|hukkatsu'` = 0。
- `_research/` 与本文件保留对手名属允许层（数据/证据引用）。

> **例外**：`docs/handover-*.md` 与 `docs/review-*.md` 是会话交接/评估文档，**允许**保留历史证据与实测引用
> （包括对手名）；只要求"部署/工具/API 类文档"（如 `docs/e6-env-premain-deployment.md`）与仓库代码/工具保持干净。
>
> **审计命令（每次改动后跑，期望输出 0）**
> ```powershell
> Select-String -Path (Get-ChildItem src\main\java,native,agent\src -Recurse -Include *.java,*.c,*.h) `
>   -Pattern 'pig2|kakiku|MyLib2|MyXformer|MyPlugin|MyMixin|MxEntity|hukkatsu|stardome'
> Select-String -Path tools\*.ps1 -Pattern 'pig2|kakiku|MyLib2|MyXformer|MyPlugin|hukkatsu'
> ```
>
> **2026-12-09 22:10 状态**：`src/main/java` 的 6 处注释已中性化（Lead 完成，`compileJava` BUILD SUCCESSFUL）；
> `mixinmon/` 3 处"星-穹工程/StarDome"归属注释与 `tools/{mc-client-verify,starsword-premain-setup}.ps1`、
> `docs/e6-env-premain-deployment.md` 的清理已交给 task-24 统一收尾并在完成后复查 0 命中。

> **2026-12-09 22:25 清理完成（task-24 验收）**
> - `tools/mc-client-verify.ps1` 通用化：`-Scenario baseline|adversary|custom`；
>   新增 `-AdversaryJarRegex`（adversary 必填）/`-AdversaryLogTokens`/`-AdversaryJvmArgPrefixes`；
>   **不再默认注入任何对手专属 `-D` 参数**（实验参数由运行者 `-ExtraJvmArgs` 显式传入，例如自重启实验需显式传
>   `-DPig2.hukkatsu=false`）；备份/恢复/watchdog 均按 `AdversaryJarRegex`。
> - `tools/starsword-premain-setup.ps1`、`docs/e6-env-premain-deployment.md`、`mixinmon` 3 注释已中性化。
> - 审计（Lead 复核）：`src/main/java`+`native/`+`agent/src` **0 命中**；`tools/*.ps1` **0 命中**；
>   `compileJava :agent:compileJava` BUILD SUCCESSFUL；`agent-channel-selftest.ps1` **OK**。
> - 写作用域外残留：`docs/jvmti-native.md`（5 行，由 task-25 处理）；`docs/borrowed-from-stardome-editor.md`
>   属另一条并发线（文件名即他模组名），**本线不动，交该线/用户决定是否迁到 `_research`**。
> - `docs/handover-*.md` / `docs/review-*.md` 例外保留历史证据引用（见上）。

---

## 14. 2026-12-09 晚（第二轮）· M-A 闭环 / ext3 最小集 / M5 redefine / attach P1 / 重启停滞根因

> 本轮由 Lead + 智能体团队（attach-p1 / native-m5 / patch-convergence / m-e-a）执行；工作区除本轮改动外已提交
> （基线提交 `7a7c1d1`）。共享任务板：task-1（attach P1）✅、task-2（M5 redefine）✅、task-3（ext3 收敛）✅、
> task-4（M-E-a）进行中。

### 14.1 已完成并实测

| 项 | 结果 | 证据/产物 |
| --- | --- | --- |
| **M-A 混合通道闭环（C7）** | ✅ pig2 关/开两种会话：产品路径 `native` helper exit=0 → `NATIVE_ACTIVE` → **`方法层通道 -> NATIVE + Java 钩子（hybrid…）`**；Java agent 7 类 retransform + watchdog 启动；pig2-on **in-world +153 s / alive +194 s / overlay 逐帧 / 0 crash / 无自重启** | `_research/04-证据/logs/2026-12-09-客户端-C7-混合通道.md`；会话 `C:\mcv\client\evidence\20261209-C7-pig2off-hybrid`、`…-C7-pig2on-inworld` |
| **ext2→ext3 最小集收敛（实机）** | ✅ **5 类 / 11 方法**（ext 核心 9 行 + `MyMixin.editClassNodeMethods/editMethods`）：`patch.load` 5 类、`patch.apply` 全成功、`patch.reapply` refuse=0、`patch.reject`=0；回读两方法 len=1 `b1`；**Entity=184,202 B**；A-only lost=8（与 ext2 三组逐条相同的 hash/序号 artifacts）；结构未被劫持 | `_research/06-工具与代码/jvmti-对抗验收/E2-patchdir-ext3-mixin-min.tsv` + `native/patch/build/e2-candidates/patchdir-ext3-mixin-min`；证据 `…-E2-扩展补丁集.md` §9 |
| **M5 redefineClasses 覆盖路径** | ✅ WATCHDOG 自测 32→**92 项**（5 用例：retransform on/off、redefine control/on/off；`-Injection attach|startup` 两种模式均实测 92/92）。**实测修正**：JDK17 HotSpot 上 redefine **会经过 CFH**，`patch.reapply` 同步顶回 → 无 transient 窗口 | `native/starsword_jvmti/selftest/run-watchdog-selftest.ps1`、`TamperAgent.java`（v2 双入口）、`README.md` §11.7/§13.7 |
| **attach P1** | ✅ `--supervise`（监护换 PID 重附，giveup→退出码 8）+ `--marker-optional/--marker-wait`（超时仍注入）；自测 95→**145 项**（非沙箱 Lead 实测全绿，含新跨进程用例） | `tools/jvmti-attach/`（4 文件） |
| **重启停滞根因（新发现）** | ✅ 线程栈定位：对手判脏自重启后，其 java-agent transformer 在 `MyCheck$C.dec`（`Cipher.getInstance`）**自旋**（31 s 内 19.75 s CPU）卡住 jerotesvillage 模组构造 → ModLoader 永不完成；另有 `MyHelper.preventForgeEventAttack` 线程自旋。**与本模组无关（mod 日志未开始写）** | `_research/04-证据/logs/2026-12-09-客户端-C7-混合通道.md` §3/§3.1；归档 `_research/04-证据/dumps/2026-12-09-restart-stall/` |
| **离线基线（本机）** | attach **145** / patch **1935** / selfcheck **356** / M0 **19** / M2 **40** / dump **24** / check **11** / jniops **66** / watchdog **92** | 见 §5 |
| **M-E-a（基线/检测/恢复）** | ✅ **本轮完成**：native 新增 `baselinedir`/`verify`/`restore`（协议 **v0.3.0-me**）；`verify` 周期 `GetBytecodes` 方法字节码多重集指纹 vs 首探捕获基线，drift 时 `RetransformClasses` + hook 回放基线整类字节；事件 `baseline.*`/`verify.*`/`restore.*`；**自测 77 项（4 用例，startup/attach 两种模式）**；实测恢复延迟 **454 ms @ verify=500**；watchdog 92 项无回归。已知限制：方法体粒度、不跨重启、字段级不在闭环 | `native/starsword_jvmti/selftest/run-verify-selftest.ps1`；`PROTOCOL.md` §4.8；`README.md` §11.8 |
| **dist 产物** | 若 DLL 变更需 `gradlew distJar` 重建（M-E-a 后 DLL 163,673 B / sha `91818167…`） | `dist/star_sword_mod-2.3.30.JAR` + `.sha256` |

### 14.2 关键新结论

1. **M-A 交付形态成立**：`.JAR`（大写扩展名躲对手扫描）+ 内嵌 DLL 自提取自附加 + native 反腐蚀 + hybrid Java 钩子，
   在对手在场的客户端里稳定工作（C7-on 完整 PASS）。唯一人工项：星辉剑打 Flashfur 断根观感（用户侧）。
2. **mixin 剥离可用最小集关闭**：5 类/11 方法即可（比 ext2 少 4 方法，改动面更小）。"扫描端"与"Mixin 编辑端"断任一端都生效；
   本轮选更小的编辑端。
3. **`redefineClasses` 在本机 VM 上不是 watchdog 的下一个周期兜底项**：hook 第一层就同步拦截（watchdog 关也成立）。
   → 交接 §8.2 旧表述已修正；watchdog 仍是对"绕过 hook 的 VM"的兜底。
4. **"接受一次重启"分发路线在本对手版本下不可行**：f07 的 provider 计数判脏在本 mod 集下恒触发
   （非白名单 `changyuanfazheService`），重启后对手 transformer 自旋卡死。
   → **分发首选 E6 env premain（`JAVA_TOOL_OPTIONS` + 路径含 compat 片段）或外部早注入 patcher**；
   所有 `-Scenario adversary` 实机轮**必须显式** `-ExtraJvmArgs "-DPig2.hukkatsu=true"`（harness 不再内置；ext3 报告命令已修正）。
5. **`-DPig2.hukkatsu=true` 是"实验/分发的前提开关"而非可选优化**：不传则 +10~12 s 必重启（现在已知重启会卡死）。

### 14.3 现场状态（本轮结束时）

- 客户端未运行；mods 已由 harness 自动恢复（`C:\mcv\mods-archive\mc-client-verify-20261209-*` 为各轮备份）；
  服务端未触碰（`mcserver status = not running` 未变）。
- `dist/star_sword_mod-2.3.30.JAR` 已随 M-E-a 重建：**2,248,964 B**、jar sha256 `04752653…e9b3b5`、
  内嵌 DLL sha256 `91818167…6acd`（163,673 B，协议 0.3.0-me）；`dist/star_sword_mod-2.3.30.sha256` 同步更新。
- 工作区未提交改动（本轮）：`tools/jvmti-attach/*`（4 文件）、`native/starsword_jvmti/*`（M5 redefine + **M-E-a**：
  `ss_baseline.*`/`ss_verify.*`/`ss_hook.c`/`ss_options.*`/`ss_types.h`/`ss_agent.c`/`ss_util.*` + `PROTOCOL.md`/`README.md`/
  `selftest/*`/`selfcheck.ps1`）、`_research/`（5 个证据/分析文件 + 1 个 restart-stall dump 目录）、
  `docs/{jvmti-native,handover-*}.md`、`native/README.md`、`dist/*`。

### 14.4 下一轮（按优先级）

1. **M-E-a 收尾已完成** → 下一项 **M-E-b**（结构/事件不变量：`Launcher.launchPlugins`/`transformStore`/事件订阅数基线化 + 恢复）
   或 **真机 E4**（人为篡改→恢复时延/次数、30 min 长跑误报/开销）。
2. **Phase 2 分发工程化（E6 env premain / 外部 patcher）**：
   - E6 路径已有 `tools/starsword-premain-setup.ps1` + `docs/e6-env-premain-deployment.md`；agent jar 已有 `Premain-Class`，
     但**"premain 如何带 patchdir 注入 native agent"尚未工程化**（当前 agent jar 不含 DLL，premain 只装 Java 钩子）；
     下一步要么 premain 触发 helper 加载 DLL（需定位 DLL：config 路径/从 mods `.JAR` 提取），要么走外部 patcher。
   - 注意本环境必须 `-DPig2.hukkatsu=true`（或用户侧等价开关）才能避免重启卡死。
3. **ext3 下一刀（可选）**：`E2-patchdir-ext3-mixin-min-single.tsv`（仅 `editClassNodeMethods` 单方法）实机对照，
   预期与 11 方法一致（分析见 `E2-ext3-min-analysis.md` §6）。
4. **distJar 重建**（本轮已随 M-E-a 执行：新 DLL 自动内嵌 + `agent-channel-selftest` 复跑）。
5. **A1–A3 native 攻击面**（§8.4，双通道；A1 调度器 / A2 句柄集合 / A3-L5 原语包）。
6. **用户人工验收项**：pig2 开 + 2.3.30，进世界后星辉剑打 Flashfur 验断根；观察面板文字/闪电是否恢复。

### 14.5 给下一个会话的第一组命令

```powershell
git status --short
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selfcheck.ps1            # 548 项
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-watchdog-selftest.ps1 # 92 项
cmd /c tools\jvmti-attach\build.cmd                                                                 # 145 项（需可 attach 的上下文）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-verify-selftest.ps1   # M-E-a（77 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-invariant-selftest.ps1 # M-E-b/c（153 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\patch\selftest.ps1                      # 1935 项
# 客户端（需 unrestricted；pwsh 管道禁止，用文件重定向）：
# -Scenario adversary -AdversaryJarRegex '<runner-regex>' -ExtraJvmArgs "-DPig2.hukkatsu=true" ...
```





---

## 15. 2026-12-09 深夜 · Phase 2 完成：E6 env premain 早注入（分发路线成立）

> 本轮目标：把 E6 env premain 从"可行性实验"做成**可部署的产品路线** —— 用
> `JAVA_TOOL_OPTIONS=-javaagent:<agent jar>=...` 在 ModLauncher 之前进入 JVM（无外部常驻进程，不新增
> `ITransformationService`、不触发对手 provider 判脏），并真正把对手的"结构替换 + mixin 剥离"关掉。

### 15.1 结论

| 方案 | 结果 |
| --- | --- |
| 纯 Java premain `ClassFileTransformer` + patchdir | ⚠ **能打上但不生效**：4 类在加载期 `patch.apply` 成功、进世界、0 crash，但 `Entity` 仍 156,973（剥离未被阻断）→ java-agent 链里替换对手自有类不足 |
| **premain 只做最早触发点 → 拉起 `Attacher` helper → native agent（patchdir 由 native CFH 应用）** | ✅ **成立（产品路线）**：干净环境实测 `Entity=184,202 B`（与 A/ext2/ext3 基线逐条一致）、进世界、alive +113 s、0 crash、无自重启；单 helper 642 ms、native 在 **+3.5 s** 就位、4 类加载期命中 |

### 15.2 实现（agent/ 子项目，纯 JDK）

1. **`mode=patch` + `patchdir=<dir>`**（纯 Java 加载期补丁，保留能力；用于非对手自有类的加载期修正，
   也作为对照/回退）：`PatchDirTransformer` 按"类名 + 入口字节 SHA-256 == manifest orig"命中替换，
   `patch.apply/patch.reject/patch.error`、`patch.disabled reason=noPatchDir|badManifest`。
2. **`nativeattach=auto|<dll路径>` + `mode=native`**（Phase 2 主路线）：
   `NativeEarlyAttach` 在 premain 里定位 DLL（显式路径 → config `star_sword.native.lib`/`native.dir`
   → `mods/star_sword_mod-*.JAR` 内嵌资源解到 `config/star_sword/premain/native/<sha12>/`），**异步**拉起
   `java -cp <agent.jar> ...Attacher <pid> --lib <dll> --lib-options "<opts>"`；日志 `premain.native.*`。
   加固：子进程**移除 `JAVA_TOOL_OPTIONS`/`_JAVA_OPTIONS`/`JDK_JAVA_OPTIONS`**（防递归/错误 attach）、
   helper 小内存（`-Xms16m -Xmx64m -XX:MaxMetaspaceSize=96m`）、helper 标记属性防递归、失败重试一次。
3. **部署链** `tools/starsword-premain-setup.ps1`：`-AgentOptions`/`-PatchDir`（patchdir 逐行契约校验：
   4 列 TAB、64-hex、classes 存在且 SHA 与 manifest 第 3 列一致）、打印 `set`/`$env:`/`setx` 三种
   `JAVA_TOOL_OPTIONS`、可选包装 cmd；`docs/e6-env-premain-deployment.md` 增补"加载期补丁"与
   "运行者必传参数"（重启抑制开关走 `-ExtraJvmArgs`，文档零对手名）。
4. 自测：`agent/selftest/premain-patch-selftest.ps1` **59 项**、`premain-nativeattach-selftest.ps1` **92 项**
   （含 env 真机形态/递归断言/重试/内嵌提取/负例）；`tools/agent-channel-selftest.ps1` **24 项**。

### 15.3 部署形态（运行者侧，数据化）

```properties
# <gameDir>/config/star_sword/agent.properties
star_sword.native.options=log=<gameDir>/logs/star_sword_jvmti.log,patchdir=<patchdir 绝对路径>
# native.lib 可省略：会自动从 mods/star_sword_mod-*.JAR 内嵌资源提取 DLL（已验证）
```

```
JAVA_TOOL_OPTIONS=-javaagent:<gameDir>\config\star_sword\premain\<compat-segment>\star_sword_agent.jar=mode=native,nativeattach=auto
```

- 验证判据：`premain.native.spawned exit=0`（单 helper）+ `premain.native.helperEnv ... cleared`；
  helper 日志无 `Picked up JAVA_TOOL_OPTIONS`；native 日志 `agent.start`/`patch.manifest.done`/`patch.apply mode=load`；
  classDump `Entity≈184,202 B`；进世界、0 crash、无自重启。
- 证据：[`_research/04-证据/logs/2026-12-09-客户端-Phase2-premain早注入.md`](../_research/04-证据/logs/2026-12-09-客户端-Phase2-premain早注入.md)。

### 15.4 两个坑（新踩，务必记住）

1. **helper 继承 `JAVA_TOOL_OPTIONS` → 递归**：helper 进程会再跑我们的 premain 并 spawn 下一层，且
   `ProcessHandle.current().pid()` 变成 helper 自己 → native attach 到错误 JVM；递归链可泄漏大量孤儿 helper
   （本轮实测 121 个），最终把游戏 JVM 拖到原生 OOM（`hs_err` G1 mmap 失败）。修复见 §15.2-2。
2. **mods 目录多版本对手并存污染结论**：本轮运行中途 mods 里多了一个新对手版本 jar，而
   `-AdversaryJarRegex` 只管理旧版本 → 两个版本同时生效、补丁只命中旧版本 → Entity 判据"假失败"。
   **判据异常时先核对 mods 目录实际生效的对手文件集合**；`-AdversaryJarRegex` 应覆盖全部可能生效的对手 jar。

### 15.5 下一轮（按优先级）

1. **新对手版本（2.8.3）通用性回归**（本轮发现的新样本，下一轮首选）：用 2.8.3 的类重新生成 patchdir，
   在 env premain + native 早附加下验证 `Entity` 恢复 —— 满足"换一个同类对手样本、不改 native 代码即自保"。
2. **M-E-b**：结构/事件不变量基线化 + 检测（Win32 窗口不做）。
3. **A1–A3 native 攻击面**（§8.4 双通道）。
4. **孤儿 helper 防护**：agent 侧加 shutdown hook 强杀 helper（本轮修复后未再泄漏，属加固项）。
5. 用户人工验收项：对手开 + 2.3.30，进世界星辉剑打 Flashfur 验断根。

### 15.6 本轮产物与基线

- **dist 重建**：`dist/star_sword_mod-2.3.30.JAR` = **2,267,790 B**、jar sha256 `4b8ff272…`、
  内嵌 DLL sha256 `91818167…`（163,673 B）、内含新 `agent/star_sword_agent.jar`（含 premain patch/nativeattach）；
  `dist/star_sword_mod-2.3.30.sha256` 同步更新；`tools/agent-channel-selftest.ps1` 用新 dist jar 复跑 **OK**。
- agent 自测（Lead 实测）：premain-patch **59** / premain-nativeattach **92**（`-SkipBuild` 91）/ agent-channel **24**。
- 其余不变（§5）：attach 145 / patch 1935 / selfcheck 421 / M0 19 / M2 40 / dump 24 / check 11 / jniops 66 /
  watchdog 92 / verify 77。
- 现场已恢复：客户端未运行；mods 恢复为 `<对手>.bak_clienttest2` + `pig2mod-1.20.1-2.8.3.jar`（用户新样本，
  未动）+ `star_sword_mod-2.3.30.JAR`；本轮临时写入的 `config/star_sword/agent.properties`、
  `config/star_sword/premain/` 与两次 OOM 的 `hs_err_pid*.log` 已清理；孤儿 helper 进程已全部 kill。
---

## 16. 2026-12-09 深夜（接 §15）· 新对手版本通用性回归 ✅

> 目标：验证"换一个同类对手样本（新版本）、**不改 native/工具代码**，只换运行者本地 spec/patchdir 即可自保"
> （§12.8 通用性验收标准）。样本：`pig2mod-1.20.1-2.8.3.jar`（988,028 B / 131 classes）。

### 16.1 结果（一次客户端会话，env premain → helper → native 早附加）

| 判据 | 实测 |
| --- | --- |
| 补丁命中 | `patch.manifest.done entries=5`；`patch.apply` 5 类 / 15 方法（MyXformer/MyPlugin/MyLib2×2/MyXformer2/MyMixin），全在 load 期 |
| reject | **0** |
| Entity（剥离判据） | **184,256 B**（恢复级；A 无对手基线 181,270 / 被剥离 ≈156,752~156,973） |
| mixin 哨兵（vs A） | lost **8** = `handler$zjh000$*`×7 + `mixinextras$bridge$m_20015_$565`（同源 hash 改名 artifacts）；added 10 = `handler$zmg000$*`×7 + `$572` + `MxEntity`/`MxEntity.java` → **等价恢复** |
| 结构 | `launchPlugins` 恒 `LaunchPluginHandler`、`serviceLookup` 稳定、无 `pig2xform` key、transformStore 同一对象（analyzer 全 `[OK]`） |
| 健康 | in-world +75 s、alive +116 s、0 crash、无自重启 |
| analyzer | `PARTIAL / exit 3`（v3.1 语义：lost=8 为生成命名差异，与 ext2/ext3 判读口径一致） |

⇒ **通用性回归通过**：新版本只换了 `MyLib2`(a0b514…)/`MyPlugin`(962ff58…)/`MyXformer`(a1a6c2c…)/`MyXformer2`(666d5df…)/
`MyMixin`(eeec975…) 的字节，15 个方法名/descriptor 完全同构，**零代码改动**、只换 spec/patchdir 即恢复。

### 16.2 工作流（每次对手升级照此执行，运行者本地数据）

1. `PatchTool scan <新 jar> --spec=<spec> --list-methods` 确认目标类/方法同构（本轮 5/5 类、15/15 方法）；
2. `PatchTool patch <新 jar> <out-patchdir> --spec=<spec>` + `verify`（orig sha 由 jar 计算，天然版本锁）；
3. `config/star_sword/agent.properties` 的 `star_sword.native.options` 里 `patchdir=` 换成新 patchdir；
4. env premain（`mode=native,nativeattach=auto`）启动客户端，按 §16.1 判据验收。

- 本轮 spec：`_research/06-工具与代码/jvmti-对抗验收/E2-patchdir-283.tsv`；
  patchdir：`native/patch/build/e2-candidates/patchdir-283`（gitignored，可重建）。
- 证据：`_research/04-证据/logs/2026-12-09-客户端-2.8.3-通用性回归.md`；
  analyzer 报告 `E2-C-283-report.md`；会话 `C:\mcv\client\evidence\20261209-generalization-283\`。

### 16.3 一处旧结论的纠正

§15.1 表里"纯 Java premain 补丁能打上但不阻断剥离"**已作废/待复核**：那两轮客户端会话受"mods 目录同时存在
两个对手版本"污染（新版本未被 patchdir 命中，native reject 的 `a0b514…` 正是 2.8.3 的 MyLib2；
纯 Java 轮里 reject 的 `MyMixin=eeec975…` 也正是 2.8.3 的字节）。干净环境**未单独复测**纯 Java 路线；
产品路线（premain→native）已在 2.8.2 / 2.8.3 双版本实测成立。

### 16.4 下一轮

1. **对手继续升级时**：按 §16.2 工作流，零代码改动回归（建议把"对手版本 + 对应 patchdir sha"记入运行者 runbook）。
2. M-E-b（结构/事件不变量）与 A1–A3（§8.4 双通道）仍是后续主线。
3. 用户人工验收项不变：对手开 + 2.3.30，进世界星辉剑打 Flashfur 验断根。
---

## 17. 2026-12-09 深夜（接 §16）· M-E-b 完成：结构/事件不变量基线化 + 周期检测 ✅

> 目标（§12.6 M-E / §15.5-2）：native agent 周期检测"结构身份 / 事件注册规模 / 健康计数器"，**只检测不恢复**；
> 运行者 TSV 声明、代码零目标名。协议 **v0.3.0-me** 扩展（本轮 DLL **180,704 B** / sha `db7624…`）。

### 17.1 契约（PROTOCOL §4.9）

- options：`invariants=<file>`（运行者本地 TSV，缺省关）+ `invariantms=<ms>`（0=关；500..3600000；默认 2000）。
- 文件：每行 `name <TAB> probe <TAB> matcher <TAB> expected [<TAB> flags(once)]`；
  probe 复用 §4.6 **只读 op**（`getstaticfield/getinstancefield/callstatic/callinstance`，`key=value` + `save=/ref:` 跨行引用）；
  matcher：`equals/notEquals/contains/notContains/present/absent/regex`（受限正则）；
  actual 编码同 §4.6（`object:<运行时类名>` 即结构身份判据）。
- 事件：`invariant.disabled|config|limit|start|tick|drift|recovered|error|done`；**稳定轮 tick 为 DEBUG 级**
  （首轮/有 drift/error 时 INFO），drift/recovered/error 只在状态翻转时记；tick 带健康计数器
  （hookCallbacks/patchApplies/watchdogTicks）。
- 自测：`run-invariant-selftest.ps1` **73 项**（6 用例：ok/drift/error/off/badfile×2，`-Injection startup|attach`）；
  `selfcheck.ps1` **493 项**（+72）。

### 17.2 客户端实机验证（2.8.3，env premain + native 早附加）

- **正例（+patchdir-283）**：9 条不变量（结构身份 5 + 事件 3 + 服务规模 1）**全程无结构性 drift**；
  仅 `service_lookup_class` 在 ModLauncher 未填充期有 1 次 `null → HashMap` 瞬态 drift 并 `recovered`（时序噪声）。
  Entity=184,256（剥离已关闭）。
- **反例（不给 patchdir）**：**第 7 轮（约 +14 s）即检测到对手结构劫持**：
  - `invariant.drift round=7 name=launch_plugins_class expected=object:cpw.mods.modlauncher.LaunchPluginHandler
    actual=object:kakiku.pig2mod.xform.MyLaunchPluginHandler prevActual=object:cpw.mods.modlauncher.LaunchPluginHandler`
  - `invariant.drift round=7 name=service_lookup_size expected=4 actual=int:3`
  - 持续到 round 96–98（`ok=7 drift=2 error=0`；`hookCallbacks` 持续增长）；Entity=156,806（被剥离，与 drift 一致）。
- 标定值（运行者数据）：`serviceLookup.size=4`；`EventBus.listeners.size` 启动期增长、稳态约 73–109（不适合固定 equals，
  用 `regex ^int:[1-9][0-9]+$` 断言"事件注册表仍非空/规模大"）。
- 运行者不变量文件：`_research/06-工具与代码/jvmti-对抗验收/M-Eb-invariants-283.tsv`
  （运行时副本 `C:\mcv\client\e2pp\data\meb-invariants.tsv`；ASCII 路径避免 config 编码坑）。
- 证据：`_research/04-证据/logs/2026-12-09-客户端-M-E-b-不变量检测.md`；
  会话 `C:\mcv\client\evidence\20261209-meb-positive-b\`、`…-meb-negative\`、`…-meb-calib2\`。

### 17.3 已知限制（README §15.28–31 / PROTOCOL §4.9）

1. 只检测不恢复（恢复 = M-E-a 类字节路径；**结构/事件恢复 = M-E-c 候选**）；
2. 首轮目标类未加载会先记 `invariant.error reason=notFound`（随后自动转 ok，无需重 attach）；
3. 启动早期个别行瞬态 `null` drift + `recovered`（时序噪声，非故障）；
4. 稳定轮 tick 为 DEBUG 级，需要每轮汇总时 `loglevel=debug`；
5. actual 缓冲 320B 截断；`object:` 只给运行时类名；regex 受限子集；probe 只读；
6. 事件精确计数跨会话不稳定 → 用正则/相对判据；"某具体事件监听数"需先经 MC 类加载器取事件 Class（本轮未启用）。

### 17.4 本轮产物与基线

- DLL：**180,704 B** / sha256 `db7624…f47`（0.3.0-me，含 M-E-b）。
- dist 重建：`dist/star_sword_mod-2.3.30.JAR` = **2,275,998 B** / jar sha `45fd5cf6…` / 内嵌 DLL `db7624…`；
  `dist/star_sword_mod-2.3.30.sha256` 已更新。
- 全量离线回归（新 DLL）：selfcheck **493** / invariant **73** / verify 77 / watchdog 92 / m0 19 / m2 40 /
  dump 24 / check 11 / jniops 66 / attach 145（先前实测）全绿。
- 现场已恢复：客户端未运行；mods 恢复（2.8.2 `.bak`、2.8.3 启用、star_sword 2.3.30.JAR）；
  临时 `config/star_sword/agent.properties` 与 `config/star_sword/premain/` 已清理。

### 17.5 下一轮

1. **M-E-c（可选）**：结构/事件 drift 的自动恢复（复用 M-E-a restore 思路 + jniops set 原语；结构恢复需谨慎）；
2. **A1–A3** native 攻击面（§8.4 双通道）仍是主线；
3. 综合演练：找机会开 `patchdir + verify + watchdog + invariants` 一起跑长会话（30 min），观察开销/误报；
4. 用户人工验收项不变（星辉剑打 Flashfur 断根观感）。
---

## 18. 2026-12-09 深夜（接 §17）· M-E-c 完成：结构/事件 drift 自动恢复 ✅

> 目标（§12.6 M-E / §17.5-1）：在 M-E-b 检测之上增加"**基线捕获 + 运行者声明的恢复动作**"，
> drift 时自动写回/调用并立即复探；内置尝试上限防恢复风暴。代码零目标名，恢复动作全部运行者 TSV 声明。

### 18.1 契约（PROTOCOL §4.9 扩展）

- 文件 4~6 列：`name <TAB> probe <TAB> matcher <TAB> expected [<TAB> flags] [<TAB> restore]`；
  列 6 `restore` 与 probe 同语法（`setstaticfield`/`setinstancefield` 为主，也允许 `call*`）；
  `value=baseline` / `aN=baseline` = **本行首次成功探测捕获的基线值**（标量 typed / 对象·字符串 JNI 全局引用）；
  多动作 `|` 分隔（最多 4 个，遇失败停止）；第 5 列若以恢复 op 名开头则视为 restore（兼容旧写法）。
- options：`invariantrestore=0|1`（默认 1）、`invariantrestoremax=<n>`（默认 3，0..1000；0=只报告不恢复）。
- 流程：首探成功 → `invariant.baseline`（每行一次）→ drift → 执行 restore（异常隔离）→ **立即复探** →
  `invariant.restore name= ok=0|1 before= after= baseline= attempt= tookMs=` → 下轮 `invariant.recovered`；
  累计达 max 或连续失败 3 次 → `invariant.restore.limit` 停止（检测继续）。
- 自测：`run-invariant-selftest.ps1` **153 项 / 11 用例**（新增 restore-ok 对象/标量/整只集合引用、restore-collection、
  restore-disabled、restore-limit、restore-badspec）；`selfcheck.ps1` **548 项**（+55）。

### 18.2 客户端实机验证（2.8.3，无 patchdir 反例）

- 基线：`invariant.baseline name=launch_plugins_class actual=object:cpw.mods.modlauncher.LaunchPluginHandler`。
- 第 8 轮检测到对手劫持 → **自动恢复成功**：
  `invariant.restore name=launch_plugins_class ok=1 before=object:kakiku.pig2mod.xform.MyLaunchPluginHandler
  after=object:cpw.mods.modlauncher.LaunchPluginHandler baseline=…LaunchPluginHandler attempt=1`
- 对手再次劫持时 attempt=2/3 均恢复成功；第 3 次后
  `invariant.restore.limit round=10 name=launch_plugins_class reason=maxAttempts attempts=3 max=3` 停止（防写风暴），
  之后该行继续以 drift 报告（检测不失效）；`service_lookup_size 4→3` 无 restore 声明 → 仅检测。
- 健康：`MC CLIENT VERIFY OK`、0 crash、无自重启；Entity=156,806（无 patchdir，剥离未关闭，符合预期）。
- **结论**：检测→恢复→复探→限次保护闭环成立；但**单次恢复不是永久修复**（对手持续再劫持），
  真正稳定需"上游阻断（patchdir/早注入）"或"持续恢复策略（提高 max/缩短周期）"。
- 证据：`_research/04-证据/logs/2026-12-09-客户端-M-E-c-自动恢复.md`；
  运行者文件 `_research/06-工具与代码/jvmti-对抗验收/M-Ec-invariants-283-restore.tsv`；
  会话 `C:\mcv\client\evidence\20261209-mec-restore\`。

### 18.3 已知限制

1. 基线 = 本行首探值（首探前被篡改则以篡改值为基线）；
2. restore 是**写操作**（`call*` 有业务副作用）→ 只对可信运行者文件、专用环境、低风险字段逐步启用；
3. `value=baseline` 类型须与 probe 结果兼容；对象字段在启动早期可能为 `null`（建议稳定后再纳入恢复）；
4. 单次恢复不保证永久；累计上限后只检测；
5. 集合"同对象内条目被删"无法用对象级写回修复（需 `callinstance put/putAll` + 集合快照，属后续增强）。

### 18.4 本轮产物与基线

- DLL：**190,911 B** / sha256 `43b08c10…e9380`（0.3.0-me，含 M-E-c）。
- dist 重建：`dist/star_sword_mod-2.3.30.JAR` = **2,280,282 B** / jar sha `fd65bf76…`/
  内嵌 DLL `43b08c10…`；`.sha256` 已更新。
- 全量离线回归（新 DLL）：selfcheck **548** / invariant **153**（attach 147）/ verify 77 / watchdog 92 / m0 19 /
  m2 40 / dump 24 / check 11 / jniops 66 全绿。
- 现场已恢复：客户端未运行；mods 恢复（2.8.2 `.bak`、2.8.3 启用、star_sword 2.3.30.JAR）；
  临时 `config/star_sword/agent.properties`、`config/star_sword/premain/` 已清理。

### 18.5 下一轮

1. **持续恢复策略**（可选）：恢复成功后按"漂移频率"自适应提高 max/缩短周期，或在恢复失败时升级为"只读降级告警"；
2. **A1–A3 native 攻击面**（§8.4 双通道）仍是主线；
3. 综合长跑：`patchdir + verify + watchdog + invariants(+restore)` 全开 30 min，观察开销/误报/恢复次数；
4. 用户人工验收项（星辉剑打 Flashfur 断根观感）不变。