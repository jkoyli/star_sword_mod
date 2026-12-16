package cn.autoforged.star_sword_early;

import java.net.URL;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.CodeSource;
import java.security.Permission;
import java.security.ProtectionDomain;
import java.time.Instant;
import java.util.Locale;

/**
 * <b>启动/运行期通用防护（实验 2）</b>：<b>默认开启</b>，显式 {@code -Dstar_sword.earlyguard=off}
 *（及 {@code false}/{@code 0}/{@code no}）可关闭；{@code -Dstar_sword.earlyentry=off} 时也不安装。
 *
 * <p>目的：在 provider 实例化（{@code clinit}）阶段先于其他 ITS 装上，对“调用来源属于
 * {@code mods/} 且非我方”的代码阻断<b>启动外部进程</b>（{@code ProcessBuilder.start} /
 * {@code Runtime.exec}）与<b>退出 JVM</b>（{@code System.exit} / {@code Runtime.exit/halt}），
 * 用于对抗在 ITS {@code clinit} 里“重启进程 + halt”的对手，以及运行期“关闭实例”。不点名任何对手类/方法：
 * 判据只有“调用来源（mods 目录、非我方包）+ 行为（exec/exit）”。不读取信任列表；所有非我方的 mods
 * 来源都按“未知模组”处理。
 *
 * <p>实现：{@link SecurityManager} 窗口（JDK 17 可用、已 deprecated）。仅覆写
 * {@code checkExec}/{@code checkExit}；{@code checkPermission} 全部放行，其余检查走父类默认
 * （默认实现最终调用 {@code checkPermission}，同样放行）。窗口在
 * {@code -Dstar_sword.earlyguard.windowSec=<秒>}（默认 {@value #DEFAULT_WINDOW_SEC}；0=不自动卸下，
 * 即默认整局保持）后自动卸下；也可显式 {@link #disarm(String)}。
 *
 * <p>约束：本类只 import 纯 JDK，不 import {@code net.minecraft*} / {@code net.minecraftforge*}；
 * 所有入口 try/catch，任何异常都不能阻断启动。默认开启；{@code -Dstar_sword.earlyguard=off} 时不安装。
 */
@SuppressWarnings("removal")
final class EarlyExecGuard {

    /** 开关：缺省开启；{@code off}/{@code false}/{@code 0}/{@code no} 关闭。 */
    static final String PROP_ENABLED = "star_sword.earlyguard";

    /** 窗口时长（秒）；缺省 {@value #DEFAULT_WINDOW_SEC}（0 = 不自动卸下，整局保持）。 */
    static final String PROP_WINDOW_SEC = "star_sword.earlyguard.windowSec";

    static final int DEFAULT_WINDOW_SEC = 0;

    /** 被拦调用栈日志（相对游戏目录）。 */
    static final String LOG_RELATIVE = "logs/star_sword_early_guard.log";

    private static final String SELF_PREFIX_EARLY = "cn.autoforged.star_sword_early.";
    private static final String SELF_PREFIX_MAIN = "cn.autoforged.star_sword_mod_1785589476.";
    private static final String[] SELF_PREFIXES = {SELF_PREFIX_EARLY, SELF_PREFIX_MAIN};
    /** 本类（含内部类/匿名类）的栈帧不属于“调用来源”，必须跳过。 */
    private static final String GUARD_CLASS_PREFIX = "cn.autoforged.star_sword_early.EarlyExecGuard";

    private static final StackWalker WALKER =
            StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

    private static final Object LOCK = new Object();
    private static volatile SecurityManager installed;
    private static volatile long deadlineNanos;
    private static volatile Thread timer;

    private EarlyExecGuard() {
    }

    // ===================== 开关 / 状态 =====================

    static boolean enabled() {
        try {
            String value = System.getProperty(PROP_ENABLED);
            if (value == null) {
                return true;
            }
            String v = value.trim().toLowerCase(Locale.ROOT);
            if (v.isEmpty()) {
                return true;
            }
            return !("off".equals(v) || "false".equals(v) || "0".equals(v) || "no".equals(v));
        } catch (Throwable ignored) {
            return true;
        }
    }

    static int windowSeconds() {
        try {
            String value = System.getProperty(PROP_WINDOW_SEC);
            if (value == null || value.isBlank()) {
                return DEFAULT_WINDOW_SEC;
            }
            int parsed = Integer.parseInt(value.trim());
            if (parsed < 0) {
                return DEFAULT_WINDOW_SEC;
            }
            return parsed;
        } catch (Throwable ignored) {
            return DEFAULT_WINDOW_SEC;
        }
    }

