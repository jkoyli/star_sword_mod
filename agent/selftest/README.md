# agent/selftest（Java agent 自测）

两个自测脚本，全部用**合成中性夹具**（`premaintest.*`）+ 真实构建产物，不依赖任何第三方模组。

环境要求：

- JDK 17：默认 `C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot`（或 `JAVA_HOME`）；
- 构建走仓库根目录：`gradlew.bat :agent:jar -x createMinecraftArtifacts -I gradle\offline-pins.gradle`；
- patchdir 由 `native/patch/patchtool.ps1` 生成（首次会自动 `native/patch/build.ps1`）；
- `premain-nativeattach-selftest.ps1` 需要真实 `starsword_jvmti.dll` 与可 attach 的运行环境
  （本机工具链默认输出已在脚本内；可用 `-NativeDll` 覆盖）。

产物与临时夹具都落在 `agent/build/selftest/` 下（git-ignored），失败排查直接看该目录里的
`stdout.log` / `stderr.log` / `logs\starsword-agent.log` / `native.log` / `logs\premain-attacher.log`。

## premain-patch-selftest.ps1

验证 premain 的**加载期 patchdir 整类替换**（`mode=patch,patchdir=...`）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File agent\selftest\premain-patch-selftest.ps1
```

覆盖（59 项）：

- 构建 `:agent:jar`、编译夹具、`PatchTool patch+verify` 生成 patchdir；
- manifest 契约（4 列 / orig SHA / patched SHA / methodCount / classes 数量）；
- 子 JVM：正常命中 → `flag=false` + `patch.apply`；错 orig SHA → `patch.reject` 且 `flag=true`；
  patched 字节被篡改 → 该行 skip 且不替换；无 patchdir → `patch.disabled reason=noPatchDir`；
  坏 manifest → `reason=badManifest`；`mode=bridge,patchdir=...` 组合；无参数默认 bridge 回归。

输出：`SS PREMAIN PATCH SELFTEST OK (N checks)`，exit 0。

## premain-nativeattach-selftest.ps1

验证 premain 的 **native 早附加**（`nativeattach=auto`：premain 拉起 `Attacher` helper，把 native
JVMTI agent 载入本 JVM，再由 native 侧按 patchdir 在类加载期打补丁）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File agent\selftest\premain-nativeattach-selftest.ps1
# 覆盖 DLL / 复用已有 jar：
... -NativeDll C:\path\starsword_jvmti.dll -SkipBuild
```

覆盖（91 项 `-SkipBuild` / 92 项含构建，8 组子 JVM）：

| 场景 | 内容 |
| --- | --- |
| `config` | `<gameDir>/config/star_sword/agent.properties` 给 `native.lib` + `native.options`(log,patchdir) → native 附加、夹具在 native ready 后才加载目标类 → `patch.apply mode=load`、行为为补丁值 |
| `jar` | DLL 只在 `<gameDir>/mods/star_sword_mod-*.JAR` 内嵌资源里 → 提取到 `config/star_sword/premain/native/<sha12>/`，`mode=native` 下同样生效 |
| `explicit` | `nativeattach=<DLL 路径>` 显式定位 |
| `missing` | config 的 DLL 路径不存在 → `premain.native.disabled reason=libNotFound`，premain 正常结束、行为保持原值 |
| `none` | 完全不传 `nativeattach` → 0 条 `premain.native.*` 日志（旧行为不变） |
| `off` | `nativeattach=off` 显式关闭 |
| `env` | **真机形态回归**：`JAVA_TOOL_OPTIONS` 携带 `-javaagent:<jar>=nativeattach=auto` 启动子 JVM → 子 JVM 确实 `Picked up JAVA_TOOL_OPTIONS`；断言 helper 日志**无** `Picked up JAVA_TOOL_OPTIONS`、`premain.native.helperEnv javaToolOptions=cleared`、agent 日志里 `premain.native.start` **只有 1 条**（不递归）、start 的 pid == 子 JVM 自己打印的 pid、补丁在子 JVM 里生效（flag=false） |
| `retry` | 非法 DLL（假文件）→ helper 两次 attach 失败：`premain.native.retry attempt=1`、最终 `premain.native.failed ... attempt=2 attempts=2`，两份 helper 日志（`premain-attacher.log` / `.attempt2.log`），premain 正常结束、行为原值 |

关键断言除行为值外还包括：helper 在 `loaded via` 之前启动（`premain.native.start` 早于它）、
结果异步（`premain.native.spawned` 晚于它）、`attempt=1` 成功、helper 日志 `load OK channel=native`、
native 日志 `agent.start` / `patch.manifest.done entries=1` / `classes.summary ... specEntries=1` /
`patch.apply ... name=premaintest.Guard`。递归判定用 `premain.native.start` 的**日志文件**计数（不数
合并后的控制台文本，否则同一行会被算两次）。

DLL 缺失时脚本打印：

```
SS PREMAIN NATIVEATTACH SELFTEST SKIP (native dll not found: ...)
```

并 **exit 0**（如实 SKIP：没有 DLL 无法验证 native 路径）。

输出：`SS PREMAIN NATIVEATTACH SELFTEST OK (N checks)`，exit 0。

## 门禁建议

两个脚本都不需要 MC/客户端/测试服，可在普通开发机跑。若 CI/受限会话无法跨进程 attach，
`premain-nativeattach-selftest.ps1` 会因 helper attach 失败而 FAIL（不是 SKIP）——这属于环境限制，
失败输出里会带各自 helper 日志；此时用 `-NativeDll <不存在的路径>` 只能验证 SKIP 分支，不能当通过。

排查看这些文件（都在 `agent/build/selftest/premain-nativeattach/gamedir-<场景>/`）：

| 文件 | 内容 |
| --- | --- |
| `stdout.log` / `stderr.log` | 子 JVM 输出 |
| `logs\starsword-agent.log` | agent 日志（`premain.native.*`、`loaded via`） |
| `logs\premain-attacher.log` / `.attempt2.log` | helper 进程输出（`load OK channel=native` 或失败原因） |
| `native.log` | native agent 日志（`agent.start` / `patch.*` / `classes.summary`） |
