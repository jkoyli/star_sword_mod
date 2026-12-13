/*
 * ss_deepremove.c — holder 静态字段访问 + deepremove / swapcontainer / rereg
 *
 * 首期最小实现，边界见 ss_deepremove.h。所有 JNI 调用后都清异常；任何字段
 * 缺失都返回可读 token，不构造新 MC 对象、不调 mod 包装方法。
 */
#include "ss_deepremove.h"
#include "ss_log.h"
#include "ss_restore.h"
#include "ss_util.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* ---- spec / holder 缓存 -------------------------------------------------- */

static int s_spec_ok;
static char s_class_dot[SS_MAX_CLASS_NAME];
static char s_class_slash[SS_MAX_CLASS_NAME];
static char s_listener_field[128];
static char s_bus_field[128];
static char s_expected_field[128];

static jclass s_holder;                 /* global ref */
static int s_fields_ready;
static jfieldID s_listener_id;
static jfieldID s_bus_id;
static jfieldID s_expected_id;
static jfieldID s_levels_id;
static char s_listener_sig[256];
static char s_bus_sig[256];
static char s_levels_sig[256];

/* 常见官方名 + SRG 名候选（首期只覆盖这两个命名面；找不到就干净失败）。 */
static const char *const SS_LEVEL_FIELD_CANDIDATES[] = {
    "entityTickList", "f_143244_", "visibleEntityStorage", "f_143247_", "byUuid"
};
static const char *const SS_TICK_ACTIVE_CANDIDATES[] = {
    "active", "f_156893_", "byUuid", "f_156894_"
};
static const char *const SS_VISIBLE_CANDIDATES[] = {
    "byId", "f_156907_", "visibleEntityStorage", "f_143247_"
};

