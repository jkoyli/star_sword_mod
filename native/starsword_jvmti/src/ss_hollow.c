/*
 * ss_hollow.c — B3：dispatch 加载期打空（native ClassFileLoadHook 通道）
 *
 * 命中目标类时优先在 C 侧从原始 class bytes 生成打空字节（ss_hollowgen.c），
 * 生成失败再回退到 Java 预生成文件；两者都失败则原样放行（fail-open）。
 *
 * 目标集合仍由 Java 侧决定：active.tsv 的 class 清单（内存哈希预筛）+
 * <hollowdir>/classes/<internal>.class 标记；不在清单里的类零磁盘 IO，
 * 不做"全 JVM 类都打空"。热路径（CFLH）开销：每秒最多一次 active.tsv 刷新；
 * 非目标类只做一次内存哈希探测；命中目标类才确认标记并做生成（malloc/realloc）
 * 或读预生成文件。
 */
#include "ss_hollow.h"
#include "ss_hollowgen.h"
#include "ss_log.h"
#include "ss_restore.h"
#include "ss_sha256.h"
#include "ss_util.h"

#include <limits.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#if defined(_WIN32)
#  include <windows.h>
#else
#  include <unistd.h>
#endif

/* 单个预生成类的字节上限：与 patchDir 的单类上限一致，超出视为异常直接 fail-open。 */
#define SS_HOLLOW_MAX_CLASS_BYTES (8u * 1024u * 1024u)
/* active.tsv 上限：类清单行多也不会超过这个量级；超出按解析失败处理。 */
#define SS_HOLLOW_ACTIVE_MAX_BYTES (256u * 1024u)
/* persist.tsv 上限（P2：启动时加载，类名行可能比 active 多，仍限制在 1MB 内）。 */
#define SS_HOLLOW_PERSIST_MAX_BYTES (1024u * 1024u)
/* persist 内嵌 jar 相对路径的最大条数与单条长度。 */
#define SS_HOLLOW_MAX_NESTED 16
#define SS_HOLLOW_NESTED_REL_LEN 256
/* active.tsv 刷新周期：dispatch 是低频操作，1 秒足够，且避免每次类加载都读盘。 */
#define SS_HOLLOW_REFRESH_MS 1000

static char s_dir[SS_MAX_PATH];
static volatile int s_inited = 0;

static volatile int s_active = 0;         /* 1 = active.tsv 存在且 PID 匹配 */
static volatile int s_state_checked = 0;
static volatile long long s_last_refresh_ms = 0;
static unsigned long long s_pid_in_file = 0;
static char s_jar_path[SS_MAX_PATH];
static char s_jar_sha[SS_SHA256_HEX_SIZE];

static volatile long long s_hits = 0;
static volatile long long s_generated = 0;
static volatile long long s_fallback = 0;
static volatile long long s_genfails = 0;
static volatile long long s_fails = 0;
static volatile long long s_refused = 0;
static volatile long long s_missing = 0;

/* ---- P2：persist.tsv（启动时加载，CFLH 从第一个类起即可命中） ---------------- */
static volatile int s_persist_loaded = 0;   /* 1 = 清单存在且通过 SHA/格式校验 */
static volatile int s_persist_checked = 0;
static volatile int s_persist_classes = 0;
static volatile int s_persist_jars = 0;
static char s_persist_jar[SS_MAX_PATH];
static char s_persist_sha[SS_SHA256_HEX_SIZE];
static char s_persist_nested[SS_HOLLOW_MAX_NESTED][SS_HOLLOW_NESTED_REL_LEN];
static char s_persist_nested_sha[SS_HOLLOW_MAX_NESTED][SS_SHA256_HEX_SIZE];
static int s_persist_nested_count = 0;
static unsigned int *volatile s_persist_table = NULL;
/* 内嵌 jar 出来的类名（persist.tsv 的可选 nclass 行）：这些类允许 unverified 软放行。 */
static unsigned int *volatile s_persist_nested_table = NULL;
static volatile int s_persist_nested_classes = 0;
static volatile long long s_persist_hits = 0;
static volatile long long s_persist_mismatch = 0;
static volatile long long s_persist_exact = 0;
static volatile long long s_persist_unverified = 0;
static volatile long long s_persist_refused = 0;

/* CodeSource 文件 SHA 兜底读取上限：只处理内嵌 jar 量级的文件，避免异常路径拖死 CFLH。 */
#define SS_HOLLOW_MAX_SOURCE_SHA_BYTES (32u * 1024u * 1024u)

/* active.tsv 的 `class\t<internal>` 清单：在内存里做目标集合预筛，
 * 避免对每个类加载都 fopen 一次 classes/<internal>.class。 */
#define SS_HOLLOW_TARGET_SLOTS 16384u
#define SS_HOLLOW_MAX_TARGETS 8192u

static unsigned int *volatile s_target_table = NULL;
static volatile int s_target_table_usable = 0;
static volatile int s_target_count = 0;
static volatile long s_target_lock = 0;

/* ---- 3-4：AdmissionHold → native CFLH ----------------------------------
 * Java 侧把 AdmissionHold 中 V1 持有的类写到 <hollowdir>/admission.tsv：
 *   version 1 / pid <pid> / keepclinit <0|1> / class <internal> ...
 * CFLH 每秒刷新一次；PID 不匹配即整表失效。命中即按 V1 规则打空，
 * keepclinit=1 保留 <clinit>，0 则连同 <clinit> 一起清成 RETURN。
 */
#define SS_ADMISSION_FILE "admission.tsv"
#define SS_ADMISSION_REFRESH_MS 1000
#define SS_ADMISSION_MAX_BYTES (1024u * 1024u)
static unsigned int *volatile s_adm_table = NULL;
static volatile int s_adm_active = 0;
static volatile int s_adm_keep_clinit = 1;
static volatile int s_adm_checked = 0;
static volatile long long s_adm_last_refresh_ms = 0;
static volatile int s_adm_count = 0;
static volatile long long s_adm_hits = 0;
static volatile long long s_adm_fails = 0;
static volatile int s_adm_last_logged_active = -1;
static volatile int s_adm_last_logged_count = -1;
static unsigned long long ss_hollow_pid(void);

static void ss_hollow_target_lock(void)
{
#if defined(_WIN32)
    while (InterlockedCompareExchange((volatile LONG *)&s_target_lock, 1L, 0L) != 0L) {
        Sleep(0);
    }
#else
    while (__sync_lock_test_and_set(&s_target_lock, 1L) != 0L) {
        /* 临界区很短（一次哈希探测），自旋即可 */
    }
#endif
}

static void ss_hollow_target_unlock(void)
{
#if defined(_WIN32)
    (void)InterlockedExchange((volatile LONG *)&s_target_lock, 0L);
#else
    __sync_lock_release(&s_target_lock);
#endif
}

static unsigned int ss_hollow_hash_n(const char *name, size_t n)
{
    unsigned int h = 2166136261u;
    size_t i = 0;

    for (i = 0; i < n; i++) {
        h ^= (unsigned int)(unsigned char)name[i];
        h *= 16777619u;
    }
    /* 0 作为空槽；|1 保证任何真实名字哈希非 0。 */
    return h | 1u;
}

