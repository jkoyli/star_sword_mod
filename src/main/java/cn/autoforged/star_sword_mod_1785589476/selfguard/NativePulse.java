package cn.autoforged.star_sword_mod_1785589476.selfguard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Locale;

/**
 * native 心跳文件的只读采样器（P4）。
 *
 * <p>native 侧（JVMTI）每 2s 原子覆盖写 {@code logs/star_sword.heartbeat}，文件里既有
 * {@code cflh=<n>}（ClassFileLoadHook 累计回调数），也有 {@code ts=<epoch millis>}。本类提供两个
 * 采样：
 * <ul>
 *   <li>{@link #cflhCount()}：只读 CFLH 计数，作为“回调进度/诊断”信号；</li>
 *   <li>{@link #pulseCount()}：优先 {@code beat=}、其次 {@code ts=}，作为 native 线程的
 *       <b>存活脉冲</b>——安静服务端可能长时间没有类加载，CFLH 不涨不代表 native 死了。</li>
 * </ul>
 * 两者都是文件不存在/读失败/字段非法 ⇒ {@link Long#MIN_VALUE}；最多每
 * {@value #MIN_READ_INTERVAL_MILLIS}ms 重读一次，避免每 tick 都打磁盘。
 * {@link #pulseCount()} 还会校验 {@code pid=}：别的进程的旧心跳不会被当成本进程存活。
 *
 * <p>路径优先级：系统属性 {@value #PROP_HEARTBEAT_FILE} →
 * {@code logs/star_sword.heartbeat}。纯 JDK，不引用 MC/Forge。
 */
public final class NativePulse {

    /** 覆盖心跳文件路径的系统属性（测试/多实例部署用）。 */
    public static final String PROP_HEARTBEAT_FILE = "star_sword.heartbeat.file";

    /** 默认心跳文件位置。 */
    public static final Path DEFAULT_HEARTBEAT_FILE =
            Paths.get("logs", "star_sword.heartbeat");

    /** 两次磁盘读取之间的最小间隔。 */
    public static final long MIN_READ_INTERVAL_MILLIS = 500L;

    /** 缺失/非法时的稳定哨兵值（两次评估相等 ⇒ 判死）。 */
    public static final long MISSING = Long.MIN_VALUE;

    private static final Object LOCK = new Object();

    private static long cached = MISSING;
    private static long lastReadAtMillis;
    private static boolean readOnce;

    /** 心跳超过该毫秒数未刷新即视为 native 线程已死（与外部 watchdog 的 8s 对齐）。 */
    public static final long STALE_MILLIS = 8_000L;

    private static long cachedPulse = MISSING;
    private static long lastPulseReadAtMillis;
    private static boolean pulseReadOnce;

    /** {@link #freshPulse()} 最近一次看到的有效 ts；心跳过期后用它当冻结值。 */
    private static long lastFreshTimestamp = MISSING;

    private NativePulse() {
    }

    /** 当前心跳文件路径（每次都读属性，方便测试/热切换）。 */
    public static Path heartbeatFile() {
        String raw = null;
        try {
            raw = System.getProperty(PROP_HEARTBEAT_FILE);
        } catch (SecurityException ignored) {
            // 受限环境回落默认路径
        }
        if (raw == null || raw.isBlank()) {
            return DEFAULT_HEARTBEAT_FILE;
        }
        try {
            return Paths.get(raw.trim());
        } catch (RuntimeException badPath) {
            return DEFAULT_HEARTBEAT_FILE;
        }
    }

