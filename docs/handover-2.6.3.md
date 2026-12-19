# 交接 · 2.6.3（2026-12-14）

> 给下一位接手者：先读 `README.md` 的「定位与权限」与本文 §5，再动代码。
> 代码基线为提交 `63393a7`；当前 HEAD 与工作树状态以 `git log -1` / `git status` 为准
> （2026-12-14 文档整理与启动参数修复提交叠加在其上）。

## 1. 一句话定位

管理员武器模组（MC 1.20.1 / Forge 47.x / JDK 17，modid `star_sword_mod_1785589476`）。
**对所在 JVM 实例拥有最高权限**：平台类字节、服务表、事件总线、对手 jar 的运行期结构都在处置范围。
约束不是"不碰别人"，而是三条：**点名/影响可控、可观测、可撤销（重启复位）**。

## 2. 当前状态

| 项 | 值 |
| --- | --- |
| 版本 | `2.6.3`（`gradle.properties`） |
| 发布包 | `dist/star_sword_mod-2.6.3.JAR` 3,756,744 B（2026-12-16 11:19 原地重打；含早进场 AMN/clinit、EarlyExecGuard 默认开启、TLS 修复 native、F1/F5 等） |
| 随附早进场包 | `dist/star_sword_early.jar` 25,849 B · sha256 `eef5da84447239e16fe1746f6c4cc87df6cfbbb7155920ea213792657321b541`（与主包内嵌 `early/star_sword_early.jar` 逐字节一致；`distJar` 自动产出） |
| SHA-256 | `0e847fb6add2dad67081c00cef5f14d76a08c81a0b4a03040326eaaa9ed5bd67` |
| 内嵌 DLL | 491,799 B · `69964dad977c2b82fccec8e0cfe189be798824066fef6cef93c7467df6776130`（`build-timing`：TLS 修复 + F1/F5 native hook） |
| 构建 | 真 `reobfJar`；`--self-test` 210/210；`PolicyEditorTest` 236/236；native selfcheck 648 项 |
| tag | `v2.6.3` 已打并推送（2026-12-16）；GitHub Release：<https://github.com/jkoyli/star_sword_mod/releases/tag/v2.6.3>（workflow 只上传当前版本 4 个附件） |

近期提交：

```
63393a7 fix(self-exempt): 修复第三档把自己打空的自毁 bug（union CodeSource 导致 W2 失效）
721fe1b fix(editor): 第三档开启不再依赖扫描（扫描仅预览）；修双击默认目录落到 System32
fa0b10c fix(release): 2.6.1 用 gradle reobf 重建，撤回未 reobf 的 2.6.0 手工包
197991e release: 2.6.0 控制面/六页编辑器/文档/离线 dist
```

## 3. 构建与验收（必须用这套，别自己发明）

```powershell
# 编译（离线；必须带这三个参数，否则会去 maven.neoforged.net 解析 neoform-runtime 而失败）
.\gradlew.bat compileJava jar reobfJar -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline

# 打 dist（必须引号包住 -P，路径里有反斜杠）
.\gradlew.bat distJar "-PssNativeLib=native\starsword_jvmti\build-260\starsword_jvmti.dll" `
  -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline

# 编辑器/策略自检
java -jar dist\star_sword_mod-2.6.3.JAR --self-test

