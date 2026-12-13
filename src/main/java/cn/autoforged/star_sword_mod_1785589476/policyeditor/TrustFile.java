package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyJson;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * {@code config/star_sword/trust.jsonl} 的列表模型。
 *
 * <p>格式：一行一个扁平 JSON 对象（{@code path / sha256 / note / ...}），
 * {@code #} 与 {@code //} 开头是注释。编辑器只做“列表增删 + SHA-256 校验”，
 * 不做 TOFU，也不会自动信任任何 jar。
 *
 * <p>写回时只保留注释与合法条目；坏行不会写回（原文件在保存前保持不变）。
 * 保存后立即读回并比对合法条目数。
 */
public final class TrustFile {

    public static final class Entry {
        private final String raw;
        private final String path;
        private final String sha256;
        private final String note;
        private final boolean valid;
        private final String error;

        Entry(String raw, String path, String sha256, String note, boolean valid, String error) {
            this.raw = raw;
            this.path = path;
            this.sha256 = sha256;
            this.note = note;
            this.valid = valid;
            this.error = error;
        }

        public String raw() {
            return raw;
        }

        public String path() {
            return path;
        }

        public String sha256() {
            return sha256;
        }

        public String note() {
            return note;
        }

        public boolean valid() {
            return valid;
        }

        public String error() {
            return error;
        }

        @Override
        public String toString() {
            if (!valid) {
                return "（坏行）" + (error == null ? "" : error);
            }
            return path + "  " + shortSha(sha256) + (note == null || note.isBlank() ? "" : "  — " + note);
        }
    }

    private final Path file;
    private final List<String> comments = new ArrayList<>();
    private final List<Entry> entries = new ArrayList<>();
    private boolean dirty;

    private TrustFile(Path file) {
        this.file = file;
    }

    public static TrustFile read(Path file) {
        TrustFile trust = new TrustFile(file);
        if (file == null || !Files.isRegularFile(file)) {
            return trust;
        }
        try {
            for (String raw : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                String line = raw == null ? "" : raw.strip();
                if (line.isEmpty()) {
                    continue;
                }
                if (line.startsWith("#") || line.startsWith("//")) {
                    trust.comments.add(line);
                    continue;
                }
                trust.entries.add(parse(line));
            }
        } catch (IOException error) {
            trust.entries.add(new Entry("", "", "", "", false,
                    "cannot read: " + error.getMessage()));
        }
        return trust;
    }

    private static Entry parse(String line) {
        try {
            Map<String, Object> root = PolicyJson.parseObject(line);
            Object path = root.get("path");
            Object sha = root.get("sha256");
            Object note = root.get("note");
            String pathText = path == null ? "" : String.valueOf(path).trim();
            String shaText = sha == null ? "" : String.valueOf(sha).trim()
                    .toLowerCase(Locale.ROOT);
            String noteText = note == null ? "" : String.valueOf(note);
            if (pathText.isEmpty()) {
                return new Entry(line, pathText, shaText, noteText, false, "path 为空");
            }
            if (!PolicyDocument.isSha256(shaText)) {
                return new Entry(line, pathText, shaText, noteText, false, "sha256 不是 64 hex");
            }
            return new Entry(line, pathText, shaText, noteText, true, "");
        } catch (RuntimeException error) {
            return new Entry(line, "", "", "", false, "不是 JSON 对象: " + error.getMessage());
        }
    }

    public Path file() {
        return file;
    }

    public List<Entry> entries() {
        return List.copyOf(entries);
    }

    public List<Entry> validEntries() {
        List<Entry> out = new ArrayList<>();
        for (Entry entry : entries) {
            if (entry.valid) {
                out.add(entry);
            }
        }
        return out;
    }

    public int invalidCount() {
        int count = 0;
        for (Entry entry : entries) {
            if (!entry.valid) {
                count++;
            }
        }
        return count;
    }

    public boolean dirty() {
        return dirty;
    }

    /** 追加一条合法信任；path 非空、sha 必须 64 hex。 */
    public Entry add(String path, String sha256, String note) {
        String cleanPath = path == null ? "" : path.trim().replace('\\', '/');
        String cleanSha = sha256 == null ? "" : sha256.trim().toLowerCase(Locale.ROOT);
        if (cleanPath.isEmpty()) {
            throw new IllegalArgumentException("path 不能为空");
        }
        if (!PolicyDocument.isSha256(cleanSha)) {
            throw new IllegalArgumentException("sha256 必须是 64 位十六进制");
        }
        for (Entry entry : entries) {
            if (entry.valid && entry.sha256.equals(cleanSha) && entry.path.equals(cleanPath)) {
                throw new IllegalArgumentException("该 path+sha256 已在列表中");
            }
        }
        String raw = oneLine(cleanPath, cleanSha, note == null ? "" : note.trim());
        Entry entry = new Entry(raw, cleanPath, cleanSha, note == null ? "" : note.trim(), true, "");
        entries.add(entry);
        dirty = true;
        return entry;
    }

    public boolean remove(Entry entry) {
        boolean removed = entries.remove(entry);
        if (removed) {
            dirty = true;
        }
        return removed;
    }

    /** 合法行 + 注释的最终文本；坏行被丢弃。 */
    public String render() {
        StringBuilder out = new StringBuilder();
        for (String comment : comments) {
            out.append(comment).append('\n');
        }
        for (Entry entry : entries) {
            if (entry.valid) {
                out.append(entry.raw()).append('\n');
            }
        }
        return out.toString();
    }

    /** 原子保存并读回；返回写回后的对象。 */
    public TrustFile save() {
        try {
            PolicyFiles.writeAtomic(file, render());
        } catch (IOException error) {
            throw new IllegalStateException("无法写 " + file + ": " + error.getMessage(), error);
        }
        TrustFile readBack = read(file);
        if (readBack.validEntries().size() != validEntries().size()
                || readBack.invalidCount() != 0) {
            throw new IllegalStateException("trust.jsonl 读回校验失败: wrote "
                    + validEntries().size() + " valid, read "
                    + readBack.validEntries().size() + " valid / "
                    + readBack.invalidCount() + " invalid");
        }
        this.dirty = false;
        return readBack;
    }

    private static String oneLine(String path, String sha256, String note) {
        StringBuilder out = new StringBuilder();
        out.append("{\"path\":").append(quote(path))
                .append(",\"sha256\":").append(quote(sha256))
                .append(",\"note\":").append(quote(note))
                .append(",\"addedBy\":\"PolicyEditor\"")
                .append(",\"addedAt\":").append(quote(java.time.LocalDate.now().toString()))
                .append(",\"sig\":null}");
        return out.toString();
    }

    private static String quote(String value) {
        StringBuilder out = new StringBuilder("\"");
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                default -> {
                    if (c < 0x20) {
                        out.append(String.format("\\u%04x", (int) c));
                    } else {
                        out.append(c);
                    }
                }
            }
        }
        return out.append('"').toString();
    }

    public static String shortSha(String sha256) {
        if (sha256 == null) {
            return "";
        }
        return sha256.length() <= 12 ? sha256 : sha256.substring(0, 12) + "…";
    }
}
