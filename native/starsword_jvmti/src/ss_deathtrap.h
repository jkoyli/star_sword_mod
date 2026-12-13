/*
 * ss_deathtrap.h — A2：假死亡屏的 native 判定/关屏（不进 setScreen）
 *
 * 目标：Java 侧守卫可能被对手掏空；native 用 JVMTI MethodEntry 在
 * `Minecraft.setScreen(Screen)` 入口拿参、判定 `instanceof DeathScreen` + 本地权威血量 > 0，
 * 命中时直接把 `Minecraft.screen` 字段写成 null、调旧屏 `removed()` / `grabMouse()`，
 * 再 ForceEarlyReturnVoid 短路原方法体（因此**不调用 setScreen**，也不会再走 Java 归因）。
 *
 * 配置（全部可由 options 覆盖，便于纯 JVM 夹具）：
 *   deathtrap=1|0                 默认 1
 *   deathtrapclass=<点号类>        默认 net.minecraft.client.Minecraft
 *   deathtrapmethod=<方法名>       默认 setScreen
 *   deathtrapsig=<JNI 签名>        默认 (Lnet/minecraft/client/gui/screens/Screen;)V
 *   deathtrapslot=<局部变量槽>     默认 1（实例方法 0=this）
 *   deathtrapscreen=<点号基类>     默认 net.minecraft.client.gui.screens.DeathScreen（沿父类链匹配）
 *   deathtraphealth=<类>:<静态字段> 默认 cn...client.NativeDeathScreenBridge:AUTHORITY_HEALTH（float）
 *   deathtrapscreenfield=<候选名>  默认 f_91080_/screen（'/' 分隔候选）
 *   deathtrapscreendesc=<字段描述符> 默认 Lnet/minecraft/client/gui/screens/Screen;
 *   deathtrapremoved=<候选方法>    默认 m_7856_/removed（()V）
 *   deathtrapmousefield=<候选名>   默认 f_91067_/mouseHandler
 *   deathtrapgrab=<候选方法>       默认 m_91536_/grabMouse（()V）
 *   deathtrapthread=<线程名>       默认 Render thread
 *   deathtrapstatus=<路径>         默认 config/star_sword/.deathtrap-native
 *
 * 安全/边界：
 *  - 读不到血量（NaN/字段缺失）⇒ fail-open，不关屏；
 *  - 任何 JNI/JVMTI 失败只记日志、fail-open，绝不 crash JVM；
 *  - 只写 `Minecraft.screen` 字段，不调用 setScreen；日志区分 path=native。
 */
#ifndef SS_DEATHTRAP_H
#define SS_DEATHTRAP_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* 注册 MethodEntry 回调（在 SetEventCallbacks 之前调用）。 */
void ss_deathtrap_install_callback(jvmtiEventCallbacks *callbacks);

/* post-init 调用：解析配置；需要时起 agent 线程等待目标类/线程，然后开启
 * METHOD_ENTRY（只对配置的线程）并写状态文件。 */
int ss_deathtrap_start(jvmtiEnv *jvmti_env);

/* VMDeath/卸载汇总。 */
void ss_deathtrap_done(void);

/* 1 = native 守卫已武装（MethodEntry 已开启）。 */
int ss_deathtrap_armed(void);

long long ss_deathtrap_closes(void);

#ifdef __cplusplus
}
#endif

#endif /* SS_DEATHTRAP_H */
