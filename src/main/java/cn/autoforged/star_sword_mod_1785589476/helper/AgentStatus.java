package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks;
import cn.autoforged.star_sword_mod_1785589476.agent.HybridChannelPolicy;
import cn.autoforged.star_sword_mod_1785589476.agent.NativeChannel;
import cn.autoforged.star_sword_mod_1785589476.hijack.authority.ForeignChannelGuard;
import cn.autoforged.star_sword_mod_1785589476.hijack.authority.HealthAuthority;
import cn.autoforged.star_sword_mod_1785589476.hijack.authority.HealthDataItemInstaller;
import cn.autoforged.star_sword_mod_1785589476.mixinmon.MixinFailureRegistry;
import cn.autoforged.star_sword_mod_1785589476.mixinmon.MixinProbe;
import net.minecraft.server.level.ServerPlayer;

import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;

/**
 * 方法层防御的“失败可见性”。
 *
 * <p>best-effort 的最大风险不是恢复不了，而是<b>恢复不了却没人知道</b>。这里把方法层的运行状态
 * 归纳成这几档（另有独立的“通道”维度 {@link Channel}：java agent / native JVMTI / none）：
 *
 * <ul>
 *   <li>{@link State#NOT_ATTACHED}：agent 根本没附加，不做停滞判定。</li>
 *   <li>{@link State#OBSERVE_ONLY}：附加了但运行在 {@code probe} / {@code guard}，本层不注入字节码，
 *       钩子计数本来就不会增长 —— 不能按停滞判据降级。</li>
 *   <li>{@link State#ACTIVE}：{@code getHealth} 注入的钩子计数在增长，方法层防御有效。</li>
 *   <li>{@link State#DEGRADED}：计数连续 {@value #DEGRADED_AFTER_SAMPLES} 秒不增长 —— 方法被
 *       别人持续覆盖，watchdog 还在尝试恢复。此状态下数据层（写侧闸门/观察者广播/发包过滤）
 *       仍然生效。</li>
 *   <li>{@link State#FAILED}：持续 {@value #FAILED_AFTER_SAMPLES} 秒不增长，判定恢复失败。</li>
 *   <li>{@link State#NATIVE_ACTIVE}：native 通道（JVMTI 原生 agent）已就绪且<b>没有</b> Java 钩子
 *       （native-only，仅反腐蚀），Java 钩子计数不适用（不做事停滞判定，避免误报"未附加/降级"）。</li>
 * </ul>
 *
 * <p><b>混合通道</b>：native 与 java 钩子是叠加关系。native 成功后再追加 java helper 时，通道仍上报
 * {@link Channel#NATIVE}（反腐蚀已由原生侧接管），但同时 {@link #reportHooks(boolean)} 标记
 * {@code hooksActive=true}——此时状态机/覆盖率/方法层心跳都<b>继续按 Java 钩子对账</b>（见
 * {@link HybridChannelPolicy#reconcilesJavaHooks}），{@code /starsword agent status} 显示
 * "NATIVE + Java 钩子"。
 *
 * <p>状态变化<b>只写日志，不向聊天栏播报</b>（有 {@link #NOTICE_COOLDOWN_MS} 冷却，避免拉锯时刷日志）。
 * 玩家侧的可见入口是命令 {@code /starsword scope}：由玩家主动查询当前生效范围，
 * 而不是进服就被系统消息刷屏。
 * {@code /starsword agent status} 输出同一份快照。
 */
// [DEFENSE-MARK] 诊断：方法层防御的运行状态（NOT_ATTACHED / OBSERVE_ONLY / ACTIVE / DEGRADED / FAILED / NATIVE_ACTIVE）。
public final class AgentStatus {

    public enum State {
        /** 还没收到 agent 的就绪信号：方法层根本没启用，不做停滞判定。 */
        NOT_ATTACHED,
        /**
         * agent 附加了，但运行在只观测不注入的模式（{@code probe}）或哨兵模式（{@code guard}）：
         * 钩子计数本来就不会增长，<b>不能</b>按停滞判据降级。
         */
        OBSERVE_ONLY,
        ACTIVE,
        DEGRADED,
        FAILED,
        /**
         * native 通道（JVMTI 原生 agent）已就绪：方法层由原生 agent 接管字节码，
         * <b>Java 侧的钩子计数不适用</b>（原生补丁不经过 Java 注入的钩子），所以这里只上报通道状态、
         * 不做停滞判定，避免把"正常工作的 native 通道"误报成"未附加/降级"。
         */
        NATIVE_ACTIVE
    }

    /** 方法层当前实际可用的通道（由 {@code PocAgentBootstrap} 安装后上报）。 */
    public enum Channel {
        /** 还没上报（安装尚未发生，或老版本没有该维度）。 */
        UNKNOWN,
        /** 两条通道都没装成。 */
        NONE,
        /** 现有 java agent 通道（{@code java.lang.instrument}，自附加 jar）。 */
        JAVA,
        /** native 通道（JVMTI 原生 agent，外部进程 attach + {@code loadAgentPath}）。 */
        NATIVE
    }

    /**
     * 进场方式（EntryMode）：我方方法层通道是<b>怎么</b>进来的。
     *
     * <p>为什么要单独一个维度：通道（{@link Channel}）回答"现在是 native 还是 java"，
     * 进场方式回答"它是不是启动期就进来了"。⑩ 的 attach 守卫只拦运行期
     * {@code Agent_OnAttach}，启动期走 {@code Agent_OnLoad}（此时守卫还不存在）——
     * ⑩ 之后启动期是唯一可靠入口，所以这条事实必须能从 {@code /starsword agent status} 读到。
     *
     * <p>识别依据只用已有信息（不新增 JVMTI 调用）：
     * <ul>
     *   <li>agent 侧在 premain/agentmain 入口把自己的判断写进系统属性
     *       {@value #PROP_AGENT_ENTRY}（{@code StarSwordAgent}）；</li>
     *   <li>模组侧补充读 {@code RuntimeMXBean.getInputArguments()}，识别"只有
     *       {@code -agentpath}、没有 java agent"的纯启动期 native 形态；</li>
     *   <li>档 5 进程内自附加由 {@code PocAgentBootstrap} 显式上报。</li>
     * </ul>
     */
    public enum EntryMode {
        /** 启动期 {@code -agentpath}（或 premain 的 {@code nativeattach=}）：native 在应用类加载前就位。 */
        STARTUP_AGENTPATH,
        /** 启动期 {@code -javaagent}，未请求 native 早附加。 */
        STARTUP_JAVAAGENT,
        /** 3-0：ITS/ITDS 服务层 T-1 helper 预启动（不要求启动器参数；早于 mod 发现）。 */
        EARLY_PRESTART,
        /** 运行期外部 helper attach（上一版默认路径）。 */
        RUNTIME_ATTACH,
        /** 档 5：游戏进程内 {@code VirtualMachine.attach(self)}（需要 {@code -Djdk.attach.allowAttachSelf=true}）。 */
        SELF_ATTACH,
        /** 无法判断（老版本 agent / 没拿到任何进场事实）。 */
        UNKNOWN
    }

    /**
     * agent 侧写入的进场事实（{@code StarSwordAgent} 在 init 成功后设置）。
     * 值与 {@link EntryMode} 同名；{@code STARTUP_AGENTPATH}/{@code STARTUP_JAVAAGENT}/{@code RUNTIME_ATTACH}。
     */
    public static final String PROP_AGENT_ENTRY = "star_sword.agent.entry";

    /** agent 侧写入的"已初始化完成"事实（模组侧据此补一次 {@code AgentHooks.reportAttached()}）。 */
    public static final String PROP_AGENT_ATTACHED = "star_sword.agent.attached";

    /** agent 侧写入的运行模式（BRIDGE / PROBE / GUARD / PATCH / NATIVE / RECLAIM）。 */
    public static final String PROP_AGENT_MODE = "star_sword.agent.mode";

