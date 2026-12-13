/*
 * ss_restore.c — nativecmd 的原字节抓取缓存与 RedefineClasses 回写
 *
 * 详见 ss_restore.h 的线程模型/边界说明。这里刻意保持"单写者 + 无锁"：
 *   - pending 标志/类名/字节只由 nativecmd 轮询线程写；
 *   - ClassFileLoadHook 只读 pending，并在匹配时分配一份字节（malloc）；
 *   - 缓存条目在 end_capture 内搬运，之后只读。
 */
#include "ss_restore.h"
#include "ss_jvmti.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdlib.h>
#include <string.h>

#define SS_RESTORE_MAX_CLASSES 64

typedef struct ss_restore_entry {
    char name_slash[SS_MAX_CLASS_NAME];
    char name_dot[SS_MAX_CLASS_NAME];
    unsigned char *bytes;
    size_t bytes_len;
    int valid;
} ss_restore_entry;

static ss_restore_entry s_entries[SS_RESTORE_MAX_CLASSES];

/* 单次抓取请求（只允许一个在途；nativecmd 命令线程串行执行） */
static volatile int s_cap_pending;
static volatile int s_cap_done;
static char s_cap_name[SS_MAX_CLASS_NAME];
static jclass s_cap_class;               /* global ref；end_capture 释放 */
static unsigned char *s_cap_bytes;
static size_t s_cap_len;

static int ss_restore_find_index(const char *name_slash)
{
    int i = 0;

    if (name_slash == NULL || name_slash[0] == '\0') {
        return -1;
    }
    for (i = 0; i < SS_RESTORE_MAX_CLASSES; i++) {
        if (s_entries[i].valid && strcmp(s_entries[i].name_slash, name_slash) == 0) {
            return i;
        }
    }
    return -1;
}

void ss_restore_reset(void)
{
    int i = 0;

    for (i = 0; i < SS_RESTORE_MAX_CLASSES; i++) {
        if (s_entries[i].bytes != NULL) {
            free(s_entries[i].bytes);
        }
        memset(&s_entries[i], 0, sizeof(s_entries[i]));
    }
    if (s_cap_bytes != NULL) {
        free(s_cap_bytes);
        s_cap_bytes = NULL;
    }
    s_cap_len = 0;
    s_cap_pending = 0;
    s_cap_done = 0;
    s_cap_class = NULL;
    s_cap_name[0] = '\0';
}

int ss_restore_count(void)
{
    int i = 0;
    int n = 0;

    for (i = 0; i < SS_RESTORE_MAX_CLASSES; i++) {
        if (s_entries[i].valid) {
            n++;
        }
    }
    return n;
}

int ss_restore_has(const char *name_slash)
{
    return ss_restore_find_index(name_slash) >= 0 ? 1 : 0;
}

const unsigned char *ss_restore_bytes(const char *name_slash, size_t *out_len)
{
    int idx = ss_restore_find_index(name_slash);

    if (out_len != NULL) {
        *out_len = 0;
    }
    if (idx < 0) {
        return NULL;
    }
    if (out_len != NULL) {
        *out_len = s_entries[idx].bytes_len;
    }
    return s_entries[idx].bytes;
}

int ss_restore_begin_capture(jvmtiEnv *jvmti, JNIEnv *env, jclass klass,
                             const char *name_slash)
{
    int i = 0;
    int slot = -1;

    (void)jvmti;

    if (env == NULL || klass == NULL || name_slash == NULL || name_slash[0] == '\0') {
        return 0;
    }
    if (ss_restore_has(name_slash)) {
        return 0;
    }
    if (s_cap_pending) {
        return 0; /* 单写者约定下不应发生；保守拒绝 */
    }
    if (ss_restore_count() >= SS_RESTORE_MAX_CLASSES) {
        ss_log(SS_LEVEL_WARN, "nativecmd.restore.cache.full",
               "limit=%d action=skipCapture class=%s", SS_RESTORE_MAX_CLASSES,
               s_entries[0].name_dot[0] != '\0' ? s_entries[0].name_dot : "?");
        return 0;
    }
    for (i = 0; i < SS_RESTORE_MAX_CLASSES; i++) {
        if (!s_entries[i].valid) {
            slot = i;
            break;
        }
    }
    if (slot < 0) {
        return 0;
    }

    if (s_cap_bytes != NULL) {
        free(s_cap_bytes);
        s_cap_bytes = NULL;
    }
    s_cap_len = 0;
    s_cap_done = 0;
    ss_strlcpy(s_cap_name, name_slash, sizeof(s_cap_name));
    s_cap_class = (jclass)(*env)->NewGlobalRef(env, klass);
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
    }
    s_cap_pending = 1;
    return 1;
}

