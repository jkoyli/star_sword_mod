/*
 * ss_heartbeat.c — I2：进程内 native 心跳
 *
 * 为什么由 native 写：
 *  - 心跳必须比 Java 更早存在（premain 即可写），Java 被摘掉/卡住时仍然能写；
 *  - pid / CFLH 计数 / policy.state.tsv 档位在 native 侧可以直接读，不必依赖 Java；
 *  - Java 只用于补充 channel/seat/selfguard 三个字段，读不到就按枚举保守降级。
 *
 * 线程模型与 ss_seatguard.c / ss_watchdog.c 一致：
 *  - RunAgentThread 创建独立 agent 线程，周期 2000ms；
 *  - 分片睡眠（100ms），VM 退出时最多再等 100ms；
 *  - 不持任何 RawMonitor；写文件只有本线程与 ss_heartbeat_done 两条路径，
 *    用短自旋 busy 标志串行化（最多等 2s，超时放弃本次写，绝不无限等待）；
 *  - 所有 JNI 异常在边界内 Clear，绝不抛到 JVM。
 *
 * 写盘：先写 `<path>.tmp`，再 MoveFileExW(MOVEFILE_REPLACE_EXISTING|MOVEFILE_WRITE_THROUGH)
 * / rename 替换；每 2s 覆盖，不追加。失败只记一次（错误码变化时）WARN，不刷屏。
 *
 * 退出语义：VMDeath/OnUnload 调 ss_heartbeat_done()，停线程并再写一份
 * `state=stopped` 的心跳；ts 沿用**最后一次 tick 的时间**（不刷新），这样
 * watchdog 判 stale 的同时还能看到“进程主动停了”，而进程被杀（无 done）时文件
 * 自然过期，两种退出都可判定。
 */
#include "ss_heartbeat.h"
#include "ss_log.h"
#include "ss_policy.h"
#include "ss_restore.h"
#include "ss_util.h"

#include <stdio.h>
#include <string.h>
#include <time.h>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#else
#include <unistd.h>
#endif

#define SS_HB_CLASS_GUARD \
    "cn/autoforged/star_sword_mod_1785589476/selfguard/GuardRuntime"
#define SS_HB_CLASS_SEAT \
    "cn/autoforged/star_sword_mod_1785589476/entry/SeatGuardRuntime"

#define SS_HB_PROP_FILE      "star_sword.heartbeat.file"
#define SS_HB_FILE_NAME      "star_sword.heartbeat"
#define SS_HB_RELATIVE_PATH  "logs/star_sword.heartbeat"
#define SS_HB_INTERVAL_MS    2000
#define SS_HB_MAX_BYTES      1024

/* ---- 状态（只允许 POD/标量；selfcheck A5-2） ----------------------------- */

static volatile int s_started;
static volatile int s_stop;
static volatile int s_done_logged;
static volatile int s_thread_started;
static volatile int s_no_java_logged;
static volatile int s_write_busy;
static volatile long long s_ticks;
static int s_last_write_error;

static char s_path[SS_MAX_PATH];

/* 本 tick 从 Java 读到的值（空串 = 不可用）。 */
static char s_cur_channel[24];
static char s_cur_seat[16];
static char s_cur_selfguard[16];
static int s_cur_guard_ok;

/* 最后一次成功写入的 ts（done 写 state=stopped 时沿用，不刷新时间）。 */
static long long s_last_epoch_ms;

static jclass s_guard_class;
static jclass s_seat_class;
static jmethodID s_tick_global_mid;
static jmethodID s_channel_mid;
static jmethodID s_selfguard_mid;
static jmethodID s_tick_seat_mid;
static jmethodID s_seat_hb_mid;

static const char *const SS_HB_CHANNELS[] = {
    "native", "agent", "mod", "degraded", "critical"
};
static const char *const SS_HB_SEATS[] = {"ok", "missing"};
static const char *const SS_HB_SELFGUARDS[] = {"ok", "tampered"};
static const char *const SS_HB_MODES[] = {"coexist", "defend", "purge"};

/* ---- 小工具 -------------------------------------------------------------- */

