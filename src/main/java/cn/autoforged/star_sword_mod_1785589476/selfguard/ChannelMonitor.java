package cn.autoforged.star_sword_mod_1785589476.selfguard;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/**
 * 三条独立通道的存活监控（P4）。
 *
 * <table>
 *   <caption>通道与 id</caption>
 *   <tr><th>id</th><th>信号</th><th>存活判定</th></tr>
 *   <tr><td>{@code native}</td><td>CFLH 回调计数（{@link LongSupplier}）</td><td>两次评估之间数值变化</td></tr>
 *   <tr><td>{@code agent}</td><td>fact 方法哨兵（{@link BooleanSupplier}）</td><td>本次返回 true</td></tr>
 *   <tr><td>{@code mod}</td><td>Java 心跳（{@link LongSupplier}）</td><td>两次评估之间数值变化</td></tr>
 * </table>
 *
 * <p>每 {@value #PERIOD_MILLIS} ms 评估一次：
 * <ul>
 *   <li>三条全活 ⇒ {@link State#OK}，无日志；</li>
 *   <li>两死一活 ⇒ {@link State#DEGRADED}，记 {@code channel.degraded id=<alive>}，
 *       顺序按 native &gt; agent &gt; mod；</li>
 *   <li>三条全死 ⇒ {@link State#CRITICAL}，原子写 {@code logs/star_sword.critical.txt}
 *       （每行含 {@code at=... pid=...}，保留最近 {@value #MAX_CRITICAL_LINES} 行）。</li>
 * </ul>
 *
 * <p>监控线程是 daemon，{@link #start()} / {@link #stop()} 幂等；异常信号一律按“死”处理，
 * 绝不让监控本身抛出。纯 JDK，测试可同步调用 {@link #evaluateNow()} 而不等 2 秒。
 */
public final class ChannelMonitor {

    /** 评估周期（规格：每 2s）。 */
    public static final long PERIOD_MILLIS = 2_000L;

    /** critical 文件默认位置（规格 §3）。 */
    public static final Path DEFAULT_CRITICAL_FILE = Paths.get("logs", "star_sword.critical.txt");

    /** 策略日志默认位置。 */
    public static final Path DEFAULT_LOG_FILE = Paths.get("logs", "star_sword_policy.log");

    /** critical 文件最多保留行数，避免无限增长。 */
    public static final int MAX_CRITICAL_LINES = 200;

    /** 通道状态。 */
    public enum State {
        OK,
        DEGRADED,
        CRITICAL
    }

    private final LongSupplier nativeAlive;
    private final BooleanSupplier agentAlive;
    private final LongSupplier modAlive;
    /** 4-4：mod 通道是否已经进入 server tick；未 tick 前不把 mod 写成 dead/不写 critical。 */
    private final BooleanSupplier modStarted;
    private final Path criticalFile;
    private final Path logFile;
    private final Consumer<String> logSink;

    private long lastNative;
    private long lastMod;
    private volatile State lastState = State.OK;
    private volatile String lastAliveId = "";

    private final AtomicBoolean running = new AtomicBoolean(false);
    private final Object lifecycleLock = new Object();
    private volatile Thread worker;

    public ChannelMonitor(LongSupplier nativeAlive, BooleanSupplier agentAlive, LongSupplier modAlive) {
        this(nativeAlive, agentAlive, modAlive, DEFAULT_CRITICAL_FILE, DEFAULT_LOG_FILE, null);
    }

    public ChannelMonitor(LongSupplier nativeAlive, BooleanSupplier agentAlive, LongSupplier modAlive,
                          Path criticalFile) {
        this(nativeAlive, agentAlive, modAlive, criticalFile, DEFAULT_LOG_FILE, null);
    }

    public ChannelMonitor(LongSupplier nativeAlive, BooleanSupplier agentAlive, LongSupplier modAlive,
                          Path criticalFile, Path logFile, Consumer<String> logSink) {
        this(nativeAlive, agentAlive, modAlive, criticalFile, logFile, logSink, () -> true);
    }

    public ChannelMonitor(LongSupplier nativeAlive, BooleanSupplier agentAlive, LongSupplier modAlive,
                          Path criticalFile, Path logFile, Consumer<String> logSink,
                          BooleanSupplier modStarted) {
        this.nativeAlive = nativeAlive;
        this.agentAlive = agentAlive;
        this.modAlive = modAlive;
        this.modStarted = modStarted == null ? () -> true : modStarted;
        this.criticalFile = criticalFile != null ? criticalFile : DEFAULT_CRITICAL_FILE;
        this.logFile = logFile;
        this.logSink = logSink;
        this.lastNative = readLong(nativeAlive);
        this.lastMod = readLong(modAlive);
    }

