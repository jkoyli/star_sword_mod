package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.agent.AgentHooks;
import cn.autoforged.star_sword_mod_1785589476.agent.HybridChannelPolicy;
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

    /** {@code /starsword agent status} 的多行输出。 */
    // [DEFENSE-MARK] 诊断：状态快照。
    public static List<String> describe() {
        List<String> lines = new ArrayList<>();
        State effective = effectiveState();
        lines.add("方法层通道: " + channelLabel()
                + (channelDetail.isEmpty() ? "" : "（" + channelDetail + "）")
                + (channelAt > 0 ? " @ " + format(channelAt) : ""));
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
        lines.add("存在性权威: " + ExistenceAuthority.describe());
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

    private static String format(long epochMillis) {
        return new SimpleDateFormat("HH:mm:ss").format(new Date(epochMillis));
    }
}
