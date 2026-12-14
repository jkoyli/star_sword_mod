/*
 * ss_jvmti.c — JVMTI 函数表私有快照 / 只读完整性观测 / 取证开关实现
 *
 * 三条硬边界（任何改动前先读）：
 *  1) 只读快照：`memcpy` 整张 `jvmtiInterface_1` 到私有副本；**不写**全局表；
 *  2) 不做 proxy：不判断调用者、不返回 JVMTI_ERROR_NONE、不清能力、不剔栈帧；
 *  3) 对表变化只上报：周期比对差异，记一行日志，不"修复"表、不自动重建快照。
 *
 * 唯一会写全局表的地方是 `ss_jvmti_shield_test()`（snapshottest=getversion，默认关闭）：
 * 同一个函数内 VirtualProtect -> 换一个无害槽（GetVersionNumber）-> 双路验证 -> 还原 ->
 * 恢复保护；全程 SEH；任何一步失败都先还原再记 WARN。它只用于自测/取证，发布形态不得开启。
 *
 * 为什么 DisposeEnvironment / RawMonitor* 永远不能走快照：
 *  - `DisposeEnvironment` 销毁的是 env 本身；缓存一份函数表不会改变 env 的生命周期，
 *    反而会让"销毁后再调用"的路径绕过 VM 的显式检查；
 *  - `RawMonitor*` 的锁身份属于具体 env/JVM 内部状态；跨表副本调用可能进入错误的
 *    锁表项，导致本应互斥的两个线程同时进入临界区。
 *  因此本文件不提供这两个包装，所有调用点继续使用 `(*env)->...`。
 *
 * 带 out 参数的函数（GetBytecodes / GetLoadedClasses / GetVersionNumber）一律正常转发：
 * 本方案不拦截调用，也不在失败时伪造输出参数。包装只在"快照返回 NOT_AVAILABLE /
 * WRONG_PHASE"时用原 env 重试一次；重试失败就如实返回错误。
 */
#include "ss_jvmti.h"
#include "ss_log.h"
#include "ss_util.h"

#include <stdio.h>
#include <string.h>

#if defined(_WIN32)
#  if !defined(_MSC_VER)
/* MinGW 的 excpt.h 用 `asm` 拼 SEH 原语；严格 C11 下需要先给它 `__asm__`。 */
#    define asm __asm__
#  endif
#  include <windows.h>
#  if !defined(_MSC_VER)
#    include <excpt.h>
#  endif
#endif

/* 私有副本：整个 jvmtiInterface_1（156 个指针槽；JDK17 实测）。 */
static jvmtiInterface_1 s_snapshot;
static volatile int s_active = 0;

/* tablewatch 状态：最后一次"变化集合"的指纹；0 = 当前与快照一致。 */
static unsigned long long s_table_hash = 0;

/* 限频用的 fallback 计数（所有包装共享一个计数即可）。 */
static volatile long long s_fallback_count = 0;

/* 156 个槽的声明顺序名（与 JDK17 jvmti.h 的 struct jvmtiInterface_1_ 一致）。
 * 只用于日志可读性；槽数量以 sizeof 计算，名称不够时退化为 slotN。 */
