/*
 * ss_options.c — options 字符串解析实现
 *
 * 设计原则：
 *  - 健壮：空串、NULL、未知 key、重复 key、超长值、多余逗号、引号都安全处理；
 *  - 无动态分配：全部写入 ss_options 的定长数组；
 *  - 不在这里打日志：此时日志还没初始化，解析结果（unknown/duplicate）留给 ss_agent.c 统一输出。
 */
#include "ss_options.h"
#include "ss_policy.h"
#include "ss_util.h"

#include <string.h>

/* applied 取证请求轮询：默认 250ms，范围 50..5000ms（纯文件 stat，成本可忽略）。 */
#define SS_APPLYDUMP_POLL_DEFAULT_MS 250
#define SS_APPLYDUMP_POLL_MIN_MS     50
#define SS_APPLYDUMP_POLL_MAX_MS     5000

/* 内部 key 枚举（用于重复 key 检测与列表续值） */
enum ss_opt_key {
    SS_KEY_NONE = -1,
    SS_KEY_LOG = 0,
    SS_KEY_LOGLEVEL,
    SS_KEY_PATCHDIR,
    SS_KEY_HOLLOWDIR,
    SS_KEY_SAMPLEPREFIXES,
    SS_KEY_RETRANSFORM,
    SS_KEY_DUMPDIR,
    SS_KEY_DUMPCLASSES,
    SS_KEY_MAXDUMPPERCLASS,
    SS_KEY_MAXDUMPFILES,
    SS_KEY_MAXPERCLASS,
    SS_KEY_MAXTOTAL,
    SS_KEY_SELFTEST,
    SS_KEY_CHECKCLASSES,
    SS_KEY_CHECKDELAY,
    SS_KEY_JNIOPS,
    SS_KEY_JNIOPSAT,
    SS_KEY_JNIOPWAITCLASS,
    SS_KEY_JNIOPSTRIES,
    SS_KEY_JNIOPSINTERVAL,
    SS_KEY_JNIOPSTREPEAT,
    SS_KEY_JNIOPSTREPEATCOUNT,
    SS_KEY_WATCHDOG,
    SS_KEY_BASELINEDIR,
    SS_KEY_VERIFY,
    SS_KEY_RESTORE,
    SS_KEY_SELFHEAL,
    SS_KEY_INVARIANTS,
    SS_KEY_INVARIANTMS,
    SS_KEY_INVARIANTRESTORE,
    SS_KEY_INVARIANTRESTOREMAX,
    SS_KEY_FIELDWATCH,
    SS_KEY_FIELDGUARD,
    SS_KEY_FIELDREPORT,
    SS_KEY_FIELDWATCHMS,
    SS_KEY_FIELDBACKUP,
    SS_KEY_FIELDBACKUPMS,
    SS_KEY_TICKMETHOD,
    SS_KEY_TICKTHREAD,
    SS_KEY_TICKBRIDGE,
    SS_KEY_TICKMS,
    SS_KEY_SNAPSHOT,
    SS_KEY_SNAPSHOTTEST,
    SS_KEY_TABLEWATCH,
    SS_KEY_APPLYDUMP,
    SS_KEY_APPLYDUMPPOLL,
    SS_KEY_ATTACHGUARD,
    SS_KEY_ATTACHGUARDWAIT,
    SS_KEY_ATTACHGUARDSTATUS,
    SS_KEY_ATTACHGUARDTRUST,
    SS_KEY_ATTACHGUARDREADY,
    SS_KEY_ATTACHGUARDREADYWAIT,
    SS_KEY_ATTACHGUARDSOURCE,
    SS_KEY_SSKEY,
    SS_KEY_SSKEYFILE,
    SS_KEY_NATIVECMD,
    SS_KEY_NATIVECMDMS,
    SS_KEY_NATIVECMDSPEC,
    SS_KEY_DEATHTRAP,
    SS_KEY_DEATHTRAPCLASS,
    SS_KEY_DEATHTRAPMETHOD,
    SS_KEY_DEATHTRAPSIG,
    SS_KEY_DEATHTRAPSLOT,
    SS_KEY_DEATHTRAPMS,
    SS_KEY_DEATHTRAPSCREEN,
    SS_KEY_DEATHTRAPHEALTH,
    SS_KEY_DEATHTRAPSCREENFIELD,
    SS_KEY_DEATHTRAPSCREENDESC,
    SS_KEY_DEATHTRAPREMOVED,
    SS_KEY_DEATHTRAPMOUSEFIELD,
    SS_KEY_DEATHTRAPMOUSEDESC,
    SS_KEY_DEATHTRAPGRAB,
    SS_KEY_DEATHTRAPTHREAD,
    SS_KEY_DEATHTRAPSTATUS,
    SS_KEY_DEATHTRAPCALLBACK,
    SS_KEY_CTRL,
    SS_KEY_CTRLMS,
    SS_KEY_CTRLBUDGET,
    SS_KEY_JVMTILOCK,
    SS_KEY_COUNT
};

static const char *const SS_KEY_NAMES[SS_KEY_COUNT] = {
    "log", "loglevel", "patchdir", "hollowdir", "sampleprefixes", "retransform",
    "dumpdir", "dumpclasses", "maxdumpclass", "maxdumpfiles",
    "maxperclass", "maxtotal", "selftest", "checkclasses", "checkdelay",
    "jniops", "jnioplayat", "jniopswaitclass", "jniopstries", "jniopsinterval",
    "jniopsrepeat", "jniopsrepeatcount",
    "watchdog", "baselinedir", "verify", "restore", "selfheal",
    "invariants", "invariantms", "invariantrestore", "invariantrestoremax",
    "fieldwatch", "fieldguard", "fieldreport", "fieldwatchms",
    "fieldbackup", "fieldbackupms",
    "tickmethod", "tickthread", "tickbridge", "tickms",
    "snapshot", "snapshottest", "tablewatch",
    "applydump", "applydumppoll",
    "attachguard", "attachguardwait", "attachguardstatus", "attachguard.trust",
    "attachguardready", "attachguardreadywait", "attachguardsource",
    "sskey", "sskeyfile",
    "nativecmd", "nativecmdms", "nativecmdspec",
    "deathtrap", "deathtrapclass", "deathtrapmethod", "deathtrapsig", "deathtrapslot",
    "deathtrapms",
    "deathtrapscreen", "deathtraphealth", "deathtrapscreenfield", "deathtrapscreendesc",
    "deathtrapremoved", "deathtrapmousefield", "deathtrapmousedesc", "deathtrapgrab",
    "deathtrapthread",
    "deathtrapstatus", "deathtrapcallback",
    "ctrl", "ctrlms", "ctrlbudget", "jvmtilock"
};

