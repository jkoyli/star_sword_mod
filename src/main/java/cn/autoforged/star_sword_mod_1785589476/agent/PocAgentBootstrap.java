package cn.autoforged.star_sword_mod_1785589476.agent;

import cn.autoforged.star_sword_mod_1785589476.helper.AgentStatus;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * Installs the method-layer channel ({@code java} agent or {@code native} JVMTI agent).
 *
 * <p><b>Enabled by default, and in {@code bridge} mode</b> — the mode that actually injects the
 * method-layer guards. Opt out with {@code -Dstar_sword.poc.agent=0} ({@code -PssAgent=0} on the
 * Gradle run tasks); use {@code -Dstar_sword.poc.mode=probe} if you only want the diagnostic
 * report without any bytecode change. Installing extracts the embedded helper jar, starts a
 * short-lived helper process and lets that helper {@code loadAgent}（java 通道）或
 * {@code loadAgentPath}（native 通道）into this JVM. Self-attachment from inside the JVM is refused
 * unless {@code -Djdk.attach.allowAttachSelf=true} was passed at launch, which a mod cannot do,
 * hence the helper process.
 *
 * <h2>通道选择（config 文件 + 系统属性；默认行为与只走 java agent 的旧版一致）</h2>
 * <p>取值统一经 {@link AgentConfig}：<b>系统属性（显式设置）> config 文件
 * {@code <gameDir>/config/star_sword/agent.properties} > 默认值</b>。用 config 文件是因为
 * 某些对抗实现的自重启会重建命令行白名单、把 {@code -Dstar_sword.*} 丢掉；系统属性保留为开发期覆盖。
 * <ul>
 *   <li>{@code star_sword.agent.channel} = {@code auto}（默认）/ {@code native} / {@code java}</li>
 *   <li>{@code star_sword.native.lib} – 原生库文件路径（显式指定）</li>
 *   <li>{@code star_sword.native.dir} – 原生库搜索目录</li>
 *   <li>{@code star_sword.native.options} – 追加给原生 agent 的 options（逗号分隔）</li>
 *   <li>{@code star_sword.poc.hooks} – native 成功后是否<b>追加</b> java 钩子（默认 {@code 1}；
 *       {@code 0}/{@code false} 关闭 = 旧的 native-only 行为）</li>
 * </ul>
 * 搜索/解析逻辑在 {@link NativeChannel}（纯 JDK，可离线测试）；安装结果写进
 * {@link AgentStatus#reportChannel} / {@link AgentStatus#reportHooks}，由
 * {@code /starsword agent status} 展示。
 *
 * <p><b>混合通道</b>：native（JVMTI 反腐蚀）与 java 钩子（功能注入）是叠加关系，不是替代关系。
 * native 就绪后仍会追加 java helper 安装 {@code AgentHooks} 钩子；只有显式
 * {@value HybridChannelPolicy#PROP_HOOKS}=0 才退回 native-only（仅反腐蚀）。
 *
 * <p>Optional system properties (java 通道/通用):
 * <ul>
 *   <li>{@code star_sword.poc.mode} – {@code bridge} (default), {@code probe} or {@code guard}</li>
 *   <li>{@code star_sword.poc.targets} – comma separated class names</li>
 *   <li>{@code star_sword.poc.mapping} – path to a named-to-SRG tsrg file</li>
 *   <li>{@code star_sword.poc.agent.jar} – use this jar instead of the embedded one</li>
 * </ul>
 *
 * <p>Everything is best effort: a failure is logged, the channel state is recorded, and the
 * game continues (数据层防御不受影响).
 */
public final class PocAgentBootstrap {

    private static final String ENABLE_PROPERTY = "star_sword.poc.agent";
    private static final String MODE_PROPERTY = "star_sword.poc.mode";
    private static final String AGENT_JAR_PROPERTY = "star_sword.poc.agent.jar";
    private static final String EMBEDDED_AGENT = "/agent/star_sword_agent.jar";

    /**
     * Agent 默认模式：{@code bridge} = 真正注入方法层防御。
     *
     * <p>只有显式指定 {@code -Dstar_sword.poc.mode=probe} 才会退化成“只看不改”的诊断模式；
     * 不指定时绝不能是 probe——那样 agent 一辈子在跑却不防任何东西。
     */
    static final String DEFAULT_MODE = "bridge";

    /** helper 进程等待上限（毫秒级）。 */
    private static final long HELPER_TIMEOUT_SECONDS = 30L;

    private PocAgentBootstrap() {
    }

    /**
     * Installs the method-layer channel. <b>Enabled by default</b> for shipped builds; set
     * {@code -Dstar_sword.poc.agent=0} to opt out (e.g. a server admin who does not want a
     * helper process, or an environment where {@code jdk.attach} is unavailable).
     *
     * <p>A failure is never silent: it is logged, {@link AgentStatus} records which channel (if any)
     * is live, and {@code /starsword agent status} reports it instead of pretending to be active.
     */
    public static void installIfEnabled() {
        String flag = System.getProperty(ENABLE_PROPERTY, "1");
        if (!truthy(flag)) {
            log("agent disabled by " + ENABLE_PROPERTY + "=" + flag
                    + " (method-layer defence off, data-layer defence still on)");
            AgentStatus.reportChannel(AgentStatus.Channel.NONE,
                    "已禁用（" + ENABLE_PROPERTY + "=" + flag + "）");
            return;
        }
        try {
            install();
        } catch (Throwable t) {
            // 异常栈整段进日志（log4j + 独立文件），不直接写 System.out。
            ModLog.log(ModLog.AGENT, "agent 安装失败，方法层防御不可用", t);
            AgentStatus.reportChannel(AgentStatus.Channel.NONE, "安装异常: " + t.getClass().getSimpleName());
        }
    }

    private static boolean truthy(String value) {
        return value != null && ("1".equals(value) || "true".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value));
    }

    private static void install() throws Exception {
        File agentJar = resolveAgentJar();
        String java = javaBinary();
        long pid = ProcessHandle.current().pid();
        Path gameDir = gameDir();
        String javaOptions = buildJavaAgentOptions();

        // 开关落 config：对抗实现的自重启会重建命令行白名单、丢掉 -Dstar_sword.*，所以默认从
        // <gameDir>/config/star_sword/agent.properties 读；系统属性仅作开发期覆盖。
        // 先接日志出口，再定位配置文件（解析日志走 ModLog.agent）。
        AgentConfig.setLogSink(message -> ModLog.log(ModLog.AGENT, message));
        AgentConfig.init(gameDir);

        NativeChannel.Plan plan = NativeChannel.plan(pid, agentJar, gameDir);
        log("通道选择 request=" + plan.request
                + " 尝试native=" + plan.tryNative
                + " 原生库=" + (plan.lib == null ? "<未找到>" : plan.lib.getAbsolutePath())
                + " | " + plan.reason);

        if (plan.tryNative) {
            if (plan.lib == null) {
                log("请求 native 通道但未找到原生库"
                        + "（可用 -D" + NativeChannel.PROP_LIB + "=<路径> 或 -D"
                        + NativeChannel.PROP_DIR + "=<目录> 指定）");
                if (!plan.javaFallback) {
                    AgentStatus.reportChannel(AgentStatus.Channel.NONE, "native 库未找到");
                    return;
                }
            } else {
                List<String> command = NativeChannel.nativeAttacherCommand(
                        java, agentJar, pid, plan.lib, plan.libOptions);
                if (runHelper(command)) {
                    log("native 通道已就绪 lib=" + plan.lib.getName()
                            + " options=" + plan.libOptions);
                    AgentStatus.reportChannel(AgentStatus.Channel.NATIVE, plan.lib.getName());
                    // native 负责反腐蚀；断根/清场/血量过滤/攻击取消等功能层仍依赖 Java 钩子。
                    // 所以 native 成功后不能直接 return，必须追加 java helper（除非显式关闭）。
                    appendJavaHooksIfEnabled(java, agentJar, pid, javaOptions);
                    return;
                }
                log("native 通道失败" + (plan.javaFallback ? "，回退 java agent 通道" : "（不回退）"));
                if (!plan.javaFallback) {
                    AgentStatus.reportChannel(AgentStatus.Channel.NONE, "native 加载失败且未允许回退");
                    return;
                }
            }
        }

        // java agent 通道（旧版行为，也是 auto 的兜底）
        List<String> command = NativeChannel.javaAttacherCommand(java, agentJar, pid, javaOptions);
        if (runHelper(command)) {
            log("java 通道已就绪 jar=" + agentJar.getName());
            AgentStatus.reportChannel(AgentStatus.Channel.JAVA, "java agent");
        } else {
            log("java 通道也失败了：方法层防御不可用（数据层仍生效）");
            AgentStatus.reportChannel(AgentStatus.Channel.NONE, "所有通道均失败");
        }
    }

    /**
     * 混合通道：native 已就绪后<b>追加</b> java 钩子通道（{@code java.lang.instrument}），
     * 安装功能层注入（{@code AgentHooks}）。
     *
     * <p>开关 {@value HybridChannelPolicy#PROP_HOOKS} 默认开启；显式关闭时保持旧的 native-only
     * 行为。追加失败<b>不影响</b> native 通道本身（反腐蚀仍在），只把功能性能力降级为不可用，
     * 状态由 {@link AgentStatus#reportHooks(boolean)} 记录、{@code /starsword agent status} 可见。
     */
    private static void appendJavaHooksIfEnabled(String java, File agentJar, long pid, String javaOptions)
            throws IOException, InterruptedException {
        String hooksProperty = AgentConfig.get(HybridChannelPolicy.PROP_HOOKS);
        if (!HybridChannelPolicy.shouldAppendHooks(true, hooksProperty)) {
            log(HybridChannelPolicy.HOOKS_DISABLED_MESSAGE_PREFIX
                    + "，" + HybridChannelPolicy.PROP_HOOKS + "=" + hooksProperty);
            return;
        }
        List<String> command = NativeChannel.javaAttacherCommand(java, agentJar, pid, javaOptions);
        if (runHelper(command)) {
            AgentStatus.reportHooks(true);
            log(HybridChannelPolicy.HOOKS_ATTACHED_MESSAGE);
        } else {
            AgentStatus.reportHooks(false);
            log(HybridChannelPolicy.HOOKS_FAILED_MESSAGE);
        }
    }

    /** java 通道的 agent options（与旧版完全一致）。 */
    private static String buildJavaAgentOptions() {
        StringBuilder options = new StringBuilder();
        options.append("mode=").append(System.getProperty(MODE_PROPERTY, DEFAULT_MODE));
        String targets = System.getProperty("star_sword.poc.targets");
        if (targets != null && !targets.isBlank()) {
            options.append(",targets=").append(targets);
        }
        String mapping = System.getProperty("star_sword.poc.mapping");
        if (mapping == null || mapping.isBlank()) {
            mapping = defaultDevMapping();
        }
        if (mapping != null && !mapping.isBlank()) {
            options.append(",mapping=").append(mapping);
        }
        // 反制 watchdog：定期重新应用注入，防止被别的 agent 再 retransform 覆盖；0 关闭。
        options.append(",watchdog=").append(System.getProperty("star_sword.poc.watchdog", "15"));
        return options.toString();
    }

    /**
     * 起 helper 进程并等待其退出。
     *
     * @return {@code true} = helper exit code 0（对应通道加载成功）
     */
    private static boolean runHelper(List<String> baseCommand) throws IOException, InterruptedException {
        List<String> command = new ArrayList<>(baseCommand);
        // 把“开发/发布”的最终决定传给辅助进程：它的 stdout 会直接进游戏控制台，
        // 发布版必须与 mod 日志一起静默。
        command.add(1, "-D" + ModLog.PROP_ACTIVE + "=" + ModLog.ENABLED);
        log("helper: " + command);
        Process helper = null;
        try {
            helper = new ProcessBuilder(command).inheritIO().start();
            if (!helper.waitFor(HELPER_TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
                log("attach helper timed out after " + HELPER_TIMEOUT_SECONDS + "s");
                return false;
            }
            int exit = helper.exitValue();
            log("attach helper exit=" + exit);
            return exit == 0;
        } finally {
            if (helper != null && helper.isAlive()) {
                helper.destroyForcibly();
            }
        }
    }

    private static File resolveAgentJar() throws IOException {
        String override = System.getProperty(AGENT_JAR_PROPERTY);
        if (override != null && !override.isBlank()) {
            File explicit = new File(override);
            if (explicit.isFile()) {
                return explicit;
            }
            throw new IOException(AGENT_JAR_PROPERTY + " points to a missing file: " + override);
        }
        try (InputStream in = PocAgentBootstrap.class.getResourceAsStream(EMBEDDED_AGENT)) {
            if (in == null) {
                throw new IOException("agent jar is not embedded at " + EMBEDDED_AGENT
                        + " (build it first, or set " + AGENT_JAR_PROPERTY + ")");
            }
            Path target = Files.createTempFile("star_sword_agent", ".jar");
            target.toFile().deleteOnExit();
            Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
            return target.toFile();
        }
    }

    /** 游戏目录（找 {@code mods/}、{@code logs/} 用）；拿不到就退化为当前目录。 */
    private static Path gameDir() {
        try {
            Path dir = net.minecraftforge.fml.loading.FMLPaths.GAMEDIR.get();
            if (dir != null) {
                return dir;
            }
        } catch (Throwable ignored) {
            // 非 Forge 环境（离线测试）：退化为工作目录
        }
        try {
            String cwd = System.getProperty("user.dir");
            return cwd == null || cwd.isBlank() ? null : Paths.get(cwd);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String javaBinary() {
        boolean windows = System.getProperty("os.name", "").toLowerCase().contains("win");
        return Paths.get(System.getProperty("java.home"), "bin", windows ? "java.exe" : "java").toString();
    }

    /**
     * In a development run the working directory is the project root, where the build
     * already produced the named-to-SRG table; production clients fall back to the
     * agent's built-in SRG names.
     */
    private static String defaultDevMapping() {
        File mapping = new File("build/moddev/artifacts/namedToIntermediate.tsrg");
        return mapping.isFile() ? mapping.getAbsolutePath() : null;
    }

    private static void log(String message) {
        ModLog.log(ModLog.AGENT, message);
    }
}
