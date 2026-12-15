package cn.autoforged.star_sword_mod_1785589476.agent;

import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * ⓪ 的"不洁净启动"判定与三档处置：{@code observe|degrade|refuse}，默认 <b>observe</b>。
 *
 * <h2>判据</h2>
 * <ul>
 *   <li><b>快照时已存在</b>的 {@link TransformerAttribution.Kind#UNKNOWN} = 不洁净
 *       （基线可能已被污染）；快照之后新增的 UNKNOWN 不属于本判定（归 S3′ 的差分管）。</li>
 *   <li>归属快照不可用 = {@link Verdict#UNKNOWN}（fail-open，不 refuse）。</li>
 *   <li>清单未算完前<b>不得 refuse</b>：{@code refuse} 先有界等待清单；等不到就降级为 observe
 *       并明写原因，绝不假装拒绝成功。</li>
 *   <li>{@code refuse} 只允许启动期（premain）；运行期 agentmain 一律按 observe 处理，
 *       避免把 reclaim 自己的再附加拒掉。</li>
 * </ul>
 *
 * <h2>不洁净 != 不设防</h2>
 * L0/L1/L2 照常工作。它只意味着 S3′ 无法可靠归属来源，因此状态里必须暴露
 * {@code s3: unavailable(unclean-start)}；本任务不实现隔离，也不阻断 L0/L1/L2。
 *
 * <p>{@code refuse} 用抛出异常结束 premain（JVM 会以非零退出），<b>不调用 System.exit/
 * Runtime.halt</b>。它必须由运行者显式 opt-in，默认永远不是 refuse。
 */
public final class StartupIntegrity {

    public static final String PROP_MODE = "star_sword.startupintegrity";
    public static final String PROP_VERDICT = "star_sword.startupintegrity.verdict";
    public static final String PROP_EFFECTIVE_MODE = "star_sword.startupintegrity.mode";
    public static final String PROP_UNKNOWN = "star_sword.startupintegrity.unknown";
    public static final String PROP_ATTRIBUTION = "star_sword.startupintegrity.attribution";
    public static final String PROP_MANIFEST = "star_sword.startupintegrity.manifest";
    public static final String PROP_S3 = "star_sword.startupintegrity.s3";
    public static final String PROP_REASON = "star_sword.startupintegrity.reason";

    public static final String PROP_MANIFEST_DONE = "star_sword.manifest.done";
    public static final String PROP_MANIFEST_JARS = "star_sword.manifest.jars";
    public static final String PROP_MANIFEST_CACHE_HIT = "star_sword.manifest.cacheHit";
    public static final String PROP_MANIFEST_ERRORS = "star_sword.manifest.errors";
    public static final String PROP_MANIFEST_TOOK_MS = "star_sword.manifest.tookMs";

    /** 默认档：只记录，绝不拒绝。 */
    public static final Mode DEFAULT_MODE = Mode.OBSERVE;

    /** refuse 等待清单完成的上限（只在此 opt-in 档使用）。 */
    static final long REFUSE_WAIT_MILLIS = 30_000L;

    public enum Mode {
        OBSERVE,
        DEGRADE,
        REFUSE
    }

    public enum Verdict {
        /** 快照时没有 UNKNOWN 来源。 */
        CLEAN,
        /** 快照时已有 UNKNOWN 来源：基线可能被污染。 */
        UNCLEAN,
        /** 归属快照不可用，或信息不足：fail-open，不 refuse。 */
        UNKNOWN
    }

    /** 一次启动判定的不可变结果。 */
    public record State(Mode requestedMode,
                        Mode effectiveMode,
                        Verdict verdict,
                        int unknownAtSnapshot,
                        boolean attributionAvailable,
                        String attribution,
                        boolean manifestDone,
                        int manifestJars,
                        int manifestCacheHits,
                        int manifestErrors,
                        long manifestTookMs,
                        String s3,
                        String reason,
                        long atMillis) {
        public boolean refuseRequested() {
            return requestedMode == Mode.REFUSE;
        }

        public String describe() {
            return "verdict=" + verdict
                    + " mode=" + effectiveMode.name().toLowerCase(java.util.Locale.ROOT)
                    + " requested=" + requestedMode.name().toLowerCase(java.util.Locale.ROOT)
                    + " unknownAtSnapshot=" + unknownAtSnapshot
                    + " attribution=" + attribution
                    + " manifest=" + (manifestDone ? "done" : "pending")
                    + " manifestJars=" + manifestJars
                    + " s3=" + s3
                    + (reason == null || reason.isBlank() ? "" : " reason=" + reason);
        }
    }

    /** refuse 的退出信号；由 premain 继续向上抛，JVM 以非零退出，不调用 exit/halt。 */
    public static final class RefusedException extends RuntimeException {
        private static final long serialVersionUID = 1L;

        public RefusedException(String message) {
            super(message);
        }
    }

    private static final AtomicReference<State> STATE = new AtomicReference<>();

    private StartupIntegrity() {
    }

    /** 解析档位；空/非法 = observe（绝不默认 refuse/degrade）。 */
    public static Mode parseMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MODE;
        }
        return switch (raw.trim().toLowerCase(java.util.Locale.ROOT)) {
            case "observe", "record", "audit", "off", "0", "false" -> Mode.OBSERVE;
            case "degrade" -> Mode.DEGRADE;
            case "refuse", "reject", "block", "1", "true", "on", "enforce" -> Mode.REFUSE;
            default -> DEFAULT_MODE;
        };
    }

    /** 纯判据：只看快照时已有的 UNKNOWN 数。 */
    public static Verdict verdict(TransformerAttribution.Snapshot attribution) {
        if (attribution == null || !attribution.available()) {
            return Verdict.UNKNOWN;
        }
        // 4-4：total=0 表示快照没看到任何 transformer（比"全干净"更可能是空/不可信快照），
        // 不得输出 CLEAN；按 UNKNOWN/不完整处理（s3 随之 unavailable，不误报基线就绪）。
        if (attribution.total() <= 0) {
            return Verdict.UNKNOWN;
        }
        return attribution.unknown() > 0 ? Verdict.UNCLEAN : Verdict.CLEAN;
    }

    /** 纯判据：只有显式 refuse + 启动期 + 不洁净 + 清单已完成，才允许真的拒绝。 */
    public static boolean refuseAllowed(Mode requested,
                                        Verdict verdict,
                                        boolean premain,
                                        boolean manifestDone) {
        return requested == Mode.REFUSE
                && premain
                && verdict == Verdict.UNCLEAN
                && manifestDone;
    }

    /** 当前进程状态（测试/诊断用；模组侧读系统属性）。 */
    public static State state() {
        return STATE.get();
    }

    /**
     * 启动期接线：求值、发布状态、按需 refuse。调用方必须已经把 {@link ModJarManifest}
     * 启动为异步任务（清单未完成时 refuse 只会等它，不会自己重算）。
     */
    public static State begin(String source,
                              Map<String, String> options,
                              TransformerAttribution.Snapshot attribution,
                              boolean premain) {
        Mode requested = parseMode(options == null ? null
                : options.getOrDefault("startupintegrity",
                        System.getProperty(PROP_MODE, DEFAULT_MODE.name())));
        Verdict verdict = verdict(attribution);
        ModJarManifest.Snapshot manifest = ModJarManifest.snapshot();
        Mode effective = requested;
        String reason = "";

        if (requested == Mode.REFUSE && !premain) {
            effective = Mode.OBSERVE;
            reason = "refuse-ignored(not-premain)";
        }

        // 清单未算完前不得 refuse。只在确实不洁净且 opt-in 时才等待（有界）。
        if (requested == Mode.REFUSE && premain && verdict == Verdict.UNCLEAN
                && !manifest.done()) {
            AgentLog.infoAlways("startup.integrity refuse-wait why=manifest-pending"
                    + " timeoutMs=" + REFUSE_WAIT_MILLIS);
            boolean done = ModJarManifest.awaitDone(REFUSE_WAIT_MILLIS);
            manifest = ModJarManifest.snapshot();
            if (!done || !manifest.done()) {
                effective = Mode.OBSERVE;
                reason = "refuse-skipped(manifest-pending)";
            }
        }

        State state = build(requested, effective, verdict, attribution, manifest, reason);
        publish(state);
        STATE.set(state);
        AgentLog.infoAlways("startup.integrity " + state.describe()
                + " l0l1l2=on");
        MetricsLog.event("startup.integrity", "verdict=" + state.verdict()
                + " mode=" + effective.name().toLowerCase(java.util.Locale.ROOT)
                + " unknown=" + state.unknownAtSnapshot()
                + " manifestDone=" + state.manifestDone());
        watchManifestCompletion();
        if (refuseAllowed(requested, verdict, premain, state.manifestDone())
                && state.effectiveMode() == Mode.REFUSE) {
            AgentLog.warn("startup.integrity refuse unknownAtSnapshot="
                    + state.unknownAtSnapshot()
                    + " action=abort-startup（refuse 是 opt-in；未调用 System.exit/halt）");
            throw new RefusedException("star_sword startup integrity refused: "
                    + "unclean-start unknown=" + state.unknownAtSnapshot()
                    + " (startupintegrity=refuse, opt-in)");
        }
        return state;
    }

    private static State build(Mode requested,
                               Mode effective,
                               Verdict verdict,
                               TransformerAttribution.Snapshot attribution,
                               ModJarManifest.Snapshot manifest,
                               String reason) {
        int unknown = attribution == null ? 0 : attribution.unknown();
        String s3;
        if (verdict == Verdict.UNCLEAN) {
            s3 = "unavailable(unclean-start)";
        } else if (verdict == Verdict.UNKNOWN) {
            s3 = "unavailable(attribution-unavailable)";
        } else {
            s3 = "baseline-ready";
        }
        return new State(requested, effective, verdict, unknown,
                attribution != null && attribution.available(),
                TransformerAttribution.describe(attribution),
                manifest != null && manifest.done(),
                manifest == null ? 0 : manifest.jars(),
                manifest == null ? 0 : manifest.cacheHits(),
                manifest == null ? 0 : manifest.errors(),
                manifest == null ? 0L : manifest.tookMs(),
                s3, reason, System.currentTimeMillis());
    }

    /** 发布跨类加载器事实；单个属性失败不影响其它属性。 */
    private static void publish(State state) {
        set(PROP_VERDICT, state.verdict().name());
        set(PROP_EFFECTIVE_MODE, state.effectiveMode().name().toLowerCase(java.util.Locale.ROOT));
        set(PROP_UNKNOWN, Integer.toString(state.unknownAtSnapshot()));
        set(PROP_ATTRIBUTION, state.attribution());
        set(PROP_MANIFEST, state.manifestDone() ? "done" : "pending");
        set(PROP_S3, state.s3());
        set(PROP_REASON, state.reason() == null ? "" : state.reason());
        setManifestProperties(state);
    }

    private static void setManifestProperties(State state) {
        ModJarManifest.Snapshot current = ModJarManifest.snapshot();
        boolean done = state.manifestDone() || (current != null && current.done());
        int jars = current != null && current.done() ? current.jars() : state.manifestJars();
        int cacheHits = current != null && current.done()
                ? current.cacheHits() : state.manifestCacheHits();
        int errors = current != null && current.done()
                ? current.errors() : state.manifestErrors();
        long tookMs = current != null && current.done()
                ? current.tookMs() : state.manifestTookMs();
        set(PROP_MANIFEST_DONE, done ? "1" : "0");
        set(PROP_MANIFEST_JARS, Integer.toString(jars));
        set(PROP_MANIFEST_CACHE_HIT, Integer.toString(cacheHits));
        set(PROP_MANIFEST_ERRORS, Integer.toString(errors));
        set(PROP_MANIFEST_TOOK_MS, Long.toString(tookMs));
    }

    private static void set(String key, String value) {
        try {
            System.setProperty(key, value == null ? "" : value);
        } catch (Throwable ignored) {
            // 只影响状态展示，不影响判定
        }
    }

    /** 清单后台完成后再刷新一次属性（不阻塞主路径，不重算判定）。 */
    private static void watchManifestCompletion() {
        if (ModJarManifest.snapshot().done()) {
            return;
        }
        Thread watcher = new Thread(() -> {
            try {
                ModJarManifest.awaitDone(120_000L);
                State current = STATE.get();
                if (current == null) {
                    return;
                }
                ModJarManifest.Snapshot manifest = ModJarManifest.snapshot();
                State refreshed = new State(current.requestedMode(), current.effectiveMode(),
                        current.verdict(), current.unknownAtSnapshot(),
                        current.attributionAvailable(), current.attribution(),
                        manifest.done(), manifest.jars(), manifest.cacheHits(),
                        manifest.errors(), manifest.tookMs(), current.s3(), current.reason(),
                        current.atMillis());
                STATE.set(refreshed);
                set(PROP_MANIFEST, manifest.done() ? "done" : "pending");
                setManifestProperties(refreshed);
            } catch (Throwable t) {
                AgentLog.warn("startup.integrity manifest-refresh failed: "
                        + t.getClass().getSimpleName());
            }
        }, "star-sword-integrity-watch");
        watcher.setDaemon(true);
        watcher.start();
    }
}
