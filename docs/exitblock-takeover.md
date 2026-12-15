# exitblock：接管 vs 放行（关停语义）

> 适用版本：2.3.30 起（2.6.3 核对） · 最后核对：2026-12-14
>
> 适用：`exitblock=block`（默认档是 `log`：记录后照常执行；`scan` 已删除，旧值兼容为 `log`；`block` 仅显式 override）。本文只描述**关窗/退出路径**；
> 业务代码里的 `System.exit` / `Runtime.halt` 行为不变。
> 相关代码：`client/ExitBlockTakeover.java`、`agent/AgentHooks.onHalt`、`agent/ExitBlockTransformer`。

## 1. 为什么需要"接管"

`exitblock=block` 会把第三方模组类里的 `Runtime.halt(int)` 改写成桥接调用。桥接**只中和**、
不执行原退出，然后返回调用方。这在普通业务代码里是正确的（进程继续活着）。

但关窗/退出路径不一样：对手把 `halt` 注入到原版关停方法（实测是 `Minecraft.close()` 入口），
中和后原版会继续销毁 GLFW，却没有停集成服务器。随后 Server thread 还在 tick，调用
`GLFW.glfwGetTime` → `JNI.invokeD` 得到 Native Method NPE：

```text
java.lang.NullPointerException: Exception ticking world
    at org.lwjgl.system.JNI.invokeD(Native Method)
    at org.lwjgl.glfw.GLFW.glfwGetTime(GLFW.java:4775)
    at net.minecraft.server.MinecraftServer... (Server thread)
```

所以"竞态异常消失"不能靠继续中和，必须在返回前把**原版关停**做完。

## 2. 来源判据（不认第三方模组名）

只使用两个事实：

1. **线程**：当前线程是渲染线程（名字含 `render`，原版为 `Render thread`）；
2. **阶段**：调用栈里出现原版关停帧
   - `net.minecraft.client.Minecraft.close`（窗口销毁），或
   - `net.minecraft.client.Minecraft.destroy`（原版退出），或
   - `Minecraft.runTick` + `Window.shouldClose()==true`（用户点 X）。

`Minecraft.getInstance()` / `getSingleplayerServer()` / `MinecraftServer.halt(boolean)` 通过反射调用，
同时接受开发名与 SRG 名（`m_91087_` / `m_91092_` / `m_7570_`），**不写死任何第三方类名**。

- 命中 ⇒ **接管**（下一节）。
- 未命中 ⇒ **放行**到原行为：`block` 档中和并记 `exitblock.blocked`，不接管。

## 3. 接管做什么

```text
Stack/thread 判定 → 渲染线程 + Minecraft.close
  → IntegratedServer.halt(true)   // 服务器线程 stopServer()：玩家/区块落盘，然后 join
  → exitblock.takeover shutdown=clean ok=1 tookMs=…
  → 我方类 System.exit(0)（同步，不再返回原版 close()）
```

- `halt(true)` 是原版 `MinecraftServer.halt`：先让服务器线程走 `stopServer()`
  （`Saving players` / `Saving worlds` / `All dimensions are saved` / 关闭 level storage），
  再 join；返回即代表世界已保存、服务器线程已结束。
- 成功后**同步** `System.exit(0)`，不返回 `Minecraft.close()`：否则窗口先销毁、渲染线程
  还会再 tick 一帧，仍可能撞上 GLFW Native NPE。
- 多人/已销毁路径没有集成服务器：记 `detail=server=none`，仍然以 0 正常退出。
- 我方类（`cn.autoforged...`）不在 exitblock 改写范围，所以这里发起的 `System.exit` 不会被自己拦。

## 4. 失败一律 fail-open

| 情况 | 日志 | 行为 |
| --- | --- | --- |
| 成功 | `exitblock.takeover shutdown=clean ok=1 tookMs=…` | 保存后正常退出 |
| 异常 | `exitblock.takeover shutdown=failed ok=0 reason=exception tookMs=…` | 记 `failOpen=1` 后**放行原始 `Runtime.halt`** |
| 超时（默认 30s） | `… reason=timeout tookMs=30000` | 同上 |
| 强制失败（反向验证） | `… reason=forced` | 同上 |
| 非退出路径 | 只有原来的 `exitblock.blocked` | 中和 + 日志，不接管 |

超时可用 `-Dstar_sword.exitblock.takeoverTimeoutMs=<ms>` 调整（夹在 100ms–120s，生产默认 30000）。
反向验证开关：`-Dstar_sword.exitblock.takeoverFail=true`（**只用于验收**，不写进发布启动参数）。

## 5. 窗口关闭路径的期望行为

1. 用户点 X（或对手在关窗路径调 `halt`）→ `Minecraft.stop()` 把 `running` 置 false；
2. 主循环退出 → 原版 `Minecraft.destroy()` → `close()`；
3. exitblock 在 `halt` 调用点识别出关停阶段 → 接管：保存世界、停集成服务器；
4. 进程以 0 退出；下次启动能正常加载该存档（无 region 损坏/load 错误）。

**验收时必须同时看三件事**：接管日志、无 "GLFW 已销毁时 server 仍在 tick" 异常、
存档下一次可加载。只凭"异常没了"不算通过。

## 6. 一句话

> `block` 不是"把退出拦掉让进程半死不活"；在关窗路径上它是"把硬 halt 换成一次原版关停"。
> 接管不了就放行硬 halt（fail-open），绝不静默地停在半关闭。