# 离线测试（已编译产物，不重新编译 tools/）
java -cp "build\tools-260;build\classes\java\main" PolicyEditorTest     # 236/236
java -cp "build\admission-test;build\classes\java\main" AdmissionTest   # 51/51
```

**打包自检清单**（每次发布都要做）：dist sha 与 `.sha256` 一致；内嵌 DLL 哈希 == 源 DLL；
`mods.toml` 版本号；`Main-Class` 仍在；测试类/夹具 0 个；SRG 引用约 129 个类（**没有 SRG = 没 reobf**）。

**DLL**：MinGW 工具链在 `%LOCALAPPDATA%\native-toolchain`（`build-jvmti.ps1`，gcc 16.2 + CMake/Ninja）。
仓库里的 `build-win.ps1` 是 MSVC-only，会 exit 2，别用。

## 4. 本版交付了什么

- **P1 假死屏闭环**：判据（DeathScreen 快速命中 / 行为判据 + 60 tick≥3）+ `Minecraft.setScreen` 入口拦
  （TTL 600 tick）+ panic 走 `KeyboardHandler.keyPress`（priority 2000）+ HUD 提示 + 外部热键 5 检查点。
- **P2 `deathtrap.closeall`**：每 tick 关所有非 null screen，无视白名单/血量，默认 off。
- **P3 第三档准入制**：`pluginguard.tier=3`，`mods/` 下非白名单 jar 按 V9→…→V10 全向量拦截；
  白名单 W1 平台 / W2 我方 / W3 trust.jsonl；限流 3/60s、20/session；撤销解除 V2–V9，V1 不可还原。
  2026-12-19：编辑器「第三档」页支持多选与“取消黑名单（加入白名单）/加入黑名单（移出白名单）”
  （写/删同一份 `trust.jsonl`，无独立黑名单文件；W1/W2 受保护；tier=3 也可操作）；
  `ModsScanner` 的 W2 识别与 `SelfExempt.isSelfJar` 对齐，同目录 `star_sword_early.jar` 不再误判未授权/已拦截。
  细节见 [`docs/learn.md`](learn.md) §8 与 [`docs/policy.md`](policy.md) “第三档页操作”。
- **P4 拦截面**：F1 JVMTI 47 槽 native 锁 / F2 服务表 / F3 事件闸门 / F4 Mixin handler 抹除 /
  F5 注入 API / F6 字段·库·线程 / F7 渲染 / F8 命令通道；自我豁免表 E1–E7。
- **P5 控制面**：native 权威 `mechanic.state.tsv`（200 ms 热加载），三入口同写。
- **P6 六页编辑器**：`dist/policy-editor.cmd` 启动（**不要双击 .jar**，见下）；纯 JDK Swing。
- **P7 文档**：`docs/learn.md`、`docs/echoes-adopted.md`、`docs/policy.md`、`docs/boot-timing.md`、
  `docs/health-defense.md`、`docs/watchdog.md`；2026-12-14 完成文档整理（旧交接归档、主文档与现行
  docs 的版本/链接/边界表述校正），索引见 [`docs/README.md`](README.md)。

## 5. 必须知道的 5 个坑（都踩过）

1. **`.jar` 文件关联指向 Java 8**：双击 jar → `UnsupportedClassVersionError`（class 61 vs 52）。
   必须双击 `dist/policy-editor.cmd`（自动找 JDK 17 + `--self-test` 预检）。
2. **`reobfJar` 是生死线**：2.6.0 的手工包没 reobf（SRG 引用只有 10 个类），运行期 `NoSuchMethodError`。
   已撤回；判定方法：`dist` jar 里带 `m_xxx_` 的 class 数应在 129 左右。
3. **第三档曾把自己打空（2.6.2 崩溃）**：Forge 的 CodeSource 是 `union:/…/mods/x.jar%23159!/`，
   `Paths.get(uri)` 抛异常 → `selfJar()=null` → W2 失效 → 自己 jar 被判未授权 → `DispatchCommand.build()`
   被 hollow 成 `return null` → `RegisterCommandsEvent` NPE。
   2.6.3 已修：解析 union/jar/file URL、E3 类级硬豁免、`hasSelfIdentity()` 失败拒绝执行、命令注册崩溃隔离。
4. **第三档默认关，但开了就是"清场"**：`mods/` 下所有不在白名单的 jar 都会被打空（含未被怀疑的）。
   它的默认值是 `tier=1`；开前先看编辑器「第三档」页的名单与后果文案。
   **不要在开着 tier=3 的客户端上直接跑其它模组**。
5. **`uncovered`/扫描语义**：编辑器里的第三档扫描只是**预览**，开启不依赖它（2.6.2 起）；
   运行时自己每 60 s 扫 `mods/`。目录选错的旧默认值（System32）也已修。

## 6. 未完成 / 已知缺口（下一任优先看这里）

| 缺口 | 影响 | 建议 |
| --- | --- | --- |
| **P3 `AdmissionHold` 是 Java 注册表，native CFLH 未接** | 第三档拦不住"之后才加载的类"；`V1 keepclinit` 未打通 native | 下轮第一优先：把 AdmissionHold 接进原生 CFLH |
| **P4 native hook 部分已安装** | F1 47 槽与 F5（10 注入 API + GetEnv + Agent_OnAttach）已是 native 真实 hook；F2 实际摘除、F7 SwapBuffers、F4/F6 的 CFT 链仍只有 API/计划 | 下一轮：F2/F4/F6/F7 |
| 真机未验 | 假死屏真实时序、第三档真机、编辑器双击、新 DLL attach | 真机清单在 `dist/README.md` 的「已知未验证」 |
| V1 不可还原 | 已 hollow 的类进程内无法恢复（只能重启） | 已在文档/UI/日志写明；不要"修"它 |
| 席位对抗（V4/F2）是消耗战 | 对手 5 s 补回，我们退避 5s→15s→60s | 保持 `contested` 状态诚实，不要显示成功 |
| ~~文档里"旧边界"残留~~ | 2026-12-14 已清理主文档与现行 docs 的旧措辞/版本/链接 | 见 [`workspace-map.md` §8](workspace-map.md) |
| ~~`mods/star_sword_mod-2.6.0.JAR` 残留~~ | 2026-12-14 复核：本地 `mods/` 下已不存在；`dist/star_sword_mod-2.6.0.JAR` 仅作历史残留 | 勿再分发 2.6.0 |

## 7. 参考研究（不要重新发明）

- `_research/07-其他模组拆解分析/echoes-of-legend/`：`08-拦截点清单与取舍.md`（S/A/B 清单）、
  `06-自愈与热注入.md`、`04-可借鉴清单.md`。
- 同目录 `pig2mod/`（5 通道 + 伪不死）、`forever-night-sword/`（服务层抢跑、席位清扫、FreshLoader）。
- 设计文档：`_research/01-调研/05-攻击层级/共享契约保护-设计.md`、`docs/policy.md`、`docs/learn.md`。

## 8. 工作方式约定（用户偏好）

- 交付要**先证据后结论**；PASS/FAIL/SKIP 分开，SKIP 不许写 PASS。
- 改完**要打包、要 push**（不推 tag，除非用户明确说）。
- **不允许以"风险/复杂"为由不做**；允许"默认保守 + 可关闭 + 自我豁免"。
- 共享文件只有 lead 改；子代理只改认领文件，多智能体并行。
- 不写"已通过"如果没有命令输出；拿不到就写"未取到"。

## 9. 推荐下一步（按顺序）

1. 先处理 §10（重建含启动参数修复的 dist 或升版本），再打 tag + Release
   （先看 `dist/README.md` 的未验证清单，确认可接受）。
2. **接线轮**：`AdmissionHold` → native CFLH；`V1 keepclinit`；F1/F5 已完成，继续 F2/F4/F6/F7 的真实 hook。
3. 真机轮：`C:\mcv` 原服或等价服复跑 P1/P2/P3 清单；把 `dist/README.md` 的未验证项逐个划掉。
4. 收尾：清理 2.6.0 残留、统一旧文档措辞。

## 10. 2026-12-14 后续修复（待发版）

- **编辑器启动参数生成不再输出失效的 `-agentpath`**：在 `C:\Windows\System32` 工作目录下双击 jar 时，
  `StartupArgs.resolveNativeLib()` 会把第一个候选拼成 `C:\Windows\System32\native\...`，且 DLL 不存在
  仍写入 `-agentpath`；JVM 在初始化阶段因 agent 库加载失败直接退出，Minecraft 没有启动，
  导出日志只剩几行（看起来像“被清空”）。
- 修复：DLL 查找改为“显式属性 → 工作目录 → 自身 jar 目录/仓库根 → 游戏目录 → 从自身 jar 提取内嵌库”；
  找不到时**不输出 `-agentpath`，只输出 `-javaagent`**，进场标记降为 `STARTUP_JAVAAGENT`。
- 验证：`--self-test` **203/203**、`PolicyEditorTest` **228/228**、`PolicyCoreTest` **592/592**、
  `AdmissionTest` **51/51**（2026-12-14）。
- **危险区在单人开作弊时仍显示“需要管理员权限”**：根因不是 OP，而是编辑准入引用了
  `CtrlPlane.gateAllows(id)`，该函数返回的是**该开关自己在 native 快照里的当前值**；开关默认关闭时
  就形成“off 不能变 on”的自锁。已移除编辑路径的这层自锁（客户端 `canEdit`、服务端 `MechanicService.validate`），
  保留 OP/持剑/限频与 native 执行面判定；`CtrlPlane.gateAllows` 已删除。
  验证：`--self-test` **203/203**、`PolicyEditorTest` **228/228**、`PolicyCoreTest` **592/592**、
  `CtrlPlaneTest` **37/37**、`MechanicDangerousTest` **111/111**。
- **已原地重建 2.6.3 dist**（同一版本，未打 tag；含上述两项修复；随后 12-15 再次重打，见 §11）：
  当时为 3,602,032 B / sha256 `e90475cec6…`；`--self-test` 203/203；内嵌 DLL 当时为 `build-260`（440,677 B / `34322798…`）。

## 11. 2026-12-15 P4 Native Hook v1（F1/F5，已打包）

- **F1**：`ss_guardhooks.c` 把 JVMTI 47 个敏感槽原子替换为 wrapper（`ss_hook.c` 安装/回滚），按 `jvmtilock.mode=report|silent|error|off` 记录/拒绝/停用；我方 env、平台/未知调用 fail-open；`off` 不装锁。状态 `jvmtilock: ... native=installed|not-installed`。
- **F5**：10 条注入 API + `jvm.dll!GetEnv` 真实 detour；`instrument.dll!Agent_OnAttach` 沿用 attachguard 钩子并叠加 F5 判定。`injectguard=report` 记录后放行、`deny` 只拒绝已识别外来调用方；未知 fail-open + `injectguard.unknown`；E1–E7 与 attachguard 的 trust/sskey 分离。
- **attachguard native 覆盖**：新增 `GetProcAddress(...,"Agent_OnAttach")` 覆盖点（instrument.dll/我方/trust 除外）；audit 记录、block 返回 NULL 拒绝；状态 `covers=java-agent+getprocaddr-agent-on-attach;native-direct-call-not-covered`（不宣称 native 全覆盖）。
- **2026-12-15 默认口径更新（批次 2）**：独立拦截基线固定 `attachguard=block`、`jvmtilock.mode=error`、`injectguard=deny`，不随 coexist/defend/purge 降级，仅显式 override 可降；`exitblock` 默认 `log`、删除 `scan`（旧值兼容为 `log` 并写 `policy.diff reason=deprecated-scan`、`block` 仅显式 override）；`deathtrap.yield` 默认 `off`；`libguard=report` 等全量拦截保持保守默认。同步改 `PolicyCatalog` / `PolicyResolver` / `assertDefaults()` / native 默认 / 生成启动参数 / 文档 / 测试。
- **2026-12-19 attachguard policy 真正接线**：`EntryEarlyAttach` / `NativeChannel` 从实际生效 `policy.json`（`-Dstar_sword.policy.dir` > 存在的 `<mods>/config/star_sword/policy.json` 兼容 override > `<gameDir>/config/star_sword/policy.json`）解析 `attachguard` 并作为 `attachguard=<值>,attachguardsource=policy|default` 传给 native；任何缺失/损坏/校验失败回落 `block`。native `ss_policy.c` 每次 `policy.loaded` 调 `ss_attachguard_apply_policy()` 应用有效值（`attachguard.mode.applied source=...`）；ready-pending 窗口仅 `request=block` 的待提升态才拒绝，`audit`/`log`/`off` 一律不拒；`off` 不装 hook 且在场 hook 直通。`PolicyFiles.save()` 保存时同步原子写 `policy.state.tsv`（同一 `PolicyResolver` 结果 + 回读校验）；`attachguard.status`/`star_sword_guards.status` 显示 `source=`。真机客户端（临时游戏目录 + 真实 `mods/`：SuperSteve 6.12.13x）验证：`off` → `attachguard.off action=noHook`、`attachguard.mode.applied source=policy value=off`、无 `pending.blocked ... ssagt`、无崩溃；`audit` → `pass rc=0 reason=untrusted(audit)`；`block` → `pending.blocked`（旧行为）；损坏 policy + 陈旧 state=off → `entry.attachguard value=block source=default fallback=invalid`。
- **与第三档解耦**：F1/F5 不引用 `AdmissionWhitelist` / `pluginguard.tier` / W1–W3；`run-jvmtilock-selftest` 含 tier=3 用例，`tools/WhitelistDecouplingTest.java` 覆盖 W3 trust 增删。
- **离线验证（2026-12-15，本轮实际输出）**：`selfcheck.ps1` 648 项 OK；`run-jvmtilock-selftest.ps1` 38 项 OK；`run-injectguard-selftest.ps1` 43 项 OK；`run-attachguard-selftest.ps1` 99 项 OK（`-SoakSeconds 10`）；M0 19 / M2 40 / DUMP 24 / CHECK 11 / SELFHEAL 30 项 OK。Java：`--self-test` 211/211、`PolicyEditorTest` 236/236、`PolicyCoreTest` 592/592、`CtrlPlaneTest` 37/37、`MechanicDangerousTest` 111/111、`WhitelistDecouplingTest` 11/11。
- **打包**：2026-12-15 已原地重打 `dist/star_sword_mod-2.6.3.JAR`（同一版本、未打 tag）：
  3,641,037 B / sha256 `98c48ca53ab4d3bb2c4cac5c741f4744538fbfaa253c4d732f809cf056b6f6aa`；
  内嵌 DLL 481,431 B / sha256 `3e04d83c9b7bc20b3832a1977adf4502cf57bb608a5a24d5a0d2f25e1d7879e9`（`build-260`）；
  `--self-test` 211/211。
- **打包（2026-12-16 11:19 再次原地重打，同一版本、未打 tag）**：3,756,744 B / sha256
  `0e847fb6add2dad67081c00cef5f14d76a08c81a0b4a03040326eaaa9ed5bd67`；内嵌 DLL 491,799 B /
  `69964dad977c2b82fccec8e0cfe189be798824066fef6cef93c7467df6776130`（`build-timing`，含 TLS 修复）；
  内嵌 early companion 25,849 B / `eef5da84447239e16fe1746f6c4cc87df6cfbbb7155920ea213792657321b541`
  （`Automatic-Module-Name: star.sword.early.a`）；`--self-test` 210/210。
- **打包（2026-12-16 发布包随附 star_sword_early.jar + Release 按 tag 上传）**：`distJar` 改为从主 JAR
  内嵌 `early/star_sword_early.jar` 原样取出并校验与本次 `earlyJar` 一致，自动写出
  `dist/star_sword_early.jar`（固定名）+ `dist/star_sword_early.jar.sha256`；主包仍内嵌该 early jar，
  单主 jar 自动部署/首启 fallback 行为不变。`release.yml` 改为从 tag 推导版本并校验 `mod_version`，
  `fail_on_unmatched_files: true` 保留，只上传当前 tag 的 4 个附件，不再用 `dist/star_sword_mod-*` 通配。
  文档同步：根 `README.md` 安装步骤、`dist/README.md` 2.6.3 附件清单、`docs/workspace-map.md` §4。
  **验证（2026-12-16 实际输出）**：离线 `compileJava jar reobfJar distJar`（`-PssNativeLib=native\starsword_jvmti\build-timing\starsword_jvmti.dll`）BUILD SUCCESSFUL；
  主包 3,756,744 B / `0e847fb6add2dad67081c00cef5f14d76a08c81a0b4a03040326eaaa9ed5bd67`，early 包 25,849 B /
  `eef5da84447239e16fe1746f6c4cc87df6cfbbb7155920ea213792657321b541`；主包内嵌 `early/star_sword_early.jar` 解包与
  `dist/star_sword_early.jar` 逐字节一致（`byteEqual=True`）；early MANIFEST 含 `Automatic-Module-Name: star.sword.early.a`，
  `META-INF/services/cpw.mods.modlauncher.api.ITransformationService` 声明 `cn.autoforged.star_sword_early.EarlyEntryService`；
  `--self-test` 210/210；`EntryLayerTest` 106/106、`EarlyExecGuardTest` 30/30、`SeatGuardTest` 48。
  本地按 tag `v2.6.3` 模拟 release 推导：只匹配 `star_sword_mod-2.6.3.JAR`、`star_sword_mod-2.6.3.sha256`、
  `star_sword_early.jar`、`star_sword_early.jar.sha256` 四项（旧通配会匹配 19 个历史文件）。
  真实 Forge 47.4.29 专用服（`build\timing-verify\server`）：双 jar → `logs/star_sword_early.marker` `entry=its`、
  `entry.selected=its`（证据 `build\release-verify\run-dual\server-logs\`）；仅主 jar → 自动部署 companion
  `本次启动=fallback/runtime-attach`、`entry.selected=runtime-attach`、无 marker（`build\release-verify\run-main-only\server-logs\`）。
  服务器 mods/ 已恢复运行前内容（含对手 jar，仅本机 `build/`，不入库）。
  **tag/Release**：提交 `42317fe` 已推送 `origin/main`；`v2.6.3` 标签已推送，Release 工作流完成，
  附件恰为 4 项（`star_sword_mod-2.6.3.JAR` 3,756,744 B、`star_sword_mod-2.6.3.sha256` 416 B、
  `star_sword_early.jar` 25,849 B、`star_sword_early.jar.sha256` 384 B），无历史版本包：
  <https://github.com/jkoyli/star_sword_mod/releases/tag/v2.6.3>。
- **边界/未做**：不真机、不改版本号、不打 tag；F2/F4/F6/F7 未动；不承诺 MPatch/JCplrMsg 或任意改类执行已被根治。
## 12. 2026-12-15 批次 2（声明→state→组件）

- 默认基线：ttachguard=block、jvmtilock.mode=error、injectguard=deny 作为独立基线，不参与 mode 映射、不被 coexist/defend/purge 降级，仅显式 override 可降；PolicyCatalog / PolicyResolver（BASELINE 来源）/ native 默认 / agent 默认 / 启动参数 / 文档同步。
- exitblock 默认 log、删除 scan；旧 policy.json 的 scan 兼容为 log 并写 policy.diff reason=deprecated-scan；lock 仅显式 override。deathtrap.yield 默认 off。
- 2-0A：PolicyStore 解析 gameDir：-Dstar_sword.policy.dir → sun.java.command --gameDir → -Dforge.gameDir → user.dir；日志 policy.path.resolve。2-0B：mechanic-editor Instance.launchGameDir 区分 HMCL 隔离/非隔离实例；状态文件写 presets_source_path / presets_values。
- 2-1：agent 新增 PolicyStateView（200ms 读 policy.state），exitblock/s3 热读；yield/counter/contractl2 读 policy 快照；exitblock mode reload 日志。2-2：启动参数为 restart 项重建 -D 与 agentpath/javaagent 选项，native jvmtilock 种子。2-3：生产路径 GuardSupport.setSink 落盘 policy log。
- 验证：compileJava jar reobfJar :agent:jar :mechanic-editor:jar BUILD SUCCESSFUL；--self-test 210/210；PolicyCore 584、PolicySource 42、PolicyPath 30、ExitBlock 62、AttachGuard 149、WhitelistDecoupling 11、Batch2Wiring 25、PolicyEditor 235、P4NativeGuard 107、DeathTrapCounter 49 全 0 失败；native check-defaults.ps1 53 项 OK。native DLL 本机缺 MinHook.h 未能重编，C 源码改动未进入运行 DLL；真机 Forge 客户端/服务端未跑。

## 13. 2026-12-15 批次 3（P-1 工具链 + 3-0..3-6）

- **P-1 native 工具链已修**：`native/starsword_jvmti/build-mingw.ps1`（仓库内可复现入口）与工具链 `build-jvmti.ps1` 的 Direct 分支都显式带 `native/minhook/include`、`src/hde` 与 5 个 MinHook 源文件；TMP/TEMP 固定到工作区 `build/tmp-native`。`build-batch3/starsword_jvmti.dll` = 489,103 B / sha256 `4fbbd387ba8abcd02715f30f19fd8ee843aae3b64fb890b11085fd9bfaf6e77a`。`build/libs/star_sword_mod-2.6.3.jar` 已嵌入该 DLL（哈希一致）与 `early/star_sword_early.jar`；dist 历史包与版本号未动。
- **P-1 验证**：`selfcheck.ps1` 648 OK、`check-defaults.ps1` 53 OK、ctrl 74、jvmtilock 38、injectguard 43、attachguard 99、deathtrap 34、admission 13 项全 OK；`Batch3P1Test` 32/32（独立基线 + 模式不降级 + 预启动 fallback）。
- **P-1 真机服务端（C:\mcv，Forge 47.4.29，本轮实际跑）**：无 policy/无 -D 时 `policy.baseline` 为 attachguard=block、jvmtilock.mode=error、injectguard=deny；`guards-native.status` 为 `jvmtilock: mode=error native=installed`、`injectguard: mode=deny native=installed`；native 先 `attachguard.ready.pending waitMs=300000`（audit pending 等 Java 就绪），Java agent 自己的 attach 被放行，随后 `attachguard.trust.load entries=1` + `attachguard.promoted mode=block source=ready-file key=present trustEntries=1`；最终 `attachguard.status` `mode=block armed=1 trust=1 ready=applied`，证明默认 block 下本模组自己的 Java agent 仍被信任、不被自己拦住（端到端真机证据）。
- **3-0/3-2 自动进场**：新增独立早期服务包 `src/early/java/cn/autoforged/star_sword_early/*` 与 `earlyJar` 任务，产物 `mods/star_sword_early.jar`（无 mods.toml）提供 ITS `EarlyEntryService`；主 jar 不再带 ITS 服务声明，并由 `EarlyCompanionDeployer` 自部署 early jar（下次启动生效）。实测 ITS 真被 ModLauncher 加载：`logs/star_sword_early.marker` `entry=its order.premain=first`，`logs/star_sword_entry.log` `entry.selected=its` → `entry.prestart=ok`（helper 约 4.0s）→ `entry.selected=its+helper`；`policy.loaded order.premain=first`；`SeatGuardRuntime` 增加早期包前缀后不再出现 `seatguard.capture.fail reason=no-own-seat`，`admission.allow ... star_sword_early.jar reason=W2`。ITDS 仅能从启动 classpath 加载，mods/ 中的 ITDS 服务不会被 ModLauncher 发现（文档已写明）；失败/不可用时 `entry.fallback reason=...` 后走运行期 native→java→self→jcmd 阶梯。
- **3-1 EventGate**：补 mixins.json `minVersion=0.8`；实测 ASMEventHandler 在启动层、`eventbus` 带 module-info，Mixin 不可达且持续 `MissingHandler`。改为 `guard/EventGateBridge` 在 FMLLoadComplete 用 Unsafe 包装 `ASMEventHandler.handler` 字段（兼容 eventbus 6.0.5 的 `List` 与 6.2.x 的数组 priorities），不破坏监听器对象身份；删 `ASMEventHandlerMixin` 及其 MixinProbe 期望。真机 `eventgate.hook kind=reflection-asmeventhandler-handler eventClasses=180 wrapped=788 listeners=887`，随后 `eventgate.stats seen=20 skipped=0 exempt=2 registration=15 unknown=3` 等计数持续写入 `logs/star_sword_policy.log`。
- **3-3 deathtrap**：`ss_deathtrap.c` 方法名兼容 `setScreen`/`m_91152_` 互为别名与 `/` 候选；等待 300 次上限超时后显式 `deathtrap.native.disabled reason=target-not-resolved|thread-not-found` 并写状态；selftest 34 项含 SRG/反向别名/缺失目标 disabled。
- **3-4 AdmissionHold**：新增 `admission/AdmissionNativeHold`，把 V1 持有类+keepclinit 同步到 `<hollowdir>/admission.tsv`；native CFLH 每秒刷新并命中生成；`ss_hollowgen_generate_ex` 支持 keepclinit；`admission.hold.load`/`admission.nativehold`/`admission.loadhollow` 日志；夹具 13 项覆盖 clear（clinit 清空）/keep（clinit 保留）与后续加载类被拦；Java `Batch3AdmissionHoldTest` 11/11 覆盖 `v1=irreversible` 日志。
- **3-5 watchdog**：`WatchdogGate.repairGateWithTimeout` + agent 选项 `tickgatetimeoutms`（默认 60000）使 loading/no-tick-advance 持续超时后降级允许修复并打 `repair.gate.degraded`；tick 读不到仍不降级。`WatchdogGateTest` 177 检查全过。加载期 deferred 约 4–9s（真实服务端 deferred task 约 4.5s，客户端旧日志约 5–9s），属加载期等待，本批不优化，仅加超时降级。
- **3-6 attachguard.coverage**：native 状态行与 AgentStatus/文档统一为 `covers=java-agent+getprocaddr-agent-on-attach(loadAgentPath/loadAgentLibrary=covered);native-direct-call-not-covered`；明确 native `loadAgentPath`/`loadAgentLibrary` 经 GetProcAddress 解析时纳入覆盖，直接调用/启动期 -agentpath/进程注入不纳入。
- **真机/未验证**：以上真机结论来自专用服务端（`C:\mcv`）真实启动/停止；真实 Forge **客户端**未跑（3-0/3-2 的客户端侧验证步骤见 `docs/boot-timing.md` §3-0）。发布版 ModLog 默认静默，运行期验证看 marker/entry/native/policy 日志与 `/starsword agent status`。
## 14. 2026-12-16 批次 4（接线/观测语义/绕过面）

- 详细条目、字段与命令见 [`batch4.md`](batch4.md)；默认档位全部未变（attachguard=block、jvmtilock.mode=error、injectguard=deny、exitblock=log、tier=1、threadguard=off、其余 report）。
- **4-0a**：ready-pending 窗口收紧为"仅放行我方 Java agent 引导（`star_sword_agent*.jar` / early/agent 路径），其它外部 attach 一律拒绝"；`READY_WAIT_MS` 300000→30000；`attachguard.ready.pending` 带 `window=open/waitMs=`，`promoted` 带 `tookMs=`，`status` 新增 `state/peak/peakArmed/waitMs/waitedMs/window`，AgentStatus 展示。仍在超时/自检失败时保留 audit fail-open（有逐条日志与 reason，避免误拒自己人）。
- **4-0b**：首次/更新部署 companion 时始终提示"本次 fallback、下次 early-ITS 生效"；新增 `devDualJar` 任务产出 `build/dev-dual/` 双 jar（主 jar + star_sword_early.jar），未改 `dist/` 与版本号。发布包是否随包提供第二个 jar 待用户确认。（2026-12-16 用户已确认：发布包随附 `star_sword_early.jar`，见 §11 末条）
- **4-0c**：新增 `entry/StartupDiagnostics`（退出钩子写 `logs/star_sword_entry.log`：`mod.phase`、`jvm.shutdown.start`）；EntryEarlyAttach/EntryActivation/EarlyCompanionDeployer 增加重复/并行路径日志。
- **4-0d**：真实 Forge 客户端（HMCL 1.20.1-Forge）两次启动验证：`build/client-run/batch4-client2`（进世界、overlaySeen、CLIENT ALIVE）与 `batch4-client3`（主菜单存活 101s）。`logs/star_sword_guards.status` 实测 `render registered=2 clean=150`、`probe ticks=16`、`libguard checked=1 self=1`；`logs/star_sword_mod_1785589476.log` 由发布 jar + `-Dstar_sword.log=true` 写出；`star_sword_entry.log`、`attachguard.status`、`guards-native.status`、`heartbeat` 字段均已实测出现。
- **4-1**：`GuardProbe` 接 GuardService 每 5s：F6 FieldWriteGuard/Mixinguard(F4)/ThreadGuard(默认 off，仅外来 mod 栈线程)/RenderGuard；客户端 `RenderGuardProbe` 采样 window/mainRenderTarget；`NativeChannel` 加载内嵌库前调 `LibGuard.check`；`ServiceTableAdapter` 在 `serviceGuard=enforce` 时反射摘除 ModLauncher `serviceLookup`/`plugins` 条目（TransformStore 已注册链不撤销）；Java 守卫计数落盘 `logs/star_sword_guards.status`。
- **4-2**：InjectGuard/GuardSupport 路径规范化（长路径/UNC/引号/file URL/%20/乱码/扩展名/mod 段），报告字段带原始+规范化路径与判据，细分计数保留旧键。
- **4-3**：attachguard.status / guards-native.status 新增 `state`/`peak*`，heartbeat 新增 `peakTicks`；退出 disarm 写 `state=exited`。
- **4-4**：`StartupIntegrity.verdict` 对 total<=0 返回 UNKNOWN（不输出 CLEAN），snapshot 记 `state=incomplete`；ChannelMonitor 在 server tick 前把 mod 标 pending，不写 critical.txt / 不写 mod=dead。
- **4-5**：ModLog 默认静默；`-Dstar_sword.log=true` 已在发布 jar 真机验证写出 `logs/star_sword_mod_1785589476.log`。
- **4-6**：dispatch 条件链所有 early return 带 `blockedBy=<id>`（开关全关 40t 限频记 `blockedBy=switches-off`）；`attack_remove_including_players` 开启且 `clear_remove` 时清场移除纳入玩家（不做归零/反射清零，仍走既有移除路径），`StarSwordAttack/EntitySearchHelper/KillLockProfile` 规则统一。
- **4-7**：pluginguard neutralize + targets=[] 显式告警回落 report；attachguard fail-open 见 4-0a。
- **4-8**：`methodcancel.spec.stale` 覆盖 sha-mismatch 与基线失败（expected/actual/reason）；未加载条目保留 pending/wait 不误报 stale；是否扩展可选 `source=` 字段待用户确认。
- **验证**：离线测试全 PASS（Batch4Wiring 27、InjectGuardPath 89、DispatchBlockedBy 77、MethodCancelStale 29、StartupIntegrity 41、P4NativeGuard 107、MechanicDangerous 111、PolicyCore 584、PluginGuard 111、WhitelistDecoupling 11）；jar `--self-test` 210/210；native DLL `build-batch4` sha256 `fcbdbb96...`，selfcheck 648/53/101 OK。
- **遗留/下一批（批次 5 建议）**：① F4/F6 生产扫描目前以 mods/ 未受信任 jar 的已加载类为范围、只出 report 计数，enforce 需接入 agent 加载期 transformer（F4 需拿到平台类后变换字节）；② `ServiceTableAdapter` 只摘服务表条目，未撤销 TransformStore 已注册 transformer；③ 4-0a 仍存在 ready-pending 窗口（已收紧+可见，非零窗口是自身引导所致）；④ methodcancel spec 加可选 `source=` 字段以区分缺失 jar；⑤ attachguard ready 等待/状态字段可加进 selftest 更多断言；⑥ 真实客户端只验证到主菜单/世界加载与 F7 计数，未做 adversary 场景。

## 15. 2026-12-16 批次 5（分段时机验证 + native TLS 崩溃修复）

- 详细记录、时间线、命令与证据路径见 [`timing-adversary-verify.md`](timing-adversary-verify.md)；对手为
  `!Forever_Night_Sword-r300.jar`（sha256 `e21d72c2…`，只读副本在 `build/timing-verify/adversary/`，未入库）。
- **验证状态摘要（本次实测，非历史数字）**：
  - 服务端真实 Forge 47.4.29：纯我方 1a/1a'/1b/1c 全 DONE（首启 fallback + companion 部署；二次/双 jar
    首启 ITS `entry.selected=its+helper`，helper 约 4.0–4.1 s）；对手同场修复后 run4/5/6 全 DONE。
  - **抢跑结论**：对手 ITS 在服务端与客户端都先于我方 ITS 执行（决定因素是 ModLauncher
    `serviceLookup` 的 HashMap 迭代序（键 = ITS `name()`）：实测 `[mixin, fml, yongye_watch,
    star_sword_earlyentry]`，**与 jar 文件名/`!` 前缀无关**；2026-12-16 追加的 `!!star_sword_early.jar`
    对照实验顺序不变，见 timing 报告 §3.1；且其
    initialize 收尾后我方 activate 才发生）；对手 `ILaunchPluginService` 在类加载期先改写
    `Entity/LivingEntity/Player/ServerPlayer/SynchedEntityData`，我方 Java agent 在 FMLLoadComplete 后
    `retransform` 同一批类（我方输入比纯我方基线多 198–1,386 B），我方 1/1/1/9/4 处注入仍被应用。
    落后点是**服务层顺序 + Java 注入挂载时机**（设计内后手），不是 helper/启动参数失败。
  - **默认拦截**：`attachguard=block`、`jvmtilock.mode=error`、`injectguard=deny` 保持武装；我方 agent
    走 `pending.bootstrap.allow` → `promoted`；对手 r300 在 mods jar 下 `ownJarPath()=null` **不发起
    attach**（故“拦对手 agent”未取到）；真实客户端同场 OmniMobs agent 自附加被 `attachguard.pending.blocked`
    拒绝两次。服务端 `injectguard.deny=0`，客户端 `deny=25/26`（`get_env` 调用方 `lwjgl.dll`，记录为默认口径副作用）。
  - **分段 4 回退**：首启只主 jar、删除 companion、`agent-jar-missing`、`helper-timeout:30030ms`、对手先启
    （我方 fallback 运行期 attach）均实测可见；重复进场/重复部署告警未构造出触发（SKIP）。
  - **`methodcancel` spec stale**：客户端 r285 spec 对 r300 的 `ModNetwork.class`（`b22c8a77…` ≠
    `59ee5c0a…`）触发 `methodcancel.spec.stale … action=skip`，按预期告警，不计入抢跑失败。
- **发现并修复的缺陷（FAIL→PASS）**：旧 DLL `build-batch4/fcbdbb96` 在对手同场、保留配置的第 2/3 次
  服务端启动中，`starsword_jvmti.dll` 于 `ss_inject_denied+0x33`（`mov (%rax,%rsi,8)`，TEB
  `ThreadLocalStoragePointer`）发生 0xC0000005 崩溃（2/2，无 hs_err，WER 定位）；根因是
  `ss_guardhooks.c` 在运行期 LoadLibrary 的 MinGW DLL 中使用 `__thread` 静态 TLS。已改为 Windows TLS API
  （`TlsAlloc/TlsGetValue/TlsSetValue`）并把 `java.home` 缓存改为进程级一次初始化；新 DLL
  `native/starsword_jvmti/build-timing` sha256 `69964dad977c…`（491,799 B），主 jar 已内嵌同哈希。
  回归：native selfcheck 648 / check-defaults 53 / injectguard 43 / jvmtilock 38 / attachguard 101 全 OK；
  jar `--self-test` 210/210；服务端对手同场 run4/5/6 连续 3 次 DONE。对照：我方单独（保留配置）DONE、
  对手单独 DONE。
- **仅测量改动的代码**：`EntryActivation.activate` 增加一行 `[star_sword:timing] at=… nano=…` stdout
  诊断（不改行为/默认值）；其余为本批次报告与工具脚本 `tools/timing-server.ps1`。`dist/`、版本号、tag 未动。
- **未验证/下一批（优先级见报告 §9.4）**：客户端 in-world 对手矩阵；`setHealth/getHealth` 注入的
  运行时行为与最终字节共存性（需最终字节 dump）；对手“改写调用点”专项；重复进场告警夹具；premain
  发布形态仍待用户确认；helper 超时迟到回写 `entry.fallback` 的语义竞态已记录、本批未改。

## 16. 2026-12-16 pig2mod 1.20.1-2.8.3 尝试

- 详见 [`pig2mod-2.8.3-attempt.md`](pig2mod-2.8.3-attempt.md)；样本 sha256 `40af7684…`，只读副本在 `build/pig2-2.8.3/`（未入库），
  HMCL `mods/` 已恢复原状。
- **专用服**：pig2mod 2.8.3 的 ITS 因 `MyLib2.checkForgeVersion()`（classpath 无 `1.20.1-47.`）抛
  `ServiceConfigurationError`，未激活；我方 ITS+helper 正常、DONE。`admission.deny … pig2mod … reason=not-whitelisted`。
- **客户端（HMCL）两次**：pig2mod 检测到 `mods/` 里别的 ITS jar（`star_sword_early.jar`）后，在 ITS 静态初始化时
  启动新进程（`-javaagent:pig2_agent`、`-DPig2.hukkatsu=true`）并 `Runtime.halt(0)` 老进程（+8 s，harness 记
  `SELF-RESTART`）；新进程 170 s 存活于主菜单（`jstack` 显示 `GLFW.glfwWaitEventsTimeout`，首次的
  `CLIENT STALLED` 是 latest.log 空闲误报）。重启后其 agent 过滤 `ModDirTransformerDiscoverer.candidates`，
  我方 ITS 不再被发现：无 marker/helper、`order.premain=later`、`seatguard.capture.fail no-own-seat`，
  回退 `RUNTIME_ATTACH`；`-Dstar_sword.log=true` 在重启进程丢失（ModLog 未更新，与 `f02` 静态一致）。
  我方 watchdog 在加载门 60 s 后 `repair.gate.degraded` 并 retransform 7 类；`injectguard.deny=683`（主要是
  `lwjgl.dll` 的 `get_env`）；无 crash。
- **“默认进入我方拦截白名单”未复现**：服务端/客户端均 `admission.deny … reason=not-whitelisted`
  （`admission.skip state=off tier=1`），`trust.jsonl` 缺失/为空，无 W1/W2/W3 命中；若仍有历史证据需提供日志行/版本。
- **未验证**：pig2mod 对事件/Mixin/注入的逐项拆除、`MyWatcher` 退出路径、in-world 场景；未改任何默认口径与代码。

- **追加（2026-12-16，顺序归因修正）**：`!!star_sword_early.jar` 对照实验（`build/timing-verify/runs/order-bang-adv`）证明
  ITS 的 `onLoad/initialize` 先后由 ModLauncher `serviceLookup` 的 HashMap（键 = 服务 `name()`）决定，
  **与 jar 文件名/`!` 前缀无关**：`debug.log` 仍是 `[mixin,fml,yongye_watch,star_sword_earlyentry]`，对手输出仍在前。
  改 jar 名还会让主 jar 按固定名重新部署 `star_sword_early.jar`（下轮双 ITS 风险）。详见 timing 报告 §3.1。

- **后续会话参考准备**：早进场顺序（ServiceLoader 实例化序 / 模块名 / provider clinit 通用防护 / ITDS 未触发 / 硬编码名称清单）见
  [`early-entry-order-prep.md`](early-entry-order-prep.md)。结论：Native/JVMTI 需要启动参数；无参数路线若要早于对手，
  先做模块名（`Automatic-Module-Name`）探针确认，再把通用“启动窗口 exec/exit 防火墙”放进 provider `clinit`（不点名对手）。
- **追加（2026-12-16，实验 1；provider 顺序结论已更正）**：当时曾把 provider 实例化序判断为
  `ModuleLayer.nameToModule`（HashMap）values 序（模块名哈希桶序），并给 earlyJar manifest 加
  `Automatic-Module-Name: star.sword.early.a`。**2026-12-16 默认客户端复现推翻了这一判断**：
  ModLauncher 的 `ITransformationService` provider 由 JDK `ServiceLoader` 遍历 SERVICE 层，
  `Configuration.modules()` 是 `Set.of(...)`（每个 JVM 随机迭代序），AMN/桶序不能保证我方
  `EarlyEntryService.<clinit>` 先于 `pig2xform`；同一对发布包实测一跑装上 guard、另一跑 pig2 先重启。
  详见 [`pig2-default-restart-crash.md`](pig2-default-restart-crash.md)。`dist/`、版本、tag 未因此改动。
- **追加（2026-12-16，实验 2 完成；当时默认关闭，其后改为默认开启，见下一条）**：新增 `EarlyExecGuard`（纯 JDK SecurityManager 窗口），仅在
  `-Dstar_sword.earlyguard=on` 时于 `EarlyEntryService`/`EarlyDiscoveryHook` 的 `clinit` 安装，按“mods 来源且非我方 +
  exec/exit/halt”阻断，窗口 `-Dstar_sword.earlyguard.windowSec`（默认 120s），被拦调用栈写
  `logs/star_sword_early_guard.log`；新增离线测试 `tools/EarlyExecGuardTest.java` 25/25。实测：pig2mod 客户端
  两次 `exec` 被拦、无自重启（但 pig2 的 clinit 摘掉了我方 ITS 席位，本轮靠 `runtime-attach` 兜底）；r300 客户端
  `entry.selected=its`、helper ok；专用服与 `EntryLayerTest`/`SeatGuardTest`/`P4TransformTest`/`Batch4WiringTest`/
  `SelfGuardTest`/`--self-test` 均 PASS。首次 pig2 客户端 +74s 的 C2 编译器 `hs_err` 未复现，归因未定；
  详见 [`early-entry-order-prep.md`](early-entry-order-prep.md) §3 与 [`boot-timing.md`](boot-timing.md) §11。`dist/` 未动。

- **追加（2026-12-16，marker/helper 前移到 clinit + hs_err 分析）**：`EarlyEntryService.clinit` 现在先装 guard（显式开关时）
  再调用 `EntryActivation.activateOnce`（`src/early` 与 `src/main` 两份同步；`initialize` 仅在未进场时兜底；`activateOnce`
  幂等，不重复写 marker/起 helper/告警），因此对手在 `onLoad/initialize` 前摘掉我方 ITS 席位也不丢早进场。离线：
  `EntryLayerTest` 106/106（新增 clinit 写 marker 断言）、`EarlyExecGuardTest` 30/30、主 jar `--self-test` 210/210、
  `StartupTimingCheckTest` 14 OK。实机：客户端 pig2 + 我方（`build/client-run/clinit-pig2-1`）席位被摘仍产生
  marker/`entry.selected=its`/`entry.prestart=ok`，pig2 `MyCheckB#f01` 多次 exec 被拦，无自重启；服务端 r300
  （`build/timing-verify/runs/clinit-activation-r300`）`[star_sword:timing]` 早于 r300 首次 onLoad 输出。hs_err 分析：
  首次 pig2 客户端 +74s 的崩溃线程是宿主 JDK `C2 CompilerThread0`、fault 在 `jvm.dll+0x34c2d9`、编译纯 JDK
  `MethodHandleImpl$CountingWrapper::maybeStopCounting`，崩溃栈无我方 native/pig2 帧；hs_err Events 显示 56.1–57.5s
  有一波他人 redefinition（含 pig2/第三方/我方 early 类）；第二次 pig2、r300、基线未复现。保留 `replay_pid9740.log`；
  详见 [`early-entry-order-prep.md`](early-entry-order-prep.md) §3 与 [`boot-timing.md`](boot-timing.md) §11。
  `dist/`、版本号、tag 未动；客户端 mods 已恢复（pig2mod/r300 为 `.disabled`，early jar 为 17773 B 原包）。

- **追加（2026-12-16，席位战与三方客户端）**：`SeatGuardRuntime`（默认 `readd-own`）对 pig2 不可用：pig2 在
  `MyXformService.name()/onLoad()`（其间 `invalidOtherXformService()` 换 `serviceLookup` 表）就摘掉我方席位，而
  seatguard 在 `StarSwordMod` 构造才捕获 → `seatguard.capture.fail reason=no-own-seat`；即使事后补回，ModLauncher
  也不会重跑 `onLoad/initialize/transformers`（早进场已靠 clinit）。三方客户端（pig2+r300+我方，
  `build/client-run/threeway-pig2-r300-1`）实测：pig2 摘了 r300 的 ITS+LPS，r300 日志“哨兵登记位被摘——已把自家
  服务补回服务表/护盾登记位被摘——已把自家实例补回插件表”，首轮巡逻“处理器：别家增强处理器在岗（不抢桌，只补席）
  ｜服务表：外来服务席位 1 个（pig2xform；Core 共存模式开=不清）”；未出现 r300 删除/注销我方模组，也未删他人 jar。
  r300 清理外来席位/监听/CFT 需 `core_coexist=off` + `shield|allreturn`（源码 `YongyeGuard`/`EventBusGate`/
  `YongyeStasisLock`），默认只报告。详见 [`pig2mod-2.8.3-attempt.md`](pig2mod-2.8.3-attempt.md) §9。
- **追加（2026-12-16，EarlyExecGuard 默认开启）**：按用户要求把默认口径改为“默认阻止 mods 来源且非我方代码的
  exec/exit/halt”，`-Dstar_sword.earlyguard=off|false|0|no`（或 `star_sword.earlyentry=off`）可关；窗口默认
  `windowSec=0`（整局保持，显式正数才自动卸下）；判据不读 trust 名单（“未知”=所有非我方 mods 来源），不点名
  对手。`EarlyExecGuardTest` 30/30、`EntryLayerTest` 106/106、主 jar `--self-test` 210/210 均 PASS。默认实机：
  专用服 r300（`build/timing-verify/runs/default-guard-r300`）Done、`install.ok windowSec=forever`、marker/helper
  ok；客户端 pig2（`build/client-run/default-guard-pig2-1`）`install.ok windowSec=forever`、pig2 exec 被拦、
  无自重启、存活 +127s、marker/prestart ok。边界：不读 trust 名单（所有非我方模组均视为未知）；只拦 Java
  checkExec/checkExit（不拦 native exit/其他关闭方式），SecurityManager 可被有权限代码替换/移除；需要 early jar
  在场（首启仅主 jar 时下一轮才生效）。详见 [`boot-timing.md`](boot-timing.md) §11 与
  [`early-entry-order-prep.md`](early-entry-order-prep.md) §3。

## 17. 2026-12-16 默认设置 pig2 重启与重启后 C2 崩溃（定位完成，未改行为）

- 全量记录见 [`pig2-default-restart-crash.md`](pig2-default-restart-crash.md)。样本仍是 pig2mod 2.8.3
  （sha256 `40af7684…`）；证据目录 `build/pig2-default/`，初始 mods/config 备份
  `backup-20261216-164314/`。
- **A 有两个原因**：① 16:32 现场是旧装配（主包 3,641,037 B 无内嵌 early；early 17,773 B 无 guard/AMN），
  所以 16:35 崩溃子进程根本没有 guard 类；② 当前 dist 两包在无参数默认下也存在 provider 顺序竞争：
  `releasepair-pig2-1`/`recheck-1`/`on-1` 装上 guard 并拦 `MyCheckB#f01`，同样的包
  `releasepair-pig2-2`/`recheck-2` 却由 pig2 先重启（无本次 `install.ok`/`blocked`）。有主包 4 次
  与“新 early、无主包”4 次合计 8 次默认运行：5/8 次 pig2 先、3/8 次 guard 先；失败 run 的父 debug
  已保留并显示 early jar 被发现。
  根因是 ModLauncher 通过 `ServiceLoader` 遍历 SERVICE 层，
  JDK `Configuration.modules()` 是 `Set.of(...)`（每 JVM 随机迭代），AMN 的“HashMap 桶序”假设不成立；
  旧 `build.gradle`/handover 记录已更正。仅 `-Dstar_sword.earlyguard=on` 不能解决该顺序问题。
- **B**：受控 `off-1`（显式 off）复现重启子进程 C2 崩溃：`C2 CompilerThread6`、`jvm.dll+0x68f9b1`、
  编译 `MethodHandleImpl$CountingWrapper::maybeStopCounting`；该 hs_err **未加载 `starsword_jvmti.dll`**，
  guard 关闭，pig2 子进程命令行带 `-DPig2.hukkatsu`/`-javaagent:pig2_agent`，崩溃前有 pig2 自身类 redefine。
  对照：无 pig2 不崩；仅 pig2（无重启）不崩；无我方主包的 7 次 pig2 子进程未崩（小样本）。直接原因是
  JDK C2，与 pig2 重启链强相关；pig2 redefine 的因果与我方主包是否提高触发率仍未统计证明。
- **本轮未改运行逻辑/默认口径/版本/dist/tag**；仅新增本记录、更新索引/handover，并更正
  `build.gradle`、`EarlyEntryService` 的顺序注释。可行修复方向（未实现）：early jar 改用显式
  `module-info` 的 `provides`（避开 pig2 的 `META-INF/services` 扫描，但 guard 顺序竞争对其它 ITS 仍在）；
  或启动器/安装器做 pre-ITS agent（唯一能保证 guard 先装，但改启动形态）；或升级 JDK 验证 B。
- 未取到/未验证：`releasepair-pig2-2` 的父进程 `debug-1.log.gz` 被后续轮转覆盖（发现行已现场读取）；
  只放主包的首启形态、in-world、长稳、Windows WER/事件查看器、minidump 未取；测试后 mods/config 已恢复。
- **追加（2026-12-16 晚，可选 premain 路径实现）**：`star_sword_early.jar` 增加
  `Premain-Class: cn.autoforged.star_sword_early.EarlyPremain`；带
  `-javaagent:<gameDir>/mods/star_sword_early.jar` 时 EarlyExecGuard 在 ModLauncher/ITS 之前安装，不受
  provider 随机顺序影响。实机 `premain-pig2-1/2`（当前 dev-dual 两包 + pig2）：`install.ok` 在进程启动
  （11:36:13.906 / 11:38:39.366），pig2 `MyCheckB#f01` exec 被拦、无自重启、marker/prestart ok；
  无参数默认仍 8 次 5 次 pig2 先（不可靠）。`EarlyExecGuardTest` 32/32、`EntryLayerTest` 106/106、
  主 jar `--self-test` 210/210。**改动只在源码/dev-dual**；v2.6.3 tag/Release（主包 `0e847f…`、early
  `eef5da…`）未动、未覆盖；要发布 premain 修复需新版本并确认是否把该参数作为默认安装说明。
  详见 [`pig2-default-restart-crash.md`](pig2-default-restart-crash.md) §11 与 [`boot-timing.md`](boot-timing.md) §11。
- **追加（2026-12-16 晚，IWP 客户端无参数先手；仿 echoes-of-legend）**：`star_sword_early.jar` 新增
  `EarlyWindowHook implements ImmediateWindowProvider` 与 `META-INF/services/net.minecraftforge.fml.loading.ImmediateWindowProvider`；
  Forge 在实例化 ITS provider 前调用 `ImmediateWindowHandler.load` 枚举 IWP，钩子的 `<clinit>` 即安装
  EarlyExecGuard 并 `EntryActivation.activateOnce("its", null)`。实机 `build/client-run/iwp2-pig2-1/2`
  （SERVICE 层仅 pig2+early 两模块、r300 禁用、无 `-javaagent`/`-agentpath`）：
  `[star_sword:timing]`/guard `install.ok` 在 `Trying GL version` 之前（12:35:49.860/49.854、12:38:16.281/16.271），
  pig2 `MyCheckB#f01` exec 被拦、`SELF-RESTART=False`、存活 +126/+127s、marker/helper `prestart=ok`。
  客户端无参数即可确定先手；服务端不枚举 IWP，仍走 ITS/premain。IWP 只在客户端 early window 开启时生效。
  **改动只在源码/dev-dual**（early 28,922 B `eea279ad…`、main 3,759,390 B `4e1e94c1…`），未改已发布 v2.6.3
  tag/Release（early 仍 `eef5da…`）；要交付需新版本。详见
  [`pig2-default-restart-crash.md`](pig2-default-restart-crash.md) §13。
- **追加（2026-12-16 晚，世界图标自动截图 `lwjgl.dll` 崩溃复现）**：v2.6.3 两包 + r300 + pig2 新建世界时
  两次在 `GameRenderer.takeAutoScreenshot` 写 64×64 `icon.png` 时崩于 `lwjgl.dll+0x1318`
  （hs_err pid 3944/2140）。“复跑同一世界不崩”是因为 `tryTakeScreenshotIfNeeded` 把 0 字节 `icon.png` 也视为
  已存在；删除 icon 后，用 `saves/ss_icon_probe`（世界 7 副本）+ QuickPlay + `-PostWorldSec 45` 可 2/2 复现
  （`build/client-run/iconprobe-release-r300-long*`）。当前 dev-dual IWP 两包同样步骤 2/2 未崩
  （`iconprobe-iwp-r300-long*`），无 r300 也未崩；样本小、未定因，不能据此断言 IWP 修复。详见
  [`pig2-default-restart-crash.md`](pig2-default-restart-crash.md) §14。客户端 mods 已恢复为 release 两包 +
  r300/pig2 启用，测试世界副本已删除。