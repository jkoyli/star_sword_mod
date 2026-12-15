package cn.autoforged.star_sword_mod_1785589476.entry;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyBootstrap;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * <b>服务席位恢复（I1）</b>：只恢复“我方那一条” ModLauncher 服务席位。
 *
 * <p>背景：ModLauncher 在启动期把服务实现放进两张表：
 * <ul>
 *   <li>{@code Launcher.INSTANCE.transformationServicesHandler.serviceLookup}
 *       （{@code Map<String, TransformationServiceDecorator>}，ITransformationService）；</li>
 *   <li>{@code Launcher.INSTANCE.launchPlugins.plugins}
 *       （{@code Map<String, ILaunchPluginService>}）。</li>
 * </ul>
 * 对手可能在运行期把我们的条目从这两张表里拿掉。本类在启动时<b>捕获我方条目的
 * blueprint</b>（Map 对象、key、value、承载 Map 的字段），之后只把这一条 {@code put} 回去，
 * <b>绝不删除/改写别人的条目</b>。
 *
 * <p>恢复顺序：
 * <ol>
 *   <li>保存的 Map 引用仍可用：{@code map.put(key, savedValue)}；</li>
 *   <li>承载 Map 的字段被整体换掉 / 为 null：用 {@code sun.misc.Unsafe}
 *       （{@code theUnsafe} + {@code objectFieldOffset/putObject}）把保存的 Map 引用写回字段；</li>
 *   <li>类/字段不可用（离线、无 ModLauncher、模块访问被拒）：返回
 *       {@code reason=unavailable}，不抛异常、不误报成功。</li>
 * </ol>
 *
 * <p><b>退避</b>：同一席位 60s 内第 3 次被摘进入 {@code contested}；退避曲线
 * 15s → 60s → 300s（之后保持 300s）。退避期内不再重加；5 分钟无新的摘除后清除
 * contested。所有恢复动作都有退避，不存在 5s 热循环。
 *
 * <p><b>strip-foreign（消耗战，默认关闭）</b>：只有显式系统属性
 * {@code -Dstar_sword.seatguard.targets=<逗号分隔 service 或 provider 类名>} 非空，
 * 且档位为 {@code strip-foreign} 时，才按<b>精确匹配</b>摘除外来条目；永不摘自己，
 * 永不删除整个 Map。没有 targets 时 strip-foreign 等同于只重加我方。
 *
 * <p>纯 JDK：不 import 任何 Minecraft / Forge 类。默认通过反射探测 ModLauncher，
 * 可用 {@code -Dstar_sword.seatguard.probe=off} 关闭（离线测试用）。
 */
public final class SeatGuardRuntime {

    /** 本模组包前缀（判断“我方席位”）。 */
    public static final String SELF_PREFIX = "cn.autoforged.star_sword_mod_1785589476.";
    /** 3-0/3-2：早期服务 companion jar 的包前缀（我方 ITS 席位，不得当外来席位摘掉）。 */
    public static final String SELF_EARLY_PREFIX = "cn.autoforged.star_sword_early.";

    /** 档位覆盖（PolicyBootstrap 未启动时使用）。 */
    public static final String PROP_MODE = "star_sword.seatguard";
    /** tick 内部节流间隔（毫秒）。 */
    public static final String PROP_INTERVAL_MS = "star_sword.seatguard.ms";
    /** 关闭反射探测（测试用）。 */
    public static final String PROP_PROBE = "star_sword.seatguard.probe";
    /** strip-foreign 的目标（逗号分隔 service / provider 精确类名）。 */
    public static final String PROP_TARGETS = "star_sword.seatguard.targets";
    /** 日志文件覆盖（与 PolicyStore 一致）。 */
    public static final String PROP_LOG = "star_sword.policy.log";

    public static final long DEFAULT_INTERVAL_MS = 5_000L;
    /** 60 秒内第 3 次被摘 ⇒ contested。 */
    public static final long CONTEST_WINDOW_MS = 60_000L;
    /** 5 分钟无新摘除 ⇒ 清除 contested。 */
    public static final long CONTEST_CLEAR_MS = 300_000L;
    /** 退避曲线：15s → 60s → 300s（之后保持 300s）。 */
    public static final long[] BACKOFF_MS = {15_000L, 60_000L, 300_000L};
    /** 非 contested 的恢复失败也退避，避免 5s 热循环。 */
    public static final long FAIL_BACKOFF_MS = 15_000L;

    public static final String DEFAULT_LOG = "logs/star_sword_policy.log";
    public static final String KIND_ITS = "its";
    public static final String KIND_LPS = "lps";

    public static final String MODE_OFF = "off";
    public static final String MODE_READD_OWN = "readd-own";
    public static final String MODE_STRIP_FOREIGN = "strip-foreign";

    private static final Object LOCK = new Object();

    private static final String WARN_PREFIX = "[star_sword:seatguard] WARN ";

    // ---- 测试注入 -----------------------------------------------------------