    /**
     * 方法层/通道的<b>结构化失效原因</b>（A4：不把"被挡"报成"没装"）。
     *
     * <p>老版本 agent 不上报原因时，{@link #reportChannel} 把原因记为
     * {@link #UNKNOWN}，展示与退出码语义保持兼容；{@code /starsword agent status}
     * 会输出 {@code 失败原因: <枚举>（<说明>）exit=<n>}，没有失败时该行省略。
     */
    public enum FailureReason {
        /** 没有失败。 */
        NONE("无失败"),
        /** 找不到可附加的 agent jar（内嵌资源缺失，或显式路径不存在）。 */
        NO_AGENT_JAR("未找到可附加的 agent jar（内嵌资源缺失或显式路径不存在）"),
        /** attach helper 进程 / Java 运行时缺失。 */
        HELPER_MISSING("attach helper 进程或 Java 运行时缺失"),
        /**
         * helper 在硬上限内没有返回，已被 {@code destroyForcibly} 清理。
         *
         * <p>与 {@link #LOAD_LIB_FAILED}/{@link #ATTACH_DENIED} 分开：这两种是 "attach 试过并失败"，
         * 本项是 "attach 进程根本没给出结果"。分开后 {@code agent status} 能直接回答
         * "是 helper 卡住还是 attach 被拒"，不会再把超时归进笼统的 UNKNOWN。
         */
        HELPER_TIMEOUT("attach helper 在硬上限内未返回（已强杀）"),
        /** {@code jdk.attach} 缺失，或自附加被运行时禁止。 */
        ATTACH_DENIED("jdk.attach 缺失或自附加被禁止"),
        /** 原生库 / java agent 加载失败（含 Agent_OnAttach 返回非 0）。 */
        LOAD_LIB_FAILED("原生库或 agent 加载失败"),
        /** native 侧 {@code GetEnv} 失败 / helper exit=10：JVMTI 环境被拒绝或阻断。 */
        BLOCKED_BY_JVMTI("JVMTI GetEnv 被拒绝或被外部阻断（native exit=10）"),
        /** 没有原生库，或当前平台不支持 native 通道。 */
        NATIVE_LIB_MISSING("未找到原生库或当前平台不支持 native 通道"),
        /** 运行者显式指定的原生库路径不存在（与"搜不到"分开：这是明确的配置错误）。 */
        NATIVE_LIB_NOT_FOUND("显式指定的原生库路径不存在"),
        /** native 已就绪，但追加 Java 钩子（功能层注入）失败。 */
        HOOKS_APPEND_FAILED("native 已就绪，但追加 Java 钩子失败"),
        /** 我方 transformer 实例已不在 {@code Instrumentation} 列表里。 */
        TRANSFORMER_REMOVED("我方 transformer 已不在 Instrumentation 列表中"),
        /** 我方 transformer 还在，但注入被后续 transformer / redefine 覆盖。 */
        INJECTION_OVERWRITTEN("我方注入被后续 transformer 或 redefine 覆盖"),
        /**
         * reclaim 达到上限（{@code reclaimmax}）后对手仍持续创建更晚的 JPLIS 环境。
         *
         * <p>语义：JVMTI 的 {@code ClassFileLoadHook} 按环境创建顺序回调，对手每次后附加都会
         * 排到我方新环境之后；继续"再挂一个环境"不可赢，故停止 reclaim（只保留 retransform）。
         */
        RECLAIM_EXHAUSTED("对手环境持续晚于我方，链尾重挂达到上限仍不可赢"),
        /**
         * 我方关键类方法被改成默认返回（"软空壳"）。
         *
         * <p>由 {@link InvariantFacts#keyMethodBody()} 的首次采样基线比对得出：正常时是固定的
         * {@code rawState=true;agentHooks=...}，整类被掏空后会变成 {@code false}/{@code null}。
         * 与 {@code NOT_ATTACHED}（根本没附加、方法体没被动过）是两回事；这里只报状态，
         * <b>不自动写回</b>（自动恢复留到后续评估）。
         */
        CLASS_SHELLED("我方关键类方法被改成默认返回（软空壳；agent 可能已附加）"),
        /**
         * L0 行为探针判定"共享契约的语义被替换"（例如 {@code getHealth} 返回常量、
         * {@code hurt} 被无条件取消）。
         *
         * <p>与上面的"我方注入被摘"是<b>不同维度</b>：{@code INJECTION_OVERWRITTEN} 说的是
         * "我们的调用点没了"，这里说的是"原版方法的语义变了"——后者可能发生在我们的调用点
         * 还在的情况下（对手保留锚点、改行为）。<b>只上报，不处置</b>（处置是 ⑧ 的 L2）。
         * 明细项见 {@code /starsword agent status} 的 {@code 契约异常:} 行。
         */
        SEMANTIC_REPLACED("共享契约语义被替换（L0 行为探针判定；只上报不处置）"),
        /** 未分类失败：保留原始 exit 供排查，不假装成功。 */
        UNKNOWN("未分类失败（保留原始 exit 供排查）");

        private final String description;

        FailureReason(String description) {
            this.description = description;
        }

        /** 给 {@code /starsword agent status} 显示的一句中文说明。 */
        public String description() {
            return description;
        }

        /** 按名字解析；agent 侧只传字符串（跨类加载器），未知/空值回落 {@link #UNKNOWN}。 */
        public static FailureReason byName(String name) {
            if (name == null || name.isBlank()) {
                return UNKNOWN;
            }
            try {
                return valueOf(name.trim().toUpperCase(java.util.Locale.ROOT));
            } catch (IllegalArgumentException ignored) {
                return UNKNOWN;
            }
        }
    }

    /** 采样间隔（tick）。20 tick = 1 秒。 */
    private static final int SAMPLE_TICKS = 20;

    /** 连续多少个采样看不到钩子计数增长就降级（3 秒）。 */
    private static final int DEGRADED_AFTER_SAMPLES = 3;

    /** 连续多少个采样看不到增长就判定失败（120 秒）。 */
    private static final int FAILED_AFTER_SAMPLES = 120;

    /** 两次播报之间的最小间隔（毫秒）。 */
    private static final long NOTICE_COOLDOWN_MS = 60_000L;

    private static volatile State state = State.NOT_ATTACHED;
    private static long lastHookValue = -1L;
    private static int stalledSamples;
    private static long degradedSince;
    private static long lastNoticeAt;
    private static int lastSampleTick = Integer.MIN_VALUE;

    /** 方法层实际通道（{@code PocAgentBootstrap} 上报）。 */
    private static volatile Channel channel = Channel.UNKNOWN;
    /**
     * Java 钩子（{@code java.lang.instrument} agent）是否已附加。
     *
     * <p>native-only（仅反腐蚀）时为 {@code false}；native 成功后追加 java 钩子、或纯 java 通道时为
     * {@code true}。混合通道下状态机/覆盖率/心跳必须按"有 Java 钩子"继续对账。
     */
    private static volatile boolean hooksActive;
    /** 通道的补充说明（原生库名 / 失败阶段等），可能为空。 */
    private static volatile String channelDetail = "";
    /** 通道状态最后一次更新时间（毫秒）。 */
    private static volatile long channelAt;

    /** 没有 exit 可报时的哨兵值。 */
    public static final int NO_EXIT = Integer.MIN_VALUE;

    /** 结构化失效原因；{@link FailureReason#NONE} = 没有失败。 */
    private static volatile FailureReason failureReason = FailureReason.NONE;
    /** 失效原因的补充说明（可空）。 */
    private static volatile String failureDetail = "";
    /** 失败时保留的原始 exit；{@link #NO_EXIT} = 没有 exit 可报。 */
    private static volatile int failureExit = NO_EXIT;

    /** 关键方法体指纹的首次采样基线；{@code null} = 还没采到有效值。 */
    private static volatile String keyMethodBaseline;

    /** 当前是否已判定为 CLASS_SHELLED（用于只上报一次、恢复时清因）。 */
    private static volatile boolean classShelled;

    /** 模组侧显式上报的进场方式（档 5 自附加 / 运行期 attach）；{@code null} = 还没上报。 */
    private static volatile EntryMode reportedEntryMode;
    /** 进场方式的补充说明（写日志/展示用）。 */
    private static volatile String entryModeDetail = "";
    /** 进场方式最后一次上报时间（毫秒）；0 = 还没上报。 */
    private static volatile long entryModeAt;
    /** 启动期进场识别缓存（{@code RuntimeMXBean} 的输入参数在进程生命周期内不变）。 */
    private static volatile NativeChannel.StartupEntry startupEntryCache;

    private AgentStatus() {
    }

