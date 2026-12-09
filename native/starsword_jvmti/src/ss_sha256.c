/*
 * ss_sha256.c — 自包含 SHA-256 实现（FIPS 180-4，无第三方依赖）
 *
 * 算法步骤（与 FIPS 180-4 §6 对应，便于审阅）：
 *   1) 消息填充：追加 0x80，补 0 到 (len % 64)==56，再追加 64-bit 大端比特长度；
 *   2) 每个 512-bit 块扩展成 64 个 32-bit 字 W[0..63]：
 *        W[t] = W[t-16] + sigma0(W[t-15]) + W[t-7] + sigma1(W[t-2])
 *   3) 64 轮压缩：T1 = h + Sigma1(e) + Ch(e,f,g) + K[t] + W[t]
 *                  T2 = Sigma0(a) + Maj(a,b,c)
 *                  (a..h) <- (T1+T2, a, b, c, d+T1, e, f, g)
 *   4) 初始 H 为 8 个 √素数小数部分前 32 bit；K 为 64 个素数立方根小数部分前 32 bit。
 *
 * 说明：本文件刻意使用 "unsigned int"（在目标平台均为 32-bit，文件内有编译期断言），
 * 不引入 stdint.h，减少 Windows/Linux 头文件差异带来的风险。输出为大端（网络字节序）。
 *
 * 参考：FIPS PUB 180-4, Secure Hash Standard (SHS)；算法为公开标准，实现为独立编写。
 */
#include "ss_sha256.h"

#include <string.h>

/* 编译期断言：unsigned int 必须是 32-bit（Windows LLP64 / Linux LP64 都满足） */
typedef char ss_sha256_uint_must_be_4_bytes[(sizeof(unsigned int) == 4) ? 1 : -1];

/* 64 个 32-bit 轮常量：前 64 个素数的立方根小数部分前 32 bit（FIPS 180-4 §4.2.2） */
static const unsigned int SS_SHA256_K[64] = {
    0x428a2f98u, 0x71374491u, 0xb5c0fbcfu, 0xe9b5dba5u,
    0x3956c25bu, 0x59f111f1u, 0x923f82a4u, 0xab1c5ed5u,
    0xd807aa98u, 0x12835b01u, 0x243185beu, 0x550c7dc3u,
    0x72be5d74u, 0x80deb1feu, 0x9bdc06a7u, 0xc19bf174u,
    0xe49b69c1u, 0xefbe4786u, 0x0fc19dc6u, 0x240ca1ccu,
    0x2de92c6fu, 0x4a7484aau, 0x5cb0a9dcu, 0x76f988dau,
    0x983e5152u, 0xa831c66du, 0xb00327c8u, 0xbf597fc7u,
    0xc6e00bf3u, 0xd5a79147u, 0x06ca6351u, 0x14292967u,
    0x27b70a85u, 0x2e1b2138u, 0x4d2c6dfcu, 0x53380d13u,
    0x650a7354u, 0x766a0abbu, 0x81c2c92eu, 0x92722c85u,
    0xa2bfe8a1u, 0xa81a664bu, 0xc24b8b70u, 0xc76c51a3u,
    0xd192e819u, 0xd6990624u, 0xf40e3585u, 0x106aa070u,
    0x19a4c116u, 0x1e376c08u, 0x2748774cu, 0x34b0bcb5u,
    0x391c0cb3u, 0x4ed8aa4au, 0x5b9cca4fu, 0x682e6ff3u,
    0x748f82eeu, 0x78a5636fu, 0x84c87814u, 0x8cc70208u,
    0x90befffau, 0xa4506cebu, 0xbef9a3f7u, 0xc67178f2u
};

/* 初始哈希值：前 8 个素数的平方根小数部分前 32 bit（FIPS 180-4 §5.3.3） */
static const unsigned int SS_SHA256_H0[8] = {
    0x6a09e667u, 0xbb67ae85u, 0x3c6ef372u, 0xa54ff53au,
    0x510e527fu, 0x9b05688cu, 0x1f83d9abu, 0x5be0cd19u
};

typedef struct {
    unsigned int state[8];
    unsigned long long total_len;   /* 已输入的字节数（用于最后写 64-bit 比特长度） */
    unsigned char block[64];
    unsigned int block_len;
} ss_sha256_ctx;

/* 32-bit 循环右移 */
#define SS_ROTR(x, n) (((x) >> (n)) | ((x) << (32u - (n))))

/* 轮函数（FIPS 180-4 §4.1.2） */
#define SS_CH(x, y, z)  (((x) & (y)) ^ ((~(x)) & (z)))
#define SS_MAJ(x, y, z) (((x) & (y)) ^ ((x) & (z)) ^ ((y) & (z)))
#define SS_BSIG0(x) (SS_ROTR((x), 2u) ^ SS_ROTR((x), 13u) ^ SS_ROTR((x), 22u))
#define SS_BSIG1(x) (SS_ROTR((x), 6u) ^ SS_ROTR((x), 11u) ^ SS_ROTR((x), 25u))
#define SS_SSIG0(x) (SS_ROTR((x), 7u) ^ SS_ROTR((x), 18u) ^ ((x) >> 3u))
#define SS_SSIG1(x) (SS_ROTR((x), 17u) ^ SS_ROTR((x), 19u) ^ ((x) >> 10u))

static void ss_sha256_init(ss_sha256_ctx *ctx)
{
    int i;
    for (i = 0; i < 8; i++) {
        ctx->state[i] = SS_SHA256_H0[i];
    }
    ctx->total_len = 0ull;
    ctx->block_len = 0;
    memset(ctx->block, 0, sizeof(ctx->block));
}

