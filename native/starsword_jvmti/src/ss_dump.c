/*
 * ss_dump.c — 运行期类字节导出实现
 *
 * 这个模块是**文件 IO 的收口**：ClassFileLoadHook 只调用 ss_dump_emit()，由这里决定
 * 是否命中、是否超限、怎么写文件。hook 本身仍然保持"无 fopen/malloc"的热路径纪律。
 *
 * 并发模型：
 *  - hook 可能被多个 Java 线程并发调用；
 *  - 每类限流表 + 总文件数上限 + 文件写入 + dump-index.tsv 追加全部在
 *    g_ss.dump_lock（JVMTI RawMonitor）内完成，因此不会超限、不会写出交错行；
 *  - 日志（ss_log）一律在释放 dump_lock 之后调用，避免锁顺序问题。
 */
#include "ss_dump.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdio.h>
#include <string.h>

/* 每类限流表：开放寻址、固定大小、零动态分配（与 hook 的采样限流表同构） */
#define SS_DUMP_SLOT_COUNT 2048u
#define SS_DUMP_SLOT_MASK  (SS_DUMP_SLOT_COUNT - 1u)
#define SS_DUMP_SLOT_PROBES 8

typedef struct ss_dump_slot {
    unsigned int hash;  /* 0 = 空槽；实际 hash 强制非 0 */
    unsigned int count; /* 该类已尝试导出的次数 */
} ss_dump_slot;

static ss_dump_slot s_dump_slots[SS_DUMP_SLOT_COUNT];
static char s_dump_dir[SS_MAX_PATH];
static char s_index_path[SS_MAX_PATH + 32];
static char s_applied_index_path[SS_MAX_PATH + 40];
static int s_dump_active = 0;      /* 1 = dumpDir + dumpClasses 都已配置且目录可写 */
static int s_dump_dir_ready = 0;   /* 1 = dumpDir 已创建（applied 取证只需要这一条） */
static int s_dump_limit_warned = 0;/* maxDumpFiles 到顶只警告一次 */
static int s_applied_limit_warned = 0;
static long long s_applied_files = 0;

/* applied.hex 只写前 4KB（人工分析足够；避免为 64KB 方法分配 128KB 栈）。 */
#define SS_APPLIED_HEX_BYTES 4096u

/* FNV-1a 32-bit：只用于限流表定位，不作为安全指纹（安全指纹一律 SHA-256） */
static unsigned int ss_dump_name_hash(const char *s)
{
    unsigned int h = 2166136261u;

    while (s != NULL && *s != '\0') {
        h ^= (unsigned int)(unsigned char)(*s);
        h *= 16777619u;
        s++;
    }
    if (h == 0u) {
        h = 1u;
    }
    return h;
}

void ss_dump_reset(void)
{
    memset(s_dump_slots, 0, sizeof(s_dump_slots));
    s_dump_dir[0] = '\0';
    s_index_path[0] = '\0';
    s_applied_index_path[0] = '\0';
    s_dump_active = 0;
    s_dump_dir_ready = 0;
    s_dump_limit_warned = 0;
    s_applied_limit_warned = 0;
    s_applied_files = 0;
}

int ss_dump_enabled(void)
{
    return s_dump_active;
}

int ss_dump_dir_ready(void)
{
    return s_dump_dir_ready;
}

int ss_dump_match(const char *dotted)
{
    int i = 0;

    if (!s_dump_active || dotted == NULL || dotted[0] == '\0') {
        return 0;
    }
    /* 数组类/隐藏类没有稳定的可落盘名字，不参与导出 */
    if (dotted[0] == '[') {
        return 0;
    }
    for (i = 0; i < g_ss_opts.dump_class_count; i++) {
        const char *pattern = g_ss_opts.dump_classes[i];
        if (pattern[0] == '*' && pattern[1] == '\0') {
            return 1;
        }
        if (ss_starts_with(dotted, pattern)) {
            return 1;
        }
    }
    return 0;
}

