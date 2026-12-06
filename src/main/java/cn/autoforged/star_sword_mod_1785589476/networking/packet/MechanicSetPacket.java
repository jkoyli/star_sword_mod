package cn.autoforged.star_sword_mod_1785589476.networking.packet;

import cn.autoforged.star_sword_mod_1785589476.helper.MechanicService;
import cn.autoforged.star_sword_mod_1785589476.helper.ModLog;
import cn.autoforged.star_sword_mod_1785589476.networking.ModMessages;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraft.server.level.ServerPlayer;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * 客户端 -> 服务端：把某个机制项设成指定值。
 *
 * <p>与既有的 {@code ToggleAntiDisarmPacket} / {@code ToggleRemoveModePacket} 的区别只有一点：
 * 那两个是「取反」，界面一旦与服务端不同步，点一次就会得到相反结果；这里是幂等的「设成 X」，
 * 重发、丢包、连点都不会把状态点反。
 *
 * <p>载荷带一个 {@code numeric} 标志：布尔项与数值项共用一个包，服务端按注册表的类型复核，
 * 类型不匹配直接丢弃（见 {@link MechanicService#set} / {@link MechanicService#setNumber}）。
 * 服务端复核持剑、权限、限频、数值区间之后才落值，并回发一次全量快照让界面收敛到权威值。
 */
public class MechanicSetPacket {

    private final String id;
    private final boolean numeric;
    private final double value;

    /** 布尔项的构造器。 */
    public MechanicSetPacket(String id, boolean value) {
        this(id, false, value ? 1.0D : 0.0D);
    }

    /** 数值项的构造器。 */
    public static MechanicSetPacket number(String id, double value) {
        return new MechanicSetPacket(id, true, value);
    }

    private MechanicSetPacket(String id, boolean numeric, double value) {
        this.id = id;
        this.numeric = numeric;
        this.value = value;
    }

    public static void encode(MechanicSetPacket msg, FriendlyByteBuf buf) {
        buf.writeUtf(msg.id, 64);
        buf.writeBoolean(msg.numeric);
        buf.writeDouble(msg.value);
    }

    public static MechanicSetPacket decode(FriendlyByteBuf buf) {
        return new MechanicSetPacket(buf.readUtf(64), buf.readBoolean(), buf.readDouble());
    }

    public static void handle(MechanicSetPacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            ServerPlayer player = ctx.get().getSender();
            if (player == null || player.level().isClientSide) {
                ModLog.defense("MechanicSetPacket.handle 被拒：sender 为 null 或非服务端", player,
                        "id=" + msg.id);
                return;
            }
            boolean applied = msg.numeric
                    ? MechanicService.setNumber(player, msg.id, msg.value)
                    : MechanicService.set(player, msg.id, msg.value != 0.0D);
            if (applied) {
                ModMessages.sendMechanicSnapshot(player);
            }
        });
        ctx.get().setPacketHandled(true);
    }
}
