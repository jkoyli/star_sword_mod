# selftest —— 纯 JDK 的 M0 真实联调自测

本目录用**一个普通 JDK17 JVM**（不含任何第三方类/游戏/模组）验证 native agent 的 attach 通道与探针能力。
目标 JVM 侧只有 4 个自写类，全部在本目录内编译，不依赖仓库其它模块。

## 文件

| 文件 | 作用 |
| --- | --- |
| `src/starsword/selftest/DummyMain.java` | 目标 JVM：打印 PID/READY 后等标记文件；标记出现后**在 hook 注册之后**加载 `Sample`/`SampleAux` |
| `src/starsword/selftest/Sample.java` | 采样类之一，`flag()` 返回 `false`；`allow()` 方法体非空（运行期字节回读断言用） |
| `src/starsword/selftest/SampleAux.java` | 第二个采样类（多产生一条 load 期 hook.callback） |
| `src/starsword/selftest/AttachMain.java` | **外部** attach 进程：JDK Attach API `VirtualMachine.attach(pid).loadAgentPath(dll, options)` |
| `run-m0-selftest.ps1` | M0 编排 + 断言脚本（编译、起目标 JVM、起外部 attach、写标记、断言日志、清理） |
| `src/starsword/selftest/M2TargetMain.java` | M2 目标 JVM：等 attach 后加载/调用合成类 Guard，打印行为 |
| `run-m2-selftest.ps1` | M2 通用端到端：load 期替换/行为翻转、retransform 路径安全拒绝、错指纹拒绝 |
| `run-dump-selftest.ps1` | 运行期字节导出：`dumpdir`/`dumpclasses` -> `.class` + `.sha256` sidecar + `dump-index.tsv` 断言 |
| `run-check-selftest.ps1` | 运行期已加载类字节回读：`checkClasses`/`checkDelay` -> `check.class`/`check.bytecodes`/`check.done` 断言 |
| `src/starsword/selftest/M4TargetMain.java` / `M4Box.java` | M4 目标 JVM：静态字段/方法 + 实例类 `M4Box`，打印 `STATE` 供 JNI 读写断言 |
| `run-jniops-selftest.ps1` | M4 端到端：`jniops`/`jniopsAt` -> get/set static+instance field、call static+instance、失败容错、目标 STATE 断言、等待类成功/超时、`jniopsRepeat` 多时刻快照（`jniops.run` x N） |
| `src/starsword/selftest/TamperAgent.java` / `TamperAttachMain.java` / `WatchdogTargetMain.java` | M5 夹具：java agent 模拟"对手覆盖回原始字节"（`mode=retransform` / `mode=redefine`）、外部 loadAgent、长跑目标 JVM |
| `run-watchdog-selftest.ps1` | M5 端到端：`watchdog` -> tamper 覆盖（retransform / redefineClasses）-> `patch.reapply` 顶回 -> 最终行为仍为补丁值；含 redefine 控制组；`-Injection attach|startup` |
| `run-verify-selftest.ps1` | M-E 端到端：`baselineDir` + `verify` + `restore` -> tamper 改方法体 -> `verify.drift` -> `restore.done` -> 行为回到基线值；含 `restore=0`/`verify=0`/无基线对照组；`-Injection attach|startup` |
| `src/starsword/selftest/inv/{A,B,Holder,InvariantTargetMain}.java` | M-E-b/M-E-c 夹具：结构身份对象（A/B）、`Holder`（marker/map/counter）、长跑目标 JVM（打印 BASELINE/STATE，按标记触发篡改/还原/整只引用替换） |
| `run-invariant-selftest.ps1` | M-E-b/M-E-c 端到端：`invariants` + `invariantms` 周期检测 -> `invariant.tick`/`drift`/`recovered`/`error`；restore 列 -> `invariant.baseline`/`invariant.restore`/`invariant.restore.limit`；含 ok/drift/error/off/badFile + 5 组恢复用例；`-Injection attach|startup` |
| `run-fieldwatch-selftest.ps1` | E6(+A) 端到端：`fieldwatch`/`fieldguard`/`fieldreport`/`fieldbackup` -> 受保护对象字段被写 -> native 回写；清空 Java 侧集合同步后被 native 备份灌回；未受保护对象不误写；**14 项检查** |
| `run-ticktrigger-selftest.ps1` | E6-B 端到端：`tickmethod`/`tickthread`/`tickbridge` -> MethodEntry 只在声明线程上开启 -> JNI 调 Java bridge；其它线程不触发；**9 项检查** |
| `hollowgen/` | B3 native 打空生成器：`run-hollowgen-selftest.ps1` 离线验证（Fixture/构造器/默认值/结构）；`run-native-hollow-selftest.ps1` 用真实 JVM + `-agentpath` 验证 CFLH 命中 `source=nativeGenerated` 与生成失败回退 `source=preGenerated fallback=1` |

