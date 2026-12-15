package cn.autoforged.star_sword_mod_1785589476.helper;

import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;

import javax.annotation.Nullable;

/**
 * 死亡锁要"重放"的<b>攻击档位</b>——记下这次攻击到底用了哪些手段，之后每 tick 的压制按它来。
 *
 * <h2>为什么需要它</h2>
 * <p>此前死亡锁的每 tick 压制是<b>写死</b>的一套动作：星辉伤害 + 虚空伤害 + 无条件反射清零。
 * 于是出现三种不一致：
 * <ul>
 *   <li>玩家只用星辉伤害（没开全部伤害类型），死亡锁却照样三件套；</li>
 *   <li>玩家在清场里关了"移除"，死亡锁仍然自说自话地压制（虽然它本来不调 remove，但语义上没人能确认）；</li>
 *   <li>玩家关了反射清零，死亡锁那条链仍会清零（这条已由 total 开关兜住，但"是否重放"仍不清楚）。</li>
 * </ul>
 *
 * <p>改成"按原调用重放"：{@link #capture} 在加锁那一刻记录本次攻击实际用了什么，
 * {@code enforceLockedTarget} 只重放记录过的部分，并<b>每 tick 重新读一次玩家开关</b>——
 * 玩家中途关掉某项，下一 tick 就不再做那件事。
 *
 * <h2>四个轴</h2>
 * <table border="1">
 *   <caption>记录什么 → 压制时怎么用</caption>
 *   <tr><th>字段</th><th>含义</th><th>压制时</th></tr>
 *   <tr><td>{@link #allDamageTypes}</td><td>原调用是否用了"全部伤害类型"</td>
 *       <td>为真且玩家此刻仍开着，才重放 30 种伤害；否则只打星辉伤害</td></tr>
 *   <tr><td>{@link #zeroing}</td><td>原调用是否做了反射清零</td>
 *       <td>为真且清零总闸仍开着，才清零</td></tr>
 *   <tr><td>{@link #remove}</td><td>原调用是否带"移除"这一步</td>
 *       <td>为真且玩家此刻仍开着移除，才按 {@link #removeDepth} 移除并解锁</td></tr>
 *   <tr><td>{@link #removeDepth}</td><td>移除用哪一档</td><td>同上</td></tr>
 * </table>
 *
 * <p>不可变；{@code null} 时用 {@link #starSwordOnly()} 兜底（只打星辉伤害，不清理、不移除）。
 */
public final class KillLockProfile {

    /** 清场移除被总闸挡住（{@code attack_clear_remove} 关闭）。 */
    public static final String BLOCKED_CLEAR_REMOVE_OFF = "clear-remove-off";
    /** 目标是玩家、但 {@code attack_remove_including_players} 关闭，不纳入清场移除。 */
    public static final String BLOCKED_PLAYER_REMOVE_OFF = "player-remove-off";

    /** 原调用是否使用"全部伤害类型"（A2）。 */
    public final boolean allDamageTypes;
    /** 原调用是否执行了反射清零。 */
    public final boolean zeroing;
    /** 原调用是否包含"移除实体"这一步。 */
    public final boolean remove;
    /** 若包含移除，用哪一档。 */
    public final RemoveDepth removeDepth;
    /** 本次移除的目标是否是玩家（用于每 tick 重新核对 {@code attack_remove_including_players}）。 */
    public final boolean playerTarget;

    private KillLockProfile(boolean allDamageTypes, boolean zeroing, boolean remove, RemoveDepth removeDepth,
                            boolean playerTarget) {
        this.allDamageTypes = allDamageTypes;
        this.zeroing = zeroing;
        this.remove = remove;
        this.removeDepth = removeDepth == null ? RemoveDepth.LIST : removeDepth;
        this.playerTarget = playerTarget;
    }

    /** 兜底档：只打星辉伤害，不清零、不移除。 */
    public static KillLockProfile starSwordOnly() {
        return new KillLockProfile(false, false, false, RemoveDepth.LIST, false);
    }

    /**
     * 记录本次攻击实际用了什么。
     *
     * @param owner           发起攻击的玩家（{@code null} = 后台/离线投掷者，按全局默认值取开关）
     * @param zeroing         本次调用是否真的执行了反射清零
     * @param remove          本次调用之后是否会移除实体（清场路径为真，左键为假）
     * @param removeDepth     若会移除，用哪一档
     */
    public static KillLockProfile capture(@Nullable Player owner, boolean zeroing,
                                          boolean remove, @Nullable RemoveDepth removeDepth) {
        return capture(owner, zeroing, remove, removeDepth, false);
    }

    /**
     * 带"目标是否玩家"的重载：玩家目标的移除档位还要每 tick 核对
     * {@code attack_remove_including_players}（开关关掉就不再摘中玩家）。
     */
    public static KillLockProfile capture(@Nullable Player owner, boolean zeroing,
                                          boolean remove, @Nullable RemoveDepth removeDepth,
                                          boolean playerTarget) {
        java.util.UUID ownerId = owner == null ? null : owner.getUUID();
        return new KillLockProfile(
                AttackOptions.allDamageTypes(ownerId),
                zeroing,
                remove,
                removeDepth == null ? AttackOptions.removeDepth(ownerId) : removeDepth,
                playerTarget);
    }

    /**
     * 清场移除规则（纯判定）：{@code clear_remove} 决定摘不摘，玩家是否纳入由
     * {@code remove_including_players} 决定。返回 {@code null} 表示应执行移除；否则返回 blockedBy 条件 id。
     */
    public static String removalBlockedBy(boolean clearRemove, boolean playerTarget,
                                          boolean includePlayers) {
        if (!clearRemove) {
            return BLOCKED_CLEAR_REMOVE_OFF;
        }
        if (playerTarget && !includePlayers) {
            return BLOCKED_PLAYER_REMOVE_OFF;
        }
        return null;
    }

    /** 日志用短描述。 */
    public String describe() {
        return "伤害=" + (allDamageTypes ? "星辉+全部类型" : "仅星辉")
                + " 反射清零=" + (zeroing ? "是" : "否")
                + " 移除=" + (remove ? removeDepth.label() : "否")
                + (playerTarget ? " 目标=玩家" : "");
    }

    /** 便捷：该锁是否还愿意对 {@code target} 做"移除"。 */
    public boolean wantsRemove(@Nullable Player owner) {
        if (!remove) {
            return false;
        }
        if (owner == null) {
            // 归属玩家离线：按加锁那一刻的记录重放，不等他上线（否则 A2+A7 在离线场景直接退化）。
            return true;
        }
        // 玩家在线：中途关掉"清场移除"就不再移除；这点必须每 tick 重新读，不能只信加锁时的快照。
        if (playerTarget) {
            // 玩家目标还必须每 tick 核对 attack_remove_including_players，关掉即不再摘中玩家。
            return AttackOptions.clearRemove(owner.getUUID())
                    && AttackOptions.removeIncludingPlayers(owner.getUUID());
        }
        return AttackOptions.clearRemove(owner.getUUID());
    }

    /** 便捷：{@code target} 已死时是否需要补掉落（与原调用同口径，交给 LootHelper 的单次保证）。 */
    public static boolean isNull(@Nullable KillLockProfile profile) {
        return profile == null;
    }

    /** 便于日志：实体名 + 档位。 */
    public String describe(LivingEntity target) {
        return (target == null ? "?" : target.getName().getString()) + "｜" + describe();
    }
}
