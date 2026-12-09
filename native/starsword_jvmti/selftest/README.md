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
| `src/starsword/selftest/TamperAgent.java` / `TamperAttachMain.java` / `WatchdogTargetMain.java` | M5 夹具：java agent 模拟"对手覆盖回原始字节"、外部 loadAgent、长跑目标 JVM |
| `run-watchdog-selftest.ps1` | M5 端到端：`watchdog` -> tamper 覆盖 -> `patch.reapply` 顶回 -> 最终行为仍为补丁值；关闭时行为对比 |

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
powershell -NoProfile -ExecutionPolicy Bypass -File .\selftest\run-watchdog-selftest.ps1 -Keep
# 期望最后一行：SS_JYMTI WATCHDOG SELFTEST OK
```

夹具：复用 `native/selftest/` 的 `Guard` + patchdir；脚本现场编译并用 `jar.exe` 打包一个
**tamper java agent**（`TamperAgent`：`agentmain` + `ClassFileTransformer`，把目标类覆盖回磁盘原始字节后
`retransformClasses`）。

断言：

1. 用例 watchdog 开启（`watchdog=500`）：`patch.apply` 仍存在（M2 主路径未破坏）、`watchdog.start`、
   `watchdog.tick`、tamper 后出现 `patch.reapply ... refuse=0`、最后一条 `STATE GUARD` 仍为补丁后值
   （AFTER，未被覆盖），目标未崩溃；
2. 用例 watchdog 关闭（不给 `watchdog=`）：`watchdog.disabled reason=notConfigured`（DEBUG 级）、
   无崩溃，并记录最后 `STATE` 作为"无防覆盖时覆盖生效"的对比证据。

事件/字段契约见 `../PROTOCOL.md §4.7`。
