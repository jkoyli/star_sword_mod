package cn.autoforged.star_sword_mod_1785589476.pluginguard;

import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * P3 pluginguard 的<b>常量池特征分类器</b>：只按 UTF8 / 类引用里的前缀与片段打标。
 *
 * <p>硬约束：<b>零类名硬编码</b>。这里没有 {@code "cpw.mods.modlauncher.Launcher"} 这种
 * 完整类名，只有 {@code "cpw/mods/modlauncher"}、{@code "java/lang/instrument"} 这样的
 * 前缀/片段规则；对手换一个包装类名、换一个包路径仍然能被同一条规则命中。
 *
 * <p>四类标签：
 * <ul>
 *   <li>{@link Tag#TECHNICAL_LOADER} —— 技术加载器 / ModLauncher / 插件发现链路；</li>
 *   <li>{@link Tag#REDEFINER} —— 运行期重定义：{@code java.lang.instrument}、
 *       redefine/retransform、ByteBuddy/Javassist、premain/agentmain；</li>
 *   <li>{@link Tag#SCHEDULER} —— {@code java.util.concurrent} / Timer / 线程池；</li>
 *   <li>{@link Tag#FILE_IO} —— {@code java.io.File} / {@code java.nio.file} / jar/zip 文件 IO。</li>
 * </ul>
 *
 * <p>纯 JDK，不加载目标类。
 */
public final class GuardTag {

    private GuardTag() {
    }

    /** 常量池特征标签。 */
    public enum Tag {
        TECHNICAL_LOADER,
        REDEFINER,
        SCHEDULER,
        FILE_IO
    }

    /**
     * 一条“片段 → 标签”规则。{@code fragment} 全部小写，用 {@code contains} 匹配
     * （描述符 {@code Ljava/lang/instrument/Instrumentation;} 也会被片段命中）。
     */
    private record Rule(String fragment, Tag tag) {
    }

    private static final List<Rule> RULES = List.of(
            // ---- 技术加载器：ModLauncher / FML 加载链 / 插件类加载器 ----
            new Rule("cpw/mods/modlauncher", Tag.TECHNICAL_LOADER),
            new Rule("modlauncher", Tag.TECHNICAL_LOADER),
            new Rule("minecraftforge/fml/loading", Tag.TECHNICAL_LOADER),
            new Rule("net/minecraftforge/fml/loading", Tag.TECHNICAL_LOADER),
            new Rule("spongepowered/asm/mixin/transformer", Tag.TECHNICAL_LOADER),
            new Rule("spongepowered/asm/launch", Tag.TECHNICAL_LOADER),
            new Rule("fabric/loader", Tag.TECHNICAL_LOADER),
            new Rule("net/fabricmc/loader", Tag.TECHNICAL_LOADER),
            new Rule("bukkit/plugin/java", Tag.TECHNICAL_LOADER),
            new Rule("java/lang/classloader", Tag.TECHNICAL_LOADER),
            new Rule("jdk/internal/loader", Tag.TECHNICAL_LOADER),
            new Rule("urlclassloader", Tag.TECHNICAL_LOADER),

            // ---- 运行期重定义 / agent ----
            new Rule("java/lang/instrument", Tag.REDEFINER),
            new Rule("jdk/internal/instrument", Tag.REDEFINER),
            new Rule("sun/instrument", Tag.REDEFINER),
            new Rule("instrumentation", Tag.REDEFINER),
            new Rule("redefineclasses", Tag.REDEFINER),
            new Rule("retransformclasses", Tag.REDEFINER),
            new Rule("net/bytebuddy", Tag.REDEFINER),
            new Rule("byte-buddy", Tag.REDEFINER),
            new Rule("javassist", Tag.REDEFINER),
            new Rule("agentmain", Tag.REDEFINER),
            new Rule("premain", Tag.REDEFINER),

            // ---- 调度器 ----
            new Rule("java/util/concurrent", Tag.SCHEDULER),
            new Rule("java/util/timer", Tag.SCHEDULER),
            new Rule("scheduledexecutorservice", Tag.SCHEDULER),
            new Rule("forkjoinpool", Tag.SCHEDULER),
            new Rule("threadpoolexecutor", Tag.SCHEDULER),

            // ---- 文件 IO ----
            new Rule("java/io/file", Tag.FILE_IO),
            new Rule("java/io/randomaccessfile", Tag.FILE_IO),
            new Rule("java/nio/file", Tag.FILE_IO),
            new Rule("java/nio/channels", Tag.FILE_IO),
            new Rule("java/util/zip/zipfile", Tag.FILE_IO),
            new Rule("java/util/jar/jarfile", Tag.FILE_IO),
            new Rule("jaroutputstream", Tag.FILE_IO));

    /** 已知“插件服务接口”的前缀/片段；实现它们或被 services 声明的类算插件型类。 */
    private static final List<String> SERVICE_MARKERS = List.of(
            "cpw/mods/modlauncher/api/",
            "java/lang/instrument/classfiletransformer",
            "spongepowered/asm/mixin/transformer/",
            "net/fabricmc/loader/api/",
            "org/bukkit/plugin/java/");

    /**
     * 按常量池引用集合打标。
     *
     * @param references 常量池 UTF8 文本与类引用内部名（大小写会统一小写）
     * @return 只读标签集合（按枚举顺序；空集表示“无特征”）
     */
    public static Set<Tag> classify(Iterable<String> references) {
        EnumSet<Tag> tags = EnumSet.noneOf(Tag.class);
        if (references != null) {
            for (String raw : references) {
                String text = normalize(raw);
                if (text.isEmpty()) {
                    continue;
                }
                for (Rule rule : RULES) {
                    if (text.contains(rule.fragment())) {
                        tags.add(rule.tag());
                    }
                }
            }
        }
        return Collections.unmodifiableSet(tags.isEmpty() ? EnumSet.noneOf(Tag.class) : tags);
    }

    /** 单条引用打标（测试与增量判定用）。 */
    public static Set<Tag> classify(String reference) {
        return classify(reference == null ? List.of() : List.of(reference));
    }

    /** 命中某标签的引用 -> 规则片段（用于生成 reasons）。 */
    public static List<String> reasons(Iterable<String> references) {
        LinkedHashSet<String> reasons = new LinkedHashSet<>();
        if (references != null) {
            for (String raw : references) {
                String text = normalize(raw);
                if (text.isEmpty()) {
                    continue;
                }
                for (Rule rule : RULES) {
                    if (text.contains(rule.fragment())) {
                        reasons.add("cp:" + rule.fragment());
                    }
                }
            }
        }
        return List.copyOf(reasons);
    }

    /**
     * 类名是否是 auto-selfheal 候选（只做名字判定；是否真自愈还要看 REDEFINER 标签）。
     *
     * <p>{@code fix} 按“简单类名分词后的词首”匹配（{@code Fixer}/{@code QuickFix} 命中，
     * {@code fixture} 这种包名不命中），避免把普通 fixture 误判。
     */
    public static boolean isSelfHealName(String internalName) {
        if (internalName == null || internalName.isEmpty()) {
            return false;
        }
        String lower = internalName.toLowerCase(Locale.ROOT);
        if (lower.contains("selfheal") || lower.contains("self-heal")
                || lower.contains("self_heal") || lower.contains("repair")
                || lower.contains("guard")) {
            return true;
        }
        String simpleName = internalName.substring(internalName.lastIndexOf('/') + 1);
        for (String token : tokenize(simpleName)) {
            if (token.startsWith("fix")) {
                return true;
            }
        }
        return false;
    }

    /** 简单类名 → 小写词（camelCase / '_' / '-' 边界）。 */
    private static List<String> tokenize(String simpleName) {
        List<String> tokens = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        for (int i = 0; i < simpleName.length(); i++) {
            char c = simpleName.charAt(i);
            if (c == '_' || c == '-' || c == '$') {
                if (current.length() > 0) {
                    tokens.add(current.toString().toLowerCase(Locale.ROOT));
                    current.setLength(0);
                }
                continue;
            }
            if (Character.isUpperCase(c) && current.length() > 0) {
                tokens.add(current.toString().toLowerCase(Locale.ROOT));
                current.setLength(0);
            }
            current.append(c);
        }
        if (current.length() > 0) {
            tokens.add(current.toString().toLowerCase(Locale.ROOT));
        }
        return tokens;
    }

    /** 类名/接口名是否像一个已知插件服务接口。 */
    public static boolean isServiceType(String internalName) {
        if (internalName == null) {
            return false;
        }
        String lower = normalize(internalName);
        for (String marker : SERVICE_MARKERS) {
            if (lower.startsWith(marker) || lower.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    /** UTF8 文本 → 小写可匹配文本；描述符原样保留（子串匹配已够用）。 */
    private static String normalize(String raw) {
        return raw == null ? "" : raw.toLowerCase(Locale.ROOT);
    }

    /** 标签的线格式（日志/TSV 用）。 */
    public static String wire(Tag tag) {
        return tag == null ? "none" : tag.name().toLowerCase(Locale.ROOT);
    }

    /** 标签集合的线格式：{@code technical_loader+redefiner}（枚举顺序，稳定）；空集返回 {@code none}。 */
    public static String wire(Set<Tag> tags) {
        if (tags == null || tags.isEmpty()) {
            return "none";
        }
        List<String> parts = new ArrayList<>();
        for (Tag tag : Tag.values()) {
            if (tags.contains(tag)) {
                parts.add(wire(tag));
            }
        }
        return String.join("+", parts);
    }

    /** 分类结果：一个类 + 命中的标签 + 命中理由。 */
    public static final class Candidate {
        private final String className;
        private final Set<Tag> tags;
        private final List<String> reasons;

        public Candidate(String className, Set<Tag> tags, List<String> reasons) {
            this.className = className == null ? "" : className;
            this.tags = tags == null || tags.isEmpty()
                    ? Collections.emptySet()
                    : Collections.unmodifiableSet(EnumSet.copyOf(tags));
            this.reasons = reasons == null ? List.of() : List.copyOf(new ArrayList<>(reasons));
        }

        /** 内部名（{@code a/b/C}）。 */
        public String className() {
            return className;
        }

        public Set<Tag> tags() {
            return tags;
        }

        public List<String> reasons() {
            return reasons;
        }

        public boolean has(Tag tag) {
            return tag != null && tags.contains(tag);
        }

        /** {@code pluginguard.candidate class=a/b/C tags=loader+redefiner}。 */
        public String logLine() {
            return "pluginguard.candidate class=" + className + " tags=" + wire(tags);
        }

        @Override
        public String toString() {
            return logLine() + " reasons=" + reasons;
        }
    }
}
