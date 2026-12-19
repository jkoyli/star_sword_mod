/*
 * ss_nativecmd.c — nativecmd 文件式命令协议实现（B 段）
 *
 * 关键约束（对应 PROTOCOL.md §4.15 / 任务书）：
 *   - 只读 `<dir>/<seq>.cmd.tsv`，只写 `<dir>/<seq>.res.tsv`（先 .tmp 再 replace）；
 *   - 第一行必须是本进程 pid，否则整个文件不执行，只写失败结果 + nativecmd.skip；
 *   - 只处理启动基线之后的新 seq，历史文件不重放；
 *   - 每个类之间至少间隔 50ms（每命令最多 50 类），逐类隔离失败；
 *   - 轮询/执行在 RunAgentThread 后台线程，主循环不等待；
 *   - 任何 JNI/JVMTI 异常都清除并记日志，绝不让 JVM 崩溃。
 */
#include "ss_nativecmd.h"
#include "ss_check.h"
#include "ss_ctrl.h"
#include "ss_deepremove.h"
#include "ss_hollowgen.h"
#include "ss_jvmti.h"
#include "ss_log.h"
#include "ss_policy.h"
#include "ss_restore.h"
#include "ss_seatguard.h"
#include "ss_util.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#else
#include <dirent.h>
#include <sys/stat.h>
#include <unistd.h>
#endif

#define SS_NC_MAX_RESULT_BYTES (128u * 1024u)
#define SS_NC_MAX_LINE          SS_NATIVECMD_LINE_MAX

/* ---- 状态 ---------------------------------------------------------------- */

static volatile int s_started;
static volatile long long s_max_seq;
static long long s_last_class_ms;
static long long s_cmd_start_ms;
static int s_done_logged;

/* JNIEnv 获取（实现在文件后部；命令函数通过这两个声明使用）。 */
static JNIEnv *ss_nc_get_env(void);
static JNIEnv *ss_nc_get_env_real(void);

typedef struct ss_nc_result {
    long long seq;
    char cmd[32];
    int ok;
    int count;
    int done;
    int failed;
    char reason[96];
    long long ms;
    int has_stat;
    char stat[256];
    int class_count;
    char classes[SS_NATIVECMD_MAX_CLASSES][SS_MAX_CLASS_NAME + 256];
} ss_nc_result;

/* ---- 平台小工具 ---------------------------------------------------------- */

static unsigned long ss_nc_pid(void)
{
#ifdef _WIN32
    return (unsigned long)GetCurrentProcessId();
#else
    return (unsigned long)getpid();
#endif
}

static int ss_nc_dir_exists(const char *dir)
{
    if (dir == NULL || dir[0] == '\0') {
        return 0;
    }
#ifdef _WIN32
    {
        wchar_t wdir[SS_MAX_PATH * 2];
        DWORD attr = 0;

        if (MultiByteToWideChar(CP_UTF8, 0, dir, -1, wdir,
                                (int)(sizeof(wdir) / sizeof(wdir[0]))) <= 0) {
            return 0;
        }
        attr = GetFileAttributesW(wdir);
        return (attr != INVALID_FILE_ATTRIBUTES
                && (attr & FILE_ATTRIBUTE_DIRECTORY) != 0) ? 1 : 0;
    }
#else
    {
        struct stat st;

        return (stat(dir, &st) == 0 && S_ISDIR(st.st_mode)) ? 1 : 0;
    }
#endif
}

static void ss_nc_result_init(ss_nc_result *r, long long seq, const char *cmd)
{
    memset(r, 0, sizeof(*r));
    r->seq = seq;
    ss_strlcpy(r->cmd, (cmd != NULL && cmd[0] != '\0') ? cmd : "?", sizeof(r->cmd));
    r->ok = 0;
    r->count = 0;
    r->done = 0;
    r->failed = 0;
    r->reason[0] = '\0';
}

static void ss_nc_result_add_class(ss_nc_result *r, const char *dot, int ok,
                                   const char *reason, int bytes, int undo_available)
{
    char line[SS_MAX_CLASS_NAME + 256];

    if (r->class_count >= SS_NATIVECMD_MAX_CLASSES) {
        return;
    }
    if (bytes >= 0) {
        snprintf(line, sizeof(line), "class=%s\tok=%d\treason=%s\tbytes=%d\tundo=%s",
                 dot != NULL ? dot : "?", ok ? 1 : 0,
                 (reason != NULL && reason[0] != '\0') ? reason : "",
                 bytes, undo_available ? "available" : "unavailable");
    } else {
        snprintf(line, sizeof(line), "class=%s\tok=%d\treason=%s",
                 dot != NULL ? dot : "?", ok ? 1 : 0,
                 (reason != NULL && reason[0] != '\0') ? reason : "");
    }
    ss_strlcpy(r->classes[r->class_count], line, sizeof(r->classes[r->class_count]));
    r->class_count++;
}

/* ctrl.* 命令的原始结果行（snapshot / ctrl）；直接追加到结果文件的附加行区。 */
static void ss_nc_result_add_row(ss_nc_result *r, const char *row)
{
    if (r->class_count >= SS_NATIVECMD_MAX_CLASSES || row == NULL) {
        return;
    }
    ss_strlcpy(r->classes[r->class_count], row, sizeof(r->classes[r->class_count]));
    r->class_count++;
}

static void ss_nc_merge(ss_nc_result *dst, const ss_nc_result *src)
{
    int i = 0;

    if (dst->cmd[0] == '\0' || strcmp(dst->cmd, "?") == 0) {
        ss_strlcpy(dst->cmd, src->cmd, sizeof(dst->cmd));
    } else if (strcmp(dst->cmd, src->cmd) != 0) {
        ss_strlcpy(dst->cmd, "multi", sizeof(dst->cmd));
    }
    dst->ok = (dst->ok && src->ok) ? 1 : 0;
    dst->count += src->count;
    dst->done += src->done;
    dst->failed += src->failed;
    if (dst->reason[0] == '\0' && src->reason[0] != '\0') {
        ss_strlcpy(dst->reason, src->reason, sizeof(dst->reason));
    }
    if (src->has_stat) {
        dst->has_stat = 1;
        ss_strlcpy(dst->stat, src->stat, sizeof(dst->stat));
    }
    for (i = 0; i < src->class_count && dst->class_count < SS_NATIVECMD_MAX_CLASSES; i++) {
        ss_strlcpy(dst->classes[dst->class_count], src->classes[i],
                   sizeof(dst->classes[dst->class_count]));
        dst->class_count++;
    }
}

/* ---- 原子写结果 ---------------------------------------------------------- */

