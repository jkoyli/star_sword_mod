# tools/hotkey —— OS 级 panic 热键（独立 Win32 进程）

一个**极小**的 Windows 控制台程序：用 `RegisterHotKey` 注册系统级组合键，命中后只向
`config/star_sword/nativecmd/` 写一条 `panic` 命令文件，由 native 命令通道执行
“解封 + 重注册事件 + 关屏 + 恢复标题”。

它**不**读游戏内存、**不**注入、**不** attach、**不**改游戏文件、**不**联网、**不**弹窗。
在游戏前台、屏幕被钉住、Java 侧 panic 键失效时，它是最后一条仍可用的按键通道。

---

## 1. 构建

本机离线 MinGW（`%LOCALAPPDATA%\native-toolchain`）：

```powershell
# PowerShell 5.1（本机默认；脚本是 ASCII-only，可直接跑）
powershell -NoProfile -ExecutionPolicy Bypass -File tools/hotkey/build-hotkey.ps1

# 装了 PowerShell 7 也可以：
pwsh -File tools/hotkey/build-hotkey.ps1
```

脚本会：

1. 复用 `%LOCALAPPDATA%\native-toolchain\env.ps1`，把 `msys2\mingw64\bin` 放到 `PATH`
   最前，并把 `TMP`/`TEMP` 指到纯 ASCII 目录（`as.exe`/`ld.exe` 不认中文路径）；
2. 执行
   `gcc -O2 -Wall -Wextra -std=gnu99 -o tools\hotkey\build\hotkey.exe tools\hotkey\hotkey.c -luser32 -ladvapi32`；
3. 成功打印 exe 绝对路径与字节数，失败非 0。

产物：`tools/hotkey/build/hotkey.exe`（build/ 已被 `.gitignore` 忽略）。
不链接 `-municode`，参数走 ANSI（见 §7 限制）。

---

## 2. 用法

```text
hotkey.exe [--dir <nativecmd 目录>] [--combo <组合键>] [--parent <pid>]
hotkey.exe --self-test [--dir <目录>] [--combo <组合键>]
hotkey.exe --help
```

| 参数 | 默认 | 说明 |
| --- | --- | --- |
| `--dir <path>` | `config/star_sword/nativecmd` | 命令文件目录；相对路径按**当前工作目录**解析。不存在时逐级创建。 |
| `--combo <spec>` | `ctrl+alt+shift+f9` | 修饰键 `ctrl`/`alt`/`shift`/`win`（大小写不敏感，`+`、`,`、`;` 均可分隔），主键 `F1`..`F24` 或单字母/单数字；必须至少有一个修饰键，且恰好一个主键。 |
| `--parent <pid>` | 无 | 父进程 pid。运行中每 20ms 检查一次，父进程退出立即退出（不留孤儿）。 |
| `--self-test` | 关 | **不注册热键**，直接模拟一次命中：写文件、打印路径、读回校验格式，退出 0/1。 |
| `--help` | — | 打印帮助，退出 0。 |

默认组合键：**Ctrl + Alt + Shift + F9**。

正常运行时 stdout 无输出，日志走 stderr（同时打 `OutputDebugString`，无控制台时可用
DebugView 看）：

```text
hotkey.start pid=23308 dir=...\nativecmd combo=ctrl+alt+shift+f12 parent=11424
hotkey.hit combo=ctrl+alt+shift+f9 file=...\nativecmd\7.cmd.tsv
hotkey.parent.exit pid=11424
hotkey.exit pid=23308
```

退出码：`0` 正常/自测通过；`1` 运行或自测失败；`2` 参数错误。
失败只写 stderr，不弹窗、不等待、不阻塞游戏。

---

## 3. `--self-test`（不注册热键）

```powershell
tools\hotkey\build\hotkey.exe --self-test --dir tools\hotkey\build\selftest\nativecmd
```

退出 0 时输出类似：

