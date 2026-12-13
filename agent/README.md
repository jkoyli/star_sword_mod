# agent（Java agent 子项目）

自附加/早注入用的**独立、无第三方模组依赖**的 Java agent jar。它由 system 类加载器加载，
不能引用模组类（模组在 ModLauncher 的 GAME 层）；Javassist 已 shade 进来，运行期不需要任何
外部类库（下面的 premain 新能力只用 JDK 基础库）。

构建：

```powershell
$env:JAVA_HOME='C:\path\to\jdk-17'
.\gradlew.bat :agent:jar -x createMinecraftArtifacts -I gradle\offline-pins.gradle
# 产物：agent\build\libs\star_sword_agent-<version>.jar
```

MANIFEST 三个入口：

| 键 | 用途 |
| --- | --- |
| `Premain-Class` | `-javaagent:<jar>=...`（启动期，早于 ModLauncher / 任何模组类） |
| `Agent-Class` | `VirtualMachine.loadAgent` 运行期 attach |
| `Main-Class` | `Attacher` 辅助进程：外部分离进程做 attach（见下） |

## 1. agent 参数

逗号分隔的 `key=value`（值里不要出现 `,` / `;`）。

| key | 默认 | 说明 |
| --- | --- | --- |
| `mode` | `bridge` | `bridge` / `probe` / `guard` / `patch` / `native` / `reclaim`，见下 |
| `targets` | 内置目标类集合 | `mode=bridge/probe/guard` 时的方法层目标类（点号名，逗号分隔） |
| `mapping` | 内置 fallback | 离线 named→SRG 映射表文件 |
| `patchdir` | 空（关） | 离线补丁目录（`manifest.tsv` + `classes/`），见 §2 |
| `nativeattach` | 空（关） | `auto` / `off` / `<DLL 绝对路径>`：premain 拉起 Attacher 做 native 早附加，见 §3 |
| `libOptions` | 空 | 只接受**单个** native agent option（多选项写 config 文件，见 §3） |
| `watchdog` | 15 | 方法层看门狗周期秒；`0` = 关（patch/native 模式下不启用） |
| `watchdogprobe` | 1500 | 探针周期（毫秒），范围 200–60000：探针只读计数器 / 幂等检查桥接，修复仍按 `watchdog`；`0` = 探针与修复同周期（旧行为，首轮仍立即） |
| `watchdogprobe.active` | 500 | **有需求时**的探针周期（毫秒），范围 200–`watchdogprobe`；需求消失/未锁存时回到 `watchdogprobe`。`watchdogprobe=0` 时忽略 |
| `demandwindow` | 120000 | 需求窗口（毫秒）：窗口内至少两次 `ADVANCING` 才算"当前有调用需求"；`0` = 退化旧 `armed` 语义（只用于反向验证，生产勿用） |
| `reclaimmax` | 3 | 每个进程最多尝试几次链尾环境 reclaim；`0` = 禁止 reclaim。只在"对手新环境导致重新尝试"时计数 |
| `exitblock` | `log` | `off` / `log` / `block`：第三方模组类里的 `System.exit` / `Runtime.halt`（可选 `ProcessHandle.destroy*`）调用点。`log` 记录后照常执行；`block` 记录 WARN 后中和；`off` 不注册变换器 |
| `methodcancel` | 空（关） | 死亡页加速器 C1 的 spec 路径（`class/method/desc/sha256/mode=cancel`）。默认关；spec 空/指纹不符/无基线/类不可 modify 一律不执行（fail-open）。整条能力可用 `-Dstar_sword.deathtrap.accel=off` 一键关 |
| `exitblock.allow` | 空 | 额外豁免的包前缀（分号/逗号分隔），只给测试夹具用；生产不要写具体模组名 |
| `startupintegrity` | `observe` | `observe` / `degrade` / `refuse`：快照时已有 UNKNOWN transformer 来源时的处置。默认只记录；`refuse` 必须显式 opt-in，且只在启动期、清单完成后才生效。`refuse` 用抛出异常结束 premain（JVM 非零退出），不调用 `System.exit/halt` |

> **`contractprobe` 不是 agent 参数**：L0 契约探针跑在模组侧（需要游戏对象），配置键是系统属性
> `-Dstar_sword.contractprobe=<ms>`（别名 `-Dstar_sword.poc.contractprobe`），默认 60000，
> 0=关，范围 10s..1h。写成 agent 参数（`-javaagent:...=contractprobe=...`）不会生效——
> agent 侧只多了一个"取证请求槽"（`AgentHooks.consumeContractDumpTarget()`）和一个
> L2 回滚请求槽（`AgentHooks.consumeContractL2Rollback()`），见 §1.2。
>
> **L0 分帧预算**：`-Dstar_sword.contractprobe.budget=<ms>`（别名
> `-Dstar_sword.poc.contractprobe.budget`），默认 **5**，范围 1..50。它只控制
> "每个 tick 最多用多久跑探针原子步"，不改变 60s 的语义周期。单步打点
> `contract.probe.step step=… tookMs=… budget=…ms over=0/1`。
>
> **L2 开关**：`-Dstar_sword.contractl2=off|dryrun|block`，**默认 `dryrun`**（只写计划，
> 不写回）；`off` 是 panic（本次运行不再出现任何 plan/rollback）。每类每小时次数用
> `-Dstar_sword.contractl2.maxperclass=<n>`（默认 2，范围 1..20）。
> L2 的准入/评审表/限次纯逻辑在 `helper/ContractL2Policy`，执行在 agent 的 watchdog 线程；
> 默认值**不是** `block`，改默认值必须先有"干跑连续 ≥3 轮无误报"的证据。

### 1.1 watchdog 探针与 tick 心跳（空闲不误判）

| 参数 / 信号 | 默认 | 语义 |
| --- | --- | --- |
| `watchdog=<s>` | `15` | 重应用（retransform）周期；`0` = 关。每次修复按 15→30→60→120s 倍增（上限 120s）；只有跳过轮次回落 base。 |
| `watchdogprobe=<ms>` | `1500` | 轻量探针周期（200–60000）；`0` = 与修复同周期（旧行为，首轮仍立即）。 |
| `watchdogprobe.active=<ms>` | `500` | 有需求（或停滞已锁存）时的探针周期（200–`watchdogprobe`）。周期切换只打一行 DEBUG。 |
| `demandwindow=<ms>` | `120000` | 需求窗口；两次 `ADVANCING` 都落在窗口内才算"有需求"。`0` = 旧 `armed`（反向验证用）。 |
| `AgentHooks.hookCallCount()` | — | 注入的 `getHealth` 钩子调用总数（模组侧静态计数）。 |
| `AgentHooks.serverTickCount()` | — | 模组侧每个 server tick +1 的心跳。 |
| `AgentHooks.declaredInjectionCount()` | — | 规则表声明总数（`-1` = 还没上报）。 |
| `AgentHooks.appliedInjectionCount()` | — | **真正写进字节码**的注入条数（`-1` = 还没上报）；它是 `GuardTransformer.appliedKeys()` 的规模，单类降级/注入失败会让它变小而 `declared` 不变。 |

