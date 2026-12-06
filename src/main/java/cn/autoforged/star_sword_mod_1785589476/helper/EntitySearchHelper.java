package cn.autoforged.star_sword_mod_1785589476.helper;

import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraft.world.entity.item.ItemEntity;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.item.ItemStack;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.EntityHitResult;
import net.minecraft.world.phys.HitResult;
import net.minecraft.world.phys.Vec3;

import java.util.List;
import java.util.Optional;
import java.util.UUID;

public final class EntitySearchHelper {

    public static EntityHitResult raycastEntity(Player player, Level level, double reach) {
        HitResult hit = player.pick(reach, 1.0F, false);
        if (hit instanceof EntityHitResult entityHit) {
            Entity entity = entityHit.getEntity();
            if (entity instanceof LivingEntity && entity != player) {
                ModLog.attack("raycastEntity[层=原版pick] 命中实体", player, entity, "reach=" + reach);
                return entityHit;
            }
            ModLog.attack("raycastEntity[层=原版pick] 命中实体但不是有效活体目标（自身/非LivingEntity），回退准星扫描",
                    player, entity, "reach=" + reach);
        } else {
            ModLog.attack("raycastEntity[层=原版pick] 未命中实体，回退准星扫描", player, null,
                    "reach=" + reach + " hitType=" + hit.getType());
        }
        LivingEntity fallbackTarget = findEntityInCrosshair(player, level, reach);
        if (fallbackTarget != null) {
            ModLog.attack("raycastEntity[层=准星回退] 命中实体", player, fallbackTarget);
            return new EntityHitResult(fallbackTarget);
        }
        ModLog.attack("raycastEntity[层=准星回退] 仍未命中目标", player, null);
        return null;
    }

    public static LivingEntity findEntityInCrosshair(Player player, Level level, double reach) {
        Vec3 eyePos = player.getEyePosition(1.0F);
        Vec3 lookVec = player.getViewVector(1.0F);
        Vec3 endPos = eyePos.add(lookVec.scale(reach));

        AABB searchBox = new AABB(eyePos, endPos).inflate(1.5);

        LivingEntity best = null;
        double bestDist = Double.MAX_VALUE;

        for (LivingEntity entity : level.getEntitiesOfClass(LivingEntity.class, searchBox, e -> e != player)) {
            Optional<Vec3> hit = entity.getBoundingBox().inflate(0.3).clip(eyePos, endPos);
            if (hit.isPresent()) {
                double dist = eyePos.distanceToSqr(hit.get());
                if (dist < bestDist) {
                    bestDist = dist;
                    best = entity;
                }
            }
        }

        return best;
    }

    /**
     * 范围 AoE（旧右键语义）。
     *
     * <p><b>当前无调用者</b>：范围攻击已统一收进
     * {@link StarSwordAttack#area}（Shift + 右键，逐实体落雷 + 逐实体清场）。
     * 保留这个方法只为"不删能力、只换入口"的约定，新代码请走 {@code StarSwordAttack}。
     */
    public static void aoeAttackInRadius(Level level, Player player, double radius) {
        AABB area = player.getBoundingBox().inflate(radius);
        List<LivingEntity> targets = level.getEntitiesOfClass(LivingEntity.class, area,
                e -> e != player && e.isAlive());

        ModLog.attack("aoeAttackInRadius 范围攻击", player, null,
                "radius=" + radius + " 目标数=" + targets.size());
        for (LivingEntity target : targets) {
            ModLog.attack("aoeAttackInRadius 逐目标调用 executeFullAttack", player, target);
            KillHelper.executeFullAttack(target, player, level);
        }
    }

