# agent（Java agent 子项目）

自附加/早注入用的**独立、无第三方模组依赖**的 Java agent jar。它由 system 类加载器加载，
不能引用模组类（模组在 ModLauncher 的 GAME 层）；Javassist 已 shade 进来，运行期不需要任何
外部类库（下面的 premain 新能力只用 JDK 基础库）。

构建：

```powershell
$env:JAVA_HOME='C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot'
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
| `mode` | `bridge` | `bridge` / `probe` / `guard` / `patch` / `native`，见下 |
| `targets` | 内置目标类集合 | `mode=bridge/probe/guard` 时的方法层目标类（点号名，逗号分隔） |
| `mapping` | 内置 fallback | 离线 named→SRG 映射表文件 |
| `patchdir` | 空（关） | 离线补丁目录（`manifest.tsv` + `classes/`），见 §2 |
| `nativeattach` | 空（关） | `auto` / `off` / `<DLL 绝对路径>`：premain 拉起 Attacher 做 native 早附加，见 §3 |
| `libOptions` | 空 | 只接受**单个** native agent option（多选项写 config 文件，见 §3） |
| `watchdog` | 15 | 方法层看门狗周期秒；`0` = 关（patch/native 模式下不启用） |

模式语义：

- `bridge`（默认）：真正的方法层注入（需要模组侧桥接类可见）。
- `probe`：只读诊断，不注入。
- `guard`：保守注入。
- `patch`：**只**安装 patchdir 变换器，不建规则表、不装方法层守卫 / watchdog / mod 桥接。
- `native`：不装 java 方法层守卫；`nativeattach`（缺省 `auto`）与 `patchdir` 仍可用——
  "premain 只当最早触发点，实际补丁交给 native agent" 的推荐形态。

`patchdir` 与 `nativeattach` 与 `mode` **正交**：例如 `mode=bridge,patchdir=...` 会在
方法层守卫之前先注册 patchdir 变换器；`mode=native,nativeattach=auto` 只做 native 早附加。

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
