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
- 默认 `jvmtilock.mode=report`：只记 `jvmtilock.deny slot=… caller=… target=…`，不拒绝。
- `silent|error` 才拒绝；我方调用一律转发（E1–E6）。
- **代价：会影响其它 JVMTI 使用者；豁免只保我们自己。**
- 离线夹具：`tools/JvmtiLockTest.java`（47 槽 + 豁免 + report/error/silent/off）。

## 2. F2 服务表全量守卫（S6）

- **三态：照抄+自我豁免。**
- 剔除所有未授权 jar 的 ITS/LPS 条目；保留 E1–E7 与 FML/Mixin/AT。
- 每 5s 补回自己；被反复摘 ⇒ `seatguard.contested` + 退避 5s→15s→60s。
- 默认 `serviceGuard=report`，tier3/显式 enforce 才改表。
- 代码：`guard/ServiceTableGuard.java`。

## 3. F3 事件闸门（S4）

- **三态：照抄+自我豁免。**
- `ASMEventHandler.invoke` HEAD 按 handler 所属 jar 跳过未授权者；
  E1–E7 与注册事件无条件放行。
- 默认 `eventgate=report`；enforce 记 `eventgate.skip class=… event=…`。
- 代码：`guard/EventGate.java` + `mixin/ASMEventHandlerMixin.java`。

## 4. F4 Mixin handler 抹除（S5）

- **三态：照抄+扩展（按 0.1 的“平台类只改注入段”）。**
- 只清 owner ∈ 未授权 jar 的 `handler$`/`mixin$` 方法体；E1–E7 的 handler 逐字节不动；
  **平台原方法逐字节比对不变**（`tools/P4TransformTest.java` 有断言）。
- 默认 `mixinguard=report`（只统计）；enforce 才改。
- 代码：`guard/MixinHandlerEraser.java`。

## 5. F5 注入 API 守卫（A1/S2）

- **三态：照抄+自我豁免。**
- 覆盖 08 文档的 10 条注入 API + `instrument.dll!Agent_OnAttach` + `GetEnv`。
- 调用方 ∈ E5/E2 放行；未授权模块按 `report|deny`；未知模块 fail-open + `injectguard.unknown`。
- 默认 `injectguard=report`。
- 代码：`guard/InjectGuard.java`。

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
