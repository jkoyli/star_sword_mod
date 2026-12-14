/*
 * ss_guardhooks.h — P4 Native Hook v1：F1 JVMTI 47 槽锁 / F5 注入 API 守卫（native）
 *
 * 设计边界（与 docs/echoes-adopted.md、docs/policy.md 对齐）：
 *  - 决策只认 E1–E7（本模组/agent/DLL/线程/平台/out-of-scope）、当前 jvmtilock.mode /
 *    injectguard 档位与平台/未知 fail-open；
 *  - 不读取 AdmissionWhitelist / pluginguard.tier / W1–W3 / P3 扫描结果；
 *  - 默认档位不变：jvmtilock.mode=report、injectguard=report；
 *  - hook 失败一律 fail-open + 记录；不调用会暂停全进程线程的 MinHook API。
 */
#ifndef SS_GUARDHOOKS_H
#define SS_GUARDHOOKS_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* 安装 F1/F5 native hook（可重复调用；失败只记录，不中断 agent）。返回 1=至少 F5 钩子已装。 */
int ss_guardhooks_arm(void);

/* 卸载还原（不释放 trampoline；in-flight 调用安全）。 */
void ss_guardhooks_disarm(const char *reason);

/* 写 native 守卫状态文件（<logdir>/guards-native.status），供 Java status 读取。 */
void ss_guardhooks_write_status(void);

/*
 * 供 attachguard 的 Agent_OnAttach 钩子调用：按 F5 语义评估本次 Java agent 附加。
 * options 形态为 "<agent jar>=<options>" 或裸 options。
 * 返回 1 = injectguard=deny 且已识别外来调用方（调用方应拒绝）；0 = 放行。
 * verdict 输出短词（self/platform/unknown/outofscope/report/deny/off），可为 NULL。
 */
int ss_guardhooks_on_agent_attach(const char *options, const char **verdict);

/* ---- 导出给离线自检夹具的纯判定/诊断函数（不改变 hook 状态） ---------------- */
int ss_guard_selftest_inject_verdict(const char *point_id, const char *caller_name,
                                     const char *caller_path, const char *mode);
int ss_guard_selftest_jvmtilock_verdict(const char *slot, const char *caller_name,
                                        const char *caller_path, const char *mode);
int ss_guard_selftest_jvmtilock_selfcall(void);
int ss_guard_selftest_hookfail(void);
void ss_guard_selftest_mark_self_thread(int on);

#ifdef __cplusplus
}
#endif

#endif /* SS_GUARDHOOKS_H */
