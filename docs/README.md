# 文档索引

> 更新：2026-12-16 · 当前版本：**2.6.3**（`gradle.properties` 的 `mod_version`）
> 约定：**新会话先读「入口」**；`archive/` 只读；文档里写死的数字（版本/大小/项数）以代码与 `gradle.properties` 为准。
> 状态口径：`✅ 当前` = 已按 2.6.3 核对；`✅ 参考` = 主体仍适用，但基线版本较早，具体数字以当前入口为准。

## 1. 入口（先读）

| 文档 | 用途 | 适用版本 | 状态 |
| --- | --- | --- | --- |
| [`handover-2.6.3.md`](handover-2.6.3.md) | **当前主线交接**：现状、构建与验收、5 个坑、未完成缺口、下一步 | 2.6.3（2026-12-14） | ✅ 当前 |
| [`workspace-map.md`](workspace-map.md) | 工作区导览：目录职责、可删/不可删、构建发包、整理记录 | 2.6.3（2026-12-14） | ✅ 当前 |
| [`code-index.md`](code-index.md) | 逐文件用途索引（自动生成）：先 grep 关键词定位，再读命中文件；勿整读 | 自动生成（每次重建） | ✅ 当前 |

## 2. 架构与运行手册

| 文档 | 用途 | 适用版本 | 状态 |
| --- | --- | --- | --- |
| [`jvmti-native.md`](jvmti-native.md) | JVMTI + native 三件套的架构、契约、自测与真机验收 | 2.3.30 基线（2.6.3 核对） | ✅ 参考 |
| [`boot-timing.md`](boot-timing.md) | **启动时序与一劳永逸**：进场层、JVMTI 链序、对手反制、四件套、四态、链尾判据 | 2.6.3（基线 2.5.0） | ✅ 当前 |
| [`policy.md`](policy.md) | **策略与开关总表**：25 项、优先级/强制回落、200ms 热加载、targets/trust、编辑器 | 2.6.3（2026-12-14） | ✅ 当前 |
| [`learn.md`](learn.md) | 第三档准入制：向量/白名单/限流/撤销/误伤 | 2.6.3（2.6.0 引入） | ✅ 当前 |
| [`echoes-adopted.md`](echoes-adopted.md) | P4 拦截面 S/A/B 三态对照（E1–E7 自我豁免） | 2.6.3（2.6.0 引入） | ✅ 当前 |
| [`e6-env-premain-deployment.md`](e6-env-premain-deployment.md) | `JAVA_TOOL_OPTIONS` env premain 部署（Phase 2 分发路线） | 2.3.30 基线（2.6.3 核对） | ✅ 参考 |
| [`sever-commands.md`](sever-commands.md) | 断根（RootSever）指令 / 开关速查 + 验收流程 | 2.3.27 起（2.6.3 核对） | ✅ 当前 |
| [`dispatch.md`](dispatch.md) | 管理员定向处置（dispatch）：点名/确认门、hollow、native CFLH、容器交换与边界 | 2.4.0 起（2.6.3 核对） | ✅ 当前 |
| [`antidisarm-store.md`](antidisarm-store.md) | 防缴械 E 段：自有存储（去 NBT）、槽 0 直写、取消 drop 源、迁移与离线验收 | 2.4.1 之后（2026-12-14） | ✅ 当前（未真机） |
| [`startup-integrity.md`](startup-integrity.md) | 启动完整性 / 信任锚点（⓪）与 `trust.jsonl` | 2.3.30 起（2.6.3 核对） | ✅ 当前 |
| [`watchdog.md`](watchdog.md) | 进程外看门狗：心跳、巡检、动作分级、restart 风险 | 2.5.0 及以后（2.6.3 核对） | ✅ 当前 |
| [`../native/README.md`](../native/README.md) | native/ 三件套总览与一键回归 | 2.3.30 基线（2.6.3 核对） | ✅ 参考 |

## 3. 主题说明

