# 发布产物与下载

> **正式下载请走 GitHub Releases**：<https://github.com/jkoyli/star_sword_mod/releases>
> 最新版直链（固定 URL，始终指向最新 Release）：
> <https://github.com/jkoyli/star_sword_mod/releases/latest/download/star_sword_mod-2.3.30.JAR>
>
> 本目录保留发布包副本与 SHA-256 表，便于在仓库内核对；新版本由 `v*` 标签触发
> `.github/workflows/release.yml` 自动发布。

| 版本 | 文件 | SHA-256 | 内容摘要 |
|---|---|---|---|
| 2.3.30 | [star_sword_mod-2.3.30.JAR](star_sword_mod-2.3.30.JAR) | `31d9002c2ec55a3ab6feb5e1569330f2121d0a4bbe40628e37a3abf415c313cd` | 最新：**防移除链 E0–E3 + E6 + E5 客户端兜底**（`NativeFieldGuard` 字段写闸门 / native 备份回灌 / 冗余触发 / 客户端兜底），L5 第 4 档强化；内嵌 **0.4.0-e6** native DLL（`starsword/native/win-x64/starsword_jvmti.dll`，213,445 B，sha256 `f1a0d27dfa30cb37bd5d1c6d258ff65c006929d359113071a9129e6d1d642b04`）。注意：2.3.30 起改用 `gradlew distJar` 自动注入 DLL，**不再手工 `jar --update`**；E5/E6 真机验收待下一轮 |
| 2.3.28 | [star_sword_mod-2.3.28.jar](star_sword_mod-2.3.28.jar) | `805c4e136c7d05e0028eda44f955ce681330a46d2f5091d250877447650c1370` | 防御侧补强（应对"反射深度抹除"型对手）：① 出站 Netty channel 层拦截（`OutgoingChannelGuard` + 纯 JDK 决策核心 `ProtectedEntityShield`），堵住"绕过 `Connection.send` 直写 `Channel.writeAndFlush`"的移除/击杀包旁路；② 服务器 tick 上的容器巡检 + 重挂载看门狗（`ProtectedEntityWatchdog`）：`removalReason` 还原、`EntityLookup`/`EntitySection`/`EntityTickList` 结构巡检、按原版入口重新挂载、补玩家列表与区块票据；③ L7 静态容器升级为"身份隔离"（`StaticContainerIsolator`：换空/过滤重建 + 清旧容器）。新增开关 `-Dstar_sword.defense.channelGuard` / `-Dstar_sword.defense.reAttach`（默认 true）；`/starsword defense status` 看计数。**以上均未实机验证** |
| 2.3.27 | [star_sword_mod-2.3.27.jar](star_sword_mod-2.3.27.jar) | `d03542d6c68b2f4e257601be64756bb55ff668b70c2bd56a16a1655cf237981c` | 移除两档化 + 2.3.27 普通 Flashfur 崩溃修复（`VANILLA` / `LIST`；LIST 走 `IdentitySweeper` 字段级身份清扫 + 直写 removalReason/levelCallback + 回读验证，并新增通用 ChunkMap tracking / 同模组静态容器身份清扫（不点名模组类/字段），修 "Entity is already tracked!" 崩溃）；含 2.3.23 的"旧容器就地清空 + 断根后 60 tick 清理窗口"与 2.3.21 的"剑攻击对齐 rootclass" |

> 扩展名说明：本目录的发布包由 `gradlew distJar` 生成为**大写 `.JAR`**（源为 `reobfJar`，
> 已内嵌 DLL），`build/libs/` 里的开发/生产包是小写 `.jar`。两者不是重复文件，请勿互相改名。

## 直接下载

- **Releases 页面（推荐）**：<https://github.com/jkoyli/star_sword_mod/releases>
- **最新版直链（可给启动器/curl）**：
  <https://github.com/jkoyli/star_sword_mod/releases/latest/download/star_sword_mod-2.3.30.JAR>
- 仓库内副本（仅供核对）：[`star_sword_mod-2.3.30.JAR`](star_sword_mod-2.3.30.JAR)

## 安装

1. Minecraft **1.20.1** + **Forge 47.x**；
2. 把 jar 放进 `mods/`（客户端与服务端都要装；单人游戏装客户端即可）；
3. 断根相关指令/开关见 [`docs/sever-commands.md`](../docs/sever-commands.md)。

## 说明

- 本目录只放**发布用构建产物**，源码构建方式见仓库根目录 [`README.md`](../README.md) 与
  [`docs/attack-handover.md`](../docs/attack-handover.md) §8（JDK 17 + `gradle\offline-pins.gradle`）。
- 每个版本的 SHA-256 请以本表为准；校验命令（PowerShell）：
  `Get-FileHash -Algorithm SHA256 .\star_sword_mod-2.3.30.JAR`
- `star_sword_mod-2.3.30.sha256` 是 `distJar` 生成的机器可读记录（jar 大小 / jar sha / 内嵌 DLL sha），
  与上表冲突时以该文件为准。
- 目录结构、哪些文件可再生成、清理命令见 [`docs/workspace-map.md`](../docs/workspace-map.md)。
