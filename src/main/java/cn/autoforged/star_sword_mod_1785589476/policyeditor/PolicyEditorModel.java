package cn.autoforged.star_sword_mod_1785589476.policyeditor;

import cn.autoforged.star_sword_mod_1785589476.policy.PolicyCatalog;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyDocument;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicyResolver;
import cn.autoforged.star_sword_mod_1785589476.policy.PolicySwitch;

import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;

/**
 * 编辑器展示模型：<b>所有页面只从 {@link PolicyCatalog} 取开关</b>，不保存第二份
 * id/默认值/档位表。测试通过本类的静态 API 断言“编辑器展示项数 == 总表项数”。
 */
public final class PolicyEditorModel {

    public record Targets(List<String> values, List<String> errors) {
        public boolean ok() {
            return errors.isEmpty();
        }
    }

    private PolicyEditorModel() {
    }

    /** 开关总表展示行（与 {@link PolicyCatalog#switches()} 同序、同数）。 */
    public static List<PolicySwitch> tableRows() {
        return PolicyCatalog.switches();
    }

    public static int tableRowCount() {
        return tableRows().size();
    }

    public static List<String> groups() {
        return PolicyCatalog.groups();
    }

    public static List<PolicySwitch> rowsForGroup(String group) {
        List<PolicySwitch> out = new ArrayList<>();
        for (PolicySwitch item : tableRows()) {
            if (item.group().equals(group)) {
                out.add(item);
            }
        }
        return out;
    }

    /** dispatch 是管理员定向处置命令面：只展示，不可编辑。 */
    public static boolean editable(PolicySwitch item) {
        return item != null && !"dispatch".equals(item.id());
    }

    public static String sourceText(PolicyResolver.Source source) {
        if (source == null) {
            return "default";
        }
        return switch (source) {
            case OVERRIDE -> "override";
            case MODE -> "mode";
            case DEFAULT -> "default";
            case FORCED -> "forced";
            case BASELINE -> "baseline";
        };
    }

    public static String applyText(PolicySwitch item) {
        return item.apply().wire;
    }

    public static String restartBadge(PolicySwitch item) {
        return item.apply().isHot() ? "" : "需要重启";
    }

    /** 某档位相对代码默认会改变哪些开关（直接读 {@link PolicyCatalog#modeDelta}）。 */
    public static Map<String, String[]> modeDelta(String mode) {
        return PolicyCatalog.modeDelta(mode);
    }

    public static String modeDeltaText(String mode) {
        Map<String, String[]> delta = modeDelta(mode);
        if (delta.isEmpty()) {
            return "该档位与代码默认完全一致：没有开关会被改变。";
        }
        StringBuilder out = new StringBuilder();
        out.append("切到 ").append(mode).append(" 会改变 ").append(delta.size()).append(" 项：\n");
        for (Map.Entry<String, String[]> entry : delta.entrySet()) {
            String[] values = entry.getValue();
            out.append("  ").append(entry.getKey()).append("：")
                    .append(values[0]).append(" → ").append(values[1]);
            PolicySwitch item = PolicyCatalog.get(entry.getKey());
            if (item != null && !item.apply().isHot()) {
                out.append("（").append(item.apply().label).append("）");
            }
            out.append('\n');
        }
        return out.toString();
    }

    /** 把多行文本解析成去重、小写的 64 hex targets；坏行逐条报错。 */
    public static Targets parseTargets(String text) {
        List<String> errors = new ArrayList<>();
        Set<String> values = new LinkedHashSet<>();
        if (text != null) {
            String[] lines = text.split("\\R", -1);
            for (int i = 0; i < lines.length; i++) {
                String line = lines[i].trim();
                if (line.isEmpty() || line.startsWith("#") || line.startsWith("//")) {
                    continue;
                }
                if (!PolicyDocument.isSha256(line)) {
                    errors.add("第 " + (i + 1) + " 行不是 64 位十六进制: " + line);
                } else {
                    values.add(line.toLowerCase(Locale.ROOT));
                }
            }
        }
        return new Targets(List.copyOf(values), List.copyOf(errors));
    }