## 运行

```powershell
cd native\starsword_jvmti
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-m0-selftest.ps1 -Keep
# 期望最后一行：SS_JYMTI M0 SELFTEST OK
```

- 默认使用已构建好的 DLL（原生工具链产物）；加 `-Build` 会先调工具链脚本重新构建。
- `-Keep` 保留 `%TEMP%\starsword_jvmti_m0`（class/日志/控制台输出）便于排查。
- 目标 JVM 的 agent options 由脚本生成：
  `log=<绝对路径>,sampleprefixes=starsword.selftest.,maxPerClass=3,maxTotal=500,retransform=starsword.selftest.DummyMain`

## B3 native 打空生成器（hollowgen，不需要启动 agent）

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\hollowgen\run-hollowgen-selftest.ps1
# 期望最后一行：HOLLOWGEN SELFTEST OK (methods=9)
```

该脚本只用 `javac` + `gcc`：把 `Fixture.java` 编译成原始 `.class`，由独立 harness 直接链接
**与最终 DLL 同一份** `src/ss_hollowgen.c` 生成新 `.class`，再用 JDK 加载生成类断言
构造器仍执行、各方法返回默认值、void 不再改状态，并用 `HollowStructure` 指纹 + `javap -p -s`
确认结构不变。它不验证 CFLH/PID 门/真机加载，那些属于集成验证。

真实 JVM 的 CFLH 集成（需要先有 `build-gen\starsword_jvmti.dll`）：

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\hollowgen\run-native-hollow-selftest.ps1
# 期望最后一行：NATIVE HOLLOW SELFTEST OK
```

它用 `-agentpath` 启动纯 JDK 目标 JVM，等目标打印 PID 后写 `active.tsv`（PID 门）+ 预生成标记，
再让目标加载类：`LateTarget.probe()` 必须从 42 变成 0，日志必须出现
`source=nativeGenerated`；`FallbackOnly`（只有构造器）则验证生成失败后回退
`source=preGenerated fallback=1`，类加载不失败。

## 断言内容（M0）

1. 目标 JVM 正常启动并打印 `READY`（纯 JDK dummy，无第三方依赖）；
2. 外部进程 `loadAgentPath` attach 成功（不是 self-attach）；
3. agent 日志顺序：`agent.start` -> `agent.getenv ok=1` -> `caps.result` -> `agent.ready` -> `classes.summary`；
4. `caps.result` 里 `classHook=1` / `retransform=1` / `getBytecodes=1`；
5. `classes.prefix` 显示 `starsword.selftest.` 命中计数 ≥1；
6. `hook.callback` ≥2 条，且每条都有 `seq` / `name=starsword.selftest.*` / `len` / `sha256=<64hex>`；
7. attach 后目标 JVM 仍存活（未崩溃）。

## 为什么这样设计时序

`ClassFileLoadHook` 只对 hook **注册之后**发生的类加载/retransform 生效。若采样类在 attach 前就加载完，
就收不到 `mode=load` 的回调。因此：

- `retransform=starsword.selftest.DummyMain`：DummyMain 在 attach 前已加载，用 retransform 强制产生
  一条 `mode=retransform` 的 `hook.callback`（不依赖 `can_generate_all_class_hook_events`）；
- 写标记文件后目标 JVM 才 `Class.forName("...Sample")`：产生 `mode=load` 的 `hook.callback`。

## M2 通用端到端（已实现）

夹具：`native/selftest/`（另一个工具生成，只读使用；缺失时脚本会自动调 `make-fixture.ps1`）。

