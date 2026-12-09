package starsword.attach;

import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Properties;
import java.util.Set;

/**
 * 进程外 JVMTI / java agent attach 器（纯 JDK，不依赖 mod、不依赖具体游戏）。
 *
 * <h2>为什么必须由外部进程 attach</h2>
 * <p>反制型模组/对手进程常拦"目标 JVM 内部、属于其他模组的类"发起的 {@code VirtualMachine.*}
 * 调用，并且会扫描启动参数（{@code -agentpath/-agentlib/-javaagent}）后重拼命令行自我重启。
 * 外部进程既不是 mod 类（不经过它的 Java 层拦截），运行期 {@code loadAgentPath} 也不会进入
 * {@code RuntimeMXBean.getInputArguments()}（它只查启动参数）。这条通道正是
 * {@code _research/01-调研/03-注入技术/JVMTI与native路线.md} 的 R1 首选路线里"怎么把 native
 * agent 送进去"的那一环。
 *
 * <p>现有 {@code agent/} 里的 {@code Attacher} 只能一次性 attach；本工具补上 M0 需要的三件事：
 * <ol>
 *   <li><b>PID 发现/跟随</b>：目标进程可能自我重启换 PID，而"就绪"标记只出现在<b>新</b>进程里。
 *       工具在等待期反复 {@code list()}，按 displayName 找回新 PID 并继续等待
 *       （--max-restarts 控制上限）。就绪标记本身不内置，由运行者用 --marker 声明。
 *       目标还没启动时可用 {@code --wait-target <秒>} 常驻轮询 {@code list()}，出现即注入。</li>
 *   <li><b>通道区分</b>：优先 {@code loadAgentPath}/{@code loadAgentLibrary}（native，
 *       channel=native），失败按 --fallback 降级 {@code loadAgent}（java，channel=java）；
 *       日志/退出码都能区分，绝不把"降级"说成"成功注入 native"。</li>
 *   <li><b>可独立自测</b>：不依赖 DLL 存在——"库不存在/加载失败"本身就是被测路径（见 SelfTest）。</li>
 * </ol>
 *
 * <h2>退出码</h2>
 * <pre>
 *   0 成功（含经 java agent 回退成功，日志 channel=java）
 *   1 未预期内部错误
 *   2 参数错误
 *   3 找不到目标（PID 不存在 / 无匹配候选 / --wait-target 等待目标出现超时 / 等待标记超时 / 跟随次数耗尽）
 *   4 attach 失败（权限、self-attach 被拒、jdk.attach 缺失/不可用）
 *   5 native 库加载失败且未成功回退
 *   7 --watch 监护窗口内目标进程消失/崩溃（崩溃回退）
 *   8 --supervise 结束但未能继续监护（--max-restarts 耗尽 / 等新目标超时 / --once 下目标死亡）
 * </pre>
 * <p>退出码是"给脚本判断"的契约；人类排查看 {@code --log} 指定的独立日志文件。
 *
 * <p>纯 JDK 实现：只用 {@code java.base}（attach API 走反射）。
 */
public final class StarSwordAttach {

    /** 成功。 */
    public static final int EXIT_OK = 0;
    /** 未预期内部错误。 */
    public static final int EXIT_INTERNAL = 1;
    /** 参数错误。 */
    public static final int EXIT_USAGE = 2;
    /** 找不到目标（含等待标记超时/跟随耗尽）。 */
    public static final int EXIT_TARGET_NOT_FOUND = 3;
    /** attach 失败。 */
    public static final int EXIT_ATTACH_FAILED = 4;
    /** native 库加载失败。 */
    public static final int EXIT_LIB_LOAD_FAILED = 5;
    /** --watch 监护窗口内目标进程消失/崩溃（崩溃回退护栏）。 */
    public static final int EXIT_WATCH_DIED = 7;

    /** --supervise 结束但未能继续监护（重附次数耗尽 / 等不到新目标 / --once 下目标死亡）。 */
    public static final int EXIT_SUPERVISE_GIVEUP = 8;

    /** --watch 崩溃监护的轮询间隔（500ms 足够快，又不会给目标/本进程造成负担）。 */
    private static final long WATCH_POLL_MILLIS = 500L;

    /** --supervise 存活监护的轮询间隔（与 --watch 一致，足够发现进程消失）。 */
    private static final long SUPERVISE_POLL_MILLIS = 500L;

    /**
     * 本工具 JVM 进程的启动时刻（毫秒）：日志里的 {@code +Xms} 相对时间都以它为基准，
     * 便于测"目标出现 → attach 成功"的延迟。取不到时退回类加载时刻（不影响语义）。
     */
    private static final long PROCESS_START_MILLIS = resolveProcessStartMillis();

    /**
     * 没有显式 --match 时用于自动发现的候选词：Java 游戏/启动器的 displayName 常见片段，
     * 只作为"默认猜测"；精确指定目标请用 --pid / --match（日志会打印所有候选）。
     */
    private static final List<String> DEFAULT_MATCH_TOKENS =
            List.of("forge", "minecraft", "net.minecraft", "fml", "java");

    /** 用于候选排序的"强候选词"：命中这些的进程更可能是游戏，而不是别的 java 工具。 */
    private static final List<String> STRONG_MATCH_TOKENS =
            List.of("forge", "minecraft", "net.minecraft", "fml");

    /** 同一 PID 连续 attach 失败多少次后放弃（避免权限问题下无意义重试到超时）。 */
    private static final int MAX_ATTACH_ATTEMPTS = 3;

    /** native 库的基础文件名（平台前缀/后缀由 JVM 约定推导）。 */
    private static final String LIBRARY_BASE_NAME = "starsword_jvmti";

    private StarSwordAttach() {
    }

    public static void main(String[] args) {
        System.exit(run(args, System.out, System.err));
    }

    /**
     * 可测试的入口：不调用 {@link System#exit(int)}，返回退出码。
     *
     * @param args 命令行参数
     * @param out  普通输出（同时写入 --log 指定的日志文件）
     * @param err  错误输出
     * @return 退出码，见类注释
     */
    public static int run(String[] args, PrintStream out, PrintStream err) {
        AttachOptions options;
        try {
            options = AttachOptions.parse(args);
        } catch (AttachOptions.UsageException e) {
            err.println("[starsword-attach] 参数错误: " + e.getMessage());
            err.println(AttachOptions.usage());
            return EXIT_USAGE;
        }
        if (options.help()) {
            out.println(AttachOptions.usage());
            return EXIT_OK;
        }
        try (AttachLog log = AttachLog.open(options.logFile(), out, err)) {
            log.info("启动 pid-self=" + ProcessHandle.current().pid()
                    + " java=" + System.getProperty("java.version")
                    + " os=" + System.getProperty("os.name") + "/" + System.getProperty("os.arch")
                    + " jdk.attach=" + (AttachApi.available() ? "present" : "MISSING")
                    + " log=" + options.logFile().toAbsolutePath()
                    + " at " + relativeNow());
            log.info("参数: " + options.summary());
            try {
                return execute(options, log);
            } catch (Throwable t) {
                log.error("未预期内部错误: " + Diag.describe(t));
                if (err != null) {
                    t.printStackTrace(err);
                }
                return EXIT_INTERNAL;
            }
        }
    }

    // ------------------------------------------------------------------
    // 主流程
    // ------------------------------------------------------------------

    private static int execute(AttachOptions options, AttachLog log) {
        if (options.delayMillis() > 0L) {
            log.info("按 --delay 先等待 " + options.delayMillis() + "ms 再开始（给目标重启/启动期留时间）");
            pause(options.delayMillis());
        }
        AttachApi api;
        try {
            api = AttachApi.load();
        } catch (AttachApi.AttachException e) {
            log.error(e.describe());
            log.error("诊断: 本工具需要完整 JDK 的 jdk.attach 模块；启动器自带裁剪运行时或 jlink 产物常把它裁掉。");
            return EXIT_ATTACH_FAILED;
        }

        List<AttachApi.Candidate> candidates;
        try {
            candidates = api.list();
        } catch (AttachApi.AttachException e) {
            log.error("列出候选 JVM 失败: " + e.describe());
            return EXIT_ATTACH_FAILED;
        }
        logCandidates(log, candidates);
        if (options.listOnly()) {
            log.info("--list：只列候选，不做 attach"
                    + (options.waitTargetSeconds() > 0L ? "（--wait-target 对 --list 不生效，只列一次）" : ""));
            return EXIT_OK;
        }

        // 候选发现：默认只扫一次（行为与旧版完全一致）；给了 --wait-target 才进入常驻轮询。
        Target target = options.waitTargetSeconds() > 0L
                ? waitForTarget(api, options, log, candidates)
                : selectTarget(options, candidates, log);
        if (target == null) {
            return EXIT_TARGET_NOT_FOUND;
        }

        // 通用语义：没配置 --marker 就"目标已就绪"，直接 attach；配置了才需要等/跟随。
        if (options.markerProp() == null) {
            log.info("未配置 --marker：视为目标已就绪，立即 attach（不等待）");
        } else if (options.skipWait()) {
            log.info("--skip-wait：忽略 --marker=" + options.markerProp() + "，直接 attach");
        }

        InjectionOutcome injection = inject(api, options, log, target);
        if (injection.handle == null) {
            return injection.exitCode;
        }
        try {
            // 成功注入（--probe 为成功探针）后进入可选监护：
            //   --supervise 常驻监护 + 换 PID 自动重附（与 --watch 互斥，parse 阶段已校验）；
            //   --watch 有限窗口崩溃回退。
            // PID 跟随/--max-restarts 场景下 handle 已经 attach 在"最终成功注入的那个 PID"上，
            // 监护只认这一个 PID（目标换 PID = 注入过的进程没了 = died）。
            if (options.supervise()) {
                return supervise(api, options, log, injection.pid, target.displayName());
            }
            if (options.watchSeconds() > 0L) {
                return watch(options, log, injection.pid);
            }
            return injection.exitCode;
        } finally {
            injection.handle.detach();
        }
    }