static void ss_dr_clear_exc(JNIEnv *env)
{
    if (env != NULL && (*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
    }
}

int ss_deepremove_init(const char *spec)
{
    char buf[SS_NATIVECMD_SPEC_LEN];
    char *p = NULL;
    char *colon = NULL;
    size_t n = 0;

    s_spec_ok = 0;
    s_holder = NULL;
    s_fields_ready = 0;
    if (spec == NULL || spec[0] == '\0') {
        return 0;
    }
    ss_strlcpy(buf, spec, sizeof(buf));

    p = buf;
    colon = strchr(p, ':');
    if (colon == NULL) {
        return 0;
    }
    n = (size_t)(colon - p);
    if (n == 0 || n >= sizeof(s_class_dot)) {
        return 0;
    }
    memcpy(s_class_dot, p, n);
    s_class_dot[n] = '\0';
    ss_dots_to_slashes(s_class_dot, s_class_slash, sizeof(s_class_slash));
    p = colon + 1;

    colon = strchr(p, ':');
    if (colon == NULL) {
        return 0;
    }
    n = (size_t)(colon - p);
    if (n == 0 || n >= sizeof(s_listener_field)) {
        return 0;
    }
    memcpy(s_listener_field, p, n);
    s_listener_field[n] = '\0';
    p = colon + 1;

    colon = strchr(p, ':');
    if (colon == NULL) {
        return 0;
    }
    n = (size_t)(colon - p);
    if (n == 0 || n >= sizeof(s_bus_field)) {
        return 0;
    }
    memcpy(s_bus_field, p, n);
    s_bus_field[n] = '\0';
    p = colon + 1;

    if (p[0] == '\0' || strlen(p) >= sizeof(s_expected_field)) {
        return 0;
    }
    ss_strlcpy(s_expected_field, p, sizeof(s_expected_field));
    s_spec_ok = 1;
    return 1;
}

int ss_deepremove_spec_ok(void)
{
    return s_spec_ok;
}

/* ---- 类 / 字段解析 ------------------------------------------------------- */

static jclass ss_dr_holder(JNIEnv *env, jvmtiEnv *jvmti)
{
    if (s_holder != NULL) {
        return s_holder;
    }
    if (env == NULL || !s_spec_ok) {
        return NULL;
    }
    {
        jclass local = (*env)->FindClass(env, s_class_slash);

        if ((*env)->ExceptionCheck(env)) {
            (void)(*env)->ExceptionClear(env);
            local = NULL;
        }
        if (local == NULL) {
            local = ss_restore_find_loaded(jvmti, s_class_slash);
        }
        if (local != NULL) {
            s_holder = (jclass)(*env)->NewGlobalRef(env, local);
            if ((*env)->ExceptionCheck(env)) {
                (void)(*env)->ExceptionClear(env);
                s_holder = NULL;
            }
        }
    }
    return s_holder;
}

/*
 * 在 class 及其父类里按字段名找声明；static_only=1 只接受 ACC_STATIC。
 * 找到后返回 1，*out_id / out_sig 填好。
 *
 * 注意：这里直接用 GetClassFields 返回的 jfieldID（JVMTI 明确保证它可当 JNI
 * field ID 使用），**不要**再用 GetFieldID(env, k, name, sig) 反查。在
 * RunAgentThread 线程上对同一 jclass 反查会抛 NoSuchFieldError（B 段自测实测），
 * 导致 holder 字段全部解析失败、rereg/deepremove 退化成 no-holder。
 */
static int ss_dr_find_field(jvmtiEnv *jvmti, JNIEnv *env, jclass klass,
                            const char *want, int static_only,
                            jfieldID *out_id, char *out_sig, size_t out_sig_size)
{
    jclass k = klass;

    if (jvmti == NULL || env == NULL || klass == NULL || want == NULL) {
        return 0;
    }
    while (k != NULL) {
        jint count = 0;
        jfieldID *fields = NULL;
        jint i = 0;
        int found = 0;

        if ((*jvmti)->GetClassFields(jvmti, k, &count, &fields) != JVMTI_ERROR_NONE
            || fields == NULL) {
            break;
        }
        for (i = 0; i < count; i++) {
            char *name = NULL;
            char *sig = NULL;
            char *generic = NULL;
            jint mods = 0;

            if ((*jvmti)->GetFieldName(jvmti, k, fields[i], &name, &sig, &generic)
                != JVMTI_ERROR_NONE) {
                continue;
            }
            (void)(*jvmti)->GetFieldModifiers(jvmti, k, fields[i], &mods);
            if (name != NULL && sig != NULL && strcmp(name, want) == 0) {
                int is_static = ((mods & 0x0008) != 0) ? 1 : 0;

                if ((static_only && is_static) || (!static_only && !is_static)) {
                    *out_id = fields[i];
                    ss_strlcpy(out_sig, sig, out_sig_size);
                    found = 1;
                }
            }
            if (name != NULL) {
                (void)(*jvmti)->Deallocate(jvmti, (unsigned char *)name);
            }
            if (sig != NULL) {
                (void)(*jvmti)->Deallocate(jvmti, (unsigned char *)sig);
            }
            if (generic != NULL) {
                (void)(*jvmti)->Deallocate(jvmti, (unsigned char *)generic);
            }
            if (found) {
                break;
            }
        }
        (void)(*jvmti)->Deallocate(jvmti, (unsigned char *)fields);
        if (found) {
            return 1;
        }
        k = (*env)->GetSuperclass(env, k);
        ss_dr_clear_exc(env);
    }
    return 0;
}

static int ss_dr_ensure_fields(JNIEnv *env, jvmtiEnv *jvmti)
{
    jclass holder = ss_dr_holder(env, jvmti);

    if (holder == NULL || !s_spec_ok) {
        return 0;
    }
    if (s_fields_ready) {
        return 1;
    }
    s_listener_sig[0] = '\0';
    s_bus_sig[0] = '\0';
    s_levels_sig[0] = '\0';
    s_listener_id = NULL;
    s_bus_id = NULL;
    s_expected_id = NULL;
    s_levels_id = NULL;
    (void)ss_dr_find_field(jvmti, env, holder, s_listener_field, 1,
                           &s_listener_id, s_listener_sig, sizeof(s_listener_sig));
    (void)ss_dr_find_field(jvmti, env, holder, s_bus_field, 1,
                           &s_bus_id, s_bus_sig, sizeof(s_bus_sig));
    {
        char expected_sig[256];

        expected_sig[0] = '\0';
        (void)ss_dr_find_field(jvmti, env, holder, s_expected_field, 1,
                               &s_expected_id, expected_sig, sizeof(expected_sig));
    }
    (void)ss_dr_find_field(jvmti, env, holder, "SERVER_LEVELS", 1,
                           &s_levels_id, s_levels_sig, sizeof(s_levels_sig));
    /*
     * 不锁存"空结果"：holder 刚被加载、或字段解析暂时失败时（早期 agent 线程常见），
     * 若这里照样置 s_fields_ready=1，后续 rereg/deepremove 会永远读不到字段。
     * 至少解析出一个字段才认为就绪，否则保留重试机会。
     */
    if (s_listener_id == NULL && s_bus_id == NULL && s_expected_id == NULL
        && s_levels_id == NULL) {
        s_fields_ready = 0;
        ss_log(SS_LEVEL_DEBUG, "nativecmd.holder.retry",
               "class=%s reason=fields-not-ready", s_class_dot);
        return 0;
    }
    s_fields_ready = 1;
    ss_log(SS_LEVEL_INFO, "nativecmd.holder",
           "class=%s listener=%d bus=%d expected=%d levels=%d",
           s_class_dot, s_listener_id != NULL, s_bus_id != NULL,
           s_expected_id != NULL, s_levels_id != NULL);
    return 1;
}

/* 读 holder 的静态对象字段；字段缺失或读失败返回 NULL。 */
static jobject ss_dr_read_static_obj(JNIEnv *env, jvmtiEnv *jvmti, jfieldID fid)
{
    jobject obj = NULL;

    (void)jvmti;
    if (env == NULL || fid == NULL) {
        return NULL;
    }
    obj = (*env)->GetStaticObjectField(env, s_holder, fid);
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
        obj = NULL;
    }
    return obj;
}

