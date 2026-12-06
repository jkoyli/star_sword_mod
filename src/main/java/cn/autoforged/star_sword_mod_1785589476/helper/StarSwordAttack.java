package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.entity.ModEntities;
import cn.autoforged.star_sword_mod_1785589476.entity.StarBoltProjectile;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;

import javax.annotation.Nullable;
import java.util.ArrayList;
import java.util.List;

/**
 * 星辉剑的三套攻击逻辑，每套都对应一种 {@link LightningKind}：落雷在哪、打谁、怎么打，
 * 全在这里，{@code item}/{@code packet} 只负责"什么时候调用"。
 *
 * <table border="1">
 *   <caption>触发 → 攻击</caption>
 *   <tr><th>触发</th><th>落雷位置</th><th>攻击</th></tr>
 *   <tr><td>{@link #ray}（左键命中实体）</td><td>该实体中心</td><td>单体：{@code executeFullAttack}；
 *       Shift 时为归零血量 + 补刀</td></tr>
 *   <tr><td>{@link #projectileImpact}（右键投射物）</td><td>命中点 / 引爆点</td>
 *       <td>落点溅射（半径 {@code AttackOptions.projectileSplash(uuid)}）</td></tr>
 *   <tr><td>{@link #area}（Shift + 右键）</td><td>半径内**每个实体**的位置</td>
 *       <td>逐实体清场（{@code executeFullAttackWithHealthZero} + 移除），玩家只受攻击不剥实体</td></tr>
 * </table>
 *
 * <p>全部在服务端主线程执行（包处理器已 {@code enqueueWork}，物品 {@code use} 也在服务端）。
 */
public final class StarSwordAttack {

    private StarSwordAttack() {
    }

    /**
     * 左键：射线命中实体 → 在该实体处降下彩雷（{@link LightningKind#RAY}），并施加单体攻击。
     *
     * <p><b>左键的唯一入口</b>：原版近战（{@code AttackEntityEvent}）与客户端射线
     * （{@code LightningStrikePacket}）都调这里，两个入口不再各写一份"攻击 + 彩雷 + 雷鸣"。
     * 新增左键行为只改这个方法。
     *
     * @param shift 是否按住 Shift（老"强力攻击"语义：血量归零 + 延迟补刀）
     */
    public static void ray(ServerLevel level, ServerPlayer player, LivingEntity target, boolean shift) {
        Vec3 center = target.getBoundingBox().getCenter();
        EffectHelper.spawnTintedLightning(level, center, LightningKind.RAY);
        if (shift) {
            // 只有强力攻击配雷鸣：普通命中每次一道雷音会盖过战斗音效
            EffectHelper.playThunder(level, center);
        }
        ModLog.attack("StarSwordAttack.ray 左键命中降彩雷", player, target,
                "shift=" + shift + " 调用=" + (shift ? "executeFullAttackWithHealthZero" : "executeFullAttack"));
        if (shift) {
            KillHelper.executeFullAttackWithHealthZero(target, player, level);
            if (!(target instanceof Player)) {
                KillHelper.scheduleDelayedKill(target, player, level);
            }
        } else {
            KillHelper.executeFullAttack(target, player, level);
        }
    }

    /**
     * 右键投射物：在命中点 / 引爆点降下彩雷（{@link LightningKind#PROJECTILE}），
     * 并对落点周围做一次溅射攻击。
     *
     * @param directHit 被直接撞到的实体（可为 null）；即使溅射半径为 0，它也会挨这一下
     */
    public static void projectileImpact(ServerLevel level, @Nullable ServerPlayer player, Vec3 at,
                                        @Nullable Entity directHit) {
        EffectHelper.spawnTintedLightning(level, at, LightningKind.PROJECTILE);
        EffectHelper.playThunder(level, at);

        double splash = AttackOptions.projectileSplash(player == null ? null : player.getUUID());
        List<LivingEntity> targets = new ArrayList<>();
        if (directHit instanceof LivingEntity direct && direct.isAlive() && direct != player) {
            targets.add(direct);
        }
        for (LivingEntity nearby : livingWithin(level, at, splash, player)) {
            if (!targets.contains(nearby)) {
                targets.add(nearby);
            }
        }
        ModLog.attack("StarSwordAttack.projectileImpact 投射物命中降彩雷", player, null,
                "pos=" + at + " 溅射=" + splash + " 目标数=" + targets.size()
                        + " 直接命中=" + (directHit == null ? "无" : directHit.getName().getString()));
        if (player == null) {
            // 投掷者已离线：只保留视觉，不追究伤害归属
            return;
        }
        for (LivingEntity target : targets) {
            KillHelper.executeFullAttack(target, player, level);
        }
    }

