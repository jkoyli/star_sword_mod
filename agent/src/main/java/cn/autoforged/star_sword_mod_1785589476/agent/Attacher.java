package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.File;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Helper process entry point used by the mod to install a method-layer channel.
 *
 * <p>Since JDK 9 a JVM may not attach to <em>itself</em> unless it was started with
 * {@code -Djdk.attach.allowAttachSelf=true}, and a mod cannot add JVM arguments to
 * the launcher that started the game. Attaching from a separate process has no such
 * restriction, which is exactly how ByteBuddy's {@code ByteBuddyAgent.install()}
 * solves the same problem.
 *
 * <h2>进场阶梯（B2'，2026-12-11 修正版）</h2>
 *
 * <p>上一版设计里的两档（在 helper 里调用目标进程的 {@code JNI_GetCreatedJavaVMs} /
 * {@code loadAgent0}）<b>不成立</b>：helper 是独立进程，拿不到目标 JVM 的 {@code JavaVM*}，
 * 也不能在自己的进程里执行目标进程的 {@code instrument.dll!Agent_OnAttach}。真正的档位见下，
 * 按副作用从小到大排列；调用方（{@code PocAgentBootstrap}）保证阶梯不重试、每档最多一次：
 *
 * <table border="1">
 *   <caption>tiers owned by this helper</caption>
 *   <tr><th>tier</th><th>动作</th><th>入口</th></tr>
 *   <tr><td>1</td><td>{@code loadAgentPath(绝对 DLL, options)}</td><td>{@code --lib}</td></tr>
 *   <tr><td>2</td><td>{@code loadAgentLibrary(绝对路径或库名, options)}</td><td>{@code --lib}</td></tr>
 *   <tr><td>3</td><td>{@code loadAgent(agent jar, options)}</td><td>位置参数 java 模式</td></tr>
 *   <tr><td>4</td><td>{@code loadAgent(agent jar, 空 options)}，先 {@code null} 再 {@code ""}</td>
 *       <td>位置参数 + {@code --tier 4}</td></tr>
 *   <tr><td>6</td><td>{@code jcmd <pid> JVMTI.agent_load <dll> <options>}</td><td>{@code --jcmd}</td></tr>
 * </table>
 *
 * <p>档 5（游戏进程内自附加 {@code VirtualMachine.attach(self)}）只能在目标 JVM 里做，
 * 由 {@code PocAgentBootstrap} 负责；本类不假装能做。
 *
 * <p>每档都只记录、不中断：{@code [ss-agent] attach.ladder tier=<n> action=<name>
 * result=<ok|fail|skip> tookMs=<n> detail=...}。给调用方机器可读结果的可选项：
 * {@code --ladder-out <file>}（追加 TSV 行：tier、action、result、tookMs、detail）。
 *
 * <h2>退出码</h2>
 * <ul>
 *   <li>{@code 0} 成功（native 或 java 通道已加载）；</li>
 *   <li>{@code 1} 通用加载失败；{@code 2} 参数错误；{@code 3} 缺 {@code jdk.attach}；</li>
 *   <li>{@code 10} 被拒绝/被阻断：{@code Agent_OnAttach} 返回非 0（{@code BLOCKED_BY_JVMTI}）；</li>
 *   <li>{@code 11} 显式给出的原生库路径不存在（{@code NATIVE_LIB_NOT_FOUND}）；</li>
 *   <li>{@code 12} 原生库存在但加载/初始化失败；</li>
 *   <li>{@code 13} 档 4 两条空 options 变体都失败；{@code 14} 档 3 失败；</li>
 *   <li>{@code 15} jcmd 不可用（调用方记 skip，不算失败）；{@code 16} jcmd 执行失败。</li>
 * </ul>
 *
 * <p><b>返回值可见性实测</b>：{@code Agent_OnAttach} 返回非 0 时，JDK 抛
 * {@code AgentInitializationException}；其 {@code getMessage()} <b>不含</b>返回码，但异常对象带
 * {@code returnValue()}。这里两条路都试：先反射读 {@code returnValue}，再从消息里正则找
 * {@code code=N}；命中非 0 就上报 {@code exit=10}，<b>不改 native</b>。
 *
 * <p>旧版行为保持兼容（{@code tools/agent-channel-selftest.ps1} 依赖）：
 * {@code --lib} 成功打印 {@code load OK channel=native mode=path|library}；
 * java 模式成功打印 {@code attach OK channel=java}。
 */
