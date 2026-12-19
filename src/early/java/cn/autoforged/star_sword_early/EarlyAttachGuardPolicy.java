package cn.autoforged.star_sword_early;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

/**
 * 纯 JDK 的 attachguard 有效值解析（早进场层专用）。
 *
 * <p>早进场 jar 只带 {@code src/early/java}，不能引用主 mod 的
 * {@code PolicyDocument/PolicyResolver/PolicyStore}。为了把 policy 的 attachguard 真正接线到
 * native 启动参数，这里按与主代码<b>同一套规则</b>解析实际生效的 {@code policy.json}：
 * <ul>
 *   <li>路径与 {@code PolicyStore.defaultPolicyFile()} 同序：
 *       {@code -Dstar_sword.policy.dir} &gt; 存在的 {@code <mods>/config/star_sword/policy.json}
 *       &gt; {@code <gameDir>/config/star_sword/policy.json}；</li>
 *   <li>{@code PolicyStore.load()} 的整文件校验（未知 mode/未知开关/非法档位/非法 target）
 *       只要失败，整份文件作废并回落默认 {@code block}——绝不把“policy 未加载/解析失败”当 off；</li>
 *   <li>{@code attachguard} 是独立基线，不参与 mode 映射：有效值 = 合法 override，否则默认 block。</li>
 * </ul>
 */
final class EarlyAttachGuardPolicy {

    static final String DEFAULT_VALUE = "block";
    private static final Pattern SHA256 = Pattern.compile("^[0-9a-f]{64}$");
    private static final Set<String> MODES = Set.of("coexist", "defend", "purge");

    /** 与 {@code PolicyCatalog.switches()} 对齐的 id → 合法档位（整文件校验需要）。 */
    private static final Map<String, Set<String>> ACCEPTED = buildAccepted();

    /** 解析结果：value 永远是 off/audit/log/block 之一；source=policy|default。 */
    record Effective(String value, String source, Path path, boolean fallback, String reason) {
    }

    private EarlyAttachGuardPolicy() {
    }

    private static Map<String, Set<String>> buildAccepted() {
        Map<String, Set<String>> map = new LinkedHashMap<>();
        map.put("policy.mode", MODES);
        map.put("attachguard", Set.of("off", "audit", "log", "block"));
        map.put("exitblock", Set.of("off", "log", "block"));
        map.put("pluginguard", Set.of("off", "report", "neutralize"));
        map.put("seatguard", Set.of("off", "readd-own", "strip-foreign"));
        map.put("selfguard", Set.of("off", "report", "restore"));
        map.put("deathtrap.counter", Set.of("off", "report", "hollow"));
        map.put("deathtrap.yield", Set.of("on", "off"));
        map.put("contractl2", Set.of("off", "dryrun", "block"));
        map.put("s3", Set.of("off", "dryrun", "audit", "enforce"));
        map.put("dispatch", Set.of("off", "on"));
        map.put("pluginguard.tier", Set.of("1", "2", "3"));
        map.put("learn", Set.of("off", "auto", "on"));
        map.put("deathtrap.closeall", Set.of("off", "on"));
        map.put("deathtrap.panic", Set.of("on", "off"));
        map.put("jvmtilock.mode", Set.of("off", "report", "silent", "error"));
        map.put("serviceGuard", Set.of("report", "enforce"));
        map.put("eventgate", Set.of("report", "enforce"));
        map.put("mixinguard", Set.of("report", "enforce"));
        map.put("injectguard", Set.of("report", "deny"));
        map.put("fieldguard", Set.of("report", "enforce"));
        map.put("libguard", Set.of("report", "deny"));
        map.put("threadguard", Set.of("off", "report", "interrupt"));
        map.put("daemon", Set.of("on", "off"));
        map.put("renderguard", Set.of("report", "enforce"));
        return Map.copyOf(map);
    }

    private static Path modsDir(Path gameDir) {
        try {
            String override = System.getProperty("star_sword.mods.dir");
            if (override != null && !override.isBlank()) {
                return Path.of(override.trim()).toAbsolutePath().normalize();
            }
        } catch (Throwable ignored) {
            // fall through to gameDir/mods
        }
        return gameDir.toAbsolutePath().normalize().resolve("mods");
    }

