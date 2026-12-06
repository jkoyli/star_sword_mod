package cn.autoforged.star_sword_mod_1785589476.discovery;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import net.minecraft.server.MinecraftServer;
import net.minecraft.world.entity.LivingEntity;

import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import java.util.regex.Pattern;

/**
 * P1 差分定位：<b>不依赖字段名</b>，用"施加一次已知伤害 → 比对前后所有 float/double 字段"找出
 * "哪个字段是血量"。
 *
 * <h2>核心假设（写清楚，方便以后推翻）</h2>
 * <p>一次真实的伤害落地后，读 {@code getHealth()} 的<b>存储字段</b>必然在自己的值上减去这段伤害。
 * 于是对每个字段算 {@code Δ = 快照前值 − 当前值}：真正的血量字段 {@code Δ > 0} 且约等于期望伤害；
 * 而位置/旋转/动画/冷却等噪声字段要么没变，要么变化量对不上。这就是我们唯一的信号来源。
 *
 * <h2>评分规则（全部写进 evidence，报告里可见）</h2>
 * <ul>
 *   <li><b>+3 命中期望</b>：{@code |Δ − expectedDelta| <= max(1e-3, expectedDelta*0.05)}。
 *       这是最强证据：数值幅度都对得上，基本就是"伤害被写进了这个字段"。</li>
 *   <li><b>+2 方向正确</b>：{@code Δ > 0}（值下降）。伤害让血量<b>变小</b>，所以用
 *       "快照前值 − 当前值"而不是反方向，正数才代表"掉了多少"。</li>
 *   <li><b>+1 量纲合理</b>：{@code 0 < 当前值 <= maxHealth*1.5}。排除掉 countdown、tick 计数器、
 *       经验值这类一旦变化就跑到血量量级之外的大数/负数。</li>
 *   <li><b>+1 名字弱命中</b>：字段名（大小写不敏感）含 {@code health}/{@code hp}/{@code life}。
 *       <b>只是弱先验</b>：目标是不依赖字段名，但名字命中时把候选排在前面有利于报告阅读，
 *       且能捞出"这次没被伤害改动但明显是血量"的字段（例如满血被减免的场景）。</li>
 *   <li><b>+1 继承链声明</b>：声明类满足
 *       {@code LivingEntity.class.isAssignableFrom(declaringClass)}，即字段声明在 LivingEntity
 *       或其子类上。这是"实体自身语义段"和 {@code Entity}/{@code Object} 基础噪声段（坐标、朝向、
 *       计数字段大量集中在这里）的分界线。</li>
 * </ul>
 * <p>最多 8 分。排序：分数降序 → HEALTH_LIKE 优先 → 名字命中优先 → 字段字典序（保证报告可复现）。
 * 只保留 {@code Δ != 0} 或名字命中的字段，最多 {@link DiscoveryOptions#maxCandidates()} 个。
 *
 * <h2>Kind / Polarity 的分工</h2>
 * <p>本组件只回答"谁在跟着伤害变化"，所以 {@link HealthCandidate.Kind} 一律给
 * {@link HealthCandidate.Kind#UNKNOWN}；极性在 {@code Δ > 0} 时给
 * {@link HealthCandidate.Polarity#HEALTH_LIKE}，否则给 {@code UNKNOWN}。
 * 真正区分 STORAGE/COMPUTED/DERIVED 与 DAMAGE_LIKE 由别的组件负责。
 *
 * <h2>派生字段复核（为什么必须做）</h2>
 * <p>"每 tick 从别处同步的副本"也会在伤害后的下一 tick 里跟着变，所以它在 {@link #diff} 里同样
 * 拿到高分。区别在于：<b>真存储字段在伤害后保持住新值，派生字段会继续被重算</b>——典型表现是
 * 攻击当帧读到的还是旧值/中间值，下一 tick 被真值覆盖（回弹或再次变动）。因此本类提供<b>排队复核</b>：
 * <ol>
 *   <li>{@link #diff} 出结果后调用 {@link #recheck(LivingEntity, List, int)} 登记一个
 *       {@code <UUID, Pending>}，记住每个候选"登记当刻的读数"；</li>
 *   <li>外部（服务端 tick 钩子）每 tick 调 {@link #tickRecheck(MinecraftServer)}；</li>
 *   <li>到期时重新读值：值稳定 → 保留 {@code UNKNOWN}；值回弹/被覆盖 → 标记
 *       {@link HealthCandidate.Kind#DERIVED} 并降权（见 {@link #evaluate(Pending)}）。</li>
 * </ol>
 * <p>如果接不上 tick 钩子，也可以用纯函数 {@link #looksDerived(LivingEntity, Field, float)}
 * 做一次"单点复核"：它只说"这个字段已经偏离了刚受伤时的读数"，判不出"偏离后是不是真血量"，
 * 所以弱于排队复核；正式结论仍以排队复核为准。
 *
 * <h2>硬约束</h2>
 * <p>本类<b>纯只读</b>：只 {@code get*} 字段，从不 {@code set*}。全程 try/catch，
 * 任何失败都只记日志并返回空列表，绝不把异常抛给调用方。不引用 {@code AttackOptions} /
 * {@code ReflectionHelper}，只依赖 discovery 包 + MC 类型 + ModLog。
 */
