/*
 * ss_baseline.c — M-E：baselineDir 加载 / 校验 / O(1) 查找
 *
 * 与 ss_patch.c 的差异：
 *  - 补丁目录是"origSha -> patched bytes"，基线目录是"expectedSha -> 期望 bytes"，
 *    语义不同所以单独成模块（也不与 M2/M5 的 contract 混在一起）；
 *  - 基线条目**不要求**在加载期就替换任何字节：加载期字节可能被合法 transformer
 *    改写，基线只用于"运行期检测到 drift 之后"的恢复（见 ss_verify.c / ss_hook.c）。
 *
 * 线程模型：加载只在 Agent 初始化期（单线程）发生；加载完成后索引只读，
 * hook 热路径用 ss_baseline_find 做无锁查找（写一次、之后只读）。
 */
#include "ss_baseline.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

/* 按 TAB 切分；返回字段数（最多 max_fields 个，多余部分并入最后一个字段）。 */
static int ss_bl_split_tabs(char *line, char *fields[], int max_fields)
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

static int ss_bl_is_hex64(const char *s)
{
    size_t i = 0;

    if (s == NULL || strlen(s) != 64u) {
        return 0;
    }
    for (i = 0; i < 64u; i++) {
        char c = s[i];
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
            return 0;
        }
    }
    return 1;
}

/* FNV-1a 32-bit：只用于索引定位，安全指纹一律 SHA-256 */
static unsigned int ss_bl_hash(const char *s)
{
    unsigned int h = 2166136261u;

    while (s != NULL && *s != '\0') {
        h ^= (unsigned int)(unsigned char)(*s);
        h *= 16777619u;
        s++;
    }
    if (h == 0u) {
        h = 1u; /* 0 保留为空槽标记 */
    }
    return h;
}

/*
 * 索引表：槽里存 g_ss_baseline 下标 + 1（0 = 空）。开放寻址、固定大小、加载期构建，
 * 加载完成后只读 ⇒ hook 热路径无锁、无动态分配。
 */
static int s_index_slot[SS_BASELINE_HASH_SLOTS];   /* 0 = 空；否则 entries 下标 + 1 */
static int s_index_count = 0;

static void ss_bl_index_reset(void)
{
    memset(s_index_slot, 0, sizeof(s_index_slot));
    s_index_count = 0;
}

static void ss_bl_index_insert(int entry_index)
{
    unsigned int h = 0;
    unsigned int idx = 0;
    int probe = 0;

    if (entry_index < 0 || entry_index >= SS_MAX_BASELINE_ENTRIES) {
        return;
    }
    h = ss_bl_hash(g_ss_baseline[entry_index].name_slash);
    idx = h & (unsigned int)(SS_BASELINE_HASH_SLOTS - 1);
    for (probe = 0; probe < SS_BASELINE_HASH_PROBES; probe++) {
        int *slot = &s_index_slot[(idx + (unsigned int)probe) & (unsigned int)(SS_BASELINE_HASH_SLOTS - 1)];
        if (*slot == 0) {
            *slot = entry_index + 1;
            s_index_count++;
            return;
        }
    }
    /* 理论上不会发生（负载 <= 0.5 + 16 次探测）：保守记 WARN，该条只能靠全表兜底 */
    ss_log(SS_LEVEL_WARN, "baseline.limit", "reason=hashIndexFull entries=%d", s_index_count);
}

ss_baseline_entry *ss_baseline_find(const char *name_slash)
{
    unsigned int h = 0;
    unsigned int idx = 0;
    int probe = 0;

    if (name_slash == NULL || name_slash[0] == '\0' || s_index_count == 0) {
        return NULL;
    }
    h = ss_bl_hash(name_slash);
    idx = h & (unsigned int)(SS_BASELINE_HASH_SLOTS - 1);
    for (probe = 0; probe < SS_BASELINE_HASH_PROBES; probe++) {
        int slot = s_index_slot[(idx + (unsigned int)probe) & (unsigned int)(SS_BASELINE_HASH_SLOTS - 1)];
        ss_baseline_entry *entry = NULL;

        if (slot == 0) {
            return NULL;
        }
        entry = &g_ss_baseline[slot - 1];
        if (entry->usable && strcmp(entry->name_slash, name_slash) == 0) {
            return entry;
        }
    }
    return NULL;
}

/* 加载一条 baseline 条目失败路径：只记日志、跳过，不中断整体加载。 */
static void ss_bl_reject(const char *name_dot, const char *reason, const char *detail)
{
    if (detail != NULL && detail[0] != '\0') {
        ss_log(SS_LEVEL_WARN, "baseline.load.reject", "name=%s reason=%s detail=%s",
               name_dot != NULL ? name_dot : "?", reason, detail);
    } else {
        ss_log(SS_LEVEL_WARN, "baseline.load.reject", "name=%s reason=%s",
               name_dot != NULL ? name_dot : "?", reason);
    }
}

