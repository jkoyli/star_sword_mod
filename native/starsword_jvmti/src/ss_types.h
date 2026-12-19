/*
 * ss_types.h — starsword_jvmti 共享类型 / 常量 / 全局状态
 *
 * 这是 M0 探针版原生 agent 的公共头：options、patch 表、agent 状态都在这里定义，
 * 其余模块只依赖本文件，避免头文件循环。
 *
 * 约束（见 README.md）：
 *  - 严格 C99/C11，只依赖 JDK 的 jni.h / jvmti.h 与 C 标准库；
 *  - 所有 JVMTI 调用都检查 jvmtiError，失败只记日志、绝不 crash；
 *  - 热路径（ClassFileLoadHook）只做匹配/计数/采样，不做重活。
 */
#ifndef SS_TYPES_H
#define SS_TYPES_H

#include <jni.h>
#include <jvmti.h>
#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/* ---- 标识与版本 ---------------------------------------------------------- */
#define SS_AGENT_NAME    "starsword_jvmti"
/* 版本号：M0 = 0.1.x；M1 起按里程碑递增，日志里会输出 */
#define SS_AGENT_VERSION "0.5.0-snap"

/* ---- attachguard（⑩：运行期附加守卫；Phase B 可拒绝，默认 audit） ----------
 * 档位数值是"最小干预优先"的单调序列：off < audit < log < block。
 * 默认 audit：装 hook、记录每一次 attach 调用，然后**无条件**放行原函数。
 * block 只拒绝未豁免（sskey 或 trust 路径命中）的 Java agent；武装前必须先过自检。
 */
#define SS_ATTACHGUARD_OFF    0
#define SS_ATTACHGUARD_AUDIT  1
#define SS_ATTACHGUARD_LOG    2
#define SS_ATTACHGUARD_BLOCK  3
#define SS_ATTACHGUARD_KEY_LEN            96   /* sskey= 的最大长度（含 NUL） */
#define SS_ATTACHGUARD_OPTIONS_LOG_MAX   160   /* attachguard.audit 里 options= 的截断长度 */
#define SS_ATTACHGUARD_WAIT_DEFAULT_MS  3000   /* 等 instrument.dll 的默认上限（毫秒） */
#define SS_ATTACHGUARD_WAIT_MIN_MS         0
#define SS_ATTACHGUARD_WAIT_MAX_MS     30000
#define SS_ATTACHGUARD_STATUS_LEN        256   /* 状态行缓冲 */
#define SS_ATTACHGUARD_TRUST_MAX         512   /* trust TSV 最多读入条目（Java 侧同值） */
#define SS_ATTACHGUARD_TRUST_LINE_MAX   2048   /* trust TSV 单行上限（sha256 + tab + 路径） */
#define SS_ATTACHGUARD_REASON_LEN        192   /* 未武装原因（状态文件可见） */
/* ---- ⑩-C 任务 2：就绪文件 + 延迟武装（启动期 -agentpath 与 Java 写 TSV 的时序缺口） ---- */
#define SS_ATTACHGUARD_READY_DEFAULT_MS 10000  /* 等就绪文件的默认上限（毫秒） */
#define SS_ATTACHGUARD_READY_MIN_MS         0
#define SS_ATTACHGUARD_READY_MAX_MS    300000
#define SS_ATTACHGUARD_READY_POLL_MS      200  /* 轮询周期；远快于 10s 预算，又不忙等 */
#define SS_ATTACHGUARD_READY_LINE_MAX     256
#define SS_ATTACHGUARD_DEFAULT_READY_PATH "config/star_sword/.attachguard-ready"
#define SS_ATTACHGUARD_DEFAULT_TRUST_PATH "config/star_sword/.trust-cache.tsv"

/* ---- 容量上限（全部固定上界，热路径零动态分配） -------------------------- */
#define SS_MAX_PATH            1024
#define SS_MAX_CLASS_NAME       512
#define SS_MAX_PREFIXES          16
#define SS_MAX_PREFIX_LEN       192
#define SS_MAX_RETRANSFORM       32
#define SS_MAX_DUMP_CLASSES      16
#define SS_MAX_DUMP_CLASS_LEN   192
#define SS_MAX_CHECK_CLASSES     16   /* checkClasses= 最多声明的类数 */
#define SS_CHECK_MAX_METHODS    200   /* 运行期回读：每个类最多回读的方法数 */
#define SS_CHECK_MAX_LINES      500   /* 运行期回读：check.bytecodes 日志行硬上限（可被更小的 maxTotal 收紧） */
#define SS_CHECK_BODY_BYTES      32   /* check.bytecodes 日志里 body= 的十六进制字节数上限 */
#define SS_MAX_PATCH_ENTRIES     64
#define SS_MAX_UNKNOWN_KEYS      16
#define SS_MAX_KEY_LEN           96
#define SS_SHA256_HEX_SIZE       65   /* 64 hex + NUL */
#define SS_MANIFEST_LINE_MAX   4096
#define SS_MAX_PATCH_BYTES  (16u * 1024u * 1024u)  /* 单个预生成补丁类字节上限 16 MiB */

