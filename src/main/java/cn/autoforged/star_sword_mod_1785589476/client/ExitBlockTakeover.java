package cn.autoforged.star_sword_mod_1785589476.client;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Locale;

/**
 * exitblock 的"关停接管"：只在窗口关闭/退出路径上，把被中和的 {@code Runtime.halt}
 * 补成一次干净的关停（保存世界 → 停集成服务器 → 正常退出）。
 *
 * <p>为什么需要它：{@code exitblock=block} 把第三方模组类里的 {@code Runtime.halt}
 * 换成桥接并直接返回。如果这个 halt 在关窗路径上（例如对手把 halt 注入到
 * {@code Minecraft.close()} 的入口），返回之后原版会继续销毁 GLFW，却没有停集成服务器，
 * 于是出现"GLFW 已销毁、Server thread 仍在 tick"的竞态（实测崩溃点：
 * {@code GLFW.glfwGetTime} → {@code JNI.invokeD} Native Method NPE）。
 *
 * <p>来源判据（不依赖任何第三方模组名/类名）：
 * <ul>
 *   <li>线程名是渲染线程（{@code Render thread}）；</li>
 *   <li>调用栈处在原版关停阶段：{@code net.minecraft.client.Minecraft.close/destroy}
 *       （窗口销毁）或 {@code runTick} + {@code Window.shouldClose()==true}（用户点了 X）。</li>
 * </ul>
 * 业务代码在渲染线程上随便调用 halt、但栈里没有这些关停帧时，仍然是原来的"中和 + 日志"。
 *
 * <p>接管失败（异常 / 30s 超时 / 显式强制失败）一律 fail-open：记
 * {@code exitblock.takeover shutdown=failed} 后由桥接放行原始 {@code Runtime.halt}，
 * 绝不停在半关闭状态。
 *
 * <p>本类只用 {@code java.*} 与反射：它会被 common 侧桥接引用，不能带任何
 * {@code net.minecraft.client.*} 编译期依赖，否则专用服加载 {@code AgentHooks} 时会被
 * 客户端类拖累。
 */
public final class ExitBlockTakeover {

    /** 接管超时（毫秒）。默认 30000；测试可调小。 */
    public static final String PROP_TIMEOUT_MS = "star_sword.exitblock.takeoverTimeoutMs";

    /** 测试/反向验证用：强制接管失败，确认走 fail-open。 */
    public static final String PROP_FORCE_FAIL = "star_sword.exitblock.takeoverFail";

    public static final long DEFAULT_TIMEOUT_MS = 30_000L;

    public enum Outcome {
        /** 不是退出路径：调用方维持原行为（中和 + 日志）。 */
        NOT_EXIT_PATH,
        /** 接管完成：世界已保存、集成服务器已停。 */
        CLEAN,
        /** 接管失败：调用方必须放行原始 halt（fail-open）。 */
        FAILED
    }

    /** 一次接管的结论；{@link #logLine()} 是固定格式的日志行。 */
    public record Result(Outcome outcome, String reason, long tookMs, String detail) {

        public boolean isExitPath() {
            return outcome != Outcome.NOT_EXIT_PATH;
        }

        public String logLine() {
            if (outcome == Outcome.CLEAN) {
                return "exitblock.takeover shutdown=clean ok=1 tookMs=" + tookMs
                        + (detail == null || detail.isEmpty() ? "" : " " + detail);
            }
            if (outcome == Outcome.FAILED) {
                return "exitblock.takeover shutdown=failed ok=0 reason=" + reason
                        + " tookMs=" + tookMs;
            }
            return "exitblock.takeover shutdown=skipped ok=0 reason=not-exit-path";
        }
    }

    /** 真正执行"保存世界 → 停服务器"的动作；测试可替换。 */
    @FunctionalInterface
    public interface ShutdownAction {
        void run() throws Throwable;
    }

    private ExitBlockTakeover() {
    }

    // ===================== 来源判定（纯函数，可离线测） =====================

    /** 渲染线程名；大小写不敏感，兼容 "Render thread" / "render-thread"。 */
    public static boolean isRenderThread(String threadName) {
        if (threadName == null) {
            return false;
        }
        String value = threadName.trim().toLowerCase(Locale.ROOT);
        return value.contains("render");
    }

    /**
     * 是否处在原版关停阶段。
     *
     * @param frames            形如 {@code net.minecraft.client.Minecraft#close} 的栈帧
     * @param windowShouldClose GLFW 窗口是否已请求关闭；拿不到时传 {@code null}
     * @param running           {@code Minecraft.isRunning()}；拿不到时传 {@code null}
     */
    public static boolean isExitPath(String threadName, List<String> frames,
                                     Boolean windowShouldClose, Boolean running) {
        if (!isRenderThread(threadName) || frames == null || frames.isEmpty()) {
            return false;
        }
        boolean close = has(frames, "net.minecraft.client.Minecraft", "close");
        boolean destroy = has(frames, "net.minecraft.client.Minecraft", "destroy");
        if (close || destroy) {
            // close()/destroy() 本身就是"窗口销毁/退出"阶段；d 场景是直接调 close()，
            // 此时 shouldClose 可能还是 false，不能把它当必要条件。
            return true;
        }
        boolean runTick = has(frames, "net.minecraft.client.Minecraft", "runTick")
                || has(frames, "net.minecraft.client.Minecraft", "m_91383_");
        return runTick && Boolean.TRUE.equals(windowShouldClose);
    }