    /** 与主代码默认路径逻辑一致：显式 dir 覆盖 > mods/config 兼容 override > gameDir/config。 */
    static Path resolvePolicyFile(Path gameDir) {
        Path game = (gameDir == null ? Path.of(".") : gameDir).toAbsolutePath().normalize();
        try {
            String override = System.getProperty("star_sword.policy.dir");
            if (override != null && !override.isBlank()) {
                return Path.of(override.trim()).toAbsolutePath().normalize().resolve("policy.json");
            }
        } catch (Throwable ignored) {
            // fall through
        }
        Path modsPolicy = modsDir(game).resolve("config").resolve("star_sword")
                .resolve("policy.json").normalize();
        if (Files.isRegularFile(modsPolicy)) {
            return modsPolicy;
        }
        return game.resolve("config").resolve("star_sword").resolve("policy.json").normalize();
    }

    /** 读取实际生效策略的 attachguard；任何失败/缺失/损坏都回落 block。 */
    static Effective effectiveAttachguard(Path gameDir) {
        Path file = resolvePolicyFile(gameDir);
        try {
            if (!Files.isRegularFile(file)) {
                return new Effective(DEFAULT_VALUE, "default", file, true, "missing");
            }
            String text = Files.readString(file, StandardCharsets.UTF_8);
            String value = resolve(text);
            if (value == null) {
                return new Effective(DEFAULT_VALUE, "default", file, true, "invalid");
            }
            return new Effective(value, "policy", file, false, "");
        } catch (Throwable error) {
            return new Effective(DEFAULT_VALUE, "default", file, true,
                    "error:" + error.getClass().getSimpleName());
        }
    }

    /**
     * 解析并校验整份 policy.json；返回有效 attachguard（off/audit/log/block）。
     * 返回 null 表示整份文档按 {@code PolicyStore.load()} 会被判为 invalid。
     */
    static String resolve(String json) {
        try {
            return resolveDocument(json);
        } catch (RuntimeException invalid) {
            // 坏 JSON/结构错：与 PolicyStore.load() 一样整文件作废，由调用方回落 block。
            return null;
        }
    }

    private static String resolveDocument(String json) {
        Map<String, Object> root = MiniJson.parseObject(json);

        // ---- mode（normalized 会 trim + lowercase 后再校验）----
        Object rawMode = root.get("mode");
        String mode = rawMode == null ? "coexist"
                : String.valueOf(rawMode).trim().toLowerCase(Locale.ROOT);
        if (!MODES.contains(mode)) {
            return null;
        }

        // ---- override：未知 id → 整文件 invalid；值 normalized 后必须合法 ----
        Object rawOverride = root.get("override");
        Map<String, String> override = new LinkedHashMap<>();
        if (rawOverride instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                String id = String.valueOf(entry.getKey());
                if (!ACCEPTED.containsKey(id)) {
                    return null;
                }
                String value = entry.getValue() == null ? ""
                        : String.valueOf(entry.getValue()).trim().toLowerCase(Locale.ROOT);
                // 旧值兼容：PolicyStore.migrateLegacyValues 把 exitblock=scan 当作 log。
                if ("exitblock".equals(id) && "scan".equals(value)) {
                    value = "log";
                }
                if (!ACCEPTED.get(id).contains(value)) {
                    return null;
                }
                override.put(id, value);
            }
        } else if (rawOverride != null) {
            return null;
        }

