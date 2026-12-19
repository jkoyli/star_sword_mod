package cn.autoforged.star_sword_mod_1785589476.selfguard;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * 关键类自保护（P4）：保存标准字节基线、周期检测、按模式记录或恢复。
 *
 * <h2>模式</h2>
 * <ul>
 *   <li>{@code off}：完全跳过检测（返回 {@code skipped}），不记 tamper、不恢复；</li>
 *   <li>{@code report}（默认）：只记录 {@code selfguard.tampered ...}，不动字节；</li>
 *   <li>{@code restore}：记录后调用 {@link Restorer#restore(String, byte[])}；返回 {@code true}
 *       后重新读取资源并校验“最终字节 == 标准字节”，失败记 {@code selfguard.restore.mismatch}。</li>
 * </ul>
 *
 * <h2>合法自更新窗口</h2>
 * <p>{@link #beginBaselineUpdateWindow(long)} 打开后，窗口内被改动的类<b>不</b>算 tamper，
 * 而是接受当前字节并原子更新基线文件；窗口到期后自动恢复严格比较。
 *
 * <h2>contested</h2>
 * <p>同一个类连续 {@value #CONTESTED_THRESHOLD} 次检测到 tamper ⇒ 进入 {@code contested}；
 * 只有检测到字节恢复标准值才会清除连续计数与 contested 标记。
 *
 * <h2>纯 JDK / 无硬依赖</h2>
 * <p>本类不 import 任何 MC/Forge 类型；关键类清册全部用字符串，默认清册里的
 * {@code AgentHooks}/{@code MechanicRegistry} 在测试进程里找不到只会记 {@code selfguard.missing}。
 * 真实 restore 由 {@link SelfGuardRestorer} 反射 agent 的 Instrumentation 完成。
 *
 * <p>运行期保护（P0-2）：除 classpath 资源字节外，可选注入 {@link RuntimeDigestSource}，
 * 比较由 native {@code GetBytecodes} 生成的运行期方法指纹；资源字节不变但方法体被
 * retransform/redefine 时也能发现。{@code ManagedServerPlayer} 由 agent 方法层负责修复，
 * 本类只检测/记录，restore 时跳过（{@link #AGENT_OWNED_CLASSES}）。
 */
public final class SelfGuard {

    /** 默认姿态：只记录，不主动改字节。 */
    public static final String MODE_OFF = "off";
    public static final String MODE_REPORT = "report";
    public static final String MODE_RESTORE = "restore";

    /** 系统属性：覆盖默认模式（{@code off|report|restore}，非法值回落 report）。 */
    public static final String PROP_MODE = "star_sword.selfguard.mode";

    /** 同一类连续 tamper 多少次进入 contested。 */
    public static final int CONTESTED_THRESHOLD = 5;

    /** 基线文件默认位置（见规格 §3）。 */
    public static final Path DEFAULT_BASELINE_FILE =
            Paths.get("config", "star_sword", "selfguard.baseline.tsv");

    /** 策略日志默认位置（tamper/restore/window 行都写这里）。 */
    public static final Path DEFAULT_LOG_FILE = Paths.get("logs", "star_sword_policy.log");

    /** 默认关键类清册；可用构造器参数整体替换。 */
    public static final List<String> DEFAULT_CRITICAL_CLASSES = List.of(
            "cn.autoforged.star_sword_mod_1785589476.selfguard.SelfGuard",
            "cn.autoforged.star_sword_mod_1785589476.selfguard.ClassBaseline",
            "cn.autoforged.star_sword_mod_1785589476.selfguard.ChannelMonitor",
            "cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog",
            "cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks",
            "cn.autoforged.star_sword_mod_1785589476.helper.MechanicRegistry",
            "cn.autoforged.star_sword_mod_1785589476.helper.InvariantFacts",
            // 2.6.3：身份守卫、数据层代理与血量/防御核心同样是“改掉即失守”的关键类。
            "cn.autoforged.star_sword_mod_1785589476.selfguard.identity.PlayerIdentityGuard",
            "cn.autoforged.star_sword_mod_1785589476.selfguard.identity.ObjectClassSwap",
            "cn.autoforged.star_sword_mod_1785589476.selfguard.identity.IdentityGuardPolicy",
            "cn.autoforged.star_sword_mod_1785589476.selfguard.identity.ManagedServerPlayer",
            "cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense",
            "cn.autoforged.star_sword_mod_1785589476.hijack.authority.HealthDataItemProxy",
            "cn.autoforged.star_sword_mod_1785589476.hijack.authority.HealthAuthority",
            "cn.autoforged.star_sword_mod_1785589476.helper.SwordGuard");

    /**
     * 由 agent 方法层负责恢复的类：SelfGuard 仍然检测/记录，但 restore 时跳过。
     *
     * <p>{@code ManagedServerPlayer} 在 P0-1 后会被 GuardTransformer 做方法体替换；
     * SelfGuard 的资源字节基线是 jar 原字节，若在这里 redefine 回去会反而撤掉 P0-1 注入。
     * 它的修复入口是 agent watchdog（targets + Rules），不是 SelfGuard。
     */
    private static final Set<String> AGENT_OWNED_CLASSES = Set.of(
            "cn.autoforged.star_sword_mod_1785589476.selfguard.identity.ManagedServerPlayer");

    /** 恢复实现：返回 {@code true} 表示已尝试写回；最终字节由 {@link SelfGuard} 复核。 */
    public interface Restorer {
        boolean restore(String className, byte[] standardBytes);
    }

    /**
     * 运行期方法字节码指纹来源（可选）。返回“类名 → 64 位小写 SHA-256”；缺失项视为
     * 该类当前不可回读，不含“未篡改”含义。实现必须只读、不抛异常。
     */
    @FunctionalInterface
    public interface RuntimeDigestSource {
        Map<String, String> digests(Collection<String> classNames);
    }

    /** 一次 {@link #check()} 的计数快照。 */
    public static final class CheckResult {
        private final int checked;
        private final int tampered;
        private final int restored;
        private final int updated;
        private final int unavailable;
        private final boolean skipped;

        private CheckResult(int checked, int tampered, int restored, int updated,
                            int unavailable, boolean skipped) {
            this.checked = checked;
            this.tampered = tampered;
            this.restored = restored;
            this.updated = updated;
            this.unavailable = unavailable;
            this.skipped = skipped;
        }

        /** 实际参与比较的类数（有基线的类）。 */
        public int checked() {
            return checked;
        }

        /** 本次检测到字节不一致的类数。 */
        public int tampered() {
            return tampered;
        }

        /** restore 返回 true 的类数（最终字节断言由调用方/内部日志完成）。 */
        public int restored() {
            return restored;
        }

        /** 更新窗口内被接受并刷新基线的类数。 */
        public int updated() {
            return updated;
        }

        /** 资源缺失/读取失败的类数。 */
        public int unavailable() {
            return unavailable;
        }

        /** {@code off} 模式为 true（未做任何比较）。 */
        public boolean skipped() {
            return skipped;
        }

        @Override
        public String toString() {
            return "CheckResult{checked=" + checked + ", tampered=" + tampered
                    + ", restored=" + restored + ", updated=" + updated
                    + ", unavailable=" + unavailable + ", skipped=" + skipped + '}';
        }
    }

    private volatile ClassLoader loader;
    private final Path baselineFile;
    private final Path logFile;
    private volatile Consumer<String> logSink;
    private volatile String mode;
    private final List<String> criticalClasses;
    private volatile Restorer restorer;
    private volatile RuntimeDigestSource runtimeDigestSource;
    private volatile long runtimeSourceBackoffUntilMillis;

    private final Map<String, ClassBaseline> baselines = new LinkedHashMap<>();
    private final Map<String, byte[]> standardBytes = new HashMap<>();
    private final Map<String, String> runtimeDigests = new HashMap<>();
    private final Set<String> runtimeMissingLogged = new LinkedHashSet<>();
    private final Map<String, Integer> tamperStreaks = new HashMap<>();
    private final Set<String> contested = new LinkedHashSet<>();

    /** 运行期回读不可用时的重试间隔：避免每 2s 的 GuardRuntime 周期都等满 nativecmd 超时。 */
    private static final long RUNTIME_SOURCE_RETRY_MILLIS = 15_000L;

    private volatile long updateWindowUntilMillis;
    private CheckResult lastResult =
            new CheckResult(0, 0, 0, 0, 0, false);

    /**
     * 最简构造：默认清册、默认模式（系统属性或 report）、默认日志文件、无 restorer。
     */
    public SelfGuard(ClassLoader loader, Path baselineFile) {
        this(loader, baselineFile, DEFAULT_LOG_FILE, null, defaultMode(),
                DEFAULT_CRITICAL_CLASSES, null);
    }

    /**
     * 常用构造：模式 + 清册 + restorer；日志写默认策略日志。
     */
    public SelfGuard(ClassLoader loader, Path baselineFile, String mode,
                     Collection<String> criticalClasses, Restorer restorer) {
        this(loader, baselineFile, DEFAULT_LOG_FILE, null, mode, criticalClasses, restorer);
    }

    /**
     * 完整构造。
     *
     * @param logFile 日志文件；为 {@code null} 且 {@code logSink} 为空时不落盘
     * @param logSink 日志接收器；非空时优先于 {@code logFile}（测试用）
     */
    public SelfGuard(ClassLoader loader, Path baselineFile, Path logFile, Consumer<String> logSink,
                     String mode, Collection<String> criticalClasses, Restorer restorer) {
        this.loader = loader != null ? loader : SelfGuard.class.getClassLoader();
        this.baselineFile = baselineFile != null ? baselineFile : DEFAULT_BASELINE_FILE;
        this.logFile = logFile;
        this.logSink = logSink;
        this.mode = normalizeMode(mode != null ? mode : defaultMode());
        List<String> list = new ArrayList<>();
        if (criticalClasses != null) {
            for (String item : criticalClasses) {
                if (item != null && !item.isBlank() && !list.contains(item)) {
                    list.add(item);
                }
            }
        }
        this.criticalClasses = List.copyOf(list.isEmpty() ? DEFAULT_CRITICAL_CLASSES : list);
        this.restorer = restorer;
    }

    /** 合法模式名；非法/空白回落 {@code report}。 */
    public static String normalizeMode(String raw) {
        if (raw == null) {
            return MODE_REPORT;
        }
        String value = raw.strip().toLowerCase(java.util.Locale.ROOT);
        return switch (value) {
            case MODE_OFF, MODE_REPORT, MODE_RESTORE -> value;
            default -> MODE_REPORT;
        };
    }

    /** 读取 {@value #PROP_MODE} 后的默认模式。 */
    public static String defaultMode() {
        String property = null;
        try {
            property = System.getProperty(PROP_MODE);
        } catch (SecurityException ignored) {
            // 安全管理器场景按默认 report
        }
        return normalizeMode(property);
    }

    public String mode() {
        return mode;
    }

    public SelfGuard mode(String newMode) {
        this.mode = normalizeMode(newMode);
        return this;
    }

    public List<String> criticalClasses() {
        return criticalClasses;
    }

    public ClassLoader loader() {
        return loader;
    }

    public Path baselineFile() {
        return baselineFile;
    }

    public SelfGuard restorer(Restorer newRestorer) {
        this.restorer = newRestorer;
        return this;
    }

    public Restorer restorer() {
        return restorer;
    }

    /** 设置运行期方法字节码指纹来源；{@code null} = 只比较 classpath 资源字节。 */
    public SelfGuard runtimeDigestSource(RuntimeDigestSource source) {
        this.runtimeDigestSource = source;
        return this;
    }

    public RuntimeDigestSource runtimeDigestSource() {
        return runtimeDigestSource;
    }

    /** 已捕获的运行期指纹基线数量（诊断/测试用）。 */
    public synchronized int runtimeDigestBaselineCount() {
        return runtimeDigests.size();
    }

    public SelfGuard logSink(Consumer<String> newSink) {
        this.logSink = newSink;
        return this;
    }

    public CheckResult lastResult() {
        return lastResult;
    }

    public Map<String, ClassBaseline> baselines() {
        synchronized (this) {
            return Map.copyOf(baselines);
        }
    }

    // ===================== 基线 =====================

    /**
     * 通过类加载器资源读取标准字节并保存基线。
     *
     * <p>资源名固定为 {@code class.getName().replace('.', '/') + ".class"}；缺失的类记
     * {@code selfguard.missing} 并跳过。返回成功抓取的类数。
     */
    public synchronized int captureBaseline(ClassLoader source) {
        if (source != null) {
            this.loader = source;
        }
        baselines.clear();
        standardBytes.clear();
        runtimeDigests.clear();
        runtimeMissingLogged.clear();
        tamperStreaks.clear();
        contested.clear();
        int captured = 0;
        for (String className : criticalClasses) {
            byte[] bytes = readClassBytes(className);
            if (bytes == null) {
                record("selfguard.missing class=" + className);
                continue;
            }
            try {
                ClassBaseline baseline = ClassBaseline.create(className, bytes, System.currentTimeMillis());
                baselines.put(className, baseline);
                standardBytes.put(className, bytes.clone());
                captured++;
            } catch (RuntimeException badBytes) {
                record("selfguard.baseline.invalid class=" + className + " error=" + badBytes);
            }
        }
        saveBaseline();
        record("selfguard.baseline.captured classes=" + captured + "/" + criticalClasses.size());
        return captured;
    }

    /**
     * 从基线文件载入。
     *
     * @return true 表示至少载入一条；文件缺失或损坏返回 false（坏文件不产生半份基线）
     */
    public synchronized boolean loadBaseline() {
        List<ClassBaseline> loaded = ClassBaseline.loadAll(baselineFile);
        if (loaded.isEmpty()) {
            boolean exists = Files.isRegularFile(baselineFile);
            if (exists) {
                record("selfguard.baseline.invalid path=" + baselineFile);
            }
            return false;
        }
        Map<String, ClassBaseline> fresh = new LinkedHashMap<>();
        for (ClassBaseline baseline : loaded) {
            if (criticalClasses.contains(baseline.className())) {
                fresh.put(baseline.className(), baseline);
            }
        }
        if (fresh.isEmpty()) {
            record("selfguard.baseline.invalid path=" + baselineFile
                    + " reason=no-configured-class");
            return false;
        }
        baselines.clear();
        standardBytes.clear();
        runtimeDigests.clear();
        runtimeMissingLogged.clear();
        tamperStreaks.clear();
        contested.clear();
        baselines.putAll(fresh);
        return true;
    }

    /** 把当前内存基线原子写回文件；失败只记录，不抛。 */
    public synchronized boolean saveBaseline() {
        if (baselineFile == null) {
            return false;
        }
        try {
            ClassBaseline.saveAll(baselineFile, baselines.values());
            return true;
        } catch (IOException | RuntimeException failure) {
            record("selfguard.baseline.savefail path=" + baselineFile + " error=" + failure);
            return false;
        }
    }

    // ===================== 检测 =====================

    /**
     * 检测所有有基线关键类的当前资源字节。
     *
     * <p>比较顺序：相等 ⇒ 清零连续计数；更新窗口内 ⇒ 接受并刷新基线；否则 ⇒ tamper。
     * {@code report} 只记日志；{@code restore} 额外调用 restorer 并复核最终字节。
     */
    public synchronized CheckResult check() {
        String currentMode = mode;
        if (MODE_OFF.equals(currentMode)) {
            CheckResult skipped = new CheckResult(0, 0, 0, 0, 0, true);
            lastResult = skipped;
            return skipped;
        }

        long now = System.currentTimeMillis();
        boolean inWindow = now < updateWindowUntilMillis;
        int checked = 0;
        int tampered = 0;
        int restored = 0;
        int updated = 0;
        int unavailable = 0;
        Map<String, String> runtimeNow = queryRuntimeDigests(new ArrayList<>(baselines.keySet()));

        for (String className : criticalClasses) {
            ClassBaseline baseline = baselines.get(className);
            if (baseline == null) {
                continue;
            }
            checked++;
            byte[] current = readClassBytes(className);
            if (current == null) {
                unavailable++;
                record("selfguard.unavailable class=" + className);
                continue;
            }
            String actual = ClassBaseline.sha256(current);
            boolean resourceMatch = actual.equals(baseline.byteHash());

            String runtimeBase = runtimeDigests.get(className);
            String runtimeActual = runtimeNow.get(className);
            boolean runtimeChecked = false;
            boolean runtimeMatch = true;
            if (runtimeBase == null && runtimeActual != null) {
                // 首次看到该类的运行期指纹：把它当基线。不会追溯本次之前是否已被改写。
                runtimeDigests.put(className, runtimeActual);
                runtimeMissingLogged.remove(className);
                runtimeBase = runtimeActual;
                record("selfguard.runtime.baseline.late class=" + className
                        + " digest=" + runtimeActual);
            }
            if (runtimeBase != null) {
                if (runtimeActual == null) {
                    noteRuntimeMissing(className);
                } else {
                    runtimeChecked = true;
                    runtimeMatch = runtimeBase.equals(runtimeActual);
                    if (runtimeMatch) {
                        runtimeMissingLogged.remove(className);
                    }
                }
            }

            if (resourceMatch && (!runtimeChecked || runtimeMatch)) {
                tamperStreaks.put(className, 0);
                if (contested.remove(className)) {
                    record("selfguard.recovered class=" + className);
                }
                continue;
            }

            if (inWindow) {
                try {
                    ClassBaseline refreshed = ClassBaseline.create(className, current, now);
                    baselines.put(className, refreshed);
                    standardBytes.put(className, current.clone());
                    if (runtimeActual != null) {
                        runtimeDigests.put(className, runtimeActual);
                        runtimeMissingLogged.remove(className);
                    } else {
                        runtimeDigests.remove(className);
                    }
                    tamperStreaks.put(className, 0);
                    contested.remove(className);
                    updated++;
                    record("selfguard.baseline.window class=" + className
                            + " expected=" + baseline.byteHash() + " actual=" + actual
                            + " runtime=" + (runtimeChecked ? (runtimeMatch ? "same" : "changed") : "unchecked"));
                    continue;
                } catch (RuntimeException badBytes) {
                    // 窗口内也被写成了不可解析的字节：拒绝接受，按普通 tamper 继续记录。
                    record("selfguard.baseline.invalid class=" + className
                            + " reason=unparseable-during-window");
                }
            }

            int streak = tamperStreaks.merge(className, 1, Integer::sum);
            tampered++;
            String source = !resourceMatch && runtimeChecked && !runtimeMatch ? "both"
                    : (!resourceMatch ? "resource"
                    : (runtimeChecked ? "runtime" : "unknown"));
            record("selfguard.tampered class=" + className
                    + " expected=" + baseline.byteHash() + " actual=" + actual
                    + " runtime=" + (runtimeChecked
                    ? ("expected=" + runtimeBase + " actual=" + runtimeActual)
                    : (runtimeBase == null ? "no-baseline" : "unavailable"))
                    + " source=" + source);
            if (streak >= CONTESTED_THRESHOLD && contested.add(className)) {
                record("selfguard.contested class=" + className + " streak=" + streak);
            }

            if (MODE_RESTORE.equals(currentMode)) {
                if (AGENT_OWNED_CLASSES.contains(className)) {
                    // P0-1：ManagedServerPlayer 的方法层由 agent 修复；SelfGuard 只检测/记录。
                    record("selfguard.restore.delegated class=" + className
                            + " reason=agent-owned");
                } else if (attemptRestore(className)) {
                    byte[] after = readClassBytes(className);
                    byte[] standard = standardBytes.get(className);
                    boolean resourceOk = after != null && standard != null
                            && Arrays.equals(after, standard);
                    boolean runtimeOk = true;
                    if (runtimeBase != null) {
                        Map<String, String> post = queryRuntimeDigests(List.of(className));
                        String afterDigest = post.get(className);
                        runtimeOk = afterDigest != null && afterDigest.equals(runtimeBase);
                        if (!runtimeOk) {
                            record("selfguard.restore.mismatch class=" + className
                                    + " source=runtime expected=" + runtimeBase
                                    + " actual=" + (afterDigest == null ? "unavailable" : afterDigest));
                        }
                    }
                    if (resourceOk && runtimeOk) {
                        restored++;
                        record("selfguard.restored class=" + className);
                    } else if (!resourceOk) {
                        record("selfguard.restore.mismatch class=" + className + " source=resource");
                    }
                }
            }
        }

        if (updated > 0) {
            saveBaseline();
        }
        CheckResult result = new CheckResult(checked, tampered, restored, updated, unavailable, false);
        lastResult = result;
        return result;
    }

    /**
     * 查询一批类的运行期方法指纹。通道不可用/空结果时退避，避免每个 GuardRuntime 周期都等满超时。
     * 返回值只保留合法 64 位小写 hex；缺项由调用方按“该类运行期不可回读”处理。
     */
    private Map<String, String> queryRuntimeDigests(Collection<String> classNames) {
        RuntimeDigestSource source = runtimeDigestSource;
        if (source == null || classNames == null || classNames.isEmpty()) {
            return Map.of();
        }
        long now = System.currentTimeMillis();
        if (now < runtimeSourceBackoffUntilMillis) {
            return Map.of();
        }
        try {
            Map<String, String> got = source.digests(classNames);
            if (got == null || got.isEmpty()) {
                runtimeSourceBackoffUntilMillis = now + RUNTIME_SOURCE_RETRY_MILLIS;
                record("selfguard.runtime.unavailable reason=empty retryMs="
                        + RUNTIME_SOURCE_RETRY_MILLIS);
                return Map.of();
            }
            Map<String, String> clean = new HashMap<>();
            for (Map.Entry<String, String> entry : got.entrySet()) {
                if (entry.getKey() != null && isSha256Hex(entry.getValue())) {
                    clean.put(entry.getKey(), entry.getValue());
                }
            }
            if (clean.isEmpty()) {
                runtimeSourceBackoffUntilMillis = now + RUNTIME_SOURCE_RETRY_MILLIS;
                record("selfguard.runtime.unavailable reason=no-valid-digest retryMs="
                        + RUNTIME_SOURCE_RETRY_MILLIS);
            }
            return clean;
        } catch (Throwable failure) {
            runtimeSourceBackoffUntilMillis = now + RUNTIME_SOURCE_RETRY_MILLIS;
            record("selfguard.runtime.error type=" + failure.getClass().getSimpleName()
                    + " retryMs=" + RUNTIME_SOURCE_RETRY_MILLIS);
            return Map.of();
        }
    }

    private void noteRuntimeMissing(String className) {
        if (runtimeMissingLogged.add(className)) {
            record("selfguard.runtime.missing class=" + className);
        }
    }

    private static boolean isSha256Hex(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char ch = value.charAt(i);
            if (!((ch >= '0' && ch <= '9') || (ch >= 'a' && ch <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private boolean attemptRestore(String className) {
        byte[] standard = standardBytes.get(className);
        if (standard == null) {
            record("selfguard.restore.unavailable class=" + className + " reason=no-standard-bytes");
            return false;
        }
        Restorer current = restorer;
        if (current == null) {
            record("selfguard.restore.unavailable class=" + className + " reason=no-restorer");
            return false;
        }
        try {
            boolean done = current.restore(className, standard.clone());
            if (!done) {
                record("selfguard.restore.failed class=" + className);
            }
            return done;
        } catch (Throwable failure) {
            record("selfguard.restore.error class=" + className + " error=" + failure);
            return false;
        }
    }

    // ===================== 合法自更新窗口 =====================

    /** 打开基线更新窗口；{@code millis <= 0} 等价于立即关闭。 */
    public synchronized void beginBaselineUpdateWindow(long millis) {
        long window = Math.max(0L, millis);
        updateWindowUntilMillis = window == 0L ? 0L : System.currentTimeMillis() + window;
        record("selfguard.baseline.window.open millis=" + window);
    }

    public synchronized void endBaselineUpdateWindow() {
        updateWindowUntilMillis = 0L;
        record("selfguard.baseline.window.close");
    }

    public boolean isUpdateWindowOpen() {
        return System.currentTimeMillis() < updateWindowUntilMillis;
    }

    // ===================== 状态查询 =====================

    public synchronized int tamperCount(String className) {
        return tamperStreaks.getOrDefault(className, 0);
    }

    public synchronized boolean isContested(String className) {
        return contested.contains(className);
    }

    public synchronized Set<String> contestedClasses() {
        return Set.copyOf(contested);
    }

    /** 清空连续计数与 contested（测试/管理员处置用；不清基线）。 */
    public synchronized void clearTamperState() {
        tamperStreaks.clear();
        contested.clear();
    }

    // ===================== 资源与日志 =====================

    private byte[] readClassBytes(String className) {
        String resource = className.replace('.', '/') + ".class";
        ClassLoader source = loader;
        try (InputStream in = source == null
                ? ClassLoader.getSystemResourceAsStream(resource)
                : source.getResourceAsStream(resource)) {
            return in == null ? null : in.readAllBytes();
        } catch (IOException | RuntimeException | LinkageError failure) {
            return null;
        }
    }

    private void record(String line) {
        Consumer<String> sink = logSink;
        if (sink != null) {
            try {
                sink.accept(line);
            } catch (Throwable ignored) {
                // 日志接收器失败不能影响自保护
            }
            return;
        }
        Path target = logFile;
        if (target == null) {
            return;
        }
        try {
            Path parent = target.toAbsolutePath().getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(target, line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ignored) {
            // 写日志失败只静默降级，绝不因为日志影响检测
        }
    }
}
