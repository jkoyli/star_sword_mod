/*
 * ss_verify.c — M-E：周期完整性检测（GetBytecodes 方法字节码指纹）+ 自动恢复
 *
 * 线程模型与 ss_check / ss_watchdog / ss_jniops 一致：RunAgentThread 创建独立 agent
 * 线程，周期睡眠（不持任何 RawMonitor），到点后做一次扫描。区别是本模块只对
 * **baselineDir 声明的类**做检测，比对的是"首次探测捕获的方法字节码聚合指纹"，
 * 检测到 drift 且 restore=1 时调用 RetransformClasses，由 ss_hook.c 用基线整类字节
 * 顶回（恢复动作本身不在本线程里做，符合"hook 只做替换、线程做重活"的分工）。
 *
 * 为什么检测用 GetBytecodes 而不是整类字节 SHA：
 *  - HotSpot 的 retransform 回读字节会被 JVM 重新构造常量池（仓库 M2 实测跨进程不稳定），
 *    直接比整类字节 SHA 会把"合法重构"误判成 drift；
 *  - GetBytecodes 返回方法 Code 属性的字节码数组，同一进程内对同一类定义稳定，
 *    而对 retransform/redefine 造成的方法体改动敏感 ⇒ 既能检测运行期篡改又不误报。
 *  - 局限：只覆盖方法体（Code 属性）变化；字段/注解/常量池层面的篡改不在本闭环内
 *    （见 PROTOCOL §4.8）。
 *
 * 安全约定：
 *  - 单类失败只记日志并继续下一个；所有 JVMTI 错误都检查，绝不崩 JVM；
 *  - verify=0（默认）不创建线程，不改变旧行为；
 *  - VM 退出（shutting_down）时线程静默退出，不再调用 JVMTI / 写日志。
 */
#include "ss_verify.h"
#include "ss_baseline.h"
#include "ss_log.h"
#include "ss_patch.h"
#include "ss_util.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* 方法指纹临时表：只被唯一的 verify agent 线程使用，静态分配避免周期 malloc。 */
static char s_method_sha[SS_VERIFY_MAX_METHODS][SS_SHA256_HEX_SIZE];
static char s_agg[SS_VERIFY_MAX_METHODS * SS_SHA256_HEX_SIZE];

/* 本 tick 已命中的基线条目（用于统计 missing）；只被 verify 线程读写。 */
static unsigned char s_seen[SS_MAX_BASELINE_ENTRIES];

static JNIEnv *ss_vf_get_env(void)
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

/* RunAgentThread 要求 thread 参数是新建的 java.lang.Thread 实例（JDK17 实测）。 */
static jthread ss_vf_new_thread_obj(JNIEnv *env)
{
    jclass thread_class = NULL;
    jmethodID ctor = NULL;
    jthread thread = NULL;

    if (env == NULL) {
        return NULL;
    }
    thread_class = (*env)->FindClass(env, "java/lang/Thread");
    if (thread_class == NULL) {
        (void)(*env)->ExceptionClear(env);
        return NULL;
    }
    ctor = (*env)->GetMethodID(env, thread_class, "<init>", "()V");
    if (ctor == NULL) {
        (void)(*env)->ExceptionClear(env);
        return NULL;
    }
    thread = (jthread)(*env)->NewObject(env, thread_class, ctor);
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
        thread = NULL;
    }
    return thread;
}

static const char *ss_vf_error_name(jvmtiEnv *jvmti_env, jvmtiError err)
{
    static char buf[128];
    char *name = NULL;

    if (jvmti_env != NULL
        && (*jvmti_env)->GetErrorName(jvmti_env, err, &name) == JVMTI_ERROR_NONE
        && name != NULL) {
        ss_strlcpy(buf, name, sizeof(buf));
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)name);
    } else {
        snprintf(buf, sizeof(buf), "JVMTI_ERROR_%d", (int)err);
    }
    return buf;
}

static int ss_vf_qsort_cmp(const void *a, const void *b)
{
    return strcmp((const char *)a, (const char *)b);
}

