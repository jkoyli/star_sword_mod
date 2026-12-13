/*
 * tools/hotkey/hotkey.c —— OS 级 panic 热键（Win32 控制台小程序，独立进程）
 *
 * 职责边界（刻意做得极小）：
 *   1) 只调用 RegisterHotKey 识别一次按键组合；
 *   2) 命中后只向 nativecmd 目录写一条命令文件：
 *        第 1 行  pid=<本进程 pid>
 *        第 2 行  panic
 *      文件名 <seq>.cmd.tsv，先写 .tmp 再 MoveFileEx 原子改名；
 *   3) 不读游戏内存、不注入、不 attach、不修改游戏目录里的其它文件。
 *
 * 构建：见同目录 build-hotkey.ps1（本机离线 MinGW）。
 * 协议：见同目录 README.md 与 docs/dispatch.md「native 命令通道」。
 *
 * 注意：源码 UTF-8（中文注释），标识符与所有运行期输出均为 ASCII，避免控制台代码页问题。
 *       路径按本机 ANSI 代码页解释；本工具的使用场景（游戏目录、nativecmd 目录）通常是 ASCII。
 */

#define __USE_MINGW_ANSI_STDIO 1

#define WIN32_LEAN_AND_MEAN
#ifndef _WIN32_WINNT
#define _WIN32_WINNT 0x0601 /* Win7+：MOD_NOREPEAT / GetFileSizeEx 等 */
#endif

#include <windows.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <ctype.h>
#include <errno.h>
#include <limits.h>
#include <stdarg.h>

#ifndef MOD_NOREPEAT
#define MOD_NOREPEAT 0x4000
#endif

#define HOTKEY_ID 1
#define HOTKEY_ID_TOGGLE 2
#define PATH_CAP 1024
#define BODY_CAP 256

static volatile LONG g_stop = 0;
static const char *g_combo_text = "ctrl+alt+shift+f9";
static const char *g_combo2_text = "ctrl+alt+shift+f10";

/* ------------------------------------------------------------------ */
/* 小工具                                                              */
/* ------------------------------------------------------------------ */

static void err_line(const char *fmt, ...) {
    va_list ap;
    va_start(ap, fmt);
    vfprintf(stderr, fmt, ap);
    va_end(ap);
    fflush(stderr);
}

/* 既写 stderr，也写调试器（命中记录），保证无控制台时也能被 DebugView 看到。 */
static void hit_line(const char *fmt, ...) {
    char buf[PATH_CAP + 256];
    va_list ap;
    va_start(ap, fmt);
    vsnprintf(buf, sizeof(buf), fmt, ap);
    va_end(ap);
    fprintf(stderr, "%s\n", buf);
    fflush(stderr);
    OutputDebugStringA(buf);
    OutputDebugStringA("\r\n");
}

static char *xstrdup(const char *s) {
    size_t n = strlen(s) + 1;
    char *p = (char *)malloc(n);
    if (p != NULL) {
        memcpy(p, s, n);
    }
    return p;
}

static int is_directory(const char *path) {
    DWORD attrs = GetFileAttributesA(path);
    return attrs != INVALID_FILE_ATTRIBUTES && (attrs & FILE_ATTRIBUTE_DIRECTORY) != 0;
}

static int ensure_one_dir(const char *path) {
    if (CreateDirectoryA(path, NULL)) {
        return 1;
    }
    {
        DWORD code = GetLastError();
        if (code == ERROR_ALREADY_EXISTS && is_directory(path)) {
            return 1;
        }
        err_line("hotkey.error mkdir path=%s code=%lu\n", path, (unsigned long)code);
    }
    return 0;
}

/* 逐级创建目录（等价 mkdir -p）；失败时打印具体路径与 Win32 错误码。 */
static int ensure_dir(const char *dir) {
    char tmp[PATH_CAP];
    size_t len = strlen(dir);
    char *p;

    if (len == 0 || len >= sizeof(tmp)) {
        err_line("hotkey.error dir-invalid path=%s\n", dir == NULL ? "(null)" : dir);
        return 0;
    }
    memcpy(tmp, dir, len + 1);
    for (p = tmp; *p != '\0'; ++p) {
        if (*p == '/') {
            *p = '\\';
        }
    }
    while (len > 3 && tmp[len - 1] == '\\') {
        tmp[--len] = '\0';
    }
    if (is_directory(tmp)) {
        return 1;
    }
    /* 跳过盘符（C:）与开头的分隔符，逐段创建。 */
    for (p = tmp + 1; *p != '\0'; ++p) {
        if (*p == '\\') {
            *p = '\0';
            if (!ensure_one_dir(tmp)) {
                return 0;
            }
            *p = '\\';
        }
    }
    return ensure_one_dir(tmp);
}

