/*
 * ss_fieldwatch.c — E6：字段写闸门（FieldModification watch + 即时回写）
 *
 * 线程模型与 ss_watchdog / ss_invariant 一致：RunAgentThread 起独立 agent 线程，
 * 周期（fieldwatchms）同步"受保护对象集合"，其余时间睡眠；不持锁睡眠、不阻塞 Attach Listener。
 *
 * 热路径（FieldModification 回调，发生在游戏线程的字段写里）只做：
 *   armed 身份比较（O(受保护对象数)，小） → 读当前值 → 与期望值比较 → 不同才写回 → 记一行日志。
 * 不做任何分配/JVMTI 重活；异常一律 ExceptionClear。
 *
 * 通用性：类名/字段名/签名/受保护对象来源全部来自运行者 options，agent 不内置任何目标名。
 */
#include "ss_fieldwatch.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdio.h>
#include <string.h>


/* ---- 声明/状态 ----------------------------------------------------------- */

typedef struct {
    char class_dot[SS_FIELDWATCH_NAME_LEN];
    char class_slash[SS_FIELDWATCH_NAME_LEN];
    char field[SS_FIELDWATCH_NAME_LEN];
    char desc[SS_FIELDWATCH_DESC_LEN];
    int  restore_null;      /* 1 = 恢复为 null；0 = capture（恢复 arm 时快照的原值） */
    int  resolved;          /* 1 = 类已找到 + 字段已解析 */
    int  watch_ok;          /* 1 = SetFieldModificationWatch 成功 */
    int  failed_logged;     /* 1 = 已记过解析失败（避免周期刷屏） */
    jfieldID field_id;
} ss_fw_target;

typedef struct {
    char class_dot[SS_FIELDWATCH_NAME_LEN];
    char class_slash[SS_FIELDWATCH_NAME_LEN];
    char method[SS_FIELDWATCH_NAME_LEN];
    char desc[SS_FIELDWATCH_DESC_LEN];
    int  configured;
    int  resolved;
    int  missing_logged;
    jclass klass;           /* 全局引用 */
    jmethodID method_id;
} ss_fw_hook;

typedef struct {
    jobject obj;            /* 全局引用（身份比较用） */
    jfieldID field;
    int target_index;
    int has_saved;          /* capture 模式：是否已快照到原值 */
    jobject saved;          /* 全局引用（原值；可为 NULL） */
    long long last_seen_ms; /* 最近一次被 fieldguard 返回的时刻（抗 Java 表被清：按时间 grace 再 disarm） */
    volatile int dirty;     /* 1 = 有字段写事件，等待 guard 线程回写（回调不直接写，见下） */
    volatile unsigned int dirty_gen; /* 事件代际：回调每次命中 +1，用来识别"处理期间又来了新写" */
    volatile long long event_ms;     /* 最近一次事件时刻：事件先于 store 落地，要等 store 真正写进去 */
    int dirty_retry;
} ss_fw_armed;

static ss_fw_target s_targets[SS_FIELDWATCH_MAX_TARGETS];
static int s_target_count;

static ss_fw_hook s_guard;
static ss_fw_hook s_report;
static ss_fw_hook s_backup;      /* native 侧备份回灌（([Ljava/lang/Object;)V） */
static long long s_last_backup;  /* 上次回灌时刻（毫秒） */

static ss_fw_armed s_armed[SS_FIELDWATCH_MAX_ARMED];
static int s_armed_count;

static jrawMonitorID s_lock;
static volatile int s_enabled;          /* 1 = 至少一个 target 注册成功，回调开始工作 */
static volatile int s_capacity_warned;
static volatile int s_retry_wait;       /* 1 = 本轮有 slot"事件先于 store"，线程应短暂等待后再看 */
static int s_done_logged;
/* 注：不在这里用线程局部变量做递归保护（MinGW DLL 的 TLS 属性不可靠）；
 * 回调只标记 dirty、由 guard 线程回写，回写线程自己触发的事件只是再次标记，不会递归。 */

static jclass s_object_array_class;     /* 全局引用：[Ljava/lang/Object;（IsInstanceOf 判定用） */
static jclass s_object_class;           /* 全局引用：java/lang/Object（NewObjectArray 的元素类型） */

/* ---- 基础工具 ------------------------------------------------------------ */

static JNIEnv *ss_fw_get_env(void)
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
static jthread ss_fw_new_thread_obj(JNIEnv *env)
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

