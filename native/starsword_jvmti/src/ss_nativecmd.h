/*
 * ss_nativecmd.h — nativecmd 文件式命令协议（B 段）
 *
 * 目录形态（默认 config/star_sword/nativecmd）：
 *   <seq>.cmd.tsv    Java 写入的命令（第一行 pid=<当前进程 pid>）
 *   <seq>.res.tsv    native 原子写回的结果（先 .tmp 再 replace）
 *
 * 只有启动时记录的"最大 seq 基线"之后的新序号才会被处理；历史文件不重放。
 * 轮询/命令执行全部在 RunAgentThread 的后台线程上，不阻塞 JVM 热路径。
 *
 * 线程：
 *   - 一条轮询线程按 nativecmdms 扫描目录并串行执行命令；
 *   - 一条 rereg 自检线程每 2000ms 读 bus listener 计数，掉到 expected 以下时
 *     自动 register 并记 events.restored；仍不足记 WARN events.restore.noop。
 *
 * 关闭条件：
 *   - nativecmd= 空串，或目录不存在：只记一条 nativecmd.disabled（INFO），不建线程。
 */
#ifndef SS_NATIVECMD_H
#define SS_NATIVECMD_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* 协议是否已启用（目录非空且启动成功；用于测试/汇总，不改变线程行为）。 */
int ss_nativecmd_enabled(void);

/*
 * post-init 后调用：目录不存在则只记 disabled；否则记录现有最大 seq 为基线，
 * 起轮询线程 + rereg 自检线程。返回 0 = 已启动；非 0 = 未启用/启动失败。
 */
int ss_nativecmd_start(jvmtiEnv *jvmti);

/* VMDeath / OnUnload 汇总（幂等；不释放轮询线程，靠 g_ss.shutting_down 退出）。 */
void ss_nativecmd_done(void);

#ifdef __cplusplus
}
#endif

#endif /* SS_NATIVECMD_H */
