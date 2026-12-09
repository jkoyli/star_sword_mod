/*
 * ss_hook.h — ClassFileLoadHook 回调声明
 *
 * 这个回调是 R1（"尾部常驻 hook"）的入口：每次类字节定型（首次加载 / retransform /
 * redefine）都会经过它。M0 只观测、不默认改写；M2 起按 patchDir 契约替换。
 *
 * 热路径纪律（务必保持）：
 *  - 只做：类名匹配、原子计数、限流判断、SHA-256 采样、patchDir 精确匹配、
 *    命中 dumpClasses 时的原字节导出（文件 IO 收口在 ss_dump.c，hook 内无 fopen）；
 *  - 不做：malloc/free、JNI 调 Java、RetransformClasses/GetBytecodes、写配置/网络；
 *  - 写日志被限流（每类 maxPerClass 条 + 全局 maxTotal 条）；
 *  - dump 写文件同样被限流（每类 maxDumpPerClass 次 + 总文件 maxDumpFiles 个）。
 */
#ifndef SS_HOOK_H
#define SS_HOOK_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/*
 * JVMTI ClassFileLoadHook 回调（函数指针类型见 jvmti.h 的 jvmtiEventClassFileLoadHook）。
 * 通过 SetEventCallbacks + SetEventNotificationMode(JVMTI_EVENT_CLASS_FILE_LOAD_HOOK) 注册。
 */
void JNICALL ss_class_file_load_hook(jvmtiEnv *jvmti_env,
                                     JNIEnv *jni_env,
                                     jclass class_being_redefined,
                                     jobject loader,
                                     const char *name,
                                     jobject protection_domain,
                                     jint class_data_len,
                                     const unsigned char *class_data,
                                     jint *new_class_data_len,
                                     unsigned char **new_class_data);

#ifdef __cplusplus
}
#endif

#endif /* SS_HOOK_H */