/* 压缩一个 64 字节块 */
static void ss_sha256_compress(ss_sha256_ctx *ctx, const unsigned char *p)
{
    unsigned int w[64];
    unsigned int a, b, c, d, e, f, g, h;
    int i;

    for (i = 0; i < 16; i++) {
        w[i] = ((unsigned int)p[i * 4 + 0] << 24)
             | ((unsigned int)p[i * 4 + 1] << 16)
             | ((unsigned int)p[i * 4 + 2] << 8)
             | ((unsigned int)p[i * 4 + 3]);
    }
    for (i = 16; i < 64; i++) {
        w[i] = SS_SSIG1(w[i - 2]) + w[i - 7] + SS_SSIG0(w[i - 15]) + w[i - 16];
    }

    a = ctx->state[0];
    b = ctx->state[1];
    c = ctx->state[2];
    d = ctx->state[3];
    e = ctx->state[4];
    f = ctx->state[5];
    g = ctx->state[6];
    h = ctx->state[7];

    for (i = 0; i < 64; i++) {
        unsigned int t1 = h + SS_BSIG1(e) + SS_CH(e, f, g) + SS_SHA256_K[i] + w[i];
        unsigned int t2 = SS_BSIG0(a) + SS_MAJ(a, b, c);
        h = g;
        g = f;
        f = e;
        e = d + t1;
        d = c;
        c = b;
        b = a;
        a = t1 + t2;
    }

    ctx->state[0] += a;
    ctx->state[1] += b;
    ctx->state[2] += c;
    ctx->state[3] += d;
    ctx->state[4] += e;
    ctx->state[5] += f;
    ctx->state[6] += g;
    ctx->state[7] += h;
}

static void ss_sha256_update(ss_sha256_ctx *ctx, const unsigned char *data, size_t len)
{
    size_t i = 0;

    ctx->total_len += (unsigned long long)len;

    /* 先填满上一个未完成的块 */
    if (ctx->block_len > 0) {
        unsigned int need = 64u - ctx->block_len;
        unsigned int take = (len < (size_t)need) ? (unsigned int)len : need;
        memcpy(ctx->block + ctx->block_len, data, take);
        ctx->block_len += take;
        i += take;
        if (ctx->block_len == 64u) {
            ss_sha256_compress(ctx, ctx->block);
            ctx->block_len = 0;
        }
    }

    /* 整块处理 */
    while (len - i >= 64u) {
        ss_sha256_compress(ctx, data + i);
        i += 64u;
    }

    /* 余数留到下一次 */
    if (i < len) {
        unsigned int left = (unsigned int)(len - i);
        memcpy(ctx->block, data + i, left);
        ctx->block_len = left;
    }
}

static void ss_sha256_final(ss_sha256_ctx *ctx, unsigned char out[32])
{
    unsigned long long bit_len = ctx->total_len * 8ull;
    unsigned int i;

    /* 追加 0x80 */
    ctx->block[ctx->block_len++] = 0x80u;

    if (ctx->block_len > 56u) {
        while (ctx->block_len < 64u) {
            ctx->block[ctx->block_len++] = 0x00u;
        }
        ss_sha256_compress(ctx, ctx->block);
        ctx->block_len = 0;
    }
    while (ctx->block_len < 56u) {
        ctx->block[ctx->block_len++] = 0x00u;
    }

    /* 64-bit 大端比特长度 */
    for (i = 0; i < 8; i++) {
        ctx->block[56u + i] = (unsigned char)((bit_len >> (56u - i * 8u)) & 0xffu);
    }
    ss_sha256_compress(ctx, ctx->block);

    /* 8 个大端 32-bit 输出 */
    for (i = 0; i < 8; i++) {
        out[i * 4 + 0] = (unsigned char)((ctx->state[i] >> 24) & 0xffu);
        out[i * 4 + 1] = (unsigned char)((ctx->state[i] >> 16) & 0xffu);
        out[i * 4 + 2] = (unsigned char)((ctx->state[i] >> 8) & 0xffu);
        out[i * 4 + 3] = (unsigned char)(ctx->state[i] & 0xffu);
    }
}

void ss_sha256(const void *data, size_t len, unsigned char out[32])
{
    ss_sha256_ctx ctx;

    ss_sha256_init(&ctx);
    if (data != NULL && len > 0) {
        ss_sha256_update(&ctx, (const unsigned char *)data, len);
    }
    ss_sha256_final(&ctx, out);
}

void ss_sha256_hex(const void *data, size_t len, char out[65])
{
    static const char HEX[] = "0123456789abcdef";
    unsigned char digest[32];
    int i;

    ss_sha256(data, len, digest);
    for (i = 0; i < 32; i++) {
        out[i * 2 + 0] = HEX[(digest[i] >> 4) & 0x0fu];
        out[i * 2 + 1] = HEX[digest[i] & 0x0fu];
    }
    out[64] = '\0';
}

int ss_sha256_selftest(void)
{
    /* FIPS 180-4 / RFC 6234 附录中的标准测试向量 */
    static const char *const INPUTS[3] = {
        "",
        "abc",
        "abcdbcdecdefdefgefghfghighijhijkijkljklmklmnlmnomnopnopq"
    };
    static const char *const EXPECTED[3] = {
        "e3b0c44298fc1c149afbf4c8996fb92427ae41e4649b934ca495991b7852b855",
        "ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad",
        "248d6a61d20638b8e5c026930c3e6039a33ce45964ff2167f6ecedd419db06c1"
    };
    int i;

    for (i = 0; i < 3; i++) {
        char hex[65];
        const char *in = INPUTS[i];
        ss_sha256_hex(in, strlen(in), hex);
        if (strcmp(hex, EXPECTED[i]) != 0) {
            return i + 1; /* 返回第几条向量失败，便于日志定位 */
        }
    }
    return 0;
}