    /**
     * 由 {@code PocAgentBootstrap} 在通道安装结束后上报（native / java / none）。
     *
     * <p>这是"失败可见性"的关键一环：{@code /starsword agent status} 必须能回答
     * "现在到底走的是哪条通道、为什么没走成"，而不是只显示一个模糊的"未附加"。
     *
     * <p>native 通道还要在这里**立即**把状态设为 {@link State#NATIVE_ACTIVE}：状态机的 tick 入口
     * 是"每个服务端玩家 tick"，而专用服在没人上线时根本不会 tick——只在 tick 里迁移状态会让
     * `/starsword agent status` 显示"未附加"（2026-12-08 真机测试发现）。
     */
    public static void reportChannel(Channel next, String detail) {
        Channel previous = channel;
        channel = next == null ? Channel.UNKNOWN : next;
        // java 通道本身就意味着 Java 钩子已附加；native 通道先按 native-only 记录，
        // 追加 java helper 成功后再由 reportHooks(true) 升级为混合通道。
        hooksActive = channel == Channel.JAVA;
        channelDetail = detail == null ? "" : detail;
        channelAt = System.currentTimeMillis();
        // 通道成功就清掉旧失败；通道失败但调用方没给原因（老版本 agent）时记 UNKNOWN，
        // 绝不显示成"没有失败"。结构化原因由紧随其后的 reportFailure 覆盖。
        if (channel == Channel.NONE || channel == Channel.UNKNOWN) {
            if (failureReason == FailureReason.NONE) {
                failureReason = FailureReason.UNKNOWN;
            }
        } else {
            clearFailure();
        }
        if (channel == Channel.NATIVE) {
            // native-only 时 Java 钩子计数不适用：立刻进入 NATIVE_ACTIVE，不等玩家 tick。
            // （若随后 reportHooks(true) 把混合通道标记上，状态会切回 Java 钩子对账。）
            state = State.NATIVE_ACTIVE;
            lastHookValue = -1L;
            stalledSamples = 0;
            ModLog.log(ModLog.AGENT, "方法层状态 -> NATIVE_ACTIVE"
                    + (channelDetail.isEmpty() ? "" : "（" + channelDetail + "）")
                    + "：字节码由 JVMTI 原生 agent 接管（Java 钩子计数不适用）");
        }
        if (previous == channel) {
            return;
        }
        ModLog.log(ModLog.AGENT, "方法层通道 " + previous + " -> " + channel
                + (channelDetail.isEmpty() ? "" : "（" + channelDetail + "）"));
    }

    /** 通道成功/恢复时清空失败原因；{@link #reportChannel} 与 CLASS_SHELLED 恢复共用。 */
    private static void clearFailure() {
        failureReason = FailureReason.NONE;
        failureDetail = "";
        failureExit = NO_EXIT;
    }

    /**
     * 记录结构化失效原因（不改变通道/状态机；调用方通常先 {@link #reportChannel} 报通道）。
     *
     * <p>这样 agent 侧运行期上报的 tamper 原因（{@code TRANSFORMER_REMOVED} /
     * {@code INJECTION_OVERWRITTEN}）也能复用同一份展示，而不会把一条正常的 native 通道
     * 误改成"未附加"。
     */
    public static void reportFailure(FailureReason reason, String detail) {
        reportFailure(reason, detail, NO_EXIT);
    }

    /** 同 {@link #reportFailure(FailureReason, String)}，并保留 helper 的原始 exit。 */
    public static void reportFailure(FailureReason reason, String detail, int exit) {
        FailureReason next = reason == null || reason == FailureReason.NONE
                ? FailureReason.UNKNOWN : reason;
        failureReason = next;
        failureDetail = detail == null ? "" : detail;
        failureExit = exit;
        ModLog.log(ModLog.AGENT, "方法层失败原因 -> " + next
                + (exit == NO_EXIT ? "" : " exit=" + exit)
                + (failureDetail.isEmpty() ? "" : "：" + failureDetail));
    }

    /** 当前记录的结构化失效原因；没有失败时为 {@link FailureReason#NONE}。 */
    public static FailureReason failureReason() {
        FailureReason recorded = failureReason;
        if (recorded != FailureReason.NONE) {
            return recorded;
        }
        // agent 运行期上报的 tamper 原因只到 AgentHooks（不反向依赖本类），这里按名字合并。
        String tamperReason = AgentHooks.lastTamperReason();
        if (!tamperReason.isBlank()) {
            return FailureReason.byName(tamperReason);
        }
        // L0 行为探针：语义被替换是独立维度（注入可能还在），因此单独占一个原因名。
        // 只上报，不处置；明细项见 describe() 的“契约异常:”行。
        if (ContractProbe.abnormalCount() > 0) {
            return FailureReason.SEMANTIC_REPLACED;
        }
        return FailureReason.NONE;
    }

    /** 失效原因明细（可能为空）。 */
    public static String failureDetail() {
        return failureDetail;
    }

    /** 失败时保留的原始 exit；没有时为 {@link #NO_EXIT}。 */
    public static int failureExit() {
        return failureExit;
    }

    /**
     * 上报 Java 钩子（{@code java.lang.instrument} agent）是否已附加。
     *
     * <p>混合通道的关键入口：native 成功后追加 java helper 成功时调用 {@code reportHooks(true)}，
     * 状态从 {@link State#NATIVE_ACTIVE} 升级为按 Java 钩子对账的 {@link State#ACTIVE}；
     * 追加失败时 {@code reportHooks(false)}，保持 native-only（仅反腐蚀）语义。
     */
    public static void reportHooks(boolean active) {
        boolean previous = hooksActive;
        hooksActive = active;
        if (active && channel == Channel.NATIVE) {
            // hybrid：native 反腐蚀 + java 功能注入，恢复 Java 钩子驱动的状态机。
            if (state == State.NATIVE_ACTIVE) {
                state = State.ACTIVE;
            }
            lastHookValue = -1L;
            stalledSamples = 0;
            ModLog.log(ModLog.AGENT, "方法层通道 -> NATIVE + Java 钩子（hybrid：native 反腐蚀 + java 功能注入）");
        } else if (channel == Channel.NATIVE) {
            ModLog.log(ModLog.AGENT, "Java 钩子未附加：native 通道仅反腐蚀（功能层降级）");
        }
        if (previous != active) {
            channelAt = System.currentTimeMillis();
        }
    }

    /** Java 钩子（java.lang.instrument）是否已附加；native-only 时为 {@code false}。 */
    public static boolean hooksActive() {
        return hooksActive;
    }

    /** 是否处于"native 反腐蚀 + java 钩子"的混合通道。 */
    public static boolean hybrid() {
        return channel == Channel.NATIVE && hooksActive;
    }

    /**
     * 由 {@code PocAgentBootstrap} 上报进场方式（档 5 自附加 / 运行期 attach / 启动期）。
     *
     * <p>启动期事实优先于运行期上报：premain 跑在模组类加载之前，若同时存在启动期
     * {@code -agentpath} 和模组自己的 helper attach，真实进场方式仍是启动期。
     */
    public static void reportEntryMode(EntryMode mode, String detail) {
        if (mode == null) {
            return;
        }
        EntryMode previous = reportedEntryMode;
        reportedEntryMode = mode;
        entryModeDetail = detail == null ? "" : detail;
        entryModeAt = System.currentTimeMillis();
        if (previous != mode) {
            ModLog.log(ModLog.AGENT, "进场方式 -> " + mode
                    + (entryModeDetail.isEmpty() ? "" : "（" + entryModeDetail + "）"));
        }
    }

    /**
     * 当前进场方式（{@link EntryMode}）。只读已有事实，不发起任何 attach / JVMTI 调用。
     *
     * <p>优先级：启动期（agent 属性 / JVM 启动参数）&gt; 模组侧显式上报（自附加 / 运行期）
     * &gt; agent 的 agentmain 属性 &gt; {@link EntryMode#UNKNOWN}。
     */
    public static EntryMode entryMode() {
        String property = System.getProperty(PROP_AGENT_ENTRY, "").trim()
                .toUpperCase(java.util.Locale.ROOT);
        NativeChannel.StartupEntry startup = startupEntry();
        if ("STARTUP_AGENTPATH".equals(property) || startup.nativeAgentpath) {
            return EntryMode.STARTUP_AGENTPATH;
        }
        if ("STARTUP_JAVAAGENT".equals(property) || startup.javaAgent) {
            return EntryMode.STARTUP_JAVAAGENT;
        }
        EntryMode explicit = reportedEntryMode;
        if (explicit == EntryMode.EARLY_PRESTART || explicit == EntryMode.SELF_ATTACH
                || explicit == EntryMode.RUNTIME_ATTACH) {
            return explicit;
        }
        if ("EARLY_PRESTART".equals(property)) {
            return EntryMode.EARLY_PRESTART;
        }
        if ("RUNTIME_ATTACH".equals(property)) {
            return EntryMode.RUNTIME_ATTACH;
        }
        return explicit == null ? EntryMode.UNKNOWN : explicit;
    }

    /** 进场方式的补充说明（可能为空）。 */
    public static String entryModeDetail() {
        return entryModeDetail;
    }

    /** 启动期进场识别：JVM 启动参数在进程内不变，只读一次。 */
    private static NativeChannel.StartupEntry startupEntry() {
        NativeChannel.StartupEntry cached = startupEntryCache;
        if (cached == null) {
            cached = NativeChannel.startupEntry();
            startupEntryCache = cached;
        }
        return cached;
    }

