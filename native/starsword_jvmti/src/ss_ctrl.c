/*
 * ss_ctrl.c — D 段 native 权威状态表实现（mechanic.state.tsv）
 *
 * 对外契约见 PROTOCOL.md §4.17；本文件只做四件事：
 *   1) 用编译期默认表初始化 38 项状态（文件缺失时原子生成）；
 *   2) 按 ctrlms 用 mtime/size 检测外部改动并重读（坏行跳过、不改 by）；
 *   3) 提供 ctrl.set 的原子写盘（tmp + ReplaceFile/MoveFileEx，保留 version、刷新 pid）；
 *   4) 提供闸门读取与每开关执行预算计数。
 *
 * 重要边界：
 *  - 状态表的 pid 只是"最后写入者标识"，读取时**不校验** pid：运行者手工改文件是合法用法；
 *  - 所有 JVMTI/JNI/文件错误只记日志，内存表保持默认值，绝不 crash；
 *  - 锁优先用 JVMTI RawMonitor；创建/进入失败时降级为进程内自旋锁并记 WARN。
 */
#include "ss_ctrl.h"
#include "ss_log.h"
#include "ss_util.h"

#include <math.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#else
#include <sys/stat.h>
#include <unistd.h>
#endif

/* 默认表顺序必须与 Java MechanicRegistry 的注册顺序逐项一致（tools/CtrlPlaneTest 会解析）。 */
static const ss_ctrl_def SS_CTRL_DEFAULTS[] = {
    {"anti_disarm", SS_CTRL_BOOL, 0.0},
    {"counterattack", SS_CTRL_BOOL, 0.0},
    {"reflection", SS_CTRL_BOOL, 0.0},
    {"spawn_prevention", SS_CTRL_BOOL, 0.0},
    {"health_lock_strict", SS_CTRL_BOOL, 0.0},
    {"attack_blade_damage", SS_CTRL_NUM, 2048.0},
    {"attack_star_damage", SS_CTRL_BOOL, 0.0},
    {"attack_star_damage_value", SS_CTRL_NUM, 0.0},
    {"attack_all_damage_types", SS_CTRL_BOOL, 0.0},
    {"attack_death_lock", SS_CTRL_BOOL, 0.0},
    {"attack_item_attraction", SS_CTRL_BOOL, 0.0},
    {"attack_area_radius", SS_CTRL_NUM, 128.0},
    {"attack_projectile_splash", SS_CTRL_NUM, 6.0},
    {"attack_dispatch_hollow", SS_CTRL_BOOL, 0.0},
    {"attack_dispatch_swapcontainer", SS_CTRL_BOOL, 0.0},
    {"attack_clear_remove", SS_CTRL_BOOL, 0.0},
    {"attack_root_sever", SS_CTRL_BOOL, 0.0},
    {"attack_root_sever_mode", SS_CTRL_NUM, 1.0},
    {"attack_root_sever_remove_entity", SS_CTRL_BOOL, 1.0},
    {"attack_root_sever_only_when_survives", SS_CTRL_BOOL, 1.0},
    {"attack_clear_items", SS_CTRL_BOOL, 0.0},
    {"attack_clear_xp", SS_CTRL_BOOL, 0.0},
    {"attack_remove_depth", SS_CTRL_NUM, 0.0},
    {"attack_remove_finish_hooks", SS_CTRL_BOOL, 0.0},
    {"attack_remove_including_players", SS_CTRL_BOOL, 0.0},
    {"attack_set_health", SS_CTRL_BOOL, 0.0},
    {"attack_set_health_value", SS_CTRL_NUM, 0.0},
    {"attack_max_health", SS_CTRL_BOOL, 0.0},
    {"attack_max_health_value", SS_CTRL_NUM, 0.0},
    {"attack_bytecode_health", SS_CTRL_BOOL, 0.0},
    {"attack_shadow_write", SS_CTRL_BOOL, 0.0},
    {"attack_write_layer", SS_CTRL_NUM, 0.0},
    {"attack_get_health", SS_CTRL_BOOL, 0.0},
    {"attack_reflection_zeroing", SS_CTRL_BOOL, 0.0},
    {"attack_blind_zeroing", SS_CTRL_BOOL, 0.0},
    {"attack_zeroing_mode", SS_CTRL_NUM, 0.0},
    {"attack_ray_distance_check", SS_CTRL_BOOL, 0.0},
    {"attack_ray_los_check", SS_CTRL_BOOL, 0.0}
};

#define SS_CTRL_DEFAULT_COUNT \
    ((int)(sizeof(SS_CTRL_DEFAULTS) / sizeof(SS_CTRL_DEFAULTS[0])))

/* ---- 进程内状态 ---------------------------------------------------------- */

