/*
 * ss_util.c — 跨平台小工具实现
 *
 * 平台差异只在三个地方出现，且都用 #ifdef 收口：
 *   1) 文件路径 UTF-8 -> 宽字符（Windows 的 _wfopen 支持中文日志路径）；
 *   2) 当前线程 id（日志关联用，不是 Java 线程句柄）；
 *   3) 原子自增（MSVC 用 _InterlockedIncrement64，GCC/Clang 用 __sync_add_and_fetch）。
 */
#include "ss_util.h"
#include "ss_sha256.h"

#include <stdlib.h>
#include <string.h>
#include <time.h>

#ifdef _WIN32
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>
#include <intrin.h>
#else
#include <unistd.h>
#include <sys/types.h>
#include <sys/stat.h>
#include <errno.h>
#if defined(__linux__)
#include <sys/syscall.h>
#endif
#if defined(__APPLE__)
#include <pthread.h>
#endif
#endif

/* ------------------------------------------------------------------------- */
/* 字符串                                                                    */
/* ------------------------------------------------------------------------- */

size_t ss_strlcpy(char *dst, const char *src, size_t dst_size)
{
    size_t i = 0;

    if (dst == NULL || dst_size == 0) {
        return 0;
    }
    if (src == NULL) {
        dst[0] = '\0';
        return 0;
    }
    while (src[i] != '\0' && i + 1 < dst_size) {
        dst[i] = src[i];
        i++;
    }
    dst[i] = '\0';
    return i;
}

int ss_strcasecmp_ascii(const char *a, const char *b)
{
    unsigned char ca = 0;
    unsigned char cb = 0;

    if (a == NULL || b == NULL) {
        return (a == b) ? 0 : (a == NULL ? -1 : 1);
    }
    while (*a != '\0' || *b != '\0') {
        ca = (unsigned char)*a;
        cb = (unsigned char)*b;
        if (ca >= (unsigned char)'A' && ca <= (unsigned char)'Z') {
            ca = (unsigned char)(ca - (unsigned char)'A' + (unsigned char)'a');
        }
        if (cb >= (unsigned char)'A' && cb <= (unsigned char)'Z') {
            cb = (unsigned char)(cb - (unsigned char)'A' + (unsigned char)'a');
        }
        if (ca != cb) {
            return (ca < cb) ? -1 : 1;
        }
        a++;
        b++;
    }
    return 0;
}

void ss_ascii_lower(char *s)
{
    if (s == NULL) {
        return;
    }
    while (*s != '\0') {
        if (*s >= 'A' && *s <= 'Z') {
            *s = (char)(*s - 'A' + 'a');
        }
        s++;
    }
}

char *ss_trim(char *s)
{
    char *end = NULL;

    if (s == NULL) {
        return NULL;
    }
    while (*s == ' ' || *s == '\t' || *s == '\r' || *s == '\n') {
        s++;
    }
    end = s + strlen(s);
    while (end > s && (end[-1] == ' ' || end[-1] == '\t' || end[-1] == '\r' || end[-1] == '\n')) {
        end--;
    }
    *end = '\0';
    return s;
}

int ss_starts_with(const char *s, const char *prefix)
{
    size_t n = 0;

    if (s == NULL || prefix == NULL) {
        return 0;
    }
    n = strlen(prefix);
    if (n == 0) {
        return 1;
    }
    return strncmp(s, prefix, n) == 0;
}

void ss_hex_encode(const unsigned char *data, size_t len, char *out, size_t out_size)
{
    static const char HEX[] = "0123456789abcdef";
    size_t i = 0;
    size_t w = 0;

    if (out == NULL || out_size == 0) {
        return;
    }
    for (i = 0; i < len && w + 2 < out_size; i++) {
        out[w++] = HEX[(data[i] >> 4) & 0x0fu];
        out[w++] = HEX[data[i] & 0x0fu];
    }
    out[w] = '\0';
}

