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
     * 字段级校验。返回空列表 = 可保存/可加载。
     * <p>这里只报“格式错”，不静默修正；运行时的强制回落由 {@link PolicyResolver} 记录。
     */
    public List<String> validate() {
        List<String> errors = new ArrayList<>();
        if (version <= 0) {
            errors.add("version must be positive");
        }
        if (!PolicyCatalog.isMode(mode)) {
            errors.add("unknown mode: " + mode);
        }
        for (Map.Entry<String, String> entry : override.entrySet()) {
            PolicySwitch item = PolicyCatalog.get(entry.getKey());
            if (item == null) {
                errors.add("unknown switch: " + entry.getKey());
            } else if (!item.accepts(entry.getValue())) {
                errors.add("bad value for " + entry.getKey() + ": " + entry.getValue());
            }
        }
        for (String target : pluginguardTargets) {
            if (target == null || !SHA256.matcher(target.trim()).matches()) {
                errors.add("pluginguardTargets entry is not 64 hex: " + target);
            }
        }
        if ("purge".equals(mode) && pluginguardTargets.isEmpty()) {
            errors.add("purge requires at least one pluginguardTargets SHA-256");
        }
        return errors;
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
