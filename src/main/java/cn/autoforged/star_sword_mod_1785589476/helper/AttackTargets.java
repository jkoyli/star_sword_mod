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
        LAST_HIT.clear();
    }

    /** 诊断用：当前登记的目标数。 */
    public static int size() {
        return DEPTH.size();
    }

    // ===================== 最近命中（危险区处置的目标来源） =====================

    /**
     * 一条"最近命中"记录：被命中的非玩家实体 UUID + 它的<b>运行时类</b>。
     *
     * <p>危险区（{@code attack_dispatch_hollow} / {@code attack_dispatch_swapcontainer}）处置的目标
     * 就是这一条：面板上不需要再让玩家输入类名，服务端只认"你刚打中的那个实体"。
     * 存 {@link Class} 而不是类名字符串，是因为入队时要拿它算计划（字节码/方法数）。
     *
     * @param targetId 被命中的实体 UUID
     * @param type     命中时的运行时类（{@code entity.getClass()}）
     * @param atMillis 记录时刻（诊断用）
     */
    public record Last(UUID targetId, Class<?> type, long atMillis) {
    }

    /** 玩家 UUID → 最近一次命中的非玩家实体。 */
    private static final Map<UUID, Last> LAST_HIT = new ConcurrentHashMap<>();

    /**
     * 记录一次命中（只该在服务端主线程、且目标不是玩家时调用）。
     *
     * <p>不在这里过滤玩家：本类不依赖 Minecraft 类型，也就没法判断"是不是玩家"。
     * 过滤在调用点（{@code ModForgeEvents.onAttackEntity}）做，这样纯类仍然可离线断言。
     */
    public static void recordHit(UUID playerId, UUID targetId, Class<?> type) {
        if (playerId == null || targetId == null || type == null) {
            return;
        }
        LAST_HIT.put(playerId, new Last(targetId, type, System.currentTimeMillis()));
    }

    /** 该玩家最近一次命中的非玩家实体；没有记录返回 {@code null}。 */
    public static Last last(UUID playerId) {
        return playerId == null ? null : LAST_HIT.get(playerId);
    }

    /** 忘记该玩家的最近命中（退服清理）。 */
    public static void forget(UUID playerId) {
        if (playerId != null) {
            LAST_HIT.remove(playerId);
        }
    }

    /** 诊断用：最近命中表的条目数。 */
    public static int lastSize() {
        return LAST_HIT.size();
    }
}
