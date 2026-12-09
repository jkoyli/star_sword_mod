/*
 * ss_jniops.c — M4：JNI 现场读写执行器实现
 *
 * 设计要点（契约见 PROTOCOL.md §4.6）：
 *  - 目标完全由运行者的 jniops=<TSV> 声明驱动；本文件不含任何真实模组的类/方法/指纹；
 *  - 操作表在 agent 初始化期一次性解析进定长数组（之后只读），不下放热路径；
 *  - 执行在 RunAgentThread 起的独立 agent 线程里延迟进行（jniopsAt 秒），
 *    Agent_OnAttach 立即返回，不阻塞 Attach Listener / Server 线程；
 *  - 延迟之后、执行之前可用 jniopswaitclass 轮询等待目标类全部加载（jniopstries/jniopsinterval
 *    控制轮询次数与间隔），避免"attach 后固定延迟跑一次、目标类还没加载"的白跑；
 *  - 多时刻快照：jniopsrepeat>0 时同一 attach 内按固定间隔重复执行 jniopsrepeatcount 轮
 *    （每轮前记 jniops.run index/atMs、每轮后记 jniops.done run；默认 repeat=0 = 单轮）；
 *  - 类查找用 GetLoadedClasses + GetClassSignature（不用 FindClass：ModLauncher GAME 层
 *    类加载器不一定能从 agent 线程找到目标类），一次扫描复用给该轮所有操作；
 *  - 对象/字符串结果用 JNI 全局引用表保存（按 op 序号索引），执行结束统一 DeleteGlobalRef；
 *  - 每个操作独立容错：JNI 异常一律 ExceptionClear + jniops.op.fail，绝不向 VM 抛异常。
 */
#include "ss_jniops.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#endif

/* ---- 操作种类 ------------------------------------------------------------ */
typedef enum ss_jniop_kind {
    SS_JOP_NONE = 0,
    SS_JOP_GET_STATIC_FIELD,
    SS_JOP_SET_STATIC_FIELD,
    SS_JOP_GET_INSTANCE_FIELD,
    SS_JOP_SET_INSTANCE_FIELD,
    SS_JOP_CALL_STATIC,
    SS_JOP_CALL_INSTANCE
} ss_jniop_kind;

/* ---- 值类型（由 JVM descriptor 推导） ------------------------------------ */
typedef enum ss_valtype {
    SS_VT_VOID = 0,
    SS_VT_BOOL,
    SS_VT_BYTE,
    SS_VT_CHAR,
    SS_VT_SHORT,
    SS_VT_INT,
    SS_VT_LONG,
    SS_VT_FLOAT,
    SS_VT_DOUBLE,
    SS_VT_STRING,
    SS_VT_OBJECT
} ss_valtype;

typedef struct ss_jniop {
    int kind;                            /* ss_jniop_kind */
    char class_dot[SS_MAX_CLASS_NAME];   /* static 操作：类点号名 */
    int ref_id;                          /* instance 操作：对象引用所在 op 序号 */
    char member[SS_MAX_CLASS_NAME];      /* 字段名 / 方法名 */
    char desc[SS_MAX_CLASS_NAME];        /* JVM descriptor */
    int argc;                            /* call* 参数个数 */
    char args[SS_JNIOPS_MAX_ARGS][SS_JNIOPS_ARG_LEN];
} ss_jniop;

static ss_jniop s_ops[SS_JNIOPS_MAX_OPS];
static int s_op_count = 0;
static int s_parse_skipped = 0;

/* attach 参考时刻（ss_jniops_start 里取一次单调毫秒），jniops.run 的 atMs 相对它计算 */
static long long s_attach_ms = 0;

/* JNI 全局引用表：按 op 序号索引（只有返回对象/字符串的 get/call 会占位） */
static jobject s_refs[SS_JNIOPS_MAX_REFS];
static int s_ref_count = 0;

/* 已加载类快照（一次 GetLoadedClasses 复用给全部操作） */
typedef struct ss_jop_scan {
    jvmtiEnv *jvmti;
    jint total;
    jclass *classes;
} ss_jop_scan;

typedef struct ss_jop_ctx {
    jvmtiEnv *jvmti;
    JNIEnv *env;
    ss_jop_scan scan;
    int seq;
} ss_jop_ctx;

/* ---- 前向声明 ------------------------------------------------------------ */
static void JNICALL ss_jniops_thread(jvmtiEnv *jvmti_env, JNIEnv *env, void *arg);
static void ss_jniops_wait(jvmtiEnv *jvmti_env);
static void ss_jniops_run(jvmtiEnv *jvmti_env, JNIEnv *env, int run_index);
static int ss_jniops_sleep_interruptible(long long total_ms);
static int ss_jop_execute(ss_jop_ctx *ctx, const ss_jniop *op);
static int ss_jop_do_field(ss_jop_ctx *ctx, const ss_jniop *op);
static int ss_jop_do_call(ss_jop_ctx *ctx, const ss_jniop *op);

/* ---- 小工具 -------------------------------------------------------------- */

static void ss_jop_trim_inplace(char *s)
{
    char *start = s;
    size_t len = 0;

    if (s == NULL) {
        return;
    }
    while (*start == ' ' || *start == '\t') {
        start++;
    }
    len = strlen(start);
    while (len > 0) {
        char c = start[len - 1];
        if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
            start[--len] = '\0';
        } else {
            break;
        }
    }
    if (start != s) {
        memmove(s, start, len + 1u);
    }
}

/* 按 TAB 切分；返回字段数（<= max_fields；多余部分并入最后一个字段） */
static int ss_jop_split_tabs(char *line, char *fields[], int max_fields)
{
    int n = 0;
    char *p = line;

    if (line == NULL || fields == NULL || max_fields <= 0) {
        return 0;
    }
    while (n < max_fields) {
        char *tab = NULL;

        fields[n++] = p;
        if (n == max_fields) {
            break;
        }
        tab = strchr(p, '\t');
        if (tab == NULL) {
            break;
        }
        *tab = '\0';
        p = tab + 1;
    }
    return n;
}

static const char *ss_jop_kind_name(int kind)
{
    switch (kind) {
    case SS_JOP_GET_STATIC_FIELD: return "getstaticfield";
    case SS_JOP_SET_STATIC_FIELD: return "setstaticfield";
    case SS_JOP_GET_INSTANCE_FIELD: return "getinstancefield";
    case SS_JOP_SET_INSTANCE_FIELD: return "setinstancefield";
    case SS_JOP_CALL_STATIC: return "callstatic";
    case SS_JOP_CALL_INSTANCE: return "callinstance";
    default: return "unknown";
    }
}

static int ss_jop_is_static(int kind)
{
    return (kind == SS_JOP_GET_STATIC_FIELD || kind == SS_JOP_SET_STATIC_FIELD
            || kind == SS_JOP_CALL_STATIC) ? 1 : 0;
}

static int ss_jop_is_get(int kind)
{
    return (kind == SS_JOP_GET_STATIC_FIELD || kind == SS_JOP_GET_INSTANCE_FIELD) ? 1 : 0;
}

