# E6 部署：`JAVA_TOOL_OPTIONS` env premain（无外部进程、早于 ModLauncher）

> 适用版本：2.3.30 基线（部署路线仍适用） · 最后核对：2026-12-14（2.6.3 核对）

> 适用：本机 `1.20.1-Forge 47.x` + HMCL/PCL 等启动器；agent 产物为
> `agent\build\libs\star_sword_agent-*.jar`（MANIFEST 含 `Premain-Class` / `Agent-Class`）。
> 实测依据：`_research/04-证据/logs/2026-12-09-客户端-E6-env-premain.md`（E6 首轮 + 自重启对照 run2）。
> 开关落 config 的背景见归档交接 [`archive/handover-jvmti-native-2026-12-11.md`](archive/handover-jvmti-native-2026-12-11.md) §3.8。
> 文中“交接 §…”均指该归档交接；2.6.3 当前状态见 [`handover-2.6.3.md`](handover-2.6.3.md)。
>
> **本轮（Phase 2 工程化）更新**：agent jar 的 premain 已支持**加载期补丁**
> （`-javaagent:<jar>=mode=patch,patchdir=<dir>`，在 ModLauncher/任何模组类加载之前替换类字节）；部署脚本
> `tools/starsword-premain-setup.ps1` 新增 `-AgentOptions` / `-PatchDir`（含 patchdir 契约校验）。
> 加载期补丁的部署/验证/判据见 §2.4，对手在场时运行者必传参数见 §2.5。

## 0. 一句话结论

把 `JAVA_TOOL_OPTIONS=-javaagent:<jar>=mode=probe` 设在**启动链的环境变量**里，客户端 JVM 会在
`main()`/ModLauncher 之前执行 `premain`；环境变量不会被"重建命令行"的逻辑清洗，所以**自重启后的新 JVM
仍然执行 premain**。agent jar 放在路径含运行者选定"兼容片段"的目录下（例如 `<compat-segment>`）可避免
对手的自重启 watchdog 把 `-javaagent` 判脏。把 agent options 换成 `mode=patch,patchdir=<dir>` 后，同一条
env 入口还能在**类第一次加载时**完成补丁替换（无需外部 attach、不新增 `ITransformationService`）。

---

## 1. 原理（为什么这条路可行）

| 事实（E6 实测） | 对部署的含义 |
| --- | --- |
| `JAVA_TOOL_OPTIONS` 里的 `-javaagent` 在 **ModLauncher / 模组类加载之前**执行（agent 日志出现 `loaded via premain`，且 `no target class loaded yet` / `mod classes not loaded yet`） | 这是目前**最早**的入口；无外部 attach 进程 |
| premain 在第一个目标类被定义**之前**已就位（同上日志） | 加 `patchdir=` 后可在**类第一次加载时**替换字节（`patch.apply`），不需要等 attach/事件注入 |
| 该值是**环境变量**，不出现在进程 OS 命令行里 | 对手按命令行判脏/清洗的逻辑看不到它 |
| 在当前对手按路径子串判脏的前提下：命令行里的 `-javaagent` 会被判为脏项，但路径含运行者选定兼容片段的项命中**子串豁免**；命中豁免则不判脏、不触发重启 | agent jar 的目录名要包含运行者选定的兼容片段（脚本 `-CompatPathSegment`，**由运行者传入，工具不硬编码对手名**） |
| 即使仍触发对手的自重启：对手重建命令行会丢掉命令行 `-javaagent` 与所有 `-Dstar_sword.*`，但**环境变量被新 JVM 继承** | 重启前后 premain 都生效；`-D` 开关在重启后失效 |
| 自重启后 `-Dstar_sword.*` 丢失（JVM2 实测） | 任何通道/开关必须放 `<gameDir>/config/star_sword/agent.properties`（`AgentConfig`，交接 §3.8），不能依赖 `-D` |
| 首轮 E6 "无重启"是在运行者传入"抑制重启"JVM 参数（中性占位 `<runner-jvm-arg>`）的前提下观测的 | 判断"是否判脏重启"要看 game JVM pid 时间线，不能只看 classDump/`ModLauncher running` 次数 |