    /** 当前方法层通道。 */
    public static Channel channel() {
        return channel;
    }

    /** 当前通道的补充说明（可能为空）。 */
    public static String channelDetail() {
        return channelDetail;
    }

    /**
     * 对外可见的<b>有效状态</b>：只有 native-only（仅反腐蚀、无 Java 钩子）时才固定上报
     * {@link State#NATIVE_ACTIVE}；混合通道（native + Java 钩子）按 Java 钩子状态机上报。
     */
    private static State effectiveState() {
        return HybridChannelPolicy.nativeOnly(channel == Channel.NATIVE, hooksActive)
                ? State.NATIVE_ACTIVE : state;
    }

    /** 每个服务端玩家 tick 调用；内部按 {@link #SAMPLE_TICKS} 降采样。 */
    // [DEFENSE-MARK] 诊断：降采样读取钩子计数并维护状态机。
    public static void tick(ServerPlayer player) {
        if (player == null || player.level().isClientSide) {
            return;
        }
        int tick = player.tickCount;
        if (lastSampleTick != Integer.MIN_VALUE && tick - lastSampleTick < SAMPLE_TICKS) {
            return;
        }
        lastSampleTick = tick;

        // 通道健康：复用这 1 秒降采样时机，不新增 tick 回调。只读事实、只报状态，不自动修。
        sampleKeyMethodBody();

        // native-only（仅反腐蚀）：方法层由原生 agent 接管，Java 侧钩子计数不适用（不注入 Java 字节码，
        // 钩子自然不会涨）。这条分支必须在"未附加"判定之前，否则会把正常工作的 native 通道
        // 误报成"agent 未附加"。
        // 混合通道（native + Java 钩子）不在此返回：继续按 Java 钩子计数做 ACTIVE/DEGRADED/FAILED 判定。
        if (HybridChannelPolicy.nativeOnly(channel == Channel.NATIVE, hooksActive)) {
            lastHookValue = -1L;
            stalledSamples = 0;
            transition(State.NATIVE_ACTIVE, player);
            return;
        }

        if (!AgentHooks.agentAttached()) {
            // 未附加时钩子计数本来就不会增长，不能据此判降级。
            if (state != State.NOT_ATTACHED) {
                state = State.NOT_ATTACHED;
            }
            return;
        }
        if (!AgentHooks.methodLayerInjects()) {
            // probe / guard：transformer 在跑，但一个防御方法都没改，钩子计数必然恒为 0。
            // 这里必须退出停滞统计，否则 3 秒后会把"本来就是只读诊断"播报成全服降级。
            lastHookValue = -1L;
            stalledSamples = 0;
            transition(State.OBSERVE_ONLY, player);
            return;
        }
        if (state == State.NOT_ATTACHED || state == State.OBSERVE_ONLY) {
            state = State.ACTIVE;
        }

        long current = AgentHooks.hookCallCount();
        if (lastHookValue < 0L) {
            lastHookValue = current;
            return;
        }
        if (current > lastHookValue) {
            lastHookValue = current;
            stalledSamples = 0;
            transition(State.ACTIVE, player);
            return;
        }
        stalledSamples++;
        if (stalledSamples >= FAILED_AFTER_SAMPLES) {
            transition(State.FAILED, player);
        } else if (stalledSamples >= DEGRADED_AFTER_SAMPLES) {
            transition(State.DEGRADED, player);
        }
    }

    /**
     * 通道健康采样：首次拿到 {@link InvariantFacts#keyMethodBody()} 记为基线，之后每次比较。
     *
     * <p>不一致 → {@link FailureReason#CLASS_SHELLED}（"方法体被掏空"）；恢复一致 → 清回
     * {@link FailureReason#NONE}。{@code "na"} 表示此刻无法判定（类未加载/反射失败），
     * 既不当基线、也不当漂移，避免把"还没准备好"误报成"被掏空"。
     *
     * <p>只报状态，不写回、不重挂：自动修复留到后续评估。
     */
    private static void sampleKeyMethodBody() {
        String current;
        try {
            current = InvariantFacts.keyMethodBody();
        } catch (Throwable ignored) {
            return;
        }
        if (current == null || "na".equals(current)) {
            return;
        }
        String baseline = keyMethodBaseline;
        if (baseline == null) {
            keyMethodBaseline = current;
            ModLog.log(ModLog.AGENT, "通道健康基线: keyMethodBody=" + current);
            return;
        }
        if (!baseline.equals(current)) {
            if (!classShelled) {
                classShelled = true;
                reportFailure(FailureReason.CLASS_SHELLED,
                        "keyMethodBody 基线=" + baseline + " 当前=" + current);
            }
        } else if (classShelled) {
            classShelled = false;
            if (failureReason == FailureReason.CLASS_SHELLED) {
                clearFailure();
            }
            ModLog.log(ModLog.AGENT, "通道健康恢复: keyMethodBody 回到基线 " + baseline);
        }
    }

    private static void transition(State next, ServerPlayer player) {
        State previous = state;
        if (previous == next) {
            return;
        }
        state = next;
        if (next == State.DEGRADED || next == State.FAILED) {
            degradedSince = System.currentTimeMillis();
        }
        long now = System.currentTimeMillis();
        if (now - lastNoticeAt < NOTICE_COOLDOWN_MS) {
            return;
        }
        lastNoticeAt = now;
        String message = switch (next) {
            case NOT_ATTACHED -> "agent 未附加，方法层防御未启用（数据层防御仍生效）";
            case OBSERVE_ONLY -> "agent 运行在观测模式（" + modeLabel()
                    + "），方法层未注入字节码，数据层防御仍生效";
            case DEGRADED -> "检测到持续字节码覆盖，方法层防御已降级，数据层防御仍生效"
                    + "（写侧闸门/观察者广播/发包过滤不受影响）";
            case FAILED -> "方法层防御恢复失败（持续 " + (stalledSamples * SAMPLE_TICKS / 20)
                    + " 秒），数据层防御仍生效";
            case ACTIVE -> "方法层防御已恢复（钩子计数重新增长）";
            case NATIVE_ACTIVE -> "方法层已由 native 通道接管（JVMTI 原生 agent；"
                    + "Java 钩子计数不适用），数据层防御照常生效";
        };
        ModLog.defense("AgentStatus " + previous + " -> " + next, player, message);
        // 刻意不向聊天栏播报：状态迁移只进日志。玩家侧的可见入口是 /starsword scope，
        // 由玩家主动查询——进服就被系统消息刷屏既打断体验，也容易把"观测模式"读成故障。
    }

    /** agent 上报的模式名，人类可读形式（未上报时说明是老版本 agent）。 */
    private static String modeLabel() {
        String mode = AgentHooks.agentMode();
        return mode.isEmpty() ? "模式未上报" : mode;
    }

    /** {@code /starsword agent status} 里最多列出的失败条数。 */
    private static final int MAX_FAILURES_SHOWN = 8;

    /**
     * 状态命令的<b>硬预算</b>：2s。
     *
     * <p>2026-12-12 真机：agent 被禁用时 {@code /starsword agent status} 可能 &gt;60s。原因不是
     * 某一行算得慢，而是快照里混进了"可能永远不返回"的读取（agent 侧文件、桥、日志尾）。
     * 现在整段 build 在独立的 daemon 线程上跑，调用方最多等 {@value #STATUS_BUDGET_MS}ms；
     * 超时就用上一次成功快照（或最小安全快照）+ {@code stale=1}，绝不把 RCON/主线程挂住。
     */
    static final long STATUS_BUDGET_MS = 2_000L;

    /** 上一次成功构建的快照；超时时原样返回（只打 stale 标记，不改数值）。 */
    private static volatile List<String> cachedStatus;
    private static volatile long cachedStatusAt;

    /** {@code /starsword agent status} 的多行输出（2s 硬预算；超时返回缓存 + stale=1）。 */
    // [DEFENSE-MARK] 诊断：状态快照。
    public static List<String> describe() {
        return describe(AgentStatus::buildStatusLines, STATUS_BUDGET_MS);
    }

