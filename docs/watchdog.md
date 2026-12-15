# 进程外看门狗（StarSword Watchdog）

> 适用版本：2.5.0 及以后（2.6.3 核对） · 最后核对：2026-12-14
>
> 工具位置：`tools/watchdog/StarSwordWatchdog.ps1`（Windows PowerShell 5.1，纯系统自带组件）
>
> 入口：`tools/watchdog/run-watchdog.cmd`（双击 / 运维）或 `run-watchdog.ps1`（参数透传）

看门狗是**进程外最后一道观测与告警**：它每 3 秒读取进程内 native 写出的心跳文件，判断“进程内恢复是否还活着”，并按分级动作写恢复请求（nativecmd）、追加告警，或在运维显式开启时执行运维提供的重启命令。

它**不读游戏内存、不注入、不改 jar、不改任何配置文件、不碰 `mods/`**。写盘范围只有：

- `<GameDir>/logs/star_sword.watchdog.log`、`.alert.txt`、`.watchdog.lock`；
- `<GameDir>/config/star_sword/nativecmd/<seq>.cmd.tsv`（**请求目录**，不是配置；native 只读并原子回写 `*.res.tsv`）；
- 可选启动运维给的 `-RestartCommand`（默认关闭）。

---

## 1. 快速开始

```powershell
# 只巡检一次（临时目录 / 排障）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\watchdog\StarSwordWatchdog.ps1 `
  -GameDir "D:\Games\MyServer" -Once

# 常驻：父进程（游戏）在则巡检，父进程退出则看门狗自动退出
powershell -NoProfile -ExecutionPolicy Bypass -File tools\watchdog\StarSwordWatchdog.ps1 `
  -GameDir "D:\Games\MyServer" -ParentPid 12345

# 离线自测（不启动真服）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\watchdog\StarSwordWatchdog.ps1 -SelfTest
```

双击 `run-watchdog.cmd` 时默认 `-GameDir` 为**当前工作目录**；运维入口建议显式传 `-GameDir`，避免双击目录不确定。

### 参数

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `-GameDir <dir>` | 当前目录 | 游戏/服务端根目录，心跳、marker、config 都在其下 |
| `-ParentPid <n>` | 0（不检查） | 父进程 PID；父进程不存活时立即退出 0（随游戏结束） |
| `-IntervalMs` | `3000` | 巡检周期，允许 250..3600000 |
| `-StaleMs` | `8000` | 心跳过期阈值，允许 1000..3600000 |
| `-Once` | 关 | 只巡检一次，按退出码返回 |
| `-Restart` | 关 | 允许在“心跳文件彻底消失”时执行 `-RestartCommand` |
| `-RestartCommand` | 空 | 运维提供的重启命令（路径或命令行）；看门狗自身不杀进程 |
| `-NoNotify` | 关 | 关闭控制台/桌面通知（日志与告警文件照写） |
| `-LogDir <dir>` | `<GameDir>/logs` | 看门狗自身日志/告警/锁目录；**心跳仍读 `<GameDir>/logs`** |
| `-SelfTest` | 关 | 在临时目录跑五输入自测 |

配置覆盖：`<GameDir>/config/star_sword/watchdog.properties`（只读，不会被看门狗写入）：

```properties
# 默认 off。on 等价于命令行 -Restart；仍需 -RestartCommand。
watchdog.restart=off
# console（默认）| desktop | both | none
watchdog.notify=console
```

---

## 1.1 加载期/停 tick 门控的超时降级（批次 3-5）

- Java agent 的 `WatchdogGate.repairGate()` 在 `tick=0`（loading）或 tick 不前进（no-tick-advance）时
  不触发修复，避免加载期 retransform 打挂 Forge EventBus；代价是这段窗口内不修复。
- 新增 `tickgatetimeoutms=<ms>`（默认 `60000`，`<=0` 关闭降级）：同一道门连续关闭超过阈值后，
  loading/no-tick-advance 降级为允许修复，并打印
  `repair.gate.degraded phase=<loading|no-tick-advance> waited=<ms> timeout=<ms> action=allowRepair`；
  tick 读不到（`TICK_UNREADABLE`）仍保持关闭。
- 启动代价评估（本批实测/历史夹具）：加载期 deferred 到首个稳定 tick 的窗口在纯 JVM 客户端约 5–9s
  （日志 `repair.gate.open ... sinceAttach=8505ms`，deferred 末次约 6974ms），真机专用服务端 deferred
  task 约 4.5s（`EntryLayerTest` 批内加载期 5.519s 量级；数据层防御全程生效，方法层在首 tick 后补齐）。
  该窗口是加载期等待而非卡死，**本批不优化**；只增加 60s 超时降级，避免 tick 永久停住时修复能力被永久关掉。