/* 用 JNI GetObjectClass + JVMTI GetClassSignature 取对象运行时类名（点号）。 */
static int ss_dr_obj_class_dot(JNIEnv *env, jvmtiEnv *jvmti, jobject obj,
                               char *out, size_t out_size)
{
    jclass cls = NULL;
    char *sig = NULL;
    char dot[SS_MAX_CLASS_NAME];
    int ok = 0;

    if (env == NULL || jvmti == NULL || obj == NULL || out == NULL || out_size == 0) {
        return 0;
    }
    cls = (*env)->GetObjectClass(env, obj);
    if (cls == NULL) {
        ss_dr_clear_exc(env);
        return 0;
    }
    if ((*jvmti)->GetClassSignature(jvmti, cls, &sig, NULL) == JVMTI_ERROR_NONE
        && sig != NULL) {
        ss_signature_to_dot(sig, dot, sizeof(dot));
        ss_strlcpy(out, dot, out_size);
        ok = 1;
        (void)(*jvmti)->Deallocate(jvmti, (unsigned char *)sig);
    }
    (*env)->DeleteLocalRef(env, cls);
    return ok;
}

static int ss_dr_is_server_level(JNIEnv *env, jvmtiEnv *jvmti, jobject level)
{
    char dot[SS_MAX_CLASS_NAME];

    if (!ss_dr_obj_class_dot(env, jvmti, level, dot, sizeof(dot))) {
        return 0;
    }
    if (strstr(dot, "ServerLevel") != NULL) {
        return 1;
    }
    return 0;
}

static int ss_dr_contains_token(const char *dot, const char *token)
{
    return (dot != NULL && token != NULL && strstr(dot, token) != NULL) ? 1 : 0;
}

/* 在对象上按候选字段名找实例字段；找到返回字段值（局部引用），否则 NULL。 */
static jobject ss_dr_field_obj(JNIEnv *env, jvmtiEnv *jvmti, jobject obj,
                               const char *const *candidates, size_t candidate_count)
{
    jclass cls = NULL;
    size_t i = 0;

    if (env == NULL || jvmti == NULL || obj == NULL) {
        return NULL;
    }
    cls = (*env)->GetObjectClass(env, obj);
    if (cls == NULL) {
        ss_dr_clear_exc(env);
        return NULL;
    }
    for (i = 0; i < candidate_count; i++) {
        jfieldID fid = NULL;
        char sig[256];
        jobject val = NULL;

        sig[0] = '\0';
        if (!ss_dr_find_field(jvmti, env, cls, candidates[i], 0, &fid, sig, sizeof(sig))) {
            continue;
        }
        val = (*env)->GetObjectField(env, obj, fid);
        if ((*env)->ExceptionCheck(env)) {
            (void)(*env)->ExceptionClear(env);
            val = NULL;
        }
        if (val != NULL) {
            (*env)->DeleteLocalRef(env, cls);
            return val;
        }
    }
    (*env)->DeleteLocalRef(env, cls);
    return NULL;
}

/* 对容器调用 remove(Object) / remove(UUID)；不校验返回值（最小实现）。 */
static int ss_dr_container_remove(JNIEnv *env, jobject container, jobject uuid)
{
    jclass cls = NULL;
    jmethodID mid = NULL;
    jobject ignored = NULL;

    if (env == NULL || container == NULL || uuid == NULL) {
        return 0;
    }
    cls = (*env)->GetObjectClass(env, container);
    if (cls == NULL) {
        ss_dr_clear_exc(env);
        return 0;
    }
    mid = (*env)->GetMethodID(env, cls, "remove", "(Ljava/lang/Object;)Ljava/lang/Object;");
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
        mid = NULL;
    }
    if (mid == NULL) {
        mid = (*env)->GetMethodID(env, cls, "remove", "(Ljava/util/UUID;)Ljava/lang/Object;");
        if ((*env)->ExceptionCheck(env)) {
            (void)(*env)->ExceptionClear(env);
            mid = NULL;
        }
    }
    if (mid == NULL) {
        (*env)->DeleteLocalRef(env, cls);
        return 0;
    }
    ignored = (*env)->CallObjectMethod(env, container, mid, uuid);
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, cls);
        if (ignored != NULL) {
            (*env)->DeleteLocalRef(env, ignored);
        }
        return 0;
    }
    if (ignored != NULL) {
        (*env)->DeleteLocalRef(env, ignored);
    }
    (*env)->DeleteLocalRef(env, cls);
    return 1;
}

static jobject ss_dr_uuid(JNIEnv *env, const char *uuid)
{
    jclass cls = NULL;
    jmethodID from = NULL;
    jstring js = NULL;
    jobject obj = NULL;

    if (env == NULL || uuid == NULL || uuid[0] == '\0') {
        return NULL;
    }
    cls = (*env)->FindClass(env, "java/util/UUID");
    if (cls == NULL) {
        ss_dr_clear_exc(env);
        return NULL;
    }
    from = (*env)->GetStaticMethodID(env, cls, "fromString",
                                     "(Ljava/lang/String;)Ljava/util/UUID;");
    if (from == NULL) {
        ss_dr_clear_exc(env);
        (*env)->DeleteLocalRef(env, cls);
        return NULL;
    }
    js = (*env)->NewStringUTF(env, uuid);
    if (js == NULL) {
        ss_dr_clear_exc(env);
        (*env)->DeleteLocalRef(env, cls);
        return NULL;
    }
    obj = (*env)->CallStaticObjectMethod(env, cls, from, js);
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
        obj = NULL;
    }
    (*env)->DeleteLocalRef(env, js);
    (*env)->DeleteLocalRef(env, cls);
    return obj;
}