static int join_path(char *out, size_t cap, const char *dir, const char *name) {
    size_t dl = strlen(dir);
    int need_sep = dl > 0 && dir[dl - 1] != '\\' && dir[dl - 1] != '/';
    int n = snprintf(out, cap, "%s%s%s", dir, need_sep ? "\\" : "", name);
    if (n < 0 || (size_t)n >= cap) {
        err_line("hotkey.error path-too-long dir=%s name=%s\n", dir, name);
        return 0;
    }
    return 1;
}

/* ------------------------------------------------------------------ */
/* 序号：扫描目录内 <数字>.cmd.tsv / <数字>.res.tsv（以及遗留 .tmp）取 max+1 */
/* ------------------------------------------------------------------ */

static int suffix_is(const char *s, const char *suffix) {
    return _stricmp(s, suffix) == 0;
}

static int sequence_of(const char *name, unsigned long long *value) {
    const char *dot = strchr(name, '.');
    const char *p;
    char *end = NULL;
    unsigned long long v;

    if (dot == NULL || dot == name) {
        return 0;
    }
    for (p = name; p < dot; ++p) {
        if (!isdigit((unsigned char)*p)) {
            return 0;
        }
    }
    if (!suffix_is(dot, ".cmd.tsv") &&
        !suffix_is(dot, ".res.tsv") &&
        !suffix_is(dot, ".cmd.tsv.tmp")) {
        return 0;
    }
    errno = 0;
    v = _strtoui64(name, &end, 10);
    if (errno != 0 || end != dot) {
        return 0;
    }
    *value = v;
    return 1;
}

static int next_sequence(const char *dir, unsigned long long *out) {
    char pattern[PATH_CAP];
    WIN32_FIND_DATAA fd;
    HANDLE handle;
    unsigned long long max = 0;
    unsigned long long value = 0;

    if (!join_path(pattern, sizeof(pattern), dir, "*")) {
        return 0;
    }
    handle = FindFirstFileA(pattern, &fd);
    if (handle == INVALID_HANDLE_VALUE) {
        DWORD code = GetLastError();
        if (code == ERROR_FILE_NOT_FOUND) {
            *out = 1;
            return 1;
        }
        err_line("hotkey.error scan dir=%s code=%lu\n", dir, (unsigned long)code);
        return 0;
    }
    do {
        if ((fd.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) != 0) {
            continue;
        }
        if (sequence_of(fd.cFileName, &value) && value > max) {
            max = value;
        }
    } while (FindNextFileA(handle, &fd));
    FindClose(handle);

    if (max >= ULLONG_MAX - 1ULL) {
        err_line("hotkey.error seq-overflow max=%llu\n", max);
        return 0;
    }
    *out = max + 1ULL;
    return 1;
}

/* ------------------------------------------------------------------ */
/* 写命令文件：<seq>.cmd.tsv.tmp -> MoveFileEx -> <seq>.cmd.tsv         */
/* 返回 0 成功；1 序号被占用（调用方重扫重试）；-1 真失败              */
/* ------------------------------------------------------------------ */

