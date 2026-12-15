package cn.autoforged.star_sword_mod_1785589476.entry;

import java.util.List;
import java.util.Locale;

/**
 * 启动时序/策略发现自检（纯 JDK，可离线断言）。
 *
 * <p>本类只回答两个问题，不启动线程、不写文件：
 * <ol>
 *   <li>JVM 是否带了启动期 agent（{@code -javaagent}/{@code -agentpath}），或者 ITDS/ITS
 *       已经在 ModLauncher 最早阶段执行过；</li>
 *   <li>{@code pluginsSeen} 在扫描前后是否与实际发现的抢跑者 jar 数一致。</li>
 * </ol>
 *
 * <p>输出是可直接写进 {@code star_sword_policy.log} / {@code latest.log} 的单行字段串。
 * 任意空值/坏值都返回可解释文本，不抛异常。
 */
public final class StartupTimingCheck {

    private StartupTimingCheck() {
    }

    /** 是否带启动期 Java agent（只看 {@code -javaagent:}，不认运行期 attach）。 */
    public static boolean hasJavaAgent(List<String> arguments) {
        if (arguments == null) {
            return false;
        }
        for (String raw : arguments) {
            if (raw == null) {
                continue;
            }
            if (raw.trim().regionMatches(true, 0, "-javaagent:", 0, 11)) {
                return true;
            }
        }
        return false;
    }

    /** 是否带启动期 native agent（{@code -agentpath:}）。 */
    public static boolean hasAgentPath(List<String> arguments) {
        if (arguments == null) {
            return false;
        }
        for (String raw : arguments) {
            if (raw == null) {
                continue;
            }
            if (raw.trim().regionMatches(true, 0, "-agentpath:", 0, 11)) {
                return true;
            }
        }
        return false;
    }

    /**
     * 是否带**本模组**的启动期 Java agent（{@code star_sword_mod*.jar} / {@code star_sword_agent.jar}）。
     * 其它模组的 {@code -javaagent} 不算：那不能证明我们的方法层已经先手。
     */
    public static boolean hasOwnJavaAgent(List<String> arguments) {
        if (arguments == null) {
            return false;
        }
        for (String raw : arguments) {
            if (raw == null) {
                continue;
            }
            String value = stripWrappingQuotes(raw.trim());
            if (!value.regionMatches(true, 0, "-javaagent:", 0, 11)) {
                continue;
            }
            String path = optionPath(value.substring(11));
            String lower = path.toLowerCase(Locale.ROOT);
            if (lower.contains("star_sword") && lower.endsWith(".jar")) {
                return true;
            }
        }
        return false;
    }

    /** 是否带**本模组**的启动期 native agent（{@code starsword_jvmti.dll}）。 */
    public static boolean hasOwnAgentPath(List<String> arguments) {
        if (arguments == null) {
            return false;
        }
        for (String raw : arguments) {
            if (raw == null) {
                continue;
            }
            String value = stripWrappingQuotes(raw.trim());
            if (!value.regionMatches(true, 0, "-agentpath:", 0, 11)) {
                continue;
            }
            String path = optionPath(value.substring(11));
            String lower = path.toLowerCase(Locale.ROOT);
            if (lower.contains("starsword_jvmti")) {
                return true;
            }
        }
        return false;
    }

    private static String stripWrappingQuotes(String value) {
        if (value != null && value.length() >= 2
                && value.charAt(0) == '"' && value.endsWith("\"")) {
            return value.substring(1, value.length() - 1);
        }
        return value == null ? "" : value;
    }

    private static String optionPath(String raw) {
        String value = raw == null ? "" : raw.trim();
        if (value.length() >= 2 && value.charAt(0) == '"' && value.endsWith("\"")) {
            value = value.substring(1, value.length() - 1);
        }
        int equals = value.indexOf('=');
        if (equals >= 0) {
            value = value.substring(0, equals);
        }
        return value;
    }

    /**
     * 启动期 agent 缺失告警。
     *
     * @param arguments      JVM 输入参数（可为空）
     * @param earlyEntry     {@code star_sword.earlyentry} 的值（itds/its/off/空）
     * @param entryProperty  {@code star_sword.agent.entry} 的值
     * @return 空串表示无需告警；否则为固定字段的单行 WARN
     */
    public static String agentWarning(List<String> arguments, String earlyEntry, String entryProperty) {
        boolean javaAgent = hasOwnJavaAgent(arguments);
        boolean agentPath = hasOwnAgentPath(arguments);
        String early = normalize(earlyEntry);
        if (javaAgent || agentPath || "itds".equals(early) || "its".equals(early)) {
            return "";
        }
        return "policy.startup WARN order.premain=later no -javaagent/-agentpath "
                + "earlyEntry=" + (early.isEmpty() ? "none" : early)
                + " agentEntry=" + (normalize(entryProperty).isEmpty() ? "none" : normalize(entryProperty))
                + " consequence=opponent-may-attach-first action=add-startup-agent "
                + "args=policy-editor-startup-page-or-tools/gen-launch-args";
    }

    /**
     * {@code pluginsSeen} 对账。
     *
     * @param before      扫描前 state/snapshot 里的值
     * @param actual      本次扫描到的抢跑者 jar 数（PluginJarScanner.pluginJars）
     * @param jarsScanned 本次实际扫描到的 jar 总数
     * @param badJars     本次读取失败的 jar 数
     * @return 固定字段行；不一致或存在坏 jar 时为 {@code policy.pluginsSeen WARN ...}
     */
    public static String pluginsLine(int before, int actual, int jarsScanned, int badJars) {
        boolean mismatch = before != actual;
        boolean bad = badJars > 0;
        return "policy.pluginsSeen " + ((mismatch || bad) ? "WARN " : "ok ")
                + "before=" + before
                + " actual=" + actual
                + " jarsScanned=" + jarsScanned
                + " badJars=" + badJars
                + (mismatch ? " reason=mismatch" : "")
                + (bad ? " reason=bad-jar" : "");
    }

    private static String normalize(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }
}