static int ss_nc_replace_file(const char *tmp, const char *dst)
{
#ifdef _WIN32
    wchar_t wtmp[SS_MAX_PATH * 2];
    wchar_t wdst[SS_MAX_PATH * 2];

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

static int ss_nc_write_result(const char *dir, const ss_nc_result *r)
{
    char path[SS_MAX_PATH];
    char tmp[SS_MAX_PATH];
    char name[64];
    char *buf = NULL;
    size_t cap = SS_NC_MAX_RESULT_BYTES;
    size_t used = 0;
    int i = 0;
    FILE *f = NULL;

    snprintf(name, sizeof(name), "%lld.res.tsv", r->seq);
    ss_path_join(path, sizeof(path), dir, name);
    snprintf(tmp, sizeof(tmp), "%s.tmp", path);

    buf = (char *)malloc(cap);
    if (buf == NULL) {
        return -1;
    }
    used += (size_t)snprintf(buf + used, cap - used,
                             "pid=%lu\nseq=%lld\ncmd=%s\nok=%d\ncount=%d\ndone=%d\nfailed=%d\n"
                             "reason=%s\nms=%lld\n",
                             ss_nc_pid(), r->seq, r->cmd, r->ok ? 1 : 0,
                             r->count, r->done, r->failed, r->reason, r->ms);
    for (i = 0; i < r->class_count && used < cap; i++) {
        used += (size_t)snprintf(buf + used, cap - used, "%s\n", r->classes[i]);
    }
    if (r->has_stat && used < cap) {
        used += (size_t)snprintf(buf + used, cap - used, "%s\n", r->stat);
    }
    if (used >= cap) {
        free(buf);
        return -2;
    }

    f = ss_fopen_utf8(tmp, "wb");
    if (f == NULL) {
        free(buf);
        return -3;
    }
    if (used > 0 && fwrite(buf, 1, used, f) != used) {
        fclose(f);
        (void)ss_remove_utf8(tmp);
        free(buf);
        return -4;
    }
    fflush(f);
    fclose(f);
    free(buf);

    if (ss_nc_replace_file(tmp, path) != 0) {
        ss_log(SS_LEVEL_WARN, "nativecmd.result.fail", "seq=%lld reason=replace-failed",
               r->seq);
        (void)ss_remove_utf8(tmp);
        return -5;
    }
    return 0;
}

/* ---- 目录扫描 ------------------------------------------------------------ */

static int ss_nc_name_is_cmd(const char *name, long long *out_seq)
{
    const char *suffix = ".cmd.tsv";
    size_t n = 0;
    size_t i = 0;
    long long v = 0;
    size_t suffix_len = strlen(suffix);

    if (name == NULL) {
        return 0;
    }
    n = strlen(name);
    if (n <= suffix_len || strcmp(name + n - suffix_len, suffix) != 0) {
        return 0;
    }
    for (i = 0; i < n - suffix_len; i++) {
        if (name[i] < '0' || name[i] > '9') {
            return 0;
        }
        if (v > (9223372036854775807LL - (name[i] - '0')) / 10) {
            return 0;
        }
        v = v * 10 + (name[i] - '0');
    }
    if (n - suffix_len == 0) {
        return 0;
    }
    if (out_seq != NULL) {
        *out_seq = v;
    }
    return 1;
}

static int ss_nc_seq_cmp(const void *a, const void *b)
{
    long long va = *(const long long *)a;
    long long vb = *(const long long *)b;

    if (va < vb) {
        return -1;
    }
    if (va > vb) {
        return 1;
    }
    return 0;
}

/*
 * 把 seq 放进容量 max_count 的序列数组：
 *   keep_largest=0（轮询）：保留 > min_seq 的**最小** N 个；
 *   keep_largest=1（基线）：保留**最大** N 个（scan_max_seq 用 N=1）。
 * 这样目录里累积超过数组容量（256）的历史文件时，基线仍取真正的最大 seq，
 * 不会因为只看到前 N 个文件而把旧命令当成新命令重放。
 */
static void ss_nc_keep_seq(long long seq, long long *seqs, int *n, int max_count,
                           int keep_largest)
{
    int i = 0;

    for (i = 0; i < *n; i++) {
        if (seqs[i] == seq) {
            return;
        }
    }
    if (*n < max_count) {
        seqs[(*n)++] = seq;
    } else if (keep_largest) {
        int min_i = 0;
        for (i = 1; i < *n; i++) {
            if (seqs[i] < seqs[min_i]) {
                min_i = i;
            }
        }
        if (seq < seqs[min_i]) {
            return;
        }
        seqs[min_i] = seq;
    } else {
        int max_i = 0;
        for (i = 1; i < *n; i++) {
            if (seqs[i] > seqs[max_i]) {
                max_i = i;
            }
        }
        if (seq > seqs[max_i]) {
            return;
        }
        seqs[max_i] = seq;
    }
    /* 插入排序：输出始终升序、去重 */
    for (i = 1; i < *n; i++) {
        long long v = seqs[i];
        int j = i - 1;
        while (j >= 0 && seqs[j] > v) {
            seqs[j + 1] = seqs[j];
            j--;
        }
        seqs[j + 1] = v;
    }
}

/* 扫描目录，收集 > min_seq 的序号（去重、升序、最多 max_count 个）。 */
static int ss_nc_list_new_seqs(const char *dir, long long min_seq,
                               long long *out, int max_count)
{
    long long seqs[256];
    int n = 0;
    int i = 0;
    int cap = max_count;

    if (dir == NULL || dir[0] == '\0' || out == NULL || max_count <= 0) {
        return 0;
    }
    if (cap > (int)(sizeof(seqs) / sizeof(seqs[0]))) {
        cap = (int)(sizeof(seqs) / sizeof(seqs[0]));
    }
#ifdef _WIN32
    {
        wchar_t wdir[SS_MAX_PATH * 2];
        wchar_t wpattern[SS_MAX_PATH * 2 + 16];
        WIN32_FIND_DATAW fd;
        HANDLE h = INVALID_HANDLE_VALUE;

        if (MultiByteToWideChar(CP_UTF8, 0, dir, -1, wdir,
                                (int)(sizeof(wdir) / sizeof(wdir[0]))) <= 0) {
            return 0;
        }
        _snwprintf(wpattern, sizeof(wpattern) / sizeof(wpattern[0]), L"%ls/*.cmd.tsv", wdir);
        h = FindFirstFileW(wpattern, &fd);
        if (h == INVALID_HANDLE_VALUE) {
            return 0;
        }
        do {
            char name[SS_MAX_PATH];
            long long seq = 0;

            if ((fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0) {
                continue;
            }
            if (WideCharToMultiByte(CP_UTF8, 0, fd.cFileName, -1, name,
                                    (int)sizeof(name), NULL, NULL) <= 0) {
                continue;
            }
            if (!ss_nc_name_is_cmd(name, &seq) || seq <= min_seq) {
                continue;
            }
            ss_nc_keep_seq(seq, seqs, &n, cap, min_seq < 0);
        } while (FindNextFileW(h, &fd));
        FindClose(h);
    }
#else
    {
        DIR *d = opendir(dir);
        struct dirent *ent = NULL;

        if (d == NULL) {
            return 0;
        }
        while ((ent = readdir(d)) != NULL) {
            long long seq = 0;
            char full[SS_MAX_PATH];
            struct stat st;

            if (!ss_nc_name_is_cmd(ent->d_name, &seq) || seq <= min_seq) {
                continue;
            }
            ss_path_join(full, sizeof(full), dir, ent->d_name);
            if (stat(full, &st) != 0 || !S_ISREG(st.st_mode)) {
                continue;
            }
            ss_nc_keep_seq(seq, seqs, &n, cap, min_seq < 0);
        }
        closedir(d);
    }
#endif

    qsort(seqs, (size_t)n, sizeof(seqs[0]), ss_nc_seq_cmp);
    for (i = 0; i < n; i++) {
        out[i] = seqs[i];
    }
    return n;
}

static long long ss_nc_scan_max_seq(const char *dir)
{
    long long seqs[1];
    int n = ss_nc_list_new_seqs(dir, -1, seqs, 1);

    return (n > 0) ? seqs[0] : 0;
}

/* ---- 命令实现 ------------------------------------------------------------ */

static int ss_nc_platform_class(const char *dot)
{
    static const char *const prefixes[] = {
        "java.", "javax.", "jdk.", "sun.", "com.sun.", "org.w3c.", "org.xml.",
        "org.omg.", "netscape."
    };
    size_t i = 0;

    if (dot == NULL) {
        return 1;
    }
    for (i = 0; i < sizeof(prefixes) / sizeof(prefixes[0]); i++) {
        if (ss_starts_with(dot, prefixes[i])) {
            return 1;
        }
    }
    /* holder 自身不允许被 hollow：否则 rereg 的静态字段/方法一起消失。 */
    if (ss_deepremove_spec_ok()) {
        /* 通过 rereg 失败路径也可以发现；这里不额外暴露 holder 名。 */
    }
    return 0;
}

static int ss_nc_parse_classes(const char *arg, char names[][SS_MAX_CLASS_NAME],
                               int max, char *reason, size_t reason_size)
{
    char buf[SS_NC_MAX_LINE];
    char *p = NULL;
    int n = 0;

    if (reason != NULL && reason_size > 0) {
        reason[0] = '\0';
    }
    if (arg == NULL || arg[0] == '\0') {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-classes", reason_size);
        }
        return 0;
    }
    ss_strlcpy(buf, arg, sizeof(buf));
    p = buf;
    while (p != NULL && *p != '\0') {
        char *comma = strchr(p, ',');
        char *item = NULL;

        if (comma != NULL) {
            *comma = '\0';
        }
        item = ss_trim(p);
        if (item[0] != '\0') {
            if (n >= max) {
                if (reason != NULL && reason_size > 0) {
                    ss_strlcpy(reason, "too-many-classes", reason_size);
                }
                return 0;
            }
            ss_strlcpy(names[n], item, SS_MAX_CLASS_NAME);
            n++;
        }
        if (comma == NULL) {
            break;
        }
        p = comma + 1;
    }
    if (n == 0) {
        if (reason != NULL && reason_size > 0) {
            ss_strlcpy(reason, "no-classes", reason_size);
        }
        return 0;
    }
    return n;
}

/*
 * D3 闸门：危险命令执行前的统一检查。
 *
 * 顺序：开关位（native 状态表）-> 每开关预算 -> 目标粗校验。
 *   - rereg/panic 安全例外：switch_id == NULL，不受开关与预算门控（panic 被锁死会让
 *     运行者失去最后一条恢复路径），但仍走同一函数的目标/PID 校验；
 *   - 目标校验只做"派发前"粗判（类清单可解析、uuid/kind 非空、rereg 的 holder 配置
 *     存在）；平台类 / modifiable / not-loaded 等逐类规则仍留在各命令实现里，保持 B 段
 *     的逐类失败隔离不变；
 *   - status / ctrl.* 永远不经过本函数。
 */
static int ss_nc_target_ok(const char *cmd, const char *arg1, const char *arg2,
                           char *reason, size_t reason_size)
{
    if (reason != NULL && reason_size > 0) {
        reason[0] = '\0';
    }
    if (strcmp(cmd, "hollow") == 0 || strcmp(cmd, "restore") == 0) {
        char names[SS_NATIVECMD_MAX_CLASSES][SS_MAX_CLASS_NAME];
        char parse_reason[64];

        parse_reason[0] = '\0';
        if (ss_nc_parse_classes(arg1, names, SS_NATIVECMD_MAX_CLASSES,
                                parse_reason, sizeof(parse_reason)) <= 0) {
            if (reason != NULL && reason_size > 0) {
                ss_strlcpy(reason, "bad-classes", reason_size);
            }
            return 0;
        }
        return 1;
    }
    if (strcmp(cmd, "deepremove") == 0) {
        if (arg1 == NULL || arg1[0] == '\0') {
            if (reason != NULL && reason_size > 0) {
                ss_strlcpy(reason, "no-target", reason_size);
            }
            return 0;
        }
        return 1;
    }
    if (strcmp(cmd, "swapcontainer") == 0) {
        if (arg1 == NULL || arg1[0] == '\0') {
            if (reason != NULL && reason_size > 0) {
                ss_strlcpy(reason, "no-target", reason_size);
            }
            return 0;
        }
        return 1;
    }
    if (strcmp(cmd, "rereg") == 0) {
        if (!ss_deepremove_spec_ok()) {
            if (reason != NULL && reason_size > 0) {
                ss_strlcpy(reason, "no-holder", reason_size);
            }
            return 0;
        }
        return 1;
    }
    /* panic 只依赖进程内缓存/可选 holder；不做额外目标前置判断，保证可执行。 */
    (void)arg2;
    return 1;
}

static int ss_nc_gate(long long seq, const char *cmd, const char *switch_id,
                      const char *arg1, const char *arg2, ss_nc_result *r)
{
    char target_reason[64];
    int used = 0;

    /* 让闸门读到磁盘上的最新状态（外部手改在命令前立即生效）。 */
    ss_ctrl_poll_now();

    if (switch_id != NULL) {
        if (!ss_ctrl_get_bool(switch_id)) {
            ss_nc_result_init(r, seq, cmd);
            r->ok = 0;
            ss_strlcpy(r->reason, "switch-off", sizeof(r->reason));
            ss_log(SS_LEVEL_WARN, "nativecmd.refuse",
                   "seq=%lld cmd=%s reason=switch-off switch=%s", seq, cmd, switch_id);
            return 0;
        }
        if (!ss_ctrl_budget_charge(switch_id, g_ss_opts.ctrl_budget, &used)) {
            ss_nc_result_init(r, seq, cmd);
            r->ok = 0;
            ss_strlcpy(r->reason, "budget", sizeof(r->reason));
            ss_log(SS_LEVEL_WARN, "nativecmd.refuse",
                   "seq=%lld cmd=%s reason=budget switch=%s used=%d",
                   seq, cmd, switch_id, used);
            return 0;
        }
    }

    target_reason[0] = '\0';
    if (!ss_nc_target_ok(cmd, arg1, arg2, target_reason, sizeof(target_reason))) {
        ss_nc_result_init(r, seq, cmd);
        r->ok = 0;
        ss_strlcpy(r->reason, "target", sizeof(r->reason));
        ss_log(SS_LEVEL_WARN, "nativecmd.refuse",
               "seq=%lld cmd=%s reason=target target=%s", seq, cmd,
               (target_reason[0] != '\0') ? target_reason : "invalid");
        return 0;
    }
    return 1;
}

static void ss_nc_wait_class_budget(void)
{
    long long now = ss_now_ms();
    long long delta = now - s_last_class_ms;

    if (s_last_class_ms > 0 && delta >= 0 && delta < SS_NATIVECMD_CLASS_INTERVAL_MS) {
        ss_sleep_ms((unsigned int)(SS_NATIVECMD_CLASS_INTERVAL_MS - delta));
    }
    s_last_class_ms = ss_now_ms();
}

static void ss_nc_exec_hollow(long long seq, const char *arg, ss_nc_result *r)
{
    char names[SS_NATIVECMD_MAX_CLASSES][SS_MAX_CLASS_NAME];
    char reason[64];
    int count = 0;
    int i = 0;

    ss_nc_result_init(r, seq, "hollow");
    s_cmd_start_ms = ss_now_ms();
    count = ss_nc_parse_classes(arg, names, SS_NATIVECMD_MAX_CLASSES, reason, sizeof(reason));
    if (count <= 0) {
        r->ok = 0;
        ss_strlcpy(r->reason, reason, sizeof(r->reason));
        ss_log(SS_LEVEL_WARN, "nativecmd.fail", "seq=%lld cmd=hollow reason=%s", seq, r->reason);
        return;
    }
    r->count = count;
    ss_log(SS_LEVEL_INFO, "nativecmd.begin", "seq=%lld cmd=hollow count=%d", seq, count);

    for (i = 0; i < count && !g_ss.shutting_down; i++) {
        char dot[SS_MAX_CLASS_NAME];
        char slash[SS_MAX_CLASS_NAME];
        jclass klass = NULL;
        jboolean modifiable = JNI_FALSE;
        unsigned char *hollow_bytes = NULL;
        size_t hollow_len = 0;
        int methods = 0;
        char gen_reason[64];
        jvmtiClassDefinition def;
        jvmtiError err;
        const char *fail = NULL;
        int undo = 0;

        ss_nc_wait_class_budget();
        ss_strlcpy(dot, names[i], sizeof(dot));
        if (strchr(dot, '/') != NULL || strchr(dot, ' ') != NULL || dot[0] == '\0') {
            ss_nc_result_add_class(r, dot, 0, "bad-name", -1, 0);
            r->failed++;
            if (r->reason[0] == '\0') {
                ss_strlcpy(r->reason, "bad-name", sizeof(r->reason));
            }
            continue;
        }
        if (ss_nc_platform_class(dot)) {
            ss_nc_result_add_class(r, dot, 0, "platform-class", -1, 0);
            r->failed++;
            if (r->reason[0] == '\0') {
                ss_strlcpy(r->reason, "platform-class", sizeof(r->reason));
            }
            ss_log(SS_LEVEL_INFO, "nativecmd.hollow",
                   "class=%s ok=0 methods=0 bytes=0 undo=unavailable reason=platform-class", dot);
            continue;
        }
        ss_dots_to_slashes(dot, slash, sizeof(slash));
        klass = ss_restore_find_loaded(g_ss.jvmti, slash);
        if (klass == NULL) {
            fail = "not-loaded";
        } else if ((*g_ss.jvmti)->IsModifiableClass(g_ss.jvmti, klass, &modifiable)
                   != JVMTI_ERROR_NONE || modifiable != JNI_TRUE) {
            fail = "unmodifiable";
        }

        if (fail == NULL && !ss_restore_has(slash)) {
            if (!ss_restore_begin_capture(g_ss.jvmti, ss_nc_get_env(), klass, slash)) {
                fail = "capture-unavailable";
            } else {
                jclass one = klass;

                err = ss_jv_retransform(g_ss.jvmti, 1, &one);
                ss_restore_end_capture(g_ss.jvmti, ss_nc_get_env());
                if (err != JVMTI_ERROR_NONE) {
                    fail = "retransform-failed";
                } else if (!ss_restore_has(slash)) {
                    fail = "capture-unavailable";
                }
            }
        }
        if (fail != NULL) {
            undo = ss_restore_has(slash);
            ss_nc_result_add_class(r, dot, 0, fail, -1, undo);
            r->failed++;
            if (r->reason[0] == '\0') {
                ss_strlcpy(r->reason, fail, sizeof(r->reason));
            }
            ss_log(SS_LEVEL_INFO, "nativecmd.hollow",
                   "class=%s ok=0 methods=0 bytes=0 undo=%s reason=%s",
                   dot, undo ? "available" : "unavailable", fail);
            continue;
        }

        gen_reason[0] = '\0';
        {
            const unsigned char *orig = ss_restore_bytes(slash, &hollow_len);

            if (orig == NULL || hollow_len == 0
                || !ss_hollowgen_generate(orig, hollow_len, &hollow_bytes, &hollow_len,
                                          &methods, gen_reason, sizeof(gen_reason))) {
                fail = "generate-failed";
            }
        }
        if (fail == NULL) {
            memset(&def, 0, sizeof(def));
            def.klass = klass;
            def.class_byte_count = (jint)hollow_len;
            def.class_bytes = hollow_bytes;
            err = ss_jv_redefine(g_ss.jvmti, 1, &def);
            if (err != JVMTI_ERROR_NONE) {
                fail = "redefine-failed";
            }
        }
        if (hollow_bytes != NULL) {
            free(hollow_bytes);
            hollow_bytes = NULL;
        }
        if (fail == NULL) {
            size_t orig_len = 0;

            r->done++;
            (void)ss_atomic_inc64(&g_ss.nativecmd_hollowed);
            undo = ss_restore_has(slash);
            (void)ss_restore_bytes(slash, &orig_len);
            ss_log(SS_LEVEL_INFO, "nativecmd.hollow",
                   "class=%s ok=1 methods=%d bytes=%ld undo=%s",
                   dot, methods, (long)orig_len,
                   undo ? "available" : "unavailable");
            ss_nc_result_add_class(r, dot, 1, "", (int)orig_len, undo);
        } else {
            r->failed++;
            undo = ss_restore_has(slash);
            if (r->reason[0] == '\0') {
                ss_strlcpy(r->reason, fail, sizeof(r->reason));
            }
            ss_log(SS_LEVEL_INFO, "nativecmd.hollow",
                   "class=%s ok=0 methods=0 bytes=0 undo=%s reason=%s",
                   dot, undo ? "available" : "unavailable", fail);
            ss_nc_result_add_class(r, dot, 0, fail, -1, undo);
        }
    }
    r->ok = (r->failed == 0 && r->done > 0) ? 1 : 0;
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=hollow ok=%d done=%d failed=%d ms=%lld",
           seq, r->ok, r->done, r->failed, ss_now_ms() - s_cmd_start_ms);
}

