# echoes 拦截面吸收对照（2.6.0）

> 适用版本：2.6.3（2.6.0 引入） · 最后核对：2026-12-14
>
> 参考：`_research/07-其他模组拆解分析/echoes-of-legend/08-拦截点清单与取舍.md`、
> `06-自愈与热注入.md`、`03-攻击复用.md`、`04-可借鉴清单.md`、`01-机制拆解.md`。
> 三态：**照抄** / **照抄+自我豁免** / **等效替代**。**没有“因风险不实现”这一档。**
> 所有能力默认保守、可配置、可一键关闭；唯一不可逆是 V1 已 hollow 的类。

## 0. 自我豁免表（P4-0）

唯一来源：`helper/selfexempt/SelfExempt.java`（native 同源常量在 `ss_types.h` 的
`SS_SELF_*` 注释表；任何新判据先过 E1–E7）。

| 编号 | 对象 | 判据 |
|---|---|---|
| E1 | 本 mod jar | 运行期 CodeSource 路径 + SHA |
| E2 | agent jar + 内嵌 DLL | 路径 + SHA + `META-INF/starsword/starsword_jvmti.dll` |
| E3 | 我方类 | 精确包前缀 `cn.autoforged.star_sword_mod_1785589476.` + 清册 |
| E4 | 我方线程 | 启动期登记 + `star-sword-` 前缀 |
| E5 | 我方模块路径 | DLL 名 `starsword_jvmti` / 解压根目录 |
| E6 | 平台 | 平台 loader + 非 `mods/` 路径 + MC/Forge/Mixin/ASM 前缀 |
| E7 | 准入范围 | 只对 `mods/` 下 jar；E1–E6 永远优先 |

## 1. F1 JVMTI 完整锁（S1）

- **三态：照抄+自我豁免。**
- 锁定会改变“类→字节”语义的 47 个槽（`guard/JvmtiLock.SENSITIVE_SLOTS`）：
  Redefine/Retransform/SetEventCallbacks/AddCapabilities/SetEventNotificationMode/
  GetBytecodes/GetConstantPool/GetClassMethods/GetClassFields/GetLoadedClasses/
  SetNativeMethodPrefix(es)/AddToBootstrapClassLoaderSearch/AddToSystemClassLoaderSearch 等。
- 默认 `jvmtilock.mode=error`（独立拦截基线，不随 mode 降级）：未豁免调用返回错误并记 `jvmtilock.deny slot=… caller=… target=…`；显式 override 可降为 report。
- `silent|error` 才拒绝；我方 native env/模块/线程与平台/未知调用转发（E1–E7，未知 fail-open）。
- **native 真实锁**：`ss_guardhooks.c` 把 47 槽函数表原子替换为 wrapper（`ss_hook.c` 负责写表与失败回滚）；`off` 不装锁，已有锁立即停用。
- `silent|error` 才拒绝；我方 native env/模块/线程与平台/未知调用转发（E1–E7，未知 fail-open）。：`ss_guardhooks.c` 把 47 槽函数表原子替换为 wrapper（`ss_hook.c` 负责写表与失败回滚）；`off` 不装锁，已有锁立即停用。
- **代价：会影响其它 JVMTI 使用者；豁免只保我们自己。**
- 离线夹具：`tools/JvmtiLockTest.java`（判定层）、`selftest/run-jvmtilock-selftest.ps1`（真实 native 47 槽 + 第二 env + 四态 + 我方 env + tier=3 解耦）。

## 2. F2 服务表全量守卫（S6）

- **三态：照抄+自我豁免。**
- 剔除所有未授权 jar 的 ITS/LPS 条目；保留 E1–E7 与 FML/Mixin/AT。
- 每 5s 补回自己；被反复摘 ⇒ `seatguard.contested` + 退避 5s→15s→60s。
- 默认 `serviceGuard=report`，tier3/显式 enforce 才改表。
- 代码：`guard/ServiceTableGuard.java`。

## 3. F3 事件闸门（S4）

- **三态：照抄+自我豁免。**
- 事件闸门按 handler 所属 jar 跳过未授权者；E1–E7 与注册事件无条件放行。
- 默认 `eventgate=report`；enforce 记 `eventgate.skip class=… event=…`。
- 代码：`guard/EventGate.java` + `guard/EventGateBridge.java`。**挂点变更（批次 3-1）**：
  `net.minecraftforge.eventbus` 在 Mixin 配置注册前已由启动层 `ModuleClassLoader` 加载
  （`FML found EventBus version` 早于 `Registering mixin config`），`@Mixin(ASMEventHandler.class)`
  不可达并持续 `MissingHandler: starSword$eventGate`；现改为在 `FMLLoadComplete` 用反射包装已注册
  `ASMEventHandler` 的 `handler` 字段，不修改监听器列表/对象身份，并由 2s 周期扫描覆盖后注册监听器。
  运行期以 `eventgate.hook kind=reflection-asmeventhandler-handler eventClasses=<n> wrapped=<n>` 验证。

