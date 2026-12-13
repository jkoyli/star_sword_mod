package cn.autoforged.star_sword_mod_1785589476.policy;

import java.time.Instant;
import java.time.ZoneOffset;
import java.time.format.DateTimeFormatter;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * {@code config/star_sword/policy.json} 的内存模型。
 *
 * <p>格式（版本 1）：
 * <pre>{@code
 * {
 *   "version": 1,
 *   "mode": "coexist",
 *   "override": { "attachguard": "audit" },
 *   "pluginguardTargets": ["<64 hex sha256>", "..."],
 *   "updatedAt": "2026-12-14T01:00:00Z",
 *   "by": "PolicyEditor"
 * }
 * }</pre>
 *
 * <p>优先级：{@code override > mode 映射 > 代码默认}。坏文件由 {@link PolicyStore}
 * 回落 coexist；本类只负责“格式与字段合法性”。
 */
public final class PolicyDocument {

    public static final int CURRENT_VERSION = 1;
    private static final Pattern SHA256 = Pattern.compile("^[0-9a-fA-F]{64}$");
    private static final DateTimeFormatter ISO =
            DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ss'Z'").withZone(ZoneOffset.UTC);

    public int version = CURRENT_VERSION;
    public String mode = PolicyCatalog.DEFAULT_MODE;
    public final Map<String, String> override = new LinkedHashMap<>();
    public final List<String> pluginguardTargets = new ArrayList<>();
    public String updatedAt = now();
    public String by = "unknown";

    public static PolicyDocument defaults() {
        PolicyDocument document = new PolicyDocument();
        document.mode = PolicyCatalog.DEFAULT_MODE;
        document.updatedAt = now();
        document.by = "defaults";
        return document;
    }

    public static String now() {
        return ISO.format(Instant.now());
    }

    public PolicyDocument copy() {
        PolicyDocument copy = new PolicyDocument();
        copy.version = version;
        copy.mode = mode;
        copy.override.putAll(override);
        copy.pluginguardTargets.addAll(pluginguardTargets);
        copy.updatedAt = updatedAt;
        copy.by = by;
        return copy;
    }

    /** 解析坏文件抛异常；调用方负责回落。 */
    public static PolicyDocument fromJson(String json) {
        Map<String, Object> root = PolicyJson.parseObject(json);
        PolicyDocument document = new PolicyDocument();
        Object version = root.get("version");
        document.version = version instanceof Number n ? n.intValue() : CURRENT_VERSION;
        Object mode = root.get("mode");
        document.mode = mode == null ? PolicyCatalog.DEFAULT_MODE : String.valueOf(mode).trim();
        Object override = root.get("override");
        if (override instanceof Map<?, ?> map) {
            for (Map.Entry<?, ?> entry : map.entrySet()) {
                document.override.put(String.valueOf(entry.getKey()),
                        entry.getValue() == null ? "" : String.valueOf(entry.getValue()).trim());
            }
        } else if (override != null) {
            throw new PolicyJson.JsonException("override must be an object");
        }
        Object targets = root.get("pluginguardTargets");
        if (targets instanceof List<?> list) {
            for (Object item : list) {
                document.pluginguardTargets.add(item == null ? "" : String.valueOf(item).trim());
            }
        } else if (targets != null) {
            throw new PolicyJson.JsonException("pluginguardTargets must be an array");
        }
        Object updatedAt = root.get("updatedAt");
        if (updatedAt != null) {
            document.updatedAt = String.valueOf(updatedAt);
        }
        Object by = root.get("by");
        if (by != null) {
            document.by = String.valueOf(by);
        }
        return document;
    }

    public String toJson() {
        Map<String, Object> root = new LinkedHashMap<>();
        root.put("version", version);
        root.put("mode", mode);
        root.put("override", new LinkedHashMap<>(override));
        root.put("pluginguardTargets", new ArrayList<>(pluginguardTargets));
        root.put("updatedAt", updatedAt);
        root.put("by", by);
        return PolicyJson.write(root);
    }

    /**
     * 结构化校验错误：编辑器按 code 做中文映射，不再把英文原串直接展示给用户。
     *
     * <p>{@code params} 只放可展示的参数（id / value / version / index 等），
     * 不能放堆栈或运行时对象。
     */
    public record PolicyError(String code, Map<String, String> params) {
        public PolicyError {
            code = code == null ? "" : code;
            params = params == null ? Map.of() : Map.copyOf(params);
        }

        public String param(String key) {
            return params.getOrDefault(key, "");
        }

        public static PolicyError of(String code) {
            return new PolicyError(code, Map.of());
        }

        public static PolicyError of(String code, String key, String value) {
            return new PolicyError(code, Map.of(key, value == null ? "" : value));
        }
    }

