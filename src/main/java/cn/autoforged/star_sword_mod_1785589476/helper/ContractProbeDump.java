package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentConfig;
import cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks;
import cn.autoforged.star_sword_mod_1785589476.agent.NativeChannel;

import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.ZoneId;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * <b>L0 取证入口</b>：判定可疑（或需要健康快照）时，请求 native 落"字节"。
 *
 * <h2>两种材料，不可混用（任务 1 的核心）</h2>
 * <table border="1">
 *   <tr><th>来源</th><th>怎么来</th><th>能回答什么</th></tr>
 *   <tr><td>{@code mode=applied}（优先）</td>
 *       <td>native 的 {@code applydump=1} 轮询线程对目标 (class, method, desc) 调
 *           {@code GetBytecodes}，读<b>当前已应用</b>的方法字节</td>
 *       <td>"最终生效字节"是什么；L2 的合规指纹只能来自它</td></tr>
 *   <tr><td>{@code mode=baseline}（回退）</td>
 *       <td>既有 {@code dumpdir}/{@code dumpclasses} + 一次 retransform，
 *           落 {@code ClassFileLoadHook} 收到的输入字节</td>
 *       <td>"hook 链的输入"是什么（整类）；看不到链尾输出</td></tr>
 * </table>
 *
 * <p><b>回退规则</b>：先请求 applied；若 native 没开 {@code applydump}、结果失败或超时，
 * 才退回基线并明确标注 {@code source=baseline}。取证失败<b>不改变</b> L0 判定，只记
 * {@code contract.dump ok=0 reason=...}。
 *
 * <h2>请求通道（与 {@code agent.take} 同形态）</h2>
 * <p>请求体只有 (class, method, desc) 三个字段；由 native 的独立 agent 线程取走并处理
 * （与 L0 取证"请求一次、agent 侧执行"同一形态），结果以 {@code dump.file mode=applied}
 * 事件 + {@code applied-*.applied.bin/.sha256/.hex/.meta} 落盘。通道是
 * {@code <dumpdir>/applied-request.tsv}，请求用"临时文件 + 原子改名"投递，避免 native 读到半行。
 *
 * <h2>边界</h2>
 * <ul>
 *   <li>每项每小时最多一次（{@link ContractProbePolicy#DUMP_INTERVAL_MILLIS}），避免刷盘；</li>
 *   <li>取证失败不影响判定；</li>
 *   <li>回退路径会请 agent 对目标类做一次 retransform（既有取证语义），仍受加载期门控制；</li>
 *   <li>本类不做任何 L2 写回；它只产出"证据/指纹"。</li>
 * </ul>
 */
public final class ContractProbeDump {

    /** 取证落盘目录（相对游戏工作目录）；native {@code dumpdir=} 指向同一目录时最佳。 */
    public static final String DIR = "logs/contract-dump";

    /** 人工分析索引文件名（人类可读 TSV）。 */
    public static final String INDEX_FILE = "contract-dump-index.tsv";

    /** applied 请求/结果文件名（与 native ss_check.c 的契约一致）。 */
    public static final String APPLIED_REQUEST = "applied-request.tsv";
    public static final String APPLIED_RESULT = "applied-result.tsv";

    /** 等 native 结果的超时：超过它按失败处理并回退基线。 */
    public static final long APPLIED_TIMEOUT_MILLIS = 5_000L;

    private static final Map<String, Long> LAST_DUMP_AT = new ConcurrentHashMap<>();
    private static final Map<String, Long> LAST_HEALTHY_AT = new ConcurrentHashMap<>();

    /** 健康时捕获的 applied 指纹（class#method -> 快照）。 */
    private static final Map<String, Applied> APPLIED = new ConcurrentHashMap<>();

    private static final AtomicLong DUMP_OK = new AtomicLong();
    private static final AtomicLong DUMP_FAIL = new AtomicLong();
    private static final AtomicLong APPLIED_OK = new AtomicLong();
    private static final AtomicLong APPLIED_FAIL = new AtomicLong();
    private static final AtomicLong BASELINE_OK = new AtomicLong();
    private static volatile String lastDetail = "尚未取证";
    private static volatile String lastSource = "none";
    private static volatile long lastAt;

    /** 已投递、等结果的 applied 请求（同一时刻只有一个；L0 取证本身按项限频）。 */
    private static volatile Pending pending;

    /**
     * 同一 tick 里多项同时请求时的排队区。
     *
     * <p>native 的请求通道在同一目录只认一个 `applied-request.tsv`，而 L0 一轮会给
     * 多个项同时取健康快照；旧实现后写覆盖先写，`getHealth` 的健康快照因此永久丢失，
     * L2 的 `source=applied` 前置永远不成立。这里只排队、不并发投递。
     */
    private static final ArrayDeque<Pending> QUEUED = new ArrayDeque<>();

    private static final Object PENDING_LOCK = new Object();

    private ContractProbeDump() {
    }

    /** 一次 applied 取证的结果。 */
    public record Applied(String className, String method, String desc, int length,
                          String sha12, String file, long atMillis) {
        public boolean complete() {
            return sha12 != null && !sha12.isBlank() && !"-".equals(sha12) && length > 0;
        }
    }

    private record Pending(String token, String item, String className, String method,
                           String requestMethod, String desc, String detail, long requestedAt,
                           boolean fallbackBaseline, boolean appliedMode, boolean baselineTried) {
        Pending markBaselineTried() {
            return new Pending(token, item, className, method, requestMethod, desc, detail,
                    requestedAt, fallbackBaseline, appliedMode, true);
        }

        Pending withRequestedAt(long now) {
            return new Pending(token, item, className, method, requestMethod, desc, detail, now,
                    fallbackBaseline, appliedMode, baselineTried);
        }
    }

    /**
     * 为一项可疑判定请求一次取证（applied 优先，失败回退基线）。
     *
     * @param item      探测项 id
     * @param className 目标类全名（点号内部名）
     * @param method    目标方法名
     * @param desc      JVM 描述符；未知用 {@code "*"}（native 按方法名匹配并回报实际 desc）
     * @param detail    判定明细（写进索引，便于事后对日志）
     * @return 本次是否真的排上了取证
     */
    public static boolean request(String item, String className, String method, String desc,
                                  String detail) {
        return request(item, className, method, desc, detail, true, "replaced");
    }

    /**
     * 健康快照：探针判 OK 时也请求一次 applied，用来在"被替换之前"缓存合规指纹。
     *
     * <p>L2 的 {@code before} 指纹与 {@code source=applied} 只能来自这种健康快照；
     * 被替换之后才 dump 到的 applied 字节是<b>对手的字节</b>，不能当回滚依据。
     */
    public static boolean requestHealthySnapshot(String item, String className, String method,
                                                 String desc, String detail) {
        if (appliedOf(className, method) != null) {
            return false; // 已有健康快照，不重复刷盘
        }
        return request(item, className, method, desc, detail, false, "healthy-snapshot");
    }

    private static boolean request(String item, String className, String method, String desc,
                                   String detail, boolean fallbackBaseline, String reasonTag) {
        long now = System.currentTimeMillis();
        boolean healthy = "healthy-snapshot".equals(reasonTag);
        Map<String, Long> throttle = healthy ? LAST_HEALTHY_AT : LAST_DUMP_AT;
        Long last = throttle.get(item);
        if (!ContractProbePolicy.dumpDue(now, last == null ? 0L : last)) {
            ModLog.logThrottled("contract.dump.skip." + reasonTag + "." + item,
                    ModLog.TICK_INTERVAL * 30,
                    ModLog.DEFENSE, "contract.dump ok=0 reason=throttled item=" + item
                            + " mode=" + reasonTag + " (每项每小时最多一次)");
            return false;
        }

        Path dir = Paths.get(configuredDumpDir());
        Path index = dir.resolve(INDEX_FILE);
        String effectiveDesc = desc == null || desc.isBlank() ? "*" : desc.trim();
        try {
            Files.createDirectories(dir);
            String line = ContractProbePolicy.dumpIndexLine(now, item, className, method,
                    dir.toAbsolutePath().toString(), true, detail);
            Files.writeString(index, line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            Path marker = dir.resolve(ContractProbePolicy.dumpMarkerName(now, item,
                    ZoneId.systemDefault()));
            Files.writeString(marker, "item=" + item + "\nclass=" + className + "\nmethod=" + method
                    + "\ndesc=" + effectiveDesc + "\nrequestedAt=" + now
                    + "\ndir=" + dir.toAbsolutePath()
                    + "\nrequestMode=" + (appliedConfigured() ? "applied" : "baseline")
                    + "\nnote=applied=GetBytecodes 当前已应用字节；baseline=ClassFileLoadHook 输入字节\n",
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE,
                    StandardOpenOption.TRUNCATE_EXISTING);
        } catch (Throwable t) {
            DUMP_FAIL.incrementAndGet();
            lastDetail = "item=" + item + " reason=io-error:" + t.getClass().getSimpleName();
            lastAt = now;
            ModLog.log(ModLog.DEFENSE, "contract.dump ok=0 item=" + item
                    + " reason=io-error:" + t.getClass().getSimpleName());
            return false;
        }

        LAST_DUMP_AT.put(item, now);
        if (healthy) {
            LAST_HEALTHY_AT.put(item, now);
        }
        lastAt = now;
        lastDetail = "item=" + item + " class=" + className + " mode=" + reasonTag;

        if (appliedConfigured()) {
            String token = Long.toHexString(now) + "-" + Integer.toHexString(item.hashCode());
            Pending next = new Pending(token, item, className, method,
                    resolveRuntimeMethodName(className, method, effectiveDesc),
                    effectiveDesc, detail, now, fallbackBaseline, true, false);
            synchronized (PENDING_LOCK) {
                if (pending != null) {
                    QUEUED.addLast(next);
                    DUMP_OK.incrementAndGet();
                    lastSource = "applied(queued)";
                    ModLog.log(ModLog.DEFENSE, "contract.dump request mode=applied item=" + item
                            + " class=" + className + " method=" + method + " desc=" + effectiveDesc
                            + " token=" + token + " queued behind=" + pending.item()
                            + " (同一时刻只允许一个 applied 请求)");
                    return true;
                }
                if (writeAppliedRequest(dir, token, className, next.requestMethod(), effectiveDesc)) {
                    pending = next;
                    DUMP_OK.incrementAndGet();
                    lastSource = "applied(requested)";
                    ModLog.log(ModLog.DEFENSE, "contract.dump request mode=applied item=" + item
                            + " class=" + className + " method=" + method
                            + " runtimeMethod=" + next.requestMethod() + " desc=" + effectiveDesc
                            + " token=" + token + " dir=" + dir.toAbsolutePath()
                            + " (等 native GetBytecodes；失败回退基线)");
                    return true;
                }
            }
            ModLog.log(ModLog.DEFENSE, "contract.dump request mode=applied item=" + item
                    + " ok=0 reason=request-write-failed -> fallback=baseline");
            pending = null;
        }
        return requestBaseline(item, className, method, effectiveDesc);
    }

    /** 走既有基线取证（dumpdir + retransform）。 */
    private static boolean requestBaseline(String item, String className, String method,
                                           String desc) {
        String unavailable = baselineUnavailableReason();
        if (unavailable != null) {
            DUMP_FAIL.incrementAndGet();
            lastDetail = "item=" + item + " reason=" + unavailable;
            lastAt = System.currentTimeMillis();
            lastSource = "baseline";
            ModLog.log(ModLog.DEFENSE, "contract.dump ok=0 item=" + item
                    + " reason=" + unavailable + " source=baseline"
                    + " hint=启动 native agent 时加 dumpdir=" + DIR
                    + ",dumpclasses=" + prefixOf(className));
            return false;
        }
        try {
            AgentHooks.requestContractDump(className);
            BASELINE_OK.incrementAndGet();
            lastSource = "baseline";
            lastDetail = "item=" + item + " class=" + className + " source=baseline";
            ModLog.log(ModLog.DEFENSE, "contract.dump ok=1 item=" + item
                    + " class=" + className + " method=" + method + " desc=" + desc
                    + " mode=baseline source=baseline dir=" + configuredDumpDir()
                    + " (基线=hook 链输入字节；不是最终生效字节)");
            return true;
        } catch (Throwable t) {
            DUMP_FAIL.incrementAndGet();
            lastDetail = "item=" + item + " reason=" + t.getClass().getSimpleName();
            ModLog.log(ModLog.DEFENSE, "contract.dump ok=0 item=" + item
                    + " reason=" + t.getClass().getSimpleName() + " source=baseline");
            return false;
        }
    }

    /**
     * 轮询 applied 结果（由 L0 每 tick 调用；只在有 pending 时做一次文件 stat/read）。
     *
     * <p>成功 → 记 {@code contract.dump mode=applied ok=1 source=applied} 并缓存指纹；
     * 失败/超时 → 记 {@code ok=0}，必要时回退基线并标注 {@code source=baseline}。
     */
    public static void poll() {
        Pending p = pending;
        if (p == null) {
            return;
        }
        long now = System.currentTimeMillis();
        Path dir = Paths.get(configuredDumpDir());
        Path result = dir.resolve(APPLIED_RESULT);
        Applied applied = null;
        String failReason = null;
        if (Files.isRegularFile(result)) {
            try {
                String text = Files.readString(result, StandardCharsets.UTF_8);
                Map<String, String> kv = parseKv(text);
                if (p.token.equals(kv.getOrDefault("token", ""))) {
                    if ("1".equals(kv.getOrDefault("ok", "0"))) {
                        String sha12 = kv.getOrDefault("sha12", "-");
                        int len = parseInt(kv.get("len"));
                        String file = kv.getOrDefault("file", "-");
                        String cls = kv.getOrDefault("class", p.className);
                        String desc = kv.getOrDefault("desc", p.desc);
                        // 缓存键必须用 L0 的成员名（getHealth / isDeadOrDying），不是运行时 SRG 名；
                        // 否则 appliedOf(named) 永远查不到，L2 的 source=applied 前置无法成立。
                        applied = new Applied(cls, p.method, desc, len, sha12, file, now);
                    } else {
                        failReason = kv.getOrDefault("reason", "applied-failed");
                    }
                }
            } catch (Throwable t) {
                failReason = "result-read:" + t.getClass().getSimpleName();
            }
            try {
                Files.deleteIfExists(result);
            } catch (Throwable ignored) {
                // 删除失败不影响本轮结论
            }
        }

        if (applied != null && applied.complete()) {
            APPLIED.put(key(applied.className(), applied.method()), applied);
            APPLIED_OK.incrementAndGet();
            lastSource = "applied";
            lastDetail = "item=" + p.item + " class=" + applied.className()
                    + " method=" + applied.method() + " source=applied";
            pending = null;
            ModLog.log(ModLog.DEFENSE, "contract.dump mode=applied ok=1 source=applied item="
                    + p.item + " class=" + applied.className() + " method=" + applied.method()
                    + " runtimeMethod=" + p.requestMethod()
                    + " desc=" + applied.desc() + " len=" + applied.length()
                    + " sha12=" + applied.sha12() + " file=" + applied.file()
                    + " (最终生效字节；L2 合规指纹的唯一来源)");
            startNextPending();
            return;
        }

        boolean timedOut = now - p.requestedAt >= APPLIED_TIMEOUT_MILLIS;
        if (failReason == null && !timedOut) {
            return; // 还没结果，下个 tick 再看
        }
        APPLIED_FAIL.incrementAndGet();
        String reason = failReason == null ? "timeout" : failReason;
        lastDetail = "item=" + p.item + " reason=" + reason;
        lastSource = "none";
        ModLog.log(ModLog.DEFENSE, "contract.dump mode=applied ok=0 item=" + p.item + " reason="
                + reason + " (不影响 L0 判定)");
        pending = null;
        if (p.fallbackBaseline && !p.baselineTried) {
            requestBaseline(p.item, p.className, p.method, p.desc);
        }
        startNextPending();
    }

    /** 把排队中的下一个 applied 请求投递出去（同目录只允许一个在途）。 */
    private static void startNextPending() {
        synchronized (PENDING_LOCK) {
            while (pending == null && !QUEUED.isEmpty()) {
                Pending next = QUEUED.removeFirst();
                Path dir = Paths.get(configuredDumpDir());
                long now = System.currentTimeMillis();
                Pending started = next.withRequestedAt(now);
                if (writeAppliedRequest(dir, started.token(), started.className(),
                        started.requestMethod(), started.desc())) {
                    pending = started;
                    ModLog.log(ModLog.DEFENSE, "contract.dump request mode=applied item="
                            + started.item() + " class=" + started.className()
                            + " runtimeMethod=" + started.requestMethod()
                            + " token=" + started.token() + " (queued-request started)");
                } else {
                    APPLIED_FAIL.incrementAndGet();
                    ModLog.log(ModLog.DEFENSE, "contract.dump request mode=applied item="
                            + started.item() + " ok=0 reason=request-write-failed");
                }
            }
        }
    }

    private static boolean writeAppliedRequest(Path dir, String token, String className,
                                               String method, String desc) {
        try {
            Path target = dir.resolve(APPLIED_REQUEST);
            Path temp = dir.resolve(APPLIED_REQUEST + ".tmp");
            String text = "token=" + token + "\nclass=" + className + "\nmethod=" + method
                    + "\ndesc=" + desc + "\n";
            Files.writeString(temp, text, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.TRUNCATE_EXISTING);
            try {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING,
                        StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException ignored) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING);
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    private static Map<String, String> parseKv(String text) {
        Map<String, String> map = new LinkedHashMap<>();
        if (text == null) {
            return map;
        }
        for (String line : text.split("\\R")) {
            int eq = line.indexOf('=');
            if (eq > 0) {
                map.put(line.substring(0, eq).trim(), line.substring(eq + 1).trim());
            }
        }
        return map;
    }

    private static int parseInt(String raw) {
        try {
            return raw == null ? 0 : Integer.parseInt(raw.trim());
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    /** 已缓存的健康 applied 快照；没有返回 {@code null}。 */
    public static Applied appliedOf(String className, String method) {
        if (className == null || method == null) {
            return null;
        }
        return APPLIED.get(key(className, method));
    }

    /** 所有已缓存快照（测试/状态用；只读副本）。 */
    public static List<Applied> appliedSnapshots() {
        return List.copyOf(new ArrayList<>(APPLIED.values()));
    }

    private static String key(String className, String method) {
        return className + "#" + method;
    }

    /** applied 取证是否已配置（native options 里 {@code applydump=1}）。 */
    public static boolean appliedConfigured() {
        String options = nativeOptions();
        if (options != null) {
            String lower = options.toLowerCase(Locale.ROOT);
            if (lower.contains("applydump=1") || lower.contains("applydump=on")
                    || lower.contains("applydump=true")) {
                return true;
            }
        }
        return false;
    }

    /** 基线取证能力是否不可用；可用时返回 {@code null}。 */
    private static String baselineUnavailableReason() {
        if (AgentStatus.channel() != AgentStatus.Channel.NATIVE) {
            return "native-not-attached";
        }
        if (!dumpConfigured()) {
            return "dumpdir-not-configured";
        }
        return null;
    }

    /** options 里是否出现过 {@code dumpdir=}（config 或启动参数任一即可）。 */
    public static boolean dumpConfigured() {
        return configuredDumpDir() != null;
    }

    /** 从 native options / 启动参数里取 {@code dumpdir=}；没有返回 {@code DIR}。 */
    public static String configuredDumpDir() {
        String dir = extractOption("dumpdir");
        return dir == null || dir.isBlank() ? DIR : dir;
    }

    private static String extractOption(String key) {
        String options = nativeOptions();
        if (options != null) {
            for (String part : options.split("[,;]")) {
                int eq = part.indexOf('=');
                if (eq > 0 && part.substring(0, eq).trim().equalsIgnoreCase(key)) {
                    String value = part.substring(eq + 1).trim();
                    if (!value.isEmpty()) {
                        return value;
                    }
                }
            }
        }
        return null;
    }

    /** native options（config 优先；启动参数里 {@code -agentpath:...=...} 也算）。 */
    private static String nativeOptions() {
        try {
            String options = AgentConfig.get(NativeChannel.PROP_OPTIONS);
            if (options != null && !options.isBlank()) {
                return options;
            }
        } catch (Throwable ignored) {
            // 读配置失败不影响启动参数检查
        }
        try {
            for (String arg : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
                if (arg != null && arg.startsWith("-agentpath:")) {
                    int eq = arg.indexOf('=');
                    if (eq > 0) {
                        return arg.substring(eq + 1);
                    }
                }
            }
        } catch (Throwable ignored) {
            // 拿不到启动参数：按"没配"处理
        }
        return null;
    }

    /** 由类名推出一个够用的 {@code dumpclasses} 前缀（只用于日志提示）。 */
    private static String prefixOf(String className) {
        if (className == null) {
            return "<包前缀>.";
        }
        int dot = className.lastIndexOf('.');
        return dot > 0 ? className.substring(0, dot + 1) : className;
    }

    /** 状态行：次数 / 最近一次 / 来源。 */
    public static String describe() {
        return "次数=" + (DUMP_OK.get() + DUMP_FAIL.get())
                + " ok=" + DUMP_OK.get() + " fail=" + DUMP_FAIL.get()
                + " applied=" + APPLIED_OK.get() + "/" + (APPLIED_OK.get() + APPLIED_FAIL.get())
                + " 基线=" + BASELINE_OK.get()
                + " 快照=" + APPLIED.size()
                + " 最近来源=" + lastSource
                + " 最近=" + lastDetail
                + " 目录=" + configuredDumpDir();
    }

    /** 已缓存快照的摘要（状态行/测试用）。 */
    public static String describeSnapshots() {
        if (APPLIED.isEmpty()) {
            return "无";
        }
        List<String> parts = new ArrayList<>();
        for (Applied applied : APPLIED.values()) {
            parts.add(applied.className() + "#" + applied.method()
                    + " sha12=" + applied.sha12() + " len=" + applied.length());
        }
        return String.join("; ", parts);
    }

    /**
     * 把 L0 的成员名解析成运行时方法名（生产域是 SRG，例如 getHealth → m_21223_）。
     *
     * <p>native 的 {@code GetClassMethods} 只认运行时名；直接拿 Mojang 名请求会
     * {@code method-not-found}（真机 2026-12-12 首次补验 applied 时实测）。这里只做
     * "同描述符、同声明类"的名字解析：找不到/多候选就原样返回，行为与旧版一致。
     *
     * <p><b>回归项：R-EOL-28（03-回归清单.md）</b>——"按名字请求 native 之前必须解析 SRG 名"。
     * 这条不是可选优化：不解析就一定拿到 {@code method-not-found}，而且是**静默**的
     * （applied 指纹为空，看起来像"没配置"，不像"名字写错了"）。以后任何新增的
     * {@code applied*} / {@code GetBytecodes} 按名请求都必须先走这里（或等价的解析）。
     */
    /** L0 白名单里需要 applied 指纹的成员：Mojang 名 → 1.20.1 生产域 SRG 名。 */
    private static final Map<String, String> SRG_NAMES = Map.of(
            "getHealth", "m_21223_",
            "isDeadOrDying", "m_21224_");

    private static String resolveRuntimeMethodName(String className, String method, String desc) {
        if (className == null || method == null || desc == null || "*".equals(desc)) {
            return method;
        }
        try {
            // 直接走模组自己的类加载器：它一定能看到 MC 类，且不依赖 watchdog 是否在跑
            // （watchdog=0 时 AgentInstrumentation 还没接通，真机首次补验就卡在这里）。
            Class<?> type = Class.forName(className, false, ContractProbeDump.class.getClassLoader());
            String sole = null;
            int matches = 0;
            String known = SRG_NAMES.get(method);
            for (java.lang.reflect.Method candidate : type.getDeclaredMethods()) {
                if (!desc.equals(descriptorOf(candidate))) {
                    continue;
                }
                if (method.equals(candidate.getName())) {
                    return method; // 开发域：本来就是 Mojang 名
                }
                if (known != null && known.equals(candidate.getName())) {
                    return known; // 生产域：已知 SRG 名，且确实存在于这个类
                }
                sole = candidate.getName();
                matches++;
            }
            // 没有已知映射时只接受唯一候选；多个同描述符方法不能猜（会取错重载/读数）。
            if (matches == 1) {
                return sole;
            }
        } catch (Throwable ignored) {
            // 解析失败就原样请求：native 会回 method-not-found，不影响判定。
        }
        return method;
    }

    private static String descriptorOf(java.lang.reflect.Method method) {
        StringBuilder sb = new StringBuilder("(");
        for (Class<?> parameter : method.getParameterTypes()) {
            sb.append(descriptorOf(parameter));
        }
        return sb.append(')').append(descriptorOf(method.getReturnType())).toString();
    }

    private static String descriptorOf(Class<?> type) {
        if (type.isPrimitive()) {
            if (type == void.class) return "V";
            if (type == boolean.class) return "Z";
            if (type == byte.class) return "B";
            if (type == char.class) return "C";
            if (type == short.class) return "S";
            if (type == int.class) return "I";
            if (type == long.class) return "J";
            if (type == float.class) return "F";
            if (type == double.class) return "D";
            return "V";
        }
        if (type.isArray()) {
            return "[" + descriptorOf(type.getComponentType());
        }
        return "L" + type.getName().replace('.', '/') + ";";
    }

    /** 测试/换档清理（不删除 native 已写出的文件）。 */
    public static void reset() {
        LAST_DUMP_AT.clear();
        APPLIED.clear();
        DUMP_OK.set(0L);
        DUMP_FAIL.set(0L);
        APPLIED_OK.set(0L);
        APPLIED_FAIL.set(0L);
        BASELINE_OK.set(0L);
        synchronized (PENDING_LOCK) {
            pending = null;
            QUEUED.clear();
        }
        lastDetail = "尚未取证";
        lastSource = "none";
        lastAt = 0L;
    }
}
