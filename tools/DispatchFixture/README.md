# DispatchFixture（B6 夹具）

独立小模组，只用于 dispatch 验收，不进正式包。

## 组成

| 文件 | 作用 |
| --- | --- |
| `DispatchFixtureMod` | `@Mod("dispatchfixture")` 入口 |
| `mixin/ServerLevelMixin` | `@Inject(method="m_8793_", at=HEAD)`，每 tick 调 `FixtureRuntime.tick` |
| `FixtureRuntime` | 首次 tick 把 `ServerLevel.entityTickList` 换成 `FixtureTickList`（复制旧条目）；之后每 tick 在"容器仍是 FixtureTickList"时补回标记盔甲架 |
| `FixtureTickList` | 空子类，仅用于类型身份判断；`swapcontainer --entities` 换成普通 `EntityTickList` 后自愈停止 |
| `FixtureLps` | 自注册 `ILaunchPluginService`（`META-INF/services/cpw.mods.modlauncher.serviceapi.ILaunchPluginService`），不做转换，用来验证 launch 服务门 |
| `FixtureLate` | **启动时不加载**的后加载类；`probe()` 正常返回 42，加载期打空后返回 0 |

Minecraft 调用全部写成 **SRG 名**（`m_*` / `f_*`），夹具用 `javac + jar` 直接构建、没有 Mixin refmap，
因此 `@Mixin(remap = false)` + `method="m_8793_"`。只适用于 Forge 1.20.1 生产运行时（SRG）。

## 构建

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\DispatchFixture\build.ps1
# 产物：tools/DispatchFixture/build/dispatchfixture.jar
```

classpath 全部来自 Gradle/ForgeGradle 缓存与 `C:\mcv\server\libraries`：
`forge-...-srg.jar`、`forge-...-universal.jar`、`javafmllanguage`、`eventbus`、`modlauncher-10.0.9`、
`mixin-0.8.5`、`asm-9.5`、`asm-tree-9.5`；不引入新依赖。

## 已跑用例（2026-12-13，workspace 等价服）

- D1 持续压制 30s：RCON 每 2s `kill @e[type=minecraft:armor_stand]`，实体被反复加回（heal delta=8）；
- D2 `dispatch hollow dispatchfixture.jar --confirm`：`classes=1 methods=7 failed=0`，kill 后 5s 实体不再出现；
- D3 重启服务端：wrapper 重新安装、heal 恢复，`FixtureLate.probe()=42`；
- D4 加载期打空：验收服显式 `-Dstar_sword.dispatch.testload=true` 打开门控测试命令，
  `dispatch loadclass ...FixtureLate probe` 返回 **0**，native 日志
  `dispatch.loadhollow class=cn/autoforged/dispatchfixture/FixtureLate bytes=329 source=preGenerated count=1`；
  默认 testload=false 时该命令不存在（生产不提供该后门）；
  > B3 硬化后（native 按同一规则自己生成）同一命中应记
  > `source=nativeGenerated methods=N bytes=…`；上面的旧证据保留为"当时 DLL 只读预生成字节"的记录。
  > 生成失败会先记 `dispatch.loadhollow.fail … action=failOpen`，再回退预生成字节（`fallback=1`）。
- D5 `swapcontainer --entities --confirm`：`old=FixtureTickList new=EntityTickList copied=1`，kill 后不再加回；
  重启后 wrapper 恢复、自愈恢复。

证据：`_research/04-证据/logs/2026-12-13-dispatch与打包.md`。
