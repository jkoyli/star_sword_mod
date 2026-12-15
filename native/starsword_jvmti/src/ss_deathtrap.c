/*
 * ss_deathtrap.c — A2：假死亡屏 native 判定 / 关屏（见 ss_deathtrap.h）
 *
 * 线程模型：
 *   post-init 调 ss_deathtrap_start()；若目标类/目标线程还没就绪，用 RunAgentThread
 *   起一条轻量线程每 200ms 重试，全部就绪后只对目标线程开启 METHOD_ENTRY。
 *   回调本身在目标线程（客户端渲染线程）上执行，只做“取参 -> 判定 -> 写字段/回调 -> 短路”。
 */
#include "ss_deathtrap.h"
#include "ss_jvmti.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdio.h>
#include <string.h>
#include <math.h>

#ifdef _WIN32
#include <process.h>
#define SS_DT_PID _getpid
#else
#include <unistd.h>
#define SS_DT_PID getpid
#endif

#define SS_DT_MAX_ALT 4
#define SS_DT_ALT_LEN 192
#define SS_DT_MAX_FRAMES 64
/* 目标准备等待上限：按尝试次数计（默认 200ms 一轮 ≈ 60s）；超时后必须显式记 disabled，
 * 不允许"没日志就当作没武装"。*/
#define SS_DT_MAX_ATTEMPTS 300

typedef struct {
    int count;
    char names[SS_DT_MAX_ALT][SS_DT_ALT_LEN];
} ss_dt_alt;

/* ---- 状态 ---------------------------------------------------------------- */

static char s_class_dot[SS_MAX_CLASS_NAME];
static char s_method_name[SS_MAX_KEY_LEN];
static char s_sig[SS_MAX_KEY_LEN];
static char s_base_dot[SS_MAX_CLASS_NAME];
static char s_screen_desc[SS_MAX_KEY_LEN];
static char s_mouse_desc[SS_MAX_KEY_LEN];
static char s_thread_name[SS_MAX_KEY_LEN];
static char s_health_class_dot[SS_MAX_CLASS_NAME];
static char s_health_field[SS_MAX_KEY_LEN];
static char s_status_path[SS_MAX_PATH];
static char s_cb_class_dot[SS_MAX_CLASS_NAME];
static char s_cb_method[SS_MAX_KEY_LEN];
static char s_cb_sig[SS_MAX_KEY_LEN];

static ss_dt_alt s_screen_field_alt;
static ss_dt_alt s_removed_alt;
static ss_dt_alt s_mouse_field_alt;
static ss_dt_alt s_grab_alt;

static jmethodID s_target_method;
static jclass s_target_class;          /* 全局引用 */
static jclass s_base_class;            /* 全局引用（延迟解析） */
static jclass s_health_class;          /* 全局引用（延迟解析） */
static jfieldID s_health_field_id;
static jfieldID s_screen_field_id;
static jfieldID s_mouse_field_id;
static jclass s_cb_class;              /* 全局引用（A3 回调，可空） */
static jmethodID s_cb_method_id;
static volatile int s_cb_tried;
static volatile int s_armed;
static volatile int s_started;
static volatile int s_done_logged;
static volatile int s_in_callback;
static volatile int s_base_tried;
static volatile int s_health_tried;
static volatile int s_failopen_logs;
static volatile long long s_closes;
static volatile long long s_seen;
static volatile long long s_failopen;

/* ---- 小工具 -------------------------------------------------------------- */

static JNIEnv *ss_dt_get_env(void)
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

/* options 顶层用 ','/';' 分隔，JNI 描述符里的 ';' 无法直接传；约定 '#' = ';'（夹具/运维可用）。 */
static void ss_dt_unescape_semicolon(char *s)
{
    if (s == NULL) {
        return;
    }
    for (; *s != '\0'; s++) {
        if (*s == '#') {
            *s = ';';
        }
    }
}