void ss_restore_capture_hook(jvmtiEnv *jvmti, JNIEnv *env,
                             jclass class_being_redefined, const char *name,
                             const unsigned char *class_data, size_t class_data_len)
{
    int match = 0;
    char dotted[SS_MAX_CLASS_NAME];
    unsigned char *copy = NULL;

    (void)jvmti;

    if (!s_cap_pending || s_cap_done || class_data == NULL || class_data_len == 0) {
        return;
    }
    if (name != NULL) {
        match = (strcmp(name, s_cap_name) == 0) ? 1 : 0;
    } else if (env != NULL && s_cap_class != NULL && class_being_redefined != NULL) {
        match = ((*env)->IsSameObject(env, s_cap_class, class_being_redefined) == JNI_TRUE) ? 1 : 0;
        if ((*env)->ExceptionCheck(env)) {
            (void)(*env)->ExceptionClear(env);
            match = 0;
        }
    }
    if (!match) {
        return;
    }

    copy = (unsigned char *)malloc(class_data_len);
    if (copy == NULL) {
        ss_log(SS_LEVEL_WARN, "nativecmd.restore.capture.fail",
               "class=%s reason=out-of-memory", s_cap_name);
        return;
    }
    memcpy(copy, class_data, class_data_len);
    s_cap_bytes = copy;
    s_cap_len = class_data_len;
    s_cap_done = 1;

    ss_slashes_to_dots(s_cap_name, dotted, sizeof(dotted));
    ss_log(SS_LEVEL_INFO, "nativecmd.restore.capture",
           "class=%s bytes=%ld", dotted, (long)class_data_len);
}

int ss_restore_capture_ok(void)
{
    return (s_cap_pending && s_cap_done && s_cap_bytes != NULL && s_cap_len > 0) ? 1 : 0;
}

void ss_restore_end_capture(jvmtiEnv *jvmti, JNIEnv *env)
{
    int slot = -1;
    int i = 0;

    (void)jvmti;

    if (s_cap_pending) {
        if (s_cap_done && s_cap_bytes != NULL && s_cap_len > 0
            && !ss_restore_has(s_cap_name)) {
            for (i = 0; i < SS_RESTORE_MAX_CLASSES; i++) {
                if (!s_entries[i].valid) {
                    slot = i;
                    break;
                }
            }
            if (slot >= 0) {
                s_entries[slot].valid = 1;
                ss_strlcpy(s_entries[slot].name_slash, s_cap_name,
                           sizeof(s_entries[slot].name_slash));
                ss_slashes_to_dots(s_cap_name, s_entries[slot].name_dot,
                                   sizeof(s_entries[slot].name_dot));
                s_entries[slot].bytes = s_cap_bytes;
                s_entries[slot].bytes_len = s_cap_len;
                s_cap_bytes = NULL;
                s_cap_len = 0;
            } else {
                ss_log(SS_LEVEL_WARN, "nativecmd.restore.capture.full",
                       "class=%s action=discard", s_cap_name);
            }
        }
    }
    if (s_cap_bytes != NULL) {
        free(s_cap_bytes);
        s_cap_bytes = NULL;
    }
    s_cap_len = 0;
    s_cap_done = 0;
    s_cap_pending = 0;
    s_cap_name[0] = '\0';
    if (env != NULL && s_cap_class != NULL) {
        (*env)->DeleteGlobalRef(env, s_cap_class);
        if ((*env)->ExceptionCheck(env)) {
            (void)(*env)->ExceptionClear(env);
        }
    }
    s_cap_class = NULL;
}

