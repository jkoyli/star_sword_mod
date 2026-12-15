# 启动完整性与准入（⓪）运维说明

> 适用版本：2.3.30 起（2.6.3 核对） · 最后核对：2026-12-14
>
> 状态：**已落地（2026-12-12）**，默认 `observe`。本组件是 S3′ 的信任根，**自身不隔离、不拦截、
> 不改任何人的字节码**。S3′ 的可逆隔离已作为独立组件落地（默认 `dryrun`，见
> [`../agent/README.md`](../agent/README.md) 的 S3′ 一节）；它消费本组件的归属/allowlist/verdict。
>
> 权威设计：[`../_research/01-调研/05-攻击层级/共享契约保护-设计.md`](../_research/01-调研/05-攻击层级/共享契约保护-设计.md) §6.5 / §9。
> 代码位置：`agent/src/main/java/.../agent/{TrustAnchor,ModJarManifest,TransformerAttribution,StartupIntegrity,MetricsLog}.java`。

## 1. 它回答什么问题

1. 磁盘上到底有哪些 jar，SHA-256 是多少？（异步清单 + 缓存）
2. 本进程启动时已经存在哪些 transformer 实例，它们的 `CodeSource` 属于谁？
3. 启动时是否已有"未知来源"（可能污染 S3′ 基线）？
4. 运营 allowlist 是否覆盖了这些来源？
5. 为 dryrun→audit→enforce 转正积累哪些计数？

它**不**回答"某个模组是不是恶意"，也**不**执行隔离。分类只看 `CodeSource`/路径 + SHA-256，
不看第三方模组名字或包名。

## 2. 信任锚点 `trust.jsonl`

路径：`config/star_sword/trust.jsonl`（可用 `-Dstar_sword.trust.file=<path>` 覆盖）。

```json
{"path":"mods/example.jar","sha256":"<64 hex>","note":"reviewed","addedBy":"operator","addedAt":"2026-12-12","sig":null}
```

- 路径相对游戏/服务端工作目录，或绝对路径。
- `sha256` 必须是 64 个十六进制字符；路径命中但哈希不同 = `CHANGED` = 不信任。
- 文件缺失、读失败、**任意一行坏格式** = 整份锚点 `UNKNOWN`，**绝不部分信任**。
- 空模板（只有注释）是合法的"零信任条目"，不是"全信任"。
- **禁止 TOFU**：本组件从不自动追加条目。候选行由 `tools/trust-report.ps1` 打印，人工评审后粘贴。
- `sig` 是预留的可插拔签名扩展位；本版只解析/保留，**不验证**。

旧的 `config/star_sword/attachguard.allow` 或 `attachguard.allow=` 参数会被提示"已废弃，
请迁移到 trust.jsonl"，但**不读取、不自动合并**。

## 3. 判定与三档

| 档位 | 行为 |
| --- | --- |
| `observe`（默认） | 只记录，不拒绝；不洁净时状态显示 `s3: unavailable(unclean-start)` |
| `degrade` | 只记录（本任务没有需要额外降级的 L0/L1/L2 动作）；不洁净仍标记 S3′ 不可用 |
| `refuse` | **必须 opt-in**；只在启动期（premain）、不洁净、清单完成后抛出异常终止启动。不调用 `System.exit/halt` |

不洁净的唯一定义：**快照时已存在**的 `UNKNOWN` 来源。快照之后新增的 UNKNOWN 不算（归 S3′ 差分管）。
清单未完成前不得 `refuse`；归属快照不可用（Unsafe/权限失败）一律 `UNKNOWN` + fail-open。

> 实现边界：每个 `-javaagent` 是独立 JPLIS 环境，本环境的 `TransformerManager` 看不到更早
> agent 注册的 transformer。⓪ 因此额外只读 JVM 启动参数，把"我方之前启动的 `-javaagent`"
> 作为来源；仍按路径 + SHA-256 判 trust，不按类名。运行期 attach 的差分归 S3′。

## 4. 状态行