    /**
     * 带预算与缓存的状态快照（公开给离线反向验证：传入一个"永不返回"的 supplier 即可）。
     *
     * @param work     真正构建快照的读取；允许阻塞，但只会在 daemon 线程上阻塞
     * @param budgetMs 调用方最多等待多久
     */
    public static List<String> describe(java.util.function.Supplier<List<String>> work, long budgetMs) {
        DeathTrapPolicy.StatusBudget.Result result = DeathTrapPolicy.StatusBudget.run(budgetMs, work);
        if (!result.timedOut() && result.lines() != null && !result.lines().isEmpty()) {
            List<String> fresh = List.copyOf(result.lines());
            cachedStatus = fresh;
            cachedStatusAt = System.currentTimeMillis();
            return fresh;
        }
        List<String> base = cachedStatus;
        boolean fromCache = base != null;
        if (!fromCache) {
            base = minimalStatusLines();
        }
        return markStale(base, result.timedOut() ? "timeout" : "error",
                result.tookMs(), fromCache);
    }

    /**
     * 最小安全快照：只读 volatile 字段 / 系统属性，<b>不碰文件、不碰 agent 桥</b>。
     * 首轮就超时（还没有缓存）时用它保证 {@code deathtrap:} 与失败原因仍然先出现。
     */
    private static List<String> minimalStatusLines() {
        List<String> lines = new ArrayList<>();
        lines.add("方法层通道: " + channelLabel()
                + (channelDetail.isEmpty() ? "" : "（" + channelDetail + "）"));
        EntryMode entry = reportedEntryMode == null ? EntryMode.UNKNOWN : reportedEntryMode;
        lines.add("进场方式: " + entry + (entryModeDetail.isEmpty() ? "" : "（" + entryModeDetail + "）"));
        lines.add("deathtrap: " + DeathTrapStats.describe() + " " + DeathTrapGuardMode.describe()
                + " accel=" + deathTrapAccelState());
        // 直接读 volatile 字段，不调用 failureReason()：后者会摸 AgentHooks / ContractProbe，
        // 那些桥在"一侧永不返回"的场景里正是可能阻塞的来源。最小快照只做无阻塞读取。
        FailureReason reason = failureReason;
        if (reason != FailureReason.NONE) {
            lines.add("失败原因: " + reason + "（" + reason.description() + "）exit="
                    + (failureExit == NO_EXIT ? "-" : String.valueOf(failureExit)));
            if (!failureDetail.isEmpty()) {
                lines.add("  - 明细: " + failureDetail);
            }
        }
        lines.add("方法层防御状态: " + effectiveState());
        lines.add("数据层防御: 写侧闸门 / 观察者广播 / 发包过滤 仍生效");
        // 最小快照也要能看到“是不是 premain 先手”，否则超时降级时最关键的时序事实会丢。
        lines.add("policy: order.premain=" + cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime
                .detectOrderPremain());
        // L3 不实现（C）：状态行必须在最小快照里也可见，且不提供任何操作入口。
        lines.add(L3Availability.describe());
        return lines;
    }

    /** 在 {@code deathtrap:} 行就地追加 {@code stale=1}（RCON 单包截断时也能看到）。 */
    private static List<String> markStale(List<String> lines, String why, long tookMs,
                                          boolean fromCache) {
        long ageMs = cachedStatusAt <= 0 ? -1L
                : Math.max(0L, System.currentTimeMillis() - cachedStatusAt);
        return DeathTrapPolicy.StatusBudget.markStale(lines, why, tookMs, ageMs,
                fromCache, STATUS_BUDGET_MS);
    }

    /** 真正构建快照（可能阻塞；只允许从 {@link #describe()} 的 daemon 线程进入）。 */
    private static List<String> buildStatusLines() {
        List<String> lines = new ArrayList<>();
        State effective = effectiveState();
        lines.add("方法层通道: " + channelLabel()
                + (channelDetail.isEmpty() ? "" : "（" + channelDetail + "）")
                + (channelAt > 0 ? " @ " + format(channelAt) : ""));
        EntryMode entry = entryMode();
        lines.add("进场方式: " + entry
                + (entryModeDetail.isEmpty() ? "" : "（" + entryModeDetail + "）")
                + (entryModeAt > 0 ? " @ " + format(entryModeAt) : ""));
        // 放在最前面：RCON 状态输出可能被单包截断，这一行必须稳定可见。
        lines.add("deathtrap: " + DeathTrapStats.describe() + " " + DeathTrapGuardMode.describe()
                + " accel=" + deathTrapAccelState());
        // 2.6.0 P1/P2：trap 集合 + closeall + 5 检查点（客户端类用反射，专用服安全跳过）。
        lines.add("trap: " + counterLine("cn.autoforged.star_sword_mod_1785589476.client.TrapScreenRegistry",
                "describe", "classes=0"));
        String closeAll = policyValue("deathtrap.closeall");
        lines.add("closeall=" + closeAll + " count=" + counterLine(
                "cn.autoforged.star_sword_mod_1785589476.client.FakeDeathScreenGuard",
                "closeAllCount", "0"));
        lines.add("hotkey: " + counterLine(
                "cn.autoforged.star_sword_mod_1785589476.client.HotkeyCheckpoints",
                "describe", "hotkey=unknown"));
        lines.add("admission: " + admissionLine());
        lines.add("guards: " + counterLine(
                "cn.autoforged.star_sword_mod_1785589476.guard.GuardService",
                "statusLine", "guards: unavailable"));
        lines.add("jvmtilock: " + cn.autoforged.star_sword_mod_1785589476.guard.JvmtiLock
                .describe());
        lines.add("injectguard: " + cn.autoforged.star_sword_mod_1785589476.guard.InjectGuard
                .status());
        // 2.5.0：策略档位 + 每个带档位开关 + order.premain/pluginsSeen（唯一映射源 PolicyCatalog）。
        lines.addAll(cn.autoforged.star_sword_mod_1785589476.policy.PolicyStatus.describe(
                cn.autoforged.star_sword_mod_1785589476.policy.PolicyBootstrap.get()));
        // 恢复接线：席位（entry.SeatGuardRuntime）+ 自保护（selfguard.GuardRuntime）+ 当前通道。
        // 只做反射读取，拿不到就显示 unknown，绝不因为某个类还没加载而让整份快照失败。
        lines.add(recoveryLine());
        // P1/P2：进场层事实 + 抢跑者 jar 数（不在 TransformerManager 里，只能静态识别）。
        lines.add("entry: " + cn.autoforged.star_sword_mod_1785589476.entry.EarlyEntryProbe.statusLine());
        lines.add("pluginJars=" + cn.autoforged.star_sword_mod_1785589476.entry.PluginJarScanner
                .publishedPluginsSeen());
        if (entry == EntryMode.RUNTIME_ATTACH) {
            // ⑩（attach 守卫）只会拦运行期 Agent_OnAttach；启动期走 Agent_OnLoad，守卫还不存在。
            lines.add("  建议改为启动期（见 docs/jvmti-native.md §5.10「让启动期生效（推荐）」），不影响当前功能");
        }
        FailureReason reason = failureReason();
        if (reason != FailureReason.NONE) {
            String exit = failureExit == NO_EXIT ? "-" : String.valueOf(failureExit);
            lines.add("失败原因: " + reason + "（" + reason.description() + "）exit=" + exit);
            String detail = failureDetail.isEmpty() && failureReason == FailureReason.NONE
                    ? "agent 自愈检测上报" : failureDetail;
            if (!detail.isEmpty()) {
                lines.add("  - 明细: " + detail);
            }
        }
        String stateHint = effective == State.NATIVE_ACTIVE
                ? "（native 通道；Java 钩子计数不适用）"
                : (hybrid() ? "（hybrid：native 反腐蚀 + Java 钩子）" : "");
        lines.add("方法层防御状态: " + effective + stateHint);
        if (channel == Channel.NATIVE) {
            lines.add("Java 钩子: " + (hooksActive
                    ? "已附加（hybrid：native 反腐蚀 + java 功能注入）"
                    : "未附加（native 仅反腐蚀，功能层降级）"));
        }
        lines.add("  - 最近采样: 钩子计数=" + AgentHooks.hookCallCount()
                + " 停滞采样=" + stalledSamples + " (" + (stalledSamples * SAMPLE_TICKS / 20) + "s)");
        lines.add("  - 重放次数: " + AgentHooks.replayCount()
                + "，最近一次 " + AgentHooks.lastReplayClasses() + " 个类 / "
                + AgentHooks.lastReplayMillis() + "ms"
                + (AgentHooks.lastReplayAt() > 0 ? " @ " + format(AgentHooks.lastReplayAt()) : ""));
        lines.add("  - 篡改次数: " + AgentHooks.tamperCount()
                + (AgentHooks.lastTamperAt() > 0 ? "，最近一次 @ " + format(AgentHooks.lastTamperAt()) : ""));
        if (degradedSince > 0 && effective != State.ACTIVE) {
            lines.add("  - 降级自: " + format(degradedSince));
        }
        lines.add("数据层防御: 写侧闸门 / 观察者广播 / 发包过滤 仍生效");
        lines.add("权威血量存储: " + HealthAuthority.describe()
                + "，已装数据项代理=" + HealthDataItemInstaller.installedCount()
                + "，换装写锁=" + (HealthDataItemInstaller.lockAvailable() ? "可用" : "缺失（退回无锁）"));
        lines.add("同步键: " + syncKeySummary());
        lines.add("Mixin 注入自检: " + MixinFailureRegistry.describe()
                + (MixinProbe.ran() ? "（探针已运行）" : "（探针未运行）"));
        lines.add("注入对账: " + AgentHooks.describeInjectionState());
        String observed = AgentHooks.describeObserved();
        if (!observed.isEmpty()) {
            lines.add("观察规则命中: " + observed);
        }
        lines.add("方法层心跳: " + MethodLayerState.describe());
        lines.add("逐钩子存活: " + HookLiveness.describe());
        lines.add("实体完整性: " + EntityIntegrityProbe.describe());
        String identity = invokeString(PLAYER_IDENTITY_GUARD, "statusLine");
        lines.add("玩家身份: " + (identity.isEmpty() ? "unavailable" : shorten(identity, IDENTITY_LINE_MAX)));
        lines.add("存在性权威: " + ExistenceAuthority.describe());
        // L0（默认开、只观测）：白名单全量行为探针 + 可疑时的字节取证。
        lines.add("契约探针(L0): " + ContractProbe.describe());
        String contractAbnormal = ContractProbe.describeAbnormal();
        if (!contractAbnormal.isEmpty()) {
            lines.add("契约异常: " + contractAbnormal
                    + "（只上报，不处置；处置属于 L2）");
        }
        lines.add("契约取证(L0): " + ContractProbeDump.describe());
        // L3 不实现（C）：只报不可用原因，不显示开关、不提供入口。
        lines.add(L3Availability.describe());
        lines.add("exitblock: " + AgentHooks.describeExitBlock());
        lines.add("attachguard: " + describeAttachGuard());
        // ⓪ 启动完整性：只读、只看"快照时已存在"的 UNKNOWN；不隔离、不阻断 L0/L1/L2。
        lines.add("启动完整性: " + describeStartupIntegrity());
        lines.add("s3: " + describeS3());
        lines.add("闭环指标: " + describeClosureMetrics()
                + "（进程内计数器；不解析日志文件）");
        // L1 的补洞观测点：名册自洽（PlayerList × 存在性权威），复用既有账本，不新增体系。
        lines.add("L1 名册自洽: " + ContractProbe.rosterStatus());
        lines.add("Native字段闸门: " + NativeFieldGuard.describe());
        lines.add("Native冗余触发: " + NativeTickBridge.describe());
        lines.add("防移除链: 统一分型="
                + cn.autoforged.star_sword_mod_1785589476.hijack.ProtectedEntityWatchdog.triageEnabled()
                + " 存在性权威="
                + cn.autoforged.star_sword_mod_1785589476.hijack.ProtectedEntityWatchdog.existenceEnabled()
                + " " + cn.autoforged.star_sword_mod_1785589476.hijack.ProtectedEntityWatchdog.stats());
        lines.add("未知浮点通道: " + ForeignChannelGuard.describe());
        lines.add("外部通道趋势: " + ChannelTrend.describe());
        lines.add("状态锁: " + cn.autoforged.star_sword_mod_1785589476.hijack.authority.VanillaStateLock
                .describe());
        int shown = 0;
        for (MixinFailureRegistry.Failure failure : MixinFailureRegistry.snapshot()) {
            if (shown >= MAX_FAILURES_SHOWN) {
                lines.add("  - …其余 " + (MixinFailureRegistry.size() - shown) + " 条略");
                break;
            }
            shown++;
            lines.add("  - [" + failure.phase() + "] " + failure.summary());
        }
        return lines;
    }

