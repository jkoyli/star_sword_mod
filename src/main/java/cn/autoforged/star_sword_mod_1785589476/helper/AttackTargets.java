package cn.autoforged.star_sword_mod_1785589476.helper;

import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 「当前正在被星辉剑攻击的目标」表 —— 带<b>引用计数</b>。
 *
 * <h2>为什么需要引用计数</h2>
 * <p>这条登记是给 {@code LivingEntityMixin} 的两层兜底用的：目标在攻击窗口内被其它模组
 * 限伤/写血回去时，`hurt` RETURN 与 `setHealth` RETURN 会把血量压回 0。
 *
 * <p>此前用的是一个 {@code Set}，而攻击链是<b>嵌套</b>的：
 * {@code executeFullAttackWithHealthZero} 先登记，内部再调 {@code executeFullAttack}，
 * 内层 {@code finally} 把同一个 UUID 移除了 —— 于是外层后续那段（写血量、补刀、强制掉落）
 * 全部落在"无人保护"的窗口里，两层兜底静默失效。
 *
 * <p>改成计数后：进 +1、出 -1，**归零才真正消失**，嵌套调用不再互相抹除登记。
 *
 * <p>线程安全：服务端主线程常用，但网络包线程也会读，统一用 {@link ConcurrentHashMap}。
 */
public final class AttackTargets {

    /** UUID → 当前嵌套深度。不存在表示"没有正在进行的攻击"。 */
    private static final Map<UUID, Integer> DEPTH = new ConcurrentHashMap<>();

    private AttackTargets() {
    }

    /** 进入一次攻击窗口（可嵌套，每次进入都要配对 {@link #exit}）。 */
    public static void enter(UUID targetId) {
        if (targetId == null) {
            return;
        }
        DEPTH.merge(targetId, 1, Integer::sum);
    }

    /** 退出一次攻击窗口；计数归零时移除登记。 */
    public static void exit(UUID targetId) {
        if (targetId == null) {
            return;
        }
        DEPTH.computeIfPresent(targetId, (id, depth) -> depth <= 1 ? null : depth - 1);
    }

    /** 该目标当前是否处在攻击窗口内（Mixin 兜底的唯一判据）。 */
    public static boolean isTarget(UUID targetId) {
        if (targetId == null) {
            return false;
        }
        Integer depth = DEPTH.get(targetId);
        return depth != null && depth > 0;
    }

    /** 停机清理（防止跨存档残留）。 */
    public static void clear() {
        DEPTH.clear();
    }

    /** 诊断用：当前登记的目标数。 */
    public static int size() {
        return DEPTH.size();
    }
}