static void ss_nc_exec_restore(long long seq, const char *arg, ss_nc_result *r)
{
    char names[SS_NATIVECMD_MAX_CLASSES][SS_MAX_CLASS_NAME];
    char reason[64];
    int count = 0;
    int i = 0;

    ss_nc_result_init(r, seq, "restore");
    s_cmd_start_ms = ss_now_ms();
    count = ss_nc_parse_classes(arg, names, SS_NATIVECMD_MAX_CLASSES, reason, sizeof(reason));
    if (count <= 0) {
        r->ok = 0;
        ss_strlcpy(r->reason, reason, sizeof(r->reason));
        ss_log(SS_LEVEL_WARN, "nativecmd.fail", "seq=%lld cmd=restore reason=%s", seq, r->reason);
        return;
    }
    r->count = count;
    ss_log(SS_LEVEL_INFO, "nativecmd.begin", "seq=%lld cmd=restore count=%d", seq, count);
    for (i = 0; i < count && !g_ss.shutting_down; i++) {
        char slash[SS_MAX_CLASS_NAME];
        int bytes = 0;
        char one_reason[64];

        ss_nc_wait_class_budget();
        ss_dots_to_slashes(names[i], slash, sizeof(slash));
        one_reason[0] = '\0';
        if (ss_restore_apply_one(g_ss.jvmti, ss_nc_get_env(), slash, &bytes,
                                 one_reason, sizeof(one_reason))) {
            r->done++;
            (void)ss_atomic_inc64(&g_ss.nativecmd_restored);
            ss_nc_result_add_class(r, names[i], 1, "", bytes, 1);
        } else {
            r->failed++;
            if (r->reason[0] == '\0') {
                ss_strlcpy(r->reason, one_reason, sizeof(r->reason));
            }
            ss_nc_result_add_class(r, names[i], 0, one_reason, -1, 1);
        }
    }
    r->ok = (r->failed == 0 && r->done > 0) ? 1 : 0;
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=restore ok=%d done=%d failed=%d ms=%lld",
           seq, r->ok, r->done, r->failed, ss_now_ms() - s_cmd_start_ms);
}

