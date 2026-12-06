package cn.autoforged.star_sword_mod_1785589476.discovery;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 把 {@link FieldUsageAnalyzer} 的字节码事实翻译成 {@link HealthCandidate}（语义类型 + 数值方向 + 证据）。
 *
 * <h2>为什么需要极性（方向）判定</h2>
 * <p>同样是"血量字段"，写 0 的后果相反：
 * <ul>
 *   <li><b>health 型</b>：越小越死。{@code getHealth()} 返回它，代码里与 {@code <= 0} / {@code < 1}
 *       之类的下界比较；写 0 = 死；</li>
 *   <li><b>damage 型</b>：越大越死（受击累加的伤害/侵蚀计数器）。代码里与 {@code >= 1}
 *       或某个正阈值比较，越过阈值后进入死亡流程；写 0 = 满血/无敌。</li>
 * </ul>
 * 写错方向会直接帮倒忙，所以本类从字节码里找证据；找不到就按用户的裁定给
 * {@link HealthCandidate.Polarity#UNKNOWN}（上层一律按 health 型写），<b>不算失败</b>。
 *
 * <h2>极性规则表（按优先级）</h2>
 * <table border="1">
 *   <caption>比较证据 → 极性</caption>
 *   <tr><th>证据</th><th>权重</th><th>结论</th></tr>
 *   <tr><td>读到目标字段的方法里存在下界比较：{@code <= c}（c ≤ 0）或 {@code < c}（c ≤ 1）</td>
 *       <td>+1；若该方法同时进入死亡流程 +2</td><td>{@code HEALTH_LIKE}</td></tr>
 *   <tr><td>读到目标字段的方法里存在上界比较：{@code >= c} / {@code > c}（c &gt; 0）
 *       <b>且</b>该方法进入死亡流程</td>
 *       <td>+2</td><td>{@code DAMAGE_LIKE}</td></tr>
 *   <tr><td>两条都命中</td><td>比权重</td><td>重者胜；<b>同分取 HEALTH_LIKE</b></td></tr>
 *   <tr><td>都不命中</td><td>—</td><td>{@code UNKNOWN}（按 health 型写入）</td></tr>
 * </table>
 *
 * <p><b>同分为何取 HEALTH_LIKE</b>：{@code UNKNOWN} 的兜底方向就是 health（写 0）。同分时沿兜底方向，
 * 可以让"判不出"与"判得出但证据打平"得到一致的行为，不会因为一条弱证据就把写入翻到 damage 侧。
 *
 * <h2>语义类型（{@link HealthCandidate.Kind}）规则</h2>
 * <ol>
 *   <li>字段在 {@code getHealth} / {@code m_21223_} 里被读 → {@code STORAGE}；</li>
 *   <li>字段被 {@code hurt} / {@code m_6469_}，或方法名含 {@code hurt|damage|attack} 的方法写 → {@code STORAGE}；</li>
 *   <li>字段<b>只</b>被 tick 类方法写入，且写入值来自另一个 GETFIELD → {@code DERIVED}；</li>
 *   <li>其余 → {@code UNKNOWN}。</li>
 * </ol>
 * {@link HealthCandidate.Kind#COMPUTED} 不由本类产出：能被本类分析的对象一定是"一个具体 float/double
 * 字段"，而 COMPUTED 描述的是"getHealth 返回一条由多字段参与计算的表达式"这种没有单一存储字段的情形，
 * 留给发现器里针对表达式候选的路径使用。
 *
 * <h2>打分与证据</h2>
 * <p>{@code score} = 证据条目数（每条 +1）。{@code evidence} 是中文人话，例如：
 * {@code "比较 >=1.0@tick 且调用 remove；被 hurt 写入；字节码读写点：读2/写1"}。
 *
 * <h2>失败兜底</h2>
 * <p>本类不抛异常：字节码拿不到 / ASM 解析失败 / 任何推断异常，都返回
 * {@code Kind.UNKNOWN + Polarity.UNKNOWN + score 0} 并把原因写进 evidence，由上层按 health 型写入。
 */
public final class PolarityClassifier {

    /** {@code getHealth()} 的运行时名候选：开发域 Mojmap / 生产域 SRG。 */
    private static final Set<String> GET_HEALTH_NAMES = Set.of("getHealth", "m_21223_");

    /** 受伤入口方法名候选：开发域 / 生产域。 */
    private static final Set<String> HURT_NAMES = Set.of("hurt", "m_6469_");

    /** 方法名包含这些词 → 视为"伤害写入路径"。 */
    private static final String[] HURT_DAMAGE_ATTACK_TOKENS = {"hurt", "damage", "attack"};

    /** 下界比较里的常量允许范围：{@code <= c} 的 c 上限、{@code < c} 的 c 上限。 */
    private static final double LOWER_BOUND_LE_MAX = 0.0;
    private static final double LOWER_BOUND_LT_MAX = 1.0;

    private PolarityClassifier() {
    }

    /**
     * 对句柄做极性 + 语义类型判定；绝不抛异常，判不出返回 {@code UNKNOWN}（上层按 health 型写）。
     *
     * @param handle 值句柄；{@code null} 时也返回一个 UNKNOWN 候选（{@code handle} 原样带回）
     * @return 不可变候选结论
     */
    public static HealthCandidate classify(ValueHandle handle) {
        try {
            return classifyInternal(handle);
        } catch (Throwable t) {
            if (ModLog.isEnabled()) {
                ModLog.log(ModLog.PARSE, "PolarityClassifier 分析异常，按 health 兜底 | 句柄=" + handle + " 异常=" + t);
            }
            return new HealthCandidate(handle, HealthCandidate.Kind.UNKNOWN,
                    HealthCandidate.Polarity.UNKNOWN, 0, "极性/类型分析异常，按 health 兜底：" + t);
        }
    }

    private static HealthCandidate classifyInternal(ValueHandle handle) {
        if (handle == null) {
            return new HealthCandidate(null, HealthCandidate.Kind.UNKNOWN,
                    HealthCandidate.Polarity.UNKNOWN, 0, "句柄为 null，按 health 兜底");
        }
        Field field = handle.field();
        if (field == null) {
            return new HealthCandidate(handle, HealthCandidate.Kind.UNKNOWN,
                    HealthCandidate.Polarity.UNKNOWN, 0, "句柄 field() 为 null，按 health 兜底");
        }
        FieldUsageAnalyzer.Facts facts = FieldUsageAnalyzer.analyze(handle);
        List<String> evidence = new ArrayList<>();

        // ---------- 1. 极性 ----------
        int healthSupport = 0;
        int damageSupport = 0;
        List<String> healthNotes = new ArrayList<>();
        List<String> damageNotes = new ArrayList<>();
        for (FieldUsageAnalyzer.Comparison comparison : facts.comparisons) {
            boolean deathFlow = facts.isDeathFlowMethod(comparison.method);
            if (isLowerBoundComparison(comparison)) {
                int weight = deathFlow ? 2 : 1;
                healthSupport += weight;
                healthNotes.add(comparison.describe() + (deathFlow ? " 且该比较方法调用死亡方法" : ""));
            } else if (isUpperBoundDeathThreshold(comparison) && deathFlow) {
                // 上界比较只有在"同一方法会进入死亡流程"时才算 damage 型证据，
                // 否则可能只是普通范围检查（如 if (x > 0) 走非死亡分支）。
                damageSupport += 2;
                damageNotes.add(comparison.describe() + " 且该比较方法调用死亡方法");
            }
        }
        HealthCandidate.Polarity polarity = decidePolarity(healthSupport, damageSupport,
                healthNotes, damageNotes, evidence);

        // ---------- 2. 语义类型 ----------
        boolean readByGetHealth = facts.hasReadIn(GET_HEALTH_NAMES);
        boolean writtenByHurt = facts.hasWriteIn(HURT_NAMES) || hasWriteNameContaining(facts, HURT_DAMAGE_ATTACK_TOKENS);
        boolean derivedFromTick = facts.writtenOnlyByTickLike() && facts.hasTickLikeWriteFromOtherField();

        HealthCandidate.Kind kind;
        if (readByGetHealth) {
            kind = HealthCandidate.Kind.STORAGE;
            evidence.add("被 getHealth/m_21223_ 读取（存储型）");
        } else if (writtenByHurt) {
            kind = HealthCandidate.Kind.STORAGE;
            evidence.add("被 hurt/m_6469_ 或 hurt|damage|attack 方法写入（存储型）");
        } else if (derivedFromTick) {
            kind = HealthCandidate.Kind.DERIVED;
            evidence.add("只被 tick 类方法写入且值来自其他 GETFIELD（派生型）");
        } else {
            kind = HealthCandidate.Kind.UNKNOWN;
            evidence.add("语义类型判不出（UNKNOWN）");
        }

        // ---------- 3. 读写点概况（可读性证据） ----------
        if (!facts.readSites.isEmpty() || !facts.writeSites.isEmpty()) {
            evidence.add("字节码读写点：读" + facts.readSites.size() + "/写" + facts.writeSites.size());
        }
        if (!facts.deathFlowSites.isEmpty() && healthSupport == 0 && damageSupport == 0) {
            evidence.add("存在死亡流程方法（与目标字段的比较无强关联）：" + facts.deathFlowSites.size() + " 处");
        }
        if (!facts.bytesLocated || !facts.note.isEmpty()) {
            evidence.add("字节码说明：" + (facts.note.isEmpty() ? "未拿到类字节码" : facts.note));
        }
        if (kind == HealthCandidate.Kind.UNKNOWN && polarity == HealthCandidate.Polarity.UNKNOWN) {
            evidence.add("极性/类型均判不出，按 health 型兜底写入");
        }

        int score = evidence.size();
        return new HealthCandidate(handle, kind, polarity, score, String.join("；", evidence));
    }

    /**
     * 极性取舍：先看两边是否都命中，再比权重；同分取 health（与 UNKNOWN 的兜底方向一致）。
     * 结果同时写入 {@code evidence}（人话）。
     */
    private static HealthCandidate.Polarity decidePolarity(int healthSupport, int damageSupport,
                                                           List<String> healthNotes, List<String> damageNotes,
                                                           List<String> evidence) {
        if (healthSupport == 0 && damageSupport == 0) {
            evidence.add("未找到下界比较或“上界 + 死亡流程”比较，极性判不出（按 health 型兜底）");
            return HealthCandidate.Polarity.UNKNOWN;
        }
        if (damageSupport == 0) {
            evidence.addAll(healthNotes);
            return HealthCandidate.Polarity.HEALTH_LIKE;
        }
        if (healthSupport == 0) {
            evidence.addAll(damageNotes);
            return HealthCandidate.Polarity.DAMAGE_LIKE;
        }
        // 两条都命中：比较权重（死亡流程关联 +2，普通下界比较 +1）。
        if (damageSupport > healthSupport) {
            evidence.addAll(damageNotes);
            evidence.add("同时存在下界比较(权重" + healthSupport + ")，但死亡阈值证据更强(权重" + damageSupport
                    + ")，判为 damage 型");
            return HealthCandidate.Polarity.DAMAGE_LIKE;
        }
        if (healthSupport > damageSupport) {
            evidence.addAll(healthNotes);
            evidence.add("同时存在死亡阈值比较(权重" + damageSupport + ")，但下界比较证据更强(权重"
                    + healthSupport + ")，判为 health 型");
            return HealthCandidate.Polarity.HEALTH_LIKE;
        }
        // 同分：沿 UNKNOWN 的兜底方向取 health 型，保证“判不出”和“判出但打平”行为一致。
        evidence.addAll(healthNotes);
        evidence.addAll(damageNotes);
        evidence.add("下界与死亡阈值证据同权(各" + healthSupport + "分)，按兜底方向取 health 型");
        return HealthCandidate.Polarity.HEALTH_LIKE;
    }

    /**
     * 下界比较：{@code <= c}（c ≤ 0）或 {@code < c}（c ≤ 1）——"低于/接近某个下界即死"的健康语义。
     *
     * <p>为什么 {@code < 1} 也算：不少模组把血量归一化到 [0,1] 或把"最后一滴"写成 {@code < 1}。
     * {@code == 0} 不计入：伤害计数器常见的 {@code if (counter == 0) return;} 也会命中，误判风险大，
     * 只在事实里记录、不参与极性投票。
     */
    private static boolean isLowerBoundComparison(FieldUsageAnalyzer.Comparison comparison) {
        double constant = comparison.constant;
        if (!Double.isFinite(constant)) {
            return false;
        }
        switch (comparison.operator) {
            case LE:
                return constant <= LOWER_BOUND_LE_MAX;
            case LT:
                return constant <= LOWER_BOUND_LT_MAX;
            default:
                return false;
        }
    }

    /**
     * 上界阈值比较：{@code >= c} 或 {@code > c}，c 为正（典型是 {@code >= 1}）。
     * 单独命中不算数，必须与死亡流程（{@link FieldUsageAnalyzer.Facts#isDeathFlowMethod}）同方法。
     */
    private static boolean isUpperBoundDeathThreshold(FieldUsageAnalyzer.Comparison comparison) {
        double constant = comparison.constant;
        if (!Double.isFinite(constant) || constant <= 0.0) {
            return false;
        }
        return comparison.operator == FieldUsageAnalyzer.CmpOperator.GE
                || comparison.operator == FieldUsageAnalyzer.CmpOperator.GT;
    }

    /** 是否存在"方法名包含给定关键词"的写点。 */
    private static boolean hasWriteNameContaining(FieldUsageAnalyzer.Facts facts, String[] tokens) {
        for (FieldUsageAnalyzer.WriteSite site : facts.writeSites) {
            String lower = site.method.toLowerCase(Locale.ROOT);
            for (String token : tokens) {
                if (lower.contains(token)) {
                    return true;
                }
            }
        }
        return false;
    }
}
