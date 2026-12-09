# tools/jvmti-attach — 进程外 JVMTI / agent attach 器（M0）

纯 JDK 的**进程外 attach 工具**：发现目标 JVM → （可选）等目标进程重启/启动就绪的握手标记 →
用 JVM 的 native agent 机制加载平台库；native 不可用时按 `--fallback` 降级到 java agent →
（可选）`--watch` 有限窗口崩溃回退 / `--supervise` 常驻监护 + 换 PID 自动重附。
**不依赖 mod、不依赖具体游戏、不新增第三方依赖。**

> **P1 新增（2026-12-09）**：`--supervise`（注入成功后常驻监护，目标换 PID 自动重附，耗尽 exit 8）、
> `--marker-optional` / `--marker-wait <秒>`（等标记超时后仍注入，同一脚本可同时跑 client/server）。
> 两者不传时行为与旧版**逐行一致**。

> 工具是**通用方法**：不内置任何目标进程/目标模组的类名、方法名、属性名或字节指纹。
> 目标与"就绪标记"全部由运行者通过命令行（或外部脚本/配置）显式声明。
> 设计依据见 `_research/01-调研/03-注入技术/JVMTI与native路线.md`（R1 路线、工程约束、验证计划）。

## 1. 为什么必须是"外部进程"

- **反制型模组/对手进程拦的是目标 JVM 内部、属于其他模组的类**：它们可能反制其它模组发起的
  `VirtualMachine.*`、`System.load`、反射/字节码改写；外部进程不是 mod 类，也不经过它的拦截链。
- **它们可能只检查启动参数**（`-agentpath/-agentlib/-javaagent`）并据此重拼命令行自我重启；
  运行期的 native agent 加载**不会**进入 `RuntimeMXBean.getInputArguments()`。
- **JDK 9+ 禁止 self-attach**（除非 `-Djdk.attach.allowAttachSelf=true`），而 mod 改不了启动参数；
  外部进程 attach 没有这个限制（与 `agent/` 里的 `Attacher`、ByteBuddy 的
  `ByteBuddyAgent.install()` 是同一套思路）。

所以 M0 的入口就是一个能独立启动的 JDK 小工具：`starsword.attach.StarSwordAttach`。

## 2. 目录结构

```
tools/jvmti-attach/
├─ src/starsword/attach/
│  ├─ StarSwordAttach.java   主流程：延迟/发现（可选 --wait-target 常驻等待） → 等待标记&跟随 PID（--marker-optional 可超时后继续）→ 加载（native 优先，java 回退）→（可选）--watch 崩溃监护 / --supervise 常驻监护+换 PID 重附 → 退出码
│  ├─ AttachApi.java         com.sun.tools.attach.VirtualMachine 的反射封装（缺 jdk.attach 时可诊断）
│  ├─ AttachOptions.java     命令行解析 + 用法/退出码文本
│  ├─ AttachLog.java         独立日志（控制台 + UTF-8 文件，不写游戏日志）
│  └─ Diag.java              异常剥包装/一行式诊断
├─ AttachSelfTestTarget.java 自测用 dummy 目标 JVM（中性属性 READY=1；延迟设值/到点退出/可被 kill）
├─ SelfTest.java             纯 JDK 自测（main + 断言，无 JUnit），成功输出 ATTACH SELFTEST OK
├─ build.ps1                 编译 + 自测脚本（不碰根目录 gradlew）
├─ build.cmd                 Windows 通用入口（内部 -ExecutionPolicy Bypass 调 build.ps1）
├─ README.md                 本文件
└─ build/                    构建产物（classes、自测日志；已被根 .gitignore 的 **/build/ 忽略）
```

## 3. 快速开始

```powershell
# 推荐入口（cmd / PowerShell 都可）：内部用 -ExecutionPolicy Bypass 再调 build.ps1
tools\jvmti-attach\build.cmd -CompileOnly     # 只编译
tools\jvmti-attach\build.cmd                  # 编译 + 跑自测（输出 ATTACH SELFTEST OK 且 exit 0）

# 等价的 PowerShell 写法（如果直接 `powershell -File build.ps1` 被宿主的"未签名脚本"策略拒绝，
# 就加 -ExecutionPolicy Bypass；某些工作目录会强制该策略，与脚本内容无关）
powershell -NoProfile -ExecutionPolicy Bypass -File tools/jvmti-attach/build.ps1
```

> **执行策略提示**：本机工作目录可能启用"禁止执行未签名 .ps1"的宿主策略——同一份脚本复制到
> `%TEMP%` 可以运行、在本仓库目录下 `powershell -File` 会被拒绝。这是宿主安全策略，不是脚本问题；
> 用上面的 `build.cmd` 或显式 `-ExecutionPolicy Bypass` 即可。只编译时也可以直接调 `javac`（见下）。

手工编译/运行（等价，JDK 17）：