## 2. 心跳格式（进程内 native 写）

路径：`<GameDir>/logs/star_sword.heartbeat`，每 **2 秒**原子覆盖写一次（tmp + rename）。UTF-8，每行 `key=value`，**顺序可容忍**：

```text
pid=12345
ts=1765661234567
epoch=2026-12-14T02:20:34.567Z
channel=native
seat=ok
selfguard=ok
policy=coexist
order.premain=first
cflh=0
```

| key | 合法值 | 说明 |
| --- | --- | --- |
| `pid` | 正整数 | 写心跳的 JVM 进程号；看门狗据此判断进程是否还活着、nativecmd 发给谁 |
| `ts` | epoch millis | 心跳时间戳；与文件 mtime 一起判过期 |
| `epoch` | ISO-8601 | 人类可读时间，仅展示/校验 |
| `channel` | `native` / `agent` / `mod` / `degraded` / `critical` | 当前恢复通道 |
| `seat` | `ok` / `missing` | 服务席位是否正常 |
| `selfguard` | `ok` / `tampered` | 自保护是否被篡改 |
| `policy` | `coexist` / `defend` / `purge` | 当前生效档位 |
| `order.premain` | `first` / `later` | premain 进场顺序 |
| `cflh` | 非负整数 | CFLH 计数 |
| `java`（可选） | `present` / `absent` | native 是否已能调用 Java 侧运行时；`absent` 时 `seat`/`selfguard` 是保守占位，看门狗**跳过这两项的恢复动作**，等 `present` 再巡检，避免启动期误报 |
| `state`（可选） | `running` / `stopped` | 正常退出时 native 写最后一份 `state=stopped`（ts 不刷新，靠过期判断） |

任一必需 key 缺失、值越界、文件不可解析、或行不是 `key=value`，看门狗判为 `heartbeat-invalid`（fatal，不做 nativecmd 恢复）。额外 key 允许存在，忽略。

> native 存活判定以 **`ts` 是否在刷新**为准（`cflh` 只在类加载/retransform 时增长，安静服务端可能长时间不变，不能单独当“死了”）。进程内 `GuardRuntime` 的 native 通道同样用心跳新鲜度判定；`cflh` 只作回调进度/诊断。

> 启动期顺序：native 心跳线程先于模组 Java 类加载，最初几秒会写 `java=absent` + `seat=missing` 的保守占位。看门狗看到 `java=absent` 只巡检心跳新鲜度/policy/marker，不写 `seatguard.readd`/`selfguard.restore`；`java=present` 后恢复。

**新鲜度**：`now - ts <= StaleMs` **且** `now - 文件 mtime <= StaleMs` 才算 fresh；任一超过即 stale。`stale` 表示进程内 2 秒写心跳的循环已经失效，但**文件还在**；`missing` 表示文件不存在。

---

## 3. 巡检项与判定

| 巡检项 | 判定 | 级别 | 动作 |
| --- | --- | --- | --- |
| 心跳文件存在/新鲜 | 缺失 → `heartbeat-missing`；解析失败 → `heartbeat-invalid`；`ts` 或 mtime 超过 `StaleMs` → `heartbeat-stale` | critical/fatal | 见动作分级 |
| 心跳 pid 存活 | `pid` 对应进程不存在 → `process-dead` | fatal | 只告警；不向死进程写命令 |
| `seat=missing` 持续时长 | 首次发现即记录起始时间；持续 ≥1 次巡检即处理 | critical | 写 `seatguard.readd`（同命令 10s 去重） |
| `selfguard=tampered` 持续时长 | 同上 | critical | 写 `selfguard.restore`（10s 去重） |
| `policy.json` 有效 | 存在、可解析、`mode` ∈ {coexist,defend,purge}、`override` 的 id/值在 11 项白名单内、`pluginguardTargets` 为 64 hex | critical | 写 `policy.reload`（10s 去重） |
| `policy.json` 变化 | 有效文件的 SHA-256 与上次基线不同 | critical | 写 `policy.reload`，成功后更新基线 |
| early marker | `<GameDir>/logs/star_sword_early.marker` 不存在 | advisory | 只告警，不改变退出码 |
| `order.premain` | 值为 `later` | advisory | 只告警；`first` 正常；非法值已在心跳校验中判 invalid |
| 通道/计数格式 | `channel` 枚举、`cflh` 非负整数 | fatal | `heartbeat-invalid` |

`policy.json` 白名单与 `PolicyCatalog` 的 11 项同步（**只读副本，不回写 policy.json**）：

