/*
 * ss_sha256.h — 自包含 SHA-256（FIPS 180-4）接口
 *
 * 为什么自己实现：原生 agent 不允许引入第三方库（OpenSSL/mbedTLS 都不带），
 * 而 patchDir 的匹配契约要求与 native/patch 生成的 SHA-256 逐字节一致，
 * 所以这里放一份可读、可自测（ss_sha256_selftest）的实现。
 */
#ifndef SS_SHA256_H
#define SS_SHA256_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/* 计算 SHA-256；out 至少 32 字节。data 可为 NULL（当 len==0 时）。 */
void ss_sha256(const void *data, size_t len, unsigned char out[32]);

/* 计算并输出 64 位小写十六进制 + NUL；out 至少 65 字节。 */
void ss_sha256_hex(const void *data, size_t len, char out[65]);

/*
 * 已知向量自测：""、"abc"、"abcdbcde..." 三条 FIPS 180-4 向量。
 * 返回 0 = 全部通过；非 0 = 失败（agent 启动期调用，失败则禁用 patch 替换）。
 */
int ss_sha256_selftest(void);

#ifdef __cplusplus
}
#endif

#endif /* SS_SHA256_H */