static ss_ctrl_entry s_ctrl_table[SS_CTRL_MAX_ENTRIES];
static int s_ctrl_started;
static int s_ctrl_done_logged;
static int s_ctrl_version;
static unsigned long s_ctrl_writer_pid;
static char s_ctrl_state_path[SS_MAX_PATH];
static jvmtiEnv *s_ctrl_jvmti;
static jrawMonitorID s_ctrl_monitor;
static int s_ctrl_lock_mode;          /* 0 = RawMonitor；1 = 自旋降级 */
static volatile long s_ctrl_spin;
static int s_ctrl_thread_started;
static long long s_ctrl_file_stamp_mtime;
static long long s_ctrl_file_stamp_size;
static int s_ctrl_file_stat_ok;
static int s_ctrl_missing_logged;
static long long s_ctrl_last_check_ms;
static int s_ctrl_budget_used[SS_CTRL_MAX_ENTRIES];

#ifdef _WIN32
#define SS_CTRL_SPIN_ACQUIRE() (InterlockedCompareExchange(&s_ctrl_spin, 1, 0) == 0)
#define SS_CTRL_SPIN_RELEASE() (void)InterlockedExchange(&s_ctrl_spin, 0)
#else
#define SS_CTRL_SPIN_ACQUIRE() (__sync_lock_test_and_set(&s_ctrl_spin, 1) == 0)
#define SS_CTRL_SPIN_RELEASE() __sync_lock_release(&s_ctrl_spin)
#endif

/* ---- 小工具 -------------------------------------------------------------- */

static unsigned long ss_ctrl_pid(void)
{
#ifdef _WIN32
    return (unsigned long)GetCurrentProcessId();
#else
    return (unsigned long)getpid();
#endif
}

const char *ss_ctrl_kind_name(int kind)
{
    return (kind == SS_CTRL_NUM) ? "num" : "bool";
}

static int ss_ctrl_bool_text(const char *text, double *out)
{
    if (text == NULL || out == NULL) {
        return 0;
    }
    if (ss_strcasecmp_ascii(text, "1") == 0 || ss_strcasecmp_ascii(text, "true") == 0
        || ss_strcasecmp_ascii(text, "on") == 0) {
        *out = 1.0;
        return 1;
    }
    if (ss_strcasecmp_ascii(text, "0") == 0 || ss_strcasecmp_ascii(text, "false") == 0
        || ss_strcasecmp_ascii(text, "off") == 0) {
        *out = 0.0;
        return 1;
    }
    return 0;
}

static int ss_ctrl_num_text(const char *text, double *out)
{
    char *end = NULL;
    double v = 0.0;

    if (text == NULL || text[0] == '\0' || out == NULL) {
        return 0;
    }
    v = strtod(text, &end);
    if (end == NULL || end == text) {
        return 0;
    }
    while (*end == ' ' || *end == '\t') {
        end++;
    }
    if (*end != '\0') {
        return 0;
    }
    if (!isfinite(v)) {
        return 0;
    }
    *out = v;
    return 1;
}

void ss_ctrl_format_value(const ss_ctrl_entry *entry, char *out, size_t out_size)
{
    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';
    if (entry == NULL) {
        return;
    }
    if (entry->kind == SS_CTRL_BOOL) {
        ss_strlcpy(out, (entry->value != 0.0) ? "1" : "0", out_size);
        return;
    }
    snprintf(out, out_size, "%.17g", entry->value);
    /* 数值统一带小数点（128.0），便于人读与 Java Double.parseDouble 之外的文本比对。 */
    if (strchr(out, '.') == NULL && strchr(out, 'e') == NULL && strchr(out, 'E') == NULL) {
        size_t n = strlen(out);

        if (n + 2 < out_size) {
            out[n] = '.';
            out[n + 1] = '0';
            out[n + 2] = '\0';
        }
    }
}