```powershell
cd native\starsword_jvmti
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-m2-selftest.ps1 -Keep
# 期望最后一行：SS_JYMTI M2 SELFTEST OK
```

三个用例（全程中性名 `starsword.selftest.Guard`，无任何真实模组名/方法名/指纹）：

| 用例 | 路径 | 期望 |
| --- | --- | --- |
| load-path | attach 之后才首次加载目标类 | `patch.apply mode=load`；行为 `allow=false limit=1 untouched=5` -> `allow=true limit=42 untouched=5` |
| retransform-path | 目标类在 attach 前已加载，attach 时 `retransform=` 触发重转换 | `retransform.begin/done ok=1` + `hook.callback mode=retransform`；JVMTI 传的是**当前类定义的重构字节**（SHA 不等于磁盘原字节），因此按指纹**安全拒绝**（`patch.reject refuse=1`），行为保持不变 |
| reject-wrong-sha | 复制 patchDir 并篡改 manifest 的 `origClassSha256`（前 12 位内改 1 个字符） | `patch.reject ... refuse=1`、无 `patch.apply`、行为保持 `allow=false limit=1` |

> **retransform 字节语义（实测结论）**：`RetransformClasses` 触发的 ClassFileLoadHook 收到的是
> "当前类定义的重构字节"，通常不等于磁盘 class 文件的 SHA-256。所以 patchDir 的 orig 指纹只对
> **load 期**可靠；retransform 路径会安全拒绝而非误替换。若要在 retransform 上打补丁，spec 里的
> orig 指纹必须按重构字节生成（运行者责任）。

## 运行期字节导出（dumpDir / dumpClasses）

```powershell
cd native\starsword_jvmti
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-dump-selftest.ps1 -Keep
# 期望最后一行：SS_JYMTI DUMP SELFTEST OK
```

流程：目标 JVM 等标记文件 -> 外部进程 `loadAgentPath` 注入 DLL（options 带
`dumpdir=<临时目录>,dumpclasses=starsword.selftest.,retransform=...DummyMain`）-> attach 时
retransform DummyMain（导出 `mode=retransform`）-> 标记文件出现后目标 JVM 加载 Sample/SampleAux
（导出 `mode=load`）。

断言（全部基于文件内容，不硬编码字节指纹）：

1. dump 目录出现 `.class`（`CAFEBABE` 魔数）与 sidecar `<.class>.sha256`；
2. sidecar 的 SHA-256 == `.class` 文件字节的 SHA-256（`Get-FileHash` 校验）；
3. `dump-index.tsv` 每行 5 列 TAB：sha256 / mode(load|retransform) / internalName / length /
   isa=<...>；sha 与 sidecar 一致、length 与文件大小一致、isa 与 mode 一致；
4. index 同时含 `mode=load` 与 `mode=retransform` 行；load 期导出的 `Sample.class` 与编译产物字节一致；
5. 只导出命中 `dumpclasses` 前缀的类；agent 日志有 `dump.config ok=1` 与 `>=2` 条 `dump.file`，
   无 `dump.fail` / `dump.limit`；目标 JVM 未崩溃。

导出产物布局与字段契约见 `../PROTOCOL.md §4.3`：`<dumpDir>/<点号内部名>.class`、
`<同名>.class.sha256`（64 hex + 换行）、追加写的 `dump-index.tsv`。

## 运行期已加载类字节回读（checkClasses / checkDelay）

```powershell
cd native\starsword_jvmti
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-check-selftest.ps1 -Keep
# 期望最后一行：SS_JYMTI CHECK SELFTEST OK
```

流程：目标 JVM 等标记文件 -> 外部进程 `loadAgentPath` 注入 DLL（options 带
`checkclasses=starsword.selftest.Sample,checkdelay=1`）-> attach 之后写标记文件，目标 JVM 才加载
`Sample`（即 attach 那一刻它**还没加载**，`retransform=` 覆盖不到）-> 延迟 1 秒的 agent 线程
（JVMTI `RunAgentThread`）回读 `Sample` 所有方法的当前字节码。

断言：

