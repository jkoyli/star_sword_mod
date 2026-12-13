/*
 * ss_seatguard.h — I1：Java 席位恢复的 native 兜底触发
 *
 * 设计边界：
 *  - native 只负责“每 5000ms 调一次 Java SeatGuardRuntime.tick()V”，
 *    不自己判断 ModLauncher 席位、不碰 Java Map；
 *  - Java 类尚未加载 / FindClass 失败时只跳过本 tick，绝不让 JVM 崩溃；
 *  - 线程用 RunAgentThread 创建，和 ss_watchdog.c / ss_nativecmd.c 同一模型；
 *  - `ss_seatguard_describe` 只读，供 nativecmd 的 seatguard.status / readd 写 stat 行。
 */
#ifndef SS_SEATGUARD_H
#define SS_SEATGUARD_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/*
 * post-init 后调用：启动 5000ms 周期的 RunAgentThread。
 * 返回 0 = 已启动；非 0 = 未启动（无 JNIEnv / RunAgentThread 失败）。
 * 重复调用幂等。
 */
int ss_seatguard_start(jvmtiEnv *jvmti);

/* VMDeath / OnUnload 汇总；幂等。不 free DLL、不碰 Java 对象。 */
void ss_seatguard_done(void);

/* 1 = 线程已成功启动。 */
int ss_seatguard_started(void);

/*
 * 写一行状态到 out：
 *   seat=<ok|missing|unknown> readd=<n|unknown> contested=<n|unknown>
 * Java 类/方法不可用时对应字段为 unknown；返回 snprintf 长度（>= 0）。
 */
int ss_seatguard_describe(char *out, size_t out_size);

/*
 * 供 nativecmd 的 `seatguard.readd` 使用：立即调 Java readdNowV()V。
 * 返回 1 = Java 侧报告恢复成功；0 = 尝试过但失败；-1 = Java 类/方法不可用（no-java）。
 */
int ss_seatguard_readd_now(void);

#ifdef __cplusplus
}
#endif

#endif /* SS_SEATGUARD_H */