    /**
     * 完成一轮"attach + 注入"：按 {@code --marker} 配置决定是否等待就绪标记，然后
     * {@code --probe} 或加载 native/java agent。
     *
     * <p>拆出来是为了让 {@code --supervise} 的换 PID 重附复用<b>完全一样</b>的等待/注入语义
     * （不新造第二套规则）；默认路径的行为与拆分前逐行一致。
     *
     * @return 成功时带<b>仍然 attach 着</b>的 handle（调用方负责 detach）；失败时 handle=null + exitCode
     */
    private static InjectionOutcome inject(AttachApi api, AttachOptions options, AttachLog log,
                                           Target target) {
        boolean waitForMarker = options.markerProp() != null && !options.skipWait();
        AttachApi.Handle handle;
        if (!waitForMarker) {
            AttachOutcome outcome = attachOnce(api, options, log, target);
            if (outcome.handle == null) {
                return new InjectionOutcome(null, null, outcome.exitCode);
            }
            handle = outcome.handle;
        } else {
            WaitOutcome outcome = waitForMarker(api, options, log, target);
            if (outcome.handle == null) {
                return new InjectionOutcome(null, null, outcome.exitCode);
            }
            handle = outcome.handle;
        }
        String pid = handle.pid();
        int exitCode = options.probe() ? probe(options, log, handle) : load(options, log, handle);
        if (exitCode != EXIT_OK) {
            handle.detach();
            return new InjectionOutcome(null, pid, exitCode);
        }
        return new InjectionOutcome(handle, pid, exitCode);
    }

    /**
     * 立即 attach（不等待就绪标记）。
     *
     * <p>{@code --once} 时只尝试一次；否则在"目标仍在候选列表里但 attach 被拒"时做有限重试
     * （给刚启动/刚重启的进程一点时间），权限类失败仍按退出码 4 结束。
     *
     * @return 成功时带 handle；失败时带退出码（诊断已写日志）
     */
    private static AttachOutcome attachOnce(AttachApi api, AttachOptions options, AttachLog log,
                                            Target target) {
        int attempts = options.once() ? 1 : MAX_ATTACH_ATTEMPTS;
        for (int attempt = 1; attempt <= attempts; attempt++) {
            try {
                AttachApi.Handle handle = api.attach(target.pid());
                log.info("attach OK pid=" + target.pid() + " displayName=" + target.displayName()
                        + " at " + relativeNow());
                return new AttachOutcome(handle, EXIT_OK);
            } catch (AttachApi.AttachException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                log.error("attach 失败 pid=" + target.pid() + "，实际异常=" + Diag.describe(cause));
                log.error("诊断: " + describeAttachFailure(cause));
                List<AttachApi.Candidate> list = safeList(api, log);
                if (list != null && !containsPid(list, target.pid())) {
                    log.error("目标 PID " + target.pid() + " 已不在候选列表（已经退出？）");
                    return new AttachOutcome(null, EXIT_TARGET_NOT_FOUND);
                }
                if (attempt < attempts) {
                    log.warn("目标进程仍在列表里，稍后重试 attach（" + attempt + "/" + attempts + "）");
                    pause(options.intervalMillis());
                }
            }
        }
        if (options.once()) {
            log.error("--once：只尝试一次 attach，失败即放弃");
        }
        return new AttachOutcome(null, EXIT_ATTACH_FAILED);
    }

    // ------------------------------------------------------------------
    // 候选发现
    // ------------------------------------------------------------------

    private static void logCandidates(AttachLog log, List<AttachApi.Candidate> candidates) {
        String selfPid = String.valueOf(ProcessHandle.current().pid());
        log.info("候选 JVM 共 " + candidates.size() + " 个（本进程 pid=" + selfPid
                + "，自动发现时会排除自身）:");
        for (AttachApi.Candidate candidate : candidates) {
            log.info("  " + candidate + (selfPid.equals(candidate.pid()) ? "   <- 本进程" : ""));
        }
    }

    /**
     * 纯匹配：在给定候选快照里按 {@code --pid}/{@code --match} 选目标，<b>不写日志</b>。
     *
     * <p>拆出来是为了 {@code --wait-target} 轮询：每 {@code --interval} 一次 list()，
     * 未命中时不该往日志里刷 ERROR（太吵），由调用方决定"未命中"是立即失败还是继续等。
     *
     * @return best=null 表示当前候选快照里没有目标；matched 保留全部命中项用于多命中告警
     */
    private static TargetMatch matchCandidate(AttachOptions options,
                                              List<AttachApi.Candidate> candidates) {
        String selfPid = String.valueOf(ProcessHandle.current().pid());
        if (options.pid() != null) {
            String wanted = String.valueOf(options.pid());
            for (AttachApi.Candidate candidate : candidates) {
                if (wanted.equals(candidate.pid())) {
                    return new TargetMatch(new Target(candidate.pid(), candidate.displayName()),
                            List.of(candidate));
                }
            }
            return new TargetMatch(null, List.of());
        }

        List<String> tokens = options.matchTokens() != null ? options.matchTokens() : DEFAULT_MATCH_TOKENS;
        List<AttachApi.Candidate> matched = new ArrayList<>();
        for (AttachApi.Candidate candidate : candidates) {
            if (selfPid.equals(candidate.pid())) {
                continue;
            }
            if (containsAny(candidate.displayName(), tokens)) {
                matched.add(candidate);
            }
        }
        if (matched.isEmpty()) {
            return new TargetMatch(null, List.of());
        }
        matched.sort(Comparator
                .comparingInt((AttachApi.Candidate candidate) -> scoreCandidate(candidate.displayName()))
                .reversed()
                .thenComparingLong(candidate -> parseLongSafe(candidate.pid())));
        AttachApi.Candidate best = matched.get(0);
        return new TargetMatch(new Target(best.pid(), best.displayName()), matched);
    }

    /** 一次性候选发现（未配置 --wait-target 的默认路径）：失败诊断与旧版完全一致。 */
    private static Target selectTarget(AttachOptions options, List<AttachApi.Candidate> candidates,
                                       AttachLog log) {
        TargetMatch match = matchCandidate(options, candidates);
        if (match.best == null) {
            if (options.pid() != null) {
                log.error("--pid " + options.pid() + " 不在 VirtualMachine.list() 返回的候选里：该 PID 不存在、"
                        + "已退出，或不是 HotSpot JVM。");
                log.error("提示：先用 --list 看当前候选，或用 --match 自动发现；"
                        + "若目标还没启动，用 --wait-target <秒> 常驻等待它出现。");
            } else {
                List<String> tokens = options.matchTokens() != null
                        ? options.matchTokens() : DEFAULT_MATCH_TOKENS;
                log.error("没有 displayName 命中 " + tokens + " 的候选 JVM。");
                log.error("提示：用 --match 指定更精确的子串（例如模组名/主类名），或 --pid 直接指定目标；"
                        + "若目标还没启动，用 --wait-target <秒> 常驻等待它出现。");
            }
            return null;
        }
        if (options.pid() != null) {
            log.info("目标（--pid 指定）: pid=" + match.best.pid()
                    + " displayName=" + match.best.displayName());
            return match.best;
        }
        List<String> tokens = options.matchTokens() != null ? options.matchTokens() : DEFAULT_MATCH_TOKENS;
        if (match.matched.size() > 1) {
            log.warn("有 " + match.matched.size() + " 个候选命中 " + tokens + "，选择 pid="
                    + match.best.pid() + " displayName=" + match.best.displayName()
                    + "；其余: " + describeCandidates(match.matched.subList(1, match.matched.size())));
            log.warn("如需精确指定请用 --pid 或更窄的 --match，避免 attach 到错误的 JVM。");
        }
        log.info("目标（自动发现）: pid=" + match.best.pid()
                + " displayName=" + match.best.displayName());
        return match.best;
    }