static const char *const s_slot_names[] = {
    "reserved1", "SetEventNotificationMode", "GetAllModules", "GetAllThreads",
    "SuspendThread", "ResumeThread", "StopThread", "InterruptThread",
    "GetThreadInfo", "GetOwnedMonitorInfo", "GetCurrentContendedMonitor", "RunAgentThread",
    "GetTopThreadGroups", "GetThreadGroupInfo", "GetThreadGroupChildren", "GetFrameCount",
    "GetThreadState", "GetCurrentThread", "GetFrameLocation", "NotifyFramePop",
    "GetLocalObject", "GetLocalInt", "GetLocalLong", "GetLocalFloat",
    "GetLocalDouble", "SetLocalObject", "SetLocalInt", "SetLocalLong",
    "SetLocalFloat", "SetLocalDouble", "CreateRawMonitor", "DestroyRawMonitor",
    "RawMonitorEnter", "RawMonitorExit", "RawMonitorWait", "RawMonitorNotify",
    "RawMonitorNotifyAll", "SetBreakpoint", "ClearBreakpoint", "GetNamedModule",
    "SetFieldAccessWatch", "ClearFieldAccessWatch", "SetFieldModificationWatch", "ClearFieldModificationWatch",
    "IsModifiableClass", "Allocate", "Deallocate", "GetClassSignature",
    "GetClassStatus", "GetSourceFileName", "GetClassModifiers", "GetClassMethods",
    "GetClassFields", "GetImplementedInterfaces", "IsInterface", "IsArrayClass",
    "GetClassLoader", "GetObjectHashCode", "GetObjectMonitorUsage", "GetFieldName",
    "GetFieldDeclaringClass", "GetFieldModifiers", "IsFieldSynthetic", "GetMethodName",
    "GetMethodDeclaringClass", "GetMethodModifiers", "reserved67", "GetMaxLocals",
    "GetArgumentsSize", "GetLineNumberTable", "GetMethodLocation", "GetLocalVariableTable",
    "SetNativeMethodPrefix", "SetNativeMethodPrefixes", "GetBytecodes", "IsMethodNative",
    "IsMethodSynthetic", "GetLoadedClasses", "GetClassLoaderClasses", "PopFrame",
    "ForceEarlyReturnObject", "ForceEarlyReturnInt", "ForceEarlyReturnLong", "ForceEarlyReturnFloat",
    "ForceEarlyReturnDouble", "ForceEarlyReturnVoid", "RedefineClasses", "GetVersionNumber",
    "GetCapabilities", "GetSourceDebugExtension", "IsMethodObsolete", "SuspendThreadList",
    "ResumeThreadList", "AddModuleReads", "AddModuleExports", "AddModuleOpens",
    "AddModuleUses", "AddModuleProvides", "IsModifiableModule", "GetAllStackTraces",
    "GetThreadListStackTraces", "GetThreadLocalStorage", "SetThreadLocalStorage", "GetStackTrace",
    "reserved105", "GetTag", "SetTag", "ForceGarbageCollection",
    "IterateOverObjectsReachableFromObject", "IterateOverReachableObjects", "IterateOverHeap", "IterateOverInstancesOfClass",
    "reserved113", "GetObjectsWithTags", "FollowReferences", "IterateThroughHeap",
    "reserved117", "reserved118", "reserved119", "SetJNIFunctionTable",
    "GetJNIFunctionTable", "SetEventCallbacks", "GenerateEvents", "GetExtensionFunctions",
    "GetExtensionEvents", "SetExtensionEventCallback", "DisposeEnvironment", "GetErrorName",
    "GetJLocationFormat", "GetSystemProperties", "GetSystemProperty", "SetSystemProperty",
    "GetPhase", "GetCurrentThreadCpuTimerInfo", "GetCurrentThreadCpuTime", "GetThreadCpuTimerInfo",
    "GetThreadCpuTime", "GetTimerInfo", "GetTime", "GetPotentialCapabilities",
    "reserved141", "AddCapabilities", "RelinquishCapabilities", "GetAvailableProcessors",
    "GetClassVersionNumbers", "GetConstantPool", "GetEnvironmentLocalStorage", "SetEnvironmentLocalStorage",
    "AddToBootstrapClassLoaderSearch", "SetVerboseFlag", "AddToSystemClassLoaderSearch", "RetransformClasses",
    "GetOwnedMonitorStackDepthInfo", "GetObjectSize", "GetLocalInstance", "SetHeapSamplingInterval",
};

#define SS_SLOT_NAME_COUNT ((int)(sizeof(s_slot_names) / sizeof(s_slot_names[0])))

int ss_jvmti_slot_count(void)
{
    return (int)(sizeof(jvmtiInterface_1) / sizeof(void *));
}

int ss_jvmti_snapshot_active(void)
{
    return s_active ? 1 : 0;
}

void ss_jvmti_snapshot_refresh(jvmtiEnv *env)
{
    if (!s_active || env == NULL || *env == NULL) {
        return;
    }
    memcpy(&s_snapshot, *env, sizeof(s_snapshot));
    s_table_hash = 0ULL;
}

/*
 * 取快照。注意调用时机：必须在 GetEnv 成功之后、注册任何回调之前。
 * 只有那时表里的 6 个关键槽才是 JVM 的原生指针；之后再取可能已经是对手的 proxy。
 */
