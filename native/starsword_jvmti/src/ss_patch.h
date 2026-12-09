/*
 * ss_patch.h — patchDir 预生成补丁加载与匹配（M2 入口，M0 只加载/校验、不替换）
 *
 * patchDir 契约（与 native/patch 工具对齐，详见 PROTOCOL.md §4）：
 *   patchDir/
 *     ├─ manifest.tsv     # UTF-8，每行 internalName<TAB>origSha256Hex<TAB>patchedSha256Hex<TAB>methodCount
 *     ├─ classes/<internalName>.class    # 补丁后的完整类字节（internalName 用点号形式）
 *     └─ fingerprints.json               # 明细，C 侧不解析
 *
 * 匹配规则：ClassFileLoadHook 里对"收到的原始字节"算 SHA-256，
 * 当 internalName 命中且 SHA-256 == manifest 的 origSha256Hex 时才替换；
 * 指纹不符 -> 拒绝替换 + 日志（含期望/实际指纹前 12 位）-> 原样放行。
 */
#ifndef SS_PATCH_H
#define SS_PATCH_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/*
 * 扫描并加载 patchDir。dir 为空 -> 记一条 patch.disabled 日志并返回 0（M0 默认路径）。
 * 单个条目失败（缺类文件/长度不对/patchedSha 不符）只跳过该条目，不影响其它条目。
 * 返回 0 = 扫描完成（不代表有可用条目）；非 0 = 参数/内部错误。
 */
int ss_patch_load_dir(const char *dir, ss_patch_entry *entries, int max_entries, int *out_count);

/* 按 JVMTI 的斜杠内部名（如 com/example/Target）查表；未命中返回 NULL。 */
ss_patch_entry *ss_patch_find(ss_patch_entry *entries, int count, const char *name_slash);

/* 释放所有条目的字节缓冲（Agent_OnUnload 调用）。 */
void ss_patch_free(ss_patch_entry *entries, int count);

#ifdef __cplusplus
}
#endif

#endif /* SS_PATCH_H */
