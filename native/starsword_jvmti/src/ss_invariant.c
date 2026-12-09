/*
 * ss_invariant.c — M-E-b：结构/事件不变量周期检测实现
 *
 * 设计要点：
 *  - 条目表在 agent 初始化期一次性解析进定长数组（之后只读），执行全在 RunAgentThread
 *    起的独立 agent 线程里（hook 热路径零成本）；
 *  - probe 的 op 名/参数/值编码沿用 PROTOCOL §4.6 的 jniops 约定（getstaticfield /
 *    getinstancefield / callstatic / callinstance；本模块只做只读探测，set* 记 badProbe），
 *    但为了"跨行表达结构路径"扩展了 `save=<别名>` / `name=ref:<别名>` / 参数 `ref:<别名>`；
 *  - 类查找用 GetLoadedClasses + GetClassSignature（不用 FindClass：ModLauncher GAME 层
 *    类加载器不一定能从 agent 线程解析目标类）；一轮只扫一次类快照；
 *  - 对象中间结果用**当轮 JNI 局部引用**保存（PushLocalFrame，一轮结束统一释放），
 *    不建全局引用、不跨轮缓存，避免类卸载/引用失效；
 *  - 每行独立容错：JNI 异常一律 ExceptionClear + `invariant.error`，继续下一行，绝不崩 JVM；
 *  - drift/recovered 只在**状态翻转**时记（避免每轮刷屏）；`invariant.tick` 每轮汇总，
 *    并带 hookCallbacks/patchApplies/watchdogTicks 健康计数器。
 */
#include "ss_invariant.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* ---- 操作种类（只读探测 + M-E-c 恢复写动作；与 PROTOCOL §4.6/§4.9 的 op 名一致） -- */
enum ss_inv_op {
    SS_INV_OP_NONE = 0,
    SS_INV_OP_GET_STATIC_FIELD,
    SS_INV_OP_GET_INSTANCE_FIELD,
    SS_INV_OP_CALL_STATIC,
    SS_INV_OP_CALL_INSTANCE,
    SS_INV_OP_SET_STATIC_FIELD,      /* M-E-c：仅 restore spec 允许 */
    SS_INV_OP_SET_INSTANCE_FIELD     /* M-E-c：仅 restore spec 允许 */
};

/* ---- matcher ------------------------------------------------------------- */
enum ss_inv_matcher {
    SS_INV_M_EQUALS = 0,
    SS_INV_M_NOT_EQUALS,
    SS_INV_M_CONTAINS,
    SS_INV_M_NOT_CONTAINS,
    SS_INV_M_PRESENT,
    SS_INV_M_ABSENT,
    SS_INV_M_REGEX
};

/* ---- 条目状态 ------------------------------------------------------------ */
enum ss_inv_state {
    SS_INV_ST_UNKNOWN = 0,
    SS_INV_ST_OK,
    SS_INV_ST_DRIFT,
    SS_INV_ST_ERROR
};

/* ---- 值类型（由 JVM descriptor 推导，与 jniops 的 result 编码一致） -------- */
typedef enum ss_inv_vt {
    SS_INV_VT_VOID = 0,
    SS_INV_VT_BOOL,
    SS_INV_VT_BYTE,
    SS_INV_VT_CHAR,
    SS_INV_VT_SHORT,
    SS_INV_VT_INT,
    SS_INV_VT_LONG,
    SS_INV_VT_FLOAT,
    SS_INV_VT_DOUBLE,
    SS_INV_VT_STRING,
    SS_INV_VT_OBJECT
} ss_inv_vt;

/* ---- M-E-c 恢复动作（restore 列；与 probe 同语法） ------------------------ */
typedef struct ss_inv_restore_action {
    int  op;                                    /* SS_INV_OP_SET_* / CALL_* */
    char class_dot[SS_MAX_CLASS_NAME];          /* static 动作的目标类 */
    char ref_alias[SS_INVARIANT_NAME_LEN];      /* instance 动作的对象别名（name=ref:<别名>） */
    char member[SS_MAX_CLASS_NAME];             /* 字段名 / 方法名 */
    char desc[SS_MAX_CLASS_NAME];               /* JVM descriptor */
    int  argc;                                  /* call* 参数个数（set* 固定 1：value） */
    char args[SS_JNIOPS_MAX_ARGS][SS_JNIOPS_ARG_LEN]; /* set: args[0]=value；call: a0.. */
    unsigned int arg_baseline_mask;             /* bit i = args[i] 是 `baseline`（取本行基线值） */
} ss_inv_restore_action;

/* ---- 基线捕获用的探测上下文（M-E-c） ------------------------------------- */
typedef struct ss_inv_capture {
    int  want_object;      /* 1 = 本次探测若返回对象/字符串，需捕获全局引用 */
    int  was_object;       /* 探测结果是否为对象/字符串 */
    jobject global;        /* 捕获到的对象全局引用（NULL = 结果 null 或未捕获） */
} ss_inv_capture;

typedef struct ss_invariant_entry {
    char name[SS_INVARIANT_NAME_LEN];       /* 列 1：不变量名（日志 name=） */
    int  op;                                /* ss_inv_op */
    char class_dot[SS_MAX_CLASS_NAME];      /* static op 的类点号名 */
    char ref_alias[SS_INVARIANT_NAME_LEN];  /* instance op 的对象别名（name=ref:<别名>） */
    char member[SS_MAX_CLASS_NAME];         /* 字段名 / 方法名 */
    char desc[SS_MAX_CLASS_NAME];           /* JVM descriptor */
    int  argc;                              /* call* 参数个数 */
    char args[SS_JNIOPS_MAX_ARGS][SS_JNIOPS_ARG_LEN];
    char save_alias[SS_INVARIANT_NAME_LEN]; /* 可选：本行对象结果命名（save=<别名>） */
    int  matcher;                           /* ss_inv_matcher */
    char expected[SS_INVARIANT_VALUE_LEN];  /* 列 4：期望字符串（present/absent 可空） */
    int  once;                              /* 可选 flags 列含 once：只检查第一轮 */
    int  line_no;                           /* 来源行号（仅日志） */
    /* M-E-c：restore 动作（列 6；0 个 = 只检测不恢复） */
    int  restore_action_count;
    ss_inv_restore_action restore_actions[SS_INVARIANT_MAX_RESTORE_ACTIONS];
    /* M-E-c：首次成功探测捕获的基线（标量存 repr，对象/字符串存全局引用） */
    int  baseline_captured;
    ss_inv_vt baseline_vt;
    char baseline_repr[SS_INVARIANT_VALUE_LEN];
    jobject baseline_global;                /* 全局引用（仅 OBJECT/STRING；NULL 表示 null） */
    /* M-E-c：恢复状态机 */
    int  restore_attempts;                  /* 已执行恢复次数（含成功/失败） */
    int  restore_fail_streak;               /* 连续恢复失败次数 */
    int  restore_limit_hit;                 /* 1 = 已达到上限，停止该行恢复 */
    /* 运行期检测状态（只被 unique invariant 线程读写） */
    int  state;                             /* ss_inv_state */
    char last_actual[SS_INVARIANT_VALUE_LEN];
    char prev_actual[SS_INVARIANT_VALUE_LEN];
} ss_invariant_entry;

/* ---- 命名 ref 表（当轮有效，存 JNI 局部引用） ----------------------------- */
typedef struct ss_inv_alias {
    char name[SS_INVARIANT_NAME_LEN];
    jobject obj;
} ss_inv_alias;

typedef struct ss_inv_ctx {
    jvmtiEnv *jvmti;
    JNIEnv *env;
    jint total;
    jclass *classes;
    ss_inv_alias aliases[SS_INVARIANT_MAX_REFS];
    int alias_count;
    const char *reason;   /* 当前探测失败原因（notFound/exception/refInvalid/badProbe/...） */
    ss_inv_capture *capture; /* M-E-c：非 NULL 时捕获本次探测的对象结果（基线用） */
} ss_inv_ctx;

/* ---- 模块状态（初始化期写，之后只读） ------------------------------------ */
static ss_invariant_entry s_entries[SS_INVARIANT_MAX_ENTRIES];
static int s_entry_count = 0;
static int s_parse_skipped = 0;

/* 日志安全化缓冲：日志字段值不得含空格/引号（PROTOCOL §3.2） */
#define SS_INV_SAFE_LEN (SS_INVARIANT_VALUE_LEN + SS_INVARIANT_NAME_LEN + 8)

/* ---- 前向声明 ------------------------------------------------------------ */
static void JNICALL ss_inv_thread(jvmtiEnv *jvmti_env, JNIEnv *env, void *arg);
static void ss_inv_round(jvmtiEnv *jvmti_env, JNIEnv *env);
static int ss_inv_match_final(const ss_invariant_entry *e, const char *actual);
static JNIEnv *ss_inv_get_env(void);
static jthread ss_inv_new_thread_obj(JNIEnv *env);

/* ---- 小工具：字符串 / 切分 / 日志安全化 ---------------------------------- */