static int write_one(const char *dir, unsigned long long seq,
                     const char *command,
                     char *final_path, size_t final_cap,
                     char *body, size_t body_cap) {
    char name[64];
    char tmp_name[80];
    char tmp_path[PATH_CAP];
    HANDLE handle;
    DWORD written = 0;
    int n;

    n = snprintf(name, sizeof(name), "%llu.cmd.tsv", seq);
    if (n < 0 || (size_t)n >= sizeof(name)) {
        err_line("hotkey.error name-too-long seq=%llu\n", seq);
        return -1;
    }
    if (!join_path(final_path, final_cap, dir, name)) {
        return -1;
    }
    /* 目标已存在：绝不覆盖，交给调用方重新取号。 */
    if (GetFileAttributesA(final_path) != INVALID_FILE_ATTRIBUTES) {
        return 1;
    }
    n = snprintf(tmp_name, sizeof(tmp_name), "%s.tmp", name);
    if (n < 0 || (size_t)n >= sizeof(tmp_name)) {
        err_line("hotkey.error tmp-name-too-long seq=%llu\n", seq);
        return -1;
    }
    if (!join_path(tmp_path, sizeof(tmp_path), dir, tmp_name)) {
        return -1;
    }

    /* CREATE_NEW：绝不覆盖已有 .tmp；冲突时让调用方换号。 */
    handle = CreateFileA(tmp_path, GENERIC_WRITE, 0, NULL, CREATE_NEW,
                         FILE_ATTRIBUTE_NORMAL, NULL);
    if (handle == INVALID_HANDLE_VALUE) {
        DWORD code = GetLastError();
        if (code == ERROR_FILE_EXISTS || code == ERROR_ALREADY_EXISTS) {
            return 1;
        }
        err_line("hotkey.error create tmp=%s code=%lu\n", tmp_path, (unsigned long)code);
        return -1;
    }

    n = snprintf(body, body_cap, "pid=%lu\n%s\n",
                 (unsigned long)GetCurrentProcessId(),
                 (command == NULL ? "" : command));
    if (n < 0 || (size_t)n >= body_cap) {
        err_line("hotkey.error body-too-long\n");
        CloseHandle(handle);
        DeleteFileA(tmp_path);
        return -1;
    }
    if (!WriteFile(handle, body, (DWORD)n, &written, NULL) || written != (DWORD)n) {
        DWORD code = GetLastError();
        err_line("hotkey.error write tmp=%s code=%lu\n", tmp_path, (unsigned long)code);
        CloseHandle(handle);
        DeleteFileA(tmp_path);
        return -1;
    }
    if (!FlushFileBuffers(handle)) {
        DWORD code = GetLastError();
        err_line("hotkey.error flush tmp=%s code=%lu\n", tmp_path, (unsigned long)code);
        CloseHandle(handle);
        DeleteFileA(tmp_path);
        return -1;
    }
    CloseHandle(handle);

    /* 落位前再查一次：若其它写者抢先建了同名目标，换号，不覆盖。 */
    if (GetFileAttributesA(final_path) != INVALID_FILE_ATTRIBUTES) {
        DeleteFileA(tmp_path);
        return 1;
    }
    if (!MoveFileExA(tmp_path, final_path,
                     MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)) {
        DWORD code = GetLastError();
        DeleteFileA(tmp_path);
        err_line("hotkey.error move tmp=%s target=%s code=%lu\n",
                 tmp_path, final_path, (unsigned long)code);
        return -1;
    }
    return 0;
}

static int publish_command(const char *dir, const char *command,
                           char *final_path, size_t final_cap,
                           char *body, size_t body_cap,
                           unsigned long long *seq_out) {
    int attempt;
    /* 序号冲突（游戏侧并发提交）时重扫重试；最多 32 次。 */
    for (attempt = 0; attempt < 32; ++attempt) {
        unsigned long long seq = 0;
        int rc;
        if (!next_sequence(dir, &seq)) {
            return -1;
        }
        rc = write_one(dir, seq, command, final_path, final_cap, body, body_cap);
        if (rc == 0) {
            *seq_out = seq;
            return 0;
        }
        if (rc < 0) {
            return -1;
        }
    }
    err_line("hotkey.error seq-retry-exhausted dir=%s\n", dir);
    return -1;
}

/* ------------------------------------------------------------------ */
/* 自测：读回文件，校验 UTF-8 无 BOM、首行 pid、第二行 panic           */
/* ------------------------------------------------------------------ */

