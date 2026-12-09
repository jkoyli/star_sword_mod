/*
 * ss_check.c — 运行期"已加载类字节回读"（延迟 agent 线程）实现
 *
 * 设计要点：
 *  - 线程用 JVMTI `RunAgentThread` 创建：agent 线程拥有独立 JNIEnv，可以安全调用
 *    JVMTI/JNI；`Agent_OnAttach` 只负责启动，不在这里做睡眠/枚举，因此**不会阻塞**
 *    Attach Listener 或 Server 线程；
 *  - 睡眠用 `ss_sleep_ms`（当前 OS 线程睡），不持任何 RawMonitor，不占用 JVMTI 锁；
 *  - 线程只读 options（init 后不再变化），不写全局可变状态（除原子计数）；
 *    日志字符串化由 `ss_log` 的 RawMonitor 串行化，无额外共享状态；
 *  - jclass 只在本线程调用栈内使用（`GetLoadedClasses` 返回的数组 + JNI 局部引用帧），
 *    不缓存到全局，因此不存在"引用失效"问题；
 *  - 每个类最多回读 `SS_CHECK_MAX_METHODS` 个方法，`check.bytecodes` 日志行硬上限
 *    `SS_CHECK_MAX_LINES`（可被更小的 `maxTotal` 收紧），防止日志爆炸。
 */
#include "ss_check.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdio.h>
#include <string.h>

/* ---- 前向声明 ------------------------------------------------------------ */
static void JNICALL ss_check_thread(jvmtiEnv *jvmti_env, JNIEnv *env, void *arg);
static void ss_check_scan(jvmtiEnv *jvmti_env, JNIEnv *env);

/* ---- 小工具 -------------------------------------------------------------- */

/*
 * 取当前线程的 JNIEnv（attach 时在 Attach Listener 线程里调用）。
 * 失败返回 NULL；不抛异常。
 */
static JNIEnv *ss_check_get_env(void)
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

/*
 * JVMTI 规范（RunAgentThread）：agent 线程必须关联一个**新建的 java.lang.Thread 实例**
 * （"the created thread does require a newly created instance of java.lang.Thread
 * (referenced by the argument thread) to which it will be associated. The thread
 * object can be created with JNI calls."）。传 NULL 会得到 JVMTI_ERROR_INVALID_THREAD
 * （本机 JDK17 实测），所以这里用 JNI 建一个未启动的 Thread 对象交给 VM。
 */
static jthread ss_check_new_thread_obj(JNIEnv *env)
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

static const char *ss_check_error_name(jvmtiEnv *jvmti_env, jvmtiError err)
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

/* check.bytecodes 日志行上限：固定 500，可被更小的 maxTotal 收紧。 */
static int ss_check_line_cap(void)
{
    int cap = SS_CHECK_MAX_LINES;

    if (g_ss_opts.max_total > 0 && g_ss_opts.max_total < cap) {
        cap = g_ss_opts.max_total;
    }
    return cap;
}

/* 前 N 个字节码字节的十六进制（N <= SS_CHECK_BODY_BYTES）。 */
static void ss_check_body_hex(const unsigned char *bytes, jint len, char *out, size_t out_size)
{
    jint n = 0;

    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';
    if (bytes == NULL || len <= 0) {
        return;
    }
    n = (len > (jint)SS_CHECK_BODY_BYTES) ? (jint)SS_CHECK_BODY_BYTES : len;
    ss_hex_encode(bytes, (size_t)n, out, out_size);
}

/*
 * 对一个已找到的类：写 `check.class present=1`，再逐方法 GetBytecodes 回读。
 * 计数全部通过出参返回（本线程私有，无并发写），仅日志行的全局计数用原子自增。
 */
