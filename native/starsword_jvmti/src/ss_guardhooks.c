/*
 * ss_guardhooks.c — P4 Native Hook v1：F1 JVMTI 47 槽锁 + F5 注入 API 守卫（native）
 *
 * 纪律（见 ss_guardhooks.h / docs/echoes-adopted.md）：
 *  - 只做判定 + 转发/拒绝，不改默认档位；
 *  - 不依赖 AdmissionWhitelist / pluginguard.tier / W1–W3；
 *  - 平台/未知调用 fail-open；我方 env/模块/线程豁免；
 *  - 不调用会暂停线程的 MinHook API（MH_* 只出现在 ss_hook.c）；
 *  - hook 安装失败只记录并保留原状态，不中断游戏启动。
 */
#include "ss_guardhooks.h"
#include "ss_hook.h"
#include "ss_jvmti.h"
#include "ss_log.h"
#include "ss_policy.h"
#include "ss_util.h"

#include <stdio.h>
#include <stdlib.h>
#include <string.h>

#ifndef SS_GUARD_EXPORT
#define SS_GUARD_EXPORT
#endif

#if defined(_WIN32)

#undef SS_GUARD_EXPORT
#define SS_GUARD_EXPORT __declspec(dllexport)

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

#if defined(_MSC_VER)
#include <intrin.h>
#define SS_CALLER_ADDR() ((void *)_ReturnAddress())
#else
#define SS_CALLER_ADDR() (__builtin_return_address(0))
#endif

/* NOTE: no module-static TLS (__thread / __declspec(thread)) in this file.
 * This DLL is loaded at runtime via the JVMTI attach path (LoadLibrary); the
 * PE static TLS block is not reliably available on every thread that existed
 * before the load (JIT/compiler threads etc.), and the first hooked call from
 * such a thread faults on the TLS load itself. Observed 2026-12-16:
 * 0xc0000005 at ss_inject_denied entry in a real Forge server with an
 * adversary mod. The per-thread recursion guard and self-thread flag now use
 * the Windows TLS API (allocated lazily, zero-initialised for every thread).
 */
static volatile DWORD s_tls_depth_slot = TLS_OUT_OF_INDEXES;
static volatile DWORD s_tls_self_slot = TLS_OUT_OF_INDEXES;

static void ss_tls_slot_init(volatile DWORD *slot)
{
    DWORD index;

    if (*slot != TLS_OUT_OF_INDEXES) {
        return;
    }
    index = TlsAlloc();
    if (index == TLS_OUT_OF_INDEXES) {
        return;
    }
    if (InterlockedCompareExchange((LONG volatile *)slot, (LONG)index,
                                   (LONG)TLS_OUT_OF_INDEXES) != (LONG)TLS_OUT_OF_INDEXES) {
        TlsFree(index);
    }
}

static int ss_tls_slot_get(volatile DWORD *slot)
{
    if (*slot == TLS_OUT_OF_INDEXES) {
        ss_tls_slot_init(slot);
    }
    if (*slot == TLS_OUT_OF_INDEXES) {
        return 0;
    }
    return (int)(INT_PTR)TlsGetValue(*slot);
}

static void ss_tls_slot_set(volatile DWORD *slot, int value)
{
    if (*slot == TLS_OUT_OF_INDEXES) {
        ss_tls_slot_init(slot);
    }
    if (*slot != TLS_OUT_OF_INDEXES) {
        (void)TlsSetValue(*slot, (LPVOID)(INT_PTR)value);
    }
}

static int ss_tls_depth_get(void)
{
    return ss_tls_slot_get(&s_tls_depth_slot);
}

static void ss_tls_depth_set(int value)
{
    ss_tls_slot_set(&s_tls_depth_slot, value);
}

static int ss_tls_self_get(void)
{
    return ss_tls_slot_get(&s_tls_self_slot);
}

static void ss_tls_self_set(int value)
{
    ss_tls_slot_set(&s_tls_self_slot, value);
}

/* ---- 默认值（与 Java PolicyCatalog 一致；不改任何默认档位） ---------------- */
#define SS_DEFAULT_JVMTILOCK_MODE "error"
#define SS_DEFAULT_INJECTGUARD_MODE "deny"

/* ---- 47 槽清单：槽名/顺序与 JvmtiLock.SENSITIVE_SLOTS 完全一致 ----------- */
#define SS_JVL_LIST(X)                                                                    \
    X(SetEventNotificationMode)                                                           \
    X(SetEventCallbacks)                                                                  \
    X(AddCapabilities)                                                                    \
    X(RelinquishCapabilities)                                                             \
    X(GetPotentialCapabilities)                                                           \
    X(RetransformClasses)                                                                 \
    X(RedefineClasses)                                                                    \
    X(GetBytecodes)                                                                       \
    X(GetConstantPool)                                                                    \
    X(GetClassSignature)                                                                  \
    X(GetClassMethods)                                                                    \
    X(GetClassFields)                                                                     \
    X(GetImplementedInterfaces)                                                           \
    X(GetClassLoaderClasses)                                                              \
    X(GetLoadedClasses)                                                                   \
    X(IsModifiableClass)                                                                  \
    X(GetClassVersionNumbers)                                                             \
    X(GetSourceDebugExtension)                                                            \
    X(GetClassStatus)                                                                     \
    X(GetClassModifiers)                                                                  \
    X(IsInterface)                                                                        \
    X(IsArrayClass)                                                                       \
    X(GetMethodName)                                                                      \
    X(GetMethodDeclaringClass)                                                            \
    X(GetMethodModifiers)                                                                 \
    X(GetLineNumberTable)                                                                 \
    X(GetLocalVariableTable)                                                              \
    X(GetMaxLocals)                                                                       \
    X(GetArgumentsSize)                                                                   \
    X(IsMethodNative)                                                                     \
    X(IsMethodSynthetic)                                                                  \
    X(GetFieldName)                                                                       \
    X(GetFieldDeclaringClass)                                                             \
    X(GetFieldModifiers)                                                                  \
    X(IsFieldSynthetic)                                                                   \
    X(SetNativeMethodPrefix)                                                              \
    X(SetNativeMethodPrefixes)                                                            \
    X(GenerateEvents)                                                                     \
    X(SetExtensionEventCallback)                                                          \
    X(GetExtensionEvents)                                                                 \
    X(GetExtensionFunctions)                                                              \
    X(SetJNIFunctionTable)                                                                \
    X(GetJNIFunctionTable)                                                                \
    X(AddToBootstrapClassLoaderSearch)                                                    \
    X(AddToSystemClassLoaderSearch)                                                       \
    X(GetAllStackTraces)                                                                  \
    X(GetThreadListStackTraces)

enum {
#define SS_JVL_ENUM(name) SS_JVL_##name,
    SS_JVL_LIST(SS_JVL_ENUM)
#undef SS_JVL_ENUM
        SS_JVL_COUNT
};

static const char *const s_jvl_names[SS_JVL_COUNT] = {
#define SS_JVL_NAME(name) #name,
    SS_JVL_LIST(SS_JVL_NAME)
#undef SS_JVL_NAME
};

static const size_t s_jvl_offsets[SS_JVL_COUNT] = {
#define SS_JVL_OFFSET(name) offsetof(jvmtiInterface_1, name),
    SS_JVL_LIST(SS_JVL_OFFSET)
#undef SS_JVL_OFFSET
};

static void *s_jvl_orig[SS_JVL_COUNT];
static jvmtiEnv *s_jvl_env;
static int s_jvl_installed;
static int s_jvl_arm_attempted;
static int s_jvl_arm_ok;
static char s_jvl_reason[96];

/* ---- 计数（native 真实拦截面） ------------------------------------------- */
static volatile long long s_jvl_calls;
static volatile long long s_jvl_recorded;
static volatile long long s_jvl_denied;
static volatile long long s_inj_calls;
static volatile long long s_inj_report;
static volatile long long s_inj_deny;
static volatile long long s_inj_unknown;
static volatile long long s_inj_exempt;
static volatile long long s_inj_outofscope;

