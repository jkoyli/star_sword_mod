# native/ —— JVMTI + native 通道（M0/M1/M2/M3/M4/M5 已验证，通用工具）

> 目标档案：[`_research/00-模组目标.md`](../_research/00-模组目标.md) §7 · 架构与运行手册：[`docs/jvmti-native.md`](../docs/jvmti-native.md)
> **交接文档（下一会话从这里开始）**：[`docs/handover-2.6.3.md`](../docs/handover-2.6.3.md)（2.3.30 旧交接已归档：[`docs/archive/handover-jvmti-native-2026-12-11.md`](../docs/archive/handover-jvmti-native-2026-12-11.md)）
> **设计原则：通用方法，不针对任何特定模组。** 实现/注释/默认值/本目录文档里不出现任何其他模组的类名、方法名、字节指纹；
> 要改什么由运行者通过**外部声明**（`targets` spec / `patchdir` / `retransform` / `sampleprefixes` /
> `jniops` 声明文件 / `watchdog`）提供。
> **状态**：M0/M1/M2 已在真机 Forge 服务端验证通过；**M3 早注入 + load 期真补丁已在真机完成方法层/行为层验收**
> （运行期 dump→patchdir→早注入 `patch.apply`→`checkclasses` 回读 + jniops 行为翻转）；
> **M3 完整行为级验收已在客户端完成**（C7：对抗实现关/开两种会话下 `hybrid`（native + Java 钩子）均工作、
> 进世界、0 crash；见 `_research/04-证据/logs/2026-12-09-客户端-C7-混合通道.md`）；
> **M4（jniops，含 wait-class/repeat）与 M5（watchdog + `patch.reapply` + redefine 覆盖路径）已通过离线端到端自测**；
> **M-E-a（类字节基线/检测/恢复）、M-E-b（结构/事件不变量检测）、M-E-c（结构 drift 自动恢复）均已通过离线端到端自测，
> 且 M-E-b/c 已在客户端实机正/反例验证**（协议 v0.4.0-e6，含 E6 字段写闸门/备份回灌/冗余触发）；
> **ext2/ext3 补丁集已实机收敛到 5 类/11 方法最小集**（mixin 剥离通道关闭，Entity 184,202 B）。
> **2.6.3 当前路线**：把第三档 `AdmissionHold` 接进 native CFLH、把 P4 判定层挂到真实 hook；
> 详见 [`docs/handover-2.6.3.md`](../docs/handover-2.6.3.md) §6/§9。旧 A1–A3 路线见归档交接
> [`docs/archive/handover-jvmti-native-2026-12-11.md`](../docs/archive/handover-jvmti-native-2026-12-11.md)。

三个目录，对应"送进去 / 进去后观测与改写 / 改什么"：

| 目录 | 是什么 | 本机验证 | 目标进程 |
| --- | --- | --- | --- |
| [`../tools/jvmti-attach/`](../tools/jvmti-attach/) | 进程外 attach 器（纯 JDK）：找 PID、可选等就绪标记、PID 跟随、`loadAgentPath`/`loadAgentLibrary`、java agent 回退、独立日志、`--watch` 崩溃回退、**`--supervise` 注入后监护换 PID 重附**、**`--marker-optional/--marker-wait` 超时仍注入**、退出码 | ✅ `ATTACH SELFTEST OK`（**145 项**，含 `--watch` died→7、`--supervise` giveup→8） | 同 |
| [`starsword_jvmti/`](starsword_jvmti/) | 原生 JVMTI agent（C）：入口/能力位、`ClassFileLoadHook` 探针 + `patchdir` 应用 + `dumpdir` 运行期字节导出 + `checkclasses` 加载后字节回读 + **`jniops` JNI 现场读写（含 repeat）** + **`watchdog` 防覆盖/`patch.reapply`** + **`baselinedir`/`verify` 基线完整性检测 + `restore` 恢复（M-E-a）** + **`invariants`/`invariantms` 结构/事件不变量周期检测（M-E-b）+ restore 列自动恢复（M-E-c）** + **E6 字段写闸门/备份回灌/冗余触发（`fieldwatch`/`fieldbackup`/`tick*`）**、`GetLoadedClasses`、retransform/GetBytecodes | ✅ DLL 已构建（**213,445 B / 0.4.0-e6**）；✅ 普通 JDK JVM 真实 attach + M0/M2/dump/check/jniops/watchdog/verify/invariant/fieldwatch/ticktrigger 联调全过；`SS_JYMTI SELFCHECK OK`（**548 项**） | ✅ **真机 Forge 服务端已验证**（M0/M1/M2），客户端 C7 完整行为验收通过（见 `docs/jvmti-native.md` §5.0） |
| [`patch/`](patch/) | 指纹 + 离线补丁字节生成（纯 JDK）：jar 或**松散 class 目录**输入、类/方法 SHA-256、布尔/整型方法改常量、`void`/`null`/`identity` kind、manifest/verify、`diff` 对比两份字节 | ✅ `PATCH SELFTEST OK`（**1935 项**，纯合成类；不依赖任何第三方 jar） | 同（产出即原生 agent 的 `patchdir=` 输入） |
| [`selftest/`](selftest/) | 通用 e2e 夹具：合成类 + spec + `make-fixture.ps1`（生成 patchdir / before / after / expected） | ✅ `FIXTURE OK` | 同 |

