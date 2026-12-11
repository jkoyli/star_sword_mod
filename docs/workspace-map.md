# 工作区导览（workspace map）

> 更新：2026-12-11。这份文件只回答三件事：**每个目录是什么 / 哪些能放心删 / 发布包怎么出**。
> 源码与设计说明仍以 [`README.md`](../README.md)、[`docs/handover-jvmti-native.md`](handover-jvmti-native.md) 为准。

## 1. 顶层结构

| 目录 / 文件 | 是否入库 | 作用 |
| --- | --- | --- |
| `src/` | ✅ | 主模组源码。`src/main/java/cn/autoforged/star_sword_mod_1785589476/` 下 14 个顶层包：`hijack/authority`（权威血量）、`agent`、`mixin` + `mixinmon`（注入自检）、`sever`（断根）、`networking`、`entity`、`item`、`client/render`、`discovery`、`helper`、`event`、`datagen`、`util` |
| `src/main/resources/` | ✅ | `assets/`（lang、shaders、textures）、`data/`（damage_type、tags）、`META-INF/`（mods.toml 模板） |
| `src/generated/` | ⚠️ 本地产物 | 数据生成器输出（`resources/.cache`、模型 JSON），可重新 datagen |
| `agent/` | ✅ | Gradle 子项目，产出 `star_sword_agent.jar` 并嵌入主 jar；`selftest/` 是 premain/patch 的离线自测脚本 |
| `attacker/` | ✅ | 敌意 agent 测试夹具（验证看门狗能否抢回），**不嵌入发布包** |
| `mechanic-editor/` | ✅ | 独立 Swing 机制编辑器（仅 JDK 17，不依赖 MC/Forge），入口 `start-editor.bat` / `run-editor.ps1` |
| `native/` | ✅ | JVMTI + native 通道：`starsword_jvmti/`（C 源码 + selfcheck/selftest）、`patch/`（离线补丁生成）、`selftest/`（合成夹具） |
| `tools/` | ✅（`build/`、`ref/out/` 除外） | `jvmti-attach/`（进程外 attach 器，纯 JDK）、`preview/`（贴图/特效预览 PNG）、`ref/`（调色/烘焙脚本）、`original/`（原始贴图） |
| `docs/` | ✅ | 设计与交接文档；`docs/archive/` 放历史全文 |
| `dist/` | ✅ | **发布产物**：`star_sword_mod-<ver>.JAR` + `.sha256` 记录 + `README.md` 版本表 |
| `config/` | ✅ | 机制配置 JSON（`*_mechanics.json` / `.state.json`） |
| `gradle/` | ✅ | wrapper + `offline-pins.gradle`；`gradle/local-maven/` 被忽略（离线依赖本地仓） |
| `.github/workflows/` | ✅ | CI：`build.yml`（JDK 17 + Gradle build） |
| `build/`、`*/build/` | ❌ 忽略 | Gradle 编译/打包输出 |
| `.gradle/` | ❌ 忽略 | Gradle 构建缓存 |
| `run/` | ❌ 忽略 | `runClient`/`runServer` 的本地测试世界、mods、日志（约 31 MB） |
| `logs/` | ❌ 忽略 | 本机运行/测试日志 |
| `net/` | ❌ 忽略 | 本地反编译的 Minecraft 源码（Mojang 版权，不入库） |
| `_research/` | ❌ **完全不参与 git** | 本机调研笔记、方法、实验记录、证据、其它模组拆解。经 `.git/info/exclude` 整目录排除，`git add -A` 也带不上；索引见 [`_research/README.md`](../_research/README.md) |

## 2. 可以放心删（都能再生成）

| 路径 | 恢复方式 |
| --- | --- |
| `build/`、`agent/build/`、`attacker/build/`、`mechanic-editor/build/`、`tools/jvmti-attach/build/`、`native/*/build*/` | `.\build.ps1 --offline build`（或对应子项目自测脚本） |
| `run/` | 重新 `runClient` / `runServer`，会重建测试世界 |
| `logs/` | 直接删，下次运行重建 |
| `.gradle/` | 重新解析依赖；离线依赖仍在 `gradle/local-maven/`，不受影响 |
| 根目录 `*.log`（如 `hs_err_pid*.log`、`starsword-*.log`） | JVM 崩溃/JVMTI 运行日志，可删 |

## 3. 不要删

- `src/`、`agent/src/`、`native/*/src/`、`tools/jvmti-attach/src/` —— 源码本体。
- `dist/` —— 发布产物；git 里只有这几个 jar，删掉就得重新构建 + 重新发版。
- `gradle/local-maven/` —— `maven.neoforged.net` 不通时的离线依赖，删了要联网才能再构建。
- `_research/` —— 只有本机这一份，**不在 git 里**，删了找不回。
- `docs/` —— 交接与设计记录，尤其 `docs/handover-jvmti-native.md`。