/* ---- deepremove ---------------------------------------------------------- */

static int ss_dr_remove_from_level(JNIEnv *env, jvmtiEnv *jvmti, jobject level,
                                   jobject uuid, int *ops, int *fails)
{
    jobject tick = ss_dr_field_obj(env, jvmti, level, SS_LEVEL_FIELD_CANDIDATES,
                                   sizeof(SS_LEVEL_FIELD_CANDIDATES)
                                       / sizeof(SS_LEVEL_FIELD_CANDIDATES[0]));
    int touched = 0;

    if (tick != NULL) {
        jobject active = ss_dr_field_obj(env, jvmti, tick, SS_TICK_ACTIVE_CANDIDATES,
                                         sizeof(SS_TICK_ACTIVE_CANDIDATES)
                                             / sizeof(SS_TICK_ACTIVE_CANDIDATES[0]));
        if (active != NULL) {
            if (ss_dr_container_remove(env, active, uuid)) {
                (*ops)++;
            } else {
                (*fails)++;
            }
            (*env)->DeleteLocalRef(env, active);
        }
        {
            /* entityTickList 自身也可能是 map（byUuid 变体） */
            if (ss_dr_container_remove(env, tick, uuid)) {
                (*ops)++;
            }
        }
        (*env)->DeleteLocalRef(env, tick);
        touched = 1;
    }
    {
        jobject visible = ss_dr_field_obj(env, jvmti, level, SS_VISIBLE_CANDIDATES,
                                          sizeof(SS_VISIBLE_CANDIDATES)
                                              / sizeof(SS_VISIBLE_CANDIDATES[0]));
        if (visible != NULL) {
            jobject by_id = ss_dr_field_obj(env, jvmti, visible, SS_VISIBLE_CANDIDATES,
                                            sizeof(SS_VISIBLE_CANDIDATES)
                                                / sizeof(SS_VISIBLE_CANDIDATES[0]));
            if (by_id != NULL) {
                if (ss_dr_container_remove(env, by_id, uuid)) {
                    (*ops)++;
                } else {
                    (*fails)++;
                }
                (*env)->DeleteLocalRef(env, by_id);
            }
            (*env)->DeleteLocalRef(env, visible);
            touched = 1;
        }
    }
    return touched;
}

int ss_deepremove_execute(jvmtiEnv *jvmti, JNIEnv *env, const char *uuid,
                          const char *mode, int *out_done, int *out_failed,
                          char *reason, size_t reason_size)
{
    jobject levels = NULL;
    jobject uuid_obj = NULL;
    jsize len = 0;
    jsize i = 0;
    int ops = 0;
    int fails = 0;

    if (out_done != NULL) {
        *out_done = 0;
    }
    if (out_failed != NULL) {
        *out_failed = 0;
    }
    if (reason != NULL && reason_size > 0) {
        reason[0] = '\0';
    }
    if (env == NULL || jvmti == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-env", reason_size);
        }
        return 0;
    }
    if (mode == NULL
        || (ss_strcasecmp_ascii(mode, "KILLED") != 0
            && ss_strcasecmp_ascii(mode, "DISCARDED") != 0)) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "bad-mode", reason_size);
        }
        return 0;
    }
    if (!ss_dr_ensure_fields(env, jvmti)) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-holder", reason_size);
        }
        return 0;
    }
    if (s_levels_id == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-levels", reason_size);
        }
        return 0;
    }
    levels = ss_dr_read_static_obj(env, jvmti, s_levels_id);
    if (levels == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-levels", reason_size);
        }
        return 0;
    }
    len = (*env)->GetArrayLength(env, (jarray)levels);
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
        len = 0;
    }
    if (len <= 0) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-levels", reason_size);
        }
        return 0;
    }
    uuid_obj = ss_dr_uuid(env, uuid);
    if (uuid_obj == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "bad-uuid", reason_size);
        }
        return 0;
    }
    for (i = 0; i < len; i++) {
        jobject level = NULL;

        if ((*env)->PushLocalFrame(env, 32) != 0) {
            ss_dr_clear_exc(env);
            break;
        }
        level = (*env)->GetObjectArrayElement(env, (jobjectArray)levels, i);
        if ((*env)->ExceptionCheck(env)) {
            (void)(*env)->ExceptionClear(env);
            level = NULL;
        }
        if (level != NULL && ss_dr_is_server_level(env, jvmti, level)) {
            (void)ss_dr_remove_from_level(env, jvmti, level, uuid_obj, &ops, &fails);
        }
        (void)(*env)->PopLocalFrame(env, NULL);
    }
    if (out_done != NULL) {
        *out_done = ops;
    }
    if (out_failed != NULL) {
        *out_failed = fails;
    }
    if (ops == 0) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-container", reason_size);
        }
        return 0;
    }
    /*
     * 首期：只支持主世界/单维度。这里遍历了 SERVER_LEVELS 的全部元素，
     * 但成功路径未在真实 Forge 服务端离线验证；返回 1 仅表示 remove 调用未抛异常，
     * 不代表实体一定从所有索引里消失。
     */
    return 1;
}