## 一键回归（本机可跑，全部 exit 0）

```powershell
cmd /c tools\jvmti-attach\build.cmd                                                        # ATTACH SELFTEST OK（145 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\patch\selftest.ps1              # PATCH SELFTEST OK（1935 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selfcheck.ps1   # SS_JYMTI SELFCHECK OK（548 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-m0-selftest.ps1     # M0（19 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-m2-selftest.ps1     # M2（40 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-dump-selftest.ps1   # DUMP（24 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-check-selftest.ps1  # CHECK（11 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-jniops-selftest.ps1 # JNIOPS（66 项）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-watchdog-selftest.ps1 # WATCHDOG（92 项，5 用例）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-verify-selftest.ps1  # M-E（77 项，4 用例）
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-invariant-selftest.ps1 # M-E-b/c（153 项，11 用例）
# WATCHDOG / VERIFY 也可用 -Injection startup（-agentpath/-javaagent，不依赖跨进程 attach）
```

> `build.ps1` 在部分策略下会被"未签名脚本"拦（与脚本无关）；统一用 `build.cmd`（内部 `-ExecutionPolicy Bypass`）。

原生库构建（本机工具链已装好，免安装）：

```powershell
# MinGW 路线（本机；build-win.ps1 是 MSVC-only，找不到 cl.exe 会 exit 2，不代表没有工具链）
powershell -NoProfile -ExecutionPolicy Bypass -File "%LOCALAPPDATA%\native-toolchain\build-jvmti.ps1" ^
  -BuildDir "<repo>\native\starsword_jvmti\build-snap"
# → native\starsword_jvmti\build-snap\starsword_jvmti.dll
# 校验：字符串里应能找到 applydump / applydumppoll / applydump.request（2026-12-12 起的 build-snap）
```

> `build-win.ps1` 只走 MSVC，找不到 `cl.exe` 会以 exit 2 结束；本机请用上面的 MinGW 脚本。
> 重建 `build-snap` 是任务 0（applied 取证 / L2 回滚）的前置：旧 DLL 不认 `applydump`。

最近一次集成记录：[`build-integration-check.txt`](build-integration-check.txt)。

## 三件套如何串起来（M0 → M2）

```
tools/jvmti-attach  --lib <starsword_jvmti.dll> --lib-options "log=...,patchdir=<patch out>,sampleprefixes=<前缀>"
        │
        ▼
native/starsword_jvmti  （ClassFileLoadHook 常驻；按 manifest 的原字节 SHA-256 命中才替换）
        ▲
        │ patchdir（manifest.tsv + classes/*.class + fingerprints.json）
native/patch  （运行者提供 target spec → 生成补丁字节；仓库只带中性示例，不内置任何真实目标）
```

