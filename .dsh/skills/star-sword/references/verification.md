# 构建与验证速查（star-sword）

来源：`README.md`「构建」「自测」、`docs/workspace-map.md` §4、`docs/handover-2.6.3.md` §3/§11。
命令/目录若与代码不一致，以代码和实际报错为准；文档里的项数是历史值，不是验收标准。

## 1. 标准构建

本工程固定 **JDK 17**、Gradle Wrapper 8.14.x。直接调用 `gradlew` 前先确保 `JAVA_HOME` 指向 JDK 17；
`.\build.ps1` 会自动探测 JDK 17（可用 `STAR_SWORD_JDK17` 指定）。

```powershell
# 只验证编译（离线；三个参数不要省）
.\gradlew.bat compileJava -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline

# 出可安装产物（必须 reobf）
.\gradlew.bat jar reobfJar -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline

# 或交给 build.ps1 选 JDK
.\build.ps1 clean build
.\build.ps1 --offline build

# 发布包（dist/star_sword_mod-<ver>.JAR + .sha256）
.\gradlew.bat distJar "-PssNativeLib=native\starsword_jvmti\build-260\starsword_jvmti.dll" `
  -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline
```

要点：

- `-x createMinecraftArtifacts` 表示复用已就绪的 MC 工件；缺了会去联网解析 neoform 而失败。
- `build/devlibs` 是未 reobf 的开发包；`build/libs` 是 reobf 后的生产包；`dist/*.JAR`（大写）是发布包。
  三者不要互相改名或互相替代。
- 不要用 `javac` + 手工 `jar` 绕过标准构建。标准命令失败时按真实报错修，修不了就记录为环境缺口。
- `distJar` 默认要求内嵌 DLL；确需无 DLL 的调试包才加 `-PssAllowNoNative=1`。
- `build.ps1` 与 README 给出的离线参数组合都可用；以实际能通过、且走标准 Gradle 任务的命令为准。

## 2. 离线自测（常用子集）

完整矩阵见 README「自测」；native 自测清单见 `native/README.md`。以下命令先确认目录/类存在再跑。

### Java / 编辑器 / 策略

```powershell
# 编辑器/策略内建自检（dist jar 或 classpath 方式）
java -jar dist\star_sword_mod-<ver>.JAR --self-test
java -cp "build\classes\java\main;build\tools-test" `
  cn.autoforged.star_sword_mod_1785589476.policyeditor.PolicyEditorMain --self-test

# 策略总表/编辑器（classpath 依历史批次可能是 build\tools-test）
java -cp "build\tools-test;build\classes\java\main" PolicyCoreTest
java -cp "build\tools-test;build\classes\java\main" PolicyEditorTest

# P1–P4 批次（README 给出的历史 classpath；handover §3 另有 admission-test 示例）
java -cp "build\tools-260;build\classes-260" TrapGuardTest
java -cp "build\tools-260;build\classes-260" AdmissionTest
java -cp "build\tools-260;build\classes-260" JvmtiLockTest
java -cp "build\tools-260;build\classes-260" EventGateTest
```

- 输出目录存在历史差异：`build\tools-test`、`build\tools-260`、`build\classes-260`、`build\admission-test`、
  `build\tools-test-s3`、`build\tools-l3` 等都可能出现。先检查目录；缺类时按对应 docs 的命令编译测试类
  到你自己的输出目录，不要改生产包。
- 测试的编译 classpath 依测试不同：纯 JDK 测试只需自身；涉及主代码的加 `build\classes\java\main`；
  涉及 agent 的加 `agent\build\classes\java\main`；涉及 ASM 的要加 ASM jar（查该测试所属 docs）。
- 历史示例：`javac -encoding UTF-8 -d build\tools-test -cp "build\classes\java\main" tools\MechanicDangerousTest.java`
  然后 `java -cp "build\tools-test;build\classes\java\main" MechanicDangerousTest`。

### Native / attach

```powershell
cmd /c tools\jvmti-attach\build.cmd
powershell -NoProfile -ExecutionPolicy Bypass -File native\patch\selftest.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selfcheck.ps1
powershell -NoProfile -ExecutionPolicy Bypass -File native\starsword_jvmti\selftest\run-m0-selftest.ps1
```

其余 `run-*-selftest.ps1`（m2/dump/check/jniops/watchdog/verify/invariant/attachguard/jvmtilock/injectguard 等）
按任务选择。重建 DLL 用本机 MinGW 脚本（`%LOCALAPPDATA%\native-toolchain\build-jvmti.ps1 -BuildDir <目录>`），
**不是** `build-win.ps1`（MSVC-only，缺 cl.exe 会 exit 2）。

### 真机脚本

`tools\mc-client-verify.ps1`、`tools\mc-native-verify.ps1`、`tools\mc-watchdog-verify.ps1` 等属于真机验收；
默认路径是作者本机示例，必须按本机环境替换，并遵循 `docs/client-evidence-checklist.md`。

## 3. 证据清单

1. **记录命令、退出码、末尾结果行**（如 `OK`/`FAIL` 计数）。没有真实输出就写“未取到/未验证”。
2. 结论分开写 `PASS` / `FAIL` / `SKIP`；`SKIP` 不得写成 `PASS`。
3. 发版/打包时按 handover §3 检查：
   - `dist/*.sha256` 与 jar 实际 SHA-256 一致；
   - 内嵌 DLL 哈希与源 DLL 一致；
   - `mods.toml` 版本号正确；
   - `Main-Class` 仍在；测试类/夹具 0 个；
   - 已 reobf（历史判定：带 `m_xxx_` 的 class 数约 129；以当前构建实际为准）。
4. 运行期证据：`logs/`、`run/` 下日志、运行目录的 `.mixin.out/`、JVMTI 日志（如 `starsword_jvmti.log`）。
   只按关键字/尾部读取，不要把整份日志贴进上下文。
5. 若只能验证静态代码而无法跑运行期，明确标注“未真机/未验证”，不要写成完成。