/* ---- 递归保护 + E4 我方线程标记：见文件顶部 TLS 说明（Windows TLS API）---- */

/* ---- F5 代码 hook 站点 ---------------------------------------------------- */
typedef struct ss_f5_spec {
    const char *point;
    const char *module;
    const char *symbol;
    void *detour;
} ss_f5_spec;

static ss_hook_site s_getenv_site;
static ss_hook_site s_f5_sites[10];
static int s_f5_installed[10];
static int s_getenv_installed;
static int s_armed;
static int s_arm_attempted;
/* 退出/ disarm 后仍保留的运行期峰值（避免末态被误读为"从未生效"）。 */
static int s_guard_disarmed;
static int s_peak_hooks;
static int s_peak_jvl_installed;
static int s_peak_inj_installed;
static long long s_peak_jvl_calls;
static long long s_peak_inj_calls;
static HANDLE s_status_thread;

/* ---- 前向声明 ------------------------------------------------------------ */
static int ss_inject_denied(const char *point, void *caller_addr);
static int ss_inject_denied_name(const char *point, const char *name, const char *path,
                                 const char *mode, int *verdict_out);
static int ss_jvl_decide(jvmtiEnv *env, int slot, void *caller_addr);
static int ss_classify_name_path(const char *name, const char *path, char *desc, size_t desc_size);
static int ss_classify_addr(void *addr, char *desc, size_t desc_size);

/* ---- 小工具 -------------------------------------------------------------- */

static const char *ss_mode_of(const char *policy_id, const char *fallback)
{
    const char *raw = ss_policy_get(policy_id);

    if (raw == NULL || raw[0] == '\0') {
        return fallback;
    }
    return raw;
}

static int ss_mode_is_off(const char *mode)
{
    return mode != NULL && (strcmp(mode, "off") == 0 || strcmp(mode, "disabled") == 0);
}

static void ss_guard_lower(char *s)
{
    if (s == NULL) {
        return;
    }
    while (*s != '\0') {
        if (*s >= 'A' && *s <= 'Z') {
            *s = (char)(*s + ('a' - 'A'));
        }
        s++;
    }
}

static int ss_guard_contains(const char *haystack, const char *needle)
{
    return haystack != NULL && needle != NULL && needle[0] != '\0'
           && strstr(haystack, needle) != NULL;
}

static void ss_guard_base_name(const char *path, char *out, size_t cap)
{
    const char *base = path;
    const char *p = path;

    if (out == NULL || cap == 0u) {
        return;
    }
    out[0] = '\0';
    if (path == NULL) {
        return;
    }
    while (*p != '\0') {
        if (*p == '/' || *p == '\\') {
            base = p + 1;
        }
        p++;
    }
    ss_strlcpy(out, base, cap);
    ss_guard_lower(out);
}

/* 由 jvm.dll 路径推导 java.home（...\bin\server\jvm.dll -> ...），用于 E6 平台判定。
 * 与线程无关的进程级常量；不再使用 TLS（见文件顶部说明），首次调用时计算一次。 */
static char s_guard_java_home[SS_MAX_PATH];
static volatile LONG s_guard_java_home_state; /* 0=未初始化 1=初始化中 2=完成 */

static const char *ss_guard_java_home(void)
{
    wchar_t wpath[SS_MAX_PATH];
    char path[SS_MAX_PATH];
    HMODULE jvm = NULL;
    DWORD n = 0;
    int strip = 0;

    if (s_guard_java_home_state == 2) {
        return s_guard_java_home;
    }
    if (InterlockedCompareExchange(&s_guard_java_home_state, 1, 0) != 0) {
        while (s_guard_java_home_state != 2) {
            SwitchToThread();
        }
        return s_guard_java_home;
    }
    s_guard_java_home[0] = '\0';
    jvm = GetModuleHandleA("jvm.dll");
    if (jvm == NULL) {
        goto done;
    }
    n = GetModuleFileNameW(jvm, wpath, (DWORD)(sizeof(wpath) / sizeof(wpath[0])));
    if (n == 0 || n >= (DWORD)(sizeof(wpath) / sizeof(wpath[0]))) {
        goto done;
    }
    if (WideCharToMultiByte(CP_UTF8, 0, wpath, (int)n, path, (int)sizeof(path), NULL, NULL) <= 0) {
        goto done;
    }
    path[sizeof(path) - 1] = '\0';
    for (strip = 0; strip < 3; strip++) {
        char *last_slash = strrchr(path, '\\');
        char *last_fwd = strrchr(path, '/');
        char *cut = (last_slash == NULL) ? last_fwd
                                         : ((last_fwd == NULL) ? last_slash
                                                               : (last_slash > last_fwd ? last_slash
                                                                                        : last_fwd));
        if (cut == NULL || cut == path) {
            goto done;
        }
        *cut = '\0';
    }
    ss_strlcpy(s_guard_java_home, path, sizeof(s_guard_java_home));
    ss_guard_lower(s_guard_java_home);
done:
    InterlockedExchange(&s_guard_java_home_state, 2);
    return s_guard_java_home;
}

static int ss_guard_under_java_home(const char *lower_path)
{
    const char *home = ss_guard_java_home();
    size_t len = 0;

    if (home == NULL || home[0] == '\0' || lower_path == NULL) {
        return 0;
    }
    len = strlen(home);
    if (strncmp(lower_path, home, len) != 0) {
        return 0;
    }
    return lower_path[len] == '\0' || lower_path[len] == '\\' || lower_path[len] == '/';
}

static int ss_guard_is_platform_name(const char *name)
{
    static const char *const prefixes[] = {
        "java.", "javax.", "jdk.", "sun.", "com.sun.", "net.minecraft.",
        "net.minecraftforge.", "cpw.mods.", "org.spongepowered.", "com.mojang.",
        "org.lwjgl.", "org.objectweb.asm.", NULL
    };
    int i = 0;

    if (name == NULL) {
        return 0;
    }
    for (i = 0; prefixes[i] != NULL; i++) {
        if (strncmp(name, prefixes[i], strlen(prefixes[i])) == 0) {
            return 1;
        }
    }
    return 0;
}

static int ss_guard_is_platform_module(const char *path, const char *name)
{
    static const char *const modules[] = {
        "jvm.dll", "java.dll", "instrument.dll", "ntdll.dll", "kernel32.dll",
        "kernelbase.dll", "user32.dll", "advapi32.dll", "ucrtbase.dll", "msvcp140.dll",
        "win32u.dll", "combase.dll", "rpcrt4.dll", "ole32.dll", "gdi32.dll",
        "net.dll", "nio.dll", "zip.dll", NULL
    };
    char lower[SS_MAX_PATH];
    char base[128];
    int i = 0;

    if (path != NULL && path[0] != '\0') {
        ss_strlcpy(lower, path, sizeof(lower));
        ss_guard_lower(lower);
        if (ss_guard_under_java_home(lower)) {
            return 1;
        }
        if (ss_guard_contains(lower, "\\windows\\system32")
            || ss_guard_contains(lower, "/windows/system32")
            || ss_guard_contains(lower, "\\windows\\syswow64")
            || ss_guard_contains(lower, "/windows/syswow64")
            || ss_guard_contains(lower, "\\windows\\winsxs")
            || ss_guard_contains(lower, "/windows/winsxs")) {
            return 1;
        }
        ss_guard_base_name(lower, base, sizeof(base));
        for (i = 0; modules[i] != NULL; i++) {
            if (strcmp(base, modules[i]) == 0) {
                return 1;
            }
        }
    }
    if (name != NULL && name[0] != '\0') {
        ss_strlcpy(base, name, sizeof(base));
        ss_guard_lower(base);
        for (i = 0; modules[i] != NULL; i++) {
            if (strcmp(base, modules[i]) == 0) {
                return 1;
            }
        }
    }
    return 0;
}

