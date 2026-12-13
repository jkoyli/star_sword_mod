package cn.autoforged.star_sword_mod_1785589476.helper;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * A4：死亡页守卫当前走的是 native 还是 Java fallback（纯 JDK，可离线验证）。
 *
 * <p>native 侧武装成功后写 {@code .deathtrap-native}：
 * <pre>
 *   pid=&lt;本进程 pid&gt;
 *   armed=1
 *   path=native
 *   reason=ok
 *   closes=N
 * </pre>
 * Java 只认 <b>pid 匹配且 armed=1</b> 的文件；文件缺失/过期 pid/armed=0 都返回
 * {@code java-fallback}（说明 native 没武装，守卫仍由 Java 侧承担）。
 */
public final class DeathTrapGuardMode {

    public static final String PROP_STATUS = "star_sword.deathtrap.nativeStatus";
    public static final String DEFAULT_STATUS = "config/star_sword/.deathtrap-native";
    public static final String NATIVE = "native";
    public static final String JAVA_FALLBACK = "java-fallback";

    private DeathTrapGuardMode() {
    }

    public static Path statusPath() {
        String raw = System.getProperty(PROP_STATUS, DEFAULT_STATUS);
        if (raw == null || raw.isBlank()) {
            raw = DEFAULT_STATUS;
        }
        return Paths.get(raw);
    }

    /** 当前模式：{@code native} 或 {@code java-fallback}。 */
    public static String mode() {
        return mode(statusPath());
    }

    /** 纯函数入口（测试用）：读给定状态文件。 */
    public static String mode(Path path) {
        long pid = currentPid();
        try {
            if (path == null || !Files.isRegularFile(path)) {
                return JAVA_FALLBACK;
            }
            long size = Files.size(path);
            if (size <= 0 || size > 4096) {
                return JAVA_FALLBACK;
            }
            String text = Files.readString(path, StandardCharsets.UTF_8);
            boolean armed = false;
            long filePid = -1L;
            for (String line : text.split("\\R")) {
                String trimmed = line.trim();
                int eq = trimmed.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = trimmed.substring(0, eq);
                String value = trimmed.substring(eq + 1);
                if ("armed".equals(key)) {
                    armed = "1".equals(value);
                } else if ("pid".equals(key)) {
                    try {
                        filePid = Long.parseLong(value.trim());
                    } catch (NumberFormatException ignored) {
                        filePid = -1L;
                    }
                }
            }
            return armed && filePid == pid ? NATIVE : JAVA_FALLBACK;
        } catch (Throwable ignored) {
            return JAVA_FALLBACK;
        }
    }

    public static long currentPid() {
        try {
            return ProcessHandle.current().pid();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    /** 状态行（进 {@code agent status}）。 */
    public static String describe() {
        return "deathtrap.guard=" + mode();
    }
}
