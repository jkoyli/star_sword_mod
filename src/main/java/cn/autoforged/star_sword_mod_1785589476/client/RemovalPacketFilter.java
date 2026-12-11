package cn.autoforged.star_sword_mod_1785589476.client;

import java.util.function.IntPredicate;

/**
 * <b>E5-1：实体移除包过滤（纯逻辑，不含 Minecraft 类型，可离线验证）</b>。
 *
 * <p>客户端收到 `ClientboundRemoveEntitiesPacket` 时，受保护本地玩家（以及其他已知受保护玩家）的
 * 实体 id 必须被剔除：被摘出客户端世界后，本地玩家会"立正/透明/空血"，且服务端恢复后客户端
 * 也未必重新收到 add 包。这里只做 id 集合决策，不改包结构。
 *
 * <p>约定：{@code block(id)} 返回 true 表示"这个 id 不允许被移除"；全部被拦时调用方直接丢包，
 * 部分被拦时调用方用 {@link Result#kept()} 重建一个过滤后的包。
 */
public final class RemovalPacketFilter {

    /** 过滤结果。 */
    public record Result(int[] kept, int blockedCount) {

        public boolean changed() {
            return blockedCount > 0;
        }

        public boolean emptyAfterFilter() {
            return kept.length == 0;
        }
    }

    private RemovalPacketFilter() {
    }

    /**
     * 过滤实体 id 列表。
     *
     * @param ids   原始 id 列表（可为 null/空）
     * @param block 拦截判据（true = 从列表里剔除）
     */
    public static Result filter(int[] ids, IntPredicate block) {
        if (ids == null || ids.length == 0) {
            return new Result(new int[0], 0);
        }
        int[] kept = new int[ids.length];
        int keptCount = 0;
        int blocked = 0;
        for (int id : ids) {
            if (block != null && block.test(id)) {
                blocked++;
                continue;
            }
            kept[keptCount++] = id;
        }
        if (keptCount == ids.length) {
            return new Result(ids, 0); // 无变化：返回原数组引用
        }
        int[] out = new int[keptCount];
        System.arraycopy(kept, 0, out, 0, keptCount);
        return new Result(out, blocked);
    }
}
