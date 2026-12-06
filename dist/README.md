# 构建产物下载

| 版本 | 文件 | SHA-256 | 内容摘要 |
|---|---|---|---|
| 2.3.26 | [star_sword_mod-2.3.26.jar](star_sword_mod-2.3.26.jar) | `6202a6d6f990778e2da5800f90458d36bc50969d0f9dcf25d80cfb29a1fa2cc4` | 最新：**移除两档化 + 2.3.26 普通 Flashfur 崩溃修复**（`VANILLA` / `LIST`；LIST 走 `IdentitySweeper` 字段级身份清扫 + 直写 removalReason/levelCallback + 回读验证，并新增 ChunkMap tracking / 重生注册表清扫，修 "Entity is already tracked!" 崩溃）；含 2.3.23 的"旧容器就地清空 + 断根后 60 tick 清理窗口"与 2.3.21 的"剑攻击对齐 rootclass" |

## 直接下载

- GitHub 网页：<https://github.com/jkoyli/star_sword_mod/blob/main/dist/star_sword_mod-2.3.26.jar>
- Raw（可直接给启动器/curl）：<https://github.com/jkoyli/star_sword_mod/raw/main/dist/star_sword_mod-2.3.26.jar>

## 安装

1. Minecraft **1.20.1** + **Forge 47.x**；
2. 把 jar 放进 `mods/`（客户端与服务端都要装；单人游戏装客户端即可）；
3. 断根相关指令/开关见 [`docs/sever-commands.md`](../docs/sever-commands.md)。

## 说明

- 本目录只放**发布用构建产物**，源码构建方式见仓库根目录 [`README.md`](../README.md) 与
  [`docs/attack-handover.md`](../docs/attack-handover.md) §8（JDK 17 + `gradle\offline-pins.gradle`）。
- 每个版本的 SHA-256 请以本表为准；校验命令（PowerShell）：
  `Get-FileHash -Algorithm SHA256 .\star_sword_mod-2.3.26.jar`