int ss_hex_equal(const char *a, const char *b)
{
    size_t i = 0;

    if (a == NULL || b == NULL) {
        return 0;
    }
    if (strlen(a) != 64u || strlen(b) != 64u) {
        return 0;
    }
    for (i = 0; i < 64u; i++) {
        unsigned char ca = (unsigned char)a[i];
        unsigned char cb = (unsigned char)b[i];
        if (ca >= 'A' && ca <= 'F') {
            ca = (unsigned char)(ca - 'A' + 'a');
        }
        if (cb >= 'A' && cb <= 'F') {
            cb = (unsigned char)(cb - 'A' + 'a');
        }
        if (ca != cb) {
            return 0;
        }
    }
    return 1;
}

void ss_sha256_hex_of(const void *data, size_t len, char out[SS_SHA256_HEX_SIZE])
{
    ss_sha256_hex(data, len, out);
}

void ss_dots_to_slashes(const char *in, char *out, size_t out_size)
{
    size_t i = 0;

    if (out == NULL || out_size == 0) {
        return;
    }
    if (in == NULL) {
        out[0] = '\0';
        return;
    }
    for (i = 0; in[i] != '\0' && i + 1 < out_size; i++) {
        out[i] = (in[i] == '.') ? '/' : in[i];
    }
    out[i] = '\0';
}

void ss_slashes_to_dots(const char *in, char *out, size_t out_size)
{
    size_t i = 0;

    if (out == NULL || out_size == 0) {
        return;
    }
    if (in == NULL) {
        out[0] = '\0';
        return;
    }
    for (i = 0; in[i] != '\0' && i + 1 < out_size; i++) {
        out[i] = (in[i] == '/') ? '.' : in[i];
    }
    out[i] = '\0';
}

void ss_name_to_signature(const char *name, char *out, size_t out_size)
{
    size_t i = 0;
    size_t n = 0;

    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';
    if (name == NULL) {
        return;
    }
    n = strlen(name);
    if (n >= 2 && name[0] == 'L' && name[n - 1] == ';') {
        ss_strlcpy(out, name, out_size);
        return;
    }
    if (n + 3 <= out_size) {
        out[0] = 'L';
        for (i = 0; i < n; i++) {
            out[i + 1] = (name[i] == '.') ? '/' : name[i];
        }
        out[n + 1] = ';';
        out[n + 2] = '\0';
    }
}

void ss_signature_to_dot(const char *signature, char *out, size_t out_size)
{
    size_t n = 0;

    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';
    if (signature == NULL || signature[0] == '\0') {
        return;
    }
    n = strlen(signature);
    if (n >= 2 && signature[0] == 'L' && signature[n - 1] == ';') {
        ss_slashes_to_dots(signature + 1, out, out_size);
        if (out_size >= 2) {
            size_t len = strlen(out);
            if (len >= 1 && out[len - 1] == ';') {
                out[len - 1] = '\0';
            }
        }
        return;
    }
    /* 基本类型 / 数组：原样输出（数组签名以 '[' 开头，调用方自行跳过） */
    ss_strlcpy(out, signature, out_size);
}

/* ------------------------------------------------------------------------- */
/* 数值/布尔                                                                 */
/* ------------------------------------------------------------------------- */

int ss_parse_int(const char *s, int default_value, int min_value, int max_value)
{
    char *end = NULL;
    long v = 0;

    if (s == NULL || s[0] == '\0') {
        return default_value;
    }
    v = strtol(s, &end, 10);
    if (end == s || (end != NULL && *end != '\0')) {
        return default_value;
    }
    if (v < (long)min_value) {
        return min_value;
    }
    if (v > (long)max_value) {
        return max_value;
    }
    return (int)v;
}

int ss_parse_bool(const char *s, int default_value)
{
    if (s == NULL || s[0] == '\0') {
        return default_value;
    }
    if (ss_strcasecmp_ascii(s, "1") == 0 || ss_strcasecmp_ascii(s, "on") == 0
        || ss_strcasecmp_ascii(s, "true") == 0 || ss_strcasecmp_ascii(s, "yes") == 0
        || ss_strcasecmp_ascii(s, "y") == 0) {
        return 1;
    }
    if (ss_strcasecmp_ascii(s, "0") == 0 || ss_strcasecmp_ascii(s, "off") == 0
        || ss_strcasecmp_ascii(s, "false") == 0 || ss_strcasecmp_ascii(s, "no") == 0
        || ss_strcasecmp_ascii(s, "n") == 0) {
        return 0;
    }
    return default_value;
}

