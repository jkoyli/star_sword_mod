/*
 * ss_policy.c — 200ms 轮询 config/star_sword/policy.state.tsv
 *
 * 设计取舍：
 *  - 不做 mtime 缓存：状态文件 < 4 KiB，200ms 读一次的成本远低于一次日志写；
 *    内容不变就不打日志，避免刷屏。
 *  - 只认 TSV 的 key/value，不解析 JSON；JSON 的解析/强制回落全在 Java（PolicyResolver）。
 *  - 任何 IO/格式错误都只记日志，保留上一次有效值，绝不 crash。
 */
#include "ss_policy.h"
#include "ss_hook.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#define SS_POLICY_PATH "config/star_sword/policy.state.tsv"
#define SS_POLICY_POLL_MS 200
#define SS_POLICY_MAX_BYTES (64u * 1024u)
/* 2.6.0：PolicyCatalog 30 个键 + version/forced/pluginsSeen/order.premain/updatedAt 余量。 */
#define SS_POLICY_SLOTS 40

typedef struct {
    char id[48];
    char value[96];
} ss_policy_slot;

static ss_policy_slot s_slots[SS_POLICY_SLOTS];
static int s_slot_count;
#define SS_POLICY_SEED_SLOTS 8
static ss_policy_slot s_seeds[SS_POLICY_SEED_SLOTS];
static int s_seed_count;
static char s_last_raw[SS_POLICY_MAX_BYTES];
static int s_started;
static int s_thread_started;
static int s_stop;
static int s_premain_first;
static int s_read_fail_logged;
static long long s_loaded_at;

