package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyGates;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Consumer;

/**
 * P4 原生拦截面（Java 决策层）的公共底座：档位解析、计数、单行审计事件。
 *
 * <p><b>本包没有任何 native 代码，也不声称 hook 已安装。</b>这里只做“给定调用点 +
 * 调用方身份 ⇒ 决策”的纯 JDK 逻辑，供未来的 JNI/native 桥调用；真正的 inline hook /
 * JVMTI 函数表 / GDI 入口替换都在 native 侧，Java 侧永远只是决策与计数。
 *
 * <p>设计约束（与 {@code echoes} 的“无差别反制”相反）：
 * <ul>
 *   <li><b>fail-open</b>：身份不明、配置读不到、动作抛异常 ⇒ 放行并计数，绝不阻断；</li>
 *   <li><b>只保护自己</b>：身份判定统一走 {@code helper.selfexempt.SelfExempt}（E1–E7）；</li>
 *   <li><b>可观测</b>：每个命中都有计数 + 最近一次事件，{@code status()} 一行可读；</li>
 *   <li><b>可关</b>：档位从 {@link PolicyGates} 读，未启动策略运行时回落代码默认。</li>
 * </ul>
 *
 * <p>纯 JDK：不引用 Minecraft/Forge，可用 {@code tools/P4NativeGuardTest.java} 离线验收。
 */
public final class GuardSupport {

    /** 本包前缀：StackWalker 跳过自己的决策帧，取真正的调用方。 */
    public static final String GUARD_PACKAGE = "cn.autoforged.star_sword_mod_1785589476.guard.";

    /** 三档统一语义：off / report / enforce（各开关的 deny、interrupt、enforce 都归 enforce）。 */
    public enum Mode {
        OFF,
        REPORT,
        ENFORCE
    }

    /** 常见乱码/替换标记：出现即认为路径不可靠（避免乱码路径被 E7 放行）。 */
    private static final String[] GARBLED_MARKERS = {
            "\uFFFD", "锟斤拷", "锘", "烫烫烫", "屯屯屯"
    };

    private static final Consumer<String> NOOP = line -> {
    };
    private static volatile Consumer<String> sink = NOOP;

    private GuardSupport() {
    }

    // ===================== 档位 =====================