int ss_jvmti_snapshot_take(jvmtiEnv *env, int enabled)
{
    const char *bad_slot = NULL;
    jvmtiEnv table = NULL;

    s_active = 0;
    memset(&s_snapshot, 0, sizeof(s_snapshot));

    if (!enabled) {
        /* snapshot=off：不写任何 snapshot 日志（fail-open，旧行为不变）。 */
        return 0;
    }
    if (env == NULL || *env == NULL) {
        ss_log(SS_LEVEL_WARN, "jvmti.snapshot",
               "taken=0 reason=noEnv action=failOpen");
        return -1;
    }
    table = *env;

    memcpy(&s_snapshot, table, sizeof(s_snapshot));

    if (s_snapshot.RetransformClasses == NULL) {
        bad_slot = "RetransformClasses";
    } else if (s_snapshot.RedefineClasses == NULL) {
        bad_slot = "RedefineClasses";
    } else if (s_snapshot.GetBytecodes == NULL) {
        bad_slot = "GetBytecodes";
    } else if (s_snapshot.GetLoadedClasses == NULL) {
        bad_slot = "GetLoadedClasses";
    } else if (s_snapshot.SetEventCallbacks == NULL) {
        bad_slot = "SetEventCallbacks";
    } else if (s_snapshot.GetVersionNumber == NULL) {
        bad_slot = "GetVersionNumber";
    }
    if (bad_slot != NULL) {
        ss_log(SS_LEVEL_WARN, "jvmti.snapshot",
               "taken=0 reason=nullCriticalSlot slot=%s action=failOpen", bad_slot);
        return -1;
    }

    s_active = 1;
    ss_log(SS_LEVEL_INFO, "jvmti.snapshot",
           "taken=1 size=%u funcs=6", (unsigned)sizeof(s_snapshot));
    return 0;
}

/* 快照返回"不可用/错阶段"时用原 env 重试一次；限频记一行，避免长跑刷屏。 */
static void ss_snapshot_fallback_log(const char *func, jvmtiError err, jvmtiError retry)
{
    long long n = ss_atomic_inc64(&s_fallback_count);

    if (n <= 10 || (n % 100) == 0) {
        ss_log(SS_LEVEL_WARN, "jvmti.snapshot.fallback",
               "func=%s err=%d retry=%d count=%lld",
               func, (int)err, (int)retry, n);
    }
}

static int ss_snapshot_retryable(jvmtiError err)
{
    return (err == JVMTI_ERROR_NOT_AVAILABLE || err == JVMTI_ERROR_WRONG_PHASE) ? 1 : 0;
}

jvmtiError ss_jv_retransform(jvmtiEnv *env, jint class_count, const jclass *classes)
{
    jvmtiError err = JVMTI_ERROR_NONE;

    if (env == NULL || *env == NULL) {
        return JVMTI_ERROR_INVALID_ENVIRONMENT;
    }
    if (!s_active) {
        return (*env)->RetransformClasses(env, class_count, classes);
    }
    err = s_snapshot.RetransformClasses(env, class_count, classes);
    if (ss_snapshot_retryable(err)) {
        jvmtiError retry = (*env)->RetransformClasses(env, class_count, classes);
        ss_snapshot_fallback_log("RetransformClasses", err, retry);
        return retry;
    }
    return err;
}

jvmtiError ss_jv_redefine(jvmtiEnv *env, jint class_count, const jvmtiClassDefinition *definitions)
{
    jvmtiError err = JVMTI_ERROR_NONE;

    if (env == NULL || *env == NULL) {
        return JVMTI_ERROR_INVALID_ENVIRONMENT;
    }
    if (!s_active) {
        return (*env)->RedefineClasses(env, class_count, definitions);
    }
    err = s_snapshot.RedefineClasses(env, class_count, definitions);
    if (ss_snapshot_retryable(err)) {
        jvmtiError retry = (*env)->RedefineClasses(env, class_count, definitions);
        ss_snapshot_fallback_log("RedefineClasses", err, retry);
        return retry;
    }
    return err;
}

