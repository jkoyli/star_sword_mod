package cn.autoforged.star_sword_mod_1785589476.policy;

import java.io.IOException;
import java.lang.management.ManagementFactory;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;

/**
 * 策略热加载运行时（纯 JDK，daemon 线程）。
 *
 * <p>每 {@value #POLL_MS}ms 检查 {@code policy.json} 的 mtime/size（首次也检查），
 * 变化时 {@code load -> resolve -> writeState -> 通知监听者}。日志写
 * {@code logs/star_sword_policy.log}，每行一条：
 * <ul>
 *   <li>{@code policy.source path=... exists=... mtime=... state=ok|missing|invalid}</li>
 *   <li>{@code policy.source.missing path=... action=use-defaults}</li>
 *   <li>{@code policy.source misplaced found=... expected=... action=not-read}</li>
 *   <li>{@code policy.loaded mode=... attachguard=... ...}</li>
 *   <li>{@code policy.forced coexist id=... from=... to=... reason=...}</li>
 *   <li>{@code policy.diff id=... declared=... effective=... reason=...}</li>
 *   <li>{@code policy.invalid path=... error=... fallback=coexist}</li>
 * </ul>
 *
 * <p>顺序自检：{@code -Dstar_sword.agent.entry=STARTUP_AGENTPATH} 或 JVM 输入参数里
 * 含 {@code -agentpath} ⇒ {@code order.premain=first}，否则 {@code later}。
 * {@code pluginsSeen} 默认读 {@code -Dstar_sword.plugins.seen}，{@link #markPluginsSeen(int)}
 * 可随时更新。
 *
 * <p>本类不引用 Minecraft / Forge。
 */
public final class PolicyRuntime implements AutoCloseable {

    /** 轮询间隔（与 native 侧一致）。 */
    public static final long POLL_MS = 200L;

    public static final String ENTRY_PROPERTY = "star_sword.agent.entry";
    public static final String PLUGINS_SEEN_PROPERTY = "star_sword.plugins.seen";

    public static final String ORDER_FIRST = "first";
    public static final String ORDER_LATER = "later";

    /** 一次解析后的只读快照。 */
    public record Snapshot(
            PolicyDocument document,
            String mode,
            String modeSource,
            Map<String, String> values,
            Map<String, String> sources,
            List<PolicyResolver.Forced> forced,
            boolean forcedCoexist,
            boolean invalid,
            String error,
            String orderPremain,
            int pluginsSeen,
            long loadedAtMillis,
            Path sourcePath,
            boolean sourceExists,
            long sourceMtimeMillis,
            Path misplacedPath,
            List<PolicyStore.FieldDiff> diffs) {

        public Snapshot {
            diffs = diffs == null ? List.of() : List.copyOf(diffs);
        }

        public String value(String id) {
            return values.getOrDefault(id, "");
        }

        public String source(String id) {
            return sources.getOrDefault(id, "default");
        }

        public boolean isForced(String id) {
            return "forced".equals(source(id));
        }

        public String summary() {
            return "mode=" + mode + " source=" + modeSource + " forced=" + forcedCoexist
                    + " order.premain=" + orderPremain + " pluginsSeen=" + pluginsSeen;
        }
    }

    private final PolicyStore store;
    private final Object lock = new Object();
    private final CopyOnWriteArrayList<Consumer<Snapshot>> listeners = new CopyOnWriteArrayList<>();
    private volatile Snapshot snapshot;
    private volatile PolicyDocument lastDocument;
    private volatile PolicyResolver.Result lastResolved;
    private volatile int pluginsSeen;
    private volatile boolean running;
    private Thread thread;

    private long lastModified = Long.MIN_VALUE;
    private long lastSize = Long.MIN_VALUE;
    private String lastLoggedContentKey = "";
    private String lastLoggedError = "";
    private String lastLoggedSourceKey = "";
    private String lastLoggedDiffKey = "";

    public PolicyRuntime() {
        this(new PolicyStore());
    }

    public PolicyRuntime(PolicyStore store) {
        this.store = store == null ? new PolicyStore() : store;
        this.pluginsSeen = readPluginsSeen();
        PolicyStore.LoadResult loaded = this.store.load();
        this.lastDocument = loaded.document();
        this.lastResolved = loaded.resolved();
        this.snapshot = buildSnapshot(loaded, detectOrderPremain(), this.pluginsSeen);
        // 首次 start() 的 tick 一定会 reload 并写一条 policy.loaded（含首次检查）。
        this.lastLoggedContentKey = "";
    }

