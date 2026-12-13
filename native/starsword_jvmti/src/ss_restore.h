/*
 * ss_restore.h — nativecmd 的"原字节抓取 / 回写"缓存（B 段）
 *
 * 用途：hollow 命令在改类之前必须先把 **JVM 当前 applied 字节** 抓下来，作为
 * undo 材料；restore / panic 再用同一份字节通过 JVMTI RedefineClasses 回写。
 *
 * 抓取通道（唯一不引入新 JVMTI 能力的方式）：
 *   1) 命令线程对目标类调用 RetransformClasses；
 *   2) ClassFileLoadHook 回调里 class_being_redefined != NULL，本模块**只复制不改**；
 *   3) 返回后把复制的字节放进进程内缓存（键 = 斜杠内部名，上限 64 类）。
 *
 * 线程模型：
 *   - 抓取请求是单写者（nativecmd 轮询线程串行执行命令），CFLH 回调与
 *     RetransformClasses 同线程；用 volatile 标志 + 一次性 global ref 匹配，
 *     不持任何 RawMonitor，避免"CFFH 里等锁"死锁；
 *   - 缓存只在命令线程里写入/读取；rereg 自检线程不访问本缓存；
 *   - 任何分配/回写失败都只记录并返回失败码，绝不抛到 JVM。
 *
 * 边界：
 *   - 缓存命中后不覆盖（重复 hollow 不会把 undo 材料换成已打空字节）；
 *   - 键是类名，同一类被不同 loader 加载的极端情况只保留第一份（首期约束）；
 *   - 回写使用 RedefineClasses（schema 不变，只换方法体），失败逐类隔离。
 */
#ifndef SS_RESTORE_H
#define SS_RESTORE_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* 清空缓存（初始化/测试用；正常流程只在 VM 退出时 free）。 */
void ss_restore_reset(void);

/* 当前缓存条目数。 */
int ss_restore_count(void);

/* 该类是否已有可回写的原字节缓存。 */
int ss_restore_has(const char *name_slash);

/*
 * 取缓存字节的只读指针（长度写到 *out_len）。没有缓存返回 NULL。
 * 指针在 ss_restore_free()/进程退出前有效；调用方不得 free。
 */
const unsigned char *ss_restore_bytes(const char *name_slash, size_t *out_len);

/*
 * 发起一次抓取：保存目标类（global ref）+ 类名，置 pending 标志。
 * 返回 1 = 已武装；0 = 参数非法/已有缓存/缓存已满/global ref 失败。
 * 调用方随后必须调用 RetransformClasses，再调用 ss_restore_end_capture()。
 */
int ss_restore_begin_capture(jvmtiEnv *jvmti, JNIEnv *env, jclass klass,
                             const char *name_slash);

/*
 * ClassFileLoadHook 内调用：若 pending 且类匹配，只 malloc+memcpy 原始字节。
 * 绝不修改 new_class_data（"只抓不改"）。可安全地对每次回调调用（未 pending 即返回）。
 */
void ss_restore_capture_hook(jvmtiEnv *jvmti, JNIEnv *env,
                             jclass class_being_redefined, const char *name,
                             const unsigned char *class_data, size_t class_data_len);

/* 本次抓取是否真的拿到字节（在 end_capture 之前查询）。 */
int ss_restore_capture_ok(void);

/* 结束抓取：把 pending 字节放入缓存（已有同名条目不覆盖）并释放 global ref。 */
void ss_restore_end_capture(jvmtiEnv *jvmti, JNIEnv *env);

/* 按已加载类查找 jclass（返回局部引用；找不到 NULL）。GetLoadedClasses+签名匹配。 */
jclass ss_restore_find_loaded(jvmtiEnv *jvmti, const char *name_slash);

/*
 * 用缓存原字节回写一个类。
 * 返回 1 = 成功；0 = 失败，reason 写短 token（undo-unavailable/not-loaded/redefine-failed）。
 * *out_bytes 写实际回写字节数。
 */
int ss_restore_apply_one(jvmtiEnv *jvmti, JNIEnv *env, const char *name_slash,
                         int *out_bytes, char *reason, size_t reason_size);

/* 回写全部缓存类；返回成功数/失败数（逐类隔离，不中断）。 */
void ss_restore_apply_all(jvmtiEnv *jvmti, JNIEnv *env, int *done, int *failed);

/* 释放缓存（VMDeath/OnUnload；不碰 JVMTI/JNI）。 */
void ss_restore_free(void);

#ifdef __cplusplus
}
#endif

#endif /* SS_RESTORE_H */