/* ---- swapcontainer ------------------------------------------------------- */

static int ss_dr_container_allowed(const char *dot)
{
    static const char *const known[] = {
        "net.minecraft.world.level.entity.EntityTickList",
        "net.minecraft.world.level.entity.EntitySectionStorage",
        "net.minecraft.world.level.entity.LevelEntityGetterAdapter",
        "net.minecraft.world.level.entity.EntityLookup"
    };
    size_t i = 0;

    if (dot == NULL || dot[0] == '\0') {
        return 0;
    }
    for (i = 0; i < sizeof(known) / sizeof(known[0]); i++) {
        if (strcmp(dot, known[i]) == 0) {
            return 1;
        }
    }
    /* 兼容 Forge 运行期把包名放在子包里的情况；仍要求"已知 vanilla 容器简单名"。 */
    if (ss_dr_contains_token(dot, ".EntityTickList")
        || ss_dr_contains_token(dot, ".EntitySectionStorage")
        || ss_dr_contains_token(dot, ".LevelEntityGetterAdapter")) {
        return 1;
    }
    return 0;
}

static int ss_dr_copy_fields(JNIEnv *env, jvmtiEnv *jvmti, jclass klass,
                             jobject from, jobject to)
{
    jclass k = klass;
    int copied = 0;

    while (k != NULL) {
        jint count = 0;
        jfieldID *fields = NULL;
        jint i = 0;

        if ((*jvmti)->GetClassFields(jvmti, k, &count, &fields) != JVMTI_ERROR_NONE
            || fields == NULL) {
            break;
        }
        for (i = 0; i < count; i++) {
            char *name = NULL;
            char *sig = NULL;
            char *generic = NULL;
            jint mods = 0;
            jfieldID fid = NULL;

            if ((*jvmti)->GetFieldName(jvmti, k, fields[i], &name, &sig, &generic)
                != JVMTI_ERROR_NONE) {
                continue;
            }
            (void)(*jvmti)->GetFieldModifiers(jvmti, k, fields[i], &mods);
            if (name != NULL && sig != NULL && (mods & 0x0008) == 0) {
                /* 直接复用 GetClassFields 的 jfieldID（理由见 ss_dr_find_field）。 */
                fid = fields[i];
            }
            if (fid != NULL && sig != NULL) {
                switch (sig[0]) {
                case 'L':
                case '[': {
                    jobject v = (*env)->GetObjectField(env, from, fid);

                    if ((*env)->ExceptionCheck(env)) {
                        (void)(*env)->ExceptionClear(env);
                        v = NULL;
                    }
                    (*env)->SetObjectField(env, to, fid, v);
                    if ((*env)->ExceptionCheck(env)) {
                        (void)(*env)->ExceptionClear(env);
                    } else {
                        copied++;
                    }
                    if (v != NULL) {
                        (*env)->DeleteLocalRef(env, v);
                    }
                    break;
                }
                case 'Z': {
                    jboolean v = (*env)->GetBooleanField(env, from, fid);
                    (*env)->SetBooleanField(env, to, fid, v);
                    if (!(*env)->ExceptionCheck(env)) { copied++; } else { (void)(*env)->ExceptionClear(env); }
                    break;
                }
                case 'B': {
                    jbyte v = (*env)->GetByteField(env, from, fid);
                    (*env)->SetByteField(env, to, fid, v);
                    if (!(*env)->ExceptionCheck(env)) { copied++; } else { (void)(*env)->ExceptionClear(env); }
                    break;
                }
                case 'C': {
                    jchar v = (*env)->GetCharField(env, from, fid);
                    (*env)->SetCharField(env, to, fid, v);
                    if (!(*env)->ExceptionCheck(env)) { copied++; } else { (void)(*env)->ExceptionClear(env); }
                    break;
                }
                case 'S': {
                    jshort v = (*env)->GetShortField(env, from, fid);
                    (*env)->SetShortField(env, to, fid, v);
                    if (!(*env)->ExceptionCheck(env)) { copied++; } else { (void)(*env)->ExceptionClear(env); }
                    break;
                }
                case 'I': {
                    jint v = (*env)->GetIntField(env, from, fid);
                    (*env)->SetIntField(env, to, fid, v);
                    if (!(*env)->ExceptionCheck(env)) { copied++; } else { (void)(*env)->ExceptionClear(env); }
                    break;
                }
                case 'J': {
                    jlong v = (*env)->GetLongField(env, from, fid);
                    (*env)->SetLongField(env, to, fid, v);
                    if (!(*env)->ExceptionCheck(env)) { copied++; } else { (void)(*env)->ExceptionClear(env); }
                    break;
                }
                case 'F': {
                    jfloat v = (*env)->GetFloatField(env, from, fid);
                    (*env)->SetFloatField(env, to, fid, v);
                    if (!(*env)->ExceptionCheck(env)) { copied++; } else { (void)(*env)->ExceptionClear(env); }
                    break;
                }
                case 'D': {
                    jdouble v = (*env)->GetDoubleField(env, from, fid);
                    (*env)->SetDoubleField(env, to, fid, v);
                    if (!(*env)->ExceptionCheck(env)) { copied++; } else { (void)(*env)->ExceptionClear(env); }
                    break;
                }
                default:
                    break;
                }
            }
            if (name != NULL) {
                (void)(*jvmti)->Deallocate(jvmti, (unsigned char *)name);
            }
            if (sig != NULL) {
                (void)(*jvmti)->Deallocate(jvmti, (unsigned char *)sig);
            }
            if (generic != NULL) {
                (void)(*jvmti)->Deallocate(jvmti, (unsigned char *)generic);
            }
        }
        (void)(*jvmti)->Deallocate(jvmti, (unsigned char *)fields);
        k = (*env)->GetSuperclass(env, k);
        ss_dr_clear_exc(env);
    }
    return copied;
}