    /**
     * Shift + 右键：扫描可配置半径内的所有实体，在每个实体位置降下彩雷
     * （{@link LightningKind#AREA}），随后逐实体清场。
     *
     * <p>半径只有一个来源 {@link AttackOptions#areaRadius()}，<b>不许在这里写死</b>——
     * 后续要接进机制面板做滑杆。
     */
    public static void area(ServerLevel level, ServerPlayer player) {
        double radius = AttackOptions.areaRadius(player.getUUID());
        // 先收掉落物：下面的清场会把范围内的掉落物 discard 掉
        EntitySearchHelper.attractItemsInRadius(level, player);

        List<LivingEntity> targets = livingWithin(level, player.position(), radius, player);
        List<Vec3> strikePoints = new ArrayList<>(targets.size());
        for (LivingEntity target : targets) {
            strikePoints.add(target.getBoundingBox().getCenter());
        }
        int bolts = EffectHelper.spawnTintedLightning(level, strikePoints, LightningKind.AREA);
        EffectHelper.playThunder(level, player.position());
        ModLog.attack("StarSwordAttack.area 范围清场逐个降彩雷", player, null,
                "半径=" + radius + " 目标数=" + targets.size() + " 落雷=" + bolts);

        // remove 三项相斥（remove_mode / clear_remove / clear_hard_remove），但**任一为真都触发移除**：
        // 子项在父项关闭时依然独立生效。
        // 只有两项：「清场移除」决定摘不摘，「移除深度」决定用哪种摘法。
        // （旧的 Shift+C「移除模式」与「硬摘除」已并入移除深度，见 MechanicPlayerState#syncFromNbt 的迁移。）
        boolean remove = AttackOptions.clearRemove(player.getUUID());
        RemoveDepth depth = remove ? AttackOptions.removeDepth(player.getUUID()) : RemoveDepth.VANILLA;
        ModLog.attack("StarSwordAttack.area 清场闸门", player, null,
                "移除=" + remove + " 深度=" + depth.label());
        for (LivingEntity target : targets) {
            if (target instanceof Player) {
                // 玩家走原右键的 AoE 语义（普通全力一击），不做"归零 + 摘实体"：
                // 对玩家摘实体会绕过防御层的重生/复活路径。清场也不做反射清零。
                KillHelper.executeFullAttack(target, player, level, false);
                continue;
            }
            // 清场语义：只伤害 + 移除，不做反射清零（allowZeroing=false）。
            KillHelper.executeFullAttackWithHealthZero(target, player, level, false);
            if (!remove) {
                // 只杀不删：尸体交给原版死亡流程，不给 remove/硬摘除留下"被拦截"的机会。
                continue;
            }
            // 三档：VANILLA=普通 remove / HARD=绕开 remove 调存储方法 / LIST=不调方法直接清集合。
            // 不允许绕过（移除模式或硬摘除开关关）时强制 VANILLA。

            // 记录档位：清场自带移除，死亡锁之后按同一档位继续；玩家中途关掉移除就不再移除。
            KillHelper.setLockProfile(target,
                    KillLockProfile.capture(player, false, remove, depth));
            switch (depth) {
                case LIST -> EntityRemover.clearFromLists(target, level);
                case HARD -> EntityRemover.hardRemove(target, level);
                default -> LootHelper.forceRemoveAndDrop(target, level);
            }
        }

        // 收尾：按开关清掉落物 / 经验球（两个开关互相独立）。
        EntitySearchHelper.clearGroundDrops(level, player, radius);
    }

    /**
     * 右键：向前丢出星辉投射物。
     *
     * <p>起点取眼睛位置前方 0.8 格（避免一出生就撞到自己），方向取视线方向，
     * 速度取 {@link AttackOptions#projectileSpeed()}；投射物自己负责"被改变/命中就落雷"。
     */
    public static void throwProjectile(ServerLevel level, ServerPlayer player) {
        StarBoltProjectile projectile = ModEntities.STAR_BOLT.get().create(level);
        if (projectile == null) {
            ModLog.attack("StarSwordAttack.throwProjectile 失败：实体类型 create 返回 null", player, null);
            return;
        }
        Vec3 look = player.getViewVector(1.0F).normalize();
        Vec3 start = player.getEyePosition().add(look.scale(0.8D));
        projectile.moveTo(start.x, start.y, start.z, player.getYRot(), player.getXRot());
        projectile.setOwner(player);
        level.addFreshEntity(projectile);
        projectile.launch(look);
        level.playSound(null, player.getX(), player.getY(), player.getZ(),
                SoundEvents.TRIDENT_THROW, SoundSource.PLAYERS, 1.0F, 1.4F);
        ModLog.attack("StarSwordAttack.throwProjectile 投掷星辉投射物", player, null,
                "起点=" + start + " 方向=" + look + " 速度=" + AttackOptions.projectileSpeed()
                        + " 射程=" + AttackOptions.projectileRange());
    }

    /** 半径内的活体（排除自己）。半径 0 时只包含与落点同点的实体，由调用方另行补直接命中。 */
    public static List<LivingEntity> livingWithin(ServerLevel level, Vec3 center, double radius, @Nullable Entity exclude) {
        double r = Math.max(radius, 0.0D);
        AABB area = new AABB(center, center).inflate(r);
        return level.getEntitiesOfClass(LivingEntity.class, area,
                entity -> entity != exclude && entity.isAlive());
    }
}