### 1.1.1 加载期不修复（tick 心跳门，2026-12-12）

**所有** retransform / redefine / reclaim —— 包括"初始整轮应用"和"静默期重放"——都要求
`AgentHooks.serverTickCount()` 已 `> 0` **且相对上次采样前进过**（`WatchdogGate.repairGate`，
纯函数）。加载期（`tick == 0`）只探测、只记录，修复被挡时打一行限频（同 phase 最多每 30s）
的日志：

```
[ss-agent] repair.deferred phase=loading item=initial-apply hookCalls=0 tickCalls=0 (probe only; waiting for a stable tick advance)
```

tick 开始前进后下一轮即放行，并且门第一次打开时只打一行
`repair.gate.open ... sinceAttach=<ms>`；**S1 的时序判据从这一行起算**（`repair.gate.open`
→ 首轮 ≤ 2 个探针），不再从 attach 起算。原因：启动期 `-javaagent` 可能在服务端 tick 开始
前 10–20s 就 attach，把"加载期等待"算进修复延迟会让判据失去意义（见
`_research/04-证据/logs/2026-12-12-真机-⑩C.md`）。门刚打开的这一轮不打印
`watchdog probe:` 状态迁移行，因此"首轮出现在任何 probe 行之前"的结构性质仍然成立。
实测启动期 `-javaagent mode=bridge` + `watchdog=15` 从
"打挂 Forge EventBus（`NoSuchMethodException: LivingEvent.<init>()`）"变成"正常启动 + 自愈"。
反向验证（临时去掉该门）会把同一个崩溃原样复现——判据见 `tools/WatchdogGateTest.java`
（加载期 tamper 可成立但 `repairDue=false`；tick 前进后下一轮允许修复）。
因此 `tools/gen-launch-args.ps1` 的 `watchdog` 默认值恢复为 **15**（不再靠 `0` 规避）。

### 1.2 L0/L2 请求槽（`contractprobe` / `contractl2` 的 agent 侧）

**L0 取证（基线回退路径）**：模组侧判定可疑时，把目标类名写进
`AgentHooks.requestContractDump(className)`；agent 的探针线程每个探针取一次
（`consumeContractDumpTarget()`，老版本模组没有该方法时自动跳过，零成本）：
门开着就对那个类做一次 retransform，让 native 的 `dumpdir`/`dumpclasses` 把字节落盘；
门关着只记 `contract.dump agent.take … ok=0 reason=phase-<…>`。

**L0 applied 取证（优先路径）**：模组侧直接写 `<dumpdir>/applied-request.tsv`，
native 的 `applydump=1` 线程用 `GetBytecodes` 落"当前已应用字节"；这条路径**不改类**、
不经过 agent 桥接。

**L2 回滚**：`AgentHooks.requestContractL2Rollback(class, method, desc, sha12)` 只排队一个请求；
agent 探针线程取走后（`consumeContractL2Rollback()`）按同一道加载期门执行：

1. 读 `GuardTransformer.redefinableBytes(class)`（只接受我方缓存、结构校验过的整类字节）；
2. reclaim 环境不在时先 `reclaimmax` 上限门 + 拉起 helper（链尾环境）；
3. `armReclaim(15s)` + 对**这一个类** retransform，把缓存字节写回；
4. 通过 `AgentHooks.reportContractL2Applied(ok, detail)` 回报结果；生效验证由模组侧下一轮
   L0 探针完成（`contract.l2 effective/ineffective`）。

- 它**不是**"遍历别人 transformer"：只处理请求里的那一个类、只写我方缓存字节。
- 每次探针只多一次反射调用（取字符串），不枚举类、不改 transformer。
- 失败/类未加载/不可修改/无缓存字节都只记日志并回报失败，绝不影响 watchdog。

> **两个数字对账**：`declared` 抓"规则表被改 / 整类被掏空"，`applied` 抓"单类降级 / 注入失败"。
> 只报 `declared` 会把"某个类 transform 失败、该类整批规则被剔除"看成一切正常。
> 模组侧只读入口是 `helper/InvariantFacts.declaredInjections()` / `appliedInjections()`（供 native
> `invariants` TSV 的 `callstatic` 探针用）。

> **默认值不是三处各写一遍**：本 agent 的 `watchdog`=15s / `watchdogprobe`=1500ms 是**本组件**的默认值；
> native agent 的同名 `watchdog` 默认 `0`（关，不建常驻线程），两者是不同组件的不同周期，不要当成同一个开关。
> native 侧的默认值与协议表由 `native/starsword_jvmti/check-defaults.ps1` 双向断言（A6，
> `selfcheck.ps1` 会以子进程调用它并检查退出码）。

**一行语义**：只有 **tick 在涨、hook 不涨、且"当前有调用需求"**（窗口内至少两次 `ADVANCING`）
才累计 STALLED；tick 也不涨（暂停/未启动）或读数失败都记 UNKNOWN，不推进也不清零。
**停滞锁存**：一旦在有需求期间开始累计 STALLED，就持续有效（窗口过期/修复动作都不解除），
只有再次观测到 `ADVANCING` 才解除——对手不能"先把 hook 卡住、再等窗口过期"逃逸。

| 需求 | 锁存 | tick | hook | 判定 |
| --- | --- | --- | --- | --- |
| 任意 | 任意 | 不涨/读不到 | 任意 | `UNKNOWN`（`NO_TICK_ADVANCE`/`TICK_UNREADABLE`），不推进、不清零、不动锁存 |
| 任意 | 任意 | ↑ | ↑ | `ADVANCING`：清零停滞、解除锁存；两次前进都在窗口内时需求=在 |
| 不在 | 未锁存 | ↑ | → | `UNKNOWN`（`NO_DEMAND`）：空闲/启动期一次性调用，不判，停滞计数复位 |
| 不在 | 已锁存 | ↑ | → | `STALLED`：锁存覆盖窗口过期，继续累计 |
| 在 | 未锁存 | ↑ | → | `STALLED`：开始累计并置锁存 |
| 在 | 已锁存 | ↑ | → | `STALLED`：继续累计 |

**再加一道加载期门**：上面任何结论都不直接等于"现在修"。`WatchdogGate.repairGate` 还要求 tick
心跳已开始并相对上次采样前进过；加载期/暂停期 `repairDue` 恒为 `false`（详见 §1.1.1）。

- **为什么**（真机 ⑤B）：专用服 0 玩家时 `getHealth` 只在启动期被调用 7 次，随后 `hookCalls`
  永久冻结而 tick 持续上涨。旧 `armed` 被这一次调用永久置真 ⇒ 5.5 分钟内 4 次 tamper。
  需求窗口要求"调用在持续"（两次前进）才允许判；单次启动期调用不建立需求。