static void ss_dt_split_alt(const char *raw, ss_dt_alt *out){
    const char *start = raw;
    const char *p = raw;

    out->count = 0;
    if (raw == NULL || raw[0] == '\0') {
        return;
    }
    for (;;) {
        if (*p == '/' || *p == '\0') {
            size_t n = (size_t)(p - start);
            if (n > 0 && out->count < SS_DT_MAX_ALT) {
                if (n >= SS_DT_ALT_LEN) {
                    n = SS_DT_ALT_LEN - 1;
                }
                memcpy(out->names[out->count], start, n);
                out->names[out->count][n] = '\0';
                out->count++;
            }
            if (*p == '\0') {
                break;
            }
            start = p + 1;
        }
        p++;
    }
}

/* 在已加载类里按点号名找 jclass（返回局部引用，调用方负责 PopLocalFrame）。 */
static jclass ss_dt_find_class(jvmtiEnv *jvmti_env, const char *dot)
{
    jint total = 0;
    jclass *classes = NULL;
    char want[SS_MAX_CLASS_NAME + 8];
    jclass found = NULL;
    jint i;

    ss_name_to_signature(dot, want, sizeof(want));
    if (ss_jv_get_loaded_classes(jvmti_env, &total, &classes) != JVMTI_ERROR_NONE
        || classes == NULL) {
        return NULL;
    }
    for (i = 0; i < total; i++) {
        char *sig = NULL;

        if ((*jvmti_env)->GetClassSignature(jvmti_env, classes[i], &sig, NULL)
            != JVMTI_ERROR_NONE || sig == NULL) {
            continue;
        }
        if (strcmp(sig, want) == 0) {
            found = classes[i];
            (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)sig);
            break;
        }
        (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)sig);
    }
    (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)classes);
    return found;
}

/* 找 METHOD_ENTRY 的目标线程（按名字）。 */
static jthread ss_dt_find_thread(jvmtiEnv *jvmti_env)
{
    jint total = 0;
    jthread *threads = NULL;
    jthread found = NULL;
    jint i;

    if ((*jvmti_env)->GetAllThreads(jvmti_env, &total, &threads) != JVMTI_ERROR_NONE
        || threads == NULL) {
        return NULL;
    }
    for (i = 0; i < total; i++) {
        jvmtiThreadInfo info;
        memset(&info, 0, sizeof(info));
        if ((*jvmti_env)->GetThreadInfo(jvmti_env, threads[i], &info) == JVMTI_ERROR_NONE) {
            if (info.name != NULL && strcmp(info.name, s_thread_name) == 0) {
                found = threads[i];
            }
            if (info.name != NULL) {
                (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)info.name);
            }
        }
        if (found != NULL) {
            break;
        }
    }
    (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)threads);
    return found;
}

/*
 * 目标方法名兼容：反混淆环境（SRG）下 Minecraft.setScreen 的方法名是 m_91152_，
 * 开发/命名环境是 setScreen。默认配置写 setScreen 时两者都接受；配置写 m_91152_
 * 时也接受 setScreen。配置里可用 '/' 分隔多个别名（与其它 alt 配置一致）。
 */
static const char SS_DT_SETSCREEN_NAME[] = "set" "Screen";

static int ss_dt_method_name_matches(const char *actual, const char *configured)
{
    const char *start;
    const char *p;
    size_t n;

    if (actual == NULL || configured == NULL || configured[0] == '\0') {
        return 0;
    }
    start = configured;
    for (;;) {
        const char *slash = strchr(start, '/');
        n = slash == NULL ? strlen(start) : (size_t)(slash - start);
        if (n > 0) {
            if (strlen(actual) == n && memcmp(actual, start, n) == 0) {
                return 1;
            }
            if (n == 9 && memcmp(start, SS_DT_SETSCREEN_NAME, 9) == 0
                && strcmp(actual, "m_91152_") == 0) {
                return 1;
            }
            if (n == 8 && memcmp(start, "m_91152_", 8) == 0
                && strcmp(actual, SS_DT_SETSCREEN_NAME) == 0) {
                return 1;
            }
        }
        if (slash == NULL) {
            break;
        }
        start = slash + 1;
    }
    return 0;
}

