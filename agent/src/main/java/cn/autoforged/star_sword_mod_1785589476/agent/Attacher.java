package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.File;
import java.lang.reflect.Method;

/**
 * Helper process entry point used by the mod to install a method-layer channel.
 *
 * <p>Since JDK 9 a JVM may not attach to <em>itself</em> unless it was started with
 * {@code -Djdk.attach.allowAttachSelf=true}, and a mod cannot add JVM arguments to
 * the launcher that started the game. Attaching from a separate process has no such
 * restriction, which is exactly how ByteBuddy's {@code ByteBuddyAgent.install()}
 * solves the same problem.
 *
 * <p>Two payloads are supported:
 * <ul>
 *   <li><b>native</b>（JVMTI 原生 agent）：
 *       {@code java -cp <this jar> <AttacherClass> <pid> --lib <native-lib> [--lib-options <opts>]}
 *       —— 先 {@code loadAgentPath(绝对路径)}，失败再试 {@code loadAgentLibrary(同一路径)}
 *       （Windows 上绝对路径必须走 path 模式），最后才按"库名"走 {@code java.library.path}。
 *       成功打印 {@code [ss-agent] load OK channel=native mode=path|library}。</li>
 *   <li><b>java agent</b>（旧版行为，保持兼容）：
 *       {@code java -cp <this jar> <AttacherClass> <pid> <agent-jar> [options]}
 *       —— {@code loadAgent}，成功打印 {@code [ss-agent] attach OK ...}。</li>
 * </ul>
 *
 * <p>The attach API is used through reflection so that this jar still loads (and can
 * report a clear error) on runtimes that ship without the {@code jdk.attach} module.
 *
 * <p>退出码：{@code 0} 成功；{@code 1} attach / 加载失败；{@code 2} 参数错误；
 * {@code 3} 运行时不支持 {@code jdk.attach}。调用方（{@code PocAgentBootstrap}）只按退出码
 * 判定通道是否可用，并把结果写进 {@code AgentStatus}。
 */
public final class Attacher {

    /** 与 {@code ModLog.PROP_ACTIVE} / {@code AgentLog.ACTIVE_PROP} 同一个属性名。 */
    private static final String ACTIVE_PROP = "star_sword.log.active";

    /** 辅助进程同样只在开发环节输出：开关由 mod 通过 JVM 参数传进来。 */
    private static final boolean LOG = resolveLog();

    private Attacher() {
    }

    private static boolean resolveLog() {
        String value = System.getProperty(ACTIVE_PROP);
        if (value == null || value.isBlank()) {
            return true;
        }
        return !("false".equalsIgnoreCase(value) || "0".equals(value)
                || "no".equalsIgnoreCase(value) || "off".equalsIgnoreCase(value));
    }

    private static void out(String message) {
        if (LOG) {
            System.out.println(message);
        }
    }

    private static void err(String message) {
        if (LOG) {
            System.err.println(message);
        }
    }

    public static void main(String[] args) {
        if (args.length < 2) {
            err("usage: java -cp <agent.jar> " + Attacher.class.getName()
                    + " <pid> <agent-jar> [options]");
            err("   or: java -cp <agent.jar> " + Attacher.class.getName()
                    + " <pid> --lib <native-lib> [--lib-options <options>]");
            System.exit(2);
        }
        String pid = args[0];
        if ("--lib".equals(args[1])) {
            System.exit(attachNative(pid, args));
            return;
        }
        System.exit(attachJavaAgent(pid, args));
    }

    // ---------------------------------------------------------------- native（JVMTI）