static int ss_ctrl_stat_file(const char *path, long long *mtime_out, long long *size_out)
{
#ifdef _WIN32
    {
        wchar_t wpath[SS_MAX_PATH * 2];
        WIN32_FILE_ATTRIBUTE_DATA fad;

        if (MultiByteToWideChar(CP_UTF8, 0, path, -1, wpath,
                                (int)(sizeof(wpath) / sizeof(wpath[0]))) <= 0) {
            return 0;
        }
        if (!GetFileAttributesExW(wpath, GetFileExInfoStandard, &fad)) {
            return 0;
        }
        if ((fad.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0) {
            return 0;
        }
        if (mtime_out != NULL) {
            *mtime_out = (long long)(((unsigned long long)fad.ftLastWriteTime.dwHighDateTime << 32)
                                     | (unsigned long long)fad.ftLastWriteTime.dwLowDateTime);
        }
        if (size_out != NULL) {
            *size_out = (long long)(((unsigned long long)fad.nFileSizeHigh << 32)
                                    | (unsigned long long)fad.nFileSizeLow);
        }
        return 1;
    }
#else
    {
        struct stat st;

        if (stat(path, &st) != 0 || !S_ISREG(st.st_mode)) {
            return 0;
        }
        if (mtime_out != NULL) {
            *mtime_out = (long long)st.st_mtime;
        }
        if (size_out != NULL) {
            *size_out = (long long)st.st_size;
        }
        return 1;
    }
#endif
}

/* 只创建"父目录"；路径里没有分隔符（纯文件名）时什么都不做。 */
static void ss_ctrl_mkdir_parent(const char *path)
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

/* ---- 锁（RawMonitor 优先，失败降级自旋） --------------------------------- */

static int ss_ctrl_lock(void)
{
    if (s_ctrl_lock_mode == 0 && s_ctrl_jvmti != NULL) {
        jvmtiError err = (*s_ctrl_jvmti)->RawMonitorEnter(s_ctrl_jvmti, s_ctrl_monitor);

        if (err == JVMTI_ERROR_NONE) {
            return 1;
        }
        ss_log(SS_LEVEL_WARN, "ctrl.lock", "ok=0 action=degraded mode=spin err=%d", (int)err);
        s_ctrl_lock_mode = 1;
    }
    while (!SS_CTRL_SPIN_ACQUIRE()) {
        ss_sleep_ms(0);
    }
    return 0;
}

static void ss_ctrl_unlock(int used_monitor)
{
    if (used_monitor) {
        (void)(*s_ctrl_jvmti)->RawMonitorExit(s_ctrl_jvmti, s_ctrl_monitor);
    } else {
        SS_CTRL_SPIN_RELEASE();
    }
}

/* ---- 原子写盘 ------------------------------------------------------------ */

static int ss_ctrl_replace_file(const char *tmp, const char *dst)
{
#ifdef _WIN32
    {
        wchar_t wtmp[SS_MAX_PATH * 2 + 8];
        wchar_t wdst[SS_MAX_PATH * 2];

        if (MultiByteToWideChar(CP_UTF8, 0, tmp, -1, wtmp,
                                (int)(sizeof(wtmp) / sizeof(wtmp[0]))) <= 0
            || MultiByteToWideChar(CP_UTF8, 0, dst, -1, wdst,
                                   (int)(sizeof(wdst) / sizeof(wdst[0]))) <= 0) {
            return -1;
        }
        if (GetFileAttributesW(wdst) != INVALID_FILE_ATTRIBUTES) {
            if (ReplaceFileW(wdst, wtmp, NULL, REPLACEFILE_WRITE_THROUGH, NULL, NULL)) {
                return 0;
            }
        }
        if (MoveFileExW(wtmp, wdst, MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
            return 0;
        }
        (void)DeleteFileW(wdst);
        return MoveFileW(wtmp, wdst) ? 0 : -2;
    }
#else
    return (rename(tmp, dst) == 0) ? 0 : -2;
#endif
}

static void ss_ctrl_refresh_stat_locked(void)
{
    long long mtime = 0;
    long long size = 0;

    if (s_ctrl_state_path[0] != '\0'
        && ss_ctrl_stat_file(s_ctrl_state_path, &mtime, &size)) {
        s_ctrl_file_stamp_mtime = mtime;
        s_ctrl_file_stamp_size = size;
        s_ctrl_file_stat_ok = 1;
        s_ctrl_missing_logged = 0;
    } else {
        s_ctrl_file_stat_ok = 0;
    }
}

static int ss_ctrl_write_locked(void)
{
    char tmp[SS_MAX_PATH + 8];
    FILE *f = NULL;
    int i = 0;
    int ok = 1;

    if (s_ctrl_state_path[0] == '\0') {
        return -1;
    }
    ss_ctrl_mkdir_parent(s_ctrl_state_path);
    snprintf(tmp, sizeof(tmp), "%s.tmp", s_ctrl_state_path);
    f = ss_fopen_utf8(tmp, "wb");
    if (f == NULL) {
        ss_log(SS_LEVEL_WARN, "ctrl.write", "ok=0 reason=open-failed path=%s", tmp);
        return -2;
    }
    if (fprintf(f, "version %d\npid %lu\n", (s_ctrl_version > 0) ? s_ctrl_version : 1,
                ss_ctrl_pid()) < 0) {
        ok = 0;
    }
    for (i = 0; i < SS_CTRL_MAX_ENTRIES && i < SS_CTRL_DEFAULT_COUNT && ok; i++) {
        char value[64];

        ss_ctrl_format_value(&s_ctrl_table[i], value, sizeof(value));
        if (fprintf(f, "%s\t%s\t%s\t%lld\t%s\n", s_ctrl_table[i].id,
                    ss_ctrl_kind_name(s_ctrl_table[i].kind), value,
                    s_ctrl_table[i].updated_ms,
                    (s_ctrl_table[i].by[0] != '\0') ? s_ctrl_table[i].by : "native") < 0) {
            ok = 0;
        }
    }
    if (ok) {
        if (fflush(f) != 0) {
            ok = 0;
        }
    }
    if (fclose(f) != 0) {
        ok = 0;
    }
    if (!ok) {
        (void)ss_remove_utf8(tmp);
        ss_log(SS_LEVEL_WARN, "ctrl.write", "ok=0 reason=write-failed path=%s", tmp);
        return -3;
    }
    if (ss_ctrl_replace_file(tmp, s_ctrl_state_path) != 0) {
        (void)ss_remove_utf8(tmp);
        ss_log(SS_LEVEL_WARN, "ctrl.write", "ok=0 reason=replace-failed path=%s", s_ctrl_state_path);
        return -4;
    }
    s_ctrl_writer_pid = ss_ctrl_pid();
    ss_ctrl_refresh_stat_locked();
    return 0;
}

/* ---- 读表 ---------------------------------------------------------------- */

static void ss_ctrl_apply_defaults(void)
{
    int i = 0;
    long long now = ss_now_ms();

    memset(s_ctrl_table, 0, sizeof(s_ctrl_table));
    for (i = 0; i < SS_CTRL_DEFAULT_COUNT && i < SS_CTRL_MAX_ENTRIES; i++) {
        ss_strlcpy(s_ctrl_table[i].id, SS_CTRL_DEFAULTS[i].id, sizeof(s_ctrl_table[i].id));
        s_ctrl_table[i].kind = SS_CTRL_DEFAULTS[i].kind;
        s_ctrl_table[i].value = SS_CTRL_DEFAULTS[i].default_num;
        s_ctrl_table[i].updated_ms = now;
        ss_strlcpy(s_ctrl_table[i].by, "default", sizeof(s_ctrl_table[i].by));
    }
}

/* 拆一行最多 6 段（第 6 段用于检测"字段过多"）；返回段数。 */
static int ss_ctrl_split_tabs(char *line, char *fields[6])
{
    int n = 0;
    char *p = line;

    while (n < 6) {
        fields[n++] = p;
        p = strchr(p, '\t');
        if (p == NULL) {
            break;
        }
        *p = '\0';
        p++;
        if (*p == '\0') {
            /* 行尾多一个 TAB：补一个空字段，便于按字段数判坏行。 */
            if (n < 6) {
                fields[n++] = p;
            }
            break;
        }
    }
    return n;
}

/*
 * 从原始文件内容里预读 pid 行。返回 1=读到合法 pid，0=没有/格式坏。
 * 只读、不改 data；用于在应用任何条目之前先做归属校验。
 */
static int ss_ctrl_prescan_pid(const char *data, size_t len, unsigned long *pid_out)
{
    const char *p = data;
    const char *end = (data == NULL) ? data : data + len;
    unsigned long value = 0;
    int seen = 0;

    if (data == NULL || pid_out == NULL) {
        return 0;
    }
    while (p < end) {
        const char *eol = (const char *)memchr(p, '\n', (size_t)(end - p));
        const char *line_end = (eol == NULL) ? end : eol;
        const char *q = line_end;

        while (q > p && (q[-1] == '\r' || q[-1] == ' ' || q[-1] == '\t')) {
            q--;
        }
        if ((q - p) > 4 && strncmp(p, "pid", 3) == 0
            && (p[3] == ' ' || p[3] == '\t')) {
            char *endp = NULL;
            unsigned long v = strtoul(p + 4, &endp, 10);

            /* 只允许唯一一条合法 pid；重复/坏 pid 都按不可信处理，避免“预检看首条、
             * 实际解析用末条”的绕过。 */
            if (seen > 0 || endp == NULL || endp != q) {
                return 0;
            }
            value = v;
            seen = 1;
        }
        if (eol == NULL) {
            break;
        }
        p = eol + 1;
    }
    if (seen == 1) {
        *pid_out = value;
        return 1;
    }
    return 0;
}

/*
 * 读取并应用状态表。initial=1 时按文件重建（未出现的 id 保持默认）；
 * initial=0 时只更新出现的行（value/updated 来自文件，by 保持不变——外部手改不改 by）。
 * 返回 0 成功；2=初始表 pid 不属于本进程（已重置为默认，调用方应重写）；3=运行期读到
 * 非本进程表（已拒绝，未应用）；changed/skipped 返回实际变化行数与坏行数。
 */
static int ss_ctrl_load_locked(int initial, int *changed_out, int *skipped_out)
{
    unsigned char *data = NULL;
    size_t len = 0;
    char err[128];
    char *p = NULL;
    int skipped = 0;
    int changed = 0;
    int line_no = 0;
    int saw_version = 0;
    int saw_pid = 0;
    int file_version = (s_ctrl_version > 0) ? s_ctrl_version : 1;
    unsigned long file_pid = 0;

    if (changed_out != NULL) {
        *changed_out = 0;
    }
    if (skipped_out != NULL) {
        *skipped_out = 0;
    }
    err[0] = '\0';
    if (ss_read_file_all(s_ctrl_state_path, SS_CTRL_MAX_FILE, &data, &len, err, sizeof(err)) != 0) {
        return -1;
    }
    {
        unsigned long self_pid = ss_ctrl_pid();
        unsigned long owner_pid = 0;
        int owner_known = ss_ctrl_prescan_pid((const char *)data, len, &owner_pid);

        if (!owner_known || owner_pid != self_pid) {
            ss_log(SS_LEVEL_WARN, "ctrl.pid.mismatch",
                   "filePid=%lu selfPid=%lu hasPid=%d action=%s",
                   owner_pid, self_pid, owner_known,
                   initial ? "reset-defaults" : "ignore-runtime");
            free(data);
            if (initial) {
                ss_ctrl_apply_defaults();
                s_ctrl_writer_pid = self_pid;
                return 2;
            }
            return 3;
        }
    }
    p = (char *)data;
    while (p != NULL && *p != '\0') {
        char *line = p;
        char *nl = strchr(p, '\n');
        size_t n = 0;

        if (nl != NULL) {
            *nl = '\0';
            p = nl + 1;
        } else {
            p = NULL;
        }
        n = strlen(line);
        while (n > 0 && (line[n - 1] == '\r' || line[n - 1] == ' ' || line[n - 1] == '\t')) {
            line[--n] = '\0';
        }
        if (line[0] == '\0' || line[0] == '#') {
            continue;
        }
        line_no++;
        if (strncmp(line, "version", 7) == 0 && (line[7] == ' ' || line[7] == '\t')) {
            char *endp = NULL;
            long v = strtol(line + 8, &endp, 10);

            if (endp != NULL && *endp == '\0' && v > 0 && v < 1000000) {
                file_version = (int)v;
                saw_version = 1;
            } else {
                skipped++;
                ss_log(SS_LEVEL_WARN, "ctrl.reload.skip",
                       "id=version reason=bad-version line=%d", line_no);
            }
            continue;
        }
        if (strncmp(line, "pid", 3) == 0 && (line[3] == ' ' || line[3] == '\t')) {
            char *endp = NULL;
            unsigned long v = strtoul(line + 4, &endp, 10);

            if (endp != NULL && *endp == '\0') {
                file_pid = v;
                saw_pid = 1;
            } else {
                skipped++;
                ss_log(SS_LEVEL_WARN, "ctrl.reload.skip",
                       "id=pid reason=bad-pid line=%d", line_no);
            }
            continue;
        }

        {
            char *fields[6];
            int nf = ss_ctrl_split_tabs(line, fields);
            int idx = -1;
            int kind = SS_CTRL_BOOL;
            double value = 0.0;
            long long updated = 0;
            const char *bad_id = (nf > 0 && fields[0][0] != '\0') ? fields[0] : "?";

            if (nf != 5) {
                skipped++;
                ss_log(SS_LEVEL_WARN, "ctrl.reload.skip",
                       "id=%s reason=bad-field-count line=%d", bad_id, line_no);
                continue;
            }
            idx = ss_ctrl_index_of(fields[0]);
            if (idx < 0) {
                skipped++;
                ss_log(SS_LEVEL_WARN, "ctrl.reload.skip",
                       "id=%s reason=unknown-id line=%d", bad_id, line_no);
                continue;
            }
            kind = s_ctrl_table[idx].kind;
            if (strcmp(fields[1], ss_ctrl_kind_name(kind)) != 0) {
                skipped++;
                ss_log(SS_LEVEL_WARN, "ctrl.reload.skip",
                       "id=%s reason=type-mismatch line=%d", fields[0], line_no);
                continue;
            }
            if (kind == SS_CTRL_BOOL) {
                if (!ss_ctrl_bool_text(fields[2], &value)) {
                    skipped++;
                    ss_log(SS_LEVEL_WARN, "ctrl.reload.skip",
                           "id=%s reason=bad-value line=%d", fields[0], line_no);
                    continue;
                }
            } else if (!ss_ctrl_num_text(fields[2], &value)) {
                skipped++;
                ss_log(SS_LEVEL_WARN, "ctrl.reload.skip",
                       "id=%s reason=bad-value line=%d", fields[0], line_no);
                continue;
            }
            {
                char *endp = NULL;
                long long v = (long long)strtoll(fields[3], &endp, 10);

                if (endp == NULL || endp == fields[3] || *endp != '\0') {
                    skipped++;
                    ss_log(SS_LEVEL_WARN, "ctrl.reload.skip",
                           "id=%s reason=bad-updated line=%d", fields[0], line_no);
                    continue;
                }
                updated = v;
            }
            if (initial) {
                s_ctrl_table[idx].value = value;
                s_ctrl_table[idx].updated_ms = updated;
                ss_strlcpy(s_ctrl_table[idx].by,
                           (fields[4][0] != '\0') ? fields[4] : "default",
                           sizeof(s_ctrl_table[idx].by));
            } else {
                /* 外部手改只改值/时间，不改 by（写入者身份保留在上一次显式写入）。 */
                if (s_ctrl_table[idx].value != value) {
                    changed++;
                }
                s_ctrl_table[idx].value = value;
                s_ctrl_table[idx].updated_ms = updated;
                if (s_ctrl_table[idx].by[0] == '\0' && fields[4][0] != '\0') {
                    ss_strlcpy(s_ctrl_table[idx].by, fields[4],
                               sizeof(s_ctrl_table[idx].by));
                }
            }
        }
    }
    free(data);
    s_ctrl_version = saw_version ? file_version : ((s_ctrl_version > 0) ? s_ctrl_version : 1);
    if (initial) {
        s_ctrl_writer_pid = saw_pid ? file_pid : ss_ctrl_pid();
    } else if (saw_pid) {
        s_ctrl_writer_pid = file_pid;
    }
    if (changed_out != NULL) {
        *changed_out = changed;
    }
    if (skipped_out != NULL) {
        *skipped_out = skipped;
    }
    return 0;
}

/* ---- 轮询 ---------------------------------------------------------------- */

static void ss_ctrl_poll_internal(int force)
{
    long long now = 0;
    long long mtime = 0;
    long long size = 0;
    int lock_mode = 0;

    if (!s_ctrl_started || s_ctrl_state_path[0] == '\0') {
        return;
    }
    now = ss_now_ms();
    if (!force && s_ctrl_last_check_ms > 0
        && (now - s_ctrl_last_check_ms) < (long long)g_ss_opts.ctrl_ms) {
        return;
    }
    s_ctrl_last_check_ms = now;

    lock_mode = ss_ctrl_lock();
    if (!ss_ctrl_stat_file(s_ctrl_state_path, &mtime, &size)) {
        if (!s_ctrl_missing_logged) {
            ss_log(SS_LEVEL_WARN, "ctrl.reload.skip",
                   "id=- reason=file-missing path=%s", s_ctrl_state_path);
            s_ctrl_missing_logged = 1;
        }
        s_ctrl_file_stat_ok = 0;
        ss_ctrl_unlock(lock_mode);
        return;
    }
    s_ctrl_missing_logged = 0;
    if (s_ctrl_file_stat_ok && mtime == s_ctrl_file_stamp_mtime
        && size == s_ctrl_file_stamp_size) {
        ss_ctrl_unlock(lock_mode);
        return;
    }
    {
        int changed = 0;
        int skipped = 0;
        int rc = ss_ctrl_load_locked(0, &changed, &skipped);

        if (rc == 0) {
            ss_ctrl_refresh_stat_locked();
            ss_log(SS_LEVEL_INFO, "ctrl.reload", "changed=%d skipped=%d count=%d",
                   changed, skipped, ss_ctrl_count());
        } else if (rc == 3) {
            /* 运行期读到非本进程写出的表：拒绝应用，但刷新 stamp，避免每 200ms 重读同一份旧表。 */
            ss_ctrl_refresh_stat_locked();
            ss_log(SS_LEVEL_WARN, "ctrl.stale",
                   "action=ignore-runtime selfPid=%lu path=%s",
                   ss_ctrl_pid(), s_ctrl_state_path);
        } else {
            ss_log(SS_LEVEL_WARN, "ctrl.reload", "changed=0 skipped=0 ok=0 reason=read-failed");
            s_ctrl_file_stat_ok = 0;
        }
    }
    ss_ctrl_unlock(lock_mode);
}

void ss_ctrl_poll(void)
{
    ss_ctrl_poll_internal(0);
}

void ss_ctrl_poll_now(void)
{
    ss_ctrl_poll_internal(1);
}

/* ---- 查询 ---------------------------------------------------------------- */

int ss_ctrl_index_of(const char *id)
{
    int i = 0;

    if (id == NULL || id[0] == '\0') {
        return -1;
    }
    for (i = 0; i < SS_CTRL_DEFAULT_COUNT && i < SS_CTRL_MAX_ENTRIES; i++) {
        if (strcmp(s_ctrl_table[i].id, id) == 0) {
            return i;
        }
    }
    return -1;
}

const ss_ctrl_entry *ss_ctrl_at(int index)
{
    if (index < 0 || index >= SS_CTRL_DEFAULT_COUNT || index >= SS_CTRL_MAX_ENTRIES) {
        return NULL;
    }
    return &s_ctrl_table[index];
}

const ss_ctrl_entry *ss_ctrl_find(const char *id)
{
    int idx = ss_ctrl_index_of(id);

    return (idx >= 0) ? &s_ctrl_table[idx] : NULL;
}

int ss_ctrl_ready(void)
{
    return (s_ctrl_started && SS_CTRL_DEFAULT_COUNT > 0) ? 1 : 0;
}

int ss_ctrl_count(void)
{
    return (s_ctrl_started && SS_CTRL_DEFAULT_COUNT > 0) ? SS_CTRL_DEFAULT_COUNT : 0;
}

int ss_ctrl_version(void)
{
    return (s_ctrl_version > 0) ? s_ctrl_version : 1;
}

unsigned long ss_ctrl_writer_pid(void)
{
    return (s_ctrl_writer_pid != 0) ? s_ctrl_writer_pid : ss_ctrl_pid();
}

const char *ss_ctrl_path(void)
{
    return s_ctrl_state_path;
}

int ss_ctrl_get_bool(const char *id)
{
    int idx = ss_ctrl_index_of(id);
    int value = 0;
    int lock_mode = 0;

    if (idx < 0) {
        return 0;
    }
    lock_mode = ss_ctrl_lock();
    value = (s_ctrl_table[idx].value != 0.0) ? 1 : 0;
    ss_ctrl_unlock(lock_mode);
    return value;
}

int ss_ctrl_budget_charge(const char *switch_id, int budget, int *used_out)
{
    int idx = ss_ctrl_index_of(switch_id);
    int used = 0;
    int lock_mode = 0;

    if (used_out != NULL) {
        *used_out = 0;
    }
    if (idx < 0) {
        /* 未知开关不参与预算（闸门用的都是默认表里的 id）。 */
        return 1;
    }
    lock_mode = ss_ctrl_lock();
    used = s_ctrl_budget_used[idx];
    if (budget <= 0 || used >= budget) {
        if (used_out != NULL) {
            *used_out = used;
        }
        ss_ctrl_unlock(lock_mode);
        return 0;
    }
    s_ctrl_budget_used[idx] = used + 1;
    if (used_out != NULL) {
        *used_out = used + 1;
    }
    ss_ctrl_unlock(lock_mode);
    return 1;
}

/* ---- 写入 ---------------------------------------------------------------- */

int ss_ctrl_set_text(const char *id, const char *value_text, const char *by,
                     char *reason, size_t reason_size)
{
    int idx = -1;
    int lock_mode = 0;
    double parsed = 0.0;
    ss_ctrl_entry old_entry;
    int rc = 0;

    if (reason != NULL && reason_size > 0) {
        reason[0] = '\0';
    }
    if (!s_ctrl_started) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "not-ready", reason_size);
        }
        return 0;
    }
    lock_mode = ss_ctrl_lock();
    idx = ss_ctrl_index_of(id);
    if (idx < 0) {
        ss_ctrl_unlock(lock_mode);
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "unknown-id", reason_size);
        }
        return 0;
    }
    if (s_ctrl_table[idx].kind == SS_CTRL_BOOL) {
        if (!ss_ctrl_bool_text(value_text, &parsed)) {
            ss_ctrl_unlock(lock_mode);
            if (reason != NULL && reason_size > 0) {
                ss_strlcpy(reason, "bad-value", reason_size);
            }
            return 0;
        }
    } else if (!ss_ctrl_num_text(value_text, &parsed)) {
        ss_ctrl_unlock(lock_mode);
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "bad-value", reason_size);
        }
        return 0;
    }
    old_entry = s_ctrl_table[idx];
    s_ctrl_table[idx].value = parsed;
    s_ctrl_table[idx].updated_ms = ss_now_ms();
    ss_strlcpy(s_ctrl_table[idx].by, (by != NULL && by[0] != '\0') ? by : "native",
               sizeof(s_ctrl_table[idx].by));
    rc = ss_ctrl_write_locked();
    if (rc != 0) {
        s_ctrl_table[idx] = old_entry;
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "write-failed", reason_size);
        }
        ss_ctrl_unlock(lock_mode);
        return 0;
    }
    ss_ctrl_unlock(lock_mode);
    return 1;
}

