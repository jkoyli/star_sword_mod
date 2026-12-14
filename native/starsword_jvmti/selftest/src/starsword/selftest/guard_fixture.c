/*
 * P4 Native Hook v1 离线夹具（只用于 selftest，不编进 agent DLL）。
 * 通过 JNI 方法真实调用 GetEnv / 注入 API，并调用 agent 导出的纯判定函数。
 */
#include <jni.h>
#include <jvmti.h>
#include <windows.h>
#include <stdio.h>
#include <string.h>

typedef int (*ss_selfcall_fn)(void);
typedef int (*ss_hookfail_fn)(void);
typedef void (*ss_mark_fn)(int);
typedef int (*ss_inject_verdict_fn)(const char *, const char *, const char *, const char *);
typedef int (*ss_jvl_verdict_fn)(const char *, const char *, const char *, const char *);

static void *fixture_export(const char *name)
{
    HMODULE mod = GetModuleHandleA("starsword_jvmti.dll");
    if (mod == NULL) {
        return NULL;
    }
    return (void *)GetProcAddress(mod, name);
}

static void *fixture_export_lazy(const char *name)
{
    HMODULE mod = GetModuleHandleA("starsword_jvmti.dll");
    if (mod == NULL) {
        mod = LoadLibraryA("starsword_jvmti.dll");
    }
    if (mod == NULL) {
        return NULL;
    }
    return (void *)GetProcAddress(mod, name);
}

static int fixture_str_call(const char *export_name, const char *a, const char *b,
                            const char *c, const char *d)
{
    typedef int (*fn)(const char *, const char *, const char *, const char *);
    fn f = (fn)fixture_export_lazy(export_name);
    if (f == NULL) {
        return -999;
    }
    return f(a, b, c, d);
}

static int fixture_int_call(const char *export_name)
{
    int (*f)(void) = (int (*)(void))fixture_export_lazy(export_name);
    if (f == NULL) {
        return -998;
    }
    return f();
}

static void fixture_mark_thread(int on)
{
    void (*f)(int) = (void (*)(int))fixture_export_lazy("ss_guard_selftest_mark_self_thread");
    if (f != NULL) {
        f(on);
    }
}

static jint bridge_getenv(JNIEnv *env)
{
    JavaVM *vm = NULL;
    jvmtiEnv *jvmti = NULL;
    jint rc;

    if ((*env)->GetJavaVM(env, &vm) != JNI_OK || vm == NULL) {
        return -1000;
    }
    rc = (*vm)->GetEnv(vm, (void **)&jvmti, JVMTI_VERSION_1_2);
    return (jint)rc;
}

JNIEXPORT jint JNICALL Java_starsword_selftest_GuardFixture_getEnvCall(JNIEnv *env, jclass cls)
{
    (void)cls;
    return bridge_getenv(env);
}

static VOID WINAPI fixture_noop_apc(ULONG_PTR unused)
{
    (void)unused;
}

static int fixture_call_apc(void)
{
    return QueueUserAPC(fixture_noop_apc, GetCurrentThread(), 0) ? 1 : 0;
}

static int fixture_call_apc_unknown(void)
{
    typedef DWORD(WINAPI *queue_fn)(PAPCFUNC, HANDLE, ULONG_PTR);
    unsigned char code[32];
    void *mem = NULL;
    queue_fn target = (queue_fn)GetProcAddress(GetModuleHandleA("kernel32.dll"),
                                               "QueueUserAPC");
    DWORD (*stub)(PAPCFUNC, HANDLE, ULONG_PTR);

    if (target == NULL) {
        return -1;
    }
    mem = VirtualAlloc(NULL, 4096, MEM_COMMIT | MEM_RESERVE, PAGE_EXECUTE_READWRITE);
    if (mem == NULL) {
        return -2;
    }
    memset(code, 0, sizeof(code));
    /* sub rsp,0x28 ; mov rax, target ; call rax ; add rsp,0x28 ; ret
     * 保持 Windows x64 的 16 字节调用对齐，同时调用点仍在“未知模块”里。 */
    code[0] = 0x48;
    code[1] = 0x83;
    code[2] = 0xEC;
    code[3] = 0x28;
    code[4] = 0x48;
    code[5] = 0xB8;
    memcpy(code + 6, &target, sizeof(target));
    code[14] = 0xFF;
    code[15] = 0xD0;
    code[16] = 0x48;
    code[17] = 0x83;
    code[18] = 0xC4;
    code[19] = 0x28;
    code[20] = 0xC3;
    memcpy(mem, code, 21);
    FlushInstructionCache(GetCurrentProcess(), mem, 21);
    stub = (DWORD (*)(PAPCFUNC, HANDLE, ULONG_PTR))mem;
    {
        int ok = stub(fixture_noop_apc, GetCurrentThread(), 0) ? 1 : 0;
        VirtualFree(mem, 0, MEM_RELEASE);
        return ok;
    }
}

