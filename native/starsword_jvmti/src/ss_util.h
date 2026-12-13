/*
 * ss_util.h — 跨平台小工具（字符串 / 文件 / 时间 / 线程 id / 原子计数）
 *
 * 只依赖 C 标准库 + 各平台原生头；所有函数都做边界检查，不返回未初始化内存。
 */
#ifndef SS_UTIL_H
#define SS_UTIL_H

#include <stdio.h>
#include <stddef.h>

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* ---- 字符串 -------------------------------------------------------------- */
/* 安全字符串拷贝：总是 NUL 结尾，返回 dst 长度（不含 NUL）。 */
size_t ss_strlcpy(char *dst, const char *src, size_t dst_size);

/* ASCII 大小写无关比较（-1/0/1），只处理 A-Z。 */
int ss_strcasecmp_ascii(const char *a, const char *b);

/* 原地把 ASCII 大写转小写。 */
void ss_ascii_lower(char *s);

/* 去掉首尾空白（空格/tab/CR/LF），返回首指针。 */
char *ss_trim(char *s);

int ss_starts_with(const char *s, const char *prefix);

/* 十六进制小写编码；out_size 不足时截断并 NUL 结尾。 */
void ss_hex_encode(const unsigned char *data, size_t len, char *out, size_t out_size);

/* 两个 64 位 hex 指纹是否相等（ASCII 大小写不敏感；长度必须都是 64）。 */
int ss_hex_equal(const char *a, const char *b);

/* 计算 SHA-256 并输出小写 hex（out 至少 SS_SHA256_HEX_SIZE 字节）。 */
void ss_sha256_hex_of(const void *data, size_t len, char out[SS_SHA256_HEX_SIZE]);

/* 把点号内部名转斜杠形式（原地或跨缓冲，dst_size 检查）。 */
void ss_dots_to_slashes(const char *in, char *out, size_t out_size);

/* 把斜杠内部名转点号形式。 */
void ss_slashes_to_dots(const char *in, char *out, size_t out_size);

/* 把 options 里的类名规范成 JVMTI 类签名："a.b.C" -> "La/b/C;"；已是签名则原样。 */
void ss_name_to_signature(const char *name, char *out, size_t out_size);

/* 把 JVMTI 类签名规范成点号形式："La/b/C;" -> "a.b.C"；数组/基本类型原样返回。 */
void ss_signature_to_dot(const char *signature, char *out, size_t out_size);

/* ---- 数值/布尔 ----------------------------------------------------------- */
int ss_parse_int(const char *s, int default_value, int min_value, int max_value);
int ss_parse_bool(const char *s, int default_value);

/* ---- 文件 ---------------------------------------------------------------- */
/* UTF-8 路径打开文件（Windows 下走 _wfopen，支持中文路径）。 */
FILE *ss_fopen_utf8(const char *path, const char *mode);

/* 读取整个文件到 malloc 缓冲；成功返回 0，失败返回负数并填 err。 */
int ss_read_file_all(const char *path, size_t max_bytes,
                     unsigned char **out_data, size_t *out_len,
                     char *err, size_t err_size);

int ss_file_exists(const char *path);

/* 删除文件（UTF-8 路径，Windows 走 _wremove）；成功 0。 */
int ss_remove_utf8(const char *path);

/*
 * 递归创建目录（等价 mkdir -p）。UTF-8 路径；Windows 走 CreateDirectoryW。
 * 目录已存在视为成功。返回 0 = 目录可用；负数 = 失败（-1 参数非法，其它为实现错误码）。
 * 只在初始化期/命中 dump 的路径使用，不在高频未命中路径调用。
 */
int ss_mkdir_p(const char *path);

/* 拼接路径，统一用 '/'（Windows CRT / POSIX 均接受 '/'）。 */
void ss_path_join(char *out, size_t out_size, const char *dir, const char *name);

/* ---- 时间 / 线程 --------------------------------------------------------- */
/* UTC ISO-8601（毫秒精度，固定 24 字节 + NUL）。 */
void ss_now_iso8601_utc(char *out, size_t out_size);

/* 当前 OS 线程 id（仅用于日志关联；不是 jthread 句柄）。 */
unsigned long ss_current_thread_id(void);

/* 单调时钟毫秒数（仅用于计算耗时/周期，不用于日志时间戳；跨平台实现）。 */
long long ss_now_ms(void);

/* 让**当前 OS 线程**睡眠 ms 毫秒（agent 线程延迟回读用；不阻塞 Attach Listener）。 */
void ss_sleep_ms(unsigned int ms);

/* ---- 原子 64-bit 计数（hook 热路径用） ---------------------------------- */
long long ss_atomic_inc64(volatile long long *p);

#ifdef __cplusplus
}
#endif

#endif /* SS_UTIL_H */
