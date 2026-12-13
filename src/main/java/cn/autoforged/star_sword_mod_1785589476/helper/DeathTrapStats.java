package cn.autoforged.star_sword_mod_1785589476.helper;

import cn.autoforged.star_sword_mod_1785589476.hijack.PlayerDefense;
import net.minecraft.server.level.ServerPlayer;

import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 死亡页保证层的可观测计数（服务端侧）。
 *
 * <p>服务端自己的恢复次数由 {@link ProtectedRestore} 统计；客户端计数由
 * {@code DeathTrapReportPacket} 上报后写入本表。{@code /starsword agent status}
 * 的 {@code deathtrap:} 行同时给出两边的数字，便于判断"是没弹、弹了被关，还是 panic 解封"。
 */
public final class DeathTrapStats {

    private static final ConcurrentHashMap<UUID, ClientCounters> CLIENT = new ConcurrentHashMap<>();
    private static volatile String lastClient = "-";

    /** 服务端侧恢复计数（进程内）。 */
    private static volatile long restores;
    private static volatile long suspiciousKeysCleared;

    private DeathTrapStats() {
    }

    public record ClientCounters(int fakeScreens, int closes, int panicUsed, boolean noticeShown,
                                 int countered) {
    }

    public static void accept(ServerPlayer player, int fakeScreens, int closes, int panicUsed,
                              boolean noticeShown, int countered) {
        if (player == null) {
            return;
        }
        CLIENT.put(player.getUUID(),
                new ClientCounters(fakeScreens, closes, panicUsed, noticeShown, countered));
        lastClient = player.getGameProfile().getName() + " fakeScreens=" + fakeScreens
                + " closes=" + closes + " panicUsed=" + panicUsed
                + " notice=" + (noticeShown ? 1 : 0)
                + " countered=" + countered;
    }

    public static void noteRestore() {
        restores++;
    }

    public static void noteSuspiciousKeyCleared() {
        suspiciousKeysCleared++;
    }

    public static void forget(UUID id) {
        if (id != null) {
            CLIENT.remove(id);
        }
    }

    public static void clearAll() {
        CLIENT.clear();
        lastClient = "-";
        restores = 0;
        suspiciousKeysCleared = 0;
    }

    /** 状态行。客户端计数是"最近一次上报"，没有客户端上报时明确写 {@code none}。 */
    public static String describe() {
        StringBuilder sb = new StringBuilder();
        sb.append("restore=").append(restores)
                .append(" suspiciousKeysCleared=").append(suspiciousKeysCleared)
                .append(" client=").append(lastClient);
        int fakeScreens = 0;
        int closes = 0;
        int panic = 0;
        int countered = 0;
        for (ClientCounters counters : CLIENT.values()) {
            fakeScreens = Math.max(fakeScreens, counters.fakeScreens());
            closes = Math.max(closes, counters.closes());
            panic = Math.max(panic, counters.panicUsed());
            countered = Math.max(countered, counters.countered());
        }
        sb.append(" fakeScreens=").append(fakeScreens)
                .append(" panicUsed=").append(panic)
                .append(" closes=").append(closes)
                .append(" countered=").append(countered);
        return sb.toString();
    }

    /** 兼容：外部只需一个总数时用。 */
    public static int clientFakeScreens() {
        int max = 0;
        for (ClientCounters counters : CLIENT.values()) {
            max = Math.max(max, counters.fakeScreens());
        }
        return max;
    }

    /** 供测试/诊断：旁路血量是否可用（避免误用 getHealth）。 */
    public static boolean authorityAvailable(ServerPlayer player) {
        try {
            return player != null && PlayerDefense.hasRealHealth(player);
        } catch (Throwable t) {
            return false;
        }
    }
}