static int ss_guard_is_self_name_path(const char *name, const char *path)
{
    char lower_path[SS_MAX_PATH];
    char lower_name[SS_MAX_CLASS_NAME];
    char base[128];

    if (name != NULL) {
        if (strncmp(name, "cn.autoforged.star_sword_mod_1785589476.", strlen("cn.autoforged.star_sword_mod_1785589476.")) == 0) {
            return 1;
        }
        ss_strlcpy(lower_name, name, sizeof(lower_name));
        ss_guard_lower(lower_name);
        if (ss_guard_contains(lower_name, "star_sword")
            || ss_guard_contains(lower_name, "starsword_jvmti")
            || ss_guard_contains(lower_name, "starsword_helper")) {
            return 1;
        }
    }
    if (path != NULL && path[0] != '\0') {
        ss_strlcpy(lower_path, path, sizeof(lower_path));
        ss_guard_lower(lower_path);
        if (ss_guard_contains(lower_path, "star_sword")
            || ss_guard_contains(lower_path, "starsword_jvmti")
            || ss_guard_contains(lower_path, "starsword_helper")) {
            return 1;
        }
        ss_guard_base_name(lower_path, base, sizeof(base));
        if (strncmp(base, "starsword_jvmti", 15) == 0
            || strncmp(base, "starsword_helper", 16) == 0) {
            return 1;
        }
    }
    return 0;
}

static int ss_guard_under_mods(const char *path)
{
    char lower[SS_MAX_PATH];

    if (path == NULL || path[0] == '\0') {
        return 0;
    }
    ss_strlcpy(lower, path, sizeof(lower));
    ss_guard_lower(lower);
    return ss_guard_contains(lower, "/mods/") || ss_guard_contains(lower, "\\mods\\")
           || ss_guard_contains(lower, "/mods\\") || ss_guard_contains(lower, "\\mods/");
}

/* 返回：0 SELF, 1 PLATFORM, 2 UNKNOWN, 3 OUT_OF_SCOPE, 4 FOREIGN */
static int ss_classify_name_path(const char *name, const char *path, char *desc, size_t desc_size)
{
    char lower_path[SS_MAX_PATH];
    char base[128];
    int has_name = name != NULL && name[0] != '\0';
    int has_path = path != NULL && path[0] != '\0';
    int path_is_dll = 0;

    if (desc != NULL && desc_size > 0u) {
        desc[0] = '\0';
        if (has_name) {
            ss_strlcpy(desc, name, desc_size);
        }
        if (has_path) {
            if (desc[0] != '\0') {
                size_t used = strlen(desc);
                if (used + 2u < desc_size) {
                    desc[used++] = '(';
                    ss_strlcpy(desc + used, path, desc_size - used);
                    used = strlen(desc);
                    if (used + 2u < desc_size) {
                        desc[used] = ')';
                        desc[used + 1] = '\0';
                    }
                }
            } else {
                ss_strlcpy(desc, path, desc_size);
            }
        }
        if (desc[0] == '\0') {
            ss_strlcpy(desc, "<unknown>", desc_size);
        }
    }
    if (!has_name && !has_path) {
        return 2;
    }
    if (ss_guard_is_self_name_path(name, path)) {
        return 0;
    }
    if (has_path) {
        ss_strlcpy(lower_path, path, sizeof(lower_path));
        ss_guard_lower(lower_path);
        ss_guard_base_name(lower_path, base, sizeof(base));
        if (strlen(lower_path) >= 4u
            && (strcmp(lower_path + strlen(lower_path) - 4u, ".dll") == 0
                || strcmp(lower_path + strlen(lower_path) - 4u, ".exe") == 0)) {
            path_is_dll = 1;
        }
    } else {
        lower_path[0] = '\0';
        base[0] = '\0';
    }
    if (ss_guard_is_platform_module(path, name) || (has_name && !has_path && ss_guard_is_platform_name(name))) {
        return 1;
    }
    if (has_name && ss_guard_is_platform_name(name)) {
        return 1;
    }
    /* E7：准入制只对 mods/ 下的 jar 生效；外来 Java 类不在 mods/ 不拦。 */
    if (has_path && !path_is_dll && !ss_guard_under_mods(path)) {
        return 3;
    }
    return 4;
}

static int ss_classify_addr(void *addr, char *desc, size_t desc_size)
{
    HMODULE mod = NULL;
    wchar_t wpath[SS_MAX_PATH];
    char path[SS_MAX_PATH];
    DWORD n = 0;

    if (desc != NULL && desc_size > 0u) {
        ss_strlcpy(desc, "<unknown>", desc_size);
    }
    if (addr == NULL) {
        return 2;
    }
    if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS
                                | GET_MODULE_HANDLE_EX_FLAG_UNCHANGED_REFCOUNT,
                            (LPCWSTR)addr, &mod)
        || mod == NULL) {
        return 2;
    }
    n = GetModuleFileNameW(mod, wpath, (DWORD)(sizeof(wpath) / sizeof(wpath[0])));
    if (n == 0 || n >= (DWORD)(sizeof(wpath) / sizeof(wpath[0]))) {
        return 2;
    }
    if (WideCharToMultiByte(CP_UTF8, 0, wpath, (int)n, path, (int)sizeof(path), NULL, NULL) <= 0) {
        return 2;
    }
    path[sizeof(path) - 1] = '\0';
    {
        char base[128];
        ss_guard_base_name(path, base, sizeof(base));
        return ss_classify_name_path(base, path, desc, desc_size);
    }
}

/* ---- 计数/日志的小工具 ---------------------------------------------------- */

static void ss_jvl_log_report(int slot_idx, const char *desc, const char *action)
{
    ss_log_nolock(SS_LEVEL_INFO, "jvmtilock.deny",
                  "slot=%s caller=%s action=%s target=%s",
                  s_jvl_names[slot_idx], desc, action, s_jvl_names[slot_idx]);
}

/* ---- F1 判定 -------------------------------------------------------------- */

static int ss_jvl_decide(jvmtiEnv *env, int slot, void *caller_addr)
{
    const char *mode = NULL;
    char desc[512];
    int verdict = 2;
    int deny = 0;
    char lower_mode[32];

    (void)ss_atomic_inc64(&s_jvl_calls);
    if (slot < 0 || slot >= SS_JVL_COUNT) {
        return 0;
    }
    if (ss_tls_depth_get() != 0) {
        return 0;
    }
    ss_tls_depth_set(1);
    mode = ss_mode_of("jvmtilock.mode", SS_DEFAULT_JVMTILOCK_MODE);
    ss_strlcpy(lower_mode, mode, sizeof(lower_mode));
    ss_guard_lower(lower_mode);
    if (ss_mode_is_off(lower_mode)) {
        ss_tls_depth_set(0);
        return 0;
    }
    /* E1/E2/E4：我方 native env / 我方线程永远豁免。 */
    if (env == g_ss.jvmti || ss_tls_self_get() != 0) {
        ss_tls_depth_set(0);
        return 0;
    }
    verdict = ss_classify_addr(caller_addr, desc, sizeof(desc));
    if (verdict == 0 || verdict == 1 || verdict == 2) {
        /* 我方模块 / 平台 / 身份未知：豁免或 fail-open，不记录、不拒绝。 */
        ss_tls_depth_set(0);
        return 0;
    }
    if (strcmp(lower_mode, "report") == 0 || lower_mode[0] == '\0') {
        (void)ss_atomic_inc64(&s_jvl_recorded);
        ss_jvl_log_report(slot, desc, "report");
        ss_tls_depth_set(0);
        return 0;
    }
    if (strcmp(lower_mode, "silent") == 0) {
        (void)ss_atomic_inc64(&s_jvl_denied);
        ss_tls_depth_set(0);
        deny = 1;
        return deny;
    }
    /* error（以及任何未知档位）：返回错误并记日志。 */
    (void)ss_atomic_inc64(&s_jvl_denied);
    ss_jvl_log_report(slot, desc, "error");
    ss_tls_depth_set(0);
    return 1;
}