/* 插入目标清单；表满/簇满返回 0（调用方降级为"逐类探文件"的保守模式）。 */
static int ss_hollow_target_insert(unsigned int *table, const char *name, size_t n)
{
    unsigned int h = ss_hollow_hash_n(name, n);
    unsigned int slot = h & (SS_HOLLOW_TARGET_SLOTS - 1u);
    unsigned int probe = 0;

    for (probe = 0; probe < 16u; probe++) {
        unsigned int idx = (slot + probe) & (SS_HOLLOW_TARGET_SLOTS - 1u);
        if (table[idx] == 0u) {
            table[idx] = h;
            return 1;
        }
        if (table[idx] == h) {
            return 1; /* 重复行 */
        }
    }
    return 0;
}

static int ss_hollow_name_is_target(const char *name)
{
    unsigned int h = 0;
    unsigned int slot = 0;
    unsigned int probe = 0;
    int found = 0;

    if (name == NULL || name[0] == '\0') {
        return 0;
    }
    h = ss_hollow_hash_n(name, strlen(name));
    ss_hollow_target_lock();
    if (!s_target_table_usable || s_target_table == NULL) {
        /* 清单不可用（分配/解析失败）：保守地回到文件存在性判断（旧行为）。 */
        found = 1;
    } else {
        slot = h & (SS_HOLLOW_TARGET_SLOTS - 1u);
        for (probe = 0; probe < 16u; probe++) {
            unsigned int idx = (slot + probe) & (SS_HOLLOW_TARGET_SLOTS - 1u);
            unsigned int value = s_target_table[idx];
            if (value == 0u) {
                break;
            }
            if (value == h) {
                found = 1;
                break;
            }
        }
    }
    ss_hollow_target_unlock();
    return found;
}

/* 通用哈希探测：persist 表与 active 表共用同一套槽/探测规则。 */
static int ss_hollow_table_contains(const unsigned int *table, const char *name)
{
    unsigned int h = 0;
    unsigned int slot = 0;
    unsigned int probe = 0;

    if (table == NULL || name == NULL || name[0] == '\0') {
        return 0;
    }
    h = ss_hollow_hash_n(name, strlen(name));
    slot = h & (SS_HOLLOW_TARGET_SLOTS - 1u);
    for (probe = 0; probe < 16u; probe++) {
        unsigned int idx = (slot + probe) & (SS_HOLLOW_TARGET_SLOTS - 1u);
        unsigned int value = table[idx];
        if (value == 0u) {
            return 0;
        }
        if (value == h) {
            return 1;
        }
    }
    return 0;
}

static int ss_hollow_persist_is_target(const char *name)
{
    int loaded = 0;
    int found = 0;

    ss_hollow_target_lock();
    loaded = (s_persist_loaded && s_persist_table != NULL) ? 1 : 0;
    found = loaded ? ss_hollow_table_contains(s_persist_table, name) : 0;
    ss_hollow_target_unlock();
    return found;
}

/* 该 persist 类是否来自内嵌 jar（旧清单没有 nclass 行时返回 0，仍按外层硬校验）。 */
static int ss_hollow_persist_is_nested(const char *name)
{
    int found = 0;

    ss_hollow_target_lock();
    if (s_persist_nested_table != NULL) {
        found = ss_hollow_table_contains(s_persist_nested_table, name);
    }
    ss_hollow_target_unlock();
    return found;
}

static void ss_hollow_publish_targets(unsigned int *table, int count)
{
    unsigned int *old = NULL;

    ss_hollow_target_lock();
    old = s_target_table;
    s_target_table = table;
    s_target_table_usable = (table != NULL) ? 1 : 0;
    s_target_count = (table != NULL) ? count : 0;
    ss_hollow_target_unlock();
    free(old);
}

/* ---- 3-4：admission.tsv（AdmissionHold 的 native 侧只读快照） ------------ */

static void ss_admission_publish(unsigned int *table, int count, int keep_clinit,
                                 int active)
{
    unsigned int *old = NULL;

    ss_hollow_target_lock();
    old = s_adm_table;
    s_adm_table = table;
    s_adm_active = active ? 1 : 0;
    s_adm_count = active ? count : 0;
    s_adm_keep_clinit = keep_clinit ? 1 : 0;
    ss_hollow_target_unlock();
    free(old);
}

static void ss_admission_refresh(void)
{
    char path[SS_MAX_PATH];
    FILE *fp = NULL;
    char line[512];
    unsigned int *table = NULL;
    unsigned long long pid = 0ULL;
    int has_pid = 0;
    int keep_clinit = 1;
    int count = 0;
    int active = 0;

    if (s_adm_checked
        && ss_now_ms() - s_adm_last_refresh_ms < SS_ADMISSION_REFRESH_MS) {
        return;
    }
    s_adm_last_refresh_ms = ss_now_ms();
    s_adm_checked = 1;

    ss_path_join(path, sizeof(path), s_dir, SS_ADMISSION_FILE);
    fp = ss_fopen_utf8(path, "rb");
    if (fp == NULL) {
        ss_admission_publish(NULL, 0, keep_clinit, 0);
        if (s_adm_last_logged_active != 0) {
            s_adm_last_logged_active = 0;
            s_adm_last_logged_count = 0;
            ss_log(SS_LEVEL_INFO, "admission.hold.load",
                   "active=0 classes=0 reason=file-absent file=%s", path);
        }
        return;
    }
    table = (unsigned int *)calloc(SS_HOLLOW_TARGET_SLOTS, sizeof(unsigned int));
    if (table == NULL) {
        fclose(fp);
        (void)ss_atomic_inc64(&s_adm_fails);
        return;
    }
    while (fgets(line, (int)sizeof(line), fp) != NULL) {
        char *p = line;
        char *nl = strpbrk(p, "\r\n");
        if (nl != NULL) {
            *nl = '\0';
        }
        while (*p == ' ' || *p == '\t') {
            p++;
        }
        if (*p == '\0' || *p == '#') {
            continue;
        }
        if (strncmp(p, "version ", 8) == 0) {
            continue;
        }
        if (strncmp(p, "pid ", 4) == 0) {
            pid = strtoull(p + 4, NULL, 10);
            has_pid = 1;
            continue;
        }
        if (strncmp(p, "keepclinit ", 11) == 0) {
            keep_clinit = (p[11] == '1') ? 1 : 0;
            continue;
        }
        if (strncmp(p, "class ", 6) == 0) {
            char *name = p + 6;
            char *end = name + strlen(name);
            while (end > name && (end[-1] == ' ' || end[-1] == '\t')) {
                *--end = '\0';
            }
            if (*name != '\0' && count < 8192) {
                if (ss_hollow_target_insert(table, name, strlen(name))) {
                    count++;
                }
            }
            continue;
        }
    }
    fclose(fp);

    if (!has_pid || pid != ss_hollow_pid() || count <= 0) {
        free(table);
        table = NULL;
        active = 0;
        count = 0;
    } else {
        active = 1;
    }
    ss_admission_publish(table, count, keep_clinit, active);
    if (s_adm_last_logged_active != active || s_adm_last_logged_count != count) {
        s_adm_last_logged_active = active;
        s_adm_last_logged_count = count;
        ss_log(SS_LEVEL_INFO, "admission.hold.load",
               "active=%d classes=%d keepclinit=%d pidMatch=%d file=%s",
               active, count, keep_clinit, (active && has_pid) ? 1 : 0, path);
    }
}

