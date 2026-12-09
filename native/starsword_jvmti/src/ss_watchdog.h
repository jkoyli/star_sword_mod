/*
 * ss_watchdog.h — M5：常驻 hook 防覆盖（watchdog）
 *
 * 目标：对手若在补丁生效后再做 redefine/retransform 把方法改回去，我们能把补丁重新压回去。
 * 两层保护：
 *   1) hook 层：ss_hook.c 对"曾成功应用过补丁"的条目在 retransform 回调里直接回放缓存补丁字节
 *      （记 `patch.reapply`），这是第一道防线；
 *   2) watchdog 层：本模块用 RunAgentThread 起常驻 agent 线程，每 watchdog=<ms> 对 patchdir 里
 *      已成功应用的类做一次 RetransformClasses，强制"当前定义字节"再经过一次 hook，从而触发第 1 层。
 *
 * 默认 watchdog=0：不创建线程、不改变任何旧行为（M2 回归必须保持一致）。
 * 失败/异常只 WARN，绝不循环崩溃；VM 退出（shutting_down）时线程静默退出。
 */
#ifndef SS_WATCHDOG_H
#define SS_WATCHDOG_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/*
 * post-init 阶段启动 watchdog 线程；返回 0 = 已启动/未启用，<0 = 启动失败。
 * watchdog=0 时记 DEBUG `watchdog.disabled reason=notConfigured` 并立即返回。
 */
int ss_watchdog_start(jvmtiEnv *jvmti_env);

#ifdef __cplusplus
}
#endif

#endif /* SS_WATCHDOG_H */