/* ------------------------------------------------------------------------- */
/* 文件                                                                      */
/* ------------------------------------------------------------------------- */

FILE *ss_fopen_utf8(const char *path, const char *mode)
{
    if (path == NULL || mode == NULL) {
        return NULL;
    }
#ifdef _WIN32
    {
        wchar_t wpath[SS_MAX_PATH * 2];
        wchar_t wmode[16];
        int n = 0;

        n = MultiByteToWideChar(CP_UTF8, 0, path, -1, wpath,
                                (int)(sizeof(wpath) / sizeof(wpath[0])));
        if (n <= 0) {
            return NULL;
        }
        n = MultiByteToWideChar(CP_UTF8, 0, mode, -1, wmode,
                                (int)(sizeof(wmode) / sizeof(wmode[0])));
        if (n <= 0) {
            return NULL;
        }
        return _wfopen(wpath, wmode);
    }
#else
    return fopen(path, mode);
#endif
}

int ss_remove_utf8(const char *path)
{
    if (path == NULL) {
        return -1;
    }
#ifdef _WIN32
    {
        wchar_t wpath[SS_MAX_PATH * 2];
        int n = MultiByteToWideChar(CP_UTF8, 0, path, -1, wpath,
                                    (int)(sizeof(wpath) / sizeof(wpath[0])));
        if (n <= 0) {
            return -2;
        }
        return (_wremove(wpath) == 0) ? 0 : -3;
    }
#else
    return (remove(path) == 0) ? 0 : -3;
#endif
}

int ss_read_file_all(const char *path, size_t max_bytes,
                     unsigned char **out_data, size_t *out_len,
                     char *err, size_t err_size)
{
    FILE *f = NULL;
    long sz = 0;
    unsigned char *buf = NULL;
    size_t got = 0;

    if (out_data != NULL) {
        *out_data = NULL;
    }
    if (out_len != NULL) {
        *out_len = 0;
    }
    if (path == NULL || out_data == NULL || out_len == NULL) {
        if (err != NULL && err_size > 0) {
            ss_strlcpy(err, "invalid argument", err_size);
        }
        return -1;
    }

    f = ss_fopen_utf8(path, "rb");
    if (f == NULL) {
        if (err != NULL && err_size > 0) {
            ss_strlcpy(err, "open failed", err_size);
        }
        return -2;
    }
    if (fseek(f, 0L, SEEK_END) != 0) {
        fclose(f);
        if (err != NULL && err_size > 0) {
            ss_strlcpy(err, "seek(end) failed", err_size);
        }
        return -3;
    }
    sz = ftell(f);
    if (sz < 0) {
        fclose(f);
        if (err != NULL && err_size > 0) {
            ss_strlcpy(err, "ftell failed", err_size);
        }
        return -4;
    }
    if ((unsigned long long)sz > (unsigned long long)max_bytes) {
        fclose(f);
        if (err != NULL && err_size > 0) {
            ss_strlcpy(err, "file too large", err_size);
        }
        return -5;
    }
    if (fseek(f, 0L, SEEK_SET) != 0) {
        fclose(f);
        if (err != NULL && err_size > 0) {
            ss_strlcpy(err, "seek(begin) failed", err_size);
        }
        return -6;
    }

    buf = (unsigned char *)malloc((size_t)sz + 1u);
    if (buf == NULL) {
        fclose(f);
        if (err != NULL && err_size > 0) {
            ss_strlcpy(err, "out of memory", err_size);
        }
        return -7;
    }
    got = 0;
    if (sz > 0) {
        got = fread(buf, 1u, (size_t)sz, f);
        if (got != (size_t)sz) {
            free(buf);
            fclose(f);
            if (err != NULL && err_size > 0) {
                ss_strlcpy(err, "short read", err_size);
            }
            return -8;
        }
    }
    fclose(f);
    buf[got] = 0; /* 方便把同一缓冲当文本用；二进制方不用这个字节 */
    *out_data = buf;
    *out_len = got;
    return 0;
}