- `patchDir` 契约：`manifest.tsv`（无表头，4 列 TAB：`internalName / origClassSha256Hex / patchedClassSha256Hex / methodCount`）+ `classes/<点号内部名>.class` + `fingerprints.json`。
- 匹配判据 = **内部类名 + 收到字节的 SHA-256 == manifest 的 orig 值**；不符则拒绝替换并记 `patch.reject`（只改内存，不改目标 jar）。
- 目标 spec 是**运行者本地文件**（示例见 `patch/targets.example.tsv`，中性占位）：仓库不携带任何真实模组的类/方法/指纹。

## M0 验收（本机已实测，真实目标进程再验一次）

```powershell
# 1) 构建 DLL（见上）
# 2) 启动目标游戏/服（不要带 -agentpath/-agentlib/-javaagent）
# 3) attach（无 marker 立即注入；目标会重启时加 --marker 与 --max-restarts）
<JDK17>\bin\java -cp tools\jvmti-attach\build starsword.attach.StarSwordAttach ^
  --match <进程名子串> --lib <绝对路径>\starsword_jvmti.dll ^
  --lib-options "log=starsword_jvmti.log,sampleprefixes=<你的采样前缀>.,maxPerClass=3"
# 4) 目标 JVM 侧 starsword_jvmti.log 应出现：
#   agent.start → agent.getenv ok=1 → caps.result → event.callbacks → agent.ready
#   → classes.summary（总数 + 你配置的前缀计数）→ hook.callback（seq/name/len/sha256）
# 注：被采样类必须在 hook 注册之后加载才会产生 hook.callback。
```

## 已知限制（M0 阶段）

1. **retransform 路径的指纹语义**（本机实测）：JVMTI `RetransformClasses` 触发的 `ClassFileLoadHook` 收到的是"当前类定义的重构字节"，其 SHA-256 与磁盘原文件不同。因此 patchDir 的 `origClassSha256Hex` 只对 **load 路径**可靠；retransform 路径会**安全拒绝**（`patch.reject`）而不是误替换。要覆盖 retransform，spec 的 orig 指纹需按目标 JVM 重构字节生成（运行者责任）。
2. 生产/客户端环境仍需实测：hook 相对顺序、与其它 transformer 的叠加、长时间稳定性。
3. `can_generate_all_class_hook_events` 运行期 attach 时一般能拿到；拿不到则只有 retransform 触发的 hook（agent 记 `caps.degraded`，不静默）。
4. `can_get_loaded_classes` 不是 JVMTI 能力位（`GetLoadedClasses` 无需能力）。
5. Windows 上 `loadAgentLibrary(绝对路径)` 会失败（与 DLL 依赖无关）；**绝对路径走 `loadAgentPath`**，attach 器已按此实现并回退（日志标 `mode=path|library`）。
6. 补丁仅支持"返回常量"（boolean/int），Code 子属性（行号/局部变量表）会清空（语义不变，调试信息退化）；版本漂移由 spec/manifest 的 SHA-256 双匹配拒绝。
7. attach 器同机多 JVM 时自动发现可能歧义，生产请显式 `--pid` 或更窄的 `--match`。
8. 工具链与本工具都**不携带任何真实目标**：spec、baseline、patchdir 均由运行者本地生成与保管（`native/` 下只有中性示例与合成测试夹具）。
9. **⑩ attachguard 的能力边界**（默认 `audit`，只审计不拒绝）：只 hook
   `instrument.dll!Agent_OnAttach`（= 运行期 Java agent jar）。运行期 **native 库**
   （`loadAgentPath`/`loadAgentLibrary`）由 AttachListener 直接对目标 DLL 调
   `Agent_OnAttach`，**不经过**这个入口；**进程注入也挡不了**。详见
   [`starsword_jvmti/README.md`](starsword_jvmti/README.md) 的"⑩ attachguard"一节。
10. `native/minhook` 是 vendored 依赖（MinHook v1.3.4，只读、不改源码）：只借它的
    trampoline 构建能力；它的启用/禁用/删除 hook API 会暂停全进程线程，本仓库**不调用**。
