package cn.autoforged.star_sword_mod_1785589476.client;

/**
 * <b>E5-2：本地玩家存在性兜底决策（纯逻辑，不含 Minecraft 类型，可离线验证）</b>。
 *
 * <p>服务端把受保护玩家"恢复"了，客户端不一定同步：客户端本地实体可能被移除包摘掉
 * （{@code ClientLevel} 里查不到）、被替换成另一个实例、或只是被标了 removed。
 * 本类回答两个问题：
 * <ol>
 *   <li>要不要恢复（{@link Action}）；</li>
 *   <li>恢复时是否要回写最后快照（位置/朝向/血量）。</li>
 * </ol>
 *
 * <p>判定顺序：不受保护 → 不动作；连接已断 → 不动作（等重连/重登重建，伪造只会制造幽灵）；
 * 结构正常 → 不动作；否则按"有没有快照"决定"只重挂"还是"重挂 + 回写状态"。
 */
public final class LocalPlayerPresenceLogic {

    /** 恢复动作。 */
    public enum Action {
        /** 不动作。 */
        NONE,
        /** 只把本地玩家实体挂回客户端世界。 */
        READD,
        /** 挂回 + 回写最后快照（位置/朝向/血量），避免"立正/透明/空血"。 */
        READD_AND_RESTORE
    }

    /**
     * 一次判定输入。
     *
     * @param protectedPlayer 本地玩家是否受保护（服务端权威状态）
     * @param connected       连接是否仍可用
     * @param inLevel         {@code ClientLevel.getEntity(local.getId()) == local}
     * @param removed         本地玩家是否被标 removed
     * @param replaced        {@code level.getEntity(local.getId())} 是另一个实例（本地玩家被顶替）
     * @param hasSnapshot     是否有可回写的最后健康快照
     */
    public record State(boolean protectedPlayer, boolean connected, boolean inLevel,
                        boolean removed, boolean replaced, boolean hasSnapshot) {
    }

    /** 最后健康快照（客户端本地显示用，不是权威数据）。 */
    public record Snapshot(double x, double y, double z, float yRot, float xRot,
                           float health, int foodLevel, int tickCount) {
    }

    private LocalPlayerPresenceLogic() {
    }

    public static Action decide(State state) {
        if (state == null || !state.protectedPlayer() || !state.connected()) {
            return Action.NONE;
        }
        boolean abnormal = !state.inLevel() || state.removed() || state.replaced();
        if (!abnormal) {
            return Action.NONE;
        }
        return state.hasSnapshot() ? Action.READD_AND_RESTORE : Action.READD;
    }
}