static int ss_dt_resolve_target(jvmtiEnv *jvmti_env)
{
    jclass klass;
    jint count = 0;
    jmethodID *methods = NULL;
    jint i;
    int found = 0;

    if (s_target_method != NULL) {
        return 1;
    }
    klass = ss_dt_find_class(jvmti_env, s_class_dot);
    if (klass == NULL) {
        return 0;
    }
    if ((*jvmti_env)->GetClassMethods(jvmti_env, klass, &count, &methods) != JVMTI_ERROR_NONE
        || methods == NULL) {
        return 0;
    }
    for (i = 0; i < count; i++) {
        char *name = NULL;
        char *sig = NULL;

        if ((*jvmti_env)->GetMethodName(jvmti_env, methods[i], &name, &sig, NULL)
            != JVMTI_ERROR_NONE) {
            continue;
        }
        if (name != NULL && sig != NULL
            && ss_dt_method_name_matches(name, s_method_name)
            && strcmp(sig, s_sig) == 0) {
            s_target_method = methods[i];
            found = 1;
        }
        if (name != NULL) {
            (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)name);
        }
        if (sig != NULL) {
            (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)sig);
        }
        if (found) {
            break;
        }
    }
    (*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)methods);
    if (!found) {
        return 0;
    }
    if (s_target_class == NULL) {
        JNIEnv *env = ss_dt_get_env();
        if (env == NULL) {
            return 0;
        }
        s_target_class = (jclass)(*env)->NewGlobalRef(env, klass);
    }
    return s_target_class != NULL;
}

/* 解析 screen 字段（候选名逐个试，第一个成功即缓存）。 */
static int ss_dt_resolve_screen_field(JNIEnv *env)
{
    int i;

    if (s_screen_field_id != NULL || s_target_class == NULL) {
        return s_screen_field_id != NULL;
    }
    for (i = 0; i < s_screen_field_alt.count; i++) {
        jfieldID fid = (*env)->GetFieldID(env, s_target_class,
                                          s_screen_field_alt.names[i], s_screen_desc);
        if (fid != NULL) {
            s_screen_field_id = fid;
            return 1;
        }
        (*env)->ExceptionClear(env);
    }
    return 0;
}

/* 解析 mouseHandler 字段（不要求类型）。 */
static int ss_dt_resolve_mouse_field(JNIEnv *env)
{
    int i;

    if (s_mouse_field_id != NULL || s_target_class == NULL) {
        return s_mouse_field_id != NULL;
    }
    for (i = 0; i < s_mouse_field_alt.count; i++) {
        jfieldID fid = (*env)->GetFieldID(env, s_target_class,
                                          s_mouse_field_alt.names[i],
                                          s_mouse_desc);
        if (fid != NULL) {
            s_mouse_field_id = fid;
            return 1;
        }
        (*env)->ExceptionClear(env);
    }
    return 0;
}

static void ss_dt_write_status(const char *reason)
{
    FILE *fp;

    if (s_status_path[0] == '\0') {
        return;
    }
    fp = ss_fopen_utf8(s_status_path, "wb");
    if (fp == NULL) {
        return;
    }
    fprintf(fp, "pid=%ld\n", (long)SS_DT_PID());
    fprintf(fp, "armed=%d\n", s_armed ? 1 : 0);
    fprintf(fp, "path=native\n");
    fprintf(fp, "reason=%s\n", reason == NULL ? "-" : reason);
    fprintf(fp, "closes=%lld\n", s_closes);
    fflush(fp);
    fclose(fp);
}

/* ---- 回调 ---------------------------------------------------------------- */