/*
 * 计算一个类的方法字节码多重集指纹：
 *   per_method = SHA-256( name + ':' + desc + ':' + SHA-256(bytecodes) )
 *   class      = SHA-256( 排序后的 per_method 十六进制串拼接 )
 * 排序保证与 GetClassMethods 的返回顺序无关（retransform 后方法数组可能重排）。
 * 返回 0 = 成功；-1 = GetClassMethods 失败；-2 = 没有可回读字节码的方法。
 */
static int ss_vf_fingerprint(jvmtiEnv *jvmti_env, jclass klass,
                             char out[SS_SHA256_HEX_SIZE], int *methods_out)
{
    jint method_count = 0;
    jmethodID *methods = NULL;
    jvmtiError err;
    int limit = 0;
    int n = 0;
    jint i;

    *methods_out = 0;
    err = (*jvmti_env)->GetClassMethods(jvmti_env, klass, &method_count, &methods);
    if (err != JVMTI_ERROR_NONE || methods == NULL) {
        if (methods != NULL) {
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)methods);
        }
        return -1;
    }
    limit = (method_count > SS_VERIFY_MAX_METHODS) ? SS_VERIFY_MAX_METHODS : (int)method_count;
    for (i = 0; i < limit; i++) {
        char *m_name = NULL;
        char *m_sig = NULL;
        jint bytecode_count = 0;
        unsigned char *bytecodes = NULL;
        char bc_sha[SS_SHA256_HEX_SIZE];
        char hdr[SS_MAX_CLASS_NAME * 2 + 8];

        err = (*jvmti_env)->GetMethodName(jvmti_env, methods[i], &m_name, &m_sig, NULL);
        if (err == JVMTI_ERROR_NONE && m_name != NULL && m_sig != NULL) {
            err = (*jvmti_env)->GetBytecodes(jvmti_env, methods[i], &bytecode_count, &bytecodes);
            if (err == JVMTI_ERROR_NONE && bytecodes != NULL && bytecode_count > 0) {
                ss_sha256_hex_of(bytecodes, (size_t)bytecode_count, bc_sha);
                snprintf(hdr, sizeof(hdr), "%s:%s:%s", m_name, m_sig, bc_sha);
                ss_sha256_hex_of(hdr, strlen(hdr), s_method_sha[n]);
                n++;
            }
        }
        if (bytecodes != NULL) {
            (void)(*jvmti_env)->Deallocate(jvmti_env, bytecodes);
        }
        if (m_name != NULL) {
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_name);
        }
        if (m_sig != NULL) {
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_sig);
        }
    }
    (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)methods);

    if (n == 0) {
        return -2;
    }
    qsort(s_method_sha, (size_t)n, sizeof(s_method_sha[0]), ss_vf_qsort_cmp);
    {
        size_t off = 0;
        int k = 0;
        for (k = 0; k < n; k++) {
            memcpy(s_agg + off, s_method_sha[k], 64);
            off += 64;
        }
        ss_sha256_hex_of(s_agg, off, out);
    }
    *methods_out = n;
    return 0;
}

/*
 * 恢复一个 drift 类：置 restore_pending -> RetransformClasses -> hook 用基线整类字节替换。
 * 结果只通过日志体现（不返回值）；失败计入 verify_restore_failures，不中断 tick。
 */
