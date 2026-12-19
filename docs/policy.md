# 策略与开关总表（2.6.3）

> 适用版本：**2.6.3**（2.6.0 引入） · 默认姿态：**coexist（不做主动清除）**；独立基线固定为 `attachguard=block`、`jvmtilock.mode=error`、`injectguard=deny` · 最后核对：2026-12-15
>
> 本文的开关表由 `PolicyCatalog.markdownTable()` 生成；**代码里的唯一映射源**是
> `src/main/java/cn/autoforged/star_sword_mod_1785589476/policy/PolicyCatalog.java`。
> 编辑器、运行时解析、native 状态文件都读这一份，文档不得手写第二套默认值。

## 1. 文件与格式

策略 JSON 优先存放在模组所在目录（mods）的 `config/star_sword/policy.json`：

- 默认读取 `<mods>/config/star_sword/policy.json`（模组安装时即 `<gameDir>/mods/config/star_sword/policy.json`）；
  该文件存在时优先于旧路径。
- 不存在时回退到旧路径 `<gameDir>/config/star_sword/policy.json`。
- `policy.state.tsv` / `trust.jsonl` / 日志仍固定在 `<gameDir>/config/star_sword/` 与 `<gameDir>/logs/`。
- 显式 `-Dstar_sword.policy.dir=<dir>` 仍同时覆盖策略与状态目录（最高优先级）。

策略格式：

```json
{
  "version": 1,
  "mode": "coexist",
  "override": {
    "attachguard": "audit"
  },
  "pluginguardTargets": [],
  "updatedAt": "2026-12-14T01:00:00Z",
  "by": "PolicyEditor"
}
```

| 字段 | 含义 |
| --- | --- |
| `version` | 格式版本，当前 `1` |
| `mode` | `coexist` / `defend` / `purge` |
| `override` | 逐项覆盖；只允许总表里的 id 与档位值 |
| `pluginguardTargets` | `pluginguard=neutralize` 时点名的 jar SHA-256（64 hex） |
| `updatedAt` / `by` | 审计字段，运行时只展示，不参与判定 |

解析失败（坏 JSON、未知档位、非 64 hex）**不会崩溃**：
`PolicyStore` 回落到 `coexist` 默认文档，并在日志/`agent status` 里标注；原文件保持原样，
等待管理员修正或编辑器确认保存。`purge` 缺 targets 是例外：文档保留，`PolicyResolver`
把 mode 降为 coexist 并记 `policy.forced coexist`，编辑器保存仍拒绝。

## 2. 优先级与强制回落

```
override  >  mode 映射  >  代码默认
```

三条强制回落（写入 `PolicyResolver.forced`，日志 `policy.forced coexist`）：

1. `mode=purge` 但 `pluginguardTargets` 为空 ⇒ 降回 `coexist`；
2. `coexist` 下出现主动清除档 ⇒ 用 coexist 安全值：
   `pluginguard=report`、`seatguard=readd-own`、`deathtrap.counter=report`、
   `contractl2=dryrun`、`s3=dryrun`；
3. `pluginguard=neutralize`（无论来源）但没有 targets ⇒ 降为 `report`。

`selfguard=restore` **不在**上面的主动清除集合里：它是用户显式选择的“自保护写回”，
coexist 的映射值本身给的是保守的 `report`；显式 override 视为知情同意（见 §2.1）。

### 2.1 我们只提供能力，不替用户决策（同意模型）

`selfguard=restore`、`pluginguard=neutralize`、`seatguard=strip-foreign` 都可能影响其他
模组的**合法注入/服务**：

- `restore` 把关键类写回标准字节，可能顶掉别人对同一方法的正常注入；
- `neutralize` 需要先在 targets 点名 jar SHA-256，仍可能破坏该模组的其他功能；
- `strip-foreign` 摘除外来席位是**消耗战**（对方 5s 一轮，我们只能抢回），期间可能误伤
  同台服务的第三方模组。

所以三个开关的**代码默认全部是保守档**：`selfguard=report`、`pluginguard=report`、
`seatguard=readd-own`。默认只观察、只加回我方席位，不做任何清除/写回。

用户显式改档即视为**知情同意**：我们不替用户做决定，也不额外加二次确认弹窗。
编辑器保存时的那次确认只解释“只对本次进程生效、重启复位”的范围，不是决策替代。

我们只保证三件事：

1. **逐条日志（可追溯）**：每次加载/回落/恢复都写 `logs/star_sword_policy.log`，
   `agent status` 的 `recovery:` 行给出当前 `seat=`/`selfguard=`/`channels=`；
2. **可随时关闭**：hot 项（含 `selfguard`、`seatguard`）200ms 内生效，restart 项下次启动生效；
3. **重启即复位（只改内存，不改 jar）**：所有处置只作用于本次进程的字节码，不写
   `mods/*.jar`、不加锁、不改名。

建议路径：先 `selfguard=report` / `pluginguard=report` 看一段日志，确认真的是对手再升级；
看到 `contested` 就照实上报，不要读成 `ok`。