static void ss_check_log_class(jvmtiEnv *jvmti_env, jclass klass, int index, const char *class_dot,
                               int *line_count, int *skipped, int *cap_warned, int cap)
{
    jint method_count = 0;
    jmethodID *methods = NULL;
    jvmtiError err;
    int limit = 0;
    jint i;

    err = (*jvmti_env)->GetClassMethods(jvmti_env, klass, &method_count, &methods);
    if (err != JVMTI_ERROR_NONE || methods == NULL) {
        ss_log(SS_LEVEL_WARN, "check.class",
               "index=%d name=%s present=1 methods=0 err=%d errName=%s",
               index, class_dot, (int)err, ss_check_error_name(jvmti_env, err));
        return;
    }

    ss_log(SS_LEVEL_INFO, "check.class",
           "index=%d name=%s present=1 methods=%d", index, class_dot, (int)method_count);

    limit = (method_count > SS_CHECK_MAX_METHODS) ? SS_CHECK_MAX_METHODS : (int)method_count;
    if (method_count > limit) {
        ss_log(SS_LEVEL_DEBUG, "check.limit",
               "reason=methodLimit name=%s methods=%d maxMethods=%d",
               class_dot, (int)method_count, SS_CHECK_MAX_METHODS);
    }

    for (i = 0; i < limit; i++) {
        char *m_name = NULL;
        char *m_sig = NULL;
        jint bytecode_count = 0;
        unsigned char *bytecodes = NULL;

        if (*line_count >= cap) {
            if (!*cap_warned) {
                *cap_warned = 1;
                ss_log(SS_LEVEL_WARN, "check.limit",
                       "reason=lineCap maxLines=%d action=stopBytecodes", cap);
            }
            (*skipped)++;
            break;
        }

        err = (*jvmti_env)->GetMethodName(jvmti_env, methods[i], &m_name, &m_sig, NULL);
        if (err != JVMTI_ERROR_NONE || m_name == NULL || m_sig == NULL) {
            if (m_name != NULL) {
                (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_name);
            }
            if (m_sig != NULL) {
                (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_sig);
            }
            (*skipped)++;
            continue;
        }

        if (!g_ss.caps_bytecodes) {
            ss_log(SS_LEVEL_DEBUG, "check.bytecodes.skip",
                   "class=%s method=%s desc=%s reason=no_get_bytecodes",
                   class_dot, m_name, m_sig);
            (*skipped)++;
        } else {
            err = (*jvmti_env)->GetBytecodes(jvmti_env, methods[i], &bytecode_count, &bytecodes);
            if (err == JVMTI_ERROR_NONE && bytecodes != NULL && bytecode_count > 0) {
                char sha[SS_SHA256_HEX_SIZE];
                char sha12[13];
                char body[SS_CHECK_BODY_BYTES * 2 + 1];

                ss_sha256_hex_of(bytecodes, (size_t)bytecode_count, sha);
                ss_strlcpy(sha12, sha, sizeof(sha12));
                ss_check_body_hex(bytecodes, bytecode_count, body, sizeof(body));

                ss_log(SS_LEVEL_INFO, "check.bytecodes",
                       "class=%s method=%s desc=%s len=%d sha12=%s body=%s",
                       class_dot, m_name, m_sig, (int)bytecode_count, sha12, body);
                (*line_count)++;
                (void)ss_atomic_inc64(&g_ss.check_bytecodes);
            } else {
                ss_log(SS_LEVEL_DEBUG, "check.bytecodes.skip",
                       "class=%s method=%s desc=%s err=%d errName=%s",
                       class_dot, m_name, m_sig, (int)err, ss_check_error_name(jvmti_env, err));
                (*skipped)++;
                (void)ss_atomic_inc64(&g_ss.check_skipped);
            }
        }

        if (bytecodes != NULL) {
            (void)(*jvmti_env)->Deallocate(jvmti_env, bytecodes);
        }
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_name);
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_sig);
    }

    (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)methods);
}

