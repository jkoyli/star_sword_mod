package cn.autoforged.star_sword_mod_1785589476.agent;

import cn.autoforged.star_sword_mod_1785589476.helper.AgentStatus;
import cn.autoforged.star_sword_mod_1785589476.helper.AgentStatus.EntryMode;
import cn.autoforged.star_sword_mod_1785589476.helper.AgentStatus.FailureReason;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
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
 * hence the helper process by default.
 *
 * <h2>进场阶梯（B2'，2026-12-11 修正版）</h2>
 *
 * <p>上一版设计里的两档（在 helper 里调用目标进程内的 {@code JNI_GetCreatedJavaVMs} /
 * {@code loadAgent0}）<b>不成立</b>：helper 是独立进程，拿不到目标 {@code JavaVM*}。真实可用的
 * 档位按副作用从小到大，<b>每档最多尝试一次、失败只记录不中断</b>：
 *
 * <ol>
 *   <li>{@code loadAgentPath(绝对 DLL, options)}；</li>
 *   <li>{@code loadAgentLibrary(绝对路径或库名, options)}；</li>
 *   <li>{@code loadAgent(agent jar, options)}；</li>
 *   <li>{@code loadAgent(agent jar, 空 options)} —— {@code options=null} 与 {@code options=""}
 *       两个变体都试，日志区分。依据：一类 attach 守卫按 options 白名单判"自己人"，空 options
 *       会被放行（只对这一种守卫写法有效，对按调用者路径判定的无效）；</li>
 *   <li>进程内自附加：仅当 JVM 带 {@code -Djdk.attach.allowAttachSelf=true} 时在游戏进程内
 *       {@code VirtualMachine.attach(self)}；参数不存在记 skip（不算失败）；</li>
 *   <li>{@code jcmd <pid> JVMTI.agent_load <dll> <options>}；jcmd 不可用记 skip。</li>
 * </ol>
 *
 * <p>日志：每档一行 {@code attach.ladder tier=<n> action=<name> result=<ok|fail|skip>
 * tookMs=<n>}（tier 1/2/3/4/6 由 helper {@link Attacher} 打印并写 TSV；tier 5 由本类打印）。
 * 全败时打一行聚合 {@code attach.ladder summary=tier1:...|...|tier6:...}，并用
 * {@link AgentStatus.FailureReason} 结构化上报——"被拒绝/被阻断"（{@code BLOCKED_BY_JVMTI}）与
 * "不存在"（{@code NATIVE_LIB_NOT_FOUND}）必须能区分开。
 *
 * <h2>启动期优先（B3）</h2>
 *
 * <p>若 JVM 启动参数里已经有我方的 {@code -javaagent}，并且它<b>真的装了方法层守卫</b>
 * （{@code mode=bridge|probe|guard}，见 {@link #isStartupGuardAgent()}），本类<b>不再</b>
 * 做运行期 attach：那样只会多造一个 JPLIS 环境，且给 ⑩ 的 attach 守卫制造无谓的自锁风险。
 * {@code mode=native|patch} 的启动期 agent 没有 Java 钩子，仍要由本类补挂。
 * 纯 {@code -agentpath}（native 启动期）时跳过 native 档位，但仍追加 java 钩子。
 * 进场方式写进 {@link AgentStatus.EntryMode} 并由 {@code /starsword agent status} 展示。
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

    /**
     * helper 进程等待的<b>硬上限</b>（毫秒）。超时即 {@code destroyForcibly}，绝不无限阻塞主线程。
     *
     * <p>2026-12-12 真机：首次 s9 带 native attach 时卡在 helper 等待，最后靠杀进程才继续。
     * 旧实现虽然有 {@code waitFor(30s)}，但超时后没有强杀、日志也不带 pid/等待时长，现场只能
     * 靠外部进程管理器判断"卡在哪个 helper"。现在超时路径固定打
     * {@code helper.timeout pid=… waited=…ms killed=1}，并映射成
     * {@link AgentStatus.FailureReason#HELPER_TIMEOUT}（不再混进 UNKNOWN）。
     *
     * <p>可用 {@code -Dstar_sword.poc.helperTimeoutMs=3000} 缩短（离线反向验证就是用它）。
     */
    static final String PROP_HELPER_TIMEOUT_MS = "star_sword.poc.helperTimeoutMs";

    /** 默认 30s；下限 1s、上限 120s，防止配置把主线程挂死。 */
    static final long DEFAULT_HELPER_TIMEOUT_MS = 30_000L;

    /** 档 5 自附加开关的属性名（JDK 自己的开关，启动期由运行者加）。 */
    static final String PROP_ALLOW_SELF_ATTACH = "jdk.attach.allowAttachSelf";

    /** 阶梯结果 TSV：放在游戏 {@code logs/} 下，一次运行覆盖一次。 */
    static final String LADDER_FILE = "attach-ladder.tsv";

    /** 档 6 jcmd 不可用的 helper 退出码（与 agent 子项目 {@code Attacher} 的约定；mod 侧不能引用该类）。 */
    static final int HELPER_EXIT_JCMD_MISSING = 15;

    /** 所有档位的最大编号（聚合摘要固定列 1..6）。 */
    private static final int MAX_TIER = 6;

    private PocAgentBootstrap() {
    }

    /** 一档的结果（从 helper 的 TSV 或本类直接尝试得到）。 */
    record TierResult(int tier, String action, String result, long tookMs, String detail) {
        /** {@code tier=n:result(detail)}，detail 里的分隔符已替换，保证摘要可解析。 */
        String summarySegment() {
            String safe = detail == null ? "" : detail.replace('|', '/').replace('\n', ' ').trim();
            return "tier" + tier + ":" + result + (safe.isEmpty() ? "" : "(" + safe + ")");
        }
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
            failChannel(FailureReason.UNKNOWN,
                    "安装异常: " + t.getClass().getSimpleName(), AgentStatus.NO_EXIT);
        }
    }

    private static boolean truthy(String value) {
        return value != null && ("1".equals(value) || "true".equalsIgnoreCase(value)
                || "yes".equalsIgnoreCase(value) || "on".equalsIgnoreCase(value));
    }

    private static void install() throws Exception {
        File agentJar;
        try {
            agentJar = resolveAgentJar();
        } catch (IOException missing) {
            // “没装”与“被挡”必须分开：这里连可附加的 jar 都没有，根本没走到 attach。
            failChannel(FailureReason.NO_AGENT_JAR, missing.getMessage(), AgentStatus.NO_EXIT);
            return;
        }
        String java = javaBinary();
        if (!new File(java).isFile()) {
            failChannel(FailureReason.HELPER_MISSING, "找不到 Java 可执行文件: " + java,
                    AgentStatus.NO_EXIT);
            return;
        }
        long pid = ProcessHandle.current().pid();
        Path gameDir = gameDir();
        String javaOptions = buildJavaAgentOptions();

        // 开关落 config：对抗实现的自重启会重建命令行白名单、丢掉 -Dstar_sword.*，所以默认从
        // <gameDir>/config/star_sword/agent.properties 读；系统属性仅作开发期覆盖。
        // 先接日志出口，再定位配置文件（解析日志走 ModLog.agent）。
        AgentConfig.setLogSink(message -> ModLog.log(ModLog.AGENT, message));
        AgentConfig.init(gameDir);

        // ---- 启动期优先（B3）：premain 已把方法层装好时，绝不再做一次运行期 attach ----
        NativeChannel.StartupEntry startup = NativeChannel.startupEntry();
        if (startup.javaAgent && isStartupGuardAgent()) {
            adoptStartupJavaAgent(startup);
            return;
        }

        // 3-0：ITS/ITDS 服务层已启动 T-1 helper 预启动；等待它给出 ok/fail（通常早已完成）。
        String prestart = waitForPrestart(5_000L);
        boolean earlyPrestartOk = "ok".equals(prestart);
        String selected = System.getProperty("star_sword.entry.selected", "none");
        String fallbackReason = System.getProperty("star_sword.entry.fallback", "");
        log("entry.selected=" + selected + " entry.prestart=" + prestart
                + (fallbackReason.isBlank() ? "" : " entry.fallback reason=" + fallbackReason));
        if ("fail".equals(prestart)) {
            // 失败只记录；下面照常走运行期阶梯（native -> java -> self -> jcmd）。
            log("entry.fallback reason=" + (fallbackReason.isBlank() ? "prestart-failed" : fallbackReason)
                    + " action=runtime-attach-later");
        }

        NativeChannel.Plan plan = NativeChannel.plan(pid, agentJar, gameDir);
        log("通道选择 request=" + plan.request
                + " 尝试native=" + plan.tryNative
                + " 平台支持=" + plan.platformSupported
                + " 原生库=" + (plan.lib == null ? "<未找到>" : plan.lib.getAbsolutePath())
                + " | " + plan.reason);

        Path ladderFile = ladderFile(gameDir);
        deleteLadderFile(ladderFile);
        List<TierResult> ladder = new ArrayList<>();

        // 原生库候选：搜索到的文件，或运行者显式配置（即使不存在也要进阶梯真实尝试一次，
        // 否则 "不存在" 与 "被拒绝" 永远分不开）。
        File nativeLib = plan.lib;
        if (nativeLib == null && plan.tryNative) {
            nativeLib = NativeChannel.configuredLibraryPath();
        }

        int nativeExit = Integer.MIN_VALUE;
        boolean nativeOk = false;
        if (startup.nativeAgentpath) {
            // 启动期 -agentpath：native 已在应用类加载前就位，native 档位全部跳过（不是失败）。
            nativeOk = true;
            log("启动期 -agentpath 已生效：跳过 native 阶梯（tier 1/2/6）");
            AgentStatus.reportChannel(AgentStatus.Channel.NATIVE, "启动期 -agentpath");
        } else if (earlyPrestartOk) {
            // 3-0：T-1 helper 已在服务层阶段把 native 装好；跳过 native 阶梯，后面追加 Java 钩子。
            nativeOk = true;
            log("entry.prestart=ok：native 已由 ITS/ITDS 预启动，跳过 native 阶梯（tier 1/2/6）");
            AgentStatus.reportChannel(AgentStatus.Channel.NATIVE, "ITS/ITDS T-1 helper 预启动");
        } else if (plan.tryNative) {
            if (!plan.platformSupported) {
                String detail = "请求 native 通道但当前平台不支持";
                log(detail);
                failChannel(FailureReason.NATIVE_LIB_MISSING, detail, AgentStatus.NO_EXIT);
                if (!plan.javaFallback) {
                    return;
                }
            } else if (nativeLib == null) {
                String detail = "请求 native 通道但未找到原生库（可用 -D" + NativeChannel.PROP_LIB
                        + "=<路径> 或 -D" + NativeChannel.PROP_DIR + "=<目录> 指定）";
                log(detail);
                failChannel(FailureReason.NATIVE_LIB_MISSING, detail, AgentStatus.NO_EXIT);
                if (!plan.javaFallback) {
                    return;
                }
            } else {
                List<String> command = NativeChannel.nativeAttacherCommand(
                        java, agentJar, pid, nativeLib, plan.libOptions);
                int exit = runHelper(command, ladderFile);
                ladder = readLadder(ladderFile);
                if (exit == 0) {
                    nativeOk = true;
                    String kind = nativeLib.isFile() ? nativeLib.getName() : nativeLib.getAbsolutePath();
                    log("native 通道已就绪 lib=" + kind
                            + " options=" + plan.libOptions);
                    AgentStatus.reportChannel(AgentStatus.Channel.NATIVE, kind);
                    markSelected("runtime-attach", "native helper");
                } else {
                    nativeExit = exit;
                    FailureReason reason = reasonForExit(exit);
                    log("native 阶梯失败 exit=" + exit + " reason=" + reason
                            + (plan.javaFallback ? "，继续沿阶梯回退" : "（不回退 java）"));
                }
            }
        }

        if (nativeOk) {
            // native 负责反腐蚀；断根/清场/血量过滤/攻击取消等功能层仍依赖 Java 钩子。
            // 所以 native 成功后不能直接 return，必须追加 java helper（除非显式关闭）。
            appendJavaHooksIfEnabled(java, agentJar, pid, javaOptions, ladderFile);
            EntryMode mode = startup.nativeAgentpath
                    ? EntryMode.STARTUP_AGENTPATH
                    : (earlyPrestartOk ? EntryMode.EARLY_PRESTART : EntryMode.RUNTIME_ATTACH);
            String detail = startup.nativeAgentpath
                    ? "启动期 -agentpath"
                    : (earlyPrestartOk ? "ITS/ITDS T-1 helper 预启动" : "运行期 helper attach");
            AgentStatus.reportEntryMode(mode, detail);
            return;
        }

        // ---- 档 3 / 档 4：java agent（旧版行为，也是 auto 的兜底） ----
        boolean wantJava = plan.request == NativeChannel.Request.JAVA
                || !plan.tryNative || plan.javaFallback;
        int javaExit = Integer.MIN_VALUE;
        if (wantJava) {
            int exit3 = runHelper(javaTierCommand(java, agentJar, pid, javaOptions, 3), ladderFile);
            ladder = readLadder(ladderFile);
            if (exit3 == 0) {
                log("java 通道已就绪 jar=" + agentJar.getName() + "（档 3）");
                AgentStatus.reportChannel(AgentStatus.Channel.JAVA, "java agent（档 3）");
                AgentStatus.reportEntryMode(EntryMode.RUNTIME_ATTACH, "运行期 helper attach（档 3）");
                markSelected("runtime-attach", "java helper tier3");
                return;
            }
            log("档 3 loadAgent 失败 exit=" + exit3 + "，尝试档 4（空 options 两条变体）");
            int exit4 = runHelper(javaTierCommand(java, agentJar, pid, "", 4), ladderFile);
            ladder = readLadder(ladderFile);
            if (exit4 == 0) {
                log("java 通道已就绪 jar=" + agentJar.getName() + "（档 4 空 options）");
                AgentStatus.reportChannel(AgentStatus.Channel.JAVA, "java agent（档 4 空 options）");
                AgentStatus.reportEntryMode(EntryMode.RUNTIME_ATTACH, "运行期 helper attach（档 4）");
                markSelected("runtime-attach", "java helper tier4");
                return;
            }
            javaExit = exit4 != 0 ? exit4 : exit3;
            log("java 阶梯也失败了 exit=" + javaExit + "：方法层防御不可用（数据层仍生效）");
        }

        // ---- 档 5：进程内自附加（只有显式开了 allowAttachSelf 才做；没有该参数 = skip） ----
        TierResult selfAttach = selfAttachTier(agentJar, javaOptions, nativeLib, plan.libOptions);
        ladder.removeIf(result -> result.tier() == 5);
        ladder.add(selfAttach);
        log("attach.ladder tier=5 action=" + selfAttach.action() + " result=" + selfAttach.result()
                + " tookMs=" + selfAttach.tookMs()
                + (selfAttach.detail().isEmpty() ? "" : " detail=" + selfAttach.detail()));
        if ("ok".equals(selfAttach.result())) {
            AgentStatus.reportChannel(AgentStatus.Channel.JAVA, "进程内自附加（档 5）");
            AgentStatus.reportEntryMode(EntryMode.SELF_ATTACH, "进程内自附加（allowAttachSelf）");
            log("方法层通道已就绪：进程内自附加（档 5）");
            markSelected("self-attach", "tier5");
            return;
        }

        // ---- 档 6：jcmd 回退（只在还有原生库路径可试时） ----
        if (nativeLib != null) {
            List<String> jcmd = new ArrayList<>();
            jcmd.add(java);
            jcmd.add("-cp");
            jcmd.add(agentJar.getAbsolutePath());
            jcmd.add(NativeChannel.ATTACHER_CLASS);
            jcmd.add(Long.toString(pid));
            jcmd.add("--jcmd");
            jcmd.add(nativeLib.getAbsolutePath());
            jcmd.add("--lib-options");
            jcmd.add(plan.libOptions);
            // jcmd 的退出码与 "return code: 0" 都不足以证明真的加载成功（2026-12-11 实测：
            // 库根本不存在时 jcmd 也 exit=0）。用我方 native 日志里"新的 agent.start"做二次验证，
            // 验证不过按 skip 处理，绝不报告假成功。
            Path jcmdLog = nativeLogPath(plan.libOptions);
            long logBefore = lastModifiedMillis(jcmdLog);
            int exit6 = runHelper(jcmd, ladderFile);
            ladder = readLadder(ladderFile);
            if (exit6 == 0 && nativeLogHasFreshStart(jcmdLog, logBefore)) {
                log("native 通道已就绪（档 6 jcmd），lib=" + nativeLib.getName());
                AgentStatus.reportChannel(AgentStatus.Channel.NATIVE, "jcmd JVMTI.agent_load（档 6）");
                AgentStatus.reportEntryMode(EntryMode.RUNTIME_ATTACH, "jcmd 回退（档 6）");
                markSelected("runtime-attach", "jcmd tier6");
                appendJavaHooksIfEnabled(java, agentJar, pid, javaOptions, ladderFile);
                return;
            }
            if (exit6 == 0) {
                log("jcmd 返回 0 但 native 日志没有新的 agent.start：档 6 记 skip（不报假成功）");
            } else if (exit6 == HELPER_EXIT_JCMD_MISSING) {
                log("jcmd 不可用：档 6 记 skip（不计失败）");
            }
        } else {
            log("没有原生库路径：档 6 记 skip");
        }

        // ---- 全败：一行聚合 + 结构化失败原因（区分"被拒绝"与"不存在"） ----
        FailureReason reason = pickFailure(nativeExit, javaExit);
        String summary = summarize(ladder);
        String detail = "native exit=" + (nativeExit == Integer.MIN_VALUE ? "-" : nativeExit)
                + " java exit=" + (javaExit == Integer.MIN_VALUE ? "-" : javaExit)
                + " ladder=" + summary;
        log("attach.ladder summary=" + summary);
        failChannel(reason, detail, nativeExit != Integer.MIN_VALUE ? nativeExit : javaExit);
    }

    /**
     * 启动期 {@code -javaagent} 是否已经装了<b>方法层守卫</b>（bridge / probe / guard）。
     *
     * <p>为什么必须看 mode：{@code mode=native}/{@code mode=patch} 的 premain 只做 native 早附加
     * 或 load 期整类替换，<b>没有</b> Java 钩子。若这时也"启动期优先"地跳过运行期 attach，
     * 功能层（断根/清场/血量过滤/攻击取消）就静默消失了。只有真正装了守卫的启动期 agent 才能被采纳。
     *
     * <p><b>2026-12-11 真机教训</b>：{@code -javaagent=...mode=bridge} 在带 EventBus 变换器的
     * 服务端上不可靠——premain 的 watchdog 会在 mod 加载期 retransform 目标类，触发 Forge
     * EventBus 的事件处理器构建失败（`NoSuchMethodException: LivingEvent.<init>()`）。
     * 因此启动期推荐只用 {@code -agentpath}（native），Java 钩子等 mod 加载完成后由本类补挂；
     * 这条判据保留，是为了让已经使用 E6/客户端 premain bridge 的部署不重复 attach。
     */
    private static boolean isStartupGuardAgent() {
        if (!Boolean.parseBoolean(System.getProperty(AgentStatus.PROP_AGENT_ATTACHED, "false"))) {
            return false;
        }
        String mode = System.getProperty(AgentStatus.PROP_AGENT_MODE, "")
                .trim().toUpperCase(Locale.ROOT);
        return "BRIDGE".equals(mode) || "PROBE".equals(mode) || "GUARD".equals(mode);
    }

    /**
     * 启动期 {@code -javaagent} 已初始化完成：方法层钩子已在 premain 安装，直接采纳，
     * 不再做运行期 attach（少一个 JPLIS 环境，也给 ⑩ 的守卫少一个自锁点）。
     */
    private static void adoptStartupJavaAgent(NativeChannel.StartupEntry startup) {
        // premain 阶段模组类还没加载，agent 的反射上报必然失败；这里补一次，状态机才不会误报未附加。
        try {
            AgentHooks.reportAttached();
        } catch (Throwable ignored) {
            // 桥接补报失败只影响状态展示
        }
        if (startup.nativeAgentpath) {
            AgentStatus.reportChannel(AgentStatus.Channel.NATIVE, "启动期 -agentpath");
            AgentStatus.reportHooks(true);
            AgentStatus.reportEntryMode(EntryMode.STARTUP_AGENTPATH, "启动期 -agentpath/-javaagent");
            log("进场方式=启动期（-agentpath，native + java 钩子），运行期 attach 已跳过");
        } else {
            AgentStatus.reportChannel(AgentStatus.Channel.JAVA, "启动期 -javaagent");
            AgentStatus.reportEntryMode(EntryMode.STARTUP_JAVAAGENT, "启动期 -javaagent");
            log("进场方式=启动期（-javaagent），运行期 attach 已跳过");
        }
    }

    /**
     * 混合通道：native 已就绪后<b>追加</b> java 钩子通道（{@code java.lang.instrument}），
     * 安装功能层注入（{@code AgentHooks}）。
     *
     * <p>开关 {@value HybridChannelPolicy#PROP_HOOKS} 默认开启；显式关闭时保持旧的 native-only
     * 行为。追加失败<b>不影响</b> native 通道本身（反腐蚀仍在），只把功能性能力降级为不可用，
     * 状态由 {@link AgentStatus#reportHooks(boolean)} 记录、{@code /starsword agent status} 可见。
     *
     * <p>追加本身走阶梯的档 3（带 options）→ 档 4（空 options 两变体），每档最多一次。
     */
    private static void appendJavaHooksIfEnabled(String java, File agentJar, long pid,
                                                 String javaOptions, Path ladderFile)
            throws InterruptedException {
        String hooksProperty = AgentConfig.get(HybridChannelPolicy.PROP_HOOKS);
        if (!HybridChannelPolicy.shouldAppendHooks(true, hooksProperty)) {
            log(HybridChannelPolicy.HOOKS_DISABLED_MESSAGE_PREFIX
                    + "，" + HybridChannelPolicy.PROP_HOOKS + "=" + hooksProperty);
            return;
        }
        int exit3 = runHelper(javaTierCommand(java, agentJar, pid, javaOptions, 3), ladderFile);
        if (exit3 == 0) {
            AgentStatus.reportHooks(true);
            log(HybridChannelPolicy.HOOKS_ATTACHED_MESSAGE);
            return;
        }
        int exit4 = runHelper(javaTierCommand(java, agentJar, pid, "", 4), ladderFile);
        if (exit4 == 0) {
            AgentStatus.reportHooks(true);
            log(HybridChannelPolicy.HOOKS_ATTACHED_MESSAGE + "（档 4 空 options）");
            return;
        }
        AgentStatus.reportHooks(false);
        // 通道仍是 NATIVE（反腐蚀还在），只把“功能层追加失败”作为原因记录；
        // 不能调用 failChannel，否则会把正常工作的 native 通道误报成 NONE。
        AgentStatus.reportFailure(FailureReason.HOOKS_APPEND_FAILED,
                "java helper exit=" + (exit4 != 0 ? exit4 : exit3), exit4 != 0 ? exit4 : exit3);
        log(HybridChannelPolicy.HOOKS_FAILED_MESSAGE);
    }

    /**
     * 档 5：进程内自附加。仅在 {@code -Djdk.attach.allowAttachSelf=true} 时尝试一次。
     *
     * <p>从游戏进程内 {@code VirtualMachine.attach(self)}：native 路径优先（若还有 DLL 路径），
     * 否则用 java agent。没有该 JVM 参数时记 {@code skip}——这是"这个环境不支持"，不是失败。
     */
    private static TierResult selfAttachTier(File agentJar, String javaOptions,
                                             File nativeLib, String nativeOptions) {
        boolean allowed = Boolean.parseBoolean(System.getProperty(PROP_ALLOW_SELF_ATTACH, "false"));
        if (!allowed) {
            return new TierResult(5, "selfAttach", "skip", 0L,
                    "no " + PROP_ALLOW_SELF_ATTACH + "=true");
        }
        long started = System.nanoTime();
        Object vm = null;
        try {
            long pid = ProcessHandle.current().pid();
            Class<?> vmType = Class.forName("com.sun.tools.attach.VirtualMachine");
            vm = vmType.getMethod("attach", String.class).invoke(null, Long.toString(pid));
            if (nativeLib != null) {
                Method load = vmType.getMethod("loadAgentPath", String.class, String.class);
                load.invoke(vm, nativeLib.getAbsolutePath(), nativeOptions);
                return new TierResult(5, "selfAttach.loadAgentPath", "ok", elapsedMillis(started),
                        "payload=native lib=" + nativeLib.getAbsolutePath());
            }
            Method load = vmType.getMethod("loadAgent", String.class, String.class);
            load.invoke(vm, agentJar.getAbsolutePath(), javaOptions);
            return new TierResult(5, "selfAttach.loadAgent", "ok", elapsedMillis(started),
                    "payload=java jar=" + agentJar.getName());
        } catch (ClassNotFoundException e) {
            return new TierResult(5, "selfAttach", "skip", elapsedMillis(started),
                    "jdk.attach missing");
        } catch (Throwable t) {
            return new TierResult(5, "selfAttach", "fail", elapsedMillis(started), describe(t));
        } finally {
            if (vm != null) {
                try {
                    vm.getClass().getMethod("detach").invoke(vm);
                } catch (Throwable ignored) {
                    // best effort
                }
            }
        }
    }

    /** 一起上报“通道不可用 + 结构化原因”，避免调用点漏掉其中一个。 */
    private static void failChannel(FailureReason reason, String detail, int exit) {
        AgentStatus.reportChannel(AgentStatus.Channel.NONE, detail);
        AgentStatus.reportFailure(reason, detail, exit);
    }

    /**
     * helper 退出码 → 结构化原因（A4）。
     *
     * <p>0=成功；1=LOAD_LIB_FAILED；2=参数错误（内部错误，记 UNKNOWN 并保留 exit=2）；
     * 3=ATTACH_DENIED（{@code jdk.attach} 缺失/自附加被禁）；10=BLOCKED_BY_JVMTI
     * （{@code Agent_OnAttach} 返回非 0）；11=NATIVE_LIB_NOT_FOUND（显式路径不存在）；
     * 12=LOAD_LIB_FAILED；13/14=LOAD_LIB_FAILED（java 阶梯失败）；15=jcmd 不可用（skip）。
     * 负数是本类的本地哨兵（超时/启动失败），记 UNKNOWN。
     */
    static FailureReason reasonForExit(int exit) {
        return switch (exit) {
            case 0 -> FailureReason.NONE;
            case 1 -> FailureReason.LOAD_LIB_FAILED;
            case 2 -> FailureReason.UNKNOWN;
            case 3 -> FailureReason.ATTACH_DENIED;
            case 10 -> FailureReason.BLOCKED_BY_JVMTI;
            case 11 -> FailureReason.NATIVE_LIB_NOT_FOUND;
            case 12, 13, 14 -> FailureReason.LOAD_LIB_FAILED;
            // 本地哨兵：helper 等待超时（已强杀）与 helper 起不来必须各自可见，
            // 不能都落到 UNKNOWN（那样 status 只会显示"未分类失败"）。
            case HELPER_TIMEOUT -> FailureReason.HELPER_TIMEOUT;
            case HELPER_SPAWN_ERROR -> FailureReason.HELPER_MISSING;
            default -> exit < 0 ? FailureReason.UNKNOWN : FailureReason.LOAD_LIB_FAILED;
        };
    }

    /**
     * 最终失败原因：优先保留"更有区分度"的那一个。
     *
     * <p>顺序：{@code BLOCKED_BY_JVMTI}（被拒绝/被阻断）&gt; {@code NATIVE_LIB_NOT_FOUND}
     * （不存在）&gt; {@code ATTACH_DENIED}（jdk.attach 不可用）&gt; {@code LOAD_LIB_FAILED} &gt;
     * {@code UNKNOWN}。这样"被守卫拒绝"不会被报成"没找到库"。
     */
    static FailureReason pickFailure(int nativeExit, int javaExit) {
        FailureReason[] priority = {
                FailureReason.BLOCKED_BY_JVMTI,
                // 超时比 "加载失败" 更有区分度：helper 没返回时，下面那些 exit 往往根本不存在。
                FailureReason.HELPER_TIMEOUT,
                FailureReason.NATIVE_LIB_NOT_FOUND,
                FailureReason.ATTACH_DENIED,
                FailureReason.LOAD_LIB_FAILED,
                FailureReason.UNKNOWN
        };
        for (FailureReason candidate : priority) {
            if (nativeExit != Integer.MIN_VALUE && reasonForExit(nativeExit) == candidate) {
                return candidate;
            }
            if (javaExit != Integer.MIN_VALUE && reasonForExit(javaExit) == candidate) {
                return candidate;
            }
        }
        return FailureReason.LOAD_LIB_FAILED;
    }

    /** 六档聚合摘要（固定输出 tier1..tier6，没试过的记 skip(notAttempted)）。 */
    static String summarize(List<TierResult> ladder) {
        StringBuilder summary = new StringBuilder();
        for (int tier = 1; tier <= MAX_TIER; tier++) {
            TierResult found = null;
            for (TierResult result : ladder) {
                if (result.tier() == tier) {
                    found = result;
                    break;
                }
            }
            if (summary.length() > 0) {
                summary.append('|');
            }
            summary.append(found == null ? "tier" + tier + ":skip(notAttempted)"
                    : found.summarySegment());
        }
        return summary.toString();
    }

    /** java 阶梯命令行：{@code <pid> <agentJar> <options> --tier N}。 */
    private static List<String> javaTierCommand(String java, File agentJar, long pid,
                                                String agentOptions, int tier) {
        List<String> command = new ArrayList<>(
                NativeChannel.javaAttacherCommand(java, agentJar, pid, agentOptions));
        command.add("--tier");
        command.add(Integer.toString(tier));
        // ladder 文件由 runHelper 统一追加 --ladder-out
        log("阶梯档 " + tier + "：<helper java agent> agent=" + agentJar.getName());
        return command;
    }

    /** 读 helper 写出的 TSV；文件不存在/行损坏时返回已有结果（不让日志问题变成安装失败）。 */
    static List<TierResult> readLadder(Path ladderFile) {
        List<TierResult> results = new ArrayList<>();
        if (ladderFile == null || !Files.isRegularFile(ladderFile)) {
            return results;
        }
        try {
            for (String line : Files.readAllLines(ladderFile, StandardCharsets.UTF_8)) {
                if (line == null || line.isBlank()) {
                    continue;
                }
                String[] parts = line.split("\t", -1);
                if (parts.length < 3) {
                    continue;
                }
                try {
                    int tier = Integer.parseInt(parts[0].trim());
                    long millis = parts.length > 3 ? Long.parseLong(parts[3].trim()) : 0L;
                    String detail = parts.length > 4 ? parts[4].trim() : "";
                    results.add(new TierResult(tier, parts[1].trim(), parts[2].trim(), millis, detail));
                } catch (NumberFormatException ignored) {
                    // 单行损坏：忽略该行
                }
            }
        } catch (IOException e) {
            log("读取阶梯结果失败: " + e.getMessage());
        }
        return results;
    }

    /** 从 native agent options 里取 {@code log=} 路径（jcmd 二次验证用）；没有返回 {@code null}。 */
    static Path nativeLogPath(String libOptions) {
        if (libOptions == null || libOptions.isBlank()) {
            return null;
        }
        for (String segment : libOptions.split("[,;]")) {
            String trimmed = segment.trim();
            if (!trimmed.startsWith("log=")) {
                continue;
            }
            String raw = trimmed.substring("log=".length()).trim();
            if (raw.isEmpty()) {
                continue;
            }
            try {
                return Path.of(raw);
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    /** 文件最后修改时间（毫秒）；不存在/读不到返回 0。 */
    private static long lastModifiedMillis(Path path) {
        if (path == null) {
            return 0L;
        }
        try {
            return Files.isRegularFile(path) ? Files.getLastModifiedTime(path).toMillis() : 0L;
        } catch (Throwable ignored) {
            return 0L;
        }
    }

    /**
     * native 日志里是否出现了<b>新的</b> {@code agent.start}（jcmd 的二次验证）。
     *
     * <p>为什么不能只信 jcmd：实测库不存在时 jcmd 也 exit=0，甚至打印 {@code return code: 0}。
     * 只有我们自己 native agent 的日志能证明"它真的进了目标 JVM"。
     */
    private static boolean nativeLogHasFreshStart(Path log, long logBeforeMillis) {
        if (log == null || !Files.isRegularFile(log)) {
            return false;
        }
        try {
            long modified = Files.getLastModifiedTime(log).toMillis();
            if (logBeforeMillis > 0 && modified + 2000L < logBeforeMillis) {
                return false;
            }
            String text = Files.readString(log, StandardCharsets.UTF_8);
            return text.contains("event=agent.start");
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** 阶梯结果文件：{@code <gameDir>/logs/attach-ladder.tsv}。 */
    static Path ladderFile(Path gameDir) {        Path base = gameDir;
        if (base == null) {
            String cwd = System.getProperty("user.dir");
            base = cwd == null || cwd.isBlank() ? Path.of(".") : Path.of(cwd);
        }
        return base.resolve("logs").resolve(LADDER_FILE);
    }

    private static void deleteLadderFile(Path ladderFile) {
        try {
            Files.deleteIfExists(ladderFile);
        } catch (IOException ignored) {
            // 上一轮残留只会让摘要多几行旧结果，不影响通道
        }
    }

    /** java 通道的 agent options（与旧版完全一致；格式由 {@link NativeChannel} 单点提供）。 */
    private static String buildJavaAgentOptions() {
        String mapping = System.getProperty("star_sword.poc.mapping");
        if (mapping == null || mapping.isBlank()) {
            mapping = defaultDevMapping();
        }
        String options = NativeChannel.javaAgentOptions(
                System.getProperty(MODE_PROPERTY, DEFAULT_MODE),
                System.getProperty("star_sword.poc.targets"),
                mapping,
                System.getProperty("star_sword.poc.watchdog",
                        NativeChannel.DEFAULT_WATCHDOG_SECONDS),
                System.getProperty("star_sword.poc.watchdogprobe",
                        NativeChannel.DEFAULT_WATCHDOG_PROBE_MILLIS),
                null);
        // C1（methodcancel）spec 的运行时接线：agent 只认 options 里的 methodcancel=，
        // 而 NativeChannel 的固定格式里没有这一项。这里按“显式属性 > gameDir/config 默认文件”
        // 追加；文件不存在就不传（agent 侧记 methodcancel.disabled，仍不注入）。
        String trapSpec = trapSpecPath(gameDir());
        if (trapSpec != null) {
            options = options + ",methodcancel=" + trapSpec;
        }
        return options;
    }

    /** 死亡页加速器 C1 spec 路径；显式属性优先，其次 gameDir 下默认文件。 */
    private static String trapSpecPath(Path gameDir) {
        String explicit = System.getProperty("star_sword.deathtrap.spec");
        if (explicit != null && !explicit.isBlank()) {
            return explicit.trim();
        }
        if (gameDir == null) {
            return null;
        }
        Path fallback = gameDir.resolve("config").resolve("star_sword")
                .resolve("deathtrap-accel.spec");
        return Files.isRegularFile(fallback) ? fallback.toAbsolutePath().toString() : null;
    }

    /** {@link #runHelper} 的本地哨兵：等待超时（不是真实 exit）。 */
    private static final int HELPER_TIMEOUT = -1;
    /** {@link #runHelper} 的本地哨兵：进程都起不来（不是真实 exit）。 */
    private static final int HELPER_SPAWN_ERROR = -2;

    /**
     * 起 helper 进程并等待其退出。
     *
     * @return helper 的真实退出码；超时/启动失败返回本地负哨兵（由 {@link #reasonForExit}
     *         映射为 {@link FailureReason#HELPER_TIMEOUT} / {@link FailureReason#HELPER_MISSING}，
     *         绝不伪装成成功，也不混进 UNKNOWN）
     */
    private static int runHelper(List<String> baseCommand, Path ladderFile)
            throws InterruptedException {
        List<String> command = new ArrayList<>(baseCommand);
        // 把“开发/发布”的最终决定传给辅助进程：它的 stdout 会直接进游戏控制台，
        // 发布版必须与 mod 日志一起静默。
        command.add(1, "-D" + ModLog.PROP_ACTIVE + "=" + ModLog.ENABLED);
        if (ladderFile != null) {
            command.add("--ladder-out");
            command.add(ladderFile.toAbsolutePath().toString());
        }
        log("helper: " + command);
        long timeoutMs = helperTimeoutMillis();
        BoundedProcess.Result result = BoundedProcess.run(command, timeoutMs);
        if (result.spawnFailed()) {
            log("attach helper failed to start: " + result.detail());
            return HELPER_SPAWN_ERROR;
        }
        if (result.timedOut()) {
            // 固定字段：pid / waited / killed。现场只看这一行就能判断卡在哪个 helper、等了多久。
            log("helper.timeout pid=" + result.pid()
                    + " waited=" + result.waitedMs() + "ms"
                    + " limit=" + timeoutMs + "ms"
                    + " killed=" + (result.killed() ? 1 : 0));
            return HELPER_TIMEOUT;
        }
        log("helper.exit pid=" + result.pid()
                + " exit=" + result.exit()
                + " waited=" + result.waitedMs() + "ms");
        return result.exit();
    }

    /** helper 等待上限：系统属性可缩短（反向验证用），始终夹在 1s–120s。 */
    static long helperTimeoutMillis() {
        String raw = System.getProperty(PROP_HELPER_TIMEOUT_MS);
        if (raw != null && !raw.isBlank()) {
            try {
                long value = Long.parseLong(raw.trim());
                return Math.max(1_000L, Math.min(120_000L, value));
            } catch (NumberFormatException ignored) {
                // 坏配置回落默认值；不能让一个手滑的属性把上限变成 0/负数。
            }
        }
        return DEFAULT_HELPER_TIMEOUT_MS;
    }

    /**
     * 有界子进程执行器（纯 JDK，无 Minecraft 依赖，供离线反向验证直接调用）。
     *
     * <p>契约：<b>无论子进程是否配合，run 都会在 {@code timeoutMs + 清理窗口} 内返回</b>。
     * 超时先 {@code destroyForcibly}，再最多等 2s 回收退出码；回收不到也返回，绝不无限 join。
     */
    public static final class BoundedProcess {

        /** 一次有界执行的结果；{@code timedOut} 与 {@code spawnFailed} 互斥。 */
        public record Result(int exit, boolean timedOut, boolean spawnFailed,
                             long waitedMs, long pid, boolean killed, String detail) {
        }

        private BoundedProcess() {
        }

        public static Result run(List<String> command, long timeoutMs) throws InterruptedException {
            long timeout = Math.max(1L, timeoutMs);
            long started = System.nanoTime();
            Process process;
            try {
                process = new ProcessBuilder(command).inheritIO().start();
            } catch (IOException spawnFailed) {
                return new Result(Integer.MIN_VALUE, false, true, elapsedMillis(started),
                        -1L, false, spawnFailed.toString());
            }
            long pid = process.pid();
            boolean finished;
            try {
                finished = process.waitFor(timeout, TimeUnit.MILLISECONDS);
            } catch (InterruptedException interrupted) {
                process.destroyForcibly();
                throw interrupted;
            }
            long waited = elapsedMillis(started);
            if (finished) {
                return new Result(process.exitValue(), false, false, waited, pid, false, "");
            }
            // 超时：先强杀，再给清理一个有界窗口；拿不到退出码也不阻塞主线程。
            process.destroyForcibly();
            boolean killed = false;
            try {
                killed = process.waitFor(2L, TimeUnit.SECONDS);
            } catch (InterruptedException interrupted) {
                process.destroyForcibly();
                throw interrupted;
            }
            int exit = -1;
            if (killed) {
                try {
                    exit = process.exitValue();
                } catch (IllegalThreadStateException ignored) {
                    // 竞态：刚判断退出又被回收；按 "未拿到 exit" 处理
                }
            }
            return new Result(exit, true, false, waited, pid, killed, "timeout");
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
        boolean windows = System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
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

    private static long elapsedMillis(long startedNanos) {
        return Math.max(0L, (System.nanoTime() - startedNanos) / 1_000_000L);
    }

    private static String describe(Throwable t) {
        Throwable cause = t;
        while (cause.getCause() != null && cause.getCause() != cause) {
            cause = cause.getCause();
        }
        return cause.getClass().getName()
                + (cause.getMessage() == null ? "" : ": " + cause.getMessage());
    }

    /** 3-0：等待 ITS/ITDS 预启动状态落定；超时仍按 pending 交给后续阶梯兜底。 */
    private static String waitForPrestart(long maxMillis) {
        long deadline = System.nanoTime() + Math.max(0L, maxMillis) * 1_000_000L;
        String state = System.getProperty("star_sword.entry.prestart", "none");
        while (!isTerminalPrestart(state) && System.nanoTime() < deadline) {
            try {
                Thread.sleep(50L);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                break;
            }
            state = System.getProperty("star_sword.entry.prestart", "none");
        }
        return state == null || state.isBlank() ? "none" : state;
    }

    private static boolean isTerminalPrestart(String state) {
        return "ok".equals(state) || "fail".equals(state) || "skipped".equals(state)
                || "off".equals(state);
    }

    /** 3-0：记录最终选中的进场机制（系统属性 + 日志）。 */
    private static void markSelected(String value, String detail) {
        try {
            System.setProperty("star_sword.entry.selected", value);
        } catch (Throwable ignored) {
            // 状态属性写不进去不影响已完成的进场
        }
        log("entry.selected=" + value + (detail == null || detail.isBlank() ? "" : " detail=" + detail));
    }

    private static void log(String message) {
        ModLog.log(ModLog.AGENT, message);
    }
}