```text
self-test: dir=...\tools\hotkey\build\selftest\nativecmd
self-test: seq=1
self-test: file=...\tools\hotkey\build\selftest\nativecmd\1.cmd.tsv
self-test: bytes=16
self-test: content:
pid=16004
panic
self-test: format=ok size=16 bom=none
hotkey.hit combo=ctrl+alt+shift+f9 file=...\nativecmd\1.cmd.tsv
self-test: ok
```

自测会读回刚写的文件并校验：UTF-8 无 BOM、内容逐字节等于 `pid=<本进程 pid>\npanic\n`。
目录不可创建/不可写、序号重试用尽、格式不符时退出 1。
重复跑同一目录序号会递增（`1.cmd.tsv`、`2.cmd.tsv`…），**不会覆盖**历史文件。

---

## 4. 与 nativecmd 的协议

目录：默认 `config/star_sword/nativecmd`（与 Java 侧 `star_sword.nativecmd.dir` 一致）。

写一条命令：

```text
<dir>/<seq>.cmd.tsv       UTF-8，无 BOM，两行：
                          pid=<本进程 pid>
                          panic
```

细节：

- 序号 = 扫描目录内 `<数字>.cmd.tsv` / `<数字>.res.tsv`（以及崩溃遗留的
  `<数字>.cmd.tsv.tmp`）的**最大序号 + 1**，从 1 开始；
- 先以 `CREATE_NEW` 写 `<seq>.cmd.tsv.tmp`，`FlushFileBuffers` 后
  `MoveFileEx(..., MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)` 原子改名；
- 序号被并发占用（游戏侧同时提交）时重新扫描换号重试，最多 32 次；绝不覆盖已有文件；
- native 侧按 `docs/dispatch.md`「native 命令通道」轮询 `*.cmd.tsv`，校验首行 pid 后执行
  `panic`（解封 + 重注册事件 + 关屏 + 恢复标题），结果写 `<seq>.res.tsv`；
- 本工具**不等待**结果、也不解析 `.res.tsv`；写成功即返回消息循环，避免拖慢游戏。

---

## 5. 父进程语义（`--parent`）

由启动器/游戏侧 spawn 时建议传：

```powershell
hotkey.exe --dir config\star_sword\nativecmd --parent <游戏进程 pid>
```

- 用 `OpenProcess(SYNCHRONIZE)` 打开父进程；打开失败直接 stderr + 退出 1；
- 启动时父进程已退出 → 立即退出 0，不注册热键；
- 运行中 `PeekMessage` 循环每 20ms 检查一次父进程；父进程死 → `UnregisterHotKey` 后退出 0；
- 无 `--parent` 时正常阻塞，直到 Ctrl+C / Ctrl+Break / `WM_QUIT`。

Ctrl+C 由 `SetConsoleCtrlHandler` 置停止标志，循环退出前 `UnregisterHotKey`，不会残留系统热键。

---

## 6. 如何配置 `star_sword.hotkey.bin`

Java 侧启动器 `HotkeyLauncher`（`src/.../client/HotkeyLauncher.java`，另一条流维护）读取以下
JVM 属性，并按本工具的 CLI 约定 spawn：

| JVM 属性 | 默认 | 说明 |
| --- | --- | --- |
| `-Dstar_sword.hotkey.bin=<path>` | 自动找 | `hotkey.exe` 路径。未配置时依次找 `config/star_sword/hotkey.exe`、`tools/hotkey/build/hotkey.exe`；都不存在则记 `hotkey.skip reason=no-binary` 并继续启动游戏。 |
| `-Dstar_sword.hotkey.combo=<spec>` | `ctrl+alt+shift+f9` | 透传为 `--combo`；语法见 §2。 |
| `-Dstar_sword.hotkey=off` | on | 一键关闭外部热键进程（不影响游戏内 Java panic 键）。 |

实际 spawn 的命令行等价于：

```text
<hotkey.exe> --parent <当前游戏 JVM pid> --dir <star_sword.nativecmd.dir> --combo <combo>
```