public final class Attacher {

    /** 与 {@code ModLog.PROP_ACTIVE} / {@code AgentLog.ACTIVE_PROP} 同一个属性名。 */
    private static final String ACTIVE_PROP = "star_sword.log.active";

    /** 辅助进程同样只在开发环节输出：开关由 mod 通过 JVM 参数传进来。 */
    private static final boolean LOG = resolveLog();

    // ---- 退出码（PocAgentBootstrap.reasonForExit 按下表映射成 FailureReason） ----
    static final int EXIT_OK = 0;
    static final int EXIT_FAILED = 1;
    static final int EXIT_USAGE = 2;
    static final int EXIT_NO_ATTACH_API = 3;
    static final int EXIT_BLOCKED = 10;
    static final int EXIT_LIB_NOT_FOUND = 11;
    static final int EXIT_LOAD_FAILED = 12;
    static final int EXIT_TIER4_FAILED = 13;
    static final int EXIT_TIER3_FAILED = 14;
    static final int EXIT_JCMD_MISSING = 15;
    static final int EXIT_JCMD_FAILED = 16;

    /** 从异常消息里抓返回码：{@code code=10} / {@code return code 10} / {@code error 10}。 */
    private static final Pattern RETURN_CODE_IN_MESSAGE = Pattern.compile(
            "(?i)(?:return(?:ed)?\\s*(?:code|value)?|error(?:\\s*code)?)\\s*[=: ]\\s*(-?\\d+)");

    /**
     * jcmd 的返回码行（实测形态：{@code return code: 42}）。
     *
     * <p>为什么单独一条：jcmd 对非 0 的 {@code Agent_OnAttach} 返回仍然 exit=0，
     * 只看退出码会把"被拒绝"误判成"加载成功"。
     */
    private static final Pattern JCMD_RETURN_CODE = Pattern.compile(
            "(?i)return\\s*code\\s*:\\s*(-?\\d+)");

    /** 可选的结果文件：每档一行 TSV（调用方用它拼六档聚合摘要）。 */
    private static Path ladderOut;

    /**
     * ⑩ 豁免凭据（{@code --sskey <hex>} / {@code --sskey-file <path>} / 环境变量
     * {@code SS_ATTACHGUARD_SSKEY}）。装了 attachguard 的目标进程里，**任何**我方 helper
     * 都必须带它，否则 block 档会把我们自己的 reclaim 一起拒绝。
     */
    private static String sskeyOption = null;

    private Attacher() {
    }