1. `check.start delay=1 classes=1`（延迟回读线程已启动，不阻塞 attach 线程）；
2. `check.class name=starsword.selftest.Sample present=1`；
3. `check.bytecodes class=starsword.selftest.Sample method=allow desc=()Z len=<n> sha12=<12hex> body=<hex>`
   （`Sample.allow` 方法体非空，`len` 稳定非零）；
4. `check.bytecodes` >=2 条且每条都带 `len`/`sha12`；`check.done ok=1 present=1 bytecodes>=1`；
5. 没有 `check.class ... present=0`；目标 JVM 未崩溃。

事件/字段契约见 `../PROTOCOL.md §4.5`。

## M4 jniops（JNI 现场读写）

```powershell
cd native\starsword_jvmti
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-jniops-selftest.ps1 -Keep
# 期望最后一行：SS_JYMTI JNIOPS SELFTEST OK
```

流程：javac 编译 `M4TargetMain`/`M4Box`/`AttachMain` -> 起目标 JVM（打印 `PID`/`READY`，等 marker）->
外部进程 `loadAgentPath` 注入 DLL（options 带
`jniops=<临时 TSV>,jnioplayat=2,jniopswaitclass=starsword.selftest.M4TargetMain,starsword/selftest/M4Box`）->
写 marker -> 目标 JVM 加载目标类并按 `STATE flag=.. counter=.. big=.. label=.. box=..` 循环打印。

断言（全部基于事件字段与目标侧输出，不硬编码字节指纹）：

1. `jniops.config` / `jniops.start`（`ops`/`delay` 与脚本声明一致，`mode=RunAgentThread`，且
   `waitClasses=2 tries=0 intervalMs=1000` 反映等待类配置）；
2. 等待类成功路径：`jniops.wait.ok classes=2 tries=1 elapsedMs=<n>`（两个目标类 attach 前已加载，
   第一次轮询即命中；第二个类名故意用斜杠形式，验证点号/斜杠归一化），且该行在第一条
   `jniops.op` 之前、没有 `jniops.wait.timeout`；
3. 每个 `jniops.op` 的 `seq`/`op`/`name`/`member`/`desc`/`result=`：覆盖
   `getstaticfield`/`setstaticfield`/`getinstancefield`/`setinstancefield`/`callstatic`/`callinstance`，
   以及 `bool/int/long/string/object` 结果编码；
4. 故意坏类名产生 `jniops.op.fail ... reason=classNotFound`，其它操作继续执行；
5. `jniops.done ok=1 ops=<n> okOps=<n-1> failed=1 refs=<n> loadedTotal=<n>`；
6. 目标 `STATE` 反映 JNI 写入（字段被改、实例字段被改、方法返回符合预期），目标 JVM 全程存活；
7. 等待超时路径（第二个目标 JVM + 第二次 attach）：`jniopswaitclass=starsword.selftest.M4NeverLoadedClass`
   （永不加载）+ `jniopstries=2,jniopsinterval=100` -> `jniops.wait.timeout classes=1 tries=2
   elapsedMs=<n> action=continue`，无 `jniops.wait.ok`；随后 `jniops.op` 仍正常执行、
   `jniops.done ok=1 ops=1 okOps=1 failed=0`，目标 JVM 未崩溃（证明超时不中断整批操作）；
8. 默认单轮：未给 `jniopsrepeat` 时**恰好一条** `jniops.run index=0 atMs=<n>`（与引入多时刻快照前一致）；
9. 多时刻快照路径（第三个目标 JVM + 第三次 attach）：`jnioplayat=1,jniopsrepeat=300,jniopsrepeatcount=3`
   -> 3 条 `jniops.run`（`index=0/1/2`，`atMs` 单调递增）且每轮各一条 `jniops.done ... run=<0基>`、
   每轮操作都成功，目标 JVM 未崩溃（证明同一 attach 内可做 +1/+1.3/+1.6s 多时刻快照）。

事件/字段契约见 `../PROTOCOL.md §4.6`（等待类语义：`jniopswaitclass` / `jniopstries` / `jniopsinterval`；
多时刻快照：`jniopsrepeat` / `jniopsrepeatcount` / `jniops.run`）。

## M5 watchdog（常驻 hook 防覆盖）

