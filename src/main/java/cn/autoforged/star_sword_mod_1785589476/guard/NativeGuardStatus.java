package cn.autoforged.star_sword_mod_1785589476.guard;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.Locale;
import java.util.Map;

/**
 * 读取 native 侧真实守卫状态文件（{@code <logdir>/guards-native.status}）。
 *
 * <p>只做只读文本解析：文件不存在/格式异常一律返回空表，由调用方显示
 * {@code native=not-installed}，绝不把“不知道”写成 installed。native 文件由
 * {@code ss_guardhooks.c} 写入；默认路径与 native 的 log 目录规则一致
 * （{@code star_sword.native.options} 的 {@code log=} 同目录），测试可用
 * {@code -Dstar_sword.guards.status=<path>} 覆盖。
 */
public final class NativeGuardStatus {

    public static final String PROP_STATUS = "star_sword.guards.status";

    private NativeGuardStatus() {
    }

    /** 返回某一行（如 {@code jvmtilock} / {@code injectguard}）的 key=value 表；没有则空表。 */
    public static Map<String, String> line(String prefix) {
        Map<String, String> fields = new LinkedHashMap<>();
        try {
            Path path = statusPath();
            if (path == null || !Files.isRegularFile(path)) {
                return fields;
            }
            String text = Files.readString(path, StandardCharsets.UTF_8);
            for (String raw : text.split("\\R")) {
                String line = raw.trim();
                if (line.isEmpty() || !line.startsWith(prefix)) {
                    continue;
                }
                int start = 0;
                // 行首形如 "jvmtilock: mode=report ..."，去掉 "<prefix>:" 与空白后按空白切字段。
                int colon = line.indexOf(':');
                if (colon >= 0) {
                    start = colon + 1;
                }
                for (String token : line.substring(start).trim().split("\\s+")) {
                    int eq = token.indexOf('=');
                    if (eq > 0) {
                        fields.put(token.substring(0, eq), token.substring(eq + 1));
                    }
                }
                return fields;
            }
        } catch (Throwable ignored) {
            // 读不到 = 未安装；调用方显示 native=not-installed。
        }
        return fields;
    }

    public static String value(String prefix, String key, String fallback) {
        String value = line(prefix).get(key);
        return value == null || value.isBlank() ? fallback : value;
    }

    public static long number(String prefix, String key) {
        try {
            return Long.parseLong(value(prefix, key, "0"));
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /** 与 native 同源的状态文件路径；找不到日志目录时回落到 {@code logs/guards-native.status}。 */
    public static Path statusPath() {
        try {
            String explicit = System.getProperty(PROP_STATUS);
            if (explicit != null && !explicit.isBlank()) {
                return Path.of(explicit.trim());
            }
            String nativeOptions = System.getProperty("star_sword.native.options");
            if (nativeOptions != null && !nativeOptions.isBlank()) {
                for (String segment : nativeOptions.split("[,;]")) {
                    String trimmed = segment.trim();
                    if (!trimmed.regionMatches(true, 0, "log=", 0, 4)) {
                        continue;
                    }
                    String logPath = trimmed.substring(4).trim();
                    int slash = Math.max(logPath.lastIndexOf('/'), logPath.lastIndexOf('\\'));
                    if (slash >= 0) {
                        return Path.of(logPath.substring(0, slash + 1) + "guards-native.status");
                    }
                }
            }
            Path fallback = Path.of(System.getProperty("user.dir", "."), "logs",
                    "guards-native.status");
            if (Files.isRegularFile(fallback)) {
                return fallback;
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static String modeToken(String raw, String fallback) {
        return raw == null || raw.isBlank() ? fallback : raw.trim().toLowerCase(Locale.ROOT);
    }
}
