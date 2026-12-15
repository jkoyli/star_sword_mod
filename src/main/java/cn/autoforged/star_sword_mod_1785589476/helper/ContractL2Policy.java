package cn.autoforged.star_sword_mod_1785589476.helper;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * <b>L2「拒绝替换」的策略层</b>：判定 → 计划/拒绝，<b>纯 JDK，可离线断言</b>。
 *
 * <h2>与执行层的分工</h2>
 * <ul>
 *   <li><b>本类</b>：默认档位（{@link Mode}）、误判评审表（{@link Verdict}）、准入前置
 *       （reclaim 能力 / 限次 / panic / applied 字节来源）、计划行与拒绝原因。</li>
 *   <li><b>执行层</b>（agent 侧）：只在 {@link Plan#eligible()} 且档位为
 *       {@link Mode#BLOCK} 时，经 reclaim 环境写回缓存字节，并做生效验证。</li>
 * </ul>
 *
 * <h2>默认值必须是"不处置"</h2>
 * <p>{@code contractl2} 默认 {@link Mode#DRYRUN}：只写计划日志，不写回任何字节。
 * {@link Mode#OFF} 是 panic 档：一行关掉，立即停止所有后续计划。
 * 本类<b>没有</b>"默认 block"的分支——要改成 block 必须先拿到"干跑连续 N 轮无误报"的证据
 * （设计文档 §4/§9），本类不提供自动升级。
 *
 * <h2>L2 只允许作用于"白名单内的原版成员"</h2>
 * <p>评审表（设计文档 §5.1）里只有两项在首批进入 L2：{@code getHealth} 与
 * {@code isDeadOrDying}（都属 {@code LivingEntity}，行为探针判定可靠）。
 * {@code die} / {@code Player.*} 是"只报不判"，{@code actuallyHurt} 由 {@code hurt} 链覆盖，
 * {@code PlayerList}/{@code ServerLevel}/{@code SectionManager}/{@code EntityLookup} 是结构观测项——
 * 它们在 dryrun 里也必须显示 {@code eligible=false}。血量通道类（{@code SynchedEntityData}/
 * {@code DataItem}）无论评审表怎么写都<b>硬拒绝</b>。
 */
public final class ContractL2Policy {

    private ContractL2Policy() {
    }

    // ===================== 档位 =====================

    /** {@code contractl2=off|dryrun|block}。 */
    public enum Mode {
        /** 完全关闭（panic）：不计划、不执行。 */
        OFF,
        /** 默认：只写计划日志，不执行。 */
        DRYRUN,
        /** 开关打开：满足全部前置时经 reclaim 写回。 */
        BLOCK
    }

    /** 系统属性名（配置中心也读同名键）。 */
    public static final String PROP_MODE = "star_sword.contractl2";

    /** 每类每小时最多执行几次（默认 2）。 */
    public static final String PROP_MAX_PER_CLASS = "star_sword.contractl2.maxperclass";

    /**
     * 同一项连续 ineffective 几次后本会话停用（默认 <b>2</b>）。
     *
     * <p>为什么不是 1，也不是 3：
     * <ul>
     *   <li><b>不能是 1</b>：第一次 ineffective 很可能只是 reclaim 窗口竞态——
     *       写回请求发出后、下一轮探针之前，对手可能刚好又写了一次，或者探针读到了
     *       上一轮的旧判定。一次失败就永久停用，会把"其实只差一轮"的类误杀。</li>
     *   <li><b>不做 3</b>：`reclaim` 每失败一次都会让对手多赢一轮；连续 3 次意味着
     *       我们允许对手把同一个类覆盖 3 个周期，代价高于误停用的代价。</li>
     * </ul>
     * 与 {@link ContractProbe#l2Ineffective} 的落地方式配套：只有第 2 次才真的进
     * {@code L2_STOPPED}（"disable-class"），第 1 次只记 {@code action=retry-next-round}。
     */
    public static final int MAX_CONSECUTIVE_INEFFECTIVE = 2;

    /** 每类每小时默认次数。 */
    public static final int DEFAULT_MAX_PER_CLASS_PER_HOUR = 2;

    /** 默认档位：干跑（不处置）。 */
    public static final Mode DEFAULT_MODE = Mode.DRYRUN;

    /** 解析 {@code contractl2}：空/非法 = 默认 dryrun；大小写不敏感。 */
    public static Mode parseMode(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MODE;
        }
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return switch (value) {
            case "off", "0", "false", "no", "disable", "disabled", "panic" -> Mode.OFF;
            case "block", "1", "true", "yes", "on", "enforce" -> Mode.BLOCK;
            case "dryrun", "dry-run", "dry_run", "plan" -> Mode.DRYRUN;
            default -> DEFAULT_MODE;
        };
    }

    /** 当前档位：策略运行时快照优先，未启动时回退系统属性。 */
    public static Mode configuredMode() {
        try {
            cn.autoforged.star_sword_mod_1785589476.policy.PolicyRuntime runtime =
                    cn.autoforged.star_sword_mod_1785589476.policy.PolicyBootstrap.get();
            if (runtime != null && runtime.snapshot() != null) {
                String value = runtime.snapshot().value("contractl2");
                if (value != null && !value.isBlank()) {
                    return parseMode(value);
                }
            }
        } catch (Throwable ignored) {
            // 回退系统属性。
        }
        return parseMode(System.getProperty(PROP_MODE));
    }

    /** 解析每类每小时次数：默认 2；夹到 [1, 20]。 */
    public static int parseMaxPerClassPerHour(String raw) {
        if (raw == null || raw.isBlank()) {
            return DEFAULT_MAX_PER_CLASS_PER_HOUR;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return Math.max(1, Math.min(parsed, 20));
        } catch (NumberFormatException ignored) {
            return DEFAULT_MAX_PER_CLASS_PER_HOUR;
        }
    }

    // ===================== 误判评审表 =====================

    /** 评审结论。 */
    public enum Verdict {
        /** 判据可靠，允许作为 L2 的输入（是否真的执行还看开关与前置）。 */
        ENTER_L2,
        /** 只报不判 / 结构观测 / 由 L1 覆盖：L2 永远不接。 */
        REPORT_ONLY
    }

    /** 首批进入 L2 的项（设计文档 §5.1："第一次 L2 上线建议只接 getHealth / isDeadOrDying"）。 */
    private static final Map<String, Verdict> VERDICTS;

    static {
        Map<String, Verdict> table = new LinkedHashMap<>();
        table.put("getHealth", Verdict.ENTER_L2);
        table.put("isDeadOrDying", Verdict.ENTER_L2);
        for (String id : new String[]{
                "setHealth", "hurt", "actuallyHurt", "die", "isAlive",
                "remove", "setRemoved", "isRemoved", "discard",
                "player.deathRead", "player.hurt", "player.die", "player.tick",
                "playerList.remove", "playerList.removePlayer",
                "level.addFreshEntity", "level.removeEntity",
                "sectionManager.register", "entityLookup"}) {
            table.put(id, Verdict.REPORT_ONLY);
        }
        VERDICTS = Map.copyOf(table);
    }

    /** 评审结论；未知项按 {@link Verdict#REPORT_ONLY}（fail-closed：不认识的项永远不接）。 */
    public static Verdict verdict(String itemId) {
        if (itemId == null) {
            return Verdict.REPORT_ONLY;
        }
        return VERDICTS.getOrDefault(itemId, Verdict.REPORT_ONLY);
    }

    /** 该项是否允许作为 L2 输入。 */
    public static boolean l2Eligible(String itemId) {
        return verdict(itemId) == Verdict.ENTER_L2;
    }

    /** 评审结论的原因（写进计划行，便于解释 {@code eligible=false}）。 */
    public static String verdictReason(String itemId) {
        if (itemId == null) {
            return "unknown-item";
        }
        if (l2Eligible(itemId)) {
            return "first-batch";
        }
        return switch (itemId) {
            case "die" -> "report-only-die";
            case "actuallyHurt" -> "covered-by-hurt-chain";
            case "setHealth", "hurt" -> "reliable-but-not-first-batch";
            case "isAlive" -> "owner-Entity-too-broad";
            case "player.deathRead", "player.hurt", "player.die", "player.tick" ->
                    "report-only-player";
            case "playerList.remove", "playerList.removePlayer" -> "roster-readonly";
            case "level.addFreshEntity", "level.removeEntity", "sectionManager.register",
                    "entityLookup" -> "structure-observation-only";
            default -> "not-in-l2-table";
        };
    }

    /** 血量通道类（硬拒绝，即使评审表误配也不许进 L2）。 */
    public static boolean isHealthChannelClass(String className) {
        if (className == null) {
            return false;
        }
        String name = className.trim();
        return name.endsWith("SynchedEntityData") || name.endsWith("DataItem")
                || name.contains(".SynchedEntityData$") || name.contains(".DataItem$");
    }

    // ===================== 计划 =====================

    /** 计划里的字节来源：只有 {@link #APPLIED} 能用于回滚。 */
    public enum Source {
        /** {@code GetBytecodes} 读到的"当前已应用字节"（唯一合规来源）。 */
        APPLIED,
        /** {@code ClassFileLoadHook} 输入字节（基线）：只能看 hook 链输入，不能用于回滚。 */
        BASELINE,
        /** 没有可用字节。 */
        NONE
    }

    /** applied 快照的只读输入（由 {@code ContractProbeDump} 提供）。 */
    public record AppliedBytes(String sha12, int length, Source source) {
        public boolean usable() {
            return source == Source.APPLIED && sha12 != null && !sha12.isBlank()
                    && !"-".equals(sha12) && length > 0;
        }
    }

    /** 限次状态（由 {@link LimitLedger} 计算；本类只消费）。 */
    public record LimitState(int attemptsThisHour, int consecutiveIneffective,
                             boolean classDisabled) {
        public static final LimitState FREE = new LimitState(0, 0, false);
    }

    /**
     * 一份 L2 计划（或"拒绝执行"）。
     *
     * @param eligible 是否满足全部前置（注意：{@code eligible=true} 不等于"已执行"，
     *                 还要求 {@link Mode#BLOCK}）
     */
    public record Plan(String item, String targetClass, String targetMethod, String desc,
                       String beforeSha12, Source source, int bytelen, String action,
                       boolean eligible, String reason, String evidence) {
    }

    /**
     * 决策入口（纯函数）。
     *
     * @param mode            当前档位
     * @param itemId          L0 项 id
     * @param judgement       L0 本轮判定
     * @param targetClass     目标类（点号内部名）；{@code null} = 没有映射
     * @param targetMethod    目标方法名
     * @param desc            JVM 描述符
     * @param applied         applied 快照（没有就传 {@code null}）
     * @param reclaimAvailable 是否有 reclaim 能力且未到上限
     * @param limit           限次状态（{@code null} = 全新会话）
     * @param panicOff        是否被 panic 关掉
     * @param evidence        原始证据（L0 raw 读数 + dump 路径）
     */
    public static Plan decide(Mode mode, String itemId,
                              ContractProbePolicy.Judgement judgement,
                              String targetClass, String targetMethod, String desc,
                              AppliedBytes applied, boolean reclaimAvailable,
                              LimitState limit, boolean panicOff, String evidence) {
        Mode effectiveMode = mode == null ? DEFAULT_MODE : mode;
        LimitState limits = limit == null ? LimitState.FREE : limit;
        String evidenceText = evidence == null ? "" : evidence;
        if (effectiveMode == Mode.OFF || panicOff) {
            return refuse(itemId, targetClass, targetMethod, desc, applied, evidenceText,
                    "panic-off");
        }
        if (!l2Eligible(itemId)) {
            return refuse(itemId, targetClass, targetMethod, desc, applied, evidenceText,
                    verdictReason(itemId));
        }
        if (judgement != ContractProbePolicy.Judgement.SEMANTIC_REPLACED) {
            return refuse(itemId, targetClass, targetMethod, desc, applied, evidenceText,
                    "not-replaced");
        }
        if (targetClass == null || targetClass.isBlank() || targetMethod == null
                || targetMethod.isBlank()) {
            return refuse(itemId, targetClass, targetMethod, desc, applied, evidenceText,
                    "no-class-mapping");
        }
        if (isHealthChannelClass(targetClass)) {
            return refuse(itemId, targetClass, targetMethod, desc, applied, evidenceText,
                    "health-channel-class");
        }
        if (!reclaimAvailable) {
            return refuse(itemId, targetClass, targetMethod, desc, applied, evidenceText,
                    "noReclaim");
        }
        if (limits.classDisabled()) {
            return refuse(itemId, targetClass, targetMethod, desc, applied, evidenceText,
                    "class-disabled");
        }
        int maxPerHour = configuredMaxPerClassPerHour();
        if (limits.attemptsThisHour() >= maxPerHour) {
            return refuse(itemId, targetClass, targetMethod, desc, applied, evidenceText,
                    "rate-limited");
        }
        if (applied == null || !applied.usable()) {
            return refuse(itemId, targetClass, targetMethod, desc, applied, evidenceText,
                    "no-applied-bytes");
        }
        return new Plan(itemId, targetClass, targetMethod, desc, applied.sha12(),
                Source.APPLIED, applied.length(), "ROLLBACK", true, "ok", evidenceText);
    }

    private static Plan refuse(String itemId, String targetClass, String targetMethod, String desc,
                               AppliedBytes applied, String evidence, String reason) {
        Source source = applied == null ? Source.NONE : applied.source();
        String sha12 = applied == null || applied.sha12() == null ? "-" : applied.sha12();
        int length = applied == null ? 0 : applied.length();
        return new Plan(itemId, targetClass, targetMethod, desc, sha12, source, length,
                "NONE", false, reason, evidence);
    }

    private static int configuredMaxPerClassPerHour() {
        return parseMaxPerClassPerHour(System.getProperty(PROP_MAX_PER_CLASS));
    }

    /**
     * 计划日志行（一行一项，字段稳定）。
     *
     * <p>合格：{@code contract.l2 plan item=… class=… method=… source=applied bytelen=… action=ROLLBACK eligible=true reason=ok}
     * <br>拒绝：{@code contract.l2 plan item=… class=… method=… source=none bytelen=0 action=NONE eligible=false reason=…}
     */
    public static String planLine(Plan plan) {
        if (plan == null) {
            return "contract.l2 plan item=- eligible=false reason=null-plan";
        }
        return "contract.l2 plan item=" + safe(plan.item())
                + " class=" + safe(plan.targetClass())
                + " method=" + safe(plan.targetMethod())
                + " desc=" + safe(plan.desc())
                + " source=" + (plan.source() == null ? "none"
                        : plan.source().name().toLowerCase(java.util.Locale.ROOT))
                + " bytelen=" + plan.bytelen()
                + " sha12=" + safe(plan.beforeSha12())
                + " action=" + safe(plan.action())
                + " eligible=" + plan.eligible()
                + " reason=" + safe(plan.reason());
    }

    /** 证据行（与计划行分开，避免把含空格的中文明细塞进 key=value）。 */
    public static String evidenceLine(Plan plan) {
        if (plan == null) {
            return "contract.l2 evidence item=- detail=";
        }
        return "contract.l2 evidence item=" + safe(plan.item())
                + " detail=" + (plan.evidence() == null ? "" : plan.evidence());
    }

    private static String safe(String value) {
        if (value == null || value.isBlank()) {
            return "-";
        }
        return value.replace(' ', '_');
    }

    // ===================== 限次账本 =====================

    /**
     * 纯 JDK 限次账本：每类每小时最多 N 次；同一项连续 3 次 ineffective 后本会话停用。
     *
     * <p>时间由调用方传入（{@code nowMillis}），因此可离线断言；不落盘、不跨进程。
     */
    public static final class LimitLedger {

        /** 一小时的毫秒数。 */
        public static final long HOUR_MILLIS = 3_600_000L;

        private final int maxPerHour;
        private final Map<String, Deque<Long>> attempts = new LinkedHashMap<>();
        private final Map<String, Integer> ineffective = new LinkedHashMap<>();
        private final Map<String, Boolean> disabled = new LinkedHashMap<>();

        public LimitLedger(int maxPerHour) {
            this.maxPerHour = Math.max(1, maxPerHour);
        }

        public LimitLedger() {
            this(configuredMaxPerClassPerHour());
        }

        private void prune(String className, long nowMillis) {
            Deque<Long> queue = attempts.get(className);
            if (queue == null) {
                return;
            }
            while (!queue.isEmpty() && nowMillis - queue.peekFirst() >= HOUR_MILLIS) {
                queue.removeFirst();
            }
        }

        /** 该类当前小时内的执行次数（已剪掉过期窗口）。 */
        public int attemptsThisHour(String className, long nowMillis) {
            prune(className, nowMillis);
            Deque<Long> queue = attempts.get(className);
            return queue == null ? 0 : queue.size();
        }

        /** 该类是否还能尝试（不区分"同一项连续失败"）。 */
        public boolean canAttempt(String className, long nowMillis) {
            if (className == null) {
                return false;
            }
            if (Boolean.TRUE.equals(disabled.get(className))) {
                return false;
            }
            return attemptsThisHour(className, nowMillis) < maxPerHour;
        }

        /** 记录一次执行（真正写回后调用）。 */
        public void recordAttempt(String className, long nowMillis) {
            if (className == null) {
                return;
            }
            attempts.computeIfAbsent(className, k -> new ArrayDeque<>()).addLast(nowMillis);
        }

        /** 生效：清零该类的连续失败计数。 */
        public void noteEffective(String className) {
            if (className == null) {
                return;
            }
            ineffective.put(className, 0);
        }

        /**
         * 不生效：连续失败 +1；达到 {@value #MAX_CONSECUTIVE_INEFFECTIVE} 次时本会话停用该类。
         *
         * @return 本次是否触发停用（{@code true} = 调用方应立即停止后续计划）
         */
        public boolean noteIneffective(String className) {
            if (className == null) {
                return false;
            }
            int next = ineffective.getOrDefault(className, 0) + 1;
            ineffective.put(className, next);
            if (next >= MAX_CONSECUTIVE_INEFFECTIVE) {
                disabled.put(className, Boolean.TRUE);
                return true;
            }
            return false;
        }

        /** 该类是否已在本会话内停用。 */
        public boolean classDisabled(String className) {
            return className != null && Boolean.TRUE.equals(disabled.get(className));
        }

        /** 快照（供 {@link #decide} 使用）。 */
        public LimitState stateOf(String className, long nowMillis) {
            if (className == null) {
                return LimitState.FREE;
            }
            return new LimitState(attemptsThisHour(className, nowMillis),
                    ineffective.getOrDefault(className, 0), classDisabled(className));
        }

        /** 测试/换档清理。 */
        public void reset() {
            attempts.clear();
            ineffective.clear();
            disabled.clear();
        }
    }
}
