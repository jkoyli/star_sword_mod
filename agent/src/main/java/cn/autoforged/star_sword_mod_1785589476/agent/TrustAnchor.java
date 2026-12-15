package cn.autoforged.star_sword_mod_1785589476.agent;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.security.CodeSource;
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
 * 文件由运行者手工维护；本类只读、只校验，<b>绝不自动追加</b>（禁止 TOFU）。唯一例外是
 * {@link #loadDefaultWithSelf()}/{@link #withSelfArtifact(Path)} 合成的自身 E2/E1 条目：
 * 只存在于内存和 native trust cache，不写回 {@code trust.jsonl}。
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
    /** 是否可用于查询：运营者文件有效，或至少有一条运行时合成的自身条目。 */
    private final boolean valid;
    /** 运营者 trust.jsonl 本身是否解析成功（用于把“文件缺失/坏了”与“自身条目仍可用”分开报告）。 */
    private final boolean fileValid;
    private final String error;
    private final List<Entry> entries;
    /** 来自运营者 trust.jsonl 的条目数（不含仅运行时合成的自身条目）。 */
    private final int fileEntryCount;
    /** 仅由 CodeSource + 实际 SHA-256 在内存中合成的自身条目；不写入 trust.jsonl。 */
    private final List<Entry> selfEntries;
    /** 规范化绝对路径 → 该路径允许的 SHA-256 集合。 */
    private final Map<String, Set<String>> byPath;

    private TrustAnchor(Path file, Path root, boolean fileValid, boolean valid, String error,
                        List<Entry> entries, int fileEntryCount, List<Entry> selfEntries,
                        Map<String, Set<String>> byPath) {
        this.file = file;
        this.root = root;
        this.fileValid = fileValid;
        this.valid = valid;
        this.error = error;
        this.entries = Collections.unmodifiableList(new ArrayList<>(entries));
        this.fileEntryCount = Math.max(0, fileEntryCount);
        this.selfEntries = Collections.unmodifiableList(new ArrayList<>(selfEntries));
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

    /**
     * 默认加载，并额外把当前 agent/mod 自身的 CodeSource 合成进内存锚点。
     *
     * <p>运营者文件仍按原规则加载；自身条目只存在于内存（随后随 trust cache 交给 native），
     * <b>绝不写入 trust.jsonl</b>。因此文件缺失/坏行时自身仍在内存中可信，但
     * {@link #fileValid()} 仍为 false，调用方必须把真实原因和失败语义写进日志。
     */
    public static TrustAnchor loadDefaultWithSelf() {
        TrustAnchor base = loadDefault();
        Path self = selfArtifactPath();
        if (self == null) {
            return base;
        }
        return base.withSelfArtifact(self);
    }

    /**
     * 当前自身 jar 的 CodeSource 路径（仅当它确实是磁盘上的文件时返回）。
     *
     * <p>支持 {@code file:}/{@code jar:}/{@code union:} 形式；开发环境 CodeSource 是目录时返回 null，
     * 因为目录无法作为一个可哈希的 agent jar 传给 attachguard。
     */
    static Path selfArtifactPath() {
        try {
            CodeSource source = TrustAnchor.class.getProtectionDomain().getCodeSource();
            if (source == null || source.getLocation() == null) {
                return null;
            }
            String parsed = parseCodeSourceLocation(source.getLocation().toString());
            if (parsed == null || parsed.isBlank()) {
                return null;
            }
            Path path = Paths.get(parsed).toAbsolutePath().normalize();
            return Files.isRegularFile(path) ? path : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** 把 CodeSource 的 {@code union:}/{@code jar:}/{@code file:} 位置还原成本地路径。 */
    private static String parseCodeSourceLocation(String location) {
        if (location == null) {
            return null;
        }
        String s = location;
        if (s.startsWith("jar:")) {
            s = s.substring(4);
        } else if (s.startsWith("union:")) {
            s = s.substring(6);
        }
        int bang = s.indexOf("!/");
        if (bang >= 0) {
            s = s.substring(0, bang);
        }
        int hash = s.indexOf("%23");
        if (hash >= 0) {
            s = s.substring(0, hash);
        }
        try {
            s = java.net.URLDecoder.decode(s, StandardCharsets.UTF_8);
        } catch (Exception ignored) {
            // 解码失败按原串继续；后面仍会校验文件是否存在。
        }
        if (s.startsWith("file:")) {
            s = s.substring(5);
        }
        if (s.startsWith("/") && s.length() > 2 && s.charAt(2) == ':') {
            s = s.substring(1);
        }
        return s;
    }

    /**
     * 合成自身条目的唯一入口：只在内存中加入，不写运营者文件。
     *
     * <p>路径必须指向实际存在的普通文件，SHA-256 是当前磁盘字节的实际哈希；不存在/不可读的
     * 路径直接跳过。重复调用同一路径不会重复加条目；若运营者文件里已有相同路径+哈希，则只登记
     * “自身来源”，不再向 {@link #entries()} 复制一条。
     */
    public TrustAnchor withSelfArtifact(Path artifact) {
        if (artifact == null) {
            return this;
        }
        return withSelfArtifacts(List.of(artifact));
    }

    /** {@link #withSelfArtifact(Path)} 的多路径版本。 */
    public TrustAnchor withSelfArtifacts(List<Path> artifacts) {
        if (artifacts == null || artifacts.isEmpty()) {
            return this;
        }
        List<Entry> merged = new ArrayList<>(entries);
        List<Entry> addedSelf = new ArrayList<>(selfEntries);
        Map<String, Set<String>> mergedByPath = new LinkedHashMap<>();
        for (Map.Entry<String, Set<String>> existing : byPath.entrySet()) {
            mergedByPath.put(existing.getKey(), new LinkedHashSet<>(existing.getValue()));
        }
        boolean changed = false;
        for (Path artifact : artifacts) {
            try {
                if (artifact == null) {
                    continue;
                }
                Path absolute = artifact.toAbsolutePath().normalize();
                if (!Files.isRegularFile(absolute)) {
                    continue;
                }
                String sha = sha256(absolute);
                String key = pathKey(absolute.toString(), root);
                if (key == null || sha == null || sha.isBlank()) {
                    continue;
                }
                boolean alreadySelf = false;
                for (Entry entry : addedSelf) {
                    if (key.equals(pathKey(entry.path(), root))
                            && sha.equalsIgnoreCase(entry.sha256())) {
                        alreadySelf = true;
                        break;
                    }
                }
                if (!alreadySelf) {
                    addedSelf.add(new Entry(absolute.toString(), sha,
                            "auto self trust (E2/E1)", "star_sword", "", null));
                    changed = true;
                }
                boolean present = false;
                for (Entry entry : merged) {
                    if (key.equals(pathKey(entry.path(), root))
                            && sha.equalsIgnoreCase(entry.sha256())) {
                        present = true;
                        break;
                    }
                }
                if (!present) {
                    merged.add(new Entry(absolute.toString(), sha,
                            "auto self trust (E2/E1)", "star_sword", "", null));
                    changed = true;
                }
                mergedByPath.computeIfAbsent(key, ignored -> new LinkedHashSet<>()).add(sha);
            } catch (Throwable ignored) {
                // 单个自身路径失败不能拖垮运营者锚点；由调用方通过 selfEntries 数量/日志感知。
            }
        }
        if (!changed) {
            return this;
        }
        return new TrustAnchor(file, root, fileValid, valid || !addedSelf.isEmpty(), error,
                merged, fileEntryCount, addedSelf, mergedByPath);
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
        return new TrustAnchor(absoluteFile, normalizedRoot, true, true, "", entries,
                entries.size(), List.of(), byPath);
    }

    private static TrustAnchor invalid(Path file, Path root, String error) {
        return new TrustAnchor(file, root, false, false, error, List.of(), 0, List.of(),
                Map.of());
    }

    /** 文件路径（绝对）。 */
    public Path file() {
        return file;
    }

    /** 相对条目的根目录。 */
    public Path root() {
        return root;
    }

    /** 是否可用（运营者文件有效，或有运行时合成的自身条目）。 */
    public boolean valid() {
        return valid;
    }

    /** 运营者 trust.jsonl 本身是否有效；自身条目不会把这一位改成 true。 */
    public boolean fileValid() {
        return fileValid;
    }

    /** 运营者文件不可用原因；文件有效时为空串。 */
    public String error() {
        return error;
    }

    /** 运营者 trust.jsonl 提供的条目数（不含仅运行时合成的自身条目）。 */
    public int fileEntryCount() {
        return fileEntryCount;
    }

    /** 条目数（含自身条目；无效锚点为 0）。 */
    public int size() {
        return entries.size();
    }

    /** 只读条目视图（含自身条目）。 */
    public List<Entry> entries() {
        return entries;
    }

    /** 运行时合成的自身条目；只读，不写回 trust.jsonl。 */
    public List<Entry> selfEntries() {
        return selfEntries;
    }

    /** 自身条目数（供状态/日志区分“文件条目”和“自身信任”）。 */
    public int selfCount() {
        return selfEntries.size();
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
                + " fileValid=" + fileValid
                + " entries=" + entries.size()
                + " self=" + selfEntries.size()
                + (fileValid ? "" : " reason=" + error);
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
