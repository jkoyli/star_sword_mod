/*
 * ss_ticktrigger.h — E6：冗余触发（MethodEntry -> JNI 调 Java patrol）
 *
 * 背景（防御设计稿 §5.4）：对手能反射清空 Forge `EVENT_BUS` 里我们模组的监听，
 * 于是"防移除巡检"的触发不能只挂 Forge tick。native 侧用 JVMTI `MethodEntry` 挂在
 * `ServerLevel.tick`（运行者声明类/方法）上，**只对服务端线程开启**，命中时直接 JNI 调
 * Java 静态方法 `gameTick()` → 由 Java 去跑 patrol（游戏线程上下文，世界状态安全）。
 *
 * 设计：
 *  - target/bridge/线程名全部由运行者 options 声明，agent 不内置 MC 名字：
 *    `tickmethod=<点号类>:<方法>`（`()V`）、`tickthread=<线程名>`、`tickbridge=<点号类>:<静态方法>`（`()V`）、
 *    `tickms=<毫秒>`（两次回调最小间隔，0 = 每个事件都调）；
 *  - 类/方法可能晚于 attach 加载：agent 线程周期重试解析；线程名也可能晚出现；
 *  - 拿到线程后用 `SetEventNotificationMode(ENABLE, METHOD_ENTRY, thread)` 只对该线程开启，
 *    避免全 JVM 的 MethodEntry 开销；
 *  - 回调里只做 ID 比较 + 一次受限的 Java 静态调用；异常一律 ExceptionClear；
 *  - 默认关闭：`tickmethod=` 为空 = 不申请事件、不起线程，旧行为完全不变。
 *
 * 已知边界：在 MethodEntry 回调里跑 Java 业务代码属于"重活"（设计稿认可、但需要真机验证）；
 * 默认关闭，只在确认 Forge 事件被摘时开启。
 */
#ifndef SS_TICKTRIGGER_H
#define SS_TICKTRIGGER_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* 注册 MethodEntry 回调（由 ss_agent.c 的 SetEventCallbacks 调用一次）。 */
void ss_ticktrigger_install_callback(jvmtiEventCallbacks *callbacks);

/* post-init 阶段启动（tickmethod= 为空则记 DEBUG 并返回 0）。 */
int ss_ticktrigger_start(jvmtiEnv *jvmti_env);

/* 卸载/VMDeath 汇总（幂等）。 */
void ss_ticktrigger_done(void);

#ifdef __cplusplus
}
#endif

#endif /* SS_TICKTRIGGER_H */