/* ---- M4 jniops（JNI 现场读写）容量 -------------------------------------- */
#define SS_JNIOPS_MAX_OPS          256   /* jniops 文件最多声明的操作数 */
#define SS_JNIOPS_MAX_ARGS          8    /* 单个 call* 操作最多参数个数 */
#define SS_JNIOPS_ARG_LEN         256    /* 单个参数 token 的最长长度 */
#define SS_JNIOPS_LINE_MAX       2048    /* jniops 文件单行最长字节数 */
#define SS_JNIOPS_MAX_REFS         256   /* JNI 全局引用表上限（按 op 序号索引） */
#define SS_JNIOPS_MAX_OBJECTS      256   /* 对象运算同时存活的局部引用上限 */

/* ---- M4 jniops 等待类（jniopswaitclass / jniopstries / jniopsinterval） ---- */
#define SS_JNIOPS_MAX_WAIT_CLASSES   16  /* jniopswaitclass= 最多声明的等待类数 */
#define SS_JNIOPS_WAIT_DEFAULT_MS 60000  /* jniopstries=0 时的等待超时上限（毫秒） */
#define SS_JNIOPS_TRIES_MAX     100000   /* jniopstries= 上限（0 = 轮询到超时上限） */
#define SS_JNIOPS_INTERVAL_MIN     100   /* jniopsinterval= 下限（毫秒） */
#define SS_JNIOPS_INTERVAL_MAX   60000   /* jniopsinterval= 上限（毫秒） */

/* ---- M4 jniops 多时刻快照（jniopsrepeat / jniopsrepeatcount） ------------ */
#define SS_JNIOPS_REPEAT_MIN        100  /* jniopsrepeat= 下限（毫秒，非 0 时） */
#define SS_JNIOPS_REPEAT_MAX     600000  /* jniopsrepeat= 上限（10 分钟） */
#define SS_JNIOPS_REPEAT_COUNT_MIN    1  /* jniopsrepeatcount= 下限（总执行次数） */
#define SS_JNIOPS_REPEAT_COUNT_MAX   64  /* jniopsrepeatcount= 上限 */
#define SS_JNIOPS_REPEAT_SLICE_MS   100  /* 轮间睡眠切片：每片检查一次 shutting_down，保证及时退出 */

/* ---- M5 watchdog（防覆盖）容量 ------------------------------------------ */
#define SS_WATCHDOG_MIN_MS        100    /* watchdog=<ms> 下限（越小越可能抖） */
#define SS_WATCHDOG_MAX_MS   3600000    /* watchdog=<ms> 上限（1 小时） */
/* ---- JVMTI 函数表私有快照 / 只读完整性观测 ------------------------------- */
#define SS_TABLEWATCH_MIN_MS      100    /* tablewatch=<ms> 下限（低于它钳到 100） */
#define SS_TABLEWATCH_MAX_MS  3600000    /* tablewatch=<ms> 上限（1 小时） */
#define SS_SNAPSHOT_TEST_LEN       16    /* snapshottest= 文本缓冲（none/getversion） */

/* ---- M-E 类字节基线 / 周期完整性检测 / 恢复 容量 ------------------------- */
#define SS_MAX_BASELINE_ENTRIES    512   /* baselineDir manifest 最多条目数 */
#define SS_BASELINE_HASH_SLOTS    1024   /* hook 热路径按类名查找的哈希槽数（>=2*上限，负载<=0.5） */
#define SS_BASELINE_HASH_PROBES     16   /* 开放寻址最大探测次数（超限回退为 0 = 未命中） */
#define SS_BASELINE_MAX_BYTES (16u * 1024u * 1024u) /* 单条基线类字节上限 16 MiB */
#define SS_VERIFY_MIN_MS           500   /* verify=<ms> 下限（检测线程最小周期） */
#define SS_VERIFY_MAX_MS       3600000   /* verify=<ms> 上限（1 小时） */
#define SS_VERIFY_MAX_METHODS      200   /* 每个基线类参与方法字节码指纹聚合的方法数上限 */
#define SS_VERIFY_SHA12_LEN         13   /* sha12 缓冲区（12 hex + NUL） */

/* ---- M-E-b 结构/事件不变量（invariants 数据文件驱动）容量 ----------------- */
#define SS_INVARIANT_MAX_ENTRIES   128   /* invariants 文件最多条目数 */
#define SS_INVARIANT_LINE_MAX     4096   /* 单行最长字节数 */
#define SS_INVARIANT_PROBE_LEN    1024   /* probe 文本最长字节数 */
#define SS_INVARIANT_NAME_LEN       80   /* 不变量名 / ref 别名长度（含 NUL） */
#define SS_INVARIANT_VALUE_LEN     320   /* expected/actual 值缓冲（复用 §4.6 值编码，留余量） */
#define SS_INVARIANT_MAX_REFS       32   /* 当轮命名 ref 表上限（save= 的别名数） */
#define SS_INVARIANT_MIN_MS        500   /* invariantms= 下限（周期） */
#define SS_INVARIANT_MAX_MS    3600000   /* invariantms= 上限（1 小时） */
#define SS_INVARIANT_DEFAULT_MS   2000   /* invariantms= 默认周期 */

/* ---- M-E-c 不变量 drift 自动恢复（restore 列 / invariantrestore*） -------- */
#define SS_INVARIANT_MAX_RESTORE_ACTIONS   4   /* 单行 restore spec 最多拆出的动作数 */
#define SS_INVARIANT_RESTORE_MAX_LIMIT  1000   /* invariantrestoremax= 上限 */
#define SS_INVARIANT_RESTORE_DEFAULT_MAX   3   /* invariantrestoremax= 默认值 */
#define SS_INVARIANT_RESTORE_FAIL_STREAK   3   /* 连续失败达到该次数即停止该行恢复 */
#define SS_INVARIANT_RESTORE_SPEC_LEN   4096   /* restore 列原始文本上限 */

