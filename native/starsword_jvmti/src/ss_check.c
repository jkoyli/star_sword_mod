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
#include "ss_dump.h"
#include "ss_jvmti.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdio.h>
#include <stdlib.h>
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

static int ss_check_append(char **buf, size_t *len, size_t *cap,
                           const char *data, size_t count)
{
    size_t need;
    size_t next;
    char *grown;

    if (count == 0) {
        return 1;
    }
    need = *len + count;
    if (need < *len) {
        return 0;
    }
    if (need > *cap) {
        next = (*cap == 0) ? 4096u : *cap;
        while (next < need) {
            if (next > (size_t)-1 / 2u) {
                return 0;
            }
            next *= 2u;
        }
        grown = (char *)realloc(*buf, next);
        if (grown == NULL) {
            return 0;
        }
        *buf = grown;
        *cap = next;
    }
    memcpy(*buf + *len, data, count);
    *len = need;
    return 1;
}

/*
 * 运行期类方法字节码聚合指纹。实现只读：不 retransform、不 redefine。
 * 聚合文本包含类名、方法数、每个方法的名字/描述符/字节码长度/字节码 SHA-256；
 * 任一方法体被 retransform/redefine 改动，聚合 SHA-256 就会变化。
 */
int ss_check_class_digest(const char *class_dot, char *out_hex, size_t out_size,
                          int *method_count, int *skipped,
                          char *reason, size_t reason_size)
{
    jvmtiEnv *jvmti_env = g_ss.jvmti;
    JNIEnv *env = NULL;
    jclass *classes = NULL;
    jclass found = NULL;
    jmethodID *methods = NULL;
    jint total = 0;
    jint methods_total = 0;
    jint limit = 0;
    jint i;
    jvmtiError err = JVMTI_ERROR_NONE;
    int frame_pushed = 0;
    int ok = 0;
    int skipped_count = 0;
    int methods_with_code = 0;
    char expected[SS_MAX_CLASS_NAME + 8];
    char *sig = NULL;
    char *aggregate = NULL;
    size_t aggregate_len = 0;
    size_t aggregate_cap = 0;
    char header[SS_MAX_CLASS_NAME + 64];
    const char *why = "unknown";

    if (out_hex != NULL && out_size > 0) {
        out_hex[0] = '\0';
    }
    if (reason != NULL && reason_size > 0) {
        reason[0] = '\0';
    }
    if (method_count != NULL) {
        *method_count = 0;
    }
    if (skipped != NULL) {
        *skipped = 0;
    }
    if (class_dot == NULL || class_dot[0] == '\0') {
        why = "bad-class";
        goto done;
    }
    if (out_hex == NULL || out_size < SS_SHA256_HEX_SIZE) {
        why = "out-size";
        goto done;
    }
    if (jvmti_env == NULL || !g_ss.caps_bytecodes) {
        why = "no-get-bytecodes";
        goto done;
    }
    env = ss_check_get_env();
    if (env == NULL) {
        why = "no-jni-env";
        goto done;
    }
    if ((*env)->PushLocalFrame(env, 32) == 0) {
        frame_pushed = 1;
    }

    ss_name_to_signature(class_dot, expected, sizeof(expected));
    err = (*jvmti_env)->GetLoadedClasses(jvmti_env, &total, &classes);
    if (err != JVMTI_ERROR_NONE || classes == NULL) {
        why = "getLoadedClasses";
        goto done;
    }
    for (i = 0; i < total; i++) {
        sig = NULL;
        if ((*jvmti_env)->GetClassSignature(jvmti_env, classes[i], &sig, NULL)
                != JVMTI_ERROR_NONE || sig == NULL) {
            continue;
        }
        if (strcmp(sig, expected) == 0) {
            found = classes[i];
        }
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)sig);
        sig = NULL;
        if (found != NULL) {
            break;
        }
    }
    if (found == NULL) {
        why = "class-not-loaded";
        goto done;
    }

    err = (*jvmti_env)->GetClassMethods(jvmti_env, found, &methods_total, &methods);
    if (err != JVMTI_ERROR_NONE || methods == NULL) {
        why = "getClassMethods";
        goto done;
    }
    limit = (methods_total > SS_CHECK_MAX_METHODS)
            ? SS_CHECK_MAX_METHODS : methods_total;

    snprintf(header, sizeof(header), "C\t%s\t%d\n", class_dot, (int)methods_total);
    if (!ss_check_append(&aggregate, &aggregate_len, &aggregate_cap,
                         header, strlen(header))) {
        why = "alloc";
        goto done;
    }

    for (i = 0; i < limit; i++) {
        char *m_name = NULL;
        char *m_sig = NULL;
        unsigned char *bytecodes = NULL;
        jint bytecode_count = 0;
        char line[SS_MAX_CLASS_NAME * 2 + 128];
        char sha[SS_SHA256_HEX_SIZE];

        err = (*jvmti_env)->GetMethodName(jvmti_env, methods[i], &m_name, &m_sig, NULL);
        if (err != JVMTI_ERROR_NONE || m_name == NULL || m_sig == NULL) {
            if (m_name != NULL) {
                (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_name);
            }
            if (m_sig != NULL) {
                (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_sig);
            }
            skipped_count++;
            why = "getMethodName";
            continue;
        }

        err = (*jvmti_env)->GetBytecodes(jvmti_env, methods[i], &bytecode_count, &bytecodes);
        if (err == JVMTI_ERROR_NONE && bytecodes != NULL && bytecode_count > 0) {
            ss_sha256_hex_of(bytecodes, (size_t)bytecode_count, sha);
            snprintf(line, sizeof(line), "M\t%s\t%s\t%d\t%s\n",
                     m_name, m_sig, (int)bytecode_count, sha);
            methods_with_code++;
        } else {
            snprintf(line, sizeof(line), "M\t%s\t%s\tnocode\n", m_name, m_sig);
            skipped_count++;
        }
        if (!ss_check_append(&aggregate, &aggregate_len, &aggregate_cap,
                             line, strlen(line))) {
            why = "alloc";
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_name);
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_sig);
            if (bytecodes != NULL) {
                (void)(*jvmti_env)->Deallocate(jvmti_env, bytecodes);
            }
            goto done;
        }
        if (bytecodes != NULL) {
            (void)(*jvmti_env)->Deallocate(jvmti_env, bytecodes);
        }
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_name);
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_sig);
    }

    if (methods_total > limit) {
        skipped_count += (int)(methods_total - limit);
    }
    ss_sha256_hex_of(aggregate, aggregate_len, out_hex);
    if (method_count != NULL) {
        *method_count = (int)methods_total;
    }
    if (skipped != NULL) {
        *skipped = skipped_count;
    }
    if (methods_with_code == 0) {
        /* 没有方法体可回读：仍返回稳定指纹，但明确标记，SelfGuard 可据此降级。 */
        why = "no-method-code";
    } else {
        ok = 1;
    }

