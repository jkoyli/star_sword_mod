package cn.autoforged.star_sword_mod_1785589476.selfguard;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyBootstrap;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime;

import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.LongSupplier;
import java.util.function.Supplier;

/**
 * 自保护 + 三通道监控的<b>运行期接线</b>（P4，纯 JDK 逻辑）。
 *
 * <p>本类把已经实现好的三个部件接到真实运行环境：
 * <ul>
 *   <li>{@link SelfGuard}：基线文件 {@code config/star_sword/selfguard.baseline.tsv}，
 *       日志 {@code logs/star_sword_policy.log}，默认关键类清册
 *       {@link SelfGuard#DEFAULT_CRITICAL_CLASSES}，恢复器 {@link SelfGuardRestorer}；</li>
 *   <li>{@link ChannelMonitor}：native = {@link NativePulse#cflhCount()}，
 *       agent = {@link AgentHooks#agentAttached()}，mod = {@link AgentHooks#serverTickCount()}；</li>
 *   <li>策略热读：每个 tick 从 {@code PolicyRuntime.snapshot().value("selfguard")} 取档位，
 *       缺失时回落系统属性 {@value SelfGuard#PROP_MODE}，再默认 {@code report}。</li>
 * </ul>
 *
 * <h2>线程与节流</h2>
 * <p>{@link #start()} 启动一个名为 {@value #THREAD_NAME} 的 daemon 线程，每
 * {@value #PERIOD_MILLIS}ms 调一次 {@link #tick()}。tick 内部有最小间隔
 * {@value #MIN_TICK_INTERVAL_MILLIS}ms：native 线程（或命令面）也可以调
 * {@link #tick()}，重复调用不会双倍检测/刷日志。{@link #start()}/{@link #stop()} 幂等。
 *
 * <h2>contested 升级</h2>
 * <p>{@link SelfGuard} 在同一个类连续 5 次被改时自己记 {@code selfguard.contested}；
 * 本类只负责“新增”的升级动作：写
 * {@code selfguard.contested.escalated class=...} 到策略日志，并追加一行到
 * {@code logs/star_sword.alert.txt}（含时间与类名）。恢复后再次 contested 会再次升级。
 *
 * <h2>通道全死</h2>
 * <p>{@link ChannelMonitor} 自己写 {@code logs/star_sword.critical.txt}；本类在进入
 * CRITICAL 的那一次额外追加一行，补充 {@code lastAlive=... lastAliveAt=... recentTampered=...}
 * （ChannelMonitor 的格式保持不变，{@code tools/SelfGuardTest} 的 101 项断言不受影响）。
 *
 * <h2>状态接口</h2>
 * <p>给 {@code AgentStatus}/I2 用的静态只读接口：{@link #statusLine()}、
 * {@link #recoverySummary()}、{@link #heartbeatChannel()}、{@link #heartbeatSelfguard()}、
 * {@link #tickCount()}、{@link #selfguardRestored()}。seat 通过反射读
 * {@code entry.SeatGuardRuntime.statusLine()}，不存在时返回 {@code seat=unknown}。
 *
 * <p>本类不 import Minecraft/Forge；{@code AgentHooks} 的读值通过反射完成
 * （离线测试进程里没有 MC 类时安全回落），因此纯 JDK 测试也能构造本类。
 */
public final class GuardRuntime {

    /** 监控线程名（现场排查按这个名字找线程）。 */
    public static final String THREAD_NAME = "StarSword-GuardRuntime";

    /** 监控线程周期（规格：2s）。 */
    public static final long PERIOD_MILLIS = 2_000L;

    /** tick 最小间隔：native 线程高频调用时仍沿用一次最近结果。 */
    public static final long MIN_TICK_INTERVAL_MILLIS = 1_900L;

    /** 升级告警文件默认位置。 */
    public static final Path DEFAULT_ALERT_FILE = Paths.get("logs", "star_sword.alert.txt");

    /** 最近 tampered 类最多保留多少个（critical 行用）。 */
    public static final int MAX_RECENT_TAMPERED = 8;

    private static final Object GLOBAL_LOCK = new Object();
    private static volatile GuardRuntime global;

