# 故障排查速查（star-sword）

先读第一条真实错误。先本地证据（源码/docs/反编译/日志），再找等价实现；
至少 3 个不同方案后仍无解，才按 `AGENTS.md` §4 向用户报告阻塞。**不得静默降级。**

## 症状 → 原因 → 处理

| 症状 | 先查/原因 | 处理 |
| --- | --- | --- |
| 双击 `.jar` 报 `UnsupportedClassVersionError`（class 61 vs 52） | 文件关联指向 Java 8 | 用 `dist\policy-editor.cmd`（自动找 JDK 17 并 `--self-test`）；或显式用 JDK 17 的 `java` |
| 构建报解析 `neoform-runtime` 失败 / 网络不通 | 缺离线参数或依赖 | 加 `-x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline`；仍失败按原始报错处理，不要手工拼包 |
| 运行期 `NoSuchMethodError`（打包后） | 未 reobf，或产物取错（devlibs/libs/dist 混用） | 走 `jar reobfJar` / `distJar`；按 handover §3 检查 reobf 与 SRG 引用 |
| Mixin 注入失败/目标方法找不到 | 映射/签名/注入点不对；mixin 配置或错误处理器 | 核对 1.20.1 映射与反编译源码中的真实签名；检查 mixin JSON 与 `mixinmon/`；跑 `MixinCoverageTest`；换等价注入点/事件 |
| 新增 Mixin 后运行异常但单测难覆盖 | 覆盖率/登记缺口 | 更新 `mixinmon/` 自检与 `MixinCoverageTest`；看运行目录 `.mixin.out/` 与日志中的 mixin 错误 |
| 第三档 `tier=3` 把自己模组也打了（历史 2.6.2） | Forge CodeSource 是 `union:/…jar%23159!/`，`Paths.get(uri)` 抛异常→W2 失效 | 已修于 2.6.3：解析 union/jar/file URL、E3 类级硬豁免、`hasSelfIdentity()` 失败拒绝执行；改白名单/自识别时加 union URL 测试 |
| 想开 `tier=3` 做验证 | 第三档会清场（非白名单 jar 全打空），默认 `tier=1` | 用测试夹具/专用环境；不要在开着 tier=3 时跑其它真实模组；编辑器扫描只是预览，运行时每 60 s 扫 `mods/` |
| 编辑器“需要管理员权限”但自己是 OP | 历史上编辑闸门引用了开关自身当前值（自锁） | 2.6.3 已移除该自锁，保留 OP/持剑/限频与 native 执行面判定；若复现，查 `MechanicService.validate` 与 `canEdit` |
| 编辑器生成失效的 `-agentpath` / 启动即退 | 找不到 DLL 仍写入路径；工作目录在 System32 | 2.6.3 已改为“找不到就只输出 `-javaagent`”；查 `StartupArgs.resolveNativeLib()` 与 `--self-test` |
| 用 `build-win.ps1` 构建 native 失败（exit 2） | 该脚本是 MSVC-only，本机工具链是 MinGW | 用 `%LOCALAPPDATA%\native-toolchain\build-jvmti.ps1 -BuildDir <目录>`；再用 `selfcheck.ps1` 验证 |
| attach 时绝对路径库加载失败 | Windows 上 `loadAgentLibrary(绝对路径)` 失败 | 走 `loadAgentPath`（attach 器已实现回退）；区分 `mode=path|library` |
| 以为 attachguard 覆盖了所有注入 | 只 hook 了 `instrument.dll!Agent_OnAttach`；native 库 attach 与进程注入不经此入口 | 在报告/文档中明确覆盖边界，不要宣称全覆盖；见 native/README 已知限制 |
| retransform 路径补丁被拒 | `RetransformClasses` 收到的字节与磁盘原字节 SHA-256 不同 | 这是安全拒绝；按 `native/README.md` 的指纹语义处理，不要放宽匹配 |
| 看到 `contested` 却以为失败 | 席位对抗是消耗战，对手会补回 | 诚实报告 `contested`/重试状态，不要显示成功；保持退避与限频 |
| 想“恢复”已 hollow 的类 | V1 hollow 进程内不可还原 | 不要修它；文档/UI/日志已写明只能重启恢复 |
| 测试类 `ClassNotFoundException` | 历史测试输出目录不同或未编译该测试 | 检查 `build\tools-*`/`build\*-test` 实际目录，按对应 docs 的 `javac` 命令编译到自己的测试目录；跑时带齐 classpath |
| L3 相关“做不到”的结论 | 原版字节不可得（见 `docs/l3-decision.md`） | 不要在没读该决策文档前尝试“修好” L3；等价组合已记录 |

## 等价实现阶梯（先试这些，再谈阻塞）

1. **API/映射**：确认超类、接口、Parchment/Forge 映射名；必要时用 `javap` 或反编译源码核对签名。
2. **访问受限**：Access Transformer、Mixin `@Accessor`/`@Invoker`、项目已有反射工具（`util/ReflectionHelper`、`sever/SeverReflect`）。
3. **注入方式**：换注入点（HEAD/RETURN/TAIL/INVOKE）、换目标方法、换事件，或在 tick 层做等价兜底。
4. **通道选择**：Java 事件/Mixin ↔ native CFLH/JVMTI（`docs/jvmti-native.md`）；已有 native 能力时优先复用。
5. **生命周期/时序**：启动阶段、类加载期、tick、断线/停服清理，各查对应入口与契约。
6. **数据来源**：血量字段解析、容器/引用图、白名单来源各有现成实现，先读再写。

## 记录要求

- 每个尝试记下：方案、关键命令/错误原文、结果（成功/失败/被安全拒绝）。
- 最终阻塞报告包含：需求条目、精确错误、≥3 个方案及结果、根因判断、可选项（继续/等价实现/降级）与影响。
- 需求层面的降级必须由用户明确批准；批准前不得在代码里悄悄换弱语义或留 TODO。
