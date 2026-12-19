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

/* ===================== ⑩ attachguard（Phase B：可拒绝，默认 audit） =====================
 *
 * 载体：inline hook instrument.dll!Agent_OnAttach（MinHook 构建 trampoline，补丁由我方
 * 用 8 字节原子写落盘）。**只 hook 这一个导出**：GetEnv、注入 API、Agent_OnLoad 一律不碰。
 *
 * 纪律：audit/log 永远放行；只有 block + 未豁免（sskey 与 trust 路径都未命中）才返回非 0。
 * 武装前必须过豁免自检（不通过 = 不武装，fail-open）；trust TSV 缺失/坏格式 = 0 条，
 * 只剩 sskey，绝不默认拒绝。
 *
 * 返回 1 = 已武装；0 = 未武装（fail-open，原因写日志与状态文件，绝不阻止 agent 继续工作）。
 */
int ss_attachguard_arm(void);

/* 摘除（panic / 卸载）：原子写回目标函数前 8 字节；不调用会 Freeze 的 MH_* 禁用/删除。 */
void ss_attachguard_disarm(const char *reason);

/* 1 = hook 已装上且生效。 */
int ss_attachguard_armed(void);

/* 档位名（off|audit|log|block）；log/block 不再降级。 */
const char *ss_attachguard_mode_name(void);

/* 把档位数值翻译成名字（日志/状态用；不读全局状态）。 */
const char *ss_attachguard_mode_name_for(int mode);

/* 把一行状态写进 attachguardstatus=<路径>（路径为空则不写）。返回 0 成功。 */
int ss_attachguard_write_status(void);

/* 运行期接线：把 policy.state.tsv 的有效 attachguard 应用到当前守卫档位。
 * 由 ss_policy.c 在每次 policy.loaded 后调用；失败/未知值按 block 保守处理，
 * 命令行 panic（-Dstar_sword.attachguard=off）仍然最高优先。 */
void ss_attachguard_apply_policy(const char *value);

/* ===================== generic inline-hook site (F5, ss_hook.c only) =========
 * MinHook 只允许出现在 ss_hook.c：其它模块通过这里安装/还原代码 hook。
 * 语义与 attachguard 相同：MH_CreateHook 只构建 trampoline；落补丁由本文件用
 * 8 字节 InterlockedExchange64 原子写，绝不调用 MH_EnableHook/DisableHook/RemoveHook。
 * 失败一律返回 0 + 填 reason（调用方 fail-open 并记录），不中断游戏启动。
 */
typedef struct ss_hook_site {
    void *target;
    void *trampoline;
    void *relay;
    int hook_created;
    int installed;
    int relay_owned;
    unsigned char original8[8];
    unsigned char patched8[8];
    char name[40];
    char reason[96];
} ss_hook_site;

int ss_hook_site_arm(ss_hook_site *site, const char *name, void *target, void *detour);
void ss_hook_site_restore(ss_hook_site *site);

/* 解析 kernel32 转发跳板（E9 / FF25）到真正实现地址；失败返回原地址。 */
void *ss_hook_resolve_entry(void *target);

/* F1：把 47 个敏感槽原子替换为 wrapper；失败时保留原函数表（回滚已写槽）。 */
int ss_hook_jvmtilock_install(jvmtiEnv *env, const size_t *offsets, void *const *wrappers,
                              void **orig, int count, char *reason, size_t reason_size);
void ss_hook_jvmtilock_restore(jvmtiEnv *env, const size_t *offsets, void *const *orig,
                               int count);

#ifdef __cplusplus
}
#endif

#endif /* SS_HOOK_H */
