# 构建产物下载

| 版本 | 文件 | SHA-256 | 内容摘要 |
|---|---|---|---|
| 2.3.23 | [star_sword_mod-2.3.23.jar](star_sword_mod-2.3.23.jar) | `72e5caf5bac9b1b29ad64913cf767580dbaa1d93609f426b2ffc3b7237d90868` | 最新：断根"换字段后旧容器就地清空 + 断根后清理窗口"（治 Flashfur 清完又重生）；客户端只拦截死亡界面（不再拦截其它模组 GUI） |

## 直接下载

- GitHub 网页：<https://github.com/jkoyli/star_sword_mod/blob/main/dist/star_sword_mod-2.3.23.jar>
- Raw（可直接给启动器/curl）：<https://github.com/jkoyli/star_sword_mod/raw/main/dist/star_sword_mod-2.3.23.jar>

## 安装

1. Minecraft **1.20.1** + **Forge 47.x**；
2. 把 jar 放进 `mods/`（客户端与服务端都要装；单人游戏装客户端即可）；
3. 断根相关指令/开关见 [`docs/sever-commands.md`](../docs/sever-commands.md)。

## 说明

- 本目录只放**发布用构建产物**，源码构建方式见仓库根目录 [`README.md`](../README.md) 与
  [`docs/attack-handover.md`](../docs/attack-handover.md) §8（JDK 17 + `gradle\offline-pins.gradle`）。
- 每个版本的 SHA-256 请以本表为准；校验命令（PowerShell）：
  `Get-FileHash -Algorithm SHA256 .\star_sword_mod-2.3.23.jar`