static int ss_dt_is_death_screen(JNIEnv *env, jobject screen)
{
    jclass runtime;
    jboolean assignable = JNI_FALSE;

    if (s_base_class == NULL && !s_base_tried) {
        jvmtiEnv *jvmti_env = g_ss.jvmti;
        s_base_tried = 1;
        if (jvmti_env != NULL) {
            jclass base = ss_dt_find_class(jvmti_env, s_base_dot);
            if (base != NULL) {
                s_base_class = (jclass)(*env)->NewGlobalRef(env, base);
                ss_log(SS_LEVEL_INFO, "deathtrap.native.base",
                       "class=%s ok=%d", s_base_dot, s_base_class != NULL ? 1 : 0);
            }
        }
    }
    if (s_base_class == NULL || screen == NULL) {
        return 0;
    }
    runtime = (*env)->GetObjectClass(env, screen);
    if (runtime == NULL) {
        (*env)->ExceptionClear(env);
        return 0;
    }
    assignable = (*env)->IsAssignableFrom(env, runtime, s_base_class);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return 0;
    }
    return assignable == JNI_TRUE;
}

/* 读本地权威血量；返回 0 = 读不到（fail-open）。 */
static int ss_dt_read_health(JNIEnv *env, float *out)
{
    if (s_health_class == NULL && !s_health_tried) {
        jvmtiEnv *jvmti_env = g_ss.jvmti;
        s_health_tried = 1;
        if (jvmti_env != NULL) {
            jclass holder = ss_dt_find_class(jvmti_env, s_health_class_dot);
            if (holder != NULL) {
                s_health_class = (jclass)(*env)->NewGlobalRef(env, holder);
                if (s_health_class != NULL) {
                    s_health_field_id = (*env)->GetStaticFieldID(
                            env, s_health_class, s_health_field, "F");
                    (*env)->ExceptionClear(env);
                }
            }
        }
        ss_log(SS_LEVEL_INFO, "deathtrap.native.health",
               "class=%s field=%s ok=%d", s_health_class_dot, s_health_field,
               (s_health_class != NULL && s_health_field_id != NULL) ? 1 : 0);
    }
    if (s_health_class == NULL || s_health_field_id == NULL) {
        return 0;
    }
    *out = (*env)->GetStaticFloatField(env, s_health_class, s_health_field_id);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return 0;
    }
    return 1;
}

static void ss_dt_call_removed(JNIEnv *env, jobject screen)
{
    jclass klass = (*env)->GetObjectClass(env, screen);
    int i;

    if (klass == NULL) {
        (*env)->ExceptionClear(env);
        return;
    }
    for (i = 0; i < s_removed_alt.count; i++) {
        jmethodID mid = (*env)->GetMethodID(env, klass, s_removed_alt.names[i], "()V");
        if (mid != NULL) {
            (*env)->CallVoidMethod(env, screen, mid);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
            }
            ss_log(SS_LEVEL_DEBUG, "deathtrap.native.call", "method=removed name=%s ok=1",
                   s_removed_alt.names[i]);
            return;
        }
        (*env)->ExceptionClear(env);
    }
    ss_log(SS_LEVEL_DEBUG, "deathtrap.native.call", "method=removed ok=0 reason=notFound");
}

static void ss_dt_call_grab(JNIEnv *env, jobject minecraft){
    jobject mouse;
    jclass klass;
    int i;

    if (!ss_dt_resolve_mouse_field(env)) {
        return;
    }
    mouse = (*env)->GetObjectField(env, minecraft, s_mouse_field_id);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return;
    }
    if (mouse == NULL) {
        return;
    }
    klass = (*env)->GetObjectClass(env, mouse);
    if (klass == NULL) {
        (*env)->ExceptionClear(env);
        return;
    }
    for (i = 0; i < s_grab_alt.count; i++) {
        jmethodID mid = (*env)->GetMethodID(env, klass, s_grab_alt.names[i], "()V");
        if (mid != NULL) {
            (*env)->CallVoidMethod(env, mouse, mid);
            if ((*env)->ExceptionCheck(env)) {
                (*env)->ExceptionClear(env);
            }
            return;
        }
        (*env)->ExceptionClear(env);
    }
}