static void ss_nc_exec_status(long long seq, ss_nc_result *r)
{
    ss_nc_result_init(r, seq, "status");
    s_cmd_start_ms = ss_now_ms();
    r->ok = 1;
    r->count = 0;
    r->done = 0;
    r->failed = 0;
    r->has_stat = 1;
    snprintf(r->stat, sizeof(r->stat), "stat\tcache=%d\thollow=%lld\tbudget=%d",
             ss_restore_count(), g_ss.nativecmd_hollowed,
             SS_NATIVECMD_CLASS_INTERVAL_MS);
    ss_log(SS_LEVEL_INFO, "nativecmd.begin", "seq=%lld cmd=status count=0", seq);
    r->ms = ss_now_ms() - s_cmd_start_ms;
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=status ok=1 done=0 failed=0 ms=%lld", seq, r->ms);
}

static void ss_nc_exec_policy_status(long long seq, ss_nc_result *r)
{
    char desc[256];

    ss_nc_result_init(r, seq, "policy.status");
    s_cmd_start_ms = ss_now_ms();
    r->ok = 1;
    r->count = 0;
    r->done = 0;
    r->failed = 0;
    r->has_stat = 1;
    (void)ss_policy_describe(desc, sizeof(desc));
    snprintf(r->stat, sizeof(r->stat), "stat\t%s", desc);
    ss_log(SS_LEVEL_INFO, "nativecmd.begin", "seq=%lld cmd=policy.status count=0", seq);
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=policy.status ok=1 done=0 failed=0 ms=%lld",
           seq, r->ms = ss_now_ms() - s_cmd_start_ms);
}

static void ss_nc_exec_seatguard_status(long long seq, ss_nc_result *r)
{
    char desc[256];

    ss_nc_result_init(r, seq, "seatguard.status");
    s_cmd_start_ms = ss_now_ms();
    r->ok = 1;
    r->count = 0;
    r->done = 0;
    r->failed = 0;
    r->has_stat = 1;
    (void)ss_seatguard_describe(desc, sizeof(desc));
    snprintf(r->stat, sizeof(r->stat), "stat\t%s", desc);
    ss_log(SS_LEVEL_INFO, "nativecmd.begin", "seq=%lld cmd=seatguard.status count=0", seq);
    r->ms = ss_now_ms() - s_cmd_start_ms;
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=seatguard.status ok=1 done=0 failed=0 ms=%lld", seq, r->ms);
}

static void ss_nc_exec_seatguard_readd(long long seq, ss_nc_result *r)
{
    char desc[256];
    int rc = 0;

    ss_nc_result_init(r, seq, "seatguard.readd");
    s_cmd_start_ms = ss_now_ms();
    r->count = 1;
    rc = ss_seatguard_readd_now();
    (void)ss_seatguard_describe(desc, sizeof(desc));
    r->has_stat = 1;
    snprintf(r->stat, sizeof(r->stat), "stat\tresult=%s\t%s",
             (rc > 0) ? "ok" : ((rc == 0) ? "fail" : "no-java"), desc);
    if (rc > 0) {
        r->ok = 1;
        r->done = 1;
    } else {
        r->ok = 0;
        r->failed = 1;
        ss_strlcpy(r->reason, (rc == 0) ? "readd-failed" : "no-java",
                   sizeof(r->reason));
        ss_log(SS_LEVEL_WARN, "nativecmd.fail",
               "seq=%lld cmd=seatguard.readd reason=%s", seq, r->reason);
    }
    r->ms = ss_now_ms() - s_cmd_start_ms;
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=seatguard.readd ok=%d done=%d failed=%d ms=%lld",
           seq, r->ok, r->done, r->failed, r->ms);
}