int ss_file_exists(const char *path)
{
    FILE *f = NULL;

    if (path == NULL || path[0] == '\0') {
        return 0;
    }
    f = ss_fopen_utf8(path, "rb");
    if (f == NULL) {
        return 0;
    }
    fclose(f);
    return 1;
}

/*
 * 递归创建目录。实现要点：
 *  - Windows：UTF-8 -> UTF-16 后用 CreateDirectoryW，逐段创建（已存在不算错）；
 *  - POSIX：逐段 mkdir，EEXIST 不算错；
 *  - 最后统一确认"目标确实是目录"，避免把同名文件当成目录成功。
 */
int ss_mkdir_p(const char *path)
{
    if (path == NULL || path[0] == '\0') {
        return -1;
    }
#ifdef _WIN32
    {
        wchar_t wpath[SS_MAX_PATH * 2];
        int n = 0;
        size_t i = 0;

        n = MultiByteToWideChar(CP_UTF8, 0, path, -1, wpath,
                                (int)(sizeof(wpath) / sizeof(wpath[0])));
        if (n <= 0) {
            return -2;
        }
        /* 从第 2 个字符开始扫描，跳过盘符（C:）与开头的 '/' ; 逐个分隔符建目录 */
        for (i = 1; wpath[i] != L'\0'; i++) {
            if (wpath[i] == L'/' || wpath[i] == L'\\') {
                wchar_t saved = wpath[i];
                wpath[i] = L'\0';
                if (wpath[0] != L'\0') {
                    DWORD attr = GetFileAttributesW(wpath);
                    if (attr == INVALID_FILE_ATTRIBUTES) {
                        if (!CreateDirectoryW(wpath, NULL)) {
                            DWORD e = GetLastError();
                            if (e != ERROR_ALREADY_EXISTS) {
                                wpath[i] = saved;
                                return -(int)e;
                            }
                        }
                    } else if (!(attr & FILE_ATTRIBUTE_DIRECTORY)) {
                        wpath[i] = saved;
                        return -3;
                    }
                }
                wpath[i] = saved;
            }
        }
        {
            DWORD attr = GetFileAttributesW(wpath);
            if (attr == INVALID_FILE_ATTRIBUTES) {
                if (!CreateDirectoryW(wpath, NULL)) {
                    DWORD e = GetLastError();
                    if (e != ERROR_ALREADY_EXISTS) {
                        return -(int)e;
                    }
                }
                attr = GetFileAttributesW(wpath);
            }
            if (attr == INVALID_FILE_ATTRIBUTES || !(attr & FILE_ATTRIBUTE_DIRECTORY)) {
                return -4;
            }
        }
        return 0;
    }
#else
    {
        char tmp[SS_MAX_PATH];
        size_t i = 0;
        size_t n = 0;

        n = strlen(path);
        if (n + 1 > sizeof(tmp)) {
            return -2;
        }
        memcpy(tmp, path, n + 1);
        for (i = 1; i <= n; i++) {
            if (tmp[i] == '/' || tmp[i] == '\0') {
                char saved = tmp[i];
                tmp[i] = '\0';
                if (tmp[0] != '\0' && mkdir(tmp, 0777) != 0 && errno != EEXIST) {
                    tmp[i] = saved;
                    return -(int)errno;
                }
                tmp[i] = saved;
            }
        }
        {
            struct stat st;
            if (stat(path, &st) != 0 || !S_ISDIR(st.st_mode)) {
                return -4;
            }
        }
        return 0;
    }
#endif
}

void ss_path_join(char *out, size_t out_size, const char *dir, const char *name)
{
    size_t len = 0;

    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';
    if (dir == NULL) {
        dir = "";
    }
    if (name == NULL) {
        name = "";
    }
    ss_strlcpy(out, dir, out_size);
    len = strlen(out);
    if (len > 0 && out[len - 1] != '/' && out[len - 1] != '\\') {
        if (len + 1 < out_size) {
            out[len] = '/';
            out[len + 1] = '\0';
        }
    }
    len = strlen(out);
    ss_strlcpy(out + len, name, out_size - len);
}

/* ------------------------------------------------------------------------- */
/* 时间 / 线程                                                               */
/* ------------------------------------------------------------------------- */