    /**
     * 范围清场（旧 Shift+右键语义）。
     *
     * <p><b>当前无调用者</b>：已并入 {@link StarSwordAttack#area}（同一半径、逐实体落雷 + 逐实体清场）。
     * 保留只为"不删能力、只换入口"的约定。
     */
    public static void clearMobsInRadius(Level level, Player player, double radius) {
        AABB area = player.getBoundingBox().inflate(radius);
        List<LivingEntity> targets = level.getEntitiesOfClass(LivingEntity.class, area,
                e -> e != player && e.isAlive() && !(e instanceof Player));

        // remove 三项相斥（remove_mode / clear_remove / clear_hard_remove），但**任一为真都触发移除**：
        // 子项在父项关闭时依然独立生效。走哪一档由 remove_depth 决定。
        // 只有两项：「清场移除」决定摘不摘，「移除深度」决定用哪种摘法。
        // （旧的 Shift+C「移除模式」与「硬摘除」已并入移除深度，见 MechanicPlayerState#syncFromNbt 的迁移。）
        boolean remove = AttackOptions.clearRemove(player.getUUID());
        RemoveDepth depth = remove ? AttackOptions.removeDepth(player.getUUID()) : RemoveDepth.VANILLA;
        net.minecraft.server.level.ServerLevel serverLevel =
                level instanceof net.minecraft.server.level.ServerLevel sl ? sl : null;
        ModLog.attack("clearMobsInRadius shift 清场", player, null,
                "radius=" + radius + " 目标数=" + targets.size()
                        + " 移除=" + remove + " 深度=" + depth.label());
        for (LivingEntity target : targets) {
            ModLog.attack("clearMobsInRadius 逐目标调用 executeFullAttackWithHealthZero + "
                            + (remove ? depth.label() : "不移除"),
                    player, target);
            // 清场语义：只伤害 + 移除，不做反射清零（allowZeroing=false）。
            KillHelper.executeFullAttackWithHealthZero(target, player, level, false);
            if (!remove) {
                continue;
            }
            // 三档：VANILLA=普通 remove / HARD=绕开 remove 调存储方法 / LIST=不调方法直接清集合。

            // 记录档位：清场自带移除，死亡锁之后按同一档位继续；玩家中途关掉移除就不再移除。
            KillHelper.setLockProfile(target,
                    KillLockProfile.capture(player, false, remove, depth));
            if (serverLevel != null && depth == RemoveDepth.LIST) {
                EntityRemover.clearFromLists(target, serverLevel);
            } else if (serverLevel != null && depth == RemoveDepth.HARD) {
                EntityRemover.hardRemove(target, serverLevel);
            } else {
                LootHelper.forceRemoveAndDrop(target, level);
            }
        }

        clearGroundDrops(level, player, radius);
    }

    /**
     * 清场收尾：按开关清掉范围内的掉落物与经验球。
     *
     * <p>两个开关相互独立：{@link AttackOptions#clearItems}（掉落物）、{@link AttackOptions#clearXp}（经验球）。
     * 经验球只清"已经掉在地上的"，不动玩家身上已有的经验值。
     *
     * @return {@code [清掉的掉落物数, 清掉的经验球数]}
     */
    public static int[] clearGroundDrops(Level level, Player player, double radius) {
        UUID uuid = player.getUUID();
        AABB area = new AABB(player.position(), player.position()).inflate(Math.max(radius, 0.0D));
        int items = 0;
        int orbs = 0;

        if (AttackOptions.clearItems(uuid)) {
            for (ItemEntity item : level.getEntitiesOfClass(ItemEntity.class, area)) {
                item.discard();
                items++;
            }
            ModLog.attack("clearGroundDrops 清掉落物", player, null, "半径=" + radius + " 数量=" + items);
        } else {
            ModLog.attack("clearGroundDrops 跳过掉落物：开关关闭", player, null, "半径=" + radius);
        }

        if (AttackOptions.clearXp(uuid)) {
            for (net.minecraft.world.entity.ExperienceOrb orb
                    : level.getEntitiesOfClass(net.minecraft.world.entity.ExperienceOrb.class, area)) {
                orb.discard();
                orbs++;
            }
            ModLog.attack("clearGroundDrops 清经验球", player, null, "半径=" + radius + " 数量=" + orbs);
        } else {
            ModLog.attack("clearGroundDrops 跳过经验球：开关关闭", player, null, "半径=" + radius);
        }
        return new int[]{items, orbs};
    }

    public static void attractItemsInRadius(Level level, Player player) {
        // A11（可开关，按玩家）：关闭后 Shift+右键不再远距离拾取，只保留范围攻击。
        if (!AttackOptions.itemAttraction(player == null ? null : player.getUUID())) {
            ModLog.inventory("attractItemsInRadius 跳过：远距离拾取开关已关闭", player, null);
            return;
        }
        double radius = AttackOptions.areaRadius(player.getUUID());
        AABB area = player.getBoundingBox().inflate(radius);
        List<ItemEntity> items = level.getEntitiesOfClass(ItemEntity.class, area);
        for (ItemEntity itemEntity : items) {
            ItemStack stack = itemEntity.getItem();
            if (stack.isEmpty()) continue;
            ModLog.inventory("attractItemsInRadius 吸引掉落物入背包", player,
                    "物品=" + stack.getItem() + " x" + stack.getCount()
                            + " 掉落物=" + ModLog.describe(itemEntity));
            player.getInventory().add(stack);
            if (stack.isEmpty()) {
                itemEntity.discard();
            } else {
                itemEntity.setPos(player.getX(), player.getY(), player.getZ());
            }
        }
    }
}
