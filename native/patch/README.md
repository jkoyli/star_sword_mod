# native/patch — 通用离线补丁字节生成器（M0-C）

> 定位：给 native/JVMTI 路线（`native/starsword_jvmti`）准备**离线补丁字节**的通用工具。
> 纯 JDK 17（仅 `java.base`，无 ASM/javassist、无网络、无 C 编译器）实现：
> 读取任意 class 文件 → 精确解析 → 校验调用者提供的版本锁 → 只改目标方法 `Code` 属性 →
> 用 JDK 自带 `javap` 二次校验。
>
> **两种输入源**（同一套命令）：
> - **开发 jar**（原有模式，行为不变）：`java -cp ... PatchTool scan <jar> --spec=...`；
> - **运行期字节目录**（真机 dump 出来的松散 `*.class`，目录递归扫描、**文件名忽略**、按 class 内部名索引）：
>   `java -cp ... PatchTool scan --classes=<dumpDir> --spec=...`。
>   这是"真机 patchdir 命中"的关键：用**运行期字节**冻结 baseline / 生成 patchdir，
>   manifest 的 `origClassSha256` 就是 native agent 在 `ClassFileLoadHook` 里算出的那个 SHA。
>   详见 [§9 运行期字节工作流](#9-运行期字节工作流真机-dump--patch--patchdir)。
>
> 另有 `diff` 命令比较同一（批）class 的两份字节（SHA + 方法级差异摘要），用于对比
> load 期 vs retransform 期字节、或开发 jar 解包字节 vs 运行期 SRG 字节。
>
> **本目录不内置任何目标**：没有目标类名、方法名、目标表或基线。目标由运行者用外部 **spec 文件**声明，
> 仓库里只带一个中性占位示例 [`targets.example.tsv`](targets.example.tsv)。
> 对应的通用端到端夹具在 [`../selftest/`](../selftest/README.md)（合成类，可直接喂给 native agent 做 M2 验证）。

---

## 1. 快速开始

```powershell
# 构建（JDK 17：优先 C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot，其次 %JAVA_HOME%）
powershell -ExecutionPolicy Bypass -File native/patch/build.ps1

cd native/patch
# 自测：纯合成类，无需任何第三方 jar / 真实目标；成功打印 PATCH SELFTEST OK 并退出 0
powershell -ExecutionPolicy Bypass -File .\selftest.ps1

# 使用（每次都必须用 --spec 指定外部目标表；下面 <jar>/<classesDir>/<spec> 由调用者提供）
powershell -ExecutionPolicy Bypass -File .\patchtool.ps1 scan  <jar> --spec=<spec.tsv>
powershell -ExecutionPolicy Bypass -File .\patchtool.ps1 patch <jar> build\out\my-patchdir --spec=<spec.tsv> [--baseline=<baseline.tsv>]
powershell -ExecutionPolicy Bypass -File .\patchtool.ps1 verify <jar> build\out\my-patchdir --spec=<spec.tsv> [--baseline=<baseline.tsv>]

# 运行期字节（真机 dump 目录，松散 *.class；文件名随便、可递归）
powershell -ExecutionPolicy Bypass -File .\patchtool.ps1 scan        --classes=<dumpDir> --spec=<spec.tsv>
powershell -ExecutionPolicy Bypass -File .\patchtool.ps1 baseline    --classes=<dumpDir> --spec=<spec.tsv> --out=<baseline.tsv>
powershell -ExecutionPolicy Bypass -File .\patchtool.ps1 patch       --classes=<dumpDir> build\out\my-patchdir --spec=<spec.tsv> --baseline=<baseline.tsv>
powershell -ExecutionPolicy Bypass -File .\patchtool.ps1 verify      --classes=<dumpDir> build\out\my-patchdir --spec=<spec.tsv> --baseline=<baseline.tsv>
# 也可以把目录直接当位置参数（jar 位置放目录即 classes 模式）：
powershell -ExecutionPolicy Bypass -File .\patchtool.ps1 patch <dumpDir> build\out\my-patchdir --spec=<spec.tsv>

# 比较两份同类字节（开发 jar 解包 vs 运行期 dump、load 期 vs retransform 期）；有差异 exit 1
powershell -ExecutionPolicy Bypass -File .\patchtool.ps1 diff <a.class|dirA> <b.class|dirB> [--verbose]
```

不经脚本时（脚本只是定位 JDK + `cd`）：

```powershell
cd native/patch
& "C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot\bin\java.exe" -cp build\classes starsword.patch.PatchTool <command> ...
```

工具只读输入源（jar 或 dump 目录，绝不写回）；所有产物写入调用者给的目录（通常 `native/patch/build/`）。

---

## 2. 目录结构

```
native/patch/
├─ README.md                     # 本文件（spec 模型 / patchDir 契约 / 版本锁 / 风险）
├─ targets.example.tsv           # 中性占位 spec（唯一随仓库携带的"目标"文件，且不是真实目标）
├─ build.ps1                     # 编译工具（--release 17）
├─ patchtool.ps1                 # PatchTool 包装脚本（scan/fingerprint/baseline/patch/verify/diff）
├─ selftest.ps1                  # SelfTest 包装脚本（纯合成类）
├─ src/starsword/patch/
│  ├─ ClassFileLite.java         # 最小 class 解析器（常量池/方法/Code 属性/偏移）
│  ├─ Sha.java                   # SHA-256
│  ├─ ClassSource.java           # 输入源抽象（jar / 松散 class 目录二选一）
│  ├─ Jar.java                   # 只读 jar（SHA-256、按内部名读 class）
│  ├─ ClassDir.java              # 只读松散 class 目录（递归、按 class 内部名索引、文件名忽略）
│  ├─ TargetSpec.java            # spec 模型（boolean/int 常量、void 空实现、null 空返回、identity 返回 arg0、可选 origClassSha256 锁）
│  ├─ Baseline.java              # 可选外部 baseline.tsv 的读写（类/方法指纹 + 来源标识）
│  ├─ Patcher.java               # Code 属性重写 + 补丁后结构自校验
│  ├─ JavapRunner.java           # 调 JDK javap -c -p 做二次校验
│  ├─ Json.java                  # 极简 JSON 输出（无第三方库）
│  ├─ PatchException.java        # 带进程退出码的异常
│  ├─ PatchTool.java             # 主程序：scan/fingerprint/baseline/patch/verify/diff
│  └─ SelfTest.java              # 自测（main 打印 PATCH SELFTEST OK）
└─ build/                        # 构建/测试产物（.gitignore，可随时删除重建）
```

---

## 3. 外部 spec（目标由调用者声明，工具无内置目标）

spec 文件为 UTF-8 TSV（`#` 注释、无表头要求），**5 或 6 列**：

```
internalName <TAB> kind <TAB> value <TAB> methodName <TAB> methodDescriptor [<TAB> origClassSha256]
```

| 列 | 说明 |
| --- | --- |
| `internalName` | 点号形式的内部类名，如 `com.example.selftest.Guard` |
| `kind` | `boolean`、`int`、`void`、`null` 或 `identity`（**大小写不敏感**） |
| `value` | boolean：`true`/`false`；int：`-32768..32767`（iconst_m1..iconst_5 / bipush / sipush）；**void/null/identity：忽略**（写 `-` 或留空） |
| `methodName` | 精确方法名 |
| `methodDescriptor` | 精确 JVM 描述符，如 `()Z`、`(Ljava/lang/Object;)Z`、`(I)V`、`()[B` |
| `origClassSha256` | **可选**版本锁：该 class 的期望整类 SHA-256（64 hex），可留空或省略第 6 列 |

补丁后方法体：

- `boolean`/`int`：固定为 `<常量>; ireturn`（`max_stack=1`、`max_locals` 保留、无异常表、无 Code 子属性）；
- `void`：固定为单条 `return`（空实现 / no-op，`code_length=1`、`max_stack=1`、`max_locals` 保留、
  无异常表、无 Code 子属性）。**只适用于 void 返回方法**（descriptor 必须以 `)V` 结尾）；
- `null`：固定为 `aconst_null; areturn`（对象/数组方法返回 null，`code_length=2`、`max_stack=1`、
  `max_locals` 保留、无异常表、无 Code 子属性）。**只适用于返回对象/数组的方法**：返回类型必须是
  `L...;`（引用对象）或以 `[` 开头（数组，含 `()[B` 这类基本类型数组）；
- `identity`：固定为 **原样返回第一个参数**，即 `aload_<第一个参数的槽位>; areturn`
  （instance 方法 `aload_1`；static 方法 `aload_0`；`code_length=2`、`max_stack=1`、`max_locals` 保留、
  无异常表、无 Code 子属性）。**只适用于返回对象/数组的方法**，且**至少要有 1 个参数、第一个参数必须是
  引用类型**（`L...;` 或 `[`）；构造器 `<init>` / 静态初始化 `<clinit>`、无参方法、原始返回类型、
  第一参数为原始类型（含 `long`/`double`——它们占两个局部变量槽，本应 `aload_2`）都在 spec 解析阶段
  直接拒绝（exit 5）。
- `void`/`null`/`identity` 都不适用于构造器 `<init>` 与静态初始化 `<clinit>`（spec 解析阶段即拒绝，exit 5）。

> **为什么需要 `identity`（安全 no-op）**：对"输入 → 输出同一个对象"的**透传方法**（例如
> `ITransformer.transform(ClassNode)` 这种返回第一个参数的钩子），把方法体改成返回 `null` 会把
> `null` 继续传进调用方的插件链，直接崩溃（T5c 实测教训）；而 `identity` 让方法**原样返回第一个参数**，
> 才是语义正确的 no-op。需要"空实现但保持返回对象非 null"的场景一律用 `identity`，不要用 `null`。

中性占位示例（[`targets.example.tsv`](targets.example.tsv)，不指向任何真实类）：

```
internalName	kind	value	methodName	methodDescriptor	origClassSha256
com.example.selftest.Guard	boolean	true	allow	()Z	
com.example.selftest.Guard	int	42	getLimit	()I	
com.example.selftest.Guard	void	-	doSomething	(I)V	
com.example.selftest.Guard	null	-	objectTag	()Ljava/lang/String;	
com.example.selftest.Guard	null	-	payload	()[B	
com.example.selftest.Guard	identity	-	transform	(Ljava/lang/Object;)Ljava/lang/Object;	
```

运行者按需求写自己的 spec；仓库不携带真实目标表、真实基线或真实 class 指纹。

可选外部基线（更严格的版本锁，含方法级指纹）：

```powershell
# 冻结（确认版本正确后由运行者执行一次）
patchtool.ps1 baseline <jar> --spec=<spec.tsv> --out=<baseline.tsv> [--json=<baseline.json>]
# 之后 patch/verify 传入 --baseline=<baseline.tsv> 即可启用"类 SHA-256 + 方法指纹"双重校验
```

---

## 4. 命令行

位置参数里的 `<input>` 二选一：**jar 文件** 或 **松散 class 目录**（目录即 classes 模式；也可显式用
`--classes=<dir>`）。classes 模式下目录被**递归**扫描，每个 `*.class` 按自身内部名索引，**文件名/目录名不参与匹配**。

| 命令 | 作用 | 关键输出 |
| --- | --- | --- |
| `scan <jar>` / `scan --classes=<dir>` `--spec=<spec.tsv> [--baseline=...] [--list-methods]` | 列目标类/方法、descriptor、`code_length`、方法指纹、版本锁状态；`--list-methods` 额外列出该 class 全部方法（便于写 spec） | stdout（首行 `sourceKind: jar|classes`） |
| `fingerprint <input> --spec=<spec.tsv> [--out=<file\|->]` | 生成 `fingerprints.json`（`source=jar:<file>` / `source=classes:<dir>` + 目标类/方法指纹） | JSON |
| `baseline <input> --spec=<spec.tsv> --out=<baseline.tsv> [--json=<file>]` | 由运行者冻结外部基线（类 SHA-256 + 方法指纹；类 SHA 取输入字节） | `baseline.tsv` / JSON |
| `patch <input> <outDir> --spec=<spec.tsv> [--baseline=...]` | 版本锁通过后生成 patchDir；`origClassSha256` = 输入类字节 SHA（classes 模式即 dump 字节 SHA） | `outDir/classes/*.class`、`manifest.tsv`、`fingerprints.json` |
| `verify <input> <outDir> --spec=<spec.tsv> [--baseline=...]` | 回读 patchDir：结构校验 + 非目标方法未变 + `javap` 二次校验；classes 模式还会校验输入字节 SHA 与 manifest 一致 | 失败 exit 6 |
| `diff <a.class\|dirA> <b.class\|dirB> [--verbose]` | 比较同一（批）class 的两份字节：类 SHA-256 + 类头/方法/字段级差异摘要 | 有差异 **exit 1** |

退出码：

| code | 含义 |
| --- | --- |
| 0 | 成功（patch 打印 `PATCH OK`，verify 打印 `VERIFY OK`，diff 打印 `IDENTICAL`） |
| **1** | **diff 发现差异**（打印 `DIFF FOUND`；脚本可据此断言两份字节不同） |
| 2 | 用法/参数错误（含缺少 `--spec`、diff 输入不是 .class/目录） |
| **3** | **VERSION MISMATCH：目标类整类 SHA-256 与调用者提供的锁不符 → 拒绝 patch** |
| 4 | 目标方法缺失 / 方法级指纹与外部 baseline 不符 / spec 内容错误 |
| 5 | spec、baseline 缺失或格式错误 |
| 6 | verify 失败（补丁字节不符、非目标方法被改、javap 反汇编不符、manifest 与字节不一致） |
| 7 | I/O、class 文件解析错误、classes 目录不存在/为空/含重复内部名 |

### 4.1 版本锁语义（泛化后）

`patch` 的"期望原类 SHA-256"**只来自调用者输入**，优先级：

1. `--baseline=<baseline.tsv>`：整类 SHA-256 **+ 每个目标方法指纹**都强校验（不符 exit 3 / exit 4）；
2. 否则 spec 第 6 列 `origClassSha256`：整类 SHA-256 强校验（不符 exit 3）；
3. 都没有：**首次生成模式** —— 打印 `[WARN] no version lock ...`，按当前输入字节生成 patchDir
   （manifest 里记录 `origClassSha256`，之后 native 侧仍按该 SHA 匹配）。

工具不携带"内置基线"，也不存在默认目标文件：没有 `--spec` 直接 exit 2。

> **真机场景**：用 `baseline --classes=<dumpDir>` 冻结运行期字节，再 `patch --classes=<dumpDir>`；
> 不要用开发 jar 的 SHA 去匹配真机（SRG 重命名后的字节不同，必然 exit 3）。见 §9。

---

## 5. patchDir 输出契约（与 native agent 对接，★）

`patch <input> <outDir> --spec=<spec.tsv>` 生成：

```
<outDir>/
├─ classes/<dotted.internalName>.class   # 补丁后的完整 class 字节（文件名用点号形式）
├─ manifest.tsv                          # UTF-8，无表头，每行 4 列 TAB：
│                                        #   internalName <TAB> origClassSha256Hex <TAB> patchedClassSha256Hex <TAB> patchedMethodCount
└─ fingerprints.json                     # 人类可读明细（输入源标识、类/方法指纹、补丁前后 SHA）
```

`origClassSha256Hex` 永远是**输入源里该类原始字节的 SHA-256**：jar 模式 = jar entry 字节；
classes 模式 = dump 目录里那个 `*.class` 文件的字节（与该文件叫什么名字无关）。
所以真机工作流下，它就是 native agent 在 `ClassFileLoadHook` 回调中收到的原始字节 SHA-256。

### 5.1 native 侧匹配判据（C 侧必须按此实现）

1. 启动/attach 后从 `patchDir/manifest.tsv` 读表（4 列、无表头；`#` 开头行应跳过）：
   `internalName → {origClassSha256, patchedClassSha256, classFile}`，
   `classFile = patchDir/classes/<internalName>.class`。
2. `ClassFileLoadHook` 回调里，对收到的**原始类字节**算 SHA-256。
3. 若等于某行 `origClassSha256Hex` → 用 `classes/<internalName>.class` 的字节替换
   `new_class_data`，`new_class_data_len` 用补丁文件长度，记录日志。
4. **不匹配必须拒绝替换**并记录（版本漂移 / 对手改动 / 同名类）；绝不按类名盲替换。
5. 同一类被多次 hook（`defineClass`/`retransform`）时，每次都用同样的"算原始 SHA → 命中则替换"逻辑，
   从而保持"最后写"。
6. C 侧不需要 JSON 解析：`manifest.tsv` 即机器可读契约；`fingerprints.json` 仅供人与调试。
   `classes/` 下只会有 manifest 中列出的类（`verify` 断言数量一致）。

### 5.2 字节层补丁的确切改动（供审查）

只替换目标方法的 `Code` 属性 payload：

| 字段 | 原值 | 补丁后 |
| --- | --- | --- |
| `max_stack` | 原值 | **1** |
| `max_locals` | 原值 | **原值不变** |
| `code_length` | 原值 | boolean/int：**2**（`iconst_x`+`ireturn`）或 3/4（`bipush`/`sipush`）；void：**1**（`return`）；null：**2**（`aconst_null`+`areturn`）；identity：**2**（`aload_x`+`areturn`） |
| `code[]` | 原字节码 | boolean：`04 ac`（true）/ `03 ac`（false）；int：`iconst_m1..iconst_5` / `bipush v` / `sipush v` + `ac`；void：`b1`（`return`）；null：`01 b0`（`aconst_null`+`areturn`）；identity：`2b b0`（instance，`aload_1`+`areturn`）/ `2a b0`（static，`aload_0`+`areturn`） |
| `exception_table_length` | 0 | **0** |
| Code 子属性（LineNumberTable/StackMapTable…） | 有 | **0 个**（方法无分支，缺省空 StackMapTable 合法） |
| 方法属性数量/常量池/字段/类属性 | — | **原样保留**（整类顺序重写，所有 length 字段重新计算） |

实现方式：解析原 class 的全部结构偏移 → 顺序重写整个 class 文件（常量池/头/字段逐字节拷贝，
仅目标方法的 `Code` 属性换新 payload 并改写其 u4 长度）→ 解析补丁结果 + 结构自校验。
`verify` 还用 JDK 自带 `javap -c -p` 对**补丁后的 .class 文件**反汇编，断言每个目标方法恰好是
`<iconst_*|bipush|sipush>; ireturn` 两条指令，或（`void`）单条 `return`，或（`null`）
`aconst_null; areturn` 两条指令，或（`identity`）`aload_x; areturn` 两条指令。

---

## 6. 指纹定义

- **类指纹**：`SHA-256(整个 class 文件字节)`（匹配的唯一依据，与输入来源无关）。
- **方法指纹**（本工具定义，供 C 侧/其它工具复算）：
  ```
  SHA-256( UTF8(descriptor) || u2(access_flags) || u4(code_length) || code_bytes )
  ```
  （`descriptor` 用 UTF-8 原始字符；u2/u4 大端；abstract/native 方法 code_length=0。）
- **源指纹**（仅用于标识/日志，**不是匹配依据**）：
  - `sourceKind=jar`：jar 文件本身的 SHA-256（`jarSha256`）；
  - `sourceKind=classes`：`SHA-256( 按内部名排序的 UTF8(internalName TAB classSha256 LF) 串接 )`，
    即整个 dump 目录的复合指纹（`sourceSha256`）；dump 目录无 jar 概念，`jarSize=-1`、`jarSha256` 为空。
- 外部 `baseline.tsv` 格式（可选、由运行者生成，仓库不携带）：
  ```
  # sourceKind=jar|classes
  # sourceDir=<dumpDir>            (仅 classes 模式)
  # sourceSha256=<源指纹>
  # jarFileName=... / jarSize=... / jarSha256=...
  [class]  internalName  classSha256
  [method] internalName  methodName  descriptor  methodSha256  codeLength  accessFlags
  ```
  旧版（无 `sourceKind/sourceDir/sourceSha256` 注释行）的 baseline 仍可加载（按 `sourceKind=jar` 处理）；
  强约束始终是 `[class]` 的整类 SHA-256 与 `[method]` 的方法指纹。

---

## 7. 自测（SelfTest）

```powershell
cd native/patch
powershell -ExecutionPolicy Bypass -File .\selftest.ps1
# 或： & "C:\Program Files\Microsoft\jdk-17.0.11.9-hotspot\bin\java.exe" -cp build\classes starsword.patch.SelfTest
```

**完全合成，无第三方 jar、无真实目标**：运行时用本地 `javac` 编译 `starsword.selftest.*` 合成类
（`Guard` 含 400+ 生成方法用于批量"未目标方法不变"断言，`Probe` 为无关类），打包成临时 jar，
然后走完整链路：

1. spec 解析与字节码编码（boolean true/false、int iconst/bipush/sipush/iconst_m1、void 单条 `return`、
   null `aconst_null; areturn`、identity `aload_1/aload_0; areturn`；void/null/identity 误用于错误返回类型、
   构造器、无参/原始第一参数等在解析阶段 exit 5）；
2. 内存 patch → 结构自校验 → `javap` 断言 → **`URLClassLoader` 真正加载补丁类并用反射调用**
   （证明重写字节通过 JVM verifier 且语义翻转；void 目标另有"原方法有副作用 → 补丁后变成 no-op"的
   行为对比，null 目标另有"原方法返回对象/数组 → 补丁后返回 null"的行为对比，并校验 `max_locals` 保留、
   `max_stack=1`、`exception_table=0`、Code 子属性清空）；
3. CLI 全流程：`scan`（含 `--list-methods`）/ `fingerprint` / `baseline` / `patch` / `verify`；
4. patchDir 契约断言：`manifest.tsv` 4 列、类名点号形式、orig/patched SHA-256 与磁盘字节逐一相符、
   methodCount 正确、`classes/` 数量一致；独立复核全部非目标方法指纹不变；
5. 版本锁三种模式：spec `origClassSha256` 列、外部 `--baseline`、无锁首次生成（含 WARN）；
6. 拒绝用例：篡改类字节 → exit 3、错误 spec 锁 → exit 3、错误 baseline → exit 3、
   错误方法 descriptor → exit 4、spec/baseline 缺失 → exit 5、缺 `--spec`/参数 → exit 2；
7. **松散 class 目录（运行期 dump 工作流）**：构造两个合成 dump 目录（同类两份字节：一份原样、
   一份微改 1 个方法），文件名/子目录名故意与类名无关（验证"文件名忽略、按内部名索引"）；
   classes 模式下 `scan`/`fingerprint`/`baseline`/`patch`/`verify` 全通，manifest 的
   `origClassSha256` 与 dump 文件字节 SHA 相等；dump B 字节 vs dump A 基线 → exit 3、
   verify 用错 dump → exit 6；
8. **`diff`**：相同目录 → `IDENTICAL` exit 0；微改目录 → `DIFF FOUND` exit 1 且报告
   `[changed] allow()Z`；单文件 vs 单文件、单文件 vs 目录、不同类、缺参数/输入不存在（exit 2）全覆盖；
9. **kind `identity`（返回 arg0 的安全 no-op）**：instance=`aload_1; areturn`、static=`aload_0; areturn`
   编码断言 + in-memory patch 结构自校验 + `javap` 断言 + `URLClassLoader` 真加载**反射验证"返回同一个
   arg0 引用"**（String/Object/数组，static+instance），并与未补丁原方法的返回对象对比证明行为真变；
   CLI `scan`（`-> patch identity`）/`patch`（`body=aload_1; areturn`）/`verify`（`[javap OK] ...`）全通；
   非法 spec（`<init>`/`<clinit>`/无参/原始返回/原始第一参数/`long`/`double` 第一参数）全部 exit 5。

当前本机结果：**`PATCH SELFTEST OK (1935 checks)`，exit 0**（其中 identity 用例 69 项为新增；原 1866 项全绿）。

---

## 8. 与 native agent 的集成（通用，M2）

1. 运行者提供：输入 jar **或运行期 dump 目录** + spec（+ 可选 baseline），执行
   `patchtool.ps1 patch <input> <outDir> --spec=<spec.tsv> [--baseline=...]` 得到 patchDir。
   真机必须用 dump 目录（§9），开发 jar 生成的 patchDir 一般无法命中真机字节。
2. 把 patchDir 随 DLL 分发/嵌入，或以 agent 选项传入（选项名由 native agent 侧定义；本目录只保证格式）。
   本机现成夹具：[`native/selftest/build/patchdir/`](../selftest/README.md)（由 `make-fixture.ps1` 生成）。
3. DLL 按 §5.1 读 `manifest.tsv` → 注册 `ClassFileLoadHook` → `RetransformClasses`/等待类加载。
4. 回读验证：`GetBytecodes` 或本地 `verify` 命令；行为层面用夹具 `Runner` 的 before/after 输出对比。
5. **不要改输入 jar**：部分模组对 jar 有 SHA-256 自校验，且启动参数可能被检测；本工具只产出
   **内存补丁字节**，由 attach 后 `loadAgentLibrary` 注入，不写回 jar、不加启动参数。
6. 版本漂移时：native 侧必须按 `origClassSha256` 匹配（与 `patch` 的 exit 3 同一语义），
   不匹配就拒绝并记录，绝不可按类名盲替换。

---

## 9. 运行期字节工作流（真机 dump → patch → patchdir）

**为什么需要**：开发 jar 里的类名/方法名与真机不同（模组在运行期被 SRG/混淆映射过），同类文件的字节
和 SHA-256 都不一样。**不要用开发 jar 的 SHA 去匹配真机** —— 必然 `VERSION MISMATCH`。
正确做法是让 native agent 把真机**运行期字节 dump 出来**，再用本工具对 dump 字节做 baseline/patch。

### 9.1 步骤

```text
1) native agent dumpdir 导出运行期字节
     运行期类字节（ClassFileLoadHook 里拿到的原始字节）落到目录，例如 build\dump\
       └─ <任意文件名>.class    ← 文件名/层级无所谓，工具按 class 内部名索引（可递归）

2) 冻结基线（确认版本正确后执行一次；类 SHA-256 取 dump 文件字节）
   patchtool.ps1 baseline --classes=build\dump --spec=<spec.tsv> --out=build\baseline-runtime.tsv

3) 写 spec（目标由运行者声明；internalName/方法名/descriptor 以 dump 出来的字节为准）
   internalName <TAB> kind <TAB> value <TAB> methodName <TAB> methodDescriptor [<TAB> origClassSha256]
   origClassSha256 可留空，靠第 2 步的 --baseline 提供版本锁

4) 生成 patchdir（origClassSha256 = dump 字节 SHA，即真机运行期能命中的指纹）
   patchtool.ps1 patch --classes=build\dump build\out\runtime-patchdir --spec=<spec.tsv> --baseline=build\baseline-runtime.tsv

5) 把 outDir 喂给 native agent
   --lib-options "log=...,patchdir=build\out\runtime-patchdir"
```

**为什么能命中**：`--classes` 模式下 `manifest.tsv` 的 `origClassSha256Hex` 就是 dump 文件字节的 SHA-256；
native agent 在 `ClassFileLoadHook` 里对收到的原始字节算 SHA-256，二者天然一致。

### 9.2 自检 / 排查

```powershell
# dump 字节是否就是你以为的那份（对比开发 jar 解包目录 / 两次 dump / load 期 vs retransform 期）
patchtool.ps1 diff build\dump-after-load build\dump-after-retransform
#   exit 0 = 完全一致（IDENTICAL）；exit 1 = 有差异（DIFF FOUND），并打印类 SHA 与方法级差异摘要
# 生成 dump 的指纹报告（source=classes:<dir>，每个目标类的类/方法指纹）
patchtool.ps1 fingerprint --classes=build\dump --spec=<spec.tsv> --out=build\dump-fingerprint.json
# 回读校验（结构 + javap + 非目标方法未变 + manifest 与 dump 字节一致）
patchtool.ps1 verify --classes=build\dump build\out\runtime-patchdir --spec=<spec.tsv> --baseline=build\baseline-runtime.tsv
```

`diff` 输出示例（同一类原样字节 vs 微改字节）：

```text
== offline patch diff ==
A         : ...\dump-a
B         : ...\dump-b
A classes : 2
B classes : 2

[different] starsword.selftest.Guard
  sha256  : A=f9c8e4c8a63f9008c6a653c51fe9e4a2...
            B=8033f9fb32c3e35840228b1d46f8ca53...
  size    : 20976 -> 20964 bytes
  methods : 1 changed, 0 added, 0 removed, 409 identical
    [changed] allow()Z  fp=cb5d1613297c -> 1082eccc3621  codeLength=2 -> 2

summary: 2 class(es) compared, 1 identical, 1 different, 0 only-in-A, 0 only-in-B
DIFF FOUND (exit 1)
```

### 9.3 注意事项

- **classes 目录只放你要处理的 class**：同一个内部名出现两份文件会直接报错
  （`duplicate class ...`，exit 7）；dump 目录里若有 `META-INF/versions/...` 之类的重复副本需先清理。
- **文件名随便，字节为王**：匹配只看 `internalName + 原始字节 SHA-256`，不看路径/文件名。
- **基线随真机版本走**：真机模组更新后必须重新 `dump → baseline`；旧基线会按设计 exit 3 拒绝。
- **`sourceSha256`（dump 复合指纹）只用于标识/日志**，patch 时若与 baseline 不一致只 WARN，
  真正的强约束仍是每个类的整类 SHA-256 与方法指纹。
- **dump 时机**：`load` 期与 `retransform` 期字节可能不同（其它 transformer 也可能改写）；
  patch 用哪份 dump 就必须在对应时机匹配，可用 `diff` 对比两份 dump 确认。

---

## 10. 已知限制 / 风险

- **支持"返回常量"、"空实现"、"空返回"和"原样返回第一个参数"的目标**：boolean（true/false）、int
  （`-32768..32767`，iconst/bipush/sipush）、void（方法体改为单条 `return`，语义 no-op）、null
  （对象/数组返回方法改为 `aconst_null; areturn`，即返回 null）、identity（对象/数组返回方法改为
  `aload_<arg0>; areturn`，即原样返回第一个参数 = 安全 no-op）。不支持 float/long/double 常量返回值
  （需要新增常量池或 ldc，不在范围内）。
- **void 的限制**：只适用于 **void 返回方法**（descriptor 以 `)V` 结尾），且不支持构造器 `<init>` 与
  静态初始化 `<clinit>`（spec 解析阶段直接 exit 5）；它保留方法签名/参数（`max_locals` 不变），
  但会清空方法体（含副作用、返回值语句都不再执行）。
- **null 的限制**：只适用于 **返回引用/数组的方法**（返回类型 `L...;` 或以 `[` 开头，含 `()[B`
  这类基本类型数组），其它返回类型（`V`/`Z`/`I`/`J`/`F`/`D`）在 spec 解析阶段 exit 5；同样不支持
  构造器 `<init>`/静态初始化 `<clinit>`。补丁后方法返回 null，调用方的 `instanceof`/解引用/null 检查
  语义由调用方自行保证（会让"类腐蚀入口"类方法变成空返回，但不改方法签名）。
  **注意：对"输入即输出"的透传钩子不要用 `null`**——把 `null` 继续传进调用方插件链会直接崩溃，
  这类场景用 `identity`（见下条）。
- **identity 的限制**：只适用于 **返回对象/数组的方法**，且 **至少 1 个参数、第一个参数必须是引用类型**；
  第一参数为 `long`/`double`（占两个局部变量槽，本应 `aload_2`）或其它原始类型在 spec 解析阶段
  exit 5；同样不支持构造器 `<init>`/静态初始化 `<clinit>`。静态/实例方法的槽位自动按方法 `access_flags`
  选择（static=`aload_0`、instance=`aload_1`）；只读取第一个参数，其余参数求值后丢弃（无副作用差异，
  因为补丁后的方法体不再执行原逻辑）。
- **不改方法签名/访问标志/注解**：只替换 `Code`；`Signature`/`RuntimeVisibleAnnotations` 等原样保留。
- **`Code` 子属性被清空**（LineNumberTable/StackMapTable/LocalVariableTable）：方法体无分支，
  StackMapTable 缺省空是合法的（SelfTest 已用真实 JVM 验证同类改法）；但目标方法的行号/调试信息退化。
- **class 文件版本**：工具解析任意版本；补丁产物的 JVM 合法性在 SelfTest 中用 `URLClassLoader` 实测。
  若目标 class 版本较高，缺省空 StackMapTable 的合法性由该 JVM 校验，需重跑 selftest 确认。
- **版本锁是调用者责任**：仓库不携带任何真实目标/基线；不传锁时工具会以"首次生成模式"工作（仅 WARN）。
  生产使用强烈建议 spec 带 `origClassSha256` 或传 `--baseline`。
- **字节级验证边界**：`verify` 证明结构合法、javap 语义一致、非目标方法未变、manifest 与字节一致；
  **不能**在没有目标运行环境依赖的情况下加载真实目标类；运行期效果由 native agent 的 M2/M3 验收。
- `jarSha256` 不匹配只 WARN（class 级 SHA 才是强约束），允许同一 jar 被重新打包。
- **`diff` 只接受 `.class` 文件和目录**，不接受 jar（要先解包；或用 `scan`/`fingerprint` 对比 jar 与 dump）：
  传 jar 会 exit 2 并提示。`diff` 退出码 1 表示"有差异"，与工具错误（2/7）区分。
- **classes 模式的类发现是递归 + 按内部名**：目录里所有 `*.class` 都会被解析（不存在的目标类不影响其它类），
  但同一内部名两份文件会 exit 7 拒绝；空的/不存在的目录也 exit 7。
- `sourceSha256`（classes 复合指纹）只用于日志/标识，不能替代 `origClassSha256` 的匹配语义。
- `native/selftest` 夹具的 class SHA 随 JDK 版本变化，以每次生成结果为准。