```powershell
$jdk = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
& "$jdk\bin\javac" -encoding UTF-8 -d tools/jvmti-attach/build/classes `
    tools/jvmti-attach/src/starsword/attach/*.java `
    tools/jvmti-attach/SelfTest.java tools/jvmti-attach/AttachSelfTestTarget.java

# 自测（在仓库根目录执行；它按 workspace 相对路径找 agent/build/libs 与 native 构建产物）
& "$jdk\bin\java" '-Dfile.encoding=UTF-8' -cp tools/jvmti-attach/build/classes SelfTest

# 帮助 / 列候选 JVM
& "$jdk\bin\java" -cp tools/jvmti-attach/build/classes starsword.attach.StarSwordAttach --help
& "$jdk\bin\java" -cp tools/jvmti-attach/build/classes starsword.attach.StarSwordAttach --list
```

> `-Dfile.encoding=UTF-8` 只影响控制台中文可读性；日志文件固定 UTF-8。

### 3.1 通用用法（占位符按目标环境替换）

假设目标进程的 displayName 里有 `<process-match>` 片段，并且它在"重启/启动完成"时会
自己设置一个就绪属性 `SOME_READY_PROP=1`（**由目标环境决定，工具不内置**）：

```powershell
$jdk = 'C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'

# 1) 等就绪标记再注入（--marker 不传则立即注入；见下）
& "$jdk\bin\java" -cp tools/jvmti-attach/build/classes starsword.attach.StarSwordAttach `
    --match "<process-match>" `
    --marker SOME_READY_PROP=1 `
    --timeout 600 --interval 1000 --max-restarts 3 `
    --lib C:\path\to\starsword_jvmti.dll `
    --lib-options "log=starsword_jvmti.log,loglevel=info" `
    --log .\starsword-attach.log

# 2) 没有就绪标记：立即 attach（不等待），target 由 --pid/--match 指定
& "$jdk\bin\java" -cp tools/jvmti-attach/build/classes starsword.attach.StarSwordAttach `
    --match "<process-match>" --lib C:\path\to\starsword_jvmti.dll --log .\starsword-attach.log

# 3) 只探针：看目标系统属性（不加载任何 agent），用于"目标到底设置了什么属性"
& "$jdk\bin\java" -cp tools/jvmti-attach/build/classes starsword.attach.StarSwordAttach `
    --match "<process-match>" --probe --props-prefix MYAPP. --log .\starsword-attach.log

# 4) native 不可用时的降级通道（回到现有 java agent）
& "$jdk\bin\java" -cp tools/jvmti-attach/build/classes starsword.attach.StarSwordAttach `
    --match "<process-match>" --fallback `
    --java-agent-jar C:\path\to\star_sword_agent-1.0.0.jar `
    --agent-options "mode=bridge" --log .\starsword-attach.log

# 5) 崩溃回退：注入成功后监护 30s；窗口内目标崩溃/退出 → 日志 watch.died + exit 7
& "$jdk\bin\java" -cp tools/jvmti-attach/build/classes starsword.attach.StarSwordAttach `
    --match "<process-match>" --lib C:\path\to\starsword_jvmti.dll `
    --watch 30 --log .\starsword-attach.log

# 6) 推荐给"先起 attach、后起客户端"（client-runner）：常驻等待目标出现，出现后立即注入
& "$jdk\bin\java" -cp tools/jvmti-attach/build/classes starsword.attach.StarSwordAttach `
    --match "<process-match>" --wait-target 300 --interval 200 `
    --lib C:\path\to\starsword_jvmti.dll --log .\starsword-attach.log

# 7) 同一脚本同时跑 client/server：等标记最多 20s，超时也注入（默认行为不变：超时仍 exit 3）
& "$jdk\bin\java" -cp tools/jvmti-attach/build/classes starsword.attach.StarSwordAttach `
    --match "<process-match>" --marker SOME_READY_PROP=1 --marker-optional --marker-wait 20 `
    --lib C:\path\to\starsword_jvmti.dll --log .\starsword-attach.log

# 8) 常驻监护：注入成功后目标崩溃/重启换 PID → 自动找回新 PID 重新注入（最多 --max-restarts 次）
& "$jdk\bin\java" -cp tools/jvmti-attach/build/classes starsword.attach.StarSwordAttach `
    --match "<process-match>" --supervise --max-restarts 5 --timeout 120 --interval 500 `
    --lib C:\path\to\starsword_jvmti.dll --log .\starsword-attach.log
```

> **就绪标记是通用的**：`--marker <属性名>` = "该属性出现即可"；`--marker <属性名>=<值>` =
> "该属性等于期望值"。只给属性名/值的一半时按 `--marker-prop/--marker-value` 旧写法仍兼容。
> 不传 `--marker` 时工具视为"目标已就绪"，立即 attach（日志会写明）。

## 4. 命令行选项

| 选项 | 默认 | 说明 |
| --- | --- | --- |
| `--pid <pid>` | 自动发现 | 直接指定目标 PID（仍会校验它是否在 `VirtualMachine.list()` 里） |
| `--match <词1,词2>` | Java 游戏/启动器常见词 | 按 `displayName` 子串过滤候选；多命中时按强候选词评分并打印选择理由 |
| `--wait-target <秒>` | `0`（关） | **常驻等待目标出现**：每 `--interval` 毫秒重试 `VirtualMachine.list()`，直到命中 `--match`/`--pid` 或超时（`0..86400`，退出码 3）；`--once` 时只扫一次；`--list` 仍只列一次。日志 `wait.target.try #N at +Xms` / `wait.target.found at +Xms`（相对工具 JVM 启动的毫秒数） |
| `--list` | off | 只列候选 JVM 后退出（exit 0），用于确认 PID/displayName（不受 `--wait-target` 影响） |
| `--marker <属性[=值]>` | **无（立即 attach）** | 等目标系统属性出现/等于期望值后再注入；只给属性名 = "存在即可" |
| `--marker-prop <名>` | — | `--marker <名>` 的等价旧写法（保留兼容） |
| `--marker-value <值>` | — | `--marker <名=值>` 的等价旧写法（需配合 `--marker/--marker-prop`） |
| `--marker-optional` | off | **等标记超时后仍然注入**（默认关 = 超时 exit 3，旧行为不变）。上限用 `--timeout`，可用 `--marker-wait` 单独覆盖；超时打 WARN `marker.timeout action=continue` 后继续 attach/加载。需要配合 `--marker`（否则参数错误 exit 2） |
| `--marker-wait <秒>` | 未指定（用 `--timeout`） | 等标记的上限（`0..86400`），**隐含 `--marker-optional`**；`0` = 不等、直接注入。需要配合 `--marker` |
| `--timeout <秒>` | `300` | 等待标记的总上限（`--marker-wait` 未指定时也用它）；`--supervise` 时表示"等新 PID 出现"的上限；别名 `--attach-timeout` |
| `--interval <毫秒>` | `1000` | 轮询间隔（最小 50）；别名 `--poll-interval` |
| `--delay <毫秒>` | `0` | attach 前先等待，给"目标重启/启动期"留时间 |
| `--max-restarts <次数>` | `3` | 等待期最多跟随几次换 PID（0=不跟随） |
| `--once` | off | 只做一轮：不重试 attach、不轮询标记、不跟随换 PID，失败立即退出 |
| `--skip-wait` | off | 不等待标记，直接 attach（忽略 `--marker` 配置） |
| `--probe` | off | 就绪后只打印目标系统属性快照，不加载任何 agent |
| `--watch <秒>` | `0`（关） | 注入成功后每 ~500ms 轮询目标 PID 持续指定秒数（`0..86400`）：窗口内目标消失/崩溃 → ERROR `watch.died`（`action=abort`）+ exit 7；窗口结束仍存活 → INFO `watch.ok` + exit 0。与 `--once`/`--max-restarts` 并用时监控"最终成功注入的那个 PID"，PID 变化视为 died。**与 `--supervise` 互斥** |
| `--supervise` | off | 注入成功后**不退出**，常驻监护：目标 PID 死亡 → 轮询 `VirtualMachine.list()` 按 displayName/`--match` 找回新 PID → 自动重新 attach + 注入。重附次数受 `--max-restarts` 限制、找回新 PID 的等待上限用 `--timeout`。日志事件统一 `supervise.*`（start/died/wait.try/wait.found/reattach/reattach.ok/reattach.fail/giveup/monitor/stop）。耗尽次数 / 等不到新目标 / `--once` 下目标死亡 → ERROR `supervise.giveup` + **exit 8**；Ctrl+C 由 JVM/控制台决定退出码并打 `supervise.stop`。**与 `--watch`、`--list` 互斥** |
| `--props-prefix <前缀>` | — | probe 时额外打印该前缀的属性（可重复；不传则打印有限快照） |
| `--lib <路径或库名>` | 按平台推导 | 存在的路径 → `mode=path`（优先 `loadAgentPath`）；只给库名 → `mode=library`（`java.library.path`） |
| `--lib-dir <目录>` | — | 在指定目录里按平台文件名推导 native 库 |
| `--lib-options <串>` | 空 | 传给 native agent 的 options（`key=value` 逗号/分号分隔；`ss_` 前缀兼容旧写法） |
| `--java-agent-jar <jar>` | — | java agent 回退用的 jar（`loadAgent`） |
| `--agent-options <串>` | 空 | 传给 `loadAgent` 的 options（如 `mode=probe,watchdog=0`） |
| `--fallback` / `--no-fallback` | 给了 `--java-agent-jar` 时默认开 | native 失败/库缺失时是否回退 java agent |
| `--log <路径>` | `./starsword-attach.log` | 独立日志文件（不写游戏日志、不往目标 JVM 写系统属性） |
| `--help` | — | 显示帮助并退出（exit 0） |

## 5. 退出码（契约，脚本可据此判断）

| 退出码 | 含义 | 典型场景 |
| --- | --- | --- |
| `0` | 成功 | attach + 加载成功；**或** native 失败但经 `--fallback` 用 java agent 成功（日志 `channel=java`） |
| `1` | 未预期内部错误 | 工具自身 bug/IO 异常，堆栈打到 stderr，日志里有记录 |
| `2` | 参数错误 | 未知选项、缺值、数值越界、`--marker-value` 缺配套属性 |
| `3` | 找不到目标 | `--pid` 不存在/不是 JVM、无候选命中 `--match`、`--wait-target` 等待目标出现超时、等待标记超时、跟随次数耗尽、`--once` 未命中 |
| `4` | attach 失败 | 权限不足、self-attach 被拒、`jdk.attach` 缺失/attach provider 不可用 |
| `5` | native 库加载失败 | 库不存在、架构/位数不符、`Agent_OnAttach` 返回非 0；**且没有成功回退** |
| `7` | watch 窗口内目标消失 | `--watch` 崩溃回退护栏：注入成功后监护窗口内目标进程崩溃/退出（日志 `watch.died`，`action=abort`）；窗口结束仍存活则照常 `0`（日志 `watch.ok`） |
| `8` | supervise 无法继续监护 | `--supervise` 结束：`--max-restarts` 耗尽（`supervise.giveup reason=maxRestarts`）、等新 PID 超时（`reason=noTarget`）、`--once` 下目标死亡（`reason=once`）。**与 7 刻意区分**：7 = 有限窗口监护发现崩溃；8 = 常驻监护已无法自动恢复（供外层脚本重启/重跑） |

> 退出码是给脚本看的；人类排查看 `--log` 指定的独立日志文件。日志里**必须**能区分
> `channel=native mode=path|library` / `channel=java` 与失败原因——不允许"降级了却看起来像成功"。
> `7` = "注入已经成功、但目标随后在 **`--watch` 有限窗口**内消失"；`8` = "**`--supervise` 常驻监护**
> 无法继续（重附次数耗尽 / 等不到新目标）"。两者都表示"注入过、目标后来没了"，但语义不同：
> 7 是护栏报警，8 是自动恢复失败。
> **Ctrl+C 不映射为 7/8**：控制台中断的退出码由 JVM/操作系统决定（Windows 常为 `0xC000013A`，
> POSIX 常为 `130`），工具只能保证日志先写出 `supervise.stop reason=console`。脚本要判断
> "人为中断"请看日志/控制台信号，不要依赖固定退出码。

## 6. 目标发现与 PID 跟随

1. 启动时 `VirtualMachine.list()` 打出**候选清单**（`pid=... displayName=...`，自身会被排除）；
   有 `--pid` 则直接选它（仍要求出现在候选里），否则按 `--match` 过滤。多个命中时会打印全部候选、
   按强候选词评分，并在日志里说明选了哪个（生产建议显式 `--pid`/更窄的 `--match`）。
2. 等待标记期间**反复读目标系统属性**；目标自我重启换 PID 时：
   - 当前 PID 从 `list()` 消失 / `getSystemProperties()` 失联 → 重新 `list()`；
   - 先按**原 displayName 完全相等**找回新 PID，其次按显式 `--match` 子串；
   - 每跟随一次打印 `目标换 PID: old -> new（PID 跟随 #n/max）`，超过 `--max-restarts` 退出码 3；
   - `--once` 时不跟随、不重试，直接退出（外层脚本可自行循环）。
3. 标记命中后打印 `标记命中 pid=... <属性>=<值>`；`--probe` 到此为止（exit 0），
   否则继续加载。加载完立即 `detach()`，目标侧不留 attach 连接。

> 注意：`VirtualMachineDescriptor` 的公开 API 是 `id()`（不是 `getPid()`）；`list()` 返回的是
> 非公开内部类，所以工具统一从公开的 `VirtualMachineDescriptor` 反射（见 `AttachApi`）。
> 这是实测踩到的一个坑，写在这里防止回归。

### 6.1 `--watch` 崩溃回退（可选护栏）

- **何时开始**：加载（或 `--probe`）成功之后；`--once` 场景是"一次注入成功后"，跟随场景是
  "最终成功注入那一刻起"（监控的是**最终 attach 上的那个 PID**，不是最初发现的 PID）。
- **怎么监控**：纯 JDK `ProcessHandle`，每 ~500ms 查一次该 PID 是否仍存活，持续 `--watch` 秒
  （`0..86400`，默认 `0` = 关闭，行为与旧版完全一致）。不依赖仍开着的 attach 连接，不与 `detach` 抢锁。
- **窗口内进程消失/崩溃** → 日志 `ERROR ... watch.died pid=<pid> aliveMs=<ms> action=abort`，
  **退出码 `7`**；外层脚本据此重启目标/重新注入。
- **窗口结束仍存活** → 日志 `INFO ... watch.ok pid=<pid> aliveMs=<ms>`，**退出码 `0`**（与未配置时一致）。
- **与 PID 跟随/`--max-restarts` 并存**：只认最终注入的那个 PID——目标换 PID 说明"注入过的进程没了"，
  同样算 died（不跟随新 PID；新 PID 并没有被注入过，继续跟会掩盖崩溃）。
- `aliveMs` = 从开始监护到"检测到死亡"或"窗口结束"的毫秒数；`watch.start` 行会先打印窗口与轮询间隔。

### 6.2 `--wait-target` 常驻等待目标出现（推荐给 client-runner）

**问题**：目标（如 MC 客户端）往往在启动后 ~2.5-3.5s 就完成服务初始化，而 attach 工具 JVM 自身
启动要约 2.5-3s。若"客户端起来后再起 attach 进程"，注入几乎必然慢半拍；旧版 `--match` 在目标
还没出现在 `VirtualMachine.list()` 里时会立即 exit 3。

**用法**：先起 attach 进程并加 `--wait-target <秒>`（如 300），它会在候选发现阶段**常驻轮询**
`VirtualMachine.list()`，直到目标出现或超时：

```powershell
# 先起（常驻等待，最多 300s）；目标出现后立刻注入
& "$jdk\bin\java" -cp tools/jvmti-attach/build/classes starsword.attach.StarSwordAttach `
    --match "<process-match>" --wait-target 300 --interval 200 `
    --lib C:\path\to\starsword_jvmti.dll --log .\starsword-attach.log
# 紧接着再启动客户端（顺序反过来才是原用法）
```

语义与日志：

- 每 `--interval` 毫秒（默认 1000，最小 50）重试一次 `VirtualMachine.list()`；
  每次尝试打 `INFO wait.target.try #N at +Xms candidates=N`（`+Xms` 相对工具 JVM 启动）。
- 命中后打 `INFO wait.target.found at +Xms pid=... displayName=...`，然后**照常**走原有流程
  （`--marker` 等待 / PID 跟随 / native 或 java 加载 / `--watch` 监护），语义不变。
- 目标在开启时**已经存在**：第一次 `list()` 即命中，直接继续原流程（等价于旧行为 + 两行日志）。
- `--once`：只扫一次 `list()`（不轮询），未命中立即 exit 3。
- 超时 / `--once` 未命中：exit 3，日志 `等待目标出现超时（--wait-target Ns，共尝试 M 次 ...）` + 排查提示。
- `--list`：仍然只列一次候选并退出，**不受** `--wait-target` 影响（日志会注明）。
- 默认 `--wait-target 0` = 关闭：候选发现只扫一次，行为与旧版完全一致。
- 所有日志行本就有 `yyyy-MM-dd HH:mm:ss.SSS` 毫秒时间戳；`wait.target.*` / `attach OK` 行额外带
  `+Xms` 相对启动时间，便于测"目标出现 → attach 成功"的延迟（本机实测该延迟主要来自
  JDK attach 握手本身，`--wait-target` 的发现延迟 ≤ 一个 `--interval`）。

### 6.3 `--supervise` 常驻监护 + 换 PID 自动重附（P1 新增）

**问题**：`--watch` 只是"有限窗口护栏"——窗口内目标崩溃/退出就 exit 7，把"要不要重启目标、
要不要重新注入"交给外层脚本。若目标会**自我重启**（崩溃/重启换 PID），外层脚本得自己轮询
`--list`/`--match` 再补一次 attach。`--supervise` 把这件事内建到 attach 器里。

**语义**：

- 只在**注入成功后**进入监护（`--probe` 时是探针成功后）；不传时行为与旧版逐行一致。
- 每 ~500ms 轮询当前注入的 PID 是否还活着；活着就继续等，**不退出**。
- PID 死亡 → WARN `supervise.died pid=... aliveMs=... restarts=n/max`，然后每 `--interval` 毫秒
  重试 `VirtualMachine.list()` 找回"同一个目标"的新 PID（等待上限 `--timeout` 秒）。
  匹配顺序与"等待标记期 PID 跟随"一致：**原 displayName 完全相等** → 显式 `--match` 子串；
  只给了 `--pid` 且没有 `--match` 时退回默认候选词匹配（会打 WARN 建议加 `--match`）。
- 找到新 PID → WARN `supervise.reattach oldPid=... newPid=... restarts=n/max`，用**同一套**
  `--marker` 等待/跟随语义 + 同一套注入通道（native 优先/java 回退）重新 attach；
  成功打 INFO `supervise.reattach.ok`，失败打 ERROR `supervise.reattach.fail` 并以 attach/load
  失败码（3/4/5）退出。
- 重附次数受 `--max-restarts` 限制（默认 3）：每成功重附一次 +1；下一次目标再死亡时若已用满
  → ERROR `supervise.giveup reason=maxRestarts ... action=exit` + **退出码 8**。
- 目标死亡后等不到新 PID → `supervise.giveup reason=noTarget` + **退出码 8**。
- `--once`（只做一轮）与 supervise 冲突时的语义：目标死亡即 `supervise.giveup reason=once`
  （不重附）+ 退出码 8。
- `--supervise` 与 `--watch` **互斥**（`--watch` 是有限窗口、`--supervise` 是常驻，混用语义不明）；
  与 `--list` 也互斥。参数错误统一 exit 2。
- **关闭方式**：
  - 控制台 Ctrl+C → JVM 关闭钩子写 WARN `supervise.stop reason=console pid=... elapsedMs=...`，
    进程退出码由 JVM/操作系统决定（Windows 常为 `0xC000013A`、POSIX 常为 `130`）；
  - 目标死亡且无法继续（次数耗尽/等不到新目标/`--once`）→ `supervise.giveup` + exit 8；
  - 重附本身失败 → attach/load 失败码（3/4/5）。
- 日志事件全带 `supervise.` 前缀：`supervise.start` / `.died` / `.wait.try` / `.wait.found` /
  `.reattach` / `.reattach.ok` / `.reattach.fail` / `.giveup` / `.monitor` / `.stop`，
  全部是既有 `[INFO]/[WARN]/[ERROR]` 行的**消息前缀**，方便 grep 与时间线对齐。

```powershell
# 注入成功后常驻监护；目标崩溃/重启换 PID 后自动重附，最多 5 次，找新 PID 最多等 120s
& "$jdk\bin\java" -cp tools/jvmti-attach/build/classes starsword.attach.StarSwordAttach `
    --match "<process-match>" --supervise --max-restarts 5 --timeout 120 --interval 500 `
    --lib C:\path\to\starsword_jvmti.dll --log .\starsword-attach.log
# 期望时间线：supervise.start → (目标崩溃) supervise.died → supervise.wait.try*
#            → supervise.wait.found → supervise.reattach → supervise.reattach.ok → supervise.monitor
#            →（再崩溃且次数用满）supervise.giveup reason=maxRestarts → exit 8
```

### 6.4 `--marker-optional` / `--marker-wait`：等不到标记也注入（P1 新增）

**问题**：`--marker` 的语义是"等到标记才注入"，超时 exit 3。但同一份脚本可能既要跑
"会设标记的 client"、又要跑"不重启/不设标记的 server"——后者永远等不到标记，脚本只能分叉。

**用法**：`--marker-optional` 打开"超时后仍注入"，上限默认用 `--timeout`；`--marker-wait <秒>`
单独指定上限（隐含 `--marker-optional`，`0` = 不等、直接注入）。

```powershell
# 等 READY=1 最多 20s；20s 内没等到也照常注入（日志 marker.timeout action=continue）
& "$jdk\bin\java" -cp tools/jvmti-attach/build/classes starsword.attach.StarSwordAttach `
    --match "<process-match>" --marker SOME_READY_PROP=1 --marker-optional --marker-wait 20 `
    --lib C:\path\to\starsword_jvmti.dll --log .\starsword-attach.log
```

语义细节：

- 默认（不传这两个参数）**行为完全不变**：标记超时 → ERROR `等待标记超时` + exit 3。
- 超时后：WARN `marker.timeout pid=... prop=... waitedMs=... action=continue`，继续
  `--probe`/加载；后续日志与正常路径一致。
- 超时那一刻如果连 attach 连接都没有了（目标正在退出/已消失）→ 仍按 exit 3 结束
  （没有可用目标时"继续注入"没有意义，日志会说明）。
- `--once` 优先于 `--marker-optional`：`--once` 本来就"只读一轮标记、未命中立即 exit 3"。
- 两者都需要配合 `--marker`（或旧写法 `--marker-prop`/`--marker-value`），否则参数错误 exit 2。
- 与 `--supervise` 可组合：重附时同样按这套"超时后仍注入"语义走。

## 7. native 库定位与加载模式（重要实测坑）

### 7.1 Windows：绝对路径必须走 `loadAgentPath`

实测（JDK 17 / Windows x64 / 纯 JDK JVM）：

- `VirtualMachine.loadAgentLibrary("<绝对路径>.dll", opts)` **失败**：
  `AgentLoadException: Failed to load agent library: <路径> was not loaded.Can't find dependent libraries`
  （DLL 本身没问题：`objdump -p` 只依赖 KERNEL32/msvcrt，`System.load` 成功，导出符号齐全；
  复制到短 ASCII 路径、把 MinGW bin 加进 PATH 都不行）
- 同一个 DLL、同一个目标 JVM，改 `VirtualMachine.loadAgentPath("<绝对路径>.dll", opts)` → **立刻成功**
  （native 侧日志正常打出 `Agent_OnAttach → 能力位 → ready`）。

所以工具采用健壮顺序（通用实现，不是针对某个目标）：

1. `--lib` 是**存在的文件**（绝对路径，或相对路径且文件存在）→ `mode=path`：先
   `loadAgentPath(绝对路径)`；失败再尝试 `loadAgentLibrary(绝对路径)`（不同 JDK/平台行为可能不同）；
2. `--lib` 是**库名**（不含路径分隔符、本地也无同名文件）→ `mode=library`：
   `loadAgentLibrary(库名)`（走 `java.library.path`）；
3. 两种都失败 → 打印**两次**异常的真实类型/消息（分别标 `mode=path` / `mode=library`），
   exit 5；若 `--fallback` 且给了 `--java-agent-jar`，再走 java agent 回退。
4. 日志逐行标 `channel=native mode=path|library`，排查看得到到底用了哪种模式。

### 7.2 定位与配合 `native/starsword_jvmti`

- **文件名**：`System.mapLibraryName("starsword_jvmti")`，即 Windows `starsword_jvmti.dll`、
  Linux `libstarsword_jvmti.so`、macOS `libstarsword_jvmti.dylib`；同时接受不带 `lib` 前缀的变体。
- **搜索顺序**（`--lib` 未指定时）：`$STARSWORD_JVMTI_LIB`（文件）→ `$STARSWORD_JVMTI_DIR`
  （目录）→ `--lib-dir` → `native/starsword_jvmti/build/{,Release,lib}` →
  `native/starsword_jvmti` → `tools/jvmti-attach/lib` → `run/natives` → `.`；
  另外 `$STARSWORD_JVMTI_TOOLCHAIN_OUT` 可指向工具链输出目录。找不到时会把**所有搜索过的
  绝对路径**写进日志并提示构建命令。
- **怎么加载**：只走 JVM attach 机制（`loadAgentPath` / `loadAgentLibrary`），
  **绝对不要**在 mod 里写 `System.load/System.loadLibrary`：它只是普通 JNI 库加载，不会触发
  JVMTI agent 的 `Agent_OnAttach`，也容易被目标的 DLL 加载拦截拦下。
- **options 协议**：`--lib-options` 原样交给 native 侧，约定是 `key=value` 逗号/分号分隔
  （例如 `log=starsword_jvmti.log,loglevel=info`、`retransform=a.b.C`、`patchdir=...`；
  `ss_` 前缀兼容旧写法），具体键以 `native/starsword_jvmti/PROTOCOL.md` 为准。
- **日志分工**：工具写 `--log`（默认 `starsword-attach.log`）；native agent 写自己的日志
  （默认 `starsword_jvmti.log`）。两边用 pid / 时间戳对齐，工具不解析 native 日志。
- **java 回退**：`--java-agent-jar` 指向 `agent/build/libs/star_sword_agent-<ver>.jar` 时用
  `loadAgent`（`agentmain`），日志标 `channel=java`；这是"没有 native 库的机器/发布降级"通道，
  方法层能力以 `agent/` 的 Java 实现为准。

## 8. 失败诊断对照

| 现象 | 退出码 | 日志关键行 | 处理 |
| --- | --- | --- | --- |
| `--pid` 不对 / 目标已退出 | 3 | `不在 VirtualMachine.list() 返回的候选里` | 先 `--list`，再用 `--pid`/`--match` |
| 标记一直不出现 | 3 | `等待标记超时` + 排查清单 | 确认目标的就绪属性名/值、是否完成重启、`--timeout/--delay` |
| `--once` 未命中 | 3 | `--once：...不轮询` | 去掉 `--once` 让工具轮询，或外层脚本自行循环 |
| 跟随次数耗尽 | 3 | `已达到 --max-restarts=` | 加大 `--max-restarts` 或重跑 |
| 权限不足/不同用户 | 4 | `连续 N 次 attach 失败` + `权限不足` | 用与目标相同的用户运行（管理员启动的目标要管理员运行工具） |
| attach 到自己 | 4 | `不能 attach 到本工具自己所在的 JVM` | 指向另一个进程；外部 attach 不需要 `allowAttachSelf` |
| 缺 `jdk.attach` | 4 | `jdk.attach 模块缺失` | 用完整 JDK 运行工具（不是 jlink 裁剪运行时） |
| `--lib` 路径不存在 | 5 | `--lib 指定的 native 库不存在` | 构建 native 库或给对路径；只给库名会走 `java.library.path` |
| 库位数/架构不符 | 5 | `实际异常:` + `位数/架构可能不符` | x64 JVM 只能加载 x64 DLL；确认导出 `Agent_OnAttach` |
| 绝对路径加载报依赖库找不到 | 5 | `mode=path` 失败 + `系统解析不到库的依赖 DLL` | 工具已优先 `loadAgentPath`；仍失败则检查依赖 DLL 是否在 PATH |
| `Agent_OnAttach` 返回非 0 | 5 | `库已被 JVM 加载，但 Agent_OnAttach 返回了非 0` | 看 native 侧独立日志 |
| provider 不支持 native 加载 | 5 | `不支持 native agent 加载` | 非 HotSpot 运行时只能走 java agent 回退 |
| `--watch` 窗口内目标崩溃/退出 | 7 | `watch.died ... action=abort` | 崩溃回退：外层脚本按 7 重启目标/重新注入；窗口结束仍存活会打 `watch.ok` 并照常 exit 0 |
| `--wait-target` 等不到目标 | 3 | `等待目标出现超时（--wait-target Ns，共尝试 M 次 ...）` | 确认目标真的会启动、`--match` 子串匹配其 displayName；加大 `--wait-target`，或先 `--list` 看候选 |

本机实测（JDK 17.0.11 / Windows 11 x64）示例：`loadAgentLibrary`/`loadAgentPath` 指向不存在的 DLL 时，
抛出的真实异常是 `com.sun.tools.attach.AgentLoadException`，消息形如
`Failed to load agent library: ...was not loaded.Can't find dependent libraries`
——工具会把这个**实际异常类型**打出来（不同 JDK 也可能是 `IOException`/`UnsupportedOperationException`，
都算预期失败，不猜、不吞）。

## 9. 本地自测（SelfTest）

```powershell
tools\jvmti-attach\build.cmd          # 编译 + 自测（推荐）
# 或
& "$jdk\bin\java" '-Dfile.encoding=UTF-8' -cp tools/jvmti-attach/build/classes SelfTest
```

自测**自包含**：自己起 dummy 目标 JVM（`AttachSelfTestTarget`，用中性属性 `READY=1`，
可延迟设值/到点退出/被 kill），用子进程断言真实退出码，用进程内调用覆盖 self-attach 被拒。
覆盖项：

| # | 验证 | 手段 | 期望 |
| --- | --- | --- | --- |
| a | `list()` 能找到 dummy PID | 直接调 `AttachApi.list()`；`--list` 子进程 | 找到且输出候选清单；exit 0 |
| b | attach 成功、能读系统属性 | 直接 attach 读启动 property `attach.selftest.token` | 读到正确 token；未到时间 `READY` 不存在 |
| c | **无 `--marker` 时立即 attach** | `--probe --delay 600`（目标永不设 `READY`） | exit 0、日志写"未配置 marker 立即"、`--delay` 生效、无"等待标记" |
| d | 有 marker 时等待期望值 | 目标先设 `READY=0`，12s 后设 `READY=1`；`--marker READY=1` | exit 0、耗时 ≥3s、日志先出现 `READY=0` 的等待记录、后 `标记命中` |
| d' | `--once` | 同上目标 + `--once --marker READY=1` | exit 3、耗时 <4s 且日志无轮询记录 |
| d'' | marker 超时 | 永不出现的属性名 + `--timeout 2`；旧写法 `--marker-prop/--marker-value` | exit 3、日志含 `超时`+`排查` |
| e | native 加载失败路径 | 不存在库（path/library 两种 API）、不合法库、只给库名 | exit 5、打印真实异常类型、日志含 `mode=path`/`mode=library`、目标 JVM 仍可 attach |
| e' | 已构建 native 库走 `mode=path` | `--lib <本机 DLL>` | exit 0、日志 `load OK channel=native mode=path`；**本机没有 DLL 时 SKIP 不算失败** |
| f | `--java-agent-jar` 回退 | native 缺失 + 真实 `agent/build/libs/star_sword_agent-1.0.0.jar` | exit 0、`channel=native` 失败 + `load OK channel=java`、目标侧 `logs/starsword-agent.log` 存在 |
| g | 伪造 PID / attach 被拒 | `--pid <不存在>`；进程内 `--pid <self>` | exit 3 / exit 4（权限类失败审计为 4） |
| h | PID 跟随 | 两个 displayName 相同、环境变量不同的 dummy：第一个 8s 后自己退出，第二个随后启动并 0.5s 后设 `READY=1` | exit 0、日志 `目标换 PID`/`PID 跟随 #`、`attach.selftest.token=follow-target-2` 证明跟到新进程 |
| i | 参数契约 | 未知选项 / `--help` / `--marker-value` 缺配套 | exit 2 / exit 0 / exit 2 |
| j | **`--watch` 崩溃回退** | 短命目标（10s 后自行退出）+ `--watch 40`；长活目标 + `--watch 2`；`--watch` 缺值/`not-a-number`/`86401` | 窗口内死亡：exit 7、日志含 `watch.died`+`action=abort`+`pid`+`aliveMs`；窗口结束存活：exit 0、日志含 `watch.ok`、实际等满窗口；参数非法：exit 2（`--help` 也含 `--watch` 与退出码 7） |
| k | **`--wait-target` 常驻等待目标出现** | 先起等待进程（`--match <唯一token> --wait-target 30 --interval 200`），确认它已轮询 3 次仍存活后再起 dummy 目标；另测目标已存在、`--once`、等不到目标超时、参数非法 | 目标出现后日志 `wait.target.found at +Xms`、found→attach `<2s`、exit 0；目标已存在首次尝试即命中；`--once` 只扫 1 次后 exit 3；超时 exit 3 + `等待目标出现超时`；非整数 exit 2；`--help` 含 `--wait-target` |
| l | **P1 新参数契约（离线，不需要 attach）** | 进程内 `AttachOptions.parse` 断言 `--marker-optional`/`--marker-wait`/`--supervise` 解析与隐含关系；`StarSwordAttach.superviseGiveUpReason` 状态机纯函数；CLI 参数错误（缺 `--marker`/非整数/越界/`--supervise`+`--watch`/`--supervise`+`--list`）；`--help` | exit 2 且错误信息含"配合"/"需要整数"/"超出范围"/"不能同时使用"；`--help` 含 `--supervise`、`--marker-optional`、`--marker-wait`、`supervise.giveup`、退出码 8；状态机返回 null/`maxRestarts`/`once`；`EXIT_SUPERVISE_GIVEUP=8` 且 ≠ `EXIT_WATCH_DIED=7` |
| m | **`--marker-optional` / `--marker-wait`（跨进程）** | dummy 目标永不设标记 + `--marker READY=1 --marker-optional --marker-wait 2 --probe`；另测目标在 8s 后才设标记、`--marker-wait 1`；对照：同样目标不带 optional | 前两例 exit 0 + 日志 `marker.timeout action=continue` + probe 正常（第二例还要求**没有**"标记命中"）；对照例仍 exit 3 + `等待标记超时` |
| n | **`--supervise` 常驻监护 + 换 PID 重附（跨进程）** | 目标 A 注入成功后 kill → 起同 displayName 的目标 B → 再 kill B（`--max-restarts 1`）；另测 `--once`、以及死亡后无新目标（`--timeout 2`） | 日志 `supervise.start`/`.died`/`.wait.found`/`.reattach`/`.reattach.ok`/`.monitor`，重附日志含新旧 PID；耗尽 → `supervise.giveup reason=maxRestarts` + **exit 8**（且无 `watch.died`）；`--once` → `reason=once` + exit 8；无新目标 → `reason=noTarget` + `supervise.wait.timeout` + exit 8 |

> **实测基线（2026-12-09，P1 完成时）**：在**普通（非沙箱）Windows 终端**用
> `cmd /c tools\jvmti-attach\build.cmd` 实跑 → **`自测通过 145 项` + `ATTACH SELFTEST OK` +
> `[build] SelfTest exit=0`**（含 m) `--marker-optional` 与 n) `--supervise` 的全部跨进程用例）。
> 其中 l) 的 25 项是纯离线参数/状态机用例，不依赖 attach；m/n 需要能真正跨进程 attach 的终端。
> 若在受限沙箱/CI 容器里跑，`VirtualMachine.list()` 可能恒空、attach 报"拒绝访问"，
> 表现是 a/b 起的大量跨进程用例失败——那是环境限制，不是代码回归，请在普通终端复跑。

成功时最后会打印：

```
自测通过 N 项
ATTACH SELFTEST OK
```

native 库用例的 SKIP 规则：按 `STARSWORD_JVMTI_LIB` → `STARSWORD_JVMTI_DIR` →
`STARSWORD_JVMTI_TOOLCHAIN_OUT` → `%LOCALAPPDATA%\native-toolchain\out\starsword_jvmti` →
`native/starsword_jvmti/build{,...}` 的顺序找本机已构建的库；找不到就打印
`[SKIP] 未找到已构建的 native 库 ...` 并跳过，不算失败（失败路径才是必测项）。

自测产物（dummy 控制台、工具日志、各用例 attach 日志）在
`tools/jvmti-attach/build/selftest/run-<时间>-<pid>/`（**每轮自测一个独立目录 + 独立 class 快照**，
所以同机并行跑多轮自测不会互相踩日志/class），属构建产物、可随时删除（1 天前的旧轮次会自动清理）；
所有 dummy/CLI 子进程都在 `finally` 里 `destroyForcibly`，失败时也不会留残进程。

## 10. 演进到 M1

M0 把"能 attach、能等对时机、能区分通道、能说清失败"做扎实。M1 的步骤：

1. 构建 `native/starsword_jvmti`（`build-win.ps1` / `build-linux.sh`，产物放到
   `native/starsword_jvmti/build/`，或用 `--lib`/`STARSWORD_JVMTI_LIB` 指向）；
2. 对真实目标进程先 `--probe --props-prefix <前缀>`，确认就绪属性可见（M0 验收的实机项）；
3. `--lib <绝对路径>` 加载 DLL，日志应出现 `load OK channel=native mode=path`；native 侧打印
   `GetLoadedClasses` 类数、能力位、`ClassLoad` 回调；
4. 用 `--lib-options "retransform=<类名>"` 对无害类做一次 retransform，核对 `GetBytecodes`
   回读指纹（M1 验收：字节确实被改、hook 顺序可见）；
5. **注意采样时序**：native agent 的 `ClassFileLoadHook` 只在它注册之后才生效。**必须先 attach/注册
   hook，再触发/加载被采样类**；attach 前已经加载完的类看不到 hook 回调（只能靠 retransform 或后续
   define 才经过 hook）。做 M1 联调时先确认这一点，否则会误判"hook 没生效"；
6. 失败一律可回退：`--fallback --java-agent-jar ...` 保证 DLL 缺失/崩溃时不至于完全没通道，
   并在 `/starsword agent status` 里把 `channel=native|java|none` 讲清楚（与现有 `AgentStatus` 对接）。

## 11. 已知限制

- **native 成功路径依赖本机构建产物**：没有 DLL 时自测只覆盖失败路径 + java 回退（`mode=path`
  成功用例会 SKIP）。
- **权限**：Windows 上工具必须与目标 JVM **同一用户**运行；管理员启动的目标需要管理员运行工具。
  跨用户/elevation 的失败只能验证到"分类为 exit 4 + 权限诊断"。
- **非 HotSpot 运行时**：native agent 加载是 HotSpot attach provider 的能力；其它 JVM 可能抛
  `UnsupportedOperationException`（工具按 exit 5 处理并建议回退 java agent）。
- **attach 是进程注入**：仅作为开发者/私服工具独立运行，不随公开发布的 mod jar 分发；杀软误报
  与合规说明见 `_research/01-调研/03-注入技术/JVMTI与native路线.md`。
- **不保证"注入后一定生效"**：工具只负责把 agent 送进目标 JVM；native agent 是否注册上、
  `Agent_OnAttach` 返回什么，看目标侧独立日志。
- **自动发现可能歧义**：同机多个候选 JVM 同时存在时，工具会打印所有候选并选评分最高的一个；
  生产使用建议显式 `--pid` 或更窄的 `--match`（日志会明确写出选择了谁）。
- **`--supervise` 的新 PID 匹配靠 displayName/`--match`**：只用 `--pid` 时无法定位重启后的新
  PID（PID 必然变化），工具会退回默认候选词并打 WARN；目标是"重启后 displayName 稳定"的进程时
  最可靠，displayName 会变的场景请显式给 `--match <稳定子串>`。
- **`--supervise` 不会"重启目标"**：它只做"发现新 PID + 重新注入"；拉起目标进程仍是运行者/外层
  脚本的事（崩溃后目标如果根本不会自动重启，只能得到 `supervise.giveup reason=noTarget` + exit 8）。
- **`--supervise` 的 Ctrl+C 退出码不由工具控制**：JVM 关闭钩子只能保证日志先写
  `supervise.stop reason=console`；退出码是 0xC000013A/130 这类系统值，脚本不要把它当 7/8 判断。
- **通用性**：工具不内置任何目标属性名/类名/路径；目标就绪标记、native 库路径、options 全部由
  运行者声明。不修改目标 JVM 的启动参数/系统属性，也不写游戏日志。