- **为什么不是简单超时**：超时只决定"何时重新允许判"，不决定"现在有没有需求"，启动期刚调用过
  仍会在窗口内被判；而且对手可以"卡住 hook → 等超时过去"直接逃逸。锁存正是堵这条。
- **修复最小间隔**：tamper 修复不得早于 `max(2000ms, watchdogprobe*2)`；检测即时、修复退避
  （15→30→60→120s）。被退避挡住时只打一行 `[tamper] detected but repair deferred`。
- **边界**：真实流量自然停止（玩家全部下线）时，若此前已建立需求并开始停滞，可能被判一次
  tamper；修复按退避排程、有界。这个残余误判面无法靠"放宽阈值"消除（放宽会同时丢掉真实覆盖
  的判别力）。锁存跨窗口有效的代价见 `WatchdogGate` 类注释。
- **探针成本**：桥接 `Class`/两个 `Method` 句柄按类加载器缓存；命中后每探针只剩 2 次反射调用、
  **零 `getAllLoadedClasses()` 枚举**。失效条件：反射调用抛异常（换 loader / 方法被删改名 /
  访问被改），本探针回退一次枚举重建。类被 retransform/redefine 不换 `Class` 对象，不失效。
- 探针路径仍保持**零 retransform、零 redefinition、零 transformer 重注册**。

模式语义：

- `bridge`（默认）：真正的方法层注入（需要模组侧桥接类可见）。
- `probe`：只读诊断，不注入。
- `guard`：保守注入。
- `patch`：**只**安装 patchdir 变换器，不建规则表、不装方法层守卫 / watchdog / mod 桥接。
- `native`：不装 java 方法层守卫；`nativeattach`（缺省 `auto`）与 `patchdir` 仍可用——
  "premain 只当最早触发点，实际补丁交给 native agent" 的推荐形态。
- `reclaim`：**只**把方法层守卫重新挂到一个"创建时间更晚的 JPLIS 环境"里，装完即走
  （不建 watchdog、不做 native 早附加、不读 patchdir）。由 `bridge` 模式在 tamper 修复时
  自动拉起 helper 使用，**不建议手工传入**。见 §6。

`patchdir` 与 `nativeattach` 与 `mode` **正交**：例如 `mode=bridge,patchdir=...` 会在
方法层守卫之前先注册 patchdir 变换器；`mode=native,nativeattach=auto` 只做 native 早附加。

### 1.3 exitblock（JVM 退出调用封堵，默认只记录）

- **作用面**：只处理**启动 classpath 之外**的类（模组类）；MC/Forge/JDK 类一个字节都不改。
  判定 = 官方前缀快速路径 + `ProtectionDomain` 代码源是否落在 `java.class.path` /
  `jdk.module.path` 内；拿不到代码源就不处理（fail-open）。
- **快速筛**：先对 class 字节做常量池 `memmem`（`java/lang/System`、`exit` 等）；
  未命中立即 `return null`，不进入 Javassist 解析。
- **改写**：只把三条调用替换为"弹参数 + 调用 `AgentHooks` 桥接 + 返回默认值"，
  **不改方法结构**；改后用 `ClassStructure.sameStructure` 校验，不通过就放弃并记 WARN。
- **档位**：`log`（默认）记录后执行原退出；`block` 记录 WARN 后不执行；
  `off`（panic）不注册变换器，且运行期把 `-Dstar_sword.exitblock` 改成 `off` 会让桥接
  在下一次命中时立即放行。
- **豁免**：我方包 `cn.autoforged.star_sword_mod_1785589476.` 一律不改；
  `exitblock.allow=<前缀>` 只用于测试夹具，**不要写死具体模组名**。
- **日志**：agent 日志 `exitblock.rewrite class=… sites=… calls=…`；
  运行时 `exitblock.hit class=… method=… call=… arg=const|var value=…`（log）或
  `exitblock.blocked …（已中和，未退出 JVM）`（block），同类限频 60s。
- **关服安全（硬前提）**：`block` 只动模组类，MC 的 `stop` 路径不受影响；发布前必须真机验证
  "正常 stop 服务器"成功。

### 1.4 methodcancel（死亡页加速器 C1，默认关）

- **用途**：按 spec 取消一个指定方法（死亡页场景只取消服务端发包方法），不新建注入框架。
- **spec 一行**（TAB 分隔；`#` 注释）：
  `class=<fqcn>\tmethod=<name>\tdesc=<descriptor>\tsha256=<整类字节 SHA-256>\tmode=cancel`；
  另可有 `channel=…` / `packetId=…` 行，agent 忽略（给客户端 C2 用）。
- **复用 S3′**：已加载类必须过 `S3Baseline.acquire(class, codeSource, method, desc)`
  = CodeSource 整类字节 + native `applydump` 当前方法字节逐字节校验；改写用
  `S3QuarantinePatch.patchMethodReturnDefault`（只换目标方法 Code），产出过 `ClassStructure`。
  未加载类走 `ClassFileTransformer`，以整类 SHA-256 作版本锁（加载期没有 applydump）。
- **同名重载**按描述符区分；**dev/SRG 双名**：spec 名找不到时用 `MappingTable` 候选重试，
  仍找不到记 `methodcancel.skip reason=method-not-found`（fail-open）。
- **失败语义**：spec 空/坏行/指纹不符/类不可 modify/无基线 → 不执行并记
  `methodcancel.disabled|skip|reject`；**不“尽力而为”**。
- 日志：`methodcancel.ready entries=…` / `methodcancel.applied … site=load|redefine`。
- panic：`-Dstar_sword.deathtrap.accel=off`（运行期生效；已改写的方法不自动还原）。

## 2. patchdir（加载期整类替换）

契约与 native 侧完全相同（由 `native/patch` 的 `PatchTool patch` 生成）：

```
<patchdir>/
  manifest.tsv                         UTF-8 无表头，4 列 TAB：
                                       internalName  origClassSha256Hex  patchedClassSha256Hex  methodCount
  classes/<点号内部名>.class            补丁后的完整类字节
  fingerprints.json                    人类可读明细（agent 不读）
```

匹配判据 = **点号内部类名 + 传入类字节 SHA-256 == manifest 的 orig**：

- 命中 → 用 `classes/` 字节替换（`patch.apply name=... seq=... origSha12=... bytes=...`）；
- 名字命中但 SHA 不符 → **拒绝替换**、原样放行（`patch.reject name=... expectedSha12=... actualSha12=...`）；
- 不在表内 → 不处理；`transform` 内任何异常只记 `patch.error`，**绝不抛给 JVM**。

`#` 开头的行与空行忽略；单行坏数据（列不足 / 类文件缺失 / patched 字节 SHA 与 manifest 不符）
只跳过该行（`patch.manifest.skip ... reason=...`）。加载结果：

