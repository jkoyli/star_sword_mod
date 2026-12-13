package cn.autoforged.star_sword_mod_1785589476.helper;

import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * 假死亡屏的<b>触发者归因</b>（纯 JDK，可离线验证）。
 *
 * <p>为什么要归因：取消“关闭 3 次就礼让”之后，只关屏只能打消耗战。归因让我们知道
 * <b>是谁</b>在 {@code Minecraft.setScreen} 里塞了死亡页，才能只对那个模组类做反击，
 * 而不是“无归属就乱打整个 jar”。
 *
 * <p>判据（名字无关）：
 * <ol>
 *   <li>帧的 {@link CodeSource} 为 {@code null}（bootstrap）或类名属于平台前缀 ⇒ <b>平台帧</b>，跳过；</li>
 *   <li>类名属于我方前缀 ⇒ <b>己方帧</b>，跳过；</li>
 *   <li>第一个既非平台、又非己方、且有 jar 来源的帧 = 触发者；</li>
 *   <li>只有平台/己方帧 ⇒ 返回 {@code null}，日志记 {@code deathtrap.trigger unknown}，<b>不打空</b>。</li>
 * </ol>
 *
 * <p>这里不内置任何对手类名：平台前缀是 Minecraft/Forge/ModLauncher/Mixin/JDK 这些
 * “不允许改”的公共命名空间，其余 jar 一律视为“第三方模组”。
 */
public final class DeathTrapAttribution {

    /** 我方包前缀（与 {@code StarSwordMod.MOD_ID} 对应的包）。 */
    public static final String SELF_PREFIX = "cn.autoforged.star_sword_mod_1785589476.";

    /** 平台命名空间前缀：这些帧永远不是反击目标。 */
    private static final String[] PLATFORM_PREFIXES = {
            "java.", "javax.", "jdk.", "sun.", "com.sun.",
            "net.minecraft.", "net.minecraftforge.", "cpw.mods.",
            "org.spongepowered.", "com.mojang.", "org.lwjgl.",
            "io.netty.", "com.google.", "org.apache.", "it.unimi.",
            "org.objectweb.asm.", "org.slf4j.", "com.electronwill.",
            "org.jetbrains.", "kotlin."
    };

    /** 最多看多少帧：只关心最近的一次 setScreen 调用链。 */
    public static final int MAX_FRAMES = 64;

    /** 一条候选帧（可离线构造，便于测试）。 */
    public record Candidate(String className, String method, String source,
                            boolean platform, boolean self) {
    }

    /** 归因结果；{@code source} 已归一化为文件路径（jar 路径）。 */
    public record Trigger(String className, String source, String frame) {
    }

    /** 归因结果 + 运行期 {@link Class}（反击入口用它做 CodeSource/modifiable 复核）。 */
    public record Captured(Trigger trigger, Class<?> type) {
    }

    /**
     * 反击目标：{@code kind=screen} 表示第一个第三方帧就是屏幕类本身；
     * {@code kind=caller} 表示屏幕类是模组类但不该被打（不含发包/握手逻辑），
     * 目标上移到“调用它的那一帧”。
     */
    public record CounterTarget(Trigger trigger, Class<?> type, String kind) {
    }

    private DeathTrapAttribution() {
    }