int ss_dump_init(void)
{
    int rc = 0;

    ss_dump_reset();

    if (g_ss_opts.dump_dir[0] == '\0') {
        ss_log(SS_LEVEL_INFO, "dump.disabled",
               "reason=noDumpDir note=set_dumpDir_and_dumpClasses_to_enable");
        return 0;
    }

    /* applied 取证只需要 dumpDir：先建目录，dumpClasses 是否配置只决定基线导出。 */
    ss_strlcpy(s_dump_dir, g_ss_opts.dump_dir, sizeof(s_dump_dir));
    rc = ss_mkdir_p(s_dump_dir);
    if (rc != 0) {
        ss_log(SS_LEVEL_WARN, "dump.mkdir",
               "ok=0 dir=%s rc=%d action=disableDump", s_dump_dir, rc);
        ss_log(SS_LEVEL_WARN, "dump.disabled", "reason=mkdirFailed dir=%s", s_dump_dir);
        return 0;
    }
    ss_path_join(s_index_path, sizeof(s_index_path), s_dump_dir, "dump-index.tsv");
    ss_path_join(s_applied_index_path, sizeof(s_applied_index_path), s_dump_dir,
                 "applied-index.tsv");
    s_dump_dir_ready = 1;

    if (g_ss_opts.dump_class_count <= 0) {
        ss_log(SS_LEVEL_INFO, "dump.disabled",
               "reason=noDumpClasses dir=%s note=no_class_will_be_dumped"
               " (applied=%d)", s_dump_dir, g_ss_opts.apply_dump ? 1 : 0);
        return 0;
    }

    s_dump_active = 1;
    ss_log(SS_LEVEL_INFO, "dump.config",
           "ok=1 dir=%s classes=%d maxPerClass=%d maxFiles=%d index=dump-index.tsv"
           " applied=%d",
           s_dump_dir, g_ss_opts.dump_class_count,
           g_ss_opts.dump_max_per_class, g_ss_opts.dump_max_files,
           g_ss_opts.apply_dump ? 1 : 0);
    return 1;
}

/* 在 dump_lock 内查找（或创建）某类的限流槽；返回 NULL = 表满。 */
static ss_dump_slot *ss_dump_slot_locked(const char *dotted)
{
    unsigned int h = ss_dump_name_hash(dotted);
    unsigned int idx = h & SS_DUMP_SLOT_MASK;
    int probe = 0;

    for (probe = 0; probe < SS_DUMP_SLOT_PROBES; probe++) {
        ss_dump_slot *slot = &s_dump_slots[(idx + (unsigned int)probe) & SS_DUMP_SLOT_MASK];
        if (slot->hash == 0u) {
            slot->hash = h;
            slot->count = 0u;
            return slot;
        }
        if (slot->hash == h) {
            return slot;
        }
    }
    return NULL;
}

/* 把点号内部名转成安全的磁盘文件名（非法文件名字符替换为 '_'）。 */
static void ss_dump_file_base(const char *dotted, char *out, size_t out_size)
{
    size_t i = 0;

    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';
    if (dotted == NULL) {
        return;
    }
    for (i = 0; dotted[i] != '\0' && i + 1 < out_size; i++) {
        char c = dotted[i];
        int safe = ((c >= 'A' && c <= 'Z') || (c >= 'a' && c <= 'z')
                    || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '$' || c == '-');
        out[i] = safe ? c : '_';
    }
    out[i] = '\0';
}

/* 写二进制文件；成功 0，失败负数。 */
static int ss_dump_write_bytes(const char *path, const unsigned char *data, size_t len)
{
    FILE *f = ss_fopen_utf8(path, "wb");
    size_t wrote = 0;

    if (f == NULL) {
        return -1;
    }
    if (len > 0) {
        wrote = fwrite(data, 1u, len, f);
        if (wrote != len) {
            (void)fclose(f);
            return -2;
        }
    }
    if (fclose(f) != 0) {
        return -3;
    }
    return 0;
}