    /** 立即评估一次（测试/手动排查用）。返回整体状态。 */
    public synchronized State evaluateNow() {
        long nativeNow = readLong(nativeAlive);
        boolean nativeOk = nativeNow != lastNative;
        lastNative = nativeNow;

        boolean agentOk = readBoolean(agentAlive);

        long modNow = readLong(modAlive);
        boolean modOk = modNow != lastMod;
        lastMod = modNow;
        boolean modPending = !modStarted.getAsBoolean();

        int aliveCount = (nativeOk ? 1 : 0) + (agentOk ? 1 : 0) + (modOk ? 1 : 0);
        if (aliveCount == 0) {
            if (modPending) {
                // server tick 之前 mod 通道尚未启动：不写 critical，更不能写 mod=dead。
                lastAliveId = "mod-pending";
                lastState = State.DEGRADED;
                record("channel.critical.suppressed reason=mod-pending"
                        + " alive=0/3 deadline=server-tick");
                record("channel.degraded id=mod-pending alive=0/3 reason=not-yet-ticked");
                return State.DEGRADED;
            }
            lastAliveId = "";
            lastState = State.CRITICAL;
            String line = "at=" + Instant.now() + " pid=" + currentPid()
                    + " native=dead agent=dead mod=dead";
            writeCriticalLine(line);
            record("channel.critical alive=0/3 priority=native");
            return State.CRITICAL;
        }
        if (aliveCount == 1) {
            String id = nativeOk ? "native" : agentOk ? "agent" : "mod";
            lastAliveId = id;
            lastState = State.DEGRADED;
            record("channel.degraded id=" + id + " alive=1/3 priority=native>agent>mod");
            return State.DEGRADED;
        }
        // 2 或 3 条活：仍可用（规格：任一活 ⇒ ok），不记 degraded。
        lastAliveId = nativeOk ? "native" : agentOk ? "agent" : "mod";
        lastState = State.OK;
        return State.OK;
    }

    public State lastState() {
        return lastState;
    }

    /** 最近一次 DEGRADED 时唯一存活通道的 id；OK/CRITICAL 时为最近计算值/空串。 */
    public String lastAliveId() {
        return lastAliveId;
    }

    /** 启动 2s 周期 daemon 线程；重复调用无副作用。 */
    public void start() {
        synchronized (lifecycleLock) {
            if (!running.compareAndSet(false, true)) {
                return;
            }
            Thread thread = new Thread(() -> {
                while (running.get()) {
                    try {
                        Thread.sleep(PERIOD_MILLIS);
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
                        evaluateNow();
                    } catch (Throwable ignored) {
                        // evaluateNow 自身已兜底；这里防御未来改动
                    }
                }
            }, "StarSword-ChannelMonitor");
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
                    thread.join(500L);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    public boolean isRunning() {
        return running.get();
    }

    public Path criticalFile() {
        return criticalFile;
    }

    /** 监控线程是否为 daemon（未启动时返回 true，便于启动前断言）。 */
    public boolean workerIsDaemon() {
        Thread thread = worker;
        return thread == null || thread.isDaemon();
    }

    // ===================== critical 文件 =====================

    private void writeCriticalLine(String line) {
        List<String> lines = new ArrayList<>();
        try {
            if (Files.isRegularFile(criticalFile)) {
                lines.addAll(Files.readAllLines(criticalFile, StandardCharsets.UTF_8));
            }
        } catch (IOException | RuntimeException ignored) {
            lines.clear();
        }
        while (lines.size() >= MAX_CRITICAL_LINES) {
            lines.remove(0);
        }
        lines.add(line);
        String content = String.join(System.lineSeparator(), lines) + System.lineSeparator();
        writeAtomically(content);
    }

    private void writeAtomically(String content) {
        try {
            Path absolute = criticalFile.toAbsolutePath();
            Path parent = absolute.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Path temp = Files.createTempFile(parent, "selfguard-critical-", ".tmp");
            boolean moved = false;
            try {
                Files.writeString(temp, content, StandardCharsets.UTF_8);
                try {
                    Files.move(temp, criticalFile,
                            StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
                } catch (AtomicMoveNotSupportedException noAtomic) {
                    Files.move(temp, criticalFile, StandardCopyOption.REPLACE_EXISTING);
                }
                moved = true;
            } finally {
                if (!moved) {
                    Files.deleteIfExists(temp);
                }
            }
        } catch (IOException | RuntimeException ignored) {
            // critical 文件写失败不能反过来杀死监控线程
        }
    }

    private void record(String line) {
        Consumer<String> sink = logSink;
        if (sink != null) {
            try {
                sink.accept(line);
            } catch (Throwable ignored) {
                // ignore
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
            // 日志失败静默降级
        }
    }

    private static long currentPid() {
        try {
            return ProcessHandle.current().pid();
        } catch (Throwable unavailable) {
            return -1L;
        }
    }

    private static long readLong(LongSupplier supplier) {
        if (supplier == null) {
            return Long.MIN_VALUE;
        }
        try {
            return supplier.getAsLong();
        } catch (Throwable dead) {
            return Long.MIN_VALUE;
        }
    }

    private static boolean readBoolean(BooleanSupplier supplier) {
        if (supplier == null) {
            return false;
        }
        try {
            return supplier.getAsBoolean();
        } catch (Throwable dead) {
            return false;
        }
    }
}