> 结论：**env premain 是当前唯一"既无外部进程、又早于 ModLauncher、且自重启后仍生效"的入口。**
> 本次只把它工程化为"部署 + 验证"；方法层是否开启（probe/bridge）仍由 agent options 决定。

---

## 2. 部署

### 2.1 用脚本落地（推荐）

```powershell
cd <repo>
# 只准备文件并打印用法（不启动游戏；-DryRun 只看计划不落盘）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\starsword-premain-setup.ps1 `
    -CompatPathSegment <compat-segment> -DryRun

# 真正复制（默认 gameDir = %APPDATA%\.minecraft\versions\1.20.1-Forge）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\starsword-premain-setup.ps1 `
    -CompatPathSegment <compat-segment> `
    -WriteLauncherCmd "<client-dir>\start-with-starsword.cmd" `
    -ClientLaunchBat "<client-dir>\launch-client.bat"
```

脚本做什么：

1. 校验 agent jar（默认取 `agent\build\libs\star_sword_agent-*.jar` 最新一个）的 MANIFEST
   含 `Premain-Class` 与 `Agent-Class`；打印源 sha256；
2. 把 jar 复制到
   `<gameDir>\config\star_sword\premain\<CompatPathSegment>\star_sword_agent.jar`；
3. 复制后再校验：sha256 与源一致 + MANIFEST 仍含 `Premain-Class`（`-Verify:$false` 可跳过）；
4. 打印三种注入方式的命令（**不修改任何环境变量**）；值里的 agent options 默认 `mode=probe`，
   可用 `-AgentOptions`/`-PatchDir` 换成如 `mode=patch,patchdir=<dir>`：
   - 当前 cmd 会话：`set "JAVA_TOOL_OPTIONS=-javaagent:<绝对路径>=<agent-options>"`
   - 当前 PowerShell 会话：`$env:JAVA_TOOL_OPTIONS = "-javaagent:<绝对路径>=<agent-options>"`
   - 持久用户环境变量：`setx JAVA_TOOL_OPTIONS "-javaagent:<绝对路径>=<agent-options>"`
5. 可选 `-WriteLauncherCmd <path.cmd>`：生成包装 cmd（`set JAVA_TOOL_OPTIONS=...` + `call <ClientLaunchBat>`；
   没给 `-ClientLaunchBat` 时写入明确的 TODO 占位并 `pause`）；`set` 行自动带完整 agent options。
6. 新增 `-AgentOptions` / `-PatchDir`（详见 §2.4）：
   - `-AgentOptions "<opts>"` 原样拼在 `-javaagent:<staged jar>=` 后；拒绝含空白/双引号的值（env 值必须单 token）；
     若其中含 `patchdir=`，会先校验该目录再落盘；
   - `-PatchDir <dir>` 是 `mode=patch,patchdir=<dir>` 的便捷写法，并校验 patchdir 契约（目录存在、`manifest.tsv`
     可读、每行 4 列、`classes/<internalName>.class` 逐行存在且其 SHA-256 与 manifest 第 3 列一致）；
     **校验失败直接报错、不写任何文件**；
   - 二者互斥；都不传时与旧版行为一致（`mode=probe`）。

参数表：

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `-GameDir` | `%APPDATA%\.minecraft\versions\1.20.1-Forge` | 实例目录（含 `config\`、`logs\`） |
| `-AgentJar` | `agent\build\libs\star_sword_agent-*.jar` 最新 | 要暂存的 agent jar |
| `-CompatPathSegment` | **必填** | 单个安全路径片段（`A-Za-z0-9._-`，≤64 字符）；文档示例 `<compat-segment>`。脚本不内置对手名 |
| `-AgentOptions` | `mode=probe` | 拼在 `-javaagent:<staged jar>=` 后的 agent options（禁空白/双引号）；含 `patchdir=` 时校验该目录 |
| `-PatchDir` | 空 | `-AgentOptions "mode=patch,patchdir=<dir>"` 的便捷写法 + patchdir 契约校验（见 §2.4） |
| `-ClientLaunchBat` | 空 | 包装 cmd 要 `call` 的启动 bat/脚本 |
| `-WriteLauncherCmd` | 空 | 生成包装 cmd 的路径 |
| `-Verify` | `$true` | 复制后重校验 sha256 + MANIFEST |
| `-DryRun` | 关 | 只打印计划、完整 env 行、校验结果与验证清单；不创建/复制任何文件 |

幂等：重复执行只会覆盖同一目标 jar 与同一包装 cmd，不删除任何文件。

### 2.2 启动器设置（三选一）

> 不同启动器/版本的 UI 名称会变，**判断成功的唯一标准**是游戏 stderr 出现
> `Picked up JAVA_TOOL_OPTIONS: ...` 且 `logs\starsword-agent.log` 出现 `loaded via premain`。

**A. 包装 cmd（推荐，作用域最小）**

- 用 `-WriteLauncherCmd` 生成 `start-with-starsword.cmd`（内含 `set "...JAVA_TOOL_OPTIONS..."` 与 `call <启动 bat>`）；
- 让桌面快捷方式/计划任务/启动器的"自定义启动命令"指向这个 cmd（而不是直接启动 launcher）；
- 只有这个 cmd 及其子进程（游戏 JVM）继承 env，launcher 自身与其它 java 进程不受影响。

**B. 持久用户环境变量（HMCL / PCL 通用，但作用域全局）**

- 执行脚本打印的 `setx JAVA_TOOL_OPTIONS "-javaagent:...=<agent-options>"`（默认 `mode=probe`；加载期补丁用
  `mode=patch,patchdir=<dir>`）；
- **完全重启启动器**（env 在进程启动时读取；launcher 已在运行则不生效）；
- 副作用：该用户下**所有** java 进程（含启动器、其它工具）都会继承 `JAVA_TOOL_OPTIONS`。
- 回退：`reg delete HKCU\Environment /v JAVA_TOOL_OPTIONS /f`，再重启启动器。

**C. 启动器自带的"环境变量"设置（若版本提供）**

- 在启动器/实例的"环境变量 / 自定义环境 / Java 高级设置"里新增
  `JAVA_TOOL_OPTIONS=-javaagent:<绝对路径>=<agent-options>`（默认 `mode=probe`）；
- 若当前版本没有该设置项，改用 A 或 B。

### 2.3 与"隐身 mod jar（`.JAR` 大写扩展名）"叠加

`E6` 只负责"agent 入口"；mod 本体仍按原方式部署（例如 `dist\star_sword_mod-*.JAR` 大写扩展名进
`mods\`）。两者互不冲突：premain 先跑，mod 的 Forge 入口稍后加载；本模组默认会自动再走 helper/native
（如需只测 premain 入口，用 config 关掉方法层自附加，见 §5）。

### 2.4 加载期补丁（非主线）：`mode=patch` + `patchdir=<dir>`

前置：agent jar 的 premain 支持 `patchdir=`（加载期补丁变换器）。部署链与 §2.1 相同，只把 agent options
从 `mode=probe` 换成 `mode=patch,patchdir=<dir>`。**`mode=patch` 仅适用于非对手自有类；对手自有类走 §2.6 的 native CFH。**

**patchdir 契约**（与 native 相同，见交接 §3.2）：

```text
<patchdir>/
  manifest.tsv     # UTF-8、无表头、4 列 TAB：internalName  origClassSha256Hex  patchedClassSha256Hex  methodCount
  classes/<internalName>.class   # 补丁后的完整类字节（internalName 用点号）
