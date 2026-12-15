# AGENTS.md — star_sword_mod

本文件是仓库内编码会话的约定，补充 DeepSeek Harness 的默认规则。用户当前任务的明确要求优先。
开工先读本文件；其余文档按需读取，**不要整篇扫描**。

## 1. 项目速览

- Minecraft **1.20.1** / Forge **47.x**（当前 `gradle.properties`: 47.4.10）/ **JDK 17** / Gradle Wrapper 8.14.x。
- modid：`star_sword_mod_1785589476`；版本与依赖以 [`gradle.properties`](gradle.properties) 为准。
- 定位：管理员武器模组。对所在 JVM 实例有最高权限，约束是三条：**点名/影响可控、可观测、可撤销（重启复位）**。
- 当前主线入口：[`docs/workspace-map.md`](docs/workspace-map.md)（目录职责、构建发包）与
  [`docs/handover-2.6.3.md`](docs/handover-2.6.3.md)（现状、5 个坑、已知缺口、工作方式）。
  文档索引见 [`docs/README.md`](docs/README.md)。
- 文档里的项数、类数、测试数会过期；**以代码与真实命令输出为准**，不要把旧数字当验收标准。

## 2. 读取纪律（先省 token，再动手）

- 读之前先明确“这次读取要回答什么问题”。
- 先用 grep/glob 定位，再用 `offset/limit` 读片段；默认单次不超过约 200 行，确有必要再续读。
- 定位源码：先用关键词 grep [`docs/code-index.md`](docs/code-index.md)（逐文件用途索引，**不要整读**），再只读命中文件的片段；不要通读 `src/` 或整个包。索引由 `tools/code-index.ps1` 生成，过期时以代码为准并重跑脚本。
- **不要整读 [`README.md`](README.md)**。项目定位/构建/自测按需读对应章节；日常入口是 workspace-map 与 handover。
- 不要遍历或整目录读取 `_research/`（1500+ 文件、不在 git）与 `tools/`。任务确实需要时，按具体路径或索引读单个文件。
- 不把 `build/`、`.gradle/`、`run/`、`dist/`、`src/generated/` 当源码读。`logs/` 只在调试运行时按关键字读尾部。
- 大输出只取尾部/关键字，或重定向到文件；不要把整份日志贴进上下文。
- 同一文件读一次即可，后续用 `edit`；不要反复重读已看过的内容。
- 预计超过约 10 步的任务先 `todo_write` 建清单；跨子系统/长任务先 `create_goal`。
- 大范围调研、API 查询、文档梳理交给 `subagent`（可用更便宜的模型）或 `workflow`，只把结论与文件路径带回主会话。
- 输出被截断时要说明截断，不得假装看全。

## 3. 完成契约（禁止悄悄降级）

- **用户列出的要求就是验收标准。** 不得擅自替换为近似实现、占位、默认关闭、TODO、“先这样能用”。
- 本项目的“可降级 / fail-open”是**产品设计内的实现手段**，不等于可以缩短用户需求。
  任何需求层面的减法（少做一项、换弱语义、降档位）都必须由用户明确批准。
- “风险大/复杂/耗时”不是不做的理由。允许的替代是“默认保守 + 可关闭 + 自我豁免”，不是放弃需求。
- 没有真实命令输出，不得写“通过/已完成”。结论必须**先证据后结论**；`PASS` / `FAIL` / `SKIP` 分开写，
  `SKIP` 不许写成 `PASS`；拿不到输出就写“未取到/未验证”。
- 必须使用标准构建入口（见 §5）。**不得用 `javac` + 手工 `jar` 拼接绕过环境问题**；
  标准命令失败就按真实报错修复或如实报告为环境缺口。
- 代码改完后重新编译、打包，并运行相关测试。发布包用 `distJar`；除非用户明确要求，不推 tag。
- 交付收尾遵循 handover §8：改动后打包并 push（用户另有指示除外）；共享文件只有 lead 改，
  子代理只改自己认领的文件。

## 4. 难题处理协议（退让前必须走完）

遇到编译失败、注入不生效、运行期异常或 API 不存在时，按顺序执行：

1. **复现并读第一条真实错误**，定位到文件:行或日志原文。
2. **查本地**：相关 docs、已有实现、依赖类（反编译或 `javap`），以及 `_research/` 中对应主题（按具体路径）。
3. **寻找等价实现**：至少尝试 3 个不同方案，记录每个方案与结果。常见阶梯：
   - 缺方法/字段：查超类、接口、映射名；用 Access Transformer、Mixin `@Accessor`/`@Invoker`，
     或项目已有的反射工具（如 `util/ReflectionHelper`、`sever/SeverReflect`）。
   - 注入不生效：换注入点、事件或生命周期；查 mixin 配置与 `mixinmon/` 自检；跑 `MixinCoverageTest`。
   - Forge 事件不合适：查同一生命周期的等价事件、订阅方式或 tick 兜底。
   - Java 通道做不到：核对 native CFLH/JVMTI 是否已有等价能力（见 `docs/jvmti-native.md`、`native/README.md`），反之亦然。
   - 运行期行为不符：先验证 reobf/映射、mixin 与日志证据，再改实现。