/* ---- 线程 / 生命周期 ----------------------------------------------------- */

static jthread ss_ctrl_new_thread_obj(JNIEnv *env)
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

static void ss_ctrl_sleep_ms(unsigned int ms)
{
    unsigned int left = ms;

    while (left > 0 && !g_ss.shutting_down) {
        unsigned int slice = (left > 100u) ? 100u : left;

        ss_sleep_ms(slice);
        left -= slice;
    }
}

static void JNICALL ss_ctrl_thread(jvmtiEnv *jvmti, JNIEnv *env, void *arg)
{
    (void)jvmti;
    (void)env;
    (void)arg;
    while (!g_ss.shutting_down) {
        ss_ctrl_poll();
        ss_ctrl_sleep_ms((unsigned int)((g_ss_opts.ctrl_ms > 0) ? g_ss_opts.ctrl_ms : 200));
    }
    ss_log(SS_LEVEL_INFO, "ctrl.thread.exit", "count=%d", ss_ctrl_count());
}

static int ss_ctrl_start_thread(jvmtiEnv *jvmti)
{
    JNIEnv *env = NULL;
    jthread thread = NULL;
    jvmtiError err = JVMTI_ERROR_NONE;

    if (g_ss.jvm == NULL) {
        ss_log(SS_LEVEL_WARN, "ctrl.thread", "ok=0 reason=noJvm");
        return -1;
    }
    if ((*g_ss.jvm)->GetEnv(g_ss.jvm, (void **)&env, JNI_VERSION_1_6) != JNI_OK
        || env == NULL) {
        ss_log(SS_LEVEL_WARN, "ctrl.thread", "ok=0 reason=noJniEnv");
        return -1;
    }
    thread = ss_ctrl_new_thread_obj(env);
    if (thread == NULL) {
        ss_log(SS_LEVEL_WARN, "ctrl.thread", "ok=0 reason=newThreadFailed");
        return -1;
    }
    err = (*jvmti)->RunAgentThread(jvmti, thread, &ss_ctrl_thread, NULL,
                                   JVMTI_THREAD_NORM_PRIORITY);
    if (err != JVMTI_ERROR_NONE) {
        ss_log(SS_LEVEL_WARN, "ctrl.thread", "ok=0 reason=runAgentThreadFailed err=%d",
               (int)err);
        return -1;
    }
    s_ctrl_thread_started = 1;
    ss_log(SS_LEVEL_INFO, "ctrl.thread", "ok=1 pollMs=%d", g_ss_opts.ctrl_ms);
    return 0;
}