```

匹配判据 = 内部类名命中 **且** 运行时传入字节的 SHA-256 == `origClassSha256Hex`；不符则 `patch.reject` 原样放行
（不改类、不崩溃）。`origClassSha256Hex` 必须来自**同一客户端、同一加载路径**的运行期 load 字节 dump
（不要用 retransform 后的字节）。

> 部署脚本 `-PatchDir` 的校验（失败即报错、不落盘）：目录存在；`manifest.tsv` 每行 4 列（内部名 + 两个
> 64-hex SHA + 整数 methodCount）；`classes/<internalName>.class` 存在且其 SHA-256 与 `patchedClassSha256Hex`
> 一致（与 agent 侧加载时按 manifest 复核的判据一致，可提前发现陈旧/半成品 patchdir）。

**staging + 校验（推荐 `-PatchDir` 便捷参数）**：

```powershell
cd <repo>
# 1) 先 dry-run：打印将要设置的 env 行、patchdir 校验结果、启动后的验证清单（不落盘）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\starsword-premain-setup.ps1 `
    -CompatPathSegment <compat-segment> -PatchDir "D:\patches\<patch-set-name>" -DryRun

# 2) 校验通过后再暂存 jar + 生成包装 cmd（包装 cmd 的 set 行自动带完整 agent options）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\starsword-premain-setup.ps1 `
    -CompatPathSegment <compat-segment> -PatchDir "D:\patches\<patch-set-name>" `
    -WriteLauncherCmd "<client-dir>\start-with-starsword.cmd" `
    -ClientLaunchBat "<client-dir>\launch-client.bat"