| 文档 | 用途 | 适用版本 | 状态 |
| --- | --- | --- | --- |
| [`health-defense.md`](health-defense.md) | 血量接管 + 死亡语义解耦的分层实现；假死屏判据矩阵 | 2.6.3（基线 2.3.30） | ✅ 当前 |
| [`player-identity-guard.md`](player-identity-guard.md) | 玩家对象身份守卫（固定开启、无档位；实际类/SynchedEntityData 观察 + 偏离即恢复 managed）；native CFLH `selfheal` 原型 | 2.6.3 工作树（身份守卫固定开启；selfheal 默认关） | ✅ 当前（原型，未真机） |
| [`exitblock-takeover.md`](exitblock-takeover.md) | `exitblock=block` 的关停接管 vs 放行语义、窗口关闭路径、fail-open | 2.3.30 起（2.6.3 核对） | ✅ 当前 |
| [`l3-decision.md`](l3-decision.md) | **L3 不实现（C）**：原版字节不可得的证据、真实 redefine 试写、替代组合 | 2.3.30 起（2.6.3 核对） | ✅ 当前 |
| [`attack-handover.md`](attack-handover.md) | 攻击侧：代码地图、调用链、开关总表、硬契约、已知缺陷 | 2.3.30 基线（2.6.3 核对） | ✅ 参考 |
| [`sever-explainer.md`](sever-explainer.md) | 断根（清引用）实现讲解：对象图/静态根 BFS、容器手术、Unsafe 写、rootclass 兜底、与实体移除的分工、常见误解 | 2.6.3（2026-12-18 核对） | ✅ 当前 |
| [`defense-worklog.md`](defense-worklog.md) | 防御侧改动台账（注入自检→权威血量→死亡语义→防移除 E0–E6→防缴械 E 段） | 2.1.0 → 2.4.1 | ✅ 参考 |
| [`mechanic-panel.md`](mechanic-panel.md) | 机制面板（游戏内 38 项）+ 独立 Swing 编辑器 + 控制面与网络协议 | 2.6.3（38 项） | ✅ 当前 |
| [`attack-switch-fixes.md`](attack-switch-fixes.md) | 攻击开关「组合互相打架」的逐条修法 | 2.3.12 → 2.3.18（含 2.3.25 修订） | ✅ 参考 |
| [`fx-visual.md`](fx-visual.md) | 剑贴图星空、tooltip 黑洞、彩色闪电 | 2.3.30 基线（2.6.3 核对） | ✅ 参考 |
| [`multiplayer-fix-notes.md`](multiplayer-fix-notes.md) | 联机正确性 P0/P1/P2 修复记录与复测点 | 2.2.15+（2026-11） | ✅ 参考 |
| [`client-evidence-checklist.md`](client-evidence-checklist.md) | 客户端被压制时的日志采集清单与判定表 | 2.3.30 起（2.6.3 核对） | ✅ 参考 |
| [`batch4.md`](batch4.md) | 批次 4：attachguard 窗口/companion 分发/启动诊断/F4-F7 接线/注入路径/状态字段/dispatch 条件/methodcancel stale | 2.6.3（2026-12-15） | ✅ 当前 |
| [`timing-adversary-verify.md`](timing-adversary-verify.md) | 批次 5：对 r300 对手的分段时机验证（静态进场清单、服务端/客户端时间线、默认拦截实测、native TLS 崩溃根因与修复、PASS/FAIL/SKIP、复现步骤） | 2.6.3（2026-12-16） | ✅ 当前 |
| [`pig2mod-2.8.3-attempt.md`](pig2mod-2.8.3-attempt.md) | pig2mod 1.20.1-2.8.3 尝试：专用服版本门/不激活；客户端检测到别的 ITS 模组后自重启+halt、压制我方 ITS 与 -D、白名单未复现 | 2.6.3（2026-12-16） | ✅ 当前 |
| [`pig2-default-restart-crash.md`](pig2-default-restart-crash.md) | **默认设置 pig2 重启与重启后 C2 崩溃**：复现矩阵、guard 未装（旧装配 + provider 顺序竞争）、JDK `Set.of` 随机序证据、hs_err 归因/对照、修复方案与 PASS/FAIL | 2.6.3（2026-12-16） | ✅ 当前 |
| [`early-entry-order-prep.md`](early-entry-order-prep.md) | 早进场顺序参考准备（给后续会话）：顺序实测、硬编码名称清单、模块名/clinit 通用防护实验计划、约束与验收 | 2.6.3（2026-12-16） | ✅ 当前 |
| [`design-notes.md`](design-notes.md) | 实现说明（原根 README 正文）：日志、注入自检、血量/死亡、出站过滤、agent 细节、离线验证 | 2.3.30 基线（2.6.3 核对） | ✅ 参考 |

## 4. 归档（只读存证）

| 文档 | 内容 | 归档原因 |
| --- | --- | --- |
| [`archive/`](archive/README.md) | 历史交接全文、旧版交接（含 2.3.30 的 `handover-jvmti-native-2026-12-11.md`）、计划评审、借鉴取舍 | 已被后续版本取代 |

## 5. 维护约定

1. 每份文档头部保留一行 **适用版本 / 最后核对日期**；跨版本时在正文标注「2.3.x 起」。
2. 已被推翻的结论**就地改写**；整篇过时的文档移入 `archive/` 并在文首加一行「已归档 + 当前指向」。
3. 项数、包数、开关数这类数字尽量写成「见 `MechanicRegistry` / `PolicyCatalog`」，避免写死。
4. 改动文档后跑一下 `git status` 与相对链接自检（`[](#L)` 行号锚点不要写，方法名锚点更稳）。

## 6. 关于本仓库不包含的内容

- **`_research/`**：本机调研目录（对手模组拆解、实验记录、证据 dump），含第三方反编译代码，
  **不随仓库分发**。文档里出现的 `_research/...` 路径是历史引用，读者不必也不应能找到它。
- **真实目标指纹 / 私服数据**：`native/` 与 `tools/` 的实现不点名任何对手，只带中性示例与合成测试夹具；
  运行者自己的 spec、patchdir、baseline 需在本地生成。
- **本机测试环境**：文档中的 `<test-env-dir>`、`<server-dir>`、`<client-dir>`、`%APPDATA%` 等均为示例路径，按自己的环境替换即可。`tools/mc-*.ps1` 是作者本地的验收脚本，里面的默认路径同样是示例。