static int ss_admission_is_target(const char *name, int *out_keep_clinit)
{
    int found = 0;
    int active = 0;
    int keep = 1;
    unsigned int *table = NULL;

    ss_hollow_target_lock();
    active = s_adm_active;
    table = s_adm_table;
    keep = s_adm_keep_clinit;
    if (active && table != NULL && name != NULL && name[0] != '\0') {
        found = ss_hollow_table_contains(table, name);
    }
    ss_hollow_target_unlock();
    if (out_keep_clinit != NULL) {
        *out_keep_clinit = keep;
    }
    return found;
}

static void ss_admission_summary(void)
{
    if (s_adm_hits > 0 || s_adm_fails > 0 || s_adm_count > 0) {
        ss_log(SS_LEVEL_INFO, "admission.hold.summary",
               "classes=%d hits=%lld fails=%lld keepclinit=%d",
               s_adm_count, s_adm_hits, s_adm_fails, s_adm_keep_clinit);
    }
}

/* 平台/我方类：即使 Java 侧写错了也不在 native 侧替换。斜杠形式（CFLH 的 name 是内部名）。 */
static const char *const SS_HOLLOW_REFUSED_PREFIXES[] = {
    "java/", "javax/", "jdk/", "sun/", "com/sun/",
    "net/minecraft/", "net/minecraftforge/", "cpw/mods/", "org/spongepowered/",
    "com/mojang/", "org/objectweb/asm/", "org/slf4j/", "org/apache/logging/",
    "io/netty/", "it/unimi/", "org/lwjgl/", "com/google/",
    "cn/autoforged/star_sword_mod_1785589476/",
    "cn/autoforged/star_sword_early/"
};

static unsigned long long ss_hollow_pid(void)
{
#if defined(_WIN32)
    return (unsigned long long)GetCurrentProcessId();
#else
    return (unsigned long long)getpid();
#endif
}

/* ---- P2：persist 清单 / CodeSource / 状态文件 ---------------------------- */

static void ss_hollow_write_status(void);
static void ss_hollow_copy_field(const char *line, size_t key_len,
                                 char *dst, size_t dst_size);

static int ss_hollow_is_hex64(const char *value)
{
    size_t i = 0;

    if (value == NULL || strlen(value) != 64u) {
        return 0;
    }
    for (i = 0; i < 64u; i++) {
        char c = value[i];
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
            return 0;
        }
    }
    return 1;
}

/* 路径归一化：反斜杠→斜杠、URL 伪协议（union:/file:）还原成盘符路径。 */
static void ss_hollow_normalize_path(const char *in, char *out, size_t out_size)
{
    char raw[SS_MAX_PATH];
    char *p = NULL;
    char *cut = NULL;
    size_t i = 0;
    size_t j = 0;

    if (out == NULL || out_size == 0u) {
        return;
    }
    out[0] = '\0';
    if (in == NULL) {
        return;
    }
    ss_strlcpy(raw, in, sizeof(raw));
    p = ss_trim(raw);
    /* union:/C:/mods/x.jar%23123!/ -> C:/mods/x.jar */
    if (strncmp(p, "union:", 6) == 0) {
        p += 6;
    } else if (strncmp(p, "file:", 5) == 0) {
        p += 5;
    }
    cut = strstr(p, "!/");
    if (cut != NULL) {
        *cut = '\0';
    }
    cut = strstr(p, "%23");
    if (cut == NULL) {
        cut = strchr(p, '#');
    }
    if (cut != NULL) {
        *cut = '\0';
    }
    if (p[0] == '/' && p[1] == '/' && p[2] != '\0') {
        p += 2; /* file:///C:/... */
    }
    if (p[0] == '/' && p[2] == ':') {
        p += 1; /* /C:/... -> C:/... */
    }
    for (i = 0; p[i] != '\0' && j + 1u < out_size; i++) {
        char c = p[i];
        if (c == '\\') {
            c = '/';
        }
        out[j++] = c;
    }
    out[j] = '\0';
}

static int ss_hollow_ci_equal(const char *a, const char *b)
{
    return (a != NULL && b != NULL) ? (ss_strcasecmp_ascii(a, b) == 0) : 0;
}

static int ss_hollow_ci_starts(const char *value, const char *prefix)
{
    size_t i = 0;

    if (value == NULL || prefix == NULL) {
        return 0;
    }
    for (i = 0; prefix[i] != '\0'; i++) {
        char a = value[i];
        char b = prefix[i];
        if (a == '\0') {
            return 0;
        }
        if (a >= 'A' && a <= 'Z') {
            a = (char)(a - 'A' + 'a');
        }
        if (b >= 'A' && b <= 'Z') {
            b = (char)(b - 'A' + 'a');
        }
        if (a != b) {
            return 0;
        }
    }
    return 1;
}

static int ss_hollow_ci_ends(const char *value, const char *suffix)
{
    size_t vn = 0;
    size_t sn = 0;

    if (value == NULL || suffix == NULL) {
        return 0;
    }
    vn = strlen(value);
    sn = strlen(suffix);
    if (sn > vn) {
        return 0;
    }
    return ss_hollow_ci_equal(value + (vn - sn), suffix);
}

/* 从 CFLH 的 protection_domain 取 CodeSource URL 并归一化；失败返回 0。 */
static int ss_hollow_codesource_path(JNIEnv *env, jobject protection_domain,
                                     char *out, size_t out_size)
{
    jclass pd_class = NULL;
    jobject code_source = NULL;
    jclass cs_class = NULL;
    jobject location = NULL;
    jclass url_class = NULL;
    jmethodID method = NULL;
    jstring text = NULL;
    const char *utf = NULL;
    int ok = 0;

    if (env == NULL || protection_domain == NULL || out == NULL || out_size == 0u) {
        return 0;
    }
    out[0] = '\0';
    pd_class = (*env)->GetObjectClass(env, protection_domain);
    if (pd_class == NULL) {
        goto done;
    }
    method = (*env)->GetMethodID(env, pd_class, "getCodeSource",
                                 "()Ljava/security/CodeSource;");
    if (method == NULL) {
        goto done;
    }
    code_source = (*env)->CallObjectMethod(env, protection_domain, method);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        goto done;
    }
    if (code_source == NULL) {
        goto done;
    }
    cs_class = (*env)->GetObjectClass(env, code_source);
    if (cs_class == NULL) {
        goto done;
    }
    method = (*env)->GetMethodID(env, cs_class, "getLocation", "()Ljava/net/URL;");
    if (method == NULL) {
        goto done;
    }
    location = (*env)->CallObjectMethod(env, code_source, method);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        goto done;
    }
    if (location == NULL) {
        goto done;
    }
    url_class = (*env)->GetObjectClass(env, location);
    if (url_class == NULL) {
        goto done;
    }
    method = (*env)->GetMethodID(env, url_class, "toString", "()Ljava/lang/String;");
    if (method == NULL) {
        goto done;
    }
    text = (jstring)(*env)->CallObjectMethod(env, location, method);
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
        goto done;
    }
    if (text == NULL) {
        goto done;
    }
    utf = (*env)->GetStringUTFChars(env, text, NULL);
    if (utf == NULL) {
        goto done;
    }
    ss_hollow_normalize_path(utf, out, out_size);
    ok = (out[0] != '\0') ? 1 : 0;

