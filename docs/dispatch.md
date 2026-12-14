# 管理员定向处置（dispatch）

> 适用版本：2.4.0 引入（2.6.3 核对） · 最后核对：2026-12-14
>
> 状态：B1/B2/B3/B4 代码完成；B3 **native CFLH 已落地**（优先在 C 侧生成打空字节，失败回退 Java 预生成/原字节）；
> P0 `diag` / P1 任意路径内嵌 jar / P2 `persist` 已落地；B7 离线回归 `DispatchTest` 94 checks +
> `HollowCoverageTest` 117 checks；native selfcheck 613 项；B6 夹具 D1–D5 已在 workspace 等价 Forge 1.20.1
> 专用服实跑（不是 `C:\mcv` 原服）。
> 2026-12-13 本轮又在 `build/dispatch-server`（Forge 1.20.1-47.4.29，真实 pig2mod jar）完成真机 a/b/c：
> diag 四指标 `discovered=132 eligible=125 rejected=7 missing=0`、dryrun 计划列出 7 个内嵌类与
> 逐类 reject 理由、status 显示 persist 未生成/未加载且本次进程未执行过处置。
> `persist` 重启后内嵌类首载即 `source=nativeGenerated`、移除 persist 后旧 PID 的 active.tsv
> 不再命中，是上一轮合成夹具的结论，本轮没有重复执行。
> 本轮 P1 第二版把内嵌 jar 从 `META-INF/jars/*.jar` 扩到**任意路径**，并对真实
> `pig2mod-1.20.1-2.8.2.jar` 做了改造前/后 diag 对照与 dryrun 计划取证（见 §6）。
> 没有 `--confirm` 的命令只打印计划，**不写任何字节**。
>
> **2026-12-13 第二轮（可执行性补齐）**：用启动期 `-agentpath`（build-241 DLL）+
> `-javaagent`（`mode=probe`）让 `/starsword agent status` 真正显示
> `NATIVE + Java 钩子 / STARTUP_AGENTPATH / ACTIVE`；`diag` 在 agent 在场时对未加载类做
> **只定义、不初始化**的加载探针，补齐 `loaded / loader / codeSource / modifiable`，
> 并修好 `cpw.mods.cl.ModuleClassLoader → lps` 的载体识别；真实 pig2 上
> `108/125 eligible` 为 `modifiable=1`，其余 `17` 个逐类给出不可执行原因。
> 同一 jar 在无 agent 时四指标仍为 `132/125/7/0`，dryrun 仍为 `125 类 / 993 方法`。
> 版本门判定见 §6.7：本机标准专用服布局**缺 `1.20.1-47.`**（不是含 neoforge），
> 活 pig2 可行性 = **否**；用 `-cp` 强行让它激活会崩，未采用。

## 1. 政策（五条，缺一不可）

1. **点名**：只处置管理员指定的 jar 路径/SHA-256，或显式 `--classes`；
2. **默认关**：dispatch 默认不执行；`--dryrun` 与"无 confirm"都只出计划；
3. **`--confirm`**：执行唯一入口；
4. **逐条日志**：目标 jar、类名、方法数、失败原因逐条落 `logs/star_sword_mod_1785589476.log`；
5. **重启即撤销**：只对本次进程生效，不改目标 jar，不回退目标已经写进存档的内容。

平台类（MC/Forge/ModLauncher/Mixin/JDK）与我方类**直接拒绝**；launch 服务实现
（`ITransformationService` / `ILaunchPluginService` / `IModLocator`）默认跳过，需 `--force`，
并打印"可能破坏启动管线"的警告。一次 dispatch 只处理一个 jar；执行结果写入 `dispatch status`。

## 2. 命令

```text
/starsword dispatch list [--jar <sha|path>]
/starsword dispatch diag <jar-sha|jar-path> [--prefix p]
/starsword dispatch hollow <jar-sha|jar-path> [--prefix p] [--dryrun] [--confirm] [--force] [--persist]
/starsword dispatch hollow --classes a,b,c [--dryrun] [--confirm] [--force]
/starsword dispatch persist clear
/starsword dispatch swapcontainer <--entities|--sections> [--dryrun] [--confirm]
/starsword dispatch status
```

权限：OP level 4。默认命令面共 **7 条**（`list` / `diag` / `hollow` / `hollow --classes` /
`persist clear` / `swapcontainer` / `status`），**不含 `loadclass`**。

> 验收专用命令 `/starsword dispatch loadclass` **默认不注册**，只有显式
> `-Dstar_sword.dispatch.testload=true` 时才挂上，help 也不显示（见 §2.4）。
> 生产命令面不提供任意 `Class.forName + 静态方法反射` 的后门。

### 2.1 list

按 `CodeSource` 分组，显示 jar 路径 / SHA-256 / jar 内 class 数 / 已加载数。
排除平台类、我方类与我方 agent 自带 shaded 类。Forge 1.20.1 的 SecureJar 把模组类暴露成
`union:/<jar>%23<id>!/` 伪 URL，这里会还原成磁盘 jar 路径后再分组/算 SHA（否则模组 jar 全部不可见）。

### 2.1.1 diag（P0，只诊断；agent 在场时做只定义不初始化的加载探针）

`/starsword dispatch diag <jar-sha|jar-path> [--prefix p]` 不重转换、不写字节，输出：

1. **jar 组展开表**：外层 + **任意相对路径**下的 `*.jar`（递归，深 4 / 单层 32MB / 总 8 个）；
   每行给相对路径 / SHA-256 / 类数 / `identity=outer|nested:<sha12>`；
2. **跳过清单**：`skip nested <相对路径> reason=<versioned-jar|no-classes|too-large|too-deep|too-many|read-failed>`；
   已知不是模组的条目（`META-INF/versions/**`、无 class 的 jar）不静默丢；
3. **逐类一行**：`class / loader / codeSource(normalized) / identity / sourceMatch /
   loaded / modifiable / modifiableReason / inActiveTsv / inPersist / fromNested / methods /
   eligible / reason / forceRequired`。
   - `loaded=0`：该类当前不在 JVM 里，`modifiableReason=not-loaded`；没有 `Class` 对象时
     JVM 无法回答 `isModifiableClass`，这**不等于**"不可改"；
   - `loaded=1 modifiable=1 modifiableReason=ok`：JVM 明确允许 redefine；
   - `loaded=1 modifiable=0 modifiableReason=unmodifiable`：JVM 明确拒绝（此时该类会进
     rejected，`reason=unmodifiable`）；
   - `sourceMatch` 只在 `loaded=1` 时有意义：`exact`（外层路径相等，或内嵌路径/SHA 精确命中）、
     `path-only`（内嵌路径像但 SHA 未确认）、`unverified`（临时解包/无法归属；若类名在 persist
     清单里则由软告警放行）、`refused`（外层不匹配）。未加载的内嵌类仍由 `identity=nested:<sha12>`
     给出 jar 结构归属，不因 `sourceMatch=-` 丢失身份；
   - **加载探针（agent 在场时默认）**：`diag` 先解析 jar 组；若 `Instrumentation` 已接通，且组内
     至少有一个类已加载，就用该类的类加载器对组内尚未加载的类执行
     `Class.forName(name, false, loader)`。它只定义/链接类，**不执行 `<clinit>`、不写任何字节**，
     目的只是补齐 `loader / codeSource / modifiable`。加载失败的类逐条输出
     `dispatch.diag probe.load.fail <internal> reason=<NoClassDefFoundError|ClassNotFoundException|…>`，
     并保持 `loaded=0`；agent 未接通、或组内一个类都没加载时自动跳过，`diag` 仍只读。探针统计行：
     `dispatch.diag probe.load attempted=126 loaded=107 failed=19`；
