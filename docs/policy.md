# 策略与开关总表（2.5.0）

> 适用版本：**2.5.0** · 默认姿态：**coexist（只记录，不主动清除）** · 最后核对：2026-12-14
>
> 本文的开关表由 `PolicyCatalog.markdownTable()` 生成；**代码里的唯一映射源**是
> `src/main/java/cn/autoforged/star_sword_mod_1785589476/policy/PolicyCatalog.java`。
> 编辑器、运行时解析、native 状态文件都读这一份，文档不得手写第二套默认值。

## 1. 文件与格式

`config/star_sword/policy.json`：

```json
{
  "version": 1,
  "mode": "coexist",
  "override": {
    "attachguard": "audit"
  },
  "pluginguardTargets": [],
  "updatedAt": "2026-12-14T01:00:00Z",
  "by": "PolicyEditor"
}
```

| 字段 | 含义 |
| --- | --- |
| `version` | 格式版本，当前 `1` |
| `mode` | `coexist` / `defend` / `purge` |
| `override` | 逐项覆盖；只允许总表里的 id 与档位值 |
| `pluginguardTargets` | `pluginguard=neutralize` 时点名的 jar SHA-256（64 hex） |
| `updatedAt` / `by` | 审计字段，运行时只展示，不参与判定 |

解析失败（坏 JSON、未知档位、非 64 hex）**不会崩溃**：
`PolicyStore` 回落到 `coexist` 默认文档，并在日志/`agent status` 里标注；原文件保持原样，
等待管理员修正或编辑器确认保存。`purge` 缺 targets 是例外：文档保留，`PolicyResolver`
把 mode 降为 coexist 并记 `policy.forced coexist`，编辑器保存仍拒绝。

## 2. 优先级与强制回落

```
override  >  mode 映射  >  代码默认
```

三条强制回落（写入 `PolicyResolver.forced`，日志 `policy.forced coexist`）：

1. `mode=purge` 但 `pluginguardTargets` 为空 ⇒ 降回 `coexist`；
2. `coexist` 下出现主动清除档 ⇒ 用 coexist 安全值：
   `pluginguard=report`、`seatguard=off`、`deathtrap.counter=report`、
   `contractl2=dryrun`、`s3=dryrun`；
3. `pluginguard=neutralize`（无论来源）但没有 targets ⇒ 降为 `report`。

## 3. 开关总表（唯一映射源）

| id | 档位取值 | 代码默认 | 生效方式 | 风险 / 说明 |
|---|---|---|---|---|
| `policy.mode` | coexist / defend / purge | `coexist` | hot | 总档位：coexist 只记录；defend 武装拦截；purge 主动清除点名目标（只对本次进程生效）。 |
| `attachguard` | off / audit / log / block | `audit` | restart | 拦截运行期 java agent 附加（`-javaagent`/`-agentpath` 在启动期，不受此开关管理）。 |
| `exitblock` | off / scan / log / block | `log` | restart | 改写 `System.exit`/`Runtime.halt` 调用点；transformer 只在启动期注册，改档需重启。 |
| `pluginguard` | off / report / neutralize | `report` | restart | 关闭 `mods/*.jar` 里的抢跑者服务；neutralize 必须先在 targets 点名 SHA-256。 |
| `seatguard` | off / readd-own / strip-foreign | `off` | hot | 服务席位策略：readd-own 重加我方；strip-foreign 摘外来（白名单 FML/Mixin/AT/自己）。 |
| `deathtrap.counter` | off / report / hollow | `report` | hot | 死亡陷阱计数与关屏：hollow 会把命中方法改成默认返回。 |
| `deathtrap.yield` | on / off | `on` | hot | 是否礼让原生死亡屏（on=只在判定命中时接管）。 |
| `contractl2` | off / dryrun / block | `dryrun` | hot | 共享契约 L2：dryrun 只写计划；block 才写回标准字节。 |
| `s3` | off / dryrun / audit / enforce | `dryrun` | hot | S3′ 可逆隔离：enforce 会改写/隔离被判定来源的类。 |
| `dispatch` | off / on | `off` | hot | 管理员定向处置命令面（默认关；只展示，不进普通开关 UI 的可编辑区）。 |

### 3.1 档位映射

| 开关 | coexist | defend | purge |
|---|---|---|---|
| `attachguard` | audit | block | block |
| `exitblock` | log | block | block |
| `pluginguard` | report | report | neutralize |
| `seatguard` | off | readd-own | strip-foreign |
| `deathtrap.counter` | report | report | hollow |
| `deathtrap.yield` | on | on | on |
| `contractl2` | dryrun | dryrun | block |
| `s3` | dryrun | dryrun | enforce |
| `dispatch` | off | off | off |

`attachguard` / `exitblock` / `pluginguard` 是 **restart**：它们依赖 native 武装或
transformer 注册时机，改文件只写盘，不改变本进程；编辑器会显示“已保存，重启后生效”。
其余是 **hot**：200ms 内重新解析并生效。