## 3. 开关总表（唯一映射源）

| id | 档位取值 | 代码默认 | 生效方式 | 风险 / 说明 |
|---|---|---|---|---|
| `policy.mode` | coexist / defend / purge | `coexist` | hot | 总档位：coexist 不做主动清除；defend 武装拦截；purge 主动清除点名目标（只对本次进程生效）。独立基线不随 mode 降级。 |
| `attachguard` | off / audit / log / block | `block` | restart | 拦截运行期 java agent 附加；并覆盖 native loadAgentPath/loadAgentLibrary/JNA 对 `Agent_OnAttach` 的 `GetProcAddress` 解析（audit 记录 / block 拒绝）。**独立基线，默认 block，coexist/defend/purge 都不得降级**；仅显式 override 或自检真正失败才降级，后者逐条日志。启动期 -javaagent/-agentpath、以及不经过 GetProcAddress 的直接调用不在覆盖内。策略值由启动期 `attachguard=` 与运行期 `policy.loaded` 真正接入 native；policy 缺失/损坏/解析失败按 block 处理；编辑器保存会同步 `policy.state.tsv`。 |
| `exitblock` | off / log / block | `log` | restart | 改写 System.exit/Runtime.halt 调用点；transformer 只在启动期注册，改档需重启。默认 log（开启但不 block）；block 仅显式 override；旧 `scan` 兼容为 `log` 并写 `policy.diff reason=deprecated-scan`。 |
| `pluginguard` | off / report / neutralize | `report` | restart | 关闭 mods/*.jar 里的抢跑者服务；neutralize 必须先在 targets 点名 SHA-256。 |
| `seatguard` | off / readd-own / strip-foreign | `readd-own` | hot | 服务席位策略：readd-own 只加回我方席位（默认，不动别人）；strip-foreign 摘外来（白名单 FML/Mixin/AT/自己），需显式 targets，是消耗战。 |
| `selfguard` | off / report / restore | `report` | hot | 关键类被改写时只记录（report）或写回标准字节（restore）；restore 可能顶掉其他模组的合法注入。 |
| `deathtrap.counter` | off / report / hollow | `report` | hot | 死亡陷阱计数与关屏：hollow 会把命中方法改成默认返回。 |
| `deathtrap.yield` | on / off | `off` | hot | 礼让死亡屏（on=关闭满 N 次后改提示屏；off=永不停止关闭，默认）。 |
| `contractl2` | off / dryrun / block | `dryrun` | hot | 共享契约 L2：dryrun 只写计划；block 才写回标准字节。 |
| `s3` | off / dryrun / audit / enforce | `dryrun` | hot | S3′ 可逆隔离：enforce 会改写/隔离被判定来源的类。 |
| `dispatch` | off / on | `off` | hot | 管理员定向处置命令面（默认关；只展示，不进普通开关 UI 的可编辑区）。 |
| `jvmtilock.mode` | off / report / silent / error | `error` | restart | JVMTI 47 槽全锁。**独立基线，默认 error，不随 mode 降级**；仅显式 override 可降为 report/silent/off。 |
| `injectguard` | report / deny | `deny` | hot | 注入 API 守卫。**独立基线，默认 deny，不随 mode 降级**；仅显式 override 可降为 report。未知模块 fail-open。 |

### 3.1 档位映射

| 开关 | coexist | defend | purge |
|---|---|---|---|
| `attachguard`（独立基线，不入映射） | block | block | block |
| `jvmtilock.mode`（独立基线，不入映射） | error | error | error |
| `injectguard`（独立基线，不入映射） | deny | deny | deny |
| `exitblock` | log | block | block |
| `pluginguard` | report | report | neutralize |
| `seatguard` | readd-own | readd-own | strip-foreign |
| `selfguard` | report | report | report |
| `deathtrap.counter` | report | report | hollow |
| `deathtrap.yield` | off | off | off |
| `contractl2` | dryrun | dryrun | block |
| `s3` | dryrun | dryrun | enforce |
| `dispatch` | off | off | off |

`attachguard` / `exitblock` / `pluginguard` 是 **restart**：它们依赖 native 武装或
transformer 注册时机，改文件只写盘，不改变本进程；编辑器会显示“已保存，重启后生效”。
其余是 **hot**：200ms 内重新解析并生效。

### 3.2 三个总档位（modeDocs）

**coexist**

- 做什么：不做主动清除；主动清除档会被强制回落。
- 会改哪些开关：exitblock=log、pluginguard=report、seatguard=readd-own、selfguard=report；独立基线 attachguard=block、jvmtilock.mode=error、injectguard=deny 不随 mode 变化。
- 适用场景：首次部署、尚未点名清除目标。
- 代价：被摘席位/被改写字节时不会自动抢回，只留证据。

**defend**

- 做什么：武装拦截退出调用，不主动清除目标。
- 会改哪些开关：exitblock=block；pluginguard 仍 report、selfguard 仍 report、seatguard 仍 readd-own；独立基线保持 attachguard=block、jvmtilock.mode=error、injectguard=deny。
- 适用场景：确认存在退出调用、但还不想清除目标。
- 代价：可能误伤合法的模组退出路径；restart 项需重启。

**purge**

- 做什么：按 pluginguardTargets 点名清除，并武装拦截。
- 会改哪些开关：pluginguard=neutralize、seatguard=strip-foreign、deathtrap.counter=hollow、contractl2=block、s3=enforce、exitblock=block；selfguard 仍 report；独立基线保持 attachguard=block、jvmtilock.mode=error、injectguard=deny。
- 适用场景：已定位对手 jar/SHA，并接受消耗战。
- 代价：会顶掉目标全部功能；只对本次进程生效；targets 为空时拒绝保存。

### 3.3 每个开关的档位说明（valueDocs）

#### `policy.mode`

作用范围：管总档位与 mode 映射；不管单个 override 的具体执行结果。

| 档位 | 说明 |
|---|---|
| `coexist` | 做什么：不做主动清除；主动清除档会被强制回落；独立基线仍保持 attachguard=block / jvmtilock.mode=error / injectguard=deny。什么时候用：首次部署、尚未点名清除目标。代价：被摘席位/被改写字节时不会自动抢回，只留证据。 |
| `defend` | 做什么：武装拦截（attachguard/exitblock=block），只挡不删。什么时候用：确认存在运行期注入/退出调用，但还不想清除目标。代价：可能误伤合法的 java agent 或模组退出路径。 |
| `purge` | 做什么：按 pluginguardTargets 点名清除，主动改写/隔离目标。什么时候用：已定位对手 jar/SHA，并接受消耗战。代价：会顶掉目标全部功能；只对本次进程生效；targets 为空时拒绝保存。 |

#### `attachguard`

作用范围：管运行期 java agent 入口（instrument.dll!Agent_OnAttach）；GetProcAddress 覆盖点安装成功时，native/Runtime 通过 `GetProcAddress(..., "Agent_OnAttach")` 解析 native agent 的路径（native `loadAgentPath`/`loadAgentLibrary`、JNA 通过 GetProcAddress 的直接调用）也纳入覆盖。不管启动期 `-javaagent`/`-agentpath`，也不保证其它不经过 GetProcAddress 的直接调用与进程注入；状态 `covers=` 如实显示实际覆盖（`java-agent+getprocaddr-agent-on-attach(loadAgentPath/loadAgentLibrary=covered);native-direct-call-not-covered` 或 `java-agent-only;...`）。

| 档位 | 说明 |
|---|---|
| `off` | 做什么：不装 hook，完全不管运行期 agent。什么时候用：与其它 agent 冲突、或明确放弃这层防护。代价：运行期 attach 完全不可见，等于放弃这层防护。 |
| `audit` | 做什么：装 hook，只记录谁在 attach，全部放行（显式 override 才用）。什么时候用：排查合法 agent 或临时降级。代价：没有拦截能力，只多一份日志。 |
| `log` | 做什么：识别外来来源并记录，但仍然放行；显式 override 才用。什么时候用：准备升级 block 前，先确认误伤范围。代价：仍然不阻止注入，日志量更大。 |
| `block` | 做什么：未登记来源直接拒绝（默认基线，不随 mode 降级，需要重启生效）。什么时候用：默认姿态；合法 agent 写进 trust.jsonl 或携带 sskey。代价：误伤时该 agent 会被拒；自检真正失败才降级 audit 并记日志。 |

**策略接线（2.6.3 起）与“默认 block”的保证**：

- **默认值不变**：`PolicyCatalog` 与 native `ss_options_defaults()` 的 attachguard 默认都是 `block`；`policy.json` 缺失、整文件损坏/校验失败、尚未加载、或有效值无法解析时，一律按 `block` 处理（**绝不把“policy 失败”当成 `off`**）。
- **编辑器保存**：在策略配置界面（`PolicyEditor` 开关总表把 `attachguard` 改成 `off|audit|log|block` 或“跟随档位”）保存时，除原子写 `policy.json` 外，还会用同一个 `PolicyResolver` 结果**同步原子写 `config/star_sword/policy.state.tsv`**（保留已有 `order.premain`/`pluginsSeen`，写入后回读校验），消除“JSON 已改、state 还是旧值”的窗口。
- **启动期**：`EntryEarlyAttach`（ITS/ITDS 预启动）与 `NativeChannel`（运行期 fallback）读取实际生效策略（`-Dstar_sword.policy.dir` > 存在的 `<mods>/config/star_sword/policy.json` 兼容 override > `<gameDir>/config/star_sword/policy.json`），把有效值作为 `attachguard=<值>`（附带 `attachguardsource=policy|default`）传给 native；下一次启动即生效，不依赖先启动一局刷新 `state.tsv`。
- **运行期**：native `ss_policy.c` 每次 `policy.loaded` 都把有效 attachguard 应用到当前守卫（`attachguard.mode.applied source=policy value=...`）。`off` 不装 hook（若已在场则直通不再判定/拦截）；`audit`/`log` 只记录不拒绝（ready-pending 窗口也不会拒绝外部 attach）；`block` 保持既有拒绝、sskey、trust、就绪文件提升语义。
- **最高优先**：命令行 `-Dstar_sword.attachguard=off`（panic）仍为最高优先，native 会记 `source=commandline` 且 policy 不能把它改回拦截。
- **可观测**：native `attachguard.status` 新增 `source=<policy|option|default|commandline>`；`logs/star_sword_guards.status` 的 `attachguard={mode=... source=...}` 同步展示档位与来源；`star_sword_jvmti.log` 的 `attachguard.mode.applied` / `attachguard.off` / `attachguard.pending.blocked` 可作为验收证据。

#### `exitblock`

作用范围：管启动 classpath 之外模组类的 System.exit/Runtime.halt 调用点；不管 JVM 内部/平台类，也不管非退出路径。

| 档位 | 说明 |
|---|---|
| `off` | 做什么：不扫描、不改写任何退出调用点。什么时候用：排查兼容性问题、或明确不需要这层防护。代价：对手可随时用 System.exit/Runtime.halt 结束进程。 |
| `log` | 做什么：把调用点改写到桥接，记录后照常执行原退出（默认）。什么时候用：需要证据、又不想改变退出行为。代价：字节已被改写，可能与其它 transformer 冲突。旧值 `scan` 兼容为 `log`。 |
| `block` | 做什么：改写调用点；关窗/退出路径接管关停，其它路径记录 WARN 后不执行（仅显式 override）。什么时候用：确认对手用退出调用打你、且接受接管关停。代价：可能阻止合法模组的退出流程；需要重启生效。 |

#### `pluginguard`

作用范围：管 mods/*.jar 里 META-INF/services 声明的抢跑者服务；不管普通模组功能，也不碰未点名的 jar。

| 档位 | 说明 |
|---|---|
| `off` | 做什么：不扫描 mods/*.jar 的抢跑者服务。什么时候用：排查启动冲突、或明确不需要。代价：抢跑者服务可继续进入 ModLauncher。 |
| `report` | 做什么：只报告哪些 jar 声明了 ITS/LPS 等抢跑者服务，不改字节（默认）。什么时候用：先建立“谁在抢跑”的清单。代价：不阻止任何服务注册。 |
| `neutralize` | 做什么：关闭 plugins 点名的 jar 里的抢跑者服务实现。什么时候用：已用 SHA-256 精确点名、确认是目标。代价：必须 targets 非空；可能连带破坏该 jar 的其它功能，只对本次进程生效。 |

#### `seatguard`

作用范围：管我方 ITS/LPS provider 席位是否还在；只加回/摘除自己的或显式 targets 的席位，不改别人的类与 jar。

| 档位 | 说明 |
|---|---|
| `off` | 做什么：不检查、不重加我方 ITS/LPS 席位。什么时候用：排查启动时序、或明确不需要。代价：席位被摘后不会自动恢复。 |
| `readd-own` | 做什么：每 5s 检查我方 ITS/LPS 席位，缺失时只把自己那条加回（默认）。什么时候用：绝大多数情况；只动自己，误伤面最小。代价：频繁被摘时进入 contested 退避（15s/60s/300s），仍有拉锯成本。 |
| `strip-foreign` | 做什么：在 readd-own 基础上，按显式 targets 摘除外来席位。什么时候用：确认某个外来 provider 在抢你的席位，并接受消耗战。代价：必须显式 targets；会改变别人的服务列表，是持续消耗战。 |

#### `selfguard`

作用范围：管我方关键类的标准字节是否被改写；不管别人类，也不管合法的基线更新窗口。

| 档位 | 说明 |
|---|---|
| `off` | 做什么：不检测我方关键类字节。什么时候用：排查兼容性、或明确不需要。代价：关键类被掏空/改写时完全不可见。 |
| `report` | 做什么：检测并逐条记录关键类字节变化，不改字节（默认）。什么时候用：先观察谁在改、改了什么。代价：只留证据，不自动恢复。 |
| `restore` | 做什么：检测到标准字节不一致时，用 Instrumentation.redefine 写回标准字节。什么时候用：确认关键类被对手改写、且接受写回。代价：可能顶掉其它模组的合法注入；连续失败会按 15s/60s/300s 退避。 |

#### `deathtrap.counter`

作用范围：管死亡陷阱计数、命中判断与关屏；不管血量/伤害/移除等其它层。

| 档位 | 说明 |
|---|---|
| `off` | 做什么：不统计死亡陷阱命中，也不接管关屏。什么时候用：排查关屏/死亡屏冲突。代价：不提供任何计数与处置。 |
| `report` | 做什么：统计命中并记录，只上报不改变方法（默认）。什么时候用：先确认死亡陷阱是否被触发。代价：不阻止陷阱，只留证据。 |
| `hollow` | 做什么：把命中的方法改成默认返回，并接管关屏。什么时候用：确认是恶意死亡陷阱、且接受方法被掏空。代价：会连带废掉该类所属模组的全部功能，只对本次进程生效。 |

#### `deathtrap.yield`

作用范围：管是否把死亡屏礼让给原生实现；不管计数与命中判定。

| 档位 | 说明 |
|---|---|
| `on` | 做什么：关闭满 N 次后改显示我方提示屏（旧礼让语义，显式 override 才用）。什么时候用：需要回滚到旧提示屏行为。代价：可能停止与对方抢屏。 |
| `off` | 做什么：永不停止关闭假死亡屏，只保留 ≤1 次/秒限频（默认）。什么时候用：默认姿态。代价：持续消耗。 |

#### `contractl2`

作用范围：管共享契约语义被替换后的 L2 写回；不管 L0 只读探针与取证。

| 档位 | 说明 |
|---|---|
| `off` | 做什么：不做共享契约 L2 写回。什么时候用：排查契约冲突。代价：语义被替换时不会恢复。 |
| `dryrun` | 做什么：只写计划，不写回标准字节（默认）。什么时候用：先确认 L2 会改哪些类。代价：只留证据，不恢复。 |
| `block` | 做什么：把被判定替换的共享契约写回标准字节。什么时候用：确认 L0 语义被替换、且接受写回。代价：可能顶掉合法的契约实现，只对本次进程生效。 |

#### `s3`

作用范围：管 S3′ 可逆隔离的候选、归属与改写；不管 L2 契约写回与 L0 探针。

| 档位 | 说明 |
|---|---|
| `off` | 做什么：不做 S3′ 可逆隔离。什么时候用：排查隔离冲突。代价：被判定来源的类不会被隔离。 |
| `dryrun` | 做什么：只生成隔离计划，不改写/不隔离（默认）。什么时候用：先确认候选集与归属。代价：只留证据，不处置。 |
| `audit` | 做什么：执行隔离但只记录、不阻断。什么时候用：灰度验证隔离效果。代价：会改写类，但仍可能放过部分路径。 |
| `enforce` | 做什么：改写/隔离被判定来源的类。什么时候用：确认来源、接受可逆隔离。代价：可能影响共享该类的其它模组，只对本次进程生效。 |

#### `dispatch`

作用范围：管管理员定向处置命令面（hollow/restore 等）；不管普通策略开关的自动生效。

| 档位 | 说明 |
|---|---|
| `off` | 做什么：不开放管理员定向处置命令面（默认）。什么时候用：日常运行。代价：临时处置要走启动参数或手动命令。 |
| `on` | 做什么：开放 /starsword dispatch 定向处置（仍需 --confirm）。什么时候用：管理员现场处置、且接受逐类日志与预算。代价：命令面本身是高权限入口，误用会改变目标功能。 |


## 4. 热加载与 native

- Java 侧 `PolicyRuntime` 以 **200ms** 周期检查 `policy.json` 的 mtime/size；
  变化后重新解析、计算有效值、原子写 `config/star_sword/policy.state.tsv`。
- native（`ss_policy.c`）同样 **200ms** 轮询 `policy.state.tsv`，只读、不写；
  日志事件 `policy.loaded` / `policy.forced`，并通过 `nativecmd` 的 `policy.status` 暴露。
  `forced=1` 时 native 打 `policy.forced mode=... forced=1`，明细以 Java 日志为准。
- `policy.state.tsv` 字段：

```
version<TAB>1
mode<TAB>coexist
attachguard<TAB>block
...
order.premain<TAB>first|later
pluginsSeen<TAB>N
forced<TAB>0|1（1 = 本次有强制回落；明细只在日志）
updatedAt<TAB>...
source.path<TAB><实际读取的 policy.json 绝对路径>
source.exists<TAB>0|1
source.mtime<TAB><文件的 mtime 毫秒；缺失为 0>
```

`policy.json` 缺失时日志必须写 `policy.source.missing path=<读取路径> action=use-defaults`；
存在 `<mods>/config/star_sword/policy.json` 时它就是读取路径（`source.path` 会显示实际路径）。
字段回落/强制回落写
`policy.diff id=<id> declared=<声明值> effective=<实际值> reason=<原因>`。
旧 `exitblock=scan` 在加载时兼容为 `log`，并写
`policy.diff id=exitblock declared=scan effective=log reason=deprecated-scan`。
游戏目录解析顺序：`-Dstar_sword.policy.dir` → `sun.java.command` 的 `--gameDir` →
`-Dforge.gameDir` → `user.dir`；`<mods>` 默认为 `<gameDir>/mods`，可用 `-Dstar_sword.mods.dir` 覆盖；
日志 `policy.path.resolve` / `policy.source` 用于排查编辑器写入目录与游戏读取目录不一致。

`order.premain=first` 的判据：本进程有 `-agentpath`（或 agent 属性
`star_sword.agent.entry=STARTUP_AGENTPATH`），且 native 在 `Agent_OnLoad` 而非
`Agent_OnAttach` 里初始化。`agent status` 会显示这一行。

### 4.1 restart 项与启动参数重建

restart 项：`attachguard`、`exitblock`、`pluginguard`、`jvmtilock.mode`、`daemon`。
编辑器「启动参数」页以**正确 gameDir** 生成：`-Dstar_sword.policy.dir=<gameDir>/config/star_sword`，
并为 restart 项重建对应 `-D`；`-agentpath` 选项带 `attachguard=<mode>`、`jvmtilock=<mode>`，
`-javaagent` 选项带 `attachguard=<mode>`、`exitblock=<mode>`。运行期 attach 场景下
这些 restart 项改动必须重启（或重新生成参数并重启）才进入 native/agent；hot 项仍 200ms 生效。
优先级固定为 `policy.state > -D/agent option > 代码默认`：`-D` 只在策略运行时尚未写出 state
的早期阶段作为回退，state 写出后以 state 为准。

## 5. targets 与 trust

- `pluginguardTargets`：**只接受 64 位十六进制 SHA-256**，按目标 jar 的整文件哈希点名；
  不做“按文件名/按前缀”的模糊匹配。`purge` 档下为空 ⇒ 保存按钮禁用、运行时降级。
- `config/star_sword/trust.jsonl`：启动完整性/attach 守卫的运营 allowlist，
  一行一个 JSON；编辑器的 targets 页只做“列表增删 + SHA 校验”，**不做 TOFU**，
  也不自动把新 jar 加进信任。第三档页的“取消黑名单（加入白名单）/加入黑名单（移出白名单）”
  也写同一个文件（W3），不新增第二套名单文件。
- 自身 agent/mod jar 的 E2/E1 条目由运行时按当前 CodeSource 路径 + 实际 SHA-256 合成，
  只存在内存和 native trust cache，**不写回 `trust.jsonl`**；日志
  `attachguard.trust.self path=... sha12=... source=auto-e2`。文件缺失/损坏时日志
  `attachguard.trust.unavailable ... failBehavior=...` 明确说明只剩 sskey、自身条目或降级 audit。
- 所有处置只改内存字节，**不修改/不加锁/不改名对手 jar**；FreshLoader 从 jar 重载是读操作，
  我们只接受“重启恢复”的边界。

## 6. 双击策略编辑器（2.5.1 起）

发布 jar 的 manifest 带：

```
Main-Class: cn.autoforged.star_sword_mod_1785589476.policyeditor.PolicyEditorMain
```

三种入口（**推荐第 3 种**）：

```powershell
# 1) 双击 dist\star_sword_mod-2.6.3.JAR —— 不推荐：
#    Windows 的 .jar 关联常指向 Java 8 的 javaw，会报 "A Java Exception has occurred"
#    （UnsupportedClassVersionError：class file 61 vs 52）
# 2) 命令行指定游戏目录（用 JDK 17 的 javaw）
javaw -jar dist\star_sword_mod-2.6.3.JAR --game-dir C:\mcv\server
# 3) 包装脚本（自动找 dist 或 build/libs + 自动找 JDK 17 + --self-test 预检）
dist\policy-editor.cmd C:\mcv\server
```

`policy-editor.cmd` 的候选顺序：`JAVA_HOME` → `where java` → 常见 JDK 17 安装目录；
选定后**先跑 `--self-test`**，非 0 退出就打印该 Java 的真实报错（含 `UnsupportedClassVersionError`
原文）并停下，不会出现"双击闪一下什么都没有"。

编辑器**只依赖 JDK 17 + Swing**，不加载 Minecraft/Forge 类；策略 JSON 默认读写
`<mods>/config/star_sword/policy.json`（`mods` = 编辑器 jar 所在目录，正常情况下就是游戏的
`mods/`），state/trust 仍用游戏目录下的 `config/star_sword/*`；不修改 `mods/*.jar`，不要求游戏正在运行。
主界面右上角新增 **创建配置文件夹**：直接在模组所在目录创建 `config/star_sword` 并写入
`policy.json`（已有文件不覆盖，只切换并加载）。游戏运行时会读取同一文件。

页面：

1. **档位**：三张模式卡片，每张显示 §3.2 的 `modeDocs` 全文（做什么 / 改哪些开关 / 适用 / 代价）；
   选 purge 且 targets 为空时，卡片内红字“需要至少 1 个 targets”，保存按钮禁用，**不弹窗**；
   实时列出该档会改变哪些开关（读 `modeDelta`）；
2. **开关总表**：按组列出 25 项，显示 `id | 当前有效值 | 来源 | 默认值 | 生效方式 | 风险`；
   选中任意行，下方详情区显示该开关的 `scopeDoc` + 当前值 `valueDocs`（并列出全部档位说明）；
   悬停“当前有效值”或值下拉框时，tooltip 显示对应档位的 valueDocs；
   restart 行灰底标“需要重启”，hot 行实时写文件；
3. **第三档**（白名单/黑名单页，详见下方“第三档页操作”）：
   扫描 `mods/` 与 `run/mods`，表格支持多选；状态列显示 `W1 平台 / W2 本模组 / W3 trust /
   未授权（tier=3 才拦）`，只有 `pluginguard.tier=3` 时未授权才写作“已拦截”。
   按钮：**重新扫描**、**取消黑名单（加入白名单）**、**加入黑名单（移出白名单）**、
   **全选未授权**、**开始拦截**、**撤销（V1 不可还原）**；
4. **targets**：pluginguardTargets（64 hex 校验）+ trust.jsonl（增删 + SHA 校验）；
   purge 且 targets 空 ⇒ 保存禁用；
5. **启动参数**：按游戏目录生成 premain 优先参数（有可用 DLL 时 `-agentpath` 最前 + `-javaagent` +
   选项串；找不到 DLL 时只输出 `-javaagent`，不写失效的 `-agentpath`），可复制；
6. **诊断（只读）**：policy.json / mechanic.state.tsv / persist.tsv / active.tsv /
   `logs/star_sword_early.marker` 的存在、mtime、摘要；当前进程是否在跑、是否 premain 先手。
7. **保存**：原子写 + 确认框（只说明“只对本次进程生效、重启复位”的范围，
   **不替用户决定档位**；显式改档 = 知情同意，见 §2.1）。校验失败弹“无法保存（未写盘）”：
   每条中文原因 + 修复建议 + `[去 targets 页添加]` / `[改为 defend 并保存]` / `[取消]`；
   规则不变：`purge` 仍必须先给至少 1 个 64 hex target。

### 第三档页操作（白名单/黑名单，2026-12-19）

本系统**没有独立的持久化黑名单**：第三档（`pluginguard.tier=3`）下，`mods/` 中不在
W1 平台 / W2 本模组 / W3 `trust.jsonl` 的 jar 即“未授权”，也就是黑名单状态；默认 `tier=1` 不执行拦截。

- **取消黑名单（加入白名单）**：对选中的未授权行生效，往 `config/star_sword/trust.jsonl`
  写入该 jar 的完整 SHA-256 + 路径（W3），原子写 + 读回校验；rescan 后行变 `W3 trust`。
- **加入黑名单（移出白名单）**：对选中的 `W3 trust` 行生效，从 `trust.jsonl` 移除该 jar 对应条目
  （按 SHA-256 或路径匹配，不动其它条目）；rescan 后行变回未授权。
- **W1 平台 / W2 本模组受保护**：不能加入黑名单（按钮禁用并提示“平台/本模组受保护”）；
  未授权行已在黑名单，不能重复加入；`W3` 行已在白名单，不能重复取消。
- **tier 关系**：`tier=1/2` 时也允许在页面编辑白/黑名单（写 `trust.jsonl`），但 UI 明确提示
  “当前 tier 不执行拦截，只有 tier=3 才会拦”，状态列写“未授权（tier=3 才拦）”；
  只有 `tier=3` 才显示“已拦截”。本页不改 `pluginguard.tier`，写 trust 不会切换档位。
- **写盘前确认框**：列出 jar 名、SHA-12、数量与操作后状态。加入白名单提示
  “运行中的游戏在下一轮准入扫描会撤销该 jar 已执行的 V2–V9/V11；V1 不可逆”；
  移出白名单提示“tier=3 下已加载类可能开始被处置，V1 不可逆，重启进程才能完全恢复”。
  写盘失败时从磁盘重读，内存与磁盘保持一致，不留半写/临时文件。
- **W2 识别**：`ModsScanner` 与运行期 `SelfExempt.isSelfJar` 对齐，同目录的
  `star_sword_early.jar` companion 识别为 W2 本模组，不会被列为未授权/已拦截。

## 7. 离线验收

```powershell
# 总表/回落/热加载/顺序
java -cp "build\tools-test;build\classes\java\main" PolicyCoreTest
# 编辑器模型一致性 + 坏输入
java -cp "build\tools-test;build\classes\java\main" PolicyEditorTest
# 编辑器无 MC classpath 自检
java -cp "build\classes\java\main;build\tools-test" cn.autoforged.star_sword_mod_1785589476.policyeditor.PolicyEditorMain --self-test
```

未验证项（真机）：双击文件关联、游戏运行中改 restart 开关的真实生效、purge 对真实对手 jar 的效果。

本轮新增的回归项（验收点见 [`docs/jvmti-native.md`](jvmti-native.md) §8.9）：
**R-EOL-61**（运行期恢复接线，`agent status` 的 `recovery:` 行）、
**R-EOL-62**（看门狗巡检，contested 照实显示）、
**R-EOL-63**（同意模型默认值：`selfguard=report` / `pluginguard=report` / `seatguard=readd-own`）。
`PolicyCoreTest` 已断言总表 25 项、三档映射与默认值；`selfguard=restore` 的显式 override 不被
coexist 强制回落（同意模型），但恢复效果属真机未验证。

## 8. 2.6.0：新增开关与 R-EOL-64..80

### 8.1 默认档（启动断言 `PolicyCatalog.assertDefaults()`）

| id | 默认 | id | 默认 |
|---|---|---|---|
| `policy.mode` | `coexist` | `pluginguard.tier` | `1` |
| `learn` | `auto` | `attachguard` | `block`（独立基线） |
| `exitblock` | `log` | `pluginguard` | `report` |
| `selfguard` | `report` | `seatguard` | `readd-own` |
| `deathtrap.counter` | `report` | `deathtrap.closeall` | **`off`** |
| `deathtrap.yield` | `off` | `deathtrap.panic` | `on` |
| `deathtrap.panic` | `on` | `jvmtilock.mode` | `error`（独立基线） |
| `serviceGuard` | `report` | `eventgate` | `report` |
| `mixinguard` | `report` | `injectguard` | `deny`（独立基线） |
| `fieldguard` | `report` | `libguard` | `report` |
| `threadguard` | **`off`** | `daemon` | `on` |
| `renderguard` | `report` | `contractl2` | `dryrun` |
| `s3` | `dryrun` | `dispatch` | `off` |

`deathtrap.closeall` / `pluginguard.tier=3` / `threadguard=interrupt` **不属于任何 mode 默认集合**，
必须显式 override；切档不会自动开启。

> **P4 Native Hook v1（F1/F5）**：F1 的 47 个 JVMTI 敏感槽、F5 的 10 条注入 API +
> `jvm.dll!GetEnv` + `instrument.dll!Agent_OnAttach` 已由 native 真实 hook（`ss_guardhooks.c` +
> `ss_hook.c` 的原子落补丁）。**2026-12-15 口径**：独立基线 `jvmtilock.mode=error`、`injectguard=deny`、
> `attachguard=block`，不随 coexist/defend/purge 降级；`libguard=report` 等全量拦截仍保持保守默认。
> 只有显式 override 才能降低这三项，模式预设不得降级。
> F1/F5 的豁免只认 E1–E7 与自身策略档位；**第三档白名单（`pluginguard.tier` / W1–W3 / trust）不参与
> F1/F5 判定**，切 tier 或增删 W3 trust 不会改变 F1/F5 的安装状态、status、计数与判定结果。
> 状态行分别写 `jvmtilock: ... native=installed|not-installed`、`injectguard ... native=installed|not-installed`，
> 装不上就写 `not-installed`。离线验证：`selftest/run-jvmtilock-selftest.ps1`、
> `selftest/run-injectguard-selftest.ps1`、`tools/WhitelistDecouplingTest.java`。

### 8.2 回归清单

| 编号 | 能力 | 验收点 |
|---|---|---|
| R-EOL-64 | P1 快速命中 | `instanceof DeathScreen` + 权威血量 >0 才关；hp=0/NaN 放行 |
| R-EOL-65 | P1 行为判据 | 基类 Screen + 三项 ≥2 + 60tick≥3 次才 trap；标题/背包/暂停/聊天零误伤 |
| R-EOL-66 | P1 入口拦 | trap 集合命中 `ci.cancel()`；TTL 600 tick；每 tick ≤1 条日志 |
| R-EOL-67 | P1 HUD/panic | HUD 走 `RenderGuiEvent.Post`，无额外 setScreen；KeyboardHandler priority 2000 |
| R-EOL-68 | P1 检查点 | `hotkey.proc/detect/write`、`nativecmd.consume`、`deathtrap.panic` 五行可定位 |
| R-EOL-69 | P2 closeall | on 全屏关+计数；off 热加载立即恢复；screen=null 不刷日志 |
| R-EOL-70 | P2 不反击 | closeall=on 不触发 `deathtrap.counter`；HUD 常驻提示 |
| R-EOL-71 | P3 全向量 | T1 未授权 jar 一次扫描后 V9…V11 执行；单向量失败不阻断 |
| R-EOL-72 | P3 白名单 | T2 W1/W2/W3 零动作；T3 平台 loader 零动作；T8 我方/平台负例 |
| R-EOL-73 | P3 限流 | 60s ≤3 jar、每会话 ≤20；T5 4 个⇒3+1 ratelimit，下轮补打 |
| R-EOL-74 | P3 撤销 | trust 新增立即解除 V2–V9/V11；V1 记 `v1=irreversible` |
| R-EOL-75 | P3 复验 | hollow 黏性 / attach 被拒 / 席位摘后再摘 / 屏被拦 |
| R-EOL-76 | P4 E1–E7 | 自我豁免唯一来源；本应被拦的 E1–E7 构造场景全部放行 |
| R-EOL-77 | P4 F1 | 47 槽 native 锁（report/silent/error/off）；我方 env 豁免；`run-jvmtilock-selftest` 38 项 |
| R-EOL-78 | P4 F2–F7 | 服务表/事件/Mixin/注入/字段/库/线程/渲染 五要素齐全 |
| R-EOL-78a | P4 F2/F4/F6a 离线 | `tools/P4TransformTest` 107 项：E1–E7、report/enforce、5s→15s→60s、平台方法逐字节不变、自写放行 |
| R-EOL-79 | P5 控制面 | 状态表往返/热加载/非法行跳过/三入口一致/闸门拒绝 |
| R-EOL-80 | P6/P8 | 六页签；Main-Class；dist SHA/内嵌 DLL/mods.toml 2.6.0；双击 cmd |