/* I2：watchdog 的 policy.reload / selfguard.restore 需要 native 触发 Java 侧动作。
 * 只调用我方静态无参入口；FindClass 失败时按已加载类兜底（模组类不在 app classpath）。 */
static jclass ss_nc_find_own_class(JNIEnv *env, const char *slash_name)
{
    jclass found;

    if (env == NULL || slash_name == NULL) {
        return NULL;
    }
    found = (*env)->FindClass(env, slash_name);
    if (found == NULL) {
        (void)(*env)->ExceptionClear(env);
        found = ss_restore_find_loaded(g_ss.jvmti, slash_name);
    }
    return found;
}

/* 返回 1=调用成功且 true，0=调用成功且 false，-1=Java 类/方法不可用，-2=调用抛异常。 */
static int ss_nc_call_static_bool(const char *slash_name, const char *method)
{
    JNIEnv *env = ss_nc_get_env();
    jclass klass;
    jmethodID id;
    jboolean value;

    if (env == NULL) {
        return -1;
    }
    klass = ss_nc_find_own_class(env, slash_name);
    if (klass == NULL) {
        return -1;
    }
    id = (*env)->GetStaticMethodID(env, klass, method, "()Z");
    if (id == NULL) {
        (void)(*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, klass);
        return -1;
    }
    value = (*env)->CallStaticBooleanMethod(env, klass, id);
    if ((*env)->ExceptionCheck(env)) {
        (void)(*env)->ExceptionClear(env);
        (*env)->DeleteLocalRef(env, klass);
        return -2;
    }
    (*env)->DeleteLocalRef(env, klass);
    return value ? 1 : 0;
}

/*
 * 运行期方法字节码指纹（只读）：每条 class 结果行带 digest=<64hex>。
 * 命令不经过危险命令闸门，不写类；仅用于 SelfGuard 的 GetBytecodes 完整性比较。
 */
static void ss_nc_exec_classdigest(long long seq, const char *arg, ss_nc_result *r)
{
    char names[SS_NATIVECMD_MAX_CLASSES][SS_MAX_CLASS_NAME];
    char parse_reason[64];
    char reason[64];
    int count;
    int i;

    ss_nc_result_init(r, seq, "classdigest");
    s_cmd_start_ms = ss_now_ms();
    parse_reason[0] = '\0';
    count = ss_nc_parse_classes(arg, names, SS_NATIVECMD_MAX_CLASSES,
                                parse_reason, sizeof(parse_reason));
    if (count <= 0) {
        r->ok = 0;
        r->count = 0;
        ss_strlcpy(r->reason, (parse_reason[0] != '\0') ? parse_reason : "bad-classes",
                   sizeof(r->reason));
        ss_log(SS_LEVEL_WARN, "nativecmd.fail",
               "seq=%lld cmd=classdigest reason=%s", seq, r->reason);
        r->ms = ss_now_ms() - s_cmd_start_ms;
        return;
    }

    r->count = count;
    ss_log(SS_LEVEL_INFO, "nativecmd.begin",
           "seq=%lld cmd=classdigest count=%d", seq, count);
    for (i = 0; i < count && !g_ss.shutting_down; i++) {
        char digest[SS_SHA256_HEX_SIZE];
        char row[SS_MAX_CLASS_NAME + 512];
        int methods = 0;
        int skipped = 0;

        reason[0] = '\0';
        if (ss_check_class_digest(names[i], digest, sizeof(digest),
                                  &methods, &skipped, reason, sizeof(reason))) {
            snprintf(row, sizeof(row),
                     "class=%s\tok=1\tdigest=%s\tmethods=%d\tskipped=%d",
                     names[i], digest, methods, skipped);
            ss_nc_result_add_row(r, row);
            r->done++;
            ss_log(SS_LEVEL_INFO, "nativecmd.classdigest",
                   "seq=%lld class=%s ok=1 methods=%d skipped=%d digest=%s",
                   seq, names[i], methods, skipped, digest);
        } else {
            snprintf(row, sizeof(row), "class=%s\tok=0\treason=%s",
                     names[i], (reason[0] != '\0') ? reason : "unknown");
            ss_nc_result_add_row(r, row);
            r->failed++;
            if (r->reason[0] == '\0') {
                ss_strlcpy(r->reason, (reason[0] != '\0') ? reason : "unknown",
                           sizeof(r->reason));
            }
            ss_log(SS_LEVEL_INFO, "nativecmd.classdigest",
                   "seq=%lld class=%s ok=0 reason=%s",
                   seq, names[i], (reason[0] != '\0') ? reason : "unknown");
        }
    }
    r->ok = (r->failed == 0) ? 1 : 0;
    r->ms = ss_now_ms() - s_cmd_start_ms;
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=classdigest ok=%d done=%d failed=%d ms=%lld",
           seq, r->ok, r->done, r->failed, r->ms);
}

static void ss_nc_exec_selfguard_restore(long long seq, ss_nc_result *r)
{
    int rc = ss_nc_call_static_bool(
            "cn/autoforged/star_sword_mod_1785589476/selfguard/GuardRuntime",
            "forceRestoreNow");

    ss_nc_result_init(r, seq, "selfguard.restore");
    s_cmd_start_ms = ss_now_ms();
    r->count = 1;
    r->has_stat = 1;
    snprintf(r->stat, sizeof(r->stat), "stat\tresult=%s\trestored=%d",
             (rc == 1) ? "ok" : ((rc == 0) ? "no-tamper" : "unavailable"),
             (rc == 1) ? 1 : 0);
    if (rc >= 0) {
        r->ok = 1;
        r->done = 1;
    } else {
        r->failed = 1;
        ss_strlcpy(r->reason, (rc == -2) ? "java-exception" : "no-java",
                   sizeof(r->reason));
        ss_log(SS_LEVEL_WARN, "nativecmd.fail",
               "seq=%lld cmd=selfguard.restore reason=%s", seq, r->reason);
    }
    r->ms = ss_now_ms() - s_cmd_start_ms;
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=selfguard.restore ok=%d done=%d failed=%d ms=%lld",
           seq, r->ok, r->done, r->failed, r->ms);
}

static void ss_nc_exec_policy_reload(long long seq, ss_nc_result *r)
{
    int rc = ss_nc_call_static_bool(
            "cn/autoforged/star_sword_mod_1785589476/policy/PolicyBootstrap",
            "reloadNow");

    ss_nc_result_init(r, seq, "policy.reload");
    s_cmd_start_ms = ss_now_ms();
    r->count = 1;
    r->has_stat = 1;
    snprintf(r->stat, sizeof(r->stat), "stat\tresult=%s",
             (rc == 1) ? "reloaded" : ((rc == 0) ? "runtime-absent" : "unavailable"));
    if (rc >= 0) {
        r->ok = 1;
        r->done = 1;
    } else {
        r->failed = 1;
        ss_strlcpy(r->reason, (rc == -2) ? "java-exception" : "no-java",
                   sizeof(r->reason));
        ss_log(SS_LEVEL_WARN, "nativecmd.fail",
               "seq=%lld cmd=policy.reload reason=%s", seq, r->reason);
    }
    r->ms = ss_now_ms() - s_cmd_start_ms;
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=policy.reload ok=%d done=%d failed=%d ms=%lld",
           seq, r->ok, r->done, r->failed, r->ms);
}


static void ss_nc_exec_deepremove(long long seq, const char *uuid, const char *mode,
                                  ss_nc_result *r)
{
    int done = 0;
    int failed = 0;
    char reason[64];

    ss_nc_result_init(r, seq, "deepremove");
    s_cmd_start_ms = ss_now_ms();
    r->count = 1;
    reason[0] = '\0';
    ss_log(SS_LEVEL_INFO, "nativecmd.begin", "seq=%lld cmd=deepremove count=1", seq);
    if (ss_deepremove_execute(g_ss.jvmti, ss_nc_get_env(), uuid, mode,
                              &done, &failed, reason, sizeof(reason))) {
        r->ok = 1;
    } else {
        r->ok = 0;
        ss_strlcpy(r->reason, reason, sizeof(r->reason));
        ss_log(SS_LEVEL_WARN, "nativecmd.fail", "seq=%lld cmd=deepremove reason=%s",
               seq, r->reason);
    }
    r->done = done;
    r->failed = failed;
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=deepremove ok=%d done=%d failed=%d ms=%lld",
           seq, r->ok, r->done, r->failed, ss_now_ms() - s_cmd_start_ms);
}

