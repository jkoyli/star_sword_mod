# StarSword Watchdog (tools/watchdog)

进程外看门狗：每 3 秒读 `logs/star_sword.heartbeat`，发现心跳缺失/过期、`seat=missing`、`selfguard=tampered`、`policy.json` 坏/变化时写告警，并按协议向 `config/star_sword/nativecmd/` 投递恢复请求。默认不重启任何进程。

## 入口

```powershell
# 常驻（父进程退出则看门狗退出）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\watchdog\StarSwordWatchdog.ps1 -GameDir "D:\Games\MyServer" -ParentPid 12345

# 只巡检一次（排障；请用临时 GameDir，勿在带真实 logs 的仓库根跑）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\watchdog\StarSwordWatchdog.ps1 -GameDir "$env:TEMP\ss-wd" -Once

# 离线自测（不启动真服）
powershell -NoProfile -ExecutionPolicy Bypass -File tools\watchdog\StarSwordWatchdog.ps1 -SelfTest
```

也可以直接运行 `run-watchdog.cmd` / `run-watchdog.ps1`（参数透传）。完整契约、巡检项、动作分级、退出码、重启风险见 [`docs/watchdog.md`](../../docs/watchdog.md)。

## 边界

- 不读内存、不注入、不改 jar、不改任何配置、不碰 `mods/`；
- 只写 `logs/` 与 `nativecmd/` 请求文件；
- 重启默认关闭，仅“心跳文件彻底消失”且运维显式提供 `-RestartCommand` 时通过 `Start-Process` 执行。

退出码：`0` 正常，`1` 异常且有恢复动作，`2` 无法恢复/致命。