| id | 允许值 |
| --- | --- |
| `policy.mode` | `coexist` / `defend` / `purge` |
| `attachguard` | `off` / `audit` / `log` / `block` |
| `exitblock` | `off` / `log` / `block`（旧 `scan` 兼容为 `log`） |
| `pluginguard` | `off` / `report` / `neutralize` |
| `seatguard` | `off` / `readd-own` / `strip-foreign` |
| `selfguard` | `off` / `report` / `restore` |
| `deathtrap.counter` | `off` / `report` / `hollow` |
| `deathtrap.yield` | `on` / `off` |
| `contractl2` | `off` / `dryrun` / `block` |
| `s3` | `off` / `dryrun` / `audit` / `enforce` |
| `dispatch` | `off` / `on` |

> 注意：`policy.mode` 是总档位；`override` 通常只写具体开关。白名单按“11 项 id 都在允许集合”校验，避免看门狗把未来新增/拼错的 id 当正常。

---

## 4. 动作分级

### 4.1 一级：nativecmd 恢复请求（进程活着且有 pid）

仅当心跳可解析且 `pid` 进程仍存活时写入，目录 `<GameDir>/config/star_sword/nativecmd`：

| 发现 | 命令 |
| --- | --- |
| `seat=missing`（连续 ≥1 次） | `seatguard.readd` |
| `selfguard=tampered` | `selfguard.restore` |
| `policy.json` 坏 / 变化 | `policy.reload` |

写文件协议（与 native 侧 `nativecmd` 契约一致）：

```text
<seq>.cmd.tsv           # 看门狗只写这个
<seq>.res.tsv           # native 原子写回结果（看门狗不读也不改）
```

- 文件内容第一行 `pid=<JVM pid>`，第二行命令（可带 tab 参数）；
- `<seq>` 取目录内现有 `*.cmd.tsv` 最大序号 + 1；
- 先写 `<seq>.cmd.tsv.<guid>.tmp`，再 `Move` 到 `<seq>.cmd.tsv`（同卷原子）；
- 目标已存在或 Move 失败时换下一个序号重试，最多 5 次；
- 同一命令 10 秒内只写一次（去重；持续异常时每 10 秒重发一次）。

这些命令是否真正执行、执行结果如何，由 native/Java 侧的 nativecmd 实现负责；看门狗只负责按协议投递请求，不等待、不读取结果。nativecmd 目录不存在时会自动创建（这是请求队列，不是配置）。

### 4.2 二级：告警

每个异常追加到 `<LogDir>/star_sword.alert.txt`，一行一条，字段固定：

```text
at=2026-12-14T02:20:40.123Z check=7 action=nativecmd:seatguard.readd seq=3 reason=seat-missing detail=seat=missing for 4000ms
```

- `at`：UTC ISO-8601；
- `check`：本次看门狗运行内的巡检序号；
- `action`：`none`、`nativecmd:<命令>[ seq=N| deduped| failed]`、`restart:<命令>`；
- `reason`：稳定 token（`heartbeat-missing` / `heartbeat-stale` / `seat-missing` / `selfguard-tampered` / `policy-invalid` / `policy-changed` / `process-dead` / `marker-missing` / `premain-later` 等）；
- `detail`：人读细节（持续时长、seq、错误原因等）。

同一 `reason + action` 60 秒内去重，避免每 3 秒刷屏。

通知：默认控制台；`watchdog.notify=desktop|both` 时尝试 Windows 气泡通知（`System.Windows.Forms.NotifyIcon`）。桌面通知失败只记 `watchdog.notify.warn`，不影响巡检。`-NoNotify` 全部关闭（日志/告警文件仍写）。

### 4.3 三级：运维重启（默认 off，风险最高）

仅同时满足以下条件才执行：

1. `-Restart` 或 `watchdog.properties` 的 `watchdog.restart=on`；
2. **心跳文件彻底不存在（missing）**——`stale` / `invalid` 一律不重启；
3. 提供了非空 `-RestartCommand`。

执行方式：`Start-Process` 启动运维给的命令（路径存在时直接启动；`.ps1` 用 `powershell -File`；其余命令行走 `cmd /c`）。看门狗**自身不杀进程、不 `taskkill`、不判断端口/世界状态**。日志记 `watchdog.restart.run cmd=<...> pid=<...>`。

> **重启风险（务必读）**
> - 看门狗不确认旧进程是否真的死了，也不确认世界是否已保存；可能**重复启动服务端、两个进程抢同一世界目录，导致世界损坏或回档**。
> - 心跳文件在启动早期本来就可能不存在；若在服务器尚未开始写心跳时启动看门狗，会误判 missing。
> - 因此默认 `off`。启用前请让运维提供**幂等**的重启脚本（例如先检查进程/端口/锁，再启动），并优先用 `-ParentPid` 绑定游戏进程，避免独立常驻时误重启。
> - 该能力**未在真实服务器上联动验证**（见第 9 节）。