    /** 把 sskey 追加进 options（没有 sskey 时原样返回）。 */
    private static String withSskey(String options) {
        if (sskeyOption == null || sskeyOption.isEmpty()) {
            return options;
        }
        return AttachGuard.appendSskey(options == null ? "" : options, sskeyOption);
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
            printUsage();
            System.exit(EXIT_USAGE);
        }
        // --ladder-out / --sskey / --sskey-file 可以出现在任意位置：先摘出来，再按剩下的位置参数分派。
        List<String> rest = new ArrayList<>(args.length);
        for (int i = 0; i < args.length; i++) {
            if ("--ladder-out".equals(args[i]) && i + 1 < args.length) {
                ladderOut = Path.of(args[++i]);
            } else if ("--sskey".equals(args[i]) && i + 1 < args.length) {
                sskeyOption = args[++i];
            } else if ("--sskey-file".equals(args[i]) && i + 1 < args.length) {
                String fromFile = AttachGuard.readKeyFile(Path.of(args[++i]));
                if (fromFile != null) {
                    sskeyOption = fromFile;
                }
            } else {
                rest.add(args[i]);
            }
        }
        if (sskeyOption == null) {
            String fromEnv = System.getenv("SS_ATTACHGUARD_SSKEY");
            if (fromEnv != null && !fromEnv.isBlank()) {
                sskeyOption = fromEnv.trim();
            }
        }
        if (rest.size() < 2) {
            printUsage();
            System.exit(EXIT_USAGE);
        }
        String pid = rest.get(0);
        String mode = rest.get(1);
        if ("--lib".equals(mode)) {
            System.exit(attachNative(pid, rest.toArray(new String[0])));
            return;
        }
        if ("--jcmd".equals(mode)) {
            System.exit(jcmdTier(pid, rest.toArray(new String[0])));
            return;
        }
        System.exit(attachJavaAgent(pid, rest.toArray(new String[0])));
    }

    private static void printUsage() {
        err("usage: java -cp <agent.jar> " + Attacher.class.getName()
                + " <pid> --lib <native-lib> [--lib-options <options>] [--ladder-out <tsv>]");
        err("   or: java -cp <agent.jar> " + Attacher.class.getName()
                + " <pid> --jcmd <native-lib> [--lib-options <options>]");
        err("   or: java -cp <agent.jar> " + Attacher.class.getName()
                + " <pid> <agent-jar> [options] [--tier 3|4]");
    }

    // ---------------------------------------------------------------- native（JVMTI）

    /**
     * 原生库加载（档 1 + 档 2）：绝对路径优先 {@code loadAgentPath}，再 {@code loadAgentLibrary}；
     * 两个动作都只尝试一次，第二条失败不会覆盖第一条的结论。
     *
     * @return 进程退出码（见类注释）
     */
    private static int attachNative(String pid, String[] args) {
        String lib = null;
        String libOptions = "";
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--lib" -> {
                    if (i + 1 >= args.length) {
                        err("[ss-agent] --lib 缺少参数");
                        return EXIT_USAGE;
                    }
                    lib = args[++i];
                }
                case "--lib-options" -> {
                    if (i + 1 >= args.length) {
                        err("[ss-agent] --lib-options 缺少参数");
                        return EXIT_USAGE;
                    }
                    libOptions = args[++i];
                }
                default -> {
                    if (args[i].startsWith("--")) {
                        err("[ss-agent] 未知参数: " + args[i]);
                        return EXIT_USAGE;
                    }
                }
            }
        }
        if (lib == null || lib.isBlank()) {
            err("[ss-agent] 缺少 --lib <原生库>");
            return EXIT_USAGE;
        }
        File file = new File(lib);
        boolean exists = file.isFile();
        String abs = exists ? file.getAbsolutePath() : lib;
        libOptions = withSskey(libOptions);

        Object vm = null;
        try {
            Class<?> vmType = Class.forName("com.sun.tools.attach.VirtualMachine");
            vm = vmType.getMethod("attach", String.class).invoke(null, pid);

            Attempt first = loadPath(vmType, vm, abs, libOptions);
            if (first.ok) {
                ladder(1, "loadAgentPath", "ok", first.millis, "mode=path lib=" + lib);
                out("[ss-agent] load OK channel=native mode=path lib=" + lib);
                return EXIT_OK;
            }
            ladder(1, "loadAgentPath", "fail", first.millis, first.detail);

            Attempt second = loadLibrary(vmType, vm, abs, libOptions);
            if (second.ok) {
                ladder(2, "loadAgentLibrary", "ok", second.millis, "mode=library lib=" + lib);
                out("[ss-agent] load OK channel=native mode=library lib=" + lib);
                return EXIT_OK;
            }
            ladder(2, "loadAgentLibrary", "fail", second.millis, second.detail);

            Integer blocked = first.blockedCode != null ? first.blockedCode : second.blockedCode;
            if (blocked != null && blocked != 0) {
                err("[ss-agent] native 被拒绝/被阻断 pid=" + pid + " lib=" + lib
                        + " exit=" + EXIT_BLOCKED + " rc=" + blocked);
                return EXIT_BLOCKED;
            }
            if (!exists) {
                err("[ss-agent] native 库不存在 pid=" + pid + " lib=" + lib
                        + " exit=" + EXIT_LIB_NOT_FOUND);
                return EXIT_LIB_NOT_FOUND;
            }
            err("[ss-agent] native 加载失败 pid=" + pid + " lib=" + lib
                    + "（上面各行的异常类型/消息即失败原因）");
            return EXIT_LOAD_FAILED;
        } catch (ClassNotFoundException e) {
            err("[ss-agent] jdk.attach is missing in this runtime: " + e);
            return EXIT_NO_ATTACH_API;
        } catch (Throwable t) {
            err("[ss-agent] attach FAILED pid=" + pid + ": " + t);
            printCause(t);
            return EXIT_FAILED;
        } finally {
            detach(vm);
        }
    }

    private static Attempt loadPath(Class<?> vmType, Object vm, String absPath, String options) {
        return invokeLoad("loadAgentPath", "loadAgentPath", vmType, vm,
                new Class<?>[]{String.class, String.class}, new Object[]{absPath, options});
    }

    private static Attempt loadLibrary(Class<?> vmType, Object vm, String lib, String options) {
        return invokeLoad("loadAgentLibrary", "loadAgentLibrary", vmType, vm,
                new Class<?>[]{String.class, String.class}, new Object[]{lib, options});
    }

    // ---------------------------------------------------------------- java agent（档 3 / 档 4）

    /**
     * 旧版 java agent 路径：{@code <pid> <agent-jar> [options]} → {@code loadAgent}（档 3）；
     * 带 {@code --tier 4} 时改为"两条空 options 变体"（档 4）。
     *
     * @return 进程退出码（见类注释）
     */
    private static int attachJavaAgent(String pid, String[] args) {
        List<String> positional = new ArrayList<>();
        int tier = 3;
        for (int i = 1; i < args.length; i++) {
            if ("--tier".equals(args[i]) && i + 1 < args.length) {
                try {
                    tier = Integer.parseInt(args[++i]);
                } catch (NumberFormatException e) {
                    err("[ss-agent] --tier 需要数字");
                    return EXIT_USAGE;
                }
            } else if (!args[i].startsWith("--")) {
                positional.add(args[i]);
            }
        }
        if (positional.size() < 1) {
            err("[ss-agent] 缺少 <agent-jar>");
            return EXIT_USAGE;
        }
        String agentJar = positional.get(0);
        String options = withSskey(positional.size() > 1 ? positional.get(1) : "");

        Object vm = null;
        try {
            Class<?> vmType = Class.forName("com.sun.tools.attach.VirtualMachine");
            vm = vmType.getMethod("attach", String.class).invoke(null, pid);

            if (tier == 4) {
                // 档 4：空 options 的两个变体（null / ""）。只对"按 options 白名单判自己人"的一类
                // 守卫有效：空 options 会被当成"没带身份"而放行；对按调用者路径判定的守卫无效。
                Attempt nullVariant = invokeLoad("loadAgent.options=null", "loadAgent", vmType, vm,
                        new Class<?>[]{String.class, String.class}, new Object[]{agentJar, null});
                if (nullVariant.ok) {
                    ladder(4, "loadAgent.options=null", "ok", nullVariant.millis,
                            "tier4 variant=null jar=" + agentJar);
                    out("[ss-agent] attach OK channel=java mode=tier4 variant=null agent=" + agentJar);
                    return EXIT_OK;
                }
                ladder(4, "loadAgent.options=null", "fail", nullVariant.millis, nullVariant.detail);

                Attempt emptyVariant = invokeLoad("loadAgent.options=empty", "loadAgent", vmType, vm,
                        new Class<?>[]{String.class, String.class}, new Object[]{agentJar, ""});
                if (emptyVariant.ok) {
                    ladder(4, "loadAgent.options=empty", "ok", emptyVariant.millis,
                            "tier4 variant=empty jar=" + agentJar);
                    out("[ss-agent] attach OK channel=java mode=tier4 variant=empty agent=" + agentJar);
                    return EXIT_OK;
                }
                ladder(4, "loadAgent.options=empty", "fail", emptyVariant.millis, emptyVariant.detail);
                err("[ss-agent] java agent 空 options 两条变体都失败 pid=" + pid
                        + " jar=" + agentJar);
                return EXIT_TIER4_FAILED;
            }

            Attempt load = invokeLoad("loadAgent", "loadAgent", vmType, vm,
                    new Class<?>[]{String.class, String.class}, new Object[]{agentJar, options});
            if (load.ok) {
                ladder(tier, "loadAgent", "ok", load.millis,
                        "mode=tier" + tier + " jar=" + agentJar);
                out("[ss-agent] attach OK channel=java pid=" + pid + " agent=" + agentJar);
                return EXIT_OK;
            }
            ladder(tier, "loadAgent", "fail", load.millis, load.detail);
            if (load.blockedCode != null && load.blockedCode != 0) {
                err("[ss-agent] java agent 被拒绝/被阻断 pid=" + pid
                        + " exit=" + EXIT_BLOCKED + " rc=" + load.blockedCode);
                return EXIT_BLOCKED;
            }
            err("[ss-agent] attach FAILED pid=" + pid + ": " + load.detail);
            return tier == 3 ? EXIT_TIER3_FAILED : EXIT_FAILED;
        } catch (ClassNotFoundException e) {
            err("[ss-agent] jdk.attach is missing in this runtime: " + e);
            return EXIT_NO_ATTACH_API;
        } catch (Throwable t) {
            err("[ss-agent] attach FAILED pid=" + pid + ": " + t);
            printCause(t);
            return EXIT_FAILED;
        } finally {
            detach(vm);
        }
    }

    // ---------------------------------------------------------------- jcmd（档 6）

    /**
     * 档 6：{@code jcmd <pid> JVMTI.agent_load <dll> <options>}。jcmd 不可用记 skip（退出码 15，
     * 调用方按"跳过"处理，不计入失败）。
     */
    private static int jcmdTier(String pid, String[] args) {
        String lib = null;
        String options = "";
        for (int i = 1; i < args.length; i++) {
            switch (args[i]) {
                case "--jcmd" -> {
                    if (i + 1 >= args.length) {
                        return EXIT_USAGE;
                    }
                    lib = args[++i];
                }
                case "--lib-options" -> {
                    if (i + 1 >= args.length) {
                        return EXIT_USAGE;
                    }
                    options = args[++i];
                }
                default -> {
                    // 忽略未知参数
                }
            }
        }
        if (lib == null || lib.isBlank()) {
            err("[ss-agent] --jcmd 缺少 <原生库>");
            return EXIT_USAGE;
        }
        String exe = findJcmd();
        if (exe == null) {
            ladder(6, "jcmd.agent_load", "skip", 0, "jcmd-unavailable");
            out("[ss-agent] jcmd 不可用，tier 6 跳过");
            return EXIT_JCMD_MISSING;
        }
        List<String> command = new ArrayList<>();
        command.add(exe);
        command.add(pid);
        command.add("JVMTI.agent_load");
        command.add(new File(lib).getAbsolutePath());
        String jcmdOptions = withSskey(options);
        if (!jcmdOptions.isBlank()) {
            command.add(jcmdOptions);
        }
        long started = System.nanoTime();
        try {
            ProcessBuilder builder = new ProcessBuilder(command).redirectErrorStream(true);
            Process process = builder.start();
            String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8)
                    .trim();
            boolean finished = process.waitFor(30, TimeUnit.SECONDS);
            long millis = elapsedMillis(started);
            if (!finished) {
                process.destroyForcibly();
                ladder(6, "jcmd.agent_load", "fail", millis, "timeout");
                return EXIT_JCMD_FAILED;
            }
            String lower = output.toLowerCase(Locale.ROOT);            // 实测（2026-12-11）：jcmd 对 Agent_OnAttach 的非 0 返回**仍以退出码 0 结束**，
            // 只在 stdout 打一行 "return code: 42"。而库根本加载不了时它也 exit=0，只打
            // "<path> was not loaded."。所以退出码完全不可信，必须解析输出。
            if (lower.contains("was not loaded") || lower.contains("can't find dependent")) {
                ladder(6, "jcmd.agent_load", "fail", millis,
                        "notLoaded " + firstLine(output));
                err("[ss-agent] jcmd 未能加载原生库 pid=" + pid + " lib=" + lib);
                return EXIT_JCMD_FAILED;
            }
            Integer jcmdReturnCode = null;
            Matcher jcmdMatcher = JCMD_RETURN_CODE.matcher(output);
            if (jcmdMatcher.find()) {
                try {
                    jcmdReturnCode = Integer.parseInt(jcmdMatcher.group(1));
                } catch (NumberFormatException ignored) {
                    jcmdReturnCode = null;
                }
            }
            if (jcmdReturnCode == null) {
                ladder(6, "jcmd.agent_load", "fail", millis,
                        "no return-code line " + firstLine(output));
                err("[ss-agent] jcmd 输出没有 return code 行，按失败处理");
                return EXIT_JCMD_FAILED;
            }
            out("[ss-agent] attach.rc source=jcmd.returnCode code=" + jcmdReturnCode);
            if (jcmdReturnCode != 0) {
                ladder(6, "jcmd.agent_load", "fail", millis,
                        "returnCode=" + jcmdReturnCode + " " + firstLine(output));
                err("[ss-agent] jcmd 被拒绝/被阻断 pid=" + pid + " rc=" + jcmdReturnCode
                        + " exit=" + EXIT_BLOCKED);
                return EXIT_BLOCKED;
            }
            // return code 0 只代表"命令跑完"；调用方（PocAgentBootstrap）还会用 native 日志里
            // 新出现的 agent.start 做二次验证，验证不过按 skip 处理（jcmd 回退实测不可靠）。
            ladder(6, "jcmd.agent_load", "ok", millis, "returnCode=0");
            out("[ss-agent] jcmd returnCode=0 channel=native tier=6 lib=" + lib);
            return EXIT_OK;
        } catch (Throwable t) {
            ladder(6, "jcmd.agent_load", "fail", elapsedMillis(started), t.toString());
            err("[ss-agent] jcmd 执行失败: " + t);
            return EXIT_JCMD_FAILED;
        }
    }

    /** 当前 JDK 的 jcmd；找不到返回 {@code null}（档 6 记 skip）。 */
    private static String findJcmd() {
        String javaHome = System.getProperty("java.home");
        if (javaHome == null || javaHome.isBlank()) {
            return null;
        }
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
        File exe = Path.of(javaHome, "bin", windows ? "jcmd.exe" : "jcmd").toFile();
        return exe.isFile() ? exe.getAbsolutePath() : null;
    }

    // ---------------------------------------------------------------- shared helpers

    /** 一次加载尝试的结果。 */
    private static final class Attempt {
        final boolean ok;
        final long millis;
        final String detail;
        /** {@code Agent_OnAttach} 的非 0 返回码；{@code null} = 没拿到。 */
        final Integer blockedCode;

        Attempt(boolean ok, long millis, String detail, Integer blockedCode) {
            this.ok = ok;
            this.millis = millis;
            this.detail = detail;
            this.blockedCode = blockedCode;
        }
    }

    private static Attempt invokeLoad(String action, String methodName, Class<?> vmType, Object vm,
                                      Class<?>[] parameterTypes, Object[] arguments) {
        long started = System.nanoTime();
        try {
            Method load = vmType.getMethod(methodName, parameterTypes);
            load.invoke(vm, arguments);
            return new Attempt(true, elapsedMillis(started), "", null);
        } catch (Throwable t) {
            ReturnCode rc = extractReturnCode(t);
            if (rc != null) {
                out("[ss-agent] attach.rc source=" + rc.source + " code=" + rc.code
                        + " action=" + action);
            }
            return new Attempt(false, elapsedMillis(started), describe(t),
                    rc == null ? null : rc.code);
        }
    }

    /** 返回码提取结果（来源用于记录"消息里到底带不带 code"）。 */
    private static final class ReturnCode {
        final int code;
        final String source;

        ReturnCode(int code, String source) {
            this.code = code;
            this.source = source;
        }
    }

    /**
     * 从 attach 异常里取 {@code Agent_OnAttach} 的返回码。
     *
     * <p>顺序：异常对象的 {@code returnValue()}（JDK 的 {@code AgentInitializationException}
     * 有该方法，消息里不带码）→ 消息正则。取不到返回 {@code null}。
     */
    private static ReturnCode extractReturnCode(Throwable thrown) {
        Throwable cause = thrown;
        while (cause != null) {
            try {
                Method returnValue = cause.getClass().getMethod("returnValue");
                Object value = returnValue.invoke(cause);
                if (value instanceof Integer code) {
                    return new ReturnCode(code, "exception.returnValue");
                }
            } catch (Throwable ignored) {
                // 不是 AgentInitializationException，继续找 cause / 消息
            }
            cause = cause.getCause() == cause ? null : cause.getCause();
        }
        cause = thrown;
        while (cause != null) {
            String message = cause.getMessage();
            if (message != null) {
                Matcher matcher = RETURN_CODE_IN_MESSAGE.matcher(message);
                if (matcher.find()) {
                    try {
                        return new ReturnCode(Integer.parseInt(matcher.group(1)), "message");
                    } catch (NumberFormatException ignored) {
                        // 继续找下一个 cause
                    }
                }
            }
            cause = cause.getCause() == cause ? null : cause.getCause();
        }
        return null;
    }

    /** 记一行阶梯日志 + 可选写 TSV 结果（供调用方聚合六档摘要）。 */
    private static void ladder(int tier, String action, String result, long millis, String detail) {
        String safeDetail = detail == null ? "" : detail.replace('\r', ' ').replace('\n', ' ');
        String line = "[ss-agent] attach.ladder tier=" + tier + " action=" + action
                + " result=" + result + " tookMs=" + millis
                + (safeDetail.isBlank() ? "" : " detail=" + safeDetail);
        out(line);
        if (ladderOut == null) {
            return;
        }
        try {
            if (ladderOut.getParent() != null) {
                Files.createDirectories(ladderOut.getParent());
            }
            String tsv = tier + "\t" + action + "\t" + result + "\t" + millis + "\t"
                    + safeDetail.replace('\t', ' ') + System.lineSeparator();
            Files.writeString(ladderOut, tsv, StandardCharsets.UTF_8,
                    java.nio.file.StandardOpenOption.CREATE,
                    java.nio.file.StandardOpenOption.APPEND);
        } catch (Throwable ignored) {
            // 结果文件只影响聚合摘要，写不了不影响 attach 本身
        }
    }

    private static long elapsedMillis(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    private static String firstLine(String text) {
        if (text == null) {
            return "";
        }
        int newline = text.indexOf('\n');
        return (newline < 0 ? text : text.substring(0, newline)).trim();
    }

    private static String describe(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        String message = cause.getMessage();
        return cause.getClass().getName() + (message == null ? "" : ": " + message);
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

    private static void printCause(Throwable t) {
        if (!LOG) {
            return;
        }
        Throwable cause = t.getCause() != null ? t.getCause() : t;
        cause.printStackTrace(System.err);
    }
}