static int validate_command_file(const char *path, const char *expected,
                                 unsigned long long *size_out) {
    HANDLE handle;
    LARGE_INTEGER size;
    char buf[256];
    DWORD got = 0;
    int ok = 0;
    size_t expected_len = strlen(expected);

    handle = CreateFileA(path, GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_WRITE,
                         NULL, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, NULL);
    if (handle == INVALID_HANDLE_VALUE) {
        err_line("hotkey.error selftest-open path=%s code=%lu\n",
                 path, (unsigned long)GetLastError());
        return 0;
    }
    if (!GetFileSizeEx(handle, &size)) {
        err_line("hotkey.error selftest-size path=%s\n", path);
        goto done;
    }
    if (size.QuadPart <= 0 || size.QuadPart > (LONGLONG)sizeof(buf)) {
        err_line("hotkey.error selftest-size path=%s bytes=%lld\n",
                 path, (long long)size.QuadPart);
        goto done;
    }
    if (!ReadFile(handle, buf, (DWORD)sizeof(buf), &got, NULL)) {
        err_line("hotkey.error selftest-read path=%s\n", path);
        goto done;
    }
    if (got != (DWORD)size.QuadPart) {
        err_line("hotkey.error selftest-short-read path=%s got=%lu\n",
                 path, (unsigned long)got);
        goto done;
    }
    if (got >= 3 && (unsigned char)buf[0] == 0xEF &&
        (unsigned char)buf[1] == 0xBB && (unsigned char)buf[2] == 0xBF) {
        err_line("hotkey.error selftest-bom path=%s\n", path);
        goto done;
    }
    if (got != (DWORD)expected_len || memcmp(buf, expected, expected_len) != 0) {
        err_line("hotkey.error selftest-format path=%s want=%lu got=%lu\n",
                 path, (unsigned long)expected_len, (unsigned long)got);
        goto done;
    }
    if (size_out != NULL) {
        *size_out = (unsigned long long)got;
    }
    ok = 1;

done:
    CloseHandle(handle);
    return ok;
}

static int self_test(const char *dir, const char *toggle_command) {
    char final_path[PATH_CAP];
    char body[BODY_CAP];
    char toggle_path[PATH_CAP];
    char toggle_body[BODY_CAP];
    unsigned long long seq = 0;
    unsigned long long toggle_seq = 0;
    unsigned long long size = 0;

    printf("self-test: dir=%s\n", dir);
    if (!ensure_dir(dir)) {
        printf("self-test: fail reason=dir\n");
        return 1;
    }
    if (publish_command(dir, "panic", final_path, sizeof(final_path),
                        body, sizeof(body), &seq) != 0) {
        printf("self-test: fail reason=write\n");
        return 1;
    }
    printf("self-test: seq=%llu\n", seq);
    printf("self-test: file=%s\n", final_path);
    printf("self-test: bytes=%lu\n", (unsigned long)strlen(body));
    printf("self-test: content:\n%s", body);
    if (!validate_command_file(final_path, body, &size)) {
        printf("self-test: fail reason=format\n");
        return 1;
    }
    printf("self-test: format=ok size=%llu bom=none\n", size);
    printf("hotkey.hit combo=%s file=%s\n", g_combo_text, final_path);

    if (toggle_command != NULL && *toggle_command != '\0') {
        if (publish_command(dir, toggle_command, toggle_path, sizeof(toggle_path),
                            toggle_body, sizeof(toggle_body), &toggle_seq) != 0) {
            printf("self-test: fail reason=toggle-write\n");
            return 1;
        }
        printf("self-test: toggle_seq=%llu\n", toggle_seq);
        printf("self-test: toggle_file=%s\n", toggle_path);
        printf("self-test: toggle_content:\n%s", toggle_body);
        if (!validate_command_file(toggle_path, toggle_body, &size)) {
            printf("self-test: fail reason=toggle-format\n");
            return 1;
        }
        printf("self-test: toggle_format=ok\n");
        printf("hotkey.hit combo=%s file=%s\n", g_combo2_text, toggle_path);
    }
    printf("self-test: ok\n");
    return 0;
}

/* ------------------------------------------------------------------ */
/* 组合键解析：ctrl/alt/shift/win + F1..F24 或单字母/单数字            */
/* ------------------------------------------------------------------ */

