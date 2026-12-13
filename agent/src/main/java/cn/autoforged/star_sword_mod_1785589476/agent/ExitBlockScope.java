package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.File;
import java.net.URI;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
import java.security.ProtectionDomain;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * exitblock 的"类归属"判定：<b>只处理不在 MC/Forge/JDK 启动 classpath 内的类</b>。
 *
 * <p>判据与项目里既有的"第三方判定"同源：先看前缀（JDK / MC / Forge / 启动器库），
 * 再看类的 {@link ProtectionDomain} 代码源是否落在 JVM 启动时的
 * {@code java.class.path} / {@code jdk.module.path} 里；落在里面 = 官方类，一个字节都不动。
 * 两者都拿不到/无法证明时<b>不处理</b>（fail-open）。
 *
 * <p>为什么不用"类名里有没有 minecraft"：模组完全可以把自己的类放在任意包下；
 * 反过来，Forge 的库也不全叫 {@code net.minecraft}。启动 classpath 是唯一稳定的
 * "谁在启动时就在"的事实。
 */
public final class ExitBlockScope {

    /** 启动器/JDK/MC/Forge 常见前缀：快速路径，命中即"不是模组类"。 */
    private static final String[] OFFICIAL_PREFIXES = {
            "java.", "javax.", "jdk.", "sun.", "com.sun.",
            "net.minecraft.", "net.minecraftforge.", "cpw.mods.", "com.mojang.",
            "org.spongepowered.", "org.objectweb.asm.", "org.slf4j.", "org.apache.",
            "com.google.", "io.netty.", "it.unimi.", "org.lwjgl.", "com.electronwill.",
            "org.jetbrains.", "org.joml.", "oshi.", "org.intellij."
    };

    private final Set<String> officialRoots;
    private final List<String> allowedPrefixes;

    /**
     * @param allowedPrefixes 额外放行的包前缀（测试夹具用；生产默认空）
     */
    public ExitBlockScope(List<String> allowedPrefixes) {
        this.officialRoots = scanOfficialRoots();
        List<String> prefixes = new ArrayList<>();
        if (allowedPrefixes != null) {
            for (String prefix : allowedPrefixes) {
                if (prefix != null && !prefix.isBlank()) {
                    prefixes.add(prefix.trim());
                }
            }
        }
        this.allowedPrefixes = List.copyOf(prefixes);
    }

    /** 生产默认：不额外放行任何包。 */
    public ExitBlockScope() {
        this(List.of());
    }

    /** 启动 classpath 的规范化路径集合（只读）。 */
    public Set<String> officialRoots() {
        return officialRoots;
    }

    /** 我方类（豁免）或显式放行的测试夹具。 */
    public boolean isExempt(String binaryName) {
        if (binaryName == null || binaryName.isBlank()) {
            return true;
        }
        if (binaryName.startsWith(ExitBlock.OWN_PREFIX)) {
            return true;
        }
        for (String prefix : allowedPrefixes) {
            if (binaryName.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 官方类（JDK / MC / Forge / 启动器 classpath）。 */
    public boolean isOfficial(String binaryName, Module module, ProtectionDomain domain) {
        if (binaryName == null || binaryName.isBlank()) {
            return true;
        }
        for (String prefix : OFFICIAL_PREFIXES) {
            if (binaryName.startsWith(prefix)) {
                return true;
            }
        }
        if (domain == null) {
            return false;
        }
        try {
            CodeSource source = domain.getCodeSource();
            if (source == null || source.getLocation() == null) {
                return false;
            }
            URI location = source.getLocation().toURI();
            Path path = Paths.get(location).toAbsolutePath().normalize();
            String normalized = normalize(path.toString());
            if (normalized == null) {
                return false;
            }
            if (officialRoots.contains(normalized)) {
                return true;
            }
            // jar 内的类：code source 是 jar 路径；目录 classpath 的类：是目录。
            // 两种都按"启动 classpath 的成员"比较；不做前缀/包含匹配。
            return false;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 是否应当被 exitblock 处理：第三方、非豁免、能证明。 */
    public boolean shouldTransform(String binaryName, ClassLoader loader, Module module,
                                   ProtectionDomain domain) {
        if (binaryName == null || binaryName.isBlank() || loader == null) {
            return false; // bootstrap = JDK
        }
        if (isExempt(binaryName) || isOfficial(binaryName, module, domain)) {
            return false;
        }
        // 没有代码源就无法证明"不在启动 classpath"：不猜，保持原样。
        if (domain == null || domain.getCodeSource() == null
                || domain.getCodeSource().getLocation() == null) {
            return false;
        }
        return true;
    }

    // ---------------------------------------------------------------- roots

    private static Set<String> scanOfficialRoots() {
        Set<String> roots = new LinkedHashSet<>();
        addRoots(roots, System.getProperty("java.class.path"));
        addRoots(roots, System.getProperty("jdk.module.path"));
        addRoots(roots, System.getProperty("sun.boot.class.path"));
        return Set.copyOf(roots);
    }

    private static void addRoots(Set<String> roots, String raw) {
        if (raw == null || raw.isBlank()) {
            return;
        }
        for (String entry : raw.split(java.util.regex.Pattern.quote(File.pathSeparator))) {
            if (entry == null || entry.isBlank()) {
                continue;
            }
            try {
                Path path = Paths.get(entry.trim()).toAbsolutePath().normalize();
                String normalized = normalize(path.toString());
                if (normalized != null) {
                    roots.add(normalized);
                }
            } catch (Throwable ignored) {
                // 单个坏条目不影响其它条目
            }
        }
    }

    /** Windows 大小写不敏感：统一小写、分隔符统一；相对路径返回 {@code null}。 */
    static String normalize(String raw) {
        if (raw == null) {
            return null;
        }
        String value = raw.trim();
        if (value.isEmpty()) {
            return null;
        }
        try {
            Path path = Paths.get(value).toAbsolutePath().normalize();
            return path.toString().toLowerCase(Locale.ROOT);
        } catch (Throwable ignored) {
            return null;
        }
    }
}