done:
    if (utf != NULL && text != NULL) {
        (*env)->ReleaseStringUTFChars(env, text, utf);
    }
    if (text != NULL) {
        (*env)->DeleteLocalRef(env, text);
    }
    if (url_class != NULL) {
        (*env)->DeleteLocalRef(env, url_class);
    }
    if (location != NULL) {
        (*env)->DeleteLocalRef(env, location);
    }
    if (cs_class != NULL) {
        (*env)->DeleteLocalRef(env, cs_class);
    }
    if (code_source != NULL) {
        (*env)->DeleteLocalRef(env, code_source);
    }
    if (pd_class != NULL) {
        (*env)->DeleteLocalRef(env, pd_class);
    }
    if ((*env)->ExceptionCheck(env)) {
        (*env)->ExceptionClear(env);
    }
    return ok;
}

/* CodeSource 文件字节的 SHA-256 是否等于期望值（只用于内嵌 jar 的 SHA 兜底匹配）。 */
static int ss_hollow_file_sha_matches(const char *path, const char *expected)
{
    unsigned char *data = NULL;
    size_t len = 0;
    char err[128];
    char hex[65];

    if (path == NULL || path[0] == '\0' || expected == NULL || expected[0] == '\0') {
        return 0;
    }
    if (ss_read_file_all(path, SS_HOLLOW_MAX_SOURCE_SHA_BYTES, &data, &len,
                         err, sizeof(err)) != 0 || data == NULL) {
        if (data != NULL) {
            free(data);
        }
        return 0;
    }
    ss_sha256_hex(data, len, hex);
    free(data);
    return ss_hollow_ci_equal(hex, expected);
}

/* CodeSource 是否严格等于外层 jar（外层类的唯一放行判据）。 */
static int ss_hollow_codesource_is_outer(const char *source)
{
    char normalized[SS_MAX_PATH];
    char outer[SS_MAX_PATH];
    char prefixed[SS_MAX_PATH + 2];

    ss_hollow_normalize_path(source, normalized, sizeof(normalized));
    ss_hollow_normalize_path(s_persist_jar, outer, sizeof(outer));
    if (normalized[0] == '\0' || outer[0] == '\0') {
        return 0;
    }
    if (ss_hollow_ci_equal(normalized, outer)) {
        return 1;
    }
    snprintf(prefixed, sizeof(prefixed), "%s!", outer);
    if (ss_hollow_ci_starts(normalized, prefixed)) {
        return 1;
    }
    snprintf(prefixed, sizeof(prefixed), "%s/", outer);
    return ss_hollow_ci_starts(normalized, prefixed);
}

/*
 * CodeSource 是否精确命中某个内嵌 jar：相对路径相等，或文件名看起来像且文件 SHA 与
 * persist 的 nested SHA 一致。返回 0 表示没命中（内嵌类可降级 unverified）。
 */
static int ss_hollow_codesource_nested_match(const char *source)
{
    char normalized[SS_MAX_PATH];
    int i = 0;

    ss_hollow_normalize_path(source, normalized, sizeof(normalized));
    if (normalized[0] == '\0') {
        return 0;
    }
    for (i = 0; i < s_persist_nested_count; i++) {
        char nested[SS_MAX_PATH];
        char rel[SS_MAX_PATH + 2];

        ss_hollow_normalize_path(s_persist_nested[i], nested, sizeof(nested));
        if (nested[0] == '\0') {
            continue;
        }
        if (ss_hollow_ci_equal(normalized, nested)) {
            return 1;
        }
        snprintf(rel, sizeof(rel), "/%s", nested);
        if (ss_hollow_ci_ends(normalized, rel)) {
            return 1;
        }
    }
    /*
     * SHA 优先：文件名像/不像内嵌 jar，都只认"文件 SHA 与某个 nested SHA 一致"。
     * 内嵌 jar 被改名、解包到临时目录时仍能归到 exact。
     */
    for (i = 0; i < s_persist_nested_count; i++) {
        if (ss_hollow_file_sha_matches(source, s_persist_nested_sha[i])) {
            return 1;
        }
    }
    return 0;
}

/*
 * persist 命中时的归属复核（软硬分级）：
 *  - 外层类：CodeSource 必须严格等于外层 jar，否则拒绝；
 *  - 内嵌类：归到外层/某个内嵌 SHA ⇒ exact；临时解包路径/无法归属但类名在清单里
 *    ⇒ unverified 放行并记 dispatch.persist.sourceUnverified（限频）。
 * 类名不在 persist 清单里的根本不会走到这里（ss_hollow_persist_is_target 已是硬门）。
 */
static int ss_hollow_persist_codesource_ok(JNIEnv *env, jobject protection_domain,
                                           const char *slash_name)
{
    char source[SS_MAX_PATH];
    int have_source = 0;
    int nested = ss_hollow_persist_is_nested(slash_name);
    long long count = 0;

    have_source = ss_hollow_codesource_path(env, protection_domain, source, sizeof(source));
    if (have_source && ss_hollow_codesource_is_outer(source)) {
        (void)ss_atomic_inc64(&s_persist_exact);
        return 1;
    }
    if (nested) {
        if (have_source && ss_hollow_codesource_nested_match(source)) {
            (void)ss_atomic_inc64(&s_persist_exact);
            return 1;
        }
        count = ss_atomic_inc64(&s_persist_unverified);
        if (count <= 20 || (count % 100) == 0) {
            ss_log(SS_LEVEL_WARN, "dispatch.persist.sourceUnverified",
                   "class=%s source=%s expected=%s action=allow count=%lld",
                   slash_name,
                   have_source ? source : "<null>",
                   s_persist_jar, count);
        }
        return 1;
    }
    count = ss_atomic_inc64(&s_persist_refused);
    (void)ss_atomic_inc64(&s_persist_mismatch);
    if (count <= 20 || (count % 100) == 0) {
        ss_log(SS_LEVEL_WARN, "dispatch.persist.mismatch",
               "class=%s source=%s expected=%s action=refuse count=%lld",
               slash_name, have_source ? source : "<null>", s_persist_jar, count);
    }
    return 0;
}