static int parse_combo(const char *raw, UINT *mods_out, UINT *vk_out,
                       char *canon, size_t canon_cap) {
    char *copy;
    char *token;
    UINT mods = 0;
    UINT vk = 0;
    int key_count = 0;
    int failed = 0;

    if (raw == NULL || *raw == '\0') {
        err_line("hotkey.error combo-empty\n");
        return 0;
    }
    copy = xstrdup(raw);
    if (copy == NULL) {
        err_line("hotkey.error oom\n");
        return 0;
    }
    for (token = strtok(copy, "+;, "); token != NULL; token = strtok(NULL, "+;, ")) {
        if (_stricmp(token, "ctrl") == 0 || _stricmp(token, "control") == 0) {
            mods |= MOD_CONTROL;
        } else if (_stricmp(token, "alt") == 0) {
            mods |= MOD_ALT;
        } else if (_stricmp(token, "shift") == 0) {
            mods |= MOD_SHIFT;
        } else if (_stricmp(token, "win") == 0 || _stricmp(token, "windows") == 0 ||
                   _stricmp(token, "super") == 0 || _stricmp(token, "meta") == 0) {
            mods |= MOD_WIN;
        } else {
            size_t len = strlen(token);
            if (len == 1 && isalpha((unsigned char)token[0])) {
                vk = (UINT)toupper((unsigned char)token[0]);
                key_count++;
            } else if (len == 1 && isdigit((unsigned char)token[0])) {
                vk = (UINT)(token[0]); /* '0'..'9' 的 VK 就是字符本身 */
                key_count++;
            } else if (len >= 2 && len <= 3 &&
                       (token[0] == 'f' || token[0] == 'F') &&
                       isdigit((unsigned char)token[1]) &&
                       (len == 2 || isdigit((unsigned char)token[2]))) {
                int num = atoi(token + 1);
                if (num >= 1 && num <= 24) {
                    vk = (UINT)(VK_F1 + num - 1);
                    key_count++;
                } else {
                    err_line("hotkey.error combo-key-range token=%s\n", token);
                    failed = 1;
                    break;
                }
            } else {
                err_line("hotkey.error combo-token token=%s\n", token);
                failed = 1;
                break;
            }
        }
    }
    free(copy);

    if (failed) {
        return 0;
    }
    if (mods == 0) {
        err_line("hotkey.error combo-needs-modifier raw=%s\n", raw);
        return 0;
    }
    if (key_count != 1) {
        err_line("hotkey.error combo-key-count raw=%s count=%d\n", raw, key_count);
        return 0;
    }
    if (canon != NULL && canon_cap > 0) {
        char key[16];
        if (vk >= VK_F1 && vk <= VK_F24) {
            snprintf(key, sizeof(key), "f%u", (unsigned)(vk - VK_F1 + 1));
        } else if (vk >= 'A' && vk <= 'Z') {
            key[0] = (char)tolower((int)vk);
            key[1] = '\0';
        } else {
            snprintf(key, sizeof(key), "%c", (int)vk);
        }
        snprintf(canon, canon_cap, "%s%s%s%s%s",
                 (mods & MOD_CONTROL) ? "ctrl+" : "",
                 (mods & MOD_ALT) ? "alt+" : "",
                 (mods & MOD_SHIFT) ? "shift+" : "",
                 (mods & MOD_WIN) ? "win+" : "",
                 key);
    }
    *mods_out = mods;
    *vk_out = vk;
    return 1;
}

/* ------------------------------------------------------------------ */
/* 运行时：消息循环 + 父进程监视                                      */
/* ------------------------------------------------------------------ */

static BOOL WINAPI console_ctrl_handler(DWORD type) {
    (void)type;
    InterlockedExchange(&g_stop, 1L);
    return TRUE;
}

