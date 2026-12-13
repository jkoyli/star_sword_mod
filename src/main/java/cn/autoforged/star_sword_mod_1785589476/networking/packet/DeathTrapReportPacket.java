package cn.autoforged.star_sword_mod_1785589476.networking.packet;

import cn.autoforged.star_sword_mod_1785589476.helper.DeathTrapStats;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;

import java.util.function.Supplier;

/**
 * 客户端 -&gt; 服务端：上报死亡页保证层的本地计数（屏检测/关闭/panic/反击）。
 *
 * <p>只有计数，没有任何对手标识；服务端把它写进 {@link DeathTrapStats}，
 * 供 {@code /starsword agent status} 的 {@code deathtrap:} 行显示。
 *
 * <p>{@code countered} 是 2.4.2 追加字段：decode 时若缓冲已读完（旧客户端）按 0 处理，
 * 保持线上兼容。
 */
public class DeathTrapReportPacket {

    private final int fakeScreens;
    private final int closes;
    private final int panicUsed;
    private final boolean noticeShown;
    private final int countered;

    public DeathTrapReportPacket(int fakeScreens, int closes, int panicUsed, boolean noticeShown) {
        this(fakeScreens, closes, panicUsed, noticeShown, 0);
    }

    public DeathTrapReportPacket(int fakeScreens, int closes, int panicUsed, boolean noticeShown,
                                 int countered) {
        this.fakeScreens = fakeScreens;
        this.closes = closes;
        this.panicUsed = panicUsed;
        this.noticeShown = noticeShown;
        this.countered = countered;
    }

    public static void encode(DeathTrapReportPacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.fakeScreens);
        buf.writeVarInt(msg.closes);
        buf.writeVarInt(msg.panicUsed);
        buf.writeBoolean(msg.noticeShown);
        buf.writeVarInt(msg.countered);
    }

    public static DeathTrapReportPacket decode(FriendlyByteBuf buf) {
        int fakeScreens = buf.readVarInt();
        int closes = buf.readVarInt();
        int panicUsed = buf.readVarInt();
        boolean noticeShown = buf.readBoolean();
        int countered = buf.isReadable() ? buf.readVarInt() : 0;
        return new DeathTrapReportPacket(fakeScreens, closes, panicUsed, noticeShown, countered);
    }

    public static void handle(DeathTrapReportPacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            if (ctx.get().getDirection().getReceptionSide().isServer()) {
                DeathTrapStats.accept(ctx.get().getSender(), msg.fakeScreens, msg.closes,
                        msg.panicUsed, msg.noticeShown, msg.countered);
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

    public int countered() {
        return countered;
    }
}
