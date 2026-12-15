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

    /**
     * 独立拦截基线：这三项默认必须拦截，且不属于任何 mode 映射。
     * 模式预设不得把它们降回 audit/report；只有显式 override 才能降低。
     */
    public static final Set<String> BASELINE_IDS =
            Set.of("attachguard", "jvmtilock.mode", "injectguard");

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
                "总档位：coexist 保守清除；defend 武装拦截；purge 主动清除点名目标（只对本次进程生效）。"
                        + "独立基线 attachguard=block / jvmtilock.mode=error / injectguard=deny 不随 mode 降级。",
                Set.of()));

        defs.add(new PolicySwitch("attachguard", "entry",
                List.of("off", "audit", "log", "block"), "block",
                PolicySwitch.Apply.RESTART,
                "拦截运行期 java agent 附加（独立基线，不随 mode 降级；启动期 -javaagent/-agentpath 不受此开关管理）。",
                Set.of()));

        defs.add(new PolicySwitch("exitblock", "entry",
                List.of("off", "log", "block"), "log",
                PolicySwitch.Apply.RESTART,
                "改写 System.exit/Runtime.halt 调用点；transformer 只在启动期注册，改档需重启；默认 log，旧 scan 兼容为 log；block 仅显式 override。",
                Set.of()));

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
                List.of("on", "off"), "off",
                PolicySwitch.Apply.HOT,
                "礼让死亡屏（on=关闭满 N 次后改提示屏；off=永不停止关闭，默认）。",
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

        // ===================== 2.6.0：假死屏闭环 / 第三档 / 拦截面 / 控制面 =====================
        defs.add(new PolicySwitch("pluginguard.tier", "entry",
                List.of("1", "2", "3"), "1",
                PolicySwitch.Apply.HOT,
                "第三档准入制：tier=3 时 mods/ 下未白名单 jar（W1/W2/W3 之外）立即全向量拦截；"
                        + "只对本次进程生效，已 hollow 的类重启前不可还原。",
                Set.of()));
        defs.add(new PolicySwitch("learn", "entry",
                List.of("off", "auto", "on"), "auto",
                PolicySwitch.Apply.HOT,
                "学习/准入开关：auto 只在 pluginguard.tier=3 时生效；on 也只在第三档生效；"
                        + "off 停止新的准入处置（已在内存里 hollow 的类不会因此还原）。",
                Set.of()));
        defs.add(new PolicySwitch("deathtrap.closeall", "deathtrap",
                List.of("off", "on"), "off",
                PolicySwitch.Apply.HOT,
                "无条件关屏总闸：on 时每个 client tick 清空 screen 字段（无视白名单/TTL/血量）；"
                        + "不关 HUD；关掉开关立即恢复界面能力。",
                Set.of()));
        defs.add(new PolicySwitch("deathtrap.panic", "deathtrap",
                List.of("on", "off"), "on",
                PolicySwitch.Apply.HOT,
                "panic 热键（默认 RSHIFT+RCTRL+F9，可由系统属性改键）是否可用；"
                        + "off 只关闭键盘入口，已显示的屏仍可用 closeall 清理。",
                Set.of()));
        defs.add(new PolicySwitch("jvmtilock.mode", "selfguard",
                List.of("off", "report", "silent", "error"), "error",
                PolicySwitch.Apply.RESTART,
                "JVMTI 全锁：独立基线，不随 mode 降级；默认 error 拒绝未豁免调用并记录，"
                        + "report 只记录，silent 静默拒绝，off 不装锁；需要重启装载锁。",
                Set.of()));
        defs.add(new PolicySwitch("serviceGuard", "seats",
                List.of("report", "enforce"), "report",
                PolicySwitch.Apply.HOT,
                "服务表全量守卫：报告/剔除未授权 jar 的 ITS/LPS 条目，保留 E1–E7 与 FML/Mixin/AT；"
                        + "每 5s 补回自己，被反复摘除时退避。",
                Set.of("enforce")));
        defs.add(new PolicySwitch("eventgate", "seats",
                List.of("report", "enforce"), "report",
                PolicySwitch.Apply.HOT,
                "事件闸门：按 handler 所属 jar 跳过未授权监听器；E1–E7 无条件放行。",
                Set.of("enforce")));
        defs.add(new PolicySwitch("mixinguard", "isolation",
                List.of("report", "enforce"), "report",
                PolicySwitch.Apply.HOT,
                "Mixin handler 抹除：只清未授权 jar 注入到平台类的 handler$/mixin$ 方法体，"
                        + "平台原方法逐字节不动。",
                Set.of("enforce")));
        defs.add(new PolicySwitch("injectguard", "isolation",
                List.of("report", "deny"), "deny",
                PolicySwitch.Apply.HOT,
                "注入 API 守卫：独立基线，不随 mode 降级；默认 deny 拒绝已识别外来模块，未知模块 fail-open。",
                Set.of()));
        defs.add(new PolicySwitch("fieldguard", "isolation",
                List.of("report", "enforce"), "report",
                PolicySwitch.Apply.HOT,
                "字段写保护：报告/剥除未授权 jar 对 IEventBus、RemovalReason 等字段的写入；"
                        + "我方写入放行。",
                Set.of("enforce")));
        defs.add(new PolicySwitch("libguard", "isolation",
                List.of("report", "deny"), "report",
                PolicySwitch.Apply.HOT,
                "原生库守卫：按哈希黑名单 + 路径子树报告/拒绝外来 DLL；我方 DLL 永远放行。",
                Set.of("deny")));
        defs.add(new PolicySwitch("threadguard", "isolation",
                List.of("off", "report", "interrupt"), "off",
                PolicySwitch.Apply.HOT,
                "线程清理（等效）：对未授权模组线程 interrupt + 打空循环体；"
                        + "绝不 Thread.stop，E4 我方线程永不触碰。",
                Set.of("interrupt")));
        defs.add(new PolicySwitch("daemon", "selfguard",
                List.of("on", "off"), "on",
                PolicySwitch.Apply.RESTART,
                "native 200ms 守护：重断言 JVMTI 锁与注入守卫 hook，只重装自己的；"
                        + "off 需重启才停止守护线程。",
                Set.of()));
        defs.add(new PolicySwitch("renderguard", "isolation",
                List.of("report", "enforce"), "report",
                PolicySwitch.Apply.HOT,
                "渲染层守卫（GDI 等效）：检测 SwapBuffers 外来 overlay，报告或恢复原入口；"
                        + "绝不清屏。",
                Set.of("enforce")));

        SWITCHES = List.copyOf(defs);
        Map<String, PolicySwitch> byId = new LinkedHashMap<>();
        for (PolicySwitch item : SWITCHES) {
            if (byId.put(item.id(), item) != null) {
                throw new IllegalStateException("duplicate policy id: " + item.id());
            }
        }
        BY_ID = Collections.unmodifiableMap(byId);

        Map<String, Map<String, String>> mapping = new LinkedHashMap<>();
        for (String mode : MODES) {
            // 每个档位都显式覆盖所有非 mode 开关：新增开关不会在档位映射里“漏项”。
            Map<String, String> values = new LinkedHashMap<>();
            for (PolicySwitch item : SWITCHES) {
                if ("policy.mode".equals(item.id()) || BASELINE_IDS.contains(item.id())) {
                    continue;
                }
                values.put(item.id(), item.defaultValue());
            }
            if ("defend".equals(mode)) {
                values.put("exitblock", "block");
            } else if ("purge".equals(mode)) {
                values.put("exitblock", "block");
                values.put("pluginguard", "neutralize");
                values.put("seatguard", "strip-foreign");
                values.put("deathtrap.counter", "hollow");
                values.put("contractl2", "block");
                values.put("s3", "enforce");
            }
            // deathtrap.closeall / pluginguard.tier=3 / threadguard=interrupt 不属于任何 mode 默认集合：
            // 必须由用户显式 override，避免切档时意外开启不可逆或全屏关闭能力。
            mapping.put(mode, Collections.unmodifiableMap(values));
        }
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
                "audit", "做什么：装 hook，只记录谁在 attach，全部放行（显式 override 才用）。"
                        + "什么时候用：排查合法 agent 或临时降级。"
                        + "代价：没有拦截能力，只多一份日志。",
                "log", "做什么：识别外来来源并记录，但仍然放行；显式 override 才用。"
                        + "什么时候用：准备升级 block 前，先确认误伤范围。"
                        + "代价：仍然不阻止注入，日志量更大。",
                "block", "做什么：未登记来源直接拒绝（默认基线，不随 mode 降级，需要重启生效）。"
                        + "什么时候用：默认姿态；合法 agent 写进 trust.jsonl 或携带 sskey。"
                        + "代价：误伤时该 agent 会被拒；自检真正失败才降级 audit 并记日志。"));
        valueDocs.put("exitblock", Map.of(
                "off", "做什么：不扫描、不改写任何退出调用点。"
                        + "什么时候用：排查兼容性问题、或明确不需要这层防护。"
                        + "代价：对手可随时用 System.exit/Runtime.halt 结束进程。",
                "log", "做什么：把调用点改写到桥接，记录后照常执行原退出（默认）。"
                        + "什么时候用：需要证据、又不想改变退出行为。"
                        + "代价：字节已被改写，可能与其它 transformer 冲突。旧值 scan 兼容为 log。",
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
                "on", "做什么：关闭满 N 次后改显示我方提示屏（旧礼让语义，显式 override 才用）。"
                        + "什么时候用：需要回滚到旧提示屏行为。"
                        + "代价：可能停止与对方抢屏。",
                "off", "做什么：永不停止关闭假死亡屏，只保留 ≤1 次/秒限频（默认）。"
                        + "什么时候用：默认姿态。"
                        + "代价：持续消耗，不过度改变正常死亡体验。"));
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
        valueDocs.put("pluginguard.tier", Map.of(
                "1", "做什么：默认档，只启用现有 report/neutralize 点名处置，不做准入制拦截。"
                        + "什么时候用：日常运行。"
                        + "代价：不认识的 mods jar 不会被主动处理。",
                "2", "做什么：保留点名处置，并加强审计（记录所有未授权 jar 的类/服务/事件证据）。"
                        + "什么时候用：准备开启第三档前先看清影响面。"
                        + "代价：日志量增加，仍不主动拦截。",
                "3", "做什么：准入制全向量拦截，mods/ 下未白名单 jar 立即在内存中打空、拒绝后续接入、"
                        + "摘除席位并拦截其事件/注入/渲染入口。"
                        + "什么时候用：只在你确认接受“可能误伤所有未点名模组”时。"
                        + "代价：V1 已 hollow 的类在本次进程内不可还原；重启完全恢复；只对本次进程生效。"));
        valueDocs.put("learn", Map.of(
                "off", "做什么：停止新的准入学习/拦截调度，已在内存里改过的类不还原。"
                        + "什么时候用：现场止损、排查误伤。"
                        + "代价：新出现的未授权 jar 不再被自动处理。",
                "auto", "做什么：默认；只在 pluginguard.tier=3 时参与准入判定。"
                        + "什么时候用：绝大多数情况。"
                        + "代价：tier<3 时完全不动作。",
                "on", "做什么：显式开启学习调度；仍只在 tier=3 时执行准入拦截。"
                        + "什么时候用：需要把“学习”状态写进审计记录时。"
                        + "代价：日志更多；不会绕过 tier=3 的准入前提。"));
        valueDocs.put("deathtrap.closeall", Map.of(
                "off", "做什么：不启用无条件关屏；假死屏仍按 P1 判据处理（默认）。"
                        + "什么时候用：日常运行。"
                        + "代价：对手换新类名/新行为时仍可能卡屏，需要 panic。",
                "on", "做什么：每个 client tick 只要 screen 非空就直接写字段关屏，无视白名单/TTL/血量/判据。"
                        + "什么时候用：屏被彻底钉死、P1 判据失效的紧急现场。"
                        + "代价：背包/暂停/聊天/标题都打不开；HUD 会常驻提示；关掉开关立即恢复。"));
        valueDocs.put("deathtrap.panic", Map.of(
                "on", "做什么：允许 RSHIFT+RCTRL+F9（可改键）触发 hardClose + 消费按键（默认）。"
                        + "什么时候用：任何需要从被钉住的屏里脱身的场景。"
                        + "代价：组合键可能与其它软件冲突。",
                "off", "做什么：关闭键盘 panic 入口，不消费组合键。"
                        + "什么时候用：排查按键冲突。"
                        + "代价：屏被钉死时只能靠 closeall 或重启。"));
        valueDocs.put("jvmtilock.mode", Map.of(
                "off", "做什么：不锁 JVMTI 槽位。"
                        + "什么时候用：与其它 JVMTI agent 联调、确认冲突时。"
                        + "代价：对手可直接改类字节，完全不可见。",
                "report", "做什么：锁全表但只记录未豁免调用，仍返回成功（显式 override 才用）。"
                        + "什么时候用：先观察谁在用 JVMTI。"
                        + "代价：只留证据，不阻止。",
                "silent", "做什么：未豁免调用返回错误但不记日志（显式 override 才用）。"
                        + "什么时候用：日志噪声不可接受、且已确认误伤范围。"
                        + "代价：排障时缺少证据。",
                "error", "做什么：未豁免调用返回错误并记 jvmtilock.deny（默认基线，不随 mode 降级）。"
                        + "什么时候用：默认姿态。"
                        + "代价：会影响其它合法 agent；豁免只保我们自己。"));
        valueDocs.put("serviceGuard", Map.of(
                "report", "做什么：每 5s 检查 ITS/LPS 服务表，只报告未授权条目（默认）。"
                        + "什么时候用：先观察谁在抢席位。"
                        + "代价：不阻止抢跑。",
                "enforce", "做什么：剔除未授权 jar 的 ITS/LPS 条目，保留 E1–E7 与 FML/Mixin/AT；"
                        + "被反复摘时退避 5s→15s→60s。"
                        + "什么时候用：确认席位被抢。"
                        + "代价：是消耗战；可能影响依赖该 provider 的模组。"));
        valueDocs.put("eventgate", Map.of(
                "report", "做什么：统计未授权监听器的事件调用，不跳过（默认）。"
                        + "什么时候用：先看事件热路径。"
                        + "代价：不阻止事件处理。",
                "enforce", "做什么：按 handler 所属 jar 跳过未授权监听器；E1–E7 无条件放行。"
                        + "什么时候用：确认对手用事件总线。"
                        + "代价：可能跳过合法模组的监听器。"));
        valueDocs.put("mixinguard", Map.of(
                "report", "做什么：统计未授权 jar 注入到平台类的 handler$/mixin$ 方法，不改字节（默认）。"
                        + "什么时候用：先确认注入面。"
                        + "代价：不阻止注入。",
                "enforce", "做什么：只清未授权 handler 的方法体；平台原方法逐字节不动。"
                        + "什么时候用：确认对手用 Mixin。"
                        + "代价：只对本次进程生效；对手可重注入。"));
        valueDocs.put("injectguard", Map.of(
                "report", "做什么：记录对 Instrumentation/attach/GetEnv 等注入入口的调用（显式 override 才用）。"
                        + "什么时候用：先建立调用者清单。"
                        + "代价：不阻止注入。",
                "deny", "做什么：拒绝已识别外来模块的注入调用；未知模块 fail-open 并记 injectguard.unknown（默认基线，不随 mode 降级）。"
                        + "什么时候用：默认姿态。"
                        + "代价：可能拒绝合法工具。"));
        valueDocs.put("fieldguard", Map.of(
                "report", "做什么：统计未授权 jar 对 IEventBus/RemovalReason 等字段的写入（默认）。"
                        + "什么时候用：先看谁在改字段。"
                        + "代价：不阻止写入。",
                "enforce", "做什么：剥除未授权 PUTFIELD；我方写入放行。"
                        + "什么时候用：确认字段被投毒。"
                        + "代价：可能改变对手功能；只对本次进程生效。"));
        valueDocs.put("libguard", Map.of(
                "report", "做什么：只报告命中哈希黑名单/路径子树的外来 DLL（默认）。"
                        + "什么时候用：先看加载面。"
                        + "代价：不阻止加载。",
                "deny", "做什么：拒绝黑名单 DLL；我方 DLL 白名单永远放行。"
                        + "什么时候用：确认原生层被利用。"
                        + "代价：黑名单之外的新样本仍可能漏过。"));
        valueDocs.put("threadguard", Map.of(
                "off", "做什么：不碰外来模组线程（默认）。"
                        + "什么时候用：日常运行。"
                        + "代价：对手线程继续运行。",
                "report", "做什么：只统计尝试清理的线程，不动作。"
                        + "什么时候用：先看线程面。"
                        + "代价：不阻止。",
                "interrupt", "做什么：interrupt + 打空循环体（等效清理），绝不用 Thread.stop；E4 我方线程永不碰。"
                        + "什么时候用：确认对手线程干扰。"
                        + "代价：对手可重建线程，是消耗战。"));
        valueDocs.put("daemon", Map.of(
                "on", "做什么：native 每 200ms 重断言 JVMTI 锁与注入守卫 hook，只重装自己的（默认）。"
                        + "什么时候用：绝大多数情况。"
                        + "代价：极低常数开销。",
                "off", "做什么：停止重断言；需要重启。"
                        + "什么时候用：与其它 native agent 冲突时。"
                        + "代价：hook 被摘后不会自动恢复。"));
        valueDocs.put("renderguard", Map.of(
                "report", "做什么：检测 SwapBuffers 外来 overlay/hook，只记录（默认）。"
                        + "什么时候用：先看渲染面。"
                        + "代价：不阻止覆盖。",
                "enforce", "做什么：恢复原入口；绝不清屏。"
                        + "什么时候用：确认对手用 overlay 遮挡。"
                        + "代价：可能影响合法渲染模组；只对本次进程生效。"));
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
        scopeDocs.put("pluginguard.tier", "管 mods/ 下未白名单 jar 的准入制全向量拦截；"
                + "不管平台类自身方法体，也不管白名单 W1/W2/W3。");
        scopeDocs.put("learn", "管第三档准入扫描/处置调度；不管 tier 阈值，也不还原已 hollow 的类。");
        scopeDocs.put("deathtrap.closeall", "管无条件关屏；不管 HUD，也不改 P1 判据本身。");
        scopeDocs.put("deathtrap.panic", "管键盘 panic 入口；不管 closeall 总闸。");
        scopeDocs.put("jvmtilock.mode", "管 JVMTI 会改变类字节语义的槽位调用；"
                + "不管原生库加载与事件回调内容。");
        scopeDocs.put("serviceGuard", "管 ITS/LPS 服务表条目；不管普通模组类加载。");
        scopeDocs.put("eventgate", "管事件 handler 的调用跳过；不管事件注册本身。");
        scopeDocs.put("mixinguard", "管未授权 jar 注入到平台类的 handler 方法体；"
                + "平台原方法体一个字节不动。");
        scopeDocs.put("injectguard", "管 Instrumentation/attach/GetEnv 注入入口；"
                + "不管 JVMTI 槽位锁。");
        scopeDocs.put("fieldguard", "管未授权 jar 对关键字段的 PUTFIELD；不管我方写入。");
        scopeDocs.put("libguard", "管外来原生库加载；不管 Java 类字节。");
        scopeDocs.put("threadguard", "管未授权模组线程的等效清理；E4 我方线程永不触碰。");
        scopeDocs.put("daemon", "管 native 200ms 重断言；不管 Java 侧策略热加载。");
        scopeDocs.put("renderguard", "管 SwapBuffers 外来 overlay/hook；不管 UI 布局与字体。");
        SCOPE_DOCS = Collections.unmodifiableMap(scopeDocs);

        Map<String, List<String>> modeDocs = new LinkedHashMap<>();
        modeDocs.put("coexist", List.of(
                "做什么：不做主动清除；主动清除档会被强制回落。",
                "会改哪些开关：exitblock=log、pluginguard=report、seatguard=readd-own、selfguard=report；"
                        + "独立基线 attachguard=block、jvmtilock.mode=error、injectguard=deny 不随 mode 变化。",
                "适用场景：首次部署、尚未点名清除目标。",
                "代价：被摘席位/被改写字节时不会自动抢回，只留证据。"));
        modeDocs.put("defend", List.of(
                "做什么：武装拦截退出调用，不主动清除目标。",
                "会改哪些开关：exitblock=block；pluginguard 仍 report、selfguard 仍 report、seatguard 仍 readd-own；"
                        + "独立基线保持 attachguard=block、jvmtilock.mode=error、injectguard=deny。",
                "适用场景：确认存在退出调用、但还不想清除目标。",
                "代价：可能误伤合法的模组退出路径；restart 项需重启。"));
        modeDocs.put("purge", List.of(
                "做什么：按 pluginguardTargets 点名清除，并武装拦截。",
                "会改哪些开关：pluginguard=neutralize、seatguard=strip-foreign、"
                        + "deathtrap.counter=hollow、contractl2=block、s3=enforce、"
                        + "exitblock=block；selfguard 仍 report；独立基线保持 attachguard=block、"
                        + "jvmtilock.mode=error、injectguard=deny。",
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

    /** 是否为独立拦截基线（不参与 mode 映射，默认不可被模式降级）。 */
    public static boolean isBaseline(String id) {
        return id != null && BASELINE_IDS.contains(id);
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

    /**
     * 启动断言：2.6.0 的保守默认档必须与总表一致。
     *
     * <p>故意把期望值写死在这里（而不是读 {@link #switches()} 再比较自己），
     * 这样“默认值被无意改激进”会在启动期直接暴露。返回不匹配项；空表 = 通过。
     */
    public static List<String> assertDefaults() {
        Map<String, String> expected = new LinkedHashMap<>();
        expected.put("policy.mode", "coexist");
        expected.put("attachguard", "block");
        expected.put("exitblock", "log");
        expected.put("pluginguard", "report");
        expected.put("pluginguard.tier", "1");
        expected.put("seatguard", "readd-own");
        expected.put("selfguard", "report");
        expected.put("deathtrap.counter", "report");
        expected.put("deathtrap.yield", "off");
        expected.put("deathtrap.closeall", "off");
        expected.put("contractl2", "dryrun");
        expected.put("s3", "dryrun");
        expected.put("dispatch", "off");
        expected.put("learn", "auto");
        expected.put("jvmtilock.mode", "error");
        expected.put("serviceGuard", "report");
        expected.put("eventgate", "report");
        expected.put("mixinguard", "report");
        expected.put("injectguard", "deny");
        expected.put("fieldguard", "report");
        expected.put("libguard", "report");
        expected.put("threadguard", "off");
        expected.put("daemon", "on");
        expected.put("renderguard", "report");
        List<String> problems = new ArrayList<>();
        for (Map.Entry<String, String> entry : expected.entrySet()) {
            PolicySwitch item = BY_ID.get(entry.getKey());
            if (item == null) {
                problems.add("missing:" + entry.getKey());
            } else if (!entry.getValue().equals(item.defaultValue())) {
                problems.add(entry.getKey() + ": expected=" + entry.getValue()
                        + " actual=" + item.defaultValue());
            }
        }
        // 独立基线不得出现在任何 mode 映射中，也不得被 mode 预设降级。
        for (String mode : MODES) {
            Map<String, String> map = modeMap(mode);
            for (String id : BASELINE_IDS) {
                if (map.containsKey(id)) {
                    problems.add(id + ": baseline-in-mode:" + mode);
                }
            }
        }
        return List.copyOf(problems);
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