    /** 恢复行里单项文本的硬上限：状态行要短，超长只保留前缀。 */
    private static final int RECOVERY_FIELD_MAX = 80;

    /** 整行恢复摘要的上限（运行时自己会带 contested/tampered，仍需防刷屏）。 */
    private static final int RECOVERY_LINE_MAX = 200;

    /** 席位运行时的全限定名（由 entry 层提供；类可能尚未加载）。 */
    private static final String SEAT_RUNTIME =
            "cn.autoforged.star_sword_mod_1785589476.entry.SeatGuardRuntime";

    /** 自保护运行时的全限定名（由 selfguard 层提供；类可能尚未加载）。 */
    private static final String GUARD_RUNTIME =
            "cn.autoforged.star_sword_mod_1785589476.selfguard.GuardRuntime";

    /** 玩家对象身份守卫（服务端适配层；固定开启、无档位，状态经反射读取）。 */
    private static final String PLAYER_IDENTITY_GUARD =
            "cn.autoforged.star_sword_mod_1785589476.selfguard.identity.PlayerIdentityGuard";

    /** 身份守卫状态行的最大长度。 */
    private static final int IDENTITY_LINE_MAX = 240;

    /**
     * 「恢复接线」状态行（R-EOL-61/62 的可见证据）：
     * <pre>{@code
     * recovery: seat=readd(3)/contested selfguard=restore(2)/report channels=native
     * }</pre>
     *
     * <p>数据来源是<b>反射调用</b>，因为这两层的运行时类与本类不在同一加载时机上
     * （状态命令可能在它们初始化之前就执行）；任何一步拿不到就显示 {@code unknown}，
     * <b>绝不抛异常、绝不把“不知道”写成 ok</b>。语义上 {@code contested} 由被调用方
     * 的 {@code statusLine()} 决定，本类只做透传，不改写成正常态。
     *
     * <p>刻意<b>不</b>放进 {@link #minimalStatusLines()}：最小快照的契约是不加载新类、
     * 不阻塞，而 {@code Class.forName}/{@code Method.invoke} 可能触发类初始化。
     */
    private static String recoveryLine() {
        // 自保护运行时的 statusLine() 就是整行（含 seat/selfguard/channels/contested），
        // 有它就直接透传，避免把两种口径拼成一条自相矛盾的状态。
        String full = invokeString(GUARD_RUNTIME, "statusLine");
        if (!full.isEmpty()) {
            String line = full.startsWith("recovery:") ? full : "recovery: " + full;
            return shorten(line, RECOVERY_LINE_MAX);
        }
        String seat = recoveryField(SEAT_RUNTIME, "statusLine", "heartbeatSeat");
        String self = selfguardToken(invokeString(GUARD_RUNTIME, "recoverySummary"));
        return "recovery: seat=" + seat + " selfguard=" + self
                + " channels=" + channel.name().toLowerCase(java.util.Locale.ROOT);
    }

    /** {@code recoverySummary()} 形如 {@code selfguard=restore(2)/tampered=...}，只取自保护那一段。 */
    private static String selfguardToken(String summary) {
        if (summary.isEmpty()) {
            return "unknown";
        }
        String value = summary;
        if (value.startsWith("selfguard=")) {
            value = value.substring("selfguard=".length());
        }
        int slash = value.indexOf('/');
        if (slash >= 0) {
            value = value.substring(0, slash);
        }
        value = value.trim();
        return value.isEmpty() ? "unknown" : shorten(value, RECOVERY_FIELD_MAX);
    }

    /** 按顺序试多个静态无参方法，返回第一个非空字符串；全失败返回 {@code unknown}。 */
    private static String recoveryField(String className, String... methods) {
        for (String method : methods) {
            String value = invokeString(className, method);
            if (!value.isEmpty()) {
                return shorten(value, RECOVERY_FIELD_MAX);
            }
        }
        return "unknown";
    }

    /**
     * 反射调用 {@code className.method()}（静态、无参），返回值转字符串。
     * 类不存在 / 方法不存在 / 返回非字符串 / 抛任何 Throwable ⇒ 返回空串（由调用方降级）。
     */
    private static String invokeString(String className, String method) {
        try {
            Class<?> type = Class.forName(className, false, AgentStatus.class.getClassLoader());
            java.lang.reflect.Method target = type.getMethod(method);
            Object value = target.invoke(null);
            if (!(value instanceof String text)) {
                return "";
            }
            return text.replace('\r', ' ').replace('\n', ' ').trim();
        } catch (Throwable ignored) {
            // 类未加载/方法签名未定/被调用方内部异常：都只降级成 unknown。
            return "";
        }
    }

    /** 状态行要短：超长截断并加省略号。 */
    private static String shorten(String raw, int max) {
        String value = raw == null ? "" : raw.trim();
        if (value.length() <= max) {
            return value;
        }
        return value.substring(0, max) + "…";
    }

