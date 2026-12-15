package cn.autoforged.star_sword_mod_1785589476.agent;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * S3′ 的<b>纯规则状态机</b>：档位、触发、限次、窗口、抖动/退避、panic。
 *
 * <p>本类不碰 {@link java.lang.instrument.Instrumentation}、不读文件、不写日志，只回答
 * "这个候选现在该不该隔离 / 这个窗口该不该还原"。执行动作与字节改写分别在
 * {@link S3Quarantine} / {@link S3QuarantinePatch}，这样规则可以离线单测
 * （{@code tools/S3QuarantineTest.java}）。
 *
 * <h2>四档</h2>
 * <ul>
 *   <li>{@code off}：panic。不枚举、不补丁；若窗口内有补丁，下一 tick 立即还原。</li>
 *   <li>{@code dryrun}（默认）：只枚举 + 只写"将会隔离谁"，<b>零补丁</b>。</li>
 *   <li>{@code audit}：允许补丁/还原，但升级动作（alert/command）一律不执行。</li>
 *   <li>{@code enforce}：补丁/还原 + 按 {@code s3.escalate} 升级。</li>
 * </ul>
 *
 * <h2>触发（缺一不可）</h2>
 * <ol>
 *   <li>攻击事实：L0 {@code SEMANTIC_REPLACED} 或 watchdog tamper
 *       （{@code TRANSFORMER_REMOVED}/{@code INJECTION_OVERWRITTEN}）；</li>
 *   <li>候选是 {@code UNKNOWN} 且 {@code isModifiableClass}；</li>
 *   <li>不在隔离窗口/退避中；</li>
 *   <li>该来源最近 1 小时隔离次数 &lt; {@code maxPerSourcePerHour}（默认 2）。</li>
 * </ol>
 *
 * <h2>抖动</h2>
 * <p>同一来源 10 分钟内被隔离 ≥3 次 → 停止隔离，进入指数退避
 * 60s → 5min → 15min（可配），并记 {@code s3.flapping}。注意：默认限次
 * （2 次/小时）<b>先于</b>抖动阈值生效，所以抖动只有在把限次调高时才可达；
 * 两者是独立的保护，不互相替代。
 */
public final class S3QuarantinePolicy {

    public enum Mode {
        OFF,
        DRYRUN,
        AUDIT,
        ENFORCE
    }

    public enum Escalate {
        OFF,
        ALERT,
        COMMAND
    }

    /** 触发事实。{@code L0_REPLACED} 与 {@code TAMPER} 任一成立即可，两者同时成立也算。 */
    public enum Trigger {
        NONE,
        L0_REPLACED,
        TAMPER,
        BOTH;

        public boolean active() {
            return this != NONE;
        }

        public static Trigger of(boolean l0Replaced, boolean tamper) {
            if (l0Replaced && tamper) {
                return BOTH;
            }
            return l0Replaced ? L0_REPLACED : (tamper ? TAMPER : NONE);
        }
    }

    /** 候选的只读视图（避免把 CodeSource 等重对象带进规则层）。 */
    public record CandidateView(String key, String className, String source,
                                TransformerInventory.Kind kind, boolean modifiable) {
    }

    public enum Action {
        /** 执行隔离（补丁 + redefine）。 */
        ISOLATE,
        /** dryrun：只记录"将会隔离谁"。 */
        PLAN,
        /** 不动作。 */
        SKIP
    }

    /** 一个候选的判定结果；{@code reason} 直接进日志。 */
    public record Assessment(Action action, String reason) {
        public boolean shouldPatch() {
            return action == Action.ISOLATE;
        }
    }

    /** 配置。{@code backoffSeconds} 长度必须 ≥1。 */
    public record Config(Mode mode,
                         Escalate escalate,
                         int windowSeconds,
                         int maxPerSourcePerHour,
                         int flapThreshold,
                         long flapWindowMillis,
                         long[] backoffSeconds) {
        public Config {
            backoffSeconds = backoffSeconds == null || backoffSeconds.length == 0
                    ? new long[]{60L, 300L, 900L} : backoffSeconds.clone();
            if (windowSeconds <= 0) {
                windowSeconds = 60;
            }
            if (maxPerSourcePerHour <= 0) {
                maxPerSourcePerHour = 2;
            }
            if (flapThreshold <= 0) {
                flapThreshold = 3;
            }
            if (flapWindowMillis <= 0) {
                flapWindowMillis = 10 * 60_000L;
            }
        }

        public static Config defaults() {
            return new Config(Mode.DRYRUN, Escalate.OFF, 60, 2, 3, 10 * 60_000L,
                    new long[]{60L, 300L, 900L});
        }

        public Config withMode(Mode newMode) {
            return new Config(newMode, escalate, windowSeconds, maxPerSourcePerHour,
                    flapThreshold, flapWindowMillis, backoffSeconds);
        }

        public Config withWindowSeconds(int seconds) {
            return new Config(mode, escalate, seconds, maxPerSourcePerHour, flapThreshold,
                    flapWindowMillis, backoffSeconds);
        }

        public Config withMaxPerSourcePerHour(int max) {
            return new Config(mode, escalate, windowSeconds, max, flapThreshold,
                    flapWindowMillis, backoffSeconds);
        }

        public Config withFlapping(int threshold, long windowMillis, long[] backoff) {
            return new Config(mode, escalate, windowSeconds, maxPerSourcePerHour, threshold,
                    windowMillis, backoff);
        }

        public long windowMillis() {
            return windowSeconds * 1000L;
        }
    }

