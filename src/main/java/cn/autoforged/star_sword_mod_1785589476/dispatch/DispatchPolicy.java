package cn.autoforged.star_sword_mod_1785589476.dispatch;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 管理员定向处置（dispatch）的<b>纯策略层</b>：目标分类、平台/我方拒绝、启动服务跳过、
 * 确认门、预算与参数解析。不依赖 Minecraft、不持有 {@code Class}，因此可离线回归。
 *
 * <p>政策（与设计文档 §7 同步）：
 * <ul>
 *   <li>只对<b>点名</b>的目标生效，默认关闭；</li>
 *   <li>无 {@code --confirm} 一律只出计划；</li>
 *   <li>只对本次进程生效，重启即撤销；不回退目标已经写进存档的内容；</li>
 *   <li>不碰平台类、不碰我方类；launch 服务实现默认跳过，需 {@code --force} 且告警。</li>
 * </ul>
 */
public final class DispatchPolicy {

    /** 每 tick 默认最多处理 20 个类，避免打空一批类时卡死服务器主线程。 */
    public static final int DEFAULT_TICK_BUDGET = 20;

    /** 一条 dispatch 只处理一个 jar；类名模式最多 256 个类，避免误粘贴整张表。 */
    public static final int MAX_EXPLICIT_CLASSES = 256;

    private static final String[] PLATFORM_PREFIXES = {
            "java.", "javax.", "jdk.", "sun.", "com.sun.",
            "net.minecraft.", "net.minecraftforge.", "cpw.mods.", "org.spongepowered.",
            "com.mojang.", "org.objectweb.asm.", "org.slf4j.", "org.apache.logging.",
            "io.netty.", "it.unimi.", "org.lwjgl.", "com.google.",
            "org.openjdk.nashorn.", "jdk.nashorn."
    };

    private static final String SELF_PREFIX =
            "cn.autoforged.star_sword_mod_1785589476.";

    /** Forge/ModLauncher 启动服务接口（按全限定名判定，避免编译期依赖）。 */
    private static final Set<String> LAUNCH_SERVICE_INTERFACES = Set.of(
            "cpw.mods.modlauncher.api.ITransformationService",
            "cpw.mods.modlauncher.api.ILaunchPluginService",
            "cpw.mods.modlauncher.api.IModLocator"
    );

    private DispatchPolicy() {
    }

    /** 平台类：绝对不处置。 */
    public static boolean isPlatformClass(String className) {
        if (className == null) {
            return true;
        }
        for (String prefix : PLATFORM_PREFIXES) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    /** 我方类：绝对不处置。 */
    public static boolean isSelfClass(String className) {
        return className != null && className.startsWith(SELF_PREFIX);
    }

    /** 平台或我方：直接拒绝。 */
    public static boolean isRefused(String className) {
        return isPlatformClass(className) || isSelfClass(className);
    }

    /**
     * 是否实现/继承了 launch 服务接口。传进来的是类自身与全部父类的名字与接口名集合。
     * 默认跳过；只有 {@code --force} 才继续。
     */
    public static boolean isLaunchService(Set<String> typeNames) {
        if (typeNames == null || typeNames.isEmpty()) {
            return false;
        }
        for (String name : typeNames) {
            if (LAUNCH_SERVICE_INTERFACES.contains(name)) {
                return true;
            }
        }
        return false;
    }

    /** 无 confirm 或显式 dryrun ⇒ 只出计划。 */
    public static boolean dryRun(boolean confirm, boolean explicitDryRun) {
        return explicitDryRun || !confirm;
    }

    /** 确认门：执行必须有 {@code --confirm} 且没有 {@code --dryrun}。 */
    public static boolean mayExecute(boolean confirm, boolean explicitDryRun) {
        return confirm && !explicitDryRun;
    }

    /** 每 tick 预算，默认 20，夹在 1..200。 */
    public static int tickBudget(int requested) {
        if (requested <= 0) {
            return DEFAULT_TICK_BUDGET;
        }
        return Math.min(requested, 200);
    }

    /** 解析逗号分隔类名；去空、去重、保留顺序，超过上限直接拒绝。 */
    public static List<String> parseClassList(String csv) {
        if (csv == null || csv.isBlank()) {
            return new ArrayList<>();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String part : csv.split(",")) {
            String name = part.trim();
            if (!name.isEmpty()) {
                out.add(name);
            }
        }
        if (out.size() > MAX_EXPLICIT_CLASSES) {
            return new ArrayList<>();
        }
        return new ArrayList<>(out);
    }

    /**
     * 目标是否为 launch 服务：给定继承链上所有类型名。
     */
    public static boolean isLaunchServiceName(String className, Set<String> hierarchyNames) {
        if (className != null) {
            for (String service : LAUNCH_SERVICE_INTERFACES) {
                if (service.equals(className)) {
                    return true;
                }
            }
        }
        return isLaunchService(hierarchyNames);
    }

    /** 计算 SHA-256（小写十六进制）；失败返回 {@code null}。 */
    public static String sha256(byte[] bytes) {
        if (bytes == null) {
            return null;
        }
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            StringBuilder out = new StringBuilder(digest.length * 2);
            for (byte b : digest) {
                out.append(String.format("%02x", b));
            }
            return out.toString();
        } catch (Throwable throwable) {
            return null;
        }
    }

    /** 是否是 64 位十六进制 SHA-256 前缀/全量。 */
    public static boolean looksLikeSha(String value) {
        if (value == null || value.length() < 8 || value.length() > 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F'))) {
                return false;
            }
        }
        return true;
    }

    /** SHA 匹配：支持全量或至少 8 位前缀，避免要求管理员粘贴 64 位。 */
    public static boolean shaMatches(String expected, String actual) {
        if (expected == null || actual == null) {
            return false;
        }
        String e = expected.toLowerCase(Locale.ROOT);
        String a = actual.toLowerCase(Locale.ROOT);
        return e.length() >= 8 && a.startsWith(e);
    }

    /** 摘要给日志：避免把管理员粘贴的整条路径/哈希原样刷进聊天栏。 */
    public static String shortSha(String sha) {
        return sha == null || sha.length() < 12 ? String.valueOf(sha) : sha.substring(0, 12) + "…";
    }

    /** 只用于测试/诊断：平台前缀的副本。 */
    public static List<String> platformPrefixes() {
        return Arrays.asList(PLATFORM_PREFIXES.clone());
    }

    /** 把路径转成统一比较形式（反斜杠→斜杠、小写盘符）。 */
    public static String normalizePath(String path) {
        if (path == null) {
            return "";
        }
        String normalized = path.replace('\\', '/');
        if (normalized.length() >= 2 && normalized.charAt(1) == ':') {
            normalized = normalized.substring(0, 1).toUpperCase(Locale.ROOT)
                    + normalized.substring(1);
        }
        return normalized;
    }

    /** 目标描述串的摘要（日志用）。 */
    public static String describeTarget(String target) {
        if (target == null || target.isBlank()) {
            return "(none)";
        }
        byte[] bytes = target.getBytes(StandardCharsets.UTF_8);
        String sha = sha256(bytes);
        return target.length() <= 80 ? target : target.substring(0, 77) + "…(" + shortSha(sha) + ")";
    }
}