```

也可以用 `-AgentOptions` 直接传（脚本会额外校验其中的 `patchdir=`）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\starsword-premain-setup.ps1 `
    -CompatPathSegment <compat-segment> `
    -AgentOptions "mode=patch,patchdir=D:\patches\<patch-set-name>" -DryRun
```

**设置 env（三选一，同 §2.2）**：最终值是

```text
JAVA_TOOL_OPTIONS=-javaagent:<gameDir>\config\star_sword\premain\<compat-segment>\star_sword_agent.jar=mode=patch,patchdir=<patchdir>
```

**验证**（启动后依次看）：

1. 游戏 stderr：`Picked up JAVA_TOOL_OPTIONS: -javaagent:<staged jar>=mode=patch,patchdir=<patchdir>`
2. agent 日志 `<gameDir>\logs\starsword-agent.log` 的**新会话块**：
   ```text
   [ss-agent] loaded via premain | mode=PATCH | patchEntries=<N>
   [ss-agent] patch.manifest.done entries=<N> dir=<patchdir>
   [ss-agent] patch.apply name=<internalName> seq=<n> origSha12=<...> bytes=<...>
   ```
   > 日志里的 `mode` 值是大写（`PATCH`/`PROBE`/`BRIDGE`）；agent option 仍写 `mode=patch`（大小写不敏感）。
3. **时序**：`patch.apply` 出现在会话块的前部，早于
   `runtime class enumeration bridge installed`（即早于 ModLauncher/模组类加载）；等价地，patch 日志的时间戳
   早于首个模组类加载日志。
4. **`patch.reject` 计数为 0**（出现 >0 = patchdir 的 orig sha 与当前客户端字节不匹配，重新按 load 字节生成 patchdir）。
5. 日志里没有 `patch.disabled reason=noPatchDir|badManifest` / `patch.error`（出现即 patchdir 未被接受或变换异常）。

**判据（"等价恢复"）**：

- 客户端运行期 classDump 的 `Entity` 类 ≈ **184,202 B**（被剥离态约 156,752 B；dump 目录在 `%TEMP%\classDump*`，
  见 §3-6）→ 说明"混入/Mixin 编辑被剥离"的路径已被加载期补丁挡下；
- 能进世界，存活数分钟、**0 crash / 0 hs_err**；
- **hybrid 产品路径仍工作**：`/starsword agent status` 显示 `NATIVE + Java 钩子`（或按 §3-4 检查方法层状态）；
- `patch.apply` 覆盖的类/方法与 patchdir manifest 行一致，`patch.reject`=0。

> 加载期补丁只负责"类字节替换"；native/混合通道是否继续叠加由 `config/star_sword/agent.properties` 决定（§5-3），
> 两者互不替代。

### 2.5 运行者必传参数（对手在场时）

1. **抑制对手的"判脏自重启"开关**：本对手版本下，实机轮必须由运行者在**首轮 JVM 命令行**显式传入抑制开关，
   形如 `-D<adversary>.<restart-suppress-key>=true`。具体键名/取值是**运行者本地声明**（见
   `_research/04-证据/` 与 `_research/06-工具与代码/jvmti-对抗验收/` 的 runbook/证据；**本文档与工具不内置该键名**）。
   通过实机 harness 时用 `-ExtraJvmArgs` 传入，例：
   ```powershell
   powershell -NoProfile -ExecutionPolicy Bypass -File tools\mc-client-verify.ps1 `
       -Scenario adversary -AdversaryJarRegex '<runner-regex>' `
       -ExtraJvmArgs " -D<adversary>.<restart-suppress-key>=true"
   ```
   > harness 不再内置任何对手专属开关。**未命中 compat 豁免且未传抑制键时，+10~12 s 判脏重启**，且本对手版本重启后已知会卡死
   > （交接 §5.1；旧 §14.2-4 见归档全文）；这也是"接受一次重启"分发路线不可行的原因。