/* 把 op 的"对象名"写进日志字段：static = 类点号名；instance = ref:<序号> */
static const char *ss_jop_op_name(const ss_jniop *op, char *buf, size_t buf_size)
{
    if (ss_jop_is_static(op->kind)) {
        return op->class_dot;
    }
    snprintf(buf, buf_size, "ref:%d", op->ref_id);
    return buf;
}

/*
 * 解析 descriptor 里的单个类型。输入指向类型字符，成功返回该类型后的指针并写 *vt；
 * 解析失败返回 NULL。数组按 OBJECT 处理（元素类型被跳过）。
 */
static const char *ss_jop_type_at(const char *desc, ss_valtype *vt)
{
    const char *p = desc;

    if (desc == NULL || vt == NULL) {
        return NULL;
    }
    if (*p == '[') {
        while (*p == '[') {
            p++;
        }
        if (*p == 'L') {
            while (*p != '\0' && *p != ';') {
                p++;
            }
            if (*p != ';') {
                return NULL;
            }
            *vt = SS_VT_OBJECT;
            return p + 1;
        }
        if (*p == 'Z' || *p == 'B' || *p == 'C' || *p == 'S' || *p == 'I'
            || *p == 'J' || *p == 'F' || *p == 'D') {
            *vt = SS_VT_OBJECT;
            return p + 1;
        }
        return NULL;
    }
    switch (*p) {
    case 'V': *vt = SS_VT_VOID;   return p + 1;
    case 'Z': *vt = SS_VT_BOOL;   return p + 1;
    case 'B': *vt = SS_VT_BYTE;   return p + 1;
    case 'C': *vt = SS_VT_CHAR;   return p + 1;
    case 'S': *vt = SS_VT_SHORT;  return p + 1;
    case 'I': *vt = SS_VT_INT;    return p + 1;
    case 'J': *vt = SS_VT_LONG;   return p + 1;
    case 'F': *vt = SS_VT_FLOAT;  return p + 1;
    case 'D': *vt = SS_VT_DOUBLE; return p + 1;
    case 'L': {
        const char *start = p + 1;
        while (*p != '\0' && *p != ';') {
            p++;
        }
        if (*p != ';') {
            return NULL;
        }
        if ((size_t)(p - start) == strlen("java/lang/String")
            && strncmp(start, "java/lang/String", strlen("java/lang/String")) == 0) {
            *vt = SS_VT_STRING;
        } else {
            *vt = SS_VT_OBJECT;
        }
        return p + 1;
    }
    default:
        return NULL;
    }
}

/* 字段 descriptor -> 单个值类型；必须整段消费完 */
static int ss_jop_parse_field_desc(const char *desc, ss_valtype *vt)
{
    const char *next = ss_jop_type_at(desc, vt);

    if (next == NULL || *next != '\0' || *vt == SS_VT_VOID) {
        return -1;
    }
    return 0;
}

/* 方法 descriptor -> 参数类型列表 + 返回类型；返回参数个数（>=0），-1 = 非法 */
static int ss_jop_parse_method_desc(const char *desc, ss_valtype params[SS_JNIOPS_MAX_ARGS],
                                    ss_valtype *ret)
{
    const char *p = desc;
    int count = 0;

    if (desc == NULL || desc[0] != '(') {
        return -1;
    }
    p = desc + 1;
    while (*p != '\0' && *p != ')') {
        ss_valtype vt = SS_VT_VOID;
        const char *next = ss_jop_type_at(p, &vt);

        if (next == NULL || vt == SS_VT_VOID) {
            return -1;
        }
        if (count >= SS_JNIOPS_MAX_ARGS) {
            return -1;
        }
        params[count++] = vt;
        p = next;
    }
    if (*p != ')') {
        return -1;
    }
    p++;
    if (ss_jop_type_at(p, ret) == NULL) {
        return -1;
    }
    return count;
}

static JNIEnv *ss_jop_get_env(void)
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

/* RunAgentThread 要求 thread 参数是新建的 java.lang.Thread 实例（传 NULL 得 INVALID_THREAD） */
static jthread ss_jop_new_thread_obj(JNIEnv *env)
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

/* 清掉挂起异常并尽量取出异常类点号名（取不到就留空），绝不向 VM 抛出 */
static void ss_jop_capture_exception(jvmtiEnv *jvmti_env, JNIEnv *env,
                                     char *out, size_t out_size)
{
    jthrowable threw = NULL;

    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';
    if (env == NULL || !(*env)->ExceptionCheck(env)) {
        return;
    }
    threw = (*env)->ExceptionOccurred(env);
    (void)(*env)->ExceptionClear(env);
    if (threw == NULL) {
        return;
    }
    if (jvmti_env != NULL) {
        jclass cls = (*env)->GetObjectClass(env, threw);
        if (cls != NULL) {
            char *sig = NULL;
            if ((*jvmti_env)->GetClassSignature(jvmti_env, cls, &sig, NULL) == JVMTI_ERROR_NONE
                && sig != NULL) {
                ss_signature_to_dot(sig, out, out_size);
                (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)sig);
            }
            (void)(*env)->DeleteLocalRef(env, cls);
        }
    }
    (void)(*env)->DeleteLocalRef(env, threw);
}

/* 日志：失败（detail 可为空） */
static void ss_jop_log_fail(ss_jop_ctx *ctx, const ss_jniop *op, const char *reason,
                            const char *detail)
{
    char namebuf[64];
    const char *name = ss_jop_op_name(op, namebuf, sizeof(namebuf));

    if (detail != NULL && detail[0] != '\0') {
        ss_log(SS_LEVEL_WARN, "jniops.op.fail",
               "seq=%d op=%s name=%s member=%s desc=%s reason=%s detail=%s",
               ctx->seq, ss_jop_kind_name(op->kind), name, op->member, op->desc,
               reason != NULL ? reason : "unknown", detail);
    } else {
        ss_log(SS_LEVEL_WARN, "jniops.op.fail",
               "seq=%d op=%s name=%s member=%s desc=%s reason=%s",
               ctx->seq, ss_jop_kind_name(op->kind), name, op->member, op->desc,
               reason != NULL ? reason : "unknown");
    }
    (void)ss_atomic_inc64(&g_ss.jniops_failed);
}

/* 日志：成功 */
static void ss_jop_log_ok(ss_jop_ctx *ctx, const ss_jniop *op, const char *result)
{
    char namebuf[64];
    const char *name = ss_jop_op_name(op, namebuf, sizeof(namebuf));

    ss_log(SS_LEVEL_INFO, "jniops.op",
           "seq=%d op=%s name=%s member=%s desc=%s result=%s",
           ctx->seq, ss_jop_kind_name(op->kind), name, op->member, op->desc,
           result != NULL ? result : "none");
    (void)ss_atomic_inc64(&g_ss.jniops_executed);
}