/* 写 <hollowdir>/persist.status；tmp+rename，失败只记 DEBUG，不影响类加载。 */
static void ss_hollow_write_status(void)
{
    char path[SS_MAX_PATH];
    char tmp[SS_MAX_PATH];
    char body[1024];
    FILE *file = NULL;
    int len = 0;

    if (!s_inited) {
        return;
    }
    ss_path_join(path, sizeof(path), s_dir, "persist.status");
    ss_strlcpy(tmp, path, sizeof(tmp));
    if (strlen(tmp) + 5u < sizeof(tmp)) {
        strcat(tmp, ".tmp");
    }
    len = snprintf(body, sizeof(body),
                   "pid=%llu\nloaded=%d\nclasses=%d\njars=%d\nsha12=%.12s\n"
                   "hits=%lld\nexact=%lld\nunverified=%lld\nrefused=%lld\nmismatch=%lld\n",
                   ss_hollow_pid(),
                   (s_persist_loaded && s_persist_table != NULL) ? 1 : 0,
                   s_persist_classes, s_persist_jars,
                   s_persist_sha[0] == '\0' ? "(unset)" : s_persist_sha,
                   s_persist_hits, s_persist_exact, s_persist_unverified,
                   s_persist_refused, s_persist_mismatch);
    if (len <= 0) {
        return;
    }
    file = fopen(tmp, "wb");
    if (file == NULL) {
        return;
    }
    (void)fwrite(body, 1, (size_t)len, file);
    (void)fflush(file);
    (void)fclose(file);
    (void)remove(path);
    if (rename(tmp, path) != 0) {
        (void)remove(path);
        (void)rename(tmp, path);
    }
}

/* 启动时加载 persist.tsv：成功则建内存类名表；不存在/非法只记一条并回落 active.tsv。 */
static void ss_hollow_load_persist(void)
{
    char path[SS_MAX_PATH];
    unsigned char *data = NULL;
    size_t len = 0;
    char err[128];
    char *p = NULL;
    char *end = NULL;
    unsigned int *targets = NULL;
    unsigned int *nested_targets = NULL;
    long version = -1;
    char jar[SS_MAX_PATH];
    char sha[SS_SHA256_HEX_SIZE];
    int classes = 0;
    int nested = 0;
    int nested_classes = 0;
    int overflow = 0;
    const char *reason = NULL;

    s_persist_checked = 1;
    s_persist_loaded = 0;
    s_persist_table = NULL;
    s_persist_nested_table = NULL;
    s_persist_classes = 0;
    s_persist_nested_classes = 0;
    s_persist_jars = 0;
    s_persist_nested_count = 0;
    s_persist_jar[0] = '\0';
    s_persist_sha[0] = '\0';

    ss_path_join(path, sizeof(path), s_dir, "persist.tsv");
    if (ss_read_file_all(path, SS_HOLLOW_PERSIST_MAX_BYTES, &data, &len, err, sizeof(err)) != 0
        || data == NULL || len == 0) {
        if (data != NULL) {
            free(data);
        }
        ss_log(SS_LEVEL_DEBUG, "dispatch.persist.load",
               "classes=0 jars=0 reason=noFile path=%s", path);
        return;
    }

    targets = (unsigned int *)calloc(SS_HOLLOW_TARGET_SLOTS, sizeof(unsigned int));
    if (targets == NULL) {
        free(data);
        ss_log(SS_LEVEL_WARN, "dispatch.persist.load",
               "classes=0 jars=0 reason=allocFailed path=%s", path);
        return;
    }
    nested_targets = (unsigned int *)calloc(SS_HOLLOW_TARGET_SLOTS, sizeof(unsigned int));
    if (nested_targets == NULL) {
        /* 分配失败不影响主清单；没有 nclass 表时所有类按外层硬校验（保守）。 */
        ss_log(SS_LEVEL_DEBUG, "dispatch.persist.load",
               "reason=nestedAllocFailed action=outerOnlyHardCheck path=%s", path);
    }
    jar[0] = '\0';
    sha[0] = '\0';

    p = (char *)data;
    end = p + len;
    while (p < end) {
        char *line = p;
        char *nl = (char *)memchr(p, '\n', (size_t)(end - p));
        if (nl != NULL) {
            *nl = '\0';
            p = nl + 1;
        } else {
            p = end;
        }
        if (line[0] == '\0' || line[0] == '#') {
            continue;
        }
        if (strncmp(line, "version\t", 8) == 0) {
            char *value = line + 8;
            char *tail = NULL;
            version = strtol(value, &tail, 10);
        } else if (strncmp(line, "jar\t", 4) == 0) {
            ss_hollow_copy_field(line, 4, jar, sizeof(jar));
        } else if (strncmp(line, "sha256\t", 7) == 0) {
            ss_hollow_copy_field(line, 7, sha, sizeof(sha));
        } else if (strncmp(line, "nested\t", 7) == 0) {
            char rel[SS_HOLLOW_NESTED_REL_LEN];
            char nsha[SS_SHA256_HEX_SIZE];
            const char *value = line + 7;
            size_t n = strcspn(value, "\t");
            if (n == 0u || n + 1u >= sizeof(rel)) {
                reason = "badNested";
                break;
            }
            memcpy(rel, value, n);
            rel[n] = '\0';
            if (value[n] != '\t') {
                reason = "badNested";
                break;
            }
            {
                const char *sha_start = value + n + 1;
                size_t sn = strcspn(sha_start, "\t\r\n");
                if (sn >= sizeof(nsha)) {
                    reason = "badNested";
                    break;
                }
                memcpy(nsha, sha_start, sn);
                nsha[sn] = '\0';
            }
            if (!ss_hollow_is_hex64(nsha)) {
                reason = "badNestedSha";
                break;
            }
            if (s_persist_nested_count < SS_HOLLOW_MAX_NESTED) {
                ss_strlcpy(s_persist_nested[s_persist_nested_count], rel, SS_HOLLOW_NESTED_REL_LEN);
                ss_strlcpy(s_persist_nested_sha[s_persist_nested_count], nsha,
                           SS_SHA256_HEX_SIZE);
                s_persist_nested_count++;
            }
            nested++;
        } else if (strncmp(line, "class\t", 6) == 0) {
            const char *name = line + 6;
            size_t n = strcspn(name, "\r\n");
            if (n == 0u || n >= SS_MAX_CLASS_NAME) {
                reason = "badClass";
                break;
            }
            if (classes >= (int)SS_HOLLOW_MAX_TARGETS
                || !ss_hollow_target_insert(targets, name, n)) {
                overflow = 1;
                reason = "tooManyClasses";
                break;
            }
            classes++;
        } else if (strncmp(line, "nclass\t", 7) == 0) {
            const char *name = line + 7;
            size_t n = strcspn(name, "\r\n");
            if (n == 0u || n >= SS_MAX_CLASS_NAME) {
                reason = "badNestedClass";
                break;
            }
            if (nested_targets != NULL
                && (nested_classes >= (int)SS_HOLLOW_MAX_TARGETS
                    || !ss_hollow_target_insert(nested_targets, name, n))) {
                overflow = 1;
                reason = "tooManyNestedClasses";
                break;
            }
            nested_classes++;
        }
    }
    free(data);

    if (reason == NULL) {
        if (version != 1L) {
            reason = "badVersion";
        } else if (jar[0] == '\0') {
            reason = "missingJar";
        } else if (!ss_hollow_is_hex64(sha)) {
            reason = "badSha256";
        } else if (classes <= 0) {
            reason = "noClasses";
        }
    }
    if (reason != NULL || overflow) {
        free(targets);
        free(nested_targets);
        s_persist_nested_count = 0;
        ss_log(SS_LEVEL_WARN, "dispatch.persist.load",
               "classes=0 jars=0 reason=%s path=%s action=fallbackToActive",
               reason == NULL ? "overflow" : reason, path);
        ss_hollow_write_status();
        return;
    }

    ss_strlcpy(s_persist_jar, jar, sizeof(s_persist_jar));
    ss_strlcpy(s_persist_sha, sha, sizeof(s_persist_sha));
    ss_hollow_target_lock();
    s_persist_table = targets;
    s_persist_nested_table = nested_targets;
    s_persist_classes = classes;
    s_persist_nested_classes = nested_classes;
    s_persist_jars = 1 + nested;
    s_persist_loaded = 1;
    ss_hollow_target_unlock();

    ss_log(SS_LEVEL_INFO, "dispatch.persist.load",
           "classes=%d jars=%d jar=%s sha12=%.12s nested=%d nestedClasses=%d path=%s",
           classes, 1 + nested, s_persist_jar, s_persist_sha, nested, nested_classes, path);
    ss_hollow_write_status();
}