/*
 * A3 衔接：native 已经关屏并准备短路原方法；此时回调 Java 做归因/反击。
 * Java 侧只跑 StackWalker + 预算，不再碰 screen 字段。任何失败吞掉，不阻止短路。
 */
static void ss_dt_call_callback(JNIEnv *env, jobject screen)
{
    if (s_cb_class_dot[0] == '\0' || s_cb_method[0] == '\0') {
        return;
    }
    if (!s_cb_tried) {
        jvmtiEnv *jvmti_env = g_ss.jvmti;
        jclass klass;

        s_cb_tried = 1;
        if (jvmti_env == NULL) {
            return;
        }
        klass = ss_dt_find_class(jvmti_env, s_cb_class_dot);
        if (klass == NULL) {
            ss_log(SS_LEVEL_DEBUG, "deathtrap.native.callback",
                   "class=%s ok=0 reason=notLoaded", s_cb_class_dot);
            return;
        }
        s_cb_class = (jclass)(*env)->NewGlobalRef(env, klass);
        if (s_cb_class != NULL) {
            s_cb_method_id = (*env)->GetStaticMethodID(env, s_cb_class,
                                                       s_cb_method, s_cb_sig);
            (*env)->ExceptionClear(env);
        }
        ss_log(SS_LEVEL_INFO, "deathtrap.native.callback",
               "class=%s method=%s ok=%d", s_cb_class_dot, s_cb_method,
               s_cb_method_id != NULL ? 1 : 0);
    }
    if (s_cb_class != NULL && s_cb_method_id != NULL) {
        (*env)->CallStaticVoidMethod(env, s_cb_class, s_cb_method_id, screen);
        if ((*env)->ExceptionCheck(env)) {
            (*env)->ExceptionClear(env);
            ss_log(SS_LEVEL_DEBUG, "deathtrap.native.callback",
                   "class=%s ok=0 reason=exception", s_cb_class_dot);
        }
    }
}

