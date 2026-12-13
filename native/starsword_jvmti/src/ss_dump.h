/*
 * ss_dump.h — 运行期类字节导出（ClassFileLoadHook 内"替换前原字节"落盘）
 *
 * 目的：把**运行期真实类字节**导出成磁盘文件，供离线补丁工具生成"能命中真机"的
 * patchDir（真机类常被 SRG/混淆/重构处理，开发 jar 的 SHA-256 与其不一致）。
 *
 * 安全与热路径纪律：
 *  - 只有 dumpDir 非空、dumpClasses 非空且类名命中前缀时才写文件（未命中路径几乎零成本）；
 *  - 写文件被双重限流：每类最多 maxDumpPerClass 次（默认 2）+ 总文件数 maxDumpFiles（默认 200）；
 *  - 写失败只记 WARN 并继续，绝不影响 hook 放行类字节；
 *  - 本模块不做重转换、不做字节码回读、不 JNI 调 Java；
 *  - 写文件在 g_ss.dump_lock（JVMTI RawMonitor）内串行化，保证多线程 hook 并发时
 *    dump-index.tsv 不交错、总量上限不超。
 *
 * 导出布局（契约见 PROTOCOL.md §4.3）：
 *   <dumpDir>/<点号内部名>.class          # 收到的原始（替换前）字节
 *   <dumpDir>/<点号内部名>.class.sha256   # 64 位小写 hex + 换行
 *   <dumpDir>/dump-index.tsv             # 追加：sha256<TAB>mode<TAB>internalName<TAB>length<TAB>isa=...
 */
#ifndef SS_DUMP_H
#define SS_DUMP_H

#include "ss_types.h"

#ifdef __cplusplus
extern "C" {
#endif

/* 复位模块内部状态（限流表/目录缓存）。Agent 初始化早期单线程调用。 */
void ss_dump_reset(void);

/*
 * 按 g_ss_opts 初始化导出：
 *  - dumpDir/dumpClasses 任一为空 -> 关闭（记 dump.disabled）；
 *  - 创建目录失败 -> 关闭（记 dump.mkdir + dump.disabled）。
 * 返回 1 = 导出已启用，0 = 关闭。只在 Agent 初始化期调用。
 */
int ss_dump_init(void);

/* 导出是否已启用（未初始化/未配置返回 0）。 */
int ss_dump_enabled(void);

/* dumpDir 是否已创建且可写（applied 取证只需要它，不需要 dumpClasses）。 */
int ss_dump_dir_ready(void);

/* 类名（点号内部名）是否命中 dumpClasses 前缀（"*" = 全部）。不做 IO。 */
int ss_dump_match(const char *dotted);

/*
 * 把 ClassFileLoadHook 收到的 class_data（替换前原字节）导出。
 * dotted：点号内部名；mode："load" 或 "retransform"。
 * 未启用/未命中/超限/写失败都安全返回（失败只记日志），不修改任何类字节。
 */
void ss_dump_emit(const char *dotted, const unsigned char *class_data,
                  size_t class_data_len, const char *mode);

/*
 * applied 取证：把 GetBytecodes 读到的"当前已应用的方法字节"落盘。
 *
 * 与 ss_dump_emit 的区别（不可混用）：
 *  - ss_dump_emit 写的是 ClassFileLoadHook **收到的输入字节**（基线），整类；
 *  - 本函数写的是运行期 GetBytecodes 返回的**方法 Code 字节**（applied），按方法。
 *
 * 产物（同目录）：
 *   <类名>.<方法名>.<sha12>.applied.bin      方法字节码原始字节
 *   ...applied.sha256                        上面文件的 SHA-256
 *   ...applied.hex                           前 4KB 的十六进制（人工分析）
 *   ...applied.meta                          class/method/desc/len/sha256
 *   applied-index.tsv                        sha256<TAB>class<TAB>method<TAB>desc<TAB>len<TAB>file
 *
 * 安全：未配置 dumpDir / 超总文件上限 / 写失败都只记日志，不影响任何类字节。
 *
 * @param out_file 成功时写入落盘文件名（可为 NULL）；@param out_sha 成功时写入 SHA-256
 * @return 1 = 成功落盘；0 = 未启用/超限/写失败（已记日志）
 */
int ss_dump_emit_applied(const char *dotted, const char *method, const char *desc,
                         const unsigned char *bytecodes, size_t len,
                         char *out_file, size_t out_file_size,
                         char *out_sha, size_t out_sha_size);

#ifdef __cplusplus
}
#endif

#endif /* SS_DUMP_H */