    public static String targetsText(List<String> targets) {
        if (targets == null || targets.isEmpty()) {
            return "";
        }
        return String.join("\n", targets) + "\n";
    }

    /** purge 且没有合法 target ⇒ 保存按钮禁用；语义与 {@link PolicyDocument#validate()} 一致。 */
    public static String saveBlockReason(String mode, List<String> targets) {
        if (!PolicyCatalog.isMode(mode)) {
            return "未知档位: " + mode;
        }
        if ("purge".equals(mode) && (targets == null || targets.isEmpty())) {
            return "purge 档必须至少点名一个 64 hex 的 pluginguardTargets SHA-256";
        }
        return "";
    }

    public static PolicyResolver.Result resolve(PolicyDocument document) {
        return PolicyResolver.resolve(document == null ? PolicyDocument.defaults() : document);
    }

    public static PolicyDocument setOverride(PolicyDocument document, String id, String value) {
        PolicyDocument copy = document.copy();
        if (value == null || value.isBlank()) {
            copy.override.remove(id);
        } else {
            copy.override.put(id, value.trim().toLowerCase(Locale.ROOT));
        }
        copy.updatedAt = PolicyDocument.now();
        copy.by = "PolicyEditor";
        return copy;
    }

    /** {@code --check} 的纯文本表：有效值 + 来源 + 默认值 + 生效方式。 */
    public static String formatForCheck(java.nio.file.Path gameDir) {
        // 与 PolicyEditorFrame / PolicyStore.defaultPolicyFile() 同序：存在
        // <gameDir>/mods/config/star_sword/policy.json 时以它为准（游戏实际读取的兼容 override）。
        java.nio.file.Path modsPolicy = cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore
                .policyFileInModsDir(cn.autoforged.star_sword_mod_1785589476.policy.PolicyStore
                        .modsDir(gameDir));
        PolicyFiles files = java.nio.file.Files.isRegularFile(modsPolicy)
                ? new PolicyFiles(gameDir, modsPolicy)
                : new PolicyFiles(gameDir);
        PolicyFiles.LoadResult loaded = files.load();
        PolicyResolver.Result resolved = loaded.resolved();
        StringBuilder out = new StringBuilder();
        out.append("gameDir  : ").append(files.gameDir()).append('\n');
        out.append("policy   : ").append(files.policyFile()).append('\n');
        out.append("mode     : ").append(resolved.mode)
                .append(" (forcedCoexist=").append(resolved.forcedCoexist).append(")\n");
        if (loaded.missing()) {
            out.append("load     : missing -> coexist defaults\n");
        } else if (loaded.invalid()) {
            out.append("load     : INVALID -> fallback coexist: ").append(loaded.error()).append('\n');
        } else {
            out.append("load     : ok\n");
        }
        if (!resolved.forced.isEmpty()) {
            out.append("forced   :\n");
            for (PolicyResolver.Forced forced : resolved.forced) {
                out.append("  ").append(forced.id()).append(' ')
                        .append(forced.from()).append(" -> ").append(forced.to())
                        .append(" reason=").append(forced.reason()).append('\n');
            }
        }
        if (!resolved.errors.isEmpty()) {
            out.append("errors   :\n");
            for (String error : resolved.errors) {
                out.append("  ").append(error).append('\n');
            }
        }
        out.append(String.format("%-18s %-12s %-9s %-12s %-8s%n",
                "id", "effective", "source", "default", "apply"));
        for (PolicySwitch item : tableRows()) {
            out.append(String.format("%-18s %-12s %-9s %-12s %-8s%n",
                    item.id(), resolved.value(item.id()),
                    sourceText(resolved.source(item.id())), item.defaultValue(),
                    item.apply().wire));
        }
        out.append("switches : ").append(tableRowCount()).append('\n');
        return out.toString();
    }
}
