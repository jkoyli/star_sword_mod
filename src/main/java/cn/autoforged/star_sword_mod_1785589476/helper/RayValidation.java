package cn.autoforged.star_sword_mod_1785589476.helper;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.player.Player;

/**
 * 服务端对"客户端声称打中了谁"的校验。
 *
 * <h2>为什么要有这一步</h2>
 * <p>{@code LightningStrikePacket} 里的 {@code entityId} 来自客户端。服务端此前只校验
 * "手持星辉剑"，剩下全部相信客户端：距离、视线、以及"这次是不是 Shift 强力攻击"。
 * 结果就是改过的客户端可以对任意<b>已加载</b>实体（不只是 80 格内）点名发动归零血量路径，
 * 还能隔墙打。
 *
 * <p>客户端那侧的 80 格 pick 只是自我约束，服务端必须自己判。这里只做两件事：
 * 距离与视线；两者各有独立开关（有些服务器 {@code hasLineOfSight} 对隐身/载具会误判，
 * 所以允许单独关掉）。
 *
 * <p><b>Shift 不在这里判</b>：服务端直接读 {@code player.isShiftKeyDown()} 即可，
 * 根本不需要客户端告诉它，那个字段已经从包里删掉了。
 */
public final class RayValidation {

    private RayValidation() {
    }

    /**
     * @return 是否接受这次"命中"；拒绝时已写好日志
     */
    public static boolean accept(Player player, Entity target) {
        if (player == null || target == null) {
            return false;
        }
        double max = AttackOptions.rayMaxDistance();
        double distanceSqr = player.distanceToSqr(target);
        if (AttackOptions.rayDistanceCheck() && distanceSqr > max * max) {
            ModLog.attack("RayValidation[层=距离] 拒绝：超出服务端上限", player, target,
                    "距离=" + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(distanceSqr))
                            + " 上限=" + max);
            return false;
        }
        if (AttackOptions.rayLosCheck()) {
            boolean visible;
            try {
                visible = player.hasLineOfSight(target);
            } catch (Throwable throwable) {
                // 判定本身失败时不阻断（宁可放行也不静默失效），但把原因写清楚。
                ModLog.attack("RayValidation[层=视线] 判定异常，按放行处理", player, target,
                        "异常=" + throwable);
                return true;
            }
            if (!visible) {
                ModLog.attack("RayValidation[层=视线] 拒绝：无视线", player, target,
                        "距离=" + String.format(java.util.Locale.ROOT, "%.2f", Math.sqrt(distanceSqr)));
                return false;
            }
        }
        return true;
    }
}
