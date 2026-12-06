package cn.autoforged.star_sword_mod_1785589476.sever;

import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 断根（RootSever）能力的开关表 —— <b>纯 JDK，不引用任何 Minecraft 类型</b>，可脱离游戏离线断言。
 *
 * <h2>这是什么</h2>
 * <p>把外部研究工具 {@code harness-agent-sever} 的「静态根断根」能力并入攻击侧：
 * 目标实体被别的模组用<b>实体之外的静态容器</b>持有（本体外置）时，普通伤害/移除都杀不死它，
 * 此时从所有已加载类的静态字段出发做对象图 BFS，找到"能到达目标的容器"，再直接改容器底层存储
 * 把"通向目标的那一条引用链"摘掉。
 *
 * <h2>开关约定</h2>
 * <ul>
 *   <li>与 {@code AttackOptions} 同口径：<b>按玩家</b>记录，{@code null} 玩家表示"没有玩家上下文"
 *       （离线投掷者、后台逻辑），回落到 {@code -D} 启动默认值；</li>
 *   <li>所有能力开关<b>默认关闭</b>：关掉 = 断根能力完全不存在（扫描都不会执行）；</li>
 *   <li>运行期可改：面板/编辑器只需调用这里的 setter，{@code AttackOptions} 的写法是同一套；</li>
 *   <li>数值项（扫描上限 / 预算）是全局的，只有 {@code -D} 或 setter 能改，不进面板也可以。</li>
 * </ul>
 *
 * <h2>为什么默认关闭、且单独一张表</h2>
 * <p>断根是一次"改服务端内存"的重手段，单次扫描在真实整合包里可达数百毫秒到数秒（同步跑在服务端线程上），
 * 不属于"每一下攻击都该做"的事。它也不属于 {@code AttackOptions} 那套"我的剑怎么打"的语义，
 * 因此单独成表，避免和别的改动互相覆盖。
 */
public final class SeverOptions {

    // ===================== 面板 id（供面板/编辑器侧接线；本类只声明，不注册） =====================

    /**
     * 面板项 id 的<b>稳定契约</b>：面板/编辑器侧按这些 id 建行并调用对应 setter 即可，不需要改本类。
     * 命名沿用攻击侧 {@code attack_*} 风格，避免和发现器（{@code discovery_*}）混淆。
     */
    public static final String PANEL_ID_ENABLED = "attack_root_sever";
    public static final String PANEL_ID_MODE = "attack_root_sever_mode";
    public static final String PANEL_ID_REMOVE_ENTITY = "attack_root_sever_remove_entity";
    public static final String PANEL_ID_ONLY_WHEN_SURVIVES = "attack_root_sever_only_when_survives";

    // ===================== 系统属性（-D 注入；按玩家设置缺失时使用） =====================

    /** 总闸：开启后攻击路径才会尝试断根。 */
    public static final String PROP_ENABLED = "star_sword.sever.enabled";
    /** 模式：{@code find} 只扫描并报告 / {@code sever} 真正做容器手术。 */
    public static final String PROP_MODE = "star_sword.sever.mode";
    /** 断根成功后是否顺带把目标实体从世界里移除（复用实体移除层）。 */
    public static final String PROP_REMOVE_ENTITY = "star_sword.sever.removeEntity";
    /** 只在目标"还活着/未被移除"时才断根（默认开：已经死了就没必要重手段）。 */
    public static final String PROP_ONLY_WHEN_SURVIVES = "star_sword.sever.onlyWhenSurvives";
    /** 同一目标两次断根之间的最小间隔（tick）。防止死亡锁每 tick 触发重扫描。 */
    public static final String PROP_COOLDOWN_TICKS = "star_sword.sever.cooldownTicks";
    /** 同一服务端 tick 内最多允许几次断根扫描（保护 AoE 清场：范围里几十只怪不能每只扫一遍）。 */
    public static final String PROP_MAX_SCANS_PER_TICK = "star_sword.sever.maxScansPerTick";
    /** 单次扫描最多枚举的静态引用字段数。 */
    public static final String PROP_MAX_STATIC_FIELDS = "star_sword.sever.maxStaticFields";
    /** 单次扫描最多遍历的 BFS 节点数。 */
    public static final String PROP_MAX_NODES = "star_sword.sever.maxNodes";
    /** 单次扫描时间预算（毫秒，同步跑在服务端线程上，超限返回已找到的命中）。 */
    public static final String PROP_SCAN_BUDGET_MS = "star_sword.sever.scanBudgetMs";
    /** 单个容器最多查看的元素数。 */
    public static final String PROP_MAX_ELEMENTS = "star_sword.sever.maxElements";
    /** 引用路径最大深度（跳）。 */
    public static final String PROP_MAX_DEPTH = "star_sword.sever.maxDepth";
    /** 最多记录多少条命中。 */
    public static final String PROP_MAX_HITS = "star_sword.sever.maxHits";

