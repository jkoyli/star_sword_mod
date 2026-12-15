package cn.autoforged.star_sword_mod_1785589476.helper;

import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Set;

/**
 * 死亡页 / 长夜停摆防御的<b>纯策略层</b>（不含任何 Minecraft 类型，可离线验证）。
 *
 * <p>本类只回答三件事，真正的动作在 {@link ProtectedRestore}（服务端）与
 * {@code client.FakeDeathScreenGuard} / {@code client.PanicKey}（客户端）：
 * <ol>
 *   <li><b>服务端 L1 恢复</b>：给定"我方快照"和"当前观测"，算出要恢复哪些字段；</li>
 *   <li><b>假死亡屏判定</b>：唯一判据 = 屏幕是 vanilla {@code DeathScreen} 且客户端权威血量 &gt; 0；</li>
 *   <li><b>闪烁限频</b>：关闭动作 ≤1 次/秒，但<b>永不停止关闭</b>（{@code deathtrap.yield=off}，默认）；
 *       旧“关够 N 次改提示屏”的行为只在显式 {@code yield=on} 时保留。</li>
 * </ol>
 *
 * <p><b>名字无关</b>：这里没有、也不允许出现任何对手类名/包名/通道名/NBT 键/静态字段。
 * 可疑持久化键来自运维配置（默认空），由观察结果人工登记。
 */
public final class DeathTrapPolicy {

    /** 总开关（保证层）。默认开；{@code -Dstar_sword.deathtrap=false} 为 panic。 */
    public static final String PROP_ENABLED = "star_sword.deathtrap";
    /** panic 通道开关。默认开；{@code -Dstar_sword.deathtrap.panic=false} 关闭。 */
    public static final String PROP_PANIC = "star_sword.deathtrap.panic";
    /** 可疑持久化 boolean 键（逗号/分号分隔，默认空）。 */
    public static final String PROP_SUSPICIOUS_KEYS = "star_sword.deathtrap.suspiciousKeys";
    /** 是否恢复时停类 gamerule（默认 false：只报不改）。 */
    public static final String PROP_RESTORE_GAMERULES = "star_sword.deathtrap.restoreGamerules";
    /** 关闭动作最小间隔（毫秒），默认 1000。 */
    public static final String PROP_CLOSE_INTERVAL_MS = "star_sword.deathtrap.closeIntervalMs";
    /** 同一会话关闭多少次后改显示我方提示屏，默认 3（仅在 yield=on 时生效）。 */
    public static final String PROP_NOTICE_AFTER = "star_sword.deathtrap.noticeAfter";
    /** 礼让开关：{@code on} = 关闭满 N 次后改提示屏；默认 {@code off}（永不停止关闭）。 */
    public static final String PROP_YIELD = "star_sword.deathtrap.yield";
    /** 反击档位：{@code off|report|hollow}，默认 {@code report}（只归因上报，不打空）。 */
    public static final String PROP_COUNTER = "star_sword.deathtrap.counter";
    /** 每会话最多反击多少个类，默认 8。 */
    public static final String PROP_COUNTER_MAX_CLASSES = "star_sword.deathtrap.counter.maxClasses";
    /** panic 组合键（逗号分隔的 GLFW 键名），默认 RIGHT_SHIFT,RIGHT_CTRL,F9。 */
    public static final String PROP_PANIC_KEYS = "star_sword.deathtrap.panicKeys";

    /** 单轮恢复超过该耗时打 {@code deathtrap.restore.slow}。 */
    public static final long SLOW_RESTORE_NANOS = 2_000_000L;

    public static final int DEFAULT_CLOSE_INTERVAL_MS = 1000;
    public static final int DEFAULT_NOTICE_AFTER = 3;
    public static final String DEFAULT_PANIC_KEYS = "RIGHT_SHIFT,RIGHT_CTRL,F9";

    private static volatile String cachedKeysRaw = "\u0000";
    private static volatile Set<String> cachedKeys = Collections.emptySet();

    private DeathTrapPolicy() {
    }

    // ===================== 开关 / 配置 =====================

    /** 保证层是否启用（每轮重新读系统属性，便于运行期 panic）。 */
    public static boolean enabled() {
        return !"false".equalsIgnoreCase(System.getProperty(PROP_ENABLED, "true"));
    }

    public static boolean panicEnabled() {
        return !"false".equalsIgnoreCase(System.getProperty(PROP_PANIC, "true"));
    }

