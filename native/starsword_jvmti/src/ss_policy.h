/*
 * ss_policy.h — 策略状态文件（policy.state.tsv）native 侧 200ms 轮询
 *
 * Java 侧 PolicyRuntime 把 policy.json 解析成机器可读 TSV：
 *   version<TAB>1
 *   mode<TAB>coexist
 *   attachguard<TAB>audit
 *   ...
 *   order.premain<TAB>first|later
 *   pluginsSeen<TAB>N
 *   forced<TAB>（空）或 id:from->to|...（强制回落明细，native 只告警）
 *
 * native 只读不写；文件不存在/坏行只记一次 WARN，继续用默认值。
 * 这里只暴露“读到的值”，不替 Java 做档位解析——唯一映射源仍是 PolicyCatalog。
 */
#ifndef SS_POLICY_H
#define SS_POLICY_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* 启动轮询线程。attached=1 表示 Agent_OnAttach（晚进场），0 表示 Agent_OnLoad（premain）。 */
int ss_policy_start(jvmtiEnv *jvmti, int attached);

/* 停止轮询（幂等；Agent_OnUnload / VMDeath）。 */
void ss_policy_done(void);

/* 启动参数种子：state 文件尚未写出时作为初始值；state 中同键会覆盖它。 */
void ss_policy_seed(const char *id, const char *value);

/* 读当前值；未知 id 返回 ""。 */
const char *ss_policy_get(const char *id);

/* order.premain=first 判据（本进程是否 premain 先手）。 */
int ss_policy_premain_first(void);

int ss_policy_plugins_seen(void);

/* 便捷判定：当前 mode + seatguard 是否允许摘外来席位。 */
int ss_policy_strip_foreign_seats(void);

/* 状态行（给 nativecmd policy.status 用）。返回写入长度。 */
int ss_policy_describe(char *out, size_t out_size);

#ifdef __cplusplus
}
#endif

#endif /* SS_POLICY_H */