/* 已加载类里按斜杠内部名查 jclass（找不到返回 NULL；不缓存局部引用） */
static jclass ss_fw_find_class(jvmtiEnv *jvmti_env, jint total, jclass *classes,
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

/*
 * 把 "a:b:c[:d]" 拆成最多 4 段（原地写 '\0'）。
 * 返回拆出的段数；空段/超长视为失败。
 */
static int ss_fw_split(char *spec, char *seg[4], size_t seg_size[4])
{
    int n = 0;
    char *p = spec;

    if (spec == NULL || spec[0] == '\0') {
        return 0;
    }
    while (n < 4) {
        char *colon = strchr(p, ':');
        size_t len = 0;

        if (colon != NULL) {
            *colon = '\0';
        }
        len = strlen(p);
        if (len == 0 || len >= seg_size[n]) {
            return 0;
        }
        seg[n] = ss_trim(p);
        if (seg[n][0] == '\0') {
            return 0;
        }
        n++;
        if (colon == NULL) {
            break;
        }
        p = colon + 1;
    }
    return n;
}

/* 字段名允许用 '/' 写多个候选（如 "f_146795_/removalReason"）：运行期映射可能是 SRG 或官方名。 */
static int ss_fw_field_name_matches(const char *spec, const char *actual)
{
    const char *p = spec;

    if (spec == NULL || actual == NULL) {
        return 0;
    }
    while (*p != '\0') {
        const char *slash = strchr(p, '/');
        size_t n = (slash != NULL) ? (size_t)(slash - p) : strlen(p);

        if (strlen(actual) == n && strncmp(p, actual, n) == 0) {
            return 1;
        }
        if (slash == NULL) {
            break;
        }
        p = slash + 1;
    }
    return 0;
}

/* 解析一个 target spec；成功返回 1。 */
static int ss_fw_parse_target(const char *spec, ss_fw_target *out)
{
    char buf[SS_FIELDWATCH_SPEC_LEN];
    char *seg[4] = {NULL, NULL, NULL, NULL};
    size_t sizes[4];
    int n = 0;
    const char *mode = NULL;

    if (spec == NULL || out == NULL) {
        return 0;
    }
    sizes[0] = sizeof(out->class_dot);
    sizes[1] = sizeof(out->field);
    sizes[2] = sizeof(out->desc);
    sizes[3] = sizeof(out->desc);
    ss_strlcpy(buf, spec, sizeof(buf));
    n = ss_fw_split(buf, seg, sizes);
    if (n < 2) {
        return 0;
    }
    memset(out, 0, sizeof(*out));
    ss_strlcpy(out->class_dot, seg[0], sizeof(out->class_dot));
    ss_dots_to_slashes(out->class_dot, out->class_slash, sizeof(out->class_slash));
    ss_strlcpy(out->field, seg[1], sizeof(out->field));
    out->field_id = NULL;
    out->restore_null = 1; /* 缺省 null 模式 */
    if (n >= 3) {
        mode = seg[2];
        if (ss_strcasecmp_ascii(mode, "capture") == 0) {
            out->restore_null = 0;
        } else if (ss_strcasecmp_ascii(mode, "null") != 0) {
            return 0;
        }
    }
    return 1;
}

/* 解析一个 Java hook spec（class:method[:desc]）；成功返回 1。 */
static int ss_fw_parse_hook(const char *spec, const char *default_desc, ss_fw_hook *out)
{
    char buf[SS_FIELDWATCH_SPEC_LEN];
    char *seg[4] = {NULL, NULL, NULL, NULL};
    size_t sizes[4];
    int n = 0;

    if (spec == NULL || spec[0] == '\0' || out == NULL) {
        return 0;
    }
    sizes[0] = sizeof(out->class_dot);
    sizes[1] = sizeof(out->method);
    sizes[2] = sizeof(out->desc);
    sizes[3] = sizeof(out->desc);
    ss_strlcpy(buf, spec, sizeof(buf));
    n = ss_fw_split(buf, seg, sizes);
    if (n < 2) {
        return 0;
    }
    memset(out, 0, sizeof(*out));
    ss_strlcpy(out->class_dot, seg[0], sizeof(out->class_dot));
    ss_dots_to_slashes(out->class_dot, out->class_slash, sizeof(out->class_slash));
    ss_strlcpy(out->method, seg[1], sizeof(out->method));
    ss_strlcpy(out->desc, default_desc, sizeof(out->desc));
    out->configured = 1;
    return 1;
}

/* ---- target / hook 解析（agent 线程周期调用；已解析的不再重复） ----------- */

static void ss_fw_resolve_targets(jvmtiEnv *jvmti_env, JNIEnv *env, jint total, jclass *classes)
{
    int i = 0;

    (void)env; /* 字段解析走 GetClassFields；JNIEnv 保留给调用方签名一致性/未来扩展 */

    for (i = 0; i < s_target_count; i++) {
        ss_fw_target *t = &s_targets[i];
        jclass klass = NULL;
        jfieldID fid = NULL;
        jvmtiError err;

        if (t->resolved) {
            continue;
        }
        klass = ss_fw_find_class(jvmti_env, total, classes, t->class_slash);
        if (klass == NULL) {
            /* 类可能稍后才加载：允许后续再试，只在前几次打印（避免每 sync 刷屏）。 */
            if (t->failed_logged < 3) {
                t->failed_logged++;
                ss_log(SS_LEVEL_WARN, "fieldwatch.target.missing",
                       "index=%d class=%s reason=classNotLoaded tries=%d",
                       i, t->class_dot, t->failed_logged);
            }
            continue;
        }
        /* 按字段名解析 jfieldID + 签名：GetClassFields 拿 jfieldID 列表，GetFieldName 拿名字/签名。
         * （不用 JNI GetFieldID：那需要在 options 里写描述符，而描述符里的 ';' 会被 options 分隔符吃掉。） */
        {
            jint fcount = 0;
            jfieldID *fids = NULL;
            jint fi = 0;

            err = (*jvmti_env)->GetClassFields(jvmti_env, klass, &fcount, &fids);
            if (err != JVMTI_ERROR_NONE) {
                ss_log(SS_LEVEL_WARN, "fieldwatch.target.fail",
                       "index=%d class=%s field=%s reason=GetClassFields err=%d",
                       i, t->class_dot, t->field, (int)err);
                t->resolved = 1;
                t->watch_ok = 0;
                continue;
            }
            for (fi = 0; fi < fcount; fi++) {
                char *fname = NULL;
                char *fsig = NULL;
                jvmtiError nerr = (*jvmti_env)->GetFieldName(jvmti_env, klass, fids[fi],
                                                             &fname, &fsig, NULL);

                if (nerr == JVMTI_ERROR_NONE && fname != NULL && ss_fw_field_name_matches(t->field, fname)) {
                    if (fsig != NULL && fsig[0] != 'L' && fsig[0] != '[') {
                        ss_log(SS_LEVEL_WARN, "fieldwatch.target.fail",
                               "index=%d class=%s field=%s sig=%s reason=notObjectField",
                               i, t->class_dot, t->field, fsig);
                    } else {
                        fid = fids[fi];
                        if (fsig != NULL) {
                            ss_strlcpy(t->desc, fsig, sizeof(t->desc));
                        }
                    }
                }
                if (fname != NULL) {
                    (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)fname);
                }
                if (fsig != NULL) {
                    (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)fsig);
                }
                if (fid != NULL) {
                    break;
                }
            }
            if (fids != NULL) {
                (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)fids);
            }
        }
        if (fid == NULL) {
            ss_log(SS_LEVEL_WARN, "fieldwatch.target.fail",
                   "index=%d class=%s field=%s reason=noSuchFieldOrNotObject",
                   i, t->class_dot, t->field);
            t->resolved = 1; /* 字段不存在：不再重试 */
            t->watch_ok = 0;
            continue;
        }
        err = (*jvmti_env)->SetFieldModificationWatch(jvmti_env, klass, fid);
        t->field_id = fid;
        t->resolved = 1;
        if (err != JVMTI_ERROR_NONE) {
            t->watch_ok = 0;
            ss_log(SS_LEVEL_WARN, "fieldwatch.watch.fail",
                   "index=%d class=%s field=%s err=%d",
                   i, t->class_dot, t->field, (int)err);
        } else {
            t->watch_ok = 1;
            s_enabled = 1;
            ss_log(SS_LEVEL_INFO, "fieldwatch.watch",
                   "index=%d class=%s field=%s desc=%s mode=%s ok=1",
                   i, t->class_dot, t->field, t->desc,
                   t->restore_null ? "null" : "capture");
        }
    }
}

