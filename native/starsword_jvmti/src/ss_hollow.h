/*
 * ss_hollow.h — B3：dispatch 点名 jar 的加载期打空（native ClassFileLoadHook 通道）
 *
 * 数据面（由 Java 侧在 dispatch 执行完成后写盘）：
 *
 *   <hollowdir>/active.tsv            本进程 PID + 目标 jar 路径 + SHA-256 + 类清单（+ nested 行）
 *   <hollowdir>/persist.tsv           P2 持久化清单（version/jar/sha256/nested/class）；启动时加载
 *   <hollowdir>/classes/<a/b/C>.class 目标类标记 + Java 预生成打空字节（fallback/对照）
 *   <hollowdir>/persist.status        native 写的持久化状态（loaded/classes/jars/hits），供 status 读
 *
 * 执行顺序（CFLH 内）：
 *  1) PID 门 + 平台/我方类拒绝（同旧版）；
 *  2) persist.tsv 优先：启动时建内存类名集合，命中后用 CFLH 的 protection_domain 复核
 *     CodeSource：外层类必须严格等于外层 jar（硬门）；内嵌类（persist 的可选 nclass 行）
 *     能归到外层/某个内嵌 SHA 记 exact，临时解包路径记 unverified 并放行（sourceUnverified 限频）；
 *     persist 不存在/非法时才回到 active.tsv 的 PID 门；
 *  3) 目标集合由清单的 `class` 行（内存哈希预筛，零磁盘 IO）与 `classes/<internal>.class`
 *     标记共同决定——不做"全 JVM 打空"；persist 命中不要求标记文件存在（native 现场生成）；
 *  4) 命中目标后 **C 侧按固定规则从原始 class_data 生成打空字节**（ss_hollowgen.c）；
 *     成功即返回，记 `dispatch.loadhollow ... source=nativeGenerated methods=N bytes=M`；
 *  5) 生成失败记 `dispatch.loadhollow.fail ... reason=... action=failOpen`，
 *     再回退到预生成文件（旧 fallback）；仍失败才原样放行，绝不让类加载失败。
 *
 * 安全边界：
 *  - **只认本进程 PID**：active.tsv 里的 pid 与 GetCurrentProcessId()/getpid() 不一致即整份失效；
 *  - **persist 必须带 64 位 jar SHA**；外层类 CodeSource 必须严格等于外层 jar，内嵌类只有在
 *    类名已进 persist 清单时才允许 unverified 软放行（类名不在清单仍不处置）；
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
 * jni_env / protection_domain 来自 CFLH 回调，用于 persist 命中时的 CodeSource 归属复核；
 * 传 NULL 等价于"没有可复核的 CodeSource"（persist 生效时该命中会被拒绝）。
 * 调用方负责在不用时 Deallocate(*out_data)。
 */
int ss_hollow_lookup(jvmtiEnv *jvmti_env, JNIEnv *jni_env, jobject protection_domain,
                     const char *slash_name,
                     const unsigned char *class_data, size_t class_data_len,
                     unsigned char **out_data, int *out_len);

/* 当前 persist 清单是否已加载（1 = 启动时读到并通过校验）。 */
int ss_hollow_persist_loaded(void);

/* VMDeath 汇总：active/hits/generated/fallback/missing/fails/refused + persist 计数。 */
void ss_hollow_summary(void);

#ifdef __cplusplus
}
#endif

#endif /* SS_HOLLOW_H */