    private static SeatBackend backendOverride;
    private static LongSupplier clockOverride;
    private static Consumer<String> logSinkOverride;
    private static String modeOverride;
    private static long intervalOverride;

    private static Engine ENGINE;

    private SeatGuardRuntime() {
    }

    // ===================== 公开类型 =====================

    /** 档位。未知值按 {@link #READD_OWN} 处理（保守：只重加自己）。 */
    public enum Mode {
        OFF,
        READD_OWN,
        STRIP_FOREIGN;

        static Mode parse(String raw) {
            String value = raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
            if (MODE_OFF.equals(value)) {
                return OFF;
            }
            if (MODE_STRIP_FOREIGN.equals(value)) {
                return STRIP_FOREIGN;
            }
            return READD_OWN;
        }
    }

    /**
     * 我方席位 blueprint：只保存恢复所需的最小引用。
     *
     * @param kind      {@code its} / {@code lps}
     * @param service   Map 的 key（服务名，日志用）
     * @param provider  value 的 service 类名（日志 / 归属判定）
     * @param map       捕获时的 Map 对象
     * @param key       Map key
     * @param value     Map value（我们自己那一条）
     * @param mapField  承载 Map 的字段（{@code serviceLookup} / {@code plugins}，可为 null）
     * @param holder    字段所在对象（可为 null）
     */
    public record Seat(String kind,
                       String service,
                       String provider,
                       Map<Object, Object> map,
                       Object key,
                       Object value,
                       Field mapField,
                       Object holder) {

        public Seat {
            kind = kind == null || kind.isBlank() ? KIND_ITS : kind;
            service = service == null ? "" : service;
            provider = provider == null ? "" : provider;
        }

        /** 日志标签：优先服务名，缺失时退到 provider。 */
        public String label() {
            return !service.isBlank() ? service : provider;
        }
    }

    /** 外来席位（仅用于 strip-foreign；只保存精确删除所需引用）。 */
    public record ForeignSeat(String kind,
                              String service,
                              String provider,
                              Map<Object, Object> map,
                              Object key) {

        public ForeignSeat {
            kind = kind == null || kind.isBlank() ? KIND_ITS : kind;
            service = service == null ? "" : service;
            provider = provider == null ? "" : provider;
        }
    }

    /** 一次探测的结果；{@code available=false} 时 {@code reason} 说明原因。 */
    public record Capture(boolean available, String reason,
                          List<Seat> ownSeats, List<ForeignSeat> foreignSeats) {

        public Capture {
            reason = reason == null ? "" : reason;
            ownSeats = ownSeats == null ? List.of() : List.copyOf(ownSeats);
            foreignSeats = foreignSeats == null ? List.of() : List.copyOf(foreignSeats);
        }

        public static Capture unavailable(String reason) {
            return new Capture(false, reason, List.of(), List.of());
        }
    }

    /** {@link #readdNow()} 的结果。 */
    public record ReadResult(boolean ok, String reason, String service, long ms) {

        public ReadResult {
            reason = reason == null ? "" : reason;
            service = service == null ? "" : service;
            ms = Math.max(0L, ms);
        }

        public String summary() {
            return "ok=" + (ok ? 1 : 0)
                    + " service=" + (service.isEmpty() ? "-" : service)
                    + " reason=" + (reason.isEmpty() ? "-" : reason)
                    + " ms=" + ms;
        }
    }

    /**
     * 席位读写后端：只负责“捕获 blueprint”。重加 / 移除的 Map/Unsafe 细节由本类统一处理，
     * 这样离线测试可以用普通 Map 完整覆盖状态机。
     */
    public interface SeatBackend {
        String name();

        Capture capture();
    }

    // ===================== 静态入口（native 反射调用） =====================

    /** 按内部节流检查一次；native 每 5s 调一次，重复调用幂等。 */
    public static void tick() {
        synchronized (LOCK) {
            Engine engine = engine();
            long now = engine.now();
            long interval = engine.intervalMs();
            if (engine.lastTickMs != Long.MIN_VALUE
                    && now >= engine.lastTickMs
                    && now - engine.lastTickMs < interval) {
                return;
            }
            engine.lastTickMs = now;

            Mode mode = engine.mode();
            if (mode == Mode.OFF) {
                return;
            }
            engine.ensureCaptured(now);
            if (!engine.available) {
                return;
            }
            if (mode == Mode.STRIP_FOREIGN) {
                engine.stripForeign();
            }
            for (Seat seat : engine.ownSeats) {
                engine.tickSeat(seat, now);
            }
        }
    }

