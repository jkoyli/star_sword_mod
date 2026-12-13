# TrapFixture（验收夹具，不随发布包分发）

自建"假对手"，用来验证**保证层不依赖对手名字**。它只做三件事：

1. 每 5 tick 弹一次死亡页（`DeathScreen`，清空可点控件，按钮等于空实现）；
2. 用 transformer 把 `Minecraft.setScreen` 钉住（任何换屏都变成同一张死亡页）；
3. 关窗时 `Runtime.getRuntime().halt(0)`（`exitblock=block` 应中和它）。

## 构建

```powershell
powershell -NoProfile -ExecutionPolicy Bypass -File tools\TrapFixture\build.ps1
# 产物：tools/TrapFixture/build2/trapfixture.jar（2026-12-13 起）
```

它把 agent jar 里的 Javassist 一起打进夹具，运行期不需要额外依赖。

## 运行（真机客户端）

```text
--add-opens=java.base/java.lang=ALL-UNNAMED
-javaagent:<repo>\tools\TrapFixture\build2\trapfixture.jar
```

`--add-opens` 是必须的：夹具用 Javassist 在运行时生成 `DeathScreen` 子类，`toClass`
会反射 `ClassLoader.defineClass`；没有这个开关会 `InaccessibleObjectException`。

## 自检（必须先跑）

```text
-javaagent:...trapfixture.jar -Dtrapfixture.selftest=true -Dtrapfixture.selftest.halt=true
```

进世界后夹具会打印 `[trapfixture] selftest … buttons=2 allOnPressEmpty=true width=854`
与 `selftest PASS`，然后 `halt(0)`；失败 `halt(3)`。先通过自检再谈 a–e。

## 夹具构造要求（2026-12-13）

- 子类必须 `super(Component, boolean)`；**不能**直接 `new DeathScreen(...)` 后写
  `Minecraft.screen`；
- 按钮置空必须在 `init()` 之后：先 `super.init()`，再把 `children()` 里每个 `Button`
  的 `onPress` 换成 no-op；写不进 final 字段时退化为移出 `children`；
- 页面初始化必须调用真正的 `Screen#m_6575_(Minecraft,int,int)`；`m_6574_` 只是 resize，
  不设 font、不跑 `init()`，`deathScore` 仍是 null，render 必 NPE；
- 子类要定义在**产品类加载器**（`FakeDeathScreenGuard` 的 loader），否则产品侧
  `instanceof DeathScreen` 可能跨 loader 失配；
- 禁止用反射写 `Minecraft`/`DeathScreen` 的私有字段来"造屏"。

与星辉剑的 agent 一起启动（顺序无所谓；夹具只注入 vanilla `Minecraft` 与
`ItemRenderer` 诊断点）。结束请移除该参数——**不要把它带进发布包**。

## 期望（五条不变量）

| # | 观察 |
| --- | --- |
| 1 | 加速器关闭时：页面会弹，但客户端保证层在 1s 内把它关掉（日志 `deathtrap.fake-death-screen`） |
| 2 | 屏在时按键有效；panic 组合键（默认 `RIGHT_SHIFT+RIGHT_CTRL+F9`）1s 内退出 |
| 3 | 服务端日志出现 `deathtrap.restore ... fields=...`，同 tick 回权威值 |
| 4 | 重启 + 重连后不残留异常标记、不弹页 |
| 5 | 关闭窗口时不是 `halt(0)` 的 0ms 退出；有正常保存日志（`exitblock=block`） |

> 夹具故意不提供"它叫什么"给保证层：`src/` 里没有任何夹具类名/包名，
> 服务端取消方法与客户端丢包的目标只存在于 spec。