/* ---- E6 字段写闸门（FieldModification watch）容量 ------------------------ */
#define SS_FIELDWATCH_MAX_TARGETS    4     /* fieldwatch= 最多声明的 <类>:<字段>:<签名>:<模式> 条目数 */
#define SS_FIELDWATCH_MAX_ARMED     64     /* 同时 armed 的对象上限（= 受保护玩家数上限） */
#define SS_FIELDWATCH_SPEC_LEN     512     /* 单条 spec 文本上限（类名 + 字段 + 签名 + 模式） */
#define SS_FIELDWATCH_NAME_LEN     192     /* 类/字段/方法名缓冲（点号） */
#define SS_FIELDWATCH_DESC_LEN     192     /* JVM descriptor 缓冲 */
#define SS_FIELDWATCH_MIN_MS       100     /* fieldwatchms= 下限（同步周期） */
#define SS_FIELDWATCH_MAX_MS     60000     /* fieldwatchms= 上限（1 分钟） */
#define SS_FIELDWATCH_DEFAULT_MS  1000     /* fieldwatchms= 默认周期 */
#define SS_FIELDWATCH_BACKUP_MIN_MS  100    /* fieldbackupms= 下限 */
#define SS_FIELDWATCH_BACKUP_MAX_MS 60000   /* fieldbackupms= 上限 */
#define SS_FIELDWATCH_BACKUP_DEFAULT_MS 5000 /* fieldbackupms= 默认周期（Java 表被清后的恢复窗口） */
#define SS_FIELDWATCH_DISARM_CONFIRM   3    /* 连续多少轮 guard 不再返回该对象才 disarm（抗 Java 表被清） */

/* ---- E6 冗余触发（MethodEntry -> JNI 调 Java patrol） ------------------- */
#define SS_TICKTRIGGER_SPEC_LEN     512   /* tickmethod/tickbridge spec 文本上限 */
#define SS_TICKTRIGGER_THREAD_LEN   128   /* tickthread 线程名缓冲 */
#define SS_TICKTRIGGER_MAX_MS     10000   /* tickms= 上限（节流） */
#define SS_FIELDWATCH_GUARD_POLL_MS  1     /* guard 线程回写轮询周期（毫秒） */

/* ---- nativecmd 文件式命令（B 段）容量/预算 ------------------------------- */
#define SS_NATIVECMD_MAX_FILE       (2u * 1024u * 1024u) /* 单个 .cmd.tsv 上限 2 MiB */
#define SS_NATIVECMD_MAX_CLASSES    50    /* 单条 hollow/restore 最多类数 */
/* ---- A2 假死亡屏 native 守卫默认值 --------------------------------------- */
#define SS_DEATHTRAP_DEFAULT_CLASS   "net.minecraft.client.Minecraft"
#define SS_DEATHTRAP_DEFAULT_METHOD  "setScreen"
#define SS_DEATHTRAP_DEFAULT_SIG     "(Lnet/minecraft/client/gui/screens/Screen;)V"
#define SS_DEATHTRAP_DEFAULT_SCREEN  "net.minecraft.client.gui.screens.DeathScreen"
#define SS_DEATHTRAP_DEFAULT_HEALTH  "cn.autoforged.star_sword_mod_1785589476.client.NativeDeathScreenBridge:AUTHORITY_HEALTH"
#define SS_DEATHTRAP_DEFAULT_FIELD   "f_91080_/screen"
#define SS_DEATHTRAP_DEFAULT_DESC    "Lnet/minecraft/client/gui/screens/Screen;"
#define SS_DEATHTRAP_DEFAULT_REMOVED "m_7856_/removed"
#define SS_DEATHTRAP_DEFAULT_MOUSE   "f_91067_/mouseHandler"
#define SS_DEATHTRAP_DEFAULT_MOUSEDESC "Lnet/minecraft/client/MouseHandler;"
#define SS_DEATHTRAP_DEFAULT_GRAB    "m_91536_/grabMouse"
#define SS_DEATHTRAP_DEFAULT_THREAD  "Render thread"
#define SS_DEATHTRAP_DEFAULT_STATUS  "config/star_sword/.deathtrap-native"
#define SS_DEATHTRAP_DEFAULT_CALLBACK \
    "cn.autoforged.star_sword_mod_1785589476.client.NativeDeathScreenBridge:onNativeClose:(Lnet/minecraft/client/gui/screens/Screen;)V"
#define SS_DEATHTRAP_DEFAULT_MS      200
#define SS_DEATHTRAP_MIN_MS          10
#define SS_DEATHTRAP_MAX_MS          5000
#define SS_NATIVECMD_CLASS_INTERVAL_MS 50 /* 每 50ms 最多处理 1 个类 */
#define SS_NATIVECMD_SPEC_LEN      1024   /* nativecmdspec 文本上限 */
#define SS_NATIVECMD_SEQ_PER_POLL    16   /* 每轮轮询最多处理的新序号数（防饿死） */
#define SS_NATIVECMD_LINE_MAX       4096  /* 单行（命令/类清单）上限 */
#define SS_NATIVECMD_DEFAULT_MS      50   /* nativecmdms 默认值 */
#define SS_NATIVECMD_MIN_MS          50   /* nativecmdms 下限 */
#define SS_NATIVECMD_MAX_MS        5000   /* nativecmdms 上限 */
#define SS_NATIVECMD_DEFAULT_DIR     "config/star_sword/nativecmd"
#define SS_NATIVECMD_DEFAULT_SPEC    "cn.autoforged.star_sword_mod_1785589476.dispatch.NativeCmdBridge:REREG_LISTENER:EVENT_BUS:EXPECTED_LISTENERS"