    /** 任意一帧等于 {@code className#method}（或 SRG 方法名）。 */
    private static boolean has(List<String> frames, String className, String method) {
        String prefix = className + "#";
        for (String frame : frames) {
            if (frame != null && frame.startsWith(prefix) && frame.endsWith("#" + method)) {
                return true;
            }
        }
        return false;
    }

    // ===================== 接管执行（纯逻辑，可离线测） =====================

    /**
     * 运行一次关停动作，带超时与异常兜底。
     *
     * <p>成功返回 {@link Outcome#CLEAN}；异常/超时/强制失败返回 {@link Outcome#FAILED}。
     * 本方法不调用 {@code System.exit}/{@code halt}——放行原始 halt 是调用方的职责，
     * 这样测试不会把自身 JVM 杀掉。
     */
    public static Result execute(ShutdownAction shutdown, long timeoutMs, boolean forceFail) {
        long start = System.nanoTime();
        if (forceFail) {
            return failed("forced", start, "test hook " + PROP_FORCE_FAIL + "=true");
        }
        if (shutdown == null) {
            return failed("no-action", start, "shutdown action is null");
        }
        long budget = timeoutMs <= 0 ? DEFAULT_TIMEOUT_MS : timeoutMs;
        Throwable[] error = new Throwable[1];
        Thread worker = new Thread(() -> {
            try {
                shutdown.run();
            } catch (Throwable t) {
                error[0] = t;
            }
        }, "exitblock-takeover-shutdown");
        worker.setDaemon(true);
        worker.start();
        try {
            worker.join(budget);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            worker.interrupt();
            return failed("interrupted", start, "interrupted while waiting for shutdown");
        }
        if (worker.isAlive()) {
            worker.interrupt();
            return failed("timeout", start, "exceeded " + budget + "ms");
        }
        if (error[0] != null) {
            return failed("exception", start, error[0].getClass().getName()
                    + ": " + String.valueOf(error[0].getMessage()));
        }
        return new Result(Outcome.CLEAN, "", millisSince(start), "");
    }

    private static Result failed(String reason, long start, String detail) {
        return new Result(Outcome.FAILED, reason, millisSince(start), detail);
    }

    private static long millisSince(long startNanos) {
        return Math.max(0L, (System.nanoTime() - startNanos) / 1_000_000L);
    }

    // ===================== 生产入口（栈 + 反射，不带 MC 编译期依赖） =====================

    /**
     * 由桥接在 block 档调用：判断是不是退出路径，是则尝试接管。
     *
     * <p>非退出路径返回 {@link Outcome#NOT_EXIT_PATH}，调用方保持"中和 + 日志"。
     */
    public static Result takeover(int code, String owner, String method, String call) {
        Target target;
        try {
            target = detect();
        } catch (Throwable t) {
            // 检测失败不等于退出路径：保守维持原行为（不接管）。
            return new Result(Outcome.NOT_EXIT_PATH, "detect-failed", 0L,
                    String.valueOf(t));
        }
        if (target == null) {
            return new Result(Outcome.NOT_EXIT_PATH, "not-exit-path", 0L, "");
        }
        line("exitblock.takeover shutdown=begin call=" + call
                + " code=" + code + " owner=" + owner + " method=" + method
                + " thread=\"" + Thread.currentThread().getName() + "\""
                + " stage=" + target.stage
                + " windowShouldClose=" + target.windowShouldClose
                + " running=" + target.running
                + " target=" + target.serverName);

        Result result = execute(() -> shutdownServer(target.mcClass), timeoutMs(), forceFail());
        line(result.logLine()
                + (result.outcome() == Outcome.FAILED ? " detail=" + result.detail() : ""));
        return result;
    }

    /** 接管成功后的正常退出：给原版 close() 一点时间收尾，再由我方类发 System.exit(0)。 */
    public static void scheduleExitAfterClean(long graceMs) {
        Thread exit = new Thread(() -> {
            try {
                Thread.sleep(Math.max(0L, graceMs));
            } catch (InterruptedException ignored) {
                Thread.currentThread().interrupt();
            }
            System.out.println("[ss-agent] exitblock.takeover exit=System.exit(0) source=own-class");
            System.exit(0);
        }, "exitblock-takeover-exit");
        exit.setDaemon(false);
        exit.start();
    }

    /** 接管超时；属性非法时回落 30s，夹在 100ms–120s。 */
    public static long timeoutMs() {
        try {
            String raw = System.getProperty(PROP_TIMEOUT_MS);
            if (raw == null || raw.isBlank()) {
                return DEFAULT_TIMEOUT_MS;
            }
            long value = Long.parseLong(raw.trim());
            return Math.max(100L, Math.min(120_000L, value));
        } catch (Throwable ignored) {
            return DEFAULT_TIMEOUT_MS;
        }
    }