public final class HealthDiffer {

    // ===================== 常量 =====================

    /** 字段名弱先验：health / hp / life（大小写不敏感）。 */
    private static final Pattern NAME_HINT = Pattern.compile("health|hp|life", Pattern.CASE_INSENSITIVE);

    /** 判定"值真的变了"的阈值。读取同一块内存几乎无噪声，取极小值只为躲开 ±0.0 / 浮点尾差。 */
    private static final float CHANGE_EPS = 1e-6F;

    /** 排队复核时判定"窗口内漂移"的阈值（比 CHANGE_EPS 宽：自然回血/持续伤害都会造成小幅变化）。 */
    private static final float RECHECK_EPS = 1e-3F;

    /** 单次复核最多记多少 tick，防止外部传进离谱值。 */
    private static final int MAX_RECHECK_TICKS = 200;

    /** 未结算复核的硬上限：防止外部忘记 tick 导致 map 无限增长。 */
    private static final int MAX_PENDING = 64;

    /** 已消耗的 tick 计数：{@link #tickRecheck} 每被调用一次 +1。 */
    private static final AtomicLong TICKS = new AtomicLong();

    /** 待复核队列：实体 UUID → 登记时抽的样。用 ConcurrentHashMap 只为"万一被跨线程读"时不炸，语义仍是主线程单写。 */
    private static final Map<UUID, Pending> PENDING = new ConcurrentHashMap<>();

    /**
     * 候选排序：分数降序 → HEALTH_LIKE 优先 → 名字命中优先 → 字段名 → 声明类名（可复现）。
     * 所有 handle 可能为空（防御性），比较器内全部做空值兜底。
     */
    private static final Comparator<HealthCandidate> ORDER = (a, b) -> {
        int byScore = Integer.compare(b.score, a.score);
        if (byScore != 0) {
            return byScore;
        }
        int byPolarity = Boolean.compare(b.polarity == HealthCandidate.Polarity.HEALTH_LIKE,
                a.polarity == HealthCandidate.Polarity.HEALTH_LIKE);
        if (byPolarity != 0) {
            return byPolarity;
        }
        int byNameHint = Boolean.compare(nameHit(fieldOf(b)), nameHit(fieldOf(a)));
        if (byNameHint != 0) {
            return byNameHint;
        }
        String nameA = fieldName(a);
        String nameB = fieldName(b);
        int byField = nameA.compareTo(nameB);
        if (byField != 0) {
            return byField;
        }
        return declaringName(a).compareTo(declaringName(b));
    };

    /**
     * 允许 {@code new HealthDiffer()} 的用法（方法都是静态，实例调用同样编译通过），
     * 也允许直接 {@code HealthDiffer.snapshot(...)}。两种接线方式都不影响语义。
     */
    public HealthDiffer() {
    }

