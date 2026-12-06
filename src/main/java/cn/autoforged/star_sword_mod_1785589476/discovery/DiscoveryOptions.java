package cn.autoforged.star_sword_mod_1785589476.discovery;

import java.util.Locale;

/**
 * 发现器的开关表（独立于 {@code AttackOptions}，避免和攻击侧那张表互相覆盖）。
 *
 * <h2>为什么单独一张表</h2>
 * <p>发现器是"状态发现"而不是"攻击手段"，生命周期也不同（默认全关、按需开启、结论只读）。
 * 放在 {@code AttackOptions} 里会让那张表同时承担两种语义，也容易和别的改动冲突。
 * 取值一律来自系统属性 {@code -Dstar_sword.discovery.*}。
 *
 * <h2>四层能力</h2>
 * <table border="1">
 *   <caption>开关 → 启用哪一层</caption>
 *   <tr><th>属性</th><th>默认</th><th>作用</th></tr>
 *   <tr><td>{@code enabled}</td><td>false</td><td>总闸：关掉则三层全部不执行</td></tr>
 *   <tr><td>{@code diff}</td><td>false</td><td><b>P1 差分定位</b>：施加已知伤害后比对全字段，输出候选</td></tr>
 *   <tr><td>{@code staticRoots}</td><td>false</td><td><b>P2 静态根扩散</b>：从实体出发 + 展开模组静态 Map/List，找"本体不在实体上"的血量</td></tr>
 *   <tr><td>{@code writeBack}</td><td>false</td><td><b>P3/P4 消费</b>：把发现结果接进写入路径（按极性决定写什么值）</td></tr>
 * </table>
 *
 * <p>数值项：候选上限、静态展开深度、容器元素上限，都有硬上限防止把服务器扫穿。
 */
public final class DiscoveryOptions {

    public static final String PROP_ENABLED = "star_sword.discovery.enabled";
    public static final String PROP_DIFF = "star_sword.discovery.diff";
    public static final String PROP_STATIC_ROOTS = "star_sword.discovery.staticRoots";
    public static final String PROP_WRITE_BACK = "star_sword.discovery.writeBack";
    public static final String PROP_MAX_CANDIDATES = "star_sword.discovery.maxCandidates";
    public static final String PROP_STATIC_DEPTH = "star_sword.discovery.staticDepth";
    public static final String PROP_MAX_ELEMENTS = "star_sword.discovery.maxElements";

    /**
     * 静态根扫描的<b>额外包白名单</b>（逗号分隔）。
     *
     * <p>默认空：静态根只扫本模组包 + 目标实体所属 mod 的包（由实体类推导，受
     * {@link #followEntityPackage()} 控制）。当目标实体的类不在"真正持有静态状态的 mod 包"里
     * （例如实体由 A 库生成、状态在 B 核心模组里）时，用这个属性显式补包。
     */
    public static final String PROP_SCAN_PACKAGES = "star_sword.discovery.scanPackages";

    /**
     * 是否跟随目标实体所属的包（默认开）。
     *
     * <p>关掉后只剩"本模组包 + 显式白名单"，等价于改动前的行为。
     */
    public static final String PROP_FOLLOW_ENTITY_PACKAGE = "star_sword.discovery.followEntityPackage";

    /** 默认值（全部关闭）。 */
    private static final boolean ENABLED_DEFAULT = truthy(System.getProperty(PROP_ENABLED, "false"));
    private static final boolean DIFF_DEFAULT = truthy(System.getProperty(PROP_DIFF, "false"));
    private static final boolean STATIC_ROOTS_DEFAULT = truthy(System.getProperty(PROP_STATIC_ROOTS, "false"));
    private static final boolean WRITE_BACK_DEFAULT = truthy(System.getProperty(PROP_WRITE_BACK, "false"));

