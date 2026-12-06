# 构建产物下载

| 版本 | 文件 | SHA-256 | 内容摘要 |
|---|---|---|---|
| 2.3.24 | [star_sword_mod-2.3.24.jar](star_sword_mod-2.3.24.jar) | `0cebc361a121bd2d1f07b240987e6c4feb89bb59941a319e03f025d51ffe7eb5` | 最新：**移除只剩一套实现**（`IdentitySweeper` 字段级身份清扫 + 直写 removalReason/levelCallback + 回读验证，对"所有 remove 方法被封"的目标也有效；HARD 成为兼容别名）；含 2.3.23 的"旧容器就地清空 + 断根后 60 tick 清理窗口"与 2.3.21 的"剑攻击对齐 rootclass" |

## 直接下载

- GitHub 网页：<https://github.com/jkoyli/star_sword_mod/blob/main/dist/star_sword_mod-2.3.24.jar>
- Raw（可直接给启动器/curl）：<https://github.com/jkoyli/star_sword_mod/raw/main/dist/star_sword_mod-2.3.24.jar>

## 安装

1. Minecraft **1.20.1** + **Forge 47.x**；
2. 把 jar 放进 `mods/`（客户端与服务端都要装；单人游戏装客户端即可）；
3. 断根相关指令/开关见 [`docs/sever-commands.md`](../docs/sever-commands.md)。

## 说明

- 本目录只放**发布用构建产物**，源码构建方式见仓库根目录 [`README.md`](../README.md) 与
  [`docs/attack-handover.md`](../docs/attack-handover.md) §8（JDK 17 + `gradle\offline-pins.gradle`）。
- 每个版本的 SHA-256 请以本表为准；校验命令（PowerShell）：
  `Get-FileHash -Algorithm SHA256 .\star_sword_mod-2.3.24.jar`
