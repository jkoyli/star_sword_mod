package cn.autoforged.star_sword_mod_1785589476.networking.packet;

import cn.autoforged.star_sword_mod_1785589476.helper.ModConstants;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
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

public class LightningStrikePacket {

    private final BlockPos pos;
    private final boolean isShift;
    private final int entityId;

    public LightningStrikePacket(BlockPos pos, boolean isShift, int entityId) {
        this.pos = pos;
        this.isShift = isShift;
        this.entityId = entityId;
    }

    public static void encode(LightningStrikePacket msg, FriendlyByteBuf buf) {
        buf.writeBlockPos(msg.pos);
        buf.writeBoolean(msg.isShift);
        buf.writeVarInt(msg.entityId);
    }

    public static LightningStrikePacket decode(FriendlyByteBuf buf) {
        return new LightningStrikePacket(buf.readBlockPos(), buf.readBoolean(), buf.readVarInt());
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
            StarSwordAttack.ray(level, player, target, msg.isShift);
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
