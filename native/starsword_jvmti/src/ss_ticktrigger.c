/*
 * ss_ticktrigger.c — E6：冗余触发（MethodEntry -> JNI 调 Java patrol）实现
 *
 * 线程模型：RunAgentThread 起一条解析/守候线程（周期 200ms 重试解析 target/bridge/线程名），
 * 解析成功后对该线程开启 METHOD_ENTRY，然后本线程继续睡眠守候到 VM 退出（只做汇总日志）。
 * MethodEntry 回调发生在目标线程（服务端线程）上，只做 ID 比较 + 一次 Java 静态调用。
 */
#include "ss_ticktrigger.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdio.h>
#include <string.h>

/* ---- 状态 ---------------------------------------------------------------- */

static char s_class_dot[SS_MAX_CLASS_NAME];
static char s_class_slash[SS_MAX_CLASS_NAME];
static char s_method_name[SS_TICKTRIGGER_SPEC_LEN];
static char s_bridge_class_dot[SS_MAX_CLASS_NAME];
static char s_bridge_class_slash[SS_MAX_CLASS_NAME];
static char s_bridge_method[SS_TICKTRIGGER_SPEC_LEN];

static jmethodID s_target_method;       /* 解析成功后缓存（jmethodID 在类存活期内稳定） */
static jclass s_bridge_class;           /* 全局引用 */
static jmethodID s_bridge_method_id;
static volatile int s_ready;            /* 1 = 已开启 METHOD_ENTRY */
static volatile int s_attempts;
static volatile int s_done_logged;
static volatile int s_in_callback;      /* 防重入（理论上不会重入，保守） */
static long long s_last_call_ms;

/* ---- 工具 ---------------------------------------------------------------- */

static JNIEnv *ss_tt_get_env(void)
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
static jthread ss_tt_new_thread_obj(JNIEnv *env)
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

/* 在已加载类里按斜杠内部名找 jclass（返回局部引用，仅在当前 JNI 帧有效）。 */
static jclass ss_tt_find_class(jvmtiEnv *jvmti_env, jint total, jclass *classes,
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

/* 解析 "a:b" 两段 spec；成功返回 1。 */
static int ss_tt_parse_spec(const char *spec, char *first, size_t first_size,
                            char *second, size_t second_size)
{
    const char *colon = NULL;
    size_t n = 0;

    if (spec == NULL || spec[0] == '\0') {
        return 0;
    }
    colon = strchr(spec, ':');
    if (colon == NULL) {
        return 0;
    }
    n = (size_t)(colon - spec);
    if (n == 0 || n >= first_size) {
        return 0;
    }
    memcpy(first, spec, n);
    first[n] = '\0';
    ss_strlcpy(second, colon + 1, second_size);
    return second[0] != '\0' ? 1 : 0;
}

/* 解析 target 方法（类内按方法名 + ()V 匹配）；成功返回 1。 */
static int ss_tt_resolve_target(jvmtiEnv *jvmti_env, JNIEnv *env, jint total, jclass *classes)
{
    jclass klass = NULL;
    jint count = 0;
    jmethodID *methods = NULL;
    jint i = 0;
    int found = 0;

    if (env == NULL) {
        return 0;
    }
    klass = ss_tt_find_class(jvmti_env, total, classes, s_class_slash);
    if (klass == NULL) {
        return 0;
    }
    if ((*jvmti_env)->GetClassMethods(jvmti_env, klass, &count, &methods) != JVMTI_ERROR_NONE) {
        return 0;
    }
    for (i = 0; i < count; i++) {
        char *name = NULL;
        char *sig = NULL;
        char *generic = NULL;

        if ((*jvmti_env)->GetMethodName(jvmti_env, methods[i], &name, &sig, &generic)
            != JVMTI_ERROR_NONE) {
            continue;
        }
        if (name != NULL && sig != NULL && strcmp(name, s_method_name) == 0
            && strcmp(sig, "()V") == 0) {
            s_target_method = methods[i];
            found = 1;
        }
        if (name != NULL) {
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)name);
        }
        if (sig != NULL) {
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)sig);
        }
        if (generic != NULL) {
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)generic);
        }
        if (found) {
            break;
        }
    }
    if (methods != NULL) {
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)methods);
    }
    return found;
}