4. **四个指标**（判定只按字节，不要求类已加载）：
   `dispatch.diag discovered=132 eligible=125 rejected=7 missing=0`。
   - `discovered`：扫描到的类（受 `--prefix` 过滤）；
   - `eligible`：至少有一个可打空方法（非 `<init>`/`<clinit>`/abstract/native/synthetic/bridge；
     **static 方法一律算**）；
   - `rejected`：逐类一行 `dispatch.diag reject class=… reason=…`，reason ∈
     `no-code | no-methods | platform | launch-service | bad-bytes | unmodifiable`；
   - `missing`：既不在 eligible 也不在 rejected 的"没有任何结论"类数，必须恒为 0；
   - launch 服务实现（`ITransformationService` / `ILaunchPluginService` / `IModLocator`）默认进
     rejected（`reason=launch-service`）并标 `forceRequired=1`；要处置必须显式 `--force`；
   - **不再输出 `uncovered`**："已发现但尚未下发"不是拒绝理由，也不能算成扫描漏项；是否已下发
     看每行的 `inActiveTsv/inPersist` 列；
   - 紧随四指标再输出一行可执行性汇总：
     `dispatch.diag modifiable eligible=125 loaded=108 modifiable=1:108 not-loaded=17`。
5. **载体分类**：`carrier bootstrap=[…] premain=[…] lps=[…] mod=[…]`，按加载器与 CodeSource
   判断，不按类名。
   - `bootstrap` = 加载器为 null；
   - `premain` = 系统/AppClassLoader；
   - `lps` = ModLauncher 的 transform / LaunchPlugin / **`cpw.mods.cl.ModuleClassLoader`**
     （Forge 1.20.1 的 GAME 层模块加载器）；launch 服务实现排在最前，另给一行
     `carrier.lps.launch=[…]`，避免被 sample 截断；
   - `mod` = 其余自定义加载器；
   - 额外一行 `carrier.manifest premain=[<类>@nested:<sha12>]`：从外层/内嵌 jar 的
     `META-INF/MANIFEST.MF` 读 `Premain-Class`，只表示**清单声明**；对应类若尚未加载，会在
     `carrier` 行里以 `<类>(manifest)` 标注，绝不冒充"已加载的 premain 载体"。

`diag` 是排查"它从哪几个 jar 加载、哪些类能处置、哪些被拒且为什么"的第一入口。

### 2.2 hollow

- 计划按**字节**枚举 jar 组内的全部类（外层 + 内嵌），而不是只数已加载的 `Class`：内嵌 jar
  的类可以尚未加载，仍会在预生成阶段被处置；`hollow --dryrun` 与 `diag` 共用同一判据，
  计划行给 `discovered/eligible/rejected/missing/methods`，并逐条列出
  `dispatch.hollow nested <类名> identity=… methods=…` 与
  `dispatch.hollow reject class=… reason=…`（launch 服务带 `forceRequired=1`）；
- 每个类跳过 `<init>`/`<clinit>`、abstract/native/synthetic/bridge；**static 方法照常计入**；
- 其余方法体替换为按返回类型的默认值；`ClassWriter(COMPUTE_FRAMES|COMPUTE_MAXS)`；
- 产出必须过结构指纹（与 agent `ClassStructure` 同算法），不通过记 `hollow.reject`；
- 在 server 主线程执行，每 tick 默认 20 类（redefine 与预生成共用预算），逐类 try/catch；
- 结束汇总：`dispatch.hollow done classes=N methods=M failed=F`。

没有 confirm 时输出：

```text
dispatch.hollow 将打空 N 类 / M 方法
dispatch.hollow 未加 --confirm：仅计划，未写任何字节
```

`--force` 只解除 launch 服务门，命令与日志都会打"可能破坏启动管线"警告。

### 2.3 加载期兜住（B3/P1/P2，native CFLH）

`hollow <jar>` 的目标身份是 **jar 组**：外层 jar + 递归任意路径内嵌 jar。执行分两段：

1. **已加载类**：`getAllLoadedClasses()` 中 CodeSource 归属该 jar 组的类，逐个
   `Instrumentation.redefineClasses` 写打空字节（B2）；
2. **未加载类预生成**：按 tick 扫描外层 + 内嵌 jar 的全部 class，用同一套 ASM 规则
   （`HollowPatcher.patch(loader, bytes)`）生成打空字节，过结构校验后写到：

```text
config/star_sword/hollow/
├─ active.tsv                 # pid + 外层 jar + sha256 + nested 行 + class 清单
├─ persist.tsv                # 仅 --persist --confirm：启动时加载的持久化清单
├─ persist.status             # native 写：loaded/classes/jars/hits/exact/unverified/refused/mismatch
└─ classes/<a/b/C>.class      # 预生成的打空字节
```

**P1 内嵌 jar（任意路径）**：

- 递归遍历目标 jar 的**全部条目**，凡条目名以 `.jar` 结尾（大小 ≤ 32MB、深 ≤ 4、总 ≤ 8）
  都当内嵌 jar；不再只认 `META-INF/jars/*.jar`（真实 `pig2mod` 在 `assets/pig2mod/libs/`）；
- 每个内嵌 jar：读字节 → 算 SHA-256 作**身份** → 解析 class 清单（含其内部再嵌套一层）；
- 已知不是模组的条目跳过并记原因：`META-INF/versions/**`（`versioned-jar`）、无 class 的 jar
  （`no-classes`）；超限记 `too-large`/`too-deep`/`too-many`，读取失败记 `read-failed`；
  所有跳过项都在 `diag` 的 `skip nested …` 行列出；
- `--jar` 接受外层 SHA/路径，自动展开成 jar 组；内嵌 jar 的 SHA 也可作为匹配键；
- `active.tsv` 的 `jar` 行仍保留外层，新增 `nested\t<相对路径>\t<sha256>\t<classCount>` 行；
- native **按类名集合匹配，不依赖路径**，所以内嵌 jar 的类同样命中；
- 已加载类按 CodeSource 补捞（不依赖 jar 扫描恰好覆盖）；`union:` 伪 URL 还原为磁盘 jar；
  内嵌类若来自临时解包路径，按软告警归为 `unverified`（外层类不适用）。

**P2 持久化 + 早期生效**：

- `hollow --persist --confirm`（必须同时给 `--confirm`，且只能点名 jar）在预生成完成后把清单
  **原子写入** `persist.tsv`：`version / jar / sha256 / nested / count / class…`；