---

## 5. 退出码

| 退出码 | 含义 |
| --- | --- |
| `0` | 正常；或异常已无待办（含父进程退出、已有实例持锁、`-Once` 无异常） |
| `1` | 发现异常，且至少发出一个恢复动作（`nativecmd:*` 或 `restart:*`）；恢复结果待 native 侧确认 |
| `2` | 异常但无法恢复（心跳 missing 且未开重启、stale 且无命令可发、心跳损坏、进程已死、命令写入失败、参数/目录错误等） |

- `-Once` 直接返回上述退出码；常驻模式只记录日志，不因单次异常退出。
- 自测失败固定 `exit 1`，成功打印 `WATCHDOG SELFTEST OK (N checks)` 并 `exit 0`。
- `heartbeat-missing` 且 `restart=on` 但没给 `-RestartCommand` 时，会额外记 `restart-not-configured`（fatal，退出码 2），提示配置不完整。

---

## 6. 单实例、父进程与日志轮转

### 单实例锁

- 锁文件：`<LogDir>/star_sword.watchdog.lock`，内容 `pid=` / `startMs=` / `started=` / `gameDir=`。
- 启动时若发现锁里的 PID **存活且进程启动时间匹配**（防 PID 复用），视为已有实例：写 `watchdog.lock.busy` 日志并 `exit 0`。
- 锁里的进程已死或启动时间不符 → 视为陈旧锁，删除后接管；退出/异常走 `finally` 清理自己的锁。
- 锁用 `FileMode.CreateNew` 原子创建；同机不同 `-LogDir` 是不同锁。共享 `-LogDir` 的不同 GameDir 也会互斥（同一把锁文件）。

### 父进程

`-ParentPid` > 0 时，启动前与每轮巡检都检查；父进程不存活立即记 `watchdog.parent.gone` 并 `exit 0`（随游戏结束）。未传则不检查（适合独立运维常驻）。

### 日志轮转

- 主日志：`<LogDir>/star_sword.watchdog.log`；
- 单文件超过 **1 MiB** 时轮转：`.2 → .3`、`.1 → .2`、当前 → `.1`，**最多保留 3 个归档**（`.1`/`.2`/`.3`），然后新建当前日志；
- 轮转失败只忽略，不影响看门狗主循环。

主要日志事件：`watchdog.start/stop`、`watchdog.check`、`watchdog.result`、`watchdog.lock.*`、`watchdog.parent.gone`、`watchdog.nativecmd.write/fail`、`watchdog.restart.run/fail`、`watchdog.notify.warn`、`watchdog.alert.fail`、`watchdog.error`。

---

## 7. 与 nativecmd 的关系

- `nativecmd` 原本就是 native 的文件式命令通道：Java/工具写 `<seq>.cmd.tsv`，native 轮询执行并原子回写 `<seq>.res.tsv`；启动时以已有最大 seq 为基线，历史命令不重放。
- 看门狗是**另一个写请求方**，使用完全相同的第一行 pid 校验、序号、原子发布规则。它写入的 `seatguard.readd` / `selfguard.restore` / `policy.reload` 属于本轮新增命令，由 native/Java 侧实现；工具只保证“按协议把请求放进队列”。
- 看门狗不读取 `*.res.tsv`、不判断命令成功与否；恢复是否生效仍以**下一轮心跳**为准：seat/selfguard 恢复后心跳值变 `ok`，告警自然停止。
- 并发写风险：游戏侧 Java 也可能写 nativecmd。两侧都取“最大 seq+1”并原子 Move，目标冲突时看门狗会重试；极端竞争下仍可能出现暂时冲突，但不会覆盖已有 `.cmd.tsv`（`File.Move` 在目标存在时失败并换号）。

---

## 8. 离线自测与手工验证

