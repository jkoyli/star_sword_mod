package cn.autoforged.star_sword_mod_1785589476.util;

import cn.autoforged.star_sword_mod_1785589476.helper.AttackOptions;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import net.minecraft.world.entity.LivingEntity;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/**
 * 影子字段检测与写入。
 *
 * <h2>判据（三重证据取并集）</h2>
 * <ol>
 *   <li><b>常量同值</b>：两条序列都几乎不动，且均值相等 —— 锁血时血量是常数，这条是主力；</li>
 *   <li><b>皮尔逊相关</b>：{@code |pearson(health, candidate)| >= 0.98}，且样本 ≥ 3、方差非零；</li>
 *   <li>（未实现）一阶差分相关 —— 需要更长的样本窗口才有意义，留作后续。</li>
 * </ol>
 *
 * <p>为什么不能只用"值相等"：任何恰好等于血量的常量（冷却计时器归零、渲染计数器）都会被误判。
 * 第 2 条在血量变化时能把它们排除掉；血量恒定时只能靠第 1 条，因此第 1 条额外要求
 * <b>两边都恒定</b>而不是只有候选恒定。
 *
 * <p><b>与"无差别清零"的区别</b>：这里只写<b>判据成立</b>的字段，且写的是<b>同一个目标值</b>
 * （不是 0），所以不会把目标身上其它模组的合法状态抹成 0。
 *
 * <p>整个能力由 {@link AttackOptions#shadowWrite()} 控制（默认关）。
 */
public final class ShadowFieldDetector {

    /** 相关系数阈值。 */
    public static final float CORRELATION_THRESHOLD = 0.98F;
    /** "几乎不动"的判定阈值：极差小于它视为常量。 */
    public static final float CONSTANT_RANGE_THRESHOLD = 1.0E-4F;
    /** 判定相关所需的最少样本数。 */
    public static final int MIN_SAMPLES = 3;

    private ShadowFieldDetector() {
    }

    /**
     * 找出该实体的影子字段（排除权威字段本身）。
     *
     * @param entity    目标实体
     * @param authority 当前用于写血量的权威字段（可为 null）
     * @return 影子字段路径；没有采样或判据不成立时返回空表
     */
    public static List<HealthFieldResolver.FieldPath> detect(LivingEntity entity,
                                                             HealthFieldResolver.FieldPath authority) {
        List<HealthFieldResolver.FieldPath> shadows = new ArrayList<>();
        if (entity == null) {
            return shadows;
        }
        ShadowFieldSampler.Series series = ShadowFieldSampler.series(entity);
        List<Float> healthSeries = series.healthSeries();
        Map<HealthFieldResolver.FieldPath, List<Float>> fields = series.fieldSeries();
        if (healthSeries.size() < MIN_SAMPLES) {
            return shadows;
        }
        for (Map.Entry<HealthFieldResolver.FieldPath, List<Float>> entry : fields.entrySet()) {
            HealthFieldResolver.FieldPath path = entry.getKey();
            if (path == null || sameField(path, authority)) {
                continue;
            }
            List<Float> candidate = entry.getValue();
            if (candidate.size() != healthSeries.size()) {
                continue;
            }
            if (isConstantEqual(healthSeries, candidate) || correlated(healthSeries, candidate)) {
                shadows.add(path);
            }
        }
        return shadows;
    }

    /**
     * 把影子字段一起写成同一个值。
     *
     * <p>只写"判据成立"的那些，并且<b>先写影子、后写权威</b>的反向也安全：两边同值，谁最后写都一样。
     * 返回写入成功的条数，便于日志核对。
     */
    public static int writeShadows(LivingEntity entity, float value) {
        if (entity == null || !AttackOptions.shadowWrite()) {
            return 0;
        }
        HealthFieldResolver.FieldPath authority = null;
        try {
            authority = HealthFieldResolver.resolve(entity);
        } catch (Throwable ignored) {
        }
        List<HealthFieldResolver.FieldPath> shadows = detect(entity, authority);
        int written = 0;
        for (HealthFieldResolver.FieldPath shadow : shadows) {
            if (shadow.write(entity, value)) {
                written++;
            }
        }
        if (written > 0) {
            ModLog.attack("ShadowFieldDetector 影子字段一并写入", null, entity,
                    "数量=" + written + " value=" + value + " 权威="
                            + (authority == null ? "未解析" : ShadowFieldSampler.describe(authority.targetField())));
        }
        return written;
    }

    private static boolean sameField(HealthFieldResolver.FieldPath a, HealthFieldResolver.FieldPath b) {
        return a != null && b != null && a.targetField() != null && a.targetField().equals(b.targetField());
    }

    /** 两条序列都"几乎不动"且均值相等。 */
    private static boolean isConstantEqual(List<Float> health, List<Float> candidate) {
        if (range(health) >= CONSTANT_RANGE_THRESHOLD || range(candidate) >= CONSTANT_RANGE_THRESHOLD) {
            return false;
        }
        return Math.abs(mean(health) - mean(candidate)) < CONSTANT_RANGE_THRESHOLD;
    }

    /**
     * 皮尔逊相关判定。任一条方差为 0 时返回 false（不是"无关"，而是"算不了"——
     * 这种情况交给 {@link #isConstantEqual} 处理）。
     */
    private static boolean correlated(List<Float> x, List<Float> y) {
        if (x.size() < MIN_SAMPLES || x.size() != y.size()) {
            return false;
        }
        double mx = mean(x);
        double my = mean(y);
        double sxy = 0.0D;
        double sxx = 0.0D;
        double syy = 0.0D;
        for (int i = 0; i < x.size(); i++) {
            double dx = x.get(i) - mx;
            double dy = y.get(i) - my;
            sxy += dx * dy;
            sxx += dx * dx;
            syy += dy * dy;
        }
        if (sxx <= 1.0E-12D || syy <= 1.0E-12D) {
            return false;
        }
        double r = sxy / Math.sqrt(sxx * syy);
        return Math.abs(r) >= CORRELATION_THRESHOLD;
    }

    private static double mean(List<Float> values) {
        double sum = 0.0D;
        for (float v : values) {
            sum += v;
        }
        return values.isEmpty() ? 0.0D : sum / values.size();
    }

    private static double range(List<Float> values) {
        if (values.isEmpty()) {
            return 0.0D;
        }
        double min = Double.MAX_VALUE;
        double max = -Double.MAX_VALUE;
        for (float v : values) {
            min = Math.min(min, v);
            max = Math.max(max, v);
        }
        return max - min;
    }
}