```powershell
cd native\starsword_jvmti
# 方式 A：外部 attach（JDK Attach API，正常桌面会话）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-watchdog-selftest.ps1 -Keep
# 方式 B：启动期注入（-agentpath + -javaagent，无需跨进程 attach；受限沙箱/CI 用这个）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-watchdog-selftest.ps1 -Injection startup -Keep
# 期望最后一行：SS_JYMTI WATCHDOG SELFTEST OK
```

夹具：复用 `native/selftest/` 的 `Guard` + patchdir；脚本现场编译并用 `jar.exe` 打包一个
**tamper java agent**（`TamperAgent`：同时有 `agentmain`（attach）与 `premain`（`-javaagent` 启动期，
等 marker 后再动手）两个入口，支持两条覆盖路径：

- `mode=retransform`：注册 retransformable `ClassFileTransformer` 返回磁盘原始字节，再
  `retransformClasses(Class.forName(target))` 触发覆盖；
- `mode=redefine`：直接 `Instrumentation.redefineClasses(new ClassDefinition(target, bytes))`
  把已补丁类换回指定字节（正常用未补丁 class；控制组用补丁 class）。

五个用例（`-Injection` 两种方式断言一致）：

1. `retransform-on`（`watchdog=500`）：`patch.apply` 仍存在（M2 主路径未破坏）、`watchdog.start`、
   `watchdog.tick`、tamper 后出现 `patch.reapply ... refuse=0`、最后一条 `STATE GUARD` 仍为补丁后值
   （AFTER，未被覆盖），目标未崩溃；
2. `retransform-off`（不给 `watchdog=`）：`watchdog.disabled reason=notConfigured`（DEBUG）、无崩溃，
   并记录最后 `STATE` 作为对比证据（本机 JDK17 上 ClassFileLoadHook 第一层仍会拦截）；
3. `redefine-control`（无 patchdir，把**未补丁** Guard redefine 成**补丁字节**）：目标初始 BEFORE，
   redefine 后 JVM 内 `behaviorAfter=allow=true limit=42` 且 `STATE` 翻到 AFTER，
   证明 `redefineClasses` 真的改变行为（排除"redefine 没生效"的假阳性）；
4. `redefine-on`（`watchdog=1000`，把**已补丁** Guard redefine 回**原始字节**）：
   `redefineSupported=true`、tamper 打印 `TAMPER AGENT redefine ...`、最终 `STATE` 仍为 AFTER。
   **实测事实**：JDK17 HotSpot 在 hook 启用时 RedefineClasses **会经过 ClassFileLoadHook**，
   所以 `patch.reapply` 在 redefine 调用线程（`thread="tamper-agent-worker"`）内当场把补丁顶回，
   没有"行为短暂变回原值"的窗口；脚本据此断言"同步拦截"。若换成 redefine **绕过** hook 的 VM，
   脚本自动改为断言：先出现 transient BEFORE、watchdog 下个 tick 的 `patch.reapply` 把行为压回 AFTER
   （恢复延迟上限 `2*watchdogMs+3000ms`）；
5. `redefine-off`（无 watchdog）：隔离第一层——即使没有 watchdog，ClassFileLoadHook 回放仍拦截
   redefine（tamper 线程产生 `patch.reapply`，最终 AFTER）。

事件/字段契约见 `../PROTOCOL.md §4.7`；实现机制与实测结论见 `../README.md §11.7 / §13.7`。

## M-E 类字节基线 + 周期完整性检测 + 自动恢复

```powershell
cd native\starsword_jvmti
# 方式 A（受限沙箱/CI 推荐）：启动期注入（-agentpath + -javaagent，不做跨进程 attach）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-verify-selftest.ps1 -Keep
# 方式 B：外部 attach（JDK Attach API，正常桌面会话）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-verify-selftest.ps1 -Injection attach -Keep
# 期望最后一行：SS_JYMTI VERIFY SELFTEST OK
```

夹具：复用 `native/selftest/` 的合成 `Guard`（原始 = BEFORE `allow=false limit=1`；
补丁/篡改版本 = AFTER `allow=true limit=42`）。脚本现场做三件事：

1. 用**原始 Guard 字节**生成临时 `baselineDir/`：`manifest.tsv`（`internalName<TAB>sha256`）
   + `starsword.selftest.Guard.class`；