    /**
     * 对外可见的有效状态：native-only 时是 {@link State#NATIVE_ACTIVE}
     * （不依赖玩家 tick，专用服无玩家时也正确）；混合通道下按 Java 钩子状态机。
     */
    public static State state() {
        return effectiveState();
    }

    /** 状态展示用的通道标签：区分 native-only 与 native + Java 钩子（hybrid）。 */
    private static String channelLabel() {
        if (channel == Channel.NATIVE) {
            return hooksActive ? "NATIVE + Java 钩子" : "NATIVE（仅反腐蚀）";
        }
        return channel.name();
    }

    /**
     * 运行态的数据键 id（血量 / 吸收量）。
     *
     * <p><b>这两个数字不是原版常量</b>：Forge 的 {@code SynchedEntityData.defineId} 用的是按继承链
     * 单调递增的池，任何在 {@code Entity}/{@code LivingEntity}/{@code Player} 上多定义几个数据项的模组
     * （含在 {@code <clinit>} 头部插注入的实现）都会把所有后续 id 整体推移。实测环境里血量键是 14、
     * 吸收量是 41，而不是"原版序号"的 9 / 15。代码一律按 accessor 对象比较、从不写字面 id，
     * 但日志和对账必须把真实 id 打出来，否则"id=8 被中和"这种行会被误读成"连血量都清了"。
     */
    private static String syncKeySummary() {
        String health;
        try {
            var accessor = cn.autoforged.star_sword_mod_1785589476.util.ReflectionHelper.healthDataAccessor();
            health = accessor == null ? "未解析" : String.valueOf(accessor.getId());
        } catch (Throwable t) {
            health = "未解析";
        }
        String absorption;
        try {
            int id = cn.autoforged.star_sword_mod_1785589476.hijack.authority.ForeignChannelGuard
                    .absorptionChannelId();
            absorption = id == Integer.MIN_VALUE ? "未解析" : String.valueOf(id);
        } catch (Throwable t) {
            absorption = "未解析";
        }
        return "血量=" + health + " 吸收=" + absorption
                + "（运行态；随其它模组定义的同步项数量变化，不是原版常量）";
    }

    /**
     * ⑩ attachguard 状态行：档位 + native 是否真的武装 + <b>覆盖边界</b>。
     *
     * <p>覆盖边界必须写在用户可见处：本守卫覆盖 Java agent 入口
     * （{@code instrument.dll!Agent_OnAttach}），以及在 GetProcAddress 覆盖点安装成功时
     * 通过 {@code GetProcAddress(..., "Agent_OnAttach")} 解析 native agent 的
     * {@code loadAgentPath}/{@code loadAgentLibrary} 路径。启动期 {@code -agentpath}、
     * 不经 GetProcAddress 的直接调用与进程注入仍<b>不</b>在覆盖内，不能被当成"防所有注入"。
     *
     * <p>{@code trusted=} 是本次启动 trust.jsonl 的可用条目数（运营 allowlist），
     * 不是密码学证明，也不改变 Phase A 的 audit 行为。
     */
    public static String describeAttachGuard() {
        String base = describeAttachGuardBase();
        long trusted = 0L;
        try {
            trusted = Long.parseLong(System.getProperty(
                    "star_sword.attachguard.trusted", "0"));
        } catch (Throwable ignored) {
            trusted = 0L;
        }
        String selfCheck = "unknown";
        try {
            String raw = System.getProperty("star_sword.attachguard.selfcheck");
            if (raw != null && !raw.isBlank()) {
                selfCheck = raw.trim();
            }
        } catch (Throwable ignored) {
            selfCheck = "unknown";
        }
        String covers = "java-agent only; native loadAgentPath/-agentpath NOT covered";
        String statusLine = readAttachGuardStatusLine();
        if (statusLine != null) {
            java.util.regex.Matcher coversMatch = java.util.regex.Pattern
                    .compile("covers=(\\S+)").matcher(statusLine);
            if (coversMatch.find()) {
                String token = coversMatch.group(1);
                if (token.contains("getprocaddr-agent-on-attach")) {
                    covers = "java-agent + native loadAgentPath/loadAgentLibrary via "
                            + "getprocaddr(Agent_OnAttach); native-direct-call-not-covered";
                } else if (token.contains("java-agent-only")) {
                    covers = "java-agent only; native loadAgentPath/-agentpath NOT covered";
                }
            }
        }
        String source = "unknown";
        if (statusLine != null) {
            java.util.regex.Matcher sourceMatch = java.util.regex.Pattern
                    .compile("source=(\\w+)").matcher(statusLine);
            if (sourceMatch.find()) {
                source = sourceMatch.group(1);
            }
        }
        return base
                + " (" + "covers=" + covers + ")"
                + "; source=" + source
                + "; trusted=" + trusted
                + "; selfcheck=" + selfCheck;
    }

    /** 紧凑摘要（给 {@code logs/star_sword_guards.status} 用）：档位 + 来源 + 武装状态。 */
    public static String attachGuardSummary() {
        try {
            String line = readAttachGuardStatusLine();
            if (line != null) {
                java.util.regex.Matcher matcher = java.util.regex.Pattern
                        .compile("mode=(\\w+)\\s+request=(\\w+)\\s+armed=(\\d+)")
                        .matcher(line);
                if (matcher.find()) {
                    String source = "unknown";
                    java.util.regex.Matcher sourceMatch = java.util.regex.Pattern
                            .compile("source=(\\w+)").matcher(line);
                    if (sourceMatch.find()) {
                        source = sourceMatch.group(1);
                    }
                    return "mode=" + matcher.group(1) + " request=" + matcher.group(2)
                            + " armed=" + matcher.group(3) + " source=" + source;
                }
            }
        } catch (Throwable ignored) {
            // fall through to config summary
        }
        String mode;
        try {
            mode = System.getProperty("star_sword.attachguard");
            if (mode == null || mode.isBlank()) {
                cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime runtime =
                        cn.autoforged.star_sword_mod_1785589476.policy.PolicyBootstrap.get();
                mode = runtime == null ? null : runtime.snapshot().value("attachguard");
            }
        } catch (Throwable ignored) {
            mode = null;
        }
        if (mode == null || mode.isBlank()) {
            mode = "block";
        }
        return "mode=" + mode.trim().toLowerCase(java.util.Locale.ROOT)
                + " armed=unknown source=unknown";
    }

