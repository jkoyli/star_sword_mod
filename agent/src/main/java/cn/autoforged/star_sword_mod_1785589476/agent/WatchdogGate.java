package cn.autoforged.star_sword_mod_1785589476.agent;

/**
 * 方法层 watchdog 的<b>纯判定逻辑</b>（无 JDK 外部依赖、无 IO、无 Instrumentation）。
 *
 * <p>把"这次探针到底算前进、停滞还是未知"从采集与执行里拆出来，agent 线程只负责
 * 读两个计数器、调用这里、然后按结论决定是否修复。这样离线测试可以穷举判据，
 * 不需要真的启动 JVM 或改字节码。
 *
 * <h2>为什么需要 tick 计数</h2>
 * 只看 {@code hookCallCount()} 是否增长：专用服无人上线、玩家挂机时，钩子本来就不会被调用，
 * 于是每个探针都被判成"停滞"。判定只在 <b>tick 在涨、而 hook 不涨</b> 时才可能累计 STALLED；
 * tick 也不涨（游戏暂停/尚未启动）记 UNKNOWN。
 *
 * <p><b>这不是篡改检测的替代品。</b>它只排除"根本没有调用需求"的空闲场景；
 * 真正被覆盖时，钩子同样会停，所以仍需 {@link #TAMPER_REASON_TRANSFORMER_REMOVED} /
 * {@link #TAMPER_REASON_INJECTION_OVERWRITTEN} 与通道健康不变量（A3）共同判断。
 *
 * <h2>为什么不是"armed + 超时"（2026-12-11 真机 ⑤B）</h2>
 * 旧实现用会话级 {@code armed}：本进程见过一次 ADVANCING 就永久武装。真机上 0 玩家专用服
 * 启动期 {@code getHealth} 只被调用 7 次，随后 {@code hookCalls} 永久冻结而 tick 持续上涨，
 * {@code armed} 却被这 7 次调用置真 ⇒ 5.5 分钟内 4 次 tamper（见证据 ⑤B）。
 *
 * <p>一个"连续 N 分钟零调用后把 armed 置回 false"的超时也不解决问题，反而有两个坑：
 * <ol>
 *   <li><b>门槛位置不对</b>：超时只决定"什么时候重新允许判"，不决定"现在有没有需求"；
 *       启动期刚调用过，超时窗口内依然会被判。</li>
 *   <li><b>可被对手利用</b>：对手只要先把 hook 卡住、再等超时窗口过去，判定就自动失效；
 *       这是把"检测能力"交给对手的等待时间。</li>
 * </ol>
 *
 * <p>本实现改用两个正交概念：
 * <ul>
 *   <li><b>需求窗口</b>（{@code demandWindowMs}）：<b>窗口内至少两次 ADVANCING</b> 才算
 *       "当前有调用需求"。一次孤立的 ADVANCING 可能只是启动期一次性调用（真机就是这样：
 *       0→7 只在一个探针里出现），不足以证明调用在持续；两次说明调用在重复发生。
 *       需求随最近一次 ADVANCING 续期，超过窗口没有新的前进即失效。</li>
 *   <li><b>停滞锁存</b>（{@link Decision#stallLatched}）：一旦在<b>有需求期间</b>开始累计
 *       STALLED，本次停滞判定就锁存——之后即使需求窗口过期、即使修复已经尝试过，仍然继续判
 *       STALLED，直到再次观测到 ADVANCING 才解除。这样"先把 hook 卡住、再等窗口过期"逃不掉。</li>
 * </ul>
 *
 * <h2>判定表（需求在/不在 × 已锁存/未锁存 × tick 涨/不涨）</h2>
 * <table border="1">
 *   <caption>组合结论；"hook 涨"优先于需求门（前进本身就是新一轮需求候选）</caption>
 *   <tr><th>需求</th><th>锁存</th><th>tick</th><th>hook</th><th>结论</th></tr>
 *   <tr><td>任意</td><td>任意</td><td>不涨/读不到</td><td>任意</td>
 *       <td>{@code UNKNOWN}（{@code NO_TICK_ADVANCE}/{@code TICK_UNREADABLE}），不推进、不清零、不动锁存</td></tr>
 *   <tr><td>任意</td><td>任意</td><td>涨</td><td>涨</td>
 *       <td>{@code ADVANCING}：清零停滞、解除锁存；本样本与上一次前进都在窗口内时需求=在</td></tr>
 *   <tr><td>不在</td><td>未锁存</td><td>涨</td><td>不涨</td>
 *       <td>{@code UNKNOWN}（{@code NO_DEMAND}）：空闲/启动期一次性调用，不判、停滞计数复位</td></tr>
 *   <tr><td>不在</td><td>已锁存</td><td>涨</td><td>不涨</td>
 *       <td>{@code STALLED}：锁存覆盖窗口过期，继续累计，到阈值即可判 tamper</td></tr>
 *   <tr><td>在</td><td>未锁存</td><td>涨</td><td>不涨</td>
 *       <td>{@code STALLED}：开始累计并<b>置锁存</b>；到阈值判 tamper</td></tr>
 *   <tr><td>在</td><td>已锁存</td><td>涨</td><td>不涨</td>
 *       <td>{@code STALLED}：继续累计</td></tr>
 * </table>
 *
 * <p>读不到（hook/tick 为 {@code -1}）或首次采样（没有基线）一律 {@code UNKNOWN}：既不把
 * "读不到"当成"没前进"，也不拿"还没有前一次"当停滞。
 *
 * <p><b>锁存解除条件</b>：只有再次观测到 ADVANCING。修复动作本身、需求窗口过期、tick 暂停都
 * <b>不</b>解除锁存——否则对手可以"卡住 hook → 等我们修一次 / 等窗口过期 → 逃逸"。
 * 代价是：真实流量自然停止（玩家全部下线）后，如果此前已建立需求并开始停滞，可能被判一次
 * tamper；修复按退避排程（15→30→60→120s），有界，不会热循环。这个残余误判面在
 * demandWindow 语义下无法靠"放宽阈值"消除（放宽就同时丢掉真实覆盖的判别力）。
 *
 * <p><b>需求窗口 = 0 的退化语义</b>：禁用"窗口内两次前进"的门槛，退化成旧的 {@code armed}
 * 语义——<b>见过一次 ADVANCING 就永久视为有需求</b>。它只用于反向验证"新判据真的有判别力"
 * （S2 应重新变红），生产默认值是 {@link #DEFAULT_DEMAND_WINDOW_MILLIS}（120s），不要配 0。
 */