static void ss_vf_restore(jvmtiEnv *jvmti_env, jclass klass, ss_baseline_entry *entry,
                          int methods, const char *actual_sha12)
{
    jboolean modifiable = JNI_FALSE;
    jvmtiError err = JVMTI_ERROR_NONE;
    long long applied_before = 0;
    long long applied_after = 0;
    long long t0 = 0;
    long long elapsed = 0;

    if (!g_ss.caps_retransform) {
        (void)ss_atomic_inc64(&g_ss.verify_restore_failures);
        ss_log(SS_LEVEL_WARN, "restore.fail", "name=%s reason=noRetransformCapability",
               entry->name_dot);
        return;
    }
    err = (*jvmti_env)->IsModifiableClass(jvmti_env, klass, &modifiable);
    if (err != JVMTI_ERROR_NONE || modifiable != JNI_TRUE) {
        (void)ss_atomic_inc64(&g_ss.verify_restore_failures);
        ss_log(SS_LEVEL_WARN, "restore.fail", "name=%s reason=notModifiable err=%d errName=%s",
               entry->name_dot, (int)err, ss_vf_error_name(jvmti_env, err));
        return;
    }

    applied_before = entry->restore_count;
    entry->restore_pending = 1;
    ss_log(SS_LEVEL_INFO, "restore.start",
           "name=%s reason=verifyDrift expectedSha12=%.12s actualSha12=%s methods=%d",
           entry->name_dot, entry->capture_sha, actual_sha12, methods);
    t0 = ss_now_ms();
    {
        jclass target = klass;
        err = (*jvmti_env)->RetransformClasses(jvmti_env, 1, &target);
    }
    entry->restore_pending = 0;
    applied_after = entry->restore_count;
    elapsed = ss_now_ms() - t0;

    if (err != JVMTI_ERROR_NONE) {
        (void)ss_atomic_inc64(&g_ss.verify_restore_failures);
        ss_log(SS_LEVEL_WARN, "restore.fail",
               "name=%s reason=retransformFailed err=%d errName=%s elapsedMs=%lld",
               entry->name_dot, (int)err, ss_vf_error_name(jvmti_env, err), elapsed);
        return;
    }
    if (applied_after == applied_before) {
        (void)ss_atomic_inc64(&g_ss.verify_restore_failures);
        ss_log(SS_LEVEL_WARN, "restore.fail",
               "name=%s reason=hookNotApplied baselineLen=%ld elapsedMs=%lld",
               entry->name_dot, (long)entry->bytes_len, elapsed);
        return;
    }
    (void)ss_atomic_inc64(&g_ss.verify_restores);
    ss_log(SS_LEVEL_INFO, "restore.done",
           "name=%s ok=1 applied=%lld baselineLen=%ld baselineSha12=%.12s elapsedMs=%lld",
           entry->name_dot, applied_after, (long)entry->bytes_len,
           entry->expected_sha, elapsed);
}

/* 探测一个基线条目对应的已加载类；各计数通过出参回传（线程私有）。 */
static void ss_vf_probe(jvmtiEnv *jvmti_env, jclass klass, ss_baseline_entry *entry,
                        int *ok, int *drift, int *errors, int *restores, int *skipped_patch)
{
    char actual[SS_SHA256_HEX_SIZE];
    int methods = 0;
    int rc = 0;

    /* 补丁类由 patch.reapply 负责：基线与补丁对同一类同时生效时优先补丁，避免互顶。 */
    if (ss_patch_find(g_ss_patches, g_ss_patch_count, entry->name_slash) != NULL) {
        (*skipped_patch)++;
        ss_log(SS_LEVEL_DEBUG, "verify.skip", "name=%s reason=patchManaged", entry->name_dot);
        return;
    }

    rc = ss_vf_fingerprint(jvmti_env, klass, actual, &methods);
    if (rc == -1) {
        (*errors)++;
        (void)ss_atomic_inc64(&g_ss.verify_errors);
        ss_log(SS_LEVEL_WARN, "verify.error", "name=%s reason=getClassMethodsFailed",
               entry->name_dot);
        return;
    }
    if (rc == -2) {
        (*errors)++;
        (void)ss_atomic_inc64(&g_ss.verify_errors);
        ss_log(SS_LEVEL_DEBUG, "verify.error", "name=%s reason=noCodeMethods", entry->name_dot);
        return;
    }

    (void)ss_atomic_inc64(&entry->probe_count);
    (void)ss_atomic_inc64(&g_ss.verify_probes);

    if (!entry->captured) {
        ss_strlcpy(entry->capture_sha, actual, sizeof(entry->capture_sha));
        entry->captured = 1;
        ss_log(SS_LEVEL_INFO, "verify.capture",
               "name=%s methods=%d sha12=%.12s baselineLen=%ld", entry->name_dot, methods,
               entry->capture_sha, (long)entry->bytes_len);
        return;
    }

    if (strcmp(actual, entry->capture_sha) == 0) {
        (*ok)++;
        return;
    }

    (*drift)++;
    (void)ss_atomic_inc64(&g_ss.verify_drifts);
    (void)ss_atomic_inc64(&entry->drift_count);
    {
        long long dc = entry->drift_count;
        if (dc <= 10 || (dc % 100) == 0) {
            ss_log(SS_LEVEL_WARN, "verify.drift",
                   "name=%s methods=%d expectedSha12=%.12s actualSha12=%.12s driftCount=%lld",
                   entry->name_dot, methods, entry->capture_sha, actual, dc);
        }
    }

    if (g_ss_opts.restore) {
        ss_vf_restore(jvmti_env, klass, entry, methods, actual);
        (*restores)++;
    }
}