/* 按点号名/斜杠名在已加载类快照里查 jclass；找不到返回 NULL */
static jclass ss_jop_find_class(ss_jop_scan *scan, const char *class_dot)
{
    char want[SS_MAX_CLASS_NAME + 8];
    jint i = 0;

    if (scan == NULL || scan->jvmti == NULL || scan->classes == NULL || class_dot == NULL) {
        return NULL;
    }
    ss_name_to_signature(class_dot, want, sizeof(want));
    for (i = 0; i < scan->total; i++) {
        char *sig = NULL;

        if ((*scan->jvmti)->GetClassSignature(scan->jvmti, scan->classes[i], &sig, NULL)
            != JVMTI_ERROR_NONE || sig == NULL) {
            continue;
        }
        if (strcmp(sig, want) == 0) {
            (void)(*scan->jvmti)->Deallocate(scan->jvmti, (unsigned char *)sig);
            return scan->classes[i];
        }
        (void)(*scan->jvmti)->Deallocate(scan->jvmti, (unsigned char *)sig);
    }
    return NULL;
}

/* 把值 token 转成 jvalue；成功 0，失败 -1 并写 reason */
static int ss_jop_parse_value(ss_jop_ctx *ctx, const char *tok, ss_valtype vt,
                              jvalue *out, const char **reason)
{
    JNIEnv *env = ctx->env;

    *reason = "badValue";
    if (tok == NULL || out == NULL) {
        return -1;
    }
    if (strcmp(tok, "null") == 0) {
        if (vt == SS_VT_STRING || vt == SS_VT_OBJECT) {
            out->l = NULL;
            return 0;
        }
        return -1;
    }
    if (vt == SS_VT_BOOL) {
        if (strcmp(tok, "true") == 0 || strcmp(tok, "bool:true") == 0) {
            out->z = JNI_TRUE;
            return 0;
        }
        if (strcmp(tok, "false") == 0 || strcmp(tok, "bool:false") == 0) {
            out->z = JNI_FALSE;
            return 0;
        }
        return -1;
    }
    if (vt == SS_VT_STRING || vt == SS_VT_OBJECT) {
        const char *payload = NULL;
        jstring str = NULL;

        if (ss_starts_with(tok, "ref:")) {
            int id = ss_parse_int(tok + 4, -1, 0, SS_JNIOPS_MAX_REFS - 1);
            if (id < 0 || id >= SS_JNIOPS_MAX_REFS || s_refs[id] == NULL) {
                *reason = "refInvalid";
                return -1;
            }
            out->l = s_refs[id];
            return 0;
        }
        if (vt != SS_VT_STRING) {
            return -1;
        }
        payload = ss_starts_with(tok, "string:") ? (tok + 7) : tok;
        str = (*env)->NewStringUTF(env, payload);
        if (str == NULL || (*env)->ExceptionCheck(env)) {
            char exc[SS_MAX_CLASS_NAME];
            ss_jop_capture_exception(ctx->jvmti, env, exc, sizeof(exc));
            *reason = "exception";
            return -1;
        }
        out->l = str;
        return 0;
    }
    {
        char *end = NULL;
        const char *payload = tok;

        if (strncmp(tok, "int:", 4) == 0) {
            payload = tok + 4;
            if (vt != SS_VT_INT && vt != SS_VT_BYTE && vt != SS_VT_CHAR && vt != SS_VT_SHORT) {
                return -1;
            }
        } else if (strncmp(tok, "long:", 5) == 0) {
            if (vt != SS_VT_LONG) {
                return -1;
            }
            payload = tok + 5;
        } else if (strncmp(tok, "float:", 6) == 0) {
            if (vt != SS_VT_FLOAT) {
                return -1;
            }
            payload = tok + 6;
        } else if (strncmp(tok, "double:", 7) == 0) {
            if (vt != SS_VT_DOUBLE) {
                return -1;
            }
            payload = tok + 7;
        }
        if (vt == SS_VT_LONG) {
            long long v = strtoll(payload, &end, 10);
            if (end == payload) {
                return -1;
            }
            out->j = (jlong)v;
            return 0;
        }
        if (vt == SS_VT_FLOAT) {
            double v = strtod(payload, &end);
            if (end == payload) {
                return -1;
            }
            out->f = (jfloat)v;
            return 0;
        }
        if (vt == SS_VT_DOUBLE) {
            double v = strtod(payload, &end);
            if (end == payload) {
                return -1;
            }
            out->d = (jdouble)v;
            return 0;
        }
        {
            long v = strtol(payload, &end, 10);
            if (end == payload) {
                return -1;
            }
            if (vt == SS_VT_BYTE) {
                out->b = (jbyte)v;
            } else if (vt == SS_VT_CHAR) {
                out->c = (jchar)v;
            } else if (vt == SS_VT_SHORT) {
                out->s = (jshort)v;
            } else if (vt == SS_VT_INT) {
                out->i = (jint)v;
            } else {
                return -1;
            }
            return 0;
        }
    }
}

/*
 * 把对象结果存进全局引用表并写 repr（`object:<类点号>` / `string:<内容>` / `null`）。
 * ref_slot = op 序号（同一 op 只执行一次）。
 */
static void ss_jop_store_object(ss_jop_ctx *ctx, int ref_slot, jobject value,
                                char *repr, size_t repr_size)
{
    if (value == NULL) {
        ss_strlcpy(repr, "null", repr_size);
        return;
    }
    if (ref_slot >= 0 && ref_slot < SS_JNIOPS_MAX_REFS && s_refs[ref_slot] == NULL) {
        jobject global = (*ctx->env)->NewGlobalRef(ctx->env, value);
        if (global != NULL) {
            s_refs[ref_slot] = global;
            s_ref_count++;
            (void)ss_atomic_inc64(&g_ss.jniops_refs);
        }
    }
    {
        jclass cls = (*ctx->env)->GetObjectClass(ctx->env, value);
        char dot[SS_MAX_CLASS_NAME];
        int is_string = 0;

        dot[0] = '\0';
        if (cls != NULL) {
            char *sig = NULL;
            if ((*ctx->jvmti)->GetClassSignature(ctx->jvmti, cls, &sig, NULL)
                == JVMTI_ERROR_NONE && sig != NULL) {
                ss_signature_to_dot(sig, dot, sizeof(dot));
                if (strcmp(dot, "java.lang.String") == 0) {
                    is_string = 1;
                }
                (void)(*ctx->jvmti)->Deallocate(ctx->jvmti, (unsigned char *)sig);
            }
            (void)(*ctx->env)->DeleteLocalRef(ctx->env, cls);
        }
        if (is_string) {
            const char *utf = (*ctx->env)->GetStringUTFChars(ctx->env, (jstring)value, NULL);
            if (utf != NULL) {
                snprintf(repr, repr_size, "string:%s", utf);
                (*ctx->env)->ReleaseStringUTFChars(ctx->env, (jstring)value, utf);
            } else {
                (void)(*ctx->env)->ExceptionClear(ctx->env);
                ss_strlcpy(repr, "string:?", repr_size);
            }
            return;
        }
        if (dot[0] != '\0') {
            snprintf(repr, repr_size, "object:%s", dot);
        } else {
            ss_strlcpy(repr, "object:?", repr_size);
        }
    }
}

