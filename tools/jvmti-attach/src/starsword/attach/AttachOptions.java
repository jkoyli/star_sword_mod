package starsword.attach;

import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.List;

/**
 * attach 器命令行参数。
 *
 * <p>解析规则刻意保持简单（纯 JDK，无第三方 CLI 库）：
 * <ul>
 *   <li>{@code --key value} 与 {@code --key=value} 两种写法都接受；</li>
 *   <li>布尔开关只接受不带值的写法（{@code --fallback} / {@code --no-fallback}）；</li>
 *   <li>任何未知参数都视为参数错误（退出码 2），避免"拼错了却静默按默认值跑"。</li>
 * </ul>
 *
 * <p><b>通用性约定</b>：本工具不内置任何目标进程/目标模组的属性名、类名或路径。
 * "目标就绪标记"由运行者用 {@code --marker} 显式声明——不声明就不等待，直接 attach。
 * 所有选项含义见 {@link #usage()}，README 里有同样的表格。
 */
public final class AttachOptions {

    /** 等待就绪标记的默认上限；具体目标重启/启动可能较慢，运行者可用 --timeout 覆盖。 */
    public static final long DEFAULT_TIMEOUT_SECONDS = 300L;

    /** 轮询间隔默认值（1 秒既够快，又不会把目标 attach 监听打满）。 */
    public static final long DEFAULT_INTERVAL_MILLIS = 1000L;

    /** 允许跟随的默认换 PID 次数。 */
    public static final int DEFAULT_MAX_RESTARTS = 3;

    /** --watch 崩溃监护窗口的默认值：0 = 关闭（行为与没有 --watch 时完全一致）。 */
    public static final long DEFAULT_WATCH_SECONDS = 0L;

    /** --watch 允许的最大窗口（24 小时）。 */
    public static final long MAX_WATCH_SECONDS = 86_400L;

    /** --wait-target 常驻等待目标出现的默认值：0 = 关闭（行为与没有 --wait-target 时完全一致）。 */
    public static final long DEFAULT_WAIT_TARGET_SECONDS = 0L;

    /** --wait-target 允许的最大等待（24 小时）。 */
    public static final long MAX_WAIT_TARGET_SECONDS = 86_400L;

    /** --marker-wait 允许的最大等待（24 小时）。 */
    public static final long MAX_MARKER_WAIT_SECONDS = 86_400L;

    private Integer pid;
    private List<String> matchTokens;
    private Path lib;
    private Path libDir;
    private String libOptions = "";
    private Path javaAgentJar;
    private String agentOptions = "";
    private Boolean fallbackFlag;
    /** 就绪标记属性名；null 表示"没有配置标记 → 立即 attach，不等待"。 */
    private String markerProp;
    /** 就绪标记属性期望值；null 表示"属性存在即可"。 */
    private String markerValue;
    private final List<String> propsPrefixes = new ArrayList<>();
    private long timeoutSeconds = DEFAULT_TIMEOUT_SECONDS;
    private long intervalMillis = DEFAULT_INTERVAL_MILLIS;
    private long delayMillis;
    private int maxRestarts = DEFAULT_MAX_RESTARTS;
    /** 注入成功后的崩溃监护窗口（秒）；0 = 关闭。 */
    private long watchSeconds = DEFAULT_WATCH_SECONDS;
    /** 常驻等待目标出现在 VirtualMachine.list() 里的上限（秒）；0 = 关闭（候选发现只扫一次）。 */
    private long waitTargetSeconds = DEFAULT_WAIT_TARGET_SECONDS;
    /** 等待就绪标记超时后仍继续注入（默认关闭，保持旧语义：超时 exit 3）。 */
    private boolean markerOptional;
    /** 等待就绪标记的上限（秒）；null = 未显式指定（用 --timeout）。 */
    private Long markerWaitSeconds;
    /** 注入成功后常驻监护目标、换 PID 自动重附（默认关闭）。 */
    private boolean supervise;
    private Path logFile = Paths.get("starsword-attach.log");
    private boolean skipWait;
    private boolean probe;
    private boolean listOnly;
    private boolean once;
    private boolean help;

