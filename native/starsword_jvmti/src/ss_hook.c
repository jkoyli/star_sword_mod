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
#include "ss_guardhooks.h"
#include "ss_baseline.h"
#include "ss_dump.h"
#include "ss_hollow.h"
#include "ss_log.h"
#include "ss_patch.h"
#include "ss_util.h"

#include <stdio.h>
#include <string.h>
#include <wchar.h>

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

/*
 * selfheal 的链尾前提：只有 attachguard=block 已武装时才认为“后来者插不进 CFLH 链尾”。
 * 任何不满足（默认 audit、未武装、off）都返回 0，由调用方 fail-open 并记 selfheal.refuse。
 * 这是项目既有链序口径（boot-timing.md §5/§7）；不自称已证明链尾。
 */
static int ss_selfheal_chain_ready(void)
{
    return ss_attachguard_armed() && strcmp(ss_attachguard_mode_name(), "block") == 0;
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

    /* ---- 2.6) selfheal：CFLH/retransform 上回放基线（2026-12-14 原型） -------
     * 目标：在对手后写（retransform/redefine）时，由本回调直接把整类字节顶回基线，而不是等
     * verify 周期检测后再恢复。**默认关闭**（selfheal=0）；开启条件：
     *   - 仅处理已定义/重定义回调（is_redefined），load 期不动，避免破坏 Mixin/ModLauncher 结果；
     *   - 仅处理 patchdir 未接管的类（patch==NULL），补丁优先；
     *   - 必须有可用基线条目，且当前收到字节与基线 SHA 不同；
     *   - 必须先满足链尾前提：attachguard=block 已武装；否则 fail-open、保留原字节并记
     *     selfheal.refuse reason=chain-order。
     * 失败（Allocate 失败/指针缺失）一律保留原字节并记 selfheal.fail，绝不中断类加载。
     */
    if (!replaced && is_redefined && patch == NULL && !name_null && name[0] != '['
        && g_ss_opts.selfheal && g_ss_baseline_count > 0) {
        ss_baseline_entry *heal = ss_baseline_find(name_slash);

        if (heal != NULL && heal->usable) {
            if (!have_sha) {
                ss_sha256_hex_of(class_data, (size_t)class_data_len, sha);
                have_sha = 1;
            }
            if (!ss_hex_equal(sha, heal->expected_sha)) {
                if (!ss_selfheal_chain_ready()) {
                    long long refusals = ss_atomic_inc64(&g_ss.selfheal_refusals);
                    if (refusals <= 5 || (refusals % 100) == 0) {
                        ss_log(SS_LEVEL_WARN, "selfheal.refuse",
                               "seq=%lld mode=%s name=%s reason=chain-order attachguard=%s "
                               "armed=%d action=keepIncoming",
                               seq, mode, dotted, ss_attachguard_mode_name(),
                               ss_attachguard_armed());
                    }
                } else {
                    jvmtiError herr = JVMTI_ERROR_NONE;
                    unsigned char *mem = NULL;

                    herr = (*jvmti_env)->Allocate(jvmti_env, (jlong)heal->bytes_len, &mem);
                    if (herr == JVMTI_ERROR_NONE && mem != NULL
                        && new_class_data != NULL && new_class_data_len != NULL) {
                        long long applies = 0;
                        long long restore_count = 0;

                        memcpy(mem, heal->bytes, heal->bytes_len);
                        *new_class_data = mem;
                        *new_class_data_len = (jint)heal->bytes_len;
                        replaced = 1;
                        applies = ss_atomic_inc64(&g_ss.selfheal_applies);
                        restore_count = ss_atomic_inc64(&heal->restore_count);
                        (void)ss_atomic_inc64(&g_ss.hook_patched);
                        if (applies <= 10 || (applies % 100) == 0) {
                            ss_log(SS_LEVEL_INFO, "selfheal.apply",
                                   "seq=%lld mode=%s name=%s len=%ld baselineSha12=%.12s "
                                   "applyCount=%lld restoreCount=%lld",
                                   seq, mode, dotted, (long)heal->bytes_len,
                                   heal->expected_sha, applies, restore_count);
                        }
                    } else {
                        long long failures = ss_atomic_inc64(&g_ss.selfheal_failures);
                        if (failures <= 5 || (failures % 100) == 0) {
                            ss_log(SS_LEVEL_ERROR, "selfheal.fail",
                                   "seq=%lld mode=%s name=%s err=%d action=keepIncoming",
                                   seq, mode, dotted, (int)herr);
                        }
                    }
                }
            }
        }
    }

    /* ---- 2.7) B3 dispatch 加载期打空（native CFLH） ------------------------
     * 目标集合由 Java 侧决定（active.tsv PID 门 + class 清单 + classes/<internal>.class 标记）；
     * native 侧优先用本次回调的原始 class_data 在 C 里生成打空字节，失败再回退预生成文件。
     * 平台/我方类在 ss_hollow_lookup 里再拒一次；生成/分配都失败时原样放行（fail-open）。
     */
    if (!replaced && !name_null && name[0] != '[') {
        unsigned char *hollow_bytes = NULL;
        int hollow_len = 0;

        if (ss_hollow_lookup(jvmti_env, jni_env, protection_domain,
                             name_slash, class_data, (size_t)class_data_len,
                             &hollow_bytes, &hollow_len)
            && hollow_bytes != NULL && hollow_len > 0) {
            if (new_class_data != NULL && new_class_data_len != NULL) {
                *new_class_data = hollow_bytes;
                *new_class_data_len = (jint)hollow_len;
                replaced = 1;
                (void)ss_atomic_inc64(&g_ss.hook_patched);
            } else {
                (*jvmti_env)->Deallocate(jvmti_env, hollow_bytes);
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

/* ===========================================================================
 * ⑩ attachguard（Phase B：可拒绝，默认 audit）
 *
 * 目标只有一个：`instrument.dll!Agent_OnAttach`。它是"运行期附加"的唯一入口——
 * 外部进程 attach 进来后，JVM 通过它把我们的 DLL 挂上；`-agentpath` 走的是
 * `Agent_OnLoad`，根本不进这里（所以守卫天然不拦启动期）。
 *
 * 三条不能碰的线（见设计 §5.1 / §7）：
 *   1) 不 hook `GetEnv`（JVMTI 每次调用都走它，钩一次等于把整个 JVM 拉进风险区）；
 *   2) 不 hook 注入 API（`CreateRemoteThread`/`WriteProcessMemory` 那条我们明确不做）；
 *   3) 不碰全局 `jvmtiInterface_1_`。
 *
 * MinHook 的用法（为什么只借它一半）：
 *   `MH_CreateHook` 负责**构建 trampoline**（把目标函数前几条指令搬到可执行缓冲并接回目标），
 *   它本身**不写目标函数**、也不暂停任何线程。真正落补丁的 `MH_EnableHook` /
 *   `MH_DisableHook` / `MH_RemoveHook` 内部会挂起全进程线程（A5-5/A5-6 明令禁止的那件事），
 *   所以这三个 API 一个都不调用：
 *   - 补丁由我方构造 8 字节（E9 rel32 + 原字节[5..8)）并用 InterlockedExchange64 原子替换；
 *   - 还原是同一个 8 字节的原子写回，不释放 trampoline（in-flight 调用不会跳进已释放内存）。
 *
 * Phase B 纪律：只有 block + 未豁免才拒绝（返回非 0）；audit/log 永远放行；
 * 武装前必须过豁免自检；trust 缺失/坏格式只是一条豁免来源不可用，绝不默认拒绝。
 * ========================================================================= */
#ifdef _WIN32

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include "MinHook.h"
#include "hde64.h"

#if defined(__MINGW32__) || defined(__MINGW64__)
#include <excpt.h>
#endif

#include <stdio.h>

/* 目标模块与导出：只允许这两个字面量出现在 GetModuleHandle/GetProcAddress 里 */
#define SS_ATTACHGUARD_MODULE "instrument.dll"
#define SS_ATTACHGUARD_SYMBOL "Agent_OnAttach"

typedef jint(JNICALL *ss_agent_on_attach_fn)(JavaVM *, char *, void *);

/* 8 字节补丁需要的常量：x64 上 `E9 rel32` 是 5 字节 */
#define SS_ATTACHGUARD_JMP_LEN 5
#define SS_ATTACHGUARD_PATCH_LEN 8

/*
 * block 档拒绝时返回给 attach 侧的错误码。
 *
 * Agent_OnAttach 的返回值是 jint：0 = 成功，非 0 = 失败。这里用 JNI_ERR(-1)（JDK 的
 * InstrumentationImpl 会抛 AgentLoadException/AgentInitializationException，attach 侧
 * 拿到的是真实失败而不是假成功）。日志里另有 attachguard.blocked 作为可辨识证据。
 * 绝不返回 0，也绝不"抛异常/崩进程/静默放行"。
 */
#define SS_ATTACHGUARD_DENY_RC JNI_ERR

typedef struct ss_attachguard_state {
    int mode;                              /* 当前生效档位（audit 可能是 block 的待提升态） */
    int requested_mode;                    /* 命令行/选项请求的档位（block 待就绪时仍记 block） */
    int arm_attempted;                     /* 1 = 已经尝试过武装（重复 attach 不再装） */
    int hook_created;                      /* MH_CreateHook 成功 */
    int patched;                           /* 我方补丁已原子写入 */
    int relay_owned;                       /* relay 是 VirtualAlloc 出来的（需要 VirtualFree） */
    int panic;                             /* 1 = panic 开关命中（不拦截；已装 hook 也不再 deny） */
    int trust_available;                   /* 1 = attachguard.trust= TSV 读入成功且非空 */
    int trust_entries;                     /* 实际读入的 TSV 条目数 */
    int ready_pending;                     /* 1 = 已按 audit 装 hook，等就绪文件提升为 block */
    int ready_tightened;                   /* 1 = ready-pending 窗口内才拒绝外部 attach（audit/log 档必须为 0） */
    int policy_override;                   /* 1 = 运行期 policy 已接管档位（就绪线程不得再私自提升 block） */
    int peak_block;                        /* 1 = 本进程曾达到 block（退出/降级后峰值仍可见） */
    int state_exited;                      /* 1 = 本次写入是退出清理末态（不是运行期） */
    unsigned long long ready_window_started_tick; /* ready-pending 窗口起点（GetTickCount64） */
    unsigned long long ready_waited_ms;    /* ready-pending 已经过的毫秒数 */
    unsigned long long process_start_ms;   /* 本进程启动时刻（epoch ms；就绪文件 skew 判据） */
    void *target;                          /* instrument.dll!Agent_OnAttach */
    void *trampoline;                      /* MH_CreateHook 给的 original（trampoline 入口） */
    void *relay;                           /* 实际写进 E9 的目的地址（detour 或近跳板） */
    unsigned char original8[SS_ATTACHGUARD_PATCH_LEN];
    unsigned char patched8[SS_ATTACHGUARD_PATCH_LEN];
    char module_source[24];                /* getmodule | loadlibrary | none */
    char mode_source[24];                  /* policy | option | default | commandline（档位来源） */
    char trust_file[SS_MAX_PATH];          /* attachguard.trust= 的原始值（日志/状态用） */
    char ready_file[SS_MAX_PATH];          /* 实际使用的就绪文件路径（日志用） */
    unsigned long wait_elapsed_ms;
    char key[SS_ATTACHGUARD_KEY_LEN];      /* 本进程的期望 sskey（可能为空） */
    char unavailable[SS_ATTACHGUARD_REASON_LEN]; /* 未武装/降级原因（ok 时为空） */
    int getproc_attempted;                 /* 1 = 已尝试安装 native Agent_OnAttach 解析覆盖 */
    int getproc_installed;                 /* 1 = GetProcAddress hook 已装上 */
    ss_hook_site getproc_site;             /* GetProcAddress hook 状态（ss_hook.c 内） */
} ss_attachguard_state;

static ss_attachguard_state s_attachguard;
static int s_attachguard_armed;
static char s_attachguard_status_default[SS_MAX_PATH];
/* arm 之前 policy.loaded 送来的有效档位；只在 options 未显式给 attachguard= 时采用。 */
static char s_attachguard_policy_value[16];
static int s_attachguard_policy_valid;

/*
 * trust TSV 的路径表（只按路径匹配，不算 SHA）。
 *
 * 为什么 native 不算 SHA：hook 在 attach 现场执行，读 jar/算哈希会让 attach 变慢，甚至
 * 在 JVM 线程状态敏感的时点卡住。SHA 复核由 Java 侧异步做，只告警、不回滚放行决定。
 * 因此**native 的路径匹配是"防误伤"，不是"防伪造"**：复制一个同名 jar 到同一路径即可命中。
 * 这与设计 §6.1 "sskey 不是安全边界" 是同一类声明。
 */
static char s_attachguard_trust_paths[SS_ATTACHGUARD_TRUST_MAX][SS_MAX_PATH];


/* ---- 小工具 -------------------------------------------------------------- */

static const char *ss_attachguard_mode_name_of(int mode)
{
    switch (mode) {
    case SS_ATTACHGUARD_OFF:   return "off";
    case SS_ATTACHGUARD_AUDIT: return "audit";
    case SS_ATTACHGUARD_LOG:   return "log";
    case SS_ATTACHGUARD_BLOCK: return "block";
    default:                   return "unknown";
    }
}

const char *ss_attachguard_mode_name(void)
{
    return ss_attachguard_mode_name_of(s_attachguard.mode);
}

const char *ss_attachguard_mode_name_for(int mode)
{
    return ss_attachguard_mode_name_of(mode);
}

int ss_attachguard_armed(void)
{
    return s_attachguard_armed;
}

/* 解析 off|audit|log|block（大小写不敏感）；成功返回 1 并写 *out，失败返回 0。 */
static int ss_attachguard_parse_mode_str(const char *raw, int *out)
{
    char clean[24];
    size_t i = 0;

    if (raw == NULL || out == NULL) {
        return 0;
    }
    while (*raw == ' ' || *raw == '\t' || *raw == '\r' || *raw == '\n') {
        raw++;
    }
    while (i + 1u < sizeof(clean) && raw[i] != '\0' && raw[i] != ' ' && raw[i] != '\t'
           && raw[i] != '\r' && raw[i] != '\n') {
        clean[i] = raw[i];
        i++;
    }
    clean[i] = '\0';
    if (ss_strcasecmp_ascii(clean, "off") == 0 || ss_strcasecmp_ascii(clean, "0") == 0
        || ss_strcasecmp_ascii(clean, "false") == 0 || ss_strcasecmp_ascii(clean, "panic") == 0) {
        *out = SS_ATTACHGUARD_OFF;
        return 1;
    }
    if (ss_strcasecmp_ascii(clean, "audit") == 0 || ss_strcasecmp_ascii(clean, "record") == 0) {
        *out = SS_ATTACHGUARD_AUDIT;
        return 1;
    }
    if (ss_strcasecmp_ascii(clean, "log") == 0) {
        *out = SS_ATTACHGUARD_LOG;
        return 1;
    }
    if (ss_strcasecmp_ascii(clean, "block") == 0) {
        *out = SS_ATTACHGUARD_BLOCK;
        return 1;
    }
    return 0;
}

/*
 * policy.state.tsv 的 attachguard 接线（由 ss_policy.c 每次 policy.loaded 调用）。
 *
 * 规则（与验收一致）：
 *   - arm 之前只记待用值；arm 时仅当 options 未显式给 attachguard= 才采用（option 来自
 *     policy.json 时由 attachguard= 显式携带，优先级更高，避免陈旧 state 覆盖新 policy）；
 *   - 未知/空/解析失败一律按 block（绝不把“policy 失败”当 off）；
 *   - 命令行 panic（-Dstar_sword.attachguard=off）最高优先，policy 不能把它改回拦截；
 *   - 未武装（启动即 off / 自检失败）时只记录，不动态装 hook；
 *   - 运行期切到 audit/log/off 时清掉 ready-pending 的“窗口内拒绝”语义与提升路径；
 *   - 运行期切到 block 且仍处 ready-pending（尚无信任事实）时保持 audit 待提升，不贸然拒绝。
 */
void ss_attachguard_apply_policy(const char *value)
{
    int mode = SS_ATTACHGUARD_BLOCK;
    int parsed = 0;

    parsed = ss_attachguard_parse_mode_str(value, &mode);
    if (!parsed) {
        mode = SS_ATTACHGUARD_BLOCK;
    }
    if (!s_attachguard.arm_attempted) {
        ss_strlcpy(s_attachguard_policy_value, ss_attachguard_mode_name_for(mode),
                   sizeof(s_attachguard_policy_value));
        s_attachguard_policy_valid = 1;
        return;
    }
    if (!s_attachguard_armed) {
        ss_log_nolock(SS_LEVEL_INFO, "attachguard.mode.applied",
                      "source=policy value=%s armed=0 action=ignored reason=not-armed parsed=%d",
                      ss_attachguard_mode_name_for(mode), parsed);
        return;
    }
    if (s_attachguard.panic) {
        ss_log_nolock(SS_LEVEL_INFO, "attachguard.mode.applied",
                      "source=policy value=%s armed=1 action=ignored reason=commandline-panic",
                      ss_attachguard_mode_name_for(mode));
        return;
    }
    (void)InterlockedExchange((volatile LONG *)&s_attachguard.policy_override, 1L);
    if (mode == SS_ATTACHGUARD_BLOCK) {
        if (s_attachguard.ready_pending) {
            (void)InterlockedExchange((volatile LONG *)&s_attachguard.requested_mode,
                                      SS_ATTACHGUARD_BLOCK);
            (void)InterlockedExchange((volatile LONG *)&s_attachguard.ready_tightened, 1L);
            ss_strlcpy(s_attachguard.mode_source, "policy", sizeof(s_attachguard.mode_source));
            ss_log_nolock(SS_LEVEL_INFO, "attachguard.mode.applied",
                          "source=policy value=audit request=block reason=ready-pending armed=1");
            (void)ss_attachguard_write_status();
            return;
        }
        (void)InterlockedExchange((volatile LONG *)&s_attachguard.mode, SS_ATTACHGUARD_BLOCK);
        (void)InterlockedExchange((volatile LONG *)&s_attachguard.requested_mode,
                                  SS_ATTACHGUARD_BLOCK);
        (void)InterlockedExchange((volatile LONG *)&s_attachguard.ready_tightened, 0L);
        s_attachguard.ready_pending = 0;
        s_attachguard.peak_block = 1;
        s_attachguard.unavailable[0] = '\0';
        ss_strlcpy(s_attachguard.mode_source, "policy", sizeof(s_attachguard.mode_source));
        ss_log_nolock(SS_LEVEL_INFO, "attachguard.mode.applied",
                      "source=policy value=block request=block armed=1 reason=runtime parsed=%d",
                      parsed);
        (void)ss_attachguard_write_status();
        return;
    }
    (void)InterlockedExchange((volatile LONG *)&s_attachguard.mode, mode);
    (void)InterlockedExchange((volatile LONG *)&s_attachguard.requested_mode, mode);
    (void)InterlockedExchange((volatile LONG *)&s_attachguard.ready_tightened, 0L);
    s_attachguard.ready_pending = 0;
    s_attachguard.ready_window_started_tick = 0ULL;
    if (mode == SS_ATTACHGUARD_OFF) {
        ss_strlcpy(s_attachguard.unavailable, "policy-off", sizeof(s_attachguard.unavailable));
    } else {
        s_attachguard.unavailable[0] = '\0';
    }
    ss_strlcpy(s_attachguard.mode_source, "policy", sizeof(s_attachguard.mode_source));
    ss_log_nolock(SS_LEVEL_INFO, "attachguard.mode.applied",
                  "source=policy value=%s request=%s armed=1 reason=runtime parsed=%d",
                  ss_attachguard_mode_name_for(mode), ss_attachguard_mode_name_for(mode), parsed);
    (void)ss_attachguard_write_status();
}

/* 把 options 压成一行可解析字段：控制字符/空白/引号/反斜杠都换成 '_' */
static void ss_attachguard_options_field(char *dst, size_t cap, const char *src, int *truncated)
{
    size_t i = 0;

    if (truncated != NULL) {
        *truncated = 0;
    }
    if (dst == NULL || cap == 0) {
        return;
    }
    if (src == NULL) {
        ss_strlcpy(dst, "<null>", cap);
        return;
    }
    while (src[i] != '\0' && i + 1u < cap) {
        unsigned char c = (unsigned char)src[i];
        if (i >= (size_t)SS_ATTACHGUARD_OPTIONS_LOG_MAX) {
            if (truncated != NULL) {
                *truncated = 1;
            }
            break;
        }
        dst[i] = (c < 0x20u || c == 0x7fu || c == '"' || c == '\\' || c == ' ' || c == '\t')
                     ? '_' : (char)c;
        i++;
    }
    dst[i] = '\0';
    if (src[i] != '\0' && truncated != NULL) {
        *truncated = 1;
    }
}

/* 大小写不敏感的子串查找（只用于 ".jar=" / ".dll=" 这种 ASCII 判定） */
static int ss_attachguard_contains_ci(const char *haystack, const char *needle)
{
    size_t nlen = strlen(needle);
    size_t hlen = 0;

    if (haystack == NULL || nlen == 0) {
        return 0;
    }
    hlen = strlen(haystack);
    while (hlen >= nlen) {
        size_t i = 0;
        for (i = 0; i < nlen; i++) {
            unsigned char a = (unsigned char)haystack[i];
            unsigned char b = (unsigned char)needle[i];
            if (a >= 'A' && a <= 'Z') {
                a = (unsigned char)(a + ('a' - 'A'));
            }
            if (b >= 'A' && b <= 'Z') {
                b = (unsigned char)(b + ('a' - 'A'));
            }
            if (a != b) {
                break;
            }
        }
        if (i == nlen) {
            return 1;
        }
        haystack++;
        hlen--;
    }
    return 0;
}

/*
 * JPLIS 的 Agent_OnAttach 收到的 options 不是裸 options：
 *   Java agent jar → "<agent jar 绝对路径>=<用户 options>"（实测）
 *   native 库      → 原样 options
 * 所以解析 sskey 之前要先剥掉 "<path>=" 前缀，否则 key 永远在"值"里面找不到。
 * 判定只看第一个 '=' 之前是否像路径（含 .jar / .dll）；不像就原样返回，不乱剥。
 */
static const char *ss_attachguard_effective_options(const char *options)
{
    const char *eq = NULL;
    const char *p = NULL;

    if (options == NULL) {
        return NULL;
    }
    eq = strchr(options, '=');
    if (eq == NULL) {
        return options;
    }
    if (!ss_attachguard_contains_ci(options, ".jar")
        && !ss_attachguard_contains_ci(options, ".dll")) {
        return options;
    }
    /* 前缀里必须有路径分隔符，才算"<path>=<options>"；否则可能是 "a.jar=x" 这种普通键值 */
    for (p = options; p < eq; p++) {
        if (*p == '/' || *p == '\\' || *p == ':') {
            return eq + 1;
        }
    }
    return options;
}

/*
 * 路径规范化（与 Java 侧 TrustAnchor.pathKey / AttachGuard 的 TSV 规则同一目标）：
 *   - 必须绝对（盘符 C:/... 或 UNC //server/share/...），相对路径一律拒绝；
 *   - '\' 统一成 '/'，ASCII 大写转小写（Windows 大小写不敏感）；
 *   - 合并重复分隔符、解析 "." 与 ".."、去掉末尾分隔符（盘符根 c:/ 除外）；
 *   - 只用于**相等比较**，绝不做前缀/包含匹配（防止 our.jar.bak / 兄弟目录误命中）。
 * 返回 1 = 成功；0 = 非法/太长。
 */
static int ss_attachguard_normalize_path(const char *raw, char *out, size_t cap)
{
    char buf[SS_MAX_PATH];
    size_t n = 0;
    size_t i = 0;
    size_t start = 0;
    size_t pos = 0;
    int unc = 0;
    int drive = 0;
    int min_keep = 0;
    int seg_start[128];
    int seg_len[128];
    int count = 0;
    int j = 0;

    if (raw == NULL || out == NULL || cap < 4u) {
        return 0;
    }
    while (*raw == ' ' || *raw == '\t' || *raw == '"') {
        raw++;
    }
    n = strlen(raw);
    while (n > 0u && (raw[n - 1u] == ' ' || raw[n - 1u] == '\t' || raw[n - 1u] == '\r'
                      || raw[n - 1u] == '\n' || raw[n - 1u] == '"')) {
        n--;
    }
    if (n == 0u || n >= sizeof(buf)) {
        return 0;
    }
    for (i = 0; i < n; i++) {
        unsigned char c = (unsigned char)raw[i];
        if (c == '\\') {
            c = '/';
        } else if (c >= 'A' && c <= 'Z') {
            c = (unsigned char)(c + ('a' - 'A'));
        }
        buf[i] = (char)c;
    }
    buf[n] = '\0';

    if (buf[0] == '/' && buf[1] == '/') {
        unc = 1;
        start = 2u;
        min_keep = 2; /* UNC 至少保留 server/share 两段，.. 不能越过 */
    } else if (((buf[0] >= 'a' && buf[0] <= 'z')) && buf[1] == ':' && buf[2] == '/') {
        drive = 1;
        start = 3u;
    } else {
        return 0;
    }

    i = start;
    while (i < n) {
        size_t s = 0;
        size_t len = 0;
        while (i < n && buf[i] == '/') {
            i++;
        }
        s = i;
        while (i < n && buf[i] != '/') {
            i++;
        }
        len = i - s;
        if (len == 0u) {
            continue;
        }
        if (len == 1u && buf[s] == '.') {
            continue;
        }
        if (len == 2u && buf[s] == '.' && buf[s + 1u] == '.') {
            if (count > min_keep) {
                count--;
            }
            continue;
        }
        if (count >= (int)(sizeof(seg_len) / sizeof(seg_len[0]))) {
            return 0;
        }
        seg_start[count] = (int)s;
        seg_len[count] = (int)len;
        count++;
    }
    if (unc && count == 0) {
        return 0;
    }

    if (drive) {
        out[pos++] = buf[0];
        out[pos++] = ':';
        out[pos++] = '/';
    } else {
        out[pos++] = '/';
        out[pos++] = '/';
    }
    for (j = 0; j < count; j++) {
        if (j > 0) {
            if (pos + 1u >= cap) {
                return 0;
            }
            out[pos++] = '/';
        }
        if (pos + (size_t)seg_len[j] + 1u >= cap) {
            return 0;
        }
        memcpy(out + pos, buf + seg_start[j], (size_t)seg_len[j]);
        pos += (size_t)seg_len[j];
    }
    out[pos] = '\0';
    return 1;
}

static void ss_attachguard_trust_reset(void)
{
    int i = 0;

    s_attachguard.trust_available = 0;
    s_attachguard.trust_entries = 0;
    s_attachguard.trust_file[0] = '\0';
    for (i = 0; i < SS_ATTACHGUARD_TRUST_MAX; i++) {
        s_attachguard_trust_paths[i][0] = '\0';
    }
}

static int ss_attachguard_hex64(const char *s, size_t len)
{
    size_t i = 0;

    if (len != 64u) {
        return 0;
    }
    for (i = 0; i < len; i++) {
        char c = s[i];
        if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f')
              || (c >= 'A' && c <= 'F'))) {
            return 0;
        }
    }
    return 1;
}

/*
 * 读 Java 归一化的 trust TSV：每行 "<sha256>\t<规范化绝对路径>"。
 *
 * 严格语义（与 Java 的 readTrustCache 同源）：
 *   - 文件缺失 / 打不开 / 空 / 任意一行坏格式（无 tab、sha 不是 64 hex、路径非绝对）
 *     => trust 整体 unavailable（0 条），记 attachguard.trust.unavailable；
 *   - 只保留路径；SHA 列只做格式校验，**不参与 native 判定**；
 *   - 读完只读一次并缓存（arm 时读一次）。
 */
static int ss_attachguard_trust_load(const char *path)
{
    FILE *fp = NULL;
    char line[SS_ATTACHGUARD_TRUST_LINE_MAX];
    int count = 0;
    int line_no = 0;

    ss_attachguard_trust_reset();
    if (path == NULL || path[0] == '\0') {
        ss_log_nolock(SS_LEVEL_INFO, "attachguard.trust.unavailable",
                      "reason=option-absent action=pathMatchOff");
        return 0;
    }
    ss_strlcpy(s_attachguard.trust_file, path, sizeof(s_attachguard.trust_file));
    fp = ss_fopen_utf8(path, "rb");
    if (fp == NULL) {
        ss_log_nolock(SS_LEVEL_WARN, "attachguard.trust.unavailable",
                      "reason=open-failed file=%s action=pathMatchOff", path);
        return 0;
    }
    while (fgets(line, (int)sizeof(line), fp) != NULL) {
        char *p = line;
        char *tab = NULL;
        char *sha = NULL;
        char *raw_path = NULL;
        char normalized[SS_MAX_PATH];
        size_t len = 0;

        line_no++;
        while (*p == ' ' || *p == '\t') {
            p++;
        }
        len = strlen(p);
        while (len > 0u && (p[len - 1u] == '\n' || p[len - 1u] == '\r'
                            || p[len - 1u] == ' ' || p[len - 1u] == '\t')) {
            p[--len] = '\0';
        }
        if (len == 0u || p[0] == '#') {
            continue;
        }
        if (len + 1u >= sizeof(line)) {
            ss_log_nolock(SS_LEVEL_WARN, "attachguard.trust.unavailable",
                          "reason=line-too-long line=%d file=%s", line_no, path);
            fclose(fp);
            ss_attachguard_trust_reset();
            return 0;
        }
        tab = strchr(p, '\t');
        if (tab == NULL || tab == p || tab[1] == '\0') {
            ss_log_nolock(SS_LEVEL_WARN, "attachguard.trust.unavailable",
                          "reason=bad-format line=%d file=%s", line_no, path);
            fclose(fp);
            ss_attachguard_trust_reset();
            return 0;
        }
        *tab = '\0';
        sha = p;
        raw_path = tab + 1;
        if (!ss_attachguard_hex64(sha, strlen(sha))) {
            ss_log_nolock(SS_LEVEL_WARN, "attachguard.trust.unavailable",
                          "reason=bad-sha line=%d file=%s", line_no, path);
            fclose(fp);
            ss_attachguard_trust_reset();
            return 0;
        }
        if (!ss_attachguard_normalize_path(raw_path, normalized, sizeof(normalized))) {
            ss_log_nolock(SS_LEVEL_WARN, "attachguard.trust.unavailable",
                          "reason=bad-path line=%d file=%s", line_no, path);
            fclose(fp);
            ss_attachguard_trust_reset();
            return 0;
        }
        if (count >= SS_ATTACHGUARD_TRUST_MAX) {
            ss_log_nolock(SS_LEVEL_WARN, "attachguard.trust.unavailable",
                          "reason=too-many-entries max=%d file=%s",
                          SS_ATTACHGUARD_TRUST_MAX, path);
            fclose(fp);
            ss_attachguard_trust_reset();
            return 0;
        }
        ss_strlcpy(s_attachguard_trust_paths[count], normalized, SS_MAX_PATH);
        count++;
    }
    fclose(fp);
    if (count == 0) {
        ss_log_nolock(SS_LEVEL_INFO, "attachguard.trust.unavailable",
                      "reason=empty file=%s action=pathMatchOff", path);
        return 0;
    }
    s_attachguard.trust_available = 1;
    s_attachguard.trust_entries = count;
    g_ss.attachguard_trust_entries = count;
    ss_log_nolock(SS_LEVEL_INFO, "attachguard.trust.load",
                  "file=%s entries=%d match=path-only sha=java-async", path, count);
    return 1;
}

/*
 * 从剥壳前的 options 里取"这次加载的 jar/DLL 路径"。
 * JPLIS 给 Java agent jar 的形态是 "<绝对路径>=<用户 options>"；native 库是裸 options。
 * 只在前缀像路径（含 .jar/.dll 且有分隔符）时才剥；不猜普通键值。
 */
static int ss_attachguard_artifact_path(const char *options, char *out, size_t out_size)
{
    const char *eq = NULL;
    const char *end = NULL;
    const char *start = options;

    if (out == NULL || out_size == 0u) {
        return 0;
    }
    out[0] = '\0';
    if (options == NULL || options[0] == '\0') {
        return 0;
    }
    eq = strchr(options, '=');
    if (eq != NULL) {
        if (!ss_attachguard_contains_ci(options, ".jar")
            && !ss_attachguard_contains_ci(options, ".dll")) {
            return 0;
        }
        end = eq;
    } else {
        end = options + strlen(options);
        if (!ss_attachguard_contains_ci(options, ".jar")
            && !ss_attachguard_contains_ci(options, ".dll")) {
            return 0;
        }
    }
    while (start < end && (*start == ' ' || *start == '\t' || *start == '"')) {
        start++;
    }
    while (end > start && (end[-1] == ' ' || end[-1] == '\t' || end[-1] == '"')) {
        end--;
    }
    if (end <= start) {
        return 0;
    }
    if ((size_t)(end - start) + 1u > out_size) {
        return 0;
    }
    memcpy(out, start, (size_t)(end - start));
    out[end - start] = '\0';
    return 1;
}

/*
 * 日志字段：这次 attach 的规范化绝对路径（不含 SHA）。
 * 候选行（⑩-C 任务 1）就靠它把 attachguard.blocked 变成可直接粘贴的 trust 行；
 * 只用于日志/可发现性，**不参与任何判定**（判定仍是 ss_attachguard_is_trusted）。
 */
static const char *ss_attachguard_artifact_field(const char *options, char *out, size_t out_size)
{
    char raw[SS_MAX_PATH];
    char normalized[SS_MAX_PATH];

    if (out == NULL || out_size == 0u) {
        return "<none>";
    }
    out[0] = '\0';
    if (!ss_attachguard_artifact_path(options, raw, sizeof(raw))) {
        return "<none>";
    }
    if (!ss_attachguard_normalize_path(raw, normalized, sizeof(normalized))) {
        return "<none>";
    }
    ss_strlcpy(out, normalized, out_size);
    return out;
}

/*
 * ready-pending 窗口（block 请求但还没有任何自身信任事实）里的收紧判据：
 * 允许 Java agent 引导（我方 agent jar：文件名 star_sword_agent*.jar，或 T-1 helper 放出的
 * config/star_sword/early/agent/<sha>/star_sword_agent.jar），其余外部 attach 在窗口内直接拒绝。
 * 这样默认 block 不再因为"等就绪文件"而在启动早期对任意 attach 全放行；窗口/等待时间/原因
 * 仍由 attachguard.ready.pending / status 的 window=、waitMs=、waitedMs= 持续可见。
 */
static int ss_attachguard_is_bootstrap_agent_path(const char *path)
{
    const char *base = NULL;
    const char *slash = NULL;
    const char *back = NULL;
    size_t len = 0u;

    if (path == NULL || path[0] == '\0' || strcmp(path, "<none>") == 0) {
        return 0;
    }
    if (ss_attachguard_contains_ci(path, "/config/star_sword/early/agent/")) {
        return 1;
    }
    slash = strrchr(path, '/');
    back = strrchr(path, '\\');
    base = (slash == NULL) ? back : ((back == NULL) ? slash : (slash > back ? slash : back));
    base = (base == NULL) ? path : base + 1;
    len = strlen(base);
    if (len < 20u || len > 64u) {
        return 0;
    }
    if (len < 4u || base[len - 4u] != '.' || base[len - 3u] != 'j'
        || base[len - 2u] != 'a' || base[len - 1u] != 'r') {
        return 0;
    }
    return strncmp(base, "star_sword_agent", 16u) == 0;
}

static int ss_attachguard_trust_hit(const char *options){
    char raw_path[SS_MAX_PATH];
    char normalized[SS_MAX_PATH];
    int i = 0;

    if (!s_attachguard.trust_available) {
        return 0;
    }
    if (!ss_attachguard_artifact_path(options, raw_path, sizeof(raw_path))) {
        return 0;
    }
    if (!ss_attachguard_normalize_path(raw_path, normalized, sizeof(normalized))) {
        return 0;
    }
    for (i = 0; i < s_attachguard.trust_entries; i++) {
        if (strcmp(normalized, s_attachguard_trust_paths[i]) == 0) {
            return 1;
        }
    }
    return 0;
}

/*
 * panic：-Dstar_sword.attachguard=off/panic/false 出现在 JVM 命令行时，守卫**不拦截**。
 * 这是"一行关掉"的最后一根保险丝；在 arm 时读一次（属性本来就是启动参数）。
 * 若运行期有人改系统属性，本函数看不到——文档明确写"panic 需要重启生效"。
 */
static int ss_attachguard_commandline_panic(void)
{
    const wchar_t *cmd = GetCommandLineW();

    if (cmd == NULL) {
        return 0;
    }
    if (wcsstr(cmd, L"-Dstar_sword.attachguard=off") != NULL
        || wcsstr(cmd, L"-Dstar_sword.attachguard=panic") != NULL
        || wcsstr(cmd, L"-Dstar_sword.attachguard=false") != NULL
        || wcsstr(cmd, L"-Dstar_sword.attachguard=0") != NULL) {
        return 1;
    }
    return 0;
}


/* 从 options 里取 `sskey=<值>`（key 名大小写不敏感、允许 ss_ 前缀；值原样，大小写敏感） */
static int ss_attachguard_extract_sskey(const char *options, char *out, size_t out_size)
{
    const char *p = ss_attachguard_effective_options(options);

    if (out == NULL || out_size == 0) {
        return 0;
    }
    out[0] = '\0';
    if (p == NULL) {
        return 0;
    }
    while (*p != '\0') {
        const char *end = p;
        const char *eq = NULL;
        const char *q = NULL;
        char keybuf[SS_MAX_KEY_LEN];
        size_t keylen = 0;

        while (*end != '\0' && *end != ',' && *end != ';') {
            end++;
        }
        for (q = p; q < end; q++) {
            if (*q == '=') {
                eq = q;
                break;
            }
        }
        if (eq != NULL) {
            /* key = trim(p..eq)；去开头 '=' 两侧空白；去可选 "ss_" 前缀 */
            const char *ks = p;
            const char *ke = eq;
            while (ks < ke && (*ks == ' ' || *ks == '\t')) {
                ks++;
            }
            while (ke > ks && (ke[-1] == ' ' || ke[-1] == '\t')) {
                ke--;
            }
            keylen = (size_t)(ke - ks);
            if (keylen >= 3u && ks[0] == 's' && ks[1] == 's' && ks[2] == '_') {
                ks += 3;
                keylen -= 3u;
            }
            if (keylen >= sizeof(keybuf)) {
                /* 超长 key 不可能是 sskey：跳过这一段（不截断后比较，避免把长 key 当成命中） */
            } else {
                size_t i = 0;
                for (i = 0; i < keylen; i++) {
                    unsigned char c = (unsigned char)ks[i];
                    keybuf[i] = (char)((c >= 'A' && c <= 'Z') ? (c + ('a' - 'A')) : c);
                }
                keybuf[keylen] = '\0';
            }
            if (keylen < sizeof(keybuf) && strcmp(keybuf, "sskey") == 0) {
                const char *vs = eq + 1;
                const char *ve = end;
                size_t vlen = 0;

                while (vs < ve && (*vs == ' ' || *vs == '\t')) {
                    vs++;
                }
                while (ve > vs && (ve[-1] == ' ' || ve[-1] == '\t')) {
                    ve--;
                }
                vlen = (size_t)(ve - vs);
                if (vlen >= 2u && vs[0] == '"' && vs[vlen - 1u] == '"') {
                    vs++;
                    vlen -= 2u;
                }
                if (vlen + 1u > out_size) {
                    vlen = out_size - 1u;
                }
                memcpy(out, vs, vlen);
                out[vlen] = '\0';
                return 1;
            }
        }
        if (*end == '\0') {
            break;
        }
        p = end + 1;
    }
    return 0;
}

/* 期望 key：sskey= 优先；否则从 sskeyfile= 读第一行（去掉行尾空白） */
static void ss_attachguard_resolve_key(char *out, size_t out_size)
{
    char line[SS_ATTACHGUARD_KEY_LEN];
    FILE *fp = NULL;
    size_t n = 0;

    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';
    if (g_ss_opts.attachguard_key[0] != '\0') {
        ss_strlcpy(out, g_ss_opts.attachguard_key, out_size);
        return;
    }
    if (g_ss_opts.attachguard_key_file[0] == '\0') {
        return;
    }
    fp = ss_fopen_utf8(g_ss_opts.attachguard_key_file, "rb");
    if (fp == NULL) {
        return;
    }
    if (fgets(line, (int)sizeof(line), fp) != NULL) {
        n = strlen(line);
        while (n > 0 && (line[n - 1u] == '\n' || line[n - 1u] == '\r'
                         || line[n - 1u] == ' ' || line[n - 1u] == '\t')) {
            line[--n] = '\0';
        }
        ss_strlcpy(out, line, out_size);
    }
    fclose(fp);
}

/*
 * 唯一豁免判据：sskey 命中 **或** trust TSV 路径命中（OR 关系）。
 *
 * 注意：native 只按路径匹配 trust，不算 SHA（原因见 s_attachguard_trust_paths 注释）。
 * 空 options 永远不是自己人；没有 key 时 sskey 分支恒 false，绝不回落到"空 options 放行"。
 * `why` 只用于日志：sskey / path / none。
 */
static int ss_attachguard_is_trusted(const char *options, const char **why)
{
    char presented[SS_ATTACHGUARD_KEY_LEN];

    if (why != NULL) {
        *why = "none";
    }
    if (s_attachguard.key[0] != '\0'
        && ss_attachguard_extract_sskey(options, presented, sizeof(presented))
        && strcmp(presented, s_attachguard.key) == 0) {
        if (why != NULL) {
            *why = "sskey";
        }
        return 1;
    }
    if (ss_attachguard_trust_hit(options)) {
        if (why != NULL) {
            *why = "path";
        }
        return 1;
    }
    return 0;
}

/*
 * 武装前豁免自检。
 *
 * 用**同一套** ss_attachguard_is_trusted() 跑模拟调用（不是另写一份简化判据）：
 *   - helper 的 sskey（裸 options / mode=reclaim 形态）；
 *   - trust TSV 里前 4 条的路径（<path>= 空 options 变体 / <path>=mode=reclaim）；
 *   - 负向：空 options 必须不是自己人；外来路径不能因为前缀/包含关系命中。
 * 任何"应当豁免却没豁免" => 返回 0；调用方必须**不武装**（fail-open），
 * 并记 attachguard.selfcheck.fail reason=<vector>。
 *
 * block 档下如果既没有 key、trust 也为空，视为"没有任何自己人"——不武装，
 * 否则第一条 reclaim 就会被自己锁死（这是本任务最核心的自锁门）。
 */
static int ss_attachguard_selfcheck(char *reason, size_t reason_size)
{
    char opts[SS_MAX_PATH + 128];
    const char *why = NULL;
    int vectors = 0;
    int i = 0;
    int limit = 0;

    if (reason == NULL || reason_size == 0u) {
        return 0;
    }
    reason[0] = '\0';

    if (s_attachguard.key[0] != '\0') {
        vectors++;
        snprintf(opts, sizeof(opts), "sskey=%s", s_attachguard.key);
        if (!ss_attachguard_is_trusted(opts, &why)) {
            ss_strlcpy(reason, "helper-sskey", reason_size);
            ss_log_nolock(SS_LEVEL_ERROR, "attachguard.selfcheck.fail",
                          "vector=helper-sskey reason=not-trusted action=doNotArm");
            return 0;
        }
        vectors++;
        snprintf(opts, sizeof(opts), "mode=reclaim,sskey=%s", s_attachguard.key);
        if (!ss_attachguard_is_trusted(opts, &why)) {
            ss_strlcpy(reason, "helper-sskey-reclaim", reason_size);
            ss_log_nolock(SS_LEVEL_ERROR, "attachguard.selfcheck.fail",
                          "vector=helper-sskey-reclaim reason=not-trusted action=doNotArm");
            return 0;
        }
    }

    limit = (s_attachguard.trust_entries < 4) ? s_attachguard.trust_entries : 4;
    for (i = 0; i < limit; i++) {
        vectors++;
        snprintf(opts, sizeof(opts), "%.1023s=", s_attachguard_trust_paths[i]);
        if (!ss_attachguard_is_trusted(opts, &why)) {
            snprintf(reason, reason_size, "trust-path-empty-options[%d]", i);
            ss_log_nolock(SS_LEVEL_ERROR, "attachguard.selfcheck.fail",
                          "vector=trust-path-empty-options[%d] reason=not-trusted action=doNotArm",
                          i);
            return 0;
        }
        vectors++;
        snprintf(opts, sizeof(opts), "%.1023s=mode=reclaim", s_attachguard_trust_paths[i]);
        if (!ss_attachguard_is_trusted(opts, &why)) {
            snprintf(reason, reason_size, "trust-path-reclaim[%d]", i);
            ss_log_nolock(SS_LEVEL_ERROR, "attachguard.selfcheck.fail",
                          "vector=trust-path-reclaim[%d] reason=not-trusted action=doNotArm",
                          i);
            return 0;
        }
    }

    vectors++;
    if (ss_attachguard_is_trusted("", &why)) {
        ss_strlcpy(reason, "empty-options-false-positive", reason_size);
        ss_log_nolock(SS_LEVEL_ERROR, "attachguard.selfcheck.fail",
                      "vector=empty-options-not-trusted reason=false-positive action=doNotArm");
        return 0;
    }
    vectors++;
    if (ss_attachguard_trust_hit("C:/not-ours/foreign-agent.jar=")) {
        ss_strlcpy(reason, "foreign-path-false-positive", reason_size);
        ss_log_nolock(SS_LEVEL_ERROR, "attachguard.selfcheck.fail",
                      "vector=foreign-path-false-positive reason=path-matched action=doNotArm");
        return 0;
    }

    if (s_attachguard.mode == SS_ATTACHGUARD_BLOCK
        && s_attachguard.key[0] == '\0' && s_attachguard.trust_entries == 0) {
        ss_strlcpy(reason, "no-trusted-identity", reason_size);
        ss_log_nolock(SS_LEVEL_ERROR, "attachguard.selfcheck.fail",
                      "vector=no-trusted-identity reason=block-no-key-no-trust action=doNotArm");
        return 0;
    }

    ss_log_nolock(SS_LEVEL_INFO, "attachguard.selfcheck.ok",
                  "vectors=%d identity=%s trustEntries=%d",
                  vectors,
                  s_attachguard.key[0] != '\0'
                      ? (s_attachguard.trust_entries > 0 ? "sskey+trust" : "sskey")
                      : (s_attachguard.trust_entries > 0 ? "trust" : "none"),
                  s_attachguard.trust_entries);
    return 1;
}

/* ---- ⑩-C 任务 2：就绪文件 + 延迟武装 ------------------------------------
 *
 * 问题：启动期 -agentpath 在 Java premain 之前就跑 VMInit → ss_attachguard_arm()。
 * 此时 trust TSV / sskey / 自检都还没写，block 会因为 no-trusted-identity 直接"不武装"，
 * 生产组合"启动期 + block"不可用。
 *
 * 解法（不新增 JNI、不改 ss_attachguard_is_trusted 的判据）：
 *   1) 先按 **audit** 语义装 hook（audit 本身不需要身份）；
 *   2) 后台每 200ms 读 Java 原子写的 config/star_sword/.attachguard-ready；
 *   3) 读到 ts 不早于本进程启动 + mode=block + key/trust 自检通过 → 只把 mode 提升为
 *      block（同一个 hook，不重装、不重打补丁）；
 *   4) 超时 / mode=audit / 自检失败 / skew → **保持 audit**，记 attachguard.degraded，
 *      绝不拒绝（fail-open），也绝不静默。
 *
 * 就绪文件格式（固定三行，UTF-8）：
 *   ts=<epoch millis>
 *   key=<sskey>
 *   mode=<block|audit|log|off>
 */
typedef struct ss_attachguard_ready {
    unsigned long long ts_ms;
    int has_ts;
    int has_key;
    char key[SS_ATTACHGUARD_KEY_LEN];
    char mode[16];
} ss_attachguard_ready;

static unsigned long long ss_attachguard_process_start_ms(void)
{
    FILETIME create;
    FILETIME exit_time;
    FILETIME kernel;
    FILETIME user;
    ULARGE_INTEGER value;

    if (!GetProcessTimes(GetCurrentProcess(), &create, &exit_time, &kernel, &user)) {
        return 0ULL;
    }
    value.LowPart = create.dwLowDateTime;
    value.HighPart = create.dwHighDateTime;
    return (unsigned long long)((value.QuadPart - 116444736000000000ULL) / 10000ULL);
}

/* 十进制 u64：只接受数字；溢出/空串返回 0 */
static int ss_attachguard_parse_u64(const char *text, unsigned long long *out)
{
    unsigned long long value = 0ULL;
    int digits = 0;

    if (text == NULL || out == NULL) {
        return 0;
    }
    while (*text == ' ' || *text == '\t') {
        text++;
    }
    while (*text >= '0' && *text <= '9') {
        if (value > (18446744073709551615ULL - (unsigned long long)(*text - '0')) / 10ULL) {
            return 0;
        }
        value = value * 10ULL + (unsigned long long)(*text - '0');
        text++;
        digits++;
    }
    if (digits == 0) {
        return 0;
    }
    *out = value;
    return 1;
}

static const char *ss_attachguard_ready_path_of(void)
{
    if (g_ss_opts.attachguard_ready_path[0] != '\0') {
        return g_ss_opts.attachguard_ready_path;
    }
    return SS_ATTACHGUARD_DEFAULT_READY_PATH;
}

static int s_ready_skew_logged;
static int s_ready_bad_logged;

/*
 * 读就绪文件。返回 1 = 可用（ts 不过期）；0 = 缺失/坏/skew（调用方继续轮询或按超时降级）。
 * 缺失完全静默（启动早期每 200ms 一次，不能刷日志）；坏格式只告警一次。
 */
static int ss_attachguard_ready_read(ss_attachguard_ready *out)
{
    FILE *fp = NULL;
    char line[SS_ATTACHGUARD_READY_LINE_MAX];
    const char *path = ss_attachguard_ready_path_of();

    if (out == NULL) {
        return 0;
    }
    memset(out, 0, sizeof(*out));
    ss_strlcpy(s_attachguard.ready_file, path, sizeof(s_attachguard.ready_file));
    fp = ss_fopen_utf8(path, "rb");
    if (fp == NULL) {
        return 0;
    }
    while (fgets(line, (int)sizeof(line), fp) != NULL) {
        char *p = line;
        size_t len = strlen(p);

        while (len > 0u && (p[len - 1u] == '\n' || p[len - 1u] == '\r'
                            || p[len - 1u] == ' ' || p[len - 1u] == '\t')) {
            p[--len] = '\0';
        }
        while (*p == ' ' || *p == '\t') {
            p++;
        }
        if (len == 0u || p[0] == '#') {
            continue;
        }
        if (strncmp(p, "ts=", 3) == 0) {
            out->has_ts = ss_attachguard_parse_u64(p + 3, &out->ts_ms);
        } else if (strncmp(p, "key=", 4) == 0) {
            const char *value = p + 4;
            size_t n = strlen(value);
            if (n >= 2u && value[0] == '"' && value[n - 1u] == '"') {
                value++;
                n -= 2u;
            }
            if (n > 0u && n < sizeof(out->key)) {
                memcpy(out->key, value, n);
                out->key[n] = '\0';
                out->has_key = 1;
            }
        } else if (strncmp(p, "mode=", 5) == 0) {
            ss_strlcpy(out->mode, p + 5, sizeof(out->mode));
        }
    }
    fclose(fp);
    if (!out->has_ts || out->mode[0] == '\0') {
        if (!s_ready_bad_logged) {
            s_ready_bad_logged = 1;
            ss_log_nolock(SS_LEVEL_WARN, "attachguard.ready.bad",
                          "file=%s reason=missing-ts-or-mode action=keepAudit", path);
        }
        return 0;
    }
    if (s_attachguard.process_start_ms != 0ULL
        && out->ts_ms + 1000ULL < s_attachguard.process_start_ms) {
        if (!s_ready_skew_logged) {
            s_ready_skew_logged = 1;
            ss_log_nolock(SS_LEVEL_WARN, "attachguard.ready.skew",
                          "file=%s ts=%llu processStart=%llu action=ignoreKeepAudit",
                          path, out->ts_ms, s_attachguard.process_start_ms);
        }
        return 0;
    }
    return 1;
}

/* 选择 trust TSV：显式 option 优先；空则回落到 Java 的固定落点。 */
static const char *ss_attachguard_ready_trust_path(void)
{
    if (g_ss_opts.attachguard_trust_path[0] != '\0') {
        return g_ss_opts.attachguard_trust_path;
    }
    return SS_ATTACHGUARD_DEFAULT_TRUST_PATH;
}

/*
 * 尝试按就绪文件提升为 block。
 * 返回 1 = 已提升；0 = 还没有就绪文件（继续等）；2 = 有文件但明确不能提升（停止等待）。
 * 只在"就绪"这一刻做一次自检；自检用的是同一套 ss_attachguard_is_trusted()。
 */
static int ss_attachguard_ready_apply(void)
{
    ss_attachguard_ready ready;
    char reason[SS_ATTACHGUARD_REASON_LEN];
    int saved_mode = 0;

    /* 运行期 policy 已把档位定成 audit/log/off：就绪线程不得再把它提升回 block。 */
    if (InterlockedCompareExchange((volatile LONG *)&s_attachguard.policy_override, 0L, 0L) != 0L
        && InterlockedCompareExchange((volatile LONG *)&s_attachguard.requested_mode, 0L, 0L)
               != SS_ATTACHGUARD_BLOCK) {
        s_attachguard.ready_pending = 0;
        (void)InterlockedExchange((volatile LONG *)&s_attachguard.ready_tightened, 0L);
        return 2;
    }
    if (!ss_attachguard_ready_read(&ready)) {
        return 0;
    }
    if (strcmp(ready.mode, "block") != 0) {
        snprintf(s_attachguard.unavailable, sizeof(s_attachguard.unavailable),
                 "degraded(ready-%s)", ready.mode);
        ss_log_nolock(SS_LEVEL_WARN, "attachguard.degraded",
                      "reason=ready-%s file=%s action=keepAuditFailOpen",
                      ready.mode, s_attachguard.ready_file);
        s_attachguard.ready_pending = 0;
        (void)InterlockedExchange((volatile LONG *)&s_attachguard.ready_tightened, 0L);
        (void)ss_attachguard_write_status();
        return 2;
    }
    if (ready.has_key) {
        ss_strlcpy(s_attachguard.key, ready.key, sizeof(s_attachguard.key));
    }
    (void)ss_attachguard_trust_load(ss_attachguard_ready_trust_path());

    /* 用 block 语义重跑同一套自检（临时改 mode，失败必须还原，绝不留在 block）。 */
    saved_mode = s_attachguard.mode;
    s_attachguard.mode = SS_ATTACHGUARD_BLOCK;
    reason[0] = '\0';
    if (!ss_attachguard_selfcheck(reason, sizeof(reason))) {
        s_attachguard.mode = saved_mode;
        snprintf(s_attachguard.unavailable, sizeof(s_attachguard.unavailable),
                 "degraded(selfcheck-fail:%s)", reason);
        ss_log_nolock(SS_LEVEL_ERROR, "attachguard.degraded",
                      "reason=selfcheck-fail:%s file=%s action=keepAudit", reason,
                      s_attachguard.ready_file);
        s_attachguard.ready_pending = 0;
        (void)InterlockedExchange((volatile LONG *)&s_attachguard.ready_tightened, 0L);
        (void)ss_attachguard_write_status();
        return 2;
    }
    s_attachguard.mode = SS_ATTACHGUARD_BLOCK;
    s_attachguard.peak_block = 1;
    s_attachguard.unavailable[0] = '\0';
    s_attachguard.ready_pending = 0;
    (void)InterlockedExchange((volatile LONG *)&s_attachguard.ready_tightened, 0L);
    s_attachguard.ready_waited_ms = s_attachguard.ready_window_started_tick != 0ULL
        ? (unsigned long long)(GetTickCount64() - s_attachguard.ready_window_started_tick) : 0ULL;
    g_ss.attachguard_armed = 1;
    ss_log_nolock(SS_LEVEL_INFO, "attachguard.promoted",
                  "mode=block source=ready-file file=%s key=%s trustEntries=%d"
                  " window=pending->block tookMs=%llu",
                  s_attachguard.ready_file,
                  s_attachguard.key[0] != '\0' ? "present" : "absent",
                  s_attachguard.trust_entries,
                  s_attachguard.ready_waited_ms);
    (void)ss_attachguard_write_status();
    return 1;
}

/* 后台等待线程：只读文件 + 改 mode，不碰 hook/补丁/JVMTI；VM 退出时尽快返回。 */
static DWORD WINAPI ss_attachguard_ready_thread(LPVOID unused)
{
    unsigned long waited = 0UL;
    unsigned long budget = (unsigned long)((g_ss_opts.attachguard_ready_wait_ms < 0)
                                               ? 0 : g_ss_opts.attachguard_ready_wait_ms);

    (void)unused;
    if (budget == 0UL) {
        /* 0 = 不等：缺就绪文件立即降级（测试/显式关闭用）。 */
    }
    while (!g_ss.shutting_down && waited < budget) {
        Sleep(SS_ATTACHGUARD_READY_POLL_MS);
        if (g_ss.shutting_down) {
            return 0;
        }
        waited += SS_ATTACHGUARD_READY_POLL_MS;
        {
            int applied = ss_attachguard_ready_apply();
            if (applied == 1 || applied == 2) {
                return 0;
            }
        }
    }
    if (g_ss.shutting_down) {
        return 0;
    }
    if (s_attachguard.ready_pending) {
        s_attachguard.ready_pending = 0;
        (void)InterlockedExchange((volatile LONG *)&s_attachguard.ready_tightened, 0L);
        s_attachguard.ready_waited_ms = waited;
        ss_strlcpy(s_attachguard.unavailable, "degraded(ready-timeout)",
                   sizeof(s_attachguard.unavailable));
        ss_log_nolock(SS_LEVEL_WARN, "attachguard.degraded",
                      "reason=ready-timeout waited=%lums waitMs=%d file=%s"
                      " window=closed action=keepAuditFailOpen",
                      waited, g_ss_opts.attachguard_ready_wait_ms,
                      s_attachguard.ready_file[0] != '\0'
                                  ? s_attachguard.ready_file
                                  : SS_ATTACHGUARD_DEFAULT_READY_PATH);
        (void)ss_attachguard_write_status();
    }
    return 0;
}

/* ---- 状态文件（给 Java 侧 /starsword agent status 读） ------------------- */

static const char *ss_attachguard_status_path(void)
{
    if (g_ss_opts.attachguard_status_path[0] != '\0') {
        return g_ss_opts.attachguard_status_path;
    }
    return s_attachguard_status_default[0] != '\0' ? s_attachguard_status_default : NULL;
}

int ss_attachguard_write_status(void)
{
    const char *path = ss_attachguard_status_path();
    FILE *fp = NULL;
    int mode = s_attachguard.mode;

    if (path == NULL) {
        return -1;
    }
    fp = ss_fopen_utf8(path, "wb");
    if (fp == NULL) {
        return -1;
    }
    fprintf(fp, "mode=%s request=%s armed=%d reason=%s target=%s patch=atomic8 module=%s "
            "trust=%d trustfile=%s panic=%d selfcheck=%s ready=%s covers=%s "
            "state=%s peak=%s peakArmed=%d waitMs=%d waitedMs=%llu window=%s source=%s\n",
            ss_attachguard_mode_name_of(mode),
            ss_attachguard_mode_name_of(s_attachguard.requested_mode),
            s_attachguard_armed ? 1 : 0,
            s_attachguard.unavailable[0] != '\0' ? s_attachguard.unavailable : "ok",
            s_attachguard_armed ? SS_ATTACHGUARD_MODULE "!" SS_ATTACHGUARD_SYMBOL : "<none>",
            s_attachguard.module_source[0] != '\0' ? s_attachguard.module_source : "none",
            s_attachguard.trust_entries,
            s_attachguard.trust_file[0] != '\0' ? s_attachguard.trust_file : "<none>",
            s_attachguard.panic ? 1 : 0,
            s_attachguard_armed ? "ok" : (s_attachguard.unavailable[0] != '\0' ? "not-armed" : "unknown"),
            s_attachguard.ready_pending ? "pending" : "applied",
            s_attachguard.getproc_installed
                ? "java-agent+getprocaddr-agent-on-attach(loadAgentPath/loadAgentLibrary=covered);native-direct-call-not-covered"
                : "java-agent-only;native-loadAgentPath-not-covered",
            s_attachguard.state_exited ? "exited" : (s_attachguard.ready_pending ? "pending" : "running"),
            s_attachguard.peak_block ? "block" : ss_attachguard_mode_name_of(mode),
            s_attachguard.peak_block ? 1 : 0,
            g_ss_opts.attachguard_ready_wait_ms,
            s_attachguard.ready_waited_ms,
            s_attachguard.ready_pending ? "open" : "closed",
            s_attachguard.mode_source[0] != '\0' ? s_attachguard.mode_source : "unknown");
    fclose(fp);
    return 0;
}

/* 默认状态文件：与日志同目录的 attachguard.status（mod 未显式给路径时用） */
static void ss_attachguard_default_status_path(void)
{
    const char *log = g_ss_opts.log_path;
    const char *slash = NULL;
    const char *back = NULL;
    const char *sep = NULL;
    size_t dirlen = 0;

    s_attachguard_status_default[0] = '\0';
    if (log == NULL || log[0] == '\0') {
        return;
    }
    slash = strrchr(log, '/');
    back = strrchr(log, '\\');
    sep = (slash == NULL) ? back : ((back == NULL) ? slash : (slash > back ? slash : back));
    if (sep == NULL) {
        ss_strlcpy(s_attachguard_status_default, "attachguard.status",
                   sizeof(s_attachguard_status_default));
        return;
    }
    dirlen = (size_t)(sep - log) + 1u;
    if (dirlen >= sizeof(s_attachguard_status_default)) {
        dirlen = sizeof(s_attachguard_status_default) - 1u;
    }
    memcpy(s_attachguard_status_default, log, dirlen);
    s_attachguard_status_default[dirlen] = '\0';
    {
        size_t cur = strlen(s_attachguard_status_default);
        ss_strlcpy(s_attachguard_status_default + cur, "attachguard.status",
                   sizeof(s_attachguard_status_default) - cur);
    }
}

/* ---- 原函数调用（唯一出口） --------------------------------------------- */

static jint ss_attachguard_call_original(JavaVM *vm, char *options, void *reserved)
{
    ss_agent_on_attach_fn fn = (ss_agent_on_attach_fn)s_attachguard.trampoline;

    if (fn == NULL) {
        /* 不可达的防御分支：装了 hook 就一定有 trampoline。不是"策略拒绝"。 */
        ss_log_nolock(SS_LEVEL_ERROR, "attachguard.failOpen", "reason=noTrampoline");
        return JNI_ERR;
    }
    return fn(vm, options, reserved);
}

/* ---- native attach 覆盖：GetProcAddress(..., "Agent_OnAttach") 检测/阻止 ----
 * 现有 instrument.dll!Agent_OnAttach 只覆盖 Java agent；native loadAgentPath /
 * loadAgentLibrary 与 JNA 直接调第三方 DLL 的 Agent_OnAttach 都不经过它。
 * 这里在"解析 Agent_OnAttach 导出"的位置加一个覆盖点：
 *   - instrument.dll / 我方 DLL / trust 路径：放行（Java agent 仍由原 hook 判定）；
 *   - block 档：返回 NULL（解析失败 = 该 native agent 起不来），记 attachguard.native.blocked；
 *   - audit/log：只记 attachguard.native.detect，放行；
 *   - 不使用 Agent_OnAttach 对称解析的其它直接调用方式仍不在覆盖内（状态 covers= 写明）。
 */
typedef FARPROC(WINAPI *ss_getproc_fn)(HMODULE, LPCSTR);

static int ss_attachguard_trust_path_hit(const char *path)
{
    char normalized[SS_MAX_PATH];
    int i = 0;

    if (!s_attachguard.trust_available) {
        return 0;
    }
    if (!ss_attachguard_normalize_path(path, normalized, sizeof(normalized))) {
        return 0;
    }
    for (i = 0; i < s_attachguard.trust_entries; i++) {
        if (strcmp(normalized, s_attachguard_trust_paths[i]) == 0) {
            return 1;
        }
    }
    return 0;
}

static int ss_attachguard_hmodule_path(HMODULE mod, char *out, size_t out_size)
{
    wchar_t wpath[SS_MAX_PATH];
    DWORD n = 0;

    if (out == NULL || out_size == 0u) {
        return 0;
    }
    out[0] = '\0';
    if (mod == NULL) {
        return 0;
    }
    n = GetModuleFileNameW(mod, wpath, (DWORD)(sizeof(wpath) / sizeof(wpath[0])));
    if (n == 0 || n >= (DWORD)(sizeof(wpath) / sizeof(wpath[0]))) {
        return 0;
    }
    if (WideCharToMultiByte(CP_UTF8, 0, wpath, (int)n, out, (int)out_size, NULL, NULL) <= 0) {
        return 0;
    }
    out[out_size - 1] = '\0';
    return 1;
}

static int ss_attachguard_self_module_path(const char *path)
{
    char lower[SS_MAX_PATH];
    char self_path[SS_MAX_PATH];
    HMODULE self_mod = NULL;
    char self_lower[SS_MAX_PATH];

    if (path == NULL || path[0] == '\0') {
        return 0;
    }
    ss_strlcpy(lower, path, sizeof(lower));
    for (char *p = lower; *p != '\0'; p++) {
        if (*p >= 'A' && *p <= 'Z') {
            *p = (char)(*p + ('a' - 'A'));
        }
    }
    if (strstr(lower, "starsword_jvmti") != NULL || strstr(lower, "star_sword") != NULL) {
        return 1;
    }
    if (GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS
                               | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                           (LPCWSTR)(const void *)&ss_attachguard_arm, &self_mod)
        && ss_attachguard_hmodule_path(self_mod, self_path, sizeof(self_path))) {
        ss_strlcpy(self_lower, self_path, sizeof(self_lower));
        for (char *p = self_lower; *p != '\0'; p++) {
            if (*p >= 'A' && *p <= 'Z') {
                *p = (char)(*p + ('a' - 'A'));
            }
        }
        if (strcmp(lower, self_lower) == 0) {
            return 1;
        }
    }
    return 0;
}

static int ss_attachguard_is_instrument_module(HMODULE mod, const char *path)
{
    HMODULE inst = GetModuleHandleA(SS_ATTACHGUARD_MODULE);

    if (mod != NULL && inst != NULL && mod == inst) {
        return 1;
    }
    if (path != NULL) {
        const char *base = strrchr(path, '\\');
        const char *slash = strrchr(path, '/');
        const char *b = base;
        if (slash != NULL && (b == NULL || slash > b)) {
            b = slash;
        }
        b = (b == NULL) ? path : b + 1;
        if (ss_attachguard_contains_ci(b, "instrument.dll")) {
            return 1;
        }
    }
    return 0;
}

static FARPROC WINAPI ss_attachguard_getproc_detour(HMODULE mod, LPCSTR name)
{
    char path[SS_MAX_PATH];
    char normalized[SS_MAX_PATH];
    ss_getproc_fn original = (ss_getproc_fn)s_attachguard.getproc_site.trampoline;
    int self = 0;
    int instrument = 0;

    if (name == NULL || strcmp(name, "Agent_OnAttach") != 0) {
        return original == NULL ? NULL : original(mod, name);
    }
    path[0] = '\0';
    (void)ss_attachguard_hmodule_path(mod, path, sizeof(path));
    self = ss_attachguard_self_module_path(path);
    instrument = ss_attachguard_is_instrument_module(mod, path);
    if (!ss_attachguard_normalize_path(path, normalized, sizeof(normalized))) {
        normalized[0] = '\0';
    }
    if (self || instrument) {
        return original == NULL ? NULL : original(mod, name);
    }
    if (s_attachguard.mode == SS_ATTACHGUARD_OFF) {
        return original == NULL ? NULL : original(mod, name);
    }
    if (ss_attachguard_trust_path_hit(path)) {
        ss_log_nolock(SS_LEVEL_INFO, "attachguard.native.pass",
                      "symbol=Agent_OnAttach module=%s trust=path",
                      path[0] != '\0' ? path : "<unknown>");
        return original == NULL ? NULL : original(mod, name);
    }
    if (s_attachguard.mode == SS_ATTACHGUARD_BLOCK) {
        (void)ss_atomic_inc64(&g_ss.attachguard_blocked);
        ss_log_nolock(SS_LEVEL_WARN, "attachguard.native.blocked",
                      "symbol=Agent_OnAttach module=%s source=unknown action=returnNull rc=0",
                      path[0] != '\0' ? path : "<unknown>");
        return NULL;
    }
    ss_log_nolock(SS_LEVEL_INFO, "attachguard.native.detect",
                  "symbol=Agent_OnAttach module=%s action=audit type=%s",
                  path[0] != '\0' ? path : "<unknown>",
                  s_attachguard.mode == SS_ATTACHGUARD_LOG ? "dryrun" : "audit");
    return original == NULL ? NULL : original(mod, name);
}

/*
 * 守卫主体：审计 → 判定 → 放行/拒绝。
 *
 * 这是"可拒绝"的唯一分支点，纪律如下：
 *   - 只有 block 档、且 trusted==0，才拒绝；返回 SS_ATTACHGUARD_DENY_RC（非 0），
 *     让 attach 侧看到真实失败，绝不返回假成功；
 *   - audit/log 永远调用原函数；log 档额外记 reason=untrusted(dryrun)；
 *   - panic 命中时直接放行（不拦截），记 attachguard.panic；
 *   - 拒绝路径不抛异常、不做 JVMTI 调用、不拿锁（日志走 nolock），所以不会死锁/崩。
 */
static jint ss_attachguard_body(JavaVM *vm, char *options, void *reserved)
{
    char options_field[SS_ATTACHGUARD_OPTIONS_LOG_MAX + 16];
    char effective_field[SS_ATTACHGUARD_OPTIONS_LOG_MAX + 16];
    char path_field[SS_MAX_PATH];
    const char *effective = NULL;
    const char *why = "none";
    long long call = 0;
    int truncated = 0;
    int effective_truncated = 0;
    int trusted = 0;
    jint rc = JNI_ERR;

    /* 运行期被 policy 切到 off：已在场的 hook 只做直通，不再记录/判定/拦截。 */
    if (s_attachguard.mode == SS_ATTACHGUARD_OFF) {
        return ss_attachguard_call_original(vm, options, reserved);
    }

    (void)ss_atomic_inc64(&g_ss.attachguard_calls);
    call = g_ss.attachguard_calls;
    trusted = ss_attachguard_is_trusted(options, &why);
    if (trusted) {
        (void)ss_atomic_inc64(&g_ss.attachguard_trusted);
    } else {
        (void)ss_atomic_inc64(&g_ss.attachguard_foreign);
    }
    ss_attachguard_options_field(options_field, sizeof(options_field), options, &truncated);
    effective = ss_attachguard_effective_options(options);
    ss_attachguard_options_field(effective_field, sizeof(effective_field), effective,
                                 &effective_truncated);
    /* path= 是给候选行用的"精确路径"；options= 里的分隔符会被压成 '_'，不能反推。 */
    (void)ss_attachguard_artifact_field(options, path_field, sizeof(path_field));
    ss_log_nolock(SS_LEVEL_INFO, "attachguard.audit",
                  "call=%lld trusted=%d trust=%s path=\"%s\" options=%s truncated=%d",
                  call, trusted, why, path_field, options_field, truncated);

    /* P4 F5：injectguard 独立判定（不复用 attachguard 的 trust/sskey 豁免）。
     * report 只记录放行；deny 只对已识别外来调用方拒绝；平台/未知走 fail-open。 */
    {
        const char *f5_verdict = "unknown";
        if (ss_guardhooks_on_agent_attach(options, &f5_verdict)) {
            ss_log_nolock(SS_LEVEL_WARN, "attachguard.f5deny",
                          "verdict=%s rc=%d action=denyAttach", f5_verdict,
                          (int)SS_ATTACHGUARD_DENY_RC);
            return SS_ATTACHGUARD_DENY_RC;
        }
    }

    /* panic：不拦截。理论上 arm 时已把 mode 变 off（hook 都没装），这里是第二道保险。 */
    if (s_attachguard.panic) {
        (void)ss_atomic_inc64(&g_ss.attachguard_panic);
        rc = ss_attachguard_call_original(vm, options, reserved);
        ss_log_nolock(SS_LEVEL_WARN, "attachguard.pass",
                      "rc=%d trusted=%d reason=panic", (int)rc, trusted);
        return rc;
    }

    if (trusted) {
        rc = ss_attachguard_call_original(vm, options, reserved);
        ss_log_nolock(SS_LEVEL_INFO, "attachguard.pass",
                      "rc=%d trusted=1 reason=%s", (int)rc, why);
        return rc;
    }

    if (s_attachguard.mode == SS_ATTACHGUARD_BLOCK) {
        (void)ss_atomic_inc64(&g_ss.attachguard_blocked);
        ss_log_nolock(SS_LEVEL_WARN, "attachguard.blocked",
                      "options=%s path=\"%s\" source=unknown rc=%d truncated=%d "
                      "candidate=logs/attach-rejected.jsonl",
                      effective_field, path_field, (int)SS_ATTACHGUARD_DENY_RC,
                      effective_truncated);
        return SS_ATTACHGUARD_DENY_RC;
    }

    if (s_attachguard.mode == SS_ATTACHGUARD_LOG) {
        rc = ss_attachguard_call_original(vm, options, reserved);
        ss_log_nolock(SS_LEVEL_INFO, "attachguard.pass",
                      "rc=%d trusted=0 reason=untrusted(dryrun)", (int)rc);
        return rc;
    }

    /* ready-pending 窗口：block 请求已下发但自身信任事实尚未就绪。
     * 只放行我方 Java agent 的引导 attach；其它外部 attach 立即拒绝，不再整个窗口全放行。
     * 窗口内每次判定都留日志（allow/deny + 路径 + 已等待时间），避免"看不见的 fail-open"。
     * 注意：只有 block 请求触发的待提升态（ready_tightened=1）才可能拒绝；
     * audit/log 或运行期 policy 显式改成 audit/log 时该标志为 0，必须放行。 */
    if (s_attachguard.mode == SS_ATTACHGUARD_AUDIT
        && InterlockedCompareExchange((volatile LONG *)&s_attachguard.ready_tightened, 0L, 0L)
               != 0L) {
        unsigned long long waited_now = s_attachguard.ready_window_started_tick != 0ULL
            ? (unsigned long long)(GetTickCount64() - s_attachguard.ready_window_started_tick) : 0ULL;
        if (ss_attachguard_is_bootstrap_agent_path(path_field)) {
            ss_log_nolock(SS_LEVEL_INFO, "attachguard.pending.bootstrap.allow",
                          "path=\"%s\" waitedMs=%llu waitMs=%d action=allowBootstrap",
                          path_field, waited_now, g_ss_opts.attachguard_ready_wait_ms);
            rc = ss_attachguard_call_original(vm, options, reserved);
            ss_log_nolock(SS_LEVEL_INFO, "attachguard.pass",
                          "rc=%d trusted=%d reason=bootstrap(ready-pending)", (int)rc, trusted);
            return rc;
        }
        (void)ss_atomic_inc64(&g_ss.attachguard_blocked);
        ss_log_nolock(SS_LEVEL_WARN, "attachguard.pending.blocked",
                      "options=%s path=\"%s\" source=unknown reason=ready-pending"
                      " waitedMs=%llu waitMs=%d action=deny rc=%d",
                      effective_field, path_field, waited_now,
                      g_ss_opts.attachguard_ready_wait_ms, (int)SS_ATTACHGUARD_DENY_RC);
        return SS_ATTACHGUARD_DENY_RC;
    }

    /* audit（默认）：记录后无条件放行。 */
    rc = ss_attachguard_call_original(vm, options, reserved);
    ss_log_nolock(SS_LEVEL_INFO, "attachguard.pass",
                  "rc=%d trusted=%d reason=untrusted(audit)", (int)rc, trusted);
    return rc;
}

/* ---- SEH 包裹（A5-3：异常绝不能穿出 hook） --------------------------------
 *
 * 目标：任何从 hook 里穿出的结构化异常都必须在这里被吞掉，并让 attach 侧看到"失败"
 * （返回 JNI_ERR），而不是把宿主 JVM 带走、也不是假成功。
 *
 * MSVC：__try/__except。
 * MinGW：只提供 __try1/__except1 两个宏；两个坑必须一起绕：
 *   1) __except1 的展开里用的是 `asm` 关键字（-std=c11 下不可见）→ 在**使用点之前**
 *      `#define asm __asm__`（同一翻译单元只允许一处 __try1，所以宏也只开一次）；
 *   2) 该宏没有"跳到 except 之后"的能力——正常完成会直接**掉进** except 块。
 *      因此用 ok 标志区分：只有 try 体正常走到最后才置 1，异常路径落地时 ok 还是 0。
 *      例外：如果 try 体最后去 goto 出去，gcc 会把 __except1 的 asm 判为不可达而删掉
 *      （链接期 .l_endw undefined），所以这里**不允许**在 try 体里用 goto/return 跳出。
 * 函数必须 noinline,noclone（否则 gcc 复制函数体后 .seh_handler 的标签会重名/丢失），
 * 且 MinGW 下必须 optimize("O0")：-O2 会把 SEH 元数据优化掉（实测崩溃）。
 * 同一翻译单元只允许一次 __try1/__except1。
 */
#if defined(_MSC_VER)

#define SS_ATTACHGUARD_GUARD_BEGIN \
    __try {
#define SS_ATTACHGUARD_GUARD_END \
    } __except (EXCEPTION_EXECUTE_HANDLER) { }

#elif defined(__MINGW32__) || defined(__MINGW64__)

/* 非 static + used：.rva 直接按名字引用过滤器，static 会被优化掉 */
__attribute__((used)) LONG __cdecl ss_attachguard_seh_filter(PEXCEPTION_POINTERS info);
__attribute__((used)) LONG __cdecl ss_attachguard_seh_filter(PEXCEPTION_POINTERS info)
{
    (void)info;
    return EXCEPTION_EXECUTE_HANDLER; /* 吞掉：hook 内的异常不让它穿出到 JVM */
}

#define asm __asm__
#define SS_ATTACHGUARD_GUARD_BEGIN \
    __try1(ss_attachguard_seh_filter) {
#define SS_ATTACHGUARD_GUARD_END \
    } __except1 { /* 正常路径也会落到这里；用 ok 标志区分 */ }

#else

#define SS_ATTACHGUARD_GUARD_BEGIN {
#define SS_ATTACHGUARD_GUARD_END }

#endif

#if defined(_MSC_VER)
__declspec(noinline)
#elif defined(__GNUC__) || defined(__clang__)
__attribute__((noinline, noclone, optimize("O0")))
#endif
static jint JNICALL ss_attachguard_detour(JavaVM *vm, char *options, void *reserved)
{
    jint rc = JNI_ERR;
    int ok = 0;

    SS_ATTACHGUARD_GUARD_BEGIN
        rc = ss_attachguard_body(vm, options, reserved);
        ok = 1;
    SS_ATTACHGUARD_GUARD_END

    if (!ok) {
        /* 异常路径：记录并让 attach 侧看到失败（绝不返回假成功） */
        ss_log_nolock(SS_LEVEL_ERROR, "attachguard.fault",
                      "action=swallow rc=%d", (int)rc);
        rc = JNI_ERR;
    }
    return rc;
}

#if defined(__MINGW32__) || defined(__MINGW64__)
#undef asm
#endif


/* ---- 目标定位 / trampoline / 补丁 --------------------------------------- */

static void *ss_attachguard_module(void)
{
    HMODULE mod = NULL;
    unsigned long elapsed = 0;
    const unsigned long step = 50;
    unsigned long budget = (unsigned long)((g_ss_opts.attachguard_wait_ms < 0)
                                               ? 0 : g_ss_opts.attachguard_wait_ms);

    s_attachguard.wait_elapsed_ms = 0;
    mod = GetModuleHandleA(SS_ATTACHGUARD_MODULE);
    if (mod != NULL) {
        ss_strlcpy(s_attachguard.module_source, "getmodule", sizeof(s_attachguard.module_source));
        return (void *)mod;
    }

    /* 不在就等，但**绝不死等**：预算用尽就放弃（fail-open） */
    if (budget > 0) {
        while (elapsed < budget) {
            Sleep(step);
            elapsed += step;
            mod = GetModuleHandleA(SS_ATTACHGUARD_MODULE);
            if (mod != NULL) {
                break;
            }
        }
    }
    s_attachguard.wait_elapsed_ms = elapsed;
    if (mod == NULL) {
        ss_log_nolock(SS_LEVEL_WARN, "attachguard.wait",
                      "reason=module-not-loaded elapsed=%lums timeout=%lums",
                      elapsed, budget);
        /* 显式 LoadLibrary 一次（JVM 自己也是这么加载 JPLIS 的）；成功/失败都记来源 */
        mod = LoadLibraryA(SS_ATTACHGUARD_MODULE);
        if (mod != NULL) {
            ss_strlcpy(s_attachguard.module_source, "loadlibrary",
                       sizeof(s_attachguard.module_source));
            ss_log_nolock(SS_LEVEL_INFO, "attachguard.module",
                          "source=loadlibrary elapsed=%lums", elapsed);
            return (void *)mod;
        }
        ss_strlcpy(s_attachguard.module_source, "none", sizeof(s_attachguard.module_source));
        return NULL;
    }
    ss_strlcpy(s_attachguard.module_source, "getmodule", sizeof(s_attachguard.module_source));
    ss_log_nolock(SS_LEVEL_INFO, "attachguard.module", "source=getmodule elapsed=%lums", elapsed);
    return (void *)mod;
}

/* 目标函数前几条指令一共占几字节（MinHook 的 nIP）；< 5 或含控制流就拒绝（patchAbove 太脆） */
static int ss_attachguard_relocate_size(const unsigned char *code, unsigned *out)
{
    unsigned pos = 0;
    int guard = 0;

    while (pos < SS_ATTACHGUARD_PATCH_LEN && guard < 8) {
        hde64s hs;
        unsigned len = 0;

        memset(&hs, 0, sizeof(hs));
        len = hde64_disasm((const void *)(code + pos), &hs);
        if (len == 0u || (hs.flags & F_ERROR) != 0u) {
            return 0;
        }
        /* jmp/call/ret 会让 MinHook 提前结束搬运，此时 patchAbove 语义不确定：拒绝 */
        if (hs.opcode == 0xE9 || hs.opcode == 0xE8 || hs.opcode == 0xC3
            || (hs.opcode == 0xFF && hs.modrm_reg == 4)) {
            return 0;
        }
        pos += len;
        guard++;
        if (pos >= SS_ATTACHGUARD_JMP_LEN) {
            *out = pos;
            return 1;
        }
    }
    return 0;
}

/* 在目标 ±2GB 内找一个 4KB 可执行页，写 `FF 25 00000000 <addr64>` 绝对跳板 */
static void *ss_attachguard_alloc_relay(void *target, void *dest)
{
    ULONG_PTR base = (ULONG_PTR)target;
    ULONG_PTR step = 0x100000ULL; /* 1 MiB */
    ULONG_PTR max_delta = 0x70000000ULL; /* 1.75 GiB，留出余量 */
    ULONG_PTR off = 0;
    void *page = NULL;
    unsigned char code[14];
    int i = 0;

    for (i = 0; i < 2; i++) {
        int up = (i == 0) ? 0 : 1;
        for (off = step; off < max_delta; off += step) {
            LPVOID hint = (LPVOID)(up ? (base + off) : (base - off));
            page = VirtualAlloc(hint, 0x1000, MEM_RESERVE | MEM_COMMIT, PAGE_EXECUTE_READWRITE);
            if (page != NULL) {
                break;
            }
        }
        if (page != NULL) {
            break;
        }
    }
    if (page == NULL) {
        return NULL;
    }
    memset(code, 0, sizeof(code));
    code[0] = 0xFF;
    code[1] = 0x25;
    memcpy(code + 6, &dest, sizeof(dest));
    memcpy(page, code, sizeof(code));
    FlushInstructionCache(GetCurrentProcess(), page, sizeof(code));
    return page;
}

/* 计算 E9 的 rel32 是否可直达；可直达返回 1 */
static int ss_attachguard_rel32_ok(void *target, void *dest, int *out_rel)
{
    INT64 delta = (INT64)((ULONG_PTR)dest - ((ULONG_PTR)target + SS_ATTACHGUARD_JMP_LEN));

    if (delta < (INT64)(-2147483647LL - 1LL) || delta > 2147483647LL) {
        return 0;
    }
    *out_rel = (int)delta;
    return 1;
}

/* 构造 8 字节补丁：E9 rel32 + 原字节[5..8)（保留，绝不改写目标函数的第 6~8 字节） */
static int ss_attachguard_build_patch(void *target, void *dest)
{
    int rel = 0;

    memcpy(s_attachguard.original8, target, SS_ATTACHGUARD_PATCH_LEN);
    memcpy(s_attachguard.patched8, s_attachguard.original8, SS_ATTACHGUARD_PATCH_LEN);
    if (!ss_attachguard_rel32_ok(target, dest, &rel)) {
        return 0;
    }
    s_attachguard.patched8[0] = 0xE9;
    memcpy(s_attachguard.patched8 + 1, &rel, 4);
    return 1;
}

/* 原子写补丁：8 字节对齐 → InterlockedExchange64；否则拒绝（半写指令 = 立即崩）
 *
 * 为什么是"整 8 字节一次交换"：目标函数前 5 字节要换成 E9 rel32，其余 3 字节保持原值。
 * 若分两次写（先 4 字节再 1 字节），中间窗口里别的线程可能取到半条指令 → 立即崩。
 * 把 [0,8) 组成一个 64 位值、用 InterlockedExchange64 一次落下，别的核要么看到旧指令、
 * 要么看到新指令。要求目标地址 8 字节对齐（页边界在 4096 对齐处，所以 8 字节不会跨页）。
 */
static int ss_attachguard_write_patch(void)
{
    DWORD old_protect = 0;
    ULONG_PTR target = (ULONG_PTR)s_attachguard.target;
    LONG64 value = 0;

    if ((target & 7u) != 0u) {
        ss_strlcpy(s_attachguard.unavailable, "target-not-8byte-aligned",
                   sizeof(s_attachguard.unavailable));
        return 0;
    }
    if (!VirtualProtect((LPVOID)target, SS_ATTACHGUARD_PATCH_LEN,
                        PAGE_EXECUTE_READWRITE, &old_protect)) {
        ss_strlcpy(s_attachguard.unavailable, "virtualprotect-failed",
                   sizeof(s_attachguard.unavailable));
        return 0;
    }
    memcpy(&value, s_attachguard.patched8, sizeof(value));
    (void)InterlockedExchange64((volatile LONG64 *)target, value);
    FlushInstructionCache(GetCurrentProcess(), s_attachguard.target,
                          SS_ATTACHGUARD_PATCH_LEN);
    (void)VirtualProtect((LPVOID)target, SS_ATTACHGUARD_PATCH_LEN, old_protect, &old_protect);
    s_attachguard.patched = 1;
    return 1;
}

/* 还原：同样一次 8 字节原子写回（不释放 trampoline，避免 in-flight 调用悬空） */
static void ss_attachguard_restore_patch(void)
{
    DWORD old_protect = 0;
    ULONG_PTR target = (ULONG_PTR)s_attachguard.target;
    LONG64 value = 0;

    if (!s_attachguard.patched || target == 0u) {
        return;
    }
    if (!VirtualProtect((LPVOID)target, SS_ATTACHGUARD_PATCH_LEN,
                        PAGE_EXECUTE_READWRITE, &old_protect)) {
        return;
    }
    memcpy(&value, s_attachguard.original8, sizeof(value));
    (void)InterlockedExchange64((volatile LONG64 *)target, value);
    FlushInstructionCache(GetCurrentProcess(), s_attachguard.target,
                          SS_ATTACHGUARD_PATCH_LEN);
    (void)VirtualProtect((LPVOID)target, SS_ATTACHGUARD_PATCH_LEN, old_protect, &old_protect);
    s_attachguard.patched = 0;
}

/* ---- 武装 / 摘除 -------------------------------------------------------- */

static void ss_attachguard_fail(const char *reason)
{
    ss_strlcpy(s_attachguard.unavailable, reason, sizeof(s_attachguard.unavailable));
    ss_log_nolock(SS_LEVEL_WARN, "attachguard.unavailable",
                  "reason=%s action=failOpen", reason);
    (void)ss_attachguard_write_status();
}

int ss_attachguard_arm(void)
{
    void *module = NULL;
    void *target = NULL;
    void *trampoline = NULL;
    unsigned relocate = 0;
    MH_STATUS mh = MH_OK;
    int rel = 0;

    if (s_attachguard.arm_attempted) {
        if (s_attachguard_armed) {
            g_ss.attachguard_armed = 1;
        }
        ss_log_nolock(SS_LEVEL_DEBUG, "attachguard.arm.skip", "reason=alreadyAttempted armed=%d",
                      s_attachguard_armed ? 1 : 0);
        return s_attachguard_armed;
    }
    /* 档位来源：显式 option（EntryEarlyAttach / StartupArgs 从 policy.json 带入）>
     * arm 前已加载的 policy 有效值（options 未给 attachguard= 时）> 代码默认 block。 */
    s_attachguard.mode = g_ss_opts.attachguard;
    if (g_ss_opts.attachguard_explicit) {
        ss_strlcpy(s_attachguard.mode_source,
                   g_ss_opts.attachguard_source[0] != '\0' ? g_ss_opts.attachguard_source
                                                          : "option",
                   sizeof(s_attachguard.mode_source));
    } else if (s_attachguard_policy_valid) {
        int policy_mode = SS_ATTACHGUARD_BLOCK;
        if (!ss_attachguard_parse_mode_str(s_attachguard_policy_value, &policy_mode)) {
            policy_mode = SS_ATTACHGUARD_BLOCK;
        }
        s_attachguard.mode = policy_mode;
        ss_strlcpy(s_attachguard.mode_source, "policy", sizeof(s_attachguard.mode_source));
    } else {
        ss_strlcpy(s_attachguard.mode_source,
                   g_ss_opts.attachguard_source[0] != '\0' ? g_ss_opts.attachguard_source
                                                          : "default",
                   sizeof(s_attachguard.mode_source));
    }
    s_attachguard.arm_attempted = 1;
    ss_attachguard_default_status_path();
    s_attachguard.key[0] = '\0';
    ss_attachguard_resolve_key(s_attachguard.key, sizeof(s_attachguard.key));
    s_attachguard.panic = 0;
    s_attachguard.process_start_ms = ss_attachguard_process_start_ms();
    s_attachguard.requested_mode = s_attachguard.mode;
    s_attachguard.ready_pending = 0;
    s_attachguard.ready_tightened = 0;
    s_attachguard.policy_override = 0;
    s_attachguard.peak_block = 0;
    s_attachguard.state_exited = 0;
    s_attachguard.ready_window_started_tick = 0ULL;
    s_attachguard.ready_waited_ms = 0ULL;
    memset(&s_attachguard.ready_file, 0, sizeof(s_attachguard.ready_file));

    /* panic 第一优先：-Dstar_sword.attachguard=off 在命令行里 = 一行关掉，绝不拦截。 */
    if (s_attachguard.mode != SS_ATTACHGUARD_OFF
        && ss_attachguard_commandline_panic()) {
        s_attachguard.mode = SS_ATTACHGUARD_OFF;
        ss_strlcpy(s_attachguard.mode_source, "commandline",
                   sizeof(s_attachguard.mode_source));
        s_attachguard.panic = 1;
        g_ss.attachguard_panic = 1;
        ss_log_nolock(SS_LEVEL_WARN, "attachguard.panic",
                      "source=commandline mode=off action=noIntercept");
    }
    if (s_attachguard.mode == SS_ATTACHGUARD_OFF) {
        if (!s_attachguard.panic) {
            s_attachguard.panic = 1;
            g_ss.attachguard_panic = 1;
            ss_log_nolock(SS_LEVEL_WARN, "attachguard.panic",
                          "source=option mode=off action=noIntercept");
        }
        ss_strlcpy(s_attachguard.unavailable, "panic", sizeof(s_attachguard.unavailable));
        ss_log_nolock(SS_LEVEL_INFO, "attachguard.off", "action=noHook");
        ss_log_nolock(SS_LEVEL_INFO, "attachguard.mode.applied",
                      "source=%s value=off request=off armed=0 reason=noHook",
                      s_attachguard.mode_source[0] != '\0' ? s_attachguard.mode_source
                                                           : "unknown");
        (void)ss_attachguard_write_status();
        return 0;
    }

    /* Phase B：log/block 不再降级（默认档仍是 audit）。 */
    if (s_attachguard.mode != SS_ATTACHGUARD_AUDIT
        && s_attachguard.mode != SS_ATTACHGUARD_LOG
        && s_attachguard.mode != SS_ATTACHGUARD_BLOCK) {
        s_attachguard.mode = SS_ATTACHGUARD_AUDIT;
        ss_log_nolock(SS_LEVEL_WARN, "attachguard.mode.fallback",
                      "effective=audit reason=unknown-mode");
    }

    /* ---- ⑩-C：block 的时序门（就绪文件 + 延迟武装） -----------------------
     *
     * 启动期 -agentpath 先于 Java 的 TSV/sskey/自检；此时不能因为 no-trusted-identity
     * 就"不武装"（那会让生产组合永远没有守卫），也不能贸然 block（会误拒自己人）。
     * 顺序：
     *   1) 就绪文件已可读且 mode=block → 直接 block；
     *   2) 就绪文件还没有，但命令行已给 sskey/trust 且 block 自检通过 → 直接 block；
     *   3) 都没有 → 先 arm audit（记录不拒绝），后台等就绪文件；超时保持 audit 并降级。
     */
    int promote_pending = 0;
    int need_selfcheck = 1;
    char selfcheck_reason[SS_ATTACHGUARD_REASON_LEN];
    selfcheck_reason[0] = '\0';

    if (s_attachguard.mode == SS_ATTACHGUARD_BLOCK) {
        int ready_state = ss_attachguard_ready_apply();
        if (ready_state == 1) {
            /* 就绪文件已在 arm 前到位：key/trust 已加载，自检已用 block 语义跑过。 */
            need_selfcheck = 0;
        } else if (ready_state == 2) {
            /* 有就绪文件但明确不是 block（mode=audit）或 block 自检失败：保持 audit。 */
            s_attachguard.mode = SS_ATTACHGUARD_AUDIT;
            (void)ss_attachguard_trust_load(g_ss_opts.attachguard_trust_path);
        } else {
            /* 还没有就绪文件：先把命令行的 sskey/trust 当作"现在就够"的唯一依据。 */
            (void)ss_attachguard_trust_load(g_ss_opts.attachguard_trust_path);
            if (s_attachguard.key[0] == '\0' && s_attachguard.trust_entries == 0) {
                /* 明确"现在还没有任何自己人"：不跑 block 自检（否则会打一条误导性的
                 * selfcheck.fail/doNotArm），直接进入 audit 待提升态。 */
                s_attachguard.mode = SS_ATTACHGUARD_AUDIT;
                promote_pending = 1;
                ss_strlcpy(s_attachguard.unavailable, "degraded(ready-pending)",
                           sizeof(s_attachguard.unavailable));
                s_attachguard.ready_window_started_tick = GetTickCount64();
                s_attachguard.ready_waited_ms = 0ULL;
                ss_log_nolock(SS_LEVEL_INFO, "attachguard.ready.pending",
                              "file=%s waitMs=%d reason=no-trusted-identity-yet"
                              " action=armAuditThenWait window=open policy=pending-tightened"
                              " (external-attach=deny, bootstrap-agent=allow)",
                              ss_attachguard_ready_path_of(),
                              g_ss_opts.attachguard_ready_wait_ms);
            } else if (ss_attachguard_selfcheck(selfcheck_reason,
                                                sizeof(selfcheck_reason))) {
                need_selfcheck = 0; /* 命令行身份已足够：直接 block，与前行为一致 */
            } else {
                g_ss.attachguard_selfcheck_fail = 1;
                snprintf(s_attachguard.unavailable, sizeof(s_attachguard.unavailable),
                         "selfcheck-fail:%s", selfcheck_reason);
                ss_log_nolock(SS_LEVEL_ERROR, "attachguard.unavailable",
                              "reason=%s action=doNotArm", s_attachguard.unavailable);
                (void)ss_attachguard_write_status();
                return 0;
            }
        }
    } else {
        (void)ss_attachguard_trust_load(g_ss_opts.attachguard_trust_path);
    }

    /* 武装前豁免自检（audit 待提升态也跑一遍）：
     * 不通过 = 不武装（fail-open），并写状态让用户看见原因。 */
    if (need_selfcheck) {
        if (!ss_attachguard_selfcheck(selfcheck_reason, sizeof(selfcheck_reason))) {
            g_ss.attachguard_selfcheck_fail = 1;
            snprintf(s_attachguard.unavailable, sizeof(s_attachguard.unavailable),
                     "selfcheck-fail:%s", selfcheck_reason);
            ss_log_nolock(SS_LEVEL_ERROR, "attachguard.unavailable",
                          "reason=%s action=doNotArm",
                          s_attachguard.unavailable);
            (void)ss_attachguard_write_status();
            return 0;
        }
    }

    ss_log_nolock(SS_LEVEL_INFO, "attachguard.init",
                  "mode=%s request=%s key=%s trustEntries=%d waitMs=%d ready=%s",
                  ss_attachguard_mode_name_of(s_attachguard.mode),
                  ss_attachguard_mode_name_of(s_attachguard.requested_mode),
                  s_attachguard.key[0] != '\0' ? "present" : "absent",
                  s_attachguard.trust_entries,
                  g_ss_opts.attachguard_wait_ms,
                  ss_attachguard_ready_path_of());

    module = ss_attachguard_module();
    if (module == NULL) {
        ss_attachguard_fail("module-not-loaded");
        return 0;
    }
    target = (void *)GetProcAddress((HMODULE)module, SS_ATTACHGUARD_SYMBOL);
    if (target == NULL) {
        ss_attachguard_fail("symbol-not-found");
        return 0;
    }
    s_attachguard.target = target;

    if (!ss_attachguard_relocate_size((const unsigned char *)target, &relocate)) {
        ss_attachguard_fail("prologue-unsupported");
        return 0;
    }

    mh = MH_Initialize();
    if (mh != MH_OK && mh != MH_ERROR_ALREADY_INITIALIZED) {
        ss_attachguard_fail("mh-initialize-failed");
        return 0;
    }
    mh = MH_CreateHook(target, (LPVOID)ss_attachguard_detour, &trampoline);
    if (mh != MH_OK || trampoline == NULL) {
        ss_attachguard_fail(mh == MH_ERROR_ALREADY_CREATED ? "already-hooked" : "mh-create-hook-failed");
        return 0;
    }
    s_attachguard.hook_created = 1;
    s_attachguard.trampoline = trampoline;

    /* 目的地址：detour 在 ±2GB 内就直达，否则在附近分配一个绝对跳板 */
    if (ss_attachguard_rel32_ok(target, (void *)ss_attachguard_detour, &rel)) {
        s_attachguard.relay = (void *)ss_attachguard_detour;
        s_attachguard.relay_owned = 0;
    } else {
        s_attachguard.relay = ss_attachguard_alloc_relay(target, (void *)ss_attachguard_detour);
        s_attachguard.relay_owned = (s_attachguard.relay != NULL) ? 1 : 0;
        if (s_attachguard.relay == NULL) {
            ss_attachguard_fail("relay-alloc-failed");
            return 0;
        }
    }
    if (!ss_attachguard_build_patch(target, s_attachguard.relay)) {
        ss_attachguard_fail("jump-out-of-range");
        return 0;
    }
    if (!ss_attachguard_write_patch()) {
        ss_attachguard_fail(s_attachguard.unavailable[0] != '\0' ? s_attachguard.unavailable
                                                                 : "patch-write-failed");
        return 0;
    }

    s_attachguard.ready_pending = promote_pending;
    (void)InterlockedExchange((volatile LONG *)&s_attachguard.ready_tightened,
                              promote_pending ? 1L : 0L);
    if (s_attachguard.mode == SS_ATTACHGUARD_BLOCK) {
        s_attachguard.peak_block = 1;
    }
    if (!promote_pending && s_attachguard.mode != SS_ATTACHGUARD_AUDIT) {
        /* 正常 audit/log/直接 block：没有降级原因。audit 待提升/ready-audit 保留原因。 */
        s_attachguard.unavailable[0] = '\0';
    }
    s_attachguard_armed = 1;
    g_ss.attachguard_armed = 1;
    /* native agent 覆盖点：解析 Agent_OnAttach 导出（loadAgentPath / JNA 直接调第三方 DLL）。
     * 失败不是致命：保持 Java agent 覆盖，状态 covers= 如实写 not-covered。 */
    s_attachguard.getproc_attempted = 1;
    {
        HMODULE k32 = GetModuleHandleA("kernel32.dll");
        void *gp_target = k32 != NULL
                              ? ss_hook_resolve_entry((void *)GetProcAddress(k32, "GetProcAddress"))
                              : NULL;
        if (gp_target != NULL
            && ss_hook_site_arm(&s_attachguard.getproc_site, "GetProcAddress", gp_target,
                                (void *)ss_attachguard_getproc_detour)) {
            s_attachguard.getproc_installed = 1;
            ss_log_nolock(SS_LEVEL_INFO, "attachguard.coverage",
                          "ok=1 target=kernel32.dll!GetProcAddress scope=Agent_OnAttach "
                          "excludes=instrument.dll,self,trust");
        } else {
            s_attachguard.getproc_installed = 0;
            ss_log_nolock(SS_LEVEL_WARN, "attachguard.coverage",
                          "ok=0 target=kernel32.dll!GetProcAddress reason=%s "
                          "action=failOpen keep=java-agent-only",
                          gp_target == NULL ? "target-not-found"
                                            : (s_attachguard.getproc_site.reason[0] != '\0'
                                                   ? s_attachguard.getproc_site.reason
                                                   : "install-failed"));
        }
    }
    ss_log_nolock(SS_LEVEL_INFO, "attachguard.armed",
                  "target=%s!%s mode=%s request=%s patch=%s relay=%s module=%s nIP=%u "
                  "ready=%s",
                  SS_ATTACHGUARD_MODULE, SS_ATTACHGUARD_SYMBOL,
                  ss_attachguard_mode_name_of(s_attachguard.mode),
                  ss_attachguard_mode_name_of(s_attachguard.requested_mode),
                  "atomic8",
                  s_attachguard.relay_owned ? "near" : "direct",
                  s_attachguard.module_source, relocate,
                  promote_pending ? "pending" : "applied");
    ss_log_nolock(SS_LEVEL_INFO, "attachguard.mode.applied",
                  "source=%s value=%s request=%s armed=1 reason=arm%s",
                  s_attachguard.mode_source[0] != '\0' ? s_attachguard.mode_source : "unknown",
                  ss_attachguard_mode_name_of(s_attachguard.mode),
                  ss_attachguard_mode_name_of(s_attachguard.requested_mode),
                  promote_pending ? ":ready-pending" : "");
    (void)ss_attachguard_write_status();

    if (promote_pending) {
        HANDLE thread = CreateThread(NULL, 0,
                                     (LPTHREAD_START_ROUTINE)ss_attachguard_ready_thread,
                                     NULL, 0, NULL);
        if (thread == NULL) {
            s_attachguard.ready_pending = 0;
            ss_strlcpy(s_attachguard.unavailable, "degraded(ready-thread-fail)",
                       sizeof(s_attachguard.unavailable));
            ss_log_nolock(SS_LEVEL_WARN, "attachguard.degraded",
                          "reason=ready-thread-fail action=keepAuditFailOpen");
            (void)ss_attachguard_write_status();
        } else {
            CloseHandle(thread);
        }
    }
    return 1;
}

void ss_attachguard_disarm(const char *reason)
{
    if (!s_attachguard_armed) {
        return;
    }
    ss_attachguard_restore_patch();
    if (s_attachguard.getproc_installed) {
        ss_hook_site_restore(&s_attachguard.getproc_site);
        s_attachguard.getproc_installed = 0;
        ss_log_nolock(SS_LEVEL_INFO, "attachguard.coverage.disarm",
                      "target=kernel32.dll!GetProcAddress restored=1");
    }
    s_attachguard_armed = 0;
    g_ss.attachguard_armed = 0;
    s_attachguard.ready_pending = 0;
    (void)InterlockedExchange((volatile LONG *)&s_attachguard.ready_tightened, 0L);
    s_attachguard.state_exited = 1;
    ss_log_nolock(SS_LEVEL_INFO, "attachguard.disarm",
                  "reason=%s restored=%d trampolineKept=1 state=exited peak=%s",
                  reason == NULL ? "unspecified" : reason,
                  s_attachguard.patched ? 0 : 1,
                  s_attachguard.peak_block ? "block" : ss_attachguard_mode_name_of(s_attachguard.mode));
    ss_strlcpy(s_attachguard.unavailable,
               reason == NULL ? "disarmed" : "disarmed", sizeof(s_attachguard.unavailable));
    (void)ss_attachguard_write_status();
}

/* ---- generic inline-hook site（F5：只在 ss_hook.c 里调用 MinHook） -------- */

static int ss_hook_site_build_patch(ss_hook_site *site, void *dest)
{
    int rel = 0;

    if (site == NULL || site->target == NULL || dest == NULL) {
        return 0;
    }
    memcpy(site->original8, site->target, 8);
    memcpy(site->patched8, site->original8, 8);
    if (!ss_attachguard_rel32_ok(site->target, dest, &rel)) {
        return 0;
    }
    site->patched8[0] = 0xE9;
    memcpy(site->patched8 + 1, &rel, 4);
    return 1;
}

static int ss_hook_site_write_patch(ss_hook_site *site)
{
    DWORD old_protect = 0;
    ULONG_PTR target = (ULONG_PTR)site->target;
    LONG64 value = 0;

    if ((target & 7u) != 0u) {
        ss_strlcpy(site->reason, "target-not-8byte-aligned", sizeof(site->reason));
        return 0;
    }
    if (!VirtualProtect((LPVOID)target, 8, PAGE_EXECUTE_READWRITE, &old_protect)) {
        ss_strlcpy(site->reason, "virtualprotect-failed", sizeof(site->reason));
        return 0;
    }
    memcpy(&value, site->patched8, sizeof(value));
    (void)InterlockedExchange64((volatile LONG64 *)target, value);
    FlushInstructionCache(GetCurrentProcess(), site->target, 8);
    (void)VirtualProtect((LPVOID)target, 8, old_protect, &old_protect);
    return 1;
}

int ss_hook_site_arm(ss_hook_site *site, const char *name, void *target, void *detour)
{
    unsigned relocate = 0;
    MH_STATUS mh = MH_OK;
    int rel = 0;

    if (site == NULL || target == NULL || detour == NULL) {
        return 0;
    }
    memset(site, 0, sizeof(*site));
    ss_strlcpy(site->name, name == NULL ? "hook" : name, sizeof(site->name));
    site->target = target;
    if (!ss_attachguard_relocate_size((const unsigned char *)target, &relocate)) {
        ss_strlcpy(site->reason, "prologue-unsupported", sizeof(site->reason));
        return 0;
    }
    mh = MH_Initialize();
    if (mh != MH_OK && mh != MH_ERROR_ALREADY_INITIALIZED) {
        ss_strlcpy(site->reason, "mh-initialize-failed", sizeof(site->reason));
        return 0;
    }
    mh = MH_CreateHook(target, detour, &site->trampoline);
    if (mh != MH_OK || site->trampoline == NULL) {
        ss_strlcpy(site->reason, mh == MH_ERROR_ALREADY_CREATED ? "already-hooked"
                                                                : "mh-create-hook-failed",
                   sizeof(site->reason));
        return 0;
    }
    site->hook_created = 1;
    if (ss_attachguard_rel32_ok(target, detour, &rel)) {
        site->relay = detour;
        site->relay_owned = 0;
    } else {
        site->relay = ss_attachguard_alloc_relay(target, detour);
        site->relay_owned = (site->relay != NULL) ? 1 : 0;
        if (site->relay == NULL) {
            ss_strlcpy(site->reason, "relay-alloc-failed", sizeof(site->reason));
            return 0;
        }
    }
    if (!ss_hook_site_build_patch(site, site->relay)) {
        ss_strlcpy(site->reason, "jump-out-of-range", sizeof(site->reason));
        return 0;
    }
    if (!ss_hook_site_write_patch(site)) {
        if (site->reason[0] == '\0') {
            ss_strlcpy(site->reason, "patch-write-failed", sizeof(site->reason));
        }
        return 0;
    }
    site->installed = 1;
    return 1;
}

void *ss_hook_resolve_entry(void *target)
{
    int i = 0;

    for (i = 0; i < 4 && target != NULL; i++) {
        unsigned char *p = (unsigned char *)target;
        if (p[0] == 0xE9) {
            INT32 rel = 0;
            void *next = NULL;
            memcpy(&rel, p + 1, 4);
            next = (void *)(p + 5 + rel);
            if (next == NULL || next == target) {
                break;
            }
            target = next;
            continue;
        }
        if (p[0] == 0xFF && p[1] == 0x25) {
            INT32 disp = 0;
            void *slot = NULL;
            memcpy(&disp, p + 2, 4);
            slot = *(void **)(p + 6 + disp);
            if (slot == NULL || slot == target) {
                break;
            }
            target = slot;
            continue;
        }
        if (p[0] == 0x48 && p[1] == 0xFF && p[2] == 0x25) {
            INT32 disp = 0;
            void *slot = NULL;
            memcpy(&disp, p + 3, 4);
            slot = *(void **)(p + 7 + disp);
            if (slot == NULL || slot == target) {
                break;
            }
            target = slot;
            continue;
        }
        /* 有些 kernel32 导出是“短序言 + FF25 转发”（例如 GetProcAddress:
         * 4c 8b 04 24 48 ff 25 ...）；在入口前 16 字节内找转发跳板。 */
        {
            int off = 0;
            void *next = NULL;
            for (off = 0; off + 7 <= 16; off++) {
                if (p[off] == 0x48 && p[off + 1] == 0xFF && p[off + 2] == 0x25) {
                    INT32 disp = 0;
                    memcpy(&disp, p + off + 3, 4);
                    next = *(void **)(p + off + 7 + disp);
                    break;
                }
                if (p[off] == 0xFF && p[off + 1] == 0x25) {
                    INT32 disp = 0;
                    memcpy(&disp, p + off + 2, 4);
                    next = *(void **)(p + off + 6 + disp);
                    break;
                }
            }
            if (next != NULL && next != target) {
                target = next;
                continue;
            }
        }
        break;
    }
    return target;
}

void ss_hook_site_restore(ss_hook_site *site)
{
    DWORD old_protect = 0;
    ULONG_PTR target = 0;
    LONG64 value = 0;

    if (site == NULL || !site->installed || site->target == NULL) {
        return;
    }
    target = (ULONG_PTR)site->target;
    if ((target & 7u) != 0u) {
        return;
    }
    if (!VirtualProtect((LPVOID)target, 8, PAGE_EXECUTE_READWRITE, &old_protect)) {
        return;
    }
    memcpy(&value, site->original8, sizeof(value));
    (void)InterlockedExchange64((volatile LONG64 *)target, value);
    FlushInstructionCache(GetCurrentProcess(), site->target, 8);
    (void)VirtualProtect((LPVOID)target, 8, old_protect, &old_protect);
    site->installed = 0;
}

/* ---- F1：47 槽函数表原子替换（失败回滚，保留原函数表） ------------------- */

int ss_hook_jvmtilock_install(jvmtiEnv *env, const size_t *offsets, void *const *wrappers,
                              void **orig, int count, char *reason, size_t reason_size)
{
    jvmtiInterface_1 *table = NULL;
    DWORD old_protect = 0;
    int i = 0;

    if (reason != NULL && reason_size > 0u) {
        reason[0] = '\0';
    }
    if (env == NULL || *env == NULL || offsets == NULL || wrappers == NULL || orig == NULL
        || count <= 0) {
        if (reason != NULL) {
            ss_strlcpy(reason, "no-env", reason_size);
        }
        return 0;
    }
    table = (jvmtiInterface_1 *)(void *)(*env);
    for (i = 0; i < count; i++) {
        if (offsets[i] >= sizeof(*table)) {
            if (reason != NULL) {
                ss_strlcpy(reason, "slot-offset-out-of-range", reason_size);
            }
            return 0;
        }
        orig[i] = *(void **)((unsigned char *)table + offsets[i]);
        if (orig[i] == NULL) {
            if (reason != NULL) {
                snprintf(reason, reason_size, "slot-null index=%d", i);
            }
            return 0;
        }
    }
    if (!VirtualProtect((LPVOID)table, sizeof(*table), PAGE_READWRITE, &old_protect)) {
        if (reason != NULL) {
            ss_strlcpy(reason, "virtualprotect-table-failed", reason_size);
        }
        return 0;
    }
    for (i = 0; i < count; i++) {
        void *prev = InterlockedExchangePointer(
            (PVOID volatile *)((unsigned char *)table + offsets[i]), wrappers[i]);
        if (prev != orig[i]) {
            int j = 0;
            for (j = 0; j <= i; j++) {
                (void)InterlockedExchangePointer(
                    (PVOID volatile *)((unsigned char *)table + offsets[j]), orig[j]);
            }
            (void)VirtualProtect((LPVOID)table, sizeof(*table), old_protect, &old_protect);
            if (reason != NULL) {
                snprintf(reason, reason_size, "slot-changed index=%d", i);
            }
            return 0;
        }
    }
    (void)VirtualProtect((LPVOID)table, sizeof(*table), old_protect, &old_protect);
    return 1;
}

void ss_hook_jvmtilock_restore(jvmtiEnv *env, const size_t *offsets, void *const *orig,
                               int count)
{
    jvmtiInterface_1 *table = NULL;
    DWORD old_protect = 0;
    int i = 0;

    if (env == NULL || *env == NULL || offsets == NULL || orig == NULL || count <= 0) {
        return;
    }
    table = (jvmtiInterface_1 *)(void *)(*env);
    if (!VirtualProtect((LPVOID)table, sizeof(*table), PAGE_READWRITE, &old_protect)) {
        return;
    }
    for (i = 0; i < count; i++) {
        if (offsets[i] < sizeof(*table) && orig[i] != NULL) {
            (void)InterlockedExchangePointer(
                (PVOID volatile *)((unsigned char *)table + offsets[i]), orig[i]);
        }
    }
    (void)VirtualProtect((LPVOID)table, sizeof(*table), old_protect, &old_protect);
}

#else /* !_WIN32 */

int ss_attachguard_arm(void)
{
    return 0;
}

void ss_attachguard_disarm(const char *reason)
{
    (void)reason;
}

int ss_attachguard_armed(void)
{
    return 0;
}

const char *ss_attachguard_mode_name(void)
{
    return "off";
}

int ss_attachguard_write_status(void)
{
    return -1;
}

void ss_attachguard_apply_policy(const char *value)
{
    (void)value;
}

int ss_hook_site_arm(ss_hook_site *site, const char *name, void *target, void *detour)
{
    (void)site;
    (void)name;
    (void)target;
    (void)detour;
    return 0;
}

void ss_hook_site_restore(ss_hook_site *site)
{
    (void)site;
}

void *ss_hook_resolve_entry(void *target)
{
    return target;
}

int ss_hook_jvmtilock_install(jvmtiEnv *env, const size_t *offsets, void *const *wrappers,
                              void **orig, int count, char *reason, size_t reason_size)
{
    (void)env;
    (void)offsets;
    (void)wrappers;
    (void)orig;
    (void)count;
    if (reason != NULL && reason_size > 0u) {
        ss_strlcpy(reason, "not-windows", reason_size);
    }
    return 0;
}

void ss_hook_jvmtilock_restore(jvmtiEnv *env, const size_t *offsets, void *const *orig,
                               int count)
{
    (void)env;
    (void)offsets;
    (void)orig;
    (void)count;
}

#endif /* _WIN32 */
