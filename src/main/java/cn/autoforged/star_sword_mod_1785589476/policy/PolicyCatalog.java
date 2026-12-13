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
 * <p>这里的十一项是本轮“启动时序 + 带档位拦截开关”的全部声明，编辑器、运行时解析、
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
        GROUP_TITLES.put("selfguard", "自保护");
        GROUP_TITLES.put("deathtrap", "死亡陷阱");
        GROUP_TITLES.put("contract", "共享契约");
        GROUP_TITLES.put("isolation", "隔离");
        GROUP_TITLES.put("dispatch", "管理员处置");
    }

    private static final List<PolicySwitch> SWITCHES;
    private static final Map<String, PolicySwitch> BY_ID;
    private static final Map<String, Map<String, String>> MODE_MAP;
    /** 每个开关每个档位值的中文说明（值 -> 说明）。缺一个档位即视为数据缺失。 */
    private static final Map<String, Map<String, String>> VALUE_DOCS;
    /** 每个开关“管什么 / 不管什么”。 */
    private static final Map<String, String> SCOPE_DOCS;
    /** 三个总档位的 3–5 行说明（做什么 / 改哪些开关 / 适用 / 代价）。 */
    private static final Map<String, List<String>> MODE_DOCS;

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
                List.of("off", "readd-own", "strip-foreign"), "readd-own",
                PolicySwitch.Apply.HOT,
                "服务席位策略：readd-own 只加回我方席位（默认，不动别人）；"
                        + "strip-foreign 摘外来（白名单 FML/Mixin/AT/自己），需显式 targets，是消耗战。",
                Set.of("strip-foreign")));

        defs.add(new PolicySwitch("selfguard", "selfguard",
                List.of("off", "report", "restore"), "report",
                PolicySwitch.Apply.HOT,
                "关键类被改写时只记录（report）或写回标准字节（restore）；"
                        + "restore 可能顶掉其他模组的合法注入。",
                Set.of()));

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
                "seatguard", "readd-own",
                "selfguard", "report",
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
                "selfguard", "report",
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
                "selfguard", "report",
                "deathtrap.counter", "hollow",
                "deathtrap.yield", "on",
                "contractl2", "block",
                "s3", "enforce",
                "dispatch", "off"));
        MODE_MAP = Collections.unmodifiableMap(mapping);

        Map<String, Map<String, String>> valueDocs = new LinkedHashMap<>();
        valueDocs.put("policy.mode", Map.of(
                "coexist", "做什么：只记录，不主动清除；任何主动清除档都会被强制回落。"
                        + "什么时候用：首次部署、还没确认对手、或只想先看日志。"
                        + "代价：被摘席位/被改写字节时不会自动抢回，只留证据。",
                "defend", "做什么：武装拦截（attachguard/exitblock=block），只挡不删。"
                        + "什么时候用：确认存在运行期注入/退出调用，但还不想清除目标。"
                        + "代价：可能误伤合法的 java agent 或模组退出路径。",
                "purge", "做什么：按 pluginguardTargets 点名清除，主动改写/隔离目标。"
                        + "什么时候用：已定位对手 jar/SHA，并接受消耗战。"
                        + "代价：会顶掉目标全部功能；只对本次进程生效；targets 为空时拒绝保存。"));
        valueDocs.put("attachguard", Map.of(
                "off", "做什么：不装 hook，完全不管运行期 agent。"
                        + "什么时候用：与其它 agent 冲突、或明确放弃这层防护。"
                        + "代价：运行期 attach 完全不可见，等于放弃这层防护。",
                "audit", "做什么：装 hook，只记录谁在 attach，全部放行（默认）。"
                        + "什么时候用：先观察再决定是否升级。"
                        + "代价：没有拦截能力，只多一份日志。",
                "log", "做什么：识别外来来源并记录，但仍然放行；比 audit 多一个“会不会拦”的判断结果。"
                        + "什么时候用：准备升级 block 前，先确认误伤范围。"
                        + "代价：仍然不阻止注入，日志量更大。",
                "block", "做什么：未登记来源直接拒绝（需要重启生效）。"
                        + "什么时候用：已建立 trust.jsonl 白名单、确认合法 agent 后。"
                        + "代价：误伤时该 agent 会被拒；把它的 jar 写进 trust.jsonl 才能放行。"));
        valueDocs.put("exitblock", Map.of(
                "off", "做什么：不扫描、不改写任何退出调用点。"
                        + "什么时候用：排查兼容性问题、或明确不需要这层防护。"
                        + "代价：对手可随时用 System.exit/Runtime.halt 结束进程。",
                "scan", "做什么：只读扫描，记录谁含 exit/halt 调用点，一个字节都不改。"
                        + "什么时候用：首次部署、先确认影响面。"
                        + "代价：不提供任何实际拦截。",
                "log", "做什么：把调用点改写到桥接，记录后照常执行原退出。"
                        + "什么时候用：需要证据、又不想改变退出行为。"
                        + "代价：字节已被改写，可能与其它 transformer 冲突。",
                "block", "做什么：改写调用点；关窗/退出路径接管关停，其它路径记录 WARN 后不执行。"
                        + "什么时候用：确认对手用退出调用打你、且接受接管关停。"
                        + "代价：可能阻止合法模组的退出流程；需要重启生效。"));
        valueDocs.put("pluginguard", Map.of(
                "off", "做什么：不扫描 mods/*.jar 的抢跑者服务。"
                        + "什么时候用：排查启动冲突、或明确不需要。"
                        + "代价：抢跑者服务可继续进入 ModLauncher。",
                "report", "做什么：只报告哪些 jar 声明了 ITS/LPS 等抢跑者服务，不改字节（默认）。"
                        + "什么时候用：先建立“谁在抢跑”的清单。"
                        + "代价：不阻止任何服务注册。",
                "neutralize", "做什么：关闭 plugins 点名的 jar 里的抢跑者服务实现。"
                        + "什么时候用：已用 SHA-256 精确点名、确认是目标。"
                        + "代价：必须 targets 非空；可能连带破坏该 jar 的其它功能，只对本次进程生效。"));
        valueDocs.put("seatguard", Map.of(
                "off", "做什么：不检查、不重加我方 ITS/LPS 席位。"
                        + "什么时候用：排查启动时序、或明确不需要。"
                        + "代价：席位被摘后不会自动恢复。",
                "readd-own", "做什么：每 5s 检查我方 ITS/LPS 席位，缺失时只把自己那条加回（默认）。"
                        + "什么时候用：绝大多数情况；只动自己，误伤面最小。"
                        + "代价：频繁被摘时进入 contested 退避（15s/60s/300s），仍有拉锯成本。",
                "strip-foreign", "做什么：在 readd-own 基础上，按显式 targets 摘除外来席位。"
                        + "什么时候用：确认某个外来 provider 在抢你的席位，并接受消耗战。"
                        + "代价：必须显式 targets；会改变别人的服务列表，是持续消耗战。"));
        valueDocs.put("selfguard", Map.of(
                "off", "做什么：不检测我方关键类字节。"
                        + "什么时候用：排查兼容性、或明确不需要。"
                        + "代价：关键类被掏空/改写时完全不可见。",
                "report", "做什么：检测并逐条记录关键类字节变化，不改字节（默认）。"
                        + "什么时候用：先观察谁在改、改了什么。"
                        + "代价：只留证据，不自动恢复。",
                "restore", "做什么：检测到标准字节不一致时，用 Instrumentation.redefine 写回标准字节。"
                        + "什么时候用：确认关键类被对手改写、且接受写回。"
                        + "代价：可能顶掉其它模组的合法注入；连续失败会按 15s/60s/300s 退避。"));
        valueDocs.put("deathtrap.counter", Map.of(
                "off", "做什么：不统计死亡陷阱命中，也不接管关屏。"
                        + "什么时候用：排查关屏/死亡屏冲突。"
                        + "代价：不提供任何计数与处置。",
                "report", "做什么：统计命中并记录，只上报不改变方法（默认）。"
                        + "什么时候用：先确认死亡陷阱是否被触发。"
                        + "代价：不阻止陷阱，只留证据。",
                "hollow", "做什么：把命中的方法改成默认返回，并接管关屏。"
                        + "什么时候用：确认是恶意死亡陷阱、且接受方法被掏空。"
                        + "代价：会连带废掉该类所属模组的全部功能，只对本次进程生效。"));
        valueDocs.put("deathtrap.yield", Map.of(
                "on", "做什么：只在判定命中时接管，否则礼让原生死亡屏（默认）。"
                        + "什么时候用：绝大多数情况，保留原版体验。"
                        + "代价：判定不命中时不会接管。",
                "off", "做什么：不礼让原生死亡屏，按我方策略处理。"
                        + "什么时候用：原生死亡屏被对手劫持、需要强制接管。"
                        + "代价：可能改变正常死亡体验。"));
        valueDocs.put("contractl2", Map.of(
                "off", "做什么：不做共享契约 L2 写回。"
                        + "什么时候用：排查契约冲突。"
                        + "代价：语义被替换时不会恢复。",
                "dryrun", "做什么：只写计划，不写回标准字节（默认）。"
                        + "什么时候用：先确认 L2 会改哪些类。"
                        + "代价：只留证据，不恢复。",
                "block", "做什么：把被判定替换的共享契约写回标准字节。"
                        + "什么时候用：确认 L0 语义被替换、且接受写回。"
                        + "代价：可能顶掉合法的契约实现，只对本次进程生效。"));
        valueDocs.put("s3", Map.of(
                "off", "做什么：不做 S3′ 可逆隔离。"
                        + "什么时候用：排查隔离冲突。"
                        + "代价：被判定来源的类不会被隔离。",
                "dryrun", "做什么：只生成隔离计划，不改写/不隔离（默认）。"
                        + "什么时候用：先确认候选集与归属。"
                        + "代价：只留证据，不处置。",
                "audit", "做什么：执行隔离但只记录、不阻断。"
                        + "什么时候用：灰度验证隔离效果。"
                        + "代价：会改写类，但仍可能放过部分路径。",
                "enforce", "做什么：改写/隔离被判定来源的类。"
                        + "什么时候用：确认来源、接受可逆隔离。"
                        + "代价：可能影响共享该类的其它模组，只对本次进程生效。"));
        valueDocs.put("dispatch", Map.of(
                "off", "做什么：不开放管理员定向处置命令面（默认）。"
                        + "什么时候用：日常运行。"
                        + "代价：临时处置要走启动参数或手动命令。",
                "on", "做什么：开放 /starsword dispatch 定向处置（仍需 --confirm）。"
                        + "什么时候用：管理员现场处置、且接受逐类日志与预算。"
                        + "代价：命令面本身是高权限入口，误用会改变目标功能。"));
        VALUE_DOCS = Collections.unmodifiableMap(valueDocs);

        Map<String, String> scopeDocs = new LinkedHashMap<>();
        scopeDocs.put("policy.mode", "管总档位与 mode 映射；不管单个 override 的具体执行结果。");
        scopeDocs.put("attachguard", "管运行期 java agent 入口（Agent_OnAttach）；"
                + "不管启动期 -javaagent/-agentpath，也不管 native 注入。");
        scopeDocs.put("exitblock", "管启动 classpath 之外模组类的 System.exit/Runtime.halt 调用点；"
                + "不管 JVM 内部/平台类，也不管非退出路径。");
        scopeDocs.put("pluginguard", "管 mods/*.jar 里 META-INF/services 声明的抢跑者服务；"
                + "不管普通模组功能，也不碰未点名的 jar。");
        scopeDocs.put("seatguard", "管我方 ITS/LPS provider 席位是否还在；"
                + "只加回/摘除自己的或显式 targets 的席位，不改别人的类与 jar。");
        scopeDocs.put("selfguard", "管我方关键类的标准字节是否被改写；"
                + "不管别人类，也不管合法的基线更新窗口。");
        scopeDocs.put("deathtrap.counter", "管死亡陷阱计数、命中判断与关屏；"
                + "不管血量/伤害/移除等其它层。");
        scopeDocs.put("deathtrap.yield", "管是否把死亡屏礼让给原生实现；"
                + "不管计数与命中判定。");
        scopeDocs.put("contractl2", "管共享契约语义被替换后的 L2 写回；"
                + "不管 L0 只读探针与取证。");
        scopeDocs.put("s3", "管 S3′ 可逆隔离的候选、归属与改写；"
                + "不管 L2 契约写回与 L0 探针。");
        scopeDocs.put("dispatch", "管管理员定向处置命令面（hollow/restore 等）；"
                + "不管普通策略开关的自动生效。");
        SCOPE_DOCS = Collections.unmodifiableMap(scopeDocs);

        Map<String, List<String>> modeDocs = new LinkedHashMap<>();
        modeDocs.put("coexist", List.of(
                "做什么：只记录，不主动清除；主动清除档会被强制回落。",
                "会改哪些开关：全部走代码默认——attachguard=audit、exitblock=log、"
                        + "pluginguard=report、seatguard=readd-own、selfguard=report。",
                "适用场景：首次部署、还没确认对手、或只想先看日志。",
                "代价：被摘席位/被改写字节时不会自动抢回，只留证据。"));
        modeDocs.put("defend", List.of(
                "做什么：武装拦截，不主动清除目标。",
                "会改哪些开关：attachguard=block、exitblock=block；"
                        + "pluginguard 仍 report、selfguard 仍 report、seatguard 仍 readd-own。",
                "适用场景：确认存在运行期注入/退出调用，但还不想清除目标。",
                "代价：可能误伤合法的 java agent 或模组退出路径；restart 项需重启。"));
        modeDocs.put("purge", List.of(
                "做什么：按 pluginguardTargets 点名清除，并武装拦截。",
                "会改哪些开关：pluginguard=neutralize、seatguard=strip-foreign、"
                        + "deathtrap.counter=hollow、contractl2=block、s3=enforce、"
                        + "attachguard/exitblock=block；selfguard 仍 report。",
                "适用场景：已定位对手 jar/SHA，并接受消耗战。",
                "代价：会顶掉目标全部功能；只对本次进程生效；targets 为空时拒绝保存。"));
        MODE_DOCS = Collections.unmodifiableMap(modeDocs);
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

    /** 某开关的全部档位说明（值 -> 中文）；未知 id 返回空表。 */
    public static Map<String, String> valueDocs(String id) {
        Map<String, String> docs = VALUE_DOCS.get(id == null ? "" : id);
        return docs == null ? Map.of() : docs;
    }

    /** 某开关某档位的中文说明；未知 id/值返回空串。 */
    public static String valueDoc(String id, String value) {
        return valueDocs(id).getOrDefault(value == null ? "" : value, "");
    }

    /** 某开关“管什么 / 不管什么”；未知 id 返回空串。 */
    public static String scopeDoc(String id) {
        return SCOPE_DOCS.getOrDefault(id == null ? "" : id, "");
    }

    /** 三个总档位的 3–5 行说明；未知 mode 返回空表。 */
    public static List<String> modeDocs(String mode) {
        List<String> docs = MODE_DOCS.get(mode == null ? "" : mode);
        return docs == null ? List.of() : docs;
    }

    /** 全部 valueDocs（文档生成/测试用，顺序与总表一致）。 */
    public static Map<String, Map<String, String>> allValueDocs() {
        return VALUE_DOCS;
    }

    /** 全部 scopeDoc（文档生成/测试用，顺序与总表一致）。 */
    public static Map<String, String> allScopeDocs() {
        return SCOPE_DOCS;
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
