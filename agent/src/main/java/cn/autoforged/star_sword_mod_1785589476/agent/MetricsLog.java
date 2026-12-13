package cn.autoforged.star_sword_mod_1785589476.agent;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * ⓪ 的转正指标埋点：{@code logs/star_sword/metrics.jsonl}（追加 JSONL）。
 *
 * <p>本类只做<b>进程内计数器 + 追加写</b>，不解析日志、不依赖日志格式。
 * 计数器同时发布到系统属性 {@code star_sword.metrics.<name>}，让模组侧
 * {@code /starsword agent status} 的"闭环指标"行直接读同一份事实（跨类加载器只共享系统属性）。
 *
 * <p>指标名固定为设计文档 §6.5 的闭环指标：{@code s3.isolation} / {@code s3.restore} /
 * {@code s3.flapping} / {@code s3.effective} / {@code l2.rollback} / {@code l2.effective} /
 * {@code reclaim.call}；{@code s3.readd} 是旧命名兼容位（不再新增，还原用 {@code s3.restore}）。
 * ⓪ 的 {@code startup.integrity} 事件也走本类追加。
 *
 * <p>写失败绝不影响主流程（fail-open）。
 */
public final class MetricsLog {

    public static final String PROP_FILE = "star_sword.metrics.file";

    public static final String S3_ISOLATION = "s3.isolation";
    public static final String S3_READD = "s3.readd";
    public static final String S3_RESTORE = "s3.restore";
    public static final String S3_FLAPPING = "s3.flapping";
    public static final String S3_EFFECTIVE = "s3.effective";
    public static final String L2_ROLLBACK = "l2.rollback";
    public static final String L2_EFFECTIVE = "l2.effective";
    public static final String RECLAIM_CALL = "reclaim.call";

    private static final String[] NAMES = {
            S3_ISOLATION, S3_READD, S3_RESTORE, S3_FLAPPING, S3_EFFECTIVE,
            L2_ROLLBACK, L2_EFFECTIVE, RECLAIM_CALL
    };

    private static final Map<String, AtomicLong> COUNTERS = new ConcurrentHashMap<>();
    private static final Object FILE_LOCK = new Object();

    static {
        for (String name : NAMES) {
            COUNTERS.put(name, new AtomicLong());
            publish(name, 0L);
        }
    }

    private MetricsLog() {
    }

    /** 计数器 +1，并追加一行 JSONL。未知名字也接受（为后续指标预埋）。 */
    public static void increment(String name) {
        if (name == null || name.isBlank()) {
            return;
        }
        String key = normalize(name);
        AtomicLong counter = COUNTERS.computeIfAbsent(key, ignored -> new AtomicLong());
        long value = counter.incrementAndGet();
        publish(key, value);
        append("counter", "metric=" + key + " value=" + value);
    }

    /** 读当前计数（没有则为 0）。 */
    public static long count(String name) {
        if (name == null) {
            return 0L;
        }
        AtomicLong counter = COUNTERS.get(normalize(name));
        return counter == null ? 0L : counter.get();
    }

    /** 状态行：五个固定指标，顺序稳定。 */
    public static String describe() {
        StringBuilder out = new StringBuilder();
        for (String name : NAMES) {
            if (out.length() > 0) {
                out.append(' ');
            }
            out.append(name).append('=').append(count(name));
        }
        return out.toString();
    }

    /** 记录一次非计数事件（例如 startup.integrity / manifest 摘要）。 */
    public static void event(String event, String detail) {
        if (event == null || event.isBlank()) {
            return;
        }
        append(event, detail);
    }

    /** 系统属性名（与 {@link #increment(String)} 一致）。 */
    public static String propertyName(String name) {
        return "star_sword.metrics." + normalize(name);
    }

    /** 给状态行读系统属性（跨类加载器；没有则 0）。 */
    public static String describeFromProperties() {
        StringBuilder out = new StringBuilder();
        for (String name : NAMES) {
            if (out.length() > 0) {
                out.append(' ');
            }
            long value;
            try {
                value = Long.parseLong(System.getProperty(propertyName(name), "0"));
            } catch (Throwable ignored) {
                value = 0L;
            }
            out.append(name).append('=').append(value);
        }
        return out.toString();
    }

    private static String normalize(String name) {
        return name.trim().toLowerCase(Locale.ROOT);
    }

    private static void publish(String name, long value) {
        try {
            System.setProperty(propertyName(name), Long.toString(value));
        } catch (Throwable ignored) {
            // 安全管理器拒绝写属性：只影响模组侧展示，不影响指标文件
        }
    }

    private static Path metricsFile() {
        String raw = null;
        try {
            raw = System.getProperty(PROP_FILE);
        } catch (Throwable ignored) {
            // fall through
        }
        Path path = (raw == null || raw.isBlank())
                ? Paths.get("logs", "star_sword", "metrics.jsonl")
                : Paths.get(raw.trim());
        return path.toAbsolutePath().normalize();
    }

    private static void append(String event, String fields) {
        try {
            Path file = metricsFile();
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            StringBuilder line = new StringBuilder(160);
            line.append("{\"ts\":\"").append(Instant.now()).append('"')
                    .append(",\"event\":\"").append(escape(event)).append('"');
            if (fields != null && !fields.isBlank()) {
                line.append(",\"detail\":\"").append(escape(fields)).append('"');
            }
            line.append(",\"pid\":").append(ProcessHandle.current().pid()).append("}\n");
            synchronized (FILE_LOCK) {
                Files.writeString(file, line.toString(), StandardCharsets.UTF_8,
                        StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            }
        } catch (Throwable ignored) {
            // 指标写失败不影响主流程
        }
    }

    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder out = new StringBuilder(value.length() + 8);
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.toString();
    }

    /** 便于测试/诊断：五个名字的只读副本。 */
    public static String[] names() {
        return NAMES.clone();
    }

    /** 给状态行用的快照（不依赖日志文件）。 */
    public static Map<String, Long> snapshot() {
        Map<String, Long> out = new LinkedHashMap<>();
        for (String name : NAMES) {
            out.put(name, count(name));
        }
        return out;
    }
}