    public static boolean restoreGamerules() {
        return Boolean.getBoolean(PROP_RESTORE_GAMERULES);
    }

    /**
     * 礼让开关。<b>默认 off</b>：关闭动作永不停止（只做 ≤1 次/秒限频），
     * 不再“关够 N 次就切我方提示屏、把屏让给对方”。
     *
     * <p>保留 {@code on} 只用于回滚到旧行为（运维显式设置时）。
     */
    public static boolean yieldEnabled() {
        String raw = policyValue("deathtrap.yield");
        if (raw == null) {
            raw = System.getProperty(PROP_YIELD, "off");
        }
        if (raw == null) {
            return false;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "on", "1", "true", "yes", "legacy" -> true;
            default -> false;
        };
    }

    /** 反击档位，默认 {@code report}（只归因上报，不打空）；policy.state 优先。 */
    public static DeathTrapCounter.Mode counterMode() {
        String raw = policyValue("deathtrap.counter");
        if (raw == null) {
            raw = System.getProperty(PROP_COUNTER, "report");
        }
        return DeathTrapCounter.Mode.parse(raw);
    }

    /**
     * 策略运行时可用时读当前有效值；运行时未启动/不可用返回 null，让调用方回退 -D。
     */
    private static String policyValue(String id) {
        try {
            cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime runtime =
                    cn.autoforged.star_sword_mod_1785589476.policy.PolicyBootstrap.get();
            if (runtime == null || runtime.snapshot() == null) {
                return null;
            }
            String value = runtime.snapshot().value(id);
            return value == null || value.isBlank() ? null : value;
        } catch (Throwable ignored) {
            return null;
        }
    }

    public static int closeIntervalMs() {
        return readPositiveInt(PROP_CLOSE_INTERVAL_MS, DEFAULT_CLOSE_INTERVAL_MS, 1, 60_000);
    }

    public static int noticeAfter() {
        if (!yieldEnabled()) {
            return 0; // 礼让关闭：永不到达“切提示屏”分支
        }
        return readPositiveInt(PROP_NOTICE_AFTER, DEFAULT_NOTICE_AFTER, 1, 100);
    }

    /**
     * 运维登记的可疑持久化键。只按<b>字符串全等</b>匹配；默认空集（一个键都不动）。
     */
    public static Set<String> suspiciousKeys() {
        String raw = System.getProperty(PROP_SUSPICIOUS_KEYS, "");
        if (!raw.equals(cachedKeysRaw)) {
            cachedKeys = parseKeySet(raw);
            cachedKeysRaw = raw;
        }
        return cachedKeys;
    }

    /** 该持久化键是否命中我方登记的可疑键（大小写不敏感，避免运维手误）。 */
    public static boolean isSuspiciousKey(String key) {
        if (key == null || key.isEmpty()) {
            return false;
        }
        Set<String> keys = suspiciousKeys();
        if (keys.isEmpty()) {
            return false;
        }
        return keys.contains(key) || keys.contains(key.toLowerCase(Locale.ROOT));
    }