- native 在 `Agent_OnLoad/OnAttach` 初始化时（`ss_hollow_init` → `ss_hollow_load_persist`）读
  `persist.tsv` 并建独立内存哈希，因此 CFLH 从**第一个类加载**起就能命中；
  启动日志：`dispatch.persist.load classes=N jars=M nestedClasses=K`；
- 与 `active.tsv` 的关系：**persist 优先**。persist 合法时只认它的类名集合；缺失/非法才回落
  active.tsv 的 PID 门。两者都按类名集合匹配；
- 归属复核分级（Java/native 同判据）：
  - **外层类**：CodeSource 归一化后必须等于外层 jar，否则拒绝（硬门）；
  - **内嵌类**：CodeSource 能归到外层/某个内嵌 SHA ⇒ `exact`；临时解包路径/无法归属但类名在
    persist 清单里 ⇒ `unverified`，照常处置并记 `dispatch.persist.sourceUnverified`（限频）；
  - 类名不在清单里 ⇒ 不处置（仍是硬门）；
- `persist.tsv` 增加可选 `nclass\t<内部名>` 行，native 用它区分外层/内嵌类；旧清单没有该行时
  所有类按外层硬校验（保守）；
- `persist.status` 新增 `exact=… unverified=… refused=…`，`dispatch status` 会显示；
- `--persist` 成功记 `dispatch.persist.saved … 重启后自动生效`；
- `dispatch status` 显示 persist 是否已生成/合法、native 是否已加载、命中计数；
- 显式撤销：`dispatch persist clear` 删除 `persist.tsv`/`persist.status`（不影响本次进程 active.tsv）。

`active.tsv` 首行是 `pid\t<当前进程 PID>`；native 侧（`ss_hollow.c`）在
`ClassFileLoadHook` 里按 1 秒周期读 `active.tsv`：

- `pid` 与本进程 `GetCurrentProcessId()` 不一致 ⇒ 整份失效（重启后旧文件自动无效，不依赖删除）；
- **目标集合**：active.tsv 的 `class` 清单（native 刷新时建内存哈希，类加载时零磁盘 IO 预筛）
  加上 `<hollowdir>/classes/<internal>.class` 标记；非清单类不做任何文件探测，
  native 也不做"全 JVM 类都打空"；
- 命中目标后，native **优先用本次回调的原始 `class_data` 在 C 侧生成打空字节**
  （`ss_hollowgen.c`，纯 C、不依赖 JVM 分配）：跳过 `<init>`/`<clinit>`、abstract/native、
  ACC_SYNTHETIC/ACC_BRIDGE，只把 Code 替换为按返回类型返回默认值的最小方法体；
  constant pool、字段/方法签名、访问标志、继承、类属性、方法的非 Code 属性原样保留；
- 生成后做结构指纹自检（access/this/super/interfaces/fields/methods 与输入一致），不通过按失败处理；
- 生成成功：`Allocate` 后返回，记
  `dispatch.loadhollow class=… methods=M bytes=K source=nativeGenerated persist=0/1 count=N`；
- 生成失败：记 `dispatch.loadhollow.fail class=… reason=… action=failOpen`，然后**回退读取**
  上述 Java 预生成文件（旧 fallback）；仍失败才原样放行，绝不让类加载失败；
- 平台/我方类在 native 侧再拒一次；名字含 `..`/盘符/反斜杠一律拒绝；
- VMDeath 记 `dispatch.loadhollow.summary active=… persistLoaded=… persistHits=…
  persistMismatch=… hits=… generated=… fallback=… genfails=… missing=… fails=… refused=…`。

**实现方式（如实说明）**：native 现在会自己生成方法体，Java 预生成仍保留为 fallback/对照；
两套规则同一判据（见 `HollowPatcher` / `ss_hollowgen.c`），生成后都要求结构不变。
`max_stack` 按返回类型取最小安全值：void=0、long/double=2（各占两个栈单位）、其余=1。
native 侧选项 `hollowdir=<目录>` 不变，默认 `config/star_sword/hollow`（相对进程工作目录）。

`--classes` 模式只支持已加载类：无法用一个 jar 身份做整体兜底，因此**不**下发加载期打空，
也**不支持 `--persist`**。

无 native 通道时保留 agent `DispatchLoadTransformer` 作为 fallback（它用 Javassist 现场生成）；
native 可用时 Java 侧设置 `star_sword.dispatch.loadhollow.native=true`，agent 看到后跳过，避免双重改写。
native 判定：启动参数里有我方 `-agentpath:...star_sword_jvmti...`，或显式属性。

### 2.4 loadclass（验收专用，默认不注册）

只有 JVM 参数显式 `-Dstar_sword.dispatch.testload=true` 时，`DispatchCommand.build()` 才注册
`/starsword dispatch loadclass <binary-class> [static-method]`；默认 false 时命令不存在、help 不显示。
它用最近一次点名 jar 的类加载器 `Class.forName(..., true)` 加载一个后加载类，可选调用静态无参方法
并打印返回值，用来验证 native 返回的打空字节确实生效（正常类返回 42，打空后返回 0）。
日志同时打印 `codeSource`，便于排查 `union:` 伪 URL。**它不是生产功能**；D4 的证据就是在这条
门控命令下取得的，不能写成"生产命令仍在"。

### 2.5 swapcontainer

- `--entities`：把 `ServerLevel.entityTickList` 换成新的普通 `EntityTickList`，旧表实体逐个复制；
- `--sections`：同时重建 section manager 的三件套：
  - `visibleEntityStorage`（`EntityLookup`，byId/byUuid）；
  - `sectionStorage`（`EntitySectionStorage`）：用旧 storage 的 `f_156850_` 实体基类与
    `f_156851_` visibility 函数构造新实例，遍历旧 `f_156852_` 的 section 映射，按 chunk key
    `getOrCreateSection`、复制旧 `getStatus()` 与全部实体；
  - `levelEntityGetter`（`LevelEntityGetterAdapter`）：用新 lookup + 新 storage 重新构造。
  三个引用同一代一起写入；任何一步失败把三个原引用全部写回并记 `swap.rollback`（`restored=0..3/3`）。

两者成功后都只对本次进程生效；失败写回原引用。
这是**共享结构**，其它模组看到的也是新容器；日志与命令输出都会给"重启服务器恢复"提示。
不使用"构造器反射 + 逐字段拷贝"那套更激进的方案，避免破坏异步队列/回调。

## 3. 日志示例

```text
[agent] dispatch.hollow plan target=mods/fixture.jar classes=1 methods=7 skipped=3
[agent] dispatch.enqueue id=1 target=… classes=1 force=0
[agent] dispatch.loadhollow pregen-plan jar=mods/fixture.jar candidates=6 sha256=62475ab7cef9…
[agent] dispatch.hollow class=com.example.FixtureRuntime methods=7 ok=1
[agent] dispatch.loadhollow.write dir=…\config\star_sword\hollow classes=4
[agent] dispatch.loadhollow publish ok=1 pid=12868 classes=4 native=1 dirs=[…]
[agent] dispatch.loadhollow pregen done candidates=6 generated=4 methods=13 skipped=2 bytes=3231
[agent] dispatch.hollow done classes=1 methods=7 failed=0
[agent] dispatch.hollow 提示：本次处置只对当前进程生效；如需恢复请重启服务器。
[native] dispatch.loadhollow class=com/example/Late methods=9 bytes=329 source=nativeGenerated count=1
```