void ss_hollow_init(const char *dir)
{
    if (dir == NULL || dir[0] == '\0') {
        dir = "config/star_sword/hollow";
    }
    ss_strlcpy(s_dir, dir, sizeof(s_dir));
    s_active = 0;
    s_state_checked = 0;
    s_last_refresh_ms = 0;
    s_pid_in_file = 0;
    s_jar_path[0] = '\0';
    s_jar_sha[0] = '\0';
    s_inited = 1;
    ss_log(SS_LEVEL_INFO, "hollow.init",
           "dir=%s mode=nativeGenerated+preGeneratedFallback+persist pid=%llu",
           s_dir, ss_hollow_pid());
    /* P2：persist.tsv 在 OnLoad/OnAttach 初始化期加载（不是 CFLH 惰性读），
     * 因此本进程后续第一个类加载就能命中。 */
    ss_hollow_load_persist();
}

int ss_hollow_active(void)
{
    return (s_active || (s_persist_loaded && s_persist_table != NULL)) ? 1 : 0;
}

int ss_hollow_persist_loaded(void)
{
    return (s_persist_loaded && s_persist_table != NULL) ? 1 : 0;
}

/* 解析 "pid\t<digits>"；成功返回 1。 */
static int ss_hollow_parse_pid(const char *line, unsigned long long *out)
{
    const char *p = NULL;
    unsigned long long value = 0;

    if (line == NULL || out == NULL) {
        return 0;
    }
    if (strncmp(line, "pid\t", 4) != 0) {
        return 0;
    }
    p = line + 4;
    if (*p < '0' || *p > '9') {
        return 0;
    }
    while (*p >= '0' && *p <= '9') {
        value = value * 10ull + (unsigned long long)(*p - '0');
        p++;
    }
    *out = value;
    return 1;
}

/* 复制一行里 tab 后面的值到 dst（去尾随 \r\n）；超长截断。 */
static void ss_hollow_copy_field(const char *line, size_t key_len,
                                 char *dst, size_t dst_size)
{
    const char *value = line + key_len;
    size_t i = 0;

    while (value[i] != '\0' && value[i] != '\r' && value[i] != '\n' && i + 1 < dst_size) {
        dst[i] = value[i];
        i++;
    }
    dst[i] = '\0';
}

/* 读取并解析 active.tsv；只在状态变化时打日志。 */
static void ss_hollow_refresh(void)
{
    char path[SS_MAX_PATH];
    unsigned char *data = NULL;
    size_t len = 0;
    char err[128];
    unsigned long long pid = ss_hollow_pid();
    unsigned long long file_pid = 0;
    int have_pid = 0;
    int active = 0;
    int was_active = s_active;
    char *p = NULL;
    char *end = NULL;
    unsigned int *targets = NULL;
    int target_count = 0;
    int target_overflow = 0;

    if (!s_inited) {
        return;
    }
    ss_path_join(path, sizeof(path), s_dir, "active.tsv");
    if (ss_read_file_all(path, SS_HOLLOW_ACTIVE_MAX_BYTES, &data, &len, err, sizeof(err)) != 0
        || data == NULL || len == 0) {
        if (was_active) {
            ss_log(SS_LEVEL_INFO, "hollow.state", "active=0 reason=noActiveFile action=failOpen");
        }
        s_active = 0;
        s_state_checked = 1;
        ss_hollow_publish_targets(NULL, 0);
        if (data != NULL) {
            free(data);
        }
        return;
    }

    targets = (unsigned int *)calloc(SS_HOLLOW_TARGET_SLOTS, sizeof(unsigned int));
    if (targets == NULL) {
        /* 分配失败：发布"不可用"，lookup 会保守地回退到逐类文件存在性检查。 */
        target_overflow = 1;
    }

    /* 逐行扫描：pid / jar / sha256 / class（class 清单用于内存目标预筛）。 */
    s_jar_path[0] = '\0';
    s_jar_sha[0] = '\0';
    p = (char *)data;
    end = p + len;
    while (p < end) {
        char *line = p;
        char *nl = (char *)memchr(p, '\n', (size_t)(end - p));
        if (nl != NULL) {
            *nl = '\0';
            p = nl + 1;
        } else {
            p = end;
        }
        if (line[0] == '\0' || line[0] == '#') {
            continue;
        }
        if (!have_pid && ss_hollow_parse_pid(line, &file_pid)) {
            have_pid = 1;
        } else if (strncmp(line, "jar\t", 4) == 0 && s_jar_path[0] == '\0') {
            ss_hollow_copy_field(line, 4, s_jar_path, sizeof(s_jar_path));
        } else if (strncmp(line, "sha256\t", 7) == 0 && s_jar_sha[0] == '\0') {
            ss_hollow_copy_field(line, 7, s_jar_sha, sizeof(s_jar_sha));
        } else if (strncmp(line, "class\t", 6) == 0 && targets != NULL && !target_overflow) {
            const char *name = line + 6;
            size_t n = strcspn(name, "\r\n");
            if (n > 0u && n < SS_MAX_CLASS_NAME) {
                if (target_count >= (int)SS_HOLLOW_MAX_TARGETS
                    || !ss_hollow_target_insert(targets, name, n)) {
                    target_overflow = 1;
                } else {
                    target_count++;
                }
            }
        }
    }
    free(data);

    if (target_overflow) {
        free(targets);
        targets = NULL;
        target_count = 0;
    }
    ss_hollow_publish_targets(targets, target_count);

    active = (have_pid && file_pid == pid) ? 1 : 0;
    s_pid_in_file = file_pid;
    if (active) {
        s_active = 1;
        if (!was_active) {
            ss_log(SS_LEVEL_INFO, "hollow.state",
                   "active=1 pid=%llu jar=%s sha12=%.12s classesDir=%s targets=%d",
                   file_pid, s_jar_path[0] == '\0' ? "(unset)" : s_jar_path,
                   s_jar_sha[0] == '\0' ? "(unset)" : s_jar_sha, s_dir,
                   target_count);
        }
    } else {
        s_active = 0;
        if (was_active || !s_state_checked) {
            ss_log(SS_LEVEL_INFO, "hollow.state",
                   "active=0 reason=%s filePid=%llu selfPid=%llu action=failOpen",
                   have_pid ? "pid-mismatch" : "noPidLine", file_pid, pid);
        }
    }
    s_state_checked = 1;
}