    /**
     * 常驻等待目标出现（{@code --wait-target}）：每 {@code --interval} 毫秒重试
     * {@code VirtualMachine.list()}，直到命中 {@code --match}/{@code --pid} 或超时（退出码 3）。
     *
     * <p>语义：
     * <ul>
     *   <li>首次尝试直接复用调用方已拿到的候选快照（避免重复 list）；后续每次重新 list()；</li>
     *   <li>每次尝试都记日志 {@code wait.target.try #N at +Xms candidates=N}；</li>
     *   <li>命中时记 {@code wait.target.found at +Xms pid=...}，之后照常走
     *       attach / 等待标记 / PID 跟随 / --watch，与未配置本选项时完全一致；</li>
     *   <li>{@code --once} 时只扫一次（不轮询）：未命中立即 exit 3；</li>
     *   <li>超时 exit 3，并打印排查提示。</li>
     * </ul>
     *
     * @param firstList 调用方在进入本方法前已经 list() 得到的快照（首次尝试直接复用）
     * @return null = 超时 / 只扫一次未命中（调用方按 exit 3 结束）
     */
    private static Target waitForTarget(AttachApi api, AttachOptions options, AttachLog log,
                                        List<AttachApi.Candidate> firstList) {
        boolean once = options.once();
        long timeoutMillis = options.waitTargetSeconds() * 1000L;
        long waitStart = System.currentTimeMillis();
        long deadline = waitStart + timeoutMillis;
        log.info("wait.target.start timeout=" + options.waitTargetSeconds() + "s interval="
                + options.intervalMillis() + "ms" + (once ? " once=只扫一次" : "")
                + " at " + relativeNow()
                + "（常驻等待 --match/--pid 目标出现在 VirtualMachine.list() 里）");
        List<AttachApi.Candidate> candidates = firstList;
        int attempt = 0;
        while (true) {
            attempt++;
            if (candidates == null) {
                candidates = safeList(api, log);
            }
            if (candidates != null) {
                log.info("wait.target.try #" + attempt + " at " + relativeNow()
                        + " candidates=" + candidates.size());
                TargetMatch match = matchCandidate(options, candidates);
                if (match.best != null) {
                    log.info("wait.target.found at " + relativeNow() + " pid=" + match.best.pid()
                            + " displayName=" + match.best.displayName() + "（第 " + attempt
                            + " 次尝试，已等 " + (System.currentTimeMillis() - waitStart) + "ms）");
                    return match.best;
                }
            } else {
                log.warn("wait.target.try #" + attempt + " at " + relativeNow()
                        + " candidates=<list 失败>");
            }
            candidates = null;
            if (once) {
                log.error("--once：--wait-target 已配置，但只扫一次 VirtualMachine.list()；目标未出现，"
                        + "按退出码 " + EXIT_TARGET_NOT_FOUND + " 结束。");
                return null;
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0L) {
                break;
            }
            pause(Math.min(options.intervalMillis(), Math.max(1L, remaining)));
        }
        log.error("等待目标出现超时（--wait-target " + options.waitTargetSeconds() + "s，共尝试 "
                + attempt + " 次 VirtualMachine.list()）：--match/--pid 的目标始终没有出现。");
        log.error("排查：1) 目标是否真的会启动；2) --match 子串是否匹配目标 displayName；"
                + "3) --wait-target 是否太短（默认 0=关闭）；4) 用 --list 看当前候选。");
        return null;
    }

    private static String describeCandidates(List<AttachApi.Candidate> candidates) {
        StringBuilder builder = new StringBuilder();
        for (AttachApi.Candidate candidate : candidates) {
            if (builder.length() > 0) {
                builder.append("; ");
            }
            builder.append(candidate);
        }
        return builder.toString();
    }

    private static int scoreCandidate(String displayName) {
        return containsAny(displayName, STRONG_MATCH_TOKENS) ? 10 : 1;
    }

    // ------------------------------------------------------------------
    // 等待标记 + PID 跟随
    // ------------------------------------------------------------------

    /**
     * 等待目标 JVM 的系统属性出现/等于期望值（通用的"目标重启后已就绪"握手）；
     * 期间允许目标换 PID（自我重启）。
     *
     * <p>成功时返回的 {@link WaitOutcome} 里带着<b>仍然 attach 着</b>的 handle，供后续 load 复用；
     * 失败时 handle 已经 detach，调用方只需看 exitCode。
     */
    private static WaitOutcome waitForMarker(AttachApi api, AttachOptions options, AttachLog log,
                                             Target initial) {
        long waitSeconds = options.markerWaitLimitSeconds();
        long waitBegan = System.currentTimeMillis();
        long deadline = waitBegan + waitSeconds * 1000L;
        FollowState state = new FollowState(initial.pid(), initial.displayName());
        AttachApi.Handle handle = null;
        int attachFailures = 0;
        log.info("等待目标就绪标记 " + options.markerProp() + describeExpectedSuffix(options.markerValue())
                + "（最多 " + waitSeconds + "s"
                + (options.markerOptional() ? "，超时后仍注入(--marker-optional)" : "")
                + "，轮询 " + options.intervalMillis()
                + "ms，最多跟随 " + options.maxRestarts() + " 次换 PID"
                + (options.once() ? "；--once 只读一轮" : "") + "）");

        while (System.currentTimeMillis() < deadline) {
            if (handle == null) {
                if (state.lost) {
                    WaitOutcome followOutcome = followOrWait(api, options, log, state);
                    if (followOutcome != null) {
                        return followOutcome;
                    }
                    continue;
                }
                try {
                    handle = api.attach(state.pid);
                    state.lost = false;
                    attachFailures = 0;
                    log.info("attach OK pid=" + state.pid
                            + (state.restarts > 0 ? "（PID 跟随 #" + state.restarts + " 后的新进程）" : "")
                            + " displayName=" + state.identity + " at " + relativeNow());
                } catch (AttachApi.AttachException e) {
                    Throwable cause = e.getCause() != null ? e.getCause() : e;
                    log.warn("attach 失败 pid=" + state.pid + "，实际异常=" + Diag.describe(cause));
                    if (isSelfAttach(cause)) {
                        log.error("不能 attach 到本工具自己所在的 JVM（JDK 9+ 禁止 self-attach）。");
                        log.error("诊断: " + describeAttachFailure(cause));
                        return WaitOutcome.fail(EXIT_ATTACH_FAILED);
                    }
                    List<AttachApi.Candidate> list = safeList(api, log);
                    boolean stillListed = list != null && containsPid(list, state.pid);
                    if (stillListed) {
                        attachFailures++;
                        if (options.once()) {
                            log.error("--once：只尝试一次 attach，失败即放弃。");
                            log.error("诊断: " + describeAttachFailure(cause));
                            return WaitOutcome.fail(EXIT_ATTACH_FAILED);
                        }
                        if (attachFailures >= MAX_ATTACH_ATTEMPTS) {
                            log.error("连续 " + attachFailures + " 次 attach 失败，而目标进程仍在候选列表里。");
                            log.error("诊断: " + describeAttachFailure(cause));
                            return WaitOutcome.fail(EXIT_ATTACH_FAILED);
                        }
                        log.warn("目标进程仍在列表里，稍后重试 attach（" + attachFailures + "/"
                                + MAX_ATTACH_ATTEMPTS + "）");
                        pause(options.intervalMillis());
                        continue;
                    }
                    log.warn("目标 PID " + state.pid + " 已从候选列表消失（目标退出或自我重启换 PID）");
                    state.lost = true;
                    attachFailures = 0;
                    continue;
                }
            }

            Properties properties;
            try {
                properties = handle.getSystemProperties();
            } catch (AttachApi.AttachException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                log.warn("读取目标系统属性失败 pid=" + state.pid + "，实际异常=" + Diag.describe(cause)
                        + "（目标可能正在退出）");
                safeDetach(handle);
                handle = null;
                state.lost = true;
                continue;
            }

            String actual = properties.getProperty(options.markerProp());
            if (markerMatches(actual, options.markerValue())) {
                log.info("标记命中 pid=" + state.pid + " " + options.markerProp() + "=" + actual
                        + "（期望 " + describeExpected(options.markerValue()) + "）");
                return WaitOutcome.ok(handle);
            }
            if (options.once()) {
                log.error("--once：目标属性 " + options.markerProp() + "="
                        + (actual == null ? "<未设置>" : actual) + " 未命中期望 "
                        + describeExpected(options.markerValue()) + "，按 --once 不轮询、立即退出。");
                safeDetach(handle);
                return WaitOutcome.fail(EXIT_TARGET_NOT_FOUND);
            }
            long remainingMillis = Math.max(0L, deadline - System.currentTimeMillis());
            log.info("等待标记 pid=" + state.pid + " " + options.markerProp() + "="
                    + (actual == null ? "<未设置>" : actual)
                    + "（期望 " + describeExpected(options.markerValue())
                    + "，剩余约 " + (remainingMillis / 1000L) + "s）");
            pause(Math.min(options.intervalMillis(), Math.max(50L, remainingMillis)));
        }

        if (options.markerOptional()) {
            if (handle == null) {
                log.error("等标记超时（" + waitSeconds + "s）且当前没有可用的 attach 连接"
                        + "（目标已消失/正在重启），无法继续注入；按退出码 "
                        + EXIT_TARGET_NOT_FOUND + " 结束。");
                return WaitOutcome.fail(EXIT_TARGET_NOT_FOUND);
            }
            log.warn("marker.timeout pid=" + handle.pid() + " prop=" + options.markerProp()
                    + " waitedMs=" + (System.currentTimeMillis() - waitBegan)
                    + " action=continue（--marker-optional/--marker-wait：超时后仍然注入）");
            return WaitOutcome.ok(handle);
        }
        log.error("等待标记超时（" + waitSeconds + "s）：pid=" + state.pid + " 的 "
                + options.markerProp() + " 始终没有变成 " + describeExpected(options.markerValue()) + "。");
        log.error("排查：1) 目标进程是否完成重启/启动握手（可先用 --probe 看属性是否可见）；"
                + "2) --marker 的属性名/期望值是否正确；3) 目标重启后的 displayName 是否变化（必要时用 --match）；"
                + "4) --timeout/--delay 是否太短；5) 目标是否根本没在等它；"
                + "6) 目标确实没有这个标记时，用 --marker-optional/--marker-wait 让超时后仍注入。");
        if (handle != null) {
            safeDetach(handle);
        }
        return WaitOutcome.fail(EXIT_TARGET_NOT_FOUND);
    }