static int run_hotkey(const char *dir, UINT mods, UINT vk,
                      const char *combo,
                      UINT mods2, UINT vk2, const char *combo2,
                      const char *toggle_command,
                      DWORD parent_pid) {
    HANDLE parent = NULL;
    int rc = 0;

    if (!ensure_dir(dir)) {
        return 1;
    }
    if (parent_pid != 0) {
        parent = OpenProcess(SYNCHRONIZE, FALSE, parent_pid);
        if (parent == NULL) {
            err_line("hotkey.error parent pid=%lu code=%lu\n",
                     (unsigned long)parent_pid, (unsigned long)GetLastError());
            return 1;
        }
        if (WaitForSingleObject(parent, 0) == WAIT_OBJECT_0) {
            err_line("hotkey.parent.gone pid=%lu\n", (unsigned long)parent_pid);
            CloseHandle(parent);
            return 0;
        }
    }

    if (!SetConsoleCtrlHandler(console_ctrl_handler, TRUE)) {
        err_line("hotkey.warn ctrl-handler code=%lu\n", (unsigned long)GetLastError());
    }
    /* MOD_NOREPEAT：按住不放只触发一次，避免刷屏/刷命令文件。 */
    if (!RegisterHotKey(NULL, HOTKEY_ID, mods | MOD_NOREPEAT, vk)) {
        DWORD code = GetLastError();
        err_line("hotkey.error register combo=%s code=%lu%s\n", combo,
                 (unsigned long)code,
                 code == ERROR_HOTKEY_ALREADY_REGISTERED
                     ? " (already-registered-by-another-process)" : "");
        if (parent != NULL) {
            CloseHandle(parent);
        }
        return 1;
    }

    if (!RegisterHotKey(NULL, HOTKEY_ID_TOGGLE, mods2 | MOD_NOREPEAT, vk2)) {
        DWORD code = GetLastError();
        err_line("hotkey.error register-toggle combo=%s code=%lu\n", combo2,
                 (unsigned long)code);
        UnregisterHotKey(NULL, HOTKEY_ID);
        if (parent != NULL) {
            CloseHandle(parent);
        }
        return 1;
    }

    err_line("hotkey.start pid=%lu dir=%s combo=%s combo2=%s parent=%lu\n",
             (unsigned long)GetCurrentProcessId(), dir, combo, combo2,
             (unsigned long)parent_pid);

    while (!g_stop) {
        MSG msg;
        if (parent != NULL) {
            DWORD wait = WaitForSingleObject(parent, 0);
            if (wait == WAIT_OBJECT_0) {
                err_line("hotkey.parent.exit pid=%lu\n", (unsigned long)parent_pid);
                break;
            }
            if (wait == WAIT_FAILED) {
                err_line("hotkey.error parent-wait code=%lu\n",
                         (unsigned long)GetLastError());
                rc = 1;
                break;
            }
        }
        while (PeekMessageA(&msg, NULL, 0, 0, PM_REMOVE)) {
            if (msg.message == WM_QUIT) {
                g_stop = 1;
                break;
            }
            if (msg.message == WM_HOTKEY &&
                (msg.wParam == HOTKEY_ID || msg.wParam == HOTKEY_ID_TOGGLE)) {
                char final_path[PATH_CAP];
                char body[BODY_CAP];
                unsigned long long seq = 0;
                const char *command = msg.wParam == HOTKEY_ID_TOGGLE
                                          ? toggle_command : "panic";
                const char *which = msg.wParam == HOTKEY_ID_TOGGLE
                                        ? combo2 : combo;
                if (publish_command(dir, command, final_path, sizeof(final_path),
                                    body, sizeof(body), &seq) == 0) {
                    hit_line("hotkey.hit combo=%s cmd=%s file=%s",
                             which, msg.wParam == HOTKEY_ID_TOGGLE ? "ctrl.set" : "panic",
                             final_path);
                } else {
                    err_line("hotkey.error hit-write-failed dir=%s\n", dir);
                }
            }
            TranslateMessage(&msg);
            DispatchMessageA(&msg);
        }
        if (g_stop) {
            break;
        }
        Sleep(20);
    }

    UnregisterHotKey(NULL, HOTKEY_ID);
    UnregisterHotKey(NULL, HOTKEY_ID_TOGGLE);
    if (parent != NULL) {
        CloseHandle(parent);
    }
    err_line("hotkey.exit pid=%lu\n", (unsigned long)GetCurrentProcessId());
    return rc;
}

/* ------------------------------------------------------------------ */
/* 命令行                                                              */
/* ------------------------------------------------------------------ */