typedef jvmtiError (JNICALL *ss_jvl_any_fn)(jvmtiEnv *, ...);

static int ss_jvmtilock_should_deny(jvmtiEnv *env, int slot, void *caller)
{
    return ss_jvl_decide(env, slot, caller);
}

#define SS_JVL_WRAP(name, sig, ...)                                                       \
    static jvmtiError JNICALL ss_jvl_wrap_##name sig                                      \
    {                                                                                     \
        void *caller = SS_CALLER_ADDR();                                                  \
        if (ss_jvmtilock_should_deny(env, SS_JVL_##name, caller)) {                       \
            return JVMTI_ERROR_NOT_AVAILABLE;                                             \
        }                                                                                 \
        if (s_jvl_orig[SS_JVL_##name] == NULL) {                                          \
            return JVMTI_ERROR_NOT_AVAILABLE;                                             \
        }                                                                                 \
        return ((ss_jvl_any_fn)s_jvl_orig[SS_JVL_##name])(env, __VA_ARGS__);              \
    }

SS_JVL_WRAP(SetEventNotificationMode,
            (jvmtiEnv *env, jvmtiEventMode mode, jvmtiEvent event_type, jthread event_thread),
            mode, event_type, event_thread)
SS_JVL_WRAP(SetEventCallbacks,
            (jvmtiEnv *env, const jvmtiEventCallbacks *callbacks, jint size_of_callbacks),
            callbacks, size_of_callbacks)
SS_JVL_WRAP(AddCapabilities,
            (jvmtiEnv *env, const jvmtiCapabilities *capabilities_ptr), capabilities_ptr)
SS_JVL_WRAP(RelinquishCapabilities,
            (jvmtiEnv *env, const jvmtiCapabilities *capabilities_ptr), capabilities_ptr)
SS_JVL_WRAP(GetPotentialCapabilities,
            (jvmtiEnv *env, jvmtiCapabilities *capabilities_ptr), capabilities_ptr)
SS_JVL_WRAP(RetransformClasses,
            (jvmtiEnv *env, jint class_count, const jclass *classes), class_count, classes)
SS_JVL_WRAP(RedefineClasses,
            (jvmtiEnv *env, jint class_count, const jvmtiClassDefinition *class_definitions),
            class_count, class_definitions)
SS_JVL_WRAP(GetBytecodes,
            (jvmtiEnv *env, jmethodID method, jint *bytecode_count_ptr,
             unsigned char **bytecodes_ptr),
            method, bytecode_count_ptr, bytecodes_ptr)
SS_JVL_WRAP(GetConstantPool,
            (jvmtiEnv *env, jclass klass, jint *constant_pool_count_ptr,
             jint *constant_pool_byte_count_ptr, unsigned char **constant_pool_bytes_ptr),
            klass, constant_pool_count_ptr, constant_pool_byte_count_ptr,
            constant_pool_bytes_ptr)
SS_JVL_WRAP(GetClassSignature,
            (jvmtiEnv *env, jclass klass, char **signature_ptr, char **generic_ptr),
            klass, signature_ptr, generic_ptr)
SS_JVL_WRAP(GetClassMethods,
            (jvmtiEnv *env, jclass klass, jint *method_count_ptr, jmethodID **methods_ptr),
            klass, method_count_ptr, methods_ptr)
SS_JVL_WRAP(GetClassFields,
            (jvmtiEnv *env, jclass klass, jint *field_count_ptr, jfieldID **fields_ptr),
            klass, field_count_ptr, fields_ptr)
SS_JVL_WRAP(GetImplementedInterfaces,
            (jvmtiEnv *env, jclass klass, jint *interface_count_ptr, jclass **interfaces_ptr),
            klass, interface_count_ptr, interfaces_ptr)
SS_JVL_WRAP(GetClassLoaderClasses,
            (jvmtiEnv *env, jobject initiating_loader, jint *class_count_ptr,
             jclass **classes_ptr),
            initiating_loader, class_count_ptr, classes_ptr)
SS_JVL_WRAP(GetLoadedClasses,
            (jvmtiEnv *env, jint *class_count_ptr, jclass **classes_ptr),
            class_count_ptr, classes_ptr)
SS_JVL_WRAP(IsModifiableClass,
            (jvmtiEnv *env, jclass klass, jboolean *is_modifiable_class_ptr),
            klass, is_modifiable_class_ptr)
SS_JVL_WRAP(GetClassVersionNumbers,
            (jvmtiEnv *env, jclass klass, jint *minor_version_ptr, jint *major_version_ptr),
            klass, minor_version_ptr, major_version_ptr)
SS_JVL_WRAP(GetSourceDebugExtension,
            (jvmtiEnv *env, jclass klass, char **source_debug_extension_ptr),
            klass, source_debug_extension_ptr)
SS_JVL_WRAP(GetClassStatus,
            (jvmtiEnv *env, jclass klass, jint *status_ptr), klass, status_ptr)
SS_JVL_WRAP(GetClassModifiers,
            (jvmtiEnv *env, jclass klass, jint *modifiers_ptr), klass, modifiers_ptr)
SS_JVL_WRAP(IsInterface,
            (jvmtiEnv *env, jclass klass, jboolean *is_interface_ptr),
            klass, is_interface_ptr)
SS_JVL_WRAP(IsArrayClass,
            (jvmtiEnv *env, jclass klass, jboolean *is_array_class_ptr),
            klass, is_array_class_ptr)
SS_JVL_WRAP(GetMethodName,
            (jvmtiEnv *env, jmethodID method, char **name_ptr, char **signature_ptr,
             char **generic_ptr),
            method, name_ptr, signature_ptr, generic_ptr)
SS_JVL_WRAP(GetMethodDeclaringClass,
            (jvmtiEnv *env, jmethodID method, jclass *declaring_class_ptr),
            method, declaring_class_ptr)
SS_JVL_WRAP(GetMethodModifiers,
            (jvmtiEnv *env, jmethodID method, jint *modifiers_ptr), method, modifiers_ptr)
SS_JVL_WRAP(GetLineNumberTable,
            (jvmtiEnv *env, jmethodID method, jint *entry_count_ptr,
             jvmtiLineNumberEntry **table_ptr),
            method, entry_count_ptr, table_ptr)
SS_JVL_WRAP(GetLocalVariableTable,
            (jvmtiEnv *env, jmethodID method, jint *entry_count_ptr,
             jvmtiLocalVariableEntry **table_ptr),
            method, entry_count_ptr, table_ptr)
SS_JVL_WRAP(GetMaxLocals,
            (jvmtiEnv *env, jmethodID method, jint *max_ptr), method, max_ptr)
SS_JVL_WRAP(GetArgumentsSize,
            (jvmtiEnv *env, jmethodID method, jint *size_ptr), method, size_ptr)
SS_JVL_WRAP(IsMethodNative,
            (jvmtiEnv *env, jmethodID method, jboolean *is_native_ptr),
            method, is_native_ptr)
SS_JVL_WRAP(IsMethodSynthetic,
            (jvmtiEnv *env, jmethodID method, jboolean *is_synthetic_ptr),
            method, is_synthetic_ptr)
SS_JVL_WRAP(GetFieldName,
            (jvmtiEnv *env, jclass klass, jfieldID field, char **name_ptr,
             char **signature_ptr, char **generic_ptr),
            klass, field, name_ptr, signature_ptr, generic_ptr)
SS_JVL_WRAP(GetFieldDeclaringClass,
            (jvmtiEnv *env, jclass klass, jfieldID field, jclass *declaring_class_ptr),
            klass, field, declaring_class_ptr)
SS_JVL_WRAP(GetFieldModifiers,
            (jvmtiEnv *env, jclass klass, jfieldID field, jint *modifiers_ptr),
            klass, field, modifiers_ptr)
SS_JVL_WRAP(IsFieldSynthetic,
            (jvmtiEnv *env, jclass klass, jfieldID field, jboolean *is_synthetic_ptr),
            klass, field, is_synthetic_ptr)
SS_JVL_WRAP(SetNativeMethodPrefix,
            (jvmtiEnv *env, const char *prefix), prefix)
SS_JVL_WRAP(SetNativeMethodPrefixes,
            (jvmtiEnv *env, jint prefix_count, char **prefixes), prefix_count, prefixes)
SS_JVL_WRAP(GenerateEvents,
            (jvmtiEnv *env, jvmtiEvent event_type), event_type)
SS_JVL_WRAP(SetExtensionEventCallback,
            (jvmtiEnv *env, jint extension_event_index, jvmtiExtensionEvent callback),
            extension_event_index, callback)
SS_JVL_WRAP(GetExtensionEvents,
            (jvmtiEnv *env, jint *extension_count_ptr,
             jvmtiExtensionEventInfo **extensions),
            extension_count_ptr, extensions)
SS_JVL_WRAP(GetExtensionFunctions,
            (jvmtiEnv *env, jint *extension_count_ptr,
             jvmtiExtensionFunctionInfo **extensions),
            extension_count_ptr, extensions)
SS_JVL_WRAP(SetJNIFunctionTable,
            (jvmtiEnv *env, const jniNativeInterface *function_table), function_table)
SS_JVL_WRAP(GetJNIFunctionTable,
            (jvmtiEnv *env, jniNativeInterface **function_table), function_table)
SS_JVL_WRAP(AddToBootstrapClassLoaderSearch,
            (jvmtiEnv *env, const char *segment), segment)
SS_JVL_WRAP(AddToSystemClassLoaderSearch,
            (jvmtiEnv *env, const char *segment), segment)
SS_JVL_WRAP(GetAllStackTraces,
            (jvmtiEnv *env, jint max_frame_count, jvmtiStackInfo **stack_info_ptr,
             jint *thread_count_ptr),
            max_frame_count, stack_info_ptr, thread_count_ptr)
SS_JVL_WRAP(GetThreadListStackTraces,
            (jvmtiEnv *env, jint thread_count, const jthread *thread_list,
             jint max_frame_count, jvmtiStackInfo **stack_info_ptr),
            thread_count, thread_list, max_frame_count, stack_info_ptr)
static void *const s_jvl_wrappers[SS_JVL_COUNT] = {
#define SS_JVL_WRAPPER(name) (void *)ss_jvl_wrap_##name,
    SS_JVL_LIST(SS_JVL_WRAPPER)
#undef SS_JVL_WRAPPER
};

/* ---- F5 判定 -------------------------------------------------------------- */

static int ss_inject_decide(const char *point, int verdict, const char *desc,
                            const char *mode, int *deny_out)
{
    char lower_mode[32];
    int deny = 0;

    if (deny_out != NULL) {
        *deny_out = 0;
    }
    ss_strlcpy(lower_mode, mode == NULL ? SS_DEFAULT_INJECTGUARD_MODE : mode,
               sizeof(lower_mode));
    ss_guard_lower(lower_mode);
    if (ss_mode_is_off(lower_mode)) {
        return -1; /* DISABLED */
    }
    if (verdict == 0) {
        (void)ss_atomic_inc64(&s_inj_exempt);
        return 0;
    }
    if (verdict == 1) {
        (void)ss_atomic_inc64(&s_inj_exempt);
        return 1;
    }
    if (verdict == 2) {
        (void)ss_atomic_inc64(&s_inj_unknown);
        ss_log_nolock(SS_LEVEL_INFO, "injectguard.unknown",
                      "point=%s caller=%s reason=fail-open-unknown", point, desc);
        return 2;
    }
    if (verdict == 3) {
        (void)ss_atomic_inc64(&s_inj_outofscope);
        ss_log_nolock(SS_LEVEL_INFO, "injectguard.outofscope",
                      "point=%s caller=%s reason=E7-mods-only", point, desc);
        return 3;
    }
    if (strcmp(lower_mode, "deny") == 0 || strcmp(lower_mode, "enforce") == 0) {
        (void)ss_atomic_inc64(&s_inj_deny);
        ss_log_nolock(SS_LEVEL_WARN, "injectguard.deny",
                      "point=%s caller=%s allowed=0", point, desc);
        deny = 1;
    } else {
        (void)ss_atomic_inc64(&s_inj_report);
        ss_log_nolock(SS_LEVEL_INFO, "injectguard.report",
                      "point=%s caller=%s allowed=1", point, desc);
    }
    if (deny_out != NULL) {
        *deny_out = deny;
    }
    return deny ? 4 : 5;
}

static int ss_inject_denied(const char *point, void *caller_addr)
{
    const char *mode = NULL;
    char desc[512];
    int verdict = 2;
    int deny = 0;

    (void)ss_atomic_inc64(&s_inj_calls);
    if (ss_tls_depth_get() != 0) {
        return 0;
    }
    ss_tls_depth_set(1);
    /* E4：登记过的我方线程永远豁免。 */
    if (ss_tls_self_get() != 0) {
        (void)ss_atomic_inc64(&s_inj_exempt);
        ss_tls_depth_set(0);
        return 0;
    }
    mode = ss_mode_of("injectguard", SS_DEFAULT_INJECTGUARD_MODE);
    verdict = ss_classify_addr(caller_addr, desc, sizeof(desc));
    (void)ss_inject_decide(point, verdict, desc, mode, &deny);
    ss_tls_depth_set(0);
    return deny;
}

static int ss_inject_denied_name(const char *point, const char *name, const char *path,
                                 const char *mode, int *verdict_out)
{
    char desc[512];
    int verdict = 2;
    int deny = 0;

    (void)ss_atomic_inc64(&s_inj_calls);
    verdict = ss_classify_name_path(name, path, desc, sizeof(desc));
    if (verdict_out != NULL) {
        *verdict_out = verdict;
    }
    (void)ss_inject_decide(point, verdict, desc,
                           mode == NULL ? ss_mode_of("injectguard", SS_DEFAULT_INJECTGUARD_MODE)
                                        : mode,
                           &deny);
    return deny;
}

/* ---- Agent_OnAttach 的 F5 判定（由 attachguard 钩子调用） ---------------- */

static int ss_guard_artifact_path(const char *options, char *out, size_t out_size)
{
    const char *eq = NULL;
    const char *start = options;
    const char *end = NULL;

    if (out == NULL || out_size == 0u) {
        return 0;
    }
    out[0] = '\0';
    if (options == NULL || options[0] == '\0') {
        return 0;
    }
    eq = strchr(options, '=');
    end = eq != NULL ? eq : (options + strlen(options));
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

int ss_guardhooks_on_agent_attach(const char *options, const char **verdict)
{
    char path[SS_MAX_PATH];
    char name[SS_MAX_CLASS_NAME];
    int verdict_code = 2;
    int deny = 0;

    if (verdict != NULL) {
        *verdict = "unknown";
    }
    if (ss_tls_depth_get() != 0) {
        return 0;
    }
    ss_tls_depth_set(1);
    if (ss_tls_self_get() != 0) {
        (void)ss_atomic_inc64(&s_inj_exempt);
        ss_tls_depth_set(0);
        if (verdict != NULL) {
            *verdict = "self";
        }
        return 0;
    }
    name[0] = '\0';
    if (ss_guard_artifact_path(options, path, sizeof(path))) {
        ss_guard_base_name(path, name, sizeof(name));
        deny = ss_inject_denied_name("agent_on_attach", name, path, NULL, &verdict_code);
    } else {
        deny = ss_inject_denied_name("agent_on_attach", NULL, NULL, NULL, &verdict_code);
    }
    if (verdict != NULL) {
        switch (verdict_code) {
        case 0: *verdict = "self"; break;
        case 1: *verdict = "platform"; break;
        case 2: *verdict = "unknown"; break;
        case 3: *verdict = "outofscope"; break;
        case 4: *verdict = "deny"; break;
        case 5: *verdict = "report"; break;
        default: *verdict = "off"; break;
        }
    }
    ss_tls_depth_set(0);
    return deny;
}

/* ---- 10 条注入 API detour + GetEnv detour -------------------------------- */

typedef DWORD(WINAPI *ss_queue_user_apc_fn)(PAPCFUNC, HANDLE, ULONG_PTR);
typedef LONG(NTAPI *ss_nt_queue_apc_fn)(HANDLE, PVOID, PVOID, PVOID, PVOID);
typedef BOOL(WINAPI *ss_set_thread_context_fn)(HANDLE, const CONTEXT *);
typedef LONG(NTAPI *ss_nt_write_vm_fn)(HANDLE, PVOID, const VOID *, SIZE_T, PSIZE_T);
typedef LONG(NTAPI *ss_nt_protect_vm_fn)(HANDLE, PVOID *, PSIZE_T, ULONG, PULONG);
typedef LONG(NTAPI *ss_nt_map_view_fn)(HANDLE, HANDLE, PVOID *, ULONG_PTR, SIZE_T,
                                      PLARGE_INTEGER, PSIZE_T, ULONG, ULONG, ULONG);
typedef LONG(NTAPI *ss_rtl_create_user_thread_fn)(HANDLE, PVOID, BOOLEAN, ULONG, SIZE_T,
                                                  SIZE_T, PVOID, PVOID, HANDLE *, PVOID);
typedef LONG(NTAPI *ss_nt_create_thread_fn)(HANDLE *, ACCESS_MASK, PVOID, HANDLE, PVOID,
                                           PCONTEXT, PVOID, BOOLEAN);
typedef HANDLE(WINAPI *ss_create_remote_thread_fn)(HANDLE, LPSECURITY_ATTRIBUTES, SIZE_T,
                                                  LPTHREAD_START_ROUTINE, LPVOID, DWORD,
                                                  LPDWORD);
typedef HWINEVENTHOOK(WINAPI *ss_set_win_event_hook_fn)(DWORD, DWORD, HMODULE, WINEVENTPROC,
                                                        DWORD, DWORD, DWORD);
typedef jint(JNICALL *ss_getenv_fn)(JavaVM *, void **, jint);


static DWORD WINAPI ss_det_QueueUserAPC(PAPCFUNC pfnAPC, HANDLE hThread, ULONG_PTR dwData)
{
    if (ss_inject_denied("queue_user_apc", SS_CALLER_ADDR())) {
        return 0;
    }
    return ((ss_queue_user_apc_fn)s_f5_sites[0].trampoline)(pfnAPC, hThread, dwData);
}

static LONG NTAPI ss_det_NtQueueApcThread(HANDLE thread, PVOID routine, PVOID a1, PVOID a2,
                                          PVOID a3)
{
    if (ss_inject_denied("nt_queue_apc_thread", SS_CALLER_ADDR())) {
        return (LONG)0xC0000022L;
    }
    return ((ss_nt_queue_apc_fn)s_f5_sites[1].trampoline)(thread, routine, a1, a2, a3);
}

static BOOL WINAPI ss_det_SetThreadContext(HANDLE hThread, const CONTEXT *lpContext)
{
    if (ss_inject_denied("set_thread_context", SS_CALLER_ADDR())) {
        return FALSE;
    }
    return ((ss_set_thread_context_fn)s_f5_sites[2].trampoline)(hThread, lpContext);
}

static LONG NTAPI ss_det_NtWriteVirtualMemory(HANDLE process, PVOID base, const VOID *buffer,
                                              SIZE_T size, PSIZE_T written)
{
    if (ss_inject_denied("nt_write_virtual_memory", SS_CALLER_ADDR())) {
        return (LONG)0xC0000022L;
    }
    return ((ss_nt_write_vm_fn)s_f5_sites[3].trampoline)(process, base, buffer, size, written);
}

static LONG NTAPI ss_det_NtProtectVirtualMemory(HANDLE process, PVOID *base, PSIZE_T size,
                                                ULONG protect, PULONG old_protect)
{
    if (ss_inject_denied("nt_protect_virtual_memory", SS_CALLER_ADDR())) {
        return (LONG)0xC0000022L;
    }
    return ((ss_nt_protect_vm_fn)s_f5_sites[4].trampoline)(process, base, size, protect,
                                                           old_protect);
}

static LONG NTAPI ss_det_NtMapViewOfSection(HANDLE section, HANDLE process, PVOID *base,
                                            ULONG_PTR zero_bits, SIZE_T commit_size,
                                            PLARGE_INTEGER section_offset, PSIZE_T view_size,
                                            ULONG inherit_disposition, ULONG allocation_type,
                                            ULONG protect)
{
    if (ss_inject_denied("nt_map_view_of_section", SS_CALLER_ADDR())) {
        return (LONG)0xC0000022L;
    }
    return ((ss_nt_map_view_fn)s_f5_sites[5].trampoline)(
        section, process, base, zero_bits, commit_size, section_offset, view_size,
        inherit_disposition, allocation_type, protect);
}

static LONG NTAPI ss_det_RtlCreateUserThread(HANDLE process, PVOID sec_desc,
                                             BOOLEAN suspended, ULONG stack_zero_bits,
                                             SIZE_T stack_reserve, SIZE_T stack_commit,
                                             PVOID start, PVOID param, HANDLE *thread,
                                             PVOID client_id)
{
    if (ss_inject_denied("rtl_create_user_thread", SS_CALLER_ADDR())) {
        return (LONG)0xC0000022L;
    }
    return ((ss_rtl_create_user_thread_fn)s_f5_sites[6].trampoline)(
        process, sec_desc, suspended, stack_zero_bits, stack_reserve, stack_commit, start,
        param, thread, client_id);
}

static LONG NTAPI ss_det_NtCreateThread(HANDLE *thread, ACCESS_MASK access, PVOID obj_attr,
                                        HANDLE process, PVOID client_id, PCONTEXT context,
                                        PVOID initial_teb, BOOLEAN suspended)
{
    if (ss_inject_denied("nt_create_thread", SS_CALLER_ADDR())) {
        return (LONG)0xC0000022L;
    }
    return ((ss_nt_create_thread_fn)s_f5_sites[7].trampoline)(
        thread, access, obj_attr, process, client_id, context, initial_teb, suspended);
}

static HANDLE WINAPI ss_det_CreateRemoteThread(HANDLE process, LPSECURITY_ATTRIBUTES attrs,
                                               SIZE_T stack_size, LPTHREAD_START_ROUTINE start,
                                               LPVOID param, DWORD flags, LPDWORD thread_id)
{
    if (ss_inject_denied("create_remote_thread", SS_CALLER_ADDR())) {
        return NULL;
    }
    return ((ss_create_remote_thread_fn)s_f5_sites[8].trampoline)(
        process, attrs, stack_size, start, param, flags, thread_id);
}

static HWINEVENTHOOK WINAPI ss_det_SetWinEventHook(DWORD event_min, DWORD event_max,
                                                   HMODULE module, WINEVENTPROC proc,
                                                   DWORD process_id, DWORD thread_id,
                                                   DWORD flags)
{
    if (ss_inject_denied("set_win_event_hook", SS_CALLER_ADDR())) {
        return NULL;
    }
    return ((ss_set_win_event_hook_fn)s_f5_sites[9].trampoline)(
        event_min, event_max, module, proc, process_id, thread_id, flags);
}

static jint JNICALL ss_det_GetEnv(JavaVM *vm, void **penv, jint version)
{
    if (ss_inject_denied("get_env", SS_CALLER_ADDR())) {
        return JNI_EVERSION;
    }
    return ((ss_getenv_fn)s_getenv_site.trampoline)(vm, penv, version);
}

static const ss_f5_spec s_f5_specs[10] = {
    {"queue_user_apc", "kernel32.dll", "QueueUserAPC", (void *)ss_det_QueueUserAPC},
    {"nt_queue_apc_thread", "ntdll.dll", "NtQueueApcThread", (void *)ss_det_NtQueueApcThread},
    {"set_thread_context", "kernel32.dll", "SetThreadContext", (void *)ss_det_SetThreadContext},
    {"nt_write_virtual_memory", "ntdll.dll", "NtWriteVirtualMemory",
     (void *)ss_det_NtWriteVirtualMemory},
    {"nt_protect_virtual_memory", "ntdll.dll", "NtProtectVirtualMemory",
     (void *)ss_det_NtProtectVirtualMemory},
    {"nt_map_view_of_section", "ntdll.dll", "NtMapViewOfSection",
     (void *)ss_det_NtMapViewOfSection},
    {"rtl_create_user_thread", "ntdll.dll", "RtlCreateUserThread",
     (void *)ss_det_RtlCreateUserThread},
    {"nt_create_thread", "ntdll.dll", "NtCreateThread", (void *)ss_det_NtCreateThread},
    {"create_remote_thread", "kernel32.dll", "CreateRemoteThread",
     (void *)ss_det_CreateRemoteThread},
    {"set_win_event_hook", "user32.dll", "SetWinEventHook", (void *)ss_det_SetWinEventHook},
};

static void *ss_f5_target(int index)
{
    HMODULE mod = NULL;

    if (index < 0 || index >= 10) {
        return NULL;
    }
    mod = GetModuleHandleA(s_f5_specs[index].module);
    if (mod == NULL) {
        mod = LoadLibraryA(s_f5_specs[index].module);
    }
    if (mod == NULL) {
        return NULL;
    }
    return ss_hook_resolve_entry((void *)GetProcAddress(mod, s_f5_specs[index].symbol));
}

/* ---- 状态文件 ------------------------------------------------------------- */

static const char *ss_guard_status_path(char *buf, size_t cap)
{
    const char *log = g_ss_opts.log_path;
    const char *slash = NULL;
    const char *back = NULL;
    const char *sep = NULL;
    size_t dirlen = 0;

    if (buf == NULL || cap < 32u) {
        return NULL;
    }
    if (log != NULL && log[0] != '\0') {
        slash = strrchr(log, '/');
        back = strrchr(log, '\\');
        sep = (slash == NULL) ? back : ((back == NULL) ? slash : (slash > back ? slash : back));
        if (sep != NULL) {
            dirlen = (size_t)(sep - log) + 1u;
            if (dirlen + 32u >= cap) {
                dirlen = cap - 32u;
            }
            memcpy(buf, log, dirlen);
            buf[dirlen] = '\0';
            ss_strlcpy(buf + dirlen, "guards-native.status", cap - dirlen);
            return buf;
        }
    }
    ss_strlcpy(buf, "guards-native.status", cap);
    return buf;
}

void ss_guardhooks_write_status(void)
{
    char path[SS_MAX_PATH];
    FILE *fp = NULL;
    int hooks = 0;
    int i = 0;
    int jvl_native = s_jvl_installed ? 1 : 0;
    int inj_installed = 0;

    if (ss_guard_status_path(path, sizeof(path)) == NULL) {
        return;
    }
    if (s_getenv_installed) {
        hooks++;
    }
    for (i = 0; i < 10; i++) {
        if (s_f5_installed[i]) {
            hooks++;
        }
    }
    if (ss_attachguard_armed()) {
        hooks++;
    }
    inj_installed = (hooks >= 12) ? 1 : 0;
    if (hooks > s_peak_hooks) {
        s_peak_hooks = hooks;
    }
    if (jvl_native) {
        s_peak_jvl_installed = 1;
    }
    if (inj_installed) {
        s_peak_inj_installed = 1;
    }
    if (s_jvl_calls > s_peak_jvl_calls) {
        s_peak_jvl_calls = s_jvl_calls;
    }
    if (s_inj_calls > s_peak_inj_calls) {
        s_peak_inj_calls = s_inj_calls;
    }
    fp = ss_fopen_utf8(path, "wb");
    if (fp == NULL) {
        return;
    }
    {
        const char *state = (s_guard_disarmed || g_ss.shutting_down) ? "exited" : "running";
        fprintf(fp,
                "jvmtilock: mode=%s native=%s slots=47 calls=%lld recorded=%lld denied=%lld "
                "install=%s state=%s peakNative=%s peakCalls=%lld\n",
                ss_mode_of("jvmtilock.mode", SS_DEFAULT_JVMTILOCK_MODE),
                jvl_native ? "installed" : "not-installed",
                s_jvl_calls, s_jvl_recorded, s_jvl_denied,
                s_jvl_installed ? "ok" : (s_jvl_reason[0] != '\0' ? s_jvl_reason : "not-installed"),
                state, s_peak_jvl_installed ? "installed" : "not-installed", s_peak_jvl_calls);
        fprintf(fp,
                "injectguard: mode=%s native=%s points=12 injectApis=10 hooks=%d/12 "
                "report=%lld deny=%lld unknown=%lld exempt=%lld outofscope=%lld install=%s "
                "state=%s peakNative=%s peakHooks=%d peakCalls=%lld\n",
                ss_mode_of("injectguard", SS_DEFAULT_INJECTGUARD_MODE),
                inj_installed ? "installed" : "not-installed",
                hooks, s_inj_report, s_inj_deny, s_inj_unknown, s_inj_exempt, s_inj_outofscope,
                inj_installed ? "ok" : "partial",
                state, s_peak_inj_installed ? "installed" : "not-installed",
                s_peak_hooks, s_peak_inj_calls);
    }
    fclose(fp);
}

static DWORD WINAPI ss_guard_status_thread(LPVOID unused)
{
    (void)unused;
    while (!g_ss.shutting_down) {
        Sleep(1000);
        if (g_ss.shutting_down) {
            break;
        }
        ss_guardhooks_write_status();
    }
    return 0;
}

/* ---- 安装 / 卸载 ---------------------------------------------------------- */

int ss_guardhooks_arm(void)
{
    int i = 0;
    int installed_count = 0;
    void *getenv_target = NULL;
    char reason[128];

    if (s_armed || s_arm_attempted) {
        return s_armed;
    }
    s_arm_attempted = 1;
    s_jvl_arm_attempted = 1;
    s_jvl_env = g_ss.jvmti;

    /* F1：jvmtilock.mode=off = 不安装锁。其余档位安装 47 槽 wrapper（默认 report）。 */
    {
        const char *mode = ss_mode_of("jvmtilock.mode", SS_DEFAULT_JVMTILOCK_MODE);
        if (ss_mode_is_off(mode)) {
            s_jvl_reason[0] = '\0';
            ss_strlcpy(s_jvl_reason, "mode-off", sizeof(s_jvl_reason));
            ss_log_nolock(SS_LEVEL_INFO, "jvmtilock.install",
                          "ok=0 mode=off reason=mode-off action=noHook");
        } else if (ss_hook_jvmtilock_install(g_ss.jvmti, s_jvl_offsets, s_jvl_wrappers,
                                             s_jvl_orig, SS_JVL_COUNT, reason,
                                             sizeof(reason))) {
            s_jvl_installed = 1;
            s_jvl_arm_ok = 1;
            s_jvl_reason[0] = '\0';
            ss_jvmti_snapshot_refresh(g_ss.jvmti);
            ss_log_nolock(SS_LEVEL_INFO, "jvmtilock.install",
                          "ok=1 slots=%d native=installed mode=%s patch=atomic-slot",
                          SS_JVL_COUNT, mode);
        } else {
            s_jvl_installed = 0;
            ss_strlcpy(s_jvl_reason, reason[0] != '\0' ? reason : "install-failed",
                       sizeof(s_jvl_reason));
            ss_log_nolock(SS_LEVEL_ERROR, "jvmtilock.install",
                          "ok=0 slots=%d reason=%s action=failOpen",
                          SS_JVL_COUNT, s_jvl_reason);
        }
    }

    /* F5：GetEnv + 10 条注入 API；Agent_OnAttach 由 attachguard 的同一个 hook 覆盖。 */
    getenv_target = (void *)(*g_ss.jvm)->GetEnv;
    if (getenv_target != NULL
        && ss_hook_site_arm(&s_getenv_site, "get_env", getenv_target,
                            (void *)ss_det_GetEnv)) {
        s_getenv_installed = 1;
        installed_count++;
        ss_log_nolock(SS_LEVEL_INFO, "injectguard.install",
                      "ok=1 point=get_env target=jvm!GetEnv native=installed");
    } else {
        s_getenv_installed = 0;
        ss_log_nolock(SS_LEVEL_ERROR, "injectguard.install",
                      "ok=0 point=get_env target=jvm!GetEnv reason=%s action=failOpen",
                      getenv_target == NULL ? "target-not-found"
                                             : (s_getenv_site.reason[0] != '\0'
                                                    ? s_getenv_site.reason
                                                    : "install-failed"));
    }
    for (i = 0; i < 10; i++) {
        void *target = ss_f5_target(i);
        if (target != NULL
            && ss_hook_site_arm(&s_f5_sites[i], s_f5_specs[i].point, target,
                                s_f5_specs[i].detour)) {
            s_f5_installed[i] = 1;
            installed_count++;
            ss_log_nolock(SS_LEVEL_INFO, "injectguard.install",
                          "ok=1 point=%s target=%s!%s native=installed",
                          s_f5_specs[i].point, s_f5_specs[i].module, s_f5_specs[i].symbol);
        } else {
            s_f5_installed[i] = 0;
            ss_log_nolock(SS_LEVEL_ERROR, "injectguard.install",
                          "ok=0 point=%s target=%s!%s reason=%s action=failOpen",
                          s_f5_specs[i].point, s_f5_specs[i].module, s_f5_specs[i].symbol,
                          target == NULL ? "target-not-found"
                                         : (s_f5_sites[i].reason[0] != '\0'
                                                ? s_f5_sites[i].reason
                                                : "install-failed"));
        }
    }
    s_armed = 1;
    ss_log_nolock(SS_LEVEL_INFO, "injectguard.summary",
                  "installed=%d/11 agentOnAttach=%s covers=agent+10-inject-api+getenv",
                  installed_count, ss_attachguard_armed() ? "attached" : "not-installed");
    ss_guardhooks_write_status();
    s_status_thread = CreateThread(NULL, 0, ss_guard_status_thread, NULL, 0, NULL);
    if (s_status_thread != NULL) {
        CloseHandle(s_status_thread);
    }
    return installed_count > 0 ? 1 : 0;
}

void ss_guardhooks_disarm(const char *reason)
{
    int i = 0;

    if (s_jvl_installed) {
        ss_hook_jvmtilock_restore(g_ss.jvmti, s_jvl_offsets, s_jvl_orig, SS_JVL_COUNT);
        s_jvl_installed = 0;
        ss_jvmti_snapshot_refresh(g_ss.jvmti);
        ss_log_nolock(SS_LEVEL_INFO, "jvmtilock.disarm",
                      "reason=%s slotRestored=1 trampolineKept=1",
                      reason == NULL ? "unspecified" : reason);
    }
    if (s_getenv_installed) {
        ss_hook_site_restore(&s_getenv_site);
        s_getenv_installed = 0;
    }
    for (i = 0; i < 10; i++) {
        if (s_f5_installed[i]) {
            ss_hook_site_restore(&s_f5_sites[i]);
            s_f5_installed[i] = 0;
        }
    }
    s_armed = 0;
    s_guard_disarmed = 1;
    ss_guardhooks_write_status();
}

/* ---- 导出给自检夹具的纯判定/诊断 ---------------------------------------- */

SS_GUARD_EXPORT int ss_guard_selftest_inject_verdict(const char *point_id, const char *caller_name,
                                     const char *caller_path, const char *mode)
{
    char desc[512];
    int verdict = ss_classify_name_path(caller_name, caller_path, desc, sizeof(desc));
    const char *effective = mode == NULL ? "report" : mode;
    char lower[32];
    int deny = 0;

    ss_strlcpy(lower, effective, sizeof(lower));
    ss_guard_lower(lower);
    if (ss_mode_is_off(lower)) {
        return 6;
    }
    if (verdict == 0) {
        return 0;
    }
    if (verdict == 1) {
        return 1;
    }
    if (verdict == 2) {
        return 2;
    }
    if (verdict == 3) {
        return 3;
    }
    (void)point_id;
    deny = (strcmp(lower, "deny") == 0 || strcmp(lower, "enforce") == 0);
    return deny ? 5 : 4;
}

SS_GUARD_EXPORT int ss_guard_selftest_jvmtilock_verdict(const char *slot, const char *caller_name,
                                        const char *caller_path, const char *mode)
{
    char desc[512];
    int verdict = ss_classify_name_path(caller_name, caller_path, desc, sizeof(desc));
    char lower[32];
    const char *effective = mode == NULL ? "report" : mode;

    (void)slot;
    ss_strlcpy(lower, effective, sizeof(lower));
    ss_guard_lower(lower);
    if (verdict == 0 || verdict == 1 || verdict == 2) {
        return 0;
    }
    if (ss_mode_is_off(lower)) {
        return 3;
    }
    if (strcmp(lower, "report") == 0) {
        return 1;
    }
    return 2;
}

SS_GUARD_EXPORT int ss_guard_selftest_jvmtilock_selfcall(void)
{
    jint count = 0;
    jclass *classes = NULL;
    jvmtiError err;

    if (g_ss.jvmti == NULL) {
        return -1;
    }
    err = (*g_ss.jvmti)->GetLoadedClasses(g_ss.jvmti, &count, &classes);
    if (err == JVMTI_ERROR_NONE && classes != NULL) {
        (void)(*g_ss.jvmti)->Deallocate(g_ss.jvmti, (unsigned char *)classes);
    }
    return (int)err;
}

SS_GUARD_EXPORT int ss_guard_selftest_hookfail(void)
{
    ss_log_nolock(SS_LEVEL_WARN, "injectguard.install",
                  "ok=0 point=selftest reason=selftest-simulated action=failOpen");
    ss_log_nolock(SS_LEVEL_WARN, "jvmtilock.install",
                  "ok=0 slots=47 reason=selftest-simulated action=failOpen");
    return 0;
}

SS_GUARD_EXPORT void ss_guard_selftest_mark_self_thread(int on)
{
    ss_tls_self_set(on ? 1 : 0);
}

#else /* !_WIN32 */

int ss_guardhooks_arm(void)
{
    return 0;
}

void ss_guardhooks_disarm(const char *reason)
{
    (void)reason;
}

void ss_guardhooks_write_status(void)
{
}

int ss_guardhooks_on_agent_attach(const char *options, const char **verdict)
{
    (void)options;
    if (verdict != NULL) {
        *verdict = "unknown";
    }
    return 0;
}

SS_GUARD_EXPORT int ss_guard_selftest_inject_verdict(const char *point_id, const char *caller_name,
                                     const char *caller_path, const char *mode)
{
    (void)point_id;
    (void)caller_name;
    (void)caller_path;
    (void)mode;
    return 2;
}

SS_GUARD_EXPORT int ss_guard_selftest_jvmtilock_verdict(const char *slot, const char *caller_name,
                                        const char *caller_path, const char *mode)
{
    (void)slot;
    (void)caller_name;
    (void)caller_path;
    (void)mode;
    return 0;
}

SS_GUARD_EXPORT int ss_guard_selftest_jvmtilock_selfcall(void)
{
    return -1;
}

SS_GUARD_EXPORT int ss_guard_selftest_hookfail(void)
{
    return 0;
}

SS_GUARD_EXPORT void ss_guard_selftest_mark_self_thread(int on)
{
    (void)on;
}

#endif /* _WIN32 */