失败/回退示例：

```text
[agent] dispatch.hollow reject class=… reason=unmodifiable
[agent] dispatch.hollow fail class=… error=…
[native] dispatch.loadhollow.fail class=com/example/Late reason=badDescriptor action=failOpen fallback=pregenerated count=1
[native] dispatch.loadhollow class=com/example/Late bytes=341 source=preGenerated fallback=1 count=2
[agent] swap.rollback target=entities reason=…
```

## 4. 离线回归

```text
gradlew compileJava -x createMinecraftArtifacts
javac -encoding UTF-8 -cp "build/classes/java/main;<asm-9.5.jar>;<asm-tree-9.5.jar>" -d build/tools-test tools/DispatchTest.java tools/HollowCoverageTest.java
java -cp "build/tools-test;build/classes/java/main;<asm-9.5.jar>;<asm-tree-9.5.jar>" DispatchTest
java -cp "build/tools-test;build/classes/java/main;<asm-9.5.jar>;<asm-tree-9.5.jar>" HollowCoverageTest
```

`DispatchTest` 覆盖目标分类/平台拒绝/launch force/确认门/预算/SHA/类名解析/结构校验/真实 ASM 打空/
`union:` CodeSource 解析/`active.tsv` PID 门/预生成 jar 管线/persist 优先与 mismatch 拒绝/
**static premain/agentmain 计数**，共 **94 条断言**。
`HollowCoverageTest` 覆盖合成"外层 jar + 任意路径内嵌 jar + 内嵌的内嵌 jar"扫描、jar 组 SHA 身份、
临时解包路径 unverified / 外层仍硬校验、已知非模组 jar 跳过、深度/大小/总个数上限、diag 的
identity/sourceMatch 列、**逐类 verdict（no-code/bad-bytes/platform/no-methods/launch-service）**、
`persist.tsv` 全部拒绝路径与 `nclass`，共 **117 条断言**。
native `selfcheck.ps1` 现为 **613 项**（新增 `nclass`、`sourceUnverified`、exact/unverified/refused
计数与 SHA 兜底断言）；`check-defaults.ps1` 不新增 option。

## 5. 未做与边界

- ~~native 返回的是 **Java 预生成字节**，不是 native 现场生成~~ **已于 2026-12-13 收口**：
  native 现在**优先在 C 侧现场生成**打空字节（`ss_hollowgen.c`，纯 C，不依赖 JVM 分配），
  Java 预生成只作 fallback/对照；两套规则同判据、生成后都要求结构指纹不变（见 §2.3）。
  仍保留的边界：C 侧只改 `Code`，不重排 constant pool / 成员顺序；
  生成失败一律 fail-open（回退预生成 → 再失败则原样放行），绝不让类加载失败；
- native 对平台/我方类的 `refusedName` 只计数（`s_refused`）、不写 `dispatch.loadhollow.fail`；
  `fail` 只用于真正读取/分配/坏字节失败，VMDeath summary 同时给出 `fails` 与 `refused`；
- `--classes` 模式不下发加载期打空；需要兜住时请点名 jar；
- **P1/P2 边界**：内嵌 jar 扫描**任意相对路径**，递归深度上限 4、单层字节上限 32MB、总个数上限 8，
  超出只跳过该内嵌 jar 并在 diag 列原因；`META-INF/versions/**` 与无 class 的 jar 视为非模组跳过；
  persist 写盘前只对**已加载**目标类做 CodeSource 归属校验，未加载类由 native 在 CFLH 命中时复核；
  **软告警只对内嵌 jar 的类生效**：外层类仍要求 CodeSource 归一化后严格等于外层 jar；
  内嵌类只有在类名已进 persist 清单时才允许 `unverified`，类名不在清单仍不处置；
  persist 命中不要求 `classes/<internal>.class` 存在（native 现场生成），但生成失败且无 fallback 时
  fail-open；`dispatch persist clear` 只删清单/状态文件，不回滚已经 redefine 的本次进程字节；
- 只保证"目标自己的代码被掏空后不能再改别人"；**不逐类回滚**目标此前对别的模组类做过的修改；
- `--sections` 已换 lookup + sectionStorage + levelEntityGetter 三件套；但**失败注入回滚未实测**
  （只验证了成功路径与 `restored=0..3/3` 代码路径）；异步 chunk 队列在极端负载下的交互未压测；
- 容器重建是共享结构，换完后其它模组看到的是新容器；只对本次进程生效；
- `loadclass` 是测试门控命令（默认不注册），不属于生产命令面；
- native DLL 变更需要重启服务器才能重新加载（Windows 会锁 DLL）；
- **diag 加载探针的边界**：agent 在场时会对未加载的目标类执行
  `Class.forName(name, false, loader)`，只定义/链接、不执行 `<clinit>`、不写字节；但它确实会把
  这些类加入当前 JVM（metaspace 占用、后续加载直接命中）。本轮没有加"关闭探针"的命令面开关；
  需要严格零加载取证时，应在无 agent 环境跑 diag（此时探针自动跳过）。
- **17/125 个 eligible 在本机专用服上 `loaded=0`**：10 个依赖 client-only/专用服缺失宿主类，
  7 个位于内嵌 jar、外层 `ModuleClassLoader` 看不到；它们的 `modifiable=0` 是"暂时无法判定"，
  不是 JVM 拒绝。要让它们真正可执行，必须让 pig2 自己的 agent/lib0 加载链起来，而本机受
  版本门阻断（§7.4）。
- **`MyAgent` 只以 `(manifest)` 出现在 `premain`**：内嵌 `pig2_agent.jar` 声明
  `Premain-Class: kakiku.MyAgent`，但该 jar 在标准专用服布局里没有被加载；因此不能把
  `carrier premain` 读成"运行期已存在 premain 载体"。真正加载后（若 pig2 服务激活）才会
  按系统类加载器归为 premain。
- 真机验收在 workspace 等价服（`build/dispatch-server`）完成，不是 `C:\mcv` 原服；本轮保留该目录与
  RCON/日志作为取证，不写入 `dist/`；pig2 版本门导致其 TransformationService 未激活，见 §6.1/§7.4。

## 6. 真实 pig2 样本 + 真机命令面（Forge 1.20.1-47.4.29）

样本：`pig2mod-1.20.1-2.8.2.jar`（415,401 B，SHA-256 `ff64c9a6…`）。
服务器：`build/dispatch-server`，Forge 1.20.1-47.4.29，`mods/` **只装** pig2mod 与本模组
`star_sword_mod-2.4.1.jar`；**没有 `--confirm`、没有真打 pig2**。

### 6.1 环境与 pig2 版本门（如实说明）

- 服务器启动到 `Done (2.640s)!`，本模组命令面可用；
- pig2 2.8.2 的 `MyLib2.checkForgeVersion()` 在**专用服启动布局**上抛
  `RuntimeException: This Pig2 mod is only for Forge-1.20.1.`，ModLauncher 记
  `ServiceConfigurationError`（FATAL）后继续启动，pig2 的 TransformationService 没有激活；