    /** 读 native attachguard.status 的整行；没有/读不到返回 null（调用方显示未知）。 */
    private static String readAttachGuardStatusLine() {
        try {
            String path = System.getProperty("star_sword.attachguard.status");
            if (path == null || path.isBlank()) {
                String nativeOptions = System.getProperty("star_sword.native.options");
                if (nativeOptions != null && !nativeOptions.isBlank()) {
                    for (String segment : nativeOptions.split("[,;]")) {
                        String trimmed = segment.trim();
                        if (!trimmed.regionMatches(true, 0, "log=", 0, 4)) {
                            continue;
                        }
                        String logPath = trimmed.substring(4).trim();
                        int slash = Math.max(logPath.lastIndexOf('/'), logPath.lastIndexOf('\\'));
                        if (slash >= 0) {
                            path = logPath.substring(0, slash + 1) + "attachguard.status";
                        }
                        break;
                    }
                }
            }
            if (path == null || path.isBlank()) {
                // 启动期 -agentpath 的 native options 在命令行里，系统属性看不到；
                // native 的默认状态文件是 <工作目录>/logs/attachguard.status。
                java.nio.file.Path fallback = java.nio.file.Path.of(
                        System.getProperty("user.dir", "."), "logs", "attachguard.status");
                if (java.nio.file.Files.isRegularFile(fallback)) {
                    path = fallback.toString();
                }
            }
            if (path == null || path.isBlank()) {
                return null;
            }
            java.nio.file.Path file = java.nio.file.Path.of(path);
            if (!java.nio.file.Files.isRegularFile(file)) {
                return null;
            }
            return java.nio.file.Files.readString(file,
                    java.nio.charset.StandardCharsets.UTF_8).trim();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String describeAttachGuardBase() {
        String mode;
        try {
            mode = System.getProperty("star_sword.attachguard");
            if (mode == null || mode.isBlank()) {
                // 未经 java agent 发布（或 StartupArgs 未写 -D）时，以 policy 运行期有效值为准。
                cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime runtime =
                        cn.autoforged.star_sword_mod_1785589476.policy.PolicyBootstrap.get();
                if (runtime != null) {
                    mode = runtime.snapshot().value("attachguard");
                }
            }
        } catch (Throwable ignored) {
            mode = null;
        }
        if (mode == null || mode.isBlank()) {
            mode = "block";
        }
        mode = mode.trim().toLowerCase(java.util.Locale.ROOT);
        if ("off".equals(mode)) {
            return "off（panic：不装 hook）";
        }
        try {
            String line = readAttachGuardStatusLine();
            if (line == null) {
                return mode + "（native 状态未知：未加载 native 或未找到 attachguard.status）";
            }
            java.util.regex.Matcher matcher = java.util.regex.Pattern
                    .compile("mode=(\\w+)\\s+(?:request=(\\w+)\\s+)?armed=(\\d+)\\s+reason=(\\S+)")
                    .matcher(line);
            if (matcher.find()) {
                String nativeMode = matcher.group(1);
                String request = matcher.group(2) == null ? nativeMode : matcher.group(2);
                String reason = matcher.group(4);
                String suffix = attachGuardWindowSuffix(line);
                if ("1".equals(matcher.group(3))) {
                    if ("block".equals(request) && !"block".equals(nativeMode)) {
                        return "block requested -> " + nativeMode + " " + reason + suffix;
                    }
                    if (nativeMode.equals(mode)) {
                        return mode + " armed" + suffix;
                    }
                    return mode + "（native mode=" + nativeMode + " reason=" + reason + "）"
                            + suffix;
                }
                return mode + " unavailable(" + reason + ")" + suffix;
            }
            return mode + "（状态文件格式未识别：" + line + "）";
        } catch (Throwable t) {
            return mode + "（状态读取失败：" + t.getClass().getSimpleName() + "）";
        }
    }

    /** 4-0a/4-3：把 native 状态里的 ready 窗口、等待耗时、退出末态与峰值原样展示。 */
    private static String attachGuardWindowSuffix(String line) {
        try {
            java.util.regex.Matcher window = java.util.regex.Pattern
                    .compile("window=(\\w+)").matcher(line);
            java.util.regex.Matcher waited = java.util.regex.Pattern
                    .compile("waitedMs=(\\d+)").matcher(line);
            java.util.regex.Matcher wait = java.util.regex.Pattern
                    .compile("waitMs=(-?\\d+)").matcher(line);
            java.util.regex.Matcher state = java.util.regex.Pattern
                    .compile("state=(\\w+)").matcher(line);
            java.util.regex.Matcher peak = java.util.regex.Pattern
                    .compile("peak=(\\w+)").matcher(line);
            boolean hasWindow = window.find();
            boolean hasState = state.find();
            boolean hasPeak = peak.find();
            if (!hasWindow && !hasState && !hasPeak) {
                return "";
            }
            return " [window=" + (hasWindow ? window.group(1) : "?")
                    + " waitedMs=" + (waited.find() ? waited.group(1) : "?")
                    + "/waitMs=" + (wait.find() ? wait.group(1) : "?")
                    + " state=" + (hasState ? state.group(1) : "?")
                    + " peak=" + (hasPeak ? peak.group(1) : "?") + "]";
        } catch (Throwable ignored) {
            return "";
        }
    }

    /**
     * ⓪ 启动完整性状态：只读 agent 发布的系统属性，不解析日志、不做二次判定。
     *
     * <p>"洁净"只表示<b>快照时</b>没有 UNKNOWN transformer 来源；快照之后新增的未知来源
     * 不在本判定的范围（归 S3′ 的差分管）。
     */
    private static String describeStartupIntegrity() {
        String verdict = prop("star_sword.startupintegrity.verdict", "UNKNOWN");
        String unknown = prop("star_sword.startupintegrity.unknown", "0");
        String manifest = prop("star_sword.manifest.done", "0");
        String jars = prop("star_sword.manifest.jars", "0");
        String mode = prop("star_sword.startupintegrity.mode", "observe");
        String manifestText = ("1".equals(manifest) ? "done" : "pending") + " jars=" + jars;
        if ("CLEAN".equals(verdict)) {
            return "洁净（unknownAtSnapshot=" + unknown + ", manifest=" + manifestText + "）";
        }
        if ("UNCLEAN".equals(verdict)) {
            return "不洁净启动（unknownAtSnapshot=" + unknown + ", mode=" + mode
                    + ", baseline-may-be-polluted, L0/L1/L2=on）";
        }
        String attribution = prop("star_sword.startupintegrity.attribution", "unavailable");
        return "未知（attribution=" + attribution + ", fail-open, L0/L1/L2=on）";
    }

    /**
     * S3′ 状态：档位 + 窗口数 + 最近一次候选集摘要 + 关键计数。
     *
     * <p>四档 {@code off|dryrun|audit|enforce}，默认 <b>dryrun</b>。{@code off} 是 panic：
     * agent 下一 tick 会还原窗口内所有补丁。不洁净启动时显示 {@code unavailable(...)}，
     * L0/L1/L2 照常。
     */
    /** 死亡页防御分层：保证层默认开、加速器默认关，一行说清。 */
    /** 反射调用客户端/可选类的无参静态字符串方法；类不存在时返回 fallback。 */
    private static String counterLine(String className, String method, String fallback) {
        try {
            Class<?> type = Class.forName(className, false, AgentStatus.class.getClassLoader());
            Object value = type.getMethod(method).invoke(null);
            return value == null ? fallback : String.valueOf(value);
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static String policyValue(String id) {
        try {
            return cn.autoforged.star_sword_mod_1785589476.policy.PolicyGates.value(id);
        } catch (Throwable ignored) {
            return "unknown";
        }
    }

    private static String admissionLine() {
        try {
            Class<?> type = Class.forName(
                    "cn.autoforged.star_sword_mod_1785589476.admission.AdmissionRuntime",
                    false, AgentStatus.class.getClassLoader());
            Object value = type.getMethod("statusLineGlobal").invoke(null);
            return String.valueOf(value);
        } catch (Throwable ignored) {
            return "state=off（admission runtime 未加载）";
        }
    }

    private static String deathTrapAccelState() {
        String value = System.getProperty("star_sword.deathtrap.accel", "on");
        boolean off = "off".equalsIgnoreCase(value) || "false".equalsIgnoreCase(value) || "0".equals(value);
        if (!DeathTrapPolicy.enabled()) {
            return "off(guarantee disabled)";
        }
        return (off ? "off" : "on(spec-gated)") + " guarantee=on panic="
                + (DeathTrapPolicy.panicEnabled() ? "on" : "off");
    }

    /**
     * L3 状态行：<b>不实现（C 方案）</b>。
     *
     * <p>固定为 {@code l3: unavailable(reason=no-baseline)}；不读配置、不读系统属性、
     * 不暴露任何操作入口。原因与证据见 {@code docs/l3-decision.md}。
     */
    public static String describeL3() {
        return L3Availability.describe();
    }

    private static String describeS3() {        String state = prop("star_sword.s3.state", "");
        String mode = prop("star_sword.s3.mode", "");
        String summary = prop("star_sword.s3.summary", "");
        if (!state.isBlank()) {
            StringBuilder out = new StringBuilder();
            if (!mode.isBlank()) {
                out.append("mode=").append(mode).append(' ');
            }
            out.append(state);
            if (state.startsWith("unavailable")) {
                out.append("（不洁净/归属不可用只影响 S3′；L0/L1/L2 照常）");
            } else if ("dryrun".equals(mode)) {
                out.append("（默认 dryrun：只记录\"将会隔离谁\"，零补丁；enforce 需显式开启）");
            }
            return out.toString();
        }
        String startup = prop("star_sword.startupintegrity.s3", "");
        if (startup.isBlank()) {
            return "unknown（agent 未上报 S3′ 状态；默认 dryrun）";
        }
        return startup + "（agent 未上报 s3.state；默认 dryrun）";
    }

    /** 闭环指标：与 agent 的 MetricsLog 同名同源（系统属性），不读 metrics.jsonl。 */
    private static String describeClosureMetrics() {
        String[] names = {"s3.isolation", "s3.readd", "s3.restore", "s3.flapping",
                "s3.effective", "l2.rollback", "l2.effective", "reclaim.call"};
        StringBuilder out = new StringBuilder();
        for (String name : names) {
            if (out.length() > 0) {
                out.append(' ');
            }
            out.append(name).append('=')
                    .append(prop("star_sword.metrics." + name, "0"));
        }
        return out.toString();
    }

    private static String prop(String key, String fallback) {
        try {
            String value = System.getProperty(key);
            return value == null || value.isBlank() ? fallback : value;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static String format(long epochMillis) {
        return new SimpleDateFormat("HH:mm:ss").format(new Date(epochMillis));
    }
}
