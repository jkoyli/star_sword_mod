/*
 * ss_invariant.h — M-E-b/M-E-c：结构/事件不变量周期检测 + drift 自动恢复（数据文件驱动）
 *
 * 目的：把"运行期结构身份 / 事件注册状态 / 计数"变成**运行者声明的数据文件**，由 native
 * agent 周期核对；M-E-c 再按文件里的 restore 列自动恢复（写动作也由运行者声明，代码零目标名）。
 * 与 M-E-a（类字节基线）互补：M-E-a 看类字节指纹，本模块看"对象/字段/方法返回值"层面的结构不变量。
 *
 * 契约（详见 PROTOCOL.md §4.9）：
 *   options：invariants=<文件>（空 = 关）、invariantms=<毫秒>（0 = 关；默认 2000，范围 500..3600000）、
 *            invariantrestore=0|1（默认 1，有 restore 列即自动恢复）、
 *            invariantrestoremax=<n>（每行最多恢复次数，默认 3，0..1000；0 = 该行只报告不恢复）
 *   文件：UTF-8 TSV，无表头；`#` 整行注释 / 空行忽略；每行 4~6 列：
 *     name <TAB> probe <TAB> matcher <TAB> expected [<TAB> flags] [<TAB> restore]
 *   probe：`<op> key=value ...`，op/值编码复用 PROTOCOL §4.6 的 jniops 约定
 *          （getstaticfield / getinstancefield / callstatic / callinstance；只读，set* 视为 badProbe）；
 *          `save=<别名>` 把本行对象结果命名，后续行 `name=ref:<别名>` / 参数 `ref:<别名>` 引用；
 *   restore：与 probe 同语法的**写动作**（setstaticfield/setinstancefield 为主，也允许
 *          callstatic/callinstance）；`value=baseline`（或 call 参数的 `aN=baseline`）表示
 *          "本行首次成功探测捕获的基线值"；可 `;` 分隔多个动作（最多 4 个）；第 5 列若直接是
 *          op 名则兼容旧写法当作 restore；
 *   matcher：equals | notEquals | contains | notContains | present | absent | regex
 *   expected：期望字符串（present/absent 可空；与 actual 共用 §4.6 值编码，equals 允许省略类型前缀）
 *
 * 线程：RunAgentThread 常驻线程，每 invariantms 毫秒一轮；与 verify/watchdog/jniops 线程互不阻塞；
 * 单行失败只记 `invariant.error` 并继续；恢复动作有次数上限与连续失败保护，异常一律 ExceptionClear，
 * 绝不崩 JVM；VM 退出时静默停止。
 */
#ifndef SS_INVARIANT_H
#define SS_INVARIANT_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/*
 * 加载并解析 invariants 文件（agent 初始化期，纯文件 IO）。
 * 返回 0 = 处理完成（即使个别行被跳过）；<0 = 文件不可读/无有效行（已记 `invariant.disabled`）。
 * file 为空时记 DEBUG `invariant.disabled reason=noFile` 并返回 0。
 */
int ss_invariant_init(const char *file);

/*
 * post-init 阶段启动周期检测线程（RunAgentThread）。
 * 返回 0 = 已启动/未启用，<0 = 启动失败（不致命）。
 * 未配置文件 / 无有效条目 / invariantms=0 时记 `invariant.disabled` 并直接返回。
 */
int ss_invariant_start(jvmtiEnv *jvmti_env);

/*
 * 汇总日志（Agent_OnUnload 调用；线程未启动则什么都不做）。记 `invariant.done`。
 * 幂等；VMDeath 后日志可能已关闭（调用仍安全）。
 */
void ss_invariant_done(void);

/*
 * 释放基线对象全局引用（Agent_OnUnload 调用；拿不到 JNIEnv 时直接返回，交给进程退出回收）。
 * 幂等。
 */
void ss_invariant_free(void);

#ifdef __cplusplus
}
#endif

#endif /* SS_INVARIANT_H */