/* 一次 verify tick：枚举已加载类，只处理 baselineDir 声明的类。 */
static void ss_vf_tick(jvmtiEnv *jvmti_env, JNIEnv *env)
{
    jint total = 0;
    jclass *classes = NULL;
    jvmtiError err = JVMTI_ERROR_NONE;
    int frame_pushed = 0;
    long long tick = 0;
    long long t0 = 0;
    long long elapsed = 0;
    int checked = 0;
    int ok = 0;
    int drift = 0;
    int errors = 0;
    int restores = 0;
    int skipped_patch = 0;
    int missing = 0;
    jint c = 0;

    tick = ss_atomic_inc64(&g_ss.verify_ticks);
    t0 = ss_now_ms();
    memset(s_seen, 0, sizeof(s_seen));

    if (env != NULL && (*env)->PushLocalFrame(env, 64) == 0) {
        frame_pushed = 1;
    }
    err = (*jvmti_env)->GetLoadedClasses(jvmti_env, &total, &classes);
    if (err != JVMTI_ERROR_NONE || classes == NULL) {
        ss_log(SS_LEVEL_WARN, "verify.error",
               "tick=%lld step=GetLoadedClasses err=%d errName=%s",
               tick, (int)err, ss_vf_error_name(jvmti_env, err));
        if (frame_pushed) {
            (void)(*env)->PopLocalFrame(env, NULL);
        }
        return;
    }

    for (c = 0; c < total; c++) {
        char *sig = NULL;
        char slash[SS_MAX_CLASS_NAME];
        ss_baseline_entry *entry = NULL;
        size_t sig_len = 0;

        if (g_ss.shutting_down) {
            break;
        }
        if ((*jvmti_env)->GetClassSignature(jvmti_env, classes[c], &sig, NULL)
            != JVMTI_ERROR_NONE || sig == NULL) {
            continue;
        }
        slash[0] = '\0';
        sig_len = strlen(sig);
        /* 只关心普通类签名 "L<internalName>;" */
        if (sig_len >= 3 && sig[0] == 'L' && sig[sig_len - 1] == ';') {
            size_t n = 0;
            size_t cap = sizeof(slash) - 1;
            for (n = 0; n < sig_len - 2 && n < cap; n++) {
                slash[n] = sig[n + 1];
            }
            slash[n] = '\0';
        }
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)sig);
        if (slash[0] == '\0') {
            continue;
        }
        entry = ss_baseline_find(slash);
        if (entry == NULL) {
            continue;
        }
        {
            int idx = (int)(entry - &g_ss_baseline[0]);
            if (idx >= 0 && idx < SS_MAX_BASELINE_ENTRIES) {
                s_seen[idx] = 1;
            }
        }
        checked++;
        entry->missing_logged = 0;
        ss_vf_probe(jvmti_env, classes[c], entry, &ok, &drift, &errors, &restores,
                    &skipped_patch);
    }

    (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)classes);
    if (frame_pushed) {
        (void)(*env)->PopLocalFrame(env, NULL);
    }

    /* 未加载的基线条目：只记一次 DEBUG（类还没加载是常态，不刷屏） */
    {
        int i = 0;
        for (i = 0; i < g_ss_baseline_count && i < SS_MAX_BASELINE_ENTRIES; i++) {
            if (!g_ss_baseline[i].usable || s_seen[i]) {
                continue;
            }
            missing++;
            if (!g_ss_baseline[i].missing_logged) {
                g_ss_baseline[i].missing_logged = 1;
                ss_log(SS_LEVEL_DEBUG, "verify.error",
                       "name=%s reason=notLoaded action=retryNextTick", g_ss_baseline[i].name_dot);
            }
        }
    }

    if (g_ss.shutting_down) {
        return; /* VM 正在退出：dead phase 不再写日志 */
    }
    elapsed = ss_now_ms() - t0;
    if (tick == 1 || drift > 0 || restores > 0) {
        ss_log(SS_LEVEL_INFO, "verify.tick",
               "tick=%lld intervalMs=%d targets=%d checked=%d ok=%d drift=%d errors=%d "
               "restores=%d missing=%d skippedPatch=%d elapsedMs=%lld loadedTotal=%d",
               tick, g_ss_opts.verify_ms, g_ss_baseline_count, checked, ok, drift, errors,
               restores, missing, skipped_patch, elapsed, (int)total);
    } else {
        ss_log(SS_LEVEL_DEBUG, "verify.tick",
               "tick=%lld intervalMs=%d targets=%d checked=%d ok=%d drift=%d errors=%d "
               "restores=%d missing=%d skippedPatch=%d elapsedMs=%lld loadedTotal=%d",
               tick, g_ss_opts.verify_ms, g_ss_baseline_count, checked, ok, drift, errors,
               restores, missing, skipped_patch, elapsed, (int)total);
    }
}

