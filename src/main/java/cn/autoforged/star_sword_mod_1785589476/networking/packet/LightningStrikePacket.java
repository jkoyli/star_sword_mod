package cn.autoforged.star_sword_mod_1785589476.networking.packet;

import cn.autoforged.star_sword_mod_1785589476.helper.ModConstants;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.helper.RayValidation;
import cn.autoforged.star_sword_mod_1785589476.helper.StarSwordAttack;
import net.minecraft.core.BlockPos;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.world.entity.Entity;
import net.minecraft.world.entity.LivingEntity;
import net.minecraftforge.network.NetworkEvent;

import javax.annotation.Nullable;
import java.util.function.Supplier;

/**
 * 客户端射线命中后的闪电请求包：只携带目标方块位置与实体 ID。
 * <p>服务端在 {@link #handle} 中自行校验距离、视线与目标有效性（{@link RayValidation}），不信任客户端输入；
 * 只有手持星辉剑且校验通过的左键命中才会触发闪电。
 */
public class LightningStrikePacket {

    private final BlockPos pos;
    private final int entityId;

    public LightningStrikePacket(BlockPos pos, int entityId) {
        this.pos = pos;
        this.entityId = entityId;
    }

    public static void encode(LightningStrikePacket msg, FriendlyByteBuf buf) {
        buf.writeBlockPos(msg.pos);
        buf.writeVarInt(msg.entityId);
    }

    public static LightningStrikePacket decode(FriendlyByteBuf buf) {
        return new LightningStrikePacket(buf.readBlockPos(), buf.readVarInt());
    }

    public static void handle(LightningStrikePacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            ServerPlayer player = ctx.get().getSender();
            if (player == null) {
                ModLog.attack("LightningStrikePacket.handle 被拒：sender 为 null", null, null);
                return;
            }
            if (player.level().isClientSide) {
                ModLog.attack("LightningStrikePacket.handle 被拒：非服务端", player, null);
                return;
            }
            if (!ModConstants.isHoldingSword(player)) {
                ModLog.attackThrottled("LightningStrikePacket.notHolding:" + player.getUUID(),
                        ModLog.TICK_INTERVAL,
                        "LightningStrikePacket.handle 被拒：未手持星辉剑", player, null);
                return;
            }

            ServerLevel level = player.serverLevel();

            // 左键的契约：只有"打中实体"才有闪电，没打中什么都不发生。
            // 客户端也按同一判据过滤，所以 entityId 缺失 = 空包 / 无目标，直接放掉。
            LivingEntity target = resolveTarget(level, player, msg.entityId);
            if (target == null) {
                ModLog.attack("LightningStrikePacket 无有效目标，忽略（左键未命中不产生任何效果）", player, null,
                        "entityId=" + msg.entityId + " pos=" + msg.pos);
                return;
            }
            // 服务端校验：客户端报的 entityId 不可信 —— 自己量距离、自己判视线。
            // Shift 也不再从包里读，直接读玩家当前状态（见下方 player.isShiftKeyDown()）。
            if (!RayValidation.accept(player, target)) {
                ModLog.attack("LightningStrikePacket 命中被拒（服务端校验未通过）", player, target,
                        "entityId=" + msg.entityId);
                return;
            }
            StarSwordAttack.ray(level, player, target, player.isShiftKeyDown());
        });
        ctx.get().setPacketHandled(true);
    }

    @Nullable
    private static LivingEntity resolveTarget(ServerLevel level, ServerPlayer player, int entityId) {
        if (entityId < 0) {
            return null;
        }
        Entity entity = level.getEntity(entityId);
        if (entity instanceof LivingEntity living && living != player && living.isAlive()) {
            return living;
        }
        return null;
    }
}