    // ===================== 快照 =====================

    /** 采集一个实体的全字段快照；失败返回 {@code null}（调用方按"这次没法比对"处理）。 */
    public static FieldSnapshot snapshot(LivingEntity entity) {
        if (entity == null) {
            return null;
        }
        try {
            return FieldSnapshot.capture(entity);
        } catch (Throwable t) {
            ModLog.log(ModLog.PARSE, "差分快照失败：" + safeDescribe(entity), t);
            return null;
        }
    }

    // ===================== 差分 =====================

    /**
     * 比对"受伤前快照"与"受伤后的实体"，产出按可信度排序的候选列表。
     *
     * <p>方向约定：{@code Δ = before − after}，所以<b>正数=掉血</b>。{@code expectedDelta}
     * 是期望掉血量（一般用 {@code before.healthAtSnapshot() - entity.getHealth()} 取实际落地值，
     * 比用"配置伤害值"更准——伤害可能被护甲/抗性/无敌帧削减）。
     *
     * @param before        受伤前快照；{@code null} 时直接返回空列表
     * @param entityAfter   受伤后的同一实体（允许对象不同但语义相同；按 {@code before} 的字段集合比对）
     * @param expectedDelta 期望掉血量，应 {@code > 0}；{@code <= 0} / NaN 时跳过 +3 规则
     * @return 不可变的候选列表（最多 {@link DiscoveryOptions#maxCandidates()} 个），永不 {@code null}
     */
    public static List<HealthCandidate> diff(FieldSnapshot before, LivingEntity entityAfter, float expectedDelta) {
        List<HealthCandidate> result = new ArrayList<>();
        if (before == null || before.entity() == null || entityAfter == null) {
            return List.of();
        }
        try {
            FieldSnapshot after = FieldSnapshot.capture(entityAfter);
            // 快照对象之间若根本不是一个实体（调用方传错），不做任何比对，避免把无关字段报成血量。
            if (!sameEntity(before.entity(), entityAfter)) {
                ModLog.log(ModLog.PARSE, "差分跳过：前后不是同一个实体 before=" + safeDescribe(before.entity())
                        + " after=" + safeDescribe(entityAfter));
                return List.of();
            }
            float maxHealth = safeMaxHealth(entityAfter);
            boolean expectedValid = Float.isFinite(expectedDelta) && expectedDelta > 0F;
            float tolerance = expectedValid ? Math.max(1e-3F, expectedDelta * 0.05F) : 0F;

            for (Field field : before.fields()) {
                try {
                    Float b = before.get(field);
                    Float a = after.get(field);
                    if (b == null || a == null || !Float.isFinite(b) || !Float.isFinite(a)) {
                        continue;
                    }
                    float delta = b - a;
                    boolean moved = Math.abs(delta) > CHANGE_EPS;
                    boolean nameHit = nameHit(field);
                    // 只保留"本次伤害真的动过"或"名字像血量"的字段，其它噪声直接丢
                    if (!moved && !nameHit) {
                        continue;
                    }

                    int score = 0;
                    StringBuilder evidence = new StringBuilder(128);
                    evidence.append("Δ=").append(fmt(delta))
                            .append("(前=").append(fmt(b))
                            .append("→后=").append(fmt(a)).append(')');

                    if (expectedValid && Math.abs(delta - expectedDelta) <= tolerance) {
                        score += 3;
                        evidence.append(" 命中期望Δ=").append(fmt(expectedDelta))
                                .append("±").append(fmt(tolerance)).append("(+3)");
                    }
                    if (delta > 0F) {
                        score += 2;
                        evidence.append(" 值下降(+2)");
                    }
                    if (a > 0F && a <= maxHealth * 1.5F) {
                        score += 1;
                        evidence.append(" 后值在血量量级(0,").append(fmt(maxHealth * 1.5F)).append("](+1)");
                    } else {
                        evidence.append(" 后值越界(0,").append(fmt(maxHealth * 1.5F)).append("](+0)");
                    }
                    if (nameHit) {
                        score += 1;
                        evidence.append(" 名字命中(+1)");
                    }
                    if (isDeclaredOnLivingEntityChain(field)) {
                        score += 1;
                        evidence.append(" LivingEntity链声明(+1)");
                    }
                    evidence.append(" 声明者=").append(field.getDeclaringClass().getName())
                            .append(" 类型=").append(field.getType().getSimpleName());

                    HealthCandidate.Kind kind = HealthCandidate.Kind.UNKNOWN;
                    HealthCandidate.Polarity polarity = delta > 0F
                            ? HealthCandidate.Polarity.HEALTH_LIKE
                            : HealthCandidate.Polarity.UNKNOWN;
                    ValueHandle handle = new ValueHandle(entityAfter, field,
                            "实体继承链(" + field.getDeclaringClass().getSimpleName() + ")");
                    result.add(new HealthCandidate(handle, kind, polarity, score, evidence.toString()));
                } catch (Throwable ignored) {
                    // 单个字段比对失败不影响其它字段
                }
            }

            result.sort(ORDER);
            int limit = Math.max(1, DiscoveryOptions.maxCandidates());
            if (result.size() > limit) {
                result = new ArrayList<>(result.subList(0, limit));
            }

            ModLog.log(ModLog.PARSE, "差分比对 " + safeDescribe(entityAfter)
                    + " 期望Δ=" + (expectedValid ? fmt(expectedDelta) : "?")
                    + " 快照字段=" + before.size()
                    + " 候选=" + result.size()
                    + " 上限=" + limit
                    + (result.isEmpty() ? "（没有字段跟随本次伤害变化）" : ""));
            return result;
        } catch (Throwable t) {
            ModLog.log(ModLog.PARSE, "差分比对失败：" + safeDescribe(entityAfter), t);
            return List.of();
        }
    }