static void ss_fw_resolve_hook(jvmtiEnv *jvmti_env, jint total, jclass *classes,
                               ss_fw_hook *hook, const char *kind)
{
    jclass klass = NULL;
    jmethodID mid = NULL;
    JNIEnv *env = ss_fw_get_env();

    if (!hook->configured || hook->resolved || env == NULL) {
        return;
    }
    klass = ss_fw_find_class(jvmti_env, total, classes, hook->class_slash);
    if (klass == NULL) {
        if (!hook->missing_logged) {
            hook->missing_logged = 1;
            ss_log(SS_LEVEL_WARN, "fieldwatch.hook.missing",
                   "kind=%s class=%s reason=classNotLoaded", kind, hook->class_dot);
        }
        return;
    }
    mid = (*env)->GetStaticMethodID(env, klass, hook->method, hook->desc);
    if (mid == NULL) {
        (void)(*env)->ExceptionClear(env);
        if (!hook->missing_logged) {
            hook->missing_logged = 1;
            ss_log(SS_LEVEL_WARN, "fieldwatch.hook.missing",
                   "kind=%s class=%s method=%s desc=%s reason=noSuchMethod",
                   kind, hook->class_dot, hook->method, hook->desc);
        }
        hook->resolved = 1;
        return;
    }
    hook->method_id = mid;
    hook->klass = (jclass)(*env)->NewGlobalRef(env, klass);
    if (hook->klass == NULL) {
        (void)(*env)->ExceptionClear(env);
        return;
    }
    hook->resolved = 1;
    ss_log(SS_LEVEL_INFO, "fieldwatch.hook",
           "kind=%s class=%s method=%s desc=%s ok=1",
           kind, hook->class_dot, hook->method, hook->desc);
}

/* ---- 受保护对象集合同步 -------------------------------------------------- */

/* 在锁内：把"这轮看到的对象"与已经 armed 的对齐。返回 (added, removed)。 */
static void ss_fw_reconcile(JNIEnv *env, jobject *objs, int count, int *added_out, int *removed_out)
{
    int seen[SS_FIELDWATCH_MAX_ARMED];
    int i = 0;
    int j = 0;
    int added = 0;
    int removed = 0;
    long long now = ss_now_ms();
    long long grace_ms = 2LL * (long long)g_ss_opts.field_backup_ms;

    if (grace_ms < 1000) {
        grace_ms = 1000;
    }
    memset(seen, 0, sizeof(seen));
    if (s_lock != NULL) {
        (void)(*g_ss.jvmti)->RawMonitorEnter(g_ss.jvmti, s_lock);
    }

    /* 1) 标记本轮仍在集合里的已 armed 对象 */
    for (i = 0; i < s_armed_count; i++) {
        for (j = 0; j < count; j++) {
            if ((*env)->IsSameObject(env, s_armed[i].obj, objs[j])) {
                seen[i] = 1;
                break;
            }
        }
    }
    /* 2) 移除不再受保护的对象：按"最后一次被 fieldguard 返回的时间"做 grace 再 disarm。
     *    原因（抗篡改）：对手清空 Java 侧受保护集合时 fieldguard 会返回空——如果立刻 disarm，
     *    native 侧独立持有的实例引用（备份）就丢了；grace 期间 fieldbackup 回调会把实例灌回 Java。 */
    {
        int write = 0;

        for (i = 0; i < s_armed_count; i++) {
            if (seen[i]) {
                s_armed[i].last_seen_ms = now;
                if (write != i) {
                    s_armed[write] = s_armed[i];
                }
                write++;
            } else {
                if (now - s_armed[i].last_seen_ms < grace_ms) {
                    /* grace：先保留（fieldbackup 还有机会把 Java 侧灌回来） */
                    if (write != i) {
                        s_armed[write] = s_armed[i];
                    }
                    write++;
                } else {
                    removed++;
                }
            }
        }
        /* 释放被移除对象的全局引用（在压缩之后，避免误删被搬移的引用） */
        for (i = write; i < s_armed_count; i++) {
            if (s_armed[i].obj != NULL) {
                (void)(*env)->DeleteGlobalRef(env, s_armed[i].obj);
            }
            if (s_armed[i].saved != NULL) {
                (void)(*env)->DeleteGlobalRef(env, s_armed[i].saved);
            }
            memset(&s_armed[i], 0, sizeof(s_armed[i]));
        }
        s_armed_count = write;
    }
    /* 3) 加入新对象 */
    for (j = 0; j < count; j++) {
        int found = 0;

        for (i = 0; i < s_armed_count; i++) {
            if ((*env)->IsSameObject(env, s_armed[i].obj, objs[j])) {
                found = 1;
                break;
            }
        }
        if (found) {
            continue;
        }
        if (s_armed_count >= SS_FIELDWATCH_MAX_ARMED) {
            if (!s_capacity_warned) {
                s_capacity_warned = 1;
                ss_log(SS_LEVEL_WARN, "fieldwatch.arm.limit",
                       "max=%d reason=armedCapacity", SS_FIELDWATCH_MAX_ARMED);
            }
            break;
        }
        {
            ss_fw_armed *slot = &s_armed[s_armed_count];
            int t = 0;

            memset(slot, 0, sizeof(*slot));
            slot->last_seen_ms = now;
            slot->obj = (*env)->NewGlobalRef(env, objs[j]);
            if (slot->obj == NULL) {
                (void)(*env)->ExceptionClear(env);
                continue;
            }
            /* 找 target（按字段 id 反查；同一对象可能被多个 target 监控，但这里一个对象一个槽，
             * 用第一个匹配字段的 target；当前所有 target 都是实体字段，够用）。 */
            for (t = 0; t < s_target_count; t++) {
                if (s_targets[t].resolved && s_targets[t].field_id != NULL) {
                    slot->field = s_targets[t].field_id;
                    slot->target_index = t;
                    break;
                }
            }
            if (slot->field == NULL) {
                (void)(*env)->DeleteGlobalRef(env, slot->obj);
                memset(slot, 0, sizeof(*slot));
                continue;
            }
            if (!s_targets[slot->target_index].restore_null) {
                jobject saved = (*env)->GetObjectField(env, slot->obj, slot->field);

                if ((*env)->ExceptionCheck(env)) {
                    (void)(*env)->ExceptionClear(env);
                    slot->has_saved = 0;
                } else {
                    slot->saved = saved != NULL ? (*env)->NewGlobalRef(env, saved) : NULL;
                    slot->has_saved = 1;
                }
            }
            s_armed_count++;
            added++;
        }
    }
    (void)(*g_ss.jvmti)->RawMonitorExit(g_ss.jvmti, s_lock);
    *added_out = added;
    *removed_out = removed;
}