    /** 当前是否由本类持有 SecurityManager。 */
    static boolean isInstalled() {
        try {
            SecurityManager current = System.getSecurityManager();
            return current != null && current == installed;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 供诊断/测试读取：窗口是否仍开放。 */
    static boolean isWindowOpen() {
        return isInstalled() && System.nanoTime() < deadlineNanos;
    }

    // ===================== 安装 / 卸下 =====================

    /**
     * 默认安装窗口；{@code -Dstar_sword.earlyguard=off} 或 {@code star_sword.earlyentry=off} 时不安装。
     * 幂等；已有其它 SecurityManager 时放弃安装（不覆盖、不削弱既有安全策略）。
     */
    static void installIfEnabled() {
        synchronized (LOCK) {
            if (installed != null) {
                return;
            }
            if (EntryActivation.isOff()) {
                return;
            }
            if (!enabled()) {
                return;
            }
            try {
                SecurityManager existing = System.getSecurityManager();
                if (existing != null) {
                    note("install.skip reason=existing-security-manager class="
                            + existing.getClass().getName());
                    return;
                }
                int window = windowSeconds();
                Manager manager = new Manager();
                System.setSecurityManager(manager);
                installed = manager;
                deadlineNanos = window > 0
                        ? System.nanoTime() + window * 1_000_000_000L
                        : Long.MAX_VALUE;
                startTimer(window);
                note("install.ok windowSec=" + (window > 0 ? String.valueOf(window) : "forever")
                        + " pid=" + currentPid());
            } catch (Throwable t) {
                // 安装失败（如 -Djava.security.manager=disallow）：只告警，不阻断启动。
                note("install.failed error=" + t);
            }
        }
    }

    /** 卸下本类安装的窗口；不是我们安装的就不动。 */
    static void disarm(String reason) {
        synchronized (LOCK) {
            SecurityManager mine = installed;
            if (mine == null) {
                return;
            }
            try {
                if (System.getSecurityManager() == mine) {
                    System.setSecurityManager(null);
                }
            } catch (Throwable t) {
                note("disarm.failed reason=" + reason + " error=" + t);
            } finally {
                installed = null;
                deadlineNanos = 0L;
                Thread t = timer;
                timer = null;
                if (t != null) {
                    try {
                        t.interrupt();
                    } catch (Throwable ignored) {
                        // best effort
                    }
                }
            }
            note("disarm reason=" + reason + " pid=" + currentPid());
        }
    }

    private static void startTimer(int windowSec) {
        if (windowSec <= 0) {
            return;
        }
        Thread t = new Thread(() -> {
            try {
                Thread.sleep(windowSec * 1000L);
            } catch (InterruptedException interrupted) {
                return;
            }
            disarm("window-expired");
        }, "star-sword-earlyguard-timer");
        t.setDaemon(true);
        timer = t;
        try {
            t.start();
        } catch (Throwable ignored) {
            // 定时器起不来时，checkExec/checkExit 里的超时判断仍会卸下窗口。
        }
    }

    // ===================== 判据 =====================

    /**
     * 找到第一个“有决定性”的调用帧：
     * <ul>
     *   <li>我方包 → 允许（返回 {@code null}）；</li>
     *   <li>code source 位于 {@code mods/} 的第三方类 → 阻断（返回该帧信息）；</li>
     *   <li>平台/JDK/ModLauncher/Forge 等非 mods、非我方帧 → 继续向上找。</li>
     * </ul>
     * 返回 {@code null} 表示允许；否则返回形如 {@code cn.x.Y#method} 的第三方调用方。
     */
    private static String modCaller() {
        try {
            return WALKER.walk(frames -> {
                String[] found = new String[1];
                frames.forEach(frame -> {
                    if (found[0] != null) {
                        return;
                    }
                    String className;
                    try {
                        className = frame.getClassName();
                    } catch (Throwable ignored) {
                        return;
                    }
                    if (className == null) {
                        return;
                    }
                    if (className.startsWith(GUARD_CLASS_PREFIX)) {
                        return;
                    }
                    if (isSelfClass(className)) {
                        found[0] = "";
                        return;
                    }
                    if (isModsOrigin(frame, className)) {
                        found[0] = className + "#" + frame.getMethodName();
                    }
                });
                return found[0];
            });
        } catch (Throwable t) {
            return null;
        }
    }

    private static boolean isSelfClass(String className) {
        for (String prefix : SELF_PREFIXES) {
            if (className.startsWith(prefix)) {
                return true;
            }
        }
        return false;
    }

    private static boolean isModsOrigin(StackWalker.StackFrame frame, String className) {
        try {
            Class<?> type = frame.getDeclaringClass();
            ProtectionDomain domain = type.getProtectionDomain();
            CodeSource source = domain == null ? null : domain.getCodeSource();
            URL location = source == null ? null : source.getLocation();
            if (location == null) {
                return false;
            }
            String text = location.toString().toLowerCase(Locale.ROOT).replace('\\', '/');
            return text.contains("/mods/");
        } catch (Throwable ignored) {
            // 拿不到来源（隐藏类/平台类）时不阻断：宁可放行也不误伤。
            return false;
        }
    }

    // ===================== SecurityManager =====================

    private static final class Manager extends SecurityManager {

        @Override
        public void checkPermission(Permission perm) {
            // 放行一切权限检查；本窗口只负责 checkExec / checkExit。
        }

        @Override
        public void checkPermission(Permission perm, Object context) {
            // 放行一切权限检查。
        }

        @Override
        public void checkExec(String cmd) {
            try {
                if (expireIfNeeded()) {
                    return;
                }
                String caller = modCaller();
                if (caller != null && !caller.isEmpty()) {
                    throw blocked("exec", String.valueOf(cmd), caller);
                }
            } catch (SecurityException blocked) {
                throw blocked;
            } catch (Throwable t) {
                // 判据自身异常时放行，避免把平台启动流程卡死。
            }
        }

        @Override
        public void checkExit(int status) {
            try {
                if (expireIfNeeded()) {
                    return;
                }
                String caller = modCaller();
                if (caller != null && !caller.isEmpty()) {
                    throw blocked("exit", "status=" + status, caller);
                }
            } catch (SecurityException blocked) {
                throw blocked;
            } catch (Throwable t) {
                // 同上：判据异常不阻断平台。
            }
        }
    }

    private static boolean expireIfNeeded() {
        if (System.nanoTime() >= deadlineNanos) {
            disarm("expired");
            return true;
        }
        return false;
    }

    private static SecurityException blocked(String kind, String target, String caller) {
        String safeTarget = target == null ? "" : target;
        if (safeTarget.length() > 240) {
            safeTarget = safeTarget.substring(0, 240) + "...";
        }
        String message = "star_sword earlyguard blocked " + kind
                + " caller=" + caller + " target=" + safeTarget;
        try {
            record(kind, safeTarget, caller);
        } catch (Throwable ignored) {
            // 记录失败不影响阻断。
        }
        return new SecurityException(message);
    }

    /** 被拦调用栈落盘 + stderr 一行。 */
    private static void record(String kind, String target, String caller) {
        StringBuilder text = new StringBuilder(512);
        text.append("at=").append(Instant.now())
                .append(" pid=").append(currentPid())
                .append(" blocked=").append(kind)
                .append(" caller=").append(caller)
                .append(" target=").append(target)
                .append(System.lineSeparator());
        try {
            StackTraceElement[] trace = new Throwable().getStackTrace();
            int limit = Math.min(trace.length, 48);
            for (int i = 0; i < limit; i++) {
                text.append("\tat ").append(trace[i]).append(System.lineSeparator());
            }
        } catch (Throwable ignored) {
            // stack trace is best effort
        }
        try {
            System.err.println("[star_sword:earlyguard] blocked=" + kind
                    + " caller=" + caller + " target=" + target);
        } catch (Throwable ignored) {
            // stderr may be unavailable
        }
        try {
            Path log = EntryActivation.gameDir().resolve(LOG_RELATIVE);
            Path parent = log.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            Files.writeString(log, text.toString(), StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
        } catch (Throwable ignored) {
            // 日志失败不能影响阻断。
        }
    }

    /** 诊断行写入同一日志（失败静默）。 */
    private static void note(String message) {
        try {
            System.err.println("[star_sword:earlyguard] " + message);
        } catch (Throwable ignored) {
            // stderr may be unavailable
        }
        try {
            Path log = EntryActivation.gameDir().resolve(LOG_RELATIVE);
            Path parent = log.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            String line = "at=" + Instant.now() + " pid=" + currentPid() + " " + message
                    + System.lineSeparator();
            Files.writeString(log, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND, StandardOpenOption.WRITE);
        } catch (Throwable ignored) {
            // 日志失败静默。
        }
    }

    private static long currentPid() {
        try {
            return ProcessHandle.current().pid();
        } catch (Throwable ignored) {
            return -1L;
        }
    }
}
