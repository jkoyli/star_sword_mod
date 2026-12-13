package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * ⓪ 的运营信任锚点：{@code config/star_sword/trust.jsonl}。
 *
 * <p><b>它是运营信任锚点，不是密码学边界</b>（与设计文档 §6.1 对 {@code sskey} 的定位一致）。
 * 文件由运行者手工维护；本类只读、只校验，<b>绝不自动追加</b>（禁止 TOFU）。
 * 签名字段 {@code sig} 是预留的可插拔扩展位：本版只解析/保留，不验证、不改变判定。
 *
 * <p>每行一个扁平 JSON 对象：
 * <pre>
 * {"path":"mods/x.jar","sha256":"64 hex","note":"...","addedBy":"...","addedAt":"...","sig":null}
 * </pre>
 * 路径相对"游戏/服务端工作目录"解析；也接受绝对路径。SHA-256 必须 64 个十六进制字符。
 *
 * <h2>失败语义（非常重要）</h2>
 * <ul>
 *   <li>文件缺失、读失败、任意一行坏格式 → <b>整个锚点无效</b>，所有查询返回
 *       {@link Match#UNKNOWN}；<b>绝不部分信任</b>。</li>
 *   <li>路径在文件里、但磁盘上 SHA-256 不同 → {@link Match#CHANGED}，同样不信任。</li>
 *   <li>路径不在文件里、文件缺失 → {@link Match#UNKNOWN}。第一次运行因此是 unknown，
 *       默认 observe，而不是自动信任。</li>
 *   <li>只有空行和 {@code #}/{@code //} 注释是合法的空模板；模板本身不含任何真实条目。</li>
 * </ul>
 */
public final class TrustAnchor {

    /** 系统属性：信任锚点文件路径（绝对或相对工作目录）。 */
    public static final String PROP_FILE = "star_sword.trust.file";

    /** 系统属性：相对路径的根目录（默认 JVM 工作目录）。 */
    public static final String PROP_ROOT = "star_sword.home";

    /** 默认位置（相对工作目录）。 */
    public static final String DEFAULT_FILE = "config/star_sword/trust.jsonl";

    /** 判定结果。 */
    public enum Match {
        /** 路径 + SHA-256 都命中。 */
        TRUSTED,
        /** 路径命中但 SHA-256 不同：文件被替换/改过。 */
        CHANGED,
        /** 文件里没有这个路径（或锚点不可用）。 */
        UNKNOWN
    }

    /** 一条 allowlist 记录。{@code sig} 只保留，不验证。 */
    public record Entry(String path,
                        String sha256,
                        String note,
                        String addedBy,
                        String addedAt,
                        String sig) {
        public Entry {
            note = note == null ? "" : note;
            addedBy = addedBy == null ? "" : addedBy;
            addedAt = addedAt == null ? "" : addedAt;
        }
    }

    /** 一次查询的完整结果（状态行/日志用）。 */
    public record Lookup(Match match, Entry entry, String actualSha256, String reason) {
        public boolean trusted() {
            return match == Match.TRUSTED;
        }
    }

    private final Path file;
    private final Path root;
    private final boolean valid;
    private final String error;
    private final List<Entry> entries;
    /** 规范化绝对路径 → 该路径允许的 SHA-256 集合。 */
    private final Map<String, Set<String>> byPath;

    private TrustAnchor(Path file, Path root, boolean valid, String error,
                        List<Entry> entries, Map<String, Set<String>> byPath) {
        this.file = file;
        this.root = root;
        this.valid = valid;
        this.error = error;
        this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
        this.byPath = byPath;
    }

    /** 按系统属性/默认位置加载。任何异常都落成"无效锚点"，不抛出。 */
    public static TrustAnchor loadDefault() {
        try {
            String rootRaw = System.getProperty(PROP_ROOT);
            Path root = (rootRaw == null || rootRaw.isBlank())
                    ? Paths.get("").toAbsolutePath()
                    : Paths.get(rootRaw.trim()).toAbsolutePath();
            String raw = System.getProperty(PROP_FILE);
            Path file = (raw == null || raw.isBlank())
                    ? Paths.get(DEFAULT_FILE)
                    : Paths.get(raw.trim());
            if (!file.isAbsolute()) {
                file = root.resolve(file);
            }
            return load(file, root);
        } catch (Throwable t) {
            return invalid(Paths.get(DEFAULT_FILE), Paths.get("").toAbsolutePath(),
                    "load-error:" + t.getClass().getSimpleName());
        }
    }

    /** 从指定文件加载；{@code root} 用于解析条目里的相对路径。 */
    public static TrustAnchor load(Path file, Path root) {
        Path normalizedRoot = (root == null ? Paths.get("").toAbsolutePath() : root)
                .toAbsolutePath().normalize();
        if (file == null) {
            return invalid(normalizedRoot.resolve(DEFAULT_FILE), normalizedRoot, "file-null");
        }
        Path absoluteFile = file.isAbsolute() ? file : normalizedRoot.resolve(file);
        absoluteFile = absoluteFile.toAbsolutePath().normalize();
        if (!Files.isRegularFile(absoluteFile)) {
            return invalid(absoluteFile, normalizedRoot, "file-missing");
        }
        List<String> lines;
        try {
            lines = Files.readAllLines(absoluteFile, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException t) {
            return invalid(absoluteFile, normalizedRoot,
                    "read-error:" + t.getClass().getSimpleName());
        }

        List<Entry> entries = new ArrayList<>();
        Map<String, Set<String>> byPath = new LinkedHashMap<>();
        for (int i = 0; i < lines.size(); i++) {
            String line = lines.get(i).trim();
            if (i == 0 && line.startsWith("\uFEFF")) {
                line = line.substring(1).trim();
            }
            if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) {
                continue;
            }
            try {
                Entry entry = parseLine(line);
                entries.add(entry);
                String key = pathKey(entry.path(), normalizedRoot);
                if (key == null) {
                    throw new IllegalArgumentException("bad path");
                }
                byPath.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(entry.sha256());
            } catch (RuntimeException bad) {
                // 任意一行坏格式 = 整份锚点不可用。不要"跳过坏行、信任好行"。
                return invalid(absoluteFile, normalizedRoot,
                        "line-" + (i + 1) + ":" + bad.getMessage());
            }
        }
        return new TrustAnchor(absoluteFile, normalizedRoot, true, "", entries, byPath);
    }

    private static TrustAnchor invalid(Path file, Path root, String error) {
        return new TrustAnchor(file, root, false, error, List.of(), Map.of());
    }

    /** 文件路径（绝对）。 */
    public Path file() {
        return file;
    }

    /** 相对条目的根目录。 */
    public Path root() {
        return root;
    }

    /** 是否可用（文件存在、格式合法）。 */
    public boolean valid() {
        return valid;
    }

    /** 不可用原因；可用时为空串。 */
    public String error() {
        return error;
    }

    /** 条目数（无效锚点为 0）。 */
    public int size() {
        return entries.size();
    }

    /** 只读条目视图。 */
    public List<Entry> entries() {
        return entries;
    }

    /** 按路径查询磁盘文件并校验 SHA-256。 */
    public Lookup lookup(Path artifact) {
        if (!valid) {
            return new Lookup(Match.UNKNOWN, null, null, "anchor-" + error);
        }
        if (artifact == null) {
            return new Lookup(Match.UNKNOWN, null, null, "path-null");
        }
        Path absolute = artifact.isAbsolute() ? artifact : root.resolve(artifact);
        absolute = absolute.toAbsolutePath().normalize();
        String key = pathKey(absolute.toString(), root);
        Set<String> expected = key == null ? null : byPath.get(key);
        if (expected == null || expected.isEmpty()) {
            return new Lookup(Match.UNKNOWN, null, null, "path-not-listed");
        }
        if (!Files.isRegularFile(absolute)) {
            return new Lookup(Match.UNKNOWN, first(expected), null, "file-missing");
        }
        String actual;
        try {
            actual = sha256(absolute);
        } catch (Throwable t) {
            return new Lookup(Match.UNKNOWN, first(expected), null,
                    "hash-error:" + t.getClass().getSimpleName());
        }
        if (expected.contains(actual)) {
            Entry entry = entryFor(key, actual);
            return new Lookup(Match.TRUSTED, entry, actual, "ok");
        }
        return new Lookup(Match.CHANGED, first(expected), actual, "sha256-mismatch");
    }

    /** 便捷：是否 TRUSTED。 */
    public boolean isTrusted(Path artifact) {
        return lookup(artifact).match() == Match.TRUSTED;
    }

    /** 用于已经算过 SHA-256 的调用方（例如归属快照），不重复读盘。 */
    public Lookup lookupWithHash(Path artifact, String actualSha256) {
        if (!valid) {
            return new Lookup(Match.UNKNOWN, null, actualSha256, "anchor-" + error);
        }
        if (artifact == null || actualSha256 == null) {
            return new Lookup(Match.UNKNOWN, null, actualSha256, "path-or-hash-null");
        }
        Path absolute = artifact.isAbsolute() ? artifact : root.resolve(artifact);
        String key = pathKey(absolute.toAbsolutePath().normalize().toString(), root);
        Set<String> expected = key == null ? null : byPath.get(key);
        if (expected == null || expected.isEmpty()) {
            return new Lookup(Match.UNKNOWN, null, actualSha256, "path-not-listed");
        }
        if (expected.contains(actualSha256.toLowerCase(Locale.ROOT))) {
            return new Lookup(Match.TRUSTED, entryFor(key, actualSha256), actualSha256, "ok");
        }
        return new Lookup(Match.CHANGED, first(expected), actualSha256, "sha256-mismatch");
    }

    private Entry entryFor(String key, String sha256) {
        for (Entry entry : entries) {
            if (sha256.equals(entry.sha256())
                    && key.equals(pathKey(entry.path(), root))) {
                return entry;
            }
        }
        return null;
    }

    private static Entry first(Set<String> values) {
        if (values == null || values.isEmpty()) {
            return null;
        }
        String hash = values.iterator().next();
        return new Entry("", hash, "", "", "", null);
    }

    /** 状态行（ASCII 友好）。 */
    public String describe() {
        return "trust.anchor file=" + file
                + " valid=" + valid
                + " entries=" + entries.size()
                + (valid ? "" : " reason=" + error);
    }

    // ---------------------------------------------------------------- parsing

    private static Entry parseLine(String line) {
        Object parsed = new JsonReader(line).readObject();
        if (!(parsed instanceof Map<?, ?> map)) {
            throw new IllegalArgumentException("not-object");
        }
        Object pathValue = map.get("path");
        Object shaValue = map.get("sha256");
        if (!(pathValue instanceof String path) || path.isBlank()) {
            throw new IllegalArgumentException("path-missing");
        }
        if (!(shaValue instanceof String sha) || !sha.matches("[0-9a-fA-F]{64}")) {
            throw new IllegalArgumentException("sha256-invalid");
        }
        String sig = stringOrNull(map.get("sig"), "sig");
        return new Entry(path.trim(), sha.toLowerCase(Locale.ROOT),
                stringOrNull(map.get("note"), "note"),
                stringOrNull(map.get("addedBy"), "addedBy"),
                stringOrNull(map.get("addedAt"), "addedAt"),
                sig);
    }

    private static String stringOrNull(Object value, String field) {
        if (value == null) {
            return null;
        }
        if (value instanceof String text) {
            return text;
        }
        throw new IllegalArgumentException(field + "-not-string");
    }

    /**
     * 规范化路径键：绝对、{@code /} 分隔、Windows 下不区分大小写。
     * 只做相等比较，不做前缀/包含匹配。
     */
    static String pathKey(String raw, Path root) {
        if (raw == null || raw.isBlank() || raw.indexOf('\0') >= 0) {
            return null;
        }
        try {
            Path path = Paths.get(raw);
            if (!path.isAbsolute()) {
                path = (root == null ? Paths.get("") : root).resolve(path);
            }
            String normalized = path.toAbsolutePath().normalize().toString().replace('\\', '/');
            if (normalized.isEmpty()) {
                return null;
            }
            return isWindows() ? normalized.toLowerCase(Locale.ROOT) : normalized;
        } catch (RuntimeException invalid) {
            return null;
        }
    }

    private static boolean isWindows() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("win");
    }

    /** SHA-256（小写 hex）。 */
    public static String sha256(Path file) throws IOException {
        MessageDigest digest;
        try {
            digest = MessageDigest.getInstance("SHA-256");
        } catch (Exception impossible) {
            throw new IOException("SHA-256 unavailable", impossible);
        }
        byte[] buffer = new byte[64 * 1024];
        try (var in = Files.newInputStream(file)) {
            int read;
            while ((read = in.read(buffer)) >= 0) {
                if (read > 0) {
                    digest.update(buffer, 0, read);
                }
            }
        }
        StringBuilder out = new StringBuilder(64);
        for (byte b : digest.digest()) {
            out.append(Character.forDigit((b >>> 4) & 0xf, 16));
            out.append(Character.forDigit(b & 0xf, 16));
        }
        return out.toString();
    }

    /** 极简严格 JSON 对象读取器：只接受本文件用到的扁平对象/字符串/null/数字/布尔。 */
    private static final class JsonReader {
        private final String text;
        private int pos;

        JsonReader(String text) {
            this.text = text;
        }

        Object readObject() {
            skipWs();
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWs();
            if (peek() == '}') {
                pos++;
                finish();
                return map;
            }
            while (true) {
                skipWs();
                String key = readString();
                skipWs();
                expect(':');
                skipWs();
                Object value = readValue();
                map.put(key, value);
                skipWs();
                char c = next();
                if (c == '}') {
                    finish();
                    return map;
                }
                if (c != ',') {
                    throw new IllegalArgumentException("expected-comma");
                }
            }
        }

        private Object readValue() {
            char c = peek();
            if (c == '"') {
                return readString();
            }
            if (c == 'n') {
                literal("null");
                return null;
            }
            if (c == 't') {
                literal("true");
                return Boolean.TRUE;
            }
            if (c == 'f') {
                literal("false");
                return Boolean.FALSE;
            }
            if (c == '-' || (c >= '0' && c <= '9')) {
                int start = pos;
                while (pos < text.length()
                        && "-+.eE0123456789".indexOf(text.charAt(pos)) >= 0) {
                    pos++;
                }
                try {
                    return Double.parseDouble(text.substring(start, pos));
                } catch (NumberFormatException bad) {
                    throw new IllegalArgumentException("bad-number");
                }
            }
            throw new IllegalArgumentException("bad-value");
        }

        private String readString() {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (true) {
                char c = next();
                if (c == '"') {
                    return out.toString();
                }
                if (c == '\\') {
                    char esc = next();
                    switch (esc) {
                        case '"', '\\', '/' -> out.append(esc);
                        case 'b' -> out.append('\b');
                        case 'f' -> out.append('\f');
                        case 'n' -> out.append('\n');
                        case 'r' -> out.append('\r');
                        case 't' -> out.append('\t');
                        case 'u' -> {
                            if (pos + 4 > text.length()) {
                                throw new IllegalArgumentException("bad-unicode");
                            }
                            try {
                                out.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                            } catch (NumberFormatException bad) {
                                throw new IllegalArgumentException("bad-unicode");
                            }
                            pos += 4;
                        }
                        default -> throw new IllegalArgumentException("bad-escape");
                    }
                } else if (c < 0x20) {
                    throw new IllegalArgumentException("control-char");
                } else {
                    out.append(c);
                }
            }
        }

        private void literal(String word) {
            if (!text.startsWith(word, pos)) {
                throw new IllegalArgumentException("bad-literal");
            }
            pos += word.length();
        }

        private void finish() {
            skipWs();
            if (pos != text.length()) {
                throw new IllegalArgumentException("trailing-garbage");
            }
        }

        private void skipWs() {
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    return;
                }
            }
        }

        private char peek() {
            if (pos >= text.length()) {
                return '\0';
            }
            return text.charAt(pos);
        }

        private char next() {
            if (pos >= text.length()) {
                throw new IllegalArgumentException("unexpected-eof");
            }
            return text.charAt(pos++);
        }

        private void expect(char wanted) {
            if (next() != wanted) {
                throw new IllegalArgumentException("expected-" + wanted);
            }
        }
    }
}