/* 一轮同步：解析 target/hook → 调 fieldguard 拿受保护对象 → 对齐 armed。 */
static void ss_fw_sync(jvmtiEnv *jvmti_env, JNIEnv *env)
{
    jint total = 0;
    jclass *classes = NULL;
    int need_scan = 0;
    int i = 0;

    if (env == NULL) {
        return;
    }
    for (i = 0; i < s_target_count; i++) {
        if (!s_targets[i].resolved) {
            need_scan = 1;
            break;
        }
    }
    if (!need_scan && s_guard.configured && !s_guard.resolved) {
        need_scan = 1;
    }
    if (!need_scan && s_report.configured && !s_report.resolved) {
        need_scan = 1;
    }
    if (!need_scan && s_backup.configured && !s_backup.resolved) {
        need_scan = 1;
    }
    if (need_scan) {
        if ((*jvmti_env)->GetLoadedClasses(jvmti_env, &total, &classes) != JVMTI_ERROR_NONE) {
            return;
        }
        ss_fw_resolve_targets(jvmti_env, env, total, classes);
        ss_fw_resolve_hook(jvmti_env, total, classes, &s_guard, "guard");
        ss_fw_resolve_hook(jvmti_env, total, classes, &s_report, "report");
        ss_fw_resolve_hook(jvmti_env, total, classes, &s_backup, "backup");
        (void)(*jvmti_env)->Deallocate(jvmti_env, (unsigned char *)classes);
    }

    if (!s_guard.resolved || s_guard.method_id == NULL) {
        return; /* 没有"受保护对象来源"就无法 arm（配置时已 WARN） */
    }
    if ((*env)->PushLocalFrame(env, 64) != 0) {
        return;
    }
    {
        jobject result = (*env)->CallStaticObjectMethod(env, s_guard.klass, s_guard.method_id);
        jobject objs[SS_FIELDWATCH_MAX_ARMED];
        int count = 0;

        if ((*env)->ExceptionCheck(env)) {
            (void)(*env)->ExceptionClear(env);
            ss_atomic_inc64(&g_ss.fieldwatch_errors);
            (void)(*env)->PopLocalFrame(env, NULL);
            return;
        }
        if (result != NULL) {
            jclass cls = (*env)->GetObjectClass(env, result);

            if (cls != NULL && s_object_array_class != NULL
                && (*env)->IsInstanceOf(env, result, s_object_array_class)) {
                jsize len = (*env)->GetArrayLength(env, (jarray)result);

                for (i = 0; i < len && count < SS_FIELDWATCH_MAX_ARMED; i++) {
                    jobject element = (*env)->GetObjectArrayElement(env, (jobjectArray)result, i);

                    if ((*env)->ExceptionCheck(env)) {
                        (void)(*env)->ExceptionClear(env);
                        break;
                    }
                    if (element != NULL) {
                        objs[count++] = element;
                    }
                }
            } else {
                objs[count++] = result;
            }
            if (cls != NULL) {
                (void)(*env)->DeleteLocalRef(env, cls);
            }
        }
        {
            int added = 0;
            int removed = 0;

            ss_fw_reconcile(env, objs, count, &added, &removed);
            g_ss.fieldwatch_armed = s_armed_count;
            if (added != 0 || removed != 0) {
                ss_log(SS_LEVEL_INFO, "fieldwatch.arm",
                       "armed=%d targets=%d added=%d removed=%d",
                       s_armed_count, s_target_count, added, removed);
            }
        }
    }
    /* native 侧备份回灌（抗 Java 表被清）：把 native 独立持有的 armed 实例集合周期性地推给 Java，
     * Java 侧据此恢复存在性权威/受保护集合。只在有 armed 对象时调用（低频）。 */
    if (s_backup.resolved && s_backup.method_id != NULL && s_armed_count > 0) {
        long long now = ss_now_ms();

        if (s_last_backup == 0 || now - s_last_backup >= g_ss_opts.field_backup_ms) {
            jobjectArray arr = NULL;

            s_last_backup = now;
            if (s_object_class == NULL) {
                ss_log(SS_LEVEL_WARN, "fieldwatch.backup.fail", "reason=noObjectClass");
            } else {
                arr = (*env)->NewObjectArray(env, s_armed_count, s_object_class, NULL);
            }
            if ((*env)->ExceptionCheck(env)) {
                ss_log(SS_LEVEL_WARN, "fieldwatch.backup.fail", "reason=NewObjectArray");
                (void)(*env)->ExceptionClear(env);
            } else if (arr != NULL) {
                for (i = 0; i < s_armed_count; i++) {
                    (*env)->SetObjectArrayElement(env, arr, i, s_armed[i].obj);
                    if ((*env)->ExceptionCheck(env)) {
                        ss_log(SS_LEVEL_WARN, "fieldwatch.backup.fail",
                               "reason=SetObjectArrayElement index=%d", i);
                        (void)(*env)->ExceptionClear(env);
                        break;
                    }
                }
                if (!(*env)->ExceptionCheck(env)) {
                    (*env)->CallStaticVoidMethod(env, s_backup.klass, s_backup.method_id, arr);
                }
                if ((*env)->ExceptionCheck(env)) {
                    char err_detail[128] = "";
                    jthrowable thrown = (*env)->ExceptionOccurred(env);

                    if (thrown != NULL) {
                        jclass thrown_cls = (*env)->GetObjectClass(env, thrown);
                        char *sig = NULL;

                        if (thrown_cls != NULL
                            && (*g_ss.jvmti)->GetClassSignature(g_ss.jvmti, thrown_cls, &sig, NULL)
                               == JVMTI_ERROR_NONE && sig != NULL) {
                            ss_strlcpy(err_detail, sig, sizeof(err_detail));
                            (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, (unsigned char *)sig);
                        }
                        if (thrown_cls != NULL) {
                            (void)(*env)->DeleteLocalRef(env, thrown_cls);
                        }
                        (void)(*env)->DeleteLocalRef(env, thrown);
                    }
                    (void)(*env)->ExceptionClear(env);
                    ss_atomic_inc64(&g_ss.fieldwatch_errors);
                    ss_log(SS_LEVEL_WARN, "fieldwatch.backup.fail",
                           "armed=%d reason=javaException class=%s", s_armed_count, err_detail);
                } else {
                    ss_log(SS_LEVEL_INFO, "fieldwatch.backup",
                           "armed=%d ok=1", s_armed_count);
                }
            }
        }
    }
    (void)(*env)->PopLocalFrame(env, NULL);
}