    /**
     * 目标失联后尝试找回：重新 {@code list()}，按 displayName（或 --match）找新 PID。
     *
     * @return 非 null 表示"该放弃了"（退出码在返回值里）；null 表示继续等
     */
    private static WaitOutcome followOrWait(AttachApi api, AttachOptions options, AttachLog log,
                                            FollowState state) {
        if (options.once()) {
            log.error("--once：目标 PID " + state.pid + " 已消失，不跟随新 PID、不重试，直接退出。");
            return WaitOutcome.fail(EXIT_TARGET_NOT_FOUND);
        }
        List<AttachApi.Candidate> candidates = safeList(api, log);
        if (candidates == null) {
            pause(options.intervalMillis());
            return null;
        }
        AttachApi.Candidate replacement = findReplacement(candidates, options, state);
        if (replacement == null) {
            state.idlePolls++;
            if (state.idlePolls == 1 || state.idlePolls % 10 == 0) {
                log.info("目标 " + state.pid + " 已消失，等待匹配的 JVM 重新出现（已跟随 "
                        + state.restarts + "/" + options.maxRestarts() + " 次，已等 " + state.idlePolls + " 轮）");
                if (state.idlePolls == 1) {
                    log.info("提示：若重启后 displayName 变化，用 --match 指定稳定子串（例如主类名/命令行片段）。");
                }
            }
            pause(options.intervalMillis());
            return null;
        }
        if (state.restarts >= options.maxRestarts()) {
            log.error("已达到 --max-restarts=" + options.maxRestarts()
                    + "：目标换 PID 次数超过上限，不再跟随新 PID " + replacement.pid() + "。");
            log.error("如需继续，请加大 --max-restarts 或重新运行工具。");
            return WaitOutcome.fail(EXIT_TARGET_NOT_FOUND);
        }
        state.restarts++;
        log.warn("目标换 PID: " + state.pid + " -> " + replacement.pid()
                + "（PID 跟随 #" + state.restarts + "/" + options.maxRestarts()
                + "）displayName=" + replacement.displayName());
        state.pid = replacement.pid();
        state.identity = replacement.displayName();
        state.tried.add(replacement.pid());
        state.lost = false;
        state.idlePolls = 0;
        return null;
    }