- 这是 pig2 2.8.2 的既有边界（见 `_research/04-证据/logs/2026-12-08-真机-M3-pig2mod早注入与补丁.md`），
  本轮**没有改 jar、没有加 `-Djava.class.path` 绕过版本门**（绕过之后 pig2 会改写 Forge 引导类，
  专用服直接起不来），也**没有用离线 harness 冒充真机**；
- a/b/c 的判定都在**真实 Forge 进程**里执行；diag/dryrun 读的是磁盘上的真实 pig2 jar，
  不依赖 pig2 是否已激活。命令在 RCON 控制台执行，权限 level 4。

### 6.2 a) diag（无 agent 基线；2026-12-13 第一轮）
`logs/star_sword_mod_1785589476.log`）

> 这一轮启动参数显式带 `-Dstar_sword.poc.agent=0`，目的是取证"没有 Instrumentation 时
> 计划仍只按字节判定"。因此本节的 `loader=- codeSource=- modifiable=0` 与空 carrier 是**预期**
> 的无 agent 形态，不是 diag 失效；带 agent 的复验见 §6.6，四指标与本节完全一致。

```text
dispatch.diag 目标=…/mods/pig2mod-1.20.1-2.8.2.jar sha256=ff64c9a6… jars=3 nested=2 skipped=0
jar  outer  …/mods/pig2mod-1.20.1-2.8.2.jar identity=outer sha256=ff64c9a6… classes=125
jar  nested assets/pig2mod/libs/pig2_agent.jar identity=nested:6c810f18f4d6 sha256=6c810f18f4d6… classes=5
jar  nested assets/pig2mod/libs/pig2_lib0.jar identity=nested:e845e92eec37 sha256=e845e92eec37… classes=2

class kakiku/MyAgent$1$1$1 … fromNested=1 methods=2 eligible=1 reason=- forceRequired=0
class kakiku/MyAgent$1$1   … fromNested=1 methods=1 eligible=1 reason=- forceRequired=0
class kakiku/MyAgent$1     … fromNested=1 methods=1 eligible=1 reason=- forceRequired=0
class kakiku/MyAgent       … fromNested=1 methods=3 eligible=1 reason=- forceRequired=0
class kakiku/MyLib3        … fromNested=1 methods=1 eligible=1 reason=- forceRequired=0
class kakiku/MyLib0$1      … fromNested=1 methods=1 eligible=1 reason=- forceRequired=0
class kakiku/MyLib0        … fromNested=1 methods=6 eligible=1 reason=- forceRequired=0

dispatch.diag reject class=kakiku/pig2mod/entity/Pig1Model reason=no-methods
dispatch.diag reject class=kakiku/pig2mod/entity/Pig2$2 reason=no-methods
dispatch.diag reject class=kakiku/pig2mod/entity/Pig2Model reason=no-methods
dispatch.diag reject class=kakiku/pig2mod/mixin/MxAccessorTrackedEntity reason=no-methods
dispatch.diag reject class=kakiku/pig2mod/mixin/MxClientboundRemoveEntitiesPacket reason=no-methods
dispatch.diag reject class=kakiku/pig2mod/mixinsub/MyInterfaceOwnerLivingEntity reason=no-methods
dispatch.diag reject class=kakiku/pig2mod/xform/MyXformService reason=launch-service forceRequired=1

dispatch.diag discovered=132 eligible=125 rejected=7 missing=0
carrier bootstrap=[] premain=[] lps=[]（按加载器与 CodeSource 判断，不按类名）
```

断言成立：`jars=3` / `nested=2` / `missing=0`；7 个被拒类逐类有理由
（6 个 `no-methods` + 1 个 `launch-service`）。MyAgent 家族的 static `premain`/`agentmain`
被计入（`MyAgent methods=3 eligible=1`），不存在“static 被当成无方法体”的结论。

### 6.3 b) hollow --dryrun（真机 RCON 原文）

```text
dispatch.hollow 目标=…/mods/pig2mod-1.20.1-2.8.2.jar sha256=ff64c9a6… jars=3 jar组类=132 nested=2 skipped=0
dispatch.hollow 计划 discovered=132 eligible=125 rejected=7 missing=0 methods=993
dispatch.hollow nested kakiku/MyAgent$1$1$1 identity=nested:6c810f18f4d6 methods=2
dispatch.hollow nested kakiku/MyAgent$1$1 identity=nested:6c810f18f4d6 methods=1
dispatch.hollow nested kakiku/MyAgent$1 identity=nested:6c810f18f4d6 methods=1
dispatch.hollow nested kakiku/MyAgent identity=nested:6c810f18f4d6 methods=3
dispatch.hollow nested kakiku/MyLib3 identity=nested:6c810f18f4d6 methods=1
dispatch.hollow nested kakiku/MyLib0$1 identity=nested:e845e92eec37 methods=1
dispatch.hollow nested kakiku/MyLib0 identity=nested:e845e92eec37 methods=6
dispatch.hollow reject class=kakiku/pig2mod/entity/Pig1Model reason=no-methods
dispatch.hollow reject class=kakiku/pig2mod/entity/Pig2$2 reason=no-methods
dispatch.hollow reject class=kakiku/pig2mod/entity/Pig2Model reason=no-methods
dispatch.hollow reject class=kakiku/pig2mod/mixin/MxAccessorTrackedEntity reason=no-methods
dispatch.hollow reject class=kakiku/pig2mod/mixin/MxClientboundRemoveEntitiesPacket reason=no-methods
dispatch.hollow reject class=kakiku/pig2mod/mixinsub/MyInterfaceOwnerLivingEntity reason=no-methods
dispatch.hollow reject class=kakiku/pig2mod/xform/MyXformService reason=launch-service forceRequired=1
dispatch.hollow 将打空 125 类 / 993 方法
dispatch.hollow dryrun：未写任何字节（--dryrun）
```

7 个内嵌类名全部出现在计划里；`MyXformService` 被 launch 服务门挡住，要打它需要 `--force`
（`forceRequired=1`）。本计划没有写任何字节。

### 6.4 c) status（真机 RCON 原文）

```text
dispatch: 默认关；无 --confirm 只出计划；只对本次进程生效，重启即撤销
排队中 job=0
加载期打空: 未下发（无 native / 未点名 jar）
持久化: 未生成/未加载（hollow --persist --confirm 后写入；重启后自动生效）
本次进程尚未执行过处置
```

即 persist 未加载、本次进程未执行过处置；本轮没有 `--confirm`。

### 6.5 判据修正对照（P1-v2 计划路径）

- **修正前**：`hollow` 计划只遍历已加载的 `Class`，字节走
  `TargetPicker.classBytes(Class)`（按类加载器的资源查找）；内嵌 jar 的未加载类不在计划里，
  资源查不到时还会落成 `no-hollowable-methods-or-no-bytes`。
- **修正后**：计划改走 `HollowStore.Source.read(internal)`，按 jar 组字节逐类分类；
  内嵌/未加载类与已加载类同一判据。
