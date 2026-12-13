package cn.autoforged.star_sword_mod_1785589476.policy;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * <b>开关总表（唯一映射源）</b>。
 *
 * <p>这里的十行是本轮“启动时序 + 带档位拦截开关”的全部声明，编辑器、运行时解析、
 * native 状态文件、文档表格都从这一份数据生成：
 * <ul>
 *   <li>Java 编辑器：{@code policyeditor} 直接读取 {@link #switches()}；</li>
 *   <li>运行时：{@link PolicyResolver} 用 {@link #modeMap(String)} 做
 *       {@code override > mode 映射 > 代码默认}；</li>
 *   <li>native：{@link PolicyStore#writeState} 输出 TSV，native 每 200ms 轮询；</li>
 *   <li>文档：{@link #markdownTable()} 生成 {@code docs/policy.md} 的表。</li>
 * </ul>
 *
 * <p>纯 JDK（无 MC/Forge import），可在游戏未启动时由编辑器加载并逐项断言。
 */
public final class PolicyCatalog {

    /** 档位取值（policy.mode 自身）。 */
    public static final List<String> MODES = List.of("coexist", "defend", "purge");

    /** 默认姿态：只记录，不主动清除。 */
    public static final String DEFAULT_MODE = "coexist";

    /** 分组标题（顺序即 UI 分组顺序）。 */
    private static final Map<String, String> GROUP_TITLES = new LinkedHashMap<>();

    static {
        GROUP_TITLES.put("policy", "策略档位");
        GROUP_TITLES.put("entry", "进场层");
        GROUP_TITLES.put("seats", "服务席位");
        GROUP_TITLES.put("deathtrap", "死亡陷阱");
        GROUP_TITLES.put("contract", "共享契约");
        GROUP_TITLES.put("isolation", "隔离");
        GROUP_TITLES.put("dispatch", "管理员处置");
    }

    private static final List<PolicySwitch> SWITCHES;
    private static final Map<String, PolicySwitch> BY_ID;
    private static final Map<String, Map<String, String>> MODE_MAP;

    static {
        List<PolicySwitch> defs = new ArrayList<>();

        defs.add(new PolicySwitch("policy.mode", "policy", MODES, DEFAULT_MODE,
                PolicySwitch.Apply.HOT,
                "总档位：coexist 只记录；defend 武装拦截；purge 主动清除点名目标（只对本次进程生效）。",
                Set.of()));

        defs.add(new PolicySwitch("attachguard", "entry",
                List.of("off", "audit", "log", "block"), "audit",
                PolicySwitch.Apply.RESTART,
                "拦截运行期 java agent 附加（-javaagent/-agentpath 在启动期，不受此开关管理）。",
                Set.of("block")));

        defs.add(new PolicySwitch("exitblock", "entry",
                List.of("off", "scan", "log", "block"), "log",
                PolicySwitch.Apply.RESTART,
                "改写 System.exit/Runtime.halt 调用点；transformer 只在启动期注册，改档需重启。",
                Set.of("block")));

        defs.add(new PolicySwitch("pluginguard", "entry",
                List.of("off", "report", "neutralize"), "report",
                PolicySwitch.Apply.RESTART,
                "关闭 mods/*.jar 里的抢跑者服务；neutralize 必须先在 targets 点名 SHA-256。",
                Set.of("neutralize")));

        defs.add(new PolicySwitch("seatguard", "seats",
                List.of("off", "readd-own", "strip-foreign"), "off",
                PolicySwitch.Apply.HOT,
                "服务席位策略：readd-own 重加我方；strip-foreign 摘外来（白名单 FML/Mixin/AT/自己）。",
                Set.of("strip-foreign")));

        defs.add(new PolicySwitch("deathtrap.counter", "deathtrap",
                List.of("off", "report", "hollow"), "report",
                PolicySwitch.Apply.HOT,
                "死亡陷阱计数与关屏：hollow 会把命中方法改成默认返回。",
                Set.of("hollow")));

        defs.add(new PolicySwitch("deathtrap.yield", "deathtrap",
                List.of("on", "off"), "on",
                PolicySwitch.Apply.HOT,
                "是否礼让原生死亡屏（on=只在判定命中时接管）。",
                Set.of()));

        defs.add(new PolicySwitch("contractl2", "contract",
                List.of("off", "dryrun", "block"), "dryrun",
                PolicySwitch.Apply.HOT,
                "共享契约 L2：dryrun 只写计划；block 才写回标准字节。",
                Set.of("block")));

        defs.add(new PolicySwitch("s3", "isolation",
                List.of("off", "dryrun", "audit", "enforce"), "dryrun",
                PolicySwitch.Apply.HOT,
                "S3′ 可逆隔离：enforce 会改写/隔离被判定来源的类。",
                Set.of("enforce")));

        defs.add(new PolicySwitch("dispatch", "dispatch",
                List.of("off", "on"), "off",
                PolicySwitch.Apply.HOT,
                "管理员定向处置命令面（默认关；只展示，不进普通开关 UI 的可编辑区）。",
                Set.of()));

        SWITCHES = List.copyOf(defs);
        Map<String, PolicySwitch> byId = new LinkedHashMap<>();
        for (PolicySwitch item : SWITCHES) {
            if (byId.put(item.id(), item) != null) {
                throw new IllegalStateException("duplicate policy id: " + item.id());
            }
        }
        BY_ID = Collections.unmodifiableMap(byId);

        Map<String, Map<String, String>> mapping = new LinkedHashMap<>();
        mapping.put("coexist", Map.of(
                "attachguard", "audit",
                "exitblock", "log",
                "pluginguard", "report",
                "seatguard", "off",
                "deathtrap.counter", "report",
                "deathtrap.yield", "on",
                "contractl2", "dryrun",
                "s3", "dryrun",
                "dispatch", "off"));
        mapping.put("defend", Map.of(
                "attachguard", "block",
                "exitblock", "block",
                "pluginguard", "report",
                "seatguard", "readd-own",
                "deathtrap.counter", "report",
                "deathtrap.yield", "on",
                "contractl2", "dryrun",
                "s3", "dryrun",
                "dispatch", "off"));
        mapping.put("purge", Map.of(
                "attachguard", "block",
                "exitblock", "block",
                "pluginguard", "neutralize",
                "seatguard", "strip-foreign",
                "deathtrap.counter", "hollow",
                "deathtrap.yield", "on",
                "contractl2", "block",
                "s3", "enforce",
                "dispatch", "off"));
        MODE_MAP = Collections.unmodifiableMap(mapping);
    }

    private PolicyCatalog() {
    }

    /** 总表（顺序稳定；编辑器与文档按此顺序渲染）。 */
    public static List<PolicySwitch> switches() {
        return SWITCHES;
    }

    public static PolicySwitch get(String id) {
        return id == null ? null : BY_ID.get(id);
    }

    public static Set<String> ids() {
        return BY_ID.keySet();
    }

    public static String groupTitle(String group) {
        return GROUP_TITLES.getOrDefault(group, group);
    }

    public static List<String> groups() {
        return List.copyOf(GROUP_TITLES.keySet());
    }

    public static boolean isMode(String raw) {
        return raw != null && MODES.contains(raw);
    }

    /** 某档位对每个开关的映射值；没有映射的开关返回 {@code null}（走代码默认）。 */
    public static Map<String, String> modeMap(String mode) {
        Map<String, String> map = MODE_MAP.get(mode == null ? "" : mode);
        return map == null ? Map.of() : map;
    }

    /**
     * UI 用：切到 {@code mode} 后，相对当前默认值会改变哪些开关。
     * 返回 id -&gt; [旧默认值, 新映射值] 的有序表。
     */
    public static Map<String, String[]> modeDelta(String mode) {
        Map<String, String[]> delta = new LinkedHashMap<>();
        for (Map.Entry<String, String> entry : modeMap(mode).entrySet()) {
            PolicySwitch item = BY_ID.get(entry.getKey());
            if (item == null) {
                continue;
            }
            if (!item.defaultValue().equals(entry.getValue())) {
                delta.put(entry.getKey(), new String[]{item.defaultValue(), entry.getValue()});
            }
        }
        return delta;
    }

    /** 所有档位值的并集（断言/文档用）。 */
    public static Set<String> allValues(String id) {
        PolicySwitch item = BY_ID.get(id);
        return item == null ? Set.of() : new LinkedHashSet<>(item.values());
    }

    /** coexist 强制回落时该 id 的安全值。 */
    public static String coexistSafeValue(String id) {
        return modeMap("coexist").getOrDefault(id,
                BY_ID.containsKey(id) ? BY_ID.get(id).defaultValue() : "");
    }

    /** 生成文档表格（与总表同源，避免文档漂移）。 */
    public static String markdownTable() {
        StringBuilder out = new StringBuilder();
        out.append("| id | 档位取值 | 代码默认 | 生效方式 | 风险 / 说明 |\n");
        out.append("|---|---|---|---|---|\n");
        for (PolicySwitch item : SWITCHES) {
            out.append("| `").append(item.id()).append("` | ")
                    .append(String.join(" / ", item.values())).append(" | `")
                    .append(item.defaultValue()).append("` | ")
                    .append(item.apply().wire).append(" | ")
                    .append(item.risk().replace("|", "\\|")).append(" |\n");
        }
        return out.toString();
    }
}