done:
    if (sig != NULL && jvmti_env != NULL) {
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)sig);
    }
    if (methods != NULL && jvmti_env != NULL) {
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)methods);
    }
    if (classes != NULL && jvmti_env != NULL) {
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)classes);
    }
    if (frame_pushed) {
        (void)(*env)->PopLocalFrame(env, NULL);
    }
    free(aggregate);
    if (!ok) {
        if (out_hex != NULL && out_size > 0) {
            out_hex[0] = '\0';
        }
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, why, reason_size);
        }
    } else if (reason != NULL && reason_size > 0) {
        reason[0] = '\0';
    }
    return ok;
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

/* ========================================================================== */
/* applied 取证请求通道（与 check 共用本文件的类/方法查找与 GetBytecodes 代码） */
/* ========================================================================== */

#define SS_APPLIED_MAX_REQUEST_BYTES 8192u
#define SS_APPLIED_MAX_LINE 512u

static int s_applied_thread_started = 0;
static volatile long long s_applied_requests = 0;
static volatile long long s_applied_ok = 0;
static volatile long long s_applied_fail = 0;

/* 从 key=value 文本里取一个 key 的值；找到返回 1。key 必须位于行首。 */
static int ss_applied_kv(const char *text, const char *key, char *out, size_t out_size)
{
    const char *p = text;
    size_t klen = 0;

    if (out == NULL || out_size == 0u) {
        return 0;
    }
    out[0] = '\0';
    if (text == NULL || key == NULL) {
        return 0;
    }
    klen = strlen(key);
    while (p != NULL && *p != '\0') {
        if (strncmp(p, key, klen) == 0 && p[klen] == '=') {
            const char *value = p + klen + 1;
            const char *end = value;
            size_t n = 0;
            char *trimmed = NULL;

            while (*end != '\0' && *end != '\r' && *end != '\n') {
                end++;
            }
            n = (size_t)(end - value);
            if (n >= out_size) {
                n = out_size - 1u;
            }
            memcpy(out, value, n);
            out[n] = '\0';
            trimmed = ss_trim(out);
            if (trimmed != out) {
                memmove(out, trimmed, strlen(trimmed) + 1u);
            }
            return 1;
        }
        p = strchr(p, '\n');
        if (p == NULL) {
            break;
        }
        p++;
    }
    return 0;
}

