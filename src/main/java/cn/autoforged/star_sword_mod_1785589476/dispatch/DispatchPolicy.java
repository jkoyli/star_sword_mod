package cn.autoforged.star_sword_mod_1785589476.dispatch;

import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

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
    private static final String SELF_EARLY_PREFIX =
            "cn.autoforged.star_sword_early.";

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
        return className != null && (className.startsWith(SELF_PREFIX)
                || className.startsWith(SELF_EARLY_PREFIX));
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

    // ===================== 危险区（面板可操控）：纯策略 =====================

    /**
     * 机制面板「危险区」三条开关的纯策略层：权限、目标筛选、潜行门、限频与文案折行。
     *
     * <p>为什么放在这里：本类<b>不依赖 Minecraft、不持有 {@code Class} 引用</b>，
     * {@code tools/MechanicDangerousTest} 才能离线把整套判据断言一遍。危险能力最怕的不是
     * "关不掉"，而是"面板上看着是关的、服务端却按开跑"——这类偏差只能在纯函数层拦住。
     *
     * <p>三条的能力边界（与 {@code MechanicRegistry} 注册项一一对应）：
     * <ul>
     *   <li>{@link #ID_HOLLOW}：对<b>命中实体</b>的运行时类做方法层打空，只对本次进程生效；</li>
     *   <li>{@link #ID_SWAP}：重建目标所在维度的实体容器，打断"把我加回来"型自愈；</li>
     *   <li>{@link #ID_REMOVE_PLAYERS}：只放宽 {@code RemovalPolicy} 的玩家豁免，不动血量/死亡/存在性。</li>
     * </ul>
     */
    public static final class Danger {

        /** 面板项 id：攻击时打空命中实体的运行时类（方法层）。 */
        public static final String ID_HOLLOW = "attack_dispatch_hollow";
        /** 面板项 id：攻击时重建目标所在维度的实体容器。 */
        public static final String ID_SWAP = "attack_dispatch_swapcontainer";
        /** 面板项 id：移除不再跳过玩家。 */
        public static final String ID_REMOVE_PLAYERS = "attack_remove_including_players";

        /** 三条的固定顺序（面板/测试都按它遍历，避免两边各写一份）。 */
        public static final List<String> IDS = List.of(ID_HOLLOW, ID_SWAP, ID_REMOVE_PLAYERS);

        /** 危险项的最低权限等级：默认 2；设为 0 = 任意玩家（私服）。 */
        public static final String PROP_OP_LEVEL = "star_sword.mechanic.dangerousOpLevel";
        /** 处置目标范围：{@code class}（默认，只打命中实体的运行时类）/ {@code jar}（整个来源）。 */
        public static final String PROP_SCOPE = "star_sword.dispatch.scope";
        /** 每会话每玩家最多执行几次。 */
        public static final String PROP_MAX_PER_SESSION = "star_sword.dispatch.maxPerSession";

        /** 默认最低权限：2（普通 OP）。 */
        public static final int DEFAULT_OP_LEVEL = 2;
        /** 默认每会话每玩家上限：3。 */
        public static final int DEFAULT_MAX_PER_SESSION = 3;
        /** 目标范围：只处置命中实体的运行时类（默认）。 */
        public static final String SCOPE_CLASS = "class";
        /** 目标范围：处置命中实体所在 jar 的全部类（需显式配置，风险更高）。 */
        public static final String SCOPE_JAR = "jar";

        /** 同一玩家同一目标类的冷却窗口。 */
        public static final long CLASS_WINDOW_MS = 30_000L;
        /** 非潜行攻击只记一条 {@code dispatch.auto.armed} 的间隔（tick）。 */
        public static final int ARMED_LOG_TICKS = 40;

        // ===================== blockedBy 条件 id（互斥、可读、稳定） =====================
        /** 开关全关：hollow 与 swap 都为假。 */
        public static final String BLOCKED_SWITCHES_OFF = "switches-off";
        /** 服务端二次权限校验未通过。 */
        public static final String BLOCKED_NO_PERMISSION = "no-permission";
        /** 本次不是潜行攻击。 */
        public static final String BLOCKED_NOT_SNEAKING = "not-sneaking";
        /** 目标是玩家（面板危险区默认排除玩家）。 */
        public static final String BLOCKED_PLAYER_TARGET = "player-target";
        /** 目标是我方受保护实体。 */
        public static final String BLOCKED_PROTECTED_ENTITY = "protected-entity";
        /** 目标是平台类。 */
        public static final String BLOCKED_PLATFORM_CLASS = "platform-class";
        /** 目标是我方类。 */
        public static final String BLOCKED_SELF_CLASS = "self-class";
        /** 目标类名缺失/为空。 */
        public static final String BLOCKED_UNKNOWN_CLASS = "unknown-class";
        /** 最近命中记录缺失或不是这一下命中的目标。 */
        public static final String BLOCKED_STALE_TARGET = "stale-target";
        /** 本会话每玩家配额已用完。 */
        public static final String BLOCKED_SESSION_CAP = "session-cap";
        /** 同一玩家同一目标类仍在 30s 冷却窗口内。 */
        public static final String BLOCKED_CLASS_WINDOW = "class-window";
        /** 目标不在 ServerLevel 中，无法重建容器。 */
        public static final String BLOCKED_NO_SERVER_LEVEL = "no-server-level";
        /** 限频判据拿不到玩家（归属缺失）。 */
        public static final String BLOCKED_NO_PLAYER = "no-player";
        /** 处置计划为空（enqueueForEntity 返回 <= 0）。 */
        public static final String BLOCKED_PLAN_EMPTY = "plan-empty";

        /** 全部 blockedBy 条件 id 的固定顺序（测试/诊断遍历用，避免两边各写一份）。 */
        public static final List<String> BLOCKED_IDS = List.of(
                BLOCKED_SWITCHES_OFF,
                BLOCKED_NO_PERMISSION,
                BLOCKED_NOT_SNEAKING,
                BLOCKED_PLAYER_TARGET,
                BLOCKED_PROTECTED_ENTITY,
                BLOCKED_PLATFORM_CLASS,
                BLOCKED_SELF_CLASS,
                BLOCKED_UNKNOWN_CLASS,
                BLOCKED_STALE_TARGET,
                BLOCKED_SESSION_CAP,
                BLOCKED_CLASS_WINDOW,
                BLOCKED_NO_SERVER_LEVEL,
                BLOCKED_NO_PLAYER,
                BLOCKED_PLAN_EMPTY);

        private Danger() {
        }

        /** 是不是危险区里的三项之一。 */
        public static boolean isDangerous(String id) {
            return id != null && IDS.contains(id);
        }

        /** 当前配置的最低权限等级（每次调用都读属性，方便自检脚本临时覆盖）。 */
        public static int opLevel() {
            return opLevel(System.getProperty(PROP_OP_LEVEL));
        }

        /** 解析权限配置：缺省/非法回落 2，钳到 0..4（0 = 任意玩家）。 */
        public static int opLevel(String raw) {
            if (raw == null || raw.isBlank()) {
                return DEFAULT_OP_LEVEL;
            }
            try {
                int parsed = Integer.parseInt(raw.trim());
                return Math.max(0, Math.min(4, parsed));
            } catch (NumberFormatException ignored) {
                return DEFAULT_OP_LEVEL;
            }
        }

        /** 玩家权限等级是否够改/用危险项。 */
        public static boolean permitted(int playerOpLevel) {
            return permitted(opLevel(), playerOpLevel);
        }

        /**
         * 权限矩阵：{@code required <= 0} 表示任何玩家都行（私服模式）；
         * 否则要求玩家权限等级 ≥ 要求值。
         */
        public static boolean permitted(int required, int playerOpLevel) {
            if (required <= 0) {
                return true;
            }
            return playerOpLevel >= required;
        }

        /** 处置目标范围（{@code class} / {@code jar}）。 */
        public static String scope() {
            String raw = System.getProperty(PROP_SCOPE);
            if (raw == null || raw.isBlank()) {
                return SCOPE_CLASS;
            }
            String value = raw.trim().toLowerCase(Locale.ROOT);
            return SCOPE_JAR.equals(value) ? SCOPE_JAR : SCOPE_CLASS;
        }

        /** 每会话每玩家上限：缺省 3，钳到 0..100（0 = 一次性都不许，用于"只留闸门"的保守配置）。 */
        public static int maxPerSession() {
            return maxPerSession(System.getProperty(PROP_MAX_PER_SESSION));
        }

        /** 解析每会话上限：缺省/非法回落 3，钳到 0..100。 */
        public static int maxPerSession(String raw) {
            if (raw == null || raw.isBlank()) {
                return DEFAULT_MAX_PER_SESSION;
            }
            try {
                int parsed = Integer.parseInt(raw.trim());
                return Math.max(0, Math.min(100, parsed));
            } catch (NumberFormatException ignored) {
                return DEFAULT_MAX_PER_SESSION;
            }
        }

        /**
         * 目标筛选：返回 {@code null} 表示可处置；否则返回跳过理由，调用方记
         * {@code dispatch.auto.skip reason=<理由>}。
         *
         * <p>排除面（顺序即优先级）：玩家 → 我方受保护实体 → 平台类 → 我方类。
         */
        public static String skipReason(String className, boolean player, boolean protectedEntity) {
            if (player) {
                return "player";
            }
            if (className == null || className.isBlank()) {
                return "unknown-class";
            }
            if (protectedEntity) {
                return "protected-entity";
            }
            if (isPlatformClass(className)) {
                return "platform-class";
            }
            if (isSelfClass(className)) {
                return "self-class";
            }
            return null;
        }

        /** 潜行门：危险处置只认潜行攻击（防误触）。 */
        public static boolean mustSneak(boolean sneaking) {
            return sneaking;
        }

        /**
         * 条件链第一段的<b>单一事实来源</b>：按「开关 → 权限 → 潜行 → 目标筛选」的顺序，
         * 返回第一个挡住本次处置的条件 id；全部通过返回 {@code null}。
         *
         * <p>纯函数、无 Minecraft 依赖，{@code Batch4DispatchBlockedByTest} 可离线把所有条件逐一断言。
         * 条件 id 由本类的 {@code BLOCKED_*} 常量声明；调用方只拼接日志，不自己另写一套判断。
         *
         * @param switchesEnabled {@code attack_dispatch_hollow || attack_dispatch_swapcontainer}
         * @param actualOp        服务端实际权限等级
         * @param sneaking        本次是否潜行攻击
         * @param skipReason      {@link #skipReason} 的结果；{@code null} 表示目标筛选通过
         */
        public static String blockedBy(boolean switchesEnabled, int actualOp,
                                       boolean sneaking, String skipReason) {
            if (!switchesEnabled) {
                return BLOCKED_SWITCHES_OFF;
            }
            if (!permitted(actualOp)) {
                return BLOCKED_NO_PERMISSION;
            }
            if (!mustSneak(sneaking)) {
                return BLOCKED_NOT_SNEAKING;
            }
            return blockedByTarget(skipReason);
        }

        /**
         * 目标筛选理由（{@link #skipReason} 的原始值）→ blockedBy 条件 id。
         *
         * <p>原始 {@code "player"} 映射为对外可读的 {@code player-target}；其余理由本身就是条件 id。
         * 放行（{@code null}）返回 {@code null}。
         */
        public static String blockedByTarget(String skipReason) {
            if (skipReason == null) {
                return null;
            }
            return switch (skipReason) {
                case "player" -> BLOCKED_PLAYER_TARGET;
                case "protected-entity" -> BLOCKED_PROTECTED_ENTITY;
                case "platform-class" -> BLOCKED_PLATFORM_CLASS;
                case "self-class" -> BLOCKED_SELF_CLASS;
                case "unknown-class" -> BLOCKED_UNKNOWN_CLASS;
                default -> skipReason;
            };
        }

        /**
         * 限频/归属拒绝理由（{@link Budget#rejectReason} 的返回值）→ blockedBy 条件 id。
         * 放行使用 {@code null}。
         */
        public static String blockedByRejectReason(String rejectReason) {
            if (rejectReason == null) {
                return null;
            }
            return switch (rejectReason) {
                case "session-cap" -> BLOCKED_SESSION_CAP;
                case "class-window" -> BLOCKED_CLASS_WINDOW;
                case "no-player" -> BLOCKED_NO_PLAYER;
                default -> rejectReason;
            };
        }

        /** 最近命中记录是否与本次目标不一致 → {@code stale-target}；一致返回 {@code null}。 */
        public static String blockedByStaleTarget(boolean stale) {
            return stale ? BLOCKED_STALE_TARGET : null;
        }

        /** 目标维度是否有 ServerLevel → 没有则 {@code no-server-level}。 */
        public static String blockedByServerLevel(boolean hasServerLevel) {
            return hasServerLevel ? null : BLOCKED_NO_SERVER_LEVEL;
        }

        /** 入队结果 → {@code plan-empty}（job <= 0）或放行（{@code null}）。 */
        public static String blockedByPlan(int job) {
            return job > 0 ? null : BLOCKED_PLAN_EMPTY;
        }

        /**
         * 危险处置的限频器（会话级 + 同类 30s），纯静态、无 Minecraft 依赖。
         *
         * <p>两道闸门各自独立：{@code rejectReason} 只判断、不改状态；{@code commit} 在真正入队后才记账。
         * 这样"计划为空/被拒"的一次尝试不会白吃掉一次配额。
         */
        public static final class Budget {

            private static final Map<String, Long> LAST_AT = new ConcurrentHashMap<>();
            private static final Map<UUID, Integer> USED = new ConcurrentHashMap<>();

            private Budget() {
            }

            /** 被拒理由：{@code session-cap} / {@code class-window} / {@code no-player}；可放行返回 {@code null}。 */
            public static String rejectReason(UUID player, String key, long nowMillis, int maxPerSession) {
                if (player == null) {
                    return "no-player";
                }
                int used = USED.getOrDefault(player, 0);
                if (maxPerSession >= 0 && used >= maxPerSession) {
                    return "session-cap";
                }
                Long last = LAST_AT.get(bucket(player, key));
                if (last != null && nowMillis - last < CLASS_WINDOW_MS) {
                    return "class-window";
                }
                return null;
            }

            /** 记账（只在真正入队/执行后调用）。 */
            public static void commit(UUID player, String key, long nowMillis) {
                if (player == null) {
                    return;
                }
                USED.merge(player, 1, Integer::sum);
                LAST_AT.put(bucket(player, key), nowMillis);
            }

            /** 判断 + 记账一步到位；被拒返回 false。 */
            public static boolean tryAcquire(UUID player, String key, long nowMillis, int maxPerSession) {
                if (rejectReason(player, key, nowMillis, maxPerSession) != null) {
                    return false;
                }
                commit(player, key, nowMillis);
                return true;
            }

            /** 该玩家本会话已用次数。 */
            public static int used(UUID player) {
                return player == null ? 0 : USED.getOrDefault(player, 0);
            }

            /** 玩家退服/停机清理。 */
            public static void forget(UUID player) {
                if (player == null) {
                    return;
                }
                USED.remove(player);
                LAST_AT.keySet().removeIf(k -> k.startsWith(player + "|"));
            }

            /** 全量清理（停机）。 */
            public static void clearAll() {
                USED.clear();
                LAST_AT.clear();
            }

            private static String bucket(UUID player, String key) {
                return player + "|" + (key == null ? "" : key);
            }
        }

        /**
         * 按像素宽度折行（纯函数）：每个字符的宽度由调用方给出（面板传真实字体度量，测试传固定值）。
         *
         * <p>不按单词折行——危险区文案是中文，按字符折行才能保证"任何一行都不超过给定宽度"。
         * 单个字符本身就超宽时独占一行（宁可溢出 1 个字符，也不把字符丢掉）。
         *
         * <p>面板与 {@code tools/MechanicDangerousTest} 用的是<b>同一个</b>函数，所以
         * "320px 不溢出"是断言出来的，不是肉眼估的。
         */
        public static List<String> fitLines(String text, int maxWidth,
                                            java.util.function.ToIntFunction<Character> glyphWidth) {
            List<String> lines = new ArrayList<>();
            if (text == null || text.isEmpty()) {
                lines.add("");
                return lines;
            }
            if (maxWidth <= 0 || glyphWidth == null) {
                lines.add(text);
                return lines;
            }
            StringBuilder line = new StringBuilder();
            int width = 0;
            for (int i = 0; i < text.length(); i++) {
                char c = text.charAt(i);
                if (c == '\n') {
                    lines.add(line.toString());
                    line.setLength(0);
                    width = 0;
                    continue;
                }
                int charWidth = Math.max(0, glyphWidth.applyAsInt(c));
                if (line.length() > 0 && width + charWidth > maxWidth) {
                    lines.add(line.toString());
                    line.setLength(0);
                    width = 0;
                }
                line.append(c);
                width += charWidth;
            }
            lines.add(line.toString());
            return lines;
        }
    }
}