static jobject ss_dr_allocate_instance(JNIEnv *env, jclass cls)
{
    jclass unsafe_cls = NULL;
    jfieldID the_unsafe = NULL;
    jmethodID alloc = NULL;
    jobject unsafe = NULL;
    jobject cls_obj = cls;
    jobject obj = NULL;

    if (env == NULL || cls == NULL) {
        return NULL;
    }
    unsafe_cls = (*env)->FindClass(env, "sun/misc/Unsafe");
    if (unsafe_cls == NULL) {
        ss_dr_clear_exc(env);
        return NULL;
    }
    the_unsafe = (*env)->GetStaticFieldID(env, unsafe_cls, "theUnsafe",
                                          "Lsun/misc/Unsafe;");
    if (the_unsafe == NULL) {
        ss_dr_clear_exc(env);
        (*env)->DeleteLocalRef(env, unsafe_cls);
        return NULL;
    }
    unsafe = (*env)->GetStaticObjectField(env, unsafe_cls, the_unsafe);
    if (unsafe != NULL) {
        alloc = (*env)->GetMethodID(env, unsafe_cls, "allocateInstance",
                                    "(Ljava/lang/Class;)Ljava/lang/Object;");
        if (alloc != NULL) {
            obj = (*env)->CallObjectMethod(env, unsafe, alloc, cls_obj);
            if ((*env)->ExceptionCheck(env)) {
                (void)(*env)->ExceptionClear(env);
                obj = NULL;
            }
        } else {
            ss_dr_clear_exc(env);
        }
    } else {
        ss_dr_clear_exc(env);
    }
    (*env)->DeleteLocalRef(env, unsafe_cls);
    return obj;
}

