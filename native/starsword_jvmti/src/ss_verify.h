/*
 * ss_verify.h — M-E：周期完整性检测 + 自动恢复（verify 线程）
 *
 * 机制（全部由运行者 options 声明，agent 不内置任何目标类）：
 *   1) 基线加载见 ss_baseline.c（baselineDir=）；
 *   2) 本模块用 JVMTI `RunAgentThread` 起常驻 agent 线程，每 `verify=<ms>` 周期：
 *        GetLoadedClasses + GetClassSignature 定位基线条目对应的已加载类，
 *        对该类**每个方法** `GetBytecodes` 回读，计算"方法字节码多重集 SHA-256"
 *        （每个方法 = SHA-256(name + ':' + desc + ':' + SHA-256(bytecodes))，
 *         结果排序后再整体 SHA-256 ⇒ 与 GetClassMethods 的返回顺序无关）；
 *   3) **运行期基线**：每个类第一次探测时把该指纹记为 `capture_sha`（记 `verify.capture`），
 *      之后周期比对。选择"运行期捕获"而不是直接比整类字节 SHA，是因为 HotSpot 的
 *      retransform 回读字节受常量池重构影响（与仓库 M2 结论一致），而 GetBytecodes
 *      在同一进程内稳定；跨进程/重启后语义见 PROTOCOL §4.8。
 *   4) 指纹不一致 ⇒ `verify.drift`；`restore=1`（默认）时对该类调用
 *      `RetransformClasses`，并置 `restore_pending`；ClassFileLoadHook 命中该标记时
 *      用基线整类字节替换（`restore.apply`），本线程随后记 `restore.done`/`restore.fail`。
 *
 * 安全约定：
 *  - 重活（枚举类、GetBytecodes、RetransformClasses）只在 agent 线程做，hook 只做替换；
 *  - 单类失败只记 WARN/DEBUG 并继续下一个；任何异常都不崩 JVM；
 *  - verify=0（默认）不创建线程、不改变旧行为；VM 退出（shutting_down）时静默退出；
 *  - verify 线程不修改任何类除非 restore=1 且检测到 drift。
 */
#ifndef SS_VERIFY_H
#define SS_VERIFY_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/*
 * post-init 阶段启动 verify 线程；返回 0 = 已启动/未启用，<0 = 启动失败（不致命）。
 * 以下情况记 `verify.disabled` 并直接返回：
 *   verify=0（默认）、baselineDir 未加载出任何条目、缺 can_get_bytecodes 能力、
 *   RunAgentThread 失败。
 */
int ss_verify_start(jvmtiEnv *jvmti_env);

#ifdef __cplusplus
}
#endif

#endif /* SS_VERIFY_H */
