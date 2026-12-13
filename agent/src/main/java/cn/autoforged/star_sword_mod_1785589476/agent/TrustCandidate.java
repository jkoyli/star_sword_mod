package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Instant;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * ⑩-C 任务 1：把每一次 {@code attachguard.blocked} 变成<b>一行可直接粘贴的 trust 候选</b>。
 *
 * <p>背景（设计 §6.1）：{@code block} 不设"转正门"，误伤的唯一处置是把那个 jar 的精确路径
 * 写进 {@code config/star_sword/trust.jsonl}。如果每次误伤都要用户自己去算 SHA、自己拼 JSON，
 * 这个"便宜的后门"就不便宜，block 最终会被迫降级成 audit。所以强制：
 * <b>每次拒绝都异步产出一行候选</b>。
 *
 * <p>实现取的是"读 native 日志尾"这一条（不新增 JNI/事件通道）：
 * <ol>
 *   <li>native 在 {@code attachguard.blocked} 行里记 {@code path="<规范化绝对路径>"}
 *       （只有日志字段，不改判定）；</li>
 *   <li>本类每 {@value #POLL_MILLIS}ms 读一次 native 日志的新增部分；</li>
 *   <li>对路径算 SHA-256（在同一后台线程里限频，单文件失败只记 WARN，不重试风暴）；</li>
 *   <li>追加一行扁平 JSON 到 {@code logs/attach-rejected.jsonl}，字段名与 trust.jsonl 完全同名。</li>
 * </ol>
 *
 * <p><b>只写候选文件，绝不自动信任</b>：候选文件不是 trust 输入，用户人工粘贴后才生效。
 * 这和"禁止 TOFU"是同一条纪律。
 *
 * <p>失败语义：日志路径未知/文件缺失/读失败 → 只记一条 WARN 后停用（不影响 attachguard 本身）；
 * 单文件 SHA 失败 → 记 WARN 后跳过该条（用户仍可用 {@code trust-report.ps1 --agents}）。
 */
public final class TrustCandidate {

    /** native 日志轮询周期（毫秒）。 */
    public static final long POLL_MILLIS = 500L;

    /** 候选文件相对工作目录的落点。 */
    public static final String RELATIVE = AttachGuard.REJECTED_CANDIDATES_RELATIVE;

    private static final Object LOCK = new Object();
    private static volatile boolean started;

    private TrustCandidate() {
    }

    /** 候选文件路径（{@code <root>/logs/attach-rejected.jsonl}）。 */
    public static Path rejectedFile(Path root) {
        Path base = root == null ? Path.of("").toAbsolutePath() : root;
        return base.resolve("logs").resolve("attach-rejected.jsonl");
    }

    /**
     * 从 agent options / 系统属性里解析 native 日志路径（{@code log=}）。
     *
     * <p>优先级：{@code -Dstar_sword.native.options} &gt; agent option {@code libOptions=} /
     * {@code nativeattach=} 里的 {@code log=} &gt; 默认 {@code <root>/logs/star_sword_jvmti.log}
     * （NativeEarlyAttach / NativeChannel 的默认落点）。解析不出绝对路径时返回 {@code null}。
     */
    public static Path resolveNativeLog(Path root, Map<String, String> options) {
        Path parsed = parseLog(System.getProperty(AttachGuard.PROP_NATIVE_OPTIONS));
        if (parsed != null) {
            return parsed;
        }
        if (options != null) {
            parsed = parseLog(options.get("libOptions"));
            if (parsed == null) {
                parsed = parseLog(options.get("nativeattach"));
            }
            if (parsed != null) {
                return parsed;
            }
        }
        Path base = root == null ? Path.of("").toAbsolutePath() : root;
        return base.resolve("logs").resolve("star_sword_jvmti.log").toAbsolutePath();
    }

    /** 从逗号/分号分隔的 options 串里取 {@code log=}；空/相对路径当作没有。 */
    static Path parseLog(String options) {
        if (options == null || options.isBlank()) {
            return null;
        }
        for (String segment : options.split("[,;]")) {
            String trimmed = segment.trim();
            if (!trimmed.regionMatches(true, 0, "log=", 0, 4)) {
                continue;
            }
            String raw = trimmed.substring(4).trim();
            if (raw.length() >= 2 && raw.charAt(0) == '"' && raw.charAt(raw.length() - 1) == '"') {
                raw = raw.substring(1, raw.length() - 1);
            }
            try {
                Path path = Path.of(raw);
                if (path.isAbsolute()) {
                    return path;
                }
            } catch (RuntimeException invalid) {
                return null;
            }
        }
        return null;
    }

    /**
     * 启动后台候选产出线程（只启动一次）。{@code nativeLog} 为 {@code null} 时记一条 WARN 停用；
     * 任何异常都吞掉并记 WARN——候选行是"便利设施"，不允许拖垮 attachguard / 启动。
     */
    public static void start(Path nativeLog, Path rejected, Path root) {
        synchronized (LOCK) {
            if (started) {
                return;
            }
            started = true;
        }
        if (nativeLog == null) {
            AgentLog.warn("attachguard.candidate.watch off reason=no-native-log"
                    + " hint=use tools/trust-report.ps1 -Agents");
            return;
        }
        Thread worker = new Thread(() -> run(nativeLog, rejected, root),
                "ss-attachguard-candidates");
        worker.setDaemon(true);
        worker.start();
        AgentLog.infoAlways("attachguard.candidate.watch on nativeLog=" + nativeLog
                + " out=" + rejected + " note=read-only-candidates-never-auto-trust");
    }

    private static void run(Path nativeLog, Path rejected, Path root) {
        long offset = 0L;
        long lastHashMs = 0L;
        Set<String> seen = new LinkedHashSet<>();
        Set<String> failed = new LinkedHashSet<>();
        loadExisting(rejected, seen);
        // 从"当前文件尾"开始：只产出本次启动之后发生的拒绝。否则每次重启都会把历史
        // attachguard.blocked 行重新算一遍 SHA（旧路径可能早已不存在），候选文件会被
        // 上一次启动的事件污染。attachguard 的 watcher 总是先于 native 提升为 block
        // 启动（运行期 attach：Java init 在 native load 之前；启动期 -agentpath：
        // native 先只 arm audit，等 Java 写就绪文件后才提升），所以这里不会漏事件。
        try {
            if (Files.isRegularFile(nativeLog)) {
                offset = Files.size(nativeLog);
            }
        } catch (Throwable ignored) {
            offset = 0L;
        }
        AgentLog.infoAlways("attachguard.candidate.ready existing=" + seen.size()
                + " offset=" + offset + " file=" + rejected);
        while (true) {
            try {
                Thread.sleep(POLL_MILLIS);
            } catch (InterruptedException interrupted) {
                return;
            }
            try {
                if (!Files.isRegularFile(nativeLog)) {
                    continue;
                }
                long size = Files.size(nativeLog);
                if (size < offset) {
                    // 日志被 rotate/truncate：从头再读；已产出的候选不重复（seen 保留路径）。
                    offset = 0L;
                }
                if (size == offset) {
                    continue;
                }
                StringBuilder chunk = new StringBuilder();
                try (RandomAccessFile raf = new RandomAccessFile(nativeLog.toFile(), "r")) {
                    raf.seek(offset);
                    byte[] buffer = new byte[8 * 1024];
                    int read;
                    while ((read = raf.read(buffer)) > 0) {
                        chunk.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
                    }
                    offset = raf.getFilePointer();
                }
                for (String line : chunk.toString().split("\n")) {
                    if (line.indexOf("event=attachguard.blocked") < 0) {
                        continue;
                    }
                    String path = extractBlockedPath(line);
                    if (path == null || seen.contains(path) || failed.contains(path)) {
                        continue;
                    }
                    // 限频：最多每 1s 算一个 SHA（拒绝风暴时不会把 CPU 打满）。
                    long now = System.currentTimeMillis();
                    long wait = 1000L - (now - lastHashMs);
                    if (wait > 0) {
                        try {
                            Thread.sleep(wait);
                        } catch (InterruptedException interrupted) {
                            return;
                        }
                    }
                    lastHashMs = System.currentTimeMillis();
                    try {
                        String sha = TrustAnchor.sha256(Path.of(path));
                        appendCandidate(rejected, lastHashMs, path, sha);
                        seen.add(path);
                        AgentLog.infoAlways("attachguard.candidate path=" + path
                                + " sha256=" + sha + " out=" + rejected
                                + " note=rejected-by-attachguard（可直接粘贴进 trust.jsonl）");
                    } catch (Throwable t) {
                        failed.add(path);
                        AgentLog.warn("attachguard.candidate.fail path=" + path
                                + " reason=" + t.getClass().getSimpleName()
                                + (t.getMessage() == null ? "" : ":" + t.getMessage())
                                + " action=skip hint=use tools/trust-report.ps1 -Agents");
                    }
                }
            } catch (Throwable t) {
                AgentLog.warn("attachguard.candidate.poll.fail " + t);
            }
        }
    }

    /** 读已有候选文件里的 path，避免重启后再追加重复行。 */
    private static void loadExisting(Path rejected, Set<String> seen) {
        try {
            if (!Files.isRegularFile(rejected)) {
                return;
            }
            for (String line : Files.readAllLines(rejected, StandardCharsets.UTF_8)) {
                String path = extractJsonString(line, "path");
                if (path != null) {
                    seen.add(path);
                }
            }
        } catch (Throwable ignored) {
            // 读不出来就按空处理；重复行比丢掉候选更可接受
        }
    }

    /**
     * 从 native 的 {@code attachguard.blocked} 行里取 {@code path="<绝对路径>"}。
     * 兼容不带引号的老格式（此时只接受不含空白的路径）。不是 blocked 行返回 {@code null}。
     */
    public static String extractBlockedPath(String line) {
        if (line == null || line.indexOf("event=attachguard.blocked") < 0) {
            return null;
        }
        int at = line.indexOf("path=\"");
        if (at >= 0) {
            int start = at + "path=\"".length();
            int end = line.indexOf('"', start);
            if (end <= start) {
                return null;
            }
            return normalizeAbsolute(line.substring(start, end));
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("(?:^|\\s)path=(\\S+)").matcher(line);
        if (matcher.find()) {
            return normalizeAbsolute(matcher.group(1));
        }
        return null;
    }

    /**
     * 规范化成 trust.jsonl / native 都能认的形态：绝对路径 + {@code /} 分隔。
     * 相对路径返回 {@code null}（候选行必须是"精确路径"）。
     */
    public static String normalizeAbsolute(String raw) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        String value = raw.trim();
        try {
            Path path = Path.of(value);
            if (!path.isAbsolute()) {
                return null;
            }
            String normalized = path.toAbsolutePath().normalize().toString().replace('\\', '/');
            // 与 native 的规范化路径同形（Windows 大小写不敏感；native 侧小写）。
            if (System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win")) {
                normalized = normalized.toLowerCase(Locale.ROOT);
            }
            return normalized;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    /**
     * 生成一行 trust.jsonl 候选（字段同名、单行、JSON 合法）。{@code note} 固定
     * {@code rejected by attachguard}，{@code addedBy} 固定 {@code attachguard}，便于审计。
     */
    public static String candidateJson(long epochMillis, String path, String sha256) {
        String normalized = normalizeAbsolute(path);
        if (normalized == null || sha256 == null || !sha256.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("bad candidate");
        }
        return "{\"ts\":" + quote(Instant.ofEpochMilli(epochMillis).toString())
                + ",\"path\":" + quote(normalized)
                + ",\"sha256\":" + quote(sha256.toLowerCase(Locale.ROOT))
                + ",\"note\":" + quote("rejected by attachguard")
                + ",\"addedBy\":" + quote("attachguard") + "}";
    }

    /** 追加一行候选（建目录、单行写入、失败返回 false）。 */
    public static boolean appendCandidate(Path rejected, long epochMillis, String path, String sha256) {
        try {
            Path parent = rejected.getParent();
            if (parent != null) {
                Files.createDirectories(parent);
            }
            String line = candidateJson(epochMillis, path, sha256) + "\n";
            Files.writeString(rejected, line, StandardCharsets.UTF_8,
                    StandardOpenOption.CREATE, StandardOpenOption.APPEND);
            return true;
        } catch (Throwable t) {
            AgentLog.warn("attachguard.candidate.write.fail path=" + path + " " + t);
            return false;
        }
    }

    private static String extractJsonString(String line, String field) {
        if (line == null) {
            return null;
        }
        java.util.regex.Matcher matcher = java.util.regex.Pattern
                .compile("\"" + field + "\"\\s*:\\s*\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(line);
        return matcher.find() ? matcher.group(1) : null;
    }

    private static String quote(String value) {
        StringBuilder out = new StringBuilder(value.length() + 2);
        out.append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> out.append(c);
            }
        }
        out.append('"');
        return out.toString();
    }
}