    /**
     * 最近一次读到的 {@code cflh} 计数；文件缺失/解析失败返回 {@link #MISSING}。
     *
     * <p>500ms 内重复调用直接返回缓存值，因此可以安全地由 native 线程与 2s 监控线程
     * 同时高频调用。
     */
    public static long cflhCount() {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            if (readOnce && now - lastReadAtMillis >= 0
                    && now - lastReadAtMillis < MIN_READ_INTERVAL_MILLIS) {
                return cached;
            }
            cached = read(heartbeatFile());
            lastReadAtMillis = now;
            readOnce = true;
            return cached;
        }
    }

    /** 清空缓存（测试用）；下次调用必然重新读盘。 */
    public static void reset() {
        synchronized (LOCK) {
            cached = MISSING;
            lastReadAtMillis = 0L;
            readOnce = false;
            cachedPulse = MISSING;
            lastPulseReadAtMillis = 0L;
            pulseReadOnce = false;
            lastFreshTimestamp = MISSING;
        }
    }

    /**
     * native 存活脉冲：优先取心跳里的 {@code beat=}，其次 {@code ts=}（native 每 2s 覆盖）。
     *
     * <p>为什么不能用 {@link #cflhCount()} 单独判活：CFLH 只在类加载/retransform 时增长，
     * 安静的服务端可能几分钟没有回调；拿它当“native 死了”会误报降级。心跳时间戳只要
     * 还在变化，就证明 native 心跳线程还活着；线程停了/进程没了，值就冻结。CFLH 计数
     * 仍由 {@link #cflhCount()} 保留，用于诊断回调和进度。
     *
     * <p>若心跳里带 {@code pid=} 且与当前进程不一致，返回 {@link #MISSING}（不拿别的
     * 进程的旧心跳冒充自己活着）。
     */
    public static long pulseCount() {
        synchronized (LOCK) {
            long now = System.currentTimeMillis();
            if (pulseReadOnce && now - lastPulseReadAtMillis >= 0
                    && now - lastPulseReadAtMillis < MIN_READ_INTERVAL_MILLIS) {
                return cachedPulse;
            }
            cachedPulse = readPulse(heartbeatFile());
            lastPulseReadAtMillis = now;
            pulseReadOnce = true;
            return cachedPulse;
        }
    }

    /**
     * 更适合 {@link ChannelMonitor} 的存活信号：心跳新鲜时返回不断变化的 {@code nanoTime}
     * （证明 native 心跳线程还活着），心跳过期后返回冻结的 ts。
     *
     * <p>为什么不用单纯 {@link #pulseCount()}：它每 2s 才变一次，而 GuardRuntime 也约 2s
     * 采样一次，相位差会让两次采样读到同一个 ts，从而把“活着但刚好没刷新”误判成死。
     * 新鲜心跳 ⇒ 每次都不同的信号；心跳停了 ⇒ 信号冻结，下一次评估就判死。
     */
    public static long freshPulse() {
        long pulse = pulseCount();
        if (pulse == MISSING) {
            return MISSING;
        }
        long now = System.currentTimeMillis();
        if (pulse > 0L && now - pulse <= STALE_MILLIS && pulse - now <= STALE_MILLIS) {
            lastFreshTimestamp = pulse;
            return System.nanoTime();
        }
        // 心跳过期：返回最后一次看到的 ts（冻结值）；没有历史值时用当前过期 ts。
        return lastFreshTimestamp != MISSING ? lastFreshTimestamp : pulse;
    }

    private static long readPulse(Path file) {        if (file == null) {
            return MISSING;
        }
        try {
            if (!Files.isRegularFile(file)) {
                return MISSING;
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            long pid = parseLongValue(text, "pid");
            if (pid != MISSING && pid > 0 && pid != currentPid()) {
                return MISSING;
            }
            long beat = parseLongValue(text, "beat");
            if (beat != MISSING) {
                return beat;
            }
            long ts = parseLongValue(text, "ts");
            if (ts != MISSING) {
                return ts;
            }
            return parseCflh(text);
        } catch (IOException | RuntimeException broken) {
            return MISSING;
        }
    }

    private static long currentPid() {
        try {
            return ProcessHandle.current().pid();
        } catch (Throwable unavailable) {
            return -1L;
        }
    }

    /** 取最后一次出现的 {@code key=<long>}；缺失/非法返回 {@link #MISSING}。 */
    private static long parseLongValue(String text, String key) {
        if (text == null || key == null) {
            return MISSING;
        }
        String needle = key.toLowerCase(Locale.ROOT) + "=";
        String lower = text.toLowerCase(Locale.ROOT);
        int index = lower.lastIndexOf(needle);
        if (index < 0) {
            return MISSING;
        }
        int cursor = index + needle.length();
        int length = text.length();
        while (cursor < length && (text.charAt(cursor) == ' '
                || text.charAt(cursor) == '\t')) {
            cursor++;
        }
        int start = cursor;
        if (cursor < length && (text.charAt(cursor) == '-' || text.charAt(cursor) == '+')) {
            cursor++;
        }
        while (cursor < length && Character.isDigit(text.charAt(cursor))) {
            cursor++;
        }
        if (cursor == start || (cursor == start + 1
                && (text.charAt(start) == '-' || text.charAt(start) == '+'))) {
            return MISSING;
        }
        try {
            return Long.parseLong(text.substring(start, cursor));
        } catch (NumberFormatException overflow) {
            return MISSING;
        }
    }

    private static long read(Path file) {
        if (file == null) {
            return MISSING;
        }
        try {
            if (!Files.isRegularFile(file)) {
                return MISSING;
            }
            return parseCflh(Files.readString(file, StandardCharsets.UTF_8));
        } catch (IOException | RuntimeException broken) {
            return MISSING;
        }
    }

    /**
     * 从心跳文本解析 {@code cflh=<n>}。
     *
     * <p>只接受十进制整数；取文件中<b>最后一次</b>出现的 {@code cflh=}，兼容
     * {@code at=... pid=... cflh=123} 与多行历史追加两种格式。解析失败返回 {@link #MISSING}。
     */
    public static long parseCflh(String text) {
        if (text == null || text.isEmpty()) {
            return MISSING;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        int index = lower.lastIndexOf("cflh=");
        if (index < 0) {
            return MISSING;
        }
        int cursor = index + "cflh=".length();
        int length = text.length();
        while (cursor < length && (text.charAt(cursor) == ' '
                || text.charAt(cursor) == '\t')) {
            cursor++;
        }
        int start = cursor;
        if (cursor < length && (text.charAt(cursor) == '-' || text.charAt(cursor) == '+')) {
            cursor++;
        }
        while (cursor < length && Character.isDigit(text.charAt(cursor))) {
            cursor++;
        }
        if (cursor == start || (cursor == start + 1
                && (text.charAt(start) == '-' || text.charAt(start) == '+'))) {
            return MISSING;
        }
        try {
            return Long.parseLong(text.substring(start, cursor));
        } catch (NumberFormatException overflow) {
            return MISSING;
        }
    }
}
