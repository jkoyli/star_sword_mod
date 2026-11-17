package cn.autoforged.star_sword_mod_1785589476.networking.packet;

import cn.autoforged.star_sword_mod_1785589476.helper.LightningKind;
import cn.autoforged.star_sword_mod_1785589476.helper.LightningTint;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * 服务端 -> 客户端：这一批闪电实体是**本模组生成的**，以及它们属于哪种触发方式。
 *
 * <p>只带实体 id + 类型，不带颜色：色相由 UUID 派生
 * （{@link cn.autoforged.star_sword_mod_1785589476.helper.LightningPalette#baseHue(java.util.UUID)}），
 * 而 UUID 已经在 {@code ClientboundAddEntityPacket} 里同步过——两端各算一次即可。
 *
 * <p>合并成一条包而不是一道闪电一条：一次范围清场可能生成几百道，逐条发纯属往返开销。
 *
 * <p><b>顺序无关</b>：客户端按实体 id 记录，不依赖"实体是否已经创建"。本包先到或后到都行——
 * 先到则闪电生成时立刻着色，后到则闪电的后续帧着色。
 *
 * <p>本类不引用任何 {@code net.minecraft.client} 类型，物理服务端安全。
 */
public class LightningTintPacket {

    private final int[] entityIds;
    private final LightningKind kind;

    public LightningTintPacket(int[] entityIds, LightningKind kind) {
        this.entityIds = entityIds == null ? new int[0] : entityIds.clone();
        this.kind = kind == null ? LightningKind.AREA : kind;
    }

    public static void encode(LightningTintPacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.kind.id);
        buf.writeVarInt(msg.entityIds.length);
        for (int id : msg.entityIds) {
            buf.writeVarInt(id);
        }
    }

    public static LightningTintPacket decode(FriendlyByteBuf buf) {
        LightningKind kind = LightningKind.byId(buf.readVarInt());
        int count = buf.readVarInt();
        // 防御性钳制：不信任包体里的长度，超出上限只取前 MAX 条并停手，避免畸形包把客户端拖进长循环。
        int accepted = Math.max(0, Math.min(count, LightningTint.MAX_IDS_PER_PACKET));
        int[] ids = new int[accepted];
        for (int i = 0; i < accepted; i++) {
            ids[i] = buf.readVarInt();
        }
        return new LightningTintPacket(ids, kind);
    }

    public static void handle(LightningTintPacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            if (ctx.get().getDirection().getReceptionSide().isClient()) {
                // 未知类型（老/新版本混连）时 byId 返回 null，mark 会整批忽略：宁可不染色，也不猜。
                LightningTint.mark(msg.entityIds, msg.kind);
            }
        });
        ctx.get().setPacketHandled(true);
    }
}