/* 一次扫描里对 static 类 / instance 对象取到 jclass；失败返回 NULL 并写 reason */
static jclass ss_jop_resolve_class(ss_jop_ctx *ctx, const ss_jniop *op,
                                   jobject *out_obj, const char **reason)
{
    *reason = NULL;
    *out_obj = NULL;
    if (ss_jop_is_static(op->kind)) {
        jclass cls = ss_jop_find_class(&ctx->scan, op->class_dot);
        if (cls == NULL) {
            *reason = "classNotFound";
        }
        return cls;
    }
    {
        if (op->ref_id < 0 || op->ref_id >= SS_JNIOPS_MAX_REFS || s_refs[op->ref_id] == NULL) {
            *reason = "refInvalid";
            return NULL;
        }
        *out_obj = s_refs[op->ref_id];
        {
            jclass cls = (*ctx->env)->GetObjectClass(ctx->env, *out_obj);
            if (cls == NULL || (*ctx->env)->ExceptionCheck(ctx->env)) {
                char exc[SS_MAX_CLASS_NAME];
                ss_jop_capture_exception(ctx->jvmti, ctx->env, exc, sizeof(exc));
                *reason = "exception";
                return NULL;
            }
            return cls;
        }
    }
}

/* ---- 字段读写 ------------------------------------------------------------ */

static int ss_jop_do_field(ss_jop_ctx *ctx, const ss_jniop *op)
{
    int is_static = ss_jop_is_static(op->kind);
    int is_get = ss_jop_is_get(op->kind);
    ss_valtype vt = SS_VT_VOID;
    const char *reason = NULL;
    jobject obj = NULL;
    jclass cls = NULL;
    jfieldID fid = NULL;
    char repr[SS_JNIOPS_ARG_LEN];
    char exc[SS_MAX_CLASS_NAME];

    repr[0] = '\0';
    if (ss_jop_parse_field_desc(op->desc, &vt) != 0) {
        ss_jop_log_fail(ctx, op, "unsupportedType", NULL);
        return -1;
    }
    cls = ss_jop_resolve_class(ctx, op, &obj, &reason);
    if (cls == NULL) {
        ss_jop_log_fail(ctx, op, reason != NULL ? reason : "classNotFound", NULL);
        return -1;
    }
    if (is_static) {
        fid = (*ctx->env)->GetStaticFieldID(ctx->env, cls, op->member, op->desc);
    } else {
        fid = (*ctx->env)->GetFieldID(ctx->env, cls, op->member, op->desc);
    }
    if (fid == NULL) {
        ss_jop_capture_exception(ctx->jvmti, ctx->env, exc, sizeof(exc));
        ss_jop_log_fail(ctx, op, "fieldNotFound", exc);
        return -1;
    }

    if (!is_get) {
        jvalue val;

        memset(&val, 0, sizeof(val));
        if (ss_jop_parse_value(ctx, op->args[0], vt, &val, &reason) != 0) {
            ss_jop_log_fail(ctx, op, reason != NULL ? reason : "badValue", op->args[0]);
            return -1;
        }
        if (is_static) {
            switch (vt) {
            case SS_VT_BOOL:   (*ctx->env)->SetStaticBooleanField(ctx->env, cls, fid, val.z); break;
            case SS_VT_BYTE:   (*ctx->env)->SetStaticByteField(ctx->env, cls, fid, val.b); break;
            case SS_VT_CHAR:   (*ctx->env)->SetStaticCharField(ctx->env, cls, fid, val.c); break;
            case SS_VT_SHORT:  (*ctx->env)->SetStaticShortField(ctx->env, cls, fid, val.s); break;
            case SS_VT_INT:    (*ctx->env)->SetStaticIntField(ctx->env, cls, fid, val.i); break;
            case SS_VT_LONG:   (*ctx->env)->SetStaticLongField(ctx->env, cls, fid, val.j); break;
            case SS_VT_FLOAT:  (*ctx->env)->SetStaticFloatField(ctx->env, cls, fid, val.f); break;
            case SS_VT_DOUBLE: (*ctx->env)->SetStaticDoubleField(ctx->env, cls, fid, val.d); break;
            case SS_VT_STRING:
            case SS_VT_OBJECT: (*ctx->env)->SetStaticObjectField(ctx->env, cls, fid, val.l); break;
            default: break;
            }
        } else {
            switch (vt) {
            case SS_VT_BOOL:   (*ctx->env)->SetBooleanField(ctx->env, obj, fid, val.z); break;
            case SS_VT_BYTE:   (*ctx->env)->SetByteField(ctx->env, obj, fid, val.b); break;
            case SS_VT_CHAR:   (*ctx->env)->SetCharField(ctx->env, obj, fid, val.c); break;
            case SS_VT_SHORT:  (*ctx->env)->SetShortField(ctx->env, obj, fid, val.s); break;
            case SS_VT_INT:    (*ctx->env)->SetIntField(ctx->env, obj, fid, val.i); break;
            case SS_VT_LONG:   (*ctx->env)->SetLongField(ctx->env, obj, fid, val.j); break;
            case SS_VT_FLOAT:  (*ctx->env)->SetFloatField(ctx->env, obj, fid, val.f); break;
            case SS_VT_DOUBLE: (*ctx->env)->SetDoubleField(ctx->env, obj, fid, val.d); break;
            case SS_VT_STRING:
            case SS_VT_OBJECT: (*ctx->env)->SetObjectField(ctx->env, obj, fid, val.l); break;
            default: break;
            }
        }
        ss_jop_capture_exception(ctx->jvmti, ctx->env, exc, sizeof(exc));
        if (exc[0] != '\0') {
            ss_jop_log_fail(ctx, op, "exception", exc);
            return -1;
        }
        ss_jop_log_ok(ctx, op, "none");
        return 0;
    }

    /* get：按类型读回并序列化到日志 */
    switch (vt) {
    case SS_VT_BOOL: {
        jboolean v = is_static ? (*ctx->env)->GetStaticBooleanField(ctx->env, cls, fid)
                               : (*ctx->env)->GetBooleanField(ctx->env, obj, fid);
        snprintf(repr, sizeof(repr), "bool:%s", v != JNI_FALSE ? "true" : "false");
        break;
    }
    case SS_VT_BYTE: {
        jbyte v = is_static ? (*ctx->env)->GetStaticByteField(ctx->env, cls, fid)
                            : (*ctx->env)->GetByteField(ctx->env, obj, fid);
        snprintf(repr, sizeof(repr), "int:%d", (int)v);
        break;
    }
    case SS_VT_CHAR: {
        jchar v = is_static ? (*ctx->env)->GetStaticCharField(ctx->env, cls, fid)
                            : (*ctx->env)->GetCharField(ctx->env, obj, fid);
        snprintf(repr, sizeof(repr), "int:%d", (int)v);
        break;
    }
    case SS_VT_SHORT: {
        jshort v = is_static ? (*ctx->env)->GetStaticShortField(ctx->env, cls, fid)
                             : (*ctx->env)->GetShortField(ctx->env, obj, fid);
        snprintf(repr, sizeof(repr), "int:%d", (int)v);
        break;
    }
    case SS_VT_INT: {
        jint v = is_static ? (*ctx->env)->GetStaticIntField(ctx->env, cls, fid)
                           : (*ctx->env)->GetIntField(ctx->env, obj, fid);
        snprintf(repr, sizeof(repr), "int:%d", (int)v);
        break;
    }
    case SS_VT_LONG: {
        jlong v = is_static ? (*ctx->env)->GetStaticLongField(ctx->env, cls, fid)
                            : (*ctx->env)->GetLongField(ctx->env, obj, fid);
        snprintf(repr, sizeof(repr), "long:%lld", (long long)v);
        break;
    }
    case SS_VT_FLOAT: {
        jfloat v = is_static ? (*ctx->env)->GetStaticFloatField(ctx->env, cls, fid)
                             : (*ctx->env)->GetFloatField(ctx->env, obj, fid);
        snprintf(repr, sizeof(repr), "float:%.9g", (double)v);
        break;
    }
    case SS_VT_DOUBLE: {
        jdouble v = is_static ? (*ctx->env)->GetStaticDoubleField(ctx->env, cls, fid)
                              : (*ctx->env)->GetDoubleField(ctx->env, obj, fid);
        snprintf(repr, sizeof(repr), "double:%.17g", (double)v);
        break;
    }
    case SS_VT_STRING:
    case SS_VT_OBJECT: {
        jobject v = is_static ? (*ctx->env)->GetStaticObjectField(ctx->env, cls, fid)
                              : (*ctx->env)->GetObjectField(ctx->env, obj, fid);
        ss_jop_store_object(ctx, ctx->seq, v, repr, sizeof(repr));
        break;
    }
    default:
        ss_jop_log_fail(ctx, op, "unsupportedType", op->desc);
        return -1;
    }
    ss_jop_capture_exception(ctx->jvmti, ctx->env, exc, sizeof(exc));
    if (exc[0] != '\0') {
        ss_jop_log_fail(ctx, op, "exception", exc);
        return -1;
    }
    ss_jop_log_ok(ctx, op, repr);
    return 0;
}