    private AttachOptions() {
    }

    /** 解析命令行；失败时抛出 {@link UsageException}（工具侧映射为退出码 2）。 */
    public static AttachOptions parse(String[] args) throws UsageException {
        AttachOptions options = new AttachOptions();
        for (int i = 0; i < args.length; i++) {
            String argument = args[i];
            if (argument == null) {
                continue;
            }
            if (argument.equals("-h") || argument.equals("/?") || argument.equals("--help")) {
                options.help = true;
                continue;
            }
            if (!argument.startsWith("--")) {
                throw new UsageException("无法识别的参数: " + argument);
            }
            String key = argument;
            String inline = null;
            int equals = argument.indexOf('=');
            if (equals > 2) {
                key = argument.substring(0, equals);
                inline = argument.substring(equals + 1);
            }
            // 布尔开关：不接受 =value，避免 --probe=false 这类语义歧义
            switch (key) {
                case "--fallback" -> {
                    options.fallbackFlag = Boolean.TRUE;
                    continue;
                }
                case "--no-fallback" -> {
                    options.fallbackFlag = Boolean.FALSE;
                    continue;
                }
                case "--skip-wait" -> {
                    options.skipWait = true;
                    continue;
                }
                case "--probe" -> {
                    options.probe = true;
                    continue;
                }
                case "--list" -> {
                    options.listOnly = true;
                    continue;
                }
                case "--once" -> {
                    options.once = true;
                    continue;
                }
                case "--marker-optional" -> {
                    options.markerOptional = true;
                    continue;
                }
                case "--supervise" -> {
                    options.supervise = true;
                    continue;
                }
                default -> {
                    // 需要值的选项走下面统一取值
                }
            }
            String value = inline;
            if (value == null) {
                if (i + 1 >= args.length) {
                    throw new UsageException("选项 " + key + " 缺少值");
                }
                value = args[++i];
            }
            switch (key) {
                case "--pid" -> options.pid = (int) parseLong("--pid", value, 1L, Integer.MAX_VALUE);
                case "--match" -> options.matchTokens = splitTokens(value);
                case "--lib" -> options.lib = Paths.get(value);
                case "--lib-dir" -> options.libDir = Paths.get(value);
                case "--lib-options" -> options.libOptions = value;
                case "--java-agent-jar" -> options.javaAgentJar = Paths.get(value);
                case "--agent-options" -> options.agentOptions = value;
                case "--marker" -> options.parseMarker(value);
                // 兼容旧写法：--marker-prop/--marker-value 等价于 --marker key=value
                case "--marker-prop" -> options.markerProp = requireNonBlank("--marker-prop", value);
                case "--marker-value" -> options.markerValue = value.isEmpty() ? null : value;
                case "--props-prefix" -> options.propsPrefixes.add(requireNonBlank("--props-prefix", value));
                case "--timeout", "--attach-timeout" ->
                        options.timeoutSeconds = parseLong("--attach-timeout/--timeout", value, 1L, 24L * 3600L);
                case "--interval", "--poll-interval" ->
                        options.intervalMillis = parseLong("--poll-interval/--interval", value, 50L, 600_000L);
                case "--delay" -> options.delayMillis = parseLong("--delay", value, 0L, 24L * 3600L * 1000L);
                case "--max-restarts" -> options.maxRestarts =
                        (int) parseLong("--max-restarts", value, 0L, 100L);
                case "--watch" -> options.watchSeconds =
                        parseLong("--watch", value, 0L, MAX_WATCH_SECONDS);
                case "--wait-target" -> options.waitTargetSeconds =
                        parseLong("--wait-target", value, 0L, MAX_WAIT_TARGET_SECONDS);
                case "--marker-wait" -> {
                    options.markerWaitSeconds = parseLong("--marker-wait", value,
                            0L, MAX_MARKER_WAIT_SECONDS);
                    // 显式给了 --marker-wait 即隐含"超时后仍注入"语义（两种写法等价）
                    options.markerOptional = true;
                }
                case "--log" -> options.logFile = Paths.get(requireNonBlank("--log", value));
                default -> throw new UsageException("未知选项: " + key);
            }
        }
        if (options.matchTokens != null && options.matchTokens.isEmpty()) {
            throw new UsageException("--match 不能为空列表");
        }
        if (options.markerValue != null && options.markerProp == null) {
            throw new UsageException("--marker-value 需要配合 --marker 或 --marker-prop 使用");
        }
        if (options.markerProp == null && (options.markerOptional || options.markerWaitSeconds != null)) {
            throw new UsageException("--marker-optional/--marker-wait 需要配合 --marker <属性[=值]> 使用"
                    + "（没有 --marker 时本来就会立即注入，不需要这两个开关）");
        }
        if (options.supervise && options.watchSeconds() > 0L) {
            throw new UsageException("--supervise 与 --watch 不能同时使用：--watch 是有限窗口的崩溃回退监护"
                    + "（窗口内目标消失 → exit 7），--supervise 是常驻监护 + 换 PID 自动重附（耗尽 → exit 8）");
        }
        if (options.supervise && options.listOnly) {
            throw new UsageException("--supervise 与 --list 不能同时使用（--list 只列候选后退出）");
        }
        return options;
    }