jvmtiError ss_jv_get_bytecodes(jvmtiEnv *env, jmethodID method,
                               jint *bytecode_count_ptr, unsigned char **bytecodes_ptr)
{
    jvmtiError err = JVMTI_ERROR_NONE;

    if (env == NULL || *env == NULL) {
        return JVMTI_ERROR_INVALID_ENVIRONMENT;
    }
    if (!s_active) {
        return (*env)->GetBytecodes(env, method, bytecode_count_ptr, bytecodes_ptr);
    }
    err = s_snapshot.GetBytecodes(env, method, bytecode_count_ptr, bytecodes_ptr);
    if (ss_snapshot_retryable(err)) {
        jvmtiError retry = (*env)->GetBytecodes(env, method, bytecode_count_ptr, bytecodes_ptr);
        ss_snapshot_fallback_log("GetBytecodes", err, retry);
        return retry;
    }
    return err;
}

jvmtiError ss_jv_get_loaded_classes(jvmtiEnv *env, jint *class_count_ptr, jclass **classes_ptr)
{
    jvmtiError err = JVMTI_ERROR_NONE;

    if (env == NULL || *env == NULL) {
        return JVMTI_ERROR_INVALID_ENVIRONMENT;
    }
    if (!s_active) {
        return (*env)->GetLoadedClasses(env, class_count_ptr, classes_ptr);
    }
    err = s_snapshot.GetLoadedClasses(env, class_count_ptr, classes_ptr);
    if (ss_snapshot_retryable(err)) {
        jvmtiError retry = (*env)->GetLoadedClasses(env, class_count_ptr, classes_ptr);
        ss_snapshot_fallback_log("GetLoadedClasses", err, retry);
        return retry;
    }
    return err;
}

jvmtiError ss_jv_set_event_callbacks(jvmtiEnv *env, const jvmtiEventCallbacks *callbacks,
                                     jint size_of_callbacks)
{
    jvmtiError err = JVMTI_ERROR_NONE;

    if (env == NULL || *env == NULL) {
        return JVMTI_ERROR_INVALID_ENVIRONMENT;
    }
    if (!s_active) {
        return (*env)->SetEventCallbacks(env, callbacks, size_of_callbacks);
    }
    err = s_snapshot.SetEventCallbacks(env, callbacks, size_of_callbacks);
    if (ss_snapshot_retryable(err)) {
        jvmtiError retry = (*env)->SetEventCallbacks(env, callbacks, size_of_callbacks);
        ss_snapshot_fallback_log("SetEventCallbacks", err, retry);
        return retry;
    }
    return err;
}

jvmtiError ss_jv_get_version(jvmtiEnv *env, jint *version_ptr)
{
    jvmtiError err = JVMTI_ERROR_NONE;

    if (env == NULL || *env == NULL) {
        return JVMTI_ERROR_INVALID_ENVIRONMENT;
    }
    if (!s_active) {
        return (*env)->GetVersionNumber(env, version_ptr);
    }
    err = s_snapshot.GetVersionNumber(env, version_ptr);
    if (ss_snapshot_retryable(err)) {
        jvmtiError retry = (*env)->GetVersionNumber(env, version_ptr);
        ss_snapshot_fallback_log("GetVersionNumber", err, retry);
        return retry;
    }
    return err;
}

/* ---- 只读完整性观测 ------------------------------------------------------ */

static void ss_table_append_slot(char *buf, size_t buf_size, size_t *used, int index)
{
    const char *name = NULL;
    char fallback[32];
    int n = 0;

    if (buf == NULL || used == NULL || *used >= buf_size) {
        return;
    }
    if (index >= 0 && index < SS_SLOT_NAME_COUNT) {
        name = s_slot_names[index];
    } else {
        snprintf(fallback, sizeof(fallback), "slot%d", index);
        name = fallback;
    }
    n = snprintf(buf + *used, buf_size - *used, "%s%s",
                 (*used > 0) ? "," : "", name);
    if (n > 0 && (size_t)n < (buf_size - *used)) {
        *used += (size_t)n;
    }
}