static void JNICALL ss_cb_method_entry(jvmtiEnv *jvmti_env, JNIEnv *env, jthread thread,
                                       jmethodID method)
{
    jobject screen = NULL;
    jobject minecraft = NULL;
    float health = 0.0f;
    jvmtiError err;
    int removed_ok;

    if (!s_armed || method != s_target_method || g_ss.shutting_down) {
        return;
    }
    if (s_in_callback) {
        return;
    }
    s_in_callback = 1;
    ss_atomic_inc64(&s_seen);

    if (env == NULL) {
        s_in_callback = 0;
        return;
    }
    if ((*env)->PushLocalFrame(env, 32) != 0) {
        s_in_callback = 0;
        return;
    }
    err = (*jvmti_env)->GetLocalObject(jvmti_env, thread, 0, (jint)g_ss_opts.deathtrap_slot,
                                       &screen);
    if (err != JVMTI_ERROR_NONE || screen == NULL) {
        ss_atomic_inc64(&s_failopen);
        if (s_failopen_logs < 5) {
            s_failopen_logs++;
            ss_log(SS_LEVEL_WARN, "deathtrap.native.failopen",
                   "reason=local-unavailable err=%d slot=%d action=allow",
                   (int)err, g_ss_opts.deathtrap_slot);
        }
        (*env)->PopLocalFrame(env, NULL);
        s_in_callback = 0;
        return;
    }
    if (!ss_dt_is_death_screen(env, screen)) {
        (*env)->PopLocalFrame(env, NULL);
        s_in_callback = 0;
        return;
    }
    if (!ss_dt_read_health(env, &health) || health != health || health <= 0.0f) {
        ss_atomic_inc64(&s_failopen);
        if (s_failopen_logs < 5) {
            s_failopen_logs++;
            ss_log(SS_LEVEL_DEBUG, "deathtrap.native.failopen",
                   "reason=health-dead-or-unavailable hp=%f action=allow", (double)health);
        }
        (*env)->PopLocalFrame(env, NULL);
        s_in_callback = 0;
        return;
    }
    err = (*jvmti_env)->GetLocalObject(jvmti_env, thread, 0, 0, &minecraft);
    if (err != JVMTI_ERROR_NONE || minecraft == NULL || !ss_dt_resolve_screen_field(env)) {
        ss_atomic_inc64(&s_failopen);
        ss_log(SS_LEVEL_WARN, "deathtrap.native.failopen",
               "reason=no-instance-or-field err=%d action=allow", (int)err);
        (*env)->PopLocalFrame(env, NULL);
        s_in_callback = 0;
        return;
    }

    /* 关屏：先对旧屏 removed()，再清 screen 字段，再 grabMouse()，最后短路原方法。 */
    ss_dt_call_removed(env, screen);
    removed_ok = 1;
    (*env)->SetObjectField(env, minecraft, s_screen_field_id, NULL);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        removed_ok = 0;
    }
    ss_dt_call_grab(env, minecraft);
    ss_dt_call_callback(env, screen);
    err = (*jvmti_env)->ForceEarlyReturnVoid(jvmti_env, thread);
    ss_atomic_inc64(&s_closes);
    ss_log(SS_LEVEL_INFO, "deathtrap.native.close",
           "count=%lld hp=%f path=native removed=%d early=%d err=%d",
           s_closes, (double)health, removed_ok, err == JVMTI_ERROR_NONE ? 1 : 0, (int)err);
    ss_dt_write_status("ok");

    (*env)->PopLocalFrame(env, NULL);
    s_in_callback = 0;
}

void ss_deathtrap_install_callback(jvmtiEventCallbacks *callbacks)
{
    if (callbacks != NULL) {
        callbacks->MethodEntry = ss_cb_method_entry;
    }
}

/* ---- 武装线程 ------------------------------------------------------------ */

static int ss_dt_try_arm(jvmtiEnv *jvmti_env)
{
    jthread thread;
    jvmtiError err;
    static int attempts;

    if (s_armed) {
        return 1;
    }
    if (!ss_dt_resolve_target(jvmti_env)) {
        attempts++;
        if (attempts <= 10) {
            ss_log(SS_LEVEL_DEBUG, "deathtrap.native.wait",
                   "attempt=%d target=0 class=%s method=%s", attempts, s_class_dot,
                   s_method_name);
        }
        if (attempts >= SS_DT_MAX_ATTEMPTS) {
            ss_dt_write_status("disabled:target-not-resolved");
            ss_log(SS_LEVEL_WARN, "deathtrap.native.disabled",
                   "reason=target-not-resolved class=%s method=%s sig=%s attempts=%d "
                   "action=java-fallback",
                   s_class_dot, s_method_name, s_sig, attempts);
            return -1;
        }
        return 0;
    }
    thread = ss_dt_find_thread(jvmti_env);
    if (thread == NULL) {
        attempts++;
        if (attempts <= 10) {
            ss_log(SS_LEVEL_DEBUG, "deathtrap.native.wait",
                   "attempt=%d target=1 thread=0 name=%s", attempts, s_thread_name);
        }
        if (attempts >= SS_DT_MAX_ATTEMPTS) {
            ss_dt_write_status("disabled:thread-not-found");
            ss_log(SS_LEVEL_WARN, "deathtrap.native.disabled",
                   "reason=thread-not-found class=%s method=%s thread=%s attempts=%d "
                   "action=java-fallback",
                   s_class_dot, s_method_name, s_thread_name, attempts);
            return -1;
        }
        return 0;
    }
    if (!g_ss.caps_method_entry) {
        ss_log(SS_LEVEL_WARN, "deathtrap.native.disabled",
               "reason=noMethodEntryCapability action=java-fallback");
        return -1;
    }
    if (!g_ss.caps_force_early_return) {
        ss_log(SS_LEVEL_WARN, "deathtrap.native.disabled",
               "reason=noForceEarlyReturn action=java-fallback");
        return -1;
    }
    err = (*jvmti_env)->SetEventNotificationMode(jvmti_env, JVMTI_ENABLE,
                                                 JVMTI_EVENT_METHOD_ENTRY, thread);
    if (err != JVMTI_ERROR_NONE) {
        ss_log(SS_LEVEL_WARN, "deathtrap.native.disabled",
               "reason=enableEventFailed err=%d action=java-fallback", (int)err);
        return -1;
    }
    s_armed = 1;
    ss_dt_write_status("ok");
    ss_log(SS_LEVEL_INFO, "deathtrap.native.armed",
           "class=%s method=%s sig=%s thread=%s screen=%s slot=%d path=native",
           s_class_dot, s_method_name, s_sig, s_thread_name, s_base_dot,
           g_ss_opts.deathtrap_slot);
    return 1;
}

