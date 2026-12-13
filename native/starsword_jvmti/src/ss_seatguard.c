/*
 * ss_seatguard.c — I1：每 5000ms 触发一次 Java SeatGuardRuntime.tick()V
 *
 * 为什么 native 只做触发：
 *  - 席位是 ModLauncher 的 Java Map，判断/重加/Unsafe 兜底全部在 Java 侧完成；
 *  - native 侧没有 ModLauncher 类型，硬编码字段名只会多一个失败面；
 *  - 即使 Java 类还没加载（早期跑在 mod 发现之前），本线程只记一次 skip，不 crash。
 *
 * 线程模型与 ss_watchdog.c 一致：
 *  - RunAgentThread 创建独立 agent 线程；
 *  - 分片睡眠，VM 退出时最多等 100ms；
 *  - 不持任何 RawMonitor。
 */
#include "ss_seatguard.h"
#include "ss_log.h"
#include "ss_restore.h"
#include "ss_util.h"

#include <stdio.h>
#include <string.h>

#define SS_SG_CLASS_SLASH \
    "cn/autoforged/star_sword_mod_1785589476/entry/SeatGuardRuntime"
#define SS_SG_INTERVAL_MS 5000

/* ---- 状态（只允许 POD/标量；selfcheck A5-2） ----------------------------- */

static volatile int s_started;
static volatile int s_stop;
static volatile int s_done_logged;
static volatile int s_thread_started;
static volatile int s_no_class_logged;
static volatile long long s_ticks;
static jclass s_runtime_class;
static jmethodID s_tick_mid;
static jmethodID s_readd_mid;
static jmethodID s_state_mid;
static jmethodID s_readd_count_mid;
static jmethodID s_contested_count_mid;

/* ---- JNI 小工具 ---------------------------------------------------------- */