static void JNICALL ss_vf_thread(jvmtiEnv *jvmti_env, JNIEnv *env, void *arg)
{
    (void)arg;

    while (!g_ss.shutting_down) {
        ss_sleep_ms((unsigned int)g_ss_opts.verify_ms);
        if (g_ss.shutting_down) {
            break;
        }
        ss_vf_tick(jvmti_env, env);
    }
}

int ss_verify_start(jvmtiEnv *jvmti_env)
{
    JNIEnv *env = NULL;
    jthread thread_obj = NULL;
    jvmtiError err = JVMTI_ERROR_NONE;

    if (g_ss_opts.verify_ms <= 0) {
        ss_log(SS_LEVEL_DEBUG, "verify.disabled", "reason=notConfigured");
        return 0;
    }
    if (g_ss_opts.baseline_dir[0] == '\0' || g_ss_baseline_count <= 0) {
        ss_log(SS_LEVEL_WARN, "verify.disabled", "reason=noBaselineEntries");
        return -1;
    }
    if (!g_ss.caps_bytecodes) {
        ss_log(SS_LEVEL_WARN, "verify.disabled", "reason=noGetBytecodesCapability");
        return -1;
    }
    if (jvmti_env == NULL) {
        ss_log(SS_LEVEL_WARN, "verify.disabled", "reason=noJvmtiEnv");
        return -1;
    }
    if (g_ss.verify_thread_started) {
        return 0;
    }
    g_ss.verify_thread_started = 1;

    env = ss_vf_get_env();
    thread_obj = ss_vf_new_thread_obj(env);
    if (thread_obj == NULL) {
        g_ss.verify_thread_started = 0;
        ss_log(SS_LEVEL_WARN, "verify.disabled", "reason=newThreadObjectFailed");
        return -1;
    }

    ss_log(SS_LEVEL_INFO, "verify.start",
           "intervalMs=%d baselines=%d restore=%d maxMethods=%d mode=RunAgentThread",
           g_ss_opts.verify_ms, g_ss_baseline_count, g_ss_opts.restore,
           SS_VERIFY_MAX_METHODS);

    err = (*jvmti_env)->RunAgentThread(jvmti_env, thread_obj, ss_vf_thread, NULL,
                                       JVMTI_THREAD_NORM_PRIORITY);
    if (err != JVMTI_ERROR_NONE) {
        g_ss.verify_thread_started = 0;
        ss_log(SS_LEVEL_WARN, "verify.disabled",
               "reason=runAgentThreadFailed err=%d errName=%s",
               (int)err, ss_vf_error_name(jvmti_env, err));
        return -1;
    }
    return 0;
}
