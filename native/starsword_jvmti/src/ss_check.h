/*
 * ss_check.h — 运行期"已加载类字节回读"（延迟 agent 线程）
 *
 * 背景：`retransform=` 只在 attach/VMInit 那一刻对**当时已加载**的类做一次
 * RetransformClasses + GetBytecodes；目标类如果是在 attach 之后才被加载的，
 * 那一刻还不存在，无法回读"加载后的方法体"。
 *
 * 本模块提供一条延迟通道：
 *   1) 解析 `checkClasses=<点号类名,...>`（默认空 = 关闭）；
 *   2) attach 完成后用 JVMTI `RunAgentThread` 起一个 agent 线程（不阻塞 Attach
 *      Listener / Server 线程；按规范需先用 JNI 新建一个 java.lang.Thread 实例
 *      作为 RunAgentThread 的 thread 参数）；
 *   3) 线程先睡 `checkDelay=` 秒（默认 30，0..3600），再用 `GetLoadedClasses`
 *      + `GetClassSignature` 找类，对命中类的每个方法 `GetBytecodes` 回读，
 *      写 `check.bytecodes ... len= sha12= body=` 日志；
 *   4) 最后写 `check.done` 汇总。
 *
 * 用途：证明"运行期补丁真的被 JVM 接受了"——加载后的方法体常量/字节码指纹与
 * 补丁后的类文件一致。agent 不内置任何目标类名，目标完全由运行者声明。
 */
#ifndef SS_CHECK_H
#define SS_CHECK_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/*
 * 启动延迟回读线程。`checkClasses` 为空时不启动（记一条 DEBUG `check.disabled`），
 * 行为与未引入本功能时完全一致。
 *
 * 返回 0 = 已启动 / 未配置（非错误）；负数 = 启动失败（已写 WARN 日志，不致命）。
 * 必须在 live phase（attach 后 / VMInit 后）调用。
 */
int ss_check_start(jvmtiEnv *jvmti_env);

#ifdef __cplusplus
}
#endif

#endif /* SS_CHECK_H */