static void ss_nc_exec_swapcontainer(long long seq, const char *kind, ss_nc_result *r)
{
    int done = 0;
    int failed = 0;
    char reason[64];

    ss_nc_result_init(r, seq, "swapcontainer");
    s_cmd_start_ms = ss_now_ms();
    r->count = 1;
    reason[0] = '\0';
    ss_log(SS_LEVEL_INFO, "nativecmd.begin", "seq=%lld cmd=swapcontainer count=1", seq);
    if (ss_swapcontainer_execute(g_ss.jvmti, ss_nc_get_env(), kind,
                                 &done, &failed, reason, sizeof(reason))) {
        r->ok = 1;
    } else {
        r->ok = 0;
        ss_strlcpy(r->reason, reason, sizeof(r->reason));
        ss_log(SS_LEVEL_WARN, "nativecmd.fail", "seq=%lld cmd=swapcontainer reason=%s",
               seq, r->reason);
    }
    r->done = done;
    r->failed = failed;
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=swapcontainer ok=%d done=%d failed=%d ms=%lld",
           seq, r->ok, r->done, r->failed, ss_now_ms() - s_cmd_start_ms);
}

static void ss_nc_exec_rereg(long long seq, ss_nc_result *r)
{
    int got = -1;
    int expected = -1;
    char action[32];
    char reason[64];
    int ok = 0;

    ss_nc_result_init(r, seq, "rereg");
    s_cmd_start_ms = ss_now_ms();
    r->count = 1;
    action[0] = '\0';
    reason[0] = '\0';
    ss_log(SS_LEVEL_INFO, "nativecmd.begin", "seq=%lld cmd=rereg count=1", seq);
    ok = ss_rereg_once(g_ss.jvmti, ss_nc_get_env(), 0, &got, &expected,
                       action, sizeof(action), reason, sizeof(reason));
    r->ok = ok;
    r->done = ok;
    r->failed = ok ? 0 : 1;
    if (!ok) {
        ss_strlcpy(r->reason, reason, sizeof(r->reason));
        ss_log(SS_LEVEL_WARN, "nativecmd.fail", "seq=%lld cmd=rereg reason=%s",
               seq, r->reason);
    }
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=rereg ok=%d done=%d failed=%d ms=%lld",
           seq, r->ok, r->done, r->failed, ss_now_ms() - s_cmd_start_ms);
}

static void ss_nc_exec_panic(long long seq, ss_nc_result *r)
{
    int restored = 0;
    int restore_failed = 0;
    int rereg_ok = 0;
    int panic_rc = 0;
    int got = -1;
    int expected = -1;
    char action[32];
    char reason[64];

    ss_nc_result_init(r, seq, "panic");
    s_cmd_start_ms = ss_now_ms();
    ss_log(SS_LEVEL_INFO, "nativecmd.begin", "seq=%lld cmd=panic count=0", seq);
    ss_restore_apply_all(g_ss.jvmti, ss_nc_get_env(), &restored, &restore_failed);
    action[0] = '\0';
    reason[0] = '\0';
    rereg_ok = ss_rereg_once(g_ss.jvmti, ss_nc_get_env(), 1, &got, &expected,
                             action, sizeof(action), reason, sizeof(reason));
    panic_rc = ss_holder_call_panic(g_ss.jvmti, ss_nc_get_env());
    r->count = 2 + ((panic_rc > 0) ? 1 : 0);
    r->done = restored + (rereg_ok ? 1 : 0) + ((panic_rc > 0) ? 1 : 0);
    r->failed = restore_failed + (rereg_ok ? 0 : 1) + ((panic_rc < 0) ? 1 : 0);
    r->ok = (r->failed == 0) ? 1 : 0;
    if (!r->ok) {
        if (restore_failed > 0) {
            ss_strlcpy(r->reason, "restore-failed", sizeof(r->reason));
        } else if (!rereg_ok) {
            ss_strlcpy(r->reason, (reason[0] != '\0') ? reason : "rereg-failed",
                       sizeof(r->reason));
        } else {
            ss_strlcpy(r->reason, "panic-failed", sizeof(r->reason));
        }
        ss_log(SS_LEVEL_WARN, "nativecmd.fail", "seq=%lld cmd=panic reason=%s",
               seq, r->reason);
    }
    ss_log(SS_LEVEL_INFO, "nativecmd.panic", "ok=%d restore=%d restoreFailed=%d rereg=%d panic=%d",
           r->ok, restored, restore_failed, rereg_ok, panic_rc);
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=panic ok=%d done=%d failed=%d ms=%lld",
           seq, r->ok, r->done, r->failed, ss_now_ms() - s_cmd_start_ms);
}

/* ---- ctrl.* 控制面命令（D 段） ------------------------------------------- */

static void ss_nc_ctrl_row(const ss_ctrl_entry *entry, char *out, size_t out_size)
{
    char value[64];

    ss_ctrl_format_value(entry, value, sizeof(value));
    snprintf(out, out_size, "ctrl\t%s\t%s\t%s\t%lld\t%s",
             entry->id, ss_ctrl_kind_name(entry->kind), value, entry->updated_ms,
             (entry->by[0] != '\0') ? entry->by : "native");
}

static void ss_nc_exec_ctrl_dump(long long seq, ss_nc_result *r)
{
    char row[SS_MAX_CLASS_NAME];
    char snap[SS_MAX_CLASS_NAME];
    int count = 0;
    int i = 0;

    ss_ctrl_poll_now();
    ss_nc_result_init(r, seq, "ctrl.dump");
    s_cmd_start_ms = ss_now_ms();
    count = ss_ctrl_count();
    r->ok = 1;
    r->count = count;
    r->done = 0;
    r->failed = 0;
    snprintf(snap, sizeof(snap), "snapshot\t%d\t%lu\t%d\t%lld",
             ss_ctrl_version(), ss_ctrl_writer_pid(), count, ss_now_ms());
    ss_nc_result_add_row(r, snap);
    for (i = 0; i < count; i++) {
        const ss_ctrl_entry *entry = ss_ctrl_at(i);

        if (entry == NULL) {
            continue;
        }
        ss_nc_ctrl_row(entry, row, sizeof(row));
        ss_nc_result_add_row(r, row);
    }
    ss_log(SS_LEVEL_INFO, "ctrl.dump", "count=%d version=%d pid=%lu",
           count, ss_ctrl_version(), ss_ctrl_writer_pid());
    r->ms = ss_now_ms() - s_cmd_start_ms;
    ss_log(SS_LEVEL_INFO, "nativecmd.done",
           "seq=%lld cmd=ctrl.dump ok=1 done=0 failed=0 ms=%lld", seq, r->ms);
}

static void ss_nc_exec_ctrl_get(long long seq, const char *id, ss_nc_result *r)
{
    const ss_ctrl_entry *entry = NULL;
    char row[SS_MAX_CLASS_NAME];

    ss_ctrl_poll_now();
    ss_nc_result_init(r, seq, "ctrl.get");
    s_cmd_start_ms = ss_now_ms();
    entry = ss_ctrl_find(id);
    if (entry == NULL) {
        r->ok = 0;
        ss_strlcpy(r->reason, "unknown-id", sizeof(r->reason));
        ss_log(SS_LEVEL_WARN, "ctrl.get", "id=%s ok=0 reason=unknown-id",
               (id != NULL && id[0] != '\0') ? id : "?");
        return;
    }
    r->ok = 1;
    r->count = 1;
    ss_nc_ctrl_row(entry, row, sizeof(row));
    ss_nc_result_add_row(r, row);
    ss_log(SS_LEVEL_INFO, "ctrl.get", "id=%s ok=1", entry->id);
}

