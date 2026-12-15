package cn.autoforged.star_sword_mod_1785589476.policy;

import java.util.ArrayList;
import java.util.List;

/**
 * 给 {@code AgentStatus} / 自检报告用的策略展示行（纯 JDK）。
 *
 * <p>输出示例：
 * <pre>{@code
 * policy: mode=coexist source=mode
 * policy.mode=coexist(mode)
 * attachguard=audit(mode)
 * ...
 * order.premain=later
 * pluginsSeen=0
 * forced=attachguard:block->audit(coexist-no-active-clear)
 * }</pre>
 * 第一行固定是 {@code policy: mode=... source=...}；每个开关固定
 * {@code id=value(source)}；强制回落时额外给 {@code forced=...}。
 */
public final class PolicyStatus {

    private final PolicyRuntime runtime;

    public PolicyStatus(PolicyRuntime runtime) {
        this.runtime = runtime;
    }

    public List<String> describe() {
        return describe(runtime == null ? null : runtime.snapshot());
    }

    public static List<String> describe(PolicyRuntime runtime) {
        return describe(runtime == null ? null : runtime.snapshot());
    }

    /** 无运行时时回落默认文档，保证 AgentStatus 任何阶段都有可读输出。 */
    public static List<String> describe(PolicyRuntime.Snapshot snapshot) {
        if (snapshot == null) {
            return describeDefaults();
        }
        List<String> lines = new ArrayList<>();
        lines.add("policy: mode=" + snapshot.mode() + " source=" + snapshot.modeSource());
        if (snapshot.sourcePath() != null) {
            lines.add("policy.source=" + oneLine(snapshot.sourcePath().toString())
                    + " exists=" + (snapshot.sourceExists() ? 1 : 0)
                    + " mtime=" + Math.max(0L, snapshot.sourceMtimeMillis()));
        }
        if (snapshot.misplacedPath() != null) {
            lines.add("policy.misplaced=" + oneLine(snapshot.misplacedPath().toString()));
        }
        for (PolicyStore.FieldDiff diff : snapshot.diffs()) {
            lines.add("policy.diff id=" + diff.id()
                    + " declared=" + oneLine(diff.declared())
                    + " effective=" + oneLine(diff.effective())
                    + " reason=" + oneLine(diff.reason()));
        }
        for (PolicySwitch item : PolicyCatalog.switches()) {
            String id = item.id();
            lines.add(id + "=" + snapshot.value(id) + "(" + snapshot.source(id) + ")");
        }
        lines.add("order.premain=" + snapshot.orderPremain());
        lines.add("pluginsSeen=" + snapshot.pluginsSeen());
        if (snapshot.invalid()) {
            lines.add("policy.invalid=" + oneLine(snapshot.error()));
        }
        if (snapshot.forcedCoexist()) {
            StringBuilder forced = new StringBuilder("forced=");
            for (int i = 0; i < snapshot.forced().size(); i++) {
                PolicyResolver.Forced item = snapshot.forced().get(i);
                if (i > 0) {
                    forced.append('|');
                }
                forced.append(item.id()).append(':').append(item.from())
                        .append("->").append(item.to()).append('(').append(item.reason()).append(')');
            }
            lines.add(forced.toString());
        }
        return lines;
    }

    private static List<String> describeDefaults() {
        PolicyDocument defaults = PolicyDocument.defaults();
        PolicyResolver.Result resolved = PolicyResolver.resolve(defaults);
        List<String> lines = new ArrayList<>();
        lines.add("policy: mode=" + resolved.mode + " source=default");
        for (PolicySwitch item : PolicyCatalog.switches()) {
            lines.add(item.id() + "=" + resolved.value(item.id())
                    + "(" + resolved.source(item.id()).name().toLowerCase(java.util.Locale.ROOT) + ")");
        }
        lines.add("order.premain=" + PolicyRuntime.ORDER_LATER);
        lines.add("pluginsSeen=" + PolicyRuntime.readPluginsSeen());
        return lines;
    }

    private static String oneLine(String raw) {
        return raw == null ? "" : raw.replace('\r', ' ').replace('\n', ' ');
    }
}