    /** 反向验证：强制接管失败。 */
    public static boolean forceFail() {
        try {
            String raw = System.getProperty(PROP_FORCE_FAIL, "");
            String value = raw.trim().toLowerCase(Locale.ROOT);
            return "1".equals(value) || "true".equals(value) || "yes".equals(value)
                    || "on".equals(value) || "fail".equals(value);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static void line(String message) {
        System.out.println("[ss-agent] " + message);
    }

    // ---------------------------------------------------------------------

    private static final class Target {
        final Class<?> mcClass;
        final String stage;
        final Boolean windowShouldClose;
        final Boolean running;
        final String serverName;

        Target(Class<?> mcClass, String stage, Boolean windowShouldClose, Boolean running,
               String serverName) {
            this.mcClass = mcClass;
            this.stage = stage;
            this.windowShouldClose = windowShouldClose;
            this.running = running;
            this.serverName = serverName;
        }
    }

    /** 走一次栈 + 反射；不是退出路径返回 {@code null}。 */
    private static Target detect() {
        List<Frame> frames = StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE)
                .walk(stream -> stream.limit(64)
                        .map(f -> new Frame(f.getClassName(), f.getMethodName(),
                                f.getDeclaringClass()))
                        .toList());
        List<String> names = frames.stream().map(f -> f.className + "#" + f.method).toList();
        Class<?> mcClass = null;
        for (Frame frame : frames) {
            if ("net.minecraft.client.Minecraft".equals(frame.className)) {
                mcClass = frame.declaringClass;
                break;
            }
        }
        Object mc = mcClass == null ? null : staticInstance(mcClass);
        Boolean shouldClose = readShouldClose(mc);
        Boolean running = readRunning(mc);
        if (!isExitPath(Thread.currentThread().getName(), names, shouldClose, running)) {
            return null;
        }
        String stage = has(names, "net.minecraft.client.Minecraft", "close") ? "close"
                : has(names, "net.minecraft.client.Minecraft", "destroy") ? "destroy"
                : "window-close";
        Object server = readServer(mc);
        return new Target(mcClass, stage, shouldClose, running,
                server == null ? "none" : server.getClass().getName());
    }

    private static Object staticInstance(Class<?> mcClass) {
        try {
            Method getInstance = methodByName(mcClass, "getInstance", "m_91087_");
            return getInstance == null ? null : getInstance.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Boolean readShouldClose(Object mc) {
        if (mc == null) {
            return null;
        }
        try {
            Method getWindow = methodByName(mc.getClass(), "getWindow", "m_91268_");
            Object window = getWindow == null ? null : getWindow.invoke(mc);
            if (window == null) {
                return null;
            }
            Method shouldClose = methodByName(window.getClass(), "shouldClose", "m_85411_");
            Object value = shouldClose == null ? null : shouldClose.invoke(window);
            return value instanceof Boolean b ? b : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Boolean readRunning(Object mc) {
        if (mc == null) {
            return null;
        }
        try {
            Method isRunning = methodByName(mc.getClass(), "isRunning", "m_91396_");
            Object value = isRunning == null ? null : isRunning.invoke(mc);
            return value instanceof Boolean b ? b : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Object readServer(Object mc) {
        if (mc == null) {
            return null;
        }
        try {
            Method getServer = methodByName(mc.getClass(), "getSingleplayerServer", "m_91092_");
            return getServer == null ? null : getServer.invoke(mc);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * 原版关停：{@code IntegratedServer.halt(true)}。
     *
     * <p>{@code halt(true)} 会让服务器线程把玩家/区块落盘（{@code stopServer()}），
     * 再 join 服务器线程；所以本方法返回时世界已经保存、服务器线程已经结束。
     * 多人/已销毁路径没有集成服务器，直接视为 clean（进程退出由调用方保证）。
     */
    private static void shutdownServer(Class<?> mcClass) throws Throwable {
        Object mc = staticInstance(mcClass);
        Object server = readServer(mc);
        if (server == null) {
            line("exitblock.takeover shutdown=clean ok=1 detail=server=none"
                    + " (no integrated server; nothing to save)");
            return;
        }
        Method halt = method(server.getClass(), "halt", "m_7570_", boolean.class);
        if (halt == null) {
            throw new IllegalStateException("MinecraftServer.halt(boolean) not found on "
                    + server.getClass().getName());
        }
        long start = System.nanoTime();
        halt.invoke(server, Boolean.TRUE);
        line("exitblock.takeover shutdown=done server=" + server.getClass().getName()
                + " waitedMs=" + millisSince(start));
    }

    private static Method methodByName(Class<?> owner, String... names) {
        for (String name : names) {
            try {
                return owner.getMethod(name);
            } catch (Throwable ignored) {
                // try next name
            }
        }
        return null;
    }

    private static Method method(Class<?> owner, String nameA, String nameB,
                                 Class<?>... parameterTypes) {
        for (String name : new String[]{nameA, nameB}) {
            try {
                return owner.getMethod(name, parameterTypes);
            } catch (Throwable ignored) {
                // try next name
            }
        }
        return null;
    }

    private record Frame(String className, String method, Class<?> declaringClass) {
    }
}
