package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 诊断页的只读模型：文件存在性/mtime/摘要 + 进程与 premain 先手判定。
 *
 * <p>不写任何文件；进程扫描只用 {@link ProcessHandle}（JDK 9+），拿不到命令行时
 * 明确显示“未知”，不猜测。
 */
public final class Diagnostics {

    public record FileDigest(String label,
                             Path path,
                             boolean exists,
                             long size,
                             long modifiedMillis,
                             String modifiedAt,
                             int lines,
                             String sha12,
                             String note) {
        public String timeText() {
            return exists && modifiedMillis > 0 ? modifiedAt : "—";
        }

        public String sizeText() {
            return exists ? String.valueOf(size) : "—";
        }

        public String shaText() {
            return exists && sha12 != null && !sha12.isEmpty() ? sha12 : "—";
        }

        public String lineText() {
            return exists && lines >= 0 ? String.valueOf(lines) : "—";
        }
    }

    public record ProcessInfo(long pid,
                              String command,
                              boolean gameDirMatch,
                              boolean premainFirst,
                              String orderPremain,
                              String note) {
        @Override
        public String toString() {
            return "PID " + pid + " · " + orderPremain
                    + (gameDirMatch ? " · 游戏目录匹配" : " · 未匹配游戏目录")
                    + (note == null || note.isBlank() ? "" : " · " + note);
        }
    }

    private Diagnostics() {
    }

    /** 诊断页固定文件清单（路径相对游戏目录）。 */
    public static List<FileDigest> collect(Path gameDir) {
        Path dir = (gameDir == null ? Path.of(".") : gameDir).toAbsolutePath().normalize();
        Path config = dir.resolve(PolicyFiles.CONFIG_DIR);
        List<FileDigest> out = new ArrayList<>();
        out.add(digest("policy.json", config.resolve("policy.json")));
        out.add(digest("policy.state.tsv", config.resolve("policy.state.tsv")));
        out.add(digest("mechanic.state.tsv", config.resolve("mechanic.state.tsv")));
        out.add(digest("persist.tsv", config.resolve("persist.tsv")));
        out.add(digest("active.tsv", config.resolve("active.tsv")));
        out.add(digest("trust.jsonl", config.resolve("trust.jsonl")));
        out.add(digest("logs/star_sword_early.marker", dir.resolve("logs/star_sword_early.marker")));
        out.add(digest("logs/star_sword.heartbeat", dir.resolve("logs/star_sword.heartbeat")));
        out.add(digest("logs/star_sword_policy.log", dir.resolve("logs/star_sword_policy.log")));
        return out;
    }

    /** mods/ + run/mods 下的 jar 数（只读；不哈希）。 */
    public static int pluginJarCount(Path gameDir) {
        return ModsScanner.jarFiles(gameDir).size();
    }

    public static FileDigest digest(String label, Path path) {
        Path absolute = path == null ? null : path.toAbsolutePath().normalize();
        if (absolute == null || !Files.isRegularFile(absolute)) {
            return new FileDigest(label, absolute, false, -1L, -1L, "—", -1, "", "missing");
        }
        try {
            long size = Files.size(absolute);
            long modified = Files.getLastModifiedTime(absolute).toMillis();
            String sha12 = sha256Prefix(absolute);
            int lines = isText(absolute) ? countLines(absolute) : -1;
            return new FileDigest(label, absolute, true, size, modified,
                    Instant.ofEpochMilli(modified).toString(), lines, sha12, "ok");
        } catch (IOException | RuntimeException error) {
            return new FileDigest(label, absolute, true, -1L, -1L, "—", -1, "",
                    "无法摘要: " + error.getMessage());
        }
    }

    private static boolean isText(Path path) {
        String name = path.getFileName().toString().toLowerCase(Locale.ROOT);
        return name.endsWith(".json") || name.endsWith(".jsonl") || name.endsWith(".tsv")
                || name.endsWith(".txt") || name.endsWith(".log") || name.endsWith(".marker")
                || name.endsWith(".md");
    }

    private static int countLines(Path path) throws IOException {
        int lines = 0;
        try (InputStream in = Files.newInputStream(path)) {
            byte[] buffer = new byte[8192];
            int read;
            while ((read = in.read(buffer)) > 0) {
                for (int i = 0; i < read; i++) {
                    if (buffer[i] == '\n') {
                        lines++;
                    }
                }
            }
        }
        return lines;
    }