public final class WatchdogGate {

    private WatchdogGate() {
    }

    /** 一次探针的计数器趋势。UNKNOWN 既不推进也不清零。 */
    public enum HookState {
        ADVANCING,
        STALLED,
        UNKNOWN
    }

    /** 判定原因（只用于日志，不参与状态机）。 */
    public enum Reason {
        /** tick 与 hook 都在涨。 */
        ADVANCING,
        /** tick 在涨、hook 不涨，且需求在（或停滞已锁存）。 */
        STALLED,
        /** 钩子计数读不到（桥接/目标类未加载）。 */
        HOOK_UNREADABLE,
        /** tick 计数读不到（老 mod 侧没有心跳，或桥接未加载）。 */
        TICK_UNREADABLE,
        /** 有读数但 tick 没有前进：游戏暂停/尚未启动。 */
        NO_TICK_ADVANCE,
        /**
         * tick 在涨、hook 不涨，但当前没有调用需求（需求窗口内没有两次 ADVANCING），
         * 且停滞未锁存：空闲/启动期一次性调用，不能判篡改。
         */
        NO_DEMAND,
        /** 第一次有效采样，只建立基线。 */
        BASELINE
    }

    /** 连续两个探针确认停滞才允许修复（与原实现一致）。 */
    public static final int DEFAULT_STALL_THRESHOLD = 2;

    /** 停滞计数上限：只用于防止长时间降级后整数无限增长，不影响判据。 */
    public static final int MAX_STALLED_ROUNDS = 100;

    /** 无论探针多快，tamper 修复的最小间隔。 */
    public static final long MIN_TAMPER_REPAIR_MILLIS = 2_000L;

    /** 修复间隔（退避）的上限：15s 起步，15→30→60→120 封顶。 */
    public static final int MAX_REPAIR_INTERVAL_SECONDS = 120;

    /** 默认需求窗口：120s 内至少两次 ADVANCING 才算"当前有调用需求"。 */
    public static final long DEFAULT_DEMAND_WINDOW_MILLIS = 120_000L;

    /**
     * 3-5：tick 门控超时。tick 停住（暂停/卡死/加载未完成）超过该时长后，
     * 修复门降级为允许，避免一次永久停 tick 就把修复能力永久关掉。
     * 默认 60s，足够覆盖正常加载期（真机观测到的 deferred 约 5–9s）。
     */
    public static final long DEFAULT_TICK_GATE_TIMEOUT_MILLIS = 60_000L;

