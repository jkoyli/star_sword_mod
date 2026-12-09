/*
 * ss_baseline.h — M-E：本模组类字节基线（baselineDir）加载与查找
 *
 * 目的：给"周期完整性检测 + 自动恢复"提供两样东西：
 *   1) **预期的整类字节指纹**（manifest.tsv 声明的 SHA-256，加载期校验文件一致性）；
 *   2) **基线整类字节**（`<点号内部名>.class`），检测到运行期 drift 且 restore=1 时
 *      由 ClassFileLoadHook 在 retransform 回调里顶回（恢复动作在 ss_hook.c）。
 *
 * 基线目录契约（详见 PROTOCOL.md §4.8，全部由运行者声明，仓库不放真实目标）：
 *   baselineDir/
 *   ├─ manifest.tsv                     # UTF-8 无 BOM、无表头；每行 2 个 TAB 字段
 *   │                                   #   internalName <TAB> sha256HexOfClassFile
 *   └─ <点号内部名>.class               # 基线整类字节（恢复时的 replacement）
 *
 * 纪律：
 *  - 只在 Agent 初始化期（单线程）加载；加载完成后 hook 热路径只做 O(1) 哈希查找；
 *  - 任何一条坏行/坏文件只记日志并跳过，不中断初始化、不崩 JVM；
 *  - SHA-256 自测失败的会话不加载基线（指纹不可信，ss_agent.c 保证）。
 */
#ifndef SS_BASELINE_H
#define SS_BASELINE_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/*
 * 按 g_ss_opts.baseline_dir 加载基线目录到 g_ss_baseline / g_ss_baseline_count。
 * 返回 0 = 处理完成（即使个别条目被拒）；<0 = 参数/内部错误（已写 WARN）。
 * dir 为空时记 DEBUG `baseline.disabled reason=noBaselineDir` 并返回 0。
 */
int ss_baseline_load_dir(const char *dir);

/*
 * 按**斜杠内部名**查找可用基线条目（hook 热路径调用；O(1) 哈希）。
 * 未加载基线 / 未命中 / 条目不可用都返回 NULL。
 */
ss_baseline_entry *ss_baseline_find(const char *name_slash);

/* 释放所有基线条目里 malloc 的字节（幂等；VMDeath/OnUnload 调用）。 */
void ss_baseline_free(void);

#ifdef __cplusplus
}
#endif

#endif /* SS_BASELINE_H */
