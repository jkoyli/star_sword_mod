/*
 * ss_fieldwatch.h — E6：字段写闸门（JVMTI FieldModification watch + 即时回写）
 *
 * 目标（防御设计稿 §5.3）：`removalReason` / `levelCallback` 这类 private 字段**没有方法边界**，
 * Mixin / java agent 都拦不住外部实现的 `Field.set` / `Unsafe` / `MethodHandle` 直写。
 * JVMTI 的 `FieldModification` 事件是唯一能在"写发生的那一刻"拿到通知、并当场把值写回去的通道。
 *
 * 设计：
 *  - target 由运行者声明（`fieldwatch=<点号类>:<字段>[:null|capture]`，字段描述符由 GetClassFields 运行期解析），agent 不内置任何类/字段；
 *  - 受保护对象集合由运行者声明的 Java 静态方法提供（`fieldguard=<点号类>:<静态方法>`，签名固定为 `()[Ljava/lang/Object;`，
 *    返回 Object 或 Object[]）；agent 线程周期（`fieldwatchms`）同步一次；
 *  - 命中 armed 对象的字段写 → 立即回写期望值（null 模式写 null；capture 模式写 arm 时快照的原值），
 *    并记 `fieldwatch.restore`；可选 `fieldreport=<点号类>:<静态方法>`（签名固定为 `(Ljava/lang/String;)V`）回调通知 Java 侧计数；
 *  - 安全：回调内只做 O(armed) 身份比较 + 一次字段写；异常一律 ExceptionClear；不抛回 VM；
 *  - 默认关闭：`fieldwatch=` 为空 = 不注册 watch、不起线程，旧行为不变（自测基线不受影响）。
 *
 * 注意：JNI 的 Set<T>Field 写不产生 FieldModification 事件，所以回调内回写不会自激；
 * 另外仍用线程局部标志防重入（保守做法）。
 */
#ifndef SS_FIELDWATCH_H
#define SS_FIELDWATCH_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* 注册 FieldModification 回调（由 ss_agent.c 的 SetEventCallbacks 调用一次）。 */
void ss_fieldwatch_install_callback(jvmtiEventCallbacks *callbacks);

/*
 * post-init 阶段启动字段写闸门；返回 0 = 已启动/未启用，<0 = 启动失败。
 * fieldwatch= 为空时记 DEBUG `fieldwatch.disabled reason=notConfigured` 并立即返回。
 */
int ss_fieldwatch_start(jvmtiEnv *jvmti_env);

/* 卸载/VMDeath 汇总（幂等）；尽量释放全局引用。 */
void ss_fieldwatch_done(void);

#ifdef __cplusplus
}
#endif

#endif /* SS_FIELDWATCH_H */