    /** 上报给 mod 侧的两种"被摘"原因（与 {@code AgentStatus.FailureReason} 同名）。 */
    public static final String TAMPER_REASON_TRANSFORMER_REMOVED = "TRANSFORMER_REMOVED";
    public static final String TAMPER_REASON_INJECTION_OVERWRITTEN = "INJECTION_OVERWRITTEN";

    /**
     * 修复阶段的三个门：只有游戏<b>已经稳定运行</b>时才允许 retransform / redefine / reclaim。
     *
     * <p><b>为什么必须有这个门（⑥ 遗留缺陷）</b>：启动期 {@code -javaagent mode=bridge} + 默认
     * {@code watchdog=15} 时，watchdog 的第一轮会在 <b>mod 加载期</b> retransform 目标类。真机表现为
     * Forge EventBus 在构建事件监听器时炸掉（{@code NoSuchMethodException: LivingEvent.<init>()}），
     * 多个第三方模组初始化失败。此前的规避手段是"生成器默认 {@code watchdog=0}"，代价是启动期
     * java 路线彻底没有自愈。
     *
     * <p>判据只用 {@code AgentHooks.serverTickCount()} 这一个已存在的心跳，不新增任何注入：
     * <ul>
     *   <li>{@code tick == 0}：服务端<b>还没开始 tick</b>（mod 加载/注册期）→ {@link Phase#LOADING}；</li>
     *   <li>读数 {@code < 0}：桥接未就绪 → {@link Phase#TICK_UNREADABLE}；</li>
     *   <li>相对上一次采样<b>没有前进</b>（含还没有基线）→ {@link Phase#NOT_ADVANCED}；</li>
     *   <li>{@code tick > 0} 且相对上次采样前进过 → {@link Phase#STABLE}，允许修复。</li>
     * </ul>
     *
     * <p><b>为什么还要"前进过"而不只是 {@code > 0}</b>：tick 一旦开始就说明服务端进入 tick 循环，
     * 但"加载期最后一刻"与"第一个 tick"可能落在同一个探针窗口里；要求一次真实的前进，能保证
     * 修复发生在引擎已经在推进之后，而不是与注册期交错。<b>加载期只探测</b>：探针照跑、tamper 照判，
     * 只是 {@code repairDue} 为 {@code false}，由 agent 记一行 {@code repair.deferred phase=loading}。
     *
     * <p>这个门<b>不改变</b>篡改判据：加载期 tamper 仍可成立（{@link Decision#tampered} 为真），
     * 只是不允许付修复的代价。tick 开始前进后，下一轮就会放行。
     */
    public enum Phase {
        /** 服务端尚未开始 tick（mod 加载期）：只探测、不修复。 */
        LOADING,
        /** tick 心跳读不到（桥接未加载/目标类未加载）。 */
        TICK_UNREADABLE,
        /** tick 有读数但相对上次采样没有前进。 */
        NOT_ADVANCED,
        /** 游戏已进入稳定运行：允许修复。 */
        STABLE
    }

    /** 一次"现在能不能修"的判定结果（{@link #repairGate} 的返回值）。 */
    public static final class RepairGate {
        /** 是否允许执行 retransform / redefine / reclaim。 */
        public final boolean allowRepair;
        public final Phase phase;
        /** 日志里 {@code phase=} 的值：{@code loading} / {@code tick-unreadable} / {@code no-tick-advance} / {@code stable}。 */
        public final String reason;

        private RepairGate(boolean allowRepair, Phase phase, String reason) {
            this.allowRepair = allowRepair;
            this.phase = phase;
            this.reason = reason;
        }

        @Override
        public String toString() {
            return phase + "(" + reason + ", allowRepair=" + allowRepair + ")";
        }
    }

    /** 稳定运行（可以修）时的门；测试与"没有心跳的旧路径"共用。 */
    public static final RepairGate REPAIR_ALLOWED =
            new RepairGate(true, Phase.STABLE, "stable");

