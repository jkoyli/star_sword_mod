/*
 * ss_hook.c — ClassFileLoadHook 探针实现（M0）
 *
 * 线程安全：
 *  - 全局计数器用原子自增；
 *  - "每类最多 N 条"的限流表 + 全局条数上限在 g_ss.log_lock（JVMTI RawMonitor）内更新；
 *  - 实际的日志写入走 ss_log()，它在写文件时再拿一次同一把 RawMonitor。
 *    注意：这里刻意"先释放锁再写日志"，避免在持有 RawMonitor 时调用 JVMTI（降低死锁面），
 *    代价只是极端并发下日志行的先后与采样的先后可能略有偏差（行内有 seq 可排序）。
 *
 * 为什么 hook 内不做 GetBytecodes / RetransformClasses：
 *  - 类加载期类还没真正定义，GetBytecodes 拿不到方法；
 *  - 在 ClassFileLoadHook 内再调 RetransformClasses 会重入/死锁（JVMTI 规范与实战都禁止）。
 *  M1 的"回读校验"放在 Agent_OnAttach / VMInit 之后（见 ss_agent.c）。
 */
#include "ss_hook.h"
#include "ss_baseline.h"
#include "ss_dump.h"
#include "ss_log.h"
#include "ss_patch.h"
#include "ss_util.h"

#include <stdio.h>
#include <string.h>

/* 每类限流表：开放寻址、固定大小、零动态分配（热路径安全） */
#define SS_CLASS_SLOT_COUNT 2048u
#define SS_CLASS_SLOT_MASK  (SS_CLASS_SLOT_COUNT - 1u)
#define SS_CLASS_SLOT_PROBES 8

typedef struct ss_class_slot {
    unsigned int hash;   /* 0 表示空槽；实际 hash 强制非 0 */
    unsigned int count;  /* 该类的回调计数 */
} ss_class_slot;

static ss_class_slot s_class_slots[SS_CLASS_SLOT_COUNT];
static volatile long long s_class_slot_overflow = 0; /* 限流表探测失败的次数 */

/* FNV-1a 32-bit：只用于限流表定位，不用于安全指纹（安全指纹一律 SHA-256） */
static unsigned int ss_name_hash(const char *s)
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

/* 是否为抽样类（点号前缀匹配；"*" 表示全采样） */
static int ss_is_sampled(const char *dotted)
{
    int i = 0;

    if (dotted == NULL) {
        return 0;
    }
    for (i = 0; i < g_ss_opts.prefix_count; i++) {
        const char *prefix = g_ss_opts.prefixes[i];
        if (prefix[0] == '*' && prefix[1] == '\0') {
            return 1;
        }
        if (ss_starts_with(dotted, prefix)) {
            return 1;
        }
    }
    return 0;
}

/*
 * 限流判断（调用方必须已持有 log_lock，或在初始化早期单线程环境）。
 * 返回 1 = 这条可以写；0 = 超过 maxPerClass / maxPerClass==0，丢弃。
 * 无论是否允许写，都会累加该类的计数。
 */
static int ss_sample_allow_locked(const char *key)
{
    unsigned int h = 0;
    unsigned int idx = 0;
    int probe = 0;
    int max_per_class = g_ss_opts.max_per_class;

    if (key == NULL) {
        key = "<null>";
    }
    h = ss_name_hash(key);
    idx = h & SS_CLASS_SLOT_MASK;

    for (probe = 0; probe < SS_CLASS_SLOT_PROBES; probe++) {
        ss_class_slot *slot = &s_class_slots[(idx + (unsigned int)probe) & SS_CLASS_SLOT_MASK];
        if (slot->hash == 0u) {
            slot->hash = h;
            slot->count = 1u;
            return (max_per_class >= 1) ? 1 : 0;
        }
        if (slot->hash == h) {
            slot->count++;
            return (slot->count <= (unsigned int)max_per_class) ? 1 : 0;
        }
    }

    /* 表满（同一簇内 8 个槽都被别的类占了）：保守丢弃并计数 */
    (void)ss_atomic_inc64(&s_class_slot_overflow);
    return 0;
}