    private static List<String> splitTokens(String value) {
        List<String> tokens = new ArrayList<>();
        for (String token : value.split(",")) {
            String trimmed = token.trim();
            if (!trimmed.isEmpty()) {
                tokens.add(trimmed);
            }
        }
        return tokens;
    }

    private static String requireNonBlank(String key, String value) throws UsageException {
        if (value == null || value.isBlank()) {
            throw new UsageException(key + " 的值不能为空");
        }
        return value;
    }

    private static long parseLong(String key, String value, long min, long max) throws UsageException {
        long parsed;
        try {
            parsed = Long.parseLong(value.trim());
        } catch (NumberFormatException e) {
            throw new UsageException(key + " 需要整数，实际是: " + value);
        }
        if (parsed < min || parsed > max) {
            throw new UsageException(key + " 超出范围 [" + min + ", " + max + "]: " + parsed);
        }
        return parsed;
    }

    /** 解析 {@code --marker <属性名>[=<期望值>]}：只给属性名表示"存在即可"。 */
    private void parseMarker(String value) throws UsageException {
        int equals = value.indexOf('=');
        if (equals < 0) {
            markerProp = requireNonBlank("--marker", value);
            markerValue = null;
            return;
        }
        markerProp = requireNonBlank("--marker 属性名", value.substring(0, equals));
        String expected = value.substring(equals + 1);
        markerValue = expected.isEmpty() ? null : expected;
    }

    // ------------------------------------------------------------------
    // 只读访问器
    // ------------------------------------------------------------------

    public Integer pid() {
        return pid;
    }

    /** 显式 --match 候选词；null 表示用默认候选词。 */
    public List<String> matchTokens() {
        return matchTokens;
    }

    public Path lib() {
        return lib;
    }

    public Path libDir() {
        return libDir;
    }

    public String libOptions() {
        return libOptions;
    }

    public Path javaAgentJar() {
        return javaAgentJar;
    }

    public String agentOptions() {
        return agentOptions;
    }

    /** 是否允许 native 失败后回退 java agent；未显式指定时"给了 --java-agent-jar 就默认开"。 */
    public boolean fallback() {
        return fallbackFlag != null ? fallbackFlag : javaAgentJar != null;
    }

    /** 目标就绪标记属性名；null = 未配置（立即 attach，不等待）。 */
    public String markerProp() {
        return markerProp;
    }