    /** 一个活跃隔离窗口（执行层持有字节；规则层只关心时间）。 */
    public record Window(String key, String source, long startedAtMs) {
    }

    /** 一个来源的计数与退避状态。 */
    private static final class SourceState {
        final Deque<Long> isolations = new ArrayDeque<>();
        final Deque<Long> flapStamps = new ArrayDeque<>();
        long backoffUntilMs;
        int backoffLevel;
        int flapCount;
        long lastFlapAtMs;
    }

    private static final long HOUR_MILLIS = 3_600_000L;

    private volatile Config config;
    private final Map<String, SourceState> sources = new LinkedHashMap<>();

    public S3QuarantinePolicy(Config config) {
        this.config = config == null ? Config.defaults() : config;
    }

    public Config config() {
        return config;
    }

    /** 运行期热更新档位（policy.state 的 s3 值）；其它配置保持不变。 */
    public void updateMode(Mode mode) {
        Config current = config;
        if (mode != null && current.mode() != mode) {
            config = current.withMode(mode);
        }
    }

    /**
     * 判定一个候选是否应被隔离。
     *
     * @param view       候选
     * @param trigger    本 tick 的攻击事实
     * @param unavailable S3′ 是否因不洁净启动不可用（true = 永不变更字节）
     * @param panic      {@code -Dstar_sword.s3=off} 是否生效
     * @param activeKeys 当前窗口内的隔离键（同来源/同类在窗口内不重复隔离）
     * @param nowMs      单调毫秒（生产用 {@code System.nanoTime()/1e6}，测试用假时钟）
     */
    public Assessment assess(CandidateView view, Trigger trigger, boolean unavailable,
                             boolean panic, java.util.Set<String> activeKeys, long nowMs) {
        if (panic || config.mode() == Mode.OFF) {
            return new Assessment(Action.SKIP, "s3-off");
        }
        if (unavailable) {
            return new Assessment(Action.SKIP, "s3-unavailable");
        }
        if (trigger == null || !trigger.active()) {
            return new Assessment(Action.SKIP, "no-trigger");
        }
        if (view == null) {
            return new Assessment(Action.SKIP, "no-candidate");
        }
        if (view.kind() != TransformerInventory.Kind.UNKNOWN) {
            return new Assessment(Action.SKIP, "not-unknown");
        }
        if (!view.modifiable()) {
            return new Assessment(Action.SKIP, "not-modifiable");
        }
        if (activeKeys != null && activeKeys.contains(view.key())) {
            return new Assessment(Action.SKIP, "in-window");
        }
        SourceState state = state(view.source());
        prune(state, nowMs);
        if (state.backoffUntilMs > nowMs) {
            return new Assessment(Action.SKIP, "backoff:" + remainingSeconds(state.backoffUntilMs, nowMs) + "s");
        }
        if (state.isolations.size() >= config.maxPerSourcePerHour()) {
            return new Assessment(Action.SKIP, "rate-limited:" + state.isolations.size()
                    + "/" + config.maxPerSourcePerHour());
        }
        if (config.mode() == Mode.DRYRUN) {
            return new Assessment(Action.PLAN, "dryrun");
        }
        return new Assessment(Action.ISOLATE, "attack");
    }

    /** 记录一次隔离（成功打上补丁才调用）。返回本次是否触发抖动。 */
    public Flap noteIsolated(String source, long nowMs) {
        SourceState state = state(source);
        state.isolations.addLast(nowMs);
        state.flapStamps.addLast(nowMs);
        prune(state, nowMs);
        if (state.flapStamps.size() >= config.flapThreshold()) {
            state.backoffLevel = Math.min(state.backoffLevel + 1, config.backoffSeconds().length);
            long backoff = config.backoffSeconds()[state.backoffLevel - 1];
            state.backoffUntilMs = nowMs + backoff * 1000L;
            state.flapCount++;
            state.lastFlapAtMs = nowMs;
            // 抖动后清空抖动窗口，避免同一次抖动反复触发更高档退避。
            state.flapStamps.clear();
            return new Flap(true, state.backoffLevel, backoff);
        }
        return new Flap(false, state.backoffLevel, 0L);
    }

