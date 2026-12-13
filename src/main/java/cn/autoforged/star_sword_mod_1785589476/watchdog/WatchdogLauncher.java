package cn.autoforged.star_sword_mod_1785589476.watchdog;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

/**
 * <b>进程外看门狗拉起器</b>（I2-B，纯 JDK）。
 *
 * <p>看门狗本体是 {@code tools/watchdog/StarSwordWatchdog.ps1}（Windows PowerShell 5.1，
 * 只用系统自带组件）。它读 {@code <GameDir>/logs/star_sword.heartbeat}，写
 * {@code logs/star_sword.watchdog.log/.alert.txt}、{@code .watchdog.lock}，并在需要时
 * 往 {@code config/star_sword/nativecmd/} 放 {@code seatguard.readd} / {@code selfguard.restore} /
 * {@code policy.reload} 请求。本类只负责<b>把它拉起来</b>，不解析它的输出、不等待它退出。
 *
 * <h2>脚本路径优先级</h2>
 * <ol>
 *   <li>系统属性 {@value #PROP_SCRIPT}；</li>
 *   <li>{@code <user.dir>/tools/watchdog/StarSwordWatchdog.ps1}；</li>
 *   <li>{@code <user.dir>/config/star_sword/watchdog/StarSwordWatchdog.ps1}。</li>
 * </ol>
 * 三处都不存在时只记 WARN {@code watchdog.start.skip reason=script-missing} 并返回
 * {@code false}，绝不抛异常、绝不阻断 mod 构造。
 *
 * <h2>命令行</h2>
 * <pre>
 * powershell.exe -NoProfile -ExecutionPolicy Bypass -File &lt;script&gt; -GameDir &lt;user.dir&gt; -ParentPid &lt;pid&gt;
 * </pre>
 * stdout/stderr 追加到 {@code <user.dir>/logs/star_sword.watchdog.out.log}；不等待子进程。
 * 看门狗自己按 {@code -ParentPid} 在游戏退出后退出；本类额外注册 shutdown hook
 * 在 JVM 收尾时 {@code destroy()} 子进程，避免残留窗口。
 *
 * <h2>单实例</h2>
 * <p>进程内用 {@link AtomicBoolean}：{@link #start()} 幂等（重复调用返回 {@code true} 且不再起第二个进程）。
 * 跨进程由脚本自己的 {@code star_sword.watchdog.lock} 负责（重复拉起会立即退出 0）。
 *
 * <h2>日志</h2>
 * <p>优先走模组的 {@code helper.ModLog}（反射调用，避免本类在纯 JDK 离线测试进程里被迫加载
 * log4j/Forge 类型）；ModLog 不可用（离线测试 / 极早期）时退回 {@code System.err}，仍然只 WARN。
 * 失败绝不影响游戏。
 */
public final class WatchdogLauncher {

    /** 脚本路径覆盖。 */
    public static final String PROP_SCRIPT = "star_sword.watchdog.script";

    /** 一键关闭（{@code off}/{@code false}）。默认开。 */
    public static final String PROP_ENABLED = "star_sword.watchdog";

    /** 看门狗 stdout/stderr 落盘位置（相对 user.dir）。 */
    public static final Path DEFAULT_OUT_LOG = Paths.get("logs", "star_sword.watchdog.out.log");

    /** 约定脚本位置（相对 user.dir，按顺序找）。 */
    private static final String[] DEFAULT_SCRIPT_PATHS = {
            "tools/watchdog/StarSwordWatchdog.ps1",
            "config/star_sword/watchdog/StarSwordWatchdog.ps1"
    };

    private static final String POWERSHELL = "powershell.exe";
    private static final String MOD_LOG_CLASS =
            "cn.autoforged.star_sword_mod_1785589476.helper.ModLog";
    private static final String WARN_PREFIX = "[star_sword:watchdog] WARN ";

    private static final AtomicBoolean STARTED = new AtomicBoolean(false);
    private static final AtomicBoolean SHUTDOWN_HOOK = new AtomicBoolean(false);
    private static final AtomicReference<Method> MOD_LOG = new AtomicReference<>();
    private static final AtomicBoolean MOD_LOG_UNAVAILABLE = new AtomicBoolean(false);

    private static volatile Process process;
    private static volatile Path script;
    private static volatile String lastError = "";

    private WatchdogLauncher() {
    }

    // ===================== 生命周期 =====================

    /**
     * 拉起看门狗进程（幂等）。任何失败只记 WARN 并返回 {@code false}。
     *
     * @return {@code true} = 已经/刚刚成功拉起；{@code false} = 被禁用或拉起失败
     */
    public static synchronized boolean start() {
        if (STARTED.get()) {
            return true;
        }
        if (!enabled()) {
            warn("watchdog.start.skip reason=disabled");
            return false;
        }

        Path resolved = resolveScript();
        if (resolved == null) {
            lastError = "script-missing";
            warn("watchdog.start.skip reason=script-missing"
                    + " hint=-D" + PROP_SCRIPT + "=<path>");
            return false;
        }

        String userDir = System.getProperty("user.dir", ".");
        Path outLog = Paths.get(userDir).resolve(DEFAULT_OUT_LOG).toAbsolutePath();
        try {
            Path parent = outLog.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            if (!Files.isRegularFile(outLog)) {
                Files.createFile(outLog);
            }
        } catch (IOException | RuntimeException ignored) {
            // 输出文件建不出来不影响拉起：ProcessBuilder 会再试一次。
        }

        long parentPid = currentPid();
        List<String> command = new ArrayList<>();
        command.add(POWERSHELL);
        command.add("-NoProfile");
        command.add("-ExecutionPolicy");
        command.add("Bypass");
        command.add("-File");
        command.add(resolved.toAbsolutePath().toString());
        command.add("-GameDir");
        command.add(userDir);
        command.add("-ParentPid");
        command.add(Long.toString(parentPid));

        try {
            ProcessBuilder builder = new ProcessBuilder(command);
            builder.directory(new File("."));
            builder.redirectOutput(ProcessBuilder.Redirect.appendTo(outLog.toFile()));
            builder.redirectError(ProcessBuilder.Redirect.appendTo(outLog.toFile()));
            Process child = builder.start();
            process = child;
            script = resolved;
            lastError = "";
            STARTED.set(true);
            registerShutdownHook();
            log("watchdog.start script=" + resolved.toAbsolutePath()
                    + " gameDir=" + userDir
                    + " parentPid=" + parentPid
                    + " pid=" + child.pid()
                    + " out=" + outLog);
            return true;
        } catch (Throwable throwable) {
            process = null;
            script = resolved;
            lastError = shortError(throwable);
            warn("watchdog.start.fail script=" + resolved.toAbsolutePath()
                    + " error=" + lastError);
            return false;
        }
    }