- 游戏侧把子进程 stdout/stderr 重定向到 `DISCARD`，所以 `hotkey.hit` 这一行在游戏日志里看不到；
  需要现场观察时用 DebugView（本工具同时 `OutputDebugString`）或手动前台运行；
- 父进程（游戏）退出后由 `--parent` 自动收敛；启动器另有 shutdown hook 加速 `destroy()`；
- 启动失败只记 WARN，绝不影响游戏；只 spawn 一次。重复 spawn 会因 `RegisterHotKey`
  组合键独占而让后者失败（见 §8）。

本工具本身**不读** JVM 属性、不做启动决策；它只接受命令行参数，可独立手动运行：

```powershell
tools\hotkey\build\hotkey.exe --dir config\star_sword\nativecmd
```

也可以把 exe 放到 `config/star_sword/hotkey.exe` 让它被默认路径命中（该位置更贴近游戏目录）。
手动运行（不带 `--parent`）时用完 Ctrl+C 关闭。

---

## 7. 安全边界

- **只按键**：仅 `RegisterHotKey` + `WM_HOTKEY`，没有键盘钩子、没有 `GetAsyncKeyState` 轮询；
- **只写文件**：仅创建/写 nativecmd 目录下的 `<seq>.cmd.tsv`（先 `.tmp`），不删不改其它文件；
- **不注入**：无 `OpenProcess(PROCESS_VM_*)`、无 `WriteProcessMemory`、无 `CreateRemoteThread`、
  无 JVMTI/attach、无 DLL；
- **无网络**：不打开 socket；
- **失败不阻塞游戏**：所有错误只写 stderr 并退出非 0；由启动侧异步 spawn 时游戏不等待；
- **不覆盖证据**：序号只增；目标已存在则换号；`.tmp` 残留只会让序号继续前进。

---

## 8. 已知限制 / 排障

- **真机命中未验证（本轮）**：`RegisterHotKey` 在游戏全屏前台时的实际命中需要在真机按一次键确认；
  本轮只验证了构建、`--self-test`、父进程退出与注册成功（`hotkey.start` 后正常收到父进程退出）。
- **组合键独占**：同一组合键同一时刻只能被一个进程注册。`RegisterHotKey` 失败常见
  `code=1409 (ERROR_HOTKEY_ALREADY_REGISTERED)`，说明游戏内 Java panic 键或另一个
  hotkey.exe 已占用；换 `--combo` 或先关掉重复进程。默认 `ctrl+alt+shift+f9` 与 Java 侧
  `RIGHT_SHIFT+RIGHT_CTRL+F9` 不冲突。
- **不会重复触发**：注册时带 `MOD_NOREPEAT`，按住组合键只触发一次。
- **路径编码**：参数走 ANSI（未用 `wmain`），含中文的目录在非 UTF-8 系统代码页下可能打不开；
  游戏目录/nativecmd 目录通常是 ASCII，若必须用中文路径，请把本工具放到 ASCII 路径并显式传
  `--dir` 的 8.3 短路径。源码以 UTF-8 保存，注释含中文不影响编译。
- **目录不可写**：例如 `--dir` 的某级父路径是普通文件、或 ACL 拒绝写，会打印
  `hotkey.error mkdir/create ... code=...` 并以 1 退出（自测/运行一致）。
- **构建环境**：本机没有 PowerShell 7 时用 `powershell -File ...`；两者脚本均可。


## 第二热键（控制面，2026-12-14）

- 默认 `Ctrl+Alt+Shift+F10` → 写 `ctrl.set	attack_dispatch_hollow	1`（`\t` 为制表符），
  用于“面板打不开时仍能开火”。
- 可配：
  ```text
  hotkey.exe --combo2 ctrl+alt+shift+f10 --toggle-id attack_dispatch_hollow --toggle-value 1
  ```
- `--self-test` 现在会写两条命令（panic + ctrl.set）并逐字节校验，最后打印
  `hotkey.hit combo=… cmd=ctrl.set …`。
- 边界不变：只识别按键、只写本机命令文件；不读游戏内存、不注入。