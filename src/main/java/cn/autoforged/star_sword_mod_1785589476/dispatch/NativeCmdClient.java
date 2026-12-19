package cn.autoforged.star_sword_mod_1785589476.dispatch;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * <b>native 命令通道（Java 侧）</b>：文件式请求/响应，避免 JNI 反向绑定。
 *
 * <p>协议见 {@code docs/dispatch.md}「native 命令通道」：
 * <pre>
 *   &lt;dir&gt;/&lt;seq&gt;.cmd.tsv   第一行 pid=&lt;本进程 pid&gt;，其后每行一条命令
 *   &lt;dir&gt;/&lt;seq&gt;.res.tsv   native 原子写：ok/count/done/failed/reason + 逐类结果
 * </pre>
 *
 * <p>安全：命令文件由本进程写（首行 PID），native 侧再校验一次；Java 侧在这里先做
 * 参数白名单与类名过滤，绝不下发“平台/我方类”或任意字符串。只读的
 * {@code classdigest} 是例外：它只允许合法类名，不拒绝平台/我方类，因为 SelfGuard
 * 需要读取这些类的方法指纹；它不写任何字节。
 *
 * <p>本类刻意不依赖 Minecraft；只做文件格式、序号、PID 与结果解析，便于离线单测。
 */
public final class NativeCmdClient {

    public static final String PROP_ENABLED = "star_sword.nativecmd.enabled";
    public static final String PROP_DIR = "star_sword.nativecmd.dir";
    public static final String DEFAULT_DIR = "config/star_sword/nativecmd";

    /** 与 native 侧一致：单条命令最多 50 个类。 */
    public static final int MAX_CLASSES = 50;
    /** 单个命令文件上限（native 侧同值，坏文件直接拒绝）。 */
    public static final long MAX_COMMAND_BYTES = 2L * 1024L * 1024L;

    private static final Pattern SEQ_FILE = Pattern.compile("(\\d+)\\.(cmd|res)\\.tsv");
    private static final Pattern JAVA_CLASS =
            Pattern.compile("[A-Za-z_$][A-Za-z0-9_$]*(\\.[A-Za-z_$][A-Za-z0-9_$]*)*");
    private static final Pattern UUID_TEXT = Pattern.compile(
            "[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}");
    /** ctrl 通道的开关 id：小写字母开头，只允许小写字母/数字/下划线。 */
    private static final Pattern CTRL_ID = Pattern.compile("[a-z][a-z0-9_]*");
    /** ctrl 数值字面量：布尔 0/1/true/false 或有限十进制数。 */
    private static final Pattern CTRL_VALUE = Pattern.compile(
            "(?i:true|false)|[+-]?(?:\\d+(?:\\.\\d*)?|\\.\\d+)(?:[eE][+-]?\\d+)?");

    private static final Set<String> COMMANDS = new LinkedHashSet<>(List.of(
            "hollow", "restore", "deepremove", "swapcontainer", "rereg", "status", "panic",
            "ctrl.set", "ctrl.get", "ctrl.dump", "seatguard.readd", "seatguard.status",
            "selfguard.restore", "classdigest", "policy.reload"));

    /** classdigest 的等待上限：只读 GetBytecodes，正常远小于此值。 */
    private static final long CLASS_DIGEST_TIMEOUT_MS = 3_000L;

    private static final AtomicLong LOCAL_SEQ = new AtomicLong();
    private static final Set<Long> PROCESSED = Collections.synchronizedSet(new LinkedHashSet<>());
    private static final List<Result> RESULTS = Collections.synchronizedList(new ArrayList<>());

    private static volatile long lastPollMs;
    private static volatile long lastSubmitMs;
    private static volatile String lastError = "";
    private static volatile int submitted;
    private static volatile int done;
    private static volatile int failed;

    private NativeCmdClient() {
    }

    // ===================== 配置 =====================

    public static boolean enabled() {
        String raw = System.getProperty(PROP_ENABLED, "true");
        return raw == null || !"false".equalsIgnoreCase(raw.trim());
    }

    public static Path dir() {
        String raw = System.getProperty(PROP_DIR, DEFAULT_DIR);
        if (raw == null || raw.isBlank()) {
            raw = DEFAULT_DIR;
        }
        return Paths.get(raw);
    }

    /**
     * nativecmd 是否“有机会可用”：开关打开且目录已存在。
     *
     * <p>SelfGuard 的周期检查不能每次都对不存在的 nativecmd 目录等满
     * {@value #CLASS_DIGEST_TIMEOUT_MS}ms；目录存在是 native 侧已装配通道的最低保底证据，
     * 真正的失败仍由等待结果与 SelfGuard 的退避处理。
     */
    public static boolean available() {
        return enabled() && Files.isDirectory(dir());
    }

