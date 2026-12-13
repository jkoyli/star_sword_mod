/*
 * ss_log.c — 日志实现
 *
 * 关键约束（与任务书一致）：
 *  - ClassFileLoadHook 可能被多线程并发调用 -> 写文件用 JVMTI RawMonitor 串行化；
 *  - 日志函数可能在 RawMonitor 之外被调用（初始化阶段），锁为 NULL 时退化为直接写；
 *  - 线程名通过 JVMTI GetCurrentThread/GetThreadInfo 尽量获取，失败退回 OS tid；
 *  - 绝不因为日志失败影响 agent 主流程。
 *
 * 行格式（机器可解析，见 PROTOCOL.md §3）：
 *   ts=2026-12-08T03:04:05.678Z level=INFO tid=12345 thread="main" event=hook.callback seq=1 mode=load name=a.b.C len=123 sha256=<64hex>
 */
#include "ss_log.h"
#include "ss_util.h"

#include <stdarg.h>
#include <stdio.h>
#include <string.h>

#define SS_LOG_LINE_MAX 2048
#define SS_LOG_FIELDS_MAX 1400

static FILE *s_log_file = NULL;
static int s_log_failed = 0;         /* 打开/写失败只提示一次（stderr） */
static int s_log_closed = 0;
static jvmtiEnv *s_log_jvmti = NULL;
static jrawMonitorID s_log_lock = NULL;
static int s_log_live = 0;

static const char *ss_level_name(int level)
{
    switch (level) {
    case SS_LEVEL_ERROR: return "ERROR";
    case SS_LEVEL_WARN:  return "WARN";
    case SS_LEVEL_INFO:  return "INFO";
    case SS_LEVEL_DEBUG: return "DEBUG";
    default:             return "INFO";
    }
}

/* 把线程名里的引号/控制字符替换成 '_'，保证行格式不被破坏 */
static void ss_sanitize(char *s)
{
    if (s == NULL) {
        return;
    }
    while (*s != '\0') {
        unsigned char c = (unsigned char)*s;
        if (c == '"' || c == '\\' || c == '\n' || c == '\r' || c == '\t' || c < 0x20u) {
            *s = '_';
        }
        s++;
    }
}

/*
 * 尝试取当前 Java 线程名。只有在 live phase 且 jvmti 可用时才调用
 * GetCurrentThread/GetThreadInfo（这两个函数在 live phase 安全；OnLoad phase 不调用）。
 *
 * 注意：JVMTI 没有 GetThreadName，线程名要经 GetThreadInfo 拿（jvmtiThreadInfo.name，
 * 由 JVMTI 分配，取完必须 Deallocate）。
 */
static void ss_thread_label(char *out, size_t out_size)
{
    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';
    if (s_log_live && s_log_jvmti != NULL) {
        jthread thread = NULL;
        jvmtiError err = (*s_log_jvmti)->GetCurrentThread(s_log_jvmti, &thread);
        if (err == JVMTI_ERROR_NONE && thread != NULL) {
            jvmtiThreadInfo info;
            memset(&info, 0, sizeof(info));
            err = (*s_log_jvmti)->GetThreadInfo(s_log_jvmti, thread, &info);
            if (err == JVMTI_ERROR_NONE && info.name != NULL) {
                ss_strlcpy(out, info.name, out_size);
                (void)(*s_log_jvmti)->Deallocate(s_log_jvmti, (unsigned char *)info.name);
            }
        }
    }
    if (out[0] == '\0') {
        ss_strlcpy(out, "?", out_size);
    }
    ss_sanitize(out);
}

static void ss_log_write_raw(const char *line)
{
    if (line == NULL) {
        return;
    }
    if (s_log_closed) {
        return; /* VMDeath/OnUnload 之后不再往 stderr 刷噪音 */
    }
    if (s_log_file != NULL) {
        size_t n = strlen(line);
        if (fwrite(line, 1u, n, s_log_file) != n) {
            if (!s_log_failed) {
                s_log_failed = 1;
                fprintf(stderr, "[%s] log write failed (path=%s)\n", SS_AGENT_NAME, g_ss_opts.log_path);
            }
        } else {
            fflush(s_log_file);
        }
        return;
    }
    /* 退化到 stderr：只在日志文件打不开时发生 */
    fputs(line, stderr);
    fflush(stderr);
}

void ss_log_bind(jvmtiEnv *jvmti, jrawMonitorID lock)
{
    s_log_jvmti = jvmti;
    s_log_lock = lock;
}

void ss_log_set_live(int live)
{
    s_log_live = live;
}