2. **compat 路径片段**：`-CompatPathSegment <compat-segment>` 由运行者按现场选择；agent jar 的暂存路径必须
   包含该片段（见 §5-2）。
3. **开关一律走 config**：任何 `-Dstar_sword.*` 在自重启后都会丢，改用
   `<gameDir>\config\star_sword\agent.properties`（交接 §3.8）。

---

### 2.6 native 早附加（Phase 2 推荐路线：`nativeattach=auto`）

> **为什么不是纯 Java patchdir**：实测表明 java-agent 变换链里替换"对手自有类"的字节**能打上但不阻断**
> 其结构替换/mixin 剥离（Entity 仍被剥离）。可行路线是 **premain 只当最早触发点，实际补丁执行交给 native
> JVMTI CFH**：premain 里异步拉起现有 `Attacher` helper 加载 DLL + `patchdir`。纯 Java `mode=patch` 保留为
> "非对手自有类的加载期修正"能力。

**config**（`<gameDir>/config/star_sword/agent.properties`；`native.lib` 可省略，会自动从
`mods/star_sword_mod-*.JAR` 内嵌资源提取 DLL）：

```properties
star_sword.native.options=log=<gameDir>/logs/star_sword_jvmti.log,patchdir=<patchdir 绝对路径>
```

**env**（agent options：`mode=native` 不装 Java 守卫，只做 native 早附加）：

```
JAVA_TOOL_OPTIONS=-javaagent:<gameDir>\config\star_sword\premain\<compat-segment>\star_sword_agent.jar=mode=native,nativeattach=auto
```

**staging**：`tools\starsword-premain-setup.ps1 -CompatPathSegment <compat-segment> -AgentOptions "mode=native,nativeattach=auto"`

**日志与判据**：
- agent 日志：`premain.native.locate source=modsJar|configLib|configDir|explicit` →
  `premain.native.extract sha12=...`（内嵌提取时）→ `premain.native.helperEnv javaToolOptions=cleared removed=1` →
  `premain.native.start pid=<目标 JVM pid>` → `premain.native.spawned exit=0 tookMs=... attempt=1`。
  **只应有 1 条 `premain.native.start`**（多条 = 递归/错误）；`premain.native.failed` 时看 `helperLog`。
- helper 日志 `<gameDir>/logs/premain-attacher.log`：首行应为 `load OK channel=native mode=path`，
  **不含** `Picked up JAVA_TOOL_OPTIONS`（helper 环境已清理）。
- native 日志：`agent.start`（约启动 +1~4 s）、`patch.manifest.done entries=N`、`patch.apply mode=load ...`；
  `patch.reject` 只应出现在"同一版本重复定义/redefine 重放"场景。
- classDump 判据：`Entity≈184,202 B`（被剥离时 ≈156,752~156,973）；进世界、0 crash、无自重启。
- 已知限制：helper attach 有 ~0.5–2.2 s 竞态窗口（对手类加载通常在 +4 s 之后，余量足够）；
  内嵌提取仅 Windows x64；`gameDir` 必须等于 JVM 工作目录（否则用显式 DLL 路径）；
  若模组自身也 attach native，注意重复加载（部署侧用 `star_sword.agent.channel` 收敛）。

> 实测证据：`_research/04-证据/logs/2026-12-09-客户端-Phase2-premain早注入.md`（§4 干净验证：Entity=184,202）。
## 3. 验证

1. **启动游戏**（用 §2 的任一方式），然后检查游戏 stderr（HMCL 日志/启动器控制台）：
   ```text
   Picked up JAVA_TOOL_OPTIONS: -javaagent:...\config\star_sword\premain\<segment>\star_sword_agent.jar=mode=probe
   ```
