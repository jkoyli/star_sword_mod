package cn.autoforged.star_sword_mod_1785589476.client;

import net.minecraftforge.event.TickEvent;
import net.minecraftforge.eventbus.api.SubscribeEvent;

/**
 * 我方监听存活探针：每客户端 tick 写一次时间戳。
 *
 * <p>对手的 engage 可能把外来监听从事件总线上摘掉；{@link ClientGuardThreads} 用本探针的
 * "静默时长"判断是否需要由我们自己重新注册（只注册我方类，不调用对方任何 restore）。
 */
public final class ClientGuardSentinel {

    private static volatile long lastTickMs = System.currentTimeMillis();

    private ClientGuardSentinel() {
    }

    @SubscribeEvent
    public static void onClientTick(TickEvent.ClientTickEvent event) {
        if (event.phase == TickEvent.Phase.END) {
            lastTickMs = System.currentTimeMillis();
        }
    }

    static long lastTickMillis() {
        return lastTickMs;
    }

    static void noteTick(long millis) {
        lastTickMs = millis;
    }
}