void ss_jvmti_tablewatch_check(jvmtiEnv *env)
{
    jvmtiInterface_1 current;
    const unsigned char *cur_bytes = NULL;
    const unsigned char *snap_bytes = NULL;
    char slots[384];
    size_t used = 0;
    unsigned long long hash = 1469598103934665603ULL;
    int slot_count = 0;
    int changed = 0;
    int i = 0;

    if (!s_active || env == NULL || *env == NULL) {
        return;
    }

    /* 先整表快照到栈上，再逐槽比对：只读，且避免边读边被改造成撕裂判断。 */
    memcpy(&current, *env, sizeof(current));
    cur_bytes = (const unsigned char *)&current;
    snap_bytes = (const unsigned char *)&s_snapshot;
    slot_count = ss_jvmti_slot_count();
    slots[0] = '\0';

    for (i = 0; i < slot_count; i++) {
        size_t off = (size_t)i * sizeof(void *);
        if (memcmp(cur_bytes + off, snap_bytes + off, sizeof(void *)) != 0) {
            changed++;
            hash ^= (unsigned long long)i;
            hash *= 1099511628211ULL;
            if (changed <= 6) {
                ss_table_append_slot(slots, sizeof(slots), &used, i);
            }
        }
    }
    if (hash == 0ULL) {
        hash = 1ULL;
    }

    if (changed > 0) {
        if (hash != s_table_hash) {
            ss_log(SS_LEVEL_WARN, "jvmti.table.changed",
                   "changed=%d slots=%s", changed, slots[0] != '\0' ? slots : "-");
            s_table_hash = hash;
        }
    } else if (s_table_hash != 0ULL) {
        s_table_hash = 0ULL;
        ss_log(SS_LEVEL_INFO, "jvmti.table.restored", "changed=0");
    }
}

/* ---- 取证开关：snapshottest=getversion（默认 none） ---------------------- */

#if defined(_WIN32)

#if defined(_MSC_VER)
#  define SS_SHIELD_NOINLINE __declspec(noinline)
#  define SS_SHIELD_TRY __try {
#  define SS_SHIELD_EXCEPT } __except (EXCEPTION_EXECUTE_HANDLER) {
#  define SS_SHIELD_END }
#else
#  define SS_SHIELD_NOINLINE __attribute__((noinline, noclone))
#  define SS_SHIELD_TRY __try1(ss_shield_seh_handler) {
#  define SS_SHIELD_EXCEPT } __except1; if (s_shield_exc != 0) {
#  define SS_SHIELD_END }
#endif

/* MinGW 的 __try1 需要一个非 static 的异常过滤器符号（.rva 直接引用它）。 */
#if !defined(_MSC_VER)
volatile int s_shield_exc = 0;

EXCEPTION_DISPOSITION ss_shield_seh_handler(struct _EXCEPTION_RECORD *record,
                                            void *frame, struct _CONTEXT *context,
                                            void *dispatcher)
{
    (void)record;
    (void)frame;
    (void)context;
    (void)dispatcher;
    s_shield_exc = 1;
    return EXCEPTION_EXECUTE_HANDLER;
}
#endif

/* 桩：只返回错误，不写 out 参数；用于证明"原 env 被锁表后不可用"。 */
static jvmtiError JNICALL ss_shield_stub_get_version(jvmtiEnv *env, jint *version_ptr)
{
    (void)env;
    (void)version_ptr;
    return JVMTI_ERROR_NOT_AVAILABLE;
}