/* ---- D 段 ctrl 控制面（native 权威状态表 + 危险命令闸门） ----------------- */
#define SS_CTRL_DEFAULT_PATH        "config/star_sword/mechanic.state.tsv"
#define SS_CTRL_DEFAULT_MS          200   /* ctrlms= 默认轮询周期 */
#define SS_CTRL_MIN_MS              50    /* ctrlms= 下限 */
#define SS_CTRL_MAX_MS              5000  /* ctrlms= 上限 */
#define SS_CTRL_DEFAULT_BUDGET      3     /* ctrlbudget= 每开关默认执行次数 */
#define SS_CTRL_MIN_BUDGET          0
#define SS_CTRL_MAX_BUDGET          1000
#define SS_CTRL_MAX_ENTRIES         64    /* 状态表容量（当前默认表 38 项） */
#define SS_CTRL_ID_LEN              96    /* 机制 id 上限 */
#define SS_CTRL_BY_LEN              32    /* 写入者标识上限 */
#define SS_CTRL_MAX_FILE            (256u * 1024u) /* 状态表文件上限 */
#define SS_CTRL_BOOL                0     /* bool 类型（与 Java MechanicRegistry 对拍） */
#define SS_CTRL_NUM                 1     /* num 类型 */


/* ---- 日志级别（数值越大越详细） ------------------------------------------ */
#define SS_LEVEL_ERROR 0
#define SS_LEVEL_WARN  1
#define SS_LEVEL_INFO  2
#define SS_LEVEL_DEBUG 3