/* ---- 方法调用 ------------------------------------------------------------ */

static int ss_jop_do_call(ss_jop_ctx *ctx, const ss_jniop *op)
{
    int is_static = ss_jop_is_static(op->kind);
    ss_valtype params[SS_JNIOPS_MAX_ARGS];
    ss_valtype ret = SS_VT_VOID;
    jvalue args[SS_JNIOPS_MAX_ARGS];
    int param_count = 0;
    int i = 0;
    const char *reason = NULL;
    jobject obj = NULL;
    jclass cls = NULL;
    jmethodID mid = NULL;
    char repr[SS_JNIOPS_ARG_LEN];
    char exc[SS_MAX_CLASS_NAME];

    repr[0] = '\0';
    memset(params, 0, sizeof(params));
    memset(args, 0, sizeof(args));
    param_count = ss_jop_parse_method_desc(op->desc, params, &ret);
    if (param_count < 0) {
        ss_jop_log_fail(ctx, op, "unsupportedType", op->desc);
        return -1;
    }
    if (param_count != op->argc) {
        ss_jop_log_fail(ctx, op, "badSyntax", "argcMismatch");
        return -1;
    }
    cls = ss_jop_resolve_class(ctx, op, &obj, &reason);
    if (cls == NULL) {
        ss_jop_log_fail(ctx, op, reason != NULL ? reason : "classNotFound", NULL);
        return -1;
    }
    if (is_static) {
        mid = (*ctx->env)->GetStaticMethodID(ctx->env, cls, op->member, op->desc);
    } else {
        mid = (*ctx->env)->GetMethodID(ctx->env, cls, op->member, op->desc);
    }
    if (mid == NULL) {
        ss_jop_capture_exception(ctx->jvmti, ctx->env, exc, sizeof(exc));
        ss_jop_log_fail(ctx, op, "methodNotFound", exc);
        return -1;
    }
    for (i = 0; i < param_count; i++) {
        if (ss_jop_parse_value(ctx, op->args[i], params[i], &args[i], &reason) != 0) {
            char detail[SS_JNIOPS_ARG_LEN + 32];
            snprintf(detail, sizeof(detail), "arg%d:%s", i, op->args[i]);
            ss_jop_log_fail(ctx, op, reason != NULL ? reason : "badValue", detail);
            return -1;
        }
    }

    switch (ret) {
    case SS_VT_VOID:
        if (is_static) {
            (*ctx->env)->CallStaticVoidMethodA(ctx->env, cls, mid, args);
        } else {
            (*ctx->env)->CallVoidMethodA(ctx->env, obj, mid, args);
        }
        break;
    case SS_VT_BOOL: {
        jboolean v = is_static ? (*ctx->env)->CallStaticBooleanMethodA(ctx->env, cls, mid, args)
                               : (*ctx->env)->CallBooleanMethodA(ctx->env, obj, mid, args);
        snprintf(repr, sizeof(repr), "bool:%s", v != JNI_FALSE ? "true" : "false");
        break;
    }
    case SS_VT_BYTE: {
        jbyte v = is_static ? (*ctx->env)->CallStaticByteMethodA(ctx->env, cls, mid, args)
                            : (*ctx->env)->CallByteMethodA(ctx->env, obj, mid, args);
        snprintf(repr, sizeof(repr), "int:%d", (int)v);
        break;
    }
    case SS_VT_CHAR: {
        jchar v = is_static ? (*ctx->env)->CallStaticCharMethodA(ctx->env, cls, mid, args)
                            : (*ctx->env)->CallCharMethodA(ctx->env, obj, mid, args);
        snprintf(repr, sizeof(repr), "int:%d", (int)v);
        break;
    }
    case SS_VT_SHORT: {
        jshort v = is_static ? (*ctx->env)->CallStaticShortMethodA(ctx->env, cls, mid, args)
                             : (*ctx->env)->CallShortMethodA(ctx->env, obj, mid, args);
        snprintf(repr, sizeof(repr), "int:%d", (int)v);
        break;
    }
    case SS_VT_INT: {
        jint v = is_static ? (*ctx->env)->CallStaticIntMethodA(ctx->env, cls, mid, args)
                           : (*ctx->env)->CallIntMethodA(ctx->env, obj, mid, args);
        snprintf(repr, sizeof(repr), "int:%d", (int)v);
        break;
    }
    case SS_VT_LONG: {
        jlong v = is_static ? (*ctx->env)->CallStaticLongMethodA(ctx->env, cls, mid, args)
                            : (*ctx->env)->CallLongMethodA(ctx->env, obj, mid, args);
        snprintf(repr, sizeof(repr), "long:%lld", (long long)v);
        break;
    }
    case SS_VT_FLOAT: {
        jfloat v = is_static ? (*ctx->env)->CallStaticFloatMethodA(ctx->env, cls, mid, args)
                             : (*ctx->env)->CallFloatMethodA(ctx->env, obj, mid, args);
        snprintf(repr, sizeof(repr), "float:%.9g", (double)v);
        break;
    }
    case SS_VT_DOUBLE: {
        jdouble v = is_static ? (*ctx->env)->CallStaticDoubleMethodA(ctx->env, cls, mid, args)
                              : (*ctx->env)->CallDoubleMethodA(ctx->env, obj, mid, args);
        snprintf(repr, sizeof(repr), "double:%.17g", (double)v);
        break;
    }
    case SS_VT_STRING:
    case SS_VT_OBJECT: {
        jobject v = is_static ? (*ctx->env)->CallStaticObjectMethodA(ctx->env, cls, mid, args)
                              : (*ctx->env)->CallObjectMethodA(ctx->env, obj, mid, args);
        ss_jop_store_object(ctx, ctx->seq, v, repr, sizeof(repr));
        break;
    }
    default:
        ss_jop_log_fail(ctx, op, "unsupportedType", op->desc);
        return -1;
    }

    ss_jop_capture_exception(ctx->jvmti, ctx->env, exc, sizeof(exc));
    if (exc[0] != '\0') {
        ss_jop_log_fail(ctx, op, "exception", exc);
        return -1;
    }
    if (ret == SS_VT_VOID) {
        ss_jop_log_ok(ctx, op, "none");
    } else {
        ss_jop_log_ok(ctx, op, repr);
    }
    return 0;
}

