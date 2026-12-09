/*
 * ss_jniops.h — M4：JNI 现场读写执行器（运行者声明驱动的通用工具）
 *
 * 目标：用 JNI 直接读写字段 / 调方法（绕过 Java 反射/VarHandle/Unsafe 的 caller 判据），
 * 作为攻击侧 L8 与观测层。与 patchDir 一样，**目标完全由运行者外部声明**：
 * `jniops=<TSV 文件>` 里每行一个操作，agent 不内置任何类名/方法名/指纹。
 *
 * 契约见 PROTOCOL.md §4.6；线程模型与 ss_check 一致（延迟后 RunAgentThread，
 * 不在 Agent_OnAttach 里同步执行，不阻塞 Attach Listener）：
 *   - 延迟之后、执行操作之前可按 jniopswaitclass 轮询等待目标类全部加载
 *     （jniopstries/jniopsinterval 控制次数/间隔；超时记 jniops.wait.timeout 后继续执行）；
 *   - 多时刻快照：jniopsrepeat>0 时同一 attach 内先执行第 0 轮，之后每 jniopsrepeat
 *     毫秒执行一轮，共 jniopsrepeatcount 轮；每轮执行前记 jniops.run（index/atMs），
 *     每轮结束释放全局引用并记 jniops.done（run=<0基>）；repeat=0（默认）时只执行一轮；
 *   - 类查找用 GetLoadedClasses + GetClassSignature（不用 FindClass：ModLauncher 层找不到）；
 *   - 对象结果用 JNI 全局引用表保存（按 op 序号索引），执行结束统一 DeleteGlobalRef；
 *   - 每个操作独立 try/catch：异常一律 ExceptionClear + `jniops.op.fail`，绝不崩 JVM。
 */
#ifndef SS_JNIOPS_H
#define SS_JNIOPS_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/*
 * 解析 jniops=<file> 声明文件并登记操作表（在 agent 初始化期调用，只需普通文件 IO）。
 * 返回 0 = 解析完成（不代表有可用操作）；非 0 = 参数错误。
 * 未配置（file 为空/未给）时记 `jniops.disabled reason=noJniOpsFile`。
 */
int ss_jniops_init(const char *file);

/*
 * post-init 阶段启动延迟执行线程（RunAgentThread）；返回 0 = 已启动或已执行，<0 = 失败。
 * 未登记任何操作时记 `jniops.disabled reason=noOps` 并直接返回。
 */
int ss_jniops_start(jvmtiEnv *jvmti_env);

#ifdef __cplusplus
}
#endif

#endif /* SS_JNIOPS_H */