/* 把 raw 值两侧的成对双引号去掉（agent options 不是 shell 命令行，但 attach 器可能带引号） */
static char *ss_unquote(char *s)
{
    size_t n = 0;

    if (s == NULL) {
        return s;
    }
    n = strlen(s);
    if (n >= 2 && s[0] == '"' && s[n - 1] == '"') {
        s[n - 1] = '\0';
        s++;
    }
    return s;
}

void ss_options_defaults(ss_options *opts)
{
    if (opts == NULL) {
        return;
    }
    memset(opts, 0, sizeof(*opts));
    ss_strlcpy(opts->log_path, "starsword_jvmti.log", sizeof(opts->log_path));
    opts->patch_dir[0] = '\0';
    /*
     * B3 dispatch 加载期打空默认路径：相对当前进程工作目录（专用服通常就是服务端根目录）。
     * 只读该目录下的 active.tsv；文件不存在 / PID 不匹配 = 完全不生效（默认关闭）。
     */
    ss_strlcpy(opts->hollow_dir, "config/star_sword/hollow", sizeof(opts->hollow_dir));
    opts->retransform_count = 0;
    opts->max_per_class = 3;
    opts->max_total = 20000;
    opts->selftest = 1;
    opts->log_level = SS_LEVEL_INFO;

    /*
     * 运行期字节导出默认关闭：dumpdir 为空 = 不导出。
     * 开启后也必须由 dumpclasses= 显式声明要导出的前缀（不声明则一个类都不写），
     * 并按"每类最多 maxDumpPerClass 次 + 总文件 maxDumpFiles 上限"限流。
     */
    opts->dump_dir[0] = '\0';
    opts->dump_class_count = 0;
    opts->dump_max_per_class = 2;
    opts->dump_max_files = 200;

    /*
     * applied 取证默认**关闭**：applydump=0 = 不创建轮询线程，行为与引入前完全一致。
     * 开启后只轮询 <dumpdir>/applied-request.tsv（运行者/模组显式投递的请求），
     * 用 GetBytecodes 读"当前已应用的方法字节"，写 mode=applied 的 dump.file 事件。
     * 它与基线 dump（ClassFileLoadHook 输入字节）是两种材料，不可混用。
     */
    opts->apply_dump = 0;
    opts->apply_dump_poll_ms = SS_APPLYDUMP_POLL_DEFAULT_MS;

    /*
     * 采样前缀默认**为空**：agent 是通用工具，不认识任何具体目标。
     * 运行者用 samplePrefixes=... 显式声明要观测的包/类前缀（点号形式），
     * 不配置时 hook 只做计数（DEBUG 级别周期打印），不写 hook.callback 采样日志。
     */
    opts->prefix_count = 0;

    /*
     * 运行期已加载类字节回读默认**关闭**：checkClasses= 为空 = 不起 agent 线程，
     * 行为与引入该功能前完全一致（向后兼容）。
     * checkDelay 只在 checkClasses 非空时有意义，单位秒（0 = 立即回读）。
     */
    opts->check_class_count = 0;
    opts->check_delay = 30;

    /*
     * M4 jniops 默认**关闭**：jniops= 为空 = 不读操作声明文件、不起 agent 线程。
     * jniopsAt 只在 jniops 非空时有意义，单位秒（0 = attach 后立即执行）。
     */
    opts->jniops_file[0] = '\0';
    opts->jniops_delay = 10;

    /*
     * M4 jniops 等待类默认**不等待**：jniopswaitclass 为空 = 跳过等待，行为与引入前完全一致。
     * jniopstries=0 表示"按 jniopsinterval 轮询到超时上限"（SS_JNIOPS_WAIT_DEFAULT_MS，60 秒）；
     * tries>0 时以 tries*interval 为等待预算。
     */
    opts->jniops_wait_class_count = 0;
    opts->jniops_tries = 0;
    opts->jniops_interval = 1000;

    /*
     * M4 jniops 多时刻快照默认**关闭**：jniopsrepeat=0 = 同一次 attach 内只执行一轮，
     * 行为与引入该能力前完全一致。非 0 时单位毫秒，是两轮执行之间的间隔；
     * jniopsrepeatcount 是同一 attach 内的**总执行次数**（默认 1），repeat=0 时忽略。
     */
    opts->jniops_repeat_ms = 0;
    opts->jniops_repeat_count = 1;

    /*
     * M5 watchdog 默认**关闭**：watchdog=0 = 不创建常驻线程，行为与引入前完全一致。
     * 非 0 时单位毫秒，是"对已补丁类做一次 RetransformClasses 校验"的周期。
     */
    opts->watchdog_ms = 0;

    /*
     * JVMTI 表私有快照默认**开启**：GetEnv 成功后立刻复制整张 jvmtiInterface_1，
     * 之后写类/查类/注册回调优先走副本；失败只记 WARN 并回到原 env（fail-open）。
     * snapshottest 默认 none = 不执行任何写全局表的取证动作；发布形态不得开启。
     * tablewatch 默认 0 = 不周期比对表变化；非 0 时单位毫秒，只读观测、绝不修表。
     */
    opts->snapshot = 1;
    ss_strlcpy(opts->snapshottest, "none", sizeof(opts->snapshottest));
    opts->tablewatch_ms = 0;

    /*
     * M-E 类字节基线默认**关闭**：baselineDir= 为空 = 不加载基线、不起检测线程。
     * verify=0 时不周期检测；restore 默认 1（检测到 drift 后用基线字节恢复），
     * 但只有 baselineDir 非空且 verify 非 0 时才可能触发恢复。
     */
    opts->baseline_dir[0] = '\0';
    opts->verify_ms = 0;
    opts->restore = 1;

    /*
     * M-E-b 结构/事件不变量默认**关闭**：invariants= 为空 = 不读不变量文件、不起检测线程。
     * invariantms= 只在 invariants 非空时有意义：默认 2000ms，0 = 关闭，非 0 范围 500..3600000。
     */
    opts->invariants_file[0] = '\0';
    opts->invariant_ms = SS_INVARIANT_DEFAULT_MS;

    /*
     * M-E-c 不变量 drift 自动恢复默认**开启**（只有 invariants 文件里声明了 restore 列才生效）：
     * invariantrestore=0 全局只检测不恢复；invariantrestoremax 限制每行最多恢复次数
     * （默认 3，0 = 该行只报告不恢复，上限 1000）。
     */
    opts->invariant_restore = 1;
    opts->invariant_restore_max = SS_INVARIANT_RESTORE_DEFAULT_MAX;

    /*
     * E6 字段写闸门默认**关闭**：fieldwatch= 为空 = 不注册 FieldModification watch、不起同步线程。
     * fieldwatchms 只在 fieldwatch 非空时有意义（同步受保护对象集合的周期，默认 1000ms）。
     * fieldguard= 是"受保护对象来源"（Java 静态方法返回 Object/Object[]）；
     * fieldreport= 是"恢复回调"（可选，Java 静态方法，参数 String 字段名）。
     */
    opts->fieldwatch_count = 0;
    opts->field_guard[0] = '\0';
    opts->field_report[0] = '\0';
    opts->fieldwatch_ms = SS_FIELDWATCH_DEFAULT_MS;
    opts->field_backup[0] = '\0';
    opts->field_backup_ms = SS_FIELDWATCH_BACKUP_DEFAULT_MS;
    opts->tick_method[0] = '\0';
    opts->tick_thread[0] = '\0';
    opts->tick_bridge[0] = '\0';
    opts->tick_ms = 0;

    /*
     * ⑩ attachguard 默认 **block**（独立拦截基线，与 PolicyCatalog 默认值同源）：
     * 未豁免（sskey / trust 路径都未命中）时拒绝运行期 attach；就绪文件/命令身份未到齐时
     * 先按 audit 待提升（见 ss_hook.c ready-pending），不静默永久放行。
     * 显式 override（policy.json / attachguard= option）或 -Dstar_sword.attachguard=off
     * 命令行 panic 才能降档；policy 缺失/损坏/未加载时保持本默认 block。
     * sskey/sskeyfile 是豁免凭据（与 attachguard.trust 路径 OR）；解析后由 native 判定。
     */
    opts->attachguard = SS_ATTACHGUARD_BLOCK;
    opts->attachguard_source[0] = '\0';
    opts->attachguard_wait_ms = SS_ATTACHGUARD_WAIT_DEFAULT_MS;
    opts->attachguard_key[0] = '\0';
    opts->attachguard_key_file[0] = '\0';
    opts->attachguard_status_path[0] = '\0';
    opts->attachguard_trust_path[0] = '\0';
    ss_strlcpy(opts->attachguard_ready_path, "config/star_sword/.attachguard-ready",
               sizeof(opts->attachguard_ready_path));
    opts->attachguard_ready_wait_ms = SS_ATTACHGUARD_READY_DEFAULT_MS;

    /* nativecmd（B 段）：初值放在独立助手函数里，避免旧版 check-defaults 的对账表误判。 */
    ss_options_nativecmd_defaults(opts);
    /* A2 假死亡屏 native 守卫：同样独立成函数（不并入本函数正文）。 */
    ss_options_deathtrap_defaults(opts);
    /* D 段 ctrl 控制面：同样独立成函数（不改 §2.2，不影响旧 check-defaults 对账）。 */
    ss_options_ctrl_defaults(opts);
    /* selfheal（CFLH 基线自愈）：同样独立成函数，默认 0 = 关闭。 */
    ss_options_selfheal_defaults(opts);
}