    /**
     * 纯函数：按"tick 心跳是否已开始并前进"决定现在能不能修复。
     *
     * @param curTick  本次探针读到的 {@code serverTickCount}；{@code < 0} = 读不到
     * @param lastTick 上一次有效采样的 tick；{@code < 0} = 还没有基线
     */
    public static RepairGate repairGate(long curTick, long lastTick) {
        if (curTick < 0L) {
            return new RepairGate(false, Phase.TICK_UNREADABLE, "tick-unreadable");
        }
        if (curTick == 0L) {
            return new RepairGate(false, Phase.LOADING, "loading");
        }
        if (lastTick < 0L || curTick <= lastTick) {
            return new RepairGate(false, Phase.NOT_ADVANCED, "no-tick-advance");
        }
        return REPAIR_ALLOWED;
    }

    /**
     * 3-5：带超时降级的修复门。tick 读不到（TICK_UNREADABLE）仍保持关闭；
     * 但 loading / no-tick-advance 持续超过 timeoutMs 后降级为允许修复，
     * 并以 reason 后缀 {@code -timeout-degraded} 标记，调用方据此写日志。
     *
     * @param closedSinceMs 门第一次关闭时的单调毫秒；{@code < 0} = 还没有基线
     * @param timeoutMs     超时阈值；{@code <= 0} 表示不降级
     */
    public static RepairGate repairGateWithTimeout(long curTick, long lastTick,
                                                   long closedSinceMs, long nowMs,
                                                   long timeoutMs) {
        RepairGate base = repairGate(curTick, lastTick);
        if (base.allowRepair || timeoutMs <= 0L || closedSinceMs < 0L) {
            return base;
        }
        if (nowMs - closedSinceMs < timeoutMs) {
            return base;
        }
        if (base.phase == Phase.NOT_ADVANCED || base.phase == Phase.LOADING) {
            return new RepairGate(true, Phase.STABLE, base.reason + "-timeout-degraded");
        }
        return base;
    }

    /** 一次判定的完整结果。 */
    public static final class Decision {
        public final HookState state;
        public final Reason reason;
        /** 本探针是否已确认"被覆盖"（与 repairDue 分离：确认后可能还要等最小间隔）。 */
        public final boolean tampered;
        /** 本探针是否已允许执行修复。 */
        public final boolean repairDue;
        /** 累计停滞探针数（已按上限截断）。 */
        public final int stalledRounds;
        /** 更新后的停滞锁存；只有 ADVANCING 会置回 false。 */
        public final boolean stallLatched;
        /** 本样本处理完后，"当前是否有调用需求"（用于探针周期自适应）。 */
        public final boolean demandActive;
        /** 是否应把本次读数写回基线。 */
        public final boolean updateBaseline;
        /** 本次判定所依据的修复门（{@link #repairGate}）；没有传门时是 {@link #REPAIR_ALLOWED}。 */
        public final RepairGate repairGate;
        /** 已确认篡改、但因修复门关闭而不能修（加载期 / tick 未前进）。 */
        public final boolean repairDeferred;

        private Decision(HookState state, Reason reason, boolean tampered, boolean repairDue,
                         int stalledRounds, boolean stallLatched, boolean demandActive,
                         boolean updateBaseline, RepairGate repairGate, boolean repairDeferred) {
            this.state = state;
            this.reason = reason;
            this.tampered = tampered;
            this.repairDue = repairDue;
            this.stalledRounds = stalledRounds;
            this.stallLatched = stallLatched;
            this.demandActive = demandActive;
            this.updateBaseline = updateBaseline;
            this.repairGate = repairGate;
            this.repairDeferred = repairDeferred;
        }

        @Override
        public String toString() {
            return state + "(" + reason + ", tampered=" + tampered + ", repairDue=" + repairDue
                    + ", stalled=" + stalledRounds + ", latched=" + stallLatched
                    + ", demand=" + demandActive
                    + (repairDeferred ? ", repairDeferred=" + repairGate.reason : "") + ")";
        }
    }

    /**
     * tamper 修复的最小间隔：{@code max(2000ms, probeMillis*2)}。
     *
     * <p>{@code probeMillis == 0} 表示"探针与修复同周期"（旧行为），此时仍保留 2s 下限。
     */
    public static long minRepairIntervalMillis(long probeMillis) {
        return Math.max(MIN_TAMPER_REPAIR_MILLIS, Math.max(0L, probeMillis) * 2L);
    }

