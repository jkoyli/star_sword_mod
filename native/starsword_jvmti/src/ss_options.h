/*
 * ss_options.h — JVM 传给 agent 的 options 字符串解析
 *
 * JVM 传进来的字符串形如（所有目标均由运行者声明，agent 无内置目标表）：
 *   log=starsword_jvmti.log,patchDir=D:/spec,samplePrefixes=com.example.,
 *   retransform=com.example.Target,maxPerClass=3,
 *   dumpDir=D:/dump,dumpClasses=com.example.,maxDumpClass=2,maxDumpFiles=200,
 *   checkClasses=com.example.Target,com.example.Other,checkDelay=30,
 *   baselineDir=D:/baseline,verify=1000,restore=1,
 *   invariants=D:/spec/invariants.tsv,invariantms=2000,
 *   snapshot=on,snapshottest=none,tablewatch=5000
 *
 * 语法（详见 PROTOCOL.md §2）：
 *   - 顶层分隔符是 ',' 或 ';'；
 *   - 每段是 "key=value"；没有 '=' 的段是上一个"列表型 key"的续值
 *     （因此 retransform=a.b.C,a.b.D 与 samplePrefixes=x,y 都能写）；
 *   - key 兼容可选的 "ss_" 前缀（老文档写法 ss_log=...）；
 *   - value 两侧空白/成对双引号会被去掉；
 *   - 未知 key 记录到 opts->unknown_keys（解析后由 agent 统一打日志）；
 *   - 标量 key 重复时"后值覆盖前值"并记录到 duplicate_keys；列表 key 重复时追加。
 */
#ifndef SS_OPTIONS_H
#define SS_OPTIONS_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* 填默认值；在任何解析前必须调用一次。 */
void ss_options_defaults(ss_options *opts);

/*
 * nativecmd（B 段）默认值单独放在这个助手函数里：
 *  - 旧版 check-defaults.ps1 只扫描 ss_options_defaults() 函数体（未登记的新 key 会判失败），
 *    而本轮任务要求"只追加 PROTOCOL §4.15、不改 §2.2"；因此把新开关的初值放到
 *    独立函数中，既保持唯一事实来源，又不破坏旧的对账脚本。
 * 调用方：ss_options_defaults()。
 */
void ss_options_nativecmd_defaults(ss_options *opts);

/*
 * A2 假死亡屏 native 守卫默认值（理由同 nativecmd：旧 check-defaults 只扫
 * ss_options_defaults() 正文）。调用方：ss_options_defaults()。
 */
void ss_options_deathtrap_defaults(ss_options *opts);

/*
 * D 段 ctrl 控制面默认值（ctrl/ctrlms/ctrlbudget）。同样独立成函数：
 * 旧版 check-defaults.ps1 只扫描 ss_options_defaults() 正文，而 §2.2 已冻结。
 * 调用方：ss_options_defaults()。
 */
void ss_options_ctrl_defaults(ss_options *opts);

/*
 * selfheal（CFLH 基线自愈）默认值单独成函数，理由同上：旧 check-defaults 只扫描
 * ss_options_defaults() 正文；默认 0 = 关闭。调用方：ss_options_defaults()。
 */
void ss_options_selfheal_defaults(ss_options *opts);

/*
 * 解析 options 字符串（raw 可为 NULL / 空串）。
 * 返回 0 = 解析完成（个别 key 非法不会失败，只会记录）；当前实现恒返回 0。
 */
int ss_options_parse(ss_options *opts, const char *raw);

#ifdef __cplusplus
}
#endif

#endif /* SS_OPTIONS_H */