    // ===================== 派生字段复核：排队版（推荐） =====================

    /**
     * 登记一次"稍后复核"。{@code diff} 之后调用，把每个候选<b>此刻</b>的读数记下来；
     * {@code afterTicks} 个 tick 之后由 {@link #tickRecheck(MinecraftServer)} 结算。
     *
     * <p>为什么记"此刻读数"而不是"受伤前读数"：重新读一次才知道候选当前是否已经停在原地，
     * 而不需要信任 evidence 字符串。登记时若字段已不可读（实体被移除、句柄失效）就跳过该候选。
     *
     * <p>同一实体重复登记时<b>后到覆盖先到</b>（离现在更近、用的值更新）。队列有硬上限
     * {@value #MAX_PENDING}，满了丢一个最老的，防止外部忘记 tick 时无界增长。
     *
     * @param entity     被复核实体；{@code null} 时忽略
     * @param candidates 待复核候选；{@code null}/空时忽略
     * @param afterTicks 多少 tick 后结算，内部收敛到 {@code [1, 200]}
     */
    public static void recheck(LivingEntity entity, List<HealthCandidate> candidates, int afterTicks) {
        if (entity == null || candidates == null || candidates.isEmpty()) {
            return;
        }
        try {
            int ticks = Math.max(1, Math.min(afterTicks, MAX_RECHECK_TICKS));
            UUID uuid = entity.getUUID();
            Pending pending = new Pending(entity, uuid, TICKS.get() + ticks);
            for (HealthCandidate candidate : candidates) {
                try {
                    if (candidate == null || candidate.handle == null) {
                        continue;
                    }
                    float value = candidate.handle.read();
                    if (!Float.isFinite(value)) {
                        continue;
                    }
                    pending.values.add(new TrackedValue(candidate, value));
                } catch (Throwable ignored) {
                    // 单个候选登记失败不影响其它候选
                }
            }
            if (pending.values.isEmpty()) {
                return;
            }
            while (PENDING.size() >= MAX_PENDING) {
                evictOne();
            }
            PENDING.put(uuid, pending);
            ModLog.log(ModLog.PARSE, "派重复核登记 " + safeDescribe(entity)
                    + " 候选=" + pending.values.size() + " 结算=" + ticks + "t 后"
                    + " 当前队列=" + PENDING.size());
        } catch (Throwable t) {
            ModLog.log(ModLog.PARSE, "派重复核登记失败：" + safeDescribe(entity), t);
        }
    }

