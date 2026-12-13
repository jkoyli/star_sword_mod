# 管理员定向处置（dispatch）

> 适用版本：2.4.0 开发线 · 2026-12-13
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

### 2.1.1 diag（P0，只读）

`/starsword dispatch diag <jar-sha|jar-path> [--prefix p]` 不重转换、不写字节，输出：

1. **jar 组展开表**：外层 + **任意相对路径**下的 `*.jar`（递归，深 4 / 单层 32MB / 总 8 个）；
   每行给相对路径 / SHA-256 / 类数 / `identity=outer|nested:<sha12>`；
2. **跳过清单**：`skip nested <相对路径> reason=<versioned-jar|no-classes|too-large|too-deep|too-many|read-failed>`；
   已知不是模组的条目（`META-INF/versions/**`、无 class 的 jar）不静默丢；
3. **逐类一行**：`class / loader / codeSource(normalized) / identity / sourceMatch /
   modifiable / inActiveTsv / inPersist / fromNested / methods / eligible / reason / forceRequired`。
   `sourceMatch`：`exact`（外层路径相等，或内嵌路径/SHA 精确命中）、`path-only`（内嵌路径像但
   SHA 未确认）、`unverified`（临时解包/无法归属；若类名在 persist 清单里则由软告警放行）、
   `refused`（外层不匹配）；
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
     看每行的 `inActiveTsv/inPersist` 列。
5. **载体分类**：`carrier bootstrap=[…] premain=[…] lps=[…]`，按加载器与 CodeSource 判断，
   不按类名。`bootstrap` = 加载器为 null；`premain` = 系统/AppClassLoader；`lps` = ModLauncher
   transform/LaunchPlugin 加载层。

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
- 真机验收在 workspace 等价服（`build/dispatch-server`）完成，不是 `C:\mcv` 原服；本轮保留该目录与
  RCON/日志作为取证，不写入 `dist/`；pig2 版本门导致其 TransformationService 未激活，见 §6.1。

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

### 6.2 a) diag（真机 RCON，路径脱敏，完整逐类行见服务器
`logs/star_sword_mod_1785589476.log`）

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