/* 延迟到点后的主扫描：找类 -> 校验存在性 -> 逐方法回读。 */
static void ss_check_scan(jvmtiEnv *jvmti_env, JNIEnv *env)
{
    char expected[SS_MAX_CHECK_CLASSES][SS_MAX_CLASS_NAME + 8];
    jint total = 0;
    jclass *classes = NULL;
    jvmtiError err;
    int frame_pushed = 0;
    int present = 0;
    int line_count = 0;
    int skipped = 0;
    int cap = ss_check_line_cap();
    int cap_warned = 0;
    int i;

    for (i = 0; i < g_ss_opts.check_class_count; i++) {
        ss_name_to_signature(g_ss_opts.check_classes[i], expected[i], sizeof(expected[i]));
    }

    /* 局部引用帧：GetLoadedClasses 返回的 jclass 是 JNI 局部引用，pop 时统一释放 */
    if (env != NULL && (*env)->PushLocalFrame(env, 16) == 0) {
        frame_pushed = 1;
    }

    err = (*jvmti_env)->GetLoadedClasses(jvmti_env, &total, &classes);
    if (err != JVMTI_ERROR_NONE || classes == NULL) {
        ss_log(SS_LEVEL_WARN, "check.done",
               "ok=0 step=GetLoadedClasses err=%d errName=%s classes=%d present=0 bytecodes=0 skipped=0",
               (int)err, ss_check_error_name(jvmti_env, err), g_ss_opts.check_class_count);
        if (frame_pushed) {
            (void)(*env)->PopLocalFrame(env, NULL);
        }
        return;
    }

    for (i = 0; i < g_ss_opts.check_class_count; i++) {
        jclass found = NULL;
        jint c;

        /* VM 正在退出（VMDeath/OnUnload）时不再调用 JVMTI，避免 dead phase 风险 */
        if (g_ss.shutting_down) {
            break;
        }

        for (c = 0; c < total; c++) {
            char *signature = NULL;

            if ((*jvmti_env)->GetClassSignature(jvmti_env, classes[c], &signature, NULL)
                != JVMTI_ERROR_NONE || signature == NULL) {
                continue;
            }
            if (strcmp(signature, expected[i]) == 0) {
                found = classes[c];
            }
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)signature);
            if (found != NULL) {
                break;
            }
        }

        if (found == NULL) {
            ss_log(SS_LEVEL_WARN, "check.class",
                   "index=%d name=%s present=0", i, g_ss_opts.check_classes[i]);
            continue;
        }
        present++;
        (void)ss_atomic_inc64(&g_ss.check_present);
        ss_check_log_class(jvmti_env, found, i, g_ss_opts.check_classes[i],
                           &line_count, &skipped, &cap_warned, cap);
    }

    (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)classes);
    if (frame_pushed) {
        (void)(*env)->PopLocalFrame(env, NULL);
    }

    if (g_ss.shutting_down) {
        /* VM 正在退出：不再写日志（ss_log 在 dead phase 取线程名不安全） */
        return;
    }
    ss_log(SS_LEVEL_INFO, "check.done",
           "ok=1 classes=%d present=%d bytecodes=%d skipped=%d lineCap=%d loadedTotal=%d",
           g_ss_opts.check_class_count, present, line_count, skipped, cap, (int)total);
}

/* agent 线程入口：先睡 checkDelay 秒（不持锁），到点后回读。 */
static void JNICALL ss_check_thread(jvmtiEnv *jvmti_env, JNIEnv *env, void *arg)
{
    (void)arg;

    if (g_ss_opts.check_delay > 0) {
        ss_sleep_ms((unsigned int)g_ss_opts.check_delay * 1000u);
    }
    if (g_ss.shutting_down) {
        /* VM 正在退出：直接返回，不再调用 JVMTI/写日志 */
        return;
    }
    ss_check_scan(jvmti_env, env);
}

int ss_check_start(jvmtiEnv *jvmti_env)
{
    JNIEnv *env = NULL;
    jthread thread_obj = NULL;
    jvmtiError err;

    if (g_ss_opts.check_class_count <= 0) {
        ss_log(SS_LEVEL_DEBUG, "check.disabled", "reason=notConfigured");
        return 0;
    }
    if (jvmti_env == NULL) {
        ss_log(SS_LEVEL_WARN, "check.disabled", "reason=noJvmtiEnv");
        return -1;
    }
    if (g_ss.check_thread_started) {
        return 0;
    }
    g_ss.check_thread_started = 1;

    /* JVMTI 要求 RunAgentThread 的 thread 参数是新建的 java.lang.Thread 实例 */
    env = ss_check_get_env();
    thread_obj = ss_check_new_thread_obj(env);
    if (thread_obj == NULL) {
        g_ss.check_thread_started = 0;
        ss_log(SS_LEVEL_WARN, "check.disabled", "reason=newThreadObjectFailed");
        return -1;
    }

    ss_log(SS_LEVEL_INFO, "check.start",
           "delay=%d classes=%d maxMethodsPerClass=%d maxLines=%d mode=RunAgentThread",
           g_ss_opts.check_delay, g_ss_opts.check_class_count,
           SS_CHECK_MAX_METHODS, ss_check_line_cap());

    /*
     * RunAgentThread 不需要额外能力位（不在 jvmtiCapabilities 里）；
     * 本调用立即返回（新线程已启动/可能在跑），不阻塞 Attach Listener。
     */
    err = (*jvmti_env)->RunAgentThread(jvmti_env, thread_obj, ss_check_thread, NULL,
                                       JVMTI_THREAD_NORM_PRIORITY);
    if (err != JVMTI_ERROR_NONE) {
        g_ss.check_thread_started = 0;
        ss_log(SS_LEVEL_WARN, "check.disabled",
               "reason=runAgentThreadFailed err=%d errName=%s",
               (int)err, ss_check_error_name(jvmti_env, err));
        return -1;
    }
    return 0;
}
