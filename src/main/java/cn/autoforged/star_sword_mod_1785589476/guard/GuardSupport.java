package cn.autoforged.star_sword_mod_1785589476.guard;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyGates;

import java.nio.file.Path;
import java.util.ArrayList;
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

    /** 路径是否位于 {@code mods/} 子树（E7 准入范围判定；不要求文件存在）。 */
    public static boolean isUnderMods(String raw) {
        String path = normalizePath(raw);
        return path.contains("\\mods\\") || path.contains("/mods/")
                || path.endsWith("\\mods") || path.endsWith("/mods");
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

        public void clear() {
            values.clear();
        }
    }
}