static int ss_hollow_refused(const char *slash_name)
{
    size_t i = 0;

    if (slash_name == NULL || slash_name[0] == '\0' || slash_name[0] == '[') {
        return 1;
    }
    /* 只接受规范的内部名：不允许绝对路径/盘符/反斜杠/上跳，避免把文件名当路径注入。 */
    if (slash_name[0] == '/' || slash_name[0] == '\\' || strchr(slash_name, ':') != NULL
        || strstr(slash_name, "..") != NULL || strchr(slash_name, '\\') != NULL) {
        return 1;
    }
    for (i = 0; i < sizeof(SS_HOLLOW_REFUSED_PREFIXES) / sizeof(SS_HOLLOW_REFUSED_PREFIXES[0]); i++) {
        if (ss_starts_with(slash_name, SS_HOLLOW_REFUSED_PREFIXES[i])) {
            return 1;
        }
    }
    return 0;
}

/* 把生成的/malloc 字节 Allocate 给 JVM；成功返回 1 并填充 out。 */
static int ss_hollow_handoff(jvmtiEnv *jvmti_env, const unsigned char *bytes, size_t len,
                             unsigned char **out_data, int *out_len, jvmtiError *out_err)
{
    unsigned char *mem = NULL;
    jvmtiError err;

    if (bytes == NULL || len == 0 || len > (size_t)INT_MAX
        || out_data == NULL || out_len == NULL) {
        if (out_err != NULL) {
            *out_err = JVMTI_ERROR_ILLEGAL_ARGUMENT;
        }
        return 0;
    }
    err = (*jvmti_env)->Allocate(jvmti_env, (jlong)len, &mem);
    if (err != JVMTI_ERROR_NONE || mem == NULL) {
        if (out_err != NULL) {
            *out_err = err;
        }
        return 0;
    }
    memcpy(mem, bytes, len);
    *out_data = mem;
    *out_len = (int)len;
    if (out_err != NULL) {
        *out_err = JVMTI_ERROR_NONE;
    }
    return 1;
}