static int ss_jop_execute(ss_jop_ctx *ctx, const ss_jniop *op)
{
    switch (op->kind) {
    case SS_JOP_GET_STATIC_FIELD:
    case SS_JOP_SET_STATIC_FIELD:
    case SS_JOP_GET_INSTANCE_FIELD:
    case SS_JOP_SET_INSTANCE_FIELD:
        return ss_jop_do_field(ctx, op);
    case SS_JOP_CALL_STATIC:
    case SS_JOP_CALL_INSTANCE:
        return ss_jop_do_call(ctx, op);
    default:
        ss_jop_log_fail(ctx, op, "badSyntax", "unknownOp");
        return -1;
    }
}

/* ---- 等待类（jniopswaitclass / jniopstries / jniopsinterval） -------------- */

/* 单调毫秒时钟：只用于计算等待耗时（elapsedMs），不读墙钟、不受系统时间回拨影响 */
static long long ss_jop_now_ms(void)
{
#if defined(_WIN32)
    return (long long)GetTickCount64();
#elif defined(CLOCK_MONOTONIC)
    struct timespec ts;

    if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
        return 0;
    }
    return (long long)ts.tv_sec * 1000LL + (long long)(ts.tv_nsec / 1000000L);
#else
    return (long long)time(NULL) * 1000LL;
#endif
}

/*
 * 一轮轮询：GetLoadedClasses + GetClassSignature 判断 wait_sigs 里的类是否全部已加载，
 * 返回本轮已加载的个数（0..want_count）。每轮重新枚举、本轮内释放数组，不跨轮缓存
 * jclass（避免类卸载/引用失效）；本函数不持任何 RawMonitor，不做 malloc。
 */
static int ss_jop_count_loaded(jvmtiEnv *jvmti_env, const char *const wait_sigs[], int want_count)
{
    jint total = 0;
    jclass *classes = NULL;
    unsigned char found[SS_JNIOPS_MAX_WAIT_CLASSES];
    int remaining = 0;
    jint i = 0;
    int f = 0;

    if (jvmti_env == NULL || wait_sigs == NULL || want_count <= 0) {
        return 0;
    }
    if (want_count > SS_JNIOPS_MAX_WAIT_CLASSES) {
        want_count = SS_JNIOPS_MAX_WAIT_CLASSES;
    }
    remaining = want_count;
    memset(found, 0, sizeof(found));

    if ((*jvmti_env)->GetLoadedClasses(jvmti_env, &total, &classes) != JVMTI_ERROR_NONE
        || classes == NULL) {
        if (classes != NULL) {
            (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)classes);
        }
        return 0;
    }
    for (i = 0; i < total && remaining > 0; i++) {
        char *sig = NULL;

        if ((*jvmti_env)->GetClassSignature(jvmti_env, classes[i], &sig, NULL)
            != JVMTI_ERROR_NONE || sig == NULL) {
            continue;
        }
        for (f = 0; f < want_count; f++) {
            if (found[f] == 0 && strcmp(sig, wait_sigs[f]) == 0) {
                found[f] = 1;
                remaining--;
                break;
            }
        }
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)sig);
    }
    (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)classes);
    return want_count - remaining;
}

/*
 * 在 jnioplayat 延迟之后、执行操作之前，等待 jniopswaitclass 声明的类全部加载：
 *  - 轮询间隔 jniopsinterval（毫秒）；
 *  - jniopstries>0：最多轮询 tries 次（等待预算 = tries*interval，先到先算超时）；
 *  - jniopstries=0：按 interval 轮询到 SS_JNIOPS_WAIT_DEFAULT_MS（60s）上限；
 *  - 全部出现 -> `jniops.wait.ok classes=<n> tries=<n> elapsedMs=<n>` 后继续执行操作；
 *  - 超时 -> `jniops.wait.timeout classes=<n> tries=<n> elapsedMs=<n> action=continue`
 *    后继续执行（单条操作自然会 classNotFound 并记 jniops.op.fail）；
 *  - VM 正在退出时直接返回（调用方据此跳过后续操作）。
 * 等待在 jniops agent 线程里做，不持锁、不阻塞 Attach Listener。
 */
static void ss_jniops_wait(jvmtiEnv *jvmti_env)
{
    char sig_buf[SS_JNIOPS_MAX_WAIT_CLASSES][SS_MAX_CLASS_NAME + 8];
    const char *want[SS_JNIOPS_MAX_WAIT_CLASSES];
    int want_count = g_ss_opts.jniops_wait_class_count;
    int interval = g_ss_opts.jniops_interval;
    int tries_limit = g_ss_opts.jniops_tries;
    int tries = 0;
    int loaded = 0;
    int i = 0;
    long long start = 0;
    long long elapsed = 0;

    if (want_count <= 0) {
        return;
    }
    if (want_count > SS_JNIOPS_MAX_WAIT_CLASSES) {
        want_count = SS_JNIOPS_MAX_WAIT_CLASSES;
    }
    /* options 解析已钳过区间，这里再兜底一次（防调用方绕过 options 默认值） */
    if (interval < SS_JNIOPS_INTERVAL_MIN) {
        interval = SS_JNIOPS_INTERVAL_MIN;
    }
    if (interval > SS_JNIOPS_INTERVAL_MAX) {
        interval = SS_JNIOPS_INTERVAL_MAX;
    }
    for (i = 0; i < want_count; i++) {
        ss_name_to_signature(g_ss_opts.jniops_wait_classes[i], sig_buf[i], sizeof(sig_buf[i]));
        want[i] = sig_buf[i];
    }

    start = ss_jop_now_ms();
    for (;;) {
        tries++;
        loaded = ss_jop_count_loaded(jvmti_env, want, want_count);
        elapsed = ss_jop_now_ms() - start;
        if (loaded >= want_count) {
            ss_log(SS_LEVEL_INFO, "jniops.wait.ok",
                   "classes=%d tries=%d elapsedMs=%lld", want_count, tries, elapsed);
            return;
        }
        if (g_ss.shutting_down) {
            return;
        }
        if (tries_limit > 0) {
            if (tries >= tries_limit) {
                break;
            }
        } else if (elapsed >= (long long)SS_JNIOPS_WAIT_DEFAULT_MS) {
            break;
        }
        ss_sleep_ms((unsigned int)interval);
    }
    ss_log(SS_LEVEL_WARN, "jniops.wait.timeout",
           "classes=%d tries=%d elapsedMs=%lld action=continue",
           want_count, tries, elapsed);
}

