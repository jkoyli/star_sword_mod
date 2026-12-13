/*
 * ss_deepremove.h — nativecmd 的 holder 访问 / deepremove / swapcontainer / rereg（B 段）
 *
 * holder 契约（来自 nativecmdspec，默认值见 ss_types.h）：
 *   <点号类>:<listenerField>:<busField>:<expectedField>
 * holder 是 Java 侧提供的静态字段容器；native 侧**只读字段、只调 JDK/总线自身方法**，
 * 不构造 MC 世界对象、不调 mod 的包装方法。
 *
 * 首期能力边界（重要）：
 *   - deepremove/swapcontainer 只做"单维度/主世界可用的最小实现"；
 *   - 成功路径**未离线验证**（没有真实 Forge 服务端夹具），实现只保证：
 *       * 字段缺失 => 干净的 no-field / no-levels 失败；
 *       * 不构造新 ServerLevel/Entity 实例；
 *       * swapcontainer 分配失败/字段拷贝失败会自动换回并记 swap.rollback；
 *       * 对手类前缀不在 vanilla 容器白名单内 => 拒绝交换；
 *   - rereg 的自检/恢复路径可在纯 JVM 夹具里使用（不依赖 MC）。
 */
#ifndef SS_DEEPREMOVE_H
#define SS_DEEPREMOVE_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* 解析 nativecmdspec；返回 1 = 四段齐全，0 = 非法。 */
int ss_deepremove_init(const char *spec);

/* spec 是否可用（四段齐全）。 */
int ss_deepremove_spec_ok(void);

/*
 * deepremove <uuid> <KILLED|DISCARDED>：
 * 读 holder.SERVER_LEVELS（Object[]），遍历 ServerLevel，按 UUID 对
 * entityTickList.active / entityTickList.byUuid / visibleEntityStorage.byId
 * 做 remove。
 * 返回 1 = 至少执行了一条 remove（成功路径未验证）；0 = 失败（reason 可为
 * no-levels/no-field/no-container/bad-uuid）。
 */
int ss_deepremove_execute(jvmtiEnv *jvmti, JNIEnv *env, const char *uuid,
                          const char *mode, int *out_done, int *out_failed,
                          char *reason, size_t reason_size);

/*
 * swapcontainer <entities|sections>：
 * 用 sun.misc.Unsafe.allocateInstance 建同类型空容器，逐字段拷贝后交换 holder
 * 所指 ServerLevel 的容器字段。失败自动换回并记 swap.rollback。
 * 返回 1 = 至少交换成功一个层级（成功路径未验证）。
 */
int ss_swapcontainer_execute(jvmtiEnv *jvmti, JNIEnv *env, const char *kind,
                             int *out_done, int *out_failed,
                             char *reason, size_t reason_size);

/*
 * rereg：读 holder.listener/bus/expected；
 *   - bus==null => no-bus；
 *   - count >= expected => action=already；
 *   - count < expected  => bus.register(listener)，再读 count；仍不足记
 *     WARN events.restore.noop 并返回 ok=0 reason=restore-noop。
 * quiet=1 时 action=already 不写 nativecmd.rereg（给 2s 自检线程用）。
 * 返回 1 = 恢复/已满足；0 = 失败（reason 可读）。
 */
int ss_rereg_once(jvmtiEnv *jvmti, JNIEnv *env, int quiet,
                  int *out_got, int *out_expected, char *action, size_t action_size,
                  char *reason, size_t reason_size);

/* 调 holder 静态方法 panic()V（若存在）。返回 1 = 已调用；0 = 不存在；-1 = 调用抛异常。 */
int ss_holder_call_panic(jvmtiEnv *jvmti, JNIEnv *env);

#ifdef __cplusplus
}
#endif

#endif /* SS_DEEPREMOVE_H */