```text
启动完整性: 洁净（unknownAtSnapshot=0, manifest=done jars=13）
s3: mode=dryrun dryrun windows=0 max=2/h window=60s（默认 dryrun：只记录"将会隔离谁"，零补丁；enforce 需显式开启）
闭环指标: s3.isolation=0 s3.readd=0 s3.restore=0 s3.flapping=0 s3.effective=0 l2.rollback=0 l2.effective=0 reclaim.call=0（进程内计数器；不解析日志文件）
attachguard: block（...）; covers=java-agent + native loadAgentPath/loadAgentLibrary via getprocaddr(Agent_OnAttach); native-direct-call-not-covered; trusted=0
```

不洁净时：

```text
启动完整性: 不洁净启动（unknownAtSnapshot=1, mode=observe, baseline-may-be-polluted, L0/L1/L2=on）
s3: unavailable(unclean-start)（不洁净启动只影响 S3′；L0/L1/L2 照常）
```

`attachguard` 的 `trusted=` 是 `trust.jsonl` 的可用条目数；它**不是** native `attachguard.audit`
日志里的 `trusted=`（Phase A native 仍只按 `sskey` 判那个字段）。

## 5. 清单与缓存

- 扫描 `mods/*.jar`（含一层子目录），记录路径、size、mtime、SHA-256。
- 后台 daemon 线程；**不阻塞启动**。
- 缓存 `config/star_sword/manifest-cache.jsonl`，键 `(path,size,mtime)`。缓存只复用同一
  文件大小/时间戳的哈希；文件变了会重新算。缓存文件可安全删除。
- 日志：`manifest.pending` / `manifest.cache hit` / `manifest.error` / `manifest.done ...`。

## 6. 指标

追加到 `logs/star_sword/metrics.jsonl`（每行一个 JSON 对象），进程内计数器同时发布为
`star_sword.metrics.<name>` 系统属性供 `agent status` 读取，**不解析日志文件**。

固定指标：

| 指标 | 含义 | 来源 |
| --- | --- | --- |
| `s3.isolation` | S3′ 隔离次数 | `S3Quarantine` 成功 redefine 补丁 |
| `s3.readd` | S3′ re-add 兼容位（历史命名） | 保留，不再新增；还原用 `s3.restore` |
| `s3.restore` | S3′ 成功还原次数 | `S3Quarantine.restore` |
| `s3.flapping` | S3′ 抖动次数（触发退避） | `S3QuarantinePolicy.noteIsolated` |
| `s3.effective` | S3′ 覆盖解除的生效验证次数 | 补丁后 L0/tamper 复测为 0 |
| `l2.rollback` | L2 回滚执行次数 | agent 接收 L2 请求 |
| `l2.effective` | L2 写回成功次数 | agent 写回成功 |
| `reclaim.call` | reclaim helper 调用次数 | 每次 requestReclaim |

## 7. 只读运维报告

```powershell
powershell -ExecutionPolicy Bypass -File tools\trust-report.ps1 -Root C:\mcv\server
```

输出三张表：

1. 磁盘有 / `trust.jsonl` 无；
2. `trust.jsonl` 有 / 磁盘无或哈希变了；
3. agent 日志里的未知 transformer 来源（`attribution.unknown`）。

并打印候选 JSONL 行（stdout only）。**不会写 `trust.jsonl`，不会改配置，不会 attach JVM。**
锚点无效时退出码 `2`；有发现但锚点有效时退出码 `0`。

## 8. 回退

- 关判定：`-Dstar_sword.startupintegrity=observe`（默认）。
- 换锚点文件：`-Dstar_sword.trust.file=<path>`。
- 关清单：目前无独立开关；删除缓存只会让下次重新计算，不会禁用扫描。
- `refuse` 拿掉对应 `-Dstar_sword.startupintegrity=refuse` / `startupintegrity=refuse` 即回到 observe。
- 不要用"删除 trust.jsonl"来表达"全部信任"——那会变成全 `UNKNOWN`（observe，不是放行信任）。
