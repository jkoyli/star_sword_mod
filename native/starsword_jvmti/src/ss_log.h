/*
 * ss_log.h — 独立日志文件（带时间戳 / 线程 / 级别 + RawMonitor 串行化）
 *
 * 设计：
 *  - 日志写独立文件（不写游戏/服务端日志），路径由 options log= 指定；
 *  - 每行写完立即 fflush，保证 native agent 崩溃时最后几行还在盘上；
 *  - 多线程（ClassFileLoadHook 并发）通过 JVMTI RawMonitor 串行化；
 *  - 行格式是机器可解析的，契约见 PROTOCOL.md §3。
 */
#ifndef SS_LOG_H
#define SS_LOG_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* 打开日志文件（path 为空则用 "starsword_jvmti.log"）。返回 0 成功；非 0 失败（会退回 stderr）。 */
int ss_log_open(const char *path);

/* 关闭日志文件（幂等；VMDeath / Agent_OnUnload 调用）。 */
void ss_log_close(void);

/* 绑定 JVMTI 环境与串行化用的 RawMonitor（在 CreateRawMonitor 成功后调用）。 */
void ss_log_bind(jvmtiEnv *jvmti, jrawMonitorID lock);

/* 标记是否已进入 live phase（决定日志里能否安全取 Java 线程名）。 */
void ss_log_set_live(int live);

/* 当前实际使用的日志级别（来自 options）。 */
int ss_log_level_enabled(int level);

/*
 * 写一行日志：
 *   ss_log(SS_LEVEL_INFO, "hook.callback", "seq=%lld mode=%s name=%s", seq, mode, name);
 * 内部会做级别过滤；任何失败（未打开/写失败）都静默降级，不 crash。
 */
void ss_log(int level, const char *event, const char *fmt, ...);

#ifdef __cplusplus
}
#endif

#endif /* SS_LOG_H */