/* 写 applied-result.tsv；失败只记 WARN（不能因为结果文件写失败而崩）。 */
static void ss_applied_write_result(const char *path, const char *text)
{
    FILE *f = ss_fopen_utf8(path, "wb");

    if (f == NULL) {
        ss_log(SS_LEVEL_WARN, "applydump.result.fail", "reason=openResultFile");
        return;
    }
    if (text != NULL && text[0] != '\0') {
        (void)fwrite(text, 1u, strlen(text), f);
    }
    (void)fflush(f);
    (void)fclose(f);
}

/*
 * 处理一个请求：找类 → 找方法 → GetBytecodes → ss_dump_emit_applied → 写结果。
 * 返回 1 = applied 字节已落盘；0 = 失败（结果文件里带 reason）。
 */
static int ss_applied_process(jvmtiEnv *jvmti_env, const char *request_path,
                              const char *result_path)
{
    unsigned char *data = NULL;
    size_t data_len = 0;
    char err[128];
    char token[128];
    char class_dot[SS_MAX_CLASS_NAME];
    char method[SS_MAX_CLASS_NAME];
    char desc[SS_MAX_CLASS_NAME];
    char expected[SS_MAX_CLASS_NAME + 8];
    char result[SS_MAX_CLASS_NAME * 2 + 512];
    char *sig = NULL;
    char *m_name = NULL;
    char *m_sig = NULL;
    jclass *classes = NULL;
    jmethodID *methods = NULL;
    jint total = 0;
    jint method_count = 0;
    jclass found = NULL;
    jmethodID target = NULL;
    jint i;
    jint c;
    int frame_pushed = 0;
    int ok = 0;
    const char *reason = "";
    char file[SS_MAX_CLASS_NAME * 2 + 64];
    char sha[SS_SHA256_HEX_SIZE];
    jint bytecode_count = 0;
    unsigned char *bytecodes = NULL;
    jvmtiError jerr = JVMTI_ERROR_NONE;

    file[0] = '\0';
    sha[0] = '\0';
    if (ss_read_file_all(request_path, SS_APPLIED_MAX_REQUEST_BYTES,
                         &data, &data_len, err, sizeof(err)) != 0 || data == NULL) {
        snprintf(result, sizeof(result),
                 "token=-\nok=0\nclass=-\nmethod=-\ndesc=-\nlen=0\nsha12=-\nfile=-\n"
                 "reason=request-unreadable\n");
        ss_applied_write_result(result_path, result);
        return 0;
    }
    /* 保证 NUL 结尾（文件可能没有换行/结尾 0） */
    if (data_len + 1u < SS_APPLIED_MAX_REQUEST_BYTES) {
        data[data_len] = '\0';
    } else {
        data[SS_APPLIED_MAX_REQUEST_BYTES - 1u] = '\0';
    }

    ss_applied_kv((const char *)data, "token", token, sizeof(token));
    ss_applied_kv((const char *)data, "class", class_dot, sizeof(class_dot));
    ss_applied_kv((const char *)data, "method", method, sizeof(method));
    ss_applied_kv((const char *)data, "desc", desc, sizeof(desc));
    if (token[0] == '\0') {
        ss_strlcpy(token, "-", sizeof(token));
    }
    if (desc[0] == '\0') {
        ss_strlcpy(desc, "*", sizeof(desc));
    }
    ss_log(SS_LEVEL_INFO, "applydump.request",
           "token=%s class=%s method=%s desc=%s", token, class_dot, method, desc);

    if (class_dot[0] == '\0' || method[0] == '\0') {
        reason = "bad-request";
        goto done;
    }

    ss_name_to_signature(class_dot, expected, sizeof(expected));

    if (ss_check_get_env() == NULL) {
        reason = "noJniEnv";
        goto done;
    }
    /* 这里只需要一个局部引用帧；处理完统一 pop。 */
    {
        JNIEnv *env = ss_check_get_env();
        if (env != NULL && (*env)->PushLocalFrame(env, 32) == 0) {
            frame_pushed = 1;
        }
    }

    jerr = (*jvmti_env)->GetLoadedClasses(jvmti_env, &total, &classes);
    if (jerr != JVMTI_ERROR_NONE || classes == NULL) {
        reason = "getLoadedClasses";
        goto done;
    }
    for (c = 0; c < total && found == NULL; c++) {
        sig = NULL;
        if ((*jvmti_env)->GetClassSignature(jvmti_env, classes[c], &sig, NULL)
            != JVMTI_ERROR_NONE || sig == NULL) {
            continue;
        }
        if (strcmp(sig, expected) == 0) {
            found = classes[c];
        }
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)sig);
        sig = NULL;
        if (found != NULL) {
            break;
        }
    }
    if (found == NULL) {
        reason = "class-not-loaded";
        goto done;
    }

    jerr = (*jvmti_env)->GetClassMethods(jvmti_env, found, &method_count, &methods);
    if (jerr != JVMTI_ERROR_NONE || methods == NULL) {
        reason = "getClassMethods";
        goto done;
    }
    for (i = 0; i < method_count; i++) {
        m_name = NULL;
        m_sig = NULL;
        if ((*jvmti_env)->GetMethodName(jvmti_env, methods[i], &m_name, &m_sig, NULL)
            != JVMTI_ERROR_NONE || m_name == NULL || m_sig == NULL) {
            if (m_name != NULL) {
                (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_name);
            }
            if (m_sig != NULL) {
                (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_sig);
            }
            continue;
        }
        if (strcmp(m_name, method) == 0
            && (strcmp(desc, "*") == 0 || strcmp(m_sig, desc) == 0)) {
            target = methods[i];
            ss_strlcpy(desc, m_sig, sizeof(desc)); /* "*" 时回报实际描述符 */
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_name);
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_sig);
            m_name = NULL;
            m_sig = NULL;
            break;
        }
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_name);
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)m_sig);
        m_name = NULL;
        m_sig = NULL;
    }
    if (target == NULL) {
        reason = "method-not-found";
        goto done;
    }
    if (!g_ss.caps_bytecodes) {
        reason = "no-get-bytecodes-capability";
        goto done;
    }

    jerr = ss_jv_get_bytecodes(jvmti_env, target, &bytecode_count, &bytecodes);
    if (jerr != JVMTI_ERROR_NONE || bytecodes == NULL || bytecode_count <= 0) {
        reason = "getBytecodes";
        goto done;
    }
    if (ss_dump_emit_applied(class_dot, method, desc, bytecodes, (size_t)bytecode_count,
                             file, sizeof(file), sha, sizeof(sha)) != 1) {
        reason = "dump-failed";
        goto done;
    }
    ok = 1;

