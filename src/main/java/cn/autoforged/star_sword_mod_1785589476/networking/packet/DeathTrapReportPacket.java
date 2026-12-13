package cn.autoforged.star_sword_mod_1785589476.networking.packet;

import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapStats;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * 客户端 -&gt; 服务端：上报死亡页保证层的本地计数（屏检测/关闭/panic）。
 *
 * <p>只带 4 个整数，没有任何对手标识；服务端把它写进 {@link DeathTrapStats}，
 * 供 {@code /starsword agent status} 的 {@code deathtrap:} 行显示。
 */
public class DeathTrapReportPacket {

    private final int fakeScreens;
    private final int closes;
    private final int panicUsed;
    private final boolean noticeShown;

    public DeathTrapReportPacket(int fakeScreens, int closes, int panicUsed, boolean noticeShown) {
        this.fakeScreens = fakeScreens;
        this.closes = closes;
        this.panicUsed = panicUsed;
        this.noticeShown = noticeShown;
    }

    public static void encode(DeathTrapReportPacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.fakeScreens);
        buf.writeVarInt(msg.closes);
        buf.writeVarInt(msg.panicUsed);
        buf.writeBoolean(msg.noticeShown);
    }

    public static DeathTrapReportPacket decode(FriendlyByteBuf buf) {
        return new DeathTrapReportPacket(buf.readVarInt(), buf.readVarInt(), buf.readVarInt(),
                buf.readBoolean());
    }

    public static void handle(DeathTrapReportPacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            if (ctx.get().getDirection().getReceptionSide().isServer()) {
                DeathTrapStats.accept(ctx.get().getSender(), msg.fakeScreens, msg.closes,
                        msg.panicUsed, msg.noticeShown);
            }
        });
        ctx.get().setPacketHandled(true);
    }

    public int fakeScreens() {
        return fakeScreens;
    }

    public int closes() {
        return closes;
    }

    public int panicUsed() {
        return panicUsed;
    }

    public boolean noticeShown() {
        return noticeShown;
    }
}
