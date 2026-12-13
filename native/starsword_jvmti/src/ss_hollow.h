/*
 * ss_hollow.h — B3：dispatch 点名 jar 的加载期打空（native ClassFileLoadHook 通道）
 *
 * 数据面（由 Java 侧在 dispatch 执行完成后写盘）：
 *
 *   <hollowdir>/active.tsv            本进程 PID + 目标 jar 路径 + SHA-256 + 类清单
 *   <hollowdir>/classes/<a/b/C>.class 目标类标记 + Java 预生成打空字节（fallback/对照）
 *
 * 执行顺序（CFLH 内）：
 *  1) PID 门 + 平台/我方类拒绝（同旧版）；
 *  2) 目标集合由 active.tsv 的 `class` 清单（内存哈希预筛，零磁盘 IO）与
 *     `classes/<internal>.class` 标记共同决定——不做"全 JVM 打空"；
 *  3) 命中目标后 **C 侧按固定规则从原始 class_data 生成打空字节**（ss_hollowgen.c）；
 *     成功即返回，记 `dispatch.loadhollow ... source=nativeGenerated methods=N bytes=M`；
 *  4) 生成失败记 `dispatch.loadhollow.fail ... reason=... action=failOpen`，
 *     再回退到上述预生成文件（旧 fallback）；仍失败才原样放行，绝不让类加载失败。
 *
 * 安全边界：
 *  - **只认本进程 PID**：active.tsv 里的 pid 与 GetCurrentProcessId()/getpid() 不一致即整份失效；
 *  - **只认目录里明确写出的类**：类名直接映射到 <classes>/<internal>.class，不做前缀/通配；
 *  - 平台类、我方类在 native 侧再拒一次（即使 Java 侧写错也不会改到）；
 *  - 生成/校验/分配/读取任何一步失败都 fail-open，并受日志限频保护。
 *
 * 生成规则与 Java HollowPatcher 一致（详见 ss_hollowgen.h / docs/dispatch.md）：
 * 只改可打空方法（跳过 <init>/<clinit>/abstract/native/synthetic/bridge）的 Code，
 * 不动 constant pool、字段/方法签名、访问标志、继承与类属性。
 */
#ifndef SS_HOLLOW_H
#define SS_HOLLOW_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* 模块初始化（Agent_OnLoad/OnAttach 解析完 options 后调用一次）；dir 为空用默认值。 */
void ss_hollow_init(const char *dir);

/* 当前是否生效（active.tsv 存在、PID 匹配）。只读状态，不强制刷新。 */
int ss_hollow_active(void);

/*
 * 命中目标则返回 1，并把 JVMTI Allocate 出来的打空字节写到 *out_data / *out_len。
 * class_data / class_data_len 是 CFLH 收到的原始类字节（只读）；native 用它生成新字节，
 * 生成失败时回退到预生成文件。未命中/未生效/全部失败返回 0（fail-open）。
 * 调用方负责在不用时 Deallocate(*out_data)。
 */
int ss_hollow_lookup(jvmtiEnv *jvmti_env, const char *slash_name,
                     const unsigned char *class_data, size_t class_data_len,
                     unsigned char **out_data, int *out_len);

/* VMDeath 汇总：active/hits/generated/fallback/missing/fails/refused。 */
void ss_hollow_summary(void);

#ifdef __cplusplus
}
#endif

#endif /* SS_HOLLOW_H */