    /** 在候选里找"同一个目标的新 PID"：先精确匹配 displayName，再退回 --match 子串。 */
    private static AttachApi.Candidate findReplacement(List<AttachApi.Candidate> candidates,
                                                       AttachOptions options, FollowState state) {
        String selfPid = String.valueOf(ProcessHandle.current().pid());
        if (state.identity != null && !state.identity.isBlank()) {
            for (AttachApi.Candidate candidate : candidates) {
                if (selfPid.equals(candidate.pid()) || state.tried.contains(candidate.pid())) {
                    continue;
                }
                if (state.identity.equals(candidate.displayName())) {
                    return candidate;
                }
            }
        }
        if (options.matchTokens() != null) {
            for (AttachApi.Candidate candidate : candidates) {
                if (selfPid.equals(candidate.pid()) || state.tried.contains(candidate.pid())) {
                    continue;
                }
                if (containsAny(candidate.displayName(), options.matchTokens())) {
                    return candidate;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 探针（--probe）
    // ------------------------------------------------------------------

    private static int probe(AttachOptions options, AttachLog log, AttachApi.Handle handle) {
        Properties properties;
        try {
            properties = handle.getSystemProperties();
        } catch (AttachApi.AttachException e) {
            log.error("probe 读取目标系统属性失败: " + e.describe());
            return EXIT_ATTACH_FAILED;
        }
        log.info("probe: 目标系统属性共 " + properties.size() + " 条（pid=" + handle.pid() + "）");
        String[] keys = {
                "java.version", "java.home", "os.name", "os.arch", "user.dir",
                "java.class.path", "attach.selftest.token", options.markerProp()
        };
        for (String key : keys) {
            if (key == null || key.isBlank()) {
                continue;
            }
            String value = properties.getProperty(key);
            if ("java.class.path".equals(key) && value != null && value.length() > 300) {
                value = value.substring(0, 300) + "...";
            }
            log.info("probe: " + key + "=" + (value == null ? "<未设置>" : value));
        }

        // 通用属性快照：不假设任何目标属性名，由运行者用 --props-prefix 过滤；
        // 不指定前缀时打印全部属性的有限快照（排查看"目标自己设了哪些属性"用）。
        List<String> names = new ArrayList<>(properties.stringPropertyNames());
        names.sort(String::compareTo);
        List<String> selected = new ArrayList<>();
        if (!options.propsPrefixes().isEmpty()) {
            for (String name : names) {
                for (String prefix : options.propsPrefixes()) {
                    if (name.startsWith(prefix)) {
                        selected.add(name);
                        break;
                    }
                }
            }
            log.info("probe: 命中 --props-prefix " + options.propsPrefixes() + " 的属性共 "
                    + selected.size() + " 条");
        } else {
            int limit = Math.min(names.size(), 80);
            selected.addAll(names.subList(0, limit));
            if (names.size() > limit) {
                log.info("probe: 属性较多（" + names.size() + " 条），只列出按 key 排序的前 " + limit
                        + " 条；可用 --props-prefix <前缀> 精确过滤");
            }
        }
        for (String name : selected) {
            log.info("probe: " + name + "=" + abbreviateValue(properties.getProperty(name)));
        }
        log.info("probe OK pid=" + handle.pid() + " 标记 "
                + (options.markerProp() == null ? "<未配置>"
                : options.markerProp() + "=" + properties.getProperty(options.markerProp())));
        return EXIT_OK;
    }

    private static String abbreviateValue(String value) {
        if (value == null) {
            return "<未设置>";
        }
        return value.length() <= 300 ? value : value.substring(0, 300) + "...";
    }

    // ------------------------------------------------------------------
    // --watch 崩溃回退监护
    // ------------------------------------------------------------------

    /**
     * 注入成功后的崩溃回退护栏：每 {@link #WATCH_POLL_MILLIS} 轮询一次目标 PID 是否仍存活，
     * 持续 {@code --watch} 秒。
     *
     * <p>只监控<b>最终成功注入的那一个 PID</b>（PID 跟随场景下是最后 attach 上的新 PID）：
     * <ul>
     *   <li>窗口内进程消失/崩溃 → ERROR {@code watch.died pid=... aliveMs=... action=abort}，
     *       返回 {@link #EXIT_WATCH_DIED}（7）；</li>
     *   <li>窗口结束仍存活 → INFO {@code watch.ok pid=... aliveMs=...}，返回 {@link #EXIT_OK}（0，
     *       与未配置 --watch 一致）。</li>
     * </ul>
     *
     * <p>为什么"PID 变化"也算 died：崩溃回退的语义是"我们注入过的那个进程没了"，目标自我重启
     * 换出的新 PID <b>没有</b>被注入过——继续跟着新 PID 假装成功会掩盖崩溃，所以这里不跟随，
     * 由外层脚本按退出码 7 重新走一遍发现/注入流程。
     *
     * <p>存活判断用纯 JDK 的 {@link ProcessHandle}，不依赖仍然开着的 attach handle，
     * 也不会和主流程的 detach 抢锁；轮询间隔 500ms，窗口内最多几十次系统调用，无性能/死锁风险。
     * {@code aliveMs} = 从开始监护到"检测到死亡"或"窗口结束"的毫秒数。
     */
    private static int watch(AttachOptions options, AttachLog log, String pid) {
        long windowMillis = options.watchSeconds() * 1000L;
        log.info("watch.start pid=" + pid + " window=" + options.watchSeconds() + "s poll="
                + WATCH_POLL_MILLIS + "ms 语义=窗口内目标消失→退出码 " + EXIT_WATCH_DIED);
        long began = System.currentTimeMillis();
        long deadline = began + windowMillis;
        while (true) {
            long now = System.currentTimeMillis();
            if (!isProcessAlive(pid)) {
                long aliveMs = now - began;
                log.error("watch.died pid=" + pid + " aliveMs=" + aliveMs + " action=abort"
                        + " reason=processGone");
                log.error("--watch 崩溃回退：注入后 " + aliveMs + "ms 目标 PID=" + pid
                        + " 已消失/崩溃（监护窗口 " + options.watchSeconds() + "s 尚未结束），"
                        + "按退出码 " + EXIT_WATCH_DIED + " 结束。");
                return EXIT_WATCH_DIED;
            }
            if (now >= deadline) {
                long aliveMs = now - began;
                log.info("watch.ok pid=" + pid + " aliveMs=" + aliveMs);
                return EXIT_OK;
            }
            pause(Math.min(WATCH_POLL_MILLIS, Math.max(1L, deadline - now)));
        }
    }

    /**
     * 目标 PID 是否仍存活。
     *
     * <p>用 {@link ProcessHandle}（JDK 9+，纯 JDK、不依赖 attach 模块）：PID 已消失返回 false；
     * PID 字符串非法也按"已消失"处理（不会抛异常打断监护）。
     */
    private static boolean isProcessAlive(String pid) {
        try {
            return ProcessHandle.of(Long.parseLong(pid)).map(ProcessHandle::isAlive).orElse(false);
        } catch (NumberFormatException | SecurityException e) {
            return false;
        }
    }

    // ------------------------------------------------------------------
    // --supervise 常驻监护 + 换 PID 自动重附
    // ------------------------------------------------------------------

    /**
     * 注入成功后的<b>常驻</b>监护（{@code --supervise}）：目标 PID 死亡后轮询
     * {@code VirtualMachine.list()} 找回"同一个目标"的新 PID，自动重新 attach + 注入；
     * 重附次数受 {@code --max-restarts} 限制，找回新 PID 的等待上限用 {@code --timeout}。
     *
     * <h3>与 {@code --watch} 的分工（退出码刻意区分）</h3>
     * <ul>
     *   <li>{@code --watch}：<b>有限窗口</b>护栏。窗口内目标死亡 → {@link #EXIT_WATCH_DIED}(7)；
     *       窗口结束仍存活 → {@link #EXIT_OK}(0)。它<b>不</b>重附，把"要不要重启/重新注入"交给外层脚本。</li>
     *   <li>{@code --supervise}：<b>常驻</b>监护 + 自动重附。只有"监护结束但无法继续"才退出：
     *       {@code --max-restarts} 耗尽 / 等新目标超时 / {@code --once} 下目标死亡
     *       → {@link #EXIT_SUPERVISE_GIVEUP}(8)；重附本身失败 → 沿用 attach/load 失败码（3/4/5）；
     *       控制台 Ctrl+C → 由 JVM/控制台决定退出码（Windows 常为 0xC000013A，POSIX 常为 130），
     *       日志会打 {@code supervise.stop reason=console}——脚本不要用 8/7 判定 Ctrl+C。</li>
     * </ul>
     *
     * <h3>日志事件（统一 {@code supervise.} 前缀）</h3>
     * <pre>
     *   supervise.start       监护开始（pid/maxRestarts/poll/waitNewTarget）
     *   supervise.died        当前目标 PID 消失（pid/aliveMs/restarts）
     *   supervise.wait.try    轮询候选找新 PID（#N/candidates）
     *   supervise.wait.found  找到新 PID
     *   supervise.reattach    开始自动重附（oldPid/newPid/restarts）
     *   supervise.reattach.ok 重附+注入成功
     *   supervise.reattach.fail 重附失败（退出码见上）
     *   supervise.giveup      无法继续监护，退出码 8
     *   supervise.stop        控制台中断（JVM 关闭钩子）
     * </pre>
     *
     * <p>新 PID 的匹配规则与"等待标记期 PID 跟随"一致：先按<b>原 displayName 完全相等</b>找回，
     * 其次按显式 {@code --match} 子串；只给 {@code --pid} 且重启后 displayName 变化时可能找不到
     * （建议同时给 {@code --match}，日志会给出提示）。
     */
    private static int supervise(AttachApi api, AttachOptions options, AttachLog log,
                                 String initialPid, String initialDisplayName) {
        long superviseBegan = System.currentTimeMillis();
        log.info("supervise.start pid=" + initialPid + " maxRestarts=" + options.maxRestarts()
                + " poll=" + SUPERVISE_POLL_MILLIS + "ms waitNewTarget=" + options.timeoutSeconds()
                + "s interval=" + options.intervalMillis() + "ms"
                + (options.once() ? " once=目标死亡即退出（不重附）" : "")
                + "（目标死亡 → 发现新匹配 PID → 自动重附）");
        final String[] listeningPid = {initialPid};
        Thread stopHook = new Thread(() -> log.warn("supervise.stop reason=console pid="
                + listeningPid[0] + " elapsedMs=" + (System.currentTimeMillis() - superviseBegan)
                + "（控制台中断；退出码由 JVM/控制台决定）"), "supervise-stop-hook");
        Runtime.getRuntime().addShutdownHook(stopHook);
        String pid = initialPid;
        String displayName = initialDisplayName;
        int restarts = 0;
        try {
            while (true) {
                listeningPid[0] = pid;
                long aliveBegan = System.currentTimeMillis();
                while (isProcessAlive(pid)) {
                    pause(SUPERVISE_POLL_MILLIS);
                }
                long aliveMs = System.currentTimeMillis() - aliveBegan;
                log.warn("supervise.died pid=" + pid + " aliveMs=" + aliveMs
                        + " restarts=" + restarts + "/" + options.maxRestarts()
                        + " at " + relativeNow());

                String giveUp = superviseGiveUpReason(restarts, options.maxRestarts(), options.once());
                if (giveUp != null) {
                    log.error("supervise.giveup reason=" + giveUp + " pid=" + pid
                            + " restarts=" + restarts + "/" + options.maxRestarts()
                            + "（目标退出且不再自动重附，按退出码 "
                            + EXIT_SUPERVISE_GIVEUP + " 结束）");
                    return EXIT_SUPERVISE_GIVEUP;
                }

                log.info("supervise.wait.start afterPid=" + pid + " timeout="
                        + options.timeoutSeconds() + "s at " + relativeNow());
                Target replacement = waitForSuperviseTarget(api, options, log, pid, displayName);
                if (replacement == null) {
                    log.error("supervise.giveup reason=noTarget pid=" + pid + " wait="
                            + options.timeoutSeconds() + "s（未找回匹配的新 PID，按退出码 "
                            + EXIT_SUPERVISE_GIVEUP + " 结束）");
                    log.error("排查：1) 目标是否真的会重启；2) 重启后 displayName 是否变化"
                            + "（必要时用 --match 指定稳定子串）；3) --timeout/--interval 是否太短。");
                    return EXIT_SUPERVISE_GIVEUP;
                }

                log.warn("supervise.reattach oldPid=" + pid + " newPid=" + replacement.pid()
                        + " restarts=" + (restarts + 1) + "/" + options.maxRestarts()
                        + " displayName=" + replacement.displayName());
                InjectionOutcome outcome = inject(api, options, log, replacement);
                if (outcome.handle == null) {
                    log.error("supervise.reattach.fail pid=" + replacement.pid()
                            + " exit=" + outcome.exitCode
                            + "（重附失败，退出码沿用 attach/load 失败码；本次不计入 --max-restarts）");
                    return outcome.exitCode;
                }
                try {
                    restarts++;
                    log.info("supervise.reattach.ok pid=" + replacement.pid() + " restarts="
                            + restarts + "/" + options.maxRestarts() + " at " + relativeNow());
                } finally {
                    outcome.handle.detach();
                }
                pid = replacement.pid();
                displayName = replacement.displayName();
                log.info("supervise.monitor pid=" + pid + " totalRestarts=" + restarts
                        + " elapsedMs=" + (System.currentTimeMillis() - superviseBegan));
            }
        } finally {
            try {
                Runtime.getRuntime().removeShutdownHook(stopHook);
            } catch (IllegalStateException | SecurityException ignored) {
                // JVM 正在关闭：钩子可能已经在跑/已不可移除，忽略
            }
        }
    }

    /**
     * {@code --supervise} 的"该不该放弃"状态机（纯函数，供自测离线断言）。
     *
     * @return null = 继续找新 PID 并重附；{@code "once"} = --once 下目标死亡即放弃；
     *         {@code "maxRestarts"} = 已重附次数达到上限
     */
    public static String superviseGiveUpReason(int restarts, int maxRestarts, boolean once) {
        if (once) {
            return "once";
        }
        if (restarts >= maxRestarts) {
            return "maxRestarts";
        }
        return null;
    }

    /**
     * 在 {@code --timeout} 上限内轮询 {@code list()}，找回"同一个目标"的新 PID。
     *
     * <p>匹配顺序：原 displayName 完全相等 → 显式 {@code --match} → （只给了 {@code --pid}
     * 且没有 {@code --match} 时）默认候选词兜底（会打印 WARN，因为 --pid 本身无法指向新 PID）。
     *
     * @return null = 等新目标超时（调用方按 synthesize giveup 处理）
     */
    private static Target waitForSuperviseTarget(AttachApi api, AttachOptions options, AttachLog log,
                                                 String deadPid, String identity) {
        long waitStart = System.currentTimeMillis();
        long deadline = waitStart + options.timeoutSeconds() * 1000L;
        Set<String> tried = new LinkedHashSet<>();
        tried.add(deadPid);
        int attempt = 0;
        while (true) {
            attempt++;
            List<AttachApi.Candidate> candidates = safeList(api, log);
            if (candidates != null) {
                log.info("supervise.wait.try #" + attempt + " at " + relativeNow()
                        + " candidates=" + candidates.size());
                Target match = findSuperviseTarget(candidates, options, log, identity, tried);
                if (match != null) {
                    log.info("supervise.wait.found pid=" + match.pid() + " displayName="
                            + match.displayName() + "（第 " + attempt + " 次尝试，已等 "
                            + (System.currentTimeMillis() - waitStart) + "ms）");
                    return match;
                }
            } else {
                log.warn("supervise.wait.try #" + attempt + " at " + relativeNow()
                        + " candidates=<list 失败>");
            }
            long remaining = deadline - System.currentTimeMillis();
            if (remaining <= 0L) {
                log.warn("supervise.wait.timeout waitedMs=" + (System.currentTimeMillis() - waitStart)
                        + " attempts=" + attempt);
                return null;
            }
            pause(Math.min(options.intervalMillis(), Math.max(1L, remaining)));
        }
    }

    /** 在候选快照里找 supervise 的新目标（排除本进程、已试过的 PID）。 */
    private static Target findSuperviseTarget(List<AttachApi.Candidate> candidates,
                                              AttachOptions options, AttachLog log,
                                              String identity, Set<String> tried) {
        String selfPid = String.valueOf(ProcessHandle.current().pid());
        if (identity != null && !identity.isBlank()) {
            for (AttachApi.Candidate candidate : candidates) {
                if (selfPid.equals(candidate.pid()) || tried.contains(candidate.pid())) {
                    continue;
                }
                if (identity.equals(candidate.displayName())) {
                    return new Target(candidate.pid(), candidate.displayName());
                }
            }
        }
        List<String> tokens = options.matchTokens();
        boolean fallbackToDefault = false;
        if (tokens == null && options.pid() != null) {
            // 只给了 --pid：新 PID 不可能等于旧 PID，只能靠 displayName/默认候选词兜底
            tokens = DEFAULT_MATCH_TOKENS;
            fallbackToDefault = true;
        }
        if (tokens != null) {
            for (AttachApi.Candidate candidate : candidates) {
                if (selfPid.equals(candidate.pid()) || tried.contains(candidate.pid())) {
                    continue;
                }
                if (containsAny(candidate.displayName(), tokens)) {
                    if (fallbackToDefault) {
                        log.warn("supervise：只配置了 --pid，无法用它定位重启后的新 PID，"
                                + "退回到默认候选词 " + DEFAULT_MATCH_TOKENS
                                + " 匹配到 pid=" + candidate.pid()
                                + "；建议同时给 --match <稳定子串> 避免误认。");
                    }
                    return new Target(candidate.pid(), candidate.displayName());
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // 加载（native 优先，java 回退）
    // ------------------------------------------------------------------

    private static int load(AttachOptions options, AttachLog log, AttachApi.Handle handle) {
        LibraryTarget target = resolveLibrary(options, log);
        if (target == null) {
            log.error("load 失败 channel=native：没有可用的 native 库（原因见上）。");
            if (canFallback(options)) {
                return fallbackToJavaAgent(options, log, handle, "找不到 native 库");
            }
            log.error("未启用 java agent 回退（需要 --java-agent-jar 并允许 --fallback）；按退出码 "
                    + EXIT_LIB_LOAD_FAILED + " 结束。");
            return EXIT_LIB_LOAD_FAILED;
        }

        List<LoadAttempt> attempts = new ArrayList<>();
        if (target.absolutePath != null) {
            // 绝对路径：Windows 上必须优先 loadAgentPath。
            // 实测 loadAgentLibrary(绝对路径) 会报 "Can't find dependent libraries"，
            // 即使 DLL 本身与依赖完全正常（loadAgentPath 同路径立刻成功）。
            String path = target.absolutePath.toString();
            log.info("加载 channel=native mode=path pid=" + handle.pid() + " path=" + path
                    + " options=\"" + options.libOptions() + "\"");
            try {
                handle.loadAgentPath(path, options.libOptions());
                log.info("load OK channel=native mode=path pid=" + handle.pid() + " path=" + path);
                return EXIT_OK;
            } catch (AttachApi.AttachException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                attempts.add(new LoadAttempt("path", cause));
                log.error("load 失败 channel=native mode=path path=" + path);
                log.error("  实际异常: " + Diag.describe(cause));
                log.error("  诊断: " + nativeFailureHint(cause, target));
            }
            // 不同 JDK/平台行为可能不同：同一绝对路径再交给 loadAgentLibrary 试一次
            log.warn("mode=path 失败，改为尝试 channel=native mode=library（同一路径交给 loadAgentLibrary）");
            log.info("加载 channel=native mode=library pid=" + handle.pid() + " name=" + path);
            try {
                handle.loadAgentLibrary(path, options.libOptions());
                log.info("load OK channel=native mode=library pid=" + handle.pid() + " name=" + path);
                return EXIT_OK;
            } catch (AttachApi.AttachException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                attempts.add(new LoadAttempt("library", cause));
                log.error("load 失败 channel=native mode=library name=" + path);
                log.error("  实际异常: " + Diag.describe(cause));
                log.error("  诊断: " + nativeFailureHint(cause, target));
            }
        } else {
            // 库名：走 java.library.path
            String name = target.libraryName;
            log.info("加载 channel=native mode=library pid=" + handle.pid() + " name=" + name
                    + "（走 java.library.path） options=\"" + options.libOptions() + "\"");
            try {
                handle.loadAgentLibrary(name, options.libOptions());
                log.info("load OK channel=native mode=library pid=" + handle.pid() + " name=" + name);
                return EXIT_OK;
            } catch (AttachApi.AttachException e) {
                Throwable cause = e.getCause() != null ? e.getCause() : e;
                attempts.add(new LoadAttempt("library", cause));
                log.error("load 失败 channel=native mode=library name=" + name);
                log.error("  实际异常: " + Diag.describe(cause));
                log.error("  诊断: " + nativeFailureHint(cause, target));
                log.error("  提示: --lib 只给库名时走 java.library.path；想按绝对路径加载请传存在的文件路径"
                        + "（工具会优先用 loadAgentPath）。");
            }
        }

        log.error("native 库加载失败（已尝试 " + attempts.size() + " 种模式）:");
        for (LoadAttempt attempt : attempts) {
            log.error("  mode=" + attempt.mode + " 实际异常=" + Diag.describe(attempt.cause));
        }
        if (canFallback(options)) {
            return fallbackToJavaAgent(options, log, handle, "native 库加载失败");
        }
        log.error("未启用 java agent 回退；按退出码 " + EXIT_LIB_LOAD_FAILED + " 结束。");
        return EXIT_LIB_LOAD_FAILED;
    }

    private static boolean canFallback(AttachOptions options) {
        return options.fallback() && options.javaAgentJar() != null;
    }

    private static int fallbackToJavaAgent(AttachOptions options, AttachLog log, AttachApi.Handle handle,
                                           String reason) {
        Path jar = options.javaAgentJar().toAbsolutePath().normalize();
        if (!Files.isRegularFile(jar)) {
            log.error("java agent 回退不可用：--java-agent-jar 指向的文件不存在: " + jar);
            return EXIT_LIB_LOAD_FAILED;
        }
        log.warn("native 通道不可用（" + reason + "），按 --fallback 改用 java agent：channel=java jar="
                + jar);
        try {
            handle.loadAgent(jar.toString(), options.agentOptions());
            log.info("load OK channel=java pid=" + handle.pid() + " jar=" + jar
                    + "（降级通道：方法层以 agent/ 的 Java 实现为准）");
            return EXIT_OK;
        } catch (AttachApi.AttachException e) {
            Throwable cause = e.getCause() != null ? e.getCause() : e;
            log.error("load 失败 channel=java jar=" + jar);
            log.error("  实际异常: " + Diag.describe(cause));
            log.error("  诊断: java agent 加载失败常见原因：jar 的 manifest 缺 Agent-Class/"
                    + "Can-Retransform-Classes、agentmain 抛异常（看目标侧 logs/starsword-agent.log）、"
                    + "目标 JVM 与 jar 的类版本不兼容。");
            return EXIT_LIB_LOAD_FAILED;
        }
    }

    // ------------------------------------------------------------------
    // native 库定位
    // ------------------------------------------------------------------

    /**
     * 定位 native 库：显式 {@code --lib} 优先，否则按平台文件名在约定目录里搜索。
     *
     * <p>返回值区分两种加载模式：
     * <ul>
     *   <li>{@code absolutePath}：存在的文件 → {@code mode=path}（优先 {@code loadAgentPath}）；</li>
     *   <li>{@code libraryName}：只有库名（无路径分隔符且本地无此文件）→ {@code mode=library}
     *       （走 {@code java.library.path}）。</li>
     * </ul>
     *
     * @return null 表示"给了路径但文件不存在"（调用方决定回退/退出码，本方法已写诊断）
     */
    private static LibraryTarget resolveLibrary(AttachOptions options, AttachLog log) {
        if (options.lib() != null) {
            Path given = options.lib();
            String text = given.toString();
            boolean looksLikePath = given.isAbsolute()
                    || text.indexOf('/') >= 0 || text.indexOf('\\') >= 0;
            Path absolute = given.toAbsolutePath().normalize();
            if (Files.isRegularFile(absolute)) {
                log.info("native 库（--lib 指定，文件存在）: " + absolute + " (" + sizeOf(absolute)
                        + " bytes) → 按路径加载（mode=path 优先）");
                return LibraryTarget.ofPath(absolute);
            }
            if (!looksLikePath) {
                // 库名：交给 JVM 的 java.library.path 解析；由 load 阶段用 mode=library 记录
                log.info("--lib 是库名（本地无同名文件）: " + text + " → 走 java.library.path（mode=library）");
                return LibraryTarget.ofName(text);
            }
            log.error("--lib 指定的 native 库不存在或不是普通文件: " + absolute);
            log.error("检查路径（建议绝对路径、与目标 JVM 同架构）；DLL 构建见 "
                    + "native/starsword_jvmti/build-win.ps1（需要 MSVC x64），"
                    + "或省略 --lib 让工具按平台名自动搜索，或只给库名让它走 java.library.path。");
            return null;
        }

        List<Path> directories = new ArrayList<>();
        String envDirectory = System.getenv("STARSWORD_JVMTI_DIR");
        if (envDirectory != null && !envDirectory.isBlank()) {
            directories.add(Paths.get(envDirectory));
        }
        String envLibrary = System.getenv("STARSWORD_JVMTI_LIB");
        if (envLibrary != null && !envLibrary.isBlank()) {
            Path path = Paths.get(envLibrary).toAbsolutePath().normalize();
            if (Files.isRegularFile(path)) {
                log.info("native 库（环境变量 STARSWORD_JVMTI_LIB）: " + path + " (" + sizeOf(path)
                        + " bytes) → 按路径加载（mode=path 优先）");
                return LibraryTarget.ofPath(path);
            }
            log.warn("环境变量 STARSWORD_JVMTI_LIB 指向的文件不存在，忽略: " + path);
        }
        if (options.libDir() != null) {
            directories.add(options.libDir());
        }
        directories.add(Paths.get("native", "starsword_jvmti", "build"));
        directories.add(Paths.get("native", "starsword_jvmti", "build", "Release"));
        directories.add(Paths.get("native", "starsword_jvmti", "build", "lib"));
        directories.add(Paths.get("native", "starsword_jvmti"));
        directories.add(Paths.get("tools", "jvmti-attach", "lib"));
        directories.add(Paths.get("run", "natives"));
        directories.add(Paths.get("."));
        // 本机工具链产物目录（可选；找不到就继续走常规搜索）
        String toolchainOutput = System.getenv("STARSWORD_JVMTI_TOOLCHAIN_OUT");
        if (toolchainOutput != null && !toolchainOutput.isBlank()) {
            directories.add(Paths.get(toolchainOutput));
        }

        List<String> names = libraryFileNames();
        log.info("未指定 --lib，按平台推导 native 库文件名 " + names + "（平台 " + System.getProperty("os.name")
                + " / " + System.getProperty("os.arch") + "），搜索目录: " + directories);
        List<Path> searched = new ArrayList<>();
        for (Path directory : directories) {
            for (String name : names) {
                Path candidate = directory.resolve(name).toAbsolutePath().normalize();
                searched.add(candidate);
                if (Files.isRegularFile(candidate)) {
                    long size = sizeOf(candidate);
                    if (size <= 0L) {
                        log.error("找到 native 库但文件大小为 0（构建未完成？）: " + candidate);
                        continue;
                    }
                    log.info("native 库（自动推导）: " + candidate + " (" + size + " bytes)"
                            + " → 按路径加载（mode=path 优先）");
                    return LibraryTarget.ofPath(candidate);
                }
            }
        }
        log.error("找不到 native JVMTI 库。已搜索:");
        for (Path path : searched) {
            log.error("  未找到: " + path);
        }
        log.error("这是 M0 的预期情况之一：本机没有 C 编译器 / DLL 尚未构建。"
                + "构建见 native/starsword_jvmti/build-win.ps1（需要 MSVC x64），或用 --lib 显式指定。");
        return null;
    }

    /**
     * 按 JVM 的平台命名约定推导 native 库文件名。
     *
     * <p>{@link System#mapLibraryName} 给出的正是 JVM 自己认的名字
     * （Windows {@code starsword_jvmti.dll} / Linux {@code libstarsword_jvmti.so} /
     * macOS {@code libstarsword_jvmti.dylib}）；额外再收一个"不带 lib 前缀"的变体，
     * 兼容手工改名的构建产物。
     */
    private static List<String> libraryFileNames() {
        List<String> names = new ArrayList<>();
        String mapped = System.mapLibraryName(LIBRARY_BASE_NAME);
        names.add(mapped);
        String operatingSystem = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        String extension;
        if (operatingSystem.contains("win")) {
            extension = ".dll";
        } else if (operatingSystem.contains("mac") || operatingSystem.contains("darwin")) {
            extension = ".dylib";
        } else {
            extension = ".so";
        }
        String plain = LIBRARY_BASE_NAME + extension;
        if (!names.contains(plain)) {
            names.add(plain);
        }
        return names;
    }

    private static long sizeOf(Path path) {
        try {
            return Files.size(path);
        } catch (Throwable t) {
            return -1L;
        }
    }

    // ------------------------------------------------------------------
    // 失败诊断
    // ------------------------------------------------------------------

    /** attach 失败的可读诊断（public 供 SelfTest 验证"权限"分支文案）。 */
    public static String describeAttachFailure(Throwable throwable) {
        Throwable cause = Diag.unwrap(throwable);
        String type = Diag.type(cause);
        String message = Diag.message(cause).toLowerCase(Locale.ROOT);
        if (type.contains("ClassNotFoundException") || message.contains("jdk.attach")) {
            return "当前运行时缺 jdk.attach 模块或 attach API 不可用（需要完整 JDK / HotSpot）。";
        }
        if (isSelfAttach(cause)) {
            return "JDK 9+ 禁止 self-attach（工具 JVM 与目标 PID 相同；除非加 "
                    + "-Djdk.attach.allowAttachSelf=true，但外部进程 attach 不需要它）。请指向另一个进程。";
        }
        if (message.contains("access") || message.contains("denied")
                || message.contains("permission") || message.contains("权限")) {
            return "权限不足：本工具必须与目标 JVM 同一用户运行（管理员启动的游戏需要管理员运行本工具）。";
        }
        if (message.contains("no such process") || message.contains("not found")
                || message.contains("不存在")) {
            return "目标进程不存在或刚刚退出（PID 可能已被回收）。";
        }
        return "attach 被拒绝或目标不可用：确认目标仍在运行、与工具同用户、且是 HotSpot JVM"
                + "（部分运行时没有 attach provider）。";
    }

    /**
     * attach 失败的退出码分类。
     *
     * <p>参数/目标存在性问题在更早的步骤就以 3 返回；走到 attach 这一步的失败统一按
     * 退出码约定归为 4。保留成方法是为了让"退出码契约"只有一处定义（SelfTest 会断言它）。
     */
    public static int classifyAttachFailure(Throwable throwable) {
        return EXIT_ATTACH_FAILED;
    }

    /** 判断是否是"attach 到自己"这类 JDK 明确禁止的情况。 */
    private static boolean isSelfAttach(Throwable cause) {
        Throwable real = Diag.unwrap(cause);
        String message = Diag.message(real).toLowerCase(Locale.ROOT);
        return message.contains("current vm")
                || (message.contains("self") && message.contains("attach"));
    }

    /** native 加载失败的诊断提示：把实际异常翻译成"下一步该查什么"。 */
    private static String nativeFailureHint(Throwable cause, LibraryTarget target) {
        Throwable real = Diag.unwrap(cause);
        String type = Diag.type(real).toLowerCase(Locale.ROOT);
        String message = Diag.message(real).toLowerCase(Locale.ROOT);
        StringBuilder hint = new StringBuilder();
        if (type.contains("unsupportedoperation")) {
            hint.append("该 JVM 的 attach provider 不支持 native agent 加载（抛 UnsupportedOperationException）。");
        } else if (type.contains("agentinitializationexception")) {
            hint.append("库已被 JVM 加载，但 Agent_OnAttach 返回了非 0：看 native agent 自己的独立日志，"
                    + "本工具只负责加载。");
        } else if (message.contains("can't find dependent") || message.contains("dependent libraries")) {
            hint.append("系统解析不到库的依赖 DLL：Windows 上绝对路径应走 loadAgentPath"
                    + "（本工具已优先尝试）；若仍失败，把依赖 DLL 所在目录加进 PATH，"
                    + "或改用 --lib 只给库名走 java.library.path。");
        } else if (message.contains("can't load") || message.contains("cannot load")
                || message.contains("wrong elf") || message.contains("incompatible")
                || message.contains("not a valid win32") || message.contains("0x")) {
            hint.append("库文件位数/架构可能不符：DLL 必须与目标 JVM 的 os.arch 一致"
                    + "（x64 JVM 只能加载 x64 DLL），且必须是 JVMTI agent（导出 Agent_OnAttach）。");
        } else if (message.contains("access") || message.contains("denied")
                || message.contains("permission")) {
            hint.append("权限不足：工具与目标需同一用户（管理员启动的游戏要用管理员运行本工具）。");
        } else {
            hint.append("常见原因：1) 库不是 JVMTI agent（缺 Agent_OnAttach 导出）；2) 架构/位数不符；"
                    + "3) 目标 JVM 不是 HotSpot（无 native agent 加载能力）；4) 安全软件拦截。");
        }
        hint.append(" 目标=").append(target.absolutePath != null
                ? target.absolutePath.toString() : target.libraryName);
        return hint.toString();
    }

    // ------------------------------------------------------------------
    // 杂项工具
    // ------------------------------------------------------------------

    private static boolean markerMatches(String actual, String expected) {
        if (actual == null) {
            return false;
        }
        if (expected == null || expected.isBlank()) {
            return true;
        }
        String trimmedActual = actual.trim();
        String trimmedExpected = expected.trim();
        if (trimmedActual.equalsIgnoreCase(trimmedExpected)) {
            return true;
        }
        // 宽松布尔：属性是字符串，不同目标可能写成 1/yes/on
        if (trimmedExpected.equalsIgnoreCase("true")) {
            return trimmedActual.equals("1") || trimmedActual.equalsIgnoreCase("yes")
                    || trimmedActual.equalsIgnoreCase("on");
        }
        if (trimmedExpected.equalsIgnoreCase("false")) {
            return trimmedActual.equals("0") || trimmedActual.equalsIgnoreCase("no")
                    || trimmedActual.equalsIgnoreCase("off");
        }
        return false;
    }

    private static String describeExpected(String expected) {
        return expected == null || expected.isBlank() ? "<存在即可>" : expected;
    }

    /** 日志里描述"期望值"的后缀：{@code (存在即可)} 或 {@code =值}。 */
    private static String describeExpectedSuffix(String expected) {
        return expected == null || expected.isBlank() ? "(存在即可)" : "=" + expected;
    }

    private static boolean containsAny(String text, List<String> tokens) {
        if (text == null || text.isBlank() || tokens == null) {
            return false;
        }
        String lower = text.toLowerCase(Locale.ROOT);
        for (String token : tokens) {
            if (token != null && !token.isBlank() && lower.contains(token.toLowerCase(Locale.ROOT))) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsPid(List<AttachApi.Candidate> candidates, String pid) {
        for (AttachApi.Candidate candidate : candidates) {
            if (candidate.pid().equals(pid)) {
                return true;
            }
        }
        return false;
    }

    private static List<AttachApi.Candidate> safeList(AttachApi api, AttachLog log) {
        try {
            return api.list();
        } catch (AttachApi.AttachException e) {
            log.warn("重新 list() 失败: " + e.describe());
            return null;
        }
    }

    private static void safeDetach(AttachApi.Handle handle) {
        if (handle != null) {
            handle.detach();
        }
    }

    private static long parseLongSafe(String value) {
        try {
            return Long.parseLong(value);
        } catch (NumberFormatException e) {
            return Long.MAX_VALUE;
        }
    }

    private static void pause(long millis) {
        if (millis <= 0L) {
            return;
        }
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    /** 本工具 JVM 进程启动时刻（毫秒）；取不到时退回当前时刻（不抛异常、不影响主流程）。 */
    private static long resolveProcessStartMillis() {
        try {
            return ProcessHandle.current().info().startInstant()
                    .map(java.time.Instant::toEpochMilli)
                    .orElseGet(System::currentTimeMillis);
        } catch (Throwable t) {
            return System.currentTimeMillis();
        }
    }

    /** 日志里的相对启动时间，格式 {@code +1234ms}（用于测"进程出现 → attach 成功"的延迟）。 */
    private static String relativeNow() {
        return "+" + (System.currentTimeMillis() - PROCESS_START_MILLIS) + "ms";
    }

    // ------------------------------------------------------------------
    // 内部数据结构
    // ------------------------------------------------------------------

    /** 选定/跟随中的目标。{@code displayName} 用于换 PID 后找回同一个目标。 */
    private record Target(String pid, String displayName) {
    }

    /** 候选匹配结果：{@code best=null} 表示未命中；{@code matched} 是全部命中项（用于多命中告警）。 */
    private record TargetMatch(Target best, List<AttachApi.Candidate> matched) {
    }

    /** 等待期跟踪 PID 跟随状态（restarts 上限、已试过的 PID、是否已判定失联）。 */
    private static final class FollowState {

        private String pid;
        private String identity;
        private int restarts;
        private int idlePolls;
        private boolean lost;
        private final Set<String> tried = new LinkedHashSet<>();

        private FollowState(String pid, String identity) {
            this.pid = pid;
            this.identity = identity;
            this.tried.add(pid);
        }
    }

    /** 等待标记的结果：成功时带 attach 中的 handle；失败时只有退出码。 */
    private static final class WaitOutcome {

        private final int exitCode;
        private final AttachApi.Handle handle;

        private WaitOutcome(int exitCode, AttachApi.Handle handle) {
            this.exitCode = exitCode;
            this.handle = handle;
        }

        private static WaitOutcome ok(AttachApi.Handle handle) {
            return new WaitOutcome(EXIT_OK, handle);
        }

        private static WaitOutcome fail(int exitCode) {
            return new WaitOutcome(exitCode, null);
        }
    }

    /** 立即 attach 的结果：成功时带 handle；失败时带退出码。 */
    private record AttachOutcome(AttachApi.Handle handle, int exitCode) {
    }

    /**
     * 一轮"attach + 注入"的结果：成功时带<b>仍然 attach 着</b>的 handle（调用方负责 detach）
     * 与最终注入的 PID；失败时 handle=null + exitCode。
     */
    private record InjectionOutcome(AttachApi.Handle handle, String pid, int exitCode) {
    }

    /**
     * 已定位的 native 库：二选一——
     * {@code absolutePath}（存在的文件，mode=path）或 {@code libraryName}（库名，mode=library）。
     */
    private record LibraryTarget(Path absolutePath, String libraryName) {

        private static LibraryTarget ofPath(Path path) {
            return new LibraryTarget(path, null);
        }

        private static LibraryTarget ofName(String name) {
            return new LibraryTarget(null, name);
        }
    }

    /** 一次 native 加载尝试（mode=path|library + 剥掉反射包装后的真实异常）。 */
    private record LoadAttempt(String mode, Throwable cause) {
    }
}