        // ---- pluginguardTargets：必须是数组；空项被 normalized 丢弃；其余必须 64 hex ----
        Object rawTargets = root.get("pluginguardTargets");
        List<String> targets = new ArrayList<>();
        if (rawTargets instanceof List<?> list) {
            for (Object item : list) {
                String value = item == null ? "" : String.valueOf(item).trim().toLowerCase(Locale.ROOT);
                if (!value.isEmpty() && !targets.contains(value)) {
                    if (!SHA256.matcher(value).matches()) {
                        return null;
                    }
                    targets.add(value);
                }
            }
        } else if (rawTargets != null) {
            return null;
        }
        // purge 缺 targets 在 PolicyStore.load 中不阻塞（resolver 强制回落 coexist）。
        // attachguard 是独立基线，不读取 mode 映射；override 缺省即默认 block。
        String attachguard = override.get("attachguard");
        return attachguard == null ? DEFAULT_VALUE : attachguard;
    }

    /** 只支持策略文件需要的 JSON 子集；解析失败抛异常，由调用方回落 block。 */
    private static final class MiniJson {
        static final class JsonException extends RuntimeException {
            JsonException(String message) {
                super(message);
            }
        }

        private final String text;
        private int pos;

        private MiniJson(String text) {
            this.text = text;
        }

        static Map<String, Object> parseObject(String text) {
            if (text == null || text.isBlank()) {
                throw new JsonException("empty");
            }
            MiniJson parser = new MiniJson(text);
            Object value = parser.value();
            parser.skipWhitespace();
            if (parser.pos < text.length()) {
                throw new JsonException("trailing content at " + parser.pos);
            }
            if (!(value instanceof Map<?, ?> map)) {
                throw new JsonException("root is not object");
            }
            Map<String, Object> out = new LinkedHashMap<>();
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                out.put(String.valueOf(entry.getKey()), entry.getValue());
            }
            return out;
        }

        private boolean eof() {
            return pos >= text.length();
        }

        private void skipWhitespace() {
            while (pos < text.length()) {
                char c = text.charAt(pos);
                if (c == ' ' || c == '\t' || c == '\r' || c == '\n') {
                    pos++;
                } else {
                    break;
                }
            }
        }

        private Object value() {
            skipWhitespace();
            if (eof()) {
                throw new JsonException("unexpected end");
            }
            char c = text.charAt(pos);
            return switch (c) {
                case '{' -> object();
                case '[' -> array();
                case '"' -> string();
                case 't', 'f', 'n' -> literal();
                default -> number();
            };
        }

        private Map<String, Object> object() {
            expect('{');
            Map<String, Object> map = new LinkedHashMap<>();
            skipWhitespace();
            if (peek('}')) {
                pos++;
                return map;
            }
            while (true) {
                skipWhitespace();
                String key = string();
                skipWhitespace();
                expect(':');
                Object value = value();
                if (map.put(key, value) != null) {
                    throw new JsonException("duplicate key: " + key);
                }
                skipWhitespace();
                if (peek(',')) {
                    pos++;
                    continue;
                }
                expect('}');
                return map;
            }
        }

        private List<Object> array() {
            expect('[');
            List<Object> list = new ArrayList<>();
            skipWhitespace();
            if (peek(']')) {
                pos++;
                return list;
            }
            while (true) {
                list.add(value());
                skipWhitespace();
                if (peek(',')) {
                    pos++;
                    continue;
                }
                expect(']');
                return list;
            }
        }

        private String string() {
            expect('"');
            StringBuilder out = new StringBuilder();
            while (pos < text.length()) {
                char c = text.charAt(pos++);
                if (c == '"') {
                    return out.toString();
                }
                if (c != '\\') {
                    out.append(c);
                    continue;
                }
                if (eof()) {
                    throw new JsonException("bad escape");
                }
                char esc = text.charAt(pos++);
                switch (esc) {
                    case '"' -> out.append('"');
                    case '\\' -> out.append('\\');
                    case '/' -> out.append('/');
                    case 'b' -> out.append('\b');
                    case 'f' -> out.append('\f');
                    case 'n' -> out.append('\n');
                    case 'r' -> out.append('\r');
                    case 't' -> out.append('\t');
                    case 'u' -> {
                        if (pos + 4 > text.length()) {
                            throw new JsonException("bad unicode escape");
                        }
                        out.append((char) Integer.parseInt(text.substring(pos, pos + 4), 16));
                        pos += 4;
                    }
                    default -> throw new JsonException("bad escape: \\" + esc);
                }
            }
            throw new JsonException("unterminated string");
        }

        private Object literal() {
            if (text.startsWith("true", pos)) {
                pos += 4;
                return Boolean.TRUE;
            }
            if (text.startsWith("false", pos)) {
                pos += 5;
                return Boolean.FALSE;
            }
            if (text.startsWith("null", pos)) {
                pos += 4;
                return null;
            }
            throw new JsonException("bad literal at " + pos);
        }

        private Number number() {
            int start = pos;
            if (peek('-')) {
                pos++;
            }
            while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                pos++;
            }
            if (peek('.')) {
                pos++;
                while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                    pos++;
                }
            }
            if (peek('e') || peek('E')) {
                pos++;
                if (peek('+') || peek('-')) {
                    pos++;
                }
                while (pos < text.length() && Character.isDigit(text.charAt(pos))) {
                    pos++;
                }
            }
            if (start == pos) {
                throw new JsonException("bad value at " + pos);
            }
            String raw = text.substring(start, pos);
            try {
                if (raw.contains(".") || raw.contains("e") || raw.contains("E")) {
                    return Double.parseDouble(raw);
                }
                return Long.parseLong(raw);
            } catch (NumberFormatException error) {
                throw new JsonException("bad number: " + raw);
            }
        }

        private boolean peek(char expected) {
            return pos < text.length() && text.charAt(pos) == expected;
        }

        private void expect(char expected) {
            skipWhitespace();
            if (!peek(expected)) {
                throw new JsonException("expected '" + expected + "' at " + pos);
            }
            pos++;
        }
    }
}