/* ---- 运行期 options（解析自 JVM 传入的 options 字符串） ------------------ */
typedef struct ss_options {
    char log_path[SS_MAX_PATH];                          /* log=<路径>，默认 starsword_jvmti.log */
    char patch_dir[SS_MAX_PATH];                         /* patchDir=<目录>，默认空 = 不替换 */
    char hollow_dir[SS_MAX_PATH];                        /* hollowdir=<目录>，默认 config/star_sword/hollow（B3） */
    char prefixes[SS_MAX_PREFIXES][SS_MAX_PREFIX_LEN];   /* samplePrefixes= 点号前缀；"*" = 全采样 */
    int  prefix_count;
    char retransform[SS_MAX_RETRANSFORM][SS_MAX_CLASS_NAME]; /* retransform=<类名>[,<类名>]，默认空 */
    int  retransform_count;
    char dump_dir[SS_MAX_PATH];                          /* dumpDir=<目录>，默认空 = 不导出运行期字节 */
    char dump_classes[SS_MAX_DUMP_CLASSES][SS_MAX_DUMP_CLASS_LEN]; /* dumpClasses= 点号前缀；"*" = 全部 */
    int  dump_class_count;
    int  dump_max_per_class;                             /* maxDumpPerClass=，每个类最多导出几次，默认 2 */
    int  dump_max_files;                                 /* maxDumpFiles=，导出文件总数上限，默认 200 */
    int  apply_dump;                                     /* applydump=0|1，默认 0 = 不轮询 applied 取证请求 */
    int  apply_dump_poll_ms;                             /* applydumppoll=<毫秒>，请求文件轮询周期，默认 250 */
    char check_classes[SS_MAX_CHECK_CLASSES][SS_MAX_CLASS_NAME]; /* checkClasses=<点号类名>[,<类名>]，默认空 = 关闭 */
    int  check_class_count;                              /* checkClasses 条目数 */
    int  check_delay;                                    /* checkDelay=<秒>，延迟多久后回读，默认 30，范围 0..3600 */
    char jniops_file[SS_MAX_PATH];                       /* jniops=<文件路径>，默认空 = 关闭（M4 操作声明文件） */
    int  jniops_delay;                                   /* jniopsAt=<秒>，attach 后延迟多久执行 jniops，默认 10，范围 0..3600 */
    char jniops_wait_classes[SS_JNIOPS_MAX_WAIT_CLASSES][SS_MAX_CLASS_NAME]; /* jniopswaitclass= 等待类名（点号/斜杠均可） */
    int  jniops_wait_class_count;                        /* jniopswaitclass 条目数；0 = 不等待（默认） */
    int  jniops_tries;                                   /* jniopstries= 最大轮询次数，默认 0 = 轮询到超时上限 */
    int  jniops_interval;                                /* jniopsinterval=<毫秒>，轮询间隔，默认 1000，范围 100..60000 */
    int  jniops_repeat_ms;                               /* jniopsrepeat=<毫秒>，同一 attach 内多轮执行的间隔，默认 0 = 关闭，范围 100..600000 */
    int  jniops_repeat_count;                            /* jniopsrepeatcount=<次数>，总执行次数，默认 1，范围 1..64；repeat=0 时忽略 */
    int  watchdog_ms;                                    /* watchdog=<毫秒>，0 = 关闭（默认），范围 0..3600000 */
    /* ---- JVMTI 表快照：snapshot / snapshottest / tablewatch ---------------- */
    int  snapshot;                                       /* snapshot=0|1，默认 1 = 取只读私有快照；0 = 完全走原 env */
    char snapshottest[SS_SNAPSHOT_TEST_LEN];             /* snapshottest=none|getversion，默认 none（取证开关） */
    int  tablewatch_ms;                                  /* tablewatch=<毫秒>，0 = 关闭（默认）；只读比对表变化 */
    char baseline_dir[SS_MAX_PATH];                      /* baselineDir=<目录>，默认空 = 关闭（M-E 类字节基线） */
    int  verify_ms;                                      /* verify=<毫秒>，0 = 关闭（默认），非 0 范围 500..3600000 */
    int  restore;                                        /* restore=0|1，检测到 drift 时是否用基线字节恢复，默认 1 */
    int  selfheal;                                       /* selfheal=0|1，默认 0：CFLH/retransform 上无条件回放基线（需链尾前提） */
    char invariants_file[SS_MAX_PATH];                   /* invariants=<文件>，默认空 = 关闭（M-E-b 结构不变量） */
    int  invariant_ms;                                   /* invariantms=<毫秒>，0 = 关闭，非 0 范围 500..3600000，默认 2000 */
    int  invariant_restore;                              /* invariantrestore=0|1，默认 1 = 有 restore 列即自动恢复（M-E-c） */
    int  invariant_restore_max;                          /* invariantrestoremax=<n>，每行最多恢复次数，默认 3，范围 0..1000 */
    /* ---- E6 字段写闸门（FieldModification watch） ------------------------- */
    char fieldwatch[SS_FIELDWATCH_MAX_TARGETS][SS_FIELDWATCH_SPEC_LEN]; /* fieldwatch=<点号类>:<字段>:<签名>:<null|capture> */
    int  fieldwatch_count;                               /* fieldwatch 条目数；0 = 关闭（默认） */
    char field_guard[SS_FIELDWATCH_SPEC_LEN];            /* fieldguard=<点号类>:<静态方法>:<签名>（返回受保护对象） */
    char field_report[SS_FIELDWATCH_SPEC_LEN];           /* fieldreport=<点号类>:<静态方法>:<签名>（恢复回调，可选） */
    int  fieldwatch_ms;                                  /* fieldwatchms=<毫秒>，同步受保护对象集合的周期，默认 1000 */
    char field_backup[SS_FIELDWATCH_SPEC_LEN];           /* fieldbackup=<点号类>:<静态方法>（([Ljava/lang/Object;)V，native 侧备份回灌） */
    int  field_backup_ms;                                /* fieldbackupms=<毫秒>，备份回灌周期，默认 5000 */
    char tick_method[SS_TICKTRIGGER_SPEC_LEN];           /* tickmethod=<点号类>:<方法>（()V），冗余触发目标 */
    char tick_thread[SS_TICKTRIGGER_THREAD_LEN];         /* tickthread=<线程名>，只在这个线程上开 MethodEntry */
    char tick_bridge[SS_TICKTRIGGER_SPEC_LEN];           /* tickbridge=<点号类>:<静态方法>（()V），回调 Java patrol */
    int  tick_ms;                                        /* tickms=<毫秒>，两次回调最小间隔（0 = 每个事件都调） */
    /* ---- nativecmd 文件式命令（B 段） --------------------------------------- */
    char nativecmd_dir[SS_MAX_PATH];                     /* nativecmd=<目录>，空串 = 禁用 */
    int  nativecmd_ms;                                   /* nativecmdms=<毫秒>，轮询周期，50..5000，默认 50 */
    char nativecmd_spec[SS_NATIVECMD_SPEC_LEN];          /* nativecmdspec=<holder:listener:bus:expected> */
    /* ---- D 段 ctrl 控制面（native 权威状态表） ------------------------------- */
    char ctrl_path[SS_MAX_PATH];                         /* ctrl=<路径>，默认 config/star_sword/mechanic.state.tsv */
    int  ctrl_ms;                                        /* ctrlms=<毫秒>，mtime/size 检查周期，50..5000，默认 200 */
    int  ctrl_budget;                                    /* ctrlbudget=<n>，每开关最多执行次数，0..1000，默认 3 */
    /* ---- A2：假死亡屏 native 判定/关屏 ------------------------------------- */
    int  deathtrap;                                      /* deathtrap=1|0，默认 1 */
    char deathtrap_class[SS_MAX_CLASS_NAME];             /* deathtrapclass=，默认 Minecraft */
    char deathtrap_method[SS_MAX_KEY_LEN];               /* deathtrapmethod=，默认 setScreen */
    char deathtrap_sig[SS_MAX_KEY_LEN];                  /* deathtrapsig=，默认 (L...Screen;)V */
    int  deathtrap_slot;                                 /* deathtrapslot=，默认 1（实例方法 0=this） */
    int  deathtrap_ms;                                   /* deathtrapms=，就绪轮询周期，默认 200 */
    char deathtrap_screen[SS_MAX_CLASS_NAME];            /* deathtrapscreen=，默认 DeathScreen（父类链匹配） */
    char deathtrap_health[SS_MAX_KEY_LEN];               /* deathtraphealth=<类>:<静态 float 字段> */
    char deathtrap_screen_field[SS_MAX_KEY_LEN];         /* deathtrapscreenfield=，'/' 分隔候选 */
    char deathtrap_screen_desc[SS_MAX_KEY_LEN];          /* deathtrapscreendesc=字段描述符 */
    char deathtrap_removed[SS_MAX_KEY_LEN];              /* deathtrapremoved=，'/' 分隔候选（()V） */
    char deathtrap_mouse_field[SS_MAX_KEY_LEN];          /* deathtrapmousefield=，'/' 分隔候选 */
    char deathtrap_mouse_desc[SS_MAX_KEY_LEN];           /* deathtrapmousedesc=字段描述符 */
    char deathtrap_grab[SS_MAX_KEY_LEN];                 /* deathtrapgrab=，'/' 分隔候选（()V） */
    char deathtrap_thread[SS_MAX_KEY_LEN];               /* deathtrapthread=，默认 Render thread */
    char deathtrap_status[SS_MAX_PATH];                  /* deathtrapstatus=，Java 读它判断 native/java */
    char deathtrap_callback[SS_MAX_KEY_LEN];             /* deathtrapcallback=<类>:<静态方法>:<签名> */
    int  max_per_class;                                  /* maxPerClass=，每个类名最多写几条，默认 3 */
    int  max_total;                                      /* maxTotal=，hook 采样日志总条数上限，默认 20000 */
    /* ---- ⑩ attachguard（Phase B：可拒绝，默认 audit） ---------------------- */
    int  attachguard;                                    /* attachguard=off|audit|log|block，默认 block */
    int  attachguard_explicit;                           /* 1 = options 里显式给了 attachguard=（0 时允许 policy 有效值接管） */
    char attachguard_source[24];                         /* attachguardsource=policy|option|default（来源诊断，空=option/default） */
    int  attachguard_wait_ms;                            /* attachguardwait=<毫秒>，等 instrument.dll 的上限，默认 3000 */
    char attachguard_key[SS_ATTACHGUARD_KEY_LEN];         /* sskey=<hex>：豁免凭据（与 trust 路径 OR） */
    char attachguard_key_file[SS_MAX_PATH];              /* sskeyfile=<路径>：从文件读同一把 key（helper 侧写、native 侧读） */
    char attachguard_status_path[SS_MAX_PATH];            /* attachguardstatus=<路径>：状态行落盘，供 Java 侧 /starsword agent status 读 */
    char attachguard_trust_path[SS_MAX_PATH];             /* attachguard.trust=<TSV>：Java 归一化的 <sha>\t<绝对路径>；native 只按路径匹配 */
    char attachguard_ready_path[SS_MAX_PATH];             /* attachguardready=<路径>：Java 就绪文件；空 = config/star_sword/.attachguard-ready */
    int  attachguard_ready_wait_ms;                       /* attachguardreadywait=<毫秒>：等就绪文件的上限，默认 10000 */
    int  selftest;                                       /* selftest=1|0，启动时做 SHA-256 已知向量自测，默认 1 */
    int  log_level;                                      /* logLevel=error|warn|info|debug，默认 info */
    int  unknown_count;                                  /* 未知 key 记录（解析后再打日志） */
    char unknown_keys[SS_MAX_UNKNOWN_KEYS][SS_MAX_KEY_LEN];
    int  duplicate_count;                                /* 重复 key 记录（标量 key 后值覆盖前值） */
    char duplicate_keys[SS_MAX_UNKNOWN_KEYS][SS_MAX_KEY_LEN];
    int  truncated_count;                                /* 列表/路径被截断的次数（超容量时） */
} ss_options;