    /**
     * 每 tick 调一次（服务端 tick 钩子）。结算所有到期的复核，返回<b>更新后的候选副本</b>。
     *
     * <p>返回值语义：原 {@link HealthCandidate} 是不可变对象，所以"降权/改 Kind"只能产生新对象。
     * 调用方应把返回值当作该实体候选列表的新版本使用；返回值里只包含<b>本次结算</b>的候选
     * （稳定字段也原样返回，只是 evidence 追加了复核结论）。日志已经在这里打过，
     * 调用方即使忽略返回值也能从日志里看到结论。
     *
     * @param server 服务端实例，只用于日志/空值判定；允许 {@code null}（等价于"现在不能结算"）
     * @return 本次结算产生的候选副本，永不 {@code null}
     */
    public static List<HealthCandidate> tickRecheck(MinecraftServer server) {
        List<HealthCandidate> updated = new ArrayList<>();
        try {
            long now = TICKS.incrementAndGet();
            if (PENDING.isEmpty()) {
                return updated;
            }
            List<Pending> due = new ArrayList<>();
            for (Iterator<Map.Entry<UUID, Pending>> it = PENDING.entrySet().iterator(); it.hasNext(); ) {
                Map.Entry<UUID, Pending> entry = it.next();
                if (entry.getValue().dueTick <= now) {
                    due.add(entry.getValue());
                    it.remove();
                }
            }
            for (Pending pending : due) {
                try {
                    updated.addAll(evaluate(pending, server));
                } catch (Throwable t) {
                    ModLog.log(ModLog.PARSE, "派重复核结算失败：" + safeDescribe(pending.entity), t);
                }
            }
        } catch (Throwable t) {
            ModLog.log(ModLog.PARSE, "派重复核 tick 失败", t);
        }
        return updated;
    }

    /** 当前排队中的复核数（诊断/接线自检用）。 */
    public static int pendingCount() {
        return PENDING.size();
    }

    /** 清空排队（实体世界卸载/关服时调用，避免残留引用）。 */
    public static void clearPending() {
        try {
            PENDING.clear();
        } catch (Throwable ignored) {
            // 清空失败不影响主流程
        }
    }