int ss_baseline_load_dir(const char *dir)
{
    char manifest_path[SS_MAX_PATH + 32];
    FILE *f = NULL;
    char line[SS_MANIFEST_LINE_MAX];
    int line_no = 0;
    int loaded = 0;

    memset(g_ss_baseline, 0, sizeof(g_ss_baseline[0]) * (size_t)SS_MAX_BASELINE_ENTRIES);
    g_ss_baseline_count = 0;
    ss_bl_index_reset();
    g_ss.baseline_entries = 0;
    g_ss.baseline_rejects = 0;

    if (dir == NULL || dir[0] == '\0') {
        ss_log(SS_LEVEL_DEBUG, "baseline.disabled", "reason=noBaselineDir");
        return 0;
    }

    ss_path_join(manifest_path, sizeof(manifest_path), dir, "manifest.tsv");
    f = ss_fopen_utf8(manifest_path, "rb");
    if (f == NULL) {
        ss_log(SS_LEVEL_WARN, "baseline.manifest.missing", "path=%s", manifest_path);
        return 0;
    }

    while (fgets(line, (int)sizeof(line), f) != NULL) {
        char *s = line;
        size_t len = 0;
        char *fields[2];
        int nf = 0;
        ss_baseline_entry *entry = NULL;
        char class_path[SS_MAX_PATH + SS_MAX_CLASS_NAME + 64];
        char rel[SS_MAX_CLASS_NAME + 32];
        char actual[SS_SHA256_HEX_SIZE];
        unsigned char *bytes = NULL;
        size_t bytes_len = 0;
        char err[160];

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
        s = ss_trim(s);
        if (s[0] == '\0' || s[0] == '#') {
            continue;
        }

        nf = ss_bl_split_tabs(s, fields, 2);
        if (nf < 2) {
            g_ss.baseline_rejects = g_ss.baseline_rejects + 1;
            ss_log(SS_LEVEL_WARN, "baseline.manifest.badline",
                   "line=%d fields=%d expected=2", line_no, nf);
            continue;
        }
        if (loaded >= SS_MAX_BASELINE_ENTRIES) {
            ss_log(SS_LEVEL_WARN, "baseline.limit",
                   "maxEntries=%d line=%d action=stopLoading", SS_MAX_BASELINE_ENTRIES, line_no);
            break;
        }
        if (!ss_bl_is_hex64(fields[1])) {
            g_ss.baseline_rejects = g_ss.baseline_rejects + 1;
            ss_log(SS_LEVEL_WARN, "baseline.manifest.badline",
                   "line=%d reason=badSha256", line_no);
            continue;
        }

        entry = &g_ss_baseline[loaded];
        memset(entry, 0, sizeof(*entry));

        if (fields[0][0] == '\0' || strlen(fields[0]) >= (size_t)SS_MAX_CLASS_NAME) {
            g_ss.baseline_rejects = g_ss.baseline_rejects + 1;
            ss_log(SS_LEVEL_WARN, "baseline.manifest.badline",
                   "line=%d reason=badClassName", line_no);
            continue;
        }
        if (strchr(fields[0], '/') != NULL) {
            ss_strlcpy(entry->name_slash, fields[0], sizeof(entry->name_slash));
            ss_slashes_to_dots(fields[0], entry->name_dot, sizeof(entry->name_dot));
        } else {
            ss_strlcpy(entry->name_dot, fields[0], sizeof(entry->name_dot));
            ss_dots_to_slashes(fields[0], entry->name_slash, sizeof(entry->name_slash));
        }
        ss_strlcpy(entry->expected_sha, fields[1], sizeof(entry->expected_sha));
        ss_ascii_lower(entry->expected_sha);

        /* 基线整类字节：<baselineDir>/<点号内部名>.class */
        snprintf(rel, sizeof(rel), "%s.class", entry->name_dot);
        ss_path_join(class_path, sizeof(class_path), dir, rel);
        if (ss_read_file_all(class_path, (size_t)SS_BASELINE_MAX_BYTES, &bytes, &bytes_len,
                             err, sizeof(err)) != 0) {
            g_ss.baseline_rejects = g_ss.baseline_rejects + 1;
            ss_bl_reject(entry->name_dot, "classFileUnreadable", err);
            continue;
        }
        ss_sha256_hex_of(bytes, bytes_len, actual);
        if (!ss_hex_equal(actual, entry->expected_sha)) {
            g_ss.baseline_rejects = g_ss.baseline_rejects + 1;
            ss_log(SS_LEVEL_WARN, "baseline.load.reject",
                   "name=%s reason=shaMismatch expectedSha12=%.12s actualSha12=%.12s",
                   entry->name_dot, entry->expected_sha, actual);
            free(bytes);
            continue;
        }

        entry->bytes = bytes;
        entry->bytes_len = bytes_len;
        entry->usable = 1;
        loaded++;
        ss_log(SS_LEVEL_INFO, "baseline.load",
               "name=%s len=%ld sha12=%.12s", entry->name_dot, (long)bytes_len, actual);
    }

    fclose(f);

    /* 只给可用条目建索引：hook 命中 restore_pending 的类必须是"有恢复字节"的条目 */
    {
        int i = 0;
        for (i = 0; i < loaded; i++) {
            if (g_ss_baseline[i].usable) {
                ss_bl_index_insert(i);
            }
        }
    }
    g_ss_baseline_count = loaded;
    g_ss.baseline_entries = loaded;
    ss_log(SS_LEVEL_INFO, "baseline.done",
           "dir=%s entries=%d rejects=%lld",
           dir, loaded, g_ss.baseline_rejects);
    if (loaded == 0) {
        ss_log(SS_LEVEL_WARN, "baseline.disabled", "reason=noEntries");
    }
    return 0;
}

void ss_baseline_free(void)
{
    int i = 0;

    for (i = 0; i < SS_MAX_BASELINE_ENTRIES; i++) {
        if (g_ss_baseline[i].bytes != NULL) {
            free(g_ss_baseline[i].bytes);
            g_ss_baseline[i].bytes = NULL;
        }
        g_ss_baseline[i].bytes_len = 0;
        g_ss_baseline[i].usable = 0;
        g_ss_baseline[i].restore_pending = 0;
    }
    g_ss_baseline_count = 0;
    ss_bl_index_reset();
}