- **MyAgent 家族**：`premain`/`agentmain` 是 static，`HollowPatcher.hollowable()` 本来就计入；
  本轮 diag 实测 `MyAgent methods=3 eligible=1`，**没有复现“无方法体”**。为防止以后把 static
  排除，新增回归：只含 static `premain`/`agentmain` 的类 `countMethods==2` 且
  `verdict` 为 eligible（`DispatchTest` + `HollowCoverageTest`）。
- `diag` 不再输出 `uncovered`；“未下发”不是拒绝理由，也不是扫描漏项。

## 7. 可执行性复验（agent 在场，2026-12-13 第二轮）

### 7.1 启动参数（实际使用，已记录）

服务器仍是 workspace 等价 Forge 1.20.1-47.4.29 专用服，`mods/` 只有真实
`pig2mod-1.20.1-2.8.2.jar`（SHA-256 `ff64c9a6…`）与本模组测试 jar；**没有** `--confirm`，
没有真打 pig2，没有动 `dist/`。启动参数：

```text
java -Xmx2G -Dstar_sword.log=true -Dfml.queryResult=confirm
     -Dfml.ignoreInvalidMinecraftCertificates=true
     -agentpath:<workspace>\native\starsword_jvmti\build-241\starsword_jvmti.dll=log=<work>\native-agent2.log
     -javaagent:<workspace>\agent\build\libs\star_sword_agent-1.0.0.jar=mode=probe,watchdog=60
     @<work>\win_args_local.txt --nogui
```

`win_args_local.txt` 是 Forge 安装器 `win_args.txt` 的绝对路径副本，**没有 `-cp`**
（保持标准专用服布局）；`mode=probe` 让 Java agent 只观测、不注入方法层，`-agentpath`
让 native 通道在启动期就位。`/starsword agent status` 前四行：

```text
方法层通道: NATIVE + Java 钩子（启动期 -agentpath） @ 23:19:49
进场方式: STARTUP_AGENTPATH（启动期 -agentpath/-javaagent） @ 23:19:49
方法层防御状态: ACTIVE（hybrid：native 反腐蚀 + Java 钩子）
Java 钩子: 已附加（hybrid：native 反腐蚀 + java 功能注入）
```

即 **A 成立**：不是 `poc.agent=0`，不是运行期自附加，状态为 `ACTIVE`（通道 `NATIVE`）。

### 7.2 diag（a/b/c 原始摘要）

```text
dispatch.diag 目标=…/mods/pig2mod-1.20.1-2.8.2.jar sha256=ff64c9a6a0c3… jars=3 nested=2 skipped=0
dispatch.diag probe.load attempted=126 loaded=107 failed=19（Class.forName initialize=false；不执行静态初始化…）
dispatch.diag discovered=132 eligible=125 rejected=7 missing=0
dispatch.diag modifiable eligible=125 loaded=108 modifiable=1:108 not-loaded=17（not-loaded 没有 Class 对象…）
carrier bootstrap=[] premain=[kakiku/MyAgent(manifest)] lps=[kakiku/pig2mod/xform/MyXformService,kakiku/pig2mod/MyAttacker,…] mod=[]
carrier.lps.launch=[kakiku/pig2mod/xform/MyXformService]（ModLauncher 的 launch 服务实现…）
carrier.manifest premain=[kakiku/MyAgent@nested:6c810f18f4d6]（清单声明；不等于已加载…）
```

**a) modifiable**：`108/125 eligible` 已加载且全部 `modifiable=1`；**没有一个已加载类
被 JVM 判成 `unmodifiable`**。其余 `17` 个 eligible 是 `loaded=0`，逐类原因如下
（`probe.load.fail` 原文，冒号后是缺失的宿主类）：

| 类 | identity | 加载失败原因 |
| --- | --- | --- |
| `kakiku/pig2mod/MyHelperRender0` | outer | `NoClassDefFoundError:net/minecraft/client/renderer/entity/EntityRenderer` |
| `kakiku/pig2mod/entity/MyModel` | outer | `NoClassDefFoundError:net/minecraft/client/model/EntityModel` |
| `kakiku/pig2mod/entity/Pig1` | outer | `NoClassDefFoundError:net/minecraft/world/entity/animal/Pig` |
| `kakiku/pig2mod/entity/Pig1Renderer` | outer | `NoClassDefFoundError:net/minecraft/client/renderer/entity/PigRenderer` |
| `kakiku/pig2mod/entity/Pig2` | outer | `NoClassDefFoundError:net/minecraft/world/entity/monster/RangedAttackMob` |
| `kakiku/pig2mod/entity/Pig2Renderer` | outer | `NoClassDefFoundError:net/minecraft/client/renderer/entity/PigRenderer` |
| `kakiku/pig2mod/entity/Snowball2` | outer | `NoClassDefFoundError:net/minecraft/world/entity/projectile/Snowball` |
| `kakiku/pig2mod/map/MySortedArraySet` | outer | `NoClassDefFoundError:net/minecraft/util/SortedArraySet` |
| `kakiku/pig2mod/mixin/MxItemStack` | outer | `NoClassDefFoundError:net/minecraftforge/common/extensions/IForgeItemStack` |
| `kakiku/pig2mod/mixin/MxServerLevel` | outer | `NoClassDefFoundError:net/minecraft/world/level/Level` |
| `kakiku/MyAgent$1$1$1` | nested:6c810f18f4d6 | `ClassNotFoundException`（外层 ModuleClassLoader 看不到内嵌 jar） |
| `kakiku/MyAgent$1$1` | nested:6c810f18f4d6 | 同上 |
| `kakiku/MyAgent$1` | nested:6c810f18f4d6 | 同上 |
| `kakiku/MyAgent` | nested:6c810f18f4d6 | 同上 |
| `kakiku/MyLib3` | nested:6c810f18f4d6 | 同上 |
| `kakiku/MyLib0$1` | nested:e845e92eec37 | 同上 |
| `kakiku/MyLib0` | nested:e845e92eec37 | 同上 |

结论：`modifiable=0` 的 17 个类**不是** JVM 拒绝，而是本机专用服上根本加载不出来：
前 10 个依赖 client-only / 专用服缺失的宿主类，后 7 个在外层 `ModuleClassLoader` 的
模块 classpath 里不存在（pig2 自己的 agent/lib0 加载器没有起来）。另有
`Pig1Model`/`Pig2Model` 同样加载失败，但它们本来就因 `no-methods` 被拒，不在 125 个
eligible 里。**在真机上"让它们可执行"需要 pig2 自己的加载链起来**，见 §7.4。

**b) loader / codeSource / 内嵌归属**：108 个 eligible 已加载类（加上 5 个 rejected 已加载类，
共 113 个 Class 对象）的 `loader=cpw.mods.cl.ModuleClassLoader`、
`codeSource=<pig2 jar 绝对路径>`、`sourceMatch=exact`，均非空；7 个内嵌类即使未加载也都有
`identity=nested:6c810f18f4d6` 或 `nested:e845e92eec37`，即"能归到 nested:<sha12>"。
`sourceMatch` 对未加载类保持 `-`（没有 CodeSource 可核），不以猜测填充。