    /** AgentHooks 的类名（字符串，避免离线测试进程在类加载期解析 MC 类型）。 */
    private static final String AGENT_HOOKS_CLASS =
            "cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks";

    private static volatile Method agentAttachedMethod;
    private static volatile Method serverTickMethod;
    private static volatile boolean agentHooksUnavailable;

    private final Config config;
    private final Object lifecycleLock = new Object();
    private final Object tickLock = new Object();
    private final Object contestedLock = new Object();
    private final Object tamperedLock = new Object();
    private final AtomicBoolean running = new AtomicBoolean(false);

    private volatile Thread worker;
    private volatile SelfGuard selfGuard;
    private volatile ChannelMonitor monitor;

    private long lastTickAtMillis;
    private boolean ticked;
    private long lastCheckAtMillis;
    private volatile int lastCheckTampered;
    private volatile int restoredTotal;
    private volatile long ticks;
    private volatile String channel = "critical";
    private volatile String lastAliveChannel = "";
    private volatile long lastAliveAtMillis;
    private boolean criticalLatched;
    private long restoreBackoffUntilMillis;
    private int restoreFailureStreak;
    private volatile String lastPolicySelfguardMode = "";

    private final Set<String> knownContested = new LinkedHashSet<>();
    private final LinkedHashSet<String> recentTampered = new LinkedHashSet<>();

    /**
     * 可注入配置：生产用默认值；离线测试替换路径/时钟/通道信号/关键类清册。
     *
     * <p>字段都是 public 的普通值，测试直接赋值即可；没有 setter 是为了避免
     * “看起来能热改、实际只在初始化时读一次”的假 API。
     */
    public static final class Config {
        /** 基线文件。 */
        public Path baselineFile = SelfGuard.DEFAULT_BASELINE_FILE;
        /** 策略日志（SelfGuard / ChannelMonitor / GuardRuntime 共用）。 */
        public Path policyLogFile = SelfGuard.DEFAULT_LOG_FILE;
        /** contested 升级告警文件。 */
        public Path alertFile = DEFAULT_ALERT_FILE;
        /** 全死 critical 文件（ChannelMonitor 写，GuardRuntime 追加一行）。 */
        public Path criticalFile = ChannelMonitor.DEFAULT_CRITICAL_FILE;
        /** 关键类资源加载器。 */
        public ClassLoader classLoader = GuardRuntime.class.getClassLoader();
        /** 关键类清册。 */
        public List<String> criticalClasses = SelfGuard.DEFAULT_CRITICAL_CLASSES;
        /** 恢复器；离线测试用假实现。 */
        public SelfGuard.Restorer restorer = new SelfGuardRestorer();
        /** 运行期方法字节码指纹来源；默认反射 nativecmd classdigest，离线测试可置 null。 */
        public SelfGuard.RuntimeDigestSource runtimeDigestSource = GuardRuntime::defaultRuntimeDigests;
        /** native 通道信号（默认读心跳文件）。 */
        /** native 存活信号：心跳新鲜时持续变化的脉冲，过期后冻结（见 NativePulse#freshPulse）。 */
    public LongSupplier nativeAlive = NativePulse::freshPulse;
        /** agent 通道信号（反射调用 AgentHooks，离线测试进程里安全回落 false）。 */
        public BooleanSupplier agentAlive = GuardRuntime::defaultAgentAlive;
        /** mod 通道信号（反射调用 AgentHooks，离线测试进程里安全回落 0）。 */
        public LongSupplier modAlive = GuardRuntime::defaultServerTicks;
        /** 4-4：mod 通道是否已进入 server tick（离线/无 AgentHooks 时按已启动处理）。 */
        public BooleanSupplier modStarted = GuardRuntime::defaultModChannelStarted;
        /** 策略 selfguard 档位；null 或返回空白时回落系统属性。 */
        public Supplier<String> policyMode = GuardRuntime::readPolicySelfguard;
        /** 时钟（测试用假时钟）。 */
        public LongSupplier clockMillis = System::currentTimeMillis;
        /** 监控线程周期。 */
        public long periodMillis = PERIOD_MILLIS;
        /** tick 最小间隔。 */
        public long minTickIntervalMillis = MIN_TICK_INTERVAL_MILLIS;
    }