    /**
     * 字段级校验（结构化）。返回空列表 = 可保存/可加载。
     *
     * <p>这里只报“格式错”，不静默修正；运行时的强制回落由 {@link PolicyResolver} 记录。
     * 中文文案与修复建议在编辑器侧映射（{@code PolicyEditorFrame}）。
     */
    public List<PolicyError> validateStructured() {
        List<PolicyError> errors = new ArrayList<>();
        if (version <= 0) {
            errors.add(new PolicyError("version_not_positive",
                    Map.of("version", String.valueOf(version))));
        }
        if (!PolicyCatalog.isMode(mode)) {
            errors.add(new PolicyError("unknown_mode", Map.of("mode", String.valueOf(mode))));
        }
        for (Map.Entry<String, String> entry : override.entrySet()) {
            PolicySwitch item = PolicyCatalog.get(entry.getKey());
            if (item == null) {
                errors.add(new PolicyError("unknown_switch",
                        Map.of("id", String.valueOf(entry.getKey()))));
            } else if (!item.accepts(entry.getValue())) {
                errors.add(new PolicyError("bad_value", Map.of(
                        "id", String.valueOf(entry.getKey()),
                        "value", entry.getValue() == null ? "" : entry.getValue())));
            }
        }
        for (int i = 0; i < pluginguardTargets.size(); i++) {
            String target = pluginguardTargets.get(i);
            if (target == null || !SHA256.matcher(target.trim()).matches()) {
                errors.add(new PolicyError("bad_target_sha", Map.of(
                        "index", String.valueOf(i + 1),
                        "value", target == null ? "" : target)));
            }
        }
        if ("purge".equals(mode) && pluginguardTargets.isEmpty()) {
            errors.add(new PolicyError("purge_requires_targets",
                    Map.of("targets", "0")));
        }
        return errors;
    }

    /**
     * 兼容旧调用方的字符串校验（PolicyStore/PolicyFiles 仍用它决定“是否坏文件”）。
     *
     * <p><b>新代码和编辑器必须用 {@link #validateStructured()}。</b>这里的英文串只用于
     * 内部异常/日志，不直接展示给用户；{@code purge requires at least one ...} 前缀
     * 是 PolicyStore 的兼容判据，不能改。
     */
    @Deprecated
    public List<String> validate() {
        List<String> legacy = new ArrayList<>();
        for (PolicyError error : validateStructured()) {
            legacy.add(legacyText(error));
        }
        return legacy;
    }

    private static String legacyText(PolicyError error) {
        return switch (error.code()) {
            case "version_not_positive" -> "version must be positive";
            case "unknown_mode" -> "unknown mode: " + error.param("mode");
            case "unknown_switch" -> "unknown switch: " + error.param("id");
            case "bad_value" -> "bad value for " + error.param("id") + ": " + error.param("value");
            case "bad_target_sha" -> "pluginguardTargets entry is not 64 hex: "
                    + error.param("value");
            case "purge_requires_targets" ->
                    "purge requires at least one pluginguardTargets SHA-256";
            default -> error.code();
        };
    }

    /** 规范化（去重/小写/排序）后在保存前调用。 */
    public PolicyDocument normalized() {
        PolicyDocument copy = copy();
        copy.mode = mode == null ? PolicyCatalog.DEFAULT_MODE
                : mode.trim().toLowerCase(Locale.ROOT);
        copy.version = version <= 0 ? CURRENT_VERSION : version;
        LinkedHashMap<String, String> sorted = new LinkedHashMap<>();
        for (String id : PolicyCatalog.ids()) {
            if (copy.override.containsKey(id)) {
                sorted.put(id, copy.override.get(id).trim().toLowerCase(Locale.ROOT));
            }
        }
        copy.override.clear();
        copy.override.putAll(sorted);
        List<String> targets = new ArrayList<>();
        for (String target : copy.pluginguardTargets) {
            String normalized = target == null ? "" : target.trim().toLowerCase(Locale.ROOT);
            if (!normalized.isEmpty() && !targets.contains(normalized)) {
                targets.add(normalized);
            }
        }
        copy.pluginguardTargets.clear();
        copy.pluginguardTargets.addAll(targets);
        if (copy.updatedAt == null || copy.updatedAt.isBlank()) {
            copy.updatedAt = now();
        }
        return copy;
    }

    public static boolean isSha256(String value) {
        return value != null && SHA256.matcher(value.trim()).matches();
    }

    /** 与运行时 200ms 热加载一致的比较键（忽略 updatedAt/by 之外的展示字段）。 */
    public String contentKey() {
        return mode + "|" + override + "|" + pluginguardTargets;
    }
}