    public PolicyStore store() {
        return store;
    }

    public static int readPluginsSeen() {
        String raw = System.getProperty(PLUGINS_SEEN_PROPERTY);
        if (raw == null || raw.isBlank()) {
            return 0;
        }
        try {
            return Math.max(0, Integer.parseInt(raw.trim()));
        } catch (NumberFormatException ignored) {
            return 0;
        }
    }

    /**
     * 顺序自检：只有启动期就带 {@code -agentpath}/{@code STARTUP_AGENTPATH} 才算 {@code first}。
     * 运行期 attach 一律 {@code later}。
     */
    public static String detectOrderPremain() {
        String entry = System.getProperty(ENTRY_PROPERTY);
        if (entry != null && "STARTUP_AGENTPATH".equalsIgnoreCase(entry.trim())) {
            return ORDER_FIRST;
        }
        // 3-0/3-2：ITS/ITDS 服务层已执行（含 T-1 helper 预启动）同样属于最早进场，
        // 不再把"没有启动器参数"误报成 later。
        String early = System.getProperty("star_sword.earlyentry");
        if (early != null && ("its".equalsIgnoreCase(early.trim())
                || "itds".equalsIgnoreCase(early.trim()))) {
            return ORDER_FIRST;
        }
        try {
            for (String argument : ManagementFactory.getRuntimeMXBean().getInputArguments()) {
                if (argument != null && argument.contains("-agentpath")) {
                    return ORDER_FIRST;
                }
            }
        } catch (RuntimeException | LinkageError ignored) {
            // 受限环境下拿不到输入参数，按 later 处理（保守）。
        }
        return ORDER_LATER;
    }

    /** 幂等启动。 */
    public void start() {
        synchronized (lock) {
            if (running) {
                return;
            }
            running = true;
            Thread worker = new Thread(this::loop, "star-sword-policy");
            worker.setDaemon(true);
            thread = worker;
            worker.start();
        }
    }

    private void loop() {
        while (running) {
            try {
                tick();
            } catch (Throwable error) {
                log("policy.loop.error " + oneLine(error.getClass().getSimpleName()
                        + (error.getMessage() == null ? "" : ": " + error.getMessage())));
            }
            try {
                Thread.sleep(POLL_MS);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return;
            }
        }
    }

    private void tick() {
        long modified;
        long size;
        try {
            Path file = store.policyFile();
            if (Files.isRegularFile(file)) {
                modified = Files.getLastModifiedTime(file).toMillis();
                size = Files.size(file);
            } else {
                modified = Long.MIN_VALUE;
                size = -1L;
            }
        } catch (IOException error) {
            modified = Long.MIN_VALUE;
            size = -2L;
        }
        synchronized (lock) {
            if (snapshot != null && modified == lastModified && size == lastSize) {
                return;
            }
        }
        reloadNow();
    }

    /** 立即重新加载（不等待 200ms 轮询）。 */
    public Snapshot reloadNow() {
        synchronized (lock) {
            PolicyStore.LoadResult loaded = store.load();
            PolicyResolver.Result resolved = loaded.resolved();
            PolicyDocument document = loaded.document();
            String order = detectOrderPremain();
            int seen = pluginsSeen;

            try {
                store.writeState(document, resolved, order, seen, loaded.sourcePath(),
                        loaded.sourceExists(), loaded.sourceMtimeMillis());
            } catch (RuntimeException error) {
                log("policy.state.error " + oneLine(String.valueOf(error.getMessage())));
            }

            Snapshot next = buildSnapshot(loaded, order, seen);
            lastDocument = document;
            lastResolved = resolved;
            snapshot = next;
            rememberFileStamp();
            logLoad(loaded, resolved, next);
            notifyListeners(next);
            return next;
        }
    }

    private void rememberFileStamp() {
        try {
            Path file = store.policyFile();
            if (Files.isRegularFile(file)) {
                lastModified = Files.getLastModifiedTime(file).toMillis();
                lastSize = Files.size(file);
            } else {
                lastModified = Long.MIN_VALUE;
                lastSize = -1L;
            }
        } catch (IOException error) {
            lastModified = Long.MIN_VALUE;
            lastSize = -2L;
        }
    }

