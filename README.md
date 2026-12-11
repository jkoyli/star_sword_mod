# 星辉剑 · star_sword_mod

> Minecraft **1.20.1** / **Forge 47.x** 的「管理员武器」模组：一把剑 + 一套可观测、可降级的
> 攻击 / 防御机制，用于在多人服务器中对抗**恶意模组对玩家血量、死亡判定、实体存在性与移除通道的接管**。
>
> *An admin weapon mod for Minecraft 1.20.1 Forge. It ships a sword plus observable, degradable
> attack/defense layers that keep a player's health, death state and entity presence authoritative
> when another mod (or transformer) tries to take them over.*

| 项 | 值 |
| --- | --- |
| 当前版本 | **2.3.30**（`gradle.properties` 的 `mod_version`） |
| 正式下载 | [**GitHub Releases**](https://github.com/jkoyli/star_sword_mod/releases) · 直链 [`star_sword_mod-2.3.30.JAR`](https://github.com/jkoyli/star_sword_mod/releases/latest/download/star_sword_mod-2.3.30.JAR)（内嵌 native DLL 0.4.0-e6） |
| 运行环境 | Minecraft 1.20.1 · Forge 47.x · JDK 17 |
| 构建 | Gradle 8.14.x（wrapper 已带）+ JDK 17 |
| 许可 | All Rights Reserved（见 [许可与声明](#许可与声明)） |

**下载**：优先用 [Releases](https://github.com/jkoyli/star_sword_mod/releases)（每个版本附 jar 与 `.sha256`）；
仓库 [`dist/`](dist/README.md) 保留发布包副本与校验表，仅供核对。`dist/` 里是发布包（大写 `.JAR`），
`build/libs/` 里是本地开发包（小写 `.jar`），两者不要互相改名。

## 功能概览

### 攻击侧（星辉剑）

- **伤害与切换**：剑攻击 / 星辉伤害两条独立链路，开关与数值可在机制面板逐项控制。
- **反射之符**：以目标自身的写入路径反打，不依赖目标模组的类名。
- **死亡锁**：对目标持续压制死亡判定，直至移除完成。
- **移除与断根**：两档移除（`VANILLA` / `LIST`）；`LIST` 走「字段级身份清扫 + 回读验证」，
  不依赖任何 `remove` 方法；`/starsword root <目标>`、`/starsword rootclass <类>` 做整类断根。

### 防御侧（不被弄死）

- **权威血量**：堆外存储 + 数据项代理，读 / 写 / 发包三处天然收口；协议层只做显示对齐。
- **死亡语义解耦**：`HealthJudgement` 是唯一死亡裁决，不再被外部替换的 `getHealth()` 牵着走。
- **注入自检**：Mixin 失败会进失败表并可查询，不会静默 WARN。
- **出站与通道**：`legit-only` 移除包过滤、Netty channel 层拦截、容器巡检与重挂载看门狗。
- **防移除链 E0–E3 / E6 / E5**：存在性权威、恢复与验证、native 字段写闸门与备份回灌、客户端存在性兜底。

### 注入通道

| 通道 | 状态 | 说明 |
| --- | --- | --- |
| Mixin | 默认 | 编译期织入，失败可见 |
| Java agent | 默认开（`bridge`） | 从独立进程 attach，方法层注入；可 `-PssAgent=0` 关闭 |
| JVMTI + native | 可选分发 | 0.4.0-e6，内嵌于 2.3.30 的 dist 包；三件套见 [`native/README.md`](native/README.md) |

### 视觉与交互

星空流转剑、tooltip 黑洞、彩色闪电、**机制面板**（游戏内 35 项 / 6 组）与**独立 Swing 编辑器**
（`start-editor.bat`，可在游戏外改配置）。

## 安装

1. Minecraft **1.20.1** + **Forge 47.x**，装 **JDK 17**；
2. 从 [Releases](https://github.com/jkoyli/star_sword_mod/releases) 下载 `star_sword_mod-2.3.30.JAR`，放进 `mods/`；
3. 客户端与服务端都要装（单人游戏只需客户端）；
4. 断根相关命令与开关见 [`docs/sever-commands.md`](docs/sever-commands.md)。

## 构建

本工程固定用 **JDK 17**（Gradle 8.14.x 不支持更高版本）。仓库**默认不写死** `org.gradle.java.home`
以保持可移植：`build.ps1` 会自动探测 JDK 17 并设置 `JAVA_HOME`，也可用 `STAR_SWORD_JDK17` 指定；
直接调用 `gradlew` 时请先设置 `JAVA_HOME`，或在 `gradle.properties` 里取消注释 `org.gradle.java.home`。

```powershell
# 开发包：build/libs/star_sword_mod-<ver>.jar
.\build.ps1 clean build

# 依赖已缓存时，跳过所有远程查询
.\build.ps1 --offline build

# 发布包：dist/star_sword_mod-<ver>.JAR + .sha256（自动注入 native DLL）
.\gradlew.bat distJar -PssNativeLib=native\starsword_jvmti\build-e6\starsword_jvmti.dll
```

> `maven.neoforged.net` 不通的网络下，`gradle/offline-pins.gradle` 会自动生效：它固定依赖版本并
> 从 `gradle/local-maven/` 补少量缺失 artifact；能正常联网时行为不变。

## 仓库结构

| 目录 | 内容 |
| --- | --- |
| `src/` | 主模组源码（14 个顶层包：攻击、防御、断根、注入自检、网络、渲染等） |
| `agent/` | 嵌入主 jar 的子 agent（Gradle 子项目，产出 `star_sword_agent.jar`） |
| `attacker/` | 敌意 agent 测试夹具，用于验证看门狗能抢回，**不嵌入发布包** |
| `mechanic-editor/` | 独立 Swing 机制编辑器（仅 JDK 17，不依赖 MC/Forge） |
| `native/` | JVMTI + native 三件套：`starsword_jvmti/`（C）、`patch/`、`selftest/` |
| `tools/` | 进程外 attach 器、离线测试、贴图/特效预览、参考脚本 |
| `docs/` | 设计与交接文档，入口 [`docs/README.md`](docs/README.md) |
| `dist/` | 发布产物（`.JAR` + `.sha256` + 版本表） |
| `config/` | 机制配置 JSON 示例 |

## 文档

- **总索引**：[`docs/README.md`](docs/README.md)（按「入口 / 手册 / 主题 / 归档」分类，带状态列）
- **当前主线交接**：[`docs/handover-jvmti-native.md`](docs/handover-jvmti-native.md)
- **攻击侧**：[`docs/attack-handover.md`](docs/attack-handover.md) · **防御侧**：[`docs/defense-worklog.md`](docs/defense-worklog.md)
- **血量与死亡语义**：[`docs/health-defense.md`](docs/health-defense.md)
- **JVMTI/native 手册**：[`docs/jvmti-native.md`](docs/jvmti-native.md) · **分发部署**：[`docs/e6-env-premain-deployment.md`](docs/e6-env-premain-deployment.md)
- **机制面板**：[`docs/mechanic-panel.md`](docs/mechanic-panel.md) · **视觉**：[`docs/fx-visual.md`](docs/fx-visual.md)
- **实现说明（原 README 正文）**：[`docs/design-notes.md`](docs/design-notes.md)
- **工作区导览 / 构建产物**：[`docs/workspace-map.md`](docs/workspace-map.md)、[`dist/README.md`](dist/README.md)

## 自测

大部分验证是**纯 JDK、不启动游戏**的离线自测（全部 exit 0）：

| 自测 | 项数 | 命令 |
| --- | --- | --- |
| attach 器 | 145 | `cmd /c tools\jvmti-attach\build.cmd` |
| PatchTool | 1935 | `powershell -ExecutionPolicy Bypass -File native\patch\selftest.ps1` |
| native selfcheck | 548 | `powershell -ExecutionPolicy Bypass -File native\starsword_jvmti\selfcheck.ps1` |
| M0/M2/dump/check/jniops | 19/40/24/11/66 | `native\starsword_jvmti\selftest\run-*-selftest.ps1` |
| watchdog / verify / invariant | 92 / 77 / 153 | 同名 `run-*-selftest.ps1` |
| E6 字段写闸门 / 冗余触发 | 14 / 9 | `run-fieldwatch-selftest.ps1`、`run-ticktrigger-selftest.ps1` |
| E0 存在性 / E1 分型 / E5 客户端 | 36 / 36 / 19 | `javac` + `java` 直接跑 `tools/*Test.java` |

完整清单与真机验收项见 [`docs/handover-jvmti-native.md`](docs/handover-jvmti-native.md) §1 与
[`native/README.md`](native/README.md)。

## 已知限制（明确取舍）

1. **方法层是对抗性的，不是权威。** 外部反复 `redefineClasses` 时只能靠 watchdog 抢回；抢不回的
   窗口里，稳定的只剩数据层（权威存储、数据项代理、按值中和）。
2. **观测点在被调用方。** 若对手改的是调用点（`@Redirect` / `@INVOKE`）而不是被调用方，裁决会被绕过。
3. **强制复活不补偿已发生的副作用**（聊天消息、统计、任务状态等）。
4. **2.3.25–2.3.27 的移除修复只有编译 + 离线自测**，尚未实机复测；2.3.30 的 E5/E6 同样是离线验证。
5. **S9「目标 Boss 无限复制」仍未解**：源头已定位，停 tick 顺序待真机验证。

## 许可与声明

- 本模组许可为 **All Rights Reserved**（`gradle.properties` 的 `mod_license`）。仓库中的 MDK 模板部分
  另见 [`TEMPLATE_LICENSE.txt`](TEMPLATE_LICENSE.txt)。
- 仓库**不包含**任何第三方模组的反编译代码、真实目标指纹或私服运行数据；`native/` 与 `tools/` 只带
  中性示例与合成测试夹具。`tools/ref/avaritia/` 仅作为着色器思路参考，遵循其原始许可。
- 本地调研目录 `_research/`（对手拆解、实验记录）**不随仓库分发**；文档中出现的 `_research/...`
  路径是本机历史引用。
- 请只在你有权限的服务器/存档中使用本模组。

## 相关入口

- 下载与校验：[`dist/README.md`](dist/README.md)
- 工作区与可再生成文件：[`docs/workspace-map.md`](docs/workspace-map.md)
- 断根命令速查：[`docs/sever-commands.md`](docs/sever-commands.md)