    /**
     * 当前是否有调用需求。
     *
     * @param lastAdvanceMs 最近一次 ADVANCING 的探针时间；{@code < 0} = 从未
     * @param prevAdvanceMs 上一次 ADVANCING 的探针时间；{@code < 0} = 只有一次
     * @param nowMs         本次探针时间
     * @param demandWindowMs 需求窗口；{@code 0} = 退化旧 armed 语义（见过一次即永久有需求）
     */
    public static boolean demandActive(long lastAdvanceMs, long prevAdvanceMs,
                                       long nowMs, long demandWindowMs) {
        if (lastAdvanceMs < 0) {
            return false;
        }
        if (demandWindowMs <= 0L) {
            // 退化语义：没有窗口，见过一次 ADVANCING 就永久视为有需求（旧 armed）。
            return true;
        }
        // 两次前进都必须落在窗口内：只有一次孤立的 ADVANCING 不足以证明调用在持续。
        return prevAdvanceMs >= 0L
                && nowMs - prevAdvanceMs <= demandWindowMs
                && nowMs - lastAdvanceMs <= demandWindowMs;
    }

    /**
     * 主判定（纯函数）。
     *
     * @param lastHook      上一次有效采样的钩子计数；{@code < 0} 表示还没有基线
     * @param curHook       本次钩子计数；{@code < 0} = 读不到
     * @param lastTick      上一次有效采样的 server tick 计数；{@code < 0} 表示还没有基线
     * @param curTick       本次 tick 计数；{@code < 0} = 读不到
     * @param stalled       当前累计停滞探针数
     * @param stallLatched  停滞是否已锁存（上次判定的 {@link Decision#stallLatched}）
     * @param lastAdvanceMs 最近一次 ADVANCING 的探针时间；{@code < 0} = 从未
     * @param prevAdvanceMs 上一次 ADVANCING 的探针时间；{@code < 0} = 只有一次
     * @param nowMs         本次探针时间（单调毫秒）
     * @param lastRepairMs  上一次修复时间（单调毫秒）
     * @param probeMillis   探针周期（毫秒，0 = 与修复同周期）
     * @param stallThreshold 连续多少个探针确认停滞（最小 1）
     * @param demandWindowMs 需求窗口（毫秒，0 = 退化旧 armed 语义）
     */
    public static Decision decide(long lastHook, long curHook, long lastTick, long curTick,
                                  int stalled, boolean stallLatched,
                                  long lastAdvanceMs, long prevAdvanceMs,
                                  long nowMs, long lastRepairMs, long probeMillis,
                                  int stallThreshold, long demandWindowMs) {
        return decide(lastHook, curHook, lastTick, curTick, stalled, stallLatched,
                lastAdvanceMs, prevAdvanceMs, nowMs, lastRepairMs, probeMillis,
                stallThreshold, demandWindowMs, REPAIR_ALLOWED);
    }

