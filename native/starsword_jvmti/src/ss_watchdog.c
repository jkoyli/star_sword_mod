/*
 * ss_watchdog.c — M5：常驻 hook 防覆盖（watchdog）实现
 *
 * 线程模型与 ss_check / ss_jniops 一致：RunAgentThread 创建独立 agent 线程，
 * 周期睡眠（不持任何 RawMonitor），到点后：
 *   GetLoadedClasses -> 对每个"曾成功应用补丁"的 manifest 条目查类 ->
 *   IsModifiableClass -> RetransformClasses。
 * retransform 会再次进入 ClassFileLoadHook；hook 命中"已补丁"条目时直接回放缓存补丁字节
 * （记 `patch.reapply`），因此对手的覆盖会被立刻顶回去。
 *
 * 安全约定：
 *  - 只在 agent 线程里调 RetransformClasses（JVMTI 禁止在 ClassFileLoadHook 内重入）；
 *  - 单类失败只记 WARN 并继续下一个；全部异常被捕获，绝不崩 JVM；
 *  - watchdog=0（默认）不创建线程，不改变旧行为。
 */
#include "ss_watchdog.h"
#include "ss_jvmti.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdio.h>
#include <string.h>

static int s_total_retransformed = 0;
static int s_total_failed = 0;

/* 本线程实际要做的两件事；由 ss_watchdog_start 决定（tablewatch 复用同一线程）。 */
static volatile int s_wd_active = 0;
static volatile int s_tw_active = 0;

static JNIEnv *ss_wd_get_env(void)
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

/* RunAgentThread 要求 thread 参数是新建的 java.lang.Thread 实例 */
static jthread ss_wd_new_thread_obj(JNIEnv *env)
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

/* 当前已加载类里按斜杠内部名查 jclass；找不到返回 NULL */
static jclass ss_wd_find_class(jvmtiEnv *jvmti_env, jint total, jclass *classes,
                              const char *name_slash)
{
    jint i = 0;
    char want[SS_MAX_CLASS_NAME + 8];

    snprintf(want, sizeof(want), "L%s;", name_slash);
    for (i = 0; i < total; i++) {
        char *sig = NULL;

        if ((*jvmti_env)->GetClassSignature(jvmti_env, classes[i], &sig, NULL)
            != JVMTI_ERROR_NONE || sig == NULL) {
            continue;
        }
        if (strcmp(sig, want) == 0) {
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)sig);
            return classes[i];
        }
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)sig);
    }
    return NULL;
}

/* 一个 watchdog 周期：对已补丁且已加载的类做一次 RetransformClasses。 */
static void ss_watchdog_tick(jvmtiEnv *jvmti_env, JNIEnv *env)
{
    jint total = 0;
    jclass *classes = NULL;
    jvmtiError err = JVMTI_ERROR_NONE;
    long long tick = 0;
    long long reapplies_before = 0;
    int frame_pushed = 0;
    int targets = 0;
    int retransformed = 0;
    int failed = 0;
    int i = 0;

    tick = ss_atomic_inc64(&g_ss.watchdog_ticks);
    reapplies_before = g_ss.watchdog_reapplies;
    if (env != NULL && (*env)->PushLocalFrame(env, 32) == 0) {
        frame_pushed = 1;
    }
    err = (*jvmti_env)->GetLoadedClasses(jvmti_env, &total, &classes);
    if (err != JVMTI_ERROR_NONE || classes == NULL) {
        ss_log(SS_LEVEL_WARN, "watchdog.skip",
               "name=- reason=GetLoadedClasses err=%d", (int)err);
        if (frame_pushed) {
            (void)(*env)->PopLocalFrame(env, NULL);
        }
        return;
    }

    for (i = 0; i < g_ss_patch_count && i < SS_MAX_PATCH_ENTRIES; i++) {
        ss_patch_entry *entry = &g_ss_patches[i];
        jclass klass = NULL;
        jboolean modifiable = JNI_FALSE;

        if (g_ss.shutting_down) {
            break;
        }
        if (!entry->usable || !entry->applied) {
            continue;
        }
        targets++;
        klass = ss_wd_find_class(jvmti_env, total, classes, entry->name_slash);
        if (klass == NULL) {
            ss_log(SS_LEVEL_DEBUG, "watchdog.skip", "name=%s reason=notFound", entry->name_dot);
            continue;
        }
        if ((*jvmti_env)->IsModifiableClass(jvmti_env, klass, &modifiable)
            != JVMTI_ERROR_NONE || modifiable != JNI_TRUE) {
            ss_log(SS_LEVEL_DEBUG, "watchdog.skip",
                   "name=%s reason=notModifiable", entry->name_dot);
            continue;
        }
        err = (*jvmti_env)->RetransformClasses(jvmti_env, 1, &klass);
        if (err == JVMTI_ERROR_NONE) {
            retransformed++;
            s_total_retransformed++;
            (void)ss_atomic_inc64(&g_ss.watchdog_retransforms);
        } else {
            failed++;
            s_total_failed++;
            (void)ss_atomic_inc64(&g_ss.watchdog_failures);
            ss_log(SS_LEVEL_WARN, "watchdog.skip",
                   "name=%s reason=retransformFailed err=%d", entry->name_dot, (int)err);
        }
    }
    (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)classes);
    if (frame_pushed) {
        (void)(*env)->PopLocalFrame(env, NULL);
    }

    /* 首 tick 与"本 tick 真的发生了回放（说明有类被顶回补丁值）"记 INFO，其余降 DEBUG，避免长跑刷屏 */
    if (tick == 1 || g_ss.watchdog_reapplies != reapplies_before) {
        ss_log(SS_LEVEL_INFO, "watchdog.tick",
               "tick=%lld targets=%d retransformed=%d failed=%d",
               tick, targets, retransformed, failed);
    } else {
        ss_log(SS_LEVEL_DEBUG, "watchdog.tick",
               "tick=%lld targets=%d retransformed=%d failed=%d",
               tick, targets, retransformed, failed);
    }
}

