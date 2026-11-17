package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.networking.ModMessages;
import net.minecraft.core.BlockPos;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.sounds.SoundEvents;
import net.minecraft.sounds.SoundSource;
import net.minecraft.world.entity.EntityType;
import net.minecraft.world.entity.LightningBolt;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;

import java.util.ArrayList;
import java.util.Collection;
import java.util.List;

public final class EffectHelper {

    /**
     * 生成一道**带类型标记**的闪电：实体由服务端生成，类型随实体 id 一起广播给同维度客户端，
     * 客户端按类型配色。
     *
     * <p>所有落雷都必须走这里。直接 {@code EntityType.LIGHTNING_BOLT.create(...)} 再
     * {@code addFreshEntity} 的话，客户端拿不到归属标记，闪电会是原版灰白。
     *
     * @return 生成成功的实体；{@code create} 失败（返回 null）时返回 {@code null}
     */
    public static LightningBolt spawnTintedLightning(ServerLevel level, Vec3 pos, LightningKind kind) {
        if (level == null || pos == null || kind == null) {
            return null;
        }
        LightningBolt bolt = createBolt(level, pos);
        if (bolt == null) {
            return null;
        }
        ModMessages.sendLightningTint(level, kind, new int[]{bolt.getId()});
        return bolt;
    }

    public static LightningBolt spawnTintedLightning(ServerLevel level, BlockPos pos, LightningKind kind) {
        return spawnTintedLightning(level, Vec3.atBottomCenterOf(pos), kind);
    }

    /**
     * 批量落雷：一次范围清场可能几百道，合并成<b>一条</b>标记包，不逐道往返。
     *
     * @return 实际生成的闪电数
     */
    public static int spawnTintedLightning(ServerLevel level, Collection<Vec3> positions, LightningKind kind) {
        if (level == null || positions == null || positions.isEmpty() || kind == null) {
            return 0;
        }
        List<Integer> ids = new ArrayList<>(positions.size());
        for (Vec3 pos : positions) {
            LightningBolt bolt = createBolt(level, pos);
            if (bolt != null) {
                ids.add(bolt.getId());
            }
        }
        if (!ids.isEmpty()) {
            ModMessages.sendLightningTint(level, kind, ids.stream().mapToInt(Integer::intValue).toArray());
        }
        return ids.size();
    }

    private static LightningBolt createBolt(ServerLevel level, Vec3 pos) {
        LightningBolt bolt = EntityType.LIGHTNING_BOLT.create(level);
        if (bolt == null) {
            return null;
        }
        bolt.setPos(pos.x, pos.y, pos.z);
        bolt.setVisualOnly(true);
        level.addFreshEntity(bolt);
        return bolt;
    }

    /** 落雷音效：只放雷鸣，不放冲击音（一次范围清场几十道，冲击音会糊成噪音）。 */
    public static void playThunder(ServerLevel level, Vec3 pos) {
        if (level == null || pos == null) {
            return;
        }
        level.playSound(null, pos.x, pos.y, pos.z,
                SoundEvents.LIGHTNING_BOLT_THUNDER, SoundSource.WEATHER, 10000.0F, 1.0F);
    }

    /** 兼容旧调用：不带类型时按"范围清场"配色。 */
    public static void spawnLightningAt(Level level, BlockPos pos, boolean visualOnly) {
        if (level instanceof ServerLevel serverLevel) {
            spawnTintedLightning(serverLevel, Vec3.atBottomCenterOf(pos), LightningKind.AREA);
        }
    }

    /** 兼容旧调用：雷鸣 + 冲击音 + 按"范围清场"配色的闪电。 */
    public static void spawnLightningWithSound(ServerLevel level, BlockPos pos) {
        spawnTintedLightning(level, Vec3.atBottomCenterOf(pos), LightningKind.AREA);
        playThunder(level, Vec3.atBottomCenterOf(pos));
        level.playSound(null, pos.getX(), pos.getY(), pos.getZ(),
                SoundEvents.LIGHTNING_BOLT_IMPACT, SoundSource.WEATHER, 2.0F, 1.0F);
    }
}