int ss_log_open(const char *path)
{
    char real_path[SS_MAX_PATH];

    if (path == NULL || path[0] == '\0') {
        path = "starsword_jvmti.log";
    }
    ss_strlcpy(real_path, path, sizeof(real_path));

    if (s_log_file != NULL) {
        fclose(s_log_file);
        s_log_file = NULL;
    }
    s_log_closed = 0;
    s_log_failed = 0;
    s_log_file = ss_fopen_utf8(real_path, "ab");
    if (s_log_file == NULL) {
        s_log_failed = 1;
        fprintf(stderr, "[%s] cannot open log file: %s (falling back to stderr)\n",
                SS_AGENT_NAME, real_path);
        return -1;
    }
    return 0;
}

void ss_log_close(void)
{
    s_log_closed = 1;
    if (s_log_file != NULL) {
        fflush(s_log_file);
        fclose(s_log_file);
        s_log_file = NULL;
    }
}

int ss_log_level_enabled(int level)
{
    return (level <= g_ss_opts.log_level) ? 1 : 0;
}

void ss_log(int level, const char *event, const char *fmt, ...)
{
    char fields[SS_LOG_FIELDS_MAX];
    char prefix[512];
    char line[SS_LOG_LINE_MAX];
    char thread_name[SS_MAX_CLASS_NAME];
    char ts[32];
    int n = 0;
    va_list ap;

    if (!ss_log_level_enabled(level)) {
        return;
    }
    if (event == NULL) {
        event = "unknown";
    }

    fields[0] = '\0';
    if (fmt != NULL && fmt[0] != '\0') {
        va_start(ap, fmt);
        vsnprintf(fields, sizeof(fields), fmt, ap);
        va_end(ap);
    }

    /* 线程名/时间在拿锁之前取，避免在持有 RawMonitor 时调用 JVMTI（降低死锁面） */
    ss_thread_label(thread_name, sizeof(thread_name));
    ss_now_iso8601_utc(ts, sizeof(ts));

    n = snprintf(prefix, sizeof(prefix),
                 "ts=%s level=%s tid=%lu thread=\"%s\"",
                 ts, ss_level_name(level), ss_current_thread_id(), thread_name);
    if (n < 0) {
        return;
    }

    if (fields[0] != '\0') {
        snprintf(line, sizeof(line), "%s event=%s %s\n", prefix, event, fields);
    } else {
        snprintf(line, sizeof(line), "%s event=%s\n", prefix, event);
    }

    if (s_log_lock != NULL && s_log_jvmti != NULL) {
        jvmtiError err = (*s_log_jvmti)->RawMonitorEnter(s_log_jvmti, s_log_lock);
        if (err == JVMTI_ERROR_NONE) {
            ss_log_write_raw(line);
            (void)(*s_log_jvmti)->RawMonitorExit(s_log_jvmti, s_log_lock);
        } else {
            /* 锁不可用时不阻塞：直接写（极端情况下行可能交错，但不会死锁） */
            ss_log_write_raw(line);
        }
    } else {
        ss_log_write_raw(line);
    }

    (void)ss_atomic_inc64(&g_ss.log_lines);
}

/*
 * attachguard 专用：无 JVMTI、无 RawMonitor、无线程名查询的一次性写行。
 * 为什么连 RawMonitor 也不拿：hook 运行在 attach 线程上，JVM 可能正持有内部锁等待它；
 * 这条路径只允许"拼字符串 + 一次 fwrite"。
 */
void ss_log_nolock(int level, const char *event, const char *fmt, ...)
{
    char fields[SS_LOG_FIELDS_MAX];
    char line[SS_LOG_LINE_MAX];
    char ts[32];
    va_list ap;

    if (!ss_log_level_enabled(level)) {
        return;
    }
    if (event == NULL) {
        event = "unknown";
    }
    fields[0] = '\0';
    if (fmt != NULL && fmt[0] != '\0') {
        va_start(ap, fmt);
        vsnprintf(fields, sizeof(fields), fmt, ap);
        va_end(ap);
    }
    ss_now_iso8601_utc(ts, sizeof(ts));
    if (fields[0] != '\0') {
        snprintf(line, sizeof(line),
                 "ts=%s level=%s tid=0 thread=\"attach\" event=%s %s\n",
                 ts, ss_level_name(level), event, fields);
    } else {
        snprintf(line, sizeof(line),
                 "ts=%s level=%s tid=0 thread=\"attach\" event=%s\n",
                 ts, ss_level_name(level), event);
    }
    ss_log_write_raw(line);
    (void)ss_atomic_inc64(&g_ss.log_lines);
}