/* ---- FieldModification 回调（热路径） ------------------------------------ */

static void ss_fw_report_restore(JNIEnv *env, const char *field_name)
{
    jstring name = NULL;

    if (env == NULL || !s_report.resolved || s_report.method_id == NULL) {
        return;
    }
    name = (*env)->NewStringUTF(env, field_name);
    if (name == NULL) {
        (void)(*env)->ExceptionClear(env);
        return;
    }
    (*env)->CallStaticVoidMethod(env, s_report.klass, s_report.method_id, name);
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
    }
    (void)(*env)->DeleteLocalRef(env, name);
}

static const char *ss_fw_obj_class_name(JNIEnv *env, jobject obj, char *buf, size_t buf_size)
{
    jclass cls = NULL;

    if (obj == NULL) {
        return "null";
    }
    cls = (*env)->GetObjectClass(env, obj);
    if (cls == NULL) {
        (void)(*env)->ExceptionClear(env);
        return "<unknown>";
    }
    {
        char *sig = NULL;

        if ((*g_ss.jvmti)->GetClassSignature(g_ss.jvmti, cls, &sig, NULL) == JVMTI_ERROR_NONE && sig != NULL) {
            ss_signature_to_dot(sig, buf, buf_size);
            (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, (unsigned char *)sig);
        } else {
            ss_strlcpy(buf, "<unknown>", buf_size);
        }
    }
    (void)(*env)->DeleteLocalRef(env, cls);
    return buf;
}

/*
 * 热路径：只把命中对象标记为 dirty，由 guard 线程（同一 agent 线程，轮询 1ms）回写。
 *
 * 为什么不在回调里直接写：实测 JVM 的 FieldModification 事件发生在**字节码 store 落地之前**
 * （-Xint 下同样如此）：回调里 SetObjectField 会被随后的原始 store 覆盖。改成"回调只标记 +
 * guard 线程尽快回写"，把窗口从"同一指令内"换成"~1ms"，能真正压住攻击值。
 */
static void JNICALL ss_cb_field_modification(jvmtiEnv *jvmti_env, JNIEnv *env, jthread thread,
                                             jmethodID method, jlocation location,
                                             jclass field_klass, jobject object, jfieldID field,
                                             char signature_type, jvalue new_value)
{
    int i = 0;
    int idx = -1;

    (void)jvmti_env;
    (void)thread;
    (void)method;
    (void)location;
    (void)field_klass;
    (void)new_value;

    if (!s_enabled || g_ss.shutting_down || object == NULL) {
        return;
    }
    /* 只处理对象字段（removalReason / levelCallback 都是引用类型）。 */
    if (signature_type != 'L' && signature_type != '[') {
        return;
    }
    ss_atomic_inc64(&g_ss.fieldwatch_events);

    if (s_lock != NULL) {
        (void)(*g_ss.jvmti)->RawMonitorEnter(g_ss.jvmti, s_lock);
    }
    for (i = 0; i < s_armed_count; i++) {
        if (s_armed[i].field == field && (*env)->IsSameObject(env, s_armed[i].obj, object)) {
            idx = i;
            break;
        }
    }
    if (idx >= 0) {
        s_armed[idx].event_ms = ss_now_ms();
        s_armed[idx].dirty = 1;
        s_armed[idx].dirty_gen++;
        if (s_lock != NULL) {
            /* 唤醒 guard 线程立刻回写（RawMonitorWait 阻塞在 s_lock 上）。 */
            (void)(*g_ss.jvmti)->RawMonitorNotify(g_ss.jvmti, s_lock);
        }
    }
    if (s_lock != NULL) {
        (void)(*g_ss.jvmti)->RawMonitorExit(g_ss.jvmti, s_lock);
    }
}

