# 第三档准入制（learn / pluginguard.tier）

> 适用版本：2.6.3（2.6.0 引入） · 最后核对：2026-12-14
>
> 2.6.0 新增。默认 `pluginguard.tier=1`、`learn=auto`；**只有显式把 tier 改成 3 才会执行准入拦截**。
> 本页是后果、白名单、向量、限流、撤销与误伤的完整说明。

## 0. 一句话

第三档是**准入制**：`mods/` 下所有不在白名单里的 jar 都会被立即在内存中打空、拒绝后续接入、
摘除席位，并拦截其事件/注入/渲染入口——**包括你没有主动怀疑过的模组**。它不需要“证据”，
也不需要“归属判定”；判定只有一条：这个 jar 在不在白名单。

## 1. 四种状态

| 状态 | 触发 | 行为 |
|---|---|---|
| `off` | `tier < 3` 或 `learn=off` | 不扫描、不拦截、不摘席位 |
| `scan` | 仅审计（编辑器/诊断） | 只列候选，不写字节、不拒绝 |
| `enforced` | `tier=3` 且 `learn != off` | 按向量表执行 |
| `contested` | 复验失败/对手重注入 | 保留已成功的向量，退避后重试；`agent status` 照实显示 |

`agent status` 的 `admission:` 行同时显示 `state= / denied= / ratelimit= / held= / v1=`。

## 2. 白名单（W1/W2/W3，E1–E7 永远优先）

| 编号 | 判据 | 证据 |
|---|---|---|
| W1 | 平台 loader 且不在 `mods/` | ModLauncher / transform / mixin loader + 路径 |
| W2 | 本模组 / agent / DLL / 声明依赖 | `SelfExempt` 的 E1–E3、E5；运行期 CodeSource + SHA |
| W3 | `config/star_sword/trust.jsonl` | 路径精确匹配或 SHA-256 前缀（≥8 hex） |

`SelfExempt` 是**唯一来源**（`helper/selfexempt/SelfExempt.java`）：

- **E1** 本 mod jar；**E2** agent jar + 内嵌 DLL；**E3** 我方类（精确包前缀 + 标准字节清册）；
- **E4** 我方线程（启动期登记 + 线程名前缀）；**E5** 我方模块路径（DLL）；
- **E6** 平台（平台 loader + 非 `mods/` 路径）；
- **E7** 准入判定**只对 `mods/` 下 jar 生效**，E1–E6 永远优先。

**禁止按“类名前缀像不像”判定未授权。**未授权必须先拿到 jar 归属，再排除 E1–E7。

## 3. 向量表（顺序 = 执行顺序）

| 顺序 | 向量 | 动作 | 可回退方式 |
|---|---|---|---|
| 1 | V9 类加载/反射入口 | 标记并打空 Lookup/反射入口类 | 进程内反向/重启 |
| 2 | V8 调度循环体 | 打空 tick/调度方法体 | 重启（原始字节在 native 缓存） |
| 3 | V4 席位剔除 | 移除 ITS/LPS 条目 | 重新 addProvider / 重启 |
| 4 | V5 事件监听类 | 打空监听类方法 | 重启 |
| 5 | V1 全类 hollow | **含 `<clinit>`**，`keepclinit` 可配 | **不可逆**（本次进程内） |
| 6 | V2 attach 拒绝 | 把 SHA 放入拒绝集 | 移除 trust/拒绝集 |
| 7 | V3 CFT 隔离 | 隔离其 ClassFileTransformer | 重启 |
| 8 | V6 trap 屏/按键钩子 | 登记 trap 类并入口拦 | TTL/关开关 |
| 9 | V7 实体/容器入口 | 打空入口方法 | 重启 |
| 10 | V11 平台结构改写 | 只改第三方注入段/事件总线条目 | 反向登记/重启 |
| 11 | V10 原生仅记录 | 只记录，未做动作 | —— |

V1 的边界：**平台类只改“第三方注入进去的那一段”**（`handler$…`/字段写入/事件注册），
平台自己的方法体一个字节不动。V11 同样受“影响可控”三条约束：可观测、可撤销、可归因。

## 4. 扫描与限流

- 启动一次；之后每 60s；发现新 jar 立即补扫。
- 命中即同批执行全向量，记
  `admission.deny jar=… sha12=… reason=not-whitelisted vectors=…`。
- 之后该 jar 的新类在 CFLH 持续拒绝（`admission.hold`）。
- 每 60s 最多 3 个 jar；每会话最多 20 个。超限记 `admission.ratelimit`，**下一轮继续补打**。

## 5. 撤销

| 操作 | 效果 |
|---|---|
| 关 `learn` | 停止新的准入动作；已 hollow 的类不还原 |
| `tier` 改回 1/2 | 同上；`state` 回 `off` |
| 把 SHA 加入 `trust.jsonl` | 立即解除 V2–V9/V11；**V1 记 `v1=irreversible`** |
| `admission.revoke <sha>` | 同上，并写审计行 |
| 重启 | **完全恢复**（V1 也随进程结束消失） |

**唯一不可逆：V1 已 hollow 的类。**文档、日志、编辑器三处都必须明示。

## 6. 误伤边界

- 第三方优化模组、地图模组、UI 模组，只要不在 W1/W2/W3，都会被处理。
- 平台类自身方法体不动；但第三方注入段会被清掉。
- 只对本次进程生效；不改磁盘 jar、不改存档、不改注册表、不改启动器配置。
- 失败一律 fail-open 并记原因；单个向量失败不阻断后续向量。

## 7. 验收

`tools/AdmissionTest.java` 的 T1–T8 覆盖：未授权全向量、三种白名单零动作、平台类零动作、
trust 解除、限流、复验、全局停手、我方/平台负例。
