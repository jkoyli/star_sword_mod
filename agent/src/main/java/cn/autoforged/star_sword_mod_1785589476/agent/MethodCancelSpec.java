package cn.autoforged.star_sword_mod_1785589476.agent;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 死亡页 / 长夜停摆加速器的 <b>spec 加载器</b>（复用 S3′ 的补丁语义，不另建注入接口）。
 *
 * <p>格式（UTF-8，一行一个目标，TAB 或分号分隔；{@code #} 开头为注释）：
 * <pre>
 * class=&lt;fqcn&gt;\tmethod=&lt;name&gt;\tdesc=&lt;descriptor&gt;\tsha256=&lt;整类字节 SHA-256&gt;\tmode=cancel
 * channel=&lt;ResourceLocation&gt;      # C2 客户端丢包用（agent 忽略）
 * packetId=&lt;varint&gt;               # C2 客户端丢包用（agent 忽略）
 * packetClass=&lt;fqcn&gt;             # C2 身份声明（agent 只回显，不参与匹配）
 * payloadPrefix=&lt;hex&gt;            # C2 线上判据（agent 只回显）
 * c2=on|off                      # C2 默认 off，必须显式打开
 * capture=on|off                 # 只抓包不丢包（验证 packetId 用）
 * </pre>
 *
 * <p><b>版本锁</b>：{@code sha256} 必填且必须是 64 位 hex；缺失/格式错/指纹不符都<b>不执行</b>。
 * 指纹是整类字节的 SHA-256（不是方法字节），与 {@link S3Baseline#sha256Hex(byte[])} 同一算法。
 *
 * <p>本类只解析，不碰任何游戏类；纯 JDK，可离线单测。
 */
public final class MethodCancelSpec {

    /** 一个"取消指定方法"目标。 */
    public record Entry(String className, String method, String desc, String sha256, String mode) {
    }

    /** 加载结果。{@code skipped} 每行都是可读原因，直接进日志。 */
    public record LoadResult(List<Entry> entries, List<String> skipped, String channel,
                             int packetId, String packetClass, String payloadPrefix, String reason) {
        public LoadResult {
            entries = List.copyOf(entries);
            skipped = List.copyOf(skipped);
        }

        public static LoadResult empty(String reason) {
            return new LoadResult(List.of(), List.of(), "", -1, "", "", reason);
        }

        public boolean enabled() {
            return !entries.isEmpty();
        }
    }

    private MethodCancelSpec() {
    }

    /** 从文件加载；文件不存在/为空返回 {@code empty}（加速器默认关）。 */
    public static LoadResult load(Path path) {
        if (path == null) {
            return LoadResult.empty("no-spec");
        }
        if (!Files.isRegularFile(path)) {
            return LoadResult.empty("spec-not-found");
        }
        try {
            return parse(Files.readString(path, StandardCharsets.UTF_8));
        } catch (Throwable t) {
            return LoadResult.empty("spec-read:" + t.getClass().getSimpleName());
        }
    }

    /** 解析 spec 文本（公开给离线测试）。 */
    public static LoadResult parse(String text) {
        List<Entry> entries = new ArrayList<>();
        List<String> skipped = new ArrayList<>();
        String channel = "";
        int packetId = -1;
        String packetClass = "";
        String payloadPrefix = "";
        if (text == null || text.isBlank()) {
            return LoadResult.empty("empty-spec");
        }
        int lineNo = 0;
        for (String rawLine : text.split("\\R")) {
            lineNo++;
            String line = rawLine.trim();
            if (line.isEmpty() || line.startsWith("#")) {
                continue;
            }
            Map<String, String> kv = parseLine(line);
            if (kv.containsKey("channel")) {
                channel = kv.getOrDefault("channel", "").trim();
                continue;
            }
            if (kv.containsKey("packetid")) {
                try {
                    packetId = Integer.parseInt(kv.get("packetid").trim());
                } catch (NumberFormatException e) {
                    skipped.add("line=" + lineNo + " reason=bad-packetId");
                }
                continue;
            }
            if (kv.containsKey("packetclass")) {
                packetClass = kv.getOrDefault("packetclass", "").trim();
                continue;
            }
            if (kv.containsKey("payloadprefix")) {
                payloadPrefix = kv.getOrDefault("payloadprefix", "").trim();
                continue;
            }
            if (kv.containsKey("c2") || kv.containsKey("capture")) {
                // C2 开关属于客户端；agent 不据此做任何注入，只在 ready 行回显，
                // 便于一次日志同时看到 C1 与 C2 的 spec 状态。
                continue;
            }
            if (!kv.containsKey("class")) {
                skipped.add("line=" + lineNo + " reason=no-class");
                continue;
            }
            Entry entry = toEntry(kv);
            if (entry == null) {
                skipped.add("line=" + lineNo + " reason=" + invalidReason(kv));
                continue;
            }
            entries.add(entry);
        }
        return new LoadResult(entries, skipped, channel, packetId, packetClass, payloadPrefix,
                entries.isEmpty() ? "no-entry" : "ok");
    }

    private static Entry toEntry(Map<String, String> kv) {
        String className = value(kv, "class");
        String method = value(kv, "method");
        String desc = value(kv, "desc");
        String sha = value(kv, "sha256").toLowerCase(Locale.ROOT);
        String mode = value(kv, "mode");
        if (className.isEmpty() || method.isEmpty() || desc.isEmpty()) {
            return null;
        }
        if (!isFullSha256(sha)) {
            return null;
        }
        if (!"cancel".equals(mode)) {
            return null;
        }
        return new Entry(className, method, desc, sha, mode);
    }

    private static String invalidReason(Map<String, String> kv) {
        if (value(kv, "class").isEmpty() || value(kv, "method").isEmpty()
                || value(kv, "desc").isEmpty()) {
            return "missing-target";
        }
        if (!isFullSha256(value(kv, "sha256").toLowerCase(Locale.ROOT))) {
            return "bad-sha256";
        }
        if (!"cancel".equals(value(kv, "mode"))) {
            return "unsupported-mode";
        }
        return "invalid";
    }

    private static String value(Map<String, String> kv, String key) {
        String v = kv.get(key);
        return v == null ? "" : v.trim();
    }

    /** 64 位小写 hex。 */
    public static boolean isFullSha256(String value) {
        if (value == null || value.length() != 64) {
            return false;
        }
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            if (!((c >= '0' && c <= '9') || (c >= 'a' && c <= 'f'))) {
                return false;
            }
        }
        return true;
    }

    private static Map<String, String> parseLine(String line) {
        Map<String, String> kv = new LinkedHashMap<>();
        // 只按 TAB 分隔：描述符里必然含 ';'（Ljava/lang/String;），按分号切会把 desc 切碎。
        for (String token : line.split("\\t")) {
            int eq = token.indexOf('=');
            if (eq <= 0) {
                continue;
            }
            String key = token.substring(0, eq).trim().toLowerCase(Locale.ROOT);
            String value = token.substring(eq + 1).trim();
            kv.put(key, value);
        }
        return kv;
    }
}