void ss_now_iso8601_utc(char *out, size_t out_size)
{
    int year = 1970;
    int mon = 1;
    int day = 1;
    int hour = 0;
    int min = 0;
    int sec = 0;
    long msec = 0;

    if (out == NULL || out_size == 0) {
        return;
    }
    out[0] = '\0';

#ifdef _WIN32
    /* Windows：GetSystemTime 直接给 UTC，避免依赖 C11 timespec_get 的可用性 */
    {
        SYSTEMTIME st;
        memset(&st, 0, sizeof(st));
        GetSystemTime(&st);
        year = (int)st.wYear;
        mon = (int)st.wMonth;
        day = (int)st.wDay;
        hour = (int)st.wHour;
        min = (int)st.wMinute;
        sec = (int)st.wSecond;
        msec = (long)st.wMilliseconds;
    }
#else
    /* POSIX：CLOCK_REALTIME + gmtime_r（macOS 10.12+ / Linux glibc 都支持） */
    {
        struct timespec ts;
        struct tm tmv;
        ts.tv_sec = 0;
        ts.tv_nsec = 0;
        if (clock_gettime(CLOCK_REALTIME, &ts) != 0) {
            ts.tv_sec = time(NULL);
            ts.tv_nsec = 0;
        }
        memset(&tmv, 0, sizeof(tmv));
        if (gmtime_r(&ts.tv_sec, &tmv) == NULL) {
            return;
        }
        year = tmv.tm_year + 1900;
        mon = tmv.tm_mon + 1;
        day = tmv.tm_mday;
        hour = tmv.tm_hour;
        min = tmv.tm_min;
        sec = tmv.tm_sec;
        msec = (long)(ts.tv_nsec / 1000000L);
    }
#endif

    if (msec < 0) {
        msec = 0;
    }
    if (msec > 999) {
        msec = 999;
    }

    /* 固定格式：YYYY-MM-DDTHH:MM:SS.mmmZ，共 24 字符 */
    snprintf(out, out_size, "%04d-%02d-%02dT%02d:%02d:%02d.%03ldZ",
             year, mon, day, hour, min, sec, msec);
}

unsigned long ss_current_thread_id(void)
{
#if defined(_WIN32)
    return (unsigned long)GetCurrentThreadId();
#elif defined(__linux__)
    return (unsigned long)syscall(SYS_gettid);
#elif defined(__APPLE__)
    return (unsigned long)(unsigned long long)(size_t)pthread_self();
#else
    return 0ul;
#endif
}

long long ss_now_ms(void)
{
#if defined(_WIN32)
    return (long long)GetTickCount64();
#else
    {
        struct timespec ts;
        ts.tv_sec = 0;
        ts.tv_nsec = 0;
#if defined(CLOCK_MONOTONIC)
        if (clock_gettime(CLOCK_MONOTONIC, &ts) != 0) {
            ts.tv_sec = time(NULL);
            ts.tv_nsec = 0;
        }
#else
        ts.tv_sec = time(NULL);
#endif
        return (long long)ts.tv_sec * 1000LL + (long long)(ts.tv_nsec / 1000000L);
    }
#endif
}

void ss_sleep_ms(unsigned int ms)
{
    if (ms == 0u) {
        return;
    }
#if defined(_WIN32)
    Sleep((DWORD)ms);
#else
    {
        struct timespec req;
        req.tv_sec = (time_t)(ms / 1000u);
        req.tv_nsec = (long)((ms % 1000u) * 1000000u);
        /* nanosleep 可能被信号打断：EINTR 时继续睡剩余时间 */
        while (nanosleep(&req, &req) != 0 && errno == EINTR) {
            /* retry */
        }
    }
#endif
}

/* ------------------------------------------------------------------------- */
/* 原子计数                                                                  */
/* ------------------------------------------------------------------------- */

long long ss_atomic_inc64(volatile long long *p)
{
#if defined(_MSC_VER)
    return (long long)_InterlockedIncrement64((volatile __int64 *)p);
#elif defined(__GNUC__) || defined(__clang__)
    return __sync_add_and_fetch(p, 1LL);
#else
    /* 没有原子内建时的最后退路：仅限单线程初始化阶段会走到，热路径不用 */
    return ++(*p);
#endif
}
