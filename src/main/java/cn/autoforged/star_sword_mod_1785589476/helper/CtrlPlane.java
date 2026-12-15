package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.dispatch.NativeCmdClient;

import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * <b>控制面薄视图</b>：把 native 的 {@code ctrl.*} 命令通道包装成“模式 + 快照”。
 *
 * <p>权威值始终在 native（{@code config/star_sword/mechanic.state.tsv}）。本类<b>不缓存</b>独立
 * 写值：后台 daemon 线程每 2 秒发一次 {@code ctrl.dump}，面板打开时再强制 {@link #refresh()}；
 * Java 侧只保留“最近一次 dump 的快照”，用于显示（{@link #snapshotBool(String)} /
 * {@link #snapshotNumber(String)}）。危险命令的执行闸门由 native 按同一份权威状态表判定，
 * Java 侧不参与编辑准入。
 *
 * <h2>模式</h2>
 * <ul>
 *   <li>{@link Mode#NATIVE}：最近一次 {@code ctrl.dump} 成功且不超过 5 秒；</li>
 *   <li>{@link Mode#DEGRADED}：命令超时 / 最近失败，退回既有 Java 实现并打标记；</li>
 *   <li>{@link Mode#JAVA_FALLBACK}：{@code -Dstar_sword.ctrl=off} 或 native 状态文件不存在。</li>
 * </ul>
 *
 * <p>写路径 {@link #setBool(String, boolean)} / {@link #setNumber(String, double)} 只负责发
 * {@code ctrl.set} 并最多等 {@value #DEFAULT_TIMEOUT_MS}ms（可用
 * {@code -Dstar_sword.ctrl.timeoutMs} 覆盖，测试用）；写成功后的 Java 状态同步由
 * {@link MechanicRegistry} 在<b>同一条命令路径</b>里完成，面板/服务端不得绕过本类直接写状态。
 *
 * <p>本类刻意不依赖 Minecraft，可直接离线单测。
 */
public final class CtrlPlane {

    /** 关闭控制面：{@code off} / {@code false} / {@code 0} 都视为关闭。 */
    public static final String PROP_ENABLED = "star_sword.ctrl";
    /** native 权威状态文件路径。 */
    public static final String PROP_STATE = "star_sword.ctrl.state";
    /** 单条 ctrl 命令的等待上限（毫秒）。 */
    public static final String PROP_TIMEOUT_MS = "star_sword.ctrl.timeoutMs";
    /** 状态文件默认位置（native 写，Java 只读存在性）。 */
    public static final String DEFAULT_STATE = "config/star_sword/mechanic.state.tsv";
    /** 默认等待上限：与协议一致（500ms）。 */
    public static final long DEFAULT_TIMEOUT_MS = 500L;
    /** 快照保鲜期：超过 5 秒不再算 native。 */
    public static final long NATIVE_FRESH_MS = 5_000L;
    /** 后台 dump 周期。 */
    public static final long DUMP_INTERVAL_MS = 2_000L;
    /** 失败/超时日志限频。 */
    private static final long FAILURE_LOG_INTERVAL_MS = 5_000L;

    /** 控制面模式。 */
    public enum Mode {
        /** native 权威可用（最近一次 dump 成功且 <5s）。 */
        NATIVE,
        /** 命令超时 / 最近失败：退回 Java 实现并标记。 */
        DEGRADED,
        /** 显式关闭或没有 native 状态文件：完全走既有 Java 实现。 */
        JAVA_FALLBACK
    }

    /** 快照里的一项（bool 与 num 共用；用 {@link #isBool()} 区分）。 */
    public static final class Item {
        public final String id;
        public final boolean isBool;
        public final boolean boolValue;
        public final double numberValue;
        public final long updatedAtMs;
        public final String by;

        Item(String id, boolean isBool, boolean boolValue, double numberValue,
             long updatedAtMs, String by) {
            this.id = id;
            this.isBool = isBool;
            this.boolValue = boolValue;
            this.numberValue = numberValue;
            this.updatedAtMs = updatedAtMs;
            this.by = by == null ? "" : by;
        }

        public boolean isBool() {
            return this.isBool;
        }

        public boolean bool() {
            return this.boolValue;
        }

        public double number() {
            return this.numberValue;
        }
    }

    /** 一次 {@code ctrl.dump} 的不可变快照。 */
    public static final class Snapshot {
        public final int version;
        public final long pid;
        public final int count;
        /** native 侧的采样时间（毫秒）。 */
        public final long atMs;
        private final Map<String, Item> items;

        Snapshot(int version, long pid, int count, long atMs, Map<String, Item> items) {
            this.version = version;
            this.pid = pid;
            this.count = count;
            this.atMs = atMs;
            this.items = Collections.unmodifiableMap(new LinkedHashMap<>(items));
        }

        public Item item(String id) {
            return id == null ? null : this.items.get(id);
        }

        public Map<String, Item> items() {
            return this.items;
        }
    }

    private static final Object BACKGROUND_LOCK = new Object();
    private static final Object DUMP_LOCK = new Object();

    private static volatile Snapshot snapshot;
    private static volatile long lastDumpOkAt;
    private static volatile long lastFailureAt;
    private static volatile boolean degraded;
    private static volatile long lastFailureLogAt;

    private static volatile boolean backgroundStarted;
    private static volatile ScheduledExecutorService background;
    /** 成功 dump 后的快照监听者（1-3：ControlMirror 用它把 native 权威值推到执行层）。 */
    private static final CopyOnWriteArrayList<Consumer<Snapshot>> LISTENERS =
            new CopyOnWriteArrayList<>();

    private CtrlPlane() {
    }

    // ===================== 配置 / 模式 =====================

    public static boolean enabled() {
        String raw = System.getProperty(PROP_ENABLED, "true");
        if (raw == null) {
            return true;
        }
        String value = raw.trim();
        return !("off".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)
                || "0".equals(value) || "no".equalsIgnoreCase(value)
                || "disabled".equalsIgnoreCase(value));
    }

    public static Path stateFile() {
        String raw = System.getProperty(PROP_STATE, DEFAULT_STATE);
        if (raw == null || raw.isBlank()) {
            raw = DEFAULT_STATE;
        }
        return Paths.get(raw);
    }

    /** native 状态文件是否存在（不解析内容：Java 不缓存权威值）。 */
    public static boolean stateFileExists() {
        try {
            return Files.isRegularFile(stateFile());
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 单条 ctrl 命令的等待上限（毫秒）。 */
    public static long timeoutMs() {
        String raw = System.getProperty(PROP_TIMEOUT_MS);
        if (raw == null || raw.isBlank()) {
            return DEFAULT_TIMEOUT_MS;
        }
        try {
            long value = Long.parseLong(raw.trim());
            return Math.max(1L, Math.min(value, 60_000L));
        } catch (NumberFormatException ignored) {
            return DEFAULT_TIMEOUT_MS;
        }
    }

    public static Mode mode() {
        if (!enabled()) {
            return Mode.JAVA_FALLBACK;
        }
        Snapshot current = snapshot;
        boolean fresh = current != null
                && (System.currentTimeMillis() - lastDumpOkAt) < NATIVE_FRESH_MS;
        if (fresh && !degraded) {
            return Mode.NATIVE;
        }
        if (degraded) {
            return Mode.DEGRADED;
        }
        if (!stateFileExists()) {
            return Mode.JAVA_FALLBACK;
        }
        // 状态文件在，但本进程还没成功 dump 过：等第一次 dump（面板打开会立即 refresh）。
        return Mode.DEGRADED;
    }

    public static boolean isNative() {
        return mode() == Mode.NATIVE;
    }

    /** 面板顶部控制行：{@code native(pid=…, at=…)} / {@code degraded} / {@code java-fallback}。 */
    public static String describeControl() {
        Mode current = mode();
        if (current == Mode.NATIVE) {
            Snapshot value = snapshot;
            return "native(pid=" + (value == null ? -1L : value.pid)
                    + ", at=" + (value == null ? 0L : value.atMs) + ")";
        }
        if (current == Mode.DEGRADED) {
            return "degraded";
        }
        return "java-fallback";
    }

    /** 供客户端来源标记：只有 native 与 java-fallback 两个值。 */
    public static String origin() {
        return mode() == Mode.NATIVE ? "native" : "java-fallback";
    }

    // ===================== 读快照 =====================

    /** native 模式下该 id 的快照布尔值；否则 {@code null}（调用方回落到既有 Java 逻辑）。 */
    public static Boolean snapshotBool(String id) {
        Snapshot current = snapshot;
        if (current == null || !isNative()) {
            return null;
        }
        Item item = current.item(id);
        return item != null && item.isBool ? item.boolValue : null;
    }

    /** native 模式下该 id 的快照数值；否则 {@code null}。 */
    public static Double snapshotNumber(String id) {
        Snapshot current = snapshot;
        if (current == null || !isNative()) {
            return null;
        }
        Item item = current.item(id);
        return item != null && !item.isBool ? item.numberValue : null;
    }

    // ===================== 写命令 =====================

    /**
     * 发 {@code ctrl.set <id> <0|1>} 并最多等 {@link #timeoutMs()}ms。
     *
     * @return true = native 明确回 ok；false = 提交失败 / 超时 / native 回 not-ok
     */
    public static boolean setBool(String id, boolean value) {
        return submitSet(id, value ? "1" : "0");
    }

    /**
     * 发 {@code ctrl.set <id> <num>} 并最多等 {@link #timeoutMs()}ms。
     *
     * @return true = native 明确回 ok；false = 提交失败 / 超时 / native 回 not-ok
     */
    public static boolean setNumber(String id, double value) {
        if (!Double.isFinite(value)) {
            return false;
        }
        return submitSet(id, Double.toString(value));
    }

    private static boolean submitSet(String id, String literal) {
        if (!enabled() || id == null || id.isBlank()) {
            return false;
        }
        long seq = NativeCmdClient.submit("ctrl.set", id, literal);
        if (seq <= 0L) {
            markFailure("ctrl.set", "submit");
            return false;
        }
        NativeCmdClient.Result result = NativeCmdClient.awaitResult(seq, timeoutMs());
        if (result == null) {
            markTimeout("ctrl.set");
            return false;
        }
        if (!result.ok()) {
            markFailure("ctrl.set", result.reason());
            return false;
        }
        return true;
    }

    /**
     * 启动控制面后台轮询，不要求状态文件此刻已存在（1-3 ControlMirror 的启动入口）。
     *
     * <p>与 {@link #refresh()} 的区别：这里允许 native 在模组构造之后才写出
     * {@code mechanic.state.tsv}；文件不存在时 {@link #safeDumpOnce()} 直接跳过，不会把
     * {@link Mode#JAVA_FALLBACK} 误标成 degraded。
     */
    public static void startPolling() {
        if (!enabled()) {
            return;
        }
        synchronized (BACKGROUND_LOCK) {
            ensureBackgroundLocked();
        }
    }

    /**
     * 强制刷新（面板打开 / 每秒调用）：异步发 {@code ctrl.dump}，绝不阻塞渲染线程。
     *
     * <p>首次调用会启动后台 daemon 线程（每 {@value #DUMP_INTERVAL_MS}ms 自动 dump）。
     */
    public static void refresh() {
        // 没有 native 状态文件 = java-fallback：不要主动 dump，否则会把 fallback 误标成 degraded。
        // 面板每秒重试，native 之后写出状态文件时仍能自动切入 native。
        if (!enabled() || !stateFileExists()) {
            return;
        }
        boolean alreadyStarted;
        synchronized (BACKGROUND_LOCK) {
            alreadyStarted = backgroundStarted;
            ensureBackgroundLocked();
        }
        ScheduledExecutorService executor = background;
        if (executor == null) {
            return;
        }
        try {
            if (alreadyStarted) {
                executor.execute(CtrlPlane::safeDumpOnce);
            }
            // 首次启动时 scheduleWithFixedDelay 的 initialDelay=0 已经会立即 dump 一次。
        } catch (Throwable ignored) {
            // 关闭中的执行器 / 线程创建失败：下一轮刷新会重试。
        }
    }

    /** 注册成功 dump 后的监听者（在 dump 线程上同步调用，异常不影响快照）。 */
    public static void addListener(Consumer<Snapshot> listener) {
        if (listener != null) {
            LISTENERS.add(listener);
        }
    }

    public static void removeListener(Consumer<Snapshot> listener) {
        if (listener != null) {
            LISTENERS.remove(listener);
        }
    }

    private static void notifyListeners(Snapshot snapshot) {
        for (Consumer<Snapshot> listener : LISTENERS) {
            try {
                listener.accept(snapshot);
            } catch (Throwable ignored) {
                // 监听者失败不能把整个控制面 dump 标成 degraded。
            }
        }
    }

    private static void ensureBackgroundLocked() {
        if (backgroundStarted || !enabled()) {
            return;
        }
        try {
            ScheduledExecutorService executor = Executors.newSingleThreadScheduledExecutor(runnable -> {
                Thread thread = new Thread(runnable, "star-sword-ctrl");
                thread.setDaemon(true);
                return thread;
            });
            background = executor;
            backgroundStarted = true;
            executor.scheduleWithFixedDelay(CtrlPlane::safeDumpOnce,
                    0L, DUMP_INTERVAL_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable throwable) {
            backgroundStarted = false;
            background = null;
            log("ctrl.background.fail error=" + throwable.getClass().getSimpleName());
        }
    }

    private static void safeDumpOnce() {
        try {
            // 后台轮询可能在 native 写出状态文件之前就启动：文件不存在时保持 JAVA_FALLBACK，
            // 不提交 ctrl.dump，也不标 degraded；文件出现后的下一轮会自动切到 native。
            if (!stateFileExists()) {
                return;
            }
            dumpOnce();
        } catch (Throwable throwable) {
            markFailure("ctrl.dump", throwable.getClass().getSimpleName());
        }
    }

    /** 同步发一次 {@code ctrl.dump} 并应用快照；后台线程与 refresh 共用（串行化）。 */
    private static void dumpOnce() {
        if (!enabled()) {
            return;
        }
        synchronized (DUMP_LOCK) {
            long seq = NativeCmdClient.submit("ctrl.dump");
            if (seq <= 0L) {
                markFailure("ctrl.dump", "submit");
                return;
            }
            NativeCmdClient.Result result = NativeCmdClient.awaitResult(seq, timeoutMs());
            if (result == null) {
                markTimeout("ctrl.dump");
                return;
            }
            if (!result.ok()) {
                markFailure("ctrl.dump", result.reason());
                return;
            }
            Snapshot parsed = parseSnapshot(result);
            if (parsed == null) {
                markFailure("ctrl.dump", "no-snapshot");
                return;
            }
            long selfPid = currentPid();
            if (!isOwnSnapshot(parsed)) {
                // native 的 snapshot pid 来自 mechanic.state.tsv 的写入者；不是本进程就绝不能用。
                // 否则旧进程的表会伪装成执行态，面板显示与 Java 执行层重新分叉。
                log("ctrl.stale pid=" + parsed.pid + " selfPid=" + selfPid
                        + " action=ignore-snapshot");
                markFailure("ctrl.dump", "stale-pid");
                return;
            }
            snapshot = parsed;
            lastDumpOkAt = System.currentTimeMillis();
            degraded = false;
            notifyListeners(parsed);
        }
    }

    private static long currentPid() {
        try {
            return ProcessHandle.current().pid();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    /** 最近一次已接受的快照；尚未 dump 成功时为 {@code null}。 */
    public static Snapshot snapshot() {
        return snapshot;
    }

    /** 快照里的 pid 是否属于当前进程（测试/状态行共用；不触发命令）。 */
    public static boolean isOwnSnapshot(Snapshot candidate) {
        return candidate != null && candidate.pid == currentPid();
    }

    /** 当前已接受快照是否属于当前进程；没有快照时为 false。 */
    public static boolean hasOwnSnapshot() {
        return isOwnSnapshot(snapshot);
    }

    // ===================== 结果解析 =====================

    /**
     * 解析 {@code ctrl.dump} 结果里的原始行：
     * <pre>
     * snapshot &lt;version&gt; &lt;pid&gt; &lt;count&gt; &lt;atMs&gt;
     * ctrl &lt;id&gt; &lt;bool|num&gt; &lt;value&gt; &lt;updatedAtMs&gt; &lt;by&gt;
     * </pre>
     * 坏行忽略；没有 snapshot 行返回 {@code null}。
     */
    static Snapshot parseSnapshot(NativeCmdClient.Result result) {
        if (result == null || result.rows() == null || result.rows().isEmpty()) {
            return null;
        }
        int version = 1;
        long pid = -1L;
        int count = 0;
        long atMs = 0L;
        boolean sawSnapshot = false;
        Map<String, Item> items = new LinkedHashMap<>();
        for (String row : result.rows()) {
            if (row == null) {
                continue;
            }
            String[] parts = row.split("\\t", -1);
            if (parts.length == 0) {
                continue;
            }
            if ("snapshot".equals(parts[0])) {
                if (parts.length < 5) {
                    continue;
                }
                version = (int) parseLong(parts[1], 1L);
                pid = parseLong(parts[2], -1L);
                count = (int) parseLong(parts[3], 0L);
                atMs = parseLong(parts[4], 0L);
                sawSnapshot = true;
                continue;
            }
            if (!"ctrl".equals(parts[0]) || parts.length < 6) {
                continue;
            }
            String id = parts[1] == null ? "" : parts[1].trim();
            if (id.isEmpty()) {
                continue;
            }
            String type = parts[2] == null ? "" : parts[2].trim();
            boolean isBool;
            if ("bool".equalsIgnoreCase(type)) {
                isBool = true;
            } else if ("num".equalsIgnoreCase(type)) {
                isBool = false;
            } else {
                continue;
            }
            String rawValue = parts[3] == null ? "" : parts[3].trim();
            boolean boolValue = false;
            double numberValue = 0.0D;
            if (isBool) {
                boolValue = "1".equals(rawValue) || "true".equalsIgnoreCase(rawValue);
                numberValue = boolValue ? 1.0D : 0.0D;
            } else {
                numberValue = parseDouble(rawValue);
            }
            items.put(id, new Item(id, isBool, boolValue, numberValue,
                    parseLong(parts[4], 0L), parts[5]));
        }
        if (!sawSnapshot) {
            return null;
        }
        if (count <= 0) {
            count = items.size();
        }
        return new Snapshot(version, pid, count, atMs, items);
    }

    private static long parseLong(String raw, long fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }

    private static double parseDouble(String raw) {
        if (raw == null || raw.isBlank()) {
            return 0.0D;
        }
        try {
            double value = Double.parseDouble(raw.trim());
            return Double.isFinite(value) ? value : 0.0D;
        } catch (NumberFormatException ignored) {
            return 0.0D;
        }
    }

    // ===================== 失败标记 / 测试辅助 =====================

    private static void markFailure(String command, String reason) {
        long now = System.currentTimeMillis();
        degraded = true;
        lastFailureAt = now;
        if (now - lastFailureLogAt >= FAILURE_LOG_INTERVAL_MS) {
            lastFailureLogAt = now;
            log("ctrl.degraded cmd=" + command + " reason="
                    + (reason == null || reason.isEmpty() ? "-" : reason));
        }
    }

    private static void markTimeout(String command) {
        long now = System.currentTimeMillis();
        degraded = true;
        lastFailureAt = now;
        if (now - lastFailureLogAt >= FAILURE_LOG_INTERVAL_MS) {
            lastFailureLogAt = now;
            log("ctrl.timeout cmd=" + command + " timeoutMs=" + timeoutMs());
        }
    }

    /** 最近一次失败时间（毫秒；0 = 从未失败）。 */
    public static long lastFailureAt() {
        return lastFailureAt;
    }

    /**
     * 测试钩子：用一份手写的 {@code .res.tsv} 结果直接充当一次成功的 dump。
     *
     * <p>生产代码不要调用——正常路径必须走 {@link #refresh()} / 后台线程。
     */
    public static void applyTestResult(NativeCmdClient.Result result) {
        Snapshot parsed = parseSnapshot(result);
        if (parsed == null) {
            return;
        }
        snapshot = parsed;
        lastDumpOkAt = System.currentTimeMillis();
        degraded = false;
        notifyListeners(parsed);
    }

    /** 与 {@link #applyTestResult(NativeCmdClient.Result)} 等价的明确命名（测试可读性）。 */
    public static void applySnapshotForTest(NativeCmdClient.Result result) {
        applyTestResult(result);
    }

    /** 测试钩子：清空本类所有进程内状态并停掉后台线程（不影响 NativeCmdClient）。 */
    public static void resetForTest() {
        synchronized (BACKGROUND_LOCK) {
            ScheduledExecutorService executor = background;
            background = null;
            backgroundStarted = false;
            if (executor != null) {
                executor.shutdownNow();
            }
        }
        snapshot = null;
        lastDumpOkAt = 0L;
        lastFailureAt = 0L;
        degraded = false;
        lastFailureLogAt = 0L;
    }

    /** 日志在纯离线测试里可能没有 Forge/Minecraft；失败只吞掉，不影响控制面。 */
    private static void log(String message) {
        try {
            ModLog.log(ModLog.AGENT, message);
        } catch (Throwable ignored) {
            // offline test / 早期启动：没有日志后端不是错误
        }
    }
}