```
patch.manifest.done entries=N dir=...
patch.disabled reason=noPatchDir
patch.disabled reason=badManifest dir=... error=...
```

> **能力边界（实测结论）**：在 java agent 的 `ClassFileTransformer` 链里替换"会被对手/框架
> 后续改写"的类，打上也可能不生效；这类目标必须走 native JVMTI `ClassFileLoadHook`（§3）。
> patchdir 的 java 路径适合"不会被二次改写的类"，也用于对照/回退。

## 3. `nativeattach`：premain 拉起 Attacher（native 早附加）

premain 里定位 DLL，然后**异步**拉起独立 helper 进程：

```
<java> -cp <本 agent jar> cn.autoforged.star_sword_mod_1785589476.agent.Attacher <pid> \
       --lib <dll 绝对路径> --lib-options "<native options>"
```

helper 用 `loadAgentPath(绝对路径)` 把 native agent 载入本 JVM（Windows 绝对路径必须走 path 模式）。
premain 不等待返回值：helper 在 daemon 线程里等待，**硬超时 15s**（超时强杀），启动不被拖慢。

### DLL 定位优先级（`nativeattach=auto`）

1. 参数里显式的 `nativeattach=<DLL 路径>`（显式路径不存在 → `premain.native.disabled reason=explicitLibNotFound`，不静默回退）；
2. `<gameDir>/config/star_sword/agent.properties` 的 `star_sword.native.lib`；
3. 同文件 `star_sword.native.dir` 目录下第一个 `starsword_jvmti*.dll`；
4. `<gameDir>/mods/star_sword_mod-*.JAR`（zip）内嵌 `starsword/native/win-x64/starsword_jvmti.dll`，
   解出到 `<gameDir>/config/star_sword/premain/native/<sha12>/starsword_jvmti.dll`（按 SHA-256 前 12 位缓存复用）。

其中 `<gameDir>` = JVM 工作目录（`user.dir`）。模组自行附加 native 时读的是同一个
`config/star_sword/agent.properties`，两边共享配置。

### native options 优先级

`libOptions=<单个 option>` > config `star_sword.native.options` > 默认
`log=<gameDir>/logs/star_sword_jvmti.log`。

> 多选项（例如 `log=...,patchdir=...`）**必须**写 config：agent 参数本身用逗号分隔，
> `libOptions=` 只能承载一个 option。

### 日志

```
premain.native.locate source=explicit|configLib|configDir|modsJar file=... sha12=...
premain.native.extract sha12=... file=... bytes=N
premain.native.helperEnv javaToolOptions=cleared removed=0|1
premain.native.start pid=... dllSha12=... attachTimeoutMs=15000 attempt=N helperLog=...
premain.native.retry attempt=N exit=<n>|timeout waitMs=500 tookMs=N
premain.native.spawned exit=0 tookMs=N attempt=N
premain.native.failed exit=<n>|timeout|spawnError ... attempts=... helperLog=...
premain.native.disabled reason=libNotFound|explicitLibNotFound|noAgentJar|noJavaExe|logsDirUnwritable|disabledByOption|emptyValue|alreadyStarted|helperProcess
```

helper 的 stdout/stderr 重定向到 `<gameDir>/logs/premain-attacher.log`（含
`load OK channel=native mode=path` 或失败原因；native 自己的日志由 options 里的 `log=` 决定）。
**重试**写独立文件 `<gameDir>/logs/premain-attacher.attempt2.log`，不会覆盖第一次的日志。

### helper 进程加固（真机事故后的必备项）

1. **环境清理**：spawn 时从子进程环境里移除 `JAVA_TOOL_OPTIONS` / `_JAVA_OPTIONS` /
   `JDK_JAVA_OPTIONS`（其余环境保留）。否则启动器用 `JAVA_TOOL_OPTIONS=-javaagent:...` 注入本
   agent 时，helper JVM 会**继承并再跑一遍 premain** → 再 spawn 下一层（递归），且 helper 里的
   pid 是 helper 自己、native 被 attach 到错误的 JVM（真机首跑事故）。日志
   `premain.native.helperEnv javaToolOptions=cleared` 表示已清理。
2. **helper 小内存**：helper JVM 固定 `-Xms16m -Xmx64m -XX:MaxMetaspaceSize=96m
   -XX:ReservedCodeCacheSize=32m`，避免和 Xmx 很大的游戏 JVM 抢虚拟地址空间（真机多层 helper
   叠加曾触发 `mmap` 原生 OOM）。
3. **防递归双保险**：helper 命令行带 `-Dstar_sword.premain.helper=true`；premain 先检查该属性，
   命中则记 `premain.native.disabled reason=helperProcess` 并跳过 nativeattach（第一道保险是上面的
   环境清理）。
4. **失败重试一次**：单次 attach 失败（非 `spawnError`；含超时）等 500ms 再试一次，日志用
   `attempt=1|2` 区分；两次都失败才 `premain.native.failed`。`spawnError` 不重试。

### 默认行为

**不传 `nativeattach` 时以上全部不发生**（不写任何 `premain.native.*` 日志、不起进程），
既有 `mode=patch` / `mode=bridge` 行为不变。

### 部署示例（中性占位）

```powershell
# 让 premain 自己找 DLL（优先 config，其次 mods/ 内的模组 jar）并拉起 helper
$env:JAVA_TOOL_OPTIONS = '-javaagent:C:\path\star_sword_agent-1.0.0.jar=nativeattach=auto'
```

```properties
# <gameDir>/config/star_sword/agent.properties
star_sword.native.lib=C:/path/starsword_jvmti.dll
star_sword.native.options=log=C:/path/logs/star_sword_jvmti.log,patchdir=C:/path/patchdir
```

启动后在 agent 日志确认：

```
loaded via premain | ... | patchEntries=N
premain.native.spawned exit=0
```

native 日志（`log=` 指向的文件）确认 `agent.start` / `patch.manifest.done` / `patch.apply mode=load`。

## 3.1 进场阶梯：6 档一览与各档前提（B2'，2026-12-11 修正）

> 上一版设计里的两档（在 helper 里调用目标进程内的 `JNI_GetCreatedJavaVMs` / `loadAgent0`）
> **不成立**：helper 是独立进程，拿不到目标 `JavaVM*`，也不能在自己进程里执行目标的
> `instrument.dll!Agent_OnAttach`。真实可用的是下面 6 档，按副作用从小到大排列，
> **每档最多尝试一次、失败只记录不中断**。