### 8.1 内置五输入自测

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\watchdog\StarSwordWatchdog.ps1 -SelfTest
```

在系统临时目录构造五个独立 GameDir，不启动真服、不读写仓库 `logs/`：

| 输入 | 构造 | 断言 |
| --- | --- | --- |
| fresh | 新鲜心跳，seat/selfguard ok，policy 有效，marker 存在 | `exit 0`，无 nativecmd、无 alert |
| stale | 心跳 20s 前（ts + mtime），seat=missing、selfguard=tampered，restart 开 + 假命令 | `exit 1`；写 `seatguard.readd` + `selfguard.restore` + alert；**restart 不触发**；同命令 10s 去重 |
| missing | 无心跳文件；restart=off / restart=on（properties） | off：`exit 2`、仅 alert、无命令；on：`exit 1`、假重启命令写标记文件、日志含 `watchdog.restart.run` |
| seat missing | 新鲜心跳 + seat=missing | `exit 1`；恰好 1 个 `seatguard.readd`；首行 pid 正确、无 `.tmp` 残留 |
| bad policy | 新鲜心跳 + 坏 JSON | `exit 1`；写 `policy.reload`；alert 含 `policy-invalid` |

自测结束打印 `WATCHDOG SELFTEST OK (N checks)`；失败打印 `FAIL ...` 并 `exit 1`。临时目录路径会打印在首行，便于排查。

### 8.2 手工 `-Once`（务必用临时 GameDir）

不要在带真实 `logs/` 的仓库根直接跑 `-Once`，以免写入真实的 `nativecmd` / alert。示例：

```powershell
$d = Join-Path $env:TEMP ("ss-wd-" + [guid]::NewGuid())
New-Item -ItemType Directory -Path "$d\logs","$d\config\star_sword\nativecmd" -Force | Out-Null
# 写一个合法 policy.json 和 marker，然后按 fresh/stale/missing 写/不写 heartbeat
powershell -NoProfile -ExecutionPolicy Bypass -File tools\watchdog\StarSwordWatchdog.ps1 -GameDir $d -Once -NoNotify
"exit=$LASTEXITCODE"
Get-ChildItem "$d\logs" -Force
Get-ChildItem "$d\config\star_sword\nativecmd" -Force
```

本仓库验证记录（2026-12-14，PowerShell 5.1）：

- fresh：`exit 0`，0 个 nativecmd，alert 不存在；
- stale（seat missing + selfguard tampered，restart 开）：`exit 1`，2 个命令 `seatguard.readd` / `selfguard.restore`，alert 存在，restart 标记不存在；
- missing（restart off）：`exit 2`，0 命令，alert 存在；
- missing（restart on + 假命令）：`exit 1`，假重启标记出现，日志含 `watchdog.restart.run`；
- 单实例锁、锁清理、父进程退出、1MiB 日志轮转均已手工验证。

---

## 9. 边界、未验证项与风险

**明确不做**

- 不读游戏内存、不做 JVMTI/JNI 附加、不注入 agent、不 retransform 类；
- 不修改 `policy.json`、`watchdog.properties`、`mods/`、jar、DLL；
- 不杀进程、不关端口、不判断世界/存档状态；
- 不解析 `nativecmd/*.res.tsv`，不把“已投递”当作“已恢复”。

**未验证 / 风险**

- 本轮新增的 `seatguard.readd` / `selfguard.restore` / `policy.reload` 需要 native/Java 侧实现；截至本工具交付，**真机 native 联动未验证**，自测只用假进程与假命令。
- 心跳 writer 由另一个进程内 native 任务实现；其字段顺序/原子写行为以契约为准，真机 2s 节奏、时钟偏差、文件系统延迟未做长期压测。
- 看门狗内置的 11 项 policy 白名单是 `PolicyCatalog` 的只读副本；未来新增开关时必须同步，否则会把新 id 判为坏 policy（只写 `policy.reload`，不会改文件）。
- `-Restart` 的重复启动/丢世界风险见 4.3；默认关闭，启用前必须由运维提供幂等重启脚本。
- 多个写者（Java / 看门狗）共享 nativecmd 目录时，极端并发下可能短暂序号冲突；看门狗会重试，但不做跨进程目录锁。
- 桌面通知依赖 `System.Windows.Forms`；Server Core/受限会话下可能失败，只记 WARN。

---

## 10. 相关文件

| 路径 | 作用 |
| --- | --- |
| `tools/watchdog/StarSwordWatchdog.ps1` | 看门狗主程序 |
| `tools/watchdog/run-watchdog.cmd` | 双击 / 运维入口（参数透传） |
| `tools/watchdog/run-watchdog.ps1` | PowerShell 入口（参数透传） |
| `tools/watchdog/README.md` | 简短入口说明 |
| `src/main/java/.../policy/PolicyCatalog.java` | 11 项开关的权威来源（看门狗只读白名单与之同步） |
| `native/starsword_jvmti/PROTOCOL.md` §4.15 | nativecmd 文件协议权威定义 |
| `<GameDir>/logs/star_sword.heartbeat` | 进程内 native 写的心跳 |
| `<GameDir>/config/star_sword/nativecmd/` | 恢复请求队列 |