2. **agent 日志**：`<gameDir>\logs\starsword-agent.log` 本次会话块应包含：
   ```text
   [ss-agent] loaded via premain | mode=PROBE | targets=[...] | ...
   [ss-agent] no target class loaded yet; the transformer will act when it is defined
   [ss-agent] ready (retransformed=0)
   ```
   `loaded via premain` = 入口生效；`no target class loaded yet` / `mod classes not loaded yet`
   证明它发生在 ModLauncher/模组类加载之前。
3. **无自重启**（若关心）：
   - 可靠信号是 **game java pid 时间线**（`Get-CimInstance Win32_Process` 采样或启动器日志）；
   - 注意：对手重建命令行的自重启**不会新建 classDump 目录**，`ModLauncher running` 次数也可能被日志轮转掩盖，
     不要只用这两个信号判重启。
4. **游戏内**：`/starsword agent status` 查看方法层通道/防御状态（native/java/NONE 与 hooks 状态）。
5. 自重启场景验证（可选）：令命令行出现**非兼容路径**的 `-javaagent` 触发一次自重启，
   观察 JVM2 的 agent 日志仍有新的 `loaded via premain` 会话（E6 run2 实测：
   对手自重启丢失命令行 `-javaagent` 与 `-Dstar_sword.*`，但 env 被子进程继承，premain 再次执行）。
6. **加载期补丁（`mode=patch`）专项**：见 §2.4 的验证 1~5 与判据；补充采集 classDump 做等价对照：
   ```powershell
   # 最新一次客户端运行产生的 classDump 目录，然后看 Entity 类大小
   $dump = Get-ChildItem $env:TEMP -Directory -Filter 'classDump*' |
       Sort-Object LastWriteTime -Descending | Select-Object -First 1
   Get-ChildItem $dump.FullName -Filter 'Entity*.class' -Recurse | Select-Object FullName,Length
   ```
   判据：`Entity` ≈ **184,202 B** = 混入/结构未被剥离（等价恢复）；被剥离态约 **156,752 B**。
   注意：classDump 只在某些启动阶段产生，**不能用它判断是否自重启**（§3-3）。

---

## 4. 回退

