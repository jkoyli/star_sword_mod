/*
 * ss_agent.c — JVMTI 原生 agent 入口 / 能力申请 / 事件注册 / M0 探针编排
 *
 * 生命周期（与调研文档 §2/§3 对齐）：
 *   Agent_OnLoad   —— -agentpath 启动期；只做"设置回调 + 申请能力"，重活留到 VMInit；
 *   Agent_OnAttach —— 运行期进程外 attach（首选通道）；能力申请后立即做 GetLoadedClasses
 *                     统计与可选的 M1 RetransformClasses/GetBytecodes 回读；
 *   VMInit         —— OnLoad 模式的延迟初始化点（类统计 + retransform）；
 *   VMDeath / OnUnload —— 收尾：写最后一行日志、释放 patch 字节。
 *
 * 安全约定：
 *  - Agent_OnAttach 失败返回非 0（attach 侧可见）；Agent_OnLoad 失败只返回 0 + 日志
 *    （JVMTI 规范：OnLoad 返回非 0 会终止 VM，探针版绝不这么做）；
 *  - 不使用 SuspendThread/StopThread；不在 ClassFileLoadHook 内做 RetransformClasses。
 */
#include "ss_types.h"
#include "ss_baseline.h"
#include "ss_check.h"
#include "ss_ctrl.h"
#include "ss_deathtrap.h"
#include "ss_dump.h"
#include "ss_hook.h"
#include "ss_hollow.h"
#include "ss_fieldwatch.h"
#include "ss_guardhooks.h"
#include "ss_heartbeat.h"
#include "ss_invariant.h"
#include "ss_jniops.h"
#include "ss_jvmti.h"
#include "ss_log.h"
#include "ss_nativecmd.h"
#include "ss_options.h"
#include "ss_patch.h"
#include "ss_policy.h"
#include "ss_seatguard.h"
#include "ss_sha256.h"
#include "ss_ticktrigger.h"
#include "ss_util.h"
#include "ss_verify.h"
#include "ss_watchdog.h"

#include <stdio.h>
#include <string.h>

/* ---- 全局状态定义 -------------------------------------------------------- */
ss_agent_state g_ss;
ss_options g_ss_opts;
ss_patch_entry g_ss_patches[SS_MAX_PATCH_ENTRIES];
int g_ss_patch_count = 0;
ss_baseline_entry g_ss_baseline[SS_MAX_BASELINE_ENTRIES];
int g_ss_baseline_count = 0;

/* ---- 返回码（Agent_OnAttach 的返回值；与 tools/jvmti-attach 约定） -------- */
#define SS_RC_OK              0
#define SS_RC_GETENV         10
#define SS_RC_SET_CALLBACKS  11
#define SS_RC_ENABLE_HOOK    12

/* ---- 通用说明 ------------------------------------------------------------
 * 本 agent 不内置任何目标类/方法/字节指纹：要观测什么由运行者的 options
 * （samplePrefixes / retransform）声明，要改什么由运行者的 patchDir（manifest.tsv）
 * 声明。这里只保留两个通用常量。
 */
/* M1 GetBytecodes 回读时每个类最多打印的方法数（防日志爆炸） */
#define SS_MAX_METHODS_LOGGED 16

/* ---- 前向声明 ------------------------------------------------------------ */
static void JNICALL ss_cb_vm_init(jvmtiEnv *jvmti_env, JNIEnv *env, jthread thread);
static void JNICALL ss_cb_vm_death(jvmtiEnv *jvmti_env, JNIEnv *env);
static int ss_install_events(void);
static void ss_install_capabilities(void);
static void ss_run_post_init(void);
static const char *ss_error_name(jvmtiError err);

/* ---- 小工具 -------------------------------------------------------------- */

static const char *ss_phase_name(jvmtiPhase phase)
{
    switch (phase) {
    case JVMTI_PHASE_ONLOAD: return "onload";
    case JVMTI_PHASE_PRIMORDIAL: return "primordial";
    case JVMTI_PHASE_START: return "start";
    case JVMTI_PHASE_LIVE: return "live";
    case JVMTI_PHASE_DEAD: return "dead";
    default: return "unknown";
    }
}

static const char *ss_error_name(jvmtiError err)
{
    static char buf[128];
    char *name = NULL;

    if (g_ss.jvmti != NULL
        && (*g_ss.jvmti)->GetErrorName(g_ss.jvmti, err, &name) == JVMTI_ERROR_NONE
        && name != NULL) {
        ss_strlcpy(buf, name, sizeof(buf));
        (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, (unsigned char *)name);
    } else {
        snprintf(buf, sizeof(buf), "JVMTI_ERROR_%d", (int)err);
    }
    return buf;
}

static void ss_log_jvmti_error(const char *event, const char *step, jvmtiError err)
{
    ss_log(SS_LEVEL_ERROR, event, "step=%s err=%d name=%s", step, (int)err, ss_error_name(err));
}