/* ---- 主执行流程 ---------------------------------------------------------- */

static void ss_jniops_run(jvmtiEnv *jvmti_env, JNIEnv *env, int run_index)
{
    ss_jop_ctx ctx;
    jvmtiError err = JVMTI_ERROR_NONE;
    int frame_pushed = 0;
    int i = 0;
    int ok_ops = 0;
    int failed = 0;

    memset(&ctx, 0, sizeof(ctx));
    ctx.jvmti = jvmti_env;
    ctx.env = env;
    ctx.scan.jvmti = jvmti_env;

    if (env != NULL && (*env)->PushLocalFrame(env, SS_JNIOPS_MAX_OBJECTS + 32) == 0) {
        frame_pushed = 1;
    }

    err = (*jvmti_env)->GetLoadedClasses(jvmti_env, &ctx.scan.total, &ctx.scan.classes);
    if (err != JVMTI_ERROR_NONE || ctx.scan.classes == NULL) {
        ss_log(SS_LEVEL_WARN, "jniops.done",
               "ok=0 step=GetLoadedClasses err=%d ops=%d okOps=0 failed=0 refs=0 loadedTotal=0 run=%d",
               (int)err, s_op_count, run_index);
        if (frame_pushed) {
            (void)(*env)->PopLocalFrame(env, NULL);
        }
        return;
    }

    for (i = 0; i < s_op_count; i++) {
        if (g_ss.shutting_down) {
            break;
        }
        ctx.seq = i;
        if (ss_jop_execute(&ctx, &s_ops[i]) == 0) {
            ok_ops++;
        } else {
            failed++;
        }
    }

    for (i = 0; i < SS_JNIOPS_MAX_REFS; i++) {
        if (s_refs[i] != NULL) {
            (*env)->DeleteGlobalRef(env, s_refs[i]);
            s_refs[i] = NULL;
        }
    }
    (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)ctx.scan.classes);
    if (frame_pushed) {
        (void)(*env)->PopLocalFrame(env, NULL);
    }

    if (g_ss.shutting_down) {
        return;
    }
    ss_log(SS_LEVEL_INFO, "jniops.done",
           "ok=1 ops=%d okOps=%d failed=%d refs=%d loadedTotal=%d run=%d",
           s_op_count, ok_ops, failed, s_ref_count, (int)ctx.scan.total, run_index);
}

/*
 * 轮间睡眠：按 SS_JNIOPS_REPEAT_SLICE_MS 切片，每片后检查 shutting_down，
 * 让 VM 退出（VMDeath/OnUnload）时多轮循环能**立即**停止而不是睡满 repeat。
 * 返回 1 = 睡满（继续下一轮）；0 = 检测到 shutting_down（调用方直接返回）。
 */
static int ss_jniops_sleep_interruptible(long long total_ms)
{
    long long waited = 0;

    while (waited < total_ms) {
        long long slice = total_ms - waited;

        if (slice > (long long)SS_JNIOPS_REPEAT_SLICE_MS) {
            slice = (long long)SS_JNIOPS_REPEAT_SLICE_MS;
        }
        ss_sleep_ms((unsigned int)slice);
        waited += slice;
        if (g_ss.shutting_down) {
            return 0;
        }
    }
    return 1;
}

static void JNICALL ss_jniops_thread(jvmtiEnv *jvmti_env, JNIEnv *env, void *arg)
{
    int count = 1;
    int i = 0;

    (void)arg;

    if (g_ss_opts.jniops_delay > 0) {
        ss_sleep_ms((unsigned int)g_ss_opts.jniops_delay * 1000u);
    }
    if (g_ss.shutting_down) {
        return;
    }
    /* 等待类：在延迟之后、执行操作之前（jniopswaitclass 为空时立即返回）；
     * 多轮执行时只在第一轮之前等一次（等待语义是"批量操作开始前目标类已就绪"）。 */
    ss_jniops_wait(jvmti_env);
    if (g_ss.shutting_down) {
        return;
    }
    /*
     * 多时刻快照（jniopsrepeat/jniopsrepeatcount）：
     *  - repeat=0（默认）时 count 恒为 1，输出/行为与单轮版本完全一致；
     *  - repeat>0 时先执行第 0 轮，之后每 repeat 毫秒执行一轮，共 repeatcount 轮；
     *  - 每轮执行前记 `jniops.run index=<0基> atMs=<相对 attach 的毫秒>`；
     *  - 每轮结束与单轮版本一样释放全局引用并记 `jniops.done`（带 run=<0基>）。
     */
    if (g_ss_opts.jniops_repeat_ms >= SS_JNIOPS_REPEAT_MIN) {
        count = g_ss_opts.jniops_repeat_count;
        if (count < SS_JNIOPS_REPEAT_COUNT_MIN) {
            count = SS_JNIOPS_REPEAT_COUNT_MIN;
        }
        if (count > SS_JNIOPS_REPEAT_COUNT_MAX) {
            count = SS_JNIOPS_REPEAT_COUNT_MAX;
        }
    }
    for (i = 0; i < count; i++) {
        long long at_ms = 0;

        if (g_ss.shutting_down) {
            return;
        }
        at_ms = ss_jop_now_ms() - s_attach_ms;
        if (at_ms < 0) {
            at_ms = 0;
        }
        ss_log(SS_LEVEL_INFO, "jniops.run", "index=%d atMs=%lld", i, at_ms);
        ss_jniops_run(jvmti_env, env, i);
        if (i + 1 >= count) {
            break;
        }
        if (!ss_jniops_sleep_interruptible((long long)g_ss_opts.jniops_repeat_ms)) {
            return;
        }
    }
}

/* ---- 声明文件解析 -------------------------------------------------------- */