/* ---- 预生成补丁条目（patchDir 契约见 PROTOCOL.md §4） -------------------- */
typedef struct ss_patch_entry {
    char name_dot[SS_MAX_CLASS_NAME];    /* 点号内部名：com.example.Target */
    char name_slash[SS_MAX_CLASS_NAME];  /* 斜杠内部名：com/example/Target */
    char orig_sha[SS_SHA256_HEX_SIZE];   /* manifest 的 origClassSha256Hex（小写 hex） */
    char patched_sha[SS_SHA256_HEX_SIZE];/* manifest 的 patchedClassSha256Hex（加载时校验文件） */
    unsigned char *bytes;                /* 预生成补丁类字节（malloc，加载期一次分配） */
    size_t bytes_len;
    int  method_count;                   /* manifest 的 methodCount，仅日志用 */
    int  usable;                         /* 1 = 已加载且 patchedSha 校验通过 */
    volatile int applied;                /* 1 = 曾在 ClassFileLoadHook 里成功替换过（M5 watchdog/回放用） */
    long long apply_count;               /* 已替换次数（限流日志用） */
    long long reject_count;              /* 指纹不符拒绝次数 */
    long long reapply_count;             /* M5：retransform 时直接回放缓存补丁字节的次数 */
} ss_patch_entry;

/* ---- M-E 基线条目（baselineDir 契约见 PROTOCOL.md §4.8） ------------------ */
/*
 * 一条基线 = 运行者声明的"某类的期望整类字节 + 期望 SHA-256（manifest 校验用）"。
 *  - bytes/bytes_len：基线整类字节；verify 线程检测到 drift 且 restore=1 时，
 *    由 hook 在 retransform 回调里用这份字节替换（= 恢复）。
 *  - capture_sha：**运行期基线**——首次探测该类时用 GetBytecodes 计算的
 *    "方法字节码多重集指纹"。检测比对的是它，而不是整类字节 SHA：HotSpot 的
 *    retransform 回读字节会受常量池重构影响，而同进程内 GetBytecodes 稳定。
 */
