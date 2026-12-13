/*
 * ss_ctrl.h — D 段 native 权威状态表（mechanic.state.tsv）+ 轮询重载 + 预算计数
 *
 * 设计要点（对应 PROTOCOL.md §4.17）：
 *  - 状态表是 native 侧**权威**：38 项机制开关的 bool/num 初值、当前值、更新时间、写入者；
 *  - 启动时文件不存在：用编译期默认表（ss_ctrl.c 的 SS_CTRL_DEFAULTS）原子生成；
 *    文件存在：逐行读取，坏行跳过并记 ctrl.reload.skip（不因 pid 不符拒绝，pid 只是写入者标识）；
 *  - 每 ctrlms 用 mtime/size 检测外部改动，变化即重读并记 ctrl.reload changed=N skipped=M；
 *  - 所有写盘都是 tmp + rename/ReplaceFile 原子发布，保留 version 行并刷新 pid；
 *  - 进程内一把锁：优先 JVMTI RawMonitor；CreateRawMonitor 失败降级为自旋锁并记 WARN；
 *  - 危险命令的闸门与每开关执行预算都从这里读，绝不读 Java。
 *
 * 线程模型：
 *  - ss_ctrl_start() 在 post-init 阶段同步加载/生成状态表，然后起一条 RunAgentThread
 *    周期轮询；nativecmd 线程在执行每条命令前也会调用 ss_ctrl_poll_now() 强制刷一次，
 *    保证闸门看到的是磁盘上的最新值。
 *
 * 失败策略：任何文件/JVMTI 错误只记日志，内存表保持可用（默认值），绝不让 JVM 崩溃。
 */
#ifndef SS_CTRL_H
#define SS_CTRL_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* ---- 默认表项（Java tools/CtrlPlaneTest 会逐行解析 ss_ctrl.c 的同名表） ---- */
typedef struct ss_ctrl_def {
    const char *id;      /* 机制 id（与 Java MechanicRegistry 一致） */
    int kind;            /* SS_CTRL_BOOL / SS_CTRL_NUM */
    double default_num;  /* bool 用 0.0/1.0，num 用默认数值 */
} ss_ctrl_def;

/* 内存中的一行状态（写盘格式见 PROTOCOL §4.17） */
typedef struct ss_ctrl_entry {
    char id[SS_CTRL_ID_LEN];
    int kind;                        /* SS_CTRL_BOOL / SS_CTRL_NUM */
    double value;                    /* bool: 0/1；num: 有限浮点 */
    long long updated_ms;            /* 最近写入的 epoch 毫秒 */
    char by[SS_CTRL_BY_LEN];         /* 最近写入者：default/java/外部手改保留原值 */
} ss_ctrl_entry;

/*
 * 初始化状态表并起轮询线程（幂等）。
 * 返回 0 = 已启用；非 0 = 未启用（空 ctrl= 或 JVMTI 环境缺失；内存默认表仍可用）。
 */
int ss_ctrl_start(jvmtiEnv *jvmti);

/* 周期轮询（内部按 ctrlms 限频）；线程里调用。 */
void ss_ctrl_poll(void);

/* 立即检测一次 mtime/size（忽略 ctrlms 限频）；命令执行/闸门判定前调用。 */
void ss_ctrl_poll_now(void);

/* VMDeath / OnUnload 汇总（幂等；不销毁锁：可能仍有线程在临界区）。 */
void ss_ctrl_done(void);

/* 表是否可用（已初始化且条目数 > 0）。 */
int ss_ctrl_ready(void);
int ss_ctrl_count(void);
int ss_ctrl_version(void);
unsigned long ss_ctrl_writer_pid(void);
const char *ss_ctrl_path(void);

/* 按 id 找条目；返回 NULL = 未知 id（绝不自动新增）。 */
const ss_ctrl_entry *ss_ctrl_find(const char *id);
const ss_ctrl_entry *ss_ctrl_at(int index);
int ss_ctrl_index_of(const char *id);

/* 闸门读取：未知 id / 非表状态一律返回 0（fail-closed）。 */
int ss_ctrl_get_bool(const char *id);

/*
 * 每开关预算：budget<=0 时永远拒绝；否则 used < budget 时自增并返回 1。
 * used_out 返回当前已用次数（拒绝时等于 budget）。
 */
int ss_ctrl_budget_charge(const char *switch_id, int budget, int *used_out);

/*
 * 校验并写入一个值（内部原子写盘 + 刷新 pid/version）。
 * 成功返回 1，reason 为空；失败返回 0：
 *   unknown-id / bad-value / write-failed / not-ready。
 * by 原样写入（ctrl.set 传 "java"）。
 */
int ss_ctrl_set_text(const char *id, const char *value_text, const char *by,
                     char *reason, size_t reason_size);

/* 把一条状态格式化成 "<type>\t<value>" 里的 value 文本（bool=0/1，num=%.17g）。 */
void ss_ctrl_format_value(const ss_ctrl_entry *entry, char *out, size_t out_size);

/* 类型名：bool / num。 */
const char *ss_ctrl_kind_name(int kind);

#ifdef __cplusplus
}
#endif

#endif /* SS_CTRL_H */