| # | 动作 | 执行者 | 前提 / 何时 skip | 失败时记什么 |
| --- | --- | --- | --- | --- |
| 1 | `loadAgentPath(<绝对 DLL>, options)` | `Attacher`（helper 进程） | 有 DLL 路径；显式路径不存在也照试一次（为了拿到真实错误） | `attach.ladder tier=1 result=fail detail=<异常>` |
| 2 | `loadAgentLibrary(<绝对路径或库名>, options)` | `Attacher` | 档 1 失败后；`java.library.path` 可解析库名 | `tier=2` |
| 3 | `loadAgent(agent jar, options)` | `Attacher` | 有 agent jar；native 失败且允许 java 回退 | `tier=3` |
| 4 | `loadAgent(agent jar, 空 options)`（先 `null` 再 `""`） | `Attacher` | 档 3 失败后。**只对"按 options 白名单判自己人"的守卫有效**（空 options 被当成没带身份） | `tier=4` 两行，`action=loadAgent.options=null/empty` |
| 5 | 进程内 `VirtualMachine.attach(self)` + 加载 native（无 DLL 时加载 java agent） | `PocAgentBootstrap`（游戏进程内） | **必须** `-Djdk.attach.allowAttachSelf=true`；没有该参数 → `skip`（不算失败） | `tier=5 result=skip reason=no jdk.attach.allowAttachSelf=true` |
| 6 | `jcmd <pid> JVMTI.agent_load <dll> <options>` | `Attacher`（`--jcmd`） | 有 DLL 路径；`jcmd` 在 `java.home/bin` 下 | jcmd 不可用 → `tier=6 result=skip`（退出码 15，不算失败） |

补充约定：

- **结果可见性**：helper 每档打印一行 `[ss-agent] attach.ladder tier=<n> action=<name>
  result=<ok|fail|skip> tookMs=<n> detail=...`，并把同样内容追加到
  `<gameDir>/logs/attach-ladder.tsv`（`--ladder-out`）；`PocAgentBootstrap` 读该文件拼出
  **一行六档聚合** `attach.ladder summary=tier1:...|tier2:...|...|tier6:...`（没试过的记
  `skip(notAttempted)`）。
- **失败分类**：helper 退出码 10 = `Agent_OnAttach` 返回非 0（`BLOCKED_BY_JVMTI`，被拒绝/被阻断）；
  11 = 显式路径不存在（`NATIVE_LIB_NOT_FOUND`）；12 = 库存在但加载/初始化失败；
  13/14 = java 阶梯失败；15 = jcmd 不可用（skip）。最终 `FailureReason` 按
  `BLOCKED_BY_JVMTI > NATIVE_LIB_NOT_FOUND > ATTACH_DENIED > LOAD_LIB_FAILED` 取最有区分度的那个。
- **返回值可见性实测**：JDK 的 `AgentInitializationException.getMessage()` **不含**返回码，
  但异常对象带 `returnValue()`；`Attacher` 两条路都试（反射读 `returnValue` + 消息正则），
  命中非 0 就上报 exit=10（不改 native）。
- **不重试**：档 4 的两个变体算同一档；整个阶梯不循环、不无限重试。
- **启动期优先**：premain（`-javaagent`）已初始化时，`PocAgentBootstrap` 直接采纳并跳过运行期
  attach；纯 `-agentpath` 时跳过 native 档位，只追加 java 钩子（见 `docs/jvmti-native.md` §5.10）。
- 本阶梯只操作**本进程**与**我方库/jar**：不做进程注入（`CreateRemoteThread`/APC/`WriteProcessMemory`），
  不 hook 系统 API，不碰别的模组。

## 4. 自测

`agent/selftest/` 下两个脚本（详见 `agent/selftest/README.md`）：

| 脚本 | 内容 | 输出 |
| --- | --- | --- |
| `premain-patch-selftest.ps1` | premain patchdir 变换器（命中/拒绝/关闭/组合/回归） | `SS PREMAIN PATCH SELFTEST OK (N checks)` |
| `premain-nativeattach-selftest.ps1` | premain 拉起 Attacher + native patchdir（自动定位/提取/显式路径/负例/回归/`JAVA_TOOL_OPTIONS` 不递归/失败重试） | `SS PREMAIN NATIVEATTACH SELFTEST OK (N checks)`（无 DLL 时 SKIP + exit 0） |

## 5. 已知限制

- **竞态窗口**：helper 是独立进程，attach 需要约 1~3s（实测本机 0.5~2.2s）；premain 之后立刻
  加载的类可能赶在 native hook 生效之前。native 早附加解决的是"比以往早得多"，不是"零延迟"。
- 需要运行期带 `jdk.attach`（标准 JDK 17 自带）；JRE 精简运行时会失败（`premain.native.failed`）。
- DLL 内嵌提取只认 Windows x64 资源路径（`starsword/native/win-x64/`）；其它平台请用显式
  `nativeattach=<dll>` 或 config `star_sword.native.lib`。
- 若模组自身稍后也会附加 native agent，可能重复加载同一 native agent；部署时由运行者决定
  mod 侧通道（`star_sword.agent.channel`），或只保留 premain 这一路。
- 定位 DLL/读 config 以 JVM 工作目录为"游戏目录"；启动器把工作目录设成别处时请用显式
  `nativeattach=<绝对路径>`，并用 config 或 `libOptions=` 给 options。
- 所有路径参数不能含 `,` / `;`（agent 参数分隔符）。
- 本目录实现代码不含任何第三方模组类名/方法名/真实指纹；运行者的 spec / patchdir / config
  属于本机数据，不要提交。

## 6. 修复路径与"修复有效性验证"（2026-12-11，⑤A）

真机结论：**"重新注册以排到链尾"不可靠**。每个运行期加载的 java agent 各自一个 JPLIS 环境
（各自一张 transformer 表 + 各自一个 JVMTI `ClassFileLoadHook`）；JVMTI 按**环境创建顺序**回调，
`removeTransformer + addTransformer` 只在我方环境内部重排，排不到后附加 agent 之后。
最小实验另证：`Instrumentation.redefineClasses` **也会进入 `ClassFileLoadHook` 链**，且 hook
返回值会被采纳（后注册的 hook 能覆盖 redefine 传入的字节）——所以"redefine 绕过链序"不成立。

**修复路径优先级（失败才前进，成功则记住；`StarSwordAgent` watchdog）：**

| 顺序 | 路径 | 实现 | 适用 |
| --- | --- | --- | --- |
| 1 | `redefine` | `Instrumentation.redefineClasses(new ClassDefinition(cls, cached))`；字节先过 `ClassStructure` 结构检查 | 后备；对"后附加 agent"实测无效 |
| 2 | `reclaim` | 起 helper `java -cp <agent.jar> Attacher <pid> <agent.jar> "mode=reclaim,targets=a;b;..."` → 新 JPLIS 环境（链尾）→ `armReclaim(15s)` + retransform 写回 | 默认生效路径 |
| 3 | `retransform` | 重挂 + retransform | 最后手段；已有链尾 reclaim 环境时窗口内有效 |

- **只写自己的**：只处理 target 集合内的类、只写 `GuardTransformer` 缓存的、已验证"只改方法体"
  的字节；不遍历/删除/替换任何别人的 transformer。