2. 编译 `selftest/src`，并用 `jar.exe` 打 **tamper java agent**（复用 `TamperAgent`，
   `mode=retransform`，把 Guard 从基线字节改写成 AFTER 字节；`-javaagent` 模式等 marker 后动手）；
3. 起目标 JVM（`WatchdogTargetMain`，打印 `RESULT`/持续 `STATE`），确认 `verify.capture` 之后
   触发 tamper，然后断言日志与目标行为。

四个用例（`-Injection` 两种方式断言一致，本机实测各 77 项全绿）：

1. `verify-on`（`baselineDir` + `verify=500,restore=1`）：`baseline.load`、`verify.start`、
   `verify.capture`（首探捕获方法字节码基线）、tamper 后 `verify.drift`、`restore.start`、
   `restore.apply`、`restore.done ok=1`；恢复延迟 `<= 3*verifyMs+4000ms`；tamper 之后最后一条
   `STATE GUARD` 回到 **BEFORE**（篡改被顶回），目标未崩溃；
2. `drift-no-restore`（`verify=500,restore=0`）：有 `verify.drift`、**没有任何 `restore.*`**，
   最后 `STATE` 保持 **AFTER**（对照证据：只检测不恢复则篡改留下）；
3. `verify-off`（`verify=0`）：`verify.disabled reason=notConfigured`（DEBUG），无 drift/restore，
   最后 AFTER（检测线程未启动）；
4. `no-baseline`（`verify=500` 但无 `baselineDir`）：`verify.disabled reason=noBaselineEntries`，
   无 drift/restore，最后 AFTER。

事件/字段契约见 `../PROTOCOL.md §4.8`；实现机制、检测语义（为什么用 GetBytecodes 而不是整类
字节 SHA）与实测结论见 `../README.md §11.8 / §13.8 / §15.23-27`。

## M-E-b / M-E-c 结构/事件不变量周期检测 + drift 自动恢复

```powershell
cd native\starsword_jvmti
# 方式 A（默认，受限沙箱/CI 推荐）：启动期注入（-agentpath，不做跨进程 attach）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-invariant-selftest.ps1 -Keep
# E6 字段写闸门（纯 JDK 夹具，-agentpath 启动，不需要跨进程 attach）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-fieldwatch-selftest.ps1 -Build -Keep
# E6-B 冗余触发（MethodEntry -> Java bridge）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-ticktrigger-selftest.ps1 -Build -Keep
# 方式 B：外部 attach（JDK Attach API，正常桌面会话）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-invariant-selftest.ps1 -Injection attach -Keep
# 期望最后一行：SS_JYMTI INVARIANT SELFTEST OK (N checks)
```

夹具：纯 JDK 合成类 `src/starsword/selftest/inv/{A,B,Holder,InvariantTargetMain}.java`
（`marker` 声明类型 Object 用于观察运行时类；`map` 声明 Map、初值 LinkedHashMap（预置 2 项）；
`counter`）。目标 JVM 打印 `BASELINE` / 持续 `STATE marker=.. mapSize=.. counter=..`，并按标记文件触发
**运行期结构篡改**：`go.mutate`（marker 换成 B / map 加一项 / counter 清零）与 `go.restore` 还原；
`go.replace`（M-E-c：marker 换 B / 整只 map 引用换成空 HashMap / counter 清零，**目标自己不还原**，
交给 native restore）。

脚本现场生成 11 组不变量文件场景（ok / drift / error / badformat / missing / restore /
restore-collection / restore-limit / restore-badspec；off 不传；restore-disabled 复用 restore 文件
+ `invariantrestore=0`），全部用 `invariants=` + `invariantms=500` 传给 native agent，用例与断言：

**M-E-b 检测（6 组）：**

1. `ok`：`invariant.start entries=5`、`invariant.tick checks=5 ok=5 drift=0 error=0`
   （带 `hookCallbacks/patchApplies/watchdogTicks` 健康计数器）、无 drift、进程不崩；
2. `drift`：篡改后 3 条 `invariant.drift`（`marker.class` `object:...A` -> `object:...B`、
   `map.size` `2` -> `int:3`、`counter` `7` -> `int:0`，含 `expected/actual/prevActual`），
   目标 `STATE` 变 B/3/0；还原后 3 条 `invariant.recovered`、tick 回到 `ok=5 drift=0`、
   STATE 回到 A/2/7；