    /**
     * {@code find} 没有任何命中时的"按持有类兜底"token 列表（逗号分隔，全限定名或唯一类名子串）。
     *
     * <p>用于"根容器装的对象完全不回指实体"的形态（典型：Flashfur 的
     * {@code MetapotentFlashfurLevel.metapotentFlashfurList}）：静态根 BFS 到不了实体，
     * 只能按持有类清静态容器。默认空（不做兜底）；例如设成
     * {@code -Dstar_sword.sever.fallbackClassTokens=MetapotentFlashfurLevel}。
     */
    public static final String PROP_FALLBACK_CLASS_TOKENS = "star_sword.sever.fallbackClassTokens";

    /**
     * {@code rootclass} 之后是否清理"根容器元素能到达的实体"以及"同包孤儿实体"（默认开）。
     *
     * <p>为什么需要：Flashfur 的 {@code MetapotentFlashfurLevel.metapotentFlashfurList} 被清空后，
     * 渲染会消失，但真正的代理实体 {@code MetapotentFlashfurEntity} 还留在世界里
     * （碰撞箱/血条/粒子残留，重进世界仍是静止透明实体）。这里按元素引用 + 同包扫描把代理实体
     * 也走 {@code EntityRemover.hardRemove} 真正移除。默认开；关掉则只清容器、不动实体。
     */
    public static final String PROP_REMOVE_ORPHAN_ENTITIES = "star_sword.sever.removeOrphanEntities";

    /**
     * {@code rootclass} 之后是否调用持有类自己的"清存档目录"入口（默认开）。
     *
     * <p>Flashfur 的 {@code saveMetapotentFlashfurs} 在列表为空时<b>跳过保存</b>，旧文件会残留，
     * 重进世界 {@code loadMetapotentFlashfurs} 会从旧文件重建。它的
     * {@code MetapotentFlashfurLevel.clearDirectory(MinecraftServer, String)} 就是官方清理入口；
     * 这里用反射按签名找（只对存在该静态方法的持有类生效），调用后下一次加载不会复活。
     */
    public static final String PROP_CLEAR_HOLDER_PERSISTENCE = "star_sword.sever.clearHolderPersistence";

    /**
     * {@code find} 无命中时是否自动探测"持有类"并执行 rootclass（默认开）。
     *
     * <p>规则：在<b>目标实体同包</b>的已加载类里找"静态容器里装着与本实体同名前缀对象"的类
     * （例如 {@code MetapotentFlashfurEntity} → 同包 {@code MetapotentFlashfurLevel} 的静态列表装着
     * {@code MetapotentFlashfur}）。唯一命中才执行，多个候选只记日志不猜。
     * 这样 Flashfur 这类"根容器元素不回指实体"的目标，攻击路径也能自动断根，而不是只能手敲命令。
     */
    public static final String PROP_AUTO_HOLDER_FALLBACK = "star_sword.sever.autoHolderFallback";