static void usage(FILE *out) {
    fputs(
        "hotkey.exe - OS-level panic hotkey (Win32 console, no injection)\n"
        "\n"
        "Usage:\n"
        "  hotkey.exe [--dir <nativecmd-dir>] [--combo <spec>] [--combo2 <spec>]\n"
        "             [--toggle-id <id>] [--toggle-value <0|1>] [--parent <pid>]\n"
        "  hotkey.exe --self-test [--dir <dir>] [--combo <spec>] [--combo2 <spec>]\n"
        "\n"
        "Options:\n"
        "  --dir <path>     nativecmd directory (default: config/star_sword/nativecmd)\n"
        "  --combo <spec>   panic hotkey, default: ctrl+alt+shift+f9\n"
        "  --combo2 <spec>  toggle hotkey, default: ctrl+alt+shift+f10\n"
        "  --toggle-id <id> control id written by combo2, default: attack_dispatch_hollow\n"
        "  --toggle-value   value written by combo2, default: 1\n"
        "                   modifiers: ctrl|alt|shift|win; key: F1..F24 or one letter\n"
        "  --parent <pid>   exit when this parent process exits (default: none)\n"
        "  --self-test      do NOT register hotkeys; simulate both hits, write and\n"
        "                   verify the command files, then exit 0/1\n"
        "  --help           show this help\n"
        "\n"
        "Writes <dir>/<seq>.cmd.tsv: first line 'pid=<pid>', second line 'panic'\n"
        "or 'ctrl.set<TAB><id><TAB><value>'.\n"
        "Exit codes: 0 ok, 1 runtime/self-test failure, 2 bad arguments\n",
        out);
}

int main(int argc, char **argv) {
    const char *dir = "config/star_sword/nativecmd";
    const char *combo_raw = "ctrl+alt+shift+f9";
    const char *combo2_raw = "ctrl+alt+shift+f10";
    const char *toggle_id = "attack_dispatch_hollow";
    int toggle_value = 1;
    char toggle_command[192];
    DWORD parent_pid = 0;
    int self_test_mode = 0;
    int i;
    UINT mods = 0;
    UINT vk = 0;
    UINT mods2 = 0;
    UINT vk2 = 0;
    char canon[64];
    char canon2[64];

    for (i = 1; i < argc; ++i) {
        const char *arg = argv[i];
        if (strcmp(arg, "--help") == 0 || strcmp(arg, "-h") == 0 ||
            strcmp(arg, "/?") == 0) {
            usage(stdout);
            return 0;
        } else if (strcmp(arg, "--self-test") == 0) {
            self_test_mode = 1;
        } else if (strcmp(arg, "--dir") == 0) {
            if (++i >= argc) {
                err_line("hotkey.error missing-value arg=--dir\n");
                return 2;
            }
            dir = argv[i];
        } else if (strcmp(arg, "--combo") == 0) {
            if (++i >= argc) {
                err_line("hotkey.error missing-value arg=--combo\n");
                return 2;
            }
            combo_raw = argv[i];
        } else if (strcmp(arg, "--combo2") == 0) {
            if (++i >= argc) {
                err_line("hotkey.error missing-value arg=--combo2\n");
                return 2;
            }
            combo2_raw = argv[i];
        } else if (strcmp(arg, "--toggle-id") == 0) {
            if (++i >= argc) {
                err_line("hotkey.error missing-value arg=--toggle-id\n");
                return 2;
            }
            toggle_id = argv[i];
        } else if (strcmp(arg, "--toggle-value") == 0) {
            if (++i >= argc) {
                err_line("hotkey.error missing-value arg=--toggle-value\n");
                return 2;
            }
            toggle_value = atoi(argv[i]) != 0 ? 1 : 0;
        } else if (strcmp(arg, "--parent") == 0) {
            char *end = NULL;
            unsigned long value;
            if (++i >= argc) {
                err_line("hotkey.error missing-value arg=--parent\n");
                return 2;
            }
            errno = 0;
            value = strtoul(argv[i], &end, 10);
            if (errno != 0 || end == argv[i] || *end != '\0' ||
                value == 0 || value > 0xFFFFFFFFUL) {
                err_line("hotkey.error bad-parent value=%s\n", argv[i]);
                return 2;
            }
            parent_pid = (DWORD)value;
        } else {
            err_line("hotkey.error unknown-arg=%s\n", arg);
            usage(stderr);
            return 2;
        }
    }

    if (!parse_combo(combo_raw, &mods, &vk, canon, sizeof(canon))) {
        return 2;
    }
    if (!parse_combo(combo2_raw, &mods2, &vk2, canon2, sizeof(canon2))) {
        return 2;
    }
    g_combo_text = canon;
    g_combo2_text = canon2;
    snprintf(toggle_command, sizeof(toggle_command), "ctrl.set\t%s\t%d",
             toggle_id, toggle_value);

    if (self_test_mode) {
        return self_test(dir, toggle_command);
    }
    return run_hotkey(dir, mods, vk, canon, mods2, vk2, canon2,
                      toggle_command, parent_pid);
}