int ss_swapcontainer_execute(jvmtiEnv *jvmti, JNIEnv *env, const char *kind,
                             int *out_done, int *out_failed,
                             char *reason, size_t reason_size)
{
    jobject levels = NULL;
    jsize len = 0;
    jsize i = 0;
    int done = 0;
    int fails = 0;
    int entities = 0;
    const char *field_candidates[2];
    size_t candidate_count = 0;

    if (out_done != NULL) {
        *out_done = 0;
    }
    if (out_failed != NULL) {
        *out_failed = 0;
    }
    if (reason != NULL && reason_size > 0) {
        reason[0] = '\0';
    }
    if (env == NULL || jvmti == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-env", reason_size);
        }
        return 0;
    }
    if (kind == NULL || (ss_strcasecmp_ascii(kind, "entities") != 0
                         && ss_strcasecmp_ascii(kind, "sections") != 0)) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "bad-kind", reason_size);
        }
        return 0;
    }
    entities = (ss_strcasecmp_ascii(kind, "entities") == 0) ? 1 : 0;
    if (entities) {
        field_candidates[0] = "entityTickList";
        field_candidates[1] = "f_143244_";
    } else {
        field_candidates[0] = "visibleEntityStorage";
        field_candidates[1] = "f_143247_";
    }
    candidate_count = 2;

    if (!ss_dr_ensure_fields(env, jvmti)) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-holder", reason_size);
        }
        return 0;
    }
    if (s_levels_id == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-levels", reason_size);
        }
        return 0;
    }
    levels = ss_dr_read_static_obj(env, jvmti, s_levels_id);
    if (levels == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-levels", reason_size);
        }
        return 0;
    }
    len = (*env)->GetArrayLength(env, (jarray)levels);
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
        len = 0;
    }
    if (len <= 0) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-levels", reason_size);
        }
        return 0;
    }

    for (i = 0; i < len; i++) {
        jobject level = NULL;
        jclass level_cls = NULL;
        size_t c = 0;

        if ((*env)->PushLocalFrame(env, 64) != 0) {
            ss_dr_clear_exc(env);
            break;
        }
        level = (*env)->GetObjectArrayElement(env, (jobjectArray)levels, i);
        if ((*env)->ExceptionCheck(env)) {
            (void)(*env)->ExceptionClear(env);
            level = NULL;
        }
        if (level == NULL || !ss_dr_is_server_level(env, jvmti, level)) {
            (void)(*env)->PopLocalFrame(env, NULL);
            continue;
        }
        level_cls = (*env)->GetObjectClass(env, level);
        for (c = 0; c < candidate_count && level_cls != NULL; c++) {
            jfieldID fid = NULL;
            char sig[256];
            jobject old_obj = NULL;
            jclass old_cls = NULL;
            jobject new_obj = NULL;
            char dot[SS_MAX_CLASS_NAME];
            int copied = 0;

            sig[0] = '\0';
            if (!ss_dr_find_field(jvmti, env, level_cls, field_candidates[c], 0,
                                  &fid, sig, sizeof(sig))) {
                continue;
            }
            old_obj = (*env)->GetObjectField(env, level, fid);
            if ((*env)->ExceptionCheck(env)) {
                (void)(*env)->ExceptionClear(env);
                old_obj = NULL;
            }
            if (old_obj == NULL) {
                continue;
            }
            if (!ss_dr_obj_class_dot(env, jvmti, old_obj, dot, sizeof(dot))) {
                ss_log(SS_LEVEL_WARN, "swap.rollback",
                       "class=%s reason=no-class-name", s_class_dot);
                fails++;
                continue;
            }
            if (!ss_dr_container_allowed(dot)) {
                ss_log(SS_LEVEL_WARN, "swap.rollback",
                       "class=%s reason=foreign-class", dot);
                fails++;
                if (reason != NULL && reason_size > 0) {
                    ss_strlcpy(reason, "foreign-class", reason_size);
                }
                continue;
            }
            old_cls = (*env)->GetObjectClass(env, old_obj);
            if (old_cls == NULL) {
                ss_dr_clear_exc(env);
                ss_log(SS_LEVEL_WARN, "swap.rollback",
                       "class=%s reason=no-class", dot);
                fails++;
                continue;
            }
            new_obj = ss_dr_allocate_instance(env, old_cls);
            if (new_obj == NULL) {
                ss_log(SS_LEVEL_WARN, "swap.rollback",
                       "class=%s reason=allocate-failed", dot);
                fails++;
                if (reason != NULL && reason_size > 0) {
                    ss_strlcpy(reason, "allocate-failed", reason_size);
                }
                continue;
            }
            copied = ss_dr_copy_fields(env, jvmti, old_cls, old_obj, new_obj);
            if (copied <= 0) {
                ss_log(SS_LEVEL_WARN, "swap.rollback",
                       "class=%s reason=copy-failed", dot);
                fails++;
                if (reason != NULL && reason_size > 0) {
                    ss_strlcpy(reason, "copy-failed", reason_size);
                }
                continue;
            }
            (*env)->SetObjectField(env, level, fid, new_obj);
            if ((*env)->ExceptionCheck(env)) {
                (void)(*env)->ExceptionClear(env);
                (*env)->SetObjectField(env, level, fid, old_obj);
                ss_dr_clear_exc(env);
                ss_log(SS_LEVEL_WARN, "swap.rollback",
                       "class=%s reason=set-field-failed", dot);
                fails++;
                if (reason != NULL && reason_size > 0) {
                    ss_strlcpy(reason, "set-field-failed", reason_size);
                }
                continue;
            }
            {
                jobject verify = (*env)->GetObjectField(env, level, fid);

                if ((*env)->ExceptionCheck(env)) {
                    (void)(*env)->ExceptionClear(env);
                    verify = NULL;
                }
                if (verify == NULL || (*env)->IsSameObject(env, verify, new_obj) != JNI_TRUE) {
                    (*env)->SetObjectField(env, level, fid, old_obj);
                    ss_dr_clear_exc(env);
                    ss_log(SS_LEVEL_WARN, "swap.rollback",
                           "class=%s reason=verify-failed", dot);
                    fails++;
                    if (reason != NULL && reason_size > 0) {
                        ss_strlcpy(reason, "verify-failed", reason_size);
                    }
                    if (verify != NULL) {
                        (*env)->DeleteLocalRef(env, verify);
                    }
                    continue;
                }
                if (verify != NULL) {
                    (*env)->DeleteLocalRef(env, verify);
                }
            }
            done++;
            ss_log(SS_LEVEL_INFO, "swap.done",
                   "class=%s fields=%d kind=%s", dot, copied, entities ? "entities" : "sections");
        }
        (void)(*env)->PopLocalFrame(env, NULL);
    }

    if (out_done != NULL) {
        *out_done = done;
    }
    if (out_failed != NULL) {
        *out_failed = fails;
    }
    if (done > 0) {
        /* 首期：成功路径未离线验证；done 只表示字段交换 + 读回校验通过。 */
        return 1;
    }
    if (reason != NULL && reason_size > 0 && reason[0] == '\0') {
        ss_strlcpy(reason, "no-container", reason_size);
    }
    return 0;
}

/* ---- rereg / panic ------------------------------------------------------- */