/* 写文本文件（sidecar）；成功 0，失败负数。 */
static int ss_dump_write_text(const char *path, const char *text)
{
    FILE *f = ss_fopen_utf8(path, "wb");
    size_t len = 0;

    if (f == NULL) {
        return -1;
    }
    len = (text != NULL) ? strlen(text) : 0u;
    if (len > 0 && fwrite(text, 1u, len, f) != len) {
        (void)fclose(f);
        return -2;
    }
    if (fclose(f) != 0) {
        return -3;
    }
    return 0;
}

/* 追加一行到 dump-index.tsv；成功 0，失败负数。调用方必须持有 dump_lock。 */
static int ss_dump_append_index(const char *sha, const char *mode, const char *dotted,
                                size_t len, int is_retransform)
{
    FILE *f = ss_fopen_utf8(s_index_path, "ab");
    char line[SS_MAX_CLASS_NAME + 160];
    int n = 0;

    if (f == NULL) {
        return -1;
    }
    n = snprintf(line, sizeof(line), "%s\t%s\t%s\t%lu\tisa=%s\n",
                 sha, mode, dotted, (unsigned long)len,
                 is_retransform ? "retransform" : "load");
    if (n <= 0 || (size_t)n >= sizeof(line)) {
        (void)fclose(f);
        return -2;
    }
    if (fwrite(line, 1u, (size_t)n, f) != (size_t)n) {
        (void)fclose(f);
        return -3;
    }
    if (fflush(f) != 0) {
        (void)fclose(f);
        return -4;
    }
    if (fclose(f) != 0) {
        return -5;
    }
    return 0;
}

