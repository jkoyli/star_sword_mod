/*
 * ss_patch.c — patchDir 预生成补丁加载 / 匹配
 *
 * M0 行为：patchDir 为空 -> 只写一条 patch.disabled 日志，不替换任何字节。
 * M2 行为：manifest 命中 + 原始字节 SHA-256 与 manifest 的 origSha256Hex 一致 -> 替换。
 *
 * 为什么用"类名 + 原始字节 SHA-256"双匹配：目标模组换版本时类字节会变，
 * 只按类名替换会把错误版本的补丁打进 JVM（可能验证失败甚至崩），所以指纹不符必须拒绝。
 */
#include "ss_patch.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

static int ss_is_hex64(const char *s)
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

/* 按 TAB 切分；返回切出的字段数，最多 max_fields 个（多余部分并入最后一个字段）。 */
static int ss_split_tabs(char *line, char *fields[], int max_fields)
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

static void ss_patch_drop(ss_patch_entry *entry)
{
    if (entry == NULL) {
        return;
    }
    if (entry->bytes != NULL) {
        free(entry->bytes);
        entry->bytes = NULL;
    }
    entry->bytes_len = 0;
    entry->usable = 0;
}

int ss_patch_load_dir(const char *dir, ss_patch_entry *entries, int max_entries, int *out_count)
{
    char manifest_path[SS_MAX_PATH + 32];
    FILE *f = NULL;
    char line[SS_MANIFEST_LINE_MAX];
    int line_no = 0;
    int loaded = 0;
    int alg_unsupported = 0;

    if (out_count != NULL) {
        *out_count = 0;
    }
    if (entries == NULL || max_entries <= 0) {
        return -1;
    }
    memset(entries, 0, sizeof(ss_patch_entry) * (size_t)max_entries);

    if (dir == NULL || dir[0] == '\0') {
        ss_log(SS_LEVEL_INFO, "patch.disabled", "reason=noPatchDir");
        return 0;
    }

    ss_path_join(manifest_path, sizeof(manifest_path), dir, "manifest.tsv");
    f = ss_fopen_utf8(manifest_path, "rb");
    if (f == NULL) {
        ss_log(SS_LEVEL_WARN, "patch.manifest.missing", "path=%s", manifest_path);
        return 0;
    }

    while (fgets(line, (int)sizeof(line), f) != NULL) {
        char *s = line;
        size_t len = 0;
        char *fields[4];
        int nf = 0;
        ss_patch_entry *entry = NULL;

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
        if (s[0] == '\0') {
            continue;
        }
        if (s[0] == '#') {
            /* 可选的算法声明：支持 "# sha256" 或 "# alg=sha256"；显式声明其它算法则整体拒绝 */
            char lower[SS_MANIFEST_LINE_MAX];
            ss_strlcpy(lower, s, sizeof(lower));
            ss_ascii_lower(lower);
            if (strstr(lower, "sha256") != NULL) {
                alg_unsupported = 0;
            } else if (strstr(lower, "fnv") != NULL
                       || strstr(lower, "sha1") != NULL
                       || strstr(lower, "sha-1") != NULL
                       || strstr(lower, "md5") != NULL) {
                alg_unsupported = 1;
            }
            continue;
        }
        if (alg_unsupported) {
            ss_log(SS_LEVEL_ERROR, "patch.manifest.alg",
                   "supported=sha256 line=%d action=refuseAll", line_no);
            /* 已加载的条目也一并丢弃：算法不一致时任何替换都不可信 */
            if (loaded > 0) {
                int drop_i = 0;
                for (drop_i = 0; drop_i < loaded; drop_i++) {
                    if (entries[drop_i].bytes != NULL) {
                        free(entries[drop_i].bytes);
                        entries[drop_i].bytes = NULL;
                    }
                    entries[drop_i].bytes_len = 0;
                    entries[drop_i].usable = 0;
                }
                loaded = 0;
            }
            break;
        }

        nf = ss_split_tabs(s, fields, 4);
        if (nf < 4) {
            ss_log(SS_LEVEL_WARN, "patch.manifest.badline",
                   "line=%d fields=%d expected=4", line_no, nf);
            continue;
        }
        if (loaded >= max_entries) {
            ss_log(SS_LEVEL_WARN, "patch.load.truncated",
                   "maxEntries=%d line=%d", max_entries, line_no);
            break;
        }

        entry = &entries[loaded];
        memset(entry, 0, sizeof(*entry));

        if (fields[0][0] == '\0' || strlen(fields[0]) >= (size_t)SS_MAX_CLASS_NAME) {
            ss_log(SS_LEVEL_WARN, "patch.manifest.badline",
                   "line=%d reason=badClassName", line_no);
            continue;
        }
        if (!ss_is_hex64(fields[1]) || !ss_is_hex64(fields[2])) {
            ss_log(SS_LEVEL_WARN, "patch.manifest.badline",
                   "line=%d reason=badSha256", line_no);
            continue;
        }

        if (strchr(fields[0], '/') != NULL) {
            ss_strlcpy(entry->name_slash, fields[0], sizeof(entry->name_slash));
            ss_slashes_to_dots(fields[0], entry->name_dot, sizeof(entry->name_dot));
        } else {
            ss_strlcpy(entry->name_dot, fields[0], sizeof(entry->name_dot));
            ss_dots_to_slashes(fields[0], entry->name_slash, sizeof(entry->name_slash));
        }
        ss_strlcpy(entry->orig_sha, fields[1], sizeof(entry->orig_sha));
        ss_ascii_lower(entry->orig_sha);
        ss_strlcpy(entry->patched_sha, fields[2], sizeof(entry->patched_sha));
        ss_ascii_lower(entry->patched_sha);
        entry->method_count = ss_parse_int(fields[3], 0, 0, 1000000);

        /* classes/<internalName>.class，internalName 用点号形式 */
        {
            char rel[SS_MAX_CLASS_NAME + 32];
            char class_path[SS_MAX_PATH + SS_MAX_CLASS_NAME + 64];
            char err[160];
            unsigned char *bytes = NULL;
            size_t bytes_len = 0;
            char actual[SS_SHA256_HEX_SIZE];

            snprintf(rel, sizeof(rel), "classes/%s.class", entry->name_dot);
            ss_path_join(class_path, sizeof(class_path), dir, rel);

            if (ss_read_file_all(class_path, (size_t)SS_MAX_PATCH_BYTES, &bytes, &bytes_len,
                                 err, sizeof(err)) != 0) {
                ss_log(SS_LEVEL_WARN, "patch.load.reject",
                       "name=%s reason=classFileUnreadable detail=%s",
                       entry->name_dot, err);
                continue;
            }
            ss_sha256_hex_of(bytes, bytes_len, actual);
            if (!ss_hex_equal(actual, entry->patched_sha)) {
                ss_log(SS_LEVEL_ERROR, "patch.load.reject",
                       "name=%s reason=patchedShaMismatch expected=%.12s actual=%.12s",
                       entry->name_dot, entry->patched_sha, actual);
                free(bytes);
                continue;
            }
            entry->bytes = bytes;
            entry->bytes_len = bytes_len;
            entry->usable = 1;
            loaded++;

            ss_log(SS_LEVEL_INFO, "patch.load",
                   "name=%s len=%ld methodCount=%d origSha12=%.12s patchedSha12=%.12s",
                   entry->name_dot, (long)bytes_len, entry->method_count,
                   entry->orig_sha, entry->patched_sha);
        }
    }

    fclose(f);
    if (out_count != NULL) {
        *out_count = loaded;
    }
    ss_log(SS_LEVEL_INFO, "patch.manifest.done", "dir=%s entries=%d", dir, loaded);
    return 0;
}

ss_patch_entry *ss_patch_find(ss_patch_entry *entries, int count, const char *name_slash)
{
    int i = 0;

    if (entries == NULL || name_slash == NULL) {
        return NULL;
    }
    for (i = 0; i < count; i++) {
        if (entries[i].usable != 0 && strcmp(entries[i].name_slash, name_slash) == 0) {
            return &entries[i];
        }
    }
    return NULL;
}

void ss_patch_free(ss_patch_entry *entries, int count)
{
    int i = 0;

    if (entries == NULL) {
        return;
    }
    for (i = 0; i < count; i++) {
        ss_patch_drop(&entries[i]);
    }
}
