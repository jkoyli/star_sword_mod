package cn.autoforged.star_sword_mod_1785589476.policy;

import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * 一个“带档位的拦截开关”的静态声明。
 *
 * <p><b>唯一映射源</b>：{@link PolicyCatalog} 里列出的 {@code PolicySwitch} 同时驱动
 * Java 策略编辑器、运行时解析、native 下发（经 {@code policy.state.tsv}）和文档表格。
 * 任何地方都不得再硬编码第二份 id/档位/默认值。
 *
 * <p>纯 JDK：本类不引用 Minecraft / Forge，编辑器可以在游戏未启动时独立加载。
 */
public record PolicySwitch(
        String id,
        String group,
        List<String> values,
        String defaultValue,
        Apply apply,
        String risk,
        Set<String> destructiveValues) {

    /** 生效方式。 */
    public enum Apply {
        /** 200ms 热加载，改文件即生效。 */
        HOT("hot", "热加载"),
        /** 只在下次启动生效（native 武装 / transformer 注册时机）。 */
        RESTART("restart", "需要重启");

        public final String wire;
        public final String label;

        Apply(String wire, String label) {
            this.wire = wire;
            this.label = label;
        }

        public boolean isHot() {
            return this == HOT;
        }

        public static Apply byWire(String raw) {
            if (raw == null) {
                return RESTART;
            }
            String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
            return "hot".equals(value) ? HOT : RESTART;
        }
    }

    public PolicySwitch {
        id = Objects.requireNonNull(id, "id").trim();
        group = group == null || group.isBlank() ? "misc" : group.trim();
        values = List.copyOf(values);
        defaultValue = defaultValue == null ? values.get(0) : defaultValue;
        apply = apply == null ? Apply.RESTART : apply;
        risk = risk == null ? "" : risk;
        destructiveValues = destructiveValues == null ? Set.of() : Set.copyOf(destructiveValues);
        if (!values.contains(defaultValue)) {
            throw new IllegalArgumentException("default not in values: " + id + "=" + defaultValue);
        }
    }

    public boolean accepts(String value) {
        return value != null && values.contains(value);
    }

    public boolean destructive(String value) {
        return value != null && destructiveValues.contains(value);
    }

    /** 该档位是否“主动清除/改写”类；coexist 下必须强制回落。 */
    public boolean hasDestructiveValue() {
        return !destructiveValues.isEmpty();
    }

    /** UI 用：档位取值集（含默认值）。 */
    public List<String> selectableValues() {
        return values;
    }
}