void ss_dump_emit(const char *dotted, const unsigned char *class_data,
                  size_t class_data_len, const char *mode)
{
    char sha[SS_SHA256_HEX_SIZE];
    char base[SS_MAX_CLASS_NAME + 16];
    char file_name[SS_MAX_CLASS_NAME + 32];
    char class_path[SS_MAX_PATH + SS_MAX_CLASS_NAME + 48];
    char sidecar_name[SS_MAX_CLASS_NAME + 48];
    char sidecar_path[SS_MAX_PATH + SS_MAX_CLASS_NAME + 64];
    char sidecar_text[SS_SHA256_HEX_SIZE + 4];
    ss_dump_slot *slot = NULL;
    int locked = 0;
    int write_ok = 1;
    int is_retransform = 0;
    int overwrite = 0;
    int limit_logged = 0;
    int rc_class = -1;
    int rc_sidecar = -1;
    int rc_index = -1;
    long long ordinal = 0;
    const char *fail_stage = NULL;

    if (!s_dump_active) {
        return;
    }
    if (dotted == NULL || class_data == NULL || mode == NULL) {
        return;
    }
    if (!ss_dump_match(dotted)) {
        return;
    }
    is_retransform = (strcmp(mode, "retransform") == 0) ? 1 : 0;

    /* 文件名校验：点号名超长时不导出（避免截断后和别的类串名） */
    ss_dump_file_base(dotted, base, sizeof(base));
    if (base[0] == '\0') {
        (void)ss_atomic_inc64(&g_ss.dump_failures);
        ss_log(SS_LEVEL_WARN, "dump.fail",
               "name=%s stage=fileName action=continue", dotted);
        return;
    }
    if (snprintf(file_name, sizeof(file_name), "%s.class", base) <= 0
        || strlen(file_name) + 1u >= sizeof(file_name)) {
        (void)ss_atomic_inc64(&g_ss.dump_failures);
        ss_log(SS_LEVEL_WARN, "dump.fail",
               "name=%s stage=fileName action=continue", dotted);
        return;
    }
    if (snprintf(sidecar_name, sizeof(sidecar_name), "%s.sha256", file_name) <= 0
        || strlen(sidecar_name) + 1u >= sizeof(sidecar_name)) {
        (void)ss_atomic_inc64(&g_ss.dump_failures);
        ss_log(SS_LEVEL_WARN, "dump.fail",
               "name=%s stage=fileName action=continue", dotted);
        return;
    }
    ss_path_join(class_path, sizeof(class_path), s_dump_dir, file_name);
    ss_path_join(sidecar_path, sizeof(sidecar_path), s_dump_dir, sidecar_name);

    /* 限流 + 写文件全部在 dump_lock 内（并发 hook 下保证上限与 index 行完整） */
    if (g_ss.dump_lock != NULL && g_ss.jvmti != NULL) {
        if ((*g_ss.jvmti)->RawMonitorEnter(g_ss.jvmti, g_ss.dump_lock) == JVMTI_ERROR_NONE) {
            locked = 1;
        }
    }

    /* 1) 总文件数上限 */
    if ((long long)g_ss.dump_files >= (long long)g_ss_opts.dump_max_files) {
        (void)ss_atomic_inc64(&g_ss.dump_skipped);
        if (s_dump_limit_warned == 0) {
            s_dump_limit_warned = 1;
            limit_logged = 1;
        }
        goto done;
    }

    /* 2) 每类上限 */
    slot = ss_dump_slot_locked(dotted);
    if (slot == NULL) {
        (void)ss_atomic_inc64(&g_ss.dump_skipped);
        goto done;
    }
    if (slot->count >= (unsigned int)g_ss_opts.dump_max_per_class) {
        (void)ss_atomic_inc64(&g_ss.dump_skipped);
        goto done;
    }
    slot->count++;

    /* 3) SHA-256 + 落盘（收到的原字节，先于 patchDir 替换路径） */
    ss_sha256_hex_of(class_data, class_data_len, sha);
    overwrite = ss_file_exists(class_path);
    rc_class = ss_dump_write_bytes(class_path, class_data, class_data_len);
    if (rc_class != 0) {
        write_ok = 0;
        fail_stage = "class";
    } else {
        (void)snprintf(sidecar_text, sizeof(sidecar_text), "%s\n", sha);
        rc_sidecar = ss_dump_write_text(sidecar_path, sidecar_text);
        if (rc_sidecar != 0) {
            write_ok = 0;
            fail_stage = "sidecar";
        } else {
            rc_index = ss_dump_append_index(sha, mode, dotted, class_data_len, is_retransform);
            if (rc_index != 0) {
                /* 索引写失败时 class/sidecar 已落盘：保留文件，但明确告警 */
                write_ok = 0;
                fail_stage = "index";
            }
        }
    }
    if (write_ok) {
        ordinal = ss_atomic_inc64(&g_ss.dump_files);
    } else {
        (void)ss_atomic_inc64(&g_ss.dump_failures);
    }

done:
    if (locked) {
        (void)(*g_ss.jvmti)->RawMonitorExit(g_ss.jvmti, g_ss.dump_lock);
    }

    /* 日志在锁外写（ss_log 自己再拿 log_lock） */
    if (limit_logged) {
        ss_log(SS_LEVEL_WARN, "dump.limit",
               "maxDumpFiles=%d action=stopDumping skipped=%lld",
               g_ss_opts.dump_max_files, g_ss.dump_skipped);
    }
    if (write_ok && ordinal > 0) {
        ss_log(SS_LEVEL_INFO, "dump.file",
               "name=%s sha12=%.12s mode=%s len=%ld overwrite=%d index=%lld",
               dotted, sha, mode, (long)class_data_len, overwrite, ordinal);
    } else if (fail_stage != NULL) {
        int detail = (fail_stage[0] == 'c') ? rc_class
                     : ((fail_stage[0] == 's') ? rc_sidecar : rc_index);
        ss_log(SS_LEVEL_WARN, "dump.fail",
               "name=%s sha12=%.12s mode=%s stage=%s rc=%d action=continue",
               dotted, sha, mode, fail_stage, detail);
    }
}

/* 追加一行到 applied-index.tsv；成功 0，失败负数。调用方必须持有 dump_lock。 */
static int ss_dump_append_applied_index(const char *sha, const char *dotted,
                                        const char *method, const char *desc,
                                        size_t len, const char *file)
{
    FILE *f = ss_fopen_utf8(s_applied_index_path, "ab");
    char line[SS_MAX_CLASS_NAME * 2 + 320];
    int n = 0;

    if (f == NULL) {
        return -1;
    }
    n = snprintf(line, sizeof(line), "%s\t%s\t%s\t%s\t%lu\t%s\n",
                 sha, dotted, method, desc, (unsigned long)len, file);
    if (n <= 0 || (size_t)n >= sizeof(line)) {
        (void)fclose(f);
        return -2;
    }
    if (fwrite(line, 1u, (size_t)n, f) != (size_t)n) {
        (void)fclose(f);
        return -3;
    }
    if (fflush(f) != 0) {
        (void)fclose(f);
        return -4;
    }
    if (fclose(f) != 0) {
        return -5;
    }
    return 0;
}