## 4. F4 Mixin handler 抹除（S5）

- **三态：照抄+扩展（按 0.1 的“平台类只改注入段”）。**
- 只清 owner ∈ 未授权 jar 的 `handler$`/`mixin$` 方法体；E1–E7 的 handler 逐字节不动；
  **平台原方法逐字节比对不变**（`tools/P4TransformTest.java` 有断言）。
- 默认 `mixinguard=report`（只统计）；enforce 才改。
- 代码：`guard/MixinHandlerEraser.java`。

## 5. F5 注入 API 守卫（A1/S2）

- **三态：照抄+自我豁免。**
- 覆盖 08 文档的 10 条注入 API（QueueUserAPC/NtQueueApcThread/SetThreadContext/NtWriteVirtualMemory/NtProtectVirtualMemory/NtMapViewOfSection/RtlCreateUserThread/NtCreateThread/CreateRemoteThread/SetWinEventHook）+ `instrument.dll!Agent_OnAttach` + `jvm.dll!GetEnv`。
- **native 真实 hook**：`ss_guardhooks.c` 为 10 条 API + `JavaVM!GetEnv` 安装 detour；Agent_OnAttach 由 attachguard 的同一钩子调用 F5 判定；`injectguard` 是 hot（200ms policy 轮询）。
- 调用方 ∈ E1–E7 豁免；识别到的外来模块按 `report` 记录后放行 / `deny` 拒绝；未知调用方 fail-open + `injectguard.unknown`；E7 只对 mods/ 外来 Java 类/agent jar 生效。
- 默认 `injectguard=deny`（独立拦截基线，不随 mode 降级）；显式 override 可降为 report。状态输出 `injectguard mode=... native=installed|not-installed`。
- 代码：`guard/InjectGuard.java` + `native/starsword_jvmti/src/ss_guardhooks.c`；离线夹具 `selftest/run-injectguard-selftest.ps1`。
- **native 附加覆盖边界**：attachguard 通过 `GetProcAddress(...,"Agent_OnAttach")` 覆盖 native loadAgentPath/loadAgentLibrary 与 JNA 经该解析的第三方 DLL；不经过 GetProcAddress 的直接调用、启动期 `-agentpath` 不在覆盖内，状态 `covers=`/日志如实写明。

## 6. F6 其余

| 项 | 三态 | 实现 |
|---|---|---|
| A2 字段写保护 | 照抄+自我豁免 | `guard/FieldWriteGuard.java`：剥未授权对 IEventBus/RemovalReason 的 PUTFIELD，我方写放行 |
| A3 原生库守卫 | 等效替代 | `guard/LibGuard.java`：哈希黑名单 + 路径子树；我方 DLL 白名单；默认只拦名单 |
| B1 线程清理 | 等效替代 | `guard/ThreadGuard.java`：interrupt + 打空循环体；**不做 Thread.stop**；E4 永不碰 |
| B2 Instrumentation 句柄兜底 | 照抄 | `guard/InstrumentationFallback.java`：堆枚举找回；默认 report，enforce 才替换且验证归属 |
| B3 原生守护 | 照抄 | `guard/InstrumentationFallback.java`：200ms 重断言 F1/F5 的 hook/锁，只重装自己的 |

## 7. F7 渲染层守卫（GDI 等效）

- **三态：等效替代，不做白屏。**
- hook `SwapBuffers` 检测外来 overlay/hook；report 记录 / enforce 恢复原入口；**绝不清屏**。
- 默认 `renderguard=report`。
- 代码：`guard/RenderGuard.java`。

## 8. F8 注册表命令通道

- **三态：等效替代（不抄）。**
- 不用无鉴权注册表；等效 = nativecmd（PID 校验 + 原子写）+ 外部看门狗。
- 文档写清：“不是做不了，是它无鉴权会开后门”。

## 9. 与 P3 第三档的关系

P3 的 V1–V11 是**准入制**的批量执行器；F1–F8 是**常驻拦截面**。两者共用 E1–E7 与
“影响可控”三条：可观测、可撤销、可归因。P3 只对 `mods/` 未授权 jar；F1–F8 可作用于
平台类里“第三方注入的那一段”，但平台原方法体一个字节不动。

**F1/F5 与第三档解耦**：F1/F5 的安装状态、status、报告/拒绝计数和判定结果只由自身 E1–E7 与
`jvmtilock.mode`/`injectguard` 决定，不读取 `AdmissionWhitelist`、`pluginguard.tier` 或 W1/W2/W3；
切 tier=1/3、增删 W3 trust 不改变 F1/F5（`run-jvmtilock-selftest` 的 tier=3 用例与
`tools/WhitelistDecouplingTest.java`）。