    private static Set<String> parseKeySet(String raw) {
        if (raw == null || raw.isBlank()) {
            return Collections.emptySet();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String part : raw.split("[,;]")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
                out.add(trimmed.toLowerCase(Locale.ROOT));
            }
        }
        return Collections.unmodifiableSet(out);
    }

    public static String panicComboRaw() {
        String raw = System.getProperty(PROP_PANIC_KEYS, DEFAULT_PANIC_KEYS);
        return raw == null || raw.isBlank() ? DEFAULT_PANIC_KEYS : raw;
    }

    private static int readPositiveInt(String key, int fallback, int min, int max) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            int value = Integer.parseInt(raw.trim());
            return Math.max(min, Math.min(max, value));
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    // ===================== 假死亡屏判定 =====================

    /**
     * <b>唯一判据</b>：屏幕是 vanilla {@code DeathScreen}（含所有子类）且客户端权威血量 &gt; 0。
     *
     * <p>权威血量读不到（NaN）时<b>不关屏</b>：无法证明玩家没死时，宁可放行原版行为。
     * 真死（权威血量 ≤ 0）时同样放行。
     */
    public static boolean isFakeDeathScreen(boolean screenIsDeathScreen, float authorityHealth) {
        return screenIsDeathScreen
                && !Float.isNaN(authorityHealth)
                && !Float.isInfinite(authorityHealth)
                && authorityHealth > 0.0F;
    }

    // ===================== 服务端 L1：加载期门（复用 ⑦ 的"加载期不修"） =====================

    /**
     * 服务端 L1 当前允许做什么。
     *
     * <p>为什么需要这个门：{@code deathtrap.restore.slow} 在 2026-12-12 真机首轮报了 49.97ms，
     * 后续同类扫描也有 8–11ms——这是<b>类加载/基线初始化</b>的一次性成本，不是稳态恢复变慢。
     * 在加载期（server tick 心跳还没开始前进）做恢复既危险（原版字段/规则尚未稳定），
     * 也会把冷启动噪声误报成"防御层变慢"。
     *
     * <p>判据复用 ⑦ 的 {@code AgentHooks.serverTickCount()} 心跳（不新增注入）：
     * <ul>
     *   <li>{@code tick <= 0}：服务端还没进入 tick 循环 → {@link Phase#LOADING}；</li>
     *   <li>还没有上一次基线，或相对上次采样没有前进 → {@link Phase#NOT_ADVANCED}；</li>
     *   <li>{@code tick > 0} 且相对上次采样前进过 → {@link Phase#STABLE}，允许恢复与耗时告警。</li>
     * </ul>
     *
     * <p>加载期<b>只登记不修</b>：照常刷新我方快照/记录 gamerule 基线，但不写回任何字段、
     * 不打 {@code deathtrap.restore.slow}、不打恢复行；tick 开始前进后自动放行。
     */
    public enum RestorePhase {
        /** 服务端尚未开始 tick（mod 加载/注册期）：只登记，不修、不告警。 */
        LOADING,
        /** 有读数但相对上次采样没有前进：同上，只登记。 */
        NOT_ADVANCED,
        /** 游戏已进入稳定运行：允许恢复与 slow 告警。 */
        STABLE
    }

    /** 一次"现在能不能修"的判定。 */
    public record RestoreGate(boolean allowRestore, RestorePhase phase, String reason) {
    }

    /**
     * 纯函数：按 server tick 心跳决定 L1 是否可以执行恢复。
     *
     * @param curTick  本次读到的 {@code AgentHooks.serverTickCount()}；{@code < 0} = 读不到
     * @param lastTick 上一次采样的 tick；{@code < 0} = 还没有基线
     */
    public static RestoreGate restoreGate(long curTick, long lastTick) {
        if (curTick < 0L) {
            return new RestoreGate(false, RestorePhase.NOT_ADVANCED, "tick-unreadable");
        }
        if (curTick == 0L) {
            return new RestoreGate(false, RestorePhase.LOADING, "loading");
        }
        if (lastTick < 0L || curTick <= lastTick) {
            return new RestoreGate(false, RestorePhase.NOT_ADVANCED, "no-tick-advance");
        }
        return new RestoreGate(true, RestorePhase.STABLE, "stable");
    }

    // ===================== 服务端 L1：快照 / 恢复 =====================

    /** 我方维护的"最后正常值"快照。只记我们允许恢复的字段。 */
    public record Snapshot(int foodLevel, float saturation, boolean mayfly, boolean flying, long capturedTick) {
    }

    /** 服务端一轮观测（全部是 vanilla 字段/我方权威值）。 */
    public record Observed(int foodLevel, float saturation, boolean mayfly, boolean flying,
                           int hurtTime, int deathTime, int invulnerableTime,
                           boolean deadFlag, float authorityHealth, long tick) {
    }

    /** 一轮要执行的恢复动作；{@link #empty()} 为真表示无需动作。 */
    public record Plan(boolean food, int foodLevel, float saturation,
                       boolean flight, boolean mayfly, boolean flying,
                       boolean deathFields, boolean forceAliveFlag) {

        public boolean empty() {
            return !food && !flight && !deathFields;
        }

        public int fieldCount() {
            int n = 0;
            if (food) {
                n += 2;
            }
            if (flight) {
                n += 2;
            }
            if (deathFields) {
                n += 3;
            }
            if (forceAliveFlag) {
                n++;
            }
            return n;
        }
    }

    /**
     * 是否可用当前观测刷新快照。
     *
     * <p>关键：被投毒的值（血 0 / 食物 0 / 死亡字段非 0）<b>不得</b>进快照，否则下一次"差异恢复"
     * 会把 0 当成正常值。因此只有"看起来正常"的一轮才刷新。
     */
    public static boolean shouldRefreshSnapshot(Observed now) {
        if (now == null) {
            return false;
        }
        if (Float.isNaN(now.authorityHealth()) || now.authorityHealth() <= 0.0F) {
            return false;
        }
        return !now.deadFlag()
                && now.deathTime() == 0
                && now.hurtTime() == 0
                && now.foodLevel() > 0
                && now.saturation() >= 0.0F;
    }

    /**
     * 计算"当前值 vs 我方快照"的差异恢复。
     *
     * <ul>
     *   <li>饥饿/饱和：回快照（被投毒到 0 时快照仍是正常值）；</li>
     *   <li>飞行：只在快照<b>允许</b>时恢复；快照不允许时绝不授予飞行；</li>
     *   <li>hurtTime / deathTime / invulnerableTime：检测到死亡类异常时归 0；</li>
     *   <li>{@code dead} 布尔：权威血量 &gt; 0 时强制 false。</li>
     * </ul>
     */
    public static Plan plan(Snapshot snapshot, Observed now) {
        if (snapshot == null || now == null) {
            return new Plan(false, 0, 0.0F, false, false, false, false, false);
        }
        boolean authorityAlive = !Float.isNaN(now.authorityHealth()) && now.authorityHealth() > 0.0F;
        boolean anomaly = now.deadFlag()
                || now.deathTime() > 0
                || now.hurtTime() > 0
                || (authorityAlive && (now.foodLevel() <= 0 || now.saturation() < 0.0F))
                || (authorityAlive && snapshot.mayfly() && !now.mayfly())
                || (authorityAlive && snapshot.flying() && !now.flying());
        if (!anomaly) {
            return new Plan(false, 0, 0.0F, false, false, false, false, false);
        }
        boolean food = now.foodLevel() != snapshot.foodLevel()
                || Math.abs(now.saturation() - snapshot.saturation()) > 1.0E-4F;
        boolean mayfly = snapshot.mayfly() && !now.mayfly();
        boolean flying = snapshot.mayfly() && snapshot.flying() && !now.flying();
        boolean flight = mayfly || flying;
        boolean deathFields = now.hurtTime() != 0 || now.deathTime() != 0 || now.invulnerableTime() != 0;
        boolean forceAlive = authorityAlive && now.deadFlag();
        return new Plan(food,
                food ? snapshot.foodLevel() : now.foodLevel(),
                food ? snapshot.saturation() : now.saturation(),
                flight,
                mayfly,
                flying,
                deathFields,
                forceAlive);
    }

    // ===================== 客户端：闪烁限频 =====================

    /** 一次假死亡屏检测的处置。 */
    public enum ScreenAction {
        /** 本轮关闭该屏（已通过限频）。 */
        CLOSE,
        /** 被限频（距上次关闭不足 {@link #closeIntervalMs()}）；不改变“继续关闭”的语义。 */
        RATE_LIMITED,
        /** {@code deathtrap.yield=on} 的旧行为：本会话已关闭够次数，改显示我方提示屏。 */
        SHOW_NOTICE,
        /** {@code deathtrap.yield=on} 的旧行为：已提示过，不再与对方抢屏。 */
        QUIET
    }

    /**
     * 假死亡屏计数器（线程安全）。时间由调用方传入，便于离线测试。
     *
     * <p>{@code noticeAfter == 0} 表示礼让关闭（默认）：无论关多少次都继续返回
     * {@link ScreenAction#CLOSE}（受限频约束），永不返回 SHOW_NOTICE/QUIET。
     */
    public static final class FakeScreenGate {

        private final int intervalMs;
        private final int noticeAfter;
        private long lastCloseMs = Long.MIN_VALUE;
        private int closes;
        private int detected;
        private int panicUsed;
        private boolean noticeShown;

        public FakeScreenGate() {
            this(closeIntervalMs(), noticeAfter());
        }

        public FakeScreenGate(int intervalMs, int noticeAfter) {
            this.intervalMs = Math.max(1, intervalMs);
            this.noticeAfter = Math.max(0, noticeAfter);
        }

        public synchronized ScreenAction onFakeScreen(long nowMs) {
            detected++;
            if (noticeAfter > 0 && closes >= noticeAfter) {
                if (!noticeShown) {
                    noticeShown = true;
                    return ScreenAction.SHOW_NOTICE;
                }
                return ScreenAction.QUIET;
            }
            if (lastCloseMs != Long.MIN_VALUE && nowMs - lastCloseMs < intervalMs) {
                return ScreenAction.RATE_LIMITED;
            }
            lastCloseMs = nowMs;
            closes++;
            return ScreenAction.CLOSE;
        }

        public synchronized void notePanic() {
            panicUsed++;
        }

        /** 标记"我方提示屏已显示"；返回 false 表示之前已经显示过。 */
        public synchronized boolean markNoticeShown() {
            if (noticeShown) {
                return false;
            }
            noticeShown = true;
            return true;
        }

        public synchronized int closes() {
            return closes;
        }

        public synchronized int detected() {
            return detected;
        }

        public synchronized int panicUsed() {
            return panicUsed;
        }

        public synchronized boolean noticeShown() {
            return noticeShown;
        }

        public synchronized long lastCloseMs() {
            return lastCloseMs;
        }
    }

    // ===================== 状态命令：硬预算 + stale 标记（纯 JDK） =====================

    /**
     * {@code /starsword agent status} 的 2s 硬预算原语（纯 JDK，可离线反向验证）。
     *
     * <p>2026-12-12 真机：agent 被禁用时状态命令可能 &gt;60s。原因是快照里混进了可能永不返回的
     * 读取（agent 侧文件/桥/日志尾）。这里把"允许阻塞的工作"放到 daemon 线程，调用方只等
     * {@code budgetMs}；超时后由 {@link #markStale} 用缓存/最小快照标注 {@code stale=1}。
     */
    public static final class StatusBudget {

        public record Result(java.util.List<String> lines, boolean timedOut,
                             long tookMs, String error) {
        }

        private StatusBudget() {
        }

        public static Result run(long budgetMs, java.util.function.Supplier<java.util.List<String>> work) {
            long budget = Math.max(1L, budgetMs);
            long started = System.nanoTime();
            java.util.concurrent.atomic.AtomicReference<java.util.List<String>> value =
                    new java.util.concurrent.atomic.AtomicReference<>();
            java.util.concurrent.atomic.AtomicReference<Throwable> error =
                    new java.util.concurrent.atomic.AtomicReference<>();
            Thread worker = new Thread(() -> {
                try {
                    value.set(work == null ? null : work.get());
                } catch (Throwable t) {
                    error.set(t);
                }
            }, "starsword-agent-status");
            worker.setDaemon(true);
            worker.start();
            try {
                worker.join(budget);
            } catch (InterruptedException interrupted) {
                worker.interrupt();
                Thread.currentThread().interrupt();
                return new Result(null, true, elapsedMillis(started), "interrupted");
            }
            if (worker.isAlive()) {
                // 只礼貌中断；真正的返回由 join 预算保证，绝不无限 join。
                worker.interrupt();
                return new Result(null, true, elapsedMillis(started), "timeout");
            }
            Throwable failure = error.get();
            if (failure != null) {
                return new Result(null, false, elapsedMillis(started),
                        failure.getClass().getSimpleName());
            }
            return new Result(value.get(), false, elapsedMillis(started), "");
        }

        /**
         * 在 {@code deathtrap:} 行就地追加 {@code stale=1}，并补一行快照来源。
         * 就地追加是为了 RCON 单包截断时，前三行里仍能看到 stale。
         */
        public static java.util.List<String> markStale(java.util.List<String> lines, String why,
                                                       long tookMs, long cacheAgeMs,
                                                       boolean fromCache, long budgetMs) {
            java.util.List<String> out = lines == null
                    ? new java.util.ArrayList<>() : new java.util.ArrayList<>(lines);
            boolean marked = false;
            for (int i = 0; i < out.size(); i++) {
                String line = out.get(i);
                if (line != null && line.startsWith("deathtrap:")) {
                    out.set(i, line + " stale=1");
                    marked = true;
                    break;
                }
            }
            if (!marked) {
                int at = Math.min(2, out.size());
                out.add(at, "deathtrap: (unavailable) stale=1");
            }
            out.add("状态快照: stale=1 reason=" + why + " tookMs=" + tookMs
                    + (fromCache ? " ageMs=" + cacheAgeMs : " cache=none")
                    + " budgetMs=" + budgetMs);
            return out;
        }

        private static long elapsedMillis(long startedNanos) {
            return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
        }
    }

    // ===================== 工具 =====================

    /** 一行状态（进 {@code agent status} / 日志）。 */
    public static String describe(FakeScreenGate gate) {
        if (gate == null) {
            return "fakeScreens=0 panicUsed=0 closes=0";
        }
        return "fakeScreens=" + gate.detected()
                + " panicUsed=" + gate.panicUsed()
                + " closes=" + gate.closes()
                + " notice=" + (gate.noticeShown() ? 1 : 0);
    }
}