/*
 * guard 线程的一轮回写：收集 dirty 的 armed 槽位（锁内），再在锁外回写。
 *
 * <p>为什么"锁内收集、锁外回写"：armed 集合只由本 agent 线程修改（sync 与 scan 同线程），
 * 回调只置 dirty；所以回写时全局引用不会被人并发释放。回写自身触发的 FieldModification
 * 事件会再次把 dirty 置位，下一轮看到"值 == 期望值"直接清掉，不会自激。
 */
static void ss_fw_guard_scan(JNIEnv *env)
{
    int i = 0;
    int slots[SS_FIELDWATCH_MAX_ARMED];
    unsigned int slot_gens[SS_FIELDWATCH_MAX_ARMED];
    int slot_count = 0;

    if (env == NULL || !s_enabled || g_ss.shutting_down) {
        return;
    }
    if ((*env)->PushLocalFrame(env, 16) != 0) {
        return;
    }
    if (s_lock != NULL) {
        (void)(*g_ss.jvmti)->RawMonitorEnter(g_ss.jvmti, s_lock);
    }
    for (i = 0; i < s_armed_count; i++) {
        if (s_armed[i].dirty) {
            if (slot_count < SS_FIELDWATCH_MAX_ARMED) {
                slot_gens[slot_count] = s_armed[i].dirty_gen;
                slots[slot_count++] = i;
            }
        }
    }
    if (s_lock != NULL) {
        (void)(*g_ss.jvmti)->RawMonitorExit(g_ss.jvmti, s_lock);
    }
    s_retry_wait = 0;

    for (i = 0; i < slot_count; i++) {
        ss_fw_armed *a = &s_armed[slots[i]];
        jobject expected = NULL;
        jobject current = NULL;
        int same = 0;

        if (s_targets[a->target_index].restore_null) {
            expected = NULL;
        } else if (a->has_saved) {
            expected = a->saved;
        }
        current = (*env)->GetObjectField(env, a->obj, a->field);
        if ((*env)->ExceptionCheck(env)) {
            (void)(*env)->ExceptionClear(env);
            ss_atomic_inc64(&g_ss.fieldwatch_errors);
            continue;
        }
        same = (*env)->IsSameObject(env, current, expected);
        {
            char new_name[SS_FIELDWATCH_DESC_LEN * 2] = "";
            const char *new_class = ss_fw_obj_class_name(env, current, new_name, sizeof(new_name));

            if (current != NULL) {
                (void)(*env)->DeleteLocalRef(env, current);
            }
            if (same) {
                /* FieldModification 事件先于字节码 store 落地：这里可能读到"还没写进去"的旧值。
                 * 处理期间若又来新写（代际变化），保持 dirty 交给下一轮。
                 * 否则看"距离最近一次事件过了多久"：< 50ms 说明原始 store 可能还没落地
                 * （线程可能被抢占），保持 dirty 并让 guard 线程等一小段再看；
                 * 超过 50ms 仍是期望值，说明确实无需回写（含我们自己回写触发的事件），清掉。 */
                if (a->dirty_gen != slot_gens[i]) {
                    continue;
                }
                if (ss_now_ms() - a->event_ms < 50) {
                    a->dirty = 1;
                    s_retry_wait = 1;
                } else {
                    a->dirty = 0;
                    a->dirty_retry = 0;
                }
                continue;
            }
            (*env)->SetObjectField(env, a->obj, a->field, expected);
            if ((*env)->ExceptionCheck(env)) {
                (void)(*env)->ExceptionClear(env);
                ss_atomic_inc64(&g_ss.fieldwatch_errors);
                continue;
            }
            ss_atomic_inc64(&g_ss.fieldwatch_restores);
            /* 关键竞态：事件先于 store 落地，我们的回写可能发生在原始 store 之前（被再次覆盖）。
             * 回写后在 ~1ms 窗口内自旋复读：发现又变回攻击值就再写一次。
             * 这段只在"确实发生了回写"时执行（低频），CPU 代价可控。 */
            {
                long long spin_until = ss_now_ms() + 1;
                int rewrites = 0;

                while (rewrites < 8 && ss_now_ms() <= spin_until) {
                    jobject again = (*env)->GetObjectField(env, a->obj, a->field);

                    if ((*env)->ExceptionCheck(env)) {
                        (void)(*env)->ExceptionClear(env);
                        ss_atomic_inc64(&g_ss.fieldwatch_errors);
                        break;
                    }
                    if (!(*env)->IsSameObject(env, again, expected)) {
                        (*env)->SetObjectField(env, a->obj, a->field, expected);
                        rewrites++;
                        if ((*env)->ExceptionCheck(env)) {
                            (void)(*env)->ExceptionClear(env);
                            ss_atomic_inc64(&g_ss.fieldwatch_errors);
                        }
                    }
                    if (again != NULL) {
                        (void)(*env)->DeleteLocalRef(env, again);
                    }
                }
                if (rewrites > 0) {
                    ss_log(SS_LEVEL_WARN, "fieldwatch.restore.rewrite",
                           "field=%s rewrites=%d", s_targets[a->target_index].field, rewrites);
                }
            }
            if (a->dirty_gen == slot_gens[i]) {
                a->dirty = 0;
                a->dirty_retry = 0;
            }
            {
                char expected_name[SS_FIELDWATCH_DESC_LEN * 2] = "";
                const char *expected_class =
                        ss_fw_obj_class_name(env, expected, expected_name, sizeof(expected_name));

                ss_log(SS_LEVEL_WARN, "fieldwatch.restore",
                       "field=%s new=%s expected=%s restores=%lld",
                       s_targets[a->target_index].field, new_class, expected_class,
                       g_ss.fieldwatch_restores);
                ss_fw_report_restore(env, s_targets[a->target_index].field);
            }
        }
    }
    (void)(*env)->PopLocalFrame(env, NULL);
}