- **按需窗口**：reclaim 环境里的 transformer 只在 `armReclaim(15s)` 窗口内生效，窗口外返回
  `null`；否则对手每次 retransform 都会被顺手治好，"持续覆盖"不可观测。
- **结构前置检查**：`ClassStructure.sameStructure(before, after)` 比对类访问/父类/接口/
  字段与方法签名；不等则拒绝进入 redefine 缓存并 WARN，退回重挂+retransform。
- **reclaim 上限（安全阀）**：`reclaimmax`（默认 3，`0` = 禁止）。每次"对手新环境导致重新
  尝试"才计数（普通 `armReclaim + retransform` 不计）。达到上限后不再拉起 helper，只 WARN
  一次并上报 `RECLAIM_EXHAUSTED`（语义：对手环境持续晚于我方，链尾重挂不可赢），修复退回
  retransform。每次尝试一行聚合日志 `[reclaim] attempt=i/n ok=... tookMs=... targets=...`；
  失败分类各有独立 WARN（找不到 java / 找不到 agent jar / spawn 异常 / 20s 超时 /
  helper 缺 `jdk.attach` exit=3 / helper exit=N）。

**有效性验证（不再把"没抛异常"当成功）：**

```
repair effective after N probe(s): hookCalls A -> B path=<...> attempts=<n>   # 成功，清零 repairAttempts
WARN repair ineffective after 3 probe(s): hookCalls still A, path=<...>; switching repair path
[tamper] detected but repair deferred: backoff remaining=...ms               # 检测即时、修复退避
```

连续 tamper 的修复间隔按 `repairInterval` 排程（30→60→120s），不会每 ~20s 热修一次。
日志：`logs/starsword-agent.log`、helper 输出 `logs/starsword-agent-reclaim.log`。
诊断开关（默认关）：`-Dstar_sword.agent.diag=true` + `-Dstar_sword.agent.diag.dir=<ASCII 目录>`。
真机证据：[`2026-12-11-真机-⑤A-修复不生效.md`](../_research/04-证据/logs/2026-12-11-真机-⑤A-修复不生效.md)、
[`2026-12-11-真机-⑤B-空闲与判据.md`](../_research/04-证据/logs/2026-12-11-真机-⑤B-空闲与判据.md)。

## ⑩ attachguard（Java 侧：档位 + 凭据 + 判据表 + trust TSV）

native 的 inline hook 在 `native/starsword_jvmti`；本子项目负责四件纯 Java 的事：

1. **档位**：`attachguard=off|audit|log|block`，默认 `audit`（只审计不拒绝）。
   Phase B 不再降级：`log` 识别但放行，`block` 拒绝未豁免的 Java agent 附加；
   `effectiveMode()` 只保留"请求档位 vs 实际档位"唯一入口。
2. **凭据**：每次启动生成一把 32-hex 随机 `sskey`，写到
   `<java.io.tmpdir>/star-sword-attachguard/sskey.txt`（尽力收紧为本用户可读），
   发布到系统属性 `star_sword.attachguard.sskey` / `.keyfile`；并把
   `sskeyfile=<绝对路径>` 接进 native options。`reclaim` helper 的 options 会自动追加
   `sskey=<key>`；`Attacher` 支持 `--sskey <hex>` / `--sskey-file <path>` / 环境变量
   `SS_ATTACHGUARD_SSKEY`。