SS_SHIELD_NOINLINE
void ss_jvmti_shield_test(jvmtiEnv *env)
{
    volatile int exc = 0;
    volatile int restored = 1;
    volatile int slot_swapped = 0;
    volatile int protect_changed = 0;
    volatile int prev_mismatch = 0;
    jvmtiInterface_1 *table = NULL;
    jvmtiError (*orig_get_version)(jvmtiEnv *, jint *) = NULL;
    jvmtiError direct_err = JVMTI_ERROR_NONE;
    jvmtiError snap_err = JVMTI_ERROR_NONE;
    jint direct_version = 0;
    jint snap_version = 0;
    DWORD old_protect = 0;
    DWORD tmp_protect = 0;
    PVOID prev_slot = NULL;
    const char *direct_label = "err";
    const char *snap_label = "err";
    int ok = 0;

    if (!s_active) {
        return;
    }
    if (strcmp(g_ss_opts.snapshottest, "getversion") != 0) {
        return;
    }
    if (env == NULL || *env == NULL) {
        ss_log(SS_LEVEL_WARN, "jvmti.shield",
               "TEST ok=0 direct=err snapshot=err reason=noEnv");
        return;
    }

    table = (jvmtiInterface_1 *)(void *)(*env);
#if !defined(_MSC_VER)
    s_shield_exc = 0;
#endif

    SS_SHIELD_TRY
        if (!VirtualProtect((LPVOID)table, sizeof(*table), PAGE_READWRITE, &old_protect)) {
            /* 连可写都没拿到：没有换槽，直接按失败上报（不需要还原）。 */
            restored = 1;
        } else {
            protect_changed = 1;
            orig_get_version = table->GetVersionNumber;
            if (orig_get_version != NULL) {
                prev_slot = InterlockedExchangePointer(
                    (PVOID volatile *)&table->GetVersionNumber,
                    (PVOID)ss_shield_stub_get_version);
                slot_swapped = 1;
                /* 双路验证：原 env 走全局表（桩，期望错误），包装走私有快照（原生，期望成功）。 */
                direct_err = (*env)->GetVersionNumber(env, &direct_version);
                snap_err = ss_jv_get_version(env, &snap_version);
                prev_slot = InterlockedExchangePointer(
                    (PVOID volatile *)&table->GetVersionNumber,
                    (PVOID)orig_get_version);
                slot_swapped = 0;
                if (prev_slot != (PVOID)ss_shield_stub_get_version) {
                    prev_mismatch = 1;
                }
                if (VirtualProtect((LPVOID)table, sizeof(*table), old_protect, &tmp_protect)) {
                    protect_changed = 0;
                }
            }
        }
    SS_SHIELD_EXCEPT
        exc = 1;
    SS_SHIELD_END

    /* 异常路径的兜底还原：先还原指针，再恢复页保护；任何一步失败都记 WARN，不 abort。 */
    if (table != NULL && slot_swapped && orig_get_version != NULL) {
        prev_slot = InterlockedExchangePointer(
            (PVOID volatile *)&table->GetVersionNumber,
            (PVOID)orig_get_version);
        slot_swapped = 0;
        if (prev_slot != (PVOID)ss_shield_stub_get_version) {
            prev_mismatch = 1;
        }
    }
    if (protect_changed) {
        if (VirtualProtect((LPVOID)table, sizeof(*table), old_protect, &tmp_protect)) {
            protect_changed = 0;
        }
    }
    restored = (slot_swapped == 0) ? 1 : 0;

    if (!restored || protect_changed) {
        ss_log(SS_LEVEL_WARN, "jvmti.shield",
               "TEST restore.fail pointer=%s protect=%s",
               restored ? "ok" : "fail", protect_changed ? "fail" : "ok");
    }
    if (prev_mismatch) {
        ss_log(SS_LEVEL_WARN, "jvmti.shield",
               "TEST restore.fail reason=unexpectedPrev");
    }

    direct_label = (direct_err == JVMTI_ERROR_NONE) ? "ok" : "err";
    snap_label = (snap_err == JVMTI_ERROR_NONE) ? "ok" : "err";
    ok = (exc == 0 && restored && !protect_changed && orig_get_version != NULL
          && direct_err == JVMTI_ERROR_NOT_AVAILABLE
          && snap_err == JVMTI_ERROR_NONE) ? 1 : 0;

    if (ok) {
        ss_log(SS_LEVEL_WARN, "jvmti.shield",
               "TEST ok=1 direct=%s snapshot=%s", direct_label, snap_label);
    } else {
        ss_log(SS_LEVEL_WARN, "jvmti.shield",
               "TEST ok=0 direct=%s snapshot=%s exc=%d restored=%d protect=%s",
               direct_label, snap_label, exc, restored,
               protect_changed ? "fail" : "ok");
    }
    (void)direct_version;
    (void)snap_version;
}

#else /* !_WIN32 */

void ss_jvmti_shield_test(jvmtiEnv *env)
{
    (void)env;
    if (s_active && strcmp(g_ss_opts.snapshottest, "getversion") == 0) {
        ss_log(SS_LEVEL_WARN, "jvmti.shield",
               "TEST ok=0 direct=err snapshot=err reason=notWindows");
    }
}

#endif /* _WIN32 */