    /** 生产默认配置。 */
    public GuardRuntime() {
        this(new Config());
    }

    /** 测试/自定义接线。 */
    public GuardRuntime(Config config) {
        this.config = config == null ? new Config() : config;
    }

    // ===================== 全局实例（给 AgentStatus / 模组入口） =====================

    /** 进程级唯一实例；只创建、不自动启动线程。 */
    public static GuardRuntime global() {
        GuardRuntime current = global;
        if (current != null) {
            return current;
        }
        synchronized (GLOBAL_LOCK) {
            if (global == null) {
                global = new GuardRuntime();
            }
            return global;
        }
    }

    /** 启动全局实例（幂等）。模组入口/early service 调它。 */
    public static void startGlobal() {
        global().start();
    }

    /** 停止全局实例（幂等）。 */
    public static void stopGlobal() {
        GuardRuntime current = global;
        if (current != null) {
            current.stop();
        }
    }

    /** 手动推进全局实例一次（native 线程/命令面用）。 */
    public static void tickGlobal() {
        global().tick();
    }

    // ===================== 生命周期 =====================

    /** 启动 2s daemon 线程；重复调用无副作用。 */
    public void start() {
        synchronized (lifecycleLock) {
            ensureInitialized();
            if (!running.compareAndSet(false, true)) {
                return;
            }
            Thread thread = new Thread(this::loop, THREAD_NAME);
            thread.setDaemon(true);
            worker = thread;
            thread.start();
        }
    }

