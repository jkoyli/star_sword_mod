# 外部监督：启动期检查

`check-premain.ps1` 是**独立于游戏进程**的只读检查器，回答两个问题：

1. **下次/本次启动有没有把 `-agentpath:` 或 `-javaagent:` 放在 `-jar` 之前？**
2. **启动期进场服务有没有真的跑过？**（`<gameDir>/logs/star_sword_early.marker` 是否存在）

它**不修改任何配置**，只打印结论；需要修的时候打印 `tools\gen-launch-args.ps1` 的命令，粘贴仍由人来做。

## 用法

```powershell
# 服务端（参数在 <gameDir>/user_jvm_args.txt）
powershell -ExecutionPolicy Bypass -File tools\supervisor\check-premain.ps1 -GameDir "C:\mcv\server"

# 客户端（启动器把 JVM 参数放在自己的界面里）：先启动游戏，再按 PID 查
powershell -ExecutionPolicy Bypass -File tools\supervisor\check-premain.ps1 -GameDir "C:\Games\.minecraft" -Pid 12345

# 省略 -GameDir：依次尝试 $env:STARSWORD_GAME_DIR、当前目录、%APPDATA%\.minecraft、%USERPROFILE%\.minecraft
powershell -ExecutionPolicy Bypass -File tools\supervisor\check-premain.ps1
```

| 参数 | 说明 |
|---|---|
| `-GameDir` | 含 `logs/`、可选 `user_jvm_args.txt` 的游戏目录 |
| `-Pid` | 可选；给了就检查该进程的命令行（客户端/启动器场景必给）；脚本内部变量名是 `ProcessId`，`Pid` 是别名（`$PID` 是 PowerShell 只读自动变量） |

`-?` 由 PowerShell 引擎处理，退出 `0`，不执行检查。

> 注意两处 `order.premain` 不是同一判据：marker 里的由早期服务（ITDS/ITS）写入，表示「早期服务已执行」；
> `policy.state.tsv` / `agent status` 里的由 `PolicyRuntime` 写入，判据是输入参数含 `-agentpath`。
> 只给 `-javaagent` 时可能出现 marker=`first`、state=`later`。

## 判据

| 检查 | 通过条件 | 不通过时 |
|---|---|---|
| 进场标记 | `<GameDir>\logs\star_sword_early.marker` 存在 | 警告：premain/早期服务没跑，或 `-GameDir` 不是游戏工作目录 |
| 标记顺序 | 若 marker 含 `order.premain=`，其值应为 `first` | `later` 时警告 |
| 启动参数（文件） | `user_jvm_args.txt` 里 `-agentpath:`/`-javaagent:` 的下标小于 `-jar` 的下标 | 缺失或顺序在后 → 警告 |
| 启动参数（进程） | 给了 `-Pid` 时同上，检查实时命令行 | 缺失/顺序在后/读不到 → 警告 |

补充规则：

- 同一行支持引号；`#` 开头的行按注释跳过；一行多个参数也支持。
- 找不到 `-jar` 时按**通过**处理，但打一条 note：Forge 服务端的 `-jar` 常在 `win_args.txt` 里，检查器看不到。
- `-agentpath` 与 `-javaagent` **任一**存在即可；同时存在时按较前的那个判序。
- 退出码只看“有没有警告”，不区分严重程度。

## 退出码

| 退出码 | 含义 |
|---|---|
| `0` | 所有能检查的项都通过（0 warning） |
| `2` | 至少一项不通过（打印警告 + 建议命令）；**不自动改配置** |
| `1` | 用法错误：没有 `-GameDir` 且默认候选都不存在 |

对不存在的目录运行不会抛异常：打印 `game directory not found` 并退出 `2`。

## 为什么 marker 是证据

`entry/EntryActivation.java` 在 ModLauncher 最早的 ITDS/ITS 回调里写这个文件，内容形如：

```text
at=2026-12-14T01:45:43Z
pid=12345
entry=itds        # 或 its（ITDS 不可用时的兜底）
order.premain=first
```

- 文件存在 ⇒ 至少有一个早期服务真正执行过；
- `order.premain=first` ⇒ 早期服务路径生效（不是运行期 attach 补的）；
- 文件缺失的常见原因：没加启动参数、游戏目录选错、`-Dstar_sword.earlyentry=off`、或启动器把工作目录设成了别处。

marker **不能**证明 native DLL 已加载，也不能证明 `attachguard` 档位；那两项看 `/starsword agent status` 的
`进场方式` 与 `attachguard` 行。

## 已知限制

- 检查器看不到启动器（HMCL/PCL）界面里的 JVM 参数；这类场景必须用 `-Pid` 查实时进程，或启动后看 marker。
- 有 `user_jvm_args.txt` 但游戏尚未重启时，文件检查可能通过、当前进程仍是旧参数；以 `-Pid` 的结果为准。
- 读进程命令行可能因权限失败；这算警告，不算“没有参数”。
- 只检查 `-agentpath:` / `-javaagent:`；`-agentlib:`、`-Xbootclasspath`、进程注入不在检查范围。
- 脚本是只读的：没有 `Set-Content` / `Out-File` / `Add-Content` 写配置，也不会调用 `gen-launch-args.ps1`。

## 建议的处置顺序

1. 跑 `check-premain.ps1`，确认是缺参数还是缺 marker；
2. 跑 `tools\gen-launch-args.ps1 -Target <forge-server|forge-client> -GameDir "<dir>"` 生成两行参数；
3. 服务端粘进 `user_jvm_args.txt`（一行一个参数），客户端粘进启动器 JVM 参数框；
4. **确保在 `-jar` 之前**，重启游戏；
5. 再跑一次检查，应 exit 0；`/starsword agent status` 应显示 `STARTUP_AGENTPATH` / `STARTUP_JAVAAGENT`。