done:
    if (bytecodes != NULL) {
        (void)(*jvmti_env)->Deallocate(jvmti_env, bytecodes);
        bytecodes = NULL;
    }
    if (methods != NULL) {
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)methods);
        methods = NULL;
    }
    if (classes != NULL) {
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)classes);
        classes = NULL;
    }
    if (frame_pushed) {
        JNIEnv *env = ss_check_get_env();
        if (env != NULL) {
            (void)(*env)->PopLocalFrame(env, NULL);
        }
    }
    free(data);
    data = NULL;

    if (ok) {
        (void)ss_atomic_inc64(&s_applied_ok);
    } else {
        (void)ss_atomic_inc64(&s_applied_fail);
        if (file[0] == '\0') {
            ss_strlcpy(file, "-", sizeof(file));
        }
    }
    snprintf(result, sizeof(result),
             "token=%s\nok=%d\nclass=%s\nmethod=%s\ndesc=%s\nlen=%d\nsha12=%.12s\nfile=%s\n"
             "reason=%s\n",
             token, ok, class_dot, method, desc,
             ok ? (int)bytecode_count : 0,
             sha[0] == '\0' ? "-" : sha,
             file[0] == '\0' ? "-" : file,
             reason);
    ss_applied_write_result(result_path, result);
    ss_log(SS_LEVEL_INFO, "applydump.result",
           "ok=%d token=%s class=%s method=%s desc=%s len=%d sha12=%.12s file=%s reason=%s",
           ok, token, class_dot, method, desc,
           ok ? (int)bytecode_count : 0, sha[0] == '\0' ? "-" : sha,
           file[0] == '\0' ? "-" : file, reason);
    (void)ss_remove_utf8(request_path);
    return ok;
}

