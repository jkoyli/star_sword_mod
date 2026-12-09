# E6 部署：`JAVA_TOOL_OPTIONS` env premain（无外部进程、早于 ModLauncher）

> 适用：本机 `1.20.1-Forge 47.x` + HMCL/PCL 等启动器；agent 产物为
> `agent\build\libs\star_sword_agent-*.jar`（MANIFEST 含 `Premain-Class` / `Agent-Class`）。
> 实测依据：`_research/04-证据/logs/2026-12-09-客户端-E6-env-premain.md`（E6 首轮 + 自重启对照 run2）。
> 开关落 config 的背景见 `docs/handover-2026-12-08-jvmti-native.md` §3.1b。

## 0. 一句话结论

把 `JAVA_TOOL_OPTIONS=-javaagent:<jar>=mode=probe` 设在**启动链的环境变量**里，客户端 JVM 会在
`main()`/ModLauncher 之前执行 `premain`；环境变量不会被"重建命令行"的逻辑清洗，所以**自重启后的新 JVM
仍然执行 premain**。agent jar 放在路径含运行者选定"兼容片段"的目录下（例如 `<compat-segment>`）可避免
对手的自重启 watchdog 把 `-javaagent` 判脏。

---

## 1. 原理（为什么这条路可行）

| 事实（E6 实测） | 对部署的含义 |
| --- | --- |
| `JAVA_TOOL_OPTIONS` 里的 `-javaagent` 在 **ModLauncher / 模组类加载之前**执行（agent 日志出现 `loaded via premain`，且 `no target class loaded yet` / `mod classes not loaded yet`） | 这是目前**最早**的入口；无外部 attach 进程 |
| 该值是**环境变量**，不出现在进程 OS 命令行里 | 对手按命令行判脏/清洗的逻辑看不到它 |
| 对手的启动参数清洗按**路径子串判脏**：命令行里的 `-javaagent` 会被判为脏项，但路径含运行者选定兼容片段的项命中**子串豁免**；命中豁免则不判脏、不触发重启 | agent jar 的目录名要包含运行者选定的兼容片段（脚本 `-CompatPathSegment`，**由运行者传入，工具不硬编码对手名**） |
| 即使仍触发对手的自重启：对手重建命令行会丢掉命令行 `-javaagent` 与所有 `-Dstar_sword.*`，但**环境变量被新 JVM 继承** | 重启前后 premain 都生效；`-D` 开关在重启后失效 |
| 自重启后 `-Dstar_sword.*` 丢失（JVM2 实测） | 任何通道/开关必须放 `<gameDir>/config/star_sword/agent.properties`（`AgentConfig`，交接 §3.1b），不能依赖 `-D` |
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
    -WriteLauncherCmd "C:\mcv\client\start-with-starsword.cmd" `
    -ClientLaunchBat "C:\mcv\client\launch-client.bat"
```

脚本做什么：

1. 校验 agent jar（默认取 `agent\build\libs\star_sword_agent-*.jar` 最新一个）的 MANIFEST
   含 `Premain-Class` 与 `Agent-Class`；打印源 sha256；
2. 把 jar 复制到
   `<gameDir>\config\star_sword\premain\<CompatPathSegment>\star_sword_agent.jar`；
3. 复制后再校验：sha256 与源一致 + MANIFEST 仍含 `Premain-Class`（`-Verify:$false` 可跳过）；
4. 打印三种注入方式的命令（**不修改任何环境变量**）：
   - 当前 cmd 会话：`set "JAVA_TOOL_OPTIONS=-javaagent:<绝对路径>=mode=probe"`
   - 当前 PowerShell 会话：`$env:JAVA_TOOL_OPTIONS = "-javaagent:<绝对路径>=mode=probe"`
   - 持久用户环境变量：`setx JAVA_TOOL_OPTIONS "-javaagent:<绝对路径>=mode=probe"`
5. 可选 `-WriteLauncherCmd <path.cmd>`：生成包装 cmd（`set JAVA_TOOL_OPTIONS=...` + `call <ClientLaunchBat>`；
   没给 `-ClientLaunchBat` 时写入明确的 TODO 占位并 `pause`）。

