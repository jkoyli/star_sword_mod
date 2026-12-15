package cn.autoforged.star_sword_mod_1785589476.entry;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 进场层自检探针：给 {@code agent status} / 冒烟日志读取三项关键事实。
 *
 * <p>纯 JDK，不加载任何游戏类，可在启动后任意时刻调用：
 * <ul>
 *   <li>{@code entry}：{@code off | itds | its}（{@code star_sword.earlyentry}）；</li>
 *   <li>{@code order.premain}：{@code first | later}（缺省 {@code later}）；</li>
 *   <li>{@code pluginsSeen}：{@code PluginJarScanner} 最近一次扫描到的抢跑者 jar 数。</li>
 * </ul>
 */
public final class EarlyEntryProbe {

    public static final String PROP_PLUGINS_SEEN = "star_sword.plugins.seen";
    public static final String DEFAULT_ENTRY = "off";
    public static final String DEFAULT_ORDER = "later";

    private EarlyEntryProbe() {
    }

    public static String entry() {
        return propertyOr(EntryActivation.PROP_ENTRY, DEFAULT_ENTRY);
    }

    public static String orderPremain() {
        return propertyOr(EntryActivation.PROP_ORDER, DEFAULT_ORDER);
    }

    /** 3-0：本次选中的进场机制（缺省 off）。 */
    public static String selected() {
        return propertyOr(EntryActivation.PROP_SELECTED, "off");
    }

    /** 3-0：T-1 helper 预启动状态（pending/ok/fail/skipped/off；缺省 none）。 */
    public static String prestart() {
        return propertyOr(EntryActivation.PROP_PRESTART, "none");
    }

    /** 3-0：预启动失败原因；没有失败时为空。 */
    public static String fallback() {
        return propertyOr(EntryActivation.PROP_FALLBACK, "");
    }

    public static int pluginsSeen() {
        try {
            String raw = System.getProperty(PROP_PLUGINS_SEEN);
            if (raw == null || raw.isBlank()) {
                return 0;
            }
            int value = Integer.parseInt(raw.trim());
            return Math.max(value, 0);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** 标记文件路径（绝对路径字符串；文件可能尚未写出）。 */
    public static String markerPath() {
        try {
            return EntryActivation.markerPath().toAbsolutePath().toString();
        } catch (Throwable t) {
            return EntryActivation.MARKER_RELATIVE;
        }
    }

    /** 单行诊断，字段名与验收口径一致。 */
    public static String statusLine() {
        String fb = fallback();
        return "entry=" + entry()
                + " order.premain=" + orderPremain()
                + " entry.selected=" + selected()
                + " entry.prestart=" + prestart()
                + (fb.isEmpty() ? "" : " entry.fallback=" + fb)
                + " pluginsSeen=" + pluginsSeen()
                + " marker=" + markerPath();
    }

    /** 有序快照，便于上层拼 JSON / TSV。 */
    public static Map<String, String> snapshot() {
        Map<String, String> out = new LinkedHashMap<>();
        out.put("entry", entry());
        out.put("order.premain", orderPremain());
        out.put("entry.selected", selected());
        out.put("entry.prestart", prestart());
        out.put("entry.fallback", fallback());
        out.put("pluginsSeen", Integer.toString(pluginsSeen()));
        out.put("marker", markerPath());
        return out;
    }

    /** {@code java -cp ... EarlyEntryProbe} 直接打印一行状态。 */
    public static void main(String[] args) {
        System.out.println(statusLine());
    }

    private static String propertyOr(String key, String fallback) {
        try {
            String value = System.getProperty(key);
            return value == null || value.isBlank() ? fallback : value.trim();
        } catch (Throwable ignored) {
            return fallback;
        }
    }
}