## 4. 构建与发包

```powershell
# 开发包（小写 .jar）：build/libs/star_sword_mod-<ver>.jar
.\build.ps1 clean build
.\build.ps1 --offline build          # 依赖已缓存时，几秒完成

# 发布包（大写 .JAR + 内嵌 DLL + sha256 记录）
.\gradlew distJar -PssNativeLib=native\starsword_jvmti\build-e6\starsword_jvmti.dll
```

- 版本号只改 `gradle.properties` 的 `mod_version`（当前 `2.3.30`）。
- `distJar` 默认**要求 jar 内确实有 DLL**；确需无 DLL 的调试包时加 `-PssAllowNoNative=1`。
- 必须用 **JDK 17**：`build.ps1` 会自动探测并设置 `JAVA_HOME`，也可用环境变量 `STAR_SWORD_JDK17` 指定。
  仓库默认**不写死** `org.gradle.java.home`（保持可移植）；直接调用 `gradlew` 时请先设置 `JAVA_HOME`，
  或在 `gradle.properties` 里取消注释 `org.gradle.java.home`。
- 大写 `.JAR`（发布包）与小写 `.jar`（开发/生产包）是**刻意区分**，不是笔误，别互相改名。

**发版（正式下载走 GitHub Releases）**：改版本号 → 构建 `distJar` → 提交 → 打标签并推送：

```powershell
git tag v2.3.30
git push origin v2.3.30
```

`.github/workflows/release.yml` 会被 `v*` 标签触发，自动创建 GitHub Release 并上传
`dist/star_sword_mod-*.JAR` 与 `.sha256`。下载页：<https://github.com/jkoyli/star_sword_mod/releases>。

## 5. 版本与产物现状（2026-12-11）

- `gradle.properties`：`mod_version=2.3.30`。
- `dist/`：`2.3.27`、`2.3.28`、`2.3.30.JAR`（+ `2.3.30.sha256`）。
- `build/libs/`：整理后只保留 `star_sword_mod-2.3.30.jar`；历史开发包已清掉（需要旧版请从 `dist/` 取）。

## 6. 文档索引

> 完整分类（含适用版本、状态列）见 [`docs/README.md`](README.md)；下表只列常用入口。

| 文档 | 用途 |
| --- | --- |
| [`handover-jvmti-native.md`](handover-jvmti-native.md) | **当前主线交接入口**（JVMTI/native、防御线 §0.2、下一步） |
| [`attack-handover.md`](attack-handover.md) | 攻击侧（断根/移除）交接与代码地图 |
| [`defense-worklog.md`](defense-worklog.md) | 防御侧工作日志（§18/§19 对应 2.3.30） |
| [`jvmti-native.md`](jvmti-native.md) | JVMTI + native 通道架构与运行手册 |
| [`e6-env-premain-deployment.md`](e6-env-premain-deployment.md) | E6 环境变量 premain 分发路线 |
| [`sever-commands.md`](sever-commands.md) | 断根指令 / 开关速查 |
| [`health-defense.md`](health-defense.md)、[`attack-switch-fixes.md`](attack-switch-fixes.md)、[`fx-visual.md`](fx-visual.md)、[`mechanic-panel.md`](mechanic-panel.md)、[`multiplayer-fix-notes.md`](multiplayer-fix-notes.md)、[`client-evidence-checklist.md`](client-evidence-checklist.md) | 各专题说明 |
| [`archive/`](archive/README.md) | 历史交接全文、旧版交接、计划评审、借鉴取舍（只读，不再更新） |
| [`../_research/README.md`](../_research/README.md) | 本机调研目录索引（不入库） |

## 7. 整理记录（2026-12-11，保守清理）

已删除（均为可再生成或纯日志）：

- 根目录：`hs_err_pid12216.log`、`starsword-attach.log`、`starsword_jvmti.log`
- `logs/`：`debug.log`、`latest.log`、`syntaxcheck.txt`（均为 0 字节）
- `tools/jvmti-attach/build/selftest/`：20+ 次历史自测快照（约 5.6 MB）
- `tools/ref/__pycache__/`
- `build/libs/`：2.3.19–2.3.29 共 11 个历史 jar（约 22 MB）

保留：`build/`、`run/`、`.gradle/`、各子项目 `build/`、`_research/` 全部证据、`dist/` 全部发布包。

同步修正的过时文档：`README.md` 下载入口 → 2.3.30；`dist/README.md` 版本表与校验命令 → 2.3.30；
`docs/sever-commands.md` 的 `build/libs/...2.3.27.jar` 路径 → `dist/star_sword_mod-2.3.27.jar`。

**文档整理（同日第二批）**：`docs/` 重建索引（`docs/README.md` + `archive/README.md`），
4 份历史交接/评审/借鉴记录移入 `docs/archive/`，11 份现行文档就地更新过时结论（见各文档头部
「适用版本 / 最后核对」）。