int ss_hollow_lookup(jvmtiEnv *jvmti_env, JNIEnv *jni_env, jobject protection_domain,
                     const char *slash_name,
                     const unsigned char *class_data, size_t class_data_len,
                     unsigned char **out_data, int *out_len)
{
    char class_file[SS_MAX_PATH];
    unsigned char *generated = NULL;
    size_t generated_len = 0;
    int generated_methods = 0;
    char gen_reason[64];
    unsigned char *bytes = NULL;
    size_t len = 0;
    char err[128];
    jvmtiError aerr = JVMTI_ERROR_NONE;
    long long hits = 0;
    long long genfails = 0;
    int persist_target = 0;
    int admission_target = 0;
    int admission_keep_clinit = 1;

    if (out_data == NULL || out_len == NULL) {
        return 0;
    }
    *out_data = NULL;
    *out_len = 0;
    if (jvmti_env == NULL || slash_name == NULL) {
        return 0;
    }

    /*
     * B 段 nativecmd 的原字节抓取点：
     * 本函数在 ClassFileLoadHook 里对**所有**非空名的类回调（replaced/name_null 除外），
     * 且带着 jvmti_env/jni_env/原始 class_data。把抓取挂在这里，可以避免改动
     * ss_hook.c（该文件由另一条流单独维护）。未 pending 时只是一次原子读，零开销。
     */
    ss_restore_capture_hook(jvmti_env, jni_env, NULL, slash_name,
                            class_data, class_data_len);

    if (!s_inited) {
        return 0;
    }
    if (ss_now_ms() - s_last_refresh_ms >= SS_HOLLOW_REFRESH_MS || !s_state_checked) {
        s_last_refresh_ms = ss_now_ms();
        ss_hollow_refresh();
        ss_admission_refresh();
    } else if (!s_adm_checked
               || ss_now_ms() - s_adm_last_refresh_ms >= SS_ADMISSION_REFRESH_MS) {
        ss_admission_refresh();
    }
    /* persist 优先：persist.tsv 已加载时只认它的类名集合；否则回到 active.tsv 的 PID 门。
     * 3-4：AdmissionHold 的 V1 持有表独立于两者，任何情况下都参与判定。 */
    persist_target = ss_hollow_persist_is_target(slash_name);
    admission_target = ss_admission_is_target(slash_name, &admission_keep_clinit);
    if (!persist_target && !s_active && !admission_target) {
        return 0;
    }
    if (ss_hollow_refused(slash_name)) {
        /* 平台/我方类：正常路径（active 生效后每次类加载都会走到这里），只计数不写日志。 */
        (void)ss_atomic_inc64(&s_refused);
        return 0;
    }

    {
        char rel[SS_MAX_PATH];
        size_t n = strlen(slash_name);
        if (n + 16 >= sizeof(rel)) {
            (void)ss_atomic_inc64(&s_fails);
            ss_log(SS_LEVEL_WARN, "dispatch.loadhollow.fail",
                   "class=%s reason=nameTooLong action=failOpen", slash_name);
            return 0;
        }
        memcpy(rel, "classes/", 8);
        memcpy(rel + 8, slash_name, n);
        memcpy(rel + 8 + n, ".class", 7); /* 含 NUL */
        ss_path_join(class_file, sizeof(class_file), s_dir, rel);
    }

    /*
     * 目标集合门：
     *  - persist 命中：启动时已建内存表，CFLH 从第一个类起就能命中；命中后必须过 CodeSource
     *    归属复核（外层/内嵌 jar 组），不一致记 dispatch.persist.mismatch 并拒绝；
     *  - 否则沿用 active.tsv：先查内存哈希，再确认 classes/<internal>.class 标记。
     */
    if (persist_target) {
        if (!ss_hollow_persist_codesource_ok(jni_env, protection_domain, slash_name)) {
            return 0;
        }
    } else if (admission_target) {
        /* V1 持有表按类名命中；平台/我方前缀已在上面拒绝。 */
    } else {
        if (!ss_hollow_name_is_target(slash_name)) {
            long long missing = ss_atomic_inc64(&s_missing);
            if (missing <= 10 || (missing % 100) == 0) {
                ss_log(SS_LEVEL_DEBUG, "dispatch.loadhollow.miss",
                       "class=%s reason=notTarget count=%lld", slash_name, missing);
            }
            return 0;
        }
        if (!ss_file_exists(class_file)) {
            long long missing = ss_atomic_inc64(&s_missing);
            if (missing <= 10 || (missing % 100) == 0) {
                ss_log(SS_LEVEL_DEBUG, "dispatch.loadhollow.miss",
                       "class=%s reason=targetFileMissing count=%lld", slash_name, missing);
            }
            return 0;
        }
    }

    if (class_data == NULL || class_data_len < 10) {
        (void)ss_atomic_inc64(&s_fails);
        ss_log(SS_LEVEL_WARN, "dispatch.loadhollow.fail",
               "class=%s reason=noClassBytes action=failOpen", slash_name);
        return 0;
    }
    if (class_data_len > SS_HOLLOW_MAX_CLASS_BYTES) {
        (void)ss_atomic_inc64(&s_fails);
        ss_log(SS_LEVEL_WARN, "dispatch.loadhollow.fail",
               "class=%s reason=classTooLarge len=%ld action=failOpen",
               slash_name, (long)class_data_len);
        return 0;
    }

    /* ---- 1) native 侧生成（优先） ------------------------------------- */
    gen_reason[0] = '\0';
    if (ss_hollowgen_generate_ex(class_data, class_data_len,
                                 admission_target ? admission_keep_clinit : 1,
                                 &generated, &generated_len,
                                 &generated_methods, gen_reason, sizeof(gen_reason))) {
        if (ss_hollow_handoff(jvmti_env, generated, generated_len,
                              out_data, out_len, &aerr)) {
            free(generated);
            generated = NULL;
            hits = ss_atomic_inc64(&s_hits);
            (void)ss_atomic_inc64(&s_generated);
            if (persist_target) {
                (void)ss_atomic_inc64(&s_persist_hits);
                /* 命中计数要能在 status 里看到；persist 目标集合有限，单次落盘可接受。 */
                ss_hollow_write_status();
            }
            if (admission_target) {
                long long admHits = ss_atomic_inc64(&s_adm_hits);
                if (admHits <= 50 || (admHits % 100) == 0) {
                    ss_log(SS_LEVEL_INFO, "admission.nativehold",
                           "class=%s methods=%d bytes=%ld keepclinit=%d source=nativeGenerated count=%lld",
                           slash_name, generated_methods, (long)generated_len,
                           admission_keep_clinit, admHits);
                }
                ss_log(SS_LEVEL_INFO, "admission.loadhollow",
                       "class=%s methods=%d bytes=%ld keepclinit=%d v=blocked path=nativeCflh",
                       slash_name, generated_methods, (long)generated_len,
                       admission_keep_clinit);
            }
            if (hits <= 50 || (hits % 100) == 0) {
                ss_log(SS_LEVEL_INFO, "dispatch.loadhollow",
                       "class=%s methods=%d bytes=%ld source=nativeGenerated count=%lld persist=%d",
                       slash_name, generated_methods, (long)generated_len,
                       hits, persist_target ? 1 : 0);
            }
            return 1;
        }
        /* 生成成功但 Allocate 失败：记一条并回退预生成文件，绝不让类加载失败。 */
        free(generated);
        generated = NULL;
        gen_reason[0] = '\0';
        snprintf(gen_reason, sizeof(gen_reason), "allocate:%d", (int)aerr);
    }
    if (generated != NULL) {
        free(generated);
        generated = NULL;
    }
    if (gen_reason[0] == '\0') {
        snprintf(gen_reason, sizeof(gen_reason), "generateFailed");
    }
    (void)ss_atomic_inc64(&s_genfails);
    genfails = s_genfails;
    if (genfails <= 20 || (genfails % 100) == 0) {
        ss_log(SS_LEVEL_WARN, "dispatch.loadhollow.fail",
               "class=%s reason=%s action=failOpen fallback=pregenerated count=%lld",
               slash_name, gen_reason, genfails);
    }

    /* ---- 2) 回退：Java 预生成字节（旧路径，保留） ---------------------- */
    if (ss_read_file_all(class_file, SS_HOLLOW_MAX_CLASS_BYTES, &bytes, &len,
                         err, sizeof(err)) != 0 || bytes == NULL || len < 10) {
        long long missing = ss_atomic_inc64(&s_missing);
        if (missing <= 10 || (missing % 100) == 0) {
            ss_log(SS_LEVEL_DEBUG, "dispatch.loadhollow.miss",
                   "class=%s reason=noPreGeneratedBytes count=%lld", slash_name, missing);
        }
        if (bytes != NULL) {
            free(bytes);
        }
        return 0;
    }
    /* CAFEBABE 粗校验：不是 class 文件就 fail-open，绝不把垃圾喂给 JVM。 */
    if (!(bytes[0] == 0xCA && bytes[1] == 0xFE && bytes[2] == 0xBA && bytes[3] == 0xBE)) {
        free(bytes);
        (void)ss_atomic_inc64(&s_fails);
        ss_log(SS_LEVEL_WARN, "dispatch.loadhollow.fail",
               "class=%s reason=badMagic source=preGenerated action=failOpen", slash_name);
        return 0;
    }
    if (!ss_hollow_handoff(jvmti_env, bytes, len, out_data, out_len, &aerr)) {
        free(bytes);
        (void)ss_atomic_inc64(&s_fails);
        ss_log(SS_LEVEL_WARN, "dispatch.loadhollow.fail",
               "class=%s reason=allocatePreGenerated err=%d action=failOpen",
               slash_name, (int)aerr);
        return 0;
    }
    free(bytes);

    hits = ss_atomic_inc64(&s_hits);
    (void)ss_atomic_inc64(&s_fallback);
    if (persist_target) {
        (void)ss_atomic_inc64(&s_persist_hits);
        ss_hollow_write_status();
    }
    if (hits <= 50 || (hits % 100) == 0) {
        ss_log(SS_LEVEL_INFO, "dispatch.loadhollow",
               "class=%s bytes=%ld source=preGenerated fallback=1 persist=%d count=%lld",
               slash_name, (long)len, persist_target ? 1 : 0, hits);
    }
    return 1;
}

void ss_hollow_summary(void)
{
    if (!s_inited) {
        return;
    }
    ss_hollow_write_status();
    ss_log(SS_LEVEL_INFO, "dispatch.loadhollow.summary",
           "active=%d persistLoaded=%d persistClasses=%d persistJars=%d persistNestedClasses=%d "
           "persistHits=%lld persistExact=%lld persistUnverified=%lld persistRefused=%lld "
           "persistMismatch=%lld hits=%lld generated=%lld fallback=%lld genfails=%lld "
           "missing=%lld fails=%lld refused=%lld dir=%s",
           s_active ? 1 : 0, ss_hollow_persist_loaded(), s_persist_classes, s_persist_jars,
           s_persist_nested_classes,
           s_persist_hits, s_persist_exact, s_persist_unverified, s_persist_refused,
           s_persist_mismatch,
           s_hits, s_generated, s_fallback, s_genfails,
           s_missing, s_fails, s_refused, s_dir);
    ss_admission_summary();
}