static void JNICALL ss_dt_thread(jvmtiEnv *jvmti_env, JNIEnv *env, void *arg)
{
    (void)env;
    (void)arg;
    while (!g_ss.shutting_down && !s_armed) {
        int rc = ss_dt_try_arm(jvmti_env);

        if (rc < 0) {
            return;
        }
        ss_sleep_ms((unsigned int)g_ss_opts.deathtrap_ms);
    }
}

/* RunAgentThread 要求一个 java.lang.Thread 实例；这里只创建、不 start。 */
static jthread ss_dt_new_thread_obj(JNIEnv *env)
{
    jclass thread_class;
    jmethodID ctor;
    jthread thread;

    if (env == NULL) {
        return NULL;
    }
    thread_class = (*env)->FindClass(env, "java/lang/Thread");
    if (thread_class == NULL) {
        (*env)->ExceptionClear(env);
        return NULL;
    }
    ctor = (*env)->GetMethodID(env, thread_class, "<init>", "()V");
    if (ctor == NULL) {
        (*env)->ExceptionClear(env);
        return NULL;
    }
    thread = (jthread)(*env)->NewObject(env, thread_class, ctor);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        return NULL;
    }
    return thread;
}

int ss_deathtrap_start(jvmtiEnv *jvmti_env)
{
    JNIEnv *env;
    jthread thread;

    if (!g_ss_opts.deathtrap) {
        ss_log(SS_LEVEL_INFO, "deathtrap.native.disabled", "reason=configOff");
        return 0;
    }
    if (s_started) {
        return 0;
    }
    s_started = 1;

    ss_strlcpy(s_class_dot, g_ss_opts.deathtrap_class, sizeof(s_class_dot));
    ss_strlcpy(s_method_name, g_ss_opts.deathtrap_method, sizeof(s_method_name));
    ss_strlcpy(s_sig, g_ss_opts.deathtrap_sig, sizeof(s_sig));
    ss_dt_unescape_semicolon(s_sig);
    ss_strlcpy(s_base_dot, g_ss_opts.deathtrap_screen, sizeof(s_base_dot));
    ss_strlcpy(s_screen_desc, g_ss_opts.deathtrap_screen_desc, sizeof(s_screen_desc));
    ss_dt_unescape_semicolon(s_screen_desc);
    ss_strlcpy(s_mouse_desc, g_ss_opts.deathtrap_mouse_desc, sizeof(s_mouse_desc));
    ss_dt_unescape_semicolon(s_mouse_desc);
    ss_strlcpy(s_thread_name, g_ss_opts.deathtrap_thread, sizeof(s_thread_name));
    ss_strlcpy(s_status_path, g_ss_opts.deathtrap_status, sizeof(s_status_path));

    /* callback spec: <class>:<method>:<sig>；空 = 不回调（夹具默认）。 */
    {
        const char *spec = g_ss_opts.deathtrap_callback;
        const char *first = spec == NULL ? NULL : strchr(spec, ':');
        const char *second = first == NULL ? NULL : strchr(first + 1, ':');
        if (spec != NULL && first != NULL && second != NULL) {
            size_t n = (size_t)(first - spec);
            if (n >= sizeof(s_cb_class_dot)) {
                n = sizeof(s_cb_class_dot) - 1;
            }
            memcpy(s_cb_class_dot, spec, n);
            s_cb_class_dot[n] = '\0';
            n = (size_t)(second - (first + 1));
            if (n >= sizeof(s_cb_method)) {
                n = sizeof(s_cb_method) - 1;
            }
            memcpy(s_cb_method, first + 1, n);
            s_cb_method[n] = '\0';
            ss_strlcpy(s_cb_sig, second + 1, sizeof(s_cb_sig));
            ss_dt_unescape_semicolon(s_cb_sig);
        }
    }

    /* health spec: <class>:<field> */
    {
        const char *colon = strrchr(g_ss_opts.deathtrap_health, ':');
        if (colon == NULL) {
            ss_log(SS_LEVEL_WARN, "deathtrap.native.disabled",
                   "reason=badHealthSpec spec=%s", g_ss_opts.deathtrap_health);
            return -1;
        }
        {
            size_t n = (size_t)(colon - g_ss_opts.deathtrap_health);
            if (n >= sizeof(s_health_class_dot)) {
                n = sizeof(s_health_class_dot) - 1;
            }
            memcpy(s_health_class_dot, g_ss_opts.deathtrap_health, n);
            s_health_class_dot[n] = '\0';
        }
        ss_strlcpy(s_health_field, colon + 1, sizeof(s_health_field));
    }

    ss_dt_split_alt(g_ss_opts.deathtrap_screen_field, &s_screen_field_alt);
    ss_dt_split_alt(g_ss_opts.deathtrap_removed, &s_removed_alt);
    ss_dt_split_alt(g_ss_opts.deathtrap_mouse_field, &s_mouse_field_alt);
    ss_dt_split_alt(g_ss_opts.deathtrap_grab, &s_grab_alt);

    if (s_status_path[0] != '\0') {
        ss_dt_write_status("starting");
    }
    ss_log(SS_LEVEL_INFO, "deathtrap.native.start",
           "class=%s method=%s thread=%s screen=%s health=%s:%s status=%s",
           s_class_dot, s_method_name, s_thread_name, s_base_dot,
           s_health_class_dot, s_health_field, s_status_path);

    env = ss_dt_get_env();
    thread = ss_dt_new_thread_obj(env);
    if (thread == NULL
        || (*jvmti_env)->RunAgentThread(jvmti_env, thread, &ss_dt_thread, NULL,
                                        JVMTI_THREAD_NORM_PRIORITY) != JVMTI_ERROR_NONE) {
        ss_log(SS_LEVEL_WARN, "deathtrap.native.disabled",
               "reason=runAgentThreadFailed action=java-fallback");
        return -1;
    }
    return 0;
}

int ss_deathtrap_armed(void)
{
    return s_armed;
}

long long ss_deathtrap_closes(void)
{
    return s_closes;
}

void ss_deathtrap_done(void)
{
    if (!s_started || s_done_logged) {
        return;
    }
    s_done_logged = 1;
    ss_log(SS_LEVEL_INFO, "deathtrap.native.done",
           "armed=%d seen=%lld closes=%lld failopen=%lld",
           s_armed, s_seen, s_closes, s_failopen);
    s_armed = 0;
    ss_dt_write_status("done");
}