## 4. 热加载与 native

- Java 侧 `PolicyRuntime` 以 **200ms** 周期检查 `policy.json` 的 mtime/size；
  变化后重新解析、计算有效值、原子写 `config/star_sword/policy.state.tsv`。
- native（`ss_policy.c`）同样 **200ms** 轮询 `policy.state.tsv`，只读、不写；
  日志事件 `policy.loaded` / `policy.forced`，并通过 `nativecmd` 的 `policy.status` 暴露。
  `forced=1` 时 native 打 `policy.forced mode=... forced=1`，明细以 Java 日志为准。
- `policy.state.tsv` 字段：

```
version<TAB>1
mode<TAB>coexist
attachguard<TAB>audit
...
order.premain<TAB>first|later
pluginsSeen<TAB>N
forced<TAB>0|1（1 = 本次有强制回落；明细只在日志）
updatedAt<TAB>...
```

`order.premain=first` 的判据：本进程有 `-agentpath`（或 agent 属性
`star_sword.agent.entry=STARTUP_AGENTPATH`），且 native 在 `Agent_OnLoad` 而非
`Agent_OnAttach` 里初始化。`agent status` 会显示这一行。

## 5. targets 与 trust

- `pluginguardTargets`：**只接受 64 位十六进制 SHA-256**，按目标 jar 的整文件哈希点名；
  不做“按文件名/按前缀”的模糊匹配。`purge` 档下为空 ⇒ 保存按钮禁用、运行时降级。
- `config/star_sword/trust.jsonl`：启动完整性/attach 守卫的运营 allowlist，
  一行一个 JSON；编辑器的 targets 页只做“列表增删 + SHA 校验”，**不做 TOFU**，
  也不自动把新 jar 加进信任。
- 所有处置只改内存字节，**不修改/不加锁/不改名对手 jar**；FreshLoader 从 jar 重载是读操作，
  我们只接受“重启恢复”的边界。

## 6. 双击策略编辑器（2.5.0）

发布 jar 的 manifest 带：

```
Main-Class: cn.autoforged.star_sword_mod_1785589476.policyeditor.PolicyEditorMain
```

三种入口（**推荐第 3 种**）：

```powershell
# 1) 双击 dist\star_sword_mod-2.5.0.JAR —— 不推荐：
#    Windows 的 .jar 关联常指向 Java 8 的 javaw，会报 "A Java Exception has occurred"
#    （UnsupportedClassVersionError：class file 61 vs 52）
# 2) 命令行指定游戏目录（用 JDK 17 的 javaw）
javaw -jar dist\star_sword_mod-2.5.0.JAR --game-dir C:\mcv\server
# 3) 包装脚本（自动找 dist 或 build/libs + 自动找 JDK 17 + --self-test 预检）
dist\policy-editor.cmd C:\mcv\server
```

`policy-editor.cmd` 的候选顺序：`JAVA_HOME` → `where java` → 常见 JDK 17 安装目录；
选定后**先跑 `--self-test`**，非 0 退出就打印该 Java 的真实报错（含 `UnsupportedClassVersionError`
原文）并停下，不会出现"双击闪一下什么都没有"。

编辑器**只依赖 JDK 17 + Swing**，不加载 Minecraft/Forge 类；它只读写
`config/star_sword/*`，不碰 `mods/*.jar`，不要求游戏正在运行。

页面：

1. **档位**：coexist / defend / purge；实时列出该档会改变哪些开关（读 `modeDelta`）；
2. **开关总表**：按组列出 10 项，显示 `id | 当前有效值 | 来源 | 默认值 | 生效方式 | 风险`；
   restart 行灰底标“需要重启”，hot 行实时写文件；
3. **targets**：pluginguardTargets（64 hex 校验）+ trust.jsonl（增删 + SHA 校验）；
   purge 且 targets 空 ⇒ 保存禁用；
4. **启动参数**：按游戏目录生成 premain 优先参数（`-agentpath` 最前 + `-javaagent` + 选项串），可复制；
5. **诊断（只读）**：policy.json / mechanic.state.tsv / persist.tsv / active.tsv /
   `logs/star_sword_early.marker` 的存在、mtime、摘要；当前进程是否在跑、是否 premain 先手。
6. **保存**：原子写 + 确认框；purge 二次确认（“清除目标全部功能、只对本次进程生效、重启恢复”）。

## 7. 离线验收

```powershell
# 总表/回落/热加载/顺序
java -cp "build\tools-test;build\classes\java\main" PolicyCoreTest
# 编辑器模型一致性 + 坏输入
java -cp "build\tools-test;build\classes\java\main" PolicyEditorTest
# 编辑器无 MC classpath 自检
java -cp "build\classes\java\main;build\tools-test" cn.autoforged.star_sword_mod_1785589476.policyeditor.PolicyEditorMain --self-test
```

未验证项（真机）：双击文件关联、游戏运行中改 restart 开关的真实生效、purge 对真实对手 jar 的效果。
