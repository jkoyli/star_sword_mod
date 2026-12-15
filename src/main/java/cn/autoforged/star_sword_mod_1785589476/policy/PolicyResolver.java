package cn.autoforged.star_sword_mod_1785589476.policy;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 把 {@link PolicyDocument} 解析成“每个开关的当前有效值 + 来源”。
 *
 * <p>优先级固定为 <b>override &gt; mode 映射 &gt; 代码默认</b>。
 * 三条强制回落规则（会写 {@code policy.forced coexist}，绝不静默）：
 * <ol>
 *   <li>{@code mode=purge} 但 {@code pluginguardTargets} 为空 ⇒ 降回 coexist；</li>
 *   <li>coexist 下任何主动清除档（pluginguard=neutralize / seatguard=strip-foreign /
 *       deathtrap.counter=hollow / contractl2=block / s3=enforce）⇒ 用 coexist 安全值；
 *       {@code selfguard=restore} 不在主动清除集合里：它是用户显式选择的“自保护写回”，
 *       coexist 映射本身给的是保守的 {@code report}；</li>
 *   <li>pluginguard=neutralize 但没有 targets ⇒ 降为 report。</li>
 * </ol>
 * 这是“默认只记录、不主动清除”的代码级保证，不依赖编辑器。
 */
public final class PolicyResolver {

    public enum Source {
        OVERRIDE, MODE, DEFAULT, FORCED, BASELINE
    }

    public record Effective(String id, String value, Source source) {
    }

    public record Forced(String id, String from, String to, String reason) {
    }

    public static final class Result {
        public final String mode;
        public final Map<String, Effective> effective;
        public final List<Forced> forced;
        public final List<String> errors;
        public final boolean forcedCoexist;

        Result(String mode, Map<String, Effective> effective, List<Forced> forced,
               List<String> errors, boolean forcedCoexist) {
            this.mode = mode;
            this.effective = Map.copyOf(effective);
            this.forced = List.copyOf(forced);
            this.errors = List.copyOf(errors);
            this.forcedCoexist = forcedCoexist;
        }

        public String value(String id) {
            Effective item = effective.get(id);
            return item == null ? "" : item.value();
        }

        public Source source(String id) {
            Effective item = effective.get(id);
            return item == null ? Source.DEFAULT : item.source();
        }

        public boolean isForced(String id) {
            return source(id) == Source.FORCED;
        }

        public boolean valid() {
            return errors.isEmpty();
        }

        /** record 风格访问器：编辑器/状态展示按 {@code resolved.forcedCoexist()} 读取。 */
        public boolean forcedCoexist() {
            return forcedCoexist;
        }

        public String mode() {
            return mode;
        }

        public List<Forced> forced() {
            return forced;
        }

        public List<String> errors() {
            return errors;
        }
    }

    private PolicyResolver() {
    }

    public static Result resolve(PolicyDocument document) {
        PolicyDocument doc = document == null ? PolicyDocument.defaults() : document;
        List<String> errors = new ArrayList<>();
        List<Forced> forced = new ArrayList<>();

        String mode = doc.mode == null ? PolicyCatalog.DEFAULT_MODE
                : doc.mode.trim().toLowerCase(Locale.ROOT);
        if (!PolicyCatalog.isMode(mode)) {
            errors.add("unknown mode: " + doc.mode);
            forced.add(new Forced("policy.mode", doc.mode, PolicyCatalog.DEFAULT_MODE, "bad-mode"));
            mode = PolicyCatalog.DEFAULT_MODE;
        }

        List<String> targets = new ArrayList<>();
        for (String target : doc.pluginguardTargets) {
            if (PolicyDocument.isSha256(target)) {
                targets.add(target.trim().toLowerCase(Locale.ROOT));
            } else if (target != null && !target.isBlank()) {
                errors.add("bad target sha256: " + target);
            }
        }

        if ("purge".equals(mode) && targets.isEmpty()) {
            forced.add(new Forced("policy.mode", "purge", "coexist", "no-targets"));
            mode = "coexist";
        }

        Map<String, Effective> effective = new LinkedHashMap<>();
        Map<String, String> modeMap = PolicyCatalog.modeMap(mode);
        for (PolicySwitch item : PolicyCatalog.switches()) {
            String id = item.id();
            if ("policy.mode".equals(id)) {
                boolean modeForced = false;
                for (Forced event : forced) {
                    if ("policy.mode".equals(event.id())) {
                        modeForced = true;
                        break;
                    }
                }
                effective.put(id, new Effective(id, mode, modeForced ? Source.FORCED : Source.DEFAULT));
                continue;
            }

            String value = item.defaultValue();
            Source source = Source.DEFAULT;

            String override = doc.override.get(id);
            if (override != null && !override.isBlank()) {
                String normalized = override.trim().toLowerCase(Locale.ROOT);
                if (item.accepts(normalized)) {
                    value = normalized;
                    source = Source.OVERRIDE;
                } else {
                    errors.add("bad override " + id + "=" + override);
                }
            } else if (modeMap.containsKey(id)) {
                String mapped = modeMap.get(id);
                if (item.accepts(mapped)) {
                    value = mapped;
                    source = Source.MODE;
                }
            }
            if (source == Source.DEFAULT && PolicyCatalog.isBaseline(id)) {
                // 独立拦截基线：不参与任何 mode 映射，只有显式 override 才能降级。
                source = Source.BASELINE;
            }

            String fallback = null;
            String reason = null;
            if ("coexist".equals(mode) && item.destructive(value)) {
                fallback = PolicyCatalog.coexistSafeValue(id);
                reason = "coexist-no-active-clear";
            } else if ("pluginguard".equals(id) && "neutralize".equals(value) && targets.isEmpty()) {
                fallback = "report";
                reason = "no-targets";
            }

            if (fallback != null && !fallback.equals(value)) {
                if (item.accepts(fallback)) {
                    forced.add(new Forced(id, value, fallback, reason));
                    value = fallback;
                    source = Source.FORCED;
                } else {
                    errors.add("no safe fallback for " + id + "=" + value);
                }
            }
            effective.put(id, new Effective(id, value, source));
        }

        boolean forcedCoexist = !forced.isEmpty();
        return new Result(mode, effective, forced, errors, forcedCoexist);
    }
}