3. **判据表**：`AttachGuard.specDecide(...)` 是纯函数，`decideWithTrust`（trust.jsonl 路径+
   SHA）与 `decideWithTrustCache`（native 同款路径 TSV）覆盖"`sskey` **或** trust 路径命中"
   的 OR 关系。`tools/AttachGuardSimTest.java`（138 checks）穷举：命中/缺失/错/空 options/
   超长/注入字符/大小写/TSV 缺失/坏行/SHA 变但路径仍命中/自检向量/**候选行可粘贴/就绪文件**。
   **空 options 永远不是自己人**（echoes 的已知 bug）。
4. **trust TSV**：启动时把 `trust.jsonl` 归一化成
   `config/star_sword/.trust-cache.tsv`（`<sha256>\t<规范化绝对路径>`），通过
   `attachguard.trust=<绝对路径>` 交给 native；native 只按路径匹配、不算 SHA。
   SHA 复核由本子项目异步做（`verifyTrustCacheSha`），不一致只记
   `attachguard.trust.changed path=… expected=… actual=…`，**不回滚放行决定**。
   TSV 缺失/空/读失败 ⇒ `attachguard.trust.unavailable`（只剩 sskey），绝不默认拒绝。

### ⑩-C：被 block 拦了怎么办（5 秒开通，不放宽默认）

`block` 的语义不变（**不许在本进程新增 JPLIS 环境**），误伤也**不设转正门**。唯一处置是把
那个 jar 的精确路径写进 `trust.jsonl`。为了让这一步足够便宜：

1. **看候选**：每次拒绝，Java 侧都会把一行**可直接粘贴**的 trust 候选追加到
   `logs/attach-rejected.jsonl`（字段与 `trust.jsonl` 完全同名，单行 JSON）：
   ```json
   {"ts":"2026-12-12T13:20:00Z","path":"c:/.../x.jar","sha256":"<64 hex>","note":"rejected by attachguard","addedBy":"attachguard"}
   ```
   native 日志的拒绝行还带 `candidate=logs/attach-rejected.jsonl`，便于发现。
2. **粘贴**：把该行原样追加到 `config/star_sword/trust.jsonl`（人工复核；本工具**绝不自动信任**）。
3. **重启**（trust TSV 在武装时读一次）。

```powershell
# 主动列出所有"可能是 Java agent"的 jar（manifest Agent-Class/Premain-Class
# + 启动参数里的 -javaagent），含 SHA / 是否已在 trust / 是否出现过 attach 事件：
powershell -ExecutionPolicy Bypass -File tools\trust-report.ps1 -Root C:\mcv\server -Agents
```

> **我们不会因为误伤而放宽默认**：默认档仍是 `audit`；要严格就显式开 `block`，
> 代价是每次误伤走上面三步。`block` 也不会因为自检失败/就绪文件缺失而降级成默认拒绝。
> **不引入 `attachguard.blockack`**（已否）：不做"先拒绝、再二次确认转正"的门；豁免只有
> `sskey` 与 `trust.jsonl` 两个来源。

### ⑩-C：启动期 `-agentpath` + block（就绪文件 + 延迟武装）

时序缺口：`-agentpath` 的 native 在 Java premain 之前就 arm，此时 trust TSV / sskey /
自检都还没写；旧行为会因 `no-trusted-identity` 直接"不武装"，所以"启动期 + block"不可用。

现在的流程：

1. Java 在 **TSV 写好 + sskey 生成 + 自检通过** 后，原子写
   `config/star_sword/.attachguard-ready`：
   ```text
   ts=<epoch millis>
   key=<sskey>
   mode=block|audit|log|off
   ```
2. native 先按 **audit** 语义装 hook（记录不拒绝），后台每 200ms 轮询就绪文件
   （`attachguardready=<path>`，默认 `config/star_sword/.attachguard-ready`；
   上限 `attachguardreadywait=<ms>`，默认 10000）。
3. 读到 `ts` 不早于本进程启动 + `mode=block` + 自检通过 → 只把 mode **提升为 block**
   （同一个 hook，不重装/不重打补丁），日志 `attachguard.promoted mode=block source=ready-file`。
4. 缺失 / **skew**（ts 早于本进程启动）/ 超时 / `mode=audit` / 自检失败 → **保持 audit**，
   日志 `attachguard.degraded reason=ready-timeout|ready-audit|selfcheck-fail:...`，
   **不拒绝（fail-open）**。panic 仍然有效：`-Dstar_sword.attachguard=off` 不装 hook；
   就绪文件写 `mode=audit` 也不会提升。

如何验证真的提升为 block：

```text
# 状态行（/starsword agent status）
attachguard: block armed (native mode=block target=Agent_OnAttach); covers=java-agent only; ...
# 日志
event=attachguard.promoted mode=block source=ready-file file=... key=present trustEntries=N
event=attachguard.blocked options=... path="c:/.../foreign.jar" ... rc=-1
```

状态行三态（如实显示，不假装）：

```text
attachguard: block armed (native mode=block ...)                                  # 已提升
attachguard: block requested -> audit degraded(ready-timeout); covers=...        # 请求 block 但未就绪
attachguard: block unavailable(selfcheck-fail:no-trusted-identity); covers=...    # 自检失败不武装
```

> **`sskey` 不是安全边界**：同一 OS 用户能读那个文件就能伪造 key。它只用于
> "防止我方 helper / reclaim 被自己的守卫误伤"，**不防人类 attacker**。
> native 的 trust 路径匹配同样是**防误伤，不是防伪造**。

状态行：`/starsword agent status` 的 `attachguard:` 行读取 native 写的
`attachguard.status`（与日志同目录）；读不到就显示"native 状态未知"，不假装已武装。
行尾固定追加 `(covers=java-agent only; native loadAgentPath/-agentpath NOT covered)`
以及 `trusted=<条目数>`、`selfcheck=ok|fail:<reason>`：
**它只覆盖 Java agent 入口，不是防 native 注入。**

**allowlist 已统一**：`attachguard` 不再有自己的 `attachguard.allow`，唯一事实源是
`config/star_sword/trust.jsonl`（路径 + SHA-256）。旧 `attachguard.allow` 若存在，启动只打印
"已废弃，请迁移到 trust.jsonl"，**不读取、不自动合并**。

## ⓪ 启动完整性与准入（信任根，2026-12-12）

> 定位：**只读 + 判定 + 信任锚点 + 指标埋点**。不隔离、不拦截、不改别人的东西；S3′ 的隔离动作
> 是下一个会话。`refuse` 是唯一会终止启动的档，且必须运行者显式 opt-in。

### 文件

| 文件 | 作用 |
| --- | --- |
| `config/star_sword/trust.jsonl` | **唯一**运营 allowlist（路径 + SHA-256；`sig` 为可插拔扩展位，本版不验证）。空模板，不预置条目，禁止 TOFU |
| `config/star_sword/manifest-cache.jsonl` | 磁盘清单缓存，按 `(path,size,mtime)` 复用 SHA-256；可安全删除 |
| `logs/star_sword/metrics.jsonl` | 转正指标 JSONL（`s3.isolation` / `s3.readd` / `l2.rollback` / `l2.effective` / `reclaim.call`） |

`trust.jsonl` 每行一个扁平 JSON 对象：

```json
{"path":"mods/x.jar","sha256":"<64 hex>","note":"reviewed","addedBy":"operator","addedAt":"2026-12-12","sig":null}
```

- 路径相对游戏/服务端工作目录，或绝对路径；只做**相等比较**（规范化后），不做前缀匹配。
- 路径命中但 SHA-256 不同 = `CHANGED` = **不信任**；文件缺失/任意坏行 = **整份锚点无效**，
  所有查询 `UNKNOWN`，**绝不部分信任**。
- 第一次运行没有条目 = `UNKNOWN` = `observe`。**不自动信任任何首次见到的 jar。**
- 旧的 `config/star_sword/attachguard.allow`（或 `attachguard.allow=` 参数）若存在，启动只打印
  "已废弃，请迁移到 trust.jsonl"，**不读取、不自动合并**。

### 运行时行为

1. **磁盘清单（异步）**：扫 `mods/*.jar`（含一层子目录）→ size + mtime + SHA-256；
   后台 daemon 线程，不阻塞启动。日志 `manifest.pending` / `manifest.cache hit` /
   `manifest.error` / `manifest.done jars=… hashed=… cacheHit=… errors=… tookMs=…`。
2. **transformer 快照**：premain 拿到 `Instrumentation` 后立即用 Unsafe 只读
   `TransformerManager` 列表；失败 `attribution.unavailable` 并 fail-open。实测每个
   `-javaagent` 是独立 JPLIS 环境，本环境列表看不到更早 agent，所以额外只读启动参数里
   "我方之前的 `-javaagent`"作为来源；仍只按路径 + SHA-256 判 trust，不按类名。
3. **归属**：只看 `CodeSource` → `PLATFORM`（`jrt:/`、Forge/ModLauncher/Mixin 等框架库）/
   `SELF` / `TRUSTED`（trust 命中）/ `UNKNOWN`。输出
   `attribution.snapshot total=… platform=… self=… trusted=… unknown=…` + 每个 UNKNOWN 一行。
4. **不洁净判定**：**快照时已存在**的 UNKNOWN = 不洁净；快照之后新增的不算（归 S3′ 差分管）。
   清单未完成前不得 `refuse`。默认 `observe`；`degrade` 也只记录，不改变 L0/L1/L2。
   `refuse` 只在启动期、不洁净、清单完成后抛出 `RefusedException`，JVM 非零退出、不卡死。
5. **不洁净 ≠ 不设防**：L0/L1/L2 照常工作，状态暴露
   `s3: unavailable(unclean-start)`；S3′ 的隔离动作**由独立会话实现**（见下文）。

状态行示例（S3′ 落地后）：

```text
启动完整性: 洁净（unknownAtSnapshot=0, manifest=done jars=13）
s3: mode=dryrun dryrun windows=0 max=2/h window=60s（默认 dryrun：只记录"将会隔离谁"，零补丁；enforce 需显式开启）
闭环指标: s3.isolation=0 s3.readd=0 s3.restore=0 s3.flapping=0 s3.effective=0 l2.rollback=0 l2.effective=0 reclaim.call=0（进程内计数器；不解析日志文件）
attachguard: audit armed (covers=java-agent only; native loadAgentPath/-agentpath NOT covered); trusted=0; selfcheck=ok
```

### 运维工具

`tools/trust-report.ps1` 只读打印三张表：磁盘有/allowlist 无、allowlist 有/磁盘无或哈希变、
日志里的未知 transformer 来源；并生成候选行（**只打印，不写 trust.jsonl**）。ASCII-only，
Windows PowerShell 5.1 可直接跑。示例：

```powershell
powershell -ExecutionPolicy Bypass -File tools\trust-report.ps1 -Root C:\mcv\server
```

### 离线回归与构建

```powershell
# 新增测试（纯 JDK）
javac -encoding UTF-8 -cp agent\build\classes\java\main -d build\tools-test `
  tools\TrustAnchorTest.java tools\StartupIntegrityTest.java
java -cp "build\tools-test;agent\build\classes\java\main" TrustAnchorTest       # 26 checks
java -cp "build\tools-test;agent\build\classes\java\main" StartupIntegrityTest  # 40 checks
java -cp "build\tools-test;agent\build\classes\java\main" AttachGuardSimTest    # 66 checks

# 构建（离线）
.\gradlew.bat :agent:jar jar -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline
```

真机证据：[`2026-12-12-真机-⓪准入.md`](../_research/04-证据/logs/2026-12-12-真机-⓪准入.md)。

## S3′ 可逆隔离（2026-12-12）

**选型结论：走 B，不做 native 堆枚举。** 任务 0 用 `tools/s3-fixture/`（两个 `-javaagent`
同进程）实测：

- **A 不可行**：defense 所在 `InstrumentationImpl` 的 `TransformerManager` 只列出本环境的
  transformer（`total=1 self=1`），看不到更早/更晚 agent 注册的实例；要拿到对方环境只能做
  native 堆枚举，本任务明确不实现。
- **B 可行且可逆**：全局 `getAllLoadedClasses()` 能看到对方的 transformer 类；用
  applydump 校验的整类基线 + `redefineClasses` 把 `transform` 改成 `return null` 后，
  `getHealth` 1→100（我方注入恢复）；再用基线还原，100→1（attacker 覆盖恢复）。

### 执行链（只在 watchdog 线程）

1. **触发**：`L0 SEMANTIC_REPLACED` 或 watchdog tamper（`TRANSFORMER_REMOVED` /
   `INJECTION_OVERWRITTEN`）——缺一不可，另需候选 `UNKNOWN` + `isModifiableClass` +
   不在窗口/退避 + 未超限次。
2. **候选**：`TransformerInventory` 用全局 `getAllLoadedClasses()` 过滤
   `ClassFileTransformer` 实现类，分类**只看 CodeSource**（`PLATFORM` / `SELF` /
   `TRUSTED` / `UNKNOWN`；空 CodeSource = UNKNOWN）。输出
   `s3.inventory candidates=N platform=a self=b trusted=c unknown=d` 与每个 UNKNOWN 的
   `s3.candidate class=… source=… modifiable=1/0`。
3. **基线**：`S3Baseline` 从 `CodeSource`（jar 条目/目录）读整类字节，再用
   native `applydump`（`PROTOCOL.md §4.13`）取该类 `transform` 的"当前已应用字节"与磁盘
   同方法 `Code` **逐字节比对**；不一致/通道未配置/超时 → `s3.patch.noBaseline`，**不执行**。
   （applydump 是方法粒度，不能当 `redefineClasses` 载荷；直接拿它当基线是错的。）
4. **补丁**：`S3QuarantinePatch` 只重写 `transform` 的 **Code** 属性为
   `aconst_null/areturn`（5 参和 6 参两个已知重载都改；JPLIS 实际调用 6 参，只改 5 参会
   静默无效），保留签名/访问标志/常量池/成员表；产出必须过 `ClassStructure`。
5. **生效**：`s3.quarantine class=… source=… reason=… window=60s`；agent 立刻对我方 target
   做一次 retransform（`s3.reapply`），下一轮 L0/tamper 清掉后记
   `s3.effective item=… after=N probe(s)`。
6. **还原**：窗口到期或攻击停止 → 用基线 `redefineClasses` 还原，记
   `s3.restore ok=1 span=…` / `s3.restore.fail`（失败按指数退避重试、不热循环；不会把补丁永久留着）。
7. **panic**：`-Dstar_sword.s3=off` 下一 tick 立即还原所有窗口内补丁。

### 档位/限次/退避/升级

| 项 | 默认 | 说明 |
| --- | --- | --- |
| `s3` | `dryrun` | `off|dryrun|audit|enforce`；`enforce` 必须显式开 |
| `s3.window` | `60` | 隔离窗口秒数（也可 `-Dstar_sword.s3.window=`） |
| `s3.maxperhour` | `2` | 同一来源每滚动小时最多隔离次数 |
| `s3.flapthreshold` / `s3.flapwindow` | `3` / `600000` | 10 分钟内 ≥3 次 ⇒ `s3.flapping` |
| `s3.backoff` | `60,300,900` | 抖动/还原失败的指数退避（秒） |
| `s3.escalate` | `off` | `alert` 写 `logs/star_sword/s3-alert.jsonl`；`command` 运行 `s3.escalate.command`（不做 shell 展开）；`audit` 档强制不升级 |

> 默认限次（2 次/小时）**先于**抖动阈值生效，所以抖动的 3 次阈值只有在把限次调高时才可达。
> 两者是独立保护，不互相替代。

指标（追加 `logs/star_sword/metrics.jsonl`，同时进状态行）：`s3.isolation` / `s3.restore` /
`s3.flapping` / `s3.effective`（保留 `s3.readd` 兼容位）。

### 离线/真机回归

```powershell
# 新测试（纯 JDK；编译 S3 相关 agent 源）
javac -encoding UTF-8 -d build\tools-test-s3 `
  agent\src\main\java\...\agent\{AgentLog,TrustAnchor,TransformerAttribution,ClassStructure,
    S3QuarantinePatch,S3Baseline,TransformerInventory,S3QuarantinePolicy,S3Quarantine,MetricsLog,
    ModJarManifest}.java `
  tools\S3QuarantineTest.java tools\TransformerInventoryTest.java
java -cp build\tools-test-s3 S3QuarantineTest          # 92 checks
java -cp build\tools-test-s3 TransformerInventoryTest  # 43 checks

# 任务 0 fixture：B 可行 + 可逆
powershell -NoProfile -File tools\s3-fixture\run-task0.ps1

# 真机
powershell -NoProfile -File tools\mc-watchdog-verify.ps1 -Scenario s8-quarantine `
  -NativeLib native\starsword_jvmti\build-snap\starsword_jvmti.dll
```

**已知边界**：不处理"对手自校验 transformer 类"（补丁会被它发现）；不做 A/native 堆枚举；
**L3 不实现（C，2026-12-13：原版整类字节无法 redefine 到 Mixin 后的运行期类，见
[`docs/l3-decision.md`](../docs/l3-decision.md)）**；`s3.escalate=stop` 不在本任务范围。