typedef struct ss_baseline_entry {
    char name_dot[SS_MAX_CLASS_NAME];    /* 点号内部名：com.example.Target */
    char name_slash[SS_MAX_CLASS_NAME];  /* 斜杠内部名：com/example/Target */
    char expected_sha[SS_SHA256_HEX_SIZE]; /* manifest 声明的整类字节 SHA-256（小写 hex） */
    unsigned char *bytes;                /* 基线整类字节（malloc，恢复时作为 replacement） */
    size_t bytes_len;
    int  usable;                         /* 1 = 已加载且 manifest SHA 校验通过 */
    char capture_sha[SS_SHA256_HEX_SIZE];/* 首次探测捕获的方法字节码聚合 SHA-256 */
    volatile int captured;               /* 1 = capture_sha 已建立（运行期基线） */
    volatile int restore_pending;        /* 1 = verify 线程请求 hook 用基线字节顶回（一次性） */
    volatile int missing_logged;         /* 1 = 已记过 verify.error reason=notLoaded（避免每 tick 刷屏） */
    volatile long long probe_count;      /* 已探测次数 */
    volatile long long drift_count;      /* 检测到 drift 次数 */
    volatile long long restore_count;    /* hook 实际用基线字节恢复的次数 */
} ss_baseline_entry;