    /** 目标就绪标记期望值；null = 属性存在即可。 */
    public String markerValue() {
        return markerValue;
    }

    /** --probe 时额外打印的属性 key 前缀（可重复指定）；空表示打印全部属性的有限快照。 */
    public List<String> propsPrefixes() {
        return propsPrefixes;
    }

    public long timeoutSeconds() {
        return timeoutSeconds;
    }

    public long intervalMillis() {
        return intervalMillis;
    }

    /** attach 前的额外等待（毫秒），给"目标进程重启/启动期"留时间。 */
    public long delayMillis() {
        return delayMillis;
    }

    public int maxRestarts() {
        return maxRestarts;
    }

    /**
     * 注入成功后的崩溃监护窗口（秒）：0 = 关闭。
     *
     * <p>窗口内目标进程消失 → 日志 ERROR {@code watch.died} + 退出码 7；
     * 窗口结束仍存活 → 日志 INFO {@code watch.ok} + 退出码 0。见 {@link #usage()}。
     */
    public long watchSeconds() {
        return watchSeconds;
    }

    /**
     * 常驻等待目标出现在 {@code VirtualMachine.list()} 里的上限（秒）：0 = 关闭（只扫一次候选）。
     *
     * <p>非 0 时候选发现改成每 {@code --interval} 毫秒重试一次 {@code list()}，
     * 直到命中 {@code --match}/{@code --pid} 或超时（退出码 3）；
     * {@code --once} 时只扫一次。见 {@link #usage()}。
     */
    public long waitTargetSeconds() {
        return waitTargetSeconds;
    }

    /**
     * 等待就绪标记超时后是否仍然注入（{@code --marker-optional} / {@code --marker-wait}）。
     *
     * <p>默认 {@code false}：marker 等不到 → exit 3（旧行为完全不变）。为 {@code true} 时
     * 超时只打 WARN 日志 {@code marker.timeout action=continue} 并继续注入，便于同一脚本
     * 同时跑"有 marker 的目标"和"没有 marker 的目标"。
     */
    public boolean markerOptional() {
        return markerOptional;
    }

    /**
     * 显式 {@code --marker-wait} 指定的秒数；{@code null} = 未指定（用 --timeout 作为上限）。
     */
    public Long markerWaitSeconds() {
        return markerWaitSeconds;
    }

    /**
     * 等待就绪标记实际上限（秒）：显式 {@code --marker-wait} 优先，否则用 {@code --timeout}。
     *
     * <p>只有 {@link #markerOptional()} 为 true 时这个上限才是"超时后继续注入"的语义；
     * 为 false 时行为与旧版一致（{@code --timeout} 超时 exit 3）。
     */
    public long markerWaitLimitSeconds() {
        if (markerWaitSeconds != null) {
            return markerWaitSeconds;
        }
        return timeoutSeconds;
    }

    /** 注入成功后是否常驻监护目标、目标换 PID 后自动重附（{@code --supervise}）。 */
    public boolean supervise() {
        return supervise;
    }

    public Path logFile() {
        return logFile;
    }

    public boolean skipWait() {
        return skipWait;
    }

    public boolean probe() {
        return probe;
    }

    public boolean listOnly() {
        return listOnly;
    }

    /** 只做一轮尝试：不重试 attach、不轮询标记、不跟随换 PID。 */
    public boolean once() {
        return once;
    }

    public boolean help() {
        return help;
    }