static void ss_hb_clear_exc(JNIEnv *env)
{
    if (env != NULL && (*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
    }
}

static JNIEnv *ss_hb_get_env(void)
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

static unsigned long ss_hb_pid(void)
{
#ifdef _WIN32
    return (unsigned long)GetCurrentProcessId();
#else
    return (unsigned long)getpid();
#endif
}

static int ss_hb_one_of(const char *value, const char *const *allowed, size_t count)
{
    size_t i = 0;

    if (value == NULL || value[0] == '\0') {
        return 0;
    }
    for (i = 0; i < count; i++) {
        if (strcmp(value, allowed[i]) == 0) {
            return 1;
        }
    }
    return 0;
}

/* 拼接目录 + 相对路径，统一用 '/'；不产生 -Wformat-truncation。 */
static void ss_hb_join(char *out, size_t out_size, const char *dir, const char *rest)
{
    size_t used = 0;

    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';
    if (dir != NULL) {
        ss_strlcpy(out, dir, out_size);
        used = strlen(out);
        if (used > 0 && used + 2 < out_size
            && out[used - 1] != '/' && out[used - 1] != '\\') {
            out[used] = '/';
            used++;
            out[used] = '\0';
        }
    }
    if (rest != NULL && used < out_size) {
        (void)ss_strlcpy(out + used, rest, out_size - used);
    }
}

static void ss_hb_mkdir_parent(const char *path)
{
    char dir[SS_MAX_PATH];
    size_t i = 0;
    size_t n = 0;
    int found = 0;

    if (path == NULL || path[0] == '\0') {
        return;
    }
    ss_strlcpy(dir, path, sizeof(dir));
    n = strlen(dir);
    for (i = n; i > 0; i--) {
        if (dir[i - 1] == '/' || dir[i - 1] == '\\') {
            dir[i - 1] = '\0';
            found = 1;
            break;
        }
    }
    if (found && dir[0] != '\0') {
        (void)ss_mkdir_p(dir);
    }
}

static long long ss_hb_now_epoch_ms(void)
{
#ifdef _WIN32
    FILETIME ft;
    ULARGE_INTEGER value;

    memset(&ft, 0, sizeof(ft));
    GetSystemTimeAsFileTime(&ft);
    value.LowPart = ft.dwLowDateTime;
    value.HighPart = ft.dwHighDateTime;
    /* FILETIME = 100ns since 1601-01-01；116444736000000000 = 1970-01-01 的偏移 */
    return (long long)((value.QuadPart - 116444736000000000ULL) / 10000ULL);
#else
    struct timespec ts;

    memset(&ts, 0, sizeof(ts));
    if (clock_gettime(CLOCK_REALTIME, &ts) != 0) {
        return (long long)time(NULL) * 1000LL;
    }
    return (long long)ts.tv_sec * 1000LL + (long long)(ts.tv_nsec / 1000000L);
#endif
}

/* 由 epoch millis 生成 UTC ISO-8601（毫秒精度，固定 24 字符）。 */
static void ss_hb_iso_from_ms(long long ms, char *out, size_t out_size)
{
    time_t secs = 0;
    struct tm tmv;
    int msec = 0;
    /* 独立缓冲区：字段范围由本地固定，gcc 才能证明不会截断（-Wformat-truncation）。 */
    char iso_text[80];

    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';
    if (ms <= 0) {
        ss_now_iso8601_utc(out, out_size);
        return;
    }
    secs = (time_t)(ms / 1000LL);
    msec = (int)(ms % 1000LL);
    if (msec < 0) {
        msec = 0;
    }
    memset(&tmv, 0, sizeof(tmv));
#ifdef _WIN32
    if (gmtime_s(&tmv, &secs) != 0) {
        ss_now_iso8601_utc(out, out_size);
        return;
    }
#else
    if (gmtime_r(&secs, &tmv) == NULL) {
        ss_now_iso8601_utc(out, out_size);
        return;
    }
#endif
    snprintf(iso_text, sizeof(iso_text), "%04d-%02d-%02dT%02d:%02d:%02d.%03dZ",
             tmv.tm_year + 1900, tmv.tm_mon + 1, tmv.tm_mday,
             tmv.tm_hour, tmv.tm_min, tmv.tm_sec, msec);
    (void)ss_strlcpy(out, iso_text, out_size);
}

/* ---- 路径（系统属性优先，其次 user.dir/logs） ---------------------------- */

static int ss_hb_read_property(JNIEnv *env, const char *key, char *out, size_t out_size)
{
    jclass system_class = NULL;
    jmethodID get_property = NULL;
    jstring jkey = NULL;
    jstring jvalue = NULL;
    const char *utf = NULL;
    int ok = 0;

    if (out == NULL || out_size == 0) {
        return 0;
    }
    out[0] = '\0';
    if (env == NULL || key == NULL) {
        return 0;
    }
    system_class = (*env)->FindClass(env, "java/lang/System");
    if (system_class == NULL) {
        ss_hb_clear_exc(env);
        return 0;
    }
    get_property = (*env)->GetStaticMethodID(env, system_class, "getProperty",
                                             "(Ljava/lang/String;)Ljava/lang/String;");
    if (get_property == NULL) {
        ss_hb_clear_exc(env);
        (*env)->DeleteLocalRef(env, system_class);
        return 0;
    }
    jkey = (*env)->NewStringUTF(env, key);
    if (jkey == NULL) {
        ss_hb_clear_exc(env);
        (*env)->DeleteLocalRef(env, system_class);
        return 0;
    }
    jvalue = (jstring)(*env)->CallStaticObjectMethod(env, system_class, get_property, jkey);
    if ((*env)->ExceptionCheck(env)) {
        ss_hb_clear_exc(env);
        jvalue = NULL;
    }
    if (jvalue != NULL) {
        utf = (*env)->GetStringUTFChars(env, jvalue, NULL);
        if (utf != NULL) {
            ss_strlcpy(out, utf, out_size);
            (*env)->ReleaseStringUTFChars(env, jvalue, utf);
            ok = 1;
        } else {
            ss_hb_clear_exc(env);
        }
    }
    if (jvalue != NULL) {
        (*env)->DeleteLocalRef(env, jvalue);
    }
    (*env)->DeleteLocalRef(env, jkey);
    (*env)->DeleteLocalRef(env, system_class);
    return ok;
}

static void ss_hb_resolve_path(JNIEnv *env)
{
    char override_path[SS_MAX_PATH];
    char user_dir[SS_MAX_PATH];

    override_path[0] = '\0';
    user_dir[0] = '\0';
    s_path[0] = '\0';

    if (ss_hb_read_property(env, SS_HB_PROP_FILE, override_path, sizeof(override_path))
        && override_path[0] != '\0') {
        ss_strlcpy(s_path, override_path, sizeof(s_path));
    } else if (ss_hb_read_property(env, "user.dir", user_dir, sizeof(user_dir))
               && user_dir[0] != '\0') {
        ss_hb_join(s_path, sizeof(s_path), user_dir, SS_HB_RELATIVE_PATH);
    } else {
        ss_strlcpy(s_path, SS_HB_RELATIVE_PATH, sizeof(s_path));
    }
}

/* ---- 原子写 -------------------------------------------------------------- */

static int ss_hb_lock(void)
{
    int spins = 0;

    while (s_write_busy) {
        ss_sleep_ms(1);
        if (++spins > 2000) {
            return 0;
        }
    }
    s_write_busy = 1;
    return 1;
}

static void ss_hb_unlock(void)
{
    s_write_busy = 0;
}

static int ss_hb_replace_file(const char *tmp, const char *dst)
{
#ifdef _WIN32
    wchar_t wtmp[SS_MAX_PATH + 16];
    wchar_t wdst[SS_MAX_PATH + 16];

    if (MultiByteToWideChar(CP_UTF8, 0, tmp, -1, wtmp,
                            (int)(sizeof(wtmp) / sizeof(wtmp[0]))) <= 0
        || MultiByteToWideChar(CP_UTF8, 0, dst, -1, wdst,
                               (int)(sizeof(wdst) / sizeof(wdst[0]))) <= 0) {
        return -1;
    }
    if (MoveFileExW(wtmp, wdst, MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
        return 0;
    }
    (void)DeleteFileW(wdst);
    return MoveFileW(wtmp, wdst) ? 0 : -2;
#else
    return (rename(tmp, dst) == 0) ? 0 : -2;
#endif
}

static int ss_hb_write_atomic(const char *text, size_t len)
{
    char tmp[SS_MAX_PATH + 8];
    size_t used = 0;
    FILE *file = NULL;
    int rc = 0;

    if (s_path[0] == '\0' || text == NULL) {
        return -1;
    }
    if (!ss_hb_lock()) {
        return -6;
    }
    ss_hb_mkdir_parent(s_path);
    ss_strlcpy(tmp, s_path, sizeof(tmp));
    used = strlen(tmp);
    if (used + 5 >= sizeof(tmp)) {
        ss_hb_unlock();
        return -2;
    }
    (void)ss_strlcpy(tmp + used, ".tmp", sizeof(tmp) - used);

    file = ss_fopen_utf8(tmp, "wb");
    if (file == NULL) {
        ss_hb_unlock();
        return -3;
    }
    if (len > 0 && fwrite(text, 1, len, file) != len) {
        fclose(file);
        (void)ss_remove_utf8(tmp);
        ss_hb_unlock();
        return -4;
    }
    fflush(file);
    fclose(file);

    if (ss_hb_replace_file(tmp, s_path) != 0) {
        (void)ss_remove_utf8(tmp);
        rc = -5;
    }
    ss_hb_unlock();
    return rc;
}

/* ---- 一份心跳：取值降级 + 组装 + 原子写 -------------------------------- */

static int ss_hb_write_sample(int stopped)
{
    char channel[24];
    char seat[16];
    char selfguard[16];
    char policy[16];
    char iso[32];
    char buf[SS_HB_MAX_BYTES];
    const char *mode = NULL;
    long long ts = 0;
    long long cflh = 0;
    size_t used = 0;
    int n = 0;

    if (s_path[0] == '\0') {
        return -1;
    }

    /* ts：运行期用当前时间；done 沿用最后一次 tick（不刷新），让 stale 判定自然成立。 */
    ts = (stopped && s_last_epoch_ms > 0) ? s_last_epoch_ms : ss_hb_now_epoch_ms();
    if (ts <= 0) {
        ts = ss_hb_now_epoch_ms();
    }
    ss_hb_iso_from_ms(ts, iso, sizeof(iso));

    if (ss_hb_one_of(s_cur_channel, SS_HB_CHANNELS,
                     sizeof(SS_HB_CHANNELS) / sizeof(SS_HB_CHANNELS[0]))) {
        ss_strlcpy(channel, s_cur_channel, sizeof(channel));
    } else {
        /* Java 不可用：CFLH 在涨视为 native 通道活着，否则按“三通道全死”报 critical。 */
        ss_strlcpy(channel, g_ss.hook_callbacks > 0 ? "native" : "critical",
                   sizeof(channel));
    }
    if (ss_hb_one_of(s_cur_seat, SS_HB_SEATS,
                     sizeof(SS_HB_SEATS) / sizeof(SS_HB_SEATS[0]))) {
        ss_strlcpy(seat, s_cur_seat, sizeof(seat));
    } else {
        /* 无法确认席位 ⇒ 报 missing，让 watchdog 发 seatguard.readd（无 Java 时命令侧按 no-java 忽略）。 */
        ss_strlcpy(seat, "missing", sizeof(seat));
    }
    if (ss_hb_one_of(s_cur_selfguard, SS_HB_SELFGUARDS,
                     sizeof(SS_HB_SELFGUARDS) / sizeof(SS_HB_SELFGUARDS[0]))) {
        ss_strlcpy(selfguard, s_cur_selfguard, sizeof(selfguard));
    } else {
        /* 未观察到篡改（Java 不在时自保护本来就没跑）；报 tampered 会触发无意义的 restore 命令。 */
        ss_strlcpy(selfguard, "ok", sizeof(selfguard));
    }
    mode = ss_policy_get("mode");
    if (!ss_hb_one_of(mode, SS_HB_MODES, sizeof(SS_HB_MODES) / sizeof(SS_HB_MODES[0]))) {
        mode = "coexist";
    }
    ss_strlcpy(policy, mode, sizeof(policy));
    cflh = g_ss.hook_callbacks;

    n = snprintf(buf, sizeof(buf),
                 "pid=%lu\n"
                 "ts=%lld\n"
                 "epoch=%s\n"
                 "channel=%s\n"
                 "seat=%s\n"
                 "selfguard=%s\n"
                 "policy=%s\n"
                 "order.premain=%s\n"
                 "cflh=%lld\n"
                 "java=%s\n"
                 "peakTicks=%lld\n"
                 "state=%s\n",
                 ss_hb_pid(), ts, iso, channel, seat, selfguard, policy,
                 ss_policy_premain_first() ? "first" : "later", cflh,
                 s_cur_guard_ok ? "present" : "absent",
                 s_ticks,
                 stopped ? "stopped" : "running");
    if (n < 0 || (size_t)n >= sizeof(buf)) {
        return -2;
    }
    used = (size_t)n;

    if (!stopped) {
        s_last_epoch_ms = ts;
    }
    return ss_hb_write_atomic(buf, used);
}

/* ---- JNI 反射（类/方法失败一律降级） ------------------------------------ */

static int ss_hb_ensure_class(jvmtiEnv *jvmti, const char *name_slash, jclass *slot)
{
    JNIEnv *env = ss_hb_get_env();
    jclass local = NULL;
    jclass global = NULL;

    if (env == NULL || slot == NULL) {
        return 0;
    }
    if (*slot != NULL) {
        return 1;
    }
    local = (*env)->FindClass(env, name_slash);
    if (local == NULL) {
        ss_hb_clear_exc(env);
        /* agent 线程的 FindClass 走 system loader；ModLauncher 里的模组类要按已加载类找。 */
        if (jvmti != NULL) {
            local = ss_restore_find_loaded(jvmti, name_slash);
        }
    }
    if (local == NULL) {
        return 0;
    }
    global = (jclass)(*env)->NewGlobalRef(env, local);
    if ((*env)->ExceptionCheck(env)) {
        ss_hb_clear_exc(env);
        global = NULL;
    }
    (*env)->DeleteLocalRef(env, local);
    if (global == NULL) {
        return 0;
    }
    *slot = global;
    return 1;
}

static jmethodID ss_hb_static_method(JNIEnv *env, jclass klass,
                                     const char *name, const char *signature)
{
    jmethodID mid = NULL;

    if (env == NULL || klass == NULL || name == NULL || signature == NULL) {
        return NULL;
    }
    mid = (*env)->GetStaticMethodID(env, klass, name, signature);
    if (mid == NULL) {
        ss_hb_clear_exc(env);
    }
    return mid;
}

static int ss_hb_ensure_guard(jvmtiEnv *jvmti)
{
    JNIEnv *env = ss_hb_get_env();

    if (env == NULL || !ss_hb_ensure_class(jvmti, SS_HB_CLASS_GUARD, &s_guard_class)) {
        return 0;
    }
    if (s_tick_global_mid == NULL) {
        s_tick_global_mid = ss_hb_static_method(env, s_guard_class, "tickGlobal", "()V");
    }
    if (s_channel_mid == NULL) {
        s_channel_mid = ss_hb_static_method(env, s_guard_class,
                                            "heartbeatChannel", "()Ljava/lang/String;");
    }
    if (s_selfguard_mid == NULL) {
        s_selfguard_mid = ss_hb_static_method(env, s_guard_class,
                                              "heartbeatSelfguard", "()Ljava/lang/String;");
    }
    return 1;
}

static int ss_hb_ensure_seat(jvmtiEnv *jvmti)
{
    JNIEnv *env = ss_hb_get_env();

    if (env == NULL || !ss_hb_ensure_class(jvmti, SS_HB_CLASS_SEAT, &s_seat_class)) {
        return 0;
    }
    if (s_tick_seat_mid == NULL) {
        s_tick_seat_mid = ss_hb_static_method(env, s_seat_class, "tick", "()V");
    }
    if (s_seat_hb_mid == NULL) {
        s_seat_hb_mid = ss_hb_static_method(env, s_seat_class,
                                            "heartbeatSeat", "()Ljava/lang/String;");
    }
    return 1;
}

static int ss_hb_call_void(JNIEnv *env, jclass klass, jmethodID mid)
{
    if (env == NULL || klass == NULL || mid == NULL) {
        return 0;
    }
    (*env)->CallStaticVoidMethod(env, klass, mid);
    if ((*env)->ExceptionCheck(env)) {
        ss_hb_clear_exc(env);
        return 0;
    }
    return 1;
}

static int ss_hb_call_string(JNIEnv *env, jclass klass, jmethodID mid,
                             char *out, size_t out_size)
{
    jstring text = NULL;
    const char *utf = NULL;
    int ok = 0;

    if (out == NULL || out_size == 0) {
        return 0;
    }
    out[0] = '\0';
    if (env == NULL || klass == NULL || mid == NULL) {
        return 0;
    }
    text = (jstring)(*env)->CallStaticObjectMethod(env, klass, mid);
    if ((*env)->ExceptionCheck(env)) {
        ss_hb_clear_exc(env);
        return 0;
    }
    if (text == NULL) {
        return 0;
    }
    utf = (*env)->GetStringUTFChars(env, text, NULL);
    if (utf != NULL) {
        ss_strlcpy(out, utf, out_size);
        (*env)->ReleaseStringUTFChars(env, text, utf);
        ok = 1;
    } else {
        ss_hb_clear_exc(env);
    }
    (*env)->DeleteLocalRef(env, text);
    return ok;
}

/* ---- 一个心跳周期 -------------------------------------------------------- */

static void ss_hb_tick(jvmtiEnv *jvmti)
{
    JNIEnv *env = ss_hb_get_env();
    int guard_ok = 0;
    int seat_ok = 0;
    int frame_pushed = 0;
    int rc = 0;

    if (env != NULL && (*env)->PushLocalFrame(env, 16) == 0) {
        frame_pushed = 1;
    }
    if (env != NULL && jvmti != NULL) {
        if (ss_hb_ensure_guard(jvmti)) {
            guard_ok = 1;
            (void)ss_hb_call_void(env, s_guard_class, s_tick_global_mid);
            (void)ss_hb_call_string(env, s_guard_class, s_channel_mid,
                                    s_cur_channel, sizeof(s_cur_channel));
            (void)ss_hb_call_string(env, s_guard_class, s_selfguard_mid,
                                    s_cur_selfguard, sizeof(s_cur_selfguard));
        }
        if (ss_hb_ensure_seat(jvmti)) {
            seat_ok = 1;
            (void)ss_hb_call_void(env, s_seat_class, s_tick_seat_mid);
            (void)ss_hb_call_string(env, s_seat_class, s_seat_hb_mid,
                                    s_cur_seat, sizeof(s_cur_seat));
        }
    }
    if (frame_pushed) {
        (void)(*env)->PopLocalFrame(env, NULL);
    }

    s_cur_guard_ok = guard_ok;
    if (!guard_ok) {
        s_cur_channel[0] = '\0';
        s_cur_selfguard[0] = '\0';
    }
    if (!seat_ok) {
        s_cur_seat[0] = '\0';
    }
    if (!guard_ok && !s_no_java_logged) {
        s_no_java_logged = 1;
        ss_log(SS_LEVEL_INFO, "heartbeat.skip",
               "reason=no-java action=write-enum-fallback");
    }
    if (guard_ok) {
        s_no_java_logged = 0;
    }

    rc = ss_hb_write_sample(0);
    if (rc != 0) {
        if (rc != s_last_write_error) {
            s_last_write_error = rc;
            ss_log(SS_LEVEL_WARN, "heartbeat.write.fail",
                   "code=%d path=%s", rc, s_path);
        }
    } else {
        s_last_write_error = 0;
    }
    s_ticks++;
}

static void ss_hb_sleep(unsigned int ms)
{
    unsigned int slept = 0;

    while (slept < ms && !g_ss.shutting_down && !s_stop) {
        unsigned int slice = (ms - slept > 100u) ? 100u : (ms - slept);

        ss_sleep_ms(slice);
        slept += slice;
    }
}

static jthread ss_hb_new_thread_obj(JNIEnv *env)
{
    jclass thread_class = NULL;
    jmethodID ctor = NULL;
    jthread thread = NULL;

    if (env == NULL) {
        return NULL;
    }
    thread_class = (*env)->FindClass(env, "java/lang/Thread");
    if (thread_class == NULL) {
        ss_hb_clear_exc(env);
        return NULL;
    }
    ctor = (*env)->GetMethodID(env, thread_class, "<init>", "()V");
    if (ctor == NULL) {
        ss_hb_clear_exc(env);
        (*env)->DeleteLocalRef(env, thread_class);
        return NULL;
    }
    thread = (jthread)(*env)->NewObject(env, thread_class, ctor);
    if ((*env)->ExceptionCheck(env)) {
        ss_hb_clear_exc(env);
        thread = NULL;
    }
    (*env)->DeleteLocalRef(env, thread_class);
    return thread;
}

static void JNICALL ss_hb_thread(jvmtiEnv *jvmti, JNIEnv *env, void *arg)
{
    (void)env;
    (void)arg;
    while (!g_ss.shutting_down && !s_stop) {
        ss_hb_tick(jvmti);
        ss_hb_sleep((unsigned int)SS_HB_INTERVAL_MS);
    }
    /* 不在这里写日志：VMDeath 路径下 ss_log_close 可能已经/即将执行，线程退出由
     * heartbeat.stop 的 ticks= 汇总体现，避免一条永远不会落盘的事件。 */
}

/* ---- 对外入口 ------------------------------------------------------------ */

int ss_heartbeat_start(jvmtiEnv *jvmti)
{
    JNIEnv *env = NULL;
    jthread thread = NULL;
    jvmtiError err = JVMTI_ERROR_NONE;

    if (s_started) {
        return 0;
    }
    s_stop = 0;
    env = ss_hb_get_env();
    ss_hb_resolve_path(env);
    ss_hb_mkdir_parent(s_path);

    if (jvmti == NULL) {
        ss_log(SS_LEVEL_WARN, "heartbeat.start",
               "ok=0 reason=noJvmtiEnv path=%s", s_path);
        return -1;
    }
    thread = ss_hb_new_thread_obj(env);
    if (thread == NULL) {
        ss_log(SS_LEVEL_WARN, "heartbeat.start",
               "ok=0 reason=newThreadObjectFailed path=%s", s_path);
        return -1;
    }
    err = (*jvmti)->RunAgentThread(jvmti, thread, &ss_hb_thread, NULL,
                                   JVMTI_THREAD_NORM_PRIORITY);
    if (err != JVMTI_ERROR_NONE) {
        ss_log(SS_LEVEL_WARN, "heartbeat.start",
               "ok=0 reason=runAgentThreadFailed err=%d path=%s", (int)err, s_path);
        return -1;
    }
    s_started = 1;
    s_thread_started = 1;
    ss_log(SS_LEVEL_INFO, "heartbeat.start",
           "intervalMs=%d path=%s mode=RunAgentThread", SS_HB_INTERVAL_MS, s_path);
    return 0;
}

void ss_heartbeat_done(void)
{
    int rc = 0;

    if (!s_started || s_done_logged) {
        return;
    }
    s_done_logged = 1;
    s_stop = 1;
    /* 最后一次心跳：state=stopped，ts 沿用最后一次 tick（不刷新），进程消失后自然 stale。 */
    rc = ss_hb_write_sample(1);
    ss_log(SS_LEVEL_INFO, "heartbeat.stop",
           "started=%d threadStarted=%d ticks=%lld write=%s path=%s",
           s_started, s_thread_started, s_ticks,
           rc == 0 ? "ok" : "failed", s_path[0] != '\0' ? s_path : "<none>");
}

int ss_heartbeat_started(void)
{
    return s_started;
}

const char *ss_heartbeat_path(void)
{
    return s_path;
}