static void ss_nc_exec_ctrl_set(long long seq, const char *id, const char *value_text,
                                ss_nc_result *r)
{
    const ss_ctrl_entry *entry = NULL;
    char reason[64];
    char old_value[64];
    char row[SS_MAX_CLASS_NAME];

    ss_ctrl_poll_now();
    ss_nc_result_init(r, seq, "ctrl.set");
    s_cmd_start_ms = ss_now_ms();
    reason[0] = '\0';
    old_value[0] = '\0';
    entry = ss_ctrl_find(id);
    if (entry != NULL) {
        ss_ctrl_format_value(entry, old_value, sizeof(old_value));
    }
    if (!ss_ctrl_set_text(id, value_text, "java", reason, sizeof(reason))) {
        r->ok = 0;
        ss_strlcpy(r->reason, reason, sizeof(r->reason));
        ss_log(SS_LEVEL_WARN, "ctrl.set", "id=%s ok=0 reason=%s",
               (id != NULL && id[0] != '\0') ? id : "?", r->reason);
        return;
    }
    r->ok = 1;
    r->count = 1;
    r->done = 1;
    entry = ss_ctrl_find(id);
    if (entry != NULL) {
        char new_value[64];

        ss_ctrl_format_value(entry, new_value, sizeof(new_value));
        ss_nc_ctrl_row(entry, row, sizeof(row));
        ss_nc_result_add_row(r, row);
        ss_log(SS_LEVEL_INFO, "ctrl.set", "id=%s old=%s new=%s by=java",
               entry->id, old_value, new_value);
    }
}

/* ---- 单文件解析/执行 ----------------------------------------------------- */

static int ss_nc_file_regular(const char *path)
{
#ifdef _WIN32
    wchar_t wpath[SS_MAX_PATH * 2];
    DWORD attr = 0;

    if (MultiByteToWideChar(CP_UTF8, 0, path, -1, wpath,
                            (int)(sizeof(wpath) / sizeof(wpath[0]))) <= 0) {
        return 0;
    }
    attr = GetFileAttributesW(wpath);
    return (attr != INVALID_FILE_ATTRIBUTES
            && (attr & FILE_ATTRIBUTE_DIRECTORY) == 0) ? 1 : 0;
#else
    struct stat st;

    return (stat(path, &st) == 0 && S_ISREG(st.st_mode)) ? 1 : 0;
#endif
}

static void ss_nc_process_file(jvmtiEnv *jvmti, const char *dir, long long seq)
{
    char name[64];
    char path[SS_MAX_PATH];
    unsigned char *data = NULL;
    size_t len = 0;
    char err[128];
    ss_nc_result result;
    long long start_ms = ss_now_ms();
    char *p = NULL;
    char *line_end = NULL;
    int line_no = 0;
    int have_cmd = 0;
    int pid_ok = 0;

    (void)jvmti;
    snprintf(name, sizeof(name), "%lld.cmd.tsv", seq);
    ss_path_join(path, sizeof(path), dir, name);
    ss_nc_result_init(&result, seq, "?");
    result.cmd[0] = '\0';

    if (!ss_nc_file_regular(path)) {
        ss_strlcpy(result.reason, "bad-file", sizeof(result.reason));
        ss_log(SS_LEVEL_WARN, "nativecmd.skip", "seq=%lld reason=bad-file", seq);
        result.ms = ss_now_ms() - start_ms;
        (void)ss_nc_write_result(dir, &result);
        return;
    }
    err[0] = '\0';
    if (ss_read_file_all(path, SS_NATIVECMD_MAX_FILE, &data, &len, err, sizeof(err)) != 0) {
        ss_strlcpy(result.reason, "bad-file", sizeof(result.reason));
        ss_log(SS_LEVEL_WARN, "nativecmd.skip", "seq=%lld reason=bad-file", seq);
        result.ms = ss_now_ms() - start_ms;
        (void)ss_nc_write_result(dir, &result);
        return;
    }

    p = (char *)data;
    while (p != NULL && *p != '\0') {
        char *line = p;
        char *fields[4];
        int field_count = 0;
        char *cursor = NULL;

        line_end = strchr(p, '\n');
        if (line_end != NULL) {
            *line_end = '\0';
            p = line_end + 1;
        } else {
            p = NULL;
        }
        /* 去掉行尾 CR */
        {
            size_t n = strlen(line);

            while (n > 0 && (line[n - 1] == '\r' || line[n - 1] == ' ' || line[n - 1] == '\t')) {
                line[--n] = '\0';
            }
        }
        if (line[0] == '\0' || line[0] == '#') {
            continue;
        }
        line_no++;
        if (line_no == 1) {
            if (strncmp(line, "pid=", 4) != 0) {
                ss_strlcpy(result.reason, "no-pid", sizeof(result.reason));
                ss_log(SS_LEVEL_WARN, "nativecmd.skip", "seq=%lld reason=no-pid", seq);
                goto finish;
            }
            {
                char *endp = NULL;
                unsigned long file_pid = strtoul(line + 4, &endp, 10);

                if (endp == line + 4 || (endp != NULL && *endp != '\0')
                    || file_pid != ss_nc_pid()) {
                    ss_strlcpy(result.reason, "pid-mismatch", sizeof(result.reason));
                    ss_log(SS_LEVEL_WARN, "nativecmd.skip",
                           "seq=%lld reason=pid-mismatch", seq);
                    goto finish;
                }
            }
            pid_ok = 1;
            continue;
        }

        fields[0] = line;
        cursor = strchr(line, '\t');
        if (cursor != NULL) {
            *cursor = '\0';
            fields[1] = cursor + 1;
            ++field_count;
            cursor = strchr(fields[1], '\t');
            if (cursor != NULL) {
                *cursor = '\0';
                fields[2] = cursor + 1;
                ++field_count;
                cursor = strchr(fields[2], '\t');
                if (cursor != NULL) {
                    *cursor = '\0';
                    fields[3] = cursor + 1;
                    ++field_count;
                }
            }
        }
        if (field_count > 2) {
            if (have_cmd) {
                result.failed++;
                if (result.reason[0] == '\0') {
                    ss_strlcpy(result.reason, "bad-line", sizeof(result.reason));
                }
            } else {
                result.ok = 0;
                ss_strlcpy(result.reason, "bad-line", sizeof(result.reason));
            }
            continue;
        }

        {
            ss_nc_result sub;
            const char *cmd = ss_trim(fields[0]);
            const char *arg1 = (field_count >= 1) ? ss_trim(fields[1]) : NULL;
            const char *arg2 = (field_count >= 2) ? ss_trim(fields[2]) : NULL;

            if (strcmp(cmd, "hollow") == 0) {
                if (ss_nc_gate(seq, cmd, "attack_dispatch_hollow", arg1, arg2, &sub)) {
                    ss_nc_exec_hollow(seq, arg1, &sub);
                }
            } else if (strcmp(cmd, "restore") == 0) {
                if (ss_nc_gate(seq, cmd, "attack_dispatch_hollow", arg1, arg2, &sub)) {
                    ss_nc_exec_restore(seq, arg1, &sub);
                }
            } else if (strcmp(cmd, "deepremove") == 0) {
                if (ss_nc_gate(seq, cmd, "attack_remove_including_players",
                               arg1, arg2, &sub)) {
                    ss_nc_exec_deepremove(seq, arg1, arg2, &sub);
                }
            } else if (strcmp(cmd, "swapcontainer") == 0) {
                if (ss_nc_gate(seq, cmd, "attack_dispatch_swapcontainer",
                               arg1, arg2, &sub)) {
                    ss_nc_exec_swapcontainer(seq, arg1, &sub);
                }
            } else if (strcmp(cmd, "rereg") == 0) {
                /* 安全例外：不受开关/预算门控，但仍做目标校验。 */
                if (ss_nc_gate(seq, cmd, NULL, arg1, arg2, &sub)) {
                    ss_nc_exec_rereg(seq, &sub);
                }
            } else if (strcmp(cmd, "status") == 0) {
                ss_nc_exec_status(seq, &sub);
            } else if (strcmp(cmd, "policy.status") == 0) {
                ss_nc_exec_policy_status(seq, &sub);
            } else if (strcmp(cmd, "seatguard.status") == 0) {
                ss_nc_exec_seatguard_status(seq, &sub);
            } else if (strcmp(cmd, "seatguard.readd") == 0) {
                ss_nc_exec_seatguard_readd(seq, &sub);
            } else if (strcmp(cmd, "selfguard.restore") == 0) {
                ss_nc_exec_selfguard_restore(seq, &sub);
            } else if (strcmp(cmd, "classdigest") == 0) {
                ss_nc_exec_classdigest(seq, arg1, &sub);
            } else if (strcmp(cmd, "policy.reload") == 0) {
                ss_nc_exec_policy_reload(seq, &sub);
            } else if (strcmp(cmd, "panic") == 0) {
                /* 安全例外：panic 永远不被开关/预算锁死（否则失去最后恢复路径）。 */
                if (ss_nc_gate(seq, cmd, NULL, arg1, arg2, &sub)) {
                    ss_nc_exec_panic(seq, &sub);
                }
            } else if (strcmp(cmd, "ctrl.dump") == 0) {
                ss_nc_exec_ctrl_dump(seq, &sub);
            } else if (strcmp(cmd, "ctrl.get") == 0) {
                ss_nc_exec_ctrl_get(seq, arg1, &sub);
            } else if (strcmp(cmd, "ctrl.set") == 0) {
                ss_nc_exec_ctrl_set(seq, arg1, arg2, &sub);
            } else {
                ss_nc_result_init(&sub, seq, cmd);
                sub.ok = 0;
                ss_strlcpy(sub.reason, "unknown-command", sizeof(sub.reason));
                ss_log(SS_LEVEL_WARN, "nativecmd.fail",
                       "seq=%lld cmd=%s reason=unknown-command", seq, cmd);
            }
            sub.ms = ss_now_ms() - start_ms;
            if (!have_cmd) {
                result.ok = 1; /* 第一段用 sub 覆盖 */
                result.count = 0;
                result.done = 0;
                result.failed = 0;
                result.reason[0] = '\0';
                have_cmd = 1;
                ss_strlcpy(result.cmd, sub.cmd, sizeof(result.cmd));
            }
            ss_nc_merge(&result, &sub);
            /* 单命令文件保持 cmd 精确；多命令 merge 会把 cmd 改成 multi */
            if (have_cmd && result.cmd[0] == '\0') {
                ss_strlcpy(result.cmd, sub.cmd, sizeof(result.cmd));
            }
        }
    }

finish:
    if (!pid_ok) {
        if (result.reason[0] == '\0') {
            ss_strlcpy(result.reason, "no-pid", sizeof(result.reason));
        }
        result.ok = 0;
    }
    if (pid_ok && !have_cmd && result.reason[0] == '\0') {
        ss_strlcpy(result.reason, "no-command", sizeof(result.reason));
    }
    if (result.cmd[0] == '\0') {
        ss_strlcpy(result.cmd, "?", sizeof(result.cmd));
    }
    result.ms = ss_now_ms() - start_ms;
    (void)ss_atomic_inc64(&g_ss.nativecmd_commands);
    (void)ss_nc_write_result(dir, &result);
    free(data);
}