    /** 立即尝试恢复所有缺失的我方席位；返回聚合结果。 */
    public static ReadResult readdNow() {
        synchronized (LOCK) {
            Engine engine = engine();
            long now = engine.now();
            engine.ensureCaptured(now);
            if (!engine.available) {
                String detail = engine.captureReason.isBlank()
                        ? "unavailable" : engine.captureReason;
                engine.log("seatguard.readd.fail service=- reason=" + oneLine(detail));
                ReadResult result = new ReadResult(false, "unavailable", "", 0L);
                engine.lastRead = result;
                return result;
            }
            if (engine.ownSeats.isEmpty()) {
                engine.log("seatguard.readd.fail service=- reason=no-seat");
                ReadResult result = new ReadResult(false, "no-seat", "", 0L);
                engine.lastRead = result;
                return result;
            }
            long start = now;
            boolean attempted = false;
            boolean allOk = true;
            String firstReason = "";
            String firstService = "";
            String lastService = "";
            for (Seat seat : engine.ownSeats) {
                if (engine.isPresent(seat)) {
                    lastService = seat.label();
                    continue;
                }
                attempted = true;
                ReadResult one = engine.readdSeat(seat, now);
                if (!one.ok()) {
                    allOk = false;
                    if (firstReason.isEmpty()) {
                        firstReason = one.reason();
                        firstService = one.service();
                    }
                } else {
                    lastService = one.service();
                }
            }
            long took = Math.max(0L, engine.now() - start);
            ReadResult result = attempted
                    ? new ReadResult(allOk, allOk ? "" : firstReason,
                            allOk ? lastService : firstService, took)
                    : new ReadResult(true, "present",
                            engine.ownSeats.isEmpty() ? "" : engine.ownSeats.get(0).label(), took);
            engine.lastRead = result;
            return result;
        }
    }

    /**
     * native 侧 void 入口：调用 {@link #readdNow()} 并保存结果。
     * 保留 {@code ()V} 签名，避免 native 侧为返回值额外处理 JNI 对象。
     */
    public static void readdNowV() {
        readdNow();
    }

