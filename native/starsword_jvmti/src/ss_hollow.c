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

/* active.tsv 的 `class\t<internal>` 清单：在内存里做目标集合预筛，
 * 避免对每个类加载都 fopen 一次 classes/<internal>.class。 */
#define SS_HOLLOW_TARGET_SLOTS 16384u
#define SS_HOLLOW_MAX_TARGETS 8192u

static unsigned int *volatile s_target_table = NULL;
static volatile int s_target_table_usable = 0;
static volatile int s_target_count = 0;
static volatile long s_target_lock = 0;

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

/* 平台/我方类：即使 Java 侧写错了也不在 native 侧替换。斜杠形式（CFLH 的 name 是内部名）。 */
static const char *const SS_HOLLOW_REFUSED_PREFIXES[] = {
    "java/", "javax/", "jdk/", "sun/", "com/sun/",
    "net/minecraft/", "net/minecraftforge/", "cpw/mods/", "org/spongepowered/",
    "com/mojang/", "org/objectweb/asm/", "org/slf4j/", "org/apache/logging/",
    "io/netty/", "it/unimi/", "org/lwjgl/", "com/google/",
    "cn/autoforged/star_sword_mod_1785589476/"
};

static unsigned long long ss_hollow_pid(void)
{
#if defined(_WIN32)
    return (unsigned long long)GetCurrentProcessId();
#else
    return (unsigned long long)getpid();
#endif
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
           "dir=%s mode=nativeGenerated+preGeneratedFallback pid=%llu",
           s_dir, ss_hollow_pid());
}

int ss_hollow_active(void)
{
    return s_active ? 1 : 0;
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

int ss_hollow_lookup(jvmtiEnv *jvmti_env, const char *slash_name,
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

    if (out_data == NULL || out_len == NULL) {
        return 0;
    }
    *out_data = NULL;
    *out_len = 0;
    if (jvmti_env == NULL || slash_name == NULL) {
        return 0;
    }

    if (!s_inited) {
        return 0;
    }
    if (ss_now_ms() - s_last_refresh_ms >= SS_HOLLOW_REFRESH_MS || !s_state_checked) {
        s_last_refresh_ms = ss_now_ms();
        ss_hollow_refresh();
    }
    if (!s_active) {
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
     * 目标集合门：先查 active.tsv 的 class 清单（内存哈希，零磁盘 IO），
     * 只有清单里的类才去确认 classes/<internal>.class 标记；非目标类到此为止。
     * 清单不可用（分配/解析失败）时退化为"逐类检查文件存在性"，保持旧行为。
     */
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
    if (ss_hollowgen_generate(class_data, class_data_len, &generated, &generated_len,
                              &generated_methods, gen_reason, sizeof(gen_reason))) {
        if (ss_hollow_handoff(jvmti_env, generated, generated_len,
                              out_data, out_len, &aerr)) {
            free(generated);
            generated = NULL;
            hits = ss_atomic_inc64(&s_hits);
            (void)ss_atomic_inc64(&s_generated);
            if (hits <= 50 || (hits % 100) == 0) {
                ss_log(SS_LEVEL_INFO, "dispatch.loadhollow",
                       "class=%s methods=%d bytes=%ld source=nativeGenerated count=%lld",
                       slash_name, generated_methods, (long)generated_len, hits);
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
    if (hits <= 50 || (hits % 100) == 0) {
        ss_log(SS_LEVEL_INFO, "dispatch.loadhollow",
               "class=%s bytes=%ld source=preGenerated fallback=1 count=%lld",
               slash_name, (long)len, hits);
    }
    return 1;
}

void ss_hollow_summary(void)
{
    if (!s_inited) {
        return;
    }
    ss_log(SS_LEVEL_INFO, "dispatch.loadhollow.summary",
           "active=%d hits=%lld generated=%lld fallback=%lld genfails=%lld "
           "missing=%lld fails=%lld refused=%lld dir=%s",
           s_active ? 1 : 0, s_hits, s_generated, s_fallback, s_genfails,
           s_missing, s_fails, s_refused, s_dir);
}
