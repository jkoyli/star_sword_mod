package cn.autoforged.star_sword_mod_1785589476.util;

import net.minecraft.world.entity.LivingEntity;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 影子字段采样器：每次写血量<b>之前</b>记一次"当前血量 + 每个候选字段的值"，供
 * {@link ShadowFieldDetector} 判断"谁在跟着血量一起动"。
 *
 * <h2>为什么需要影子字段</h2>
 * <p>有些实体会把血量镜像到第二个字段（客户端镜像、渲染插值、第三方模组缓存的副本）。
 * 只改权威字段时，镜像会在下一个 tick 把旧值写回来——表现就是"改了又变回去"。
 * 之前只能用"无差别清零"把所有可疑浮点一起扫成 0 硬压，代价是误伤别的状态。
 *
 * <h2>采样窗口</h2>
 * <p>只保留最近 {@value #WINDOW} 个采样点：影子字段的判据是"短期同步"，长期历史会掺入
 * 血量自然变化的噪声。窗口满后丢最旧的一个。
 *
 * <p>本类只在 {@code attack_shadow_write} 打开时才被调用（每个写入动作一次），默认完全静默。
 * 线程安全：按实体 UUID 分桶，每桶内部同步。
 */
public final class ShadowFieldSampler {

    /** 采样窗口长度。 */
    public static final int WINDOW = 8;

    /** UUID → 该实体的时间序列。 */
    private static final Map<UUID, Series> SERIES = new ConcurrentHashMap<>();

    private ShadowFieldSampler() {
    }

    /** 记录一次采样：当前 {@code getHealth()} 与每个候选字段的值。 */
    public static void observe(LivingEntity entity) {
        if (entity == null) {
            return;
        }
        List<HealthFieldResolver.FieldPath> candidates;
        try {
            candidates = HealthFieldResolver.candidates(entity);
        } catch (Throwable ignored) {
            return;
        }
        if (candidates.isEmpty()) {
            return;
        }
        float health;
        try {
            health = entity.getHealth();
        } catch (Throwable ignored) {
            return;
        }
        Series series = SERIES.computeIfAbsent(entity.getUUID(), id -> new Series());
        series.add(health, candidates, entity);
    }

    /** 取该实体的序列快照（没有采样时返回空序列）。 */
    public static Series series(LivingEntity entity) {
        if (entity == null) {
            return new Series();
        }
        return SERIES.getOrDefault(entity.getUUID(), new Series());
    }

    /** 停机清理：序列按 UUID 存，跨存档必须丢掉，否则旧实体的序列会被复用。 */
    public static void resetAll() {
        SERIES.clear();
    }

    /** 一个实体的时间序列。读取方法都返回防御性拷贝。 */
    public static final class Series {

        private final List<Float> health = new ArrayList<>(WINDOW);
        private final Map<HealthFieldResolver.FieldPath, List<Float>> fields = new LinkedHashMap<>();

        private synchronized void add(float healthValue, List<HealthFieldResolver.FieldPath> candidates,
                                      LivingEntity entity) {
            push(health, healthValue);
            for (HealthFieldResolver.FieldPath path : candidates) {
                if (path == null) {
                    continue;
                }
                float value = path.read(entity);
                if (Float.isNaN(value)) {
                    // 路径在当前实例上失效（换了 owner / 字段被移除）：本条不记录，等下次重建
                    continue;
                }
                push(fields.computeIfAbsent(path, key -> new ArrayList<>(WINDOW)), value);
            }
        }

        private static void push(List<Float> target, float value) {
            if (target.size() >= WINDOW) {
                target.remove(0);
            }
            target.add(value);
        }

        public synchronized List<Float> healthSeries() {
            return new ArrayList<>(health);
        }

        public synchronized Map<HealthFieldResolver.FieldPath, List<Float>> fieldSeries() {
            Map<HealthFieldResolver.FieldPath, List<Float>> copy = new LinkedHashMap<>();
            fields.forEach((path, values) -> copy.put(path, new ArrayList<>(values)));
            return copy;
        }

        public synchronized int size() {
            return health.size();
        }
    }

    /** 便于日志：某个 {@link Field} 的短名。 */
    public static String describe(Field field) {
        return field == null ? "?" : field.getDeclaringClass().getSimpleName() + "." + field.getName();
    }
}