/* 解析 bridge 静态方法 ()V；成功返回 1。 */
static int ss_tt_resolve_bridge(jvmtiEnv *jvmti_env, JNIEnv *env, jint total, jclass *classes)
{
    jclass klass = NULL;
    jmethodID mid = NULL;

    if (env == NULL || s_bridge_class != NULL) {
        return s_bridge_class != NULL && s_bridge_method_id != NULL;
    }
    klass = ss_tt_find_class(jvmti_env, total, classes, s_bridge_class_slash);
    if (klass == NULL) {
        return 0;
    }
    mid = (*env)->GetStaticMethodID(env, klass, s_bridge_method, "()V");
    if (mid == NULL) {
        (void)(*env)->ExceptionClear(env);
        return 0;
    }
    s_bridge_class = (jclass)(*env)->NewGlobalRef(env, klass);
    if (s_bridge_class == NULL) {
        (void)(*env)->ExceptionClear(env);
        return 0;
    }
    s_bridge_method_id = mid;
    return 1;
}

/* 按线程名找 jthread（返回局部引用，必须在同一次原生调用内使用；找不到返回 NULL）。 */
static jthread ss_tt_resolve_thread(jvmtiEnv *jvmti_env)
{
    jint total = 0;
    jthread *threads = NULL;
    jint i = 0;
    jthread found = NULL;

    if ((*jvmti_env)->GetAllThreads(jvmti_env, &total, &threads) != JVMTI_ERROR_NONE) {
        return NULL;
    }
    for (i = 0; i < total; i++) {
        jvmtiThreadInfo info;

        memset(&info, 0, sizeof(info));
        if ((*jvmti_env)->GetThreadInfo(jvmti_env, threads[i], &info) != JVMTI_ERROR_NONE) {
            continue;
        }
        if (info.name != NULL && strcmp(info.name, g_ss_opts.tick_thread) == 0) {
            found = threads[i];
        }
        if (info.name != NULL) {
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)info.name);
        }
        if (found != NULL) {
            break;
        }
    }
    if (threads != NULL) {
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)threads);
    }
    return found;
}

/* ---- MethodEntry 回调 ---------------------------------------------------- */

static void JNICALL ss_cb_method_entry(jvmtiEnv *jvmti_env, JNIEnv *env, jthread thread,
                                       jmethodID method)
{
    long long now;
    int throttle_ms;

    (void)jvmti_env;
    (void)thread;

    if (!s_ready || g_ss.shutting_down || method != s_target_method || env == NULL) {
        return;
    }
    if (s_in_callback) {
        return;
    }
    now = ss_now_ms();
    throttle_ms = g_ss_opts.tick_ms;
    if (throttle_ms > 0 && now - s_last_call_ms < throttle_ms) {
        return;
    }
    s_last_call_ms = now;
    ss_atomic_inc64(&g_ss.ticktrigger_events);
    s_in_callback = 1;
    (*env)->CallStaticVoidMethod(env, s_bridge_class, s_bridge_method_id);
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
        ss_atomic_inc64(&g_ss.ticktrigger_errors);
    } else {
        long long calls = ss_atomic_inc64(&g_ss.ticktrigger_calls);

        if ((calls % 1000) == 1) {
            ss_log(SS_LEVEL_DEBUG, "ticktrigger.call",
                   "count=%lld method=%s", calls, s_method_name);
        }
    }
    s_in_callback = 0;
}

void ss_ticktrigger_install_callback(jvmtiEventCallbacks *callbacks)
{
    if (callbacks != NULL) {
        callbacks->MethodEntry = ss_cb_method_entry;
    }
}

/* ---- 解析/守候线程 ------------------------------------------------------- */

static int ss_tt_try_enable(jvmtiEnv *jvmti_env)
{
    jint total = 0;
    jclass *classes = NULL;
    JNIEnv *env = ss_tt_get_env();
    int target_ok = 0;
    int bridge_ok = 0;
    int thread_ok = 0;
    jthread target_thread = NULL;
    jvmtiError err;

    if (env == NULL) {
        return 0;
    }
    if ((*jvmti_env)->GetLoadedClasses(jvmti_env, &total, &classes) != JVMTI_ERROR_NONE) {
        return 0;
    }
    if (s_target_method == NULL) {
        target_ok = ss_tt_resolve_target(jvmti_env, env, total, classes);
    } else {
        target_ok = 1;
    }
    bridge_ok = ss_tt_resolve_bridge(jvmti_env, env, total, classes);
    (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)classes);
    target_thread = ss_tt_resolve_thread(jvmti_env);
    thread_ok = target_thread != NULL;
    s_attempts++;
    if (!(target_ok && bridge_ok && thread_ok)) {
        if (s_attempts <= 5) {
            ss_log(SS_LEVEL_INFO, "ticktrigger.wait",
                   "attempt=%d target=%d bridge=%d thread=%d method=%s threadName=%s",
                   s_attempts, target_ok, bridge_ok, thread_ok,
                   s_class_dot, g_ss_opts.tick_thread);
        }
        return 0;
    }
    err = (*jvmti_env)->SetEventNotificationMode(jvmti_env, JVMTI_ENABLE,
                                                 JVMTI_EVENT_METHOD_ENTRY, target_thread);
    if (err != JVMTI_ERROR_NONE) {
        ss_log(SS_LEVEL_WARN, "ticktrigger.disabled",
               "reason=enableEventFailed err=%d", (int)err);
        return -1;
    }
    s_ready = 1;
    ss_log(SS_LEVEL_INFO, "ticktrigger.watch",
           "class=%s method=%s threadName=%s bridge=%s bridgeMethod=%s throttleMs=%d ok=1",
           s_class_dot, s_method_name, g_ss_opts.tick_thread,
           s_bridge_class_dot, s_bridge_method, g_ss_opts.tick_ms);
    return 1;
}