int ss_ctrl_start(jvmtiEnv *jvmti)
{
    int lock_mode = 0;
    int rc = 0;

    if (s_ctrl_started) {
        return 0;
    }
    ss_ctrl_apply_defaults();
    s_ctrl_version = 1;
    s_ctrl_writer_pid = ss_ctrl_pid();
    s_ctrl_jvmti = jvmti;
    ss_strlcpy(s_ctrl_state_path, g_ss_opts.ctrl_path, sizeof(s_ctrl_state_path));
    s_ctrl_started = 1;

    if (jvmti != NULL) {
        jvmtiError err = (*jvmti)->CreateRawMonitor(jvmti, "starsword.ctrl", &s_ctrl_monitor);

        if (err != JVMTI_ERROR_NONE) {
            s_ctrl_lock_mode = 1;
            ss_log(SS_LEVEL_WARN, "ctrl.lock", "ok=0 action=degraded mode=spin err=%d",
                   (int)err);
        }
    } else {
        s_ctrl_lock_mode = 1;
        ss_log(SS_LEVEL_WARN, "ctrl.lock", "ok=0 action=degraded mode=spin reason=noJvmti");
    }

    ss_log(SS_LEVEL_INFO, "ctrl.start",
           "path=%s pollMs=%d budget=%d count=%d version=%d",
           (s_ctrl_state_path[0] != '\0') ? s_ctrl_state_path : "<empty>",
           g_ss_opts.ctrl_ms, g_ss_opts.ctrl_budget, SS_CTRL_DEFAULT_COUNT, 1);
    if (s_ctrl_state_path[0] == '\0') {
        ss_log(SS_LEVEL_INFO, "ctrl.disabled", "reason=emptyOption count=%d",
               SS_CTRL_DEFAULT_COUNT);
        (void)ss_ctrl_start_thread(jvmti);
        return 0;
    }

    lock_mode = ss_ctrl_lock();
    {
        long long mtime = 0;
        long long size = 0;

        if (ss_ctrl_stat_file(s_ctrl_state_path, &mtime, &size)) {
            int changed = 0;
            int skipped = 0;

            rc = ss_ctrl_load_locked(1, &changed, &skipped);
            if (rc == 2) {
                /* 旧进程的 pid：load 已把内存表重置为默认；这里把文件重写为本进程 pid。 */
                int wrote = ss_ctrl_write_locked();
                ss_log(SS_LEVEL_WARN, "ctrl.stale",
                       "action=reset-defaults selfPid=%lu write=%d path=%s",
                       ss_ctrl_pid(), wrote, s_ctrl_state_path);
                if (wrote == 0) {
                    ss_log(SS_LEVEL_INFO, "ctrl.init",
                           "created=1 count=%d version=%d skipped=0 reason=stale-pid-replaced path=%s",
                           ss_ctrl_count(), ss_ctrl_version(), s_ctrl_state_path);
                    rc = 0;
                } else {
                    ss_log(SS_LEVEL_WARN, "ctrl.init",
                           "created=0 ok=0 reason=stale-rewrite-failed path=%s",
                           s_ctrl_state_path);
                    s_ctrl_file_stat_ok = 0;
                }
            } else if (rc == 0) {
                ss_ctrl_refresh_stat_locked();
                ss_log(SS_LEVEL_INFO, "ctrl.init",
                       "created=0 count=%d version=%d skipped=%d path=%s",
                       ss_ctrl_count(), ss_ctrl_version(), skipped, s_ctrl_state_path);
            } else {
                ss_log(SS_LEVEL_WARN, "ctrl.init",
                       "created=0 ok=0 reason=read-failed path=%s", s_ctrl_state_path);
                s_ctrl_file_stat_ok = 0;
            }
        } else {
            rc = ss_ctrl_write_locked();
            if (rc == 0) {
                ss_log(SS_LEVEL_INFO, "ctrl.init",
                       "created=1 count=%d version=%d skipped=0 path=%s",
                       ss_ctrl_count(), ss_ctrl_version(), s_ctrl_state_path);
            } else {
                ss_log(SS_LEVEL_WARN, "ctrl.init",
                       "created=1 ok=0 reason=write-failed path=%s", s_ctrl_state_path);
            }
        }
    }
    ss_ctrl_unlock(lock_mode);

    (void)ss_ctrl_start_thread(jvmti);
    return 0;
}

void ss_ctrl_done(void)
{
    int i = 0;
    int used = 0;

    if (s_ctrl_done_logged) {
        return;
    }
    s_ctrl_done_logged = 1;
    for (i = 0; i < SS_CTRL_DEFAULT_COUNT && i < SS_CTRL_MAX_ENTRIES; i++) {
        used += s_ctrl_budget_used[i];
    }
    ss_log(SS_LEVEL_INFO, "ctrl.done",
           "count=%d version=%d threadStarted=%d budgetUsed=%d path=%s",
           ss_ctrl_count(), ss_ctrl_version(), s_ctrl_thread_started, used,
           (s_ctrl_state_path[0] != '\0') ? s_ctrl_state_path : "<empty>");
}