    private static final int MAX_CANDIDATES_DEFAULT =
            clampInt(System.getProperty(PROP_MAX_CANDIDATES, "8"), 8, 1, 32);
    private static final int STATIC_DEPTH_DEFAULT =
            clampInt(System.getProperty(PROP_STATIC_DEPTH, "3"), 3, 1, 6);
    private static final int MAX_ELEMENTS_DEFAULT =
            clampInt(System.getProperty(PROP_MAX_ELEMENTS, "64"), 64, 1, 512);

    private static final boolean FOLLOW_ENTITY_PACKAGE_DEFAULT =
            truthy(System.getProperty(PROP_FOLLOW_ENTITY_PACKAGE, "true"));
    /** 白名单：逗号分隔，解析时去掉空项与首尾空白。 */
    private static final String[] SCAN_PACKAGES_DEFAULT =
            split(System.getProperty(PROP_SCAN_PACKAGES, ""));

    private static volatile boolean enabled = ENABLED_DEFAULT;
    private static volatile boolean diff = DIFF_DEFAULT;
    private static volatile boolean staticRoots = STATIC_ROOTS_DEFAULT;
    private static volatile boolean writeBack = WRITE_BACK_DEFAULT;

    private DiscoveryOptions() {
    }

    /** 总闸。 */
    public static boolean enabled() {
        return enabled;
    }

    public static void setEnabled(boolean value) {
        enabled = value;
    }

    /** P1 差分定位是否启用（同时要求总闸开着）。 */
    public static boolean diffEnabled() {
        return enabled && diff;
    }

    public static void setDiff(boolean value) {
        diff = value;
    }

    /** P2 静态根扩散是否启用（同时要求总闸开着）。 */
    public static boolean staticRootsEnabled() {
        return enabled && staticRoots;
    }

    public static void setStaticRoots(boolean value) {
        staticRoots = value;
    }

    /** P3/P4 是否把发现结果用于写入。 */
    public static boolean writeBackEnabled() {
        return enabled && writeBack;
    }

    public static void setWriteBack(boolean value) {
        writeBack = value;
    }

    public static int maxCandidates() {
        return MAX_CANDIDATES_DEFAULT;
    }

    public static int staticDepth() {
        return STATIC_DEPTH_DEFAULT;
    }

    public static int maxElements() {
        return MAX_ELEMENTS_DEFAULT;
    }

    /** 静态根是否跟随目标实体所属的包（默认开）。 */
    public static boolean followEntityPackage() {
        return FOLLOW_ENTITY_PACKAGE_DEFAULT;
    }

    /** 静态根扫描的额外包白名单（已去空白，可能为空）。 */
    public static String[] scanPackages() {
        return SCAN_PACKAGES_DEFAULT.clone();
    }

    /** 当前口径快照，供日志/状态输出使用。 */
    public static String describe() {
        return "总闸=" + enabled
                + " 差分=" + diff
                + " 静态根=" + staticRoots
                + " 写回=" + writeBack
                + " 候选上限=" + MAX_CANDIDATES_DEFAULT
                + " 静态深度=" + STATIC_DEPTH_DEFAULT
                + " 元素上限=" + MAX_ELEMENTS_DEFAULT
                + " 跟随实体包=" + FOLLOW_ENTITY_PACKAGE_DEFAULT
                + " 白名单包=" + String.join(",", SCAN_PACKAGES_DEFAULT);
    }

    /** 逗号分隔解析：去空白、丢空项。 */
    private static String[] split(String raw) {
        if (raw == null || raw.isBlank()) {
            return new String[0];
        }
        String[] parts = raw.split(",");
        java.util.List<String> out = new java.util.ArrayList<>(parts.length);
        for (String part : parts) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return out.toArray(new String[0]);
    }

    private static boolean truthy(String raw) {        if (raw == null) {
            return false;
        }
        String v = raw.trim().toLowerCase(Locale.ROOT);
        return "1".equals(v) || "true".equals(v) || "on".equals(v) || "yes".equals(v);
    }

    private static int clampInt(String raw, int fallback, int min, int max) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return Math.max(min, Math.min(max, parsed));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