    public static long currentPid() {
        try {
            return ProcessHandle.current().pid();
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    // ===================== 命令格式 =====================

    /** 一条命令文件的文本（第一行 PID，第二行命令）。 */
    public static String formatCommand(long pid, String command, String... args) {
        StringBuilder sb = new StringBuilder();
        sb.append("pid=").append(pid).append('\n');
        sb.append(command == null ? "" : command);
        if (args != null) {
            for (String arg : args) {
                sb.append('\t').append(arg == null ? "" : arg);
            }
        }
        sb.append('\n');
        return sb.toString();
    }

    /**
     * 校验命令是否能安全下发。
     *
     * @return 空串 = 通过；否则是拒绝原因
     */
    public static String validate(String command, String... args) {
        if (command == null || !COMMANDS.contains(command)) {
            return "unknown-command";
        }
        String[] values = args == null ? new String[0] : args;
        switch (command) {
            case "hollow", "restore" -> {
                if (values.length != 1) {
                    return "args";
                }
                List<String> classes = splitClasses(values[0]);
                if (classes.isEmpty()) {
                    return "no-class";
                }
                if (classes.size() > MAX_CLASSES) {
                    return "too-many-classes";
                }
                for (String className : classes) {
                    if (!JAVA_CLASS.matcher(className).matches()) {
                        return "bad-class:" + className;
                    }
                    if (DispatchPolicy.isRefused(className)
                            || cn.autoforged.star_sword_mod_1785589476.helper
                            .DeathTrapAttribution.isPlatformClass(className)
                            || cn.autoforged.star_sword_mod_1785589476.helper
                            .DeathTrapAttribution.isSelfClass(className)) {
                        return "refused-class:" + className;
                    }
                }
            }
            case "deepremove" -> {
                if (values.length != 2) {
                    return "args";
                }
                if (!UUID_TEXT.matcher(values[0]).matches()) {
                    return "bad-uuid";
                }
                String mode = values[1] == null ? "" : values[1].toUpperCase(Locale.ROOT);
                if (!"KILLED".equals(mode) && !"DISCARDED".equals(mode)) {
                    return "bad-mode";
                }
            }
            case "swapcontainer" -> {
                if (values.length != 1) {
                    return "args";
                }
                String kind = values[0] == null ? "" : values[0].toLowerCase(Locale.ROOT);
                if (!"entities".equals(kind) && !"sections".equals(kind)) {
                    return "bad-kind";
                }
            }
            case "rereg", "status", "panic", "ctrl.dump", "seatguard.readd", "seatguard.status",
                    "selfguard.restore", "policy.reload" -> {
                if (values.length != 0) {
                    return "args";
                }
            }
            case "classdigest" -> {
                if (values.length != 1) {
                    return "args";
                }
                List<String> classes = splitClasses(values[0]);
                if (classes.isEmpty()) {
                    return "no-class";
                }
                if (classes.size() > MAX_CLASSES) {
                    return "too-many-classes";
                }
                for (String className : classes) {
                    if (!JAVA_CLASS.matcher(className).matches()) {
                        return "bad-class:" + className;
                    }
                }
            }
            case "ctrl.get" -> {
                if (values.length != 1) {
                    return "args";
                }
                if (values[0] == null || !CTRL_ID.matcher(values[0]).matches()) {
                    return "bad-id";
                }
            }
            case "ctrl.set" -> {
                if (values.length != 2) {
                    return "args";
                }
                if (values[0] == null || !CTRL_ID.matcher(values[0]).matches()) {
                    return "bad-id";
                }
                if (values[1] == null || !CTRL_VALUE.matcher(values[1].trim()).matches()
                        || isNonFinite(values[1])) {
                    return "bad-value";
                }
            }
            default -> {
                return "unknown-command";
            }
        }
        return "";
    }

    /** 逗号分隔的类清单（去空白、去重、保序）。 */
    public static List<String> splitClasses(String raw) {
        if (raw == null || raw.isBlank()) {
            return List.of();
        }
        Set<String> out = new LinkedHashSet<>();
        for (String part : raw.split(",")) {
            String trimmed = part.trim();
            if (!trimmed.isEmpty()) {
                out.add(trimmed);
            }
        }
        return new ArrayList<>(out);
    }

    // ===================== 下发 =====================

    /**
     * 写一条命令文件并返回序号；禁用/校验失败/IO 失败返回 0。
     *
     * <p>调用方通常是服务端 tick 或面板操作；本方法只做文件 IO，不等待 native。
     */
    public static synchronized long submit(String command, String... args) {
        if (!enabled()) {
            return 0L;
        }
        String invalid = validate(command, args);
        if (!invalid.isEmpty()) {
            lastError = "invalid:" + invalid;
            log("nativecmd.submit.reject cmd=" + command
                    + " reason=" + invalid);
            return 0L;
        }
        Path dir = dir();
        try {
            Files.createDirectories(dir);
            long seq = nextSequence(dir);
            Path target = dir.resolve(seq + ".cmd.tsv");
            Path tmp = dir.resolve(seq + ".cmd.tsv.tmp");
            String text = formatCommand(currentPid(), command, args);
            Files.writeString(tmp, text, StandardCharsets.UTF_8);
            moveAtomic(tmp, target);
            submitted++;
            lastSubmitMs = System.currentTimeMillis();
            log("nativecmd.submit seq=" + seq + " cmd=" + command
                    + " dir=" + dir);
            return seq;
        } catch (Throwable throwable) {
            lastError = "submit:" + throwable.getClass().getSimpleName();
            log("nativecmd.submit.fail cmd=" + command
                    + " error=" + throwable);
            return 0L;
        }
    }

    /**
     * 下一个序号：目录内已有的最大数字序号 + 1，绝不覆盖历史文件。
     */
    public static long nextSequence(Path dir) throws IOException {
        long max = 0L;
        if (Files.isDirectory(dir)) {
            try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.tsv")) {
                for (Path path : stream) {
                    Long seq = sequenceOf(path.getFileName().toString());
                    if (seq != null && seq > max) {
                        max = seq;
                    }
                }
            }
        }
        long candidate = Math.max(max + 1L, LOCAL_SEQ.get() + 1L);
        LOCAL_SEQ.set(candidate);
        return candidate;
    }

    /** 从文件名解析序号（非 {@code 数字.cmd.tsv}/{@code .res.tsv} 返回 null）。 */
    public static Long sequenceOf(String fileName) {
        if (fileName == null) {
            return null;
        }
        var matcher = SEQ_FILE.matcher(fileName);
        if (!matcher.matches()) {
            return null;
        }
        try {
            return Long.parseLong(matcher.group(1));
        } catch (NumberFormatException ignored) {
            return null;
        }
    }

    private static void moveAtomic(Path tmp, Path target) throws IOException {
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE,
                    StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException unsupported) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    // ===================== 结果 =====================

    /** 单类结果。 */
    public record ClassResult(String className, boolean ok, String reason,
                              long bytes, String undo) {
    }

    /**
     * 一条命令的最终结果。
     *
     * <p>{@code rows} 是结果文件里既不是 {@code k=v} 也不是 {@code class=} 的原始行
     * （去尾空白、保持文件顺序），ctrl 协议用它携带 {@code snapshot} / {@code ctrl} 行。
     * 为了不破坏既有调用方，保留 10 参数兼容构造（{@code rows} 为空表）。
     */
    public record Result(long seq, String cmd, boolean ok, int count, int done, int failed,
                         String reason, long tookMs, List<ClassResult> classes, String raw,
                         List<String> rows) {

        public Result {
            rows = rows == null ? List.of() : List.copyOf(rows);
        }

        /** 兼容构造：旧调用方不关心原始行。 */
        public Result(long seq, String cmd, boolean ok, int count, int done, int failed,
                      String reason, long tookMs, List<ClassResult> classes, String raw) {
            this(seq, cmd, ok, count, done, failed, reason, tookMs, classes, raw, List.of());
        }

        public String summary() {
            return "seq=" + seq + " cmd=" + cmd + " ok=" + (ok ? 1 : 0)
                    + " done=" + done + "/" + count + " failed=" + failed
                    + " reason=" + (reason == null || reason.isEmpty() ? "-" : reason)
                    + " ms=" + tookMs;
        }
    }

    /** 解析一个 {@code .res.tsv} 的内容（坏行忽略，绝不抛异常）。 */
    public static Result parseResult(long seq, String text) {
        Map<String, String> fields = new LinkedHashMap<>();
        List<ClassResult> classes = new ArrayList<>();
        List<String> rows = new ArrayList<>();
        if (text != null) {
            for (String line : text.split("\\R")) {
                String trimmed = line.trim();
                if (trimmed.isEmpty() || trimmed.startsWith("#")) {
                    continue;
                }
                if (trimmed.startsWith("class=")) {
                    classes.add(parseClassLine(trimmed));
                    continue;
                }
                int eq = trimmed.indexOf('=');
                if (eq > 0) {
                    fields.put(trimmed.substring(0, eq), trimmed.substring(eq + 1));
                } else {
                    // 非 k=v / class= 的原始行：ctrl 通道的 snapshot / ctrl 行靠这里带出。
                    rows.add(trimmed);
                }
            }
        }
        long parsedSeq = parseLong(fields.get("seq"), seq);
        return new Result(parsedSeq,
                fields.getOrDefault("cmd", "?"),
                "1".equals(fields.get("ok")),
                (int) parseLong(fields.get("count"), classes.size()),
                (int) parseLong(fields.get("done"), 0),
                (int) parseLong(fields.get("failed"), 0),
                fields.getOrDefault("reason", ""),
                parseLong(fields.get("ms"), 0L),
                classes, text == null ? "" : text, rows);
    }

    /**
     * 读取一个已完成的结果文件；不存在 / 读失败返回 {@code null}。
     *
     * @param seq 命令序号（对应 {@code <seq>.res.tsv}）
     */
    public static Result readResult(long seq) {
        if (seq <= 0L) {
            return null;
        }
        Path path = dir().resolve(seq + ".res.tsv");
        try {
            if (!Files.isRegularFile(path) || Files.size(path) > MAX_COMMAND_BYTES) {
                return null;
            }
            String text = Files.readString(path, StandardCharsets.UTF_8);
            return parseResult(seq, text);
        } catch (Throwable throwable) {
            return null;
        }
    }

    /**
     * 等待一个结果文件出现（每 20ms 轮询）；超时返回 {@code null}。
     *
     * <p>只做“读文件 + 睡 20ms”，不阻塞 native、不参与 {@link #poll()} 的去重状态，
     * 因此 ctrl 通道可以独立等待自己的应答。
     */
    public static Result awaitResult(long seq, long timeoutMs) {
        if (seq <= 0L) {
            return null;
        }
        long deadline = System.nanoTime() + Math.max(0L, timeoutMs) * 1_000_000L;
        while (true) {
            Result result = readResult(seq);
            if (result != null) {
                return result;
            }
            long remainingMs = (deadline - System.nanoTime()) / 1_000_000L;
            if (remainingMs <= 0L) {
                return null;
            }
            try {
                Thread.sleep(Math.min(20L, remainingMs));
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                return null;
            }
        }
    }

    /**
     * 读取一批类的运行期方法字节码聚合指纹（nativecmd {@code classdigest}）。
     *
     * <p>结果只包含 native 成功返回、且 digest 为 64 位小写 hex 的类；通道不可用、超时、
     * 部分失败时缺省项由调用方按“不可用”处理，不能当成“未篡改”。
     *
     * @param classNames 点号类名；最多 {@value #MAX_CLASSES} 个
     */
    public static Map<String, String> classDigests(List<String> classNames) {
        if (!available() || classNames == null || classNames.isEmpty()) {
            return Map.of();
        }
        List<String> cleaned = splitClasses(String.join(",", classNames));
        if (cleaned.isEmpty() || cleaned.size() > MAX_CLASSES) {
            return Map.of();
        }
        long seq = submit("classdigest", String.join(",", cleaned));
        if (seq <= 0L) {
            return Map.of();
        }
        Result result = awaitResult(seq, CLASS_DIGEST_TIMEOUT_MS);
        if (result == null) {
            lastError = "classdigest:timeout";
            return Map.of();
        }
        Map<String, String> out = new LinkedHashMap<>();
        for (String rawLine : result.raw().split("\\R")) {
            String line = rawLine.trim();
            if (!line.startsWith("class=")) {
                continue;
            }
            String className = "";
            String digest = "";
            boolean ok = false;
            for (String part : line.split("\\t")) {
                int eq = part.indexOf('=');
                if (eq <= 0) {
                    continue;
                }
                String key = part.substring(0, eq);
                String value = part.substring(eq + 1);
                if ("class".equals(key)) {
                    className = value;
                } else if ("digest".equals(key)) {
                    digest = value;
                } else if ("ok".equals(key)) {
                    ok = "1".equals(value);
                }
            }
            if (ok && !className.isEmpty() && digest.matches("[0-9a-f]{64}")) {
                out.put(className, digest);
            }
        }
        return out;
    }

    private static ClassResult parseClassLine(String line) {
        String[] parts = line.split("\\t");
        String className = "";
        boolean ok = false;
        String reason = "";
        long bytes = 0L;
        String undo = "";
        for (String part : parts) {
            int eq = part.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = part.substring(0, eq);
            String value = part.substring(eq + 1);
            switch (key) {
                case "class" -> className = value;
                case "ok" -> ok = "1".equals(value);
                case "reason" -> reason = value;
                case "bytes" -> bytes = parseLong(value, 0L);
                case "undo" -> undo = value;
                default -> {
                    // 未知字段向前兼容：忽略
                }
            }
        }
        return new ClassResult(className, ok, reason, bytes, undo);
    }

    /**
     * 扫描已完成结果（每 tick 由 dispatch 调用；只处理新序号）。
     *
     * <p>不删除结果文件：它们和 native 日志一起作为离线/现场证据。
     */
    public static void poll() {
        if (!enabled()) {
            return;
        }
        Path dir = dir();
        if (!Files.isDirectory(dir)) {
            return;
        }
        lastPollMs = System.currentTimeMillis();
        List<Path> files = new ArrayList<>();
        try (DirectoryStream<Path> stream = Files.newDirectoryStream(dir, "*.res.tsv")) {
            for (Path path : stream) {
                files.add(path);
            }
        } catch (Throwable throwable) {
            lastError = "poll:" + throwable.getClass().getSimpleName();
            return;
        }
        files.sort((a, b) -> {
            Long sa = sequenceOf(a.getFileName().toString());
            Long sb = sequenceOf(b.getFileName().toString());
            return Long.compare(sa == null ? Long.MAX_VALUE : sa, sb == null ? Long.MAX_VALUE : sb);
        });
        for (Path path : files) {
            Long seq = sequenceOf(path.getFileName().toString());
            if (seq == null || PROCESSED.contains(seq)) {
                continue;
            }
            try {
                if (Files.size(path) > MAX_COMMAND_BYTES) {
                    PROCESSED.add(seq);
                    continue;
                }
                String text = Files.readString(path, StandardCharsets.UTF_8);
                Result result = parseResult(seq, text);
                PROCESSED.add(seq);
                RESULTS.add(result);
                if (result.ok()) {
                    done++;
                } else {
                    failed++;
                }
                log("nativecmd.result " + result.summary());
            } catch (Throwable throwable) {
                PROCESSED.add(seq);
                lastError = "read:" + throwable.getClass().getSimpleName();
            }
        }
    }

    /** 日志在纯离线测试里可能没有 Forge/Minecraft；失败只吞掉，不影响命令通道。 */
    private static void log(String message) {
        try {
            ModLog.log(ModLog.AGENT, message);
        } catch (Throwable ignored) {
            // offline test / 早期启动：没有日志后端不是错误
        }
    }

    // ===================== 状态 / 测试辅助 =====================

    public static List<String> statusLines() {
        List<String> lines = new ArrayList<>();
        lines.add("nativecmd: enabled=" + (enabled() ? 1 : 0) + " dir=" + dir()
                + " submitted=" + submitted + " done=" + done + " failed=" + failed
                + (lastSubmitMs > 0 ? " lastSubmitMs=" + lastSubmitMs : "")
                + (lastError.isEmpty() ? "" : " lastError=" + lastError));
        synchronized (RESULTS) {
            int from = Math.max(0, RESULTS.size() - 3);
            for (int i = from; i < RESULTS.size(); i++) {
                lines.add("  " + RESULTS.get(i).summary());
            }
        }
        return lines;
    }

    /** 测试/停机清理。 */
    public static void reset() {
        PROCESSED.clear();
        RESULTS.clear();
        submitted = 0;
        done = 0;
        failed = 0;
        lastError = "";
        lastSubmitMs = 0L;
        lastPollMs = 0L;
        LOCAL_SEQ.set(0L);
    }

    public static long lastPollMs() {
        return lastPollMs;
    }

    /** 布尔字面量总是有限；数值字面量拒绝 NaN/Infinity（即便正则已被挡住，仍再校验一次）。 */
    private static boolean isNonFinite(String raw) {
        String value = raw == null ? "" : raw.trim();
        if ("true".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value)) {
            return false;
        }
        try {
            return !Double.isFinite(Double.parseDouble(value));
        } catch (NumberFormatException ignored) {
            return true;
        }
    }

    static long parseLong(String raw, long fallback) {
        if (raw == null || raw.isBlank()) {
            return fallback;
        }
        try {
            return Long.parseLong(raw.trim());
        } catch (NumberFormatException ignored) {
            return fallback;
        }
    }
}