/*
 * A2 假死亡屏 native 守卫默认值。
 * 与 nativecmd 一样单独成函数：旧版 check-defaults 只扫描 ss_options_defaults() 正文。
 */
void ss_options_deathtrap_defaults(ss_options *opts)
{
    if (opts == NULL) {
        return;
    }
    opts->deathtrap = 1;
    ss_strlcpy(opts->deathtrap_class, SS_DEATHTRAP_DEFAULT_CLASS,
               sizeof(opts->deathtrap_class));
    ss_strlcpy(opts->deathtrap_method, SS_DEATHTRAP_DEFAULT_METHOD,
               sizeof(opts->deathtrap_method));
    ss_strlcpy(opts->deathtrap_sig, SS_DEATHTRAP_DEFAULT_SIG, sizeof(opts->deathtrap_sig));
    opts->deathtrap_slot = 1;
    opts->deathtrap_ms = SS_DEATHTRAP_DEFAULT_MS;
    ss_strlcpy(opts->deathtrap_screen, SS_DEATHTRAP_DEFAULT_SCREEN,
               sizeof(opts->deathtrap_screen));
    ss_strlcpy(opts->deathtrap_health, SS_DEATHTRAP_DEFAULT_HEALTH,
               sizeof(opts->deathtrap_health));
    ss_strlcpy(opts->deathtrap_screen_field, SS_DEATHTRAP_DEFAULT_FIELD,
               sizeof(opts->deathtrap_screen_field));
    ss_strlcpy(opts->deathtrap_screen_desc, SS_DEATHTRAP_DEFAULT_DESC,
               sizeof(opts->deathtrap_screen_desc));
    ss_strlcpy(opts->deathtrap_removed, SS_DEATHTRAP_DEFAULT_REMOVED,
               sizeof(opts->deathtrap_removed));
    ss_strlcpy(opts->deathtrap_mouse_field, SS_DEATHTRAP_DEFAULT_MOUSE,
               sizeof(opts->deathtrap_mouse_field));
    ss_strlcpy(opts->deathtrap_mouse_desc, SS_DEATHTRAP_DEFAULT_MOUSEDESC,
               sizeof(opts->deathtrap_mouse_desc));
    ss_strlcpy(opts->deathtrap_grab, SS_DEATHTRAP_DEFAULT_GRAB,
               sizeof(opts->deathtrap_grab));
    ss_strlcpy(opts->deathtrap_thread, SS_DEATHTRAP_DEFAULT_THREAD,
               sizeof(opts->deathtrap_thread));
    ss_strlcpy(opts->deathtrap_status, SS_DEATHTRAP_DEFAULT_STATUS,
               sizeof(opts->deathtrap_status));
    ss_strlcpy(opts->deathtrap_callback, SS_DEATHTRAP_DEFAULT_CALLBACK,
               sizeof(opts->deathtrap_callback));
}

