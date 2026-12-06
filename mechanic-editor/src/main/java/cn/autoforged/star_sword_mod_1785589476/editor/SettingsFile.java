package cn.autoforged.star_sword_mod_1785589476.editor;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * 与 mod 之间的唯一契约：{@code config/star_sword_mod_1785589476_mechanics.json}。
 *
 * <p>格式与 mod 端 {@code ClientMechanicPresets} 完全一致：开关是 JSON 布尔，
 * 数值项（范围半径 / 投射物溅射）是 JSON 数字。
 * <pre>
 * {
 *   "values": {
 *     "anti_disarm": true,
 *     "attack_area_radius": 128,
 *     "attack_projectile_splash": 6
 *   }
 * }
 * </pre>
 *
 * <p>三个借鉴来的要点：
 * <ol>
 *   <li><b>路径三级解析</b>：{@code -Dstar_sword.mech.file} 覆盖 → 运行目录 {@code config/} →
 *       运行目录根。这样开发期（工程根）与发布期（游戏目录）用同一份代码；</li>
 *   <li><b>永不抛异常</b>：文件缺失/损坏一律按默认值处理，编辑器还能正常打开；</li>
 *   <li><b>只存文本文件</b>：不依赖 Gson/Jackson，避免给编辑器引入第三方依赖。</li>
 * </ol>
 */
final class SettingsFile {

    static final String FILE_NAME = "star_sword_mod_1785589476_mechanics.json";

    /** 与 mod 端一致的取值键：布尔或数字（整数/小数/负数）。 */
    private static final Pattern ENTRY =
            Pattern.compile("\"([A-Za-z0-9_]+)\"\\s*:\\s*(true|false|-?\\d+(?:\\.\\d+)?)");

    private SettingsFile() {
    }

    /** 解析出配置文件路径（可能尚不存在）。 */
    static Path resolve(Path root) {
        String override = System.getProperty("star_sword.mech.file");
        if (override != null && !override.isBlank()) {
            try {
                return Paths.get(override.trim()).toAbsolutePath().normalize();
            } catch (RuntimeException ignored) {
                // 覆盖路径非法就继续走默认规则。
            }
        }
        Path inConfig = root.resolve("config").resolve(FILE_NAME);
        if (Files.isRegularFile(inConfig)) {
            return inConfig;
        }
        Path atRoot = root.resolve(FILE_NAME);
        if (Files.isRegularFile(atRoot)) {
            return atRoot;
        }
        // 都不存在：默认写到游戏/工程目录的 config 下。
        return inConfig;
    }

    /**
     * 指定游戏目录（HMCL 版本隔离时就是 {@code versions/<实例名>}）下的配置文件路径。
     *
     * <p>这条与 mod 侧 {@code ClientMechanicPresets} 的默认解析完全对应：
     * 游戏读 {@code <gameDirectory>/config/star_sword_...json}，所以把文件写到实例目录的
     * {@code config/} 里，就**不需要**再注入 {@code -Dstar_sword.mech.file}。
     */
    static Path forGameDir(Path gameDir) {
        return gameDir.resolve("config").resolve(FILE_NAME);
    }

    /**
     * 读现有值；缺失、损坏、编码异常都返回默认值（Never throws）。
     *
     * <p>值类型：开关 {@link Boolean}，数值项 {@link Double}。
     */
    static Map<String, Object> load(Path file) {
        Map<String, Object> values = SettingsCatalog.defaults();
        if (file == null || !Files.isRegularFile(file)) {
            return values;
        }
        String text;
        try {
            byte[] bytes = Files.readAllBytes(file);
            text = new String(bytes, StandardCharsets.UTF_8);
            // 去掉 UTF-8 BOM（Gson 能容忍，这里自己解析就得先剥掉）。
            if (!text.isEmpty() && text.charAt(0) == '\uFEFF') {
                text = text.substring(1);
            }
        } catch (IOException e) {
            return values;
        }
        int valuesAt = text.indexOf("\"values\"");
        String span = valuesAt >= 0 ? text.substring(valuesAt) : text;
        Matcher matcher = ENTRY.matcher(span);
        while (matcher.find()) {
            String id = matcher.group(1);
            SettingsCatalog.Def def = SettingsCatalog.byId(id);
            if (def == null) {
                continue; // 未知键（旧版本/别的分支写的）直接忽略，不崩。
            }
            String raw = matcher.group(2);
            if (def.numeric) {
                try {
                    values.put(id, Double.parseDouble(raw));
                } catch (NumberFormatException ignored) {
                    // 数字项里写了布尔：保留默认值。
                }
            } else {
                values.put(id, Boolean.parseBoolean(raw));
            }
        }
        return values;
    }