    private static String sha256Prefix(Path path) throws IOException {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            try (InputStream in = Files.newInputStream(path)) {
                byte[] buffer = new byte[8192];
                int read;
                while ((read = in.read(buffer)) > 0) {
                    digest.update(buffer, 0, read);
                }
            }
            byte[] hash = digest.digest();
            StringBuilder out = new StringBuilder();
            for (int i = 0; i < Math.min(6, hash.length); i++) {
                out.append(String.format("%02x", hash[i]));
            }
            return out.toString();
        } catch (java.security.NoSuchAlgorithmException error) {
            return "";
        }
    }

    /** 当前策略状态文件里的 order.premain / mode（不存在返回空表）。 */
    public static Map<String, String> stateValues(Path gameDir) {
        Path dir = (gameDir == null ? Path.of(".") : gameDir).toAbsolutePath().normalize();
        Path state = dir.resolve(PolicyFiles.CONFIG_DIR).resolve(PolicyFiles.STATE_FILE);
        Map<String, String> values = new LinkedHashMap<>();
        if (!Files.isRegularFile(state)) {
            return values;
        }
        try {
            for (String raw : Files.readAllLines(state, StandardCharsets.UTF_8)) {
                String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
                int tab = line.indexOf('\t');
                if (tab > 0) {
                    values.put(line.substring(0, tab), line.substring(tab + 1));
                }
            }
        } catch (IOException ignored) {
            // 诊断不是关键路径。
        }
        return values;
    }

    /** 扫描所有进程，返回命令行里出现游戏目录（或显式 -Duser.dir=<dir>）的 Java 进程。 */
    public static List<ProcessInfo> gameProcesses(Path gameDir) {
        Path dir = (gameDir == null ? Path.of(".") : gameDir).toAbsolutePath().normalize();
        String needle = dir.toString().replace('\\', '/').toLowerCase(Locale.ROOT);
        List<ProcessInfo> out = new ArrayList<>();
        try {
            ProcessHandle.allProcesses().forEach(process -> {
                ProcessHandle.Info info = process.info();
                String command = info.commandLine().orElse("");
                if (command.isBlank()) {
                    return;
                }
                String lower = command.replace('\\', '/').toLowerCase(Locale.ROOT);
                boolean java = lower.contains("java") || lower.contains("javaw");
                if (!java) {
                    return;
                }
                boolean match = lower.contains(needle);
                boolean premain = lower.contains("-agentpath")
                        || lower.contains("-dstar_sword.agent.entry=startup_agentpath");
                String note = info.command().orElse("");
                out.add(new ProcessInfo(process.pid(), command, match, premain,
                        premain ? "first" : "later", note));
            });
        } catch (RuntimeException ignored) {
            // 受限环境拿不到进程列表。
        }
        out.sort((left, right) -> Long.compare(left.pid(), right.pid()));
        return out;
    }

    /** 诊断页一段可复制文本。 */
    public static String render(Path gameDir) {
        Path dir = (gameDir == null ? Path.of(".") : gameDir).toAbsolutePath().normalize();
        StringBuilder out = new StringBuilder();
        out.append("游戏目录: ").append(dir).append('\n');
        out.append("生成时间: ").append(Instant.now()).append("\n\n");
        out.append("文件:\n");
        for (FileDigest item : collect(dir)) {
            out.append("  ").append(item.label())
                    .append("  exists=").append(item.exists())
                    .append("  mtime=").append(item.timeText())
                    .append("  size=").append(item.sizeText())
                    .append("  lines=").append(item.lineText())
                    .append("  sha12=").append(item.shaText());
            if (item.note() != null && !"ok".equals(item.note()) && !"missing".equals(item.note())) {
                out.append("  note=").append(item.note());
            }
            out.append('\n');
        }
        Map<String, String> state = stateValues(dir);
        out.append("\nstate: order.premain=").append(state.getOrDefault("order.premain", "—"))
                .append(" mode=").append(state.getOrDefault("mode", "—"))
                .append(" pluginsSeen=").append(state.getOrDefault("pluginsSeen", "—"))
                .append('\n');
        out.append("plugin jars: ").append(pluginJarCount(dir))
                .append("  (").append(ModsScanner.dirsText(dir)).append(")\n");
        out.append("\n进程:\n");
        List<ProcessInfo> processes = gameProcesses(dir);
        boolean any = false;
        for (ProcessInfo process : processes) {
            if (!process.gameDirMatch()) {
                continue;
            }
            any = true;
            out.append("  ").append(process).append('\n');
            out.append("    ").append(process.command()).append('\n');
        }
        if (!any) {
            out.append("  未发现匹配该游戏目录的 Java 进程（游戏可能未启动）。\n");
        }
        out.append("\n当前编辑器进程 PID=").append(ProcessHandle.current().pid())
                .append(" order.premain=")
                .append(premainFirstIn(ProcessHandle.current().info().commandLine().orElse(""))
                        ? "first" : "later")
                .append("（编辑器自身不是游戏进程，仅作对照）\n");
        return out.toString();
    }

    private static boolean premainFirstIn(String command) {
        String lower = command == null ? "" : command.toLowerCase(Locale.ROOT);
        return lower.contains("-agentpath")
                || lower.contains("-dstar_sword.agent.entry=startup_agentpath");
    }
}