    /**
     * 主判定 + 修复门（"{@code 加载期不修复}"，⑥ 遗留缺陷的修复）。
     *
     * <p>与不带门的重载相比，只有一处不同：修复门关闭时，<b>即使已经确认 tamper</b>
     * （{@link Decision#tampered} 仍为 {@code true}），{@link Decision#repairDue} 也强制为
     * {@code false}，并置 {@link Decision#repairDeferred}。探针、判据、锁存、基线全部照旧——
     * 加载期只是"只探测、只记录"。
     *
     * @param repairGate 由 {@link #repairGate(long, long)} 得出；{@code null} 等价于"允许修复"
     */
    public static Decision decide(long lastHook, long curHook, long lastTick, long curTick,
                                  int stalled, boolean stallLatched,
                                  long lastAdvanceMs, long prevAdvanceMs,
                                  long nowMs, long lastRepairMs, long probeMillis,
                                  int stallThreshold, long demandWindowMs,
                                  RepairGate repairGate) {
        RepairGate gate = repairGate == null ? REPAIR_ALLOWED : repairGate;
        int threshold = Math.max(1, stallThreshold);
        int safeStalled = Math.max(0, Math.min(stalled, MAX_STALLED_ROUNDS));
        boolean demandBefore = demandActive(lastAdvanceMs, prevAdvanceMs, nowMs, demandWindowMs);

        // 读不到：不是"没前进"，也不是"前进了"。保持四个门原样，连基线都不动。
        if (curHook < 0) {
            return unknown(Reason.HOOK_UNREADABLE, safeStalled, stallLatched,
                    demandBefore, false, gate);
        }
        if (curTick < 0) {
            return unknown(Reason.TICK_UNREADABLE, safeStalled, stallLatched,
                    demandBefore, false, gate);
        }
        // 第一次有效采样：只建立基线，不能把"还没有前一次"当成停滞。
        if (lastHook < 0 || lastTick < 0) {
            return unknown(Reason.BASELINE, safeStalled, stallLatched, demandBefore, true, gate);
        }
        // tick 没有前进：游戏暂停/尚未启动。不能据此判断钩子是否被覆盖。
        // 不更新钩子基线：暂停期间钩子可能真的被调用过，恢复后应算一次前进。
        if (curTick <= lastTick) {
            return unknown(Reason.NO_TICK_ADVANCE, safeStalled, stallLatched,
                    demandBefore, false, gate);
        }
        // tick 在涨且 hook 也在涨：正常。只有这一刻才允许"见过前进"，并解除停滞锁存。
        if (curHook > lastHook) {
            // 本次前进之后是否已有"两次前进在窗口内"：用上一次前进的时间判断。
            boolean demandAfter = demandWindowMs <= 0L
                    || (lastAdvanceMs >= 0L && nowMs - lastAdvanceMs <= demandWindowMs);
            return new Decision(HookState.ADVANCING, Reason.ADVANCING, false, false,
                    0, false, demandAfter, true, gate, false);
        }
        // tick 在涨、hook 不涨。
        // 既没有需求、也没有锁存：空闲（启动期一次性调用已结束）→ 不判，复位停滞计数。
        if (!demandBefore && !stallLatched) {
            return unknown(Reason.NO_DEMAND, 0, false, false, true, gate);
        }
        // 到这里才是"要求调用、却没有调用"（或已锁存的持续停滞）：累计停滞。
        int next = Math.min(safeStalled + 1, MAX_STALLED_ROUNDS);
        boolean tampered = next >= threshold;
        boolean repairDeferred = tampered && !gate.allowRepair;
        boolean repairDue = tampered && gate.allowRepair
                && nowMs - lastRepairMs >= minRepairIntervalMillis(probeMillis);
        return new Decision(HookState.STALLED, Reason.STALLED, tampered, repairDue,
                next, true, demandBefore, true, gate, repairDeferred);
    }

    /**
     * 一次修复后的下一个修复间隔：{@code 15→30→60→120}（秒），到上限保持。
     *
     * <p>tamper 与静默期都按同一序列倍增；只有"本轮超出预算"（{@code skipped > 0}）才回落到
     * 配置的 base，避免在慢轮次上继续拉长间隔。这是"持续覆盖时反复重试"与"空闲不热循环"
     * 的共享节拍源，也保证退避序列可离线断言。
     *
     * @param currentSeconds 本轮使用的间隔（秒）
     * @param baseSeconds    配置的基准间隔（秒，最小 1）
     * @param skipped        本轮是否因预算截断而跳过一些类
     */
    public static int nextRepairIntervalSeconds(int currentSeconds, int baseSeconds, boolean skipped) {
        int base = Math.max(1, baseSeconds);
        if (skipped) {
            return base;
        }
        int current = Math.max(base, currentSeconds);
        return Math.min(current * 2, MAX_REPAIR_INTERVAL_SECONDS);
    }

    private static Decision unknown(Reason reason, int stalled, boolean stallLatched,
                                    boolean demandActive, boolean updateBaseline) {
        return unknown(reason, stalled, stallLatched, demandActive, updateBaseline, REPAIR_ALLOWED);
    }

    private static Decision unknown(Reason reason, int stalled, boolean stallLatched,
                                    boolean demandActive, boolean updateBaseline,
                                    RepairGate gate) {
        return new Decision(HookState.UNKNOWN, reason, false, false,
                stalled, stallLatched, demandActive, updateBaseline,
                gate == null ? REPAIR_ALLOWED : gate, false);
    }

    /**
     * 区分两种"被摘"（供 ② 收尾）：
     * <ul>
     *   <li>{@code removeTransformer(active)} 返回 {@code false} → 我方实例早已不在列表里，
     *       报 {@link #TAMPER_REASON_TRANSFORMER_REMOVED}；</li>
     *   <li>返回 {@code true}，但钩子仍停滞 → 实例还在、只是被后来的 transformer 覆盖，
     *       报 {@link #TAMPER_REASON_INJECTION_OVERWRITTEN}。</li>
     * </ul>
     * 注意：这里只描述"我方自己的实例"，不遍历、不删除任何别人的 transformer。
     */
    public static String tamperReason(boolean removed) {
        return removed ? TAMPER_REASON_INJECTION_OVERWRITTEN : TAMPER_REASON_TRANSFORMER_REMOVED;
    }
}