参数表：

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `-GameDir` | `%APPDATA%\.minecraft\versions\1.20.1-Forge` | 实例目录（含 `config\`、`logs\`） |
| `-AgentJar` | `agent\build\libs\star_sword_agent-*.jar` 最新 | 要暂存的 agent jar |
| `-CompatPathSegment` | **必填** | 单个安全路径片段（`A-Za-z0-9._-`，≤64 字符）；文档示例 `<compat-segment>`。脚本不内置对手名 |
| `-ClientLaunchBat` | 空 | 包装 cmd 要 `call` 的启动 bat/脚本 |
| `-WriteLauncherCmd` | 空 | 生成包装 cmd 的路径 |
| `-Verify` | `$true` | 复制后重校验 sha256 + MANIFEST |
| `-DryRun` | 关 | 只打印计划与用法，不创建/复制任何文件 |

幂等：重复执行只会覆盖同一目标 jar 与同一包装 cmd，不删除任何文件。

### 2.2 启动器设置（三选一）

> 不同启动器/版本的 UI 名称会变，**判断成功的唯一标准**是游戏 stderr 出现
> `Picked up JAVA_TOOL_OPTIONS: ...` 且 `logs\starsword-agent.log` 出现 `loaded via premain`。

**A. 包装 cmd（推荐，作用域最小）**

- 用 `-WriteLauncherCmd` 生成 `start-with-starsword.cmd`（内含 `set "...JAVA_TOOL_OPTIONS..."` 与 `call <启动 bat>`）；
- 让桌面快捷方式/计划任务/启动器的"自定义启动命令"指向这个 cmd（而不是直接启动 launcher）；
- 只有这个 cmd 及其子进程（游戏 JVM）继承 env，launcher 自身与其它 java 进程不受影响。

**B. 持久用户环境变量（HMCL / PCL 通用，但作用域全局）**

- 执行脚本打印的 `setx JAVA_TOOL_OPTIONS "-javaagent:...=mode=probe"`；
- **完全重启启动器**（env 在进程启动时读取；launcher 已在运行则不生效）；
- 副作用：该用户下**所有** java 进程（含启动器、其它工具）都会继承 `JAVA_TOOL_OPTIONS`。
- 回退：`reg delete HKCU\Environment /v JAVA_TOOL_OPTIONS /f`，再重启启动器。

**C. 启动器自带的"环境变量"设置（若版本提供）**

- 在启动器/实例的"环境变量 / 自定义环境 / Java 高级设置"里新增
  `JAVA_TOOL_OPTIONS=-javaagent:<绝对路径>=mode=probe`；
- 若当前版本没有该设置项，改用 A 或 B。

### 2.3 与"隐身 mod jar（`.JAR` 大写扩展名）"叠加

`E6` 只负责"agent 入口"；mod 本体仍按原方式部署（例如 `dist\star_sword_mod-*.JAR` 大写扩展名进
`mods\`）。两者互不冲突：premain 先跑，mod 的 Forge 入口稍后加载；本模组默认会自动再走 helper/native
（如需只测 premain 入口，用 config 关掉方法层自附加，见 §5）。

---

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

---

## 4. 回退

| 目标 | 操作 |
| --- | --- |
| 完全撤销入口 | 删除/清空 `JAVA_TOOL_OPTIONS`（`setx` 方式用 `reg delete HKCU\Environment /v JAVA_TOOL_OPTIONS /f`；包装 cmd 方式直接不用那个 cmd），并删除 `<gameDir>\config\star_sword\premain\` 下的暂存 jar；重启启动器 |
| 保留入口、只关方法层 | 修改 `<gameDir>\config\star_sword\agent.properties`（`star_sword.agent.channel=java`、`star_sword.poc.hooks=0` 等，见交接 §3.1b）；**不要用 `-Dstar_sword.*`**，自重启会丢 |
| 退出后确认 | 重新启动游戏，stderr 不再出现 `Picked up JAVA_TOOL_OPTIONS`；agent 日志不再新增 `loaded via premain` 会话 |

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
5. **premain 的 agent options 只有 `=mode=probe` 这一项**：`probe` 只读诊断、不改方法层；
   要做早期改写需在 `-javaagent:...=mode=bridge,...` 上另做实验（本次交付不改变该语义）。
6. **启动器/JDK 差异**：必须使用完整 JDK（自带 `-javaagent` 支持；launcher 自带裁剪 JRE 可能不支持），
   且 `JAVA_TOOL_OPTIONS` 需由**启动器进程环境**携带；HMCL 3.16.3 + JDK 17.0.11 为实测组合。
7. **安全/合规**：这是本机实验环境的部署文档；仅在自有、授权环境使用。
8. 脚本不做环境变量持久化（不写注册表/系统属性），也不会启动游戏；`-DryRun` 可用于先审阅计划。

---

## 6. 参考

- E6 实测证据：`_research/04-证据/logs/2026-12-09-客户端-E6-env-premain.md`
  （首轮入口验证 §1/§2；自重启对照 run2 §6；对首轮结论的修正 §7）。
- 开关落 config：`docs/handover-2026-12-08-jvmti-native.md` §3.1b（`AgentConfig`，优先级
  系统属性 > `<gameDir>/config/star_sword/agent.properties` > 默认值）。
- 脚本：`tools/starsword-premain-setup.ps1`；自检：`tools/agent-channel-selftest.ps1` 的
  `agent jar MANIFEST has Premain-Class/Agent-Class` 只读检查。