    private void logLoad(PolicyStore.LoadResult loaded, PolicyResolver.Result resolved, Snapshot next) {
        String pathText = sourcePath(loaded);
        String sourceKey = pathText + "|" + loaded.sourceExists() + "|"
                + Math.max(0L, loaded.sourceMtimeMillis()) + "|" + sourceState(loaded) + "|"
                + (loaded.misplacedPath() == null ? "" : absolute(loaded.misplacedPath()));
        if (!sourceKey.equals(lastLoggedSourceKey)) {
            lastLoggedSourceKey = sourceKey;
            log("policy.path.resolve chosen=" + absolute(store.configDir())
                    + " gameDir=" + absolute(PolicyStore.resolveGameDir())
                    + " gameDir.source=" + PolicyStore.gameDirSource());
            log("policy.source path=" + pathText
                    + " exists=" + (loaded.sourceExists() ? 1 : 0)
                    + " mtime=" + Math.max(0L, loaded.sourceMtimeMillis())
                    + " state=" + sourceState(loaded));
            if (loaded.missing() || !loaded.sourceExists()) {
                log("policy.source.missing path=" + pathText + " action=use-defaults");
            }
            if (loaded.misplacedPath() != null) {
                log("policy.source misplaced found=" + absolute(loaded.misplacedPath())
                        + " expected=" + pathText + " action=not-read");
            }
        }

        if (loaded.invalid()) {
            String error = oneLine(loaded.error());
            String errorKey = pathText + "|" + error;
            if (!errorKey.equals(lastLoggedError)) {
                lastLoggedError = errorKey;
                log("policy.invalid path=" + pathText + " error=\"" + error
                        + "\" fallback=coexist");
            }
        } else {
            lastLoggedError = "";
        }

        String contentKey = loaded.invalid()
                ? "invalid|" + pathText + "|" + oneLine(loaded.error())
                : loaded.document().contentKey();
        String key = sourceState(loaded) + "|" + pathText + "|" + contentKey;
        if (!key.equals(lastLoggedContentKey)) {
            lastLoggedContentKey = key;
            log("policy.loaded mode=" + resolved.mode
                    + " attachguard=" + resolved.value("attachguard")
                    + " attachguard.source=" + sourceName(resolved.source("attachguard"))
                    + " forced=" + resolved.forcedCoexist
                    + " order.premain=" + next.orderPremain
                    + " pluginsSeen=" + next.pluginsSeen);
            for (String baseline : PolicyCatalog.BASELINE_IDS) {
                log("policy.baseline id=" + baseline
                        + " effective=" + resolved.value(baseline)
                        + " source=" + sourceName(resolved.source(baseline)));
            }
        }

        for (PolicyResolver.Forced forced : resolved.forced) {
            log("policy.forced coexist id=" + forced.id()
                    + " from=" + forced.from()
                    + " to=" + forced.to()
                    + " reason=" + forced.reason());
        }

        String diffKey = diffKey(loaded.diffs());
        if (!diffKey.equals(lastLoggedDiffKey)) {
            lastLoggedDiffKey = diffKey;
            for (PolicyStore.FieldDiff diff : loaded.diffs()) {
                log("policy.diff id=" + diff.id()
                        + " declared=" + diffValue(diff.declared())
                        + " effective=" + diffValue(diff.effective())
                        + " reason=" + diffValue(diff.reason()));
            }
        }
    }

    private String sourcePath(PolicyStore.LoadResult loaded) {
        Path path = loaded.sourcePath() == null ? store.policyFile() : loaded.sourcePath();
        return absolute(path);
    }

    private static String absolute(Path path) {
        return path.toAbsolutePath().normalize().toString();
    }

    private static String sourceState(PolicyStore.LoadResult loaded) {
        if (loaded.invalid()) {
            return "invalid";
        }
        return loaded.sourceExists() ? "ok" : "missing";
    }