static jthread ss_policy_new_thread(JNIEnv *env)
{
    jclass thread_class;
    jmethodID ctor;
    jthread thread;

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

static void ss_policy_put(const char *id, const char *value)
{
    int i;

    for (i = 0; i < s_slot_count; i++) {
        if (strcmp(s_slots[i].id, id) == 0) {
            ss_strlcpy(s_slots[i].value, value, sizeof(s_slots[i].value));
            return;
        }
    }
    if (s_slot_count >= SS_POLICY_SLOTS) {
        return;
    }
    ss_strlcpy(s_slots[s_slot_count].id, id, sizeof(s_slots[s_slot_count].id));
    ss_strlcpy(s_slots[s_slot_count].value, value, sizeof(s_slots[s_slot_count].value));
    s_slot_count++;
}

void ss_policy_seed(const char *id, const char *value)
{
    int i;

    if (id == NULL || id[0] == '\0' || value == NULL || value[0] == '\0') {
        return;
    }
    for (i = 0; i < s_seed_count; i++) {
        if (strcmp(s_seeds[i].id, id) == 0) {
            ss_strlcpy(s_seeds[i].value, value, sizeof(s_seeds[i].value));
            return;
        }
    }
    if (s_seed_count >= SS_POLICY_SEED_SLOTS) {
        return;
    }
    ss_strlcpy(s_seeds[s_seed_count].id, id, sizeof(s_seeds[s_seed_count].id));
    ss_strlcpy(s_seeds[s_seed_count].value, value, sizeof(s_seeds[s_seed_count].value));
    s_seed_count++;
}

static void ss_policy_reset(void)
{
    s_slot_count = 0;
    ss_policy_put("version", "1");
    ss_policy_put("mode", "coexist");
    ss_policy_put("attachguard", "block");
    ss_policy_put("exitblock", "log");
    ss_policy_put("pluginguard", "report");
    ss_policy_put("seatguard", "readd-own");
    ss_policy_put("deathtrap.counter", "report");
    ss_policy_put("deathtrap.yield", "off");
    ss_policy_put("contractl2", "dryrun");
    ss_policy_put("s3", "dryrun");
    ss_policy_put("dispatch", "off");
    ss_policy_put("pluginguard.tier", "1");
    ss_policy_put("learn", "auto");
    ss_policy_put("deathtrap.closeall", "off");
    ss_policy_put("deathtrap.panic", "on");
    ss_policy_put("jvmtilock.mode", "error");
    ss_policy_put("serviceGuard", "report");
    ss_policy_put("eventgate", "report");
    ss_policy_put("mixinguard", "report");
    ss_policy_put("injectguard", "deny");
    ss_policy_put("fieldguard", "report");
    ss_policy_put("libguard", "report");
    ss_policy_put("threadguard", "off");
    ss_policy_put("daemon", "on");
    ss_policy_put("renderguard", "report");
    ss_policy_put("forced", "");
    ss_policy_put("pluginsSeen", "0");
    ss_policy_put("order.premain", s_premain_first ? "first" : "later");
    /* 启动参数种子只填“state 尚未覆盖”的默认值；state 文件中的同键随后覆盖。 */
    for (int i = 0; i < s_seed_count; i++) {
        ss_policy_put(s_seeds[i].id, s_seeds[i].value);
    }
}

/* 解析一行 key<TAB>value；返回 1=已处理，0=忽略。 */
static int ss_policy_line(char *line)
{
    char *tab = strchr(line, '\t');

    if (tab == NULL) {
        return 0;
    }
    *tab = '\0';
    ss_trim(line);
    ss_trim(tab + 1);
    if (line[0] == '\0') {
        return 0;
    }
    ss_policy_put(line, tab + 1);
    return 1;
}

static int ss_policy_reload(void)
{
    unsigned char *data = NULL;
    size_t len = 0;
    char err[128];
    char *text;
    char *line;
    char *next;

    if (ss_read_file_all(SS_POLICY_PATH, SS_POLICY_MAX_BYTES, &data, &len, err, sizeof(err)) != 0) {
        if (!s_read_fail_logged) {
            s_read_fail_logged = 1;
            ss_log(SS_LEVEL_WARN, "policy.missing",
                   "path=%s action=keepDefaults err=%s", SS_POLICY_PATH, err);
        }
        return -1;
    }
    s_read_fail_logged = 0;
    if (len + 1 >= sizeof(s_last_raw)) {
        free(data);
        return -1;
    }
    /* 内容不变就不解析、不打日志（200ms 轮询不能刷屏）。 */
    if (strlen(s_last_raw) == len && memcmp(s_last_raw, data, len) == 0) {
        free(data);
        return 0;
    }
    memcpy(s_last_raw, data, len);
    s_last_raw[len] = '\0';

    /* 注意：解析会就地写 '\0'（换行/制表符），绝不能拿 s_last_raw 当解析缓冲——
     * 否则下一轮 memcmp 永远不等，200ms 轮询会每轮都打 policy.loaded 并重放
     * mode/attachguard 应用。这里用刚读出的 data 做解析副本，s_last_raw 保持原样。 */
    text = (char *)data;
    text[len] = '\0';
    ss_policy_reset();
    line = text;
    while (line != NULL && line[0] != '\0') {
        next = strchr(line, '\n');
        if (next != NULL) {
            *next = '\0';
            next++;
        }
        (void)ss_policy_line(line);
        line = next;
    }

    s_loaded_at = ss_now_ms();
    ss_log(SS_LEVEL_INFO, "policy.loaded",
           "mode=%s attachguard=%s exitblock=%s pluginguard=%s seatguard=%s "
           "order.premain=%s pluginsSeen=%s forced=%s at=%lld",
           ss_policy_get("mode"), ss_policy_get("attachguard"),
           ss_policy_get("exitblock"), ss_policy_get("pluginguard"),
           ss_policy_get("seatguard"), ss_policy_get("order.premain"),
           ss_policy_get("pluginsSeen"), ss_policy_get("forced"), s_loaded_at);
    if (ss_policy_get("forced")[0] != '\0' && strcmp(ss_policy_get("forced"), "0") != 0) {
        ss_log(SS_LEVEL_WARN, "policy.forced",
               "mode=%s forced=%s action=coexist-overrides-active-clear",
               ss_policy_get("mode"), ss_policy_get("forced"));
    }
    /* attachguard 是 policy 的消费者：每次 policy.loaded 把有效档位接到 native 守卫。
     * 失败/未知值由 ss_hook.c 按 block 保守处理；arm 之前的调用只记待用值。 */
    ss_attachguard_apply_policy(ss_policy_get("attachguard"));
    free(data);
    return 0;
}

static void JNICALL ss_policy_thread(jvmtiEnv *jvmti, JNIEnv *env, void *arg)
{
    (void)jvmti;
    (void)env;
    (void)arg;
    while (!s_stop && !g_ss.shutting_down) {
        (void)ss_policy_reload();
        ss_sleep_ms(SS_POLICY_POLL_MS);
    }
    ss_log(SS_LEVEL_INFO, "policy.thread.exit", "mode=%s", ss_policy_get("mode"));
}

int ss_policy_start(jvmtiEnv *jvmti, int attached)
{
    JNIEnv *env = NULL;
    jthread thread = NULL;
    jvmtiError err;

    if (s_started) {
        return 0;
    }
    s_started = 1;
    s_stop = 0;
    s_premain_first = attached ? 0 : 1;
    ss_policy_reset();
    (void)ss_policy_reload();
    ss_log(SS_LEVEL_INFO, "policy.start",
           "path=%s pollMs=%d order.premain=%s mode=%s",
           SS_POLICY_PATH, SS_POLICY_POLL_MS, s_premain_first ? "first" : "later",
           ss_policy_get("mode"));

    if (g_ss.jvm == NULL) {
        ss_log(SS_LEVEL_WARN, "policy.thread", "ok=0 reason=noJvm");
        return -1;
    }
    if ((*g_ss.jvm)->GetEnv(g_ss.jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK || env == NULL) {
        ss_log(SS_LEVEL_WARN, "policy.thread", "ok=0 reason=noJniEnv");
        return -1;
    }
    thread = ss_policy_new_thread(env);
    if (thread == NULL) {
        ss_log(SS_LEVEL_WARN, "policy.thread", "ok=0 reason=newThreadFailed");
        return -1;
    }
    err = (*jvmti)->RunAgentThread(jvmti, thread, &ss_policy_thread, NULL,
                                   JVMTI_THREAD_NORM_PRIORITY);
    if (err != JVMTI_ERROR_NONE) {
        ss_log(SS_LEVEL_WARN, "policy.thread", "ok=0 reason=runAgentThreadFailed err=%d",
               (int)err);
        return -1;
    }
    s_thread_started = 1;
    return 0;
}

void ss_policy_done(void)
{
    if (!s_started || s_stop) {
        return;
    }
    s_stop = 1;
    ss_log(SS_LEVEL_INFO, "policy.done",
           "threadStarted=%d mode=%s pluginsSeen=%s", s_thread_started,
           ss_policy_get("mode"), ss_policy_get("pluginsSeen"));
}

const char *ss_policy_get(const char *id)
{
    int i;

    if (id == NULL) {
        return "";
    }
    for (i = 0; i < s_slot_count; i++) {
        if (strcmp(s_slots[i].id, id) == 0) {
            return s_slots[i].value;
        }
    }
    return "";
}

int ss_policy_premain_first(void)
{
    return s_premain_first;
}

int ss_policy_plugins_seen(void)
{
    return ss_parse_int(ss_policy_get("pluginsSeen"), 0, 0, 1000000);
}

int ss_policy_strip_foreign_seats(void)
{
    return strcmp(ss_policy_get("mode"), "purge") == 0
           && strcmp(ss_policy_get("seatguard"), "strip-foreign") == 0;
}

int ss_policy_describe(char *out, size_t out_size)
{
    return snprintf(out, out_size,
                    "mode=%s order.premain=%s pluginsSeen=%s attachguard=%s "
                    "exitblock=%s pluginguard=%s seatguard=%s forced=%s",
                    ss_policy_get("mode"),
                    ss_policy_get("order.premain"),
                    ss_policy_get("pluginsSeen"),
                    ss_policy_get("attachguard"),
                    ss_policy_get("exitblock"),
                    ss_policy_get("pluginguard"),
                    ss_policy_get("seatguard"),
                    ss_policy_get("forced"));
}