/* 解析一行；成功 0（写入 op），跳过 -1 */
static int ss_jop_parse_line(char *line, ss_jniop *op)
{
    char *fields[16];
    int nf = 0;
    int kind = SS_JOP_NONE;
    int i = 0;

    nf = ss_jop_split_tabs(line, fields, (int)(sizeof(fields) / sizeof(fields[0])));
    for (i = 0; i < nf; i++) {
        ss_jop_trim_inplace(fields[i]);
    }
    if (nf < 4) {
        return -1;
    }
    if (strcmp(fields[0], "getstaticfield") == 0) {
        kind = SS_JOP_GET_STATIC_FIELD;
    } else if (strcmp(fields[0], "setstaticfield") == 0) {
        kind = SS_JOP_SET_STATIC_FIELD;
    } else if (strcmp(fields[0], "getinstancefield") == 0) {
        kind = SS_JOP_GET_INSTANCE_FIELD;
    } else if (strcmp(fields[0], "setinstancefield") == 0) {
        kind = SS_JOP_SET_INSTANCE_FIELD;
    } else if (strcmp(fields[0], "callstatic") == 0) {
        kind = SS_JOP_CALL_STATIC;
    } else if (strcmp(fields[0], "callinstance") == 0) {
        kind = SS_JOP_CALL_INSTANCE;
    } else {
        return -1;
    }
    memset(op, 0, sizeof(*op));
    op->kind = kind;
    op->ref_id = -1;

    if (strlen(fields[0]) >= SS_MAX_CLASS_NAME) {
        return -1;
    }
    if (ss_jop_is_static(kind)) {
        if (fields[1][0] == '\0' || strlen(fields[1]) >= SS_MAX_CLASS_NAME) {
            return -1;
        }
        ss_strlcpy(op->class_dot, fields[1], sizeof(op->class_dot));
    } else {
        int id = ss_parse_int(fields[1], -1, 0, SS_JNIOPS_MAX_REFS - 1);
        if (id < 0) {
            return -1;
        }
        op->ref_id = id;
    }
    if (fields[2][0] == '\0' || strlen(fields[2]) >= SS_MAX_CLASS_NAME) {
        return -1;
    }
    if (fields[3][0] == '\0' || strlen(fields[3]) >= SS_MAX_CLASS_NAME) {
        return -1;
    }
    ss_strlcpy(op->member, fields[2], sizeof(op->member));
    ss_strlcpy(op->desc, fields[3], sizeof(op->desc));

    if (kind == SS_JOP_SET_STATIC_FIELD || kind == SS_JOP_SET_INSTANCE_FIELD) {
        if (nf < 5 || fields[4][0] == '\0') {
            return -1;
        }
        op->argc = 1;
        ss_strlcpy(op->args[0], fields[4], sizeof(op->args[0]));
        return 0;
    }
    if (kind == SS_JOP_CALL_STATIC || kind == SS_JOP_CALL_INSTANCE) {
        int argc = nf - 4;
        if (argc > SS_JNIOPS_MAX_ARGS) {
            return -1;
        }
        op->argc = argc;
        for (i = 0; i < argc; i++) {
            ss_strlcpy(op->args[i], fields[4 + i], sizeof(op->args[i]));
        }
        return 0;
    }
    return 0;
}

int ss_jniops_init(const char *file)
{
    FILE *f = NULL;
    char line[SS_JNIOPS_LINE_MAX];
    int line_no = 0;

    s_op_count = 0;
    s_parse_skipped = 0;
    s_ref_count = 0;
    memset(s_ops, 0, sizeof(s_ops));
    memset(s_refs, 0, sizeof(s_refs));

    if (file == NULL || file[0] == '\0') {
        ss_log(SS_LEVEL_INFO, "jniops.disabled", "reason=noJniOpsFile");
        return 0;
    }
    f = ss_fopen_utf8(file, "rb");
    if (f == NULL) {
        ss_log(SS_LEVEL_WARN, "jniops.disabled", "reason=readFailed path=%s", file);
        return -1;
    }
    while (fgets(line, (int)sizeof(line), f) != NULL) {
        char *s = line;
        size_t len = 0;

        line_no++;
        len = strlen(s);
        while (len > 0 && (s[len - 1] == '\n' || s[len - 1] == '\r')) {
            s[--len] = '\0';
        }
        /* 跳过 UTF-8 BOM */
        if (line_no == 1 && len >= 3
            && (unsigned char)s[0] == 0xEFu && (unsigned char)s[1] == 0xBBu
            && (unsigned char)s[2] == 0xBFu) {
            s += 3;
        }
        ss_jop_trim_inplace(s);
        if (s[0] == '\0' || s[0] == '#') {
            continue;
        }
        if (s_op_count >= SS_JNIOPS_MAX_OPS) {
            s_parse_skipped++;
            continue;
        }
        if (ss_jop_parse_line(s, &s_ops[s_op_count]) != 0) {
            s_parse_skipped++;
            ss_log(SS_LEVEL_DEBUG, "jniops.parse.badline", "line=%d", line_no);
            continue;
        }
        s_op_count++;
    }
    fclose(f);

    if (s_op_count == 0) {
        ss_log(SS_LEVEL_WARN, "jniops.disabled", "reason=noOps path=%s skipped=%d",
               file, s_parse_skipped);
        return 0;
    }
    ss_log(SS_LEVEL_INFO, "jniops.config", "file=%s ops=%d skipped=%d delay=%d",
           file, s_op_count, s_parse_skipped, g_ss_opts.jniops_delay);
    return 0;
}

int ss_jniops_start(jvmtiEnv *jvmti_env)
{
    JNIEnv *env = NULL;
    jthread thread_obj = NULL;
    jvmtiError err = JVMTI_ERROR_NONE;

    if (s_op_count <= 0) {
        /* 未配置 / 空文件时 ss_jniops_init 已记 jniops.disabled，这里不再重复 */
        return 0;
    }
    if (jvmti_env == NULL) {
        ss_log(SS_LEVEL_WARN, "jniops.disabled", "reason=noJvmtiEnv");
        return -1;
    }
    if (g_ss.jniops_thread_started) {
        return 0;
    }
    g_ss.jniops_thread_started = 1;

    env = ss_jop_get_env();
    thread_obj = ss_jop_new_thread_obj(env);
    if (thread_obj == NULL) {
        g_ss.jniops_thread_started = 0;
        ss_log(SS_LEVEL_WARN, "jniops.disabled", "reason=newThreadObjectFailed");
        return -1;
    }

    ss_log(SS_LEVEL_INFO, "jniops.start",
           "delay=%d ops=%d mode=RunAgentThread waitClasses=%d tries=%d intervalMs=%d "
           "repeatMs=%d repeatCount=%d",
           g_ss_opts.jniops_delay, s_op_count, g_ss_opts.jniops_wait_class_count,
           g_ss_opts.jniops_tries, g_ss_opts.jniops_interval,
           g_ss_opts.jniops_repeat_ms, g_ss_opts.jniops_repeat_count);

    /* jniops.run 的 atMs 以"启动执行线程（attach / post-init）"为参考点 */
    s_attach_ms = ss_jop_now_ms();

    err = (*jvmti_env)->RunAgentThread(jvmti_env, thread_obj, ss_jniops_thread, NULL,
                                      JVMTI_THREAD_NORM_PRIORITY);
    if (err != JVMTI_ERROR_NONE) {
        g_ss.jniops_thread_started = 0;
        ss_log(SS_LEVEL_WARN, "jniops.disabled",
               "reason=runAgentThreadFailed err=%d", (int)err);
        return -1;
    }
    return 0;
}