**c) carrier**：
`lps` 非空且 `MyXformService` 排第一（`carrier.lps.launch` 再单独列一次）；
`premain=[kakiku/MyAgent(manifest)]`，来自
`assets/pig2mod/libs/pig2_agent.jar` 的 `Premain-Class: kakiku.MyAgent`。
`MyAgent` 没有真正加载（`loaded=0`），所以带 `(manifest)` 后缀并在 `carrier.manifest`
里写明"不等于已加载"——这是本机能做到的最强证据，不把清单声明冒充运行期载体。
此外 `mod` 为空、`bootstrap` 为空：已加载的外层 pig2 类都从 ModLauncher 的模块层进来；
7 个 nested 类属于内嵌 jar 自己的加载链，本条专用服上该链没有启动，所以只留 `identity`。

### 7.3 d) 无 agent 对照（计划一致性）

同一 jar、同一启动布局，仅把 agent 换成 `-Dstar_sword.poc.agent=0`：

```text
dispatch.diag discovered=132 eligible=125 rejected=7 missing=0
dispatch.diag modifiable eligible=125 loaded=0 modifiable=1:0 not-loaded=125
carrier bootstrap=[] premain=[kakiku/MyAgent(manifest)] lps=[] mod=[]
dispatch.hollow 计划 discovered=132 eligible=125 rejected=7 missing=0 methods=993
```

对照有 agent 的 `132/125/7/0` 与 dryrun `125 类 / 993 方法`，**四指标与计划完全一致**。
差异只在"可执行性列"：无 agent 时 Instrumentation 不接通，`loaded=0`、无法判定
`modifiable`，但 `discovered/eligible/rejected/missing` 与逐类 reject 理由不变。
这证明 **`hollow` 计划按字节判定，不依赖 Instrumentation 是否存在**。

### 7.4 版本门探针（只诊断，不绕过）

用与 pig2 `MyLib2.checkForgeVersion()` 完全相同的公式
（`java.class.path + jdk.module.path`，要求含 `1.20.1-47.` 且不含 `neoforge`），在等价服
启动前用探针打印：

```text
# 标准专用服布局（无 -cp；win_args 只给 -p）
java.class.path.length=1
java.class.path.sample=.
jdk.module.path.length=1164
jdk.module.path.sample=<home>\…\libraries\cpw/mods/bootstraplauncher/1.1.2/…;<home>\…\securejarhandler…;…(4 entries)…
contains(1.20.1-47.)=false
contains(neoforge)=false
gate=FAIL reason=missing 1.20.1-47.

# ForgeGradle/dev 布局（-cp 完整 legacy classpath）
java.class.path.length=13001
contains(1.20.1-47.)=true
contains(neoforge)=false
gate=PASS reason=-
```

结论：**缺的是 `1.20.1-47.`，不是含 neoforge**。Forge 安装器的 `win_args.txt` 把真实
classpath 放在 `-DlegacyClassPath` 里，而 `-p` 模块路径只有
bootstraplauncher/securejarhandler/asm/JarJar，`java.class.path` 只有 `.`；pig2 的
`checkForgeVersion()` 不读 `-DlegacyClassPath`，所以在标准专用服布局上必然抛
`This Pig2 mod is only for Forge-1.20.1.`，`MyXformService` 的静态初始化失败，
`MyAgent`/`pig2_lib0` 的加载链也不会启动。

**没有**为了让它激活而改 jar、改引导类或加 `-Djava.class.path`。作为反证，只用
`-cp`（ForgeGradle/dev 布局）让门通过后，pig2 会去改 Forge 引导类，服务器在
`ImmediateWindowHandler.updateModuleReads` 处崩：

```text
Exception in thread "main" java.lang.RuntimeException: java.lang.BootstrapMethodError: bootstrap method initialization exception
Caused by: java.lang.invoke.LambdaConversionException: MethodHandle(Method)String is not direct or cannot be cracked
    at …ImmediateWindowHandler$DummyProvider.updateModuleReads(ImmediateWindowHandler.java:146)
```

（取证：`build/pig2-diag/baseline.log`，1056 行，未到 `Done (`。）

**可行性的最终判定**：

| 布局 | pig2 服务 | 活 pig2 可执行性 |
| --- | --- | --- |
| 标准专用服（`win_args`，本机实际布局） | 版本门拒绝，服务未激活 | **否**：`MyAgent`/`MyLib0`/client 类加载不出来 |
| dev `-cp` 布局（门能过） | 激活后改引导类 | **否**：服务器启动崩溃 |
| "条件" | 只有真实 Forge 1.20.1-47. 专用服布局把版本串放进 `java.class.path` 且不触发上述崩溃 | 本机无法满足；不修改对手、不绕门 |

因此本机专用服的结论是 **否**（不是"条件成立"）。`diag` 的字节级计划（132/125/7/0）
仍然有效，因为它不依赖 pig2 激活；但"每个 eligible 都真的可 redefine"在 17 个未加载
类上**无法在本机证明**，已逐类列出原因，不用 `modifiable=1` 假装通过。

### 7.5 验收对照

| 项 | 结果 |
| --- | --- |
| A. agent 起得来 | `-agentpath` build-241 + `-javaagent mode=probe`；`/starsword agent status` = `NATIVE + Java 钩子 / STARTUP_AGENTPATH / ACTIVE` |
| B-a. eligible 可改性 | `108/125` 已加载且全 `modifiable=1`；`17` 未加载，逐类原因见 §7.2；无 JVM `unmodifiable` |
| B-b. loader/codeSource/内嵌 | eligible 已加载的 108 个均非空（`ModuleClassLoader` + pig2 jar）；7 个内嵌类有 `identity=nested:<sha12>` |
| B-c. carrier | `lps` 含 `MyXformService`（`carrier.lps.launch`）；`premain` 含 `MyAgent(manifest)`；不再全空 |
| B-d. 计划一致性 | 无 agent 与有 agent 均为 `132/125/7/0`；dryrun 均为 `125 类 / 993 方法` |
| C. 版本门 | 缺 `1.20.1-47.`（非 neoforge）；活 pig2 可行性 = **否**；未改 jar/引导类/`-Djava.class.path` |
| 禁止项 | 未执行 `--confirm`、未真打 pig2、未动 `dist/` |


---

## 8. native 命令通道（B1–B4，2026-12-14）

> 目的：把「打空 / 恢复 / 深度移除 / 容器重建 / 事件重注册」下沉到 native，
> 避免我们的 mod 类被对手清空后，Java 侧连下发命令的通道一起失效。
> 文件式请求/响应，**不做 JNI 反向绑定**。

### 8.1 目录与文件

```text
config/star_sword/nativecmd/
├─ <seq>.cmd.tsv     Java 写：第一行 pid=<本进程 pid>，其后每行一条命令
└─ <seq>.res.tsv     native 原子写（先 .tmp 再 rename）：ok/count/done/failed/reason + 逐类结果
```

- Java 侧：`dispatch/NativeCmdClient`。序号 = 目录内已有最大序号 + 1，绝不覆盖历史；
  写入用临时文件 + 原子移动；只处理本进程写出的命令（首行 PID）。