| 目标 | 操作 |
| --- | --- |
| 完全撤销入口 | 删除/清空 `JAVA_TOOL_OPTIONS`（`setx` 方式用 `reg delete HKCU\Environment /v JAVA_TOOL_OPTIONS /f`；包装 cmd 方式直接不用那个 cmd），并删除 `<gameDir>\config\star_sword\premain\` 下的暂存 jar；重启启动器 |
| 保留入口、只关方法层 | 修改 `<gameDir>\config\star_sword\agent.properties`（`star_sword.agent.channel=java`、`star_sword.poc.hooks=0` 等，见交接 §3.8）；**不要用 `-Dstar_sword.*`**，自重启会丢 |
| 只关加载期补丁 | 把 env 值里的 `mode=patch,patchdir=<dir>` 换回 `mode=probe`（重跑脚本不带 `-PatchDir`，或改包装 cmd 的 `set` 行）；暂存 jar 无需删除 |
| 彻底移除 patchdir | 移走/删除 `<patchdir>` 目录后重启（agent 会记 `patch.disabled`，不再打补丁）；或按上一行改回 `mode=probe` |
| 退出后确认 | 重新启动游戏，stderr 不再出现 `Picked up JAVA_TOOL_OPTIONS`；agent 日志不再新增 `loaded via premain` 会话；patch 模式下不再出现新的 `patch.apply` |

脚本自身不删除文件（幂等覆盖），所以回退永远由运行者显式执行。

---

## 5. 限制与风险

1. **`JAVA_TOOL_OPTIONS` 对整条 java 进程链生效**：包装 cmd 之外，还会影响该用户下所有 java 进程
   （启动器、其它工具）。只想影响客户端时优先用 §2.2-A 包装 cmd，或临时 `set` 后从同一 cmd 启动。
2. **兼容路径片段是"双保险"的一半**：env 不出现在命令行，已经降低被命令行判脏的概率；路径片段是命中
   对手的启动参数清洗按路径子串判脏的另一半。片段值由运行者按现场选择（文档示例 `<compat-segment>`），**工具不内置任何对手名**。
   片段只能是单个安全路径名（不含分隔符）；避免空格/中文，减少 cmd 解析与编码风险。
3. **自重启会丢 `-Dstar_sword.*`**：任何开关必须落 `config/star_sword/agent.properties`（`AgentConfig`），
   否则重启后回到默认值（E6 run2 实测：`-Dstar_sword.poc.agent=0`、`-Dstar_sword.log=true` 均丢失）。
4. **与产品自附加叠加**：默认配置下 mod 侧会自己再走 helper/native（更多日志/进程）。
   只验证 premain 入口时，用 config 关掉方法层（或接受两份记录，按进程/时间段区分会话块）。
5. **premain 的 agent options 语义**：默认 `mode=probe`（只读诊断、不改方法层）；`mode=patch,patchdir=<dir>`
   用加载期补丁替换类字节；其它值/组合以 agent 实现为准。`mode=patch` 但缺 `patchdir=` 时 agent 记
   `patch.disabled reason=noPatchDir` 且不打补丁（脚本会给 `[warn]`）。
6. **启动器/JDK 差异**：必须使用完整 JDK（自带 `-javaagent` 支持；launcher 自带裁剪 JRE 可能不支持），
   且 `JAVA_TOOL_OPTIONS` 需由**启动器进程环境**携带；HMCL 3.16.3 + JDK 17.0.11 为实测组合。
7. **安全/合规**：这是本机实验环境的部署文档；仅在自有、授权环境使用。
8. 脚本不做环境变量持久化（不写注册表/系统属性），也不会启动游戏；`-DryRun` 可用于先审阅计划。
9. **patchdir 路径不能含空白/逗号**：`JAVA_TOOL_OPTIONS` 以空白分词、agent options 以逗号分词；路径含空白/逗号
   会在启动后才暴露为参数被截断。脚本在 `-AgentOptions`/`-PatchDir` 校验阶段直接报错。
10. **patchdir 必须与客户端运行期字节匹配**：`manifest.tsv` 的 `origClassSha256Hex` 必须是"同一客户端、同一
    加载路径"的运行期 load 字节 SHA；用错（例如用了 retransform 后字节）会 `patch.reject`（不改、不崩），
    需要用 load 字节重新生成 patchdir（交接 §3.2）。
11. **加载期补丁的覆盖范围**：只覆盖 manifest 列出的类；决策发生在类**第一次加载**时，之后若被其它机制再次
    改写，需要 watchdog/完整性检测等其它机制（不属本部署链）。
12. **重启后行为**：env 被子进程继承 → premain + patchdir 在重启后的新 JVM 仍生效；`-Dstar_sword.*` 仍会丢
    （config 是唯一可靠开关）。若 patchdir 放在重启后不可见/被清理的路径（如临时目录），会退化为
    `patch.disabled`。

---

## 6. 参考

- E6 实测证据：`_research/04-证据/logs/2026-12-09-客户端-E6-env-premain.md`
  （首轮入口验证 §1/§2；自重启对照 run2 §6；对首轮结论的修正 §7）。
- 开关落 config：`docs/archive/handover-jvmti-native-2026-12-11.md` §3.8（`AgentConfig`，优先级
  系统属性 > `<gameDir>/config/star_sword/agent.properties` > 默认值）。
- 加载期补丁契约（patchdir 目录/匹配判据/dump 生成）：`docs/archive/handover-jvmti-native-2026-12-11.md` §3.2；
  Phase 2 现状见归档交接 §5.1 / 本文 §2.6（旧 §14.2-4 / §14.4 见归档全文）。
- 运行者本地声明（对手专属重启抑制开关、patchdir spec、实机 runbook）：`_research/06-工具与代码/jvmti-对抗验收/`
  与 `_research/04-证据/logs/` 下的对应证据/runbook（本文档与工具不复制对手名/键名）。
- 脚本：`tools/starsword-premain-setup.ps1`（`-AgentOptions`/`-PatchDir`/`-DryRun`）；自检：
  `tools/agent-channel-selftest.ps1` 的 `[1e]` premain setup 静态检查（脚本存在、参数声明、
  `set`/`$env:`/`setx` 三形式、patchdir 校验函数）与 `[2]` 的
  `agent jar MANIFEST has Premain-Class/Agent-Class` 只读检查。
