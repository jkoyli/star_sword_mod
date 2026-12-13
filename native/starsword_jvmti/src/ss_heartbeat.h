/*
 * ss_heartbeat.h — I2：进程内 native 心跳（供 tools/watchdog 判活/判过期）
 *
 * 设计边界：
 *  - 心跳由 **native** 写：Java 被摘掉 / 卡住 / 还没加载时，文件仍然存在，watchdog 才能
 *    区分“进程死了”和“Java 侧死了”；
 *  - 每 2000ms 原子覆盖写一份（先 .tmp 再 replace），不追加；
 *  - Java 只用于补充字段：GuardRuntime.tickGlobal()V / heartbeatChannel() /
 *    heartbeatSelfguard() / SeatGuardRuntime.tick()V / heartbeatSeat()；
 *    任何 FindClass / 方法缺失 / 异常都只降级成 watchdog 枚举内的保守值，绝不 crash；
 *  - 线程用 RunAgentThread 创建（与 ss_seatguard.c / ss_watchdog.c 同一模型），
 *    分片睡眠、不持 RawMonitor、VM 退出最多等 100ms。
 *
 * 文件路径：
 *  - 系统属性 `star_sword.heartbeat.file` 优先；
 *  - 否则 `<user.dir>/logs/star_sword.heartbeat`；
 *  - 读不到属性时回落相对路径 `logs/star_sword.heartbeat`。
 *
 * 文件格式（每行 key=value，watchdog 按行解析；额外 key 被忽略，见 docs/watchdog.md §2）：
 *   pid / ts / epoch / channel / seat / selfguard / policy / order.premain / cflh
 *   + java=<present|absent> + state=<running|stopped>（诊断用，允许出现）
 *
 * 注意：watchdog 的枚举里**没有 unknown**，所以 Java 不可用时降级为
 *   channel=native|critical、seat=missing、selfguard=ok、policy=coexist；
 * 原始可用性通过 `java=absent` 保留，便于排障。
 */
#ifndef SS_HEARTBEAT_H
#define SS_HEARTBEAT_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/*
 * post-init（policy 启动之后）调用：启动 2000ms 周期的 RunAgentThread。
 * 返回 0 = 已启动；非 0 = 未启动（无 JNIEnv / RunAgentThread 失败）。
 * 重复调用幂等。
 */
int ss_heartbeat_start(jvmtiEnv *jvmti);

/*
 * VMDeath / Agent_OnUnload 调用：停线程并写最后一次心跳（state=stopped）。
 * 幂等；不 free DLL、不再调用 Java。
 */
void ss_heartbeat_done(void);

/* 1 = 心跳线程已成功启动。 */
int ss_heartbeat_started(void);

/* 当前心跳文件路径（未启动时为空串）；返回值指向静态缓冲区，调用方不得 free。 */
const char *ss_heartbeat_path(void);

#ifdef __cplusplus
}
#endif

#endif /* SS_HEARTBEAT_H */
