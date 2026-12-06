package cn.autoforged.star_sword_mod_1785589476.discovery;

import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

import javax.annotation.Nullable;
import java.lang.reflect.Field;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * P4：把发现结果接进写入路径（"本体不在实体上"时的唯一写入入口）。
 *
 * <h2>它解决什么</h2>
 * <p>常规三层（字段 → 同步键 → setHealth）都假设"血量存在实体自己身上"。当真实血量在
 * 一个控制器对象里（藏在模组静态 Map 中）时，三层全部无效。本类用
 * {@link ObjectGraphWalker}（实体内引用）+ {@link StaticRootWalker}（模组静态根）找到候选，
 * 用 {@link PolarityClassifier} 判断方向，再按方向写入。
 *
 * <h2>极性约定（已裁定）</h2>
 * <p>{@link HealthCandidate.Polarity#DAMAGE_LIKE} 写 {@code 1.0}（越过常见死亡阈值）；
 * 其余（含 {@code UNKNOWN}）按调用方给的 {@code value}（默认 0）写——
 * <b>判不出也照写</b>，不因为极性不明而放弃。
 *
 * <h2>三重安全阀（默认关闭，打开后也不乱杀）</h2>
 * <ol>
 *   <li><b>归属过滤</b>：静态根扫出来的持有者必须"引用着当前目标实体"（实例字段 / Map 值 /
 *       集合元素里的直接同一对象）才允许写。否则一个静态表里的 200 个控制器会被一次全写死。</li>
 *   <li><b>候选上限</b>：{@link DiscoveryOptions#maxCandidates()}，按分数排序后最多写前几个。</li>
 *   <li><b>写后复读</b>：写完立刻读回，确认真的写进去了；失败换下一个。</li>
 * </ol>
 *
 * <p>线程：只在服务端主线程调用（攻击路径已保证）。
 */
public final class DiscoveryWriter {

    private DiscoveryWriter() {
    }

    /**
     * 尝试用"发现到的对象根字段"写入血量。
     *
     * @return {@code true} 表示已处理（调用方不要再走常规三层）；{@code false} 表示没发现可用目标，
     *         调用方应继续常规流程
     */
    public static boolean tryWrite(LivingEntity target, @Nullable Player actor, float value) {
        if (target == null || !DiscoveryOptions.writeBackEnabled()) {
            return false;
        }
        List<HealthCandidate> candidates = discover(target, actor, true);
        if (candidates.isEmpty()) {
            return false;
        }
        for (HealthCandidate candidate : candidates) {
            if (candidate == null || !candidate.writable()) {
                continue;
            }
            float death = candidate.deathValue(value);
            if (!candidate.handle.write(death)) {
                continue;
            }
            float readBack = candidate.handle.read();
            if (Float.isNaN(readBack) || Float.compare(readBack, death) != 0) {
                continue;
            }
            ModLog.attack("DiscoveryWriter 已按发现结果写入", actor, target,
                    "字段=" + candidate.handle + " 值=" + death + " 极性=" + candidate.polarity
                            + " 分数=" + candidate.score);
            return true;
        }
        ModLog.attack("DiscoveryWriter 候选都写不进，回退常规三层", actor, target,
                "候选数=" + candidates.size());
        return false;
    }

    /**
     * 收集该实体相关的候选（只读，不写）。
     *
     * @param filterByRelation 是否只保留"引用着该实体"的持有者（静态根扫描必须开，实例字段可关）
     */
    public static List<HealthCandidate> discover(LivingEntity target, @Nullable Player actor,
                                                 boolean filterByRelation) {
        List<HealthCandidate> out = new ArrayList<>();
        if (target == null) {
            return out;
        }
        int dropped = 0;

        // 1) 实体内引用图（哪怕只走到一层，也能覆盖 "proxy → controller" 这种形态）
        if (DiscoveryOptions.staticRootsEnabled()) {
            try {
                for (ValueHandle handle : ObjectGraphWalker.walk(target, "实体引用图")) {
                    if (!isFloatCapable(handle)) {
                        continue;
                    }
                    out.add(PolarityClassifier.classify(handle));
                }
            } catch (Throwable t) {
                ModLog.attack("DiscoveryWriter 实体引用图扫描失败", actor, target, "异常=" + t);
            }

            // 2) 模组静态根（本体不在实体上时的唯一来源）。
            // 扫描范围以"目标实体所属 mod 的包"为准（+ 本模组包 + 显式白名单），
            // 这样别的 mod 的静态表也能进范围，而不是只扫我们自己。
            try {
                for (ValueHandle handle : StaticRootWalker.walk(target.getClass())) {
                    if (!isFloatCapable(handle)) {
                        continue;
                    }
                    if (filterByRelation && !references(handle.owner(), target)) {
                        dropped++;
                        continue;
                    }
                    out.add(PolarityClassifier.classify(handle));
                }
                ModLog.attack("DiscoveryWriter 静态根扫描范围", actor, target,
                        "包=" + StaticRootWalker.scanPrefixes(target.getClass()));
            } catch (Throwable t) {
                ModLog.attack("DiscoveryWriter 静态根扫描失败", actor, target, "异常=" + t);
            }
        }

        // 排序：分数降序 → 存储型优先 → health 型优先（damage 型反而靠后，避免误写方向）
        out.sort(Comparator
                .comparingInt((HealthCandidate c) -> c.score).reversed()
                .thenComparingInt(c -> c.kind == HealthCandidate.Kind.STORAGE ? 0 : 1)
                .thenComparingInt(c -> c.polarity == HealthCandidate.Polarity.DAMAGE_LIKE ? 1 : 0));

        int max = DiscoveryOptions.maxCandidates();
        List<HealthCandidate> limited = out.size() > max ? new ArrayList<>(out.subList(0, max)) : out;
        if (dropped > 0) {
            ModLog.attack("DiscoveryWriter 丢掉不相关的静态根持有者", actor, target, "数量=" + dropped);
        }
        if (!limited.isEmpty()) {
            DiscoveryReport.log(target, limited);
        }
        return limited;
    }

    /** 句柄是否是能写的 float/double（ValueHandle 已保证类型，这里只挡 null）。 */
    private static boolean isFloatCapable(ValueHandle handle) {
        return handle != null && handle.field() != null && handle.isStillValid();
    }

    /**
     * {@code owner} 是否直接引用着 {@code target}（只看一层：实例字段 / Map 值 / 集合元素）。
     *
     * <p>为什么不递归：静态根里的持有者可能上千个，递归判定会把扫描成本放大一个量级；
     * 一层够用的原因是"控制器 → 代理实体"这类关联通常是直接字段。
     */
    private static boolean references(Object owner, Object target) {
        if (owner == null || target == null) {
            return false;
        }
        if (owner == target) {
            return true;
        }
        for (Class<?> type = owner.getClass(); type != null && type != Object.class; type = type.getSuperclass()) {
            for (Field field : type.getDeclaredFields()) {
                if (Modifier.isStatic(field.getModifiers())) {
                    continue;
                }
                try {
                    field.setAccessible(true);
                    Object value = field.get(owner);
                    if (value == null) {
                        continue;
                    }
                    if (value == target) {
                        return true;
                    }
                    if (value instanceof Map<?, ?> map) {
                        for (Object element : map.values()) {
                            if (element == target) {
                                return true;
                            }
                        }
                    } else if (value instanceof Collection<?> collection) {
                        for (Object element : collection) {
                            if (element == target) {
                                return true;
                            }
                        }
                    }
                } catch (Throwable ignored) {
                    // 单个字段读不到不影响判定
                }
            }
        }
        return false;
    }
}