    /**
     * 原生库加载：绝对路径优先 {@code loadAgentPath}，再 {@code loadAgentLibrary}；
     * 纯库名（文件不存在）走 {@code loadAgentLibrary}（{@code java.library.path}）。
     *
     * @return 进程退出码（0 成功 / 1 失败 / 2 参数 / 3 缺 jdk.attach）
     */
    private static int attachNative(String pid, String[] args) {
        String lib = null;
        String libOptions = "";
        // args[0] = pid, args[1] = "--lib"，从 i=1 开始解析（含 --lib 自身）
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--lib" -> {
                    if (i + 1 >= args.length) {
                        err("[ss-agent] --lib 缺少参数");
                        return 2;
                    }
                    lib = args[++i];
                }
                case "--lib-options" -> {
                    if (i + 1 >= args.length) {
                        err("[ss-agent] --lib-options 缺少参数");
                        return 2;
                    }
                    libOptions = args[++i];
                }
                default -> {
                    err("[ss-agent] 未知参数: " + args[i]);
                    return 2;
                }
            }
        }
        if (lib == null || lib.isBlank()) {
            err("[ss-agent] 缺少 --lib <原生库>");
            return 2;
        }
        Object vm = null;
        try {
            Class<?> vmType = Class.forName("com.sun.tools.attach.VirtualMachine");
            vm = vmType.getMethod("attach", String.class).invoke(null, pid);

            File file = new File(lib);
            boolean loaded;
            String mode;
            if (file.isFile()) {
                String abs = file.getAbsolutePath();
                loaded = loadPath(vmType, vm, abs, libOptions);
                mode = "path";
                if (!loaded) {
                    // 某些 JDK/平台上 loadAgentPath 不可用：再试 loadAgentLibrary(绝对路径)
                    loaded = loadLibrary(vmType, vm, abs, libOptions);
                    mode = "library";
                }
            } else {
                loaded = loadLibrary(vmType, vm, lib, libOptions);
                mode = "library";
            }
            if (loaded) {
                out("[ss-agent] load OK channel=native mode=" + mode + " lib=" + lib);
                return 0;
            }
            err("[ss-agent] native 加载失败 pid=" + pid + " lib=" + lib
                    + "（上面各行的异常类型/消息即失败原因）");
            return 1;
        } catch (ClassNotFoundException e) {
            err("[ss-agent] jdk.attach is missing in this runtime: " + e);
            return 3;
        } catch (Throwable t) {
            err("[ss-agent] attach FAILED pid=" + pid + ": " + t);
            printCause(t);
            return 1;
        } finally {
            detach(vm);
        }
    }

    private static boolean loadPath(Class<?> vmType, Object vm, String absPath, String options) {
        try {
            Method load = vmType.getMethod("loadAgentPath", String.class, String.class);
            load.invoke(vm, absPath, options);
            return true;
        } catch (Throwable t) {
            err("[ss-agent] loadAgentPath(mode=path) 失败: " + describe(t));
            return false;
        }
    }

    private static boolean loadLibrary(Class<?> vmType, Object vm, String lib, String options) {
        try {
            Method load = vmType.getMethod("loadAgentLibrary", String.class, String.class);
            load.invoke(vm, lib, options);
            return true;
        } catch (Throwable t) {
            err("[ss-agent] loadAgentLibrary(mode=library) 失败: " + describe(t));
            return false;
        }
    }

    // ---------------------------------------------------------------- java agent（旧版）

    /**
     * 旧版路径：{@code <pid> <agent-jar> [options]} → {@code loadAgent}。
     *
     * @return 进程退出码（0 成功 / 1 失败 / 3 缺 jdk.attach）
     */
    private static int attachJavaAgent(String pid, String[] args) {
        String agentJar = args[1];
        String options = args.length > 2 ? args[2] : "";
        Object vm = null;
        try {
            Class<?> vmType = Class.forName("com.sun.tools.attach.VirtualMachine");
            vm = vmType.getMethod("attach", String.class).invoke(null, pid);

            Method loadAgent = vmType.getMethod("loadAgent", String.class, String.class);
            loadAgent.invoke(vm, agentJar, options);
            out("[ss-agent] attach OK channel=java pid=" + pid + " agent=" + agentJar);
            return 0;
        } catch (ClassNotFoundException e) {
            err("[ss-agent] jdk.attach is missing in this runtime: " + e);
            return 3;
        } catch (Throwable t) {
            err("[ss-agent] attach FAILED pid=" + pid + ": " + t);
            printCause(t);
            return 1;
        } finally {
            detach(vm);
        }
    }

    private static void detach(Object vm) {
        if (vm == null) {
            return;
        }
        try {
            vm.getClass().getMethod("detach").invoke(vm);
        } catch (Throwable ignored) {
            // best effort
        }
    }

    private static String describe(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause.getClass().getName() + ": " + cause.getMessage();
    }

    private static void printCause(Throwable t) {
        if (!LOG) {
            return;
        }
        Throwable cause = t.getCause() != null ? t.getCause() : t;
        cause.printStackTrace(System.err);
    }
}