    /** 启动时打进日志的参数摘要（路径打印绝对路径便于复现）。 */
    public String summary() {
        StringBuilder builder = new StringBuilder();
        builder.append("pid=").append(pid == null ? "<自动发现>" : String.valueOf(pid));
        builder.append(" match=").append(matchTokens == null ? "<默认>" : matchTokens.toString());
        builder.append(" marker=").append(describeMarker());
        builder.append(" timeout=").append(timeoutSeconds).append("s");
        builder.append(" interval=").append(intervalMillis).append("ms");
        builder.append(" delay=").append(delayMillis).append("ms");
        builder.append(" once=").append(once);
        builder.append(" maxRestarts=").append(maxRestarts);
        builder.append(" watch=").append(watchSeconds).append("s");
        builder.append(" supervise=").append(supervise);
        builder.append(" markerOptional=").append(markerOptional);
        builder.append(" markerWait=").append(markerWaitSeconds == null
                ? "<未指定，用 timeout>" : markerWaitSeconds + "s");
        builder.append(" waitTarget=").append(waitTargetSeconds).append("s");
        builder.append(" skipWait=").append(skipWait);
        builder.append(" probe=").append(probe);
        builder.append(" fallback=").append(fallback());
        builder.append(" lib=").append(lib == null ? (libDir == null ? "<按平台推导>" : libDir.toAbsolutePath())
                : lib.toAbsolutePath());
        builder.append(" javaAgentJar=").append(javaAgentJar == null ? "<无>"
                : javaAgentJar.toAbsolutePath());
        return builder.toString();
    }

    private String describeMarker() {
        if (markerProp == null) {
            return "<未配置，立即attach>";
        }
        return markerValue == null ? markerProp + "(存在即可)" : markerProp + "=" + markerValue;
    }