    /** 结束子进程（可选；主要靠脚本自己的 parent-pid 监视）。幂等。 */
    public static synchronized void stop() {
        STARTED.set(false);
        Process current = process;
        process = null;
        if (current != null && current.isAlive()) {
            try {
                current.destroy();
            } catch (Throwable ignored) {
                // 已经退出 / 无权限：忽略。
            }
        }
    }

    // ===================== 状态 =====================

    /**
     * 单行状态：{@code watchdog=running pid=<n> script=<path>} 或
     * {@code watchdog=stopped script=<path> lastError=<...>}。
     */
    public static String statusLine() {
        Process current = process;
        Path currentScript = script;
        String error = lastError;
        if (current != null && current.isAlive()) {
            return "watchdog=running pid=" + current.pid()
                    + (currentScript == null ? "" : " script=" + currentScript.toAbsolutePath());
        }
        StringBuilder builder = new StringBuilder("watchdog=stopped");
        if (currentScript != null) {
            builder.append(" script=").append(currentScript.toAbsolutePath());
        }
        if (error != null && !error.isBlank()) {
            builder.append(" lastError=").append(error);
        }
        return builder.toString();
    }

    /**
     * 按优先级解析脚本路径；都不存在返回 {@code null}（不抛）。
     *
     * <p>{@code public} 是为了让离线测试和状态面板复用同一套判定。
     */
    public static Path resolveScript() {
        String configured = System.getProperty(PROP_SCRIPT);
        if (configured != null && !configured.isBlank()) {
            Path path = Paths.get(configured.trim());
            return Files.isRegularFile(path) ? path : null;
        }
        for (String relative : DEFAULT_SCRIPT_PATHS) {
            Path path = Paths.get(relative);
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        return null;
    }

    private static boolean enabled() {
        String raw = System.getProperty(PROP_ENABLED, "on");
        return !("off".equalsIgnoreCase(raw) || "false".equalsIgnoreCase(raw));
    }

    private static long currentPid() {
        try {
            return ProcessHandle.current().pid();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static void registerShutdownHook() {
        if (!SHUTDOWN_HOOK.compareAndSet(false, true)) {
            return;
        }
        try {
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                Process current = process;
                if (current != null && current.isAlive()) {
                    try {
                        current.destroy();
                    } catch (Throwable ignored) {
                        // 收尾阶段失败不输出。
                    }
                }
            }, "starsword-watchdog-shutdown"));
        } catch (Throwable ignored) {
            // 钩子注册失败不影响看门狗本身（还有 parent pid 兜底）。
        }
    }

    // ===================== 日志 =====================

    private static void log(String message) {
        Method method = modLogMethod();
        if (method != null) {
            try {
                method.invoke(null, "agent", message);
                return;
            } catch (Throwable ignored) {
                // 反射失败（离线测试 / 类不可用）退回 stderr。
            }
        }
        println("[star_sword:watchdog] " + message);
    }

    private static void warn(String message) {
        Method method = modLogMethod();
        if (method != null) {
            try {
                method.invoke(null, "agent", message);
                return;
            } catch (Throwable ignored) {
                // 同上。
            }
        }
        println(WARN_PREFIX + message);
    }

    /** ModLog 反射句柄；不可用（离线测试没有 log4j/Forge）返回 null。 */
    private static Method modLogMethod() {
        Method cached = MOD_LOG.get();
        if (cached != null) {
            return cached;
        }
        if (MOD_LOG_UNAVAILABLE.get()) {
            return null;
        }
        try {
            Class<?> type = Class.forName(MOD_LOG_CLASS);
            Method method = type.getMethod("log", String.class, String.class);
            MOD_LOG.set(method);
            return method;
        } catch (Throwable unavailable) {
            MOD_LOG_UNAVAILABLE.set(true);
            return null;
        }
    }

    private static void println(String line) {
        try {
            System.err.println(line);
        } catch (Throwable ignored) {
            // 连 stderr 都不可用时静默。
        }
    }

    private static String shortError(Throwable throwable) {
        if (throwable == null) {
            return "unknown";
        }
        String message = throwable.getMessage();
        String text = throwable.getClass().getSimpleName()
                + (message == null || message.isBlank()
                ? "" : ":" + message.replace('\r', ' ').replace('\n', ' '));
        return text.length() <= 200 ? text : text.substring(0, 200);
    }

    /** 诊断保留：当前是否已拉起（不含子进程是否还活着）。 */
    public static boolean started() {
        return STARTED.get();
    }
}