    /**
     * 静态容器被整体替换时用哪种实现：
     * <ul>
     *   <li>{@code empty}（默认）：同类型空容器（原来做法）；</li>
     *   <li>{@code blackhole}：字段声明类型是<b>接口</b>（{@code List/Collection/Set/Map}）时，
     *       换成"吞掉一切写入"的恒空容器（{@link SeverSinkContainers}），
     *       防止对方 {@code add()} 回来复活（磁盘重载、重生逻辑）；
     *       字段声明成具体类（如 {@code ProtectedArrayList}）时仍回退空容器。</li>
     * </ul>
     * 默认 {@code empty}：黑洞只建议在"清空后仍被重新填回"的目标上开。
     */
    public static final String PROP_CONTAINER_MODE = "star_sword.sever.containerMode";

    /** 断根模式。 */
    public enum Mode {
        /** 只扫描 + 打命中日志，<b>不写任何东西</b>（只读探针，适合先确认"根在哪"）。 */
        FIND(0, "只报告"),
        /** 扫描后真正执行容器手术（压缩摘除 / 替换同类型空容器）。 */
        SEVER(1, "执行断根");

        public final int code;
        public final String label;

        Mode(int code, String label) {
            this.code = code;
            this.label = label;
        }

        public static Mode fromCode(int code) {
            for (Mode mode : values()) {
                if (mode.code == code) {
                    return mode;
                }
            }
            return SEVER;
        }