void JNICALL ss_class_file_load_hook(jvmtiEnv *jvmti_env,
                                     JNIEnv *jni_env,
                                     jclass class_being_redefined,
                                     jobject loader,
                                     const char *name,
                                     jobject protection_domain,
                                     jint class_data_len,
                                     const unsigned char *class_data,
                                     jint *new_class_data_len,
                                     unsigned char **new_class_data)
{
    long long seq = 0;
    int is_redefined = (class_being_redefined != NULL) ? 1 : 0;
    int name_null = (name == NULL) ? 1 : 0;
    const char *mode = "load";
    char dotted[SS_MAX_CLASS_NAME];
    char name_slash[SS_MAX_CLASS_NAME];
    char sha[SS_SHA256_HEX_SIZE];
    char fields[1200];
    int have_sha = 0;
    int replaced = 0;
    int sampled = 0;
    int allowed = 0;
    int cap_warn = 0;
    ss_patch_entry *patch = NULL;

    (void)jni_env;
    (void)loader;
    (void)protection_domain;

    seq = ss_atomic_inc64(&g_ss.hook_callbacks);

    if (is_redefined) {
        mode = "retransform";
    } else if (name_null) {
        mode = "null-name"; /* JVMTI 无法给出内部名：常见于 retransform/隐藏类，单独一档便于统计 */
    } else {
        mode = "load";
    }
    if (is_redefined || name_null) {
        (void)ss_atomic_inc64(&g_ss.hook_retransforms);
    }

    if (name != NULL) {
        ss_slashes_to_dots(name, dotted, sizeof(dotted));
        ss_strlcpy(name_slash, name, sizeof(name_slash));
    } else {
        ss_strlcpy(dotted, "<null>", sizeof(dotted));
        name_slash[0] = '\0';
    }

    if (seq == 1) {
        ss_log(SS_LEVEL_INFO, "hook.first",
               "seq=%lld mode=%s name=%s len=%ld",
               seq, mode, dotted, (long)class_data_len);
    }

    /* class_data 理论上永远非 NULL，但防御性处理：没有字节就只记一条 debug 后返回 */
    if (class_data == NULL || class_data_len < 0) {
        ss_log(SS_LEVEL_DEBUG, "hook.badData",
               "seq=%lld mode=%s name=%s len=%ld", seq, mode, dotted, (long)class_data_len);
        return;
    }

    /* ---- 1) 运行期原字节导出（替换前） -------------------------------------
     * 只有 dumpDir + dumpClasses 配置且类名命中前缀时才写文件；限流（每类/总量）
     * 与文件 IO 都在 ss_dump.c 内完成，这里只传"收到的原字节"，绝不修改 class_data。
     * mode=load 是加载期字节；mode=retransform 是 JVM 重构字节（实测与磁盘 class 不同，
     * 正是离线补丁工具要喂的输入）。
     */
    if (!name_null && name[0] != '[') {
        ss_dump_emit(dotted, class_data, (size_t)class_data_len, mode);
    }

    /* ---- 2) patchDir 精确匹配（M0 默认 patch_count==0，整段跳过） ----
     * M5 防覆盖：若该条目**曾成功应用过补丁**（applied=1），retransform/redefine 回调里
     * 不再比对指纹，直接回放缓存补丁字节（记 patch.reapply）。对手把方法改回去后，
     * 下一次 retransform（watchdog 或任何人触发）都会被这里顶回补丁值。
     */
    if (!name_null && name[0] != '[' && g_ss_patch_count > 0) {
        patch = ss_patch_find(g_ss_patches, g_ss_patch_count, name_slash);
    }
    if (patch != NULL && patch->applied && is_redefined) {
        jvmtiError err = JVMTI_ERROR_NONE;
        unsigned char *mem = NULL;

        err = (*jvmti_env)->Allocate(jvmti_env, (jlong)patch->bytes_len, &mem);
        if (err == JVMTI_ERROR_NONE && mem != NULL
            && new_class_data != NULL && new_class_data_len != NULL) {
            long long reapply_count = 0;

            memcpy(mem, patch->bytes, patch->bytes_len);
            *new_class_data = mem;
            *new_class_data_len = (jint)patch->bytes_len;
            replaced = 1;
            (void)ss_atomic_inc64(&g_ss.hook_patched);
            (void)ss_atomic_inc64(&g_ss.watchdog_reapplies);
            reapply_count = ss_atomic_inc64(&patch->reapply_count);
            if (reapply_count <= 10 || (reapply_count % 100) == 0) {
                ss_log(SS_LEVEL_INFO, "patch.reapply",
                       "seq=%lld mode=%s name=%s patchedLen=%ld reapplyCount=%lld refuse=0",
                       seq, mode, dotted, (long)patch->bytes_len, reapply_count);
            }
        } else {
            ss_log(SS_LEVEL_ERROR, "patch.apply.failed",
                   "seq=%lld name=%s err=%d action=keepOriginal",
                   seq, dotted, (int)err);
        }
    } else if (patch != NULL) {
        ss_sha256_hex_of(class_data, (size_t)class_data_len, sha);
        have_sha = 1;
        if (ss_hex_equal(sha, patch->orig_sha)) {
            jvmtiError err = JVMTI_ERROR_NONE;
            unsigned char *mem = NULL;
            long long apply_count = 0;

            err = (*jvmti_env)->Allocate(jvmti_env, (jlong)patch->bytes_len, &mem);
            if (err == JVMTI_ERROR_NONE && mem != NULL
                && new_class_data != NULL && new_class_data_len != NULL) {
                memcpy(mem, patch->bytes, patch->bytes_len);
                *new_class_data = mem;
                *new_class_data_len = (jint)patch->bytes_len;
                replaced = 1;
                patch->applied = 1;
                (void)ss_atomic_inc64(&g_ss.hook_patched);
                apply_count = ss_atomic_inc64(&patch->apply_count);
                if (apply_count <= 5 || (apply_count % 100) == 0) {
                    ss_log(SS_LEVEL_INFO, "patch.apply",
                           "seq=%lld mode=%s name=%s origSha12=%.12s patchedLen=%ld applyCount=%lld",
                           seq, mode, dotted, patch->orig_sha, (long)patch->bytes_len,
                           apply_count);
                }
            } else {
                ss_log(SS_LEVEL_ERROR, "patch.apply.failed",
                       "seq=%lld name=%s err=%d action=keepOriginal",
                       seq, dotted, (int)err);
            }
        } else {
            long long reject_count = 0;
            (void)ss_atomic_inc64(&g_ss.hook_rejects);
            reject_count = ss_atomic_inc64(&patch->reject_count);
            if (reject_count <= 3 || (reject_count % 100) == 0) {
                ss_log(SS_LEVEL_WARN, "patch.reject",
                       "seq=%lld mode=%s name=%s expectedOrigSha12=%.12s actualSha12=%.12s refuse=1",
                       seq, mode, dotted, patch->orig_sha, sha);
            }
        }
    }

    /* ---- 2.5) M-E 基线恢复：verify 线程用 restore_pending 标记要恢复的类 ----
     * 检测（agent 线程里的方法字节码指纹比对）在 ss_verify.c 完成；这里只负责在
     * retransform 回调中把**基线整类字节**作为 replacement 顶回去（只 Allocate + memcpy，
     * 不做重转换、不做字节码回读）。
     * patchdir 条目优先（补丁类由上面的 patch.reapply/patch.apply 管），本分支只处理
     * 没有可用补丁条目的纯基线类；restore_pending 由 verify 线程置 1、这里消费后清 0。
     */
    if (!replaced && is_redefined && patch == NULL && !name_null && name[0] != '['
        && g_ss_baseline_count > 0) {
        ss_baseline_entry *base = ss_baseline_find(name_slash);

        if (base != NULL && base->usable && base->restore_pending) {
            jvmtiError berr = JVMTI_ERROR_NONE;
            unsigned char *mem = NULL;

            berr = (*jvmti_env)->Allocate(jvmti_env, (jlong)base->bytes_len, &mem);
            if (berr == JVMTI_ERROR_NONE && mem != NULL
                && new_class_data != NULL && new_class_data_len != NULL) {
                memcpy(mem, base->bytes, base->bytes_len);
                *new_class_data = mem;
                *new_class_data_len = (jint)base->bytes_len;
                replaced = 1;
                base->restore_pending = 0;
                (void)ss_atomic_inc64(&base->restore_count);
                (void)ss_atomic_inc64(&g_ss.restore_applied);
                {
                    long long rc = base->restore_count;
                    if (rc <= 10 || (rc % 100) == 0) {
                        ss_log(SS_LEVEL_INFO, "restore.apply",
                               "seq=%lld mode=%s name=%s len=%ld baselineSha12=%.12s "
                               "restoreCount=%lld",
                               seq, mode, dotted, (long)base->bytes_len,
                               base->expected_sha, rc);
                    }
                }
            } else {
                ss_log(SS_LEVEL_ERROR, "restore.apply.failed",
                       "seq=%lld name=%s err=%d action=keepOriginal", seq, dotted, (int)berr);
            }
        }
    }

    /* 已被替换的类不再重复写 hook.callback（patch.apply 已经记录了完整信息） */
    if (replaced) {
        return;
    }

    /* ---- 3) 采样判定 ----
     * agent 是通用工具，默认 samplePrefixes 为空 => 不写任何 hook.callback。
     * 只有运行者显式声明了采样前缀（点号形式）时才记录逐条回调样本；
     * 未配置前缀时仅在 DEBUG 级别每 1000 次回调打一条汇总计数（便于确认 hook 常驻）。
     * 注意：retransform/无名回调同样按采样规则处理，避免默认配置刷日志。
     */
    sampled = ss_is_sampled(dotted);
    if (!sampled) {
        if (ss_log_level_enabled(SS_LEVEL_DEBUG) && (seq % 1000) == 0) {
            ss_log(SS_LEVEL_DEBUG, "hook.count",
                   "seq=%lld callbacks=%lld retransform=%lld patched=%lld prefixes=%d",
                   seq, g_ss.hook_callbacks, g_ss.hook_retransforms, g_ss.hook_patched,
                   g_ss_opts.prefix_count);
        }
        return;
    }

    if (!have_sha) {
        ss_sha256_hex_of(class_data, (size_t)class_data_len, sha);
        have_sha = 1;
    }

    /* ---- 4) 限流（RawMonitor 内只做计数，不写文件） ---- */
    if (g_ss.log_lock != NULL && g_ss.jvmti != NULL) {
        jvmtiError lock_err = (*g_ss.jvmti)->RawMonitorEnter(g_ss.jvmti, g_ss.log_lock);
        if (lock_err == JVMTI_ERROR_NONE) {
            if ((long long)g_ss.log_lines >= (long long)g_ss_opts.max_total) {
                (void)ss_atomic_inc64(&g_ss.log_dropped);
                if (g_ss.log_cap_warned == 0) {
                    g_ss.log_cap_warned = 1;
                    cap_warn = 1;
                }
            } else {
                allowed = ss_sample_allow_locked(dotted);
                if (!allowed) {
                    (void)ss_atomic_inc64(&g_ss.log_dropped);
                }
            }
            (void)(*g_ss.jvmti)->RawMonitorExit(g_ss.jvmti, g_ss.log_lock);
        } else {
            /* 拿不到锁：不阻塞，直接按无锁方式判断（极端情况下可能略超限，但不会死锁） */
            allowed = ss_sample_allow_locked(dotted);
        }
    } else {
        allowed = ss_sample_allow_locked(dotted);
    }

    if (cap_warn) {
        ss_log(SS_LEVEL_WARN, "log.cap",
               "maxTotal=%d action=stopHookSamples", g_ss_opts.max_total);
    }
    if (!allowed) {
        return;
    }

    snprintf(fields, sizeof(fields),
             "seq=%lld mode=%s name=%s len=%ld sha256=%s replaced=0",
             seq, mode, dotted, (long)class_data_len, have_sha ? sha : "unavailable");
    ss_log(SS_LEVEL_INFO, "hook.callback", "%s", fields);
}
