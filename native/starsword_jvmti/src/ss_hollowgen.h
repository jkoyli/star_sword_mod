/*
 * ss_hollowgen.h — B3：native 侧按固定规则生成"打空"class 字节
 *
 * 纯 C（只依赖 C 标准库），不引用 JVMTI/JNI，因此可以：
 *   1) 被 ss_hollow.c 在 ClassFileLoadHook 里调用（最终 DLL 与之一同编译）；
 *   2) 被 selftest 的独立 harness 直接链接，离线验证生成结果。
 *
 * 生成规则（与 Java HollowPatcher 同一判据，见 docs/dispatch.md）：
 *  - 跳过 <init>/<clinit>、abstract/native、ACC_SYNTHETIC/ACC_BRIDGE；
 *  - 其余方法的 Code 属性替换为"按返回类型返回默认值"的最小方法体；
 *  - constant pool / 字段 / 方法签名 / 访问标志 / 继承关系 / 类属性原样保留；
 *  - 保留方法的非 Code 属性（Signature/Exceptions/Annotations 等）；
 *  - 生成后用结构指纹（access/this/super/interfaces/fields/methods）自检。
 *
 * 失败时返回 0 并给出短 reason，调用方负责 fail-open（回退预生成字节/原样放行）。
 */
#ifndef SS_HOLLOWGEN_H
#define SS_HOLLOWGEN_H

#include <stddef.h>

#ifdef __cplusplus
extern "C" {
#endif

/*
 * 生成打空 class 字节。
 *
 * 成功：返回 1；*out_data 指向 malloc 出来的缓冲（调用方 free）；*out_len 为长度；
 *       *out_methods 为实际替换的方法数（>=1）。
 * 失败：返回 0；*out_data = NULL、*out_len = 0、*out_methods = 0；
 *       reason 若空间足够则写入短原因（不带空格，便于日志字段解析）。
 *
 * 任何参数为 NULL（除 reason 可为 NULL）都按失败处理。不会写文件、不会分配 JVMTI 内存。
 */
int ss_hollowgen_generate(const unsigned char *class_data, size_t class_data_len,
                          unsigned char **out_data, size_t *out_len,
                          int *out_methods, char *reason, size_t reason_size);

/* 扩展入口：keep_clinit=1 保留 <clinit>（旧行为），0 与 Java PluginGuardBatch 一样清成 RETURN。
 * V1 AdmissionHold 的 keepclinit 由该参数控制。 */
int ss_hollowgen_generate_ex(const unsigned char *class_data, size_t class_data_len,
                             int keep_clinit,
                             unsigned char **out_data, size_t *out_len,
                             int *out_methods, char *reason, size_t reason_size);

/*
 * 计算结构指纹：access/this/super/interfaces/fields/methods（access+name+descriptor）。
 * 与生成自检使用同一算法；成功返回 1，失败返回 0 并填 reason。
 * 类属性、方法 Code 内容不参与指纹（只允许改方法体）。
 */
int ss_hollowgen_fingerprint(const unsigned char *class_data, size_t class_data_len,
                             unsigned long long *out_hash, char *reason, size_t reason_size);

#ifdef __cplusplus
}
#endif

#endif /* SS_HOLLOWGEN_H */