    /** 可选 daemon 兜底线程；native 也会调 {@link #tick()}，两者都幂等。 */
    public static void start() {
        synchronized (LOCK) {
            Engine engine = engine();
            if (engine.running) {
                return;
            }
            engine.running = true;
            Thread worker = new Thread(() -> {
                while (engine.running) {
                    try {
                        tick();
                    } catch (Throwable ignored) {
                        // 兜底线程不允许因单次异常退出。
                    }
                    try {
                        Thread.sleep(Math.max(250L, Math.min(engine.intervalMs(), 1_000L)));
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }, "star-sword-seatguard");
            worker.setDaemon(true);
            engine.thread = worker;
            worker.start();
        }
    }

    /** 幂等停止兜底线程（不改变席位状态）。 */
    public static void stop() {
        Engine engine;
        Thread worker;
        synchronized (LOCK) {
            engine = ENGINE;
            if (engine == null) {
                return;
            }
            engine.running = false;
            worker = engine.thread;
            engine.thread = null;
        }
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join(1_000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    /** 状态行，例如 {@code seatguard=readd(3)} / {@code seatguard=contested(7,backoffMs=60000)}。 */
    public static String statusLine() {
        synchronized (LOCK) {
            Engine engine = engine();
            Mode mode = engine.mode();
            if (mode == Mode.OFF) {
                return "seatguard=off";
            }
            engine.ensureCaptured(engine.now());
            if (!engine.available) {
                return "seatguard=unavailable";
            }
            int maxLevel = 0;
            long maxBackoff = 0L;
            for (SeatState state : engine.states.values()) {
                if (state.contested && state.level > maxLevel) {
                    maxLevel = state.level;
                    maxBackoff = state.backoffMs;
                }
            }
            if (maxLevel > 0) {
                return "seatguard=contested(" + engine.totalReadds
                        + ",backoffMs=" + maxBackoff + ")";
            }
            if (mode == Mode.STRIP_FOREIGN) {
                return "seatguard=strip-foreign(readd=" + engine.totalReadds
                        + ",stripped=" + engine.totalStrip + ")";
            }
            return "seatguard=readd(" + engine.totalReadds + ")";
        }
    }

    /** 给 I2 心跳：{@code ok} / {@code missing}。没有可用 blueprint 时保守返回 missing。 */
    public static String heartbeatSeat() {
        synchronized (LOCK) {
            Engine engine = engine();
            engine.ensureCaptured(engine.now());
            if (!engine.available) {
                return "missing";
            }
            for (Seat seat : engine.ownSeats) {
                if (!engine.isPresent(seat)) {
                    return "missing";
                }
            }
            return "ok";
        }
    }

    // ---- 给 native / 状态面用的只读计数 -------------------------------------

    /** {@code ok} / {@code missing} / {@code unknown}（无 ModLauncher / 尚无 blueprint）。 */
    public static String seatState() {
        synchronized (LOCK) {
            Engine engine = engine();
            engine.ensureCaptured(engine.now());
            if (!engine.available) {
                return "unknown";
            }
            for (Seat seat : engine.ownSeats) {
                if (!engine.isPresent(seat)) {
                    return "missing";
                }
            }
            return "ok";
        }
    }

    /** 累计成功重加次数。 */
    public static long readdCount() {
        synchronized (LOCK) {
            return engine().totalReadds;
        }
    }

    /** 累计进入/升级 contested 的次数（按席位计）。 */
    public static long contestedCount() {
        synchronized (LOCK) {
            return engine().totalContested;
        }
    }

    /** 累计摘除的外来条目数（仅 strip-foreign 有 targets 时可能非 0）。 */
    public static long strippedCount() {
        synchronized (LOCK) {
            return engine().totalStrip;
        }
    }

    /** 最近一次 {@link #readdNow()} 的结果（诊断用）。 */
    public static ReadResult lastReadResult() {
        synchronized (LOCK) {
            return engine().lastRead;
        }
    }

    // ===================== 测试钩子 =====================

    /** 完全重置单例并注入 fake backend / clock / log sink（离线确定性测试）。 */
    public static void resetForTest(SeatBackend backend, LongSupplier clock, Consumer<String> sink) {
        resetForTest(backend, clock, sink, null, 0L);
    }

    /** 测试重置；{@code mode=null} 表示仍按 PolicyBootstrap / 系统属性解析。 */
    public static void resetForTest(SeatBackend backend, LongSupplier clock, Consumer<String> sink,
                                    String mode, long intervalMs) {
        stop();
        synchronized (LOCK) {
            ENGINE = null;
            backendOverride = backend;
            clockOverride = clock;
            logSinkOverride = sink;
            modeOverride = mode;
            intervalOverride = intervalMs > 0L ? intervalMs : 0L;
        }
    }

    /** 清除测试注入，恢复生产探测（不启动任何线程）。 */
    public static void clearTestOverrides() {
        stop();
        synchronized (LOCK) {
            ENGINE = null;
            backendOverride = null;
            clockOverride = null;
            logSinkOverride = null;
            modeOverride = null;
            intervalOverride = 0L;
        }
    }

    // ===================== 引擎实现 =====================

    private static Engine engine() {
        // 调用方统一持有 LOCK。
        if (ENGINE == null) {
            SeatBackend backend = backendOverride != null ? backendOverride : defaultBackend();
            LongSupplier clock = clockOverride != null ? clockOverride : System::currentTimeMillis;
            Consumer<String> sink = logSinkOverride != null
                    ? logSinkOverride : SeatGuardRuntime::appendFile;
            ENGINE = new Engine(backend, clock, sink);
        }
        return ENGINE;
    }

    private static SeatBackend defaultBackend() {
        try {
            String probe = System.getProperty(PROP_PROBE, "");
            if (probe != null && "off".equalsIgnoreCase(probe.trim())) {
                return new UnavailableBackend("probe-off");
            }
        } catch (Throwable ignored) {
            // 属性读不到时仍尝试探测；失败会返回 unavailable。
        }
        return new LauncherSeatBackend();
    }

    /** 从 PolicyBootstrap 快照优先读档位；否则系统属性；否则默认 readd-own。 */
    private static String resolveModeRaw() {
        try {
            PolicyRuntime runtime = PolicyBootstrap.get();
            if (runtime != null) {
                PolicyRuntime.Snapshot snapshot = runtime.snapshot();
                if (snapshot != null) {
                    String value = snapshot.value("seatguard");
                    if (value != null && !value.isBlank()) {
                        return value;
                    }
                }
            }
        } catch (Throwable ignored) {
            // PolicyBootstrap 可能尚未启动 / 类缺失：回落到系统属性。
        }
        try {
            String value = System.getProperty(PROP_MODE);
            if (value != null && !value.isBlank()) {
                return value;
            }
        } catch (Throwable ignored) {
            // 受限环境读不到属性。
        }
        return MODE_READD_OWN;
    }

    private static final class Engine {

        private final SeatBackend backend;
        private final LongSupplier clock;
        private final Consumer<String> sink;

        private boolean captured;
        private boolean available;
        private String captureReason = "";
        private long lastCaptureAttemptMs = Long.MIN_VALUE;
        private String lastCaptureLogReason = "";
        private List<Seat> ownSeats = List.of();
        private List<ForeignSeat> foreignSeats = List.of();
        private final Map<Seat, SeatState> states = new IdentityHashMap<>();

        private long lastTickMs = Long.MIN_VALUE;
        private long totalReadds;
        private long totalMissing;
        private long totalContested;
        private long totalStrip;
        private long totalReaddFails;
        private ReadResult lastRead = new ReadResult(false, "idle", "", 0L);

        private volatile boolean running;
        private Thread thread;

        Engine(SeatBackend backend, LongSupplier clock, Consumer<String> sink) {
            this.backend = backend == null ? new UnavailableBackend("no-backend") : backend;
            this.clock = clock == null ? System::currentTimeMillis : clock;
            this.sink = sink;
        }

        long now() {
            try {
                return clock.getAsLong();
            } catch (Throwable ignored) {
                return System.currentTimeMillis();
            }
        }

        long intervalMs() {
            if (intervalOverride > 0L) {
                return intervalOverride;
            }
            try {
                String raw = System.getProperty(PROP_INTERVAL_MS);
                if (raw != null && !raw.isBlank()) {
                    long value = Long.parseLong(raw.trim());
                    if (value > 0L) {
                        return value;
                    }
                }
            } catch (Throwable ignored) {
                // 非法值用默认。
            }
            return DEFAULT_INTERVAL_MS;
        }

        Mode mode() {
            return Mode.parse(modeOverride != null ? modeOverride : resolveModeRaw());
        }

        void ensureCaptured(long now) {
            if (captured && available) {
                return;
            }
            long interval = intervalMs();
            if (captured && lastCaptureAttemptMs != Long.MIN_VALUE
                    && now >= lastCaptureAttemptMs
                    && now - lastCaptureAttemptMs < interval) {
                return;
            }
            captured = true;
            lastCaptureAttemptMs = now;
            Capture capture;
            try {
                capture = backend.capture();
            } catch (Throwable throwable) {
                capture = Capture.unavailable(shortError(throwable));
            }
            if (capture == null) {
                capture = Capture.unavailable("null-capture");
            }
            available = capture.available() && !capture.ownSeats().isEmpty();
            captureReason = capture.available()
                    ? (capture.ownSeats().isEmpty() ? "no-own-seat" : capture.reason())
                    : capture.reason();
            ownSeats = capture.ownSeats();
            foreignSeats = capture.foreignSeats();
            states.clear();
            for (Seat seat : ownSeats) {
                states.put(seat, new SeatState());
            }
            if (!available && !captureReason.equals(lastCaptureLogReason)) {
                lastCaptureLogReason = captureReason;
                log("seatguard.capture.fail reason="
                        + oneLine(captureReason.isBlank() ? "unavailable" : captureReason));
            }
        }

        void tickSeat(Seat seat, long now) {
            SeatState state = states.get(seat);
            if (state == null) {
                state = new SeatState();
                states.put(seat, state);
            }

            if (isPresent(seat)) {
                state.missing = false;
                state.missingSince = 0L;
                maybeClearContested(seat, state, now);
                return;
            }

            if (!state.missing) {
                state.missing = true;
                state.missingSince = now;
                state.lastStripMs = now;
                totalMissing++;
                state.stripTimes.add(now);
                prune(state.stripTimes, now - CONTEST_WINDOW_MS);
                log("seatguard.missing service=" + oneLine(seat.label()));

                if (!state.contested) {
                    if (state.stripTimes.size() >= 3) {
                        state.contested = true;
                        state.level = 1;
                        state.backoffMs = BACKOFF_MS[0];
                        state.backoffUntil = now + state.backoffMs;
                        totalContested++;
                        log("seatguard.contested service=" + oneLine(seat.label())
                                + " level=1 backoffMs=" + state.backoffMs);
                    }
                } else {
                    int next = Math.min(BACKOFF_MS.length, state.level + 1);
                    state.level = next;
                    state.backoffMs = BACKOFF_MS[next - 1];
                    state.backoffUntil = now + state.backoffMs;
                    totalContested++;
                    log("seatguard.contested service=" + oneLine(seat.label())
                            + " level=" + next + " backoffMs=" + state.backoffMs);
                }
            }

            maybeClearContested(seat, state, now);

            if (now < state.backoffUntil) {
                return;
            }

            ReadResult result = readdSeat(seat, now);
            if (result.ok()) {
                state.missing = false;
                state.missingSince = 0L;
                state.backoffUntil = 0L;
                state.failTimes.clear();
                return;
            }

            state.failTimes.add(now);
            prune(state.failTimes, now - CONTEST_WINDOW_MS);
            if (!state.contested && state.failTimes.size() >= 3) {
                state.contested = true;
                state.level = 1;
                state.backoffMs = BACKOFF_MS[0];
                totalContested++;
                log("seatguard.contested service=" + oneLine(seat.label())
                        + " level=1 backoffMs=" + state.backoffMs);
            }
            state.backoffUntil = now + (state.contested ? state.backoffMs : FAIL_BACKOFF_MS);
        }

        void maybeClearContested(Seat seat, SeatState state, long now) {
            if (!state.contested || state.lastStripMs <= 0L) {
                return;
            }
            if (now - state.lastStripMs < CONTEST_CLEAR_MS) {
                return;
            }
            state.contested = false;
            state.level = 0;
            state.backoffMs = 0L;
            state.backoffUntil = 0L;
            state.stripTimes.clear();
            state.failTimes.clear();
            log("seatguard.clear service=" + oneLine(seat.label())
                    + " reason=quiet-" + CONTEST_CLEAR_MS + "ms");
        }

        ReadResult readdSeat(Seat seat, long now) {
            long start = now;
            String failReason = tryReadd(seat);
            long took = Math.max(0L, now() - start);
            String label = seat.label();
            if (failReason.isEmpty()) {
                totalReadds++;
                log("seatguard.readd ok=1 service=" + oneLine(label) + " ms=" + took);
                ReadResult result = new ReadResult(true, "", label, took);
                lastRead = result;
                return result;
            }
            totalReaddFails++;
            log("seatguard.readd.fail service=" + oneLine(label)
                    + " reason=" + oneLine(failReason));
            ReadResult result = new ReadResult(false, failReason, label, took);
            lastRead = result;
            return result;
        }

        /**
         * 只重加自己那一条：
         * 1) 字段仍指向保存的 Map / 没有字段 ⇒ 直接 put；
         * 2) 字段被换掉或为 null ⇒ Unsafe 把保存的 Map 引用写回字段；
         * 3) 任何不可用路径返回短 reason，不误报成功。
         */
        private String tryReadd(Seat seat) {
            Map<Object, Object> saved = seat.map();
            if (saved == null) {
                return "unavailable-map";
            }

            boolean fieldReadable = false;
            Object fieldValue = null;
            if (seat.mapField() != null && seat.holder() != null) {
                try {
                    Field field = seat.mapField();
                    if (!field.canAccess(seat.holder())) {
                        field.setAccessible(true);
                    }
                    fieldValue = field.get(seat.holder());
                    fieldReadable = true;
                } catch (Throwable throwable) {
                    return "field-unreadable:" + shortError(throwable);
                }
            }

            Map<Object, Object> target = saved;
            if (fieldReadable) {
                if (!(fieldValue instanceof Map) || fieldValue != saved) {
                    if (!unsafeWriteMap(seat, saved)) {
                        return "unsafe-unavailable";
                    }
                    target = saved;
                } else {
                    target = castMap(fieldValue);
                }
            }

            try {
                target.put(seat.key(), seat.value());
            } catch (Throwable throwable) {
                return "put-failed:" + shortError(throwable);
            }
            if (!entryMatches(target, seat.key(), seat.value())) {
                return "put-noop";
            }

            if (fieldReadable) {
                try {
                    Object after = seat.mapField().get(seat.holder());
                    if (after != saved) {
                        return "field-mismatch";
                    }
                } catch (Throwable throwable) {
                    return "field-verify-failed:" + shortError(throwable);
                }
            }
            return "";
        }

        boolean isPresent(Seat seat) {
            Map<Object, Object> current = currentMap(seat);
            if (current == null) {
                return false;
            }
            try {
                return entryMatches(current, seat.key(), seat.value());
            } catch (Throwable ignored) {
                return false;
            }
        }

        private Map<Object, Object> currentMap(Seat seat) {
            if (seat.mapField() != null && seat.holder() != null) {
                try {
                    Field field = seat.mapField();
                    if (!field.canAccess(seat.holder())) {
                        field.setAccessible(true);
                    }
                    Object value = field.get(seat.holder());
                    return value instanceof Map ? castMap(value) : null;
                } catch (Throwable ignored) {
                    // 字段不可读时按“缺失”处理，避免把无法验证的字段误报成 ok；
                    // 真正的恢复会走 tryReadd 的 field-unreadable 失败路径。
                    return null;
                }
            }
            return seat.map();
        }

        void stripForeign() {
            Set<String> targets = targets();
            if (targets.isEmpty()) {
                return;
            }
            for (ForeignSeat foreign : foreignSeats) {
                try {
                    if (isSelfClass(foreign.provider()) || isSelfClass(foreign.service())) {
                        continue;
                    }
                    if (!targets.contains(foreign.service())
                            && !targets.contains(foreign.provider())) {
                        continue;
                    }
                    Map<Object, Object> map = foreign.map();
                    if (map == null) {
                        continue;
                    }
                    if (!map.containsKey(foreign.key())) {
                        continue;
                    }
                    map.remove(foreign.key());
                    totalStrip++;
                    log("seatguard.strip.foreign service=" + oneLine(foreign.service())
                            + " provider=" + oneLine(foreign.provider()));
                } catch (Throwable ignored) {
                    // 单个外来条目失败不影响其他条目。
                }
            }
        }

        void log(String line) {
            try {
                Consumer<String> consumer = sink;
                if (consumer != null) {
                    consumer.accept(oneLine(line));
                }
            } catch (Throwable ignored) {
                // 日志失败静默：观测代码不能成为故障点。
            }
        }
    }

    private static final class SeatState {

        boolean missing;
        long missingSince;
        long lastStripMs;
        int level;
        boolean contested;
        long backoffUntil;
        long backoffMs;
        final List<Long> stripTimes = new ArrayList<>();
        final List<Long> failTimes = new ArrayList<>();
    }

    private static final class UnavailableBackend implements SeatBackend {

        private final String reason;

        UnavailableBackend(String reason) {
            this.reason = reason == null ? "unavailable" : reason;
        }

        @Override
        public String name() {
            return "unavailable";
        }

        @Override
        public Capture capture() {
            return Capture.unavailable(reason);
        }
    }

    /**
     * 默认后端：反射读 ModLauncher 的 Launcher INSTANCE。
     *
     * <p>只在捕获时触碰 ModLauncher 类；类/字段不存在都返回 unavailable，绝不抛异常。
     */
    private static final class LauncherSeatBackend implements SeatBackend {

        @Override
        public String name() {
            return "launcher";
        }

        @Override
        public Capture capture() {
            try {
                Class<?> launcherClass = Class.forName("cpw.mods.modlauncher.Launcher");
                Object launcher = readStatic(launcherClass, "INSTANCE");
                if (launcher == null) {
                    return Capture.unavailable("no-launcher-instance");
                }
                List<Seat> own = new ArrayList<>();
                List<ForeignSeat> foreign = new ArrayList<>();
                boolean anyMap = false;
                String reason = "";

                Object handler = readField(launcher, "transformationServicesHandler");
                if (handler != null) {
                    Field field = findField(handler.getClass(), "serviceLookup");
                    if (field != null) {
                        Object value = readField(handler, field);
                        if (value instanceof Map) {
                            anyMap = true;
                            collect(KIND_ITS, castMap(value), field, handler, own, foreign);
                        } else {
                            reason = "serviceLookup-not-map";
                        }
                    } else {
                        reason = "no-serviceLookup";
                    }
                } else {
                    reason = "no-transformationServicesHandler";
                }

                Object launchPlugins = readField(launcher, "launchPlugins");
                if (launchPlugins != null) {
                    Field field = findField(launchPlugins.getClass(), "plugins");
                    if (field != null) {
                        Object value = readField(launchPlugins, field);
                        if (value instanceof Map) {
                            anyMap = true;
                            collect(KIND_LPS, castMap(value), field, launchPlugins, own, foreign);
                        } else if (reason.isEmpty()) {
                            reason = "plugins-not-map";
                        }
                    } else if (reason.isEmpty()) {
                        reason = "no-plugins-field";
                    }
                } else if (reason.isEmpty()) {
                    reason = "no-launchPlugins";
                }

                if (!anyMap) {
                    return Capture.unavailable(reason.isEmpty() ? "no-fields" : reason);
                }
                if (own.isEmpty()) {
                    return Capture.unavailable("no-own-seat");
                }
                return new Capture(true, "", own, foreign);
            } catch (ClassNotFoundException notThere) {
                return Capture.unavailable("no-launcher");
            } catch (Throwable throwable) {
                return Capture.unavailable(shortError(throwable));
            }
        }

        private static void collect(String kind, Map<Object, Object> map, Field field,
                                    Object holder, List<Seat> own, List<ForeignSeat> foreign) {
            for (Map.Entry<Object, Object> entry : new ArrayList<>(map.entrySet())) {
                Object key = entry.getKey();
                Object value = entry.getValue();
                String service = key == null ? "" : String.valueOf(key);
                String provider = providerName(value);
                if (isSelfClass(provider) || isSelfClass(service)) {
                    own.add(new Seat(kind, service, provider, map, key, value, field, holder));
                } else {
                    foreign.add(new ForeignSeat(kind, service, provider, map, key));
                }
            }
        }

        private static String providerName(Object value) {
            if (value == null) {
                return "";
            }
            try {
                // TransformationServiceDecorator.getService() 在 ModLauncher 10.0.9 里是包私有，
                // 必须用 declaredMethod + setAccessible，不能只用 getMethod。
                Method getService = findMethod(value.getClass(), "getService");
                if (getService != null && getService.getParameterCount() == 0
                        && getService.getReturnType() != void.class) {
                    if (!getService.canAccess(value)) {
                        getService.setAccessible(true);
                    }
                    Object service = getService.invoke(value);
                    if (service != null) {
                        return service.getClass().getName();
                    }
                }
            } catch (Throwable ignored) {
                // 不是 decorator / 方法不可访问：退回 value 自身类名。
            }
            return value.getClass().getName();
        }

        private static Method findMethod(Class<?> type, String name) {
            Class<?> current = type;
            while (current != null) {
                for (Method method : current.getDeclaredMethods()) {
                    if (method.getName().equals(name) && method.getParameterCount() == 0) {
                        return method;
                    }
                }
                current = current.getSuperclass();
            }
            return null;
        }
    }

    // ===================== 反射 / Unsafe / 小工具 =====================

    private static Object readStatic(Class<?> type, String name) {
        Field field = findField(type, name);
        if (field == null) {
            return null;
        }
        try {
            if (!field.canAccess(null)) {
                field.setAccessible(true);
            }
            return field.get(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object readField(Object target, String name) {
        if (target == null) {
            return null;
        }
        Field field = findField(target.getClass(), name);
        if (field == null) {
            return null;
        }
        return readField(target, field);
    }

    private static Object readField(Object target, Field field) {
        try {
            if (!field.canAccess(target)) {
                field.setAccessible(true);
            }
            return field.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Field findField(Class<?> type, String name) {
        Class<?> current = type;
        while (current != null) {
            try {
                return current.getDeclaredField(name);
            } catch (NoSuchFieldException missing) {
                current = current.getSuperclass();
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static boolean isSelfClass(String className) {
        if (className == null) {
            return false;
        }
        String name = className.trim();
        return !name.isEmpty() && (name.startsWith(SELF_PREFIX)
                || name.startsWith(SELF_EARLY_PREFIX));
    }

    private static boolean entryMatches(Map<Object, Object> map, Object key, Object value) {
        try {
            return map.containsKey(key) && Objects.equals(map.get(key), value);
        } catch (Throwable ignored) {
            return false;
        }
    }

    @SuppressWarnings("unchecked")
    private static Map<Object, Object> castMap(Object value) {
        return (Map<Object, Object>) value;
    }

    private static Set<String> targets() {
        try {
            String raw = System.getProperty(PROP_TARGETS);
            if (raw == null || raw.isBlank()) {
                return Set.of();
            }
            Set<String> out = new LinkedHashSet<>();
            for (String part : raw.split(",")) {
                String trimmed = part.trim();
                if (!trimmed.isEmpty()) {
                    out.add(trimmed);
                }
            }
            return out;
        } catch (Throwable ignored) {
            return Set.of();
        }
    }

    private static void prune(List<Long> timestamps, long cutoff) {
        while (!timestamps.isEmpty() && timestamps.get(0) < cutoff) {
            timestamps.remove(0);
        }
    }

    private static String shortError(Throwable throwable) {
        if (throwable == null) {
            return "unknown";
        }
        String message = throwable.getMessage();
        String text = throwable.getClass().getSimpleName()
                + (message == null || message.isBlank() ? "" : ":" + message);
        return text.length() <= 120 ? text : text.substring(0, 120);
    }

    private static String oneLine(String raw) {
        String value = raw == null ? "" : raw;
        return value.replace('\r', ' ').replace('\n', ' ')
                .replace('"', '\'').trim();
    }

    private static Path logPath() {
        try {
            String override = System.getProperty(PROP_LOG);
            if (override != null && !override.isBlank()) {
                return Paths.get(override.trim());
            }
        } catch (Throwable ignored) {
            // 属性不可读时用默认路径。
        }
        return Paths.get(DEFAULT_LOG);
    }

    /** 追加一行 UTF-8 单行日志；任何失败静默。 */
    private static void appendFile(String line) {
        try {
            Path file = logPath().toAbsolutePath();
            Path parent = file.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            String stamp = Instant.now().toString();
            Files.writeString(file, stamp + " " + oneLine(line) + System.lineSeparator(),
                    StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND,
                    StandardOpenOption.WRITE);
        } catch (Throwable ignored) {
            // 日志不是关键路径。
        }
    }

    /** {@code sun.misc.Unsafe} 懒加载；不可用时所有写回干净失败。 */
    private static final class UnsafeAccess {

        private static final Object UNSAFE;
        private static final Method OBJECT_FIELD_OFFSET;
        private static final Method PUT_OBJECT;

        static {
            Object unsafe = null;
            Method offset = null;
            Method put = null;
            try {
                Class<?> type = Class.forName("sun.misc.Unsafe");
                Field field = type.getDeclaredField("theUnsafe");
                field.setAccessible(true);
                unsafe = field.get(null);
                offset = type.getMethod("objectFieldOffset", Field.class);
                put = type.getMethod("putObject", Object.class, long.class, Object.class);
            } catch (Throwable ignored) {
                unsafe = null;
                offset = null;
                put = null;
            }
            UNSAFE = unsafe;
            OBJECT_FIELD_OFFSET = offset;
            PUT_OBJECT = put;
        }

        private static boolean writeMap(Seat seat, Map<Object, Object> map) {
            if (UNSAFE == null || OBJECT_FIELD_OFFSET == null || PUT_OBJECT == null
                    || seat.mapField() == null || seat.holder() == null) {
                return false;
            }
            try {
                Object offset = OBJECT_FIELD_OFFSET.invoke(UNSAFE, seat.mapField());
                if (!(offset instanceof Long)) {
                    return false;
                }
                PUT_OBJECT.invoke(UNSAFE, seat.holder(), (Long) offset, map);
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }
    }

    private static boolean unsafeWriteMap(Seat seat, Map<Object, Object> map) {
        if (UnsafeAccess.writeMap(seat, map)) {
            return true;
        }
        try {
            System.err.println(WARN_PREFIX + "unsafe.unavailable");
        } catch (Throwable ignored) {
            // 静默。
        }
        return false;
    }

    /** 诊断保留：无 backend 时也可读。 */
    static int ownSeatCountForTest() {
        synchronized (LOCK) {
            return engine().ownSeats.size();
        }
    }

    /** 诊断保留：仅测试用。 */
    static List<Seat> ownSeatsForTest() {
        synchronized (LOCK) {
            return Collections.unmodifiableList(new ArrayList<>(engine().ownSeats));
        }
    }
}