    /**
     * 结算单个 Pending。
     *
     * <p>判定规则（写清楚，方便以后调参）：
     * <ul>
     *   <li><b>窗口内稳定</b>（{@code |当前−登记值| <= RECHECK_EPS}）：保持 {@code UNKNOWN}，
     *       evidence 追加"窗口内保持 X"——这是拒绝"派生"的最有力证据；</li>
     *   <li><b>回弹/被覆盖</b>（HEALTH_LIKE 且当前值比登记值<b>更大</b>）：伤害后本该维持新低值，
     *       却又涨回去，说明有别的逻辑在重算/同步这个字段 → 标 {@link HealthCandidate.Kind#DERIVED}，
     *       score −3（下限 0），evidence 记录两个读数；</li>
     *   <li><b>继续下降</b>（HEALTH_LIKE 且当前值更小）：可能只是持续伤害/多段攻击，<b>不足以</b>
     *       判派生，只 score −1 并在 evidence 里提示"窗口内继续下降，结论需人工确认"；</li>
     *   <li><b>极性未知</b>（{@code Δ<=0}、仅靠名字命中活下来的字段）：任何漂移都无法判断方向，
     *       按"被重算"处理 → 标 DERIVED、score −2，这是保守的失败方向（宁可不信它）。</li>
     * </ul>
     */
    private static List<HealthCandidate> evaluate(Pending pending, MinecraftServer server) {
        List<HealthCandidate> updated = new ArrayList<>();
        LivingEntity entity = pending.entity;
        if (entity == null || entity.isRemoved()) {
            ModLog.log(ModLog.PARSE, "派重复核丢弃（实体已移除）：" + pending.uuid);
            return updated;
        }
        for (TrackedValue tracked : pending.values) {
            try {
                HealthCandidate candidate = tracked.candidate;
                ValueHandle handle = candidate.handle;
                if (handle == null || !handle.isStillValid()) {
                    ModLog.log(ModLog.PARSE, "派重复核丢弃（句柄失效）：" + safeDescribe(entity) + " " + candidate);
                    continue;
                }
                float current = handle.read();
                if (!Float.isFinite(current)) {
                    ModLog.log(ModLog.PARSE, "派重复核丢弃（读数非法）：" + safeDescribe(entity) + " " + candidate);
                    continue;
                }
                float drift = current - tracked.scheduledValue;
                boolean moved = Math.abs(drift) > RECHECK_EPS;

                HealthCandidate.Kind kind = HealthCandidate.Kind.UNKNOWN;
                HealthCandidate.Polarity polarity = candidate.polarity;
                int score = candidate.score;
                String verdict;
                if (!moved) {
                    verdict = "窗口内保持" + fmt(current) + "（未发现覆盖/回弹）";
                } else if (polarity == HealthCandidate.Polarity.HEALTH_LIKE) {
                    if (drift > 0F) {
                        kind = HealthCandidate.Kind.DERIVED;
                        score = Math.max(0, score - 3);
                        verdict = "回弹/被覆盖：" + fmt(tracked.scheduledValue) + "→" + fmt(current)
                                + "（派生字段嫌疑，score-3）";
                    } else {
                        score = Math.max(0, score - 1);
                        verdict = "窗口内继续下降：" + fmt(tracked.scheduledValue) + "→" + fmt(current)
                                + "（可能是持续伤害，不据此判派生，score-1）";
                    }
                } else {
                    kind = HealthCandidate.Kind.DERIVED;
                    score = Math.max(0, score - 2);
                    verdict = "极性未知且窗口内漂移：" + fmt(tracked.scheduledValue) + "→" + fmt(current)
                            + "（按被重算处理，score-2）";
                }
                String evidence = candidate.evidence + "｜排队复核@" + (pending.dueTick)
                        + "t：" + verdict;
                HealthCandidate copy = new HealthCandidate(candidate.handle, kind, polarity, score, evidence);
                updated.add(copy);
                ModLog.log(ModLog.PARSE, "派重复核结算 " + safeDescribe(entity)
                        + " 字段=" + describeField(candidate) + " 判定=" + kind
                        + " score=" + candidate.score + "→" + score + " " + verdict);
            } catch (Throwable ignored) {
                // 单个候选结算失败不影响其它候选
            }
        }
        return updated;
    }

    // ===================== 派生字段复核：纯函数版（轻量备选） =====================

    /**
     * 单点复核（不做排队的备选方案）：判断"这个字段是否已经偏离了刚受伤时的读数"。
     *
     * <p>语义：{@code expectedAfter} 是"施加伤害后立刻读到的值"。如果现在再读，值已经和它不同，
     * 说明在两次读取之间字段被别的逻辑写过/重算过 → 很像派生字段，写进去也留不住。
     *
     * <p>局限（也是为什么正式判定用排队复核）：
     * <ul>
     *   <li>只能判"变了"，判不出"变了以后是不是刚好等于真实血量"；真存储字段在持续伤害/自然回血下
     *       也会变，会被误标；</li>
     *   <li>覆盖"先回弹再被写回"这种中间过程需要多采样，单点看不见；</li>
     *   <li>读失败/静态/非 float-double 时返回 {@code false}（判不出就不降权，避免误伤真字段）。</li>
     * </ul>
     *
     * @return 偏离预期读数时 {@code true}；无法判断时恒 {@code false}
     */
    public static boolean looksDerived(LivingEntity entity, Field field, float expectedAfter) {
        if (entity == null || field == null || !Float.isFinite(expectedAfter)) {
            return false;
        }
        try {
            if (Modifier.isStatic(field.getModifiers())) {
                return false;
            }
            Class<?> type = field.getType();
            if (type != float.class && type != double.class) {
                return false;
            }
            field.setAccessible(true);
            float current = type == double.class ? (float) field.getDouble(entity) : field.getFloat(entity);
            if (!Float.isFinite(current)) {
                return false;
            }
            float tolerance = Math.max(RECHECK_EPS, Math.abs(expectedAfter) * 0.01F);
            return Math.abs(current - expectedAfter) > tolerance;
        } catch (Throwable ignored) {
            return false;
        }
    }