    /** 停止监控线程；重复调用无副作用。 */
    public void stop() {
        synchronized (lifecycleLock) {
            if (!running.compareAndSet(true, false)) {
                return;
            }
            Thread thread = worker;
            worker = null;
            if (thread != null && thread != Thread.currentThread()) {
                thread.interrupt();
                try {
                    thread.join(1_000L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    /** 监控线程是否为 daemon（未启动时按 true 处理，便于启动前断言）。 */
    public boolean workerIsDaemon() {
        Thread thread = worker;
        return thread == null || thread.isDaemon();
    }

    /** restore 连续失败退避：15s → 60s → 300s（之后保持 300s）。 */
    static long restoreBackoffMillis(int failures) {
        if (failures <= 1) {
            return 15_000L;
        }
        if (failures == 2) {
            return 60_000L;
        }
        return 300_000L;
    }

    /**
     * 显式立即恢复（watchdog 的 {@code selfguard.restore} 命令/native 调用）。
     *
     * <p>绕过退避窗口，只对当前基线与标准字节做一次 restore；成功返回 true。
     * 不改变策略档位，不安装/卸载 transformer。
     */
    public static boolean forceRestoreNow() {
        GuardRuntime runtime = global();
        synchronized (runtime.tickLock) {
            runtime.ensureInitialized();
            SelfGuard guard = runtime.selfGuard;
            if (guard == null) {
                return false;
            }
            String previous = guard.mode();
            try {
                guard.mode(SelfGuard.MODE_RESTORE);
                SelfGuard.CheckResult result = guard.check();
                runtime.lastCheckAtMillis = runtime.clock();
                runtime.lastCheckTampered = result.tampered();
                if (result.restored() > 0) {
                    runtime.restoredTotal += result.restored();
                    runtime.restoreFailureStreak = 0;
                    runtime.restoreBackoffUntilMillis = 0L;
                    return true;
                }
                return false;
            } finally {
                guard.mode(previous);
            }
        }
    }

    private void loop() {
        long period = Math.max(1L, config.periodMillis);
        while (running.get()) {
            try {
                Thread.sleep(period);
            } catch (InterruptedException interrupted) {
                if (!running.get()) {
                    return;
                }
                continue;
            }
            if (!running.get()) {
                return;
            }
            try {
                tick();
            } catch (Throwable ignored) {
                // tick 自身已兜底；这里防御未来改动，绝不让监控线程退出。
            }
        }
    }

    // ===================== 一次 tick =====================

    /**
     * 执行一次检测（带最小间隔节流）。native 线程、2s 线程、命令面都可以调用。
     *
     * <p>节流窗口内直接返回，不重复 {@code SelfGuard.check()}、不重复写日志。
     */
    public void tick() {
        long now = clock();
        synchronized (tickLock) {
            if (ticked) {
                long elapsed = now - lastTickAtMillis;
                if (elapsed >= 0L && elapsed < Math.max(0L, config.minTickIntervalMillis)) {
                    return;
                }
            }
            lastTickAtMillis = now;
            ticked = true;
            try {
                executeTick(now);
            } catch (Throwable failure) {
                appendPolicyLine("guardruntime.tick.error "
                        + failure.getClass().getSimpleName()
                        + (failure.getMessage() == null ? "" : " " + oneLine(failure.getMessage())));
            }
        }
    }

    private void executeTick(long now) {
        ensureInitialized();
        SelfGuard guard = selfGuard;
        if (guard == null) {
            return;
        }

        // 1) 策略热读 + 热切换。restore 失败时按 15s→60s→300s 退避，退避窗口内只检测
        //    （等价 report），不做写回，避免 2s 热循环反复 redefine。
        String mode = resolveSelfguardMode();
        if (!mode.equals(lastPolicySelfguardMode)) {
            lastPolicySelfguardMode = mode;
            appendPolicyLine("guardruntime.selfguard.mode=" + mode);
        }
        boolean restoreBackoff = "restore".equals(mode) && now < restoreBackoffUntilMillis;
        String effectiveMode = restoreBackoff ? "report" : mode;
        if (!effectiveMode.equals(guard.mode())) {
            guard.mode(effectiveMode);
        }

        // 2) 自保护检测（report 只记录；restore 由 SelfGuardRestorer 写回并自校验）。
        SelfGuard.CheckResult result = guard.check();
        lastCheckAtMillis = now;
        lastCheckTampered = result.tampered();
        if (result.restored() > 0) {
            restoredTotal += result.restored();
            restoreFailureStreak = 0;
            restoreBackoffUntilMillis = 0L;
        } else if ("restore".equals(mode) && !restoreBackoff && result.tampered() > 0) {
            restoreFailureStreak++;
            long backoff = restoreBackoffMillis(restoreFailureStreak);
            restoreBackoffUntilMillis = now + backoff;
            appendPolicyLine("guardruntime.selfguard.restore.backoff failures="
                    + restoreFailureStreak + " backoffMs=" + backoff);
        }

        // 3) contested 新增 ⇒ 升级告警（SelfGuard 已经记过 selfguard.contested）。
        Set<String> contested = guard.contestedClasses();
        synchronized (contestedLock) {
            knownContested.retainAll(contested);
            for (String className : contested) {
                if (knownContested.add(className)) {
                    escalateContested(className, mode, now);
                }
            }
        }

        // 4) 三通道评估（不启动 ChannelMonitor 自己的线程，只用 evaluateNow）。
        ChannelMonitor.State state;
        try {
            state = monitor == null ? ChannelMonitor.State.CRITICAL : monitor.evaluateNow();
        } catch (Throwable ignored) {
            state = ChannelMonitor.State.CRITICAL;
        }
        handleChannelState(state, now);

        ticks++;
    }

    /** 首次使用时接线：loadBaseline 失败则 captureBaseline。 */
    private synchronized void ensureInitialized() {
        if (selfGuard != null) {
            return;
        }
        SelfGuard guard = new SelfGuard(config.classLoader, config.baselineFile, null,
                this::onSelfGuardLog, resolveSelfguardMode(), config.criticalClasses,
                config.restorer);
        guard.runtimeDigestSource(config.runtimeDigestSource);
        boolean loaded;
        try {
            loaded = guard.loadBaseline();
        } catch (Throwable failure) {
            loaded = false;
        }
        if (!loaded) {
            try {
                guard.captureBaseline(config.classLoader);
            } catch (Throwable failure) {
                appendPolicyLine("guardruntime.baseline.error "
                        + failure.getClass().getSimpleName()
                        + (failure.getMessage() == null ? "" : " " + oneLine(failure.getMessage())));
            }
        }
        monitor = new ChannelMonitor(config.nativeAlive, config.agentAlive, config.modAlive,
                config.criticalFile, null, this::onChannelLog, config.modStarted);
        selfGuard = guard;
    }

    // ===================== 策略热读 =====================

    /**
     * 默认运行期指纹来源：反射 {@code dispatch.NativeCmdClient.classDigests(List)}。
     *
     * <p>反射是为了保持本类纯 JDK 可测；测试进程没有 nativecmd 目录/类时返回空表，SelfGuard
     * 自动回落资源字节比较，不把“不可回读”误报成“未篡改”。
     */
    private static Map<String, String> defaultRuntimeDigests(Collection<String> classNames) {
        try {
            Class<?> type = Class.forName(
                    "cn.autoforged.star_sword_mod_1785589476.dispatch.NativeCmdClient",
                    false, GuardRuntime.class.getClassLoader());
            Method method = type.getMethod("classDigests", List.class);
            Object result = method.invoke(null, new ArrayList<>(classNames));
            if (result instanceof Map<?, ?> raw) {
                Map<String, String> out = new HashMap<>();
                for (Map.Entry<?, ?> entry : raw.entrySet()) {
                    if (entry.getKey() instanceof String key && entry.getValue() instanceof String value) {
                        out.put(key, value);
                    }
                }
                return out;
            }
        } catch (Throwable ignored) {
            // 无 nativecmd / 离线测试：明确回落，由 SelfGuard 记录 runtime.unavailable。
        }
        return Map.of();
    }

    /**
     * 默认 agent 通道信号：反射 {@code AgentHooks.agentAttached()}。
     *
     * <p>用反射而不是直接调用，是为了让纯 JDK 的离线测试进程在不带 MC/Forge 类时
     * 也能构造本类（直接引用会在类加载期解析 {@code net.minecraft.*}）。
     */
    public static boolean defaultAgentAlive() {
        Method method = agentHookMethod("agentAttached", true);
        if (method == null) {
            return false;
        }
        try {
            Object value = method.invoke(null);
            return value instanceof Boolean attached && attached;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 默认 mod 通道是否已启动：无 AgentHooks（离线/测试）视作已启动；否则看 serverTickCount>0。 */
    public static boolean defaultModChannelStarted() {
        Method method = agentHookMethod("serverTickCount", false);
        if (method == null) {
            return true;
        }
        return defaultServerTicks() > 0L;
    }

    /** 默认 mod 通道信号：反射 {@code AgentHooks.serverTickCount()}；离线回落 0。 */
    public static long defaultServerTicks() {
        Method method = agentHookMethod("serverTickCount", false);
        if (method == null) {
            return 0L;
        }
        try {
            Object value = method.invoke(null);
            return value instanceof Number ticks ? ticks.longValue() : 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    private static Method agentHookMethod(String name, boolean agentAttached) {
        Method cached = agentAttached ? agentAttachedMethod : serverTickMethod;
        if (cached != null) {
            return cached;
        }
        if (agentHooksUnavailable) {
            return null;
        }
        synchronized (GLOBAL_LOCK) {
            cached = agentAttached ? agentAttachedMethod : serverTickMethod;
            if (cached != null) {
                return cached;
            }
            if (agentHooksUnavailable) {
                return null;
            }
            try {
                Class<?> hooks = Class.forName(AGENT_HOOKS_CLASS, false,
                        GuardRuntime.class.getClassLoader());
                Method found = hooks.getMethod(name);
                if (agentAttached) {
                    agentAttachedMethod = found;
                } else {
                    serverTickMethod = found;
                }
                return found;
            } catch (Throwable unavailable) {
                agentHooksUnavailable = true;
                return null;
            }
        }
    }

    /** 默认策略来源：{@code PolicyBootstrap.get().snapshot().value("selfguard")}。 */
    public static String readPolicySelfguard() {
        try {
            PolicyRuntime runtime = PolicyBootstrap.get();
            if (runtime == null) {
                return "";
            }
            PolicyRuntime.Snapshot snapshot = runtime.snapshot();
            if (snapshot == null) {
                return "";
            }
            String value = snapshot.value("selfguard");
            return value == null ? "" : value;
        } catch (Throwable ignored) {
            return "";
        }
    }

    /** 当前生效档位（策略 → 系统属性 → report）。 */
    public String currentSelfguardMode() {
        return resolveSelfguardMode();
    }

    private String resolveSelfguardMode() {
        String raw = "";
        try {
            Supplier<String> supplier = config.policyMode;
            if (supplier != null) {
                String value = supplier.get();
                if (value != null) {
                    raw = value;
                }
            }
        } catch (Throwable ignored) {
            raw = "";
        }
        if (raw.isBlank()) {
            try {
                String property = System.getProperty(SelfGuard.PROP_MODE);
                if (property != null) {
                    raw = property;
                }
            } catch (SecurityException ignored) {
                // 受限环境按默认 report
            }
        }
        return SelfGuard.normalizeMode(raw);
    }

    // ===================== 日志与告警 =====================

    private void onSelfGuardLog(String line) {
        appendPolicyLine(line);
        if (line == null) {
            return;
        }
        if (line.startsWith("selfguard.tampered class=")) {
            noteTampered(classToken(line, "selfguard.tampered class="));
        } else if (line.startsWith("selfguard.contested class=")) {
            noteTampered(classToken(line, "selfguard.contested class="));
        }
    }

    private void onChannelLog(String line) {
        appendPolicyLine(line);
    }

    private void escalateContested(String className, String mode, long now) {
        String at = Instant.ofEpochMilli(now).toString();
        appendPolicyLine(at + " selfguard.contested.escalated class=" + className
                + " mode=" + mode);
        appendLine(config.alertFile, "at=" + at + " class=" + className
                + " event=selfguard.contested.escalated mode=" + mode);
    }

    private void handleChannelState(ChannelMonitor.State state, long now) {
        String aliveId = monitor == null ? "" : monitor.lastAliveId();
        if (state != ChannelMonitor.State.CRITICAL) {
            if (aliveId != null && !aliveId.isBlank()) {
                lastAliveChannel = aliveId;
                lastAliveAtMillis = now;
            }
            if (state == ChannelMonitor.State.OK) {
                channel = aliveId == null || aliveId.isBlank() ? "native" : aliveId;
            } else {
                channel = "degraded";
            }
            criticalLatched = false;
            return;
        }

        channel = "critical";
        if (criticalLatched) {
            return;
        }
        criticalLatched = true;
        String at = Instant.ofEpochMilli(now).toString();
        String line = "at=" + at
                + " lastAlive=" + (lastAliveChannel.isBlank() ? "none" : lastAliveChannel)
                + " lastAliveAt=" + (lastAliveAtMillis > 0L
                ? Instant.ofEpochMilli(lastAliveAtMillis).toString() : "none")
                + " recentTampered=" + recentTamperedText();
        appendLine(config.criticalFile, line);
        appendPolicyLine("guardruntime.channel.critical " + line);
    }

    private void noteTampered(String className) {
        if (className == null || className.isBlank()) {
            return;
        }
        synchronized (tamperedLock) {
            recentTampered.add(className);
            while (recentTampered.size() > MAX_RECENT_TAMPERED) {
                Iterator<String> iterator = recentTampered.iterator();
                if (iterator.hasNext()) {
                    iterator.next();
                    iterator.remove();
                }
            }
        }
    }

    private String recentTamperedText() {
        synchronized (tamperedLock) {
            if (recentTampered.isEmpty()) {
                return "none";
            }
            return String.join(",", recentTampered);
        }
    }

    private void appendPolicyLine(String line) {
        appendLine(config.policyLogFile, line);
    }

    private static void appendLine(Path file, String line) {
        if (file == null || line == null) {
            return;
        }
        try {
            Path absolute = file.toAbsolutePath();
            Path parent = absolute.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(absolute, line + System.lineSeparator(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
        } catch (IOException | RuntimeException ignored) {
            // 日志/告警失败不能反过来影响自保护
        }
    }

    private static String classToken(String line, String prefix) {
        if (line == null || !line.startsWith(prefix)) {
            return "";
        }
        String rest = line.substring(prefix.length()).strip();
        int space = rest.indexOf(' ');
        return space < 0 ? rest : rest.substring(0, space);
    }

    private long clock() {
        try {
            LongSupplier supplier = config.clockMillis;
            if (supplier != null) {
                return supplier.getAsLong();
            }
        } catch (Throwable ignored) {
            // 假时钟抛异常时退回系统时间
        }
        return System.currentTimeMillis();
    }

    // ===================== 只读状态（给 AgentStatus / I2） =====================

    /** 单行摘要：自保护 + 通道 + contested；静态入口给状态面板。 */
    public static String statusLine() {
        return global().status();
    }

    /** {@code recovery: seat=... selfguard=<mode>(<n>) channels=<...> contested=<n> ...}。 */
    public String status() {
        int restored = restoredTotal;
        int contested;
        String mode;
        SelfGuard guard = selfGuard;
        if (guard == null) {
            mode = resolveSelfguardMode();
            contested = 0;
        } else {
            mode = guard.mode();
            contested = guard.contestedClasses().size();
        }
        return "recovery: seat=" + seatToken()
                + " selfguard=" + mode + "(" + restored + ")"
                + " channels=" + channel
                + " contested=" + contested
                + " tampered=" + lastCheckTampered;
    }

    /**
     * 单行恢复摘要：{@code selfguard=<mode>(<n>)/tampered=<t> channels=<...> seat=<...>}。
     */
    public static String recoverySummary() {
        return global().recovery();
    }

    public String recovery() {
        int contested;
        String mode;
        SelfGuard guard = selfGuard;
        if (guard == null) {
            mode = resolveSelfguardMode();
            contested = 0;
        } else {
            mode = guard.mode();
            contested = guard.contestedClasses().size();
        }
        return "selfguard=" + mode + "(" + restoredTotal + ")/tampered=" + lastCheckTampered
                + " channels=" + channel
                + " seat=" + seatToken()
                + (contested > 0 ? " contested=" + contested : "");
    }

    /** 席位状态令牌：去掉 {@code seatguard=} 前缀，保证外层只拼一次 {@code seat=}。 */
    private static String seatToken() {
        String raw = seatStatus();
        String prefix = "seatguard=";
        return raw.startsWith(prefix) ? raw.substring(prefix.length()) : raw;
    }

    /** 心跳用的通道标签：native / agent / mod / degraded / critical。 */
    public static String heartbeatChannel() {
        return global().channelState();
    }

    public String channelState() {
        return channel;
    }

    /** 心跳用自保护标签：ok / tampered。 */
    public static String heartbeatSelfguard() {
        return global().selfguardState();
    }

    public String selfguardState() {
        SelfGuard guard = selfGuard;
        if (lastCheckTampered > 0) {
            return "tampered";
        }
        if (guard != null && !guard.contestedClasses().isEmpty()) {
            return "tampered";
        }
        return "ok";
    }

    /** 已执行的 tick 数（真实检测次数，非调用次数）。 */
    public static long tickCount() {
        return global().ticks;
    }

    public long ticksExecuted() {
        return ticks;
    }

    /** 累计恢复成功的类数。 */
    public static int selfguardRestored() {
        return global().restoredTotal;
    }

    public int restoredCount() {
        return restoredTotal;
    }

    public int lastTamperedCount() {
        return lastCheckTampered;
    }

    public long lastCheckAtMillis() {
        return lastCheckAtMillis;
    }

    public SelfGuard selfGuard() {
        return selfGuard;
    }

    public ChannelMonitor channelMonitor() {
        return monitor;
    }

    /** 反射读 seat 状态；类不存在/方法缺失/返回空均回落 {@code unknown}。 */
    private static String seatStatus() {
        try {
            Class<?> seat = Class.forName(
                    "cn.autoforged.star_sword_mod_1785589476.entry.SeatGuardRuntime");
            java.lang.reflect.Method method = seat.getMethod("statusLine");
            Object value = method.invoke(null);
            if (value != null && !String.valueOf(value).isBlank()) {
                return oneLine(String.valueOf(value));
            }
        } catch (Throwable ignored) {
            // seat 还没接线属于正常启动阶段
        }
        return "unknown";
    }

    private static String oneLine(String raw) {
        return raw == null ? "" : raw.replace('\r', ' ').replace('\n', ' ').strip();
    }
}
