package cn.autoforged.star_sword_mod_1785589476.agent;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Agent 侧 {@code policy.state.tsv} 只读视图（纯 JDK，200ms 懒刷新）。
 *
 * <p>为什么 agent 不直接引用 mod 的 {@code PolicyRuntime}：agent jar 由系统类加载器加载，
 * 与 ModLauncher 的 GAME 层不共享类。agent 需要与执行层使用同一份策略值，因此直接读
 * Java 侧原子写出的 TSV。
 *
 * <p>路径解析与 {@code PolicyStore} 同序：{@code -Dstar_sword.policy.dir} →
 * {@code sun.java.command} 里的 {@code --gameDir} → {@code -Dforge.gameDir} → {@code user.dir}。
 */
public final class PolicyStateView {

    public static final String DIR_PROPERTY = "star_sword.policy.dir";
    public static final String STATE_FILE = "policy.state.tsv";
    public static final String DEFAULT_DIR = "config/star_sword";
    private static final long REFRESH_MS = 200L;

    private static volatile Map<String, String> cached = Map.of();
    private static volatile long lastRead;
    private static volatile Path lastFile;

    private PolicyStateView() {
    }

    /** 当前策略状态文件（按统一路径解析）。 */
    public static Path stateFile() {
        return resolveConfigDir().resolve(STATE_FILE);
    }

    /** 解析配置目录；不创建文件。 */
    public static Path resolveConfigDir() {
        String override = System.getProperty(DIR_PROPERTY);
        if (override != null && !override.isBlank()) {
            try {
                return Paths.get(override.trim()).toAbsolutePath().normalize();
            } catch (RuntimeException ignored) {
                // 覆盖值非法时继续回退。
            }
        }
        Path gameDir = resolveGameDir();
        return gameDir.resolve(DEFAULT_DIR).normalize();
    }

    /** 解析游戏目录；用于与启动参数/编辑器保持同一路径。 */
    public static Path resolveGameDir() {
        try {
            String command = System.getProperty("sun.java.command", "");
            String fromCommand = gameDirFromCommand(command);
            if (fromCommand != null && !fromCommand.isBlank()) {
                return Paths.get(fromCommand.trim()).toAbsolutePath().normalize();
            }
        } catch (Throwable ignored) {
            // 继续回退。
        }
        String forge = System.getProperty("forge.gameDir");
        if (forge != null && !forge.isBlank()) {
            try {
                return Paths.get(forge.trim()).toAbsolutePath().normalize();
            } catch (RuntimeException ignored) {
                // 回退 user.dir。
            }
        }
        return Paths.get(System.getProperty("user.dir", ".")).toAbsolutePath().normalize();
    }

    /** 从 {@code sun.java.command} 中提取 {@code --gameDir}（支持空格/引号）。 */
    public static String gameDirFromCommand(String command) {
        if (command == null || command.isBlank()) {
            return null;
        }
        List<String> tokens = tokenize(command);
        for (int i = 0; i < tokens.size(); i++) {
            String token = tokens.get(i);
            if ("--gameDir".equals(token) || "--gamedir".equalsIgnoreCase(token)) {
                return i + 1 < tokens.size() ? tokens.get(i + 1) : null;
            }
            if (token.regionMatches(true, 0, "--gameDir=", 0, "--gameDir=".length())) {
                return token.substring("--gameDir=".length());
            }
        }
        return null;
    }

    private static List<String> tokenize(String command) {
        List<String> out = new ArrayList<>();
        StringBuilder current = new StringBuilder();
        boolean quoted = false;
        char quote = 0;
        for (int i = 0; i < command.length(); i++) {
            char c = command.charAt(i);
            if (quoted) {
                if (c == quote) {
                    quoted = false;
                } else {
                    current.append(c);
                }
            } else if (c == '"' || c == '\'') {
                quoted = true;
                quote = c;
            } else if (Character.isWhitespace(c)) {
                if (current.length() > 0) {
                    out.add(current.toString());
                    current.setLength(0);
                }
            } else {
                current.append(c);
            }
        }
        if (current.length() > 0) {
            out.add(current.toString());
        }
        return out;
    }

    /** 读取当前值；策略文件不存在/坏行返回 null（调用方回退到 -D/默认）。 */
    public static String value(String id) {
        if (id == null || id.isBlank()) {
            return null;
        }
        refreshIfStale();
        String value = cached.get(id);
        return value == null || value.isBlank() ? null : value;
    }

    /** 当前快照副本（诊断/测试）。 */
    public static Map<String, String> snapshot() {
        refreshIfStale();
        return Map.copyOf(cached);
    }

    /** 立即强制重读（测试/热更新验证）。 */
    public static Map<String, String> reloadNow() {
        lastRead = 0L;
        refreshIfStale();
        return Map.copyOf(cached);
    }

    private static void refreshIfStale() {
        long now = System.currentTimeMillis();
        if (lastFile != null && now - lastRead < REFRESH_MS) {
            return;
        }
        synchronized (PolicyStateView.class) {
            now = System.currentTimeMillis();
            if (lastFile != null && now - lastRead < REFRESH_MS) {
                return;
            }
            Path file = stateFile();
            Map<String, String> parsed = new LinkedHashMap<>();
            try {
                if (Files.isRegularFile(file)) {
                    for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                        String line = raw.endsWith("\r") ? raw.substring(0, raw.length() - 1) : raw;
                        if (line.isBlank() || line.startsWith("#")) {
                            continue;
                        }
                        int tab = line.indexOf('\t');
                        if (tab > 0) {
                            parsed.put(line.substring(0, tab), line.substring(tab + 1));
                        }
                    }
                }
            } catch (Throwable ignored) {
                parsed.clear();
            }
            cached = Map.copyOf(parsed);
            lastFile = file;
            lastRead = now;
        }
    }

    /** 规范化显示（日志用）。 */
    public static String describe() {
        Path file = stateFile();
        return "path=" + file.toAbsolutePath().normalize()
                + " exists=" + (Files.isRegularFile(file) ? 1 : 0)
                + " values=" + snapshot().size();
    }

    static String lower(String raw) {
        return raw == null ? "" : raw.trim().toLowerCase(Locale.ROOT);
    }
}
