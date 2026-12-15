package cn.autoforged.star_sword_mod_1785589476.entry;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * <b>服务席位自排除（C3）</b>：只摘掉“本 jar 自己提供的 provider”，外来 provider 一律保留。
 *
 * <p>背景：把同一个服务接口写进 {@code META-INF/services/*} 后，如果 excluder 无差别清空
 * provider 列表，会连自己的进场服务一起摘掉（自伤）。C3 的边界是：
 * <ul>
 *   <li>只过滤 {@link #isOwnClass(String)} 为真的 provider（本包 / 本模组前缀）；</li>
 *   <li>丢席位写 {@code seat.stripped} 日志，<b>同一 service 每 60 秒最多一行</b>；</li>
 *   <li>本类自身<b>不重加</b>我方 provider（{@link #readdOwnDefault()} 恒为 {@code false}）；
 *       I1 的运行期默认是 {@code seatguard=readd-own}，重加由 {@link SeatGuardRuntime} 负责，
 *       只有显式 {@code -Dstar_sword.seatguard.readd=true} 才让本类也参与重加判定）；</li>
 *   <li>任何内部失败只 WARN，返回输入原样，绝不阻断启动。</li>
 * </ul>
 *
 * <p>纯 JDK；不持有 {@code Class}，可离线回归。
 */
public final class ServiceSelfExcluder {

    /** 本模组包前缀。 */
    public static final String SELF_PREFIX = "cn.autoforged.star_sword_mod_1785589476.";

    /** 3-0/3-2：早期服务 companion jar 的包前缀。 */
    public static final String SELF_EARLY_PREFIX = "cn.autoforged.star_sword_early.";

    /** 本模组资源路径前缀（services 文件里偶尔出现斜杠形式）。 */
    public static final String SELF_RESOURCE_PREFIX = "cn/autoforged/star_sword_mod_1785589476/";

    /** 3-0/3-2：companion jar 的资源路径前缀。 */
    public static final String SELF_EARLY_RESOURCE_PREFIX = "cn/autoforged/star_sword_early/";

    /** 本模组 modid 前缀。 */
    public static final String SELF_MOD_PREFIX = "star_sword_mod_1785589476";

    /** 同一 service 的丢席位日志窗口。 */
    public static final long STRIP_LOG_WINDOW_MS = 60_000L;

    /** 显式重加开关：默认关；值由上层策略读取，本类只提供判定。 */
    public static final String PROP_READD = "star_sword.seatguard.readd";

    private static final String WARN_PREFIX = "[star_sword:seats] WARN ";

    private static final Map<String, Long> LAST_STRIP_LOG = new ConcurrentHashMap<>();

    private static final AtomicLong STRIPPED_TOTAL = new AtomicLong();

    private static volatile LongSupplier clock = System::currentTimeMillis;

    private static volatile Consumer<String> logSink = System.err::println;

    private ServiceSelfExcluder() {
    }

    /**
     * 一个待过滤的 provider 声明。{@code source} 可留空（只按类名判定归属）。
     */
    public record ProviderRef(String service, String providerClass, String source) {

        public ProviderRef {
            service = service == null ? "" : service;
            providerClass = providerClass == null ? "" : providerClass;
            source = source == null ? "" : source;
        }

        public ProviderRef(String service, String providerClass) {
            this(service, providerClass, "");
        }
    }

    /** 本包 / 本模组前缀判定（兼容点号、斜杠、modid 三种写法）。 */
    public static boolean isOwnClass(String className) {
        if (className == null) {
            return false;
        }
        String name = className.trim();
        if (name.isEmpty()) {
            return false;
        }
        return name.startsWith(SELF_PREFIX)
                || name.equals("cn.autoforged.star_sword_mod_1785589476")
                || name.startsWith(SELF_EARLY_PREFIX)
                || name.startsWith(SELF_EARLY_RESOURCE_PREFIX)
                || name.startsWith(SELF_RESOURCE_PREFIX)
                || name.startsWith(SELF_MOD_PREFIX + ".")
                || name.startsWith(SELF_MOD_PREFIX + "/");
    }

    /** 默认<b>不</b>重加我方 provider。 */
    public static boolean readdOwnDefault() {
        return false;
    }

    /** 是否显式要求重加（默认 false，不改变 C3 的默认姿态）。 */
    public static boolean readdOwnEnabled() {
        try {
            return Boolean.parseBoolean(System.getProperty(PROP_READD, "false"));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 过滤入口：返回去掉我方 provider 后的只读列表；顺序保持不变。 */
    public static List<ProviderRef> stripOwn(List<ProviderRef> refs) {
        if (refs == null || refs.isEmpty()) {
            return List.of();
        }
        try {
            List<ProviderRef> kept = new ArrayList<>(refs.size());
            Map<String, List<String>> stripped = new java.util.LinkedHashMap<>();
            int removed = 0;
            for (ProviderRef ref : refs) {
                if (ref == null) {
                    warn("null provider ref ignored");
                    continue;
                }
                if (isOwnClass(ref.providerClass())) {
                    removed++;
                    stripped.computeIfAbsent(ref.service(), key -> new ArrayList<>())
                            .add(ref.providerClass());
                } else {
                    kept.add(ref);
                }
            }
            if (removed > 0) {
                STRIPPED_TOTAL.addAndGet(removed);
                long now = nowMillis();
                for (Map.Entry<String, List<String>> item : stripped.entrySet()) {
                    if (!markStripLog(item.getKey(), now)) {
                        continue;
                    }
                    String service = item.getKey().isBlank() ? "<unknown>" : item.getKey();
                    emit("WARN seat.stripped service=" + service
                            + " count=" + item.getValue().size()
                            + " providers=" + String.join(",", item.getValue()));
                }
            }
            return Collections.unmodifiableList(kept);
        } catch (Throwable t) {
            warn("seat.stripped failed: " + t);
            return Collections.unmodifiableList(new ArrayList<>(refs));
        }
    }

    /** 语义化别名：只排除“自己的” provider。 */
    public static List<ProviderRef> excludeOwn(List<ProviderRef> refs) {
        return stripOwn(refs);
    }

    /** 语义化别名：过滤本 jar 提供的 provider。 */
    public static List<ProviderRef> filterOwn(List<ProviderRef> refs) {
        return stripOwn(refs);
    }

    /** 供诊断 / 测试读取：累计被摘掉的 provider 数。 */
    public static long strippedCount() {
        return STRIPPED_TOTAL.get();
    }

    /** 测试钩子：清空限频表、计数与日志/时钟覆盖。 */
    public static void resetForTest() {
        LAST_STRIP_LOG.clear();
        STRIPPED_TOTAL.set(0L);
        clock = System::currentTimeMillis;
        logSink = System.err::println;
    }

    /** 测试钩子：注入时钟（毫秒）。传 {@code null} 恢复系统时钟。 */
    public static void setClockForTest(LongSupplier supplier) {
        clock = supplier == null ? System::currentTimeMillis : supplier;
    }

    /** 测试钩子：注入日志收集器；传 {@code null} 恢复 stderr。 */
    public static void setLogSink(Consumer<String> sink) {
        logSink = sink == null ? System.err::println : sink;
    }

    /** 同 service 是否允许在本时刻打一行 {@code seat.stripped}。 */
    static synchronized boolean markStripLog(String service, long nowMs) {
        String key = service == null ? "" : service;
        Long last = LAST_STRIP_LOG.get(key);
        if (last != null && nowMs - last < STRIP_LOG_WINDOW_MS) {
            return false;
        }
        LAST_STRIP_LOG.put(key, nowMs);
        return true;
    }

    private static long nowMillis() {
        try {
            return clock.getAsLong();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private static void emit(String line) {
        try {
            Consumer<String> sink = logSink;
            if (sink != null) {
                sink.accept(line);
            }
        } catch (Throwable ignored) {
            // 日志失败不影响过滤结果。
        }
    }

    private static void warn(String message) {
        try {
            System.err.println(WARN_PREFIX + message);
        } catch (Throwable ignored) {
            // 静默：绝不让观测代码成为故障点。
        }
    }
}
