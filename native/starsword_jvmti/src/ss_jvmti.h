/*
 * ss_jvmti.h — JVMTI 函数表私有快照 / 只读完整性观测 / 取证开关
 *
 * 目的（只解决一件事）：对手可能在运行期把全局 `jvmtiInterface_1_` 的槽位换成
 * proxy（锁表 / 假成功 / 转发后清能力）。本模块在**拿到 env 之后、注册任何回调之前**
 * 把整张表 `memcpy` 成一份私有副本；之后"写类 / 查类 / 注册回调"这几类调用优先走副本。
 * 副本只读：**绝不写 env->functions 指向的表**（唯一例外是下面的 snapshottest 取证开关，
 * 默认关闭、且同一个函数内完整还原）。
 *
 * 明确边界（与 echoes_of_legend 的黑名单对齐）：
 *  - 不做 proxy：不判断调用者、不返回假的 JVMTI_ERROR_NONE、不清能力、不剔栈帧；
 *  - 不锁表、不换槽：除 `snapshottest` 的一次性自测外，不修改全局表；
 *  - 对表变化只上报（`jvmti.table.changed` / `jvmti.table.restored`），不"修复"表；
 *  - 快照只对"锁表发生在我方取快照之后"有效；若对手先锁表，快照里拿到的已经是被换过的指针
 *    （这正是本模块必须与启动期 `-agentpath` / 先手 attach 配套的原因，见 docs/jvmti-native.md）。
 *
 * 永远不能走快照的函数（不缓存、不包装）：
 *  - `DisposeEnvironment`：它销毁的正是这个 env，缓存副本没有意义，且必须走原 env；
 *  - `RawMonitor*`（Enter/Exit/Wait/Notify/NotifyAll/Create/Destroy）：锁身份与 JVM 内部
 *    状态绑定，跨 env/跨表副本调用会破坏互斥语义，必须永远走原 env；
 *  - 带 out 参数的函数如果被"拒绝且不转发"会造成堆损坏；本方案不拦截任何调用，
 *    所以天然满足"out 参数正常转发"（见 ss_jvmti.c 里每个包装函数的注释）。
 *
 * 已走快照的调用点（全部在 ss_agent.c；本轮只改 6 个目标函数里的 5 个实际调用点）：
 *   1. RetransformClasses       -> ss_jv_retransform        （M1 retransform / 写类）
 *   2. RedefineClasses          -> ss_jv_redefine           （包装已就绪；当前无调用点，
 *                                                            因为本 agent 尚未使用 redefine）
 *   3. GetBytecodes             -> ss_jv_get_bytecodes      （M1/check 回读）
 *   4. GetLoadedClasses         -> ss_jv_get_loaded_classes （类枚举）
 *   5. SetEventCallbacks        -> ss_jv_set_event_callbacks（注册回调）
 *   6. GetVersionNumber         -> ss_jv_get_version        （启动自检/取证）
 *
 * 尚未走快照的调用点（保持原 env，后续可增量迁移）：
 *   - ss_check.c / ss_verify.c 的 GetBytecodes（延迟回读与完整性检测线程）；
 *   - ss_check.c / ss_fieldwatch.c / ss_invariant.c / ss_jniops.c（两处）/
 *     ss_ticktrigger.c / ss_watchdog.c / ss_verify.c 的 GetLoadedClasses；
 *   - ss_watchdog.c / ss_verify.c 的 RetransformClasses（watchdog/restore 线程）；
 *   - 其余普通 JVMTI 调用（GetClassSignature/GetClassMethods/GetMethodName/
 *     Deallocate/Allocate/GetPhase/GetPotentialCapabilities/AddCapabilities 等）本轮不动。
 *   这些调用点全部继续使用 `(*jvmti)->X(...)`，行为与本轮之前一致。
 */
#ifndef SS_JVMTI_H
#define SS_JVMTI_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/*
 * 取快照。enabled=0（snapshot=off）时不做任何事、不写任何 snapshot 日志（fail-open）。
 * 成功：s_active=1，日志 `jvmti.snapshot taken=1 size=<bytes> funcs=6`。
 * 失败：s_active=0，日志 WARN `jvmti.snapshot taken=0 reason=...`，后续包装自动走原 env。
 * 返回 0 = 快照可用；非 0 = 未取到（调用方不需要回滚任何东西）。
 */
int ss_jvmti_snapshot_take(jvmtiEnv *env, int enabled);

/* 1 = 快照已取到且通过 6 个关键槽校验；0 = 不可用（所有包装自动走原 env）。 */
int ss_jvmti_snapshot_active(void);

/* 当前 jvmtiInterface_1_ 的指针槽数量（只读；用于 tablewatch 日志）。 */
int ss_jvmti_slot_count(void);

/* ---- 走快照的 6 个包装；无快照时等价于直接调用原 env ---------------------- */
jvmtiError ss_jv_retransform(jvmtiEnv *env, jint class_count, const jclass *classes);
jvmtiError ss_jv_redefine(jvmtiEnv *env, jint class_count,
                          const jvmtiClassDefinition *definitions);
jvmtiError ss_jv_get_bytecodes(jvmtiEnv *env, jmethodID method,
                               jint *bytecode_count_ptr, unsigned char **bytecodes_ptr);
jvmtiError ss_jv_get_loaded_classes(jvmtiEnv *env, jint *class_count_ptr, jclass **classes_ptr);
jvmtiError ss_jv_set_event_callbacks(jvmtiEnv *env, const jvmtiEventCallbacks *callbacks,
                                     jint size_of_callbacks);
jvmtiError ss_jv_get_version(jvmtiEnv *env, jint *version_ptr);

/*
 * 只读取证：比对"当前表"与"快照"，逐槽统计变化；只在变化集合发生变化时记一次
 * `jvmti.table.changed changed=<n> slots=<...>`，恢复一致时记 `jvmti.table.restored`。
 * 绝不写表、绝不改指针、绝不自动重建快照（持续篡改必须保持可见）。
 */
void ss_jvmti_tablewatch_check(jvmtiEnv *env);

/*
 * 刷新私有快照（只用于我方主动安装/还原 F1 47 槽锁之后，避免 tablewatch 把我方
 * 自己的合法 hook 误报成外来篡改）。不改变只读观测语义；失败/无快照时什么都不做。
 */
void ss_jvmti_snapshot_refresh(jvmtiEnv *env);

/*
 * 取证开关（snapshottest=getversion，默认 none）：同一函数内
 * VirtualProtect(RW) -> 保存原指针 -> 把 GetVersionNumber 槽换成返回
 * JVMTI_ERROR_NOT_AVAILABLE 的桩 -> 原 env 调用（期望错误）-> 快照调用（期望成功）
 * -> 还原指针 -> 恢复原保护。全程 SEH；任何一步失败先还原再记 WARN。
 * 只在 Windows 上实现；非 Windows 记一条 `jvmti.shield TEST ... reason=notWindows`。
 * 发布形态不得开启。
 */
void ss_jvmti_shield_test(jvmtiEnv *env);

#ifdef __cplusplus
}
#endif

#endif /* SS_JVMTI_H */