    /** 隔离/还原失败也进入退避（不许热循环重试）；连续失败逐级加大间隔。 */
    public long noteFailure(String source, long nowMs) {
        SourceState state = state(source);
        state.backoffLevel = Math.min(config.backoffSeconds().length,
                Math.max(1, state.backoffLevel + 1));
        long backoff = config.backoffSeconds()[Math.min(state.backoffLevel,
                config.backoffSeconds().length) - 1];
        state.backoffUntilMs = nowMs + backoff * 1000L;
        return backoff;
    }

    /** 窗口是否到期。 */
    public boolean windowExpired(Window window, long nowMs) {
        return window == null || nowMs - window.startedAtMs() >= config.windowMillis();
    }

    /**
     * 窗口内的还原判据：到期，或攻击停止（L0 转 ok 且 watchdog 不再 tamper）。
     * 两者任一成立即还原——隔离是"有界减压器"，不是惩罚。
     */
    public boolean shouldRestore(Window window, long nowMs, boolean attackStopped) {
        return windowExpired(window, nowMs) || attackStopped;
    }

    /** 升级动作是否允许（audit 强制不升级）。 */
    public boolean escalationAllowed() {
        return config.mode() == Mode.ENFORCE && config.escalate() != Escalate.OFF;
    }

    /** 该来源当前退避剩余秒数（0 = 不在退避）。 */
    public long backoffRemainingSeconds(String source, long nowMs) {
        SourceState state = sources.get(source);
        if (state == null || state.backoffUntilMs <= nowMs) {
            return 0L;
        }
        return remainingSeconds(state.backoffUntilMs, nowMs);
    }

    /** 该来源最近 1 小时隔离次数（测试/日志用）。 */
    public int isolationsLastHour(String source, long nowMs) {
        SourceState state = sources.get(source);
        if (state == null) {
            return 0;
        }
        prune(state, nowMs);
        return state.isolations.size();
    }

    /** 抖动累计次数（测试/状态用）。 */
    public int flapCount(String source) {
        SourceState state = sources.get(source);
        return state == null ? 0 : state.flapCount;
    }

    public record Flap(boolean flapping, int level, long backoffSeconds) {
    }

    // ------------------------------------------------------------- parsing

    /** {@code s3=off|dryrun|audit|enforce}；空/非法 = dryrun（绝不默认 enforce）。 */
    public static Mode parseMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return Mode.DRYRUN;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "off", "0", "false", "panic", "none" -> Mode.OFF;
            case "dryrun", "dry-run", "dry", "observe" -> Mode.DRYRUN;
            case "audit", "log" -> Mode.AUDIT;
            case "enforce", "on", "1", "true", "block" -> Mode.ENFORCE;
            default -> Mode.DRYRUN;
        };
    }

    /** {@code s3.escalate=off|alert|command}；默认 off。 */
    public static Escalate parseEscalate(String raw) {
        if (raw == null || raw.isBlank()) {
            return Escalate.OFF;
        }
        return switch (raw.trim().toLowerCase(Locale.ROOT)) {
            case "alert" -> Escalate.ALERT;
            case "command", "exec" -> Escalate.COMMAND;
            default -> Escalate.OFF;
        };
    }

    /** panic：{@code -Dstar_sword.s3=off} 优先于 agent option。 */
    public static boolean panicFromProperty() {
        try {
            String value = System.getProperty("star_sword.s3");
            return value != null && parseMode(value) == Mode.OFF;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ------------------------------------------------------------- internal

    private SourceState state(String source) {
        return sources.computeIfAbsent(source == null ? "<none>" : source,
                ignored -> new SourceState());
    }

    private void prune(SourceState state, long nowMs) {
        while (!state.isolations.isEmpty()
                && nowMs - state.isolations.peekFirst() >= HOUR_MILLIS) {
            state.isolations.removeFirst();
        }
        while (!state.flapStamps.isEmpty()
                && nowMs - state.flapStamps.peekFirst() >= config.flapWindowMillis()) {
            state.flapStamps.removeFirst();
        }
    }

    private static long remainingSeconds(long untilMs, long nowMs) {
        long remaining = untilMs - nowMs;
        if (remaining <= 0L) {
            return 0L;
        }
        return Math.max(1L, (remaining + 999L) / 1000L);
    }

    /**
     * 多候选选择：只看 UNKNOWN + modifiable，按 {@code class+source} 去重；
     * 返回判定为 ISOLATE/PLAN 的候选（保持枚举顺序）。执行层只对第一个真隔离，
     * 其余留待后续 tick，避免一次性改多个类。
     */
    public List<CandidateView> eligible(List<CandidateView> candidates, Trigger trigger,
                                        boolean unavailable, boolean panic,
                                        java.util.Set<String> activeKeys, long nowMs) {
        List<CandidateView> out = new ArrayList<>();
        java.util.Set<String> seen = new java.util.HashSet<>();
        for (CandidateView view : candidates) {
            if (view == null || !seen.add(view.key())) {
                continue;
            }
            Assessment assessment = assess(view, trigger, unavailable, panic, activeKeys, nowMs);
            if (assessment.action() != Action.SKIP) {
                out.add(view);
            }
        }
        return out;
    }
}