3. `error`：一行 probe 引用不存在成员 -> `invariant.error reason=notFound`，同一 tick
   `ok=3 error=1`（其它行继续），无 drift、进程不崩；
4. `off`：不传 `invariants` -> `invariant.disabled reason=noFile`（DEBUG）、无 `invariant.tick`；
5. `badfile-format`：坏格式文件 -> `invariant.disabled reason=badFile skipped=N`、无 tick；
6. `badfile-missing`：不存在的文件路径 -> `invariant.disabled reason=badFile`、无 tick。

**M-E-c 自动恢复（5 组；目标只做 `go.replace`，恢复必须由 native 侧完成）：**

7. `restore-ok`：3 行带 `value=baseline`（marker 对象 / map 引用 / counter 标量）-> 先等到
   3 条 `invariant.baseline`，替换后 3 条 `invariant.drift`，再 3 条 `invariant.restore ok=1`
   （`after=object:...A` / `object:java.util.LinkedHashMap` / `int:7`），随后 3 条
   `invariant.recovered`、tick 回 `ok=5 drift=0`、最终 `STATE` 回 A/2/7 且目标自身**没有**
   `RESTORED` 行（证明恢复是 native 侧做的）；
8. `restore-collection`：整只 map 引用被替换成不同实现类（LinkedHashMap -> HashMap）->
   `invariant.drift map.object` -> `invariant.restore ok=1 after=object:java.util.LinkedHashMap`
   -> `invariant.recovered`，`STATE` mapSize 回 2；
9. `restore-disabled`：`invariantrestore=0` -> 有 drift、**无任何 `invariant.restore` 事件**、
   无 recovered、tick 仍 drift、进程不崩；
10. `restore-limit`：restore 动作写非基线值（无法修好）+ `invariantrestoremax=1` ->
    `invariant.restore ok=0` -> `invariant.restore.limit reason=maxAttempts`；尝试次数受上限约束；
11. `restore-badspec`：坏 restore spec（缺 desc）-> 加载期
    `invariant.error round=0 detail=badRestore`；该行仍检测但不尝试恢复；其它行照常
    `invariant.restore ok=1` + `invariant.recovered`；进程不崩。

本机实测：`-Injection startup` **153 项检查全绿**；`-Injection attach` **147 项全绿**。
事件/字段契约见 `../PROTOCOL.md §4.9`；实现机制与实测结论见 `../README.md §11.9 / §13.9 / §15.28-35`。

## JVMTI 表快照（snapshot / snapshottest / tablewatch）

```powershell
cd native\starsword_jvmti
# 默认 build-snap\starsword_jvmti.dll；-Build 用 gcc 现场重建（不覆盖 build-e6）
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-snapshot-selftest.ps1 -Build -Keep
# 期望最后一行：SS_JYMTI SNAPSHOT SELFTEST OK (N checks)
```

三组用例（全部 `-agentpath` 直启，纯 JDK 夹具 `DummyMain` + `Sample` + `SampleAux`）：

1. `snapshot=on,snapshottest=getversion`：断言 `jvmti.snapshot taken=1 size=... funcs=6` 与
   `jvmti.shield TEST ok=1 direct=err snapshot=ok`——全局 `GetVersionNumber` 槽被换成
   `NOT_AVAILABLE` 桩后，原 env 必须失败、私有快照必须成功；还断言没有 `TEST restore.fail`、
   `jvmti.version ok=1`、进程不崩。
2. `snapshot=off`：断言**没有** `jvmti.snapshot.*` / `jvmti.shield`，但 `agent.ready` /
   `classes.summary` 正常、夹具跑到 `DONE`（fail-open）。
3. `snapshot=on,tablewatch=500`：断言 `jvmti.tablewatch.start intervalMs=500`，且稳态 15s 内
   **没有** `jvmti.table.changed` / `jvmti.table.restored`（表未被篡改时保持安静）。

边界：快照只对"锁表发生在我方取快照之后"有效；对手先锁表时不做假成功（见 `../PROTOCOL.md §4.12`）。
`snapshottest` 是取证开关，发布形态保持 `none`。