/*
 * nativecmd 默认值（B 段）。
 * 注意：本函数**不要**并入 ss_options_defaults() 的 opts->... 赋值正文——旧版
 * check-defaults.ps1 会把它当成"未登记字段"；§2.2 又被本轮任务冻结，故独立成函数。
 */
void ss_options_nativecmd_defaults(ss_options *opts)
{
    if (opts == NULL) {
        return;
    }
    ss_strlcpy(opts->nativecmd_dir, SS_NATIVECMD_DEFAULT_DIR,
               sizeof(opts->nativecmd_dir));
    opts->nativecmd_ms = SS_NATIVECMD_DEFAULT_MS;
    ss_strlcpy(opts->nativecmd_spec, SS_NATIVECMD_DEFAULT_SPEC,
               sizeof(opts->nativecmd_spec));
}

/*
 * D 段 ctrl 控制面默认值。
 * 与 nativecmd/deathtrap 同理独立成函数：旧版 check-defaults.ps1 只扫
 * ss_options_defaults() 正文，而 §2.2 已冻结；新 key 的默认值由 PROTOCOL §4.17 记录。
 */
void ss_options_ctrl_defaults(ss_options *opts)
{
    if (opts == NULL) {
        return;
    }
    ss_strlcpy(opts->ctrl_path, SS_CTRL_DEFAULT_PATH, sizeof(opts->ctrl_path));
    opts->ctrl_ms = SS_CTRL_DEFAULT_MS;
    opts->ctrl_budget = SS_CTRL_DEFAULT_BUDGET;
}

/*
 * selfheal 默认值：0 = 关闭。开启后只在 ClassFileLoadHook 的 redefine/retransform
 * 回调里回放 baselinedir 基线，且必须满足链尾/attachguard 前提（见 ss_hook.c）。
 */
void ss_options_selfheal_defaults(ss_options *opts)
{
    if (opts == NULL) {
        return;
    }
    opts->selfheal = 0;
}

/* 追加一条 fieldwatch spec（列表型 key） */
static void ss_opt_append_fieldwatch(ss_options *opts, const char *value)
{
    if (value == NULL || value[0] == '\0') {
        return;
    }
    if (opts->fieldwatch_count >= SS_FIELDWATCH_MAX_TARGETS) {
        opts->truncated_count++;
        return;
    }
    ss_strlcpy(opts->fieldwatch[opts->fieldwatch_count++], value, SS_FIELDWATCH_SPEC_LEN);
}

static void ss_opt_record_unknown(ss_options *opts, const char *key)
{
    int i = 0;

    if (opts->unknown_count >= SS_MAX_UNKNOWN_KEYS) {
        opts->truncated_count++;
        return;
    }
    for (i = 0; i < opts->unknown_count; i++) {
        if (ss_strcasecmp_ascii(opts->unknown_keys[i], key) == 0) {
            return; /* 同一个未知 key 只记录一次 */
        }
    }
    ss_strlcpy(opts->unknown_keys[opts->unknown_count++], key, SS_MAX_KEY_LEN);
}

static void ss_opt_record_duplicate(ss_options *opts, const char *key)
{
    if (opts->duplicate_count >= SS_MAX_UNKNOWN_KEYS) {
        opts->truncated_count++;
        return;
    }
    ss_strlcpy(opts->duplicate_keys[opts->duplicate_count++], key, SS_MAX_KEY_LEN);
}

static void ss_opt_append_prefix(ss_options *opts, const char *value)
{
    if (value == NULL || value[0] == '\0') {
        return;
    }
    if (opts->prefix_count >= SS_MAX_PREFIXES) {
        opts->truncated_count++;
        return;
    }
    ss_strlcpy(opts->prefixes[opts->prefix_count++], value, SS_MAX_PREFIX_LEN);
}

static void ss_opt_append_retransform(ss_options *opts, const char *value)
{
    if (value == NULL || value[0] == '\0') {
        return;
    }
    if (opts->retransform_count >= SS_MAX_RETRANSFORM) {
        opts->truncated_count++;
        return;
    }
    ss_strlcpy(opts->retransform[opts->retransform_count++], value, SS_MAX_CLASS_NAME);
}

static void ss_opt_append_dump_class(ss_options *opts, const char *value)
{
    if (value == NULL || value[0] == '\0') {
        return;
    }
    if (opts->dump_class_count >= SS_MAX_DUMP_CLASSES) {
        opts->truncated_count++;
        return;
    }
    ss_strlcpy(opts->dump_classes[opts->dump_class_count++], value, SS_MAX_DUMP_CLASS_LEN);
}

static void ss_opt_append_check_class(ss_options *opts, const char *value)
{
    if (value == NULL || value[0] == '\0') {
        return;
    }
    if (opts->check_class_count >= SS_MAX_CHECK_CLASSES) {
        opts->truncated_count++;
        return;
    }
    ss_strlcpy(opts->check_classes[opts->check_class_count++], value, SS_MAX_CLASS_NAME);
}

/* jniopswaitclass：逗号分隔类名；点号/斜杠均可；"*" 不允许（不是前缀语义），跳过并计数 */
static void ss_opt_append_jniops_wait_class(ss_options *opts, const char *value)
{
    if (value == NULL || value[0] == '\0') {
        return;
    }
    if (strchr(value, '*') != NULL) {
        opts->truncated_count++;
        return;
    }
    if (opts->jniops_wait_class_count >= SS_JNIOPS_MAX_WAIT_CLASSES) {
        opts->truncated_count++;
        return;
    }
    ss_strlcpy(opts->jniops_wait_classes[opts->jniops_wait_class_count++],
               value, SS_MAX_CLASS_NAME);
}