int ss_rereg_once(jvmtiEnv *jvmti, JNIEnv *env, int quiet,
                  int *out_got, int *out_expected, char *action, size_t action_size,
                  char *reason, size_t reason_size)
{
    jobject bus = NULL;
    jobject listener = NULL;
    jclass bus_cls = NULL;
    jmethodID register_mid = NULL;
    jmethodID count_mid = NULL;
    jint expected = 0;
    jint count = -1;
    jint after = -1;
    int ok = 0;

    if (out_got != NULL) {
        *out_got = -1;
    }
    if (out_expected != NULL) {
        *out_expected = -1;
    }
    if (action != NULL && action_size > 0) {
        action[0] = '\0';
    }
    if (reason != NULL && reason_size > 0) {
        reason[0] = '\0';
    }
    if (env == NULL || jvmti == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-env", reason_size);
        }
        return 0;
    }
    if (!ss_dr_ensure_fields(env, jvmti)) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-holder", reason_size);
        }
        return 0;
    }
    if (s_bus_id == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-field", reason_size);
        }
        return 0;
    }
    bus = ss_dr_read_static_obj(env, jvmti, s_bus_id);
    if (bus == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-bus", reason_size);
        }
        return 0;
    }
    if (s_expected_id != NULL) {
        expected = (*env)->GetStaticIntField(env, s_holder, s_expected_id);
        if ((*env)->ExceptionCheck(env)) {
            (void)(*env)->ExceptionClear(env);
            expected = -1;
        }
    }
    if (out_expected != NULL) {
        *out_expected = (int)expected;
    }
    bus_cls = (*env)->GetObjectClass(env, bus);
    if (bus_cls == NULL) {
        ss_dr_clear_exc(env);
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-bus-class", reason_size);
        }
        return 0;
    }
    register_mid = (*env)->GetMethodID(env, bus_cls, "register", "(Ljava/lang/Object;)V");
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
        register_mid = NULL;
    }
    count_mid = (*env)->GetMethodID(env, bus_cls, "getListenerCount", "()I");
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
        count_mid = NULL;
    }
    if (count_mid != NULL) {
        count = (*env)->CallIntMethod(env, bus, count_mid);
        if ((*env)->ExceptionCheck(env)) {
            (void)(*env)->ExceptionClear(env);
            count = -1;
        }
    }
    if (out_got != NULL) {
        *out_got = (int)count;
    }
    if (count < 0) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-count", reason_size);
        }
        if (action != NULL && action_size > 0) {
            ss_strlcpy(action, "none", action_size);
        }
        return 0;
    }
    if ((jint)expected >= 0 && count >= expected) {
        if (action != NULL && action_size > 0) {
            ss_strlcpy(action, "already", action_size);
        }
        if (!quiet) {
            ss_log(SS_LEVEL_INFO, "nativecmd.rereg",
                   "ok=1 got=%d expected=%d action=already", (int)count, (int)expected);
        }
        return 1;
    }
    if (register_mid == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-register", reason_size);
        }
        if (action != NULL && action_size > 0) {
            ss_strlcpy(action, "none", action_size);
        }
        return 0;
    }
    listener = ss_dr_read_static_obj(env, jvmti, s_listener_id);
    if (listener == NULL) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-listener", reason_size);
        }
        if (action != NULL && action_size > 0) {
            ss_strlcpy(action, "none", action_size);
        }
        return 0;
    }
    (*env)->CallVoidMethod(env, bus, register_mid, listener);
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "register-failed", reason_size);
        }
        if (action != NULL && action_size > 0) {
            ss_strlcpy(action, "register", action_size);
        }
        return 0;
    }
    after = count + 1;
    if (count_mid != NULL) {
        after = (*env)->CallIntMethod(env, bus, count_mid);
        if ((*env)->ExceptionCheck(env)) {
            (void)(*env)->ExceptionClear(env);
            after = -1;
        }
    }
    if (out_got != NULL) {
        *out_got = (int)after;
    }
    if (action != NULL && action_size > 0) {
        ss_strlcpy(action, "register", action_size);
    }
    ss_log(SS_LEVEL_INFO, "events.restored", "count=%d expected=%d",
           (int)after, (int)expected);
    if (after < 0 || ((jint)expected >= 0 && after < expected)) {
        ss_log(SS_LEVEL_WARN, "events.restore.noop",
               "got=%d expected=%d action=register", (int)after, (int)expected);
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "restore-noop", reason_size);
        }
        ok = 0;
    } else {
        ok = 1;
    }
    if (!quiet || ok == 0) {
        ss_log(SS_LEVEL_INFO, "nativecmd.rereg",
               "ok=%d got=%d expected=%d action=register", ok, (int)after, (int)expected);
    }
    return ok;
}

int ss_holder_call_panic(jvmtiEnv *jvmti, JNIEnv *env)
{
    jclass holder = ss_dr_holder(env, jvmti);
    jmethodID mid = NULL;

    if (holder == NULL) {
        return 0;
    }
    mid = (*env)->GetStaticMethodID(env, holder, "panic", "()V");
    if (mid == NULL) {
        ss_dr_clear_exc(env);
        return 0;
    }
    (*env)->CallStaticVoidMethod(env, holder, mid);
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
        return -1;
    }
    return 1;
}