JNIEXPORT jint JNICALL Java_starsword_selftest_GuardFixture_queueUserApc(JNIEnv *env, jclass cls)
{
    (void)env;
    (void)cls;
    return fixture_call_apc();
}

JNIEXPORT jint JNICALL Java_starsword_selftest_GuardFixture_unknownQueueUserApc(JNIEnv *env,
                                                                                jclass cls)
{
    (void)env;
    (void)cls;
    return fixture_call_apc_unknown();
}

JNIEXPORT jint JNICALL Java_starsword_selftest_GuardFixture_secondEnvLoadedClasses(JNIEnv *env,
                                                                                   jclass cls)
{
    JavaVM *vm = NULL;
    jvmtiEnv *jvmti = NULL;
    jint rc;
    jint count = 0;
    jclass *classes = NULL;
    jvmtiError err;

    (void)cls;
    if ((*env)->GetJavaVM(env, &vm) != JNI_OK || vm == NULL) {
        return -1000;
    }
    rc = (*vm)->GetEnv(vm, (void **)&jvmti, JVMTI_VERSION_1_2);
    if (rc != JNI_OK || jvmti == NULL) {
        return -1001;
    }
    err = (*jvmti)->GetLoadedClasses(jvmti, &count, &classes);
    if (err == JVMTI_ERROR_NONE && classes != NULL) {
        (void)(*jvmti)->Deallocate(jvmti, (unsigned char *)classes);
    }
    return (jint)err;
}

JNIEXPORT jint JNICALL Java_starsword_selftest_GuardFixture_selfEnvCall(JNIEnv *env, jclass cls)
{
    (void)env;
    (void)cls;
    return fixture_int_call("ss_guard_selftest_jvmtilock_selfcall");
}

static jint fixture_str_call_jni(JNIEnv *env, jclass cls, jstring point, jstring name,
                                 jstring path, jstring mode, const char *export_name)
{
    const char *a = point != NULL ? (*env)->GetStringUTFChars(env, point, NULL) : "";
    const char *b = name != NULL ? (*env)->GetStringUTFChars(env, name, NULL) : "";
    const char *c = path != NULL ? (*env)->GetStringUTFChars(env, path, NULL) : "";
    const char *d = mode != NULL ? (*env)->GetStringUTFChars(env, mode, NULL) : "";
    int rc = fixture_str_call(export_name, a, b, c, d);

    (void)cls;
    if (point != NULL) {
        (*env)->ReleaseStringUTFChars(env, point, a);
    }
    if (name != NULL) {
        (*env)->ReleaseStringUTFChars(env, name, b);
    }
    if (path != NULL) {
        (*env)->ReleaseStringUTFChars(env, path, c);
    }
    if (mode != NULL) {
        (*env)->ReleaseStringUTFChars(env, mode, d);
    }
    return (jint)rc;
}

JNIEXPORT jint JNICALL Java_starsword_selftest_GuardFixture_injectVerdict(
    JNIEnv *env, jclass cls, jstring point, jstring name, jstring path, jstring mode)
{
    return fixture_str_call_jni(env, cls, point, name, path, mode,
                                "ss_guard_selftest_inject_verdict");
}

JNIEXPORT jint JNICALL Java_starsword_selftest_GuardFixture_jvlVerdict(
    JNIEnv *env, jclass cls, jstring point, jstring name, jstring path, jstring mode)
{
    return fixture_str_call_jni(env, cls, point, name, path, mode,
                                "ss_guard_selftest_jvmtilock_verdict");
}

JNIEXPORT void JNICALL Java_starsword_selftest_GuardFixture_markSelfThread(
    JNIEnv *env, jclass cls, jboolean on)
{
    (void)env;
    (void)cls;
    fixture_mark_thread(on ? 1 : 0);
}

JNIEXPORT jint JNICALL Java_starsword_selftest_GuardFixture_hookFail(JNIEnv *env, jclass cls)
{
    (void)env;
    (void)cls;
    return fixture_int_call("ss_guard_selftest_hookfail");
}