    /**
     * 解析档位；未知值一律回落 {@code fallback}（不猜成更激进的一档）。
     *
     * @param raw      policy 值（可为 null/空白）
     * @param fallback 代码默认档
     */
    public static Mode parseMode(String raw, Mode fallback) {
        if (raw == null) {
            return fallback;
        }
        switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "off":
                return Mode.OFF;
            case "report":
                return Mode.REPORT;
            case "deny":
            case "interrupt":
            case "enforce":
            case "block":
                return Mode.ENFORCE;
            default:
                return fallback;
        }
    }

    /** 从策略运行时读档位；策略层异常/不可用时回落 {@code fallback}（fail-open）。 */
    public static Mode policyMode(String id, Mode fallback) {
        try {
            return parseMode(PolicyGates.value(id), fallback);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    /** 档位名（稳定小写，日志/状态用）。 */
    public static String modeName(Mode mode) {
        return mode == null ? "report" : mode.name().toLowerCase(Locale.ROOT);
    }

    // ===================== 审计事件 =====================

    /** 安装日志出口；传 null 恢复 no-op。外部异常一律吞掉，绝不因为日志把游戏带崩。 */
    public static void setSink(Consumer<String> newSink) {
        sink = newSink == null ? NOOP : newSink;
    }

    /** 测试隔离：恢复 no-op 日志出口。 */
    public static void resetSinkForTest() {
        sink = NOOP;
    }

    /** 发一条单行事件；{@code details} 可为空。任何异常静默。 */
    public static void emit(String event, String details) {
        try {
            String prefix = event == null || event.isBlank() ? "guard.event" : event;
            sink.accept(details == null || details.isBlank() ? prefix : prefix + " " + details);
        } catch (Throwable ignored) {
            // fail-open：日志不是功能。
        }
    }

    // ===================== 路径 =====================

    /** 规范化绝对路径（小写；失败时退回原串小写），空输入返回空串。 */
    public static String normalizePath(String raw) {
        if (raw == null || raw.isBlank()) {
            return "";
        }
        try {
            return Path.of(raw).toAbsolutePath().normalize().toString().toLowerCase(Locale.ROOT);
        } catch (Throwable ignored) {
            return raw.trim().toLowerCase(Locale.ROOT);
        }
    }

    /** 规范化 Path（小写），空/null 返回空串。 */
    public static String normalizePath(Path path) {
        return path == null ? "" : normalizePath(path.toString());
    }

    /** 是否像文件系统路径（而不是 Java 类名）。 */
    public static boolean looksLikePath(String raw) {
        if (raw == null || raw.isBlank()) {
            return false;
        }
        String value = raw.trim();
        return value.contains("/") || value.contains("\\")
                || value.matches("^[a-zA-Z]:.*")
                || value.toLowerCase(Locale.ROOT).endsWith(".dll")
                || value.toLowerCase(Locale.ROOT).endsWith(".jar")
                || value.toLowerCase(Locale.ROOT).endsWith(".exe");
    }

    /**
     * 统一的模块路径规范化（纯 JDK，不解析真实文件、不依赖 MC/Forge）。
     *
     * <p>处理顺序：首尾空白 → 成对引号 → {@code file:} URL 前缀 → 百分号反转义（如 {@code %20}）→
     * 正反斜杠统一为 {@code /} → Windows 长路径前缀 {@code \\?\} / {@code \\?\UNC\} →
     * 重复分隔符 → 盘符大写（最终统一输出小写）→ 去掉 {@code .}/{@code ..} 与 Windows
     * 结尾的点/空格。任何非法输入都安全回落（最多退回 trim 后的小写原串），绝不抛出。
     *
     * <p>注意：返回空串表示无法得到有效路径。需要区分“规范化成功”和“乱码/不可解析”时，
     * 用 {@link #isReliablePath(String)} 或 {@link #pathConfidence(String)}，不要把回落串
     * 直接当成可信路径用于 E7 范围判断。
     */
    public static String normalizeModulePath(String raw) {
        if (raw == null) {
            return "";
        }
        try {
            String value = stripPairedQuotes(raw);
            if (value.isEmpty()) {
                return "";
            }
            String lower = value.toLowerCase(Locale.ROOT);
            if (lower.startsWith("file:")) {
                value = value.substring(5);
                // file:///C:/x、file://localhost/C:/x、file://server/share/x
                if (value.startsWith("//")) {
                    String rest = value.substring(2);
                    if (rest.startsWith("/")) {
                        value = rest;
                    } else {
                        int slash = rest.indexOf('/');
                        if (slash >= 0) {
                            String host = rest.substring(0, slash);
                            if (host.isEmpty() || host.equalsIgnoreCase("localhost")) {
                                value = rest.substring(slash);
                            } else {
                                value = "//" + rest;
                            }
                        } else {
                            value = rest;
                        }
                    }
                }
                if (value.length() >= 3 && value.charAt(0) == '/'
                        && isAsciiLetter(value.charAt(1)) && value.charAt(2) == ':') {
                    value = value.substring(1);
                }
            }
            value = percentDecode(value);
            value = value.replace('\\', '/');
            String lowerPath = value.toLowerCase(Locale.ROOT);
            if (lowerPath.startsWith("//?/unc/")) {
                value = "//" + value.substring(8);
            } else if (lowerPath.startsWith("//?/")) {
                value = value.substring(4);
            }
            value = collapseSlashes(value);
            if (value.length() >= 3 && value.charAt(0) == '/'
                    && isAsciiLetter(value.charAt(1)) && value.charAt(2) == ':') {
                value = value.substring(1);
            }
            if (value.length() >= 2 && isAsciiLetter(value.charAt(0)) && value.charAt(1) == ':') {
                value = Character.toUpperCase(value.charAt(0)) + value.substring(1);
            }
            value = normalizeSegments(value);
            return value.toLowerCase(Locale.ROOT);
        } catch (Throwable ignored) {
            try {
                return raw.trim().toLowerCase(Locale.ROOT);
            } catch (Throwable ignoredAgain) {
                return "";
            }
        }
    }

    /**
     * 该原始路径能否被可靠地规范化；乱码、控制字符、残留通配符、坏百分号转义等一律 false。
     *
     * <p>用于避免“改扩展名/长路径前缀/乱码”把外部模块误判成 E7 的 out-of-scope。
     */
    public static boolean isReliablePath(String raw) {
        if (raw == null) {
            return false;
        }
        try {
            String trimmed = raw.trim();
            if (trimmed.isEmpty()) {
                return false;
            }
            String unquoted = stripPairedQuotes(trimmed);
            if (unquoted.isEmpty() || unquoted.indexOf('"') >= 0) {
                return false;
            }
            if (hasMalformedPercentEscape(unquoted)) {
                return false;
            }
            String normalized = normalizeModulePath(raw);
            if (normalized.isEmpty() || normalized.indexOf('\\') >= 0) {
                return false;
            }
            for (int i = 0; i < normalized.length(); i++) {
                char c = normalized.charAt(i);
                if (c == '\uFFFD' || c < 0x20 || c == 0x7F || c == '?') {
                    return false;
                }
            }
            for (String marker : GARBLED_MARKERS) {
                if (normalized.contains(marker)) {
                    return false;
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 路径可靠度信号：100 = 可靠规范化，0 = 乱码/不可解析/回落结果不可信。 */
    public static int pathConfidence(String raw) {
        return isReliablePath(raw) ? 100 : 0;
    }

    /**
     * 规范化后的路径是否含名为 {@code mods} 的路径段（大小写不敏感，支持长路径前缀/混合分隔符/
     * 引号/file URL/结尾 mods；不要求文件存在）。按段判断，所以 {@code mymods} 不算。
     */
    public static boolean isUnderMods(String raw) {
        String path = normalizeModulePath(raw);
        if (path.isEmpty()) {
            return false;
        }
        for (String segment : path.split("/")) {
            if ("mods".equals(segment)) {
                return true;
            }
        }
        return false;
    }

    /** 最后一段的扩展名（小写；无扩展名/结尾点/空输入返回空串）。 */
    public static String extension(String raw) {
        String path = normalizeModulePath(raw);
        if (path.isEmpty()) {
            return "";
        }
        int slash = path.lastIndexOf('/');
        String name = slash >= 0 ? path.substring(slash + 1) : path;
        name = stripTrailingDotsAndSpaces(name);
        int dot = name.lastIndexOf('.');
        if (dot <= 0 || dot == name.length() - 1) {
            return "";
        }
        return name.substring(dot + 1).toLowerCase(Locale.ROOT);
    }

    /** 是否看起来是原生模块（.dll / .exe，支持长路径前缀、引号、file URL 等）。 */
    public static boolean looksLikeNativeModule(String raw) {
        String ext = extension(raw);
        return "dll".equals(ext) || "exe".equals(ext);
    }

    private static String stripPairedQuotes(String raw) {
        String value = raw.trim();
        while (value.length() >= 2) {
            char first = value.charAt(0);
            char last = value.charAt(value.length() - 1);
            boolean paired = (first == '"' && last == '"')
                    || (first == '\'' && last == '\'')
                    || (first == '`' && last == '`')
                    || (first == '\u201C' && last == '\u201D')
                    || (first == '\u2018' && last == '\u2019');
            if (!paired) {
                break;
            }
            value = value.substring(1, value.length() - 1).trim();
        }
        return value;
    }

    private static boolean isAsciiLetter(char c) {
        return (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
    }

    private static int hexValue(char c) {
        if (c >= '0' && c <= '9') {
            return c - '0';
        }
        if (c >= 'a' && c <= 'f') {
            return c - 'a' + 10;
        }
        if (c >= 'A' && c <= 'F') {
            return c - 'A' + 10;
        }
        return -1;
    }

    private static boolean hasMalformedPercentEscape(String raw) {
        for (int i = 0; i < raw.length(); i++) {
            if (raw.charAt(i) == '%') {
                if (i + 2 >= raw.length()
                        || hexValue(raw.charAt(i + 1)) < 0
                        || hexValue(raw.charAt(i + 2)) < 0) {
                    return true;
                }
            }
        }
        return false;
    }

    private static String percentDecode(String raw) {
        if (raw.indexOf('%') < 0) {
            return raw;
        }
        StringBuilder out = new StringBuilder(raw.length());
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        int i = 0;
        while (i < raw.length()) {
            char c = raw.charAt(i);
            if (c == '%' && i + 2 < raw.length()
                    && hexValue(raw.charAt(i + 1)) >= 0
                    && hexValue(raw.charAt(i + 2)) >= 0) {
                bytes.reset();
                while (i + 2 < raw.length() && raw.charAt(i) == '%'
                        && hexValue(raw.charAt(i + 1)) >= 0
                        && hexValue(raw.charAt(i + 2)) >= 0) {
                    bytes.write((hexValue(raw.charAt(i + 1)) << 4)
                            | hexValue(raw.charAt(i + 2)));
                    i += 3;
                }
                out.append(new String(bytes.toByteArray(), StandardCharsets.UTF_8));
            } else {
                out.append(c);
                i++;
            }
        }
        return out.toString();
    }

    private static String collapseSlashes(String raw) {
        StringBuilder out = new StringBuilder(raw.length());
        int start = 0;
        boolean previousSlash = false;
        if (raw.startsWith("//")) {
            // 保留 UNC 前导双斜杠，其它连续斜杠折叠为一个。
            out.append("//");
            start = 2;
            previousSlash = true;
        }
        for (int i = start; i < raw.length(); i++) {
            char c = raw.charAt(i);
            if (c == '/') {
                if (!previousSlash) {
                    out.append(c);
                }
                previousSlash = true;
            } else {
                out.append(c);
                previousSlash = false;
            }
        }
        return out.toString();
    }

    private static String normalizeSegments(String raw) {
        boolean unc = raw.startsWith("//");
        boolean rooted = raw.startsWith("/");
        Deque<String> stack = new ArrayDeque<>();
        for (String part : raw.split("/")) {
            if (part.isEmpty() || part.equals(".")) {
                continue;
            }
            if (part.equals("..")) {
                if (!stack.isEmpty() && !stack.peekLast().equals("..")) {
                    stack.removeLast();
                } else if (!rooted && !unc) {
                    stack.addLast(part);
                }
                continue;
            }
            String cleaned = stripTrailingDotsAndSpaces(part);
            if (!cleaned.isEmpty()) {
                stack.addLast(cleaned);
            }
        }
        if (stack.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        if (unc) {
            out.append("//");
        } else if (rooted) {
            out.append('/');
        }
        boolean first = true;
        for (String part : stack) {
            if (!first) {
                out.append('/');
            }
            out.append(part);
            first = false;
        }
        return out.toString();
    }

    private static String stripTrailingDotsAndSpaces(String value) {
        int end = value.length();
        while (end > 0) {
            char c = value.charAt(end - 1);
            if (c == ' ' || c == '.') {
                end--;
            } else {
                break;
            }
        }
        return value.substring(0, end);
    }

    /** 短名（日志用；null/空白返回 {@code <none>}）。 */
    public static String shortName(String raw) {
        return raw == null || raw.isBlank() ? "<none>" : raw;
    }

    /** 路径最后一段（日志用）。 */
    public static String fileName(String raw) {
        if (raw == null || raw.isBlank()) {
            return "<none>";
        }
        try {
            Path path = Path.of(raw);
            Path name = path.getFileName();
            return name == null ? raw : name.toString();
        } catch (Throwable ignored) {
            return raw;
        }
    }

    // ===================== 计数 =====================

    /**
     * 轻量计数器：稳定有序输出，线程安全，绝不抛异常。
     *
     * <p>每个 guard 持有自己的实例，{@link #resetForTest()} 只清自己的，避免测试串味。
     */
    public static final class Counters {

        private final Map<String, AtomicLong> values = new ConcurrentHashMap<>();

        public void inc(String key) {
            add(key, 1L);
        }

        public void add(String key, long delta) {
            if (key == null || key.isBlank()) {
                return;
            }
            try {
                values.computeIfAbsent(key, ignored -> new AtomicLong()).addAndGet(delta);
            } catch (Throwable ignored) {
                // fail-open
            }
        }

        public long get(String key) {
            if (key == null) {
                return 0L;
            }
            AtomicLong value = values.get(key);
            return value == null ? 0L : value.get();
        }

        /** {@code a=1 b=2} 形式；键按字典序，便于日志比对。 */
        public String describe() {
            List<String> keys = new ArrayList<>(values.keySet());
            keys.sort(String::compareTo);
            StringBuilder out = new StringBuilder();
            for (String key : keys) {
                if (out.length() > 0) {
                    out.append(' ');
                }
                out.append(key).append('=').append(get(key));
            }
            return out.toString();
        }

        /** 只输出指定前缀的计数，形如 {@code a=1,b=2}；无匹配返回空串。 */
        public String describePrefix(String prefix) {
            String wanted = prefix == null ? "" : prefix;
            List<String> keys = new ArrayList<>();
            for (String key : values.keySet()) {
                if (key.startsWith(wanted)) {
                    keys.add(key);
                }
            }
            keys.sort(String::compareTo);
            StringBuilder out = new StringBuilder();
            for (String key : keys) {
                if (out.length() > 0) {
                    out.append(',');
                }
                out.append(key).append('=').append(get(key));
            }
            return out.toString();
        }

        public void clear() {
            values.clear();
        }
    }
}