void ss_fieldwatch_install_callback(jvmtiEventCallbacks *callbacks)
{
    if (callbacks != NULL) {
        callbacks->FieldModification = ss_cb_field_modification;
    }
}

/* ---- agent 线程 ---------------------------------------------------------- */

static void JNICALL ss_fw_thread(jvmtiEnv *jvmti_env, JNIEnv *env, void *arg)
{
    long long last_sync = 0;
    int period = g_ss_opts.fieldwatch_ms;

    (void)arg;
    if (period < SS_FIELDWATCH_MIN_MS) {
        period = SS_FIELDWATCH_MIN_MS;
    }
    while (!g_ss.shutting_down) {
        long long now = ss_now_ms();

        /* 1) 高优先级：尽快回写 dirty 字段（回调只标记不写，见 ss_cb_field_modification 注释）。 */
        ss_fw_guard_scan(env);
        if (s_retry_wait) {
            /* "事件已到、store 还没落地"的窄窗口：短暂让出，等原始 store 完成后下一轮再看
             * （Windows sleep 粒度约 15ms，此处只用一次，不做忙等）。 */
            ss_sleep_ms(2);
        }
        /* 2) 低优先级：周期同步受保护对象集合 / 解析 target 类。 */
        if (last_sync == 0 || now - last_sync >= period) {
            last_sync = now;
            ss_atomic_inc64(&g_ss.fieldwatch_syncs);
            ss_fw_sync(jvmti_env, env);
        }
        /* 3) 阻塞等待：回调里 RawMonitorNotify 会把本线程立刻唤醒（无需忙等/睡眠轮询）；
         *    最多等 period 毫秒（兜底周期同步）；shutting_down 时由 VMDeath 侧唤醒/直接退出。 */
        if (s_lock != NULL) {
            int pending = 0;
            int i = 0;

            (void)(*g_ss.jvmti)->RawMonitorEnter(g_ss.jvmti, s_lock);
            for (i = 0; i < s_armed_count; i++) {
                if (s_armed[i].dirty) {
                    pending = 1;
                    break;
                }
            }
            if (!pending && !g_ss.shutting_down) {
                (void)(*g_ss.jvmti)->RawMonitorWait(g_ss.jvmti, s_lock, (jlong)period);
            }
            (void)(*g_ss.jvmti)->RawMonitorExit(g_ss.jvmti, s_lock);
        } else {
            ss_sleep_ms((unsigned int)period);
        }
    }
    ss_log(SS_LEVEL_INFO, "fieldwatch.done",
           "events=%lld restores=%lld errors=%lld armed=%lld syncs=%lld",
           g_ss.fieldwatch_events, g_ss.fieldwatch_restores, g_ss.fieldwatch_errors,
           g_ss.fieldwatch_armed, g_ss.fieldwatch_syncs);
}

/* ---- 启动/收尾 ----------------------------------------------------------- */

static int ss_fw_parse_all(void)
{
    int i = 0;

    for (i = 0; i < g_ss_opts.fieldwatch_count && i < SS_FIELDWATCH_MAX_TARGETS; i++) {
        if (!ss_fw_parse_target(g_ss_opts.fieldwatch[i], &s_targets[s_target_count])) {
            ss_log(SS_LEVEL_WARN, "fieldwatch.config.bad",
                   "index=%d spec=%s reason=badSpec(expected class:field[:null|capture])",
                   i, g_ss_opts.fieldwatch[i]);
            continue;
        }
        ss_log(SS_LEVEL_INFO, "fieldwatch.config",
               "index=%d class=%s field=%s desc=%s mode=%s",
               s_target_count, s_targets[s_target_count].class_dot,
               s_targets[s_target_count].field, s_targets[s_target_count].desc,
               s_targets[s_target_count].restore_null ? "null" : "capture");
        s_target_count++;
    }
    if (g_ss_opts.field_guard[0] != '\0') {
        if (!ss_fw_parse_hook(g_ss_opts.field_guard, "()[Ljava/lang/Object;", &s_guard)) {
            ss_log(SS_LEVEL_WARN, "fieldwatch.config.bad",
                   "key=fieldguard spec=%s reason=badSpec(expected class:method)",
                   g_ss_opts.field_guard);
        }
    }
    if (g_ss_opts.field_report[0] != '\0') {
        if (!ss_fw_parse_hook(g_ss_opts.field_report, "(Ljava/lang/String;)V", &s_report)) {
            ss_log(SS_LEVEL_WARN, "fieldwatch.config.bad",
                   "key=fieldreport spec=%s reason=badSpec(expected class:method)",
                   g_ss_opts.field_report);
        }
    }
    if (g_ss_opts.field_backup[0] != '\0') {
        if (!ss_fw_parse_hook(g_ss_opts.field_backup, "([Ljava/lang/Object;)V", &s_backup)) {
            ss_log(SS_LEVEL_WARN, "fieldwatch.config.bad",
                   "key=fieldbackup spec=%s reason=badSpec(expected class:method)",
                   g_ss_opts.field_backup);
        }
    }
    return s_target_count;
}