static void ss_sg_clear_exc(JNIEnv *env)
{
    if (env != NULL && (*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
    }
}

static JNIEnv *ss_sg_get_env(void)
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

static jmethodID ss_sg_static_method(JNIEnv *env, jclass klass,
                                     const char *name, const char *signature)
{
    jmethodID mid = NULL;

    if (env == NULL || klass == NULL || name == NULL || signature == NULL) {
        return NULL;
    }
    mid = (*env)->GetStaticMethodID(env, klass, name, signature);
    if (mid == NULL) {
        ss_sg_clear_exc(env);
    }
    return mid;
}

/*
 * 解析 Java 类：先 FindClass，失败再按已加载类签名匹配。
 * 返回 1 = s_runtime_class 可用；0 = 尚未加载（下一 tick 重试）。
 * 任何异常都清掉，不传播到 JVM。
 */
static int ss_sg_ensure_class(jvmtiEnv *jvmti)
{
    JNIEnv *env = ss_sg_get_env();
    jclass local = NULL;

    if (env == NULL) {
        return 0;
    }
    if (s_runtime_class == NULL) {
        local = (*env)->FindClass(env, SS_SG_CLASS_SLASH);
        if (local == NULL) {
            ss_sg_clear_exc(env);
            if (jvmti != NULL) {
                local = ss_restore_find_loaded(jvmti, SS_SG_CLASS_SLASH);
            }
        }
        if (local == NULL) {
            return 0;
        }
        s_runtime_class = (jclass)(*env)->NewGlobalRef(env, local);
        if ((*env)->ExceptionCheck(env)) {
            ss_sg_clear_exc(env);
            s_runtime_class = NULL;
        }
        (*env)->DeleteLocalRef(env, local);
        if (s_runtime_class == NULL) {
            return 0;
        }
    }

    if (s_tick_mid == NULL) {
        s_tick_mid = ss_sg_static_method(env, s_runtime_class, "tick", "()V");
    }
    if (s_readd_mid == NULL) {
        s_readd_mid = ss_sg_static_method(env, s_runtime_class, "readdNowV", "()V");
    }
    if (s_state_mid == NULL) {
        s_state_mid = ss_sg_static_method(env, s_runtime_class,
                                          "seatState", "()Ljava/lang/String;");
    }
    if (s_readd_count_mid == NULL) {
        s_readd_count_mid = ss_sg_static_method(env, s_runtime_class,
                                                "readdCount", "()J");
    }
    if (s_contested_count_mid == NULL) {
        s_contested_count_mid = ss_sg_static_method(env, s_runtime_class,
                                                    "contestedCount", "()J");
    }
    return 1;
}

static jthread ss_sg_new_thread_obj(JNIEnv *env)
{
    jclass thread_class = NULL;
    jmethodID ctor = NULL;
    jthread thread = NULL;

    if (env == NULL) {
        return NULL;
    }
    thread_class = (*env)->FindClass(env, "java/lang/Thread");
    if (thread_class == NULL) {
        ss_sg_clear_exc(env);
        return NULL;
    }
    ctor = (*env)->GetMethodID(env, thread_class, "<init>", "()V");
    if (ctor == NULL) {
        ss_sg_clear_exc(env);
        (*env)->DeleteLocalRef(env, thread_class);
        return NULL;
    }
    thread = (jthread)(*env)->NewObject(env, thread_class, ctor);
    if ((*env)->ExceptionCheck(env)) {
        ss_sg_clear_exc(env);
        thread = NULL;
    }
    (*env)->DeleteLocalRef(env, thread_class);
    return thread;
}

static void ss_sg_sleep(unsigned int ms)
{
    unsigned int slept = 0;

    while (slept < ms && !g_ss.shutting_down && !s_stop) {
        unsigned int slice = (ms - slept > 100u) ? 100u : (ms - slept);

        ss_sleep_ms(slice);
        slept += slice;
    }
}

/* ---- 触发 / 描述 --------------------------------------------------------- */

static void ss_sg_tick(jvmtiEnv *jvmti)
{
    JNIEnv *env = NULL;

    env = ss_sg_get_env();
    if (env == NULL) {
        return;
    }
    if (!ss_sg_ensure_class(jvmti) || s_tick_mid == NULL) {
        if (!s_no_class_logged) {
            s_no_class_logged = 1;
            ss_log(SS_LEVEL_INFO, "seatguard.skip", "reason=no-java");
        }
        return;
    }
    s_no_class_logged = 0;
    (*env)->CallStaticVoidMethod(env, s_runtime_class, s_tick_mid);
    if ((*env)->ExceptionCheck(env)) {
        ss_sg_clear_exc(env);
        ss_log(SS_LEVEL_WARN, "seatguard.tick.fail", "reason=java-exception");
    }
    s_ticks++;
}

static void JNICALL ss_sg_thread(jvmtiEnv *jvmti, JNIEnv *env, void *arg)
{
    (void)env;
    (void)arg;
    while (!g_ss.shutting_down && !s_stop) {
        ss_sg_tick(jvmti);
        ss_sg_sleep((unsigned int)SS_SG_INTERVAL_MS);
    }
    ss_log(SS_LEVEL_INFO, "seatguard.thread.exit", "ticks=%lld", s_ticks);
}

int ss_seatguard_start(jvmtiEnv *jvmti)
{
    JNIEnv *env = NULL;
    jthread thread = NULL;
    jvmtiError err = JVMTI_ERROR_NONE;

    if (s_started) {
        return 0;
    }
    s_stop = 0;
    env = ss_sg_get_env();
    if (env == NULL) {
        ss_log(SS_LEVEL_WARN, "seatguard.disabled", "reason=noJniEnv");
        return -1;
    }
    thread = ss_sg_new_thread_obj(env);
    if (thread == NULL) {
        ss_log(SS_LEVEL_WARN, "seatguard.disabled", "reason=newThreadObjectFailed");
        return -1;
    }
    err = (*jvmti)->RunAgentThread(jvmti, thread, &ss_sg_thread, NULL,
                                   JVMTI_THREAD_NORM_PRIORITY);
    if (err != JVMTI_ERROR_NONE) {
        ss_log(SS_LEVEL_WARN, "seatguard.disabled",
               "reason=runAgentThreadFailed err=%d", (int)err);
        return -1;
    }
    s_started = 1;
    s_thread_started = 1;
    ss_log(SS_LEVEL_INFO, "seatguard.start",
           "intervalMs=%d mode=RunAgentThread", SS_SG_INTERVAL_MS);
    return 0;
}

void ss_seatguard_done(void)
{
    if (!s_started || s_done_logged) {
        return;
    }
    s_done_logged = 1;
    s_stop = 1;
    ss_log(SS_LEVEL_INFO, "seatguard.done",
           "started=%d threadStarted=%d ticks=%lld",
           s_started, s_thread_started, s_ticks);
}

int ss_seatguard_started(void)
{
    return s_started;
}

int ss_seatguard_describe(char *out, size_t out_size)
{
    JNIEnv *env = NULL;
    char state[32];
    char readd[32];
    char contested[32];
    jlong readd_value = -1;
    jlong contested_value = -1;

    if (out == NULL || out_size == 0) {
        return 0;
    }
    ss_strlcpy(state, "unknown", sizeof(state));
    ss_strlcpy(readd, "unknown", sizeof(readd));
    ss_strlcpy(contested, "unknown", sizeof(contested));

    env = ss_sg_get_env();
    if (env != NULL && ss_sg_ensure_class(g_ss.jvmti)) {
        if (s_state_mid != NULL) {
            jstring text = (jstring)(*env)->CallStaticObjectMethod(
                env, s_runtime_class, s_state_mid);

            if ((*env)->ExceptionCheck(env)) {
                ss_sg_clear_exc(env);
            } else if (text != NULL) {
                const char *utf = (*env)->GetStringUTFChars(env, text, NULL);

                if (utf != NULL) {
                    ss_strlcpy(state, utf, sizeof(state));
                    (*env)->ReleaseStringUTFChars(env, text, utf);
                }
                (*env)->DeleteLocalRef(env, text);
            }
        }
        if (s_readd_count_mid != NULL) {
            readd_value = (*env)->CallStaticLongMethod(
                env, s_runtime_class, s_readd_count_mid);
            if ((*env)->ExceptionCheck(env)) {
                ss_sg_clear_exc(env);
                readd_value = -1;
            }
        }
        if (s_contested_count_mid != NULL) {
            contested_value = (*env)->CallStaticLongMethod(
                env, s_runtime_class, s_contested_count_mid);
            if ((*env)->ExceptionCheck(env)) {
                ss_sg_clear_exc(env);
                contested_value = -1;
            }
        }
    }

    if (readd_value >= 0) {
        snprintf(readd, sizeof(readd), "%lld", (long long)readd_value);
    }
    if (contested_value >= 0) {
        snprintf(contested, sizeof(contested), "%lld", (long long)contested_value);
    }
    return snprintf(out, out_size, "seat=%s readd=%s contested=%s",
                    state, readd, contested);
}

int ss_seatguard_readd_now(void)
{
    JNIEnv *env = NULL;
    char state[32];

    env = ss_sg_get_env();
    if (env == NULL || !ss_sg_ensure_class(g_ss.jvmti) || s_readd_mid == NULL) {
        return -1;
    }
    (*env)->CallStaticVoidMethod(env, s_runtime_class, s_readd_mid);
    if ((*env)->ExceptionCheck(env)) {
        ss_sg_clear_exc(env);
        return 0;
    }

    ss_strlcpy(state, "unknown", sizeof(state));
    if (s_state_mid != NULL) {
        jstring text = (jstring)(*env)->CallStaticObjectMethod(
            env, s_runtime_class, s_state_mid);

        if ((*env)->ExceptionCheck(env)) {
            ss_sg_clear_exc(env);
        } else if (text != NULL) {
            const char *utf = (*env)->GetStringUTFChars(env, text, NULL);

            if (utf != NULL) {
                ss_strlcpy(state, utf, sizeof(state));
                (*env)->ReleaseStringUTFChars(env, text, utf);
            }
            (*env)->DeleteLocalRef(env, text);
        }
    }
    return strcmp(state, "ok") == 0 ? 1 : 0;
}