    /** 完整用法文本（README 的"退出码表"与此一致）。 */
    public static String usage() {
        return String.join(System.lineSeparator(),
                "进程外 JVMTI / java agent attach 器（纯 JDK，不依赖 mod、不依赖具体游戏）",
                "",
                "用法:",
                "  java -cp <classes> starsword.attach.StarSwordAttach [选项]",
                "",
                "目标发现:",
                "  --pid <pid>            直接指定目标 PID（覆盖自动发现；仍会校验它是否在 list() 里）",
                "  --match <词1,词2>      按 displayName 子串过滤候选（默认 Java 游戏/启动器常见词；可覆盖）",
                "  --wait-target <秒>     常驻等待目标出现：每 --interval 毫秒重试 VirtualMachine.list()，",
                "                         直到命中 --match/--pid 或超时（范围 0.." + MAX_WAIT_TARGET_SECONDS
                        + "，默认 " + DEFAULT_WAIT_TARGET_SECONDS + "=关闭）",
                "                         --once 时只扫一次；--list 仍然只列一次、不受本选项影响",
                "  --list                 只列出候选 JVM 后退出（exit 0）",
                "",
                "等待目标就绪（通用的\"目标进程重启/启动握手\"，不内置任何属性名）:",
                "  --marker <属性[=值]>   等目标系统属性出现/等于期望值后再注入；",
                "                         只给属性名 = \"存在即可\"；不传 = 不等待，立即 attach",
                "  --marker-prop <名>     --marker <名> 的等价旧写法（保留兼容）",
                "  --marker-value <值>    --marker <名=值> 的等价旧写法（需配合 --marker/--marker-prop）",
                "  --marker-optional      等标记超时后仍然注入（默认关闭：超时 exit 3）；上限用 --timeout，",
                "                         可再配 --marker-wait 单独指定；日志 marker.timeout action=continue",
                "  --marker-wait <秒>     等标记的上限（范围 0.." + MAX_MARKER_WAIT_SECONDS
                        + "，隐含 --marker-optional）；",
                "                         不传时用 --timeout；0 = 不等、直接注入",
                "  --timeout <秒>         等待上限（默认 " + DEFAULT_TIMEOUT_SECONDS + "；别名 --attach-timeout）",
                "  --interval <毫秒>      轮询间隔（默认 " + DEFAULT_INTERVAL_MILLIS + "，最小 50；别名 --poll-interval）",
                "  --delay <毫秒>         attach 前先等待（默认 0；给目标重启/启动留时间）",
                "  --max-restarts <次数>  最多跟随几次换 PID（默认 " + DEFAULT_MAX_RESTARTS + "，0=不跟随）",
                "  --once                 只做一轮：不重试 attach、不轮询标记、不跟随换 PID，失败立即退出",
                "  --skip-wait            不等待标记，直接 attach（忽略 --marker 配置）",
                "  --probe                就绪后只打印目标属性快照，不加载任何 agent（探针）",
                "  --props-prefix <前缀>  probe 时额外打印该前缀的属性（可重复；不传则打印有限快照）",
                "",
                "注入后监护（崩溃回退）:",
                "  --watch <秒>           注入成功后每 ~500ms 轮询目标 PID 是否仍存活，持续指定秒数",
                "                         （范围 0.." + MAX_WATCH_SECONDS + "，默认 " + DEFAULT_WATCH_SECONDS
                        + "=关闭）；与 --once/--max-restarts",
                "                         并用时监控\"最终成功注入的那个 PID\"：PID 变化/进程消失都算 died",
                "                         窗口内目标消失 → 日志 ERROR watch.died（action=abort）+ 退出码 7",
                "                         窗口结束仍存活 → 日志 INFO watch.ok + 退出码 0",
                "  --supervise            注入成功后不退出，常驻监护：目标 PID 死亡 → 轮询 --match/--pid 规则",
                "                         找回新 PID → 自动重新 attach + 注入（每次打 supervise.* 日志）",
                "                         已重附次数受 --max-restarts 限制（默认 " + DEFAULT_MAX_RESTARTS
                        + "）；找回新 PID 的等待上限用 --timeout",
                "                         达到上限/等不到新目标 → 日志 ERROR supervise.giveup + 退出码 8",
                "                         Ctrl+C 退出由 JVM/控制台决定（日志 supervise.stop reason=console）",
                "                         与 --watch 互斥；--once 时目标死亡即 giveup（不重附）",
                "",
                "加载:",
                "  --lib <路径>           显式指定 native 库（Windows .dll / Linux .so / macOS .dylib）",
                "  --lib-dir <目录>       在指定目录里按平台文件名推导 native 库",
                "  --lib-options <串>     传给 loadAgentLibrary 的 options（native 侧 key=value 逗号分隔）",
                "  --java-agent-jar <jar> java agent 回退用的 jar（loadAgent）",
                "  --agent-options <串>   传给 loadAgent 的 options",
                "  --fallback             加载失败/库缺失时回退 java agent（给了 --java-agent-jar 时默认开启）",
                "  --no-fallback          强制关闭 java 回退",
                "",
                "日志:",
                "  --log <路径>           独立日志文件（默认 ./starsword-attach.log；不写游戏日志）",
                "  --help                 显示本帮助并退出（exit 0）",
                "",
                "退出码:",
                "  0  成功（含经 java agent 回退成功；日志里 channel=java）",
                "  1  未预期内部错误（堆栈打到 stderr）",
                "  2  参数错误",
                "  3  找不到目标（PID 不存在/无匹配候选/--wait-target 等待目标出现超时/等待标记超时/跟随次数耗尽）",
                "  4  attach 失败（权限不足、self-attach 被拒、jdk.attach 缺失或不可用）",
                "  5  native 库加载失败（库不存在、架构不符、Agent_OnAttach 返回非 0），且未成功回退",
                "  7  --watch 监护窗口内目标进程消失/崩溃（崩溃回退护栏；与 0/2/3/4/5 不冲突）",
                "  8  --supervise 结束但未能继续监护：目标死亡且 --max-restarts 耗尽 / 等新目标超时 /",
                "     --once 下目标死亡（与 --watch 的 7 区分；Ctrl+C 由 JVM/控制台决定退出码）");
    }

    /** 参数错误（对应退出码 2）。 */
    public static final class UsageException extends Exception {

        private static final long serialVersionUID = 1L;

        public UsageException(String message) {
            super(message);
        }
    }
}