    private static String diffKey(List<PolicyStore.FieldDiff> diffs) {
        if (diffs == null || diffs.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder();
        for (PolicyStore.FieldDiff diff : diffs) {
            if (out.length() > 0) {
                out.append('|');
            }
            out.append(diff.id()).append(':').append(diff.declared()).append('>')
                    .append(diff.effective()).append('@').append(diff.reason());
        }
        return out.toString();
    }

    private static String diffValue(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        return oneLine(value);
    }

    private static String sourceName(PolicyResolver.Source source) {
        return source == null ? "default" : source.name().toLowerCase(java.util.Locale.ROOT);
    }

    private Snapshot buildSnapshot(PolicyStore.LoadResult loaded, String order, int seen) {
        PolicyResolver.Result resolved = loaded.resolved();
        Map<String, String> values = new LinkedHashMap<>();
        Map<String, String> sources = new LinkedHashMap<>();
        for (PolicySwitch item : PolicyCatalog.switches()) {
            String id = item.id();
            values.put(id, resolved.value(id));
            sources.put(id, sourceName(resolved.source(id)));
        }
        Path sourcePath = loaded.sourcePath() == null
                ? store.policyFile().toAbsolutePath().normalize() : loaded.sourcePath();
        return new Snapshot(loaded.document(), resolved.mode, modeSource(loaded, resolved),
                Map.copyOf(values), Map.copyOf(sources), resolved.forced,
                resolved.forcedCoexist, loaded.invalid(), loaded.error(), order, seen,
                System.currentTimeMillis(), sourcePath, loaded.sourceExists(),
                Math.max(0L, loaded.sourceMtimeMillis()), loaded.misplacedPath(),
                loaded.diffs());
    }

    private static String modeSource(PolicyStore.LoadResult loaded, PolicyResolver.Result resolved) {
        if (loaded.invalid()) {
            return "fallback";
        }
        if (loaded.missing()) {
            return "default";
        }
        for (PolicyResolver.Forced forced : resolved.forced) {
            if ("policy.mode".equals(forced.id())) {
                return "forced";
            }
        }
        return "mode";
    }

    private void notifyListeners(Snapshot next) {
        for (Consumer<Snapshot> listener : listeners) {
            try {
                listener.accept(next);
            } catch (Throwable ignored) {
                // 监听者自己的异常不能打断策略线程。
            }
        }
    }

    public void addListener(Consumer<Snapshot> listener) {
        if (listener != null) {
            listeners.add(listener);
        }
    }

    public void removeListener(Consumer<Snapshot> listener) {
        listeners.remove(listener);
    }

    /** 当前快照（构造后即非 null）。 */
    public Snapshot snapshot() {
        return snapshot;
    }

    public boolean isRunning() {
        return running;
    }

    /** 更新已发现插件数；会刷新快照/状态文件并通知监听者。 */
    public Snapshot markPluginsSeen(int count) {
        synchronized (lock) {
            pluginsSeen = Math.max(0, count);
            PolicyDocument document = lastDocument == null ? PolicyDocument.defaults() : lastDocument;
            PolicyResolver.Result resolved = lastResolved == null
                    ? PolicyResolver.resolve(document) : lastResolved;
            Snapshot current = snapshot;
            PolicyStore.LoadResult loaded = new PolicyStore.LoadResult(document, resolved,
                    current != null && current.invalid(), current == null ? "" : current.error(),
                    current == null ? store.policyFile().toAbsolutePath().normalize()
                            : current.sourcePath(),
                    current != null && current.sourceExists(),
                    current == null ? 0L : current.sourceMtimeMillis(),
                    current == null ? null : current.misplacedPath(),
                    current == null ? List.of() : current.diffs());
            Snapshot next = buildSnapshot(loaded, detectOrderPremain(), pluginsSeen);
            snapshot = next;
            try {
                store.writeState(document, resolved, next.orderPremain, pluginsSeen,
                        loaded.sourcePath(), loaded.sourceExists(), loaded.sourceMtimeMillis());
            } catch (RuntimeException error) {
                log("policy.state.error " + oneLine(String.valueOf(error.getMessage())));
            }
            notifyListeners(next);
            return next;
        }
    }

    public void stop() {
        Thread worker;
        synchronized (lock) {
            running = false;
            worker = thread;
            thread = null;
        }
        if (worker != null) {
            worker.interrupt();
            try {
                worker.join(1000L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
            }
        }
    }

    @Override
    public void close() {
        stop();
    }

    /** 追加一行策略日志；日志失败不影响策略加载。 */
    public void log(String line) {
        try {
            Path file = store.logFile().toAbsolutePath();
            Path dir = file.getParent();
            if (dir != null) {
                Files.createDirectories(dir);
            }
            String stamp = Instant.now().toString();
            Files.writeString(file, stamp + " " + oneLine(line) + System.lineSeparator(),
                    StandardCharsets.UTF_8, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ignored) {
            // 日志不是关键路径。
        }
    }

    private static String oneLine(String raw) {
        String value = raw == null ? "" : raw;
        return value.replace('\r', ' ').replace('\n', ' ').replace('"', '\'');
    }
}