    /** 平台类名（含 bootstrap 的 {@code java.*} 等）。 */
    public static boolean isPlatformClass(String className) {
        if (className == null || className.isEmpty()) {
            return true;
        }
        for (String prefix : PLATFORM_PREFIXES) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 我方类（平台分类之外单独判，避免把“我们的 mixin”算成对手）。 */
    public static boolean isSelfClass(String className) {
        return className != null && className.startsWith(SELF_PREFIX);
    }

    /**
     * 从内到外选第一个“第三方模组帧”。
     *
     * @return 触发者；只有平台/己方帧时返回 {@code null}（= unknown）
     */
    public static Trigger pick(List<Candidate> frames) {
        if (frames == null) {
            return null;
        }
        for (Candidate frame : frames) {
            Trigger trigger = qualify(frame);
            if (trigger != null) {
                return trigger;
            }
        }
        return null;
    }

    /** 单帧是否可作为触发者；可 ⇒ 返回 Trigger，否则 null。 */
    private static Trigger qualify(Candidate frame) {
        if (frame == null) {
            return null;
        }
        if (frame.self() || isSelfClass(frame.className())) {
            return null;
        }
        if (frame.platform() || isPlatformClass(frame.className())) {
            return null;
        }
        String source = normalizeSource(frame.source());
        if (source == null || source.isEmpty()) {
            // 非平台类却没有 CodeSource：无法证明是第三方 jar（隐藏类/动态定义），
            // 按“无归属”处理，不反击。
            return null;
        }
        return new Trigger(frame.className(), source, frame.method() == null ? "?" : frame.method());
    }

    /** 一行日志字段；{@code null} = {@code unknown}。 */
    public static String describe(Trigger trigger) {
        if (trigger == null) {
            return "unknown";
        }
        return "class=" + trigger.className()
                + " source=" + trigger.source()
                + " frame=" + trigger.frame();
    }

    /**
     * 抓当前线程调用栈并归因。<b>只在真的出现假死亡屏时调用</b>（低频），
     * 不做缓存，避免把旧的触发者当成这次的。
     */
    public static Trigger capture() {
        Captured captured = captureTrigger();
        return captured == null ? null : captured.trigger();
    }

    /**
     * 同 {@link #capture()}，但把触发者的运行期 {@link Class} 一并带回（反击入口用）。
     * 归因不到时返回 {@code null}。
     */
    public static Captured captureTrigger() {
        try {
            List<CapturedFrame> frames = StackWalker
                    .getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                    .walk(stream -> stream
                            .limit(MAX_FRAMES)
                            .map(frame -> new CapturedFrame(toCandidate(frame), safeType(frame)))
                            .toList());
            for (CapturedFrame frame : frames) {
                Trigger trigger = qualify(frame.candidate());
                if (trigger != null) {
                    return new Captured(trigger, frame.type());
                }
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private record CapturedFrame(Candidate candidate, Class<?> type) {
    }

    /**
     * 归因 <b>反击目标</b>：若栈里第一个第三方帧正好是屏幕类本身，则跳过该类的全部帧、
     * 取上一层调用者（{@code kind=caller}）；否则目标就是屏幕类本身（{@code kind=screen}）。
     *
     * <p>为什么要区分：屏幕类常常只是一个“画页面”的壳，真正决定何时弹页/发握手包的是
     * 调用它的类；打空壳类往往无效。
     */
    public static CounterTarget captureCounterTarget(String screenClassName) {
        try {
            List<CapturedFrame> frames = StackWalker
                    .getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                    .walk(stream -> stream
                            .limit(MAX_FRAMES)
                            .map(frame -> new CapturedFrame(toCandidate(frame), safeType(frame)))
                            .toList());
            List<Candidate> candidates = new ArrayList<>();
            for (CapturedFrame frame : frames) {
                candidates.add(frame.candidate());
            }
            TargetChoice choice = pickTarget(candidates, screenClassName);
            if (choice == null) {
                return null;
            }
            Class<?> type = null;
            for (CapturedFrame frame : frames) {
                if (frame.candidate() != null
                        && choice.trigger().className().equals(frame.candidate().className())) {
                    type = frame.type();
                    break;
                }
            }
            return new CounterTarget(choice.trigger(), type, choice.kind());
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 反击目标选择结果（纯逻辑，可离线构造帧列表验证）。 */
    public record TargetChoice(Trigger trigger, String kind) {
    }

    /**
     * 纯函数：从候选帧里选反击目标。
     *
     * <p>规则：屏幕类的所有帧先跳过；取第一个第三方帧 = caller。若整条栈只有屏幕类
     * （没有更外层第三方帧），退回屏幕类本身 = screen。
     */
    public static TargetChoice pickTarget(List<Candidate> frames, String screenClassName) {
        if (frames == null) {
            return null;
        }
        boolean skippedScreen = false;
        Trigger screenSelf = null;
        for (Candidate frame : frames) {
            if (frame == null) {
                continue;
            }
            boolean isScreenClass = screenClassName != null
                    && screenClassName.equals(frame.className());
            Trigger trigger = qualify(frame);
            if (trigger == null) {
                continue;
            }
            if (isScreenClass) {
                skippedScreen = true;
                if (screenSelf == null) {
                    screenSelf = trigger;
                }
                continue;
            }
            return new TargetChoice(trigger, skippedScreen ? "caller" : "screen");
        }
        if (screenSelf != null) {
            // 只有屏幕类本身可归因：目标仍是它，标 screen（不要凭空指向 unknown）。
            return new TargetChoice(screenSelf, "screen");
        }
        return null;
    }

    private static Class<?> safeType(StackWalker.StackFrame frame) {
        try {
            return frame.getDeclaringClass();
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 一个 {@link Class} 的 jar 来源（归一化路径）；取不到返回 {@code null}。 */
    public static String sourceOf(Class<?> type) {
        if (type == null) {
            return null;
        }
        try {
            ProtectionDomain domain = type.getProtectionDomain();
            CodeSource codeSource = domain == null ? null : domain.getCodeSource();
            if (codeSource == null || codeSource.getLocation() == null) {
                return null;
            }
            return normalizeSource(codeSource.getLocation().toString());
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 归一化 CodeSource：{@code file:/C:/x.jar} → {@code C:/x.jar}；
     * 非 file 协议（jrt/http）返回 {@code null}（不是可归属的模组 jar）。
     */
    public static String normalizeSource(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        if (value.startsWith("file:")) {
            value = value.substring("file:".length());
            if (value.startsWith("//")) {
                value = value.substring(2);
            }
            // URL 里的 %20 之类：只做最小反转义，避免日志与比较不一致。
            value = value.replace("%20", " ");
            if (value.length() >= 2 && value.charAt(0) == '/'
                    && value.charAt(2) == ':') {
                value = value.substring(1); // /C:/x.jar
            }
            return value.replace('/', '\\');
        }
        if (value.startsWith("jrt:") || value.startsWith("http:") || value.startsWith("https:")) {
            return null;
        }
        return value;
    }

    /** 从栈帧构造候选；任何反射失败都退化为“平台/未知”，不让归因本身抛异常。 */
    private static Candidate toCandidate(StackWalker.StackFrame frame) {
        String className = frame.getClassName();
        String method = frame.getMethodName();
        String source = null;
        boolean platform;
        boolean self;
        try {
            Class<?> type = frame.getDeclaringClass();
            source = sourceOf(type);
            platform = isPlatformClass(className);
            self = isSelfClass(className);
        } catch (Throwable ignored) {
            platform = true;
            self = false;
        }
        return new Candidate(className, method, source, platform, self);
    }

    /** 供测试：按类名给一个“看起来像”的 jar 路径（不做真实文件 IO）。 */
    public static String syntheticSource(String className) {
        String safe = className == null ? "unknown" : className.toLowerCase(Locale.ROOT);
        return "C:\\mods\\" + safe.replace('.', '-') + ".jar";
    }
}
