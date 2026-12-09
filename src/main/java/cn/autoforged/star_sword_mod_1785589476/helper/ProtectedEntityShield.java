package cn.autoforged.star_sword_mod_1785589476.helper;

import java.util.Collection;
import java.util.Map;
import java.util.function.IntPredicate;

/**
 * "受保护且存活"实体的<b>纯 JDK 判定核心</b>：给 Netty 出站层（{@link OutgoingChannelGuard}）提供
 * 无状态、线程安全、可离线自测的拦截决策。
 *
 * <h2>为什么单独一层</h2>
 * <p>出站拦截运行在 <b>Netty 事件循环线程</b>上，不能在那里读 Minecraft 世界结构（level / entity 查询
 * 都不是线程安全的）。所以把"谁受保护且还活着"收缩成一份<b>不可变快照</b>（服务端线程每 tick 重建），
 * 事件循环只做集合查找 + 一个"是否合法移除"的谓词。这样：
 * <ul>
 *   <li>判定逻辑纯 JDK，可离线单测（{@code tools/ProtectedEntityShieldTest}）；</li>
 *   <li>没有锁：快照引用原子替换，读侧无阻塞；</li>
 *   <li>合法移除（登出/踢出/换维度/重生）由调用方传入谓词放行，不把"合法移除被吞 → 幽灵实体"的
 *       老问题带回来（见 {@link OutgoingFilter} 类注释）。</li>
 * </ul>
 *
 * <h2>判定</h2>
 * <ul>
 *   <li>移除包：逐 id 判定，<b>剔除</b>受保护且存活、且不是合法移除的 id；</li>
 *   <li>击杀包：目标 id 命中同样条件则整包丢弃。</li>
 * </ul>
 */
// [DEFENSE-MARK] 防御：出站移除/击杀拦截的纯 JDK 决策核心（线程安全、可离线自测）。
public final class ProtectedEntityShield {

    /** 结果封装：过滤后的 id 数组 + 是否发生了变化。 */
    public static final class Filtered {
        public final int[] ids;
        public final boolean changed;
        public final int blocked;

        Filtered(int[] ids, boolean changed, int blocked) {
            this.ids = ids;
            this.changed = changed;
            this.blocked = blocked;
        }

        public boolean isEmpty() {
            return ids == null || ids.length == 0;
        }
    }

    /** 不可变快照：实体 id → 受保护且权威血量 &gt; 0。整份替换，读侧无锁。 */
    private volatile Map<Integer, Boolean> snapshot = Map.of();

    /** 最近一次刷新被纳入快照的实体数（诊断用）。 */
    public int snapshotSize() {
        return snapshot.size();
    }

    /**
     * 用新的 id 集合整体替换快照（服务端线程调用）。
     *
     * <p>刷新失败/空集合时调用方应<b>保留旧快照</b>（清空会让拦截静默失效）。
     */
    public void refresh(Collection<Integer> protectedAliveIds) {
        if (protectedAliveIds == null || protectedAliveIds.isEmpty()) {
            snapshot = Map.of();
            return;
        }
        java.util.Map<Integer, Boolean> next = new java.util.HashMap<>(protectedAliveIds.size() * 2);
        for (Integer id : protectedAliveIds) {
            if (id != null) {
                next.put(id, Boolean.TRUE);
            }
        }
        snapshot = Map.copyOf(next);
    }

    /** 该实体是否"受保护且存活"（只读快照）。 */
    public boolean isProtectedAlive(int entityId) {
        return snapshot.containsKey(entityId);
    }

    /** 攻击性移除判定：受保护且存活、且不是合法移除。 */
    public boolean shouldBlock(int entityId, IntPredicate legitimateRemoval) {
        if (!isProtectedAlive(entityId)) {
            return false;
        }
        return legitimateRemoval == null || !legitimateRemoval.test(entityId);
    }

    /**
     * 过滤一份移除包里的实体 id 列表。
     *
     * @param ids              原 id 数组（不会被修改）
     * @param legitimateRemoval 合法移除判定（可空 = 没有合法移除标记）
     */
    public Filtered filterRemoveIds(int[] ids, IntPredicate legitimateRemoval) {
        if (ids == null || ids.length == 0) {
            return new Filtered(ids, false, 0);
        }
        int[] kept = new int[ids.length];
        int keptCount = 0;
        int blocked = 0;
        boolean changed = false;
        for (int id : ids) {
            if (shouldBlock(id, legitimateRemoval)) {
                blocked++;
                changed = true;
            } else {
                kept[keptCount++] = id;
            }
        }
        if (!changed) {
            return new Filtered(ids, false, 0);
        }
        if (keptCount == 0) {
            return new Filtered(new int[0], true, blocked);
        }
        int[] trimmed = new int[keptCount];
        System.arraycopy(kept, 0, trimmed, 0, keptCount);
        return new Filtered(trimmed, true, blocked);
    }

    /** 清空快照（停机/换存档）。 */
    public void clear() {
        snapshot = Map.of();
    }
}