/* ---- 轮询线程 / rereg 自检线程 ------------------------------------------- */

static JNIEnv *ss_nc_get_env_real(void)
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

/* 供上面的命令函数使用（声明顺序无关；实现放在文件后部也可以，这里是前向包装） */

static void ss_nc_sleep_check(unsigned int ms)
{
    unsigned int slept = 0;

    while (slept < ms && !g_ss.shutting_down) {
        unsigned int slice = (ms - slept > 100u) ? 100u : (ms - slept);

        ss_sleep_ms(slice);
        slept += slice;
    }
}

static void ss_nc_poll_once(jvmtiEnv *jvmti)
{
    long long seqs[SS_NATIVECMD_SEQ_PER_POLL];
    int n = 0;
    int i = 0;

    n = ss_nc_list_new_seqs(g_ss_opts.nativecmd_dir, s_max_seq, seqs,
                            SS_NATIVECMD_SEQ_PER_POLL);
    for (i = 0; i < n && !g_ss.shutting_down; i++) {
        ss_nc_process_file(jvmti, g_ss_opts.nativecmd_dir, seqs[i]);
        if (seqs[i] > s_max_seq) {
            s_max_seq = seqs[i];
        }
    }
}

static jthread ss_nc_new_thread_obj(JNIEnv *env)
{
    jclass thread_class = NULL;
    jmethodID ctor = NULL;
    jthread thread = NULL;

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

static void JNICALL ss_nc_thread(jvmtiEnv *jvmti, JNIEnv *env, void *arg)
{
    (void)env;
    (void)arg;
    while (!g_ss.shutting_down) {
        ss_nc_poll_once(jvmti);
        ss_nc_sleep_check((unsigned int)g_ss_opts.nativecmd_ms);
    }
    ss_log(SS_LEVEL_INFO, "nativecmd.thread.exit", "commands=%lld",
           g_ss.nativecmd_commands);
}

static void JNICALL ss_nc_rereg_thread(jvmtiEnv *jvmti, JNIEnv *env, void *arg)
{
    (void)env;
    (void)arg;
    while (!g_ss.shutting_down) {
        JNIEnv *jni = ss_nc_get_env();

        if (jni != NULL) {
            int got = -1;
            int expected = -1;
            char action[32];
            char reason[64];

            action[0] = '\0';
            reason[0] = '\0';
            (void)ss_rereg_once(jvmti, jni, 1, &got, &expected,
                                action, sizeof(action), reason, sizeof(reason));
        }
        ss_nc_sleep_check(2000);
    }
}

/* ---- 启动 / 收尾 --------------------------------------------------------- */

int ss_nativecmd_enabled(void)
{
    return s_started;
}

int ss_nativecmd_start(jvmtiEnv *jvmti)
{
    JNIEnv *env = NULL;
    jthread t1 = NULL;
    jthread t2 = NULL;

    if (g_ss_opts.nativecmd_dir[0] == '\0') {
        ss_log(SS_LEVEL_INFO, "nativecmd.disabled", "reason=emptyOption");
        return -1;
    }
    if (!ss_nc_dir_exists(g_ss_opts.nativecmd_dir)) {
        ss_log(SS_LEVEL_INFO, "nativecmd.disabled", "reason=dirMissing dir=%s",
               g_ss_opts.nativecmd_dir);
        return -1;
    }
    if (!ss_deepremove_init(g_ss_opts.nativecmd_spec)) {
        ss_log(SS_LEVEL_WARN, "nativecmd.spec", "ok=0 spec=%s",
               g_ss_opts.nativecmd_spec);
    } else {
        ss_log(SS_LEVEL_INFO, "nativecmd.spec", "ok=1 spec=%s",
               g_ss_opts.nativecmd_spec);
    }

    s_max_seq = ss_nc_scan_max_seq(g_ss_opts.nativecmd_dir);
    s_last_class_ms = 0;
    ss_log(SS_LEVEL_INFO, "nativecmd.start",
           "dir=%s intervalMs=%d baselineSeq=%lld maxClasses=%d classIntervalMs=%d",
           g_ss_opts.nativecmd_dir, g_ss_opts.nativecmd_ms, s_max_seq,
           SS_NATIVECMD_MAX_CLASSES, SS_NATIVECMD_CLASS_INTERVAL_MS);

    env = ss_nc_get_env();
    if (env == NULL) {
        ss_log(SS_LEVEL_WARN, "nativecmd.disabled", "reason=noJniEnv");
        return -1;
    }
    t1 = ss_nc_new_thread_obj(env);
    if (t1 == NULL
        || (*jvmti)->RunAgentThread(jvmti, t1, &ss_nc_thread, NULL,
                                    JVMTI_THREAD_NORM_PRIORITY) != JVMTI_ERROR_NONE) {
        ss_log(SS_LEVEL_WARN, "nativecmd.disabled", "reason=runAgentThreadFailed");
        return -1;
    }
    g_ss.nativecmd_thread_started = 1;

    if (ss_deepremove_spec_ok()) {
        t2 = ss_nc_new_thread_obj(env);
        if (t2 != NULL
            && (*jvmti)->RunAgentThread(jvmti, t2, &ss_nc_rereg_thread, NULL,
                                        JVMTI_THREAD_NORM_PRIORITY) == JVMTI_ERROR_NONE) {
            g_ss.nativecmd_rereg_thread_started = 1;
        } else {
            ss_log(SS_LEVEL_WARN, "nativecmd.rereg.monitor",
                   "ok=0 reason=runAgentThreadFailed");
        }
    }
    s_started = 1;
    return 0;
}

void ss_nativecmd_done(void)
{
    if (s_done_logged || g_ss_opts.nativecmd_dir[0] == '\0') {
        return;
    }
    s_done_logged = 1;
    ss_log(SS_LEVEL_INFO, "nativecmd.summary",
           "commands=%lld hollowed=%lld restored=%lld cache=%d started=%d",
           g_ss.nativecmd_commands, g_ss.nativecmd_hollowed,
           g_ss.nativecmd_restored, ss_restore_count(), s_started);
    ss_restore_free();
}

/* 真正的 JNIEnv 获取实现（上面的命令函数通过前置声明调用） */
static JNIEnv *ss_nc_get_env(void)
{
    return ss_nc_get_env_real();
}