static void JNICALL ss_tt_thread(jvmtiEnv *jvmti_env, JNIEnv *env, void *arg)
{
    (void)env;
    (void)arg;
    while (!g_ss.shutting_down) {
        if (!s_ready) {
            int rc = ss_tt_try_enable(jvmti_env);

            if (rc < 0) {
                return; /* 开启失败：不再重试（已 WARN） */
            }
        }
        ss_sleep_ms(200);
    }
    ss_ticktrigger_done();
}

/* ---- 启动/收尾 ----------------------------------------------------------- */

int ss_ticktrigger_start(jvmtiEnv *jvmti_env)
{
    JNIEnv *env = NULL;
    jthread thread = NULL;

    if (g_ss_opts.tick_method[0] == '\0') {
        ss_log(SS_LEVEL_DEBUG, "ticktrigger.disabled", "reason=notConfigured");
        return 0;
    }
    if (!g_ss.caps_method_entry) {
        ss_log(SS_LEVEL_WARN, "ticktrigger.disabled",
               "reason=noMethodEntryCapability action=degraded");
        return -1;
    }
    if (!ss_tt_parse_spec(g_ss_opts.tick_method, s_class_dot, sizeof(s_class_dot),
                          s_method_name, sizeof(s_method_name))) {
        ss_log(SS_LEVEL_WARN, "ticktrigger.disabled",
               "reason=badTickMethod spec=%s", g_ss_opts.tick_method);
        return -1;
    }
    if (!ss_tt_parse_spec(g_ss_opts.tick_bridge, s_bridge_class_dot, sizeof(s_bridge_class_dot),
                          s_bridge_method, sizeof(s_bridge_method))) {
        ss_log(SS_LEVEL_WARN, "ticktrigger.disabled",
               "reason=badTickBridge spec=%s", g_ss_opts.tick_bridge);
        return -1;
    }
    if (g_ss_opts.tick_thread[0] == '\0') {
        ss_log(SS_LEVEL_WARN, "ticktrigger.disabled", "reason=noTickThread");
        return -1;
    }
    ss_dots_to_slashes(s_class_dot, s_class_slash, sizeof(s_class_slash));
    ss_dots_to_slashes(s_bridge_class_dot, s_bridge_class_slash, sizeof(s_bridge_class_slash));

    ss_log(SS_LEVEL_INFO, "ticktrigger.start",
           "class=%s method=%s threadName=%s bridge=%s throttleMs=%d module=methodEntry",
           s_class_dot, s_method_name, g_ss_opts.tick_thread,
           s_bridge_class_dot, g_ss_opts.tick_ms);

    env = ss_tt_get_env();
    if (env == NULL) {
        ss_log(SS_LEVEL_WARN, "ticktrigger.disabled", "reason=noJniEnv");
        return -1;
    }
    thread = ss_tt_new_thread_obj(env);
    if (thread == NULL
        || (*jvmti_env)->RunAgentThread(jvmti_env, thread, &ss_tt_thread, NULL,
                                        JVMTI_THREAD_NORM_PRIORITY) != JVMTI_ERROR_NONE) {
        ss_log(SS_LEVEL_WARN, "ticktrigger.disabled", "reason=runAgentThreadFailed");
        return -1;
    }
    g_ss.ticktrigger_thread_started = 1;
    return 0;
}

void ss_ticktrigger_done(void)
{
    JNIEnv *env = NULL;

    if (g_ss_opts.tick_method[0] == '\0' || s_done_logged) {
        return;
    }
    s_done_logged = 1;
    ss_log(SS_LEVEL_INFO, "ticktrigger.done",
           "events=%lld calls=%lld errors=%lld ready=%d",
           g_ss.ticktrigger_events, g_ss.ticktrigger_calls,
           g_ss.ticktrigger_errors, s_ready);
    s_ready = 0;
    if (g_ss.shutting_down) {
        return;
    }
    env = ss_tt_get_env();
    if (env != NULL && s_bridge_class != NULL) {
        (void)(*env)->DeleteGlobalRef(env, s_bridge_class);
        s_bridge_class = NULL;
        s_bridge_method_id = NULL;
    }
}