4. **仍无解才报告阻塞**，且不得静默降级。报告必须包含：
   - 被阻塞的需求条目与精确症状（错误原文/日志行）；
   - 已尝试的至少 3 个方案及各自结果；
   - 根因判断与仍可行的选项；
   - 需要用户决定的事项。用 `ask_user_question` 给出明确选项：
     “继续尝试 / 允许等价实现（说明差异）/ 接受降级（说明影响）”。
5. 只有用户明确批准后才可缩小范围；最终答复必须列出未完成项及其原因。

## 5. 验证入口

- 编译（离线，必须带这些参数）：
  `.\gradlew.bat compileJava -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline`
- 出可安装产物：`.\gradlew.bat jar reobfJar -x createMinecraftArtifacts -I gradle\offline-pins.gradle --offline`
- 自动选 JDK 17：`.\build.ps1 clean build`（或 `--offline build`）
- 发布包：`distJar`（详见 [`docs/workspace-map.md`](docs/workspace-map.md) §4 与 README「构建」）。
- 自测矩阵见 README「自测」与 handover §3/§11；常用：
  - `java -jar dist\star_sword_mod-<ver>.JAR --self-test`
  - `java -cp "build\tools-test;build\classes\java\main" PolicyCoreTest`（编辑器相关用 `PolicyEditorTest`）
  - native：`native\starsword_jvmti\selfcheck.ps1`、`native\patch\selftest.ps1`、`tools\jvmti-attach\build.cmd`
  - 测试类输出目录因批次而异（如 `build\tools-test`、`build\tools-260`、`build\admission-test`）；
    先确认目录与 classpath，缺类时按对应 docs 的 `javac` 命令行重新编译。
- 真机脚本在 `tools/mc-*.ps1`；其中的默认路径是作者本机示例，需按本机环境替换。

## 6. 改动约束

- 单一事实来源，优先复用而不是新开路径：
  - 写血量：`helper/AttackHealthWriter`；实体移除：`helper/EntityRemover`；攻击路由：`helper/StarSwordAttack`。
  - 开关/默认值：`policy/PolicyCatalog`（另有 `policy/PolicyResolver` / `PolicyRuntime`），先查再新增。
  - 策略/状态文件只写在 `config/star_sword/` 等既定位置，不改磁盘上的其他模组 jar。
- `reobfJar` 是生死线：未 reobf 的包运行期会 `NoSuchMethodError`。
- V1（已 hollow 的类）进程内不可还原，这是已知边界，不要试图“修好”它；对抗席位要诚实报告 `contested`。
- 多智能体并行时：共享文件仅 lead 改，子代理只改认领文件；集成前复核 diff 并运行相关测试。
- 改动完成后按需更新 `docs/handover-2.6.3.md` / `docs/README.md` 的适用版本与链接，不要把历史数字复制进新结论。


## 7. 单个会话进度管理
位置：.dsh/progress/<会话 ID>.md。环境变量 DSH_SESSION_ID 已经可用，其值例如 session-bdd0ab47-…，所以用会话 ID 命名天然隔离，多会话不会互相覆盖冲突。
内容固定且短（≤ 约 1KB）：
目标与验收标准
已完成项，并附上验证命令和证据所在位置（日志、测试输出或提交）
正在改的文件、当前分支和工作区状态
下一步
阻塞、决策、已知边界
更新时机：里程碑处、长命令或大读取前后、压缩即将触发时（用 Context 面板查看占用）；用 edit 做小块更新，不要整篇重写；不要每步都写，否则写入本身会产生额外 token 消耗，还会污染上下文。
谁写：主会话（lead）写自己的进度；子代理只写自己的分支说明，或把结论回报主会话；共享文件仍只由主会话修改。
会话开始或压缩后：第一件事先读这份文件，再继续。
提交策略：该目录加入 .git/info/exclude（或个人 .gitignore 规则），保持本地、不提交到仓库；需要长期留档的内容写进 docs/ 或 handoff，不要把临时进度文件混进仓库。
与已有机制配合：goal/todo 是会话内的结构化状态，进度文件补齐跨会话、跨压缩和可交接；两者并用，不冲突。


### 技能

项目技能位于 `.dsh/skills/star-sword/`（仓库根目录下，DSH 自动发现）。遇到本仓库的具体构建、测试、
Mixin/API、native 排查问题时加载该技能，不要靠猜。