    /**
     * 写回配置文件（先写临时文件再替换，避免写一半断电留下半个文件）。
     */
    static void save(Path file, Map<String, Object> values) throws IOException {
        Path parent = file.getParent();
        if (parent != null) {
            Files.createDirectories(parent);
        }
        StringBuilder sb = new StringBuilder(512);
        sb.append("{\n  \"values\": {\n");
        List<SettingsCatalog.Def> defs = SettingsCatalog.all();
        for (int i = 0; i < defs.size(); i++) {
            SettingsCatalog.Def def = defs.get(i);
            Object value = values.getOrDefault(def.id, def.defaultObject());
            sb.append("    \"").append(def.id).append("\": ").append(render(def, value));
            if (i < defs.size() - 1) {
                sb.append(',');
            }
            sb.append('\n');
        }
        sb.append("  }\n}\n");

        Path tmp = file.resolveSibling(file.getFileName() + ".tmp");
        Files.write(tmp, sb.toString().getBytes(StandardCharsets.UTF_8));
        try {
            Files.move(tmp, file, java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (IOException moveFailed) {
            Files.deleteIfExists(tmp);
            throw moveFailed;
        }
    }

    /** 数值项写成 JSON 数字（整数不带 .0），开关写成 true/false。 */
    private static String render(SettingsCatalog.Def def, Object value) {
        if (!def.numeric) {
            return String.valueOf(asBoolean(value, def.defaultValue));
        }
        double number = asDouble(value, def.numDefault);
        if (number == Math.rint(number) && Math.abs(number) < 1.0E9D) {
            return String.valueOf((long) number);
        }
        return String.valueOf(number);
    }

    /** 从磁盘读一份「上次保存的状态」用于展示；读不到就是默认值。 */
    static Map<String, Object> loadOrDefaults(Path file) {
        Map<String, Object> loaded = load(file);
        Map<String, Object> merged = new LinkedHashMap<>(SettingsCatalog.defaults());
        merged.putAll(loaded);
        return merged;
    }

    // ===================== 类型转换（统一在这里，避免各处 instanceof） =====================

    /** 取布尔；值为数字时非 0 即真。 */
    static boolean asBoolean(Object value, boolean fallback) {
        if (value instanceof Boolean b) {
            return b;
        }
        if (value instanceof Number n) {
            return n.doubleValue() != 0.0D;
        }
        return fallback;
    }

    /** 取数值；值为布尔时 true=1 / false=0。 */
    static double asDouble(Object value, double fallback) {
        if (value instanceof Number n) {
            return n.doubleValue();
        }
        if (value instanceof Boolean b) {
            return b ? 1.0D : 0.0D;
        }
        return fallback;
    }

    /** 两个值是否等价：开关比布尔，数值比到 1e-6，类型混用也能比。 */
    static boolean sameValue(Object a, Object b) {
        if (a == null || b == null) {
            return a == b;
        }
        boolean aNumber = a instanceof Number;
        boolean bNumber = b instanceof Number;
        if (aNumber && bNumber) {
            return Math.abs(((Number) a).doubleValue() - ((Number) b).doubleValue()) < 1.0E-6D;
        }
        if (a instanceof Boolean || b instanceof Boolean) {
            return asBoolean(a, false) == asBoolean(b, false) && aNumber == bNumber;
        }
        return a.equals(b);
    }
}