/* ---- agent 全局状态 ------------------------------------------------------ */
typedef struct ss_agent_state {
    JavaVM *jvm;
    jvmtiEnv *jvmti;
    jrawMonitorID log_lock;         /* 保护日志文件与"每类限流表"（CreateRawMonitor 建） */
    jrawMonitorID dump_lock;        /* 保护 dump 限流表 + dump 文件写入（CreateRawMonitor 建） */
    volatile int live;              /* 1 = 已进入 live phase（VMInit 或 OnAttach 之后） */
    volatile int shutting_down;     /* 1 = VMDeath / OnUnload，后续日志尽量少做 */
    volatile int post_init_done;    /* 1 = 类统计 + retransform 已执行过（只做一次） */
    volatile int attached;          /* 1 = Agent_OnAttach（晚进场）；0 = Agent_OnLoad（premain） */
    volatile long long hook_callbacks;    /* ClassFileLoadHook 总回调数 */
    volatile long long hook_retransforms; /* 其中 retransform/redefine 触发的回调数 */
    volatile long long hook_patched;      /* 实际替换为补丁字节的次数 */
    volatile long long hook_rejects;      /* 因指纹不符拒绝替换的次数 */
    volatile long long log_lines;         /* 已写日志行数 */
    volatile long long log_dropped;       /* 因限流（maxPerClass/maxTotal）丢弃的行数 */
    volatile long long log_cap_warned;    /* maxTotal 到顶只警告一次 */
    /* ---- ⑩ attachguard 计数（Phase B：审计 + 拒绝 + 自检/trust 状态） ------ */
    volatile int attachguard_armed;              /* 1 = inline hook 已装上并生效 */
    volatile long long attachguard_calls;        /* 进入 attachguard hook 的总次数 */
    volatile long long attachguard_trusted;      /* 其中 sskey 或 trust 路径命中的次数 */
    volatile long long attachguard_foreign;      /* 其中没有命中的次数（audit/log 放行，block 拒绝） */
    volatile long long attachguard_blocked;      /* block 档实际拒绝的次数（返回值非 0） */
    volatile long long attachguard_panic;        /* 1 = 通过 -D/option 进入 panic（不拦截） */
    volatile long long attachguard_selfcheck_fail; /* 1 = 武装前自检不通过（因此未武装） */
    volatile long long attachguard_trust_entries;  /* native 实际读入的 trust TSV 条目数 */
    volatile long long dump_files;        /* 已写出的 dump .class 文件数 */
    volatile long long dump_failures;     /* dump 写文件失败次数 */
    volatile long long dump_skipped;      /* 因每类/总量上限跳过的 dump 次数 */
    volatile long long dump_limit_warned; /* maxDumpFiles 到顶只警告一次 */
    volatile long long check_present;     /* 延迟回读：找到的 checkClasses 类数 */
    volatile long long check_bytecodes;   /* 延迟回读：成功回读的方法数（= check.bytecodes 日志行数） */
    volatile long long check_skipped;     /* 延迟回读：GetBytecodes 失败/无能力而跳过的方法数 */
    volatile int check_thread_started;    /* 1 = RunAgentThread 已启动（只启动一次） */
    volatile long long jniops_executed;   /* M4：成功执行的 jniops 操作数 */
    volatile long long jniops_failed;     /* M4：失败的 jniops 操作数 */
    volatile long long jniops_refs;       /* M4：创建的 JNI 全局引用数 */
    volatile int jniops_thread_started;   /* 1 = jniops agent 线程已启动（只启动一次） */
    volatile long long watchdog_ticks;    /* M5：watchdog 线程执行 tick 数 */
    volatile long long watchdog_retransforms; /* M5：watchdog 触发 RetransformClasses 成功次数 */
    volatile long long watchdog_failures; /* M5：watchdog retransform 失败次数 */
    volatile long long watchdog_reapplies;/* M5：hook 里直接回放缓存补丁字节次数（patch.reapply） */
    volatile int watchdog_thread_started; /* 1 = watchdog agent 线程已启动（只启动一次） */
    volatile long long baseline_entries;  /* M-E：已加载的基线条目数（成功校验的） */
    volatile long long baseline_rejects;  /* M-E：基线条目被拒（文件不可读/SHA 不符）次数 */
    volatile long long verify_ticks;      /* M-E：verify 线程执行 tick 数 */
    volatile long long verify_probes;     /* M-E：成功探测（指纹已计算）的类次数 */
    volatile long long verify_drifts;     /* M-E：检测到 drift 的类次数 */
    volatile long long verify_errors;     /* M-E：探测失败次数（能力缺失/取字节失败等） */
    volatile long long verify_restores;   /* M-E：restore.done ok=1 次数 */
    volatile long long verify_restore_failures; /* M-E：restore.fail 次数 */
    volatile long long restore_applied;   /* M-E：hook 里真正用基线字节替换的次数（restore.apply） */
    volatile long long selfheal_applies;  /* selfheal：CFLH/retransform 上回放基线的次数 */
    volatile long long selfheal_refusals; /* selfheal：因链尾/attachguard 前提不满足被拒的次数 */
    volatile long long selfheal_failures; /* selfheal：分配/写回失败（fail-open 保留原字节）次数 */
    volatile int verify_thread_started;   /* 1 = verify agent 线程已启动（只启动一次） */
    volatile long long invariant_entries; /* M-E-b：已加载的不变量条目数 */
    volatile long long invariant_rounds;  /* M-E-b：不变量检测轮次 */
    volatile long long invariant_checks;  /* M-E-b：累计执行的不变量检查次数 */
    volatile long long invariant_drifts;  /* M-E-b：累计 drift 次数（状态翻转） */
    volatile long long invariant_recovered; /* M-E-b：累计 recovered 次数（drift -> ok） */
    volatile long long invariant_errors;  /* M-E-b：累计探测错误次数 */
    volatile long long invariant_baselines; /* M-E-c：累计捕获的基线值数 */
    volatile long long invariant_restore_attempts; /* M-E-c：累计恢复尝试次数（含成功/失败） */
    volatile long long invariant_restore_ok;       /* M-E-c：复探确认恢复成功的次数 */
    volatile long long invariant_restore_fail;     /* M-E-c：恢复失败（动作失败/复探仍 drift）次数 */
    volatile long long invariant_restore_limits;   /* M-E-c：因上限停止恢复的行次数 */
    volatile int invariant_thread_started; /* 1 = invariant agent 线程已启动（只启动一次） */
    volatile long long fieldwatch_events;     /* E6：FieldModification 事件数（目标字段被写次数） */
    volatile long long fieldwatch_restores;   /* E6：实际回写原值的次数 */
    volatile long long fieldwatch_errors;     /* E6：回写失败/异常次数 */
    volatile long long fieldwatch_armed;      /* E6：当前 armed 对象数（受保护实体） */
    volatile long long fieldwatch_syncs;      /* E6：受保护集合同步轮次 */
    volatile long long ticktrigger_events;    /* E6-B：MethodEntry 事件数（目标方法进入次数） */    volatile long long ticktrigger_calls;     /* E6-B：实际回调 Java 的次数（节流后） */
    volatile long long ticktrigger_errors;    /* E6-B：回调失败/异常次数 */
    volatile int ticktrigger_thread_started;  /* 1 = E6-B 解析线程已启动 */
    /* ---- nativecmd（B 段）计数 ---------------------------------------------- */
    volatile long long nativecmd_commands;    /* 已处理命令文件数（含 skip） */
    volatile long long nativecmd_hollowed;    /* hollow 成功类数 */
    volatile long long nativecmd_restored;    /* restore 成功类数 */
    volatile int nativecmd_thread_started;    /* 1 = nativecmd 轮询线程已启动 */
    volatile int nativecmd_rereg_thread_started; /* 1 = rereg 自检线程已启动 */
    unsigned int caps_method_entry : 1;       /* can_generate_method_entry_events（E6-B 冗余触发） */
    volatile int fieldwatch_thread_started;   /* 1 = fieldwatch agent 线程已启动（只启动一次） */
    volatile int fieldwatch_enabled;          /* 1 = 已有 target 解析成功并开启事件 */
    unsigned int caps_field_modification : 1;/* can_generate_field_modification_events（E6 字段写闸门） */
    unsigned int caps_class_hook : 1;        /* can_generate_all_class_hook_events */
    unsigned int caps_retransform : 1;       /* can_retransform_classes */
    unsigned int caps_redefine : 1;          /* can_redefine_classes */
    unsigned int caps_bytecodes : 1;         /* can_get_bytecodes（M1 GetBytecodes 回读） */
    unsigned int caps_tag_objects : 1;       /* can_tag_objects（可选，M4 反查用） */
    unsigned int caps_force_early_return : 1;/* can_force_early_return（可选，PoC 用） */
    unsigned int caps_local_variables : 1;   /* can_access_local_variables（A2：MethodEntry 取 setScreen 入参） */
    unsigned int caps_constant_pool : 1;     /* can_get_constant_pool（可选，离线取证用） */
} ss_agent_state;

/* 定义在 ss_agent.c */
extern ss_agent_state g_ss;
extern ss_options g_ss_opts;
extern ss_patch_entry g_ss_patches[SS_MAX_PATCH_ENTRIES];
extern int g_ss_patch_count;
extern ss_baseline_entry g_ss_baseline[SS_MAX_BASELINE_ENTRIES];
extern int g_ss_baseline_count;

#ifdef __cplusplus
}
#endif

#endif /* SS_TYPES_H */