int ss_fieldwatch_start(jvmtiEnv *jvmti_env)
{
    jvmtiError err;
    JNIEnv *env = NULL;
    int targets = 0;

    if (g_ss_opts.fieldwatch_count <= 0) {
        ss_log(SS_LEVEL_DEBUG, "fieldwatch.disabled", "reason=notConfigured");
        return 0;
    }
    if (!g_ss.caps_field_modification) {
        ss_log(SS_LEVEL_WARN, "fieldwatch.disabled",
               "reason=noFieldModificationCapability action=degraded");
        return -1;
    }
    targets = ss_fw_parse_all();
    if (targets <= 0) {
        ss_log(SS_LEVEL_WARN, "fieldwatch.disabled", "reason=noValidTargets");
        return -1;
    }
    if (!s_guard.configured) {
        ss_log(SS_LEVEL_WARN, "fieldwatch.guard.missing",
               "effect=noArmedObjects（配置 fieldguard= 才会真正拦截）");
    }

    env = ss_fw_get_env();
    if (env != NULL) {
        jclass arr = (*env)->FindClass(env, "[Ljava/lang/Object;");

        if (arr == NULL) {
            ss_log(SS_LEVEL_WARN, "fieldwatch.arrayclass.fail", "reason=FindClassNull");
            ss_log(SS_LEVEL_WARN, "fieldwatch.arrayclass.fail", "reason=FindClassNull");
            (void)(*env)->ExceptionClear(env);
        } else {
            s_object_array_class = (jclass)(*env)->NewGlobalRef(env, arr);
            ss_log(SS_LEVEL_INFO, "fieldwatch.arrayclass",
                   "ok=%d globalNull=%d", s_object_array_class != NULL ? 1 : 0,
                   s_object_array_class == NULL ? 1 : 0);
        }
        {
            jclass obj_cls = (*env)->FindClass(env, "java/lang/Object");

            if (obj_cls != NULL) {
                s_object_class = (jclass)(*env)->NewGlobalRef(env, obj_cls);
            }
            if ((*env)->ExceptionCheck(env)) {
                (void)(*env)->ExceptionClear(env);
            }
        }
        if ((*env)->ExceptionCheck(env)) {
            (void)(*env)->ExceptionClear(env);
        }
    } else {
        ss_log(SS_LEVEL_WARN, "fieldwatch.arrayclass.fail", "reason=noJniEnv");
    }

    err = (*jvmti_env)->CreateRawMonitor(jvmti_env, "starsword_jvmti_fieldwatch", &s_lock);
    if (err != JVMTI_ERROR_NONE) {
        s_lock = NULL;
        ss_log(SS_LEVEL_WARN, "fieldwatch.lock", "ok=0 err=%d action=degradedUnlocked",
               (int)err);
    } else {
        ss_log(SS_LEVEL_INFO, "fieldwatch.lock", "ok=1");
    }

    err = (*jvmti_env)->SetEventNotificationMode(jvmti_env, JVMTI_ENABLE,
                                                 JVMTI_EVENT_FIELD_MODIFICATION, NULL);
    if (err != JVMTI_ERROR_NONE) {
        ss_log(SS_LEVEL_WARN, "fieldwatch.disabled",
               "reason=enableEventFailed err=%d", (int)err);
        return -1;
    }
    ss_log(SS_LEVEL_INFO, "fieldwatch.event", "event=field_modification ok=1");

    if ((*jvmti_env)->RunAgentThread(jvmti_env, ss_fw_new_thread_obj(env), &ss_fw_thread,
                                     NULL, JVMTI_THREAD_NORM_PRIORITY) != JVMTI_ERROR_NONE) {
        ss_log(SS_LEVEL_WARN, "fieldwatch.disabled", "reason=runAgentThreadFailed");
        return -1;
    }
    g_ss.fieldwatch_thread_started = 1;
    ss_log(SS_LEVEL_INFO, "fieldwatch.start",
           "targets=%d guard=%s report=%s backup=%s syncMs=%d backupMs=%d",
           targets, s_guard.configured ? "yes" : "no",
           s_report.configured ? "yes" : "no",
           s_backup.configured ? "yes" : "no",
           g_ss_opts.fieldwatch_ms, g_ss_opts.field_backup_ms);
    return 0;
}

void ss_fieldwatch_done(void)
{
    JNIEnv *env = NULL;

    if (!g_ss.fieldwatch_thread_started && g_ss_opts.fieldwatch_count <= 0) {
        return;
    }
    if (s_done_logged) {
        return;
    }
    s_done_logged = 1;
    ss_log(SS_LEVEL_INFO, "fieldwatch.done",
           "events=%lld restores=%lld errors=%lld armed=%lld syncs=%lld",
           g_ss.fieldwatch_events, g_ss.fieldwatch_restores, g_ss.fieldwatch_errors,
           g_ss.fieldwatch_armed, g_ss.fieldwatch_syncs);
    s_enabled = 0;
    /* 唤醒可能还阻塞在 RawMonitorWait 上的 guard 线程，让它尽快退出。 */
    if (s_lock != NULL) {
        (void)(*g_ss.jvmti)->RawMonitorEnter(g_ss.jvmti, s_lock);
        (void)(*g_ss.jvmti)->RawMonitorNotify(g_ss.jvmti, s_lock);
        (void)(*g_ss.jvmti)->RawMonitorExit(g_ss.jvmti, s_lock);
    }
    if (g_ss.shutting_down) {
        /* VMDeath 路径：全局引用随进程退出回收，不要再碰 JNI（避免 VM 已半停时访问堆）。 */
        return;
    }
    env = ss_fw_get_env();
    if (env != NULL) {
        int i = 0;

        for (i = 0; i < s_armed_count; i++) {
            if (s_armed[i].obj != NULL) {
                (void)(*env)->DeleteGlobalRef(env, s_armed[i].obj);
            }
            if (s_armed[i].saved != NULL) {
                (void)(*env)->DeleteGlobalRef(env, s_armed[i].saved);
            }
            memset(&s_armed[i], 0, sizeof(s_armed[i]));
        }
        s_armed_count = 0;
        if (s_guard.klass != NULL) {
            (void)(*env)->DeleteGlobalRef(env, s_guard.klass);
            s_guard.klass = NULL;
        }
        if (s_report.klass != NULL) {
            (void)(*env)->DeleteGlobalRef(env, s_report.klass);
            s_report.klass = NULL;
        }
        if (s_object_array_class != NULL) {
            (void)(*env)->DeleteGlobalRef(env, s_object_array_class);
            s_object_array_class = NULL;
        }
        if (s_object_class != NULL) {
            (void)(*env)->DeleteGlobalRef(env, s_object_class);
            s_object_class = NULL;
        }
    }
}