int ss_dump_emit_applied(const char *dotted, const char *method, const char *desc,
                         const unsigned char *bytecodes, size_t len,
                         char *out_file, size_t out_file_size,
                         char *out_sha, size_t out_sha_size)
{
    char sha[SS_SHA256_HEX_SIZE];
    char base[SS_MAX_CLASS_NAME + 16];
    char safe_method[SS_MAX_CLASS_NAME + 16];
    char stem[SS_MAX_CLASS_NAME * 2 + 48];
    char bin_name[SS_MAX_CLASS_NAME * 2 + 64];
    char sidecar_name[SS_MAX_CLASS_NAME * 2 + 64];
    char hex_name[SS_MAX_CLASS_NAME * 2 + 64];
    char meta_name[SS_MAX_CLASS_NAME * 2 + 64];
    char bin_path[SS_MAX_PATH + SS_MAX_CLASS_NAME * 2 + 96];
    char sidecar_path[SS_MAX_PATH + SS_MAX_CLASS_NAME * 2 + 96];
    char hex_path[SS_MAX_PATH + SS_MAX_CLASS_NAME * 2 + 96];
    char meta_path[SS_MAX_PATH + SS_MAX_CLASS_NAME * 2 + 96];
    char sidecar_text[SS_SHA256_HEX_SIZE + 4];
    char meta[SS_MAX_CLASS_NAME * 2 + 512];
    char hex[SS_APPLIED_HEX_BYTES * 2 + 1];
    size_t hex_len = 0;
    int locked = 0;
    int rc_bin = -1;
    int rc_sidecar = -1;
    int rc_hex = -1;
    int rc_meta = -1;
    int rc_index = -1;
    int overwrite = 0;
    int success = 0;
    int limit_hit = 0;
    long long ordinal = 0;
    const char *fail_stage = "request";
    int fail_rc = 0;

    if (out_file != NULL && out_file_size > 0u) {
        out_file[0] = '\0';
    }
    if (out_sha != NULL && out_sha_size > 0u) {
        out_sha[0] = '\0';
    }
    if (!s_dump_dir_ready) {
        return 0;
    }
    if (dotted == NULL || method == NULL || desc == NULL || bytecodes == NULL || len == 0u) {
        ss_log(SS_LEVEL_WARN, "dump.fail",
               "name=%s method=%s mode=applied stage=request action=continue",
               dotted == NULL ? "-" : dotted, method == NULL ? "-" : method);
        return 0;
    }

    ss_dump_file_base(dotted, base, sizeof(base));
    ss_dump_file_base(method, safe_method, sizeof(safe_method));
    if (base[0] == '\0' || safe_method[0] == '\0') {
        ss_log(SS_LEVEL_WARN, "dump.fail",
               "name=%s method=%s mode=applied stage=fileName action=continue", dotted, method);
        return 0;
    }

    ss_sha256_hex_of(bytecodes, len, sha);
    if (snprintf(stem, sizeof(stem), "%s.%s.%.12s", base, safe_method, sha) <= 0
        || strlen(stem) + 1u >= sizeof(stem)
        || snprintf(bin_name, sizeof(bin_name), "%s.applied.bin", stem) <= 0
        || snprintf(sidecar_name, sizeof(sidecar_name), "%s.applied.sha256", stem) <= 0
        || snprintf(hex_name, sizeof(hex_name), "%s.applied.hex", stem) <= 0
        || snprintf(meta_name, sizeof(meta_name), "%s.applied.meta", stem) <= 0) {
        ss_log(SS_LEVEL_WARN, "dump.fail",
               "name=%s method=%s mode=applied stage=fileName action=continue", dotted, method);
        return 0;
    }
    ss_path_join(bin_path, sizeof(bin_path), s_dump_dir, bin_name);
    ss_path_join(sidecar_path, sizeof(sidecar_path), s_dump_dir, sidecar_name);
    ss_path_join(hex_path, sizeof(hex_path), s_dump_dir, hex_name);
    ss_path_join(meta_path, sizeof(meta_path), s_dump_dir, meta_name);

    if (g_ss.dump_lock != NULL && g_ss.jvmti != NULL) {
        if ((*g_ss.jvmti)->RawMonitorEnter(g_ss.jvmti, g_ss.dump_lock) == JVMTI_ERROR_NONE) {
            locked = 1;
        }
    }

    if (s_applied_files >= (long long)g_ss_opts.dump_max_files) {
        limit_hit = 1;
        if (s_applied_limit_warned == 0) {
            s_applied_limit_warned = 1;
            ss_log(SS_LEVEL_WARN, "dump.limit",
                   "maxDumpFiles=%d action=stopDumping mode=applied",
                   g_ss_opts.dump_max_files);
        }
        goto done;
    }

    overwrite = ss_file_exists(bin_path);
    rc_bin = ss_dump_write_bytes(bin_path, bytecodes, len);
    if (rc_bin != 0) {
        fail_stage = "bin";
        fail_rc = rc_bin;
        goto done;
    }
    fail_stage = "sidecar";
    (void)snprintf(sidecar_text, sizeof(sidecar_text), "%s\n", sha);
    rc_sidecar = ss_dump_write_text(sidecar_path, sidecar_text);
    if (rc_sidecar != 0) {
        fail_rc = rc_sidecar;
        goto done;
    }
    fail_stage = "hex";
    /* hex 只写前 4KB：人工对照用，不参与任何判定 */
    hex_len = (len > (size_t)SS_APPLIED_HEX_BYTES) ? (size_t)SS_APPLIED_HEX_BYTES : len;
    ss_hex_encode(bytecodes, hex_len, hex, sizeof(hex));
    rc_hex = ss_dump_write_text(hex_path, hex);
    if (rc_hex != 0) {
        fail_rc = rc_hex;
        goto done;
    }
    fail_stage = "meta";
    (void)snprintf(meta, sizeof(meta),
                   "class=%s\nmethod=%s\ndesc=%s\nlen=%lu\nsha256=%s\nhexBytes=%lu\n",
                   dotted, method, desc, (unsigned long)len, sha, (unsigned long)hex_len);
    rc_meta = ss_dump_write_text(meta_path, meta);
    if (rc_meta != 0) {
        fail_rc = rc_meta;
        goto done;
    }
    fail_stage = "index";
    rc_index = ss_dump_append_applied_index(sha, dotted, method, desc, len, bin_name);
    if (rc_index != 0) {
        fail_rc = rc_index;
        goto done;
    }
    ordinal = ++s_applied_files;
    success = 1;

done:
    if (locked) {
        (void)(*g_ss.jvmti)->RawMonitorExit(g_ss.jvmti, g_ss.dump_lock);
    }
    if (success) {
        if (out_file != NULL && out_file_size > 0u) {
            ss_strlcpy(out_file, bin_name, out_file_size);
        }
        if (out_sha != NULL && out_sha_size > 0u) {
            ss_strlcpy(out_sha, sha, out_sha_size);
        }
        ss_log(SS_LEVEL_INFO, "dump.file",
               "name=%s method=%s desc=%s sha12=%.12s mode=applied len=%ld file=%s"
               " overwrite=%d index=%lld",
               dotted, method, desc, sha, (long)len, bin_name, overwrite, ordinal);
    } else {
        if (!limit_hit) {
            ss_log(SS_LEVEL_WARN, "dump.fail",
                   "name=%s method=%s desc=%s sha12=%.12s mode=applied stage=%s rc=%d"
                   " action=continue",
                   dotted, method, desc, sha, fail_stage, fail_rc);
        }
    }
    return success;
}