        public static Mode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return SEVER;
            }
            String value = raw.trim().toLowerCase(Locale.ROOT);
            return switch (value) {
                case "find", "report", "readonly", "只报告", "0" -> FIND;
                default -> SEVER;
            };
        }
    }

    /**
     * 容器替换模式：{@link #EMPTY} = 空容器（默认）；{@link #BLACKHOLE} = 接口类型字段换"黑洞容器"。
     */
    public enum ContainerMode {
        EMPTY("空容器"),
        BLACKHOLE("黑洞容器");

        public final String label;

        ContainerMode(String label) {
            this.label = label;
        }

        public static ContainerMode parse(String raw) {
            if (raw == null || raw.isBlank()) {
                return EMPTY;
            }
            String value = raw.trim().toLowerCase(Locale.ROOT);
            return switch (value) {
                case "blackhole", "black-hole", "sink", "黑洞", "black" -> BLACKHOLE;
                default -> EMPTY;
            };
        }
    }

    // ===================== 启动默认值 =====================

    private static final boolean ENABLED_DEFAULT = truthy(System.getProperty(PROP_ENABLED, "false"));
    private static final Mode MODE_DEFAULT = Mode.parse(System.getProperty(PROP_MODE, "sever"));
    private static final boolean REMOVE_ENTITY_DEFAULT =
            truthy(System.getProperty(PROP_REMOVE_ENTITY, "true"));
    private static final boolean ONLY_WHEN_SURVIVES_DEFAULT =
            truthy(System.getProperty(PROP_ONLY_WHEN_SURVIVES, "true"));

    private static final int COOLDOWN_TICKS_DEFAULT =
            clampInt(System.getProperty(PROP_COOLDOWN_TICKS, "200"), 200, 0, 72_000);
    private static final int MAX_SCANS_PER_TICK_DEFAULT =
            clampInt(System.getProperty(PROP_MAX_SCANS_PER_TICK, "1"), 1, 1, 64);
    private static final int MAX_STATIC_FIELDS_DEFAULT =
            clampInt(System.getProperty(PROP_MAX_STATIC_FIELDS, "20000"), 20_000, 1_000, 40_000);
    private static final int MAX_NODES_DEFAULT =
            clampInt(System.getProperty(PROP_MAX_NODES, "200000"), 200_000, 10_000, 500_000);
    private static final int SCAN_BUDGET_MS_DEFAULT =
            clampInt(System.getProperty(PROP_SCAN_BUDGET_MS, "1000"), 1_000, 50, 5_000);
    private static final int MAX_ELEMENTS_DEFAULT =
            clampInt(System.getProperty(PROP_MAX_ELEMENTS, "5000"), 5_000, 64, 20_000);
    private static final int MAX_DEPTH_DEFAULT =
            clampInt(System.getProperty(PROP_MAX_DEPTH, "6"), 6, 1, 10);
    private static final int MAX_HITS_DEFAULT =
            clampInt(System.getProperty(PROP_MAX_HITS, "200"), 200, 1, 1_000);
    /** 兜底持有类 token：默认空。 */
    private static final String[] FALLBACK_CLASS_TOKENS_DEFAULT =
            splitTokens(System.getProperty(PROP_FALLBACK_CLASS_TOKENS, ""));
    /** rootclass 后清理孤儿实体：默认开。 */
    private static final boolean REMOVE_ORPHAN_ENTITIES_DEFAULT =
            truthy(System.getProperty(PROP_REMOVE_ORPHAN_ENTITIES, "true"));
    /** rootclass 后调用持有类清存档目录入口：默认开。 */
    private static final boolean CLEAR_HOLDER_PERSISTENCE_DEFAULT =
            truthy(System.getProperty(PROP_CLEAR_HOLDER_PERSISTENCE, "true"));
    /** find 无命中时自动探测持有类：默认开。 */
    private static final boolean AUTO_HOLDER_FALLBACK_DEFAULT =
            truthy(System.getProperty(PROP_AUTO_HOLDER_FALLBACK, "true"));
    /** 容器替换模式：默认 empty（黑洞默认关，只在确有"清空后重新填回"时启用）。 */
    private static final ContainerMode CONTAINER_MODE_DEFAULT =
            ContainerMode.parse(System.getProperty(PROP_CONTAINER_MODE, "empty"));

    // ===================== 运行期镜像（按玩家） =====================

    private static final Map<UUID, Boolean> ENABLED = new ConcurrentHashMap<>();
    private static final Map<UUID, Mode> MODE = new ConcurrentHashMap<>();
    private static final Map<UUID, Boolean> REMOVE_ENTITY = new ConcurrentHashMap<>();
    private static final Map<UUID, Boolean> ONLY_WHEN_SURVIVES = new ConcurrentHashMap<>();

    /** 运行期可改的兜底持有类 token（全局；面板可后续接一个字符串项）。 */
    private static volatile String[] fallbackClassTokens = FALLBACK_CLASS_TOKENS_DEFAULT;

    /** 运行期可改的容器替换模式（全局；默认启动值，面板/命令后续可接）。 */
    private static volatile ContainerMode containerMode = CONTAINER_MODE_DEFAULT;

    private SeverOptions() {
    }

    // ===================== 总闸 =====================

    /** 该玩家的断根总闸；{@code null} 玩家回落启动默认值。 */
    public static boolean enabled(UUID playerId) {
        return playerId == null ? ENABLED_DEFAULT
                : ENABLED.getOrDefault(playerId, ENABLED_DEFAULT);
    }

    public static void setEnabled(UUID playerId, boolean value) {
        if (playerId == null) {
            return;
        }
        ENABLED.put(playerId, value);
    }

    /** 该玩家"总闸 + 模式"是否允许真正写容器（{@code FIND} 模式下不写）。 */
    public static boolean severAllowed(UUID playerId) {
        return enabled(playerId) && mode(playerId) == Mode.SEVER;
    }

    // ===================== 模式 =====================

    public static Mode mode(UUID playerId) {
        return playerId == null ? MODE_DEFAULT : MODE.getOrDefault(playerId, MODE_DEFAULT);
    }

    public static void setMode(UUID playerId, Mode value) {
        if (playerId == null || value == null) {
            return;
        }
        MODE.put(playerId, value);
    }

    // ===================== 子开关 =====================

    /** 断根后是否把目标实体也从世界里移除（默认开）。 */
    public static boolean removeEntity(UUID playerId) {
        return playerId == null ? REMOVE_ENTITY_DEFAULT
                : REMOVE_ENTITY.getOrDefault(playerId, REMOVE_ENTITY_DEFAULT);
    }

    public static void setRemoveEntity(UUID playerId, boolean value) {
        if (playerId == null) {
            return;
        }
        REMOVE_ENTITY.put(playerId, value);
    }

    /** 只在目标还活着/没被移除时断根（默认开）。 */
    public static boolean onlyWhenSurvives(UUID playerId) {
        return playerId == null ? ONLY_WHEN_SURVIVES_DEFAULT
                : ONLY_WHEN_SURVIVES.getOrDefault(playerId, ONLY_WHEN_SURVIVES_DEFAULT);
    }

    public static void setOnlyWhenSurvives(UUID playerId, boolean value) {
        if (playerId == null) {
            return;
        }
        ONLY_WHEN_SURVIVES.put(playerId, value);
    }

    // ===================== 全局数值 =====================

    public static int cooldownTicks() {
        return COOLDOWN_TICKS_DEFAULT;
    }

    /** 同一服务端 tick 内最多允许几次断根扫描（默认 1：AoE 清场不会对几十只怪逐个重扫）。 */
    public static int maxScansPerTick() {
        return MAX_SCANS_PER_TICK_DEFAULT;
    }

    public static int maxStaticFields() {
        return MAX_STATIC_FIELDS_DEFAULT;
    }

    public static int maxNodes() {
        return MAX_NODES_DEFAULT;
    }

    public static int scanBudgetMs() {
        return SCAN_BUDGET_MS_DEFAULT;
    }

    public static int maxElements() {
        return MAX_ELEMENTS_DEFAULT;
    }

    public static int maxDepth() {
        return MAX_DEPTH_DEFAULT;
    }

    public static int maxHits() {
        return MAX_HITS_DEFAULT;
    }

    /**
     * {@code find} 无命中时按"持有类"兜底的 token 列表（全局，运行期可改）。
     *
     * <p>默认空数组 = 不兜底。典型配置：
     * {@code -Dstar_sword.sever.fallbackClassTokens=MetapotentFlashfurLevel}。
     * <b>风险</b>：这会清掉该类的<b>所有</b>静态容器（等价手动 {@code rootclass}），
     * 只适合"确认过这个类就是目标持有者"的场合；默认空就是防误伤。
     */
    public static String[] fallbackClassTokens() {
        return fallbackClassTokens.clone();
    }

    /** 运行期设置兜底 token（逗号分隔；空/空白 = 关闭）。 */
    public static void setFallbackClassTokens(String csv) {
        fallbackClassTokens = splitTokens(csv);
    }

    /** {@code rootclass} 后是否清理元素可达实体 + 同包孤儿实体（默认开）。 */
    public static boolean removeOrphanEntities() {
        return REMOVE_ORPHAN_ENTITIES_DEFAULT;
    }

    /** {@code rootclass} 后是否调用持有类的清存档目录入口（默认开）。 */
    public static boolean clearHolderPersistence() {
        return CLEAR_HOLDER_PERSISTENCE_DEFAULT;
    }

    /** {@code find} 无命中时是否自动探测同包持有类并执行 rootclass（默认开）。 */
    public static boolean autoHolderFallback() {
        return AUTO_HOLDER_FALLBACK_DEFAULT;
    }

    /** 容器替换模式（默认 {@link ContainerMode#EMPTY}）。 */
    public static ContainerMode containerMode() {
        return containerMode;
    }

    /** 运行期设置容器替换模式（离线自测/面板/命令用）。 */
    public static void setContainerMode(ContainerMode value) {
        containerMode = value == null ? ContainerMode.EMPTY : value;
    }

    /** 扫描硬上限打包，{@link SeverScan} 只认这个对象（便于离线自测时用更小的预算）。 */
    public static Limits limits() {
        return new Limits(MAX_STATIC_FIELDS_DEFAULT, MAX_NODES_DEFAULT, SCAN_BUDGET_MS_DEFAULT,
                MAX_ELEMENTS_DEFAULT, MAX_DEPTH_DEFAULT, MAX_HITS_DEFAULT);
    }

    // ===================== 清理 / 描述 =====================

    /** 玩家退服/重置时清掉个人运行期镜像（回落到启动默认值）。 */
    public static void clear(UUID playerId) {
        if (playerId == null) {
            return;
        }
        ENABLED.remove(playerId);
        MODE.remove(playerId);
        REMOVE_ENTITY.remove(playerId);
        ONLY_WHEN_SURVIVES.remove(playerId);
    }

    /** 服务端停止时清空整张运行期镜像。 */
    public static void clearAll() {
        ENABLED.clear();
        MODE.clear();
        REMOVE_ENTITY.clear();
        ONLY_WHEN_SURVIVES.clear();
        fallbackClassTokens = FALLBACK_CLASS_TOKENS_DEFAULT;
    }

    /** 当前口径快照，供日志 / 面板状态输出使用。 */
    public static String describe() {
        return "断根总闸=" + ENABLED_DEFAULT
                + " 模式=" + MODE_DEFAULT.label
                + " 移除实体=" + REMOVE_ENTITY_DEFAULT
                + " 仅存活时=" + ONLY_WHEN_SURVIVES_DEFAULT
                + " 冷却=" + COOLDOWN_TICKS_DEFAULT + "t"
                + " 每tick扫描上限=" + MAX_SCANS_PER_TICK_DEFAULT
                + " 静态字段上限=" + MAX_STATIC_FIELDS_DEFAULT
                + " 节点上限=" + MAX_NODES_DEFAULT
                + " 扫描预算=" + SCAN_BUDGET_MS_DEFAULT + "ms"
                + " 元素上限=" + MAX_ELEMENTS_DEFAULT
                + " 深度=" + MAX_DEPTH_DEFAULT
                + " 命中上限=" + MAX_HITS_DEFAULT
                + " 兜底持有类=" + String.join(",", fallbackClassTokens)
                + " 清孤儿实体=" + REMOVE_ORPHAN_ENTITIES_DEFAULT
                + " 清持有类存档=" + CLEAR_HOLDER_PERSISTENCE_DEFAULT
                + " 自动探测持有类=" + AUTO_HOLDER_FALLBACK_DEFAULT
                + " 容器模式=" + containerMode.label;
    }

    /** 单个玩家的运行期口径描述（{@code null} 玩家只看启动默认值）。 */
    public static String describe(UUID playerId) {
        if (playerId == null) {
            return describe();
        }
        return "玩家=" + playerId
                + " 总闸=" + enabled(playerId)
                + " 模式=" + mode(playerId).label
                + " 移除实体=" + removeEntity(playerId)
                + " 仅存活时=" + onlyWhenSurvives(playerId);
    }

    // ===================== 扫描上限 =====================

    /** 扫描硬上限。{@link SeverScan} 只读它，避免每次调用都去读静态字段。 */
    public static final class Limits {
        public final int maxStaticFields;
        public final int maxNodes;
        public final int scanBudgetMs;
        public final int maxElements;
        public final int maxDepth;
        public final int maxHits;

        public Limits(int maxStaticFields, int maxNodes, int scanBudgetMs,
                      int maxElements, int maxDepth, int maxHits) {
            this.maxStaticFields = Math.max(1, maxStaticFields);
            this.maxNodes = Math.max(1, maxNodes);
            this.scanBudgetMs = Math.max(1, scanBudgetMs);
            this.maxElements = Math.max(1, maxElements);
            this.maxDepth = Math.max(1, maxDepth);
            this.maxHits = Math.max(1, maxHits);
        }

        /** 默认口径（与 {@link SeverOptions#limits()} 一致）。 */
        public static Limits defaults() {
            return SeverOptions.limits();
        }

        @Override
        public String toString() {
            return "静态字段<=" + maxStaticFields + " 节点<=" + maxNodes
                    + " 预算<=" + scanBudgetMs + "ms 元素<=" + maxElements
                    + " 深度<=" + maxDepth + " 命中<=" + maxHits;
        }
    }

    // ===================== 解析工具 =====================

    /** 逗号分隔 token：去空白、丢空项；{@code null}/空白返回空数组。 */
    private static String[] splitTokens(String raw) {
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

    private static boolean truthy(String raw) {
        if (raw == null) {
            return false;
        }
        String value = raw.trim().toLowerCase(Locale.ROOT);
        return "1".equals(value) || "true".equals(value) || "on".equals(value) || "yes".equals(value);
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