static void JNICALL ss_applied_thread(jvmtiEnv *jvmti_env, JNIEnv *env, void *arg)
{
    char request_path[SS_MAX_PATH + 32];
    char result_path[SS_MAX_PATH + 32];
    unsigned int poll = 250u;

    (void)env;
    (void)arg;
    ss_path_join(request_path, sizeof(request_path), g_ss_opts.dump_dir,
                 "applied-request.tsv");
    ss_path_join(result_path, sizeof(result_path), g_ss_opts.dump_dir,
                 "applied-result.tsv");
    if (g_ss_opts.apply_dump_poll_ms > 0) {
        poll = (unsigned int)g_ss_opts.apply_dump_poll_ms;
    }

    while (!g_ss.shutting_down) {
        ss_sleep_ms(poll);
        if (g_ss.shutting_down) {
            break;
        }
        if (!ss_file_exists(request_path)) {
            continue;
        }
        (void)ss_atomic_inc64(&s_applied_requests);
        (void)ss_applied_process(jvmti_env, request_path, result_path);
    }
}

int ss_applied_start(jvmtiEnv *jvmti_env)
{
    JNIEnv *env = NULL;
    jthread thread_obj = NULL;
    jvmtiError err;

    if (!g_ss_opts.apply_dump) {
        ss_log(SS_LEVEL_DEBUG, "applydump.disabled", "reason=notConfigured");
        return 0;
    }
    if (g_ss_opts.dump_dir[0] == '\0' || !ss_dump_dir_ready()) {
        ss_log(SS_LEVEL_WARN, "applydump.disabled",
               "reason=noDumpDir note=set_dumpDir_to_enable_applied_dump");
        return 0;
    }
    if (jvmti_env == NULL) {
        ss_log(SS_LEVEL_WARN, "applydump.disabled", "reason=noJvmtiEnv");
        return -1;
    }
    if (s_applied_thread_started) {
        return 0;
    }
    s_applied_thread_started = 1;

    env = ss_check_get_env();
    thread_obj = ss_check_new_thread_obj(env);
    if (thread_obj == NULL) {
        s_applied_thread_started = 0;
        ss_log(SS_LEVEL_WARN, "applydump.disabled", "reason=newThreadObjectFailed");
        return -1;
    }

    ss_log(SS_LEVEL_INFO, "applydump.start",
           "dir=%s pollMs=%d mode=RunAgentThread request=applied-request.tsv",
           g_ss_opts.dump_dir, g_ss_opts.apply_dump_poll_ms);
    err = (*jvmti_env)->RunAgentThread(jvmti_env, thread_obj, ss_applied_thread, NULL,
                                       JVMTI_THREAD_NORM_PRIORITY);
    if (err != JVMTI_ERROR_NONE) {
        s_applied_thread_started = 0;
        ss_log(SS_LEVEL_WARN, "applydump.disabled",
               "reason=runAgentThreadFailed err=%d errName=%s",
               (int)err, ss_check_error_name(jvmti_env, err));
        return -1;
    }
    return 0;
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