- native 侧：`native/starsword_jvmti/src/ss_nativecmd.c`，每 `nativecmdms`（默认 50ms）扫一次，
  只处理启动基线之后的新序号；PID 不匹配/坏行拒绝并写失败结果，**绝不执行**。
- 结果文件不删除：与 native 日志一起作为现场/离线证据。

### 8.2 命令集合（首期）

| 命令 | 参数 | 说明 |
| --- | --- | --- |
| `hollow` | `<class1,class2,...>`（≤50） | native 侧先 `RetransformClasses` 抓当前 applied 字节（只抓不改），再 `ss_hollowgen` 生成并 `RedefineClasses` |
| `restore` | `<class1,...>` | 用内存缓存的原字节 redefine 回去；没缓存 ⇒ 该类 `reason=undo-unavailable` |
| `deepremove` | `<entityUuid>` `<KILLED\|DISCARDED>` | 从 `ServerLevel` 实体表里移除；首期只支持主世界/单维度 |
| `swapcontainer` | `<entities\|sections>` | 交换实体/区块容器；交换后校验 runtime class，失败自动回滚 |
| `rereg` | 无 | 重新注册我方事件监听器 |
| `status` | 无 | 只读状态（缓存类数/预算） |
| `panic` | 无 | 解封：恢复全部 restore 缓存 + rereg + 关屏 + 恢复标题 |

入口：`/starsword dispatch native ...`（OP 4）。危险命令必须带 `--confirm`，
默认只打印计划；`status`/`rereg` 只读可直接执行。

### 8.3 结果格式

```text
pid=<pid>
seq=<seq>
cmd=<name>
ok=<0|1>
count=<n>
done=<n>
failed=<n>
reason=<token 或空>
ms=<n>
class=<fqcn>	ok=<0|1>	reason=<token>	bytes=<n>	undo=available|unavailable
...
stat	cache=<n>	hollow=<n>	budget=<n>
```

`/starsword dispatch status` 汇总最近结果与 `submitted/done/failed`；native 日志事件：
`nativecmd.begin/done/fail`、`nativecmd.hollow`、`nativecmd.restore.capture`、
`nativecmd.restore`、`nativecmd.rereg`、`events.restored`、`nativecmd.panic`、`swap.rollback`。

### 8.4 安全边界

1. **PID 门**：命令文件首行必须是本进程 PID；native 用 `GetCurrentProcessId()` 校验，
   不匹配整份拒绝（`nativecmd.skip seq=N reason=pid-mismatch`）。
2. **只认本通道形状**：文件名必须是 `<数字>.cmd.tsv`，大小 ≤ 2 MiB，PID 行缺失/坏行拒绝。
3. **类归属再校验**：native 侧对 `hollow/restore` 再拒平台/我方类；Java 侧
   `NativeCmdClient.validate` 先拒一次（平台/我方/非法类名/超 50 类）。
   **不能任意类名随意打空**：只有通过两层白名单的类才进入执行。
4. **预算**：native 每 50ms 最多 1 个类、每条命令最多 50 类；逐类失败隔离，绝不卡死主循环。
5. **无文件零动作**：目录不存在/没有新命令时不建线程外的额外动作、不写任何文件。

### 8.5 hollow / restore 对称（B2）

- `hollow`：先对目标类做一次 `RetransformClasses`，在 `ClassFileLoadHook` 里
  **只抓不改**并缓存原 applied 字节（只在内存，不落盘）；然后生成打空字节并
  `RedefineClasses`。抓不到原字节 ⇒ 仍然 hollow，但结果标记 `undo=unavailable`。
- `restore`：用缓存字节 redefine 回去；缓存只放内存，**进程退出即失效**，
  与「重启即撤销」的语义一致。
- 顺序保证：先抓后改，所以同一命令内 `restore` 永远能回到 hollow 前的那一版。

### 8.6 deepremove / swapcontainer（首期最小可用）

- 入口对象由 `dispatch/NativeCmdBridge.SERVER_LEVELS`（静态字段）提供，native 直接
  JNI 读字段/调 `Map.remove`，**不构造新实例、不调用对手的 Java 包装方法**。
- deepremove：按 UUID 依次尝试 `entityTickList.active` / `byUuid` /
  `visibleEntityStorage.byId` / section 表；字段名同时尝试官方名与 SRG 名。
- swapcontainer：`Unsafe.allocateInstance` + 逐字段拷贝后交换；交换后校验 runtime class
  是 vanilla 容器名，否则自动换回并记 `swap.rollback`。
- **首期只支持主世界/单维度**；资源/失败路径可离线验收，成功路径**未在真机验证**。

### 8.7 事件重注册（B4）

- 启动期 `StarSwordMod` 把「监听器对象 + `MinecraftForge.EVENT_BUS` + 预期监听器数」
  写入 `NativeCmdBridge` 的静态字段；native 通过 `GetLoadedClasses` 找类并读静态字段
  （不依赖 JNI 反向绑定）。
- `rereg`：调 `IEventBus.register(Object)`；native 每 2s 自检一次
  `getListenerCount()`，少于预期就自动重注册并记 `events.restored`。
- **边界**：如果我们的监听器类本身被掏空，重注册只能得到 no-op；这时 native 记
  `events.restore.noop` 并报警，**不假装恢复**。详见 `docs/health-defense.md`。

### 8.8 默认值与回滚

| 项 | 默认 | 备注 |
| --- | --- | --- |
| 命令通道 | **启用** | 无命令文件时零动作；`-Dstar_sword.nativecmd.enabled=false` 关闭 |
| 目录 | `config/star_sword/nativecmd` | `-Dstar_sword.nativecmd.dir=<path>` |
| 扫描周期 | 50ms | native 选项 `nativecmdms`（50..5000） |
| 回滚 | **重启进程** | hollow 只在内存；`restore` 命令可撤销但依赖内存缓存 |

---

## 9. 控制面 ctrl.*（D 段，2026-12-14）

复用 native 文件命令通道；状态表见 `docs/mechanic-panel.md`「控制面」。

| 命令 | 参数 | 结果 |
| --- | --- | --- |
| `ctrl.set` | `<id>` `<value>` | `ok=1` + 一行 `ctrl` 行；未知 id ⇒ `reason=unknown-id` |
| `ctrl.get` | `<id>` | `ok=1` + 一行 `ctrl` 行 |
| `ctrl.dump` | 无 | `snapshot` 行 + 全部 `ctrl` 行 |

`ctrl` 结果行：
```text
ctrl	<id>	<bool|num>	<value>	<updatedAtMs>	<by>
snapshot	<version>	<pid>	<count>	<atMs>
```

事件：`ctrl.set id=… old=… new=… by=java`、`ctrl.reload changed=N skipped=M`、
`ctrl.reload.skip id=… reason=…`、`ctrl.refuse reason=unknown-id|bad-value`、
`nativecmd.refuse reason=switch-off|budget|target switch=…`。
选项：`ctrl=<path>`（默认 `config/star_sword/mechanic.state.tsv`）、`ctrlms=200`、`ctrlbudget=3`。