jclass ss_restore_find_loaded(jvmtiEnv *jvmti, const char *name_slash)
{
    jint total = 0;
    jclass *classes = NULL;
    jclass found = NULL;
    char want[SS_MAX_CLASS_NAME + 8];
    jint i = 0;

    if (jvmti == NULL || name_slash == NULL || name_slash[0] == '\0') {
        return NULL;
    }
    snprintf(want, sizeof(want), "L%s;", name_slash);
    if (ss_jv_get_loaded_classes(jvmti, &total, &classes) != JVMTI_ERROR_NONE
        || classes == NULL) {
        return NULL;
    }
    for (i = 0; i < total; i++) {
        char *sig = NULL;

        if ((*jvmti)->GetClassSignature(jvmti, classes[i], &sig, NULL)
            != JVMTI_ERROR_NONE || sig == NULL) {
            continue;
        }
        if (strcmp(sig, want) == 0) {
            found = classes[i];
            (void)(*jvmti)->Deallocate(jvmti, (unsigned char *)sig);
            break;
        }
        (void)(*jvmti)->Deallocate(jvmti, (unsigned char *)sig);
    }
    (void)(*jvmti)->Deallocate(jvmti, (unsigned char *)classes);
    return found;
}

int ss_restore_apply_one(jvmtiEnv *jvmti, JNIEnv *env, const char *name_slash,
                         int *out_bytes, char *reason, size_t reason_size)
{
    int idx = ss_restore_find_index(name_slash);
    jclass klass = NULL;
    jvmtiClassDefinition def;
    jvmtiError err;
    char dotted[SS_MAX_CLASS_NAME];

    if (out_bytes != NULL) {
        *out_bytes = 0;
    }
    if (reason != NULL && reason_size > 0) {
        reason[0] = '\0';
    }
    ss_slashes_to_dots(name_slash != NULL ? name_slash : "?", dotted, sizeof(dotted));

    if (idx < 0) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "undo-unavailable", reason_size);
        }
        ss_log(SS_LEVEL_WARN, "nativecmd.restore", "class=%s ok=0 bytes=0 reason=undo-unavailable",
               dotted);
        return 0;
    }
    if (jvmti == NULL || env == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-env", reason_size);
        }
        return 0;
    }
    klass = ss_restore_find_loaded(jvmti, name_slash);
    if (klass == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "not-loaded", reason_size);
        }
        ss_log(SS_LEVEL_WARN, "nativecmd.restore", "class=%s ok=0 bytes=0 reason=not-loaded",
               dotted);
        return 0;
    }

    memset(&def, 0, sizeof(def));
    def.klass = klass;
    def.class_byte_count = (jint)s_entries[idx].bytes_len;
    def.class_bytes = s_entries[idx].bytes;
    err = ss_jv_redefine(jvmti, 1, &def);
    if (err != JVMTI_ERROR_NONE) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "redefine-failed", reason_size);
        }
        ss_log(SS_LEVEL_WARN, "nativecmd.restore", "class=%s ok=0 bytes=%ld reason=redefine-failed err=%d",
               dotted, (long)s_entries[idx].bytes_len, (int)err);
        return 0;
    }
    if (out_bytes != NULL) {
        *out_bytes = (int)s_entries[idx].bytes_len;
    }
    ss_log(SS_LEVEL_INFO, "nativecmd.restore", "class=%s ok=1 bytes=%ld",
           dotted, (long)s_entries[idx].bytes_len);
    return 1;
}

void ss_restore_apply_all(jvmtiEnv *jvmti, JNIEnv *env, int *done, int *failed)
{
    int d = 0;
    int f = 0;
    int i = 0;

    for (i = 0; i < SS_RESTORE_MAX_CLASSES; i++) {
        int bytes = 0;
        char reason[64];

        if (!s_entries[i].valid) {
            continue;
        }
        reason[0] = '\0';
        if (ss_restore_apply_one(jvmti, env, s_entries[i].name_slash, &bytes,
                                 reason, sizeof(reason))) {
            d++;
        } else {
            f++;
        }
    }
    if (done != NULL) {
        *done = d;
    }
    if (failed != NULL) {
        *failed = f;
    }
}

void ss_restore_free(void)
{
    ss_restore_reset();
}
