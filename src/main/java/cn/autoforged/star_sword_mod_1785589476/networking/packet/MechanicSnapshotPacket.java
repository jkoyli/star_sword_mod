package cn.autoforged.star_sword_mod_1785589476.networking.packet;

import cn.autoforged.star_sword_mod_1785589476.client.ClientMechanicState;
import cn.autoforged.star_sword_mod_1785589476.helper.MechanicRegistry;
import cn.autoforged.star_sword_mod_1785589476.helper.MechanicService;
import net.minecraft.network.FriendlyByteBuf;
import net.minecraftforge.network.NetworkEvent;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * 服务端 -> 客户端：机制开关的权威快照。
 *
 * <p>面板打开（含打开期间的 20 tick 轮询）、每次切换成功后各发一次。之所以要全量而不是增量：
 * 开关分散在多个存储里，其中「移除模式」原本完全没有回同步，
 * 增量协议还得再维护一份版本号；总共十几行数据，全量最省事也最不容易错。
 *
 * <p>载荷按 {@link MechanicRegistry.Kind} 分叉：布尔项写 boolean，数值项写 double。
 * 两端同一版本，因此不加兼容层；读到未知类型时按布尔项处理并夹取，坏包不会踢人下线。
 */
public class MechanicSnapshotPacket {

    private final List<MechanicService.Entry> entries;

    public MechanicSnapshotPacket(List<MechanicService.Entry> entries) {
        this.entries = entries;
    }

    public static void encode(MechanicSnapshotPacket msg, FriendlyByteBuf buf) {
        buf.writeVarInt(msg.entries.size());
        for (MechanicService.Entry entry : msg.entries) {
            buf.writeUtf(entry.id, 64);
            MechanicRegistry.Kind kind = entry.kind == null ? MechanicRegistry.Kind.BOOL_PLAYER : entry.kind;
            buf.writeByte(kind.ordinal());
            if (kind.isNumeric()) {
                buf.writeDouble(entry.number);
            } else {
                buf.writeBoolean(entry.value);
            }
            buf.writeBoolean(entry.editable);
        }
    }

    public static MechanicSnapshotPacket decode(FriendlyByteBuf buf) {
        int count = buf.readVarInt();
        // 上限保护：恶意/错版包不该能让客户端分配超大列表或触发解码越界。
        // 1) 保留条数夹到 256（界面全量快照本来就只有十几条）；
        // 2) **仍按包体里的 count 全部读完**（硬上限 65536），避免剩余字节导致后续包解码错位；
        // 3) 未知 kind 直接停止解码并返回已读部分——继续按“当布尔项”读只会把 double 当 boolean，
        //    越读越错（旧实现正是这样“坏包不踢人但状态全错”）。
        if (count < 0) {
            count = 0;
        }
        int accepted = Math.min(count, 256);
        int hardCap = 65536;
        int toRead = Math.min(count, hardCap);
        List<MechanicService.Entry> entries = new ArrayList<>(accepted);
        MechanicRegistry.Kind[] kinds = MechanicRegistry.Kind.values();
        for (int i = 0; i < toRead; i++) {
            String id = buf.readUtf(64);
            int kindOrdinal = buf.readByte() & 0xFF;
            if (kindOrdinal >= kinds.length) {
                // 未知类型：无法判断后面是 boolean 还是 double，停止解码（已读条目仍可用）。
                break;
            }
            MechanicRegistry.Kind kind = kinds[kindOrdinal];
            boolean value = false;
            double number = 0.0D;
            if (kind.isNumeric()) {
                number = buf.readDouble();
            } else {
                value = buf.readBoolean();
            }
            boolean editable = buf.readBoolean();
            if (entries.size() < accepted) {
                entries.add(MechanicService.Entry.of(id, kind, value, number, editable));
            }
        }
        return new MechanicSnapshotPacket(entries);
    }

    public static void handle(MechanicSnapshotPacket msg, Supplier<NetworkEvent.Context> ctx) {
        ctx.get().enqueueWork(() -> {
            if (ctx.get().getDirection().getReceptionSide().isClient()) {
                ClientMechanicState.accept(msg.entries);
            }
        });
        ctx.get().setPacketHandled(true);
    }
}
