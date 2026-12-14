# 文档索引

> 更新：2026-12-14 · 当前版本：**2.6.3**（`gradle.properties` 的 `mod_version`）
> 约定：**新会话先读「入口」**；`archive/` 只读；文档里写死的数字（版本/大小/项数）以代码与 `gradle.properties` 为准。

## 1. 入口（先读）

| 文档 | 用途 | 适用版本 | 状态 |
| --- | --- | --- | --- |
| [`handover-jvmti-native.md`](handover-jvmti-native.md) | **当前主线交接**：JVMTI/native 三件套、Phase 2 分发、M-E、防移除 E0–E6/E5、下一步 | 2.3.30 | ✅ 当前（2026-12-11） |
| [`workspace-map.md`](workspace-map.md) | 工作区导览：目录职责、可删/不可删、构建发包、整理记录 | — | ✅ 当前（2026-12-11） |

## 2. 架构与运行手册

| 文档 | 用途 | 适用版本 | 状态 |
| --- | --- | --- | --- |
| [`jvmti-native.md`](jvmti-native.md) | JVMTI + native 三件套的架构、契约、自测与真机验收 | 2.3.30 | ✅ 当前（2026-12-11 同步） |
| [`boot-timing.md`](boot-timing.md) | **启动时序与一劳永逸**：进场层、JVMTI 链序、对手反制、四件套、四态、链尾判据 | 2.5.0（2026-12-14） | ✅ 当前 |
| [`policy.md`](policy.md) | **策略与开关总表**：25 项、优先级/强制回落、200ms 热加载、targets/trust、双击编辑器 | 2.6.3（2026-12-14） | ✅ 当前 |
| [`e6-env-premain-deployment.md`](e6-env-premain-deployment.md) | `JAVA_TOOL_OPTIONS` env premain 部署（Phase 2 分发路线） | 2.3.30 | ✅ 当前 |
| [`sever-commands.md`](sever-commands.md) | 断根（RootSever）指令 / 开关速查 + 验收流程 | 2.3.27 起（含 2.3.30） | ✅ 当前 |
| [`dispatch.md`](dispatch.md) | 管理员定向处置（dispatch）：点名/确认门、hollow、native CFLH、容器交换与边界 | 2.4.0（2026-12-13） | ✅ 当前 |
| [`antidisarm-store.md`](antidisarm-store.md) | 防缴械 E 段：自有存储（去 NBT）、槽 0 直写、取消 drop 源、迁移与离线验收 | 2.4.1 之后（2026-12-14） | ✅ 当前（未真机） |
| [`../native/README.md`](../native/README.md) | native/ 三件套总览与一键回归 | 2.3.30 | ✅ 当前 |

## 3. 主题说明

| 文档 | 用途 | 适用版本 | 状态 |
| --- | --- | --- | --- |
| [`health-defense.md`](health-defense.md) | 血量接管 + 死亡语义解耦的分层实现（读/写/发包/存档） | 2.3.30 | ✅ 当前（含 native 通道入口） |
| [`exitblock-takeover.md`](exitblock-takeover.md) | `exitblock=block` 的关停接管 vs 放行语义、窗口关闭路径的期望行为、fail-open | 2.3.30（2026-12-13） | ✅ 当前 |
| [`l3-decision.md`](l3-decision.md) | **L3 不实现（C）**：原版字节不可得的实验证据、真实 redefine 试写、替代组合（L2 + S3′ + attachguard） | 2.3.30（2026-12-13） | ✅ 当前 |
| [`attack-handover.md`](attack-handover.md) | 攻击侧交接：代码地图、调用链、开关总表、硬契约、已知缺陷 | 2.3.18 起滚更至 2.3.30 | ✅ 当前 |
| [`defense-worklog.md`](defense-worklog.md) | 防御侧改动台账（注入自检→权威血量→死亡语义→防移除 E0–E6） | 2.1.0 → 2.3.30 | ✅ 当前 |
| [`attack-switch-fixes.md`](attack-switch-fixes.md) | 攻击开关「组合互相打架」的逐条修法 | 2.3.12 → 2.3.18（含 2.3.25 修订） | ✅ 参考 |
| [`mechanic-panel.md`](mechanic-panel.md) | 机制面板（游戏内）+ 独立 Swing 编辑器 + 网络协议 | 2.3.30（35 项） | ✅ 参考 |
| [`fx-visual.md`](fx-visual.md) | 剑贴图星空、tooltip 黑洞、彩色闪电 | 2.3.30 | ✅ 参考 |
| [`multiplayer-fix-notes.md`](multiplayer-fix-notes.md) | 联机正确性 P0/P1/P2 修复记录与复测点 | 2.2.15+（2026-11） | ✅ 参考 |
| [`client-evidence-checklist.md`](client-evidence-checklist.md) | 客户端被压制时的日志采集清单与判定表 | 2.3.30（2.9.6 为历史并行线） | ✅ 参考 |
| [`design-notes.md`](design-notes.md) | 实现说明（原根 README 正文）：日志、注入自检、血量/死亡、出站过滤、agent 细节、离线验证 | 2.3.30 | ✅ 参考（原 README 拆分） |

## 4. 归档（只读存证）

| 文档 | 内容 | 归档原因 |
| --- | --- | --- |
| [`archive/`](archive/README.md) | 历史交接全文、旧版交接、计划评审、借鉴取舍 | 已被后续版本取代 |

## 5. 维护约定

1. 每份文档头部保留一行 **适用版本 / 最后核对日期**；跨版本时在正文标注「2.3.x 起」。
2. 已被推翻的结论**就地改写**；整篇过时的文档移入 `archive/` 并在文首加一行「已归档 + 当前指向」。
3. 项数、包数、开关数这类数字尽量写成「见 `MechanicRegistry` / `ModMessages`」，避免写死。
4. 改动文档后跑一下 `git status` 与相对链接自检（`[](#L)` 行号锚点不要写，方法名锚点更稳）。

## 6. 关于本仓库不包含的内容

- **`_research/`**：本机调研目录（对手模组拆解、实验记录、证据 dump），含第三方反编译代码，
  **不随仓库分发**。文档里出现的 `_research/...` 路径是历史引用，读者不必也不应能找到它。
- **真实目标指纹 / 私服数据**：`native/` 与 `tools/` 的实现不点名任何对手，只带中性示例与合成测试夹具；
  运行者自己的 spec、patchdir、baseline 需在本地生成。
- **本机测试环境**：文档中的 `<test-env-dir>`、`<server-dir>`、`<client-dir>`、`%APPDATA%` 等均为示例路径，按自己的环境替换即可。`tools/mc-*.ps1` 是作者本地的验收脚本，里面的默认路径同样是示例。

- [learn.md](learn.md)：第三档准入制（向量/白名单/限流/撤销/误伤）。
- [echoes-adopted.md](echoes-adopted.md)：P4 拦截面 S/A/B 三态对照（E1–E7）。
| [`handover-2.6.3.md`](handover-2.6.3.md) | 交接文档：现状、构建命令、5 个坑、未完成缺口、下一步 | 2.6.3（2026-12-14） | ✅ |