/* 处理一个 "key=value" 或"续值"段；last_list 记录上一个列表型 key（-1 表示无） */
static void ss_opt_segment(ss_options *opts, char *seg, int *last_list, unsigned long long *seen)
{
    char *eq = NULL;
    char *key = NULL;
    char *value = NULL;
    char keybuf[SS_MAX_KEY_LEN];
    int k = SS_KEY_NONE;

    if (seg == NULL || seg[0] == '\0') {
        return;
    }
    eq = strchr(seg, '=');
    if (eq == NULL) {
        /* 纯值段：列表续值，否则记为未知 key/token */
        if (*last_list == SS_KEY_SAMPLEPREFIXES) {
            ss_opt_append_prefix(opts, ss_trim(seg));
        } else if (*last_list == SS_KEY_RETRANSFORM) {
            ss_opt_append_retransform(opts, ss_trim(seg));
        } else if (*last_list == SS_KEY_DUMPCLASSES) {
            ss_opt_append_dump_class(opts, ss_trim(seg));
        } else if (*last_list == SS_KEY_CHECKCLASSES) {
            ss_opt_append_check_class(opts, ss_trim(seg));
        } else if (*last_list == SS_KEY_JNIOPWAITCLASS) {
            ss_opt_append_jniops_wait_class(opts, ss_trim(seg));
        } else if (*last_list == SS_KEY_FIELDWATCH) {
            ss_opt_append_fieldwatch(opts, ss_trim(seg));
        } else {
            ss_opt_record_unknown(opts, ss_trim(seg));
        }
        return;
    }

    *eq = '\0';
    key = ss_trim(seg);
    value = ss_unquote(ss_trim(eq + 1));

    /* key 归一化：去 "ss_" 兼容前缀，转小写 */
    if (ss_starts_with(key, "ss_") || ss_starts_with(key, "SS_")) {
        key += 3;
    }
    ss_strlcpy(keybuf, key, sizeof(keybuf));
    ss_ascii_lower(keybuf);
    key = keybuf;

    for (k = 0; k < SS_KEY_COUNT; k++) {
        if (strcmp(key, SS_KEY_NAMES[k]) == 0) {
            break;
        }
    }
    if (k >= SS_KEY_COUNT) {
        *last_list = SS_KEY_NONE;
        ss_opt_record_unknown(opts, key);
        return;
    }

    /* 列表型 key：第一次出现先清空默认值 */
    if (k == SS_KEY_SAMPLEPREFIXES) {
        if ((*seen & (1ull << k)) == 0u) {
            opts->prefix_count = 0;
        }
        ss_opt_append_prefix(opts, value);
        *seen |= (1ull << k);
        *last_list = SS_KEY_SAMPLEPREFIXES;
        return;
    }
    if (k == SS_KEY_RETRANSFORM) {
        if ((*seen & (1ull << k)) == 0u) {
            opts->retransform_count = 0;
        }
        ss_opt_append_retransform(opts, value);
        *seen |= (1ull << k);
        *last_list = SS_KEY_RETRANSFORM;
        return;
    }
    if (k == SS_KEY_DUMPCLASSES) {
        if ((*seen & (1ull << k)) == 0u) {
            opts->dump_class_count = 0;
        }
        ss_opt_append_dump_class(opts, value);
        *seen |= (1ull << k);
        *last_list = SS_KEY_DUMPCLASSES;
        return;
    }
    if (k == SS_KEY_CHECKCLASSES) {
        if ((*seen & (1ull << k)) == 0u) {
            opts->check_class_count = 0;
        }
        ss_opt_append_check_class(opts, value);
        *seen |= (1ull << k);
        *last_list = SS_KEY_CHECKCLASSES;
        return;
    }
    if (k == SS_KEY_JNIOPWAITCLASS) {
        if ((*seen & (1ull << k)) == 0u) {
            opts->jniops_wait_class_count = 0;
        }
        ss_opt_append_jniops_wait_class(opts, value);
        *seen |= (1ull << k);
        *last_list = SS_KEY_JNIOPWAITCLASS;
        return;
    }
    if (k == SS_KEY_FIELDWATCH) {
        if ((*seen & (1ull << k)) == 0u) {
            opts->fieldwatch_count = 0;
        }
        ss_opt_append_fieldwatch(opts, value);
        *seen |= (1ull << k);
        *last_list = SS_KEY_FIELDWATCH;
        return;
    }

    /* 标量 key：重复则记录，后值覆盖前值 */
    if ((*seen & (1ull << k)) != 0u) {
        ss_opt_record_duplicate(opts, key);
    }
    *seen |= (1ull << k);
    *last_list = SS_KEY_NONE;

    switch (k) {
    case SS_KEY_LOG:
        if (value[0] != '\0') {
            ss_strlcpy(opts->log_path, value, sizeof(opts->log_path));
        }
        break;
    case SS_KEY_LOGLEVEL:
        if (ss_strcasecmp_ascii(value, "error") == 0) {
            opts->log_level = SS_LEVEL_ERROR;
        } else if (ss_strcasecmp_ascii(value, "warn") == 0 || ss_strcasecmp_ascii(value, "warning") == 0) {
            opts->log_level = SS_LEVEL_WARN;
        } else if (ss_strcasecmp_ascii(value, "info") == 0) {
            opts->log_level = SS_LEVEL_INFO;
        } else if (ss_strcasecmp_ascii(value, "debug") == 0 || ss_strcasecmp_ascii(value, "trace") == 0) {
            opts->log_level = SS_LEVEL_DEBUG;
        } else {
            opts->truncated_count++;
        }
        break;
    case SS_KEY_PATCHDIR:
        ss_strlcpy(opts->patch_dir, value, sizeof(opts->patch_dir));
        break;
    case SS_KEY_HOLLOWDIR:
        ss_strlcpy(opts->hollow_dir, value, sizeof(opts->hollow_dir));
        break;
    case SS_KEY_DUMPDIR:
        ss_strlcpy(opts->dump_dir, value, sizeof(opts->dump_dir));
        break;
    case SS_KEY_MAXDUMPPERCLASS:
        opts->dump_max_per_class = ss_parse_int(value, opts->dump_max_per_class, 0, 1000);
        break;
    case SS_KEY_MAXDUMPFILES:
        opts->dump_max_files = ss_parse_int(value, opts->dump_max_files, 1, 1000000);
        break;
    case SS_KEY_MAXPERCLASS:
        opts->max_per_class = ss_parse_int(value, opts->max_per_class, 0, 1000);
        break;
    case SS_KEY_MAXTOTAL:
        opts->max_total = ss_parse_int(value, opts->max_total, 1, 1000000);
        break;
    case SS_KEY_SELFTEST:
        opts->selftest = ss_parse_bool(value, opts->selftest);
        break;
    case SS_KEY_CHECKDELAY:
        /* 秒，0..3600（0 = 立即回读；上限 1 小时，避免永远不打印） */
        opts->check_delay = ss_parse_int(value, opts->check_delay, 0, 3600);
        break;
    case SS_KEY_JNIOPS:
        /* 操作声明文件路径（运行者本地）；空值等价于关闭 */
        ss_strlcpy(opts->jniops_file, value, sizeof(opts->jniops_file));
        break;
    case SS_KEY_JNIOPSAT:
        /* 秒，0..3600（0 = attach 后立即执行） */
        opts->jniops_delay = ss_parse_int(value, opts->jniops_delay, 0, 3600);
        break;
    case SS_KEY_JNIOPSTRIES:
        /* 最大轮询次数，0..100000（0 = 按 jniopsinterval 轮询到超时上限） */
        opts->jniops_tries = ss_parse_int(value, opts->jniops_tries,
                                          0, SS_JNIOPS_TRIES_MAX);
        break;
    case SS_KEY_JNIOPSINTERVAL:
        /* 毫秒，100..60000（小于下限钳到 100，避免忙等） */
        opts->jniops_interval = ss_parse_int(value, opts->jniops_interval,
                                             SS_JNIOPS_INTERVAL_MIN,
                                             SS_JNIOPS_INTERVAL_MAX);
        break;
    case SS_KEY_JNIOPSTREPEAT:
        /* 毫秒，0（关）或 100..600000；非 0 但过小时钳到下限 */
        {
            int rep = ss_parse_int(value, opts->jniops_repeat_ms, 0,
                                   SS_JNIOPS_REPEAT_MAX);
            if (rep > 0 && rep < SS_JNIOPS_REPEAT_MIN) {
                rep = SS_JNIOPS_REPEAT_MIN;
            }
            opts->jniops_repeat_ms = rep;
        }
        break;
    case SS_KEY_JNIOPSTREPEATCOUNT:
        /* 总执行次数，1..64（只在 jniopsrepeat>0 时生效） */
        opts->jniops_repeat_count = ss_parse_int(value, opts->jniops_repeat_count,
                                                 SS_JNIOPS_REPEAT_COUNT_MIN,
                                                 SS_JNIOPS_REPEAT_COUNT_MAX);
        break;
    case SS_KEY_WATCHDOG:
        /* 毫秒，0（关）或 100..3600000；非 0 但过小时钳到下限 */
        {
            int wd = ss_parse_int(value, opts->watchdog_ms, 0, SS_WATCHDOG_MAX_MS);
            if (wd > 0 && wd < SS_WATCHDOG_MIN_MS) {
                wd = SS_WATCHDOG_MIN_MS;
            }
            opts->watchdog_ms = wd;
        }
        break;
    case SS_KEY_BASELINEDIR:
        /* 基线目录（运行者本地）；空值等价于关闭 */
        ss_strlcpy(opts->baseline_dir, value, sizeof(opts->baseline_dir));
        break;
    case SS_KEY_VERIFY:
        /* 毫秒，0（关）或 500..3600000；非 0 但过小时钳到下限 */
        {
            int vm = ss_parse_int(value, opts->verify_ms, 0, SS_VERIFY_MAX_MS);
            if (vm > 0 && vm < SS_VERIFY_MIN_MS) {
                vm = SS_VERIFY_MIN_MS;
            }
            opts->verify_ms = vm;
        }
        break;
    case SS_KEY_RESTORE:
        opts->restore = ss_parse_bool(value, opts->restore);
        break;
    case SS_KEY_SELFHEAL:
        /* 0（默认）= 关；1 = 在 CFLH/retransform 上回放基线（需 attachguard=block 已武装） */
        opts->selfheal = ss_parse_bool(value, opts->selfheal);
        break;
    case SS_KEY_INVARIANTS:
        /* 运行者本地不变量数据文件；空值等价于关闭 */
        ss_strlcpy(opts->invariants_file, value, sizeof(opts->invariants_file));
        break;
    case SS_KEY_INVARIANTMS:
        /* 毫秒，0（关）或 500..3600000；非 0 但过小时钳到下限 */
        {
            int im = ss_parse_int(value, opts->invariant_ms, 0, SS_INVARIANT_MAX_MS);
            if (im > 0 && im < SS_INVARIANT_MIN_MS) {
                im = SS_INVARIANT_MIN_MS;
            }
            opts->invariant_ms = im;
        }
        break;
    case SS_KEY_INVARIANTRESTORE:
        /* 0 = 全局只检测不恢复；1（默认）= 文件里声明了 restore 列即自动恢复 */
        opts->invariant_restore = ss_parse_bool(value, opts->invariant_restore);
        break;
    case SS_KEY_INVARIANTRESTOREMAX:
        /* 每行最多恢复次数，0..1000（0 = 该行只报告不恢复） */
        opts->invariant_restore_max = ss_parse_int(value, opts->invariant_restore_max,
                                                   0, SS_INVARIANT_RESTORE_MAX_LIMIT);
        break;
    case SS_KEY_FIELDGUARD:
        /* 受保护对象来源：<点号类>:<静态方法>:<签名>（签名可省略，默认 ()[Ljava/lang/Object;） */
        ss_strlcpy(opts->field_guard, value, sizeof(opts->field_guard));
        break;
    case SS_KEY_FIELDREPORT:
        /* 恢复回调（可选）：<点号类>:<静态方法>:<签名>（签名可省略，默认 (Ljava/lang/String;)V） */
        ss_strlcpy(opts->field_report, value, sizeof(opts->field_report));
        break;
    case SS_KEY_FIELDBACKUP:
        /* native 侧备份回灌：<点号类>:<静态方法>（签名固定 ([Ljava/lang/Object;)V） */
        ss_strlcpy(opts->field_backup, value, sizeof(opts->field_backup));
        break;
    case SS_KEY_FIELDBACKUPMS:
        opts->field_backup_ms = ss_parse_int(value, opts->field_backup_ms,
                                              SS_FIELDWATCH_BACKUP_MIN_MS, SS_FIELDWATCH_BACKUP_MAX_MS);
        break;
    case SS_KEY_TICKMETHOD:
        ss_strlcpy(opts->tick_method, value, sizeof(opts->tick_method));
        break;
    case SS_KEY_TICKTHREAD:
        ss_strlcpy(opts->tick_thread, value, sizeof(opts->tick_thread));
        break;
    case SS_KEY_TICKBRIDGE:
        ss_strlcpy(opts->tick_bridge, value, sizeof(opts->tick_bridge));
        break;
    case SS_KEY_TICKMS:
        opts->tick_ms = ss_parse_int(value, opts->tick_ms, 0, SS_TICKTRIGGER_MAX_MS);
        break;
    case SS_KEY_SNAPSHOT:
        /* 0/off/false/no = 不取快照，全部调用走原 env（fail-open，旧行为不变） */
        opts->snapshot = ss_parse_bool(value, opts->snapshot);
        break;
    case SS_KEY_SNAPSHOTTEST:
        /* 只认 none / getversion；其它值保持默认并计入 truncated（不猜） */
        if (ss_strcasecmp_ascii(value, "none") == 0) {
            ss_strlcpy(opts->snapshottest, "none", sizeof(opts->snapshottest));
        } else if (ss_strcasecmp_ascii(value, "getversion") == 0) {
            ss_strlcpy(opts->snapshottest, "getversion", sizeof(opts->snapshottest));
        } else {
            opts->truncated_count++;
        }
        break;
    case SS_KEY_TABLEWATCH:
        /* 毫秒，0（关）或 100..3600000；非 0 但过小时钳到下限 */
        {
            int tw = ss_parse_int(value, opts->tablewatch_ms, 0, SS_TABLEWATCH_MAX_MS);
            if (tw > 0 && tw < SS_TABLEWATCH_MIN_MS) {
                tw = SS_TABLEWATCH_MIN_MS;
            }
            opts->tablewatch_ms = tw;
        }
        break;
    case SS_KEY_APPLYDUMP:
        /* 0（默认）= 不轮询 applied 取证请求；1 = 起独立 agent 线程轮询文件 */
        opts->apply_dump = ss_parse_bool(value, opts->apply_dump);
        break;
    case SS_KEY_APPLYDUMPPOLL:
        /* 毫秒，50..5000（小于下限钳到 50，避免忙等） */
        opts->apply_dump_poll_ms = ss_parse_int(value, opts->apply_dump_poll_ms,
                                                SS_APPLYDUMP_POLL_MIN_MS,
                                                SS_APPLYDUMP_POLL_MAX_MS);
        break;
    case SS_KEY_FIELDWATCHMS:
        /* 毫秒，100..60000；非 0 但过小时钳到下限（0 也按默认值处理） */
        {
            int fwm = ss_parse_int(value, opts->fieldwatch_ms,
                                   SS_FIELDWATCH_MIN_MS, SS_FIELDWATCH_MAX_MS);
            opts->fieldwatch_ms = fwm;
        }
        break;
    case SS_KEY_JVMTILOCK:
        /* premain 启动参数显式给出的 restart 档位；policy.state 写出后覆盖它。 */
        ss_policy_seed("jvmtilock.mode", value);
        break;
    case SS_KEY_ATTACHGUARD:
        /* off|audit|log|block（大小写不敏感）；未知值保持默认 block 并计入 truncated（不猜） */
        opts->attachguard_explicit = 1;
        if (ss_strcasecmp_ascii(value, "off") == 0 || ss_strcasecmp_ascii(value, "0") == 0
            || ss_strcasecmp_ascii(value, "false") == 0 || ss_strcasecmp_ascii(value, "panic") == 0) {
            opts->attachguard = SS_ATTACHGUARD_OFF;
        } else if (ss_strcasecmp_ascii(value, "audit") == 0
                   || ss_strcasecmp_ascii(value, "record") == 0) {
            opts->attachguard = SS_ATTACHGUARD_AUDIT;
        } else if (ss_strcasecmp_ascii(value, "log") == 0) {
            opts->attachguard = SS_ATTACHGUARD_LOG;
        } else if (ss_strcasecmp_ascii(value, "block") == 0) {
            opts->attachguard = SS_ATTACHGUARD_BLOCK;
        } else {
            opts->truncated_count++;
        }
        break;
    case SS_KEY_ATTACHGUARDSOURCE:
        /* 来源诊断：policy / option / default；其它值忽略（不猜）。 */
        if (ss_strcasecmp_ascii(value, "policy") == 0) {
            ss_strlcpy(opts->attachguard_source, "policy", sizeof(opts->attachguard_source));
        } else if (ss_strcasecmp_ascii(value, "option") == 0) {
            ss_strlcpy(opts->attachguard_source, "option", sizeof(opts->attachguard_source));
        } else if (ss_strcasecmp_ascii(value, "default") == 0) {
            ss_strlcpy(opts->attachguard_source, "default", sizeof(opts->attachguard_source));
        } else {
            opts->truncated_count++;
        }
        break;
    case SS_KEY_ATTACHGUARDWAIT:
        /* 毫秒，0..30000；0 = 不等待（一次 GetModuleHandle 结果即定论） */
        opts->attachguard_wait_ms = ss_parse_int(value, opts->attachguard_wait_ms,
                                                  SS_ATTACHGUARD_WAIT_MIN_MS,
                                                  SS_ATTACHGUARD_WAIT_MAX_MS);
        break;
    case SS_KEY_ATTACHGUARDSTATUS:
        /* 状态行落盘路径（Java 侧读它显示 attachguard: ...） */
        ss_strlcpy(opts->attachguard_status_path, value, sizeof(opts->attachguard_status_path));
        break;
    case SS_KEY_ATTACHGUARDTRUST:
        /* Java 归一化的 trust TSV：<sha256>\t<规范化绝对路径>；native 只按路径匹配。 */
        ss_strlcpy(opts->attachguard_trust_path, value, sizeof(opts->attachguard_trust_path));
        break;
    case SS_KEY_ATTACHGUARDREADY:
        /* Java 写的就绪文件；空 = 相对工作目录的 config/star_sword/.attachguard-ready。 */
        ss_strlcpy(opts->attachguard_ready_path, value, sizeof(opts->attachguard_ready_path));
        break;
    case SS_KEY_ATTACHGUARDREADYWAIT:
        /* 毫秒，0..60000；0 = 不等（缺就绪文件立即 audit degraded）。 */
        opts->attachguard_ready_wait_ms = ss_parse_int(value, opts->attachguard_ready_wait_ms,
                                                       SS_ATTACHGUARD_READY_MIN_MS,
                                                       SS_ATTACHGUARD_READY_MAX_MS);
        break;
    case SS_KEY_SSKEY:
        /* 豁免凭据；block 档的唯一"自己人"证据之一（另一个是 trust 路径）。 */
        ss_strlcpy(opts->attachguard_key, value, sizeof(opts->attachguard_key));
        break;
    case SS_KEY_SSKEYFILE:
        /* 与 sskey= 二选一：sskey= 优先；文件读不到时按"没有 key"处理（绝不回落到放行） */
        ss_strlcpy(opts->attachguard_key_file, value, sizeof(opts->attachguard_key_file));
        break;
    case SS_KEY_NATIVECMD:
        /* 空串 = 禁用（显式禁用，不沿用默认目录） */
        ss_strlcpy(opts->nativecmd_dir, value, sizeof(opts->nativecmd_dir));
        break;
    case SS_KEY_NATIVECMDMS:
        opts->nativecmd_ms = ss_parse_int(value, opts->nativecmd_ms,
                                          SS_NATIVECMD_MIN_MS, SS_NATIVECMD_MAX_MS);
        break;
    case SS_KEY_NATIVECMDSPEC:
        ss_strlcpy(opts->nativecmd_spec, value, sizeof(opts->nativecmd_spec));
        break;
    case SS_KEY_DEATHTRAP:
        opts->deathtrap = ss_parse_bool(value, opts->deathtrap);
        break;
    case SS_KEY_DEATHTRAPCLASS:
        ss_strlcpy(opts->deathtrap_class, value, sizeof(opts->deathtrap_class));
        break;
    case SS_KEY_DEATHTRAPMETHOD:
        ss_strlcpy(opts->deathtrap_method, value, sizeof(opts->deathtrap_method));
        break;
    case SS_KEY_DEATHTRAPSIG:
        ss_strlcpy(opts->deathtrap_sig, value, sizeof(opts->deathtrap_sig));
        break;
    case SS_KEY_DEATHTRAPSLOT:
        opts->deathtrap_slot = ss_parse_int(value, opts->deathtrap_slot, 0, 64);
        break;
    case SS_KEY_DEATHTRAPMS:
        opts->deathtrap_ms = ss_parse_int(value, opts->deathtrap_ms,
                                          SS_DEATHTRAP_MIN_MS, SS_DEATHTRAP_MAX_MS);
        break;
    case SS_KEY_DEATHTRAPSCREEN:
        ss_strlcpy(opts->deathtrap_screen, value, sizeof(opts->deathtrap_screen));
        break;
    case SS_KEY_DEATHTRAPHEALTH:
        ss_strlcpy(opts->deathtrap_health, value, sizeof(opts->deathtrap_health));
        break;
    case SS_KEY_DEATHTRAPSCREENFIELD:
        ss_strlcpy(opts->deathtrap_screen_field, value, sizeof(opts->deathtrap_screen_field));
        break;
    case SS_KEY_DEATHTRAPSCREENDESC:
        ss_strlcpy(opts->deathtrap_screen_desc, value, sizeof(opts->deathtrap_screen_desc));
        break;
    case SS_KEY_DEATHTRAPREMOVED:
        ss_strlcpy(opts->deathtrap_removed, value, sizeof(opts->deathtrap_removed));
        break;
    case SS_KEY_DEATHTRAPMOUSEFIELD:
        ss_strlcpy(opts->deathtrap_mouse_field, value, sizeof(opts->deathtrap_mouse_field));
        break;
    case SS_KEY_DEATHTRAPMOUSEDESC:
        ss_strlcpy(opts->deathtrap_mouse_desc, value, sizeof(opts->deathtrap_mouse_desc));
        break;
    case SS_KEY_DEATHTRAPGRAB:
        ss_strlcpy(opts->deathtrap_grab, value, sizeof(opts->deathtrap_grab));
        break;
    case SS_KEY_DEATHTRAPTHREAD:
        ss_strlcpy(opts->deathtrap_thread, value, sizeof(opts->deathtrap_thread));
        break;
    case SS_KEY_DEATHTRAPSTATUS:
        ss_strlcpy(opts->deathtrap_status, value, sizeof(opts->deathtrap_status));
        break;
    case SS_KEY_DEATHTRAPCALLBACK:
        ss_strlcpy(opts->deathtrap_callback, value, sizeof(opts->deathtrap_callback));
        break;
    case SS_KEY_CTRL:
        /* 状态表路径；空串 = 不做文件持久化（内存默认表仍可用）。 */
        ss_strlcpy(opts->ctrl_path, value, sizeof(opts->ctrl_path));
        break;
    case SS_KEY_CTRLMS:
        /* 毫秒，50..5000；mtime/size 检查周期。 */
        opts->ctrl_ms = ss_parse_int(value, opts->ctrl_ms,
                                     SS_CTRL_MIN_MS, SS_CTRL_MAX_MS);
        break;
    case SS_KEY_CTRLBUDGET:
        /* 每开关最多执行次数，0..1000；0 = 危险命令全部拒绝。 */
        opts->ctrl_budget = ss_parse_int(value, opts->ctrl_budget,
                                         SS_CTRL_MIN_BUDGET, SS_CTRL_MAX_BUDGET);
        break;
    default:
        break;
    }
}

int ss_options_parse(ss_options *opts, const char *raw)
{
    char buf[8192];
    char *p = NULL;
    unsigned long long seen = 0ull;
    int last_list = SS_KEY_NONE;

    if (opts == NULL) {
        return 0;
    }
    if (raw == NULL || raw[0] == '\0') {
        return 0;
    }

    ss_strlcpy(buf, raw, sizeof(buf));
    p = buf;
    while (p != NULL && *p != '\0') {
        char *end_comma = strchr(p, ',');
        char *end_semi = strchr(p, ';');
        char *end = NULL;

        /* 取两种分隔符里更早出现的那个 */
        if (end_comma != NULL && end_semi != NULL) {
            end = (end_comma < end_semi) ? end_comma : end_semi;
        } else if (end_comma != NULL) {
            end = end_comma;
        } else {
            end = end_semi;
        }
        if (end != NULL) {
            *end = '\0';
        }

        ss_opt_segment(opts, p, &last_list, &seen);

        if (end == NULL) {
            break;
        }
        p = end + 1;
    }

    return 0;
}
