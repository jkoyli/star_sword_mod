package cn.autoforged.star_sword_mod_1785589476.helper;

import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <b>L0 行为探针的策略层</b>：探测计划 + 判据 + 限频/预算规则，<b>纯 JDK，可离线断言</b>。
 *
 * <h2>为什么 L0 是"行为探针"而不是"字节锚点扫描"（2026-12-12 修订）</h2>
 * <ol>
 *   <li><b>回答对的问题</b>：L0 要回答的是"这个共享契约的语义是不是被替换了"，行为探针直接测这一点；
 *       字节锚点只能回答"某个指令序列还在不在"，对"锚点保留 + 行为改变"（例如在常量池保留常量、
 *       把方法体改成读另一个字段）天然漏判。</li>
 *   <li><b>成本</b>：字节锚点要在 native 或 Java 侧解析 {@code Code} 属性、匹配常量池，且依赖混淆名；
 *       行为探针全部走已加载的 Java API，成本是"调一次方法 + 读一次字段"。</li>
 *   <li><b>可离线验证</b>：本类的判据是纯函数（{@code tools/ContractProbeTest.java} 覆盖正常/被替换/
 *       读不到/沙箱清理四类分支），锚点扫描无法在纯 JDK 下断言。</li>
 * </ol>
 * 字节级取证因此降级为"判定可疑时才做"（见 {@link ContractProbeDump}），且只作人工分析材料。
 *
 * <h2>本类与执行器 {@link ContractProbe} 的分工</h2>
 * <ul>
 *   <li><b>本类</b>：白名单每一行对应的探测项（{@link Item}）、每项的副作用等级、判据
 *       （{@link #judgeHealthRoundTrip} 等）、频率/预算、取证限频、沙箱标记名。
 *       <b>不 import 任何 Minecraft 类型</b>，因此可以被 {@code javac} 单独编译并离线测试。</li>
 *   <li><b>执行器</b>：真正创建/清理沙箱实体、调用目标方法、读写 {@code logs/contract-dump/}。
 *       它只把"观测到的数字/布尔"交给本类判定，自己不做判断。</li>
 * </ul>
 *
 * <h2>副作用边界（硬约束，编码进 {@link Kind}/{@link SideEffect}）</h2>
 * <ul>
 *   <li>写探针（{@link Kind#HEALTH_ROUNDTRIP}、{@link Kind#HEALTH_WRITE}、{@link Kind#HURT_EFFECT}、
 *       {@link Kind#REMOVAL_STORAGE}）<b>只允许落在沙箱实体上</b>；</li>
 *   <li>玩家/名册的项一律 {@link SideEffect#NONE}（只读）；</li>
 *   <li>世界结构项必须"加入 → 查询 → 摘除"在<b>同一 tick</b> 内完成，且实体可丢弃。</li>
 * </ul>
 * 判据不允许为了测试去杀玩家、写玩家字段、改别人的类。
 */
public final class ContractProbePolicy {

    private ContractProbePolicy() {
    }

    // ===================== 探测计划 =====================

    /** 一项探针的探测方式。 */
    public enum Kind {
        /** 直写已知 X（经字段），再调 {@code getHealth()} 读回；不等即替换。 */
        HEALTH_ROUNDTRIP,
        /** 直写已知基线，再调 {@code setHealth(Y)}，检查字段是否真的变成 Y。 */
        HEALTH_WRITE,
        /** 对沙箱目标造成 1 点非致死伤害，检查真实血量下降与返回值。 */
        HURT_EFFECT,
        /** 真实血量与 {@code isDeadOrDying()/isAlive()} 是否自洽。 */
        DEATH_READ,
        /** 死亡字段是否可读（{@code die} 只做只读可达性，绝不真实击杀）。 */
        DEATH_FIELDS,
        /** 调 {@code remove/setRemoved} 后 {@code removalReason} 是否真的被写入。 */
        REMOVAL_STORAGE,
        /** 实体表/查询表/区块层是否都生效（加入 → 查询 → 摘除）。 */
        STRUCTURE,
        /** 玩家只读自洽（不做写探针）。 */
        PLAYER_READONLY,
        /** 在线名册 vs 存在性权威表是否自洽（不真的移除）。 */
        ROSTER_READONLY,
        /** 该项由既有 L1 机制覆盖，L0 只列出、不重复造。 */
        DELEGATED
    }

    /** 一项探针的最大副作用。 */
    public enum SideEffect {
        /** 只读：不改任何状态。 */
        NONE,
        /** 只改一个不加入世界的临时实体。 */
        IN_MEMORY_ENTITY,
        /** 必须短暂加入世界再摘除的临时实体（同 tick 清理）。 */
        TEMP_WORLD_ENTITY
    }

    /** 一次判定的结论。 */
    public enum Judgement {
        /** 语义正常。 */
        OK,
        /** 语义被替换（或与权威事实矛盾）。 */
        SEMANTIC_REPLACED,
        /** 读不到（映射漂移 / 反射失败 / 数据项未就绪）：<b>不当成替换</b>。 */
        UNREADABLE,
        /** 按设计只报不判（例如 {@code die}：不做真实击杀）。 */
        DEFERRED,
        /** 本环境没有该入口（例如 1.20.1 的 {@code ServerLevel.removeEntity}）。 */
        NOT_APPLICABLE
    }

    /**
     * 一项探针。
     *
     * @param id         日志/状态里的稳定名字（如 {@code getHealth}、{@code playerList.remove}）
     * @param owner      白名单里的原版类（人类可读，不参与反射）
     * @param member     成员名（人类可读）
     * @param kind       探测方式
     * @param sideEffect 最大副作用
     * @param enabled    是否默认启用（{@code false} = 只在计划表里出现，留给后续会话）
     */
    public record Item(String id, String owner, String member, Kind kind,
                       SideEffect sideEffect, boolean enabled) {
    }

    private static final List<Item> PLAN = List.of(
            new Item("getHealth", "LivingEntity", "getHealth", Kind.HEALTH_ROUNDTRIP,
                    SideEffect.IN_MEMORY_ENTITY, true),
            new Item("setHealth", "LivingEntity", "setHealth", Kind.HEALTH_WRITE,
                    SideEffect.IN_MEMORY_ENTITY, true),
            new Item("hurt", "LivingEntity", "hurt", Kind.HURT_EFFECT,
                    SideEffect.IN_MEMORY_ENTITY, true),
            new Item("actuallyHurt", "LivingEntity", "actuallyHurt", Kind.DELEGATED,
                    SideEffect.IN_MEMORY_ENTITY, true),
            new Item("die", "LivingEntity", "die", Kind.DEATH_FIELDS,
                    SideEffect.IN_MEMORY_ENTITY, true),
            new Item("isDeadOrDying", "LivingEntity", "isDeadOrDying", Kind.DEATH_READ,
                    SideEffect.IN_MEMORY_ENTITY, true),
            new Item("isAlive", "Entity", "isAlive", Kind.DEATH_READ,
                    SideEffect.IN_MEMORY_ENTITY, true),
            new Item("remove", "Entity", "remove", Kind.REMOVAL_STORAGE,
                    SideEffect.TEMP_WORLD_ENTITY, true),
            new Item("setRemoved", "Entity", "setRemoved", Kind.REMOVAL_STORAGE,
                    SideEffect.TEMP_WORLD_ENTITY, true),
            new Item("isRemoved", "Entity", "isRemoved", Kind.REMOVAL_STORAGE,
                    SideEffect.TEMP_WORLD_ENTITY, true),
            new Item("discard", "Entity", "discard", Kind.REMOVAL_STORAGE,
                    SideEffect.TEMP_WORLD_ENTITY, true),
            new Item("player.deathRead", "Player/ServerPlayer", "isDeadOrDying/isAlive",
                    Kind.PLAYER_READONLY, SideEffect.NONE, true),
            new Item("player.hurt", "Player/ServerPlayer", "hurt", Kind.DELEGATED,
                    SideEffect.NONE, true),
            new Item("player.die", "Player/ServerPlayer", "die", Kind.DELEGATED,
                    SideEffect.NONE, true),
            new Item("player.tick", "Player/ServerPlayer", "tick", Kind.DELEGATED,
                    SideEffect.NONE, true),
            new Item("playerList.remove", "PlayerList", "remove", Kind.ROSTER_READONLY,
                    SideEffect.NONE, true),
            new Item("playerList.removePlayer", "PlayerList", "removePlayer", Kind.ROSTER_READONLY,
                    SideEffect.NONE, true),
            new Item("level.addFreshEntity", "ServerLevel/Level", "addFreshEntity",
                    Kind.STRUCTURE, SideEffect.TEMP_WORLD_ENTITY, true),
            new Item("level.removeEntity", "ServerLevel/Level", "removeEntity",
                    Kind.STRUCTURE, SideEffect.TEMP_WORLD_ENTITY, true),
            new Item("sectionManager.register", "PersistentEntitySectionManager", "register/remove",
                    Kind.STRUCTURE, SideEffect.TEMP_WORLD_ENTITY, true),
            new Item("entityLookup", "EntityLookup", "byId/byUuid", Kind.STRUCTURE,
                    SideEffect.TEMP_WORLD_ENTITY, true)
    );

    private static final Map<String, Item> BY_ID;

    static {
        Map<String, Item> byId = new LinkedHashMap<>();
        for (Item item : PLAN) {
            byId.put(item.id(), item);
        }
        BY_ID = Collections.unmodifiableMap(byId);
    }

    /** 白名单 → 探测项（稳定顺序）。 */
    public static List<Item> plan() {
        return PLAN;
    }

    /** 按 id 查一项；不存在返回 {@code null}。 */
    public static Item item(String id) {
        return BY_ID.get(id);
    }

    /** 默认启用的项。 */
    public static List<Item> enabledPlan() {
        List<Item> out = new ArrayList<>();
        for (Item item : PLAN) {
            if (item.enabled()) {
                out.add(item);
            }
        }
        return out;
    }

    /** 该项是否会写游戏状态（健康/伤害/移除）。 */
    public static boolean writesGameState(Item item) {
        Kind kind = item.kind();
        return kind == Kind.HEALTH_ROUNDTRIP || kind == Kind.HEALTH_WRITE
                || kind == Kind.HURT_EFFECT || kind == Kind.REMOVAL_STORAGE
                || kind == Kind.STRUCTURE;
    }

    /** 该项是否会作用到玩家。写探针<b>绝不允许</b>命中玩家（硬约束）。 */
    public static boolean touchesPlayer(Item item) {
        String owner = item.owner();
        return owner.startsWith("Player") || owner.startsWith("ServerPlayer");
    }

    /** 该项是否必须创建可丢弃实体。 */
    public static boolean requiresSandbox(Item item) {
        return item.sideEffect() == SideEffect.IN_MEMORY_ENTITY
                || item.sideEffect() == SideEffect.TEMP_WORLD_ENTITY;
    }

    // ===================== 判据 =====================

    /** 浮点比较容差（与 {@code RawState} 同一量级）。 */
    public static final float EPSILON = 1.0E-4F;

    /**
     * {@code getHealth} 往返：字段写 X → 方法读回 X？
     *
     * @param rawWritten  字段写入是否成功
     * @param read        方法返回值；{@code NaN} = 读不到
     * @param expected    写入的已知值 X
     */
    public static Judgement judgeHealthRoundTrip(boolean rawWritten, float read, float expected) {
        if (!rawWritten) {
            return Judgement.UNREADABLE;
        }
        if (Float.isNaN(read) || Float.isInfinite(read)) {
            return Judgement.UNREADABLE;
        }
        return Math.abs(read - expected) <= EPSILON ? Judgement.OK : Judgement.SEMANTIC_REPLACED;
    }

    /**
     * {@code setHealth(Y)} 是否真的写进字段。
     *
     * @param rawSeeded   基线是否成功写进字段
     * @param rawAfter    调用 {@code setHealth} 后字段里的值；{@code NaN} = 读不到
     * @param expected    期望值 Y
     */
    public static Judgement judgeHealthWrite(boolean rawSeeded, float rawAfter, float expected) {
        if (!rawSeeded) {
            return Judgement.UNREADABLE;
        }
        if (Float.isNaN(rawAfter) || Float.isInfinite(rawAfter)) {
            return Judgement.UNREADABLE;
        }
        return Math.abs(rawAfter - expected) <= EPSILON
                ? Judgement.OK : Judgement.SEMANTIC_REPLACED;
    }

    /**
     * {@code hurt} 结果：返回值与真实血量下降是否一致。
     *
     * <p>两类替换都会被抓住：
     * <ul>
     *   <li>返回值 {@code true} 但血量没降（方法体只返回 true）；</li>
     *   <li>返回值 {@code false} 且血量没降（无条件 cancel —— 对手最常见的"取消伤害"形态）。</li>
     * </ul>
     *
     * @param beforeSeeded 伤害前的真实血量是否读得到
     * @param before       伤害前真实血量
     * @param returned     {@code hurt} 的返回值
     * @param after        伤害后真实血量；{@code NaN} = 读不到
     */
    public static Judgement judgeHurt(boolean beforeSeeded, float before, boolean returned,
                                      float after) {
        if (!beforeSeeded || Float.isNaN(before) || Float.isInfinite(before) || before <= 0.0F) {
            return Judgement.UNREADABLE;
        }
        if (Float.isNaN(after) || Float.isInfinite(after)) {
            return Judgement.UNREADABLE;
        }
        boolean dropped = after < before - EPSILON;
        if (returned && dropped) {
            return Judgement.OK;
        }
        return Judgement.SEMANTIC_REPLACED;
    }

    /**
     * {@code isDeadOrDying()} 与真实血量是否自洽。
     *
     * @param deadOrDying 方法返回值
     * @param realHealth  字段直读的真实血量；{@code NaN} = 读不到
     */
    public static Judgement judgeDeathRead(boolean deadOrDying, float realHealth) {
        if (Float.isNaN(realHealth) || Float.isInfinite(realHealth)) {
            return Judgement.UNREADABLE;
        }
        boolean shouldBeDead = realHealth <= 0.0F;
        return shouldBeDead == deadOrDying ? Judgement.OK : Judgement.SEMANTIC_REPLACED;
    }

    /** {@code isAlive()} 与真实血量是否自洽（存活时不该报"已移除/已死"）。 */
    public static Judgement judgeAlive(boolean alive, float realHealth) {
        if (Float.isNaN(realHealth) || Float.isInfinite(realHealth)) {
            return Judgement.UNREADABLE;
        }
        if (realHealth > 0.0F) {
            return alive ? Judgement.OK : Judgement.SEMANTIC_REPLACED;
        }
        return Judgement.OK;
    }

    /**
     * {@code die}：只检查死亡字段是否可读，<b>不做真实击杀</b>，因此结论永远是
     * {@link Judgement#DEFERRED}（只报不判）或 {@link Judgement#UNREADABLE}。
     */
    public static Judgement judgeDeathFields(boolean fieldsReadable) {
        return fieldsReadable ? Judgement.DEFERRED : Judgement.UNREADABLE;
    }

    /**
     * {@code remove/setRemoved} 后 {@code removalReason} 是否真的被写入。
     *
     * @param reasonReadable 字段是否读得到（{@code false} = 映射漂移，不能判）
     * @param reasonPresent  {@code removalReason != null}
     */
    public static Judgement judgeRemovalStorage(boolean reasonReadable, boolean reasonPresent) {
        if (!reasonReadable) {
            return Judgement.UNREADABLE;
        }
        return reasonPresent ? Judgement.OK : Judgement.SEMANTIC_REPLACED;
    }

    /**
     * 实体结构三层（查询表 / 区块 section）是否生效。
     *
     * @param inLookup      {@code EntityLookup.byId/byUuid} 身份包含；{@code null} = 读不到
     * @param inSection     区块 section 身份包含；{@code null} = 未采/读不到
     * @param expectPresent {@code true} = 刚加入，期望在；{@code false} = 刚摘除，期望不在
     */
    public static Judgement judgeStructure(Boolean inLookup, Boolean inSection,
                                           boolean expectPresent) {
        if (inLookup == null) {
            return Judgement.UNREADABLE;
        }
        if (expectPresent) {
            if (!inLookup) {
                return Judgement.SEMANTIC_REPLACED;
            }
            if (Boolean.FALSE.equals(inSection)) {
                return Judgement.SEMANTIC_REPLACED;
            }
            return Judgement.OK;
        }
        return inLookup ? Judgement.SEMANTIC_REPLACED : Judgement.OK;
    }

    /**
     * 只看区块 section 一层（注册侧用）：加入后应在，摘除后应不在。
     *
     * <p>摘除侧的 section 校验刻意不用它：原版摘除后 section 的清理与查询表不是同一时刻，
     * 用它判"摘除"会把异步清理误报成替换。摘除侧一律只看 {@code EntityLookup}。
     */
    public static Judgement judgeSection(Boolean inSection, boolean expectPresent) {
        if (inSection == null) {
            return Judgement.UNREADABLE;
        }
        if (expectPresent) {
            return inSection ? Judgement.OK : Judgement.SEMANTIC_REPLACED;
        }
        return inSection ? Judgement.SEMANTIC_REPLACED : Judgement.OK;
    }

    /**
     * 玩家只读自洽：真实血量 &gt; 0 时，不得同时报"已死"或"不存活"。
     *
     * <p>刻意<b>不</b>判"真实血量 &lt;= 0 却没死"：受保护玩家的死亡判定本来就被
     * {@code HealthJudgement} 接管（那正是设计目标），判它会天天误报。
     */
    public static Judgement judgePlayerReadonly(float realHealth, boolean deadOrDying,
                                                boolean alive) {
        if (Float.isNaN(realHealth) || Float.isInfinite(realHealth)) {
            return Judgement.UNREADABLE;
        }
        if (realHealth <= 0.0F) {
            return Judgement.OK;
        }
        if (deadOrDying || !alive) {
            return Judgement.SEMANTIC_REPLACED;
        }
        return Judgement.OK;
    }

    /**
     * 名册自洽：权威表认为"应该存在"的玩家，必须仍能在 {@code PlayerList} 里按 UUID 找到。
     *
     * @param expected 存在性权威表认为它应该在（{@code false} = 已合法离场，不判）
     * @param present  {@code PlayerList.getPlayer(uuid) != null}
     */
    public static Judgement judgeRoster(boolean expected, boolean present) {
        if (!expected) {
            return Judgement.OK;
        }
        return present ? Judgement.OK : Judgement.SEMANTIC_REPLACED;
    }

    /** 合并多项结论：最严重的那个赢（替换 &gt; 读不到 &gt; 只报不判 &gt; 不可用 &gt; 正常）。 */
    public static Judgement combine(List<Judgement> judgements) {
        if (judgements == null || judgements.isEmpty()) {
            return Judgement.OK;
        }
        Judgement worst = Judgement.OK;
        for (Judgement judgement : judgements) {
            if (judgement == null) {
                continue;
            }
            if (severity(judgement) > severity(worst)) {
                worst = judgement;
            }
        }
        return worst;
    }

    private static int severity(Judgement judgement) {
        return switch (judgement) {
            case OK -> 0;
            case NOT_APPLICABLE -> 1;
            case DEFERRED -> 2;
            case UNREADABLE -> 3;
            case SEMANTIC_REPLACED -> 4;
        };
    }

    /** 状态行用：异常项列表 → {@code getHealth,hurt}；空列表返回空串。 */
    public static String describeAbnormal(List<String> abnormalIds) {
        if (abnormalIds == null || abnormalIds.isEmpty()) {
            return "";
        }
        Set<String> unique = new LinkedHashSet<>(abnormalIds);
        return String.join(",", unique);
    }

    /** 异常项是否构成"语义被替换"级别的失败（用于 {@code SEMANTIC_REPLACED} 上报）。 */
    public static boolean hasReplacement(List<Judgement> judgements) {
        return combine(judgements) == Judgement.SEMANTIC_REPLACED;
    }

    // ===================== 频率 / 预算 / 取证限频 =====================

    /** 默认探针周期：60s（低频，服务端 tick 预算敏感）。 */
    public static final long DEFAULT_INTERVAL_MILLIS = 60_000L;

    /** 最小周期：不要让探针变成每 tick 一次的常驻负载。 */
    public static final long MIN_INTERVAL_MILLIS = 10_000L;

    /** 最大周期：再慢就失去"及时发现"的意义。 */
    public static final long MAX_INTERVAL_MILLIS = 3_600_000L;

    /** 单轮总耗时超过这个值就打 WARN 并降频（任务硬约束：20ms）。 */
    public static final long SLOW_ROUND_MILLIS = 20L;

    /** 每项取证的最小间隔：1 小时（避免可疑项刷盘）。 */
    public static final long DUMP_INTERVAL_MILLIS = 3_600_000L;

    /**
     * 解析 {@code contractprobe=<ms>}：{@code 0} = 关闭；空/非法 = 默认；其余夹到
     * [{@value #MIN_INTERVAL_MILLIS}, {@value #MAX_INTERVAL_MILLIS}]。
     */
    public static long parseIntervalMillis(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_INTERVAL_MILLIS;
        }
        long parsed;
        try {
            parsed = Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return DEFAULT_INTERVAL_MILLIS;
        }
        if (parsed <= 0L) {
            return 0L;
        }
        return Math.max(MIN_INTERVAL_MILLIS, Math.min(parsed, MAX_INTERVAL_MILLIS));
    }

    /** 解析后的周期是否表示"关闭"。 */
    public static boolean disabled(long intervalMillis) {
        return intervalMillis <= 0L;
    }

    /**
     * 下一轮周期：单轮耗时超过 {@value #SLOW_ROUND_MILLIS}ms 时倍增（最多 8 倍配置值），
     * 否则回到配置值。可离线断言，服务端 tick 预算的降频语义只有这一份实现。
     *
     * @param configured  配置周期（已夹取；{@code <= 0} 视为关闭，返回 0）
     * @param elapsedMs   本轮总耗时
     * @param currentMs   当前实际周期（上一轮算出的值；{@code <= 0} = 还没算过）
     */
    public static long nextIntervalMillis(long configured, long elapsedMs, long currentMs) {
        if (configured <= 0L) {
            return 0L;
        }
        long base = Math.max(MIN_INTERVAL_MILLIS, Math.min(configured, MAX_INTERVAL_MILLIS));
        if (elapsedMs <= SLOW_ROUND_MILLIS) {
            return base;
        }
        long current = currentMs <= 0L ? base : Math.max(base, currentMs);
        long doubled = Math.min(current * 2L, Math.max(base, base * 8L));
        return Math.min(doubled, MAX_INTERVAL_MILLIS);
    }

    /** 该项的取证是否到期（每项每小时最多一次）。{@code lastDumpAtMs <= 0} = 从未取证。 */
    public static boolean dumpDue(long nowMs, long lastDumpAtMs) {
        return lastDumpAtMs <= 0L || nowMs - lastDumpAtMs >= DUMP_INTERVAL_MILLIS;
    }

    /** 取证标记文件名：{@code contract-dump-<yyyyMMdd-HHmmss>-<item>.tsv}（不含目录）。 */
    public static String dumpMarkerName(long epochMillis, String item, ZoneId zone) {
        String safeItem = sanitizeId(item);
        DateTimeFormatter format = DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss");
        String stamp = format.format(Instant.ofEpochMilli(epochMillis)
                .atZone(zone == null ? ZoneId.systemDefault() : zone));
        return "contract-dump-" + stamp + "-" + safeItem + ".tsv";
    }

    /** 索引行（TAB 分隔）：{@code ts<TAB>item<TAB>class<TAB>method<TAB>dir<TAB>ok<TAB>reason}。 */
    public static String dumpIndexLine(long epochMillis, String item, String className,
                                       String method, String dir, boolean ok, String reason) {
        return epochMillis + "\t" + sanitizeId(item) + "\t" + nullToEmpty(className) + "\t"
                + nullToEmpty(method) + "\t" + nullToEmpty(dir) + "\t" + (ok ? "1" : "0") + "\t"
                + nullToEmpty(reason);
    }

    private static String nullToEmpty(String value) {
        return value == null ? "" : value;
    }

    /** id 只用于文件名/TSV，绝不允许分隔符或路径穿越。 */
    private static String sanitizeId(String id) {
        if (id == null || id.isBlank()) {
            return "unknown";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < id.length() && sb.length() < 48; i++) {
            char c = id.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')
                    || (c >= '0' && c <= '9') || c == '.' || c == '_' || c == '-';
            sb.append(ok ? c : '_');
        }
        return sb.length() == 0 ? "unknown" : sb.toString();
    }

    // ===================== 沙箱清理 =====================

    /** 沙箱实体的清理结论。 */
    public enum Cleanup {
        /** 本轮没有创建沙箱。 */
        NOT_CREATED,
        /** 创建了且确认已从世界/引用中消失。 */
        CLEANED,
        /** 清理后仍能在世界里查到：必须告警（残留会污染后续场景）。 */
        RESIDUAL,
        /** 创建了但连清理都没来得及尝试（异常路径）。 */
        UNKNOWN
    }

    /**
     * 沙箱清理判据。
     *
     * <p>教训来自 {@code ss_verify}：残留实体会污染后续场景（多出来的实体被当成目标/被计数），
     * 而且下一轮探针会在"上一轮残留"上继续写，故障无法复现。因此清理必须<b>同 tick 完成</b>，
     * 并且"清理调用没抛异常"不等于"真的没了"——要再查一次。
     *
     * @param created          本轮是否创建过沙箱
     * @param cleanupAttempted 是否真的执行过摘除
     * @param stillPresent     摘除后再查一次是否仍存在（{@code null} = 查不到，按"不确定"）
     */
    public static Cleanup sandboxCleanup(boolean created, boolean cleanupAttempted,
                                         Boolean stillPresent) {
        if (!created) {
            return Cleanup.NOT_CREATED;
        }
        if (!cleanupAttempted) {
            return Cleanup.UNKNOWN;
        }
        if (stillPresent == null) {
            return Cleanup.UNKNOWN;
        }
        return stillPresent ? Cleanup.RESIDUAL : Cleanup.CLEANED;
    }

    /** 沙箱日志行（{@code contract.probe.sandbox} 是清理脚本识别的稳定前缀）。 */
    public static String sandboxLogLine(String phase, String tag, int entityId, Cleanup cleanup) {
        return "contract.probe.sandbox phase=" + phase
                + " tag=" + sanitizeId(tag)
                + " id=" + entityId
                + " cleanup=" + cleanup;
    }

    /** 沙箱实体的自定义名（异常残留时，清理脚本可用 {@code /kill @e[name=...]} 识别）。 */
    public static final String SANDBOX_NAME = "[contract-probe]";

    /** 沙箱实体是否允许加入世界（只有世界结构项需要）。 */
    public static boolean needsWorld(Item item) {
        return item.sideEffect() == SideEffect.TEMP_WORLD_ENTITY;
    }

    // ===================== 分帧（任务 0：L0 单 tick 预算） =====================

    /**
     * 单 tick 探针预算的默认值（毫秒）。
     *
     * <p>背景（真机 ⑦）：首轮 166–196ms 全部落在<b>一个</b> tick 上，导致一次可见卡顿。
     * 分帧后每 tick 只做"预算内的小步"，一轮完整扫描的<b>语义周期</b>仍是
     * {@link #DEFAULT_INTERVAL_MILLIS}（60s）——分帧只改变"一轮占几个 tick"，
     * 不改变"多久跑一轮"。
     */
    public static final long DEFAULT_BUDGET_MILLIS = 5L;

    /** 预算下限（1ms：再小就只剩调度开销）。 */
    public static final long MIN_BUDGET_MILLIS = 1L;

    /** 预算上限（50ms：超过它就等于没有分帧，必须显式承认）。 */
    public static final long MAX_BUDGET_MILLIS = 50L;

    /**
     * 解析 {@code contractprobe.budget=<ms>}：空/非法 = 默认 5ms；
     * {@code <=0} 也按默认处理（0 会让状态机永远无法推进，不是一个有意义的配置）；
     * 其余夹到 [{@link #MIN_BUDGET_MILLIS}, {@link #MAX_BUDGET_MILLIS}]。
     */
    public static long parseBudgetMillis(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_BUDGET_MILLIS;
        }
        long parsed;
        try {
            parsed = Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return DEFAULT_BUDGET_MILLIS;
        }
        if (parsed <= 0L) {
            return DEFAULT_BUDGET_MILLIS;
        }
        return Math.max(MIN_BUDGET_MILLIS, Math.min(parsed, MAX_BUDGET_MILLIS));
    }

    // 原子步的名字（日志/状态稳定；执行器按名字分派，不按序号）。
    public static final String STEP_MEMORY_SANDBOX = "sandbox.memory";
    public static final String STEP_HEALTH = "items.health";
    public static final String STEP_HURT = "items.hurt";
    public static final String STEP_DEATH = "items.death";
    public static final String STEP_MEMORY_CLEANUP = "sandbox.memory.cleanup";
    public static final String STEP_PLAYER = "items.player";
    public static final String STEP_ROSTER = "items.roster";
    public static final String STEP_WORLD_PIPELINE = "sandbox.world";
    public static final String STEP_PUBLISH = "publish";

    /**
     * 一轮扫描的原子步序列。
     *
     * <p><b>分帧粒度与一致性选择（写进注释）</b>：一个"原子步"内部的探针必须
     * <b>在同一 tick 内开始并结束</b>。因此这里按"共享同一沙箱的项"分组，
     * 并且把"创建内存沙箱"与"使用它"拆成两步——沙箱实体不加入世界、不参与 tick，
     * 跨 tick 存活不会读到不一致的中间态（它不是被观测对象，只是探针载体）。
     * 世界结构步（{@link #STEP_WORLD_PIPELINE}）必须整体原子执行：加入 → 查询 → 摘除
     * 在同一 tick 完成，拆开会让"实体已加入但尚未摘除"的中间态暴露给服务端。
     *
     * <p>没有选择"显式快照跨 tick 读同一项"：那需要给每个探针设计快照/复原协议，
     * 而行为探针真正要测的就是"此刻的语义"，跨 tick 快照会把问题变成"快照是否等价"。
     */
    public static List<String> framedSteps() {
        return List.of(
                STEP_MEMORY_SANDBOX,
                STEP_HEALTH,
                STEP_HURT,
                STEP_DEATH,
                STEP_MEMORY_CLEANUP,
                STEP_PLAYER,
                STEP_ROSTER,
                STEP_WORLD_PIPELINE,
                STEP_PUBLISH
        );
    }

    /**
     * 一个原子步负责的探测项 id。{@link Kind#DELEGATED} 项不在任何步里：
     * 它们由 {@code publish} 统一填 {@code DEFERRED}（"由 L1 覆盖"）。
     */
    public static List<String> itemsOfStep(String step) {
        if (step == null) {
            return List.of();
        }
        return switch (step) {
            case STEP_HEALTH -> List.of("getHealth", "setHealth");
            case STEP_HURT -> List.of("hurt");
            case STEP_DEATH -> List.of("isDeadOrDying", "isAlive", "die");
            case STEP_PLAYER -> List.of("player.deathRead");
            case STEP_ROSTER -> List.of("playerList.remove", "playerList.removePlayer");
            case STEP_WORLD_PIPELINE -> List.of("level.addFreshEntity", "level.removeEntity",
                    "entityLookup", "sectionManager.register",
                    "remove", "setRemoved", "isRemoved", "discard");
            default -> List.of(); // sandbox.* / publish 不对应探测项
        };
    }

    /**
     * 分帧状态机（<b>纯逻辑，可离线断言</b>）。
     *
     * <p>职责只有四件事：记住"下一个原子步"、按预算决定"本 tick 是否还能再走一步"、
     * 在学习到实际耗时后更新估计、以及在"玩家下线 / 超时 / 显式取消"时安全丢弃整轮
     * （绝不 publish 半轮结果）。
     *
     * <p><b>为什么需要耗时估计</b>：预算 5ms 时不能"先跑再发现超了"。估计值取该步
     * 上一次的实际耗时（首次 1ms）。空 tick 上即使估计超预算也放行一步——否则某个
     * 天生超过预算的原子步（例如世界结构步）会永远得不到执行，形成饥饿。
     */
    public static final class Framer {

        /** 首轮每步的估计值（未知时保守地认为很便宜）。 */
        public static final long INITIAL_ESTIMATE_MILLIS = 1L;

        private final List<String> steps;
        private final long budgetMillis;
        private final java.util.Map<String, Long> estimates = new java.util.HashMap<>();
        private final long startedAtMs;
        private int index;
        private boolean active;
        private boolean exhausted;
        private long tickSpentMillis;
        private int ticks;
        private String abortReason;

        private Framer(List<String> steps, long budgetMillis, long nowMs) {
            this.steps = List.copyOf(steps);
            this.budgetMillis = Math.max(MIN_BUDGET_MILLIS,
                    Math.min(budgetMillis, MAX_BUDGET_MILLIS));
            this.startedAtMs = nowMs;
            this.active = !this.steps.isEmpty();
            this.exhausted = this.steps.isEmpty();
        }

        /** 用默认步序列开一轮。 */
        public static Framer start(long nowMs, long budgetMillis) {
            return new Framer(framedSteps(), budgetMillis, nowMs);
        }

        /** 显式指定步序列（测试用）。 */
        public static Framer of(List<String> steps, long budgetMillis, long nowMs) {
            return new Framer(steps, budgetMillis, nowMs);
        }

        public boolean active() {
            return active;
        }

        /** 本轮的步是否全部走完（完成，但还没 publish）。 */
        public boolean exhausted() {
            return exhausted;
        }

        /** 是否"整轮完成"：步已走完且没有被丢弃（调用方随后 publish 并丢弃本对象）。 */
        public boolean complete() {
            return exhausted && abortReason == null;
        }

        public int index() {
            return index;
        }

        public int totalSteps() {
            return steps.size();
        }

        public int ticks() {
            return ticks;
        }

        public long startedAtMs() {
            return startedAtMs;
        }

        public long budgetMillis() {
            return budgetMillis;
        }

        public String abortReason() {
            return abortReason;
        }

        /** 当前要执行的步；完成/丢弃后返回 {@code null}。 */
        public String current() {
            if (!active || exhausted || index < 0 || index >= steps.size()) {
                return null;
            }
            return steps.get(index);
        }

        /** 该步的估计耗时（毫秒）。 */
        public long estimateMillis(String step) {
            Long known = estimates.get(step);
            return known == null ? INITIAL_ESTIMATE_MILLIS : known;
        }

        /**
         * 进入新 tick：清零本 tick 已用时间；若整轮超过 {@code maxRoundMillis}
         * 则安全丢弃（返回 {@code false}，调用方 <b>不得</b> publish）。
         */
        public boolean beginTick(long nowMs, long maxRoundMillis) {
            if (!active) {
                return false;
            }
            ticks++;
            tickSpentMillis = 0L;
            if (maxRoundMillis > 0L && nowMs - startedAtMs > maxRoundMillis) {
                abort("round-timeout");
                return false;
            }
            return true;
        }

        /**
         * 本 tick 是否还能开始当前步。
         *
         * <p>规则：{@code 已用 + 估计 <= 预算} 才继续；本 tick 一步都还没走
         * （{@code tickSpentMillis == 0}）时放行，保证天生超预算的原子步也能推进。
         */
        public boolean canStartStep() {
            if (!active || exhausted) {
                return false;
            }
            if (tickSpentMillis <= 0L) {
                return true;
            }
            return tickSpentMillis + estimateMillis(current()) <= budgetMillis;
        }

        /** 记录一步的实际耗时并前进。 */
        public void completeStep(long tookMillis) {
            if (!active || exhausted) {
                return;
            }
            String step = steps.get(index);
            long safe = Math.max(0L, tookMillis);
            estimates.put(step, safe);
            tickSpentMillis += safe;
            index++;
            if (index >= steps.size()) {
                exhausted = true;
            }
        }

        /** 安全丢弃整轮（玩家下线 / 切维度 / 超时 / 异常）：不产生半轮结果。 */
        public void abort(String reason) {
            if (!active) {
                return;
            }
            active = false;
            abortReason = reason == null ? "unknown" : reason;
        }

        /** 本 tick 已用的探针时间（毫秒）。 */
        public long tickSpentMillis() {
            return tickSpentMillis;
        }
    }

    /** 状态行/日志用：{@code step=items.health tookMs=2 budget=5 over=0}。 */
    public static String stepLogLine(String step, long tookMillis, long budgetMillis) {
        boolean over = tookMillis > budgetMillis;
        return "contract.probe.step step=" + sanitizeId(step)
                + " tookMs=" + tookMillis
                + " budget=" + budgetMillis + "ms"
                + " over=" + (over ? 1 : 0);
    }

    /**
     * 一项白名单成员的方法描述符（L2 applied 取证按 (class, method, desc) 请求用）。
     *
     * <p>只覆盖白名单里用到的项；未知项返回 {@code "*"}（native 侧按方法名匹配，
     * 由它回报实际 desc）。描述符本身不随 SRG 改名变化。
     */
    public static String descriptorOf(String itemId) {
        if (itemId == null) {
            return "*";
        }
        return switch (itemId) {
            case "getHealth" -> "()F";
            case "setHealth" -> "(F)V";
            case "hurt" -> "(Lnet/minecraft/world/damagesource/DamageSource;F)Z";
            case "actuallyHurt" -> "(Lnet/minecraft/world/damagesource/DamageSource;F)V";
            case "die" -> "(Lnet/minecraft/world/damagesource/DamageSource;)V";
            case "isDeadOrDying" -> "()Z";
            case "isAlive" -> "()Z";
            case "remove", "setRemoved" -> "(Lnet/minecraft/world/entity/Entity$RemovalReason;)V";
            case "isRemoved" -> "()Z";
            case "discard" -> "()V";
            case "player.deathRead" -> "()Z";
            case "player.hurt" -> "(Lnet/minecraft/world/damagesource/DamageSource;F)Z";
            case "player.die" -> "(Lnet/minecraft/world/damagesource/DamageSource;)V";
            case "player.tick" -> "()V";
            case "playerList.remove", "playerList.removePlayer" ->
                    "(Lnet/minecraft/server/level/ServerPlayer;)V";
            case "level.addFreshEntity" -> "(Lnet/minecraft/world/entity/Entity;)Z";
            case "level.removeEntity" -> "(Lnet/minecraft/world/entity/Entity;)Z";
            default -> "*";
        };
    }
}