static JNIEnv *ss_get_jni_env(void)
{
    JNIEnv *env = NULL;

    if (g_ss.jvm == NULL) {
        return NULL;
    }
    if ((*g_ss.jvm)->GetEnv(g_ss.jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK) {
        return NULL;
    }
    return env;
}

/* 申请一个能力位：先看 potential，再单独 AddCapabilities，逐位记录成功/失败。 */
#define SS_TRY_CAPABILITY(cap_field, state_field)                                        \
    do {                                                                                 \
        if (potential.cap_field) {                                                       \
            jvmtiCapabilities single_cap;                                                \
            jvmtiError cap_err;                                                          \
            memset(&single_cap, 0, sizeof(single_cap));                                  \
            single_cap.cap_field = 1;                                                    \
            cap_err = (*g_ss.jvmti)->AddCapabilities(g_ss.jvmti, &single_cap);           \
            if (cap_err == JVMTI_ERROR_NONE) {                                           \
                g_ss.state_field = 1;                                                    \
                ss_log(SS_LEVEL_INFO, "caps.add", "cap=%s ok=1", #cap_field);            \
            } else {                                                                     \
                g_ss.state_field = 0;                                                    \
                ss_log(SS_LEVEL_WARN, "caps.add", "cap=%s ok=0 err=%d name=%s",          \
                       #cap_field, (int)cap_err, ss_error_name(cap_err));                \
            }                                                                            \
        } else {                                                                         \
            g_ss.state_field = 0;                                                        \
            ss_log(SS_LEVEL_WARN, "caps.add", "cap=%s ok=0 reason=notInPotential",       \
                   #cap_field);                                                          \
        }                                                                                \
    } while (0)

/*
 * 能力申请：先 GetPotentialCapabilities 探测，再逐位 AddCapabilities。
 * 说明：can_get_loaded_classes 在 jvmti.h 里不是能力位（GetLoadedClasses 无需能力），
 * 这里不做能力申请，只在日志里说明 —— 见 PROTOCOL.md §5。
 */
static void ss_install_capabilities(void)
{
    jvmtiCapabilities potential;
    jvmtiError err;

    memset(&potential, 0, sizeof(potential));
    err = (*g_ss.jvmti)->GetPotentialCapabilities(g_ss.jvmti, &potential);
    if (err != JVMTI_ERROR_NONE) {
        ss_log_jvmti_error("caps.potential", "GetPotentialCapabilities", err);
        return;
    }
    ss_log(SS_LEVEL_INFO, "caps.potential", "ok=1 note=can_get_loaded_classes_requires_no_capability");

    /* 必需：M0 探针（全类 hook）+ M1/M2（retransform / redefine / 回读字节码） */
    SS_TRY_CAPABILITY(can_generate_all_class_hook_events, caps_class_hook);
    SS_TRY_CAPABILITY(can_retransform_classes, caps_retransform);
    SS_TRY_CAPABILITY(can_redefine_classes, caps_redefine);
    SS_TRY_CAPABILITY(can_get_bytecodes, caps_bytecodes);

    /* 可选：失败不致命，只是对应里程碑不可用 */
    SS_TRY_CAPABILITY(can_tag_objects, caps_tag_objects);
    SS_TRY_CAPABILITY(can_generate_field_modification_events, caps_field_modification);
    SS_TRY_CAPABILITY(can_generate_method_entry_events, caps_method_entry);
    SS_TRY_CAPABILITY(can_force_early_return, caps_force_early_return);
    /* A2：在 MethodEntry 回调里读 setScreen 的 Screen 入参，需要访问局部变量。 */
    SS_TRY_CAPABILITY(can_access_local_variables, caps_local_variables);
    SS_TRY_CAPABILITY(can_get_constant_pool, caps_constant_pool);

    if (!g_ss.caps_class_hook) {
        ss_log(SS_LEVEL_WARN, "caps.degraded", "reason=no_all_class_hook_events "
               "effect=only_retransform_triggered_hook_events");
    }
    if (!g_ss.caps_retransform) {
        ss_log(SS_LEVEL_WARN, "caps.degraded", "reason=no_retransform_classes "
               "effect=M1/M2_retransform_unavailable");
    }
    if (!g_ss.caps_bytecodes) {
        ss_log(SS_LEVEL_WARN, "caps.degraded", "reason=no_get_bytecodes "
               "effect=M1_readback_unavailable");
    }
    ss_log(SS_LEVEL_INFO, "caps.result",
           "classHook=%d retransform=%d redefine=%d getBytecodes=%d tagObjects=%d "
           "forceEarlyReturn=%d constantPool=%d fieldModification=%d methodEntry=%d",
           (int)g_ss.caps_class_hook, (int)g_ss.caps_retransform,
           (int)g_ss.caps_redefine, (int)g_ss.caps_bytecodes,
           (int)g_ss.caps_tag_objects, (int)g_ss.caps_force_early_return,
           (int)g_ss.caps_constant_pool, (int)g_ss.caps_field_modification,
           (int)g_ss.caps_method_entry);
}

static jvmtiError ss_enable_event(jvmtiEvent event, const char *event_name)
{
    jvmtiError err = (*g_ss.jvmti)->SetEventNotificationMode(
        g_ss.jvmti, JVMTI_ENABLE, event, NULL);
    if (err == JVMTI_ERROR_NONE) {
        ss_log(SS_LEVEL_INFO, "event.enable", "event=%s ok=1", event_name);
    } else {
        ss_log(SS_LEVEL_WARN, "event.enable", "event=%s ok=0 err=%d name=%s",
               event_name, (int)err, ss_error_name(err));
    }
    return err;
}

/* 注册回调并开启事件；返回 1 = ClassFileLoadHook 已成功开启，0 = 未开启（调用方决定是否致命）。 */
static int ss_install_events(void)
{
    static jvmtiEventCallbacks callbacks;
    jvmtiError err;
    jvmtiError hook_err = JVMTI_ERROR_NONE;
    int hook_ok = 0;

    memset(&callbacks, 0, sizeof(callbacks));
    callbacks.ClassFileLoadHook = ss_class_file_load_hook;
    callbacks.VMInit = ss_cb_vm_init;
    callbacks.VMDeath = ss_cb_vm_death;
    /* E6：字段写闸门（FieldModification 回调；事件在 ss_fieldwatch_start 里按需开启） */
    ss_fieldwatch_install_callback(&callbacks);
    /* E6-B：冗余触发（MethodEntry 回调；事件在 ss_ticktrigger_start 里按需、按线程开启） */
    ss_ticktrigger_install_callback(&callbacks);
    /* A2：假死亡屏 native 守卫（MethodEntry 回调；事件在 ss_deathtrap_start 里按线程开启） */
    ss_deathtrap_install_callback(&callbacks);

    err = ss_jv_set_event_callbacks(g_ss.jvmti, &callbacks, (jint)sizeof(callbacks));
    if (err != JVMTI_ERROR_NONE) {
        ss_log_jvmti_error("event.callbacks", "SetEventCallbacks", err);
        return 0;
    }
    ss_log(SS_LEVEL_INFO, "event.callbacks", "ok=1 count=5");

    hook_err = ss_enable_event(JVMTI_EVENT_CLASS_FILE_LOAD_HOOK, "class_file_load_hook");
    hook_ok = (hook_err == JVMTI_ERROR_NONE) ? 1 : 0;
    if (!hook_ok) {
        ss_log(SS_LEVEL_ERROR, "event.enable.failed", "event=class_file_load_hook err=%d name=%s",
               (int)hook_err, ss_error_name(hook_err));
    }

    /* VMInit：OnLoad 模式的延迟初始化；VMDeath：收尾日志。失败不致命。 */
    (void)ss_enable_event(JVMTI_EVENT_VM_INIT, "vm_init");
    (void)ss_enable_event(JVMTI_EVENT_VM_DEATH, "vm_death");

    return hook_ok;
}

/* ---- GetLoadedClasses 统计 + spec 存在性（M0 验收项） --------------------
 * 统计三类信息：
 *   1) 已加载类总数；
 *   2) 运行者用 samplePrefixes= 声明的采样前缀各命中多少类；
 *   3) patchDir manifest.tsv 里声明的每个 spec（内部类名）当前是否已加载。
 * agent 不自带任何目标表：spec 完全来自运行者提供的补丁清单。
 */
static void ss_report_loaded_classes(void)
{
    jint total = 0;
    jclass *classes = NULL;
    jvmtiError err;
    JNIEnv *env = NULL;
    int frame_pushed = 0;
    int prefix_counts[SS_MAX_PREFIXES];
    int spec_present[SS_MAX_PATCH_ENTRIES];
    int i;
    int c;

    memset(prefix_counts, 0, sizeof(prefix_counts));
    for (i = 0; i < SS_MAX_PATCH_ENTRIES; i++) {
        spec_present[i] = 0;
    }

    env = ss_get_jni_env();
    if (env != NULL && (*env)->PushLocalFrame(env, 32) == 0) {
        frame_pushed = 1;
    }

    err = ss_jv_get_loaded_classes(g_ss.jvmti, &total, &classes);
    if (err != JVMTI_ERROR_NONE) {
        ss_log_jvmti_error("classes.summary", "GetLoadedClasses", err);
        if (frame_pushed) {
            (void)(*env)->PopLocalFrame(env, NULL);
        }
        return;
    }

    for (c = 0; c < total; c++) {
        char *signature = NULL;
        char dotted[SS_MAX_CLASS_NAME];

        if ((*g_ss.jvmti)->GetClassSignature(g_ss.jvmti, classes[c], &signature, NULL)
            != JVMTI_ERROR_NONE || signature == NULL) {
            continue;
        }
        /* 数组/基本类型不算"类计数" */
        if (signature[0] == '[') {
            (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, (unsigned char *)signature);
            continue;
        }
        ss_signature_to_dot(signature, dotted, sizeof(dotted));
        (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, (unsigned char *)signature);

        for (i = 0; i < g_ss_opts.prefix_count; i++) {
            const char *prefix = g_ss_opts.prefixes[i];
            if (prefix[0] == '*' && prefix[1] == '\0') {
                continue;
            }
            if (ss_starts_with(dotted, prefix)) {
                prefix_counts[i]++;
            }
        }
        for (i = 0; i < g_ss_patch_count && i < SS_MAX_PATCH_ENTRIES; i++) {
            if (g_ss_patches[i].usable && strcmp(dotted, g_ss_patches[i].name_dot) == 0) {
                spec_present[i] = 1;
            }
        }
    }

    ss_log(SS_LEVEL_INFO, "classes.summary",
           "total=%d prefixes=%d specEntries=%d",
           (int)total, g_ss_opts.prefix_count, g_ss_patch_count);
    for (i = 0; i < g_ss_opts.prefix_count && i < 8; i++) {
        if (g_ss_opts.prefixes[i][0] == '*' && g_ss_opts.prefixes[i][1] == '\0') {
            continue;
        }
        ss_log(SS_LEVEL_INFO, "classes.prefix", "index=%d prefix=%s count=%d",
               i, g_ss_opts.prefixes[i], prefix_counts[i]);
    }
    for (i = 0; i < g_ss_patch_count && i < SS_MAX_PATCH_ENTRIES; i++) {
        ss_log(SS_LEVEL_INFO, "classes.spec", "index=%d name=%s present=%d",
               i, g_ss_patches[i].name_dot, spec_present[i]);
    }

    (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, (unsigned char *)classes);
    if (frame_pushed) {
        (void)(*env)->PopLocalFrame(env, NULL);
    }
}

/* ---- M1 入口：RetransformClasses + GetBytecodes 回读 ---------------------- */

static void ss_log_class_bytecodes(jclass klass, const char *phase)
{
    char *class_sig = NULL;
    char class_dot[SS_MAX_CLASS_NAME];
    jint method_count = 0;
    jmethodID *methods = NULL;
    jvmtiError err;
    int limit = 0;
    jint i;

    if (g_ss.jvmti == NULL || klass == NULL) {
        return;
    }
    err = (*g_ss.jvmti)->GetClassMethods(g_ss.jvmti, klass, &method_count, &methods);
    if (err != JVMTI_ERROR_NONE || methods == NULL) {
        ss_log(SS_LEVEL_WARN, "m1.methods.failed",
               "phase=%s err=%d name=%s", phase, (int)err, ss_error_name(err));
        return;
    }
    if ((*g_ss.jvmti)->GetClassSignature(g_ss.jvmti, klass, &class_sig, NULL) == JVMTI_ERROR_NONE
        && class_sig != NULL) {
        ss_signature_to_dot(class_sig, class_dot, sizeof(class_dot));
        (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, (unsigned char *)class_sig);
    } else {
        ss_strlcpy(class_dot, "?", sizeof(class_dot));
    }

    limit = (method_count > SS_MAX_METHODS_LOGGED) ? SS_MAX_METHODS_LOGGED : (int)method_count;
    for (i = 0; i < limit; i++) {
        char *m_name = NULL;
        char *m_sig = NULL;
        jint bytecode_count = 0;
        unsigned char *bytecodes = NULL;
        jvmtiError berr;

        err = (*g_ss.jvmti)->GetMethodName(g_ss.jvmti, methods[i], &m_name, &m_sig, NULL);
        if (err != JVMTI_ERROR_NONE || m_name == NULL || m_sig == NULL) {
            continue;
        }

        if (!g_ss.caps_bytecodes) {
            ss_log(SS_LEVEL_DEBUG, "m1.bytecodes.skip",
                   "phase=%s class=%s method=%s sig=%s reason=no_get_bytecodes",
                   phase, class_dot, m_name, m_sig);
        } else {
            berr = ss_jv_get_bytecodes(g_ss.jvmti, methods[i], &bytecode_count, &bytecodes);
            if (berr == JVMTI_ERROR_NONE && bytecodes != NULL && bytecode_count > 0) {
                char sha[SS_SHA256_HEX_SIZE];
                ss_sha256_hex_of(bytecodes, (size_t)bytecode_count, sha);
                ss_log(SS_LEVEL_INFO, "m1.bytecodes",
                       "phase=%s class=%s method=%s sig=%s len=%d sha256=%s",
                       phase, class_dot, m_name, m_sig, (int)bytecode_count, sha);
            } else {
                ss_log(SS_LEVEL_DEBUG, "m1.bytecodes.skip",
                       "phase=%s class=%s method=%s sig=%s err=%d name=%s",
                       phase, class_dot, m_name, m_sig, (int)berr, ss_error_name(berr));
            }
        }

        if (bytecodes != NULL) {
            (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, bytecodes);
        }
        (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, (unsigned char *)m_name);
        (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, (unsigned char *)m_sig);
    }

    if (method_count > limit) {
        ss_log(SS_LEVEL_DEBUG, "m1.methods.truncated",
               "phase=%s class=%s total=%d logged=%d", phase, class_dot,
               (int)method_count, limit);
    }
    (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, (unsigned char *)methods);
}

static void ss_do_retransform_targets(void)
{
    JNIEnv *env = NULL;
    int frame_pushed = 0;
    jint total = 0;
    jclass *classes = NULL;
    jclass found[SS_MAX_RETRANSFORM];
    int found_flag[SS_MAX_RETRANSFORM];
    char desc[SS_MAX_RETRANSFORM][SS_MAX_CLASS_NAME + 8];
    jvmtiError err = JVMTI_ERROR_NONE;
    int i;
    int c;

    if (g_ss_opts.retransform_count <= 0) {
        ss_log(SS_LEVEL_INFO, "retransform.skip", "reason=notConfigured");
        return;
    }
    if (!g_ss.caps_retransform) {
        ss_log(SS_LEVEL_ERROR, "retransform.skip",
               "reason=no_retransform_capability action=skipAll");
        return;
    }

    for (i = 0; i < g_ss_opts.retransform_count; i++) {
        found[i] = NULL;
        found_flag[i] = 0;
        ss_name_to_signature(g_ss_opts.retransform[i], desc[i], sizeof(desc[i]));
    }

    env = ss_get_jni_env();
    if (env != NULL && (*env)->PushLocalFrame(env, 32) == 0) {
        frame_pushed = 1;
    }

    err = ss_jv_get_loaded_classes(g_ss.jvmti, &total, &classes);
    if (err != JVMTI_ERROR_NONE) {
        ss_log_jvmti_error("retransform.classes", "GetLoadedClasses", err);
        if (frame_pushed) {
            (void)(*env)->PopLocalFrame(env, NULL);
        }
        return;
    }

    for (c = 0; c < total; c++) {
        char *signature = NULL;

        if ((*g_ss.jvmti)->GetClassSignature(g_ss.jvmti, classes[c], &signature, NULL)
            != JVMTI_ERROR_NONE || signature == NULL) {
            continue;
        }
        for (i = 0; i < g_ss_opts.retransform_count; i++) {
            if (!found_flag[i] && strcmp(signature, desc[i]) == 0) {
                found[i] = classes[c];
                found_flag[i] = 1;
                break;
            }
        }
        (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, (unsigned char *)signature);
    }
    (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, (unsigned char *)classes);

    for (i = 0; i < g_ss_opts.retransform_count; i++) {
        char dot[SS_MAX_CLASS_NAME];
        jboolean modifiable = JNI_FALSE;

        if (!found_flag[i] || found[i] == NULL) {
            ss_log(SS_LEVEL_WARN, "retransform.notfound",
                   "name=%s desc=%s action=skip", g_ss_opts.retransform[i], desc[i]);
            continue;
        }
        ss_signature_to_dot(desc[i], dot, sizeof(dot));
        if ((*g_ss.jvmti)->IsModifiableClass(g_ss.jvmti, found[i], &modifiable)
            != JVMTI_ERROR_NONE) {
            modifiable = JNI_FALSE;
        }
        if (modifiable != JNI_TRUE) {
            ss_log(SS_LEVEL_WARN, "retransform.notmodifiable",
                   "name=%s action=skip", dot);
            continue;
        }

        ss_log(SS_LEVEL_INFO, "retransform.begin", "name=%s mode=JVMTI_RetransformClasses", dot);
        ss_log_class_bytecodes(found[i], "before");
        {
            jclass target = found[i];
            err = ss_jv_retransform(g_ss.jvmti, 1, &target);
        }
        if (err == JVMTI_ERROR_NONE) {
            ss_log(SS_LEVEL_INFO, "retransform.done", "name=%s ok=1", dot);
            ss_log_class_bytecodes(found[i], "after");
        } else {
            ss_log(SS_LEVEL_ERROR, "retransform.done", "name=%s ok=0 err=%d name=%s",
                   dot, (int)err, ss_error_name(err));
        }
    }

    if (frame_pushed) {
        (void)(*env)->PopLocalFrame(env, NULL);
    }
}

/* ---- 延迟初始化（attach 后 / VMInit 后各一次） --------------------------- */

static void ss_run_post_init(void)
{
    if (g_ss.post_init_done) {
        return;
    }
    g_ss.post_init_done = 1;

    ss_log(SS_LEVEL_INFO, "agent.ready",
           "phase=live hookCallbacks=%lld patchEntries=%d retransformTargets=%d dumpEnabled=%d "
           "checkTargets=%d checkDelay=%d jniopsOps=%d jniopsDelay=%d watchdogMs=%d "
           "baselineEntries=%d verifyMs=%d restore=%d invariantEntries=%d invariantMs=%d "
           "invariantRestore=%d invariantRestoreMax=%d fieldwatchTargets=%d fieldwatchMs=%d "
           "tickTrigger=%d tickMs=%d snapshot=%d snapshottest=%s tablewatchMs=%d"
           " applyDump=%d",
           g_ss.hook_callbacks, g_ss_patch_count, g_ss_opts.retransform_count,
           ss_dump_enabled(), g_ss_opts.check_class_count, g_ss_opts.check_delay,
           g_ss_opts.jniops_file[0] != '\0' ? 1 : 0, g_ss_opts.jniops_delay,
           g_ss_opts.watchdog_ms, g_ss_baseline_count, g_ss_opts.verify_ms,
           g_ss_opts.restore, g_ss.invariant_entries, g_ss_opts.invariant_ms,
           g_ss_opts.invariant_restore, g_ss_opts.invariant_restore_max,
           g_ss_opts.fieldwatch_count, g_ss_opts.fieldwatch_ms,
           g_ss_opts.tick_method[0] != '\0' ? 1 : 0, g_ss_opts.tick_ms,
           g_ss_opts.snapshot, g_ss_opts.snapshottest, g_ss_opts.tablewatch_ms,
           g_ss_opts.apply_dump);
    ss_report_loaded_classes();
    ss_do_retransform_targets();
    /* 先读 policy.state.tsv：jvmtilock.mode 是 restart 项，F1 安装时要按它决定
     * 是否装锁（off = 不安装）；injectguard 后续按 200ms 热更新。policy 线程幂等，
     * 下面的常规启动点仍是同一个线程（s_started 守卫）。 */
    (void)ss_policy_start(g_ss.jvmti, g_ss.attached);
    /* ⑩ attachguard（Phase B：默认 audit / block 需显式开启）：inline hook
     * instrument.dll!Agent_OnAttach。放在所有常驻线程之前——武装失败只让这一项能力
     * unavailable，不影响其它探针（fail-open）。 */
    (void)ss_attachguard_arm();
    /* P4 Native Hook v1：F1 JVMTI 47 槽锁 + F5 注入 API/GetEnv/Agent_OnAttach。
     * 与 attachguard 独立：失败只记录、不改变默认档位，也不让 agent 启动失败。 */
    (void)ss_guardhooks_arm();
    /* 延迟回读：checkClasses 非空时用 RunAgentThread 起独立 agent 线程（不阻塞本线程） */
    (void)ss_check_start(g_ss.jvmti);
    /* applied 取证：applydump=1 且 dumpDir 可用时轮询 applied-request.tsv（不阻塞本线程） */
    (void)ss_applied_start(g_ss.jvmti);
    /* M4：jniops 延迟执行线程（jniops= 非空才启动） */
    (void)ss_jniops_start(g_ss.jvmti);
    /* M5：watchdog 常驻线程（watchdog>0 且 patchdir 有条目才启动）；默认关闭 */
    (void)ss_watchdog_start(g_ss.jvmti);
    /* M-E：周期完整性检测线程（verify>0 且 baselineDir 有条目才启动）；默认关闭 */
    (void)ss_verify_start(g_ss.jvmti);
    /* M-E-b：结构/事件不变量周期检测线程（invariants= 非空才启动）；默认关闭 */
    (void)ss_invariant_start(g_ss.jvmti);
    /* E6：字段写闸门（fieldwatch= 非空才注册 FieldModification watch / 起同步线程）；默认关闭 */
    (void)ss_fieldwatch_start(g_ss.jvmti);
    /* E6-B：冗余触发（tickmethod= 非空才开 MethodEntry / 起解析线程）；默认关闭 */
    (void)ss_ticktrigger_start(g_ss.jvmti);
    /* A2：假死亡屏 native 守卫（默认开；目标类/线程未就绪时后台等待） */
    (void)ss_deathtrap_start(g_ss.jvmti);
    /* D 段：ctrl 状态表（native 权威）+ 轮询线程；必须在 nativecmd 之前就绪，
     * 这样第一条命令的闸门判定读到的是已加载的 38 项开关。 */
    (void)ss_ctrl_start(g_ss.jvmti);
    /* 2.5.0：policy.state.tsv 200ms 轮询（order.premain / mode / 开关值只读）。 */
    (void)ss_policy_start(g_ss.jvmti, g_ss.attached);
    /* I1/I2：席位恢复的 native 兜底触发（5s 调 Java tick）+ 进程内 native 心跳（2s 原子写）。 */
    (void)ss_seatguard_start(g_ss.jvmti);
    (void)ss_heartbeat_start(g_ss.jvmti);
    /* B 段：nativecmd 文件式命令（目录存在才起轮询/自检线程）；默认启用 */
    (void)ss_nativecmd_start(g_ss.jvmti);
    ss_log(SS_LEVEL_INFO, "agent.post-init.done",
           "hookCallbacks=%lld retransformCallbacks=%lld patched=%lld rejects=%lld logDropped=%lld "
           "dumpFiles=%lld dumpSkipped=%lld dumpFailures=%lld attachguardArmed=%d "
           "attachguardCalls=%lld trusted=%lld foreign=%lld",
           g_ss.hook_callbacks, g_ss.hook_retransforms, g_ss.hook_patched,
           g_ss.hook_rejects, g_ss.log_dropped,
           g_ss.dump_files, g_ss.dump_skipped, g_ss.dump_failures,
           g_ss.attachguard_armed, g_ss.attachguard_calls,
           g_ss.attachguard_trusted, g_ss.attachguard_foreign);
}

static void JNICALL ss_cb_vm_init(jvmtiEnv *jvmti_env, JNIEnv *env, jthread thread)
{
    (void)env;
    (void)thread;
    if (jvmti_env != g_ss.jvmti) {
        return;
    }
    g_ss.live = 1;
    ss_log_set_live(1);
    ss_log(SS_LEVEL_INFO, "vm.init", "ok=1 phase=live");
    ss_run_post_init();
}

static void JNICALL ss_cb_vm_death(jvmtiEnv *jvmti_env, JNIEnv *env)
{
    (void)jvmti_env;
    (void)env;
    ss_log(SS_LEVEL_INFO, "vm.death",
           "hookCallbacks=%lld patched=%lld rejects=%lld dumpFiles=%lld dumpFailures=%lld",
           g_ss.hook_callbacks, g_ss.hook_patched, g_ss.hook_rejects,
           g_ss.dump_files, g_ss.dump_failures);
    g_ss.shutting_down = 1;
    /* B3：加载期打空汇总（预生成字节命中/失败/拒绝计数）。 */
    ss_hollow_summary();
    /* E6：VMDeath 时先把 fieldwatch 汇总写进日志（线程可能还阻塞在 RawMonitorWait 上，
     * 这里顺便唤醒它；shutting_down 置位后不再做 JNI 全局引用释放）。 */
    ss_fieldwatch_done();
    ss_ticktrigger_done();
    ss_deathtrap_done();
    ss_policy_done();
    ss_ctrl_done();
    ss_nativecmd_done();
    ss_seatguard_done();
    ss_heartbeat_done();
    ss_log_close();
}

/* ---- 初始化主流程 -------------------------------------------------------- */

static int ss_agent_init(JavaVM *vm, char *options, int attached)
{
    jvmtiError err;
    jvmtiPhase phase = JVMTI_PHASE_ONLOAD;
    jvmtiError phase_err;
    int i;
    int sha_ok = 1;
    int hook_ok = 0;

    /* 1) 状态清零 + options 默认值/解析（先解析，日志路径由 options 决定） */
    memset(&g_ss, 0, sizeof(g_ss));
    memset(&g_ss_patches, 0, sizeof(g_ss_patches));
    g_ss_patch_count = 0;
    memset(&g_ss_baseline, 0, sizeof(g_ss_baseline));
    g_ss_baseline_count = 0;
    g_ss.jvm = vm;
    g_ss.attached = attached;
    ss_options_defaults(&g_ss_opts);
    (void)ss_options_parse(&g_ss_opts, options);

    /* 2) 打开独立日志文件（失败会退到 stderr，不影响 agent 继续初始化） */
    (void)ss_log_open(g_ss_opts.log_path);

    ss_log(SS_LEVEL_INFO, "agent.start",
           "name=%s version=%s mode=%s",
           SS_AGENT_NAME, SS_AGENT_VERSION, attached ? "attach" : "onload");
    ss_log(SS_LEVEL_INFO, "options.parse",
           "maxPerClass=%d maxTotal=%d samplePrefixes=%d retransformTargets=%d "
           "selftest=%d logLevel=%d patchDir=%s dumpDir=%s dumpClasses=%d "
           "maxDumpPerClass=%d maxDumpFiles=%d checkClasses=%d checkDelay=%d "
           "jniops=%s jniopsDelay=%d jniopsRepeatMs=%d jniopsRepeatCount=%d watchdogMs=%d "
           "baselineDir=%s verifyMs=%d restore=%d invariants=%s invariantMs=%d "
           "invariantRestore=%d invariantRestoreMax=%d fieldwatch=%d fieldwatchMs=%d "
           "fieldguard=%s fieldreport=%s fieldbackup=%s fieldbackupMs=%d "
           "tickmethod=%s tickthread=%s tickbridge=%s tickMs=%d "
           "snapshot=%d snapshottest=%s tablewatchMs=%d applyDump=%d applyDumpPollMs=%d "
           "attachguard=%s attachguardWaitMs=%d sskey=%s",
           g_ss_opts.max_per_class, g_ss_opts.max_total, g_ss_opts.prefix_count,
           g_ss_opts.retransform_count, g_ss_opts.selftest, g_ss_opts.log_level,
           g_ss_opts.patch_dir[0] != '\0' ? g_ss_opts.patch_dir : "<empty>",
           g_ss_opts.dump_dir[0] != '\0' ? g_ss_opts.dump_dir : "<empty>",
           g_ss_opts.dump_class_count, g_ss_opts.dump_max_per_class,
           g_ss_opts.dump_max_files, g_ss_opts.check_class_count, g_ss_opts.check_delay,
           g_ss_opts.jniops_file[0] != '\0' ? g_ss_opts.jniops_file : "<empty>",
           g_ss_opts.jniops_delay, g_ss_opts.jniops_repeat_ms, g_ss_opts.jniops_repeat_count,
           g_ss_opts.watchdog_ms,
           g_ss_opts.baseline_dir[0] != '\0' ? g_ss_opts.baseline_dir : "<empty>",
           g_ss_opts.verify_ms, g_ss_opts.restore,
           g_ss_opts.invariants_file[0] != '\0' ? g_ss_opts.invariants_file : "<empty>",
           g_ss_opts.invariant_ms, g_ss_opts.invariant_restore,
           g_ss_opts.invariant_restore_max,
           g_ss_opts.fieldwatch_count, g_ss_opts.fieldwatch_ms,
           g_ss_opts.field_guard[0] != '\0' ? g_ss_opts.field_guard : "<empty>",
           g_ss_opts.field_report[0] != '\0' ? g_ss_opts.field_report : "<empty>",
           g_ss_opts.field_backup[0] != '\0' ? g_ss_opts.field_backup : "<empty>",
           g_ss_opts.field_backup_ms,
           g_ss_opts.tick_method[0] != '\0' ? g_ss_opts.tick_method : "<empty>",
           g_ss_opts.tick_thread[0] != '\0' ? g_ss_opts.tick_thread : "<empty>",
           g_ss_opts.tick_bridge[0] != '\0' ? g_ss_opts.tick_bridge : "<empty>",
           g_ss_opts.tick_ms,
           g_ss_opts.snapshot, g_ss_opts.snapshottest, g_ss_opts.tablewatch_ms,
           g_ss_opts.apply_dump, g_ss_opts.apply_dump_poll_ms,
           ss_attachguard_mode_name_for(g_ss_opts.attachguard),
           g_ss_opts.attachguard_wait_ms,
           g_ss_opts.attachguard_key[0] != '\0' ? "present"
               : (g_ss_opts.attachguard_key_file[0] != '\0' ? "file" : "absent"));
    for (i = 0; i < g_ss_opts.prefix_count && i < 16; i++) {
        ss_log(SS_LEVEL_INFO, "options.prefix", "index=%d prefix=%s", i, g_ss_opts.prefixes[i]);
    }
    for (i = 0; i < g_ss_opts.dump_class_count && i < 16; i++) {
        ss_log(SS_LEVEL_INFO, "options.dumpclass", "index=%d pattern=%s",
               i, g_ss_opts.dump_classes[i]);
    }
    for (i = 0; i < g_ss_opts.retransform_count && i < 16; i++) {
        ss_log(SS_LEVEL_INFO, "options.retransform", "index=%d name=%s",
               i, g_ss_opts.retransform[i]);
    }
    for (i = 0; i < g_ss_opts.check_class_count && i < 16; i++) {
        ss_log(SS_LEVEL_INFO, "options.checkclass", "index=%d name=%s",
               i, g_ss_opts.check_classes[i]);
    }
    for (i = 0; i < g_ss_opts.unknown_count; i++) {
        ss_log(SS_LEVEL_WARN, "options.unknown", "key=%s action=ignored", g_ss_opts.unknown_keys[i]);
    }
    for (i = 0; i < g_ss_opts.duplicate_count; i++) {
        ss_log(SS_LEVEL_WARN, "options.duplicate", "key=%s action=lastWins",
               g_ss_opts.duplicate_keys[i]);
    }
    if (g_ss_opts.truncated_count > 0) {
        ss_log(SS_LEVEL_WARN, "options.truncated", "count=%d", g_ss_opts.truncated_count);
    }

    /* 2.5) 运行期字节导出：dumpDir + dumpClasses 都配置才启用；目录在此创建一次，
     *      之后 hook 命中的类只做文件写入（不在热路径里建目录）。 */
    ss_dump_reset();
    (void)ss_dump_init();

    /* 2.55) B3：dispatch 加载期打空的落盘目录（默认 config/star_sword/hollow）。
     *       这里只初始化目录字符串；active.tsv 在 CFLH 热路径按 1s 周期惰性读取，
     *       因此 dispatch 在 JVM 启动之后任何时刻写文件都能生效，不需要重启。 */
    ss_hollow_init(g_ss_opts.hollow_dir);

    /* 2.6) M4 jniops：解析运行者本地的操作声明文件（纯文件 IO，无 JVMTI 依赖）。
     *      jniops= 为空时只记一条 jniops.disabled，不改变旧行为。 */
    (void)ss_jniops_init(g_ss_opts.jniops_file);

    /* 2.7) M-E-b 结构/事件不变量：解析运行者本地 invariants 文件（纯文件 IO）。
     *      invariants= 为空时只记一条 invariant.disabled reason=noFile，不改变旧行为。 */
    (void)ss_invariant_init(g_ss_opts.invariants_file);

    /* 3) SHA-256 自测（patch 匹配的正确性依赖它；失败则禁用补丁替换） */
    if (g_ss_opts.selftest) {
        int st = ss_sha256_selftest();
        if (st == 0) {
            ss_log(SS_LEVEL_INFO, "sha256.selftest", "ok=1 vectors=3");
        } else {
            sha_ok = 0;
            ss_log(SS_LEVEL_ERROR, "sha256.selftest",
                   "ok=0 failedVector=%d action=disablePatches", st);
        }
    } else {
        ss_log(SS_LEVEL_INFO, "sha256.selftest", "ok=skipped");
    }

    /* 4) 加载 patchDir（M0 默认空 = 不替换；M2 起生效） */
    if (sha_ok) {
        (void)ss_patch_load_dir(g_ss_opts.patch_dir, g_ss_patches, SS_MAX_PATCH_ENTRIES,
                                &g_ss_patch_count);
    } else {
        ss_log(SS_LEVEL_WARN, "patch.disabled", "reason=sha256SelftestFailed");
    }

    /* 4.5) M-E：加载类字节基线（baselineDir/manifest.tsv + <点号内部名>.class）。
     *      纯文件 IO，无 JVMTI 依赖；基线指纹依赖 SHA-256，自测失败时一并禁用。 */
    if (sha_ok) {
        (void)ss_baseline_load_dir(g_ss_opts.baseline_dir);
    } else {
        ss_log(SS_LEVEL_WARN, "baseline.disabled", "reason=sha256SelftestFailed");
    }

    /* 5) 取 JVMTI 环境；失败是致命错误（attach 侧需要看到非 0） */
    err = (*vm)->GetEnv(vm, (void **)&g_ss.jvmti, JVMTI_VERSION_1_2);
    if (err != JNI_OK || g_ss.jvmti == NULL) {
        ss_log(SS_LEVEL_ERROR, "agent.getenv",
               "ok=0 err=%d required=JVMTI_VERSION_1_2 action=fatal", (int)err);
        ss_patch_free(g_ss_patches, g_ss_patch_count);
        g_ss_patch_count = 0;
        ss_baseline_free();
        ss_log_close();
        return SS_RC_GETENV;
    }
    ss_log(SS_LEVEL_INFO, "agent.getenv", "ok=1 version=JVMTI_VERSION_1_2");

    /*
     * 5.5) JVMTI 函数表私有快照（必须在注册任何回调之前：此时表里还是 JVM 原生指针）。
     *      只做 memcpy，不写全局表；失败只记 WARN 并让后续包装回到原 env（fail-open）。
     *      snapshottest 默认 none，只有取证时才短暂替换 GetVersionNumber 槽并完整还原。
     */
    (void)ss_jvmti_snapshot_take(g_ss.jvmti, g_ss_opts.snapshot);
    ss_jvmti_shield_test(g_ss.jvmti);
    {
        jint jvmti_version = 0;
        jvmtiError version_err = ss_jv_get_version(g_ss.jvmti, &jvmti_version);

        if (version_err == JVMTI_ERROR_NONE) {
            ss_log(SS_LEVEL_INFO, "jvmti.version", "ok=1 version=0x%08x",
                   (unsigned)jvmti_version);
        } else {
            ss_log(SS_LEVEL_WARN, "jvmti.version", "ok=0 err=%d name=%s",
                   (int)version_err, ss_error_name(version_err));
        }
    }

    phase_err = (*g_ss.jvmti)->GetPhase(g_ss.jvmti, &phase);
    if (phase_err == JVMTI_ERROR_NONE) {
        ss_log(SS_LEVEL_INFO, "agent.phase", "phase=%s", ss_phase_name(phase));
    } else {
        ss_log(SS_LEVEL_WARN, "agent.phase", "err=%d name=%s",
               (int)phase_err, ss_error_name(phase_err));
    }
    if (attached) {
        g_ss.live = 1;
        ss_log_set_live(1);
    }

    /* 6) 串行化日志/限流表的 RawMonitor。失败降级为"无锁日志"，不致命。
     *    dump 另用一把锁：hook 内"限流表 + 文件写入 + index 追加"都在它里面，
     *    与日志锁分开可避免"日志锁 -> 文件 IO"的长临界区。 */
    err = (*g_ss.jvmti)->CreateRawMonitor(g_ss.jvmti, "starsword_jvmti_log", &g_ss.log_lock);
    if (err != JVMTI_ERROR_NONE) {
        g_ss.log_lock = NULL;
        ss_log(SS_LEVEL_WARN, "agent.monitor",
               "ok=0 err=%d name=%s action=degradedUnlockedLog", (int)err, ss_error_name(err));
        ss_log_bind(g_ss.jvmti, NULL);
    } else {
        ss_log(SS_LEVEL_INFO, "agent.monitor", "ok=1 name=starsword_jvmti_log");
        ss_log_bind(g_ss.jvmti, g_ss.log_lock);
    }
    err = (*g_ss.jvmti)->CreateRawMonitor(g_ss.jvmti, "starsword_jvmti_dump", &g_ss.dump_lock);
    if (err != JVMTI_ERROR_NONE) {
        g_ss.dump_lock = NULL;
        ss_log(SS_LEVEL_WARN, "agent.monitor",
               "ok=0 err=%d name=%s action=degradedUnlockedDump", (int)err, ss_error_name(err));
    } else {
        ss_log(SS_LEVEL_INFO, "agent.monitor", "ok=1 name=starsword_jvmti_dump");
    }

    /* 7) 能力 + 事件 */
    ss_install_capabilities();
    hook_ok = ss_install_events();

    if (!hook_ok) {
        ss_log(SS_LEVEL_ERROR, "agent.hook",
               "ok=0 action=%s", attached ? "failAttach" : "continueWithoutHook");
        if (attached) {
            return SS_RC_ENABLE_HOOK;
        }
        return SS_RC_OK; /* OnLoad 返回非 0 会终止 VM，探针版绝不这么做 */
    }

    /* 8) live 阶段立即做 M0 验收动作；OnLoad 模式等 VMInit */
    if (attached) {
        ss_log(SS_LEVEL_INFO, "agent.attach.ready", "ok=1 action=runPostInit");
        ss_run_post_init();
    } else {
        ss_log(SS_LEVEL_INFO, "agent.onload.ready", "ok=1 action=waitVMInit");
    }

    (void)phase;
    return SS_RC_OK;
}

/* ---- 导出入口 ------------------------------------------------------------ */

/*
 * Windows 导出说明：jni_md.h 里 JNIEXPORT = __declspec(dllexport)，所以下面四个函数
 * 在 Windows DLL 里是显式导出；CMake 侧额外开了 WINDOWS_EXPORT_ALL_SYMBOLS 双保险。
 * JVMTI 动态加载路径真正必需的是 Agent_OnAttach / Agent_OnLoad。
 */
JNIEXPORT jint JNICALL Agent_OnLoad(JavaVM *vm, char *options, void *reserved)
{
    (void)reserved;
    return ss_agent_init(vm, options, 0);
}

JNIEXPORT jint JNICALL Agent_OnAttach(JavaVM *vm, char *options, void *reserved)
{
    (void)reserved;
    return ss_agent_init(vm, options, 1);
}

/*
 * JNI_OnLoad 不是 JVMTI 加载路径（-agentpath / Attach loadAgentPath）的必需符号，
 * 但提供空实现有两个好处：
 *   1) 某些启动器/校验工具会检查动态库里是否存在 JNI 入口，缺失会误报；
 *   2) 若有人误用 System.load/LoadLibrary 加载本库，JVM 能找到标准入口而不报错。
 * 本库不注册任何 JNI native 方法，所以直接返回 JNI 版本即可。
 */
JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM *vm, void *reserved)
{
    (void)vm;
    (void)reserved;
    return JNI_VERSION_1_6;
}

JNIEXPORT void JNICALL Agent_OnUnload(JavaVM *vm)
{
    (void)vm;
    ss_log(SS_LEVEL_INFO, "agent.unload",
           "hookCallbacks=%lld patched=%lld rejects=%lld dumpFiles=%lld dumpFailures=%lld",
           g_ss.hook_callbacks, g_ss.hook_patched, g_ss.hook_rejects,
           g_ss.dump_files, g_ss.dump_failures);
    /* ⑩ attachguard：卸载时把 inline hook 的目标函数前 8 字节原子写回。
     * 不调用 MinHook 的"禁用/删除 hook"两个 API：它们会暂停其它线程，删除还会释放
     * trampoline，让 in-flight 的附加调用跳进已释放内存。 */
    ss_attachguard_disarm("agent-unload");
    ss_guardhooks_disarm("agent-unload");
    /* M-E-b/M-E-c：卸载时汇总不变量检测/恢复计数（线程未启动则什么都不记），
     * 并尽量释放基线对象全局引用（拿不到 JNIEnv 时交给进程退出回收）。 */
    ss_invariant_done();
    ss_invariant_free();
    ss_fieldwatch_done();
    ss_ticktrigger_done();
    ss_deathtrap_done();
    ss_policy_done();
    ss_ctrl_done();
    ss_nativecmd_done();
    ss_seatguard_done();
    ss_heartbeat_done();
    ss_patch_free(g_ss_patches, g_ss_patch_count);
    g_ss_patch_count = 0;
    ss_baseline_free();
    ss_log_close();
}