    // ===================== 内部工具 =====================

    /** 一次待结算的复核。 */
    private static final class Pending {
        final LivingEntity entity;
        final UUID uuid;
        final long dueTick;
        final List<TrackedValue> values = new ArrayList<>(4);

        Pending(LivingEntity entity, UUID uuid, long dueTick) {
            this.entity = entity;
            this.uuid = uuid;
            this.dueTick = dueTick;
        }
    }

    /** 单个候选在登记当刻的读数。 */
    private static final class TrackedValue {
        final HealthCandidate candidate;
        final float scheduledValue;

        TrackedValue(HealthCandidate candidate, float scheduledValue) {
            this.candidate = candidate;
            this.scheduledValue = scheduledValue;
        }
    }

    /** 队列满时丢一个（ConcurrentHashMap 的迭代顺序不保证，丢谁都行：只是防无界）。 */
    private static void evictOne() {
        try {
            for (UUID key : PENDING.keySet()) {
                PENDING.remove(key);
                ModLog.log(ModLog.PARSE, "派重复核队列已满，丢弃最老的一项 uuid=" + key);
                return;
            }
        } catch (Throwable ignored) {
            // 丢弃失败就保持原样
        }
    }

    private static boolean sameEntity(LivingEntity a, LivingEntity b) {
        if (a == b) {
            return true;
        }
        try {
            return a.getUUID().equals(b.getUUID());
        } catch (Throwable t) {
            return false;
        }
    }

    private static float safeMaxHealth(LivingEntity entity) {
        try {
            float max = entity.getMaxHealth();
            return Float.isFinite(max) && max > 0F ? max : 20F;
        } catch (Throwable t) {
            return 20F;
        }
    }

    private static boolean isDeclaredOnLivingEntityChain(Field field) {
        try {
            return LivingEntity.class.isAssignableFrom(field.getDeclaringClass());
        } catch (Throwable t) {
            return false;
        }
    }

    private static boolean nameHit(Field field) {
        return field != null && NAME_HINT.matcher(field.getName()).find();
    }

    private static Field fieldOf(HealthCandidate candidate) {
        return candidate == null || candidate.handle == null ? null : candidate.handle.field();
    }

    private static String fieldName(HealthCandidate candidate) {
        Field field = fieldOf(candidate);
        return field == null ? "" : field.getName();
    }

    private static String declaringName(HealthCandidate candidate) {
        Field field = fieldOf(candidate);
        if (field == null) {
            return "";
        }
        try {
            return field.getDeclaringClass().getName();
        } catch (Throwable t) {
            return "";
        }
    }

    private static String describeField(HealthCandidate candidate) {
        Field field = fieldOf(candidate);
        if (field == null) {
            return "?";
        }
        try {
            return field.getDeclaringClass().getSimpleName() + "." + field.getName();
        } catch (Throwable t) {
            return field.getName();
        }
    }

    private static String safeDescribe(LivingEntity entity) {
        try {
            return ModLog.describe(entity);
        } catch (Throwable t) {
            return String.valueOf(entity);
        }
    }

    /** 统一的小数格式（报告可读，不追求精度）。 */
    private static String fmt(float value) {
        if (!Float.isFinite(value)) {
            return String.valueOf(value);
        }
        return String.format(Locale.ROOT, "%.3f", value);
    }
}