static char *ss_inv_trim(char *s)
{
    char *start = s;
    size_t len = 0;

    if (s == NULL) {
        return NULL;
    }
    while (*start == ' ' || *start == '\t' || *start == '\r' || *start == '\n') {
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
    return start;
}

/* 按 TAB 切分（最多 max_fields 个，多余并入最后一个字段）；返回字段数。 */
static int ss_inv_split_tabs(char *line, char *fields[], int max_fields)
{
    int n = 0;
    char *p = line;
    char *tab = NULL;

    if (line == NULL || fields == NULL || max_fields <= 0) {
        return 0;
    }
    while (n < max_fields) {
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

/* 把值里可能破坏日志行格式的字符替换为 '_'（空格/引号/控制字符）。 */
static void ss_inv_safe(const char *in, char *out, size_t out_size)
{
    size_t i = 0;

    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';
    if (in == NULL) {
        return;
    }
    for (i = 0; in[i] != '\0' && i + 1 < out_size; i++) {
        unsigned char c = (unsigned char)in[i];
        if (c <= 0x20u || c == '"' || c == '\\' || c == 0x7Fu) {
            out[i] = '_';
        } else {
            out[i] = (char)c;
        }
    }
    out[i] = '\0';
}

/* ---- 值类型解析（与 jniops 的 descriptor 约定一致） ----------------------- */

/* 从 desc 当前位置解析一个类型；成功返回 0 并把 next 指到该类型之后。 */
static int ss_inv_type_at(const char *desc, const char **next, ss_inv_vt *out)
{
    const char *p = desc;

    if (desc == NULL || out == NULL) {
        return -1;
    }
    switch (*p) {
    case 'Z': *out = SS_INV_VT_BOOL; p++; break;
    case 'B': *out = SS_INV_VT_BYTE; p++; break;
    case 'C': *out = SS_INV_VT_CHAR; p++; break;
    case 'S': *out = SS_INV_VT_SHORT; p++; break;
    case 'I': *out = SS_INV_VT_INT; p++; break;
    case 'J': *out = SS_INV_VT_LONG; p++; break;
    case 'F': *out = SS_INV_VT_FLOAT; p++; break;
    case 'D': *out = SS_INV_VT_DOUBLE; p++; break;
    case 'V': *out = SS_INV_VT_VOID; p++; break;
    case 'L':
        p = strchr(p, ';');
        if (p == NULL) {
            return -1;
        }
        p++;
        *out = (strncmp(desc, "Ljava/lang/String;", 18) == 0) ? SS_INV_VT_STRING : SS_INV_VT_OBJECT;
        break;
    case '[':
        while (*p == '[') {
            p++;
        }
        if (*p == 'L') {
            p = strchr(p, ';');
            if (p == NULL) {
                return -1;
            }
            p++;
        } else if (*p != '\0') {
            p++;
        } else {
            return -1;
        }
        *out = SS_INV_VT_OBJECT;
        break;
    default:
        return -1;
    }
    if (next != NULL) {
        *next = p;
    }
    return 0;
}

/* 字段 descriptor：必须恰好一个类型。 */
static int ss_inv_field_desc(const char *desc, ss_inv_vt *out)
{
    const char *p = NULL;

    if (ss_inv_type_at(desc, &p, out) != 0) {
        return -1;
    }
    if (p == NULL || *p != '\0') {
        return -1;
    }
    return 0;
}

/* 方法 descriptor "(params)ret"：返回参数个数（-1 = 非法），ret 写回出参。 */
static int ss_inv_method_desc(const char *desc, ss_inv_vt params[], ss_inv_vt *ret)
{
    const char *p = desc;
    int n = 0;

    if (desc == NULL || desc[0] != '(') {
        return -1;
    }
    p++;
    while (*p != '\0' && *p != ')') {
        ss_inv_vt vt;
        if (n >= SS_JNIOPS_MAX_ARGS) {
            return -1;
        }
        if (ss_inv_type_at(p, &p, &vt) != 0) {
            return -1;
        }
        params[n++] = vt;
    }
    if (*p != ')') {
        return -1;
    }
    p++;
    if (ss_inv_type_at(p, &p, ret) != 0) {
        return -1;
    }
    if (*p != '\0') {
        return -1;
    }
    return n;
}

/* ---- 类查找 / 异常隔离 --------------------------------------------------- */

/* 当前线程 JNIEnv（失败返回 NULL，不抛异常）。 */
static JNIEnv *ss_inv_get_env(void)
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
static jthread ss_inv_new_thread_obj(JNIEnv *env)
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

/*
 * 抓取并清除当前挂起的 JNI 异常；返回 1 = 曾挂起异常（已 clear），0 = 无。
 * 只在 agent 线程调用，绝不让异常扩散到 VM。
 */
static int ss_inv_capture_exception(ss_inv_ctx *ctx)
{
    if (ctx == NULL || ctx->env == NULL) {
        return 0;
    }
    if (!(*ctx->env)->ExceptionCheck(ctx->env)) {
        return 0;
    }
    (*ctx->env)->ExceptionClear(ctx->env);
    return 1;
}

/* 一轮类快照里按点号内部名查 jclass；找不到返回 NULL（不抛异常）。 */
static jclass ss_inv_find_class(ss_inv_ctx *ctx, const char *class_dot)
{
    char want[SS_MAX_CLASS_NAME + 8];
    jint i = 0;

    if (ctx == NULL || ctx->jvmti == NULL || class_dot == NULL || class_dot[0] == '\0') {
        return NULL;
    }
    ss_name_to_signature(class_dot, want, sizeof(want));
    for (i = 0; i < ctx->total; i++) {
        char *sig = NULL;

        if ((*ctx->jvmti)->GetClassSignature(ctx->jvmti, ctx->classes[i], &sig, NULL)
            != JVMTI_ERROR_NONE || sig == NULL) {
            continue;
        }
        if (strcmp(sig, want) == 0) {
            (void)(*ctx->jvmti)->Deallocate(ctx->jvmti, (unsigned char *)sig);
            return ctx->classes[i];
        }
        (void)(*ctx->jvmti)->Deallocate(ctx->jvmti, (unsigned char *)sig);
    }
    return NULL;
}

/* ---- 命名 ref 表 --------------------------------------------------------- */

static jobject ss_inv_alias_get(ss_inv_ctx *ctx, const char *name)
{
    int i = 0;

    if (ctx == NULL || name == NULL || name[0] == '\0') {
        return NULL;
    }
    for (i = 0; i < ctx->alias_count; i++) {
        if (strcmp(ctx->aliases[i].name, name) == 0) {
            return ctx->aliases[i].obj;
        }
    }
    return NULL;
}

/* 保存一个对象结果；同名覆盖（后值生效）。obj 为 NULL 时保存 "null" 语义（不占槽）。 */
static void ss_inv_alias_set(ss_inv_ctx *ctx, const char *name, jobject obj)
{
    int i = 0;

    if (ctx == NULL || name == NULL || name[0] == '\0' || obj == NULL) {
        return;
    }
    for (i = 0; i < ctx->alias_count; i++) {
        if (strcmp(ctx->aliases[i].name, name) == 0) {
            ctx->aliases[i].obj = obj;
            return;
        }
    }
    if (ctx->alias_count >= SS_INVARIANT_MAX_REFS) {
        return;
    }
    ss_strlcpy(ctx->aliases[ctx->alias_count].name, name,
               sizeof(ctx->aliases[ctx->alias_count].name));
    ctx->aliases[ctx->alias_count].obj = obj;
    ctx->alias_count++;
}

/* ---- 值编码（与 PROTOCOL §4.6 result= 完全一致） ------------------------- */

/* 对象值 → `null` / `string:<内容>` / `object:<点号类名>`。 */
static void ss_inv_format_object(ss_inv_ctx *ctx, jobject value, char *out, size_t out_size)
{
    jclass cls = NULL;
    char dot[SS_MAX_CLASS_NAME];

    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';
    if (value == NULL) {
        ss_strlcpy(out, "null", out_size);
        return;
    }
    cls = (*ctx->env)->GetObjectClass(ctx->env, value);
    if (cls == NULL) {
        (void)ss_inv_capture_exception(ctx);
        ss_strlcpy(out, "object:?", out_size);
        return;
    }
    dot[0] = '\0';
    {
        char *sig = NULL;
        if ((*ctx->jvmti)->GetClassSignature(ctx->jvmti, cls, &sig, NULL)
            == JVMTI_ERROR_NONE && sig != NULL) {
            ss_signature_to_dot(sig, dot, sizeof(dot));
            (void)(*ctx->jvmti)->Deallocate(ctx->jvmti, (unsigned char *)sig);
        }
        (void)(*ctx->env)->DeleteLocalRef(ctx->env, cls);
    }
    if (strcmp(dot, "java.lang.String") == 0) {
        const char *utf = (*ctx->env)->GetStringUTFChars(ctx->env, (jstring)value, NULL);
        if (utf != NULL) {
            snprintf(out, out_size, "string:%s", utf);
            (*ctx->env)->ReleaseStringUTFChars(ctx->env, (jstring)value, utf);
        } else {
            (void)ss_inv_capture_exception(ctx);
            ss_strlcpy(out, "string:?", out_size);
        }
        return;
    }
    if (dot[0] != '\0') {
        snprintf(out, out_size, "object:%s", dot);
    } else {
        ss_strlcpy(out, "object:?", out_size);
    }
}

/*
 * 把一个参数 token 转成 jvalue；成功 0，失败 -1 并写 ctx->reason。
 * 编码与 jniops 一致：bool:/int:/long:/float:/double:/string:/null/ref:<别名>。
 */
static int ss_inv_parse_value(ss_inv_ctx *ctx, const char *tok, ss_inv_vt vt, jvalue *out)
{
    JNIEnv *env = ctx->env;

    ctx->reason = "badProbe";
    if (tok == NULL || out == NULL) {
        return -1;
    }
    if (strcmp(tok, "null") == 0) {
        if (vt == SS_INV_VT_STRING || vt == SS_INV_VT_OBJECT) {
            out->l = NULL;
            return 0;
        }
        return -1;
    }
    if (ss_starts_with(tok, "ref:")) {
        jobject obj = NULL;
        if (vt != SS_INV_VT_STRING && vt != SS_INV_VT_OBJECT) {
            return -1;
        }
        obj = ss_inv_alias_get(ctx, tok + 4);
        if (obj == NULL) {
            ctx->reason = "refInvalid";
            return -1;
        }
        out->l = obj;
        return 0;
    }
    if (vt == SS_INV_VT_BOOL) {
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
    if (vt == SS_INV_VT_STRING || vt == SS_INV_VT_OBJECT) {
        const char *payload = NULL;
        jstring str = NULL;

        if (vt != SS_INV_VT_STRING) {
            return -1; /* 其它对象类型只能用 ref:/null */
        }
        payload = ss_starts_with(tok, "string:") ? (tok + 7) : tok;
        str = (*env)->NewStringUTF(env, payload);
        if (str == NULL || ss_inv_capture_exception(ctx)) {
            ctx->reason = "exception";
            return -1;
        }
        out->l = str;
        return 0;
    }
    {
        const char *payload = tok;
        char *end = NULL;

        if (strncmp(tok, "int:", 4) == 0) {
            payload = tok + 4;
        } else if (strncmp(tok, "long:", 5) == 0) {
            payload = tok + 5;
        } else if (strncmp(tok, "float:", 6) == 0) {
            payload = tok + 6;
        } else if (strncmp(tok, "double:", 7) == 0) {
            payload = tok + 7;
        }
        if (vt == SS_INV_VT_LONG) {
            long long v = strtoll(payload, &end, 10);
            if (end == payload) {
                return -1;
            }
            out->j = (jlong)v;
            return 0;
        }
        if (vt == SS_INV_VT_FLOAT) {
            double v = strtod(payload, &end);
            if (end == payload) {
                return -1;
            }
            out->f = (jfloat)v;
            return 0;
        }
        if (vt == SS_INV_VT_DOUBLE) {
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
            if (vt == SS_INV_VT_BYTE) {
                out->b = (jbyte)v;
            } else if (vt == SS_INV_VT_CHAR) {
                out->c = (jchar)v;
            } else if (vt == SS_INV_VT_SHORT) {
                out->s = (jshort)v;
            } else if (vt == SS_INV_VT_INT) {
                out->i = (jint)v;
            } else {
                return -1;
            }
            return 0;
        }
    }
}

/* ---- 只读探测：字段 ------------------------------------------------------ */

/* 读一个字段；成功 0（actual 写回），失败 -1（ctx->reason 写回）。 */
static int ss_inv_get_field(ss_inv_ctx *ctx, jclass cls, jobject obj, int is_static,
                            const ss_invariant_entry *e, char *actual, size_t actual_size)
{
    ss_inv_vt vt = SS_INV_VT_VOID;
    jfieldID fid = NULL;

    if (ss_inv_field_desc(e->desc, &vt) != 0) {
        ctx->reason = "badProbe";
        return -1;
    }
    if (vt == SS_INV_VT_VOID) {
        ctx->reason = "badProbe";
        return -1;
    }
    fid = is_static ? (*ctx->env)->GetStaticFieldID(ctx->env, cls, e->member, e->desc)
                    : (*ctx->env)->GetFieldID(ctx->env, cls, e->member, e->desc);
    if (fid == NULL) {
        (void)ss_inv_capture_exception(ctx);
        ctx->reason = "notFound";
        return -1;
    }
    switch (vt) {
    case SS_INV_VT_BOOL: {
        jboolean v = is_static ? (*ctx->env)->GetStaticBooleanField(ctx->env, cls, fid)
                               : (*ctx->env)->GetBooleanField(ctx->env, obj, fid);
        snprintf(actual, actual_size, "bool:%s", v != JNI_FALSE ? "true" : "false");
        break;
    }
    case SS_INV_VT_BYTE: {
        jbyte v = is_static ? (*ctx->env)->GetStaticByteField(ctx->env, cls, fid)
                            : (*ctx->env)->GetByteField(ctx->env, obj, fid);
        snprintf(actual, actual_size, "int:%d", (int)v);
        break;
    }
    case SS_INV_VT_CHAR: {
        jchar v = is_static ? (*ctx->env)->GetStaticCharField(ctx->env, cls, fid)
                            : (*ctx->env)->GetCharField(ctx->env, obj, fid);
        snprintf(actual, actual_size, "int:%d", (int)v);
        break;
    }
    case SS_INV_VT_SHORT: {
        jshort v = is_static ? (*ctx->env)->GetStaticShortField(ctx->env, cls, fid)
                             : (*ctx->env)->GetShortField(ctx->env, obj, fid);
        snprintf(actual, actual_size, "int:%d", (int)v);
        break;
    }
    case SS_INV_VT_INT: {
        jint v = is_static ? (*ctx->env)->GetStaticIntField(ctx->env, cls, fid)
                           : (*ctx->env)->GetIntField(ctx->env, obj, fid);
        snprintf(actual, actual_size, "int:%d", (int)v);
        break;
    }
    case SS_INV_VT_LONG: {
        jlong v = is_static ? (*ctx->env)->GetStaticLongField(ctx->env, cls, fid)
                            : (*ctx->env)->GetLongField(ctx->env, obj, fid);
        snprintf(actual, actual_size, "long:%lld", (long long)v);
        break;
    }
    case SS_INV_VT_FLOAT: {
        jfloat v = is_static ? (*ctx->env)->GetStaticFloatField(ctx->env, cls, fid)
                             : (*ctx->env)->GetFloatField(ctx->env, obj, fid);
        snprintf(actual, actual_size, "float:%.9g", (double)v);
        break;
    }
    case SS_INV_VT_DOUBLE: {
        jdouble v = is_static ? (*ctx->env)->GetStaticDoubleField(ctx->env, cls, fid)
                              : (*ctx->env)->GetDoubleField(ctx->env, obj, fid);
        snprintf(actual, actual_size, "double:%.17g", (double)v);
        break;
    }
    case SS_INV_VT_STRING:
    case SS_INV_VT_OBJECT: {
        jobject v = is_static ? (*ctx->env)->GetStaticObjectField(ctx->env, cls, fid)
                              : (*ctx->env)->GetObjectField(ctx->env, obj, fid);
        if (ss_inv_capture_exception(ctx)) {
            ctx->reason = "exception";
            return -1;
        }
        ss_inv_format_object(ctx, v, actual, actual_size);
        if (e->save_alias[0] != '\0') {
            ss_inv_alias_set(ctx, e->save_alias, v);
        }
        if (ctx->capture != NULL) {
            ctx->capture->was_object = 1;
            if (ctx->capture->want_object && v != NULL) {
                ctx->capture->global = (*ctx->env)->NewGlobalRef(ctx->env, v);
                if (ctx->capture->global == NULL) {
                    (void)ss_inv_capture_exception(ctx);
                }
            }
        }
        break;
    }
    default:
        ctx->reason = "badProbe";
        return -1;
    }
    if (ss_inv_capture_exception(ctx)) {
        ctx->reason = "exception";
        return -1;
    }
    return 0;
}

/* ---- 只读探测：方法调用 -------------------------------------------------- */

/* 调一个方法；成功 0（actual 写回），失败 -1（ctx->reason 写回）。 */
static int ss_inv_call(ss_inv_ctx *ctx, jclass cls, jobject obj, int is_static,
                       const ss_invariant_entry *e, char *actual, size_t actual_size)
{
    ss_inv_vt params[SS_JNIOPS_MAX_ARGS];
    ss_inv_vt ret = SS_INV_VT_VOID;
    jvalue args[SS_JNIOPS_MAX_ARGS];
    int param_count = 0;
    int i = 0;
    jmethodID mid = NULL;

    memset(params, 0, sizeof(params));
    memset(args, 0, sizeof(args));
    param_count = ss_inv_method_desc(e->desc, params, &ret);
    if (param_count < 0) {
        ctx->reason = "badProbe";
        return -1;
    }
    if (param_count != e->argc) {
        ctx->reason = "badProbe";
        return -1;
    }
    mid = is_static ? (*ctx->env)->GetStaticMethodID(ctx->env, cls, e->member, e->desc)
                    : (*ctx->env)->GetMethodID(ctx->env, cls, e->member, e->desc);
    if (mid == NULL) {
        (void)ss_inv_capture_exception(ctx);
        ctx->reason = "notFound";
        return -1;
    }
    for (i = 0; i < param_count; i++) {
        if (ss_inv_parse_value(ctx, e->args[i], params[i], &args[i]) != 0) {
            return -1;
        }
    }
    switch (ret) {
    case SS_INV_VT_VOID:
        if (is_static) {
            (*ctx->env)->CallStaticVoidMethodA(ctx->env, cls, mid, args);
        } else {
            (*ctx->env)->CallVoidMethodA(ctx->env, obj, mid, args);
        }
        ss_strlcpy(actual, "none", actual_size);
        break;
    case SS_INV_VT_BOOL: {
        jboolean v = is_static ? (*ctx->env)->CallStaticBooleanMethodA(ctx->env, cls, mid, args)
                               : (*ctx->env)->CallBooleanMethodA(ctx->env, obj, mid, args);
        snprintf(actual, actual_size, "bool:%s", v != JNI_FALSE ? "true" : "false");
        break;
    }
    case SS_INV_VT_BYTE: {
        jbyte v = is_static ? (*ctx->env)->CallStaticByteMethodA(ctx->env, cls, mid, args)
                            : (*ctx->env)->CallByteMethodA(ctx->env, obj, mid, args);
        snprintf(actual, actual_size, "int:%d", (int)v);
        break;
    }
    case SS_INV_VT_CHAR: {
        jchar v = is_static ? (*ctx->env)->CallStaticCharMethodA(ctx->env, cls, mid, args)
                            : (*ctx->env)->CallCharMethodA(ctx->env, obj, mid, args);
        snprintf(actual, actual_size, "int:%d", (int)v);
        break;
    }
    case SS_INV_VT_SHORT: {
        jshort v = is_static ? (*ctx->env)->CallStaticShortMethodA(ctx->env, cls, mid, args)
                             : (*ctx->env)->CallShortMethodA(ctx->env, obj, mid, args);
        snprintf(actual, actual_size, "int:%d", (int)v);
        break;
    }
    case SS_INV_VT_INT: {
        jint v = is_static ? (*ctx->env)->CallStaticIntMethodA(ctx->env, cls, mid, args)
                           : (*ctx->env)->CallIntMethodA(ctx->env, obj, mid, args);
        snprintf(actual, actual_size, "int:%d", (int)v);
        break;
    }
    case SS_INV_VT_LONG: {
        jlong v = is_static ? (*ctx->env)->CallStaticLongMethodA(ctx->env, cls, mid, args)
                            : (*ctx->env)->CallLongMethodA(ctx->env, obj, mid, args);
        snprintf(actual, actual_size, "long:%lld", (long long)v);
        break;
    }
    case SS_INV_VT_FLOAT: {
        jfloat v = is_static ? (*ctx->env)->CallStaticFloatMethodA(ctx->env, cls, mid, args)
                             : (*ctx->env)->CallFloatMethodA(ctx->env, obj, mid, args);
        snprintf(actual, actual_size, "float:%.9g", (double)v);
        break;
    }
    case SS_INV_VT_DOUBLE: {
        jdouble v = is_static ? (*ctx->env)->CallStaticDoubleMethodA(ctx->env, cls, mid, args)
                              : (*ctx->env)->CallDoubleMethodA(ctx->env, obj, mid, args);
        snprintf(actual, actual_size, "double:%.17g", (double)v);
        break;
    }
    case SS_INV_VT_STRING:
    case SS_INV_VT_OBJECT: {
        jobject v = is_static ? (*ctx->env)->CallStaticObjectMethodA(ctx->env, cls, mid, args)
                              : (*ctx->env)->CallObjectMethodA(ctx->env, obj, mid, args);
        if (ss_inv_capture_exception(ctx)) {
            ctx->reason = "exception";
            return -1;
        }
        ss_inv_format_object(ctx, v, actual, actual_size);
        if (e->save_alias[0] != '\0') {
            ss_inv_alias_set(ctx, e->save_alias, v);
        }
        if (ctx->capture != NULL) {
            ctx->capture->was_object = 1;
            if (ctx->capture->want_object && v != NULL) {
                ctx->capture->global = (*ctx->env)->NewGlobalRef(ctx->env, v);
                if (ctx->capture->global == NULL) {
                    (void)ss_inv_capture_exception(ctx);
                }
            }
        }
        break;
    }
    default:
        ctx->reason = "badProbe";
        return -1;
    }
    if (ss_inv_capture_exception(ctx)) {
        ctx->reason = "exception";
        return -1;
    }
    return 0;
}

/* 执行一条不变量 probe；成功 0（actual 写回），失败 -1（ctx->reason 写回）。 */
static int ss_inv_eval(ss_inv_ctx *ctx, const ss_invariant_entry *e,
                       char *actual, size_t actual_size)
{
    ctx->reason = "exception";
    if (e->op == SS_INV_OP_GET_STATIC_FIELD || e->op == SS_INV_OP_CALL_STATIC) {
        jclass cls = ss_inv_find_class(ctx, e->class_dot);

        if (cls == NULL) {
            ctx->reason = "notFound";
            return -1;
        }
        if (e->op == SS_INV_OP_GET_STATIC_FIELD) {
            return ss_inv_get_field(ctx, cls, NULL, 1, e, actual, actual_size);
        }
        return ss_inv_call(ctx, cls, NULL, 1, e, actual, actual_size);
    }
    if (e->op == SS_INV_OP_GET_INSTANCE_FIELD || e->op == SS_INV_OP_CALL_INSTANCE) {
        jobject obj = ss_inv_alias_get(ctx, e->ref_alias);
        jclass cls = NULL;

        if (obj == NULL) {
            ctx->reason = "refInvalid";
            return -1;
        }
        cls = (*ctx->env)->GetObjectClass(ctx->env, obj);
        if (cls == NULL || ss_inv_capture_exception(ctx)) {
            ctx->reason = "exception";
            return -1;
        }
        if (e->op == SS_INV_OP_GET_INSTANCE_FIELD) {
            return ss_inv_get_field(ctx, cls, obj, 0, e, actual, actual_size);
        }
        return ss_inv_call(ctx, cls, obj, 0, e, actual, actual_size);
    }
    ctx->reason = "badProbe";
    return -1;
}

/* ---- M-E-c：restore 动作解析 / 基线值 / 执行 ----------------------------- */

/* 第 5/6 列是否像 restore spec（以恢复写动作 op 名开头）。 */
static int ss_inv_is_restore_op(const char *s)
{
    if (s == NULL) {
        return 0;
    }
    while (*s == ' ' || *s == '\t') {
        s++;
    }
    if (ss_starts_with(s, "setstaticfield") || ss_starts_with(s, "setinstancefield")
        || ss_starts_with(s, "callstatic") || ss_starts_with(s, "callinstance")) {
        return 1;
    }
    return 0;
}

/*
 * 解析一个 restore 动作：`<op> key=value ...`，op ∈ setstaticfield / setinstancefield /
 * callstatic / callinstance（get* 不允许）；成功 0，失败 -1。
 * `value`（set*，1 个）或 `a0..a7`（call*）里的 token `baseline` 表示"取本行首次成功探测的基线值"；
 * 其它 token 与 probe 一致（int:/bool:/string:/null/ref:<别名>）。
 */
static int ss_inv_parse_restore_action(char *text, ss_inv_restore_action *act)
{
    char *p = text;
    int arg_count = 0;
    int has_value_key = 0;

    memset(act, 0, sizeof(*act));
    if (text == NULL || text[0] == '\0') {
        return -1;
    }
    while (*p == ' ' || *p == '\t') {
        p++;
    }
    {
        char *op_start = p;
        while (*p != '\0' && *p != ' ' && *p != '\t') {
            p++;
        }
        if (*p != '\0') {
            *p = '\0';
            p++;
        }
        if (strcmp(op_start, "setstaticfield") == 0) {
            act->op = SS_INV_OP_SET_STATIC_FIELD;
        } else if (strcmp(op_start, "setinstancefield") == 0) {
            act->op = SS_INV_OP_SET_INSTANCE_FIELD;
        } else if (strcmp(op_start, "callstatic") == 0) {
            act->op = SS_INV_OP_CALL_STATIC;
        } else if (strcmp(op_start, "callinstance") == 0) {
            act->op = SS_INV_OP_CALL_INSTANCE;
        } else {
            return -1;
        }
    }
    while (*p != '\0') {
        char *tok = NULL;
        char *eq = NULL;
        char key[SS_INVARIANT_NAME_LEN];
        char *value = NULL;

        while (*p == ' ' || *p == '\t') {
            p++;
        }
        if (*p == '\0') {
            break;
        }
        tok = p;
        while (*p != '\0' && *p != ' ' && *p != '\t') {
            p++;
        }
        if (*p != '\0') {
            *p = '\0';
            p++;
        }
        eq = strchr(tok, '=');
        if (eq == NULL || eq == tok) {
            return -1;
        }
        *eq = '\0';
        value = eq + 1;
        ss_strlcpy(key, tok, sizeof(key));
        if (strcmp(key, "class") == 0) {
            if (value[0] == '\0' || strlen(value) >= SS_MAX_CLASS_NAME) {
                return -1;
            }
            ss_strlcpy(act->class_dot, value, sizeof(act->class_dot));
        } else if (strcmp(key, "name") == 0) {
            if (!ss_starts_with(value, "ref:") || strlen(value + 4) >= SS_INVARIANT_NAME_LEN) {
                return -1;
            }
            ss_strlcpy(act->ref_alias, value + 4, sizeof(act->ref_alias));
        } else if (strcmp(key, "member") == 0) {
            if (value[0] == '\0' || strlen(value) >= SS_MAX_CLASS_NAME) {
                return -1;
            }
            ss_strlcpy(act->member, value, sizeof(act->member));
        } else if (strcmp(key, "desc") == 0) {
            if (value[0] == '\0' || strlen(value) >= SS_MAX_CLASS_NAME) {
                return -1;
            }
            ss_strlcpy(act->desc, value, sizeof(act->desc));
        } else if (strcmp(key, "value") == 0) {
            if (arg_count != 0) {
                return -1;
            }
            ss_strlcpy(act->args[0], value, sizeof(act->args[0]));
            if (strcmp(value, "baseline") == 0) {
                act->arg_baseline_mask |= 1u;
            }
            has_value_key = 1;
            arg_count = 1;
        } else if (key[0] == 'a' && key[1] >= '0' && key[1] <= '7' && key[2] == '\0') {
            int idx = key[1] - '0';
            if (idx > arg_count) {
                return -1;
            }
            ss_strlcpy(act->args[idx], value, sizeof(act->args[idx]));
            if (strcmp(value, "baseline") == 0) {
                act->arg_baseline_mask |= (1u << idx);
            }
            if (idx == arg_count) {
                arg_count++;
            }
        } else {
            return -1;
        }
    }

    /* 结构校验 */
    if (act->op == SS_INV_OP_SET_STATIC_FIELD || act->op == SS_INV_OP_CALL_STATIC) {
        if (act->class_dot[0] == '\0') {
            return -1;
        }
    } else if (act->ref_alias[0] == '\0') {
        return -1;
    }
    if (act->member[0] == '\0' || act->desc[0] == '\0') {
        return -1;
    }
    if (act->op == SS_INV_OP_SET_STATIC_FIELD || act->op == SS_INV_OP_SET_INSTANCE_FIELD) {
        ss_inv_vt vt = SS_INV_VT_VOID;
        if (!has_value_key || arg_count != 1) {
            return -1;
        }
        if (ss_inv_field_desc(act->desc, &vt) != 0 || vt == SS_INV_VT_VOID) {
            return -1;
        }
    } else {
        ss_inv_vt params[SS_JNIOPS_MAX_ARGS];
        ss_inv_vt ret = SS_INV_VT_VOID;
        int pc = ss_inv_method_desc(act->desc, params, &ret);
        if (pc < 0 || pc != arg_count) {
            return -1;
        }
    }
    act->argc = arg_count;
    return 0;
}

/* probe 结果的类型（字段类型 / 方法返回类型）；成功 0，失败 -1。 */
static int ss_inv_probe_result_vt(const ss_invariant_entry *e, ss_inv_vt *vt)
{
    if (e->op == SS_INV_OP_GET_STATIC_FIELD || e->op == SS_INV_OP_GET_INSTANCE_FIELD) {
        return ss_inv_field_desc(e->desc, vt);
    }
    if (e->op == SS_INV_OP_CALL_STATIC || e->op == SS_INV_OP_CALL_INSTANCE) {
        ss_inv_vt params[SS_JNIOPS_MAX_ARGS];
        ss_inv_vt ret = SS_INV_VT_VOID;
        int pc = ss_inv_method_desc(e->desc, params, &ret);
        if (pc < 0) {
            return -1;
        }
        *vt = ret;
        return 0;
    }
    return -1;
}

/* 标量基线 repr（`int:7` / `bool:true` / ...）→ 目标类型的 jvalue；失败 -1。 */
static int ss_inv_parse_scalar_baseline(const char *repr, ss_inv_vt vt, jvalue *out)
{
    const char *p = repr;
    char *end = NULL;

    if (repr == NULL || out == NULL) {
        return -1;
    }
    memset(out, 0, sizeof(*out));
    if (vt == SS_INV_VT_BOOL) {
        if (ss_starts_with(p, "bool:")) {
            p += 5;
        }
        if (strcmp(p, "true") == 0) {
            out->z = JNI_TRUE;
            return 0;
        }
        if (strcmp(p, "false") == 0) {
            out->z = JNI_FALSE;
            return 0;
        }
        return -1;
    }
    if (vt == SS_INV_VT_LONG) {
        if (ss_starts_with(p, "long:")) {
            p += 5;
        }
        {
            long long v = strtoll(p, &end, 10);
            if (end == p) {
                return -1;
            }
            out->j = (jlong)v;
        }
        return 0;
    }
    if (vt == SS_INV_VT_FLOAT) {
        if (ss_starts_with(p, "float:")) {
            p += 6;
        }
        {
            double v = strtod(p, &end);
            if (end == p) {
                return -1;
            }
            out->f = (jfloat)v;
        }
        return 0;
    }
    if (vt == SS_INV_VT_DOUBLE) {
        if (ss_starts_with(p, "double:")) {
            p += 7;
        }
        {
            double v = strtod(p, &end);
            if (end == p) {
                return -1;
            }
            out->d = (jdouble)v;
        }
        return 0;
    }
    if (vt == SS_INV_VT_BYTE || vt == SS_INV_VT_CHAR || vt == SS_INV_VT_SHORT
        || vt == SS_INV_VT_INT) {
        long v = 0;
        if (ss_starts_with(p, "int:")) {
            p += 4;
        }
        v = strtol(p, &end, 10);
        if (end == p) {
            return -1;
        }
        if (vt == SS_INV_VT_BYTE) {
            out->b = (jbyte)v;
        } else if (vt == SS_INV_VT_CHAR) {
            out->c = (jchar)v;
        } else if (vt == SS_INV_VT_SHORT) {
            out->s = (jshort)v;
        } else {
            out->i = (jint)v;
        }
        return 0;
    }
    return -1;
}

/* 目标类型能否接受该基线类型（仅做保守检查，最终以 JNI 赋值异常为准）。 */
static int ss_inv_vt_assignable(ss_inv_vt target, ss_inv_vt src)
{
    if (target == src) {
        return 1;
    }
    if (target == SS_INV_VT_OBJECT
        && (src == SS_INV_VT_OBJECT || src == SS_INV_VT_STRING)) {
        return 1;
    }
    return 0;
}

/* 把 restore 动作第 arg_index 个值（set* 用 0；call* 用 0..N-1）解析成 jvalue。 */
static int ss_inv_action_value(ss_inv_ctx *ctx, const ss_invariant_entry *e,
                               const ss_inv_restore_action *act, int arg_index,
                               ss_inv_vt vt, jvalue *out)
{
    const char *tok = act->args[arg_index];

    memset(out, 0, sizeof(*out));
    if ((act->arg_baseline_mask & (1u << arg_index)) != 0 || strcmp(tok, "baseline") == 0) {
        if (!e->baseline_captured) {
            ctx->reason = "baselineUnavailable";
            return -1;
        }
        if (!ss_inv_vt_assignable(vt, e->baseline_vt)) {
            ctx->reason = "badBaseline";
            return -1;
        }
        if (e->baseline_vt == SS_INV_VT_OBJECT || e->baseline_vt == SS_INV_VT_STRING) {
            out->l = e->baseline_global;
            return 0;
        }
        if (ss_inv_parse_scalar_baseline(e->baseline_repr, vt, out) != 0) {
            ctx->reason = "badBaseline";
            return -1;
        }
        return 0;
    }
    if (ss_starts_with(tok, "ref:")) {
        jobject obj = NULL;

        if (vt != SS_INV_VT_OBJECT && vt != SS_INV_VT_STRING) {
            ctx->reason = "badValue";
            return -1;
        }
        obj = ss_inv_alias_get(ctx, tok + 4);
        if (obj == NULL) {
            ctx->reason = "refInvalid";
            return -1;
        }
        out->l = obj;
        return 0;
    }
    return ss_inv_parse_value(ctx, tok, vt, out);
}

/*
 * 执行一行声明的全部 restore 动作（按声明顺序，遇到第一个失败即停止）。
 * 成功 0；失败 -1（ctx->reason 写回）。所有 JNI 调用都做异常捕获，绝不崩 JVM。
 */
static int ss_inv_apply_restore(ss_inv_ctx *ctx, const ss_invariant_entry *e)
{
    int i = 0;

    for (i = 0; i < e->restore_action_count; i++) {
        const ss_inv_restore_action *act = &e->restore_actions[i];
        int is_static = (act->op == SS_INV_OP_SET_STATIC_FIELD
                         || act->op == SS_INV_OP_CALL_STATIC);
        jclass cls = NULL;
        jobject obj = NULL;

        ctx->reason = "exception";
        if (is_static) {
            cls = ss_inv_find_class(ctx, act->class_dot);
            if (cls == NULL) {
                ctx->reason = "notFound";
                return -1;
            }
        } else {
            obj = ss_inv_alias_get(ctx, act->ref_alias);
            if (obj == NULL) {
                ctx->reason = "refInvalid";
                return -1;
            }
            cls = (*ctx->env)->GetObjectClass(ctx->env, obj);
            if (cls == NULL || ss_inv_capture_exception(ctx)) {
                ctx->reason = "exception";
                return -1;
            }
        }

        if (act->op == SS_INV_OP_SET_STATIC_FIELD || act->op == SS_INV_OP_SET_INSTANCE_FIELD) {
            ss_inv_vt vt = SS_INV_VT_VOID;
            jfieldID fid = NULL;
            jvalue val;

            if (ss_inv_field_desc(act->desc, &vt) != 0 || vt == SS_INV_VT_VOID) {
                ctx->reason = "badSpec";
                return -1;
            }
            fid = is_static ? (*ctx->env)->GetStaticFieldID(ctx->env, cls, act->member, act->desc)
                            : (*ctx->env)->GetFieldID(ctx->env, cls, act->member, act->desc);
            if (fid == NULL) {
                (void)ss_inv_capture_exception(ctx);
                ctx->reason = "notFound";
                return -1;
            }
            if (ss_inv_action_value(ctx, e, act, 0, vt, &val) != 0) {
                return -1;
            }
            if (is_static) {
                switch (vt) {
                case SS_INV_VT_BOOL:   (*ctx->env)->SetStaticBooleanField(ctx->env, cls, fid, val.z); break;
                case SS_INV_VT_BYTE:   (*ctx->env)->SetStaticByteField(ctx->env, cls, fid, val.b); break;
                case SS_INV_VT_CHAR:   (*ctx->env)->SetStaticCharField(ctx->env, cls, fid, val.c); break;
                case SS_INV_VT_SHORT:  (*ctx->env)->SetStaticShortField(ctx->env, cls, fid, val.s); break;
                case SS_INV_VT_INT:    (*ctx->env)->SetStaticIntField(ctx->env, cls, fid, val.i); break;
                case SS_INV_VT_LONG:   (*ctx->env)->SetStaticLongField(ctx->env, cls, fid, val.j); break;
                case SS_INV_VT_FLOAT:  (*ctx->env)->SetStaticFloatField(ctx->env, cls, fid, val.f); break;
                case SS_INV_VT_DOUBLE: (*ctx->env)->SetStaticDoubleField(ctx->env, cls, fid, val.d); break;
                case SS_INV_VT_STRING:
                case SS_INV_VT_OBJECT: (*ctx->env)->SetStaticObjectField(ctx->env, cls, fid, val.l); break;
                default: break;
                }
            } else {
                switch (vt) {
                case SS_INV_VT_BOOL:   (*ctx->env)->SetBooleanField(ctx->env, obj, fid, val.z); break;
                case SS_INV_VT_BYTE:   (*ctx->env)->SetByteField(ctx->env, obj, fid, val.b); break;
                case SS_INV_VT_CHAR:   (*ctx->env)->SetCharField(ctx->env, obj, fid, val.c); break;
                case SS_INV_VT_SHORT:  (*ctx->env)->SetShortField(ctx->env, obj, fid, val.s); break;
                case SS_INV_VT_INT:    (*ctx->env)->SetIntField(ctx->env, obj, fid, val.i); break;
                case SS_INV_VT_LONG:   (*ctx->env)->SetLongField(ctx->env, obj, fid, val.j); break;
                case SS_INV_VT_FLOAT:  (*ctx->env)->SetFloatField(ctx->env, obj, fid, val.f); break;
                case SS_INV_VT_DOUBLE: (*ctx->env)->SetDoubleField(ctx->env, obj, fid, val.d); break;
                case SS_INV_VT_STRING:
                case SS_INV_VT_OBJECT: (*ctx->env)->SetObjectField(ctx->env, obj, fid, val.l); break;
                default: break;
                }
            }
            if (ss_inv_capture_exception(ctx)) {
                ctx->reason = "exception";
                return -1;
            }
        } else {
            ss_inv_vt params[SS_JNIOPS_MAX_ARGS];
            ss_inv_vt ret = SS_INV_VT_VOID;
            jvalue args[SS_JNIOPS_MAX_ARGS];
            jmethodID mid = NULL;
            int pc = 0;
            int j = 0;

            memset(params, 0, sizeof(params));
            memset(args, 0, sizeof(args));
            pc = ss_inv_method_desc(act->desc, params, &ret);
            if (pc < 0 || pc != act->argc) {
                ctx->reason = "badSpec";
                return -1;
            }
            mid = is_static ? (*ctx->env)->GetStaticMethodID(ctx->env, cls, act->member, act->desc)
                            : (*ctx->env)->GetMethodID(ctx->env, cls, act->member, act->desc);
            if (mid == NULL) {
                (void)ss_inv_capture_exception(ctx);
                ctx->reason = "notFound";
                return -1;
            }
            for (j = 0; j < pc; j++) {
                if (ss_inv_action_value(ctx, e, act, j, params[j], &args[j]) != 0) {
                    return -1;
                }
            }
            switch (ret) {
            case SS_INV_VT_VOID:
                if (is_static) {
                    (*ctx->env)->CallStaticVoidMethodA(ctx->env, cls, mid, args);
                } else {
                    (*ctx->env)->CallVoidMethodA(ctx->env, obj, mid, args);
                }
                break;
            case SS_INV_VT_BOOL:
                if (is_static) { (void)(*ctx->env)->CallStaticBooleanMethodA(ctx->env, cls, mid, args); }
                else { (void)(*ctx->env)->CallBooleanMethodA(ctx->env, obj, mid, args); }
                break;
            case SS_INV_VT_BYTE:
                if (is_static) { (void)(*ctx->env)->CallStaticByteMethodA(ctx->env, cls, mid, args); }
                else { (void)(*ctx->env)->CallByteMethodA(ctx->env, obj, mid, args); }
                break;
            case SS_INV_VT_CHAR:
                if (is_static) { (void)(*ctx->env)->CallStaticCharMethodA(ctx->env, cls, mid, args); }
                else { (void)(*ctx->env)->CallCharMethodA(ctx->env, obj, mid, args); }
                break;
            case SS_INV_VT_SHORT:
                if (is_static) { (void)(*ctx->env)->CallStaticShortMethodA(ctx->env, cls, mid, args); }
                else { (void)(*ctx->env)->CallShortMethodA(ctx->env, obj, mid, args); }
                break;
            case SS_INV_VT_INT:
                if (is_static) { (void)(*ctx->env)->CallStaticIntMethodA(ctx->env, cls, mid, args); }
                else { (void)(*ctx->env)->CallIntMethodA(ctx->env, obj, mid, args); }
                break;
            case SS_INV_VT_LONG:
                if (is_static) { (void)(*ctx->env)->CallStaticLongMethodA(ctx->env, cls, mid, args); }
                else { (void)(*ctx->env)->CallLongMethodA(ctx->env, obj, mid, args); }
                break;
            case SS_INV_VT_FLOAT:
                if (is_static) { (void)(*ctx->env)->CallStaticFloatMethodA(ctx->env, cls, mid, args); }
                else { (void)(*ctx->env)->CallFloatMethodA(ctx->env, obj, mid, args); }
                break;
            case SS_INV_VT_DOUBLE:
                if (is_static) { (void)(*ctx->env)->CallStaticDoubleMethodA(ctx->env, cls, mid, args); }
                else { (void)(*ctx->env)->CallDoubleMethodA(ctx->env, obj, mid, args); }
                break;
            case SS_INV_VT_STRING:
            case SS_INV_VT_OBJECT:
                if (is_static) { (void)(*ctx->env)->CallStaticObjectMethodA(ctx->env, cls, mid, args); }
                else { (void)(*ctx->env)->CallObjectMethodA(ctx->env, obj, mid, args); }
                break;
            default:
                ctx->reason = "badSpec";
                return -1;
            }
            if (ss_inv_capture_exception(ctx)) {
                ctx->reason = "exception";
                return -1;
            }
        }
    }
    return 0;
}

/* 检查该行是否应停止恢复（达到次数上限/连续失败上限），只记一次 invariant.restore.limit。 */
static void ss_inv_note_restore_limit(ss_invariant_entry *e, long long round)
{
    const char *reason = NULL;

    if (e->restore_limit_hit || g_ss_opts.invariant_restore_max <= 0) {
        return;
    }
    if (e->restore_attempts >= g_ss_opts.invariant_restore_max) {
        reason = "maxAttempts";
    } else if (e->restore_fail_streak >= SS_INVARIANT_RESTORE_FAIL_STREAK) {
        reason = "consecutiveFailures";
    }
    if (reason == NULL) {
        return;
    }
    e->restore_limit_hit = 1;
    (void)ss_atomic_inc64(&g_ss.invariant_restore_limits);
    ss_log(SS_LEVEL_WARN, "invariant.restore.limit",
           "round=%lld name=%s reason=%s attempts=%d failStreak=%d max=%d",
           round, e->name, reason, e->restore_attempts, e->restore_fail_streak,
           g_ss_opts.invariant_restore_max);
}

/*
 * 尝试恢复一行：执行 restore 动作 -> 立即复探同一 probe -> 记 invariant.restore。
 * 返回 0 = 复探已回到期望（下一轮 tick 会自然记 invariant.recovered），-1 = 失败。
 */
static int ss_inv_try_restore(ss_inv_ctx *ctx, ss_invariant_entry *e, long long round,
                              const char *before)
{
    char after[SS_INVARIANT_VALUE_LEN];
    char safe_before[SS_INV_SAFE_LEN];
    char safe_after[SS_INV_SAFE_LEN];
    char safe_baseline[SS_INV_SAFE_LEN];
    long long t0 = 0;
    long long took = 0;
    int rc = 0;
    int fixed = 0;

    e->restore_attempts++;
    (void)ss_atomic_inc64(&g_ss.invariant_restore_attempts);
    t0 = ss_now_ms();
    rc = ss_inv_apply_restore(ctx, e);
    if (rc != 0) {
        const char *reason = (ctx->reason != NULL) ? ctx->reason : "exception";

        e->restore_fail_streak++;
        (void)ss_atomic_inc64(&g_ss.invariant_restore_fail);
        if (!g_ss.shutting_down) {
            ss_log(SS_LEVEL_WARN, "invariant.restore.fail",
                   "name=%s reason=%s attempt=%d", e->name, reason, e->restore_attempts);
        }
        ss_inv_note_restore_limit(e, round);
        return -1;
    }

    /* 立即复探同一 probe：只有复探回到 matcher 期望才算恢复成功 */
    after[0] = '\0';
    ctx->capture = NULL;
    if (ss_inv_eval(ctx, e, after, sizeof(after)) == 0 && ss_inv_match_final(e, after)) {
        fixed = 1;
    }
    took = ss_now_ms() - t0;
    if (fixed) {
        e->restore_fail_streak = 0;
        (void)ss_atomic_inc64(&g_ss.invariant_restore_ok);
    } else {
        e->restore_fail_streak++;
        (void)ss_atomic_inc64(&g_ss.invariant_restore_fail);
    }
    if (!g_ss.shutting_down) {
        ss_inv_safe(before, safe_before, sizeof(safe_before));
        ss_inv_safe(after, safe_after, sizeof(safe_after));
        ss_inv_safe(e->baseline_repr, safe_baseline, sizeof(safe_baseline));
        ss_log(SS_LEVEL_INFO, "invariant.restore",
               "name=%s ok=%d before=%s after=%s baseline=%s attempt=%d tookMs=%lld",
               e->name, fixed, safe_before, safe_after, safe_baseline,
               e->restore_attempts, took);
    }
    ss_inv_note_restore_limit(e, round);
    return fixed ? 0 : -1;
}

/* ---- matcher ------------------------------------------------------------- */

/* 已知值编码前缀（用于 equals 的宽松比较：expected 可省略类型前缀）。 */
static int ss_inv_value_payload(const char *value, const char **payload)
{
    static const char *const prefixes[] = {
        "bool:", "int:", "long:", "float:", "double:", "string:", "object:"
    };
    size_t i = 0;

    if (value == NULL) {
        return 0;
    }
    for (i = 0; i < sizeof(prefixes) / sizeof(prefixes[0]); i++) {
        size_t n = strlen(prefixes[i]);
        if (strncmp(value, prefixes[i], n) == 0) {
            if (payload != NULL) {
                *payload = value + n;
            }
            return 1;
        }
    }
    return 0;
}

/* 受限正则：支持字面量 `.` `*` `+` `?` `^` `$`、字符类 `[...]`（含 a-z 范围与 `^` 取反）
 * 以及 `\d \D \w \W \s \S` 简写；不支持分组/选择/嵌套字符类。 */
typedef struct ss_inv_re_elem {
    int kind;                /* 0=字面量 1=任意 . 2=数字 3=非数字 4=单词 5=非单词 6=空白 7=非空白 8=字符类 */
    char lit;
    const char *cls_start;
    const char *cls_end;
    int neg;
} ss_inv_re_elem;

/* 解析一个模式元素；成功 1 并把 *next 指到元素之后。 */
static int ss_inv_re_elem_parse(const char *re, ss_inv_re_elem *el, const char **next)
{
    el->kind = 0;
    el->lit = '\0';
    el->cls_start = NULL;
    el->cls_end = NULL;
    el->neg = 0;
    if (re[0] == '\0') {
        return 0;
    }
    if (re[0] == '\\' && re[1] != '\0') {
        switch (re[1]) {
        case 'd': el->kind = 2; break;
        case 'D': el->kind = 3; break;
        case 'w': el->kind = 4; break;
        case 'W': el->kind = 5; break;
        case 's': el->kind = 6; break;
        case 'S': el->kind = 7; break;
        default: el->kind = 0; el->lit = re[1]; break;
        }
        *next = re + 2;
        return 1;
    }
    if (re[0] == '[') {
        const char *end = strchr(re + 1, ']');

        if (end == NULL) {
            el->kind = 0;
            el->lit = '[';
            *next = re + 1;
            return 1;
        }
        el->kind = 8;
        el->cls_start = re + 1;
        if (*el->cls_start == '^') {
            el->neg = 1;
            el->cls_start++;
        }
        el->cls_end = end;
        *next = end + 1;
        return 1;
    }
    if (re[0] == '.') {
        el->kind = 1;
        *next = re + 1;
        return 1;
    }
    el->kind = 0;
    el->lit = re[0];
    *next = re + 1;
    return 1;
}

static int ss_inv_re_is_digit(char c)
{
    return (c >= '0' && c <= '9') ? 1 : 0;
}

static int ss_inv_re_is_word(char c)
{
    return ((c >= '0' && c <= '9') || (c >= 'a' && c <= 'z')
            || (c >= 'A' && c <= 'Z') || c == '_') ? 1 : 0;
}

static int ss_inv_re_is_space(char c)
{
    return (c == ' ' || c == '\t' || c == '\r' || c == '\n'
            || c == '\f' || c == '\v') ? 1 : 0;
}

static int ss_inv_re_class_match(const ss_inv_re_elem *el, char c)
{
    const char *p = el->cls_start;
    int hit = 0;

    while (p < el->cls_end) {
        if ((p + 2) < el->cls_end && p[1] == '-') {
            if (c >= p[0] && c <= p[2]) {
                hit = 1;
            }
            p += 3;
        } else {
            if (c == *p) {
                hit = 1;
            }
            p++;
        }
    }
    return el->neg ? (hit ? 0 : 1) : hit;
}

/* 单个字符是否匹配该模式元素。 */
static int ss_inv_re_one(const ss_inv_re_elem *el, char c)
{
    switch (el->kind) {
    case 0: return (c == el->lit) ? 1 : 0;
    case 1: return 1;
    case 2: return ss_inv_re_is_digit(c);
    case 3: return ss_inv_re_is_digit(c) ? 0 : 1;
    case 4: return ss_inv_re_is_word(c);
    case 5: return ss_inv_re_is_word(c) ? 0 : 1;
    case 6: return ss_inv_re_is_space(c);
    case 7: return ss_inv_re_is_space(c) ? 0 : 1;
    case 8: return ss_inv_re_class_match(el, c);
    default: return 0;
    }
}

static int ss_inv_regex_here(const char *re, const char *s);

static int ss_inv_regex_star(const ss_inv_re_elem *el, const char *re, const char *s)
{
    const char *p = s;

    for (;;) {
        if (ss_inv_regex_here(re, p)) {
            return 1;
        }
        if (*p != '\0' && ss_inv_re_one(el, *p)) {
            p++;
        } else {
            return 0;
        }
    }
}

static int ss_inv_regex_here(const char *re, const char *s)
{
    ss_inv_re_elem el;
    const char *next = NULL;

    if (re[0] == '\0') {
        return 1;
    }
    if (re[0] == '$' && re[1] == '\0') {
        return (*s == '\0') ? 1 : 0;
    }
    if (!ss_inv_re_elem_parse(re, &el, &next)) {
        return 0;
    }
    if (*next == '*') {
        return ss_inv_regex_star(&el, next + 1, s);
    }
    if (*next == '+') {
        if (*s == '\0' || !ss_inv_re_one(&el, *s)) {
            return 0;
        }
        return ss_inv_regex_star(&el, next + 1, s + 1);
    }
    if (*next == '?') {
        if (*s != '\0' && ss_inv_re_one(&el, *s) && ss_inv_regex_here(next + 1, s + 1)) {
            return 1;
        }
        return ss_inv_regex_here(next + 1, s);
    }
    if (*s != '\0' && ss_inv_re_one(&el, *s)) {
        return ss_inv_regex_here(next, s + 1);
    }
    return 0;
}

static int ss_inv_regex(const char *pattern, const char *text)
{
    const char *re = pattern;
    const char *s = text;

    if (pattern == NULL || text == NULL) {
        return 0;
    }
    if (re[0] == '^') {
        return ss_inv_regex_here(re + 1, s);
    }
    do {
        if (ss_inv_regex_here(re, s)) {
            return 1;
        }
    } while (*s++ != '\0');
    return 0;
}

/* 判断 actual 是否满足 matcher/expected；1 = 满足（无 drift）。
 * NOT_* 由 ss_inv_match_final 处理，本函数只处理"正向"matcher。 */
static int ss_inv_match_positive(const ss_invariant_entry *e, const char *actual)
{
    const char *payload = NULL;
    int has_payload = 0;

    if (actual == NULL) {
        actual = "";
    }
    switch (e->matcher) {
    case SS_INV_M_EQUALS:
        if (strcmp(actual, e->expected) == 0) {
            return 1;
        }
        has_payload = ss_inv_value_payload(actual, &payload);
        return (has_payload && strcmp(payload, e->expected) == 0) ? 1 : 0;
    case SS_INV_M_CONTAINS:
        if (strstr(actual, e->expected) != NULL) {
            return 1;
        }
        has_payload = ss_inv_value_payload(actual, &payload);
        return (has_payload && strstr(payload, e->expected) != NULL) ? 1 : 0;
    case SS_INV_M_PRESENT:
        return (strcmp(actual, "null") != 0 && strcmp(actual, "none") != 0) ? 1 : 0;
    case SS_INV_M_ABSENT:
        return (strcmp(actual, "null") == 0 || strcmp(actual, "none") == 0) ? 1 : 0;
    case SS_INV_M_REGEX:
        if (ss_inv_regex(e->expected, actual)) {
            return 1;
        }
        has_payload = ss_inv_value_payload(actual, &payload);
        return (has_payload && ss_inv_regex(e->expected, payload)) ? 1 : 0;
    default:
        return 0;
    }
}

/* 完整 matcher 判定：NOT_* 是正向 matcher 取反。 */
static int ss_inv_match_final(const ss_invariant_entry *e, const char *actual)
{
    ss_invariant_entry tmp;

    if (e->matcher == SS_INV_M_NOT_EQUALS) {
        tmp = *e;
        tmp.matcher = SS_INV_M_EQUALS;
        return ss_inv_match_positive(&tmp, actual) ? 0 : 1;
    }
    if (e->matcher == SS_INV_M_NOT_CONTAINS) {
        tmp = *e;
        tmp.matcher = SS_INV_M_CONTAINS;
        return ss_inv_match_positive(&tmp, actual) ? 0 : 1;
    }
    return ss_inv_match_positive(e, actual);
}

/* ---- 一轮检测 ------------------------------------------------------------ */

static void ss_inv_round(jvmtiEnv *jvmti_env, JNIEnv *env)
{
    ss_inv_ctx ctx;
    jvmtiError err = JVMTI_ERROR_NONE;
    int frame_pushed = 0;
    long long round = 0;
    long long t0 = 0;
    long long took = 0;
    int checks = 0;
    int ok = 0;
    int drift = 0;
    int recovered = 0;
    int errors = 0;
    int i = 0;

    round = ss_atomic_inc64(&g_ss.invariant_rounds);
    t0 = ss_now_ms();
    memset(&ctx, 0, sizeof(ctx));
    ctx.jvmti = jvmti_env;
    ctx.env = env;

    if (env != NULL && (*env)->PushLocalFrame(env, SS_INVARIANT_MAX_REFS + 64) == 0) {
        frame_pushed = 1;
    }
    err = (*jvmti_env)->GetLoadedClasses(jvmti_env, &ctx.total, &ctx.classes);
    if (err != JVMTI_ERROR_NONE || ctx.classes == NULL) {
        if (!g_ss.shutting_down) {
            ss_log(SS_LEVEL_WARN, "invariant.error",
                   "round=%lld name=- reason=exception step=GetLoadedClasses err=%d",
                   round, (int)err);
        }
        if (frame_pushed) {
            (void)(*env)->PopLocalFrame(env, NULL);
        }
        return;
    }

    for (i = 0; i < s_entry_count; i++) {
        ss_invariant_entry *e = &s_entries[i];
        char actual[SS_INVARIANT_VALUE_LEN];
        char safe_expected[SS_INV_SAFE_LEN];
        char safe_actual[SS_INV_SAFE_LEN];
        char safe_prev[SS_INV_SAFE_LEN];

        if (g_ss.shutting_down) {
            break;
        }
        if (e->once && round > 1) {
            continue;
        }
        checks++;
        (void)ss_atomic_inc64(&g_ss.invariant_checks);
        actual[0] = '\0';
        {
            /* M-E-c：该行有 restore 且尚未捕获基线时，本次探测顺带捕获对象结果，
             * 首次成功求值后把结果记为该行的恢复基线（标量存 repr，对象存全局引用）。 */
            ss_inv_capture cap;
            int want_capture = (!e->baseline_captured && e->restore_action_count > 0);
            int eval_rc = 0;

            memset(&cap, 0, sizeof(cap));
            cap.want_object = want_capture;
            ctx.capture = want_capture ? &cap : NULL;
            eval_rc = ss_inv_eval(&ctx, e, actual, sizeof(actual));
            ctx.capture = NULL;
            if (eval_rc == 0 && want_capture) {
                ss_inv_vt rvt = SS_INV_VT_VOID;

                if (ss_inv_probe_result_vt(e, &rvt) == 0 && rvt != SS_INV_VT_VOID) {
                    int capture_ok = 1;

                    if (cap.was_object && cap.global == NULL && strcmp(actual, "null") != 0) {
                        capture_ok = 0; /* NewGlobalRef 失败：保留未捕获状态，下轮重试 */
                    }
                    if (capture_ok) {
                        e->baseline_vt = rvt;
                        e->baseline_global = cap.global;
                        ss_strlcpy(e->baseline_repr, actual, sizeof(e->baseline_repr));
                        e->baseline_captured = 1;
                        (void)ss_atomic_inc64(&g_ss.invariant_baselines);
                        {
                            char safe_base[SS_INV_SAFE_LEN];
                            ss_inv_safe(actual, safe_base, sizeof(safe_base));
                            ss_log(SS_LEVEL_INFO, "invariant.baseline",
                                   "name=%s actual=%s line=%d", e->name, safe_base, e->line_no);
                        }
                    } else {
                        ss_log(SS_LEVEL_DEBUG, "invariant.baseline",
                               "name=%s ok=0 reason=globalRefFailed line=%d",
                               e->name, e->line_no);
                    }
                }
            }
            if (eval_rc != 0) {
                errors++;
                (void)ss_atomic_inc64(&g_ss.invariant_errors);
                if (e->state != SS_INV_ST_ERROR) {
                    const char *reason = (ctx.reason != NULL) ? ctx.reason : "exception";
                    ss_log(SS_LEVEL_WARN, "invariant.error",
                           "round=%lld name=%s reason=%s line=%d",
                           round, e->name, reason, e->line_no);
                }
                e->state = SS_INV_ST_ERROR;
                continue;
            }
        }
        ss_strlcpy(e->prev_actual, e->last_actual, sizeof(e->prev_actual));
        ss_strlcpy(e->last_actual, actual, sizeof(e->last_actual));
        if (ss_inv_match_final(e, actual)) {
            ok++;
            if (e->state == SS_INV_ST_DRIFT) {
                recovered++;
                (void)ss_atomic_inc64(&g_ss.invariant_recovered);
                if (!g_ss.shutting_down) {
                    ss_inv_safe(actual, safe_actual, sizeof(safe_actual));
                    ss_inv_safe(e->prev_actual, safe_prev, sizeof(safe_prev));
                    ss_log(SS_LEVEL_INFO, "invariant.recovered",
                           "round=%lld name=%s actual=%s prevActual=%s",
                           round, e->name, safe_actual, safe_prev);
                }
            }
            e->state = SS_INV_ST_OK;
        } else {
            drift++;
            if (e->state != SS_INV_ST_DRIFT) {
                (void)ss_atomic_inc64(&g_ss.invariant_drifts);
                if (!g_ss.shutting_down) {
                    ss_inv_safe(e->expected, safe_expected, sizeof(safe_expected));
                    ss_inv_safe(actual, safe_actual, sizeof(safe_actual));
                    ss_inv_safe(e->prev_actual, safe_prev, sizeof(safe_prev));
                    ss_log(SS_LEVEL_WARN, "invariant.drift",
                           "round=%lld name=%s expected=%s actual=%s prevActual=%s line=%d",
                           round, e->name, safe_expected, safe_actual,
                           (safe_prev[0] != '\0') ? safe_prev : "-", e->line_no);
                }
            }
            e->state = SS_INV_ST_DRIFT;

            /* M-E-c：drift + 该行声明了 restore + 全局开启 + 未超限 -> 尝试自动恢复。
             * 每轮每行最多一次恢复（成功则下一轮 tick 记 invariant.recovered）。 */
            if (g_ss_opts.invariant_restore && e->restore_action_count > 0
                && !e->restore_limit_hit && g_ss_opts.invariant_restore_max > 0) {
                if (e->restore_attempts >= g_ss_opts.invariant_restore_max) {
                    ss_inv_note_restore_limit(e, round);
                } else {
                    (void)ss_inv_try_restore(&ctx, e, round, actual);
                }
            }
        }
    }

    (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)ctx.classes);
    if (frame_pushed) {
        (void)(*env)->PopLocalFrame(env, NULL);
    }
    if (g_ss.shutting_down) {
        return;
    }
    took = ss_now_ms() - t0;
    {
        int level = (round == 1 || drift > 0 || recovered > 0 || errors > 0)
                        ? SS_LEVEL_INFO : SS_LEVEL_DEBUG;
        ss_log(level, "invariant.tick",
               "round=%lld intervalMs=%d checks=%d ok=%d drift=%d error=%d recovered=%d "
               "tookMs=%lld hookCallbacks=%lld patchApplies=%lld watchdogTicks=%lld "
               "loadedTotal=%d",
               round, g_ss_opts.invariant_ms, checks, ok, drift, errors, recovered,
               took, g_ss.hook_callbacks, g_ss.hook_patched, g_ss.watchdog_ticks,
               (int)ctx.total);
    }
}

/* ---- 线程 ---------------------------------------------------------------- */

static void JNICALL ss_inv_thread(jvmtiEnv *jvmti_env, JNIEnv *env, void *arg)
{
    (void)arg;

    while (!g_ss.shutting_down) {
        ss_inv_round(jvmti_env, env);
        if (g_ss.shutting_down) {
            break;
        }
        /* 周期睡眠按 100ms 切片，VM 退出时立即停止 */
        {
            unsigned int interval = (unsigned int)g_ss_opts.invariant_ms;
            unsigned int waited = 0;

            while (waited < interval) {
                unsigned int slice = interval - waited;
                if (slice > 100u) {
                    slice = 100u;
                }
                ss_sleep_ms(slice);
                waited += slice;
                if (g_ss.shutting_down) {
                    break;
                }
            }
        }
    }
}

/* ---- 文件解析 ------------------------------------------------------------ */

/* 解析 probe 文本（`<op> key=value ...`）；成功 0，失败 -1（reason 只需用于日志）。 */
static int ss_inv_parse_probe(char *text, ss_invariant_entry *e, const char **reason)
{
    char *p = text;
    int arg_count = 0;

    *reason = "badProbe";
    if (text == NULL || text[0] == '\0') {
        return -1;
    }
    /* 第一个 token = op 名 */
    while (*p == ' ' || *p == '\t') {
        p++;
    }
    {
        char *op_start = p;
        while (*p != '\0' && *p != ' ' && *p != '\t') {
            p++;
        }
        if (*p != '\0') {
            *p = '\0';
            p++;
        }
        if (strcmp(op_start, "getstaticfield") == 0) {
            e->op = SS_INV_OP_GET_STATIC_FIELD;
        } else if (strcmp(op_start, "getinstancefield") == 0) {
            e->op = SS_INV_OP_GET_INSTANCE_FIELD;
        } else if (strcmp(op_start, "callstatic") == 0) {
            e->op = SS_INV_OP_CALL_STATIC;
        } else if (strcmp(op_start, "callinstance") == 0) {
            e->op = SS_INV_OP_CALL_INSTANCE;
        } else {
            /* set* / 未知 op：不变量探测只读，统一 badProbe */
            return -1;
        }
    }
    /* 其余 token = key=value */
    while (*p != '\0') {
        char *tok = NULL;
        char *eq = NULL;
        char key[SS_INVARIANT_NAME_LEN];
        char *value = NULL;

        while (*p == ' ' || *p == '\t') {
            p++;
        }
        if (*p == '\0') {
            break;
        }
        tok = p;
        while (*p != '\0' && *p != ' ' && *p != '\t') {
            p++;
        }
        if (*p != '\0') {
            *p = '\0';
            p++;
        }
        eq = strchr(tok, '=');
        if (eq == NULL || eq == tok) {
            return -1;
        }
        *eq = '\0';
        value = eq + 1;
        ss_strlcpy(key, tok, sizeof(key));
        if (strcmp(key, "class") == 0) {
            if (value[0] == '\0' || strlen(value) >= SS_MAX_CLASS_NAME) {
                return -1;
            }
            ss_strlcpy(e->class_dot, value, sizeof(e->class_dot));
        } else if (strcmp(key, "name") == 0) {
            if (!ss_starts_with(value, "ref:")) {
                return -1;
            }
            if (strlen(value + 4) >= SS_INVARIANT_NAME_LEN) {
                return -1;
            }
            ss_strlcpy(e->ref_alias, value + 4, sizeof(e->ref_alias));
        } else if (strcmp(key, "member") == 0) {
            if (value[0] == '\0' || strlen(value) >= SS_MAX_CLASS_NAME) {
                return -1;
            }
            ss_strlcpy(e->member, value, sizeof(e->member));
        } else if (strcmp(key, "desc") == 0) {
            if (value[0] == '\0' || strlen(value) >= SS_MAX_CLASS_NAME) {
                return -1;
            }
            ss_strlcpy(e->desc, value, sizeof(e->desc));
        } else if (strcmp(key, "save") == 0) {
            if (value[0] == '\0' || strlen(value) >= SS_INVARIANT_NAME_LEN) {
                return -1;
            }
            ss_strlcpy(e->save_alias, value, sizeof(e->save_alias));
        } else if (key[0] == 'a' && key[1] >= '0' && key[1] <= '7' && key[2] == '\0') {
            int idx = key[1] - '0';
            if (idx > arg_count) {
                return -1; /* 参数必须从 a0 起连续声明 */
            }
            ss_strlcpy(e->args[idx], value, sizeof(e->args[idx]));
            if (idx == arg_count) {
                arg_count++;
            }
        } else {
            return -1;
        }
    }
    e->argc = arg_count;

    /* 结构校验 */
    if (e->op == SS_INV_OP_GET_STATIC_FIELD || e->op == SS_INV_OP_CALL_STATIC) {
        if (e->class_dot[0] == '\0') {
            return -1;
        }
    } else if (e->ref_alias[0] == '\0') {
        return -1;
    }
    if (e->member[0] == '\0' || e->desc[0] == '\0') {
        return -1;
    }
    if (e->op == SS_INV_OP_GET_STATIC_FIELD || e->op == SS_INV_OP_GET_INSTANCE_FIELD) {
        ss_inv_vt vt = SS_INV_VT_VOID;
        if (ss_inv_field_desc(e->desc, &vt) != 0) {
            return -1;
        }
        if (e->argc != 0) {
            return -1;
        }
    } else {
        ss_inv_vt params[SS_JNIOPS_MAX_ARGS];
        ss_inv_vt ret = SS_INV_VT_VOID;
        int pc = ss_inv_method_desc(e->desc, params, &ret);
        if (pc < 0 || pc != e->argc) {
            return -1;
        }
    }
    return 0;
}

/* matcher 名称 → 枚举；未知返回 -1。 */
static int ss_inv_parse_matcher(const char *s)
{
    if (ss_strcasecmp_ascii(s, "equals") == 0) {
        return SS_INV_M_EQUALS;
    }
    if (ss_strcasecmp_ascii(s, "notequals") == 0) {
        return SS_INV_M_NOT_EQUALS;
    }
    if (ss_strcasecmp_ascii(s, "contains") == 0) {
        return SS_INV_M_CONTAINS;
    }
    if (ss_strcasecmp_ascii(s, "notcontains") == 0) {
        return SS_INV_M_NOT_CONTAINS;
    }
    if (ss_strcasecmp_ascii(s, "present") == 0) {
        return SS_INV_M_PRESENT;
    }
    if (ss_strcasecmp_ascii(s, "absent") == 0) {
        return SS_INV_M_ABSENT;
    }
    if (ss_strcasecmp_ascii(s, "regex") == 0) {
        return SS_INV_M_REGEX;
    }
    return -1;
}

int ss_invariant_init(const char *file)
{
    FILE *f = NULL;
    char line[SS_INVARIANT_LINE_MAX];
    int line_no = 0;
    int loaded = 0;

    s_entry_count = 0;
    s_parse_skipped = 0;
    memset(s_entries, 0, sizeof(s_entries));
    g_ss.invariant_entries = 0;

    if (file == NULL || file[0] == '\0') {
        ss_log(SS_LEVEL_DEBUG, "invariant.disabled", "reason=noFile");
        return 0;
    }
    f = ss_fopen_utf8(file, "rb");
    if (f == NULL) {
        ss_log(SS_LEVEL_WARN, "invariant.disabled", "reason=badFile path=%s", file);
        return -1;
    }
    while (fgets(line, (int)sizeof(line), f) != NULL) {
        char *s = line;
        size_t len = 0;
        char *fields[6];
        int nf = 0;
        ss_invariant_entry *e = NULL;
        const char *reason = NULL;
        int matcher = -1;
        char name_buf[SS_INVARIANT_NAME_LEN];
        const char *restore_spec = NULL;

        line_no++;
        len = strlen(s);
        while (len > 0 && (s[len - 1] == '\n' || s[len - 1] == '\r')) {
            s[--len] = '\0';
        }
        /* 跳过 UTF-8 BOM */
        if (line_no == 1 && len >= 3
            && (unsigned char)s[0] == 0xEFu
            && (unsigned char)s[1] == 0xBBu
            && (unsigned char)s[2] == 0xBFu) {
            s += 3;
        }
        s = ss_inv_trim(s);
        if (s[0] == '\0' || s[0] == '#') {
            continue;
        }
        if (loaded >= SS_INVARIANT_MAX_ENTRIES) {
            s_parse_skipped++;
            ss_log(SS_LEVEL_WARN, "invariant.limit",
                   "maxEntries=%d line=%d action=stopLoading", SS_INVARIANT_MAX_ENTRIES, line_no);
            break;
        }
        nf = ss_inv_split_tabs(s, fields, 6);
        if (nf < 3) {
            s_parse_skipped++;
            ss_log(SS_LEVEL_WARN, "invariant.error",
                   "round=0 name=- reason=badProbe line=%d", line_no);
            continue;
        }
        /* 先记名字（失败日志能带 name=） */
        name_buf[0] = '\0';
        fields[0] = ss_inv_trim(fields[0]);
        if (fields[0][0] != '\0' && strlen(fields[0]) < SS_INVARIANT_NAME_LEN) {
            ss_strlcpy(name_buf, fields[0], sizeof(name_buf));
        }
        e = &s_entries[loaded];
        memset(e, 0, sizeof(*e));
        e->line_no = line_no;
        if (name_buf[0] == '\0') {
            s_parse_skipped++;
            ss_log(SS_LEVEL_WARN, "invariant.error",
                   "round=0 name=- reason=badProbe line=%d detail=badName", line_no);
            continue;
        }
        ss_strlcpy(e->name, name_buf, sizeof(e->name));
        matcher = ss_inv_parse_matcher(ss_inv_trim(fields[2]));
        if (matcher < 0) {
            s_parse_skipped++;
            ss_log(SS_LEVEL_WARN, "invariant.error",
                   "round=0 name=%s reason=badProbe line=%d detail=badMatcher",
                   name_buf, line_no);
            continue;
        }
        e->matcher = matcher;
        /* expected 允许为空（present/absent 不需要值）；列数不足 4 时视为空串
         * （行尾的空 expected 列在 trim 掉尾随 TAB 后会少一列）。 */
        if (nf >= 4) {
            fields[3] = ss_inv_trim(fields[3]);
            if (strlen(fields[3]) >= SS_INVARIANT_VALUE_LEN) {
                s_parse_skipped++;
                ss_log(SS_LEVEL_WARN, "invariant.error",
                       "round=0 name=%s reason=badProbe line=%d detail=expectedTooLong",
                       name_buf, line_no);
                continue;
            }
            ss_strlcpy(e->expected, fields[3], sizeof(e->expected));
        }
        /* 列 5 = flags（once）或（兼容旧写法）restore spec；列 6 = restore spec。
         * 若第 5 列以 setX/callX 这类恢复 op 名开头，则视为 restore（旧文件不写 restore 时行为不变）。 */
        if (nf >= 5) {
            char *col5 = ss_inv_trim(fields[4]);

            if (ss_inv_is_restore_op(col5)) {
                restore_spec = col5;
            } else {
                if (strstr(col5, "once") != NULL) {
                    e->once = 1;
                }
                if (nf >= 6) {
                    restore_spec = ss_inv_trim(fields[5]);
                }
            }
        }
        if (ss_inv_parse_probe(ss_inv_trim(fields[1]), e, &reason) != 0) {
            s_parse_skipped++;
            ss_log(SS_LEVEL_WARN, "invariant.error",
                   "round=0 name=%s reason=badProbe line=%d", name_buf, line_no);
            continue;
        }
        /* M-E-c：解析 restore spec（最多 SS_INVARIANT_MAX_RESTORE_ACTIONS 个动作）。
         * 多动作分隔符：`|` 或"后面紧跟恢复 op 名的 `;`"（JVM descriptor 里本身含 `;`，
         * 因此不能对分号做无条件切分）。
         * 语法坏掉时保留该行做检测（restore 置空）并记一次 invariant.error detail=badRestore。 */
        if (restore_spec != NULL && restore_spec[0] != '\0') {
            char spec_buf[SS_INVARIANT_RESTORE_SPEC_LEN];
            char *cursor = NULL;
            int bad = 0;
            int action_count = 0;

            if (strlen(restore_spec) >= sizeof(spec_buf)) {
                bad = 1;
            } else {
                ss_strlcpy(spec_buf, restore_spec, sizeof(spec_buf));
                cursor = spec_buf;
                while (cursor != NULL && !bad) {
                    char *sep = NULL;
                    char *seg = NULL;
                    char *q = NULL;

                    for (q = cursor; *q != '\0'; q++) {
                        if (*q == '|') {
                            sep = q;
                            break;
                        }
                        if (*q == ';' && ss_inv_is_restore_op(q + 1)) {
                            sep = q;
                            break;
                        }
                    }
                    if (sep != NULL) {
                        *sep = '\0';
                    }
                    seg = ss_inv_trim(cursor);
                    if (seg[0] != '\0') {
                        if (action_count >= SS_INVARIANT_MAX_RESTORE_ACTIONS) {
                            bad = 1;
                            break;
                        }
                        if (ss_inv_parse_restore_action(seg, &e->restore_actions[action_count]) != 0) {
                            bad = 1;
                            break;
                        }
                        action_count++;
                    }
                    cursor = (sep != NULL) ? (sep + 1) : NULL;
                }
            }
            if (bad) {
                e->restore_action_count = 0;
                ss_log(SS_LEVEL_WARN, "invariant.error",
                       "round=0 name=%s reason=badProbe line=%d detail=badRestore",
                       name_buf, line_no);
            } else {
                e->restore_action_count = action_count;
            }
        }
        loaded++;
    }
    fclose(f);

    if (loaded == 0) {
        ss_log(SS_LEVEL_WARN, "invariant.disabled",
               "reason=badFile path=%s skipped=%d", file, s_parse_skipped);
        return -1;
    }
    s_entry_count = loaded;
    g_ss.invariant_entries = loaded;
    ss_log(SS_LEVEL_INFO, "invariant.config",
           "file=%s entries=%d skipped=%d", file, loaded, s_parse_skipped);
    return 0;
}

int ss_invariant_start(jvmtiEnv *jvmti_env)
{
    JNIEnv *env = NULL;
    jthread thread_obj = NULL;
    jvmtiError err = JVMTI_ERROR_NONE;

    if (g_ss_opts.invariants_file[0] == '\0') {
        /* init 已记 invariant.disabled reason=noFile，这里不再重复 */
        return 0;
    }
    if (s_entry_count <= 0) {
        /* init 已记 invariant.disabled reason=badFile */
        return -1;
    }
    if (g_ss_opts.invariant_ms <= 0) {
        ss_log(SS_LEVEL_INFO, "invariant.disabled", "reason=badInterval invariantMs=%d",
               g_ss_opts.invariant_ms);
        return 0;
    }
    if (jvmti_env == NULL) {
        ss_log(SS_LEVEL_WARN, "invariant.disabled", "reason=noJvmtiEnv");
        return -1;
    }
    if (g_ss.invariant_thread_started) {
        return 0;
    }
    g_ss.invariant_thread_started = 1;

    env = ss_inv_get_env();
    thread_obj = ss_inv_new_thread_obj(env);
    if (thread_obj == NULL) {
        g_ss.invariant_thread_started = 0;
        ss_log(SS_LEVEL_WARN, "invariant.disabled", "reason=newThreadObjectFailed");
        return -1;
    }

    ss_log(SS_LEVEL_INFO, "invariant.start",
           "entries=%d intervalMs=%d restore=%d restoreMax=%d mode=RunAgentThread",
           s_entry_count, g_ss_opts.invariant_ms, g_ss_opts.invariant_restore,
           g_ss_opts.invariant_restore_max);

    err = (*jvmti_env)->RunAgentThread(jvmti_env, thread_obj, ss_inv_thread, NULL,
                                       JVMTI_THREAD_NORM_PRIORITY);
    if (err != JVMTI_ERROR_NONE) {
        g_ss.invariant_thread_started = 0;
        ss_log(SS_LEVEL_WARN, "invariant.disabled",
               "reason=runAgentThreadFailed err=%d", (int)err);
        return -1;
    }
    return 0;
}

void ss_invariant_done(void)
{
    if (g_ss_opts.invariants_file[0] == '\0' || !g_ss.invariant_thread_started) {
        return;
    }
    ss_log(SS_LEVEL_INFO, "invariant.done",
           "rounds=%lld checks=%lld drifts=%lld recovered=%lld errors=%lld "
           "baselines=%lld restoreAttempts=%lld restoreOk=%lld restoreFail=%lld restoreLimits=%lld",
           g_ss.invariant_rounds, g_ss.invariant_checks, g_ss.invariant_drifts,
           g_ss.invariant_recovered, g_ss.invariant_errors,
           g_ss.invariant_baselines, g_ss.invariant_restore_attempts,
           g_ss.invariant_restore_ok, g_ss.invariant_restore_fail,
           g_ss.invariant_restore_limits);
}

void ss_invariant_free(void)
{
    int i = 0;
    JNIEnv *env = ss_inv_get_env();

    /* 基线对象全局引用：只在能拿到 JNIEnv（VM 仍可用）时释放；VM 正在退出时
     * 交给进程退出回收（最多 SS_INVARIANT_MAX_ENTRIES 个引用，不会无限增长）。 */
    if (env == NULL) {
        return;
    }
    for (i = 0; i < s_entry_count; i++) {
        if (s_entries[i].baseline_global != NULL) {
            (*env)->DeleteGlobalRef(env, s_entries[i].baseline_global);
            s_entries[i].baseline_global = NULL;
        }
        s_entries[i].baseline_captured = 0;
    }
}