static void JNICALL ss_watchdog_thread(jvmtiEnv *jvmti_env, JNIEnv *env, void *arg)
{
    long long next_wd = 0;
    long long next_tw = 0;
    long long now = 0;

    (void)arg;

    now = ss_now_ms();
    if (s_wd_active) {
        next_wd = now + (long long)g_ss_opts.watchdog_ms;
    }
    if (s_tw_active) {
        next_tw = now + (long long)g_ss_opts.tablewatch_ms;
    }

    while (!g_ss.shutting_down) {
        long long target = 0;
        long long wait = 0;

        now = ss_now_ms();
        if (s_wd_active && s_tw_active) {
            target = (next_wd < next_tw) ? next_wd : next_tw;
        } else if (s_wd_active) {
            target = next_wd;
        } else if (s_tw_active) {
            target = next_tw;
        } else {
            break;
        }
        wait = target - now;
        if (wait > 0) {
            /* 分片睡眠：VM 退出时最多等 100ms；不持任何 RawMonitor。 */
            ss_sleep_ms((unsigned int)((wait > 100) ? 100 : wait));
            continue;
        }

        now = ss_now_ms();
        if (s_tw_active && now >= next_tw) {
            /* 只读比对：只记 jvmti.table.changed / restored，绝不改表。 */
            ss_jvmti_tablewatch_check(jvmti_env);
            next_tw = now + (long long)g_ss_opts.tablewatch_ms;
        }
        if (s_wd_active && now >= next_wd) {
            ss_watchdog_tick(jvmti_env, env);
            next_wd = now + (long long)g_ss_opts.watchdog_ms;
        }
    }
    if (!g_ss.shutting_down && s_wd_active) {
        ss_log(SS_LEVEL_INFO, "watchdog.done",
               "ticks=%lld retransformed=%lld failed=%lld",
               g_ss.watchdog_ticks, g_ss.watchdog_retransforms, g_ss.watchdog_failures);
    }
}

int ss_watchdog_start(jvmtiEnv *jvmti_env)
{
    JNIEnv *env = NULL;
    jthread thread_obj = NULL;
    jvmtiError err = JVMTI_ERROR_NONE;
    int wd_active = 0;
    int tw_active = 0;

    wd_active = (g_ss_opts.watchdog_ms > 0) ? 1 : 0;
    tw_active = (g_ss_opts.tablewatch_ms > 0) ? 1 : 0;

    if (!wd_active && !tw_active) {
        ss_log(SS_LEVEL_DEBUG, "watchdog.disabled", "reason=notConfigured");
        return 0;
    }
    if (wd_active && g_ss_patch_count <= 0) {
        if (!tw_active) {
            ss_log(SS_LEVEL_WARN, "watchdog.disabled", "reason=noPatchEntries");
            return -1;
        }
        ss_log(SS_LEVEL_WARN, "watchdog.disabled",
               "reason=noPatchEntries action=tablewatchOnly");
        wd_active = 0;
    }
    if (wd_active && !g_ss.caps_retransform) {
        if (!tw_active) {
            ss_log(SS_LEVEL_WARN, "watchdog.disabled", "reason=noRetransformCapability");
            return -1;
        }
        ss_log(SS_LEVEL_WARN, "watchdog.disabled",
               "reason=noRetransformCapability action=tablewatchOnly");
        wd_active = 0;
    }
    if (tw_active && !ss_jvmti_snapshot_active()) {
        /* 没有快照就没有比对基准；不自动重建快照（会掩盖持续篡改）。 */
        ss_log(SS_LEVEL_WARN, "jvmti.tablewatch.disabled",
               "reason=noSnapshot action=skip");
        tw_active = 0;
    }
    if (!wd_active && !tw_active) {
        return -1;
    }
    if (jvmti_env == NULL) {
        ss_log(SS_LEVEL_WARN, "watchdog.disabled", "reason=noJvmtiEnv");
        return -1;
    }
    if (g_ss.watchdog_thread_started) {
        return 0;
    }
    g_ss.watchdog_thread_started = 1;
    s_wd_active = wd_active;
    s_tw_active = tw_active;

    env = ss_wd_get_env();
    thread_obj = ss_wd_new_thread_obj(env);
    if (thread_obj == NULL) {
        g_ss.watchdog_thread_started = 0;
        s_wd_active = 0;
        s_tw_active = 0;
        ss_log(SS_LEVEL_WARN, "watchdog.disabled", "reason=newThreadObjectFailed");
        return -1;
    }

    if (wd_active) {
        ss_log(SS_LEVEL_INFO, "watchdog.start", "intervalMs=%d entries=%d mode=RunAgentThread",
               g_ss_opts.watchdog_ms, g_ss_patch_count);
    }
    if (tw_active) {
        ss_log(SS_LEVEL_INFO, "jvmti.tablewatch.start",
               "intervalMs=%d slots=%d", g_ss_opts.tablewatch_ms, ss_jvmti_slot_count());
    }

    err = (*jvmti_env)->RunAgentThread(jvmti_env, thread_obj, ss_watchdog_thread, NULL,
                                      JVMTI_THREAD_NORM_PRIORITY);
    if (err != JVMTI_ERROR_NONE) {
        g_ss.watchdog_thread_started = 0;
        s_wd_active = 0;
        s_tw_active = 0;
        ss_log(SS_LEVEL_WARN, "watchdog.disabled",
               "reason=runAgentThreadFailed err=%d", (int)err);
        return -1;
    }
    return 0;
}
