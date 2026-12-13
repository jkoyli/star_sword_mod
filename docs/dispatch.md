# 管理员定向处置（dispatch）

> 适用版本：2.4.0 开发线 · 2026-12-13
>
> 状态：B1/B2/B3/B4 代码完成；B3 **native CFLH 已落地**（优先在 C 侧生成打空字节，失败回退 Java 预生成/原字节）；
> B7 离线回归 83 checks；B6 夹具 D1–D5 已在 workspace 等价 Forge 1.20.1 专用服实跑（不是 `C:\mcv` 原服），
> 证据见 `_research/04-证据/logs/2026-12-13-dispatch与打包.md`。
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
/starsword dispatch hollow <jar-sha|jar-path> [--prefix p] [--dryrun] [--confirm] [--force]
/starsword dispatch hollow --classes a,b,c [--dryrun] [--confirm] [--force]
/starsword dispatch swapcontainer <--entities|--sections> [--dryrun] [--confirm]
/starsword dispatch status
```

权限：OP level 4。默认命令面共 **5 条**（`list` / `hollow` / `hollow --classes` / `swapcontainer` / `status`），
**不含 `loadclass`**。

> 验收专用命令 `/starsword dispatch loadclass` **默认不注册**，只有显式
> `-Dstar_sword.dispatch.testload=true` 时才挂上，help 也不显示（见 §2.4）。
> 生产命令面不提供任意 `Class.forName + 静态方法反射` 的后门。

### 2.1 list

按 `CodeSource` 分组，显示 jar 路径 / SHA-256 / jar 内 class 数 / 已加载数。
排除平台类、我方类与我方 agent 自带 shaded 类。Forge 1.20.1 的 SecureJar 把模组类暴露成
`union:/<jar>%23<id>!/` 伪 URL，这里会还原成磁盘 jar 路径后再分组/算 SHA（否则模组 jar 全部不可见）。

### 2.2 hollow

- 目标集合 = `getAllLoadedClasses()` 中 `CodeSource` 命中目标的类；
- 每个类跳过 `<init>`/`<clinit>`、abstract/native/synthetic/bridge；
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

### 2.3 加载期兜住（B3，native CFLH）

`hollow <jar>` 执行分两段：

1. **已加载类**：逐个 `Instrumentation.redefineClasses` 写打空字节（B2）；
2. **未加载类预生成**：按 tick 扫描目标 jar 的全部 class，用同一套 ASM 规则（`HollowPatcher.patch(loader, bytes)`）
   生成打空字节，过结构校验后写到：

```text
config/star_sword/hollow/
├─ active.tsv                 # pid + jar + sha256 + class 清单
└─ classes/<a/b/C>.class      # 预生成的打空字节
```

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
  `dispatch.loadhollow class=… methods=M bytes=K source=nativeGenerated count=N`；
- 生成失败：记 `dispatch.loadhollow.fail class=… reason=… action=failOpen`，然后**回退读取**
  上述 Java 预生成文件（旧 fallback）；仍失败才原样放行，绝不让类加载失败；
- 平台/我方类在 native 侧再拒一次；名字含 `..`/盘符/反斜杠一律拒绝；
- VMDeath 记 `dispatch.loadhollow.summary active=… hits=… generated=… fallback=… genfails=…
  missing=… fails=… refused=…`。

**实现方式（如实说明）**：native 现在会自己生成方法体，Java 预生成仍保留为 fallback/对照；
两套规则同一判据（见 `HollowPatcher` / `ss_hollowgen.c`），生成后都要求结构不变。
`max_stack` 按返回类型取最小安全值：void=0、long/double=2（各占两个栈单位）、其余=1。
native 侧选项 `hollowdir=<目录>` 不变，默认 `config/star_sword/hollow`（相对进程工作目录）。

`--classes` 模式只支持已加载类：无法用一个 jar 身份做整体兜底，因此**不**下发加载期打空。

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
javac -encoding UTF-8 -cp "build/classes/java/main;<asm-9.5.jar>;<asm-tree-9.5.jar>" -d build/tools-test tools/DispatchTest.java
java -cp "build/tools-test;build/classes/java/main;<asm-9.5.jar>;<asm-tree-9.5.jar>" DispatchTest
```

`DispatchTest` 覆盖目标分类/平台拒绝/launch force/确认门/预算/SHA/类名解析/结构校验/真实 ASM 打空/
`union:` CodeSource 解析/`active.tsv` PID 门/预生成 jar 管线，共 **83 条断言**。

## 5. 未做与边界

- native 返回的是 **Java 预生成字节**，不是 native 现场生成；native 侧只负责加载期替换；
- native 对平台/我方类的 `refusedName` 只计数（`s_refused`）、不写 `dispatch.loadhollow.fail`；
  `fail` 只用于真正读取/分配/坏字节失败，VMDeath summary 同时给出 `fails` 与 `refused`；
- `--classes` 模式不下发加载期打空；需要兜住时请点名 jar；
- 只保证"目标自己的代码被掏空后不能再改别人"；**不逐类回滚**目标此前对别的模组类做过的修改；
- `--sections` 已换 lookup + sectionStorage + levelEntityGetter 三件套；但**失败注入回滚未实测**
  （只验证了成功路径与 `restored=0..3/3` 代码路径）；异步 chunk 队列在极端负载下的交互未压测；
- 容器重建是共享结构，换完后其它模组看到的是新容器；只对本次进程生效；
- `loadclass` 是测试门控命令（默认不注册），不属于生产命令面；
- native DLL 变更需要重启服务器才能重新加载（Windows 会锁 DLL）；
- 真机验收在 workspace 等价服（`build/dispatch-server`）完成，不是 `C:\mcv` 原服；夹具与临时配置已清理。
